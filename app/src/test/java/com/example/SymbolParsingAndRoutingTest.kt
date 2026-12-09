package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.ApplicationSettingEntity
import com.example.data.local.InMemorySecretStore
import com.example.data.provider.MarketDataProviders
import com.example.data.provider.OkHttpMarketDataProviders
import com.example.data.provider.ProviderError
import com.example.data.repository.EventBus
import com.example.data.repository.ProviderFailoverManager
import com.example.data.repository.ProviderRateLimiter
import com.example.data.repository.SignalIngestionService
import com.example.data.repository.SignalRepository
import com.example.data.repository.VerificationService
import com.example.domain.model.SourceNotificationRow
import com.example.domain.parser.HybridOptionsParser
import com.example.domain.parser.SignalParser
import com.example.util.TimeUtils
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.temporal.ChronoUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SymbolParsingAndRoutingTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var secretStore: InMemorySecretStore
    private lateinit var server: MockWebServer
    private lateinit var providers: MarketDataProviders
    private lateinit var failover: ProviderFailoverManager
    private lateinit var eventBus: EventBus
    private lateinit var ingestion: SignalIngestionService
    private lateinit var verificationService: VerificationService
    private lateinit var repository: SignalRepository

    @Before
    fun setUp() = runBlocking {
        server = MockWebServer()
        server.start()
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.initializeDefaults()
        secretStore = InMemorySecretStore()
        secretStore.putProviderSecrets("twelve_data", mapOf("api_key" to "td-test-key"))

        val base = server.url("").toString().trimEnd('/')
        val nowIso = TimeUtils.utcNowIso()
        db.coreDao().upsertIntegration(
            provider = "twelve_data",
            configJson = """{"base_url":"$base"}""",
            status = "connected",
            updatedAt = nowIso
        )
        db.coreDao().upsertIntegration(
            provider = "binance",
            configJson = """{"base_url":"$base"}""",
            status = "connected",
            updatedAt = nowIso
        )

        providers = OkHttpMarketDataProviders(
            client = OkHttpClient.Builder().build(),
            binanceDefaultEndpoints = listOf(Triple(base, "/fapi/v1/klines", "USD-M")),
            yahooBaseUrl = base
        )
        failover = ProviderFailoverManager()
        eventBus = EventBus()
        ingestion = SignalIngestionService(db, eventBus)
        verificationService = VerificationService(
            db = db,
            secretStore = secretStore,
            providers = providers,
            eventBus = eventBus,
            failover = failover,
            rateLimiter = ProviderRateLimiter(clockMs = { 0L }, sleeper = {})
        )
        repository = SignalRepository(
            context = context,
            db = db,
            secretStore = secretStore,
            providers = providers,
            ingestionService = ingestion,
            verificationService = verificationService,
            syncClient = com.example.data.provider.GoogleSheetsSyncClient(db, secretStore, ingestion, eventBus),
            eventBus = eventBus
        )
    }

    @After
    fun tearDown() {
        db.close()
        server.shutdown()
    }

    private fun yahooChartJson(bars: List<Triple<Instant, Double, Pair<Double, Double>>>): String {
        val ts = bars.joinToString(",") { it.first.epochSecond.toString() }
        val o = bars.joinToString(",") { it.second.toString() }
        val h = bars.joinToString(",") { it.third.first.toString() }
        val l = bars.joinToString(",") { it.third.second.toString() }
        val c = bars.joinToString(",") { ((it.third.first + it.third.second) / 2.0).toString() }
        val v = bars.joinToString(",") { "120" }
        return """
            {
              "chart": {
                "result": [{
                  "timestamp": [$ts],
                  "indicators": {
                    "quote": [{
                      "open": [$o],
                      "high": [$h],
                      "low": [$l],
                      "close": [$c],
                      "volume": [$v]
                    }]
                  }
                }],
                "error": null
              }
            }
        """.trimIndent()
    }

    @Test
    fun `parses leading hashtag BTCUSD across auto Crypto Forex and hybrid parsers`() {
        val msg = """
            #BTCUSD BUY 44100
            TP1 44500
            TP2 45000
            SL 43800
        """.trimIndent()

        for (cat in listOf("", "Crypto", "Forex")) {
            val parsed = SignalParser.parseSignal(msg, category = cat)
            assertEquals("Failed for category=$cat", "parsed", parsed.status)
            assertEquals("Failed for category=$cat", "BTCUSD", parsed.symbol)
            assertEquals("BUY", parsed.direction)
            assertEquals(44100.0, parsed.entryPrice!!, 1e-6)
            assertEquals(43800.0, parsed.stopLoss!!, 1e-6)
            assertEquals(listOf(44500.0, 45000.0), parsed.targets)
        }

        // Also handles hashtag setup without explicit SL and teaser-style 1-liner
        val noSlParsed = SignalParser.parseSignal("#BTCUSD BUY 44100\nTP 44500", category = "Crypto")
        assertEquals("BTCUSD", noSlParsed.symbol)
        assertEquals(44100.0, noSlParsed.entryPrice!!, 1e-6)
        assertEquals(listOf(44500.0), noSlParsed.targets)

        val teaser = SignalParser.parseSignal("#BTCUSD BUY 44100", category = "")
        assertEquals("BTCUSD", teaser.symbol)
        assertEquals(44100.0, teaser.entryPrice!!, 1e-6)

        val hybrid = HybridOptionsParser.parseV34Hybrid(msg, category = "")
        assertEquals("BTCUSD", hybrid.symbol)
        assertEquals(44100.0, hybrid.entryPrice!!, 1e-6)
    }

    @Test
    fun `blank symbol never calls Twelve Data or Binance and surfaces clear error message`() = runBlocking {
        val base = server.url("").toString().trimEnd('/')
        val now = TimeUtils.truncateToMinute(Instant.now().minus(30, ChronoUnit.MINUTES))

        try {
            providers.fetchTwelveDataCandles("", "1min", now, now.plusSeconds(120), mapOf("base_url" to base), "k")
            fail("Expected ProviderError on blank Twelve Data symbol")
        } catch (e: ProviderError) {
            assertTrue(e.message.orEmpty().contains("missing symbol", ignoreCase = true))
        }
        try {
            providers.fetchBinanceCandles("   ", "1m", now, now.plusSeconds(120), emptyMap())
            fail("Expected ProviderError on blank Binance symbol")
        } catch (e: ProviderError) {
            assertTrue(e.message.orEmpty().contains("missing symbol", ignoreCase = true))
        }
        assertEquals(0, server.requestCount)

        // Missing-symbol signal in DB also refuses network fetch cleanly
        val (sigId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = now.toString(),
                notificationTime = now.toString(),
                channel = "FX VIP",
                category = "Forex",
                message = "BUY NOW @ 1.0850\nTP 1.0900\nSL 1.0800",
                notificationId = "missing-sym-1"
            )
        )
        assertNotNull(sigId)
        val out = verificationService.processSignal(sigId!!, runType = "manual")
        assertEquals("historical_data_missing", out.status)
        assertTrue(out.detail.contains("Missing symbol", ignoreCase = true))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `USOIL US OIL and WTI map to WTI slash USD or CL and fall back to CL=F 1m futures on 403 or 404 or empty`() = runBlocking {
        val p1 = SignalParser.parseSignal("US OIL BUY 71.50\nSL 70.80\nTP 72.80", category = "Forex")
        assertEquals("USOIL", p1.symbol)
        val p2 = SignalParser.parseSignal("#WTI SELL 73.00\nSL 73.80\nTP 71.20", category = "")
        assertEquals("USOIL", p2.symbol)

        val now = TimeUtils.truncateToMinute(Instant.now().minus(15, ChronoUnit.MINUTES))
        val requestedTdSymbols = mutableListOf<String>()
        val requestedPaths = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requestedPaths += path
                val sym = request.requestUrl?.queryParameter("symbol").orEmpty()
                if (path.startsWith("/time_series")) {
                    requestedTdSymbols += sym
                    return when (sym) {
                        "WTI/USD" -> MockResponse().setResponseCode(404).setBody("""{"code":404,"message":"Invalid symbol WTI/USD","status":"error"}""")
                        "CL" -> MockResponse().setResponseCode(403).setBody("""{"code":403,"message":"CL is available exclusively with Pro plans. Please consider upgrading your plan.","status":"error"}""")
                        "EUR/USD" -> MockResponse().setResponseCode(200).setBody(
                            """{"status":"ok","values":[{"datetime":"2026-12-08 06:00:00","open":"1.08","high":"1.082","low":"1.079","close":"1.081","volume":"10"}]}"""
                        )
                        else -> MockResponse().setResponseCode(404).setBody("""{"code":404,"message":"Unexpected $sym","status":"error"}""")
                    }
                }
                if (path.startsWith("/v8/finance/chart/CL%3DF") || path.startsWith("/v8/finance/chart/CL=F")) {
                    val body = yahooChartJson(
                        listOf(
                            Triple(now, 71.4, 71.6 to 71.2),
                            Triple(now.plusSeconds(60), 71.5, 72.9 to 71.45)
                        )
                    )
                    return MockResponse().setResponseCode(200).setBody(body)
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val (sigId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = now.toString(),
                notificationTime = now.toString(),
                channel = "Oil VIP",
                category = "Forex",
                message = "US OIL BUY 71.50\nSL 70.80\nTP 72.80",
                notificationId = "usoil-fallback-1"
            )
        )
        assertNotNull(sigId)

        val out = verificationService.processSignal(sigId!!, runType = "manual")
        assertEquals("target_hit", out.status)
        assertFalse("Must never send raw USOIL to Twelve Data", "USOIL" in requestedTdSymbols)
        assertEquals(listOf("WTI/USD", "CL"), requestedTdSymbols)
        assertTrue(requestedPaths.any { it.contains("CL%3DF") || it.contains("CL=F") })

        // Verify plan restriction / 404 on USOIL did NOT poison Twelve Data slot for EUR/USD
        assertFalse(failover.isSlotCooledDown("twelve_data", "primary"))
        val (eurCandles, _, _) = verificationService.fetchTwelveDataWithFailover("EUR/USD", "1min", null, null, mapOf("base_url" to server.url("").toString().trimEnd('/')))
        assertEquals(1, eurCandles.size)
    }

    @Test
    fun `NAS100 and US30 aliases map to NDX and DJI on Twelve Data and fall back to NQ=F and YM=F futures`() = runBlocking {
        for (alias in listOf("NAS100", "US100", "USTEC", "NASDAQ100")) {
            val p = SignalParser.parseSignal("$alias BUY 21000\nSL 20900\nTP 21200", category = "Forex")
            assertEquals("Alias $alias", "NAS100", p.symbol)
        }
        for (alias in listOf("US30", "DJ30", "DOW30")) {
            val p = SignalParser.parseSignal("$alias SELL 44200\nSL 44350\nTP 44000", category = "Forex")
            assertEquals("Alias $alias", "US30", p.symbol)
        }

        val now = TimeUtils.truncateToMinute(Instant.now().minus(15, ChronoUnit.MINUTES))
        val tdCalls = mutableListOf<String>()
        val yfPaths = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val sym = request.requestUrl?.queryParameter("symbol").orEmpty()
                if (path.startsWith("/time_series")) {
                    tdCalls += sym
                    // Simulate Twelve Data restricting NDX (403 plan) and returning empty for DJI
                    return if (sym == "NDX") {
                        MockResponse().setResponseCode(403).setBody("""{"code":403,"message":"NDX is available exclusively with Grow plans. Please upgrade your plan.","status":"error"}""")
                    } else {
                        MockResponse().setResponseCode(200).setBody("""{"status":"ok","values":[]}""")
                    }
                }
                if (path.startsWith("/v8/finance/chart/NQ%3DF") || path.startsWith("/v8/finance/chart/NQ=F")) {
                    yfPaths += "NQ=F"
                    return MockResponse().setResponseCode(200).setBody(
                        yahooChartJson(
                            listOf(
                                Triple(now, 21010.0, 21020.0 to 20995.0),
                                Triple(now.plusSeconds(60), 21000.0, 21220.0 to 20990.0)
                            )
                        )
                    )
                }
                if (path.startsWith("/v8/finance/chart/YM%3DF") || path.startsWith("/v8/finance/chart/YM=F")) {
                    yfPaths += "YM=F"
                    return MockResponse().setResponseCode(200).setBody(
                        yahooChartJson(
                            listOf(
                                Triple(now, 44190.0, 44210.0 to 44180.0),
                                Triple(now.plusSeconds(60), 44200.0, 44205.0 to 43980.0)
                            )
                        )
                    )
                }
                return MockResponse().setResponseCode(404)
            }
        }

        val (nasId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = now.toString(),
                notificationTime = now.toString(),
                channel = "Index VIP",
                category = "Forex",
                message = "USTEC BUY 21000\nSL 20900\nTP 21200",
                notificationId = "nas100-fallback-1"
            )
        )
        val (us30Id, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = now.toString(),
                notificationTime = now.toString(),
                channel = "Index VIP",
                category = "Forex",
                message = "DJ30 SELL 44200\nSL 44350\nTP 44000",
                notificationId = "us30-fallback-1"
            )
        )

        val nasOut = verificationService.processSignal(nasId!!, runType = "manual")
        val us30Out = verificationService.processSignal(us30Id!!, runType = "manual")

        assertEquals("target_hit", nasOut.status)
        assertEquals("target_hit", us30Out.status)
        assertEquals(listOf("NDX", "DJI"), tdCalls)
        assertEquals(listOf("NQ=F", "YM=F"), yfPaths)
    }

    @Test
    fun `BTCUSD normalizes to BTC slash USD on Twelve Data or routes to BTCUSDT on Binance as configured`() = runBlocking {
        val now = TimeUtils.truncateToMinute(Instant.now().minus(15, ChronoUnit.MINUTES))
        val requestedTd = mutableListOf<String>()
        val requestedBinance = mutableListOf<String>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val sym = request.requestUrl?.queryParameter("symbol").orEmpty()
                if (path.startsWith("/time_series")) {
                    requestedTd += sym
                    val ts = now.plusSeconds(60).toString().replace("T", " ").removeSuffix("Z")
                    return MockResponse().setResponseCode(200).setBody(
                        """{"status":"ok","values":[{"datetime":"$ts","open":"44100","high":"44600","low":"44050","close":"44550","volume":"10"}]}"""
                    )
                }
                if (path.startsWith("/fapi/v1/klines")) {
                    requestedBinance += sym
                    val t0 = now.toEpochMilli()
                    val t1 = now.plusSeconds(60).toEpochMilli()
                    return MockResponse().setResponseCode(200).setBody(
                        """[[$t0,"44100","44150","44050","44120","5"],[$t1,"44120","44600","44100","44550","8"]]"""
                    )
                }
                return MockResponse().setResponseCode(404)
            }
        }

        // 1. Forex BTCUSD -> Twelve Data with "BTC/USD"
        val (fxId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = now.toString(),
                notificationTime = now.toString(),
                channel = "FX Crypto Desk",
                category = "Forex",
                message = "#BTCUSD BUY 44100\nSL 43800\nTP 44500",
                notificationId = "fx-btcusd-1"
            )
        )
        val (fxProv, fxSym) = verificationService.resolveSignalProvider(db.coreDao().getSignalJoinedById(fxId!!)!!, allowNetworkResolution = false)
        assertEquals("twelve_data", fxProv)
        assertEquals("BTCUSD", fxSym)
        val fxOut = verificationService.processSignal(fxId, runType = "manual")
        assertEquals("target_hit", fxOut.status)
        assertEquals(listOf("BTC/USD"), requestedTd)

        // 2. Crypto #BTCUSD -> Binance with "BTCUSDT" (never raw BTCUSD)
        val (crId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = now.toString(),
                notificationTime = now.toString(),
                channel = "Crypto Desk",
                category = "Crypto",
                message = "#BTCUSD BUY 44100\nSL 43800\nTP 44500",
                notificationId = "cr-btcusd-1"
            )
        )
        val (crProv, crSym) = verificationService.resolveSignalProvider(db.coreDao().getSignalJoinedById(crId!!)!!, allowNetworkResolution = false)
        assertEquals("binance", crProv)
        assertEquals("BTCUSDT", crSym)
        val crOut = verificationService.processSignal(crId, runType = "manual")
        assertEquals("target_hit", crOut.status)
        assertEquals(listOf("BTCUSDT"), requestedBinance)

        // 3. Explicit setting override btcusd_provider = "twelve_data" routes Crypto BTCUSD to Twelve Data "BTC/USD"
        db.coreDao().upsertSetting(ApplicationSettingEntity("btcusd_provider", "twelve_data", TimeUtils.utcNowIso()))
        val (ovProv, ovSym) = verificationService.resolveSignalProvider(db.coreDao().getSignalJoinedById(crId)!!, allowNetworkResolution = false)
        assertEquals("twelve_data", ovProv)
        assertEquals("BTCUSD", ovSym)
        assertEquals("BTC/USD", OkHttpMarketDataProviders.normalizeTwelveDataSymbol("BTCUSD"))
        assertEquals("BTC/USD", OkHttpMarketDataProviders.normalizeTwelveDataSymbol("BTC/USD"))
    }
}
