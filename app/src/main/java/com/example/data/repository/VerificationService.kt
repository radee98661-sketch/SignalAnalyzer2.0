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
import com.example.data.provider.ProviderError
import com.example.data.provider.ProviderErrorClassifier
import com.example.domain.model.AppEvent
import com.example.domain.model.Candle
import com.example.domain.model.DefaultSlCategoryRule
import com.example.domain.model.LegResult
import com.example.domain.model.NearEntryInfo
import com.example.domain.model.ParsedSignal
import com.example.domain.model.TargetLevelPnl
import com.example.domain.model.VerificationTimeline
import com.example.domain.parser.DefaultRulesEngine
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

data class ProcessSignalOutput(
    val signalId: Long,
    val status: String,
    val detail: String,
    val candleTime: String?,
    val pnlAmount: Double = 0.0,
    val pnlCurrency: String = "INR",
    val tradesCount: Int = 0,
    val timeline: VerificationTimeline? = null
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
    private val fyersAuthMutex = Mutex()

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

        val category = (item.category ?: "").trim().lowercase(Locale.US)
        val strike = item.strikePrice
        val optType = (item.optionType ?: "").trim().uppercase(Locale.US)
        val isOption = strike != null && strike > 0.0 && optType in setOf("CE", "PE")
        val targetUnderlying = FyersSymbolMapper.normalizeUnderlying(symbol)
        val prefix = if (targetUnderlying.length >= 5) targetUnderlying.take(5) else targetUnderlying

        val (angelExch, angelTypes) = segmentAndTypesFor(category, targetUnderlying, isOption)
        val fyersExchSeg = when (angelExch.firstOrNull()) {
            "BFO" -> "FYERS_BSE"
            "MCX" -> "FYERS_MCX"
            else -> "FYERS_NSE"
        }
        val allExchanges = (listOf(fyersExchSeg, "FYERS") + angelExch).distinct()
        val allTypes = (angelTypes + listOf("OPTIDX", "OPTSTK", "OPTFUT", "FUTIDX", "FUTSTK", "FUTCOM")).distinct()

        val rawCandidates = if (isOption && strike != null) {
            marketDao.findOptionInstruments(allExchanges, allTypes, strike * 100.0, strike, "%$optType")
        } else {
            marketDao.findFutureInstruments(allExchanges, allTypes, "%$prefix%")
        }
        val filtered = rawCandidates.filter { r ->
            val u = FyersSymbolMapper.normalizeUnderlying(rowUnderlying(r))
            val tsym = Regex("[\\s\\-_]+").replace((r.tradingSymbol.ifBlank { r.symbol ?: "" }).uppercase(Locale.US), "")
            u == targetUnderlying || u.startsWith(prefix) || targetUnderlying in tsym
        }
        return FyersSymbolMapper.resolveFromSignal(item, filtered)
    }

    private fun fyersResultToWireSymbol(res: FyersResolutionResult): String = when (res) {
        is FyersResolutionResult.Resolved -> res.fyersSymbol
        is FyersResolutionResult.Unresolved -> "$FYERS_UNRESOLVED_PREFIX${res.reason}"
    }

    suspend fun resolveSignalProvider(
        item: SignalJoinedRow,
        allowNetworkResolution: Boolean = true
    ): Pair<String, String> {
        val category = (item.category ?: "").trim().lowercase(Locale.US)
        val symbol = (item.symbol ?: "").trim().uppercase(Locale.US)
        if (category == "crypto" || symbol.endsWith("USDT") || symbol.endsWith("USDC") || symbol.endsWith("BUSD")) {
            return "binance" to symbol
        }
        if (category == "forex" || category == "fx" || symbol in FOREX_ROUTED_SYMBOLS) {
            return "twelve_data" to symbol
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

    private fun rowUnderlying(row: InstrumentEntity): String {
        val rawName = try {
            JSONObject(row.rawJson ?: "{}").optString("name", "").trim().uppercase(Locale.US)
        } catch (_: Exception) {
            ""
        }
        if (rawName.isNotEmpty()) return rawName
        val tsym = (row.tradingSymbol.ifBlank { row.symbol ?: "" }).trim().uppercase(Locale.US)
        val m = Regex("^([A-Z&\\-]+?)(?:\\d|$)").find(tsym)
        return m?.groupValues?.get(1) ?: tsym
    }

    private fun parseMasterExpiry(exp: String?): LocalDate? {
        if (exp.isNullOrBlank()) return null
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
        val clean = SYMBOL_ALIASES[symbol] ?: symbol
        val rows = db.marketDao().getInstrumentsBySegmentsAndTypes(
            exchanges.map { it.uppercase(Locale.US) },
            instTypes.map { it.uppercase(Locale.US) }
        )
        val underlyings = rows.map { rowUnderlying(it) }.filter { it.isNotEmpty() }.toSortedSet()
        if (clean in underlyings) return listOf(clean)

        val matches = mutableListOf<String>()
        val prefix = if (clean.length >= 6) clean.take(6) else clean
        for (u in underlyings) {
            if (u.startsWith(prefix) || clean in u || u in clean) matches += u
        }
        // Simple similarity fallback (Levenshtein ratio >= 0.72)
        for (u in underlyings) {
            if (u !in matches && similarityRatio(clean, u) >= 0.72) matches += u
        }
        return matches.ifEmpty { listOf(clean) }
    }

    private fun similarityRatio(a: String, b: String): Double {
        if (a.isEmpty() && b.isEmpty()) return 1.0
        val maxLen = maxOf(a.length, b.length)
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val temp = dp[j]
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + cost)
                prev = temp
            }
        }
        return 1.0 - (dp[b.length].toDouble() / maxLen.toDouble())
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
        val rawList = if (isOption && strike != null) {
            market.findOptionInstruments(exUpper, itUpper, strike * 100.0, strike, "%$optType")
        } else {
            market.findFutureInstruments(exUpper, itUpper, "%${targetSymbol.take(5)}%")
        }
        val prefix = if (targetSymbol.length >= 6) targetSymbol.take(6) else targetSymbol
        return rawList.filter { r ->
            val u = rowUnderlying(r)
            val tsym = Regex("[\\s\\-_]+").replace((r.tradingSymbol.ifBlank { r.symbol ?: "" }).uppercase(Locale.US), "")
            u == targetSymbol || u.startsWith(prefix) || tsym.startsWith(prefix)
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
                                try {
                                    providers.searchAngelScrip(jwt, acc.apiKey, exch, q)
                                } catch (e: ProviderError) {
                                    val msg = e.message.orEmpty()
                                    if ("Invalid Token" in msg || "401" in msg || "AG8001" in msg) {
                                        jwt = authenticateAngelSlot(acc, forceRefresh = true)
                                        rateLimiter.acquire(slotBucket, ProviderRateLimiter.ANGEL_SEARCH_SPACING_MS)
                                        providers.searchAngelScrip(jwt, acc.apiKey, exch, q)
                                    } else {
                                        throw e
                                    }
                                }
                            }.also { found ->
                                recordApiCall("angel_one", "/order/v1/searchScrip", "success", 200, "ok", 0.0, found.size, null, reqTag)
                            }
                        } catch (e: ProviderError) {
                            if (failover.shouldFailover(e.category, e.httpCode)) {
                                recordApiCall("angel_one", "/order/v1/searchScrip", "error", e.httpCode, e.category, 0.0, 0, "[${acc.slot}] ${e.message}", reqTag)
                                throw e
                            } else {
                                recordApiCall("angel_one", "/order/v1/searchScrip", "error", e.httpCode, e.category, 0.0, 0, "[${acc.slot}] ${e.message}", reqTag)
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
        val prefix = if (targetSymbol.length >= 6) targetSymbol.take(6) else targetSymbol

        data class ScoredHit(
            val hintMatch: Boolean,
            val isActive: Boolean,
            val expDate: LocalDate,
            val exch: String,
            val tok: String,
            val rawTsym: String
        )

        val scored = mutableListOf<ScoredHit>()
        for (h in rawHits) {
            val exch = h.optString("exchange", exchanges.first()).trim().uppercase(Locale.US)
            val rawTsym = h.optString("tradingsymbol", "").trim().uppercase(Locale.US)
            val tsym = Regex("[\\s\\-_]+").replace(rawTsym, "")
            val tok = h.optString("symboltoken", "").trim()
            if (tsym.isEmpty() || tok.isEmpty()) continue

            val expToken: String
            if (isOption) {
                val strikeStr = if (strikeNum == strikeNum.toLong().toDouble()) {
                    strikeNum.toLong().toString()
                } else {
                    strikeNum.toString()
                }
                val m = Regex(
                    "^(${Regex.escape(prefix)}[A-Z&]*?)(\\d{1,2}[A-Z]{3}(?:\\d{2}|\\d{4})?)(${Regex.escape(strikeStr)}(?:\\.0+)?)${Regex.escape(optType)}$"
                ).find(tsym) ?: continue
                expToken = m.groupValues[2]
            } else {
                val m = Regex("^(${Regex.escape(prefix)}[A-Z&]*?)(\\d{1,2}[A-Z]{3}(?:\\d{2}|\\d{4})?)FUT$").find(tsym)
                    ?: continue
                expToken = m.groupValues[2]
            }

            val expDate = parseLiveExpiryToken(expToken, refDate)
            val hintMatch = hintExpiry.isNotEmpty() && hintExpiry in expToken
            scored += ScoredHit(hintMatch, !expDate.isBefore(refDate), expDate, exch, tok, rawTsym)
        }
        if (scored.isEmpty()) return null

        val active = scored.filter { it.isActive }
        val pick = if (active.isNotEmpty()) {
            val hinted = active.filter { it.hintMatch }
            (hinted.ifEmpty { active }).minBy { it.expDate }
        } else {
            scored.maxBy { it.expDate }
        }

        val rawJson = JSONObject().apply {
            put("name", targetSymbol)
            put("symbol", pick.rawTsym)
            put("token", pick.tok)
            put("exch_seg", pick.exch)
        }.toString()
        db.marketDao().upsertInstrumentLiveSearch(
            symbol = pick.rawTsym,
            tradingSymbol = pick.rawTsym,
            token = pick.tok,
            exchange = pick.exch,
            instType = instTypes.first(),
            expiry = pick.expDate.format(expiryFmtUpper).uppercase(Locale.US),
            strike = if (isOption) strikeNum * 100.0 else 0.0,
            lotSize = 0.0,
            tickSize = 0.0,
            rawJson = rawJson,
            updatedAt = TimeUtils.utcNowIso()
        )
        return "${pick.exch}:${pick.tok}"
    }

    private suspend fun describeMissingContract(item: SignalJoinedRow, category: String, symbol: String): String {
        val strike = item.strikePrice
        val optType = (item.optionType ?: "").trim().uppercase(Locale.US)
        val isOption = strike != null && strike > 0.0 && optType in setOf("CE", "PE")

        val (exchanges, instTypes) = segmentAndTypesFor(category, symbol, isOption)
        val target = extractSymbolCandidates(symbol, exchanges, instTypes).first()
        val prefix = if (target.length >= 5) target.take(5) else target
        val rowsAll = db.marketDao().findFutureInstruments(exchanges, instTypes, "%$prefix%").filter { r ->
            rowUnderlying(r) == target || r.tradingSymbol.uppercase(Locale.US).startsWith(prefix)
        }
        if (rowsAll.isEmpty()) {
            val crossHits = db.marketDao().findCrossSegmentInstruments("%$prefix%")
                .map { "${it.exchangeSegment}:${it.tradingSymbol}" }
            val notes = mutableListOf<String>()
            if (crossHits.isNotEmpty()) notes += "Other segments have: ${crossHits.joinToString(", ")}"
            else notes += "No '$prefix*' contracts exist in Angel One's master (likely not in F&O)"
            if (lastSearchScripSample.isNotEmpty()) notes += "searchScrip returned: ${lastSearchScripSample.joinToString(", ")}"
            if (lastMasterError != null) notes += "Master refresh error: $lastMasterError"
            val sDisp = strike?.let { DefaultRulesEngine.formatG(it) } ?: ""
            return "Contract '$target $sDisp $optType' unavailable in ${exchanges.first()} (${instTypes.first()}). ${notes.joinToString("; ")}."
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
        return "No matching $target contract found in Angel One ${exchanges.first()}."
    }

    private fun segmentAndTypesFor(category: String, symbol: String, isOption: Boolean): Pair<List<String>, List<String>> = when {
        symbol in INDEX_BFO -> listOf("BFO") to listOf(if (isOption) "OPTIDX" else "FUTIDX")
        category == "mcx" || symbol in MCX_SYMBOLS -> listOf("MCX") to listOf(if (isOption) "OPTFUT" else "FUTCOM")
        symbol in INDEX_NFO -> listOf("NFO") to listOf(if (isOption) "OPTIDX" else "FUTIDX")
        else -> listOf("NFO") to listOf(if (isOption) "OPTSTK" else "FUTSTK")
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

        var targetSymbols = extractSymbolCandidates(symbol, exchanges, instTypes)
        var candidates = emptyList<InstrumentEntity>()
        for (ts in targetSymbols) {
            candidates = queryAngelCandidates(ts, exchanges, instTypes, isOption, strike, optType)
            if (candidates.isNotEmpty()) break
        }

        if (candidates.isEmpty() && allowNetworkResolution) {
            try {
                val live = liveSearchAngelContract(item, exchanges, instTypes, targetSymbols.first(), isOption, strike, optType, refDate)
                if (live != null) return live
            } catch (_: Exception) {
            }
        }

        if (candidates.isEmpty() && allowNetworkResolution && maybeRefreshAngelMaster()) {
            targetSymbols = extractSymbolCandidates(symbol, exchanges, instTypes)
            for (ts in targetSymbols) {
                candidates = queryAngelCandidates(ts, exchanges, instTypes, isOption, strike, optType)
                if (candidates.isNotEmpty()) break
            }
        }

        if (candidates.isEmpty()) return null

        val hintExpiry = Regex("[^A-Z0-9]").replace((item.expiryDate ?: "").uppercase(Locale.US), "")
        data class ScoredRow(val hintMatch: Boolean, val isActive: Boolean, val expDate: LocalDate, val row: InstrumentEntity)

        val scored = candidates.mapNotNull { r ->
            val expStr = (r.expiry ?: "").trim().uppercase(Locale.US)
            val expDate = parseMasterExpiry(expStr) ?: return@mapNotNull null
            ScoredRow(hintExpiry.isNotEmpty() && hintExpiry in expStr, !expDate.isBefore(refDate), expDate, r)
        }
        if (scored.isEmpty()) {
            val pick = candidates.first()
            return "${pick.exchangeSegment}:${pick.instrumentToken}"
        }
        val active = scored.filter { it.isActive }
        val best = if (active.isNotEmpty()) {
            val hinted = active.filter { it.hintMatch }
            (hinted.ifEmpty { active }).minBy { it.expDate }.row
        } else {
            scored.maxBy { it.expDate }.row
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
                    try {
                        providers.fetchAngelCandles(jwt, acc.apiKey, exchange, token, interval, fromStr, toStr)
                    } catch (e: ProviderError) {
                        val msg = e.message.orEmpty()
                        if ("Invalid Token" in msg || "401" in msg || "AG8001" in msg) {
                            jwt = authenticateAngelSlot(acc, forceRefresh = true)
                            rateLimiter.acquire(slotBucket, ProviderRateLimiter.ANGEL_HISTORICAL_SPACING_MS)
                            providers.fetchAngelCandles(jwt, acc.apiKey, exchange, token, interval, fromStr, toStr)
                        } else {
                            throw e
                        }
                    }
                }
                failover.recordSlotSuccess("angel_one", acc.slot)
                recordApiCall("angel_one", "/historical/getCandleData", "success", 200, "ok", 0.0, fetched.size, null, reqTag)
                return fetched to acc.slot
            } catch (e: ProviderError) {
                recordApiCall("angel_one", "/historical/getCandleData", "error", e.httpCode, e.category, 0.0, 0, "[${acc.slot}] ${e.message}", reqTag)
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
                    val tdSym = if (Regex("^[A-Z]{6}$").matches(cacheSym)) {
                        "${cacheSym.substring(0, 3)}/${cacheSym.substring(3)}"
                    } else cacheSym
                    val windows = sliceTimeWindow(fetchStart, fetchEnd, Duration.ofMinutes(TWELVE_DATA_CHUNK_MINUTES))
                    val collected = mutableListOf<Candle>()
                    for ((idx, w) in windows.withIndex()) {
                        val (fetched, _, _) = fetchTwelveDataWithFailover(tdSym, "1min", w.first, w.second, configMap)
                        collected += fetched.map { it.copy(symbol = cacheSym) }
                        if (idx + 1 < windows.size) delay(120)
                    }
                    collected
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
            storeCandles(candles)
            candles.size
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
                dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY
            }
            else -> true
        }
    }

    private fun isSameSessionInteriorGap(provider: String, start: Instant, end: Instant, exchange: String = ""): Boolean {
        val gapMins = Duration.between(start, end).toMinutes()
        // Ignore overnight/holiday/weekend spans (> 4 hours) for session-based exchanges
        if (gapMins <= 2 || gapMins > 240) return false
        return when (provider) {
            "angel_one", "fyers" -> {
                val sIst = start.atZone(istZone)
                val eIst = end.atZone(istZone)
                sIst.toLocalDate() == eIst.toLocalDate() &&
                    isWithinTradingSession(provider, start, exchange) &&
                    isWithinTradingSession(provider, end, exchange)
            }
            "twelve_data" -> {
                val sUtc = start.atZone(ZoneOffset.UTC)
                val eUtc = end.atZone(ZoneOffset.UTC)
                sUtc.toLocalDate() == eUtc.toLocalDate() &&
                    isWithinTradingSession(provider, start, exchange) &&
                    isWithinTradingSession(provider, end, exchange)
            }
            else -> true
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
                if (dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY) return false
                val friday = if (dow == DayOfWeek.SATURDAY) nowUtc.toLocalDate().minusDays(1) else nowUtc.toLocalDate().minusDays(2)
                val fridayClose = friday.atTime(20, 55).atZone(ZoneOffset.UTC).toInstant()
                !maxDt.isBefore(fridayClose)
            }
            else -> false
        }
    }

    suspend fun fetchCandlesForSignal(
        item: SignalJoinedRow,
        start: Instant,
        end: Instant,
        bypassEmptyCooldown: Boolean = false
    ): Int {
        val (provider, resolvedSym) = resolveSignalProvider(item)
        return fetchCandlesForResolvedContract(
            provider = provider,
            resolvedSym = resolvedSym,
            start = start,
            end = end,
            sampleItem = item,
            bypassEmptyCooldown = bypassEmptyCooldown
        )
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

        val normEnd = TimeUtils.truncateToMinute(end)
        val contractKey = "contract|$provider|$resolvedSym|1m|$desiredStart|$normEnd|$bypassEmptyCooldown"
        return deduplicateInFlight(contractKey) {
            val exchangeHint = if (":" in resolvedSym) resolvedSym.substringBefore(":") else ""
            val cacheSym = normalizeCacheSymbol(
                provider,
                if (":" in resolvedSym) resolvedSym.substringAfter(":") else resolvedSym
            )
            val market = db.marketDao()
            val bounds = market.getCandleBounds(provider, cacheSym, MarketDao.ONE_MINUTE_INTERVALS)
            val minDt = TimeUtils.parseUtcInstant(bounds?.minTs)
            val maxDt = TimeUtils.parseUtcInstant(bounds?.maxTs)

            if (minDt == null || maxDt == null) {
                val fetched = fetchProviderRange(provider, resolvedSym, cacheSym, desiredStart, end, sampleItem)
                if (fetched > 0) failover.clearEmptyForwardFetch(provider, cacheSym)
                return@deduplicateInFlight fetched
            }

            var fetchedTotal = 0
            if (desiredStart.isBefore(minDt)) {
                fetchedTotal += fetchProviderRange(provider, resolvedSym, cacheSym, desiredStart, minDt, sampleItem)
            }

            // Inspect and backfill any interior 1m gaps inside the already-bounded overlap window
            val overlapStart = if (desiredStart.isAfter(minDt)) desiredStart else minDt
            val overlapEnd = if (end.isBefore(maxDt)) end else maxDt
            if (overlapEnd.isAfter(overlapStart.plusSeconds(120))) {
                val existingTs = market.getCandleTimestampsInRange(
                    provider,
                    cacheSym,
                    overlapStart.toString(),
                    overlapEnd.toString(),
                    MarketDao.ONE_MINUTE_INTERVALS
                )
                val gapWindows = findInteriorGapWindows(provider, existingTs, overlapStart, overlapEnd, exchangeHint)
                for ((gStart, gEnd) in gapWindows) {
                    fetchedTotal += fetchProviderRange(provider, resolvedSym, cacheSym, gStart, gEnd, sampleItem)
                }
            }

            val isMaxRecentForming = !maxDt.isBefore(end.minus(Duration.ofMinutes(FORMING_BAR_WINDOW_MINUTES)))
            val needsForward = end.isAfter(maxDt.plusSeconds(30)) &&
                (bypassEmptyCooldown || !isClosedMarketAlreadyCovered(provider, exchangeHint, maxDt, end))
            val recentFormingRefresh = bypassEmptyCooldown && isMaxRecentForming
            if ((needsForward || recentFormingRefresh) && (bypassEmptyCooldown || !failover.isForwardFetchCooledDown(provider, cacheSym))) {
                // Only re-include the last 2 minutes when maxDt is actually a recent/forming bar
                val tailAnchor = if (isMaxRecentForming) maxDt.minusSeconds(120) else maxDt
                val forwardStart = if (desiredStart.isAfter(tailAnchor)) desiredStart else tailAnchor
                val forwardFetched = fetchProviderRange(provider, resolvedSym, cacheSym, forwardStart, end, sampleItem)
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
        val rules = DefaultRulesEngine.rulesFromJson(core.getSetting("default_sl_rules"))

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
        val additionalEntries = JsonUtils.jsonToDoubleList(record.additionalEntries)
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
        var instLotFromMaster = 0.0
        if (provider == "angel_one" && ":" in resolvedSym) {
            val (exchPart, tokPart) = resolvedSym.split(":", limit = 2)
            val instRow = market.getInstrumentByTokenAndExchange(tokPart, exchPart)
                ?: market.getInstrumentByToken(tokPart)
            if (instRow != null) {
                if (instRow.tradingSymbol.isNotBlank()) {
                    resolvedLabel = "$exchPart:${instRow.tradingSymbol} (token $tokPart)"
                }
                instLotFromMaster = instRow.lotSize ?: 0.0
            }
        }

        var fetchError: String? = preFetchError
        if (!skipNetworkFetch &&
            !record.symbol.isNullOrBlank() && !record.direction.isNullOrBlank() &&
            (entryPrice != null || entryMode == "market_now")
        ) {
            try {
                fetchCandlesForResolvedContract(
                    provider = provider,
                    resolvedSym = resolvedSym,
                    start = candleStart,
                    end = Instant.now(),
                    sampleItem = record,
                    bypassEmptyCooldown = runType.equals("manual", ignoreCase = true)
                )
            } catch (e: ProviderError) {
                val crossFallback = attemptCrossProviderFallback(
                    failedProvider = provider,
                    error = e,
                    record = record,
                    start = candleStart,
                    end = Instant.now(),
                    bypassEmptyCooldown = runType.equals("manual", ignoreCase = true)
                )
                if (crossFallback != null) {
                    provider = crossFallback.first
                    resolvedSym = crossFallback.second
                    cacheSym = normalizeCacheSymbol(
                        provider,
                        if (":" in resolvedSym) resolvedSym.substringAfter(":") else resolvedSym
                    )
                    resolvedLabel = resolvedSym
                    fetchError = null
                } else {
                    fetchError = e.message?.take(400) ?: "provider fetch error"
                }
            } catch (e: Exception) {
                fetchError = e.message?.take(400) ?: "provider fetch error"
            }
        }

        val candles = market.getCandlesSince(
            provider = provider,
            symbol = cacheSym,
            startIso = candleStart.toString(),
            limit = VERIFICATION_CANDLE_LIMIT,
            intervals = MarketDao.ONE_MINUTE_INTERVALS
        ).map {
            Candle(it.provider, it.symbol, it.exchange, it.interval, it.candleTimestamp, it.open, it.high, it.low, it.close, it.volume ?: 0.0)
        }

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
            val forexRrConfig = DefaultRulesEngine.resolveForexRrConfig(
                core.getAllSettings().associate { it.key to it.value }
            )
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

        val tolerance = core.getSetting("entry_tolerance")?.toDoubleOrNull() ?: 0.0
        val entryExpiryHours = core.getSetting("verification_entry_expiry_hours")?.toLongOrNull()
            ?: SignalLifecyclePolicy.DEFAULT_ENTRY_EXPIRY_HOURS
        val entryValidUntil = SignalLifecyclePolicy.entryValidUntil(
            signalStart = fullSigStart,
            category = record.category,
            symbol = record.symbol,
            optionType = record.optionType,
            entryExpiryHours = entryExpiryHours
        )
        val allEntriesOrdered = buildList {
            entryPrice?.let { add(it) }
            for (extra in additionalEntries) {
                if (extra !in this) add(extra)
            }
        }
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
        val entryStartTimesIso = if (allEntriesOrdered.isEmpty() && entryMode == "market_now") {
            listOf(fullStartIso)
        } else {
            allEntriesOrdered.map { ep ->
                val isRefLeg = refStartIso != null &&
                    teaserRefEntries.any { abs(ep - it) < 1e-8 }
                if (isRefLeg) refStartIso else fullStartIso
            }
        }
        val vRes = VerificationEngine.verifyDetailed(
            signal = VerifiableSignal(
                direction = record.direction,
                entryPrice = entryPrice,
                additionalEntries = additionalEntries,
                stopLoss = stopLoss,
                targets = targets,
                entryMode = entryMode,
                entryStartTimesIso = entryStartTimesIso
            ),
            candles = candles,
            tolerance = tolerance,
            entryCutoffIso = entryValidUntil.toString()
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
        val symUpper = (record.symbol ?: "").trim().uppercase(Locale.US)
        val symLookupKey = if (catKey == "MCX") "$symUpper:${if (!record.optionType.isNullOrBlank()) "OPT" else "FUT"}" else symUpper
        val symOverride = rules[catKey]?.symbols?.get(symLookupKey)
            ?: if (catKey == "FOREX" && symUpper == "GOLD") rules[catKey]?.symbols?.get("XAUUSD")
            else if (catKey == "FOREX" && symUpper == "SILVER") rules[catKey]?.symbols?.get("XAGUSD")
            else null
        val hasExplicitSymLot = symOverride?.lotSize != null && symOverride.lotSize > 0.0

        val effectiveLotSize = when {
            !hasExplicitSymLot && instLotFromMaster > 0.0 -> instLotFromMaster
            prof.lotSize != null && prof.lotSize > 0.0 -> prof.lotSize
            else -> 1.0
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

        var highestTpTotalPnl = 0.0
        var tp1RealizedTotal = 0.0
        val enrichedLegs = mutableListOf<LegResult>()
        var enteredCount = 0

        for (lg in vRes.timeline.legs) {
            val ep = if (lg.entryPrice > 0.0) lg.entryPrice else (entryPrice ?: 0.0)
            val legTp1 = targets.getOrNull(0)?.let { if (ep > 0.0) calcMoney(ep, it) else null }
            val legTp2 = targets.getOrNull(1)?.let { if (ep > 0.0) calcMoney(ep, it) else null }
            val legTp3 = targets.getOrNull(2)?.let { if (ep > 0.0) calcMoney(ep, it) else null }
            val legSl = stopLoss?.let { if (ep > 0.0) calcMoney(ep, it) else 0.0 } ?: 0.0

            if (!lg.entered) {
                enrichedLegs += lg.copy(
                    currency = pnlCurrency,
                    positionLabel = if (ep > 0.0) positionLabelFor(ep) else null,
                    tp1Pnl = legTp1,
                    tp2Pnl = legTp2,
                    tp3Pnl = legTp3,
                    highestTpPnl = 0.0,
                    slPnl = legSl
                )
                continue
            }
            enteredCount++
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
            highestTpTotalPnl = DefaultRulesEngine.roundValue(highestTpTotalPnl + legHighestPnl, 2)
            tp1RealizedTotal = DefaultRulesEngine.roundValue(tp1RealizedTotal + legHeadlinePnl, 2)
            enrichedLegs += lg.copy(
                moneyPnl = legHeadlinePnl,
                currency = pnlCurrency,
                positionLabel = positionLabelFor(ep),
                tp1Pnl = legTp1,
                tp2Pnl = legTp2,
                tp3Pnl = legTp3,
                highestTpPnl = legHighestPnl,
                slPnl = legSl
            )
        }

        // Compute per-level TP1/TP2/TP3/SL summary across entered legs (or projected from Entry 1 if not yet entered)
        val activeLegsForMatrix = enrichedLegs.filter { it.entered }.ifEmpty {
            val baseEntry = entryPrice ?: 0.0
            if (baseEntry > 0.0) listOf(
                LegResult(1, baseEntry, false, null, "pending", null, null, 0.0, emptyList())
            ) else emptyList()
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

        // Headline realized P&L focuses on TP1 (or SL loss if SL hit before TP1)
        val totalPnl = tp1RealizedTotal

        val initialWait = core.getSetting("verification_initial_wait_minutes")?.toIntOrNull() ?: 15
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
            legs = enrichedLegs
        )
        val now = TimeUtils.utcNowIso()

        core.updateSignalVerificationStatus(signalId, status, status, now)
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
            legsJson = JsonUtils.legsToJson(enrichedLegs),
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
                val monitorDays = SignalLifecyclePolicy.resolveTradeMonitorDays(core.getSetting("verification_expiry_days"))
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
            timeline = enrichedTimeline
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

    private suspend fun attemptCrossProviderFallback(
        failedProvider: String,
        error: ProviderError,
        record: SignalJoinedRow,
        start: Instant,
        end: Instant,
        bypassEmptyCooldown: Boolean
    ): Pair<String, String>? {
        if (!failover.shouldFailover(error.category, error.httpCode)) return null
        val mode = resolveIndianProviderMode()
        if (mode == "angel_one_only" || mode == "angel_one" || mode == "fyers_only" || mode == "fyers") {
            return null
        }
        val targetProvider: String
        val targetSym: String
        when (failedProvider) {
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
        bypassEmptyCooldown: Boolean
    ): BatchPrefetchResult {
        if (items.isEmpty()) return BatchPrefetchResult(emptyMap(), emptyMap())
        val groupErrors = ConcurrentHashMap<String, String?>()
        val groupOverrides = ConcurrentHashMap<String, Pair<String, String>>()
        val byProvider = items.groupBy { it.provider }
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
                                bypassEmptyCooldown = bypassEmptyCooldown
                            )
                            if (fallback != null) {
                                groupOverrides[groupKey] = fallback
                            } else {
                                // Provider is actively in cooldown across all slots — skip network hammering,
                                // keep error reason so signals with cached data still evaluate locally.
                                groupErrors[groupKey] = cooldownReason ?: "${sample.provider} temporarily in cooldown."
                            }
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
                                bypassEmptyCooldown = bypassEmptyCooldown
                            )
                            if (fallback != null) {
                                groupOverrides[groupKey] = fallback
                            } else {
                                groupErrors[groupKey] = e.message?.take(400) ?: "provider fetch error"
                            }
                        } catch (e: Exception) {
                            groupErrors[groupKey] = e.message?.take(400) ?: "provider fetch error"
                        }
                    }
                }
            }
        }
        return BatchPrefetchResult(groupErrors, groupOverrides)
    }

    suspend fun processSignalsBatch(signalIds: List<Long>, runType: String = "manual"): List<ProcessSignalOutput> {
        val cleanIds = signalIds.distinct()
        if (cleanIds.isEmpty()) return emptyList()
        val ordered = db.coreDao().getSignalIdsOrderedOldestFirst(cleanIds).toMutableList()
        val found = ordered.toSet()
        for (id in cleanIds) {
            if (id !in found) ordered += id
        }

        val core = db.coreDao()
        val batchNow = Instant.now()
        val resolvedBySig = mutableMapOf<String, Pair<String, String>>()
        val resolvedBySignalId = mutableMapOf<Long, Pair<String, String>>()
        val coalescedItems = mutableListOf<CoalescedBatchItem>()

        for (sid in ordered) {
            val rec = core.getSignalJoinedById(sid) ?: continue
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
        )
        val groupKeyBySignalId = coalescedItems.associate { it.signalId to it.groupKey }

        return ordered.map { sid ->
            val gKey = groupKeyBySignalId[sid]
            val preResolved = (gKey?.let { prefetch.resolvedOverrides[it] }) ?: resolvedBySignalId[sid]
            if (preResolved != null && gKey != null) {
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
        }
    }

    suspend fun reconcileOnStartup() {
        val verDao = db.verificationDao()
        val now = Instant.now()
        val nowIso = now.toString()
        val staleCutoff = now.minus(Duration.ofMinutes(5)).toString()
        val recovered = verDao.recoverStaleProcessingLeases(staleCutoff, nowIso)
        val reconciled = reconcileStaleSchedules(now)
        if (recovered > 0 || reconciled > 0) {
            eventBus.emit(AppEvent("schedule.changed", null, "reconciled", "recovered=$recovered, reconciled=$reconciled", nowIso))
        }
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
        val cachedCandles = db.marketDao().getCandlesSince(
            provider = provider,
            symbol = cacheSym,
            startIso = candleStart.toString(),
            limit = VERIFICATION_CANDLE_LIMIT,
            intervals = MarketDao.ONE_MINUTE_INTERVALS
        ).map {
            Candle(it.provider, it.symbol, it.exchange, it.interval, it.candleTimestamp, it.open, it.high, it.low, it.close, it.volume ?: 0.0)
        }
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
        // Recover stale crashed leases and demote/close any stale previous-day schedules before claiming jobs
        verDao.recoverStaleProcessingLeases(batchNow.minus(Duration.ofMinutes(5)).toString(), nowIso)
        reconcileStaleSchedules(batchNow)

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
        // (e.g. Angel One 403 backoff) never starves healthy providers (e.g. Crypto/Forex).
        for (job in dueAll) {
            val rec = core.getSignalJoinedById(job.signalId)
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
            if (isDone) {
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
                val safeNext = if (candidateNext.isBefore(firstCheckDt)) firstCheckDt else candidateNext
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

        return processed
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
        if (existingResults.isEmpty()) return 0

        val now = TimeUtils.utcNowIso()
        var updated = 0

        db.withTransaction {
            for (tr in existingResults) {
                val record = core.getSignalJoinedById(tr.signalId) ?: continue
                val catKey = DefaultRulesEngine.normalizeSlCategory(record.category, record.symbol, record.optionType)
                val prof = DefaultRulesEngine.resolveInstrumentProfile(rules, record.category, record.symbol, record.optionType)
                val symUpper = (record.symbol ?: "").trim().uppercase(Locale.US)
                val symLookupKey = if (catKey == "MCX") "$symUpper:${if (!record.optionType.isNullOrBlank()) "OPT" else "FUT"}" else symUpper
                val symOverride = rules[catKey]?.symbols?.get(symLookupKey)
                    ?: if (catKey == "FOREX" && symUpper == "GOLD") rules[catKey]?.symbols?.get("XAUUSD")
                    else if (catKey == "FOREX" && symUpper == "SILVER") rules[catKey]?.symbols?.get("XAGUSD")
                    else null
                val hasExplicitSymLot = symOverride?.lotSize != null && symOverride.lotSize > 0.0

                var instLotFromMaster = 0.0
                if (!hasExplicitSymLot && catKey in setOf("OPTIONS", "STOCK_OPTIONS", "MCX")) {
                    val (provider, resolvedSym) = resolveSignalProvider(record, allowNetworkResolution = false)
                    if (provider == "angel_one" && ":" in resolvedSym) {
                        val (exchPart, tokPart) = resolvedSym.split(":", limit = 2)
                        val instRow = market.getInstrumentByTokenAndExchange(tokPart, exchPart)
                            ?: market.getInstrumentByToken(tokPart)
                        if (instRow != null) {
                            instLotFromMaster = instRow.lotSize ?: 0.0
                        }
                    }
                }

                val effectiveLotSize = when {
                    !hasExplicitSymLot && instLotFromMaster > 0.0 -> instLotFromMaster
                    prof.lotSize != null && prof.lotSize > 0.0 -> prof.lotSize
                    else -> 1.0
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
                var highestTpTotalPnl = 0.0
                var tp1RealizedTotal = 0.0
                val recalculatedLegs = mutableListOf<LegResult>()

                for (lg in storedLegs) {
                    val ep = if (lg.entryPrice > 0.0) lg.entryPrice else (entryPrice ?: 0.0)
                    val legTp1 = targets.getOrNull(0)?.let { if (ep > 0.0) calcMoney(ep, it) else null }
                    val legTp2 = targets.getOrNull(1)?.let { if (ep > 0.0) calcMoney(ep, it) else null }
                    val legTp3 = targets.getOrNull(2)?.let { if (ep > 0.0) calcMoney(ep, it) else null }
                    val legSl = stopLoss?.let { if (ep > 0.0) calcMoney(ep, it) else 0.0 } ?: 0.0

                    if (!lg.entered) {
                        recalculatedLegs += lg.copy(
                            currency = pnlCurrency,
                            positionLabel = if (ep > 0.0) positionLabelFor(ep) else null,
                            tp1Pnl = legTp1,
                            tp2Pnl = legTp2,
                            tp3Pnl = legTp3,
                            highestTpPnl = 0.0,
                            slPnl = legSl
                        )
                        continue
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
                    highestTpTotalPnl = DefaultRulesEngine.roundValue(highestTpTotalPnl + legHighestPnl, 2)
                    tp1RealizedTotal = DefaultRulesEngine.roundValue(tp1RealizedTotal + legHeadlinePnl, 2)
                    recalculatedLegs += lg.copy(
                        moneyPnl = legHeadlinePnl,
                        currency = pnlCurrency,
                        positionLabel = if (ep > 0.0) positionLabelFor(ep) else lg.positionLabel,
                        tp1Pnl = legTp1,
                        tp2Pnl = legTp2,
                        tp3Pnl = legTp3,
                        highestTpPnl = legHighestPnl,
                        slPnl = legSl
                    )
                }

                val activeLegsForMatrix = recalculatedLegs.filter { it.entered }.ifEmpty {
                    val baseEntry = entryPrice ?: 0.0
                    if (baseEntry > 0.0) listOf(
                        LegResult(1, baseEntry, false, null, "pending", null, null, 0.0, emptyList())
                    ) else emptyList()
                }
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

                val finalHeadlinePnl = if (storedLegs.isNotEmpty()) tp1RealizedTotal else tr.pnlAmount
                val finalHighestTpPnl = if (storedLegs.isNotEmpty()) highestTpTotalPnl else tr.highestTpPnlAmount

                verDao.updateTradeResultSizingPnl(
                    signalId = tr.signalId,
                    pnlAmount = finalHeadlinePnl,
                    pnlCurrency = pnlCurrency,
                    legsJson = JsonUtils.legsToJson(recalculatedLegs),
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
        }
        return updated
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
        const val FYERS_UNRESOLVED_PREFIX = "UNRESOLVED|"

        fun normalizeCacheSymbol(provider: String, symbol: String): String {
            val trimmed = symbol.trim()
            if (provider.equals("twelve_data", ignoreCase = true)) {
                return trimmed.replace("/", "").uppercase(Locale.US)
            }
            if (provider.equals("binance", ignoreCase = true)) {
                return trimmed.uppercase(Locale.US)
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

        val TERMINAL_STATUSES = setOf("stop_loss_hit", "ambiguous", "entry_not_hit", "missed_entry_tp", "missed_entry_sl")
        val INDEX_BFO = setOf("SENSEX", "BANKEX")
        val INDEX_NFO = setOf("NIFTY", "BANKNIFTY", "FINNIFTY", "MIDCPNIFTY", "NIFTYNXT50")
        val MCX_SYMBOLS = setOf(
            "CRUDEOIL", "CRUDEOILM", "NATURALGAS", "NATGASMINI",
            "GOLD", "GOLDM", "GOLDPETAL", "GOLDGUINEA",
            "SILVER", "SILVERM", "SILVERMIC",
            "COPPER", "ZINC", "ALUMINIUM", "LEAD", "NICKEL"
        )
        val FOREX_ROUTED_SYMBOLS = setOf(
            "XAUUSD", "XAGUSD", "EURUSD", "GBPUSD", "USDJPY",
            "AUDUSD", "USDCAD", "USDCHF", "NZDUSD", "USOIL", "UKOIL"
        )
        val SYMBOL_ALIASES = mapOf(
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
