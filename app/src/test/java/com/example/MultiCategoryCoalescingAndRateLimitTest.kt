package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.InMemorySecretStore
import com.example.data.provider.GoogleSheetsSyncClient
import com.example.data.provider.MarketDataProviders
import com.example.data.provider.ProviderError
import com.example.data.provider.ProviderErrorClassifier
import com.example.data.repository.EventBus
import com.example.data.repository.ProviderFailoverManager
import com.example.data.repository.ProviderRateLimiter
import com.example.data.repository.SignalIngestionService
import com.example.data.repository.SignalRepository
import com.example.data.repository.VerificationService
import com.example.domain.model.Candle
import com.example.domain.model.SourceNotificationRow
import com.example.domain.verification.SignalLifecyclePolicy
import com.example.util.TimeUtils
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MultiCategoryCoalescingAndRateLimitTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var secretStore: InMemorySecretStore
    private lateinit var eventBus: EventBus
    private lateinit var ingestion: SignalIngestionService
    private lateinit var failover: ProviderFailoverManager
    private lateinit var rateLimiter: ProviderRateLimiter
    private lateinit var verificationService: VerificationService
    private lateinit var repo: SignalRepository

    private var fakeClockMs = 1_700_000_000_000L
    private val recordedWaits = mutableListOf<Long>()

    private val binanceCalls = mutableListOf<Triple<String, Instant, Instant>>()
    private val twelveDataCalls = mutableListOf<Triple<String, Instant?, Instant?>>()
    private val angelCandleCalls = mutableListOf<Triple<String, String, Pair<String, String>>>()
    private val angelSearchCalls = mutableListOf<Pair<String, String>>()
    private var angelMasterDownloads = 0

    private var binanceHandler: (String, Instant, Instant) -> List<Candle> = { _, _, _ -> emptyList() }
    private var twelveDataHandler: (String, Instant?, Instant?) -> Pair<List<Candle>, Double> = { _, _, _ -> emptyList<Candle>() to 0.0 }
    private var angelCandleHandler: (String, String, String, String) -> List<Candle> = { _, _, _, _ -> emptyList() }
    private var angelSearchHandler: (String, String) -> List<JSONObject> = { _, _ -> emptyList() }

    private val fakeProviders = object : MarketDataProviders {
        override suspend fun fetchBinanceCandles(
            symbol: String,
            interval: String,
            start: Instant,
            end: Instant,
            config: Map<String, Any?>
        ): List<Candle> {
            binanceCalls += Triple(symbol, start, end)
            return binanceHandler(symbol, start, end)
        }

        override suspend fun fetchTwelveDataCandles(
            symbol: String,
            interval: String,
            start: Instant?,
            end: Instant?,
            config: Map<String, Any?>,
            apiKey: String
        ): Pair<List<Candle>, Double> {
            twelveDataCalls += Triple(symbol, start, end)
            return twelveDataHandler(symbol, start, end)
        }

        override suspend fun authenticateAngelOne(secrets: Map<String, String>, forceRefresh: Boolean): Pair<String, String> {
            return "fake_jwt" to TimeUtils.utcNowIso()
        }

        override suspend fun searchAngelScrip(
            jwtToken: String,
            apiKey: String,
            exchange: String,
            searchSymbol: String
        ): List<JSONObject> {
            angelSearchCalls += exchange to searchSymbol
            return angelSearchHandler(exchange, searchSymbol)
        }

        override suspend fun fetchAngelCandles(
            jwtToken: String,
            apiKey: String,
            exchange: String,
            symbolToken: String,
            interval: String,
            startIstFormatted: String,
            endIstFormatted: String
        ): List<Candle> {
            angelCandleCalls += Triple(exchange, symbolToken, startIstFormatted to endIstFormatted)
            return angelCandleHandler(exchange, symbolToken, startIstFormatted, endIstFormatted)
        }

        override suspend fun downloadAngelScripMaster(): JSONArray {
            angelMasterDownloads++
            return JSONArray()
        }
    }

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.initializeDefaults()
        secretStore = InMemorySecretStore()
        secretStore.putProviderSecrets(
            "angel_one",
            mapOf(
                "api_key" to "test_angel_key",
                "client_id" to "C12345",
                "password" to "1234",
                "totp_secret" to "JBSWY3DPEHPK3PXP"
            )
        )
        secretStore.putProviderSecrets(
            "twelve_data",
            mapOf("api_key" to "test_td_key")
        )
        eventBus = EventBus()
        ingestion = SignalIngestionService(db, eventBus)
        failover = ProviderFailoverManager()
        fakeClockMs = 1_700_000_000_000L
        recordedWaits.clear()
        rateLimiter = ProviderRateLimiter(
            clockMs = { fakeClockMs },
            sleeper = { ms ->
                recordedWaits += ms
                fakeClockMs += ms
            }
        )
        verificationService = VerificationService(
            db = db,
            secretStore = secretStore,
            providers = fakeProviders,
            eventBus = eventBus,
            failover = failover,
            rateLimiter = rateLimiter
        )
        repo = SignalRepository(
            context = context,
            db = db,
            secretStore = secretStore,
            providers = fakeProviders,
            ingestionService = ingestion,
            verificationService = verificationService,
            syncClient = GoogleSheetsSyncClient(db, secretStore, ingestion, eventBus),
            eventBus = eventBus
        )
        binanceCalls.clear()
        twelveDataCalls.clear()
        angelCandleCalls.clear()
        angelSearchCalls.clear()
        angelMasterDownloads = 0
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `Angel One HTTP 403 rate-limit classification and progressive backoff escalate and reset on success`() {
        // Non-auth HTTP 403 and Angel One rate phrases classify as rate_limited
        assertEquals(
            "rate_limited",
            ProviderErrorClassifier.classify(403, "Access denied because of exceeding access rate")
        )
        assertEquals(
            "rate_limited",
            ProviderErrorClassifier.classify(403, "", isAuthEndpoint = false)
        )
        assertEquals(
            "rate_limited",
            ProviderErrorClassifier.classify(200, """{"errorcode":"AB1004","message":"Something went wrong"}""")
        )
        // Login endpoint 403 and explicit 401/AG8001 stay auth_error
        assertEquals(
            "auth_error",
            ProviderErrorClassifier.classify(403, "Invalid API key", isAuthEndpoint = true)
        )
        assertEquals(
            "auth_error",
            ProviderErrorClassifier.classify(401, "AG8001 Invalid Token")
        )

        // Progressive backoff for Angel One rate_limited: 60s -> 3m -> 10m -> 15m
        var now = Instant.parse("2026-11-27T06:00:00Z")
        val fm = ProviderFailoverManager(clock = { now })
        val angelSecrets = mapOf(
            "api_key" to "k",
            "client_id" to "c",
            "password" to "p",
            "totp_secret" to "t"
        )

        fm.recordSlotFailure("angel_one", "primary", "rate_limited", 403, "Access denied because of exceeding access rate")
        assertEquals(now.plusSeconds(60), fm.getProviderCooldownExpiry("angel_one", angelSecrets))

        now = now.plusSeconds(61)
        assertFalse(fm.isSlotCooledDown("angel_one", "primary"))
        fm.recordSlotFailure("angel_one", "primary", "rate_limited", 403, "exceeding access rate")
        assertEquals(now.plus(Duration.ofMinutes(3)), fm.getProviderCooldownExpiry("angel_one", angelSecrets))

        now = now.plus(Duration.ofMinutes(4))
        fm.recordSlotFailure("angel_one", "primary", "rate_limited", 403, "exceeding access rate")
        assertEquals(now.plus(Duration.ofMinutes(10)), fm.getProviderCooldownExpiry("angel_one", angelSecrets))

        now = now.plus(Duration.ofMinutes(11))
        fm.recordSlotFailure("angel_one", "primary", "rate_limited", 403, "exceeding access rate")
        assertEquals(now.plus(Duration.ofMinutes(15)), fm.getProviderCooldownExpiry("angel_one", angelSecrets))

        // Strike count resets back to 60s after a successful call
        fm.recordSlotSuccess("angel_one", "primary")
        fm.recordSlotFailure("angel_one", "primary", "rate_limited", 403, "exceeding access rate")
        assertEquals(now.plusSeconds(60), fm.getProviderCooldownExpiry("angel_one", angelSecrets))
    }

    @Test
    fun `processSignalsBatch coalesces duplicate contracts across all 5 categories into 1 fetch per contract`() = runBlocking {
        val now = Instant.now()
        val nowIso = now.toString()
        val market = db.marketDao()

        // Seed 3 Angel One instruments: Index Option (NFO), Stock Option (NFO), and MCX future
        market.upsertInstrument(
            symbol = "NIFTY",
            tradingSymbol = "NIFTY03DEC2624500CE",
            token = "51001",
            exchange = "NFO",
            instType = "OPTIDX",
            expiry = "03DEC2026",
            strike = 2450000.0,
            lotSize = 75.0,
            tickSize = 0.05,
            rawJson = """{"name":"NIFTY","token":"51001"}""",
            updatedAt = nowIso
        )
        market.upsertInstrument(
            symbol = "RELIANCE",
            tradingSymbol = "RELIANCE31DEC261300CE",
            token = "52002",
            exchange = "NFO",
            instType = "OPTSTK",
            expiry = "31DEC2026",
            strike = 130000.0,
            lotSize = 500.0,
            tickSize = 0.05,
            rawJson = """{"name":"RELIANCE","token":"52002"}""",
            updatedAt = nowIso
        )
        market.upsertInstrument(
            symbol = "CRUDEOIL",
            tradingSymbol = "CRUDEOIL18DEC26FUT",
            token = "53003",
            exchange = "MCX",
            instType = "FUTCOM",
            expiry = "18DEC2026",
            strike = 0.0,
            lotSize = 100.0,
            tickSize = 1.0,
            rawJson = """{"name":"CRUDEOIL","token":"53003"}""",
            updatedAt = nowIso
        )

        val tOlder = TimeUtils.truncateToMinute(now.minus(Duration.ofMinutes(40)))
        val tNewer = TimeUtils.truncateToMinute(now.minus(Duration.ofMinutes(20)))

        suspend fun ingestSig(id: String, ch: String, cat: String, msg: String, ts: Instant): Long {
            val (sid, _) = ingestion.ingest(
                SourceNotificationRow(
                    receivedAt = ts.toString(),
                    notificationTime = ts.toString(),
                    channel = ch,
                    category = cat,
                    message = msg,
                    notificationId = id
                )
            )
            assertNotNull("Failed to ingest $id", sid)
            return sid!!
        }

        // 2 signals per category (10 total) with staggered start times and distinct channels
        val ids = listOf(
            // Index Options
            ingestSig("idx-1", "IdxChA", "Index Options", "BUY NIFTY 24500 CE @ 120 SL 100 TGT 150", tOlder),
            ingestSig("idx-2", "IdxChB", "Index Options", "BUY NIFTY 24500 CE @ 122 SL 102 TGT 152", tNewer),
            // Stock Options
            ingestSig("stk-1", "StkChA", "Stock Options", "BUY RELIANCE 1300 CE @ 40 SL 30 TGT 55", tOlder),
            ingestSig("stk-2", "StkChB", "Stock Options", "BUY RELIANCE 1300 CE @ 42 SL 32 TGT 58", tNewer),
            // MCX
            ingestSig("mcx-1", "McxChA", "MCX", "BUY CRUDEOIL @ 6000 SL 5950 TGT 6100", tOlder),
            ingestSig("mcx-2", "McxChB", "MCX", "BUY CRUDEOIL @ 6010 SL 5960 TGT 6110", tNewer),
            // Forex
            ingestSig("fx-1", "FxChA", "Forex", "BUY XAUUSD @ 2650 SL 2640 TP 2670", tOlder),
            ingestSig("fx-2", "FxChB", "Forex", "BUY XAUUSD @ 2652 SL 2642 TP 2672", tNewer),
            // Crypto
            ingestSig("cry-1", "CryChA", "Crypto", "#BTC/USDT LONG\nEntry: 90000\nTP: 92000\nSL: 89000", tOlder),
            ingestSig("cry-2", "CryChB", "Crypto", "#BTC/USDT LONG\nEntry: 90100\nTP: 92100\nSL: 89100", tNewer)
        )

        fun buildSeries(
            provider: String,
            sym: String,
            ex: String,
            interval: String,
            entryLow: Double,
            entryHigh: Double,
            targetHigh: Double
        ): List<Candle> {
            return (0..38).map { m ->
                val ts = tOlder.plus(Duration.ofMinutes(m.toLong())).toString()
                if (m <= 22) {
                    Candle(provider, sym, ex, interval, ts, entryLow, entryHigh, entryLow, entryHigh, 100.0)
                } else {
                    Candle(provider, sym, ex, interval, ts, entryHigh, targetHigh, entryHigh, targetHigh, 100.0)
                }
            }
        }

        angelCandleHandler = { ex, token, _, _ ->
            when (token) {
                "51001" -> buildSeries("angel_one", token, ex, "ONE_MINUTE", 119.0, 123.0, 160.0)
                "52002" -> buildSeries("angel_one", token, ex, "ONE_MINUTE", 39.0, 43.0, 62.0)
                "53003" -> buildSeries("angel_one", token, ex, "ONE_MINUTE", 5995.0, 6015.0, 6120.0)
                else -> emptyList()
            }
        }
        twelveDataHandler = { _, _, _ ->
            buildSeries("twelve_data", "XAU/USD", "FOREX", "1min", 2649.0, 2653.0, 2680.0) to 1.0
        }
        binanceHandler = { sym, _, _ ->
            buildSeries("binance", sym, "USD-M", "1m", 89950.0, 90150.0, 92200.0)
        }

        // Pass in shuffled/reverse order to also verify chronological sorting & deduplicated fetching
        val outputs = verificationService.processSignalsBatch(ids.reversed(), runType = "manual")
        assertEquals(10, outputs.size)

        // Exactly 1 fetch per unique contract/symbol across all 5 categories!
        assertEquals(1, angelCandleCalls.count { it.second == "51001" })
        assertEquals(1, angelCandleCalls.count { it.second == "52002" })
        assertEquals(1, angelCandleCalls.count { it.second == "53003" })
        assertEquals(3, angelCandleCalls.size)
        assertEquals(1, twelveDataCalls.size)
        assertEquals(1, binanceCalls.size)

        // All 10 signals evaluated cleanly from the shared cached candles
        assertTrue(
            "Expected all 10 signals to hit target/active, got: ${outputs.map { it.status }}",
            outputs.all { it.status == "target_hit" || it.status == "active" }
        )

        // Angel One historical pacing (400ms) was enforced between consecutive Angel One calls
        assertTrue(
            "Expected 400ms Angel One pacing wait in $recordedWaits",
            recordedWaits.any { it == ProviderRateLimiter.ANGEL_HISTORICAL_SPACING_MS }
        )
    }

    @Test
    fun `live searchScrip enforces 1100ms pacing and logs calls in api_request_log`() = runBlocking {
        val t0 = Instant.now().minus(Duration.ofMinutes(15))
        // Seed two unmapped Stock Options to trigger two searchScrip queries
        val (sig1, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = t0.toString(),
                notificationTime = t0.toString(),
                channel = "OptCh1",
                category = "Stock Options",
                message = "BUY TCS 4200 CE @ 50 SL 40 TGT 70",
                notificationId = "search-1"
            )
        )
        val (sig2, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = t0.toString(),
                notificationTime = t0.toString(),
                channel = "OptCh2",
                category = "Stock Options",
                message = "BUY INFY 1900 CE @ 30 SL 20 TGT 45",
                notificationId = "search-2"
            )
        )

        angelSearchHandler = { ex, query ->
            val sym = if ("TCS" in query) "TCS31DEC264200CE" else "INFY31DEC261900CE"
            val tok = if ("TCS" in query) "70001" else "70002"
            listOf(
                JSONObject()
                    .put("exchange", ex)
                    .put("tradingsymbol", sym)
                    .put("symboltoken", tok)
            )
        }

        val r1 = verificationService.resolveSignalProvider(db.coreDao().getSignalJoinedById(sig1!!)!!, allowNetworkResolution = true)
        val r2 = verificationService.resolveSignalProvider(db.coreDao().getSignalJoinedById(sig2!!)!!, allowNetworkResolution = true)

        assertEquals("angel_one" to "NFO:70001", r1)
        assertEquals("angel_one" to "NFO:70002", r2)
        assertEquals(2, angelSearchCalls.size)
        assertTrue(
            "Expected 1100ms searchScrip pacing wait in $recordedWaits",
            recordedWaits.any { it == ProviderRateLimiter.ANGEL_SEARCH_SPACING_MS }
        )

        val logs = db.marketDao().getApiLogsSince("2000-01-01T00:00:00Z", 50)
        val searchLogs = logs.filter { it.provider == "angel_one" && it.endpoint == "/order/v1/searchScrip" }
        assertEquals(2, searchLogs.size)
        assertTrue(searchLogs.all { it.status == "success" })
    }

    @Test
    fun `opening chart for unmapped Angel One signal makes zero network resolution or candle API calls`() = runBlocking {
        val t0 = Instant.now().minus(Duration.ofMinutes(20))
        val (sigId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = t0.toString(),
                notificationTime = t0.toString(),
                channel = "IdxChart",
                category = "Index Options",
                message = "BUY BANKNIFTY 52000 PE @ 200 SL 150 TGT 280",
                notificationId = "chart-unmapped-1"
            )
        )
        assertNotNull(sigId)

        val chart = repo.getSignalChart(sigId!!)
        assertNotNull(chart)
        assertEquals(0, angelSearchCalls.size)
        assertEquals(0, angelMasterDownloads)
        assertEquals(0, angelCandleCalls.size)
    }

    @Test
    fun `cooled-down Angel One provider does not starve Crypto and Forex and still evaluates cached Angel One bars`() = runBlocking {
        val now = Instant.now()
        val nowIso = now.toString()
        val t0 = TimeUtils.truncateToMinute(now.minus(Duration.ofMinutes(45)))

        // Seed mapped Angel One option instrument
        db.marketDao().upsertInstrument(
            symbol = "NIFTY",
            tradingSymbol = "NIFTY03DEC2624600CE",
            token = "61001",
            exchange = "NFO",
            instType = "OPTIDX",
            expiry = "03DEC2026",
            strike = 2460000.0,
            lotSize = 75.0,
            tickSize = 0.05,
            rawJson = """{"name":"NIFTY","token":"61001"}""",
            updatedAt = nowIso
        )
        // Seed a second Angel One option instrument that has NO cached candles
        db.marketDao().upsertInstrument(
            symbol = "NIFTY",
            tradingSymbol = "NIFTY03DEC2624700CE",
            token = "61002",
            exchange = "NFO",
            instType = "OPTIDX",
            expiry = "03DEC2026",
            strike = 2470000.0,
            lotSize = 75.0,
            tickSize = 0.05,
            rawJson = """{"name":"NIFTY","token":"61002"}""",
            updatedAt = nowIso
        )

        // Put Angel One primary account into active 403 rate_limited cooldown (2 strikes -> 3m; 4 strikes -> 15m; let's do 3 strikes -> 10m)
        failover.recordSlotFailure("angel_one", "primary", "rate_limited", 403, "Access denied because of exceeding access rate")
        failover.recordSlotFailure("angel_one", "primary", "rate_limited", 403, "Access denied because of exceeding access rate")
        failover.recordSlotFailure("angel_one", "primary", "rate_limited", 403, "Access denied because of exceeding access rate")

        // Create 1 Angel One signal with cached candles that already hit TP1 (single target -> completes schedule)
        val (cachedAngelId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = t0.toString(),
                notificationTime = t0.toString(),
                channel = "AngelCachedCh",
                category = "Index Options",
                message = "BUY NIFTY 24600 CE @ 100 SL 80 TGT 130",
                notificationId = "angel-cached-1"
            )
        )
        verificationService.storeCandles(
            listOf(
                Candle("angel_one", "61001", "NFO", "ONE_MINUTE", t0.plusSeconds(60).toString(), 99.0, 102.0, 98.0, 101.0, 50.0),
                Candle("angel_one", "61001", "NFO", "ONE_MINUTE", t0.plusSeconds(120).toString(), 101.0, 135.0, 100.0, 132.0, 80.0)
            ),
            nowInstant = now
        )

        // Create 27 more uncached Angel One signals older than Crypto/Forex so a naive LIMIT 25 queue would starve Crypto/Forex
        val uncachedAngelIds = mutableListOf<Long>()
        for (i in 1..27) {
            val ts = t0.plusSeconds((i * 10).toLong())
            val (sid, _) = ingestion.ingest(
                SourceNotificationRow(
                    receivedAt = ts.toString(),
                    notificationTime = ts.toString(),
                    channel = "AngelUncachedCh$i",
                    category = "Index Options",
                    message = "BUY NIFTY 24700 CE @ 90 SL 70 TGT 120",
                    notificationId = "angel-uncached-$i"
                )
            )
            uncachedAngelIds += sid!!
        }

        // Create 1 newer Crypto signal and 1 newer Forex signal
        val tRecent = TimeUtils.truncateToMinute(now.minus(Duration.ofMinutes(20)))
        val (cryptoId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = tRecent.toString(),
                notificationTime = tRecent.toString(),
                channel = "CryptoHealthy",
                category = "Crypto",
                message = "#ETH/USDT LONG\nEntry: 3200\nTP: 3300\nSL: 3150",
                notificationId = "crypto-healthy-1"
            )
        )
        val (forexId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = tRecent.toString(),
                notificationTime = tRecent.toString(),
                channel = "ForexHealthy",
                category = "Forex",
                message = "BUY EURUSD @ 1.0800 SL 1.0750 TP 1.0880",
                notificationId = "forex-healthy-1"
            )
        )

        // Make all schedules due immediately
        val pastDue = now.minusSeconds(60).toString()
        val allIds = listOf(cachedAngelId!!, cryptoId!!, forexId!!) + uncachedAngelIds
        for (sid in allIds) {
            val sched = db.verificationDao().getScheduleForSignal(sid)!!
            db.verificationDao().completeScheduleCycle(sched.id, "scheduled", nowIso, pastDue, "pending", nowIso)
        }

        binanceHandler = { sym, _, _ ->
            listOf(
                Candle("binance", sym, "USD-M", "1m", tRecent.plusSeconds(60).toString(), 3198.0, 3205.0, 3195.0, 3202.0, 10.0),
                Candle("binance", sym, "USD-M", "1m", tRecent.plusSeconds(120).toString(), 3202.0, 3310.0, 3200.0, 3305.0, 15.0)
            )
        }
        twelveDataHandler = { _, _, _ ->
            listOf(
                Candle("twelve_data", "EUR/USD", "FOREX", "1min", tRecent.plusSeconds(60).toString(), 1.0798, 1.0805, 1.0795, 1.0802, 0.0),
                Candle("twelve_data", "EUR/USD", "FOREX", "1min", tRecent.plusSeconds(120).toString(), 1.0802, 1.0890, 1.0800, 1.0885, 0.0)
            ) to 1.0
        }

        val processed = verificationService.runDueSchedules()
        assertTrue("Expected scheduler to process ready + cooled jobs, got $processed", processed >= 27)

        // Zero Angel One network calls were made during active cooldown
        assertEquals(0, angelCandleCalls.size)
        assertEquals(0, angelSearchCalls.size)

        // Unaffected Crypto and Forex signals were NOT starved and hit target!
        assertEquals(1, binanceCalls.size)
        assertEquals(1, twelveDataCalls.size)
        assertEquals("target_hit", db.coreDao().getSignalJoinedById(cryptoId)!!.verificationStatus)
        assertEquals("target_hit", db.coreDao().getSignalJoinedById(forexId)!!.verificationStatus)

        // Cached Angel One signal evaluated locally and completed its schedule from cached candles
        assertEquals("target_hit", db.coreDao().getSignalJoinedById(cachedAngelId)!!.verificationStatus)
        assertEquals("completed", db.verificationDao().getScheduleForSignal(cachedAngelId)!!.status)

        // Uncached Angel One signal's next retry is aligned after cooldown expiry and surfaces cooldown detail
        val firstUncachedId = uncachedAngelIds.first()
        val uncachedRow = db.coreDao().getSignalJoinedById(firstUncachedId)!!
        assertEquals("awaiting_market_data", uncachedRow.verificationStatus)
        val uncachedSched = db.verificationDao().getScheduleForSignal(firstUncachedId)!!
        val nextScheduled = TimeUtils.parseUtcInstant(uncachedSched.nextScheduledAt)!!
        val cdExpiry = failover.getProviderCooldownExpiry("angel_one", secretStore.getProviderSecrets("angel_one"))!!
        assertFalse(
            "Expected nextScheduled ($nextScheduled) to be at or after cooldown expiry ($cdExpiry)",
            nextScheduled.isBefore(cdExpiry)
        )

        // Status reason surfaced on SignalCard includes BOTH the cooldown reason and the next retry time
        val signals = repo.getSignals()
        val card = signals.first { it.row.id == firstUncachedId }
        assertTrue(
            "Expected rate_limited/cooldown detail in statusReason, got: ${card.statusReason}",
            card.statusReason.contains("cooldown", ignoreCase = true) || card.statusReason.contains("rate_limited", ignoreCase = true)
        )
        assertTrue(
            "Expected next retry time in statusReason, got: ${card.statusReason}",
            card.statusReason.contains("Next automatic retry", ignoreCase = true)
        )
    }

    @Test
    fun `segment-aware trading sessions distinguish NFO vs MCX evening hours and skip closed-market tail fetches`() {
        val ist = ZoneOffset.ofHoursMinutes(5, 30)
        // Friday 16:00 IST: NFO is closed (after 15:30), MCX is open (until 23:55)
        val fri1600Ist = ZonedDateTime.of(2026, 11, 27, 16, 0, 0, 0, ist).toInstant()
        assertFalse(verificationService.isWithinTradingSession("angel_one", fri1600Ist, "NFO"))
        assertTrue(verificationService.isWithinTradingSession("angel_one", fri1600Ist, "MCX"))

        // Friday 15:29 IST candle already covers NFO close when checked at Friday 18:00 IST or Saturday 11:00 IST
        val fri1529Ist = ZonedDateTime.of(2026, 11, 27, 15, 29, 0, 0, ist).toInstant()
        val fri1800Ist = ZonedDateTime.of(2026, 11, 27, 18, 0, 0, 0, ist).toInstant()
        val sat1100Ist = ZonedDateTime.of(2026, 11, 28, 11, 0, 0, 0, ist).toInstant()
        assertTrue(verificationService.isClosedMarketAlreadyCovered("angel_one", "NFO", fri1529Ist, fri1800Ist))
        assertTrue(verificationService.isClosedMarketAlreadyCovered("angel_one", "NFO", fri1529Ist, sat1100Ist))
        // At Friday 18:00 IST, MCX is still open so it is NOT closed-market covered
        assertFalse(verificationService.isClosedMarketAlreadyCovered("angel_one", "MCX", fri1529Ist, fri1800Ist))

        // Forex weekend check: Friday 20:59 UTC bar covers Saturday 12:00 UTC check
        val fri2059Utc = ZonedDateTime.of(2026, 11, 27, 20, 59, 0, 0, ZoneOffset.UTC).toInstant()
        val sat1200Utc = ZonedDateTime.of(2026, 11, 28, 12, 0, 0, 0, ZoneOffset.UTC).toInstant()
        assertTrue(verificationService.isClosedMarketAlreadyCovered("twelve_data", "FOREX", fri2059Utc, sat1200Utc))
    }

    @Test
    fun `Angel One shares single per-slot bucket across auth search historical and retries transient 429 before failover`(): Unit = runBlocking {
        assertEquals(550L, ProviderRateLimiter.ANGEL_HISTORICAL_SPACING_MS)

        secretStore.putProviderSecrets(
            "angel_one",
            mapOf(
                "api_key" to "primary_key",
                "client_id" to "P001",
                "password" to "1111",
                "totp_secret" to "JBSWY3DPEHPK3PXP",
                "backup_api_key" to "backup_key",
                "backup_client_id" to "B002",
                "backup_password" to "2222",
                "backup_totp_secret" to "JBSWY3DPEHPK3PXP"
            )
        )

        val retryBackoffs = mutableListOf<Long>()
        val callEvents = mutableListOf<String>()
        var candleAttempt = 0

        val testProviders = object : MarketDataProviders {
            override suspend fun fetchBinanceCandles(symbol: String, interval: String, start: Instant, end: Instant, config: Map<String, Any?>) = emptyList<Candle>()
            override suspend fun fetchTwelveDataCandles(symbol: String, interval: String, start: Instant?, end: Instant?, config: Map<String, Any?>, apiKey: String) = emptyList<Candle>() to 0.0
            override suspend fun downloadAngelScripMaster() = JSONArray()

            override suspend fun authenticateAngelOne(secrets: Map<String, String>, forceRefresh: Boolean): Pair<String, String> {
                callEvents += "auth:${secrets["api_key"]}"
                return "jwt_${secrets["api_key"]}" to TimeUtils.utcNowIso()
            }

            override suspend fun searchAngelScrip(jwtToken: String, apiKey: String, exchange: String, searchSymbol: String): List<JSONObject> {
                callEvents += "search:$apiKey"
                return listOf(JSONObject().put("exchange", exchange).put("tradingsymbol", "TCS31DEC264200CE").put("symboltoken", "71001"))
            }

            override suspend fun fetchAngelCandles(jwtToken: String, apiKey: String, exchange: String, symbolToken: String, interval: String, startIstFormatted: String, endIstFormatted: String): List<Candle> {
                candleAttempt++
                callEvents += "candle:$apiKey:$candleAttempt"
                // Attempt 1 hits transient 429 on primary; retry on same slot succeeds!
                if (candleAttempt == 1) {
                    throw ProviderError("HTTP 429 Too Many Requests", 429, "rate_limited", retryAfterMs = 250L)
                }
                return listOf(Candle("angel_one", symbolToken, exchange, interval, "2026-12-03T04:00:00Z", 10.0, 12.0, 9.0, 11.0, 100.0))
            }
        }

        val vs = VerificationService(
            db = db,
            secretStore = secretStore,
            providers = testProviders,
            eventBus = eventBus,
            failover = failover,
            rateLimiter = rateLimiter,
            rateLimitRetries = 1,
            rateLimitRetryBackoffMs = 200L,
            retrySleeper = { ms -> retryBackoffs += ms }
        )

        val t0 = Instant.now().minus(Duration.ofMinutes(20))
        val (sigId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = t0.toString(),
                notificationTime = t0.toString(),
                channel = "OptTest",
                category = "Stock Options",
                message = "BUY TCS 4200 CE @ 10 SL 5 TGT 15",
                notificationId = "unified-bucket-1"
            )
        )
        val joined = db.coreDao().getSignalJoinedById(sigId!!)!!
        val resolved = vs.resolveSignalProvider(joined, allowNetworkResolution = true)
        assertEquals("angel_one" to "NFO:71001", resolved)

        val (candles, usedSlot) = vs.fetchAngelCandlesWithFailover("NFO", "71001", "ONE_MINUTE", "2026-12-03 09:15", "2026-12-03 09:30")
        assertEquals(1, candles.size)
        assertEquals("primary", usedSlot) // Transient retry succeeded on primary without failing over!
        assertFalse(failover.isSlotCooledDown("angel_one", "primary"))
        assertEquals(listOf(250L), retryBackoffs)
        assertEquals(listOf("auth:primary_key", "search:primary_key", "auth:primary_key", "candle:primary_key:1", "auth:primary_key", "candle:primary_key:2"), callEvents)

        // Confirm shared bucket paced auth(0) -> search(+1100) -> auth(+550) -> candle1(+550) -> auth(+550) -> candle2(+550)
        assertEquals(listOf(1100L, 550L, 550L, 550L, 550L), recordedWaits)
    }

    @Test
    fun `coalesceAndPrefetchBatch runs providers concurrently so slow Twelve Data does not block Angel One or Binance`(): Unit = runBlocking {
        val now = Instant.now()
        val nowIso = now.toString()
        val t0 = TimeUtils.truncateToMinute(now.minus(Duration.ofMinutes(25)))

        db.marketDao().upsertInstrument(
            symbol = "NIFTY",
            tradingSymbol = "NIFTY03DEC2624500CE",
            token = "81001",
            exchange = "NFO",
            instType = "OPTIDX",
            expiry = "03DEC2026",
            strike = 2450000.0,
            lotSize = 75.0,
            tickSize = 0.05,
            rawJson = """{"name":"NIFTY","token":"81001"}""",
            updatedAt = nowIso
        )

        val (fxId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = t0.toString(),
                notificationTime = t0.toString(),
                channel = "FxSlow",
                category = "Forex",
                message = "BUY EURUSD @ 1.0800 SL 1.0750 TP 1.0880",
                notificationId = "conc-fx-1"
            )
        )
        val (aoId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = t0.toString(),
                notificationTime = t0.toString(),
                channel = "AoFast",
                category = "Index Options",
                message = "BUY NIFTY 24500 CE @ 120 SL 100 TGT 150",
                notificationId = "conc-ao-1"
            )
        )
        val (bnId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = t0.toString(),
                notificationTime = t0.toString(),
                channel = "BnFast",
                category = "Crypto",
                message = "#BTC/USDT LONG\nEntry: 90000\nTP: 92000\nSL: 89000",
                notificationId = "conc-bn-1"
            )
        )

        val tdStarted = CompletableDeferred<Unit>()
        val tdRelease = CompletableDeferred<Unit>()
        val fastDoneWhileTdBlocked = CompletableDeferred<Unit>()
        var aoCompletedBeforeTdReleased = false
        var bnCompletedBeforeTdReleased = false

        val concProviders = object : MarketDataProviders {
            override suspend fun authenticateAngelOne(secrets: Map<String, String>, forceRefresh: Boolean) = "jwt" to TimeUtils.utcNowIso()
            override suspend fun searchAngelScrip(jwtToken: String, apiKey: String, exchange: String, searchSymbol: String) = emptyList<JSONObject>()
            override suspend fun downloadAngelScripMaster() = JSONArray()

            override suspend fun fetchTwelveDataCandles(symbol: String, interval: String, start: Instant?, end: Instant?, config: Map<String, Any?>, apiKey: String): Pair<List<Candle>, Double> {
                tdStarted.complete(Unit)
                tdRelease.await()
                return listOf(Candle("twelve_data", "EUR/USD", "FOREX", "1min", t0.plusSeconds(60).toString(), 1.08, 1.09, 1.079, 1.089, 0.0)) to 1.0
            }

            override suspend fun fetchAngelCandles(jwtToken: String, apiKey: String, exchange: String, symbolToken: String, interval: String, startIstFormatted: String, endIstFormatted: String): List<Candle> {
                aoCompletedBeforeTdReleased = !tdRelease.isCompleted
                if (aoCompletedBeforeTdReleased && bnCompletedBeforeTdReleased) fastDoneWhileTdBlocked.complete(Unit)
                return listOf(Candle("angel_one", symbolToken, exchange, interval, t0.plusSeconds(60).toString(), 119.0, 155.0, 118.0, 152.0, 10.0))
            }

            override suspend fun fetchBinanceCandles(symbol: String, interval: String, start: Instant, end: Instant, config: Map<String, Any?>): List<Candle> {
                bnCompletedBeforeTdReleased = !tdRelease.isCompleted
                if (aoCompletedBeforeTdReleased && bnCompletedBeforeTdReleased) fastDoneWhileTdBlocked.complete(Unit)
                return listOf(Candle("binance", symbol, "USD-M", interval, t0.plusSeconds(60).toString(), 89950.0, 92200.0, 89900.0, 92100.0, 10.0))
            }
        }

        val vs = VerificationService(db, secretStore, concProviders, eventBus, failover, rateLimiter)
        val batchDeferred = async {
            vs.processSignalsBatch(listOf(fxId!!, aoId!!, bnId!!), runType = "manual")
        }

        withTimeout(5000) {
            tdStarted.await()
            // Both Angel One and Binance complete while Twelve Data is still suspended!
            fastDoneWhileTdBlocked.await()
        }
        assertTrue(aoCompletedBeforeTdReleased)
        assertTrue(bnCompletedBeforeTdReleased)

        tdRelease.complete(Unit)
        val outputs = withTimeout(5000) { batchDeferred.await() }
        assertEquals(3, outputs.size)
        assertTrue(outputs.all { it.status == "target_hit" })
    }

    @Test
    fun `concurrent callers for same contract and window deduplicate in-flight fetch and clean up finally`(): Unit = runBlocking {
        val now = Instant.now()
        val t0 = TimeUtils.truncateToMinute(now.minus(Duration.ofMinutes(20)))
        val (sig1, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = t0.toString(),
                notificationTime = t0.toString(),
                channel = "DedupA",
                category = "Crypto",
                message = "#SOL/USDT LONG\nEntry: 200\nTP: 215\nSL: 190",
                notificationId = "dedup-1"
            )
        )
        val (sig2, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = t0.toString(),
                notificationTime = t0.toString(),
                channel = "DedupB",
                category = "Crypto",
                message = "#SOL/USDT LONG\nEntry: 201\nTP: 216\nSL: 191",
                notificationId = "dedup-2"
            )
        )

        val fetchEntered = CompletableDeferred<Unit>()
        val fetchRelease = CompletableDeferred<Unit>()
        var binanceCallCount = 0

        val dedupProviders = object : MarketDataProviders {
            override suspend fun fetchTwelveDataCandles(symbol: String, interval: String, start: Instant?, end: Instant?, config: Map<String, Any?>, apiKey: String) = emptyList<Candle>() to 0.0
            override suspend fun authenticateAngelOne(secrets: Map<String, String>, forceRefresh: Boolean) = "jwt" to TimeUtils.utcNowIso()
            override suspend fun searchAngelScrip(jwtToken: String, apiKey: String, exchange: String, searchSymbol: String) = emptyList<JSONObject>()
            override suspend fun fetchAngelCandles(jwtToken: String, apiKey: String, exchange: String, symbolToken: String, interval: String, startIstFormatted: String, endIstFormatted: String) = emptyList<Candle>()
            override suspend fun downloadAngelScripMaster() = JSONArray()

            override suspend fun fetchBinanceCandles(symbol: String, interval: String, start: Instant, end: Instant, config: Map<String, Any?>): List<Candle> {
                binanceCallCount++
                fetchEntered.complete(Unit)
                fetchRelease.await()
                return listOf(
                    Candle("binance", symbol, "USD-M", interval, t0.plusSeconds(60).toString(), 199.0, 218.0, 198.0, 217.0, 50.0)
                )
            }
        }

        val vs = VerificationService(db, secretStore, dedupProviders, eventBus, failover, rateLimiter)
        val row1 = db.coreDao().getSignalJoinedById(sig1!!)!!
        val row2 = db.coreDao().getSignalJoinedById(sig2!!)!!

        val endTs = now
        val job1 = async { vs.fetchCandlesForSignal(row1, t0, endTs) }
        withTimeout(5000) { fetchEntered.await() }
        assertEquals(2, vs.inFlightCount()) // contract + range keys active

        val job2 = async { vs.fetchCandlesForSignal(row2, t0, endTs) }
        fetchRelease.complete(Unit)

        val c1 = withTimeout(5000) { job1.await() }
        val c2 = withTimeout(5000) { job2.await() }
        assertEquals(1, binanceCallCount)
        assertEquals(1, c1)
        assertEquals(1, c2)
        assertEquals(0, vs.inFlightCount())
    }

    @Test
    fun `deterministic jitter spreads ingestion and cooldown deferral timestamps within 0 to 20s while preserving 15m and 60m cadence`(): Unit = runBlocking {
        val now = TimeUtils.truncateToMinute(Instant.now())
        val expectedInitialWait = 15L

        val signalIds = (1..8).map { i ->
            val (rawId, _) = ingestion.ingest(
                SourceNotificationRow(
                    receivedAt = now.toString(),
                    notificationTime = now.toString(),
                    channel = "JitterCh$i",
                    category = "Crypto",
                    message = "#BTC/USDT LONG\nEntry: ${90000 + i}\nTP: ${92000 + i}\nSL: ${89000 + i}",
                    notificationId = "jitter-$i"
                )
            )
            db.coreDao().getSignalsByRawId(rawId!!).single().id
        }

        val jitters = signalIds.map { sid ->
            val sched = db.verificationDao().getScheduleForSignal(sid)!!
            val firstDt = TimeUtils.parseUtcInstant(sched.firstScheduledAt)!!
            val expectedBase = now.plus(Duration.ofMinutes(expectedInitialWait))
            val actualOffset = Duration.between(expectedBase, firstDt).seconds
            val expectedJitter = SignalLifecyclePolicy.deterministicJitterSeconds(sid)
            assertTrue("Jitter $actualOffset out of 0..20 range", actualOffset in 0L..20L)
            assertEquals(expectedJitter, actualOffset)
            actualOffset
        }
        // Multiple signals ingested at the same instant do not all share the exact same timestamp
        assertTrue("Expected distinct jitter offsets across 8 signals, got $jitters", jitters.toSet().size > 1)

        // Verify two-stage cadence: <60m age -> ~15m repeat, >=60m age -> ~60m extended repeat
        val cryptoYoungTime = now.minus(Duration.ofMinutes(25))
        val cryptoOldTime = now.minus(Duration.ofMinutes(75))
        val (youngRawId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = cryptoYoungTime.toString(),
                notificationTime = cryptoYoungTime.toString(),
                channel = "CadenceYoung",
                category = "Crypto",
                message = "#ETH/USDT LONG\nEntry: 3000\nTP: 3200\nSL: 2900",
                notificationId = "cadence-young-1"
            )
        )
        val (oldRawId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = cryptoOldTime.toString(),
                notificationTime = cryptoOldTime.toString(),
                channel = "CadenceOld",
                category = "Crypto",
                message = "#ETH/USDT LONG\nEntry: 3000\nTP: 3200\nSL: 2900",
                notificationId = "cadence-old-1"
            )
        )
        val youngSid = db.coreDao().getSignalsByRawId(youngRawId!!).single().id
        val oldSid = db.coreDao().getSignalsByRawId(oldRawId!!).single().id
        for (sid in listOf(youngSid, oldSid)) {
            val s = db.verificationDao().getScheduleForSignal(sid)!!
            db.verificationDao().completeScheduleCycle(s.id, "scheduled", now.toString(), now.minusSeconds(30).toString(), "pending", now.toString())
        }
        binanceHandler = { sym, _, _ ->
            listOf(Candle("binance", sym, "USD-M", "1m", cryptoOldTime.plusSeconds(60).toString(), 3050.0, 3060.0, 3040.0, 3055.0, 10.0))
        }
        verificationService.runDueSchedules()
        val youngNextMins = Duration.between(Instant.now(), TimeUtils.parseUtcInstant(db.verificationDao().getScheduleForSignal(youngSid)!!.nextScheduledAt)!!).toMinutes()
        val oldNextMins = Duration.between(Instant.now(), TimeUtils.parseUtcInstant(db.verificationDao().getScheduleForSignal(oldSid)!!.nextScheduledAt)!!).toMinutes()
        assertTrue("Expected <60m signal next check ~15m, got ${youngNextMins}m", youngNextMins in 14L..15L)
        assertTrue("Expected >=60m signal next check ~60m, got ${oldNextMins}m", oldNextMins in 59L..60L)

        // Verify cooldown deferral adds deterministic 0..20s jitter on top of cdExpiry + 10s
        // Use 4 strikes (15m cooldown) so cdExpiry + 10s + jitter > candidateNext (15m)
        repeat(4) {
            failover.recordSlotFailure("angel_one", "primary", "rate_limited", 403, "Access denied because of exceeding access rate")
        }
        val cdExpiry = failover.getProviderCooldownExpiry("angel_one", secretStore.getProviderSecrets("angel_one"))!!
        val aoIds = (1..4).map { i ->
            val tPast = now.minus(Duration.ofMinutes(30))
            val (rawId, _) = ingestion.ingest(
                SourceNotificationRow(
                    receivedAt = tPast.toString(),
                    notificationTime = tPast.toString(),
                    channel = "AoJit$i",
                    category = "Index Options",
                    message = "BUY NIFTY 24900 CE @ 100 SL 80 TGT 130",
                    notificationId = "ao-jit-$i"
                )
            )
            val sid = db.coreDao().getSignalsByRawId(rawId!!).single().id
            val sched = db.verificationDao().getScheduleForSignal(sid)!!
            db.verificationDao().completeScheduleCycle(sched.id, "scheduled", now.toString(), now.minusSeconds(30).toString(), "pending", now.toString())
            sid
        }

        verificationService.runDueSchedules()
        val deferredOffsets = aoIds.map { sid ->
            val sched = db.verificationDao().getScheduleForSignal(sid)!!
            val nextDt = TimeUtils.parseUtcInstant(sched.nextScheduledAt)!!
            val offsetFromCd = Duration.between(cdExpiry, nextDt).seconds
            val expected = 10L + SignalLifecyclePolicy.deterministicJitterSeconds(sid)
            assertTrue("Cooldown deferral $offsetFromCd out of 10..30s range", offsetFromCd in 10L..30L)
            assertEquals(expected, offsetFromCd)
            offsetFromCd
        }
        assertTrue("Expected distinct cooldown deferral offsets, got $deferredOffsets", deferredOffsets.toSet().size > 1)
    }
}
