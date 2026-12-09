package com.example

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.InMemorySecretStore
import com.example.data.provider.GoogleSheetsSyncClient
import com.example.data.provider.MarketDataProviders
import com.example.data.repository.EventBus
import com.example.data.repository.ProviderFailoverManager
import com.example.data.repository.ProviderRateLimiter
import com.example.data.repository.SignalEditPayload
import com.example.data.repository.SignalIngestionService
import com.example.data.repository.SignalRepository
import com.example.data.repository.VerificationService
import com.example.domain.model.Candle
import com.example.domain.model.SourceNotificationRow
import com.example.domain.parser.SignalParser
import com.example.domain.verification.PriceScaleNormalizer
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
import java.time.Duration
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PriceScaleNormalizationTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var secretStore: InMemorySecretStore
    private lateinit var eventBus: EventBus
    private lateinit var ingestion: SignalIngestionService
    private lateinit var verificationService: VerificationService
    private lateinit var repo: SignalRepository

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
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `PriceScaleNormalizer detects decimal-omitted crypto levels and skips normal aligned signals`() {
        val ts = "2026-12-03T17:32:00Z"
        val strkCandles = listOf(
            Candle("binance", "STRKUSDT", "BINANCE", "1m", "2026-12-03T17:33:00Z", 0.0418, 0.0422, 0.0402, 0.0404, 1000.0),
            Candle("binance", "STRKUSDT", "BINANCE", "1m", "2026-12-03T17:34:00Z", 0.0404, 0.0408, 0.0398, 0.0403, 900.0)
        )

        val strkScaled = PriceScaleNormalizer.normalizeIfDecimalOmitted(
            entryPrice = 4000.0,
            additionalEntries = listOf(4100.0),
            stopLoss = 3900.0,
            targets = listOf(4200.0, 4300.0, 4400.0, 4500.0, 4600.0),
            candles = strkCandles,
            signalStartIso = ts,
            parsingStatus = "parsed",
            entryMode = "limit"
        )
        assertTrue(strkScaled.applied)
        assertEquals(-5, strkScaled.scaleExponent)
        assertEquals(1e-5, strkScaled.scaleFactor, 1e-12)
        assertEquals(0.04, strkScaled.scaledEntryPrice!!, 1e-9)
        assertEquals(listOf(0.041), strkScaled.scaledAdditionalEntries)
        assertEquals(0.039, strkScaled.scaledStopLoss!!, 1e-9)
        assertEquals(listOf(0.042, 0.043, 0.044, 0.045, 0.046), strkScaled.scaledTargets)
        assertNotNull(strkScaled.rawLevelsJson)
        assertTrue(strkScaled.note.orEmpty().contains("Raw E 4000/4100"))
        assertTrue(strkScaled.note.orEmpty().contains("Scaled E 0.04/0.041"))

        // Normal fractional prices already near candle magnitude -> untouched
        val fractional = PriceScaleNormalizer.normalizeIfDecimalOmitted(
            entryPrice = 0.04,
            additionalEntries = listOf(0.041),
            stopLoss = 0.039,
            targets = listOf(0.042),
            candles = strkCandles,
            signalStartIso = ts,
            parsingStatus = "parsed",
            entryMode = "limit"
        )
        assertFalse(fractional.applied)

        // Normal whole-number BTCUSDT prices aligned with 95000 candles -> untouched
        val btcAligned = PriceScaleNormalizer.normalizeIfDecimalOmitted(
            entryPrice = 94500.0,
            additionalEntries = listOf(95000.0),
            stopLoss = 93000.0,
            targets = listOf(96500.0, 98000.0),
            candles = listOf(Candle("binance", "BTCUSDT", "BINANCE", "1m", "2026-12-03T17:33:00Z", 95100.0, 95300.0, 94900.0, 95200.0, 10.0)),
            signalStartIso = ts,
            parsingStatus = "parsed",
            entryMode = "limit"
        )
        assertFalse(btcAligned.applied)

        // Manually corrected signals must not be auto-scaled
        val manualGuard = PriceScaleNormalizer.normalizeIfDecimalOmitted(
            entryPrice = 4000.0,
            additionalEntries = emptyList(),
            stopLoss = 3900.0,
            targets = listOf(4200.0),
            candles = strkCandles,
            signalStartIso = ts,
            parsingStatus = "manually_corrected",
            entryMode = "limit"
        )
        assertFalse(manualGuard.applied)

        // Off-magnitude mismatch like 18 vs 8200 (18 * 1000 = 18000 = 2.19x -> outside [0.55, 1.85]) -> rejected safely
        val rejectedMismatch = PriceScaleNormalizer.normalizeIfDecimalOmitted(
            entryPrice = 18.0,
            additionalEntries = emptyList(),
            stopLoss = 68.0,
            targets = listOf(8100.0),
            candles = listOf(Candle("angel_one", "CRUDEOIL", "MCX", "1m", "2026-12-03T17:33:00Z", 8200.0, 8210.0, 8190.0, 8200.0, 10.0)),
            signalStartIso = ts,
            parsingStatus = "parsed",
            entryMode = "limit"
        )
        assertFalse(rejectedMismatch.applied)
    }

    @Test
    fun `verification normalizes decimal-omitted STRKUSDT levels verifies targets exposes metadata and supports Quick Fix revert`() = runBlocking {
        val tBase = TimeUtils.truncateToMinute(Instant.now().minus(Duration.ofMinutes(20)))
        val rawMsg = """
            #STRK/USDT LONG
            ENTRY 4100-4000
            STOPLOSS 3900
            TP1 4200
            TP2 4300
            TP3 4400
            TP4 4500
            TP5 4600
        """.trimIndent()

        // Existing parser rules remain untouched (stores raw 4000/4100/3900 at ingestion time)
        val preParsed = SignalParser.parseSignal(rawMsg, "Crypto")
        assertEquals("STRKUSDT", preParsed.symbol)
        assertEquals(4000.0, preParsed.entryPrice!!, 1e-6)
        assertEquals(listOf(4100.0), preParsed.additionalEntries)
        assertEquals(3900.0, preParsed.stopLoss!!, 1e-6)

        val (sigId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = tBase.toString(),
                notificationTime = tBase.toString(),
                channel = "US CRYPTO LEAKS",
                category = "Crypto",
                message = rawMsg,
                notificationId = "strk-scale-1"
            )
        )
        assertNotNull(sigId)

        binanceHandler = { sym, _, _ ->
            listOf(
                Candle("binance", sym, "BINANCE", "1m", tBase.plusSeconds(60).toString(), 0.0418, 0.0422, 0.0405, 0.0408, 1200.0),
                Candle("binance", sym, "BINANCE", "1m", tBase.plusSeconds(120).toString(), 0.0408, 0.0412, 0.0398, 0.0402, 1500.0),
                Candle("binance", sym, "BINANCE", "1m", tBase.plusSeconds(180).toString(), 0.0402, 0.0435, 0.0401, 0.0432, 1800.0)
            )
        }

        val out = verificationService.processSignal(sigId!!, runType = "manual")
        assertEquals("target_hit", out.status)

        // DB row, chart, and explanation now reflect the scaled values cleanly with raw metadata preserved
        val row = db.coreDao().getSignalJoinedById(sigId)!!
        assertEquals(0.04, row.entryPrice!!, 1e-9)
        assertEquals("[0.041]", row.additionalEntries)
        assertEquals(0.039, row.stopLoss!!, 1e-9)
        assertEquals(1e-5, row.priceScaleFactor!!, 1e-12)
        assertNotNull(row.rawLevelsJson)
        assertTrue(row.parsingExplanation.orEmpty().contains("Decimal scale adjusted"))

        val chart = repo.getSignalChart(sigId)!!
        assertEquals(0.04, chart.entryPrice!!, 1e-9)
        assertEquals(listOf(0.041), chart.additionalEntries)
        assertEquals(0.039, chart.stopLoss!!, 1e-9)
        assertEquals(1e-5, chart.priceScaleFactor!!, 1e-12)
        assertNotNull(chart.rawLevelsJson)

        // Quick Fix / Edit -> Revert to Raw restores exact 4000/4100/3900 and prevents re-scaling
        assertTrue(repo.updateSignal(sigId, SignalEditPayload(manualReviewStatus = "resolved", revertToRawScale = true)))
        val reverted = db.coreDao().getSignalJoinedById(sigId)!!
        assertEquals("manually_corrected", reverted.parsingStatus)
        assertEquals(4000.0, reverted.entryPrice!!, 1e-6)
        assertEquals(listOf(4100.0), com.example.util.JsonUtils.jsonToDoubleList(reverted.additionalEntries))
        assertEquals(3900.0, reverted.stopLoss!!, 1e-6)
        assertNull(reverted.priceScaleFactor)
        assertNull(reverted.rawLevelsJson)
        assertTrue(reverted.parsingExplanation.orEmpty().contains("Reverted decimal scaling"))

        // Re-running verification respects manual override (does not re-scale)
        val afterRevertOut = verificationService.processSignal(sigId, runType = "manual")
        assertEquals("pending", afterRevertOut.status)
        assertEquals(4000.0, db.coreDao().getSignalJoinedById(sigId)!!.entryPrice!!, 1e-6)
    }

    @Test
    fun `MIGRATION_7_8 adds price scale columns to signals without losing rows`() {
        val cb = object : SupportSQLiteOpenHelper.Callback(7) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE signals (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, raw_notification_id INTEGER NOT NULL, " +
                        "symbol TEXT, direction TEXT, entry_price REAL, additional_entries TEXT NOT NULL DEFAULT '[]', " +
                        "stop_loss REAL, targets TEXT NOT NULL DEFAULT '[]', entry_mode TEXT NOT NULL DEFAULT 'limit', " +
                        "parsing_status TEXT NOT NULL, parsing_confidence REAL NOT NULL DEFAULT 0.0, " +
                        "manual_review_status TEXT NOT NULL DEFAULT 'not_required', verification_status TEXT NOT NULL DEFAULT 'pending', " +
                        "updated_at TEXT NOT NULL)"
                )
                db.execSQL(
                    "INSERT INTO signals(id, raw_notification_id, symbol, entry_price, parsing_status, updated_at) " +
                        "VALUES(1, 10, 'STRKUSDT', 4000.0, 'parsed', '2026-12-03T17:32:00Z')"
                )
            }

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
        }
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(null)
                .callback(cb)
                .build()
        )
        val sqlite = helper.writableDatabase
        AppDatabase.MIGRATION_7_8.migrate(sqlite)

        val cursor = sqlite.query("SELECT symbol, entry_price, price_scale_factor, raw_levels_json FROM signals WHERE id = 1")
        assertTrue(cursor.moveToFirst())
        assertEquals("STRKUSDT", cursor.getString(0))
        assertEquals(4000.0, cursor.getDouble(1), 1e-6)
        assertTrue(cursor.isNull(2))
        assertTrue(cursor.isNull(3))
        cursor.close()
        sqlite.close()
    }
}
