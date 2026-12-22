package com.example.data.repository

import com.example.data.local.InboxStatsRawRow
import com.example.domain.parser.DefaultRulesEngine
import com.example.domain.verification.SignalLifecyclePolicy
import com.example.util.TimeUtils
import java.time.LocalDate
import java.util.Locale

data class InboxDailyHeatmapBucket(
    val date: String,
    val totalMessages: Int,
    val validSignals: Int,
    val wins: Int,
    val losses: Int,
    val breakeven: Int,
    val entryHit: Int,
    val entryNotHit: Int,
    val netPnlInr: Double,
    val netPnlUsd: Double,
    val winRate: Double?,
    val bucket: String // "empty" | "loss_heavy" | "loss_light" | "mixed" | "win_light" | "win_heavy"
)

data class InboxChannelStats(
    val channel: String,
    val category: String,
    val days: Int,
    val totalMessages: Int,
    val validSignals: Int,
    val needsReviewCount: Int,
    val teaserLinkedCount: Int,
    val unparsedCount: Int,
    val duplicatesCount: Int,
    val entryHitCount: Int,
    val entryNotHitCount: Int,
    val pendingCount: Int,
    val missedExpiredCount: Int,
    val tp1Hits: Int,
    val tp2Hits: Int,
    val tp3Hits: Int,
    val slHits: Int,
    val breakevenCount: Int,
    val activeCount: Int,
    val winsCount: Int,
    val lossesCount: Int,
    val resolvedCount: Int,
    val winRate: Double,
    val netPnlInr: Double,
    val netPnlUsd: Double,
    val dailyHeatmap: List<InboxDailyHeatmapBucket>
)

object InboxStatsAggregator {

    private val ENTRY_NOT_HIT_STATUSES = setOf(
        "entry_not_hit", "missed_entry_tp", "missed_entry_sl", "expired"
    )
    private val PENDING_ENTRY_STATUSES = setOf(
        "pending", "awaiting_market_data", "waiting_setup", "scheduled"
    )
    private val BREAKEVEN_STATUSES = setOf(
        "breakeven_closed", "missed_reentry"
    )

    fun classifyHeatmapBucket(wins: Int, losses: Int, breakeven: Int): String {
        val totalResolved = wins + losses + breakeven
        if (totalResolved <= 0) return "empty"
        val decided = wins + losses
        if (decided <= 0) return "mixed"
        val ratio = wins.toDouble() / decided.toDouble()
        return when {
            wins > losses && wins >= 2 && ratio >= 0.75 -> "win_heavy"
            wins > losses -> "win_light"
            wins == losses -> "mixed"
            losses > wins && losses >= 2 && ratio <= 0.25 -> "loss_heavy"
            else -> "loss_light"
        }
    }

    fun computeChannelStats(
        channel: String,
        category: String,
        rows: List<InboxStatsRawRow>,
        days: Int = 90,
        todayIst: LocalDate = SignalLifecyclePolicy.todayIst()
    ): InboxChannelStats {
        val clampedDays = days.coerceIn(7, 365)
        val startDate = todayIst.minusDays((clampedDays - 1).toLong())

        var totalMessages = 0
        var validSignals = 0
        var needsReviewCount = 0
        var teaserLinkedCount = 0
        var unparsedCount = 0
        var duplicatesCount = 0

        var entryHitCount = 0
        var entryNotHitCount = 0
        var pendingCount = 0
        var missedExpiredCount = 0

        var tp1Hits = 0
        var tp2Hits = 0
        var tp3Hits = 0
        var slHits = 0
        var breakevenCount = 0
        var activeCount = 0
        var winsCount = 0
        var lossesCount = 0
        var netPnlInr = 0.0
        var netPnlUsd = 0.0

        data class DayAccum(
            var totalMessages: Int = 0,
            var validSignals: Int = 0,
            var wins: Int = 0,
            var losses: Int = 0,
            var breakeven: Int = 0,
            var entryHit: Int = 0,
            var entryNotHit: Int = 0,
            var netPnlInr: Double = 0.0,
            var netPnlUsd: Double = 0.0
        )

        val dailyMap = linkedMapOf<LocalDate, DayAccum>()
        for (i in 0 until clampedDays) {
            dailyMap[startDate.plusDays(i.toLong())] = DayAccum()
        }

        for (row in rows) {
            totalMessages++
            val rowDate = TimeUtils.notificationInstant(row.notificationTime, row.receivedAt)
                .atZone(SignalLifecyclePolicy.IST_ZONE)
                .toLocalDate()
            val dayAcc = if (!rowDate.isBefore(startDate) && !rowDate.isAfter(todayIst)) dailyMap[rowDate] else null
            dayAcc?.let { it.totalMessages++ }

            val dupReason = row.duplicateReason.orEmpty()
            val isTeaserRef = dupReason.startsWith("teaser_reference:", ignoreCase = true)
            val isDup = row.isDuplicate == 1
            if (isDup && !isTeaserRef) {
                duplicatesCount++
                continue
            }

            val pStatus = row.parsingStatus.orEmpty().lowercase(Locale.US)
            val reviewReq = row.manualReviewStatus.orEmpty().equals("required", ignoreCase = true)
            val vStatus = row.verificationStatus.orEmpty().lowercase(Locale.US)
            val fResult = row.finalResult.orEmpty().lowercase(Locale.US)

            if (pStatus == "teaser_linked" || isTeaserRef) {
                teaserLinkedCount++
                continue
            }
            if (pStatus == "needs_review" || reviewReq || vStatus == "manual_review") {
                needsReviewCount++
                continue
            }
            if (pStatus !in setOf("parsed", "manually_corrected")) {
                unparsedCount++
                continue
            }

            validSignals++
            dayAcc?.let { it.validSignals++ }

            val maxTp = row.maxTpHit
            val isWin = vStatus == "target_hit" || fResult == "target_hit" || maxTp >= 1
            val isPureLoss = !isWin && (vStatus == "stop_loss_hit" || fResult == "stop_loss_hit")
            val isBreakeven = !isWin && !isPureLoss && (vStatus in BREAKEVEN_STATUSES || fResult == "breakeven_exit")

            val hasEntryHit = !row.entryHitAt.isNullOrBlank() ||
                isWin ||
                isPureLoss ||
                isBreakeven ||
                vStatus in setOf("entry_hit", "breakeven_waiting", "closed_by_sl_after_tp") ||
                row.closedBySlAfterTp == 1

            if (hasEntryHit) {
                entryHitCount++
                dayAcc?.let { it.entryHit++ }
            } else if (vStatus in ENTRY_NOT_HIT_STATUSES) {
                entryNotHitCount++
                missedExpiredCount++
                dayAcc?.let { it.entryNotHit++ }
            } else if (vStatus in PENDING_ENTRY_STATUSES || vStatus.isBlank()) {
                entryNotHitCount++
                pendingCount++
                dayAcc?.let { it.entryNotHit++ }
            } else {
                entryNotHitCount++
                dayAcc?.let { it.entryNotHit++ }
            }

            if (maxTp >= 1 || isWin) tp1Hits++
            if (maxTp >= 2) tp2Hits++
            if (maxTp >= 3) tp3Hits++

            val effectivePnl = when {
                isWin && maxTp >= 1 && row.tp1PnlAmount != 0.0 -> row.tp1PnlAmount
                isWin -> row.pnlAmount
                isPureLoss && row.slPnlAmount != 0.0 -> row.slPnlAmount
                isPureLoss -> row.pnlAmount
                isBreakeven -> 0.0
                else -> 0.0
            }
            val isUsd = row.pnlCurrency.orEmpty().trim().equals("USD", ignoreCase = true)

            if (isWin) {
                winsCount++
                dayAcc?.let { it.wins++ }
            } else if (isPureLoss) {
                slHits++
                lossesCount++
                dayAcc?.let { it.losses++ }
            } else if (isBreakeven) {
                breakevenCount++
                dayAcc?.let { it.breakeven++ }
            } else if (vStatus in setOf("entry_hit", "breakeven_waiting", "pending", "awaiting_market_data", "scheduled")) {
                activeCount++
            }

            if (isWin || isPureLoss) {
                if (isUsd) {
                    netPnlUsd += effectivePnl
                    dayAcc?.let { it.netPnlUsd += effectivePnl }
                } else {
                    netPnlInr += effectivePnl
                    dayAcc?.let { it.netPnlInr += effectivePnl }
                }
            }
        }

        val resolvedCount = winsCount + lossesCount + breakevenCount
        val decidedCount = winsCount + lossesCount
        val winRate = if (decidedCount > 0) {
            DefaultRulesEngine.roundValue(100.0 * winsCount / decidedCount.toDouble(), 1)
        } else 0.0

        val heatmap = dailyMap.entries.map { (date, acc) ->
            val dayDecided = acc.wins + acc.losses
            val dayWr = if (dayDecided > 0) {
                DefaultRulesEngine.roundValue(100.0 * acc.wins / dayDecided.toDouble(), 1)
            } else null
            InboxDailyHeatmapBucket(
                date = date.toString(),
                totalMessages = acc.totalMessages,
                validSignals = acc.validSignals,
                wins = acc.wins,
                losses = acc.losses,
                breakeven = acc.breakeven,
                entryHit = acc.entryHit,
                entryNotHit = acc.entryNotHit,
                netPnlInr = DefaultRulesEngine.roundValue(acc.netPnlInr, 2),
                netPnlUsd = DefaultRulesEngine.roundValue(acc.netPnlUsd, 2),
                winRate = dayWr,
                bucket = classifyHeatmapBucket(acc.wins, acc.losses, acc.breakeven)
            )
        }

        return InboxChannelStats(
            channel = channel,
            category = category,
            days = clampedDays,
            totalMessages = totalMessages,
            validSignals = validSignals,
            needsReviewCount = needsReviewCount,
            teaserLinkedCount = teaserLinkedCount,
            unparsedCount = unparsedCount,
            duplicatesCount = duplicatesCount,
            entryHitCount = entryHitCount,
            entryNotHitCount = entryNotHitCount,
            pendingCount = pendingCount,
            missedExpiredCount = missedExpiredCount,
            tp1Hits = tp1Hits,
            tp2Hits = tp2Hits,
            tp3Hits = tp3Hits,
            slHits = slHits,
            breakevenCount = breakevenCount,
            activeCount = activeCount,
            winsCount = winsCount,
            lossesCount = lossesCount,
            resolvedCount = resolvedCount,
            winRate = winRate,
            netPnlInr = DefaultRulesEngine.roundValue(netPnlInr, 2),
            netPnlUsd = DefaultRulesEngine.roundValue(netPnlUsd, 2),
            dailyHeatmap = heatmap
        )
    }
}
