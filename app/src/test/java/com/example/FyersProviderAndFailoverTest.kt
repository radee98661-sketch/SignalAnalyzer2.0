package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.ApplicationSettingEntity
import com.example.data.local.InMemorySecretStore
import com.example.data.local.SignalJoinedRow
import com.example.data.provider.FyersResolutionResult
import com.example.data.provider.FyersSymbolMapper
import com.example.data.provider.GoogleSheetsSyncClient
import com.example.data.provider.MarketDataProviders
import com.example.data.provider.OkHttpMarketDataProviders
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
import com.example.util.TimeUtils
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FyersProviderAndFailoverTest {

    private lateinit var server: MockWebServer
    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var secretStore: InMemorySecretStore
    private lateinit var eventBus: EventBus
    private lateinit var ingestion: SignalIngestionService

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
        eventBus = EventBus()
        ingestion = SignalIngestionService(db, eventBus)
    }

    @After
    fun tearDown() {
        db.close()
        server.shutdown()
    }

    @Test
    fun `FYERS client sends v3 auth and query params caps range_to prior to current minute and parses candles`() = runBlocking {
        // Fixed clock: 2026-12-04T09:30:42Z -> current minute is 09:30:00Z -> max completed range_to is 09:29:59Z
        val fixedNow = Instant.parse("2026-12-04T09:30:42Z")
        val t0 = Instant.parse("2026-12-04T09:25:00Z").epochSecond
        val t1 = Instant.parse("2026-12-04T09:26:00Z").epochSecond

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "s": "ok",
                  "candles": [
                    [$t0, 24510.5, 24525.0, 24505.0, 24520.25, 14500],
                    [$t1, 24520.25, 24535.0, 24518.0, 24530.0, 18200]
                  ]
                }
                """.trimIndent()
            )
        )

        val base = server.url("").toString().trimEnd('/')
        val providers = OkHttpMarketDataProviders(
            fyersBaseUrl = base,
            clock = { fixedNow }
        )

        val candles = providers.fetchFyersCandles(
            symbol = "NSE:NIFTY50-INDEX",
            resolution = "1",
            start = Instant.parse("2026-12-04T09:25:00Z"),
            end = fixedNow,
            appId = "APPID123-100",
            accessToken = "jwt_fyers_token_abc"
        )

        assertEquals(2, candles.size)
        assertEquals("fyers", candles[0].provider)
        assertEquals("NSE:NIFTY50-INDEX", candles[0].symbol)
        assertEquals("NSE", candles[0].exchange)
        assertEquals("1", candles[0].interval)
        assertEquals("2026-12-04T09:25:00Z", candles[0].candleTimestamp)
        assertEquals(24510.5, candles[0].open, 0.001)
        assertEquals(24530.0, candles[1].close, 0.001)
        assertEquals(18200.0, candles[1].volume, 0.001)

        val req = server.takeRequest()
        assertEquals("APPID123-100:jwt_fyers_token_abc", req.getHeader("Authorization"))
        val url = req.requestUrl!!
        assertEquals("/data/history", url.encodedPath)
        assertEquals("NSE:NIFTY50-INDEX", url.queryParameter("symbol"))
        assertEquals("1", url.queryParameter("resolution"))
        assertEquals("0", url.queryParameter("date_format"))
        assertEquals(t0.toString(), url.queryParameter("range_from"))
        // Capped strictly prior to 09:30:00Z
        val expectedCap = Instant.parse("2026-12-04T09:29:59Z").epochSecond.toString()
        assertEquals(expectedCap, url.queryParameter("range_to"))
        assertEquals("1", url.queryParameter("cont_flag"))
        assertEquals("1", url.queryParameter("oi_flag"))
    }

    @Test
    fun `FYERS client chunks ranges over 100 days and clamps to 1-year intraday window`() = runBlocking {
        val fixedNow = Instant.parse("2026-12-04T10:00:00Z")
        val start = fixedNow.minus(Duration.ofDays(250)) // 250 days -> 3 chunks (100d, 100d, 50d)
        val tChunk1 = start.plus(Duration.ofDays(1)).epochSecond
        val tChunk2 = start.plus(Duration.ofDays(105)).epochSecond
        val tChunk3 = start.plus(Duration.ofDays(210)).epochSecond

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"s":"ok","candles":[[$tChunk1,100,105,99,104,10]]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"s":"ok","candles":[[$tChunk2,104,110,103,109,15]]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"s":"no_data","candles":[]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"s":"ok","candles":[[$tChunk3,109,112,108,111,20]]}"""))

        val base = server.url("").toString().trimEnd('/')
        val providers = OkHttpMarketDataProviders(fyersBaseUrl = base, clock = { fixedNow })

        val candles = providers.fetchFyersCandles(
            symbol = "NSE:SBIN-EQ",
            resolution = "1",
            start = start,
            end = fixedNow,
            appId = "APP1-100",
            accessToken = "tok1"
        )
        assertEquals(2, candles.size)
        assertEquals(3, server.requestCount)

        // Check each chunk spans <= 100 days and never overlaps
        val r1 = server.takeRequest().requestUrl!!
        val r2 = server.takeRequest().requestUrl!!
        val r3 = server.takeRequest().requestUrl!!
        val r1From = r1.queryParameter("range_from")!!.toLong()
        val r1To = r1.queryParameter("range_to")!!.toLong()
        val r2From = r2.queryParameter("range_from")!!.toLong()
        assertTrue((r1To - r1From) <= 100L * 86_400L)
        assertEquals(r1To + 1L, r2From)
        assertTrue(r3.queryParameter("range_to")!!.toLong() < fixedNow.epochSecond)

        // Completely outside 1-year (365-day) intraday window throws ProviderError
        try {
            providers.fetchFyersCandles(
                symbol = "NSE:SBIN-EQ",
                resolution = "1",
                start = fixedNow.minus(Duration.ofDays(400)),
                end = fixedNow.minus(Duration.ofDays(370)),
                appId = "APP1-100",
                accessToken = "tok1"
            )
            fail("Expected ProviderError for range older than 1-year FYERS intraday window")
        } catch (e: ProviderError) {
            assertTrue(e.message.orEmpty().contains("1-year"))
        }
    }

    @Test
    fun `FYERS client surfaces code -429 and HTTP 429 as rate_limited without retry loops`() = runBlocking {
        val fixedNow = Instant.parse("2026-12-04T10:00:00Z")
        val base = server.url("").toString().trimEnd('/')
        val providers = OkHttpMarketDataProviders(fyersBaseUrl = base, clock = { fixedNow })

        // Case 1: FYERS JSON envelope with code -429
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"s":"error","code":-429,"message":"Rate limit exceeded"}""")
        )
        try {
            providers.fetchFyersCandles(
                symbol = "NSE:NIFTY50-INDEX",
                resolution = "1",
                start = fixedNow.minus(Duration.ofMinutes(10)),
                end = fixedNow.minus(Duration.ofMinutes(1)),
                appId = "APP1-100",
                accessToken = "SECRET_TOKEN_XYZ"
            )
            fail("Expected ProviderError for -429")
        } catch (e: ProviderError) {
            assertEquals("rate_limited", e.category)
            assertEquals(429, e.httpCode)
            assertTrue(e.message.orEmpty().contains("-429"))
            assertFalse(e.message.orEmpty().contains("SECRET_TOKEN_XYZ"))
        }
        // Exactly 1 request fired (no tight retry loop!)
        assertEquals(1, server.requestCount)

        // Case 2: HTTP 429
        server.enqueue(
            MockResponse().setResponseCode(429).addHeader("Retry-After", "5").setBody("""{"s":"error","code":-429,"message":"Too many requests"}""")
        )
        try {
            providers.fetchFyersCandles(
                symbol = "NSE:NIFTY50-INDEX",
                resolution = "1",
                start = fixedNow.minus(Duration.ofMinutes(10)),
                end = fixedNow.minus(Duration.ofMinutes(1)),
                appId = "APP1-100",
                accessToken = "tok"
            )
            fail("Expected ProviderError for HTTP 429")
        } catch (e: ProviderError) {
            assertEquals("rate_limited", e.category)
            assertEquals(429, e.httpCode)
            assertEquals(5000L, e.retryAfterMs)
        }
        assertEquals(2, server.requestCount)

        assertEquals("rate_limited", ProviderErrorClassifier.classify(200, """{"s":"error","code":-429}"""))
    }

    @Test
    fun `FYERS symbol mapper formats spot weekly monthly F&O parses CSV master and rejects unmapped or expired contracts`() {
        assertEquals("NSE:NIFTY50-INDEX", FyersSymbolMapper.toFyersSpotSymbol("NIFTY"))
        assertEquals("NSE:NIFTYBANK-INDEX", FyersSymbolMapper.toFyersSpotSymbol("BANKNIFTY"))
        assertEquals("BSE:SENSEX-INDEX", FyersSymbolMapper.toFyersSpotSymbol("SENSEX"))
        assertEquals("NSE:RELIANCE-EQ", FyersSymbolMapper.toFyersSpotSymbol("RIL"))

        // Weekly option format: <YY><M><dd> where Oct=O, Nov=N, Dec=D, Jan=1
        assertEquals(
            "NSE:NIFTY26D0324500CE",
            FyersSymbolMapper.formatOptionSymbol("NSE", "NIFTY", LocalDate.of(2026, 12, 3), 24500.0, "CE", isMonthly = false)
        )
        assertEquals(
            "NSE:NIFTY26O0825000PE",
            FyersSymbolMapper.formatOptionSymbol("NSE", "NIFTY", LocalDate.of(2026, 10, 8), 25000.0, "PE", isMonthly = false)
        )
        assertEquals(
            "NSE:NIFTY26DEC24500CE",
            FyersSymbolMapper.formatOptionSymbol("NSE", "NIFTY", LocalDate.of(2026, 12, 31), 24500.0, "CE", isMonthly = true)
        )
        assertEquals(
            "MCX:CRUDEOIL26DECFUT",
            FyersSymbolMapper.formatFutureSymbol("MCX", "CRUDEOIL", LocalDate.of(2026, 12, 18))
        )

        // Unmapped option without expiry or master -> clear Unresolved
        val unmappedOpt = SignalJoinedRow(
            id = 1L, rawNotificationId = 1L, symbol = "NIFTY", direction = "BUY",
            entryPrice = 120.0, additionalEntries = "[]", stopLoss = 100.0, targets = "[150]",
            optionType = "CE", strikePrice = 24500.0, expiryDate = null, entryMode = "limit",
            parsingStatus = "parsed", parsingConfidence = 1.0, manualReviewStatus = "not_required",
            verificationStatus = "pending", finalResult = null, parsingExplanation = null,
            referenceRawNotificationId = null, referenceSignalTime = null, referenceEntryPrice = null,
            updatedAt = "2026-12-01T04:00:00Z", receivedAt = "2026-12-01T04:00:00Z",
            notificationTime = "2026-12-01T04:00:00Z", sourceApp = null, channel = "Idx",
            category = "Index Options", title = null, message = null, notificationId = null,
            isDuplicate = 0, duplicateOf = null, duplicateReason = null, duplicateGroupId = null,
            firstScheduledAt = null, nextScheduledAt = null, lastVerifiedAt = null, lastResult = null,
            schedulerStatus = null, verificationTimeframe = null, entryHitAt = null, targetHitAt = null,
            stopLossHitAt = null, eventsJson = null, tradeDetail = null, pnlAmount = null,
            pnlCurrency = null, tradesCount = null, legsJson = null, maxTpHit = null,
            allTargetsHit = null, closedBySlAfterTp = null, tp1PnlAmount = null, tp2PnlAmount = null,
            tp3PnlAmount = null, highestTpPnlAmount = null, slPnlAmount = null, tpLevelsJson = null
        )
        val unmappedRes = FyersSymbolMapper.resolveFromSignal(unmappedOpt, emptyList(), LocalDate.of(2026, 12, 4))
        assertTrue(unmappedRes is FyersResolutionResult.Unresolved)
        assertTrue((unmappedRes as FyersResolutionResult.Unresolved).reason.contains("unmapped"))

        // Expired prior to signal date -> clear Unresolved(isExpired = true)
        val expiredOpt = unmappedOpt.copy(expiryDate = "26NOV2026")
        val expiredRes = FyersSymbolMapper.resolveFromSignal(expiredOpt, emptyList(), LocalDate.of(2026, 12, 4))
        assertTrue(expiredRes is FyersResolutionResult.Unresolved)
        assertTrue((expiredRes as FyersResolutionResult.Unresolved).isExpired)

        // Active weekly option resolves cleanly
        val weeklyOpt = unmappedOpt.copy(expiryDate = "03DEC2026")
        val weeklyRes = FyersSymbolMapper.resolveFromSignal(weeklyOpt, emptyList(), LocalDate.of(2026, 12, 4))
        assertTrue(weeklyRes is FyersResolutionResult.Resolved)
        assertEquals("NSE:NIFTY26D0324500CE", (weeklyRes as FyersResolutionResult.Resolved).fyersSymbol)

        // Symbol Master CSV parsing
        val sampleCsv = """
            101126120345678,NIFTY 26 DEC 24500 CE,14,75,0.05,,0915-1530,2026-12-01,1796290200,NSE:NIFTY26D0324500CE,10,11,45678,NIFTY,26000,24500.0,CE,101000000026000
        """.trimIndent()
        val parsedCsv = FyersSymbolMapper.parseSymbolMasterCsv(sampleCsv, "NSE_FO")
        assertEquals(1, parsedCsv.size)
        assertEquals("NSE:NIFTY26D0324500CE", parsedCsv[0].symTicker)
        assertEquals("OPTIDX", parsedCsv[0].instrumentType)
        assertEquals(24500.0, parsedCsv[0].strike, 0.001)
    }

    @Test
    fun `ProviderFailoverManager tracks FYERS per-minute and per-day counts enforces quota guard and escalates -429 cooldowns`() {
        var now = Instant.parse("2026-12-04T05:00:00Z") // 10:30 IST
        val fm = ProviderFailoverManager(
            clock = { now },
            fyersMinuteLimit = 3,
            fyersDailyLimit = 5
        )
        val secrets = mapOf(
            "app_id" to "P_APP",
            "access_token" to "P_TOK",
            "backup_app_id" to "B_APP",
            "backup_access_token" to "B_TOK"
        )

        // 3 permitted requests within 1 minute on primary
        assertNull(fm.checkAndRecordFyersRequest("primary"))
        now = now.plusSeconds(2)
        assertNull(fm.checkAndRecordFyersRequest("primary"))
        now = now.plusSeconds(2)
        assertNull(fm.checkAndRecordFyersRequest("primary"))

        val usageMid = fm.getFyersSlotUsage("primary")
        assertEquals(3, usageMid.minuteUsed)
        assertEquals(3, usageMid.dailyUsed)

        // 4th request within same minute trips local minute guard (65s cooldown) before hitting FYERS server
        val minErr = fm.checkAndRecordFyersRequest("primary")
        assertNotNull(minErr)
        assertEquals("rate_limited", minErr!!.category)
        assertTrue(fm.isSlotCooledDown("fyers", "primary"))
        assertEquals("backup", fm.getFailoverStatus("fyers", secrets).activeSlot)

        // Advance past 65s -> primary recovers, 2 more requests reach daily limit = 5
        now = now.plusSeconds(70)
        assertFalse(fm.isSlotCooledDown("fyers", "primary"))
        assertNull(fm.checkAndRecordFyersRequest("primary"))
        assertNull(fm.checkAndRecordFyersRequest("primary"))
        val dailyErr = fm.checkAndRecordFyersRequest("primary")
        assertNotNull(dailyErr)
        assertEquals("quota_exceeded", dailyErr!!.category)
        assertTrue(fm.isSlotCooledDown("fyers", "primary"))

        // Test server -429 strike escalation on backup slot: 2m -> 10m -> next IST midnight
        fm.recordSlotFailure("fyers", "backup", "rate_limited", 429, "FYERS rate limit (-429)")
        assertTrue(fm.isSlotCooledDown("fyers", "backup"))
        now = now.plusSeconds(119)
        assertTrue(fm.isSlotCooledDown("fyers", "backup"))
        now = now.plusSeconds(2)
        assertFalse(fm.isSlotCooledDown("fyers", "backup"))

        fm.recordSlotFailure("fyers", "backup", "rate_limited", 429, "FYERS rate limit (-429)")
        now = now.plus(Duration.ofMinutes(9))
        assertTrue(fm.isSlotCooledDown("fyers", "backup"))
        now = now.plus(Duration.ofMinutes(2))
        assertFalse(fm.isSlotCooledDown("fyers", "backup"))

        // Strike 3 triggers same-day IST protection until next IST midnight (18:30Z)
        fm.recordSlotFailure("fyers", "backup", "rate_limited", 429, "FYERS rate limit (-429)")
        now = now.plus(Duration.ofHours(2))
        assertTrue(fm.isSlotCooledDown("fyers", "backup"))

        // Next IST day (after 18:30Z) recovers both primary and backup
        now = Instant.parse("2026-12-04T18:35:00Z")
        assertFalse(fm.isSlotCooledDown("fyers", "primary"))
        assertFalse(fm.isSlotCooledDown("fyers", "backup"))
    }

    @Test
    fun `VerificationService fails over Angel One to FYERS coalesces fetches preserves 15m-60m schedule and enforces 1250ms pacing`() = runBlocking {
        secretStore.putProviderSecrets(
            "angel_one",
            mapOf("api_key" to "ao_k", "client_id" to "C1", "password" to "1234", "totp_secret" to "JBSWY3DPEHPK3PXP")
        )
        secretStore.putProviderSecrets(
            "fyers",
            mapOf("app_id" to "FY_APP-100", "access_token" to "FY_TOK")
        )

        var fakeClockMs = 1_700_000_000_000L
        val recordedWaits = mutableListOf<Long>()
        val rateLimiter = ProviderRateLimiter(
            clockMs = { fakeClockMs },
            sleeper = { ms ->
                recordedWaits += ms
                fakeClockMs += ms
            }
        )
        val failover = ProviderFailoverManager()
        val fyersCalls = mutableListOf<Triple<String, Instant, Instant>>()
        var fyersHandler: (String, Instant, Instant) -> List<Candle> = { _, _, _ -> emptyList() }
        var angelCandleThrows = true

        val fakeProviders = object : MarketDataProviders {
            override suspend fun fetchBinanceCandles(symbol: String, interval: String, start: Instant, end: Instant, config: Map<String, Any?>): List<Candle> = emptyList()
            override suspend fun fetchTwelveDataCandles(symbol: String, interval: String, start: Instant?, end: Instant?, config: Map<String, Any?>, apiKey: String): Pair<List<Candle>, Double> = emptyList<Candle>() to 0.0
            override suspend fun authenticateAngelOne(secrets: Map<String, String>, forceRefresh: Boolean) = "jwt" to TimeUtils.utcNowIso()
            override suspend fun searchAngelScrip(jwtToken: String, apiKey: String, exchange: String, searchSymbol: String) = emptyList<JSONObject>()
            override suspend fun fetchAngelCandles(jwtToken: String, apiKey: String, exchange: String, symbolToken: String, interval: String, startIstFormatted: String, endIstFormatted: String): List<Candle> {
                if (angelCandleThrows) throw ProviderError("Access denied because of exceeding access rate", 403, "rate_limited")
                return emptyList()
            }
            override suspend fun downloadAngelScripMaster() = JSONArray()
            override suspend fun fetchFyersCandles(symbol: String, resolution: String, start: Instant, end: Instant, config: Map<String, Any?>, appId: String, accessToken: String): List<Candle> {
                fyersCalls += Triple(symbol, start, end)
                return fyersHandler(symbol, start, end)
            }
        }

        val verService = VerificationService(
            db = db,
            secretStore = secretStore,
            providers = fakeProviders,
            eventBus = eventBus,
            failover = failover,
            rateLimiter = rateLimiter
        )

        val now = Instant.now()
        val expDateStr = now.atZone(ZoneOffset.ofHoursMinutes(5, 30)).toLocalDate().plusDays(2)
            .format(java.time.format.DateTimeFormatter.ofPattern("ddMMMyyyy", java.util.Locale.US))
            .uppercase()

        // Seed Angel One master entry so Angel One initially resolves and then fails over mid-flight to FYERS
        db.marketDao().upsertInstrument(
            symbol = "NIFTY",
            tradingSymbol = "NIFTY${expDateStr.take(5)}${expDateStr.takeLast(2)}24500CE",
            token = "51001",
            exchange = "NFO",
            instType = "OPTIDX",
            expiry = expDateStr,
            strike = 2450000.0,
            lotSize = 75.0,
            tickSize = 0.05,
            rawJson = """{"name":"NIFTY","token":"51001"}""",
            updatedAt = now.toString()
        )

        val tOld = TimeUtils.truncateToMinute(now.minus(Duration.ofMinutes(35)))
        val tNew = TimeUtils.truncateToMinute(now.minus(Duration.ofMinutes(20)))
        val (s1, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = tOld.toString(),
                notificationTime = tOld.toString(),
                channel = "NiftyA",
                category = "Index Options",
                message = "BUY NIFTY 24500 CE @ 120 SL 100 TGT 150",
                notificationId = "fy-1"
            )
        )
        val (s2, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = tNew.toString(),
                notificationTime = tNew.toString(),
                channel = "NiftyB",
                category = "Index Options",
                message = "BUY NIFTY 24500 CE @ 122 SL 102 TGT 152",
                notificationId = "fy-2"
            )
        )
        val (sSbin, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = tNew.toString(),
                notificationTime = tNew.toString(),
                channel = "StockA",
                category = "Stock Options",
                message = "BUY RELIANCE 1300 CE @ 40 SL 30 TGT 55",
                notificationId = "fy-3"
            )
        )
        assertNotNull(s1)
        assertNotNull(s2)
        assertNotNull(sSbin)

        // Seed RELIANCE option in master as well
        db.marketDao().upsertInstrument(
            symbol = "RELIANCE",
            tradingSymbol = "RELIANCE${expDateStr.take(5)}${expDateStr.takeLast(2)}1300CE",
            token = "52002",
            exchange = "NFO",
            instType = "OPTSTK",
            expiry = expDateStr,
            strike = 130000.0,
            lotSize = 500.0,
            tickSize = 0.05,
            rawJson = """{"name":"RELIANCE","token":"52002"}""",
            updatedAt = now.toString()
        )

        fyersHandler = { sym, _, _ ->
            val (low, high) = if ("RELIANCE" in sym) 38.0 to 60.0 else 118.0 to 160.0
            (0..33).map { m ->
                val ts = tOld.plus(Duration.ofMinutes(m.toLong())).toString()
                if (m <= 21) {
                    Candle("fyers", sym, "NSE", "1", ts, low, 125.0, low, 124.0, 500.0)
                } else {
                    Candle("fyers", sym, "NSE", "1", ts, 124.0, high, 123.0, high, 600.0)
                }
            }
        }

        // Batch verification: Angel One hits 403 -> automatically fails over to FYERS,
        // coalesces fy-1 and fy-2 into ONE FYERS fetch, and paces fy-3 with 1250ms spacing!
        val results = verService.processSignalsBatch(listOf(s1!!, s2!!, sSbin!!), runType = "manual")
        assertEquals(3, results.size)
        assertTrue(results.all { it.status == "target_hit" })
        assertEquals(2, fyersCalls.size) // 1 coalesced NIFTY call + 1 RELIANCE call
        assertTrue(
            "Expected 1250ms FYERS pacing wait in $recordedWaits",
            recordedWaits.any { it == ProviderRateLimiter.FYERS_HISTORICAL_SPACING_MS }
        )

        // Verify Angel One is now in cooldown, so resolveSignalProvider routes Indian signals to FYERS directly
        assertTrue(failover.isSlotCooledDown("angel_one", "primary"))

        // Verify two-stage verification schedule (15m for < 60m age, 60m thereafter) remains intact with FYERS active
        val tRecent = Instant.now().minus(Duration.ofMinutes(20))
        val (sSched, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = tRecent.toString(),
                notificationTime = tRecent.toString(),
                channel = "SchedCh",
                category = "Index Options",
                message = "BUY NIFTY 24500 CE @ 120 SL 50 TGT 999",
                notificationId = "fy-sched-1"
            )
        )
        assertNotNull(sSched)
        val sched = db.verificationDao().getScheduleForSignal(sSched!!)!!
        // Make schedule due now while signal age is ~20m (< 60m fast phase)
        db.verificationDao().rescheduleSignal(
            signalId = sSched,
            startAt = tRecent.toString(),
            firstAt = tRecent.plus(Duration.ofMinutes(15)).toString(),
            nextAt = Instant.now().minusSeconds(5).toString(),
            updatedAt = Instant.now().toString()
        )
        verService.runDueSchedules()
        val afterFast = db.verificationDao().getScheduleForSignal(sSched)!!
        assertEquals("scheduled", afterFast.status)
        val nextFastMins = Duration.between(Instant.now(), Instant.parse(afterFast.nextScheduledAt)).toMinutes()
        assertTrue("Expected ~15m fast phase interval, got ${nextFastMins}m", nextFastMins in 13..16)

        // Move signal start to 75m ago (>= 60m) -> transitions to 60m hourly cadence
        val tOldPhase = Instant.now().minus(Duration.ofMinutes(75))
        db.verificationDao().rescheduleSignal(
            signalId = sSched,
            startAt = tOldPhase.toString(),
            firstAt = tOldPhase.plus(Duration.ofMinutes(15)).toString(),
            nextAt = Instant.now().minusSeconds(5).toString(),
            updatedAt = Instant.now().toString()
        )
        verService.runDueSchedules()
        val afterExtended = db.verificationDao().getScheduleForSignal(sSched)!!
        assertEquals("scheduled", afterExtended.status)
        val nextExtMins = Duration.between(Instant.now(), Instant.parse(afterExtended.nextScheduledAt)).toMinutes()
        assertTrue("Expected ~60m extended interval, got ${nextExtMins}m", nextExtMins in 58..62)
    }

    @Test
    fun `runDeduplicatedFetch coalesces concurrent FYERS inFlightFetches calls`() = runBlocking {
        secretStore.putProviderSecrets("fyers", mapOf("app_id" to "A-100", "access_token" to "T"))
        var calls = 0
        val fakeProviders = object : MarketDataProviders {
            override suspend fun fetchBinanceCandles(symbol: String, interval: String, start: Instant, end: Instant, config: Map<String, Any?>) = emptyList<Candle>()
            override suspend fun fetchTwelveDataCandles(symbol: String, interval: String, start: Instant?, end: Instant?, config: Map<String, Any?>, apiKey: String) = emptyList<Candle>() to 0.0
            override suspend fun authenticateAngelOne(secrets: Map<String, String>, forceRefresh: Boolean) = "jwt" to ""
            override suspend fun searchAngelScrip(jwtToken: String, apiKey: String, exchange: String, searchSymbol: String) = emptyList<JSONObject>()
            override suspend fun fetchAngelCandles(jwtToken: String, apiKey: String, exchange: String, symbolToken: String, interval: String, startIstFormatted: String, endIstFormatted: String) = emptyList<Candle>()
            override suspend fun downloadAngelScripMaster() = JSONArray()
            override suspend fun fetchFyersCandles(symbol: String, resolution: String, start: Instant, end: Instant, config: Map<String, Any?>, appId: String, accessToken: String): List<Candle> {
                calls++
                kotlinx.coroutines.delay(50)
                return listOf(Candle("fyers", symbol, "NSE", "1", start.toString(), 100.0, 102.0, 99.0, 101.0, 10.0))
            }
        }
        val vs = VerificationService(
            db = db,
            secretStore = secretStore,
            providers = fakeProviders,
            eventBus = eventBus,
            rateLimiter = ProviderRateLimiter(sleeper = {})
        )
        val start = Instant.parse("2026-12-04T09:15:00Z")
        val end = Instant.parse("2026-12-04T09:20:00Z")

        val a = async { vs.fetchCandlesForResolvedContract("fyers", "NSE:NIFTY50-INDEX", start, end, null) }
        val b = async { vs.fetchCandlesForResolvedContract("fyers", "NSE:NIFTY50-INDEX", start, end, null) }
        val r1 = a.await()
        val r2 = b.await()
        assertEquals(1, calls)
        assertEquals(r1, r2)
        assertEquals(0, vs.inFlightCount())
    }

    @Test
    fun `authenticateFyers generates RFC6238 TOTP computes appIdHash and exchanges auth_code for daily access_token`() = runBlocking {
        // Epoch 59s matches RFC 6238 test vector -> OTP "287082"
        val fixedNow = Instant.ofEpochSecond(59L)
        val base = server.url("").toString().trimEnd('/')
        val providers = OkHttpMarketDataProviders(
            fyersBaseUrl = base,
            fyersVagatorBaseUrl = base,
            clock = { fixedNow }
        )

        // Step 1: send_login_otp
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"s":"ok","code":200,"request_key":"rk-1"}"""))
        // Step 2: verify_otp
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"s":"ok","code":200,"request_key":"rk-2"}"""))
        // Step 3: verify_pin
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"s":"ok","code":200,"data":{"access_token":"vagator-jwt-1"}}"""))
        // Step 4: /api/v3/token (308 redirect envelope with Url containing auth_code)
        server.enqueue(
            MockResponse().setResponseCode(308).setBody(
                """{"s":"ok","code":200,"Url":"https://127.0.0.1/?s=ok&code=200&auth_code=AUTHCODE_ABC123&state=signal_analyzer"}"""
            )
        )
        // Step 5: /api/v3/validate-authcode
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"s":"ok","code":200,"access_token":"DAILY_FYERS_TOKEN_999"}"""
            )
        )

        val (token, generatedAt) = providers.authenticateFyers(
            secrets = mapOf(
                "app_id" to "ABCD1234-100",
                "secret_id" to "MY_SECRET_ID",
                "totp_secret" to "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ",
                "pin" to "1234",
                "user_id" to "FA12345",
                "redirect_uri" to "https://127.0.0.1"
            )
        )

        assertEquals("DAILY_FYERS_TOKEN_999", token)
        assertEquals(fixedNow.toString(), generatedAt)

        val r1 = server.takeRequest()
        assertEquals("/vagator/v2/send_login_otp_v2", r1.requestUrl!!.encodedPath)
        assertEquals("RkExMjM0NQ==", JSONObject(r1.body.readUtf8()).getString("fy_id"))

        val r2 = server.takeRequest()
        assertEquals("/vagator/v2/verify_otp", r2.requestUrl!!.encodedPath)
        val r2Json = JSONObject(r2.body.readUtf8())
        assertEquals("rk-1", r2Json.getString("request_key"))
        assertEquals("287082", r2Json.getString("otp"))

        val r3 = server.takeRequest()
        assertEquals("/vagator/v2/verify_pin_v2", r3.requestUrl!!.encodedPath)
        val r3Json = JSONObject(r3.body.readUtf8())
        assertEquals("rk-2", r3Json.getString("request_key"))
        assertEquals("MTIzNA==", r3Json.getString("identifier"))

        val r4 = server.takeRequest()
        assertEquals("/api/v3/token", r4.requestUrl!!.encodedPath)
        assertEquals("Bearer vagator-jwt-1", r4.getHeader("Authorization"))
        val r4Json = JSONObject(r4.body.readUtf8())
        assertEquals("ABCD1234", r4Json.getString("app_id"))
        assertEquals("100", r4Json.getString("appType"))

        val r5 = server.takeRequest()
        assertEquals("/api/v3/validate-authcode", r5.requestUrl!!.encodedPath)
        val r5Json = JSONObject(r5.body.readUtf8())
        assertEquals("authorization_code", r5Json.getString("grant_type"))
        assertEquals(
            OkHttpMarketDataProviders.computeFyersAppIdHash("ABCD1234-100", "MY_SECRET_ID"),
            r5Json.getString("appIdHash")
        )
        assertEquals("AUTHCODE_ABC123", r5Json.getString("code"))
    }

    @Test
    fun `FYERS 630 AM IST token reset and auth backoff guard behave accurately`() {
        // 2026-12-04T02:00:00Z = 07:30 AM IST (after 06:30 AM IST)
        var now = Instant.parse("2026-12-04T02:00:00Z")
        val fm = ProviderFailoverManager(clock = { now })

        // Token generated at 05:00 AM IST (2026-12-03T23:30:00Z) is stale after 06:30 AM IST
        assertTrue(fm.isFyersTokenStale("2026-12-03T23:30:00Z"))
        // Token generated at 06:45 AM IST (2026-12-04T01:15:00Z) is valid
        assertFalse(fm.isFyersTokenStale("2026-12-04T01:15:00Z"))

        // Auth failure guard escalates 2m -> 10m -> 30m
        assertNull(fm.canAttemptFyersAuth("primary"))
        fm.recordFyersAuthFailure("primary", "auth_error", "Invalid PIN")
        assertNotNull(fm.canAttemptFyersAuth("primary"))
        now = now.plusSeconds(125)
        assertNull(fm.canAttemptFyersAuth("primary"))

        fm.recordFyersAuthFailure("primary", "auth_error", "Invalid PIN")
        now = now.plus(Duration.ofMinutes(9))
        assertNotNull(fm.canAttemptFyersAuth("primary"))
        now = now.plus(Duration.ofMinutes(2))
        assertNull(fm.canAttemptFyersAuth("primary"))

        // Success resets both auth guard and slot cooldown
        fm.recordSlotFailure("fyers", "primary", "auth_error", 401, "expired")
        assertTrue(fm.isSlotCooledDown("fyers", "primary"))
        fm.recordFyersAuthSuccess("primary")
        assertNull(fm.canAttemptFyersAuth("primary"))
        assertFalse(fm.isSlotCooledDown("fyers", "primary"))
    }

    @Test
    fun `FYERS auto-refreshes expired token on -15 auth error saves to SecretStore resets cooldown and completes fetch`() = runBlocking {
        secretStore.putProviderSecrets(
            "fyers",
            mapOf(
                "app_id" to "FY123-100",
                "secret_id" to "SEC_1",
                "totp_secret" to "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ",
                "pin" to "4321",
                "user_id" to "FA999",
                "redirect_uri" to "https://127.0.0.1",
                "access_token" to "EXPIRED_OLD_TOKEN",
                "access_token_generated_at" to Instant.now().toString()
            )
        )
        var authCalls = 0
        val seenTokens = mutableListOf<String>()
        val start = Instant.parse("2026-12-04T09:15:00Z")
        val end = Instant.parse("2026-12-04T09:20:00Z")

        val fakeProviders = object : MarketDataProviders {
            override suspend fun fetchBinanceCandles(symbol: String, interval: String, start: Instant, end: Instant, config: Map<String, Any?>) = emptyList<Candle>()
            override suspend fun fetchTwelveDataCandles(symbol: String, interval: String, start: Instant?, end: Instant?, config: Map<String, Any?>, apiKey: String) = emptyList<Candle>() to 0.0
            override suspend fun authenticateAngelOne(secrets: Map<String, String>, forceRefresh: Boolean) = "jwt" to ""
            override suspend fun searchAngelScrip(jwtToken: String, apiKey: String, exchange: String, searchSymbol: String) = emptyList<JSONObject>()
            override suspend fun fetchAngelCandles(jwtToken: String, apiKey: String, exchange: String, symbolToken: String, interval: String, startIstFormatted: String, endIstFormatted: String) = emptyList<Candle>()
            override suspend fun downloadAngelScripMaster() = JSONArray()
            override suspend fun authenticateFyers(secrets: Map<String, String>, config: Map<String, Any?>): Pair<String, String> {
                authCalls++
                return "FRESH_DAILY_TOKEN" to Instant.now().toString()
            }
            override suspend fun fetchFyersCandles(symbol: String, resolution: String, start: Instant, end: Instant, config: Map<String, Any?>, appId: String, accessToken: String): List<Candle> {
                seenTokens += accessToken
                if (accessToken == "EXPIRED_OLD_TOKEN") {
                    throw ProviderError("FYERS auth error (-15): Invalid token", 401, "auth_error")
                }
                return listOf(Candle("fyers", symbol, "NSE", "1", start.toString(), 24500.0, 24515.0, 24495.0, 24510.0, 100.0))
            }
        }

        val fm = ProviderFailoverManager()
        val vs = VerificationService(
            db = db,
            secretStore = secretStore,
            providers = fakeProviders,
            eventBus = eventBus,
            failover = fm,
            rateLimiter = ProviderRateLimiter(sleeper = {})
        )

        val (candles, usedSlot) = vs.fetchFyersCandlesWithFailover("NSE:NIFTY50-INDEX", "1", start, end)
        assertEquals("primary", usedSlot)
        assertEquals(1, candles.size)
        assertEquals(1, authCalls)
        assertEquals(listOf("EXPIRED_OLD_TOKEN", "FRESH_DAILY_TOKEN"), seenTokens)
        assertEquals("FRESH_DAILY_TOKEN", secretStore.getProviderSecrets("fyers")["access_token"])
        assertFalse(fm.isSlotCooledDown("fyers", "primary"))
    }

    @Test
    fun `FYERS auto-login failure falls back cleanly without looping and manual token fallback works standalone`() = runBlocking {
        // 1. Auto-login failure triggers auth backoff guard and falls back to Angel One when enabled
        secretStore.putProviderSecrets(
            "fyers",
            mapOf(
                "app_id" to "FY123-100",
                "secret_id" to "SEC_1",
                "totp_secret" to "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ",
                "pin" to "0000",
                "user_id" to "FA999",
                "redirect_uri" to "https://127.0.0.1"
            )
        )
        var authAttempts = 0
        val failingAuthProviders = object : MarketDataProviders {
            override suspend fun fetchBinanceCandles(symbol: String, interval: String, start: Instant, end: Instant, config: Map<String, Any?>) = emptyList<Candle>()
            override suspend fun fetchTwelveDataCandles(symbol: String, interval: String, start: Instant?, end: Instant?, config: Map<String, Any?>, apiKey: String) = emptyList<Candle>() to 0.0
            override suspend fun authenticateAngelOne(secrets: Map<String, String>, forceRefresh: Boolean) = "jwt" to ""
            override suspend fun searchAngelScrip(jwtToken: String, apiKey: String, exchange: String, searchSymbol: String) = emptyList<JSONObject>()
            override suspend fun fetchAngelCandles(jwtToken: String, apiKey: String, exchange: String, symbolToken: String, interval: String, startIstFormatted: String, endIstFormatted: String) = emptyList<Candle>()
            override suspend fun downloadAngelScripMaster() = JSONArray()
            override suspend fun authenticateFyers(secrets: Map<String, String>, config: Map<String, Any?>): Pair<String, String> {
                authAttempts++
                throw ProviderError("FYERS verify_pin failed (-16): Invalid PIN", 401, "auth_error")
            }
            override suspend fun fetchFyersCandles(symbol: String, resolution: String, start: Instant, end: Instant, config: Map<String, Any?>, appId: String, accessToken: String) = emptyList<Candle>()
        }

        val fm = ProviderFailoverManager()
        val vs = VerificationService(
            db = db,
            secretStore = secretStore,
            providers = failingAuthProviders,
            eventBus = eventBus,
            failover = fm,
            rateLimiter = ProviderRateLimiter(sleeper = {})
        )
        val start = Instant.parse("2026-12-04T09:15:00Z")
        val end = Instant.parse("2026-12-04T09:20:00Z")

        try {
            vs.fetchFyersCandlesWithFailover("NSE:NIFTY50-INDEX", "1", start, end)
            fail("Expected ProviderError on failed auto-login")
        } catch (e: ProviderError) {
            assertEquals("auth_error", e.category)
        }
        assertEquals(1, authAttempts)
        assertTrue(fm.isSlotCooledDown("fyers", "primary"))
        assertNotNull(fm.canAttemptFyersAuth("primary"))

        // Second immediate call is blocked by auth/slot cooldown (no login loop!)
        try {
            vs.fetchFyersCandlesWithFailover("NSE:NIFTY50-INDEX", "1", start, end)
            fail("Expected cooldown short-circuit")
        } catch (e: ProviderError) {
            assertEquals("auth_error", e.category)
        }
        assertEquals(1, authAttempts)

        // 2. Manual access_token fallback works directly when auto-login fields are omitted
        val manualStore = InMemorySecretStore()
        manualStore.putProviderSecrets("fyers", mapOf("app_id" to "MANUAL_APP-100", "access_token" to "MANUAL_TOK"))
        val manualRepo = SignalRepository(
            context = context,
            db = db,
            secretStore = manualStore,
            providers = object : MarketDataProviders {
                override suspend fun fetchBinanceCandles(symbol: String, interval: String, start: Instant, end: Instant, config: Map<String, Any?>) = emptyList<Candle>()
                override suspend fun fetchTwelveDataCandles(symbol: String, interval: String, start: Instant?, end: Instant?, config: Map<String, Any?>, apiKey: String) = emptyList<Candle>() to 0.0
                override suspend fun authenticateAngelOne(secrets: Map<String, String>, forceRefresh: Boolean) = "jwt" to ""
                override suspend fun searchAngelScrip(jwtToken: String, apiKey: String, exchange: String, searchSymbol: String) = emptyList<JSONObject>()
                override suspend fun fetchAngelCandles(jwtToken: String, apiKey: String, exchange: String, symbolToken: String, interval: String, startIstFormatted: String, endIstFormatted: String) = emptyList<Candle>()
                override suspend fun downloadAngelScripMaster() = JSONArray()
                override suspend fun fetchFyersCandles(symbol: String, resolution: String, start: Instant, end: Instant, config: Map<String, Any?>, appId: String, accessToken: String): List<Candle> {
                    assertEquals("MANUAL_TOK", accessToken)
                    return listOf(Candle("fyers", symbol, "NSE", "1D", start.toString(), 24500.0, 24600.0, 24400.0, 24550.0, 1000.0))
                }
            },
            ingestionService = ingestion,
            verificationService = VerificationService(db, manualStore, failingAuthProviders, eventBus, rateLimiter = ProviderRateLimiter(sleeper = {})),
            syncClient = GoogleSheetsSyncClient(db, manualStore, ingestion, eventBus),
            eventBus = eventBus
        )
        val (cnt, _, slot) = manualRepo.testFyers("primary")
        assertEquals(1, cnt)
        assertEquals("primary", slot)
    }

    @Test
    fun `FYERS buildFyersAuthUrl omits secret_id and parseFyersRedirectAuthCode ignores status code 200`() {
        val url = OkHttpMarketDataProviders.buildFyersAuthUrl(
            appId = "MYAPP123-100",
            redirectUri = "https://127.0.0.1:8080/callback",
            baseUrl = "https://api-t1.fyers.in",
            state = "signal_analyzer"
        )
        assertTrue(url.startsWith("https://api-t1.fyers.in/api/v3/generate-authcode?"))
        assertTrue(url.contains("client_id=MYAPP123-100"))
        assertTrue(url.contains("redirect_uri=https%3A%2F%2F127.0.0.1%3A8080%2Fcallback"))
        assertTrue(url.contains("response_type=code"))
        assertTrue(url.contains("state=signal_analyzer"))
        assertFalse(url.contains("secret_id", ignoreCase = true))

        // FYERS redirects with ?s=ok&code=200&auth_code=<JWT>&state=signal_analyzer
        val extracted = OkHttpMarketDataProviders.parseFyersRedirectAuthCode(
            "https://127.0.0.1:8080/callback?s=ok&code=200&auth_code=eyJhbGciOiJIUzI1NiJ9.payload.sig&state=signal_analyzer"
        )
        assertEquals("eyJhbGciOiJIUzI1NiJ9.payload.sig", extracted)

        // Direct raw auth_code paste also works
        assertEquals(
            "RAW_AUTH_CODE_XYZ",
            OkHttpMarketDataProviders.parseFyersRedirectAuthCode("  RAW_AUTH_CODE_XYZ  ")
        )

        // Redirect with only code=400 and no auth_code returns null
        assertNull(
            OkHttpMarketDataProviders.parseFyersRedirectAuthCode("https://127.0.0.1/?s=error&code=-400&message=bad")
        )
        assertNull(OkHttpMarketDataProviders.parseFyersRedirectAuthCode("   "))
    }

    @Test
    fun `FYERS exchangeFyersAuthCode posts validate-authcode with appIdHash parses token and redacts errors`() = runBlocking {
        val fixedNow = Instant.parse("2026-12-04T09:30:00Z")
        val appId = "APP999-100"
        val secretId = "TOP_SECRET_ID_XYZ"
        val authCode = "AUTH_CODE_SECRET_987"
        val expectedHash = OkHttpMarketDataProviders.computeFyersAppIdHash(appId, secretId)

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"s":"ok","code":200,"message":"","access_token":"NEW_VALID_DAILY_JWT"}"""
            )
        )

        val base = server.url("").toString().trimEnd('/')
        val providers = OkHttpMarketDataProviders(fyersBaseUrl = base, clock = { fixedNow })

        val (token, generatedAt) = providers.exchangeFyersAuthCode(
            appId = appId,
            secretId = secretId,
            authCodeOrRedirectUrl = "https://127.0.0.1/?s=ok&code=200&auth_code=$authCode&state=signal_analyzer"
        )
        assertEquals("NEW_VALID_DAILY_JWT", token)
        assertEquals(fixedNow.toString(), generatedAt)

        val req = server.takeRequest()
        assertEquals("/api/v3/validate-authcode", req.path)
        assertEquals("POST", req.method)
        val reqBody = JSONObject(req.body.readUtf8())
        assertEquals("authorization_code", reqBody.getString("grant_type"))
        assertEquals(expectedHash, reqBody.getString("appIdHash"))
        assertEquals(authCode, reqBody.getString("code"))

        // Error case redacts secrets/auth_code/appIdHash if echoed back
        server.enqueue(
            MockResponse().setResponseCode(400).setBody(
                """{"s":"error","code":-400,"message":"Invalid code $authCode for hash $expectedHash and secret $secretId"}"""
            )
        )
        try {
            providers.exchangeFyersAuthCode(appId, secretId, authCode)
            fail("Expected ProviderError on validate-authcode failure")
        } catch (e: ProviderError) {
            assertFalse(e.message.orEmpty().contains(secretId))
            assertFalse(e.message.orEmpty().contains(authCode))
            assertFalse(e.message.orEmpty().contains(expectedHash))
        }
    }

    @Test
    fun `SignalRepository getFyersLoginUrl and exchangeFyersAuthCode persist token clear cooldowns and keep testFyers working`() = runBlocking {
        val fixedNow = Instant.parse("2026-12-04T09:30:00Z")
        val appId = "REPOAPP-100"
        val secretId = "REPO_SECRET_ABC"
        secretStore.putProviderSecrets(
            "fyers",
            mapOf(
                "app_id" to appId,
                "secret_id" to secretId,
                "redirect_uri" to "https://127.0.0.1:8080/fyers"
            )
        )

        val base = server.url("").toString().trimEnd('/')
        val providers = OkHttpMarketDataProviders(fyersBaseUrl = base, clock = { fixedNow })
        val fm = ProviderFailoverManager()
        // Simulate prior slot + auth cooldowns before user completes WebView login
        fm.recordSlotFailure("fyers", "primary", "auth_error", 401, "old token expired")
        fm.recordFyersAuthFailure("primary", "auth_error", "previous auto-login failed")
        assertTrue(fm.isSlotCooledDown("fyers", "primary"))
        assertNotNull(fm.canAttemptFyersAuth("primary"))

        val vs = VerificationService(
            db = db,
            secretStore = secretStore,
            providers = providers,
            eventBus = eventBus,
            failover = fm,
            rateLimiter = ProviderRateLimiter(sleeper = {})
        )
        val repo = SignalRepository(
            context = context,
            db = db,
            secretStore = secretStore,
            providers = providers,
            ingestionService = ingestion,
            verificationService = vs,
            syncClient = GoogleSheetsSyncClient(db, secretStore, ingestion, eventBus),
            eventBus = eventBus
        )

        // 1. Login URL defaults to FYERS v3 base URL, contains client_id + redirect_uri, never secret_id
        val (loginUrl, resolvedRedirect) = repo.getFyersLoginUrl("primary")
        assertEquals("https://127.0.0.1:8080/fyers", resolvedRedirect)
        assertTrue(loginUrl.startsWith("https://api-t1.fyers.in/api/v3/generate-authcode?"))
        assertTrue(loginUrl.contains("client_id=$appId"))
        assertFalse(loginUrl.contains(secretId))

        // 2. Exchange redirect URL -> saves access_token + access_token_generated_at and clears cooldowns
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"s":"ok","code":200,"access_token":"WEBVIEW_EXCHANGED_TOKEN"}"""
            )
        )
        val (exchangedSlot, generatedAt) = repo.exchangeFyersAuthCode(
            "https://127.0.0.1:8080/fyers?s=ok&code=200&auth_code=WEBVIEW_AC_1&state=signal_analyzer",
            "primary"
        )
        assertEquals("primary", exchangedSlot)
        assertEquals(fixedNow.toString(), generatedAt)

        val storedSecrets = secretStore.getProviderSecrets("fyers")
        assertEquals("WEBVIEW_EXCHANGED_TOKEN", storedSecrets["access_token"])
        assertEquals(fixedNow.toString(), storedSecrets["access_token_generated_at"])
        assertFalse(fm.isSlotCooledDown("fyers", "primary"))
        assertNull(fm.canAttemptFyersAuth("primary"))

        // 3. Test Primary still works right after exchange using the newly persisted token
        val t0 = Instant.parse("2026-12-03T00:00:00Z").epochSecond
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"s":"ok","candles":[[$t0, 24500.0, 24580.0, 24480.0, 24560.0, 12000]]}"""
            )
        )
        val (candleCount, testedAt, usedSlot) = repo.testFyers("primary")
        assertEquals(1, candleCount)
        assertTrue(testedAt.isNotBlank())
        assertEquals("primary", usedSlot)
        val testReq = server.takeRequest()
        assertEquals("/api/v3/validate-authcode", testReq.path)
        val historyReq = server.takeRequest()
        assertTrue(historyReq.path.orEmpty().startsWith("/data/history"))
        assertEquals("$appId:WEBVIEW_EXCHANGED_TOKEN", historyReq.getHeader("Authorization"))
    }
}
