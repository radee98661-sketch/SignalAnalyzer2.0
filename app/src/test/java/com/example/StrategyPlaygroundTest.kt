package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.InMemorySecretStore
import com.example.data.provider.GoogleSheetsSyncClient
import com.example.data.provider.MarketDataProviders
import com.example.data.repository.EventBus
import com.example.data.repository.SignalIngestionService
import com.example.data.repository.SignalRepository
import com.example.data.repository.VerificationService
import com.example.domain.model.Candle
import com.example.domain.playground.CompactBarCodec
import com.example.domain.playground.CompactCandleFeedAdapter
import com.example.domain.playground.PlaygroundAssetUnits
import com.example.domain.playground.PlaygroundRuleConfig
import com.example.domain.playground.PlaygroundSignalInput
import com.example.domain.playground.ReplayFeedMode
import com.example.domain.playground.StrategyPlaygroundEngine
import com.example.domain.playground.TickStreamFeedAdapter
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
class StrategyPlaygroundTest {

    private lateinit var db: AppDatabase
    private lateinit var secretStore: InMemorySecretStore
    private lateinit var authManager: LanAuthManager
    private lateinit var repository: SignalRepository
    private lateinit var server: LanDashboardServer
    private lateinit var client: OkHttpClient
    private var port: Int = 0

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private val stubProviders = object : MarketDataProviders {
        override suspend fun fetchBinanceCandles(symbol: String, interval: String, start: Instant, end: Instant, config: Map<String, Any?>) = emptyList<Candle>()
        override suspend fun fetchTwelveDataCandles(symbol: String, interval: String, start: Instant?, end: Instant?, config: Map<String, Any?>, apiKey: String) = emptyList<Candle>() to 0.0
        override suspend fun authenticateAngelOne(secrets: Map<String, String>, forceRefresh: Boolean) = "jwt" to TimeUtils.utcNowIso()
        override suspend fun searchAngelScrip(jwtToken: String, apiKey: String, exchange: String, searchSymbol: String) = emptyList<JSONObject>()
        override suspend fun fetchAngelCandles(jwtToken: String, apiKey: String, exchange: String, symbolToken: String, interval: String, startIstFormatted: String, endIstFormatted: String) = emptyList<Candle>()
        override suspend fun downloadAngelScripMaster() = JSONArray()
    }

    @Before
    fun setUp(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.initializeDefaults()
        secretStore = InMemorySecretStore()
        authManager = LanAuthManager(secretStore, maxFailuresPerMinute = 10)
        val eventBus = EventBus()
        val ingestion = SignalIngestionService(db, eventBus)
        val verification = VerificationService(db, secretStore, stubProviders, eventBus)
        val syncClient = GoogleSheetsSyncClient(db, secretStore, ingestion, eventBus)
        repository = SignalRepository(ctx, db, secretStore, stubProviders, ingestion, verification, syncClient, eventBus)

        server = LanDashboardServer(
            repository = repository,
            authManager = authManager,
            assetLoader = { name -> "/* asset:$name */".toByteArray() }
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

    private fun makeCandles(
        startIso: String,
        ohlc: List<List<Double>>,
        provider: String = "binance",
        symbol: String = "BTCUSDT"
    ): List<Candle> {
        val start = Instant.parse(startIso)
        return ohlc.mapIndexed { idx, row ->
            Candle(
                provider = provider,
                symbol = symbol,
                exchange = "USD-M",
                interval = "1m",
                candleTimestamp = start.plusSeconds(idx * 60L).toString(),
                open = row[0],
                high = row[1],
                low = row[2],
                close = row[3],
                volume = 10.0
            )
        }
    }

    private fun makeSignal(
        id: Long,
        category: String,
        symbol: String,
        direction: String,
        entry: Double,
        sl: Double?,
        targets: List<Double>,
        candles: List<Candle>,
        lotSize: Double = 1.0,
        entryMode: String = "limit",
        channel: String = "AlphaChan"
    ): PlaygroundSignalInput {
        val catKey = PlaygroundAssetUnits.normalizeCategoryKey(category, symbol)
        val pipSize = PlaygroundAssetUnits.pipSizeFor(catKey, symbol)
        val currency = PlaygroundAssetUnits.currencyFor(catKey)
        return PlaygroundSignalInput(
            signalId = id,
            category = category,
            categoryKey = catKey,
            symbol = symbol,
            channel = channel,
            direction = direction,
            signalTime = candles.firstOrNull()?.candleTimestamp ?: "2026-12-10T04:00:00Z",
            entryPrice = entry,
            stopLoss = sl,
            targets = targets,
            entryMode = entryMode,
            lotSize = lotSize,
            pipSize = pipSize,
            currency = currency,
            feed = CompactCandleFeedAdapter.fromCandles(candles)
        )
    }

    @Test
    fun `compact bar codec round-trips 1m candles and tick feed adapter matches engine behavior`() {
        val candles = makeCandles(
            startIso = "2026-12-10T04:00:00Z",
            ohlc = listOf(
                listOf(100.0, 102.0, 99.0, 101.0),
                listOf(101.0, 121.0, 100.5, 120.0),
                listOf(120.0, 125.0, 118.0, 122.0)
            )
        )
        val blob = CompactBarCodec.encode(candles)
        assertTrue("Expected compact binary encoding (header 13 + 3*20 = 73 bytes)", blob.size == 73)
        val decoded = CompactBarCodec.decode(blob)
        assertEquals(ReplayFeedMode.ONE_MINUTE_CANDLE, decoded.mode)
        assertEquals(3, decoded.size)
        assertEquals(121.0, decoded.stepAt(1).high, 1e-3)
        assertEquals(118.0, decoded.stepAt(2).low, 1e-3)

        // Tick precision adapter feeds chronological sub-minute prices without changing engine logic
        val baseMs = Instant.parse("2026-12-10T04:00:00Z").toEpochMilli()
        val tickAdapter = TickStreamFeedAdapter(
            timestampsMs = longArrayOf(baseMs, baseMs + 15_000L, baseMs + 30_000L, baseMs + 45_000L),
            prices = doubleArrayOf(100.0, 108.0, 121.0, 119.0)
        )
        assertEquals(ReplayFeedMode.TICK_PRECISION, tickAdapter.mode)
        val tickSig = PlaygroundSignalInput(
            signalId = 99L,
            category = "Index Options",
            categoryKey = "OPTIONS",
            symbol = "NIFTY 25000 CE",
            channel = "TickChan",
            direction = "BUY",
            signalTime = "2026-12-10T04:00:00Z",
            entryPrice = 100.0,
            stopLoss = 80.0,
            targets = listOf(120.0),
            entryMode = "limit",
            lotSize = 75.0,
            pipSize = 1.0,
            currency = "INR",
            feed = tickAdapter
        )
        val tickRes = StrategyPlaygroundEngine.simulateSignal(
            tickSig,
            PlaygroundRuleConfig(applyFriction = false, feedMode = ReplayFeedMode.TICK_PRECISION.wireValue)
        )
        assertTrue(tickRes.triggered)
        assertEquals("win", tickRes.outcome)
        assertEquals(1500.0, tickRes.grossPnl, 1e-4)
        assertEquals(1500.0, tickRes.netPnl, 1e-4)
    }

    @Test
    fun `computes MFE MAE post-TP giveback and post-SL stop-hunt overshoot accurately`() {
        // BUY @ 100, SL = 80, TP1 = 120, TP2 = 140
        // Bar 0: entry at 100
        // Bar 1: rallies to 122 (hits TP1)
        // Bar 2: dumps to 72 (reverses back to Entry AND Original SL with 8 pts overshoot beyond SL=80!)
        // Bar 3: bounces back to 125 (post-SL reversal back to Entry and TP1)
        val candles = makeCandles(
            startIso = "2026-12-10T04:00:00Z",
            ohlc = listOf(
                listOf(100.0, 104.0, 99.0, 102.0),
                listOf(102.0, 122.0, 101.0, 120.0),
                listOf(120.0, 120.0, 72.0, 76.0),
                listOf(76.0, 125.0, 75.0, 124.0)
            )
        )
        val m = StrategyPlaygroundEngine.computeExcursionMetrics(
            direction = "BUY",
            entryPrice = 100.0,
            stopLoss = 80.0,
            targets = listOf(120.0, 140.0),
            entryMode = "limit",
            pipSize = 1.0,
            feed = CompactCandleFeedAdapter.fromCandles(candles)
        )
        assertTrue(m.entryHit)
        assertEquals(25.0, m.mfePts, 1e-4)
        assertEquals(28.0, m.maePts, 1e-4)
        assertEquals(25.0, m.mfePct, 1e-3)
        assertEquals(28.0, m.maePct, 1e-3)
        assertTrue(m.tp1Hit)
        assertFalse(m.tp2Hit)
        assertTrue(m.slHit)
        assertTrue("TP1 reversed to Entry", m.tp1ReversedToEntry)
        assertTrue("TP1 reversed to Original SL", m.tp1ReversedToSl)
        assertEquals(48.0, m.postTp1GivebackPts ?: 0.0, 1e-4) // 120 - 72 = 48
        assertEquals(8.0, m.postSlOvershootPts ?: 0.0, 1e-4)  // 80 - 72 = 8
        assertTrue("Post-SL reversed to Entry", m.postSlReversedToEntry)
        assertTrue("Post-SL reversed to TP1", m.postSlReversedToTp1)
        assertFalse("Post-SL did not reach TP2=140", m.postSlReversedToTp2)
    }

    @Test
    fun `pullback to entry exit avoids stop loss and records avoided SL hits`() {
        // BUY @ 100, SL = 80, TP1 = 120, TP2 = 140
        // Bar 0: entry at 100
        // Bar 1: surges to +15 pts (115) — arms pullback-to-entry exit (threshold +10 pts)
        // Bar 2: reverses straight down through Entry=100 all the way to SL=75
        val candles = makeCandles(
            startIso = "2026-12-10T04:00:00Z",
            ohlc = listOf(
                listOf(100.0, 102.0, 99.0, 101.0),
                listOf(101.0, 115.0, 101.0, 112.0),
                listOf(112.0, 112.0, 75.0, 78.0)
            )
        )
        val sig = makeSignal(1L, "Index Options", "NIFTY 25000 CE", "BUY", 100.0, 80.0, listOf(120.0, 140.0), candles, lotSize = 75.0)

        val baseline = StrategyPlaygroundEngine.simulateSignal(
            sig,
            PlaygroundRuleConfig(applyFriction = false)
        )
        assertEquals("loss", baseline.outcome)
        assertEquals(-1500.0, baseline.netPnl, 1e-4)

        val withPullback = StrategyPlaygroundEngine.simulateSignal(
            sig,
            PlaygroundRuleConfig(
                pullbackExitEnabled = true,
                pullbackArmMode = "points",
                pullbackArmValue = 10.0,
                pullbackBufferValue = 0.0,
                applyFriction = false
            )
        )
        assertEquals("breakeven", withPullback.outcome)
        assertEquals(1, withPullback.breakevenExitCount)
        assertTrue("Should detect avoided original SL hit", withPullback.avoidedSl)
        assertEquals(0.0, withPullback.grossPnl, 1e-4)
        assertTrue("Pullback rule saves 1500 INR vs baseline SL", withPullback.netPnl > baseline.netPnl)
    }

    @Test
    fun `no-SL touch re-entry rule triggers second cycle up to K and scores winning re-entry`() {
        // BUY @ 100, SL = 80, TP1 = 125
        // Bar 0: Entry at 100
        // Bar 1: Moves +12 pts (112) — arms pullback exit & re-entry (arm = +10 pts)
        // Bar 2: Pulls back to 99 (triggers BE exit at 100; SL=80 NEVER touched!)
        // Bar 3: Re-touches 100 (Cycle 2 re-entry!) and rallies to 128 -> TP1 hit!
        val candles = makeCandles(
            startIso = "2026-12-10T04:00:00Z",
            ohlc = listOf(
                listOf(100.0, 103.0, 99.5, 102.0),
                listOf(102.0, 112.0, 101.0, 110.0),
                listOf(110.0, 110.0, 98.0, 99.0),
                listOf(99.0, 128.0, 99.0, 126.0)
            )
        )
        val sig = makeSignal(2L, "Index Options", "NIFTY 25000 CE", "BUY", 100.0, 80.0, listOf(125.0), candles, lotSize = 50.0)

        val res = StrategyPlaygroundEngine.simulateSignal(
            sig,
            PlaygroundRuleConfig(
                pullbackExitEnabled = true,
                pullbackArmMode = "points",
                pullbackArmValue = 10.0,
                reentryEnabled = true,
                reentryArmMode = "points",
                reentryArmValue = 10.0,
                reentryMaxCount = 2,
                applyFriction = false
            )
        )
        assertEquals("win", res.outcome)
        assertEquals(1, res.reentryTrades)
        assertEquals(1, res.reentryWins)
        assertEquals(1250.0, res.grossPnl, 1e-4)
        assertEquals(1250.0, res.netPnl, 1e-4)
    }

    @Test
    fun `same-candle tie-breaker honors pessimistic SL-first vs optimistic TP-first and partial splits`() {
        // BUY @ 100, SL = 90, TP1 = 110
        // Bar 0: entry at 100
        // Bar 1: volatile bar hitting BOTH high=112 (TP1) and low=88 (SL) inside the same 1m candle
        val candles = makeCandles(
            startIso = "2026-12-10T04:00:00Z",
            ohlc = listOf(
                listOf(100.0, 101.0, 99.5, 100.5),
                listOf(100.5, 112.0, 88.0, 95.0)
            )
        )
        val sig = makeSignal(3L, "Crypto", "BTCUSDT", "BUY", 100.0, 90.0, listOf(110.0), candles, lotSize = 1.0)

        val pessimistic = StrategyPlaygroundEngine.simulateSignal(
            sig,
            PlaygroundRuleConfig(tieBreaker = "pessimistic", applyFriction = false)
        )
        assertEquals("loss", pessimistic.outcome)
        assertEquals(-10.0, pessimistic.netPnl, 1e-4)

        val optimistic = StrategyPlaygroundEngine.simulateSignal(
            sig,
            PlaygroundRuleConfig(tieBreaker = "optimistic", applyFriction = false)
        )
        assertEquals("win", optimistic.outcome)
        assertEquals(10.0, optimistic.netPnl, 1e-4)

        // Partial booking 50% TP1 (110) + 50% TP2 (120) with Move SL to Entry after TP1
        val partialCandles = makeCandles(
            startIso = "2026-12-10T04:00:00Z",
            ohlc = listOf(
                listOf(100.0, 101.0, 99.5, 100.5),
                listOf(100.5, 111.0, 100.0, 110.0), // TP1 hit -> 50% booked at +10, SL moved to 100
                listOf(110.0, 111.0, 99.0, 99.5)    // Remaining 50% stopped at BE (100) -> +0
            )
        )
        val partialSig = makeSignal(4L, "Crypto", "BTCUSDT", "BUY", 100.0, 90.0, listOf(110.0, 120.0), partialCandles, lotSize = 1.0)
        val partialRes = StrategyPlaygroundEngine.simulateSignal(
            partialSig,
            PlaygroundRuleConfig(
                moveSlToEntryAfterTp1 = true,
                tp1SplitPct = 50.0,
                tp2SplitPct = 50.0,
                tp3SplitPct = 0.0,
                applyFriction = false
            )
        )
        assertEquals(5.0, partialRes.netPnl, 1e-4) // 0.5 * 10 + 0.5 * 0 = +5.0
    }

    @Test
    fun `reverse trading simulator and statistical SL TP recommender compute empirical optimal levels`() {
        // 6 historical BUY signals that consistently hit TP1=110 then fade sharply down to 85 (mean reversion!)
        val signals = (1..6).map { idx ->
            val candles = makeCandles(
                startIso = "2026-12-10T04:0${idx}:00Z",
                ohlc = listOf(
                    listOf(100.0, 102.0, 99.0, 101.0),          // Entry @ 100
                    listOf(101.0, 111.0, 100.5, 110.0),         // TP1 @ 110 hit -> Reverse SELL trigger!
                    listOf(110.0, 114.0 + (idx % 3), 104.0, 105.0), // Slight adverse noise (+4..+6 pts)
                    listOf(105.0, 105.0, 82.0 - idx, 84.0)      // Sharp fade (-26..-30 pts favorable for SELL!)
                )
            )
            makeSignal(idx.toLong(), "Index Options", "NIFTY 25000 CE", "BUY", 100.0, 80.0, listOf(110.0, 125.0), candles, lotSize = 75.0)
        }

        val reverseRules = PlaygroundRuleConfig(
            mode = "reverse",
            reverseTrigger = "tp1",
            applyFriction = true
        )
        val rec = StrategyPlaygroundEngine.recommendOptimalSlTp(signals, reverseRules)
        assertEquals("reverse", rec.mode)
        assertEquals("tp1", rec.trigger)
        assertEquals(6, rec.sampleSize)
        assertEquals("points", rec.unit)
        assertTrue("Ideal SL should be > 0", rec.idealSl > 0.0)
        assertTrue("Ideal TP1 should be > Ideal SL for strong fade", rec.idealTp1 > rec.idealSl)
        assertTrue("Ideal TP2 >= TP1", rec.idealTp2 >= rec.idealTp1)
        assertTrue("Ideal TP3 >= TP2", rec.idealTp3 >= rec.idealTp2)
        assertTrue("Empirical expected win rate should be high (> 50%)", rec.expectedWinRatePct >= 50.0)
        assertTrue("Empirical expectancy should be positive", rec.expectedNetExpectancy > 0.0)
    }

    @Test
    fun `end to end LAN API serves filters simulation excursion cache rebuild and presets CRUD`(): Unit = runBlocking {
        val baseUrl = "http://127.0.0.1:$port"

        // Authenticate via LAN pairing
        val bearer = authManager.currentBearerToken()
        val pairResp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/auth/pair")
                .header("X-Requested-With", "SignalAnalyzer")
                .post("""{"token":"$bearer"}""".toRequestBody(jsonMedia))
                .build()
        ).execute()
        assertEquals(200, pairResp.code)
        val sessionToken = JSONObject(pairResp.body!!.string()).getString("session_token")
        pairResp.close()

        // Verify /playground.js static asset route
        val jsResp = client.newCall(Request.Builder().url("$baseUrl/playground.js").get().build()).execute()
        assertEquals(200, jsResp.code)
        assertTrue(jsResp.body!!.string().contains("playground.js"))
        jsResp.close()

        // Import 2 Crypto signals via API & store corresponding 1-minute candles in local DB
        val sig1Time = "2026-12-10T05:00:00Z"
        val sig2Time = "2026-12-10T06:00:00Z"
        for ((idx, pair) in listOf(
            Pair(sig1Time, "#BTC/USDT LONG\nEntry: 65000\nTP: 65500, 66000\nSL: 64700"),
            Pair(sig2Time, "#ETH/USDT LONG\nEntry: 3200\nTP: 3260, 3320\nSL: 3160")
        ).withIndex()) {
            val importBody = JSONObject().apply {
                put("Received At", pair.first)
                put("Notification Time", pair.first)
                put("Source App", "Telegram")
                put("Package", "org.telegram.messenger")
                put("Channel", "QuantLabChannel")
                put("Category", "Crypto")
                put("Title", "Signal $idx")
                put("Message", pair.second)
                put("Notification ID", "pg-notif-$idx")
                put("Delivery ID", "pg-del-$idx")
            }
            val resp = client.newCall(
                Request.Builder()
                    .url("$baseUrl/api/v1/import")
                    .header("Authorization", "Bearer $sessionToken")
                    .header("X-Requested-With", "SignalAnalyzer")
                    .post(importBody.toString().toRequestBody(jsonMedia))
                    .build()
            ).execute()
            assertEquals(200, resp.code)
            resp.close()
        }

        // Seed 1m candles for BTCUSDT (hits TP1 then reverses to Entry) — leave ETHUSDT missing candles to verify coverage stats
        val btcCandles = makeCandles(
            startIso = sig1Time,
            provider = "binance",
            symbol = "BTCUSDT",
            ohlc = listOf(
                listOf(65000.0, 65100.0, 64950.0, 65050.0),
                listOf(65050.0, 65550.0, 65020.0, 65500.0),
                listOf(65500.0, 65520.0, 64650.0, 64700.0)
            )
        )
        repository.verificationService.storeCandles(btcCandles, nowInstant = Instant.parse("2026-12-10T07:00:00Z"))

        // 1. GET /api/v1/playground/filters
        val filtersResp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/playground/filters")
                .header("Authorization", "Bearer $sessionToken")
                .get().build()
        ).execute()
        assertEquals(200, filtersResp.code)
        val filtersJson = JSONObject(filtersResp.body!!.string())
        filtersResp.close()
        assertEquals(2, filtersJson.getInt("total_signals"))
        assertEquals(1, filtersJson.getInt("signals_with_candles"))
        assertEquals(1, filtersJson.getInt("signals_missing_candles"))
        assertTrue(filtersJson.getJSONArray("channels").toString().contains("QuantLabChannel"))
        assertNotNull(filtersJson.optJSONObject("default_friction_profiles"))

        // 2. POST /api/v1/playground/simulate
        val simPayload = JSONObject().apply {
            put("filters", JSONObject().apply { put("category", "Crypto") })
            put("rules", PlaygroundRuleConfig(
                mode = "normal",
                pullbackExitEnabled = true,
                pullbackArmMode = "tp1",
                applyFriction = true
            ).toJson())
        }
        val simResp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/playground/simulate")
                .header("Authorization", "Bearer $sessionToken")
                .header("X-Requested-With", "SignalAnalyzer")
                .post(simPayload.toString().toRequestBody(jsonMedia))
                .build()
        ).execute()
        assertEquals(200, simResp.code)
        val simJson = JSONObject(simResp.body!!.string())
        simResp.close()
        assertEquals(2, simJson.getInt("matched_signals_total"))
        assertEquals(1, simJson.getInt("signals_with_candles"))
        assertEquals(1, simJson.getInt("signals_missing_candles"))
        assertEquals("1m_candle", simJson.getString("feed_mode"))
        assertEquals(1, simJson.getJSONObject("baseline").getInt("triggered_signals"))
        assertEquals(1, simJson.getJSONObject("simulated").getInt("triggered_signals"))
        assertEquals(1, simJson.getJSONObject("excursions").getInt("tp1_hit_count"))
        assertEquals(1, simJson.getJSONObject("excursions").getInt("tp1_rev_to_entry_count"))
        assertTrue(simJson.getJSONArray("equity_curve").length() == 1)
        assertTrue(simJson.getJSONArray("trades").length() == 1)

        // Verify signal_excursion_cache row persisted in SQLite
        val cachedRows = db.playgroundDao().getAllExcursions()
        assertEquals(2, cachedRows.size)
        val btcCache = cachedRows.first { it.symbol == "BTCUSDT" }
        assertEquals(3, btcCache.candleCount)
        assertTrue(btcCache.compactBarsBlob.isNotEmpty())

        // 3. POST /api/v1/playground/cache/rebuild
        val rebuildResp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/playground/cache/rebuild")
                .header("Authorization", "Bearer $sessionToken")
                .header("X-Requested-With", "SignalAnalyzer")
                .post("{}".toRequestBody(jsonMedia))
                .build()
        ).execute()
        assertEquals(200, rebuildResp.code)
        val rebuildJson = JSONObject(rebuildResp.body!!.string())
        rebuildResp.close()
        assertEquals(2, rebuildJson.getInt("rebuilt"))

        // 4. Presets CRUD: POST -> GET -> DELETE
        val createPresetBody = JSONObject().apply {
            put("name", "Crypto Pullback Guard")
            put("scope_type", "category")
            put("scope_value", "Crypto")
            put("rules", PlaygroundRuleConfig(pullbackExitEnabled = true, pullbackArmMode = "tp1").toJson())
            put("summary", JSONObject().apply {
                put("win_rate_pct", 72.5)
                put("profit_factor", 2.15)
                put("net_pnl", 1250.0)
                put("sample_size", 1)
            })
        }
        val postPresetResp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/playground/presets")
                .header("Authorization", "Bearer $sessionToken")
                .header("X-Requested-With", "SignalAnalyzer")
                .post(createPresetBody.toString().toRequestBody(jsonMedia))
                .build()
        ).execute()
        assertEquals(200, postPresetResp.code)
        val postPresetEnvelope = JSONObject(postPresetResp.body!!.string())
        postPresetResp.close()
        assertTrue(postPresetEnvelope.getBoolean("ok"))
        val savedPreset = postPresetEnvelope.getJSONObject("preset")
        val presetId = savedPreset.getLong("id")
        assertTrue(presetId > 0L)
        assertEquals("Crypto Pullback Guard", savedPreset.getString("name"))

        val listPresetsResp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/playground/presets")
                .header("Authorization", "Bearer $sessionToken")
                .get().build()
        ).execute()
        assertEquals(200, listPresetsResp.code)
        val presetsArr = JSONObject(listPresetsResp.body!!.string()).getJSONArray("items")
        listPresetsResp.close()
        assertEquals(1, presetsArr.length())
        assertEquals("Crypto Pullback Guard", presetsArr.getJSONObject(0).getString("name"))

        val delPresetResp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/playground/presets/$presetId")
                .header("Authorization", "Bearer $sessionToken")
                .header("X-Requested-With", "SignalAnalyzer")
                .delete().build()
        ).execute()
        assertEquals(200, delPresetResp.code)
        delPresetResp.close()

        val listAfterDel = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/playground/presets")
                .header("Authorization", "Bearer $sessionToken")
                .get().build()
        ).execute()
        assertEquals(200, listAfterDel.code)
        assertEquals(0, JSONObject(listAfterDel.body!!.string()).getJSONArray("items").length())
        listAfterDel.close()
    }
}
