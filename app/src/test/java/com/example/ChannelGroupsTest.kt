package com.example

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.InMemorySecretStore
import com.example.data.local.RawNotificationEntity
import com.example.data.local.SignalEntity
import com.example.data.provider.GoogleSheetsSyncClient
import com.example.data.provider.MarketDataProviders
import com.example.data.repository.EventBus
import com.example.data.repository.SignalIngestionService
import com.example.data.repository.SignalRepository
import com.example.data.repository.VerificationService
import com.example.domain.model.Candle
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChannelGroupsTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var secretStore: InMemorySecretStore
    private lateinit var repository: SignalRepository

    private val stubProviders = object : MarketDataProviders {
        override suspend fun fetchBinanceCandles(symbol: String, interval: String, start: Instant, end: Instant, config: Map<String, Any?>) = emptyList<Candle>()
        override suspend fun fetchTwelveDataCandles(symbol: String, interval: String, start: Instant?, end: Instant?, config: Map<String, Any?>, apiKey: String) = emptyList<Candle>() to 0.0
        override suspend fun authenticateAngelOne(secrets: Map<String, String>, forceRefresh: Boolean) = "jwt" to TimeUtils.utcNowIso()
        override suspend fun searchAngelScrip(jwtToken: String, apiKey: String, exchange: String, searchSymbol: String) = emptyList<JSONObject>()
        override suspend fun fetchAngelCandles(jwtToken: String, apiKey: String, exchange: String, symbolToken: String, interval: String, startIstFormatted: String, endIstFormatted: String) = emptyList<Candle>()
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
        val eventBus = EventBus()
        val ingestion = SignalIngestionService(db, eventBus)
        val verification = VerificationService(db, secretStore, stubProviders, eventBus)
        val syncClient = GoogleSheetsSyncClient(db, secretStore, ingestion, eventBus)
        repository = SignalRepository(context, db, secretStore, stubProviders, ingestion, verification, syncClient, eventBus)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun insertSampleSignal(
        notifId: String,
        channel: String,
        category: String,
        symbol: String,
        timeIso: String,
        vStatus: String,
        pnlCurrency: String,
        tp1Pnl: Double = 0.0,
        tp2Pnl: Double = 0.0,
        slPnl: Double = 0.0,
        maxTpHit: Int = 0,
        tradesCount: Int = 1
    ): Long {
        val core = db.coreDao()
        val ver = db.verificationDao()
        val rawId = core.insertRawNotification(
            RawNotificationEntity(
                receivedAt = timeIso,
                notificationTime = timeIso,
                sourceApp = "Telegram",
                packageName = "org.telegram.messenger",
                channel = channel,
                category = category,
                title = channel,
                message = "BUY $symbol",
                notificationId = notifId,
                importedAt = timeIso
            )
        )
        val signalId = core.insertSignal(
            SignalEntity(
                rawNotificationId = rawId,
                symbol = symbol,
                direction = "BUY",
                entryPrice = 100.0,
                stopLoss = 90.0,
                targets = "[110.0, 120.0]",
                parsingStatus = "parsed",
                parsingConfidence = 0.95,
                manualReviewStatus = "not_required",
                verificationStatus = vStatus,
                finalResult = if (vStatus in setOf("target_hit", "stop_loss_hit", "entry_not_hit")) vStatus else null,
                updatedAt = timeIso
            )
        )
        if (vStatus != "pending") {
            val activePnl = when (vStatus) {
                "target_hit" -> tp1Pnl
                "stop_loss_hit" -> slPnl
                else -> 0.0
            }
            ver.upsertTradeResult(
                signalId = signalId,
                entryHitAt = timeIso,
                targetHitAt = if (vStatus == "target_hit") timeIso else null,
                stopLossHitAt = if (vStatus == "stop_loss_hit") timeIso else null,
                eventsJson = "[]",
                result = vStatus,
                detail = "test",
                pnlAmount = activePnl,
                pnlCurrency = pnlCurrency,
                tradesCount = tradesCount,
                legsJson = "[]",
                maxTpHit = maxTpHit,
                allTargetsHit = if (maxTpHit >= 2) 1 else 0,
                closedBySlAfterTp = 0,
                tp1PnlAmount = tp1Pnl,
                tp2PnlAmount = tp2Pnl,
                tp3PnlAmount = tp2Pnl,
                highestTpPnlAmount = maxOf(tp1Pnl, tp2Pnl),
                slPnlAmount = slPnl,
                tpLevelsJson = "[]",
                updatedAt = timeIso
            )
        }
        return signalId
    }

    @Test
    fun `MIGRATION_5_6 creates channel group tables indices and cascades safely`() {
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(null) // in-memory SQLite
                .callback(object : SupportSQLiteOpenHelper.Callback(5) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS raw_notifications (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, channel TEXT)")
                        db.execSQL("INSERT INTO raw_notifications(channel) VALUES ('Nifty Alpha')")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                })
                .build()
        )
        val sqlite = helper.writableDatabase
        AppDatabase.MIGRATION_5_6.migrate(sqlite)

        sqlite.execSQL("PRAGMA foreign_keys = ON")
        sqlite.execSQL(
            "INSERT INTO channel_groups(id, name, description, created_at, updated_at) " +
                "VALUES (1, 'VIP Nifty', 'Top index channels', '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z')"
        )
        sqlite.execSQL(
            "INSERT INTO channel_group_members(group_id, channel_name, added_at) " +
                "VALUES (1, 'Nifty Alpha', '2026-12-01T00:00:00Z')"
        )

        // Delete group -> member cascades cleanly, raw_notifications remains intact
        sqlite.execSQL("DELETE FROM channel_groups WHERE id = 1")

        val memCursor = sqlite.query("SELECT COUNT(*) FROM channel_group_members")
        assertTrue(memCursor.moveToFirst())
        assertEquals(0, memCursor.getInt(0))
        memCursor.close()

        val rawCursor = sqlite.query("SELECT COUNT(*) FROM raw_notifications WHERE channel = 'Nifty Alpha'")
        assertTrue(rawCursor.moveToFirst())
        assertEquals(1, rawCursor.getInt(0))
        rawCursor.close()

        helper.close()
    }

    @Test
    fun `group CRUD validates uniqueness supports many-to-many membership and preserves signal history`() = runBlocking {
        // Seed signals across two channels (zero groups initially)
        insertSampleSignal("n1", "Nifty Alpha", "Index Options", "NIFTY", "2026-12-03T04:00:00Z", "target_hit", "INR", tp1Pnl = 1500.0, maxTpHit = 1)
        insertSampleSignal("n2", "Crypto Whale", "Crypto", "BTCUSDT", "2026-12-03T05:00:00Z", "stop_loss_hit", "USD", slPnl = -20.0)

        // Create two overlapping groups ("Nifty Alpha" in both!)
        val g1 = repository.createChannelGroup("Core Index", "Index channels", listOf("Nifty Alpha", "BankNifty Desk"))
        val g2 = repository.createChannelGroup("All VIPs", "Mixed desk", listOf("Nifty Alpha", "Crypto Whale"))

        assertEquals("Core Index", g1.name)
        assertEquals(2, g1.memberCount)
        assertEquals(listOf("BankNifty Desk", "Nifty Alpha"), g1.channels)

        // Duplicate name rejected case-insensitively
        try {
            repository.createChannelGroup("core index", "dup")
            fail("Expected IllegalArgumentException on duplicate group name")
        } catch (_: IllegalArgumentException) {}

        // Rename group cleanly
        val renamed = repository.renameChannelGroup(g1.id, "Core Index Desk", "Updated notes")
        assertEquals("Core Index Desk", renamed.name)
        assertEquals("Updated notes", renamed.description)

        // getAvailableChannels merges raw_notifications + group members deduplicated
        val avail = repository.getAvailableChannels()
        assertTrue(avail.contains("Nifty Alpha"))
        assertTrue(avail.contains("BankNifty Desk"))
        assertTrue(avail.contains("Crypto Whale"))

        // Removing a channel from a group does not delete signals
        val afterRemove = repository.removeChannelsFromGroup(g2.id, listOf("nifty alpha"))
        assertEquals(1, afterRemove.memberCount)
        assertEquals(listOf("Crypto Whale"), afterRemove.channels)
        assertEquals(2, repository.getSignals().size)

        // Bulk assign both channels back to both groups without duplicating memberships
        val touched = repository.assignChannelsToGroups(listOf("Nifty Alpha", "Crypto Whale"), listOf(g1.id, g2.id))
        assertEquals(2, touched)
        assertEquals(3, repository.getChannelGroup(g1.id)!!.memberCount)
        assertEquals(2, repository.getChannelGroup(g2.id)!!.memberCount)

        // getSignals filtered by group never duplicates signal rows
        val g1Signals = repository.getSignals(groupId = g1.id)
        assertEquals(2, g1Signals.size)

        // Delete g2 -> signals and g1 stay intact
        assertTrue(repository.deleteChannelGroup(g2.id))
        assertNull(repository.getChannelGroup(g2.id))
        assertEquals(2, repository.getSignals().size)
        assertEquals(3, repository.getChannelGroup(g1.id)!!.memberCount)
    }

    @Test
    fun `grouped P&L computes net P&L win rate profit factor avg return drawdown and verified coverage with filters`() = runBlocking {
        // Chronological trades across Alpha + Beta + Crypto (dates in IST: UTC+05:30)
        // 2026-12-01T04:00:00Z = 2026-12-01 09:30 IST
        insertSampleSignal("s1", "Alpha VIP", "Index Options", "NIFTY", "2026-12-01T04:00:00Z", "target_hit", "INR", tp1Pnl = 2000.0, tp2Pnl = 4000.0, maxTpHit = 2, tradesCount = 1)
        // 2026-12-02T04:00:00Z = 2026-12-02 09:30 IST (equity drops from +2000 to +500 -> drawdown 1500)
        insertSampleSignal("s2", "Alpha VIP", "Index Options", "BANKNIFTY", "2026-12-02T04:00:00Z", "stop_loss_hit", "INR", slPnl = -1500.0, tradesCount = 1)
        // 2026-12-03T04:00:00Z = 2026-12-03 09:30 IST (pending -> excluded from win rate, lowers verified coverage)
        insertSampleSignal("s3", "Beta Scalps", "Index Options", "FINNIFTY", "2026-12-03T04:00:00Z", "pending", "INR", tradesCount = 0)
        // 2026-12-04T04:00:00Z = 2026-12-04 09:30 IST (USD Crypto trade in Beta Scalps as well)
        insertSampleSignal("s4", "Beta Scalps", "Crypto", "ETHUSDT", "2026-12-04T04:00:00Z", "target_hit", "USD", tp1Pnl = 100.0, tp2Pnl = 180.0, maxTpHit = 2, tradesCount = 1)

        val gAll = repository.createChannelGroup("Index + Crypto Team", channels = listOf("Alpha VIP", "Beta Scalps"))
        val gAlpha = repository.createChannelGroup("Alpha Solo", channels = listOf("Alpha VIP"))

        // 1. Unfiltered group P&L (TP1 basis)
        val rows = repository.getChannelGroupAnalytics(pnlBasis = "tp1")
        val allRow = rows.first { it.groupId == gAll.id }
        assertEquals(4, allRow.signalCount)
        assertEquals(3, allRow.verifiedCount) // s1, s2, s4 verified; s3 pending
        assertEquals(75.0, allRow.verifiedCoveragePct, 0.01)
        assertEquals(3, allRow.tradeCount)
        assertEquals(3, allRow.decidedTrades)
        assertEquals(2, allRow.tp1Hits)
        assertEquals(1, allRow.slOnlyHits)
        assertEquals(1, allRow.pendingCount)
        assertEquals(66.7, allRow.winRate, 0.1) // 2 / 3 = 66.7%

        // INR metrics: +2000 - 1500 = +500; PF = 2000/1500 = 1.33; Avg = 500/2 = 250; MaxDD = 1500
        assertEquals(500.0, allRow.pnlInr, 0.01)
        assertEquals(2000.0, allRow.grossProfitInr, 0.01)
        assertEquals(1500.0, allRow.grossLossInr, 0.01)
        assertEquals(1.33, allRow.profitFactorInr!!, 0.01)
        assertEquals(250.0, allRow.avgReturnInr, 0.01)
        assertEquals(1500.0, allRow.maxDrawdownInr, 0.01)

        // USD metrics: +100, no loss -> profitFactorUsd is null (infinite), Avg = 100, MaxDD = 0
        assertEquals(100.0, allRow.pnlUsd, 0.01)
        assertNull(allRow.profitFactorUsd)
        assertEquals(100.0, allRow.avgReturnUsd, 0.01)
        assertEquals(0.0, allRow.maxDrawdownUsd, 0.01)

        // Same Alpha channel belongs to gAlpha simultaneously without affecting gAll
        val alphaRow = rows.first { it.groupId == gAlpha.id }
        assertEquals(2, alphaRow.signalCount)
        assertEquals(100.0, alphaRow.verifiedCoveragePct, 0.01)
        assertEquals(50.0, alphaRow.winRate, 0.01)

        // 2. TP2 P&L basis switches s1 (+4000) & s4 (+180) cleanly
        val tp2All = repository.getChannelGroupAnalytics(groupId = gAll.id, pnlBasis = "tp2").single()
        assertEquals(2500.0, tp2All.pnlInr, 0.01) // 4000 - 1500
        assertEquals(2.67, tp2All.profitFactorInr!!, 0.01)
        assertEquals(180.0, tp2All.pnlUsd, 0.01)

        // 3. Category filter (Index Options only -> excludes Crypto USD signal s4)
        val indexOnly = repository.getChannelGroupAnalytics(groupId = gAll.id, category = "Index Options", pnlBasis = "tp1").single()
        assertEquals(3, indexOnly.signalCount)
        assertEquals(0.0, indexOnly.pnlUsd, 0.01)
        assertEquals(500.0, indexOnly.pnlInr, 0.01)

        // 4. Date + Verification filter ("verified" on 2026-12-01..2026-12-02)
        val dateFiltered = repository.getChannelGroupAnalytics(
            groupId = gAll.id,
            dateFrom = "2026-12-01",
            dateTo = "2026-12-02",
            verificationStatus = "verified",
            pnlBasis = "tp1"
        ).single()
        assertEquals(2, dateFiltered.signalCount)
        assertEquals(100.0, dateFiltered.verifiedCoveragePct, 0.01)
        assertEquals(500.0, dateFiltered.pnlInr, 0.01)
    }

    @Test
    fun `LAN server exposes channel groups CRUD membership and grouped P&L endpoints`() = runBlocking {
        insertSampleSignal("lan1", "LanCh1", "Crypto", "BTCUSDT", "2026-12-04T06:00:00Z", "target_hit", "USD", tp1Pnl = 150.0, maxTpHit = 1)
        insertSampleSignal("lan2", "LanCh2", "Crypto", "ETHUSDT", "2026-12-04T07:00:00Z", "stop_loss_hit", "USD", slPnl = -50.0)

        val authManager = LanAuthManager(secretStore, maxFailuresPerMinute = 5)
        val lanServer = LanDashboardServer(
            repository = repository,
            authManager = authManager,
            assetLoader = { "<html></html>".toByteArray() }
        )
        lanServer.start("127.0.0.1", 0)
        val client = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
        val jsonMedia = "application/json; charset=utf-8".toMediaType()
        try {
            val base = "http://127.0.0.1:${lanServer.actualPort()}"
            val pairResp = client.newCall(
                Request.Builder()
                    .url("$base/api/v1/auth/pair")
                    .header("X-Requested-With", "SignalAnalyzer")
                    .post("""{"token":"${authManager.currentBearerToken()}"}""".toRequestBody(jsonMedia))
                    .build()
            ).execute()
            val sessionToken = JSONObject(pairResp.body!!.string()).getString("session_token")
            pairResp.close()

            // Create group via POST
            val createResp = client.newCall(
                Request.Builder()
                    .url("$base/api/v1/channel-groups")
                    .header("Authorization", "Bearer $sessionToken")
                    .post("""{"name":"Crypto Team","description":"LAN test","channels":["LanCh1"]}""".toRequestBody(jsonMedia))
                    .build()
            ).execute()
            assertEquals(201, createResp.code)
            val created = JSONObject(createResp.body!!.string())
            createResp.close()
            val gid = created.getLong("id")
            assertEquals("Crypto Team", created.getString("name"))
            assertEquals(1, created.getInt("member_count"))

            // Add second member via POST /members
            val addMemResp = client.newCall(
                Request.Builder()
                    .url("$base/api/v1/channel-groups/$gid/members")
                    .header("Authorization", "Bearer $sessionToken")
                    .post("""{"channels":["LanCh2"]}""".toRequestBody(jsonMedia))
                    .build()
            ).execute()
            assertEquals(200, addMemResp.code)
            assertEquals(2, JSONObject(addMemResp.body!!.string()).getInt("member_count"))
            addMemResp.close()

            // Rename via PUT
            val renameResp = client.newCall(
                Request.Builder()
                    .url("$base/api/v1/channel-groups/$gid")
                    .header("Authorization", "Bearer $sessionToken")
                    .put("""{"name":"Crypto Team V2"}""".toRequestBody(jsonMedia))
                    .build()
            ).execute()
            assertEquals(200, renameResp.code)
            assertEquals("Crypto Team V2", JSONObject(renameResp.body!!.string()).getString("name"))
            renameResp.close()

            // Query grouped P&L
            val pnlResp = client.newCall(
                Request.Builder()
                    .url("$base/api/v1/analytics/channel-groups?category=Crypto&pnl_basis=tp1")
                    .header("Authorization", "Bearer $sessionToken")
                    .get()
                    .build()
            ).execute()
            assertEquals(200, pnlResp.code)
            val pnlJson = JSONObject(pnlResp.body!!.string())
            pnlResp.close()
            val grpObj = pnlJson.getJSONArray("groups").getJSONObject(0)
            assertEquals("Crypto Team V2", grpObj.getString("group_name"))
            assertEquals(100.0, grpObj.getDouble("pnl_usd"), 0.01)
            assertEquals(3.0, grpObj.getDouble("profit_factor_usd"), 0.01)
            assertEquals(50.0, grpObj.getDouble("max_drawdown_usd"), 0.01)

            // Verify GET /channel-groups exposes available_channel_items with categories & signal_count
            // and /analytics/channels includes categories & group tags
            insertSampleSignal("lan3", "LanCh1", "Forex", "XAUUSD", "2026-12-04T08:00:00Z", "pending", "USD")
            val listResp = client.newCall(
                Request.Builder()
                    .url("$base/api/v1/channel-groups")
                    .header("Authorization", "Bearer $sessionToken")
                    .get()
                    .build()
            ).execute()
            assertEquals(200, listResp.code)
            val listJson = JSONObject(listResp.body!!.string())
            listResp.close()
            val itemsArr = listJson.getJSONArray("available_channel_items")
            val lanCh1Item = (0 until itemsArr.length()).map { itemsArr.getJSONObject(it) }.first { it.getString("channel") == "LanCh1" }
            assertEquals(2, lanCh1Item.getInt("signal_count"))
            val itemCats = (0 until lanCh1Item.getJSONArray("categories").length()).map { lanCh1Item.getJSONArray("categories").getString(it) }
            assertTrue(itemCats.containsAll(listOf("Crypto", "Forex")))

            val chAnResp = client.newCall(
                Request.Builder()
                    .url("$base/api/v1/analytics/channels")
                    .header("Authorization", "Bearer $sessionToken")
                    .get()
                    .build()
            ).execute()
            assertEquals(200, chAnResp.code)
            val chAnArr = JSONArray(chAnResp.body!!.string())
            chAnResp.close()
            val lanCh1Row = (0 until chAnArr.length()).map { chAnArr.getJSONObject(it) }.first { it.getString("channel") == "LanCh1" }
            assertEquals("Crypto Team V2", lanCh1Row.getJSONArray("groups").getString(0))

            // Remove one channel via DELETE /members -> signals still preserved
            val remResp = client.newCall(
                Request.Builder()
                    .url("$base/api/v1/channel-groups/$gid/members?channel=LanCh2")
                    .header("Authorization", "Bearer $sessionToken")
                    .delete()
                    .build()
            ).execute()
            assertEquals(200, remResp.code)
            assertEquals(1, JSONObject(remResp.body!!.string()).getInt("member_count"))
            remResp.close()

            // Delete group via DELETE /channel-groups/{id} -> signals preserved
            val delResp = client.newCall(
                Request.Builder()
                    .url("$base/api/v1/channel-groups/$gid")
                    .header("Authorization", "Bearer $sessionToken")
                    .delete()
                    .build()
            ).execute()
            assertEquals(200, delResp.code)
            delResp.close()
            assertEquals(3, repository.getSignals().size)
        } finally {
            lanServer.stop()
        }
    }
}
