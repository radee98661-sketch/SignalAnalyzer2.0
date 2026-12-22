package com.example.domain.parser

import com.example.data.local.SignalFormatTemplateEntity
import com.example.domain.model.ParsedSignal
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

/**
 * Rule descriptor for extracting one logical field from a signal message.
 * Supports anchor-label matching, generalized capture regex, and positional line/number fallbacks.
 */
data class FieldExtractorRule(
    val anchorLabel: String? = null,
    val anchorSynonyms: List<String> = emptyList(),
    val lineIndex: Int? = null,
    val tokenIndex: Int? = null,
    val numberStartIndex: Int? = null,
    val numberMaxCount: Int? = null,
    val regex: String? = null,
    val alternateRegexes: List<String> = emptyList(),
    val fixedValue: String? = null,
    val valueMap: Map<String, String> = emptyMap(),
    val multiValue: Boolean = false
) {
    fun allAnchors(): List<String> =
        (listOfNotNull(anchorLabel) + anchorSynonyms)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.uppercase(Locale.US) }

    fun allRegexes(): List<String> =
        (listOfNotNull(regex) + alternateRegexes)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    fun toJson(): JSONObject = JSONObject().apply {
        if (!anchorLabel.isNullOrBlank()) put("anchor_label", anchorLabel)
        if (anchorSynonyms.isNotEmpty()) put("anchor_synonyms", JSONArray(anchorSynonyms))
        if (lineIndex != null) put("line_index", lineIndex)
        if (tokenIndex != null) put("token_index", tokenIndex)
        if (numberStartIndex != null) put("number_start_index", numberStartIndex)
        if (numberMaxCount != null) put("number_max_count", numberMaxCount)
        if (!regex.isNullOrBlank()) put("regex", regex)
        if (alternateRegexes.isNotEmpty()) put("alternate_regexes", JSONArray(alternateRegexes))
        if (!fixedValue.isNullOrBlank()) put("fixed_value", fixedValue)
        if (valueMap.isNotEmpty()) {
            val vm = JSONObject()
            valueMap.forEach { (k, v) -> vm.put(k, v) }
            put("value_map", vm)
        }
        put("multi_value", multiValue)
    }

    companion object {
        fun fromJson(obj: JSONObject?): FieldExtractorRule? {
            if (obj == null) return null
            val vm = linkedMapOf<String, String>()
            obj.optJSONObject("value_map")?.let { mapObj ->
                val keys = mapObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    vm[k] = mapObj.optString(k, "")
                }
            }
            val synonyms = mutableListOf<String>()
            obj.optJSONArray("anchor_synonyms")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i, "").trim()
                    if (s.isNotEmpty()) synonyms += s
                }
            }
            val altRegexes = mutableListOf<String>()
            obj.optJSONArray("alternate_regexes")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i, "").trim()
                    if (s.isNotEmpty()) altRegexes += s
                }
            }
            return FieldExtractorRule(
                anchorLabel = obj.optString("anchor_label", "").trim().takeIf { it.isNotEmpty() },
                anchorSynonyms = synonyms.distinct(),
                lineIndex = if (obj.has("line_index") && !obj.isNull("line_index")) obj.optInt("line_index") else null,
                tokenIndex = if (obj.has("token_index") && !obj.isNull("token_index")) obj.optInt("token_index") else null,
                numberStartIndex = if (obj.has("number_start_index") && !obj.isNull("number_start_index")) obj.optInt("number_start_index") else null,
                numberMaxCount = if (obj.has("number_max_count") && !obj.isNull("number_max_count")) obj.optInt("number_max_count") else null,
                regex = obj.optString("regex", "").trim().takeIf { it.isNotEmpty() },
                alternateRegexes = altRegexes.distinct(),
                fixedValue = obj.optString("fixed_value", "").trim().takeIf { it.isNotEmpty() },
                valueMap = vm,
                multiValue = obj.optBoolean("multi_value", false)
            )
        }
    }
}

/**
 * Full deterministic specification persisted in signal_format_templates.template_json.
 */
data class FormatTemplateRuleSpec(
    val version: Int = 1,
    val preferOverBuiltin: Boolean = true,
    val requiredKeywords: List<String> = emptyList(),
    val lineCountHint: Int = 0,
    val blockDelimiterRegex: String? = null,
    val offsetMode: String = "absolute", // "absolute" | "points_from_entry1" | "pips_from_entry1"
    val slOffsetMode: String = "absolute", // "absolute" | "points_from_entry1" | "pips_from_entry1"
    val defaultEntryMode: String = "limit", // "limit" | "market_now"
    val symbolRule: FieldExtractorRule? = null,
    val directionRule: FieldExtractorRule? = null,
    val entryRule: FieldExtractorRule? = null,
    val stopLossRule: FieldExtractorRule? = null,
    val targetsRule: FieldExtractorRule? = null,
    val optionTypeRule: FieldExtractorRule? = null,
    val strikePriceRule: FieldExtractorRule? = null,
    val expiryDateRule: FieldExtractorRule? = null
) {
    fun toJsonString(): String = JSONObject().apply {
        put("version", version)
        put("prefer_over_builtin", preferOverBuiltin)
        put("required_keywords", JSONArray(requiredKeywords))
        put("line_count_hint", lineCountHint)
        if (!blockDelimiterRegex.isNullOrBlank()) put("block_delimiter_regex", blockDelimiterRegex)
        put("offset_mode", offsetMode)
        put("sl_offset_mode", slOffsetMode)
        put("default_entry_mode", defaultEntryMode)
        symbolRule?.let { put("symbol_rule", it.toJson()) }
        directionRule?.let { put("direction_rule", it.toJson()) }
        entryRule?.let { put("entry_rule", it.toJson()) }
        stopLossRule?.let { put("stop_loss_rule", it.toJson()) }
        targetsRule?.let { put("targets_rule", it.toJson()) }
        optionTypeRule?.let { put("option_type_rule", it.toJson()) }
        strikePriceRule?.let { put("strike_price_rule", it.toJson()) }
        expiryDateRule?.let { put("expiry_date_rule", it.toJson()) }
    }.toString()

    companion object {
        fun fromJsonString(raw: String?): FormatTemplateRuleSpec {
            if (raw.isNullOrBlank()) return FormatTemplateRuleSpec()
            return try {
                val obj = JSONObject(raw)
                val kwArr = obj.optJSONArray("required_keywords")
                val kws = mutableListOf<String>()
                if (kwArr != null) {
                    for (i in 0 until kwArr.length()) {
                        val s = kwArr.optString(i, "").trim()
                        if (s.isNotEmpty()) kws += s
                    }
                }
                FormatTemplateRuleSpec(
                    version = obj.optInt("version", 1),
                    preferOverBuiltin = obj.optBoolean("prefer_over_builtin", true),
                    requiredKeywords = kws,
                    lineCountHint = obj.optInt("line_count_hint", 0),
                    blockDelimiterRegex = obj.optString("block_delimiter_regex", "").trim().takeIf { it.isNotEmpty() },
                    offsetMode = obj.optString("offset_mode", "absolute").ifBlank { "absolute" },
                    slOffsetMode = obj.optString("sl_offset_mode", "absolute").ifBlank { "absolute" },
                    defaultEntryMode = obj.optString("default_entry_mode", "limit").ifBlank { "limit" },
                    symbolRule = FieldExtractorRule.fromJson(obj.optJSONObject("symbol_rule")),
                    directionRule = FieldExtractorRule.fromJson(obj.optJSONObject("direction_rule")),
                    entryRule = FieldExtractorRule.fromJson(obj.optJSONObject("entry_rule")),
                    stopLossRule = FieldExtractorRule.fromJson(obj.optJSONObject("stop_loss_rule")),
                    targetsRule = FieldExtractorRule.fromJson(obj.optJSONObject("targets_rule")),
                    optionTypeRule = FieldExtractorRule.fromJson(obj.optJSONObject("option_type_rule")),
                    strikePriceRule = FieldExtractorRule.fromJson(obj.optJSONObject("strike_price_rule")),
                    expiryDateRule = FieldExtractorRule.fromJson(obj.optJSONObject("expiry_date_rule"))
                )
            } catch (_: Exception) {
                FormatTemplateRuleSpec()
            }
        }
    }
}

/**
 * Expected trade fields supplied by the user (in Format Trainer or Quick Fix) or by Gemini/Groq AI.
 */
data class ExpectedSignalFields(
    val symbol: String? = null,
    val direction: String? = null,
    val entryPrice: Double? = null,
    val additionalEntries: List<Double> = emptyList(),
    val stopLoss: Double? = null,
    val targets: List<Double> = emptyList(),
    val optionType: String? = null,
    val strikePrice: Double? = null,
    val expiryDate: String? = null,
    val entryMode: String = "limit",
    val offsetMode: String = "absolute", // "absolute" | "points_from_entry1" | "pips_from_entry1"
    val slOffsetMode: String = "absolute"
)

data class TemplateAnchorHints(
    val symbolAnchor: String? = null,
    val directionAnchor: String? = null,
    val entryAnchor: String? = null,
    val stopLossAnchor: String? = null,
    val targetsAnchor: String? = null,
    val optionTypeAnchor: String? = null,
    val strikeAnchor: String? = null,
    val expiryAnchor: String? = null,
    val requiredKeywords: List<String> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        if (!symbolAnchor.isNullOrBlank()) put("symbol_anchor", symbolAnchor)
        if (!directionAnchor.isNullOrBlank()) put("direction_anchor", directionAnchor)
        if (!entryAnchor.isNullOrBlank()) put("entry_anchor", entryAnchor)
        if (!stopLossAnchor.isNullOrBlank()) put("stop_loss_anchor", stopLossAnchor)
        if (!targetsAnchor.isNullOrBlank()) put("targets_anchor", targetsAnchor)
        if (!optionTypeAnchor.isNullOrBlank()) put("option_type_anchor", optionTypeAnchor)
        if (!strikeAnchor.isNullOrBlank()) put("strike_anchor", strikeAnchor)
        if (!expiryAnchor.isNullOrBlank()) put("expiry_anchor", expiryAnchor)
        if (requiredKeywords.isNotEmpty()) put("required_keywords", JSONArray(requiredKeywords))
    }

    companion object {
        fun fromJson(obj: JSONObject?): TemplateAnchorHints? {
            if (obj == null) return null
            fun optStr(k: String): String? =
                if (!obj.has(k) || obj.isNull(k)) null else obj.optString(k, "").trim().takeIf { it.isNotEmpty() }
            val kws = mutableListOf<String>()
            obj.optJSONArray("required_keywords")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i, "").trim()
                    if (s.isNotEmpty()) kws += s
                }
            }
            val hints = TemplateAnchorHints(
                symbolAnchor = optStr("symbol_anchor"),
                directionAnchor = optStr("direction_anchor"),
                entryAnchor = optStr("entry_anchor"),
                stopLossAnchor = optStr("stop_loss_anchor"),
                targetsAnchor = optStr("targets_anchor"),
                optionTypeAnchor = optStr("option_type_anchor"),
                strikeAnchor = optStr("strike_anchor"),
                expiryAnchor = optStr("expiry_anchor"),
                requiredKeywords = kws.distinct()
            )
            return if (
                hints.symbolAnchor == null && hints.directionAnchor == null &&
                hints.entryAnchor == null && hints.stopLossAnchor == null &&
                hints.targetsAnchor == null && hints.optionTypeAnchor == null &&
                hints.strikeAnchor == null && hints.expiryAnchor == null &&
                hints.requiredKeywords.isEmpty()
            ) null else hints
        }
    }
}

data class TemplateVerificationReport(
    val verified: Boolean,
    val score: Double,
    val matchedFields: List<String>,
    val mismatchedFields: List<String>,
    val previewSignal: ParsedSignal?,
    val summary: String
)

data class LearnedTemplateDraft(
    val suggestedName: String,
    val ruleSpec: FormatTemplateRuleSpec,
    val verification: TemplateVerificationReport,
    val explanation: String
)

data class TemplateMatchOutcome(
    val template: SignalFormatTemplateEntity,
    val signals: List<ParsedSignal>,
    val score: Double
)

/**
 * Offline, deterministic local template learner and runtime execution engine.
 *
 * - Learns anchor labels, generalized regexes, line/token positions, and relative point/pip offsets
 *   directly from a sample raw message + corrected fields (zero regex expertise required).
 * - Immediately round-trip verifies every synthesized rule against the sample message.
 * - Executes learned templates in strict Channel -> Category -> Global precedence order during
 *   live ingestion and retroactive Needs-Review re-parsing.
 */
object CustomFormatTemplateEngine {

    private val NUMBER_REGEX = Regex("""(?<![A-Za-z0-9_.])[-+]?(?:\d{1,3}(?:,\d{2,3})+|\d+)(?:\.\d+)?""")
    private val BUY_TOKENS = setOf("BUY", "LONG", "BULLISH", "B", "CALLBUY", "BUYING", "ABOVE")
    private val SELL_TOKENS = setOf("SELL", "SHORT", "BEARISH", "S", "PUTBUY", "SELLING", "BELOW")
    private val NOISE_PREFIX_CHARS = Regex("""^[^\p{L}\p{N}]+""")
    private val NON_ALNUM_SPACES = Regex("""[^\p{L}\p{N}\s/.-]+""")
    private val MULTI_SPACE = Regex("""\s+""")
    private val EXPIRY_REGEX = Regex("""\b(\d{4}-\d{2}-\d{2}|\d{1,2}\s*(?:JAN|FEB|MAR|APR|MAY|JUN|JUL|AUG|SEP|SEPT|OCT|NOV|DEC)[A-Z]*(?:\s*\d{2,4})?|\d{1,2}[/-]\d{1,2}[/-]\d{2,4})\b""", RegexOption.IGNORE_CASE)
    private val OPTION_TYPE_REGEX = Regex("""\b(CE|PE|CALL|PUT)\b""", RegexOption.IGNORE_CASE)
    private val LABELED_LINE_REGEX = Regex("""^[^\p{L}\p{N}]*([A-Za-z][A-Za-z0-9 /\-_.]{0,28}?)\s*(?:=>|->|:=|:|=|\|)\s*(.+)$""")

    private val SYMBOL_ANCHOR_WORDS = setOf(
        "INSTRUMENT", "SCRIPT", "SCRIP", "SYMBOL", "ASSET", "PAIR", "CARD", "COIN", "CONTRACT",
        "STOCK", "INDEX", "COMMODITY", "TICKER", "NAME", "TRADE", "PRODUCT", "MARKET"
    )
    private val DIRECTION_ANCHOR_WORDS = setOf(
        "ACTION", "SIDE", "BIAS", "TYPE", "SIGNAL", "CALL", "VIEW", "DIRECTION", "POSITION", "TREND", "ORDER"
    )
    private val ENTRY_ANCHOR_WORDS = setOf(
        "ENTRY", "ENTRIES", "ZONE", "BUY ZONE", "SELL ZONE", "CMP", "LEVEL", "LEVELS", "LADDER",
        "PRICE", "BUY AT", "SELL AT", "BUY ABOVE", "SELL BELOW", "BUY RANGE", "SELL RANGE",
        "RANGE", "ABOVE", "BELOW", "NEAR", "AROUND", "AT", "OPEN", "EXECUTE", "TRIGGER", "ACTIVATION", "IN"
    )
    private val SL_ANCHOR_WORDS = setOf(
        "SL", "S/L", "STOPLOSS", "STOP LOSS", "STOP", "RISK", "INVALIDATION", "EXIT", "CUT",
        "LOSS", "PROTECT", "STRICT SL", "HARD SL", "MAX RISK"
    )
    private val TARGET_ANCHOR_WORDS = setOf(
        "TARGET", "TARGETS", "TGT", "TGTS", "TP", "TPS", "TP1", "TP2", "TP3", "TP4", "TP5",
        "BOOK", "BOOKING", "PAYOUT", "PROFIT", "PROFITS", "GOAL", "GOALS", "UPSIDE", "DOWNSIDE",
        "REWARD", "TAKE PROFIT", "TAKEPROFIT", "T1", "T2", "T3", "T4"
    )
    private val EXPIRY_ANCHOR_WORDS = setOf("EXPIRY", "EXP", "CONTRACT EXPIRY", "SERIES", "MATURITY")

    data class SmartLocalAnalysisResult(
        val expectedFields: ExpectedSignalFields,
        val anchorHints: TemplateAnchorHints,
        val draft: LearnedTemplateDraft
    )

    /**
     * 100% offline, on-device structural & semantic signal format analyzer.
     * Works with zero internet, zero API keys, and zero cloud calls on any local Android device.
     */
    fun analyzeUnseenMessageSmart(
        rawMessage: String,
        category: String = "",
        channel: String = ""
    ): SmartLocalAnalysisResult {
        val cleanedMsg = rawMessage.trim()
        val lines = nonEmptyLines(cleanedMsg)
        val builtin = SignalParser.parseSignals(cleanedMsg, category, slRules = null, forexRrConfig = null).firstOrNull()

        var symbol: String? = null
        var symbolAnchor: String? = null
        var direction: String? = null
        var directionAnchor: String? = null
        var entryAnchor: String? = null
        val entries = mutableListOf<Double>()
        var entryMode = "limit"
        var slAnchor: String? = null
        var rawSl: Double? = null
        var slLineText = ""
        var targetsAnchor: String? = null
        val rawTargets = mutableListOf<Double>()
        val targetLinesText = StringBuilder()
        var optionType: String? = null
        var strikePrice: Double? = null
        var expiryDate: String? = null
        var expiryAnchor: String? = null
        val discoveredKeywords = linkedSetOf<String>()

        for (line in lines) {
            val m = LABELED_LINE_REGEX.find(line)
            if (m != null) {
                val rawLabel = m.groupValues[1].trim()
                val valuePart = m.groupValues[2].trim()
                val normLabel = normalizeForKeywordMatch(rawLabel)
                val cleanAnchor = cleanAnchorCandidate(rawLabel)

                when {
                    matchesAnchorFamily(normLabel, SYMBOL_ANCHOR_WORDS) -> {
                        if (symbol == null) {
                            val opt = OPTION_TYPE_REGEX.find(valuePart)?.value?.uppercase(Locale.US)
                            if (opt != null) optionType = if (opt == "CALL") "CE" else if (opt == "PUT") "PE" else opt
                            val cand = valuePart.split(Regex("""\s*(?:[:=|\-@$\u20B9]|\b(?:BUY|SELL|LONG|SHORT|NOW|CMP|CE|PE|CALL|PUT|FUT)\b|\d)"""), limit = 2).firstOrNull().orEmpty()
                            symbol = cleanExtractedSymbol(cand, category) ?: cleanExtractedSymbol(valuePart, category)
                            symbolAnchor = cleanAnchor
                            if (cleanAnchor != null) discoveredKeywords += cleanAnchor.uppercase(Locale.US)
                        }
                        if (direction == null) findDirectionInText(valuePart, emptyMap())?.let { direction = it }
                    }
                    matchesAnchorFamily(normLabel, DIRECTION_ANCHOR_WORDS) -> {
                        if (direction == null) {
                            direction = findDirectionInText(valuePart, emptyMap())
                            directionAnchor = cleanAnchor
                            if (cleanAnchor != null) discoveredKeywords += cleanAnchor.uppercase(Locale.US)
                        }
                    }
                    matchesAnchorFamily(normLabel, SL_ANCHOR_WORDS) -> {
                        val nums = parseAllNumbers(valuePart)
                        if (rawSl == null && nums.isNotEmpty()) {
                            rawSl = nums.first()
                            slAnchor = cleanAnchor
                            slLineText = line
                            if (cleanAnchor != null) discoveredKeywords += cleanAnchor.uppercase(Locale.US)
                        }
                    }
                    matchesAnchorFamily(normLabel, TARGET_ANCHOR_WORDS) -> {
                        val nums = parseAllNumbers(valuePart)
                        if (nums.isNotEmpty()) {
                            rawTargets += nums
                            if (targetsAnchor == null) {
                                targetsAnchor = cleanAnchor
                                if (cleanAnchor != null) discoveredKeywords += cleanAnchor.uppercase(Locale.US)
                            }
                            targetLinesText.append(' ').append(line)
                        }
                    }
                    matchesAnchorFamily(normLabel, ENTRY_ANCHOR_WORDS) -> {
                        val nums = parseAllNumbers(valuePart)
                        if (nums.isNotEmpty()) {
                            entries += nums
                            if (entryAnchor == null) {
                                entryAnchor = cleanAnchor
                                if (cleanAnchor != null) discoveredKeywords += cleanAnchor.uppercase(Locale.US)
                            }
                        } else if (Regex("""\b(NOW|CMP|MARKET)\b""", RegexOption.IGNORE_CASE).containsMatchIn(valuePart)) {
                            entryMode = "market_now"
                            if (entryAnchor == null) entryAnchor = cleanAnchor
                        }
                        if (direction == null) findDirectionInText(rawLabel, emptyMap())?.let { direction = it }
                    }
                    matchesAnchorFamily(normLabel, EXPIRY_ANCHOR_WORDS) -> {
                        expiryDate = EXPIRY_REGEX.find(valuePart)?.value?.trim() ?: valuePart.take(24)
                        expiryAnchor = cleanAnchor
                    }
                }
            } else {
                // Unlabeled line heuristics (e.g. "BUY GOLD 129650 129550", "TARGET 800 1500 POINT", "STOPLOSS 128500")
                val upper = normalizeForKeywordMatch(line)
                val firstWord = upper.split(' ').firstOrNull().orEmpty()
                val firstTwo = upper.split(' ').take(2).joinToString(" ")
                when {
                    matchesAnchorFamily(firstTwo, SL_ANCHOR_WORDS) || matchesAnchorFamily(firstWord, SL_ANCHOR_WORDS) -> {
                        val nums = parseAllNumbers(line)
                        if (rawSl == null && nums.isNotEmpty()) {
                            rawSl = nums.first()
                            slAnchor = cleanAnchorCandidate(line.substring(0, extractLineNumbersWithPos(line).first().second))
                            slLineText = line
                            slAnchor?.let { discoveredKeywords += it.uppercase(Locale.US) }
                        }
                    }
                    matchesAnchorFamily(firstTwo, TARGET_ANCHOR_WORDS) || matchesAnchorFamily(firstWord, TARGET_ANCHOR_WORDS) -> {
                        val nums = parseAllNumbers(line)
                        if (nums.isNotEmpty()) {
                            rawTargets += nums
                            if (targetsAnchor == null) {
                                targetsAnchor = cleanAnchorCandidate(line.substring(0, extractLineNumbersWithPos(line).first().second))
                                targetsAnchor?.let { discoveredKeywords += it.uppercase(Locale.US) }
                            }
                            targetLinesText.append(' ').append(line)
                        }
                    }
                    else -> {
                        val dirHit = findDirectionInText(line, emptyMap())
                        if (dirHit != null && direction == null) {
                            direction = dirHit
                            val nums = parseAllNumbers(line)
                            if (entries.isEmpty() && nums.isNotEmpty()) {
                                val optMatch = OPTION_TYPE_REGEX.find(line)
                                if (optMatch != null && nums.size >= 2) {
                                    optionType = when (optMatch.value.uppercase(Locale.US)) {
                                        "CALL", "CE" -> "CE"
                                        "PUT", "PE" -> "PE"
                                        else -> optMatch.value.uppercase(Locale.US)
                                    }
                                    strikePrice = nums.first()
                                    entries += nums.drop(1)
                                } else {
                                    entries += nums
                                }
                            }
                            if (symbol == null) {
                                val stripped = line
                                    .replace(Regex("""\b(BUY|SELL|LONG|SHORT|BULLISH|BEARISH|NOW|CMP|ABOVE|BELOW|AT|NEAR|AROUND|CE|PE|CALL|PUT|FUT|INTRADAY)\b""", RegexOption.IGNORE_CASE), " ")
                                    .replace(NUMBER_REGEX, " ")
                                symbol = cleanExtractedSymbol(stripped, category)
                            }
                        }
                    }
                }
            }
        }

        // Fill any still-missing fields from built-in SignalParser or message-wide scan
        if (symbol.isNullOrBlank()) symbol = builtin?.symbol
        if (direction.isNullOrBlank()) direction = builtin?.direction
        if (entries.isEmpty() && builtin?.entryPrice != null) {
            entries += builtin.entryPrice
            entries += builtin.additionalEntries
        }
        if (rawSl == null) rawSl = builtin?.stopLoss
        if (rawTargets.isEmpty() && !builtin?.targets.isNullOrEmpty()) {
            rawTargets += builtin!!.targets
        }
        if (optionType == null) optionType = builtin?.optionType
        if (strikePrice == null) strikePrice = builtin?.strikePrice
        if (expiryDate == null) expiryDate = builtin?.expiryDate ?: EXPIRY_REGEX.find(cleanedMsg)?.value?.trim()

        val entry1 = entries.firstOrNull()
        val extraEntries = if (entries.size > 1) entries.drop(1) else emptyList()

        // Infer BUY/SELL from price geometry if direction words were omitted
        if (direction == null && entry1 != null) {
            val firstTp = rawTargets.firstOrNull()
            direction = when {
                firstTp != null && rawSl != null && firstTp > entry1 && rawSl < entry1 -> "BUY"
                firstTp != null && rawSl != null && firstTp < entry1 && rawSl > entry1 -> "SELL"
                firstTp != null && firstTp > entry1 -> "BUY"
                firstTp != null && firstTp < entry1 -> "SELL"
                rawSl != null && rawSl < entry1 -> "BUY"
                rawSl != null && rawSl > entry1 -> "SELL"
                else -> "BUY"
            }
        }

        // Detect points/pips offset mode for targets & SL
        val targetText = targetLinesText.toString().ifBlank { cleanedMsg }
        val offsetMode = when {
            Regex("""\b(PIPS?)\b""", RegexOption.IGNORE_CASE).containsMatchIn(targetText) -> "pips_from_entry1"
            Regex("""\b(POINTS?|PTS?)\b""", RegexOption.IGNORE_CASE).containsMatchIn(targetText) -> "points_from_entry1"
            entry1 != null && rawTargets.isNotEmpty() && entry1 >= 100.0 && rawTargets.all { it > 0.0 && it < entry1 * 0.35 } -> "points_from_entry1"
            else -> "absolute"
        }
        val slOffsetMode = when {
            Regex("""\b(PIPS?)\b""", RegexOption.IGNORE_CASE).containsMatchIn(slLineText) -> "pips_from_entry1"
            Regex("""\b(POINTS?|PTS?)\b""", RegexOption.IGNORE_CASE).containsMatchIn(slLineText) -> "points_from_entry1"
            else -> "absolute"
        }

        val finalTargets = convertOffsets(
            rawValues = rawTargets,
            entry1 = entry1,
            direction = direction,
            symbol = symbol,
            category = category,
            offsetMode = offsetMode,
            isStopLoss = false
        )
        val finalSl = rawSl?.let {
            convertOffsets(
                rawValues = listOf(it),
                entry1 = entry1,
                direction = direction,
                symbol = symbol,
                category = category,
                offsetMode = slOffsetMode,
                isStopLoss = true
            ).firstOrNull()
        }

        if (entry1 == null && Regex("""\b(NOW|CMP|MARKET|AT\s+MARKET)\b""", RegexOption.IGNORE_CASE).containsMatchIn(cleanedMsg)) {
            entryMode = "market_now"
        }

        val expected = ExpectedSignalFields(
            symbol = symbol,
            direction = direction,
            entryPrice = entry1,
            additionalEntries = extraEntries,
            stopLoss = finalSl,
            targets = finalTargets,
            optionType = optionType,
            strikePrice = strikePrice,
            expiryDate = expiryDate,
            entryMode = entryMode,
            offsetMode = offsetMode,
            slOffsetMode = slOffsetMode
        )
        val hints = TemplateAnchorHints(
            symbolAnchor = symbolAnchor,
            directionAnchor = directionAnchor,
            entryAnchor = entryAnchor,
            stopLossAnchor = slAnchor,
            targetsAnchor = targetsAnchor,
            expiryAnchor = expiryAnchor,
            requiredKeywords = discoveredKeywords.take(4)
        )
        val draft = learnFromExample(
            rawMessage = cleanedMsg,
            expected = expected,
            category = category,
            channel = channel,
            preferOverBuiltin = true,
            aiHints = hints
        )
        return SmartLocalAnalysisResult(
            expectedFields = expected,
            anchorHints = hints,
            draft = draft
        )
    }

    private fun matchesAnchorFamily(normLabel: String, family: Set<String>): Boolean {
        if (normLabel.isEmpty()) return false
        if (normLabel in family) return true
        return family.any { key -> key.length >= 3 && (normLabel == key || normLabel.startsWith("$key ") || normLabel.endsWith(" $key")) }
    }

    /**
     * Synthesizes a deterministic, reusable FormatTemplateRuleSpec from a raw signal message and
     * expected fields, then immediately verifies it with a round-trip dry run.
     */
    fun learnFromExample(
        rawMessage: String,
        expected: ExpectedSignalFields,
        category: String = "",
        channel: String = "",
        preferOverBuiltin: Boolean = true,
        aiHints: TemplateAnchorHints? = null
    ): LearnedTemplateDraft {
        val cleanedMsg = rawMessage.trim()
        val lines = nonEmptyLines(cleanedMsg)
        val normExpectedSymbol = expected.symbol?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
        val normExpectedDir = normalizeDirection(expected.direction)
        val allExpectedEntries = buildList {
            expected.entryPrice?.let { add(it) }
            addAll(expected.additionalEntries)
        }

        // Auto-detect relative target offset mode if the user provided absolute target prices while raw text contains points/pips
        val detectedTargetOffset = detectOffsetMode(
            rawMessage = cleanedMsg,
            entry1 = expected.entryPrice,
            direction = normExpectedDir,
            expectedValues = expected.targets,
            symbol = normExpectedSymbol,
            category = category,
            explicitMode = expected.offsetMode
        )
        val detectedSlOffset = detectSlOffsetMode(
            rawMessage = cleanedMsg,
            entry1 = expected.entryPrice,
            direction = normExpectedDir,
            expectedSl = expected.stopLoss,
            symbol = normExpectedSymbol,
            category = category,
            explicitMode = expected.slOffsetMode
        )

        val rawExpectedTargets = toRawNumbersForSearch(
            expectedValues = expected.targets,
            entry1 = expected.entryPrice,
            direction = normExpectedDir,
            symbol = normExpectedSymbol,
            category = category,
            offsetMode = detectedTargetOffset,
            isStopLoss = false
        )
        val rawExpectedSl = expected.stopLoss?.let { sl ->
            toRawNumbersForSearch(
                expectedValues = listOf(sl),
                entry1 = expected.entryPrice,
                direction = normExpectedDir,
                symbol = normExpectedSymbol,
                category = category,
                offsetMode = detectedSlOffset,
                isStopLoss = true
            ).firstOrNull()
        }

        val directionRule = learnDirectionRule(lines, normExpectedDir, aiHints?.directionAnchor)
        val symbolRule = learnSymbolRule(lines, normExpectedSymbol, normExpectedDir, aiHints?.symbolAnchor)
        val entryRule = learnNumericFieldRule(
            lines = lines,
            expectedNumbers = allExpectedEntries,
            multiValue = true,
            preferredAnchor = aiHints?.entryAnchor,
            isMarketNow = expected.entryMode == "market_now" && allExpectedEntries.isEmpty()
        )
        val stopLossRule = learnNumericFieldRule(
            lines = lines,
            expectedNumbers = rawExpectedSl?.let { listOf(it) }.orEmpty(),
            multiValue = false,
            preferredAnchor = aiHints?.stopLossAnchor
        )
        val targetsRule = learnNumericFieldRule(
            lines = lines,
            expectedNumbers = rawExpectedTargets,
            multiValue = true,
            preferredAnchor = aiHints?.targetsAnchor
        )
        val optionTypeRule = expected.optionType?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }?.let { opt ->
            learnOptionTypeRule(lines, opt, aiHints?.optionTypeAnchor)
        }
        val strikeRule = expected.strikePrice?.let { strike ->
            learnNumericFieldRule(
                lines = lines,
                expectedNumbers = listOf(strike),
                multiValue = false,
                preferredAnchor = aiHints?.strikeAnchor
            )
        }
        val expiryRule = expected.expiryDate?.trim()?.takeIf { it.isNotEmpty() }?.let { exp ->
            learnExpiryRule(lines, exp, aiHints?.expiryAnchor)
        }

        val keywords = buildRequiredKeywords(
            symbolRule = symbolRule,
            directionRule = directionRule,
            entryRule = entryRule,
            stopLossRule = stopLossRule,
            targetsRule = targetsRule,
            aiHints = aiHints,
            lines = lines
        )

        val candidateSpec = FormatTemplateRuleSpec(
            version = 1,
            preferOverBuiltin = preferOverBuiltin,
            requiredKeywords = keywords,
            lineCountHint = lines.size,
            offsetMode = detectedTargetOffset,
            slOffsetMode = detectedSlOffset,
            defaultEntryMode = expected.entryMode.ifBlank { "limit" },
            symbolRule = symbolRule,
            directionRule = directionRule,
            entryRule = entryRule,
            stopLossRule = stopLossRule,
            targetsRule = targetsRule,
            optionTypeRule = optionTypeRule,
            strikePriceRule = strikeRule,
            expiryDateRule = expiryRule
        )

        val verification = verifyRoundTrip(cleanedMsg, candidateSpec, expected, category)
        val suggestedName = buildSuggestedName(channel, category, normExpectedSymbol, detectedTargetOffset)
        val explanation = buildString {
            append("Learned ")
            val anchors = listOfNotNull(
                symbolRule?.anchorLabel?.let { "Symbol('$it')" },
                entryRule?.anchorLabel?.let { "Entry('$it')" },
                stopLossRule?.anchorLabel?.let { "SL('$it')" },
                targetsRule?.anchorLabel?.let { "TP('$it')" }
            )
            if (anchors.isNotEmpty()) {
                append("anchors: ${anchors.joinToString(", ")}")
            } else {
                append("positional structure (${lines.size} lines)")
            }
            if (detectedTargetOffset != "absolute") {
                append(" • Targets offset: $detectedTargetOffset")
            }
            append(" • ${verification.summary}")
        }

        return LearnedTemplateDraft(
            suggestedName = suggestedName,
            ruleSpec = candidateSpec,
            verification = verification,
            explanation = explanation
        )
    }

    fun mergeRuleSpecs(
        existing: FormatTemplateRuleSpec,
        incoming: FormatTemplateRuleSpec
    ): FormatTemplateRuleSpec {
        fun mergeRule(a: FieldExtractorRule?, b: FieldExtractorRule?): FieldExtractorRule? {
            if (a == null) return b
            if (b == null) return a
            val anchors = (a.allAnchors() + b.allAnchors()).distinctBy { it.uppercase(Locale.US) }
            val regexes = (a.allRegexes() + b.allRegexes()).distinct()
            val mergedFixed = if (
                !a.fixedValue.isNullOrBlank() &&
                !b.fixedValue.isNullOrBlank() &&
                a.fixedValue.equals(b.fixedValue, ignoreCase = true)
            ) a.fixedValue else null
            val mergedMax = when {
                a.multiValue || b.multiValue -> if (a.numberMaxCount == b.numberMaxCount) a.numberMaxCount else null
                else -> a.numberMaxCount ?: b.numberMaxCount
            }
            return FieldExtractorRule(
                anchorLabel = anchors.firstOrNull(),
                anchorSynonyms = anchors.drop(1),
                lineIndex = a.lineIndex ?: b.lineIndex,
                tokenIndex = a.tokenIndex ?: b.tokenIndex,
                numberStartIndex = minOf(a.numberStartIndex ?: 0, b.numberStartIndex ?: 0)
                    .takeIf { a.numberStartIndex != null || b.numberStartIndex != null },
                numberMaxCount = mergedMax,
                regex = regexes.firstOrNull(),
                alternateRegexes = regexes.drop(1),
                fixedValue = mergedFixed,
                valueMap = a.valueMap + b.valueMap,
                multiValue = a.multiValue || b.multiValue
            )
        }

        val incomingUpper = incoming.requiredKeywords
            .map { normalizeForKeywordMatch(it) }
            .filter { it.isNotEmpty() }
            .toSet()
        // Keep only keywords present across BOTH examples; if anchors diverged cleanly (e.g. TP1 vs Target),
        // relaxing to empty avoids rejecting valid variations while field/anchor rules carry discrimination.
        val mergedKeywords = if (existing.requiredKeywords.isEmpty() || incomingUpper.isEmpty()) {
            emptyList()
        } else {
            existing.requiredKeywords
                .filter { normalizeForKeywordMatch(it) in incomingUpper }
                .distinctBy { normalizeForKeywordMatch(it) }
                .take(4)
        }

        return FormatTemplateRuleSpec(
            version = maxOf(existing.version, incoming.version),
            preferOverBuiltin = existing.preferOverBuiltin || incoming.preferOverBuiltin,
            requiredKeywords = mergedKeywords,
            lineCountHint = if (existing.lineCountHint == incoming.lineCountHint) existing.lineCountHint else 0,
            blockDelimiterRegex = existing.blockDelimiterRegex ?: incoming.blockDelimiterRegex,
            offsetMode = if (incoming.offsetMode != "absolute") incoming.offsetMode else existing.offsetMode,
            slOffsetMode = if (incoming.slOffsetMode != "absolute") incoming.slOffsetMode else existing.slOffsetMode,
            defaultEntryMode = if (incoming.defaultEntryMode != "limit") incoming.defaultEntryMode else existing.defaultEntryMode,
            symbolRule = mergeRule(existing.symbolRule, incoming.symbolRule),
            directionRule = mergeRule(existing.directionRule, incoming.directionRule),
            entryRule = mergeRule(existing.entryRule, incoming.entryRule),
            stopLossRule = mergeRule(existing.stopLossRule, incoming.stopLossRule),
            targetsRule = mergeRule(existing.targetsRule, incoming.targetsRule),
            optionTypeRule = mergeRule(existing.optionTypeRule, incoming.optionTypeRule),
            strikePriceRule = mergeRule(existing.strikePriceRule, incoming.strikePriceRule),
            expiryDateRule = mergeRule(existing.expiryDateRule, incoming.expiryDateRule)
        )
    }

    /**
     * Executes custom templates in strict specificity order: Channel -> Category -> Global.
     * Returns the winning match or null if no template applies cleanly.
     */
    fun parseWithTemplates(
        rawMessage: String,
        channel: String,
        category: String,
        templates: List<SignalFormatTemplateEntity>,
        builtinResults: List<ParsedSignal>? = null
    ): TemplateMatchOutcome? {
        val msg = rawMessage.trim()
        if (msg.isEmpty() || templates.isEmpty()) return null

        val normChannel = channel.trim().lowercase(Locale.US)
        val normCategory = category.trim().lowercase(Locale.US)
        val builtinFailedOrWeak = builtinResults.isNullOrEmpty() ||
            builtinResults.any { it.status != "parsed" || it.review == "required" || it.confidence < 0.72 }

        val applicable = templates.filter { tpl ->
            tpl.enabled == 1 && matchesScope(tpl, normChannel, normCategory)
        }.sortedWith(
            compareBy<SignalFormatTemplateEntity>(
                { scopeRank(it.scope) },
                { -it.priority },
                { -it.matchCount },
                { -it.id }
            )
        )

        var bestOutcome: TemplateMatchOutcome? = null
        for (tpl in applicable) {
            val spec = FormatTemplateRuleSpec.fromJsonString(tpl.templateJson)
            // Channel templates always try first when preferOverBuiltin is true;
            // Category/Global templates only override clean built-in parses if explicitly marked preferOverBuiltin.
            if (!builtinFailedOrWeak && tpl.scope != "channel" && !spec.preferOverBuiltin) {
                continue
            }
            if (!builtinFailedOrWeak && tpl.scope == "channel" && !spec.preferOverBuiltin) {
                continue
            }
            val evaluated = applyRuleSpec(msg, spec, category, tpl.name, tpl.scope) ?: continue
            val (parsedList, score) = evaluated
            if (parsedList.isEmpty()) continue
            val minThreshold = when (tpl.scope) {
                "channel" -> 0.55
                "category" -> 0.68
                else -> 0.75
            }
            if (score < minThreshold) continue
            if (bestOutcome == null ||
                scopeRank(tpl.scope) < scopeRank(bestOutcome.template.scope) ||
                (scopeRank(tpl.scope) == scopeRank(bestOutcome.template.scope) && score > bestOutcome.score)
            ) {
                bestOutcome = TemplateMatchOutcome(tpl, parsedList, score)
            }
        }
        return bestOutcome
    }

    /**
     * Applies a single FormatTemplateRuleSpec directly to a message (used for round-trip verification and testing).
     */
    fun applyRuleSpec(
        rawMessage: String,
        spec: FormatTemplateRuleSpec,
        category: String = "",
        templateName: String = "Custom Format",
        templateScope: String = "channel"
    ): Pair<List<ParsedSignal>, Double>? {
        val msg = rawMessage.trim()
        if (msg.isEmpty()) return null

        val blocks = splitBlocks(msg, spec.blockDelimiterRegex)
        val results = mutableListOf<ParsedSignal>()
        var totalScore = 0.0

        for (block in blocks) {
            val single = applyRuleSpecSingleBlock(block, spec, category, templateName, templateScope)
            if (single != null) {
                results += single.first
                totalScore += single.second
            }
        }
        if (results.isEmpty()) return null
        return results to (totalScore / results.size)
    }

    fun verifyRoundTrip(
        rawMessage: String,
        spec: FormatTemplateRuleSpec,
        expected: ExpectedSignalFields,
        category: String = ""
    ): TemplateVerificationReport {
        val applied = applyRuleSpec(rawMessage, spec, category, "Draft Preview", "channel")
        val parsed = applied?.first?.firstOrNull()
        if (parsed == null) {
            return TemplateVerificationReport(
                verified = false,
                score = 0.0,
                matchedFields = emptyList(),
                mismatchedFields = listOf("No fields matched during dry run"),
                previewSignal = null,
                summary = "Dry run did not match — check field values or add an anchor label."
            )
        }

        val matched = mutableListOf<String>()
        val mismatched = mutableListOf<String>()

        expected.symbol?.trim()?.takeIf { it.isNotEmpty() }?.let { expSym ->
            val a = canonicalCompareSymbol(expSym)
            val b = canonicalCompareSymbol(parsed.symbol.orEmpty())
            if (a == b || b.contains(a) || a.contains(b)) matched += "Symbol" else mismatched += "Symbol (got ${parsed.symbol ?: "none"})"
        }
        normalizeDirection(expected.direction)?.let { expDir ->
            if (parsed.direction == expDir) matched += "Direction" else mismatched += "Direction (got ${parsed.direction ?: "none"})"
        }
        expected.entryPrice?.let { expE1 ->
            if (parsed.entryPrice != null && approxEqual(parsed.entryPrice, expE1)) {
                matched += "Entry 1"
            } else {
                mismatched += "Entry 1 (got ${parsed.entryPrice ?: "none"})"
            }
        }
        if (expected.additionalEntries.isNotEmpty()) {
            val ok = expected.additionalEntries.all { exp -> parsed.additionalEntries.any { approxEqual(it, exp) } }
            if (ok) matched += "Extra Entries" else mismatched += "Extra Entries (got ${parsed.additionalEntries})"
        }
        expected.stopLoss?.let { expSl ->
            if (parsed.stopLoss != null && approxEqual(parsed.stopLoss, expSl)) {
                matched += "Stop Loss"
            } else {
                mismatched += "Stop Loss (got ${parsed.stopLoss ?: "none"})"
            }
        }
        if (expected.targets.isNotEmpty()) {
            val ok = expected.targets.size == parsed.targets.size &&
                expected.targets.zip(parsed.targets).all { (e, g) -> approxEqual(e, g) }
            if (ok) matched += "Targets (${expected.targets.size})" else mismatched += "Targets (got ${parsed.targets})"
        }
        expected.optionType?.trim()?.takeIf { it.isNotEmpty() }?.let { expOpt ->
            if (parsed.optionType.equals(expOpt, ignoreCase = true)) matched += "Option Type" else mismatched += "Option Type"
        }
        expected.strikePrice?.let { expStrike ->
            if (parsed.strikePrice != null && approxEqual(parsed.strikePrice, expStrike)) matched += "Strike" else mismatched += "Strike"
        }
        expected.expiryDate?.trim()?.takeIf { it.isNotEmpty() }?.let { expExpiry ->
            if (!parsed.expiryDate.isNullOrBlank()) matched += "Expiry" else mismatched += "Expiry"
        }

        val total = (matched.size + mismatched.size).coerceAtLeast(1)
        val score = matched.size.toDouble() / total.toDouble()
        val verified = mismatched.isEmpty() && matched.isNotEmpty()
        val summary = if (verified) {
            "Verified 100% round-trip match (${matched.joinToString(", ")})"
        } else {
            "Matched ${matched.size}/$total fields • Check: ${mismatched.joinToString(", ")}"
        }
        return TemplateVerificationReport(
            verified = verified,
            score = score,
            matchedFields = matched,
            mismatchedFields = mismatched,
            previewSignal = parsed,
            summary = summary
        )
    }

    // -------------------------------------------------------------------------
    // Core Single-Block Execution
    // -------------------------------------------------------------------------

    private fun applyRuleSpecSingleBlock(
        block: String,
        spec: FormatTemplateRuleSpec,
        category: String,
        templateName: String,
        templateScope: String
    ): Pair<ParsedSignal, Double>? {
        val lines = nonEmptyLines(block)
        if (lines.isEmpty()) return null

        val upperBlock = normalizeForKeywordMatch(block)
        val keywordScore = if (spec.requiredKeywords.isEmpty()) {
            1.0
        } else {
            val hits = spec.requiredKeywords.count { kw ->
                val normKw = normalizeForKeywordMatch(kw)
                normKw.isNotEmpty() && upperBlock.contains(normKw)
            }
            hits.toDouble() / spec.requiredKeywords.size.toDouble()
        }
        // Reject completely unrelated messages early if required structural anchors are missing
        if (spec.requiredKeywords.isNotEmpty() && keywordScore < 0.5) {
            return null
        }

        val optionType = extractOptionType(block, lines, spec.optionTypeRule)
        val direction = extractDirection(block, lines, spec.directionRule)
        val symbol = normalizeExtractedSymbolForCategory(
            extractSymbol(block, lines, spec.symbolRule, direction, category),
            category,
            optionType
        )
        val entryNums = extractNumbers(block, lines, spec.entryRule)
        val rawSl = extractNumbers(block, lines, spec.stopLossRule).firstOrNull()
        val rawTargets = extractNumbers(block, lines, spec.targetsRule)
        val strikePrice = extractNumbers(block, lines, spec.strikePriceRule).firstOrNull()
        val expiryDate = extractExpiry(block, lines, spec.expiryDateRule)

        val entry1 = entryNums.firstOrNull()
        val extraEntries = if (entryNums.size > 1) entryNums.drop(1) else emptyList()
        val entryMode = if (entry1 == null && (spec.defaultEntryMode == "market_now" ||
                Regex("""\b(NOW|CMP|MARKET|AT\s+MARKET)\b""", RegexOption.IGNORE_CASE).containsMatchIn(block))
        ) {
            "market_now"
        } else {
            spec.defaultEntryMode.ifBlank { "limit" }
        }

        val finalTargets = convertOffsets(
            rawValues = rawTargets,
            entry1 = entry1,
            direction = direction,
            symbol = symbol,
            category = category,
            offsetMode = spec.offsetMode,
            isStopLoss = false
        )
        val finalSl = rawSl?.let {
            convertOffsets(
                rawValues = listOf(it),
                entry1 = entry1,
                direction = direction,
                symbol = symbol,
                category = category,
                offsetMode = spec.slOffsetMode,
                isStopLoss = true
            ).firstOrNull()
        }

        // Compute structural confidence score
        var earned = 0.0
        var possible = 0.0
        if (spec.symbolRule != null) {
            possible += 0.25
            if (!symbol.isNullOrBlank()) earned += 0.25
        }
        if (spec.directionRule != null) {
            possible += 0.20
            if (!direction.isNullOrBlank()) earned += 0.20
        }
        if (spec.entryRule != null) {
            possible += 0.25
            if (entry1 != null || entryMode == "market_now") earned += 0.25
        }
        if (spec.stopLossRule != null) {
            possible += 0.15
            if (finalSl != null) earned += 0.15
        }
        if (spec.targetsRule != null) {
            possible += 0.15
            if (finalTargets.isNotEmpty()) earned += 0.15
        }
        val fieldScore = if (possible > 0.0) earned / possible else 0.0
        val combinedScore = (fieldScore * 0.72) + (keywordScore * 0.28)

        // Require at least direction + (entry or market_now) and (symbol or fixed symbol)
        val hasCore = !symbol.isNullOrBlank() && !direction.isNullOrBlank() &&
            (entry1 != null || entryMode == "market_now")
        val status = if (hasCore && combinedScore >= 0.60) "parsed" else "needs_review"
        val review = if (status == "parsed") "not_required" else "required"

        val explanation = buildString {
            append("Matched custom format '$templateName' ($templateScope): ")
            append("symbol=${symbol ?: "?"}, dir=${direction ?: "?"}, ")
            append("entry=${entry1 ?: entryMode}")
            if (extraEntries.isNotEmpty()) append("/${extraEntries.joinToString("/")}")
            if (finalSl != null) append(" | SL=$finalSl")
            if (finalTargets.isNotEmpty()) append(" | TPs=${finalTargets.joinToString("/")}")
            if (spec.offsetMode != "absolute") append(" (${spec.offsetMode})")
        }

        val parsed = ParsedSignal(
            category = category,
            symbol = symbol,
            direction = direction,
            entryPrice = entry1,
            additionalEntries = extraEntries,
            stopLoss = finalSl,
            targets = finalTargets,
            optionType = optionType,
            strikePrice = strikePrice,
            expiryDate = expiryDate,
            entryMode = entryMode,
            status = status,
            confidence = combinedScore.coerceIn(0.0, 0.99),
            review = review,
            explanation = explanation
        )
        return parsed to combinedScore
    }

    // -------------------------------------------------------------------------
    // Local Rule Learning Helpers
    // -------------------------------------------------------------------------

    private fun learnDirectionRule(
        lines: List<String>,
        expectedDir: String?,
        preferredAnchor: String?
    ): FieldExtractorRule? {
        if (expectedDir == null) return null
        val dirWordRegex = Regex("""\b(BUY|SELL|LONG|SHORT|BULLISH|BEARISH|BUYING|SELLING)\b""", RegexOption.IGNORE_CASE)
        lines.forEachIndexed { idx, line ->
            val match = dirWordRegex.find(line)
            if (match != null && normalizeDirection(match.value) == expectedDir) {
                val anchor = cleanAnchorCandidate(preferredAnchor)
                    ?: extractAnchorBeforeIndex(line, match.range.first)
                val tokenIdx = tokenizeWords(line).indexOfFirst { normalizeDirection(it) == expectedDir }
                    .takeIf { it >= 0 }
                return FieldExtractorRule(
                    anchorLabel = anchor,
                    lineIndex = idx,
                    tokenIndex = tokenIdx,
                    regex = if (!anchor.isNullOrBlank()) {
                        """(?i)${Regex.escape(anchor)}[\s:=->•|\-]*\b(BUY|SELL|LONG|SHORT|BULLISH|BEARISH)\b"""
                    } else null
                )
            }
        }
        return FieldExtractorRule(fixedValue = expectedDir)
    }

    private fun learnSymbolRule(
        lines: List<String>,
        expectedSymbol: String?,
        expectedDir: String?,
        preferredAnchor: String?
    ): FieldExtractorRule? {
        if (expectedSymbol == null) return null
        val searchVariants = buildSymbolSearchVariants(expectedSymbol)

        lines.forEachIndexed { idx, line ->
            val upperLine = line.uppercase(Locale.US)
            for (variant in searchVariants) {
                val pos = upperLine.indexOf(variant)
                if (pos >= 0) {
                    val anchor = cleanAnchorCandidate(preferredAnchor)
                        ?: extractAnchorBeforeIndex(line, pos)
                    val words = tokenizeWords(line)
                    val tokenIdx = words.indexOfFirst { w ->
                        val uw = w.uppercase(Locale.US)
                        uw == variant || variant.startsWith("$uw ") || canonicalCompareSymbol(uw) == canonicalCompareSymbol(expectedSymbol)
                    }.takeIf { it >= 0 }

                    val buyThenSymRegex =
                        """(?im)\b(?:BUY|SELL|LONG|SHORT)\s+(?:ONLY\s+)?([A-Za-z][A-Za-z0-9/ &._-]{1,28}?)(?=\s*(?:[:=|\-@$\u20B9]|\b(?:NOW|CMP|ABOVE|BELOW|AT|NEAR|AROUND|CE|PE|CALL|PUT|FUT)\b|\d|$))"""
                    val symThenBuyRegex =
                        """(?im)^[^\p{L}\p{N}]*([A-Za-z][A-Za-z0-9/ &._-]{1,28}?)\s+\b(?:BUY|SELL|LONG|SHORT)\b"""

                    // Build a generalized regex so ANY future symbol in the same slot is captured!
                    var altRegexes: List<String> = emptyList()
                    val genRegex = when {
                        !anchor.isNullOrBlank() && anchor.uppercase(Locale.US) !in BUY_TOKENS && anchor.uppercase(Locale.US) !in SELL_TOKENS -> {
                            """(?im)${Regex.escape(anchor)}[\s:=->•|\-]*([A-Za-z][A-Za-z0-9/ &._-]{1,28}?)(?=\s*(?:[:=|\-@$\u20B9]|\b(?:BUY|SELL|LONG|SHORT|NOW|CMP|ABOVE|BELOW|AT|CE|PE|CALL|PUT|FUT)\b|\d|$))"""
                        }
                        expectedDir != null && Regex("""\b(BUY|SELL|LONG|SHORT)\b""", RegexOption.IGNORE_CASE).find(line)?.range?.last?.let { it < pos } == true -> {
                            // Pattern: BUY <SYMBOL> <PRICE> (plus fallback <SYMBOL> BUY)
                            altRegexes = listOf(symThenBuyRegex)
                            buyThenSymRegex
                        }
                        expectedDir != null && Regex("""\b(BUY|SELL|LONG|SHORT)\b""", RegexOption.IGNORE_CASE).find(line)?.range?.first?.let { it > pos } == true -> {
                            // Pattern: <SYMBOL> BUY <PRICE> (plus fallback BUY <SYMBOL>)
                            altRegexes = listOf(buyThenSymRegex)
                            symThenBuyRegex
                        }
                        else -> null
                    }

                    return FieldExtractorRule(
                        anchorLabel = anchor?.takeIf { it.uppercase(Locale.US) !in BUY_TOKENS && it.uppercase(Locale.US) !in SELL_TOKENS },
                        lineIndex = idx,
                        tokenIndex = tokenIdx,
                        regex = genRegex,
                        alternateRegexes = altRegexes
                    )
                }
            }
        }

        // Symbol did not appear in text (e.g., dedicated single-instrument channel) -> store as fixed symbol
        return FieldExtractorRule(fixedValue = expectedSymbol)
    }

    private fun learnNumericFieldRule(
        lines: List<String>,
        expectedNumbers: List<Double>,
        multiValue: Boolean,
        preferredAnchor: String?,
        isMarketNow: Boolean = false
    ): FieldExtractorRule? {
        if (isMarketNow) {
            return FieldExtractorRule(fixedValue = "MARKET_NOW")
        }
        if (expectedNumbers.isEmpty()) return null

        // Find the line containing the best match of expectedNumbers
        var bestLineIdx = -1
        var bestHitCount = 0
        var bestFirstMatchStart = -1
        var bestNumberStartIdx = 0

        lines.forEachIndexed { idx, line ->
            val found = extractLineNumbersWithPos(line)
            if (found.isEmpty()) return@forEachIndexed
            var hits = 0
            var firstPos = Int.MAX_VALUE
            var firstNumIdx = Int.MAX_VALUE
            for (exp in expectedNumbers) {
                val matchIdx = found.indexOfFirst { approxEqual(it.first, exp) }
                if (matchIdx >= 0) {
                    hits++
                    if (found[matchIdx].second < firstPos) firstPos = found[matchIdx].second
                    if (matchIdx < firstNumIdx) firstNumIdx = matchIdx
                }
            }
            if (hits > bestHitCount) {
                bestHitCount = hits
                bestLineIdx = idx
                bestFirstMatchStart = firstPos
                bestNumberStartIdx = firstNumIdx
            }
        }

        if (bestLineIdx < 0) {
            return cleanAnchorCandidate(preferredAnchor)?.let { anchor ->
                FieldExtractorRule(anchorLabel = anchor, multiValue = multiValue)
            }
        }

        val line = lines[bestLineIdx]
        val lineNumbers = extractLineNumbersWithPos(line)
        val anchor = cleanAnchorCandidate(preferredAnchor)
            ?: extractAnchorBeforeIndex(line, bestFirstMatchStart)

        // Check if ALL numbers after anchor on this line belong to this field or only a slice
        val numbersAfterAnchor = if (!anchor.isNullOrBlank()) {
            val afterPos = findAnchorEndInLine(line, anchor)
            if (afterPos >= 0) {
                extractLineNumbersWithPos(line.substring(afterPos))
            } else lineNumbers
        } else {
            lineNumbers
        }

        val numStartInSlice = if (!anchor.isNullOrBlank()) {
            numbersAfterAnchor.indexOfFirst { approxEqual(it.first, expectedNumbers.first()) }.coerceAtLeast(0)
        } else {
            bestNumberStartIdx
        }

        val maxCount = when {
            !multiValue -> 1
            numbersAfterAnchor.size > expectedNumbers.size -> expectedNumbers.size
            else -> null // capture all numbers on this anchor line (allows 2, 3, 4+ targets dynamically!)
        }

        return FieldExtractorRule(
            anchorLabel = anchor,
            lineIndex = bestLineIdx,
            numberStartIndex = numStartInSlice,
            numberMaxCount = maxCount,
            multiValue = multiValue
        )
    }

    private fun learnOptionTypeRule(lines: List<String>, expectedOpt: String, preferredAnchor: String?): FieldExtractorRule {
        val normOpt = when (expectedOpt.uppercase(Locale.US)) {
            "CALL", "CE" -> "CE"
            "PUT", "PE" -> "PE"
            else -> expectedOpt.uppercase(Locale.US)
        }
        lines.forEachIndexed { idx, line ->
            val m = OPTION_TYPE_REGEX.find(line)
            if (m != null) {
                val found = when (m.value.uppercase(Locale.US)) {
                    "CALL", "CE" -> "CE"
                    "PUT", "PE" -> "PE"
                    else -> m.value.uppercase(Locale.US)
                }
                if (found == normOpt) {
                    return FieldExtractorRule(
                        anchorLabel = cleanAnchorCandidate(preferredAnchor),
                        lineIndex = idx,
                        regex = """(?i)\b(CE|PE|CALL|PUT)\b"""
                    )
                }
            }
        }
        return FieldExtractorRule(fixedValue = normOpt)
    }

    private fun learnExpiryRule(lines: List<String>, expectedExpiry: String, preferredAnchor: String?): FieldExtractorRule {
        lines.forEachIndexed { idx, line ->
            val m = EXPIRY_REGEX.find(line)
            if (m != null) {
                return FieldExtractorRule(
                    anchorLabel = cleanAnchorCandidate(preferredAnchor) ?: extractAnchorBeforeIndex(line, m.range.first),
                    lineIndex = idx,
                    regex = EXPIRY_REGEX.pattern
                )
            }
        }
        return FieldExtractorRule(fixedValue = expectedExpiry)
    }

    // -------------------------------------------------------------------------
    // Runtime Extraction Helpers
    // -------------------------------------------------------------------------

    private fun extractDirection(block: String, lines: List<String>, rule: FieldExtractorRule?): String? {
        if (rule == null) return null
        if (!rule.fixedValue.isNullOrBlank()) return normalizeDirection(rule.fixedValue)

        for (pattern in rule.allRegexes()) {
            runCatching { Regex(pattern) }.getOrNull()?.find(block)?.let { m ->
                val raw = m.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: m.value
                normalizeDirection(rule.valueMap[raw.uppercase(Locale.US)] ?: raw)?.let { return it }
            }
        }

        for (anchor in rule.allAnchors()) {
            findSegmentAfterAnchor(lines, anchor)?.let { seg ->
                findDirectionInText(seg, rule.valueMap)?.let { return it }
            }
        }

        rule.lineIndex?.let { idx ->
            lines.getOrNull(idx)?.let { line ->
                findDirectionInText(line, rule.valueMap)?.let { return it }
            }
        }

        return findDirectionInText(block, rule.valueMap)
    }

    private fun extractSymbol(
        block: String,
        lines: List<String>,
        rule: FieldExtractorRule?,
        extractedDir: String?,
        category: String
    ): String? {
        if (rule == null) return null
        if (!rule.fixedValue.isNullOrBlank()) return cleanExtractedSymbol(rule.fixedValue, category)

        for (pattern in rule.allRegexes()) {
            runCatching { Regex(pattern) }.getOrNull()?.find(block)?.let { m ->
                val raw = m.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: m.value
                val cleaned = cleanExtractedSymbol(rule.valueMap[raw.uppercase(Locale.US)] ?: raw, category)
                if (!cleaned.isNullOrBlank()) return cleaned
            }
        }

        for (anchor in rule.allAnchors()) {
            findSegmentAfterAnchor(lines, anchor)?.let { seg ->
                val cand = seg.split(Regex("""\s*(?:[:=|\-@$\u20B9]|\b(?:BUY|SELL|LONG|SHORT|NOW|CMP|ABOVE|BELOW|AT)\b|\d)"""), limit = 2)
                    .firstOrNull().orEmpty()
                val cleaned = cleanExtractedSymbol(cand, category)
                if (!cleaned.isNullOrBlank()) return cleaned
            }
        }

        rule.lineIndex?.let { idx ->
            lines.getOrNull(idx)?.let { line ->
                val words = tokenizeWords(line)
                val ti = rule.tokenIndex
                if (ti != null && ti in words.indices) {
                    // Combine multi-word instrument names like CRUDE OIL COMEX or NATURAL GAS
                    val collected = mutableListOf<String>()
                    for (k in ti until words.size) {
                        val w = words[k]
                        val uw = w.uppercase(Locale.US)
                        if (uw in BUY_TOKENS || uw in SELL_TOKENS || uw in setOf("NOW", "CMP", "ABOVE", "BELOW", "AT", "SL", "TP", "TARGET", "STOPLOSS", "CE", "PE", "CALL", "PUT")) break
                        if (NUMBER_REGEX.matches(w)) break
                        collected += w
                        if (collected.size >= 3) break
                    }
                    val cleaned = cleanExtractedSymbol(collected.joinToString(" "), category)
                    if (!cleaned.isNullOrBlank()) return cleaned
                }
                // Fallback: remove direction & numbers from that line
                val stripped = line
                    .replace(Regex("""\b(BUY|SELL|LONG|SHORT|NOW|CMP|ABOVE|BELOW|AT|NEAR)\b""", RegexOption.IGNORE_CASE), " ")
                    .replace(NUMBER_REGEX, " ")
                val cleaned = cleanExtractedSymbol(stripped, category)
                if (!cleaned.isNullOrBlank()) return cleaned
            }
        }

        return null
    }

    private fun extractNumbers(block: String, lines: List<String>, rule: FieldExtractorRule?): List<Double> {
        if (rule == null) return emptyList()
        if (rule.fixedValue == "MARKET_NOW") return emptyList()
        if (!rule.fixedValue.isNullOrBlank()) {
            return parseAllNumbers(rule.fixedValue)
        }

        for (pattern in rule.allRegexes()) {
            val rx = runCatching { Regex(pattern) }.getOrNull()
            if (rx != null) {
                val m = rx.find(block)
                if (m != null) {
                    val seg = m.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: m.value
                    val nums = parseAllNumbers(seg)
                    if (nums.isNotEmpty()) return sliceNumbers(nums, rule)
                }
            }
        }

        for (anchor in rule.allAnchors()) {
            val anchorSegments = findAllSegmentsAfterAnchor(lines, anchor)
            if (anchorSegments.isNotEmpty()) {
                val collected = mutableListOf<Double>()
                for (seg in anchorSegments) {
                    // Stop at another known label if multiple fields share a line (e.g. "ENTRY 100 SL 90 TP 120")
                    val clipped = clipSegmentAtNextLabel(seg, anchor)
                    collected += parseAllNumbers(clipped)
                    if (!rule.multiValue && collected.isNotEmpty()) break
                }
                if (collected.isNotEmpty()) {
                    return sliceNumbers(collected, rule)
                }
            }
        }

        rule.lineIndex?.let { idx ->
            lines.getOrNull(idx)?.let { line ->
                val nums = parseAllNumbers(line)
                if (nums.isNotEmpty()) {
                    return sliceNumbers(nums, rule)
                }
            }
        }

        return emptyList()
    }

    private fun extractOptionType(block: String, lines: List<String>, rule: FieldExtractorRule?): String? {
        if (rule == null) return null
        if (!rule.fixedValue.isNullOrBlank()) return rule.fixedValue
        val scopeText = rule.lineIndex?.let { lines.getOrNull(it) } ?: block
        val m = OPTION_TYPE_REGEX.find(scopeText) ?: OPTION_TYPE_REGEX.find(block) ?: return null
        return when (m.value.uppercase(Locale.US)) {
            "CALL", "CE" -> "CE"
            "PUT", "PE" -> "PE"
            else -> m.value.uppercase(Locale.US)
        }
    }

    private fun extractExpiry(block: String, lines: List<String>, rule: FieldExtractorRule?): String? {
        if (rule == null) return null
        if (!rule.fixedValue.isNullOrBlank()) return rule.fixedValue
        val seg = rule.allAnchors().firstNotNullOfOrNull { findSegmentAfterAnchor(lines, it) }
            ?: rule.lineIndex?.let { lines.getOrNull(it) }
            ?: block
        return EXPIRY_REGEX.find(seg)?.value?.trim() ?: EXPIRY_REGEX.find(block)?.value?.trim()
    }

    // -------------------------------------------------------------------------
    // Offset & Pip Math
    // -------------------------------------------------------------------------

    private fun detectOffsetMode(
        rawMessage: String,
        entry1: Double?,
        direction: String?,
        expectedValues: List<Double>,
        symbol: String?,
        category: String,
        explicitMode: String
    ): String {
        if (explicitMode == "points_from_entry1" || explicitMode == "pips_from_entry1") {
            return explicitMode
        }
        if (entry1 == null || direction == null || expectedValues.isEmpty()) return "absolute"
        val rawNums = parseAllNumbers(rawMessage)
        // If expected targets already appear verbatim in rawMessage, it's absolute
        if (expectedValues.all { exp -> rawNums.any { approxEqual(it, exp) } }) {
            return "absolute"
        }
        val sign = if (direction == "BUY") 1.0 else -1.0
        val pointDiffs = expectedValues.map { roundTo4((it - entry1) * sign) }
        if (pointDiffs.all { it > 0.0 && rawNums.any { r -> approxEqual(r, it) } }) {
            return "points_from_entry1"
        }
        val pipSize = pipUnitFor(symbol, category)
        if (pipSize != 1.0) {
            val pipDiffs = expectedValues.map { roundTo4(((it - entry1) * sign) / pipSize) }
            if (pipDiffs.all { it > 0.0 && rawNums.any { r -> approxEqual(r, it) } }) {
                return "pips_from_entry1"
            }
        }
        return "absolute"
    }

    private fun detectSlOffsetMode(
        rawMessage: String,
        entry1: Double?,
        direction: String?,
        expectedSl: Double?,
        symbol: String?,
        category: String,
        explicitMode: String
    ): String {
        if (explicitMode == "points_from_entry1" || explicitMode == "pips_from_entry1") {
            return explicitMode
        }
        if (entry1 == null || direction == null || expectedSl == null) return "absolute"
        val rawNums = parseAllNumbers(rawMessage)
        if (rawNums.any { approxEqual(it, expectedSl) }) return "absolute"
        val sign = if (direction == "BUY") -1.0 else 1.0
        val ptDiff = roundTo4((expectedSl - entry1) * sign)
        if (ptDiff > 0.0 && rawNums.any { approxEqual(it, ptDiff) }) return "points_from_entry1"
        val pipSize = pipUnitFor(symbol, category)
        if (pipSize != 1.0) {
            val pipDiff = roundTo4(((expectedSl - entry1) * sign) / pipSize)
            if (pipDiff > 0.0 && rawNums.any { approxEqual(it, pipDiff) }) return "pips_from_entry1"
        }
        return "absolute"
    }

    private fun toRawNumbersForSearch(
        expectedValues: List<Double>,
        entry1: Double?,
        direction: String?,
        symbol: String?,
        category: String,
        offsetMode: String,
        isStopLoss: Boolean
    ): List<Double> {
        if (offsetMode == "absolute" || entry1 == null || direction == null) return expectedValues
        val sign = if (direction == "BUY") (if (isStopLoss) -1.0 else 1.0) else (if (isStopLoss) 1.0 else -1.0)
        val unit = if (offsetMode == "pips_from_entry1") pipUnitFor(symbol, category) else 1.0
        return expectedValues.map { exp -> roundTo4(((exp - entry1) * sign) / unit) }.filter { it > 0.0 }
    }

    private fun convertOffsets(
        rawValues: List<Double>,
        entry1: Double?,
        direction: String?,
        symbol: String?,
        category: String,
        offsetMode: String,
        isStopLoss: Boolean
    ): List<Double> {
        if (offsetMode == "absolute" || entry1 == null || direction == null) return rawValues
        val sign = if (direction == "BUY") (if (isStopLoss) -1.0 else 1.0) else (if (isStopLoss) 1.0 else -1.0)
        val unit = if (offsetMode == "pips_from_entry1") pipUnitFor(symbol, category) else 1.0
        return rawValues.map { delta -> roundTo4(entry1 + (sign * abs(delta) * unit)) }
    }

    private fun pipUnitFor(symbol: String?, category: String): Double {
        val sym = symbol.orEmpty().uppercase(Locale.US).replace("/", "")
        if (category.lowercase(Locale.US) !in setOf("forex", "fx")) return 1.0
        return when {
            sym.contains("XAU") || sym.contains("GOLD") || sym.contains("XAG") || sym.contains("USOIL") ||
                sym.contains("US30") || sym.contains("NAS") || sym.contains("SPX") -> 1.0
            sym.endsWith("JPY") -> 0.01
            else -> 0.0001
        }
    }

    // -------------------------------------------------------------------------
    // Utility Helpers
    // -------------------------------------------------------------------------

    private fun matchesScope(tpl: SignalFormatTemplateEntity, normChannel: String, normCategory: String): Boolean {
        return when (tpl.scope.lowercase(Locale.US)) {
            "channel" -> {
                val tc = tpl.channelName.orEmpty().trim().lowercase(Locale.US)
                tc.isNotEmpty() && normChannel.isNotEmpty() && tc == normChannel
            }
            "category" -> {
                val tcat = tpl.category.orEmpty().trim().lowercase(Locale.US)
                tcat.isNotEmpty() && normCategory.isNotEmpty() && tcat == normCategory
            }
            "global" -> true
            else -> false
        }
    }

    private fun scopeRank(scope: String): Int = when (scope.lowercase(Locale.US)) {
        "channel" -> 0
        "category" -> 1
        else -> 2
    }

    private fun splitBlocks(msg: String, blockDelimiterRegex: String?): List<String> {
        if (blockDelimiterRegex.isNullOrBlank()) return listOf(msg)
        val rx = runCatching { Regex(blockDelimiterRegex) }.getOrNull() ?: return listOf(msg)
        val parts = msg.split(rx).map { it.trim() }.filter { it.isNotEmpty() }
        return parts.ifEmpty { listOf(msg) }
    }

    private fun nonEmptyLines(text: String): List<String> =
        text.replace("\r\n", "\n").split('\n').map { it.trim() }.filter { it.isNotEmpty() }

    private fun normalizeDirection(raw: String?): String? {
        val up = raw?.trim()?.uppercase(Locale.US)?.replace(Regex("""[^A-Z]"""), "") ?: return null
        return when {
            up in BUY_TOKENS || up == "BUY" -> "BUY"
            up in SELL_TOKENS || up == "SELL" -> "SELL"
            else -> null
        }
    }

    private fun findDirectionInText(text: String, valueMap: Map<String, String>): String? {
        for ((k, v) in valueMap) {
            if (k.isNotBlank() && Regex("""\b${Regex.escape(k)}\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
                normalizeDirection(v)?.let { return it }
            }
        }
        val m = Regex("""\b(BUY|SELL|LONG|SHORT|BULLISH|BEARISH|BUYING|SELLING)\b""", RegexOption.IGNORE_CASE).find(text)
            ?: return null
        return normalizeDirection(m.value)
    }

    private fun extractLineNumbersWithPos(line: String): List<Pair<Double, Int>> =
        NUMBER_REGEX.findAll(line).mapNotNull { m ->
            val cleaned = m.value.replace(",", "")
            cleaned.toDoubleOrNull()?.let { it to m.range.first }
        }.toList()

    private fun parseAllNumbers(text: String): List<Double> =
        NUMBER_REGEX.findAll(text).mapNotNull { m ->
            m.value.replace(",", "").toDoubleOrNull()
        }.toList()

    private fun sliceNumbers(nums: List<Double>, rule: FieldExtractorRule): List<Double> {
        val start = (rule.numberStartIndex ?: 0).coerceAtLeast(0)
        if (start >= nums.size) return if (!rule.multiValue) listOfNotNull(nums.firstOrNull()) else nums
        val dropped = nums.drop(start)
        val max = rule.numberMaxCount
        return when {
            !rule.multiValue -> listOfNotNull(dropped.firstOrNull())
            max != null && max > 0 -> dropped.take(max)
            else -> dropped
        }
    }

    private fun extractAnchorBeforeIndex(line: String, idx: Int): String? {
        if (idx <= 0) return null
        val prefix = line.substring(0, idx)
        // Take the text after the last number (if any) so on "BUY GOLD 3750 SL 3680" the anchor before 3680 is "SL"
        val lastNumEnd = NUMBER_REGEX.findAll(prefix).lastOrNull()?.range?.last?.plus(1) ?: 0
        val tail = prefix.substring(lastNumEnd)
        return cleanAnchorCandidate(tail)
    }

    private fun cleanAnchorCandidate(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw
            .replace(Regex("""[^\p{L}\p{N}\s/]+"""), " ")
            .replace(MULTI_SPACE, " ")
            .trim()
        if (cleaned.length < 2 || cleaned.length > 36) return null
        if (cleaned.all { it.isDigit() || it == ' ' }) return null
        // Keep last up to 3 words so verbose preamble doesn't overfit
        val words = cleaned.split(' ').filter { it.isNotBlank() }
        val trimmed = if (words.size > 3) words.takeLast(3).joinToString(" ") else cleaned
        return trimmed.takeIf { it.length >= 2 }
    }

    private fun findAnchorEndInLine(line: String, anchor: String): Int {
        val rx = buildFlexibleAnchorRegex(anchor)
        return rx.find(line)?.range?.last?.plus(1) ?: -1
    }

    private fun findSegmentAfterAnchor(lines: List<String>, anchor: String): String? =
        findAllSegmentsAfterAnchor(lines, anchor).firstOrNull()

    private fun findAllSegmentsAfterAnchor(lines: List<String>, anchor: String): List<String> {
        val rx = buildFlexibleAnchorRegex(anchor)
        val out = mutableListOf<String>()
        for (line in lines) {
            val m = rx.find(line)
            if (m != null) {
                val tail = line.substring(m.range.last + 1).trim()
                if (tail.isNotEmpty()) out += tail
            }
        }
        return out
    }

    private fun buildFlexibleAnchorRegex(anchor: String): Regex {
        val tokens = anchor.trim().split(MULTI_SPACE).filter { it.isNotBlank() }
        val pattern = tokens.joinToString("""[\s._:/-]*""") { Regex.escape(it) }
        return Regex("""(?i)(?<![A-Za-z0-9])$pattern(?![A-Za-z0-9])[\s:=->•|\-]*""")
    }

    private fun clipSegmentAtNextLabel(seg: String, currentAnchor: String): String {
        val curUp = currentAnchor.uppercase(Locale.US)
        val stopLabels = listOf(
            "STOPLOSS", "STOP LOSS", "SL", "RISK", "TARGET", "TARGETS", "TGT", "TP", "TP1", "BOOK", "ENTRY", "CMP", "BUY", "SELL"
        ).filter { it != curUp && !curUp.contains(it) }
        val rx = Regex("""(?i)\b(?:${stopLabels.joinToString("|") { Regex.escape(it) }})\b""")
        val m = rx.find(seg)
        return if (m != null && m.range.first > 0) seg.substring(0, m.range.first) else seg
    }

    private fun normalizeExtractedSymbolForCategory(
        symbol: String?,
        category: String,
        optionType: String?
    ): String? {
        val clean = symbol?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() } ?: return null
        val normCat = DefaultRulesEngine.normalizeSlCategory(category, clean, optionType)
        if (normCat == "FOREX") {
            val compact = clean.replace("/", "").replace(" ", "")
            return ParserConstants.FOREX_SYMBOL_ALIASES[compact] ?: compact
        }
        return clean
    }

    private fun cleanExtractedSymbol(raw: String, category: String): String? {
        val cleaned = raw
            .replace(NOISE_PREFIX_CHARS, "")
            .replace(NON_ALNUM_SPACES, " ")
            .replace(MULTI_SPACE, " ")
            .trim()
            .uppercase(Locale.US)
        if (cleaned.length < 2) return null
        val noSpace = cleaned.replace(" ", "").replace("/", "")
        if (noSpace in BUY_TOKENS || noSpace in SELL_TOKENS) return null
        val normCat = DefaultRulesEngine.normalizeSlCategory(category, noSpace, null)
        // Preserve COMEX qualifiers if present; normalize Forex aliases (e.g. plain "GOLD"/"XAU" -> "XAUUSD")
        return when {
            cleaned.contains("CRUDE OIL COMEX") || cleaned.contains("CRUDEOIL COMEX") -> "USOIL"
            cleaned.contains("GOLD COMEX") -> "XAUUSD"
            cleaned.contains("SILVER COMEX") -> "XAGUSD"
            normCat == "FOREX" && ParserConstants.FOREX_SYMBOL_ALIASES.containsKey(cleaned) ->
                ParserConstants.FOREX_SYMBOL_ALIASES[cleaned]
            normCat == "FOREX" && ParserConstants.FOREX_SYMBOL_ALIASES.containsKey(noSpace) ->
                ParserConstants.FOREX_SYMBOL_ALIASES[noSpace]
            cleaned.contains("NATURAL GAS") -> "NATURALGAS"
            cleaned.contains("CRUDE OIL") -> "CRUDEOIL"
            cleaned.contains("BANK NIFTY") -> "BANKNIFTY"
            cleaned.contains("FIN NIFTY") -> "FINNIFTY"
            else -> noSpace
        }
    }

    private fun buildSymbolSearchVariants(symbol: String): List<String> {
        val up = symbol.trim().uppercase(Locale.US)
        val variants = linkedSetOf(up)
        when (up) {
            "USOIL" -> variants += listOf("CRUDE OIL COMEX", "CRUDEOIL COMEX", "WTI", "CRUDE OIL")
            "XAUUSD" -> variants += listOf("GOLD COMEX", "GOLD", "XAU/USD", "XAU USD")
            "XAGUSD" -> variants += listOf("SILVER COMEX", "SILVER", "XAG/USD", "XAG USD")
            "CRUDEOIL" -> variants += listOf("CRUDE OIL", "CRUDE")
            "NATURALGAS" -> variants += listOf("NATURAL GAS", "NATGAS", "NG")
            "BANKNIFTY" -> variants += listOf("BANK NIFTY", "BNF")
            "FINNIFTY" -> variants += listOf("FIN NIFTY")
            else -> {
                if (up.length == 6 && up.all { it.isLetter() }) {
                    variants += "${up.substring(0, 3)}/${up.substring(3)}"
                    variants += "${up.substring(0, 3)} ${up.substring(3)}"
                }
            }
        }
        return variants.sortedByDescending { it.length }
    }

    private fun canonicalCompareSymbol(sym: String): String =
        sym.trim().uppercase(Locale.US).replace("/", "").replace(" ", "").replace("-", "")

    private fun tokenizeWords(line: String): List<String> =
        line.replace(Regex("""[^\p{L}\p{N}/.-]+"""), " ")
            .trim()
            .split(MULTI_SPACE)
            .filter { it.isNotBlank() }

    private fun buildRequiredKeywords(
        symbolRule: FieldExtractorRule?,
        directionRule: FieldExtractorRule?,
        entryRule: FieldExtractorRule?,
        stopLossRule: FieldExtractorRule?,
        targetsRule: FieldExtractorRule?,
        aiHints: TemplateAnchorHints?,
        lines: List<String>
    ): List<String> {
        val kws = linkedSetOf<String>()
        listOfNotNull(
            entryRule?.anchorLabel,
            stopLossRule?.anchorLabel,
            targetsRule?.anchorLabel,
            symbolRule?.anchorLabel,
            directionRule?.anchorLabel
        ).forEach { a ->
            val norm = a.trim().uppercase(Locale.US)
            if (norm.length >= 2 && norm !in BUY_TOKENS && norm !in SELL_TOKENS) {
                kws += norm
            }
        }
        aiHints?.requiredKeywords.orEmpty().forEach { kw ->
            val norm = cleanAnchorCandidate(kw)?.uppercase(Locale.US)
            if (!norm.isNullOrBlank() && norm !in BUY_TOKENS && norm !in SELL_TOKENS) {
                kws += norm
            }
        }
        // Keep up to 4 most distinctive structural anchors so templates stay resilient
        return kws.take(4)
    }

    private fun buildSuggestedName(
        channel: String,
        category: String,
        symbol: String?,
        offsetMode: String
    ): String {
        val prefix = channel.trim().takeIf { it.isNotEmpty() && !it.equals("Manual", ignoreCase = true) }
            ?: category.trim().takeIf { it.isNotEmpty() }
            ?: symbol
            ?: "Custom"
        val suffix = when (offsetMode) {
            "points_from_entry1" -> "Point-Target Format"
            "pips_from_entry1" -> "Pip-Target Format"
            else -> "Signal Format"
        }
        return "$prefix $suffix".take(48)
    }

    private fun normalizeForKeywordMatch(text: String): String =
        text.uppercase(Locale.US).replace(Regex("""[^\p{L}\p{N}\s]+"""), " ").replace(MULTI_SPACE, " ").trim()

    private fun approxEqual(a: Double, b: Double): Boolean {
        val tol = maxOf(0.01, abs(b) * 1e-4)
        return abs(a - b) <= tol
    }

    private fun roundTo4(v: Double): Double = round(v * 10000.0) / 10000.0
}
