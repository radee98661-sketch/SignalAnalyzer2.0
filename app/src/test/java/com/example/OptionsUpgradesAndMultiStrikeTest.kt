package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.ApplicationSettingEntity
import com.example.data.local.InMemorySecretStore
import com.example.data.local.InstrumentEntity
import com.example.data.local.InstrumentLotSizeEntity
import com.example.data.local.RawNotificationEntity
import com.example.data.local.SignalEntity
import com.example.data.provider.FyersResolutionResult
import com.example.data.provider.FyersSymbolMapper
import com.example.data.provider.GoogleSheetsSyncClient
import com.example.data.provider.MarketDataProviders
import com.example.data.provider.ProviderError
import com.example.data.repository.EventBus
import com.example.data.repository.SignalIngestionService
import com.example.data.repository.SignalRepository
import com.example.data.repository.VerificationService
import com.example.domain.model.Candle
import com.example.domain.model.LegResult
import com.example.domain.model.SourceNotificationRow
import com.example.domain.parser.ParserConstants
import com.example.domain.parser.SignalParser
import com.example.domain.verification.OptionsContractHelper
import com.example.domain.verification.SignalLifecyclePolicy
import com.example.domain.verification.StrikeBucket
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OptionsUpgradesAndMultiStrikeTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var secretStore: InMemorySecretStore
    private lateinit var eventBus: EventBus

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        db.initializeDefaults()
        secretStore = InMemorySecretStore()
        eventBus = EventBus()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun angelExpiryFormat(date: LocalDate): String =
        date.format(DateTimeFormatter.ofPattern("ddMMMyyyy", Locale.US)).uppercase(Locale.US)

    private class ScriptedMarketProviders(
        var angelJsonMaster: JSONArray = JSONArray(),
        var fyersCsvBySegment: Map<String, String> = emptyMap(),
        var angelCandleHandler: (exchange: String, token: String, from: String, to: String) -> List<Candle> = { _, _, _, _ -> emptyList() },
        var fyersCandleHandler: (symbol: String, start: Instant, end: Instant) -> List<Candle> = { _, _, _ -> emptyList() }
    ) : MarketDataProviders {
        val fetchedAngelRequests = mutableListOf<Triple<String, String, Pair<String, String>>>()
        val fetchedFyersRequests = mutableListOf<Triple<String, Instant, Instant>>()

        override suspend fun fetchBinanceCandles(symbol: String, interval: String, start: Instant, end: Instant, config: Map<String, Any?>) =
            emptyList<Candle>()

        override suspend fun fetchTwelveDataCandles(symbol: String, interval: String, start: Instant?, end: Instant?, config: Map<String, Any?>, apiKey: String) =
            emptyList<Candle>() to 0.0

        override suspend fun authenticateAngelOne(secrets: Map<String, String>, forceRefresh: Boolean): Pair<String, String> =
            "jwt-test" to TimeUtils.utcNowIso()

        override suspend fun searchAngelScrip(jwtToken: String, apiKey: String, exchange: String, searchSymbol: String): List<JSONObject> =
            emptyList()

        override suspend fun fetchAngelCandles(
            jwtToken: String,
            apiKey: String,
            exchange: String,
            symbolToken: String,
            interval: String,
            startIstFormatted: String,
            endIstFormatted: String
        ): List<Candle> {
            fetchedAngelRequests += Triple(exchange, symbolToken, startIstFormatted to endIstFormatted)
            return angelCandleHandler(exchange, symbolToken, startIstFormatted, endIstFormatted)
        }

        override suspend fun downloadAngelScripMaster(): JSONArray = angelJsonMaster

        override suspend fun fetchFyersCandles(
            symbol: String,
            resolution: String,
            start: Instant,
            end: Instant,
            config: Map<String, Any?>,
            appId: String,
            accessToken: String
        ): List<Candle> {
            fetchedFyersRequests += Triple(symbol, start, end)
            return fyersCandleHandler(symbol, start, end)
        }

        override suspend fun downloadFyersSymbolMaster(segment: String): String =
            fyersCsvBySegment[segment] ?: ""
    }

    private fun buildServices(providers: MarketDataProviders): Triple<SignalIngestionService, VerificationService, SignalRepository> {
        val ingestion = SignalIngestionService(db, eventBus)
        val verification = VerificationService(db, secretStore, providers, eventBus)
        val syncClient = GoogleSheetsSyncClient(db, secretStore, ingestion, eventBus)
        val repo = SignalRepository(context, db, secretStore, providers, ingestion, verification, syncClient, eventBus)
        return Triple(ingestion, verification, repo)
    }

    private suspend fun insertOptionSignal(
        symbol: String = "NIFTY",
        strike: Double = 24500.0,
        optType: String = "CE",
        direction: String = "BUY",
        entryPrice: Double = 120.0,
        stopLoss: Double? = 100.0,
        targets: String = "[140.0, 160.0]",
        expiryRaw: String? = null,
        resolvedExpiryIso: String? = null,
        resolvedContractSymbol: String? = null,
        resolvedProvider: String? = null,
        channel: String = "Alpha Options",
        category: String = "Index Options",
        sigInstant: Instant = Instant.now().minusSeconds(3600)
    ): Long {
        val nowIso = TimeUtils.utcNowIso()
        val rawId = db.coreDao().insertRawNotification(
            RawNotificationEntity(
                receivedAt = sigInstant.toString(),
                notificationTime = sigInstant.toString(),
                sourceApp = "Telegram",
                channel = channel,
                category = category,
                title = channel,
                message = "BUY $symbol $strike $optType @ $entryPrice",
                notificationId = "sig-${System.nanoTime()}",
                importedAt = nowIso
            )
        )
        return db.coreDao().insertSignal(
            SignalEntity(
                rawNotificationId = rawId,
                symbol = symbol,
                direction = direction,
                entryPrice = entryPrice,
                stopLoss = stopLoss,
                targets = targets,
                optionType = optType,
                strikePrice = strike,
                expiryDate = expiryRaw,
                parsingStatus = "parsed",
                parsingConfidence = 0.95,
                manualReviewStatus = "not_required",
                verificationStatus = "pending",
                resolvedUnderlying = FyersSymbolMapper.normalizeUnderlying(symbol),
                resolvedExpiryDate = resolvedExpiryIso,
                resolvedContractSymbol = resolvedContractSymbol,
                resolvedProvider = resolvedProvider,
                updatedAt = nowIso
            )
        )
    }

    @Test
    fun `(a) post-expiry chart fetch protection rejects newer expiry substitution preserves cache and surfaces expired message`() = runBlocking {
        val today = SignalLifecyclePolicy.todayIst()
        val expiredDate = today.minusDays(5)
        val sigDate = expiredDate.minusDays(2)
        val nextActiveExpiry = today.plusDays(4)

        val providers = ScriptedMarketProviders(
            angelCandleHandler = { _, _, _, _ ->
                // Simulate connected broker no longer returning expired contract history
                emptyList()
            }
        )
        secretStore.putProviderSecrets(
            "angel_one",
            mapOf(
                "api_key" to "k",
                "client_id" to "C1",
                "password" to "1234",
                "totp_secret" to "JBSWY3DPEHPK3PXP",
                "jwt_token" to "j",
                "jwt_generated_at" to TimeUtils.utcNowIso()
            )
        )
        val (_, verification, repo) = buildServices(providers)

        // Live master ONLY contains the NEXT week's expiry (old contract already purged after expiry)
        db.marketDao().upsertInstrument(
            symbol = "NIFTY",
            tradingSymbol = "NIFTY${angelExpiryFormat(nextActiveExpiry)}24500CE",
            token = "999002",
            exchange = "NFO",
            instType = "OPTIDX",
            expiry = angelExpiryFormat(nextActiveExpiry),
            strike = 2450000.0,
            lotSize = 75.0,
            tickSize = 0.05,
            rawJson = "{}",
            updatedAt = TimeUtils.utcNowIso()
        )

        // Signal was for the EXPIRED contract with token 888001, and we pre-cached 2 bars before expiry
        val sigInstant = sigDate.atTime(LocalTime.of(10, 0)).atZone(SignalLifecyclePolicy.IST_ZONE).toInstant()
        val sigId = insertOptionSignal(
            symbol = "NIFTY",
            strike = 24500.0,
            optType = "CE",
            expiryRaw = angelExpiryFormat(expiredDate),
            resolvedExpiryIso = expiredDate.toString(),
            resolvedContractSymbol = "NFO:888001",
            resolvedProvider = "angel_one",
            sigInstant = sigInstant
        )
        val cachedBar1 = Candle("angel_one", "888001", "NFO", "ONE_MINUTE", sigInstant.toString(), 120.0, 128.0, 118.0, 125.0, 500.0)
        val cachedBar2 = Candle("angel_one", "888001", "NFO", "ONE_MINUTE", sigInstant.plusSeconds(60).toString(), 125.0, 132.0, 123.0, 130.0, 600.0)
        verification.storeCandles(listOf(cachedBar1, cachedBar2))

        // 1. FYERS resolution MUST NOT silently pick nextActiveExpiry from master
        val joined = db.coreDao().getSignalJoinedById(sigId)!!
        val fyersRes = FyersSymbolMapper.resolveFromSignal(
            item = joined.copy(resolvedContractSymbol = null, resolvedProvider = null),
            masterCandidates = listOf(db.marketDao().getInstrumentByToken("999002")!!),
            todayIst = today
        )
        assertTrue(
            "Expected Unresolved or exact expired date, never $nextActiveExpiry (got $fyersRes)",
            fyersRes !is FyersResolutionResult.Resolved || fyersRes.expiryDate == expiredDate
        )

        // 2. Refreshing chart post-expiry must NEVER substitute nextActiveExpiry, MUST preserve cached bars, and MUST surface expired notice with both expiry date & signal date
        val chart = repo.getSignalChart(sigId, refresh = true)!!
        assertEquals("888001", chart.resolvedSymbol)
        assertEquals(2, chart.candles.size)
        assertTrue(chart.isExpiredContract)
        assertEquals("Expired", chart.dteLabel)
        assertNotNull(chart.expiredNotice)
        assertTrue(chart.expiredNotice!!.contains(expiredDate.toString()))
        assertTrue(chart.expiredNotice!!.contains(sigDate.toString()))
        // Ensure token 999002 (newer expiry) was NEVER fetched!
        assertTrue(providers.fetchedAngelRequests.none { it.second == "999002" })

        // 3. Even with NO pre-expiry cache, fetchCandlesForSignal throws clear expired_contract error rather than substituting newer expiry
        val sigNoCacheId = insertOptionSignal(
            symbol = "NIFTY",
            strike = 24600.0,
            optType = "CE",
            expiryRaw = angelExpiryFormat(expiredDate),
            resolvedExpiryIso = expiredDate.toString(),
            sigInstant = sigInstant
        )
        val noCacheRow = db.coreDao().getSignalJoinedById(sigNoCacheId)!!
        try {
            verification.fetchCandlesForSignal(noCacheRow, sigInstant, Instant.now(), bypassEmptyCooldown = true)
            fail("Expected ProviderError with expired_contract category")
        } catch (e: ProviderError) {
            assertEquals("expired_contract", e.category)
            assertTrue(e.message!!.contains(expiredDate.toString()))
            assertTrue(e.message!!.contains(sigDate.toString()))
        }
    }

    @Test
    fun `(b) dynamic Angel One and FYERS lot sizes override legacy 500 use offline cache and label fallback defaults`() = runBlocking {
        // Confirm STOCK_OPTIONS seed no longer hardcodes 500.0
        val seedRules = ParserConstants.defaultSlSeed()
        assertNull(seedRules["STOCK_OPTIONS"]?.lotSize)

        val fyersExp = LocalDate.now(SignalLifecyclePolicy.IST_ZONE).plusDays(7)
        val expEpoch = fyersExp.atTime(14, 30).atZone(SignalLifecyclePolicy.IST_ZONE).toEpochSecond()
        val fyersCsv = buildString {
            appendLine("99901,INFY Test Opt,2,400,0.05,1,NSE_FO,09:15-15:30,$expEpoch,NSE:INFY26DEC1800CE,0,1,0,INFY,0,1800,CE")
            appendLine("99902,BANKNIFTY Test Opt,2,35,0.05,1,NSE_FO,09:15-15:30,$expEpoch,NSE:BANKNIFTY26DEC52000CE,0,1,0,BANKNIFTY,0,52000,CE")
        }
        val angelMasterJson = JSONArray().apply {
            put(
                JSONObject()
                    .put("token", "44111")
                    .put("symbol", "RELIANCE${angelExpiryFormat(fyersExp)}1300CE")
                    .put("name", "RELIANCE")
                    .put("exch_seg", "NFO")
                    .put("instrumenttype", "OPTSTK")
                    .put("expiry", angelExpiryFormat(fyersExp))
                    .put("strike", "130000")
                    .put("lotsize", "250")
                    .put("tick_size", "0.05")
            )
            put(
                JSONObject()
                    .put("token", "44222")
                    .put("symbol", "NIFTY${angelExpiryFormat(fyersExp)}24500CE")
                    .put("name", "NIFTY")
                    .put("exch_seg", "NFO")
                    .put("instrumenttype", "OPTIDX")
                    .put("expiry", angelExpiryFormat(fyersExp))
                    .put("strike", "2450000")
                    .put("lotsize", "75")
                    .put("tick_size", "0.05")
            )
        }
        val providers = ScriptedMarketProviders(
            angelJsonMaster = angelMasterJson,
            fyersCsvBySegment = mapOf("NSE_FO" to fyersCsv)
        )
        val (_, verification, repo) = buildServices(providers)

        // 1. Angel One master refresh resolves actual lot sizes when Settings box is empty (RELIANCE = 250),
        //    while non-empty seeded NIFTY (65) remains locked until explicitly cleared
        repo.refreshAngelInstrumentMaster()
        val relSigId = insertOptionSignal("RELIANCE", 1300.0, "CE", category = "Stock Options")
        val nifSigId = insertOptionSignal("NIFTY", 24500.0, "CE", category = "Index Options")
        val rules = repo.getDefaultSlRules()

        val (relLot, relSrc) = verification.resolveDynamicLotSize(
            db.coreDao().getSignalJoinedById(relSigId)!!,
            "angel_one",
            "NFO:44111",
            rules
        )
        assertEquals(250.0, relLot, 1e-6)
        assertEquals("angel_one_master", relSrc)

        // NIFTY has seeded builtin_default = 65 -> locked first
        val (nifLockedLot, nifLockedSrc) = verification.resolveDynamicLotSize(
            db.coreDao().getSignalJoinedById(nifSigId)!!,
            "angel_one",
            "NFO:44222",
            rules
        )
        assertEquals(65.0, nifLockedLot, 1e-6)
        assertEquals("builtin_default", nifLockedSrc)

        // Clearing NIFTY Lot Size box allows Angel One master (75) to fill & auto-save it
        val rulesWithEmptyNifty = repo.getDefaultSlRules()
        rulesWithEmptyNifty["OPTIONS"]!!.symbols["NIFTY"] =
            rulesWithEmptyNifty["OPTIONS"]!!.symbols["NIFTY"]!!.copy(lotSize = null, lotSizeSource = null)
        repo.saveDefaultSlRules(rulesWithEmptyNifty)
        val (nifLot, nifSrc) = verification.resolveDynamicLotSize(
            db.coreDao().getSignalJoinedById(nifSigId)!!,
            "angel_one",
            "NFO:44222",
            repo.getDefaultSlRules()
        )
        assertEquals(75.0, nifLot, 1e-6)
        assertEquals("angel_one_master", nifSrc)

        // 2. FYERS master refresh resolves INFY = 400 when empty
        repo.refreshFyersSymbolMaster(segments = listOf("NSE_FO"))
        val infySigId = insertOptionSignal("INFY", 1800.0, "CE", category = "Stock Options")
        val (infyLot, infySrc) = verification.resolveDynamicLotSize(
            db.coreDao().getSignalJoinedById(infySigId)!!,
            "fyers",
            "NSE:INFY26DEC1800CE",
            repo.getDefaultSlRules()
        )
        assertEquals(400.0, infyLot, 1e-6)
        assertEquals("fyers_master", infySrc)

        // 3. Offline fallback: clear RELIANCE Settings box & instruments master, verify cached `instrument_lot_sizes` map is used
        val clearedRelRules = repo.getDefaultSlRules()
        clearedRelRules["STOCK_OPTIONS"]!!.symbols.remove("RELIANCE")
        repo.saveDefaultSlRules(clearedRelRules)
        db.marketDao().upsertInstrumentLotSize("RELIANCE", "NFO", 250.0, "angel_one_master", TimeUtils.utcNowIso())
        db.openHelper.writableDatabase.execSQL("DELETE FROM instruments")
        val (relOfflineLot, relOfflineSrc) = verification.resolveDynamicLotSize(
            db.coreDao().getSignalJoinedById(relSigId)!!,
            "angel_one",
            "RELIANCE",
            repo.getDefaultSlRules()
        )
        assertEquals(250.0, relOfflineLot, 1e-6)
        assertEquals("cached_lot_map", relOfflineSrc)

        // 4. Unknown stock option with no broker metadata or cache uses clearly labeled fallback default (never 500)
        val unknownStockId = insertOptionSignal("ZOMATO", 250.0, "CE", category = "Stock Options")
        val (unkLot, unkSrc) = verification.resolveDynamicLotSize(
            db.coreDao().getSignalJoinedById(unknownStockId)!!,
            "angel_one",
            "ZOMATO",
            repo.getDefaultSlRules()
        )
        assertEquals(1.0, unkLot, 1e-6)
        assertEquals("fallback_default", unkSrc)
    }

    @Test
    fun `(c) DTE calculation pre-expiry guard and scoped incremental option strike pre-caching`() = runBlocking {
        val today = SignalLifecyclePolicy.todayIst()

        val dte0 = OptionsContractHelper.computeDte(today.toString(), todayIst = today)
        assertEquals(0L, dte0.dteDays)
        assertEquals("0 DTE (Expiry Day)", dte0.label)
        assertTrue(dte0.isExpiryDay)
        assertFalse(dte0.isExpired)

        val dteFuture = OptionsContractHelper.computeDte(today.plusDays(4).toString(), todayIst = today)
        assertEquals(4L, dteFuture.dteDays)
        assertEquals("4 DTE", dteFuture.label)
        assertFalse(dteFuture.isExpired)

        val dtePast = OptionsContractHelper.computeDte(today.minusDays(1).toString(), todayIst = today)
        assertEquals(-1L, dtePast.dteDays)
        assertEquals("Expired", dtePast.label)
        assertTrue(dtePast.isExpired)

        // Scoped incremental pre-caching test: ATM ± 1 around NIFTY 24500 CE
        val activeExp = today.plusDays(2)
        val expStr = angelExpiryFormat(activeExp)
        for ((idx, strike) in listOf(24400.0, 24450.0, 24500.0, 24550.0, 24600.0).withIndex()) {
            db.marketDao().upsertInstrument(
                symbol = "NIFTY",
                tradingSymbol = "NIFTY$expStr${strike.toInt()}CE",
                token = "700$idx",
                exchange = "NFO",
                instType = "OPTIDX",
                expiry = expStr,
                strike = strike * 100.0,
                lotSize = 75.0,
                tickSize = 0.05,
                rawJson = "{}",
                updatedAt = TimeUtils.utcNowIso()
            )
        }
        val providers = ScriptedMarketProviders(
            angelCandleHandler = { _, tok, _, _ ->
                val ts = Instant.now().minusSeconds(1800)
                listOf(Candle("angel_one", tok, "NFO", "ONE_MINUTE", ts.toString(), 110.0, 115.0, 108.0, 113.0, 100.0))
            }
        )
        secretStore.putProviderSecrets(
            "angel_one",
            mapOf(
                "api_key" to "k",
                "client_id" to "C1",
                "password" to "1234",
                "totp_secret" to "JBSWY3DPEHPK3PXP",
                "jwt_token" to "j",
                "jwt_generated_at" to TimeUtils.utcNowIso()
            )
        )
        val (_, verification, _) = buildServices(providers)

        val sigStart = today.atTime(LocalTime.of(9, 30)).atZone(SignalLifecyclePolicy.IST_ZONE).toInstant()
        insertOptionSignal(
            symbol = "NIFTY",
            strike = 24500.0,
            optType = "CE",
            expiryRaw = expStr,
            resolvedExpiryIso = activeExp.toString(),
            sigInstant = sigStart
        )

        val fetched = verification.precacheOptionStrikesForActiveSignals(
            maxStrikesEachSide = 1,
            maxContractsPerCycle = 6,
            now = sigStart.plusSeconds(3600)
        )
        assertEquals(3, fetched)
        // Must ONLY fetch ATM +/- 1 (24500 -> 7002, 24450 -> 7001, 24550 -> 7003) and NEVER 24400 (7000) or 24600 (7004)
        val fetchedTokens = providers.fetchedAngelRequests.map { it.second }.toSet()
        assertEquals(setOf("7001", "7002", "7003"), fetchedTokens)
    }

    @Test
    fun `(d) CE vs PE 6-bucket generation manual override same-timestamp simulation and LAN API`() = runBlocking {
        // 1. Verify CE vs PE 6-bucket ladder direction flip
        val ceLadder = OptionsContractHelper.generateDefault6BucketLadder(
            optionType = "CE",
            spotOrAnchorPrice = 24500.0,
            strikeStep = 50.0
        )
        assertEquals(
            listOf(24350.0, 24400.0, 24450.0, 24550.0, 24600.0, 24650.0),
            ceLadder.map { it.defaultStrike }
        )
        assertEquals(StrikeBucket.ITM_1, ceLadder[2].bucket)
        assertEquals(24450.0, ceLadder[2].defaultStrike, 1e-6)
        assertEquals(StrikeBucket.OTM_1, ceLadder[3].bucket)
        assertEquals(24550.0, ceLadder[3].defaultStrike, 1e-6)

        val peLadder = OptionsContractHelper.generateDefault6BucketLadder(
            optionType = "PE",
            spotOrAnchorPrice = 24500.0,
            strikeStep = 50.0
        )
        // PE flips direction: ITM strikes are ABOVE ATM, OTM strikes are BELOW ATM!
        assertEquals(
            listOf(24650.0, 24600.0, 24550.0, 24450.0, 24400.0, 24350.0),
            peLadder.map { it.defaultStrike }
        )

        // 2. End-to-end Multi-Strike Comparison at same entry timestamp + manual override + pre-expiry lock + LAN API
        val today = SignalLifecyclePolicy.todayIst()
        val activeExp = today.plusDays(3)
        val expStr = angelExpiryFormat(activeExp)
        val entryTs = today.atTime(LocalTime.of(10, 0)).atZone(SignalLifecyclePolicy.IST_ZONE).toInstant()

        val providers = ScriptedMarketProviders()
        val (_, verification, repo) = buildServices(providers)

        val strikeTokens = listOf(24300.0, 24350.0, 24400.0, 24450.0, 24500.0, 24550.0, 24600.0, 24650.0)
        for ((i, s) in strikeTokens.withIndex()) {
            val tok = "800$i"
            db.marketDao().upsertInstrument(
                symbol = "NIFTY",
                tradingSymbol = "NIFTY$expStr${s.toInt()}CE",
                token = tok,
                exchange = "NFO",
                instType = "OPTIDX",
                expiry = expStr,
                strike = s * 100.0,
                lotSize = 75.0,
                tickSize = 0.05,
                rawJson = "{}",
                updatedAt = TimeUtils.utcNowIso()
            )
            // Store distinct 1m candle outcomes at the exact same entry timestamp for ITM-1 (24450) vs OTM-1 (24550) vs Override (24300)
            val basePrem = when (s) {
                24450.0 -> 200.0 // ITM-1
                24550.0 -> 100.0 // OTM-1
                24300.0 -> 300.0 // Manual override
                else -> 150.0
            }
            val bar0 = Candle("angel_one", tok, "NFO", "ONE_MINUTE", entryTs.toString(), basePrem, basePrem + 20.0, basePrem - 10.0, basePrem + 10.0, 100.0)
            val bar1 = Candle("angel_one", tok, "NFO", "ONE_MINUTE", entryTs.plusSeconds(60).toString(), basePrem + 10.0, basePrem + 40.0, basePrem - 15.0, basePrem + 20.0, 100.0)
            verification.storeCandles(listOf(bar0, bar1))
        }

        val sigId = insertOptionSignal(
            symbol = "NIFTY",
            strike = 24500.0,
            optType = "CE",
            direction = "BUY",
            entryPrice = 140.0,
            expiryRaw = expStr,
            resolvedExpiryIso = activeExp.toString(),
            sigInstant = entryTs
        )

        // Run comparison with manual override on ITM-3 -> 24300.0
        val setup = repo.compareMultiStrikeSignal(
            signalId = sigId,
            overrides = mapOf("ITM-3" to 24300.0),
            fetchMissingPreExpiry = false
        )!!
        assertTrue(setup.canEditStrikes)
        assertFalse(setup.isExpired)
        assertEquals(6, setup.rows.size)
        // Settings-first locked default for NIFTY is 65.0
        assertEquals(65.0, setup.lotSize, 1e-6)

        val itm3 = setup.rows.first { it.bucketCode == "ITM-3" }
        assertTrue(itm3.isOverridden)
        assertEquals(24300.0, itm3.strikePrice, 1e-6)
        assertEquals(300.0, itm3.entryPremium!!, 1e-6)
        assertEquals(300.0 * 65.0, itm3.estimatedLotCapital!!, 1e-6) // 19500
        assertEquals(40.0, itm3.mfePoints!!, 1e-6)
        assertEquals(-15.0, itm3.maePoints!!, 1e-6)
        assertEquals(20.0, itm3.simulatedPnlPoints!!, 1e-6)
        assertEquals(20.0 * 65.0, itm3.simulatedPnlAmount!!, 1e-6) // 1300

        // Primary signal verification status & trade_results remain untouched
        val afterSignal = repo.getSignalEnriched(sigId)!!
        assertEquals("pending", afterSignal.row.verificationStatus)
        assertEquals(0.0, afterSignal.pnlAmount, 1e-6)

        // Verify LAN API endpoints & paired auth flow for Multi-Strike Comparison
        val authManager = LanAuthManager(secretStore)
        val lanServer = LanDashboardServer(repository = repo, authManager = authManager, assetLoader = { "<html></html>".toByteArray() })
        lanServer.start("127.0.0.1", 0)
        try {
            val client = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
            val baseUrl = "http://127.0.0.1:${lanServer.actualPort()}"
            val pairResp = client.newCall(
                Request.Builder()
                    .url("$baseUrl/api/v1/auth/pair")
                    .post("""{"token":"${authManager.currentBearerToken()}"}""".toRequestBody("application/json".toMediaType()))
                    .build()
            ).execute()
            val sessionTok = JSONObject(pairResp.body!!.string()).getString("session_token")

            val listResp = client.newCall(
                Request.Builder()
                    .url("$baseUrl/api/v1/multi-strike/signals?channel=Alpha%20Options")
                    .header("Authorization", "Bearer $sessionTok")
                    .build()
            ).execute()
            assertEquals(200, listResp.code)
            val listJson = JSONObject(listResp.body!!.string())
            assertEquals(1, listJson.getInt("count"))

            val cmpResp = client.newCall(
                Request.Builder()
                    .url("$baseUrl/api/v1/multi-strike/$sigId/compare")
                    .header("Authorization", "Bearer $sessionTok")
                    .post("""{"overrides":{"ITM-1":24450},"fetch_missing":false}""".toRequestBody("application/json".toMediaType()))
                    .build()
            ).execute()
            assertEquals(200, cmpResp.code)
            val cmpJson = JSONObject(cmpResp.body!!.string())
            assertEquals(6, cmpJson.getJSONArray("rows").length())
            assertTrue(cmpJson.getBoolean("can_edit_strikes"))
        } finally {
            lanServer.stop()
        }

        // 3. Pre-expiry lock check on an EXPIRED signal: manual overrides are locked & rejected while preserving cached candles
        val expiredDay = today.minusDays(4)
        val expiredSigId = insertOptionSignal(
            symbol = "NIFTY",
            strike = 24500.0,
            optType = "CE",
            expiryRaw = angelExpiryFormat(expiredDay),
            resolvedExpiryIso = expiredDay.toString(),
            sigInstant = entryTs
        )
        val expiredSetup = repo.compareMultiStrikeSignal(
            signalId = expiredSigId,
            overrides = mapOf("ITM-3" to 24300.0),
            fetchMissingPreExpiry = true
        )!!
        assertTrue(expiredSetup.isExpired)
        assertFalse(expiredSetup.canEditStrikes)
        assertNotNull(expiredSetup.expiredNotice)
        // Override was ignored (remains default ITM-3 = 24350.0)
        assertFalse(expiredSetup.rows.first { it.bucketCode == "ITM-3" }.isOverridden)
        assertEquals(24350.0, expiredSetup.rows.first { it.bucketCode == "ITM-3" }.strikePrice, 1e-6)
    }

    @Test
    fun `(e) DATE header is ignored for expiry and month-only EXPIRY matches active or future-month contract`() = runBlocking {
        val rawMsgDec = """
            ✳️✳️1ST TIME IN INDIA TIEUP WITH: WTI CRUDE-OIL ADVISORY ✳️✳️
                  👇👇👇👇👇

            ✳️✳️WTI CRUDE-OIL ADVISORY TRIAL CALL
            DATE: 9 DECEMBER 2026
            ✳️✳️
            EXPIRY: DECEMBER 2026
            SELL : 7597
            ADD MORE: 7647
            PREMIUM TARGET 🎯:  7547
            STOPLOSS 🚫: PAID CLIENTS
        """.trimIndent()

        // 1. Parser extracts "DEC 2026" from EXPIRY: line, NEVER "9 DECEMBER 2026" from DATE: line
        val parsedDec = SignalParser.parseSignal(rawMsgDec, category = "MCX")
        assertEquals("CRUDEOIL", parsedDec.symbol)
        assertEquals("SELL", parsedDec.direction)
        assertEquals(7597.0, parsedDec.entryPrice!!, 1e-6)
        assertEquals(listOf(7647.0), parsedDec.additionalEntries)
        assertEquals(listOf(7547.0), parsedDec.targets)
        assertEquals("DEC 2026", parsedDec.expiryDate)

        // 2. When signal has ONLY DATE: 9 DECEMBER 2026 and no EXPIRY line -> expiryDate is null (picks nearest active expiry)
        val rawMsgNoExp = rawMsgDec.replace("EXPIRY: DECEMBER 2026\n", "")
        val parsedNoExp = SignalParser.parseSignal(rawMsgNoExp, category = "MCX")
        assertNull(parsedNoExp.expiryDate)

        // 3. Seed Angel One MCX contracts for 18 DEC 2026 and 19 JAN 2027
        val decExp = LocalDate.of(2026, 12, 18)
        val janExp = LocalDate.of(2027, 1, 19)
        db.marketDao().upsertInstrument(
            symbol = "CRUDEOIL",
            tradingSymbol = "CRUDEOIL18DEC26FUT",
            token = "60018",
            exchange = "MCX",
            instType = "FUTCOM",
            expiry = "18DEC2026",
            strike = 0.0,
            lotSize = 100.0,
            tickSize = 1.0,
            rawJson = """{"name":"CRUDEOIL"}""",
            updatedAt = TimeUtils.utcNowIso()
        )
        db.marketDao().upsertInstrument(
            symbol = "CRUDEOIL",
            tradingSymbol = "CRUDEOIL19JAN27FUT",
            token = "60119",
            exchange = "MCX",
            instType = "FUTCOM",
            expiry = "19JAN2027",
            strike = 0.0,
            lotSize = 100.0,
            tickSize = 1.0,
            rawJson = """{"name":"CRUDEOIL"}""",
            updatedAt = TimeUtils.utcNowIso()
        )

        val providers = ScriptedMarketProviders()
        val (ingestion, verification, repo) = buildServices(providers)
        val sigTs = LocalDate.of(2026, 12, 9).atTime(LocalTime.of(12, 31)).atZone(SignalLifecyclePolicy.IST_ZONE).toInstant()

        // Ingest DEC 2026 signal -> resolves to 18DEC2026 (token 60018), never rejected as 9 DEC 2026
        val (sigDecId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = sigTs.toString(),
                notificationTime = sigTs.toString(),
                channel = "WTI CRUDEOIL ADVISORY",
                category = "MCX",
                message = rawMsgDec,
                notificationId = "wti-dec-1"
            )
        )
        val rowDec = db.coreDao().getSignalJoinedById(sigDecId!!)!!
        assertEquals("DEC 2026", rowDec.expiryDate)
        assertNull(rowDec.resolvedExpiryDate) // Month-only hint is NOT frozen to Dec 31 before resolution
        assertEquals("angel_one" to "MCX:60018", verification.resolveSignalProvider(rowDec, allowNetworkResolution = false))
        assertEquals("MCX:CRUDEOIL26DECFUT", (FyersSymbolMapper.resolveFromSignal(rowDec, todayIst = LocalDate.of(2026, 12, 9)) as FyersResolutionResult.Resolved).fyersSymbol)

        // Ingest JANUARY 2027 signal -> explicitly selects Jan 2027 contract (token 60119), skipping Dec 2026
        val rawMsgJan = rawMsgDec.replace("EXPIRY: DECEMBER 2026", "EXPIRY: JANUARY 2027")
        val (sigJanId, _) = ingestion.ingest(
            SourceNotificationRow(
                receivedAt = sigTs.toString(),
                notificationTime = sigTs.toString(),
                channel = "WTI CRUDEOIL ADVISORY",
                category = "MCX",
                message = rawMsgJan,
                notificationId = "wti-jan-1"
            )
        )
        val rowJan = db.coreDao().getSignalJoinedById(sigJanId!!)!!
        assertEquals("JAN 2027", rowJan.expiryDate)
        assertEquals("angel_one" to "MCX:60119", verification.resolveSignalProvider(rowJan, allowNetworkResolution = false))
        assertEquals("MCX:CRUDEOIL27JANFUT", (FyersSymbolMapper.resolveFromSignal(rowJan, todayIst = LocalDate.of(2026, 12, 9)) as FyersResolutionResult.Resolved).fyersSymbol)

        // Verify processing persists exact exchange expiry date "2026-12-18" on the Dec signal
        verification.storeCandles(
            listOf(
                Candle("angel_one", "60018", "MCX", "ONE_MINUTE", sigTs.plusSeconds(60).toString(), 7590.0, 7602.0, 7545.0, 7547.0, 50.0)
            )
        )
        val procOut = verification.processSignal(sigDecId, "manual")
        assertEquals("target_hit", procOut.status)
        val enrichedDec = repo.getSignalEnriched(sigDecId)!!
        assertEquals(decExp.toString(), enrichedDec.resolvedExpiryDate)
        assertEquals("MCX:60018", enrichedDec.resolvedContractSymbol)
    }

    @Test
    fun `(f) FYERS MCX unit lot 1 never overrides 100-barrel multiplier and startup repair fixes poisoned Dec-08 rows`() = runBlocking {
        // 1. FYERS MCX_COM.csv lists minimum order lot = 1, NOT the 100-barrel multiplier
        val expEpoch = LocalDate.of(2026, 12, 18).atTime(23, 30).atZone(SignalLifecyclePolicy.IST_ZONE).toEpochSecond()
        val fyersMcxCsv = "99999,CRUDEOIL 18DEC26 FUT,2,1,1.0,1,MCX_COM,09:00-23:55,$expEpoch,MCX:CRUDEOIL26DECFUT,0,1,0,CRUDEOIL,0,0,XX"
        val providers = ScriptedMarketProviders(
            fyersCsvBySegment = mapOf("MCX_COM" to fyersMcxCsv)
        )
        val (_, verification, repo) = buildServices(providers)

        repo.refreshFyersSymbolMaster(segments = listOf("MCX_COM"))
        // Must NOT store 1.0 into instrument_lot_sizes for FYERS_MCX
        assertNull(db.marketDao().getInstrumentLotSize("CRUDEOIL"))

        // Also seed Angel One MCX master for CRUDEOIL with actual 100-barrel multiplier
        db.marketDao().upsertInstrument(
            symbol = "CRUDEOIL",
            tradingSymbol = "CRUDEOIL18DEC26FUT",
            token = "60018",
            exchange = "MCX",
            instType = "FUTCOM",
            expiry = "18DEC2026",
            strike = 0.0,
            lotSize = 100.0,
            tickSize = 1.0,
            rawJson = """{"name":"CRUDEOIL"}""",
            updatedAt = TimeUtils.utcNowIso()
        )

        // 2. Simulate the previously-ingested 08 Dec signal with poisoned expiry "8 DECEMBER 2026" -> "2026-12-08" and lot=1
        val rawMsgDec8 = """
            WTI CRUDE-OIL ADVISORY TRIAL CALL
            DATE: 8 DECEMBER 2026
            EXPIRY: DECEMBER 2026
            BUY : 7525
            ADD MORE: 7475
            PREMIUM TARGET : 7575
            STOPLOSS : PAID CLIENTS
        """.trimIndent()
        val sigDt = LocalDate.of(2026, 12, 8).atTime(LocalTime.of(12, 29)).atZone(SignalLifecyclePolicy.IST_ZONE).toInstant()
        val nowIso = TimeUtils.utcNowIso()
        val rawId = db.coreDao().insertRawNotification(
            RawNotificationEntity(
                receivedAt = sigDt.toString(),
                notificationTime = sigDt.toString(),
                sourceApp = "Telegram",
                channel = "WTI CRUDEOIL ADVISORY",
                category = "MCX",
                title = "WTI CRUDEOIL ADVISORY",
                message = rawMsgDec8,
                notificationId = "wti-dec8-poisoned",
                importedAt = nowIso
            )
        )
        val sigId = db.coreDao().insertSignal(
            SignalEntity(
                rawNotificationId = rawId,
                symbol = "CRUDEOIL",
                direction = "BUY",
                entryPrice = 7525.0,
                additionalEntries = "[7475.0]",
                stopLoss = 7425.0,
                targets = "[7575.0]",
                expiryDate = "8 DECEMBER 2026",
                parsingStatus = "parsed",
                parsingConfidence = 0.9,
                manualReviewStatus = "not_required",
                verificationStatus = "target_hit",
                resolvedUnderlying = "CRUDEOIL",
                resolvedExpiryDate = "2026-12-08",
                resolvedContractSymbol = "MCX:CRUDEOIL26DECFUT",
                resolvedProvider = "fyers",
                resolvedLotSize = 1.0,
                resolvedLotSource = "fyers_master",
                updatedAt = nowIso
            )
        )
        db.verificationDao().upsertTradeResult(
            signalId = sigId,
            entryHitAt = sigDt.toString(),
            targetHitAt = sigDt.plusSeconds(2400).toString(),
            stopLossHitAt = null,
            eventsJson = "[]",
            result = "target_hit",
            detail = "TP1 hit",
            pnlAmount = 50.0,
            pnlCurrency = "INR",
            tradesCount = 1,
            legsJson = JsonUtils.legsToJson(
                listOf(
                    LegResult(
                        leg = 1,
                        entryPrice = 7525.0,
                        entered = true,
                        entryHitAt = sigDt.toString(),
                        outcome = "target_hit",
                        exitPrice = 7575.0,
                        exitTime = sigDt.plusSeconds(2400).toString(),
                        pointsPnl = 50.0,
                        targetsHit = listOf(1),
                        moneyPnl = 50.0,
                        tp1Pnl = 50.0,
                        highestTpPnl = 50.0,
                        analysisOnly = false
                    )
                )
            ),
            maxTpHit = 1,
            allTargetsHit = 1,
            closedBySlAfterTp = 0,
            tp1PnlAmount = 50.0,
            tp2PnlAmount = 0.0,
            tp3PnlAmount = 0.0,
            highestTpPnlAmount = 50.0,
            slPnlAmount = -100.0,
            tpLevelsJson = "[]",
            closestEntryPrice = null,
            closestEntryTime = null,
            closestEntryGap = null,
            missedTpLevel = null,
            missedOutcomeTime = null,
            updatedAt = nowIso
        )

        // Verify resolveDynamicLotSize locks Settings builtin_default (100.0) first and skips FYERS MCX 1.0 even when provider is "fyers"
        val (dynLot, dynSrc) = verification.resolveDynamicLotSize(
            db.coreDao().getSignalJoinedById(sigId)!!,
            "fyers",
            "MCX:CRUDEOIL26DECFUT",
            repo.getDefaultSlRules()
        )
        assertEquals(100.0, dynLot, 1e-6)
        assertEquals("builtin_default", dynSrc)

        // Run startup repair -> cleans 8 DECEMBER 2026 -> DEC 2026, clears 2026-12-08, recalculates P&L +50 -> +5000
        val repairedCount = verification.repairPoisonedExpiryAndMcxLotRows()
        assertEquals(1, repairedCount)
        val after = repo.getSignalEnriched(sigId)!!
        assertEquals("DEC 2026", after.row.expiryDate)
        assertEquals("2026-12-18", after.row.resolvedExpiryDate)
        assertFalse(after.isExpiredContract)
        assertEquals(100.0, after.lotSize!!, 1e-6)
        assertEquals(5000.0, after.pnlAmount, 1e-6)
    }

    @Test
    fun `(g) sibling broker cache preservation keeps prior-day candles when failover switches Angel One to FYERS`() = runBlocking {
        secretStore.putProviderSecrets(
            "angel_one",
            mapOf(
                "api_key" to "ao_k",
                "client_id" to "C1",
                "password" to "1234",
                "totp_secret" to "JBSWY3DPEHPK3PXP",
                "jwt_token" to "jwt_test",
                "jwt_generated_at" to TimeUtils.utcNowIso()
            )
        )
        secretStore.putProviderSecrets(
            "fyers",
            mapOf("app_id" to "FY_APP-100", "access_token" to "FY_TOK")
        )

        val todayIst = SignalLifecyclePolicy.todayIst()
        val yesterdayIst = todayIst.minusDays(1)
        val expDate = todayIst.plusDays(23)
        val angelExp = angelExpiryFormat(expDate)
        val y2005 = yesterdayIst.atTime(LocalTime.of(20, 5)).atZone(SignalLifecyclePolicy.IST_ZONE).toInstant()
        val y2010 = yesterdayIst.atTime(LocalTime.of(20, 10)).atZone(SignalLifecyclePolicy.IST_ZONE).toInstant()
        val y2015 = yesterdayIst.atTime(LocalTime.of(20, 15)).atZone(SignalLifecyclePolicy.IST_ZONE).toInstant()
        val t1613 = todayIst.atTime(LocalTime.of(16, 13)).atZone(SignalLifecyclePolicy.IST_ZONE).toInstant()
        val t1614 = todayIst.atTime(LocalTime.of(16, 14)).atZone(SignalLifecyclePolicy.IST_ZONE).toInstant()

        var angelRateLimited = false
        var fyersReturnsEmpty = false
        val providers = ScriptedMarketProviders(
            angelCandleHandler = { _, tok, _, _ ->
                if (angelRateLimited) {
                    throw ProviderError("Angel One candle HTTP 403: Access denied because of exceeding access rate", 403, "rate_limited")
                }
                listOf(
                    Candle("angel_one", tok, "MCX", "ONE_MINUTE", y2005.toString(), 102.0, 106.0, 101.0, 105.0, 10.0),
                    Candle("angel_one", tok, "MCX", "ONE_MINUTE", y2010.toString(), 105.0, 108.0, 104.0, 107.0, 12.0),
                    Candle("angel_one", tok, "MCX", "ONE_MINUTE", y2015.toString(), 107.0, 112.0, 106.0, 111.0, 14.0)
                )
            },
            fyersCandleHandler = { sym, _, _ ->
                if (fyersReturnsEmpty) {
                    emptyList()
                } else {
                    val clean = sym.substringAfter(":")
                    listOf(
                        Candle("fyers", clean, "MCX", "1", t1613.toString(), 171.9, 171.9, 170.0, 170.5, 25.0),
                        Candle("fyers", clean, "MCX", "1", t1614.toString(), 170.5, 172.0, 169.8, 171.0, 18.0)
                    )
                }
            }
        )
        val (_, verification, repo) = buildServices(providers)

        val expYy = (expDate.year % 100).toString().padStart(2, '0')
        val expMmm = expDate.format(DateTimeFormatter.ofPattern("MMM", Locale.US)).uppercase(Locale.US)
        val fyersMcxMonthSym = "MCX:CRUDEOIL${expYy}${expMmm}7300PE"
        db.marketDao().upsertInstrument(
            symbol = "CRUDEOIL",
            tradingSymbol = "CRUDEOIL${expDate.format(DateTimeFormatter.ofPattern("ddMMMyy", Locale.US)).uppercase(Locale.US)}7300PE",
            token = "485123",
            exchange = "MCX",
            instType = "OPTFUT",
            expiry = angelExp,
            strike = 730000.0,
            lotSize = 100.0,
            tickSize = 0.1,
            rawJson = """{"name":"CRUDEOIL"}""",
            updatedAt = TimeUtils.utcNowIso()
        )
        val fyersExpEpoch = expDate.atTime(23, 30).atZone(SignalLifecyclePolicy.IST_ZONE).toEpochSecond()
        db.marketDao().upsertInstrument(
            symbol = "CRUDEOIL",
            tradingSymbol = fyersMcxMonthSym,
            token = fyersMcxMonthSym,
            exchange = "MCX",
            instType = "FYERS_OPT",
            expiry = expDate.toString(),
            strike = 7300.0,
            lotSize = 100.0,
            tickSize = 0.1,
            rawJson = """{"expiry":$fyersExpEpoch,"underlying":"CRUDEOIL"}""",
            updatedAt = TimeUtils.utcNowIso()
        )

        val sigInstant = yesterdayIst.atTime(LocalTime.of(20, 4)).atZone(SignalLifecyclePolicy.IST_ZONE).toInstant()
        val sigId = insertOptionSignal(
            symbol = "CRUDEOIL",
            strike = 7300.0,
            optType = "PE",
            direction = "BUY",
            entryPrice = 100.0,
            stopLoss = 80.0,
            targets = "[130.0, 140.0]",
            expiryRaw = angelExp,
            resolvedExpiryIso = expDate.toString(),
            channel = "MCX Options",
            category = "MCX",
            sigInstant = sigInstant
        )

        // Phase 1: Yesterday's fetch on Angel One caches Dec 22 candles
        val p1 = verification.processSignal(sigId, "manual")
        assertEquals("angel_one", p1.resolvedProvider)
        assertEquals(3, p1.chartCandles?.size)

        // Phase 2: Today Angel One hits HTTP 403 rate limit and fails over to FYERS returning only today's bars
        angelRateLimited = true
        val verifyChart = repo.verifySignalAndGetChart(sigId)!!
        assertEquals("fyers", verifyChart.chart.provider)
        assertEquals(5, verifyChart.chart.candles.size)
        assertEquals(
            listOf(y2005.toString(), y2010.toString(), y2015.toString(), t1613.toString(), t1614.toString()),
            verifyChart.chart.candles.map { it.candleTimestamp }
        )

        // Chart endpoint with refresh=true also preserves yesterday's Angel One bars alongside FYERS bars
        val refreshedChart = repo.getSignalChart(sigId, refresh = true)!!
        assertEquals(5, refreshedChart.candles.size)
        assertEquals(y2005.toString(), refreshedChart.candles.first().candleTimestamp)
        assertEquals(t1614.toString(), refreshedChart.candles.last().candleTimestamp)

        // Phase 3: If FYERS returns 0 candles while Angel One has preserved cache, failover does NOT hijack resolved_provider
        db.marketDao().upsertInstrument(
            symbol = "CRUDEOIL",
            tradingSymbol = "CRUDEOIL${expDate.format(DateTimeFormatter.ofPattern("ddMMMyy", Locale.US)).uppercase(Locale.US)}7400PE",
            token = "485124",
            exchange = "MCX",
            instType = "OPTFUT",
            expiry = angelExp,
            strike = 740000.0,
            lotSize = 100.0,
            tickSize = 0.1,
            rawJson = """{"name":"CRUDEOIL"}""",
            updatedAt = TimeUtils.utcNowIso()
        )
        verification.storeCandles(
            listOf(
                Candle("angel_one", "485124", "MCX", "ONE_MINUTE", y2005.toString(), 150.0, 155.0, 149.0, 153.0, 10.0),
                Candle("angel_one", "485124", "MCX", "ONE_MINUTE", y2010.toString(), 153.0, 156.0, 151.0, 154.0, 12.0)
            )
        )
        val sigId2 = insertOptionSignal(
            symbol = "CRUDEOIL",
            strike = 7400.0,
            optType = "PE",
            direction = "BUY",
            entryPrice = 150.0,
            stopLoss = 120.0,
            targets = "[180.0]",
            expiryRaw = angelExp,
            resolvedExpiryIso = expDate.toString(),
            resolvedContractSymbol = "MCX:485124",
            resolvedProvider = "angel_one",
            channel = "MCX Options",
            category = "MCX",
            sigInstant = sigInstant
        )
        fyersReturnsEmpty = true
        val p3 = verification.processSignal(sigId2, "manual")
        assertEquals("angel_one", p3.resolvedProvider)
        assertEquals(2, p3.chartCandles?.size)
        assertEquals("angel_one", db.coreDao().getSignalJoinedById(sigId2)!!.resolvedProvider)
    }
}
