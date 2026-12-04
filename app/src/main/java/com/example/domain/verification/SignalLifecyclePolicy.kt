package com.example.domain.verification

import com.example.domain.parser.DefaultRulesEngine
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Shared signal entry-validity, IST day-boundary, and auto-monitoring lifecycle rules across
 * all 5 categories (Index Options, Stock Options, MCX, Forex, and Crypto):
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
 * 3. Trade Auto-Monitoring Closure Window:
 *    - Active monitored trades stop auto-monitoring and close once they reach
 *      [DEFAULT_TRADE_MONITOR_DAYS] (default 2 days, configurable 1..30 days).
 * 4. Present-Day IST Calendar Window:
 *    - Recent Signals and Today filters use the IST (UTC+05:30) calendar day boundaries.
 */
object SignalLifecyclePolicy {

    const val DEFAULT_ENTRY_EXPIRY_HOURS: Long = 6L
    const val DEFAULT_TRADE_MONITOR_DAYS: Long = 2L
    const val MAX_TRADE_MONITOR_DAYS: Long = 30L
    const val MAX_SCHEDULE_JITTER_SECONDS: Long = 20L
    val IST_ZONE: ZoneOffset = ZoneOffset.ofHoursMinutes(5, 30)

    /**
     * Returns a deterministic per-signal/schedule jitter offset in `[0, maxJitterSeconds]`
     * using a SplitMix64 bit-mixer so sequential IDs spread evenly without altering the
     * 15m/60m base verification cadence.
     */
    fun deterministicJitterSeconds(
        stableId: Long,
        maxJitterSeconds: Long = MAX_SCHEDULE_JITTER_SECONDS
    ): Long {
        if (maxJitterSeconds <= 0L) return 0L
        var x = stableId * 0x9E3779B97F4A7C15uL.toLong()
        x = (x xor (x ushr 30)) * 0xBF58476D1CE4E5B9uL.toLong()
        x = (x xor (x ushr 27)) * 0x94D049BB133111EBuL.toLong()
        x = x xor (x ushr 31)
        val mod = maxJitterSeconds + 1L
        return ((x % mod) + mod) % mod
    }

    private val IST_CUTOFF_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("dd MMM HH:mm 'IST'", Locale.US).withZone(IST_ZONE)
    private val IST_TIME_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("hh:mm a 'IST'", Locale.US).withZone(IST_ZONE)
    private val IST_DATE_LABEL_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("dd MMM", Locale.US)

    fun todayIst(now: Instant = Instant.now()): LocalDate = now.atZone(IST_ZONE).toLocalDate()

    fun istDayBoundsUtc(dateIst: LocalDate): Pair<Instant, Instant> {
        val start = dateIst.atStartOfDay(IST_ZONE).toInstant()
        val end = dateIst.plusDays(1).atStartOfDay(IST_ZONE).toInstant()
        return start to end
    }

    fun isOnIstDate(instant: Instant, dateIst: LocalDate): Boolean =
        instant.atZone(IST_ZONE).toLocalDate() == dateIst

    fun resolveTradeMonitorDays(settings: Map<String, String>): Long =
        resolveTradeMonitorDays(settings["verification_expiry_days"])

    fun resolveTradeMonitorDays(daysValue: String?): Long =
        daysValue?.trim()?.toLongOrNull()?.coerceIn(1L, MAX_TRADE_MONITOR_DAYS) ?: DEFAULT_TRADE_MONITOR_DAYS

    fun tradeMonitorUntil(
        signalStart: Instant,
        monitorDays: Long = DEFAULT_TRADE_MONITOR_DAYS
    ): Instant {
        val safeDays = monitorDays.coerceIn(1L, MAX_TRADE_MONITOR_DAYS)
        return signalStart.plus(Duration.ofDays(safeDays))
    }

    /**
     * Retroactively enforces the configured day limit against any pre-existing schedule whose
     * stored `expiresAt` was written with an older longer window (e.g. legacy 7-day / 168h).
     */
    fun effectiveExpiresAt(
        signalStart: Instant,
        storedExpiresAt: Instant?,
        monitorDays: Long = DEFAULT_TRADE_MONITOR_DAYS
    ): Instant {
        val configuredCap = tradeMonitorUntil(signalStart, monitorDays)
        return if (storedExpiresAt != null && storedExpiresAt.isBefore(configuredCap)) {
            storedExpiresAt
        } else {
            configuredCap
        }
    }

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

    fun formatIstTime(instant: Instant): String = IST_TIME_FMT.format(instant)

    fun formatIstDateLabel(dateIst: LocalDate): String = IST_DATE_LABEL_FMT.format(dateIst)
}
