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
import com.example.domain.verification.VerifiableSignal
import com.example.domain.verification.VerificationEngine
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AverageEntryAnalysisTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var secretStore: InMemorySecretStore
    private lateinit var eventBus: EventBus
    private lateinit var ingestion: SignalIngestionService
    private lateinit var verificationService: VerificationService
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
        repository = SignalRepository(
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

    private fun candle(symbol: String, ts: String, o: Double, h: Double, l: Double, c: Double) = Candle(
        provider = "binance",
        symbol = symbol,
        exchange = "USD-M",
        interval = "1m",
        candleTimestamp = ts,
        open = o,
        high = h,
        low = l,
        close = c,
        volume = 100.0
    )

    private suspend fun insertCryptoSignal(
        notifId: String,
        channel: String,
        symbol: String,
        entryPrice: Double,
        additionalEntriesJson: String,
        stopLoss: Double,
        targetsJson: String,
        startIso: String
    ): Long {
        val core = db.coreDao()
        val rawId = core.insertRawNotification(
            RawNotificationEntity(
                receivedAt = startIso,
                notificationTime = startIso,
                sourceApp = "Telegram",
                packageName = "org.telegram.messenger",
                channel = channel,
                category = "Crypto",
                title = channel,
                message = "BUY $symbol",
                notificationId = notifId,
                importedAt = startIso
            )
        )
        return core.insertSignal(
            SignalEntity(
                rawNotificationId = rawId,
                symbol = symbol,
                direction = "BUY",
                entryPrice = entryPrice,
                additionalEntries = additionalEntriesJson,
                stopLoss = stopLoss,
                targets = targetsJson,
                entryMode = "limit",
                parsingStatus = "parsed",
                updatedAt = startIso
            )
        )
    }

    @Test
    fun `VerificationEngine evaluates averageLeg alongside Entry 1 and Entry 2`() {
        val candles = listOf(
            candle("BTCUSDT", "2026-01-01T00:00:00Z", 104.0, 105.0, 99.0, 101.0),
            candle("BTCUSDT", "2026-01-01T00:01:00Z", 101.0, 102.0, 94.0, 96.0),
            candle("BTCUSDT", "2026-01-01T00:02:00Z", 96.0, 112.0, 95.5, 111.0)
        )
        val signal = VerifiableSignal(
            direction = "BUY",
            entryPrice = 100.0,
            additionalEntries = listOf(95.0),
            stopLoss = 90.0,
            targets = listOf(110.0),
            entryMode = "limit",
            entryStartTimesIso = listOf("2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z")
        )

        val result = VerificationEngine.verifyDetailed(signal, candles)
        val avg = result.timeline.averageLeg
        assertNotNull(avg)
        assertEquals(0, avg!!.leg)
        assertEquals("avg", avg.legType)
        assertEquals(97.5, avg.entryPrice, 1e-6)
        assertTrue(avg.entered)
        assertEquals("target_hit", avg.outcome)
        assertEquals(12.5, avg.pointsPnl, 1e-6)
        assertEquals("2026-01-01T00:01:00Z", avg.entryHitAt)
        assertEquals("2026-01-01T00:02:00Z", avg.exitTime)

        // Entry 1 & Entry 2 remain individually evaluated in legs list
        assertEquals(2, result.timeline.legs.size)
        assertEquals(100.0, result.timeline.legs[0].entryPrice, 1e-6)
        assertEquals(10.0, result.timeline.legs[0].pointsPnl, 1e-6)
        assertEquals(95.0, result.timeline.legs[1].entryPrice, 1e-6)
        assertEquals(15.0, result.timeline.legs[1].pointsPnl, 1e-6)
        assertEquals("target_hit", result.status)
    }

    @Test
    fun `VerificationEngine handles single entry averageLeg mirroring and partial Entry 1 fill`() {
        val singleCandles = listOf(
            candle("BTCUSDT", "2026-01-01T00:00:00Z", 101.0, 102.0, 99.5, 100.5),
            candle("BTCUSDT", "2026-01-01T00:01:00Z", 100.5, 111.0, 100.0, 110.0)
        )
        val singleRes = VerificationEngine.verifyDetailed(
            VerifiableSignal(
                direction = "BUY",
                entryPrice = 100.0,
                stopLoss = 94.0,
                targets = listOf(110.0),
                entryMode = "limit"
            ),
            singleCandles
        )
        val singleAvg = singleRes.timeline.averageLeg!!
        assertEquals(100.0, singleAvg.entryPrice, 1e-6)
        assertEquals("target_hit", singleAvg.outcome)
        assertEquals(10.0, singleAvg.pointsPnl, 1e-6)

        // Two entries (100 & 90 -> avg 95), price dips only to 98 and touches TP1 110:
        // Headline verification stays "target_hit" from Entry 1 (previous default behavior),
        // while Average Entry records entered=false for Average Entry analysis.
        val partialCandles = listOf(
            candle("BTCUSDT", "2026-01-01T00:00:00Z", 102.0, 103.0, 98.0, 101.0),
            candle("BTCUSDT", "2026-01-01T00:01:00Z", 101.0, 112.0, 100.0, 111.0),
            candle("BTCUSDT", "2026-01-01T07:00:00Z", 111.0, 112.0, 109.0, 110.0)
        )
        val partialRes = VerificationEngine.verifyDetailed(
            VerifiableSignal(
                direction = "BUY",
                entryPrice = 100.0,
                additionalEntries = listOf(90.0),
                stopLoss = 85.0,
                targets = listOf(110.0),
                entryMode = "limit",
                entryStartTimesIso = listOf("2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z")
            ),
            partialCandles,
            entryCutoffIso = "2026-01-01T06:00:00Z"
        )
        val pAvg = partialRes.timeline.averageLeg!!
        assertFalse(pAvg.entered)
        assertEquals(95.0, pAvg.entryPrice, 1e-6)
        assertTrue(partialRes.timeline.legs[0].entered)
        assertEquals("target_hit", partialRes.timeline.legs[0].outcome)
        assertFalse(partialRes.timeline.legs[1].entered)
        assertEquals("target_hit", partialRes.status)
    }

    @Test
    fun `Default P&L uses combined multi-entry way while Average Entry, Entry 1, and Entry 2 work for analysis`() = runBlocking {
        // Configure explicit position notional $950 for Crypto (category + ETHUSDT/SOLUSDT symbol seeds)
        repository.saveDefaultSlRules(
            mapOf(
                "CRYPTO" to DefaultSlCategoryRule(
                    usdAmount = 950.0,
                    symbols = linkedMapOf(
                        "ETHUSDT" to DefaultSlSymbolRule(usdAmount = 950.0),
                        "SOLUSDT" to DefaultSlSymbolRule(usdAmount = 950.0)
                    )
                )
            )
        )

        val alphaStart = "2026-02-01T01:00:00Z"
        val betaStart = "2026-02-01T10:00:00Z"

        binanceHandler = { symbol, _, _ ->
            when (symbol) {
                // Signal 1 (ETHUSDT): Entries 100 & 90 (Avg = 95), SL = 85, TP1 = 105, TP2 = 120
                "ETHUSDT" -> listOf(
                    candle("ETHUSDT", "2026-02-01T01:00:00Z", 102.0, 103.0, 89.0, 92.0),
                    candle("ETHUSDT", "2026-02-01T01:05:00Z", 92.0, 108.0, 91.0, 106.0),
                    candle("ETHUSDT", "2026-02-01T08:00:00Z", 106.0, 107.0, 103.0, 104.0)
                )
                // Signal 2 (SOLUSDT): Entries 100 & 90 (Avg = 95), SL = 80, TP1 = 110. Price touches only 98 (Entry 1 enters & wins, Avg & Entry 2 miss!)
                "SOLUSDT" -> listOf(
                    candle("SOLUSDT", "2026-02-01T10:00:00Z", 101.0, 102.0, 98.0, 100.0),
                    candle("SOLUSDT", "2026-02-01T10:05:00Z", 100.0, 112.0, 99.0, 111.0),
                    candle("SOLUSDT", "2026-02-01T17:00:00Z", 111.0, 112.0, 109.0, 110.0)
                )
                else -> emptyList()
            }
        }

        val sig1Id = insertCryptoSignal(
            notifId = "avg-sig-eth",
            channel = "Alpha Desk",
            symbol = "ETHUSDT",
            entryPrice = 100.0,
            additionalEntriesJson = "[90.0]",
            stopLoss = 85.0,
            targetsJson = "[105.0, 120.0]",
            startIso = alphaStart
        )
        val sig2Id = insertCryptoSignal(
            notifId = "avg-sig-sol",
            channel = "Beta Desk",
            symbol = "SOLUSDT",
            entryPrice = 100.0,
            additionalEntriesJson = "[90.0]",
            stopLoss = 80.0,
            targetsJson = "[110.0]",
            startIso = betaStart
        )

        verificationService.processSignal(sig1Id, runType = "manual")
        verificationService.processSignal(sig2Id, runType = "manual")

        val eth = repository.getSignalEnriched(sig1Id)!!
        assertEquals(95.0, eth.averageEntryPrice!!, 1e-6)
        assertEquals(2, eth.tradesCount) // Default remains 2 combined trades (Entry 1 + Entry 2)
        assertNotNull(eth.averageLeg)
        assertNotNull(eth.entry1Leg)
        assertNotNull(eth.entry2Leg)
        // Entry 1 = 100 (+$47.50) + Entry 2 = 90 (+$158.33) -> Combined default = +$205.83
        assertEquals(205.83, eth.tp1PnlAmount, 1e-2)
        assertEquals(205.83, eth.pnlAmount, 1e-2)
        assertEquals(205.83, eth.sceneForEntryMode("combined", "tp1").pnl, 1e-2)
        // Average Entry = 95: qty = 950 / 95 = 10, TP1 = 105 -> +10 * 10 = +$100.00 (analysis)
        assertEquals(100.0, eth.sceneForEntryMode("avg", "tp1").pnl, 1e-2)
        assertEquals(47.5, eth.sceneForEntryMode("entry1", "tp1").pnl, 1e-2)
        assertEquals(158.33, eth.sceneForEntryMode("entry2", "tp1").pnl, 1e-2)

        val sol = repository.getSignalEnriched(sig2Id)!!
        // On SOL: Entry 1 triggered at 100 & hit TP1 (+$95.00), Avg (95) & Entry 2 (90) did not enter
        assertFalse(sol.averageLeg!!.entered)
        assertEquals(1, sol.tradesCount)
        assertEquals(95.0, sol.pnlAmount, 1e-2)
        assertEquals(95.0, sol.sceneForEntryMode("combined", "tp1").pnl, 1e-2)
        assertEquals(0.0, sol.sceneForEntryMode("avg", "tp1").pnl, 1e-6)
        val solE1Scene = sol.sceneForEntryMode("entry1", "tp1")
        assertTrue(solE1Scene.entered)
        assertEquals("target_hit", solE1Scene.outcome)
        assertEquals(95.0, solE1Scene.pnl, 1e-2)
        assertEquals(0.0, sol.sceneForEntryMode("entry2", "tp1").pnl, 1e-6)

        // Default filtered P&L summary uses "combined" (previous way): ETH ($205.83) + SOL ($95.00) = $300.83
        val defaultSummary = repository.computeFilteredPnlSummary(listOf(eth, sol), basis = "tp1")
        assertEquals("combined", defaultSummary.entryMode)
        assertEquals(2, defaultSummary.tp1Hits)
        assertEquals(300.83, defaultSummary.pnlUsd, 1e-2)
        assertEquals(100.0, defaultSummary.avgEntryPnlUsd, 1e-2)
        assertEquals(142.5, defaultSummary.entry1PnlUsd, 1e-2) // 47.5 + 95.0
        assertEquals(158.33, defaultSummary.entry2PnlUsd, 1e-2)

        // Switching summary to Average Entry ("avg") analyzes 1-trade mean entry: ETH wins (+$100), SOL missed ($0)
        val avgSummary = repository.computeFilteredPnlSummary(listOf(eth, sol), basis = "tp1", entryMode = "avg")
        assertEquals("avg", avgSummary.entryMode)
        assertEquals(1, avgSummary.tp1Hits)
        assertEquals(100.0, avgSummary.pnlUsd, 1e-2)

        // Channel analytics defaults to "combined" and switches cleanly to "avg" / "entry1" / "entry2"
        val chDefault = repository.getFilteredChannelAnalytics(pnlBasis = "tp1")
        val betaDefault = chDefault.first { it.channel == "Beta Desk" }
        assertEquals("combined", betaDefault.entryMode)
        assertEquals(1, betaDefault.tp1Hits)
        assertEquals(95.0, betaDefault.pnlUsd, 1e-2)
        assertEquals(0.0, betaDefault.avgEntryPnlUsd, 1e-2)

        val chAvg = repository.getFilteredChannelAnalytics(pnlBasis = "tp1", entryMode = "avg")
        val betaAvg = chAvg.first { it.channel == "Beta Desk" }
        assertEquals(0, betaAvg.tp1Hits)
        assertEquals(0.0, betaAvg.pnlUsd, 1e-2)
        assertEquals(95.0, betaAvg.entry1PnlUsd, 1e-2)

        val chE1 = repository.getFilteredChannelAnalytics(pnlBasis = "tp1", entryMode = "entry1")
        val betaE1 = chE1.first { it.channel == "Beta Desk" }
        assertEquals(1, betaE1.tp1Hits)
        assertEquals(100.0, betaE1.winRate, 1e-2)
        assertEquals(95.0, betaE1.pnlUsd, 1e-2)

        // Channel group analytics defaults to "combined" while supporting "avg" / "entry1" / "entry2" selection
        val group = repository.createChannelGroup(
            name = "Desk Compare",
            description = "Alpha + Beta",
            channels = listOf("Alpha Desk", "Beta Desk")
        )
        val grpDefault = repository.getChannelGroupAnalytics(pnlBasis = "tp1").first { it.groupId == group.id }
        val grpAvg = repository.getChannelGroupAnalytics(pnlBasis = "tp1", entryMode = "avg").first { it.groupId == group.id }
        val grpE1 = repository.getChannelGroupAnalytics(pnlBasis = "tp1", entryMode = "entry1").first { it.groupId == group.id }
        val grpE2 = repository.getChannelGroupAnalytics(pnlBasis = "tp1", entryMode = "entry2").first { it.groupId == group.id }

        assertEquals("combined", grpDefault.entryMode)
        assertEquals(2, grpDefault.tp1Hits)
        assertEquals(300.83, grpDefault.pnlUsd, 1e-2)
        assertEquals(1, grpAvg.tp1Hits)
        assertEquals(100.0, grpAvg.pnlUsd, 1e-2)
        assertEquals(2, grpE1.tp1Hits)
        assertEquals(142.5, grpE1.pnlUsd, 1e-2)
        assertEquals(1, grpE2.tp1Hits)
        assertEquals(158.33, grpE2.pnlUsd, 1e-2)
        assertEquals(100.0, grpDefault.avgEntryPnlUsd, 1e-2)
        assertEquals(158.33, grpDefault.entry2PnlUsd, 1e-2)

        // Recalculation after changing sizing rules updates both combined headline & Average Entry / Entry 1 / Entry 2 legs
        repository.saveDefaultSlRules(
            mapOf(
                "CRYPTO" to DefaultSlCategoryRule(
                    usdAmount = 1900.0,
                    symbols = linkedMapOf(
                        "ETHUSDT" to DefaultSlSymbolRule(usdAmount = 1900.0),
                        "SOLUSDT" to DefaultSlSymbolRule(usdAmount = 1900.0)
                    )
                )
            )
        )
        val ethAfterRecalc = repository.getSignalEnriched(sig1Id)!!
        assertEquals(411.67, ethAfterRecalc.pnlAmount, 1e-2) // 95.0 + 316.67
        assertEquals(200.0, ethAfterRecalc.sceneForEntryMode("avg", "tp1").pnl, 1e-2)
        assertEquals(95.0, ethAfterRecalc.sceneForEntryMode("entry1", "tp1").pnl, 1e-2)
        assertEquals(316.67, ethAfterRecalc.sceneForEntryMode("entry2", "tp1").pnl, 1e-2)
    }
}
