package com.example.domain.playground

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Stateless, multi-asset quantitative simulation & statistical SL/TP recommendation engine.
 *
 * Operates strictly on [ReplayFeedAdapter] (1-minute OHLC candles in `1m_candle` mode, or
 * drop-in tick streams in `tick_precision` mode) so all excursion analytics, Normal/Reverse
 * simulations, Pullback-to-Entry exits, No-SL Re-Entries, Trailing SL, Partial Bookings,
 * and Friction profiles remain fast (<300ms for hundreds of signals on phone hardware) and
 * 100% deterministic.
 */
object StrategyPlaygroundEngine {

    private fun round2(v: Double): Double = if (v.isFinite()) (v * 100.0).roundToInt() / 100.0 else 0.0
    private fun round4(v: Double): Double = if (v.isFinite()) (v * 10_000.0).roundToInt() / 10_000.0 else 0.0

    private fun isBuy(direction: String): Boolean = direction.equals("BUY", ignoreCase = true)

    private fun flipDirection(direction: String): String =
        if (isBuy(direction)) "SELL" else "BUY"

    private fun barTouched(step: ReplayStep, price: Double): Boolean =
        price >= step.low && price <= step.high

    private fun favorableMove(step: ReplayStep, entry: Double, buy: Boolean): Double =
        if (buy) (step.high - entry).coerceAtLeast(0.0) else (entry - step.low).coerceAtLeast(0.0)

    private fun adverseMove(step: ReplayStep, entry: Double, buy: Boolean): Double =
        if (buy) (entry - step.low).coerceAtLeast(0.0) else (step.high - entry).coerceAtLeast(0.0)

    private fun slHitOnBar(step: ReplayStep, slPrice: Double, buy: Boolean): Boolean =
        if (buy) step.low <= slPrice else step.high >= slPrice

    private fun tpHitOnBar(step: ReplayStep, tpPrice: Double, buy: Boolean): Boolean =
        if (buy) step.high >= tpPrice else step.low <= tpPrice

    private fun findEntryIndex(
        feed: ReplayFeedAdapter,
        entryPrice: Double,
        entryMode: String
    ): Int {
        if (feed.isEmpty()) return -1
        if (entryMode.equals("market_now", ignoreCase = true)) return 0
        for (i in 0 until feed.size) {
            if (barTouched(feed.stepAt(i), entryPrice)) return i
        }
        return -1
    }

    /**
     * Module 1: Computes full 1-minute chronological excursion & reversal metrics (MFE/MAE,
     * post-TP1/TP2/TP3 giveback depth & reversals to Entry/SL, post-SL overshoot & stop-hunt reversals).
     */
    fun computeExcursionMetrics(
        direction: String,
        entryPrice: Double,
        stopLoss: Double?,
        targets: List<Double>,
        entryMode: String,
        pipSize: Double,
        feed: ReplayFeedAdapter
    ): SignalExcursionMetrics {
        val empty = SignalExcursionMetrics(
            entryHit = false, mfePts = 0.0, maePts = 0.0, mfePct = 0.0, maePct = 0.0,
            mfePips = 0.0, maePips = 0.0, tp1Hit = false, tp2Hit = false, tp3Hit = false, slHit = false,
            tp1ReversedToEntry = false, tp1ReversedToSl = false,
            tp2ReversedToEntry = false, tp2ReversedToSl = false,
            tp3ReversedToEntry = false, tp3ReversedToSl = false,
            postTp1GivebackPts = null, postTp2GivebackPts = null, postTp3GivebackPts = null,
            postSlOvershootPts = null, postSlReversedToEntry = false, postSlReversedToTp1 = false, postSlReversedToTp2 = false
        )
        if (feed.isEmpty() || entryPrice <= 0.0) return empty

        val buy = isBuy(direction)
        val entryIdx = findEntryIndex(feed, entryPrice, entryMode)
        if (entryIdx < 0) return empty

        val tp1 = targets.getOrNull(0)
        val tp2 = targets.getOrNull(1)
        val tp3 = targets.getOrNull(2)
        val safePip = if (pipSize > 0.0) pipSize else 1.0

        var mfe = 0.0
        var mae = 0.0
        var tp1Idx = -1
        var tp2Idx = -1
        var tp3Idx = -1
        var slIdx = -1

        for (i in entryIdx until feed.size) {
            val s = feed.stepAt(i)
            mfe = max(mfe, favorableMove(s, entryPrice, buy))
            mae = max(mae, adverseMove(s, entryPrice, buy))
            if (tp1Idx < 0 && tp1 != null && tpHitOnBar(s, tp1, buy)) tp1Idx = i
            if (tp2Idx < 0 && tp2 != null && tpHitOnBar(s, tp2, buy)) tp2Idx = i
            if (tp3Idx < 0 && tp3 != null && tpHitOnBar(s, tp3, buy)) tp3Idx = i
            if (slIdx < 0 && stopLoss != null && slHitOnBar(s, stopLoss, buy)) slIdx = i
        }

        // Helper for post-target reversal & maximum pullback depth from that TP level
        fun analyzePostTp(tpIdx: Int, tpPrice: Double?): Triple<Boolean, Boolean, Double?> {
            if (tpIdx < 0 || tpPrice == null) return Triple(false, false, null)
            var revEntry = false
            var revSl = false
            var maxGiveback = 0.0
            for (i in (tpIdx + 1) until feed.size) {
                val s = feed.stepAt(i)
                val pullback = if (buy) (tpPrice - s.low).coerceAtLeast(0.0) else (s.high - tpPrice).coerceAtLeast(0.0)
                if (pullback > maxGiveback) maxGiveback = pullback
                if (!revEntry && (if (buy) s.low <= entryPrice else s.high >= entryPrice)) revEntry = true
                if (!revSl && stopLoss != null && slHitOnBar(s, stopLoss, buy)) revSl = true
            }
            return Triple(revEntry, revSl, round4(maxGiveback))
        }

        val (tp1RevEntry, tp1RevSl, tp1Giveback) = analyzePostTp(tp1Idx, tp1)
        val (tp2RevEntry, tp2RevSl, tp2Giveback) = analyzePostTp(tp2Idx, tp2)
        val (tp3RevEntry, tp3RevSl, tp3Giveback) = analyzePostTp(tp3Idx, tp3)

        // Post-SL stop-hunt / whipsaw tracker + overshoot beyond SL
        var postSlOvershoot: Double? = null
        var postSlRevEntry = false
        var postSlRevTp1 = false
        var postSlRevTp2 = false
        if (slIdx >= 0 && stopLoss != null) {
            var maxOvershoot = 0.0
            for (i in slIdx until feed.size) {
                val s = feed.stepAt(i)
                val overshoot = if (buy) (stopLoss - s.low).coerceAtLeast(0.0) else (s.high - stopLoss).coerceAtLeast(0.0)
                if (overshoot > maxOvershoot) maxOvershoot = overshoot
                if (i > slIdx) {
                    if (!postSlRevEntry && (if (buy) s.high >= entryPrice else s.low <= entryPrice)) postSlRevEntry = true
                    if (!postSlRevTp1 && tp1 != null && tpHitOnBar(s, tp1, buy)) postSlRevTp1 = true
                    if (!postSlRevTp2 && tp2 != null && tpHitOnBar(s, tp2, buy)) postSlRevTp2 = true
                }
            }
            postSlOvershoot = round4(maxOvershoot)
        }

        return SignalExcursionMetrics(
            entryHit = true,
            mfePts = round4(mfe),
            maePts = round4(mae),
            mfePct = round4((mfe / abs(entryPrice)) * 100.0),
            maePct = round4((mae / abs(entryPrice)) * 100.0),
            mfePips = round2(mfe / safePip),
            maePips = round2(mae / safePip),
            tp1Hit = tp1Idx >= 0,
            tp2Hit = tp2Idx >= 0,
            tp3Hit = tp3Idx >= 0,
            slHit = slIdx >= 0,
            tp1ReversedToEntry = tp1RevEntry,
            tp1ReversedToSl = tp1RevSl,
            tp2ReversedToEntry = tp2RevEntry,
            tp2ReversedToSl = tp2RevSl,
            tp3ReversedToEntry = tp3RevEntry,
            tp3ReversedToSl = tp3RevSl,
            postTp1GivebackPts = tp1Giveback,
            postTp2GivebackPts = tp2Giveback,
            postTp3GivebackPts = tp3Giveback,
            postSlOvershootPts = postSlOvershoot,
            postSlReversedToEntry = postSlRevEntry,
            postSlReversedToTp1 = postSlRevTp1,
            postSlReversedToTp2 = postSlRevTp2
        )
    }

    /**
     * Resolves the trigger bar index and trade entry price for Normal or Reverse mode.
     */
    private fun resolveTriggerEntry(
        sig: PlaygroundSignalInput,
        rules: PlaygroundRuleConfig
    ): Pair<Int, Double>? {
        val feed = sig.feed
        if (feed.isEmpty() || sig.entryPrice <= 0.0) return null
        val origBuy = isBuy(sig.direction)
        val origEntryIdx = findEntryIndex(feed, sig.entryPrice, sig.entryMode)

        if (rules.mode != "reverse") {
            return if (origEntryIdx >= 0) origEntryIdx to sig.entryPrice else null
        }

        // Reverse ("Fade") entry triggers
        return when (rules.reverseTrigger) {
            "tp1", "tp2", "tp3" -> {
                val targetIdx = when (rules.reverseTrigger) {
                    "tp1" -> 0
                    "tp2" -> 1
                    else -> 2
                }
                val tpPrice = sig.targets.getOrNull(targetIdx) ?: return null
                val startScan = if (origEntryIdx >= 0) origEntryIdx else 0
                for (i in startScan until feed.size) {
                    if (tpHitOnBar(feed.stepAt(i), tpPrice, origBuy)) return i to tpPrice
                }
                null
            }
            "sl" -> {
                val slPrice = sig.stopLoss ?: return null
                val startScan = if (origEntryIdx >= 0) origEntryIdx else 0
                for (i in startScan until feed.size) {
                    if (slHitOnBar(feed.stepAt(i), slPrice, origBuy)) return i to slPrice
                }
                null
            }
            else -> {
                // Immediate Fade at Original Entry
                if (origEntryIdx >= 0) origEntryIdx to sig.entryPrice else null
            }
        }
    }

    /**
     * Resolves SL and TP levels for the simulated trade (handling Normal, Reverse mirrored defaults,
     * or explicit SL/TP distance overrides from the Playground UI / Recommender).
     */
    private fun resolveTradeLevels(
        sig: PlaygroundSignalInput,
        rules: PlaygroundRuleConfig,
        tradeEntry: Double,
        tradeBuy: Boolean
    ): Pair<Double?, List<Double>> {
        if (rules.overrideSlTp) {
            val slDelta = PlaygroundAssetUnits.toPriceDelta(rules.slDistance, rules.overrideUnit, tradeEntry, sig.pipSize)
            val sl = if (slDelta > 0.0) (if (tradeBuy) tradeEntry - slDelta else tradeEntry + slDelta) else null
            val tps = listOf(rules.tp1Distance, rules.tp2Distance, rules.tp3Distance)
                .filter { it > 0.0 }
                .map { d ->
                    val delta = PlaygroundAssetUnits.toPriceDelta(d, rules.overrideUnit, tradeEntry, sig.pipSize)
                    if (tradeBuy) tradeEntry + delta else tradeEntry - delta
                }
                .let { list -> if (tradeBuy) list.sorted() else list.sortedDescending() }
            return sl to tps
        }

        if (rules.mode != "reverse") {
            return sig.stopLoss to sig.targets
        }

        // Default Reverse levels when no custom override is applied:
        // Mirror original distances relative to the reverse entry price so every fade has valid risk/reward bounds.
        val origSlDist = sig.stopLoss?.let { abs(sig.entryPrice - it) }?.takeIf { it > 0.0 }
        val origTp1Dist = sig.targets.firstOrNull()?.let { abs(it - sig.entryPrice) }?.takeIf { it > 0.0 }
        val baseDist = origSlDist ?: origTp1Dist ?: (abs(tradeEntry) * 0.01)

        val revSlDist = when (rules.reverseTrigger) {
            "entry" -> origTp1Dist ?: baseDist
            else -> baseDist
        }
        val revTp1Dist = when (rules.reverseTrigger) {
            "entry" -> origSlDist ?: baseDist
            else -> origTp1Dist ?: baseDist
        }
        val revSl = if (tradeBuy) tradeEntry - revSlDist else tradeEntry + revSlDist
        val revTp1 = if (tradeBuy) tradeEntry + revTp1Dist else tradeEntry - revTp1Dist
        val revTp2 = if (tradeBuy) tradeEntry + revTp1Dist * 1.5 else tradeEntry - revTp1Dist * 1.5
        return revSl to listOf(revTp1, revTp2)
    }

    private data class SingleLegSim(
        val endIdx: Int,
        val grossPnl: Double,
        val frictionCost: Double,
        val netPnl: Double,
        val exitReason: String,
        val hitSl: Boolean,
        val hitBreakevenExit: Boolean,
        val hitAnyTp: Boolean,
        val mfePts: Double,
        val maePts: Double
    )

    /**
     * Simulates a single trade cycle starting at [startIdx] with Partial Booking, Pullback-to-Entry Exit,
     * Move SL to Entry after TP1, Trailing SL, 1m Same-Candle Tie-Breaker, and realistic friction.
     */
    private fun simulateSingleCycle(
        sig: PlaygroundSignalInput,
        rules: PlaygroundRuleConfig,
        startIdx: Int,
        tradeEntry: Double,
        tradeBuy: Boolean,
        initialSl: Double?,
        targets: List<Double>,
        frictionProfile: AssetFrictionProfile
    ): SingleLegSim {
        val feed = sig.feed
        val splits = rules.normalizedSplits(targets.size)
        val optimistic = rules.tieBreaker == "optimistic"
        val safeLots = if (sig.lotSize > 0.0) sig.lotSize else 1.0

        val pullbackArmDelta = if (rules.pullbackExitEnabled) {
            when (rules.pullbackArmMode) {
                "tp1" -> targets.firstOrNull()?.let { abs(it - tradeEntry) } ?: 0.0
                else -> PlaygroundAssetUnits.toPriceDelta(rules.pullbackArmValue, rules.pullbackArmMode, tradeEntry, sig.pipSize)
            }
        } else 0.0
        val pullbackBufferDelta = if (rules.pullbackExitEnabled) {
            val bufUnit = if (rules.pullbackArmMode == "tp1") {
                if (sig.categoryKey == "FOREX") "pips" else "points"
            } else rules.pullbackArmMode
            PlaygroundAssetUnits.toPriceDelta(abs(rules.pullbackBufferValue), bufUnit, tradeEntry, sig.pipSize) *
                (if (rules.pullbackBufferValue < 0.0) -1.0 else 1.0)
        } else 0.0

        val trailDelta = if (rules.trailingSlEnabled) {
            PlaygroundAssetUnits.toPriceDelta(rules.trailingSlValue, rules.trailingSlUnit, tradeEntry, sig.pipSize)
        } else 0.0

        var remainingWeight = 1.0
        var activeSl = initialSl
        var peakFavorable = 0.0
        var maxAdverse = 0.0
        var pullbackArmed = false
        var grossPnl = 0.0
        var hitSl = false
        var hitBreakeven = false
        var hitAnyTp = false
        var lastExitReason = "open"
        var endIdx = feed.size - 1
        val tpBooked = BooleanArray(targets.size)

        fun bookPortion(weight: Double, exitPrice: Double) {
            val priceDiff = if (tradeBuy) (exitPrice - tradeEntry) else (tradeEntry - exitPrice)
            grossPnl += priceDiff * safeLots * weight
            remainingWeight = (remainingWeight - weight).coerceAtLeast(0.0)
        }

        // Start checking exits on the next candle for limit/trigger bars (or same bar if entry was already open)
        val firstEvalIdx = if (startIdx + 1 < feed.size) startIdx + 1 else startIdx

        for (i in firstEvalIdx until feed.size) {
            if (remainingWeight <= 1e-6) break
            val s = feed.stepAt(i)
            val fav = favorableMove(s, tradeEntry, tradeBuy)
            val adv = adverseMove(s, tradeEntry, tradeBuy)
            if (fav > peakFavorable) peakFavorable = fav
            if (adv > maxAdverse) maxAdverse = adv

            // Check SL & TPs on this 1m bar according to Pessimistic vs Optimistic tie-breaker
            val slTriggered = activeSl != null && slHitOnBar(s, activeSl, tradeBuy)
            val nextTpIdx = targets.indices.firstOrNull { !tpBooked[it] && tpHitOnBar(s, targets[it], tradeBuy) }

            val pullbackExitPrice = if (tradeBuy) tradeEntry + pullbackBufferDelta else tradeEntry - pullbackBufferDelta
            val pullbackTriggered = rules.pullbackExitEnabled && pullbackArmed &&
                (if (tradeBuy) s.low <= pullbackExitPrice else s.high >= pullbackExitPrice)

            // When both Pullback-to-Entry exit and SL are crossed in the same 1m bar, the tighter
            // protective level is reached first as price reverses from the favorable peak.
            val pullbackTighterThanSl = pullbackTriggered && (
                activeSl == null || !slTriggered ||
                    (if (tradeBuy) pullbackExitPrice > activeSl else pullbackExitPrice < activeSl)
                )

            if (!optimistic) {
                // PESSIMISTIC (Recommended Default): Adverse exit (Pullback / SL) resolves BEFORE favorable TPs on same 1m bar
                if (pullbackTighterThanSl) {
                    bookPortion(remainingWeight, pullbackExitPrice)
                    hitBreakeven = true
                    lastExitReason = "pullback_be_exit"
                    endIdx = i
                    break
                }
                if (slTriggered && activeSl != null) {
                    bookPortion(remainingWeight, activeSl)
                    hitSl = activeSl == initialSl
                    lastExitReason = if (activeSl == initialSl) "sl_hit" else "trailing_sl_hit"
                    endIdx = i
                    break
                }
                if (pullbackTriggered) {
                    bookPortion(remainingWeight, pullbackExitPrice)
                    hitBreakeven = true
                    lastExitReason = "pullback_be_exit"
                    endIdx = i
                    break
                }
            }

            // Book any TPs reached on this bar
            for (tIdx in targets.indices) {
                if (!tpBooked[tIdx] && tpHitOnBar(s, targets[tIdx], tradeBuy)) {
                    tpBooked[tIdx] = true
                    hitAnyTp = true
                    val splitW = splits.getOrElse(tIdx) { 0.0 }
                    if (splitW > 0.0 && remainingWeight > 1e-6) {
                        val bookW = min(remainingWeight, splitW)
                        bookPortion(bookW, targets[tIdx])
                        lastExitReason = "tp${tIdx + 1}_hit"
                    }
                    if (tIdx == 0 && rules.moveSlToEntryAfterTp1 && remainingWeight > 1e-6) {
                        activeSl = if (activeSl == null) tradeEntry else {
                            if (tradeBuy) max(activeSl, tradeEntry) else min(activeSl, tradeEntry)
                        }
                    }
                    if (remainingWeight <= 1e-6) {
                        endIdx = i
                        break
                    }
                }
            }
            if (remainingWeight <= 1e-6) break

            if (optimistic) {
                // OPTIMISTIC: TPs checked first, then Pullback / SL on same 1m bar
                if (pullbackTighterThanSl) {
                    bookPortion(remainingWeight, pullbackExitPrice)
                    hitBreakeven = true
                    lastExitReason = "pullback_be_exit"
                    endIdx = i
                    break
                }
                if (slTriggered && activeSl != null) {
                    bookPortion(remainingWeight, activeSl)
                    hitSl = activeSl == initialSl
                    lastExitReason = if (activeSl == initialSl) "sl_hit" else "trailing_sl_hit"
                    endIdx = i
                    break
                }
                if (pullbackTriggered) {
                    bookPortion(remainingWeight, pullbackExitPrice)
                    hitBreakeven = true
                    lastExitReason = "pullback_be_exit"
                    endIdx = i
                    break
                }
            }

            // Arm pullback exit for SUBSEQUENT bars once favorable move passes threshold
            if (rules.pullbackExitEnabled && !pullbackArmed && pullbackArmDelta > 0.0 && peakFavorable >= pullbackArmDelta) {
                pullbackArmed = true
            }

            // Update Trailing SL for SUBSEQUENT bars based on peak favorable price achieved so far
            if (rules.trailingSlEnabled && trailDelta > 0.0 && peakFavorable > trailDelta) {
                val trailed = if (tradeBuy) (tradeEntry + peakFavorable - trailDelta) else (tradeEntry - peakFavorable + trailDelta)
                activeSl = if (activeSl == null) trailed else {
                    if (tradeBuy) max(activeSl, trailed) else min(activeSl, trailed)
                }
            }
        }

        // If position is still partially/fully open at end of available 1m window, mark-to-market at final close
        if (remainingWeight > 1e-6 && feed.size > 0) {
            val lastClose = feed.stepAt(feed.size - 1).close
            bookPortion(remainingWeight, lastClose)
            if (lastExitReason == "open") lastExitReason = "session_close"
        }

        val friction = if (rules.applyFriction) {
            PlaygroundAssetUnits.roundTripFrictionCost(frictionProfile, tradeEntry, safeLots, sig.pipSize, 1.0)
        } else 0.0
        val netPnl = grossPnl - friction

        return SingleLegSim(
            endIdx = endIdx,
            grossPnl = grossPnl,
            frictionCost = friction,
            netPnl = netPnl,
            exitReason = lastExitReason,
            hitSl = hitSl,
            hitBreakevenExit = hitBreakeven,
            hitAnyTp = hitAnyTp,
            mfePts = round4(peakFavorable),
            maePts = round4(maxAdverse)
        )
    }

    /**
     * Simulates a single signal under [rules], including optional No-SL Touch Re-Entry up to K cycles
     * and avoided-SL comparison against the un-managed baseline cycle.
     */
    fun simulateSignal(
        sig: PlaygroundSignalInput,
        rules: PlaygroundRuleConfig
    ): SimulatedSignalOutcome {
        val tradeDir = if (rules.mode == "reverse") flipDirection(sig.direction) else sig.direction.uppercase(Locale.US)
        val tradeBuy = isBuy(tradeDir)
        val trigger = resolveTriggerEntry(sig, rules)
            ?: return SimulatedSignalOutcome(
                signalId = sig.signalId,
                symbol = sig.symbol,
                category = sig.category,
                channel = sig.channel,
                signalTime = sig.signalTime,
                originalDirection = sig.direction,
                tradeDirection = tradeDir,
                triggered = false,
                entryPrice = sig.entryPrice,
                outcome = "not_triggered",
                exitReason = "trigger_not_reached",
                netPnl = 0.0,
                grossPnl = 0.0,
                frictionCost = 0.0,
                currency = sig.currency,
                tradesExecuted = 0,
                breakevenExitCount = 0,
                avoidedSl = false,
                reentryTrades = 0,
                reentryWins = 0,
                mfePts = 0.0,
                maePts = 0.0
            )

        val (entryIdx, tradeEntry) = trigger
        val (slPrice, targets) = resolveTradeLevels(sig, rules, tradeEntry, tradeBuy)
        val frictionProfile = rules.frictionProfiles[sig.categoryKey]
            ?: PlaygroundAssetUnits.defaultFrictionProfiles()[sig.categoryKey]
            ?: PlaygroundAssetUnits.defaultFrictionProfiles()["OPTIONS"]!!

        val primaryLeg = simulateSingleCycle(
            sig = sig,
            rules = rules,
            startIdx = entryIdx,
            tradeEntry = tradeEntry,
            tradeBuy = tradeBuy,
            initialSl = slPrice,
            targets = targets,
            frictionProfile = frictionProfile
        )

        // Check if Pullback-to-Entry exit avoided a real SL hit that would have occurred without pullback rule
        var avoidedSl = false
        if (rules.pullbackExitEnabled && primaryLeg.hitBreakevenExit && slPrice != null) {
            val withoutPullback = simulateSingleCycle(
                sig = sig,
                rules = rules.copy(pullbackExitEnabled = false),
                startIdx = entryIdx,
                tradeEntry = tradeEntry,
                tradeBuy = tradeBuy,
                initialSl = slPrice,
                targets = targets,
                frictionProfile = frictionProfile
            )
            if (withoutPullback.hitSl) avoidedSl = true
        }

        var totalGross = primaryLeg.grossPnl
        var totalFriction = primaryLeg.frictionCost
        var totalNet = primaryLeg.netPnl
        var tradesExecuted = 1
        var beExits = if (primaryLeg.hitBreakevenExit) 1 else 0
        var reentryCount = 0
        var reentryWins = 0
        var finalExitReason = primaryLeg.exitReason

        // Module 3: No-SL Touch Re-Entry Rule (up to K additional entries when price moves favorably
        // and returns to Entry WITHOUT ever touching SL)
        if (rules.reentryEnabled && rules.reentryMaxCount > 0 && !primaryLeg.hitSl) {
            val reentryArmDelta = when (rules.reentryArmMode) {
                "tp1" -> targets.firstOrNull()?.let { abs(it - tradeEntry) } ?: 0.0
                else -> PlaygroundAssetUnits.toPriceDelta(rules.reentryArmValue, rules.reentryArmMode, tradeEntry, sig.pipSize)
            }
            var scanIdx = entryIdx + 1
            var slEverTouched = false
            var movedFavorableSinceLastEntry = false
            var reentriesDone = 0

            while (scanIdx < sig.feed.size && reentriesDone < rules.reentryMaxCount) {
                val bar = sig.feed.stepAt(scanIdx)
                if (slPrice != null && slHitOnBar(bar, slPrice, tradeBuy)) {
                    slEverTouched = true
                    break
                }
                if (favorableMove(bar, tradeEntry, tradeBuy) >= reentryArmDelta && reentryArmDelta > 0.0) {
                    movedFavorableSinceLastEntry = true
                }
                if (movedFavorableSinceLastEntry && !slEverTouched && barTouched(bar, tradeEntry)) {
                    // Valid No-SL Touch Re-Entry!
                    val reLeg = simulateSingleCycle(
                        sig = sig,
                        rules = rules,
                        startIdx = scanIdx,
                        tradeEntry = tradeEntry,
                        tradeBuy = tradeBuy,
                        initialSl = slPrice,
                        targets = targets,
                        frictionProfile = frictionProfile
                    )
                    reentriesDone++
                    reentryCount++
                    tradesExecuted++
                    totalGross += reLeg.grossPnl
                    totalFriction += reLeg.frictionCost
                    totalNet += reLeg.netPnl
                    if (reLeg.netPnl > 0.0) reentryWins++
                    if (reLeg.hitBreakevenExit) beExits++
                    if (reLeg.hitSl) {
                        slEverTouched = true
                        break
                    }
                    scanIdx = max(scanIdx + 1, reLeg.endIdx + 1)
                    movedFavorableSinceLastEntry = false
                } else {
                    scanIdx++
                }
            }
        }

        val outcome = when {
            totalNet > 1e-6 -> "win"
            totalNet < -1e-6 -> "loss"
            else -> "breakeven"
        }

        return SimulatedSignalOutcome(
            signalId = sig.signalId,
            symbol = sig.symbol,
            category = sig.category,
            channel = sig.channel,
            signalTime = sig.signalTime,
            originalDirection = sig.direction,
            tradeDirection = tradeDir,
            triggered = true,
            entryPrice = round4(tradeEntry),
            outcome = outcome,
            exitReason = finalExitReason,
            netPnl = round2(totalNet),
            grossPnl = round2(totalGross),
            frictionCost = round2(totalFriction),
            currency = sig.currency,
            tradesExecuted = tradesExecuted,
            breakevenExitCount = beExits,
            avoidedSl = avoidedSl,
            reentryTrades = reentryCount,
            reentryWins = reentryWins,
            mfePts = primaryLeg.mfePts,
            maePts = primaryLeg.maePts
        )
    }

    /**
     * Module 2: Automated Statistical SL & TP Recommender (works for both Reverse/Fade and Normal modes).
     * Analyzes post-trigger favorable and adverse excursions across all matching signals, derives:
     * - Ideal SL = 78th percentile of adverse excursion (with safety floor so winning moves aren't stopped by noise)
     * - Ideal TP1 / TP2 / TP3 = 50th / 75th / 90th percentiles of favorable excursion
     * Then verifies those exact recommended levels against the dataset to report realistic expected Win Rate, R:R, and Net Expectancy.
     */
    fun recommendOptimalSlTp(
        signals: List<PlaygroundSignalInput>,
        rules: PlaygroundRuleConfig
    ): SlTpRecommendation {
        val singleCat = signals.map { it.categoryKey }.distinct().singleOrNull()
        val unit = when (singleCat) {
            "FOREX" -> "pips"
            "OPTIONS", "STOCK_OPTIONS", "MCX" -> "points"
            else -> "pct" // Multi-category or Crypto works cleanly in % from entry
        }

        val favSamples = ArrayList<Double>(signals.size)
        val advSamples = ArrayList<Double>(signals.size)
        val winningAdvSamples = ArrayList<Double>(signals.size)

        for (sig in signals) {
            val trigger = resolveTriggerEntry(sig, rules) ?: continue
            val (entryIdx, tradeEntry) = trigger
            if (tradeEntry <= 0.0) continue
            val tradeBuy = isBuy(if (rules.mode == "reverse") flipDirection(sig.direction) else sig.direction)

            var maxFav = 0.0
            var maxAdv = 0.0
            var advBeforePeakFav = 0.0
            for (i in (entryIdx + 1) until sig.feed.size) {
                val s = sig.feed.stepAt(i)
                val f = favorableMove(s, tradeEntry, tradeBuy)
                val a = adverseMove(s, tradeEntry, tradeBuy)
                if (a > maxAdv) maxAdv = a
                if (f > maxFav) {
                    maxFav = f
                    advBeforePeakFav = maxAdv
                }
            }
            fun convert(rawDelta: Double): Double = when (unit) {
                "pips" -> rawDelta / (if (sig.pipSize > 0.0) sig.pipSize else 1.0)
                "pct" -> (rawDelta / abs(tradeEntry)) * 100.0
                else -> rawDelta
            }
            val convFav = convert(maxFav)
            val convAdv = convert(maxAdv)
            val convWinAdv = convert(advBeforePeakFav)
            if (convFav > 0.0 || convAdv > 0.0) {
                favSamples += convFav
                advSamples += convAdv
                if (convFav > convAdv * 0.5 && convFav > 0.0) {
                    winningAdvSamples += convWinAdv
                }
            }
        }

        if (favSamples.isEmpty()) {
            return SlTpRecommendation(
                mode = rules.mode,
                trigger = rules.reverseTrigger,
                sampleSize = 0,
                unit = unit,
                idealSl = 0.0,
                idealTp1 = 0.0,
                idealTp2 = 0.0,
                idealTp3 = 0.0,
                expectedWinRatePct = 0.0,
                expectedRiskReward = 0.0,
                expectedNetExpectancy = 0.0,
                expectedProfitFactor = 0.0,
                rationale = "No triggered signals with 1-minute candles found in the current filter."
            )
        }

        val slBasis = if (winningAdvSamples.size >= 5) winningAdvSamples else advSamples
        val rawSl = percentile(slBasis, 78.0).coerceAtLeast(percentile(advSamples, 35.0)).coerceAtLeast(0.01)
        val rawTp1 = percentile(favSamples, 50.0).coerceAtLeast(rawSl * 0.6)
        val rawTp2 = percentile(favSamples, 75.0).coerceAtLeast(rawTp1 * 1.25)
        val rawTp3 = percentile(favSamples, 90.0).coerceAtLeast(rawTp2 * 1.2)

        val idealSl = round2(rawSl)
        val idealTp1 = round2(rawTp1)
        val idealTp2 = round2(rawTp2)
        val idealTp3 = round2(rawTp3)

        // Empirical backtest using the recommended SL/TP values so Win Rate & Expectancy are real, never guessed
        val testRules = rules.copy(
            overrideSlTp = true,
            overrideUnit = unit,
            slDistance = idealSl,
            tp1Distance = idealTp1,
            tp2Distance = idealTp2,
            tp3Distance = idealTp3
        )
        val outcomes = signals.map { simulateSignal(it, testRules) }
        val kpis = aggregateKpis(outcomes)
        val rr = if (idealSl > 0.0) round2(idealTp1 / idealSl) else 0.0

        val modeLabel = if (rules.mode == "reverse") "Reverse (${rules.reverseTrigger.uppercase(Locale.US)})" else "Normal"
        val rationale = "Derived from ${favSamples.size} triggered 1m paths ($modeLabel): " +
            "SL at P78 pre-peak adverse noise ($idealSl $unit), TP1/TP2/TP3 at P50/P75/P90 favorable reach."

        return SlTpRecommendation(
            mode = rules.mode,
            trigger = rules.reverseTrigger,
            sampleSize = favSamples.size,
            unit = unit,
            idealSl = idealSl,
            idealTp1 = idealTp1,
            idealTp2 = idealTp2,
            idealTp3 = idealTp3,
            expectedWinRatePct = kpis.winRatePct,
            expectedRiskReward = rr,
            expectedNetExpectancy = kpis.expectancy,
            expectedProfitFactor = kpis.profitFactor,
            rationale = rationale
        )
    }

    /**
     * Runs the complete Playground report: Baseline vs. Simulated KPIs, Dual Equity Curve,
     * MFE/MAE & Reversal Analytics, Histograms, and Optimal SL/TP Recommendation.
     */
    fun runFullSimulation(
        signals: List<PlaygroundSignalInput>,
        cachedExcursions: Map<Long, SignalExcursionMetrics>,
        rules: PlaygroundRuleConfig,
        totalMatchedCount: Int
    ): PlaygroundSimulationReport {
        val startNs = System.nanoTime()

        // Fair baseline: Normal mode, original signal SL/TP, no dynamic pullback/reentry/trailing overrides,
        // same tie-breaker & friction profile so every delta reflects the pure rule impact.
        val baselineRules = PlaygroundRuleConfig(
            mode = "normal",
            reverseTrigger = "entry",
            overrideSlTp = false,
            pullbackExitEnabled = false,
            reentryEnabled = false,
            moveSlToEntryAfterTp1 = false,
            trailingSlEnabled = false,
            tp1SplitPct = 100.0,
            tp2SplitPct = 0.0,
            tp3SplitPct = 0.0,
            tieBreaker = rules.tieBreaker,
            applyFriction = rules.applyFriction,
            feedMode = rules.feedMode,
            frictionProfiles = rules.frictionProfiles
        )

        val baselineOutcomes = ArrayList<SimulatedSignalOutcome>(signals.size)
        val simulatedOutcomes = ArrayList<SimulatedSignalOutcome>(signals.size)
        val equityCurve = ArrayList<EquityPoint>(signals.size)

        var baseCum = 0.0
        var simCum = 0.0

        for (i in signals.indices) {
            val sig = signals[i]
            val baseOut = simulateSignal(sig, baselineRules)
            val simOut = simulateSignal(sig, rules)
            baselineOutcomes += baseOut
            simulatedOutcomes += simOut
            if (baseOut.triggered || simOut.triggered) {
                baseCum += baseOut.netPnl
                simCum += simOut.netPnl
                equityCurve += EquityPoint(
                    index = equityCurve.size + 1,
                    signalId = sig.signalId,
                    label = sig.symbol,
                    timestamp = sig.signalTime,
                    baselineCumPnl = round2(baseCum),
                    simulatedCumPnl = round2(simCum)
                )
            }
        }

        val baselineKpis = aggregateKpis(baselineOutcomes)
        val simulatedKpis = aggregateKpis(simulatedOutcomes)
        val excursionSummary = aggregateExcursions(signals, cachedExcursions, simulatedOutcomes)
        val recommendation = recommendOptimalSlTp(signals, rules)

        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
        val withCandles = signals.size
        val missingCandles = (totalMatchedCount - withCandles).coerceAtLeast(0)

        return PlaygroundSimulationReport(
            computeMs = elapsedMs,
            feedMode = rules.feedMode,
            matchedSignalsTotal = totalMatchedCount,
            signalsWithCandles = withCandles,
            signalsMissingCandles = missingCandles,
            baseline = baselineKpis,
            simulated = simulatedKpis,
            excursions = excursionSummary,
            recommendation = recommendation,
            equityCurve = equityCurve,
            trades = simulatedOutcomes.reversed().take(200) // Most recent 200 for snappy mobile DOM rendering
        )
    }

    fun aggregateKpis(outcomes: List<SimulatedSignalOutcome>): StrategyKpiMetrics {
        val triggered = outcomes.filter { it.triggered }
        val totalTrades = triggered.sumOf { it.tradesExecuted }
        val wins = triggered.count { it.outcome == "win" }
        val losses = triggered.count { it.outcome == "loss" }
        val breakevens = triggered.count { it.outcome == "breakeven" }
        val winRate = if (triggered.isNotEmpty()) round2((wins.toDouble() / triggered.size.toDouble()) * 100.0) else 0.0

        val netPnl = triggered.sumOf { it.netPnl }
        val grossPnl = triggered.sumOf { it.grossPnl }
        val friction = triggered.sumOf { it.frictionCost }
        val grossProfit = triggered.filter { it.netPnl > 0.0 }.sumOf { it.netPnl }
        val grossLossAbs = abs(triggered.filter { it.netPnl < 0.0 }.sumOf { it.netPnl })
        val profitFactor = when {
            grossLossAbs > 1e-6 -> round2(grossProfit / grossLossAbs)
            grossProfit > 0.0 -> 99.99
            else -> 0.0
        }

        var peak = 0.0
        var cum = 0.0
        var maxDd = 0.0
        for (o in triggered) {
            cum += o.netPnl
            if (cum > peak) peak = cum
            val dd = peak - cum
            if (dd > maxDd) maxDd = dd
        }

        val expectancy = if (triggered.isNotEmpty()) round2(netPnl / triggered.size.toDouble()) else 0.0
        val avgWin = if (wins > 0) round2(grossProfit / wins.toDouble()) else 0.0
        val avgLoss = if (losses > 0) round2(grossLossAbs / losses.toDouble()) else 0.0
        val beExits = triggered.sumOf { it.breakevenExitCount }
        val avoidedSl = triggered.count { it.avoidedSl }
        val reentryTrades = triggered.sumOf { it.reentryTrades }
        val reentryWins = triggered.sumOf { it.reentryWins }
        val reentryWr = if (reentryTrades > 0) round2((reentryWins.toDouble() / reentryTrades.toDouble()) * 100.0) else 0.0
        val currency = triggered.groupingBy { it.currency }.eachCount().maxByOrNull { it.value }?.key ?: "INR"

        return StrategyKpiMetrics(
            signalsEvaluated = outcomes.size,
            triggeredSignals = triggered.size,
            totalTrades = totalTrades,
            wins = wins,
            losses = losses,
            breakevens = breakevens,
            winRatePct = winRate,
            netPnl = round2(netPnl),
            grossPnl = round2(grossPnl),
            totalFrictionCost = round2(friction),
            profitFactor = profitFactor,
            maxDrawdown = round2(maxDd),
            expectancy = expectancy,
            avgWin = avgWin,
            avgLoss = avgLoss,
            breakevenExits = beExits,
            avoidedSlHits = avoidedSl,
            reentryTrades = reentryTrades,
            reentryWins = reentryWins,
            reentryWinRatePct = reentryWr,
            primaryCurrency = currency
        )
    }

    private fun aggregateExcursions(
        signals: List<PlaygroundSignalInput>,
        cachedExcursions: Map<Long, SignalExcursionMetrics>,
        simulatedOutcomes: List<SimulatedSignalOutcome>
    ): ExcursionAnalyticsSummary {
        val outcomeById = simulatedOutcomes.associateBy { it.signalId }
        val entered = ArrayList<Pair<PlaygroundSignalInput, SignalExcursionMetrics>>(signals.size)

        for (sig in signals) {
            val m = cachedExcursions[sig.signalId] ?: computeExcursionMetrics(
                direction = sig.direction,
                entryPrice = sig.entryPrice,
                stopLoss = sig.stopLoss,
                targets = sig.targets,
                entryMode = sig.entryMode,
                pipSize = sig.pipSize,
                feed = sig.feed
            )
            if (m.entryHit) entered += sig to m
        }

        val n = entered.size
        fun pctOf(part: Int, total: Int): Double =
            if (total > 0) round2((part.toDouble() / total.toDouble()) * 100.0) else 0.0

        val tp1Hits = entered.count { it.second.tp1Hit }
        val tp2Hits = entered.count { it.second.tp2Hit }
        val tp3Hits = entered.count { it.second.tp3Hit }
        val slHits = entered.count { it.second.slHit }

        val tp1RevEntry = entered.count { it.second.tp1ReversedToEntry }
        val tp1RevSl = entered.count { it.second.tp1ReversedToSl }
        val tp2RevEntry = entered.count { it.second.tp2ReversedToEntry }
        val tp2RevSl = entered.count { it.second.tp2ReversedToSl }
        val tp3RevEntry = entered.count { it.second.tp3ReversedToEntry }
        val tp3RevSl = entered.count { it.second.tp3ReversedToSl }

        val postSlRevEntry = entered.count { it.second.postSlReversedToEntry }
        val postSlRevTp1 = entered.count { it.second.postSlReversedToTp1 }
        val postSlRevTp2 = entered.count { it.second.postSlReversedToTp2 }

        val tp1Givebacks = entered.mapNotNull { it.second.postTp1GivebackPts }
        val tp2Givebacks = entered.mapNotNull { it.second.postTp2GivebackPts }
        val slOvershoots = entered.mapNotNull { it.second.postSlOvershootPts }

        val scatter = entered.takeLast(300).map { (sig, m) ->
            ScatterPoint(
                signalId = sig.signalId,
                symbol = sig.symbol,
                channel = sig.channel,
                category = sig.category,
                mfePts = m.mfePts,
                maePts = m.maePts,
                mfePct = m.mfePct,
                maePct = m.maePct,
                mfePips = m.mfePips,
                maePips = m.maePips,
                outcome = outcomeById[sig.signalId]?.outcome ?: "open"
            )
        }

        return ExcursionAnalyticsSummary(
            totalWithEntry = n,
            avgMfePts = if (n > 0) round2(entered.sumOf { it.second.mfePts } / n) else 0.0,
            avgMaePts = if (n > 0) round2(entered.sumOf { it.second.maePts } / n) else 0.0,
            avgMfePct = if (n > 0) round2(entered.sumOf { it.second.mfePct } / n) else 0.0,
            avgMaePct = if (n > 0) round2(entered.sumOf { it.second.maePct } / n) else 0.0,
            avgMfePips = if (n > 0) round2(entered.sumOf { it.second.mfePips } / n) else 0.0,
            avgMaePips = if (n > 0) round2(entered.sumOf { it.second.maePips } / n) else 0.0,
            tp1HitCount = tp1Hits,
            tp2HitCount = tp2Hits,
            tp3HitCount = tp3Hits,
            slHitCount = slHits,
            tp1RevToEntryCount = tp1RevEntry,
            tp1RevToEntryPct = pctOf(tp1RevEntry, tp1Hits),
            tp1RevToSlCount = tp1RevSl,
            tp1RevToSlPct = pctOf(tp1RevSl, tp1Hits),
            tp2RevToEntryCount = tp2RevEntry,
            tp2RevToEntryPct = pctOf(tp2RevEntry, tp2Hits),
            tp2RevToSlCount = tp2RevSl,
            tp2RevToSlPct = pctOf(tp2RevSl, tp2Hits),
            tp3RevToEntryCount = tp3RevEntry,
            tp3RevToEntryPct = pctOf(tp3RevEntry, tp3Hits),
            tp3RevToSlCount = tp3RevSl,
            tp3RevToSlPct = pctOf(tp3RevSl, tp3Hits),
            postSlRevToEntryCount = postSlRevEntry,
            postSlRevToEntryPct = pctOf(postSlRevEntry, slHits),
            postSlRevToTp1Count = postSlRevTp1,
            postSlRevToTp1Pct = pctOf(postSlRevTp1, slHits),
            postSlRevToTp2Count = postSlRevTp2,
            postSlRevToTp2Pct = pctOf(postSlRevTp2, slHits),
            postTp1Giveback = computePercentiles(tp1Givebacks),
            postTp2Giveback = computePercentiles(tp2Givebacks),
            postSlOvershoot = computePercentiles(slOvershoots),
            givebackHistogram = buildHistogram(tp1Givebacks, 8),
            overshootHistogram = buildHistogram(slOvershoots, 8),
            scatterPoints = scatter
        )
    }

    fun percentile(values: List<Double>, p: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        if (sorted.size == 1) return sorted.first()
        val rank = ((p.coerceIn(0.0, 100.0) / 100.0) * (sorted.size - 1))
        val lo = rank.toInt().coerceIn(0, sorted.lastIndex)
        val hi = (lo + 1).coerceIn(0, sorted.lastIndex)
        val frac = rank - lo
        return sorted[lo] + (sorted[hi] - sorted[lo]) * frac
    }

    fun computePercentiles(values: List<Double>): PercentileStats {
        if (values.isEmpty()) return PercentileStats(0, 0.0, 0.0, 0.0, 0.0, 0.0)
        return PercentileStats(
            sampleCount = values.size,
            p50 = round2(percentile(values, 50.0)),
            p75 = round2(percentile(values, 75.0)),
            p90 = round2(percentile(values, 90.0)),
            avg = round2(values.average()),
            max = round2(values.maxOrNull() ?: 0.0)
        )
    }

    fun buildHistogram(values: List<Double>, binCount: Int = 8): List<HistogramBin> {
        if (values.isEmpty()) return emptyList()
        val minV = 0.0
        val p95 = percentile(values, 95.0)
        val maxV = max(p95, values.maxOrNull() ?: 0.0).coerceAtLeast(1.0)
        val bins = binCount.coerceIn(4, 12)
        val step = maxV / bins
        val counts = IntArray(bins)
        for (v in values) {
            val idx = ((v - minV) / step).toInt().coerceIn(0, bins - 1)
            counts[idx]++
        }
        return List(bins) { i ->
            val lo = round2(minV + i * step)
            val hi = round2(minV + (i + 1) * step)
            HistogramBin(
                label = "${formatCompact(lo)}–${formatCompact(hi)}",
                minVal = lo,
                maxVal = hi,
                count = counts[i]
            )
        }
    }

    private fun formatCompact(v: Double): String =
        if (v >= 100.0) v.roundToInt().toString()
        else if (v >= 10.0) String.format(Locale.US, "%.1f", v)
        else String.format(Locale.US, "%.2f", v)
}
