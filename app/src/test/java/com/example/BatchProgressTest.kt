package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.InMemorySecretStore
import com.example.data.provider.GoogleSheetsSyncClient
import com.example.data.provider.MarketDataProviders
import com.example.data.repository.EventBus
import com.example.data.repository.ProviderFailoverManager
import com.example.data.repository.ProviderRateLimiter
import com.example.data.repository.SignalIngestionService
import com.example.data.repository.SignalRepository
import com.example.data.repository.VerificationService
import com.example.domain.model.AppEvent
import com.example.domain.model.Candle
import com.example.domain.model.SourceNotificationRow
import com.example.server.LanAuthManager
import com.example.server.LanDashboardServer
import com.example.util.TimeUtils
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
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
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BatchProgressTest {

    private lateinit var db: AppDatabase
    private lateinit var secretStore: InMemorySecretStore
    private lateinit var eventBus: EventBus
    private lateinit var ingestion: SignalIngestionService
    private lateinit var verification: VerificationService
    private lateinit var repository: SignalRepository

    private val fakeProviders = object : MarketDataProviders {
        override suspend fun fetchBinanceCandles(
            symbol: String,
            interval: String,
            start: Instant,
            end: Instant,
            config: Map<String, Any?>
        ): List<Candle> {
            val t0 = TimeUtils.truncateToMinute(start)
            return listOf(
                Candle("binance", symbol, "USD-M", "1m", t0.toString(), 100.0, 102.0, 99.0, 101.0, 100.0),
                Candle("binance", symbol, "USD-M", "1m", t0.plusSeconds(60).toString(), 101.0, 112.0, 100.5, 111.0, 100.0)
            )
        }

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

    private suspend fun seedCryptoSignals(count: Int): List<Long> {
        val syms = listOf("BTCUSDT", "ETHUSDT", "SOLUSDT")
        val ids = mutableListOf<Long>()
        val base = TimeUtils.truncateToMinute(Instant.now().minus(Duration.ofHours(2)))
        repeat(count) { idx ->
            val sym = syms[idx % syms.size]
            val ts = base.plusSeconds(idx * 60L).toString()
            val msg = "$sym LONG\nENTRY 100\nSL 90\nTP1 110"
            val (sigId, _) = ingestion.ingest(
                SourceNotificationRow(
                    receivedAt = ts,
                    notificationTime = ts,
                    channel = "Progress Channel",
                    category = "Crypto",
                    message = msg,
                    notificationId = "prog-${idx + 1}-${System.nanoTime()}"
                )
            )
            ids += sigId!!
        }
        return ids
    }

    @Test
    fun `processSignalsBatch and reparseSignalsBatch emit incremental 1_N 2_N 3_N progress events`(): Unit = runBlocking {
        val ids = seedCryptoSignals(3)

        val collected = CopyOnWriteArrayList<AppEvent>()
        val job = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            eventBus.events.collect { ev ->
                if (ev.type == "batch.progress") collected += ev
            }
        }

        try {
            val callbackSteps = mutableListOf<String>()
            verification.processSignalsBatch(
                signalIds = ids,
                runType = "manual",
                jobId = "proc-job-1",
                emitProgress = true
            ) { completed, total, phase, _, _ ->
                if (phase == "evaluating") callbackSteps += "$completed/$total"
            }
            assertEquals(listOf("1/3", "2/3", "3/3"), callbackSteps)
            kotlinx.coroutines.delay(50)

            val procPayloads = collected
                .mapNotNull { it.detail?.let { raw -> JSONObject(raw) } }
                .filter { it.optString("job_id") == "proc-job-1" }
            assertTrue("Expected 1/3 active event in $procPayloads", procPayloads.any { it.optBoolean("active") && it.optInt("completed") == 1 && it.optInt("total") == 3 })
            assertTrue("Expected 2/3 active event in $procPayloads", procPayloads.any { it.optBoolean("active") && it.optInt("completed") == 2 && it.optInt("total") == 3 })
            assertTrue("Expected 3/3 active event in $procPayloads", procPayloads.any { it.optBoolean("active") && it.optInt("completed") == 3 && it.optInt("total") == 3 })
            assertFalse(eventBus.batchProgress.value.active)
            assertEquals(3, eventBus.batchProgress.value.completed)
            assertEquals("done", eventBus.batchProgress.value.phase)

            val repSteps = mutableListOf<String>()
            repository.reparseSignalsBatch(
                signalIds = ids,
                runType = "batch_reparse",
                jobId = "rep-job-1",
                emitProgress = true
            ) { completed, total, _, _ ->
                repSteps += "$completed/$total"
            }
            assertEquals(listOf("1/3", "2/3", "3/3"), repSteps)
            kotlinx.coroutines.delay(50)

            val repPayloads = collected
                .mapNotNull { it.detail?.let { raw -> JSONObject(raw) } }
                .filter { it.optString("job_id") == "rep-job-1" }
            assertTrue("Expected 1/3 reparse event in $repPayloads", repPayloads.any { it.optBoolean("active") && it.optInt("completed") == 1 && it.optInt("total") == 3 })
            assertTrue("Expected 2/3 reparse event in $repPayloads", repPayloads.any { it.optBoolean("active") && it.optInt("completed") == 2 && it.optInt("total") == 3 })
            assertTrue("Expected 3/3 reparse event in $repPayloads", repPayloads.any { it.optBoolean("active") && it.optInt("completed") == 3 && it.optInt("total") == 3 })
            assertFalse(eventBus.batchProgress.value.active)
            assertEquals("reparse", eventBus.batchProgress.value.action)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun `LAN server streams batch_progress over WebSocket and serves batch-status JSON`(): Unit = runBlocking {
        val ids = seedCryptoSignals(3)
        val authManager = LanAuthManager(secretStore, maxFailuresPerMinute = 5)
        val server = LanDashboardServer(repository = repository, authManager = authManager, assetLoader = { null })
        server.start("127.0.0.1", 0)
        val client = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
        val jsonMedia = "application/json; charset=utf-8".toMediaType()

        try {
            val port = server.actualPort()
            val baseUrl = "http://127.0.0.1:$port"
            val pairResp = client.newCall(
                Request.Builder()
                    .url("$baseUrl/api/v1/auth/pair")
                    .header("X-Requested-With", "SignalAnalyzer")
                    .post("""{"token":"${authManager.currentBearerToken()}"}""".toRequestBody(jsonMedia))
                    .build()
            ).execute()
            val session = JSONObject(pairResp.body!!.string()).getString("session_token")
            pairResp.close()

            val authOkLatch = CountDownLatch(1)
            val doneLatch = CountDownLatch(1)
            val wsProgressCounts = CopyOnWriteArrayList<String>()
            val ws = client.newWebSocket(
                Request.Builder().url("ws://127.0.0.1:$port/ws/events").build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send(JSONObject(mapOf("type" to "auth", "token" to session)).toString())
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val msg = JSONObject(text)
                        when (msg.optString("type")) {
                            "auth_ok" -> authOkLatch.countDown()
                            "batch.progress" -> {
                                val det = JSONObject(msg.optString("detail", "{}"))
                                if (det.optString("job_id") == "lan-job-500") {
                                    wsProgressCounts += "${det.optInt("completed")}/${det.optInt("total")}:${det.optString("phase")}"
                                    if (!det.optBoolean("active") && det.optString("phase") == "done") {
                                        doneLatch.countDown()
                                    }
                                }
                            }
                        }
                    }
                }
            )
            assertTrue(authOkLatch.await(5, TimeUnit.SECONDS))

            val procResp = client.newCall(
                Request.Builder()
                    .url("$baseUrl/api/v1/signals/process")
                    .header("Authorization", "Bearer $session")
                    .header("X-Requested-With", "SignalAnalyzer")
                    .post(
                        JSONObject().apply {
                            put("signal_ids", JSONArray(ids))
                            put("job_id", "lan-job-500")
                        }.toString().toRequestBody(jsonMedia)
                    )
                    .build()
            ).execute()
            assertEquals(200, procResp.code)
            procResp.close()

            assertTrue("Expected final batch.progress WS event", doneLatch.await(5, TimeUnit.SECONDS))
            assertTrue("Expected 1/3 evaluating event in $wsProgressCounts", "1/3:evaluating" in wsProgressCounts)
            assertTrue("Expected 2/3 evaluating event in $wsProgressCounts", "2/3:evaluating" in wsProgressCounts)
            assertTrue("Expected 3/3 evaluating event in $wsProgressCounts", "3/3:evaluating" in wsProgressCounts)

            val stResp = client.newCall(
                Request.Builder()
                    .url("$baseUrl/api/v1/signals/batch-status")
                    .header("Authorization", "Bearer $session")
                    .get()
                    .build()
            ).execute()
            assertEquals(200, stResp.code)
            val stObj = JSONObject(stResp.body!!.string())
            stResp.close()
            assertEquals("lan-job-500", stObj.getString("job_id"))
            assertFalse(stObj.getBoolean("active"))
            assertEquals(3, stObj.getInt("completed"))
            assertEquals(3, stObj.getInt("total"))
            assertEquals("done", stObj.getString("phase"))

            ws.close(1000, "done")
        } finally {
            server.stop()
        }
    }
}
