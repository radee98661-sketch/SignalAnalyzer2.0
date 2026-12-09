package com.example.data.provider

import com.example.domain.model.Candle
import com.example.util.TimeUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.ByteBuffer
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Custom OkHttp Dns mirroring providers.py's Cloudflare DoH + IPv4 fallback for Binance hosts.
 * Bypasses ISP DNS sinkholes on *binance* domains while delegating all other hosts to system DNS.
 */
class BinanceDoHDns(
    private val systemDns: Dns = Dns.SYSTEM,
    private val dohFetcher: (String) -> List<String> = { host -> queryCloudflareDoh(host) },
    private val ttlMs: Long = 15 * 60 * 1000L,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) : Dns {

    private data class CachedEntry(val ips: List<String>, val expiresAtMs: Long)
    private val cache = ConcurrentHashMap<String, CachedEntry>()

    override fun lookup(hostname: String): List<InetAddress> {
        val lower = hostname.trim().lowercase(Locale.US)
        if ("binance" !in lower) {
            return systemDns.lookup(hostname)
        }

        val now = clockMs()
        val cached = cache[lower]?.takeIf { it.expiresAtMs > now }
        val dohIps = cached?.ips ?: run {
            val fresh = try {
                dohFetcher(lower)
            } catch (_: Exception) {
                emptyList()
            }
            if (fresh.isNotEmpty()) {
                cache[lower] = CachedEntry(fresh, now + ttlMs)
            }
            fresh
        }

        if (dohIps.isNotEmpty()) {
            val resolved = dohIps.mapNotNull { ip ->
                try {
                    InetAddress.getByName(ip)
                } catch (_: Exception) {
                    null
                }
            }
            if (resolved.isNotEmpty()) return resolved
        }

        val sysAll = systemDns.lookup(hostname)
        val ipv4 = sysAll.filterIsInstance<Inet4Address>()
        return ipv4.ifEmpty { sysAll }
    }

    companion object {
        private val dohClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .dns(Dns.SYSTEM)
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(6, TimeUnit.SECONDS)
                .build()
        }

        fun parseDohAnswerIps(jsonBody: String): List<String> {
            return try {
                val obj = JSONObject(jsonBody)
                val answers = obj.optJSONArray("Answer") ?: return emptyList()
                val out = mutableListOf<String>()
                for (i in 0 until answers.length()) {
                    val ans = answers.optJSONObject(i) ?: continue
                    if (ans.optInt("type", -1) == 1) {
                        val ip = ans.optString("data", "").trim()
                        if (ip.isNotEmpty() && ip !in out) out += ip
                    }
                }
                out
            } catch (_: Exception) {
                emptyList()
            }
        }

        private fun queryCloudflareDoh(hostname: String): List<String> {
            val url = "https://1.1.1.1/dns-query".toHttpUrlOrNull()
                ?.newBuilder()
                ?.addQueryParameter("name", hostname)
                ?.addQueryParameter("type", "A")
                ?.build()
                ?: return emptyList()
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/dns-json")
                .header("User-Agent", "SignalAnalyzer/1.0")
                .get()
                .build()
            dohClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                return parseDohAnswerIps(resp.body?.string().orEmpty())
            }
        }
    }
}

class ProviderError(
    message: String,
    val httpCode: Int? = null,
    val category: String = "provider_error",
    val retryAfterMs: Long? = null
) : Exception(message)

object ProviderErrorClassifier {
    fun sanitize(text: String?): String {
        if (text.isNullOrBlank()) return ""
        return text
            .replace(Regex("apikey=[^&\\s]+", RegexOption.IGNORE_CASE), "apikey=REDACTED")
            .replace(Regex("token=[^&\\s]+", RegexOption.IGNORE_CASE), "token=REDACTED")
            .replace(Regex("auth_code=[^&\\s]+", RegexOption.IGNORE_CASE), "auth_code=REDACTED")
            .replace(Regex("Bearer\\s+[A-Za-z0-9._\\-]+", RegexOption.IGNORE_CASE), "Bearer REDACTED")
            .replace(Regex("Authorization\\s*:\\s*[^\\s,;]+", RegexOption.IGNORE_CASE), "Authorization: REDACTED")
            .replace(Regex("\"(?:secret_id|totp_secret|pin|identifier|appIdHash|otp|access_token|refresh_token|request_key)\"\\s*:\\s*\"[^\"]*\"", RegexOption.IGNORE_CASE), "\"REDACTED\":\"REDACTED\"")
            .replace(Regex("\\b([A-Za-z0-9]{6,}):[A-Za-z0-9._\\-]{20,}\\b"), "$1:REDACTED")
            .take(350)
    }

    fun classify(
        httpCode: Int?,
        bodyOrMessage: String?,
        isNetwork: Boolean = false,
        isAuthEndpoint: Boolean = false
    ): String {
        val lower = (bodyOrMessage ?: "").lowercase(Locale.US)
        val isSymbolError = httpCode == 404 ||
            "invalid symbol" in lower ||
            "symbol is invalid" in lower ||
            ("symbol" in lower && ("not found" in lower || "missing" in lower || "not supported" in lower))
        if (isSymbolError) {
            return "invalid_symbol"
        }
        val isPlanRestriction = (("plan" in lower && (
            "upgrade" in lower || "exclusively" in lower || "grow" in lower ||
                "pro" in lower || "enterprise" in lower || "not available" in lower ||
                "consider upgrading" in lower || "not supported" in lower
            )) || "not available on your current plan" in lower) &&
            "daily" !in lower && "credit" !in lower
        if (isPlanRestriction) {
            return "plan_restricted"
        }
        if ("daily" in lower && ("credit" in lower || "limit" in lower || "quota" in lower) ||
            "quota" in lower || "out of api credits" in lower || ("api credits" in lower && "exceed" in lower) ||
            ("plan" in lower && "upgrade" in lower)
        ) {
            return "quota_exceeded"
        }
        val explicitAuth = "invalid token" in lower || "ag8001" in lower || "unauthorized" in lower ||
            "forbidden" in lower || "invalid api" in lower || "token expired" in lower ||
            "could not authenticate" in lower || "invalid app_id" in lower || "invalid access token" in lower ||
            "invalid otp" in lower || "invalid pin" in lower || "invalid auth code" in lower ||
            ("api key" in lower && ("invalid" in lower || "not configured" in lower || "missing" in lower)) ||
            "not configured" in lower || "rejected authentication" in lower || "totp" in lower
        if (httpCode == 429 || httpCode == 418 ||
            "-429" in lower || "-1003" in lower || "too many requests" in lower || "rate limit" in lower ||
            "exceeding access rate" in lower || "access rate" in lower || "rate exceeded" in lower ||
            "ab1004" in lower || "ab1019" in lower ||
            "per minute" in lower || "current minute" in lower || ("exceeded the limit" in lower && "minute" in lower) ||
            (httpCode == 403 && !isAuthEndpoint && !explicitAuth)
        ) {
            return "rate_limited"
        }
        if (httpCode == 401 || httpCode == 403 || explicitAuth) {
            return "auth_error"
        }
        if (isNetwork || "timeout" in lower || "unable to resolve host" in lower ||
            "failed to connect" in lower || "connection reset" in lower || "network" in lower
        ) {
            return "network_error"
        }
        return "provider_error"
    }
}

object TotpGenerator {
    private const val BASE32_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun generate(secret: String, epochSeconds: Long = System.currentTimeMillis() / 1000L): String {
        val clean = secret.uppercase(Locale.US).replace(Regex("[\\s\\-=]+"), "")
        if (clean.isEmpty()) throw ProviderError("TOTP secret is required.")
        val key = decodeBase32(clean)
        val counter = epochSeconds / 30L
        val msg = ByteBuffer.allocate(8).putLong(counter).array()
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        val digest = mac.doFinal(msg)
        val offset = digest[digest.size - 1].toInt() and 0x0F
        val binary = ((digest[offset].toInt() and 0x7F) shl 24) or
            ((digest[offset + 1].toInt() and 0xFF) shl 16) or
            ((digest[offset + 2].toInt() and 0xFF) shl 8) or
            (digest[offset + 3].toInt() and 0xFF)
        val otp = binary % 1_000_000
        return otp.toString().padStart(6, '0')
    }

    private fun decodeBase32(input: String): ByteArray {
        var buffer = 0
        var bitsLeft = 0
        val out = ArrayList<Byte>(input.length * 5 / 8)
        for (ch in input) {
            val v = BASE32_CHARS.indexOf(ch)
            if (v < 0) throw ProviderError("TOTP secret is not valid base32.")
            buffer = (buffer shl 5) or v
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                out.add(((buffer shr bitsLeft) and 0xFF).toByte())
            }
        }
        return out.toByteArray()
    }
}

interface MarketDataProviders {
    suspend fun fetchBinanceCandles(
        symbol: String,
        interval: String,
        start: Instant,
        end: Instant,
        config: Map<String, Any?>
    ): List<Candle>

    suspend fun fetchTwelveDataCandles(
        symbol: String,
        interval: String,
        start: Instant?,
        end: Instant?,
        config: Map<String, Any?>,
        apiKey: String
    ): Pair<List<Candle>, Double>

    fun hasValidAngelSession(secrets: Map<String, String>): Boolean = false

    suspend fun authenticateAngelOne(secrets: Map<String, String>, forceRefresh: Boolean = false): Pair<String, String>

    suspend fun searchAngelScrip(
        jwtToken: String,
        apiKey: String,
        exchange: String,
        searchSymbol: String
    ): List<JSONObject>

    suspend fun fetchAngelCandles(
        jwtToken: String,
        apiKey: String,
        exchange: String,
        symbolToken: String,
        interval: String,
        startIstFormatted: String,
        endIstFormatted: String
    ): List<Candle>

    suspend fun downloadAngelScripMaster(): JSONArray

    suspend fun fetchFyersCandles(
        symbol: String,
        resolution: String,
        start: Instant,
        end: Instant,
        config: Map<String, Any?> = emptyMap(),
        appId: String,
        accessToken: String
    ): List<Candle> {
        throw ProviderError("FYERS provider is not implemented in this stub.", null, "provider_error")
    }

    suspend fun downloadFyersSymbolMaster(segment: String): String {
        throw ProviderError("FYERS symbol master is not implemented in this stub.", null, "provider_error")
    }

    suspend fun authenticateFyers(
        secrets: Map<String, String>,
        config: Map<String, Any?> = emptyMap()
    ): Pair<String, String> {
        throw ProviderError("FYERS automated login is not implemented in this stub.", null, "auth_error")
    }

    suspend fun exchangeFyersAuthCode(
        appId: String,
        secretId: String,
        authCodeOrRedirectUrl: String,
        config: Map<String, Any?> = emptyMap()
    ): Pair<String, String> {
        throw ProviderError("FYERS auth_code exchange is not implemented in this stub.", null, "auth_error")
    }

    suspend fun fetchYahooFinanceCandles(
        symbol: String,
        interval: String = "1m",
        start: Instant,
        end: Instant
    ): List<Candle> = emptyList()
}

class OkHttpMarketDataProviders(
    private val client: OkHttpClient = defaultHttpClient(),
    private val binanceDefaultEndpoints: List<Triple<String, String, String>> = BINANCE_DEFAULT_ENDPOINTS,
    private val angelBaseUrl: String = "https://apiconnect.angelone.in",
    private val angelMasterUrl: String = "https://margincalculator.angelone.in/OpenAPI_File/files/OpenAPIScripMaster.json",
    private val fyersBaseUrl: String = "https://api-t1.fyers.in",
    private val fyersVagatorBaseUrl: String = "https://api-t2.fyers.in",
    private val fyersMasterBaseUrl: String = "https://public.fyers.in/sym_details",
    private val clock: () -> Instant = { Instant.now() },
    private val yahooBaseUrl: String = "https://query1.finance.yahoo.com"
) : MarketDataProviders {

    private data class CachedAngelSession(
        val jwt: String,
        val expiresAtMs: Long
    )

    private val angelSessions = java.util.concurrent.ConcurrentHashMap<String, CachedAngelSession>()
    private val angelAuthMutex = Mutex()
    private val fyersAuthMutex = Mutex()

    private fun angelCacheKey(apiKey: String, clientId: String): String =
        "${apiKey.trim().hashCode()}:${clientId.trim().uppercase(Locale.US)}"

    private fun parseRetryAfterMs(headerVal: String?): Long? {
        val secs = headerVal?.trim()?.toLongOrNull() ?: return null
        return (secs.coerceIn(1L, 10L)) * 1000L
    }

    override fun hasValidAngelSession(secrets: Map<String, String>): Boolean {
        val apiKey = secrets["api_key"].orEmpty()
        val clientId = secrets["client_id"].orEmpty()
        if (apiKey.isBlank() || clientId.isBlank()) return false
        val existing = angelSessions[angelCacheKey(apiKey, clientId)] ?: return false
        return System.currentTimeMillis() < existing.expiresAtMs
    }

    private val tdDateFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC)

    private fun candidateBinanceEndpoints(config: Map<String, Any?>): List<Triple<String, String, String>> {
        val custom = (config["base_url"] as? String)?.trim()?.trimEnd('/').orEmpty()
        if (custom.isNotEmpty()) {
            val path = if ("binance.vision" in custom) "/api/v3/klines" else "/fapi/v1/klines"
            val exch = if ("binance.vision" in custom) "SPOT_MIRROR" else "USD-M"
            return listOf(Triple(custom, path, exch)) + binanceDefaultEndpoints.filter { it.first != custom }
        }
        return binanceDefaultEndpoints
    }

    override suspend fun fetchBinanceCandles(
        symbol: String,
        interval: String,
        start: Instant,
        end: Instant,
        config: Map<String, Any?>
    ): List<Candle> = withContext(Dispatchers.IO) {
        val cleanSymbol = normalizeBinanceSymbol(symbol)
        if (cleanSymbol.isBlank()) {
            throw ProviderError("Binance cannot fetch candles: missing symbol.", null, "provider_error")
        }
        if (interval !in BINANCE_INTERVALS) throw ProviderError("Unsupported Binance USD-M interval.")
        val endpoints = candidateBinanceEndpoints(config)
        var cursor = start.toEpochMilli()
        val finish = end.toEpochMilli()
        val out = mutableListOf<Candle>()
        var activeEp: Triple<String, String, String>? = null

        while (cursor <= finish) {
            val limit = if (activeEp?.third == "SPOT_MIRROR") 1000 else 1500
            var rows: JSONArray? = null
            var lastError: String? = null
            var lastHttpCode: Int? = null
            var lastCategory = "provider_error"
            val triedHosts = mutableListOf<String>()

            val candidates = activeEp?.let { listOf(it) } ?: endpoints
            for (ep in candidates) {
                val (base, path, exch) = ep
                triedHosts += base
                val baseUrl = (base + path).toHttpUrlOrNull() ?: continue
                val url = baseUrl.newBuilder()
                    .addQueryParameter("symbol", cleanSymbol)
                    .addQueryParameter("interval", interval)
                    .addQueryParameter("startTime", cursor.toString())
                    .addQueryParameter("endTime", finish.toString())
                    .addQueryParameter("limit", limit.toString())
                    .build()

                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SignalAnalyzer/1.0")
                    .header("Accept", "application/json")
                    .get()
                    .build()

                for (attempt in 0 until 2) {
                    try {
                        client.newCall(req).execute().use { resp ->
                            val bodyStr = resp.body?.string().orEmpty()
                            if (!resp.isSuccessful) {
                                val cat = ProviderErrorClassifier.classify(resp.code, bodyStr)
                                val safeBody = ProviderErrorClassifier.sanitize(bodyStr)
                                if (resp.code < 500 && resp.code != 429) {
                                    throw ProviderError("Binance HTTP ${resp.code}: $safeBody", resp.code, cat)
                                }
                                lastHttpCode = resp.code
                                lastCategory = cat
                                lastError = "HTTP ${resp.code}: $safeBody"
                            } else {
                                rows = JSONArray(bodyStr)
                                activeEp = Triple(base, path, exch)
                            }
                        }
                        if (rows != null) break
                    } catch (e: ProviderError) {
                        throw e
                    } catch (e: IOException) {
                        lastError = ProviderErrorClassifier.sanitize(e.message) .ifBlank { "network error" }
                        lastCategory = "network_error"
                    } catch (e: Exception) {
                        lastError = ProviderErrorClassifier.sanitize(e.message).ifBlank { "parse error" }
                        lastCategory = ProviderErrorClassifier.classify(null, lastError)
                    }
                    if (attempt == 0) delay(500)
                }
                if (rows != null) break
            }

            val fetched = rows ?: throw ProviderError(
                "Binance endpoints did not respond ($lastError). Tried: ${triedHosts.joinToString(", ")}.",
                httpCode = lastHttpCode,
                category = lastCategory
            )
            if (fetched.length() == 0) break

            val exchLabel = activeEp?.third ?: "USD-M"
            var lastOpenTime = cursor
            for (i in 0 until fetched.length()) {
                val item = fetched.optJSONArray(i) ?: continue
                val openMs = item.optLong(0, -1L)
                if (openMs < 0) continue
                lastOpenTime = openMs
                val o = item.optString(1).toDoubleOrNull() ?: continue
                val h = item.optString(2).toDoubleOrNull() ?: continue
                val l = item.optString(3).toDoubleOrNull() ?: continue
                val c = item.optString(4).toDoubleOrNull() ?: continue
                val v = item.optString(5).toDoubleOrNull() ?: 0.0
                out += Candle(
                    provider = "binance",
                    symbol = cleanSymbol,
                    exchange = exchLabel,
                    interval = interval,
                    candleTimestamp = Instant.ofEpochMilli(openMs).toString(),
                    open = o,
                    high = h,
                    low = l,
                    close = c,
                    volume = v
                )
            }

            val nextCursor = lastOpenTime + 1L
            if (nextCursor <= cursor || fetched.length() < limit) break
            cursor = nextCursor
            delay(80)
        }
        out
    }

    override suspend fun fetchTwelveDataCandles(
        symbol: String,
        interval: String,
        start: Instant?,
        end: Instant?,
        config: Map<String, Any?>,
        apiKey: String
    ): Pair<List<Candle>, Double> = withContext(Dispatchers.IO) {
        val normalizedSym = normalizeTwelveDataSymbol(symbol)
        if (normalizedSym.isBlank()) {
            throw ProviderError("Twelve Data cannot fetch candles: missing symbol.", null, "provider_error")
        }
        if (apiKey.isBlank()) throw ProviderError("Twelve Data API key is not configured.", null, "auth_error")
        if (interval !in TWELVE_DATA_INTERVALS) throw ProviderError("Unsupported Twelve Data interval.")

        val base = ((config["base_url"] as? String)?.ifBlank { null } ?: "https://api.twelvedata.com").trimEnd('/')
        val baseUrl = "$base/time_series".toHttpUrlOrNull()
            ?: throw ProviderError("Invalid Twelve Data base URL.")
        val builder = baseUrl.newBuilder()
            .addQueryParameter("symbol", normalizedSym)
            .addQueryParameter("interval", interval)
            .addQueryParameter("apikey", apiKey)
            .addQueryParameter("format", "JSON")
            .addQueryParameter("timezone", (config["timezone"] as? String)?.ifBlank { null } ?: "UTC")
            .addQueryParameter("order", "ASC")
        if (start != null) builder.addQueryParameter("start_date", tdDateFmt.format(start))
        if (end != null) builder.addQueryParameter("end_date", tdDateFmt.format(end))
        if (start == null || end == null) {
            val outSize = ((config["outputsize"] as? Number)?.toInt() ?: 5000).coerceIn(1, 5000)
            builder.addQueryParameter("outputsize", outSize.toString())
        }

        val req = Request.Builder()
            .url(builder.build())
            .header("User-Agent", "SignalAnalyzer/1.0")
            .get()
            .build()

        val payload: JSONObject
        val creditsUsed: Double
        var responseCode = 200
        try {
            client.newCall(req).execute().use { resp ->
                responseCode = resp.code
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val cat = ProviderErrorClassifier.classify(resp.code, body)
                    throw ProviderError(
                        "Twelve Data HTTP ${resp.code}: ${ProviderErrorClassifier.sanitize(body)}",
                        resp.code,
                        cat,
                        parseRetryAfterMs(resp.header("Retry-After"))
                    )
                }
                payload = JSONObject(body)
                creditsUsed = resp.header("api-credits-used")?.toDoubleOrNull() ?: 1.0
            }
        } catch (e: ProviderError) {
            throw e
        } catch (e: IOException) {
            throw ProviderError("Twelve Data network error: ${ProviderErrorClassifier.sanitize(e.message)}", null, "network_error")
        } catch (e: Exception) {
            throw ProviderError("Twelve Data request failed: ${ProviderErrorClassifier.sanitize(e.message)}", null, ProviderErrorClassifier.classify(null, e.message))
        }

        if (payload.optString("status") == "error") {
            val errCode = payload.optInt("code", responseCode).takeIf { it > 0 }
            val errMsg = ProviderErrorClassifier.sanitize(payload.optString("message").ifBlank { "Twelve Data returned an error." })
            val cat = ProviderErrorClassifier.classify(errCode, errMsg)
            throw ProviderError(errMsg, errCode, cat)
        }

        val values = payload.optJSONArray("values") ?: JSONArray()
        val out = mutableListOf<Candle>()
        for (i in 0 until values.length()) {
            val x = values.optJSONObject(i) ?: continue
            val ts = TimeUtils.parseUtcInstant(x.optString("datetime")) ?: continue
            val o = x.optString("open").toDoubleOrNull() ?: continue
            val h = x.optString("high").toDoubleOrNull() ?: continue
            val l = x.optString("low").toDoubleOrNull() ?: continue
            val c = x.optString("close").toDoubleOrNull() ?: continue
            val v = x.optString("volume").toDoubleOrNull() ?: 0.0
            out += Candle(
                provider = "twelve_data",
                symbol = normalizedSym,
                exchange = "FOREX",
                interval = interval,
                candleTimestamp = ts.toString(),
                open = o,
                high = h,
                low = l,
                close = c,
                volume = v
            )
        }
        out to creditsUsed
    }

    private fun angelHeaders(apiKey: String, jwtToken: String? = null): Request.Builder {
        val builder = Request.Builder()
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("X-UserType", "USER")
            .header("X-SourceID", "WEB")
            .header("X-PrivateKey", apiKey)
            .header("X-ClientLocalIP", "127.0.0.1")
            .header("X-ClientPublicIP", "127.0.0.1")
            .header("X-MACAddress", "00:00:00:00:00:00")
            .header("User-Agent", "SignalAnalyzer/1.0")
        if (!jwtToken.isNullOrBlank()) {
            builder.header("Authorization", "Bearer $jwtToken")
        }
        return builder
    }

    override suspend fun authenticateAngelOne(
        secrets: Map<String, String>,
        forceRefresh: Boolean
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val apiKey = secrets["api_key"].orEmpty()
        val clientId = secrets["client_id"].orEmpty()
        val password = secrets["password"].orEmpty()
        val totpSecret = secrets["totp_secret"].orEmpty()
        if (apiKey.isBlank() || clientId.isBlank() || password.isBlank() || totpSecret.isBlank()) {
            throw ProviderError("Angel One API key, Client ID, password/PIN, and TOTP secret are required.", null, "auth_error")
        }

        val cacheKey = angelCacheKey(apiKey, clientId)
        if (!forceRefresh) {
            val existing = angelSessions[cacheKey]
            if (existing != null && System.currentTimeMillis() < existing.expiresAtMs) {
                return@withContext existing.jwt to TimeUtils.utcNowIso()
            }
        }

        angelAuthMutex.withLock {
            if (!forceRefresh) {
                val existing = angelSessions[cacheKey]
                if (existing != null && System.currentTimeMillis() < existing.expiresAtMs) {
                    return@withLock existing.jwt to TimeUtils.utcNowIso()
                }
            }

            val bodyJson = JSONObject().apply {
                put("clientcode", clientId)
                put("password", password)
                put("totp", TotpGenerator.generate(totpSecret))
            }
            val req = angelHeaders(apiKey)
                .url("${angelBaseUrl.trimEnd('/')}/rest/auth/angelbroking/user/v1/loginByPassword")
                .post(bodyJson.toString().toRequestBody(JSON_MEDIA))
                .build()

            val payload: JSONObject
            try {
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val cat = ProviderErrorClassifier.classify(resp.code, body, isAuthEndpoint = true)
                        throw ProviderError(
                            "Angel One authentication HTTP ${resp.code}: ${ProviderErrorClassifier.sanitize(body)}",
                            resp.code,
                            cat,
                            parseRetryAfterMs(resp.header("Retry-After"))
                        )
                    }
                    payload = JSONObject(body)
                }
            } catch (e: ProviderError) {
                throw e
            } catch (e: IOException) {
                throw ProviderError("Angel One auth network error: ${ProviderErrorClassifier.sanitize(e.message)}", null, "network_error")
            } catch (e: Exception) {
                throw ProviderError("Angel One authentication failed: ${ProviderErrorClassifier.sanitize(e.message)}", null, "auth_error")
            }

            val data = payload.optJSONObject("data")
            val jwt = data?.optString("jwtToken").orEmpty()
            if (!payload.optBoolean("status", false) || jwt.isBlank()) {
                val msg = ProviderErrorClassifier.sanitize(payload.optString("message").ifBlank { "Angel One rejected authentication." })
                throw ProviderError(msg, 401, ProviderErrorClassifier.classify(401, msg, isAuthEndpoint = true))
            }

            angelSessions[cacheKey] = CachedAngelSession(
                jwt = jwt,
                expiresAtMs = System.currentTimeMillis() + (4L * 3600L * 1000L)
            )
            jwt to TimeUtils.utcNowIso()
        }
    }

    override suspend fun searchAngelScrip(
        jwtToken: String,
        apiKey: String,
        exchange: String,
        searchSymbol: String
    ): List<JSONObject> = withContext(Dispatchers.IO) {
        val body = JSONObject().apply {
            put("exchange", exchange)
            put("searchsymbol", searchSymbol)
        }
        val req = angelHeaders(apiKey, jwtToken)
            .url("${angelBaseUrl.trimEnd('/')}/rest/secure/angelbroking/order/v1/searchScrip")
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()

        val response: JSONObject
        try {
            client.newCall(req).execute().use { resp ->
                val txt = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val cat = ProviderErrorClassifier.classify(resp.code, txt)
                    throw ProviderError(
                        "Angel One searchScrip HTTP ${resp.code}: ${ProviderErrorClassifier.sanitize(txt)}",
                        resp.code,
                        cat,
                        parseRetryAfterMs(resp.header("Retry-After"))
                    )
                }
                response = JSONObject(txt)
            }
        } catch (e: ProviderError) {
            throw e
        } catch (e: IOException) {
            throw ProviderError("Angel One searchScrip network error: ${ProviderErrorClassifier.sanitize(e.message)}", null, "network_error")
        } catch (e: Exception) {
            throw ProviderError("Angel One searchScrip failed: ${ProviderErrorClassifier.sanitize(e.message)}", null, ProviderErrorClassifier.classify(null, e.message))
        }
        if (!response.optBoolean("status", false)) {
            val msg = ProviderErrorClassifier.sanitize(response.optString("message").ifBlank { "Angel One searchScrip returned no data." })
            throw ProviderError(msg, null, ProviderErrorClassifier.classify(null, msg))
        }
        val arr = response.optJSONArray("data") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { add(it) }
            }
        }
    }

    override suspend fun fetchAngelCandles(
        jwtToken: String,
        apiKey: String,
        exchange: String,
        symbolToken: String,
        interval: String,
        startIstFormatted: String,
        endIstFormatted: String
    ): List<Candle> = withContext(Dispatchers.IO) {
        if (symbolToken.isBlank()) throw ProviderError("Angel One symbol token is required (missing symbol).", null, "provider_error")
        if (interval !in ANGEL_INTERVALS) throw ProviderError("Unsupported Angel One interval.")
        val body = JSONObject().apply {
            put("exchange", exchange)
            put("symboltoken", symbolToken)
            put("interval", interval)
            put("fromdate", startIstFormatted)
            put("todate", endIstFormatted)
        }
        val req = angelHeaders(apiKey, jwtToken)
            .url("${angelBaseUrl.trimEnd('/')}/rest/secure/angelbroking/historical/v1/getCandleData")
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()

        val response: JSONObject
        try {
            client.newCall(req).execute().use { resp ->
                val txt = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val cat = ProviderErrorClassifier.classify(resp.code, txt)
                    throw ProviderError(
                        "Angel One candle HTTP ${resp.code}: ${ProviderErrorClassifier.sanitize(txt)}",
                        resp.code,
                        cat,
                        parseRetryAfterMs(resp.header("Retry-After"))
                    )
                }
                response = JSONObject(txt)
            }
        } catch (e: ProviderError) {
            throw e
        } catch (e: IOException) {
            throw ProviderError("Angel One candle network error: ${ProviderErrorClassifier.sanitize(e.message)}", null, "network_error")
        } catch (e: Exception) {
            throw ProviderError("Angel One candle request failed: ${ProviderErrorClassifier.sanitize(e.message)}", null, ProviderErrorClassifier.classify(null, e.message))
        }

        if (!response.optBoolean("status", false)) {
            val msg = ProviderErrorClassifier.sanitize(response.optString("message").ifBlank { "Angel One returned no candle data." })
            throw ProviderError(msg, null, ProviderErrorClassifier.classify(null, msg))
        }

        val arr = response.optJSONArray("data") ?: JSONArray()
        val out = mutableListOf<Candle>()
        for (i in 0 until arr.length()) {
            val row = arr.optJSONArray(i) ?: continue
            if (row.length() < 5) continue
            val ts = TimeUtils.parseUtcInstant(row.optString(0)) ?: continue
            val o = row.optDouble(1, Double.NaN)
            val h = row.optDouble(2, Double.NaN)
            val l = row.optDouble(3, Double.NaN)
            val c = row.optDouble(4, Double.NaN)
            if (o.isNaN() || h.isNaN() || l.isNaN() || c.isNaN()) continue
            val v = if (row.length() > 5) row.optDouble(5, 0.0).let { if (it.isNaN()) 0.0 else it } else 0.0
            out += Candle(
                provider = "angel_one",
                symbol = symbolToken,
                exchange = exchange,
                interval = interval,
                candleTimestamp = ts.toString(),
                open = o,
                high = h,
                low = l,
                close = c,
                volume = v
            )
        }
        out
    }

    override suspend fun downloadAngelScripMaster(): JSONArray = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(angelMasterUrl)
            .header("User-Agent", "SignalAnalyzer/1.0")
            .get()
            .build()
        val longClient = client.newBuilder()
            .readTimeout(90, TimeUnit.SECONDS)
            .connectTimeout(30, TimeUnit.SECONDS)
            .build()
        longClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw ProviderError("Instrument master HTTP ${resp.code}")
            }
            val trimmed = body.trim()
            if (!trimmed.startsWith("[")) {
                throw ProviderError("Instrument master was not a JSON array.")
            }
            JSONArray(trimmed)
        }
    }

    override suspend fun fetchFyersCandles(
        symbol: String,
        resolution: String,
        start: Instant,
        end: Instant,
        config: Map<String, Any?>,
        appId: String,
        accessToken: String
    ): List<Candle> = withContext(Dispatchers.IO) {
        val cleanAppId = appId.trim()
        val cleanToken = accessToken.trim()
        if (cleanAppId.isBlank() || cleanToken.isBlank()) {
            throw ProviderError("FYERS App ID and daily Access Token are required.", null, "auth_error")
        }
        val cleanSymbol = symbol.trim()
        if (cleanSymbol.isBlank()) {
            throw ProviderError("FYERS symbol is required.", null, "provider_error")
        }
        val normResolution = FYERS_INTERVAL_MAP[resolution.trim()] ?: resolution.trim()
        if (normResolution !in FYERS_INTERVALS) {
            throw ProviderError("Unsupported FYERS resolution: $resolution", null, "provider_error")
        }

        val now = clock()
        val (effectiveStart, effectiveEnd) = normalizeFyersWindow(normResolution, start, end, now)
            ?: return@withContext emptyList()

        val base = ((config["base_url"] as? String)?.ifBlank { null } ?: fyersBaseUrl).trimEnd('/')
        val historyUrl = "$base/data/history".toHttpUrlOrNull()
            ?: throw ProviderError("Invalid FYERS base URL.", null, "provider_error")
        val dateFormat = (config["date_format"] as? String)?.ifBlank { null } ?: "0"
        val contFlag = (config["cont_flag"] as? String)?.ifBlank { null } ?: "1"
        val oiFlag = (config["oi_flag"] as? String)?.ifBlank { null } ?: "1"
        val exchLabel = if (":" in cleanSymbol) cleanSymbol.substringBefore(":").uppercase(Locale.US) else "NSE"
        val authHeader = "$cleanAppId:$cleanToken"

        val maxChunkSeconds = fyersMaxChunkSeconds(normResolution)
        val chunks = sliceFyersEpochChunks(effectiveStart.epochSecond, effectiveEnd.epochSecond, maxChunkSeconds)
        if (chunks.isEmpty()) return@withContext emptyList()

        val byTimestamp = linkedMapOf<String, Candle>()
        for ((fromEpoch, toEpoch) in chunks) {
            val url = historyUrl.newBuilder()
                .addQueryParameter("symbol", cleanSymbol)
                .addQueryParameter("resolution", normResolution)
                .addQueryParameter("date_format", dateFormat)
                .addQueryParameter("range_from", fromEpoch.toString())
                .addQueryParameter("range_to", toEpoch.toString())
                .addQueryParameter("cont_flag", contFlag)
                .addQueryParameter("oi_flag", oiFlag)
                .build()

            val req = Request.Builder()
                .url(url)
                .header("Authorization", authHeader)
                .header("Accept", "application/json")
                .header("User-Agent", "SignalAnalyzer/1.0")
                .get()
                .build()

            val payload: JSONObject
            var respCode = 200
            var retryAfter: Long? = null
            try {
                client.newCall(req).execute().use { resp ->
                    respCode = resp.code
                    retryAfter = parseRetryAfterMs(resp.header("Retry-After"))
                    val bodyStr = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val parsedErr = runCatching { JSONObject(bodyStr) }.getOrNull()
                        val fyersCode = parsedErr?.takeIf { it.has("code") }?.optInt("code", 0)
                        val fyersMsg = parsedErr?.optString("message").orEmpty().ifBlank { bodyStr }
                        val safeMsg = ProviderErrorClassifier.sanitize(fyersMsg).ifBlank { "HTTP ${resp.code}" }
                        val cat = when {
                            resp.code == 429 || fyersCode == -429 -> "rate_limited"
                            resp.code == 401 || resp.code == 403 || fyersCode in FYERS_AUTH_ERROR_CODES -> "auth_error"
                            else -> ProviderErrorClassifier.classify(resp.code, fyersMsg)
                        }
                        throw ProviderError("FYERS HTTP ${resp.code}: $safeMsg", resp.code, cat, retryAfter)
                    }
                    payload = JSONObject(bodyStr)
                }
            } catch (e: ProviderError) {
                throw e
            } catch (e: IOException) {
                throw ProviderError(
                    "FYERS network error: ${ProviderErrorClassifier.sanitize(e.message)}",
                    null,
                    "network_error"
                )
            } catch (e: Exception) {
                throw ProviderError(
                    "FYERS request failed: ${ProviderErrorClassifier.sanitize(e.message)}",
                    null,
                    ProviderErrorClassifier.classify(null, e.message)
                )
            }

            val s = payload.optString("s", "").trim().lowercase(Locale.US)
            val code = if (payload.has("code")) payload.optInt("code", 0) else 0
            if (s == "no_data") {
                continue
            }
            if (s == "error" || code < 0) {
                val rawMsg = payload.optString("message").ifBlank { "FYERS API error (code $code)" }
                val safeMsg = ProviderErrorClassifier.sanitize(rawMsg)
                when {
                    code == -429 -> throw ProviderError(
                        "FYERS rate limit (-429): $safeMsg",
                        429,
                        "rate_limited",
                        retryAfter
                    )
                    code in FYERS_AUTH_ERROR_CODES -> throw ProviderError(
                        "FYERS auth error ($code): $safeMsg",
                        401,
                        "auth_error"
                    )
                    else -> {
                        val cat = ProviderErrorClassifier.classify(null, "$code $rawMsg")
                        throw ProviderError("FYERS error ($code): $safeMsg", null, cat)
                    }
                }
            }

            val arr = payload.optJSONArray("candles") ?: continue
            for (i in 0 until arr.length()) {
                val row = arr.optJSONArray(i) ?: continue
                if (row.length() < 5) continue
                val rawEpoch = row.optLong(0, Long.MIN_VALUE)
                if (rawEpoch == Long.MIN_VALUE || rawEpoch <= 0L) continue
                val ts = if (rawEpoch > 1_000_000_000_000L) {
                    Instant.ofEpochMilli(rawEpoch)
                } else {
                    Instant.ofEpochSecond(rawEpoch)
                }
                val o = row.optDouble(1, Double.NaN)
                val h = row.optDouble(2, Double.NaN)
                val l = row.optDouble(3, Double.NaN)
                val c = row.optDouble(4, Double.NaN)
                if (o.isNaN() || h.isNaN() || l.isNaN() || c.isNaN()) continue
                val v = if (row.length() > 5) row.optDouble(5, 0.0).let { if (it.isNaN()) 0.0 else it } else 0.0
                val tsIso = ts.toString()
                byTimestamp[tsIso] = Candle(
                    provider = "fyers",
                    symbol = cleanSymbol,
                    exchange = exchLabel,
                    interval = normResolution,
                    candleTimestamp = tsIso,
                    open = o,
                    high = h,
                    low = l,
                    close = c,
                    volume = v
                )
            }
        }
        byTimestamp.values.sortedBy { it.candleTimestamp }
    }

    override suspend fun downloadFyersSymbolMaster(segment: String): String = withContext(Dispatchers.IO) {
        val cleanSeg = segment.trim().uppercase(Locale.US).removeSuffix(".CSV")
        val url = "${fyersMasterBaseUrl.trimEnd('/')}/$cleanSeg.csv"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "SignalAnalyzer/1.0")
            .get()
            .build()
        val longClient = client.newBuilder()
            .readTimeout(60, TimeUnit.SECONDS)
            .connectTimeout(20, TimeUnit.SECONDS)
            .build()
        longClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw ProviderError("FYERS symbol master ($cleanSeg) HTTP ${resp.code}", resp.code)
            }
            if (body.isBlank()) {
                throw ProviderError("FYERS symbol master ($cleanSeg) returned empty body.")
            }
            body
        }
    }

    override suspend fun authenticateFyers(
        secrets: Map<String, String>,
        config: Map<String, Any?>
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val appId = secrets["app_id"]?.trim().orEmpty()
        val secretId = secrets["secret_id"]?.trim().orEmpty()
        val totpSecret = secrets["totp_secret"]?.trim().orEmpty()
        val pin = secrets["pin"]?.trim().orEmpty()
        val userId = (secrets["user_id"] ?: secrets["fy_id"])?.trim().orEmpty()
        val redirectUri = secrets["redirect_uri"]?.trim().orEmpty()
        if (appId.isBlank() || secretId.isBlank() || totpSecret.isBlank() ||
            pin.isBlank() || userId.isBlank() || redirectUri.isBlank()
        ) {
            throw ProviderError(
                "FYERS auto-login requires App ID, Secret ID, TOTP Secret, PIN, User ID, and Redirect URL.",
                null,
                "auth_error"
            )
        }

        val vagatorBase = ((config["vagator_base_url"] as? String)?.ifBlank { null } ?: fyersVagatorBaseUrl).trimEnd('/')
        val apiBase = ((config["base_url"] as? String)?.ifBlank { null } ?: fyersBaseUrl).trimEnd('/')
        val noRedirectClient = client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        fyersAuthMutex.withLock {
            fun postJsonStep(
                httpClient: OkHttpClient,
                url: String,
                bodyJson: JSONObject,
                stepName: String,
                bearerToken: String? = null,
                allowRedirectStatus: Boolean = false
            ): Pair<JSONObject, String?> {
                val builder = Request.Builder()
                    .url(url)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("User-Agent", "SignalAnalyzer/1.0")
                if (!bearerToken.isNullOrBlank()) {
                    builder.header("Authorization", "Bearer $bearerToken")
                }
                val req = builder.post(bodyJson.toString().toRequestBody(JSON_MEDIA)).build()
                try {
                    httpClient.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        val location = resp.header("Location")
                        val isRedirectOk = allowRedirectStatus && resp.code in setOf(301, 302, 303, 307, 308)
                        if (!resp.isSuccessful && !isRedirectOk) {
                            val parsed = runCatching { JSONObject(raw) }.getOrNull()
                            val fyersCode = parsed?.takeIf { it.has("code") }?.optInt("code", 0)
                            val msg = parsed?.optString("message").orEmpty().ifBlank { raw }
                            val safeMsg = ProviderErrorClassifier.sanitize(msg).ifBlank { "HTTP ${resp.code}" }
                            val cat = when {
                                resp.code == 429 || fyersCode == -429 -> "rate_limited"
                                else -> ProviderErrorClassifier.classify(resp.code, msg, isAuthEndpoint = true)
                            }
                            throw ProviderError("FYERS $stepName HTTP ${resp.code}: $safeMsg", resp.code, cat)
                        }
                        val parsed = if (raw.isNotBlank()) {
                            runCatching { JSONObject(raw) }.getOrElse {
                                if (isRedirectOk && !location.isNullOrBlank()) JSONObject()
                                else throw ProviderError("FYERS $stepName returned invalid JSON.", resp.code, "auth_error")
                            }
                        } else {
                            JSONObject()
                        }
                        return parsed to location
                    }
                } catch (e: ProviderError) {
                    throw e
                } catch (e: IOException) {
                    throw ProviderError(
                        "FYERS $stepName network error: ${ProviderErrorClassifier.sanitize(e.message)}",
                        null,
                        "network_error"
                    )
                } catch (e: Exception) {
                    throw ProviderError(
                        "FYERS $stepName failed: ${ProviderErrorClassifier.sanitize(e.message)}",
                        null,
                        ProviderErrorClassifier.classify(null, e.message, isAuthEndpoint = true)
                    )
                }
            }

            fun extractRequestKey(payload: JSONObject, stepName: String): String {
                val status = payload.optString("s", "").lowercase(Locale.US)
                val code = if (payload.has("code")) payload.optInt("code", 0) else 0
                if (status == "error" || code < 0) {
                    val msg = ProviderErrorClassifier.sanitize(payload.optString("message").ifBlank { "$stepName error $code" })
                    val cat = if (code == -429) "rate_limited" else "auth_error"
                    throw ProviderError("FYERS $stepName failed ($code): $msg", if (code == -429) 429 else 401, cat)
                }
                val rk = payload.optString("request_key", "")
                    .ifBlank { payload.optJSONObject("data")?.optString("request_key", "").orEmpty() }
                if (rk.isBlank()) {
                    throw ProviderError("FYERS $stepName did not return request_key.", 401, "auth_error")
                }
                return rk
            }

            // Step 1: Send Login OTP (send_login_otp_v2 expects Base64-encoded fy_id)
            val normUserId = userId.trim().uppercase(Locale.US)
            val encodedFyId = normUserId.encodeUtf8().base64()
            val (step1Payload, _) = postJsonStep(
                client,
                "$vagatorBase/vagator/v2/send_login_otp_v2",
                JSONObject().put("fy_id", encodedFyId).put("app_id", "2"),
                "send_login_otp_v2"
            )
            val reqKey1 = extractRequestKey(step1Payload, "send_login_otp_v2")

            // Step 2: Verify RFC 6238 TOTP
            val otp = TotpGenerator.generate(totpSecret, clock().epochSecond)
            val (step2Payload, _) = postJsonStep(
                client,
                "$vagatorBase/vagator/v2/verify_otp",
                JSONObject().put("request_key", reqKey1).put("otp", otp),
                "verify_otp"
            )
            val reqKey2 = extractRequestKey(step2Payload, "verify_otp")

            // Step 3: Verify PIN (verify_pin_v2 expects Base64-encoded identifier)
            val encodedPin = pin.trim().encodeUtf8().base64()
            val (step3Payload, _) = postJsonStep(
                client,
                "$vagatorBase/vagator/v2/verify_pin_v2",
                JSONObject()
                    .put("request_key", reqKey2)
                    .put("identity_type", "pin")
                    .put("identifier", encodedPin),
                "verify_pin_v2"
            )
            val step3Status = step3Payload.optString("s", "").lowercase(Locale.US)
            val step3Code = if (step3Payload.has("code")) step3Payload.optInt("code", 0) else 0
            if (step3Status == "error" || step3Code < 0) {
                val msg = ProviderErrorClassifier.sanitize(step3Payload.optString("message").ifBlank { "Invalid PIN" })
                throw ProviderError("FYERS verify_pin_v2 failed ($step3Code): $msg", 401, "auth_error")
            }
            val vagatorJwt = step3Payload.optJSONObject("data")?.optString("access_token").orEmpty()
                .ifBlank { step3Payload.optString("access_token", "") }
            if (vagatorJwt.isBlank()) {
                throw ProviderError("FYERS verify_pin_v2 did not return an intermediate access_token.", 401, "auth_error")
            }

            // Step 4: Request auth_code via /api/v3/token
            val appIdPrefix = appId.substringBefore("-")
            val appType = appId.substringAfter("-", "100").ifBlank { "100" }
            val (step4Payload, step4Location) = postJsonStep(
                noRedirectClient,
                "$apiBase/api/v3/token",
                JSONObject().apply {
                    put("fyers_id", normUserId)
                    put("app_id", appIdPrefix)
                    put("redirect_uri", redirectUri)
                    put("appType", appType)
                    put("code_challenge", "")
                    put("state", "signal_analyzer")
                    put("scope", "")
                    put("nonce", "")
                    put("response_type", "code")
                    put("create_cookie", true)
                },
                "token",
                bearerToken = vagatorJwt,
                allowRedirectStatus = true
            )
            val redirectTarget = step4Payload.optString("Url", "")
                .ifBlank { step4Payload.optString("url", "") }
                .ifBlank { step4Payload.optJSONObject("data")?.optString("Url", "").orEmpty() }
                .ifBlank { step4Location.orEmpty() }
            val authCode = extractAuthCodeFromUrl(redirectTarget)
            if (authCode.isNullOrBlank()) {
                val msg = ProviderErrorClassifier.sanitize(step4Payload.optString("message").ifBlank { "Missing auth_code in /api/v3/token response." })
                throw ProviderError("FYERS token exchange failed: $msg", 401, "auth_error")
            }

            // Step 5: Exchange auth_code + appIdHash for final daily access_token
            exchangeFyersAuthCodeInternal(apiBase, appId, secretId, authCode)
        }
    }

    override suspend fun exchangeFyersAuthCode(
        appId: String,
        secretId: String,
        authCodeOrRedirectUrl: String,
        config: Map<String, Any?>
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val cleanAppId = appId.trim()
        val cleanSecretId = secretId.trim()
        if (cleanAppId.isBlank() || cleanSecretId.isBlank()) {
            throw ProviderError("FYERS App ID and Secret ID are required to exchange auth_code.", null, "auth_error")
        }
        val authCode = parseFyersRedirectAuthCode(authCodeOrRedirectUrl)
            ?: throw ProviderError("Missing or invalid FYERS auth_code / redirect URL.", null, "auth_error")
        val apiBase = ((config["base_url"] as? String)?.ifBlank { null } ?: fyersBaseUrl).trimEnd('/')
        exchangeFyersAuthCodeInternal(apiBase, cleanAppId, cleanSecretId, authCode)
    }

    private fun sanitizeFyersSecrets(text: String?, vararg secretsToScrub: String): String {
        var result = ProviderErrorClassifier.sanitize(text)
        for (s in secretsToScrub) {
            if (s.isNotBlank()) {
                result = result.replace(s, "REDACTED")
            }
        }
        return result
    }

    private fun exchangeFyersAuthCodeInternal(
        apiBase: String,
        appId: String,
        secretId: String,
        authCode: String
    ): Pair<String, String> {
        val appIdHash = computeFyersAppIdHash(appId, secretId)
        val bodyJson = JSONObject().apply {
            put("grant_type", "authorization_code")
            put("appIdHash", appIdHash)
            put("code", authCode)
        }
        val req = Request.Builder()
            .url("$apiBase/api/v3/validate-authcode")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("User-Agent", "SignalAnalyzer/1.0")
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA))
            .build()

        val payload: JSONObject
        try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val parsed = runCatching { JSONObject(raw) }.getOrNull()
                    val fyersCode = parsed?.takeIf { it.has("code") }?.optInt("code", 0)
                    val msg = parsed?.optString("message").orEmpty().ifBlank { raw }
                    val safeMsg = sanitizeFyersSecrets(msg, secretId, authCode, appIdHash).ifBlank { "HTTP ${resp.code}" }
                    val cat = when {
                        resp.code == 429 || fyersCode == -429 -> "rate_limited"
                        else -> ProviderErrorClassifier.classify(resp.code, msg, isAuthEndpoint = true)
                    }
                    throw ProviderError("FYERS validate-authcode HTTP ${resp.code}: $safeMsg", resp.code, cat)
                }
                payload = runCatching { JSONObject(raw) }.getOrElse {
                    throw ProviderError("FYERS validate-authcode returned invalid JSON.", resp.code, "auth_error")
                }
            }
        } catch (e: ProviderError) {
            throw e
        } catch (e: IOException) {
            throw ProviderError(
                "FYERS validate-authcode network error: ${sanitizeFyersSecrets(e.message, secretId, authCode, appIdHash)}",
                null,
                "network_error"
            )
        } catch (e: Exception) {
            throw ProviderError(
                "FYERS validate-authcode failed: ${sanitizeFyersSecrets(e.message, secretId, authCode, appIdHash)}",
                null,
                ProviderErrorClassifier.classify(null, e.message, isAuthEndpoint = true)
            )
        }

        val status = payload.optString("s", "").lowercase(Locale.US)
        val code = if (payload.has("code")) payload.optInt("code", 0) else 0
        if (status == "error" || code < 0) {
            val msg = sanitizeFyersSecrets(
                payload.optString("message").ifBlank { "validate-authcode error $code" },
                secretId,
                authCode,
                appIdHash
            )
            throw ProviderError("FYERS validate-authcode failed ($code): $msg", 401, "auth_error")
        }
        val dailyToken = payload.optString("access_token", "")
            .ifBlank { payload.optJSONObject("data")?.optString("access_token", "").orEmpty() }
        if (dailyToken.isBlank()) {
            throw ProviderError("FYERS validate-authcode did not return access_token.", 401, "auth_error")
        }
        return dailyToken to clock().toString()
    }

    override suspend fun fetchYahooFinanceCandles(
        symbol: String,
        interval: String,
        start: Instant,
        end: Instant
    ): List<Candle> = withContext(Dispatchers.IO) {
        val cleanSym = symbol.trim()
        if (cleanSym.isBlank()) {
            throw ProviderError("Yahoo Finance cannot fetch candles: missing symbol.", null, "provider_error")
        }
        val base = yahooBaseUrl.trim().ifBlank { "https://query1.finance.yahoo.com" }.trimEnd('/')
        val baseUrl = "$base/v8/finance/chart".toHttpUrlOrNull()
            ?: throw ProviderError("Invalid Yahoo Finance base URL.")

        val maxChunk = Duration.ofDays(6)
        val out = mutableListOf<Candle>()
        var cursor = start
        val effectiveEnd = if (end.isAfter(start)) end else start.plusSeconds(60)
        while (cursor.isBefore(effectiveEnd)) {
            val next = cursor.plus(maxChunk)
            val sliceEnd = if (next.isBefore(effectiveEnd)) next else effectiveEnd
            val period1 = cursor.epochSecond
            val period2 = maxOf(period1 + 60L, sliceEnd.epochSecond)

            val url = baseUrl.newBuilder()
                .addPathSegment(cleanSym)
                .addQueryParameter("interval", interval.ifBlank { "1m" })
                .addQueryParameter("period1", period1.toString())
                .addQueryParameter("period2", period2.toString())
                .addQueryParameter("includePrePost", "true")
                .build()

            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) SignalAnalyzer/1.0")
                .header("Accept", "application/json")
                .get()
                .build()

            val payload: JSONObject = try {
                client.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val cat = ProviderErrorClassifier.classify(resp.code, body)
                        throw ProviderError(
                            "Yahoo Finance HTTP ${resp.code} ($cleanSym): ${ProviderErrorClassifier.sanitize(body)}",
                            resp.code,
                            cat
                        )
                    }
                    JSONObject(body)
                }
            } catch (e: ProviderError) {
                throw e
            } catch (e: IOException) {
                throw ProviderError("Yahoo Finance network error ($cleanSym): ${ProviderErrorClassifier.sanitize(e.message)}", null, "network_error")
            } catch (e: Exception) {
                throw ProviderError("Yahoo Finance fetch failed ($cleanSym): ${ProviderErrorClassifier.sanitize(e.message)}", null, "provider_error")
            }

            val chart = payload.optJSONObject("chart")
            val err = chart?.optJSONObject("error")
            if (err != null && !err.optString("description").isNullOrBlank()) {
                throw ProviderError("Yahoo Finance error ($cleanSym): ${err.optString("description")}", null, "provider_error")
            }
            val result = chart?.optJSONArray("result")?.optJSONObject(0)
            val timestamps = result?.optJSONArray("timestamp")
            val quote = result?.optJSONObject("indicators")?.optJSONArray("quote")?.optJSONObject(0)
            if (timestamps != null && quote != null) {
                val opens = quote.optJSONArray("open")
                val highs = quote.optJSONArray("high")
                val lows = quote.optJSONArray("low")
                val closes = quote.optJSONArray("close")
                val vols = quote.optJSONArray("volume")
                for (i in 0 until timestamps.length()) {
                    val epochSec = timestamps.optLong(i, -1L)
                    if (epochSec <= 0L) continue
                    if (opens == null || highs == null || lows == null || closes == null) continue
                    if (opens.isNull(i) || highs.isNull(i) || lows.isNull(i) || closes.isNull(i)) continue
                    val o = opens.optDouble(i)
                    val h = highs.optDouble(i)
                    val l = lows.optDouble(i)
                    val c = closes.optDouble(i)
                    if (o.isNaN() || h.isNaN() || l.isNaN() || c.isNaN()) continue
                    val v = if (vols != null && !vols.isNull(i)) vols.optDouble(i, 0.0).let { if (it.isNaN()) 0.0 else it } else 0.0
                    out += Candle(
                        provider = "yahoo_finance",
                        symbol = cleanSym,
                        exchange = "FUTURES",
                        interval = interval.ifBlank { "1m" },
                        candleTimestamp = Instant.ofEpochSecond(epochSec).truncatedTo(ChronoUnit.MINUTES).toString(),
                        open = o,
                        high = h,
                        low = l,
                        close = c,
                        volume = v
                    )
                }
            }
            if (!sliceEnd.isBefore(effectiveEnd)) break
            cursor = sliceEnd
        }
        out
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        fun normalizeTwelveDataSymbol(symbol: String): String {
            val raw = symbol.trim().uppercase(Locale.US)
            if (raw.isEmpty()) return ""
            val compact = raw.replace(Regex("[\\s/_\\-]+"), "")
            return when (compact) {
                "USOIL", "WTI", "WTIUSD", "XTIUSD" -> "WTI/USD"
                "UKOIL", "BRENT", "BRENTUSD", "XBRUSD" -> "XBR/USD"
                "NAS100", "US100", "USTEC", "NASDAQ100", "NASDAQ", "NDX" -> "NDX"
                "US30", "DJ30", "DOW30", "DOWJONES", "DJI" -> "DJI"
                "BTCUSD" -> "BTC/USD"
                "ETHUSD" -> "ETH/USD"
                "CL" -> "CL"
                else -> if ("/" in raw) raw else if (Regex("^[A-Z]{6}$").matches(compact)) {
                    "${compact.substring(0, 3)}/${compact.substring(3)}"
                } else {
                    raw
                }
            }
        }

        fun twelveDataCandidateSymbols(symbol: String): List<String> {
            val primary = normalizeTwelveDataSymbol(symbol)
            if (primary.isBlank()) return emptyList()
            return if (primary == "WTI/USD") listOf("WTI/USD", "CL") else listOf(primary)
        }

        fun twelveDataFuturesFallbackSymbol(symbol: String): String? {
            val compact = symbol.trim().uppercase(Locale.US).replace(Regex("[\\s/_\\-]+"), "")
            return when (compact) {
                "USOIL", "WTI", "WTIUSD", "XTIUSD", "CL" -> "CL=F"
                "NAS100", "US100", "USTEC", "NASDAQ100", "NASDAQ", "NDX" -> "NQ=F"
                "US30", "DJ30", "DOW30", "DOWJONES", "DJI" -> "YM=F"
                else -> null
            }
        }

        fun normalizeBinanceSymbol(symbol: String): String {
            val compact = symbol.trim().uppercase(Locale.US).replace(Regex("[\\s/_\\-]+"), "")
            if (compact.isEmpty()) return ""
            return when (compact) {
                "BTCUSD" -> "BTCUSDT"
                "ETHUSD" -> "ETHUSDT"
                "SOLUSD" -> "SOLUSDT"
                "XRPUSD" -> "XRPUSDT"
                "BNBUSD" -> "BNBUSDT"
                "DOGEUSD" -> "DOGEUSDT"
                "ADAUSD" -> "ADAUSDT"
                "AVAXUSD" -> "AVAXUSDT"
                "LINKUSD" -> "LINKUSDT"
                "DOTUSD" -> "DOTUSDT"
                "LTCUSD" -> "LTCUSDT"
                "BCHUSD" -> "BCHUSDT"
                else -> compact
            }
        }

        val BINANCE_INTERVALS = setOf("1m", "3m", "5m", "15m", "30m", "1h", "2h", "4h", "1d")
        val TWELVE_DATA_INTERVALS = setOf("1min", "5min", "15min", "1h", "4h", "1day")
        val ANGEL_INTERVALS = setOf(
            "ONE_MINUTE", "THREE_MINUTE", "FIVE_MINUTE", "TEN_MINUTE",
            "FIFTEEN_MINUTE", "THIRTY_MINUTE", "ONE_HOUR", "ONE_DAY"
        )
        val FYERS_SECONDS_INTERVALS = setOf("5S", "10S", "15S", "30S", "45S")
        val FYERS_MINUTE_INTERVALS = setOf("1", "2", "3", "5", "10", "15", "20", "30", "45", "60", "120", "180", "240")
        val FYERS_DAILY_INTERVALS = setOf("1D", "D")
        val FYERS_INTRADAY_INTERVALS = FYERS_SECONDS_INTERVALS + FYERS_MINUTE_INTERVALS
        val FYERS_INTERVALS = FYERS_INTRADAY_INTERVALS + FYERS_DAILY_INTERVALS
        val FYERS_INTERVAL_MAP = mapOf(
            "1m" to "1", "1min" to "1", "ONE_MINUTE" to "1", "1" to "1",
            "2m" to "2", "2min" to "2", "2" to "2",
            "3m" to "3", "3min" to "3", "THREE_MINUTE" to "3", "3" to "3",
            "5m" to "5", "5min" to "5", "FIVE_MINUTE" to "5", "5" to "5",
            "10m" to "10", "10min" to "10", "TEN_MINUTE" to "10", "10" to "10",
            "15m" to "15", "15min" to "15", "FIFTEEN_MINUTE" to "15", "15" to "15",
            "20m" to "20", "30m" to "30", "30min" to "30", "THIRTY_MINUTE" to "30", "30" to "30",
            "45m" to "45",
            "1h" to "60", "60m" to "60", "ONE_HOUR" to "60", "60" to "60",
            "2h" to "120", "4h" to "240",
            "1d" to "1D", "1day" to "1D", "ONE_DAY" to "1D", "D" to "1D", "1D" to "1D"
        )
        val FYERS_AUTH_ERROR_CODES = setOf(-15, -16, -17, -18, -352)
        const val FYERS_INTRADAY_MAX_HISTORY_DAYS = 365L
        const val FYERS_MINUTE_CHUNK_DAYS = 100L
        const val FYERS_DAILY_CHUNK_DAYS = 365L
        const val FYERS_SECONDS_CHUNK_DAYS = 30L

        fun fyersMaxChunkSeconds(resolution: String): Long = when (resolution) {
            in FYERS_DAILY_INTERVALS -> FYERS_DAILY_CHUNK_DAYS * 86_400L - 1L
            in FYERS_SECONDS_INTERVALS -> FYERS_SECONDS_CHUNK_DAYS * 86_400L - 1L
            else -> FYERS_MINUTE_CHUNK_DAYS * 86_400L - 1L
        }

        /**
         * Clamps [start, end] to completed candles (prior to current minute) and FYERS Standard
         * 1-year intraday history window. Returns null if no completed candles can exist in range.
         */
        fun normalizeFyersWindow(
            resolution: String,
            start: Instant,
            end: Instant,
            now: Instant = Instant.now()
        ): Pair<Instant, Instant>? {
            val currentMinuteStart = now.truncatedTo(ChronoUnit.MINUTES)
            val maxCompleted = currentMinuteStart.minusSeconds(1L)
            val cappedEnd = if (!end.isBefore(currentMinuteStart)) maxCompleted else end
            val cleanStart = if (resolution in FYERS_MINUTE_INTERVALS) start.truncatedTo(ChronoUnit.MINUTES) else start
            if (cappedEnd.isBefore(cleanStart)) return null

            if (resolution in FYERS_INTRADAY_INTERVALS) {
                val intradayFloor = now.minus(Duration.ofDays(FYERS_INTRADAY_MAX_HISTORY_DAYS))
                if (cappedEnd.isBefore(intradayFloor)) {
                    throw ProviderError(
                        "Requested range is older than FYERS Standard 1-year ($FYERS_INTRADAY_MAX_HISTORY_DAYS-day) intraday history limit.",
                        null,
                        "provider_error"
                    )
                }
                val boundedStart = if (cleanStart.isBefore(intradayFloor)) intradayFloor else cleanStart
                if (cappedEnd.isBefore(boundedStart)) return null
                return boundedStart to cappedEnd
            }
            return cleanStart to cappedEnd
        }

        fun sliceFyersEpochChunks(
            startEpoch: Long,
            endEpoch: Long,
            maxChunkSeconds: Long = FYERS_MINUTE_CHUNK_DAYS * 86_400L - 1L
        ): List<Pair<Long, Long>> {
            if (endEpoch < startEpoch || maxChunkSeconds <= 0L) return emptyList()
            val out = mutableListOf<Pair<Long, Long>>()
            var cursor = startEpoch
            while (cursor <= endEpoch) {
                val chunkEnd = minOf(endEpoch, cursor + maxChunkSeconds)
                out += cursor to chunkEnd
                if (chunkEnd >= endEpoch) break
                cursor = chunkEnd + 1L
            }
            return out
        }

        fun computeFyersAppIdHash(appId: String, secretId: String): String {
            val raw = "${appId.trim()}:${secretId.trim()}".toByteArray(Charsets.UTF_8)
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(raw)
            return digest.joinToString("") { "%02x".format(Locale.US, it) }
        }

        fun buildFyersAuthUrl(
            appId: String,
            redirectUri: String,
            baseUrl: String = "https://api-t1.fyers.in",
            state: String = "signal_analyzer"
        ): String {
            val cleanAppId = appId.trim()
            val cleanRedirect = redirectUri.trim()
            if (cleanAppId.isBlank() || cleanRedirect.isBlank()) {
                throw ProviderError("FYERS App ID and Redirect URL are required.", null, "auth_error")
            }
            val base = baseUrl.trim().ifBlank { "https://api-t1.fyers.in" }.trimEnd('/')
            val httpUrl = "$base/api/v3/generate-authcode".toHttpUrlOrNull()
                ?: throw ProviderError("Invalid FYERS base URL.", null, "provider_error")
            return httpUrl.newBuilder()
                .addQueryParameter("client_id", cleanAppId)
                .addQueryParameter("redirect_uri", cleanRedirect)
                .addQueryParameter("response_type", "code")
                .addQueryParameter("state", state)
                .build()
                .toString()
        }

        fun extractAuthCodeFromUrl(url: String?): String? {
            if (url.isNullOrBlank()) return null
            val parsed = url.trim().toHttpUrlOrNull()
            val qp = parsed?.queryParameter("auth_code")?.trim()
            if (!qp.isNullOrEmpty()) return qp
            val match = Regex("[?&]auth_code=([^&#\\s]+)").find(url)
            return match?.groupValues?.getOrNull(1)?.let {
                try {
                    java.net.URLDecoder.decode(it, "UTF-8")
                } catch (_: Exception) {
                    it
                }
            }?.takeIf { it.isNotBlank() }
        }

        fun parseFyersRedirectAuthCode(authCodeOrRedirectUrl: String?): String? {
            val trimmed = authCodeOrRedirectUrl?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            extractAuthCodeFromUrl(trimmed)?.let { return it }
            val lower = trimmed.lowercase(Locale.US)
            if (lower.startsWith("http://") || lower.startsWith("https://") ||
                "auth_code=" in lower || "?" in trimmed || "&" in trimmed
            ) {
                return null
            }
            return trimmed
        }

        val BINANCE_DEFAULT_ENDPOINTS = listOf(
            Triple("https://fapi.binance.com", "/fapi/v1/klines", "USD-M"),
            Triple("https://fapi1.binance.com", "/fapi/v1/klines", "USD-M"),
            Triple("https://fapi2.binance.com", "/fapi/v1/klines", "USD-M"),
            Triple("https://fapi3.binance.com", "/fapi/v1/klines", "USD-M"),
            Triple("https://fapi4.binance.com", "/fapi/v1/klines", "USD-M"),
            Triple("https://data-api.binance.vision", "/api/v3/klines", "SPOT_MIRROR")
        )

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .dns(BinanceDoHDns())
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()
    }
}
