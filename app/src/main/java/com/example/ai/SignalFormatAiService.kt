package com.example.ai

import android.util.Log
import com.example.BuildConfig
import com.example.domain.parser.CustomFormatTemplateEngine
import com.example.domain.parser.ExpectedSignalFields
import com.example.domain.parser.LearnedTemplateDraft
import com.example.domain.parser.TemplateAnchorHints
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit

private const val TAG = "SignalFormatAi"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L
private const val GROQ_PLACEHOLDER = "GROQ_API_KEY_DEFAULT_VALUE"
private const val GROQ_DEFAULT_ENDPOINT = "https://api.groq.com/openai/v1/chat/completions"
private const val GEMINI_DIRECT_DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
private const val DEFAULT_GEMINI_DIRECT_MODEL = "gemini-3.5-flash-lite"
private const val FALLBACK_GEMINI_DIRECT_MODEL = "gemini-4-hydrogen"
private const val DEFAULT_GROQ_MODEL = "openai/gpt-oss-120b"
private const val FALLBACK_GROQ_MODEL = "openai/gpt-oss-20b"
private val GROQ_EXTRA_FALLBACK_MODELS = listOf(
    "qwen/qwen3.8-27b",
    "llama-3.3-70b-versatile",
    "llama-3.1-8b-instant"
)
private val DEPRECATED_GEMINI_DIRECT_DEFAULTS = setOf(
    "gemini-2.5-flash",
    "gemini-2.5-flash-lite",
    "gemini-2.0-flash",
    "gemini-1.5-flash"
)
private val DEPRECATED_GROQ_DEFAULTS = setOf(
    "llama-3.3-70b-versatile",
    "llama-3.1-8b-instant",
    "llama3-70b-8192",
    "llama3-8b-8192"
)

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded"
)

data class RuntimeAiCredentials(
    val geminiDeviceApiKey: String = "",
    val geminiDirectModel: String = DEFAULT_GEMINI_DIRECT_MODEL,
    val groqDeviceApiKey: String = "",
    val groqModel: String = DEFAULT_GROQ_MODEL,
    val localLlmEnabled: Boolean = false,
    val localLlmBaseUrl: String = "",
    val localLlmModel: String = "llama3.2",
    val localLlmApiKey: String = ""
)

data class AiFormatAnalysisResult(
    val expectedFields: ExpectedSignalFields,
    val anchorHints: TemplateAnchorHints,
    val draft: LearnedTemplateDraft,
    val suggestedName: String,
    val explanation: String,
    val providerUsed: String, // "gemini_ai" | "gemini_direct" | "groq_ai" | "local_llm" | "on_device_smart"
    val modelUsed: String
)

data class AiProviderAvailability(
    val geminiAvailable: Boolean,
    val groqConfigured: Boolean,
    val defaultProvider: String,
    val geminiDeviceKeyConfigured: Boolean = false,
    val geminiDirectModel: String = DEFAULT_GEMINI_DIRECT_MODEL,
    val groqSource: String = "none", // "device_keystore" | "build_config" | "none"
    val groqModel: String = DEFAULT_GROQ_MODEL,
    val localLlmEnabled: Boolean = false,
    val localLlmConfigured: Boolean = false,
    val localLlmBaseUrl: String = "",
    val localLlmModel: String = "llama3.2",
    val onDeviceSmartAvailable: Boolean = true
)

data class AiProviderTestResult(
    val ok: Boolean,
    val provider: String,
    val model: String,
    val latencyMs: Long,
    val detail: String
)

/**
 * Local-Device & Cloud Unified AI Format Analyzer supporting:
 * 1. Gemini AI via Firebase AI Logic (gemini-4-hydrogen -> gemini-3.5-flash-lite with App Check)
 * 2. Direct Gemini REST API using optional encrypted on-device user key (works on sideloaded local Debug APKs)
 * 3. Groq API (on-device encrypted key first, fallback to BuildConfig.GROQ_API_KEY)
 * 4. Local / On-LAN OpenAI-Compatible LLM (Ollama, LM Studio, Termux/llama.cpp server)
 * 5. 100% Offline On-Device Smart Structural Analyzer (zero network, zero keys)
 */
class SignalFormatAiService(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build(),
    private val groqEndpoint: String = GROQ_DEFAULT_ENDPOINT,
    private val geminiDirectBaseUrl: String = GEMINI_DIRECT_DEFAULT_BASE_URL,
    private val groqKeyProvider: () -> String = { readGroqApiKeySafely() },
    private val runtimeCredentialsProvider: suspend () -> RuntimeAiCredentials = { RuntimeAiCredentials() }
) {

    private val systemPromptText = """
        You are an expert trading signal parser for Indian Options (Nifty/BankNifty/Sensex/Stocks CE/PE), MCX commodities (Gold, Silver, Crude Oil, Natural Gas, Copper, Zinc, Lead, Aluminium, plus COMEX USD calls), Forex (XAUUSD, EURUSD, USOIL, GBPUSD, etc.), and Crypto futures.
        Analyze the raw Telegram trading signal message and extract:
        1) Exact trade fields (symbol, direction BUY or SELL, entry_mode limit or market_now, entry_1, additional_entries, stop_loss, targets, offset_mode, sl_offset_mode, option_type CE/PE, strike_price, expiry_date).
        2) Reusable label anchors (short label text appearing right before each field in the message, e.g. "TARGET", "STOPLOSS", "CMP", "RISK", "BOOK") and 1-4 structural keywords (excluding symbol/prices) so the app can parse future messages in the same layout offline.
        Rules:
        - If targets are given as points/pips offsets (e.g. "TARGET 70 100 150 POINT"), set offset_mode to "points_from_entry1" (or "pips_from_entry1") AND return the final computed absolute target prices in "targets" (for BUY: entry_1 + offset; for SELL: entry_1 - offset).
        - If stop_loss is given as points/pips offset, set sl_offset_mode accordingly and return the final computed absolute stop_loss.
        - Normalize COMEX & Forex symbols: "CRUDE OIL COMEX" -> "USOIL", "GOLD COMEX" -> "XAUUSD", "SILVER COMEX" -> "XAGUSD". When the category is Forex (or an international/spot Forex signal), ALWAYS normalize plain "GOLD", "XAU", or "XAU/USD" to "XAUUSD", "SILVER"/"XAG" to "XAGUSD", and "US OIL"/"WTI" to "USOIL". Keep "GOLD" as "GOLD" only for Indian MCX signals.
        - Never invent numbers that are not in the message or derivable from offset math.
        - Return valid JSON strictly matching the requested schema.
    """.trimIndent()

    private val openAiJsonSchemaHint = """
        Respond ONLY with a single raw JSON object (no markdown fences) using these exact keys:
        {"symbol": string|null, "direction": "BUY"|"SELL", "entry_mode": "limit"|"market_now", "entry_1": number|null, "additional_entries": number[], "stop_loss": number|null, "targets": number[], "offset_mode": "absolute"|"points_from_entry1"|"pips_from_entry1", "sl_offset_mode": "absolute"|"points_from_entry1"|"pips_from_entry1", "option_type": "CE"|"PE"|null, "strike_price": number|null, "expiry_date": string|null, "suggested_template_name": string, "symbol_anchor": string|null, "direction_anchor": string|null, "entry_anchor": string|null, "stop_loss_anchor": string|null, "targets_anchor": string|null, "required_keywords": string[], "explanation": string}
    """.trimIndent()

    private val responseSchema: Schema = Schema.obj(
        properties = mapOf(
            "symbol" to Schema.string(description = "Normalized instrument symbol, e.g. GOLD, CRUDEOIL, USOIL, XAUUSD, NIFTY, BTCUSDT", nullable = true),
            "direction" to Schema.enumeration(values = listOf("BUY", "SELL"), description = "Trade direction"),
            "entry_mode" to Schema.enumeration(values = listOf("limit", "market_now"), description = "Whether entry uses explicit limit prices or market/CMP now"),
            "entry_1" to Schema.double(description = "Primary entry price", nullable = true),
            "additional_entries" to Schema.array(items = Schema.double(), description = "Secondary/DCA entry prices if given"),
            "stop_loss" to Schema.double(description = "Final absolute stop loss price", nullable = true),
            "targets" to Schema.array(items = Schema.double(), description = "Ordered list of final absolute target prices (TP1..TPn)"),
            "offset_mode" to Schema.enumeration(
                values = listOf("absolute", "points_from_entry1", "pips_from_entry1"),
                description = "Whether targets in raw message were written as absolute prices, points from entry_1, or pips from entry_1"
            ),
            "sl_offset_mode" to Schema.enumeration(
                values = listOf("absolute", "points_from_entry1", "pips_from_entry1"),
                description = "Whether stop loss in raw message was written as absolute price, points, or pips"
            ),
            "option_type" to Schema.string(description = "CE or PE for options, null otherwise", nullable = true),
            "strike_price" to Schema.double(description = "Option strike price if applicable", nullable = true),
            "expiry_date" to Schema.string(description = "Contract expiry date if present in message", nullable = true),
            "suggested_template_name" to Schema.string(description = "Short human-friendly name for this reusable format template"),
            "symbol_anchor" to Schema.string(description = "Label text immediately before symbol, if any", nullable = true),
            "direction_anchor" to Schema.string(description = "Label text immediately before BUY/SELL, if any", nullable = true),
            "entry_anchor" to Schema.string(description = "Label text immediately before entry price, e.g. CMP or ENTRY", nullable = true),
            "stop_loss_anchor" to Schema.string(description = "Label text immediately before SL, e.g. STOPLOSS or RISK", nullable = true),
            "targets_anchor" to Schema.string(description = "Label text immediately before targets, e.g. TARGET or BOOK", nullable = true),
            "required_keywords" to Schema.array(items = Schema.string(), description = "1 to 4 structural keywords common to this channel format (excluding symbol and prices)"),
            "explanation" to Schema.string(description = "Concise 1-sentence summary of how the message was parsed")
        ),
        optionalProperties = listOf(
            "symbol", "entry_1", "stop_loss", "option_type", "strike_price", "expiry_date",
            "symbol_anchor", "direction_anchor", "entry_anchor", "stop_loss_anchor", "targets_anchor"
        )
    )

    private fun buildGeminiModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            systemInstruction = content { text(systemPromptText) },
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = this@SignalFormatAiService.responseSchema
                maxOutputTokens = 4096
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )

    private val primaryGeminiModel by lazy {
        // gemini-4-hydrogen defaults to HIGH and rejects MINIMAL; LOW minimizes latency safely.
        buildGeminiModel(modelName = "gemini-4-hydrogen", level = ThinkingLevel.LOW)
    }

    private val fallbackGeminiModel by lazy {
        buildGeminiModel(modelName = "gemini-3.5-flash-lite", level = ThinkingLevel.MINIMAL)
    }

    fun isGroqConfigured(): Boolean {
        val key = groqKeyProvider().trim()
        return isValidApiKey(key)
    }

    suspend fun getAvailability(defaultProvider: String = "auto"): AiProviderAvailability {
        val creds = runCatching { runtimeCredentialsProvider() }.getOrDefault(RuntimeAiCredentials())
        val deviceGroq = isValidApiKey(creds.groqDeviceApiKey)
        val buildGroq = isGroqConfigured()
        val groqSource = when {
            deviceGroq -> "device_keystore"
            buildGroq -> "build_config"
            else -> "none"
        }
        val localConfigured = creds.localLlmBaseUrl.trim().isNotEmpty()
        val effectiveGeminiModel = normalizeGeminiDirectModel(creds.geminiDirectModel)
        val effectiveGroqModel = normalizeGroqModel(creds.groqModel)
        return AiProviderAvailability(
            geminiAvailable = true,
            groqConfigured = deviceGroq || buildGroq,
            defaultProvider = defaultProvider.ifBlank { "auto" },
            geminiDeviceKeyConfigured = isValidApiKey(creds.geminiDeviceApiKey),
            geminiDirectModel = effectiveGeminiModel,
            groqSource = groqSource,
            groqModel = effectiveGroqModel,
            localLlmEnabled = creds.localLlmEnabled && localConfigured,
            localLlmConfigured = localConfigured,
            localLlmBaseUrl = creds.localLlmBaseUrl.trim(),
            localLlmModel = creds.localLlmModel.ifBlank { "llama3.2" },
            onDeviceSmartAvailable = true
        )
    }

    /**
     * Analyzes a raw signal message using the requested provider mode:
     * - "auto": Firebase AI Logic -> Device Gemini Key -> Groq -> Local/LAN LLM -> On-Device Offline Smart
     * - "groq_first": Groq -> Gemini (Firebase / Device Key) -> Local/LAN LLM -> On-Device Offline Smart
     * - "gemini": Firebase AI Logic (falls back to Device Gemini Key if saved on local debug device)
     * - "gemini_direct": Direct Gemini REST API with device-stored encrypted key (no App Check required)
     * - "groq": Groq API (device key first, then BuildConfig)
     * - "local_llm": Local / LAN OpenAI-compatible server (Ollama, LM Studio, Termux llama.cpp)
     * - "on_device": 100% offline on-device smart structural analyzer (zero network, zero keys)
     */
    suspend fun analyzeSignalFormat(
        rawMessage: String,
        category: String = "",
        channel: String = "",
        providerMode: String = "auto"
    ): AiFormatAnalysisResult {
        val cleaned = rawMessage.trim()
        require(cleaned.isNotEmpty()) { "Signal message is empty." }
        val userPrompt = buildUserPrompt(cleaned, category, channel)
        val normalizedMode = providerMode.trim().lowercase(Locale.US).ifBlank { "auto" }
        val creds = runCatching { runtimeCredentialsProvider() }.getOrDefault(RuntimeAiCredentials())

        if (normalizedMode == "on_device" || normalizedMode == "local_offline") {
            return runOnDeviceSmartAnalyzer(cleaned, category, channel, fallbackNote = null)
        }

        val outcome: Triple<JSONObject, String, String>? = when (normalizedMode) {
            "gemini_direct" -> callGeminiDirectRestWithFailover(userPrompt, creds)
            "gemini" -> callGeminiFirebaseOrDeviceKey(userPrompt, creds)
            "groq" -> callGroqWithFailover(userPrompt, creds)
            "local_llm" -> callLocalLlmEndpoint(userPrompt, creds)
            "groq_first" -> runAutoFallbackChain(
                userPrompt = userPrompt,
                creds = creds,
                order = listOf("groq", "gemini_firebase", "gemini_direct", "local_llm")
            ).first
            else -> runAutoFallbackChain(
                userPrompt = userPrompt,
                creds = creds,
                order = listOf("gemini_firebase", "gemini_direct", "groq", "local_llm")
            ).first
        }

        if (outcome != null) {
            val (jsonObj, providerUsed, modelUsed) = outcome
            return parseAiResponseIntoDraft(
                json = jsonObj,
                rawMessage = cleaned,
                category = category,
                channel = channel,
                providerUsed = providerUsed,
                modelUsed = modelUsed
            )
        }

        // Only reachable in auto / groq_first when every configured cloud/LAN provider failed or wasn't configured
        return runOnDeviceSmartAnalyzer(
            rawMessage = cleaned,
            category = category,
            channel = channel,
            fallbackNote = "Analyzed offline on-device (cloud AI unavailable on this device — add a Gemini/Groq key or Ollama URL in Integrations for cloud/LLM AI)."
        )
    }

    /**
     * Live connection test for any AI provider configured on the local device.
     */
    suspend fun testProviderConnection(provider: String): AiProviderTestResult {
        val norm = provider.trim().lowercase(Locale.US)
        val creds = runCatching { runtimeCredentialsProvider() }.getOrDefault(RuntimeAiCredentials())
        val samplePrompt = buildUserPrompt(
            rawMessage = "BUY GOLD 72500\nSL 72100\nTARGET 72900 73300",
            category = "MCX",
            channel = "Health Check"
        )
        val started = System.currentTimeMillis()
        return try {
            val (_, usedProvider, usedModel) = when (norm) {
                "on_device", "local_offline" -> {
                    val smart = runOnDeviceSmartAnalyzer("BUY GOLD 72500\nSL 72100\nTARGET 72900 73300", "MCX", "Health Check", null)
                    val elapsed = System.currentTimeMillis() - started
                    return AiProviderTestResult(
                        ok = smart.draft.verification.verified,
                        provider = "on_device_smart",
                        model = smart.modelUsed,
                        latencyMs = elapsed,
                        detail = "On-device offline analyzer verified (${smart.expectedFields.symbol} ${smart.expectedFields.direction})."
                    )
                }
                "gemini_direct", "gemini_ai" -> callGeminiDirectRestWithFailover(samplePrompt, creds)
                "firebase_gemini" -> callGeminiFirebaseWithFailover(samplePrompt)
                "groq", "groq_ai" -> callGroqWithFailover(samplePrompt, creds)
                "local_llm" -> callLocalLlmEndpoint(samplePrompt, creds)
                else -> throw IllegalArgumentException("Unknown AI provider: $provider")
            }
            val elapsed = System.currentTimeMillis() - started
            AiProviderTestResult(
                ok = true,
                provider = usedProvider,
                model = usedModel,
                latencyMs = elapsed,
                detail = "Connected to $usedModel (${elapsed}ms)."
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - started
            val attemptedModel = when (norm) {
                "gemini_direct", "gemini_ai" -> normalizeGeminiDirectModel(creds.geminiDirectModel)
                "firebase_gemini" -> "gemini-4-hydrogen"
                "groq", "groq_ai" -> normalizeGroqModel(creds.groqModel)
                "local_llm" -> creds.localLlmModel.ifBlank { "llama3.2" }
                else -> ""
            }
            AiProviderTestResult(
                ok = false,
                provider = norm,
                model = attemptedModel,
                latencyMs = elapsed,
                detail = e.message ?: "Connection failed"
            )
        }
    }

    // -------------------------------------------------------------------------
    // Auto Fallback Chain (Local Device Resilient)
    // -------------------------------------------------------------------------

    private suspend fun runAutoFallbackChain(
        userPrompt: String,
        creds: RuntimeAiCredentials,
        order: List<String>
    ): Pair<Triple<JSONObject, String, String>?, List<String>> {
        val errors = mutableListOf<String>()
        for (step in order) {
            try {
                val res = when (step) {
                    "gemini_firebase" -> callGeminiFirebaseWithFailover(userPrompt)
                    "gemini_direct" -> if (isValidApiKey(creds.geminiDeviceApiKey)) {
                        callGeminiDirectRestWithFailover(userPrompt, creds)
                    } else null
                    "groq" -> if (resolveGroqApiKey(creds).isNotEmpty()) {
                        callGroqWithFailover(userPrompt, creds)
                    } else null
                    "local_llm" -> if (creds.localLlmEnabled && creds.localLlmBaseUrl.isNotBlank()) {
                        callLocalLlmEndpoint(userPrompt, creds)
                    } else null
                    else -> null
                }
                if (res != null) return res to errors
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "AI provider step '$step' failed in auto chain: ${e.message}")
                errors += "$step: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        return null to errors
    }

    private suspend fun callGeminiFirebaseOrDeviceKey(
        prompt: String,
        creds: RuntimeAiCredentials
    ): Triple<JSONObject, String, String> {
        return try {
            callGeminiFirebaseWithFailover(prompt)
        } catch (e: CancellationException) {
            throw e
        } catch (firebaseErr: Exception) {
            if (isValidApiKey(creds.geminiDeviceApiKey)) {
                Log.w(TAG, "Firebase AI Logic unavailable on this device (${firebaseErr.message}); using device-stored Gemini API key.")
                callGeminiDirectRestWithFailover(prompt, creds)
            } else {
                val msg = firebaseErr.message.orEmpty()
                if (msg.contains("403") || msg.contains("App Check", ignoreCase = true) || msg.contains("FirebaseApp", ignoreCase = true)) {
                    throw IllegalStateException(
                        "Firebase AI Logic App Check failed on this local device (${firebaseErr.message}). " +
                            "Open Tools → Integrations → AI Providers to add a personal Gemini API key, Groq key, or Local LLM URL, or switch to 'Offline Smart'."
                    )
                }
                throw firebaseErr
            }
        }
    }

    // -------------------------------------------------------------------------
    // 1. Gemini AI (Firebase AI Logic with Split Timeout & Streaming)
    // -------------------------------------------------------------------------

    private suspend fun callGeminiFirebaseWithFailover(prompt: String): Triple<JSONObject, String, String> {
        val (rawJson, modelUsed) = try {
            val text = withTimeout(PRIMARY_TIMEOUT_MS) {
                streamGeminiText(primaryGeminiModel, prompt)
            }
            text to "gemini-4-hydrogen"
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary Gemini model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back to gemini-3.5-flash-lite", e)
            val text = withTimeout(FALLBACK_TIMEOUT_MS) {
                streamGeminiText(fallbackGeminiModel, prompt)
            }
            text to "gemini-3.5-flash-lite"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientGeminiFailure(e)) {
                Log.e(TAG, "Gemini non-transient failure", e)
                throw e
            }
            Log.w(TAG, "Primary Gemini model hit transient failure; falling back to gemini-3.5-flash-lite", e)
            val text = withTimeout(FALLBACK_TIMEOUT_MS) {
                streamGeminiText(fallbackGeminiModel, prompt)
            }
            text to "gemini-3.5-flash-lite"
        }

        if (rawJson.isBlank()) {
            throw IllegalStateException("Gemini returned an empty response.")
        }
        return Triple(extractJsonObjectFromModelText(rawJson), "gemini_ai", modelUsed)
    }

    private suspend fun streamGeminiText(model: GenerativeModel, prompt: String): String {
        val buffer = StringBuilder()
        model.generateContentStream(prompt).collect { chunk ->
            val delta = chunk.text
            if (!delta.isNullOrEmpty()) {
                buffer.append(delta)
            }
        }
        return buffer.toString()
    }

    private fun isTransientGeminiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) return true
        if (e is ServerException) {
            val msg = e.message.orEmpty().lowercase(Locale.US)
            if ("app check" in msg || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(msg)) return false
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(msg) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { it in msg }
        }
        return false
    }

    // -------------------------------------------------------------------------
    // 2. Direct Gemini REST API (Encrypted On-Device User Key — No App Check)
    // -------------------------------------------------------------------------

    private fun normalizeGeminiDirectModel(raw: String): String {
        val cleaned = raw.trim().removePrefix("models/")
        if (cleaned.isEmpty() || cleaned.lowercase(Locale.US) in DEPRECATED_GEMINI_DIRECT_DEFAULTS) {
            return DEFAULT_GEMINI_DIRECT_MODEL
        }
        return cleaned
    }

    private fun normalizeGroqModel(raw: String): String {
        val cleaned = raw.trim()
        if (cleaned.isEmpty() || cleaned.lowercase(Locale.US) in DEPRECATED_GROQ_DEFAULTS) {
            return DEFAULT_GROQ_MODEL
        }
        return cleaned
    }

    private fun isModelUnavailableError(code: Int, message: String): Boolean {
        if (code == 404) return true
        val lower = message.lowercase(Locale.US)
        return "no longer available" in lower ||
            "does not exist" in lower ||
            "do not have access" in lower ||
            "decommissioned" in lower ||
            "deprecated" in lower ||
            "not found" in lower ||
            "not supported for generatecontent" in lower
    }

    private suspend fun callGeminiDirectRestWithFailover(
        prompt: String,
        creds: RuntimeAiCredentials
    ): Triple<JSONObject, String, String> {
        val apiKey = creds.geminiDeviceApiKey.trim()
        if (!isValidApiKey(apiKey)) {
            throw IllegalStateException(
                "No local-device Gemini API key saved. Add your Gemini API key in Tools → Integrations → AI Providers."
            )
        }
        val primary = normalizeGeminiDirectModel(creds.geminiDirectModel)
        val candidates = linkedSetOf(
            primary,
            DEFAULT_GEMINI_DIRECT_MODEL,
            FALLBACK_GEMINI_DIRECT_MODEL
        ).toMutableList()
        var lastError: Exception? = null
        var sawModelUnavailable = false

        var idx = 0
        var discoveredAdded = false
        while (idx < candidates.size) {
            val modelName = candidates[idx]
            try {
                val timeoutMs = if (idx == 0) PRIMARY_TIMEOUT_MS else FALLBACK_TIMEOUT_MS
                val json = withTimeout(timeoutMs) {
                    callGeminiDirectSingleModel(apiKey, modelName, prompt)
                }
                return Triple(json, "gemini_direct", modelName)
            } catch (e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                lastError = e
                Log.w(TAG, "Direct Gemini model $modelName timed out; trying fallback", e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ProviderHttpException) {
                lastError = e
                val modelMissing = isModelUnavailableError(e.code, e.message.orEmpty())
                if (modelMissing) sawModelUnavailable = true
                val retryable = modelMissing || e.code in setOf(429, 500, 502, 503, 504)
                if (!retryable) throw e
                Log.w(TAG, "Direct Gemini model $modelName returned HTTP ${e.code} (${e.message}); trying fallback")
            } catch (e: Exception) {
                lastError = e
                if (idx == candidates.lastIndex && discoveredAdded) throw e
            }

            idx++
            if (idx == candidates.size && sawModelUnavailable && !discoveredAdded) {
                discoveredAdded = true
                val discovered = runCatching { discoverAvailableGeminiModels(apiKey) }.getOrDefault(emptyList())
                for (m in discovered) {
                    if (m !in candidates) candidates += m
                }
            }
        }
        throw lastError ?: IllegalStateException("Direct Gemini API request failed.")
    }

    private suspend fun discoverAvailableGeminiModels(apiKey: String): List<String> = withContext(Dispatchers.IO) {
        val base = geminiDirectBaseUrl.trimEnd('/')
        val req = Request.Builder()
            .url("$base/models")
            .addHeader("x-goog-api-key", apiKey)
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@withContext emptyList()
            val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("models") ?: return@withContext emptyList()
            val found = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val name = item.optString("name", "").removePrefix("models/").trim()
                val methods = item.optJSONArray("supportedGenerationMethods")
                var supportsGenerate = false
                if (methods != null) {
                    for (j in 0 until methods.length()) {
                        if (methods.optString(j) == "generateContent") {
                            supportsGenerate = true
                            break
                        }
                    }
                }
                val lower = name.lowercase(Locale.US)
                if (supportsGenerate && lower.startsWith("gemini-") &&
                    "embedding" !in lower && "imagen" !in lower && "tts" !in lower && "audio" !in lower && "live" !in lower
                ) {
                    found += name
                }
            }
            found.sortedByDescending { m ->
                when {
                    m.contains("3.5-flash-lite") -> 100
                    m.contains("4-hydrogen") -> 95
                    m.contains("3.5-flash") -> 90
                    m.contains("flash-lite") -> 80
                    m.contains("flash") -> 70
                    else -> 50
                }
            }.take(3)
        }
    }

    private suspend fun callGeminiDirectSingleModel(
        apiKey: String,
        modelName: String,
        userPrompt: String
    ): JSONObject = withContext(Dispatchers.IO) {
        val base = geminiDirectBaseUrl.trimEnd('/')
        val url = "$base/models/$modelName:generateContent"

        val payload = JSONObject().apply {
            put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", "$systemPromptText\n\n$openAiJsonSchemaHint"))
                )
            )
            put(
                "contents",
                JSONArray().put(
                    JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
                    }
                )
            )
            put(
                "generationConfig",
                JSONObject().apply {
                    put("responseMimeType", "application/json")
                    put("temperature", 0.1)
                    put("maxOutputTokens", 2048)
                }
            )
        }

        val request = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        httpClient.newCall(request).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val errMsg = runCatching {
                    JSONObject(bodyStr).optJSONObject("error")?.optString("message")
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Gemini HTTP ${resp.code}"
                throw ProviderHttpException(resp.code, errMsg)
            }
            val root = JSONObject(bodyStr)
            val parts = root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
            val textBuf = StringBuilder()
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val t = parts.optJSONObject(i)?.optString("text", "").orEmpty()
                    if (t.isNotEmpty()) textBuf.append(t)
                }
            }
            val contentText = textBuf.toString().trim()
            if (contentText.isEmpty()) {
                throw IllegalStateException("Gemini API returned an empty payload.")
            }
            extractJsonObjectFromModelText(contentText)
        }
    }

    // -------------------------------------------------------------------------
    // 3. Groq API (Encrypted On-Device Key First, Fallback to BuildConfig)
    // -------------------------------------------------------------------------

    private fun resolveGroqApiKey(creds: RuntimeAiCredentials): String {
        val deviceKey = creds.groqDeviceApiKey.trim()
        if (isValidApiKey(deviceKey)) return deviceKey
        val buildKey = groqKeyProvider().trim()
        if (isValidApiKey(buildKey)) return buildKey
        return ""
    }

    private suspend fun callGroqWithFailover(
        prompt: String,
        creds: RuntimeAiCredentials
    ): Triple<JSONObject, String, String> {
        val apiKey = resolveGroqApiKey(creds)
        if (apiKey.isEmpty()) {
            throw IllegalStateException(
                "Groq API key is not configured. Add your Groq API key in Tools → Integrations → AI Providers (or in AI Studio Secrets)."
            )
        }

        val primaryModel = normalizeGroqModel(creds.groqModel)
        val candidates = linkedSetOf<String>().apply {
            add(primaryModel)
            add(DEFAULT_GROQ_MODEL)
            add(FALLBACK_GROQ_MODEL)
            addAll(GROQ_EXTRA_FALLBACK_MODELS)
        }.toMutableList()

        var lastError: Exception? = null
        var sawModelUnavailable = false
        var idx = 0
        var discoveredAdded = false

        while (idx < candidates.size) {
            val modelName = candidates[idx]
            try {
                val timeoutMs = if (idx == 0) PRIMARY_TIMEOUT_MS else FALLBACK_TIMEOUT_MS
                val json = withTimeout(timeoutMs) {
                    try {
                        callOpenAiCompatibleSingleModel(
                            endpoint = groqEndpoint,
                            apiKey = apiKey,
                            modelName = modelName,
                            userPrompt = prompt,
                            useJsonResponseFormat = true
                        )
                    } catch (e: ProviderHttpException) {
                        val msgLower = e.message.orEmpty().lowercase(Locale.US)
                        if ((e.code == 400 || e.code == 422) &&
                            ("response_format" in msgLower || "json" in msgLower || "reasoning_effort" in msgLower || "max_completion_tokens" in msgLower)
                        ) {
                            callOpenAiCompatibleSingleModel(
                                endpoint = groqEndpoint,
                                apiKey = apiKey,
                                modelName = modelName,
                                userPrompt = prompt,
                                useJsonResponseFormat = false
                            )
                        } else {
                            throw e
                        }
                    }
                }
                return Triple(json, "groq_ai", modelName)
            } catch (e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                lastError = e
                Log.w(TAG, "Groq model $modelName timed out; trying fallback", e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ProviderHttpException) {
                lastError = e
                val modelMissing = isModelUnavailableError(e.code, e.message.orEmpty())
                if (modelMissing) sawModelUnavailable = true
                val transient = modelMissing || e.code in setOf(429, 500, 502, 503, 504)
                if (!transient) {
                    throw e
                }
                Log.w(TAG, "Groq model $modelName returned HTTP ${e.code} (${e.message}); trying fallback")
            } catch (e: Exception) {
                lastError = e
                if (idx == candidates.lastIndex && discoveredAdded) throw e
            }

            idx++
            if (idx == candidates.size && sawModelUnavailable && !discoveredAdded) {
                discoveredAdded = true
                val discovered = runCatching { discoverAvailableGroqModels(apiKey) }.getOrDefault(emptyList())
                for (m in discovered) {
                    if (m !in candidates) candidates += m
                }
            }
        }
        throw lastError ?: IllegalStateException("Groq analysis failed.")
    }

    private suspend fun discoverAvailableGroqModels(apiKey: String): List<String> = withContext(Dispatchers.IO) {
        val modelsUrl = groqEndpoint
            .replace("/chat/completions", "/models", ignoreCase = true)
        val req = Request.Builder()
            .url(modelsUrl)
            .addHeader("Authorization", "Bearer $apiKey")
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@withContext emptyList()
            val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("data") ?: return@withContext emptyList()
            val skipKeywords = listOf("whisper", "orpheus", "prompt-guard", "safeguard", "guard", "tts", "embed", "audio", "playai")
            val found = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val id = arr.optJSONObject(i)?.optString("id", "").orEmpty().trim()
                val lower = id.lowercase(Locale.US)
                if (id.isNotEmpty() && skipKeywords.none { it in lower }) {
                    found += id
                }
            }
            found.sortedByDescending { id ->
                val lower = id.lowercase(Locale.US)
                when {
                    "gpt-oss-120b" in lower -> 100
                    "gpt-oss-20b" in lower -> 95
                    "qwen" in lower -> 90
                    "llama-3.3" in lower -> 85
                    "llama-3" in lower -> 80
                    else -> 50
                }
            }.take(3)
        }
    }

    // -------------------------------------------------------------------------
    // 4. Local / On-LAN OpenAI-Compatible LLM (Ollama, LM Studio, Termux)
    // -------------------------------------------------------------------------

    private suspend fun callLocalLlmEndpoint(
        prompt: String,
        creds: RuntimeAiCredentials
    ): Triple<JSONObject, String, String> {
        val rawUrl = creds.localLlmBaseUrl.trim()
        if (rawUrl.isEmpty()) {
            throw IllegalStateException(
                "Local LLM URL is not configured. Set your Ollama / LM Studio / Local Server URL in Tools → Integrations → AI Providers."
            )
        }
        val endpoint = normalizeOpenAiChatEndpoint(rawUrl)
        validateEndpointTransportSecurity(endpoint)
        val modelName = creds.localLlmModel.trim().ifBlank { "llama3.2" }

        val json = withTimeout(FALLBACK_TIMEOUT_MS) {
            try {
                callOpenAiCompatibleSingleModel(
                    endpoint = endpoint,
                    apiKey = creds.localLlmApiKey.trim(),
                    modelName = modelName,
                    userPrompt = prompt,
                    useJsonResponseFormat = true
                )
            } catch (e: ProviderHttpException) {
                if (e.code == 400 || e.code == 422) {
                    // Some local Ollama/llama.cpp models reject response_format=json_object; retry cleanly without it
                    callOpenAiCompatibleSingleModel(
                        endpoint = endpoint,
                        apiKey = creds.localLlmApiKey.trim(),
                        modelName = modelName,
                        userPrompt = prompt,
                        useJsonResponseFormat = false
                    )
                } else {
                    throw e
                }
            }
        }
        return Triple(json, "local_llm", modelName)
    }

    private suspend fun callOpenAiCompatibleSingleModel(
        endpoint: String,
        apiKey: String,
        modelName: String,
        userPrompt: String,
        useJsonResponseFormat: Boolean
    ): JSONObject = withContext(Dispatchers.IO) {
        val lowerModel = modelName.lowercase(Locale.US)
        val isReasoningModel = "gpt-oss" in lowerModel || "qwen3" in lowerModel || "deepseek-r1" in lowerModel
        val payload = JSONObject().apply {
            put("model", modelName)
            put("temperature", 0.1)
            if (isReasoningModel && useJsonResponseFormat) {
                put("max_completion_tokens", 2048)
                if ("gpt-oss" in lowerModel) {
                    put("reasoning_effort", "low")
                }
            } else {
                put("max_tokens", 1536)
            }
            if (useJsonResponseFormat) {
                put("response_format", JSONObject().put("type", "json_object"))
            }
            put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", "$systemPromptText\n\n$openAiJsonSchemaHint"))
                    .put(JSONObject().put("role", "user").put("content", userPrompt))
            )
        }

        val reqBuilder = Request.Builder()
            .url(endpoint)
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (apiKey.isNotBlank()) {
            reqBuilder.addHeader("Authorization", "Bearer $apiKey")
        }

        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val errMsg = runCatching {
                    JSONObject(bodyStr).optJSONObject("error")?.optString("message")
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: "LLM HTTP ${resp.code}"
                throw ProviderHttpException(resp.code, errMsg)
            }
            val root = JSONObject(bodyStr)
            val contentText = root.optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content", "")
                .orEmpty()
                .trim()
            if (contentText.isEmpty()) {
                throw IllegalStateException("AI endpoint returned an empty JSON payload.")
            }
            extractJsonObjectFromModelText(contentText)
        }
    }

    // -------------------------------------------------------------------------
    // 5. 100% Offline On-Device Smart Structural Analyzer
    // -------------------------------------------------------------------------

    private fun runOnDeviceSmartAnalyzer(
        rawMessage: String,
        category: String,
        channel: String,
        fallbackNote: String?
    ): AiFormatAnalysisResult {
        val smart = CustomFormatTemplateEngine.analyzeUnseenMessageSmart(
            rawMessage = rawMessage,
            category = category,
            channel = channel
        )
        val explanation = buildString {
            if (!fallbackNote.isNullOrBlank()) {
                append(fallbackNote)
                append(" ")
            }
            append(smart.draft.explanation)
        }
        return AiFormatAnalysisResult(
            expectedFields = smart.expectedFields,
            anchorHints = smart.anchorHints,
            draft = smart.draft.copy(explanation = explanation),
            suggestedName = smart.draft.suggestedName,
            explanation = explanation,
            providerUsed = "on_device_smart",
            modelUsed = "local-structural-v1"
        )
    }

    // -------------------------------------------------------------------------
    // Shared Response Normalization -> Local Template Learner
    // -------------------------------------------------------------------------

    internal fun parseAiResponseIntoDraft(
        json: JSONObject,
        rawMessage: String,
        category: String,
        channel: String,
        providerUsed: String,
        modelUsed: String
    ): AiFormatAnalysisResult {
        val rawSymbol = json.optNullableString("symbol")?.trim()?.uppercase(Locale.US)
        val normSymbol = if (!rawSymbol.isNullOrBlank()) {
            val normCat = com.example.domain.parser.DefaultRulesEngine.normalizeSlCategory(
                category,
                rawSymbol,
                json.optNullableString("option_type")?.uppercase(Locale.US)
            )
            if (normCat == "FOREX") {
                val compact = rawSymbol.replace("/", "").replace(" ", "")
                com.example.domain.parser.ParserConstants.FOREX_SYMBOL_ALIASES[compact] ?: compact
            } else {
                rawSymbol
            }
        } else null
        val expected = ExpectedSignalFields(
            symbol = normSymbol,
            direction = json.optNullableString("direction")?.uppercase(Locale.US),
            entryPrice = json.optNullableDouble("entry_1"),
            additionalEntries = json.optDoubleList("additional_entries"),
            stopLoss = json.optNullableDouble("stop_loss"),
            targets = json.optDoubleList("targets"),
            optionType = json.optNullableString("option_type")?.uppercase(Locale.US),
            strikePrice = json.optNullableDouble("strike_price"),
            expiryDate = json.optNullableString("expiry_date"),
            entryMode = json.optNullableString("entry_mode") ?: "limit",
            offsetMode = json.optNullableString("offset_mode") ?: "absolute",
            slOffsetMode = json.optNullableString("sl_offset_mode") ?: "absolute"
        )
        val hints = TemplateAnchorHints(
            symbolAnchor = json.optNullableString("symbol_anchor"),
            directionAnchor = json.optNullableString("direction_anchor"),
            entryAnchor = json.optNullableString("entry_anchor"),
            stopLossAnchor = json.optNullableString("stop_loss_anchor"),
            targetsAnchor = json.optNullableString("targets_anchor"),
            requiredKeywords = json.optStringList("required_keywords")
        )
        val draft = CustomFormatTemplateEngine.learnFromExample(
            rawMessage = rawMessage,
            expected = expected,
            category = category,
            channel = channel,
            preferOverBuiltin = true,
            aiHints = hints
        )
        val suggestedName = json.optNullableString("suggested_template_name")
            ?.take(48)
            ?: draft.suggestedName
        val explanation = json.optNullableString("explanation")
            ?: draft.explanation

        return AiFormatAnalysisResult(
            expectedFields = expected,
            anchorHints = hints,
            draft = draft.copy(suggestedName = suggestedName, explanation = explanation),
            suggestedName = suggestedName,
            explanation = explanation,
            providerUsed = providerUsed,
            modelUsed = modelUsed
        )
    }

    private fun buildUserPrompt(rawMessage: String, category: String, channel: String): String = buildString {
        if (channel.isNotBlank()) appendLine("Channel: $channel")
        if (category.isNotBlank()) appendLine("Category hint: $category")
        appendLine("Raw Telegram message:")
        append(rawMessage)
    }

    private fun extractJsonObjectFromModelText(raw: String): JSONObject {
        val withoutThink = raw
            .replace(Regex("(?is)<think>.*?</think>"), "")
            .trim()
        runCatching { return JSONObject(withoutThink) }
        val start = withoutThink.indexOf('{')
        val end = withoutThink.lastIndexOf('}')
        if (start >= 0 && end > start) {
            return JSONObject(withoutThink.substring(start, end + 1))
        }
        throw IllegalStateException("AI response did not contain a valid JSON object.")
    }

    private fun normalizeOpenAiChatEndpoint(rawUrl: String): String {
        val cleaned = rawUrl.trim().trimEnd('/')
        return when {
            cleaned.endsWith("/chat/completions", ignoreCase = true) -> cleaned
            cleaned.endsWith("/v1", ignoreCase = true) -> "$cleaned/chat/completions"
            else -> "$cleaned/v1/chat/completions"
        }
    }

    private fun validateEndpointTransportSecurity(url: String) {
        val uri = runCatching { URI(url) }.getOrNull()
            ?: throw IllegalArgumentException("Invalid Local LLM URL: $url")
        val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
        val host = uri.host?.lowercase(Locale.US).orEmpty()
        if (scheme == "https") return
        if (scheme == "http" && isPrivateOrLoopbackHost(host)) return
        throw IllegalArgumentException(
            "Cleartext HTTP is only allowed for loopback or private LAN addresses (127.0.0.1, localhost, 192.168.x.x, 10.x.x.x). Use https:// for public endpoints."
        )
    }

    private fun isPrivateOrLoopbackHost(host: String): Boolean {
        if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host.endsWith(".local")) return true
        if (host.startsWith("10.") || host.startsWith("192.168.")) return true
        if (host.startsWith("172.")) {
            val second = host.split('.').getOrNull(1)?.toIntOrNull() ?: return false
            if (second in 16..31) return true
        }
        return false
    }

    private fun isValidApiKey(raw: String): Boolean {
        val key = raw.trim()
        return key.isNotEmpty() && key != GROQ_PLACEHOLDER && !key.startsWith("YOUR_")
    }

    private class ProviderHttpException(val code: Int, message: String) : Exception(message)

    companion object {
        fun readGroqApiKeySafely(): String {
            return try {
                val field = BuildConfig::class.java.getField("GROQ_API_KEY")
                (field.get(null) as? String).orEmpty()
            } catch (_: Exception) {
                ""
            }
        }
    }
}

private fun JSONObject.optNullableString(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return optString(key, "").trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
}

private fun JSONObject.optNullableDouble(key: String): Double? {
    if (!has(key) || isNull(key)) return null
    val raw = opt(key) ?: return null
    return when (raw) {
        is Number -> raw.toDouble().takeIf { it.isFinite() }
        is String -> raw.replace(",", "").trim().toDoubleOrNull()
        else -> null
    }
}

private fun JSONObject.optDoubleList(key: String): List<Double> {
    val arr = optJSONArray(key) ?: return emptyList()
    val out = mutableListOf<Double>()
    for (i in 0 until arr.length()) {
        val v = arr.opt(i)
        val d = when (v) {
            is Number -> v.toDouble().takeIf { it.isFinite() }
            is String -> v.replace(",", "").trim().toDoubleOrNull()
            else -> null
        }
        if (d != null) out += d
    }
    return out
}

private fun JSONObject.optStringList(key: String): List<String> {
    val arr = optJSONArray(key) ?: return emptyList()
    val out = mutableListOf<String>()
    for (i in 0 until arr.length()) {
        val s = arr.optString(i, "").trim()
        if (s.isNotEmpty()) out += s
    }
    return out
}
