package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.InMemorySecretStore
import com.example.data.local.RawNotificationEntity
import com.example.data.local.SignalEntity
import com.example.data.local.TradeResultEntity
import com.example.data.provider.GoogleSheetsSyncClient
import com.example.data.provider.MarketDataProviders
import com.example.data.repository.EventBus
import com.example.data.repository.SignalIngestionService
import com.example.data.repository.SignalRepository
import com.example.data.repository.VerificationService
import com.example.domain.model.AppEvent
import com.example.domain.model.Candle
import com.example.domain.model.LegResult
import com.example.domain.model.SourceNotificationRow
import com.example.domain.model.TargetLevelPnl
import com.example.domain.model.TradeEvent
import com.example.server.LanAuthManager
import com.example.server.LanDashboardServer
import com.example.util.JsonUtils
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
import org.junit.Assert.assertNotNull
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
class SignalPaginationAndCacheTest {

    private lateinit var db: AppDatabase
    private lateinit var eventBus: EventBus
    private lateinit var repository: SignalRepository
    private lateinit var authManager: LanAuthManager
    private lateinit var server: LanDashboardServer
    private lateinit var client: OkHttpClient
    private var port: Int = 0

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private val stubProviders = object : MarketDataProviders {
        override suspend fun fetchBinanceCandles(symbol: String, interval: String, start: Instant, end: Instant, config: Map<String, Any?>) = emptyList<Candle>()
        override suspend fun fetchTwelveDataCandles(symbol: String, interval: String, start: Instant?, end: Instant?, config: Map<String, Any?>, apiKey: String) = emptyList<Candle>() to 0.0
        override suspend fun authenticateAngelOne(secrets: Map<String, String>, forceRefresh: Boolean) = "jwt" to TimeUtils.utcNowIso()
        override suspend fun searchAngelScrip(jwtToken: String, apiKey: String, exchange: String, searchSymbol: String) = emptyList<JSONObject>()
        override suspend fun fetchAngelCandles(jwtToken: String, apiKey: String, exchange: String, symbolToken: String, interval: String, startIstFormatted: String, endIstFormatted: String) = emptyList<Candle>()
        override suspend fun downloadAngelScripMaster() = JSONArray()
        override suspend fun fetchYahooFinanceCandles(symbol: String, interval: String, start: Instant, end: Instant): List<Candle> {
            val base = when (symbol) {
                "CL=F" -> 81.4
                "BZ=F" -> 85.2
                else -> 97.0
            }
            val t0 = start.plusSeconds(60)
            val t1 = start.plusSeconds(120)
            return listOf(
                Candle("yahoo_finance", symbol, "FUTURES", interval, t0.toString(), base, base + 0.2, base - 0.1, base + 0.1, 100.0),
                Candle("yahoo_finance", symbol, "FUTURES", interval, t1.toString(), base + 0.1, base + 0.6, base, base + 0.55, 120.0)
            )
        }
    }

    @Before
    fun setUp(): Unit = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.initializeDefaults()
        val secretStore = InMemorySecretStore()
        authManager = LanAuthManager(secretStore, maxFailuresPerMinute = 10)
        eventBus = EventBus()
        val ingestion = SignalIngestionService(db, eventBus)
        val verification = VerificationService(db, secretStore, stubProviders, eventBus)
        val syncClient = GoogleSheetsSyncClient(db, secretStore, ingestion, eventBus)
        repository = SignalRepository(ctx, db, secretStore, stubProviders, ingestion, verification, syncClient, eventBus)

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

    private var seedCounter = 0

    private suspend fun seedSignals(count: Int): List<Long> {
        val core = db.coreDao()
        val verificationDao = db.verificationDao()
        val baseTime = Instant.parse("2026-06-01T10:00:00Z")
        val ids = mutableListOf<Long>()
        for (i in 1..count) {
            seedCounter += 1
            val ts = baseTime.minusSeconds(seedCounter * 60L).toString()
            val isReview = i % 15 == 0
            val sym = if (i == count) "UNIQUEGOLD" else if (i % 2 == 0) "XAUUSD" else "BTCUSDT"
            val cat = if (i % 2 == 0) "Forex" else "Crypto"
            val chan = if (i % 2 == 0) "Forex VIP" else "Crypto Alpha"
            val rawId = core.insertRawNotification(
                RawNotificationEntity(
                    receivedAt = ts,
                    notificationTime = ts,
                    sourceApp = "Telegram",
                    channel = chan,
                    category = cat,
                    title = chan,
                    message = "BUY $sym @ 100 SL 90 TP 110 #$seedCounter",
                    notificationId = "seed-$seedCounter",
                    importedAt = ts,
                    isDuplicate = 0
                )
            )
            val sigId = core.insertSignal(
                SignalEntity(
                    rawNotificationId = rawId,
                    symbol = sym,
                    direction = "BUY",
                    entryPrice = 100.0,
                    stopLoss = 90.0,
                    targets = "[110.0, 120.0]",
                    parsingStatus = if (isReview) "needs_review" else "parsed",
                    parsingConfidence = if (isReview) 0.3 else 0.95,
                    manualReviewStatus = if (isReview) "required" else "not_required",
                    verificationStatus = if (isReview) "pending" else "target_hit",
                    signalCategory = cat,
                    updatedAt = ts
                )
            )
            val leg1 = LegResult(
                leg = 1,
                entryPrice = 100.0,
                entered = true,
                entryHitAt = ts,
                outcome = "target_hit",
                exitPrice = 110.0,
                exitTime = ts,
                pointsPnl = 10.0,
                targetsHit = listOf(1),
                moneyPnl = 100.0,
                currency = "USD",
                tp1Pnl = 100.0,
                highestTpPnl = 100.0
            )
            val avgLeg = leg1.copy(leg = 0, legType = "avg")
            val events = listOf(
                TradeEvent("entry", "Entry 1 Hit", 100.0, ts, 1),
                TradeEvent("target", "TP1 Hit", 110.0, ts, 1)
            )
            verificationDao.upsertTradeResult(
                signalId = sigId,
                entryHitAt = if (isReview) null else ts,
                targetHitAt = if (isReview) null else ts,
                stopLossHitAt = null,
                eventsJson = JsonUtils.eventsToJson(events),
                result = if (isReview) "pending" else "target_hit",
                detail = if (isReview) "Pending" else "TP1 Hit",
                pnlAmount = if (isReview) 0.0 else 100.0,
                pnlCurrency = "USD",
                tradesCount = if (isReview) 0 else 1,
                legsJson = JsonUtils.legsToJson(listOf(leg1), avgLeg),
                maxTpHit = if (isReview) 0 else 1,
                allTargetsHit = 0,
                closedBySlAfterTp = 0,
                tp1PnlAmount = if (isReview) 0.0 else 100.0,
                tp2PnlAmount = 0.0,
                tp3PnlAmount = 0.0,
                highestTpPnlAmount = if (isReview) 0.0 else 100.0,
                slPnlAmount = 0.0,
                tpLevelsJson = JsonUtils.tpLevelsToJson(
                    listOf(
                        TargetLevelPnl(index = 1, targetPrice = 110.0, pointsPnl = 10.0, moneyPnl = 100.0, hit = !isReview, hitAt = if (isReview) null else ts),
                        TargetLevelPnl(index = 2, targetPrice = 120.0, pointsPnl = 20.0, moneyPnl = 200.0, hit = false, hitAt = null)
                    )
                ),
                updatedAt = ts
            )
            ids += sigId
        }
        eventBus.bumpMutationVersion()
        return ids
    }

    @Test
    fun `getSignalsPage paginates 120 signals in slices of 50 with full summary and lean hydration`(): Unit = runBlocking {
        val seededIds = seedSignals(120)

        val p1 = repository.getSignalsPage(offset = 0, limit = 50, includeSummary = true, leanListMode = true)
        assertEquals(50, p1.items.size)
        assertEquals(120, p1.totalCount)
        assertTrue(p1.hasMore)
        assertEquals(8, p1.needsReviewCount) // 120 / 15 == 8
        assertNotNull(p1.summary)
        assertEquals(120, p1.summary!!.totalSignals)

        // Lean mode skips events parsing while preserving legs and averageLeg
        val firstLean = p1.items.first()
        assertTrue(firstLean.events.isEmpty())
        assertEquals(1, firstLean.legs.size)
        assertNotNull(firstLean.averageLeg)

        // Full detail hydration restores events
        val fullDetail = repository.getSignalEnriched(firstLean.row.id)
        assertNotNull(fullDetail)
        assertEquals(2, fullDetail!!.events.size)
        assertEquals("Entry 1 Hit", fullDetail.events[0].label)

        // Page 2 & Page 3 slices
        val p2 = repository.getSignalsPage(offset = 50, limit = 50, includeSummary = false, leanListMode = true)
        assertEquals(50, p2.items.size)
        assertTrue(p2.hasMore)
        assertEquals(null, p2.summary)

        val p3 = repository.getSignalsPage(offset = 100, limit = 50, includeSummary = false, leanListMode = true)
        assertEquals(20, p3.items.size)
        assertFalse(p3.hasMore)

        val allPagedIds = (p1.items + p2.items + p3.items).map { it.row.id }.toSet()
        assertEquals(seededIds.toSet(), allPagedIds)

        // Search finds signal #120 even though it's beyond page 1
        val searchPage = repository.getSignalsPage(offset = 0, limit = 50, searchQuery = "UNIQUEGOLD", includeSummary = true)
        assertEquals(1, searchPage.totalCount)
        assertEquals(1, searchPage.items.size)
        assertEquals("UNIQUEGOLD", searchPage.items[0].row.symbol)
        assertFalse(searchPage.hasMore)
    }

    @Test
    fun `repository caches invalidate immediately when EventBus emits mutation`(): Unit = runBlocking {
        seedSignals(5)
        val initialPage = repository.getSignalsPage(offset = 0, limit = 50)
        assertEquals(5, initialPage.totalCount)

        // Seed 2 more signals directly + emit EventBus mutation
        val vBefore = eventBus.mutationVersion
        seedSignals(2)
        eventBus.emit(AppEvent("signal.changed", null, "updated", null, TimeUtils.utcNowIso()))
        assertTrue(eventBus.mutationVersion > vBefore)

        val updatedPage = repository.getSignalsPage(offset = 0, limit = 50)
        assertEquals(7, updatedPage.totalCount)

        // Settings cache invalidates on saveSettings
        repository.saveSettings(mapOf("verification_initial_wait_minutes" to "25"))
        assertEquals("25", repository.getSettings()["verification_initial_wait_minutes"])
    }

    @Test
    fun `LAN API GET signals page returns combined items summary filters and hydrates full events on detail endpoint`(): Unit = runBlocking {
        seedSignals(65)
        val baseUrl = "http://127.0.0.1:$port"

        // Pair session token
        val pairBody = JSONObject().put("token", authManager.currentBearerToken()).toString().toRequestBody(jsonMedia)
        val pairResp = client.newCall(Request.Builder().url("$baseUrl/api/v1/auth/pair").post(pairBody).build()).execute()
        assertEquals(200, pairResp.code)
        val sessionToken = JSONObject(pairResp.body!!.string()).getString("session_token")
        pairResp.close()

        // Request Page 1 with summary + filters + lean=1
        val p1Resp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/signals/page?offset=0&limit=50&include_summary=1&include_filters=1&lean=1")
                .header("Authorization", "Bearer $sessionToken")
                .get()
                .build()
        ).execute()
        assertEquals(200, p1Resp.code)
        val p1Json = JSONObject(p1Resp.body!!.string())
        p1Resp.close()

        assertEquals(65, p1Json.getInt("total_count"))
        assertEquals(50, p1Json.getJSONArray("items").length())
        assertTrue(p1Json.getBoolean("has_more"))
        assertEquals(50, p1Json.getInt("next_offset"))
        assertEquals(4, p1Json.getInt("needs_review_count"))
        assertEquals(65, p1Json.getJSONObject("summary").getInt("total_signals"))
        assertTrue(p1Json.getJSONObject("filters").getJSONArray("categories").length() > 0)
        assertTrue(p1Json.getJSONObject("filters").getJSONArray("channels").length() >= 2)

        val firstItem = p1Json.getJSONArray("items").getJSONObject(0)
        assertTrue(firstItem.optBoolean("is_lean", false))
        assertEquals(0, firstItem.getJSONArray("events").length())
        val firstTpLevels = firstItem.getJSONArray("tp_levels")
        assertEquals(2, firstTpLevels.length())
        assertEquals("TP1", firstTpLevels.getJSONObject(0).getString("label"))
        assertEquals(1, firstTpLevels.getJSONObject(0).getInt("level"))
        assertEquals(100.0, firstTpLevels.getJSONObject(0).getDouble("money_pnl"), 0.01)
        val firstId = firstItem.getLong("id")

        // Hydrate full detail on GET /api/v1/signals/{id}
        val detailResp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/signals/$firstId")
                .header("Authorization", "Bearer $sessionToken")
                .get()
                .build()
        ).execute()
        assertEquals(200, detailResp.code)
        val detailJson = JSONObject(detailResp.body!!.string())
        detailResp.close()

        assertFalse(detailJson.optBoolean("is_lean", false))
        assertEquals(2, detailJson.getJSONArray("events").length())

        // Page 2 without summary/filters
        val p2Resp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/signals/page?offset=50&limit=50&include_summary=0&include_filters=0&lean=1")
                .header("Authorization", "Bearer $sessionToken")
                .get()
                .build()
        ).execute()
        assertEquals(200, p2Resp.code)
        val p2Json = JSONObject(p2Resp.body!!.string())
        p2Resp.close()

        assertEquals(15, p2Json.getJSONArray("items").length())
        assertFalse(p2Json.getBoolean("has_more"))
        assertTrue(p2Json.isNull("summary"))
        assertTrue(p2Json.isNull("filters"))
    }

    @Test
    fun `category filter uses true SQL pagination with exact SQL summary parity`(): Unit = runBlocking {
        seedSignals(120) // 60 Forex, 60 Crypto

        val forexP1 = repository.getSignalsPage(category = "Forex", offset = 0, limit = 50, includeSummary = true, leanListMode = true)
        assertEquals(50, forexP1.items.size)
        assertEquals(60, forexP1.totalCount)
        assertTrue(forexP1.hasMore)
        assertTrue(forexP1.items.all { it.row.category == "Forex" })

        val forexP2 = repository.getSignalsPage(category = "Forex", offset = 50, limit = 50, includeSummary = false, leanListMode = true)
        assertEquals(10, forexP2.items.size)
        assertEquals(60, forexP2.totalCount)
        assertFalse(forexP2.hasMore)
        assertEquals(60, (forexP1.items + forexP2.items).map { it.row.id }.toSet().size)

        // Verify SQL aggregate summary matches Kotlin rollup exactly
        val fullForex = repository.getSignals(category = "Forex", limit = 5000, leanListMode = true)
        val kotlinSummary = repository.computeFilteredPnlSummary(fullForex, basis = "tp1", entryMode = "combined", executionMode = "standard")
        val sqlSummary = forexP1.summary!!
        assertEquals(kotlinSummary.totalSignals, sqlSummary.totalSignals)
        assertEquals(kotlinSummary.tp1Hits, sqlSummary.tp1Hits)
        assertEquals(kotlinSummary.slOnlyHits, sqlSummary.slOnlyHits)
        assertEquals(kotlinSummary.winRate, sqlSummary.winRate, 0.01)
        assertEquals(kotlinSummary.pnlUsd, sqlSummary.pnlUsd, 0.01)
        assertEquals(kotlinSummary.pnlInr, sqlSummary.pnlInr, 0.01)
    }

    @Test
    fun `inbox channels messages lean parse detail and async verify respond cleanly`(): Unit = runBlocking {
        val ids = seedSignals(30) // 15 Forex, 15 Crypto
        val baseUrl = "http://127.0.0.1:$port"

        val pairBody = JSONObject().put("token", authManager.currentBearerToken()).toString().toRequestBody(jsonMedia)
        val pairResp = client.newCall(Request.Builder().url("$baseUrl/api/v1/auth/pair").post(pairBody).build()).execute()
        assertEquals(200, pairResp.code)
        val sessionToken = JSONObject(pairResp.body!!.string()).getString("session_token")
        pairResp.close()

        // 1. Inbox channels (full list + category counts)
        val chResp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/inbox/channels")
                .header("Authorization", "Bearer $sessionToken")
                .get()
                .build()
        ).execute()
        assertEquals(200, chResp.code)
        val chJson = JSONObject(chResp.body!!.string())
        chResp.close()
        assertEquals(2, chJson.getJSONArray("channels").length())
        val catArr = chJson.getJSONArray("categories")
        assertTrue(catArr.length() >= 2)
        val catCounts = (0 until catArr.length()).associate { i ->
            val o = catArr.getJSONObject(i)
            o.getString("name") to o.getInt("value")
        }
        assertEquals(15, catCounts["Forex"])
        assertEquals(15, catCounts["Crypto"])

        // 2. Inbox messages for Forex VIP (single-pass count query)
        val msgResp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/inbox/messages?channel=Forex+VIP&category=Forex&limit=10")
                .header("Authorization", "Bearer $sessionToken")
                .get()
                .build()
        ).execute()
        assertEquals(200, msgResp.code)
        val msgJson = JSONObject(msgResp.body!!.string())
        msgResp.close()
        assertEquals(15, msgJson.getInt("total_count"))
        assertEquals(10, msgJson.getJSONArray("messages").length())
        assertTrue(msgJson.getBoolean("has_more"))
        assertTrue(msgJson.getInt("parsed_count") > 0)

        // 3. Lean parse-detail for Quick Review
        val targetId = ids.first()
        val detailResp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/signals/$targetId/parse-detail?lean=1")
                .header("Authorization", "Bearer $sessionToken")
                .get()
                .build()
        ).execute()
        assertEquals(200, detailResp.code)
        val detailJson = JSONObject(detailResp.body!!.string())
        detailResp.close()
        assertEquals(targetId, detailJson.getJSONObject("signal").getLong("id"))
        assertTrue(detailJson.getJSONObject("signal").optBoolean("is_lean", false))

        // 4. Async verify responds immediately with queued status
        val verifyResp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/signals/$targetId/verify?async=1")
                .header("Authorization", "Bearer $sessionToken")
                .post("{}".toRequestBody(jsonMedia))
                .build()
        ).execute()
        assertEquals(200, verifyResp.code)
        val verifyJson = JSONObject(verifyResp.body!!.string())
        verifyResp.close()
        assertEquals("queued", verifyJson.getString("status"))
        assertTrue(verifyJson.getBoolean("async"))

        // 5. Background API health & schedule events must not bust Inbox caches
        val inboxVerBefore = eventBus.inboxVersion
        eventBus.emit(AppEvent("api.health.changed", null, "rate_limited", "403", TimeUtils.utcNowIso()))
        eventBus.emit(AppEvent("schedule.changed", null, "scheduled", null, TimeUtils.utcNowIso()))
        eventBus.emit(AppEvent("market.cache.changed", null, "cached", "XAUUSD", TimeUtils.utcNowIso()))
        assertEquals(inboxVerBefore, eventBus.inboxVersion)
        eventBus.emit(AppEvent("signal.changed", targetId, "updated", null, TimeUtils.utcNowIso()))
        assertTrue(eventBus.inboxVersion > inboxVerBefore)
    }

    @Test
    fun `USOIL card can switch between crude oil feeds while keeping default USOIL untouched`(): Unit = runBlocking {
        val core = db.coreDao()
        val sigTime = Instant.now().minusSeconds(600).truncatedTo(java.time.temporal.ChronoUnit.MINUTES).toString()
        val rawId = core.insertRawNotification(
            RawNotificationEntity(
                receivedAt = sigTime,
                notificationTime = sigTime,
                sourceApp = "Telegram",
                channel = "XAU SIGNALS MASTER",
                category = "Forex",
                title = "XAU SIGNALS MASTER",
                message = "#USOIL BUY NOW 81.400\nTP1 81.900\nSL 80.900",
                notificationId = "oil-test-1",
                importedAt = sigTime,
                isDuplicate = 0
            )
        )
        val sigId = core.insertSignal(
            SignalEntity(
                rawNotificationId = rawId,
                symbol = "USOIL",
                direction = "BUY",
                entryPrice = 81.4,
                stopLoss = 80.9,
                targets = "[81.9]",
                parsingStatus = "parsed",
                parsingConfidence = 0.95,
                manualReviewStatus = "not_required",
                verificationStatus = "pending",
                signalCategory = "Forex",
                updatedAt = sigTime
            )
        )
        // Default USOIL routing remains completely untouched
        val initialRow = core.getSignalJoinedById(sigId)!!
        assertEquals("twelve_data" to "USOIL", repository.verificationService.resolveSignalProvider(initialRow))

        val baseUrl = "http://127.0.0.1:$port"
        val pairBody = JSONObject().put("token", authManager.currentBearerToken()).toString().toRequestBody(jsonMedia)
        val pairResp = client.newCall(Request.Builder().url("$baseUrl/api/v1/auth/pair").post(pairBody).build()).execute()
        val sessionToken = JSONObject(pairResp.body!!.string()).getString("session_token")
        pairResp.close()

        // Switch to WTI Crude Futures (CL=F) via LAN API
        val switchBody = JSONObject().put("oil_feed", "OIL_CL=F").put("reverify", true).toString().toRequestBody(jsonMedia)
        val switchResp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/signals/$sigId/oil-feed")
                .header("Authorization", "Bearer $sessionToken")
                .post(switchBody)
                .build()
        ).execute()
        assertEquals(200, switchResp.code)
        val switchJson = JSONObject(switchResp.body!!.string())
        switchResp.close()
        assertEquals("OIL_CL=F", switchJson.getString("oil_feed"))
        assertEquals("OIL_CL=F", switchJson.getJSONObject("signal").getString("resolved_contract_symbol"))
        assertEquals("OIL_CL=F", switchJson.getJSONObject("chart").getString("resolved_symbol"))
        assertEquals(2, switchJson.getJSONObject("chart").getJSONArray("candles").length())
        assertEquals("target_hit", switchJson.getJSONObject("signal").getString("verification_status"))

        // Switch to Brent Crude Futures (BZ=F) and verify isolated cache
        val brentBody = JSONObject().put("oil_feed", "OIL_BZ=F").put("reverify", true).toString().toRequestBody(jsonMedia)
        val brentResp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/signals/$sigId/oil-feed")
                .header("Authorization", "Bearer $sessionToken")
                .post(brentBody)
                .build()
        ).execute()
        assertEquals(200, brentResp.code)
        val brentJson = JSONObject(brentResp.body!!.string())
        brentResp.close()
        assertEquals("OIL_BZ=F", brentJson.getJSONObject("chart").getString("resolved_symbol"))
        assertEquals(85.2, brentJson.getJSONObject("chart").getJSONArray("candles").getJSONObject(0).getDouble("open"), 0.01)

        // Reset back to Default Auto USOIL
        val resetBody = JSONObject().put("oil_feed", "").put("reverify", false).toString().toRequestBody(jsonMedia)
        val resetResp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/signals/$sigId/oil-feed")
                .header("Authorization", "Bearer $sessionToken")
                .post(resetBody)
                .build()
        ).execute()
        assertEquals(200, resetResp.code)
        resetResp.close()
        val resetRow = core.getSignalJoinedById(sigId)!!
        assertEquals("twelve_data" to "USOIL", repository.verificationService.resolveSignalProvider(resetRow))

        // Set WTI Crude Futures (OIL_CL=F) as default for future oil signals
        val setDefBody = JSONObject()
            .put("oil_feed", "OIL_CL=F")
            .put("reverify", false)
            .put("set_as_default", true)
            .toString()
            .toRequestBody(jsonMedia)
        val setDefResp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/signals/$sigId/oil-feed")
                .header("Authorization", "Bearer $sessionToken")
                .post(setDefBody)
                .build()
        ).execute()
        assertEquals(200, setDefResp.code)
        val setDefJson = JSONObject(setDefResp.body!!.string())
        setDefResp.close()
        assertEquals("OIL_CL=F", setDefJson.getString("default_oil_feed"))

        // Signals page exposes the saved default_oil_feed
        val pageResp = client.newCall(
            Request.Builder()
                .url("$baseUrl/api/v1/signals/page?limit=10")
                .header("Authorization", "Bearer $sessionToken")
                .get()
                .build()
        ).execute()
        assertEquals(200, pageResp.code)
        val pageJson = JSONObject(pageResp.body!!.string())
        pageResp.close()
        assertEquals("OIL_CL=F", pageJson.getString("default_oil_feed"))

        // Newly ingested future USOIL signal automatically inherits OIL_CL=F
        val futureTime = Instant.now().minusSeconds(120).truncatedTo(java.time.temporal.ChronoUnit.MINUTES).toString()
        val (futureSigId, _) = repository.ingestionService.ingest(
            SourceNotificationRow(
                receivedAt = futureTime,
                notificationTime = futureTime,
                sourceApp = "Telegram",
                channel = "XAU SIGNALS MASTER",
                category = "Forex",
                title = "XAU SIGNALS MASTER",
                message = "#USOIL BUY NOW 81.500\nTP1 82.000\nSL 81.000",
                notificationId = "oil-future-1"
            )
        )
        assertNotNull(futureSigId)
        val futureRow = core.getSignalJoinedById(futureSigId!!)!!
        assertEquals("OIL_CL=F", futureRow.resolvedContractSymbol)
        assertEquals("twelve_data" to "OIL_CL=F", repository.verificationService.resolveSignalProvider(futureRow))

        // Clearing default back to Auto USOIL makes subsequent future signals use default USOIL again
        repository.setDefaultOilFeed("")
        val futureTime2 = Instant.now().minusSeconds(60).truncatedTo(java.time.temporal.ChronoUnit.MINUTES).toString()
        val (autoSigId, _) = repository.ingestionService.ingest(
            SourceNotificationRow(
                receivedAt = futureTime2,
                notificationTime = futureTime2,
                sourceApp = "Telegram",
                channel = "XAU SIGNALS MASTER",
                category = "Forex",
                title = "XAU SIGNALS MASTER",
                message = "#USOIL BUY NOW 81.600\nTP1 82.100\nSL 81.100",
                notificationId = "oil-future-2"
            )
        )
        assertNotNull(autoSigId)
        val autoRow = core.getSignalJoinedById(autoSigId!!)!!
        assertTrue(autoRow.resolvedContractSymbol.isNullOrBlank())
        assertEquals("twelve_data" to "USOIL", repository.verificationService.resolveSignalProvider(autoRow))
    }
}
