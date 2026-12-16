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

    // -------------------------------------------------------------------------
    // Market Session Hours & Battery-Saving Closed-Market Deferral
    // -------------------------------------------------------------------------

    const val POST_CLOSE_GRACE_MINUTES: Long = 5L

    data class MarketSessionStatus(
        val isOpen: Boolean,
        val nextOpenAt: Instant? = null,
        val lastCloseAt: Instant? = null,
        val marketKey: String = "CRYPTO",
        val label: String = "Market open"
    )

    /**
     * Evaluates whether the trading venue for [category]/[symbol]/[optionType] is currently open
     * (including a 5-minute post-close grace window so final closing candles are always verified).
     *
     * - Crypto: 24/7 always open
     * - NSE Index/Stock Options: Mon–Fri 09:15–15:30 IST (+5m grace => 15:35 IST)
     * - MCX Commodities: Mon–Fri 09:00–23:55 IST (+5m grace => 23:59:59 IST)
     * - Forex: Sun 22:00 UTC → Fri 22:00 UTC (+5m grace => Fri 22:05 UTC)
     */
    fun marketSessionStatus(
        now: Instant,
        category: String?,
        symbol: String?,
        optionType: String?
    ): MarketSessionStatus {
        val catKey = DefaultRulesEngine.normalizeSlCategory(category, symbol, optionType)
        return when (catKey) {
            "OPTIONS", "STOCK_OPTIONS" -> {
                val ist = now.atZone(IST_ZONE)
                val dow = ist.dayOfWeek
                val isWeekday = dow != java.time.DayOfWeek.SATURDAY && dow != java.time.DayOfWeek.SUNDAY
                val openTime = LocalTime.of(9, 15)
                val closeWithGrace = LocalTime.of(15, 30).plusMinutes(POST_CLOSE_GRACE_MINUTES)
                val localTime = ist.toLocalTime()
                if (isWeekday && !localTime.isBefore(openTime) && !localTime.isAfter(closeWithGrace)) {
                    MarketSessionStatus(isOpen = true, marketKey = "NSE", label = "NSE open")
                } else {
                    val todayDate = ist.toLocalDate()
                    val nextOpenDate = when {
                        isWeekday && localTime.isBefore(openTime) -> todayDate
                        else -> nextWeekday(todayDate.plusDays(1))
                    }
                    val lastCloseDate = when {
                        isWeekday && localTime.isAfter(closeWithGrace) -> todayDate
                        else -> previousWeekday(todayDate.minusDays(1))
                    }
                    val nextOpen = nextOpenDate.atTime(9, 16).atZone(IST_ZONE).toInstant()
                    val lastClose = lastCloseDate.atTime(15, 30).atZone(IST_ZONE).toInstant()
                    MarketSessionStatus(
                        isOpen = false,
                        nextOpenAt = nextOpen,
                        lastCloseAt = lastClose,
                        marketKey = "NSE",
                        label = "NSE closed (opens ${formatIstCutoff(nextOpen)})"
                    )
                }
            }

            "MCX" -> {
                val ist = now.atZone(IST_ZONE)
                val dow = ist.dayOfWeek
                val isWeekday = dow != java.time.DayOfWeek.SATURDAY && dow != java.time.DayOfWeek.SUNDAY
                val openTime = LocalTime.of(9, 0)
                val localTime = ist.toLocalTime()
                if (isWeekday && !localTime.isBefore(openTime)) {
                    MarketSessionStatus(isOpen = true, marketKey = "MCX", label = "MCX open")
                } else {
                    val todayDate = ist.toLocalDate()
                    val nextOpenDate = when {
                        isWeekday && localTime.isBefore(openTime) -> todayDate
                        else -> nextWeekday(todayDate.plusDays(1))
                    }
                    val lastCloseDate = previousWeekday(todayDate.minusDays(1))
                    val nextOpen = nextOpenDate.atTime(9, 1).atZone(IST_ZONE).toInstant()
                    val lastClose = lastCloseDate.atTime(23, 55).atZone(IST_ZONE).toInstant()
                    MarketSessionStatus(
                        isOpen = false,
                        nextOpenAt = nextOpen,
                        lastCloseAt = lastClose,
                        marketKey = "MCX",
                        label = "MCX closed (opens ${formatIstCutoff(nextOpen)})"
                    )
                }
            }

            "FOREX" -> {
                val utc = now.atZone(ZoneOffset.UTC)
                val dow = utc.dayOfWeek
                val t = utc.toLocalTime()
                val fridayCloseGrace = LocalTime.of(22, 0).plusMinutes(POST_CLOSE_GRACE_MINUTES)
                val sundayOpen = LocalTime.of(22, 0)
                val isClosed = when (dow) {
                    java.time.DayOfWeek.SATURDAY -> true
                    java.time.DayOfWeek.FRIDAY -> t.isAfter(fridayCloseGrace)
                    java.time.DayOfWeek.SUNDAY -> t.isBefore(sundayOpen)
                    else -> false
                }
                if (!isClosed) {
                    MarketSessionStatus(isOpen = true, marketKey = "FOREX", label = "Forex open")
                } else {
                    val daysToSunday = when (dow) {
                        java.time.DayOfWeek.FRIDAY -> 2L
                        java.time.DayOfWeek.SATURDAY -> 1L
                        else -> 0L
                    }
                    val sundayDate = utc.toLocalDate().plusDays(daysToSunday)
                    val fridayDate = sundayDate.minusDays(2)
                    val nextOpen = sundayDate.atTime(22, 1).atZone(ZoneOffset.UTC).toInstant()
                    val lastClose = fridayDate.atTime(22, 0).atZone(ZoneOffset.UTC).toInstant()
                    MarketSessionStatus(
                        isOpen = false,
                        nextOpenAt = nextOpen,
                        lastCloseAt = lastClose,
                        marketKey = "FOREX",
                        label = "Forex weekend close (opens ${formatIstCutoff(nextOpen)})"
                    )
                }
            }

            else -> MarketSessionStatus(isOpen = true, marketKey = "CRYPTO", label = "Crypto 24/7")
        }
    }

    /**
     * Returns true when a signal needs one final catch-up check after market close because it
     * originated before the last market close and hasn't been verified after close yet.
     */
    fun needsPostCloseCatchUp(
        session: MarketSessionStatus,
        signalStart: Instant,
        lastVerifiedAt: Instant?
    ): Boolean {
        if (session.isOpen) return false
        val lastClose = session.lastCloseAt ?: return false
        if (!signalStart.isBefore(lastClose)) return false
        return lastVerifiedAt == null || lastVerifiedAt.isBefore(lastClose)
    }

    /**
     * Pushes [candidateNext] forward to the next market open (+ deterministic jitter) if
     * [candidateNext] lands inside a closed-market window.
     */
    fun deferIfMarketClosed(
        candidateNext: Instant,
        category: String?,
        symbol: String?,
        optionType: String?,
        stableId: Long = 0L
    ): Instant {
        val status = marketSessionStatus(candidateNext, category, symbol, optionType)
        if (status.isOpen || status.nextOpenAt == null) return candidateNext
        val jitter = deterministicJitterSeconds(stableId)
        val deferred = status.nextOpenAt.plusSeconds(jitter)
        return if (deferred.isAfter(candidateNext)) deferred else candidateNext
    }

    private fun nextWeekday(start: LocalDate): LocalDate {
        var d = start
        while (d.dayOfWeek == java.time.DayOfWeek.SATURDAY || d.dayOfWeek == java.time.DayOfWeek.SUNDAY) {
            d = d.plusDays(1)
        }
        return d
    }

    private fun previousWeekday(start: LocalDate): LocalDate {
        var d = start
        while (d.dayOfWeek == java.time.DayOfWeek.SATURDAY || d.dayOfWeek == java.time.DayOfWeek.SUNDAY) {
            d = d.minusDays(1)
        }
        return d
    }
}
