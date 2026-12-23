package com.example.data.repository

import com.example.data.provider.ProviderError
import com.example.util.TimeUtils
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Coroutine-safe per-provider/per-slot request pacer to prevent bursting past broker rate limits
 * (Angel One 3 req/s historical & 1 req/s searchScrip, Twelve Data 8 credits/min/key, Binance light pacing).
 */
class ProviderRateLimiter(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val sleeper: suspend (Long) -> Unit = { ms -> delay(ms) }
) {
    private val mutex = Mutex()
    private val lastRequestMs = mutableMapOf<String, Long>()

    suspend fun acquire(bucketKey: String, minSpacingMs: Long) {
        if (minSpacingMs <= 0L) return
        var waitMs = 0L
        mutex.withLock {
            val now = clockMs()
            val last = lastRequestMs[bucketKey]
            if (last != null) {
                val elapsed = now - last
                if (elapsed < minSpacingMs) {
                    waitMs = minSpacingMs - elapsed
                }
            }
            lastRequestMs[bucketKey] = now + waitMs
        }
        if (waitMs > 0L) {
            sleeper(waitMs)
        }
    }

    suspend fun reset() {
        mutex.withLock {
            lastRequestMs.clear()
        }
    }

    companion object {
        const val ANGEL_HISTORICAL_SPACING_MS = 550L
        const val ANGEL_SEARCH_SPACING_MS = 1100L
        const val TWELVE_DATA_SPACING_MS = 8000L
        const val BINANCE_SPACING_MS = 120L
        const val FYERS_HISTORICAL_SPACING_MS = 1250L

        const val DEFAULT_RATE_LIMIT_RETRIES = 1
        const val DEFAULT_RATE_LIMIT_BACKOFF_MS = 1200L

        fun angelSlotBucket(slot: String): String = "angel_one:slot:${slot.lowercase(Locale.US)}"
        fun fyersSlotBucket(slot: String): String = "fyers:candles:${slot.lowercase(Locale.US)}"
    }
}

data class TwelveDataAccount(
    val slot: String, // "primary" or "backup"
    val apiKey: String
)

data class FyersAccount(
    val slot: String, // "primary" or "backup"
    val appId: String,
    val accessToken: String,
    val accessTokenGeneratedAt: String = "",
    val secretId: String = "",
    val totpSecret: String = "",
    val pin: String = "",
    val userId: String = "",
    val redirectUri: String = ""
) {
    val hasManualToken: Boolean get() = appId.isNotBlank() && accessToken.isNotBlank()
    val hasAutoLoginConfig: Boolean
        get() = appId.isNotBlank() &&
            secretId.isNotBlank() &&
            totpSecret.isNotBlank() &&
            pin.isNotBlank() &&
            userId.isNotBlank() &&
            redirectUri.isNotBlank()
    val isUsable: Boolean get() = hasManualToken || hasAutoLoginConfig

    fun toSecretsMap(): Map<String, String> = buildMap {
        if (appId.isNotBlank()) put("app_id", appId)
        if (accessToken.isNotBlank()) put("access_token", accessToken)
        if (accessTokenGeneratedAt.isNotBlank()) put("access_token_generated_at", accessTokenGeneratedAt)
        if (secretId.isNotBlank()) put("secret_id", secretId)
        if (totpSecret.isNotBlank()) put("totp_secret", totpSecret)
        if (pin.isNotBlank()) put("pin", pin)
        if (userId.isNotBlank()) put("user_id", userId)
        if (redirectUri.isNotBlank()) put("redirect_uri", redirectUri)
    }
}

data class FyersSlotUsage(
    val slot: String,
    val minuteUsed: Int,
    val minuteLimit: Int,
    val dailyUsed: Int,
    val dailyLimit: Int
)

data class AngelOneSlotUsage(
    val slot: String,
    val minuteUsed: Int,
    val minuteLimit: Int,
    val dailyUsed: Int,
    val dailyLimit: Int
)

data class AngelOneAccount(
    val slot: String, // "primary" or "backup"
    val apiKey: String,
    val clientId: String,
    val password: String,
    val totpSecret: String
) {
    fun toSecretsMap(): Map<String, String> = mapOf(
        "api_key" to apiKey,
        "client_id" to clientId,
        "password" to password,
        "totp_secret" to totpSecret
    )
}

data class ProviderFailoverStatus(
    val backupConfigured: Boolean,
    val activeSlot: String, // "primary", "backup", "exhausted", "unconfigured"
    val configuredCount: Int,
    val failoverNote: String? = null
)

/**
 * Coordinates automatic Primary -> Backup failover, per-account rate-limit/quota cooldowns,
 * and empty-forward-range cooldowns (preventing repeated weekend/closed-market API calls).
 */
class ProviderFailoverManager(
    private val clock: () -> Instant = { Instant.now() },
    private val fyersMinuteLimit: Int = DEFAULT_FYERS_MINUTE_LIMIT,
    private val fyersDailyLimit: Int = DEFAULT_FYERS_DAILY_LIMIT,
    private val angelMinuteLimit: Int = DEFAULT_ANGEL_MINUTE_LIMIT,
    private val angelDailyLimit: Int = DEFAULT_ANGEL_DAILY_LIMIT
) {
    private data class SlotCooldown(
        val until: Instant,
        val category: String,
        val message: String
    )

    private val slotCooldowns = ConcurrentHashMap<String, SlotCooldown>()
    private val rateLimitStrikes = ConcurrentHashMap<String, Int>()
    private val emptyForwardCooldowns = ConcurrentHashMap<String, Instant>()

    private val fyersLock = Any()
    private val fyersMinuteTimestamps = mutableMapOf<String, ArrayDeque<Instant>>()
    private val fyersDailyCounts = mutableMapOf<String, Pair<java.time.LocalDate, Int>>()
    private val fyersAuthCooldowns = ConcurrentHashMap<String, SlotCooldown>()
    private val fyersAuthFailures = ConcurrentHashMap<String, Int>()

    private val angelLock = Any()
    private val angelMinuteTimestamps = mutableMapOf<String, ArrayDeque<Instant>>()
    private val angelDailyCounts = mutableMapOf<String, Pair<java.time.LocalDate, Int>>()

    private fun slotKey(provider: String, slot: String): String =
        "${provider.lowercase(Locale.US)}:${slot.lowercase(Locale.US)}"

    private fun forwardKey(provider: String, symbol: String): String =
        "${provider.lowercase(Locale.US)}:${symbol.trim().uppercase(Locale.US)}"

    fun twelveDataAccounts(secrets: Map<String, String>): List<TwelveDataAccount> {
        val list = mutableListOf<TwelveDataAccount>()
        secrets["api_key"]?.trim()?.takeIf { it.isNotEmpty() }?.let {
            list += TwelveDataAccount(SLOT_PRIMARY, it)
        }
        secrets["backup_api_key"]?.trim()?.takeIf { it.isNotEmpty() }?.let {
            list += TwelveDataAccount(SLOT_BACKUP, it)
        }
        return list
    }

    fun angelOneAccounts(secrets: Map<String, String>): List<AngelOneAccount> {
        val list = mutableListOf<AngelOneAccount>()
        val pKey = secrets["api_key"]?.trim().orEmpty()
        val pCid = secrets["client_id"]?.trim().orEmpty()
        val pPwd = secrets["password"]?.trim().orEmpty()
        val pTotp = secrets["totp_secret"]?.trim().orEmpty()
        if (pKey.isNotEmpty() && pCid.isNotEmpty() && pPwd.isNotEmpty() && pTotp.isNotEmpty()) {
            list += AngelOneAccount(SLOT_PRIMARY, pKey, pCid, pPwd, pTotp)
        }

        val bKey = secrets["backup_api_key"]?.trim().orEmpty()
        val bCid = secrets["backup_client_id"]?.trim().orEmpty()
        val bPwd = secrets["backup_password"]?.trim().orEmpty()
        val bTotp = secrets["backup_totp_secret"]?.trim().orEmpty()
        if (bKey.isNotEmpty() && bCid.isNotEmpty() && bPwd.isNotEmpty() && bTotp.isNotEmpty()) {
            list += AngelOneAccount(SLOT_BACKUP, bKey, bCid, bPwd, bTotp)
        }
        return list
    }

    fun fyersAccounts(secrets: Map<String, String>): List<FyersAccount> {
        val list = mutableListOf<FyersAccount>()
        val primary = FyersAccount(
            slot = SLOT_PRIMARY,
            appId = secrets["app_id"]?.trim().orEmpty(),
            accessToken = secrets["access_token"]?.trim().orEmpty(),
            accessTokenGeneratedAt = secrets["access_token_generated_at"]?.trim().orEmpty(),
            secretId = secrets["secret_id"]?.trim().orEmpty(),
            totpSecret = secrets["totp_secret"]?.trim().orEmpty(),
            pin = secrets["pin"]?.trim().orEmpty(),
            userId = (secrets["user_id"] ?: secrets["fy_id"])?.trim().orEmpty(),
            redirectUri = secrets["redirect_uri"]?.trim().orEmpty()
        )
        if (primary.isUsable) list += primary

        val backup = FyersAccount(
            slot = SLOT_BACKUP,
            appId = secrets["backup_app_id"]?.trim().orEmpty(),
            accessToken = secrets["backup_access_token"]?.trim().orEmpty(),
            accessTokenGeneratedAt = secrets["backup_access_token_generated_at"]?.trim().orEmpty(),
            secretId = secrets["backup_secret_id"]?.trim().orEmpty(),
            totpSecret = secrets["backup_totp_secret"]?.trim().orEmpty(),
            pin = secrets["backup_pin"]?.trim().orEmpty(),
            userId = (secrets["backup_user_id"] ?: secrets["backup_fy_id"])?.trim().orEmpty(),
            redirectUri = secrets["backup_redirect_uri"]?.trim().orEmpty()
        )
        if (backup.isUsable) list += backup
        return list
    }

    /**
     * FYERS daily access tokens expire at 06:30 AM IST. Returns true if [generatedAtIso]
     * is present and strictly earlier than the most recent 06:30 AM IST reset boundary.
     */
    fun isFyersTokenStale(generatedAtIso: String?, now: Instant = clock()): Boolean {
        if (generatedAtIso.isNullOrBlank()) return false
        val genAt = TimeUtils.parseUtcInstant(generatedAtIso) ?: return false
        val nowIst = now.atZone(IST_OFFSET)
        val todayResetIst = nowIst.toLocalDate().atTime(6, 30).atZone(IST_OFFSET).toInstant()
        val latestReset = if (!now.isBefore(todayResetIst)) {
            todayResetIst
        } else {
            nowIst.toLocalDate().minusDays(1).atTime(6, 30).atZone(IST_OFFSET).toInstant()
        }
        return genAt.isBefore(latestReset)
    }

    fun canAttemptFyersAuth(slot: String): ProviderError? {
        val normSlot = slot.lowercase(Locale.US)
        val cd = fyersAuthCooldowns[normSlot] ?: return null
        val now = clock()
        if (!now.isBefore(cd.until)) {
            fyersAuthCooldowns.remove(normSlot)
            return null
        }
        val secsLeft = Duration.between(now, cd.until).seconds.coerceAtLeast(1)
        return ProviderError(
            "FYERS ($normSlot) auto-login paused (${secsLeft}s auth backoff — ${cd.message})",
            httpCode = if (cd.category == "rate_limited") 429 else 401,
            category = cd.category
        )
    }

    fun recordFyersAuthSuccess(slot: String) {
        val normSlot = slot.lowercase(Locale.US)
        fyersAuthCooldowns.remove(normSlot)
        fyersAuthFailures.remove(normSlot)
        recordSlotSuccess("fyers", normSlot)
    }

    fun recordFyersAuthFailure(slot: String, category: String, message: String?) {
        val normSlot = slot.lowercase(Locale.US)
        val now = clock()
        val strikes = (fyersAuthFailures[normSlot] ?: 0) + 1
        fyersAuthFailures[normSlot] = strikes
        val backoff = when (strikes) {
            1 -> Duration.ofMinutes(2)
            2 -> Duration.ofMinutes(10)
            else -> Duration.ofMinutes(30)
        }
        fyersAuthCooldowns[normSlot] = SlotCooldown(
            until = now.plus(backoff),
            category = category,
            message = message?.take(220) ?: category
        )
    }

    fun hasBackupCredentials(provider: String, secrets: Map<String, String>): Boolean = when (provider) {
        "twelve_data" -> !secrets["backup_api_key"].isNullOrBlank()
        "angel_one" -> angelOneAccounts(secrets).any { it.slot == SLOT_BACKUP }
        "fyers" -> fyersAccounts(secrets).any { it.slot == SLOT_BACKUP }
        else -> false
    }

    /**
     * Enforces per-minute and per-day FYERS request budgets before sending an HTTP request.
     * Returns null when the request is permitted and recorded, or a [ProviderError] if the
     * local guard tripped (moving the slot into a safe cooldown without hitting FYERS's block).
     */
    fun checkAndRecordFyersRequest(slot: String): ProviderError? {
        val normSlot = slot.lowercase(Locale.US)
        val now = clock()
        synchronized(fyersLock) {
            if (isSlotCooledDown("fyers", normSlot)) {
                val msg = getSlotCooldownMessage("fyers", normSlot) ?: "FYERS ($normSlot) is in cooldown."
                return ProviderError(msg, 429, "rate_limited")
            }

            val istToday = now.atOffset(IST_OFFSET).toLocalDate()
            val (prevDate, prevDayCount) = fyersDailyCounts[normSlot] ?: (istToday to 0)
            val dailyUsed = if (prevDate == istToday) prevDayCount else 0
            if (dailyUsed >= fyersDailyLimit) {
                val until = nextIstMidnightCooldown(now)
                val msg = "FYERS ($normSlot) daily request cap ($dailyUsed/$fyersDailyLimit) reached; paused until IST midnight."
                slotCooldowns[slotKey("fyers", normSlot)] = SlotCooldown(until, "quota_exceeded", msg)
                return ProviderError(msg, 429, "quota_exceeded")
            }

            val q = fyersMinuteTimestamps.getOrPut(normSlot) { ArrayDeque() }
            val minuteFloor = now.minusSeconds(60)
            while (q.isNotEmpty() && q.first().isBefore(minuteFloor)) {
                q.removeFirst()
            }
            if (q.size >= fyersMinuteLimit) {
                val msg = "FYERS ($normSlot) per-minute guard (${q.size}/$fyersMinuteLimit req/min) triggered; pausing 65s to prevent API block."
                slotCooldowns[slotKey("fyers", normSlot)] = SlotCooldown(now.plusSeconds(65), "rate_limited", msg)
                return ProviderError(msg, 429, "rate_limited")
            }

            q.addLast(now)
            fyersDailyCounts[normSlot] = istToday to (dailyUsed + 1)
            return null
        }
    }

    fun getFyersSlotUsage(slot: String): FyersSlotUsage {
        val normSlot = slot.lowercase(Locale.US)
        val now = clock()
        synchronized(fyersLock) {
            val istToday = now.atOffset(IST_OFFSET).toLocalDate()
            val (prevDate, prevDayCount) = fyersDailyCounts[normSlot] ?: (istToday to 0)
            val dailyUsed = if (prevDate == istToday) prevDayCount else 0
            val q = fyersMinuteTimestamps[normSlot]
            val minuteUsed = if (q != null) {
                val minuteFloor = now.minusSeconds(60)
                while (q.isNotEmpty() && q.first().isBefore(minuteFloor)) {
                    q.removeFirst()
                }
                q.size
            } else 0
            return FyersSlotUsage(normSlot, minuteUsed, fyersMinuteLimit, dailyUsed, fyersDailyLimit)
        }
    }

    fun getFyersUsage(secrets: Map<String, String>): Map<String, Double> {
        val accounts = fyersAccounts(secrets)
        val slots = accounts.map { it.slot }.ifEmpty { listOf(SLOT_PRIMARY) }
        val usages = slots.map { getFyersSlotUsage(it) }
        val minuteUsed = usages.sumOf { it.minuteUsed }.toDouble()
        val minuteAllow = (fyersMinuteLimit * slots.size).toDouble()
        val dailyUsed = usages.sumOf { it.dailyUsed }.toDouble()
        val dailyAllow = (fyersDailyLimit * slots.size).toDouble()
        return mapOf(
            "daily_allowance" to dailyAllow,
            "daily_used" to dailyUsed,
            "daily_remaining" to maxOf(0.0, dailyAllow - dailyUsed),
            "minute_allowance" to minuteAllow,
            "minute_used" to minuteUsed,
            "minute_remaining" to maxOf(0.0, minuteAllow - minuteUsed),
            "configured_keys" to accounts.size.toDouble()
        )
    }

    /**
     * Enforces per-minute and per-day Angel One SmartAPI request budgets before sending an HTTP request.
     * Prevents triggering HTTP 403 ("Access denied because of exceeding access rate").
     */
    fun checkAndRecordAngelRequest(slot: String): ProviderError? {
        val normSlot = slot.lowercase(Locale.US)
        val now = clock()
        synchronized(angelLock) {
            if (isSlotCooledDown("angel_one", normSlot)) {
                val msg = getSlotCooldownMessage("angel_one", normSlot) ?: "Angel One ($normSlot) is in cooldown."
                return ProviderError(msg, 429, "rate_limited")
            }

            val istToday = now.atOffset(IST_OFFSET).toLocalDate()
            val (prevDate, prevDayCount) = angelDailyCounts[normSlot] ?: (istToday to 0)
            val dailyUsed = if (prevDate == istToday) prevDayCount else 0
            if (dailyUsed >= angelDailyLimit) {
                val until = nextIstMidnightCooldown(now)
                val msg = "Angel One ($normSlot) daily request cap ($dailyUsed/$angelDailyLimit) reached; paused until IST midnight."
                slotCooldowns[slotKey("angel_one", normSlot)] = SlotCooldown(until, "quota_exceeded", msg)
                return ProviderError(msg, 429, "quota_exceeded")
            }

            val q = angelMinuteTimestamps.getOrPut(normSlot) { ArrayDeque() }
            val minuteFloor = now.minusSeconds(60)
            while (q.isNotEmpty() && q.first().isBefore(minuteFloor)) {
                q.removeFirst()
            }
            if (q.size >= angelMinuteLimit) {
                val msg = "Angel One ($normSlot) per-minute guard (${q.size}/$angelMinuteLimit req/min) triggered; pausing 65s to prevent HTTP 403 block."
                slotCooldowns[slotKey("angel_one", normSlot)] = SlotCooldown(now.plusSeconds(65), "rate_limited", msg)
                return ProviderError(msg, 429, "rate_limited")
            }

            q.addLast(now)
            angelDailyCounts[normSlot] = istToday to (dailyUsed + 1)
            return null
        }
    }

    fun recordAngelRequest(slot: String) {
        val normSlot = slot.lowercase(Locale.US)
        val now = clock()
        synchronized(angelLock) {
            val istToday = now.atOffset(IST_OFFSET).toLocalDate()
            val (prevDate, prevDayCount) = angelDailyCounts[normSlot] ?: (istToday to 0)
            val dailyUsed = if (prevDate == istToday) prevDayCount else 0
            val q = angelMinuteTimestamps.getOrPut(normSlot) { ArrayDeque() }
            val minuteFloor = now.minusSeconds(60)
            while (q.isNotEmpty() && q.first().isBefore(minuteFloor)) {
                q.removeFirst()
            }
            q.addLast(now)
            angelDailyCounts[normSlot] = istToday to (dailyUsed + 1)
        }
    }

    fun getAngelSlotUsage(slot: String): AngelOneSlotUsage {
        val normSlot = slot.lowercase(Locale.US)
        val now = clock()
        synchronized(angelLock) {
            val istToday = now.atOffset(IST_OFFSET).toLocalDate()
            val (prevDate, prevDayCount) = angelDailyCounts[normSlot] ?: (istToday to 0)
            val dailyUsed = if (prevDate == istToday) prevDayCount else 0
            val q = angelMinuteTimestamps[normSlot]
            val minuteUsed = if (q != null) {
                val minuteFloor = now.minusSeconds(60)
                while (q.isNotEmpty() && q.first().isBefore(minuteFloor)) {
                    q.removeFirst()
                }
                q.size
            } else 0
            return AngelOneSlotUsage(normSlot, minuteUsed, angelMinuteLimit, dailyUsed, angelDailyLimit)
        }
    }

    fun getAngelOneUsage(secrets: Map<String, String>): Map<String, Double> {
        val accounts = angelOneAccounts(secrets)
        val slots = accounts.map { it.slot }.ifEmpty { listOf(SLOT_PRIMARY) }
        val usages = slots.map { getAngelSlotUsage(it) }
        val minuteUsed = usages.sumOf { it.minuteUsed }.toDouble()
        val minuteAllow = (angelMinuteLimit * slots.size).toDouble()
        val dailyUsed = usages.sumOf { it.dailyUsed }.toDouble()
        val dailyAllow = (angelDailyLimit * slots.size).toDouble()
        return mapOf(
            "daily_allowance" to dailyAllow,
            "daily_used" to dailyUsed,
            "daily_remaining" to maxOf(0.0, dailyAllow - dailyUsed),
            "minute_allowance" to minuteAllow,
            "minute_used" to minuteUsed,
            "minute_remaining" to maxOf(0.0, minuteAllow - minuteUsed),
            "configured_keys" to accounts.size.toDouble()
        )
    }

    private fun nextIstMidnightCooldown(now: Instant): Instant {
        val nextIstMidnight = now.atOffset(IST_OFFSET)
            .toLocalDate()
            .plusDays(1)
            .atStartOfDay()
            .toInstant(IST_OFFSET)
        val minWait = now.plus(Duration.ofMinutes(30))
        return if (nextIstMidnight.isAfter(minWait)) nextIstMidnight else minWait
    }

    fun isSlotCooledDown(provider: String, slot: String): Boolean {
        val key = slotKey(provider, slot)
        val cd = slotCooldowns[key] ?: return false
        val now = clock()
        if (!now.isBefore(cd.until)) {
            slotCooldowns.remove(key)
            return false
        }
        return true
    }

    fun getSlotCooldownMessage(provider: String, slot: String): String? {
        val key = slotKey(provider, slot)
        val cd = slotCooldowns[key] ?: return null
        val now = clock()
        if (!now.isBefore(cd.until)) {
            slotCooldowns.remove(key)
            return null
        }
        return cd.message
    }

    fun shouldFailover(category: String, httpCode: Int?): Boolean {
        if (category in setOf("quota_exceeded", "rate_limited", "auth_error", "plan_restricted")) return true
        if (httpCode != null && httpCode != 404 && (httpCode == 429 || httpCode == 401 || httpCode == 403 || httpCode >= 500)) return true
        return false
    }

    fun recordSlotSuccess(provider: String, slot: String) {
        val key = slotKey(provider, slot)
        slotCooldowns.remove(key)
        rateLimitStrikes.remove(key)
    }

    fun recordSlotFailure(provider: String, slot: String, category: String, httpCode: Int?, message: String?) {
        val now = clock()
        val key = slotKey(provider, slot)
        val normProvider = provider.lowercase(Locale.US)
        val until: Instant? = when {
            category == "quota_exceeded" -> {
                if (normProvider == "fyers") {
                    nextIstMidnightCooldown(now)
                } else {
                    // Daily credit limits (e.g. Twelve Data 800/day) reset at UTC midnight
                    val nextUtcMidnight = now.atOffset(ZoneOffset.UTC)
                        .toLocalDate()
                        .plusDays(1)
                        .atStartOfDay()
                        .toInstant(ZoneOffset.UTC)
                    val minWait = now.plus(Duration.ofMinutes(15))
                    if (nextUtcMidnight.isAfter(minWait)) nextUtcMidnight else minWait
                }
            }
            category == "rate_limited" || httpCode == 429 -> {
                val strikes = (rateLimitStrikes[key] ?: 0) + 1
                rateLimitStrikes[key] = strikes
                when (normProvider) {
                    "fyers" -> {
                        // FYERS blocks accounts for the rest of the day on repeated per-minute breaches:
                        // escalate rapidly 2m -> 10m -> next IST midnight.
                        when (strikes) {
                            1 -> now.plus(Duration.ofMinutes(2))
                            2 -> now.plus(Duration.ofMinutes(10))
                            else -> nextIstMidnightCooldown(now)
                        }
                    }
                    "angel_one" -> {
                        val backoff = when (strikes) {
                            1 -> Duration.ofSeconds(60)
                            2 -> Duration.ofMinutes(3)
                            3 -> Duration.ofMinutes(10)
                            else -> Duration.ofMinutes(15)
                        }
                        now.plus(backoff)
                    }
                    else -> {
                        val backoff = when (strikes) {
                            1 -> Duration.ofSeconds(65)
                            2 -> Duration.ofMinutes(2)
                            else -> Duration.ofMinutes(5)
                        }
                        now.plus(backoff)
                    }
                }
            }
            category !in setOf("plan_restricted", "invalid_symbol") &&
                (category == "auth_error" || httpCode == 401 || httpCode == 403) -> {
                // Broken API key/login — pause this slot for 15m so backup takes traffic cleanly
                now.plus(Duration.ofMinutes(15))
            }
            else -> null
        }
        if (until != null) {
            slotCooldowns[key] = SlotCooldown(
                until = until,
                category = category,
                message = message?.take(220) ?: category
            )
        }
    }

    fun resetProvider(provider: String) {
        val pKey = slotKey(provider, SLOT_PRIMARY)
        val bKey = slotKey(provider, SLOT_BACKUP)
        slotCooldowns.remove(pKey)
        slotCooldowns.remove(bKey)
        rateLimitStrikes.remove(pKey)
        rateLimitStrikes.remove(bKey)
        if (provider.equals("fyers", ignoreCase = true)) {
            synchronized(fyersLock) {
                fyersMinuteTimestamps.clear()
                fyersDailyCounts.clear()
            }
            fyersAuthCooldowns.clear()
            fyersAuthFailures.clear()
        }
        val prefix = "${provider.lowercase(Locale.US)}:"
        emptyForwardCooldowns.keys.filter { it.startsWith(prefix) }.forEach { emptyForwardCooldowns.remove(it) }
    }

    /**
     * Returns the earliest cooldown expiry [Instant] if ALL configured accounts for [provider]
     * are currently in cooldown, or null if at least one account is ready (or none are configured).
     */
    fun getProviderCooldownExpiry(provider: String, secrets: Map<String, String>): Instant? {
        val slots: List<String> = when (provider.lowercase(Locale.US)) {
            "twelve_data" -> twelveDataAccounts(secrets).map { it.slot }
            "angel_one" -> angelOneAccounts(secrets).map { it.slot }
            "fyers" -> fyersAccounts(secrets).map { it.slot }
            else -> return null
        }
        if (slots.isEmpty()) return null
        if (slots.any { !isSlotCooledDown(provider, it) }) return null
        val now = clock()
        return slots.mapNotNull { slot ->
            slotCooldowns[slotKey(provider, slot)]?.until?.takeIf { now.isBefore(it) }
        }.minOrNull()
    }

    fun getProviderCooldownReason(provider: String, secrets: Map<String, String>): String? {
        val slots: List<String> = when (provider.lowercase(Locale.US)) {
            "twelve_data" -> twelveDataAccounts(secrets).map { it.slot }
            "angel_one" -> angelOneAccounts(secrets).map { it.slot }
            "fyers" -> fyersAccounts(secrets).map { it.slot }
            else -> return null
        }
        if (slots.isEmpty() || slots.any { !isSlotCooledDown(provider, it) }) return null
        val now = clock()
        val earliest = slots.mapNotNull { slot ->
            slotCooldowns[slotKey(provider, slot)]?.takeIf { now.isBefore(it.until) }
        }.minByOrNull { it.until } ?: return null
        val minsLeft = Duration.between(now, earliest.until).toMinutes().coerceAtLeast(1)
        val slotLabel = if (slots.size > 1) "All ${slots.size} configured $provider accounts" else "$provider primary account"
        return "$slotLabel paused (~${minsLeft}m ${earliest.category} cooldown — ${earliest.message})"
    }

    fun <T> selectOrderedAccounts(
        provider: String,
        accounts: List<T>,
        slotOf: (T) -> String
    ): Pair<List<T>, ProviderError?> {
        if (accounts.isEmpty()) return emptyList<T>() to null
        val ready = accounts.filter { !isSlotCooledDown(provider, slotOf(it)) }
        if (ready.isNotEmpty()) return ready to null

        // Every configured account is currently in cooldown — avoid spamming 429/auth errors
        val now = clock()
        val activeCooldowns = accounts.mapNotNull { acc ->
            slotCooldowns[slotKey(provider, slotOf(acc))]?.takeIf { now.isBefore(it.until) }
        }
        val earliest = activeCooldowns.minByOrNull { it.until }
        val category = earliest?.category ?: "rate_limited"
        val minsLeft = earliest?.let { Duration.between(now, it.until).toMinutes().coerceAtLeast(1) } ?: 1L
        val slotLabel = if (accounts.size > 1) "All ${accounts.size} configured $provider accounts" else "$provider primary account"
        val reason = earliest?.message ?: category
        val httpCode = if (category in setOf("quota_exceeded", "rate_limited")) 429 else null
        return emptyList<T>() to ProviderError(
            "$slotLabel paused (~${minsLeft}m cooldown — $reason)",
            httpCode = httpCode,
            category = category
        )
    }

    fun isForwardFetchCooledDown(provider: String, symbol: String): Boolean {
        val key = forwardKey(provider, symbol)
        val until = emptyForwardCooldowns[key] ?: return false
        val now = clock()
        if (!now.isBefore(until)) {
            emptyForwardCooldowns.remove(key)
            return false
        }
        return true
    }

    fun markEmptyForwardFetch(provider: String, symbol: String) {
        emptyForwardCooldowns[forwardKey(provider, symbol)] = clock().plus(EMPTY_FORWARD_COOLDOWN)
    }

    fun clearEmptyForwardFetch(provider: String, symbol: String) {
        emptyForwardCooldowns.remove(forwardKey(provider, symbol))
    }

    fun getFailoverStatus(provider: String, secrets: Map<String, String>): ProviderFailoverStatus {
        val slots: List<String> = when (provider) {
            "twelve_data" -> twelveDataAccounts(secrets).map { it.slot }
            "angel_one" -> angelOneAccounts(secrets).map { it.slot }
            "fyers" -> fyersAccounts(secrets).map { it.slot }
            else -> return ProviderFailoverStatus(false, SLOT_PRIMARY, if (secrets.isNotEmpty()) 1 else 0, null)
        }
        val hasBackup = SLOT_BACKUP in slots
        if (slots.isEmpty()) {
            return ProviderFailoverStatus(false, "unconfigured", 0, null)
        }
        val primaryReady = SLOT_PRIMARY in slots && !isSlotCooledDown(provider, SLOT_PRIMARY)
        val backupReady = SLOT_BACKUP in slots && !isSlotCooledDown(provider, SLOT_BACKUP)
        val primaryCd = slotCooldowns[slotKey(provider, SLOT_PRIMARY)]
        val backupCd = slotCooldowns[slotKey(provider, SLOT_BACKUP)]

        return when {
            primaryReady -> ProviderFailoverStatus(
                backupConfigured = hasBackup,
                activeSlot = SLOT_PRIMARY,
                configuredCount = slots.size,
                failoverNote = if (hasBackup) "Backup ready (auto-failover enabled)" else null
            )
            backupReady -> ProviderFailoverStatus(
                backupConfigured = true,
                activeSlot = SLOT_BACKUP,
                configuredCount = slots.size,
                failoverNote = "Auto-routed to Backup API (Primary paused: ${primaryCd?.category ?: "limit"})"
            )
            else -> ProviderFailoverStatus(
                backupConfigured = hasBackup,
                activeSlot = "exhausted",
                configuredCount = slots.size,
                failoverNote = if (hasBackup) {
                    "Primary (${primaryCd?.category ?: "paused"}) & Backup (${backupCd?.category ?: "paused"}) both paused"
                } else {
                    "Primary paused (${primaryCd?.category ?: "limit"}) — add a Backup API key to auto-failover"
                }
            )
        }
    }

    companion object {
        const val SLOT_PRIMARY = "primary"
        const val SLOT_BACKUP = "backup"
        val EMPTY_FORWARD_COOLDOWN: Duration = Duration.ofMinutes(5)
        private val IST_OFFSET: ZoneOffset = ZoneOffset.ofHoursMinutes(5, 30)
        const val DEFAULT_FYERS_MINUTE_LIMIT = 45
        const val DEFAULT_FYERS_DAILY_LIMIT = 10_000
        const val DEFAULT_ANGEL_MINUTE_LIMIT = 120
        const val DEFAULT_ANGEL_DAILY_LIMIT = 5_000

        val TWELVE_DATA_BACKUP_KEYS = listOf("backup_api_key")
        val ANGEL_ONE_BACKUP_KEYS = listOf("backup_api_key", "backup_client_id", "backup_password", "backup_totp_secret")
        val FYERS_BACKUP_KEYS = listOf(
            "backup_app_id",
            "backup_access_token",
            "backup_access_token_generated_at",
            "backup_secret_id",
            "backup_totp_secret",
            "backup_pin",
            "backup_user_id",
            "backup_fy_id",
            "backup_redirect_uri"
        )
    }
}
