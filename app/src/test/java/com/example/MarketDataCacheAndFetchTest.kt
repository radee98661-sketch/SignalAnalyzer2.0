package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.InMemorySecretStore
import com.example.data.local.MarketDao
import com.example.data.local.VerificationScheduleEntity
import com.example.data.provider.BinanceDoHDns
import com.example.data.provider.GoogleSheetsSyncClient
import com.example.data.provider.MarketDataProviders
import com.example.data.repository.EventBus
import com.example.data.repository.SignalIngestionService
import com.example.data.repository.SignalRepository
import com.example.data.repository.VerificationService
import com.example.domain.model.Candle
import com.example.domain.model.SourceNotificationRow
import com.example.util.TimeUtils
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MarketDataCacheAndFetchTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var secretStore: InMemorySecretStore
    private lateinit var eventBus: EventBus
    private lateinit var ingestion: SignalIngestionService

    private val binanceCalls = mutableListOf<Pair<Instant, Instant>>()
    private var binanceHandler: (String, String, Instant, Instant) -> List<Candle> = { _, _, _, _ -> emptyList() }
    private var twelveDataHandler: (String, String, Instant?, Instant?) -> Pair<List<Candle>, Double> = { _, _, _, _ -> emptyList<Candle>() to 0.0 }

    private val fakeProviders = object : MarketDataProviders {
        override suspend fun fetchBinanceCandles(symbol: String, interval: String, start: Instant, end: Instant, config: Map<String, Any?>): List<Candle> {
            binanceCalls += start to end
            return binanceHandler(symbol, interval, start, end)
        }

        override suspend fun fetchTwelveDataCandles(symbol: String, interval: String, start: Instant?, end: Instant?, config: Map<String, Any?>, apiKey: String): Pair<List<Candle>, Double> {
            return twelveDataHandler(symbol, interval, start, end)
        }

        override suspend fun authenticateAngelOne(secrets: Map<String, String>, forceRefresh: Boolean) = "jwt" to TimeUtils.utcNowIso()
        override suspend fun searchAngelScrip(jwtToken: String, apiKey: String, exchange: String, searchSymbol: String) = emptyList<JSONObject>()
        override suspend fun fetchAngelCandles(jwtToken: String, apiKey: String, exchange: String, symbolToken: String, interval: String, startIstFormatted: String, endIstFormatted: String) = emptyList<Candle>()
        override suspend fun downloadAngelScripMaster() = JSONArray()
    }

    private lateinit var verificationService: VerificationService
    private lateinit var repo: SignalRepository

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
        verificationService = VerificationService(db, secretStore, fakeProviders, eventBus)
        repo = SignalRepository(context, db, secretStore, fakeProviders, ingestion, verificationService, GoogleSheetsSyncClient(db, secretStore, ingestion, eventBus), eventBus)
        binanceCalls.clear()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `BinanceDoHDns parses A records caches binance lookups falls back to IPv4 and skips non-binance`() {
        val sampleJson = """
            {
              "Status": 0,
              "Answer": [
                {"name": "fapi.binance.com.", "type": 5, "data": "fapi.binance.com.cdn."},
                {"name": "fapi.binance.com.cdn.", "type": 1, "data": "13.35.120.10"},
                {"name": "fapi.binance.com.cdn.", "type": 1, "data": "13.35.120.11"},
                {"name": "fapi.binance.com.cdn.", "type": 1, "data": "13.35.120.10"}
              ]
            }
        """.trimIndent()
        assertEquals(listOf("13.35.120.10", "13.35.120.11"), BinanceDoHDns.parseDohAnswerIps(sampleJson))

        var dohCount = 0
        val fakeSystemDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                return if (hostname == "fapi2.binance.com") {
                    listOf(
                        InetAddress.getByName("2606:4700::1"),
                        InetAddress.getByName("52.84.10.20")
                    )
                } else {
                    listOf(InetAddress.getByName("104.18.1.2"))
                }
            }
        }
        val dns = BinanceDoHDns(
            systemDns = fakeSystemDns,
            dohFetcher = { host ->
                dohCount++
                if (host == "fapi.binance.com") listOf("13.35.120.10") else emptyList()
            }
        )

        // Binance host resolves via DoH and caches on second lookup
        val first = dns.lookup("fapi.binance.com")
        val second = dns.lookup("fapi.binance.com")
        assertEquals("13.35.120.10", first.single().hostAddress)
        assertEquals("13.35.120.10", second.single().hostAddress)
        assertEquals(1, dohCount)

        // When DoH returns empty, falls back to IPv4-only from system DNS
        val fallback = dns.lookup("fapi2.binance.com")
        assertEquals(1, fallback.size)
        assertTrue(fallback.single() is Inet4Address)
        assertEquals("52.84.10.20", fallback.single().hostAddress)

        // Non-binance host delegates directly to system DNS without calling DoH
        val beforeNonBinance = dohCount
        val td = dns.lookup("api.twelvedata.com")
        assertEquals("104.18.1.2", td.single().hostAddress)
        assertEquals(beforeNonBinance, dohCount)
    }

    @Test
    fun `MIGRATION_3_4 deduplicates USD-M over SPOT_MIRROR and normalizes twelve_data slash symbols`() {
        val dbFile = File(context.cacheDir, "mig34_test_${System.nanoTime()}.db")
        try {
            val helper = FrameworkSQLiteOpenHelperFactory().create(
                SupportSQLiteOpenHelper.Configuration.builder(context)
                    .name(dbFile.absolutePath)
                    .callback(object : SupportSQLiteOpenHelper.Callback(3) {
                        override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                            db.execSQL(
                                """
                                CREATE TABLE market_candles (
                                  id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                  provider TEXT NOT NULL,
                                  symbol TEXT NOT NULL,
                                  exchange TEXT NOT NULL,
                                  interval TEXT NOT NULL,
                                  candle_timestamp TEXT NOT NULL,
                                  timeframe TEXT NOT NULL,
                                  candle_time TEXT NOT NULL,
                                  open REAL NOT NULL,
                                  high REAL NOT NULL,
                                  low REAL NOT NULL,
                                  close REAL NOT NULL,
                                  volume REAL,
                                  retrieved_at TEXT
                                )
                                """.trimIndent()
                            )
                            db.execSQL("CREATE UNIQUE INDEX idx_candles_normalized ON market_candles(provider, symbol, exchange, interval, candle_timestamp)")
                            db.execSQL("CREATE INDEX idx_candles_lookup ON market_candles(provider, symbol, timeframe, candle_time)")
                        }
                        override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                    })
                    .build()
            )

            val wdb = helper.writableDatabase
            val ts = "2026-11-27T10:00:00Z"
            // Insert both SPOT_MIRROR and USD-M for the exact same Binance 1m bar
            wdb.execSQL("INSERT INTO market_candles(provider,symbol,exchange,interval,candle_timestamp,timeframe,candle_time,open,high,low,close,volume) VALUES('binance','BTCUSDT','SPOT_MIRROR','1m','$ts','1m','$ts',100,101,99,100.5,10)")
            wdb.execSQL("INSERT INTO market_candles(provider,symbol,exchange,interval,candle_timestamp,timeframe,candle_time,open,high,low,close,volume) VALUES('binance','BTCUSDT','USD-M','1m','$ts','1m','$ts',100,102,99,101.0,20)")
            // Insert legacy EUR/USD and EURUSD rows for twelve_data
            wdb.execSQL("INSERT INTO market_candles(provider,symbol,exchange,interval,candle_timestamp,timeframe,candle_time,open,high,low,close,volume) VALUES('twelve_data','EUR/USD','FOREX','1min','$ts','1min','$ts',1.08,1.09,1.07,1.085,0)")
            wdb.execSQL("INSERT INTO market_candles(provider,symbol,exchange,interval,candle_timestamp,timeframe,candle_time,open,high,low,close,volume) VALUES('twelve_data','EUR/USD','FOREX','1min','2026-11-27T10:01:00Z','1min','2026-11-27T10:01:00Z',1.085,1.09,1.08,1.088,0)")
            wdb.execSQL("INSERT INTO market_candles(provider,symbol,exchange,interval,candle_timestamp,timeframe,candle_time,open,high,low,close,volume) VALUES('twelve_data','EURUSD','FOREX','1min','$ts','1min','$ts',1.08,1.09,1.07,1.086,0)")

            AppDatabase.MIGRATION_3_4.migrate(wdb)

            // Only USD-M bar remains for Binance
            wdb.query("SELECT exchange, close FROM market_candles WHERE provider='binance' AND symbol='BTCUSDT'").use { c ->
                assertEquals(1, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("USD-M", c.getString(0))
                assertEquals(101.0, c.getDouble(1), 1e-6)
            }

            // Twelve Data slash symbols normalized to EURUSD with 2 unique timestamps
            wdb.query("SELECT symbol, candle_timestamp FROM market_candles WHERE provider='twelve_data' ORDER BY candle_timestamp ASC").use { c ->
                assertEquals(2, c.count)
                assertTrue(c.moveToFirst())
                assertEquals("EURUSD", c.getString(0))
                assertTrue(c.moveToNext())
                assertEquals("EURUSD", c.getString(0))
            }

            helper.close()
        } finally {
            dbFile.delete()
        }
    }

    @Test
    fun `1m cache bounds and reads ignore 5m and 1h bars and manual Twelve Data EUR_USD normalizes to EURUSD`() = runBlocking {
        val base = Instant.parse("2026-11-27T08:00:00Z")
        // Store 1h and 5m bars spanning wider bounds than 1m bars
        verificationService.storeCandles(
            listOf(
                Candle("binance", "BTCUSDT", "USD-M", "1h", base.minus(Duration.ofHours(5)).toString(), 60000.0, 61000.0, 59500.0, 60500.0, 100.0),
                Candle("binance", "BTCUSDT", "USD-M", "5m", base.plus(Duration.ofHours(5)).toString(), 65000.0, 66000.0, 64500.0, 65500.0, 50.0),
                Candle("binance", "BTCUSDT", "USD-M", "1m", base.toString(), 64000.0, 64100.0, 63900.0, 64050.0, 10.0),
                Candle("binance", "BTCUSDT", "USD-M", "1m", base.plusSeconds(60).toString(), 64050.0, 64200.0, 64000.0, 64150.0, 12.0)
            ),
            nowInstant = base.plus(Duration.ofHours(10))
        )

        val bounds = db.marketDao().getCandleBounds("binance", "BTCUSDT", MarketDao.ONE_MINUTE_INTERVALS)
        assertNotNull(bounds)
        assertEquals(base.toString(), bounds!!.minTs)
        assertEquals(base.plusSeconds(60).toString(), bounds.maxTs)

        val rows = db.marketDao().getCandlesSince("binance", "BTCUSDT", base.minus(Duration.ofHours(6)).toString())
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.interval == "1m" })

        // Twelve Data EUR/USD stored via manual fetch normalizes to EURUSD and is readable under EURUSD
        verificationService.storeCandles(
            listOf(
                Candle("twelve_data", "EUR/USD", "FOREX", "1min", base.toString(), 1.080, 1.082, 1.079, 1.081, 0.0)
            ),
            nowInstant = base.plus(Duration.ofHours(1))
        )
        val tdRows = db.marketDao().getCandlesSince("twelve_data", "EURUSD", base.toString())
        assertEquals(1, tdRows.size)
        assertEquals("EURUSD", tdRows.single().symbol)
    }

    @Test
    fun `recent forming bar updates OHLC while SPOT_MIRROR never overwrites USD-M and historical bars ignore`() = runBlocking {
        val now = Instant.parse("2026-11-27T10:15:30Z")
        val oldTs = Instant.parse("2026-11-27T09:00:00Z").toString()
        val liveTs = Instant.parse("2026-11-27T10:15:00Z").toString()

        // Initial store: old bar + partial live bar
        verificationService.storeCandles(
            listOf(
                Candle("binance", "ETHUSDT", "USD-M", "1m", oldTs, 3000.0, 3010.0, 2995.0, 3005.0, 10.0),
                Candle("binance", "ETHUSDT", "USD-M", "1m", liveTs, 3100.0, 3102.0, 3099.0, 3101.0, 5.0)
            ),
            nowInstant = now
        )

        // Second store: finalized live bar with higher wick, plus attempted overwrite of old bar
        verificationService.storeCandles(
            listOf(
                Candle("binance", "ETHUSDT", "USD-M", "1m", oldTs, 3000.0, 3999.0, 2995.0, 3005.0, 99.0),
                Candle("binance", "ETHUSDT", "USD-M", "1m", liveTs, 3100.0, 3150.0, 3095.0, 3140.0, 42.0)
            ),
            nowInstant = now
        )

        // Third store: SPOT_MIRROR fallback for the same live timestamp should NOT clobber USD-M
        verificationService.storeCandles(
            listOf(
                Candle("binance", "ETHUSDT", "SPOT_MIRROR", "1m", liveTs, 3090.0, 3095.0, 3085.0, 3092.0, 1.0)
            ),
            nowInstant = now
        )

        val rows = db.marketDao().getCandlesSince("binance", "ETHUSDT", oldTs)
        assertEquals(2, rows.size)
        assertEquals(3010.0, rows[0].high, 1e-6) // historical ignored
        assertEquals(3150.0, rows[1].high, 1e-6) // live USD-M updated
        assertEquals("USD-M", rows[1].exchange)  // SPOT_MIRROR did not overwrite USD-M
    }

    @Test
    fun `interior gap detection backfills 24x7 crypto holes and intraday NSE holes but skips weekends`() {
        val base = Instant.parse("2026-11-27T10:00:00Z")
        // 10:00, 10:01, [GAP 10:02..10:19], 10:20, 10:21
        val cryptoTs = listOf(
            base.toString(),
            base.plusSeconds(60).toString(),
            base.plus(Duration.ofMinutes(20)).toString(),
            base.plus(Duration.ofMinutes(21)).toString()
        )
        val cryptoGaps = verificationService.findInteriorGapWindows(
            provider = "binance",
            cachedTimestamps = cryptoTs,
            rangeStart = base,
            rangeEnd = base.plus(Duration.ofMinutes(21))
        )
        assertEquals(1, cryptoGaps.size)
        assertEquals(base.plusSeconds(120), cryptoGaps.single().first)
        assertEquals(base.plus(Duration.ofMinutes(20)), cryptoGaps.single().second)

        // Angel One intraday gap on Friday 2026-11-27 10:00 IST -> 10:20 IST (same trading session)
        val istZone = ZoneOffset.ofHoursMinutes(5, 30)
        val fri1000 = ZonedDateTime.of(2026, 11, 27, 10, 0, 0, 0, istZone).toInstant()
        val fri1020 = ZonedDateTime.of(2026, 11, 27, 10, 20, 0, 0, istZone).toInstant()
        val nseGaps = verificationService.findInteriorGapWindows(
            provider = "angel_one",
            cachedTimestamps = listOf(fri1000.toString(), fri1020.toString()),
            rangeStart = fri1000,
            rangeEnd = fri1020
        )
        assertEquals(1, nseGaps.size)

        // Angel One weekend gap Friday 15:29 IST -> Monday 09:15 IST must NOT be flagged as an interior gap
        val friClose = ZonedDateTime.of(2026, 11, 27, 15, 29, 0, 0, istZone).toInstant()
        val monOpen = ZonedDateTime.of(2026, 11, 30, 9, 15, 0, 0, istZone).toInstant()
        val weekendGaps = verificationService.findInteriorGapWindows(
            provider = "angel_one",
            cachedTimestamps = listOf(friClose.toString(), monOpen.toString()),
            rangeStart = friClose,
            rangeEnd = monOpen
        )
        assertTrue(weekendGaps.isEmpty())

        // Twelve Data XAUUSD/Forex 24x5 session opens Sunday 22:00 UTC (03:30 IST Monday) and
        // crosses 00:00 UTC midnight continuously -> 23:40 UTC Sunday..02:42 UTC Monday MUST backfill
        val sun2340Utc = Instant.parse("2026-12-06T23:40:00Z") // 07 Dec 05:10 IST
        val mon0242Utc = Instant.parse("2026-12-07T02:42:00Z") // 07 Dec 08:12 IST
        val tdOvernightGap = verificationService.findInteriorGapWindows(
            provider = "twelve_data",
            cachedTimestamps = listOf(
                mon0242Utc.toString(),
                mon0242Utc.plusSeconds(60).toString(),
                mon0242Utc.plusSeconds(120).toString()
            ),
            rangeStart = sun2340Utc,
            rangeEnd = mon0242Utc.plusSeconds(120)
        )
        assertEquals(1, tdOvernightGap.size)
        assertEquals(sun2340Utc, tdOvernightGap.single().first)
        assertEquals(mon0242Utc, tdOvernightGap.single().second)

        // Twelve Data Friday close -> Sunday open (crossing Saturday) must STILL be skipped
        val tdWeekendGap = verificationService.findInteriorGapWindows(
            provider = "twelve_data",
            cachedTimestamps = listOf("2026-12-04T20:55:00Z", "2026-12-06T23:00:00Z"),
            rangeStart = Instant.parse("2026-12-04T20:55:00Z"),
            rangeEnd = Instant.parse("2026-12-06T23:00:00Z")
        )
        assertTrue(tdWeekendGap.isEmpty())
    }

    @Test
    fun `manual verify backfills missing XAUUSD candles between signal start and later cached bars across UTC midnight`() = runBlocking {
        secretStore.putProviderSecrets("twelve_data", mapOf("api_key" to "td-test-key"))

        // Pre-seed cache with older Friday candle AND Monday 08:12 IST (02:42 UTC) candles, leaving
        // 07 Dec 05:10 IST (2026-12-06T23:40Z) -> 08:12 IST (02:42Z) empty inside [minDt..maxDt]
        verificationService.storeCandles(
            listOf(
                Candle("twelve_data", "XAUUSD", "FOREX", "1min", "2026-12-04T12:00:00Z", 3780.0, 3782.0, 3779.0, 3781.0, 0.0),
                Candle("twelve_data", "XAUUSD", "FOREX", "1min", "2026-12-07T02:42:00Z", 3773.0, 3775.0, 3771.0, 3774.0, 0.0),
                Candle("twelve_data", "XAUUSD", "FOREX", "1min", "2026-12-07T05:00:00Z", 3770.0, 3782.6, 3768.0, 3772.0, 0.0)
            )
        )

        val fetchedWindows = mutableListOf<Pair<Instant?, Instant?>>()
        twelveDataHandler = { sym, _, start, end ->
            fetchedWindows += start to end
            assertEquals("XAU/USD", sym)
            listOf(
                Candle("twelve_data", sym, "FOREX", "1min", "2026-12-06T23:45:00Z", 3808.0, 3811.0, 3807.5, 3809.5, 0.0),
                Candle("twelve_data", sym, "FOREX", "1min", "2026-12-06T23:46:00Z", 3809.5, 3809.8, 3789.5, 3790.0, 0.0)
            ) to 1.0
        }

        val sigStartIso = "2026-12-06T23:40:07Z" // 07 Dec 2026, 05:10:07 am IST
        val sigId = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = sigStartIso,
                notificationTime = sigStartIso,
                channel = "FOREX CREDIBLE TRADER",
                category = "Forex",
                message = "XAUUSD SELL NOW\nENTRY: 3810\nSL: 3830\nTP1: 3806",
                notificationId = "xau-backfill-1"
            )
        ).first!!

        val out = verificationService.processSignal(sigId, runType = "manual")
        assertTrue(
            "Expected manual verify to backfill 23:40Z..02:42Z window, got $fetchedWindows",
            fetchedWindows.any { (s, e) ->
                s != null && e != null && !s.isAfter(Instant.parse("2026-12-06T23:40:00Z")) && !e.isBefore(Instant.parse("2026-12-07T02:42:00Z"))
            }
        )
        assertEquals("target_hit", out.status)

        val chart = repo.getSignalChart(sigId)!!
        assertEquals("2026-12-06T23:45:00Z", chart.candles.first().candleTimestamp)
    }

    @Test
    fun `manual verify bypasses closed-market empty-forward cooldown while automatic run respects it`() = runBlocking {
        val t0 = Instant.now().minus(Duration.ofMinutes(30))
        val (sigId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = t0.toString(),
                notificationTime = t0.toString(),
                channel = "CryptoVIP",
                category = "Crypto",
                message = "#SOL/USDT LONG\nEntry: 150\nTP: 160\nSL: 145",
                notificationId = "sol-cd-1"
            )
        )
        assertNotNull(sigId)

        // Seed initial candle at t0 so subsequent calls go through the forward-tail branch
        verificationService.storeCandles(
            listOf(Candle("binance", "SOLUSDT", "USD-M", "1m", TimeUtils.truncateToMinute(t0).toString(), 151.0, 152.0, 150.5, 151.5, 10.0)),
            nowInstant = t0.plus(Duration.ofMinutes(10))
        )

        // Provider returns empty on forward fetch
        binanceHandler = { _, _, _, _ -> emptyList() }
        val row = db.coreDao().getSignalJoinedById(sigId!!)!!

        // 1st automatic run calls provider and marks empty-forward cooldown
        verificationService.fetchCandlesForSignal(row, t0, Instant.now(), bypassEmptyCooldown = false)
        assertEquals(1, binanceCalls.size)

        // 2nd automatic run immediately after is skipped due to cooldown
        verificationService.fetchCandlesForSignal(row, t0, Instant.now(), bypassEmptyCooldown = false)
        assertEquals(1, binanceCalls.size)

        // Manual run bypasses cooldown and calls provider again
        verificationService.fetchCandlesForSignal(row, t0, Instant.now(), bypassEmptyCooldown = true)
        assertEquals(2, binanceCalls.size)
    }

    @Test
    fun `liveSearch upsert preserves lot_size and deleteMarketCache handles formatted Angel One labels`() = runBlocking {
        val now = TimeUtils.utcNowIso()
        db.marketDao().upsertInstrument(
            symbol = "NIFTY",
            tradingSymbol = "NIFTY28MAY2624500CE",
            token = "99901",
            exchange = "NFO",
            instType = "OPTIDX",
            expiry = "28MAY2026",
            strike = 2450000.0,
            lotSize = 75.0,
            tickSize = 0.05,
            rawJson = """{"name":"NIFTY","token":"99901"}""",
            updatedAt = now
        )

        // Live search upsert with lotSize=0.0 must preserve existing lotSize=75.0 and expiry
        db.marketDao().upsertInstrumentLiveSearch(
            symbol = "NIFTY28MAY2624500CE",
            tradingSymbol = "NIFTY28MAY2624500CE",
            token = "99901",
            exchange = "NFO",
            instType = "OPTIDX",
            expiry = "28MAY2026",
            strike = 2450000.0,
            lotSize = 0.0,
            tickSize = 0.0,
            rawJson = "{}",
            updatedAt = now
        )
        val after = db.marketDao().getInstrumentByTokenAndExchange("99901", "NFO")
        assertNotNull(after)
        assertEquals(75.0, after!!.lotSize ?: 0.0, 1e-6)

        // Store Angel One candles under token 99901 and verify coverage + delete by formatted label
        val ts = "2026-11-27T04:00:00Z"
        verificationService.storeCandles(
            listOf(Candle("angel_one", "99901", "NFO", "ONE_MINUTE", ts, 120.0, 125.0, 118.0, 122.0, 500.0)),
            nowInstant = Instant.parse("2026-11-27T05:00:00Z")
        )
        val cov = db.marketDao().getMarketCoverage().single { it.provider == "angel_one" }
        assertEquals("99901", cov.rawSymbol)
        assertEquals("NIFTY28MAY2624500CE (99901)", cov.symbol)

        // Even if called with the formatted display label, deleteMarketCache deletes token 99901 cleanly
        val deleted = repo.deleteMarketCache("angel_one", cov.symbol)
        assertEquals(1, deleted)
        assertTrue(db.marketDao().getMarketCoverage().none { it.provider == "angel_one" })
    }

    @Test
    fun `sliceTimeWindow chunks 60 days into 25d slices and due schedules run oldest-first`() = runBlocking {
        val start = Instant.parse("2026-10-01T00:00:00Z")
        val end = start.plus(Duration.ofDays(60))
        val slices = VerificationService.sliceTimeWindow(start, end, Duration.ofDays(VerificationService.ANGEL_ONE_1M_CHUNK_DAYS))
        assertEquals(3, slices.size)
        assertEquals(25L, Duration.between(slices[0].first, slices[0].second).toDays())
        assertEquals(25L, Duration.between(slices[1].first, slices[1].second).toDays())
        assertEquals(10L, Duration.between(slices[2].first, slices[2].second).toDays())

        val now = Instant.now()
        val newerT = now.minus(Duration.ofMinutes(20))
        val olderT = now.minus(Duration.ofMinutes(60))
        val (newerId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = newerT.toString(),
                notificationTime = newerT.toString(),
                channel = "CryptoVIP",
                category = "Crypto",
                message = "#BTC/USDT LONG\nEntry: 65000\nTP: 67000\nSL: 64000",
                notificationId = "ord-new"
            )
        )
        val (olderId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = olderT.toString(),
                notificationTime = olderT.toString(),
                channel = "AltSignals",
                category = "Crypto",
                message = "#BTC/USDT LONG\nEntry: 64800\nTP: 66800\nSL: 63800",
                notificationId = "ord-old"
            )
        )
        val due = db.verificationDao().getDueSchedules(now.plusSeconds(10).toString())
        val orderedIds = due.map { it.signalId }
        assertTrue("Expected olderId ($olderId) before newerId ($newerId) in $orderedIds", orderedIds.indexOf(olderId) >= 0 && orderedIds.indexOf(olderId) < orderedIds.indexOf(newerId))
    }

    @Test
    fun `exportCsv candles and backup helper work`(): Unit = runBlocking {
        val now = "2026-11-27T05:00:00Z"
        db.marketDao().upsertInstrument(
            symbol = "NIFTY",
            tradingSymbol = "NIFTY28MAY2624500CE",
            token = "99901",
            exchange = "NFO",
            instType = "OPTIDX",
            expiry = "28MAY2026",
            strike = 2450000.0,
            lotSize = 75.0,
            tickSize = 0.05,
            rawJson = "{}",
            updatedAt = now
        )
        verificationService.storeCandles(
            listOf(
                Candle("binance", "BTCUSDT", "USD-M", "1m", "2026-11-27T04:00:00Z", 90000.0, 90100.0, 89950.0, 90050.0, 12.5),
                Candle("twelve_data", "EUR/USD", "FOREX", "1min", "2026-11-27T04:01:00Z", 1.0510, 1.0520, 1.0505, 1.0515, 0.0),
                Candle("angel_one", "99901", "NFO", "ONE_MINUTE", "2026-11-27T04:02:00Z", 120.0, 125.0, 118.0, 122.0, 500.0)
            ),
            nowInstant = Instant.parse(now)
        )

        val (allName, allCsv) = repo.exportCsv("candles")
        assertEquals("market_candles.csv", allName)
        assertTrue(allCsv.startsWith("provider,symbol,trading_symbol,exchange,interval,candle_timestamp,open,high,low,close,volume,retrieved_at\n"))
        assertTrue(allCsv.contains("binance,BTCUSDT,,USD-M,1m,2026-11-27T04:00:00Z"))
        assertTrue(allCsv.contains("twelve_data,EURUSD,,FOREX,1min,2026-11-27T04:01:00Z"))
        assertTrue(allCsv.contains("angel_one,99901,NIFTY28MAY2624500CE,NFO,ONE_MINUTE,2026-11-27T04:02:00Z"))

        val (tdName, tdCsv) = repo.exportCsv("candles", provider = "twelve_data", symbol = "EUR/USD", interval = "1min")
        assertEquals("candles_twelve_data_EURUSD_1min.csv", tdName)
        assertEquals(2, tdCsv.trim().lines().size)
        assertTrue(tdCsv.contains("twelve_data,EURUSD"))

        val (aoName, aoCsv) = repo.exportCsv("candles", provider = "angel_one", symbol = "NIFTY28MAY2624500CE (99901)")
        assertEquals("candles_angel_one_99901.csv", aoName)
        assertEquals(2, aoCsv.trim().lines().size)
        assertTrue(aoCsv.contains("NIFTY28MAY2624500CE"))

        // Verify file-backed DB backup and path traversal protection
        context.deleteDatabase(AppDatabase.DB_NAME)
        val fileDb = Room.databaseBuilder(context, AppDatabase::class.java, AppDatabase.DB_NAME)
            .allowMainThreadQueries()
            .build()
        try {
            fileDb.initializeDefaults()
            val fileRepo = SignalRepository(
                context,
                fileDb,
                secretStore,
                fakeProviders,
                SignalIngestionService(fileDb, eventBus),
                VerificationService(fileDb, secretStore, fakeProviders, eventBus),
                GoogleSheetsSyncClient(fileDb, secretStore, SignalIngestionService(fileDb, eventBus), eventBus),
                eventBus
            )
            val (backupFile, backupName, _) = fileRepo.createLocalBackupFile()
            assertTrue(backupFile.exists())
            assertEquals(backupFile.canonicalPath, fileRepo.resolveExistingBackupFile(backupName)?.canonicalPath)
            assertEquals(backupFile.canonicalPath, fileRepo.resolveExistingBackupFile(null)?.canonicalPath)
            assertEquals(null, fileRepo.resolveExistingBackupFile("../signals.sqlite3"))
            backupFile.delete()
        } finally {
            fileDb.close()
            context.deleteDatabase(AppDatabase.DB_NAME)
        }
    }

    @Test
    fun `MIGRATION_13_14 adds composite candle index and getNthCandleTimestampSince returns Nth bar`() = runBlocking {
        val dbFile = File(context.cacheDir, "mig1314_test_${System.nanoTime()}.db")
        try {
            val helper = FrameworkSQLiteOpenHelperFactory().create(
                SupportSQLiteOpenHelper.Configuration.builder(context)
                    .name(dbFile.absolutePath)
                    .callback(object : SupportSQLiteOpenHelper.Callback(13) {
                        override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                            db.execSQL(
                                """
                                CREATE TABLE market_candles (
                                  id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                  provider TEXT NOT NULL,
                                  symbol TEXT NOT NULL,
                                  exchange TEXT NOT NULL,
                                  interval TEXT NOT NULL,
                                  candle_timestamp TEXT NOT NULL,
                                  timeframe TEXT NOT NULL,
                                  candle_time TEXT NOT NULL,
                                  open REAL NOT NULL,
                                  high REAL NOT NULL,
                                  low REAL NOT NULL,
                                  close REAL NOT NULL,
                                  volume REAL,
                                  retrieved_at TEXT
                                )
                                """.trimIndent()
                            )
                        }
                        override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                    })
                    .build()
            )
            val wdb = helper.writableDatabase
            AppDatabase.MIGRATION_13_14.migrate(wdb)
            var foundIndex = false
            wdb.query("PRAGMA index_list('market_candles')").use { c ->
                val nameCol = c.getColumnIndex("name")
                while (c.moveToNext()) {
                    if (nameCol >= 0 && c.getString(nameCol) == "idx_candles_prov_sym_int_ts") {
                        foundIndex = true
                    }
                }
            }
            assertTrue("Expected idx_candles_prov_sym_int_ts after MIGRATION_13_14", foundIndex)
            helper.close()
        } finally {
            dbFile.delete()
        }

        val t0 = Instant.parse("2026-12-10T10:00:00Z")
        verificationService.storeCandles(
            listOf(
                Candle("twelve_data", "XAU/USD", "FOREX", "1min", t0.toString(), 2650.0, 2651.0, 2649.0, 2650.5, 0.0),
                Candle("twelve_data", "XAU/USD", "FOREX", "1min", t0.plusSeconds(60).toString(), 2650.5, 2652.0, 2650.0, 2651.5, 0.0),
                Candle("twelve_data", "XAU/USD", "FOREX", "1min", t0.plusSeconds(120).toString(), 2651.5, 2653.0, 2651.0, 2652.5, 0.0)
            ),
            nowInstant = t0.plus(Duration.ofHours(1))
        )
        assertEquals(
            t0.plusSeconds(120).toString(),
            db.marketDao().getNthCandleTimestampSince("twelve_data", "XAUUSD", t0.toString(), 2, MarketDao.ONE_MINUTE_INTERVALS)
        )
        assertEquals(
            null,
            db.marketDao().getNthCandleTimestampSince("twelve_data", "XAUUSD", t0.toString(), 5, MarketDao.ONE_MINUTE_INTERVALS)
        )
    }

    @Test
    fun `twelve_data rollover break skipped empty historical gap cached and 3000-bar chart bounds old signal fetch`() = runBlocking {
        secretStore.putProviderSecrets("twelve_data", mapOf("api_key" to "td-test-key"))

        // 1. Daily COMEX/Forex rollover break (~60m between 20:45Z..23:15Z) is NOT flagged as an interior gap
        assertTrue(
            verificationService.isTwelveDataDailyRolloverBreak(
                Instant.parse("2026-12-10T21:59:00Z"),
                Instant.parse("2026-12-10T23:00:00Z")
            )
        )
        val rolloverGaps = verificationService.findInteriorGapWindows(
            provider = "twelve_data",
            cachedTimestamps = listOf("2026-12-10T21:59:00Z", "2026-12-10T23:00:00Z"),
            rangeStart = Instant.parse("2026-12-10T21:59:00Z"),
            rangeEnd = Instant.parse("2026-12-10T23:00:00Z")
        )
        assertTrue("Daily rollover break should not be flagged as interior gap", rolloverGaps.isEmpty())

        // 2. Historical empty gap is negatively cached across immediate repeat manual runs, and invalidated on new storeCandles
        val histStart = Instant.now().minus(Duration.ofDays(2))
        val histEnd = histStart.plus(Duration.ofMinutes(30))
        val (histSigId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = histStart.toString(),
                notificationTime = histStart.toString(),
                channel = "ForexVIP",
                category = "Forex",
                message = "XAUUSD BUY NOW\nENTRY: 2650\nTP: 2670\nSL: 2640",
                notificationId = "xau-hist-neg-cache"
            )
        )
        val histRow = db.coreDao().getSignalJoinedById(histSigId!!)!!
        var tdCallCount = 0
        twelveDataHandler = { _, _, _, _ ->
            tdCallCount++
            emptyList<Candle>() to 0.0
        }
        verificationService.fetchCandlesForSignal(histRow, histStart, histEnd, bypassEmptyCooldown = true)
        val callsAfterFirst = tdCallCount
        assertTrue("Expected at least 1 provider call on first empty historical fetch", callsAfterFirst >= 1)

        verificationService.fetchCandlesForSignal(histRow, histStart, histEnd, bypassEmptyCooldown = true)
        assertEquals("Immediate repeat manual fetch of same empty historical range should hit negative cache", callsAfterFirst, tdCallCount)

        // Storing a candle for (twelve_data, XAUUSD) invalidates the negative cache
        verificationService.storeCandles(
            listOf(Candle("twelve_data", "XAUUSD", "FOREX", "1min", histStart.minus(Duration.ofDays(10)).toString(), 2600.0, 2601.0, 2599.0, 2600.5, 0.0)),
            nowInstant = Instant.now()
        )
        verificationService.fetchCandlesForSignal(histRow, histStart, histEnd, bypassEmptyCooldown = true)
        assertTrue("Negative cache should be cleared after storeCandles", tdCallCount > callsAfterFirst)

        // 3. Old signal (>= 6 days old) with 3000 cached bars already covering past monitorEnd bounds fetch end to 3000th bar
        val oldSigTime = Instant.now().minus(Duration.ofDays(6))
        val oldSigMinute = TimeUtils.truncateToMinute(oldSigTime)
        val (oldSigId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = oldSigTime.toString(),
                notificationTime = oldSigTime.toString(),
                channel = "ForexVIP",
                category = "Forex",
                message = "EURUSD BUY NOW\nENTRY: 1.0850\nTP: 1.0950\nSL: 1.0800",
                notificationId = "eur-bound-3k"
            )
        )
        // Seed 3000 bars at 2-minute spacing starting at oldSigMinute (~6000 minutes = ~4.17 days, past 3d monitorEnd but well before now=6d)
        val seeded3k = (0 until VerificationService.CHART_CANDLE_LIMIT).map { idx ->
            val ts = oldSigMinute.plus(Duration.ofMinutes((idx * 2).toLong())).toString()
            Candle("twelve_data", "EURUSD", "FOREX", "1min", ts, 1.0845, 1.0860, 1.0840, 1.0855, 0.0)
        }
        verificationService.storeCandles(seeded3k, nowInstant = Instant.now())
        val fetchedEnds = mutableListOf<Instant?>()
        twelveDataHandler = { _, _, _, end ->
            fetchedEnds += end
            emptyList<Candle>() to 0.0
        }
        val boundOut = verificationService.processSignal(oldSigId!!, runType = "manual")
        assertNotNull(boundOut.chartCandles)
        val maxFetchedEnd = fetchedEnds.filterNotNull().maxOrNull()
        val lastSeededTs = oldSigMinute.plus(Duration.ofMinutes(((VerificationService.CHART_CANDLE_LIMIT - 1) * 2).toLong()))
        if (maxFetchedEnd != null) {
            assertTrue(
                "Expected bounded fetch end <= lastSeededTs ($lastSeededTs + 1m), got $maxFetchedEnd",
                !maxFetchedEnd.isAfter(lastSeededTs.plus(Duration.ofMinutes(2)))
            )
        }
    }
}
