package com.example.domain.parser

import com.example.domain.model.DefaultSlCategoryRule
import com.example.domain.model.ParsedSignal
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow

object SignalParser {

    private val CIRCLED_DIGIT_RE = Regex("[\\u2460-\\u2473\\u2776-\\u277F\\u24EA\\u24F5-\\u24FE]")

    private fun stripCircledBullets(raw: String): String = CIRCLED_DIGIT_RE.replace(raw, " ")

    private fun stripLeverageNoise(text: String): String {
        var cleaned = Regex(
            "(?:leverage|lev)?\\s*[:\\-]?\\s*(?:cross|isolated)?\\s*\\d+(?:\\.\\d+)?\\s*[x×X](?:\\s*[\\-/,to]+\\s*\\d+(?:\\.\\d+)?\\s*[x×X])*",
            RegexOption.IGNORE_CASE
        ).replace(text, " ")
        cleaned = Regex("\\b(?:cross|isolated)\\s*\\d+(?:\\.\\d+)?\\s*[x×X]?\\b", RegexOption.IGNORE_CASE).replace(cleaned, " ")
        cleaned = Regex("\\b\\d+(?:\\.\\d+)?\\s*[x×X]\\b", RegexOption.IGNORE_CASE).replace(cleaned, " ")
        return cleaned
    }

    private val POINT_SUFFIX_RE = Regex("\\d[ \\t]*\\+?[ \\t]*(?:POINTS?|PTS?)\\b", RegexOption.IGNORE_CASE)
    private val PIP_SUFFIX_RE = Regex("\\d[ \\t]*\\+?[ \\t]*PIPS?\\b", RegexOption.IGNORE_CASE)
    private val POINT_HEADER_RE = Regex("(?:\\(\\s*(?:POINTS?|PTS?)\\s*\\)|\\bIN\\s+(?:POINTS?|PTS?)\\b)", RegexOption.IGNORE_CASE)
    private val PIP_HEADER_RE = Regex("(?:\\(\\s*PIPS?\\s*\\)|\\bIN\\s+PIPS?\\b)", RegexOption.IGNORE_CASE)

    internal fun convertRelativeOffsets(
        entry1: Double,
        direction: String,
        offsets: List<Double>,
        isPips: Boolean,
        symbol: String?,
        isStopLoss: Boolean = false
    ): List<Double> {
        val scale = if (isPips) DefaultRulesEngine.forexPipSize(symbol) else 1.0
        val decimals = when {
            isPips -> if (scale < 0.001) 5 else if (scale < 0.01) 4 else 2
            else -> {
                val maxDec = (listOf(entry1) + offsets).maxOf { v ->
                    val s = DefaultRulesEngine.formatG(v)
                    val dot = s.indexOf('.')
                    if (dot >= 0) (s.length - dot - 1).coerceAtMost(5) else 0
                }
                maxDec.coerceAtLeast(2)
            }
        }
        return offsets.mapNotNull { raw ->
            if (raw <= 0.0) return@mapNotNull null
            val delta = raw * scale
            val price = when {
                direction == "BUY" && !isStopLoss -> entry1 + delta
                direction == "BUY" && isStopLoss -> entry1 - delta
                direction == "SELL" && !isStopLoss -> entry1 - delta
                direction == "SELL" && isStopLoss -> entry1 + delta
                else -> return@mapNotNull null
            }
            if (price <= 0.0) null else DefaultRulesEngine.roundValue(price, decimals)
        }
    }

    internal fun isComexOrInternationalUsdBlock(block: String): Boolean {
        if (block.isBlank()) return false
        if (Regex(
                "\\b(?:COMEX|NYMEX|SPOT\\s+(?:GOLD|SILVER)|XAUUSD|XAGUSD|USOIL|UKOIL|XTIUSD|XBRUSD|XCUUSD|XNGUSD)\\b",
                RegexOption.IGNORE_CASE
            ).containsMatchIn(block)
        ) {
            return true
        }
        val hasDollarPrice = Regex("\\$[ \\t]*\\d").containsMatchIn(block)
        if (hasDollarPrice) {
            val commPattern = ParserConstants.mcxCommodityPattern()
            if (Regex("\\b(?:$commPattern|WTI|BRENT)\\b", RegexOption.IGNORE_CASE).containsMatchIn(block)) {
                return true
            }
        }
        // WTI / BRENT without '$' is only USD international oil if prices are USD-scale (< 400),
        // never Indian MCX INR advisories like "WTI CRUDE-OIL ADVISORY / SELL : 7597".
        if (Regex("\\b(?:WTI|BRENT)\\b", RegexOption.IGNORE_CASE).containsMatchIn(block)) {
            val prices = HybridOptionsParser.extractNumbers(HybridOptionsParser.maskSignalDateLines(block))
                .filter { it >= 10.0 }
            if (prices.isNotEmpty() && prices.all { it < 400.0 }) {
                return true
            }
        }
        return false
    }

    private fun routeComexBlockToForex(
        block: String,
        sourceCategory: String = "MCX",
        slRules: Map<String, DefaultSlCategoryRule>? = null,
        forexRrConfig: DefaultRulesEngine.ForexRrConfig? = null
    ): ParsedSignal {
        val commPattern = ParserConstants.mcxCommodityPattern()
        val mComm = Regex("\\b($commPattern)\\b", RegexOption.IGNORE_CASE).find(block)
        val mappedForexSym = mComm?.let { ParserConstants.mapComexCommodityToForex(it.groupValues[1]) }
            ?: when {
                Regex("\\b(?:WTI|USOIL|XTIUSD)\\b", RegexOption.IGNORE_CASE).containsMatchIn(block) -> "USOIL"
                Regex("\\b(?:BRENT|UKOIL|XBRUSD)\\b", RegexOption.IGNORE_CASE).containsMatchIn(block) -> "UKOIL"
                Regex("\\bXAUUSD\\b", RegexOption.IGNORE_CASE).containsMatchIn(block) -> "XAUUSD"
                Regex("\\bXAGUSD\\b", RegexOption.IGNORE_CASE).containsMatchIn(block) -> "XAGUSD"
                Regex("\\bXCUUSD\\b", RegexOption.IGNORE_CASE).containsMatchIn(block) -> "XCUUSD"
                Regex("\\bXNGUSD\\b", RegexOption.IGNORE_CASE).containsMatchIn(block) -> "XNGUSD"
                else -> null
            }

        var normalizedForForex = block
        if (mappedForexSym != null) {
            normalizedForForex = Regex(
                "\\b(?:(?:COMEX|NYMEX|SPOT)\\s+)?(?:$commPattern)(?:\\s+(?:COMEX|NYMEX|SPOT))?\\b",
                RegexOption.IGNORE_CASE
            ).replace(normalizedForForex, mappedForexSym)
        }
        normalizedForForex = Regex("\\b(?:COMEX|NYMEX)\\b", RegexOption.IGNORE_CASE).replace(normalizedForForex, " ")

        val parsed = parseSingleForexBlock(
            rawBlock = normalizedForForex,
            category = "Forex",
            slRules = slRules,
            forexRrConfig = forexRrConfig
        )
        val finalSym = parsed.symbol ?: mappedForexSym
        val note = "COMEX USD signal (Twelve Data API routing)"
        val expl = if (note in parsed.explanation) {
            parsed.explanation
        } else {
            parsed.explanation.trimEnd('.') + " | $note."
        }
        return parsed.copy(
            category = sourceCategory.ifBlank { "MCX" },
            symbol = finalSym,
            explanation = expl
        )
    }

    private fun extractCleanNumbers(text: String?): List<Double> {
        if (text.isNullOrBlank()) return emptyList()
        val rangeM = Regex("([0-9,]+(?:\\.[0-9]+)?)\\s*(?:-|/|TO)\\s*([0-9,]+(?:\\.[0-9]+)?)", RegexOption.IGNORE_CASE).find(text)
        if (rangeM != null) {
            val pair = HybridOptionsParser.expandRangePair(rangeM.groupValues[1], rangeM.groupValues[2])
            if (pair != null) {
                val rest = HybridOptionsParser.maskSpan(text, rangeM.range.first, rangeM.range.last + 1)
                val extras = HybridOptionsParser.extractNumbers(rest)
                    .filter { it > 0.0 && it != pair.first && it != pair.second }
                return listOf(pair.first, pair.second) + extras
            }
        }
        val out = mutableListOf<Double>()
        for (n in HybridOptionsParser.extractNumbers(text)) {
            if (n > 0.0 && n !in out) out += n
        }
        return out
    }

    private fun extractTargetsFromBlock(blockText: String?): List<Double> {
        if (blockText.isNullOrBlank()) return emptyList()
        val targets = mutableListOf<Double>()
        for (line in blockText.lines()) {
            var cleanLine = line.trim()
            if (cleanLine.isEmpty()) continue
            cleanLine = Regex(
                "^(?:take\\s+profit\\s+targets?|take\\s+profit|targets?|tps?|t)\\s*(?:\\d+(?:st|nd|rd|th)?|1st|2nd|3rd|4th|5th)?\\s*[:\\-]?\\s*",
                RegexOption.IGNORE_CASE
            ).replace(cleanLine, "")
            cleanLine = Regex("(?:^|\\s)\\d{1,2}\\s*\\)\\s*").replace(cleanLine, " ")
            cleanLine = Regex("^\\s*\\d{1,2}\\s*[.:\\-]\\s+").replace(cleanLine, "")
            cleanLine = Regex(
                "\\b(?:tp|target)\\s*(?:\\d+(?:st|nd|rd|th)?|1st|2nd|3rd|4th|5th)\\s*[:\\-]?\\s*",
                RegexOption.IGNORE_CASE
            ).replace(cleanLine, " ")
            val lineNums = HybridOptionsParser.extractNumbers(cleanLine).filter { it > 0.0 }
            val extracted = if (lineNums.size >= 3) lineNums else extractCleanNumbers(cleanLine)
            for (num in extracted) {
                if (num !in targets) targets += num
            }
        }
        return HybridOptionsParser.cleanTargets(targets)
    }

    private fun extractEntriesFromBlock(blockText: String?): List<Double> {
        if (blockText.isNullOrBlank()) return emptyList()
        val entries = mutableListOf<Double>()
        for (line in blockText.lines()) {
            var cleanLine = line.trim()
            if (cleanLine.isEmpty()) continue
            cleanLine = Regex("(?:^|\\s)\\d{1,2}\\s*\\)\\s*").replace(cleanLine, " ")
            cleanLine = Regex("^\\s*\\d{1,2}\\s*[.:\\-]\\s+").replace(cleanLine, "")
            cleanLine = Regex("^(?:entry|entries|entrys|e)\\s*\\d*\\s*[:\\-]?\\s*", RegexOption.IGNORE_CASE).replace(cleanLine, "")
            for (num in extractCleanNumbers(cleanLine)) {
                if (num > 0.0 && num !in entries) entries += num
            }
        }
        return entries
    }

    fun parseSingleCryptoBlock(
        rawBlock: String,
        category: String = "Crypto",
        slRules: Map<String, DefaultSlCategoryRule>? = null
    ): ParsedSignal {
        val raw = HybridOptionsParser.normalizeText(stripCircledBullets(rawBlock))
        val cleaned = stripLeverageNoise(raw)

        var symbol: String? = null
        if (Regex("(?:#|\\$|\\b)XAU\\s*[/_\\-]?\\s*USD\\b", RegexOption.IGNORE_CASE).containsMatchIn(cleaned)) {
            symbol = "XAU/USD"
        }
        if (symbol == null) {
            val mFxAlias = Regex(
                "(?:#|\\$|\\b)(US\\s+OIL|USOIL|UKOIL|XTIUSD|WTIUSD|WTI|NAS100|US100|USTEC|NASDAQ100|US30|DJ30|DOW30)\\b",
                RegexOption.IGNORE_CASE
            ).find(cleaned)
            if (mFxAlias != null) {
                val compact = mFxAlias.groupValues[1].uppercase(Locale.US).replace(Regex("\\s+"), " ")
                symbol = ParserConstants.FOREX_SYMBOL_ALIASES[compact] ?: compact
            }
        }
        if (symbol == null) {
            val mPair = Regex("#?\\$?([A-Z0-9]{2,15})\\s*[/_\\-]\\s*(USDT|USDC|BUSD|USD)\\b", RegexOption.IGNORE_CASE).find(cleaned)
            if (mPair != null) {
                val quoteRaw = mPair.groupValues[2].uppercase(Locale.US)
                val quoteNorm = if (quoteRaw == "USD") "USDT" else quoteRaw
                symbol = "${mPair.groupValues[1].uppercase(Locale.US)}$quoteNorm"
            }
        }
        if (symbol == null) {
            val mHash = Regex("#([A-Z0-9]{2,15})(?=[.\\s,:;\\-]|$)", RegexOption.IGNORE_CASE)
                .findAll(cleaned)
                .firstOrNull { m ->
                    val b = m.groupValues[1].uppercase(Locale.US)
                    b.any { it.isLetter() } &&
                        !ParserConstants.NOISE_WORDS.matches(b) &&
                        !ParserConstants.TEASER_STOPWORDS.matches(b)
                }
            if (mHash != null) {
                val base = mHash.groupValues[1].uppercase(Locale.US)
                symbol = when {
                    base.endsWith("USDT") || base.endsWith("USDC") || base.endsWith("BUSD") -> base
                    base.endsWith("USD") && base.length > 4 -> base
                    else -> "${base}USDT"
                }
            }
        }
        if (symbol == null) {
            val mUsdt = Regex(
                "\\b([A-Z0-9]{2,15}(?:USDT|USDC|BUSD)|(?:BTC|ETH|SOL|BNB|XRP|DOGE|ADA|AVAX|LINK|DOT|LTC|BCH)USD)\\b",
                RegexOption.IGNORE_CASE
            ).find(cleaned)
            if (mUsdt != null) symbol = mUsdt.groupValues[1].uppercase(Locale.US)
        }

        val direction: String? = when {
            Regex("\\b(?:SELL|SHORT)\\b", RegexOption.IGNORE_CASE).containsMatchIn(cleaned) -> "SELL"
            Regex("\\b(?:BUY|LONG)\\b", RegexOption.IGNORE_CASE).containsMatchIn(cleaned) -> "BUY"
            else -> null
        }

        // Mask trailing configuration and risk/sizing boilerplate so their numbers never leak into entries/SL/TPs
        var working = cleaned
        val mTrailing = Regex("(?is)\\btrailing\\s+configuration\\b[\\s\\S]*$").find(working)
        if (mTrailing != null) {
            working = HybridOptionsParser.maskSpan(working, mTrailing.range.first, mTrailing.range.last + 1)
        }
        val sizingLineRe = Regex(
            "(?im)^[^\\n]*(?:\\b(?:account\\s*usage|position\\s*size|margin\\s*use|use\\s+only\\s+\\d+(?:\\.\\d+)?\\s*%|amount\\s*[:\\-]|risk\\s*(?:setting|management|per\\s*trade)?\\s*[:\\-])|\\d+(?:\\.\\d+)?\\s*%\\s*margin)[^\\n]*$"
        )
        for (mSize in sizingLineRe.findAll(working).toList()) {
            working = HybridOptionsParser.maskSpan(working, mSize.range.first, mSize.range.last + 1)
        }

        // Extract & mask Stop Loss FIRST (supports SL, Stop Loss, Stop-Loss, Stop Target(s), Risk Limit, :- and $ separators, multi-line numbered bullets)
        var stopLoss: Double? = null
        val mSl = Regex(
            "\\b(?:stoploss|stop[\\s\\-]*loss|stop\\s*targets?|risk\\s*limit|sl)\\b[ \\t]*[:\\-=]{0,2}[ \\t]*(?:(?:\\r?\\n[ \\t]*)+(?:\\d{1,2}\\s*(?:\\)[ \\t]*|[.:\\-][ \\t]+))?)?[^\\d\\nA-Za-z]{0,12}([0-9,]+(?:\\.[0-9]+)?)",
            RegexOption.IGNORE_CASE
        ).find(working)
        if (mSl != null) {
            stopLoss = HybridOptionsParser.parseNumber(mSl.groupValues[1])
            working = HybridOptionsParser.maskSpan(working, mSl.range.first, mSl.range.last + 1)
        }

        // Extract & mask Entry (multi-line Entry Targets/Entries section FIRST, then single-line Entry/Entrys/Entry Area)
        var entryPrice: Double? = null
        var additionalEntries: List<Double> = emptyList()
        var entryMode = "limit"
        var hasExplicitEntryNow = false

        val mEntrySec = Regex(
            "(?:^|\\n)[^\\nA-Za-z0-9]{0,8}(?:take\\s+entry\\s+now|take\\s+entry|entry\\s*targets?|entry\\s*zone|entry\\s*area|entry\\s*price|entries|entrys|entry)[ \\t]*[:\\-=]{0,2}[ \\t]*\\r?\\n([\\s\\S]*?)(?=\\n[^\\nA-Za-z0-9]{0,8}(?:take[\\s\\-]+profit|targets?|tps?|stop|risk\\s*limit|sl\\b|leverage|published|manage\\s+your\\s+risk|trailing|account|position|amount|margin\\s*use)|$)",
            RegexOption.IGNORE_CASE
        ).find(working)
        if (mEntrySec != null) {
            val secNums = extractEntriesFromBlock(mEntrySec.groupValues[1])
            if (secNums.isNotEmpty()) {
                entryPrice = secNums[0]
                additionalEntries = secNums.drop(1)
                working = HybridOptionsParser.maskSpan(working, mEntrySec.range.first, mEntrySec.range.last + 1)
            } else if (Regex("\\b(?:now|market|cmp)\\b", RegexOption.IGNORE_CASE).containsMatchIn(mEntrySec.groupValues[1])) {
                entryMode = "market_now"
                hasExplicitEntryNow = true
                working = HybridOptionsParser.maskSpan(working, mEntrySec.range.first, mEntrySec.range.last + 1)
            }
        }

        if (entryPrice == null && !hasExplicitEntryNow) {
            val mEntryLine = Regex(
                "(?:take\\s+entry\\s+now|take\\s+entry|entry\\s*targets?|entries|entrys|entry\\s*zone|entry\\s*area|entry\\s*price|entry|buy\\s+at|sell\\s+at|cmp)[ \\t]*[:\\-=]{0,2}[ \\t]*([^\\n]+?)(?=\\s*\\b(?:tp\\d*|targets?|take[\\s\\-]+profit|sl|stoploss|stop[\\s\\-]*loss|stop\\s*targets?|risk\\s*limit)\\b|\\r?\\n|$)",
                RegexOption.IGNORE_CASE
            ).find(working)
            if (mEntryLine != null) {
                val entrySeg = mEntryLine.groupValues[1].trim()
                val nums = extractCleanNumbers(entrySeg)
                if (nums.isNotEmpty()) {
                    entryPrice = nums[0]
                    additionalEntries = nums.drop(1)
                    working = HybridOptionsParser.maskSpan(working, mEntryLine.range.first, mEntryLine.range.last + 1)
                } else if (Regex("\\b(?:now|market|cmp)\\b", RegexOption.IGNORE_CASE).containsMatchIn(entrySeg)) {
                    entryMode = "market_now"
                    hasExplicitEntryNow = true
                    working = HybridOptionsParser.maskSpan(working, mEntryLine.range.first, mEntryLine.range.last + 1)
                }
            }
        }

        if (entryPrice == null && entryMode != "market_now") {
            val mDirPrice = Regex(
                "\\b(?:buy|sell|long|short)(?:[ \\t]+(?:now|limit|stop))?[ \\t]*[:\\-=]{1,2}[ \\t]*([^\\n]+)",
                RegexOption.IGNORE_CASE
            ).find(working)
            if (mDirPrice != null) {
                val nums = extractCleanNumbers(mDirPrice.groupValues[1])
                if (nums.isNotEmpty()) {
                    entryPrice = nums[0]
                    additionalEntries = nums.drop(1)
                    working = HybridOptionsParser.maskSpan(working, mDirPrice.range.first, mDirPrice.range.last + 1)
                }
            } else {
                val mDirSpacePrice = Regex(
                    "\\b(?:buy|sell|long|short)(?:[ \\t]+(?:now|limit|stop))?[ \\t]+([0-9,]+(?:\\.[0-9]+)?(?:[ \\t]*(?:-|/|to|or)[ \\t]*[0-9,]+(?:\\.[0-9]+)?)?)",
                    RegexOption.IGNORE_CASE
                ).find(working)
                if (mDirSpacePrice != null) {
                    val nums = extractCleanNumbers(mDirSpacePrice.groupValues[1])
                    if (nums.isNotEmpty()) {
                        entryPrice = nums[0]
                        additionalEntries = nums.drop(1)
                        working = HybridOptionsParser.maskSpan(working, mDirSpacePrice.range.first, mDirSpacePrice.range.last + 1)
                    }
                }
            }
        }

        // Capture separate-line secondary entries (e.g., "2nd ENTRY: 0.07780", "3rd ENTRY: ...", "Entry 2: ...")
        if (entryPrice != null) {
            val secEntryRe = Regex(
                "(?:\\b(?:2nd|3rd|second|third|next|extra|dca)[ \\t]*entry(?:[ \\t]*(?:price|zone|area))?|\\bentry[ \\t]*[23]\\b)[ \\t]*[:\\-=]{0,2}[ \\t]*([^\\n]+?)(?=\\s*\\b(?:tp\\d*|targets?|take[\\s\\-]+profit|sl|stoploss|stop[\\s\\-]*loss|stop\\s*targets?|risk\\s*limit)\\b|\\r?\\n|$)",
                RegexOption.IGNORE_CASE
            )
            val extraEntries = additionalEntries.toMutableList()
            for (mExtra in secEntryRe.findAll(working).toList()) {
                val nums = extractCleanNumbers(mExtra.groupValues[1])
                var captured = false
                for (n in nums) {
                    val already = abs(n - entryPrice) < 1e-8 || extraEntries.any { abs(it - n) < 1e-8 }
                    if (!already && (1 + extraEntries.size) < 3) {
                        extraEntries += n
                        captured = true
                    }
                }
                if (captured || nums.isNotEmpty()) {
                    working = HybridOptionsParser.maskSpan(working, mExtra.range.first, mExtra.range.last + 1)
                }
            }
            additionalEntries = extraEntries
        }

        // Extract Targets from masked working text (Entry, SL, Trailing, and Sizing are already masked out)
        var targets: List<Double> = emptyList()
        val mTpSec = Regex(
            "\\b(?:take[\\s\\-]+profit\\s+targets?|take[\\s\\-]+profit|targets?|tps?)\\b(.*?)(?=\\b(?:stoploss|stop[\\s\\-]*loss|stop\\s*targets?|risk\\s*limit|sl|leverage|published|manage\\s+your\\s+risk|trailing|account\\s*usage|position\\s*size|margin\\s*use|amount|entry\\s*targets?|entries|entrys)\\b|$)",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ).find(working)
        if (mTpSec != null) {
            targets = extractTargetsFromBlock(mTpSec.groupValues[1])
        }
        if (targets.isEmpty()) {
            val tpInline = mutableListOf<Double>()
            val reInline = Regex(
                "^[^\\nA-Za-z0-9]{0,6}(?:tp\\s*\\d*|target\\s*\\d*)\\s*[:\\-=]{0,2}\\s*([^\\n]+)$",
                setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
            )
            for (mTp in reInline.findAll(working)) {
                tpInline.addAll(extractTargetsFromBlock(mTp.groupValues[1]))
            }
            targets = HybridOptionsParser.cleanTargets(tpInline)
        }

        // Direction sanity filter on targets when explicit entry price exists
        if (entryPrice != null && direction in setOf("BUY", "SELL")) {
            val allEnt = listOf(entryPrice) + additionalEntries
            val refLow = allEnt.min()
            val refHigh = allEnt.max()
            targets = if (direction == "BUY") {
                targets.filter { it > refLow }
            } else {
                targets.filter { it < refHigh }
            }
        }

        // Additive fallback: recover unlabeled dash/slash/comma-separated target rows (e.g. "0.07550 - 0.07400 - 0.0700")
        // when the TP header was separated/interrupted and targets is still empty.
        if (targets.isEmpty() && entryPrice != null && direction in setOf("BUY", "SELL")) {
            val allEnt = listOf(entryPrice) + additionalEntries
            val refLow = allEnt.min()
            val refHigh = allEnt.max()
            val refAvg = allEnt.average()
            val priceRowRe = Regex("^[\\s\$@]*[0-9,]+(?:\\.[0-9]+)?(?:\\s*[-–—/,|]\\s*\\$?[0-9,]+(?:\\.[0-9]+)?)+\\s*$")
            for (ln in working.lines()) {
                val trimmed = ln.trim()
                if (!priceRowRe.matches(trimmed)) continue
                val rowNums = HybridOptionsParser.extractNumbers(trimmed).filter { it > 0.0 }.distinct()
                if (rowNums.size < 2) continue
                val saneScale = rowNums.all { it >= refAvg * 0.15 && it <= refAvg * 6.0 }
                val saneDir = if (direction == "BUY") rowNums.all { it > refLow } else rowNums.all { it < refHigh }
                if (saneScale && saneDir) {
                    targets = HybridOptionsParser.cleanTargets(rowNums)
                    break
                }
            }
        }

        // Check short teaser BEFORE implicit market_now fallback:
        // Covers price-less ("Short Evaa", "Long eul now 20X"), priced ("Short fight 0.0146", "Fight long 0.01495 20x"),
        // and quick no-entry/no-SL single-TP teasers ("Long #FIGHT 🤑\nTp 0.0137💎")
        val isTeaserEligible = stopLoss == null &&
            additionalEntries.size <= 1 &&
            !hasExplicitEntryNow &&
            (targets.isEmpty() || (entryPrice == null && targets.size == 1))
        val teaserCandidate = if (isTeaserEligible) tryParseCryptoTeaser(cleaned) else null
        if (teaserCandidate != null) {
            return teaserCandidate
        }

        if (entryPrice == null && entryMode != "market_now") {
            if (Regex("\\b(?:buy|sell|long|short|entry)\\s*(?:[\\-:]\\s*)?now\\b", RegexOption.IGNORE_CASE).containsMatchIn(cleaned)) {
                entryMode = "market_now"
            } else if (symbol != null && direction != null &&
                Regex("\\b(?:tp|target|sl|stoploss|stop[\\s\\-]*loss|stop\\s*target)\\b", RegexOption.IGNORE_CASE).containsMatchIn(cleaned)
            ) {
                entryMode = "market_now"
            }
        }

        val issues = mutableListOf<String>()
        if (symbol == null) issues += "missing crypto symbol"
        if (direction == null) issues += "missing direction"
        if (entryPrice == null && entryMode != "market_now") issues += "missing entry"

        val status = if (issues.isEmpty()) "parsed" else "needs_review"
        val review = if (status == "parsed") "not_required" else "required"
        val confidence = if (status == "parsed" && entryPrice != null) 0.94 else if (status == "parsed") 0.86 else 0.4

        val explParts = mutableListOf(
            "Crypto parser: symbol=${symbol ?: "none"}, dir=${direction ?: "none"}, entry=${entryPrice?.let { DefaultRulesEngine.formatPyFloat(it) } ?: entryMode}"
        )
        if (stopLoss != null) explParts += "SL=${DefaultRulesEngine.formatG(stopLoss)}"
        if (targets.isNotEmpty()) explParts += "TPs=${targets.joinToString("/") { DefaultRulesEngine.formatG(it) }}"
        if (issues.isNotEmpty()) explParts += "Issues: ${issues.joinToString(", ")}"

        var res = ParsedSignal(
            category = "CRYPTO",
            symbol = symbol,
            direction = direction,
            entryPrice = entryPrice,
            additionalEntries = additionalEntries,
            stopLoss = stopLoss,
            targets = targets,
            entryMode = entryMode,
            status = status,
            confidence = confidence,
            review = review,
            explanation = explParts.joinToString(" | ") + "."
        )
        if (slRules != null && status == "parsed") {
            res = DefaultRulesEngine.applyDefaultSl(res, category.ifBlank { "Crypto" }, slRules)
            res = DefaultRulesEngine.applyDefaultTargets(res, category.ifBlank { "Crypto" }, slRules)
        }
        return res
    }

    private fun extractTeaserParts(cleaned: String): Pair<String, Double?>? {
        val nonEmptyLines = cleaned.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (nonEmptyLines.isEmpty() || nonEmptyLines.size > 2) return null
        val joined = nonEmptyLines.joinToString(" ")
        if (joined.length > 90) return null

        // Reject full-setup structural keywords
        val fullSetupKeywordRe = Regex(
            "\\b(?:sl|stoploss|stop[\\s\\-]*loss|stop\\s*targets?|take[\\s\\-]+profit|leverage|cross|isolated|entries|entrys|entry|limit|stop)\\b",
            RegexOption.IGNORE_CASE
        )
        if (fullSetupKeywordRe.containsMatchIn(joined)) return null

        fun sanitize(s: String): String = s
            .replace(Regex("[^A-Za-z0-9#/_.:\\-@\$\\s,]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trimEnd('.', '!', ',', ';', ':', '-')

        val quickTpLineRe = Regex("^(?:tp|target)\\s*[:\\-]?\\s*\\$?([0-9,]+(?:\\.[0-9]+)?)$", RegexOption.IGNORE_CASE)
        if (nonEmptyLines.size == 2) {
            val s2 = sanitize(nonEmptyLines[1])
            val mTp = quickTpLineRe.matchEntire(s2)
            if (mTp != null) {
                val mainPart = sanitize(nonEmptyLines[0])
                val tpVal = HybridOptionsParser.parseNumber(mTp.groupValues[1])?.takeIf { it > 0.0 }
                return if (mainPart.isNotEmpty() && tpVal != null) mainPart to tpVal else null
            }
        }

        val sanitized = sanitize(joined)
        if (sanitized.isEmpty()) return null
        // Also support inline trailing "tp <price>" on a single line (e.g. "Long #FIGHT tp 0.0137")
        val inlineQuickTpRe = Regex("^(.+?)\\s+(?:tp|target)\\s*[:\\-]?\\s*\\$?([0-9,]+(?:\\.[0-9]+)?)$", RegexOption.IGNORE_CASE)
        val mInlineTp = inlineQuickTpRe.matchEntire(sanitized)
        if (mInlineTp != null) {
            val mainPart = mInlineTp.groupValues[1].trim()
            val tpVal = HybridOptionsParser.parseNumber(mInlineTp.groupValues[2])?.takeIf { it > 0.0 }
            if (mainPart.isNotEmpty() && tpVal != null) return mainPart to tpVal
        }

        // If any bare tp/target word remains without matching a clean single quick TP, reject
        if (Regex("\\b(?:tp\\d*|targets?)\\b", RegexOption.IGNORE_CASE).containsMatchIn(sanitized)) return null
        return sanitized to null
    }

    private fun normalizeTeaserDirection(rawDir: String): String =
        if (rawDir.uppercase(Locale.US) in setOf("SELL", "SHORT")) "SELL" else "BUY"

    private fun tryParseCryptoTeaser(cleaned: String): ParsedSignal? {
        val (compact, quickTp) = extractTeaserParts(cleaned) ?: return null
        val priceRangeGrp = "(?:\\s*(?:@|at|:|-)?\\s*\\$?([0-9,]+(?:\\.[0-9]+)?)(?:\\s*(?:/|-|to|or)\\s*\\$?([0-9,]+(?:\\.[0-9]+)?))?)?"
        val dirFirstRe = Regex(
            "^(BUY|SELL|LONG|SHORT)\\s+(?:(?:now|cmp|market)\\s+)?#?\\$?([A-Za-z0-9]{2,15}(?:[/_\\-](?:USDT|USDC|BUSD|USD))?)(?:\\s+(?:now|cmp|market))?$priceRangeGrp$",
            RegexOption.IGNORE_CASE
        )
        val symFirstRe = Regex(
            "^#?\\$?([A-Za-z0-9]{2,15}(?:[/_\\-](?:USDT|USDC|BUSD|USD))?)\\s+(BUY|SELL|LONG|SHORT)(?:\\s+(?:now|cmp|market))?$priceRangeGrp$",
            RegexOption.IGNORE_CASE
        )

        var rawDir: String? = null
        var rawToken: String? = null
        var rawPrice: String? = null
        var rawPrice2: String? = null

        val m1 = dirFirstRe.matchEntire(compact)
        if (m1 != null) {
            rawDir = m1.groupValues[1]
            rawToken = m1.groupValues[2]
            rawPrice = m1.groupValues[3].takeIf { it.isNotBlank() }
            rawPrice2 = m1.groupValues[4].takeIf { it.isNotBlank() }
        } else {
            val m2 = symFirstRe.matchEntire(compact) ?: return null
            rawToken = m2.groupValues[1]
            rawDir = m2.groupValues[2]
            rawPrice = m2.groupValues[3].takeIf { it.isNotBlank() }
            rawPrice2 = m2.groupValues[4].takeIf { it.isNotBlank() }
        }

        // If both explicit entry price AND a TP are present, that's a regular parsed setup, not a teaser
        if (quickTp != null && rawPrice != null) return null

        val upperToken = rawToken.uppercase(Locale.US)
        val sepParts = upperToken.split(Regex("[/_\\-]"))
        val basePart: String
        val normalizedSymbol: String
        if (sepParts.size == 2) {
            basePart = sepParts[0]
            val qNorm = if (sepParts[1] == "USD") "USDT" else sepParts[1]
            normalizedSymbol = "${sepParts[0]}$qNorm"
        } else if (upperToken.endsWith("USDT") && upperToken.length > 5) {
            basePart = upperToken.removeSuffix("USDT")
            normalizedSymbol = upperToken
        } else if (upperToken.endsWith("USDC") && upperToken.length > 5) {
            basePart = upperToken.removeSuffix("USDC")
            normalizedSymbol = upperToken
        } else if (upperToken.endsWith("BUSD") && upperToken.length > 5) {
            basePart = upperToken.removeSuffix("BUSD")
            normalizedSymbol = upperToken
        } else if (upperToken.endsWith("USD") && upperToken.length > 4) {
            basePart = upperToken.removeSuffix("USD")
            normalizedSymbol = upperToken
        } else {
            basePart = upperToken
            normalizedSymbol = "${upperToken}USDT"
        }

        // Validate basePart: must contain at least 2 letters (allow 1000-prefixed tokens like 1000PEPE), never noise/stopword
        if (!Regex("^(?:1000)?[A-Z]{2,12}[0-9]{0,3}$").matches(basePart)) return null
        if (ParserConstants.NOISE_WORDS.matches(basePart) || ParserConstants.TEASER_STOPWORDS.matches(basePart)) return null

        val price = rawPrice?.let { HybridOptionsParser.parseNumber(it) }?.takeIf { it > 0.0 }
        if (rawPrice != null && price == null) return null
        val price2 = rawPrice2?.let { HybridOptionsParser.parseNumber(it) }?.takeIf { it > 0.0 }
        if (rawPrice2 != null && price2 == null) return null
        val extraEntries = if (price != null && price2 != null && abs(price2 - price) >= 1e-9) {
            listOf(price2)
        } else {
            emptyList()
        }

        val direction = normalizeTeaserDirection(rawDir)
        val allEntryList = listOfNotNull(price) + extraEntries
        val priceNote = if (allEntryList.isNotEmpty()) {
            " @ ${allEntryList.joinToString("/") { DefaultRulesEngine.formatG(it) }}"
        } else ""
        val tpNote = quickTp?.let { " (quick TP ${DefaultRulesEngine.formatG(it)})" } ?: ""
        return ParsedSignal(
            category = "CRYPTO",
            symbol = normalizedSymbol,
            direction = direction,
            entryPrice = price,
            additionalEntries = extraEntries,
            stopLoss = null,
            targets = quickTp?.let { listOf(it) } ?: emptyList(),
            entryMode = "teaser_waiting",
            status = "waiting_setup",
            confidence = 0.85,
            review = "not_required",
            explanation = "Crypto teaser: $normalizedSymbol $direction$priceNote$tpNote — waiting for follow-up full setup."
        )
    }

    private fun tryParseForexTeaser(cleaned: String): ParsedSignal? {
        val (compact, quickTp) = extractTeaserParts(cleaned) ?: return null
        val fxTokens = (ParserConstants.FOREX_SYMBOL_ALIASES.keys + ParserConstants.FOREX_PAIRS)
            .sortedByDescending { it.length }
            .joinToString("|") { Regex.escape(it) }
        val symGroup = "(?:$fxTokens|[A-Za-z]{3}/[A-Za-z]{3})"

        val priceRangeGrp = "(?:\\s*(?:@|at|:|-)?\\s*\\$?([0-9,]+(?:\\.[0-9]+)?)(?:\\s*(?:/|-|to|or)\\s*\\$?([0-9,]+(?:\\.[0-9]+)?))?)?"
        val dirFirstRe = Regex(
            "^(BUY|SELL|LONG|SHORT)\\s+(?:(?:now|cmp|market)\\s+)?#?($symGroup)(?:\\s+(?:now|cmp|market))?$priceRangeGrp$",
            RegexOption.IGNORE_CASE
        )
        val symFirstRe = Regex(
            "^#?($symGroup)\\s+(BUY|SELL|LONG|SHORT)(?:\\s+(?:now|cmp|market))?$priceRangeGrp$",
            RegexOption.IGNORE_CASE
        )

        var rawDir: String? = null
        var rawToken: String? = null
        var rawPrice: String? = null
        var rawPrice2: String? = null

        val m1 = dirFirstRe.matchEntire(compact)
        if (m1 != null) {
            rawDir = m1.groupValues[1]
            rawToken = m1.groupValues[2]
            rawPrice = m1.groupValues[3].takeIf { it.isNotBlank() }
            rawPrice2 = m1.groupValues[4].takeIf { it.isNotBlank() }
        } else {
            val m2 = symFirstRe.matchEntire(compact) ?: return null
            rawToken = m2.groupValues[1]
            rawDir = m2.groupValues[2]
            rawPrice = m2.groupValues[3].takeIf { it.isNotBlank() }
            rawPrice2 = m2.groupValues[4].takeIf { it.isNotBlank() }
        }

        if (quickTp != null && rawPrice != null) return null

        val cleanSym = rawToken.uppercase(Locale.US).replace("/", "")
        val normalizedSymbol = ParserConstants.FOREX_SYMBOL_ALIASES[cleanSym]
            ?: if (cleanSym in ParserConstants.FOREX_PAIRS && !ParserConstants.FALSE_FOREX_WORDS.matches(cleanSym)) cleanSym else return null

        val expandedEntries = when {
            rawPrice != null && rawPrice2 != null -> forexExpandEntrySlice("$rawPrice/$rawPrice2")
            rawPrice != null -> listOfNotNull(HybridOptionsParser.parseNumber(rawPrice)?.takeIf { it > 0.0 })
            else -> emptyList()
        }
        if (rawPrice != null && expandedEntries.isEmpty()) return null
        val price = expandedEntries.firstOrNull()
        val extraEntries = expandedEntries.drop(1)

        val direction = normalizeTeaserDirection(rawDir)
        val priceNote = if (expandedEntries.isNotEmpty()) {
            " @ ${expandedEntries.joinToString("/") { DefaultRulesEngine.formatG(it) }}"
        } else ""
        val tpNote = quickTp?.let { " (quick TP ${DefaultRulesEngine.formatG(it)})" } ?: ""
        return ParsedSignal(
            category = "FOREX",
            symbol = normalizedSymbol,
            direction = direction,
            entryPrice = price,
            additionalEntries = extraEntries,
            stopLoss = null,
            targets = quickTp?.let { listOf(it) } ?: emptyList(),
            entryMode = "teaser_waiting",
            status = "waiting_setup",
            confidence = 0.85,
            review = "not_required",
            explanation = "Forex teaser: $normalizedSymbol $direction$priceNote$tpNote — waiting for follow-up full setup."
        )
    }

    fun forexExpandEntrySlice(sliceText: String?): List<Double> {
        if (sliceText.isNullOrBlank()) return emptyList()
        val mRng = Regex("\\$?([0-9,]+(?:\\.[0-9]+)?)\\s*(?:-|/|TO|OR)\\s*\\$?([0-9,]+(?:\\.[0-9]+)?)", RegexOption.IGNORE_CASE).find(sliceText)
        if (mRng != null) {
            val rawA = mRng.groupValues[1]
            val rawB = mRng.groupValues[2]
            val a = HybridOptionsParser.parseNumber(rawA)
            var b = HybridOptionsParser.parseNumber(rawB)
            if (a != null && b != null) {
                val cleanA = rawA.replace(",", "").trim()
                val cleanB = rawB.replace(",", "").trim()
                if (a >= 100.0 && '.' !in cleanA && '.' !in cleanB && cleanA.length > cleanB.length) {
                    val scale = 10.0.pow(cleanB.length).toLong()
                    val base = (a.toLong() / scale) * scale
                    val candidates = listOf(base + b, base + scale + b, base - scale + b)
                    val best = candidates.minByOrNull { abs(it - a) }!!
                    if (abs(best - a) <= a * 0.1) b = best
                }
                return if (abs(a - b) < 1e-9) listOf(a) else listOf(a, b)
            }
        }
        return HybridOptionsParser.extractNumbers(sliceText).filter { it > 0.0 }.distinct().take(2)
    }

    fun forexParseTargetLine(line: String): List<Double> {
        var s = line.trim()
        if (s.isEmpty()) return emptyList()
        s = Regex("^\\d{1,2}\\s*[).:\\-_]?(?=\\s*(?:take[\\s\\-]+profit|targets?|tps?)\\b)", RegexOption.IGNORE_CASE).replace(s, "")
        s = s.trim()
        s = Regex(
            "^(?:take[\\s\\-]+profit\\s+targets?|take[\\s\\-]+profit|targets?|tps?)(?:\\d{1,2}|\\s+(?:1st|2nd|3rd|\\d{1,2}(?:st|nd|rd|th)|\\d{1,2}(?=\\s*[):\\-])))?\\s*[.):\\-@]*\\s*",
            RegexOption.IGNORE_CASE
        ).replace(s, "")
        s = Regex("^\\d{1,2}\\s*(?:\\)|[.:\\-_]\\s+)").replace(s, "")
        return HybridOptionsParser.extractNumbers(s).filter { it > 0.0 }
    }

    fun parseSingleForexBlock(
        rawBlock: String,
        category: String = "Forex",
        slRules: Map<String, DefaultSlCategoryRule>? = null,
        forexRrConfig: DefaultRulesEngine.ForexRrConfig? = null
    ): ParsedSignal {
        var raw = HybridOptionsParser.normalizeText(stripCircledBullets(rawBlock))
        raw = Regex("[→➔➜➤➡⇒]+|->").replace(raw, ":")
        raw = Regex("\\b(sl|stoploss|stop\\s*loss|tp|target)\\s*\\.(?=\\s*\\d)", RegexOption.IGNORE_CASE).replace(raw, "$1:")
        val cleaned = stripLeverageNoise(raw)

        // 1. Symbol extraction
        var symbol: String? = null
        val mSlash = Regex("(?:#|\\$|\\b)([A-Z]{3})\\s*/\\s*([A-Z]{3})\\b", RegexOption.IGNORE_CASE).find(cleaned)
        if (mSlash != null) {
            val pair = "${mSlash.groupValues[1].uppercase(Locale.US)}${mSlash.groupValues[2].uppercase(Locale.US)}"
            symbol = ParserConstants.FOREX_SYMBOL_ALIASES[pair] ?: pair
        }
        if (symbol == null) {
            val mSpaceAlias = Regex(
                "(?:#|\\$|\\b)(US\\s+OIL|CRUDE\\s+OIL|XAU\\s+USD|XAG\\s+USD|DOW\\s+30)\\b",
                RegexOption.IGNORE_CASE
            ).find(cleaned)
            if (mSpaceAlias != null) {
                val compact = mSpaceAlias.groupValues[1].uppercase(Locale.US).replace(Regex("\\s+"), " ")
                val noSpace = compact.replace(" ", "")
                symbol = ParserConstants.FOREX_SYMBOL_ALIASES[compact] ?: ParserConstants.FOREX_SYMBOL_ALIASES[noSpace]
            }
        }
        if (symbol == null) {
            for (tokMatch in Regex("(?:#|\\$|\\b)([A-Z0-9]{3,12})\\b").findAll(cleaned.uppercase(Locale.US))) {
                val tok = tokMatch.groupValues[1]
                val alias = ParserConstants.FOREX_SYMBOL_ALIASES[tok]
                if (alias != null) {
                    symbol = alias
                    break
                }
                if (tok in ParserConstants.FOREX_PAIRS && !ParserConstants.FALSE_FOREX_WORDS.matches(tok)) {
                    symbol = tok
                    break
                }
            }
        }

        // 2. Direction
        val direction: String? = when {
            Regex("\\b(?:SELL|SHORT)\\b", RegexOption.IGNORE_CASE).containsMatchIn(cleaned) -> "SELL"
            Regex("\\b(?:BUY|LONG)\\b", RegexOption.IGNORE_CASE).containsMatchIn(cleaned) -> "BUY"
            else -> null
        }

        // 3. Extract & mask Stop Loss FIRST (supports SL, Stop Loss, Stop-Loss, Stop Target, 'SL @ 3670', and relative 'SL 30 PIPS' / 'SL 15 POINT')
        var stopLoss: Double? = null
        var slRelativeUnit: String? = null
        var working = cleaned
        val mSl = Regex(
            "\\b(?:stop\\s*sl|stoploss|stop[\\s\\-]*loss|stop\\s*targets?|sl)\\b[ \\t]*[:\\-=@]{0,2}[ \\t]*(?:(?:\\r?\\n[ \\t]*)+(?:\\d{1,2}\\s*(?:\\)[ \\t]*|[.:\\-][ \\t]+))?)?[^\\d\\nA-Za-z]{0,12}([0-9,]+(?:\\.[0-9]+)?)(?:[ \\t]*(POINTS?|PTS?|PIPS?)\\b)?",
            RegexOption.IGNORE_CASE
        ).find(working)
        if (mSl != null) {
            stopLoss = HybridOptionsParser.parseNumber(mSl.groupValues[1])
            val unitRaw = mSl.groupValues[2].uppercase(Locale.US)
            slRelativeUnit = when {
                unitRaw.startsWith("PIP") -> "PIP"
                unitRaw.startsWith("PT") || unitRaw.startsWith("POINT") -> "POINT"
                else -> null
            }
            working = HybridOptionsParser.maskSpan(working, mSl.range.first, mSl.range.last + 1)
        }

        // 4. Entry & entry_mode
        var entryPrice: Double? = null
        var additionalEntries: List<Double> = emptyList()
        var entryMode = "limit"
        var hasExplicitEntryNow = false

        val tpLinePrefixRe = Regex(
            "^[^\\nA-Za-z0-9]{0,6}(?:\\d{1,2}\\s*[).:\\-_]?\\s*)?(?:take[\\s\\-]+profit|targets?|tps?)\\d*\\b",
            RegexOption.IGNORE_CASE
        )
        val entryLineRe = Regex(
            "(?:\\b(?:entry\\s*zone|entry\\s*area|entry\\s*price|entry\\s*targets?|entries|entrys|entry|at)\\b|@)[ \\t]*[:\\-=]{0,2}[ \\t]*([^\\n]+?)(?=\\s*\\b(?:tp\\d*|targets?|take[\\s\\-]+profit|sl|stoploss|stop[\\s\\-]*loss|stop\\s*targets?)\\b|\\r?\\n|$)",
            RegexOption.IGNORE_CASE
        )
        val mEntryLine = entryLineRe.findAll(working).firstOrNull { m ->
            val lineStart = working.lastIndexOf('\n', m.range.first).let { if (it < 0) 0 else it + 1 }
            val lineEnd = working.indexOf('\n', m.range.first).let { if (it < 0) working.length else it }
            val fullLine = working.substring(lineStart, lineEnd)
            val isAtOnly = m.value.trimStart().startsWith("@") || m.value.trimStart().lowercase(Locale.US).startsWith("at")
            !(isAtOnly && tpLinePrefixRe.containsMatchIn(fullLine))
        }
        if (mEntryLine != null) {
            val seg = mEntryLine.groupValues[1].trim()
            val nums = forexExpandEntrySlice(seg)
            if (nums.isNotEmpty()) {
                entryPrice = nums[0]
                additionalEntries = nums.drop(1)
                working = HybridOptionsParser.maskSpan(working, mEntryLine.range.first, mEntryLine.range.last + 1)
            } else if (Regex("\\b(?:now|market|cmp)\\b", RegexOption.IGNORE_CASE).containsMatchIn(seg)) {
                entryMode = "market_now"
                hasExplicitEntryNow = true
                working = HybridOptionsParser.maskSpan(working, mEntryLine.range.first, mEntryLine.range.last + 1)
            }
        }

        // Pattern B: 'BUY NOW 3733', 'Sell 3742 - 3745', 'SELL LEVEL : 3781 - 3785', 'buy 3724/20', 'BUY 3724 OR 3720'
        if (entryPrice == null) {
            val mDirNum = Regex(
                "\\b(?:buy|sell|long|short)(?:[ \\t]+(?:now|limit|stop|level|zone|range|price|area|above|below|near|around|at))?[ \\t]*[:\\-=@]?[ \\t]*\\$?([0-9,]+(?:\\.[0-9]+)?(?:[ \\t]*(?:-|/|to|or|[ \\t])[ \\t]*\\$?[0-9,]+(?:\\.[0-9]+)?)?)",
                RegexOption.IGNORE_CASE
            ).find(working)
            if (mDirNum != null) {
                val nums = forexExpandEntrySlice(mDirNum.groupValues[1])
                if (nums.isNotEmpty()) {
                    entryPrice = nums[0]
                    additionalEntries = nums.drop(1)
                    working = HybridOptionsParser.maskSpan(working, mDirNum.range.first, mDirNum.range.last + 1)
                }
            }
        }

        // Pattern B2: 'Buy USOIL: $81.70 - $81', 'BUY XAUUSD 3750 3745', 'SELL XAGUSD NOW 31.50'
        if (entryPrice == null) {
            val mDirSymNum = Regex(
                "\\b(?:buy|sell|long|short)(?:[ \\t]+(?:now|limit|stop))?[ \\t]+#?\\$?(?:[A-Z]{3}/[A-Z]{3}|[A-Z][A-Z0-9]{2,11})(?:[ \\t]+(?:now|limit|stop|at))?[ \\t]*[:\\-@]?[ \\t]*\\$?([0-9,]+(?:\\.[0-9]+)?(?:[ \\t]*(?:-|/|to|or|[ \\t])[ \\t]*\\$?[0-9,]+(?:\\.[0-9]+)?)?)",
                RegexOption.IGNORE_CASE
            ).find(working)
            if (mDirSymNum != null) {
                val nums = forexExpandEntrySlice(mDirSymNum.groupValues[1])
                if (nums.isNotEmpty()) {
                    entryPrice = nums[0]
                    additionalEntries = nums.drop(1)
                    working = HybridOptionsParser.maskSpan(working, mDirSymNum.range.first, mDirSymNum.range.last + 1)
                }
            }
        }

        // Pattern C: Price BEFORE direction ('3705 Sell Now')
        if (entryPrice == null) {
            val mNumDir = Regex(
                "\\$?\\b([0-9,]+(?:\\.[0-9]+)?(?:[ \\t]*(?:-|/|to|or)[ \\t]*\\$?[0-9,]+(?:\\.[0-9]+)?)?)[ \\t]+(?:buy|sell|long|short)(?:\\s+(?:now|limit|stop))?\\b",
                RegexOption.IGNORE_CASE
            ).find(working)
            if (mNumDir != null) {
                val nums = forexExpandEntrySlice(mNumDir.groupValues[1])
                if (nums.isNotEmpty()) {
                    entryPrice = nums[0]
                    additionalEntries = nums.drop(1)
                    working = HybridOptionsParser.maskSpan(working, mNumDir.range.first, mNumDir.range.last + 1)
                }
            }
        }

        // Convert relative SL (points or pips) anchored to Entry 1
        var convertedRelativeSlNote: String? = null
        if (stopLoss != null && slRelativeUnit != null && entryPrice != null && direction in setOf("BUY", "SELL")) {
            val isPips = slRelativeUnit == "PIP"
            val conv = convertRelativeOffsets(entryPrice, direction!!, listOf(stopLoss), isPips, symbol, isStopLoss = true)
            if (conv.isNotEmpty()) {
                stopLoss = conv.first()
                convertedRelativeSlNote = "Converted ${if (isPips) "pip" else "point"} SL from Entry 1 (${DefaultRulesEngine.formatG(entryPrice)})"
            }
        }

        // 5. Targets (supporting both absolute prices and relative POINT/PIP offsets from Entry 1)
        val targetsMutable = mutableListOf<Double>()
        var convertedRelativeTargetsNote: String? = null
        fun appendTargetLine(ln: String, blockHasPointHdr: Boolean = false, blockHasPipHdr: Boolean = false) {
            val lineNums = forexParseTargetLine(ln)
            if (lineNums.isEmpty()) return
            val isPipLine = blockHasPipHdr || PIP_SUFFIX_RE.containsMatchIn(ln)
            val isPointLine = !isPipLine && (blockHasPointHdr || POINT_SUFFIX_RE.containsMatchIn(ln))
            val resolved = if ((isPipLine || isPointLine) && entryPrice != null && direction in setOf("BUY", "SELL")) {
                convertedRelativeTargetsNote = "Converted ${if (isPipLine) "pip" else "point"} targets from Entry 1 (${DefaultRulesEngine.formatG(entryPrice)})"
                convertRelativeOffsets(entryPrice, direction!!, lineNums, isPipLine, symbol, isStopLoss = false)
            } else {
                lineNums
            }
            for (num in resolved) {
                if (num !in targetsMutable) targetsMutable += num
            }
        }

        val mMultiTp = Regex(
            "^\\s*(?:take[\\s\\-]+profit\\s+targets?|take[\\s\\-]+profit|targets?|tps?)(?:\\s*\\([^\\n]{1,20}\\))?\\s*[:\\-=]{0,2}\\s*$\\n([\\s\\S]*?)(?=\\n\\s*(?:stop|sl\\b|follow|manage|note|published|--)|$)",
            setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
        ).find(working)
        if (mMultiTp != null) {
            val hdrLine = mMultiTp.value.substringBefore('\n')
            val hdrPips = PIP_HEADER_RE.containsMatchIn(hdrLine)
            val hdrPoints = !hdrPips && POINT_HEADER_RE.containsMatchIn(hdrLine)
            for (ln in mMultiTp.groupValues[1].lines()) {
                appendTargetLine(ln, blockHasPointHdr = hdrPoints, blockHasPipHdr = hdrPips)
            }
        }

        if (targetsMutable.isEmpty()) {
            val lineTpRe = Regex(
                "(?:^\\s*\\d{0,2}\\s*[).:\\-_]?\\s*(?:take[\\s\\-]+profit|targets?|tps?)\\b|\\b(?:tp|target)\\s*(?:\\d+(?:st|nd|rd|th)?|1st|2nd|3rd|4th|5th)\\b)",
                RegexOption.IGNORE_CASE
            )
            for (ln in working.lines()) {
                if (lineTpRe.containsMatchIn(ln)) {
                    appendTargetLine(ln)
                }
            }
        }
        var targets = HybridOptionsParser.cleanTargets(targetsMutable)

        // 6. Direction sanity filter
        if (entryPrice != null && direction in setOf("BUY", "SELL")) {
            val allEnt = listOf(entryPrice) + additionalEntries
            val refLow = allEnt.min()
            val refHigh = allEnt.max()
            targets = if (direction == "BUY") {
                targets.filter { it > refLow }
            } else {
                targets.filter { it < refHigh }
            }
        }

        val isTeaserEligible = stopLoss == null &&
            additionalEntries.size <= 1 &&
            !hasExplicitEntryNow &&
            (targets.isEmpty() || (entryPrice == null && targets.size == 1))
        val teaserCandidate = if (isTeaserEligible) tryParseForexTeaser(cleaned) else null
        if (teaserCandidate != null) {
            return teaserCandidate
        }

        if (entryPrice == null && entryMode != "market_now") {
            if (Regex("\\b(?:buy|sell|long|short|entry)\\s*now\\b", RegexOption.IGNORE_CASE).containsMatchIn(working) ||
                (symbol != null && direction != null && Regex("\\b(?:tp|target)\\b", RegexOption.IGNORE_CASE).containsMatchIn(working))
            ) {
                entryMode = "market_now"
            }
        }

        val issues = mutableListOf<String>()
        if (symbol == null) issues += "missing forex symbol"
        if (direction == null) issues += "missing direction"
        if (entryPrice == null && entryMode != "market_now") issues += "missing entry"

        val status = if (issues.isEmpty()) "parsed" else "needs_review"
        val review = if (status == "parsed") "not_required" else "required"
        val confidence = if (status == "parsed" && entryPrice != null) 0.94 else if (status == "parsed") 0.86 else 0.4

        val entryDisp = if (entryPrice != null) {
            (listOf(entryPrice) + additionalEntries).joinToString("/") { DefaultRulesEngine.formatG(it) }
        } else {
            entryMode
        }
        val explParts = mutableListOf("Forex parser: symbol=${symbol ?: "none"}, dir=${direction ?: "none"}, entry=$entryDisp")
        if (stopLoss != null) explParts += "SL=${DefaultRulesEngine.formatG(stopLoss)}"
        if (targets.isNotEmpty()) explParts += "TPs=${targets.joinToString("/") { DefaultRulesEngine.formatG(it) }}"
        if (convertedRelativeSlNote != null) explParts += convertedRelativeSlNote
        if (convertedRelativeTargetsNote != null) explParts += convertedRelativeTargetsNote
        if (issues.isNotEmpty()) explParts += "Issues: ${issues.joinToString(", ")}"

        var res = ParsedSignal(
            category = "FOREX",
            symbol = symbol,
            direction = direction,
            entryPrice = entryPrice,
            additionalEntries = additionalEntries,
            stopLoss = stopLoss,
            targets = targets,
            entryMode = entryMode,
            status = status,
            confidence = confidence,
            review = review,
            explanation = explParts.joinToString(" | ") + "."
        )
        if (status == "parsed") {
            res = DefaultRulesEngine.applyPostParseRules(res, category.ifBlank { "Forex" }, slRules, forexRrConfig)
        }
        return res
    }

    fun parseSingleMcxBlock(
        block: String,
        category: String = "MCX",
        slRules: Map<String, DefaultSlCategoryRule>? = null,
        forexRrConfig: DefaultRulesEngine.ForexRrConfig? = null
    ): ParsedSignal {
        if (isComexOrInternationalUsdBlock(block)) {
            return routeComexBlockToForex(
                block = block,
                sourceCategory = category.ifBlank { "MCX" },
                slRules = slRules,
                forexRrConfig = forexRrConfig
            )
        }
        val commPattern = ParserConstants.mcxCommodityPattern()
        val idxPattern = ParserConstants.indianIndexPattern()
        val combinedPattern = "$commPattern|$idxPattern"
        val mComm = Regex("\\b($commPattern)\\b", RegexOption.IGNORE_CASE).find(block)
        val mIdx = if (mComm == null) Regex("\\b($idxPattern)\\b", RegexOption.IGNORE_CASE).find(block) else null
        val symbol = mComm?.let { ParserConstants.normalizeMcxAlias(it.groupValues[1]) }
            ?: mIdx?.let { ParserConstants.normalizeIndianIndexAlias(it.groupValues[1]) }

        val direction: String? = when {
            Regex("\\b(?:SELL|SHORT)\\b", RegexOption.IGNORE_CASE).containsMatchIn(block) -> "SELL"
            Regex("\\b(?:BUY|LONG)\\b", RegexOption.IGNORE_CASE).containsMatchIn(block) -> "BUY"
            else -> null
        }

        val entryWorking = HybridOptionsParser.maskNoiseTokens(block)
        var entryPrice: Double? = null
        var additionalEntries: List<Double> = emptyList()
        var entryMode = "limit"

        val mEnt = Regex(
            "\\b(?:entry(?:\\s*(?:price|zone|area|level|range))?|entries|level|zone|range|at|cmp|near)[ \\t]*[:\\-=]{0,2}[ \\t]*([^\\n]+)",
            RegexOption.IGNORE_CASE
        ).find(entryWorking)
        if (mEnt != null) {
            val nums = extractCleanNumbers(mEnt.groupValues[1])
            if (nums.isNotEmpty()) {
                entryPrice = nums[0]
                additionalEntries = nums.drop(1)
            }
        }
        if (entryPrice == null) {
            val mDirLevel = Regex(
                "\\b(?:(?:buy|sell|long|short)[ \\t]+(?:level|zone|range|price|area|above|below|near|at|around)|(?:buy|sell|long|short)[ \\t]*:)[ \\t]*[:\\-=]?[ \\t]*([^\\n]+)",
                RegexOption.IGNORE_CASE
            ).find(entryWorking)
            if (mDirLevel != null) {
                val nums = extractCleanNumbers(mDirLevel.groupValues[1])
                if (nums.isNotEmpty()) {
                    entryPrice = nums[0]
                    additionalEntries = nums.drop(1)
                }
            }
        }
        if (entryPrice == null) {
            val mHdr = Regex(
                "\\b(?:buy|sell|long|short)\\s+(?:(?:mcx|nfo|nse|bse)\\s+)?(?:$combinedPattern)(?:\\s+(?:futures?|fut))?[ \\t]*[:\\-@]?[ \\t]*([^\\n]+)",
                RegexOption.IGNORE_CASE
            ).find(entryWorking)
            if (mHdr != null) {
                val nums = extractCleanNumbers(mHdr.groupValues[1])
                if (nums.isNotEmpty()) {
                    entryPrice = nums[0]
                    additionalEntries = nums.drop(1)
                }
            }
        }

        if (entryPrice == null && Regex("\\b(?:buy|sell)\\s*now\\b", RegexOption.IGNORE_CASE).containsMatchIn(block)) {
            entryMode = "market_now"
        }

        val cleanBlock = HybridOptionsParser.maskSignalDateLines(block)
        // Extract explicit `EXPIRY:` label first (e.g. "EXPIRY: DECEMBER 2026", "EXPIRY: JANUARY 2027"),
        // falling back to inline MCX contract month hints (e.g. "GOLD (FEBRUARY)", "(18 DEC)", "GOLD DECEMBER FUT").
        val explicitExpiry = HybridOptionsParser.extractLabeledExpiryHint(cleanBlock)
        val mExpiryParen = Regex(
            "\\(\\s*(\\d{1,2}\\s*)?(${ParserConstants.MONTHS_PATTERN})(?:\\s*20\\d{2})?\\s*\\)",
            RegexOption.IGNORE_CASE
        ).find(cleanBlock)
        val mExpiryInline = if (explicitExpiry == null && mExpiryParen == null && mComm != null) {
            Regex(
                "\\b(?:$commPattern)\\s+(?:\\d{1,2}\\s*)?(${ParserConstants.MONTHS_PATTERN})(?:\\s*(?:20\\d{2}|FUT(?:URES?)?))?\\b",
                RegexOption.IGNORE_CASE
            ).find(cleanBlock)
        } else null
        val expiryDate = explicitExpiry ?: (mExpiryParen?.groupValues?.get(2) ?: mExpiryInline?.groupValues?.get(1))
            ?.trim()
            ?.uppercase(Locale.US)
            ?.take(3)

        val mSl = Regex(
            "\\b(?:stoploss|stop[\\s\\-]*loss|sl)[ \\t]*[:\\-=@]{0,2}[ \\t]*(?:\\r?\\n[ \\t]*)?[\\$₹]?[ \\t]*([0-9,]+(?:\\.[0-9]+)?)(?:[ \\t]*(POINTS?|PTS?|PIPS?)\\b)?",
            RegexOption.IGNORE_CASE
        ).find(block)
        var stopLoss = mSl?.let { HybridOptionsParser.parseNumber(it.groupValues[1]) }
        var convertedSlNote: String? = null
        if (mSl != null && stopLoss != null && entryPrice != null && direction in setOf("BUY", "SELL")) {
            val slUnitRaw = mSl.groupValues[2].uppercase(Locale.US)
            if (slUnitRaw.startsWith("POINT") || slUnitRaw.startsWith("PT") || slUnitRaw.startsWith("PIP")) {
                val isPips = slUnitRaw.startsWith("PIP")
                val conv = convertRelativeOffsets(entryPrice, direction!!, listOf(stopLoss), isPips, symbol, isStopLoss = true)
                if (conv.isNotEmpty()) {
                    stopLoss = conv.first()
                    convertedSlNote = "Converted ${if (isPips) "pip" else "point"} SL from Entry 1 (${DefaultRulesEngine.formatG(entryPrice)})"
                }
            }
        }

        val targetsMutable = mutableListOf<Double>()
        var convertedTargetsNote: String? = null
        val tpRe = Regex(
            "^[^\\nA-Za-z0-9]{0,8}(?:targets?|tgt|tps?)\\s*(?:\\d{1,2}(?:st|nd|rd|th)|\\d{1,2}(?=\\s*[:\\-=]))?\\s*[:\\-=]?\\s*([^\\n]+)$",
            setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
        )
        for (mTp in tpRe.findAll(block)) {
            val rawSeg = mTp.groupValues[1]
            val rawNums = extractTargetsFromBlock(rawSeg)
            val isPipLine = PIP_SUFFIX_RE.containsMatchIn(rawSeg) || PIP_HEADER_RE.containsMatchIn(mTp.value)
            val isPointLine = !isPipLine && (POINT_SUFFIX_RE.containsMatchIn(rawSeg) || POINT_HEADER_RE.containsMatchIn(mTp.value))
            val resolved = if ((isPointLine || isPipLine) && entryPrice != null && direction in setOf("BUY", "SELL")) {
                convertedTargetsNote = "Converted ${if (isPipLine) "pip" else "point"} targets from Entry 1 (${DefaultRulesEngine.formatG(entryPrice)})"
                convertRelativeOffsets(entryPrice, direction!!, rawNums, isPipLine, symbol, isStopLoss = false)
            } else {
                rawNums
            }
            for (num in resolved) {
                if (num !in targetsMutable) targetsMutable += num
            }
        }
        val cleanedTargets = HybridOptionsParser.cleanTargets(targetsMutable)
        val targets = when (direction) {
            "SELL" -> cleanedTargets.sortedDescending()
            "BUY" -> cleanedTargets.sorted()
            else -> cleanedTargets
        }

        val issues = mutableListOf<String>()
        if (symbol == null) issues += "missing MCX commodity"
        if (direction == null) issues += "missing direction"
        if (entryPrice == null && entryMode != "market_now") issues += "missing entry"

        val status = if (issues.isEmpty()) "parsed" else "needs_review"
        val review = if (status == "parsed") "not_required" else "required"
        val confidence = if (status == "parsed") 0.93 else 0.4

        val explParts = mutableListOf(
            "MCX parser: symbol=${symbol ?: "none"}, dir=${direction ?: "none"}, entry=${entryPrice?.let { DefaultRulesEngine.formatPyFloat(it) } ?: entryMode}"
        )
        if (stopLoss != null) explParts += "SL=${DefaultRulesEngine.formatG(stopLoss)}"
        if (targets.isNotEmpty()) explParts += "TPs=${targets.joinToString("/") { DefaultRulesEngine.formatG(it) }}"
        if (convertedSlNote != null) explParts += convertedSlNote
        if (convertedTargetsNote != null) explParts += convertedTargetsNote
        if (issues.isNotEmpty()) explParts += "Issues: ${issues.joinToString(", ")}"

        var res = ParsedSignal(
            category = "MCX",
            symbol = symbol,
            direction = direction,
            entryPrice = entryPrice,
            additionalEntries = additionalEntries,
            stopLoss = stopLoss,
            targets = targets,
            expiryDate = expiryDate,
            entryMode = entryMode,
            status = status,
            confidence = confidence,
            review = review,
            explanation = explParts.joinToString(" | ") + "."
        )
        if (slRules != null && status == "parsed") {
            res = DefaultRulesEngine.applyDefaultSl(res, category.ifBlank { "MCX" }, slRules)
            res = DefaultRulesEngine.applyDefaultTargets(res, category.ifBlank { "MCX" }, slRules)
        }
        return res
    }

    private fun splitMultiTradeBlocks(rawText: String, headerRe: Regex): List<String> {
        val matches = headerRe.findAll(rawText).toList()
        if (matches.size !in 2..10) return emptyList()
        val blocks = mutableListOf<String>()
        for (idx in matches.indices) {
            val start = matches[idx].range.first
            val end = if (idx + 1 < matches.size) matches[idx + 1].range.first else rawText.length
            val chunk = rawText.substring(start, end).trim()
            if (chunk.isNotEmpty()) blocks += chunk
        }
        return blocks
    }

    private fun parseMcxSignals(
        message: String?,
        category: String = "MCX",
        slRules: Map<String, DefaultSlCategoryRule>? = null,
        forexRrConfig: DefaultRulesEngine.ForexRrConfig? = null
    ): List<ParsedSignal> {
        val raw = HybridOptionsParser.normalizeText(message)
        if (Regex("\\b(?:CE|PE|CALL|PUT)\\b", RegexOption.IGNORE_CASE).containsMatchIn(raw)) {
            return listOf(HybridOptionsParser.parseV34Hybrid(message, category = category, slRules = slRules))
        }
        val commPattern = ParserConstants.mcxCommodityPattern()
        val idxPattern = ParserConstants.indianIndexPattern()
        val headerRe = Regex(
            "^[ \\t]*(?:buy|sell|long|short)\\s+(?:(?:mcx|comex|nymex|spot|nfo|nse|bse)\\s+)?(?:$commPattern|$idxPattern|XAUUSD|XAGUSD|USOIL|UKOIL|WTI|BRENT)\\b",
            setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
        )
        val blocks = splitMultiTradeBlocks(raw, headerRe)
        if (blocks.isNotEmpty()) {
            val parsedBlocks = blocks.map {
                parseSingleMcxBlock(it, category = category, slRules = slRules, forexRrConfig = forexRrConfig)
            }
            if (parsedBlocks.count { !it.symbol.isNullOrBlank() && !it.direction.isNullOrBlank() } >= 2) {
                return parsedBlocks
            }
        }
        return listOf(parseSingleMcxBlock(raw, category = category, slRules = slRules, forexRrConfig = forexRrConfig))
    }

    private fun parseCryptoSignals(
        message: String?,
        category: String = "Crypto",
        slRules: Map<String, DefaultSlCategoryRule>? = null
    ): List<ParsedSignal> {
        val raw = HybridOptionsParser.normalizeText(stripCircledBullets(message.orEmpty()))
        val headerRe = Regex(
            "^[ \\t]*(?:(?:#[A-Z0-9]{2,15}(?:\\s*[/_\\-]\\s*(?:USDT|USDC|BUSD|USD))?|[A-Z0-9]{2,15}\\s*[/_\\-]\\s*(?:USDT|USDC|BUSD|USD)|[A-Z0-9]{2,15}(?:USDT|USDC|BUSD))\\b|(?:buy|sell|long|short)\\s+#?\\$?[A-Z0-9]{2,15}(?:\\s*[/_\\-]\\s*(?:USDT|USDC|BUSD|USD)|USDT|USDC|BUSD)?\\b)",
            setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
        )
        val blocks = splitMultiTradeBlocks(raw, headerRe)
        if (blocks.isNotEmpty()) {
            val parsedBlocks = blocks.map { parseSingleCryptoBlock(it, category = category, slRules = slRules) }
            if (parsedBlocks.count { !it.symbol.isNullOrBlank() && !it.direction.isNullOrBlank() } >= 2) {
                return parsedBlocks
            }
        }
        return listOf(parseSingleCryptoBlock(message.orEmpty(), category = category, slRules = slRules))
    }

    private fun parseForexSignals(
        message: String?,
        category: String = "Forex",
        slRules: Map<String, DefaultSlCategoryRule>? = null,
        forexRrConfig: DefaultRulesEngine.ForexRrConfig? = null
    ): List<ParsedSignal> {
        val raw = HybridOptionsParser.normalizeText(stripCircledBullets(message.orEmpty()))
        val fxTokens = (ParserConstants.FOREX_SYMBOL_ALIASES.keys + ParserConstants.FOREX_PAIRS)
            .sortedByDescending { it.length }
        val fxPattern = fxTokens.joinToString("|") { Regex.escape(it) }
        val headerRe = Regex(
            "^[ \\t]*#?(?:(?:buy|sell|long|short)\\s+(?:now\\s+|limit\\s+|stop\\s+)?(?:$fxPattern)\\b|(?:$fxPattern)(?:\\s*/\\s*(?:usd|gold|xauusd))?\\s+(?:buy|sell|long|short)\\b)",
            setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
        )
        val blocks = splitMultiTradeBlocks(raw, headerRe)
        if (blocks.isNotEmpty()) {
            val parsedBlocks = blocks.map {
                parseSingleForexBlock(it, category = category, slRules = slRules, forexRrConfig = forexRrConfig)
            }
            if (parsedBlocks.count { !it.symbol.isNullOrBlank() && !it.direction.isNullOrBlank() } >= 2) {
                return parsedBlocks
            }
        }
        return listOf(parseSingleForexBlock(message.orEmpty(), category = category, slRules = slRules, forexRrConfig = forexRrConfig))
    }

    fun parseSignals(
        message: String?,
        category: String = "",
        slRules: Map<String, DefaultSlCategoryRule>? = null,
        forexRrConfig: DefaultRulesEngine.ForexRrConfig? = null
    ): List<ParsedSignal> {
        var catNorm = category.trim().lowercase(Locale.US)
        if (catNorm.isEmpty()) {
            catNorm = HybridOptionsParser.detectCategory("", HybridOptionsParser.normalizeText(message)).lowercase(Locale.US)
        }
        return when (catNorm) {
            "crypto" -> parseCryptoSignals(message, category = category.ifBlank { "Crypto" }, slRules = slRules)
            "forex", "fx" -> parseForexSignals(
                message,
                category = category.ifBlank { "Forex" },
                slRules = slRules,
                forexRrConfig = forexRrConfig
            )
            "mcx" -> parseMcxSignals(
                message,
                category = category.ifBlank { "MCX" },
                slRules = slRules,
                forexRrConfig = forexRrConfig
            )
            else -> listOf(HybridOptionsParser.parseV34Hybrid(message, category = category, slRules = slRules))
        }
    }

    fun parseSignal(
        message: String?,
        category: String = "",
        slRules: Map<String, DefaultSlCategoryRule>? = null,
        forexRrConfig: DefaultRulesEngine.ForexRrConfig? = null
    ): ParsedSignal = parseSignals(message, category, slRules, forexRrConfig).first()
}
