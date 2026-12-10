package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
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
import com.example.domain.model.LegResult
import com.example.domain.model.SourceNotificationRow
import com.example.domain.parser.DefaultRulesEngine
import com.example.domain.parser.ParserConstants
import com.example.domain.parser.SignalParser
import com.example.util.JsonUtils
import com.example.util.TimeUtils
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
class ComexPointTargetsAndLotPriorityTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var secretStore: InMemorySecretStore
    private lateinit var eventBus: EventBus
    private lateinit var ingestion: SignalIngestionService
    private lateinit var verificationService: VerificationService
    private lateinit var repo: SignalRepository

    private var angelMasterJson: JSONArray = JSONArray()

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
        ): Pair<List<Candle>, Double> = emptyList<Candle>() to 0.0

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

        override suspend fun downloadAngelScripMaster(): JSONArray = angelMasterJson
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
    fun `mixed MCX and COMEX USD message auto-routes COMEX block to Forex USD while keeping INR blocks in MCX`() = runBlocking {
        val mixedMessage = """
            Intraday

            Buy crude oil comex: ${'$'}81.70 - ${'$'}81
            Target: ${'$'}84.50 - ${'$'}86 - ${'$'}88.80
            Stoploss: ${'$'}78.50

            Buy crude oil: 7650 - 7580
            Target: 7830 - 8010 - 8250
            Stoploss: 7300

            Buy natural gas: 333 - 331
            Target: 345 - 348 - 352 - 356
            Stoploss: 321
        """.trimIndent()

        // 1. Parser extracts all 3 blocks cleanly
        val parsed = SignalParser.parseSignals(mixedMessage, category = "MCX")
        assertEquals(3, parsed.size)

        val comex = parsed[0]
        assertEquals("parsed", comex.status)
        assertEquals("FOREX", comex.category)
        assertEquals("USOIL", comex.symbol)
        assertEquals("BUY", comex.direction)
        assertEquals(81.7, comex.entryPrice!!, 1e-6)
        assertEquals(listOf(81.0), comex.additionalEntries)
        assertEquals(78.5, comex.stopLoss!!, 1e-6)
        assertEquals(listOf(84.5, 86.0, 88.8), comex.targets)

        val mcxCrude = parsed[1]
        assertEquals("MCX", mcxCrude.category)
        assertEquals("CRUDEOIL", mcxCrude.symbol)
        assertEquals("BUY", mcxCrude.direction)
        assertEquals(setOf(7650.0, 7580.0), (listOf(mcxCrude.entryPrice!!) + mcxCrude.additionalEntries).toSet())
        assertEquals(7300.0, mcxCrude.stopLoss!!, 1e-6)
        assertEquals(listOf(7830.0, 8010.0, 8250.0), mcxCrude.targets)

        val mcxNg = parsed[2]
        assertEquals("MCX", mcxNg.category)
        assertEquals("NATURALGAS", mcxNg.symbol)
        assertEquals("BUY", mcxNg.direction)
        assertEquals(setOf(333.0, 331.0), (listOf(mcxNg.entryPrice!!) + mcxNg.additionalEntries).toSet())
        assertEquals(321.0, mcxNg.stopLoss!!, 1e-6)
        assertEquals(listOf(345.0, 348.0, 352.0, 356.0), mcxNg.targets)

        // Gold COMEX and Silver COMEX map to XAUUSD and XAGUSD in FOREX
        val goldComex = SignalParser.parseSignal(
            "Buy Gold COMEX: ${'$'}2650 - ${'$'}2645\nTarget: ${'$'}2670 - ${'$'}2690\nStoploss: ${'$'}2630",
            category = "MCX"
        )
        assertEquals("FOREX", goldComex.category)
        assertEquals("XAUUSD", goldComex.symbol)
        assertEquals(2650.0, goldComex.entryPrice!!, 1e-6)

        val silverComex = SignalParser.parseSignal(
            "Sell Silver COMEX: ${'$'}31.50\nTarget: ${'$'}30.80 - ${'$'}30.20\nStoploss: ${'$'}32.10",
            category = "MCX"
        )
        assertEquals("FOREX", silverComex.category)
        assertEquals("XAGUSD", silverComex.symbol)
        assertEquals(31.5, silverComex.entryPrice!!, 1e-6)

        // 2. End-to-end ingestion routes USOIL into Forex category and CRUDEOIL/NATURALGAS into MCX category
        val nowIso = Instant.now().truncatedTo(ChronoUnit.MINUTES).toString()
        ingestion.ingest(
            SourceNotificationRow(
                receivedAt = nowIso,
                notificationTime = nowIso,
                channel = "MCX Pro Desk",
                category = "MCX",
                message = mixedMessage,
                notificationId = "mixed-comex-mcx-1"
            )
        )

        val forexSignals = repo.getSignals(category = "Forex")
        assertEquals(1, forexSignals.size)
        assertEquals("USOIL", forexSignals.first().row.symbol)
        assertEquals("Forex", forexSignals.first().row.category)
        assertEquals("USD", forexSignals.first().pnlCurrency)
        val (fxProv, fxRes) = verificationService.resolveSignalProvider(
            db.coreDao().getSignalJoinedById(forexSignals.first().row.id)!!,
            allowNetworkResolution = false
        )
        assertEquals("twelve_data", fxProv)
        assertEquals("USOIL", fxRes)

        val mcxSignals = repo.getSignals(category = "MCX")
        assertEquals(2, mcxSignals.size)
        assertEquals(setOf("CRUDEOIL", "NATURALGAS"), mcxSignals.map { it.row.symbol }.toSet())
    }

    @Test
    fun `point-based targets and SL anchor to Entry 1 across MCX, Options, and Forex`() {
        // 1. MCX Gold screenshot #1
        val gold1 = SignalParser.parseSignal(
            """
                BUY GOLD 3750 3745

                TARGET 70 100 150 200 250 300 340 400 POINT

                STOPLOSS 3680
            """.trimIndent(),
            category = "MCX"
        )
        assertEquals("parsed", gold1.status)
        assertEquals("GOLD", gold1.symbol)
        assertEquals("BUY", gold1.direction)
        assertEquals(3750.0, gold1.entryPrice!!, 1e-6)
        assertEquals(listOf(3745.0), gold1.additionalEntries)
        assertEquals(3680.0, gold1.stopLoss!!, 1e-6)
        assertEquals(
            listOf(3820.0, 3850.0, 3900.0, 3950.0, 4000.0, 4050.0, 4090.0, 4150.0),
            gold1.targets
        )

        // 2. MCX Gold screenshot #2
        val gold2 = SignalParser.parseSignal(
            """
                BUY GOLD 129650 129550

                TARGET 800 1500 2300 3000 4000 POINT

                STOPLOSS 128500
            """.trimIndent(),
            category = "MCX"
        )
        assertEquals("parsed", gold2.status)
        assertEquals("GOLD", gold2.symbol)
        assertEquals(129650.0, gold2.entryPrice!!, 1e-6)
        assertEquals(listOf(129550.0), gold2.additionalEntries)
        assertEquals(128500.0, gold2.stopLoss!!, 1e-6)
        assertEquals(
            listOf(130450.0, 131150.0, 131950.0, 132650.0, 133650.0),
            gold2.targets
        )

        // 3. MCX SELL with relative points for both TARGET and SL (from Entry 1 = 7600)
        val mcxSell = SignalParser.parseSignal(
            """
                SELL CRUDEOIL 7600 7650
                TARGET 50 100 150 POINTS
                SL 40 POINTS
            """.trimIndent(),
            category = "MCX"
        )
        assertEquals("parsed", mcxSell.status)
        assertEquals(7600.0, mcxSell.entryPrice!!, 1e-6)
        assertEquals(7640.0, mcxSell.stopLoss!!, 1e-6)
        assertEquals(listOf(7550.0, 7500.0, 7450.0), mcxSell.targets)

        // 4. Options BUY with relative points for TARGET and SL (from Entry 1 = 120)
        val optBuy = SignalParser.parseSignal(
            """
                BUY NIFTY 24500 CE @ 120 110
                TARGET 20 40 60 POINTS
                SL 15 POINTS
            """.trimIndent(),
            category = "Index Options"
        )
        assertEquals("parsed", optBuy.status)
        assertEquals("NIFTY", optBuy.symbol)
        assertEquals("CE", optBuy.optionType)
        assertEquals(120.0, optBuy.entryPrice!!, 1e-6)
        assertEquals(105.0, optBuy.stopLoss!!, 1e-6)
        assertEquals(listOf(140.0, 160.0, 180.0), optBuy.targets)

        // 5. Forex BUY with relative POINTS (from Entry 1 = 2650)
        val fxPoints = SignalParser.parseSignal(
            """
                BUY XAUUSD 2650 2645
                TARGET 10 20 30 POINTS
                SL 15 POINTS
            """.trimIndent(),
            category = "Forex"
        )
        assertEquals("parsed", fxPoints.status)
        assertEquals("XAUUSD", fxPoints.symbol)
        assertEquals(2650.0, fxPoints.entryPrice!!, 1e-6)
        assertEquals(2635.0, fxPoints.stopLoss!!, 1e-6)
        assertEquals(listOf(2660.0, 2670.0, 2680.0), fxPoints.targets)

        // 6. Forex SELL with relative PIPS (from Entry 1 = 1.1000, pip = 0.0001)
        val fxPips = SignalParser.parseSignal(
            """
                SELL EURUSD 1.1000
                TARGET 20 50 PIPS
                SL 30 PIPS
            """.trimIndent(),
            category = "Forex"
        )
        assertEquals("parsed", fxPips.status)
        assertEquals("EURUSD", fxPips.symbol)
        assertEquals(1.1000, fxPips.entryPrice!!, 1e-6)
        assertEquals(1.1030, fxPips.stopLoss!!, 1e-6)
        assertEquals(2, fxPips.targets.size)
        assertEquals(1.0980, fxPips.targets[0], 1e-6)
        assertEquals(1.0950, fxPips.targets[1], 1e-6)
    }

    @Test
    fun `Forex defaults to 0_01 lots with per-instrument sizes and no category fallback lot size for MCX or Forex`() {
        val seed = ParserConstants.defaultSlSeed()

        // Forex category defaults
        val fxCat = seed["FOREX"]!!
        assertEquals(0.01, fxCat.lots!!, 1e-8)
        assertNull(fxCat.lotSize)
        assertEquals(100000.0, fxCat.symbols["EURUSD"]?.lotSize!!, 1e-6)
        assertEquals("builtin_default", fxCat.symbols["EURUSD"]?.lotSizeSource)
        assertEquals(100.0, fxCat.symbols["XAUUSD"]?.lotSize!!, 1e-6)
        assertEquals(5000.0, fxCat.symbols["XAGUSD"]?.lotSize!!, 1e-6)
        assertEquals(100.0, fxCat.symbols["USOIL"]?.lotSize!!, 1e-6)

        // MCX category defaults
        val mcxCat = seed["MCX"]!!
        assertNull(mcxCat.lotSize)
        assertEquals(5000.0, mcxCat.symbols["LEAD:FUT"]?.lotSize!!, 1e-6)
        assertEquals(5000.0, mcxCat.symbols["ALUMINIUM:FUT"]?.lotSize!!, 1e-6)
        assertEquals(5000.0, mcxCat.symbols["ZINC:FUT"]?.lotSize!!, 1e-6)
        assertEquals(2500.0, mcxCat.symbols["COPPER:FUT"]?.lotSize!!, 1e-6)
        assertEquals(100.0, mcxCat.symbols["CRUDEOIL:FUT"]?.lotSize!!, 1e-6)
        assertEquals(1250.0, mcxCat.symbols["NATURALGAS:FUT"]?.lotSize!!, 1e-6)

        // Unmapped symbols in MCX and Forex do NOT get a fake category fallback lot size
        val unknownMcx = DefaultRulesEngine.resolveInstrumentProfile(seed, "MCX", "MENTHAOIL")
        assertNull(unknownMcx.symbolLotSize)
        assertNull(unknownMcx.lotSize)

        val unknownFx = DefaultRulesEngine.resolveInstrumentProfile(seed, "Forex", "ZARJPY")
        assertEquals(0.01, unknownFx.lots, 1e-8)
        assertNull(unknownFx.symbolLotSize)
        assertNull(unknownFx.lotSize)
    }

    @Test
    fun `default-first lot priority locks LEAD ALUMINIUM ZINC at 5000 over Angel One 5 MT, auto-saves empty broker lots, and repairs poisoned rows`() = runBlocking {
        // Seed Angel One MCX master with 5 (MT) for LEAD/ALUMINIUM/ZINC + 5500 for stock option TATASTEEL
        angelMasterJson = JSONArray().apply {
            for ((idx, sym) in listOf("LEAD", "ALUMINIUM", "ZINC").withIndex()) {
                put(
                    JSONObject()
                        .put("token", "5100$idx")
                        .put("symbol", "${sym}31DEC26FUT")
                        .put("name", sym)
                        .put("exch_seg", "MCX")
                        .put("instrumenttype", "FUTCOM")
                        .put("expiry", "31DEC2026")
                        .put("strike", "0")
                        .put("lotsize", "5")
                        .put("tick_size", "0.05")
                )
            }
            put(
                JSONObject()
                    .put("token", "61001")
                    .put("symbol", "TATASTEEL31DEC26150CE")
                    .put("name", "TATASTEEL")
                    .put("exch_seg", "NFO")
                    .put("instrumenttype", "OPTSTK")
                    .put("expiry", "31DEC2026")
                    .put("strike", "15000")
                    .put("lotsize", "5500")
                    .put("tick_size", "0.05")
            )
        }
        repo.refreshAngelInstrumentMaster()

        // 1. LEAD, ALUMINIUM, ZINC stay locked at 5000 (builtin_default) even when Angel One reports 5
        val nowIso = TimeUtils.utcNowIso()
        var leadSigId = 0L
        for ((idx, sym) in listOf("LEAD", "ALUMINIUM", "ZINC").withIndex()) {
            val rawId = db.coreDao().insertRawNotification(
                RawNotificationEntity(
                    receivedAt = nowIso,
                    notificationTime = nowIso,
                    sourceApp = "Telegram",
                    channel = "MCX Metals",
                    category = "MCX",
                    title = "MCX Metals",
                    message = "BUY $sym 191 SL 188.5 TP 195",
                    notificationId = "metal-lock-$idx",
                    importedAt = nowIso
                )
            )
            val sigId = db.coreDao().insertSignal(
                SignalEntity(
                    rawNotificationId = rawId,
                    symbol = sym,
                    direction = "BUY",
                    entryPrice = 191.0,
                    stopLoss = 188.5,
                    targets = "[195.0]",
                    parsingStatus = "parsed",
                    parsingConfidence = 0.9,
                    manualReviewStatus = "not_required",
                    verificationStatus = "pending",
                    updatedAt = nowIso
                )
            )
            if (sym == "LEAD") leadSigId = sigId
            val (lot, src) = verificationService.resolveDynamicLotSize(
                db.coreDao().getSignalJoinedById(sigId)!!,
                "angel_one",
                "MCX:5100$idx",
                repo.getDefaultSlRules()
            )
            assertEquals(5000.0, lot, 1e-6)
            assertEquals("builtin_default", src)
        }

        // 2. Manual Settings override wins over broker master and keeps "manual" source
        val manualRules = repo.getDefaultSlRules()
        manualRules["MCX"]!!.symbols["LEAD:FUT"] = manualRules["MCX"]!!.symbols["LEAD:FUT"]!!
            .copy(lotSize = 2500.0, lotSizeSource = "manual")
        repo.saveDefaultSlRules(manualRules)
        val leadSig = db.coreDao().getSignalJoinedById(leadSigId)!!
        val (manualLot, manualSrc) = verificationService.resolveDynamicLotSize(
            leadSig,
            "angel_one",
            "MCX:51000",
            repo.getDefaultSlRules()
        )
        assertEquals(2500.0, manualLot, 1e-6)
        assertEquals("manual", manualSrc)

        // 3. Empty Lot Size box (TATASTEEL Stock Option): broker fills 5500, auto-saves with badge, and recalculates existing verified trade!
        val tataRawId = db.coreDao().insertRawNotification(
            RawNotificationEntity(
                receivedAt = nowIso,
                notificationTime = nowIso,
                sourceApp = "Telegram",
                channel = "Stock Opts",
                category = "Stock Options",
                title = "Stock Opts",
                message = "BUY TATASTEEL 150 CE @ 10 SL 8 TP 12",
                notificationId = "tata-opt-1",
                importedAt = nowIso
            )
        )
        val tataSigId = db.coreDao().insertSignal(
            SignalEntity(
                rawNotificationId = tataRawId,
                symbol = "TATASTEEL",
                direction = "BUY",
                entryPrice = 10.0,
                stopLoss = 8.0,
                targets = "[12.0]",
                optionType = "CE",
                strikePrice = 150.0,
                parsingStatus = "parsed",
                parsingConfidence = 0.9,
                manualReviewStatus = "not_required",
                verificationStatus = "target_hit",
                resolvedLotSize = 1.0,
                resolvedLotSource = "fallback_default",
                updatedAt = nowIso
            )
        )
        db.verificationDao().upsertTradeResult(
            signalId = tataSigId,
            entryHitAt = nowIso,
            targetHitAt = nowIso,
            stopLossHitAt = null,
            eventsJson = "[]",
            result = "target_hit",
            detail = "TP1 hit",
            pnlAmount = 2.0,
            pnlCurrency = "INR",
            tradesCount = 1,
            legsJson = JsonUtils.legsToJson(
                listOf(
                    LegResult(
                        leg = 1,
                        entryPrice = 10.0,
                        entered = true,
                        entryHitAt = nowIso,
                        outcome = "target_hit",
                        exitPrice = 12.0,
                        exitTime = nowIso,
                        pointsPnl = 2.0,
                        targetsHit = listOf(1),
                        moneyPnl = 2.0,
                        tp1Pnl = 2.0,
                        highestTpPnl = 2.0,
                        analysisOnly = false
                    )
                )
            ),
            maxTpHit = 1,
            allTargetsHit = 1,
            closedBySlAfterTp = 0,
            tp1PnlAmount = 2.0,
            tp2PnlAmount = 0.0,
            tp3PnlAmount = 0.0,
            highestTpPnlAmount = 2.0,
            slPnlAmount = -2.0,
            tpLevelsJson = "[]",
            closestEntryPrice = null,
            closestEntryTime = null,
            closestEntryGap = null,
            missedTpLevel = null,
            missedOutcomeTime = null,
            updatedAt = nowIso
        )

        val (tataLot, tataSrc) = verificationService.resolveDynamicLotSize(
            db.coreDao().getSignalJoinedById(tataSigId)!!,
            "angel_one",
            "NFO:61001",
            repo.getDefaultSlRules()
        )
        assertEquals(5500.0, tataLot, 1e-6)
        assertEquals("angel_one_master", tataSrc)

        // Verify auto-saved into default_sl_rules with Angel One provenance badge
        val rulesAfterAutoSave = repo.getDefaultSlRules()
        val savedTataRule = rulesAfterAutoSave["STOCK_OPTIONS"]?.symbols?.get("TATASTEEL")
        assertNotNull(savedTataRule)
        assertEquals(5500.0, savedTataRule!!.lotSize!!, 1e-6)
        assertEquals("angel_one_master", savedTataRule.lotSizeSource)

        // Verify existing verified trade P&L was automatically recalculated: +2 pts * 5500 = +11,000 INR
        val tataEnriched = repo.getSignalEnriched(tataSigId)!!
        assertEquals(5500.0, tataEnriched.lotSize!!, 1e-6)
        assertEquals("angel_one_master", tataEnriched.lotSizeSource)
        assertEquals(11000.0, tataEnriched.pnlAmount, 1e-2)

        // 4. Startup migration repairLotPriorityAndDefaultRulesV2() fixes legacy rules & poisoned LEAD=5 rows idempotently
        // Simulate legacy rules (FOREX lots=1.0, lotSize=100000; MCX lotSize=100) + poisoned LEAD trade with lot=5
        val legacyRules = mutableMapOf(
            "MCX" to DefaultSlCategoryRule(
                lots = 1.0,
                lotSize = 100.0,
                symbols = linkedMapOf(
                    "LEAD:FUT" to DefaultSlSymbolRule(lots = 1.0, lotSize = 5000.0)
                )
            ),
            "FOREX" to DefaultSlCategoryRule(
                lots = 1.0,
                lotSize = 100000.0,
                symbols = linkedMapOf()
            )
        )
        db.coreDao().upsertSetting(
            com.example.data.local.ApplicationSettingEntity(
                "default_sl_rules",
                DefaultRulesEngine.rulesToJson(legacyRules),
                nowIso
            )
        )
        db.coreDao().upsertSetting(
            com.example.data.local.ApplicationSettingEntity(
                "lot_priority_v2_migrated",
                "false",
                nowIso
            )
        )
        db.marketDao().upsertInstrumentLotSize("LEAD", "MCX", 5.0, "angel_one_master", nowIso)
        db.coreDao().updateSignalResolvedContract(
            id = leadSigId,
            resolvedUnderlying = "LEAD",
            resolvedExpiryDate = "2026-12-31",
            resolvedContractSymbol = "MCX:51000",
            resolvedProvider = "angel_one",
            resolvedLotSize = 5.0,
            resolvedLotSource = "angel_one_master",
            updatedAt = nowIso
        )

        val migratedCount = verificationService.repairLotPriorityAndDefaultRulesV2()
        assertTrue(migratedCount >= 1)

        val repairedRules = repo.getDefaultSlRules()
        assertEquals(0.01, repairedRules["FOREX"]!!.lots!!, 1e-8)
        assertNull(repairedRules["FOREX"]!!.lotSize)
        assertNull(repairedRules["MCX"]!!.lotSize)
        assertEquals(100000.0, repairedRules["FOREX"]!!.symbols["EURUSD"]?.lotSize!!, 1e-6)
        assertEquals(5000.0, repairedRules["MCX"]!!.symbols["LEAD:FUT"]?.lotSize!!, 1e-6)
        assertNull(db.marketDao().getInstrumentLotSize("LEAD"))

        val repairedLead = db.coreDao().getSignalJoinedById(leadSigId)!!
        assertEquals(5000.0, repairedLead.resolvedLotSize!!, 1e-6)
        assertEquals("builtin_default", repairedLead.resolvedLotSource)

        // Second run is a clean idempotent no-op
        assertEquals(0, verificationService.repairLotPriorityAndDefaultRulesV2())
    }
}
