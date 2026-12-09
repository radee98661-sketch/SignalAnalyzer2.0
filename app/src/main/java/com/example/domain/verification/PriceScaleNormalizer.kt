package com.example.domain.verification

import com.example.domain.model.Candle
import com.example.domain.parser.DefaultRulesEngine
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt

data class PriceScaleOutcome(
    val applied: Boolean,
    val scaleFactor: Double = 1.0,
    val scaleExponent: Int = 0,
    val referenceCandlePrice: Double = 0.0,
    val scaledEntryPrice: Double? = null,
    val scaledAdditionalEntries: List<Double> = emptyList(),
    val scaledStopLoss: Double? = null,
    val scaledTargets: List<Double> = emptyList(),
    val scaledReferenceEntryPrice: Double? = null,
    val rawLevelsJson: String? = null,
    val note: String? = null
)

object PriceScaleNormalizer {

    private const val MIN_EXPONENT = -8
    private const val MAX_EXPONENT = 6
    private const val ALIGNED_RATIO_LOW = 0.25
    private const val ALIGNED_RATIO_HIGH = 4.0
    private const val POST_SCALE_MATCH_LOW = 0.55
    private const val POST_SCALE_MATCH_HIGH = 1.85
    private val SCALE_NOTE_RE = Regex("\\s*\\|\\s*Decimal scale adjusted[^|.]*\\.?", RegexOption.IGNORE_CASE)

    fun normalizeIfDecimalOmitted(
        entryPrice: Double?,
        additionalEntries: List<Double>,
        stopLoss: Double?,
        targets: List<Double>,
        referenceEntryPrice: Double? = null,
        candles: List<Candle>,
        signalStartIso: String,
        parsingStatus: String,
        entryMode: String,
        existingScaleFactor: Double? = null,
        existingRawLevelsJson: String? = null
    ): PriceScaleOutcome {
        val noOp = PriceScaleOutcome(
            applied = false,
            scaledEntryPrice = entryPrice,
            scaledAdditionalEntries = additionalEntries,
            scaledStopLoss = stopLoss,
            scaledTargets = targets,
            scaledReferenceEntryPrice = referenceEntryPrice
        )
        if (candles.isEmpty()) return noOp
        if (entryMode.equals("market_now", ignoreCase = true)) return noOp
        if (parsingStatus.equals("manually_corrected", ignoreCase = true)) return noOp
        if (existingScaleFactor != null || !existingRawLevelsJson.isNullOrBlank()) return noOp

        val positiveEntries = (listOfNotNull(entryPrice) + additionalEntries).filter { it > 0.0 }
        val allPositive = (positiveEntries + listOfNotNull(stopLoss) + targets).filter { it > 0.0 }
        if (positiveEntries.isEmpty() || allPositive.isEmpty()) return noOp

        // Only normalize when parsed prices omit fractional decimals (whole numbers).
        val allLackDecimals = allPositive.all { abs(it - round(it)) < 1e-9 }
        if (!allLackDecimals) return noOp

        val windowCandles = candles.filter { it.candleTimestamp >= signalStartIso }.ifEmpty { candles }
        val earlyCloses = windowCandles.take(15).mapNotNull { c ->
            val p = when {
                c.close > 0.0 -> c.close
                c.open > 0.0 -> c.open
                else -> 0.0
            }
            p.takeIf { it > 0.0 }
        }.sorted()
        if (earlyCloses.isEmpty()) return noOp
        val refCandlePrice = earlyCloses[earlyCloses.size / 2]
        if (refCandlePrice <= 0.0) return noOp

        val refParsed = positiveEntries.average()
        val ratio = refCandlePrice / refParsed
        if (ratio in ALIGNED_RATIO_LOW..ALIGNED_RATIO_HIGH) return noOp

        val exponent = log10(ratio).roundToInt()
        if (exponent == 0 || exponent !in MIN_EXPONENT..MAX_EXPONENT) return noOp

        val scaledRef = scaleDecimalExact(refParsed, exponent)
        if (scaledRef <= 0.0) return noOp
        val postRatio = scaledRef / refCandlePrice
        if (postRatio !in POST_SCALE_MATCH_LOW..POST_SCALE_MATCH_HIGH) return noOp

        val factor = 10.0.pow(exponent)
        val scaledEntry = entryPrice?.let { if (it > 0.0) scaleDecimalExact(it, exponent) else it }
        val scaledAdditional = additionalEntries.map { if (it > 0.0) scaleDecimalExact(it, exponent) else it }
        val scaledSl = stopLoss?.let { if (it > 0.0) scaleDecimalExact(it, exponent) else it }
        val scaledTargets = targets.map { if (it > 0.0) scaleDecimalExact(it, exponent) else it }
        val scaledRefEntry = referenceEntryPrice?.let {
            if (it > 0.0 && abs(it - round(it)) < 1e-9) scaleDecimalExact(it, exponent) else it
        }

        val rawJson = JSONObject().apply {
            put("entry_price", entryPrice ?: JSONObject.NULL)
            put("additional_entries", JSONArray(additionalEntries))
            put("stop_loss", stopLoss ?: JSONObject.NULL)
            put("targets", JSONArray(targets))
            put("reference_entry_price", referenceEntryPrice ?: JSONObject.NULL)
            put("scale_factor", factor)
            put("scale_exponent", exponent)
            put("reference_candle_price", refCandlePrice)
        }.toString()

        val rawEntryLabel = positiveEntries.joinToString("/") { DefaultRulesEngine.formatG(it) }
        val scaledEntryLabel = (listOfNotNull(scaledEntry) + scaledAdditional)
            .filter { it > 0.0 }
            .joinToString("/") { DefaultRulesEngine.formatG(it) }
        val factorLabel = formatScaleBadgeLabel(exponent)
        val note = "Decimal scale adjusted ($factorLabel vs candle ~${DefaultRulesEngine.formatG(refCandlePrice)}): Raw E $rawEntryLabel -> Scaled E $scaledEntryLabel."

        return PriceScaleOutcome(
            applied = true,
            scaleFactor = factor,
            scaleExponent = exponent,
            referenceCandlePrice = refCandlePrice,
            scaledEntryPrice = scaledEntry,
            scaledAdditionalEntries = scaledAdditional,
            scaledStopLoss = scaledSl,
            scaledTargets = scaledTargets,
            scaledReferenceEntryPrice = scaledRefEntry,
            rawLevelsJson = rawJson,
            note = note
        )
    }

    fun scaleDecimalExact(value: Double, exponent: Int): Double {
        if (value == 0.0 || exponent == 0) return value
        return BigDecimal.valueOf(value)
            .movePointRight(exponent)
            .stripTrailingZeros()
            .toDouble()
    }

    fun formatScaleBadgeLabel(exponent: Int): String {
        val nf = NumberFormat.getIntegerInstance(Locale.US)
        return when {
            exponent < 0 -> "÷${nf.format(10.0.pow(-exponent).toLong())}"
            exponent > 0 -> "×${nf.format(10.0.pow(exponent).toLong())}"
            else -> "×1"
        }
    }

    fun appendScaleNote(existingExplanation: String?, scaleNote: String?): String {
        val cleaned = stripScaleNote(existingExplanation)
        if (scaleNote.isNullOrBlank()) return cleaned
        return if (cleaned.isBlank()) scaleNote else "${cleaned.trimEnd('.')} | $scaleNote"
    }

    fun stripScaleNote(existingExplanation: String?): String {
        if (existingExplanation.isNullOrBlank()) return ""
        return SCALE_NOTE_RE.replace(existingExplanation, "").trim()
    }
}
