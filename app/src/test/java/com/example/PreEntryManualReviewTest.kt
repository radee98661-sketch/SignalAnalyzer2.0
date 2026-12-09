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
import com.example.data.repository.SignalEditPayload
import com.example.data.repository.SignalIngestionService
import com.example.data.repository.SignalRepository
import com.example.data.repository.VerificationService
import com.example.domain.model.Candle
import com.example.domain.verification.VerifiableSignal
import com.example.domain.verification.VerificationEngine
import com.example.util.TimeUtils
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PreEntryManualReviewTest {

    private lateinit var db: AppDatabase
    private lateinit var secretStore: InMemorySecretStore
    private lateinit var eventBus: EventBus
    private lateinit var ingestion: SignalIngestionService
    private lateinit var verification: VerificationService
    private lateinit var repository: SignalRepository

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
    fun setUp(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.initializeDefaults()
        secretStore = InMemorySecretStore()
        eventBus = EventBus()
        ingestion = SignalIngestionService(db, eventBus)
        verification = VerificationService(
            db = db,
            secretStore = secretStore,
            providers = fakeProviders,
            eventBus = eventBus,
            failover = ProviderFailoverManager(),
            rateLimiter = ProviderRateLimiter(clockMs = { 0L }, sleeper = {})
        )
        repository = SignalRepository(
            context = ctx,
            db = db,
            secretStore = secretStore,
            providers = fakeProviders,
            ingestionService = ingestion,
            verificationService = verification,
            syncClient = GoogleSheetsSyncClient(db, secretStore, ingestion, eventBus),
            eventBus = eventBus
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun candle(ts: String, o: Double, h: Double, l: Double, c: Double) = Candle(
        provider = "binance",
        symbol = "BTCUSDT",
        exchange = "USD-M",
        interval = "1m",
        candleTimestamp = ts,
        open = o,
        high = h,
        low = l,
        close = c,
        volume = 100.0
    )

    @Test
    fun `VerificationEngine flags pre-entry TP or SL touches as manual_review while leaving normal trades unaffected`() {
        // Exact scenario: Signal @ 09:32 (Entry=100, TP1=120, TP2=140, TP3=160, SL=80)
        // 09:46 touches TP1=120 before Entry=100; 09:51 triggers Entry=100; 10:13 hits SL=80
        val preTpCandles = listOf(
            candle("2026-12-07T04:02:00Z", 108.0, 112.0, 104.0, 110.0),
            candle("2026-12-07T04:16:00Z", 115.0, 122.65, 110.7, 120.5),
            candle("2026-12-07T04:21:00Z", 105.0, 106.0, 99.5, 101.0),
            candle("2026-12-07T04:43:00Z", 84.0, 85.0, 79.0, 80.5)
        )
        val limitSig = VerifiableSignal(
            direction = "BUY",
            entryPrice = 100.0,
            stopLoss = 80.0,
            targets = listOf(120.0, 140.0, 160.0),
            entryMode = "limit",
            entryStartTimesIso = listOf("2026-12-07T04:02:00Z")
        )

        val reviewRes = VerificationEngine.verifyDetailed(limitSig, preTpCandles)
        assertEquals("manual_review", reviewRes.status)
        assertTrue(reviewRes.detail.contains("TP1 (120)"))
        assertEquals(0, reviewRes.timeline.maxTpHit)
        assertFalse(reviewRes.timeline.allTargetsHit)
        assertTrue(reviewRes.timeline.events.any { it.type == "pre_entry_tp" && it.price == 120.0 })
        assertEquals("manual_review", reviewRes.timeline.legs.first().outcome)
        assertEquals(0.0, reviewRes.timeline.legs.first().pointsPnl, 1e-6)
        assertEquals("manual_review", reviewRes.timeline.averageLeg?.outcome)

        // Pre-entry SL touch before Entry also triggers manual_review
        val preSlCandles = listOf(
            candle("2026-12-07T04:05:00Z", 82.0, 84.0, 79.0, 81.0),
            candle("2026-12-07T04:10:00Z", 95.0, 101.0, 94.0, 100.5),
            candle("2026-12-07T04:15:00Z", 101.0, 125.0, 100.0, 124.0)
        )
        val slRes = VerificationEngine.verifyDetailed(limitSig, preSlCandles)
        assertEquals("manual_review", slRes.status)
        assertTrue(slRes.detail.contains("SL (80)"))
        assertTrue(slRes.timeline.events.any { it.type == "pre_entry_sl" && it.price == 80.0 })

        // allowPreEntryTrigger = true (resolved by user) or market_now bypasses hold cleanly
        val resolvedRes = VerificationEngine.verifyDetailed(limitSig, preTpCandles, allowPreEntryTrigger = true)
        assertEquals("stop_loss_hit", resolvedRes.status)

        val marketRes = VerificationEngine.verifyDetailed(limitSig.copy(entryMode = "market_now"), preTpCandles)
        assertEquals("target_hit", marketRes.status)

        // Normal 2-entry trade: Entry 1 (100) triggers first, hits TP1 (120), then later reaches Entry 2 (90) -> NOT manual_review
        val twoEntryCandles = listOf(
            candle("2026-12-07T04:05:00Z", 102.0, 103.0, 99.5, 101.0),
            candle("2026-12-07T04:10:00Z", 101.0, 122.0, 100.0, 121.0),
            candle("2026-12-07T04:20:00Z", 110.0, 111.0, 89.5, 92.0)
        )
        val twoEntryRes = VerificationEngine.verifyDetailed(
            limitSig.copy(additionalEntries = listOf(90.0), entryStartTimesIso = listOf("2026-12-07T04:02:00Z", "2026-12-07T04:02:00Z")),
            twoEntryCandles
        )
        assertEquals("target_hit", twoEntryRes.status)
    }

    @Test
    fun `manual_review signals are excluded from all P&L and analytics until user resolves in Quick Fix`() = runBlocking {
        val startIso = "2026-12-07T04:02:04Z"
        binanceHandler = { _, _, _ ->
            listOf(
                candle("2026-12-07T04:02:00Z", 108.0, 112.0, 104.0, 110.0),
                candle("2026-12-07T04:16:00Z", 115.0, 122.65, 110.7, 120.5), // touches TP1 120 before Entry
                candle("2026-12-07T04:21:00Z", 105.0, 106.0, 99.5, 101.0),    // Entry 100 hit later
                candle("2026-12-07T04:43:00Z", 84.0, 85.0, 79.0, 80.5)        // SL 80 hit post-entry
            )
        }

        val core = db.coreDao()
        val rawId = core.insertRawNotification(
            RawNotificationEntity(
                receivedAt = startIso,
                notificationTime = startIso,
                sourceApp = "Telegram",
                packageName = "org.telegram.messenger",
                channel = "Review Channel",
                category = "Crypto",
                title = "Review Channel",
                message = "BTCUSDT BUY ENTRY 100 TP 120 140 160 SL 80",
                notificationId = "pre-entry-rev-1",
                importedAt = startIso
            )
        )
        val sigId = core.insertSignal(
            SignalEntity(
                rawNotificationId = rawId,
                symbol = "BTCUSDT",
                direction = "BUY",
                entryPrice = 100.0,
                stopLoss = 80.0,
                targets = "[120.0, 140.0, 160.0]",
                entryMode = "limit",
                parsingStatus = "parsed",
                updatedAt = startIso
            )
        )

        val out = verification.processSignal(sigId, runType = "manual")
        assertEquals("manual_review", out.status)
        assertEquals(0, out.tradesCount)
        assertEquals(0.0, out.pnlAmount, 1e-6)

        val enriched = repository.getSignalEnriched(sigId)!!
        assertEquals("manual_review", enriched.row.verificationStatus)
        assertEquals("required", enriched.row.manualReviewStatus)
        assertTrue(enriched.isManualNeeded)
        assertEquals(0, enriched.tradesCount)
        assertEquals(0.0, enriched.pnlAmount, 1e-6)

        // Excluded from all entry-mode P&L rollups, channel analytics, group analytics, and overview
        for (mode in listOf("combined", "avg", "entry1", "entry2")) {
            val scene = enriched.sceneForEntryMode(mode, "tp1")
            assertFalse(scene.entered)
            assertEquals("manual_review", scene.outcome)
            assertEquals(0.0, scene.pnl, 1e-6)

            val summary = repository.computeFilteredPnlSummary(listOf(enriched), basis = "tp1", entryMode = mode)
            assertEquals(0.0, summary.pnlUsd, 1e-6)
            assertEquals(0, summary.tp1Hits)
            assertEquals(0, summary.slOnlyHits)
        }

        val chRow = repository.getFilteredChannelAnalytics().first { it.channel == "Review Channel" }
        assertEquals(0.0, chRow.pnlUsd, 1e-6)
        assertEquals(0, chRow.targets)
        assertEquals(0, chRow.stops)

        val overview = repository.getOverview()
        assertEquals(0.0, overview.pnlUsd, 1e-6)
        assertEquals(0, overview.targetHits)
        assertEquals(0, overview.stopLossHits)

        // Filterable via manual_review, needs_review, and manual_needed
        assertTrue(repository.getSignals(status = "manual_review").any { it.row.id == sigId })
        assertTrue(repository.getSignals(status = "needs_review").any { it.row.id == sigId })
        assertTrue(repository.getSignals(status = "manual_needed").any { it.row.id == sigId })

        // Resolving via Quick Fix (e.g., switching to market_now + manual_review_status = resolved) re-verifies into P&L
        assertTrue(
            repository.updateSignal(
                sigId,
                SignalEditPayload(entryMode = "market_now", manualReviewStatus = "resolved")
            )
        )
        val resolvedOut = verification.processSignal(sigId, runType = "manual")
        assertEquals("target_hit", resolvedOut.status)
        assertEquals(1, resolvedOut.tradesCount)
        assertTrue(resolvedOut.pnlAmount > 0.0)
    }
}
