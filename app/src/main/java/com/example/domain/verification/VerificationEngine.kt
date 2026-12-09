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
import kotlin.math.roundToInt

enum class BreakevenCycleState {
    OPEN,
    FLAT_WAITING_REENTRY,
    CLOSED
}

data class BreakevenConfig(
    val enabled: Boolean = false,
    val triggerMode: String = "tp1_ratio", // "tp1_ratio", "pct", "points"
    val thresholdPct: Double = 50.0,
    val thresholdPoints: Double = 0.0,
    val allowReentry: Boolean = true,
    val maxCycles: Int = 2,
    val strictManualBreakeven: Boolean = false,
    val minConfidenceScore: Int = 60
)

data class BreakevenConfidenceMetrics(
    val score: Int,
    val tier: String,
    val dwellBars: Int,
    val peakBufferPts: Double,
    val pullbackBars: Int
)

data class VerifiableSignal(
    val direction: String?,
    val entryPrice: Double?,
    val additionalEntries: List<Double> = emptyList(),
    val stopLoss: Double? = null,
    val targets: List<Double> = emptyList(),
    val entryMode: String = "limit",
    val entryStartTimesIso: List<String?> = emptyList(),
    val breakevenConfig: BreakevenConfig? = null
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

    private fun resolveBreakevenTriggerPrice(
        entryVal: Double,
        direction: String,
        targets: List<Double>,
        config: BreakevenConfig
    ): Double? {
        if (!config.enabled) return null
        val mode = config.triggerMode.trim().lowercase(Locale.US)
        val delta = when (mode) {
            "points" -> config.thresholdPoints.takeIf { it > 0.0 } ?: return null
            "pct" -> (entryVal * (config.thresholdPct / 100.0)).takeIf { it > 0.0 } ?: return null
            else -> {
                val tp1 = targets.firstOrNull() ?: return null
                val ratio = (config.thresholdPct / 100.0).coerceIn(0.05, 0.99)
                (abs(tp1 - entryVal) * ratio).takeIf { it > 0.0 } ?: return null
            }
        }
        return if (direction == "BUY") entryVal + delta else entryVal - delta
    }

    fun computeBreakevenConfidence(
        entryVal: Double,
        beTriggerPrice: Double,
        direction: String,
        dwellBars: Int,
        peakFavorablePrice: Double,
        armedIdx: Int,
        peakIdx: Int,
        exitIdx: Int
    ): BreakevenConfidenceMetrics {
        val holdBars = (exitIdx - armedIdx).coerceAtLeast(0)
        val dwellScore = when {
            holdBars == 0 -> 0
            dwellBars <= 1 && holdBars <= 1 -> 10
            dwellBars == 2 -> 20
            dwellBars == 3 -> 30
            dwellBars == 4 -> 37
            else -> 45
        }
        val triggerDelta = abs(beTriggerPrice - entryVal)
        val peakBufferPts = if (direction == "BUY") {
            (peakFavorablePrice - beTriggerPrice).coerceAtLeast(0.0)
        } else {
            (beTriggerPrice - peakFavorablePrice).coerceAtLeast(0.0)
        }
        val bufferRatio = if (triggerDelta > 1e-9) peakBufferPts / triggerDelta else 0.0
        val bufferScore = (bufferRatio * 37.5).roundToInt().coerceIn(0, 30)

        val pullbackBars = (exitIdx - peakIdx).coerceAtLeast(0)
        val pullbackScore = when {
            holdBars == 0 || pullbackBars == 0 -> 0
            pullbackBars == 1 -> 8
            pullbackBars == 2 -> 16
            pullbackBars == 3 -> 21
            else -> 25
        }
        val totalScore = (dwellScore + bufferScore + pullbackScore).coerceIn(0, 100)
        val tier = when {
            totalScore >= 75 -> "HIGH"
            totalScore >= 45 -> "MEDIUM"
            else -> "LOW"
        }
        return BreakevenConfidenceMetrics(
            score = totalScore,
            tier = tier,
            dwellBars = dwellBars.coerceAtLeast(1),
            peakBufferPts = DefaultRulesEngine.roundValue(peakBufferPts, 6),
            pullbackBars = pullbackBars
        )
    }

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
        entryCutoffIso: String? = null,
        breakevenConfig: BreakevenConfig = BreakevenConfig()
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

        val legTag = when {
            legNum == 0 -> " (Avg)"
            totalLegs > 1 -> " (Entry $legNum)"
            else -> ""
        }
        val entryLabel = when {
            legNum == 0 -> if (forceMarketOpen) "Market Avg Entry" else "Avg Entry Hit"
            forceMarketOpen -> if (totalLegs > 1) "Market Entry $legNum" else "Market Entry"
            else -> if (totalLegs > 1) "Entry $legNum Hit" else "Entry Hit"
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
        var flatCloseOutcome: String? = null
        var flatCloseTime: String? = null

        val beTriggerPrice = resolveBreakevenTriggerPrice(entryVal, direction, targets, breakevenConfig)
        var cycleState = BreakevenCycleState.OPEN
        var currentCycle = 1
        var breakevenArmed = false
        var beRejectedByStrict = false
        var armedIdx: Int? = null
        var peakIdx: Int? = null
        var beArmedAt: String? = null
        var beExitAt: String? = null
        var reentryAt: String? = null
        var dwellBars = 0
        var peakFavorablePrice = entryVal
        var breakevenCycles = 0
        var bestBeMetrics: BreakevenConfidenceMetrics? = null

        fun touchedFavorableBeyond(c: Candle, price: Double): Boolean =
            if (direction == "BUY") c.high >= price - tolerance else c.low <= price + tolerance

        fun breachedAgainstEntry(c: Candle): Boolean =
            if (direction == "BUY") c.low <= entryVal + tolerance else c.high >= entryVal - tolerance

        fun breachedStopLoss(c: Candle, sl: Double): Boolean =
            touched(c, sl, tolerance) || if (direction == "BUY") c.low <= sl + tolerance else c.high >= sl - tolerance

        for (idx in entryIdx until candles.size) {
            val c = candles[idx]
            val ts = c.candleTimestamp

            if (cycleState == BreakevenCycleState.CLOSED) break

            if (cycleState == BreakevenCycleState.FLAT_WAITING_REENTRY) {
                if (entryCutoffIso != null && ts > entryCutoffIso) {
                    flatCloseOutcome = "breakeven_closed"
                    flatCloseTime = beExitAt ?: ts
                    cycleState = BreakevenCycleState.CLOSED
                    events += TradeEvent(
                        type = "breakeven_closed",
                        label = "BE Flat Closed (Window Expired)$legTag",
                        price = entryVal,
                        candleTime = flatCloseTime,
                        leg = legNum
                    )
                    break
                }
                val flatTpTouched = targets.isNotEmpty() && (
                    touchedFavorableBeyond(c, targets.first()) || targets.any { touched(c, it, tolerance) }
                )
                val flatSlTouched = stopLoss != null && breachedStopLoss(c, stopLoss)
                if (flatTpTouched || flatSlTouched) {
                    // Price moved to TP or SL while flat: close cleanly without ghost TP wins or SL losses
                    flatCloseOutcome = if (flatTpTouched) "missed_reentry" else "breakeven_closed"
                    flatCloseTime = ts
                    cycleState = BreakevenCycleState.CLOSED
                    events += TradeEvent(
                        type = "breakeven_closed",
                        label = if (flatTpTouched) "Missed Re-entry (TP while flat)$legTag" else "BE Closed (SL while flat)$legTag",
                        price = if (flatTpTouched) targets.first() else stopLoss!!,
                        candleTime = ts,
                        leg = legNum
                    )
                    break
                }
                if (touched(c, entryVal, tolerance) && breakevenConfig.allowReentry && currentCycle < breakevenConfig.maxCycles) {
                    currentCycle += 1
                    cycleState = BreakevenCycleState.OPEN
                    breakevenArmed = false
                    reentryAt = ts
                    events += TradeEvent(
                        type = "reentry_hit",
                        label = "Cycle $currentCycle Re-Entry$legTag",
                        price = entryVal,
                        candleTime = ts,
                        leg = legNum
                    )
                }
                continue
            }

            // cycleState == OPEN
            val slTouched = stopLoss != null && if (currentCycle >= 2) breachedStopLoss(c, stopLoss) else touched(c, stopLoss, tolerance)
            val newlyHitTps = targets.mapIndexedNotNull { tIdx, tVal ->
                if (tIdx !in hitTpIndices && touched(c, tVal, tolerance)) tIdx to tVal else null
            }

            // Active Cycle 1 breakeven protection check (before TP1 is locked in)
            if (beTriggerPrice != null && currentCycle == 1 && hitTpIndices.isEmpty() && !beRejectedByStrict) {
                if (breakevenArmed && armedIdx != null && idx > armedIdx!!) {
                    val returnedToEntry = touched(c, entryVal, tolerance) || breachedAgainstEntry(c)
                    val tpCloserThanEntry = newlyHitTps.isNotEmpty() && targets.isNotEmpty() &&
                        abs(c.open - targets.first()) < abs(c.open - entryVal)
                    if (returnedToEntry && !tpCloserThanEntry) {
                        val metrics = computeBreakevenConfidence(
                            entryVal = entryVal,
                            beTriggerPrice = beTriggerPrice,
                            direction = direction,
                            dwellBars = dwellBars,
                            peakFavorablePrice = peakFavorablePrice,
                            armedIdx = armedIdx!!,
                            peakIdx = peakIdx ?: armedIdx!!,
                            exitIdx = idx
                        )
                        if (breakevenConfig.strictManualBreakeven && metrics.score < breakevenConfig.minConfidenceScore) {
                            // Low-confidence reversal cannot be manually executed in strict mode -> evaluate normally
                            beRejectedByStrict = true
                            breakevenArmed = false
                            bestBeMetrics = metrics
                            events += TradeEvent(
                                type = "breakeven_rejected",
                                label = "BE Skipped (${metrics.tier} ${metrics.score} < ${breakevenConfig.minConfidenceScore})$legTag",
                                price = entryVal,
                                candleTime = ts,
                                leg = legNum
                            )
                        } else {
                            breakevenCycles += 1
                            bestBeMetrics = metrics
                            beExitAt = ts
                            events += TradeEvent(
                                type = "breakeven_exit",
                                label = "Cycle 1 BE Exit (${metrics.tier} ${metrics.score})$legTag",
                                price = entryVal,
                                candleTime = ts,
                                leg = legNum
                            )
                            cycleState = if (breakevenConfig.allowReentry && currentCycle < breakevenConfig.maxCycles) {
                                BreakevenCycleState.FLAT_WAITING_REENTRY
                            } else {
                                flatCloseOutcome = "breakeven_closed"
                                flatCloseTime = ts
                                BreakevenCycleState.CLOSED
                            }
                            continue
                        }
                    } else if (newlyHitTps.isEmpty()) {
                        if (touchedFavorableBeyond(c, beTriggerPrice)) {
                            dwellBars += 1
                        }
                        if (direction == "BUY" && c.high > peakFavorablePrice) {
                            peakFavorablePrice = c.high
                            peakIdx = idx
                        } else if (direction == "SELL" && c.low < peakFavorablePrice) {
                            peakFavorablePrice = c.low
                            peakIdx = idx
                        }
                    }
                } else if (!breakevenArmed && newlyHitTps.isEmpty() && touchedFavorableBeyond(c, beTriggerPrice)) {
                    val sameBarReversalToEntry = idx > entryIdx && (breachedAgainstEntry(c) || slTouched)
                    val startedFavorableOrEntry = if (direction == "BUY") c.open >= entryVal - tolerance else c.open <= entryVal + tolerance
                    if (sameBarReversalToEntry && startedFavorableOrEntry) {
                        val spikePeak = if (direction == "BUY") c.high else c.low
                        val metrics = computeBreakevenConfidence(
                            entryVal = entryVal,
                            beTriggerPrice = beTriggerPrice,
                            direction = direction,
                            dwellBars = 1,
                            peakFavorablePrice = spikePeak,
                            armedIdx = idx,
                            peakIdx = idx,
                            exitIdx = idx
                        )
                        if (breakevenConfig.strictManualBreakeven && metrics.score < breakevenConfig.minConfidenceScore) {
                            beRejectedByStrict = true
                            bestBeMetrics = metrics
                            events += TradeEvent(
                                type = "breakeven_rejected",
                                label = "1-Bar Wick BE Skipped (${metrics.tier} ${metrics.score})$legTag",
                                price = entryVal,
                                candleTime = ts,
                                leg = legNum
                            )
                        } else if (slTouched || (if (direction == "BUY") c.close <= entryVal + tolerance else c.close >= entryVal - tolerance)) {
                            breakevenArmed = true
                            armedIdx = idx
                            peakIdx = idx
                            beArmedAt = ts
                            dwellBars = 1
                            peakFavorablePrice = spikePeak
                            breakevenCycles += 1
                            bestBeMetrics = metrics
                            beExitAt = ts
                            events += TradeEvent(
                                type = "breakeven_exit",
                                label = "Cycle 1 BE Exit (${metrics.tier} ${metrics.score})$legTag",
                                price = entryVal,
                                candleTime = ts,
                                leg = legNum
                            )
                            cycleState = if (breakevenConfig.allowReentry && currentCycle < breakevenConfig.maxCycles) {
                                BreakevenCycleState.FLAT_WAITING_REENTRY
                            } else {
                                flatCloseOutcome = "breakeven_closed"
                                flatCloseTime = ts
                                BreakevenCycleState.CLOSED
                            }
                            continue
                        } else {
                            breakevenArmed = true
                            armedIdx = idx
                            peakIdx = idx
                            beArmedAt = ts
                            dwellBars = 1
                            peakFavorablePrice = spikePeak
                            events += TradeEvent(
                                type = "breakeven_armed",
                                label = "BE Armed @ ${DefaultRulesEngine.formatG(beTriggerPrice)}$legTag",
                                price = beTriggerPrice,
                                candleTime = ts,
                                leg = legNum
                            )
                        }
                    } else if (!slTouched) {
                        breakevenArmed = true
                        armedIdx = idx
                        peakIdx = idx
                        beArmedAt = ts
                        dwellBars = 1
                        peakFavorablePrice = if (direction == "BUY") c.high else c.low
                        events += TradeEvent(
                            type = "breakeven_armed",
                            label = "BE Armed @ ${DefaultRulesEngine.formatG(beTriggerPrice)}$legTag",
                            price = beTriggerPrice,
                            candleTime = ts,
                            leg = legNum
                        )
                    }
                }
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
            flatCloseOutcome != null -> {
                outcome = flatCloseOutcome!!
                exitPrice = entryVal
                exitTime = flatCloseTime ?: beExitAt
                pointsPnl = 0.0
            }
            cycleState == BreakevenCycleState.FLAT_WAITING_REENTRY -> {
                val lastCandleTs = candles.lastOrNull()?.candleTimestamp
                if (entryCutoffIso != null && lastCandleTs != null && lastCandleTs > entryCutoffIso) {
                    outcome = "breakeven_closed"
                } else {
                    outcome = "breakeven_waiting"
                }
                exitPrice = entryVal
                exitTime = beExitAt
                pointsPnl = 0.0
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
                slHitAfterTpAt = slAfterTpTime,
                breakevenCycles = breakevenCycles,
                breakevenConfidenceScore = bestBeMetrics?.score,
                breakevenConfidenceTier = bestBeMetrics?.tier,
                breakevenDwellBars = bestBeMetrics?.dwellBars ?: 0,
                breakevenPeakBufferPts = bestBeMetrics?.peakBufferPts ?: 0.0,
                breakevenPullbackBars = bestBeMetrics?.pullbackBars ?: 0,
                breakevenArmedAt = beArmedAt,
                breakevenExitAt = beExitAt,
                reentryAt = reentryAt
            ),
            events = events
        )
    }

    fun verifyDetailed(
        signal: VerifiableSignal,
        candles: List<Candle>,
        tolerance: Double = 0.0,
        entryCutoffIso: String? = null,
        allowPreEntryTrigger: Boolean = false,
        breakevenConfig: BreakevenConfig = signal.breakevenConfig ?: BreakevenConfig()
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
                entryCutoffIso = entryCutoffIso,
                breakevenConfig = breakevenConfig
            )
            allEvents.addAll(eval.events)
            legs.add(eval.legResult)
        }

        // Evaluate Average Entry (mean across all parsed entries) for analysis only
        val avgEntryVal = DefaultRulesEngine.roundValue(entries.average(), 6)
        val averageLeg: LegResult = if (entries.size == 1 && legs.isNotEmpty()) {
            legs.first().copy(leg = 0, legType = "avg")
        } else {
            val avgStartIso = signal.entryStartTimesIso.filterNotNull().minOrNull()
            val avgEval = evaluateSingleLeg(
                legNum = 0,
                totalLegs = entries.size,
                entryVal = avgEntryVal,
                direction = direction,
                stopLoss = stopLoss,
                targets = targets,
                candles = candles,
                tolerance = tol,
                forceMarketOpen = false,
                entryStartIso = avgStartIso,
                entryCutoffIso = entryCutoffIso,
                breakevenConfig = breakevenConfig
            )
            avgEval.legResult.copy(leg = 0, legType = "avg")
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
                timeline = emptyTimeline.copy(legs = legs, nearEntry = nearEntry, averageLeg = averageLeg)
            )
        }

        val entryHitAt = enteredLegs.mapNotNull { it.entryHitAt }.minOrNull()

        if (!allowPreEntryTrigger && entryMode != "market_now" && entryHitAt != null) {
            val earliestStartTs = signal.entryStartTimesIso.filterNotNull().minOrNull()
            val preTpByIdx = linkedMapOf<Int, Pair<Double, String>>()
            var preSlTime: String? = null
            for (c in candles) {
                val ts = c.candleTimestamp
                if (earliestStartTs != null && ts < earliestStartTs) continue
                if (ts >= entryHitAt) break
                targets.forEachIndexed { tIdx, tVal ->
                    if (tIdx !in preTpByIdx && touched(c, tVal, tol)) {
                        preTpByIdx[tIdx] = tVal to ts
                    }
                }
                if (stopLoss != null && preSlTime == null && touched(c, stopLoss, tol)) {
                    preSlTime = ts
                }
            }
            if (preTpByIdx.isNotEmpty() || preSlTime != null) {
                val preEvents = mutableListOf<TradeEvent>()
                val touchedLabels = mutableListOf<String>()
                for ((tIdx, pair) in preTpByIdx) {
                    val (tVal, ts) = pair
                    val lbl = "Pre-Entry TP${tIdx + 1}"
                    touchedLabels += "TP${tIdx + 1} (${DefaultRulesEngine.formatG(tVal)})"
                    preEvents += TradeEvent(
                        type = "pre_entry_tp",
                        label = lbl,
                        price = tVal,
                        candleTime = ts,
                        leg = 1
                    )
                }
                if (preSlTime != null && stopLoss != null) {
                    touchedLabels += "SL (${DefaultRulesEngine.formatG(stopLoss)})"
                    preEvents += TradeEvent(
                        type = "pre_entry_sl",
                        label = "Pre-Entry SL",
                        price = stopLoss,
                        candleTime = preSlTime!!,
                        leg = 1
                    )
                }
                val combinedEvents = (preEvents + allEvents).sortedBy { it.candleTime }
                val firstEnteredLeg = enteredLegs.minByOrNull { it.entryHitAt ?: "" } ?: enteredLegs.first()
                val firstPreTime = preEvents.minOfOrNull { it.candleTime } ?: entryHitAt
                val reviewLegs = legs.map { lg ->
                    if (lg.entered) {
                        lg.copy(
                            outcome = "manual_review",
                            pointsPnl = 0.0,
                            moneyPnl = 0.0,
                            highestTpPnl = 0.0,
                            targetsHit = emptyList(),
                            closedBySlAfterTp = false,
                            slHitAfterTpAt = null
                        )
                    } else lg
                }
                val reviewAvgLeg = if (averageLeg.entered) {
                    averageLeg.copy(
                        outcome = "manual_review",
                        pointsPnl = 0.0,
                        moneyPnl = 0.0,
                        highestTpPnl = 0.0,
                        targetsHit = emptyList(),
                        closedBySlAfterTp = false,
                        slHitAfterTpAt = null
                    )
                } else averageLeg
                val detailMsg = "Manual review needed: ${touchedLabels.joinToString(", ")} touched before Entry (${DefaultRulesEngine.formatG(firstEnteredLeg.entryPrice)}) triggered — excluded from P&L."
                return VerificationResult(
                    status = "manual_review",
                    detail = detailMsg,
                    decisionTime = firstPreTime,
                    timeline = VerificationTimeline(
                        entryHitAt = entryHitAt,
                        firstTargetHitAt = null,
                        stopLossHitAt = null,
                        allTargetsHit = false,
                        events = combinedEvents,
                        legs = reviewLegs,
                        closedBySlAfterTp = false,
                        maxTpHit = 0,
                        averageLeg = reviewAvgLeg
                    )
                )
            }
        }
        // If an entry hit directly reached TPs before other entry levels filled (or then returned to SL),
        // exclude later-triggered legs from main P&L/events while keeping their evaluated stats for analysis.
        val cutoffFirstTpTime = allEvents
            .filter { it.type == "tp_hit" && it.leg > 0 }
            .minOfOrNull { it.candleTime }
        val finalLegs = if (cutoffFirstTpTime != null) {
            legs.map { lg ->
                if (lg.entered && lg.entryHitAt != null && lg.entryHitAt > cutoffFirstTpTime) {
                    lg.copy(analysisOnly = true)
                } else {
                    lg
                }
            }
        } else {
            legs
        }
        val mainEnteredLegs = finalLegs.filter { it.entered && !it.analysisOnly }
        val mainLegNums = mainEnteredLegs.map { it.leg }.toSet()
        val mainEvents = allEvents.filter { it.leg in mainLegNums }
        val mainEntryHitAt = mainEnteredLegs.mapNotNull { it.entryHitAt }.minOrNull() ?: entryHitAt

        val tpTimes = mainEvents.filter { it.type == "tp_hit" }.map { it.candleTime }
        val slTimes = mainEvents.filter { it.type == "sl_hit" || it.type == "sl_after_tp" }.map { it.candleTime }
        val ambTimes = mainEvents.filter { it.type == "ambiguous" }.map { it.candleTime }

        val firstTargetHitAt = tpTimes.minOrNull()
        val stopLossHitAt = slTimes.minOrNull()
        val maxTpHit = mainEnteredLegs.flatMap { it.targetsHit }.maxOrNull() ?: 0
        val allTargetsHit = targets.isNotEmpty() && mainEnteredLegs.isNotEmpty() && mainEnteredLegs.all { it.targetsHit.size == targets.size }
        val closedBySlAfterTp = mainEnteredLegs.isNotEmpty() && mainEnteredLegs.any { it.closedBySlAfterTp } &&
            mainEnteredLegs.all { it.closedBySlAfterTp || it.outcome == "stop_loss_hit" || it.outcome == "ambiguous" || (targets.isNotEmpty() && it.targetsHit.size == targets.size) }

        val beExitTimes = mainEvents.filter { it.type == "breakeven_closed" || it.type == "breakeven_exit" }.map { it.candleTime }
        val status: String
        val decisionTime: String?
        when {
            firstTargetHitAt != null -> {
                status = "target_hit"
                decisionTime = firstTargetHitAt
            }
            mainEnteredLegs.any { it.outcome == "ambiguous" } -> {
                status = "ambiguous"
                decisionTime = ambTimes.firstOrNull() ?: mainEntryHitAt
            }
            mainEnteredLegs.any { it.outcome == "entry_hit" } -> {
                status = "entry_hit"
                decisionTime = mainEntryHitAt
            }
            mainEnteredLegs.any { it.outcome == "breakeven_waiting" } -> {
                status = "breakeven_waiting"
                decisionTime = mainEnteredLegs.mapNotNull { it.breakevenExitAt }.firstOrNull() ?: mainEntryHitAt
            }
            mainEnteredLegs.any { it.outcome == "stop_loss_hit" } -> {
                status = "stop_loss_hit"
                decisionTime = stopLossHitAt
            }
            mainEnteredLegs.all { it.outcome in setOf("breakeven_closed", "missed_reentry") } -> {
                status = if (mainEnteredLegs.any { it.outcome == "breakeven_closed" }) "breakeven_closed" else "missed_reentry"
                decisionTime = beExitTimes.lastOrNull() ?: mainEntryHitAt
            }
            else -> {
                status = "entry_hit"
                decisionTime = mainEntryHitAt
            }
        }

        fun formatLegBrief(prefix: String, lg: LegResult): String {
            val epStr = DefaultRulesEngine.formatG(lg.entryPrice)
            if (!lg.entered) return "$prefix ($epStr) -> Not triggered"
            val pnlStr = formatSignedG(lg.pointsPnl)
            val analysisTag = if (lg.analysisOnly) " [Analysis only]" else ""
            val beTag = if (lg.breakevenCycles > 0 && lg.breakevenConfidenceScore != null) {
                " [BE×${lg.breakevenCycles} ${lg.breakevenConfidenceTier ?: ""} ${lg.breakevenConfidenceScore}]"
            } else ""
            return when (lg.outcome) {
                "target_hit" -> if (lg.closedBySlAfterTp) {
                    "$prefix ($epStr) -> TP${lg.targetsHit.max()} then SL Closed ($pnlStr pts)$beTag$analysisTag"
                } else {
                    "$prefix ($epStr) -> TP${lg.targetsHit.max()} ($pnlStr pts)$beTag$analysisTag"
                }
                "stop_loss_hit" -> "$prefix ($epStr) -> SL ($pnlStr pts)$beTag$analysisTag"
                "breakeven_closed" -> "$prefix ($epStr) -> BE Closed (0 pts)$beTag$analysisTag"
                "missed_reentry" -> "$prefix ($epStr) -> Missed Re-entry (0 pts · Flat)$beTag$analysisTag"
                "breakeven_waiting" -> "$prefix ($epStr) -> Flat (Waiting Re-entry)$beTag$analysisTag"
                "ambiguous" -> "$prefix ($epStr) -> Ambiguous$beTag$analysisTag"
                else -> "$prefix ($epStr) -> Open$beTag$analysisTag"
            }
        }

        val legSummaries = finalLegs.map { lg -> formatLegBrief("Entry ${lg.leg}", lg) }
        val detail = "${mainEnteredLegs.size}/${entries.size} entries triggered: ${legSummaries.joinToString("; ")}."

        val totalBeCycles = mainEnteredLegs.sumOf { it.breakevenCycles }
        val avgBeScore = mainEnteredLegs.mapNotNull { it.breakevenConfidenceScore }
            .takeIf { it.isNotEmpty() }
            ?.average()
            ?.roundToInt()
        val avgBeTier = avgBeScore?.let {
            when {
                it >= 75 -> "HIGH"
                it >= 45 -> "MEDIUM"
                else -> "LOW"
            }
        }

        return VerificationResult(
            status = status,
            detail = detail,
            decisionTime = decisionTime,
            timeline = VerificationTimeline(
                entryHitAt = mainEntryHitAt,
                firstTargetHitAt = firstTargetHitAt,
                stopLossHitAt = stopLossHitAt,
                allTargetsHit = allTargetsHit,
                events = mainEvents,
                legs = finalLegs,
                closedBySlAfterTp = closedBySlAfterTp,
                maxTpHit = maxTpHit,
                averageLeg = averageLeg,
                breakevenCycles = totalBeCycles,
                breakevenConfidenceScore = avgBeScore,
                breakevenConfidenceTier = avgBeTier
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
