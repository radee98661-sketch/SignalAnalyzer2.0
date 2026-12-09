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
import com.example.server.LanAuthManager
import com.example.server.LanDashboardServer
import com.example.util.TimeUtils
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DirectTpCutoffAndSignalGroupFilterTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var secretStore: InMemorySecretStore
    private lateinit var eventBus: EventBus
    private lateinit var ingestion: SignalIngestionService
    private lateinit var verificationService: VerificationService
    private lateinit var repository: SignalRepository
    private lateinit var authManager: LanAuthManager
    private lateinit var server: LanDashboardServer
    private lateinit var client: OkHttpClient
    private var port: Int = 0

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
        authManager = LanAuthManager(secretStore)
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
        repository.saveDefaultSlRules(
            mapOf(
                "CRYPTO" to DefaultSlCategoryRule(
                    usdAmount = 1000.0,
                    symbols = linkedMapOf(
                        "BTCUSDT" to DefaultSlSymbolRule(usdAmount = 1000.0),
                        "SOLUSDT" to DefaultSlSymbolRule(usdAmount = 1000.0)
                    )
                )
            )
        )
        server = LanDashboardServer(
            repository = repository,
            authManager = authManager,
            assetLoader = { name -> "<html>$name</html>".toByteArray() }
        )
        server.start("127.0.0.1", 0)
        port = server.actualPort()
        client = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
    }

    @After
    fun tearDown() {
        server.stop()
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
    fun `entry 1 hitting TP before entry 2 enters marks entry 2 analysisOnly and isolates main Pnl even after pullback to SL`() = runBlocking {
        val startIso = "2026-01-01T00:00:00Z"
        val candles = listOf(
            // Entry 1 (100) fills on bar 0 without touching Entry 2 (90)
            candle("BTCUSDT", "2026-01-01T00:00:00Z", 104.0, 105.0, 99.0, 102.0),
            // Price surges directly to TP1 (110) before Entry 2 ever triggers
            candle("BTCUSDT", "2026-01-01T00:01:00Z", 102.0, 112.0, 101.0, 111.0),
            // Price later drops back through Entry 2 (90) on bar 2 without touching TP1 (110) or SL (80)
            candle("BTCUSDT", "2026-01-01T00:02:00Z", 108.0, 108.5, 88.0, 89.0),
            // Price hits SL (80) on bar 3
            candle("BTCUSDT", "2026-01-01T00:03:00Z", 89.0, 89.5, 78.0, 79.0)
        )
        binanceHandler = { _, _, _ -> candles }

        val sigId = insertCryptoSignal(
            notifId = "sig-cutoff-tp1-sl",
            channel = "CutOff Chan",
            symbol = "BTCUSDT",
            entryPrice = 100.0,
            additionalEntriesJson = "[90.0]",
            stopLoss = 80.0,
            targetsJson = "[110.0]",
            startIso = startIso
        )

        verificationService.processSignal(sigId, runType = "manual")
        val enriched = repository.getSignalEnriched(sigId)!!

        // Main headline & P&L must reflect ONLY Entry 1 (+10% on $1000 = +$100, 1 trade), NOT Entry 2's later SL loss
        assertEquals("target_hit", enriched.row.verificationStatus)
        assertEquals(1, enriched.tradesCount)
        assertFalse(enriched.closedBySlAfterTp)
        assertNull(enriched.row.stopLossHitAt)
        assertTrue("Expected positive Entry 1 main P&L, got ${enriched.pnlAmount}", enriched.pnlAmount > 0.0)
        assertEquals(enriched.entry1Leg!!.moneyPnl, enriched.pnlAmount, 1e-6)

        // Entry 2 remains independently calculated inside legs with analysisOnly = true for user analysis
        assertEquals(2, enriched.legs.size)
        val leg1 = enriched.legs[0]
        val leg2 = enriched.legs[1]
        assertTrue(leg1.entered)
        assertFalse(leg1.analysisOnly)
        assertEquals("target_hit", leg1.outcome)
        assertTrue(leg2.entered)
        assertTrue(leg2.analysisOnly)
        assertEquals("stop_loss_hit", leg2.outcome)
        assertTrue(leg2.moneyPnl < 0.0)

        // Scene checks: combined uses main Entry 1, while entry2 mode still exposes Entry 2's analysis scene
        val combinedScene = enriched.sceneForEntryMode("combined", "tp1")
        assertEquals("target_hit", combinedScene.outcome)
        assertEquals(enriched.pnlAmount, combinedScene.pnl, 1e-6)
        val e2Scene = enriched.sceneForEntryMode("entry2", "tp1")
        assertTrue(e2Scene.applicable)
        assertEquals("stop_loss_hit", e2Scene.outcome)
        assertEquals(leg2.moneyPnl, e2Scene.pnl, 1e-6)

        // Recalculating P&L keeps tradesCount = 1 and main pnlAmount intact
        verificationService.recalculateAllTradeResultsPnl(repository.getDefaultSlRules())
        val recalc = repository.getSignalEnriched(sigId)!!
        assertEquals(1, recalc.tradesCount)
        assertEquals(enriched.pnlAmount, recalc.pnlAmount, 1e-6)
    }

    @Test
    fun `multi-TP signal hitting TP1 then pulling back through Entry 2 to SL records Entry 1 TP-then-SL without triggering Entry 2 into main Pnl`() {
        val candles = listOf(
            candle("ETHUSDT", "2026-01-01T00:00:00Z", 104.0, 105.0, 99.0, 102.0), // Entry 1 fills
            candle("ETHUSDT", "2026-01-01T00:01:00Z", 102.0, 112.0, 101.0, 111.0), // TP1 (110) hits; TP2 (130) pending
            candle("ETHUSDT", "2026-01-01T00:02:00Z", 108.0, 108.5, 88.0, 89.0),  // Pulls back through Entry 2 (90)
            candle("ETHUSDT", "2026-01-01T00:03:00Z", 89.0, 89.5, 78.0, 79.0)     // Continues to SL (80)
        )
        val detail = VerificationEngine.verifyDetailed(
            VerifiableSignal(
                direction = "BUY",
                entryPrice = 100.0,
                additionalEntries = listOf(90.0),
                stopLoss = 80.0,
                targets = listOf(110.0, 130.0),
                entryMode = "limit",
                entryStartTimesIso = listOf("2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z")
            ),
            candles
        )

        assertEquals("target_hit", detail.status)
        assertEquals(1, detail.timeline.maxTpHit)
        assertTrue(detail.timeline.closedBySlAfterTp)
        assertEquals("2026-01-01T00:03:00Z", detail.timeline.stopLossHitAt)

        val leg1 = detail.timeline.legs[0]
        val leg2 = detail.timeline.legs[1]
        assertFalse(leg1.analysisOnly)
        assertEquals("target_hit", leg1.outcome)
        assertEquals(10.0, leg1.pointsPnl, 1e-6)
        assertTrue(leg2.entered)
        assertTrue(leg2.analysisOnly)
        assertEquals("stop_loss_hit", leg2.outcome)
        assertEquals(-10.0, leg2.pointsPnl, 1e-6)
    }

    @Test
    fun `both entries filling BEFORE TP1 remain main trades summed into combined Pnl`() = runBlocking {
        val startIso = "2026-01-01T00:00:00Z"
        val candles = listOf(
            candle("SOLUSDT", "2026-01-01T00:00:00Z", 104.0, 105.0, 99.0, 101.0), // Entry 1 fills
            candle("SOLUSDT", "2026-01-01T00:01:00Z", 101.0, 102.0, 89.0, 95.0),  // Entry 2 fills BEFORE TP1
            candle("SOLUSDT", "2026-01-01T00:02:00Z", 95.0, 112.0, 94.0, 111.0)   // TP1 fills for both
        )
        binanceHandler = { _, _, _ -> candles }

        val sigId = insertCryptoSignal(
            notifId = "sig-both-before-tp1",
            channel = "BothChan",
            symbol = "SOLUSDT",
            entryPrice = 100.0,
            additionalEntriesJson = "[90.0]",
            stopLoss = 80.0,
            targetsJson = "[110.0]",
            startIso = startIso
        )

        verificationService.processSignal(sigId, runType = "manual")
        val enriched = repository.getSignalEnriched(sigId)!!

        assertEquals(2, enriched.tradesCount)
        assertFalse(enriched.legs[0].analysisOnly)
        assertFalse(enriched.legs[1].analysisOnly)
        assertEquals(enriched.entry1Leg!!.moneyPnl + enriched.entry2Leg!!.moneyPnl, enriched.pnlAmount, 1e-6)
    }

    @Test
    fun `Signal Management filters and LAN API support filtering by Channel Group`() = runBlocking {
        val startIso = "2026-01-01T00:00:00Z"
        val candles = listOf(
            candle("BTCUSDT", "2026-01-01T00:00:00Z", 102.0, 103.0, 99.0, 101.0),
            candle("BTCUSDT", "2026-01-01T00:01:00Z", 101.0, 112.0, 100.0, 111.0)
        )
        binanceHandler = { _, _, _ -> candles }

        val sigAlpha = insertCryptoSignal("n-alpha", "Alpha Desk", "BTCUSDT", 100.0, "[]", 90.0, "[110.0]", startIso)
        val sigBeta = insertCryptoSignal("n-beta", "Beta Desk", "BTCUSDT", 100.0, "[]", 90.0, "[110.0]", startIso)
        val sigGamma = insertCryptoSignal("n-gamma", "Gamma Desk", "BTCUSDT", 100.0, "[]", 90.0, "[110.0]", startIso)
        verificationService.processSignal(sigAlpha, runType = "manual")
        verificationService.processSignal(sigBeta, runType = "manual")
        verificationService.processSignal(sigGamma, runType = "manual")

        val grp = repository.createChannelGroup(
            name = "Alpha+Beta Squad",
            description = "Selected desks",
            channels = listOf("Alpha Desk", "Beta Desk")
        )

        val repoFiltered: List<com.example.data.repository.EnrichedSignal> =
            repository.getSignals(groupId = grp.id, notificationFilter = "primary")
        assertEquals(2, repoFiltered.size)
        assertEquals(setOf("Alpha Desk", "Beta Desk"), repoFiltered.map { it.row.channel }.toSet())

        // Authenticate LAN HTTP client
        val baseUrl = "http://127.0.0.1:$port"
        val jsonMedia = "application/json; charset=utf-8".toMediaType()
        val pairResp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/auth/pair")
                .header("X-Requested-With", "SignalAnalyzer")
                .post("""{"token":"${authManager.currentBearerToken()}"}""".toRequestBody(jsonMedia))
                .build()
        ).execute()
        val sessionToken = JSONObject(pairResp.body!!.string()).getString("session_token")
        pairResp.close()

        // /api/v1/signals/filters exposes groups array for Signal Management group selector
        val filtersResp = client.newCall(
            Request.Builder().url("$baseUrl/api/v1/signals/filters").header("Authorization", "Bearer $sessionToken").get().build()
        ).execute()
        val filtersJson = JSONObject(filtersResp.body!!.string())
        filtersResp.close()
        val groupsArr = filtersJson.getJSONArray("groups")
        assertEquals(1, groupsArr.length())
        assertEquals("Alpha+Beta Squad", groupsArr.getJSONObject(0).getString("name"))
        assertEquals(2, groupsArr.getJSONObject(0).getInt("member_count"))

        // /api/v1/signals?group_id=... filters to the group's channels
        val sigsResp = client.newCall(
            Request.Builder().url("$baseUrl/api/v1/signals?group_id=${grp.id}").header("Authorization", "Bearer $sessionToken").get().build()
        ).execute()
        val sigsArr = JSONArray(sigsResp.body!!.string())
        sigsResp.close()
        assertEquals(2, sigsArr.length())

        // /api/v1/signals/summary?group_id=... aggregates only the 2 signals inside the group
        val sumResp = client.newCall(
            Request.Builder().url("$baseUrl/api/v1/signals/summary?group_id=${grp.id}").header("Authorization", "Bearer $sessionToken").get().build()
        ).execute()
        val sumJson = JSONObject(sumResp.body!!.string())
        sumResp.close()
        assertEquals(2, sumJson.getInt("total_signals"))
    }
}
