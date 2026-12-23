package com.example.data.repository

import androidx.room.withTransaction
import com.example.data.local.ApiRequestLogEntity
import com.example.data.local.AppDatabase
import com.example.data.local.ApplicationSettingEntity
import com.example.data.local.InstrumentEntity
import com.example.data.local.MarketCandleEntity
import com.example.data.local.MarketDao
import com.example.data.local.SecretStore
import com.example.data.local.SignalAnalysisEntity
import com.example.data.local.SignalJoinedRow
import com.example.data.local.SystemLogEntity
import com.example.data.local.VerificationRunEntity
import com.example.data.provider.FyersResolutionResult
import com.example.data.provider.FyersSymbolMapper
import com.example.data.provider.MarketDataProviders
import com.example.data.provider.OkHttpMarketDataProviders
import com.example.data.provider.ProviderError
import com.example.data.provider.ProviderErrorClassifier
import com.example.domain.model.AppEvent
import com.example.domain.model.BatchProgressState
import com.example.domain.model.BreakevenModeProjection
import com.example.domain.model.Candle
import com.example.domain.model.DefaultSlCategoryRule
import com.example.domain.model.InstrumentProfile
import com.example.domain.model.LegResult
import com.example.domain.model.NearEntryInfo
import com.example.domain.model.ParsedSignal
import com.example.domain.model.TargetLevelPnl
import com.example.domain.model.VerificationTimeline
import com.example.domain.parser.DefaultRulesEngine
import com.example.domain.parser.HybridOptionsParser
import com.example.domain.parser.SignalParser
import com.example.domain.verification.OptionsContractHelper
import com.example.domain.verification.PriceScaleNormalizer
import com.example.domain.verification.SignalLifecyclePolicy
import com.example.domain.verification.VerifiableSignal
import com.example.domain.verification.VerificationEngine
import com.example.util.JsonUtils
import com.example.util.TimeUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

import com.example.domain.verification.BreakevenConfig

data class SchedulerSleepHint(
    val sleepMs: Long,
    val nextWakeAtIso: String? = null,
    val activeScheduleCount: Int = 0,
    val reason: String = "Idle"
)

data class ProcessSignalOutput(
    val signalId: Long,
    val status: String,
    val detail: String,
    val candleTime: String?,
    val pnlAmount: Double = 0.0,
    val pnlCurrency: String = "INR",
    val tradesCount: Int = 0,
    val timeline: VerificationTimeline? = null,
    val resolvedProvider: String? = null,
    val resolvedCacheSymbol: String? = null,
    val resolvedContractSymbol: String? = null,
    val resolvedTradingSymbol: String? = null,
    val lotSize: Double? = null,
    val lotSizeSource: String? = null,
    val chartCandles: List<Candle>? = null
)

class VerificationService(
    private val db: AppDatabase,
    private val secretStore: SecretStore,
    private val providers: MarketDataProviders,
    private val eventBus: EventBus,
    val failover: ProviderFailoverManager = ProviderFailoverManager(),
    val rateLimiter: ProviderRateLimiter = ProviderRateLimiter(),
    private val rateLimitRetries: Int = ProviderRateLimiter.DEFAULT_RATE_LIMIT_RETRIES,
    private val rateLimitRetryBackoffMs: Long = ProviderRateLimiter.DEFAULT_RATE_LIMIT_BACKOFF_MS,
    private val retrySleeper: suspend (Long) -> Unit = { ms -> delay(ms) }
) {
    private var lastMasterError: String? = null
    private var lastSearchScripSample: List<String> = emptyList()
    private val inFlightFetches = ConcurrentHashMap<String, Deferred<Int>>()
    private val emptyRangeCache = ConcurrentHashMap<String, Instant>()
    private val fyersAuthMutex = Mutex()
    private val startupReconcileRan = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var lastStaleReconcileMs: Long = 0L
    @Volatile
    private var lastStaleReconcileIstDate: LocalDate? = null
    @Volatile
    private var lastLogPruneMs: Long = 0L

    internal fun inFlightCount(): Int = inFlightFetches.size

    private suspend fun resolveTransientRateLimitConfig(): Pair<Int, Long> {
        val core = db.coreDao()
        val retries = core.getSetting("rate_limit_transient_retries")?.toIntOrNull()?.coerceIn(0, 5)
            ?: rateLimitRetries.coerceIn(0, 5)
        val backoffMs = core.getSetting("rate_limit_retry_backoff_ms")?.toLongOrNull()?.coerceIn(0L, 10_000L)
            ?: rateLimitRetryBackoffMs.coerceIn(0L, 10_000L)
        return retries to backoffMs
    }

    private suspend fun <T> executeWithRateLimitRetry(block: suspend () -> T): T {
        val (maxRetries, baseBackoffMs) = resolveTransientRateLimitConfig()
        var attempt = 0
        while (true) {
            try {
                return block()
            } catch (e: ProviderError) {
                val isTransientRateLimit = (e.httpCode == 429 || e.category == "rate_limited") &&
                    e.category != "quota_exceeded"
                if (isTransientRateLimit && attempt < maxRetries) {
                    attempt++
                    val waitMs = (e.retryAfterMs ?: baseBackoffMs).coerceIn(0L, 10_000L)
                    if (waitMs > 0L) retrySleeper(waitMs)
                    continue
                }
                throw e
            }
        }
    }

    private suspend fun authenticateAngelSlot(acc: AngelOneAccount, forceRefresh: Boolean = false): String {
        val accSecrets = acc.toSecretsMap()
        if (forceRefresh || !providers.hasValidAngelSession(accSecrets)) {
            rateLimiter.acquire(
                ProviderRateLimiter.angelSlotBucket(acc.slot),
                ProviderRateLimiter.ANGEL_HISTORICAL_SPACING_MS
            )
            failover.recordAngelRequest(acc.slot)
        }
        return providers.authenticateAngelOne(accSecrets, forceRefresh).first
    }

    suspend fun runDeduplicatedFetch(
        provider: String,
        resolvedSym: String,
        interval: String,
        start: Instant,
        end: Instant,
        block: suspend () -> Int
    ): Int {
        val normStart = TimeUtils.truncateToMinute(start)
        val normEnd = TimeUtils.truncateToMinute(end)
        val key = "range|$provider|$resolvedSym|$interval|$normStart|$normEnd"
        return deduplicateInFlight(key, block)
    }

    private suspend fun deduplicateInFlight(key: String, block: suspend () -> Int): Int {
        val mine = CompletableDeferred<Int>()
        val existing = inFlightFetches.putIfAbsent(key, mine)
        if (existing != null) {
            return existing.await()
        }
        return try {
            val result = block()
            mine.complete(result)
            result
        } catch (t: Throwable) {
            mine.completeExceptionally(t)
            throw t
        } finally {
            inFlightFetches.remove(key, mine)
        }
    }

    private val istZone = ZoneOffset.ofHoursMinutes(5, 30)
    private val angelDateFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(istZone)
    private val expiryFmtUpper = DateTimeFormatter.ofPattern("ddMMMyyyy", Locale.US)

    private fun isProviderConfigured(provider: String): Boolean = when (provider.lowercase(Locale.US)) {
        "fyers" -> failover.fyersAccounts(secretStore.getProviderSecrets("fyers")).isNotEmpty()
        "angel_one" -> failover.angelOneAccounts(secretStore.getProviderSecrets("angel_one")).isNotEmpty()
        "twelve_data" -> failover.twelveDataAccounts(secretStore.getProviderSecrets("twelve_data")).isNotEmpty()
        else -> true
    }

    private fun isProviderConfiguredAndReady(provider: String): Boolean =
        isProviderConfigured(provider) && activeProviderCooldown(provider).first == null

    suspend fun resolveBreakevenConfig(preloadedSettings: Map<String, String>? = null): BreakevenConfig {
        val enabledRaw = if (preloadedSettings != null) preloadedSettings["breakeven_enabled"] else db.coreDao().getSetting("breakeven_enabled")
        val enabled = enabledRaw?.trim()?.equals("true", ignoreCase = true) ?: false
        if (!enabled) return BreakevenConfig(enabled = false)
        val settingsMap = preloadedSettings ?: db.coreDao().getAllSettings().associate { it.key to it.value }
        val triggerMode = settingsMap["breakeven_trigger_mode"]?.trim()?.lowercase(Locale.US)?.ifBlank { "tp1_ratio" } ?: "tp1_ratio"
        val rawVal = settingsMap["breakeven_threshold_value"]?.trim()?.toDoubleOrNull() ?: 50.0
        val thresholdPct = if (triggerMode == "points") 50.0 else rawVal.coerceAtLeast(0.01)
        val thresholdPoints = if (triggerMode == "points") rawVal.coerceAtLeast(0.0001) else 0.0
        val strictManual = settingsMap["breakeven_strict_manual"]?.trim()?.equals("true", ignoreCase = true) ?: false
        val minConf = settingsMap["breakeven_min_confidence"]?.trim()?.toIntOrNull()?.coerceIn(0, 100) ?: 60
        return BreakevenConfig(
            enabled = true,
            triggerMode = triggerMode,
            thresholdPct = thresholdPct,
            thresholdPoints = thresholdPoints,
            allowReentry = true,
            maxCycles = 2,
            strictManualBreakeven = strictManual,
            minConfidenceScore = minConf
        )
    }

    private suspend fun resolveBreakevenSimConfig(preloadedSettings: Map<String, String>? = null): BreakevenConfig {
        val settingsMap = preloadedSettings ?: db.coreDao().getAllSettings().associate { it.key to it.value }
        val triggerMode = settingsMap["breakeven_trigger_mode"]?.trim()?.lowercase(Locale.US)?.ifBlank { "tp1_ratio" } ?: "tp1_ratio"
        val rawVal = settingsMap["breakeven_threshold_value"]?.trim()?.toDoubleOrNull() ?: 50.0
        val thresholdPct = if (triggerMode == "points") 50.0 else rawVal.coerceAtLeast(0.01)
        val thresholdPoints = if (triggerMode == "points") rawVal.coerceAtLeast(0.0001) else 0.0
        val minConf = settingsMap["breakeven_min_confidence"]?.trim()?.toIntOrNull()?.coerceIn(0, 100) ?: 60
        return BreakevenConfig(
            enabled = true,
            triggerMode = triggerMode,
            thresholdPct = thresholdPct,
            thresholdPoints = thresholdPoints,
            allowReentry = true,
            maxCycles = 2,
            strictManualBreakeven = false,
            minConfidenceScore = minConf
        )
    }

    private suspend fun resolveIndianProviderMode(): String {
        val core = db.coreDao()
        val indianMode = core.getSetting("indian_market_provider")?.trim()?.lowercase(Locale.US).orEmpty()
        if (indianMode.isNotEmpty()) return indianMode
        val globalMode = core.getSetting("market_provider")?.trim()?.lowercase(Locale.US).orEmpty()
        if (globalMode == "fyers") return "fyers"
        return "angel_one_then_fyers"
    }

    internal suspend fun resolveFyersSymbolForSignal(item: SignalJoinedRow): FyersResolutionResult {
        val symbol = (item.symbol ?: "").trim().uppercase(Locale.US)
        if (symbol.isEmpty()) {
            return FyersResolutionResult.Unresolved("Signal has no symbol to resolve on FYERS.")
        }
        val marketDao = db.marketDao()
        val lookupCandidates = mutableListOf<String>()
        if (item.strikePrice != null && !item.optionType.isNullOrBlank()) {
            val sp = item.strikePrice
            val strikeStr = if (sp == sp.toLong().toDouble()) sp.toLong().toString() else sp.toString()
            if (!item.expiryDate.isNullOrBlank()) {
                lookupCandidates += "fyers|$symbol|${item.expiryDate}|$strikeStr|${item.optionType}"
                lookupCandidates += "$symbol|${item.expiryDate}|$strikeStr|${item.optionType}"
            }
            lookupCandidates += "fyers|$symbol|$strikeStr|${item.optionType}"
            lookupCandidates += "$symbol|$strikeStr|${item.optionType}"
        }
        lookupCandidates += "fyers|$symbol"
        lookupCandidates += symbol

        for (key in lookupCandidates) {
            val mapped = marketDao.getInstrumentMapping(key)
            if (mapped != null) {
                val tok = mapped.instrumentToken.trim().uppercase(Locale.US)
                if (mapped.exchangeSegment.startsWith("FYERS", ignoreCase = true) ||
                    tok.startsWith("NSE:") || tok.startsWith("BSE:") || tok.startsWith("MCX:")
                ) {
                    val exch = if (":" in tok) tok.substringBefore(":") else "NSE"
                    return FyersResolutionResult.Resolved(tok, exch, source = "manual_mapping")
                }
            }
        }

        val category = (item.category ?: "").trim().lowercase(Locale.US).replace('_', ' ')
        val strike = item.strikePrice
        val optType = (item.optionType ?: "").trim().uppercase(Locale.US)
        val isOption = strike != null && strike > 0.0 && optType in setOf("CE", "PE")
        val targetUnderlying = FyersSymbolMapper.normalizeUnderlying(symbol)
        val sqlHint = if (targetUnderlying.length >= 5) targetUnderlying.take(5) else targetUnderlying

        val (angelExch, angelTypes) = segmentAndTypesFor(category, targetUnderlying, isOption)
        val fyersExchSeg = when (angelExch.firstOrNull()) {
            "BFO" -> "FYERS_BSE"
            "MCX" -> "FYERS_MCX"
            else -> "FYERS_NSE"
        }
        val fyersRawExch = when (angelExch.firstOrNull()) {
            "BFO" -> "BSE"
            "MCX" -> "MCX"
            else -> "NSE"
        }
        val allExchanges = (listOf(fyersExchSeg, "FYERS") + angelExch).distinct()
        val allowedExchanges = (listOf(fyersExchSeg, fyersRawExch) + angelExch)
            .map { it.uppercase(Locale.US) }
            .toSet()
        val queryTypes = angelTypes

        val rawCandidates = if (isOption && strike != null) {
            marketDao.findOptionInstruments(allExchanges, queryTypes, strike * 100.0, strike, "%$optType")
        } else {
            marketDao.findFutureInstruments(allExchanges, queryTypes, "%$sqlHint%")
        }
        val filtered = rawCandidates.filter { r ->
            FyersSymbolMapper.rowMatchesExactRootAndExchange(r, targetUnderlying, allowedExchanges)
        }
        val res = FyersSymbolMapper.resolveFromSignal(item, filtered)
        if (res is FyersResolutionResult.Unresolved && filtered.isEmpty() && rawCandidates.isNotEmpty()) {
            val nearVariants = rawCandidates
                .map { FyersSymbolMapper.extractRootFromTradingSymbol(it.tradingSymbol) }
                .filter { it.isNotEmpty() && it != targetUnderlying && it.startsWith(sqlHint) }
                .distinct()
                .take(4)
            if (nearVariants.isNotEmpty()) {
                return res.copy(
                    reason = "${res.reason} Similar variant symbols in master were not auto-selected: ${nearVariants.joinToString(", ")}."
                )
            }
        }
        return res
    }

    private fun fyersResultToWireSymbol(res: FyersResolutionResult): String = when (res) {
        is FyersResolutionResult.Resolved -> res.fyersSymbol
        is FyersResolutionResult.Unresolved -> "$FYERS_UNRESOLVED_PREFIX${res.reason}"
    }

    internal fun effectiveExpiryConstraint(item: SignalJoinedRow): Pair<LocalDate?, java.time.YearMonth?> {
        val refDate = TimeUtils.notificationInstant(item.notificationTime, item.receivedAt)
            .atOffset(istZone).toLocalDate()
        val parsedHint = item.expiryDate?.takeIf { it.isNotBlank() }?.let {
            OptionsContractHelper.parseExpiryHint(it, refDate)
        }
        val parsedResolved = item.resolvedExpiryDate?.takeIf { it.isNotBlank() }?.let {
            OptionsContractHelper.parseExpiryHint(it, refDate)
        }
        if (parsedResolved != null) {
            val explicitlyRequested = parsedHint != null && !parsedHint.isMonthOnly && parsedHint.date == parsedResolved.date
            val isPoisonedBeforeSignal = !parsedResolved.isMonthOnly && parsedResolved.date.isBefore(refDate) && !explicitlyRequested
            if (!isPoisonedBeforeSignal) {
                return if (parsedResolved.isMonthOnly) (null to parsedResolved.yearMonth) else (parsedResolved.date to null)
            }
        }
        if (parsedHint == null) return (null to null)
        return if (parsedHint.isMonthOnly) (null to parsedHint.yearMonth) else (parsedHint.date to null)
    }

    internal fun effectiveLockedExpiry(item: SignalJoinedRow): LocalDate? {
        val (exactDate, monthHint) = effectiveExpiryConstraint(item)
        if (exactDate != null) return exactDate
        if (monthHint != null) {
            val today = LocalDate.now(istZone)
            if (monthHint.isBefore(java.time.YearMonth.from(today))) {
                return monthHint.atEndOfMonth()
            }
        }
        return null
    }

    suspend fun resolveSignalProvider(
        item: SignalJoinedRow,
        allowNetworkResolution: Boolean = true
    ): Pair<String, String> {
        val category = (item.category ?: "").trim().lowercase(Locale.US)
        val symbol = (item.symbol ?: "").trim().uppercase(Locale.US)
        if (symbol.isEmpty()) {
            val defaultProvider = when (category) {
                "crypto" -> "binance"
                "forex", "fx" -> "twelve_data"
                else -> if (resolveIndianProviderMode().startsWith("fyers")) "fyers" else "angel_one"
            }
            return defaultProvider to ""
        }
        val compactSym = canonicalMarketSymbol(symbol)
        if (compactSym == "BTCUSD") {
            val btcusdPref = db.coreDao().getSetting("btcusd_provider")?.trim()?.lowercase(Locale.US)
            val preferTwelveData = when (btcusdPref) {
                "twelve_data" -> true
                "binance" -> false
                else -> (category == "forex" || category == "fx") && isProviderConfigured("twelve_data")
            }
            return if (preferTwelveData) {
                "twelve_data" to "BTCUSD"
            } else {
                "binance" to "BTCUSDT"
            }
        }
        if (isOilFeedEligible(symbol, category)) {
            val oilOverride = normalizeOilFeedId(item.resolvedContractSymbol)
            if (oilOverride.isNotBlank()) {
                return "twelve_data" to oilOverride
            }
        }
        if (compactSym in FOREX_ROUTED_SYMBOLS || symbol in FOREX_ROUTED_SYMBOLS) {
            return "twelve_data" to compactSym
        }
        if (category == "crypto" || symbol.endsWith("USDT") || symbol.endsWith("USDC") || symbol.endsWith("BUSD")) {
            return "binance" to OkHttpMarketDataProviders.normalizeBinanceSymbol(symbol)
        }
        if (category == "forex" || category == "fx") {
            val fxAlias = com.example.domain.parser.ParserConstants.FOREX_SYMBOL_ALIASES[compactSym] ?: compactSym
            return "twelve_data" to fxAlias
        }

        val marketDao = db.marketDao()
        val lookupCandidates = mutableListOf<String>()
        if (item.strikePrice != null && !item.optionType.isNullOrBlank()) {
            val sp = item.strikePrice
            val strikeStr = if (sp == sp.toLong().toDouble()) sp.toLong().toString() else sp.toString()
            if (!item.expiryDate.isNullOrBlank()) {
                lookupCandidates += "fyers|$symbol|${item.expiryDate}|$strikeStr|${item.optionType}"
                lookupCandidates += "$symbol|${item.expiryDate}|$strikeStr|${item.optionType}"
            }
            lookupCandidates += "fyers|$symbol|$strikeStr|${item.optionType}"
            lookupCandidates += "$symbol|$strikeStr|${item.optionType}"
        }
        if (symbol.isNotEmpty()) {
            lookupCandidates += "fyers|$symbol"
            lookupCandidates += symbol
        }

        val mode = resolveIndianProviderMode()
        for (key in lookupCandidates) {
            val mapped = marketDao.getInstrumentMapping(key)
            if (mapped != null) {
                val tok = mapped.instrumentToken.trim().uppercase(Locale.US)
                val isFyersMapping = key.startsWith("fyers|") ||
                    mapped.exchangeSegment.startsWith("FYERS", ignoreCase = true) ||
                    tok.startsWith("NSE:") || tok.startsWith("BSE:") || tok.startsWith("MCX:")
                if (isFyersMapping) {
                    return "fyers" to tok
                }
                if (mode != "fyers" && mode != "fyers_only") {
                    return "angel_one" to "${mapped.exchangeSegment}:${mapped.instrumentToken}"
                }
            }
        }

        val fyersReady = isProviderConfiguredAndReady("fyers")
        val angelConfigured = isProviderConfigured("angel_one")
        val angelReady = isProviderConfiguredAndReady("angel_one")

        val persistedContract = (item.resolvedContractSymbol ?: "").trim()
        val persistedProv = (item.resolvedProvider ?: "").trim().lowercase(Locale.US)
        val signalDateIst = TimeUtils.notificationInstant(item.notificationTime, item.receivedAt)
            .atOffset(istZone).toLocalDate()
        val explicitSignalExp = item.expiryDate?.takeIf { it.isNotBlank() }?.let {
            OptionsContractHelper.parseExpiryHint(it, signalDateIst)
        }
        val rawPersistedExp = item.resolvedExpiryDate?.takeIf { it.isNotBlank() }?.let {
            OptionsContractHelper.parseExpiryHint(it, signalDateIst)
        }
        val lockedExp = effectiveLockedExpiry(item)
        val todayIst = LocalDate.now(istZone)
        val persistedExpiredBeforeSignal = rawPersistedExp != null &&
            !rawPersistedExp.isMonthOnly &&
            rawPersistedExp.date.isBefore(signalDateIst) &&
            (explicitSignalExp == null || explicitSignalExp.isMonthOnly || explicitSignalExp.date != rawPersistedExp.date)
        if (!persistedExpiredBeforeSignal &&
            persistedContract.isNotBlank() &&
            !persistedContract.startsWith(FYERS_UNRESOLVED_PREFIX) &&
            ":" in persistedContract &&
            persistedProv in setOf("angel_one", "fyers")
        ) {
            val isExpiredNow = lockedExp != null && lockedExp.isBefore(todayIst)
            val modeAllowsPersisted = when (mode) {
                "fyers", "fyers_only" -> persistedProv == "fyers"
                "angel_one_only", "angel_one" -> persistedProv == "angel_one"
                else -> true
            }
            if (isExpiredNow || modeAllowsPersisted) {
                return persistedProv to persistedContract
            }
        }

        if (mode == "fyers" || mode == "fyers_only") {
            return "fyers" to fyersResultToWireSymbol(resolveFyersSymbolForSignal(item))
        }

        if (mode == "fyers_then_angel_one") {
            if (fyersReady) {
                val fyersRes = resolveFyersSymbolForSignal(item)
                if (fyersRes is FyersResolutionResult.Resolved || !angelReady) {
                    return "fyers" to fyersResultToWireSymbol(fyersRes)
                }
            }
            if (angelConfigured) {
                val autoResolved = autoResolveAngelInstrument(item, category, symbol, allowNetworkResolution)
                return "angel_one" to (autoResolved ?: symbol)
            }
            return "fyers" to fyersResultToWireSymbol(resolveFyersSymbolForSignal(item))
        }

        if (mode != "angel_one_only" && mode != "angel_one") {
            // Default "angel_one_then_fyers": prefer Angel One, route to FYERS if Angel One is
            // unconfigured or cooled down across all slots and FYERS is configured & ready.
            if (fyersReady && (!angelConfigured || !angelReady)) {
                return "fyers" to fyersResultToWireSymbol(resolveFyersSymbolForSignal(item))
            }
        }

        // Standard Angel One resolution (preserving existing behavior 100%)
        val autoResolved = autoResolveAngelInstrument(item, category, symbol, allowNetworkResolution)
        if (autoResolved != null) return "angel_one" to autoResolved

        if (mode != "angel_one_only" && mode != "angel_one" && fyersReady) {
            val fyersRes = resolveFyersSymbolForSignal(item)
            if (fyersRes is FyersResolutionResult.Resolved) {
                return "fyers" to fyersRes.fyersSymbol
            }
        }
        return "angel_one" to symbol
    }

    internal fun parseMasterExpiry(exp: String?): LocalDate? {
        if (exp.isNullOrBlank()) return null
        val hint = OptionsContractHelper.parseExpiryHint(exp)
        if (hint != null && !hint.isMonthOnly) return hint.date
        val clean = exp.trim().uppercase(Locale.US)
        val patterns = listOf("dMMMyyyy", "dMMMyy", "yyyy-MM-dd", "d-MMM-yyyy")
        for (p in patterns) {
            try {
                val fmt = DateTimeFormatterBuilder()
                    .parseCaseInsensitive()
                    .appendPattern(p)
                    .toFormatter(Locale.US)
                return LocalDate.parse(clean, fmt)
            } catch (_: Exception) {
            }
        }
        return null
    }

    internal fun parseLiveExpiryToken(expToken: String, refDate: LocalDate): LocalDate {
        parseMasterExpiry(expToken)?.let { return it }
        val clean = expToken.trim().uppercase(Locale.US)
        try {
            val fmt = DateTimeFormatterBuilder()
                .parseCaseInsensitive()
                .appendPattern("dMMM")
                .parseDefaulting(ChronoField.YEAR, refDate.year.toLong())
                .toFormatter(Locale.US)
            val dt = LocalDate.parse(clean, fmt)
            return if (dt.isBefore(refDate.minusDays(180))) dt.plusYears(1) else dt
        } catch (_: Exception) {
        }
        return refDate
    }

    private suspend fun maybeRefreshAngelMaster(): Boolean {
        val core = db.coreDao()
        val lastAt = core.getSetting("angel_master_auto_refreshed_at")
        if (!lastAt.isNullOrBlank()) {
            val prev = TimeUtils.parseUtcInstant(lastAt)
            if (prev != null && Duration.between(prev, Instant.now()) < Duration.ofMinutes(30)) {
                return false
            }
        }
        return try {
            val arr = providers.downloadAngelScripMaster()
            val market = db.marketDao()
            val nowIso = TimeUtils.utcNowIso()
            db.withTransaction {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val token = obj.optString("token", "").trim()
                    if (token.isEmpty()) continue
                    market.upsertInstrument(
                        symbol = obj.optString("symbol", null),
                        tradingSymbol = obj.optString("symbol", ""),
                        token = token,
                        exchange = obj.optString("exch_seg", ""),
                        instType = obj.optString("instrumenttype", null),
                        expiry = obj.optString("expiry", null),
                        strike = obj.optString("strike", "0").toDoubleOrNull() ?: 0.0,
                        lotSize = obj.optString("lotsize", "0").toDoubleOrNull() ?: 0.0,
                        tickSize = obj.optString("tick_size", "0").toDoubleOrNull() ?: 0.0,
                        rawJson = obj.toString(),
                        updatedAt = nowIso
                    )
                }
                core.upsertSetting(ApplicationSettingEntity("angel_master_auto_refreshed_at", nowIso, nowIso))
            }
            lastMasterError = null
            true
        } catch (e: Exception) {
            lastMasterError = e.message?.take(250)
            false
        }
    }

    private suspend fun extractSymbolCandidates(symbol: String, exchanges: List<String>, instTypes: List<String>): List<String> {
        val trimmedUpper = Regex("\\s+").replace(symbol.trim().uppercase(Locale.US), " ")
        val aliased = SYMBOL_ALIASES[trimmedUpper] ?: trimmedUpper
        val canonical = FyersSymbolMapper.normalizeUnderlying(aliased)
        return listOf(canonical.ifBlank { trimmedUpper })
    }

    private suspend fun queryAngelCandidates(
        targetSymbol: String,
        exchanges: List<String>,
        instTypes: List<String>,
        isOption: Boolean,
        strike: Double?,
        optType: String
    ): List<InstrumentEntity> {
        val market = db.marketDao()
        val exUpper = exchanges.map { it.uppercase(Locale.US) }
        val itUpper = instTypes.map { it.uppercase(Locale.US) }
        val normTarget = FyersSymbolMapper.normalizeUnderlying(targetSymbol)
        val sqlHint = if (normTarget.length >= 5) normTarget.take(5) else normTarget
        val rawList = if (isOption && strike != null) {
            market.findOptionInstruments(exUpper, itUpper, strike * 100.0, strike, "%$optType")
        } else {
            market.findFutureInstruments(exUpper, itUpper, "%$sqlHint%")
        }
        val exSet = exUpper.toSet()
        return rawList.filter { r ->
            FyersSymbolMapper.rowMatchesExactRootAndExchange(r, normTarget, exSet)
        }
    }

    private suspend fun liveSearchAngelContract(
        item: SignalJoinedRow,
        exchanges: List<String>,
        instTypes: List<String>,
        targetSymbol: String,
        isOption: Boolean,
        strike: Double?,
        optType: String,
        refDate: LocalDate
    ): String? {
        lastSearchScripSample = emptyList()
        val secrets = secretStore.getProviderSecrets("angel_one")
        val accounts = failover.angelOneAccounts(secrets)
        if (accounts.isEmpty()) return null
        val (candidates, pausedErr) = failover.selectOrderedAccounts("angel_one", accounts) { it.slot }
        if (pausedErr != null || candidates.isEmpty()) return null

        val strikeNum = strike ?: 0.0
        val strikeClean = if (strikeNum == strikeNum.toLong().toDouble()) strikeNum.toLong().toString() else strikeNum.toString()
        val queries = mutableListOf<String>()
        if (isOption) queries += "$targetSymbol $strikeClean $optType"
        queries += targetSymbol
        if (targetSymbol.length > 6) queries += targetSymbol.take(6)

        val rawHits = mutableListOf<JSONObject>()
        var accountIdx = 0
        while (accountIdx < candidates.size && rawHits.isEmpty()) {
            val acc = candidates[accountIdx]
            val slotBucket = ProviderRateLimiter.angelSlotBucket(acc.slot)
            try {
                var jwt = executeWithRateLimitRetry { authenticateAngelSlot(acc) }
                for (exch in exchanges) {
                    for (q in queries) {
                        val reqTag = "$exch:$q [${acc.slot}]"
                        val hits = try {
                            executeWithRateLimitRetry {
                                rateLimiter.acquire(slotBucket, ProviderRateLimiter.ANGEL_SEARCH_SPACING_MS)
                                failover.checkAndRecordAngelRequest(acc.slot)?.let { throw it }
                                try {
                                    providers.searchAngelScrip(jwt, acc.apiKey, exch, q)
                                } catch (e: ProviderError) {
                                    val msg = e.message.orEmpty()
                                    if ("Invalid Token" in msg || "401" in msg || "AG8001" in msg) {
                                        jwt = authenticateAngelSlot(acc, forceRefresh = true)
                                        rateLimiter.acquire(slotBucket, ProviderRateLimiter.ANGEL_SEARCH_SPACING_MS)
                                        failover.checkAndRecordAngelRequest(acc.slot)?.let { throw it }
                                        providers.searchAngelScrip(jwt, acc.apiKey, exch, q)
                                    } else {
                                        throw e
                                    }
                                }
                            }.also { found ->
                                recordApiCall("angel_one", "/order/v1/searchScrip", "success", 200, "ok", 1.0, found.size, null, reqTag)
                            }
                        } catch (e: ProviderError) {
                            if (failover.shouldFailover(e.category, e.httpCode)) {
                                recordApiCall("angel_one", "/order/v1/searchScrip", "error", e.httpCode, e.category, 1.0, 0, "[${acc.slot}] ${e.message}", reqTag)
                                throw e
                            } else {
                                recordApiCall("angel_one", "/order/v1/searchScrip", "error", e.httpCode, e.category, 1.0, 0, "[${acc.slot}] ${e.message}", reqTag)
                                emptyList()
                            }
                        }
                        if (hits.isNotEmpty()) {
                            rawHits.addAll(hits)
                            break
                        }
                    }
                }
                failover.recordSlotSuccess("angel_one", acc.slot)
                break
            } catch (e: ProviderError) {
                failover.recordSlotFailure("angel_one", acc.slot, e.category, e.httpCode, e.message)
                if (accountIdx + 1 < candidates.size && failover.shouldFailover(e.category, e.httpCode)) {
                    logFailoverEvent("angel_one", acc.slot, candidates[accountIdx + 1].slot, e.category, e.message)
                    accountIdx++
                } else {
                    break
                }
            } catch (_: Exception) {
                break
            }
        }
        if (rawHits.isEmpty()) return null

        lastSearchScripSample = rawHits.take(5).mapNotNull { h ->
            val ts = h.optString("tradingsymbol", "")
            if (ts.isNotEmpty()) "${h.optString("exchange", "")}:$ts" else null
        }

        val hintExpiry = Regex("[^A-Z0-9]").replace((item.expiryDate ?: "").uppercase(Locale.US), "")
        val (lockedExp, targetMonth) = effectiveExpiryConstraint(item)
        val hasStrictExpiry = lockedExp != null || targetMonth != null || hintExpiry.any { it.isDigit() }
        val normTarget = FyersSymbolMapper.normalizeUnderlying(targetSymbol)
        val cleanTarget = Regex("[\\s\\-_]+").replace(normTarget, "")
        val allowedExchanges = exchanges.map { it.uppercase(Locale.US) }.toSet()

        data class ScoredHit(
            val hintMatch: Boolean,
            val isActive: Boolean,
            val expDate: LocalDate,
            val exch: String,
            val tok: String,
            val rawTsym: String,
            val lotSize: Double
        )

        val scored = mutableListOf<ScoredHit>()
        for (h in rawHits) {
            val exch = h.optString("exchange", exchanges.first()).trim().uppercase(Locale.US)
            if (exch !in allowedExchanges) continue
            val rawTsym = h.optString("tradingsymbol", "").trim().uppercase(Locale.US)
            val tsym = Regex("[\\s\\-_]+").replace(rawTsym, "")
            val tok = h.optString("symboltoken", "").trim()
            if (tsym.isEmpty() || tok.isEmpty()) continue
            val extractedRoot = FyersSymbolMapper.extractRootFromTradingSymbol(rawTsym).replace("-", "")
            if (extractedRoot != normTarget.replace("-", "")) continue

            val expToken: String
            if (isOption) {
                val strikeStr = if (strikeNum == strikeNum.toLong().toDouble()) {
                    strikeNum.toLong().toString()
                } else {
                    strikeNum.toString()
                }
                val m = Regex(
                    "^${Regex.escape(cleanTarget)}(\\d{1,2}[A-Z]{3}(?:\\d{2}|\\d{4})?)(${Regex.escape(strikeStr)}(?:\\.0+)?)${Regex.escape(optType)}$"
                ).find(tsym) ?: continue
                expToken = m.groupValues[1]
            } else {
                val m = Regex("^${Regex.escape(cleanTarget)}(\\d{1,2}[A-Z]{3}(?:\\d{2}|\\d{4})?)FUT$").find(tsym)
                    ?: continue
                expToken = m.groupValues[1]
            }

            val expDate = parseLiveExpiryToken(expToken, refDate)
            val hintMatch = when {
                lockedExp != null -> expDate == lockedExp
                targetMonth != null -> java.time.YearMonth.from(expDate) == targetMonth
                else -> hintExpiry.isNotEmpty() && (hintExpiry in expToken || expToken in hintExpiry)
            }
            val rowLot = h.optString("lotsize", "").toDoubleOrNull()
                ?: h.optString("lotSize", "").toDoubleOrNull()
                ?: 0.0
            scored += ScoredHit(hintMatch, !expDate.isBefore(refDate), expDate, exch, tok, rawTsym, rowLot)
        }
        if (scored.isEmpty()) return null

        val pick = if (hasStrictExpiry) {
            val strict = scored.filter { it.hintMatch }
            if (strict.isEmpty()) return null
            val strictActive = strict.filter { it.isActive }
            if (strictActive.isNotEmpty()) strictActive.minBy { it.expDate } else strict.maxBy { it.expDate }
        } else {
            val active = scored.filter { it.isActive }
            if (active.isEmpty()) return null
            active.minBy { it.expDate }
        }

        val rawJson = JSONObject().apply {
            put("name", targetSymbol)
            put("symbol", pick.rawTsym)
            put("token", pick.tok)
            put("exch_seg", pick.exch)
            if (pick.lotSize > 0.0) put("lotsize", pick.lotSize)
        }.toString()
        db.marketDao().upsertInstrumentLiveSearch(
            symbol = pick.rawTsym,
            tradingSymbol = pick.rawTsym,
            token = pick.tok,
            exchange = pick.exch,
            instType = instTypes.first(),
            expiry = pick.expDate.format(expiryFmtUpper).uppercase(Locale.US),
            strike = if (isOption) strikeNum * 100.0 else 0.0,
            lotSize = pick.lotSize,
            tickSize = 0.0,
            rawJson = rawJson,
            updatedAt = TimeUtils.utcNowIso()
        )
        if (pick.lotSize > 0.0) {
            db.marketDao().upsertInstrumentLotSize(
                underlying = normTarget,
                exchangeSegment = pick.exch,
                lotSize = pick.lotSize,
                source = "angel_one_live_search",
                updatedAt = TimeUtils.utcNowIso()
            )
        }
        return "${pick.exch}:${pick.tok}"
    }

    private suspend fun describeMissingContract(item: SignalJoinedRow, category: String, symbol: String): String {
        val strike = item.strikePrice
        val optType = (item.optionType ?: "").trim().uppercase(Locale.US)
        val isOption = strike != null && strike > 0.0 && optType in setOf("CE", "PE")

        val (exchanges, instTypes) = segmentAndTypesFor(category, symbol, isOption)
        val exUpper = exchanges.map { it.uppercase(Locale.US) }.toSet()
        val target = FyersSymbolMapper.normalizeUnderlying(extractSymbolCandidates(symbol, exchanges, instTypes).first())
        val prefix = if (target.length >= 5) target.take(5) else target
        val rawSqlRows = db.marketDao().findFutureInstruments(exchanges, instTypes, "%$prefix%")
        val rowsAll = rawSqlRows.filter { r ->
            FyersSymbolMapper.rowMatchesExactRootAndExchange(r, target, exUpper)
        }
        if (rowsAll.isEmpty()) {
            val variantHits = rawSqlRows
                .map { it.tradingSymbol }
                .distinct()
                .take(4)
            val crossHits = db.marketDao().findCrossSegmentInstruments("%$target%")
                .map { "${it.exchangeSegment}:${it.tradingSymbol}" }
            val notes = mutableListOf<String>()
            if (variantHits.isNotEmpty()) {
                notes += "Nearby variants in ${exchanges.first()} not auto-selected: ${variantHits.joinToString(", ")}"
            }
            if (crossHits.isNotEmpty()) notes += "Other segments have: ${crossHits.joinToString(", ")}"
            if (variantHits.isEmpty() && crossHits.isEmpty()) {
                notes += "No exact '$target' contracts exist in Angel One's master (${exchanges.first()} / ${instTypes.first()})"
            }
            if (lastSearchScripSample.isNotEmpty()) notes += "searchScrip returned: ${lastSearchScripSample.joinToString(", ")}"
            if (lastMasterError != null) notes += "Master refresh error: $lastMasterError"
            val sDisp = strike?.let { DefaultRulesEngine.formatG(it) } ?: ""
            return "Exact contract '$target $sDisp $optType' unavailable in ${exchanges.first()} (${instTypes.first()}). ${notes.joinToString("; ")}."
        }

        if (isOption && strike != null) {
            val strikes = rowsAll.mapNotNull { r ->
                val rawS = r.strike ?: 0.0
                if (rawS > 0.0) {
                    if (rawS >= 10000.0) DefaultRulesEngine.roundValue(rawS / 100.0, 2) else DefaultRulesEngine.roundValue(rawS, 2)
                } else null
            }.distinct().sorted()
            if (strikes.isNotEmpty()) {
                val nearest = strikes.sortedBy { abs(it - strike) }.take(6).sorted()
                return "Strike ${DefaultRulesEngine.formatG(strike)} $optType not listed for $target. Nearest strikes in master: ${nearest.joinToString(", ") { DefaultRulesEngine.formatG(it) }}."
            }
        }
        return "No matching exact $target contract found in Angel One ${exchanges.first()}."
    }

    internal fun segmentAndTypesFor(category: String, symbol: String, isOption: Boolean): Pair<List<String>, List<String>> {
        val normSym = FyersSymbolMapper.normalizeUnderlying(symbol)
        val cat = category.trim().lowercase(Locale.US).replace('_', ' ')
        return when {
            normSym in MCX_SYMBOLS ->
                listOf("MCX") to listOf(if (isOption) "OPTFUT" else "FUTCOM")
            normSym in INDEX_BFO ->
                listOf("BFO") to listOf(if (isOption) "OPTIDX" else "FUTIDX")
            normSym in INDEX_NFO ->
                listOf("NFO") to listOf(if (isOption) "OPTIDX" else "FUTIDX")
            cat == "mcx" ->
                listOf("MCX") to listOf(if (isOption) "OPTFUT" else "FUTCOM")
            else ->
                listOf("NFO") to listOf(if (isOption) "OPTSTK" else "FUTSTK")
        }
    }

    private suspend fun autoResolveAngelInstrument(
        item: SignalJoinedRow,
        category: String,
        symbol: String,
        allowNetworkResolution: Boolean = true
    ): String? {
        if (symbol.isBlank()) return null
        val strike = item.strikePrice
        val optType = (item.optionType ?: "").trim().uppercase(Locale.US)
        val isOption = strike != null && strike > 0.0 && optType in setOf("CE", "PE")
        val (exchanges, instTypes) = segmentAndTypesFor(category, symbol, isOption)

        val refDate = TimeUtils.notificationInstant(item.notificationTime, item.receivedAt)
            .atOffset(istZone).toLocalDate()

        val hintExpiry = Regex("[^A-Z0-9]").replace((item.expiryDate ?: "").uppercase(Locale.US), "")
        val (lockedExp, targetMonth) = effectiveExpiryConstraint(item)
        val hasStrictExpiry = lockedExp != null || targetMonth != null || hintExpiry.any { it.isDigit() }
        data class ScoredRow(val hintMatch: Boolean, val isActive: Boolean, val expDate: LocalDate, val row: InstrumentEntity)

        fun scoreCandidates(rows: List<InstrumentEntity>): List<ScoredRow> = rows.mapNotNull { r ->
            val expStr = (r.expiry ?: "").trim().uppercase(Locale.US)
            val expClean = Regex("[^A-Z0-9]").replace(expStr, "")
            val expDate = parseMasterExpiry(expStr) ?: return@mapNotNull null
            val hintMatch = when {
                lockedExp != null -> expDate == lockedExp
                targetMonth != null -> java.time.YearMonth.from(expDate) == targetMonth
                else -> hintExpiry.isNotEmpty() && (hintExpiry in expClean || expClean in hintExpiry)
            }
            ScoredRow(hintMatch, !expDate.isBefore(refDate), expDate, r)
        }

        var targetSymbols = extractSymbolCandidates(symbol, exchanges, instTypes)
        var candidates = emptyList<InstrumentEntity>()
        for (ts in targetSymbols) {
            candidates = queryAngelCandidates(ts, exchanges, instTypes, isOption, strike, optType)
            if (candidates.isNotEmpty()) break
        }
        var scored = scoreCandidates(candidates)
        val needsFreshCandidates = candidates.isEmpty() ||
            (hasStrictExpiry && scored.none { it.hintMatch }) ||
            (!hasStrictExpiry && scored.isNotEmpty() && scored.none { it.isActive })

        if (needsFreshCandidates && allowNetworkResolution) {
            try {
                val live = liveSearchAngelContract(item, exchanges, instTypes, targetSymbols.first(), isOption, strike, optType, refDate)
                if (live != null) return live
            } catch (_: Exception) {
            }
        }

        if (needsFreshCandidates && allowNetworkResolution && maybeRefreshAngelMaster()) {
            targetSymbols = extractSymbolCandidates(symbol, exchanges, instTypes)
            for (ts in targetSymbols) {
                candidates = queryAngelCandidates(ts, exchanges, instTypes, isOption, strike, optType)
                if (candidates.isNotEmpty()) break
            }
            scored = scoreCandidates(candidates)
        }

        if (candidates.isEmpty()) return null

        if (scored.isEmpty()) {
            if (hasStrictExpiry) return null
            val pick = candidates.first()
            return "${pick.exchangeSegment}:${pick.instrumentToken}"
        }
        val best = if (hasStrictExpiry) {
            val strict = scored.filter { it.hintMatch }
            if (strict.isEmpty()) return null
            val strictActive = strict.filter { it.isActive }
            if (strictActive.isNotEmpty()) strictActive.minBy { it.expDate }.row else strict.maxBy { it.expDate }.row
        } else {
            val active = scored.filter { it.isActive }
            if (active.isEmpty()) return null
            active.minBy { it.expDate }.row
        }
        return "${best.exchangeSegment}:${best.instrumentToken}"
    }

    suspend fun storeCandles(candles: List<Candle>, nowInstant: Instant = Instant.now()): Int {
        if (candles.isEmpty()) return 0
        val nowIso = nowInstant.toString()
        val formingCutoff = nowInstant.minus(Duration.ofMinutes(FORMING_BAR_WINDOW_MINUTES))
        val historicalOrMirror = mutableListOf<MarketCandleEntity>()
        val recentPrimary = mutableListOf<MarketCandleEntity>()

        for (c in candles) {
            val normalizedSymbol = normalizeCacheSymbol(c.provider, c.symbol)
            val entity = MarketCandleEntity(
                provider = c.provider,
                symbol = normalizedSymbol,
                exchange = c.exchange,
                interval = c.interval,
                candleTimestamp = c.candleTimestamp,
                timeframe = c.interval,
                candleTime = c.candleTimestamp,
                open = c.open,
                high = c.high,
                low = c.low,
                close = c.close,
                volume = c.volume,
                retrievedAt = nowIso
            )
            val barDt = TimeUtils.parseUtcInstant(c.candleTimestamp)
            val isRecentForming = barDt != null && !barDt.isBefore(formingCutoff)
            // Upsert recent/forming bars so mid-minute partial OHLC gets finalized,
            // but never let a Binance SPOT_MIRROR fallback overwrite an existing USD-M bar.
            if (isRecentForming && !c.exchange.equals("SPOT_MIRROR", ignoreCase = true)) {
                recentPrimary += entity
            } else {
                historicalOrMirror += entity
            }
        }

        val market = db.marketDao()
        var storedCount = 0
        if (historicalOrMirror.isNotEmpty()) {
            storedCount += market.insertCandlesIgnore(historicalOrMirror).count { it > 0 }
        }
        if (recentPrimary.isNotEmpty()) {
            storedCount += market.insertCandlesReplace(recentPrimary).count { it > 0 }
        }
        if (storedCount > 0) {
            val firstNorm = normalizeCacheSymbol(candles.first().provider, candles.first().symbol)
            val prefix = "${candles.first().provider}|$firstNorm|"
            emptyRangeCache.keys.removeIf { it.startsWith(prefix) }
            eventBus.emit(AppEvent("market.cache.changed", null, "stored", "${candles.first().provider}:$firstNorm", nowIso))
        }
        return storedCount
    }

    suspend fun recordApiCall(
        provider: String,
        endpoint: String,
        status: String,
        httpCode: Int? = null,
        errorCategory: String = "ok",
        creditsUsed: Double = 0.0,
        candlesReturned: Int = 0,
        error: String? = null,
        requestKey: String? = null
    ) {
        val now = TimeUtils.utcNowIso()
        val safeErr = error?.let { ProviderErrorClassifier.sanitize(it) }
        db.marketDao().insertApiRequestLog(
            ApiRequestLogEntity(
                provider = provider,
                endpoint = endpoint,
                requestedAt = now,
                completedAt = now,
                status = status,
                creditsUsed = creditsUsed,
                candlesReturned = candlesReturned,
                error = safeErr,
                requestKey = requestKey,
                httpCode = httpCode,
                errorCategory = errorCategory
            )
        )
        if (status != "success") {
            eventBus.emit(AppEvent("api.health.changed", null, errorCategory, "$provider: ${safeErr ?: errorCategory}", now))
        }
    }

    private suspend fun logFailoverEvent(
        provider: String,
        fromSlot: String,
        toSlot: String,
        category: String,
        reason: String?
    ) {
        val now = TimeUtils.utcNowIso()
        val safeReason = ProviderErrorClassifier.sanitize(reason).ifBlank { category }
        db.coreDao().insertSystemLog(
            SystemLogEntity(
                createdAt = now,
                severity = "WARNING",
                source = provider,
                message = "Auto-failover ($fromSlot -> $toSlot) triggered after $category: $safeReason"
            )
        )
        eventBus.emit(AppEvent("api.health.changed", null, "failover", "$provider switched $fromSlot -> $toSlot", now))
    }

    suspend fun fetchTwelveDataWithFailover(
        tdSym: String,
        interval: String,
        start: Instant?,
        end: Instant?,
        configMap: Map<String, Any?>
    ): Triple<List<Candle>, Double, String> {
        val secrets = secretStore.getProviderSecrets("twelve_data")
        val accounts = failover.twelveDataAccounts(secrets)
        if (accounts.isEmpty()) {
            recordApiCall("twelve_data", "/time_series", "error", null, "auth_error", 0.0, 0, "Twelve Data API key is not configured.", tdSym)
            throw ProviderError("Twelve Data API key is not configured.", null, "auth_error")
        }
        val (candidates, pausedErr) = failover.selectOrderedAccounts("twelve_data", accounts) { it.slot }
        if (pausedErr != null || candidates.isEmpty()) {
            throw pausedErr ?: ProviderError("Twelve Data accounts temporarily paused.", 429, "rate_limited")
        }

        var lastErr: ProviderError? = null
        for (i in candidates.indices) {
            val acc = candidates[i]
            val reqTag = "$tdSym [${acc.slot}]"
            try {
                val (fetched, credits) = executeWithRateLimitRetry {
                    rateLimiter.acquire("twelve_data:candles:${acc.slot}", ProviderRateLimiter.TWELVE_DATA_SPACING_MS)
                    providers.fetchTwelveDataCandles(tdSym, interval, start, end, configMap, acc.apiKey)
                }
                failover.recordSlotSuccess("twelve_data", acc.slot)
                recordApiCall("twelve_data", "/time_series", "success", 200, "ok", credits, fetched.size, null, reqTag)
                return Triple(fetched, credits, acc.slot)
            } catch (e: ProviderError) {
                recordApiCall("twelve_data", "/time_series", "error", e.httpCode, e.category, 0.0, 0, "[${acc.slot}] ${e.message}", reqTag)
                failover.recordSlotFailure("twelve_data", acc.slot, e.category, e.httpCode, e.message)
                lastErr = e
                if (i + 1 < candidates.size && failover.shouldFailover(e.category, e.httpCode)) {
                    logFailoverEvent("twelve_data", acc.slot, candidates[i + 1].slot, e.category, e.message)
                    continue
                }
                throw e
            } catch (e: Exception) {
                val cat = ProviderErrorClassifier.classify(null, e.message, e is java.io.IOException)
                recordApiCall("twelve_data", "/time_series", "error", null, cat, 0.0, 0, "[${acc.slot}] ${e.message}", reqTag)
                failover.recordSlotFailure("twelve_data", acc.slot, cat, null, e.message)
                val pe = ProviderError(e.message ?: "Twelve Data fetch failed", null, cat)
                lastErr = pe
                if (i + 1 < candidates.size && failover.shouldFailover(cat, null)) {
                    logFailoverEvent("twelve_data", acc.slot, candidates[i + 1].slot, cat, e.message)
                    continue
                }
                throw pe
            }
        }
        throw lastErr ?: ProviderError("Twelve Data fetch failed across all accounts.", null, "provider_error")
    }

    suspend fun fetchAngelCandlesWithFailover(
        exchange: String,
        token: String,
        interval: String,
        fromStr: String,
        toStr: String,
        requestKey: String = "$exchange:$token"
    ): Pair<List<Candle>, String> {
        val secrets = secretStore.getProviderSecrets("angel_one")
        val accounts = failover.angelOneAccounts(secrets)
        if (accounts.isEmpty()) {
            recordApiCall("angel_one", "/historical/getCandleData", "error", null, "auth_error", 0.0, 0, "Angel One is not configured.", requestKey)
            throw ProviderError("Angel One is not configured.", null, "auth_error")
        }
        val (candidates, pausedErr) = failover.selectOrderedAccounts("angel_one", accounts) { it.slot }
        if (pausedErr != null || candidates.isEmpty()) {
            throw pausedErr ?: ProviderError("Angel One accounts temporarily paused.", 429, "rate_limited")
        }

        var lastErr: ProviderError? = null
        for (i in candidates.indices) {
            val acc = candidates[i]
            val slotBucket = ProviderRateLimiter.angelSlotBucket(acc.slot)
            val reqTag = "$requestKey [${acc.slot}]"
            try {
                val fetched = executeWithRateLimitRetry {
                    var jwt = authenticateAngelSlot(acc)
                    rateLimiter.acquire(slotBucket, ProviderRateLimiter.ANGEL_HISTORICAL_SPACING_MS)
                    failover.checkAndRecordAngelRequest(acc.slot)?.let { throw it }
                    try {
                        providers.fetchAngelCandles(jwt, acc.apiKey, exchange, token, interval, fromStr, toStr)
                    } catch (e: ProviderError) {
                        val msg = e.message.orEmpty()
                        if ("Invalid Token" in msg || "401" in msg || "AG8001" in msg) {
                            jwt = authenticateAngelSlot(acc, forceRefresh = true)
                            rateLimiter.acquire(slotBucket, ProviderRateLimiter.ANGEL_HISTORICAL_SPACING_MS)
                            failover.checkAndRecordAngelRequest(acc.slot)?.let { throw it }
                            providers.fetchAngelCandles(jwt, acc.apiKey, exchange, token, interval, fromStr, toStr)
                        } else {
                            throw e
                        }
                    }
                }
                failover.recordSlotSuccess("angel_one", acc.slot)
                recordApiCall("angel_one", "/historical/getCandleData", "success", 200, "ok", 1.0, fetched.size, null, reqTag)
                return fetched to acc.slot
            } catch (e: ProviderError) {
                recordApiCall("angel_one", "/historical/getCandleData", "error", e.httpCode, e.category, 1.0, 0, "[${acc.slot}] ${e.message}", reqTag)
                failover.recordSlotFailure("angel_one", acc.slot, e.category, e.httpCode, e.message)
                lastErr = e
                if (i + 1 < candidates.size && failover.shouldFailover(e.category, e.httpCode)) {
                    logFailoverEvent("angel_one", acc.slot, candidates[i + 1].slot, e.category, e.message)
                    continue
                }
                throw e
            } catch (e: Exception) {
                val cat = ProviderErrorClassifier.classify(null, e.message, e is java.io.IOException)
                recordApiCall("angel_one", "/historical/getCandleData", "error", null, cat, 0.0, 0, "[${acc.slot}] ${e.message}", reqTag)
                failover.recordSlotFailure("angel_one", acc.slot, cat, null, e.message)
                val pe = ProviderError(e.message ?: "Angel One fetch failed", null, cat)
                lastErr = pe
                if (i + 1 < candidates.size && failover.shouldFailover(cat, null)) {
                    logFailoverEvent("angel_one", acc.slot, candidates[i + 1].slot, cat, e.message)
                    continue
                }
                throw pe
            }
        }
        throw lastErr ?: ProviderError("Angel One fetch failed across all accounts.", null, "provider_error")
    }

    /**
     * Returns a usable daily FYERS access token for [acc]. Automatically generates/refreshes via
     * FYERS TOTP + PIN + validate-authcode when auto-login credentials are configured and the
     * token is missing, stale past the 6:30 AM IST daily reset, or [forceRefresh] is true.
     * Preserves manual `access_token` fallback when auto-login fields are not configured.
     */
    suspend fun ensureFyersAccessToken(
        acc: FyersAccount,
        configMap: Map<String, Any?> = emptyMap(),
        forceRefresh: Boolean = false
    ): Pair<String, String> {
        if (!forceRefresh && acc.accessToken.isNotBlank() &&
            !(acc.hasAutoLoginConfig && failover.isFyersTokenStale(acc.accessTokenGeneratedAt))
        ) {
            return acc.accessToken to acc.accessTokenGeneratedAt
        }
        if (!acc.hasAutoLoginConfig) {
            if (!forceRefresh && acc.accessToken.isNotBlank()) {
                return acc.accessToken to acc.accessTokenGeneratedAt
            }
            throw ProviderError(
                "FYERS (${acc.slot}) access token is missing or expired. Paste a daily Access Token or configure Secret ID, TOTP Secret, PIN, User ID, and Redirect URL.",
                401,
                "auth_error"
            )
        }

        return fyersAuthMutex.withLock {
            val latestSecrets = secretStore.getProviderSecrets("fyers")
            val latestAcc = failover.fyersAccounts(latestSecrets).firstOrNull { it.slot == acc.slot } ?: acc
            if (latestAcc.accessToken.isNotBlank() && !failover.isFyersTokenStale(latestAcc.accessTokenGeneratedAt)) {
                if (!forceRefresh || latestAcc.accessToken != acc.accessToken) {
                    return@withLock latestAcc.accessToken to latestAcc.accessTokenGeneratedAt
                }
            }
            failover.canAttemptFyersAuth(acc.slot)?.let { throw it }

            try {
                val (newToken, generatedAt) = providers.authenticateFyers(latestAcc.toSecretsMap(), configMap)
                persistFyersTokenAndClearCooldown(acc.slot, newToken, generatedAt)
                recordApiCall("fyers", "/api/v3/validate-authcode", "success", 200, "ok", 0.0, 0, null, "auth [${acc.slot}]")
                newToken to generatedAt
            } catch (e: ProviderError) {
                failover.recordFyersAuthFailure(acc.slot, e.category, e.message)
                recordApiCall("fyers", "/api/v3/validate-authcode", "error", e.httpCode, e.category, 0.0, 0, "[${acc.slot}] ${e.message}", "auth [${acc.slot}]")
                throw e
            } catch (e: Exception) {
                val cat = ProviderErrorClassifier.classify(null, e.message, e is java.io.IOException, isAuthEndpoint = true)
                failover.recordFyersAuthFailure(acc.slot, cat, e.message)
                recordApiCall("fyers", "/api/v3/validate-authcode", "error", null, cat, 0.0, 0, "[${acc.slot}] ${e.message}", "auth [${acc.slot}]")
                throw ProviderError(e.message ?: "FYERS auto-login failed", null, cat)
            }
        }
    }

    /**
     * Exchanges an OAuth `auth_code` (or full redirect URL containing `auth_code=`) directly
     * via `POST /api/v3/validate-authcode`, persists the resulting daily `access_token` and
     * `access_token_generated_at` in [SecretStore], and resets FYERS slot cooldowns.
     */
    suspend fun exchangeAndStoreFyersAuthCode(
        slot: String,
        authCodeOrRedirectUrl: String,
        configMap: Map<String, Any?> = emptyMap()
    ): Pair<String, String> {
        val normSlot = if (slot.equals(ProviderFailoverManager.SLOT_BACKUP, ignoreCase = true)) {
            ProviderFailoverManager.SLOT_BACKUP
        } else {
            ProviderFailoverManager.SLOT_PRIMARY
        }
        val secrets = secretStore.getProviderSecrets("fyers")
        val appId = if (normSlot == ProviderFailoverManager.SLOT_BACKUP) {
            secrets["backup_app_id"].orEmpty()
        } else {
            secrets["app_id"].orEmpty()
        }
        val secretId = if (normSlot == ProviderFailoverManager.SLOT_BACKUP) {
            secrets["backup_secret_id"].orEmpty()
        } else {
            secrets["secret_id"].orEmpty()
        }
        if (appId.isBlank() || secretId.isBlank()) {
            val label = if (normSlot == ProviderFailoverManager.SLOT_BACKUP) "Backup" else "Primary"
            throw ProviderError("FYERS $label App ID and Secret ID are required before exchanging auth_code.", null, "auth_error")
        }

        return fyersAuthMutex.withLock {
            try {
                val (newToken, generatedAt) = providers.exchangeFyersAuthCode(
                    appId = appId,
                    secretId = secretId,
                    authCodeOrRedirectUrl = authCodeOrRedirectUrl,
                    config = configMap
                )
                persistFyersTokenAndClearCooldown(normSlot, newToken, generatedAt)
                recordApiCall("fyers", "/api/v3/validate-authcode", "success", 200, "ok", 0.0, 0, null, "oauth [$normSlot]")
                newToken to generatedAt
            } catch (e: ProviderError) {
                recordApiCall("fyers", "/api/v3/validate-authcode", "error", e.httpCode, e.category, 0.0, 0, "[$normSlot] ${e.message}", "oauth [$normSlot]")
                throw e
            } catch (e: Exception) {
                val cat = ProviderErrorClassifier.classify(null, e.message, e is java.io.IOException, isAuthEndpoint = true)
                recordApiCall("fyers", "/api/v3/validate-authcode", "error", null, cat, 0.0, 0, "[$normSlot] ${e.message}", "oauth [$normSlot]")
                throw ProviderError(e.message ?: "FYERS auth_code exchange failed", null, cat)
            }
        }
    }

    private fun persistFyersTokenAndClearCooldown(slot: String, newToken: String, generatedAt: String) {
        val updates = if (slot == ProviderFailoverManager.SLOT_BACKUP) {
            mapOf(
                "backup_access_token" to newToken,
                "backup_access_token_generated_at" to generatedAt
            )
        } else {
            mapOf(
                "access_token" to newToken,
                "access_token_generated_at" to generatedAt
            )
        }
        secretStore.putProviderSecrets("fyers", updates)
        failover.recordFyersAuthSuccess(slot)
    }

    /**
     * Fetches historical candles from FYERS API v3 (`GET /data/history`) across configured
     * Primary/Backup accounts with per-slot pacing (1250ms+), local per-minute/per-day quota
     * guarding, automatic daily token generation/refresh on expiry, and NO tight retry loop on `-429`/429.
     */
    suspend fun fetchFyersCandlesWithFailover(
        fyersSymbol: String,
        resolution: String,
        start: Instant,
        end: Instant,
        configMap: Map<String, Any?> = emptyMap(),
        requestKey: String = fyersSymbol
    ): Pair<List<Candle>, String> {
        val secrets = secretStore.getProviderSecrets("fyers")
        val accounts = failover.fyersAccounts(secrets)
        if (accounts.isEmpty()) {
            recordApiCall("fyers", "/data/history", "error", null, "auth_error", 0.0, 0, "FYERS App ID / Access Token not configured.", requestKey)
            throw ProviderError("FYERS App ID and daily Access Token (or auto-login credentials) are not configured.", null, "auth_error")
        }
        val (candidates, pausedErr) = failover.selectOrderedAccounts("fyers", accounts) { it.slot }
        if (pausedErr != null || candidates.isEmpty()) {
            throw pausedErr ?: ProviderError("FYERS accounts temporarily paused.", 429, "rate_limited")
        }

        var lastErr: ProviderError? = null
        for (i in candidates.indices) {
            val acc = candidates[i]
            val slotBucket = ProviderRateLimiter.fyersSlotBucket(acc.slot)
            val reqTag = "$requestKey [${acc.slot}]"
            try {
                var token = ensureFyersAccessToken(acc, configMap, forceRefresh = false).first
                rateLimiter.acquire(slotBucket, ProviderRateLimiter.FYERS_HISTORICAL_SPACING_MS)
                failover.checkAndRecordFyersRequest(acc.slot)?.let { throw it }
                val fetched = try {
                    providers.fetchFyersCandles(
                        symbol = fyersSymbol,
                        resolution = resolution,
                        start = start,
                        end = end,
                        config = configMap,
                        appId = acc.appId,
                        accessToken = token
                    )
                } catch (e: ProviderError) {
                    if (e.category == "auth_error" && acc.hasAutoLoginConfig) {
                        token = ensureFyersAccessToken(acc, configMap, forceRefresh = true).first
                        rateLimiter.acquire(slotBucket, ProviderRateLimiter.FYERS_HISTORICAL_SPACING_MS)
                        failover.checkAndRecordFyersRequest(acc.slot)?.let { throw it }
                        providers.fetchFyersCandles(
                            symbol = fyersSymbol,
                            resolution = resolution,
                            start = start,
                            end = end,
                            config = configMap,
                            appId = acc.appId,
                            accessToken = token
                        )
                    } else {
                        throw e
                    }
                }
                failover.recordSlotSuccess("fyers", acc.slot)
                recordApiCall("fyers", "/data/history", "success", 200, "ok", 1.0, fetched.size, null, reqTag)
                return fetched to acc.slot
            } catch (e: ProviderError) {
                recordApiCall("fyers", "/data/history", "error", e.httpCode, e.category, 0.0, 0, "[${acc.slot}] ${e.message}", reqTag)
                failover.recordSlotFailure("fyers", acc.slot, e.category, e.httpCode, e.message)
                lastErr = e
                if (i + 1 < candidates.size && failover.shouldFailover(e.category, e.httpCode)) {
                    logFailoverEvent("fyers", acc.slot, candidates[i + 1].slot, e.category, e.message)
                    continue
                }
                throw e
            } catch (e: Exception) {
                val cat = ProviderErrorClassifier.classify(null, e.message, e is java.io.IOException)
                recordApiCall("fyers", "/data/history", "error", null, cat, 0.0, 0, "[${acc.slot}] ${e.message}", reqTag)
                failover.recordSlotFailure("fyers", acc.slot, cat, null, e.message)
                val pe = ProviderError(e.message ?: "FYERS fetch failed", null, cat)
                lastErr = pe
                if (i + 1 < candidates.size && failover.shouldFailover(cat, null)) {
                    logFailoverEvent("fyers", acc.slot, candidates[i + 1].slot, cat, e.message)
                    continue
                }
                throw pe
            }
        }
        throw lastErr ?: ProviderError("FYERS fetch failed across all accounts.", null, "provider_error")
    }

    private suspend fun fetchProviderRange(
        provider: String,
        resolvedSym: String,
        cacheSym: String,
        fetchStart: Instant,
        fetchEnd: Instant,
        item: SignalJoinedRow?
    ): Int {
        if (!fetchEnd.isAfter(fetchStart.plusSeconds(30))) return 0
        val intervalLabel = when (provider) {
            "binance" -> "1m"
            "twelve_data" -> "1min"
            "fyers" -> "1"
            else -> "ONE_MINUTE"
        }
        val normStart = TimeUtils.truncateToMinute(fetchStart)
        val normEnd = TimeUtils.truncateToMinute(fetchEnd)
        val emptyKey = "$provider|$cacheSym|$intervalLabel|$normStart|$normEnd"
        val nowInstant = Instant.now()
        emptyRangeCache[emptyKey]?.let { expiry ->
            if (nowInstant.isBefore(expiry)) {
                return 0
            } else {
                emptyRangeCache.remove(emptyKey, expiry)
            }
        }
        return runDeduplicatedFetch(provider, resolvedSym, intervalLabel, fetchStart, fetchEnd) {
            val integration = db.coreDao().getIntegration(provider)
            val configMap = integration?.let { jsonObjectToMap(it.configJson) } ?: emptyMap()

            val candles: List<Candle> = when (provider) {
                "binance" -> {
                    try {
                        rateLimiter.acquire("binance:klines", ProviderRateLimiter.BINANCE_SPACING_MS)
                        val fetched = providers.fetchBinanceCandles(cacheSym, "1m", fetchStart, fetchEnd, configMap)
                        recordApiCall("binance", "/fapi/v1/klines", "success", 200, "ok", 0.0, fetched.size, null, cacheSym)
                        fetched
                    } catch (e: ProviderError) {
                        recordApiCall("binance", "/fapi/v1/klines", "error", e.httpCode, e.category, 0.0, 0, e.message, cacheSym)
                        throw e
                    } catch (e: Exception) {
                        val cat = ProviderErrorClassifier.classify(null, e.message, e is java.io.IOException)
                        recordApiCall("binance", "/fapi/v1/klines", "error", null, cat, 0.0, 0, e.message, cacheSym)
                        throw ProviderError(e.message ?: "Binance fetch failed", null, cat)
                    }
                }
                "twelve_data" -> {
                    if (cacheSym.isBlank()) {
                        throw ProviderError("Twelve Data cannot fetch candles: missing symbol.", null, "provider_error")
                    }
                    fetchTwelveDataRangeWithFuturesFallback(cacheSym, fetchStart, fetchEnd, configMap)
                }
                "fyers" -> {
                    if (resolvedSym.startsWith(FYERS_UNRESOLVED_PREFIX) || ":" !in resolvedSym) {
                        val errMsg = resolvedSym.removePrefix(FYERS_UNRESOLVED_PREFIX)
                            .ifBlank { "Unable to resolve FYERS contract symbol for $resolvedSym." }
                        recordApiCall("fyers", "/data/history", "error", null, "provider_error", 0.0, 0, errMsg, item?.symbol ?: resolvedSym)
                        throw ProviderError(errMsg, null, "provider_error")
                    }
                    val windows = sliceTimeWindow(fetchStart, fetchEnd, Duration.ofDays(FYERS_1M_CHUNK_DAYS))
                    val collected = mutableListOf<Candle>()
                    for (w in windows) {
                        val (fetched, _) = fetchFyersCandlesWithFailover(
                            fyersSymbol = resolvedSym,
                            resolution = "1",
                            start = w.first,
                            end = w.second,
                            configMap = configMap,
                            requestKey = resolvedSym
                        )
                        collected += fetched.map { it.copy(symbol = cacheSym) }
                    }
                    collected
                }
                else -> {
                    if (":" !in resolvedSym) {
                        val errMsg = if (item != null) {
                            val cat = (item.category ?: "").trim().lowercase(Locale.US)
                            describeMissingContract(item, cat, resolvedSym)
                        } else {
                            "No matching contract found in Angel One for $resolvedSym."
                        }
                        recordApiCall("angel_one", "/historical/getCandleData", "error", null, "provider_error", 0.0, 0, errMsg, resolvedSym)
                        throw ProviderError(errMsg)
                    }
                    val (exchange, token) = resolvedSym.split(":", limit = 2)
                    val windows = sliceTimeWindow(fetchStart, fetchEnd, Duration.ofDays(ANGEL_ONE_1M_CHUNK_DAYS))
                    val collected = mutableListOf<Candle>()
                    for ((idx, w) in windows.withIndex()) {
                        val fromStr = angelDateFmt.format(w.first)
                        val toStr = angelDateFmt.format(w.second)
                        collected += fetchAngelCandlesWithFailover(exchange, token, "ONE_MINUTE", fromStr, toStr, resolvedSym).first
                        if (idx + 1 < windows.size) delay(120)
                    }
                    collected
                }
            }
            if (candles.isEmpty()) {
                val nowDone = Instant.now()
                if (normEnd.isBefore(nowDone.minus(Duration.ofMinutes(10)))) {
                    if (emptyRangeCache.size >= EMPTY_RANGE_CACHE_MAX) {
                        emptyRangeCache.entries.removeIf { !nowDone.isBefore(it.value) }
                        if (emptyRangeCache.size >= EMPTY_RANGE_CACHE_MAX) emptyRangeCache.clear()
                    }
                    val ttlMins = if (normEnd.isBefore(nowDone.minus(Duration.ofHours(2)))) {
                        EMPTY_RANGE_HIST_TTL_MINS
                    } else {
                        EMPTY_RANGE_RECENT_TTL_MINS
                    }
                    emptyRangeCache[emptyKey] = nowDone.plus(Duration.ofMinutes(ttlMins))
                }
                0
            } else {
                storeCandles(candles)
                candles.size
            }
        }
    }

    internal fun findInteriorGapWindows(
        provider: String,
        cachedTimestamps: List<String>,
        rangeStart: Instant,
        rangeEnd: Instant,
        exchange: String = "",
        maxWindows: Int = 4
    ): List<Pair<Instant, Instant>> {
        if (!rangeEnd.isAfter(rangeStart.plusSeconds(120))) return emptyList()
        val parsed = cachedTimestamps.mapNotNull { TimeUtils.parseUtcInstant(it) }.sorted()
        val is24x7 = provider == "binance"

        if (parsed.isEmpty()) {
            return if (is24x7 || isWithinTradingSession(provider, rangeStart, exchange) || isWithinTradingSession(provider, rangeEnd, exchange)) {
                listOf(rangeStart to rangeEnd)
            } else {
                emptyList()
            }
        }

        val rawGaps = mutableListOf<Pair<Instant, Instant>>()
        val first = parsed.first()
        if (Duration.between(rangeStart, first).toMinutes() > 2) {
            if (is24x7 || isSameSessionInteriorGap(provider, rangeStart, first, exchange)) {
                rawGaps += rangeStart to first
            }
        }

        for (i in 0 until parsed.size - 1) {
            val prev = parsed[i]
            val next = parsed[i + 1]
            val gapMins = Duration.between(prev, next).toMinutes()
            if (gapMins <= 2) continue
            if (is24x7) {
                rawGaps += prev.plusSeconds(60) to next
            } else if (isSameSessionInteriorGap(provider, prev, next, exchange)) {
                rawGaps += prev.plusSeconds(60) to next
            }
        }

        val last = parsed.last()
        if (Duration.between(last, rangeEnd).toMinutes() > 2) {
            if (is24x7 || isSameSessionInteriorGap(provider, last, rangeEnd, exchange)) {
                rawGaps += last.plusSeconds(60) to rangeEnd
            }
        }

        if (rawGaps.isEmpty()) return emptyList()

        // Merge nearby gap windows (<= 5 min apart) and cap requests per cycle
        val merged = mutableListOf<Pair<Instant, Instant>>()
        for (g in rawGaps) {
            val prev = merged.lastOrNull()
            if (prev != null && !g.first.isAfter(prev.second.plus(Duration.ofMinutes(5)))) {
                merged[merged.lastIndex] = prev.first to maxOf(prev.second, g.second)
            } else {
                merged += g
            }
        }
        return merged.take(maxWindows)
    }

    internal fun isWithinTradingSession(provider: String, dt: Instant, exchange: String = ""): Boolean {
        return when (provider) {
            "angel_one", "fyers" -> {
                val zdt = dt.atZone(istZone)
                val dow = zdt.dayOfWeek
                if (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY) return false
                val t = zdt.toLocalTime()
                if (exchange.equals("MCX", ignoreCase = true)) {
                    !t.isBefore(LocalTime.of(9, 0)) && !t.isAfter(LocalTime.of(23, 55))
                } else {
                    !t.isBefore(LocalTime.of(9, 15)) && !t.isAfter(LocalTime.of(15, 30))
                }
            }
            "twelve_data" -> {
                val zdt = dt.atZone(ZoneOffset.UTC)
                val dow = zdt.dayOfWeek
                val hour = zdt.hour
                when (dow) {
                    DayOfWeek.SATURDAY -> false
                    // Forex & Spot Metals (e.g. XAU/USD) open Sunday ~22:00 UTC (03:30 IST Monday)
                    // and trade continuously until Friday ~22:00 UTC.
                    DayOfWeek.SUNDAY -> hour >= 22
                    DayOfWeek.FRIDAY -> hour < 22
                    else -> true
                }
            }
            else -> true
        }
    }

    private fun spansTwelveDataWeekendClose(start: Instant, end: Instant): Boolean {
        val sDate = start.atZone(ZoneOffset.UTC).toLocalDate()
        val eDate = end.atZone(ZoneOffset.UTC).toLocalDate()
        var cursor = sDate
        while (!cursor.isAfter(eDate)) {
            if (cursor.dayOfWeek == DayOfWeek.SATURDAY) return true
            cursor = cursor.plusDays(1)
        }
        return false
    }

    /**
     * Daily COMEX/Forex spot rollover break (~60m between ~20:45 UTC and ~23:15 UTC)
     * where Twelve Data & Yahoo Futures naturally produce no 1m bars.
     */
    internal fun isTwelveDataDailyRolloverBreak(start: Instant, end: Instant): Boolean {
        val gapMins = Duration.between(start, end).toMinutes()
        if (gapMins !in 40L..95L) return false
        val sUtc = start.atZone(ZoneOffset.UTC)
        val eUtc = end.atZone(ZoneOffset.UTC)
        if (sUtc.toLocalDate() != eUtc.toLocalDate()) return false
        val sMin = sUtc.hour * 60 + sUtc.minute
        val eMin = eUtc.hour * 60 + eUtc.minute
        return sMin in (20 * 60 + 45)..(22 * 60 + 15) &&
            eMin in (21 * 60 + 45)..(23 * 60 + 15)
    }

    private fun isSameSessionInteriorGap(provider: String, start: Instant, end: Instant, exchange: String = ""): Boolean {
        val gapMins = Duration.between(start, end).toMinutes()
        if (gapMins <= 2) return false
        return when (provider) {
            "angel_one", "fyers" -> {
                if (gapMins > 240) return false
                val sIst = start.atZone(istZone)
                val eIst = end.atZone(istZone)
                sIst.toLocalDate() == eIst.toLocalDate() &&
                    isWithinTradingSession(provider, start, exchange) &&
                    isWithinTradingSession(provider, end, exchange)
            }
            "twelve_data" -> {
                // Twelve Data Forex/Spot Metals trade 24x5 across 00:00 UTC midnight;
                // skip weekend closures (Friday night -> Sunday night UTC) and daily ~1h rollover breaks.
                if (gapMins > TWELVE_DATA_CHUNK_MINUTES) return false
                if (isTwelveDataDailyRolloverBreak(start, end)) return false
                !spansTwelveDataWeekendClose(start, end) &&
                    isWithinTradingSession(provider, start, exchange) &&
                    isWithinTradingSession(provider, end, exchange)
            }
            else -> gapMins <= 240
        }
    }

    /**
     * Returns true when [now] is outside trading hours for a session-based market AND [maxDt]
     * already reaches the end of the most recent trading session, avoiding redundant closed-market fetches.
     */
    internal fun isClosedMarketAlreadyCovered(provider: String, exchange: String, maxDt: Instant, now: Instant): Boolean {
        return when (provider) {
            "angel_one", "fyers" -> {
                val nowIst = now.atZone(istZone)
                val isMcx = exchange.equals("MCX", ignoreCase = true)
                val closeTime = if (isMcx) LocalTime.of(23, 50) else LocalTime.of(15, 25)
                val openTime = if (isMcx) LocalTime.of(9, 0) else LocalTime.of(9, 15)
                val dow = nowIst.dayOfWeek
                val lastSessionDate = when {
                    dow == DayOfWeek.SATURDAY -> nowIst.toLocalDate().minusDays(1)
                    dow == DayOfWeek.SUNDAY -> nowIst.toLocalDate().minusDays(2)
                    nowIst.toLocalTime().isBefore(openTime) -> {
                        val prev = nowIst.toLocalDate().minusDays(1)
                        if (prev.dayOfWeek == DayOfWeek.SUNDAY) prev.minusDays(2) else prev
                    }
                    nowIst.toLocalTime().isAfter(closeTime.plusMinutes(5)) -> nowIst.toLocalDate()
                    else -> return false // currently inside active trading session
                }
                val lastSessionEnd = lastSessionDate.atTime(closeTime).atZone(istZone).toInstant()
                !maxDt.isBefore(lastSessionEnd)
            }
            "twelve_data" -> {
                val nowUtc = now.atZone(ZoneOffset.UTC)
                val dow = nowUtc.dayOfWeek
                if (dow == DayOfWeek.SUNDAY && nowUtc.hour >= 22) return false
                if (dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY) return false
                val friday = if (dow == DayOfWeek.SATURDAY) nowUtc.toLocalDate().minusDays(1) else nowUtc.toLocalDate().minusDays(2)
                val fridayClose = friday.atTime(20, 55).atZone(ZoneOffset.UTC).toInstant()
                !maxDt.isBefore(fridayClose)
            }
            else -> false
        }
    }

    private suspend fun fetchExplicitOilFeed(
        feedId: String,
        fetchStart: Instant,
        fetchEnd: Instant,
        configMap: Map<String, Any?>
    ): List<Candle> {
        val option = OIL_FEED_OPTIONS.firstOrNull { it.id.equals(feedId, ignoreCase = true) }
            ?: throw ProviderError("Unknown crude oil feed: $feedId", null, "provider_error")

        if (option.source == "yahoo_finance") {
            val ticker = option.ticker
            var lastErr: ProviderError? = null
            var yfCandles: List<Candle> = emptyList()
            try {
                yfCandles = providers.fetchYahooFinanceCandles(ticker, "1m", fetchStart, fetchEnd)
            } catch (e: ProviderError) {
                lastErr = e
            } catch (e: Exception) {
                val cat = ProviderErrorClassifier.classify(null, e.message, e is java.io.IOException)
                lastErr = ProviderError(e.message ?: "Yahoo Finance fetch failed ($ticker)", null, cat)
            }

            // Yahoo 1m candles only cover ~7 days; automatically fall back to 5m for older signals
            if (yfCandles.isEmpty() && fetchStart.isBefore(Instant.now().minus(Duration.ofDays(6)))) {
                try {
                    val fiveMin = providers.fetchYahooFinanceCandles(ticker, "5m", fetchStart, fetchEnd)
                    if (fiveMin.isNotEmpty()) {
                        yfCandles = fiveMin.map { it.copy(interval = "1m") }
                        lastErr = null
                    }
                } catch (e: ProviderError) {
                    if (lastErr == null) lastErr = e
                } catch (e: Exception) {
                    if (lastErr == null) {
                        val cat = ProviderErrorClassifier.classify(null, e.message, e is java.io.IOException)
                        lastErr = ProviderError(e.message ?: "Yahoo Finance 5m fetch failed ($ticker)", null, cat)
                    }
                }
            }

            if (yfCandles.isNotEmpty()) {
                recordApiCall(
                    "yahoo_finance",
                    "/v8/finance/chart",
                    "success",
                    200,
                    "ok",
                    0.0,
                    yfCandles.size,
                    null,
                    "$ticker -> $feedId"
                )
                return yfCandles.map {
                    it.copy(
                        provider = "twelve_data",
                        symbol = feedId,
                        exchange = ticker
                    )
                }
            }
            if (lastErr != null) {
                recordApiCall(
                    "yahoo_finance",
                    "/v8/finance/chart",
                    "error",
                    lastErr.httpCode,
                    lastErr.category,
                    0.0,
                    0,
                    lastErr.message,
                    "$ticker -> $feedId"
                )
                throw lastErr
            }
            return emptyList()
        }

        // Strict Twelve Data feed (no silent fallback to unrelated tickers)
        val tdSym = option.ticker
        val windows = sliceTimeWindow(fetchStart, fetchEnd, Duration.ofMinutes(TWELVE_DATA_CHUNK_MINUTES))
        val collected = mutableListOf<Candle>()
        for ((idx, w) in windows.withIndex()) {
            val (fetched, _, _) = fetchTwelveDataWithFailover(tdSym, "1min", w.first, w.second, configMap)
            collected += fetched.map { it.copy(symbol = feedId, exchange = tdSym) }
            if (idx + 1 < windows.size) delay(120)
        }
        return collected
    }

    internal suspend fun fetchTwelveDataRangeWithFuturesFallback(
        rawSym: String,
        fetchStart: Instant,
        fetchEnd: Instant,
        configMap: Map<String, Any?>
    ): List<Candle> {
        val cacheSym = normalizeCacheSymbol("twelve_data", rawSym)
        if (cacheSym.isBlank()) {
            throw ProviderError("Twelve Data cannot fetch candles: missing symbol.", null, "provider_error")
        }
        if (cacheSym.startsWith(OIL_FEED_PREFIX, ignoreCase = true)) {
            return fetchExplicitOilFeed(cacheSym.uppercase(Locale.US), fetchStart, fetchEnd, configMap)
        }
        val tdCandidates = OkHttpMarketDataProviders.twelveDataCandidateSymbols(cacheSym)
        val futuresFallback = OkHttpMarketDataProviders.twelveDataFuturesFallbackSymbol(cacheSym)
        val windows = sliceTimeWindow(fetchStart, fetchEnd, Duration.ofMinutes(TWELVE_DATA_CHUNK_MINUTES))

        var lastErr: ProviderError? = null
        for ((candIdx, tdSym) in tdCandidates.withIndex()) {
            val collected = mutableListOf<Candle>()
            var candErr: ProviderError? = null
            try {
                for ((idx, w) in windows.withIndex()) {
                    val (fetched, _, _) = fetchTwelveDataWithFailover(tdSym, "1min", w.first, w.second, configMap)
                    collected += fetched.map { it.copy(symbol = cacheSym) }
                    if (idx + 1 < windows.size) delay(120)
                }
            } catch (e: ProviderError) {
                candErr = e
            } catch (e: Exception) {
                val cat = ProviderErrorClassifier.classify(null, e.message, e is java.io.IOException)
                candErr = ProviderError(e.message ?: "Twelve Data fetch failed", null, cat)
            }
            if (candErr == null && collected.isNotEmpty()) {
                return collected
            }
            if (candErr != null) {
                lastErr = candErr
                val tryNextAlias = candIdx + 1 < tdCandidates.size &&
                    (candErr.category == "invalid_symbol" || candErr.httpCode == 404)
                if (tryNextAlias) continue
                break
            }
            // Returned 0 candles with HTTP 200: try next TD alias if available
            if (candIdx + 1 < tdCandidates.size) continue
        }

        if (futuresFallback != null) {
            try {
                var yfCandles = providers.fetchYahooFinanceCandles(futuresFallback, "1m", fetchStart, fetchEnd)
                if (yfCandles.isEmpty() && fetchStart.isBefore(Instant.now().minus(Duration.ofDays(6)))) {
                    val fiveMin = providers.fetchYahooFinanceCandles(futuresFallback, "5m", fetchStart, fetchEnd)
                    if (fiveMin.isNotEmpty()) {
                        yfCandles = fiveMin.map { it.copy(interval = "1m") }
                    }
                }
                if (yfCandles.isNotEmpty()) {
                    val reasonCat = lastErr?.category ?: "empty_candles"
                    val reasonMsg = lastErr?.message ?: "Twelve Data returned 0 candles for ${tdCandidates.firstOrNull() ?: cacheSym}"
                    recordApiCall(
                        "yahoo_finance",
                        "/v8/finance/chart",
                        "success",
                        200,
                        "ok",
                        0.0,
                        yfCandles.size,
                        null,
                        "$futuresFallback -> $cacheSym"
                    )
                    logFailoverEvent(
                        "twelve_data",
                        tdCandidates.firstOrNull() ?: cacheSym,
                        futuresFallback,
                        reasonCat,
                        reasonMsg
                    )
                    return yfCandles.map {
                        it.copy(
                            provider = "twelve_data",
                            symbol = cacheSym,
                            exchange = futuresFallback
                        )
                    }
                }
            } catch (e: ProviderError) {
                recordApiCall(
                    "yahoo_finance",
                    "/v8/finance/chart",
                    "error",
                    e.httpCode,
                    e.category,
                    0.0,
                    0,
                    e.message,
                    "$futuresFallback -> $cacheSym"
                )
            } catch (e: Exception) {
                val cat = ProviderErrorClassifier.classify(null, e.message, e is java.io.IOException)
                recordApiCall(
                    "yahoo_finance",
                    "/v8/finance/chart",
                    "error",
                    null,
                    cat,
                    0.0,
                    0,
                    e.message,
                    "$futuresFallback -> $cacheSym"
                )
            }
        }

        if (lastErr != null) throw lastErr
        return emptyList()
    }

    suspend fun fetchCandlesForSignal(
        item: SignalJoinedRow,
        start: Instant,
        end: Instant,
        bypassEmptyCooldown: Boolean = false
    ): Int {
        if (item.symbol.isNullOrBlank()) {
            throw ProviderError("Missing symbol — edit or re-parse signal before fetching candles.", null, "provider_error")
        }
        val (provider, resolvedSym) = resolveSignalProvider(item)
        if (resolvedSym.isBlank()) {
            throw ProviderError("Missing symbol — edit or re-parse signal before fetching candles.", null, "provider_error")
        }
        return fetchCandlesForResolvedContract(
            provider = provider,
            resolvedSym = resolvedSym,
            start = start,
            end = end,
            sampleItem = item,
            bypassEmptyCooldown = bypassEmptyCooldown
        )
    }

    internal suspend fun resolveDynamicLotSize(
        record: SignalJoinedRow,
        provider: String,
        resolvedSym: String,
        rules: Map<String, DefaultSlCategoryRule>,
        allowAutoSave: Boolean = true,
        discoveredBrokerLots: MutableMap<Pair<String, String>, Pair<Double, String>>? = null
    ): Pair<Double, String> {
        val catKey = DefaultRulesEngine.normalizeSlCategory(record.category, record.symbol, record.optionType)
        val prof = DefaultRulesEngine.resolveInstrumentProfile(rules, record.category, record.symbol, record.optionType)

        // Priority 1 (Locked Settings Box): Any non-empty per-instrument Lot Size in Settings
        // (Manual or Built-in default) is locked and takes top precedence — do NOT override from broker.
        if (prof.symbolLotSize != null && prof.symbolLotSize > 0.0) {
            return prof.symbolLotSize to (prof.lotSizeSource?.takeIf { it.isNotBlank() } ?: "manual")
        }

        if (catKey !in setOf("OPTIONS", "STOCK_OPTIONS", "MCX")) {
            return if (prof.lotSize != null && prof.lotSize > 0.0) {
                prof.lotSize to "rule_default"
            } else {
                1.0 to "fallback_default"
            }
        }

        val market = db.marketDao()
        val rawSym = (record.symbol ?: "").trim().uppercase(Locale.US)
        val underlying = if (rawSym.isNotBlank()) FyersSymbolMapper.normalizeUnderlying(rawSym) else ""
        val cleanResolved = resolvedSym.removePrefix(FYERS_UNRESOLVED_PREFIX).trim()

        fun isUsableBrokerLot(lot: Double?, source: String): Boolean {
            if (lot == null || lot <= 0.0) return false
            // FYERS MCX_COM.csv reports minimum order lots (1.0) instead of point-to-INR multipliers
            // (e.g. CRUDEOIL = 100 barrels); do not let that clobber MCX exchange multipliers.
            if (catKey == "MCX" && source.startsWith("fyers", ignoreCase = true) && lot <= 1.0) {
                return false
            }
            return true
        }

        // Priority 2 (Empty Settings Box): Query Angel One / FYERS master, auto-save into Settings with badge
        var brokerLot = 0.0
        var brokerSource = ""
        var brokerExch = ""
        if (provider == "angel_one" && ":" in cleanResolved) {
            val (exchPart, tokPart) = cleanResolved.split(":", limit = 2)
            val instRow = market.getInstrumentByTokenAndExchange(tokPart, exchPart)
                ?: market.getInstrumentByToken(tokPart)
            if (instRow != null && isUsableBrokerLot(instRow.lotSize, "angel_one_master")) {
                brokerLot = instRow.lotSize!!
                brokerSource = "angel_one_master"
                brokerExch = instRow.exchangeSegment
            }
        } else if (provider == "fyers" && ":" in cleanResolved && !resolvedSym.startsWith(FYERS_UNRESOLVED_PREFIX)) {
            val instRow = market.getInstrumentByToken(cleanResolved)
                ?: market.getInstrumentByTokenAndExchange(cleanResolved, "FYERS_${cleanResolved.substringBefore(":")}")
            if (instRow != null && isUsableBrokerLot(instRow.lotSize, "fyers_master")) {
                brokerLot = instRow.lotSize!!
                brokerSource = "fyers_master"
                brokerExch = instRow.exchangeSegment
            }
        }

        if (brokerLot <= 0.0 && underlying.isNotEmpty()) {
            val preferredExchanges = when {
                catKey == "MCX" -> listOf("MCX", "FYERS_MCX")
                provider == "fyers" -> listOf("FYERS_NSE", "FYERS_BSE", "NFO", "BFO")
                else -> listOf("NFO", "BFO", "FYERS_NSE", "FYERS_BSE")
            }
            val hit = market.findBestLotSizeInInstruments(
                exchanges = preferredExchanges,
                exchangesEmpty = if (preferredExchanges.isEmpty()) 1 else 0,
                exactSymbol = underlying,
                prefixLike = "$underlying%"
            )
            val hitSource = if (hit?.exchangeSegment?.startsWith("FYERS", ignoreCase = true) == true) {
                "fyers_master"
            } else {
                "angel_one_master"
            }
            if (hit != null && isUsableBrokerLot(hit.lotSize, hitSource)) {
                brokerLot = hit.lotSize!!
                brokerSource = hitSource
                brokerExch = hit.exchangeSegment
            }
        }

        if (brokerLot > 0.0) {
            if (underlying.isNotEmpty()) {
                market.upsertInstrumentLotSize(
                    underlying = underlying,
                    exchangeSegment = brokerExch.ifBlank { catKey },
                    lotSize = brokerLot,
                    source = brokerSource,
                    updatedAt = TimeUtils.utcNowIso()
                )
            }
            val symKey = DefaultRulesEngine.canonicalRuleSymbolKey(catKey, record.symbol, record.optionType)
            if (symKey.isNotEmpty()) {
                if (discoveredBrokerLots != null) {
                    discoveredBrokerLots.putIfAbsent(catKey to symKey, brokerLot to brokerSource)
                } else if (allowAutoSave) {
                    autoSaveBrokerLotAndRecalculate(catKey, symKey, brokerLot, brokerSource)
                }
            }
            return brokerLot to brokerSource
        }

        // Priority 3: Local cached instrument lot-size map (offline fallback) or persisted signal lot
        if (underlying.isNotEmpty()) {
            val cached = market.getInstrumentLotSize(underlying)
            if (cached != null && isUsableBrokerLot(cached.lotSize, cached.source) &&
                !isPoisonedMcxBaseMetalLot(catKey, underlying, cached.lotSize, cached.source)
            ) {
                return cached.lotSize to "cached_lot_map"
            }
        }
        val persistedLotSrc = record.resolvedLotSource ?: ""
        if (isUsableLotFallback(record.resolvedLotSize, persistedLotSrc, catKey, underlying)) {
            return record.resolvedLotSize!! to (record.resolvedLotSource ?: "cached_lot_map")
        }

        // Priority 4: Category fallback ONLY for OPTIONS (never for MCX or FOREX)
        if (catKey == "OPTIONS" && prof.lotSize != null && prof.lotSize > 0.0) {
            return prof.lotSize to "rule_default"
        }
        return 1.0 to "fallback_default"
    }

    private fun isPoisonedMcxBaseMetalLot(catKey: String, underlying: String, lot: Double?, source: String): Boolean {
        if (catKey != "MCX" || lot == null) return false
        val u = underlying.trim().uppercase(Locale.US)
        return u in setOf("LEAD", "ALUMINIUM", "ALUMINUM", "ZINC") &&
            lot <= 50.0 &&
            (source.startsWith("angel_one", ignoreCase = true) || source == "cached_lot_map")
    }

    private fun isUsableLotFallback(lot: Double?, source: String, catKey: String, underlying: String = ""): Boolean {
        if (lot == null || lot <= 0.0) return false
        if (source == "fallback_default") return false
        if (catKey == "MCX" && source.startsWith("fyers", ignoreCase = true) && lot <= 1.0) return false
        if (isPoisonedMcxBaseMetalLot(catKey, underlying, lot, source)) return false
        return true
    }

    private suspend fun autoSaveBrokerLotAndRecalculate(
        catKey: String,
        symKey: String,
        brokerLot: Double,
        brokerSource: String
    ) {
        val core = db.coreDao()
        val now = TimeUtils.utcNowIso()
        val rules = DefaultRulesEngine.rulesFromJson(core.getSetting("default_sl_rules"))
        val block = rules.getOrPut(catKey) { DefaultSlCategoryRule() }
        val existing = block.symbols[symKey]
        if (existing?.lotSize != null && existing.lotSize > 0.0) {
            return
        }
        block.symbols[symKey] = (existing ?: com.example.domain.model.DefaultSlSymbolRule()).copy(
            lotSize = brokerLot,
            lotSizeSource = brokerSource
        )
        core.upsertSetting(ApplicationSettingEntity("default_sl_rules", DefaultRulesEngine.rulesToJson(rules), now))
        core.insertSystemLog(
            SystemLogEntity(
                createdAt = now,
                severity = "INFO",
                source = "settings",
                message = "Auto-saved ${DefaultRulesEngine.formatLotSizeSourceLabel(brokerSource)} lot size ${DefaultRulesEngine.formatG(brokerLot)} for $catKey/$symKey"
            )
        )
        val recalcCount = recalculateAllTradeResultsPnl(rules)
        eventBus.emit(
            AppEvent(
                "signal.changed",
                null,
                "broker_lot_saved",
                "cat=$catKey,sym=$symKey,lot=$brokerLot,source=$brokerSource,recalculated=$recalcCount",
                now
            )
        )
    }

    /**
     * Repairs previously-ingested signals whose `expiry_date` / `resolved_expiry_date` came from a
     * `DATE:` header line or whose MCX lot size was saved as `1.0` from FYERS `MCX_COM.csv`, and
     * recalculates affected P&L totals. Safe to invoke idempotently on startup.
     */
    suspend fun repairPoisonedExpiryAndMcxLotRows(): Int {
        val core = db.coreDao()
        val market = db.marketDao()
        if (core.getSetting("repair_date_expiry_mcx_lot_v1") == "done") return 0

        val now = TimeUtils.utcNowIso()
        market.deleteInvalidFyersMcxLots()
        val rows = core.getSignalsForContractRepair()
        var fixedCount = 0
        var needRecalc = false

        val dateValueRe = Regex(
            "(?im)^[^\\nA-Za-z0-9]{0,8}(?:SIGNAL\\s+|CALL\\s+|TRADE\\s+|POST\\s+)?DATED?[ \\t]*[:=\\-][ \\t]*([^\\n]+)$"
        )
        for (row in rows) {
            val msg = row.message.orEmpty()
            val catKey = DefaultRulesEngine.normalizeSlCategory(row.category, row.symbol, row.optionType)
            var updated = false

            // 1. Detect expiry_date copied from a DATE: header line (e.g. "DATE: 8 DECEMBER 2026")
            if (msg.isNotBlank() && !row.expiryDate.isNullOrBlank()) {
                val dateMatch = dateValueRe.find(msg)
                val dateHeaderToken = dateMatch?.groupValues?.get(1)?.trim()
                val curExpNorm = OptionsContractHelper.normalizeMonthNames(row.expiryDate)
                val hdrNorm = dateHeaderToken?.let { OptionsContractHelper.normalizeMonthNames(it) }
                if (hdrNorm != null && (hdrNorm == curExpNorm || row.expiryDate.equals(dateHeaderToken, ignoreCase = true))) {
                    val corrected = HybridOptionsParser.extractLabeledExpiryHint(msg)
                        ?: SignalParser.parseSignal(msg, category = row.category.orEmpty()).expiryDate
                    core.clearSignalResolvedContract(row.id, now)
                    core.updateSignalExpiryOnly(row.id, corrected, now)
                    updated = true
                    needRecalc = true
                }
            }

            // 2. Clear poisoned resolved_lot_size = 1.0 on MCX from fyers_master
            if (catKey == "MCX" &&
                (row.resolvedLotSource ?: "").startsWith("fyers", ignoreCase = true) &&
                (row.resolvedLotSize ?: 0.0) <= 1.0
            ) {
                if (!updated) {
                    core.updateSignalResolvedContract(
                        id = row.id,
                        resolvedUnderlying = row.resolvedUnderlying,
                        resolvedExpiryDate = row.resolvedExpiryDate,
                        resolvedContractSymbol = row.resolvedContractSymbol,
                        resolvedProvider = row.resolvedProvider,
                        resolvedLotSize = null,
                        resolvedLotSource = null,
                        updatedAt = now
                    )
                }
                needRecalc = true
                updated = true
            }
            if (updated) fixedCount++
        }

        if (needRecalc) {
            val rules = DefaultRulesEngine.rulesFromJson(core.getSetting("default_sl_rules"))
            recalculateAllTradeResultsPnl(rules)
        }
        core.upsertSetting(ApplicationSettingEntity("repair_date_expiry_mcx_lot_v1", "done", now))
        return fixedCount
    }

    /**
     * One-time idempotent startup repair (v2):
     * 1. Removes MCX & Forex category-level fallback lotSize, updates legacy Forex 1.0 default lots to 0.01,
     *    merges MCX alias keys (e.g. CRUDE:OPT -> CRUDEOIL:OPT), and seeds missing built-in MCX/Forex contract sizes
     *    without overwriting user-entered values.
     * 2. Clears poisoned Angel One 5-MT lot sizes on LEAD/ALUMINIUM/ZINC and aligns persisted signals to locked Settings lot sizes.
     * 3. Recalculates verified trade_results P&L locally.
     */
    suspend fun repairLotPriorityAndDefaultRulesV2(): Int {
        val core = db.coreDao()
        val market = db.marketDao()
        if (core.getSetting("repair_lot_priority_and_mcx_forex_v2") == "done") return 0

        val now = TimeUtils.utcNowIso()
        val seed = com.example.domain.parser.ParserConstants.defaultSlSeed()
        val rules = DefaultRulesEngine.rulesFromJson(core.getSetting("default_sl_rules"))

        // 1. Normalize MCX & FOREX rules and seed missing per-instrument contract sizes
        rules["MCX"]?.let { mcx ->
            val cleanedSymbols = linkedMapOf<String, com.example.domain.model.DefaultSlSymbolRule>()
            for ((rawKey, rule) in mcx.symbols) {
                val base = rawKey.substringBefore(":").trim().uppercase(Locale.US)
                val suffix = if (":" in rawKey) rawKey.substringAfter(":").trim().uppercase(Locale.US) else "FUT"
                val canonBase = com.example.domain.parser.ParserConstants.normalizeMcxAlias(base)
                val canonKey = "$canonBase:$suffix"
                val prev = cleanedSymbols[canonKey]
                if (prev == null) {
                    cleanedSymbols[canonKey] = rule
                } else {
                    cleanedSymbols[canonKey] = prev.copy(
                        sl = prev.sl ?: rule.sl,
                        tp1 = prev.tp1 ?: rule.tp1,
                        tp2 = prev.tp2 ?: rule.tp2,
                        tp3 = prev.tp3 ?: rule.tp3,
                        lots = prev.lots ?: rule.lots,
                        lotSize = prev.lotSize ?: rule.lotSize,
                        lotSizeSource = prev.lotSizeSource ?: rule.lotSizeSource,
                        usdAmount = prev.usdAmount ?: rule.usdAmount
                    )
                }
            }
            seed["MCX"]?.symbols?.forEach { (k, seedRule) ->
                val cur = cleanedSymbols[k]
                val isBaseMetalPoisoned = k in setOf("LEAD:FUT", "ALUMINIUM:FUT", "ZINC:FUT") &&
                    cur?.lotSize != null && cur.lotSize <= 50.0 &&
                    (cur.lotSizeSource == null || cur.lotSizeSource.startsWith("angel_one", ignoreCase = true))
                if (cur == null) {
                    cleanedSymbols[k] = seedRule
                } else if (isBaseMetalPoisoned || (cur.lotSize == null && cur.lotSizeSource == null && cur.sl == null && cur.tp1 == null && cur.tp2 == null && cur.tp3 == null)) {
                    cleanedSymbols[k] = cur.copy(
                        lotSize = seedRule.lotSize,
                        lotSizeSource = seedRule.lotSizeSource ?: "builtin_default",
                        lots = cur.lots ?: seedRule.lots
                    )
                }
            }
            rules["MCX"] = mcx.copy(lotSize = null, symbols = cleanedSymbols)
        }

        rules["FOREX"]?.let { fx ->
            val updatedLots = if (fx.lots == 1.0) 0.01 else fx.lots
            val mergedSymbols = LinkedHashMap(fx.symbols)
            seed["FOREX"]?.symbols?.forEach { (k, seedRule) ->
                val cur = mergedSymbols[k]
                if (cur == null) {
                    mergedSymbols[k] = seedRule
                } else if (cur.lotSize == null && cur.lotSizeSource == null && cur.sl == null && cur.tp1 == null && cur.tp2 == null && cur.tp3 == null) {
                    mergedSymbols[k] = cur.copy(
                        lotSize = seedRule.lotSize,
                        lotSizeSource = seedRule.lotSizeSource ?: "builtin_default"
                    )
                }
            }
            rules["FOREX"] = fx.copy(lots = updatedLots, lotSize = null, symbols = mergedSymbols)
        }

        core.upsertSetting(ApplicationSettingEntity("default_sl_rules", DefaultRulesEngine.rulesToJson(rules), now))

        // 2. Purge poisoned broker lot cache entries
        market.deleteInvalidFyersMcxLots()
        market.deletePoisonedMcxBaseMetalLots()

        // 3. Align persisted signals.resolved_lot_size to locked Settings lot sizes
        val persistedSignals = core.getSignalsWithResolvedLotSize()
        var repairedSignals = 0
        for (row in persistedSignals) {
            val catKey = DefaultRulesEngine.normalizeSlCategory(row.category, row.symbol, row.optionType)
            val prof = DefaultRulesEngine.resolveInstrumentProfile(rules, row.category, row.symbol, row.optionType)
            val u = (row.resolvedUnderlying ?: row.symbol).orEmpty().trim().uppercase(Locale.US)
            val lockedLot = prof.symbolLotSize?.takeIf { it > 0.0 }
            val lockedSrc = prof.lotSizeSource?.takeIf { it.isNotBlank() } ?: "manual"
            if (lockedLot != null && (row.resolvedLotSize != lockedLot || row.resolvedLotSource != lockedSrc)) {
                core.updateSignalResolvedContract(
                    id = row.id,
                    resolvedUnderlying = row.resolvedUnderlying,
                    resolvedExpiryDate = row.resolvedExpiryDate,
                    resolvedContractSymbol = row.resolvedContractSymbol,
                    resolvedProvider = row.resolvedProvider,
                    resolvedLotSize = lockedLot,
                    resolvedLotSource = lockedSrc,
                    updatedAt = now
                )
                repairedSignals++
            } else if (isPoisonedMcxBaseMetalLot(catKey, u, row.resolvedLotSize, row.resolvedLotSource.orEmpty())) {
                core.updateSignalResolvedContract(
                    id = row.id,
                    resolvedUnderlying = row.resolvedUnderlying,
                    resolvedExpiryDate = row.resolvedExpiryDate,
                    resolvedContractSymbol = row.resolvedContractSymbol,
                    resolvedProvider = row.resolvedProvider,
                    resolvedLotSize = null,
                    resolvedLotSource = null,
                    updatedAt = now
                )
                repairedSignals++
            }
        }

        // 4. Recalculate verified trade_results P&L locally
        val recalcTrades = recalculateAllTradeResultsPnl(rules)
        core.upsertSetting(ApplicationSettingEntity("repair_lot_priority_and_mcx_forex_v2", "done", now))
        if (repairedSignals > 0 || recalcTrades > 0) {
            core.insertSystemLog(
                SystemLogEntity(
                    createdAt = now,
                    severity = "INFO",
                    source = "settings",
                    message = "Migrated default-first lot sizing (updated $repairedSignals signals, recalculated $recalcTrades trades)"
                )
            )
            eventBus.emit(AppEvent("signal.changed", null, "lot_priority_migrated", "signals=$repairedSignals,trades=$recalcTrades", now))
        }
        return repairedSignals + recalcTrades
    }

    /**
     * One-time idempotent startup repair (v3):
     * 1. Restores any MCX channel signals whose signal_category was previously overridden to Forex
     *    so COMEX signals remain visible inside their MCX channel & category while still routing API fetches to Twelve Data.
     * 2. Clears any poisoned resolved contract where resolvedExpiryDate < signalDate (unless explicitly specified in expiryDate),
     *    e.g. GOLD04DEC26FUT (2026-12-04) incorrectly locked onto a 2026-12-09 signal.
     */
    suspend fun repairComexCategoryAndExpiredContractsV3(): Int {
        val core = db.coreDao()
        if (core.getSetting("repair_comex_cat_and_expired_contracts_v3") == "done") return 0

        val now = TimeUtils.utcNowIso()
        val restoredCats = core.clearMcxSignalCategoryOverrides(now)

        val rows = core.getSignalsForContractRepair()
        var clearedContracts = 0
        for (row in rows) {
            val resolvedExpStr = row.resolvedExpiryDate?.takeIf { it.isNotBlank() } ?: continue
            val sigDateIst = TimeUtils.notificationInstant(row.notificationTime, row.receivedAt)
                .atOffset(istZone).toLocalDate()
            val resolvedHint = OptionsContractHelper.parseExpiryHint(resolvedExpStr, sigDateIst) ?: continue
            if (resolvedHint.isMonthOnly || !resolvedHint.date.isBefore(sigDateIst)) continue
            val explicitHint = row.expiryDate?.takeIf { it.isNotBlank() }?.let {
                OptionsContractHelper.parseExpiryHint(it, sigDateIst)
            }
            val explicitlyRequested = explicitHint != null && !explicitHint.isMonthOnly && explicitHint.date == resolvedHint.date
            if (!explicitlyRequested) {
                core.updateSignalResolvedContract(
                    id = row.id,
                    resolvedUnderlying = row.resolvedUnderlying,
                    resolvedExpiryDate = null,
                    resolvedContractSymbol = null,
                    resolvedProvider = null,
                    resolvedLotSize = row.resolvedLotSize,
                    resolvedLotSource = row.resolvedLotSource,
                    updatedAt = now
                )
                clearedContracts++
            }
        }

        core.upsertSetting(ApplicationSettingEntity("repair_comex_cat_and_expired_contracts_v3", "done", now))
        if (restoredCats > 0 || clearedContracts > 0) {
            core.insertSystemLog(
                SystemLogEntity(
                    createdAt = now,
                    severity = "INFO",
                    source = "verification",
                    message = "Startup repair v3: restored $restoredCats MCX COMEX categories and cleared $clearedContracts expired-before-signal contracts"
                )
            )
            eventBus.emit(AppEvent("signal.changed", null, "contract_repair_v3", "cats=$restoredCats,contracts=$clearedContracts", now))
        }
        return restoredCats + clearedContracts
    }

    private suspend fun persistResolvedSignalContract(
        record: SignalJoinedRow,
        provider: String,
        resolvedSym: String,
        lotSize: Double,
        lotSource: String
    ) {
        val catKey = DefaultRulesEngine.normalizeSlCategory(record.category, record.symbol, record.optionType)
        if (catKey !in setOf("OPTIONS", "STOCK_OPTIONS", "MCX")) return
        val market = db.marketDao()
        val sigDate = TimeUtils.notificationInstant(record.notificationTime, record.receivedAt)
            .atOffset(istZone).toLocalDate()
        val underlying = (record.resolvedUnderlying ?: record.symbol)
            ?.trim()?.takeIf { it.isNotBlank() }?.let { FyersSymbolMapper.normalizeUnderlying(it) }

        val cleanSym = if (!resolvedSym.startsWith(FYERS_UNRESOLVED_PREFIX) && ":" in resolvedSym) {
            resolvedSym
        } else {
            record.resolvedContractSymbol
        }
        val cleanProv = if (!cleanSym.isNullOrBlank()) {
            if (!resolvedSym.startsWith(FYERS_UNRESOLVED_PREFIX) && ":" in resolvedSym) provider else record.resolvedProvider
        } else null

        var expIso = OptionsContractHelper.formatIsoDate(
            OptionsContractHelper.parseExpiryLocalDate(record.resolvedExpiryDate, sigDate)
        )
        if (expIso == null && !cleanSym.isNullOrBlank() && ":" in cleanSym) {
            val lookupRow = if (cleanProv == "angel_one") {
                val (ex, tok) = cleanSym.split(":", limit = 2)
                market.getInstrumentByTokenAndExchange(tok, ex) ?: market.getInstrumentByToken(tok)
            } else {
                market.getInstrumentByToken(cleanSym)
            }
            expIso = lookupRow?.expiry?.let {
                OptionsContractHelper.formatIsoDate(OptionsContractHelper.parseExpiryLocalDate(it, sigDate))
            }
        }
        if (expIso == null) {
            expIso = OptionsContractHelper.formatIsoDate(
                OptionsContractHelper.parseExpiryLocalDate(record.expiryDate, sigDate)
            )
        }

        if (underlying != null || expIso != null || cleanSym != null || lotSize > 0.0) {
            db.coreDao().updateSignalResolvedContract(
                id = record.id,
                resolvedUnderlying = underlying,
                resolvedExpiryDate = expIso,
                resolvedContractSymbol = cleanSym,
                resolvedProvider = cleanProv,
                resolvedLotSize = lotSize,
                resolvedLotSource = lotSource,
                updatedAt = TimeUtils.utcNowIso()
            )
        }
    }

    /**
     * Resolves the equivalent local Room cache key `(provider, cacheSym)` on the sibling
     * Indian broker (`angel_one` <-> `fyers`) using zero network calls so pre-cached
     * historical candles remain visible across cross-provider failovers.
     */
    internal suspend fun resolveSiblingCacheTarget(
        item: SignalJoinedRow,
        primaryProvider: String,
        primaryResolvedSym: String
    ): Pair<String, String>? {
        if (primaryProvider !in setOf("angel_one", "fyers")) return null
        val market = db.marketDao()
        val sigDate = TimeUtils.notificationInstant(item.notificationTime, item.receivedAt)
            .atOffset(istZone).toLocalDate()
        var expIso = OptionsContractHelper.formatIsoDate(effectiveLockedExpiry(item))
        if (expIso == null && ":" in primaryResolvedSym) {
            val lookupRow = if (primaryProvider == "angel_one") {
                val (ex, tok) = primaryResolvedSym.split(":", limit = 2)
                market.getInstrumentByTokenAndExchange(tok, ex) ?: market.getInstrumentByToken(tok)
            } else {
                market.getInstrumentByToken(primaryResolvedSym)
            }
            expIso = lookupRow?.expiry?.let {
                OptionsContractHelper.formatIsoDate(
                    parseMasterExpiry(it) ?: OptionsContractHelper.parseExpiryLocalDate(it, sigDate)
                )
            }
        }
        if (expIso == null) {
            expIso = OptionsContractHelper.formatIsoDate(
                OptionsContractHelper.parseExpiryLocalDate(item.expiryDate, sigDate)
            )
        }
        val lookupItem = item.copy(
            resolvedContractSymbol = null,
            resolvedProvider = null,
            resolvedExpiryDate = expIso ?: item.resolvedExpiryDate
        )
        return when (primaryProvider) {
            "fyers" -> {
                val angelRes = autoResolveAngelInstrument(
                    item = lookupItem,
                    category = item.category.orEmpty(),
                    symbol = item.symbol.orEmpty(),
                    allowNetworkResolution = false
                ) ?: return null
                if (":" !in angelRes) return null
                "angel_one" to normalizeCacheSymbol("angel_one", angelRes.substringAfter(":"))
            }
            "angel_one" -> {
                val fyersRes = resolveFyersSymbolForSignal(lookupItem)
                if (fyersRes !is FyersResolutionResult.Resolved) return null
                val fSym = fyersRes.fyersSymbol
                val raw = if (":" in fSym) fSym.substringAfter(":") else fSym
                "fyers" to normalizeCacheSymbol("fyers", raw)
            }
            else -> null
        }
    }

    /**
     * Loads 1m candles from Room for [provider]/[cacheSym], merging in any preserved historical
     * candles from an equivalent sibling broker cache (`angel_one` <-> `fyers`) so prior
     * session history never disappears when broker failover occurs.
     */
    internal suspend fun loadSignalCandlesWithSiblingCache(
        record: SignalJoinedRow,
        provider: String,
        resolvedSym: String,
        cacheSym: String,
        startIso: String,
        limit: Int,
        fallbackPersistedPair: Pair<String, String>? = null
    ): List<Candle> {
        val market = db.marketDao()
        fun mapRows(rows: List<MarketCandleEntity>): List<Candle> = rows.map {
            Candle(it.provider, it.symbol, it.exchange, it.interval, it.candleTimestamp, it.open, it.high, it.low, it.close, it.volume ?: 0.0)
        }

        val primaryCandles = mapRows(
            market.getCandlesSince(
                provider = provider,
                symbol = cacheSym,
                startIso = startIso,
                limit = limit,
                intervals = MarketDao.ONE_MINUTE_INTERVALS
            )
        )
        if (provider !in setOf("angel_one", "fyers")) return primaryCandles

        val siblingTargets = linkedSetOf<Pair<String, String>>()
        resolveSiblingCacheTarget(record, provider, resolvedSym)?.let { target ->
            if (target.first != provider || target.second != cacheSym) siblingTargets += target
        }
        if (fallbackPersistedPair != null &&
            fallbackPersistedPair.first in setOf("angel_one", "fyers") &&
            fallbackPersistedPair.second.isNotBlank() &&
            !fallbackPersistedPair.second.startsWith(FYERS_UNRESOLVED_PREFIX) &&
            (fallbackPersistedPair.first != provider || fallbackPersistedPair.second != cacheSym)
        ) {
            siblingTargets += fallbackPersistedPair
        }
        if (siblingTargets.isEmpty()) return primaryCandles

        val siblingCandles = mutableListOf<Candle>()
        for ((sibProv, sibSym) in siblingTargets) {
            if (sibSym.isBlank()) continue
            val rows = market.getCandlesSince(
                provider = sibProv,
                symbol = sibSym,
                startIso = startIso,
                limit = limit,
                intervals = MarketDao.ONE_MINUTE_INTERVALS
            )
            if (rows.isNotEmpty()) {
                siblingCandles += mapRows(rows)
            }
        }
        if (siblingCandles.isEmpty()) return primaryCandles

        // Put sibling candles first, then overwrite with primary provider candles on same-minute overlap.
        val mergedByKey = linkedMapOf<String, Pair<Instant?, Candle>>()
        fun insertAll(items: List<Candle>) {
            for (c in items) {
                val inst = TimeUtils.parseUtcInstant(c.candleTimestamp)
                val key = inst?.toString() ?: c.candleTimestamp
                mergedByKey[key] = inst to c
            }
        }
        insertAll(siblingCandles)
        insertAll(primaryCandles)

        return mergedByKey.values
            .sortedWith(
                compareBy<Pair<Instant?, Candle>>(
                    { it.first ?: Instant.EPOCH },
                    { it.second.candleTimestamp }
                )
            )
            .map { it.second }
            .take(limit)
    }

    internal suspend fun fetchCandlesForResolvedContract(
        provider: String,
        resolvedSym: String,
        start: Instant,
        end: Instant,
        sampleItem: SignalJoinedRow?,
        bypassEmptyCooldown: Boolean = false
    ): Int {
        if (resolvedSym.isBlank()) throw ProviderError("Signal has no resolved symbol.")

        val desiredStart = TimeUtils.truncateToMinute(start)
        if (!end.isAfter(desiredStart.plusSeconds(30))) return 0

        val lockedExp = sampleItem?.let { effectiveLockedExpiry(it) }
        val todayIst = LocalDate.now(istZone)
        val isExpiredContract = lockedExp != null && lockedExp.isBefore(todayIst)
        val effectiveEnd = if (isExpiredContract) {
            minOf(end, OptionsContractHelper.expiryCloseInstant(lockedExp!!))
        } else {
            end
        }
        val sigDateIso = sampleItem?.let {
            TimeUtils.notificationInstant(it.notificationTime, it.receivedAt).atOffset(istZone).toLocalDate().toString()
        }
        val expIso = OptionsContractHelper.formatIsoDate(lockedExp)

        val exchangeHint = if (":" in resolvedSym) resolvedSym.substringBefore(":") else ""
        val cacheSym = normalizeCacheSymbol(
            provider,
            if (":" in resolvedSym) resolvedSym.substringAfter(":") else resolvedSym
        )
        val market = db.marketDao()

        // Guard unresolved expired contracts cleanly before attempting any provider call
        if (isExpiredContract &&
            (resolvedSym.startsWith(FYERS_UNRESOLVED_PREFIX) || (provider in setOf("angel_one", "fyers") && ":" !in resolvedSym))
        ) {
            val hasCache = cacheSym.isNotBlank() &&
                market.getCandleBounds(provider, cacheSym, MarketDao.ONE_MINUTE_INTERVALS) != null
            throw ProviderError(
                OptionsContractHelper.buildExpiredContractMessage(
                    underlying = sampleItem?.symbol,
                    contractSymbol = resolvedSym.takeIf { !it.startsWith(FYERS_UNRESOLVED_PREFIX) },
                    expiryIso = expIso,
                    signalDateIso = sigDateIso,
                    hasPreservedCache = hasCache
                ),
                category = "expired_contract"
            )
        }

        if (!effectiveEnd.isAfter(desiredStart.plusSeconds(30))) {
            val boundsOnly = market.getCandleBounds(provider, cacheSym, MarketDao.ONE_MINUTE_INTERVALS)
            if (isExpiredContract && boundsOnly == null) {
                throw ProviderError(
                    OptionsContractHelper.buildExpiredContractMessage(
                        underlying = sampleItem?.symbol,
                        contractSymbol = resolvedSym,
                        expiryIso = expIso,
                        signalDateIso = sigDateIso,
                        hasPreservedCache = false
                    ),
                    category = "expired_contract"
                )
            }
            return 0
        }

        val normEnd = TimeUtils.truncateToMinute(effectiveEnd)
        val contractKey = "contract|$provider|$resolvedSym|1m|$desiredStart|$normEnd|$bypassEmptyCooldown"
        return deduplicateInFlight(contractKey) {
            val bounds = market.getCandleBounds(provider, cacheSym, MarketDao.ONE_MINUTE_INTERVALS)
            val minDt = TimeUtils.parseUtcInstant(bounds?.minTs)
            val maxDt = TimeUtils.parseUtcInstant(bounds?.maxTs)

            if (isExpiredContract) {
                val expCloseThreshold = OptionsContractHelper.expiryCloseInstant(lockedExp!!).minusSeconds(300)
                if (minDt != null && maxDt != null && !desiredStart.isBefore(minDt) && !maxDt.isBefore(expCloseThreshold)) {
                    // Pre-expiry cache already preserves this expired contract up to expiry close — zero wasted network calls.
                    return@deduplicateInFlight 0
                }
                return@deduplicateInFlight try {
                    val fetched = if (minDt == null || maxDt == null) {
                        fetchProviderRange(provider, resolvedSym, cacheSym, desiredStart, effectiveEnd, sampleItem)
                    } else {
                        var sum = 0
                        if (desiredStart.isBefore(minDt)) {
                            sum += fetchProviderRange(provider, resolvedSym, cacheSym, desiredStart, minDt, sampleItem)
                        }
                        if (effectiveEnd.isAfter(maxDt.plusSeconds(60))) {
                            sum += fetchProviderRange(provider, resolvedSym, cacheSym, maxDt, effectiveEnd, sampleItem)
                        }
                        sum
                    }
                    val postBounds = market.getCandleBounds(provider, cacheSym, MarketDao.ONE_MINUTE_INTERVALS)
                    if (postBounds == null || (bypassEmptyCooldown && fetched == 0)) {
                        throw ProviderError(
                            OptionsContractHelper.buildExpiredContractMessage(
                                underlying = sampleItem?.symbol,
                                contractSymbol = resolvedSym,
                                expiryIso = expIso,
                                signalDateIso = sigDateIso,
                                hasPreservedCache = postBounds != null
                            ),
                            category = "expired_contract"
                        )
                    }
                    fetched
                } catch (e: ProviderError) {
                    if (e.category == "expired_contract") throw e
                    val postBounds = market.getCandleBounds(provider, cacheSym, MarketDao.ONE_MINUTE_INTERVALS)
                    throw ProviderError(
                        OptionsContractHelper.buildExpiredContractMessage(
                            underlying = sampleItem?.symbol,
                            contractSymbol = resolvedSym,
                            expiryIso = expIso,
                            signalDateIso = sigDateIso,
                            hasPreservedCache = postBounds != null
                        ),
                        httpCode = e.httpCode,
                        category = "expired_contract"
                    )
                }
            }

            if (minDt == null || maxDt == null) {
                val fetched = fetchProviderRange(provider, resolvedSym, cacheSym, desiredStart, effectiveEnd, sampleItem)
                if (fetched > 0) failover.clearEmptyForwardFetch(provider, cacheSym)
                return@deduplicateInFlight fetched
            }

            var fetchedTotal = 0
            if (desiredStart.isBefore(minDt)) {
                fetchedTotal += fetchProviderRange(provider, resolvedSym, cacheSym, desiredStart, minDt, sampleItem)
            }

            // Inspect and backfill any interior 1m gaps inside the already-bounded overlap window
            val overlapStart = if (desiredStart.isAfter(minDt)) desiredStart else minDt
            val overlapEnd = if (effectiveEnd.isBefore(maxDt)) effectiveEnd else maxDt
            if (overlapEnd.isAfter(overlapStart.plusSeconds(120))) {
                val existingTs = market.getCandleTimestampsInRange(
                    provider,
                    cacheSym,
                    overlapStart.toString(),
                    overlapEnd.toString(),
                    MarketDao.ONE_MINUTE_INTERVALS
                )
                val rawGapWindows = findInteriorGapWindows(provider, existingTs, overlapStart, overlapEnd, exchangeHint)
                // If Twelve Data is paused/cooled down and we're falling back to Yahoo Finance futures,
                // collapse multiple small interior gaps into 1 single Yahoo chart range request.
                val gapWindows = if (
                    rawGapWindows.size > 1 &&
                    provider == "twelve_data" &&
                    activeProviderCooldown("twelve_data").first != null &&
                    OkHttpMarketDataProviders.twelveDataFuturesFallbackSymbol(cacheSym) != null
                ) {
                    listOf(rawGapWindows.first().first to rawGapWindows.last().second)
                } else {
                    rawGapWindows
                }
                for ((gStart, gEnd) in gapWindows) {
                    fetchedTotal += fetchProviderRange(provider, resolvedSym, cacheSym, gStart, gEnd, sampleItem)
                }
                // On manual re-process / chart refresh, if cached candles inside the signal window
                // still begin noticeably after desiredStart (and during a valid session), explicitly
                // try fetching the missing head slice so the chart isn't stuck starting late.
                if (bypassEmptyCooldown && overlapStart == desiredStart) {
                    val firstInOverlap = existingTs.mapNotNull { TimeUtils.parseUtcInstant(it) }.minOrNull()
                    if (firstInOverlap != null &&
                        Duration.between(overlapStart, firstInOverlap).toMinutes() > 2 &&
                        isWithinTradingSession(provider, overlapStart, exchangeHint) &&
                        gapWindows.none { !it.first.isAfter(overlapStart.plusSeconds(60)) } &&
                        (provider != "twelve_data" || !isTwelveDataDailyRolloverBreak(overlapStart, firstInOverlap))
                    ) {
                        val headSpanOk = provider != "twelve_data" || !spansTwelveDataWeekendClose(overlapStart, firstInOverlap)
                        val sameDayIndian = provider == "twelve_data" ||
                            overlapStart.atZone(istZone).toLocalDate() == firstInOverlap.atZone(istZone).toLocalDate()
                        if (headSpanOk && sameDayIndian) {
                            fetchedTotal += fetchProviderRange(provider, resolvedSym, cacheSym, overlapStart, firstInOverlap, sampleItem)
                        }
                    }
                }
            }

            val isMaxRecentForming = !maxDt.isBefore(effectiveEnd.minus(Duration.ofMinutes(FORMING_BAR_WINDOW_MINUTES)))
            val needsForward = effectiveEnd.isAfter(maxDt.plusSeconds(30)) &&
                (bypassEmptyCooldown || !isClosedMarketAlreadyCovered(provider, exchangeHint, maxDt, effectiveEnd))
            val recentFormingRefresh = bypassEmptyCooldown && isMaxRecentForming
            if ((needsForward || recentFormingRefresh) && (bypassEmptyCooldown || !failover.isForwardFetchCooledDown(provider, cacheSym))) {
                // Only re-include the last 2 minutes when maxDt is actually a recent/forming bar
                val tailAnchor = if (isMaxRecentForming) maxDt.minusSeconds(120) else maxDt
                val forwardStart = if (desiredStart.isAfter(tailAnchor)) desiredStart else tailAnchor
                val forwardFetched = fetchProviderRange(provider, resolvedSym, cacheSym, forwardStart, effectiveEnd, sampleItem)
                fetchedTotal += forwardFetched
                if (forwardFetched == 0 && !bypassEmptyCooldown) {
                    // Market likely closed / no new candle formed yet — avoid burning credits every automatic tick
                    failover.markEmptyForwardFetch(provider, cacheSym)
                } else if (forwardFetched > 0) {
                    failover.clearEmptyForwardFetch(provider, cacheSym)
                }
            }
            fetchedTotal
        }
    }

    suspend fun processSignal(
        signalId: Long,
        runType: String = "manual",
        scheduleId: Long? = null,
        preResolved: Pair<String, String>? = null,
        skipNetworkFetch: Boolean = false,
        preFetchError: String? = null
    ): ProcessSignalOutput {
        val core = db.coreDao()
        val market = db.marketDao()
        val verDao = db.verificationDao()

        val record = core.getSignalJoinedById(signalId)
            ?: return ProcessSignalOutput(signalId, "missing", "Signal not found.", null)
        if (record.isDuplicate == 1) {
            return ProcessSignalOutput(signalId, "duplicate", "Duplicates are not verified.", null)
        }
        if (record.parsingStatus == "waiting_setup" || record.parsingStatus == "teaser_linked") {
            return ProcessSignalOutput(
                signalId,
                record.parsingStatus,
                if (record.parsingStatus == "waiting_setup") {
                    "Waiting for follow-up full setup before verifying."
                } else {
                    "Archived teaser reference — merged into follow-up full setup."
                },
                null
            )
        }

        val allSettings = core.getAllSettings().associate { it.key to it.value }
        val rules = DefaultRulesEngine.rulesFromJson(allSettings["default_sl_rules"])
        val monitorDays = SignalLifecyclePolicy.resolveTradeMonitorDays(allSettings["verification_expiry_days"])

        val runId = verDao.insertVerificationRun(
            VerificationRunEntity(
                signalId = signalId,
                scheduleId = scheduleId,
                runType = runType,
                startedAt = TimeUtils.utcNowIso(),
                status = "running"
            )
        )

        var entryPrice = record.entryPrice
        var additionalEntries = JsonUtils.jsonToDoubleList(record.additionalEntries)
        var stopLoss = record.stopLoss
        var targets = JsonUtils.jsonToDoubleList(record.targets)
        val entryMode = record.entryMode.trim().lowercase(Locale.US).ifEmpty { "limit" }

        val (initialProvider, initialResolvedSym) = preResolved ?: resolveSignalProvider(record, allowNetworkResolution = !skipNetworkFetch)
        var provider = initialProvider
        var resolvedSym = initialResolvedSym
        var cacheSym = normalizeCacheSymbol(
            provider,
            if (":" in resolvedSym) resolvedSym.substringAfter(":") else resolvedSym
        )
        val fullSigStart = TimeUtils.truncateToMinute(TimeUtils.notificationInstant(record.notificationTime, record.receivedAt))
        val refSigStart = record.referenceSignalTime
            ?.let { TimeUtils.parseUtcInstant(it) }
            ?.let { TimeUtils.truncateToMinute(it) }
        val candleStart = if (refSigStart != null && refSigStart.isBefore(fullSigStart)) refSigStart else fullSigStart

        var resolvedLabel = resolvedSym
        var resolvedTradingSym: String? = null
        if (provider == "angel_one" && ":" in resolvedSym) {
            val (exchPart, tokPart) = resolvedSym.split(":", limit = 2)
            val instRow = market.getInstrumentByTokenAndExchange(tokPart, exchPart)
                ?: market.getInstrumentByToken(tokPart)
            if (instRow != null && instRow.tradingSymbol.isNotBlank()) {
                resolvedTradingSym = instRow.tradingSymbol
                resolvedLabel = "$exchPart:${instRow.tradingSymbol} (token $tokPart)"
            }
        }
        if (resolvedTradingSym == null) {
            resolvedTradingSym = oilFeedDisplayLabel(cacheSym)
        }

        val fetchNow = Instant.now()
        val monitorEnd = SignalLifecyclePolicy.tradeMonitorUntil(fullSigStart, monitorDays)
        val boundedFetchEnd = if (fetchNow.isAfter(monitorEnd)) {
            val nthChartTs = if (cacheSym.isNotBlank()) {
                market.getNthCandleTimestampSince(
                    provider = provider,
                    symbol = cacheSym,
                    startIso = candleStart.toString(),
                    offset = CHART_CANDLE_LIMIT - 1,
                    intervals = MarketDao.ONE_MINUTE_INTERVALS
                )?.let { TimeUtils.parseUtcInstant(it) }
            } else null
            if (nthChartTs != null && (!nthChartTs.isBefore(monitorEnd) || record.verificationStatus in TERMINAL_STATUSES || record.allTargetsHit == 1 || record.closedBySlAfterTp == 1)) {
                minOf(fetchNow, maxOf(monitorEnd, nthChartTs))
            } else {
                fetchNow
            }
        } else {
            fetchNow
        }

        val initialCacheSym = cacheSym
        var fetchError: String? = preFetchError
        if (record.symbol.isNullOrBlank() && fetchError == null) {
            fetchError = "Missing symbol — edit or re-parse signal before fetching candles."
        } else if (!skipNetworkFetch &&
            !record.symbol.isNullOrBlank() && !record.direction.isNullOrBlank() &&
            (entryPrice != null || entryMode == "market_now")
        ) {
            try {
                fetchCandlesForResolvedContract(
                    provider = provider,
                    resolvedSym = resolvedSym,
                    start = candleStart,
                    end = boundedFetchEnd,
                    sampleItem = record,
                    bypassEmptyCooldown = runType.equals("manual", ignoreCase = true)
                )
            } catch (e: ProviderError) {
                val crossFallback = attemptCrossProviderFallback(
                    failedProvider = provider,
                    error = e,
                    record = record,
                    start = candleStart,
                    end = boundedFetchEnd,
                    bypassEmptyCooldown = runType.equals("manual", ignoreCase = true),
                    failedResolvedSym = resolvedSym
                )
                if (crossFallback != null) {
                    provider = crossFallback.first
                    resolvedSym = crossFallback.second
                    cacheSym = normalizeCacheSymbol(
                        provider,
                        if (":" in resolvedSym) resolvedSym.substringAfter(":") else resolvedSym
                    )
                    resolvedLabel = resolvedSym
                    resolvedTradingSym = oilFeedDisplayLabel(cacheSym) ?: resolvedTradingSym
                    fetchError = null
                } else {
                    fetchError = e.message?.take(400) ?: "provider fetch error"
                }
            } catch (e: Exception) {
                fetchError = e.message?.take(400) ?: "provider fetch error"
            }
        }

        val candles = loadSignalCandlesWithSiblingCache(
            record = record,
            provider = provider,
            resolvedSym = resolvedSym,
            cacheSym = cacheSym,
            startIso = candleStart.toString(),
            limit = VERIFICATION_CANDLE_LIMIT,
            fallbackPersistedPair = initialProvider to initialCacheSym
        )

        val fullStartIso = fullSigStart.toString()
        val refStartIso = refSigStart?.toString()

        // Lock in market_now entry price from first candle open at/after full signal time
        if (entryMode == "market_now" && entryPrice == null && candles.isNotEmpty()) {
            val firstC = candles.firstOrNull { it.candleTimestamp >= fullStartIso } ?: candles.first()
            val marketEntry = firstC.open.takeIf { it > 0.0 } ?: firstC.close
            entryPrice = marketEntry
            var expl = record.parsingExplanation.orEmpty()
            val note = "Market entry @ ${DefaultRulesEngine.formatG(marketEntry)} (${firstC.candleTimestamp})"
            if (note !in expl) {
                expl = (expl.trimEnd('.') + " | $note.").trim()
            }
            val forexRrConfig = DefaultRulesEngine.resolveForexRrConfig(allSettings)
            var tempParsed = ParsedSignal(
                category = record.category.orEmpty(),
                symbol = record.symbol,
                direction = record.direction,
                entryPrice = entryPrice,
                additionalEntries = additionalEntries,
                stopLoss = stopLoss,
                targets = targets,
                optionType = record.optionType,
                entryMode = entryMode,
                status = "parsed",
                explanation = expl
            )
            tempParsed = DefaultRulesEngine.applyPostParseRules(tempParsed, record.category.orEmpty(), rules, forexRrConfig)
            stopLoss = tempParsed.stopLoss
            targets = tempParsed.targets
            core.updateSignalMarketEntryAndDefaults(
                id = signalId,
                entryPrice = entryPrice,
                stopLoss = stopLoss,
                targets = JsonUtils.doubleListToJson(targets),
                explanation = tempParsed.explanation,
                updatedAt = TimeUtils.utcNowIso()
            )
        }

        val tolerance = allSettings["entry_tolerance"]?.toDoubleOrNull() ?: 0.0
        val entryExpiryHours = allSettings["verification_entry_expiry_hours"]?.toLongOrNull()
            ?: SignalLifecyclePolicy.DEFAULT_ENTRY_EXPIRY_HOURS
        val entryValidUntil = SignalLifecyclePolicy.entryValidUntil(
            signalStart = fullSigStart,
            category = record.category,
            symbol = record.symbol,
            optionType = record.optionType,
            entryExpiryHours = entryExpiryHours
        )
        val teaserRefEntries = if (refStartIso != null) {
            buildList {
                record.referenceEntryPrice?.let { add(it) }
                record.referenceRawNotificationId?.let { refRawId ->
                    val refSig = core.getSignalsByRawId(refRawId).firstOrNull()
                    if (refSig != null) {
                        refSig.entryPrice?.let { ep -> if (none { abs(it - ep) < 1e-8 }) add(ep) }
                        for (extra in JsonUtils.jsonToDoubleList(refSig.additionalEntries)) {
                            if (none { abs(it - extra) < 1e-8 }) add(extra)
                        }
                    }
                }
            }
        } else emptyList()
        val rawEntriesOrdered = buildList {
            entryPrice?.let { add(it) }
            for (extra in additionalEntries) {
                if (extra !in this) add(extra)
            }
        }

        // Non-intrusive pre-verification decimal scale normalization for omitted-decimal levels
        // (e.g. STRKUSDT ENTRY 4100-4000 / SL 3900 against ~0.04 candles).
        if (candles.isNotEmpty()) {
            val scaleOutcome = PriceScaleNormalizer.normalizeIfDecimalOmitted(
                entryPrice = entryPrice,
                additionalEntries = additionalEntries,
                stopLoss = stopLoss,
                targets = targets,
                referenceEntryPrice = record.referenceEntryPrice,
                candles = candles,
                signalStartIso = fullStartIso,
                parsingStatus = record.parsingStatus,
                entryMode = entryMode,
                existingScaleFactor = record.priceScaleFactor,
                existingRawLevelsJson = record.rawLevelsJson
            )
            if (scaleOutcome.applied) {
                entryPrice = scaleOutcome.scaledEntryPrice
                additionalEntries = scaleOutcome.scaledAdditionalEntries
                stopLoss = scaleOutcome.scaledStopLoss
                targets = scaleOutcome.scaledTargets
                val scaledExpl = PriceScaleNormalizer.appendScaleNote(record.parsingExplanation, scaleOutcome.note)
                val nowScaleIso = TimeUtils.utcNowIso()
                core.updateSignalScaledLevels(
                    id = signalId,
                    entryPrice = entryPrice,
                    additionalEntries = JsonUtils.doubleListToJson(additionalEntries),
                    stopLoss = stopLoss,
                    targets = JsonUtils.doubleListToJson(targets),
                    referenceEntryPrice = scaleOutcome.scaledReferenceEntryPrice,
                    priceScaleFactor = scaleOutcome.scaleFactor,
                    rawLevelsJson = scaleOutcome.rawLevelsJson,
                    explanation = scaledExpl,
                    updatedAt = nowScaleIso
                )
                core.insertSystemLog(
                    SystemLogEntity(
                        createdAt = nowScaleIso,
                        severity = "INFO",
                        source = "verification",
                        message = "Signal $signalId (${record.symbol ?: "?"}): ${scaleOutcome.note}"
                    )
                )
                eventBus.emit(AppEvent("signal.changed", signalId, "scaled", scaleOutcome.note, nowScaleIso))
            }
        }

        val allEntriesOrdered = buildList {
            entryPrice?.let { add(it) }
            for (extra in additionalEntries) {
                if (extra !in this) add(extra)
            }
        }
        val entryStartTimesIso = if (allEntriesOrdered.isEmpty() && entryMode == "market_now") {
            listOf(fullStartIso)
        } else {
            allEntriesOrdered.mapIndexed { idx, ep ->
                val rawEp = rawEntriesOrdered.getOrNull(idx) ?: ep
                val isRefLeg = refStartIso != null &&
                    teaserRefEntries.any { abs(rawEp - it) < 1e-8 }
                if (isRefLeg) refStartIso else fullStartIso
            }
        }
        val beConfig = resolveBreakevenConfig(allSettings)
        val vRes = VerificationEngine.verifyDetailed(
            signal = VerifiableSignal(
                direction = record.direction,
                entryPrice = entryPrice,
                additionalEntries = additionalEntries,
                stopLoss = stopLoss,
                targets = targets,
                entryMode = entryMode,
                entryStartTimesIso = entryStartTimesIso,
                breakevenConfig = beConfig
            ),
            candles = candles,
            tolerance = tolerance,
            entryCutoffIso = entryValidUntil.toString(),
            allowPreEntryTrigger = record.manualReviewStatus.equals("resolved", ignoreCase = true),
            breakevenConfig = beConfig
        )

        var status = vRes.status
        var detail = vRes.detail
        var candleTime = vRes.decisionTime
        var finalEvents = vRes.timeline.events
        var closestEntryPrice: Double? = null
        var closestEntryTime: String? = null
        var closestEntryGap: Double? = null
        var missedTpLevel: Int? = null
        var missedOutcomeTime: String? = null
        val evalNow = Instant.now()
        if (status == "breakeven_waiting" && !evalNow.isBefore(entryValidUntil)) {
            status = "breakeven_closed"
            detail = "Entry validity window (${entryExpiryHours}h / same-day cutoff) expired while flat after Cycle 1 breakeven (0 P&L). Trade automatically closed."
            candleTime = candles.lastOrNull()?.candleTimestamp ?: entryValidUntil.toString()
        }
        if (status == "pending" && candles.isNotEmpty() && !evalNow.isBefore(entryValidUntil)) {
            val near = vRes.timeline.nearEntry
            if (near != null) {
                closestEntryPrice = near.closestPrice
                closestEntryTime = near.closestTime
                closestEntryGap = near.gap
                val entryStartBound = entryStartTimesIso.filterNotNull().minOrNull() ?: fullStartIso
                finalEvents = VerificationEngine.buildNearEntryEvents(
                    near = near,
                    targets = targets,
                    stopLoss = stopLoss,
                    candles = candles,
                    tolerance = tolerance,
                    entryStartIso = entryStartBound,
                    entryCutoffIso = entryValidUntil.toString()
                )
                if (near.missedOutcome in setOf("missed_entry_tp", "missed_entry_sl")) {
                    status = near.missedOutcome
                    missedTpLevel = if (near.maxTpTouched > 0) near.maxTpTouched else null
                    missedOutcomeTime = near.firstOutcomeTime
                    detail = formatNearEntryDetail(near, status, entryExpiryHours, entryValidUntil)
                    candleTime = near.firstOutcomeTime ?: near.closestTime
                } else {
                    status = "entry_not_hit"
                    detail = formatNearEntryDetail(near, status, entryExpiryHours, entryValidUntil)
                    candleTime = near.closestTime
                }
            } else {
                status = "entry_not_hit"
                detail = "Entry not hit within ${entryExpiryHours}h / same-day window (valid until ${SignalLifecyclePolicy.formatIstCutoff(entryValidUntil)}). Trade automatically closed."
                candleTime = candles.lastOrNull()?.candleTimestamp ?: entryValidUntil.toString()
            }
        }

        // Calculate per-level TP1/TP2/TP3 & SL money P&L and TP1-focused realized headline P&L
        val catKey = DefaultRulesEngine.normalizeSlCategory(record.category, record.symbol, record.optionType)
        val prof = DefaultRulesEngine.resolveInstrumentProfile(rules, record.category, record.symbol, record.optionType)
        val (effectiveLotSize, lotSource) = resolveDynamicLotSize(record, provider, resolvedSym, rules)
        if (!skipNetworkFetch) {
            persistResolvedSignalContract(record, provider, resolvedSym, effectiveLotSize, lotSource)
        } else if (record.resolvedLotSize == null && effectiveLotSize > 0.0) {
            persistResolvedSignalContract(record, provider, resolvedSym, effectiveLotSize, lotSource)
        }

        val pnlCurrency = if (catKey == "FOREX" || catKey == "CRYPTO") "USD" else "INR"
        val dirUpper = (record.direction ?: "").trim().uppercase(Locale.US)

        fun calcPoints(entryVal: Double, exitVal: Double): Double =
            if (dirUpper == "SELL") DefaultRulesEngine.roundValue(entryVal - exitVal, 6)
            else DefaultRulesEngine.roundValue(exitVal - entryVal, 6)

        fun calcMoney(entryVal: Double, exitVal: Double): Double {
            val pts = calcPoints(entryVal, exitVal)
            return if (catKey == "CRYPTO" && entryVal > 0.0) {
                DefaultRulesEngine.roundValue(pts * (prof.usdAmount / entryVal), 2)
            } else {
                DefaultRulesEngine.roundValue(pts * (prof.lots * effectiveLotSize), 2)
            }
        }

        fun positionLabelFor(entryVal: Double): String = if (catKey == "CRYPTO" && entryVal > 0.0) {
            val qty = prof.usdAmount / entryVal
            "$${DefaultRulesEngine.formatG(prof.usdAmount)} (${String.format(Locale.US, "%.4g", qty)} qty)"
        } else {
            "${DefaultRulesEngine.formatG(prof.lots)} lot × ${DefaultRulesEngine.formatG(effectiveLotSize)}"
        }

        val enrichedLegs = vRes.timeline.legs.map { lg ->
            enrichLegSizing(
                lg = lg,
                fallbackEntryPrice = entryPrice ?: 0.0,
                stopLoss = stopLoss,
                targets = targets,
                pnlCurrency = pnlCurrency,
                catKey = catKey,
                prof = prof,
                effectiveLotSize = effectiveLotSize,
                calcMoney = ::calcMoney,
                positionLabelFor = ::positionLabelFor
            )
        }

        val avgEntryFallback = allEntriesOrdered.takeIf { it.isNotEmpty() }
            ?.let { DefaultRulesEngine.roundValue(it.average(), 6) }
            ?: (entryPrice ?: 0.0)
        val enrichedAvgLeg = vRes.timeline.averageLeg?.let { avgLg ->
            enrichLegSizing(
                lg = avgLg,
                fallbackEntryPrice = avgEntryFallback,
                stopLoss = stopLoss,
                targets = targets,
                pnlCurrency = pnlCurrency,
                catKey = catKey,
                prof = prof,
                effectiveLotSize = effectiveLotSize,
                calcMoney = ::calcMoney,
                positionLabelFor = ::positionLabelFor
            )
        }

        // Pre-compute non-intrusive breakeven & strict-manual-breakeven simulation overlays
        // so users can toggle Standard / Breakeven+Re-Entry / Strict Manual BE live without mutating Standard results.
        fun legToProjection(
            rawLeg: LegResult,
            fallbackEp: Double,
            isStrict: Boolean
        ): BreakevenModeProjection {
            val adjLeg = if (rawLeg.outcome == "breakeven_waiting" && !evalNow.isBefore(entryValidUntil)) {
                rawLeg.copy(outcome = "breakeven_closed", exitTime = rawLeg.breakevenExitAt ?: entryValidUntil.toString())
            } else rawLeg
            val sized = enrichLegSizing(
                lg = adjLeg,
                fallbackEntryPrice = fallbackEp,
                stopLoss = stopLoss,
                targets = targets,
                pnlCurrency = pnlCurrency,
                catKey = catKey,
                prof = prof,
                effectiveLotSize = effectiveLotSize,
                calcMoney = ::calcMoney,
                positionLabelFor = ::positionLabelFor
            )
            return BreakevenModeProjection(
                outcome = sized.outcome,
                entered = sized.entered,
                exitPrice = sized.exitPrice,
                exitTime = sized.exitTime,
                pointsPnl = sized.pointsPnl,
                moneyPnl = sized.moneyPnl,
                tp1Pnl = sized.tp1Pnl,
                tp2Pnl = sized.tp2Pnl,
                tp3Pnl = sized.tp3Pnl,
                highestTpPnl = sized.highestTpPnl,
                slPnl = sized.slPnl,
                targetsHit = sized.targetsHit,
                closedBySlAfterTp = sized.closedBySlAfterTp,
                breakevenCycles = sized.breakevenCycles,
                confidenceScore = sized.breakevenConfidenceScore,
                confidenceTier = sized.breakevenConfidenceTier,
                dwellBars = sized.breakevenDwellBars,
                peakBufferPts = sized.breakevenPeakBufferPts,
                pullbackBars = sized.breakevenPullbackBars,
                reentryAt = sized.reentryAt,
                rejectedByStrict = isStrict && sized.breakevenCycles == 0 && sized.breakevenConfidenceScore != null,
                analysisOnly = sized.analysisOnly
            )
        }

        val isManualReviewHold = status == "manual_review"
        val simVerifiableSig = VerifiableSignal(
            direction = record.direction,
            entryPrice = entryPrice,
            additionalEntries = additionalEntries,
            stopLoss = stopLoss,
            targets = targets,
            entryMode = entryMode,
            entryStartTimesIso = entryStartTimesIso
        )
        val (simBeLegs, simBeAvg) = if (candles.isNotEmpty() && !isManualReviewHold && (entryPrice != null || entryMode == "market_now")) {
            val baseSimCfg = resolveBreakevenSimConfig(allSettings)
            val beRes = VerificationEngine.verifyDetailed(
                signal = simVerifiableSig,
                candles = candles,
                tolerance = tolerance,
                entryCutoffIso = entryValidUntil.toString(),
                allowPreEntryTrigger = record.manualReviewStatus.equals("resolved", ignoreCase = true),
                breakevenConfig = baseSimCfg.copy(enabled = true, strictManualBreakeven = false)
            )
            beRes.timeline.legs to beRes.timeline.averageLeg
        } else emptyList<LegResult>() to null

        val (simStrictLegs, simStrictAvg) = if (candles.isNotEmpty() && !isManualReviewHold && (entryPrice != null || entryMode == "market_now")) {
            val baseSimCfg = resolveBreakevenSimConfig(allSettings)
            val strictRes = VerificationEngine.verifyDetailed(
                signal = simVerifiableSig,
                candles = candles,
                tolerance = tolerance,
                entryCutoffIso = entryValidUntil.toString(),
                allowPreEntryTrigger = record.manualReviewStatus.equals("resolved", ignoreCase = true),
                breakevenConfig = baseSimCfg.copy(enabled = true, strictManualBreakeven = true)
            )
            strictRes.timeline.legs to strictRes.timeline.averageLeg
        } else emptyList<LegResult>() to null

        val finalLegsWithSims = enrichedLegs.mapIndexed { idx, lg ->
            val fallbackEp = lg.entryPrice.takeIf { it > 0.0 } ?: (entryPrice ?: 0.0)
            val beProj = simBeLegs.getOrNull(idx)?.let { legToProjection(it, fallbackEp, isStrict = false) }
            val strictProj = simStrictLegs.getOrNull(idx)?.let { legToProjection(it, fallbackEp, isStrict = true) }
            lg.copy(beSim = beProj, beStrictSim = strictProj)
        }
        val finalAvgWithSims = enrichedAvgLeg?.let { avgLg ->
            val beProj = simBeAvg?.let { legToProjection(it, avgEntryFallback, isStrict = false) }
            val strictProj = simStrictAvg?.let { legToProjection(it, avgEntryFallback, isStrict = true) }
            avgLg.copy(beSim = beProj, beStrictSim = strictProj)
        }

        val mainLegs = enrichedLegs.filter { it.entered && !it.analysisOnly }
        val enteredCount = if (isManualReviewHold) 0 else mainLegs.size
        val highestTpTotalPnl = if (isManualReviewHold) 0.0 else DefaultRulesEngine.roundValue(
            mainLegs.sumOf { it.highestTpPnl },
            2
        )
        val tp1RealizedTotal = if (isManualReviewHold) 0.0 else DefaultRulesEngine.roundValue(
            mainLegs.sumOf { it.moneyPnl },
            2
        )

        // Default TP1/TP2/TP3/SL P&L matrix sums across active main entered legs (or all entries if pending/unfilled),
        // excluding legs marked analysisOnly after a prior entry hit TP directly.
        val activeLegsForMatrix = mainLegs.ifEmpty {
            if (enrichedLegs.isNotEmpty()) enrichedLegs
            else allEntriesOrdered.mapIndexed { idx, ep ->
                LegResult(idx + 1, ep, false, null, "pending", null, null, 0.0, emptyList())
            }
        }
        val tpHitTimeByNum = mutableMapOf<Int, String>()
        for (ev in vRes.timeline.events) {
            if (ev.type == "tp_hit") {
                val m = Regex("TP(\\d+)", RegexOption.IGNORE_CASE).find(ev.label)
                val num = m?.groupValues?.get(1)?.toIntOrNull()
                if (num != null && num !in tpHitTimeByNum) tpHitTimeByNum[num] = ev.candleTime
            }
        }
        val tpLevels = targets.mapIndexed { idx, tPrice ->
            val tpNum = idx + 1
            val hit = vRes.timeline.maxTpHit >= tpNum || tpNum in tpHitTimeByNum
            val avgPts = if (activeLegsForMatrix.isNotEmpty()) {
                DefaultRulesEngine.roundValue(activeLegsForMatrix.map { calcPoints(it.entryPrice, tPrice) }.average(), 4)
            } else 0.0
            val sumMoney = DefaultRulesEngine.roundValue(
                activeLegsForMatrix.sumOf { if (it.entryPrice > 0.0) calcMoney(it.entryPrice, tPrice) else 0.0 },
                2
            )
            TargetLevelPnl(
                index = tpNum,
                targetPrice = tPrice,
                pointsPnl = avgPts,
                moneyPnl = sumMoney,
                hit = hit,
                hitAt = tpHitTimeByNum[tpNum]
            )
        }
        val tp1PnlAmount = tpLevels.getOrNull(0)?.moneyPnl ?: 0.0
        val tp2PnlAmount = tpLevels.getOrNull(1)?.moneyPnl ?: 0.0
        val tp3PnlAmount = tpLevels.getOrNull(2)?.moneyPnl ?: 0.0
        val slPnlAmount = if (stopLoss != null && activeLegsForMatrix.isNotEmpty()) {
            DefaultRulesEngine.roundValue(
                activeLegsForMatrix.sumOf { if (it.entryPrice > 0.0) calcMoney(it.entryPrice, stopLoss) else 0.0 },
                2
            )
        } else 0.0

        // Headline realized P&L reflects standard combined entries while Average Entry stays available for analysis
        val totalPnl = tp1RealizedTotal

        val initialWait = allSettings["verification_initial_wait_minutes"]?.toIntOrNull() ?: 15
        if (status == "awaiting_market_data") {
            if (fetchError != null) detail = "Awaiting market data ($fetchError)"
            if (runType == "manual" && fullSigStart.isBefore(Instant.now().minus(Duration.ofMinutes(initialWait.toLong())))) {
                status = "historical_data_missing"
                detail = if (fetchError != null) {
                    "Historical provider fetch could not supply candles: $fetchError"
                } else {
                    "Provider returned 0 candles for $resolvedLabel."
                }
            }
        }

        val enrichedTimeline = vRes.timeline.copy(
            events = finalEvents,
            legs = finalLegsWithSims,
            averageLeg = finalAvgWithSims
        )
        val now = TimeUtils.utcNowIso()

        core.updateSignalVerificationStatus(signalId, status, status, now)
        if (isManualReviewHold && !record.manualReviewStatus.equals("resolved", ignoreCase = true)) {
            core.updateSignalManualReviewStatus(signalId, "required", now)
        }
        verDao.insertSignalAnalysis(
            SignalAnalysisEntity(signalId = signalId, analyzedAt = now, decision = status, detail = detail, candleTime = candleTime)
        )
        verDao.upsertTradeResult(
            signalId = signalId,
            entryHitAt = enrichedTimeline.entryHitAt,
            targetHitAt = enrichedTimeline.firstTargetHitAt,
            stopLossHitAt = enrichedTimeline.stopLossHitAt,
            eventsJson = JsonUtils.eventsToJson(enrichedTimeline.events),
            result = status,
            detail = detail,
            pnlAmount = totalPnl,
            pnlCurrency = pnlCurrency,
            tradesCount = enteredCount,
            legsJson = JsonUtils.legsToJson(finalLegsWithSims, finalAvgWithSims),
            maxTpHit = enrichedTimeline.maxTpHit,
            allTargetsHit = if (enrichedTimeline.allTargetsHit) 1 else 0,
            closedBySlAfterTp = if (enrichedTimeline.closedBySlAfterTp) 1 else 0,
            tp1PnlAmount = tp1PnlAmount,
            tp2PnlAmount = tp2PnlAmount,
            tp3PnlAmount = tp3PnlAmount,
            highestTpPnlAmount = highestTpTotalPnl,
            slPnlAmount = slPnlAmount,
            tpLevelsJson = JsonUtils.tpLevelsToJson(tpLevels),
            updatedAt = now,
            closestEntryPrice = closestEntryPrice,
            closestEntryTime = closestEntryTime,
            closestEntryGap = closestEntryGap,
            missedTpLevel = missedTpLevel,
            missedOutcomeTime = missedOutcomeTime
        )
        verDao.finishVerificationRun(runId, now, status, detail, candleTime)

        // When verified manually (e.g. from Manual Needed filter), keep verification_schedules in sync
        if (runType.equals("manual", ignoreCase = true)) {
            val sched = verDao.getScheduleForSignal(signalId)
            if (sched != null) {
                val isDone = status in TERMINAL_STATUSES ||
                    (status == "target_hit" && enrichedTimeline.allTargetsHit) ||
                    (status == "target_hit" && enrichedTimeline.closedBySlAfterTp)
                val expDt = SignalLifecyclePolicy.effectiveExpiresAt(fullSigStart, TimeUtils.parseUtcInstant(sched.expiresAt), monitorDays)
                val expired = !expDt.isAfter(evalNow)
                val eligibleForAuto = SignalLifecyclePolicy.isEligibleForAutoMonitoring(
                    signalStart = fullSigStart,
                    now = evalNow,
                    category = record.category,
                    symbol = record.symbol,
                    optionType = record.optionType,
                    entryExpiryHours = entryExpiryHours
                )
                val statusNote = if (enrichedTimeline.closedBySlAfterTp) "target_hit_sl_closed" else status
                when {
                    status == "manual_review" -> {
                        verDao.markScheduleManualRequired(sched.id, detail.take(250), now)
                        eventBus.emit(AppEvent("schedule.changed", signalId, "manual_required", detail, now))
                    }
                    isDone -> {
                        verDao.completeScheduleCycle(sched.id, "completed", now, null, statusNote, now)
                        eventBus.emit(AppEvent("schedule.changed", signalId, "completed", statusNote, now))
                    }
                    expired -> {
                        val closedNote = "Closed after ${monitorDays}-day monitoring limit ($statusNote)"
                        verDao.completeScheduleCycle(sched.id, "expired", now, null, closedNote, now)
                        eventBus.emit(AppEvent("schedule.changed", signalId, "expired", closedNote, now))
                    }
                    status == "historical_data_missing" -> {
                        verDao.markScheduleManualRequired(sched.id, "Historical data missing — manual retry available", now)
                        eventBus.emit(AppEvent("schedule.changed", signalId, "manual_required", statusNote, now))
                    }
                    status in setOf("entry_hit", "target_hit") -> {
                        // Active open trade within expiry window — monitor hourly if not already scheduled
                        val nextCheck = evalNow.plus(Duration.ofMinutes(60)).toString()
                        verDao.completeScheduleCycle(sched.id, "scheduled", now, nextCheck, statusNote, now)
                        eventBus.emit(AppEvent("schedule.changed", signalId, "scheduled", statusNote, now))
                    }
                    !eligibleForAuto -> {
                        verDao.markScheduleManualRequired(sched.id, "Manual verification checked ($statusNote)", now)
                        eventBus.emit(AppEvent("schedule.changed", signalId, "manual_required", statusNote, now))
                    }
                }
            }
        }

        eventBus.emit(AppEvent("signal.changed", signalId, status, detail, now))

        return ProcessSignalOutput(
            signalId = signalId,
            status = status,
            detail = detail,
            candleTime = candleTime,
            pnlAmount = totalPnl,
            pnlCurrency = pnlCurrency,
            tradesCount = enteredCount,
            timeline = enrichedTimeline,
            resolvedProvider = provider,
            resolvedCacheSymbol = cacheSym,
            resolvedContractSymbol = resolvedSym.takeIf { !it.startsWith(FYERS_UNRESOLVED_PREFIX) },
            resolvedTradingSymbol = resolvedTradingSym,
            lotSize = effectiveLotSize,
            lotSizeSource = lotSource,
            chartCandles = if (candles.size > CHART_CANDLE_LIMIT) candles.subList(0, CHART_CANDLE_LIMIT) else candles
        )
    }

    private data class CoalescedBatchItem(
        val signalId: Long,
        val record: SignalJoinedRow,
        val provider: String,
        val resolvedSym: String,
        val sigStart: Instant
    ) {
        val groupKey: String get() = "$provider|$resolvedSym"
    }

    private fun contractSignature(record: SignalJoinedRow): String {
        val cat = (record.category ?: "").trim().lowercase(Locale.US)
        val sym = (record.symbol ?: "").trim().uppercase(Locale.US)
        val exp = (record.expiryDate ?: "").trim().uppercase(Locale.US)
        val strike = record.strikePrice?.let { DefaultRulesEngine.formatG(it) } ?: ""
        val opt = (record.optionType ?: "").trim().uppercase(Locale.US)
        return "$cat|$sym|$exp|$strike|$opt"
    }

    private fun effectiveCandleStart(record: SignalJoinedRow): Instant {
        val fullStart = TimeUtils.truncateToMinute(TimeUtils.notificationInstant(record.notificationTime, record.receivedAt))
        val refStart = record.referenceSignalTime
            ?.let { TimeUtils.parseUtcInstant(it) }
            ?.let { TimeUtils.truncateToMinute(it) }
        return if (refStart != null && refStart.isBefore(fullStart)) refStart else fullStart
    }

    private fun isVerifiableRecord(record: SignalJoinedRow): Boolean {
        if (record.isDuplicate == 1) return false
        if (record.parsingStatus in setOf("waiting_setup", "teaser_linked")) return false
        val entryMode = record.entryMode.trim().lowercase(Locale.US).ifEmpty { "limit" }
        return !record.symbol.isNullOrBlank() &&
            !record.direction.isNullOrBlank() &&
            (record.entryPrice != null || entryMode == "market_now")
    }

    private fun activeProviderCooldown(provider: String): Pair<Instant?, String?> {
        if (provider !in setOf("angel_one", "twelve_data", "fyers")) return null to null
        val secrets = secretStore.getProviderSecrets(provider)
        val expiry = failover.getProviderCooldownExpiry(provider, secrets) ?: return null to null
        val reason = failover.getProviderCooldownReason(provider, secrets)
        return expiry to reason
    }

    internal suspend fun attemptCrossProviderFallback(
        failedProvider: String,
        error: ProviderError,
        record: SignalJoinedRow,
        start: Instant,
        end: Instant,
        bypassEmptyCooldown: Boolean,
        failedResolvedSym: String = ""
    ): Pair<String, String>? {
        if (error.category == "expired_contract") return null
        if (!failover.shouldFailover(error.category, error.httpCode)) return null
        val mode = resolveIndianProviderMode()
        if (mode == "angel_one_only" || mode == "angel_one" || mode == "fyers_only" || mode == "fyers") {
            return null
        }
        val targetProvider: String
        val targetSym: String
        when (failedProvider) {
            "twelve_data" -> {
                val canonical = canonicalMarketSymbol(record.symbol.orEmpty())
                if (canonical == "BTCUSD") {
                    targetProvider = "binance"
                    targetSym = "BTCUSDT"
                } else {
                    return null
                }
            }
            "angel_one" -> {
                if (!isProviderConfiguredAndReady("fyers")) return null
                val fyersRes = resolveFyersSymbolForSignal(record)
                if (fyersRes !is FyersResolutionResult.Resolved) return null
                targetProvider = "fyers"
                targetSym = fyersRes.fyersSymbol
            }
            "fyers" -> {
                if (mode != "fyers_then_angel_one" || !isProviderConfiguredAndReady("angel_one")) return null
                val cat = (record.category ?: "").trim().lowercase(Locale.US)
                val sym = (record.symbol ?: "").trim().uppercase(Locale.US)
                val resolved = autoResolveAngelInstrument(record, cat, sym, allowNetworkResolution = true) ?: return null
                targetProvider = "angel_one"
                targetSym = resolved
            }
            else -> return null
        }

        return try {
            fetchCandlesForResolvedContract(
                provider = targetProvider,
                resolvedSym = targetSym,
                start = start,
                end = end,
                sampleItem = record,
                bypassEmptyCooldown = bypassEmptyCooldown
            )
            val startIso = TimeUtils.truncateToMinute(start).toString()
            val targetCacheSym = normalizeCacheSymbol(
                targetProvider,
                if (":" in targetSym) targetSym.substringAfter(":") else targetSym
            )
            val hasTargetCandles = targetCacheSym.isNotBlank() && db.marketDao().getCandlesSince(
                provider = targetProvider,
                symbol = targetCacheSym,
                startIso = startIso,
                limit = 1,
                intervals = MarketDao.ONE_MINUTE_INTERVALS
            ).isNotEmpty()
            if (!hasTargetCandles) {
                val failedCacheSym = if (failedResolvedSym.isNotBlank()) {
                    normalizeCacheSymbol(
                        failedProvider,
                        if (":" in failedResolvedSym) failedResolvedSym.substringAfter(":") else failedResolvedSym
                    )
                } else ""
                val hasFailedCache = failedCacheSym.isNotBlank() && db.marketDao().getCandlesSince(
                    provider = failedProvider,
                    symbol = failedCacheSym,
                    startIso = startIso,
                    limit = 1,
                    intervals = MarketDao.ONE_MINUTE_INTERVALS
                ).isNotEmpty()
                if (hasFailedCache) return null
            }
            logFailoverEvent(failedProvider, failedProvider, targetProvider, error.category, error.message)
            targetProvider to targetSym
        } catch (_: Exception) {
            null
        }
    }

    private data class BatchPrefetchResult(
        val errors: Map<String, String?>,
        val resolvedOverrides: Map<String, Pair<String, String>>
    )

    /**
     * Coalesces signals sharing the same (provider, resolvedSym) into a single merged
     * [earliestStart, batchNow] fetch per contract, dispatching each provider concurrently so
     * slow providers (e.g. Twelve Data 8s spacing) do not block faster providers, while
     * keeping calls within each provider sequential and respectful of per-slot rate limits.
     */
    private suspend fun coalesceAndPrefetchBatch(
        items: List<CoalescedBatchItem>,
        batchNow: Instant,
        bypassEmptyCooldown: Boolean,
        onGroupDone: (completedGroups: Int, totalGroups: Int, symbol: String?) -> Unit = { _, _, _ -> }
    ): BatchPrefetchResult {
        if (items.isEmpty()) return BatchPrefetchResult(emptyMap(), emptyMap())
        val groupErrors = ConcurrentHashMap<String, String?>()
        val groupOverrides = ConcurrentHashMap<String, Pair<String, String>>()
        val byProvider = items.groupBy { it.provider }
        val totalGroups = items.groupBy { it.groupKey }.size
        val doneGroups = java.util.concurrent.atomic.AtomicInteger(0)
        coroutineScope {
            for ((_, providerItems) in byProvider) {
                launch {
                    val contractGroups = providerItems.groupBy { it.groupKey }
                    for ((groupKey, members) in contractGroups) {
                        val sample = members.first()
                        val earliestStart = members.minOf { it.sigStart }
                        val (cooldownExpiry, cooldownReason) = activeProviderCooldown(sample.provider)
                        if (cooldownExpiry != null) {
                            val fallback = attemptCrossProviderFallback(
                                failedProvider = sample.provider,
                                error = ProviderError(
                                    cooldownReason ?: "${sample.provider} temporarily in cooldown.",
                                    httpCode = 429,
                                    category = "rate_limited"
                                ),
                                record = sample.record,
                                start = earliestStart,
                                end = batchNow,
                                bypassEmptyCooldown = bypassEmptyCooldown,
                                failedResolvedSym = sample.resolvedSym
                            )
                            if (fallback != null) {
                                groupOverrides[groupKey] = fallback
                            } else {
                                // Provider is actively in cooldown across all slots — skip network hammering,
                                // keep error reason so signals with cached data still evaluate locally.
                                groupErrors[groupKey] = cooldownReason ?: "${sample.provider} temporarily in cooldown."
                            }
                            val doneNow = doneGroups.incrementAndGet()
                            onGroupDone(doneNow, totalGroups, sample.record.symbol)
                            continue
                        }
                        try {
                            fetchCandlesForResolvedContract(
                                provider = sample.provider,
                                resolvedSym = sample.resolvedSym,
                                start = earliestStart,
                                end = batchNow,
                                sampleItem = sample.record,
                                bypassEmptyCooldown = bypassEmptyCooldown
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: ProviderError) {
                            val fallback = attemptCrossProviderFallback(
                                failedProvider = sample.provider,
                                error = e,
                                record = sample.record,
                                start = earliestStart,
                                end = batchNow,
                                bypassEmptyCooldown = bypassEmptyCooldown,
                                failedResolvedSym = sample.resolvedSym
                            )
                            if (fallback != null) {
                                groupOverrides[groupKey] = fallback
                            } else {
                                groupErrors[groupKey] = e.message?.take(400) ?: "provider fetch error"
                            }
                        } catch (e: Exception) {
                            groupErrors[groupKey] = e.message?.take(400) ?: "provider fetch error"
                        } finally {
                            val doneNow = doneGroups.incrementAndGet()
                            onGroupDone(doneNow, totalGroups, sample.record.symbol)
                        }
                    }
                }
            }
        }
        return BatchPrefetchResult(groupErrors, groupOverrides)
    }

    suspend fun processSignalsBatch(
        signalIds: List<Long>,
        runType: String = "manual",
        jobId: String = "",
        emitProgress: Boolean = false,
        onProgress: suspend (completed: Int, total: Int, phase: String, signalId: Long?, symbol: String?) -> Unit = { _, _, _, _, _ -> }
    ): List<ProcessSignalOutput> {
        val cleanIds = signalIds.distinct()
        if (cleanIds.isEmpty()) return emptyList()
        val ordered = db.coreDao().getSignalIdsOrderedOldestFirst(cleanIds).toMutableList()
        val found = ordered.toSet()
        for (id in cleanIds) {
            if (id !in found) ordered += id
        }

        val total = ordered.size
        val effectiveJobId = jobId.ifBlank { "proc-${System.currentTimeMillis()}" }
        fun pushProgress(active: Boolean, completed: Int, phase: String, signalId: Long?, symbol: String?, msg: String) {
            if (!emitProgress) return
            eventBus.updateBatchProgress(
                BatchProgressState(
                    active = active,
                    action = "process",
                    jobId = effectiveJobId,
                    completed = completed,
                    total = total,
                    currentSignalId = signalId,
                    symbol = symbol,
                    phase = phase,
                    message = msg,
                    updatedAt = TimeUtils.utcNowIso()
                )
            )
        }

        val core = db.coreDao()
        val batchNow = Instant.now()
        val resolvedBySig = mutableMapOf<String, Pair<String, String>>()
        val resolvedBySignalId = mutableMapOf<Long, Pair<String, String>>()
        val symbolBySignalId = mutableMapOf<Long, String?>()
        val coalescedItems = mutableListOf<CoalescedBatchItem>()
        val results = ArrayList<ProcessSignalOutput>(total)

        pushProgress(true, 0, "prefetch", null, null, "0/$total (Preparing candles...)")
        onProgress(0, total, "prefetch", null, null)

        try {
            for (sid in ordered) {
                val rec = core.getSignalJoinedById(sid) ?: continue
                symbolBySignalId[sid] = rec.symbol
                if (!isVerifiableRecord(rec)) continue
                val sigKey = contractSignature(rec)
                val resolved = resolvedBySig.getOrPut(sigKey) {
                    resolveSignalProvider(rec, allowNetworkResolution = true)
                }
                resolvedBySignalId[sid] = resolved
                val sigStart = effectiveCandleStart(rec)
                coalescedItems += CoalescedBatchItem(sid, rec, resolved.first, resolved.second, sigStart)
            }

            val prefetch = coalesceAndPrefetchBatch(
                items = coalescedItems,
                batchNow = batchNow,
                bypassEmptyCooldown = runType.equals("manual", ignoreCase = true)
            ) { doneGroups, totalGroups, sym ->
                val symTag = sym?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                pushProgress(true, 0, "prefetch", null, sym, "0/$total • Fetching candles $doneGroups/$totalGroups$symTag")
            }
            val groupKeyBySignalId = coalescedItems.associate { it.signalId to it.groupKey }

            for ((idx, sid) in ordered.withIndex()) {
                val gKey = groupKeyBySignalId[sid]
                val preResolved = (gKey?.let { prefetch.resolvedOverrides[it] }) ?: resolvedBySignalId[sid]
                val out = if (preResolved != null && gKey != null) {
                    processSignal(
                        signalId = sid,
                        runType = runType,
                        preResolved = preResolved,
                        skipNetworkFetch = true,
                        preFetchError = prefetch.errors[gKey]
                    )
                } else {
                    processSignal(sid, runType)
                }
                results += out
                val completed = idx + 1
                val sym = symbolBySignalId[sid]
                val symTag = sym?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                pushProgress(true, completed, "evaluating", sid, sym, "$completed/$total$symTag")
                onProgress(completed, total, "evaluating", sid, sym)
            }
            return results
        } finally {
            pushProgress(false, results.size, "done", null, null, "${results.size}/$total")
        }
    }

    suspend fun reconcileOnStartup(force: Boolean = false) {
        if (!force && !startupReconcileRan.compareAndSet(false, true)) {
            return
        }
        runCatching { repairPoisonedExpiryAndMcxLotRows() }
        runCatching { repairLotPriorityAndDefaultRulesV2() }
        runCatching { repairComexCategoryAndExpiredContractsV3() }
        val verDao = db.verificationDao()
        val now = Instant.now()
        val nowIso = now.toString()
        val staleCutoff = now.minus(Duration.ofMinutes(5)).toString()
        val recovered = verDao.recoverStaleProcessingLeases(staleCutoff, nowIso)
        val reconciled = reconcileStaleSchedules(now)
        lastStaleReconcileMs = System.currentTimeMillis()
        lastStaleReconcileIstDate = SignalLifecyclePolicy.todayIst(now)
        runCatching { pruneOldLogsIfDue() }
        if (recovered > 0 || reconciled > 0) {
            eventBus.emit(AppEvent("schedule.changed", null, "reconciled", "recovered=$recovered, reconciled=$reconciled", nowIso))
        }
    }

    /**
     * Periodically caps diagnostic/sync log tables so SQLite stays compact and fast over weeks of use.
     */
    suspend fun pruneOldLogsIfDue(force: Boolean = false): Int {
        val nowMs = System.currentTimeMillis()
        if (!force && lastLogPruneMs > 0L && (nowMs - lastLogPruneMs) < LOG_PRUNE_INTERVAL_MS) {
            return 0
        }
        lastLogPruneMs = nowMs
        var deleted = 0
        runCatching { deleted += db.coreDao().pruneOldSystemLogs(500) }
        runCatching { deleted += db.coreDao().pruneOldSyncLogs(200) }
        runCatching { deleted += db.marketDao().pruneOldApiRequestLogs(1000) }
        return deleted
    }

    /**
     * Computes exact event-driven sleep duration until the earliest scheduled verification job,
     * capped at [maxSleepMs] (default 5 min) so stale-lease recovery and day-rollover hygiene still run.
     */
    suspend fun computeNextWakeHint(
        now: Instant = Instant.now(),
        maxSleepMs: Long = MAX_SCHEDULER_SLEEP_MS
    ): SchedulerSleepHint {
        val core = db.coreDao()
        val autoEnabled = (core.getSetting("automatic_verification_enabled") ?: "true")
            .equals("true", ignoreCase = true)
        if (!autoEnabled) {
            return SchedulerSleepHint(
                sleepMs = maxSleepMs,
                nextWakeAtIso = null,
                activeScheduleCount = 0,
                reason = "Auto-verification paused"
            )
        }
        val verDao = db.verificationDao()
        val nowIso = now.toString()
        val activeCount = verDao.countActiveScheduled(nowIso)
        if (activeCount <= 0) {
            return SchedulerSleepHint(
                sleepMs = maxSleepMs,
                nextWakeAtIso = null,
                activeScheduleCount = 0,
                reason = "Event-driven sleep • waiting for new signals"
            )
        }
        val nextIso = verDao.getNextScheduledAt(nowIso)
        val nextInst = TimeUtils.parseUtcInstant(nextIso)
            ?: return SchedulerSleepHint(
                sleepMs = maxSleepMs,
                nextWakeAtIso = null,
                activeScheduleCount = activeCount,
                reason = "Event-driven sleep • $activeCount scheduled"
            )
        val deltaMs = Duration.between(now, nextInst).toMillis()
        if (deltaMs <= 0L) {
            return SchedulerSleepHint(
                sleepMs = 1_000L,
                nextWakeAtIso = nextIso,
                activeScheduleCount = activeCount,
                reason = "Due now ($activeCount active)"
            )
        }
        val cappedSleepMs = deltaMs.coerceIn(2_000L, maxSleepMs)
        val label = when {
            deltaMs >= 3_600_000L -> {
                val hrs = deltaMs / 3_600_000L
                val mins = (deltaMs % 3_600_000L) / 60_000L
                "Event-driven sleep • next check in ${hrs}h ${mins}m ($activeCount queued)"
            }
            deltaMs >= 60_000L -> {
                val mins = (deltaMs + 30_000L) / 60_000L
                "Event-driven sleep • next check in ${mins}m ($activeCount queued)"
            }
            else -> {
                val secs = (deltaMs / 1_000L).coerceAtLeast(1L)
                "Next check in ${secs}s ($activeCount queued)"
            }
        }
        return SchedulerSleepHint(
            sleepMs = cappedSleepMs,
            nextWakeAtIso = nextIso,
            activeScheduleCount = activeCount,
            reason = label
        )
    }

    /**
     * Reconciles active `scheduled` rows across all 5 categories:
     * 1. Already-terminal signals -> `completed`.
     * 2. Untriggered signals past their same-day/6h entry validity window:
     *    - If already checked with candles (`pending` + `lastVerifiedAt != null`) -> auto-close as `entry_not_hit` (`completed`).
     *    - If from a previous day and never verified with market data -> demote to `manual_required` (zero auto API spam).
     * 3. Any schedule past `expiresAt` -> `expired` (or `entry_not_hit` if checked without entry).
     */
    suspend fun reconcileStaleSchedules(now: Instant = Instant.now()): Int {
        val core = db.coreDao()
        val verDao = db.verificationDao()
        val entryExpiryHours = core.getSetting("verification_entry_expiry_hours")?.toLongOrNull()
            ?: SignalLifecyclePolicy.DEFAULT_ENTRY_EXPIRY_HOURS
        val monitorDays = SignalLifecyclePolicy.resolveTradeMonitorDays(core.getSetting("verification_expiry_days"))
        val nowIso = now.toString()
        val activeSchedules = verDao.getAllScheduled()
        if (activeSchedules.isEmpty()) return 0

        var changed = 0
        for (sched in activeSchedules) {
            val rec = core.getSignalJoinedById(sched.signalId)
            if (rec == null) {
                verDao.completeScheduleCycle(sched.id, "completed", nowIso, null, "missing", nowIso)
                changed++
                continue
            }
            if (rec.parsingStatus in setOf("waiting_setup", "teaser_linked")) {
                verDao.deleteScheduleForSignal(rec.id)
                changed++
                continue
            }

            val allTargetsHit = (rec.allTargetsHit ?: 0) == 1
            val closedBySlAfterTp = (rec.closedBySlAfterTp ?: 0) == 1
            if (rec.verificationStatus == "manual_review") {
                verDao.markScheduleManualRequired(sched.id, rec.tradeDetail?.take(250) ?: "Manual review needed", nowIso)
                changed++
                continue
            }
            val isTerminal = rec.verificationStatus in TERMINAL_STATUSES ||
                (rec.verificationStatus == "target_hit" && (allTargetsHit || closedBySlAfterTp))
            if (isTerminal) {
                verDao.completeScheduleCycle(sched.id, "completed", nowIso, null, rec.verificationStatus, nowIso)
                changed++
                continue
            }

            val sigStart = TimeUtils.truncateToMinute(TimeUtils.notificationInstant(rec.notificationTime, rec.receivedAt))
            val entryValidUntil = SignalLifecyclePolicy.entryValidUntil(
                signalStart = sigStart,
                category = rec.category,
                symbol = rec.symbol,
                optionType = rec.optionType,
                entryExpiryHours = entryExpiryHours
            )
            val eligibleForAuto = SignalLifecyclePolicy.isEligibleForAutoMonitoring(
                signalStart = sigStart,
                now = now,
                category = rec.category,
                symbol = rec.symbol,
                optionType = rec.optionType,
                entryExpiryHours = entryExpiryHours
            )
            val effectiveExp = SignalLifecyclePolicy.effectiveExpiresAt(
                signalStart = sigStart,
                storedExpiresAt = TimeUtils.parseUtcInstant(sched.expiresAt),
                monitorDays = monitorDays
            )
            val expired = !effectiveExp.isAfter(now)
            val hasEntered = !rec.entryHitAt.isNullOrBlank() || rec.verificationStatus in setOf("entry_hit", "target_hit")

            if (!hasEntered && !eligibleForAuto && !now.isBefore(entryValidUntil)) {
                val checkedAfterCutoff = rec.verificationStatus == "pending" && !sched.lastVerifiedAt.isNullOrBlank() &&
                    TimeUtils.parseUtcInstant(sched.lastVerifiedAt)?.let { !it.isBefore(entryValidUntil) } == true
                if (checkedAfterCutoff) {
                    val (reconciledStatus, reconciledDetail, reconciledEvents, nearMeta) = evaluateCachedNearEntryForReconcile(
                        rec = rec,
                        sigStart = sigStart,
                        entryValidUntil = entryValidUntil,
                        entryExpiryHours = entryExpiryHours
                    )
                    core.updateSignalVerificationStatus(rec.id, reconciledStatus, reconciledStatus, nowIso)
                    verDao.upsertTradeResult(
                        signalId = rec.id,
                        entryHitAt = null,
                        targetHitAt = null,
                        stopLossHitAt = null,
                        eventsJson = reconciledEvents,
                        result = reconciledStatus,
                        detail = reconciledDetail,
                        pnlAmount = 0.0,
                        pnlCurrency = rec.pnlCurrency ?: "INR",
                        tradesCount = 0,
                        legsJson = rec.legsJson ?: "[]",
                        maxTpHit = 0,
                        allTargetsHit = 0,
                        closedBySlAfterTp = 0,
                        tp1PnlAmount = rec.tp1PnlAmount ?: 0.0,
                        tp2PnlAmount = rec.tp2PnlAmount ?: 0.0,
                        tp3PnlAmount = rec.tp3PnlAmount ?: 0.0,
                        highestTpPnlAmount = 0.0,
                        slPnlAmount = rec.slPnlAmount ?: 0.0,
                        tpLevelsJson = rec.tpLevelsJson ?: "[]",
                        updatedAt = nowIso,
                        closestEntryPrice = nearMeta?.closestPrice,
                        closestEntryTime = nearMeta?.closestTime,
                        closestEntryGap = nearMeta?.gap,
                        missedTpLevel = nearMeta?.maxTpTouched?.takeIf { it > 0 },
                        missedOutcomeTime = nearMeta?.firstOutcomeTime
                    )
                    verDao.completeScheduleCycle(sched.id, "completed", nowIso, null, reconciledStatus, nowIso)
                    changed++
                    continue
                }
                if (!eligibleForAuto) {
                    verDao.markScheduleManualRequired(
                        scheduleId = sched.id,
                        lastResult = "Previous-day signal — manual market verification needed",
                        updatedAt = nowIso
                    )
                    changed++
                    continue
                }
            }

            if (!hasEntered && !eligibleForAuto) {
                verDao.markScheduleManualRequired(
                    scheduleId = sched.id,
                    lastResult = "Previous-day signal — manual market verification needed",
                    updatedAt = nowIso
                )
                changed++
                continue
            }

            if (expired) {
                val closedNote = "Closed after ${monitorDays}-day monitoring limit (${rec.verificationStatus})"
                verDao.completeScheduleCycle(sched.id, "expired", nowIso, null, closedNote, nowIso)
                changed++
            }
        }
        return changed
    }

    private data class ReconcileNearOutcome(
        val status: String,
        val detail: String,
        val eventsJson: String,
        val nearMeta: NearEntryInfo?
    )

    private fun formatNearEntryDetail(
        near: NearEntryInfo,
        status: String,
        entryExpiryHours: Long,
        entryValidUntil: Instant
    ): String {
        val targetStr = DefaultRulesEngine.formatG(near.targetEntry)
        val closestStr = DefaultRulesEngine.formatG(near.closestPrice)
        val gapStr = DefaultRulesEngine.formatG(near.gap)
        val gapPct = if (near.targetEntry > 0.0) {
            DefaultRulesEngine.roundValue(100.0 * near.gap / near.targetEntry, 2)
        } else 0.0
        val closestIst = SignalLifecyclePolicy.formatIstTime(
            TimeUtils.parseUtcInstant(near.closestTime) ?: entryValidUntil
        )
        val outcomeTag = when (status) {
            "missed_entry_tp" -> "TP${maxOf(1, near.maxTpTouched)}${if (near.slTouched) " (and SL)" else ""} touched without fill — excluded from P&L."
            "missed_entry_sl" -> "SL${if (near.maxTpTouched > 0) " (and TP${near.maxTpTouched})" else ""} touched without fill — excluded from P&L."
            else -> "Trade automatically closed."
        }
        return "Entry not hit ($targetStr) within ${entryExpiryHours}h / same-day window; closest candle reached $closestStr ($gapStr pts / $gapPct% away at $closestIst). $outcomeTag"
    }

    private suspend fun evaluateCachedNearEntryForReconcile(
        rec: SignalJoinedRow,
        sigStart: Instant,
        entryValidUntil: Instant,
        entryExpiryHours: Long
    ): ReconcileNearOutcome {
        val defaultCloseDetail = "Entry not hit within ${entryExpiryHours}h / same-day window (valid until ${SignalLifecyclePolicy.formatIstCutoff(entryValidUntil)}). Trade automatically closed."
        val defaultEvents = rec.eventsJson ?: "[]"
        val entryPrice = rec.entryPrice
            ?: return ReconcileNearOutcome("entry_not_hit", defaultCloseDetail, defaultEvents, null)
        val direction = rec.direction?.trim()?.uppercase(Locale.US)
            ?.takeIf { it in setOf("BUY", "SELL") }
            ?: return ReconcileNearOutcome("entry_not_hit", defaultCloseDetail, defaultEvents, null)

        val additionalEntries = JsonUtils.jsonToDoubleList(rec.additionalEntries)
        val targets = JsonUtils.jsonToDoubleList(rec.targets)
        val tolerance = db.coreDao().getSetting("entry_tolerance")?.toDoubleOrNull() ?: 0.0
        val (provider, resolvedSym) = resolveSignalProvider(rec, allowNetworkResolution = false)
        if (resolvedSym.startsWith(FYERS_UNRESOLVED_PREFIX)) {
            return ReconcileNearOutcome("entry_not_hit", defaultCloseDetail, defaultEvents, null)
        }
        val rawSym = if (":" in resolvedSym) resolvedSym.substringAfter(":") else resolvedSym
        val cacheSym = normalizeCacheSymbol(provider, rawSym)
        val candleStart = effectiveCandleStart(rec)
        val cachedCandles = loadSignalCandlesWithSiblingCache(
            record = rec,
            provider = provider,
            resolvedSym = resolvedSym,
            cacheSym = cacheSym,
            startIso = candleStart.toString(),
            limit = VERIFICATION_CANDLE_LIMIT
        )
        if (cachedCandles.isEmpty()) {
            return ReconcileNearOutcome("entry_not_hit", defaultCloseDetail, defaultEvents, null)
        }

        val allEntries = buildList {
            add(entryPrice)
            for (extra in additionalEntries) {
                if (extra !in this) add(extra)
            }
        }
        val refStartIso = rec.referenceSignalTime
            ?.let { TimeUtils.parseUtcInstant(it) }
            ?.let { TimeUtils.truncateToMinute(it).toString() }
        val startIso = refStartIso ?: sigStart.toString()
        val entryStarts = allEntries.map { startIso }

        val vRes = VerificationEngine.verifyDetailed(
            signal = VerifiableSignal(
                direction = direction,
                entryPrice = entryPrice,
                additionalEntries = additionalEntries,
                stopLoss = rec.stopLoss,
                targets = targets,
                entryMode = rec.entryMode,
                entryStartTimesIso = entryStarts
            ),
            candles = cachedCandles,
            tolerance = tolerance,
            entryCutoffIso = entryValidUntil.toString()
        )
        val near = vRes.timeline.nearEntry
        if (vRes.status == "pending" && near != null) {
            val resolvedStatus = if (near.missedOutcome in setOf("missed_entry_tp", "missed_entry_sl")) {
                near.missedOutcome
            } else {
                "entry_not_hit"
            }
            val events = VerificationEngine.buildNearEntryEvents(
                near = near,
                targets = targets,
                stopLoss = rec.stopLoss,
                candles = cachedCandles,
                tolerance = tolerance,
                entryStartIso = startIso,
                entryCutoffIso = entryValidUntil.toString()
            )
            return ReconcileNearOutcome(
                status = resolvedStatus,
                detail = formatNearEntryDetail(near, resolvedStatus, entryExpiryHours, entryValidUntil),
                eventsJson = JsonUtils.eventsToJson(events),
                nearMeta = near
            )
        }
        return ReconcileNearOutcome("entry_not_hit", defaultCloseDetail, defaultEvents, null)
    }

    suspend fun runDueSchedules(): Int {
        val core = db.coreDao()
        val verDao = db.verificationDao()
        val settings = core.getAllSettings().associate { it.key to it.value }
        if ((settings["automatic_verification_enabled"] ?: "true").lowercase(Locale.US) != "true") {
            return 0
        }

        val batchNow = Instant.now()
        val nowIso = batchNow.toString()
        // Recover stale crashed leases; throttle full stale-schedule scan to once per 5 min or IST day rollover
        verDao.recoverStaleProcessingLeases(batchNow.minus(Duration.ofMinutes(5)).toString(), nowIso)
        val nowMs = System.currentTimeMillis()
        val todayIst = SignalLifecyclePolicy.todayIst(batchNow)
        if (lastStaleReconcileMs == 0L ||
            (nowMs - lastStaleReconcileMs) >= STALE_RECONCILE_INTERVAL_MS ||
            lastStaleReconcileIstDate != todayIst
        ) {
            reconcileStaleSchedules(batchNow)
            lastStaleReconcileMs = nowMs
            lastStaleReconcileIstDate = todayIst
        }
        runCatching { pruneOldLogsIfDue() }

        val fastPhaseMins = settings["verification_fast_phase_minutes"]?.toLongOrNull() ?: 60L
        val extendedIntervalMins = settings["verification_extended_interval_minutes"]?.toLongOrNull() ?: 60L
        val defaultRepeatMins = settings["verification_repeat_minutes"]?.toLongOrNull() ?: 15L
        val retryMins = settings["verification_retry_minutes"]?.toLongOrNull() ?: 15L
        val entryExpiryHours = settings["verification_entry_expiry_hours"]?.toLongOrNull()
            ?: SignalLifecyclePolicy.DEFAULT_ENTRY_EXPIRY_HOURS
        val monitorDays = SignalLifecyclePolicy.resolveTradeMonitorDays(settings)

        val dueAll = verDao.getDueSchedules(nowIso)
        if (dueAll.isEmpty()) return 0

        data class DueJobInfo(
            val job: com.example.data.local.VerificationScheduleEntity,
            val record: SignalJoinedRow?,
            val provider: String,
            val initialResolvedSym: String
        )

        val readyJobs = mutableListOf<DueJobInfo>()
        val cooledJobs = mutableListOf<DueJobInfo>()
        val cooldownByProvider = mutableMapOf<String, Pair<Instant?, String?>>()

        // Partition due schedules using offline local provider detection so a cooled-down provider
        // (e.g. Angel One 403 backoff) never starves healthy providers (e.g. Crypto/Forex),
        // and automatically defer closed-market signals (NSE/MCX/Forex) until next open (Crypto stays 24/7).
        for (job in dueAll) {
            val rec = core.getSignalJoinedById(job.signalId)
            if (rec != null) {
                val session = SignalLifecyclePolicy.marketSessionStatus(
                    now = batchNow,
                    category = rec.category,
                    symbol = rec.symbol,
                    optionType = rec.optionType
                )
                if (!session.isOpen && session.nextOpenAt != null) {
                    val sigStart = TimeUtils.parseUtcInstant(job.signalStartAt)
                        ?: TimeUtils.notificationInstant(rec.notificationTime, rec.receivedAt)
                    val lastVer = TimeUtils.parseUtcInstant(job.lastVerifiedAt)
                    val allowFinalCatchUp = SignalLifecyclePolicy.needsPostCloseCatchUp(session, sigStart, lastVer)
                    if (!allowFinalCatchUp) {
                        val jitter = SignalLifecyclePolicy.deterministicJitterSeconds(job.signalId)
                        val deferredAt = session.nextOpenAt.plusSeconds(jitter)
                        verDao.deferScheduleNextRun(
                            scheduleId = job.id,
                            nextAt = deferredAt.toString(),
                            lastResult = session.label,
                            updatedAt = nowIso
                        )
                        continue
                    }
                }
            }
            val (prov, sym) = if (rec != null) {
                resolveSignalProvider(rec, allowNetworkResolution = false)
            } else {
                "" to ""
            }
            val cdInfo = cooldownByProvider.getOrPut(prov) { activeProviderCooldown(prov) }
            if (cdInfo.first != null) {
                if (cooledJobs.size < 25) cooledJobs += DueJobInfo(job, rec, prov, sym)
            } else {
                if (readyJobs.size < 25) readyJobs += DueJobInfo(job, rec, prov, sym)
            }
        }

        var processed = 0

        // 1. Claim, resolve, coalesce-fetch (1 call per contract), and evaluate ready-provider jobs oldest-first
        val claimedReady = mutableListOf<DueJobInfo>()
        for (info in readyJobs) {
            if (verDao.claimSchedule(info.job.id, TimeUtils.utcNowIso()) > 0) {
                claimedReady += info
            }
        }

        val resolvedBySig = mutableMapOf<String, Pair<String, String>>()
        val resolvedBySignalId = mutableMapOf<Long, Pair<String, String>>()
        val readyCoalesced = mutableListOf<CoalescedBatchItem>()

        for (info in claimedReady) {
            val rec = info.record ?: continue
            if (!isVerifiableRecord(rec)) continue
            val sigKey = contractSignature(rec)
            val resolved = resolvedBySig.getOrPut(sigKey) {
                if (info.provider == "angel_one" && ":" !in info.initialResolvedSym) {
                    // Only attempt network resolution if Angel One is not currently in cooldown
                    if (activeProviderCooldown("angel_one").first == null) {
                        resolveSignalProvider(rec, allowNetworkResolution = true)
                    } else {
                        info.provider to info.initialResolvedSym
                    }
                } else {
                    info.provider to info.initialResolvedSym
                }
            }
            resolvedBySignalId[rec.id] = resolved
            val sigStart = effectiveCandleStart(rec)
            readyCoalesced += CoalescedBatchItem(rec.id, rec, resolved.first, resolved.second, sigStart)
        }

        val readyPrefetch = coalesceAndPrefetchBatch(
            items = readyCoalesced,
            batchNow = batchNow,
            bypassEmptyCooldown = false
        )
        val groupKeyBySignalId = readyCoalesced.associate { it.signalId to it.groupKey }

        suspend fun finalizeSchedule(
            job: com.example.data.local.VerificationScheduleEntity,
            record: SignalJoinedRow?,
            provider: String,
            result: ProcessSignalOutput
        ) {
            val current = Instant.now()
            val startDt = TimeUtils.parseUtcInstant(job.signalStartAt) ?: current
            val effectiveExp = SignalLifecyclePolicy.effectiveExpiresAt(
                signalStart = startDt,
                storedExpiresAt = TimeUtils.parseUtcInstant(job.expiresAt),
                monitorDays = monitorDays
            )
            val expired = !effectiveExp.isAfter(current)
            val isTerminal = result.status in TERMINAL_STATUSES ||
                (result.status == "target_hit" && result.timeline?.allTargetsHit == true) ||
                (result.status == "target_hit" && result.timeline?.closedBySlAfterTp == true)
            val isDone = isTerminal || expired

            val entryValidUntil = SignalLifecyclePolicy.entryValidUntil(
                signalStart = startDt,
                category = record?.category,
                symbol = record?.symbol,
                optionType = record?.optionType,
                entryExpiryHours = entryExpiryHours
            )
            val eligibleForAuto = SignalLifecyclePolicy.isEligibleForAutoMonitoring(
                signalStart = startDt,
                now = current,
                category = record?.category,
                symbol = record?.symbol,
                optionType = record?.optionType,
                entryExpiryHours = entryExpiryHours
            )
            val hasEntered = result.status in setOf("entry_hit", "target_hit")

            val nextStatus: String
            val nextTime: String?
            if (result.status == "manual_review") {
                nextStatus = "manual_required"
                nextTime = null
            } else if (isDone) {
                nextStatus = if (isTerminal) "completed" else "expired"
                nextTime = null
            } else if (!hasEntered && !eligibleForAuto) {
                // Past active day without entry/candles -> hand off cleanly to manual processing
                nextStatus = "manual_required"
                nextTime = null
            } else {
                val firstCheckDt = startDt.plus(Duration.ofMinutes(job.initialWaitMinutes.toLong()))
                val ageMins = Duration.between(startDt, current).toMinutes()
                val fastInterval = if (job.intervalMinutes > 0) job.intervalMinutes.toLong() else defaultRepeatMins
                val waitMins = when {
                    result.status == "awaiting_market_data" -> if (ageMins < fastPhaseMins) retryMins else extendedIntervalMins
                    ageMins < fastPhaseMins -> fastInterval
                    else -> extendedIntervalMins
                }
                var candidateNext = current.plus(Duration.ofMinutes(waitMins))
                // For untriggered entries, schedule one final check right after entryValidUntil so it auto-closes promptly
                if (!hasEntered && current.isBefore(entryValidUntil)) {
                    val closeCheck = entryValidUntil.plusSeconds(30)
                    if (candidateNext.isAfter(closeCheck)) candidateNext = closeCheck
                }
                // For active open trades, clamp the final check to right after the configured monitorDays cap
                if (current.isBefore(effectiveExp)) {
                    val expiryCloseCheck = effectiveExp.plusSeconds(30)
                    if (candidateNext.isAfter(expiryCloseCheck)) candidateNext = expiryCloseCheck
                }
                // Align next scheduled check with active provider cooldown expiry so we never hammer early,
                // adding deterministic per-signal jitter so deferred checks do not all wake at once.
                val cdExpiry = activeProviderCooldown(provider).first
                if (cdExpiry != null) {
                    val jitterSecs = SignalLifecyclePolicy.deterministicJitterSeconds(job.signalId)
                    val afterCooldown = cdExpiry.plusSeconds(10L + jitterSecs)
                    if (afterCooldown.isAfter(candidateNext)) candidateNext = afterCooldown
                }
                var safeNext = if (candidateNext.isBefore(firstCheckDt)) firstCheckDt else candidateNext
                // Avoid waking the radio during closed market sessions (NSE/MCX/Forex) when already
                // verified post-close or when scheduling future monitoring bars; Crypto remains 24/7.
                if (record != null) {
                    val nextSession = SignalLifecyclePolicy.marketSessionStatus(
                        now = safeNext,
                        category = record.category,
                        symbol = record.symbol,
                        optionType = record.optionType
                    )
                    if (!nextSession.isOpen && !SignalLifecyclePolicy.needsPostCloseCatchUp(nextSession, startDt, current)) {
                        safeNext = SignalLifecyclePolicy.deferIfMarketClosed(
                            candidateNext = safeNext,
                            category = record.category,
                            symbol = record.symbol,
                            optionType = record.optionType,
                            stableId = job.signalId
                        )
                    }
                }
                nextStatus = "scheduled"
                nextTime = safeNext.toString()
            }
            val doneNow = TimeUtils.utcNowIso()
            val statusNote = when {
                nextStatus == "manual_required" -> "Previous-day signal — manual market verification needed"
                nextStatus == "expired" -> "Closed after ${monitorDays}-day monitoring limit (${result.status})"
                result.timeline?.closedBySlAfterTp == true -> "target_hit_sl_closed"
                else -> result.status
            }
            verDao.completeScheduleCycle(job.id, nextStatus, doneNow, nextTime, statusNote, doneNow)
            eventBus.emit(AppEvent("schedule.changed", job.signalId, nextStatus, statusNote, doneNow))
            processed++
        }

        for (info in claimedReady) {
            val gKey = groupKeyBySignalId[info.job.signalId]
            val preRes = (gKey?.let { readyPrefetch.resolvedOverrides[it] }) ?: resolvedBySignalId[info.job.signalId]
            val activeProvider = preRes?.first ?: info.provider
            val result = if (preRes != null && gKey != null) {
                processSignal(
                    signalId = info.job.signalId,
                    runType = "automatic",
                    scheduleId = info.job.id,
                    preResolved = preRes,
                    skipNetworkFetch = true,
                    preFetchError = readyPrefetch.errors[gKey]
                )
            } else {
                processSignal(info.job.signalId, "automatic", info.job.id)
            }
            finalizeSchedule(info.job, info.record, activeProvider, result)
        }

        // 2. For providers currently in cooldown, evaluate against already-cached 1m candles only
        // (zero network calls) so signals with cached bars can still progress/complete cleanly.
        for (info in cooledJobs) {
            if (verDao.claimSchedule(info.job.id, TimeUtils.utcNowIso()) == 0) continue
            val (_, cdReason) = cooldownByProvider[info.provider] ?: activeProviderCooldown(info.provider)
            val result = processSignal(
                signalId = info.job.signalId,
                runType = "automatic",
                scheduleId = info.job.id,
                preResolved = if (info.provider.isNotEmpty()) info.provider to info.initialResolvedSym else null,
                skipNetworkFetch = true,
                preFetchError = cdReason
            )
            finalizeSchedule(info.job, info.record, info.provider, result)
        }

        // 3. Scoped incremental option strike pre-caching (ATM +/- N around active pre-expiry option signals)
        try {
            val windowN = (settings["option_precache_window"]?.toIntOrNull() ?: 3).coerceIn(1, 5)
            val preEnabled = (settings["option_precache_enabled"] ?: "true").equals("true", ignoreCase = true)
            if (preEnabled) {
                precacheOptionStrikesForActiveSignals(maxStrikesEachSide = windowN)
            }
        } catch (_: Exception) {
        }

        return processed
    }

    /**
     * Scoped incremental background pre-caching for active (non-expired) option signals:
     * caches 1m candles in `[lastCachedTimestamp -> min(now, expiryClose)]` across `ATM +/- N`
     * strikes on that signal's exact expiry, respecting provider rate limits and cooldowns.
     */
    suspend fun precacheOptionStrikesForActiveSignals(
        maxStrikesEachSide: Int = 3,
        maxContractsPerCycle: Int = 6,
        now: Instant = Instant.now()
    ): Int {
        if (maxStrikesEachSide <= 0 || maxContractsPerCycle <= 0) return 0
        val core = db.coreDao()
        val market = db.marketDao()
        val todayIst = LocalDate.now(istZone)
        val activeSignals = core.getOptionSignalsJoinedForPreCache(limit = 60).filter { sig ->
            sig.isDuplicate == 0 &&
                sig.parsingStatus !in setOf("waiting_setup", "teaser_linked") &&
                sig.strikePrice != null && sig.strikePrice > 0.0 &&
                !sig.optionType.isNullOrBlank() &&
                DefaultRulesEngine.normalizeSlCategory(sig.category, sig.symbol, sig.optionType) in
                setOf("OPTIONS", "STOCK_OPTIONS", "MCX") &&
                SignalLifecyclePolicy.isEligibleForAutoMonitoring(
                    signalStart = TimeUtils.notificationInstant(sig.notificationTime, sig.receivedAt),
                    now = now,
                    category = sig.category,
                    symbol = sig.symbol,
                    optionType = sig.optionType
                )
        }
        if (activeSignals.isEmpty()) return 0

        var totalFetched = 0
        var contractsFetched = 0
        val seenContracts = mutableSetOf<String>()

        for (sig in activeSignals) {
            if (contractsFetched >= maxContractsPerCycle) break
            val sigDate = TimeUtils.notificationInstant(sig.notificationTime, sig.receivedAt)
                .atOffset(istZone).toLocalDate()
            val expDate = effectiveLockedExpiry(sig) ?: continue
            if (expDate.isBefore(todayIst)) continue // Pre-expiry only!

            val rawSym = (sig.symbol ?: "").trim().uppercase(Locale.US)
            if (rawSym.isEmpty()) continue
            val underlying = FyersSymbolMapper.normalizeUnderlying(rawSym)
            val optType = (sig.optionType ?: "CE").trim().uppercase(Locale.US)
            val anchorStrike = sig.strikePrice ?: continue
            val expIso = OptionsContractHelper.formatIsoDate(expDate) ?: continue

            val (exchList, instTypes) = segmentAndTypesFor(sig.category.orEmpty(), underlying, true)
            val allExch = (exchList + listOf("FYERS_NSE", "FYERS_BSE", "FYERS_MCX")).distinct()
            val masterRows = market.findInstrumentsForUnderlying(allExch, instTypes, "$underlying%")
                .filter { r ->
                    FyersSymbolMapper.rowMatchesExactRootAndExchange(r, underlying, allExch.toSet()) &&
                        OptionsContractHelper.parseExpiryLocalDate(r.expiry, sigDate) == expDate
                }
            val availableStrikes = masterRows.mapNotNull { r ->
                val rawS = r.strike ?: 0.0
                if (rawS <= 0.0) null else if (rawS >= 10000.0 && anchorStrike < 1000.0) rawS / 100.0 else if (rawS > anchorStrike * 50.0) rawS / 100.0 else rawS
            }.distinct().sorted()
            val step = OptionsContractHelper.inferStrikeStep(underlying, availableStrikes, anchorStrike)

            // Order strikes closest to anchor first within [-maxStrikesEachSide .. +maxStrikesEachSide]
            val targetStrikes = (-maxStrikesEachSide..maxStrikesEachSide)
                .map { k -> anchorStrike + k * step }
                .filter { it > 0.0 }
                .map { t ->
                    if (availableStrikes.isNotEmpty()) availableStrikes.minBy { abs(it - t) } else t
                }
                .distinct()
                .sortedBy { abs(it - anchorStrike) }

            val expClose = OptionsContractHelper.expiryCloseInstant(expDate)
            val windowEnd = minOf(now, expClose)
            val isMcx = DefaultRulesEngine.normalizeSlCategory(sig.category, sig.symbol, sig.optionType) == "MCX" ||
                FyersSymbolMapper.normalizeUnderlying(underlying) in MCX_SYMBOLS
            val sessionOpen = todayIst.atTime(if (isMcx) 9 else 9, if (isMcx) 0 else 15)
                .atZone(istZone).toInstant()

            for (strike in targetStrikes) {
                if (contractsFetched >= maxContractsPerCycle) break
                val isAnchorStrike = abs(strike - anchorStrike) < 1e-6
                val syntheticRow = sig.copy(
                    strikePrice = strike,
                    optionType = optType,
                    resolvedUnderlying = underlying,
                    resolvedExpiryDate = expIso,
                    resolvedContractSymbol = if (isAnchorStrike) sig.resolvedContractSymbol else null,
                    resolvedProvider = if (isAnchorStrike) sig.resolvedProvider else null
                )
                val (provider, resolvedSym) = resolveSignalProvider(syntheticRow, allowNetworkResolution = false)
                if (provider !in setOf("angel_one", "fyers")) continue
                if (resolvedSym.startsWith(FYERS_UNRESOLVED_PREFIX) || ":" !in resolvedSym) continue
                if (activeProviderCooldown(provider).first != null) continue

                val cacheSym = normalizeCacheSymbol(provider, resolvedSym.substringAfter(":"))
                val dedupKey = "$provider|$cacheSym"
                if (!seenContracts.add(dedupKey)) continue

                val bounds = market.getCandleBounds(provider, cacheSym, MarketDao.ONE_MINUTE_INTERVALS)
                val lastCachedDt = TimeUtils.parseUtcInstant(bounds?.maxTs)
                val incrementalStart = if (lastCachedDt != null) {
                    lastCachedDt.minusSeconds(60)
                } else {
                    val sigStart = TimeUtils.truncateToMinute(TimeUtils.notificationInstant(sig.notificationTime, sig.receivedAt))
                    if (sigStart.isBefore(sessionOpen)) sigStart else sessionOpen
                }
                if (!windowEnd.isAfter(incrementalStart.plusSeconds(90))) continue
                val exchHint = resolvedSym.substringBefore(":")
                if (lastCachedDt != null && isClosedMarketAlreadyCovered(provider, exchHint, lastCachedDt, windowEnd)) continue

                try {
                    totalFetched += fetchProviderRange(provider, resolvedSym, cacheSym, incrementalStart, windowEnd, null)
                    contractsFetched++
                } catch (e: ProviderError) {
                    if (e.category in setOf("rate_limited", "quota_exhausted", "auth_error")) {
                        return totalFetched
                    }
                }
            }
        }
        return totalFetched
    }

    /**
     * Recalculates stored money P&L and position sizing labels for all already-verified
     * trade_results rows using updated Default SL / Lot / USD sizing rules. Local DB only
     * (zero external API calls).
     */
    suspend fun recalculateAllTradeResultsPnl(rules: Map<String, DefaultSlCategoryRule>): Int {
        val core = db.coreDao()
        val market = db.marketDao()
        val verDao = db.verificationDao()
        val existingResults = verDao.getAllTradeResults()
        val persistedLotRows = core.getSignalsWithResolvedLotSize()
        if (existingResults.isEmpty() && persistedLotRows.isEmpty()) return 0

        val now = TimeUtils.utcNowIso()
        var updated = 0
        val discoveredBrokerLots = linkedMapOf<Pair<String, String>, Pair<Double, String>>()
        val updatedSignalIds = hashSetOf<Long>()

        db.withTransaction {
            for (tr in existingResults) {
                val record = core.getSignalJoinedById(tr.signalId) ?: continue
                val catKey = DefaultRulesEngine.normalizeSlCategory(record.category, record.symbol, record.optionType)
                val prof = DefaultRulesEngine.resolveInstrumentProfile(rules, record.category, record.symbol, record.optionType)
                val (provider, resolvedSym) = resolveSignalProvider(record, allowNetworkResolution = false)
                val (effectiveLotSize, lotSource) = resolveDynamicLotSize(
                    record = record,
                    provider = provider,
                    resolvedSym = resolvedSym,
                    rules = rules,
                    allowAutoSave = false,
                    discoveredBrokerLots = discoveredBrokerLots
                )
                if (catKey in setOf("OPTIONS", "STOCK_OPTIONS", "MCX")) {
                    persistResolvedSignalContract(record, provider, resolvedSym, effectiveLotSize, lotSource)
                    updatedSignalIds += record.id
                }
                val pnlCurrency = if (catKey == "FOREX" || catKey == "CRYPTO") "USD" else "INR"
                val dirUpper = (record.direction ?: "").trim().uppercase(Locale.US)
                val entryPrice = record.entryPrice
                val stopLoss = record.stopLoss
                val targets = JsonUtils.jsonToDoubleList(record.targets)

                fun calcPoints(entryVal: Double, exitVal: Double): Double =
                    if (dirUpper == "SELL") DefaultRulesEngine.roundValue(entryVal - exitVal, 6)
                    else DefaultRulesEngine.roundValue(exitVal - entryVal, 6)

                fun calcMoney(entryVal: Double, exitVal: Double): Double {
                    val pts = calcPoints(entryVal, exitVal)
                    return if (catKey == "CRYPTO" && entryVal > 0.0) {
                        DefaultRulesEngine.roundValue(pts * (prof.usdAmount / entryVal), 2)
                    } else {
                        DefaultRulesEngine.roundValue(pts * (prof.lots * effectiveLotSize), 2)
                    }
                }

                fun positionLabelFor(entryVal: Double): String = if (catKey == "CRYPTO" && entryVal > 0.0) {
                    val qty = prof.usdAmount / entryVal
                    "$${DefaultRulesEngine.formatG(prof.usdAmount)} (${String.format(Locale.US, "%.4g", qty)} qty)"
                } else {
                    "${DefaultRulesEngine.formatG(prof.lots)} lot × ${DefaultRulesEngine.formatG(effectiveLotSize)}"
                }

                val storedLegs = JsonUtils.jsonToLegs(tr.legsJson)
                val storedAvgLeg = JsonUtils.jsonToAverageLeg(tr.legsJson)
                val recalculatedLegs = storedLegs.map { lg ->
                    enrichLegSizing(
                        lg = lg,
                        fallbackEntryPrice = entryPrice ?: 0.0,
                        stopLoss = stopLoss,
                        targets = targets,
                        pnlCurrency = pnlCurrency,
                        catKey = catKey,
                        prof = prof,
                        effectiveLotSize = effectiveLotSize,
                        calcMoney = ::calcMoney,
                        positionLabelFor = ::positionLabelFor
                    )
                }

                val extras = JsonUtils.jsonToDoubleList(record.additionalEntries)
                val allEntriesList = buildList {
                    entryPrice?.let { add(it) }
                    for (ex in extras) if (ex !in this) add(ex)
                }
                val avgFallback = allEntriesList.takeIf { it.isNotEmpty() }
                    ?.let { DefaultRulesEngine.roundValue(it.average(), 6) }
                    ?: (entryPrice ?: 0.0)
                val effectiveAvgSource = storedAvgLeg
                    ?: (if (recalculatedLegs.size == 1) recalculatedLegs.first().copy(leg = 0, legType = "avg") else null)
                val recalculatedAvgLeg = effectiveAvgSource?.let { avgLg ->
                    enrichLegSizing(
                        lg = avgLg,
                        fallbackEntryPrice = avgFallback,
                        stopLoss = stopLoss,
                        targets = targets,
                        pnlCurrency = pnlCurrency,
                        catKey = catKey,
                        prof = prof,
                        effectiveLotSize = effectiveLotSize,
                        calcMoney = ::calcMoney,
                        positionLabelFor = ::positionLabelFor
                    )
                }

                val activeLegsForMatrix = recalculatedLegs.filter { it.entered && !it.analysisOnly }.ifEmpty { recalculatedLegs }
                val oldTpLevelsByIndex = JsonUtils.jsonToTpLevels(tr.tpLevelsJson).associateBy { it.index }
                val newTpLevels = targets.mapIndexed { idx, tPrice ->
                    val tpNum = idx + 1
                    val prev = oldTpLevelsByIndex[tpNum]
                    val hit = prev?.hit ?: (tr.maxTpHit >= tpNum)
                    val avgPts = if (activeLegsForMatrix.isNotEmpty()) {
                        DefaultRulesEngine.roundValue(activeLegsForMatrix.map { calcPoints(it.entryPrice, tPrice) }.average(), 4)
                    } else 0.0
                    val sumMoney = DefaultRulesEngine.roundValue(
                        activeLegsForMatrix.sumOf { if (it.entryPrice > 0.0) calcMoney(it.entryPrice, tPrice) else 0.0 },
                        2
                    )
                    TargetLevelPnl(
                        index = tpNum,
                        targetPrice = tPrice,
                        pointsPnl = avgPts,
                        moneyPnl = sumMoney,
                        hit = hit,
                        hitAt = prev?.hitAt
                    )
                }
                val tp1PnlAmount = newTpLevels.getOrNull(0)?.moneyPnl ?: 0.0
                val tp2PnlAmount = newTpLevels.getOrNull(1)?.moneyPnl ?: 0.0
                val tp3PnlAmount = newTpLevels.getOrNull(2)?.moneyPnl ?: 0.0
                val slPnlAmount = if (stopLoss != null && activeLegsForMatrix.isNotEmpty()) {
                    DefaultRulesEngine.roundValue(
                        activeLegsForMatrix.sumOf { if (it.entryPrice > 0.0) calcMoney(it.entryPrice, stopLoss) else 0.0 },
                        2
                    )
                } else 0.0

                val isHoldReview = record.verificationStatus == "manual_review"
                val finalLegsForSave = if (isHoldReview) {
                    recalculatedLegs.map { lg ->
                        if (lg.entered) lg.copy(outcome = "manual_review", moneyPnl = 0.0, highestTpPnl = 0.0, targetsHit = emptyList()) else lg
                    }
                } else recalculatedLegs
                val finalAvgForSave = if (isHoldReview && recalculatedAvgLeg != null && recalculatedAvgLeg.entered) {
                    recalculatedAvgLeg.copy(outcome = "manual_review", moneyPnl = 0.0, highestTpPnl = 0.0, targetsHit = emptyList())
                } else recalculatedAvgLeg

                val enteredRecalcLegs = finalLegsForSave.filter { it.entered && !it.analysisOnly }
                val finalHeadlinePnl = when {
                    isHoldReview -> 0.0
                    finalLegsForSave.isNotEmpty() -> DefaultRulesEngine.roundValue(enteredRecalcLegs.sumOf { it.moneyPnl }, 2)
                    else -> tr.pnlAmount
                }
                val finalHighestTpPnl = when {
                    isHoldReview -> 0.0
                    finalLegsForSave.isNotEmpty() -> DefaultRulesEngine.roundValue(enteredRecalcLegs.sumOf { it.highestTpPnl }, 2)
                    else -> tr.highestTpPnlAmount
                }

                verDao.updateTradeResultSizingPnl(
                    signalId = tr.signalId,
                    pnlAmount = finalHeadlinePnl,
                    pnlCurrency = pnlCurrency,
                    legsJson = JsonUtils.legsToJson(finalLegsForSave, finalAvgForSave),
                    tp1PnlAmount = tp1PnlAmount,
                    tp2PnlAmount = tp2PnlAmount,
                    tp3PnlAmount = tp3PnlAmount,
                    highestTpPnlAmount = finalHighestTpPnl,
                    slPnlAmount = slPnlAmount,
                    tpLevelsJson = JsonUtils.tpLevelsToJson(newTpLevels),
                    updatedAt = now
                )
                updated++
            }

            // Also refresh signals.resolved_lot_size on non-trade-result signals (e.g. pending/entry_hit)
            for (row in persistedLotRows) {
                if (row.id in updatedSignalIds) continue
                val catKey = DefaultRulesEngine.normalizeSlCategory(row.category, row.symbol, row.optionType)
                if (catKey !in setOf("OPTIONS", "STOCK_OPTIONS", "MCX")) continue
                val (provider, resolvedSym) = resolveSignalProvider(row, allowNetworkResolution = false)
                val (effectiveLotSize, lotSource) = resolveDynamicLotSize(
                    record = row,
                    provider = provider,
                    resolvedSym = resolvedSym,
                    rules = rules,
                    allowAutoSave = false,
                    discoveredBrokerLots = discoveredBrokerLots
                )
                if (row.resolvedLotSize != effectiveLotSize || row.resolvedLotSource != lotSource) {
                    persistResolvedSignalContract(row, provider, resolvedSym, effectiveLotSize, lotSource)
                }
            }

            // Persist any newly discovered broker lots (from empty boxes) into default_sl_rules
            if (discoveredBrokerLots.isNotEmpty()) {
                val latestRules = DefaultRulesEngine.rulesFromJson(core.getSetting("default_sl_rules"))
                var changedRules = false
                for ((keyPair, lotPair) in discoveredBrokerLots) {
                    val (catKey, symKey) = keyPair
                    val (brokerLot, brokerSource) = lotPair
                    val block = latestRules.getOrPut(catKey) { DefaultSlCategoryRule() }
                    val existingRule = block.symbols[symKey]
                    if (existingRule?.lotSize == null || existingRule.lotSize <= 0.0) {
                        block.symbols[symKey] = (existingRule ?: com.example.domain.model.DefaultSlSymbolRule()).copy(
                            lotSize = brokerLot,
                            lotSizeSource = brokerSource
                        )
                        changedRules = true
                    }
                }
                if (changedRules) {
                    core.upsertSetting(
                        ApplicationSettingEntity("default_sl_rules", DefaultRulesEngine.rulesToJson(latestRules), now)
                    )
                }
            }
        }
        return updated
    }

    private fun enrichLegSizing(
        lg: LegResult,
        fallbackEntryPrice: Double,
        stopLoss: Double?,
        targets: List<Double>,
        pnlCurrency: String,
        catKey: String,
        prof: InstrumentProfile,
        effectiveLotSize: Double,
        calcMoney: (Double, Double) -> Double,
        positionLabelFor: (Double) -> String
    ): LegResult {
        val ep = if (lg.entryPrice > 0.0) lg.entryPrice else fallbackEntryPrice
        val legTp1 = targets.getOrNull(0)?.let { if (ep > 0.0) calcMoney(ep, it) else null }
        val legTp2 = targets.getOrNull(1)?.let { if (ep > 0.0) calcMoney(ep, it) else null }
        val legTp3 = targets.getOrNull(2)?.let { if (ep > 0.0) calcMoney(ep, it) else null }
        val legSl = stopLoss?.let { if (ep > 0.0) calcMoney(ep, it) else 0.0 } ?: 0.0

        if (!lg.entered) {
            return lg.copy(
                currency = pnlCurrency,
                positionLabel = if (ep > 0.0) positionLabelFor(ep) else lg.positionLabel,
                tp1Pnl = legTp1,
                tp2Pnl = legTp2,
                tp3Pnl = legTp3,
                highestTpPnl = 0.0,
                slPnl = legSl
            )
        }
        val pts = lg.pointsPnl
        val legHighestPnl = if (catKey == "CRYPTO" && ep > 0.0) {
            DefaultRulesEngine.roundValue(pts * (prof.usdAmount / ep), 2)
        } else {
            DefaultRulesEngine.roundValue(pts * (prof.lots * effectiveLotSize), 2)
        }
        val legHeadlinePnl = when {
            lg.outcome == "target_hit" && 1 in lg.targetsHit && legTp1 != null -> legTp1
            lg.outcome == "target_hit" -> legHighestPnl
            lg.outcome == "stop_loss_hit" -> legHighestPnl
            else -> 0.0
        }
        return lg.copy(
            moneyPnl = legHeadlinePnl,
            currency = pnlCurrency,
            positionLabel = if (ep > 0.0) positionLabelFor(ep) else lg.positionLabel,
            tp1Pnl = legTp1,
            tp2Pnl = legTp2,
            tp3Pnl = legTp3,
            highestTpPnl = legHighestPnl,
            slPnl = legSl,
            beSim = lg.beSim?.let { sim -> resizeProjection(sim, ep, stopLoss, targets, catKey, prof, effectiveLotSize, calcMoney) },
            beStrictSim = lg.beStrictSim?.let { sim -> resizeProjection(sim, ep, stopLoss, targets, catKey, prof, effectiveLotSize, calcMoney) }
        )
    }

    private fun resizeProjection(
        sim: BreakevenModeProjection,
        ep: Double,
        stopLoss: Double?,
        targets: List<Double>,
        catKey: String,
        prof: InstrumentProfile,
        effectiveLotSize: Double,
        calcMoney: (Double, Double) -> Double
    ): BreakevenModeProjection {
        val tp1 = targets.getOrNull(0)?.let { if (ep > 0.0) calcMoney(ep, it) else null }
        val tp2 = targets.getOrNull(1)?.let { if (ep > 0.0) calcMoney(ep, it) else null }
        val tp3 = targets.getOrNull(2)?.let { if (ep > 0.0) calcMoney(ep, it) else null }
        val sl = stopLoss?.let { if (ep > 0.0) calcMoney(ep, it) else 0.0 } ?: 0.0
        if (!sim.entered) return sim.copy(tp1Pnl = tp1, tp2Pnl = tp2, tp3Pnl = tp3, highestTpPnl = 0.0, slPnl = sl, moneyPnl = 0.0)
        val highPnl = if (catKey == "CRYPTO" && ep > 0.0) {
            DefaultRulesEngine.roundValue(sim.pointsPnl * (prof.usdAmount / ep), 2)
        } else {
            DefaultRulesEngine.roundValue(sim.pointsPnl * (prof.lots * effectiveLotSize), 2)
        }
        val headline = when {
            sim.outcome == "target_hit" && 1 in sim.targetsHit && tp1 != null -> tp1
            sim.outcome == "target_hit" -> highPnl
            sim.outcome == "stop_loss_hit" -> highPnl
            else -> 0.0
        }
        return sim.copy(moneyPnl = headline, tp1Pnl = tp1, tp2Pnl = tp2, tp3Pnl = tp3, highestTpPnl = highPnl, slPnl = sl)
    }

    private fun jsonObjectToMap(raw: String): Map<String, Any?> {
        return try {
            val obj = JSONObject(raw)
            val out = linkedMapOf<String, Any?>()
            val k = obj.keys()
            while (k.hasNext()) {
                val key = k.next()
                out[key] = obj.opt(key)
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }

    companion object {
        const val VERIFICATION_CANDLE_LIMIT = 10500
        const val CHART_CANDLE_LIMIT = 3000
        const val FORMING_BAR_WINDOW_MINUTES = 3L
        const val ANGEL_ONE_1M_CHUNK_DAYS = 25L
        const val FYERS_1M_CHUNK_DAYS = 100L
        const val TWELVE_DATA_CHUNK_MINUTES = 4500L
        const val EMPTY_RANGE_HIST_TTL_MINS = 60L
        const val EMPTY_RANGE_RECENT_TTL_MINS = 3L
        const val EMPTY_RANGE_CACHE_MAX = 600
        const val FYERS_UNRESOLVED_PREFIX = "UNRESOLVED|"
        const val OIL_FEED_PREFIX = "OIL_"

        data class OilFeedOption(
            val id: String,
            val label: String,
            val providerLabel: String,
            val ticker: String,
            val source: String
        )

        val OIL_FEED_OPTIONS: List<OilFeedOption> = listOf(
            OilFeedOption("", "Default (Auto USOIL)", "Auto", "USOIL", "auto"),
            OilFeedOption("OIL_CL=F", "WTI Crude Futures (CL=F)", "NYMEX • Yahoo", "CL=F", "yahoo_finance"),
            OilFeedOption("OIL_BZ=F", "Brent Crude Futures (BZ=F)", "ICE • Yahoo", "BZ=F", "yahoo_finance"),
            OilFeedOption("OIL_WTI_USD", "WTI Spot (WTI/USD)", "Twelve Data", "WTI/USD", "twelve_data"),
            OilFeedOption("OIL_XBR_USD", "Brent Spot (XBR/USD)", "Twelve Data", "XBR/USD", "twelve_data"),
            OilFeedOption("OIL_USO", "US Oil ETF (USO)", "Twelve Data", "USO", "twelve_data"),
            OilFeedOption("OIL_CL", "Twelve Data CL", "Twelve Data", "CL", "twelve_data")
        )

        private val OIL_FEED_SYMBOLS = setOf(
            "USOIL", "UKOIL", "WTI", "WTIUSD", "XTIUSD", "BRENT", "BRENTUSD", "XBRUSD", "USO", "CL"
        )

        fun isOilFeedEligible(symbol: String?, category: String?): Boolean {
            val raw = (symbol ?: "").trim().uppercase(Locale.US)
            if (raw.isEmpty()) return false
            val compact = raw.replace(Regex("[\\s/_\\-]+"), "")
            if (compact in OIL_FEED_SYMBOLS) return true
            val cat = (category ?: "").trim().lowercase(Locale.US)
            return (cat == "forex" || cat == "fx") &&
                (compact.contains("OIL") || compact.contains("WTI") || compact.contains("BRENT"))
        }

        fun normalizeOilFeedId(raw: String?): String {
            val trimmed = (raw ?: "").trim()
            if (trimmed.isEmpty()) return ""
            return OIL_FEED_OPTIONS.firstOrNull { it.id.equals(trimmed, ignoreCase = true) }?.id ?: ""
        }

        fun oilFeedDisplayLabel(feedId: String?): String? {
            val norm = normalizeOilFeedId(feedId)
            if (norm.isBlank()) return null
            return OIL_FEED_OPTIONS.firstOrNull { it.id == norm }?.label
        }

        fun canonicalMarketSymbol(symbol: String): String {
            val trimmed = symbol.trim().uppercase(Locale.US)
            if (trimmed.startsWith(OIL_FEED_PREFIX)) {
                return trimmed
            }
            val compact = trimmed.replace(Regex("[\\s/_\\-]+"), "")
            return when (compact) {
                "USOIL", "WTI", "WTIUSD", "XTIUSD", "CL" -> "USOIL"
                "UKOIL", "BRENT", "BRENTUSD", "XBRUSD" -> "UKOIL"
                "NAS100", "US100", "USTEC", "NASDAQ100", "NASDAQ", "NDX" -> "NAS100"
                "US30", "DJ30", "DOW30", "DOWJONES", "DJI" -> "US30"
                else -> compact
            }
        }

        fun normalizeCacheSymbol(provider: String, symbol: String): String {
            val trimmed = symbol.trim()
            if (trimmed.isEmpty()) return ""
            if (provider.equals("twelve_data", ignoreCase = true)) {
                if (trimmed.startsWith(OIL_FEED_PREFIX, ignoreCase = true)) {
                    return trimmed.uppercase(Locale.US)
                }
                return canonicalMarketSymbol(trimmed)
            }
            if (provider.equals("binance", ignoreCase = true)) {
                return OkHttpMarketDataProviders.normalizeBinanceSymbol(trimmed)
            }
            if (provider.equals("fyers", ignoreCase = true)) {
                return trimmed.substringAfter(":").uppercase(Locale.US)
            }
            return trimmed
        }

        fun sliceTimeWindow(start: Instant, end: Instant, maxChunk: Duration): List<Pair<Instant, Instant>> {
            if (!end.isAfter(start)) return emptyList()
            val out = mutableListOf<Pair<Instant, Instant>>()
            var cursor = start
            while (cursor.isBefore(end)) {
                val next = cursor.plus(maxChunk)
                val sliceEnd = if (next.isBefore(end)) next else end
                out += cursor to sliceEnd
                if (!sliceEnd.isBefore(end)) break
                cursor = sliceEnd
            }
            return out
        }

        const val LOG_PRUNE_INTERVAL_MS = 6L * 60L * 60L * 1000L // 6 hours
        const val MAX_SCHEDULER_SLEEP_MS = 5L * 60L * 1000L      // 5 minutes
        const val STALE_RECONCILE_INTERVAL_MS = 5L * 60L * 1000L // 5 minutes

        val TERMINAL_STATUSES = setOf("stop_loss_hit", "ambiguous", "entry_not_hit", "missed_entry_tp", "missed_entry_sl", "manual_review", "breakeven_closed", "missed_reentry")
        val INDEX_BFO = setOf("SENSEX", "BANKEX")
        val INDEX_NFO = setOf("NIFTY", "BANKNIFTY", "FINNIFTY", "MIDCPNIFTY", "NIFTYNXT50", "NIFTYIT")
        val MCX_SYMBOLS = FyersSymbolMapper.MCX_SYMBOLS
        val FOREX_ROUTED_SYMBOLS = setOf(
            "XAUUSD", "XAGUSD", "XCUUSD", "XNGUSD", "EURUSD", "GBPUSD", "USDJPY",
            "AUDUSD", "USDCAD", "USDCHF", "NZDUSD",
            "USOIL", "WTI", "WTIUSD", "XTIUSD", "UKOIL", "BRENT", "XBRUSD",
            "NAS100", "US100", "USTEC", "NASDAQ100", "NDX",
            "US30", "DJ30", "DOW30", "DJI",
            "SPX500", "US500", "GER40", "UK100"
        )
        val SYMBOL_ALIASES = mapOf(
            "CRUDE" to "CRUDEOIL",
            "CRUDE OIL" to "CRUDEOIL",
            "CRUDE-OIL" to "CRUDEOIL",
            "CRUDEOILMINI" to "CRUDEOILM",
            "CRUDE OIL MINI" to "CRUDEOILM",
            "NATGAS" to "NATURALGAS",
            "NATURAL GAS" to "NATURALGAS",
            "NATURAL-GAS" to "NATURALGAS",
            "NATGAS MINI" to "NATGASMINI",
            "NATURAL GAS MINI" to "NATGASMINI",
            "ALUMINUM" to "ALUMINIUM",
            "NIFTY50" to "NIFTY",
            "NIFTY 50" to "NIFTY",
            "NIFTYBANK" to "BANKNIFTY",
            "NIFTY BANK" to "BANKNIFTY",
            "NAVINFLOUR" to "NAVINFLUOR",
            "BAJAJFIN" to "BAJAJFINSV",
            "TATAMOTOR" to "TATAMOTORS",
            "HINDUNILV" to "HINDUNILVR",
            "HUL" to "HINDUNILVR",
            "INDUSIND" to "INDUSINDBK",
            "MM" to "M&M",
            "M_M" to "M&M",
            "RIL" to "RELIANCE",
            "AIRTEL" to "BHARTIARTL",
            "SUN" to "SUNPHARMA",
            "ADANI" to "ADANIENT",
            "L&T" to "LT"
        )
    }
}
