package com.example.domain.parser

import com.example.domain.model.DefaultSlCategoryRule
import com.example.domain.model.DefaultSlSymbolRule
import com.example.domain.model.InstrumentProfile
import com.example.domain.model.ParsedSignal
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import kotlin.math.max

object DefaultRulesEngine {

    private val MCX_KNOWN = setOf(
        "CRUDEOIL", "CRUDEOILM", "NATURALGAS", "NATGAS", "NATGASMINI", "NATURALGASM",
        "GOLD", "GOLDM", "GOLDPETAL", "GOLDGUINEA",
        "SILVER", "SILVERM", "SILVERMIC",
        "COPPER", "ZINC", "ZINCMINI", "ALUMINIUM", "ALUMINI", "LEAD", "LEADMINI", "NICKEL"
    )
    private val FOREX_UNAMBIGUOUS = setOf(
        "XAUUSD", "XAGUSD", "XCUUSD", "XNGUSD", "USOIL", "UKOIL", "XTIUSD", "XBRUSD",
        "EURUSD", "GBPUSD", "USDJPY", "GBPJPY", "AUDUSD", "USDCAD", "USDCHF", "NZDUSD",
        "EURGBP", "EURJPY", "EURAUD", "EURCAD", "EURCHF", "GBPAUD", "GBPCAD", "GBPCHF",
        "AUDJPY", "AUDCAD", "AUDNZD", "CADJPY", "CHFJPY", "NZDJPY",
        "US30", "DJ30", "DOW30", "NAS100", "US100", "USTEC", "NASDAQ100",
        "SPX500", "US500", "GER40", "UK100"
    )
    private val FOREX_KNOWN = FOREX_UNAMBIGUOUS + setOf("BTCUSD", "ETHUSD")
    private val OPTIONS_INDEX_KNOWN = setOf(
        "NIFTY", "BANKNIFTY", "FINNIFTY", "MIDCPNIFTY", "SENSEX", "BANKEX"
    )

    fun isUnambiguousForexSymbol(symbol: String?): Boolean {
        val sym = (symbol ?: "").trim().uppercase(Locale.US).replace("/", "")
        return sym in FOREX_UNAMBIGUOUS
    }

    fun normalizeSlCategory(categoryHint: String?, symbol: String? = "", optionType: String? = null): String {
        val c = (categoryHint ?: "").trim().uppercase(Locale.US)
        val sym = (symbol ?: "").trim().uppercase(Locale.US).replace("/", "")
        if ("STOCK OPTIONS" in c || "STOCK_OPTIONS" in c) return "STOCK_OPTIONS"
        if ("INDIAN OPTIONS" in c || c == "OPTIONS" || "INDEX OPTIONS" in c) return "OPTIONS"
        if ("CRYPTO" in c) return "CRYPTO"
        if (sym in FOREX_UNAMBIGUOUS && optionType.isNullOrBlank()) return "FOREX"
        if ("MCX" in c) return "MCX"
        if ("FOREX" in c || c == "FX") return "FOREX"
        if (sym in MCX_KNOWN) return "MCX"
        if (sym in FOREX_KNOWN) return "FOREX"
        if (sym.endsWith("USDT") || sym.endsWith("USDC") || sym.endsWith("BUSD")) return "CRYPTO"
        if (sym in OPTIONS_INDEX_KNOWN) return "OPTIONS"
        if (!optionType.isNullOrBlank()) return "STOCK_OPTIONS"
        return "OPTIONS"
    }

    fun canonicalRuleSymbolKey(category: String, symbol: String?, optionType: String? = null): String {
        val symRaw = (symbol ?: "").trim().uppercase(Locale.US).replace("/", "")
        if (symRaw.isEmpty()) return ""
        val isOpt = !optionType.isNullOrBlank()
        return when (category) {
            "MCX" -> {
                val base = ParserConstants.normalizeMcxAlias(symRaw) ?: symRaw
                "$base:${if (isOpt) "OPT" else "FUT"}"
            }
            "FOREX" -> ParserConstants.FOREX_SYMBOL_ALIASES[symRaw] ?: symRaw
            else -> symRaw
        }
    }

    fun formatLotSizeSourceLabel(source: String?): String = when (source?.trim()?.lowercase(Locale.US)) {
        "manual" -> "Manual"
        "builtin_default" -> "Built-in"
        "angel_one_master", "angel_one_live_search" -> "Angel One"
        "fyers_master" -> "FYERS"
        "cached_lot_map" -> "Cached"
        "category_default", "rule_default" -> "Default"
        "fallback_default", null, "" -> "Auto"
        else -> source.trim()
    }

    private val FOREX_POINT_FALLBACK_SYMBOLS = setOf(
        "XAUUSD", "GOLD", "US30", "NAS100", "US100", "SPX500", "US500", "GER40", "UK100"
    )

    const val DEFAULT_FOREX_SL_POINTS = 10.0
    const val DEFAULT_FOREX_SL_PIPS = 100.0

    data class ForexRrConfig(
        val enabled: Boolean = true,
        val defaultSlPoints: Double = DEFAULT_FOREX_SL_POINTS,
        val defaultSlPips: Double = DEFAULT_FOREX_SL_PIPS
    )

    fun resolveForexRrConfig(settings: Map<String, String>): ForexRrConfig {
        val enabled = (settings["forex_rr_1to1_enabled"] ?: "true").trim().equals("true", ignoreCase = true)
        val pts = settings["forex_default_sl_points"]?.trim()?.toDoubleOrNull()
            ?.takeIf { !it.isNaN() && !it.isInfinite() && it >= 0.5 }
            ?.coerceAtMost(5000.0)
            ?: DEFAULT_FOREX_SL_POINTS
        val pips = settings["forex_default_sl_pips"]?.trim()?.toDoubleOrNull()
            ?.takeIf { !it.isNaN() && !it.isInfinite() && it >= 1.0 }
            ?.coerceAtMost(10000.0)
            ?: DEFAULT_FOREX_SL_PIPS
        return ForexRrConfig(
            enabled = enabled,
            defaultSlPoints = pts,
            defaultSlPips = pips
        )
    }

    fun isForexPointFallbackSymbol(symbol: String?): Boolean {
        val sym = (symbol ?: "").trim().uppercase(Locale.US).replace("/", "")
        return sym in FOREX_POINT_FALLBACK_SYMBOLS
    }

    fun forexPipSize(symbol: String?): Double {
        val sym = (symbol ?: "").trim().uppercase(Locale.US).replace("/", "")
        if (sym == "XAUUSD" || sym == "GOLD") return 0.1
        if ("JPY" in sym || sym in setOf("XAGUSD", "SILVER", "USOIL", "UKOIL", "XTIUSD", "XBRUSD")) return 0.01
        if (sym in setOf("US30", "NAS100", "US100", "SPX500", "US500", "GER40", "UK100")) return 1.0
        return 0.0001
    }

    fun applyForexOneToOneRule(
        parsed: ParsedSignal,
        categoryHint: String = "",
        config: ForexRrConfig? = ForexRrConfig()
    ): ParsedSignal {
        if (config == null || !config.enabled) return parsed
        if (parsed.status != "parsed") return parsed
        val cat = normalizeSlCategory(categoryHint.ifBlank { parsed.category }, parsed.symbol, parsed.optionType)
        if (cat != "FOREX") return parsed
        val entry = parsed.entryPrice ?: return parsed
        val direction = (parsed.direction ?: "").uppercase(Locale.US)
        val symbol = parsed.symbol ?: return parsed
        if (direction !in setOf("BUY", "SELL") || symbol.isBlank()) return parsed

        val allEntries = buildList {
            add(entry)
            for (extra in parsed.additionalEntries) {
                if (extra > 0.0 && none { kotlin.math.abs(it - extra) < 1e-8 }) {
                    add(extra)
                }
            }
        }
        val avgEntry = allEntries.sum() / allEntries.size
        val pip = forexPipSize(symbol)
        val decimals = when {
            pip <= 0.0001 -> 5
            pip <= 0.01 -> 3
            else -> 2
        }
        val minPos = if (decimals >= 5) 0.0001 else if (decimals == 3) 0.001 else 0.05

        var stopLoss = parsed.stopLoss
        var defaultSlApplied = parsed.defaultSlApplied
        var defaultSlNote = parsed.defaultSlNote
        var expl = parsed.explanation

        if (stopLoss == null) {
            val usePoints = isForexPointFallbackSymbol(symbol)
            val delta = if (usePoints) config.defaultSlPoints else config.defaultSlPips * pip
            val unitText = if (usePoints) "${formatG(config.defaultSlPoints)} pts" else "${formatG(config.defaultSlPips)} pips"
            val rawSl = if (direction == "BUY") {
                val cand = avgEntry - delta
                if (cand <= 0.0) max(minPos, avgEntry * 0.5) else cand
            } else {
                avgEntry + delta
            }
            var computedSl = roundValue(rawSl, decimals)
            if (computedSl == computedSl.toLong().toDouble() && decimals <= 2) {
                computedSl = computedSl.toLong().toDouble()
            }
            stopLoss = computedSl
            defaultSlApplied = true
            val slDisplay = formatG(computedSl)
            defaultSlNote = "Default Forex SL $slDisplay ($unitText)"
            val slTag = "Default Forex SL: $slDisplay ($unitText)"
            if (slTag !in expl) {
                expl = (expl.trimEnd('.') + " | $slTag.").trim()
            }
        }

        val sl = stopLoss ?: return parsed
        val validSide = (direction == "BUY" && sl < avgEntry - 1e-9) ||
            (direction == "SELL" && sl > avgEntry + 1e-9)
        if (!validSide) {
            return parsed.copy(
                stopLoss = stopLoss,
                defaultSlApplied = defaultSlApplied,
                defaultSlNote = defaultSlNote,
                explanation = expl
            )
        }

        val risk = kotlin.math.abs(avgEntry - sl)
        val rawRr1 = if (direction == "BUY") {
            avgEntry + risk
        } else {
            val cand = avgEntry - risk
            if (cand > 0.0) cand else max(minPos, avgEntry * 0.5)
        }
        var rr1Tp = roundValue(rawRr1, decimals)
        if (rr1Tp == rr1Tp.toLong().toDouble() && decimals <= 2) {
            rr1Tp = rr1Tp.toLong().toDouble()
        }

        val furtherTargets = if (direction == "BUY") {
            parsed.targets.filter { it > rr1Tp + 1e-8 }.distinct().sorted()
        } else {
            parsed.targets.filter { it < rr1Tp - 1e-8 }.distinct().sortedDescending()
        }
        val finalTargets = listOf(rr1Tp) + furtherTargets
        val defaultTpApplied = parsed.defaultTpApplied || parsed.targets.isEmpty()
        val rrTag = "Forex 1:1 RR: TP1=${formatG(rr1Tp)} (risk ${formatG(roundValue(risk, decimals))} from avg ${formatG(roundValue(avgEntry, decimals))})"
        if (rrTag !in expl) {
            expl = (expl.trimEnd('.') + " | $rrTag.").trim()
        }
        return parsed.copy(
            stopLoss = stopLoss,
            targets = finalTargets,
            defaultSlApplied = defaultSlApplied,
            defaultTpApplied = defaultTpApplied,
            defaultSlNote = defaultSlNote,
            explanation = expl
        )
    }

    fun applyPostParseRules(
        parsed: ParsedSignal,
        categoryHint: String = "",
        slRules: Map<String, DefaultSlCategoryRule>? = null,
        forexRrConfig: ForexRrConfig? = null
    ): ParsedSignal {
        if (parsed.status != "parsed") return parsed
        val cat = normalizeSlCategory(categoryHint.ifBlank { parsed.category }, parsed.symbol, parsed.optionType)
        if (cat == "FOREX" && forexRrConfig?.enabled == true) {
            return applyForexOneToOneRule(parsed, categoryHint, forexRrConfig)
        }
        if (slRules == null) return parsed
        var updated = applyDefaultSl(parsed, categoryHint, slRules)
        updated = applyDefaultTargets(updated, categoryHint, slRules)
        return updated
    }

    private fun cleanPos(v: Double?): Double? = if (v != null && v > 0.0 && !v.isNaN() && !v.isInfinite()) v else null

    fun resolveInstrumentProfile(
        rules: Map<String, DefaultSlCategoryRule>?,
        categoryHint: String?,
        symbol: String?,
        optionType: String? = null
    ): InstrumentProfile {
        val cat = normalizeSlCategory(categoryHint, symbol, optionType)
        val unitType = when (cat) {
            "FOREX" -> "pips"
            "CRYPTO" -> "pct"
            else -> "points"
        }
        val catBlock = rules?.get(cat)
        val symMap = catBlock?.symbols.orEmpty()
        val symRaw = (symbol ?: "").trim().uppercase(Locale.US).replace("/", "")
        val sym = when (cat) {
            "MCX" -> ParserConstants.normalizeMcxAlias(symRaw) ?: symRaw
            "FOREX" -> ParserConstants.FOREX_SYMBOL_ALIASES[symRaw] ?: symRaw
            else -> symRaw
        }
        val isOpt = !optionType.isNullOrBlank()

        val candidates = mutableListOf<Pair<String, String>>()
        if (sym.isNotEmpty()) {
            if (cat == "MCX") {
                candidates += "$sym:${if (isOpt) "OPT" else "FUT"}" to "$sym (${if (isOpt) "Options" else "Futures"})"
                if (symRaw != sym) {
                    candidates += "$symRaw:${if (isOpt) "OPT" else "FUT"}" to "$sym (${if (isOpt) "Options" else "Futures"})"
                }
            }
            candidates += sym to sym
            if (symRaw != sym) {
                candidates += symRaw to sym
            }
            if (cat == "FOREX") {
                if (sym == "GOLD") candidates += "XAUUSD" to "XAUUSD"
                if (sym == "SILVER") candidates += "XAGUSD" to "XAGUSD"
            }
        }

        var symEntry: DefaultSlSymbolRule? = null
        var sourceLabel = "$cat default"
        for ((key, label) in candidates) {
            val found = symMap[key]
            if (found != null) {
                symEntry = found
                sourceLabel = label
                break
            }
        }

        fun pick(symVal: Double?, catVal: Double?): Double? = cleanPos(symVal) ?: cleanPos(catVal)

        val disallowCategoryLotFallback = cat in setOf("MCX", "FOREX")
        val symbolLot = cleanPos(symEntry?.lotSize)
        val categoryLot = if (disallowCategoryLotFallback) null else cleanPos(catBlock?.lotSize)
        val effectiveLotSize = symbolLot ?: categoryLot
        val resolvedLotSource = when {
            symbolLot != null -> symEntry?.lotSizeSource?.takeIf { it.isNotBlank() } ?: "manual"
            categoryLot != null -> "category_default"
            else -> null
        }
        val defaultLots = if (cat == "FOREX") 0.01 else 1.0

        return InstrumentProfile(
            category = cat,
            unitType = unitType,
            sourceLabel = sourceLabel,
            sl = pick(symEntry?.sl, catBlock?.categoryDefault),
            tp1 = pick(symEntry?.tp1, catBlock?.tp1),
            tp2 = pick(symEntry?.tp2, catBlock?.tp2),
            tp3 = pick(symEntry?.tp3, catBlock?.tp3),
            lots = pick(symEntry?.lots, catBlock?.lots) ?: defaultLots,
            lotSize = effectiveLotSize,
            usdAmount = pick(symEntry?.usdAmount, catBlock?.usdAmount) ?: 100.0,
            symbolLotSize = symbolLot,
            lotSizeSource = resolvedLotSource
        )
    }

    fun resolveDefaultSl(
        rules: Map<String, DefaultSlCategoryRule>?,
        categoryHint: String?,
        symbol: String?,
        optionType: String? = null
    ): Triple<Double, String, String>? {
        val prof = resolveInstrumentProfile(rules, categoryHint, symbol, optionType)
        val sl = prof.sl ?: return null
        return Triple(sl, prof.unitType, prof.sourceLabel)
    }

    fun roundValue(value: Double, decimals: Int): Double {
        if (value.isNaN() || value.isInfinite()) return value
        return BigDecimal.valueOf(value).setScale(decimals, RoundingMode.HALF_EVEN).toDouble()
    }

    fun formatG(value: Double): String {
        if (value == value.toLong().toDouble() && kotlin.math.abs(value) < 1e12) {
            return value.toLong().toString()
        }
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
    }

    fun formatPyFloat(value: Double): String {
        return if (value == value.toLong().toDouble() && kotlin.math.abs(value) < 1e12) {
            "${value.toLong()}.0"
        } else {
            BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
        }
    }

    fun applyDefaultTargets(
        parsed: ParsedSignal,
        categoryHint: String = "",
        slRules: Map<String, DefaultSlCategoryRule>? = null
    ): ParsedSignal {
        if (slRules == null || parsed.targets.isNotEmpty()) return parsed
        val entry = parsed.entryPrice ?: return parsed
        val direction = (parsed.direction ?: "").uppercase(Locale.US)
        val symbol = parsed.symbol ?: return parsed
        if (direction !in setOf("BUY", "SELL") || symbol.isBlank()) return parsed

        val prof = resolveInstrumentProfile(
            slRules,
            categoryHint.ifBlank { parsed.category },
            symbol,
            parsed.optionType
        )
        val offsets = listOf(prof.tp1, prof.tp2, prof.tp3)
        if (offsets.none { it != null }) return parsed

        val allEntries = buildList {
            add(entry)
            addAll(parsed.additionalEntries)
        }
        val refEntry = allEntries.sum() / allEntries.size
        val unitType = prof.unitType

        val generated = mutableListOf<Double>()
        for (off in offsets) {
            if (off == null) continue
            val delta: Double
            val decimals: Int
            when (unitType) {
                "pips" -> {
                    val pip = forexPipSize(symbol)
                    delta = off * pip
                    decimals = if (pip <= 0.0001) 5 else if (pip <= 0.01) 3 else 2
                }
                "pct" -> {
                    delta = refEntry * (off / 100.0)
                    decimals = if (refEntry < 1.0) 8 else if (refEntry < 100.0) 4 else 2
                }
                else -> {
                    delta = off
                    decimals = if (refEntry < 1.0) 4 else 2
                }
            }
            var tpVal = if (direction == "BUY") {
                roundValue(refEntry + delta, decimals)
            } else {
                val rawTp = refEntry - delta
                roundValue(if (rawTp > 0.0) rawTp else max(0.05, refEntry * 0.5), decimals)
            }
            if (tpVal == tpVal.toLong().toDouble() && decimals <= 2) {
                tpVal = tpVal.toLong().toDouble()
            }
            generated += tpVal
        }

        if (generated.isEmpty()) return parsed
        val tpStr = generated.joinToString(" / ") { formatPyFloat(it) }
        val noteTag = "Default TPs: $tpStr (${prof.sourceLabel})"
        val expl = parsed.explanation
        val newExpl = if (noteTag !in expl) {
            (expl.trimEnd('.') + " | $noteTag.").trim()
        } else {
            expl
        }
        return parsed.copy(
            targets = generated,
            defaultTpApplied = true,
            explanation = newExpl
        )
    }

    fun applyDefaultSl(
        parsed: ParsedSignal,
        categoryHint: String = "",
        slRules: Map<String, DefaultSlCategoryRule>? = null
    ): ParsedSignal {
        if (slRules == null || parsed.stopLoss != null) return parsed
        val entry = parsed.entryPrice ?: return parsed
        val direction = (parsed.direction ?: "").uppercase(Locale.US)
        val symbol = parsed.symbol ?: return parsed
        if (direction !in setOf("BUY", "SELL") || symbol.isBlank()) return parsed

        val cat = categoryHint.ifBlank { parsed.category }
        val resolved = resolveDefaultSl(slRules, cat, symbol, parsed.optionType) ?: return parsed
        val (offsetVal, unitType, sourceLabel) = resolved

        val allEntries = buildList {
            add(entry)
            addAll(parsed.additionalEntries)
        }
        val refLow = allEntries.min()
        val refHigh = allEntries.max()

        val delta: Double
        val decimals: Int
        val unitText: String
        when (unitType) {
            "pips" -> {
                val pip = forexPipSize(symbol)
                delta = offsetVal * pip
                decimals = if (pip <= 0.0001) 5 else if (pip <= 0.01) 3 else 2
                unitText = "${formatG(offsetVal)} pips"
            }
            "pct" -> {
                val baseRef = if (direction == "BUY") refLow else refHigh
                delta = baseRef * (offsetVal / 100.0)
                decimals = if (baseRef < 1.0) 8 else if (baseRef < 100.0) 4 else 2
                unitText = "${formatG(offsetVal)}%"
            }
            else -> {
                delta = offsetVal
                decimals = if (refLow < 1.0) 4 else 2
                unitText = "${formatG(offsetVal)} pts"
            }
        }

        var slPrice = if (direction == "BUY") {
            val rawSl = refLow - delta
            val clamped = if (rawSl <= 0.0) max(0.05, refLow * 0.5) else rawSl
            roundValue(clamped, decimals)
        } else {
            roundValue(refHigh + delta, decimals)
        }
        if (slPrice == slPrice.toLong().toDouble() && decimals <= 2) {
            slPrice = slPrice.toLong().toDouble()
        }

        val slDisplay = formatPyFloat(slPrice)
        val noteTag = "Default SL: $slDisplay ($unitText - $sourceLabel)"
        val expl = parsed.explanation
        val newExpl = if (noteTag !in expl) {
            (expl.trimEnd('.') + " | $noteTag.").trim()
        } else {
            expl
        }
        return parsed.copy(
            stopLoss = slPrice,
            defaultSlApplied = true,
            defaultSlNote = "Default SL $slDisplay ($unitText via $sourceLabel)",
            explanation = newExpl
        )
    }

    fun rulesToJson(rules: Map<String, DefaultSlCategoryRule>): String {
        val root = JSONObject()
        for ((cat, block) in rules) {
            val catObj = JSONObject()
            catObj.put("category_default", block.categoryDefault ?: JSONObject.NULL)
            catObj.put("tp1", block.tp1 ?: JSONObject.NULL)
            catObj.put("tp2", block.tp2 ?: JSONObject.NULL)
            catObj.put("tp3", block.tp3 ?: JSONObject.NULL)
            if (block.lots != null) catObj.put("lots", block.lots)
            val effectiveCatLotSize = if (cat in setOf("MCX", "FOREX")) null else block.lotSize
            catObj.put("lot_size", effectiveCatLotSize ?: JSONObject.NULL)
            if (block.usdAmount != null) catObj.put("usd_amount", block.usdAmount)
            val symsObj = JSONObject()
            for ((sym, sRule) in block.symbols) {
                val sObj = JSONObject()
                sObj.put("sl", sRule.sl ?: JSONObject.NULL)
                sObj.put("tp1", sRule.tp1 ?: JSONObject.NULL)
                sObj.put("tp2", sRule.tp2 ?: JSONObject.NULL)
                sObj.put("tp3", sRule.tp3 ?: JSONObject.NULL)
                sObj.put("lots", sRule.lots ?: JSONObject.NULL)
                sObj.put("lot_size", sRule.lotSize ?: JSONObject.NULL)
                sObj.put("lot_size_source", if (sRule.lotSize != null) (sRule.lotSizeSource ?: JSONObject.NULL) else JSONObject.NULL)
                sObj.put("usd_amount", sRule.usdAmount ?: JSONObject.NULL)
                symsObj.put(sym, sObj)
            }
            catObj.put("symbols", symsObj)
            root.put(cat, catObj)
        }
        return root.toString()
    }

    fun rulesFromJson(rawJson: String?): MutableMap<String, DefaultSlCategoryRule> {
        val merged = ParserConstants.defaultSlSeed()
        if (rawJson.isNullOrBlank()) return merged
        val saved = try {
            JSONObject(rawJson)
        } catch (_: Exception) {
            return merged
        }
        val keys = saved.keys()
        while (keys.hasNext()) {
            val cat = keys.next()
            val block = saved.optJSONObject(cat) ?: continue
            val existing = merged[cat] ?: DefaultSlCategoryRule(
                lots = if (cat == "FOREX") 0.01 else 1.0,
                lotSize = if (cat in setOf("MCX", "FOREX")) null else 1.0,
                usdAmount = 100.0
            )
            val updatedSymbols = existing.symbols.toMutableMap()
            val symsJson = block.optJSONObject("symbols")
            if (symsJson != null) {
                val symKeys = symsJson.keys()
                while (symKeys.hasNext()) {
                    val sym = symKeys.next()
                    val v = symsJson.opt(sym)
                    if (v is JSONObject) {
                        val prev = updatedSymbols[sym] ?: DefaultSlSymbolRule()
                        val parsedLotSize = optDouble(v, "lot_size", prev.lotSize)
                        val explicitSrc = optString(v, "lot_size_source")
                        val resolvedSrc = when {
                            parsedLotSize == null -> null
                            !explicitSrc.isNullOrBlank() -> explicitSrc
                            prev.lotSize != null && kotlin.math.abs(prev.lotSize - parsedLotSize) < 1e-6 &&
                                prev.lotSizeSource == "builtin_default" -> "builtin_default"
                            else -> "manual"
                        }
                        updatedSymbols[sym] = DefaultSlSymbolRule(
                            sl = optDouble(v, "sl", prev.sl),
                            tp1 = optDouble(v, "tp1", prev.tp1),
                            tp2 = optDouble(v, "tp2", prev.tp2),
                            tp3 = optDouble(v, "tp3", prev.tp3),
                            lots = optDouble(v, "lots", prev.lots),
                            lotSize = parsedLotSize,
                            lotSizeSource = resolvedSrc,
                            usdAmount = optDouble(v, "usd_amount", prev.usdAmount)
                        )
                    } else if (v is Number) {
                        val prev = updatedSymbols[sym] ?: DefaultSlSymbolRule()
                        updatedSymbols[sym] = prev.copy(sl = v.toDouble())
                    }
                }
            }
            val parsedCatLotSize = if (cat in setOf("MCX", "FOREX")) {
                null
            } else {
                optDouble(block, "lot_size", existing.lotSize)
            }
            merged[cat] = DefaultSlCategoryRule(
                categoryDefault = optDouble(block, "category_default", existing.categoryDefault),
                tp1 = optDouble(block, "tp1", existing.tp1),
                tp2 = optDouble(block, "tp2", existing.tp2),
                tp3 = optDouble(block, "tp3", existing.tp3),
                lots = optDouble(block, "lots", existing.lots),
                lotSize = parsedCatLotSize,
                usdAmount = optDouble(block, "usd_amount", existing.usdAmount),
                symbols = updatedSymbols
            )
        }
        return merged
    }

    private fun optString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return obj.optString(key, "").trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    private fun optDouble(obj: JSONObject, key: String, fallback: Double?): Double? {
        if (!obj.has(key)) return fallback
        if (obj.isNull(key)) return null
        val raw = obj.opt(key)
        return when (raw) {
            is Number -> raw.toDouble().takeIf { it > 0.0 }
            is String -> raw.trim().toDoubleOrNull()?.takeIf { it > 0.0 }
            else -> null
        }
    }
}
