package com.example.data.repository

import com.example.data.local.AppDatabase
import com.example.data.local.MarketDao
import com.example.data.local.SignalExcursionCacheEntity
import com.example.data.local.SignalJoinedRow
import com.example.data.local.StrategyPresetEntity
import com.example.domain.model.AppEvent
import com.example.domain.model.BatchProgressState
import com.example.domain.model.Candle
import com.example.domain.parser.DefaultRulesEngine
import com.example.domain.playground.CompactBarCodec
import com.example.domain.playground.PlaygroundAssetUnits
import com.example.domain.playground.PlaygroundRuleConfig
import com.example.domain.playground.PlaygroundSignalInput
import com.example.domain.playground.PlaygroundSimulationReport
import com.example.domain.playground.SignalExcursionMetrics
import com.example.domain.playground.StrategyPlaygroundEngine
import com.example.domain.verification.SignalLifecyclePolicy
import com.example.util.JsonUtils
import com.example.util.TimeUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class PlaygroundFilterSpec(
    val category: String = "",
    val symbol: String = "",
    val channel: String = "",
    val dateFrom: String = "",
    val dateTo: String = ""
) {
    fun matches(row: SignalExcursionCacheEntity): Boolean {
        if (category.isNotBlank() && !row.category.equals(category, ignoreCase = true)) return false
        if (symbol.isNotBlank() && !row.symbol.equals(symbol, ignoreCase = true)) return false
        if (channel.isNotBlank() && !row.channel.equals(channel, ignoreCase = true)) return false
        if (dateFrom.isNotBlank() && row.signalTime < dateFrom) return false
        if (dateTo.isNotBlank() && row.signalTime > dateTo) return false
        return true
    }

    fun matchesSignal(row: SignalJoinedRow): Boolean {
        val cat = effectiveCategory(row)
        if (category.isNotBlank() && !cat.equals(category, ignoreCase = true)) return false
        val sym = row.symbol.orEmpty().trim()
        if (symbol.isNotBlank() && !sym.equals(symbol, ignoreCase = true)) return false
        val chan = row.channel.orEmpty().trim()
        if (channel.isNotBlank() && !chan.equals(channel, ignoreCase = true)) return false
        val sigTime = TimeUtils.notificationInstant(row.notificationTime, row.receivedAt).toString()
        if (dateFrom.isNotBlank() && sigTime < dateFrom) return false
        if (dateTo.isNotBlank() && sigTime > dateTo) return false
        return true
    }

    companion object {
        fun effectiveCategory(row: SignalJoinedRow): String =
            row.signalCategory?.trim()?.takeIf { it.isNotEmpty() }
                ?: row.category?.trim().orEmpty()

        fun fromJson(obj: JSONObject?): PlaygroundFilterSpec {
            if (obj == null) return PlaygroundFilterSpec()
            val rawFrom = obj.optString("date_from", "").trim()
            val rawTo = obj.optString("date_to", "").trim()
            // Normalize YYYY-MM-DD date inputs to inclusive ISO timestamps
            val normFrom = if (rawFrom.length == 10) "${rawFrom}T00:00:00Z" else rawFrom
            val normTo = if (rawTo.length == 10) "${rawTo}T23:59:59Z" else rawTo
            return PlaygroundFilterSpec(
                category = obj.optString("category", "").trim(),
                symbol = obj.optString("symbol", "").trim(),
                channel = obj.optString("channel", "").trim(),
                dateFrom = normFrom,
                dateTo = normTo
            )
        }
    }
}

data class PlaygroundCacheRebuildResult(
    val rebuilt: Int,
    val totalSignals: Int,
    val withCandles: Int,
    val missingCandles: Int,
    val elapsedMs: Long
)

data class PlaygroundFetchMissingResult(
    val attempted: Int,
    val fetchedWithCandles: Int,
    val failed: Int,
    val remainingMissing: Int
)

/**
 * Coordinates local SQLite 1-minute excursion caching (`signal_excursion_cache`), lightweight
 * in-memory decoded path caching (for <300ms slider updates on phone hardware), opt-in missing
 * candle fetches, and Strategy Preset persistence (`strategy_presets`).
 */
class PlaygroundRepository(
    private val db: AppDatabase,
    private val verificationService: VerificationService,
    private val eventBus: EventBus
) {
    private val cacheMutex = Mutex()
    private val decodedCache = ConcurrentHashMap<Long, Pair<String, Pair<PlaygroundSignalInput, SignalExcursionMetrics>>>()
    @Volatile
    private var lastSyncedMutationVersion: Long = -1L

    /**
     * Ensures all parsed signals have an up-to-date entry in `signal_excursion_cache`.
     * Runs incrementally unless [force] is true, checking signal `updated_at` and latest
     * cached candle timestamp so unchanged signals are skipped in O(1).
     */
    suspend fun ensureCacheFresh(force: Boolean = false): PlaygroundCacheRebuildResult = withContext(Dispatchers.IO) {
        cacheMutex.withLock {
            val startMs = System.currentTimeMillis()
            val curVersion = eventBus.mutationVersion
            val pgDao = db.playgroundDao()

            if (!force && lastSyncedMutationVersion == curVersion && pgDao.getCachedSignalIds().isNotEmpty()) {
                val all = pgDao.getAllExcursions()
                val withC = all.count { it.candleCount > 0 }
                return@withLock PlaygroundCacheRebuildResult(
                    rebuilt = 0,
                    totalSignals = all.size,
                    withCandles = withC,
                    missingCandles = (all.size - withC).coerceAtLeast(0),
                    elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                )
            }

            if (force) {
                pgDao.clearAllExcursions()
                decodedCache.clear()
            }

            val allSignals = db.coreDao().getSignalsJoined(MAX_SIGNALS_SCAN)
                .filter { isPlayableSignal(it) }
            val existingById = pgDao.getAllExcursions().associateBy { it.signalId }
            val settingsRaw = db.coreDao().getSetting("default_sl_rules")
            val slRules = DefaultRulesEngine.rulesFromJson(settingsRaw)

            val boundsCache = HashMap<String, String?>()
            val toUpsert = ArrayList<SignalExcursionCacheEntity>()
            var rebuiltCount = 0

            for (sig in allSignals) {
                val prev = existingById[sig.id]
                val (provider, resolvedSym) = verificationService.resolveSignalProvider(sig, allowNetworkResolution = false)
                val rawCacheSym = if (":" in resolvedSym) resolvedSym.substringAfter(":") else resolvedSym
                val cacheSym = VerificationService.normalizeCacheSymbol(provider, rawCacheSym)
                val boundsKey = "$provider|$cacheSym"
                val latestCandleTs = boundsCache.getOrPut(boundsKey) {
                    db.marketDao().getCandleBounds(provider, cacheSym, MarketDao.ONE_MINUTE_INTERVALS)?.maxTs
                }

                val isFresh = prev != null &&
                    !force &&
                    prev.signalUpdatedAt == sig.updatedAt &&
                    prev.resolvedProvider == provider &&
                    prev.resolvedSymbol == cacheSym &&
                    (
                        (latestCandleTs == null && prev.candleCount == 0) ||
                            (latestCandleTs != null && prev.candleCount > 0 && (prev.lastCandleTime ?: "") >= latestCandleTs.take(19))
                    )

                if (isFresh) continue

                val built = buildCacheEntity(sig, provider, resolvedSym, cacheSym, slRules)
                toUpsert += built
                rebuiltCount++
                decodedCache.remove(sig.id)
                if (toUpsert.size >= 40) {
                    pgDao.upsertExcursions(toUpsert)
                    toUpsert.clear()
                }
            }
            if (toUpsert.isNotEmpty()) {
                pgDao.upsertExcursions(toUpsert)
            }

            lastSyncedMutationVersion = curVersion
            val finalAll = pgDao.getAllExcursions()
            val withC = finalAll.count { it.candleCount > 0 }
            PlaygroundCacheRebuildResult(
                rebuilt = rebuiltCount,
                totalSignals = finalAll.size,
                withCandles = withC,
                missingCandles = (finalAll.size - withC).coerceAtLeast(0),
                elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            )
        }
    }

    private fun isPlayableSignal(row: SignalJoinedRow): Boolean {
        val dir = row.direction?.trim()?.uppercase(Locale.US)
        if (dir != "BUY" && dir != "SELL") return false
        val entry = row.entryPrice ?: return false
        if (!entry.isFinite() || entry <= 0.0) return false
        return row.symbol?.trim()?.isNotEmpty() == true
    }

    private suspend fun buildCacheEntity(
        sig: SignalJoinedRow,
        provider: String,
        resolvedSym: String,
        cacheSym: String,
        slRules: Map<String, com.example.domain.model.DefaultSlCategoryRule>
    ): SignalExcursionCacheEntity {
        val effCat = PlaygroundFilterSpec.effectiveCategory(sig)
        val catKey = PlaygroundAssetUnits.normalizeCategoryKey(effCat, sig.symbol)
        val sym = sig.symbol.orEmpty().trim().uppercase(Locale.US)
        val chan = sig.channel.orEmpty().trim()
        val dir = sig.direction.orEmpty().trim().uppercase(Locale.US)
        val entry = sig.entryPrice ?: 0.0
        val targets = JsonUtils.jsonToDoubleList(sig.targets)
        val pipSize = PlaygroundAssetUnits.pipSizeFor(catKey, sym)
        val currency = PlaygroundAssetUnits.currencyFor(catKey)
        val (lotSize, _) = runCatching {
            verificationService.resolveDynamicLotSize(sig, provider, resolvedSym, slRules)
        }.getOrDefault(1.0 to "fallback")

        val sigDt = TimeUtils.notificationInstant(sig.notificationTime, sig.receivedAt)
        val startIso = TimeUtils.truncateToMinute(sigDt).toString()
        val windowEnd = resolveReplayWindowEnd(sigDt, catKey)
        val windowEndIso = windowEnd.toString()

        val rawCandles = if (provider.isNotBlank() && cacheSym.isNotBlank()) {
            db.marketDao().getCandlesSince(
                provider = provider,
                symbol = cacheSym,
                startIso = startIso,
                limit = MAX_BARS_PER_SIGNAL,
                intervals = MarketDao.ONE_MINUTE_INTERVALS
            ).filter { it.candleTimestamp <= windowEndIso }
        } else emptyList()

        val candles = rawCandles.map {
            Candle(it.provider, it.symbol, it.exchange, it.interval, it.candleTimestamp, it.open, it.high, it.low, it.close, it.volume ?: 0.0)
        }
        val blob = CompactBarCodec.encode(candles)
        val feed = CompactBarCodec.decode(blob)
        val metrics = StrategyPlaygroundEngine.computeExcursionMetrics(
            direction = dir,
            entryPrice = entry,
            stopLoss = sig.stopLoss,
            targets = targets,
            entryMode = sig.entryMode,
            pipSize = pipSize,
            feed = feed
        )

        return SignalExcursionCacheEntity(
            signalId = sig.id,
            category = effCat,
            symbol = sym,
            channel = chan,
            direction = dir,
            signalTime = sigDt.toString(),
            entryPrice = entry,
            stopLoss = sig.stopLoss,
            targetsJson = JsonUtils.doubleListToJson(targets),
            entryMode = sig.entryMode,
            resolvedProvider = provider,
            resolvedSymbol = cacheSym,
            lotSize = lotSize,
            pipSize = pipSize,
            currency = currency,
            candleCount = candles.size,
            firstCandleTime = candles.firstOrNull()?.candleTimestamp,
            lastCandleTime = candles.lastOrNull()?.candleTimestamp,
            signalUpdatedAt = sig.updatedAt,
            entryHit = if (metrics.entryHit) 1 else 0,
            mfePts = metrics.mfePts,
            maePts = metrics.maePts,
            mfePct = metrics.mfePct,
            maePct = metrics.maePct,
            mfePips = metrics.mfePips,
            maePips = metrics.maePips,
            tp1Hit = if (metrics.tp1Hit) 1 else 0,
            tp2Hit = if (metrics.tp2Hit) 1 else 0,
            tp3Hit = if (metrics.tp3Hit) 1 else 0,
            slHit = if (metrics.slHit) 1 else 0,
            tp1ReversedToEntry = if (metrics.tp1ReversedToEntry) 1 else 0,
            tp1ReversedToSl = if (metrics.tp1ReversedToSl) 1 else 0,
            tp2ReversedToEntry = if (metrics.tp2ReversedToEntry) 1 else 0,
            tp2ReversedToSl = if (metrics.tp2ReversedToSl) 1 else 0,
            tp3ReversedToEntry = if (metrics.tp3ReversedToEntry) 1 else 0,
            tp3ReversedToSl = if (metrics.tp3ReversedToSl) 1 else 0,
            postTp1GivebackPts = metrics.postTp1GivebackPts,
            postTp2GivebackPts = metrics.postTp2GivebackPts,
            postTp3GivebackPts = metrics.postTp3GivebackPts,
            postSlOvershootPts = metrics.postSlOvershootPts,
            postSlReversedToEntry = if (metrics.postSlReversedToEntry) 1 else 0,
            postSlReversedToTp1 = if (metrics.postSlReversedToTp1) 1 else 0,
            postSlReversedToTp2 = if (metrics.postSlReversedToTp2) 1 else 0,
            compactBarsBlob = blob,
            computedAt = TimeUtils.utcNowIso()
        )
    }

    /**
     * Bounds each signal's 1-minute replay horizon to its realistic market session window:
     * - Indian Index/Stock Options: same trading day close 15:30 IST (or +6h if after hours)
     * - MCX Commodities: same trading day close 23:55 IST
     * - Forex / Crypto: up to 24 hours (1,440 1m candles max) to keep phone RAM lean.
     */
    private fun resolveReplayWindowEnd(sigDt: Instant, catKey: String): Instant {
        val sigIst = sigDt.atZone(SignalLifecyclePolicy.IST_ZONE)
        val sigDate = sigIst.toLocalDate()
        return when (catKey) {
            "OPTIONS", "STOCK_OPTIONS" -> {
                val close = sigDate.atTime(LocalTime.of(15, 35)).atZone(SignalLifecyclePolicy.IST_ZONE).toInstant()
                if (sigDt.isBefore(close)) close else sigDt.plus(Duration.ofHours(6))
            }
            "MCX" -> {
                val close = sigDate.atTime(LocalTime.of(23, 55)).atZone(SignalLifecyclePolicy.IST_ZONE).toInstant()
                if (sigDt.isBefore(close)) close else sigDt.plus(Duration.ofHours(8))
            }
            else -> sigDt.plus(Duration.ofHours(24))
        }
    }

    private fun decodeEntity(row: SignalExcursionCacheEntity): Pair<PlaygroundSignalInput, SignalExcursionMetrics> {
        val cacheKey = "${row.computedAt}|${row.candleCount}"
        val existing = decodedCache[row.signalId]
        if (existing != null && existing.first == cacheKey) return existing.second

        val catKey = PlaygroundAssetUnits.normalizeCategoryKey(row.category, row.symbol)
        val feed = CompactBarCodec.decode(row.compactBarsBlob)
        val input = PlaygroundSignalInput(
            signalId = row.signalId,
            category = row.category,
            categoryKey = catKey,
            symbol = row.symbol,
            channel = row.channel,
            direction = row.direction,
            signalTime = row.signalTime,
            entryPrice = row.entryPrice,
            stopLoss = row.stopLoss,
            targets = JsonUtils.jsonToDoubleList(row.targetsJson),
            entryMode = row.entryMode,
            lotSize = row.lotSize,
            pipSize = row.pipSize,
            currency = row.currency,
            feed = feed
        )
        val metrics = SignalExcursionMetrics(
            entryHit = row.entryHit == 1,
            mfePts = row.mfePts,
            maePts = row.maePts,
            mfePct = row.mfePct,
            maePct = row.maePct,
            mfePips = row.mfePips,
            maePips = row.maePips,
            tp1Hit = row.tp1Hit == 1,
            tp2Hit = row.tp2Hit == 1,
            tp3Hit = row.tp3Hit == 1,
            slHit = row.slHit == 1,
            tp1ReversedToEntry = row.tp1ReversedToEntry == 1,
            tp1ReversedToSl = row.tp1ReversedToSl == 1,
            tp2ReversedToEntry = row.tp2ReversedToEntry == 1,
            tp2ReversedToSl = row.tp2ReversedToSl == 1,
            tp3ReversedToEntry = row.tp3ReversedToEntry == 1,
            tp3ReversedToSl = row.tp3ReversedToSl == 1,
            postTp1GivebackPts = row.postTp1GivebackPts,
            postTp2GivebackPts = row.postTp2GivebackPts,
            postTp3GivebackPts = row.postTp3GivebackPts,
            postSlOvershootPts = row.postSlOvershootPts,
            postSlReversedToEntry = row.postSlReversedToEntry == 1,
            postSlReversedToTp1 = row.postSlReversedToTp1 == 1,
            postSlReversedToTp2 = row.postSlReversedToTp2 == 1
        )
        val pair = input to metrics
        if (decodedCache.size > 1500) decodedCache.clear()
        decodedCache[row.signalId] = cacheKey to pair
        return pair
    }

    suspend fun getFiltersAndMeta(): JSONObject = withContext(Dispatchers.IO) {
        ensureCacheFresh(force = false)
        val rows = db.playgroundDao().getAllExcursions()
        val categories = rows.map { it.category }.filter { it.isNotBlank() }.distinct().sorted()
        val symbols = rows.map { it.symbol }.filter { it.isNotBlank() }.distinct().sorted()
        val channels = rows.map { it.channel }.filter { it.isNotBlank() }.distinct().sortedBy { it.lowercase(Locale.US) }
        val minDate = rows.minOfOrNull { it.signalTime }?.take(10).orEmpty()
        val maxDate = rows.maxOfOrNull { it.signalTime }?.take(10).orEmpty()
        val withCandles = rows.count { it.candleCount > 0 }
        val presets = db.playgroundDao().getAllPresets()

        val frictionJson = JSONObject()
        for ((k, v) in PlaygroundAssetUnits.defaultFrictionProfiles()) {
            frictionJson.put(k, v.toJson())
        }

        JSONObject().apply {
            put("categories", JSONArray(categories))
            put("symbols", JSONArray(symbols))
            put("channels", JSONArray(channels))
            put("min_date", minDate)
            put("max_date", maxDate)
            put("total_signals", rows.size)
            put("signals_with_candles", withCandles)
            put("signals_missing_candles", (rows.size - withCandles).coerceAtLeast(0))
            put("default_friction_profiles", frictionJson)
            put("presets", JSONArray().apply { presets.forEach { put(presetToJson(it)) } })
        }
    }

    suspend fun simulate(
        filter: PlaygroundFilterSpec,
        rules: PlaygroundRuleConfig
    ): PlaygroundSimulationReport = withContext(Dispatchers.IO) {
        ensureCacheFresh(force = false)
        val rows = db.playgroundDao().getFilteredExcursions(
            category = filter.category,
            symbol = filter.symbol,
            channel = filter.channel,
            dateFrom = filter.dateFrom,
            dateTo = filter.dateTo
        )
        val totalMatched = rows.size
        val inputs = ArrayList<PlaygroundSignalInput>(rows.size)
        val excursionMap = HashMap<Long, SignalExcursionMetrics>(rows.size)

        for (row in rows) {
            if (row.candleCount <= 0 || row.compactBarsBlob.isEmpty()) continue
            val (input, metrics) = decodeEntity(row)
            if (!input.feed.isEmpty()) {
                inputs += input
                excursionMap[row.signalId] = metrics
            }
        }

        StrategyPlaygroundEngine.runFullSimulation(
            signals = inputs,
            cachedExcursions = excursionMap,
            rules = rules,
            totalMatchedCount = totalMatched
        )
    }

    /**
     * Opt-in bounded fetch for historical signals in the current filter that do not yet have
     * locally cached 1-minute candles. Never runs automatically unless user explicitly clicks
     * "Fetch Missing 1m Candles".
     */
    suspend fun fetchMissingCandles(
        filter: PlaygroundFilterSpec,
        maxBatch: Int = 20
    ): PlaygroundFetchMissingResult = withContext(Dispatchers.IO) {
        ensureCacheFresh(force = false)
        val rows = db.playgroundDao().getFilteredExcursions(
            category = filter.category,
            symbol = filter.symbol,
            channel = filter.channel,
            dateFrom = filter.dateFrom,
            dateTo = filter.dateTo
        )
        val missing = rows.filter { it.candleCount == 0 }.sortedByDescending { it.signalTime }
        val batch = missing.take(maxBatch.coerceIn(1, 50))
        if (batch.isEmpty()) {
            return@withContext PlaygroundFetchMissingResult(0, 0, 0, 0)
        }

        val jobId = "playground_fetch_${System.currentTimeMillis()}"
        var fetched = 0
        var failed = 0
        eventBus.updateBatchProgress(
            BatchProgressState(
                active = true,
                action = "playground_fetch",
                jobId = jobId,
                completed = 0,
                total = batch.size,
                phase = "running",
                message = "Fetching missing 1m candles (0/${batch.size})..."
            )
        )

        try {
            for ((idx, item) in batch.withIndex()) {
                eventBus.updateBatchProgress(
                    BatchProgressState(
                        active = true,
                        action = "playground_fetch",
                        jobId = jobId,
                        completed = idx,
                        total = batch.size,
                        currentSignalId = item.signalId,
                        symbol = item.symbol,
                        phase = "running",
                        message = "Fetching 1m candles for #${item.signalId} ${item.symbol} (${idx + 1}/${batch.size})..."
                    )
                )
                try {
                    verificationService.processSignal(item.signalId, "manual")
                    val freshSig = db.coreDao().getSignalJoinedById(item.signalId)
                    if (freshSig != null) {
                        val settingsRaw = db.coreDao().getSetting("default_sl_rules")
                        val slRules = DefaultRulesEngine.rulesFromJson(settingsRaw)
                        val (provider, resolvedSym) = verificationService.resolveSignalProvider(freshSig, allowNetworkResolution = false)
                        val rawCacheSym = if (":" in resolvedSym) resolvedSym.substringAfter(":") else resolvedSym
                        val cacheSym = VerificationService.normalizeCacheSymbol(provider, rawCacheSym)
                        val entity = buildCacheEntity(freshSig, provider, resolvedSym, cacheSym, slRules)
                        db.playgroundDao().upsertExcursion(entity)
                        decodedCache.remove(item.signalId)
                        if (entity.candleCount > 0) fetched++ else failed++
                    } else {
                        failed++
                    }
                } catch (_: Exception) {
                    failed++
                }
            }
        } finally {
            eventBus.updateBatchProgress(
                BatchProgressState(
                    active = false,
                    action = "playground_fetch",
                    jobId = jobId,
                    completed = batch.size,
                    total = batch.size,
                    phase = "completed",
                    message = "Fetched 1m candles for $fetched/${batch.size} signals."
                )
            )
        }

        val remaining = (missing.size - fetched).coerceAtLeast(0)
        PlaygroundFetchMissingResult(
            attempted = batch.size,
            fetchedWithCandles = fetched,
            failed = failed,
            remainingMissing = remaining
        )
    }

    suspend fun listPresets(): List<StrategyPresetEntity> = withContext(Dispatchers.IO) {
        db.playgroundDao().getAllPresets()
    }

    suspend fun savePreset(
        name: String,
        scopeType: String,
        scopeValue: String,
        rules: PlaygroundRuleConfig,
        summaryJson: JSONObject?
    ): StrategyPresetEntity = withContext(Dispatchers.IO) {
        val cleanName = name.trim().ifBlank { "Playground Preset ${TimeUtils.utcNowIso().take(16)}" }
        val cleanScopeType = scopeType.trim().lowercase(Locale.US)
            .takeIf { it in setOf("global", "category", "symbol", "channel") } ?: "global"
        val cleanScopeValue = if (cleanScopeType == "global") "" else scopeValue.trim()
        val now = TimeUtils.utcNowIso()
        val existing = db.playgroundDao().getPresetByNameIgnoreCase(cleanName)
        val entity = StrategyPresetEntity(
            id = existing?.id ?: 0L,
            name = cleanName,
            scopeType = cleanScopeType,
            scopeValue = cleanScopeValue,
            mode = rules.mode,
            rulesJson = rules.toJson().toString(),
            summaryJson = summaryJson?.toString() ?: "{}",
            createdAt = existing?.createdAt ?: now,
            updatedAt = now
        )
        val savedId = db.playgroundDao().upsertPreset(entity)
        val finalEntity = db.playgroundDao().getPresetById(savedId) ?: entity.copy(id = savedId)
        eventBus.emit(AppEvent("playground.preset.saved", finalEntity.id, finalEntity.mode, finalEntity.name, now))
        finalEntity
    }

    suspend fun deletePreset(id: Long): Boolean = withContext(Dispatchers.IO) {
        val deleted = db.playgroundDao().deletePresetById(id) > 0
        if (deleted) {
            eventBus.emit(AppEvent("playground.preset.deleted", id, "deleted", null, TimeUtils.utcNowIso()))
        }
        deleted
    }

    fun presetToJson(p: StrategyPresetEntity): JSONObject = JSONObject().apply {
        put("id", p.id)
        put("name", p.name)
        put("scope_type", p.scopeType)
        put("scope_value", p.scopeValue)
        put("mode", p.mode)
        put("rules", runCatching { JSONObject(p.rulesJson) }.getOrElse { JSONObject() })
        put("summary", runCatching { JSONObject(p.summaryJson) }.getOrElse { JSONObject() })
        put("created_at", p.createdAt)
        put("updated_at", p.updatedAt)
    }

    companion object {
        private const val MAX_SIGNALS_SCAN = 2000
        private const val MAX_BARS_PER_SIGNAL = 1440
    }
}
