package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.ai.RuntimeAiCredentials
import com.example.ai.SignalFormatAiService
import com.example.data.local.AppDatabase
import com.example.data.local.InMemorySecretStore
import com.example.data.local.SignalFormatTemplateEntity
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
import com.example.domain.parser.CustomFormatTemplateEngine
import com.example.domain.parser.ExpectedSignalFields
import com.example.domain.parser.FormatTemplateRuleSpec
import com.example.domain.parser.TemplateAnchorHints
import com.example.util.TimeUtils
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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
class FormatTemplateLearningAndGroqTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var secretStore: InMemorySecretStore
    private lateinit var eventBus: EventBus
    private lateinit var ingestion: SignalIngestionService
    private lateinit var verificationService: VerificationService
    private lateinit var repo: SignalRepository
    private lateinit var server: MockWebServer

    private val fakeProviders = object : MarketDataProviders {
        override suspend fun fetchBinanceCandles(
            symbol: String,
            interval: String,
            start: Instant,
            end: Instant,
            config: Map<String, Any?>
        ): List<Candle> = emptyList()

        override suspend fun fetchTwelveDataCandles(
            symbol: String,
            interval: String,
            start: Instant?,
            end: Instant?,
            config: Map<String, Any?>,
            apiKey: String
        ): Pair<List<Candle>, Double> = emptyList<Candle>() to 0.0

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
        ): List<Candle> = emptyList()

        override suspend fun downloadAngelScripMaster(): JSONArray = JSONArray()
    }

    @Before
    fun setup() = runBlocking {
        server = MockWebServer()
        server.start()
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
            rateLimiter = ProviderRateLimiter(clockMs = { 0L }, sleeper = {}),
            failover = ProviderFailoverManager()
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
        server.shutdown()
    }

    @Test
    fun `local template learner learns custom anchors verifies round trip and generalizes to new symbol`() {
        val sample = """
            ⚡ INSTRUMENT: SILVERM
            ACTION => BUY
            ZONE: 92500 / 92200
            RISK: 91800
            BOOK: 93200 / 93800
        """.trimIndent()

        val expected = ExpectedSignalFields(
            symbol = "SILVERM",
            direction = "BUY",
            entryPrice = 92500.0,
            additionalEntries = listOf(92200.0),
            stopLoss = 91800.0,
            targets = listOf(93200.0, 93800.0)
        )

        val draft = CustomFormatTemplateEngine.learnFromExample(
            rawMessage = sample,
            expected = expected,
            category = "MCX",
            channel = "Alpha Desk"
        )

        assertTrue("Expected 100% round-trip verification: ${draft.verification.summary}", draft.verification.verified)
        assertEquals(1.0, draft.verification.score, 0.001)

        // Ensure serialization round-trip preserves rule fidelity
        val roundTrippedSpec = FormatTemplateRuleSpec.fromJsonString(draft.ruleSpec.toJsonString())

        // Apply to a brand-new instrument, direction, and prices in the same layout
        val unseenMessage = """
            ⚡ INSTRUMENT: COPPER
            ACTION => SELL
            ZONE: 865 / 870
            RISK: 882
            BOOK: 852 / 844 / 835
        """.trimIndent()

        val applied = CustomFormatTemplateEngine.applyRuleSpec(
            rawMessage = unseenMessage,
            spec = roundTrippedSpec,
            category = "MCX",
            templateName = draft.suggestedName,
            templateScope = "channel"
        )
        assertNotNull("Expected unseen message in same layout to match learned rule", applied)
        val parsed = applied!!.first.first()
        assertEquals("parsed", parsed.status)
        assertEquals("COPPER", parsed.symbol)
        assertEquals("SELL", parsed.direction)
        assertEquals(865.0, parsed.entryPrice!!, 0.001)
        assertEquals(listOf(870.0), parsed.additionalEntries)
        assertEquals(882.0, parsed.stopLoss!!, 0.001)
        assertEquals(listOf(852.0, 844.0, 835.0), parsed.targets)
    }

    @Test
    fun `local template learner auto detects relative point targets and generalizes BUY and SELL offsets`() {
        val sample = """
            BUY GOLD 129650 129550
            TARGET 800 1500 POINT
            STOPLOSS 128500
        """.trimIndent()

        val expected = ExpectedSignalFields(
            symbol = "GOLD",
            direction = "BUY",
            entryPrice = 129650.0,
            additionalEntries = listOf(129550.0),
            stopLoss = 128500.0,
            targets = listOf(130450.0, 131150.0),
            offsetMode = "absolute" // Auto-detector should recognize 800 & 1500 are points from entry 1!
        )

        val draft = CustomFormatTemplateEngine.learnFromExample(
            rawMessage = sample,
            expected = expected,
            category = "MCX",
            channel = "Gold Points"
        )

        assertEquals("points_from_entry1", draft.ruleSpec.offsetMode)
        assertTrue("Round trip should pass: ${draft.verification.summary}", draft.verification.verified)

        val sellUnseen = """
            SELL SILVER 95000 95200
            TARGET 500 1200 POINT
            STOPLOSS 96000
        """.trimIndent()

        val applied = CustomFormatTemplateEngine.applyRuleSpec(
            rawMessage = sellUnseen,
            spec = draft.ruleSpec,
            category = "MCX"
        )
        assertNotNull(applied)
        val parsed = applied!!.first.first()
        assertEquals("SILVER", parsed.symbol)
        assertEquals("SELL", parsed.direction)
        assertEquals(95000.0, parsed.entryPrice!!, 0.001)
        assertEquals(listOf(94500.0, 93800.0), parsed.targets)
        assertEquals(96000.0, parsed.stopLoss!!, 0.001)
    }

    @Test
    fun `template precedence strictly prefers Channel over Category over Global`() {
        val sample = """
            ASSET: GOLD
            SIDE: BUY
            ENTRY: 72000
            SL: 71500
            TP: 72800
        """.trimIndent()

        val baseDraft = CustomFormatTemplateEngine.learnFromExample(
            rawMessage = sample,
            expected = ExpectedSignalFields(
                symbol = "GOLD",
                direction = "BUY",
                entryPrice = 72000.0,
                stopLoss = 71500.0,
                targets = listOf(72800.0)
            ),
            category = "MCX",
            channel = "VIP Desk"
        )
        val now = TimeUtils.utcNowIso()

        val globalTpl = SignalFormatTemplateEntity(
            id = 1L,
            name = "Global Rule",
            scope = "global",
            channelName = null,
            category = null,
            priority = 900,
            enabled = 1,
            source = "local_learned",
            sampleMessage = sample,
            templateJson = baseDraft.ruleSpec.toJsonString(),
            createdAt = now,
            updatedAt = now
        )
        val categoryTpl = SignalFormatTemplateEntity(
            id = 2L,
            name = "Category Rule",
            scope = "category",
            channelName = null,
            category = "MCX",
            priority = 500,
            enabled = 1,
            source = "local_learned",
            sampleMessage = sample,
            templateJson = baseDraft.ruleSpec.toJsonString(),
            createdAt = now,
            updatedAt = now
        )
        val channelTpl = SignalFormatTemplateEntity(
            id = 3L,
            name = "Channel Rule",
            scope = "channel",
            channelName = "VIP Desk",
            category = "MCX",
            priority = 100,
            enabled = 1,
            source = "local_learned",
            sampleMessage = sample,
            templateJson = baseDraft.ruleSpec.toJsonString(),
            createdAt = now,
            updatedAt = now
        )

        val winChannel = CustomFormatTemplateEngine.parseWithTemplates(
            rawMessage = sample,
            channel = "VIP Desk",
            category = "MCX",
            templates = listOf(globalTpl, categoryTpl, channelTpl)
        )
        assertEquals("Channel Rule", winChannel?.template?.name)

        val winCategory = CustomFormatTemplateEngine.parseWithTemplates(
            rawMessage = sample,
            channel = "Another Channel",
            category = "MCX",
            templates = listOf(globalTpl, categoryTpl, channelTpl)
        )
        assertEquals("Category Rule", winCategory?.template?.name)

        val winGlobal = CustomFormatTemplateEngine.parseWithTemplates(
            rawMessage = sample,
            channel = "Another Channel",
            category = "Forex",
            templates = listOf(globalTpl, categoryTpl, channelTpl)
        )
        assertEquals("Global Rule", winGlobal?.template?.name)
    }

    @Test
    fun `Groq AI analyzer parses structured JSON and automatically fails over from 70b to 8b on HTTP 429`() = runBlocking {
        // Placeholder check
        val unconfigured = SignalFormatAiService(
            groqEndpoint = server.url("/openai/v1/chat/completions").toString(),
            groqKeyProvider = { "GROQ_API_KEY_DEFAULT_VALUE" }
        )
        assertFalse(unconfigured.isGroqConfigured())

        val configured = SignalFormatAiService(
            groqEndpoint = server.url("/openai/v1/chat/completions").toString(),
            groqKeyProvider = { "gsk_test_real_key_12345" }
        )
        assertTrue(configured.isGroqConfigured())

        val sampleMsg = """
            INSTRUMENT: CRUDE OIL COMEX
            ACTION => BUY
            ZONE: 81.70 / 81.00
            RISK: 78.50
            BOOK: 84.50 / 86.00
        """.trimIndent()

        val innerJson = JSONObject().apply {
            put("symbol", "USOIL")
            put("direction", "BUY")
            put("entry_mode", "limit")
            put("entry_1", 81.7)
            put("additional_entries", JSONArray(listOf(81.0)))
            put("stop_loss", 78.5)
            put("targets", JSONArray(listOf(84.5, 86.0)))
            put("offset_mode", "absolute")
            put("sl_offset_mode", "absolute")
            put("suggested_template_name", "COMEX Zone Layout")
            put("symbol_anchor", "INSTRUMENT")
            put("direction_anchor", "ACTION")
            put("entry_anchor", "ZONE")
            put("stop_loss_anchor", "RISK")
            put("targets_anchor", "BOOK")
            put("required_keywords", JSONArray(listOf("INSTRUMENT", "ZONE", "RISK", "BOOK")))
            put("explanation", "Parsed COMEX Crude Oil zone/risk/book layout.")
        }
        val groqPayload = JSONObject().apply {
            put(
                "choices",
                JSONArray().put(
                    JSONObject().put(
                        "message",
                        JSONObject().put("content", innerJson.toString())
                    )
                )
            )
        }

        // First call (openai/gpt-oss-120b) returns 429 rate-limited -> must fail over to openai/gpt-oss-20b
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .setBody("""{"error":{"message":"Rate limit reached for openai/gpt-oss-120b"}}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(groqPayload.toString())
        )

        val result = configured.analyzeSignalFormat(
            rawMessage = sampleMsg,
            category = "MCX",
            channel = "COMEX VIP",
            providerMode = "groq"
        )

        assertEquals(2, server.requestCount)
        val req1 = server.takeRequest()
        val req2 = server.takeRequest()
        assertEquals("Bearer gsk_test_real_key_12345", req1.getHeader("Authorization"))
        assertEquals("openai/gpt-oss-120b", JSONObject(req1.body.readUtf8()).getString("model"))
        assertEquals("openai/gpt-oss-20b", JSONObject(req2.body.readUtf8()).getString("model"))

        assertEquals("groq_ai", result.providerUsed)
        assertEquals("openai/gpt-oss-20b", result.modelUsed)
        assertEquals("USOIL", result.expectedFields.symbol)
        assertEquals("BUY", result.expectedFields.direction)
        assertEquals(81.7, result.expectedFields.entryPrice!!, 0.001)
        assertEquals(listOf(84.5, 86.0), result.expectedFields.targets)
        assertTrue("AI-generated draft should pass local round-trip verification", result.draft.verification.verified)
    }

    @Test
    fun `saving channel template immediately reparses matching needs_review signals protects manually_corrected and parses future messages`() = runBlocking {
        val trickyMsg1 = """
            CARD: SILVERM
            BIAS => LONG
            LADDER: 92500 / 92200
            INVALIDATION: 91800
            PAYOUT: 93200 / 93800
        """.trimIndent()

        val trickyMsgOtherChannel = """
            CARD: COPPER
            BIAS => SHORT
            LADDER: 860
            INVALIDATION: 875
            PAYOUT: 845
        """.trimIndent()

        val manualMsg = """
            CARD: GOLD
            BIAS => LONG
            LADDER: 72000
            INVALIDATION: 71500
            PAYOUT: 72800
        """.trimIndent()

        val now = TimeUtils.utcNowIso()

        // Ingest 3 messages with unfamiliar labels so built-in parser marks them needs_review / partial
        val (sig1Id, _) = ingestion.ingest(
            SourceNotificationRow(receivedAt = now, notificationTime = now, channel = "Alpha Desk", category = "MCX", message = trickyMsg1)
        )
        val (sigManualId, _) = ingestion.ingest(
            SourceNotificationRow(receivedAt = now, notificationTime = now, channel = "Alpha Desk", category = "MCX", message = manualMsg)
        )
        val (sigOtherId, _) = ingestion.ingest(
            SourceNotificationRow(receivedAt = now, notificationTime = now, channel = "Other Desk", category = "MCX", message = trickyMsgOtherChannel)
        )

        val id1 = requireNotNull(sig1Id)
        val idManual = requireNotNull(sigManualId)
        val idOther = requireNotNull(sigOtherId)

        // Ensure sig1 & sigOther are in needs_review and sigManual is manually_corrected with custom SL
        db.coreDao().updateSignalParsedFields(
            id = id1, symbol = null, direction = null, entryPrice = null,
            additionalEntries = "[]", stopLoss = null, targets = "[]",
            optionType = null, strikePrice = null, expiryDate = null,
            entryMode = "limit", parsingStatus = "needs_review", parsingConfidence = 0.2,
            manualReviewStatus = "required", parsingExplanation = "unparsed test", updatedAt = now
        )
        db.coreDao().updateSignalParsedFields(
            id = idOther, symbol = null, direction = null, entryPrice = null,
            additionalEntries = "[]", stopLoss = null, targets = "[]",
            optionType = null, strikePrice = null, expiryDate = null,
            entryMode = "limit", parsingStatus = "needs_review", parsingConfidence = 0.2,
            manualReviewStatus = "required", parsingExplanation = "unparsed test", updatedAt = now
        )
        db.coreDao().updateSignalParsedFields(
            id = idManual, symbol = "GOLD", direction = "BUY", entryPrice = 72000.0,
            additionalEntries = "[]", stopLoss = 70000.0, targets = "[72800.0]",
            optionType = null, strikePrice = null, expiryDate = null,
            entryMode = "limit", parsingStatus = "manually_corrected", parsingConfidence = 1.0,
            manualReviewStatus = "resolved", parsingExplanation = "manual override", updatedAt = now
        )

        val draft = CustomFormatTemplateEngine.learnFromExample(
            rawMessage = trickyMsg1,
            expected = ExpectedSignalFields(
                symbol = "SILVERM",
                direction = "BUY",
                entryPrice = 92500.0,
                additionalEntries = listOf(92200.0),
                stopLoss = 91800.0,
                targets = listOf(93200.0, 93800.0)
            ),
            category = "MCX",
            channel = "Alpha Desk"
        )
        assertTrue(draft.verification.verified)

        // Save channel-scoped template with immediate retroactive re-parse
        val saveRes = repo.saveFormatTemplateAndReparse(
            name = "Alpha Desk Card Layout",
            scope = "channel",
            channelName = "Alpha Desk",
            category = "MCX",
            source = "local_learned",
            sampleMessage = trickyMsg1,
            ruleSpec = draft.ruleSpec,
            explanation = draft.explanation,
            reparseMatchingNow = true
        )

        assertEquals(1, saveRes.reparsedCount)
        assertEquals(1, saveRes.fixedCount)

        // 1) Matching needs_review signal in Alpha Desk is fixed!
        val afterSig1 = db.coreDao().getSignalById(id1)!!
        assertEquals("parsed", afterSig1.parsingStatus)
        assertEquals("SILVERM", afterSig1.symbol)
        assertEquals("BUY", afterSig1.direction)
        assertEquals(92500.0, afterSig1.entryPrice!!, 0.001)
        assertEquals(91800.0, afterSig1.stopLoss!!, 0.001)

        // 2) Manually corrected signal in Alpha Desk was NEVER overwritten!
        val afterManual = db.coreDao().getSignalById(idManual)!!
        assertEquals("manually_corrected", afterManual.parsingStatus)
        assertEquals(70000.0, afterManual.stopLoss!!, 0.001)

        // 3) Signal in Other Desk was NOT touched by channel-scoped template!
        val afterOther = db.coreDao().getSignalById(idOther)!!
        assertEquals("needs_review", afterOther.parsingStatus)

        // 4) Future incoming message in Alpha Desk automatically matches the learned template & increments matchCount!
        val futureMsg = """
            CARD: ZINC
            BIAS => SHORT
            LADDER: 285.5
            INVALIDATION: 289.0
            PAYOUT: 281.0 / 278.0
        """.trimIndent()
        val futureNow = TimeUtils.utcNowIso()
        val (futureSigId, _) = ingestion.ingest(
            SourceNotificationRow(receivedAt = futureNow, notificationTime = futureNow, channel = "Alpha Desk", category = "MCX", message = futureMsg)
        )
        val futureSig = db.coreDao().getSignalById(requireNotNull(futureSigId))!!
        assertEquals("parsed", futureSig.parsingStatus)
        assertEquals("ZINC", futureSig.symbol)
        assertEquals("SELL", futureSig.direction)
        assertEquals(285.5, futureSig.entryPrice!!, 0.001)
        assertEquals(289.0, futureSig.stopLoss!!, 0.001)

        val updatedTemplate = db.formatTemplateDao().getTemplateById(saveRes.template.id)!!
        assertTrue("Expected match_count >= 1 after live ingestion", updatedTemplate.matchCount >= 1)
    }

    @Test
    fun `offline on-device smart analyzer parses custom anchors and relative point targets with zero network calls`() = runBlocking {
        val ai = SignalFormatAiService(
            groqKeyProvider = { "GROQ_API_KEY_DEFAULT_VALUE" },
            runtimeCredentialsProvider = { RuntimeAiCredentials() }
        )

        val customLayout = """
            ⚡ CARD: SILVERM
            BIAS => LONG
            LADDER: 92500 / 92200
            INVALIDATION: 91800
            PAYOUT: 93200 / 93800
        """.trimIndent()

        val res1 = ai.analyzeSignalFormat(
            rawMessage = customLayout,
            category = "MCX",
            channel = "Local Offline Desk",
            providerMode = "on_device"
        )
        assertEquals("on_device_smart", res1.providerUsed)
        assertEquals("SILVERM", res1.expectedFields.symbol)
        assertEquals("BUY", res1.expectedFields.direction)
        assertEquals(92500.0, res1.expectedFields.entryPrice!!, 0.001)
        assertEquals(listOf(92200.0), res1.expectedFields.additionalEntries)
        assertEquals(91800.0, res1.expectedFields.stopLoss!!, 0.001)
        assertEquals(listOf(93200.0, 93800.0), res1.expectedFields.targets)
        assertTrue("Expected verified offline template: ${res1.draft.verification.summary}", res1.draft.verification.verified)
        assertEquals(0, server.requestCount)

        val pointMsg = """
            SELL BANKNIFTY 64900 65200
            TARGET 700 1300 2000 POINT
            STOPLOSS 65850
        """.trimIndent()

        val res2 = ai.analyzeSignalFormat(
            rawMessage = pointMsg,
            category = "MCX",
            channel = "Points Desk",
            providerMode = "on_device"
        )
        assertEquals("on_device_smart", res2.providerUsed)
        assertEquals("BANKNIFTY", res2.expectedFields.symbol)
        assertEquals("SELL", res2.expectedFields.direction)
        assertEquals("points_from_entry1", res2.expectedFields.offsetMode)
        assertEquals(64900.0, res2.expectedFields.entryPrice!!, 0.001)
        assertEquals(listOf(64200.0, 63600.0, 62900.0), res2.expectedFields.targets)
        assertEquals(65850.0, res2.expectedFields.stopLoss!!, 0.001)
        assertTrue(res2.draft.verification.verified)

        val selfTest = ai.testProviderConnection("on_device")
        assertTrue("Offline self-test must pass", selfTest.ok)
        assertEquals("on_device_smart", selfTest.provider)
    }

    @Test
    fun `direct Gemini REST API uses encrypted device key fails over to flash-lite on HTTP 429 and verifies draft`() = runBlocking {
        val ai = SignalFormatAiService(
            geminiDirectBaseUrl = server.url("/v1beta").toString().trimEnd('/'),
            groqKeyProvider = { "GROQ_API_KEY_DEFAULT_VALUE" },
            runtimeCredentialsProvider = {
                RuntimeAiCredentials(
                    geminiDeviceApiKey = "AIzaSy_local_device_test_key",
                    geminiDirectModel = "gemini-2.5-flash"
                )
            }
        )

        val innerJson = JSONObject().apply {
            put("symbol", "GOLD")
            put("direction", "BUY")
            put("entry_mode", "limit")
            put("entry_1", 72500.0)
            put("additional_entries", JSONArray(listOf(72300.0)))
            put("stop_loss", 71900.0)
            put("targets", JSONArray(listOf(73000.0, 73500.0)))
            put("offset_mode", "absolute")
            put("sl_offset_mode", "absolute")
            put("suggested_template_name", "Gold Direct Layout")
            put("symbol_anchor", "SCRIPT")
            put("direction_anchor", "SIDE")
            put("entry_anchor", "ZONE")
            put("stop_loss_anchor", "RISK")
            put("targets_anchor", "BOOK")
            put("required_keywords", JSONArray(listOf("SCRIPT", "ZONE", "RISK", "BOOK")))
            put("explanation", "Parsed via Direct Gemini REST key.")
        }
        val geminiEnvelope = JSONObject().apply {
            put(
                "candidates",
                JSONArray().put(
                    JSONObject().put(
                        "content",
                        JSONObject().put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", innerJson.toString()))
                        )
                    )
                )
            )
        }

        // Stale saved gemini-2.5-flash must auto-upgrade to gemini-3.5-flash-lite, and on HTTP 429 fail over to gemini-4-hydrogen
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"message":"Quota exceeded"}}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody(geminiEnvelope.toString()))

        val sample = """
            SCRIPT: GOLD
            SIDE: BUY
            ZONE: 72500 / 72300
            RISK: 71900
            BOOK: 73000 / 73500
        """.trimIndent()

        val result = ai.analyzeSignalFormat(
            rawMessage = sample,
            category = "MCX",
            channel = "Sideload Phone",
            providerMode = "gemini_direct"
        )

        assertEquals(2, server.requestCount)
        val req1 = server.takeRequest()
        val req2 = server.takeRequest()
        assertEquals("AIzaSy_local_device_test_key", req1.getHeader("x-goog-api-key"))
        assertTrue("Expected auto-upgraded primary gemini-3.5-flash-lite, got ${req1.path}", req1.path!!.contains("gemini-3.5-flash-lite:generateContent"))
        assertTrue("Expected fallback gemini-4-hydrogen, got ${req2.path}", req2.path!!.contains("gemini-4-hydrogen:generateContent"))
        assertEquals("gemini_direct", result.providerUsed)
        assertEquals("gemini-4-hydrogen", result.modelUsed)
        assertEquals("GOLD", result.expectedFields.symbol)
        assertTrue(result.draft.verification.verified)
    }

    @Test
    fun `local LAN OpenAI-compatible LLM retries without response_format on HTTP 400 and blocks public cleartext HTTP`() = runBlocking {
        // 1) Localhost / LAN HTTP endpoint works and retries cleanly when response_format is rejected
        val localUrl = server.url("").toString().trimEnd('/')
        val ai = SignalFormatAiService(
            groqKeyProvider = { "GROQ_API_KEY_DEFAULT_VALUE" },
            runtimeCredentialsProvider = {
                RuntimeAiCredentials(
                    localLlmEnabled = true,
                    localLlmBaseUrl = localUrl,
                    localLlmModel = "qwen2.5:7b"
                )
            }
        )

        val innerJson = JSONObject().apply {
            put("symbol", "COPPER")
            put("direction", "SELL")
            put("entry_mode", "limit")
            put("entry_1", 865.0)
            put("additional_entries", JSONArray())
            put("stop_loss", 878.0)
            put("targets", JSONArray(listOf(852.0, 845.0)))
            put("offset_mode", "absolute")
            put("sl_offset_mode", "absolute")
            put("suggested_template_name", "Ollama Copper Layout")
            put("symbol_anchor", "ASSET")
            put("direction_anchor", "BIAS")
            put("entry_anchor", "ENTRY")
            put("stop_loss_anchor", "STOP")
            put("targets_anchor", "EXIT")
            put("required_keywords", JSONArray(listOf("ASSET", "ENTRY", "STOP", "EXIT")))
            put("explanation", "Parsed by local Ollama.")
        }
        val ollamaResponse = JSONObject().apply {
            put(
                "choices",
                JSONArray().put(
                    JSONObject().put(
                        "message",
                        JSONObject().put("content", "```json\n${innerJson}\n```")
                    )
                )
            )
        }

        // First request includes response_format -> simulated local model rejects with 400; retry omits response_format and succeeds!
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"response_format not supported"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody(ollamaResponse.toString()))

        val msg = """
            ASSET: COPPER
            BIAS: SELL
            ENTRY: 865
            STOP: 878
            EXIT: 852 / 845
        """.trimIndent()

        val res = ai.analyzeSignalFormat(
            rawMessage = msg,
            category = "MCX",
            channel = "LAN Ollama",
            providerMode = "local_llm"
        )

        assertEquals(2, server.requestCount)
        val firstReq = server.takeRequest()
        val secondReq = server.takeRequest()
        assertEquals("/v1/chat/completions", firstReq.path)
        assertTrue(firstReq.body.readUtf8().contains("response_format"))
        assertFalse(secondReq.body.readUtf8().contains("response_format"))
        assertEquals("local_llm", res.providerUsed)
        assertEquals("qwen2.5:7b", res.modelUsed)
        assertEquals("COPPER", res.expectedFields.symbol)
        assertEquals("SELL", res.expectedFields.direction)
        assertTrue(res.draft.verification.verified)

        // 2) Public cleartext HTTP host MUST be rejected by transport security guard
        val unsafePublicAi = SignalFormatAiService(
            runtimeCredentialsProvider = {
                RuntimeAiCredentials(
                    localLlmEnabled = true,
                    localLlmBaseUrl = "http://public-llm.example.com:8080",
                    localLlmModel = "llama3.2"
                )
            }
        )
        val unsafeTest = unsafePublicAi.testProviderConnection("local_llm")
        assertFalse("Public non-LAN cleartext HTTP must be blocked", unsafeTest.ok)
        assertTrue(
            "Expected HTTPS security error detail, got: ${unsafeTest.detail}",
            unsafeTest.detail.contains("HTTPS", ignoreCase = true) || unsafeTest.detail.contains("LAN", ignoreCase = true)
        )
    }

    @Test
    fun `encrypted device SecretStore Groq key overrides build default and auto mode gracefully falls back to offline smart`() = runBlocking {
        // Verify saving encrypted device keys via FormatTemplateRepository persists cleanly in SecretStore + Room
        val savedAvail = repo.formatTemplates.saveLocalAiProviderConfig(
            provider = "groq_ai",
            apiKey = "gsk_saved_on_device_keystore_999",
            model = "openai/gpt-oss-20b"
        )
        assertTrue(savedAvail.groqConfigured)
        assertEquals("device_keystore", savedAvail.groqSource)
        assertEquals("openai/gpt-oss-20b", savedAvail.groqModel)

        val gemAvail = repo.formatTemplates.saveLocalAiProviderConfig(
            provider = "gemini_ai",
            apiKey = "AIzaSy_saved_in_keystore_777",
            model = "gemini-3.5-flash-lite"
        )
        assertTrue(gemAvail.geminiDeviceKeyConfigured)
        assertEquals("gemini-3.5-flash-lite", gemAvail.geminiDirectModel)

        val clearedGem = repo.formatTemplates.saveLocalAiProviderConfig(
            provider = "gemini_ai",
            clearApiKey = true
        )
        assertFalse(clearedGem.geminiDeviceKeyConfigured)

        // Verify resilient "auto" fallback: when all cloud & LAN endpoints fail/unavailable (e.g. offline sideloaded phone),
        // auto mode still returns a verified result via on_device_smart instead of crashing!
        repeat(6) {
            server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":"unavailable"}"""))
        }
        val resilientAuto = SignalFormatAiService(
            groqEndpoint = server.url("/openai/v1/chat/completions").toString(),
            groqKeyProvider = { "gsk_offline_phone_test" },
            runtimeCredentialsProvider = { RuntimeAiCredentials() }
        )

        val sample = """
            INSTRUMENT: ZINC
            ACTION => BUY
            ZONE: 280 / 278
            RISK: 274
            BOOK: 286 / 291
        """.trimIndent()

        val autoResult = resilientAuto.analyzeSignalFormat(
            rawMessage = sample,
            category = "MCX",
            channel = "Offline Auto Test",
            providerMode = "auto"
        )
        assertEquals("on_device_smart", autoResult.providerUsed)
        assertEquals("ZINC", autoResult.expectedFields.symbol)
        assertEquals("BUY", autoResult.expectedFields.direction)
        assertEquals(280.0, autoResult.expectedFields.entryPrice!!, 0.001)
        assertTrue(autoResult.draft.verification.verified)
    }

    @Test
    fun `Groq dynamically discovers live models when static candidates return HTTP 404 and category channel filter isolates channels`() = runBlocking {
        // 1) All 5 static Groq candidates return 404 -> must call GET /openai/v1/models and use discovered model
        repeat(5) {
            server.enqueue(
                MockResponse()
                    .setResponseCode(404)
                    .setBody("""{"error":{"message":"The model does not exist or you do not have access to it."}}""")
            )
        }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"data":[{"id":"whisper-large-v3"},{"id":"qwen/qwen4-next-32b"}]}""")
        )
        val innerJson = JSONObject().apply {
            put("symbol", "XAUUSD")
            put("direction", "BUY")
            put("entry_mode", "limit")
            put("entry_1", 3685.0)
            put("additional_entries", JSONArray())
            put("stop_loss", 3675.0)
            put("targets", JSONArray(listOf(3692.0, 3696.0)))
            put("offset_mode", "absolute")
            put("sl_offset_mode", "absolute")
            put("suggested_template_name", "Forex XAUUSD")
            put("explanation", "Discovered live Groq model.")
        }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    JSONObject().put(
                        "choices",
                        JSONArray().put(
                            JSONObject().put("message", JSONObject().put("content", innerJson.toString()))
                        )
                    ).toString()
                )
        )

        val ai = SignalFormatAiService(
            groqEndpoint = server.url("/openai/v1/chat/completions").toString(),
            groqKeyProvider = { "gsk_dynamic_discovery_key" }
        )
        val res = ai.analyzeSignalFormat(
            rawMessage = "BUY XAUUSD 3685\nSL 3675\nTP 3692 3696",
            category = "Forex",
            channel = "Agility Forex",
            providerMode = "groq"
        )
        assertEquals("groq_ai", res.providerUsed)
        assertEquals("qwen/qwen4-next-32b", res.modelUsed)
        assertEquals("XAUUSD", res.expectedFields.symbol)

        // 2) Verify category channel filtering returns ONLY channels for the chosen category
        val now = TimeUtils.utcNowIso()
        ingestion.ingest(SourceNotificationRow(receivedAt = now, notificationTime = now, channel = "Agility Forex", category = "Forex", message = "BUY XAUUSD 3685 SL 3675 TP 3692"))
        ingestion.ingest(SourceNotificationRow(receivedAt = now, notificationTime = now, channel = "COMMODITY ALPHA", category = "MCX", message = "BUY GOLD 72500 SL 72100 TP 72900"))
        ingestion.ingest(SourceNotificationRow(receivedAt = now, notificationTime = now, channel = "CRYPTO MONK", category = "Crypto", message = "BUY BTCUSDT 95000 SL 94000 TP 97000"))

        val forexChannels = repo.getFilters("Forex").second
        assertEquals(listOf("Agility Forex"), forexChannels)
        val mcxChannels = repo.getFilters("MCX").second
        assertEquals(listOf("COMMODITY ALPHA"), mcxChannels)
    }

    @Test
    fun `Quick Fix Save and Learn merges two samples for same channel into one template with aiHints preserved`() = runBlocking {
        val now = TimeUtils.utcNowIso()
        // Disable 1:1 RR here so target anchors validate exact extracted values cleanly
        repo.saveSettings(mapOf("forex_rr_1to1_enabled" to "false"))

        val msg1 = """
            XAUUSD BUY @ 3650
            INVAL: 3640
            TP1: 3670
        """.trimIndent()
        val msg2 = """
            SELL GBPUSD 1.2800
            INVAL: 1.2850
            GOAL: 1.2720
        """.trimIndent()

        val (sig1Id, _) = ingestion.ingest(
            SourceNotificationRow(receivedAt = now, notificationTime = now, channel = "Alpha FX", category = "Forex", message = msg1, notificationId = "afx-1")
        )
        val (sig2Id, _) = ingestion.ingest(
            SourceNotificationRow(receivedAt = now, notificationTime = now, channel = "Alpha FX", category = "Forex", message = msg2, notificationId = "afx-2")
        )
        requireNotNull(sig1Id)
        requireNotNull(sig2Id)

        val hints1 = TemplateAnchorHints(
            stopLossAnchor = "INVAL",
            targetsAnchor = "TP1",
            requiredKeywords = listOf("INVAL", "TP1")
        )
        val res1 = repo.learnFormatFromQuickFix(
            signalId = sig1Id,
            edit = SignalEditPayload(
                symbol = "XAUUSD",
                hasSymbol = true,
                direction = "BUY",
                hasDirection = true,
                entryPrice = 3650.0,
                hasEntryPrice = true,
                stopLoss = 3640.0,
                hasStopLoss = true,
                targets = listOf(3670.0)
            ),
            templateName = "Alpha FX Format",
            scope = "channel",
            offsetMode = "absolute",
            reparseMatchingNow = false,
            aiHints = hints1
        )
        assertNotNull(res1)

        val hints2 = TemplateAnchorHints(
            stopLossAnchor = "INVAL",
            targetsAnchor = "GOAL",
            requiredKeywords = listOf("INVAL", "GOAL")
        )
        val res2 = repo.learnFormatFromQuickFix(
            signalId = sig2Id,
            edit = SignalEditPayload(
                symbol = "GBPUSD",
                hasSymbol = true,
                direction = "SELL",
                hasDirection = true,
                entryPrice = 1.2800,
                hasEntryPrice = true,
                stopLoss = 1.2850,
                hasStopLoss = true,
                targets = listOf(1.2720)
            ),
            templateName = "Alpha FX Format 2",
            scope = "channel",
            offsetMode = "absolute",
            reparseMatchingNow = false,
            aiHints = hints2
        )
        assertNotNull(res2)

        // Must merge into ONE channel template rather than inserting duplicates
        val allTemplates = db.formatTemplateDao().getAllTemplates().filter { it.channelName == "Alpha FX" }
        assertEquals(1, allTemplates.size)
        assertEquals(res1!!.template.id, res2!!.template.id)

        val mergedSpec = FormatTemplateRuleSpec.fromJsonString(allTemplates.first().templateJson)
        assertEquals(listOf("INVAL"), mergedSpec.requiredKeywords)
        val targetAnchors = mergedSpec.targetsRule?.allAnchors().orEmpty().map { it.uppercase() }
        assertTrue("Expected TP1 in merged target anchors: $targetAnchors", "TP1" in targetAnchors)
        assertTrue("Expected GOAL in merged target anchors: $targetAnchors", "GOAL" in targetAnchors)
        assertTrue("Expected both BUY <SYM> and <SYM> BUY patterns", (mergedSpec.symbolRule?.allRegexes()?.size ?: 0) >= 2)

        // Test live parsing of BOTH <SYMBOL> BUY ... GOAL: and SELL <SYMBOL> ... TP1: using the single merged template
        val liveSymFirst = """
            EURUSD BUY 1.0900
            INVAL: 1.0860
            GOAL: 1.0980
        """.trimIndent()
        val parsedSymFirst = repo.formatTemplates.parseMessage(liveSymFirst, "Alpha FX", "Forex")
        assertNotNull(parsedSymFirst.matchedTemplateId)
        assertEquals("EURUSD", parsedSymFirst.signals.first().symbol)
        assertEquals("BUY", parsedSymFirst.signals.first().direction)
        assertEquals(listOf(1.0980), parsedSymFirst.signals.first().targets)

        val liveDirFirst = """
            SELL USDJPY 152.50
            INVAL: 153.10
            TP1: 151.40
        """.trimIndent()
        val parsedDirFirst = repo.formatTemplates.parseMessage(liveDirFirst, "Alpha FX", "Forex")
        assertNotNull(parsedDirFirst.matchedTemplateId)
        assertEquals("USDJPY", parsedDirFirst.signals.first().symbol)
        assertEquals("SELL", parsedDirFirst.signals.first().direction)
        assertEquals(listOf(151.40), parsedDirFirst.signals.first().targets)
    }
}
