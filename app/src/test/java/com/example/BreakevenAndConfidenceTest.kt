package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.ApplicationSettingEntity
import com.example.data.local.InMemorySecretStore
import com.example.data.local.RawNotificationEntity
import com.example.data.local.SignalEntity
import com.example.data.provider.GoogleSheetsSyncClient
import com.example.data.provider.MarketDataProviders
import com.example.data.repository.EventBus
import com.example.data.repository.ProviderFailoverManager
import com.example.data.repository.ProviderRateLimiter
import com.example.data.repository.SignalIngestionService
import com.example.data.repository.SignalRepository
import com.example.data.repository.VerificationService
import com.example.domain.model.Candle
import com.example.domain.model.DefaultSlCategoryRule
import com.example.domain.model.DefaultSlSymbolRule
import com.example.domain.verification.BreakevenConfig
import com.example.domain.verification.VerifiableSignal
import com.example.domain.verification.VerificationEngine
import com.example.server.LanAuthManager
import com.example.server.LanDashboardServer
import com.example.util.TimeUtils
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BreakevenAndConfidenceTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var secretStore: InMemorySecretStore
    private lateinit var eventBus: EventBus
    private lateinit var ingestion: SignalIngestionService
    private lateinit var verificationService: VerificationService
    private lateinit var repository: SignalRepository
    private lateinit var authManager: LanAuthManager
    private lateinit var server: LanDashboardServer
    private lateinit var client: OkHttpClient
    private var port: Int = 0

    private var binanceHandler: (String, Instant, Instant) -> List<Candle> = { _, _, _ -> emptyList() }

    private val fakeProviders = object : MarketDataProviders {
        override suspend fun fetchBinanceCandles(
            symbol: String,
            interval: String,
            start: Instant,
            end: Instant,
            config: Map<String, Any?>
        ): List<Candle> = binanceHandler(symbol, start, end)

        override suspend fun fetchTwelveDataCandles(
            symbol: String,
            interval: String,
            start: Instant?,
            end: Instant?,
            config: Map<String, Any?>,
            apiKey: String
        ): Pair<List<Candle>, Double> = emptyList<Candle>() to 0.0

        override suspend fun authenticateAngelOne(secrets: Map<String, String>, forceRefresh: Boolean) =
            "jwt" to TimeUtils.utcNowIso()

        override suspend fun searchAngelScrip(jwtToken: String, apiKey: String, exchange: String, searchSymbol: String) =
            emptyList<JSONObject>()

        override suspend fun fetchAngelCandles(
            jwtToken: String,
            apiKey: String,
            exchange: String,
            symbolToken: String,
            interval: String,
            startIstFormatted: String,
            endIstFormatted: String
        ): List<Candle> = emptyList()

        override suspend fun downloadAngelScripMaster() = JSONArray()
    }

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.initializeDefaults()
        secretStore = InMemorySecretStore()
        authManager = LanAuthManager(secretStore)
        eventBus = EventBus()
        ingestion = SignalIngestionService(db, eventBus)
        verificationService = VerificationService(
            db = db,
            secretStore = secretStore,
            providers = fakeProviders,
            eventBus = eventBus,
            failover = ProviderFailoverManager(),
            rateLimiter = ProviderRateLimiter(clockMs = { 0L }, sleeper = {})
        )
        repository = SignalRepository(
            context = context,
            db = db,
            secretStore = secretStore,
            providers = fakeProviders,
            ingestionService = ingestion,
            verificationService = verificationService,
            syncClient = GoogleSheetsSyncClient(db, secretStore, ingestion, eventBus),
            eventBus = eventBus
        )
        repository.saveDefaultSlRules(
            mapOf(
                "CRYPTO" to DefaultSlCategoryRule(
                    usdAmount = 1000.0,
                    symbols = linkedMapOf(
                        "BTCUSDT" to DefaultSlSymbolRule(usdAmount = 1000.0),
                        "ETHUSDT" to DefaultSlSymbolRule(usdAmount = 1000.0),
                        "SOLUSDT" to DefaultSlSymbolRule(usdAmount = 1000.0)
                    )
                )
            )
        )
        server = LanDashboardServer(
            repository = repository,
            authManager = authManager,
            assetLoader = { name -> "<html>$name</html>".toByteArray() }
        )
        server.start("127.0.0.1", 0)
        port = server.actualPort()
        client = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
    }

    @After
    fun tearDown() {
        server.stop()
        db.close()
    }

    private fun candle(ts: String, o: Double, h: Double, l: Double, c: Double, sym: String = "BTCUSDT") = Candle(
        provider = "binance",
        symbol = sym,
        exchange = "USD-M",
        interval = "1m",
        candleTimestamp = ts,
        open = o,
        high = h,
        low = l,
        close = c,
        volume = 100.0
    )

    private suspend fun insertCryptoSignal(
        notifId: String,
        channel: String,
        symbol: String,
        entryPrice: Double,
        stopLoss: Double,
        targetsJson: String,
        startIso: String
    ): Long {
        val core = db.coreDao()
        val rawId = core.insertRawNotification(
            RawNotificationEntity(
                receivedAt = startIso,
                notificationTime = startIso,
                sourceApp = "Telegram",
                packageName = "org.telegram.messenger",
                channel = channel,
                category = "Crypto",
                title = channel,
                message = "BUY $symbol",
                notificationId = notifId,
                importedAt = startIso
            )
        )
        return core.insertSignal(
            SignalEntity(
                rawNotificationId = rawId,
                symbol = symbol,
                direction = "BUY",
                entryPrice = entryPrice,
                additionalEntries = "[]",
                stopLoss = stopLoss,
                targets = targetsJson,
                entryMode = "limit",
                parsingStatus = "parsed",
                updatedAt = startIso
            )
        )
    }

    @Test
    fun `breakeven close ignores ghost TP and ghost SL while flat in FLAT_WAITING_REENTRY and keeps 0 Pnl`() {
        val beConfig = BreakevenConfig(
            enabled = true,
            triggerMode = "tp1_ratio",
            thresholdPct = 50.0, // BE trigger = 100 + 0.5*(110-100) = 105
            allowReentry = true,
            maxCycles = 2
        )
        val sig = VerifiableSignal(
            direction = "BUY",
            entryPrice = 100.0,
            stopLoss = 90.0,
            targets = listOf(110.0),
            breakevenConfig = beConfig
        )

        // Scenario A: Cycle 1 hits BE (105), dwells 3 bars, returns to Entry (100 -> BE exit),
        // then gaps straight up to TP1 (110) WITHOUT touching Entry (100) -> missed_reentry, 0 P&L!
        val tpWhileFlatCandles = listOf(
            candle("2026-01-01T00:00:00Z", 101.0, 102.0, 99.5, 101.0),  // Entry 100 filled
            candle("2026-01-01T00:01:00Z", 101.0, 106.0, 100.8, 105.5), // BE armed @ 105
            candle("2026-01-01T00:02:00Z", 105.5, 108.0, 105.0, 107.0), // Dwell + buffer
            candle("2026-01-01T00:03:00Z", 107.0, 107.5, 104.0, 104.5), // Unwind
            candle("2026-01-01T00:04:00Z", 104.5, 104.8, 99.8, 101.0),  // Returns to Entry 100 -> Cycle 1 BE exit -> FLAT
            candle("2026-01-01T00:05:00Z", 102.0, 112.0, 101.5, 111.0)  // Hits TP1=110 WHILE FLAT (never touches 100)
        )
        val resTpFlat = VerificationEngine.verifyDetailed(sig, tpWhileFlatCandles, breakevenConfig = beConfig)
        assertEquals("missed_reentry", resTpFlat.status)
        assertEquals(0.0, resTpFlat.timeline.legs.first().pointsPnl, 1e-6)
        assertTrue(resTpFlat.timeline.legs.first().targetsHit.isEmpty())
        assertEquals(1, resTpFlat.timeline.breakevenCycles)
        assertFalse(resTpFlat.timeline.events.any { it.type == "tp_hit" || it.type == "reentry_hit" })
        assertTrue(resTpFlat.timeline.events.any { it.type == "breakeven_closed" })

        // Scenario B: Cycle 1 BE exit -> while flat, price drops/gaps below SL (90) without touching Entry (100) -> breakeven_closed, 0 P&L!
        val slWhileFlatCandles = listOf(
            candle("2026-01-01T00:00:00Z", 101.0, 102.0, 99.5, 101.0),
            candle("2026-01-01T00:01:00Z", 101.0, 106.0, 100.8, 105.5),
            candle("2026-01-01T00:02:00Z", 105.5, 107.0, 104.5, 105.0),
            candle("2026-01-01T00:03:00Z", 105.0, 105.2, 99.8, 100.5),  // BE exit -> FLAT_WAITING_REENTRY
            candle("2026-01-01T00:04:00Z", 98.0, 98.5, 88.0, 89.0)      // Gaps down below SL 90 WITHOUT touching 100
        )
        val resSlFlat = VerificationEngine.verifyDetailed(sig, slWhileFlatCandles, breakevenConfig = beConfig)
        assertEquals("breakeven_closed", resSlFlat.status)
        assertEquals(0.0, resSlFlat.timeline.legs.first().pointsPnl, 1e-6)
        assertFalse(resSlFlat.timeline.events.any { it.type == "sl_hit" || it.type == "reentry_hit" })
    }

    @Test
    fun `breakeven close returns cleanly to entry for Cycle 2 then drops to SL recording Cycle 2 loss`() {
        val beConfig = BreakevenConfig(
            enabled = true,
            triggerMode = "points",
            thresholdPoints = 5.0, // Trigger @ 105
            allowReentry = true,
            maxCycles = 2
        )
        val sig = VerifiableSignal(
            direction = "BUY",
            entryPrice = 100.0,
            stopLoss = 90.0,
            targets = listOf(115.0),
            breakevenConfig = beConfig
        )
        val candles = listOf(
            candle("2026-01-01T00:00:00Z", 101.0, 102.0, 99.5, 101.0),  // Cycle 1 entry @ 100
            candle("2026-01-01T00:01:00Z", 101.0, 106.0, 100.8, 105.5), // BE armed @ 105
            candle("2026-01-01T00:02:00Z", 105.5, 107.0, 105.0, 106.0), // Dwell
            candle("2026-01-01T00:03:00Z", 106.0, 106.2, 99.9, 102.0),  // Returns to Entry 100 -> BE Exit -> FLAT (no same-bar re-entry!)
            candle("2026-01-01T00:04:00Z", 102.0, 103.0, 101.0, 101.5), // Still flat
            candle("2026-01-01T00:05:00Z", 101.5, 102.0, 99.5, 100.2),  // Cleanly touches Entry 100 again -> Cycle 2 OPEN!
            candle("2026-01-01T00:06:00Z", 100.2, 100.5, 88.0, 89.0)    // Drops to SL 90 -> Cycle 2 SL loss
        )

        val res = VerificationEngine.verifyDetailed(sig, candles, entryCutoffIso = "2026-01-01T06:00:00Z", breakevenConfig = beConfig)
        assertEquals("stop_loss_hit", res.status)
        val leg = res.timeline.legs.first()
        assertEquals(1, leg.breakevenCycles)
        assertEquals(-10.0, leg.pointsPnl, 1e-6)
        assertEquals("2026-01-01T00:03:00Z", leg.breakevenExitAt)
        assertEquals("2026-01-01T00:05:00Z", leg.reentryAt)
        assertEquals("2026-01-01T00:06:00Z", res.timeline.stopLossHitAt)
        assertTrue(res.timeline.events.any { it.type == "breakeven_exit" })
        assertTrue(res.timeline.events.any { it.type == "reentry_hit" })
        assertTrue(res.timeline.events.any { it.type == "sl_hit" })
    }

    @Test
    fun `breakeven confidence scores multi-candle dwell HIGH vs 1-candle wick LOW and strictManualBreakeven filters spikes`() {
        val multiDwellCandles = listOf(
            candle("2026-01-01T00:00:00Z", 101.0, 102.0, 99.5, 101.0),
            candle("2026-01-01T00:01:00Z", 101.0, 106.0, 101.0, 105.5), // armedIdx=1 (BE=105)
            candle("2026-01-01T00:02:00Z", 105.5, 108.5, 105.0, 108.0), // dwell 2, peak=108.5
            candle("2026-01-01T00:03:00Z", 108.0, 108.2, 105.2, 106.5), // dwell 3
            candle("2026-01-01T00:04:00Z", 106.5, 107.0, 103.0, 103.5), // dwell 4
            candle("2026-01-01T00:05:00Z", 103.5, 104.0, 101.5, 102.0), // pullback pace
            candle("2026-01-01T00:06:00Z", 102.0, 102.5, 99.8, 101.0),  // returns cleanly to Entry 100
            candle("2026-01-01T00:07:00Z", 102.0, 112.0, 101.5, 111.0)  // hits TP while flat
        )
        val highBeConfig = BreakevenConfig(
            enabled = true,
            triggerMode = "tp1_ratio",
            thresholdPct = 50.0,
            strictManualBreakeven = true,
            minConfidenceScore = 60
        )
        val sig = VerifiableSignal(
            direction = "BUY",
            entryPrice = 100.0,
            stopLoss = 90.0,
            targets = listOf(110.0)
        )

        val highRes = VerificationEngine.verifyDetailed(sig, multiDwellCandles, breakevenConfig = highBeConfig)
        val highLeg = highRes.timeline.legs.first()
        assertEquals("missed_reentry", highRes.status)
        assertEquals(1, highLeg.breakevenCycles)
        assertNotNull(highLeg.breakevenConfidenceScore)
        assertTrue("Expected HIGH confidence >= 75, got ${highLeg.breakevenConfidenceScore}", highLeg.breakevenConfidenceScore!! >= 75)
        assertEquals("HIGH", highLeg.breakevenConfidenceTier)

        // Single-candle wick spike touching BE 105 and dumping through Entry 100 to SL 90 on the exact same candle
        val singleWickCandles = listOf(
            candle("2026-01-01T00:00:00Z", 101.0, 102.0, 99.5, 101.0),
            candle("2026-01-01T00:01:00Z", 101.0, 105.5, 89.0, 90.5)
        )
        val permissiveLowConfig = highBeConfig.copy(strictManualBreakeven = false)
        val lowRes = VerificationEngine.verifyDetailed(sig, singleWickCandles, breakevenConfig = permissiveLowConfig)
        val lowLeg = lowRes.timeline.legs.first()
        assertEquals("LOW", lowLeg.breakevenConfidenceTier)
        assertTrue("Expected LOW score < 45, got ${lowLeg.breakevenConfidenceScore}", lowLeg.breakevenConfidenceScore!! < 45)
        assertEquals(1, lowLeg.breakevenCycles)
        assertEquals(0.0, lowLeg.pointsPnl, 1e-6)

        // With strictManualBreakeven = true (minConfidence = 60), single-candle wick is skipped and evaluates normal SL
        val strictRes = VerificationEngine.verifyDetailed(sig, singleWickCandles, breakevenConfig = highBeConfig)
        val strictLeg = strictRes.timeline.legs.first()
        assertEquals("stop_loss_hit", strictRes.status)
        assertEquals(0, strictLeg.breakevenCycles)
        assertEquals(-10.0, strictLeg.pointsPnl, 1e-6)
        assertEquals("LOW", strictLeg.breakevenConfidenceTier)
        assertTrue(strictRes.timeline.events.any { it.type == "breakeven_rejected" })
    }

    @Test
    fun `analytics summary channel rows and LAN API expose breakeven cycles and confidence scores`() = runBlocking {
        val candles = listOf(
            candle("2026-01-01T00:00:00Z", 101.0, 102.0, 99.5, 101.0),
            candle("2026-01-01T00:01:00Z", 101.0, 106.0, 101.0, 105.5),
            candle("2026-01-01T00:02:00Z", 105.5, 108.5, 105.0, 108.0),
            candle("2026-01-01T00:03:00Z", 108.0, 108.2, 105.2, 106.5),
            candle("2026-01-01T00:04:00Z", 106.5, 107.0, 103.0, 103.5),
            candle("2026-01-01T00:05:00Z", 103.5, 104.0, 101.5, 102.0),
            candle("2026-01-01T00:06:00Z", 102.0, 102.5, 99.8, 101.0),
            candle("2026-01-01T00:07:00Z", 102.0, 112.0, 101.5, 111.0)
        )
        binanceHandler = { _, _, _ -> candles }

        val sigId = insertCryptoSignal(
            notifId = "be-api-1",
            channel = "BE Desk",
            symbol = "BTCUSDT",
            entryPrice = 100.0,
            stopLoss = 90.0,
            targetsJson = "[110.0]",
            startIso = "2026-01-01T00:00:00Z"
        )
        verificationService.processSignal(sigId, runType = "manual")

        // 1. Default "standard" mode must remain completely untouched (target_hit, positive P&L, 0 BE stats)
        val stdEnriched = repository.getSignalEnriched(sigId)!!
        assertEquals("target_hit", stdEnriched.row.verificationStatus)
        assertEquals("target_hit", stdEnriched.effectiveStatus("standard"))
        assertTrue(stdEnriched.pnlForBasis("tp1", "combined", "standard") > 0.0)
        assertEquals(0, stdEnriched.breakevenCyclesForMode("standard"))
        assertEquals(null, stdEnriched.breakevenConfidenceForMode("standard").first)

        val grp = repository.createChannelGroup("BE Squad", "", listOf("BE Desk"))
        val stdSummary = repository.computeFilteredPnlSummary(listOf(stdEnriched), executionMode = "standard")
        assertEquals(1, stdSummary.tp1Hits)
        assertEquals(0, stdSummary.breakevenCycles)
        assertEquals(null, stdSummary.avgBreakevenConfidence)

        val stdCh = repository.getFilteredChannelAnalytics(executionMode = "standard").first { it.channel == "BE Desk" }
        assertEquals(0, stdCh.breakevenCycles)
        assertEquals(null, stdCh.avgBreakevenConfidence)

        val stdGrp = repository.getChannelGroupAnalytics(groupId = grp.id, executionMode = "standard").single()
        assertEquals(0, stdGrp.breakevenCycles)
        assertEquals(null, stdGrp.avgBreakevenConfidence)

        // 2. Switching live filter to "breakeven" reveals missed_reentry, 0 P&L, BE=1, HIGH confidence
        assertEquals("missed_reentry", stdEnriched.effectiveStatus("breakeven"))
        assertEquals(0.0, stdEnriched.pnlForBasis("tp1", "combined", "breakeven"), 1e-6)
        assertEquals(1, stdEnriched.breakevenCyclesForMode("breakeven"))
        assertEquals("HIGH", stdEnriched.breakevenConfidenceForMode("breakeven").second)

        val beFilteredSignals = repository.getSignals(status = "missed_reentry", executionMode = "breakeven")
        assertEquals(1, beFilteredSignals.size)
        assertEquals(0, repository.getSignals(status = "missed_reentry", executionMode = "standard").size)

        val beSummary = repository.computeFilteredPnlSummary(listOf(stdEnriched), executionMode = "breakeven")
        assertEquals(0, beSummary.tp1Hits)
        assertEquals(0.0, beSummary.pnlUsd, 1e-6)
        assertEquals(1, beSummary.breakevenCycles)
        assertEquals("HIGH", beSummary.breakevenConfidenceTier)

        val beCh = repository.getFilteredChannelAnalytics(executionMode = "breakeven").first { it.channel == "BE Desk" }
        assertEquals(1, beCh.breakevenCycles)
        assertEquals("HIGH", beCh.breakevenConfidenceTier)
        assertTrue((beCh.avgBreakevenConfidence ?: 0.0) >= 75.0)

        val beGrp = repository.getChannelGroupAnalytics(groupId = grp.id, executionMode = "breakeven").single()
        assertEquals(1, beGrp.breakevenCycles)
        assertEquals("HIGH", beGrp.breakevenConfidenceTier)

        // 3. Verify LAN API defaults to standard and projects breakeven when execution_mode=breakeven
        val baseUrl = "http://127.0.0.1:$port"
        val jsonMedia = "application/json; charset=utf-8".toMediaType()
        val pairResp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/auth/pair")
                .header("X-Requested-With", "SignalAnalyzer")
                .post("""{"token":"${authManager.currentBearerToken()}"}""".toRequestBody(jsonMedia))
                .build()
        ).execute()
        val sessionToken = JSONObject(pairResp.body!!.string()).getString("session_token")
        pairResp.close()

        val stdSumResp = client.newCall(
            Request.Builder().url("$baseUrl/api/v1/signals/summary").header("Authorization", "Bearer $sessionToken").get().build()
        ).execute()
        val stdSumJson = JSONObject(stdSumResp.body!!.string())
        stdSumResp.close()
        assertEquals("standard", stdSumJson.getString("execution_mode"))
        assertEquals(0, stdSumJson.getInt("breakeven_cycles"))
        assertTrue(stdSumJson.getDouble("pnl_usd") > 0.0)

        val beSumResp = client.newCall(
            Request.Builder().url("$baseUrl/api/v1/signals/summary?execution_mode=breakeven").header("Authorization", "Bearer $sessionToken").get().build()
        ).execute()
        val beSumJson = JSONObject(beSumResp.body!!.string())
        beSumResp.close()
        assertEquals("breakeven", beSumJson.getString("execution_mode"))
        assertEquals(1, beSumJson.getInt("breakeven_cycles"))
        assertEquals(0.0, beSumJson.getDouble("pnl_usd"), 1e-6)
        assertEquals("HIGH", beSumJson.getString("breakeven_confidence_tier"))
        assertTrue(beSumJson.getDouble("avg_breakeven_confidence") >= 75.0)

        val beSigResp = client.newCall(
            Request.Builder().url("$baseUrl/api/v1/signals?execution_mode=breakeven").header("Authorization", "Bearer $sessionToken").get().build()
        ).execute()
        val beSigArr = JSONArray(beSigResp.body!!.string())
        beSigResp.close()
        assertEquals("missed_reentry", beSigArr.getJSONObject(0).getString("verification_status"))
        assertEquals(1, beSigArr.getJSONObject(0).getInt("breakeven_cycles"))

        val beAnResp = client.newCall(
            Request.Builder().url("$baseUrl/api/v1/analytics/channels?execution_mode=breakeven").header("Authorization", "Bearer $sessionToken").get().build()
        ).execute()
        val beAnArr = JSONArray(beAnResp.body!!.string())
        beAnResp.close()
        assertEquals(1, beAnArr.getJSONObject(0).getInt("breakeven_cycles"))
        assertEquals("HIGH", beAnArr.getJSONObject(0).getString("breakeven_confidence_tier"))

        val beGrpResp = client.newCall(
            Request.Builder().url("$baseUrl/api/v1/analytics/channel-groups?execution_mode=breakeven").header("Authorization", "Bearer $sessionToken").get().build()
        ).execute()
        val beGrpArr = JSONObject(beGrpResp.body!!.string()).getJSONArray("groups")
        beGrpResp.close()
        assertEquals(1, beGrpArr.getJSONObject(0).getInt("breakeven_cycles"))
        assertEquals("HIGH", beGrpArr.getJSONObject(0).getString("breakeven_confidence_tier"))
    }

    @Test
    fun `strict manual breakeven mode rejects low confidence 1-candle wick spike while standard stays intact`() = runBlocking {
        // Default settings (breakeven_enabled=false): signal drops cleanly to SL after 1-candle wick
        val singleWickCandles = listOf(
            candle("2026-01-01T00:00:00Z", 101.0, 102.0, 99.5, 101.0, sym = "ETHUSDT"),
            candle("2026-01-01T00:01:00Z", 101.0, 105.2, 99.9, 100.2, sym = "ETHUSDT"),
            candle("2026-01-01T00:02:00Z", 100.2, 100.4, 88.0, 89.0, sym = "ETHUSDT")
        )
        binanceHandler = { _, _, _ -> singleWickCandles }

        val sigId = insertCryptoSignal(
            notifId = "be-strict-1",
            channel = "BE Strict Desk",
            symbol = "ETHUSDT",
            entryPrice = 100.0,
            stopLoss = 90.0,
            targetsJson = "[110.0]",
            startIso = "2026-01-01T00:00:00Z"
        )
        verificationService.processSignal(sigId, runType = "manual")

        val enriched = repository.getSignalEnriched(sigId)!!
        // Standard: SL hit, negative P&L, 0 BE cycles
        assertEquals("stop_loss_hit", enriched.effectiveStatus("standard"))
        assertTrue(enriched.pnlForBasis("tp1", "combined", "standard") < 0.0)
        assertEquals(0, enriched.breakevenCyclesForMode("standard"))

        // Non-strict Breakeven + Re-Entry: treats 1-bar spike as BE scratch with LOW confidence (SL while flat -> breakeven_closed)
        assertEquals("breakeven_closed", enriched.effectiveStatus("breakeven"))
        assertEquals(0.0, enriched.pnlForBasis("tp1", "combined", "breakeven"), 1e-6)
        assertEquals(1, enriched.breakevenCyclesForMode("breakeven"))
        assertEquals("LOW", enriched.breakevenConfidenceForMode("breakeven").second)

        // Strict Manual BE: filters out LOW-confidence spike (< 60) -> evaluates normal SL loss
        assertEquals("stop_loss_hit", enriched.effectiveStatus("breakeven_strict_manual"))
        assertTrue(enriched.pnlForBasis("tp1", "combined", "breakeven_strict_manual") < 0.0)
        assertEquals(0, enriched.breakevenCyclesForMode("breakeven_strict_manual"))
        assertEquals("LOW", enriched.breakevenConfidenceForMode("breakeven_strict_manual").second)
    }
}
