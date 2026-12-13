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
import java.util.Locale
import java.util.concurrent.TimeUnit

private const val TAG = "SignalFormatAi"
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L
private const val GROQ_PLACEHOLDER = "GROQ_API_KEY_DEFAULT_VALUE"
private const val GROQ_DEFAULT_ENDPOINT = "https://api.groq.com/openai/v1/chat/completions"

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

data class AiFormatAnalysisResult(
    val expectedFields: ExpectedSignalFields,
    val anchorHints: TemplateAnchorHints,
    val draft: LearnedTemplateDraft,
    val suggestedName: String,
    val explanation: String,
    val providerUsed: String, // "gemini_ai" | "groq_ai"
    val modelUsed: String
)

data class AiProviderAvailability(
    val geminiAvailable: Boolean,
    val groqConfigured: Boolean,
    val defaultProvider: String
)

/**
 * Unified Dual-Provider AI Format Analyzer supporting:
 * 1. Gemini AI via Firebase AI Logic (gemini-4-hydrogen -> gemini-3.5-flash-lite with App Check, no API key needed)
 * 2. Groq API via OpenAI-compatible Chat Completions (llama-3.3-70b-versatile -> llama-3.1-8b-instant via BuildConfig.GROQ_API_KEY)
 */
class SignalFormatAiService(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build(),
    private val groqEndpoint: String = GROQ_DEFAULT_ENDPOINT,
    private val groqKeyProvider: () -> String = { readGroqApiKeySafely() }
) {

    private val systemPromptText = """
        You are an expert trading signal parser for Indian Options (Nifty/BankNifty/Sensex/Stocks CE/PE), MCX commodities (Gold, Silver, Crude Oil, Natural Gas, Copper, Zinc, Lead, Aluminium, plus COMEX USD calls), Forex (XAUUSD, EURUSD, USOIL, GBPUSD, etc.), and Crypto futures.
        Analyze the raw Telegram trading signal message and extract:
        1) Exact trade fields (symbol, direction BUY or SELL, entry_mode limit or market_now, entry_1, additional_entries, stop_loss, targets, offset_mode, sl_offset_mode, option_type CE/PE, strike_price, expiry_date).
        2) Reusable label anchors (short label text appearing right before each field in the message, e.g. "TARGET", "STOPLOSS", "CMP", "RISK", "BOOK") and 1-4 structural keywords (excluding symbol/prices) so the app can parse future messages in the same layout offline.
        Rules:
        - If targets are given as points/pips offsets (e.g. "TARGET 70 100 150 POINT"), set offset_mode to "points_from_entry1" (or "pips_from_entry1") AND return the final computed absolute target prices in "targets" (for BUY: entry_1 + offset; for SELL: entry_1 - offset).
        - If stop_loss is given as points/pips offset, set sl_offset_mode accordingly and return the final computed absolute stop_loss.
        - Normalize COMEX calls: "CRUDE OIL COMEX" -> "USOIL", "GOLD COMEX" -> "XAUUSD", "SILVER COMEX" -> "XAGUSD".
        - Never invent numbers that are not in the message or derivable from offset math.
        - Return valid JSON strictly matching the requested schema.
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
        return key.isNotEmpty() && key != GROQ_PLACEHOLDER && !key.startsWith("YOUR_")
    }

    fun getAvailability(defaultProvider: String = "auto"): AiProviderAvailability =
        AiProviderAvailability(
            geminiAvailable = true,
            groqConfigured = isGroqConfigured(),
            defaultProvider = defaultProvider.ifBlank { "auto" }
        )

    /**
     * Analyzes a raw signal message using the requested provider mode:
     * - "auto": Gemini AI (Firebase AI Logic) first, fallback to Groq API if configured
     * - "groq_first": Groq API first (if configured), fallback to Gemini AI
     * - "gemini": Gemini AI only
     * - "groq": Groq API only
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

        val (jsonObj, providerUsed, modelUsed) = when (normalizedMode) {
            "gemini" -> callGeminiWithFailover(userPrompt)
            "groq" -> callGroqWithFailover(userPrompt)
            "groq_first" -> {
                if (isGroqConfigured()) {
                    try {
                        callGroqWithFailover(userPrompt)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (groqErr: Exception) {
                        Log.w(TAG, "Groq failed in groq_first mode; falling back to Gemini AI", groqErr)
                        callGeminiWithFailover(userPrompt)
                    }
                } else {
                    callGeminiWithFailover(userPrompt)
                }
            }
            else -> { // "auto": Gemini -> Groq fallback
                try {
                    callGeminiWithFailover(userPrompt)
                } catch (e: CancellationException) {
                    throw e
                } catch (geminiErr: Exception) {
                    if (isGroqConfigured()) {
                        Log.w(TAG, "Gemini failed in auto mode; falling back to Groq API", geminiErr)
                        callGroqWithFailover(userPrompt)
                    } else {
                        throw geminiErr
                    }
                }
            }
        }

        return parseAiResponseIntoDraft(
            json = jsonObj,
            rawMessage = cleaned,
            category = category,
            channel = channel,
            providerUsed = providerUsed,
            modelUsed = modelUsed
        )
    }

    // -------------------------------------------------------------------------
    // Gemini AI (Firebase AI Logic with Split Timeout & Streaming)
    // -------------------------------------------------------------------------

    private suspend fun callGeminiWithFailover(prompt: String): Triple<JSONObject, String, String> {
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
        return Triple(JSONObject(rawJson), "gemini_ai", modelUsed)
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
    // Groq API (OpenAI-Compatible Chat Completions via OkHttp)
    // -------------------------------------------------------------------------

    private suspend fun callGroqWithFailover(prompt: String): Triple<JSONObject, String, String> {
        val apiKey = groqKeyProvider().trim()
        if (apiKey.isEmpty() || apiKey == GROQ_PLACEHOLDER) {
            throw IllegalStateException(
                "Groq API key is not configured. Add GROQ_API_KEY in the AI Studio Secrets panel or switch to Gemini AI."
            )
        }

        val models = listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant")
        var lastError: Exception? = null
        for ((idx, modelName) in models.withIndex()) {
            try {
                val timeoutMs = if (idx == 0) PRIMARY_TIMEOUT_MS else FALLBACK_TIMEOUT_MS
                val json = withTimeout(timeoutMs) {
                    callGroqSingleModel(apiKey, modelName, prompt)
                }
                return Triple(json, "groq_ai", modelName)
            } catch (e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                lastError = e
                Log.w(TAG, "Groq model $modelName timed out; trying fallback", e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: GroqHttpException) {
                lastError = e
                val transient = e.code in setOf(429, 500, 502, 503, 504)
                if (!transient || idx == models.lastIndex) {
                    throw e
                }
                Log.w(TAG, "Groq model $modelName returned HTTP ${e.code}; trying fallback", e)
            } catch (e: Exception) {
                lastError = e
                if (idx == models.lastIndex) throw e
            }
        }
        throw lastError ?: IllegalStateException("Groq analysis failed.")
    }

    private suspend fun callGroqSingleModel(
        apiKey: String,
        modelName: String,
        userPrompt: String
    ): JSONObject = withContext(Dispatchers.IO) {
        val jsonSchemaHint = """
            Respond ONLY with a single JSON object using these exact keys:
            {"symbol": string|null, "direction": "BUY"|"SELL", "entry_mode": "limit"|"market_now", "entry_1": number|null, "additional_entries": number[], "stop_loss": number|null, "targets": number[], "offset_mode": "absolute"|"points_from_entry1"|"pips_from_entry1", "sl_offset_mode": "absolute"|"points_from_entry1"|"pips_from_entry1", "option_type": "CE"|"PE"|null, "strike_price": number|null, "expiry_date": string|null, "suggested_template_name": string, "symbol_anchor": string|null, "direction_anchor": string|null, "entry_anchor": string|null, "stop_loss_anchor": string|null, "targets_anchor": string|null, "required_keywords": string[], "explanation": string}
        """.trimIndent()

        val payload = JSONObject().apply {
            put("model", modelName)
            put("temperature", 0.1)
            put("max_tokens", 1536)
            put("response_format", JSONObject().put("type", "json_object"))
            put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", "$systemPromptText\n\n$jsonSchemaHint"))
                    .put(JSONObject().put("role", "user").put("content", userPrompt))
            )
        }

        val request = Request.Builder()
            .url(groqEndpoint)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        httpClient.newCall(request).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val errMsg = runCatching {
                    JSONObject(bodyStr).optJSONObject("error")?.optString("message")
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Groq HTTP ${resp.code}"
                throw GroqHttpException(resp.code, errMsg)
            }
            val root = JSONObject(bodyStr)
            val contentText = root.optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content", "")
                .orEmpty()
                .trim()
            if (contentText.isEmpty()) {
                throw IllegalStateException("Groq returned an empty JSON payload.")
            }
            JSONObject(contentText)
        }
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
        val expected = ExpectedSignalFields(
            symbol = json.optNullableString("symbol"),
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

    private class GroqHttpException(val code: Int, message: String) : Exception(message)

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
