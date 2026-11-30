package com.example

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.ApplicationSettingEntity
import com.example.data.local.InMemorySecretStore
import com.example.data.provider.GoogleSheetsSyncClient
import com.example.data.provider.MarketDataProviders
import com.example.data.repository.EventBus
import com.example.data.repository.ProviderFailoverManager
import com.example.data.repository.ProviderRateLimiter
import com.example.data.repository.SignalIngestionService
import com.example.data.repository.SignalRepository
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
class TeaserToFullSignalTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var secretStore: InMemorySecretStore
    private lateinit var eventBus: EventBus
    private lateinit var ingestion: SignalIngestionService
    private lateinit var verificationService: VerificationService
    private lateinit var repo: SignalRepository

    private var binanceHandler: (String, Instant, Instant) -> List<Candle> = { _, _, _ -> emptyList() }
    private var twelveDataHandler: (String, Instant?, Instant?) -> Pair<List<Candle>, Double> =
        { _, _, _ -> emptyList<Candle>() to 0.0 }
    private var lastBinanceStart: Instant? = null

    private val fakeProviders = object : MarketDataProviders {
        override suspend fun fetchBinanceCandles(
            symbol: String,
            interval: String,
            start: Instant,
            end: Instant,
            config: Map<String, Any?>
        ): List<Candle> {
            lastBinanceStart = start
            return binanceHandler(symbol, start, end)
        }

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
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.initializeDefaults()
        secretStore = InMemorySecretStore()
        secretStore.putProviderSecrets("twelve_data", mapOf("api_key" to "td_key"))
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
        lastBinanceStart = null
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun makeRow(
        category: String,
        channel: String,
        message: String,
        time: Instant,
        id: String
    ): SourceNotificationRow = SourceNotificationRow(
        receivedAt = time.toString(),
        notificationTime = time.toString(),
        channel = channel,
        category = category,
        message = message,
        notificationId = id
    )

    // 1. Parser detection & rejection tests
    @Test
    fun `parser recognizes Crypto and Forex short teasers with and without price and rejects chatter`() {
        // Price-less Crypto teasers
        val evaa = SignalParser.parseSignal("Short Evaa", category = "Crypto")
        assertEquals("waiting_setup", evaa.status)
        assertEquals("teaser_waiting", evaa.entryMode)
        assertEquals("not_required", evaa.review)
        assertEquals("EVAAUSDT", evaa.symbol)
        assertEquals("SELL", evaa.direction)
        assertNull(evaa.entryPrice)
        assertNull(evaa.stopLoss)
        assertTrue(evaa.targets.isEmpty())

        val bless = SignalParser.parseSignal("Bless long", category = "Crypto")
        assertEquals("waiting_setup", bless.status)
        assertEquals("BLESSUSDT", bless.symbol)
        assertEquals("BUY", bless.direction)
        assertNull(bless.entryPrice)

        // Priced Crypto teaser
        val fight = SignalParser.parseSignal("Short fight 0.0146", category = "Crypto")
        assertEquals("waiting_setup", fight.status)
        assertEquals("FIGHTUSDT", fight.symbol)
        assertEquals("SELL", fight.direction)
        assertEquals(0.0146, fight.entryPrice!!, 1e-8)
        assertNull(fight.stopLoss)
        assertTrue(fight.targets.isEmpty())

        // Forex teasers (price-less and priced)
        val goldBuy = SignalParser.parseSignal("Gold buy", category = "Forex")
        assertEquals("waiting_setup", goldBuy.status)
        assertEquals("XAUUSD", goldBuy.symbol)
        assertEquals("BUY", goldBuy.direction)
        assertNull(goldBuy.entryPrice)

        val xauSell = SignalParser.parseSignal("XAUUSD sell 2650", category = "Forex")
        assertEquals("waiting_setup", xauSell.status)
        assertEquals("XAUUSD", xauSell.symbol)
        assertEquals("SELL", xauSell.direction)
        assertEquals(2650.0, xauSell.entryPrice!!, 1e-8)

        // Chatter phrases must NOT become waiting_setup
        val squeeze = SignalParser.parseSignal("Short squeeze incoming", category = "Crypto")
        assertFalse(squeeze.status == "waiting_setup")
        val longTerm = SignalParser.parseSignal("Long term hold", category = "Crypto")
        assertFalse(longTerm.status == "waiting_setup")
        val longWait = SignalParser.parseSignal("Long wait for CPI", category = "Forex")
        assertFalse(longWait.status == "waiting_setup")

        // Full setups continue parsing normally as "parsed"
        val fullFx = SignalParser.parseSignal("XAUUSD BUY 2650\nSL 2640\nTP 2670", category = "Forex")
        assertEquals("parsed", fullFx.status)
        assertEquals("XAUUSD", fullFx.symbol)
        assertEquals(2650.0, fullFx.entryPrice!!, 1e-8)
        assertEquals(2640.0, fullFx.stopLoss!!, 1e-8)
        assertEquals(listOf(2670.0), fullFx.targets)

        // Non-Crypto/Forex categories must NOT emit waiting_setup
        val idxMsg = SignalParser.parseSignal("NIFTY BUY", category = "Index Options")
        assertFalse(idxMsg.status == "waiting_setup")
        val mcxMsg = SignalParser.parseSignal("CRUDEOIL BUY", category = "MCX")
        assertFalse(mcxMsg.status == "waiting_setup")
    }

    // 2. Price-less Crypto teaser lifecycle: Waiting badge -> linked full setup -> teaser archived
    @Test
    fun `priceless crypto teaser shows waiting before followup and archives cleanly once linked`() = runBlocking {
        val t0 = Instant.now().minus(10, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS)
        val t1 = t0.plus(4, ChronoUnit.MINUTES)

        // Step 1: ingest short teaser
        ingestion.ingest(makeRow("Crypto", "CryptoVip", "Short Evaa", t0, "ev-1"))
        val waitingSignals = repo.getSignals(notificationFilter = "primary")
        assertEquals(1, waitingSignals.size)
        val teaserSig = waitingSignals.first()
        assertEquals("waiting_setup", teaserSig.row.parsingStatus)
        assertEquals("waiting_setup", teaserSig.monitoringPhase)
        assertFalse(teaserSig.isManualNeeded)
        assertNull(db.verificationDao().getScheduleForSignal(teaserSig.row.id))
        // Must not show in Needs Review
        assertTrue(repo.getSignals(status = "needs_review").isEmpty())
        // Must show in waiting_setup filter
        assertEquals(1, repo.getSignals(status = "waiting_setup").size)

        // Step 2: ingest full follow-up setup 4 minutes later
        val fullMsg = """
            EVAAUSDT SHORT
            Entry: 1.45 - 1.50
            TP1: 1.38
            TP2: 1.30
            SL: 1.58
        """.trimIndent()
        ingestion.ingest(makeRow("Crypto", "CryptoVip", fullMsg, t1, "ev-2"))

        val primaryAfter = repo.getSignals(notificationFilter = "primary")
        assertEquals(1, primaryAfter.size)
        val fullSig = primaryAfter.first()
        assertEquals("parsed", fullSig.row.parsingStatus)
        assertEquals(0, fullSig.row.isDuplicate)
        assertNull(fullSig.row.duplicateReason)
        assertEquals(t0.toString(), fullSig.row.referenceSignalTime)
        assertNull(fullSig.row.referenceEntryPrice)
        assertEquals(1.45, fullSig.row.entryPrice!!, 1e-8)
        assertEquals(listOf(1.50), fullSig.additionalEntries)

        // Teaser is archived under Linked Teasers ("references") and excluded from primary & overview
        val refs = repo.getSignals(notificationFilter = "references")
        assertEquals(1, refs.size)
        assertEquals("teaser_linked", refs.first().row.parsingStatus)
        assertTrue(refs.first().row.duplicateReason?.startsWith("teaser_reference:") == true)
        assertNull(db.verificationDao().getScheduleForSignal(refs.first().row.id))

        val overview = repo.getOverview()
        assertEquals(1, overview.parsed)
        assertEquals(1, overview.recentSignals.size)
        assertEquals(fullSig.row.id, overview.recentSignals.first().row.id)
    }

    // 3. Priced teaser + multi-entry merge (dedup + cap at 3 entries)
    @Test
    fun `priced teaser merges up to 3 deduplicated entries with teaser price first`() = runBlocking {
        val t0 = Instant.now().minus(12, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS)

        // Case A: 1 teaser entry + 2 distinct full entries => 3 entries
        ingestion.ingest(makeRow("Crypto", "AlphaSignals", "Short fight 0.0146", t0, "f-1"))
        ingestion.ingest(
            makeRow(
                "Crypto",
                "AlphaSignals",
                "FIGHTUSDT SHORT\nEntry: 0.0144 - 0.0148\nSL: 0.0155\nTP1: 0.0138\nTP2: 0.0132",
                t0.plus(3, ChronoUnit.MINUTES),
                "f-2"
            )
        )
        val fightFull = repo.getSignals(notificationFilter = "primary").first { it.row.symbol == "FIGHTUSDT" }
        assertEquals(0.0146, fightFull.row.entryPrice!!, 1e-8)
        assertEquals(listOf(0.0144, 0.0148), fightFull.additionalEntries)
        assertEquals(0.0146, fightFull.row.referenceEntryPrice!!, 1e-8)
        assertEquals(t0.toString(), fightFull.row.referenceSignalTime)

        // Case B: duplicate price between teaser and full setup is collapsed
        ingestion.ingest(makeRow("Crypto", "AlphaSignals", "Long bless 0.25", t0, "b-1"))
        ingestion.ingest(
            makeRow(
                "Crypto",
                "AlphaSignals",
                "BLESSUSDT LONG\nEntry: 0.25 - 0.24\nSL: 0.22\nTP1: 0.28",
                t0.plus(2, ChronoUnit.MINUTES),
                "b-2"
            )
        )
        val blessFull = repo.getSignals(notificationFilter = "primary").first { it.row.symbol == "BLESSUSDT" }
        assertEquals(0.25, blessFull.row.entryPrice!!, 1e-8)
        assertEquals(listOf(0.24), blessFull.additionalEntries)

        // Case C: 1 teaser entry + 3 full entries => capped at 3 entries total
        ingestion.ingest(makeRow("Crypto", "AlphaSignals", "Short pepe 0.010", t0, "p-1"))
        ingestion.ingest(
            makeRow(
                "Crypto",
                "AlphaSignals",
                "PEPEUSDT SHORT\nEntries: 0.011 / 0.012 / 0.013\nSL: 0.015\nTP1: 0.008",
                t0.plus(2, ChronoUnit.MINUTES),
                "p-2"
            )
        )
        val pepeFull = repo.getSignals(notificationFilter = "primary").first { it.row.symbol == "PEPEUSDT" }
        assertEquals(0.010, pepeFull.row.entryPrice!!, 1e-8)
        assertEquals(2, pepeFull.additionalEntries.size)
        assertEquals(listOf(0.011, 0.012), pepeFull.additionalEntries)
    }

    // 4. Forex teaser + symbol inheritance follow-up
    @Test
    fun `forex teaser links cleanly with followup even when followup relies on symbol inheritance`() = runBlocking {
        val t0 = Instant.now().minus(8, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS)
        ingestion.ingest(makeRow("Forex", "GoldDesk", "Gold buy 2650", t0, "fx-1"))
        // Follow-up omits symbol and inherits XAUUSD from recent GoldDesk channel message
        ingestion.ingest(
            makeRow(
                "Forex",
                "GoldDesk",
                "BUY 2648 - 2645\nSL 2638\nTP1 2660\nTP2 2672",
                t0.plus(5, ChronoUnit.MINUTES),
                "fx-2"
            )
        )

        val primaries = repo.getSignals(notificationFilter = "primary")
        assertEquals(1, primaries.size)
        val sig = primaries.first()
        assertEquals("XAUUSD", sig.row.symbol)
        assertEquals("BUY", sig.row.direction)
        assertEquals(2650.0, sig.row.entryPrice!!, 1e-8)
        assertEquals(listOf(2648.0, 2645.0), sig.additionalEntries)
        assertEquals(t0.toString(), sig.row.referenceSignalTime)
        assertEquals(2650.0, sig.row.referenceEntryPrice!!, 1e-8)
    }

    // 5. Window, direction, channel, and custom window guards
    @Test
    fun `teaser linking respects window minutes direction channel and custom setting`() = runBlocking {
        val t0 = Instant.now().minus(40, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS)

        // Teaser at T0
        ingestion.ingest(makeRow("Crypto", "ChanA", "Short sol 200", t0, "g-1"))

        // Different channel within window -> must NOT link
        ingestion.ingest(
            makeRow(
                "Crypto",
                "ChanB",
                "SOLUSDT SHORT\nEntry: 201\nSL: 210\nTP1: 190",
                t0.plus(3, ChronoUnit.MINUTES),
                "g-2"
            )
        )
        val chanB = repo.getSignals(notificationFilter = "primary").first { it.row.channel == "ChanB" }
        assertNull(chanB.row.referenceSignalTime)

        // Opposite direction on same channel within window -> must NOT link
        ingestion.ingest(
            makeRow(
                "Crypto",
                "ChanA",
                "SOLUSDT LONG\nEntry: 198\nSL: 190\nTP1: 210",
                t0.plus(4, ChronoUnit.MINUTES),
                "g-3"
            )
        )
        val oppDir = repo.getSignals(notificationFilter = "primary")
            .first { it.row.channel == "ChanA" && it.row.direction == "BUY" }
        assertNull(oppDir.row.referenceSignalTime)

        // Outside default 15-minute window (20 minutes later) -> must NOT link
        ingestion.ingest(
            makeRow(
                "Crypto",
                "ChanA",
                "SOLUSDT SHORT\nEntry: 202\nSL: 210\nTP1: 190",
                t0.plus(20, ChronoUnit.MINUTES),
                "g-4"
            )
        )
        val lateShort = repo.getSignals(notificationFilter = "primary")
            .first { it.row.channel == "ChanA" && it.row.direction == "SELL" && it.row.parsingStatus == "parsed" }
        assertNull(lateShort.row.referenceSignalTime)

        // Update setting to 30 minutes and test a new teaser 22 minutes before full setup -> SHOULD link
        db.coreDao().upsertSetting(ApplicationSettingEntity("teaser_link_window_minutes", "30", TimeUtils.utcNowIso()))
        ingestion.ingest(makeRow("Crypto", "ChanC", "Long eth 3000", t0, "g-5"))
        ingestion.ingest(
            makeRow(
                "Crypto",
                "ChanC",
                "ETHUSDT LONG\nEntry: 2990\nSL: 2900\nTP1: 3150",
                t0.plus(22, ChronoUnit.MINUTES),
                "g-6"
            )
        )
        val ethFull = repo.getSignals(notificationFilter = "primary").first { it.row.symbol == "ETHUSDT" }
        assertEquals(t0.toString(), ethFull.row.referenceSignalTime)
        assertEquals(3000.0, ethFull.row.entryPrice!!, 1e-8)
        assertEquals(listOf(2990.0), ethFull.additionalEntries)
    }

    // 6. Per-leg verification timestamps + chart loading from referenceSignalTime
    @Test
    fun `verification evaluates teaser leg from teaser time and full legs from full time and chart starts at teaser time`() =
        runBlocking {
            val t0 = Instant.now().minus(20, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MINUTES)
            val tFull = t0.plus(5, ChronoUnit.MINUTES)

            ingestion.ingest(makeRow("Crypto", "PerLegDesk", "Short fight 0.0146", t0, "pl-1"))
            ingestion.ingest(
                makeRow(
                    "Crypto",
                    "PerLegDesk",
                    "FIGHTUSDT SHORT\nEntry: 0.0144 - 0.0148\nSL: 0.0155\nTP1: 0.0135",
                    tFull,
                    "pl-2"
                )
            )
            val fullSig = repo.getSignals(notificationFilter = "primary").first()
            assertEquals(0.0146, fullSig.row.entryPrice!!, 1e-8)
            assertEquals(listOf(0.0144, 0.0148), fullSig.additionalEntries)

            // Candles:
            // T0 + 0m: neutral (0.0141 - 0.0142)
            // T0 + 2m: spikes to 0.0147 (touches BOTH teaser entry 0.0146 AND full entry 0.0144 BEFORE full time!)
            // T0 + 5m (full time): drops below 0.0143 (never revisits 0.0144 or 0.0148)
            // T0 + 7m: drops to 0.0134 (hits TP1 0.0135!)
            fun c(offsetMin: Long, o: Double, h: Double, l: Double, cl: Double) = Candle(
                provider = "binance",
                symbol = "FIGHTUSDT",
                exchange = "USD-M",
                interval = "1m",
                candleTimestamp = t0.plus(offsetMin, ChronoUnit.MINUTES).toString(),
                open = o,
                high = h,
                low = l,
                close = cl,
                volume = 100.0
            )
            val candles = listOf(
                c(0, 0.0141, 0.0142, 0.0140, 0.0141),
                c(1, 0.0141, 0.0142, 0.0140, 0.0141),
                c(2, 0.0142, 0.0147, 0.0142, 0.0143),
                c(3, 0.0143, 0.0143, 0.0141, 0.0142),
                c(4, 0.0142, 0.0142, 0.0141, 0.0141),
                c(5, 0.0141, 0.0142, 0.0139, 0.0140),
                c(6, 0.0140, 0.0141, 0.0138, 0.0139),
                c(7, 0.0139, 0.0139, 0.0134, 0.0135)
            )
            binanceHandler = { _, _, _ -> candles }

            val result = verificationService.processSignal(fullSig.row.id, runType = "manual")
            assertEquals("target_hit", result.status)

            // Provider fetch started at T0 (reference time), not T0+5m
            assertNotNull(lastBinanceStart)
            assertFalse(lastBinanceStart!!.isAfter(t0))

            // Check per-leg outcomes in DB
            val enriched = repo.getSignals(notificationFilter = "primary").first { it.row.id == fullSig.row.id }
            assertEquals(3, enriched.legs.size)
            val leg1 = enriched.legs.first { it.leg == 1 }
            val leg2 = enriched.legs.first { it.leg == 2 }
            val leg3 = enriched.legs.first { it.leg == 3 }
            // Leg 1 (teaser entry 0.0146) filled at T0+2m and hit TP1
            assertEquals("target_hit", leg1.outcome)
            assertEquals(t0.plus(2, ChronoUnit.MINUTES).toString(), leg1.entryHitAt)
            // Leg 2 (0.0144) and Leg 3 (0.0148) must NOT have filled at T0+2m since T0+2m < fullSigTime (T0+5m)
            assertFalse(leg2.entered)
            assertEquals("pending", leg2.outcome)
            assertNull(leg2.entryHitAt)
            assertFalse(leg3.entered)
            assertEquals("pending", leg3.outcome)
            assertNull(leg3.entryHitAt)

            // Chart endpoint loads candles starting at referenceSignalTime and exposes dual metadata
            val chart = repo.getSignalChart(fullSig.row.id)
            assertNotNull(chart)
            assertEquals(t0.toString(), chart!!.referenceSignalTime)
            assertEquals(0.0146, chart.referenceEntryPrice!!, 1e-8)
            assertEquals(tFull.toString(), chart.notificationTime)
            assertTrue(chart.candles.isNotEmpty())
            assertEquals(t0.toString(), chart.candles.first().candleTimestamp)
        }

    // 7. Room MIGRATION_4_5 test
    @Test
    fun `MIGRATION_4_5 adds reference columns cleanly and preserves existing signal rows`() {
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(null)
                .callback(object : SupportSQLiteOpenHelper.Callback(4) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """
                            CREATE TABLE signals (
                                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                raw_notification_id INTEGER NOT NULL,
                                category TEXT NOT NULL,
                                symbol TEXT,
                                direction TEXT,
                                entry_mode TEXT,
                                entry_price REAL,
                                additional_entries_json TEXT NOT NULL DEFAULT '[]',
                                stop_loss REAL,
                                targets_json TEXT NOT NULL DEFAULT '[]',
                                strike_price REAL,
                                option_type TEXT,
                                expiry_date TEXT,
                                parsing_status TEXT NOT NULL DEFAULT 'parsed',
                                parsing_explanation TEXT,
                                manual_review_status TEXT NOT NULL DEFAULT 'not_required',
                                updated_at TEXT NOT NULL
                            )
                            """.trimIndent()
                        )
                        db.execSQL(
                            """
                            INSERT INTO signals (id, raw_notification_id, category, symbol, direction, updated_at)
                            VALUES (1, 10, 'Crypto', 'BTCUSDT', 'BUY', '2026-11-30T00:00:00Z')
                            """.trimIndent()
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                })
                .build()
        )
        val sqliteDb = helper.writableDatabase
        AppDatabase.MIGRATION_4_5.migrate(sqliteDb)

        val cursor = sqliteDb.query(
            "SELECT symbol, reference_raw_notification_id, reference_signal_time, reference_entry_price FROM signals WHERE id = 1"
        )
        assertTrue(cursor.moveToFirst())
        assertEquals("BTCUSDT", cursor.getString(0))
        assertTrue(cursor.isNull(1))
        assertTrue(cursor.isNull(2))
        assertTrue(cursor.isNull(3))
        cursor.close()
        helper.close()
    }
}
