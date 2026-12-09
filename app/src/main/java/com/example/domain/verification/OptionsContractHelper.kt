package com.example.domain.verification

import com.example.domain.model.Candle
import com.example.domain.parser.DefaultRulesEngine
import com.example.util.TimeUtils
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

enum class StrikeBucket(
    val code: String,
    val label: String,
    val group: String,
    val sortOrder: Int
) {
    ITM_3("ITM-3", "Deep ITM", "ITM", 0),
    ITM_2("ITM-2", "Mid ITM", "ITM", 1),
    ITM_1("ITM-1", "Normal ITM", "ITM", 2),
    OTM_1("OTM-1", "Normal OTM", "OTM", 3),
    OTM_2("OTM-2", "Mid OTM", "OTM", 4),
    OTM_3("OTM-3", "Deep OTM", "OTM", 5);

    companion object {
        val DEFAULT_ORDER: List<StrikeBucket> = listOf(ITM_3, ITM_2, ITM_1, OTM_1, OTM_2, OTM_3)

        fun fromCode(code: String?): StrikeBucket? {
            val clean = (code ?: "").trim().uppercase(Locale.US)
            return entries.firstOrNull { it.code == clean || it.name == clean }
        }
    }
}

data class DteInfo(
    val expiryDate: LocalDate?,
    val expiryIso: String?,
    val dteDays: Long?,
    val isExpired: Boolean,
    val isExpiryDay: Boolean,
    val label: String?
)

data class BucketStrikeSlot(
    val bucket: StrikeBucket,
    val defaultStrike: Double,
    val selectedStrike: Double,
    val isOverridden: Boolean = false
)

data class MultiStrikeComparisonRow(
    val bucketCode: String,
    val bucketLabel: String,
    val bucketGroup: String,
    val strikePrice: Double,
    val defaultStrikePrice: Double,
    val isOverridden: Boolean,
    val contractSymbol: String? = null,
    val instrumentToken: String? = null,
    val provider: String? = null,
    val lotSize: Double = 1.0,
    val lotSizeSource: String = "fallback_default",
    val entryTimestamp: String? = null,
    val entryPremium: Double? = null,
    val estimatedLotCapital: Double? = null,
    val lastPrice: Double? = null,
    val mfePoints: Double? = null,
    val mfePct: Double? = null,
    val maePoints: Double? = null,
    val maePct: Double? = null,
    val simulatedPnlPoints: Double? = null,
    val simulatedPnlAmount: Double? = null,
    val simulatedReturnPct: Double? = null,
    val candleCount: Int = 0,
    val status: String = "ok",
    val note: String? = null
)

object OptionsContractHelper {

    val DEFAULT_STRIKE_STEPS: Map<String, Double> = mapOf(
        "NIFTY" to 50.0,
        "BANKNIFTY" to 100.0,
        "FINNIFTY" to 50.0,
        "MIDCPNIFTY" to 25.0,
        "NIFTYNXT50" to 100.0,
        "SENSEX" to 100.0,
        "BANKEX" to 100.0,
        "CRUDEOIL" to 50.0,
        "NATURALGAS" to 5.0
    )

    private val MONTH_MAP: Map<String, Int> = mapOf(
        "JAN" to 1, "FEB" to 2, "MAR" to 3, "APR" to 4,
        "MAY" to 5, "JUN" to 6, "JUL" to 7, "AUG" to 8,
        "SEP" to 9, "OCT" to 10, "NOV" to 11, "DEC" to 12
    )

    private val ISO_DATE_FMT = DateTimeFormatter.ISO_LOCAL_DATE
    private val DD_MMM_YYYY_FMT = DateTimeFormatterBuilder()
        .parseCaseInsensitive()
        .appendPattern("ddMMMyyyy")
        .toFormatter(Locale.US)
    private val DD_DASH_MMM_YYYY_FMT = DateTimeFormatterBuilder()
        .parseCaseInsensitive()
        .appendPattern("dd-MMM-yyyy")
        .toFormatter(Locale.US)

    private val FULL_MONTH_NORM: List<Pair<Regex, String>> = listOf(
        Regex("\\bJANUARY\\b") to "JAN",
        Regex("\\bFEBRUARY\\b") to "FEB",
        Regex("\\bMARCH\\b") to "MAR",
        Regex("\\bAPRIL\\b") to "APR",
        Regex("\\bJUNE\\b") to "JUN",
        Regex("\\bJULY\\b") to "JUL",
        Regex("\\bAUGUST\\b") to "AUG",
        Regex("\\bSEPT(?:EMBER)?\\b") to "SEP",
        Regex("\\bOCTOBER\\b") to "OCT",
        Regex("\\bNOVEMBER\\b") to "NOV",
        Regex("\\bDECEMBER\\b") to "DEC"
    )

    fun normalizeMonthNames(raw: String): String {
        var s = raw.trim().uppercase(Locale.US)
        for ((re, abbr) in FULL_MONTH_NORM) {
            s = re.replace(s, abbr)
        }
        return s.replace(Regex("\\s+"), " ").trim()
    }

    data class ParsedExpiryHint(
        val date: LocalDate,
        val isMonthOnly: Boolean,
        val yearMonth: YearMonth = YearMonth.from(date)
    )

    /**
     * Parses an expiry hint (exact date or month-only like `DEC 2026` / `DECEMBER 2026` / `JAN`)
     * into a [ParsedExpiryHint], distinguishing month-only constraints from exact contract dates.
     */
    fun parseExpiryHint(raw: String?, refDate: LocalDate? = null): ParsedExpiryHint? {
        val text = normalizeMonthNames(raw ?: "")
        if (text.isBlank()) return null
        val base = refDate ?: SignalLifecyclePolicy.todayIst()

        val isoPrefix = Regex("""^(\d{4}-\d{2}-\d{2})""").find(text)
        if (isoPrefix != null) {
            runCatching {
                val d = LocalDate.parse(isoPrefix.groupValues[1], ISO_DATE_FMT)
                return ParsedExpiryHint(d, isMonthOnly = false)
            }
        }
        runCatching { return ParsedExpiryHint(LocalDate.parse(text, DD_MMM_YYYY_FMT), isMonthOnly = false) }
        runCatching { return ParsedExpiryHint(LocalDate.parse(text, DD_DASH_MMM_YYYY_FMT), isMonthOnly = false) }

        val clean = Regex("""[^A-Z0-9]""").replace(text, "")
        // ddMMMyyyy e.g. 27MAR2026 / 9DEC2026
        Regex("""^(\d{1,2})([A-Z]{3})(\d{4})$""").matchEntire(clean)?.let { m ->
            val d = m.groupValues[1].toIntOrNull() ?: return null
            val mon = MONTH_MAP[m.groupValues[2]] ?: return null
            val y = m.groupValues[3].toIntOrNull() ?: return null
            return runCatching { ParsedExpiryHint(LocalDate.of(y, mon, d), isMonthOnly = false) }.getOrNull()
        }
        // ddMMMyy e.g. 27MAR26
        Regex("""^(\d{1,2})([A-Z]{3})(\d{2})$""").matchEntire(clean)?.let { m ->
            val d = m.groupValues[1].toIntOrNull() ?: return null
            val mon = MONTH_MAP[m.groupValues[2]] ?: return null
            val y = 2000 + (m.groupValues[3].toIntOrNull() ?: return null)
            return runCatching { ParsedExpiryHint(LocalDate.of(y, mon, d), isMonthOnly = false) }.getOrNull()
        }
        // ddMMM e.g. 27MAR (infer year from refDate or todayIst)
        Regex("""^(\d{1,2})([A-Z]{3})$""").matchEntire(clean)?.let { m ->
            val d = m.groupValues[1].toIntOrNull() ?: return null
            val mon = MONTH_MAP[m.groupValues[2]] ?: return null
            val candidate = runCatching { LocalDate.of(base.year, mon, d) }.getOrNull()
            if (candidate != null) {
                val adj = if (candidate.isBefore(base.minusDays(180))) {
                    runCatching { LocalDate.of(base.year + 1, mon, d) }.getOrNull() ?: candidate
                } else {
                    candidate
                }
                return ParsedExpiryHint(adj, isMonthOnly = false)
            }
        }
        // Month-only with 4-digit year e.g. DEC2026 / DEC 2026
        Regex("""^([A-Z]{3})(\d{4})$""").matchEntire(clean)?.let { m ->
            val mon = MONTH_MAP[m.groupValues[1]] ?: return null
            val y = m.groupValues[2].toIntOrNull() ?: return null
            val ym = runCatching { YearMonth.of(y, mon) }.getOrNull() ?: return null
            return ParsedExpiryHint(ym.atEndOfMonth(), isMonthOnly = true, yearMonth = ym)
        }
        // Month-only with 2-digit year e.g. DEC26
        Regex("""^([A-Z]{3})(\d{2})$""").matchEntire(clean)?.let { m ->
            val mon = MONTH_MAP[m.groupValues[1]] ?: return null
            val y = 2000 + (m.groupValues[2].toIntOrNull() ?: return null)
            val ym = runCatching { YearMonth.of(y, mon) }.getOrNull() ?: return null
            return ParsedExpiryHint(ym.atEndOfMonth(), isMonthOnly = true, yearMonth = ym)
        }
        // Month-only without year e.g. DEC / JAN
        Regex("""^([A-Z]{3})$""").matchEntire(clean)?.let { m ->
            val mon = MONTH_MAP[m.groupValues[1]] ?: return null
            var ym = YearMonth.of(base.year, mon)
            if (ym.atEndOfMonth().isBefore(base.minusDays(180))) {
                ym = ym.plusYears(1)
            }
            return ParsedExpiryHint(ym.atEndOfMonth(), isMonthOnly = true, yearMonth = ym)
        }
        // Numeric dd-MM-yyyy / dd/MM/yyyy fallback
        Regex("""^(\d{1,2})[/\-](\d{1,2})[/\-](\d{4})$""").matchEntire(text)?.let { m ->
            val d = m.groupValues[1].toIntOrNull() ?: return null
            val mon = m.groupValues[2].toIntOrNull() ?: return null
            val y = m.groupValues[3].toIntOrNull() ?: return null
            return runCatching { ParsedExpiryHint(LocalDate.of(y, mon, d), isMonthOnly = false) }.getOrNull()
        }
        return null
    }

    /**
     * Parses ISO `yyyy-MM-dd`, Angel `ddMMMyyyy` / `ddMMMyy`, or numeric/month-named expiry strings
     * into a canonical [LocalDate].
     */
    fun parseExpiryLocalDate(raw: String?, refDate: LocalDate? = null): LocalDate? =
        parseExpiryHint(raw, refDate)?.date

    fun formatIsoDate(date: LocalDate?): String? = date?.format(ISO_DATE_FMT)

    fun computeDte(
        expiryDateRaw: String?,
        todayIst: LocalDate = SignalLifecyclePolicy.todayIst(),
        refDate: LocalDate? = null
    ): DteInfo {
        val hint = parseExpiryHint(expiryDateRaw, refDate ?: todayIst)
            ?: return DteInfo(
                expiryDate = null,
                expiryIso = null,
                dteDays = null,
                isExpired = false,
                isExpiryDay = false,
                label = null
            )
        if (hint.isMonthOnly) {
            val isPastMonth = hint.yearMonth.isBefore(YearMonth.from(todayIst))
            val mName = hint.date.month.getDisplayName(java.time.format.TextStyle.SHORT, Locale.US)
            return DteInfo(
                expiryDate = if (isPastMonth) hint.date else null,
                expiryIso = null,
                dteDays = null,
                isExpired = isPastMonth,
                isExpiryDay = false,
                label = if (isPastMonth) "Expired ($mName ${hint.yearMonth.year})" else "$mName ${hint.yearMonth.year}"
            )
        }
        val expDate = hint.date
        val days = ChronoUnit.DAYS.between(todayIst, expDate)
        val isExpired = days < 0L
        val isExpiryDay = days == 0L
        val label = when {
            isExpired -> "Expired"
            isExpiryDay -> "0 DTE (Expiry Day)"
            else -> "$days DTE"
        }
        return DteInfo(
            expiryDate = expDate,
            expiryIso = expDate.format(ISO_DATE_FMT),
            dteDays = days,
            isExpired = isExpired,
            isExpiryDay = isExpiryDay,
            label = label
        )
    }

    fun expiryCloseInstant(expiryDate: LocalDate): Instant =
        expiryDate.atTime(15, 30).atZone(SignalLifecyclePolicy.IST_ZONE).toInstant()

    fun buildExpiredContractMessage(
        underlying: String?,
        contractSymbol: String?,
        expiryIso: String?,
        signalDateIso: String?,
        hasPreservedCache: Boolean
    ): String {
        val label = contractSymbol?.takeIf { it.isNotBlank() }
            ?: underlying?.takeIf { it.isNotBlank() }
            ?: "Option contract"
        val expPart = expiryIso?.takeIf { it.isNotBlank() } ?: "unknown expiry"
        val sigPart = signalDateIso?.takeIf { it.isNotBlank() } ?: "unknown date"
        return if (hasPreservedCache) {
            "Contract $label expired on $expPart (signal date: $sigPart). Showing preserved pre-expiry cached candles; post-expiry broker re-fetch is blocked to avoid mismatched expiry substitution."
        } else {
            "Contract $label expired on $expPart (signal date: $sigPart). Historical 1m candles for this expired contract are unavailable from the connected broker and no pre-expiry cache was found."
        }
    }

    /**
     * Infers a clean option strike step interval from known index defaults, or from sorted
     * master strikes on the underlying, falling back to an underlying price tier.
     */
    fun inferStrikeStep(
        underlying: String?,
        availableStrikes: List<Double> = emptyList(),
        anchorPrice: Double? = null
    ): Double {
        val cleanUnderlying = (underlying ?: "").trim().uppercase(Locale.US)
        DEFAULT_STRIKE_STEPS[cleanUnderlying]?.let { return it }

        val sorted = availableStrikes.filter { it > 0.0 }.distinct().sorted()
        if (sorted.size >= 2) {
            val diffs = mutableListOf<Double>()
            for (i in 1 until sorted.size) {
                val d = sorted[i] - sorted[i - 1]
                if (d >= 0.5) diffs += d
            }
            if (diffs.isNotEmpty()) {
                // Find most common small step near the anchor if available
                val anchor = anchorPrice ?: sorted[sorted.size / 2]
                val nearbyIdx = sorted.indexOfFirst { it >= anchor }.coerceIn(0, sorted.lastIndex)
                val localDiffs = mutableListOf<Double>()
                if (nearbyIdx > 0) localDiffs += (sorted[nearbyIdx] - sorted[nearbyIdx - 1])
                if (nearbyIdx + 1 < sorted.size) localDiffs += (sorted[nearbyIdx + 1] - sorted[nearbyIdx])
                val picked = localDiffs.filter { it >= 0.5 }.minOrNull() ?: diffs.min()
                if (picked >= 0.5) return DefaultRulesEngine.roundValue(picked, 2)
            }
        }

        val ref = anchorPrice ?: 1000.0
        return when {
            ref >= 5000.0 -> 100.0
            ref >= 1500.0 -> 50.0
            ref >= 500.0 -> 10.0
            ref >= 100.0 -> 5.0
            else -> 2.5
        }
    }

    fun roundToNearestStrike(
        price: Double,
        step: Double,
        availableStrikes: List<Double> = emptyList()
    ): Double {
        val cleanAvailable = availableStrikes.filter { it > 0.0 }.distinct().sorted()
        if (cleanAvailable.isNotEmpty()) {
            return cleanAvailable.minBy { abs(it - price) }
        }
        val safeStep = if (step > 0.0) step else 50.0
        return DefaultRulesEngine.roundValue((price / safeStep).roundToLong() * safeStep, 2)
    }

    /**
     * Generates the 6 default buckets relative to ATM:
     * - CE: ITM-1/2/3 step BELOW ATM (`-1, -2, -3`), OTM-1/2/3 step ABOVE ATM (`+1, +2, +3`)
     * - PE: ITM-1/2/3 step ABOVE ATM (`+1, +2, +3`), OTM-1/2/3 step BELOW ATM (`-1, -2, -3`)
     */
    fun generateDefault6BucketLadder(
        optionType: String?,
        spotOrAnchorPrice: Double,
        strikeStep: Double,
        availableStrikes: List<Double> = emptyList(),
        manualOverrides: Map<String, Double> = emptyMap()
    ): List<BucketStrikeSlot> {
        val cleanOpt = (optionType ?: "CE").trim().uppercase(Locale.US)
        val isPut = cleanOpt == "PE"
        val safeStep = if (strikeStep > 0.0) strikeStep else 50.0
        val cleanAvailable = availableStrikes.filter { it > 0.0 }.distinct().sorted()
        val atm = roundToNearestStrike(spotOrAnchorPrice, safeStep, cleanAvailable)

        fun pickStrike(target: Double): Double {
            if (target <= 0.0) return cleanAvailable.firstOrNull() ?: safeStep
            if (cleanAvailable.isNotEmpty()) {
                return cleanAvailable.minBy { abs(it - target) }
            }
            return DefaultRulesEngine.roundValue(target, 2)
        }

        val itmSign = if (isPut) 1.0 else -1.0
        val otmSign = if (isPut) -1.0 else 1.0

        val bucketTargets = listOf(
            StrikeBucket.ITM_3 to pickStrike(atm + itmSign * 3.0 * safeStep),
            StrikeBucket.ITM_2 to pickStrike(atm + itmSign * 2.0 * safeStep),
            StrikeBucket.ITM_1 to pickStrike(atm + itmSign * 1.0 * safeStep),
            StrikeBucket.OTM_1 to pickStrike(atm + otmSign * 1.0 * safeStep),
            StrikeBucket.OTM_2 to pickStrike(atm + otmSign * 2.0 * safeStep),
            StrikeBucket.OTM_3 to pickStrike(atm + otmSign * 3.0 * safeStep)
        )

        return bucketTargets.map { (bucket, defStrike) ->
            val overridden = manualOverrides[bucket.code]
                ?: manualOverrides[bucket.name]
            val selected = if (overridden != null && overridden > 0.0) overridden else defStrike
            BucketStrikeSlot(
                bucket = bucket,
                defaultStrike = defStrike,
                selectedStrike = selected,
                isOverridden = overridden != null && abs(overridden - defStrike) > 1e-6
            )
        }
    }

    /**
     * Simulates taking the trade at the exact same entry timestamp across a selected strike using
     * its 1m candles and resolved lot size. Never alters the primary signal's stored trade result.
     */
    fun simulateStrikeAtTimestamp(
        bucket: StrikeBucket,
        strikePrice: Double,
        defaultStrikePrice: Double,
        isOverridden: Boolean,
        direction: String?,
        entryTimestampIso: String,
        candles: List<Candle>,
        lotSize: Double,
        lotSizeSource: String,
        contractSymbol: String? = null,
        instrumentToken: String? = null,
        provider: String? = null,
        isExpiredWithoutCache: Boolean = false,
        expiredNotice: String? = null
    ): MultiStrikeComparisonRow {
        val safeLotSize = if (lotSize > 0.0) lotSize else 1.0
        val entryInstant = TimeUtils.parseUtcInstant(entryTimestampIso)
        if (candles.isEmpty()) {
            val status = when {
                isExpiredWithoutCache -> "expired_no_cache"
                instrumentToken.isNullOrBlank() -> "contract_not_found"
                else -> "no_candles"
            }
            return MultiStrikeComparisonRow(
                bucketCode = bucket.code,
                bucketLabel = bucket.label,
                bucketGroup = bucket.group,
                strikePrice = strikePrice,
                defaultStrikePrice = defaultStrikePrice,
                isOverridden = isOverridden,
                contractSymbol = contractSymbol,
                instrumentToken = instrumentToken,
                provider = provider,
                lotSize = safeLotSize,
                lotSizeSource = lotSizeSource,
                entryTimestamp = entryTimestampIso,
                candleCount = 0,
                status = status,
                note = expiredNotice ?: if (instrumentToken.isNullOrBlank()) {
                    "Contract unavailable on connected provider"
                } else {
                    "No 1m candles available at signal timestamp"
                }
            )
        }

        val sortedWithTime = candles.mapNotNull { c ->
            TimeUtils.parseUtcInstant(c.candleTimestamp)?.let { ts -> ts to c }
        }.sortedBy { it.first }

        if (sortedWithTime.isEmpty()) {
            return MultiStrikeComparisonRow(
                bucketCode = bucket.code,
                bucketLabel = bucket.label,
                bucketGroup = bucket.group,
                strikePrice = strikePrice,
                defaultStrikePrice = defaultStrikePrice,
                isOverridden = isOverridden,
                contractSymbol = contractSymbol,
                instrumentToken = instrumentToken,
                provider = provider,
                lotSize = safeLotSize,
                lotSizeSource = lotSizeSource,
                entryTimestamp = entryTimestampIso,
                candleCount = 0,
                status = "no_candles",
                note = "No parseable timestamps in strike candles"
            )
        }

        val entryMinute = entryInstant?.truncatedTo(ChronoUnit.MINUTES)
        val afterEntry = if (entryMinute != null) {
            sortedWithTime.filter { !it.first.isBefore(entryMinute) }
        } else {
            sortedWithTime
        }
        val window = afterEntry.ifEmpty { sortedWithTime.takeLast(1) }
        val (matchedInstant, firstCandle) = window.first()
        val entryPremium = if (firstCandle.open > 0.0) firstCandle.open else firstCandle.close
        val lastCandle = window.last().second
        val isSell = (direction ?: "BUY").trim().uppercase(Locale.US) == "SELL"

        var maxFav = 0.0
        var minAdv = 0.0
        for ((_, c) in window) {
            val fav = if (isSell) entryPremium - c.low else c.high - entryPremium
            val adv = if (isSell) entryPremium - c.high else c.low - entryPremium
            if (fav > maxFav) maxFav = fav
            if (adv < minAdv) minAdv = adv
        }

        val simPnlPts = if (isSell) entryPremium - lastCandle.close else lastCandle.close - entryPremium
        val simPnlAmount = simPnlPts * safeLotSize
        val lotCapital = entryPremium * safeLotSize
        val mfePct = if (entryPremium > 0.0) (maxFav / entryPremium) * 100.0 else null
        val maePct = if (entryPremium > 0.0) (minAdv / entryPremium) * 100.0 else null
        val retPct = if (entryPremium > 0.0) (simPnlPts / entryPremium) * 100.0 else null

        val matchGapMinutes = if (entryMinute != null) {
            ChronoUnit.MINUTES.between(entryMinute, matchedInstant)
        } else 0L
        val statusNote = buildList {
            if (afterEntry.isEmpty()) add("No candle at/after signal timestamp; using nearest prior bar")
            else if (matchGapMinutes > 5L) add("First bar +${matchGapMinutes}m after signal timestamp")
            if (!expiredNotice.isNullOrBlank()) add(expiredNotice)
        }.joinToString("; ").ifBlank { null }

        return MultiStrikeComparisonRow(
            bucketCode = bucket.code,
            bucketLabel = bucket.label,
            bucketGroup = bucket.group,
            strikePrice = strikePrice,
            defaultStrikePrice = defaultStrikePrice,
            isOverridden = isOverridden,
            contractSymbol = contractSymbol,
            instrumentToken = instrumentToken,
            provider = provider,
            lotSize = safeLotSize,
            lotSizeSource = lotSizeSource,
            entryTimestamp = matchedInstant.toString(),
            entryPremium = DefaultRulesEngine.roundValue(entryPremium, 2),
            estimatedLotCapital = DefaultRulesEngine.roundValue(lotCapital, 2),
            lastPrice = DefaultRulesEngine.roundValue(lastCandle.close, 2),
            mfePoints = DefaultRulesEngine.roundValue(maxFav, 2),
            mfePct = mfePct?.let { DefaultRulesEngine.roundValue(it, 2) },
            maePoints = DefaultRulesEngine.roundValue(minAdv, 2),
            maePct = maePct?.let { DefaultRulesEngine.roundValue(it, 2) },
            simulatedPnlPoints = DefaultRulesEngine.roundValue(simPnlPts, 2),
            simulatedPnlAmount = DefaultRulesEngine.roundValue(simPnlAmount, 2),
            simulatedReturnPct = retPct?.let { DefaultRulesEngine.roundValue(it, 2) },
            candleCount = window.size,
            status = "ok",
            note = statusNote
        )
    }
}
