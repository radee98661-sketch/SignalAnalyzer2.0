package com.example.domain.verification

import com.example.domain.model.Candle
import com.example.domain.model.LegResult
import com.example.domain.model.NearEntryInfo
import com.example.domain.model.TradeEvent
import com.example.domain.model.VerificationResult
import com.example.domain.model.VerificationTimeline
import com.example.domain.parser.DefaultRulesEngine
import java.util.Locale
import kotlin.math.abs

data class VerifiableSignal(
    val direction: String?,
    val entryPrice: Double?,
    val additionalEntries: List<Double> = emptyList(),
    val stopLoss: Double? = null,
    val targets: List<Double> = emptyList(),
    val entryMode: String = "limit",
    val entryStartTimesIso: List<String?> = emptyList()
)

object VerificationEngine {

    private fun touched(candle: Candle, price: Double, tolerance: Double): Boolean {
        val low = candle.low - tolerance
        val high = candle.high + tolerance
        return price in low..high
    }

    private data class SingleLegEvaluation(
        val legResult: LegResult,
        val events: List<TradeEvent>
    )

    private fun evaluateSingleLeg(
        legNum: Int,
        totalLegs: Int,
        entryVal: Double,
        direction: String,
        stopLoss: Double?,
        targets: List<Double>,
        candles: List<Candle>,
        tolerance: Double,
        forceMarketOpen: Boolean,
        entryStartIso: String? = null,
        entryCutoffIso: String? = null
    ): SingleLegEvaluation {
        var entryIdx: Int? = null
        var entryTs: String? = null

        if (forceMarketOpen && candles.isNotEmpty()) {
            val firstEligibleIdx = if (entryStartIso != null) {
                candles.indexOfFirst { it.candleTimestamp >= entryStartIso }
            } else {
                0
            }
            if (firstEligibleIdx >= 0 && (entryCutoffIso == null || candles[firstEligibleIdx].candleTimestamp <= entryCutoffIso)) {
                entryIdx = firstEligibleIdx
                entryTs = candles[firstEligibleIdx].candleTimestamp
            }
        } else {
            for (idx in candles.indices) {
                val ts = candles[idx].candleTimestamp
                if (entryStartIso != null && ts < entryStartIso) {
                    continue
                }
                if (entryCutoffIso != null && ts > entryCutoffIso) {
                    break
                }
                if (touched(candles[idx], entryVal, tolerance)) {
                    entryIdx = idx
                    entryTs = ts
                    break
                }
            }
        }

        if (entryIdx == null || entryTs == null) {
            return SingleLegEvaluation(
                legResult = LegResult(
                    leg = legNum,
                    entryPrice = entryVal,
                    entered = false,
                    entryHitAt = null,
                    outcome = "pending",
                    exitPrice = null,
                    exitTime = null,
                    pointsPnl = 0.0,
                    targetsHit = emptyList()
                ),
                events = emptyList()
            )
        }

        val legTag = if (totalLegs > 1) " (Entry $legNum)" else ""
        val entryLabel = if (forceMarketOpen) {
            if (totalLegs > 1) "Market Entry $legNum" else "Market Entry"
        } else {
            if (totalLegs > 1) "Entry $legNum Hit" else "Entry Hit"
        }

        val events = mutableListOf(
            TradeEvent(
                type = "entry_hit",
                label = entryLabel,
                price = entryVal,
                candleTime = entryTs,
                leg = legNum
            )
        )

        val hitTpIndices = linkedSetOf<Int>()
        var highestTpPrice: Double? = null
        var highestTpTime: String? = null
        var slHitTime: String? = null
        var slAfterTpTime: String? = null
        var ambiguousTime: String? = null

        for (idx in entryIdx until candles.size) {
            val c = candles[idx]
            val ts = c.candleTimestamp

            val slTouched = stopLoss != null && touched(c, stopLoss, tolerance)
            val newlyHitTps = targets.mapIndexedNotNull { tIdx, tVal ->
                if (tIdx !in hitTpIndices && touched(c, tVal, tolerance)) tIdx to tVal else null
            }

            if (slTouched && newlyHitTps.isNotEmpty() && hitTpIndices.isEmpty()) {
                ambiguousTime = ts
                events += TradeEvent(
                    type = "ambiguous",
                    label = "Ambiguous TP & SL$legTag",
                    price = stopLoss!!,
                    candleTime = ts,
                    leg = legNum
                )
                break
            }

            if (slTouched && hitTpIndices.isNotEmpty()) {
                // Already profitable (at least TP1 hit); original SL touched -> close monitoring while keeping profitable trade classification
                val highestHitNum = hitTpIndices.max() + 1
                slAfterTpTime = ts
                events += TradeEvent(
                    type = "sl_after_tp",
                    label = "SL Hit after TP$highestHitNum$legTag",
                    price = stopLoss!!,
                    candleTime = ts,
                    leg = legNum
                )
                break
            }

            for ((tIdx, tVal) in newlyHitTps) {
                hitTpIndices.add(tIdx)
                highestTpPrice = tVal
                highestTpTime = ts
                events += TradeEvent(
                    type = "tp_hit",
                    label = "TP${tIdx + 1} Hit$legTag",
                    price = tVal,
                    candleTime = ts,
                    leg = legNum
                )
            }

            if (slTouched && hitTpIndices.isEmpty()) {
                slHitTime = ts
                events += TradeEvent(
                    type = "sl_hit",
                    label = "SL Hit$legTag",
                    price = stopLoss!!,
                    candleTime = ts,
                    leg = legNum
                )
                break
            }

            if (targets.isNotEmpty() && hitTpIndices.size == targets.size) {
                break
            }
        }

        val outcome: String
        val exitPrice: Double?
        val exitTime: String?
        val pointsPnl: Double

        when {
            ambiguousTime != null -> {
                outcome = "ambiguous"
                exitPrice = null
                exitTime = ambiguousTime
                pointsPnl = 0.0
            }
            hitTpIndices.isNotEmpty() -> {
                outcome = "target_hit"
                exitPrice = highestTpPrice
                exitTime = highestTpTime
                val ep = exitPrice!!
                pointsPnl = if (direction == "BUY") {
                    DefaultRulesEngine.roundValue(ep - entryVal, 6)
                } else {
                    DefaultRulesEngine.roundValue(entryVal - ep, 6)
                }
            }
            slHitTime != null -> {
                outcome = "stop_loss_hit"
                exitPrice = stopLoss!!
                exitTime = slHitTime
                pointsPnl = if (direction == "BUY") {
                    DefaultRulesEngine.roundValue(exitPrice - entryVal, 6)
                } else {
                    DefaultRulesEngine.roundValue(entryVal - exitPrice, 6)
                }
            }
            else -> {
                outcome = "entry_hit"
                exitPrice = null
                exitTime = null
                pointsPnl = 0.0
            }
        }

        return SingleLegEvaluation(
            legResult = LegResult(
                leg = legNum,
                entryPrice = entryVal,
                entered = true,
                entryHitAt = entryTs,
                outcome = outcome,
                exitPrice = exitPrice,
                exitTime = exitTime,
                pointsPnl = pointsPnl,
                targetsHit = hitTpIndices.map { it + 1 }.sorted(),
                closedBySlAfterTp = slAfterTpTime != null,
                slHitAfterTpAt = slAfterTpTime
            ),
            events = events
        )
    }

    fun verifyDetailed(
        signal: VerifiableSignal,
        candles: List<Candle>,
        tolerance: Double = 0.0,
        entryCutoffIso: String? = null
    ): VerificationResult {
        val direction = (signal.direction ?: "").trim().uppercase(Locale.US)
        val entryMode = signal.entryMode.trim().lowercase(Locale.US).ifEmpty { "limit" }
        val stopLoss = signal.stopLoss
        val targets = signal.targets
        val tol = tolerance

        val entries = mutableListOf<Double>()
        signal.entryPrice?.let { entries += it }
        for (extra in signal.additionalEntries) {
            if (extra !in entries) entries += extra
        }

        val emptyTimeline = VerificationTimeline(
            entryHitAt = null,
            firstTargetHitAt = null,
            stopLossHitAt = null,
            allTargetsHit = false,
            events = emptyList(),
            legs = emptyList(),
            closedBySlAfterTp = false,
            maxTpHit = 0
        )

        if (direction !in setOf("BUY", "SELL")) {
            return VerificationResult("pending", "Missing valid direction.", null, emptyTimeline)
        }
        if (entries.isEmpty() && entryMode != "market_now") {
            return VerificationResult("pending", "Missing valid entry price or direction.", null, emptyTimeline)
        }
        if (candles.isEmpty()) {
            return VerificationResult("awaiting_market_data", "Awaiting market data.", null, emptyTimeline)
        }
        if (entries.isEmpty() && entryMode == "market_now") {
            if (entryCutoffIso == null || candles[0].candleTimestamp <= entryCutoffIso) {
                entries += candles[0].open
            } else {
                return VerificationResult(
                    status = "pending",
                    detail = "No market candle arrived within entry validity window.",
                    decisionTime = null,
                    timeline = emptyTimeline
                )
            }
        }

        val legs = mutableListOf<LegResult>()
        val allEvents = mutableListOf<TradeEvent>()
        entries.forEachIndexed { idx, entryVal ->
            val legStartIso = signal.entryStartTimesIso.getOrNull(idx)
            val eval = evaluateSingleLeg(
                legNum = idx + 1,
                totalLegs = entries.size,
                entryVal = entryVal,
                direction = direction,
                stopLoss = stopLoss,
                targets = targets,
                candles = candles,
                tolerance = tol,
                forceMarketOpen = (entryMode == "market_now" && idx == 0),
                entryStartIso = legStartIso,
                entryCutoffIso = entryCutoffIso
            )
            allEvents.addAll(eval.events)
            legs.add(eval.legResult)
        }

        allEvents.sortBy { it.candleTime }

        val enteredLegs = legs.filter { it.entered }
        if (enteredLegs.isEmpty()) {
            val nearEntry = evaluateNearEntryMissedOutcome(
                entries = entries,
                entryStartTimesIso = signal.entryStartTimesIso,
                direction = direction,
                stopLoss = stopLoss,
                targets = targets,
                candles = candles,
                tolerance = tol,
                entryCutoffIso = entryCutoffIso
            )
            return VerificationResult(
                status = "pending",
                detail = "Candles checked; entry price not touched yet.",
                decisionTime = null,
                timeline = emptyTimeline.copy(legs = legs, nearEntry = nearEntry)
            )
        }

        val entryHitAt = enteredLegs.mapNotNull { it.entryHitAt }.minOrNull()
        val tpTimes = allEvents.filter { it.type == "tp_hit" }.map { it.candleTime }
        val slTimes = allEvents.filter { it.type == "sl_hit" || it.type == "sl_after_tp" }.map { it.candleTime }
        val ambTimes = allEvents.filter { it.type == "ambiguous" }.map { it.candleTime }

        val firstTargetHitAt = tpTimes.minOrNull()
        val stopLossHitAt = slTimes.minOrNull()
        val maxTpHit = enteredLegs.flatMap { it.targetsHit }.maxOrNull() ?: 0
        val allTargetsHit = targets.isNotEmpty() && enteredLegs.all { it.targetsHit.size == targets.size }
        val closedBySlAfterTp = enteredLegs.any { it.closedBySlAfterTp } &&
            enteredLegs.all { it.closedBySlAfterTp || it.outcome == "stop_loss_hit" || it.outcome == "ambiguous" || (targets.isNotEmpty() && it.targetsHit.size == targets.size) }

        val status: String
        val decisionTime: String?
        when {
            firstTargetHitAt != null -> {
                status = "target_hit"
                decisionTime = firstTargetHitAt
            }
            enteredLegs.any { it.outcome == "ambiguous" } -> {
                status = "ambiguous"
                decisionTime = ambTimes.firstOrNull() ?: entryHitAt
            }
            enteredLegs.all { it.outcome == "stop_loss_hit" } -> {
                status = "stop_loss_hit"
                decisionTime = stopLossHitAt
            }
            else -> {
                status = "entry_hit"
                decisionTime = entryHitAt
            }
        }

        val legSummaries = enteredLegs.map { lg ->
            val epStr = DefaultRulesEngine.formatG(lg.entryPrice)
            val pnlStr = formatSignedG(lg.pointsPnl)
            when (lg.outcome) {
                "target_hit" -> if (lg.closedBySlAfterTp) {
                    "Entry ${lg.leg} ($epStr) -> TP${lg.targetsHit.max()} then SL Closed ($pnlStr pts)"
                } else {
                    "Entry ${lg.leg} ($epStr) -> TP${lg.targetsHit.max()} ($pnlStr pts)"
                }
                "stop_loss_hit" -> "Entry ${lg.leg} ($epStr) -> SL ($pnlStr pts)"
                "ambiguous" -> "Entry ${lg.leg} ($epStr) -> Ambiguous"
                else -> "Entry ${lg.leg} ($epStr) -> Open"
            }
        }

        val detail = "${enteredLegs.size}/${entries.size} entries triggered: ${legSummaries.joinToString("; ")}."

        return VerificationResult(
            status = status,
            detail = detail,
            decisionTime = decisionTime,
            timeline = VerificationTimeline(
                entryHitAt = entryHitAt,
                firstTargetHitAt = firstTargetHitAt,
                stopLossHitAt = stopLossHitAt,
                allTargetsHit = allTargetsHit,
                events = allEvents,
                legs = legs,
                closedBySlAfterTp = closedBySlAfterTp,
                maxTpHit = maxTpHit
            )
        )
    }

    /**
     * Scans the `[entryStart, entryCutoff]` window when no entry was filled:
     * 1. Finds the candle that came closest to entry using direction-aware extremum
     *    (`candle.low` when BUY stays above entry; `candle.high` when SELL stays below entry;
     *    otherwise closer of `low`/`high`).
     * 2. Scans all candles in the window to see whether any TP or SL was touched despite no fill.
     * 3. If both TP and SL touched in the window, classifies by whichever touched first chronologically.
     */
    fun evaluateNearEntryMissedOutcome(
        entries: List<Double>,
        entryStartTimesIso: List<String?>,
        direction: String,
        stopLoss: Double?,
        targets: List<Double>,
        candles: List<Candle>,
        tolerance: Double,
        entryCutoffIso: String?
    ): NearEntryInfo? {
        if (entries.isEmpty() || candles.isEmpty()) return null
        val globalStartIso = entryStartTimesIso.filterNotNull().minOrNull()
        val windowCandles = candles.filter { c ->
            (globalStartIso == null || c.candleTimestamp >= globalStartIso) &&
                (entryCutoffIso == null || c.candleTimestamp <= entryCutoffIso)
        }
        if (windowCandles.isEmpty()) return null

        var bestPrice: Double? = null
        var bestTime: String? = null
        var bestGap: Double? = null
        var bestTargetEntry = entries.first()

        entries.forEachIndexed { idx, entryVal ->
            val legStart = entryStartTimesIso.getOrNull(idx) ?: globalStartIso
            for (c in windowCandles) {
                if (legStart != null && c.candleTimestamp < legStart) continue
                val candidate = when {
                    direction == "BUY" && c.low > entryVal -> c.low
                    direction == "SELL" && c.high < entryVal -> c.high
                    else -> {
                        val dLow = abs(c.low - entryVal)
                        val dHigh = abs(c.high - entryVal)
                        if (dLow <= dHigh) c.low else c.high
                    }
                }
                val gap = DefaultRulesEngine.roundValue(abs(candidate - entryVal), 6)
                if (bestGap == null || gap < bestGap) {
                    bestGap = gap
                    bestPrice = candidate
                    bestTime = c.candleTimestamp
                    bestTargetEntry = entryVal
                }
            }
        }
        if (bestPrice == null || bestTime == null || bestGap == null) return null

        val hitTpIndices = linkedSetOf<Int>()
        var firstTpTime: String? = null
        var firstSlTime: String? = null

        for (c in windowCandles) {
            val ts = c.candleTimestamp
            if (stopLoss != null && firstSlTime == null && touched(c, stopLoss, tolerance)) {
                firstSlTime = ts
            }
            targets.forEachIndexed { tIdx, tVal ->
                if (tIdx !in hitTpIndices && touched(c, tVal, tolerance)) {
                    hitTpIndices.add(tIdx)
                    if (firstTpTime == null) firstTpTime = ts
                }
            }
        }

        val maxTp = hitTpIndices.map { it + 1 }.maxOrNull() ?: 0
        val slTouched = firstSlTime != null
        val (missedOutcome, firstOutcomeTime) = when {
            maxTp > 0 && slTouched -> {
                if (firstTpTime!! < firstSlTime!!) {
                    "missed_entry_tp" to firstTpTime
                } else {
                    "missed_entry_sl" to firstSlTime
                }
            }
            maxTp > 0 -> "missed_entry_tp" to firstTpTime
            slTouched -> "missed_entry_sl" to firstSlTime
            else -> "none" to null
        }

        return NearEntryInfo(
            closestPrice = bestPrice,
            closestTime = bestTime,
            gap = bestGap,
            targetEntry = bestTargetEntry,
            missedOutcome = missedOutcome,
            maxTpTouched = maxTp,
            slTouched = slTouched,
            firstOutcomeTime = firstOutcomeTime
        )
    }

    /**
     * Builds informational timeline/chart events when finalizing a missed-entry TP/SL outcome.
     * Never used for P&L or leg entry tracking.
     */
    fun buildNearEntryEvents(
        near: NearEntryInfo,
        targets: List<Double>,
        stopLoss: Double?,
        candles: List<Candle>,
        tolerance: Double,
        entryStartIso: String?,
        entryCutoffIso: String?
    ): List<TradeEvent> {
        val out = mutableListOf<TradeEvent>()
        out += TradeEvent(
            type = "near_entry",
            label = "Closest to Entry (${DefaultRulesEngine.formatG(near.closestPrice)}, Δ${DefaultRulesEngine.formatG(near.gap)})",
            price = near.closestPrice,
            candleTime = near.closestTime,
            leg = 1
        )
        val hitTpIndices = linkedSetOf<Int>()
        var slRecorded = false
        for (c in candles) {
            val ts = c.candleTimestamp
            if (entryStartIso != null && ts < entryStartIso) continue
            if (entryCutoffIso != null && ts > entryCutoffIso) break
            targets.forEachIndexed { tIdx, tVal ->
                if (tIdx !in hitTpIndices && touched(c, tVal, tolerance)) {
                    hitTpIndices.add(tIdx)
                    out += TradeEvent(
                        type = "missed_tp_hit",
                        label = "Missed TP${tIdx + 1} (No Entry)",
                        price = tVal,
                        candleTime = ts,
                        leg = 1
                    )
                }
            }
            if (!slRecorded && stopLoss != null && touched(c, stopLoss, tolerance)) {
                slRecorded = true
                out += TradeEvent(
                    type = "missed_sl_hit",
                    label = "Missed SL (No Entry)",
                    price = stopLoss,
                    candleTime = ts,
                    leg = 1
                )
            }
        }
        out.sortBy { it.candleTime }
        return out
    }

    /** Compatibility wrapper matching legacy test_app.py imports (`verify`). */
    fun verify(signal: VerifiableSignal, candles: List<Candle>, tolerance: Double = 0.0): Triple<String, String, String?> {
        val res = verifyDetailed(signal, candles, tolerance)
        return Triple(res.status, res.detail, res.decisionTime)
    }

    private fun formatSignedG(value: Double): String {
        val g = DefaultRulesEngine.formatG(value)
        return if (value >= 0.0 && !g.startsWith("+") && !g.startsWith("-")) "+$g" else g
    }
}
