package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.ApplicationSettingEntity
import com.example.data.local.InMemorySecretStore
import com.example.data.local.InstrumentEntity
import com.example.data.local.SignalJoinedRow
import com.example.data.provider.FyersResolutionResult
import com.example.data.provider.FyersSymbolMapper
import com.example.data.provider.MarketDataProviders
import com.example.data.repository.EventBus
import com.example.data.repository.ProviderFailoverManager
import com.example.data.repository.ProviderRateLimiter
import com.example.data.repository.SignalIngestionService
import com.example.data.repository.VerificationService
import com.example.domain.model.Candle
import com.example.domain.model.SourceNotificationRow
import com.example.domain.parser.SignalParser
import com.example.util.TimeUtils
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class IndianMarketSymbolResolutionTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var secretStore: InMemorySecretStore
    private lateinit var eventBus: EventBus
    private lateinit var ingestion: SignalIngestionService

    @Before
    fun setUp() = runBlocking {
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
    }

    @Test
    fun `parses and normalizes MCX aliases and exact roots without leaking into mini contracts`() {
        assertEquals("CRUDEOIL", SignalParser.parseSignal("BUY CRUDE @ 6000 SL 5950 TGT 6100", "MCX").symbol)
        assertEquals("CRUDEOIL", SignalParser.parseSignal("BUY CRUDE OIL @ 6000 SL 5950 TGT 6100", "MCX").symbol)
        assertEquals("CRUDEOIL", SignalParser.parseSignal("BUY CRUDE OIL @ 6000 SL 5950 TGT 6100", "").symbol)
        assertEquals("CRUDEOILM", SignalParser.parseSignal("BUY CRUDE OIL MINI @ 6000 SL 5950 TGT 6100", "MCX").symbol)
        assertEquals("CRUDEOILM", SignalParser.parseSignal("BUY CRUDEOILM @ 6000 SL 5950 TGT 6100", "MCX").symbol)

        assertEquals("NATURALGAS", SignalParser.parseSignal("BUY NATGAS @ 250 SL 240 TGT 270", "MCX").symbol)
        assertEquals("NATURALGAS", SignalParser.parseSignal("BUY NATURAL GAS @ 250 SL 240 TGT 270", "MCX").symbol)
        assertEquals("NATURALGAS", SignalParser.parseSignal("BUY NATURAL GAS @ 250 SL 240 TGT 270", "").symbol)
        assertEquals("NATGASMINI", SignalParser.parseSignal("BUY NATGASMINI @ 250 SL 240 TGT 270", "MCX").symbol)

        assertEquals("GOLD", SignalParser.parseSignal("BUY GOLD @ 76000 SL 75600 TGT 76800", "MCX").symbol)
        assertEquals("GOLDM", SignalParser.parseSignal("BUY GOLDM @ 76000 SL 75600 TGT 76800", "MCX").symbol)
        assertEquals("SILVER", SignalParser.parseSignal("BUY SILVER @ 91000 SL 90400 TGT 92200", "MCX").symbol)
        assertEquals("SILVERM", SignalParser.parseSignal("BUY SILVERM @ 91000 SL 90400 TGT 92200", "MCX").symbol)
        assertEquals("ALUMINIUM", SignalParser.parseSignal("BUY ALUMINUM @ 240 SL 236 TGT 248", "MCX").symbol)
        assertEquals("ALUMINIUM", SignalParser.parseSignal("BUY ALUMINIUM @ 240 SL 236 TGT 248", "MCX").symbol)

        for (root in listOf("COPPER", "ZINC", "LEAD", "CARDAMOM", "COTTON", "COTTONOIL", "ELECDMBL")) {
            val parsed = SignalParser.parseSignal("BUY $root @ 1000 SL 980 TGT 1040", "")
            assertEquals("MCX", parsed.category)
            assertEquals(root, parsed.symbol)
        }
    }

    @Test
    fun `extractRootFromTradingSymbol and rowMatchesExactRootAndExchange isolate roots and segments cleanly`() {
        assertEquals("NIFTY", FyersSymbolMapper.extractRootFromTradingSymbol("NSE:NIFTY26D1024500CE"))
        assertEquals("NIFTYNXT50", FyersSymbolMapper.extractRootFromTradingSymbol("NSE:NIFTYNXT5026DEC70000CE"))
        assertEquals("NIFTYNXT50", FyersSymbolMapper.extractRootFromTradingSymbol("NIFTYNXT5030DEC26FUT"))
        assertEquals("NIFTYIT", FyersSymbolMapper.extractRootFromTradingSymbol("NSE:NIFTYIT26DECFUT"))
        assertEquals("BANKNIFTY", FyersSymbolMapper.extractRootFromTradingSymbol("BANKNIFTY24DEC2652000CE"))
        assertEquals("FINNIFTY", FyersSymbolMapper.extractRootFromTradingSymbol("FINNIFTY24DEC2624500CE"))
        assertEquals("MIDCPNIFTY", FyersSymbolMapper.extractRootFromTradingSymbol("MIDCPNIFTY24DEC2612000PE"))
        assertEquals("SENSEX", FyersSymbolMapper.extractRootFromTradingSymbol("BSE:SENSEX26D1080000CE"))
        assertEquals("BANKEX", FyersSymbolMapper.extractRootFromTradingSymbol("BSE:BANKEX26DEC55000PE"))

        assertEquals("CRUDEOIL", FyersSymbolMapper.extractRootFromTradingSymbol("MCX:CRUDEOIL26DECFUT"))
        assertEquals("CRUDEOILM", FyersSymbolMapper.extractRootFromTradingSymbol("MCX:CRUDEOILM26DECFUT"))
        assertEquals("NATURALGAS", FyersSymbolMapper.extractRootFromTradingSymbol("MCX:NATURALGAS26DECFUT"))
        assertEquals("NATGASMINI", FyersSymbolMapper.extractRootFromTradingSymbol("MCX:NATGASMINI26DECFUT"))
        assertEquals("GOLD", FyersSymbolMapper.extractRootFromTradingSymbol("MCX:GOLD26FEBFUT"))
        assertEquals("GOLDM", FyersSymbolMapper.extractRootFromTradingSymbol("MCX:GOLDM26DECFUT"))
        assertEquals("SILVER", FyersSymbolMapper.extractRootFromTradingSymbol("MCX:SILVER26MARFUT"))
        assertEquals("SILVERM", FyersSymbolMapper.extractRootFromTradingSymbol("MCX:SILVERM26FEBFUT"))
        assertEquals("ALUMINIUM", FyersSymbolMapper.extractRootFromTradingSymbol("MCX:ALUMINIUM26DECFUT"))
        assertEquals("ALUMINI", FyersSymbolMapper.extractRootFromTradingSymbol("MCX:ALUMINI26DECFUT"))

        assertEquals("ABB", FyersSymbolMapper.extractRootFromTradingSymbol("ABB30DEC266000CE"))
        assertEquals("ABBOTINDIA", FyersSymbolMapper.extractRootFromTradingSymbol("ABBOTINDIA30DEC2628000CE"))
        assertEquals("INFY", FyersSymbolMapper.extractRootFromTradingSymbol("INFY30DEC261800CE"))
        assertEquals("INFYTECH", FyersSymbolMapper.extractRootFromTradingSymbol("INFYTECH30DEC261800CE"))

        // Cross-segment check: CRUDEOIL row sitting in NFO must never pass MCX segment filter
        val wrongSegmentCrude = InstrumentEntity(
            symbol = "CRUDEOIL",
            tradingSymbol = "CRUDEOIL26DECFUT",
            instrumentToken = "1001",
            exchangeSegment = "NFO",
            instrumentType = "FUTCOM",
            expiry = "30DEC2026",
            strike = 0.0,
            lotSize = 100.0,
            tickSize = 1.0,
            rawJson = """{"name":"CRUDEOIL"}""",
            updatedAt = Instant.now().toString()
        )
        assertTrue(!FyersSymbolMapper.rowMatchesExactRootAndExchange(wrongSegmentCrude, "CRUDEOIL", setOf("MCX", "FYERS_MCX")))
    }

    @Test
    fun `resolveFromSignal never silently falls back to mini or superstring variants`() {
        val today = LocalDate.of(2026, 12, 4)
        val ts = Instant.parse("2026-12-04T06:00:00Z").toString()

        fun dummyRow(sym: String, tsSym: String, exch: String, instType: String, strike: Double = 0.0) = InstrumentEntity(
            symbol = tsSym,
            tradingSymbol = tsSym,
            instrumentToken = tsSym,
            exchangeSegment = exch,
            instrumentType = instType,
            expiry = "30DEC2026",
            strike = strike,
            lotSize = 1.0,
            tickSize = 0.05,
            rawJson = null,
            updatedAt = ts
        )

        val crudeSig = SignalJoinedRow(
            id = 1L, rawNotificationId = 1L, symbol = "CRUDE OIL", direction = "BUY",
            entryPrice = 6000.0, additionalEntries = "[]", stopLoss = 5950.0, targets = "[6100.0]",
            optionType = null, strikePrice = null, expiryDate = null, entryMode = "limit",
            parsingStatus = "parsed", parsingConfidence = 1.0, manualReviewStatus = "not_required",
            verificationStatus = "pending", finalResult = null, parsingExplanation = null,
            referenceRawNotificationId = null, referenceSignalTime = null, referenceEntryPrice = null,
            updatedAt = ts, receivedAt = ts, notificationTime = ts, sourceApp = "Telegram", channel = "MCX",
            category = "MCX", title = null, message = "BUY CRUDE OIL @ 6000", notificationId = null,
            isDuplicate = 0, duplicateOf = null, duplicateReason = null, duplicateGroupId = null,
            firstScheduledAt = null, nextScheduledAt = null, lastVerifiedAt = null, lastResult = null,
            schedulerStatus = null, verificationTimeframe = null, entryHitAt = null, targetHitAt = null,
            stopLossHitAt = null, eventsJson = null, tradeDetail = null, pnlAmount = null,
            pnlCurrency = null, tradesCount = null, legsJson = null, maxTpHit = 0,
            allTargetsHit = null, closedBySlAfterTp = 0, tp1PnlAmount = null, tp2PnlAmount = null,
            tp3PnlAmount = null, highestTpPnlAmount = null, slPnlAmount = null, tpLevelsJson = null
        )

        // Only CRUDEOILM exists in master -> MUST stay Unresolved (no mini fallback!)
        val onlyMiniRes = FyersSymbolMapper.resolveFromSignal(
            crudeSig,
            listOf(dummyRow("CRUDEOILM", "MCX:CRUDEOILM26DECFUT", "FYERS_MCX", "FUTCOM")),
            today
        )
        assertTrue(onlyMiniRes is FyersResolutionResult.Unresolved)

        // Exact CRUDEOIL exists alongside CRUDEOILM -> picks exact MCX:CRUDEOIL26DECFUT
        val exactCrudeRes = FyersSymbolMapper.resolveFromSignal(
            crudeSig,
            listOf(
                dummyRow("CRUDEOILM", "MCX:CRUDEOILM26DECFUT", "FYERS_MCX", "FUTCOM"),
                dummyRow("CRUDEOIL", "MCX:CRUDEOIL26DECFUT", "FYERS_MCX", "FUTCOM")
            ),
            today
        )
        assertTrue(exactCrudeRes is FyersResolutionResult.Resolved)
        assertEquals("MCX:CRUDEOIL26DECFUT", (exactCrudeRes as FyersResolutionResult.Resolved).fyersSymbol)

        // NIFTY signal with only NIFTYNXT50 / FINNIFTY / NIFTYIT in master -> MUST stay Unresolved
        val niftySig = crudeSig.copy(
            symbol = "NIFTY", category = "Index Options",
            entryPrice = 120.0, stopLoss = 100.0, targets = "[150.0]",
            strikePrice = 24500.0, optionType = "CE"
        )
        val noExactNifty = FyersSymbolMapper.resolveFromSignal(
            niftySig,
            listOf(
                dummyRow("NIFTYNXT50", "NSE:NIFTYNXT5026DEC24500CE", "FYERS_NSE", "OPTIDX", 24500.0),
                dummyRow("FINNIFTY", "NSE:FINNIFTY26DEC24500CE", "FYERS_NSE", "OPTIDX", 24500.0),
                dummyRow("NIFTYIT", "NSE:NIFTYIT26DEC24500CE", "FYERS_NSE", "OPTIDX", 24500.0)
            ),
            today
        )
        assertTrue(noExactNifty is FyersResolutionResult.Unresolved)
    }

    @Test
    fun `Angel One and FYERS shared flow fetches candles across Index Options Stock Options and MCX while rejecting variant fallback and cross-segment collisions`() = runBlocking {
        secretStore.putProviderSecrets("angel_one", mapOf("api_key" to "ak", "client_id" to "C1", "password" to "1234", "totp_secret" to "JBSWY3DPEHPK3PXP"))
        secretStore.putProviderSecrets("fyers", mapOf("app_id" to "APP123-100", "access_token" to "tok123"))

        val fakeProviders = object : MarketDataProviders {
            override suspend fun fetchBinanceCandles(symbol: String, interval: String, start: Instant, end: Instant, config: Map<String, Any?>): List<Candle> = emptyList()
            override suspend fun fetchTwelveDataCandles(symbol: String, interval: String, start: Instant?, end: Instant?, config: Map<String, Any?>, apiKey: String): Pair<List<Candle>, Double> = emptyList<Candle>() to 0.0
            override suspend fun authenticateAngelOne(secrets: Map<String, String>, forceRefresh: Boolean) = "jwt" to TimeUtils.utcNowIso()
            override suspend fun searchAngelScrip(jwtToken: String, apiKey: String, exchange: String, searchSymbol: String): List<JSONObject> {
                // Simulate live search returning ONLY mini/variant symbols for unmapped exact roots!
                return when {
                    "GOLD" in searchSymbol -> listOf(
                        JSONObject(mapOf("exchange" to "MCX", "tradingsymbol" to "GOLDM30DEC26FUT", "symboltoken" to "99001"))
                    )
                    "INFY" in searchSymbol -> listOf(
                        JSONObject(mapOf("exchange" to "NFO", "tradingsymbol" to "INFYTECH30DEC261800CE", "symboltoken" to "99002"))
                    )
                    else -> emptyList()
                }
            }
            override suspend fun fetchAngelCandles(jwtToken: String, apiKey: String, exchange: String, symbolToken: String, interval: String, startIstFormatted: String, endIstFormatted: String): List<Candle> {
                val base = Instant.now().minus(Duration.ofMinutes(15))
                val (low, mid, high) = when (symbolToken) {
                    "51001" -> Triple(115.0, 125.0, 155.0) // NIFTY 24500 CE
                    "52001" -> Triple(78.0, 85.0, 125.0)   // ABB 6000 CE
                    "53001" -> Triple(5990.0, 6020.0, 6200.0) // CRUDEOIL FUT
                    "53009" -> Triple(1490.0, 1520.0, 1800.0) // CARDAMOM FUT
                    else -> Triple(10.0, 15.0, 20.0)
                }
                return (0..13).map { i ->
                    val ts = TimeUtils.truncateToMinute(base.plusSeconds(i * 60L)).toString()
                    if (i < 6) {
                        Candle("angel_one", symbolToken, exchange, "ONE_MINUTE", ts, mid, mid, low, mid, 100.0)
                    } else {
                        Candle("angel_one", symbolToken, exchange, "ONE_MINUTE", ts, mid, high, mid, high, 100.0)
                    }
                }
            }
            override suspend fun downloadAngelScripMaster(): JSONArray = JSONArray()
        }

        val vs = VerificationService(
            db = db,
            secretStore = secretStore,
            providers = fakeProviders,
            eventBus = eventBus,
            failover = ProviderFailoverManager(),
            rateLimiter = ProviderRateLimiter()
        )

        val now = Instant.now()
        val istToday = now.atZone(ZoneOffset.ofHoursMinutes(5, 30)).toLocalDate()
        val expNear = istToday.plusDays(3).format(DateTimeFormatter.ofPattern("ddMMMyyyy", Locale.US)).uppercase(Locale.US)
        val expFar = istToday.plusDays(10).format(DateTimeFormatter.ofPattern("ddMMMyyyy", Locale.US)).uppercase(Locale.US)
        val tSig = TimeUtils.truncateToMinute(now.minus(Duration.ofMinutes(12)))

        // Seed distractors + exact contracts across all 3 categories
        suspend fun seedInst(sym: String, tsym: String, tok: String, exch: String, instType: String, exp: String, strike: Double, rawName: String? = null) {
            db.marketDao().upsertInstrument(
                symbol = tsym, tradingSymbol = tsym, token = tok, exchange = exch, instType = instType,
                expiry = exp, strike = strike, lotSize = 1.0, tickSize = 0.05,
                rawJson = rawName?.let { """{"name":"$it","token":"$tok"}""" }, updatedAt = now.toString()
            )
        }

        // Index Options: NIFTY exact (near + far expiry for expiry-selection preservation) + NIFTYNXT50/FINNIFTY distractors
        seedInst("NIFTYNXT50", "NIFTYNXT50${expNear.take(5)}${expNear.takeLast(2)}24500CE", "51999", "NFO", "OPTIDX", expNear, 2450000.0, "NIFTYNXT50")
        seedInst("FINNIFTY", "FINNIFTY${expNear.take(5)}${expNear.takeLast(2)}24500CE", "51998", "NFO", "OPTIDX", expNear, 2450000.0, "FINNIFTY")
        seedInst("NIFTY", "NIFTY${expFar.take(5)}${expFar.takeLast(2)}24500CE", "51002", "NFO", "OPTIDX", expFar, 2450000.0, "NIFTY")
        seedInst("NIFTY", "NIFTY${expNear.take(5)}${expNear.takeLast(2)}24500CE", "51001", "NFO", "OPTIDX", expNear, 2450000.0, "NIFTY")

        // Stock Options: ABB exact + ABBOTINDIA distractor
        seedInst("ABBOTINDIA", "ABBOTINDIA${expNear.take(5)}${expNear.takeLast(2)}6000CE", "52999", "NFO", "OPTSTK", expNear, 600000.0, "ABBOTINDIA")
        seedInst("ABB", "ABB${expNear.take(5)}${expNear.takeLast(2)}6000CE", "52001", "NFO", "OPTSTK", expNear, 600000.0, "ABB")

        // MCX: CRUDEOILM distractor + CRUDEOIL exact + wrong-segment CARDAMOM in NFO vs real CARDAMOM in MCX
        seedInst("CRUDEOILM", "CRUDEOILM${expNear.take(5)}${expNear.takeLast(2)}FUT", "53999", "MCX", "FUTCOM", expNear, 0.0, "CRUDEOILM")
        seedInst("CRUDEOIL", "CRUDEOIL${expNear.take(5)}${expNear.takeLast(2)}FUT", "53001", "MCX", "FUTCOM", expNear, 0.0, "CRUDEOIL")
        seedInst("CARDAMOM", "CARDAMOM${expNear.take(5)}${expNear.takeLast(2)}FUT", "53998", "NFO", "FUTCOM", expNear, 0.0, "CARDAMOM")
        seedInst("CARDAMOM", "CARDAMOM${expNear.take(5)}${expNear.takeLast(2)}FUT", "53009", "MCX", "FUTCOM", expNear, 0.0, "CARDAMOM")

        // Also seed ONLY GOLDM in MCX (no exact GOLD) -> should NOT fall back to GOLDM!
        seedInst("GOLDM", "GOLDM${expNear.take(5)}${expNear.takeLast(2)}FUT", "53888", "MCX", "FUTCOM", expNear, 0.0, "GOLDM")

        val (idNifty, _) = ingestion.ingest(SourceNotificationRow(receivedAt = tSig.toString(), notificationTime = tSig.toString(), channel = "Idx", category = "Index Options", message = "BUY NIFTY 24500 CE @ 120 SL 100 TGT 150", notificationId = "im-1"))
        val (idAbb, _) = ingestion.ingest(SourceNotificationRow(receivedAt = tSig.toString(), notificationTime = tSig.toString(), channel = "Stk", category = "Stock Options", message = "BUY ABB 6000 CE @ 80 SL 60 TGT 120", notificationId = "im-2"))
        val (idCrude, _) = ingestion.ingest(SourceNotificationRow(receivedAt = tSig.toString(), notificationTime = tSig.toString(), channel = "Mcx", category = "MCX", message = "BUY CRUDE OIL @ 6000\nSL 5950\nTGT 6100", notificationId = "im-3"))
        val (idCardamom, _) = ingestion.ingest(SourceNotificationRow(receivedAt = tSig.toString(), notificationTime = tSig.toString(), channel = "Mcx", category = "MCX", message = "BUY CARDAMOM @ 1500\nSL 1450\nTGT 1600", notificationId = "im-4"))
        val (idGoldMissing, _) = ingestion.ingest(SourceNotificationRow(receivedAt = tSig.toString(), notificationTime = tSig.toString(), channel = "Mcx", category = "MCX", message = "BUY GOLD @ 76000 SL 75600 TGT 76800", notificationId = "im-5"))
        val (idInfyMissing, _) = ingestion.ingest(SourceNotificationRow(receivedAt = tSig.toString(), notificationTime = tSig.toString(), channel = "Stk", category = "Stock Options", message = "BUY INFY 1800 CE @ 40 SL 30 TGT 60", notificationId = "im-6"))

        // Verify resolution chooses nearest expiry of exact root, never distractor or wrong segment
        assertEquals("angel_one" to "NFO:51001", vs.resolveSignalProvider(db.coreDao().getSignalJoinedById(idNifty!!)!!, allowNetworkResolution = false))
        assertEquals("angel_one" to "NFO:52001", vs.resolveSignalProvider(db.coreDao().getSignalJoinedById(idAbb!!)!!, allowNetworkResolution = false))
        assertEquals("angel_one" to "MCX:53001", vs.resolveSignalProvider(db.coreDao().getSignalJoinedById(idCrude!!)!!, allowNetworkResolution = false))
        assertEquals("angel_one" to "MCX:53009", vs.resolveSignalProvider(db.coreDao().getSignalJoinedById(idCardamom!!)!!, allowNetworkResolution = false))

        // Valid signals across all 3 Indian categories fetch candles and verify to target_hit
        val batchRes = vs.processSignalsBatch(listOf(idNifty, idAbb, idCrude, idCardamom), runType = "manual")
        assertEquals(4, batchRes.size)
        assertTrue(
            "Expected all target_hit, got: ${batchRes.map { "${it.signalId}:${it.status}:${it.detail}" }}",
            batchRes.all { it.status == "target_hit" }
        )

        // Unmatched exact roots (GOLD when only GOLDM exists, INFY when live search only returns INFYTECH) stay unresolved with clear mismatch detail
        val goldOut = vs.processSignal(idGoldMissing!!, runType = "manual")
        assertEquals("awaiting_market_data", goldOut.status)
        assertTrue("Expected clear mismatch detail mentioning GOLD/GOLDM, got: ${goldOut.detail}", goldOut.detail.contains("GOLDM") || goldOut.detail.contains("Exact contract"))

        val infyOut = vs.processSignal(idInfyMissing!!, runType = "manual")
        assertEquals("awaiting_market_data", infyOut.status)
        assertTrue("Expected unresolved INFY contract without matching INFYTECH, got: ${infyOut.detail}", infyOut.detail.contains("Exact contract") || infyOut.detail.contains("INFY"))

        // Switch Indian provider mode to fyers_only and confirm MCX + Index + Stock exact resolution & isolation
        db.coreDao().upsertSetting(ApplicationSettingEntity("indian_market_provider", "fyers_only", now.toString()))
        val fyersCrude = vs.resolveSignalProvider(db.coreDao().getSignalJoinedById(idCrude)!!, allowNetworkResolution = false)
        assertEquals("fyers", fyersCrude.first)
        assertTrue(fyersCrude.second.startsWith("MCX:CRUDEOIL") && !fyersCrude.second.startsWith("MCX:CRUDEOILM"))

        val fyersGoldMissing = vs.resolveSignalProvider(db.coreDao().getSignalJoinedById(idGoldMissing)!!, allowNetworkResolution = false)
        assertEquals("fyers", fyersGoldMissing.first)
        assertTrue("Expected FYERS UNRESOLVED for missing exact GOLD, got: ${fyersGoldMissing.second}", fyersGoldMissing.second.startsWith(VerificationService.FYERS_UNRESOLVED_PREFIX))
        assertTrue(fyersGoldMissing.second.contains("GOLDM"))
    }
}
