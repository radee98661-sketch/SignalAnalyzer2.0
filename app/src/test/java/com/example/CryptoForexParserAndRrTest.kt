package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.InMemorySecretStore
import com.example.data.provider.GoogleSheetsSyncClient
import com.example.data.provider.MarketDataProviders
import com.example.data.repository.EventBus
import com.example.data.repository.InboxStatsAggregator
import com.example.data.repository.ProviderFailoverManager
import com.example.data.repository.ProviderRateLimiter
import com.example.data.repository.SignalEditPayload
import com.example.data.repository.SignalIngestionService
import com.example.data.repository.SignalRepository
import com.example.data.repository.VerificationService
import com.example.domain.model.Candle
import com.example.domain.model.SourceNotificationRow
import com.example.domain.parser.CustomFormatTemplateEngine
import com.example.domain.parser.DefaultRulesEngine
import com.example.domain.parser.ExpectedSignalFields
import com.example.domain.parser.ParserConstants
import com.example.domain.parser.SignalParser
import com.example.domain.verification.SignalLifecyclePolicy
import com.example.util.TimeUtils
import kotlinx.coroutines.runBlocking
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
import java.time.temporal.ChronoUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CryptoForexParserAndRrTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var secretStore: InMemorySecretStore
    private lateinit var eventBus: EventBus
    private lateinit var ingestion: SignalIngestionService
    private lateinit var verificationService: VerificationService
    private lateinit var repo: SignalRepository

    private var twelveDataHandler: (String, Instant?, Instant?) -> Pair<List<Candle>, Double> =
        { _, _, _ -> emptyList<Candle>() to 0.0 }

    private val fakeProviders = object : MarketDataProviders {
        override suspend fun fetchBinanceCandles(
            symbol: String,
            interval: String,
            start: Instant,
            end: Instant,
            config: Map<String, Any?>
        ): List<Candle> = emptyList()

        override suspend fun fetchTwelveDataCandles(
            symbol: String,
            interval: String,
            start: Instant?,
            end: Instant?,
            config: Map<String, Any?>,
            apiKey: String
        ): Pair<List<Candle>, Double> = twelveDataHandler(symbol, start, end)

        override suspend fun authenticateAngelOne(secrets: Map<String, String>, forceRefresh: Boolean) =
            "fake_jwt" to TimeUtils.utcNowIso()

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
    fun setup() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.initializeDefaults()
        secretStore = InMemorySecretStore()
        secretStore.putProviderSecrets("twelve_data", mapOf("api_key" to "test-key"))
        eventBus = EventBus()
        ingestion = SignalIngestionService(db, eventBus)
        verificationService = VerificationService(
            db = db,
            secretStore = secretStore,
            providers = fakeProviders,
            eventBus = eventBus,
            rateLimiter = ProviderRateLimiter(clockMs = { 0L }, sleeper = {}),
            failover = ProviderFailoverManager()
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
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `crypto 1326 USELESS captures 2nd entry, dash-row TPs, and SL`() {
        val msg = """
            👍THE WOLF SCALPER👍

            🚀 SHORT: ${'$'}USELESS/USDT
            LEVERAGE: 50x

            ✔️ENTRY PRICE: 0.07650 
            ✔️ 2nd ENTRY: 0.07780
            ——————
            ☄️TAKE- PROFIT

            0.07550 - 0.07400 - 0.0700

            STOP LOSS:  0.0800

            CLICK TO JOIN BITUNIX

            #WE_STAND_WITH_PALESTINE 🇵🇸

            REACTIONS?
        """.trimIndent()

        val parsed = SignalParser.parseSignal(msg, "Crypto")
        assertEquals("parsed", parsed.status)
        assertEquals("USELESSUSDT", parsed.symbol)
        assertEquals("SELL", parsed.direction)
        assertEquals(0.0765, parsed.entryPrice!!, 1e-8)
        assertEquals(listOf(0.0778), parsed.additionalEntries)
        assertEquals(0.08, parsed.stopLoss!!, 1e-8)
        assertEquals(listOf(0.0755, 0.074, 0.07), parsed.targets)
    }

    @Test
    fun `crypto 1265 MARSCOIN strips circled bullets and parses RISK LIMIT SL and ENTRY AREA`() {
        val msg = """
            🪙 PAIR: #MARSCOIN/USDT

            ⚔️ POSITION: LONG • 10X - 30X

            📌 ENTRY AREA 0.0355 - 0.035

            🎯 PROFIT TARGETS

            ① 0.0365
            ② 0.0380
            ③ 0.0410
            ④ 0.0470

            🛡 RISK LIMIT 0.030
            ⚡️ Precision Setup
            📊 Trade With Proper Risk Management
            💸💸💸💸💸💸 @BT20X_VIP✔️✔️
        """.trimIndent()

        val parsed = SignalParser.parseSignal(msg, "Crypto")
        assertEquals("parsed", parsed.status)
        assertEquals("MARSCOINUSDT", parsed.symbol)
        assertEquals("BUY", parsed.direction)
        assertEquals(0.035, parsed.entryPrice!!, 1e-8)
        assertEquals(listOf(0.0355), parsed.additionalEntries)
        assertEquals(0.03, parsed.stopLoss!!, 1e-8)
        assertEquals(listOf(0.0365, 0.038, 0.041, 0.047), parsed.targets)
    }

    @Test
    fun `crypto 1247 MARSCOIN parses colon-dash SL and masks Margin Use sizing line`() {
        val msg = """
            🐳 MARSCOIN/USDT #LONG🐳

            ✳️ ENTRY :- 0.03550 - 0.03400

            💢 LEVERAGE :- 20X

            🔖 TARGET :-

            1 : 0.037
            2 : 0.040
            3 : 0.044

            ⛔️ STOP-LOSS :- 0.03020

            ☝️ Margin Use 2–3% 

            🟢 POWERED BY :- @WhalesCircle
        """.trimIndent()

        val parsed = SignalParser.parseSignal(msg, "Crypto")
        assertEquals("parsed", parsed.status)
        assertEquals("MARSCOINUSDT", parsed.symbol)
        assertEquals("BUY", parsed.direction)
        assertEquals(0.034, parsed.entryPrice!!, 1e-8)
        assertEquals(listOf(0.0355), parsed.additionalEntries)
        assertEquals(0.0302, parsed.stopLoss!!, 1e-8)
        assertEquals(listOf(0.037, 0.04, 0.044), parsed.targets)
    }

    @Test
    fun `crypto 1041 SKY_USDT parses underscore symbol and masks 1 percent margin line`() {
        val msg = """
            #SKY_USDT  SHORT🔽🔽

            ⌛LEVERAGE : 20X TO 75X

            📊   ENTRY  (0.05055)(0.05070)


            🪙 TARGETS 

            🥇  0.04995

            🥈 0.04935



              ⚠️ STOPLOSS : 0.05150

            📣

            💥Use only 1%margin of your total portfolio❤️😘😇
        """.trimIndent()

        val parsed = SignalParser.parseSignal(msg, "Crypto")
        assertEquals("parsed", parsed.status)
        assertEquals("SKYUSDT", parsed.symbol)
        assertEquals("SELL", parsed.direction)
        assertEquals(0.05055, parsed.entryPrice!!, 1e-8)
        assertEquals(listOf(0.0507), parsed.additionalEntries)
        assertEquals(0.0515, parsed.stopLoss!!, 1e-8)
        assertEquals(listOf(0.04995, 0.04935), parsed.targets)

        // Also auto-detects as Crypto when category is blank
        val autoParsed = SignalParser.parseSignal(msg, "")
        assertEquals("SKYUSDT", autoParsed.symbol)
    }

    @Test
    fun `crypto 897 BTC USD normalizes to BTCUSDT and parses dollar-prefixed SL and targets`() {
        val msg = """
            BTC/USD SELL

            Entry : ${'$'} 61665

            Target1: ${'$'}  61327 
            Target2: ${'$'}  60418 
            Target3: ${'$'}  58560 

            SL : ${'$'} 63139
        """.trimIndent()

        val parsed = SignalParser.parseSignal(msg, "Crypto")
        assertEquals("parsed", parsed.status)
        assertEquals("BTCUSDT", parsed.symbol)
        assertEquals("SELL", parsed.direction)
        assertEquals(61665.0, parsed.entryPrice!!, 1e-8)
        assertEquals(63139.0, parsed.stopLoss!!, 1e-8)
        assertEquals(listOf(61327.0, 60418.0, 58560.0), parsed.targets)
    }

    @Test
    fun `forex 1306 XAUUSD Sell parses spaced SL at-sign without stealing TP at-sign and applies 1to1 RR`() {
        val msg = """
            XAUUSD Sell 3657/3660

            TP1. @ 3654
            TP2. @ 3651
            TP3. @ 3647
            TP4. @ 3644
            TP5. @ 3640
            TP6. @ 3633

            SL     @ 3670
        """.trimIndent()

        // Pure raw parse (RR disabled)
        val raw = SignalParser.parseSignal(msg, "Forex", forexRrConfig = null)
        assertEquals("parsed", raw.status)
        assertEquals("XAUUSD", raw.symbol)
        assertEquals("SELL", raw.direction)
        assertEquals(3657.0, raw.entryPrice!!, 1e-6)
        assertEquals(listOf(3660.0), raw.additionalEntries)
        assertEquals(3670.0, raw.stopLoss!!, 1e-6)
        assertEquals(listOf(3654.0, 3651.0, 3647.0, 3644.0, 3640.0, 3633.0), raw.targets)

        // With Forex 1:1 RR enabled: avg = 3658.5, SL = 3670 -> risk = 11.5 -> 1:1 TP1 = 3647.0, keep strictly < 3647.0
        val withRr = SignalParser.parseSignal(msg, "Forex", forexRrConfig = DefaultRulesEngine.ForexRrConfig(enabled = true))
        assertEquals(3670.0, withRr.stopLoss!!, 1e-6)
        assertEquals(listOf(3647.0, 3644.0, 3640.0, 3633.0), withRr.targets)
    }

    @Test
    fun `forex 1286 Gold Buy Now parses leading numbered underscore TP and applies 1to1 RR from average entry`() {
        val msg = """
            Gold Buy Now 3656 - 3652

            1_TP 3660
            2_TP 3663
            3_TP 3666
            4_TP 3671
            5_TP 3676

            Stop Loss 3643
        """.trimIndent()

        val raw = SignalParser.parseSignal(msg, "Forex", forexRrConfig = null)
        assertEquals("parsed", raw.status)
        assertEquals("XAUUSD", raw.symbol)
        assertEquals("BUY", raw.direction)
        assertEquals(3656.0, raw.entryPrice!!, 1e-6)
        assertEquals(listOf(3652.0), raw.additionalEntries)
        assertEquals(3643.0, raw.stopLoss!!, 1e-6)
        assertEquals(listOf(3660.0, 3663.0, 3666.0, 3671.0, 3676.0), raw.targets)

        // avgEntry = 3654, SL = 3643 -> risk = 11 -> 1:1 TP1 = 3665, keep strictly > 3665 (3666, 3671, 3676)
        val withRr = SignalParser.parseSignal(msg, "Forex", forexRrConfig = DefaultRulesEngine.ForexRrConfig(enabled = true))
        assertEquals(3643.0, withRr.stopLoss!!, 1e-6)
        assertEquals(listOf(3665.0, 3666.0, 3671.0, 3676.0), withRr.targets)
    }

    @Test
    fun `forex no-SL fallback uses 10 points on Gold and indices and 100 pips on FX pairs`() {
        val cfg = DefaultRulesEngine.ForexRrConfig(enabled = true, defaultSlPoints = 10.0, defaultSlPips = 100.0)

        // Short 3-token teaser still stays waiting_setup (teaser behavior preserved)
        val teaserOnly = SignalParser.parseSignal("Gold buy 3500", "Forex", forexRrConfig = cfg)
        assertEquals("waiting_setup", teaserOnly.status)

        // Full setup with Entry but no SL or TPs -> Gold 10-point fallback SL=3490, TP1=3510
        val goldBuy = SignalParser.parseSignal("XAUUSD BUY\nEntry: 3500", "Forex", forexRrConfig = cfg)
        assertEquals("parsed", goldBuy.status)
        assertEquals(3500.0, goldBuy.entryPrice!!, 1e-6)
        assertEquals(3490.0, goldBuy.stopLoss!!, 1e-6)
        assertEquals(listOf(3510.0), goldBuy.targets)
        assertTrue(goldBuy.defaultSlApplied)

        val goldSellWithFarTp = SignalParser.parseSignal("Gold SELL 3500\nTP1 3495\nTP2 3480", "Forex", forexRrConfig = cfg)
        assertEquals(3510.0, goldSellWithFarTp.stopLoss!!, 1e-6)
        assertEquals(listOf(3490.0, 3480.0), goldSellWithFarTp.targets)

        val us30Buy = SignalParser.parseSignal("US30 BUY\nEntry: 43000", "Forex", forexRrConfig = cfg)
        assertEquals(42990.0, us30Buy.stopLoss!!, 1e-6)
        assertEquals(listOf(43010.0), us30Buy.targets)

        val eurUsdBuy = SignalParser.parseSignal("EURUSD BUY\nEntry: 1.1000", "Forex", forexRrConfig = cfg)
        assertEquals(1.0900, eurUsdBuy.stopLoss!!, 1e-5)
        assertEquals(listOf(1.1100), eurUsdBuy.targets)

        val usdJpySell = SignalParser.parseSignal("USDJPY SELL\nEntry: 150.00", "Forex", forexRrConfig = cfg)
        assertEquals(151.0, usdJpySell.stopLoss!!, 1e-4)
        assertEquals(listOf(149.0), usdJpySell.targets)
    }

    @Test
    fun `end-to-end ingestion, settings toggle off, reparse, and market_now lock respect Forex 1to1 RR`() = runBlocking {
        val t0 = Instant.now().truncatedTo(ChronoUnit.MINUTES).minus(20, ChronoUnit.MINUTES)
        val goldMsg = """
            Gold Buy Now 3656 - 3652

            1_TP 3660
            2_TP 3663
            3_TP 3666

            Stop Loss 3643
        """.trimIndent()

        // Default setting is enabled -> 1:1 RR applied on ingestion
        ingestion.ingest(
            SourceNotificationRow(
                receivedAt = t0.toString(),
                notificationTime = t0.toString(),
                channel = "GoldVIP",
                category = "Forex",
                message = goldMsg,
                notificationId = "fx-rr-1"
            )
        )
        val firstSignal = repo.getSignals(category = "Forex").first()
        assertEquals(3643.0, firstSignal.row.stopLoss!!, 1e-6)
        assertEquals(listOf(3665.0, 3666.0), firstSignal.targets)

        // Toggle OFF in Settings -> reparse reverts to original signal TPs
        repo.saveSettings(mapOf("forex_rr_1to1_enabled" to "false"))
        val reparsedOff = repo.reparseSignal(firstSignal.row.id)
        assertNotNull(reparsedOff)
        assertEquals(listOf(3660.0, 3663.0, 3666.0), reparsedOff!!.targets)

        // Toggle back ON with custom 15 pt Gold fallback -> market_now signal locks candle open and applies 15-pt SL/TP
        repo.saveSettings(
            mapOf(
                "forex_rr_1to1_enabled" to "true",
                "forex_default_sl_points" to "15"
            )
        )
        val tMarket = Instant.now().truncatedTo(ChronoUnit.MINUTES).minus(10, ChronoUnit.MINUTES)
        ingestion.ingest(
            SourceNotificationRow(
                receivedAt = tMarket.toString(),
                notificationTime = tMarket.toString(),
                channel = "GoldVIP",
                category = "Forex",
                message = "XAUUSD BUY NOW\nTP 3508\nTP 3525",
                notificationId = "fx-rr-market-now"
            )
        )
        val marketSig = repo.getSignals(category = "Forex").first { it.row.notificationId == "fx-rr-market-now" }
        assertEquals("market_now", marketSig.row.entryMode)
        assertFalse(marketSig.row.entryPrice != null)

        // Feed candle opening at 3500 -> should lock entry=3500, SL=3485 (15 pts), TP1=3515, TP2=3525 (dropping 3508 < 3515)
        twelveDataHandler = { _, _, _ ->
            listOf(
                Candle("twelve_data", "XAUUSD", "FOREX", "1m", tMarket.toString(), 3500.0, 3504.0, 3498.0, 3502.0, 10.0),
                Candle("twelve_data", "XAUUSD", "FOREX", "1m", tMarket.plus(1, ChronoUnit.MINUTES).toString(), 3502.0, 3516.0, 3501.0, 3515.0, 12.0)
            ) to 1.0
        }
        verificationService.processSignal(marketSig.row.id, runType = "manual")
        val afterLock = repo.getSignals(category = "Forex").first { it.row.id == marketSig.row.id }
        assertEquals(3500.0, afterLock.row.entryPrice!!, 1e-6)
        assertEquals(3485.0, afterLock.row.stopLoss!!, 1e-6)
        assertEquals(listOf(3515.0, 3525.0), afterLock.targets)
        assertEquals("target_hit", afterLock.row.verificationStatus)
    }

    @Test
    fun `forex teaser merge computes 1to1 TP from merged average entry`() = runBlocking {
        val tTeaser = Instant.now().truncatedTo(ChronoUnit.MINUTES).minus(15, ChronoUnit.MINUTES)
        val tFull = tTeaser.plus(2, ChronoUnit.MINUTES)

        // Teaser entry = 3658, full entry = 3654, SL = 3646 -> merged avg = 3656, risk = 10 -> 1:1 TP1 = 3666
        // Original TPs: 3662 (dropped <= 3666), 3670 (kept > 3666)
        ingestion.ingest(
            SourceNotificationRow(
                receivedAt = tTeaser.toString(),
                notificationTime = tTeaser.toString(),
                channel = "FxTeaserCh",
                category = "Forex",
                message = "Gold buy 3658",
                notificationId = "fx-teaser-rr-1"
            )
        )
        ingestion.ingest(
            SourceNotificationRow(
                receivedAt = tFull.toString(),
                notificationTime = tFull.toString(),
                channel = "FxTeaserCh",
                category = "Forex",
                message = "XAUUSD BUY 3654\nSL 3646\nTP1 3662\nTP2 3670",
                notificationId = "fx-teaser-rr-2"
            )
        )

        val full = repo.getSignals(category = "Forex", notificationFilter = "primary").first()
        assertEquals(3658.0, full.row.entryPrice!!, 1e-6)
        assertEquals(listOf(3654.0), full.additionalEntries)
        assertEquals(3646.0, full.row.stopLoss!!, 1e-6)
        assertEquals(listOf(3666.0, 3670.0), full.targets)
    }

    @Test
    fun `gold 0_01 lot sizing applies via Forex category or XAUUSD override and recalculates verified trades immediately`() = runBlocking {
        // 1. Category-level Forex lots = 0.01 must NOT be shadowed by seeded XAUUSD override
        val rulesCatLevel = com.example.domain.parser.ParserConstants.defaultSlSeed()
        rulesCatLevel["FOREX"] = rulesCatLevel["FOREX"]!!.copy(lots = 0.01)
        val profXau = DefaultRulesEngine.resolveInstrumentProfile(rulesCatLevel, "Forex", "XAUUSD")
        assertEquals("FOREX", profXau.category)
        assertEquals(0.01, profXau.lots, 1e-8)
        assertEquals(100.0, profXau.lotSize!!, 1e-8)

        // 2. Forex category with symbol "GOLD" must stay FOREX (not MCX) and inherit XAUUSD lotSize
        val profGoldAlias = DefaultRulesEngine.resolveInstrumentProfile(rulesCatLevel, "Forex", "GOLD")
        assertEquals("FOREX", profGoldAlias.category)
        assertEquals(0.01, profGoldAlias.lots, 1e-8)
        assertEquals(100.0, profGoldAlias.lotSize!!, 1e-8)

        // 3. Ingest & verify a Gold trade under default 0.01 lot (+10 pts -> $10.00, "0.01 lot × 100")
        val tSig = Instant.now().truncatedTo(ChronoUnit.MINUTES).minus(10, ChronoUnit.MINUTES)
        ingestion.ingest(
            SourceNotificationRow(
                receivedAt = tSig.toString(),
                notificationTime = tSig.toString(),
                channel = "GoldDesk",
                category = "Forex",
                message = "XAUUSD BUY 3500\nSL 3490\nTP 3510",
                notificationId = "gold-lot-recalc-1"
            )
        )
        val sigId = repo.getSignals(category = "Forex").first().row.id
        twelveDataHandler = { _, _, _ ->
            listOf(
                Candle("twelve_data", "XAUUSD", "FOREX", "1m", tSig.toString(), 3500.0, 3504.0, 3499.0, 3503.0, 10.0),
                Candle("twelve_data", "XAUUSD", "FOREX", "1m", tSig.plus(1, ChronoUnit.MINUTES).toString(), 3503.0, 3512.0, 3502.0, 3511.0, 12.0)
            ) to 1.0
        }
        val vOut = verificationService.processSignal(sigId, "manual")
        assertEquals("target_hit", vOut.status)
        assertEquals(10.0, vOut.pnlAmount, 1e-2)

        val beforeSave = repo.getSignalEnriched(sigId)!!
        assertEquals("0.01 lot × 100", beforeSave.legs.first().positionLabel)
        assertEquals(10.0, beforeSave.pnlAmount, 1e-2)

        // 4. Now save 1.0 lot for Gold (XAUUSD) in Settings -> existing verified trade must immediately recalculate to $1000.00 & "1 lot × 100"
        val updatedRules = repo.getDefaultSlRules()
        val fx = updatedRules["FOREX"]!!
        fx.symbols["XAUUSD"] = fx.symbols["XAUUSD"]!!.copy(lots = 1.0)
        val recalculated = repo.saveDefaultSlRules(updatedRules)
        assertEquals(1, recalculated)

        val afterSave = repo.getSignalEnriched(sigId)!!
        assertEquals("1 lot × 100", afterSave.legs.first().positionLabel)
        assertEquals(1000.0, afterSave.pnlAmount, 1e-2)
        assertEquals(1000.0, afterSave.tp1PnlAmount, 1e-2)
        assertEquals(-1000.0, afterSave.slPnlAmount, 1e-2)
    }

    @Test
    fun `past forex signal reparse applies 1to1 RR and subsequent process updates outcome`() = runBlocking {
        // Ingest with Forex 1:1 RR disabled (simulating a past signal before the update)
        repo.saveSettings(mapOf("forex_rr_1to1_enabled" to "false"))
        val tSig = Instant.now().truncatedTo(ChronoUnit.MINUTES).minus(10, ChronoUnit.MINUTES)
        ingestion.ingest(
            SourceNotificationRow(
                receivedAt = tSig.toString(),
                notificationTime = tSig.toString(),
                channel = "GoldDesk",
                category = "Forex",
                message = "XAUUSD BUY 3500\nSL 3490\nTP1 3504\nTP2 3515",
                notificationId = "gold-reparse-rr-1"
            )
        )
        val sigId = repo.getSignals(category = "Forex").first().row.id
        assertEquals(listOf(3504.0, 3515.0), repo.getSignalEnriched(sigId)!!.targets)

        // Candle rises to 3506 (hits old TP1=3504, does NOT hit new 1:1 TP1=3510) then drops to 3488 (hits SL=3490)
        twelveDataHandler = { _, _, _ ->
            listOf(
                Candle("twelve_data", "XAUUSD", "FOREX", "1m", tSig.toString(), 3500.0, 3506.0, 3499.0, 3505.0, 10.0),
                Candle("twelve_data", "XAUUSD", "FOREX", "1m", tSig.plus(1, ChronoUnit.MINUTES).toString(), 3505.0, 3505.0, 3488.0, 3489.0, 12.0)
            ) to 1.0
        }
        assertEquals("target_hit", verificationService.processSignal(sigId, "manual").status)

        // Enable Forex 1:1 RR -> Re-parse updates targets to [3510.0, 3515.0], then Process re-evaluates to stop_loss_hit
        repo.saveSettings(mapOf("forex_rr_1to1_enabled" to "true"))
        val reparsed = repo.reparseSignal(sigId, "manual_reparse")
        assertNotNull(reparsed)
        assertEquals(listOf(3510.0, 3515.0), repo.getSignalEnriched(sigId)!!.targets)

        val reVerified = verificationService.processSignal(sigId, "manual")
        assertEquals("stop_loss_hit", reVerified.status)
    }

    @Test
    fun `two-entry range teaser GOLD BUY NOW 3640 slash 35 links full setup as primary and evaluates both entries from teaser time`() = runBlocking {
        // Also verify Crypto 2-entry range teaser parses as waiting_setup
        val cryptoRangeTeaser = SignalParser.parseSignal("Short FIGHT 0.0146/0.0148", category = "Crypto")
        assertEquals("waiting_setup", cryptoRangeTeaser.status)
        assertEquals("FIGHTUSDT", cryptoRangeTeaser.symbol)
        assertEquals("SELL", cryptoRangeTeaser.direction)
        assertEquals(0.0146, cryptoRangeTeaser.entryPrice!!, 1e-8)
        assertEquals(listOf(0.0148), cryptoRangeTeaser.additionalEntries)

        val tTeaser = Instant.now().truncatedTo(ChronoUnit.MINUTES).minus(15, ChronoUnit.MINUTES)
        val tFull = tTeaser.plus(1, ChronoUnit.MINUTES)

        // 1. First partial message with 2-price range and no SL/TP -> waiting_setup
        ingestion.ingest(
            SourceNotificationRow(
                receivedAt = tTeaser.toString(),
                notificationTime = tTeaser.toString(),
                channel = "JAGUAR FX",
                category = "Forex",
                message = "GOLD BUY NOW 3640/35 🪙",
                notificationId = "jaguar-1373"
            )
        )
        val waiting = repo.getSignals(category = "Forex", notificationFilter = "primary").first()
        assertEquals("waiting_setup", waiting.row.parsingStatus)
        assertEquals("XAUUSD", waiting.row.symbol)
        assertEquals(3640.0, waiting.row.entryPrice!!, 1e-6)
        assertEquals(listOf(3635.0), waiting.additionalEntries)

        // 2. Full setup arrives 1 minute later -> becomes Primary (NOT signal_update), archives teaser as Linked Ref
        ingestion.ingest(
            SourceNotificationRow(
                receivedAt = tFull.toString(),
                notificationTime = tFull.toString(),
                channel = "JAGUAR FX",
                category = "Forex",
                message = """
                    GOLD BUY NOW 3640/35 🪙

                    TP 3645
                    TP 3650
                    TP 3655
                    TP 3660
                    TP 3665
                    TP 3670

                    SL 3620
                """.trimIndent(),
                notificationId = "jaguar-1374"
            )
        )

        val primarySignals = repo.getSignals(category = "Forex", notificationFilter = "primary")
        assertEquals(1, primarySignals.size)
        val full = primarySignals.first()
        assertEquals("jaguar-1374", full.row.notificationId)
        assertEquals("parsed", full.row.parsingStatus)
        assertEquals(3640.0, full.row.entryPrice!!, 1e-6)
        assertEquals(listOf(3635.0), full.additionalEntries)
        assertEquals(3620.0, full.row.stopLoss!!, 1e-6)
        // Avg entry = 3637.5, SL = 3620 -> risk = 17.5 -> 1:1 TP1 = 3655.0; drops 3645/3650, keeps 3660/3665/3670
        assertEquals(listOf(3655.0, 3660.0, 3665.0, 3670.0), full.targets)
        assertEquals(tTeaser.toString(), full.row.referenceSignalTime)

        val refs = repo.getSignals(category = "Forex", notificationFilter = "references")
        assertEquals(1, refs.size)
        assertEquals("teaser_linked", refs.first().row.parsingStatus)

        // 3. Verify candle at teaser time (tTeaser) dipping to 3634 triggers BOTH 3640 and 3635 BEFORE tFull!
        twelveDataHandler = { _, _, _ ->
            listOf(
                Candle("twelve_data", "XAUUSD", "FOREX", "1m", tTeaser.toString(), 3641.0, 3642.0, 3634.0, 3643.0, 15.0),
                Candle("twelve_data", "XAUUSD", "FOREX", "1m", tFull.toString(), 3643.0, 3658.0, 3642.0, 3657.0, 20.0)
            ) to 1.0
        }
        val vOut = verificationService.processSignal(full.row.id, "manual")
        assertEquals("target_hit", vOut.status)
        val verified = repo.getSignalEnriched(full.row.id)!!
        assertEquals(2, verified.legs.count { it.entered })
        assertEquals(tTeaser.toString(), verified.legs[0].entryHitAt)
        assertEquals(tTeaser.toString(), verified.legs[1].entryHitAt)
    }

    @Test
    fun `mcx gold and silver sell level and emoji-prefixed target calls parse cleanly with descending sell targets and expiry month`() {
        val m1406 = """
            ◾GOLD (FEBRUARY)
            ◾SELL LEVEL  :125550 - 125650
            ◾STOPLOSS   :PAID
            ◾TARGET        :125300 - 125000
        """.trimIndent()
        val p1406 = SignalParser.parseSignal(m1406, category = "MCX")
        assertEquals("parsed", p1406.status)
        assertEquals("GOLD", p1406.symbol)
        assertEquals("SELL", p1406.direction)
        assertEquals("FEB", p1406.expiryDate)
        assertEquals(125550.0, p1406.entryPrice!!, 1e-6)
        assertEquals(listOf(125650.0), p1406.additionalEntries)
        assertEquals(null, p1406.stopLoss)
        assertEquals(listOf(125300.0, 125000.0), p1406.targets)

        val m1405 = """
            ◾SILVER (MARCH)
            ◾SELL LEVEL   :154000 - 154500
            ◾STOPLOSS   : PAID
            ◾TARGET        :153000 - 151000
        """.trimIndent()
        val p1405 = SignalParser.parseSignal(m1405, category = "MCX")
        assertEquals("parsed", p1405.status)
        assertEquals("SILVER", p1405.symbol)
        assertEquals("SELL", p1405.direction)
        assertEquals("MAR", p1405.expiryDate)
        assertEquals(154000.0, p1405.entryPrice!!, 1e-6)
        assertEquals(listOf(154500.0), p1405.additionalEntries)
        assertEquals(null, p1405.stopLoss)
        assertEquals(listOf(153000.0, 151000.0), p1405.targets)

        val m1351 = """
            SILVER (DECEMBER) 
            👉 Entry SELL : 151200 -  151300
            👉 Stoploss   : PAID
            👉 Target       : 150000
        """.trimIndent()
        val p1351 = SignalParser.parseSignal(m1351, category = "MCX")
        assertEquals("parsed", p1351.status)
        assertEquals("SILVER", p1351.symbol)
        assertEquals("SELL", p1351.direction)
        assertEquals("DEC", p1351.expiryDate)
        assertEquals(151200.0, p1351.entryPrice!!, 1e-6)
        assertEquals(listOf(151300.0), p1351.additionalEntries)
        assertEquals(null, p1351.stopLoss)
        assertEquals(listOf(150000.0), p1351.targets)

        val m1352 = """
            GOLD  (DECEMBER) 
            👉 Entry SELL : 124550 - 124600
            👉 Stoploss   : PAID
            👉 Target       : 124100
        """.trimIndent()
        val p1352 = SignalParser.parseSignal(m1352, category = "MCX")
        assertEquals("parsed", p1352.status)
        assertEquals("GOLD", p1352.symbol)
        assertEquals("SELL", p1352.direction)
        assertEquals("DEC", p1352.expiryDate)
        assertEquals(124550.0, p1352.entryPrice!!, 1e-6)
        assertEquals(listOf(124600.0), p1352.additionalEntries)
        assertEquals(null, p1352.stopLoss)
        assertEquals(listOf(124100.0), p1352.targets)
    }

    @Test
    fun `XAUUSD and XAU slash USD in Crypto channel parse cleanly keep Crypto category and route to Twelve Data`() = runBlocking {
        val rawXauMsg = """
            XAUUSD SELL NOW

            Entry zone: 3652.6

            TP1: 3650.5
            TP2: 3648.4
            TP3: 3638.6

            SL: 3666.6
        """.trimIndent()

        val parsed = SignalParser.parseSignal(rawXauMsg, category = "Crypto")
        assertEquals("parsed", parsed.status)
        assertEquals("XAU/USD", parsed.symbol)
        assertEquals("SELL", parsed.direction)
        assertEquals(3652.6, parsed.entryPrice!!, 1e-6)
        assertEquals(3666.6, parsed.stopLoss!!, 1e-6)
        assertEquals(listOf(3650.5, 3648.4, 3638.6), parsed.targets)

        val slashParsed = SignalParser.parseSignal(rawXauMsg.replace("XAUUSD", "XAU/USD"), category = "Crypto")
        assertEquals("parsed", slashParsed.status)
        assertEquals("XAU/USD", slashParsed.symbol)

        // Regular crypto pairs remain untouched
        val btcParsed = SignalParser.parseSignal("BUY BTC/USDT @ 95000 SL 94000 TP 97000", category = "Crypto")
        assertEquals("BTCUSDT", btcParsed.symbol)

        val now = TimeUtils.truncateToMinute(Instant.now().minus(10, ChronoUnit.MINUTES))
        val (sigId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = now.toString(),
                notificationTime = now.toString(),
                channel = "US CRYPTO LEAKS",
                category = "Crypto",
                message = rawXauMsg,
                notificationId = "xau-crypto-1"
            )
        )
        assertNotNull(sigId)

        val (btcId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = now.toString(),
                notificationTime = now.toString(),
                channel = "US CRYPTO LEAKS",
                category = "Crypto",
                message = "BUY BTC/USDT @ 95000 SL 94000 TP 97000",
                notificationId = "btc-crypto-1"
            )
        )
        assertNotNull(btcId)

        val joinedXau = db.coreDao().getSignalJoinedById(sigId!!)!!
        assertEquals("Crypto", joinedXau.category)
        assertEquals("XAU/USD", joinedXau.symbol)

        // Router checks symbol before category: XAU/USD in Crypto channel -> twelve_data, BTCUSDT -> binance
        val (provXau, resXau) = verificationService.resolveSignalProvider(joinedXau, allowNetworkResolution = false)
        assertEquals("twelve_data", provXau)
        assertEquals("XAUUSD", resXau)

        val joinedBtc = db.coreDao().getSignalJoinedById(btcId!!)!!
        val (provBtc, resBtc) = verificationService.resolveSignalProvider(joinedBtc, allowNetworkResolution = false)
        assertEquals("binance", provBtc)
        assertEquals("BTCUSDT", resBtc)

        // Candle fetching calls Twelve Data with XAU/USD and completes verification cleanly
        val fetchedSymbols = mutableListOf<String>()
        twelveDataHandler = { tdSym, _, _ ->
            fetchedSymbols += tdSym
            val candles = listOf(
                Candle("twelve_data", tdSym, "FX", "1min", now.plusSeconds(60).toString(), 3651.0, 3653.0, 3651.0, 3652.0, 0.0),
                Candle("twelve_data", tdSym, "FX", "1min", now.plusSeconds(120).toString(), 3652.0, 3652.5, 3635.0, 3636.0, 0.0)
            )
            candles to 1.0
        }
        val out = verificationService.processSignal(sigId, runType = "manual")
        assertEquals(listOf("XAU/USD"), fetchedSymbols)
        assertEquals("target_hit", out.status)
    }

    @Test
    fun `MCX LEVEL range with 18 DEC expiry date and timestamps parses 8200-8220 rather than 18 or 68`() {
        val msg = """
            SELL CRUDE OIL FUTURE (18 DEC)
            LEVEL -  8220-  8200
            STOPLOSS -  PAID
            TARGET -  8100
            #CRUDEOIL
        """.trimIndent()

        val rawParsed = SignalParser.parseSignal(msg, category = "MCX")
        assertEquals("parsed", rawParsed.status)
        assertEquals("CRUDEOIL", rawParsed.symbol)
        assertEquals("SELL", rawParsed.direction)
        assertEquals("DEC", rawParsed.expiryDate)
        assertEquals(8200.0, rawParsed.entryPrice!!, 1e-6)
        assertEquals(listOf(8220.0), rawParsed.additionalEntries)
        assertEquals(null, rawParsed.stopLoss)
        assertEquals(listOf(8100.0), rawParsed.targets)

        // With default SL seed, SL must be seeded off worst-case 8220 (+50 = 8270), never 18 + 50 = 68
        val withSeed = SignalParser.parseSignal(msg, category = "MCX", slRules = ParserConstants.defaultSlSeed())
        assertEquals(8200.0, withSeed.entryPrice!!, 1e-6)
        assertEquals(listOf(8220.0), withSeed.additionalEntries)
        assertEquals(8270.0, withSeed.stopLoss!!, 1e-6)
        assertEquals(listOf(8100.0), withSeed.targets)

        // Also ensure timestamps in message header don't leak into entry
        val msgWithTimestamp = """
            14:03:28 SELL CRUDE OIL FUTURE (18 DEC 2026)
            LEVEL -  8220-  8200
            STOPLOSS -  PAID
            TARGET -  8100
        """.trimIndent()
        val parsedTs = SignalParser.parseSignal(msgWithTimestamp, category = "MCX")
        assertEquals(8200.0, parsedTs.entryPrice!!, 1e-6)
        assertEquals(listOf(8220.0), parsedTs.additionalEntries)
    }

    @Test
    fun `GOLD normalizes to XAUUSD across custom templates, Quick Fix updateSignal, and Forex routing while MCX GOLD stays GOLD`() = runBlocking {
        // 1) Custom template under Forex must normalize plain "GOLD" -> "XAUUSD"
        val fxCustomMsg = """
            PAIR: GOLD
            SIDE: BUY
            ENTRY: 3650
            RISK: 3640
            GOAL: 3670
        """.trimIndent()
        val fxDraft = CustomFormatTemplateEngine.learnFromExample(
            rawMessage = fxCustomMsg,
            expected = ExpectedSignalFields(
                symbol = "XAUUSD",
                direction = "BUY",
                entryPrice = 3650.0,
                stopLoss = 3640.0,
                targets = listOf(3670.0)
            ),
            category = "Forex",
            channel = "FX Desk"
        )
        assertTrue(fxDraft.verification.verified)
        assertEquals("XAUUSD", fxDraft.verification.previewSignal?.symbol)

        // MCX template with plain "GOLD" must preserve "GOLD"
        val mcxDraft = CustomFormatTemplateEngine.learnFromExample(
            rawMessage = fxCustomMsg.replace("3650", "75000").replace("3640", "74500").replace("3670", "75800"),
            expected = ExpectedSignalFields(
                symbol = "GOLD",
                direction = "BUY",
                entryPrice = 75000.0,
                stopLoss = 74500.0,
                targets = listOf(75800.0)
            ),
            category = "MCX",
            channel = "MCX Desk"
        )
        assertEquals("GOLD", mcxDraft.verification.previewSignal?.symbol)

        // 2) Quick Fix updateSignal saving "GOLD" in a Forex channel stores "XAUUSD" and routes to twelve_data
        val now = TimeUtils.utcNowIso()
        val (sigId, _) = ingestion.ingest(
            SourceNotificationRow(receivedAt = now, notificationTime = now, channel = "FX Desk", category = "Forex", message = "GOLD BUY", notificationId = "fx-gold-qf")
        )
        requireNotNull(sigId)
        val outcome = repo.updateSignalWithResult(
            sigId,
            SignalEditPayload(
                symbol = "GOLD",
                hasSymbol = true,
                direction = "BUY",
                hasDirection = true,
                entryPrice = 3650.0,
                hasEntryPrice = true,
                stopLoss = 3640.0,
                hasStopLoss = true,
                targets = listOf(3670.0),
                manualReviewStatus = "resolved"
            )
        )
        assertTrue(outcome.updated)
        assertEquals("XAUUSD", outcome.normalizedSymbol)
        val savedRow = db.coreDao().getSignalById(sigId)!!
        assertEquals("XAUUSD", savedRow.symbol)

        val joined = db.coreDao().getSignalJoinedById(sigId)!!
        val (prov, resolvedSym) = verificationService.resolveSignalProvider(joined, allowNetworkResolution = false)
        assertEquals("twelve_data", prov)
        assertEquals("XAUUSD", resolvedSym)
    }

    @Test
    fun `forex_rr_1to1_enabled applies on Quick Fix and AI Fill saves and respects toggle off`() = runBlocking {
        val now = TimeUtils.utcNowIso()
        repo.saveSettings(
            mapOf(
                "forex_rr_1to1_enabled" to "true",
                "forex_default_sl_points" to "10",
                "forex_default_sl_pips" to "100"
            )
        )
        val (id1, _) = ingestion.ingest(
            SourceNotificationRow(receivedAt = now, notificationTime = now, channel = "AI FX", category = "Forex", message = "Need AI fix GOLD", notificationId = "fx-rr-qf-1")
        )
        requireNotNull(id1)
        // Missing SL + targets [3655, 3680] -> SL defaults to 3640 (10 pts), TP1 aligned to 3660, 3655 filtered, 3680 becomes TP2
        val outEnabled = repo.updateSignalWithResult(
            id1,
            SignalEditPayload(
                symbol = "GOLD",
                hasSymbol = true,
                direction = "BUY",
                hasDirection = true,
                entryPrice = 3650.0,
                hasEntryPrice = true,
                stopLoss = null,
                hasStopLoss = true,
                targets = listOf(3655.0, 3680.0),
                manualReviewStatus = "resolved"
            )
        )
        assertTrue(outEnabled.forexRrApplied)
        assertTrue(outEnabled.forexRrNote.orEmpty().contains("SL=3640"))
        assertTrue(outEnabled.forexRrNote.orEmpty().contains("TP1=3660"))
        val rowEnabled = db.coreDao().getSignalById(id1)!!
        assertEquals("XAUUSD", rowEnabled.symbol)
        assertEquals(3640.0, rowEnabled.stopLoss!!, 1e-6)
        assertEquals(listOf(3660.0, 3680.0), com.example.util.JsonUtils.jsonToDoubleList(rowEnabled.targets))

        // With toggle OFF, explicit manual SL and TP edits are preserved untouched
        repo.saveSettings(mapOf("forex_rr_1to1_enabled" to "false"))
        val (id2, _) = ingestion.ingest(
            SourceNotificationRow(receivedAt = now, notificationTime = now, channel = "AI FX", category = "Forex", message = "Manual EURUSD", notificationId = "fx-rr-qf-2")
        )
        requireNotNull(id2)
        val outDisabled = repo.updateSignalWithResult(
            id2,
            SignalEditPayload(
                symbol = "EURUSD",
                hasSymbol = true,
                direction = "BUY",
                hasDirection = true,
                entryPrice = 1.1000,
                hasEntryPrice = true,
                stopLoss = 1.0950,
                hasStopLoss = true,
                targets = listOf(1.1020),
                manualReviewStatus = "resolved"
            )
        )
        assertFalse(outDisabled.forexRrApplied)
        val rowDisabled = db.coreDao().getSignalById(id2)!!
        assertEquals(1.0950, rowDisabled.stopLoss!!, 1e-6)
        assertEquals("[1.102]", rowDisabled.targets)
    }

    @Test
    fun `InboxStatsAggregator and getInboxChannelStats compute Win rate, Valid, Entry Not Hit, and daily heatmap buckets`() = runBlocking {
        assertEquals("empty", InboxStatsAggregator.classifyHeatmapBucket(0, 0, 0))
        assertEquals("win_light", InboxStatsAggregator.classifyHeatmapBucket(1, 0, 0))
        assertEquals("win_heavy", InboxStatsAggregator.classifyHeatmapBucket(2, 0, 0))
        assertEquals("mixed", InboxStatsAggregator.classifyHeatmapBucket(1, 1, 0))
        assertEquals("loss_light", InboxStatsAggregator.classifyHeatmapBucket(0, 1, 0))
        assertEquals("loss_heavy", InboxStatsAggregator.classifyHeatmapBucket(0, 2, 0))

        val todayIst = SignalLifecyclePolicy.todayIst()
        val yesterdayIst = todayIst.minusDays(1)
        val todayNoon = SignalLifecyclePolicy.istDayBoundsUtc(todayIst).first.plus(6, ChronoUnit.HOURS).toString()
        val yestNoon = SignalLifecyclePolicy.istDayBoundsUtc(yesterdayIst).first.plus(6, ChronoUnit.HOURS).toString()
        val ch = "Heatmap FX"

        // Day Today: 2 wins (TP3 & TP1) -> win_heavy
        val (sWin1, _) = ingestion.ingest(SourceNotificationRow(receivedAt = todayNoon, notificationTime = todayNoon, channel = ch, category = "Forex", message = "BUY XAUUSD 3650\nSL 3640\nTP 3660 3670 3680", notificationId = "hm-w1"))
        val (sWin2, _) = ingestion.ingest(SourceNotificationRow(receivedAt = todayNoon, notificationTime = todayNoon, channel = ch, category = "Forex", message = "BUY EURUSD 1.1000\nSL 1.0950\nTP 1.1050", notificationId = "hm-w2"))
        // Day Today: 1 pending (entry not hit)
        val (sPend, _) = ingestion.ingest(SourceNotificationRow(receivedAt = todayNoon, notificationTime = todayNoon, channel = ch, category = "Forex", message = "SELL GBPUSD 1.2900\nSL 1.2950\nTP 1.2850", notificationId = "hm-p1"))
        // Day Yesterday: 1 loss (SL) + 1 entry_not_hit + 1 needs_review
        val (sLoss, _) = ingestion.ingest(SourceNotificationRow(receivedAt = yestNoon, notificationTime = yestNoon, channel = ch, category = "Forex", message = "BUY US30 43000\nSL 42900\nTP 43100", notificationId = "hm-l1"))
        val (sMiss, _) = ingestion.ingest(SourceNotificationRow(receivedAt = yestNoon, notificationTime = yestNoon, channel = ch, category = "Forex", message = "BUY NAS100 20000\nSL 19950\nTP 20050", notificationId = "hm-m1"))
        ingestion.ingest(SourceNotificationRow(receivedAt = yestNoon, notificationTime = yestNoon, channel = ch, category = "Forex", message = "Just commentary text", notificationId = "hm-rev"))

        val verDao = db.verificationDao()
        val coreDao = db.coreDao()
        coreDao.updateSignalVerificationStatus(sWin1!!, "target_hit", "target_hit", todayNoon)
        verDao.upsertTradeResult(
            signalId = sWin1, entryHitAt = todayNoon, targetHitAt = todayNoon, stopLossHitAt = null,
            eventsJson = "[]", result = "target_hit", detail = "TP3",
            pnlAmount = 300.0, pnlCurrency = "USD", tradesCount = 1, legsJson = "[]",
            maxTpHit = 3, allTargetsHit = 1, closedBySlAfterTp = 0,
            tp1PnlAmount = 100.0, tp2PnlAmount = 200.0, tp3PnlAmount = 300.0, highestTpPnlAmount = 300.0,
            slPnlAmount = 0.0, tpLevelsJson = "[]", updatedAt = todayNoon
        )
        coreDao.updateSignalVerificationStatus(sWin2!!, "target_hit", "target_hit", todayNoon)
        verDao.upsertTradeResult(
            signalId = sWin2, entryHitAt = todayNoon, targetHitAt = todayNoon, stopLossHitAt = null,
            eventsJson = "[]", result = "target_hit", detail = "TP1",
            pnlAmount = 50.0, pnlCurrency = "USD", tradesCount = 1, legsJson = "[]",
            maxTpHit = 1, allTargetsHit = 1, closedBySlAfterTp = 0,
            tp1PnlAmount = 50.0, tp2PnlAmount = 0.0, tp3PnlAmount = 0.0, highestTpPnlAmount = 50.0,
            slPnlAmount = 0.0, tpLevelsJson = "[]", updatedAt = todayNoon
        )
        coreDao.updateSignalVerificationStatus(sLoss!!, "stop_loss_hit", "stop_loss_hit", yestNoon)
        verDao.upsertTradeResult(
            signalId = sLoss, entryHitAt = yestNoon, targetHitAt = null, stopLossHitAt = yestNoon,
            eventsJson = "[]", result = "stop_loss_hit", detail = "SL",
            pnlAmount = -100.0, pnlCurrency = "USD", tradesCount = 1, legsJson = "[]",
            maxTpHit = 0, allTargetsHit = 0, closedBySlAfterTp = 0,
            tp1PnlAmount = 0.0, tp2PnlAmount = 0.0, tp3PnlAmount = 0.0, highestTpPnlAmount = 0.0,
            slPnlAmount = -100.0, tpLevelsJson = "[]", updatedAt = yestNoon
        )
        coreDao.updateSignalVerificationStatus(sMiss!!, "entry_not_hit", "entry_not_hit", yestNoon)
        verDao.upsertTradeResult(
            signalId = sMiss, entryHitAt = null, targetHitAt = null, stopLossHitAt = null,
            eventsJson = "[]", result = "entry_not_hit", detail = "Missed",
            pnlAmount = 0.0, pnlCurrency = "USD", tradesCount = 0, legsJson = "[]",
            maxTpHit = 0, allTargetsHit = 0, closedBySlAfterTp = 0,
            tp1PnlAmount = 0.0, tp2PnlAmount = 0.0, tp3PnlAmount = 0.0, highestTpPnlAmount = 0.0,
            slPnlAmount = 0.0, tpLevelsJson = "[]", updatedAt = yestNoon
        )
        requireNotNull(sPend)

        val stats = repo.getInboxChannelStats(ch, "Forex", days = 30)
        assertEquals(6, stats.totalMessages)
        assertEquals(5, stats.validSignals)
        assertEquals(1, stats.needsReviewCount)
        assertEquals(3, stats.entryHitCount)
        assertEquals(2, stats.entryNotHitCount)
        assertEquals(2, stats.tp1Hits)
        assertEquals(1, stats.tp2Hits)
        assertEquals(1, stats.tp3Hits)
        assertEquals(1, stats.slHits)
        assertEquals(2, stats.winsCount)
        assertEquals(1, stats.lossesCount)
        assertEquals(66.7, stats.winRate, 0.1) // 2 / 3 = 66.7%
        assertEquals(50.0, stats.netPnlUsd, 0.01) // 100 + 50 - 100

        val todayBucket = stats.dailyHeatmap.first { it.date == todayIst.toString() }
        assertEquals("win_heavy", todayBucket.bucket)
        assertEquals(2, todayBucket.wins)
        assertEquals(1, todayBucket.entryNotHit)

        val yestBucket = stats.dailyHeatmap.first { it.date == yesterdayIst.toString() }
        assertEquals("loss_light", yestBucket.bucket)
        assertEquals(1, yestBucket.losses)

        // Verify date filtering on getInboxMessages
        val yestMsgs = repo.getInboxMessages(channel = ch, category = "Forex", date = yesterdayIst.toString())
        assertEquals(3, yestMsgs.messages.size)
    }

    @Test
    fun `Angel One usage guard tracks minute and daily budgets across single and backup accounts and exposes angelOneUsage in health summary`() = runBlocking {
        val fm = ProviderFailoverManager(angelMinuteLimit = 2, angelDailyLimit = 5)
        val primarySecrets = mapOf(
            "api_key" to "k1",
            "client_id" to "c1",
            "password" to "p1",
            "totp_secret" to "t1"
        )
        assertEquals(null, fm.checkAndRecordAngelRequest("primary"))
        assertEquals(null, fm.checkAndRecordAngelRequest("primary"))

        // 3rd request within the minute triggers local guard before HTTP 403 block
        val guardErr = fm.checkAndRecordAngelRequest("primary")
        assertNotNull(guardErr)
        assertEquals("rate_limited", guardErr!!.category)

        val singleUsage = fm.getAngelOneUsage(primarySecrets)
        assertEquals(1.0, singleUsage["configured_keys"]!!, 0.01)
        assertEquals(2.0, singleUsage["minute_used"]!!, 0.01)
        assertEquals(2.0, singleUsage["minute_allowance"]!!, 0.01)
        assertEquals(0.0, singleUsage["minute_remaining"]!!, 0.01)
        assertEquals(2.0, singleUsage["daily_used"]!!, 0.01)
        assertEquals(5.0, singleUsage["daily_allowance"]!!, 0.01)

        // Adding backup account doubles combined allowance
        val dualSecrets = primarySecrets + mapOf(
            "backup_api_key" to "k2",
            "backup_client_id" to "c2",
            "backup_password" to "p2",
            "backup_totp_secret" to "t2"
        )
        val dualUsage = fm.getAngelOneUsage(dualSecrets)
        assertEquals(2.0, dualUsage["configured_keys"]!!, 0.01)
        assertEquals(4.0, dualUsage["minute_allowance"]!!, 0.01)
        assertEquals(10.0, dualUsage["daily_allowance"]!!, 0.01)

        // Verify SignalRepository.getApiHealthSummary includes Angel One usage backed by failover + DB logs
        secretStore.putProviderSecrets("angel_one", primarySecrets)
        verificationService.failover.recordAngelRequest("primary")
        verificationService.recordApiCall("angel_one", "/historical/getCandleData", "success", 200, "ok", 1.0, 10, null, "test")
        val health = repo.getApiHealthSummary()
        assertEquals(1.0, health.angelOneUsage["configured_keys"]!!, 0.01)
        assertEquals(120.0, health.angelOneUsage["minute_allowance"]!!, 0.01)
        assertEquals(5_000.0, health.angelOneUsage["daily_allowance"]!!, 0.01)
        assertTrue(health.angelOneUsage["daily_used"]!! >= 1.0)
        assertTrue(health.angelOneUsage["minute_used"]!! >= 1.0)
    }
}
