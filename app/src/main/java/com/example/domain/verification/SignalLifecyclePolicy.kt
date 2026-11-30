package com.example.domain.verification

import com.example.domain.parser.DefaultRulesEngine
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Shared signal entry-validity and auto-monitoring lifecycle rules across all 5 categories
 * (Index Options, Stock Options, MCX, Forex, and Crypto):
 *
 * 1. Entry Validity Cutoff:
 *    - Untriggered entries stay valid for at most [entryExpiryHours] (default 6h), AND for
 *      session-based Indian markets (Index Options / Stock Options -> 15:30 IST, MCX -> 23:55 IST)
 *      never carry past the same trading day's close.
 *    - If entry is not hit before the cutoff, the trade auto-closes as `entry_not_hit`.
 * 2. Auto-Monitoring Recency Window:
 *    - Automatic background monitoring runs for same-day active signals (plus 24h Forex/Crypto
 *      signals still inside their active entry window across midnight).
 *    - Older previous-day signals are tagged `manual_required` so they are fetched and parsed
 *      normally without burning automatic API calls, and can be filtered and verified manually.
 */
object SignalLifecyclePolicy {

    const val DEFAULT_ENTRY_EXPIRY_HOURS: Long = 6L
    val IST_ZONE: ZoneOffset = ZoneOffset.ofHoursMinutes(5, 30)

    private val IST_CUTOFF_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("dd MMM HH:mm 'IST'", Locale.US).withZone(IST_ZONE)

    fun entryValidUntil(
        signalStart: Instant,
        category: String?,
        symbol: String?,
        optionType: String?,
        entryExpiryHours: Long = DEFAULT_ENTRY_EXPIRY_HOURS
    ): Instant {
        val safeHours = entryExpiryHours.coerceIn(1L, 48L)
        val durationCap = signalStart.plus(Duration.ofHours(safeHours))
        val catKey = DefaultRulesEngine.normalizeSlCategory(category, symbol, optionType)
        val sigIst = signalStart.atZone(IST_ZONE)
        val sigDate = sigIst.toLocalDate()
        val endOfDayIst = sigDate.atTime(23, 59, 59).atZone(IST_ZONE).toInstant()

        return when (catKey) {
            "OPTIONS", "STOCK_OPTIONS" -> {
                val closeIst = sigDate.atTime(LocalTime.of(15, 30)).atZone(IST_ZONE).toInstant()
                val sameDayCap = if (signalStart.isBefore(closeIst)) closeIst else endOfDayIst
                if (sameDayCap.isBefore(durationCap)) sameDayCap else durationCap
            }
            "MCX" -> {
                val closeIst = sigDate.atTime(LocalTime.of(23, 55)).atZone(IST_ZONE).toInstant()
                val sameDayCap = if (signalStart.isBefore(closeIst)) closeIst else endOfDayIst
                if (sameDayCap.isBefore(durationCap)) sameDayCap else durationCap
            }
            else -> {
                // 24h markets (FOREX, CRYPTO): valid for configured hours (default 6h) from signal time
                durationCap
            }
        }
    }

    fun isEligibleForAutoMonitoring(
        signalStart: Instant,
        now: Instant = Instant.now(),
        category: String?,
        symbol: String?,
        optionType: String?,
        entryExpiryHours: Long = DEFAULT_ENTRY_EXPIRY_HOURS
    ): Boolean {
        val sigDateIst = signalStart.atZone(IST_ZONE).toLocalDate()
        val nowDateIst = now.atZone(IST_ZONE).toLocalDate()
        if (!sigDateIst.isBefore(nowDateIst)) {
            // Same IST calendar day (today) -> eligible for automatic monitoring
            return true
        }
        val catKey = DefaultRulesEngine.normalizeSlCategory(category, symbol, optionType)
        if (catKey == "FOREX" || catKey == "CRYPTO") {
            // Allow late-night 24h market signals to finish their active entry window across midnight
            val cutoff = entryValidUntil(signalStart, category, symbol, optionType, entryExpiryHours)
            return now.isBefore(cutoff)
        }
        // Indian session markets (Index Options, Stock Options, MCX) from previous days require manual verification
        return false
    }

    fun formatIstCutoff(instant: Instant): String = IST_CUTOFF_FMT.format(instant)
}
