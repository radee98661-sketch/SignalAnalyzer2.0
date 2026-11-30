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
import com.example.domain.model.Candle
import com.example.domain.model.SourceNotificationRow
import com.example.domain.verification.SignalLifecyclePolicy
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
import java.time.ZonedDateTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SignalEntryExpiryAndManualFilterTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var secretStore: InMemorySecretStore
    private lateinit var eventBus: EventBus
    private lateinit var ingestion: SignalIngestionService
    private lateinit var verificationService: VerificationService
    private lateinit var repo: SignalRepository

    private var binanceHandler: (String, Instant, Instant) -> List<Candle> = { _, _, _ -> emptyList() }
    private var twelveDataHandler: (String, Instant?, Instant?) -> Pair<List<Candle>, Double> = { _, _, _ -> emptyList<Candle>() to 0.0 }
    private var angelCandleHandler: (String, String, String, String) -> List<Candle> = { _, _, _, _ -> emptyList() }
    private var angelCandleCalls = 0
    private var binanceCalls = 0

    private val fakeProviders = object : MarketDataProviders {
        override suspend fun fetchBinanceCandles(
            symbol: String,
            interval: String,
            start: Instant,
            end: Instant,
            config: Map<String, Any?>
        ): List<Candle> {
            binanceCalls++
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
        ): List<Candle> {
            angelCandleCalls++
            return angelCandleHandler(exchange, symbolToken, startIstFormatted, endIstFormatted)
        }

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
        secretStore.putProviderSecrets(
            "angel_one",
            mapOf("api_key" to "k", "client_id" to "c", "password" to "p", "totp_secret" to "JBSWY3DPEHPK3PXP")
        )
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
        angelCandleCalls = 0
        binanceCalls = 0
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `SignalLifecyclePolicy computes same-day and 6h entry cutoffs across all 5 categories`() {
        val ist = SignalLifecyclePolicy.IST_ZONE
        // Index Options posted at 11:00 IST -> expires at 15:30 IST (same-day market close, before 17:00)
        val idx1100 = ZonedDateTime.of(2026, 11, 27, 11, 0, 0, 0, ist).toInstant()
        assertEquals(
            ZonedDateTime.of(2026, 11, 27, 15, 30, 0, 0, ist).toInstant(),
            SignalLifecyclePolicy.entryValidUntil(idx1100, "Index Options", "NIFTY", "CE", 6L)
        )
        // Index Options posted at 09:15 IST -> capped by 6h at 15:15 IST (before 15:30 close)
        val idx0915 = ZonedDateTime.of(2026, 11, 27, 9, 15, 0, 0, ist).toInstant()
        assertEquals(
            ZonedDateTime.of(2026, 11, 27, 15, 15, 0, 0, ist).toInstant(),
            SignalLifecyclePolicy.entryValidUntil(idx0915, "Index Options", "NIFTY", "CE", 6L)
        )
        // Stock Options posted at 13:00 IST -> expires at 15:30 IST same day
        val stk1300 = ZonedDateTime.of(2026, 11, 27, 13, 0, 0, 0, ist).toInstant()
        assertEquals(
            ZonedDateTime.of(2026, 11, 27, 15, 30, 0, 0, ist).toInstant(),
            SignalLifecyclePolicy.entryValidUntil(stk1300, "Stock Options", "RELIANCE", "CE", 6L)
        )
        // MCX posted at 20:00 IST -> expires at 23:55 IST same day
        val mcx2000 = ZonedDateTime.of(2026, 11, 27, 20, 0, 0, 0, ist).toInstant()
        assertEquals(
            ZonedDateTime.of(2026, 11, 27, 23, 55, 0, 0, ist).toInstant(),
            SignalLifecyclePolicy.entryValidUntil(mcx2000, "MCX", "CRUDEOIL", null, 6L)
        )
        // Forex & Crypto posted at 22:00 IST -> full 6h window until 04:00 IST next day
        val fx2200 = ZonedDateTime.of(2026, 11, 27, 22, 0, 0, 0, ist).toInstant()
        val expected0400 = ZonedDateTime.of(2026, 11, 28, 4, 0, 0, 0, ist).toInstant()
        assertEquals(expected0400, SignalLifecyclePolicy.entryValidUntil(fx2200, "Forex", "XAUUSD", null, 6L))
        assertEquals(expected0400, SignalLifecyclePolicy.entryValidUntil(fx2200, "Crypto", "BTCUSDT", null, 6L))

        // Auto-monitoring eligibility: previous-day signals are false for Indian markets, and false for Crypto/Forex past 6h
        val nextDay1000 = ZonedDateTime.of(2026, 11, 28, 10, 0, 0, 0, ist).toInstant()
        assertFalse(SignalLifecyclePolicy.isEligibleForAutoMonitoring(idx1100, nextDay1000, "Index Options", "NIFTY", "CE", 6L))
        assertFalse(SignalLifecyclePolicy.isEligibleForAutoMonitoring(stk1300, nextDay1000, "Stock Options", "RELIANCE", "CE", 6L))
        assertFalse(SignalLifecyclePolicy.isEligibleForAutoMonitoring(mcx2000, nextDay1000, "MCX", "CRUDEOIL", null, 6L))
        assertFalse(SignalLifecyclePolicy.isEligibleForAutoMonitoring(fx2200, nextDay1000, "Forex", "XAUUSD", null, 6L))
        assertFalse(SignalLifecyclePolicy.isEligibleForAutoMonitoring(fx2200, nextDay1000, "Crypto", "BTCUSDT", null, 6L))
        // Midnight rollover grace: Crypto signal at 22:00 checked at 01:00 next day (3h old < 6h) is still eligible
        val nextDay0100 = ZonedDateTime.of(2026, 11, 28, 1, 0, 0, 0, ist).toInstant()
        assertTrue(SignalLifecyclePolicy.isEligibleForAutoMonitoring(fx2200, nextDay0100, "Crypto", "BTCUSDT", null, 6L))
    }

    @Test
    fun `previous-day signals across all 5 categories ingest as manual_required and appear under manual_needed filter`() = runBlocking {
        val tenDaysAgo = Instant.now().minus(Duration.ofDays(10))
        val samples = listOf(
            Triple("Index Options", "IdxOld", "BUY NIFTY 24500 CE @ 120 SL 100 TGT 150"),
            Triple("Stock Options", "StkOld", "BUY RELIANCE 1300 CE @ 40 SL 30 TGT 55"),
            Triple("MCX", "McxOld", "BUY CRUDEOIL @ 6000 SL 5950 TGT 6100"),
            Triple("Forex", "FxOld", "BUY XAUUSD @ 2650 SL 2640 TP 2670"),
            Triple("Crypto", "CryOld", "#BTC/USDT LONG\nEntry: 90000\nTP: 92000\nSL: 89000")
        )

        val ids = samples.mapIndexed { idx, (cat, ch, msg) ->
            val (rawId, _) = ingestion.ingest(
                SourceNotificationRow(
                    receivedAt = tenDaysAgo.toString(),
                    notificationTime = tenDaysAgo.toString(),
                    channel = ch,
                    category = cat,
                    message = msg,
                    notificationId = "old-all5-$idx"
                )
            )
            db.coreDao().getSignalsByRawId(rawId!!).first().id
        }

        // Every single previous-day signal is tagged manual_required with nextScheduledAt == null
        for (sid in ids) {
            val sched = db.verificationDao().getScheduleForSignal(sid)!!
            assertEquals("manual_required", sched.status)
            assertNull(sched.nextScheduledAt)
        }

        // Running automatic scheduler makes ZERO provider calls for these previous-day signals
        val processed = verificationService.runDueSchedules()
        assertEquals(0, processed)
        assertEquals(0, angelCandleCalls)
        assertEquals(0, binanceCalls)

        // All 5 appear cleanly in the Manual Needed filter with monitoringPhase == manual_required
        val manualList = repo.getSignals(status = "manual_needed")
        assertEquals(5, manualList.size)
        assertTrue(manualList.all { it.isManualNeeded && it.monitoringPhase == "manual_required" })
        assertTrue(manualList.all { it.statusReason.contains("Manual intervention needed", ignoreCase = true) })
    }

    @Test
    fun `untriggered signal auto-closes as entry_not_hit after validity window even if later candles touch entry`() = runBlocking {
        val now = Instant.now()
        // 8-hour old Crypto signal (past default 6h entry validity window)
        val sigTime = TimeUtils.truncateToMinute(now.minus(Duration.ofHours(8)))
        val (rawId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = sigTime.toString(),
                notificationTime = sigTime.toString(),
                channel = "CryptoDesk",
                category = "Crypto",
                message = "#SOL/USDT LONG\nEntry: 150\nTP: 165\nSL: 142",
                notificationId = "sol-no-entry-1"
            )
        )
        val sigId = db.coreDao().getSignalsByRawId(rawId!!).first().id

        // Candles within the 6h window stay above 160 (never touch 150).
        // A candle at +7h dips to 150 — MUST BE IGNORED because it is after the 6h entry cutoff!
        binanceHandler = { sym, _, _ ->
            listOf(
                Candle("binance", sym, "USD-M", "1m", sigTime.plus(Duration.ofHours(1)).toString(), 162.0, 165.0, 160.0, 163.0, 10.0),
                Candle("binance", sym, "USD-M", "1m", sigTime.plus(Duration.ofHours(5)).toString(), 161.0, 164.0, 159.0, 162.0, 10.0),
                Candle("binance", sym, "USD-M", "1m", sigTime.plus(Duration.ofHours(7)).toString(), 155.0, 156.0, 149.0, 151.0, 10.0)
            )
        }

        val out = verificationService.processSignal(sigId, runType = "manual")
        assertEquals("entry_not_hit", out.status)
        assertTrue(out.detail.contains("Entry not hit", ignoreCase = true))

        // Schedule is marked completed and cleared from Manual Needed filter, now visible under entry_not_hit
        val sched = db.verificationDao().getScheduleForSignal(sigId)!!
        assertEquals("completed", sched.status)
        assertNull(sched.nextScheduledAt)
        assertTrue(repo.getSignals(status = "manual_needed").none { it.row.id == sigId })
        val noEntryList = repo.getSignals(status = "entry_not_hit")
        assertEquals(1, noEntryList.size)
        assertEquals("completed", noEntryList.single().monitoringPhase)
        assertFalse(noEntryList.single().isAutoScheduled)
    }

    @Test
    fun `reconcileOnStartup demotes stale week-old scheduled signals to manual_required and closes checked untriggered ones`() = runBlocking {
        val now = Instant.now()
        val nowIso = now.toString()
        val weekAgo = TimeUtils.truncateToMinute(now.minus(Duration.ofDays(7)))

        // Seed 2 legacy week-old Index Option signals forced into status = 'scheduled'
        val (rawUnverified, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = weekAgo.toString(),
                notificationTime = weekAgo.toString(),
                channel = "IdxLegacy1",
                category = "Index Options",
                message = "BUY NIFTY 24500 CE @ 120 SL 100 TGT 150",
                notificationId = "legacy-unverified-1"
            )
        )
        val (rawChecked, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = weekAgo.toString(),
                notificationTime = weekAgo.toString(),
                channel = "IdxLegacy2",
                category = "Index Options",
                message = "BUY NIFTY 24600 PE @ 110 SL 90 TGT 140",
                notificationId = "legacy-checked-1"
            )
        )
        val unverifiedId = db.coreDao().getSignalsByRawId(rawUnverified!!).first().id
        val checkedId = db.coreDao().getSignalsByRawId(rawChecked!!).first().id

        // Simulate legacy DB state where both were stuck in 'scheduled' (monitoring)
        val s1 = db.verificationDao().getScheduleForSignal(unverifiedId)!!
        val s2 = db.verificationDao().getScheduleForSignal(checkedId)!!
        db.verificationDao().rescheduleSignal(unverifiedId, weekAgo.toString(), weekAgo.toString(), nowIso, nowIso)
        db.verificationDao().completeScheduleCycle(
            scheduleId = s2.id,
            status = "scheduled",
            verifiedAt = weekAgo.plus(Duration.ofHours(10)).toString(),
            nextAt = nowIso,
            lastResult = "pending",
            updatedAt = nowIso
        )
        assertNotNull(s1)

        // Startup reconciliation cleans up both legacy rows automatically
        verificationService.reconcileOnStartup()

        // 1. Unverified week-old signal -> demoted to manual_required (zero auto-monitoring!)
        val afterUnverified = db.verificationDao().getScheduleForSignal(unverifiedId)!!
        assertEquals("manual_required", afterUnverified.status)
        assertNull(afterUnverified.nextScheduledAt)

        // 2. Week-old signal already checked past entry cutoff without entry -> closed as entry_not_hit + completed!
        val afterCheckedSched = db.verificationDao().getScheduleForSignal(checkedId)!!
        assertEquals("completed", afterCheckedSched.status)
        assertNull(afterCheckedSched.nextScheduledAt)
        assertEquals("entry_not_hit", db.coreDao().getSignalJoinedById(checkedId)!!.verificationStatus)
    }

    @Test
    fun `overview recentSignals and Today filter return only present IST day signals sorted newest sent time first`() = runBlocking {
        val ist = SignalLifecyclePolicy.IST_ZONE
        val refNow = ZonedDateTime.of(2026, 11, 30, 14, 0, 0, 0, ist).toInstant()

        val nov24 = ZonedDateTime.of(2026, 11, 24, 10, 0, 0, 0, ist).toInstant()
        val nov25 = ZonedDateTime.of(2026, 11, 25, 15, 0, 0, 0, ist).toInstant()
        val nov29Late = ZonedDateTime.of(2026, 11, 29, 23, 55, 0, 0, ist).toInstant()
        val today0030 = ZonedDateTime.of(2026, 11, 30, 0, 30, 0, 0, ist).toInstant() // 2026-11-29T19:00:00Z in UTC!
        val today0900 = ZonedDateTime.of(2026, 11, 30, 9, 0, 0, 0, ist).toInstant()
        val today1200 = ZonedDateTime.of(2026, 11, 30, 12, 0, 0, 0, ist).toInstant()
        val today1300 = ZonedDateTime.of(2026, 11, 30, 13, 0, 0, 0, ist).toInstant()

        // Ingest deliberately out of chronological order (09:00 -> 13:00 -> 12:00 -> 00:30 plus older dates)
        val rows = listOf(
            Triple(nov24, "Index Options", "BUY NIFTY 24000 CE @ 100 SL 80 TGT 130"),
            Triple(nov25, "Index Options", "BUY NIFTY 24100 CE @ 105 SL 85 TGT 135"),
            Triple(nov29Late, "Crypto", "#ETH/USDT LONG\nEntry: 3200\nTP: 3300\nSL: 3150"),
            Triple(today0900, "Index Options", "BUY NIFTY 24500 CE @ 120 SL 100 TGT 150"),
            Triple(today1300, "Index Options", "BUY BANKNIFTY 52000 CE @ 300 SL 260 TGT 360"),
            Triple(today1200, "MCX", "BUY CRUDEOIL @ 6100 SL 6050 TGT 6200"),
            Triple(today0030, "Crypto", "#BTC/USDT LONG\nEntry: 95000\nTP: 97000\nSL: 94000")
        )
        rows.forEachIndexed { idx, (ts, cat, msg) ->
            ingestion.ingest(
                SourceNotificationRow(
                    receivedAt = ts.toString(),
                    notificationTime = ts.toString(),
                    channel = "Desk$idx",
                    category = cat,
                    message = msg,
                    notificationId = "ord-test-$idx"
                )
            )
        }

        // 1. Overview (All categories): ONLY Nov 30 IST signals, strictly 13:00 -> 12:00 -> 09:00 -> 00:30 IST
        val overviewAll = repo.getOverview(category = "", now = refNow)
        assertEquals("30 Nov", overviewAll.todayIstLabel)
        assertEquals(4, overviewAll.recentSignals.size)
        assertEquals(
            listOf("BANKNIFTY", "CRUDEOIL", "NIFTY", "BTCUSDT"),
            overviewAll.recentSignals.map { it.row.symbol }
        )

        // 2. Overview (Category-scoped Index Options): ONLY today's Index Options (13:00 -> 09:00), no Nov 24/25
        val overviewIdx = repo.getOverview(category = "Index Options", now = refNow)
        assertEquals(2, overviewIdx.recentSignals.size)
        assertEquals(
            listOf("BANKNIFTY", "NIFTY"),
            overviewIdx.recentSignals.map { it.row.symbol }
        )

        // 3. Signals Today filter (IST date 2026-11-30): matches exact 4 signals including 00:30 IST, newest first
        val todaySignals = repo.getSignals(dateFrom = "2026-11-30", dateTo = "2026-11-30")
        assertEquals(4, todaySignals.size)
        assertEquals(
            listOf("BANKNIFTY", "CRUDEOIL", "NIFTY", "BTCUSDT"),
            todaySignals.map { it.row.symbol }
        )
    }

    @Test
    fun `two-day auto-monitoring limit stops and closes active trades across all 5 categories including legacy 7d schedules`() = runBlocking {
        val now = Instant.now()
        val nowIso = now.toString()
        val fiftyHoursAgo = TimeUtils.truncateToMinute(now.minus(Duration.ofHours(50)))
        val thirtyHoursAgo = TimeUtils.truncateToMinute(now.minus(Duration.ofHours(30)))

        // Default setting is 2 days
        assertEquals("2", db.coreDao().getSetting("verification_expiry_days"))

        val samples = listOf(
            Triple("Index Options", "Idx2d", "BUY NIFTY 24500 CE @ 120 SL 100 TGT 150 180"),
            Triple("Stock Options", "Stk2d", "BUY RELIANCE 1300 CE @ 40 SL 30 TGT 55 70"),
            Triple("MCX", "Mcx2d", "BUY CRUDEOIL @ 6000 SL 5950 TGT 6100 6200"),
            Triple("Forex", "Fx2d", "BUY XAUUSD @ 2650 SL 2640 TP 2670 2690"),
            Triple("Crypto", "Cry2d", "#BTC/USDT LONG\nEntry: 90000\nTP1: 92000\nTP2: 94000\nSL: 89000")
        )

        val agedIds = samples.mapIndexed { idx, (cat, ch, msg) ->
            val (rawId, _) = ingestion.ingest(
                SourceNotificationRow(
                    receivedAt = fiftyHoursAgo.toString(),
                    notificationTime = fiftyHoursAgo.toString(),
                    channel = ch,
                    category = cat,
                    message = msg,
                    notificationId = "aged-2d-$idx"
                )
            )
            val sigId = db.coreDao().getSignalsByRawId(rawId!!).first().id
            val legacyStatus = if (idx == 0) "target_hit" else "entry_hit"
            db.coreDao().updateSignalVerificationStatus(sigId, legacyStatus, legacyStatus, nowIso)
            db.verificationDao().upsertTradeResult(
                signalId = sigId,
                entryHitAt = fiftyHoursAgo.plus(Duration.ofMinutes(10)).toString(),
                targetHitAt = if (idx == 0) fiftyHoursAgo.plus(Duration.ofMinutes(30)).toString() else null,
                stopLossHitAt = null,
                eventsJson = "[]",
                result = legacyStatus,
                detail = if (idx == 0) "TP1 hit." else "Entry hit.",
                pnlAmount = if (idx == 0) 1500.0 else 0.0,
                pnlCurrency = if (cat in setOf("Forex", "Crypto")) "USD" else "INR",
                tradesCount = 1,
                legsJson = "[]",
                maxTpHit = if (idx == 0) 1 else 0,
                allTargetsHit = 0,
                closedBySlAfterTp = 0,
                tp1PnlAmount = if (idx == 0) 1500.0 else 0.0,
                tp2PnlAmount = 0.0,
                tp3PnlAmount = 0.0,
                highestTpPnlAmount = if (idx == 0) 1500.0 else 0.0,
                slPnlAmount = 0.0,
                tpLevelsJson = "[]",
                updatedAt = nowIso
            )
            // Simulate legacy schedule still carrying a 7-day expires_at in the future and active 'scheduled' state
            val sched = db.verificationDao().getScheduleForSignal(sigId)!!
            db.openHelper.writableDatabase.execSQL(
                "UPDATE verification_schedules SET expires_at = ? WHERE id = ?",
                arrayOf<Any>(fiftyHoursAgo.plus(Duration.ofDays(7)).toString(), sched.id)
            )
            db.verificationDao().completeScheduleCycle(
                scheduleId = sched.id,
                status = "scheduled",
                verifiedAt = now.minus(Duration.ofHours(1)).toString(),
                nextAt = now.plus(Duration.ofMinutes(30)).toString(),
                lastResult = legacyStatus,
                updatedAt = nowIso
            )
            sigId
        }

        // Also seed a 30-hour-old entered trade (still inside the default 2-day window)
        val (raw30h, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = thirtyHoursAgo.toString(),
                notificationTime = thirtyHoursAgo.toString(),
                channel = "Crypto30h",
                category = "Crypto",
                message = "#SOL/USDT LONG\nEntry: 150\nTP: 170\nSL: 140",
                notificationId = "active-30h-1"
            )
        )
        val id30h = db.coreDao().getSignalsByRawId(raw30h!!).first().id
        db.coreDao().updateSignalVerificationStatus(id30h, "entry_hit", "entry_hit", nowIso)
        val sched30h = db.verificationDao().getScheduleForSignal(id30h)!!
        db.verificationDao().completeScheduleCycle(
            scheduleId = sched30h.id,
            status = "scheduled",
            verifiedAt = now.minus(Duration.ofMinutes(30)).toString(),
            nextAt = now.plus(Duration.ofMinutes(30)).toString(),
            lastResult = "entry_hit",
            updatedAt = nowIso
        )

        // Reconcile under default 2-day limit -> all 5 aged trades (50h > 48h) stop and close; 30h trade stays active!
        val closedCount = verificationService.reconcileStaleSchedules(now)
        assertEquals(5, closedCount)

        val allEnriched = repo.getSignals().associateBy { it.row.id }
        for ((idx, sid) in agedIds.withIndex()) {
            val sched = db.verificationDao().getScheduleForSignal(sid)!!
            assertEquals("expired", sched.status)
            assertNull(sched.nextScheduledAt)
            val enr = allEnriched[sid]!!
            assertEquals("expired", enr.monitoringPhase)
            assertFalse(enr.isAutoScheduled)
            assertTrue(enr.statusReason.contains("2-day limit", ignoreCase = true))
            assertTrue(enr.statusReason.contains("closed", ignoreCase = true))
            if (idx == 0) {
                assertEquals("target_hit", enr.row.verificationStatus)
                assertEquals(1500.0, enr.pnlAmount, 0.01)
            } else {
                assertEquals("entry_hit", enr.row.verificationStatus)
            }
        }

        // 30h trade is still scheduled under 2-day limit
        assertEquals("scheduled", db.verificationDao().getScheduleForSignal(id30h)!!.status)

        // Now lower configurable limit to 1 day -> 30h trade immediately closes on reconciliation!
        repo.saveSettings(mapOf("verification_expiry_days" to "1"))
        assertEquals("24", db.coreDao().getSetting("verification_expiry_hours"))
        val closedAfterUpdate = verificationService.reconcileStaleSchedules(now)
        assertEquals(1, closedAfterUpdate)
        val sched30hAfter = db.verificationDao().getScheduleForSignal(id30h)!!
        assertEquals("expired", sched30hAfter.status)
        assertNull(sched30hAfter.nextScheduledAt)
    }
}

