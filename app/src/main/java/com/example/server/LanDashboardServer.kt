package com.example.server

import com.example.data.local.IntegrationEntity
import com.example.data.local.NotificationJoinedRow
import com.example.data.local.RawNotificationEntity
import com.example.data.local.SignalFormatTemplateEntity
import com.example.data.provider.ProviderError
import com.example.data.repository.EnrichedSignal
import com.example.data.repository.MultiStrikeComparisonSetup
import com.example.data.repository.SignalChartData
import com.example.data.repository.SignalEditPayload
import com.example.data.repository.SignalRepository
import com.example.domain.model.AppEvent
import com.example.domain.model.ChannelGroupAnalyticsRow
import com.example.domain.model.ChannelGroupSummary
import com.example.domain.model.ContractExpiryOption
import com.example.domain.model.DefaultSlCategoryRule
import com.example.domain.model.FilteredPnlSummary
import com.example.domain.model.SourceNotificationRow
import com.example.domain.parser.CustomFormatTemplateEngine
import com.example.domain.parser.DefaultRulesEngine
import com.example.domain.parser.ExpectedSignalFields
import com.example.domain.parser.FormatTemplateRuleSpec
import com.example.domain.parser.LearnedTemplateDraft
import com.example.domain.parser.SignalParser
import com.example.domain.parser.TemplateAnchorHints
import com.example.data.repository.PlaygroundFilterSpec
import com.example.domain.playground.PlaygroundRuleConfig
import com.example.service.BackgroundHealthTracker
import com.example.util.JsonUtils
import com.example.util.TimeUtils
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.origin
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

data class ServerRuntimeInfo(
    val running: Boolean,
    val bindHost: String,
    val port: Int,
    val lanEnabled: Boolean,
    val activeWsClients: Int,
    val dedicatedProcessingEnabled: Boolean = false
)

class LanDashboardServer(
    private val repository: SignalRepository,
    private val authManager: LanAuthManager,
    private val assetLoader: (String) -> ByteArray?,
    private val runtimeStatusProvider: () -> ServerRuntimeInfo = {
        ServerRuntimeInfo(running = true, bindHost = "127.0.0.1", port = 0, lanEnabled = false, activeWsClients = 0)
    },
    private val backgroundHealthTracker: BackgroundHealthTracker? = null
) {
    private var engine: EmbeddedServer<*, *>? = null
    private var bgScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var currentHost: String = "127.0.0.1"
    private var currentPort: Int = 8765
    private val wsClients = AtomicInteger(0)

    fun activeWsClientCount(): Int = wsClients.get()

    fun isRunning(): Boolean = engine != null

    suspend fun actualPort(): Int {
        val eng = engine ?: return currentPort
        return try {
            eng.engine.resolvedConnectors().firstOrNull()?.port ?: currentPort
        } catch (_: Exception) {
            currentPort
        }
    }

    @Synchronized
    fun start(bindHost: String, port: Int) {
        if (engine != null) stop()
        bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        currentHost = bindHost
        currentPort = port
        val server = embeddedServer(CIO, port = port, host = bindHost) {
            install(WebSockets) {
                pingPeriod = 20.seconds
                timeout = 30.seconds
                maxFrameSize = 1024 * 64
                masking = false
            }

            routing {
                get("/") { serveAsset(call, "index.html", ContentType.Text.Html) }
                get("/style.css") { serveAsset(call, "style.css", ContentType.Text.CSS) }
                get("/app.js") { serveAsset(call, "app.js", ContentType.Application.JavaScript) }
                get("/playground.js") { serveAsset(call, "playground.js", ContentType.Application.JavaScript) }
                get("/static/style.css") { serveAsset(call, "style.css", ContentType.Text.CSS) }
                get("/static/app.js") { serveAsset(call, "app.js", ContentType.Application.JavaScript) }
                get("/static/playground.js") { serveAsset(call, "playground.js", ContentType.Application.JavaScript) }

                webSocket("/ws/events") {
                    val remoteHost = call.request.origin.remoteAddress
                    if (!authManager.isAllowedLanAddress(remoteHost)) {
                        close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "LAN access only"))
                        return@webSocket
                    }
                    if (authManager.isRateLimited(remoteHost)) {
                        close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Rate limited"))
                        return@webSocket
                    }

                    val firstFrame = withTimeoutOrNull(10_000L) { incoming.receiveCatching().getOrNull() }
                    val authText = (firstFrame as? Frame.Text)?.readText().orEmpty()
                    val token = try {
                        val obj = JSONObject(authText)
                        if (obj.optString("type") == "auth") obj.optString("token", "") else ""
                    } catch (_: Exception) {
                        ""
                    }
                    if (!authManager.verifyAnyToken(token)) {
                        authManager.recordAuthFailure(remoteHost)
                        send(Frame.Text(JSONObject(mapOf("type" to "auth_error", "error" to "Unauthorized")).toString()))
                        close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Unauthorized"))
                        return@webSocket
                    }
                    authManager.clearAuthFailures(remoteHost)
                    wsClients.incrementAndGet()
                    try {
                        val collectJob = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                            repository.eventBus.events.collect { ev ->
                                send(Frame.Text(eventToJson(ev).toString()))
                            }
                        }
                        send(Frame.Text(JSONObject(mapOf("type" to "auth_ok")).toString()))
                        try {
                            for (frame in incoming) {
                                if (frame is Frame.Text && frame.readText().trim() == "ping") {
                                    send(Frame.Text("""{"type":"pong"}"""))
                                }
                            }
                        } finally {
                            collectJob.cancel()
                        }
                    } finally {
                        wsClients.decrementAndGet()
                    }
                }

                route("/api/v1") { registerApiRoutes() }
                route("/api") { registerApiRoutes() }
            }
        }
        server.start(wait = false)
        engine = server
    }

    @Synchronized
    fun stop() {
        try {
            engine?.stop(500, 1500)
        } catch (_: Exception) {
        } finally {
            engine = null
            runCatching { bgScope.cancel() }
        }
    }

    private suspend fun serveAsset(call: ApplicationCall, name: String, contentType: ContentType) {
        val remote = call.request.origin.remoteAddress
        if (!authManager.isAllowedLanAddress(remote)) {
            call.respondJsonError(HttpStatusCode.Forbidden, "Access restricted to private LAN addresses.")
            return
        }
        call.addSecurityHeaders(isApi = false)
        if (name == "index.html") {
            call.response.header(HttpHeaders.CacheControl, "no-cache, no-store, must-revalidate")
        } else {
            call.response.header(HttpHeaders.CacheControl, "no-cache")
        }
        val bytes = assetLoader(name)
        if (bytes == null) {
            call.respondText("Asset not found: $name", status = HttpStatusCode.NotFound)
        } else {
            call.respondBytes(bytes, contentType)
        }
    }

    private fun Route.registerApiRoutes() {
        post("/auth/pair") {
            val remote = call.request.origin.remoteAddress
            if (!authManager.isAllowedLanAddress(remote)) {
                return@post call.respondJsonError(HttpStatusCode.Forbidden, "Access restricted to private LAN addresses.")
            }
            if (authManager.isRateLimited(remote)) {
                return@post call.respondJsonError(HttpStatusCode.TooManyRequests, "Too many failed authentication attempts. Wait 60 seconds.")
            }
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val supplied = body.optString("token", "").trim()
            if (!authManager.verifyBearerToken(supplied)) {
                authManager.recordAuthFailure(remote)
                return@post call.respondJsonError(HttpStatusCode.Unauthorized, "Invalid access token.")
            }
            authManager.clearAuthFailures(remote)
            val (sessionToken, ttl) = authManager.issueSessionToken()
            call.respondJson(
                JSONObject().apply {
                    put("ok", true)
                    put("session_token", sessionToken)
                    put("expires_in", ttl)
                }
            )
        }

        get("/server/status") {
            if (!call.requireAuth()) return@get
            val info = runtimeStatusProvider()
            call.respondJson(
                JSONObject().apply {
                    put("running", info.running)
                    put("bind_host", info.bindHost)
                    put("port", info.port)
                    put("lan_enabled", info.lanEnabled)
                    put("active_ws_clients", wsClients.get())
                    put("dedicated_processing_enabled", info.dedicatedProcessingEnabled)
                }
            )
        }

        get("/service/health") {
            if (!call.requireAuth()) return@get
            val tracker = backgroundHealthTracker
            if (tracker == null) {
                call.respondJson(JSONObject().put("available", false))
                return@get
            }
            tracker.refreshNow()
            val snap = tracker.snapshot.value
            val info = runtimeStatusProvider()
            val bucketsArr = JSONArray()
            snap.buckets.forEach { b ->
                bucketsArr.put(
                    JSONObject().apply {
                        put("minute_epoch", b.minuteEpoch)
                        put("status", b.status.name.lowercase(Locale.US))
                        put("max_tick_ms", b.maxTickDurationMs)
                        put("gap_seconds", b.gapSeconds)
                    }
                )
            }
            val incArr = JSONArray()
            snap.incidents.forEach { inc ->
                incArr.put(
                    JSONObject().apply {
                        put("id", inc.id)
                        put("kind", inc.kind)
                        put("started_at_ms", inc.startedAtMs)
                        put("ended_at_ms", inc.endedAtMs)
                        put("duration_sec", inc.durationSec)
                        put("detail", inc.detail)
                    }
                )
            }
            call.respondJson(
                JSONObject().apply {
                    put("available", true)
                    put("service_running", info.running)
                    put("expected_running", snap.expectedRunning)
                    put("last_heartbeat_ms", snap.lastHeartbeatMs ?: JSONObject.NULL)
                    put("last_scheduler_tick_ms", snap.lastSchedulerTickMs ?: JSONObject.NULL)
                    put("last_scheduler_duration_ms", snap.lastSchedulerDurationMs)
                    put("is_scheduler_busy", snap.isSchedulerBusy)
                    put("live_stall_seconds", snap.liveStallSeconds)
                    put("uptime_24h_pct", snap.uptime24hPct)
                    put("active_minutes_24h", snap.activeMinutes24h)
                    put("downtime_seconds_24h", snap.downtimeSeconds24h)
                    put("longest_gap_seconds_24h", snap.longestGapSeconds24h)
                    put("outage_count_24h", snap.outageCount24h)
                    put("last_os_exit_reason", snap.lastOsExitReason ?: JSONObject.NULL)
                    put("ignoring_battery_optimizations", snap.ignoringBatteryOptimizations)
                    put("buckets", bucketsArr)
                    put("incidents", incArr)
                }
            )
        }

        post("/service/health/clear") {
            if (!call.requireAuth()) return@post
            backgroundHealthTracker?.clearHistory()
            call.respondJson(JSONObject().put("ok", true))
        }

        get("/overview") {
            if (!call.requireAuth()) return@get
            val categoryParam = call.request.queryParameters["category"].orEmpty()
            val lean = call.request.queryParameters["lean"] == "1"
            val ov = repository.getOverview(category = categoryParam, includeExtras = !lean)
            val metricsObj = JSONObject().apply {
                put("notifications", ov.notifications)
                put("parsed", ov.parsed)
                put("today", ov.today)
                put("today_parsed", ov.todayParsed)
                put("selected_category", ov.selectedCategory)
                put("target_hits", ov.targetHits)
                put("stop_loss_hits", ov.stopLossHits)
                put("pending", ov.pending)
                put("entry_rate", ov.entryRate)
                put("win_rate", ov.winRate)
                put("pnl_inr", ov.pnlInr)
                put("pnl_usd", ov.pnlUsd)
            }
            call.respondJson(
                JSONObject().apply {
                    put("selected_category", ov.selectedCategory)
                    put("metrics", metricsObj)
                    put("notifications", ov.notifications)
                    put("parsed", ov.parsed)
                    put("today", ov.today)
                    put("today_parsed", ov.todayParsed)
                    put("today_ist_label", ov.todayIstLabel)
                    put("target_hits", ov.targetHits)
                    put("stop_loss_hits", ov.stopLossHits)
                    put("pending", ov.pending)
                    put("entry_rate", ov.entryRate)
                    put("win_rate", ov.winRate)
                    put("pnl_inr", ov.pnlInr)
                    put("pnl_usd", ov.pnlUsd)
                    put("categories", JSONArray(ov.categories.map { JSONObject(mapOf("name" to it.first, "value" to it.second)) }))
                    put("channels", JSONArray(ov.channels.map { JSONObject(mapOf("name" to it.first, "value" to it.second)) }))
                    put("recent_notifications", JSONArray(ov.recentNotifications.map { rawNotifToJson(it) }))
                    put("recent_signals", JSONArray(ov.recentSignals.map { enrichedSignalToJson(it, lean = true) }))
                    put("sync", ov.latestSync?.let { syncLogToJson(it) } ?: JSONObject.NULL)
                    put("latest_sync", ov.latestSync?.let { syncLogToJson(it) } ?: JSONObject.NULL)
                    put("integrations", JSONArray(ov.integrations.map { integrationToJson(it) }))
                }
            )
        }

        get("/inbox/channels") {
            if (!call.requireAuth()) return@get
            try {
                val category = call.request.queryParameters["category"].orEmpty()
                val allChannels = repository.getInboxChannels(category = "")
                val catCounts = linkedMapOf<String, Int>()
                SourceNotificationRow.DEFAULT_CATEGORIES.forEach { catCounts[it] = 0 }
                allChannels.forEach { ch ->
                    catCounts[ch.category] = (catCounts[ch.category] ?: 0) + ch.totalMessages
                }
                val filtered = if (category.isBlank()) {
                    allChannels
                } else {
                    val canon = SignalRepository.canonicalCategory(category)
                    allChannels.filter { it.category.equals(canon, ignoreCase = true) }
                }
                call.respondJson(
                    JSONObject().apply {
                        put("selected_category", if (category.isBlank()) "" else SignalRepository.canonicalCategory(category))
                        put("categories", JSONArray(catCounts.entries.map { JSONObject(mapOf("name" to it.key, "value" to it.value)) }))
                        put("channels", JSONArray(filtered.map { ch ->
                            JSONObject().apply {
                                put("channel", ch.channel)
                                put("category", ch.category)
                                put("total_messages", ch.totalMessages)
                                put("today_messages", ch.todayMessages)
                                put("parsed_count", ch.parsedCount)
                                put("needs_review_count", ch.needsReviewCount)
                                put("wins_count", ch.winsCount)
                                put("losses_count", ch.lossesCount)
                                put("win_rate", ch.winRate ?: JSONObject.NULL)
                                put("last_message", ch.lastMessage)
                                put("last_time", ch.lastTime)
                                put("last_raw_id", ch.lastRawId)
                            }
                        }))
                    }
                )
            } catch (e: Exception) {
                call.respondJsonError(HttpStatusCode.InternalServerError, e.message ?: "Failed to load inbox channels")
            }
        }

        get("/inbox/messages") {
            if (!call.requireAuth()) return@get
            try {
                val qp = call.request.queryParameters
                val channel = qp["channel"].orEmpty()
                if (channel.isBlank()) {
                    return@get call.respondJsonError(HttpStatusCode.BadRequest, "channel query parameter is required.")
                }
                val history = repository.getInboxMessages(
                    channel = channel,
                    category = qp["category"].orEmpty(),
                    search = qp["search"].orEmpty(),
                    limit = qp["limit"]?.toIntOrNull() ?: 200,
                    date = qp["date"].orEmpty()
                )
                call.respondJson(
                    JSONObject().apply {
                        put("channel", history.channel)
                        put("category", history.category)
                        put("total_count", history.totalCount)
                        put("parsed_count", history.parsedCount)
                        put("needs_review_count", history.needsReviewCount)
                        put("has_more", history.hasMore)
                        put("messages", JSONArray(history.messages.map { notifJoinedToJson(it) }))
                    }
                )
            } catch (e: Exception) {
                call.respondJsonError(HttpStatusCode.InternalServerError, e.message ?: "Failed to load channel messages")
            }
        }

        get("/inbox/channel-stats") {
            if (!call.requireAuth()) return@get
            try {
                val qp = call.request.queryParameters
                val channel = qp["channel"].orEmpty()
                if (channel.isBlank()) {
                    return@get call.respondJsonError(HttpStatusCode.BadRequest, "channel query parameter is required.")
                }
                val days = qp["days"]?.toIntOrNull() ?: 90
                val stats = repository.getInboxChannelStats(
                    channel = channel,
                    category = qp["category"].orEmpty(),
                    days = days
                )
                call.respondJson(
                    JSONObject().apply {
                        put("channel", stats.channel)
                        put("category", stats.category)
                        put("days", stats.days)
                        put("total_messages", stats.totalMessages)
                        put("valid_signals", stats.validSignals)
                        put("needs_review_count", stats.needsReviewCount)
                        put("teaser_linked_count", stats.teaserLinkedCount)
                        put("unparsed_count", stats.unparsedCount)
                        put("duplicates_count", stats.duplicatesCount)
                        put("entry_hit_count", stats.entryHitCount)
                        put("entry_not_hit_count", stats.entryNotHitCount)
                        put("pending_count", stats.pendingCount)
                        put("missed_expired_count", stats.missedExpiredCount)
                        put("tp1_hits", stats.tp1Hits)
                        put("tp2_hits", stats.tp2Hits)
                        put("tp3_hits", stats.tp3Hits)
                        put("sl_hits", stats.slHits)
                        put("breakeven_count", stats.breakevenCount)
                        put("active_count", stats.activeCount)
                        put("wins_count", stats.winsCount)
                        put("losses_count", stats.lossesCount)
                        put("resolved_count", stats.resolvedCount)
                        put("win_rate", stats.winRate)
                        put("net_pnl_inr", stats.netPnlInr)
                        put("net_pnl_usd", stats.netPnlUsd)
                        put(
                            "daily_heatmap",
                            JSONArray(
                                stats.dailyHeatmap.map { d ->
                                    JSONObject().apply {
                                        put("date", d.date)
                                        put("total_messages", d.totalMessages)
                                        put("valid_signals", d.validSignals)
                                        put("wins", d.wins)
                                        put("losses", d.losses)
                                        put("breakeven", d.breakeven)
                                        put("entry_hit", d.entryHit)
                                        put("entry_not_hit", d.entryNotHit)
                                        put("net_pnl_inr", d.netPnlInr)
                                        put("net_pnl_usd", d.netPnlUsd)
                                        put("win_rate", d.winRate ?: JSONObject.NULL)
                                        put("bucket", d.bucket)
                                    }
                                }
                            )
                        )
                    }
                )
            } catch (e: Exception) {
                call.respondJsonError(HttpStatusCode.InternalServerError, e.message ?: "Failed to compute channel stats")
            }
        }

        get("/signals/page") {
            if (!call.requireAuth()) return@get
            val qp = call.request.queryParameters
            val category = qp["category"].orEmpty()
            val executionMode = repository.normalizeExecutionMode(qp["execution_mode"])
            val basis = qp["pnl_basis"].orEmpty().ifBlank { "tp1" }
            val entryMode = repository.normalizeEntryMode(qp["entry_mode"].orEmpty())
            val offset = (qp["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
            val limit = (qp["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 5000)
            val includeSummary = qp["include_summary"]?.let { it != "0" && !it.equals("false", ignoreCase = true) } ?: true
            val includeFilters = qp["include_filters"]?.let { it == "1" || it.equals("true", ignoreCase = true) } ?: false
            val lean = qp["lean"]?.let { it != "0" && !it.equals("false", ignoreCase = true) } ?: true
            val search = qp["search"].orEmpty()

            val page = repository.getSignalsPage(
                category = category,
                channel = qp["channel"].orEmpty(),
                symbol = qp["symbol"].orEmpty(),
                status = qp["status"].orEmpty(),
                notificationFilter = qp["notification_filter"] ?: "all",
                dateFrom = qp["date_from"].orEmpty(),
                dateTo = qp["date_to"].orEmpty(),
                tpFilter = qp["tp_filter"].orEmpty(),
                groupId = qp["group_id"]?.toLongOrNull(),
                offset = offset,
                limit = limit,
                executionMode = executionMode,
                pnlBasis = basis,
                entryMode = entryMode,
                includeSummary = includeSummary,
                searchQuery = search,
                leanListMode = lean
            )
            val itemsArr = JSONArray()
            for (s in page.items) {
                itemsArr.put(enrichedSignalToJson(s, basis, entryMode, executionMode, lean = lean))
            }
            val filtersObj: Any = if (includeFilters) {
                val (cats, chans) = repository.getFilters(category)
                val groups = repository.listChannelGroups()
                JSONObject().apply {
                    put("categories", JSONArray(cats))
                    put("channels", JSONArray(chans))
                    put("groups", JSONArray(groups.map { channelGroupToJson(it) }))
                }
            } else {
                JSONObject.NULL
            }
            call.respondJson(
                JSONObject().apply {
                    put("items", itemsArr)
                    put("total_count", page.totalCount)
                    put("offset", page.offset)
                    put("limit", page.limit)
                    put("has_more", page.hasMore)
                    put("next_offset", page.offset + page.items.size)
                    put("needs_review_count", page.needsReviewCount)
                    put("summary", page.summary?.let { summaryToJson(it) } ?: JSONObject.NULL)
                    put("filters", filtersObj)
                    put("default_oil_feed", repository.getDefaultOilFeed())
                }
            )
        }

        get("/signals") {
            if (!call.requireAuth()) return@get
            val qp = call.request.queryParameters
            val executionMode = repository.normalizeExecutionMode(qp["execution_mode"])
            val lean = qp["lean"]?.let { it == "1" || it.equals("true", ignoreCase = true) } ?: false
            val limit = (qp["limit"]?.toIntOrNull() ?: 500).coerceIn(1, 5000)
            val rows = repository.getSignals(
                category = qp["category"].orEmpty(),
                channel = qp["channel"].orEmpty(),
                symbol = qp["symbol"].orEmpty(),
                status = qp["status"].orEmpty(),
                notificationFilter = qp["notification_filter"] ?: "all",
                dateFrom = qp["date_from"].orEmpty(),
                dateTo = qp["date_to"].orEmpty(),
                tpFilter = qp["tp_filter"].orEmpty(),
                groupId = qp["group_id"]?.toLongOrNull(),
                limit = limit,
                executionMode = executionMode,
                leanListMode = lean
            )
            val basis = qp["pnl_basis"].orEmpty().ifBlank { "tp1" }
            val entryMode = repository.normalizeEntryMode(qp["entry_mode"].orEmpty())
            val out = JSONArray()
            for (s in rows) out.put(enrichedSignalToJson(s, basis, entryMode, executionMode, lean = lean))
            call.respondJson(out)
        }

        get("/signals/summary") {
            if (!call.requireAuth()) return@get
            val qp = call.request.queryParameters
            val executionMode = repository.normalizeExecutionMode(qp["execution_mode"])
            val rows = repository.getSignals(
                category = qp["category"].orEmpty(),
                channel = qp["channel"].orEmpty(),
                symbol = qp["symbol"].orEmpty(),
                status = qp["status"].orEmpty(),
                notificationFilter = qp["notification_filter"] ?: "primary",
                dateFrom = qp["date_from"].orEmpty(),
                dateTo = qp["date_to"].orEmpty(),
                tpFilter = qp["tp_filter"].orEmpty(),
                groupId = qp["group_id"]?.toLongOrNull(),
                executionMode = executionMode,
                leanListMode = true
            )
            val basis = qp["pnl_basis"].orEmpty().ifBlank { "tp1" }
            val entryMode = repository.normalizeEntryMode(qp["entry_mode"].orEmpty())
            val sum = repository.computeFilteredPnlSummary(rows, basis, entryMode, executionMode)
            call.respondJson(summaryToJson(sum))
        }

        suspend fun handleFilters(call: ApplicationCall) {
            if (!call.requireAuth()) return
            val (cats, chans) = repository.getFilters(call.request.queryParameters["category"].orEmpty())
            val groups = repository.listChannelGroups()
            call.respondJson(JSONObject().apply {
                put("categories", JSONArray(cats))
                put("channels", JSONArray(chans))
                put("groups", JSONArray(groups.map { channelGroupToJson(it) }))
            })
        }
        get("/filters") { handleFilters(call) }
        get("/signals/filters") { handleFilters(call) }
        get("/notification-filters") { handleFilters(call) }
        get("/notifications/filters") { handleFilters(call) }

        get("/signals/batch-status") {
            if (!call.requireAuth()) return@get
            val st = repository.eventBus.batchProgress.value
            call.respondJson(
                JSONObject().apply {
                    put("active", st.active)
                    put("action", st.action)
                    put("job_id", st.jobId)
                    put("completed", st.completed)
                    put("total", st.total)
                    put("signal_id", st.currentSignalId ?: JSONObject.NULL)
                    put("symbol", st.symbol ?: JSONObject.NULL)
                    put("phase", st.phase)
                    put("message", st.message)
                    put("updated_at", st.updatedAt)
                }
            )
        }

        post("/signals/process") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val arr = body.optJSONArray("signal_ids") ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Select at least one signal to process.")
            val ids = (0 until arr.length()).mapNotNull { arr.optLong(it, -1L).takeIf { v -> v > 0 } }
            if (ids.isEmpty()) return@post call.respondJsonError(HttpStatusCode.BadRequest, "Select at least one signal to process.")
            val jobId = body.optString("job_id", "").trim()
            val results = repository.verificationService.processSignalsBatch(
                signalIds = ids,
                runType = "manual",
                jobId = jobId,
                emitProgress = true
            )
            call.respondJson(
                JSONObject().apply {
                    put("processed", results.size)
                    put("results", JSONArray(results.map { r ->
                        JSONObject().apply {
                            put("signal_id", r.signalId)
                            put("status", r.status)
                            put("detail", r.detail)
                            put("candle_time", r.candleTime ?: JSONObject.NULL)
                            put("pnl_amount", r.pnlAmount)
                            put("pnl_currency", r.pnlCurrency)
                            put("trades_count", r.tradesCount)
                        }
                    }))
                }
            )
        }

        post("/signals/reparse") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val arr = body.optJSONArray("signal_ids") ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Select at least one signal to re-parse.")
            val ids = (0 until arr.length()).mapNotNull { arr.optLong(it, -1L).takeIf { v -> v > 0 } }
            if (ids.isEmpty()) return@post call.respondJsonError(HttpStatusCode.BadRequest, "Select at least one signal to re-parse.")
            val jobId = body.optString("job_id", "").trim()
            val pairs = repository.reparseSignalsBatch(
                signalIds = ids,
                runType = "batch_reparse",
                jobId = jobId,
                emitProgress = true
            )
            val results = pairs.map { (sid, status) ->
                JSONObject().apply {
                    put("signal_id", sid)
                    put("status", status)
                }
            }
            call.respondJson(JSONObject().put("results", JSONArray(results)))
        }

        post("/signals/delete") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val arr = body.optJSONArray("signal_ids") ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Select at least one signal to delete.")
            val ids = (0 until arr.length()).mapNotNull { arr.optLong(it, -1L).takeIf { v -> v > 0 } }
            if (ids.isEmpty()) return@post call.respondJsonError(HttpStatusCode.BadRequest, "Select at least one signal to delete.")
            val deleted = repository.deleteSignals(ids)
            call.respondJson(JSONObject().put("deleted", deleted))
        }

        get("/signals/{id}") {
            if (!call.requireAuth()) return@get
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@get call.respondJsonError(HttpStatusCode.BadRequest, "Invalid signal id.")
            val qp = call.request.queryParameters
            val basis = qp["pnl_basis"].orEmpty().ifBlank { "tp1" }
            val entryMode = repository.normalizeEntryMode(qp["entry_mode"].orEmpty())
            val executionMode = repository.normalizeExecutionMode(qp["execution_mode"])
            val enriched = repository.getSignalEnriched(id)
                ?: return@get call.respondJsonError(HttpStatusCode.NotFound, "Signal not found.")
            call.respondJson(enrichedSignalToJson(enriched, basis, entryMode, executionMode, lean = false))
        }

        suspend fun handleUpdateSignal(call: ApplicationCall) {
            if (!call.requireAuth()) return
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return call.respondJsonError(HttpStatusCode.BadRequest, "Invalid signal id.")
            val body = call.readJsonBody() ?: return call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")

            val edit = SignalEditPayload(
                symbol = body.optNullableString("symbol"),
                hasSymbol = body.has("symbol"),
                direction = body.optNullableString("direction"),
                hasDirection = body.has("direction"),
                entryPrice = body.optNullableDouble("entry_price"),
                hasEntryPrice = body.has("entry_price"),
                additionalEntries = if (body.has("additional_entries")) parseDoubleListFlexible(body.opt("additional_entries")) else null,
                stopLoss = body.optNullableDouble("stop_loss"),
                hasStopLoss = body.has("stop_loss"),
                targets = if (body.has("targets")) parseDoubleListFlexible(body.opt("targets")) else null,
                optionType = body.optNullableString("option_type"),
                hasOptionType = body.has("option_type"),
                strikePrice = body.optNullableDouble("strike_price"),
                hasStrikePrice = body.has("strike_price"),
                expiryDate = body.optNullableString("expiry_date"),
                hasExpiryDate = body.has("expiry_date"),
                entryMode = body.optNullableString("entry_mode"),
                manualReviewStatus = body.optNullableString("manual_review_status"),
                notificationTime = body.optNullableString("notification_time"),
                verificationTimeframe = body.optNullableString("verification_timeframe"),
                reschedule = body.optBoolean("reschedule", false),
                revertToRawScale = body.optBoolean("revert_to_raw_scale", false)
            )
            val outcome = repository.updateSignalWithResult(id, edit)
            if (!outcome.updated) {
                return call.respondJsonError(HttpStatusCode.NotFound, "Signal not found.")
            }
            val resp = JSONObject().put("status", "updated")
            outcome.normalizedSymbol?.let { resp.put("normalized_symbol", it) }
            resp.put("forex_rr_applied", outcome.forexRrApplied)
            outcome.forexRrNote?.let { resp.put("forex_rr_note", it) }
            val learnObj = body.optJSONObject("learn_format")
            if (learnObj != null && learnObj.optBoolean("enabled", false)) {
                val asyncReparse = learnObj.optBoolean("async_reparse", false)
                val parsedAiHints = TemplateAnchorHints.fromJson(learnObj.optJSONObject("ai_hints"))
                val learned = repository.learnFormatFromQuickFix(
                    signalId = id,
                    edit = edit,
                    templateName = learnObj.optString("name", ""),
                    scope = learnObj.optString("scope", "channel"),
                    offsetMode = learnObj.optString("offset_mode", "absolute"),
                    reparseMatchingNow = !asyncReparse,
                    aiHints = parsedAiHints
                )
                if (learned != null) {
                    resp.put("learned_template", formatTemplateToJson(learned.template))
                    resp.put("reparsed_count", learned.reparsedCount)
                    resp.put("fixed_count", learned.fixedCount)
                    if (asyncReparse) {
                        resp.put("reparse_queued", true)
                        val tplId = learned.template.id
                        bgScope.launch {
                            runCatching { repository.reparseScopeForTemplate(tplId) }
                        }
                    }
                }
            }
            call.respondJson(resp)
        }
        put("/signals/{id}") { handleUpdateSignal(call) }
        post("/signals/{id}") { handleUpdateSignal(call) }

        delete("/signals/{id}") {
            if (!call.requireAuth()) return@delete
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@delete call.respondJsonError(HttpStatusCode.BadRequest, "Invalid signal id.")
            val deleted = repository.deleteSignal(id)
            if (deleted == 0) return@delete call.respondJsonError(HttpStatusCode.NotFound, "Signal not found.")
            call.respondJson(JSONObject().put("deleted", deleted))
        }

        post("/signals/{id}/reparse") {
            if (!call.requireAuth()) return@post
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid signal id.")
            val parsed = repository.reparseSignal(id, "manual_reparse")
                ?: return@post call.respondJsonError(HttpStatusCode.NotFound, "Signal not found.")
            call.respondJson(JsonUtils.parsedSignalToJsonObject(parsed))
        }

        post("/signals/{id}/verify") {
            if (!call.requireAuth()) return@post
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid signal id.")
            val asyncMode = call.request.queryParameters["async"]?.let { it == "1" || it.equals("true", ignoreCase = true) } ?: false
            if (asyncMode) {
                bgScope.launch {
                    runCatching { repository.verificationService.processSignal(id, "manual") }
                }
                return@post call.respondJson(
                    JSONObject().apply {
                        put("signal_id", id)
                        put("status", "queued")
                        put("async", true)
                        put("detail", "Verification started in background")
                    }
                )
            }
            val res = repository.verificationService.processSignal(id, "manual")
            if (res.status == "missing") return@post call.respondJsonError(HttpStatusCode.NotFound, "Signal not found.")
            call.respondJson(
                JSONObject().apply {
                    put("signal_id", res.signalId)
                    put("status", res.status)
                    put("detail", res.detail)
                    put("candle_time", res.candleTime ?: JSONObject.NULL)
                    put("pnl_amount", res.pnlAmount)
                    put("pnl_currency", res.pnlCurrency)
                    put("trades_count", res.tradesCount)
                }
            )
        }

        get("/signals/{id}/parse-detail") {
            if (!call.requireAuth()) return@get
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@get call.respondJsonError(HttpStatusCode.BadRequest, "Invalid signal id.")
            val lean = call.request.queryParameters["lean"]?.let { it != "0" && !it.equals("false", ignoreCase = true) } ?: true
            val enriched = repository.getSignalEnriched(id, leanListMode = lean)
                ?: return@get call.respondJsonError(HttpStatusCode.NotFound, "Signal not found.")
            val runs = repository.db.coreDao().getParsingRuns(id)
            val runsSlice = if (lean && runs.size > 15) runs.take(15) else runs
            val runsArr = JSONArray(runsSlice.map { r ->
                JSONObject().apply {
                    put("id", r.id)
                    put("signal_id", r.signalId)
                    put("run_type", r.runType)
                    put("parsed_at", r.parsedAt)
                    put("status", r.status)
                    put("confidence", r.confidence)
                    put("explanation", r.explanation ?: "")
                    if (!lean) put("snapshot_json", r.snapshotJson)
                }
            })
            call.respondJson(
                JSONObject().apply {
                    put("signal", enrichedSignalToJson(enriched, lean = lean))
                    put("history", runsArr)
                    put("parsing_runs", runsArr)
                }
            )
        }

        get("/signals/{id}/schedule") {
            if (!call.requireAuth()) return@get
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@get call.respondJsonError(HttpStatusCode.BadRequest, "Invalid signal id.")
            val sched = repository.db.verificationDao().getScheduleForSignal(id)
            val runs = repository.db.verificationDao().getVerificationRuns(id)
            call.respondJson(
                JSONObject().apply {
                    put("schedule", sched?.let { s ->
                        JSONObject().apply {
                            put("id", s.id)
                            put("signal_id", s.signalId)
                            put("signal_start_at", s.signalStartAt)
                            put("initial_wait_minutes", s.initialWaitMinutes)
                            put("interval_minutes", s.intervalMinutes)
                            put("timeframe", s.timeframe)
                            put("first_scheduled_at", s.firstScheduledAt)
                            put("next_scheduled_at", s.nextScheduledAt ?: JSONObject.NULL)
                            put("last_verified_at", s.lastVerifiedAt ?: JSONObject.NULL)
                            put("expires_at", s.expiresAt ?: JSONObject.NULL)
                            put("status", s.status)
                            put("last_result", s.lastResult ?: JSONObject.NULL)
                        }
                    } ?: JSONObject.NULL)
                    put("runs", JSONArray(runs.map { r ->
                        JSONObject().apply {
                            put("id", r.id)
                            put("run_type", r.runType)
                            put("started_at", r.startedAt)
                            put("finished_at", r.finishedAt ?: JSONObject.NULL)
                            put("status", r.status)
                            put("result", r.result ?: JSONObject.NULL)
                            put("detail", r.detail ?: JSONObject.NULL)
                            put("candle_time", r.candleTime ?: JSONObject.NULL)
                        }
                    }))
                }
            )
        }

        fun signalChartToJson(chart: SignalChartData, compact: Boolean = false): JSONObject = JSONObject().apply {
            put("signal_id", chart.signalId)
            put("symbol", chart.symbol ?: JSONObject.NULL)
            put("resolved_symbol", chart.resolvedSymbol)
            put("trading_symbol", chart.tradingSymbol ?: JSONObject.NULL)
            put("provider", chart.provider)
            put("direction", chart.direction ?: JSONObject.NULL)
            put("notification_time", chart.notificationTime)
            put("reference_signal_time", chart.referenceSignalTime ?: JSONObject.NULL)
            put("reference_entry_price", chart.referenceEntryPrice ?: JSONObject.NULL)
            put("price_scale_factor", chart.priceScaleFactor ?: JSONObject.NULL)
            put("raw_levels", chart.rawLevelsJson?.let { try { JSONObject(it) } catch (_: Exception) { null } } ?: JSONObject.NULL)
            put("average_entry_price", chart.averageEntryPrice ?: JSONObject.NULL)
            put("average_leg", chart.averageLeg?.let { JSONArray(JsonUtils.legsToJson(listOf(it))).optJSONObject(0) } ?: JSONObject.NULL)
            put("entry_price", chart.entryPrice ?: JSONObject.NULL)
            put("additional_entries", JSONArray(chart.additionalEntries))
            put("entry_mode", chart.entryMode)
            put("stop_loss", chart.stopLoss ?: JSONObject.NULL)
            put("targets", JSONArray(chart.targets))
            put("verification_status", chart.verificationStatus)
            put("detail", chart.detail ?: "")
            put("entry_hit_at", chart.entryHitAt ?: JSONObject.NULL)
            put("target_hit_at", chart.targetHitAt ?: JSONObject.NULL)
            put("stop_loss_hit_at", chart.stopLossHitAt ?: JSONObject.NULL)
            put("expiry_date", chart.expiryDate ?: JSONObject.NULL)
            put("resolved_expiry_date", chart.resolvedExpiryDate ?: JSONObject.NULL)
            put("resolved_contract_symbol", chart.resolvedContractSymbol ?: JSONObject.NULL)
            put("dte_days", chart.dteDays ?: JSONObject.NULL)
            put("dte_label", chart.dteLabel ?: JSONObject.NULL)
            put("is_expired_contract", chart.isExpiredContract)
            put("expired_notice", chart.expiredNotice ?: JSONObject.NULL)
            put("lot_size", chart.lotSize ?: JSONObject.NULL)
            put("lot_size_source", chart.lotSizeSource ?: JSONObject.NULL)
            put("events", JSONArray(JsonUtils.eventsToJson(chart.events)))
            if (compact) {
                val compactArr = JSONArray()
                for (c in chart.candles) {
                    val row = JSONArray()
                    val tsMs = TimeUtils.parseUtcInstant(c.candleTimestamp)?.toEpochMilli()
                    if (tsMs != null) row.put(tsMs) else row.put(c.candleTimestamp)
                    row.put(c.open)
                    row.put(c.high)
                    row.put(c.low)
                    row.put(c.close)
                    row.put(c.volume)
                    compactArr.put(row)
                }
                put("candles_compact", compactArr)
            } else {
                put("candles", JSONArray(chart.candles.map { c ->
                    JSONObject().apply {
                        put("candle_timestamp", c.candleTimestamp)
                        put("open", c.open)
                        put("high", c.high)
                        put("low", c.low)
                        put("close", c.close)
                        put("volume", c.volume)
                    }
                }))
            }
        }

        fun expiryOptionToJson(opt: ContractExpiryOption): JSONObject = JSONObject().apply {
            put("expiry_date", opt.expiryDate)
            put("label", opt.label)
            put("trading_symbol", opt.tradingSymbol)
            put("contract_symbol", opt.contractSymbol)
            put("provider", opt.provider)
            put("exchange", opt.exchange)
            put("dte_days", opt.dteDays ?: JSONObject.NULL)
            put("is_expired", opt.isExpired)
            put("is_expired_at_signal", opt.isExpiredAtSignal)
            put("is_selected", opt.isSelected)
            put("lot_size", opt.lotSize ?: JSONObject.NULL)
        }

        get("/signals/{id}/chart") {
            if (!call.requireAuth()) return@get
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@get call.respondJsonError(HttpStatusCode.BadRequest, "Invalid signal id.")
            val qp = call.request.queryParameters
            val refresh = qp["refresh"]?.equals("true", ignoreCase = true) == true
            val compact = qp["compact"]?.let { it == "1" || it.equals("true", ignoreCase = true) } ?: false
            val chart = repository.getSignalChart(id, refresh = refresh)
                ?: return@get call.respondJsonError(HttpStatusCode.NotFound, "Signal not found.")
            call.respondJson(signalChartToJson(chart, compact = compact))
        }

        post("/signals/{id}/verify-and-chart") {
            if (!call.requireAuth()) return@post
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid signal id.")
            val qp = call.request.queryParameters
            val basis = qp["pnl_basis"].orEmpty().ifBlank { "tp1" }
            val entryMode = repository.normalizeEntryMode(qp["entry_mode"].orEmpty())
            val executionMode = repository.normalizeExecutionMode(qp["execution_mode"])
            val compact = qp["compact"]?.let { it != "0" && !it.equals("false", ignoreCase = true) } ?: true
            val result = repository.verifySignalAndGetChart(id)
                ?: return@post call.respondJsonError(HttpStatusCode.NotFound, "Signal not found.")
            val v = result.verify
            call.respondJson(
                JSONObject().apply {
                    put("ok", true)
                    put("verify", JSONObject().apply {
                        put("signal_id", v.signalId)
                        put("status", v.status)
                        put("detail", v.detail)
                        put("candle_time", v.candleTime ?: JSONObject.NULL)
                        put("pnl_amount", v.pnlAmount)
                        put("pnl_currency", v.pnlCurrency)
                        put("trades_count", v.tradesCount)
                    })
                    put("signal", enrichedSignalToJson(result.signal, basis, entryMode, executionMode, lean = false))
                    put("chart", signalChartToJson(result.chart, compact = compact))
                }
            )
        }

        get("/signals/{id}/expiries") {
            if (!call.requireAuth()) return@get
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@get call.respondJsonError(HttpStatusCode.BadRequest, "Invalid signal id.")
            val record = repository.db.coreDao().getSignalJoinedById(id)
                ?: return@get call.respondJsonError(HttpStatusCode.NotFound, "Signal not found.")
            val eligible = repository.isIndianContractEligible(record)
            val expiries = if (eligible) repository.getAvailableExpiriesForSignal(id) else emptyList()
            call.respondJson(
                JSONObject().apply {
                    put("signal_id", id)
                    put("eligible", eligible)
                    put("current_expiry", record.resolvedExpiryDate ?: record.expiryDate ?: JSONObject.NULL)
                    put("current_contract", record.resolvedContractSymbol ?: JSONObject.NULL)
                    put("current_provider", record.resolvedProvider ?: JSONObject.NULL)
                    put("expiries", JSONArray(expiries.map { expiryOptionToJson(it) }))
                }
            )
        }

        post("/signals/{id}/expiry") {
            if (!call.requireAuth()) return@post
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid signal id.")
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val expiryDate = body.optString("expiry_date", "").trim()
            if (expiryDate.isBlank()) {
                return@post call.respondJsonError(HttpStatusCode.BadRequest, "expiry_date is required.")
            }
            val contractSymbol = body.optNullableString("contract_symbol")
            val provider = body.optNullableString("provider")
            val reverify = body.optBoolean("reverify", true)
            val chart = repository.selectContractExpiryForSignal(
                signalId = id,
                expiryIso = expiryDate,
                contractSymbol = contractSymbol,
                provider = provider,
                reverify = reverify
            ) ?: return@post call.respondJsonError(HttpStatusCode.NotFound, "Signal not found or invalid expiry.")
            val updated = repository.getSignalEnriched(id)
            val expiries = repository.getAvailableExpiriesForSignal(id)
            call.respondJson(
                JSONObject().apply {
                    put("ok", true)
                    put("signal", updated?.let { enrichedSignalToJson(it) } ?: JSONObject.NULL)
                    put("chart", signalChartToJson(chart))
                    put("expiries", JSONArray(expiries.map { expiryOptionToJson(it) }))
                }
            )
        }

        post("/signals/{id}/oil-feed") {
            if (!call.requireAuth()) return@post
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid signal id.")
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val oilFeed = body.optString("oil_feed", "").trim()
            val reverify = body.optBoolean("reverify", true)
            val setAsDefault = body.optBoolean("set_as_default", false)
            try {
                val chart = repository.selectOilFeedForSignal(
                    signalId = id,
                    oilFeed = oilFeed,
                    reverify = reverify,
                    setAsDefault = setAsDefault
                ) ?: return@post call.respondJsonError(HttpStatusCode.NotFound, "Signal not found.")
                val updated = repository.getSignalEnriched(id)
                val currentDefaultOilFeed = repository.getDefaultOilFeed()
                call.respondJson(
                    JSONObject().apply {
                        put("ok", true)
                        put("oil_feed", com.example.data.repository.VerificationService.normalizeOilFeedId(oilFeed))
                        put("default_oil_feed", currentDefaultOilFeed)
                        put("signal", updated?.let { enrichedSignalToJson(it) } ?: JSONObject.NULL)
                        put("chart", signalChartToJson(chart))
                    }
                )
            } catch (e: IllegalArgumentException) {
                call.respondJsonError(HttpStatusCode.BadRequest, e.message ?: "Invalid crude oil feed.")
            } catch (e: Exception) {
                call.respondJsonError(HttpStatusCode.InternalServerError, e.message ?: "Failed to switch crude oil feed.")
            }
        }

        get("/multi-strike/signals") {
            if (!call.requireAuth()) return@get
            val qp = call.request.queryParameters
            val channel = qp["channel"].orEmpty()
            val dateIso = qp["date"].orEmpty()
            val candidates = repository.getMultiStrikeCandidateSignals(channel = channel, dateIso = dateIso)
            val allOptionSignals = if (channel.isNotBlank() || dateIso.isNotBlank()) {
                repository.getMultiStrikeCandidateSignals()
            } else {
                candidates
            }
            val channels = allOptionSignals.mapNotNull { it.row.channel?.takeIf { c -> c.isNotBlank() } }.distinct().sorted()
            call.respondJson(
                JSONObject().apply {
                    put("channels", JSONArray(channels))
                    put("count", candidates.size)
                    put("items", JSONArray(candidates.map { enrichedSignalToJson(it) }))
                }
            )
        }

        get("/multi-strike/{signalId}") {
            if (!call.requireAuth()) return@get
            val id = call.parameters["signalId"]?.toLongOrNull()
                ?: return@get call.respondJsonError(HttpStatusCode.BadRequest, "Invalid signal id.")
            val setup = repository.compareMultiStrikeSignal(id)
                ?: return@get call.respondJsonError(HttpStatusCode.NotFound, "Option signal not found or missing strike/CE-PE.")
            call.respondJson(multiStrikeSetupToJson(setup))
        }

        post("/multi-strike/{signalId}/compare") {
            if (!call.requireAuth()) return@post
            val id = call.parameters["signalId"]?.toLongOrNull()
                ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid signal id.")
            val body = call.readJsonBody() ?: JSONObject()
            val overridesJson = body.optJSONObject("overrides")
            val overrides = mutableMapOf<String, Double>()
            if (overridesJson != null) {
                val keys = overridesJson.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val v = overridesJson.optDouble(key, Double.NaN)
                    if (!v.isNaN() && v > 0.0) overrides[key] = v
                }
            }
            val fetchMissing = body.optBoolean("fetch_missing", false)
            val setup = repository.compareMultiStrikeSignal(
                signalId = id,
                overrides = overrides,
                fetchMissingPreExpiry = fetchMissing
            ) ?: return@post call.respondJsonError(HttpStatusCode.NotFound, "Option signal not found or missing strike/CE-PE.")
            call.respondJson(multiStrikeSetupToJson(setup))
        }

        post("/multi-strike/precache") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: JSONObject()
            val windowN = body.optInt("window", 3).coerceIn(1, 5)
            val maxContracts = body.optInt("max_contracts", 6).coerceIn(1, 20)
            val fetched = repository.verificationService.precacheOptionStrikesForActiveSignals(
                maxStrikesEachSide = windowN,
                maxContractsPerCycle = maxContracts
            )
            call.respondJson(
                JSONObject().apply {
                    put("ok", true)
                    put("candles_fetched", fetched)
                    put("window", windowN)
                }
            )
        }

        get("/notifications") {
            if (!call.requireAuth()) return@get
            val qp = call.request.queryParameters
            val limit = qp["limit"]?.toIntOrNull() ?: 100
            val afterId = qp["after_id"]?.toLongOrNull()
            val rows = repository.getNotifications(
                limit = limit,
                afterId = afterId,
                category = qp["category"].orEmpty(),
                channel = qp["channel"].orEmpty(),
                dateFrom = qp["date_from"].orEmpty(),
                dateTo = qp["date_to"].orEmpty(),
                parsingStatus = qp["parsing_status"].orEmpty(),
                notificationFilter = qp["notification_filter"] ?: "all"
            )
            call.respondJson(JSONArray(rows.map { notifJoinedToJson(it) }))
        }

        post("/import") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val rowsArr = body.optJSONArray("rows") ?: JSONArray().put(body)
            var imported = 0
            var duplicates = 0
            val rejected = mutableListOf<JSONObject>()
            for (i in 0 until rowsArr.length()) {
                val obj = rowsArr.optJSONObject(i)
                if (obj == null) {
                    rejected += JSONObject(mapOf("row" to i, "error" to "Row must be an object"))
                    continue
                }
                val map = linkedMapOf<String, String>()
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    map[k] = if (obj.isNull(k)) "" else obj.opt(k)?.toString().orEmpty()
                }
                val missing = SourceNotificationRow.SOURCE_COLUMNS.filter { it !in map }
                if (missing.isNotEmpty()) {
                    rejected += JSONObject(mapOf("row" to i, "error" to "Missing columns: ${missing.joinToString(", ")}"))
                    continue
                }
                val (_, st) = repository.ingestionService.ingest(SourceNotificationRow.fromMap(map))
                if (st == "imported") imported++ else duplicates++
            }
            call.respondJson(
                JSONObject().apply {
                    put("imported", imported)
                    put("duplicates", duplicates)
                    put("rejected", JSONArray(rejected))
                }
            )
        }

        post("/parse") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val message = body.optString("message", "")
            val category = body.optString("category", "")
            val channel = body.optString("channel", "")
            val local = repository.formatTemplates.analyzeLocally(
                rawMessage = message,
                category = category,
                channel = channel
            )
            val items = local.currentParsed
            val primaryObj = if (items.isNotEmpty()) {
                JsonUtils.parsedSignalToJsonObject(items.first())
            } else {
                JSONObject()
            }
            val allSignalsJson = JSONArray(items.map { JsonUtils.parsedSignalToJsonObject(it) })
            primaryObj.put("signals", allSignalsJson)
            primaryObj.put("signal_count", items.size)
            primaryObj.put("matched_template_id", local.matchedTemplateId ?: JSONObject.NULL)
            primaryObj.put("matched_template_name", local.matchedTemplateName ?: JSONObject.NULL)
            primaryObj.put("matched_template_scope", local.matchedTemplateScope ?: JSONObject.NULL)
            if (items.size > 1) {
                primaryObj.put("split_signals", JSONArray(items.map { JsonUtils.parsedSignalToJsonObject(it) }))
            }
            call.respondJson(primaryObj)
        }

        get("/parser-templates") {
            if (!call.requireAuth()) return@get
            val templates = repository.formatTemplates.listTemplates()
            val avail = repository.formatTemplates.getAiAvailability()
            val reviewSamples = repository.formatTemplates.getRecentNeedsReviewSamples(50)
            val enabledCats = repository.db.coreDao().getEnabledCategoryNames()
            val (channels, byCatMap) = repository.getChannelsByCategoryMap()
            val channelsByCategory = JSONObject().apply {
                for ((cat, list) in byCatMap) {
                    put(cat, JSONArray(list))
                }
            }
            call.respondJson(
                JSONObject().apply {
                    put("items", JSONArray(templates.map { formatTemplateToJson(it) }))
                    put("ai_availability", aiAvailabilityToJson(avail))
                    put("categories", JSONArray(enabledCats))
                    put("channels", JSONArray(channels))
                    put("channels_by_category", channelsByCategory)
                    put(
                        "needs_review_samples",
                        JSONArray(
                            reviewSamples.map { r ->
                                JSONObject().apply {
                                    put("id", r.id)
                                    put("channel", r.channel ?: "")
                                    put("category", r.category ?: "")
                                    put("message", r.message ?: "")
                                    put("symbol", r.symbol ?: JSONObject.NULL)
                                    put("direction", r.direction ?: JSONObject.NULL)
                                    put("entry_price", r.entryPrice ?: JSONObject.NULL)
                                    put("stop_loss", r.stopLoss ?: JSONObject.NULL)
                                    put("parsing_explanation", r.parsingExplanation ?: "")
                                }
                            }
                        )
                    )
                }
            )
        }

        get("/ai-providers") {
            if (!call.requireAuth()) return@get
            val avail = repository.formatTemplates.getAiAvailability()
            call.respondJson(aiAvailabilityToJson(avail))
        }

        post("/ai-providers/{provider}") {
            if (!call.requireAuth()) return@post
            val provider = call.parameters["provider"].orEmpty()
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            try {
                val avail = repository.formatTemplates.saveLocalAiProviderConfig(
                    provider = provider,
                    apiKey = body.optNullableString("api_key"),
                    clearApiKey = body.optBoolean("clear_api_key", false),
                    model = if (body.has("model")) body.optString("model", "") else null,
                    baseUrl = if (body.has("base_url")) body.optString("base_url", "") else null,
                    enabled = if (body.has("enabled")) body.optBoolean("enabled", false) else null
                )
                call.respondJson(
                    JSONObject().apply {
                        put("ok", true)
                        put("ai_availability", aiAvailabilityToJson(avail))
                    }
                )
            } catch (e: Exception) {
                call.respondJsonError(HttpStatusCode.BadRequest, e.localizedMessage ?: "Failed to save AI provider.")
            }
        }

        post("/ai-providers/{provider}/test") {
            if (!call.requireAuth()) return@post
            val provider = call.parameters["provider"].orEmpty()
            try {
                val res = repository.formatTemplates.testAiProvider(provider)
                call.respondJson(
                    JSONObject().apply {
                        put("ok", res.ok)
                        put("provider", res.provider)
                        put("model", res.model)
                        put("latency_ms", res.latencyMs)
                        put("detail", res.detail)
                    }
                )
            } catch (e: Exception) {
                call.respondJsonError(HttpStatusCode.BadGateway, e.localizedMessage ?: "AI provider test failed.")
            }
        }

        post("/parser-templates/ai-provider") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val provider = body.optString("provider", "auto")
            repository.formatTemplates.setDefaultAiProvider(provider)
            val avail = repository.formatTemplates.getAiAvailability()
            call.respondJson(
                JSONObject().apply {
                    put("ok", true)
                    put("default_provider", avail.defaultProvider)
                    put("groq_configured", avail.groqConfigured)
                    put("ai_availability", aiAvailabilityToJson(avail))
                }
            )
        }

        post("/parser-templates/analyze-local") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val message = body.optString("message", "")
            val category = body.optString("category", "")
            val channel = body.optString("channel", "")
            val preferOverBuiltin = body.optBoolean("prefer_over_builtin", true)
            val expectedObj = body.optJSONObject("expected")
            val expected = expectedObj?.let { parseExpectedFieldsJson(it) }
            val local = repository.formatTemplates.analyzeLocally(
                rawMessage = message,
                category = category,
                channel = channel,
                expectedFields = expected,
                preferOverBuiltin = preferOverBuiltin
            )
            call.respondJson(
                JSONObject().apply {
                    put("signals", JSONArray(local.currentParsed.map { JsonUtils.parsedSignalToJsonObject(it) }))
                    put("matched_template_id", local.matchedTemplateId ?: JSONObject.NULL)
                    put("matched_template_name", local.matchedTemplateName ?: JSONObject.NULL)
                    put("matched_template_scope", local.matchedTemplateScope ?: JSONObject.NULL)
                    put("draft", local.draft?.let { learnedDraftToJson(it) } ?: JSONObject.NULL)
                }
            )
        }

        post("/parser-templates/ai-analyze") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val message = body.optString("message", "").trim()
            if (message.isEmpty()) {
                return@post call.respondJsonError(HttpStatusCode.BadRequest, "Message is required.")
            }
            val category = body.optString("category", "")
            val channel = body.optString("channel", "")
            val provider = body.optString("provider", "")
            try {
                val res = repository.formatTemplates.analyzeWithAi(
                    rawMessage = message,
                    category = category,
                    channel = channel,
                    providerOverride = provider.takeIf { it.isNotBlank() }
                )
                call.respondJson(
                    JSONObject().apply {
                        put("provider_used", res.providerUsed)
                        put("model_used", res.modelUsed)
                        put("suggested_name", res.suggestedName)
                        put("explanation", res.explanation)
                        put("expected_fields", expectedFieldsToJson(res.expectedFields))
                        put("anchor_hints", res.anchorHints.toJson())
                        put("draft", learnedDraftToJson(res.draft))
                    }
                )
            } catch (e: Exception) {
                call.respondJsonError(HttpStatusCode.BadGateway, e.localizedMessage ?: "AI analysis failed.")
            }
        }

        suspend fun handleSaveFormatTemplate(call: ApplicationCall, editId: Long?) {
            if (!call.requireAuth()) return
            val body = call.readJsonBody() ?: return call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val sampleMessage = body.optString("sample_message", "").trim()
            val name = body.optString("name", "").trim()
            val scope = body.optString("scope", "channel")
            val channelName = body.optNullableString("channel_name")
            val category = body.optNullableString("category")
            val priority = body.optInt("priority", 100)
            val enabled = body.optBoolean("enabled", true)
            val source = body.optString("source", "local_learned")
            val preferOverBuiltin = body.optBoolean("prefer_over_builtin", true)
            val reparseNow = body.optBoolean("reparse_matching_now", true)

            val expectedObj = body.optJSONObject("expected")
            val rawRuleJson = body.optString("template_json", "").trim()
            val draft = if (expectedObj != null && sampleMessage.isNotEmpty()) {
                CustomFormatTemplateEngine.learnFromExample(
                    rawMessage = sampleMessage,
                    expected = parseExpectedFieldsJson(expectedObj),
                    category = category.orEmpty(),
                    channel = channelName.orEmpty(),
                    preferOverBuiltin = preferOverBuiltin
                )
            } else null

            val ruleSpec = when {
                rawRuleJson.isNotEmpty() && rawRuleJson != "{}" && draft == null -> FormatTemplateRuleSpec.fromJsonString(rawRuleJson)
                draft != null -> draft.ruleSpec
                else -> FormatTemplateRuleSpec.fromJsonString(rawRuleJson)
            }
            val saved = repository.saveFormatTemplateAndReparse(
                id = editId,
                name = name.ifBlank { draft?.suggestedName ?: "Custom Signal Format" },
                scope = scope,
                channelName = channelName,
                category = category,
                priority = priority,
                enabled = enabled,
                source = source,
                sampleMessage = sampleMessage,
                ruleSpec = ruleSpec,
                explanation = body.optNullableString("explanation") ?: draft?.explanation,
                reparseMatchingNow = reparseNow
            )
            call.respondJson(
                JSONObject().apply {
                    put("ok", true)
                    put("template", formatTemplateToJson(saved.template))
                    put("reparsed_count", saved.reparsedCount)
                    put("fixed_count", saved.fixedCount)
                }
            )
        }

        post("/parser-templates") { handleSaveFormatTemplate(call, null) }
        put("/parser-templates/{id}") {
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@put call.respondJsonError(HttpStatusCode.BadRequest, "Invalid template id.")
            handleSaveFormatTemplate(call, id)
        }

        post("/parser-templates/{id}/toggle") {
            if (!call.requireAuth()) return@post
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid template id.")
            val body = call.readJsonBody() ?: JSONObject()
            val enabled = body.optBoolean("enabled", true)
            val ok = repository.formatTemplates.toggleTemplateEnabled(id, enabled)
            if (!ok) return@post call.respondJsonError(HttpStatusCode.NotFound, "Template not found.")
            call.respondJson(JSONObject().put("ok", true).put("enabled", enabled))
        }

        post("/parser-templates/{id}/reparse") {
            if (!call.requireAuth()) return@post
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid template id.")
            val (checked, fixed) = repository.reparseScopeForTemplate(id)
            call.respondJson(JSONObject().put("ok", true).put("checked", checked).put("fixed", fixed))
        }

        delete("/parser-templates/{id}") {
            if (!call.requireAuth()) return@delete
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@delete call.respondJsonError(HttpStatusCode.BadRequest, "Invalid template id.")
            val ok = repository.formatTemplates.deleteTemplate(id)
            if (!ok) return@delete call.respondJsonError(HttpStatusCode.NotFound, "Template not found.")
            call.respondJson(JSONObject().put("ok", true))
        }

        // ---- Strategy Playground & Signal Lab API ----
        get("/playground/filters") {
            if (!call.requireAuth()) return@get
            call.respondJson(repository.playground.getFiltersAndMeta())
        }

        post("/playground/simulate") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: JSONObject()
            val filter = PlaygroundFilterSpec.fromJson(body.optJSONObject("filter") ?: body)
            val rules = PlaygroundRuleConfig.fromJson(body.optJSONObject("rules"))
            val report = repository.playground.simulate(filter, rules)
            call.respondJson(report.toJson())
        }

        post("/playground/cache/rebuild") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: JSONObject()
            val force = body.optBoolean("force", true)
            val res = repository.playground.ensureCacheFresh(force = force)
            call.respondJson(
                JSONObject().apply {
                    put("ok", true)
                    put("rebuilt", res.rebuilt)
                    put("total_signals", res.totalSignals)
                    put("signals_with_candles", res.withCandles)
                    put("signals_missing_candles", res.missingCandles)
                    put("elapsed_ms", res.elapsedMs)
                }
            )
        }

        post("/playground/fetch-missing") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: JSONObject()
            val filter = PlaygroundFilterSpec.fromJson(body.optJSONObject("filter") ?: body)
            val maxBatch = body.optInt("max_batch", 20).coerceIn(1, 50)
            val res = repository.playground.fetchMissingCandles(filter, maxBatch)
            call.respondJson(
                JSONObject().apply {
                    put("ok", true)
                    put("attempted", res.attempted)
                    put("fetched_with_candles", res.fetchedWithCandles)
                    put("failed", res.failed)
                    put("remaining_missing", res.remainingMissing)
                }
            )
        }

        get("/playground/presets") {
            if (!call.requireAuth()) return@get
            val items = repository.playground.listPresets()
            call.respondJson(
                JSONObject().put(
                    "items",
                    JSONArray().apply { items.forEach { put(repository.playground.presetToJson(it)) } }
                )
            )
        }

        post("/playground/presets") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val name = body.optString("name", "").trim()
            if (name.isEmpty()) {
                return@post call.respondJsonError(HttpStatusCode.BadRequest, "Preset name is required.")
            }
            val scopeType = body.optString("scope_type", "global")
            val scopeValue = body.optString("scope_value", "")
            val rules = PlaygroundRuleConfig.fromJson(body.optJSONObject("rules"))
            val summary = body.optJSONObject("summary")
            val saved = repository.playground.savePreset(name, scopeType, scopeValue, rules, summary)
            call.respondJson(
                JSONObject().apply {
                    put("ok", true)
                    put("preset", repository.playground.presetToJson(saved))
                }
            )
        }

        delete("/playground/presets/{id}") {
            if (!call.requireAuth()) return@delete
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@delete call.respondJsonError(HttpStatusCode.BadRequest, "Invalid preset id.")
            val ok = repository.playground.deletePreset(id)
            if (!ok) return@delete call.respondJsonError(HttpStatusCode.NotFound, "Preset not found.")
            call.respondJson(JSONObject().put("ok", true))
        }

        get("/settings") {
            if (!call.requireAuth()) return@get
            val obj = JSONObject()
            for ((k, v) in repository.getSettings()) obj.put(k, v)
            call.respondJson(obj)
        }

        suspend fun handleSaveSettings(call: ApplicationCall) {
            if (!call.requireAuth()) return
            val body = call.readJsonBody() ?: return call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val map = linkedMapOf<String, String>()
            val keys = body.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = body.opt(k)?.toString().orEmpty()
            }
            repository.saveSettings(map)
            val reconciled = repository.reconcileStaleSchedules()
            call.respondJson(JSONObject().put("status", "saved").put("reconciled", reconciled))
        }
        post("/settings") { handleSaveSettings(call) }
        put("/settings") { handleSaveSettings(call) }

        suspend fun handleGetDefaultSl(call: ApplicationCall) {
            if (!call.requireAuth()) return
            val rules = repository.getDefaultSlRulesWithRecordedSymbols()
            call.respondJson(defaultSlRulesToDashboardJson(rules))
        }
        get("/default-sl") { handleGetDefaultSl(call) }
        get("/settings/default-sl") { handleGetDefaultSl(call) }

        suspend fun handleSaveDefaultSl(call: ApplicationCall) {
            if (!call.requireAuth()) return
            val body = call.readJsonBody() ?: return call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val rawRules = body.optJSONObject("rules") ?: body
            val parsed = DefaultRulesEngine.rulesFromJson(rawRules.toString())
            val recalculated = repository.saveDefaultSlRules(parsed)
            call.respondJson(
                JSONObject()
                    .put("ok", true)
                    .put("status", "saved")
                    .put("recalculated_trades", recalculated)
            )
        }
        put("/default-sl") { handleSaveDefaultSl(call) }
        post("/default-sl") { handleSaveDefaultSl(call) }
        put("/settings/default-sl") { handleSaveDefaultSl(call) }
        post("/settings/default-sl") { handleSaveDefaultSl(call) }

        suspend fun handleApplyDefaultSlMissing(call: ApplicationCall) {
            if (!call.requireAuth()) return
            val (checked, updated) = repository.applyDefaultRulesToMissing()
            call.respondJson(JSONObject().apply {
                put("ok", true)
                put("updated", updated)
                put("checked", checked)
            })
        }
        post("/default-sl/apply-missing") { handleApplyDefaultSlMissing(call) }
        post("/settings/default-sl/apply-missing") { handleApplyDefaultSlMissing(call) }

        get("/integrations") {
            if (!call.requireAuth()) return@get
            val rows = repository.db.coreDao().getAllIntegrations()
            call.respondJson(JSONArray(rows.map { integrationToJson(it) }))
        }

        suspend fun handleSaveIntegration(call: ApplicationCall) {
            if (!call.requireAuth()) return
            val provider = call.parameters["provider"].orEmpty().trim()
            if (provider !in SignalRepository.SUPPORTED_PROVIDERS) {
                return call.respondJsonError(HttpStatusCode.BadRequest, "Unsupported provider.")
            }
            val body = call.readJsonBody() ?: return call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val configObj = body.optJSONObject("config") ?: JSONObject()
            val secretsObj = body.optJSONObject("secrets") ?: JSONObject()
            val secretsMap = linkedMapOf<String, String>()
            val sk = secretsObj.keys()
            while (sk.hasNext()) {
                val k = sk.next()
                val v = secretsObj.optString(k, "").trim()
                if (v.isNotEmpty()) secretsMap[k] = v
            }
            val removeKeys = if (body.optBoolean("clear_backup", false)) {
                when (provider) {
                    "twelve_data" -> com.example.data.repository.ProviderFailoverManager.TWELVE_DATA_BACKUP_KEYS
                    "angel_one" -> com.example.data.repository.ProviderFailoverManager.ANGEL_ONE_BACKUP_KEYS
                    "fyers" -> com.example.data.repository.ProviderFailoverManager.FYERS_BACKUP_KEYS
                    else -> emptyList()
                }
            } else emptyList()
            repository.saveIntegration(provider, configObj.toString(), secretsMap, removeKeys)
            call.respondJson(JSONObject().put("ok", true).put("status", "saved").put("provider", provider))
        }
        post("/integrations/{provider}") { handleSaveIntegration(call) }
        put("/integrations/{provider}") { handleSaveIntegration(call) }

        delete("/integrations/{provider}/backup") {
            if (!call.requireAuth()) return@delete
            val provider = call.parameters["provider"].orEmpty().trim()
            if (provider !in setOf("twelve_data", "angel_one", "fyers")) {
                return@delete call.respondJsonError(HttpStatusCode.BadRequest, "Backup credentials are only supported for twelve_data, angel_one, and fyers.")
            }
            repository.clearBackupCredentials(provider)
            call.respondJson(JSONObject().put("ok", true).put("status", "backup_cleared").put("provider", provider))
        }

        delete("/integrations/{provider}") {
            if (!call.requireAuth()) return@delete
            val provider = call.parameters["provider"].orEmpty().trim()
            if (provider !in SignalRepository.SUPPORTED_PROVIDERS) {
                return@delete call.respondJsonError(HttpStatusCode.BadRequest, "Unsupported provider.")
            }
            repository.deleteIntegration(provider)
            call.respondJson(JSONObject().put("ok", true).put("status", "deleted").put("provider", provider))
        }

        post("/sync") {
            if (!call.requireAuth()) return@post
            val res = repository.syncClient.syncGoogleSheets()
            call.respondJson(
                JSONObject().apply {
                    put("status", res.status)
                    put("imported", res.imported)
                    put("duplicates", res.duplicates)
                    put("skipped", res.skipped)
                    put("failed", res.failed)
                    put("detail", res.detail)
                }
            )
        }

        get("/sync/logs") {
            if (!call.requireAuth()) return@get
            val logs = repository.db.coreDao().getSyncLogs()
            call.respondJson(JSONArray(logs.map { syncLogToJson(it) }))
        }

        post("/binance/test") {
            if (!call.requireAuth()) return@post
            try {
                val (count, detail) = repository.testBinance()
                call.respondJson(JSONObject().apply {
                    put("ok", true)
                    put("status", "connected")
                    put("candles", count)
                    put("sample_candles", count)
                    put("message", detail)
                    put("detail", detail)
                })
            } catch (e: ProviderError) {
                call.respondJsonError(HttpStatusCode.BadGateway, e.message ?: "Binance error")
            }
        }

        post("/candles/fetch") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val provider = body.optString("provider", "binance").trim()
            if (provider != "binance") {
                return@post call.respondJsonError(HttpStatusCode.BadRequest, "Only Binance public candles are fetched through this endpoint.")
            }
            val symbol = body.optString("symbol", "BTCUSDT").trim().uppercase(Locale.US)
            val timeframe = body.optString("timeframe", "1m").trim()
            val start = body.optString("start", "")
            val end = body.optString("end", "")
            try {
                val (fetched, stored) = repository.fetchManualBinanceCandles(symbol, timeframe, start, end)
                call.respondJson(JSONObject().put("fetched", fetched).put("downloaded", fetched).put("stored", stored))
            } catch (e: IllegalArgumentException) {
                call.respondJsonError(HttpStatusCode.BadRequest, e.message ?: "Invalid request")
            } catch (e: ProviderError) {
                call.respondJsonError(HttpStatusCode.BadGateway, e.message ?: "Provider error")
            }
        }

        post("/twelve-data/candles") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val symbol = body.optString("symbol", "EUR/USD").trim()
            val interval = body.optString("interval", "1min").trim()
            val start = body.optNullableString("start")
            val end = body.optNullableString("end")
            try {
                val (fetched, stored, credits) = repository.fetchManualTwelveDataCandles(symbol, interval, start, end)
                call.respondJson(JSONObject().apply {
                    put("fetched", fetched)
                    put("downloaded", fetched)
                    put("stored", stored)
                    put("credits_used", credits)
                })
            } catch (e: ProviderError) {
                call.respondJsonError(HttpStatusCode.BadGateway, e.message ?: "Twelve Data error")
            }
        }

        post("/twelve-data/test") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: JSONObject()
            val slot = body.optString("slot", "primary").trim()
            try {
                val (candles, credits, usedSlot) = repository.testTwelveData(slot)
                call.respondJson(JSONObject().apply {
                    put("ok", true)
                    put("status", "connected")
                    put("slot", usedSlot)
                    put("candles", candles)
                    put("credits_used", credits)
                    put("detail", "Twelve Data ($usedSlot) responded with $candles candle(s).")
                })
            } catch (e: ProviderError) {
                call.respondJsonError(HttpStatusCode.BadGateway, e.message ?: "Twelve Data error")
            }
        }

        get("/twelve-data/usage") {
            if (!call.requireAuth()) return@get
            val usage = repository.getTwelveDataUsage()
            val obj = JSONObject()
            for ((k, v) in usage) obj.put(k, v)
            call.respondJson(obj)
        }

        post("/angel-one/test") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: JSONObject()
            val slot = body.optString("slot", "primary").trim()
            try {
                val authAt = repository.testAngelOne(slot)
                val usedSlot = if (slot.equals("backup", ignoreCase = true)) "backup" else "primary"
                call.respondJson(JSONObject().apply {
                    put("ok", true)
                    put("status", "connected")
                    put("slot", usedSlot)
                    put("authenticated_at", authAt)
                })
            } catch (e: ProviderError) {
                call.respondJsonError(HttpStatusCode.BadGateway, e.message ?: "Angel One auth error")
            }
        }

        post("/angel-one/instruments/refresh") {
            if (!call.requireAuth()) return@post
            try {
                val count = repository.refreshAngelInstrumentMaster()
                call.respondJson(JSONObject().put("ok", true).put("status", "refreshed").put("count", count).put("instruments", count))
            } catch (e: ProviderError) {
                call.respondJsonError(HttpStatusCode.BadGateway, e.message ?: "Angel master download failed")
            }
        }

        get("/angel-one/catalog") {
            if (!call.requireAuth()) return@get
            val qp = call.request.queryParameters
            val obj = repository.getAngelCatalogJson(
                exchange = qp["exchange"] ?: "NFO",
                instType = qp["instrument_type"] ?: "FUTIDX",
                underlying = qp["underlying"].orEmpty(),
                expiry = qp["expiry"].orEmpty(),
                q = qp["q"].orEmpty()
            )
            call.respondJson(obj)
        }

        get("/angel-one/instruments") {
            if (!call.requireAuth()) return@get
            val qp = call.request.queryParameters
            val rows = repository.searchAngelInstruments(qp["q"].orEmpty(), qp["exchange"].orEmpty())
            call.respondJson(JSONArray(rows.map { r ->
                JSONObject().apply {
                    put("id", r.id)
                    put("symbol", r.symbol ?: "")
                    put("trading_symbol", r.tradingSymbol)
                    put("instrument_token", r.instrumentToken)
                    put("exchange_segment", r.exchangeSegment)
                    put("instrument_type", r.instrumentType ?: "")
                    put("expiry", r.expiry ?: "")
                    put("strike", r.strike ?: 0.0)
                    put("lot_size", r.lotSize ?: 0.0)
                }
            }))
        }

        get("/angel-one/mappings") {
            if (!call.requireAuth()) return@get
            val rows = repository.db.marketDao().getAllInstrumentMappings()
            call.respondJson(JSONArray(rows.map { r ->
                JSONObject().apply {
                    put("id", r.id)
                    put("lookup_key", r.lookupKey)
                    put("instrument_token", r.instrumentToken)
                    put("exchange_segment", r.exchangeSegment)
                    put("note", r.note ?: "")
                    put("updated_at", r.updatedAt)
                }
            }))
        }

        post("/angel-one/mappings") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val lookupKey = body.optString("lookup_key", "").trim()
            val token = body.optString("instrument_token", "").trim()
            val exchange = body.optString("exchange_segment", "NFO").trim().uppercase(Locale.US)
            val note = body.optString("note", "").trim()
            if (lookupKey.isEmpty() || token.isEmpty()) {
                return@post call.respondJsonError(HttpStatusCode.BadRequest, "lookup_key and instrument_token are required.")
            }
            try {
                repository.saveAngelMapping(lookupKey, token, exchange, note)
                call.respondJson(JSONObject().put("status", "mapped"))
            } catch (e: IllegalArgumentException) {
                call.respondJsonError(HttpStatusCode.BadRequest, e.message ?: "Invalid mapping")
            }
        }

        post("/angel-one/candles") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val tok = body.optString("instrument_token", "").ifBlank { body.optString("symboltoken", "") }
            try {
                val (fetched, stored) = repository.fetchManualAngelCandles(
                    exchange = body.optString("exchange", "NFO"),
                    token = tok,
                    rawInterval = body.optString("interval", "ONE_MINUTE"),
                    startIso = body.optString("start", ""),
                    endIso = body.optString("end", "")
                )
                call.respondJson(JSONObject().put("fetched", fetched).put("downloaded", fetched).put("stored", stored))
            } catch (e: IllegalArgumentException) {
                call.respondJsonError(HttpStatusCode.BadRequest, e.message ?: "Invalid request")
            } catch (e: ProviderError) {
                call.respondJsonError(HttpStatusCode.BadGateway, e.message ?: "Angel One error")
            }
        }

        get("/fyers/login-url") {
            if (!call.requireAuth()) return@get
            val slot = call.request.queryParameters["slot"]?.trim().orEmpty().ifBlank { "primary" }
            try {
                val (url, redirectUri) = repository.getFyersLoginUrl(slot)
                call.respondJson(JSONObject().apply {
                    put("ok", true)
                    put("slot", slot)
                    put("url", url)
                    put("redirect_uri", redirectUri)
                })
            } catch (e: ProviderError) {
                call.respondJsonError(HttpStatusCode.BadRequest, e.message ?: "FYERS App ID and Redirect URL are required.")
            }
        }

        post("/fyers/exchange-authcode") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val slot = body.optString("slot", "primary").trim()
            val authCode = body.optString("auth_code", "")
                .ifBlank { body.optString("redirect_url", "") }
                .ifBlank { body.optString("code", "") }
            try {
                val (usedSlot, generatedAt) = repository.exchangeFyersAuthCode(authCode, slot)
                call.respondJson(JSONObject().apply {
                    put("ok", true)
                    put("status", "token_generated")
                    put("slot", usedSlot)
                    put("generated_at", generatedAt)
                })
            } catch (e: ProviderError) {
                call.respondJsonError(HttpStatusCode.BadGateway, e.message ?: "FYERS auth_code exchange failed")
            }
        }

        post("/fyers/token") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: JSONObject()
            val slot = body.optString("slot", "primary").trim()
            try {
                val (usedSlot, generatedAt) = repository.generateFyersToken(slot)
                call.respondJson(JSONObject().apply {
                    put("ok", true)
                    put("status", "token_generated")
                    put("slot", usedSlot)
                    put("generated_at", generatedAt)
                })
            } catch (e: ProviderError) {
                call.respondJsonError(HttpStatusCode.BadGateway, e.message ?: "FYERS token generation failed")
            }
        }

        post("/fyers/test") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: JSONObject()
            val slot = body.optString("slot", "primary").trim()
            try {
                val (candles, testedAt, usedSlot) = repository.testFyers(slot)
                call.respondJson(JSONObject().apply {
                    put("ok", true)
                    put("status", "connected")
                    put("slot", usedSlot)
                    put("candles", candles)
                    put("tested_at", testedAt)
                })
            } catch (e: ProviderError) {
                call.respondJsonError(HttpStatusCode.BadGateway, e.message ?: "FYERS error")
            }
        }

        post("/fyers/candles") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val symbol = body.optString("symbol", "NSE:NIFTY50-INDEX").trim()
            val interval = body.optString("interval", "1").trim()
            val start = body.optString("start", "")
            val end = body.optString("end", "")
            try {
                val (fetched, stored) = repository.fetchManualFyersCandles(symbol, interval, start, end)
                call.respondJson(JSONObject().put("fetched", fetched).put("downloaded", fetched).put("stored", stored))
            } catch (e: IllegalArgumentException) {
                call.respondJsonError(HttpStatusCode.BadRequest, e.message ?: "Invalid request")
            } catch (e: ProviderError) {
                call.respondJsonError(HttpStatusCode.BadGateway, e.message ?: "FYERS error")
            }
        }

        post("/fyers/instruments/refresh") {
            if (!call.requireAuth()) return@post
            try {
                val count = repository.refreshFyersSymbolMaster()
                call.respondJson(JSONObject().put("ok", true).put("status", "refreshed").put("count", count).put("instruments", count))
            } catch (e: ProviderError) {
                call.respondJsonError(HttpStatusCode.BadGateway, e.message ?: "FYERS symbol master download failed")
            }
        }

        get("/fyers/usage") {
            if (!call.requireAuth()) return@get
            val usage = repository.getFyersUsage()
            val obj = JSONObject()
            for ((k, v) in usage) obj.put(k, v)
            call.respondJson(obj)
        }

        get("/angel-one/usage") {
            if (!call.requireAuth()) return@get
            val usage = repository.getAngelOneUsage()
            val obj = JSONObject()
            for ((k, v) in usage) obj.put(k, v)
            call.respondJson(obj)
        }

        get("/market/coverage") {
            if (!call.requireAuth()) return@get
            val rows = repository.db.marketDao().getMarketCoverage()
            call.respondJson(JSONArray(rows.map { r ->
                JSONObject().apply {
                    put("provider", r.provider)
                    put("symbol", r.symbol)
                    put("raw_symbol", r.rawSymbol)
                    put("exchange", r.exchange)
                    put("interval", r.interval)
                    put("candles", r.candles)
                    put("earliest", r.earliest ?: "")
                    put("latest", r.latest ?: "")
                    put("first_candle", r.earliest ?: "")
                    put("last_candle", r.latest ?: "")
                    put("last_retrieved", r.lastRetrieved ?: r.latest ?: "")
                }
            }))
        }

        delete("/market/cache") {
            if (!call.requireAuth()) return@delete
            val provider = call.request.queryParameters["provider"].orEmpty().trim()
            val symbol = call.request.queryParameters["symbol"].orEmpty().trim()
            if (provider.isEmpty() || symbol.isEmpty()) {
                return@delete call.respondJsonError(HttpStatusCode.BadRequest, "provider and symbol are required.")
            }
            val deleted = repository.deleteMarketCache(provider, symbol)
            call.respondJson(JSONObject().put("deleted", deleted))
        }

        get("/analytics/channels") {
            if (!call.requireAuth()) return@get
            val qp = call.request.queryParameters
            val entryMode = repository.normalizeEntryMode(qp["entry_mode"].orEmpty())
            val executionMode = repository.normalizeExecutionMode(qp["execution_mode"])
            val rows = repository.getFilteredChannelAnalytics(
                category = qp["category"].orEmpty(),
                channel = qp["channel"].orEmpty(),
                dateFrom = qp["date_from"].orEmpty(),
                dateTo = qp["date_to"].orEmpty(),
                pnlBasis = qp["pnl_basis"].orEmpty().ifBlank { "tp1" },
                groupId = qp["group_id"]?.toLongOrNull(),
                verificationStatus = qp["verification_status"] ?: qp["status"].orEmpty(),
                entryMode = entryMode,
                executionMode = executionMode
            )
            call.respondJson(JSONArray(rows.map { r ->
                JSONObject().apply {
                    put("channel", r.channel)
                    put("total", r.total)
                    put("today_total", r.todayTotal)
                    put("today_tp", r.todayTp)
                    put("today_sl", r.todaySl)
                    put("parsed", r.parsed)
                    put("trades_triggered", r.tradesTriggered)
                    put("targets", r.targets)
                    put("tp1_hits", r.tp1Hits)
                    put("tp2_hits", r.tp2Hits)
                    put("tp3_hits", r.tp3Hits)
                    put("all_tp_hits", r.allTpHits)
                    put("tp_then_sl_hits", r.tpThenSlHits)
                    put("stops", r.stops)
                    put("pending", r.pending)
                    put("win_rate", r.winRate)
                    put("pnl_inr", r.pnlInr)
                    put("pnl_usd", r.pnlUsd)
                    put("today_pnl_inr", r.todayPnlInr)
                    put("today_pnl_usd", r.todayPnlUsd)
                    put("pnl_basis", r.pnlBasis)
                    put("entry_mode", r.entryMode)
                    put("execution_mode", r.executionMode)
                    put("entry1_win_rate", r.entry1WinRate)
                    put("entry1_pnl_inr", r.entry1PnlInr)
                    put("entry1_pnl_usd", r.entry1PnlUsd)
                    put("entry2_win_rate", r.entry2WinRate)
                    put("entry2_pnl_inr", r.entry2PnlInr)
                    put("entry2_pnl_usd", r.entry2PnlUsd)
                    put("avg_entry_win_rate", r.avgEntryWinRate)
                    put("avg_entry_pnl_inr", r.avgEntryPnlInr)
                    put("avg_entry_pnl_usd", r.avgEntryPnlUsd)
                    put("categories", JSONArray(r.categories))
                    put("groups", JSONArray(r.groups))
                    put("breakeven_cycles", r.breakevenCycles)
                    put("avg_breakeven_confidence", r.avgBreakevenConfidence ?: JSONObject.NULL)
                    put("breakeven_confidence_tier", r.breakevenConfidenceTier ?: JSONObject.NULL)
                }
            }))
        }

        // ==================== Channel Groups & Grouped P&L ====================

        get("/channel-groups") {
            if (!call.requireAuth()) return@get
            val groups = repository.listChannelGroups()
            val availableItems = repository.getAvailableChannelItems()
            call.respondJson(JSONObject().apply {
                put("groups", JSONArray(groups.map { channelGroupToJson(it) }))
                put("available_channels", JSONArray(availableItems.map { it.channel }))
                put("available_channel_items", JSONArray(availableItems.map { item ->
                    JSONObject().apply {
                        put("channel", item.channel)
                        put("categories", JSONArray(item.categories))
                        put("signal_count", item.signalCount)
                    }
                }))
            })
        }

        post("/channel-groups") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val name = body.optString("name", "")
            val description = body.optString("description", "")
            val channels = parseStringListFlexible(body.opt("channels"))
            try {
                val created = repository.createChannelGroup(name, description, channels)
                call.respondJson(channelGroupToJson(created), HttpStatusCode.Created)
            } catch (e: IllegalArgumentException) {
                call.respondJsonError(HttpStatusCode.BadRequest, e.message ?: "Invalid channel group.")
            } catch (e: Exception) {
                call.respondJsonError(HttpStatusCode.InternalServerError, e.message ?: "Failed to create channel group.")
            }
        }

        post("/channel-groups/bulk-assign") {
            if (!call.requireAuth()) return@post
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val channels = parseStringListFlexible(body.opt("channels"))
            val groupArr = body.optJSONArray("group_ids")
            val groupIds = if (groupArr != null) {
                (0 until groupArr.length()).mapNotNull { groupArr.optLong(it, -1L).takeIf { id -> id > 0L } }
            } else emptyList()
            if (channels.isEmpty() || groupIds.isEmpty()) {
                return@post call.respondJsonError(HttpStatusCode.BadRequest, "channels and group_ids are required.")
            }
            val updated = repository.assignChannelsToGroups(channels, groupIds)
            call.respondJson(JSONObject().put("updated_groups", updated).put("groups", JSONArray(repository.listChannelGroups().map { channelGroupToJson(it) })))
        }

        suspend fun handleUpdateGroup(call: ApplicationCall) {
            if (!call.requireAuth()) return
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return call.respondJsonError(HttpStatusCode.BadRequest, "Invalid group id.")
            val body = call.readJsonBody() ?: return call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val name = body.optString("name", "")
            val desc = if (body.has("description")) body.optString("description", "") else null
            try {
                val updated = repository.renameChannelGroup(id, name, desc)
                call.respondJson(channelGroupToJson(updated))
            } catch (e: NoSuchElementException) {
                call.respondJsonError(HttpStatusCode.NotFound, e.message ?: "Channel group not found.")
            } catch (e: IllegalArgumentException) {
                call.respondJsonError(HttpStatusCode.BadRequest, e.message ?: "Invalid channel group.")
            }
        }
        put("/channel-groups/{id}") { handleUpdateGroup(call) }
        patch("/channel-groups/{id}") { handleUpdateGroup(call) }

        delete("/channel-groups/{id}") {
            if (!call.requireAuth()) return@delete
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@delete call.respondJsonError(HttpStatusCode.BadRequest, "Invalid group id.")
            val deleted = repository.deleteChannelGroup(id)
            if (!deleted) {
                return@delete call.respondJsonError(HttpStatusCode.NotFound, "Channel group not found.")
            }
            call.respondJson(JSONObject().put("deleted", true).put("id", id))
        }

        put("/channel-groups/{id}/members") {
            if (!call.requireAuth()) return@put
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@put call.respondJsonError(HttpStatusCode.BadRequest, "Invalid group id.")
            val body = call.readJsonBody() ?: return@put call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val channels = parseStringListFlexible(body.opt("channels"))
            try {
                val updated = repository.setGroupChannels(id, channels)
                call.respondJson(channelGroupToJson(updated))
            } catch (e: NoSuchElementException) {
                call.respondJsonError(HttpStatusCode.NotFound, e.message ?: "Channel group not found.")
            }
        }

        post("/channel-groups/{id}/members") {
            if (!call.requireAuth()) return@post
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid group id.")
            val body = call.readJsonBody() ?: return@post call.respondJsonError(HttpStatusCode.BadRequest, "Invalid JSON body.")
            val channels = (parseStringListFlexible(body.opt("channels")) + listOfNotNull(body.optNullableString("channel"))).distinct()
            if (channels.isEmpty()) {
                return@post call.respondJsonError(HttpStatusCode.BadRequest, "At least one channel is required.")
            }
            try {
                val updated = repository.addChannelsToGroup(id, channels)
                call.respondJson(channelGroupToJson(updated))
            } catch (e: NoSuchElementException) {
                call.respondJsonError(HttpStatusCode.NotFound, e.message ?: "Channel group not found.")
            }
        }

        suspend fun handleRemoveGroupMembers(call: ApplicationCall) {
            if (!call.requireAuth()) return
            val id = call.parameters["id"]?.toLongOrNull()
                ?: return call.respondJsonError(HttpStatusCode.BadRequest, "Invalid group id.")
            val qCh = call.request.queryParameters["channel"]?.takeIf { it.isNotBlank() }
            val body = runCatching { call.receiveText() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
            val channels = (parseStringListFlexible(body?.opt("channels")) +
                listOfNotNull(body?.optNullableString("channel"), qCh)).distinct()
            if (channels.isEmpty()) {
                return call.respondJsonError(HttpStatusCode.BadRequest, "Specify channel(s) to remove.")
            }
            try {
                val updated = repository.removeChannelsFromGroup(id, channels)
                call.respondJson(channelGroupToJson(updated))
            } catch (e: NoSuchElementException) {
                call.respondJsonError(HttpStatusCode.NotFound, e.message ?: "Channel group not found.")
            }
        }
        delete("/channel-groups/{id}/members") { handleRemoveGroupMembers(call) }
        post("/channel-groups/{id}/members/remove") { handleRemoveGroupMembers(call) }

        get("/analytics/channel-groups") {
            if (!call.requireAuth()) return@get
            val qp = call.request.queryParameters
            val groupId = qp["group_id"]?.toLongOrNull()
            val basis = qp["pnl_basis"].orEmpty().ifBlank { "tp1" }
            val entryMode = repository.normalizeEntryMode(qp["entry_mode"].orEmpty())
            val executionMode = repository.normalizeExecutionMode(qp["execution_mode"])
            val rows = repository.getChannelGroupAnalytics(
                groupId = groupId,
                category = qp["category"].orEmpty(),
                dateFrom = qp["date_from"].orEmpty(),
                dateTo = qp["date_to"].orEmpty(),
                verificationStatus = qp["verification_status"] ?: qp["status"].orEmpty(),
                pnlBasis = basis,
                entryMode = entryMode,
                executionMode = executionMode
            )
            call.respondJson(JSONObject().apply {
                put("pnl_basis", basis)
                put("entry_mode", entryMode)
                put("execution_mode", executionMode)
                put("groups", JSONArray(rows.map { channelGroupAnalyticsToJson(it) }))
            })
        }

        get("/api-health") {
            if (!call.requireAuth()) return@get
            val health = repository.getApiHealthSummary()
            val usageObj = JSONObject()
            for ((k, v) in health.twelveDataUsage) usageObj.put(k, v)
            val fyersUsageObj = JSONObject()
            for ((k, v) in health.fyersUsage) fyersUsageObj.put(k, v)
            val angelUsageObj = JSONObject()
            for ((k, v) in health.angelOneUsage) angelUsageObj.put(k, v)
            call.respondJson(
                JSONObject().apply {
                    put("overall_status", health.overallStatus)
                    put("active_alerts", JSONArray(health.activeAlerts.map { a ->
                        JSONObject().apply {
                            put("provider", a.provider)
                            put("severity", a.severity)
                            put("category", a.category)
                            put("http_code", a.httpCode ?: JSONObject.NULL)
                            put("message", a.message)
                            put("occurred_at", a.occurredAt)
                        }
                    }))
                    put("providers", JSONArray(health.providers.map { p ->
                        JSONObject().apply {
                            put("provider", p.provider)
                            put("display_name", p.displayName)
                            put("status", p.status)
                            put("calls_24h", p.calls24h)
                            put("errors_24h", p.errors24h)
                            put("rate_limit_hits_24h", p.rateLimitHits24h)
                            put("last_success_at", p.lastSuccessAt ?: JSONObject.NULL)
                            put("last_error_at", p.lastErrorAt ?: JSONObject.NULL)
                            put("last_error_category", p.lastErrorCategory ?: JSONObject.NULL)
                            put("last_http_code", p.lastHttpCode ?: JSONObject.NULL)
                            put("last_error_message", p.lastErrorMessage ?: JSONObject.NULL)
                            put("backup_configured", p.backupConfigured)
                            put("active_slot", p.activeSlot)
                            put("failover_note", p.failoverNote ?: JSONObject.NULL)
                        }
                    }))
                    put("twelve_data_usage", usageObj)
                    put("fyers_usage", fyersUsageObj)
                    put("angel_one_usage", angelUsageObj)
                    put("recent_incidents", JSONArray(health.recentIncidents.map { inc ->
                        JSONObject().apply {
                            put("id", inc.id)
                            put("provider", inc.provider)
                            put("endpoint", inc.endpoint)
                            put("requested_at", inc.requestedAt)
                            put("status", inc.status)
                            put("http_code", inc.httpCode ?: JSONObject.NULL)
                            put("error_category", inc.errorCategory)
                            put("error", inc.error ?: "")
                        }
                    }))
                }
            )
        }

        get("/logs") {
            if (!call.requireAuth()) return@get
            val logs = repository.db.coreDao().getRecentSystemLogs()
            call.respondJson(JSONArray(logs.map { l ->
                JSONObject().apply {
                    put("id", l.id)
                    put("created_at", l.createdAt)
                    put("severity", l.severity)
                    put("source", l.source)
                    put("message", l.message)
                }
            }))
        }

        get("/export/{kind}") {
            if (!call.requireAuth()) return@get
            val rawKind = call.parameters["kind"].orEmpty().removeSuffix(".csv")
            val qp = call.request.queryParameters
            try {
                val (filename, csv) = repository.exportCsv(
                    kind = rawKind,
                    provider = qp["provider"].orEmpty(),
                    symbol = qp["symbol"].orEmpty(),
                    interval = qp["interval"].orEmpty(),
                    startIso = qp["start"].orEmpty(),
                    endIso = qp["end"].orEmpty()
                )
                call.addSecurityHeaders(isApi = true)
                call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"$filename\"")
                call.respondText(csv, ContentType.Text.CSV)
            } catch (e: IllegalArgumentException) {
                call.respondJsonError(HttpStatusCode.NotFound, e.message ?: "Unknown export kind")
            }
        }

        post("/backup") {
            if (!call.requireAuth()) return@post
            try {
                val (name, detail) = repository.createLocalBackup()
                call.respondJson(JSONObject().apply {
                    put("status", "created")
                    put("backup", name)
                    put("detail", detail)
                })
            } catch (e: Exception) {
                call.respondJsonError(HttpStatusCode.InternalServerError, e.message ?: "Backup failed")
            }
        }

        get("/backup/download") {
            if (!call.requireAuth()) return@get
            val requestedFile = call.request.queryParameters["file"]?.trim().orEmpty()
            try {
                val file = if (requestedFile.isNotEmpty()) {
                    repository.resolveExistingBackupFile(requestedFile)
                        ?: return@get call.respondJsonError(HttpStatusCode.NotFound, "Backup file not found.")
                } else {
                    repository.createLocalBackupFile().first
                }
                call.addSecurityHeaders(isApi = true)
                call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"${file.name}\"")
                call.respondOutputStream(ContentType.Application.OctetStream) {
                    file.inputStream().use { it.copyTo(this) }
                }
            } catch (e: Exception) {
                call.respondJsonError(HttpStatusCode.InternalServerError, e.message ?: "Backup download failed")
            }
        }
    }

    private fun defaultSlRulesToDashboardJson(rules: Map<String, DefaultSlCategoryRule>): JSONObject {
        data class CatMeta(val key: String, val title: String, val unit: String, val unitLabel: String, val sizingMode: String)
        val metas = listOf(
            CatMeta("OPTIONS", "Index Options", "points", "Option Premium Points (₹)", "lots"),
            CatMeta("STOCK_OPTIONS", "Stock Options", "points", "Option Premium Points (₹)", "lots"),
            CatMeta("MCX", "MCX Commodities (Futures & Options)", "points", "MCX Points (₹)", "lots"),
            CatMeta("FOREX", "Forex & Global Commodities", "pips", "Pips", "lots"),
            CatMeta("CRYPTO", "Crypto (USD-M Futures)", "pct", "Percentage (%)", "usd")
        )
        val catArr = JSONArray()
        for (m in metas) {
            val block = rules[m.key] ?: DefaultSlCategoryRule()
            val symArr = JSONArray()
            for ((sk, sv) in block.symbols) {
                val label = when {
                    sk.endsWith(":OPT") -> "${sk.removeSuffix(":OPT")} (Options CE/PE)"
                    sk.endsWith(":FUT") -> "${sk.removeSuffix(":FUT")} (Futures)"
                    sk == "XAUUSD" -> "XAUUSD (Gold)"
                    sk == "XAGUSD" -> "XAGUSD (Silver)"
                    sk == "USOIL" -> "USOIL (WTI Crude)"
                    sk == "UKOIL" -> "UKOIL (Brent Crude)"
                    sk == "XCUUSD" -> "XCUUSD (Copper)"
                    sk == "XNGUSD" -> "XNGUSD (Natural Gas)"
                    else -> sk
                }
                val hint = if (m.unit == "pips") "pip=${DefaultRulesEngine.forexPipSize(sk)}" else m.unit
                val srcVal = if (sv.lotSize != null && sv.lotSize > 0.0) sv.lotSizeSource ?: "manual" else null
                symArr.put(
                    JSONObject().apply {
                        put("key", sk)
                        put("label", label)
                        put("hint", hint)
                        put("sl", sv.sl ?: "")
                        put("tp1", sv.tp1 ?: "")
                        put("tp2", sv.tp2 ?: "")
                        put("tp3", sv.tp3 ?: "")
                        put("lots", sv.lots ?: "")
                        put("lot_size", sv.lotSize ?: "")
                        put("lot_size_source", srcVal ?: JSONObject.NULL)
                        put("lot_size_source_label", DefaultRulesEngine.formatLotSizeSourceLabel(srcVal))
                        put("usd_amount", sv.usdAmount ?: "")
                    }
                )
            }
            val allowCatLotSize = m.key !in setOf("MCX", "FOREX")
            catArr.put(
                JSONObject().apply {
                    put("key", m.key)
                    put("title", m.title)
                    put("unit", m.unit)
                    put("unit_label", m.unitLabel)
                    put("sizing_mode", m.sizingMode)
                    put("allow_category_lot_size", allowCatLotSize)
                    put("category_default", block.categoryDefault ?: "")
                    put("tp1", block.tp1 ?: "")
                    put("tp2", block.tp2 ?: "")
                    put("tp3", block.tp3 ?: "")
                    put("lots", block.lots)
                    put("lot_size", if (allowCatLotSize) (block.lotSize ?: "") else "")
                    put("usd_amount", block.usdAmount)
                    put("symbols", symArr)
                }
            )
        }
        return JSONObject().apply {
            put("categories", catArr)
            put("rules", JSONObject(DefaultRulesEngine.rulesToJson(rules)))
        }
    }

    private suspend fun ApplicationCall.requireAuth(): Boolean {
        val remote = request.origin.remoteAddress
        if (!authManager.isAllowedLanAddress(remote)) {
            respondJsonError(HttpStatusCode.Forbidden, "Access restricted to private LAN addresses.")
            return false
        }
        if (authManager.isRateLimited(remote)) {
            respondJsonError(HttpStatusCode.TooManyRequests, "Too many failed authentication attempts. Wait 60 seconds.")
            return false
        }
        if (!authManager.isValidCsrfHeaders(
                request.httpMethod.value,
                request.header(HttpHeaders.Origin),
                request.header(HttpHeaders.Host),
                request.header("X-Requested-With")
            )
        ) {
            respondJsonError(HttpStatusCode.Forbidden, "CSRF validation failed.")
            return false
        }

        val authHeader = request.header(HttpHeaders.Authorization).orEmpty()
        val token = if (authHeader.startsWith("Bearer ", ignoreCase = true)) {
            authHeader.substring(7).trim()
        } else {
            ""
        }
        if (!authManager.verifyAnyToken(token)) {
            authManager.recordAuthFailure(remote)
            respondJsonError(HttpStatusCode.Unauthorized, "Authentication required.")
            return false
        }
        authManager.clearAuthFailures(remote)
        return true
    }

    private fun ApplicationCall.addSecurityHeaders(isApi: Boolean) {
        response.header("X-Content-Type-Options", "nosniff")
        response.header("X-Frame-Options", "DENY")
        response.header("Referrer-Policy", "no-referrer")
        response.header(
            HttpHeaders.CacheControl,
            if (isApi) "no-store" else "no-store, no-cache, must-revalidate, max-age=0"
        )
        response.header(HttpHeaders.Pragma, "no-cache")
    }

    private suspend fun ApplicationCall.readJsonBody(): JSONObject? = try {
        val raw = receiveText()
        if (raw.isBlank()) JSONObject() else JSONObject(raw)
    } catch (_: Exception) {
        null
    }

    private suspend fun ApplicationCall.respondJson(obj: JSONObject, status: HttpStatusCode = HttpStatusCode.OK) {
        addSecurityHeaders(isApi = true)
        respondText(obj.toString(), ContentType.Application.Json, status)
    }

    private suspend fun ApplicationCall.respondJson(arr: JSONArray, status: HttpStatusCode = HttpStatusCode.OK) {
        addSecurityHeaders(isApi = true)
        respondText(arr.toString(), ContentType.Application.Json, status)
    }

    private suspend fun ApplicationCall.respondJsonError(status: HttpStatusCode, message: String) {
        addSecurityHeaders(isApi = true)
        respondText(JSONObject().put("error", message).toString(), ContentType.Application.Json, status)
    }

    private fun integrationToJson(entity: IntegrationEntity): JSONObject {
        val secretFields = repository.secretStore.getProviderSecretFieldNames(entity.provider)
        val fieldSet = secretFields.toSet()
        val fyersPrimaryAuto = "app_id" in fieldSet &&
            listOf("secret_id", "totp_secret", "pin", "redirect_uri").all { it in fieldSet } &&
            ("user_id" in fieldSet || "fy_id" in fieldSet)
        val fyersBackupAuto = "backup_app_id" in fieldSet &&
            listOf("backup_secret_id", "backup_totp_secret", "backup_pin", "backup_redirect_uri").all { it in fieldSet } &&
            ("backup_user_id" in fieldSet || "backup_fy_id" in fieldSet)
        val hasPrimary = when (entity.provider) {
            "twelve_data" -> "api_key" in fieldSet
            "angel_one" -> listOf("api_key", "client_id", "password", "totp_secret").all { it in fieldSet }
            "fyers" -> ("app_id" in fieldSet && "access_token" in fieldSet) || fyersPrimaryAuto
            else -> fieldSet.isNotEmpty()
        }
        val hasBackup = when (entity.provider) {
            "twelve_data" -> "backup_api_key" in fieldSet
            "angel_one" -> listOf("backup_api_key", "backup_client_id", "backup_password", "backup_totp_secret").all { it in fieldSet }
            "fyers" -> ("backup_app_id" in fieldSet && "backup_access_token" in fieldSet) || fyersBackupAuto
            else -> false
        }
        val cfgObj = try {
            JSONObject(entity.configJson)
        } catch (_: Exception) {
            JSONObject()
        }
        return JSONObject().apply {
            put("provider", entity.provider)
            put("config", cfgObj)
            put("status", entity.status)
            put("updated_at", entity.updatedAt)
            put("secret_fields", JSONArray(secretFields))
            put("has_secrets", secretFields.isNotEmpty())
            put("has_primary_secrets", hasPrimary)
            put("has_backup_secrets", hasBackup)
            put("backup_configured", hasBackup)
            if (entity.provider == "fyers") {
                put("has_auto_login", fyersPrimaryAuto)
                put("has_backup_auto_login", fyersBackupAuto)
            }
        }
    }

    private fun rawNotifToJson(r: RawNotificationEntity): JSONObject = JSONObject().apply {
        put("id", r.id)
        put("received_at", r.receivedAt ?: "")
        put("notification_time", r.notificationTime ?: "")
        put("source_app", r.sourceApp ?: "")
        put("channel", r.channel ?: "")
        put("category", r.category ?: "")
        put("title", r.title ?: "")
        put("message", r.message ?: "")
        put("notification_id", r.notificationId ?: "")
        put("is_duplicate", r.isDuplicate)
        put("duplicate_of", r.duplicateOf ?: JSONObject.NULL)
        put("duplicate_reason", r.duplicateReason ?: JSONObject.NULL)
    }

    private fun syncLogToJson(s: com.example.data.local.SynchronizationLogEntity): JSONObject = JSONObject().apply {
        put("id", s.id)
        put("started_at", s.startedAt)
        put("finished_at", s.finishedAt ?: JSONObject.NULL)
        put("provider", s.provider)
        put("status", s.status)
        put("imported_rows", s.importedRows)
        put("duplicate_rows", s.duplicateRows)
        put("skipped_rows", s.skippedRows)
        put("failed_rows", s.failedRows)
        put("detail", s.detail ?: "")
    }

    private fun summaryToJson(sum: FilteredPnlSummary): JSONObject = JSONObject().apply {
        put("basis", sum.basis)
        put("entry_mode", sum.entryMode)
        put("execution_mode", sum.executionMode)
        put("total_signals", sum.totalSignals)
        put("tp1_hits", sum.tp1Hits)
        put("tp2_hits", sum.tp2Hits)
        put("tp3_hits", sum.tp3Hits)
        put("all_tp_hits", sum.allTpHits)
        put("tp_then_sl_hits", sum.tpThenSlHits)
        put("sl_only_hits", sum.slOnlyHits)
        put("active_monitoring", sum.activeMonitoring)
        put("win_rate", sum.winRate)
        put("pnl_inr", sum.pnlInr)
        put("pnl_usd", sum.pnlUsd)
        put("entry1_pnl_inr", sum.entry1PnlInr)
        put("entry1_pnl_usd", sum.entry1PnlUsd)
        put("entry2_pnl_inr", sum.entry2PnlInr)
        put("entry2_pnl_usd", sum.entry2PnlUsd)
        put("avg_entry_pnl_inr", sum.avgEntryPnlInr)
        put("avg_entry_pnl_usd", sum.avgEntryPnlUsd)
        put("breakeven_cycles", sum.breakevenCycles)
        put("avg_breakeven_confidence", sum.avgBreakevenConfidence ?: JSONObject.NULL)
        put("breakeven_confidence_tier", sum.breakevenConfidenceTier ?: JSONObject.NULL)
    }

    private fun enrichedSignalToJson(
        s: EnrichedSignal,
        pnlBasis: String = "tp1",
        entryMode: String = "combined",
        executionMode: String = "standard",
        lean: Boolean = false
    ): JSONObject {
        val normExec = repository.normalizeExecutionMode(executionMode)
        val r = s.row
        val outLegs = s.effectiveLegs(normExec)
        val outAvgLeg = s.effectiveAverageLegForMode(normExec)
        val avgLegObj = outAvgLeg?.let { JsonUtils.legToJsonObject(it) }
        val outStatus = s.effectiveStatus(normExec)
        val outTradesCount = s.effectiveTradesCount(normExec)
        val (beScore, beTier) = s.breakevenConfidenceForMode(normExec, entryMode)
        val beCycles = s.breakevenCyclesForMode(normExec, entryMode)
        val outHeadlinePnl = if (normExec == "standard") s.pnlAmount else s.pnlForBasis(pnlBasis, "combined", normExec)
        return JSONObject().apply {
            put("id", r.id)
            put("raw_notification_id", r.rawNotificationId)
            put("symbol", r.symbol ?: JSONObject.NULL)
            put("direction", r.direction ?: JSONObject.NULL)
            put("entry_price", r.entryPrice ?: JSONObject.NULL)
            put("additional_entries", JSONArray(s.additionalEntries))
            put("average_entry_price", s.averageEntryPrice ?: JSONObject.NULL)
            put("stop_loss", r.stopLoss ?: JSONObject.NULL)
            put("targets", JSONArray(s.targets))
            put("option_type", r.optionType ?: JSONObject.NULL)
            put("strike_price", r.strikePrice ?: JSONObject.NULL)
            put("expiry_date", r.expiryDate ?: JSONObject.NULL)
            put("entry_mode", r.entryMode)
            put("parsing_status", r.parsingStatus)
            put("parsing_confidence", r.parsingConfidence)
            put("manual_review_status", r.manualReviewStatus)
            put("verification_status", outStatus)
            put("standard_verification_status", r.verificationStatus)
            put("final_result", r.finalResult ?: JSONObject.NULL)
            put("parsing_explanation", r.parsingExplanation ?: "")
            put("price_scale_factor", r.priceScaleFactor ?: JSONObject.NULL)
            put("raw_levels", if (lean) JSONObject.NULL else (r.rawLevelsJson?.let { try { JSONObject(it) } catch (_: Exception) { null } } ?: JSONObject.NULL))
            put("reference_raw_notification_id", r.referenceRawNotificationId ?: JSONObject.NULL)
            put("reference_signal_time", r.referenceSignalTime ?: JSONObject.NULL)
            put("reference_entry_price", r.referenceEntryPrice ?: JSONObject.NULL)
            put("updated_at", r.updatedAt)
            put("received_at", r.receivedAt ?: "")
            put("notification_time", r.notificationTime ?: "")
            put("source_app", r.sourceApp ?: "")
            put("channel", r.channel ?: "")
            put("category", r.category ?: "")
            put("title", r.title ?: "")
            put("message", r.message ?: "")
            put("notification_id", r.notificationId ?: "")
            put("is_duplicate", r.isDuplicate)
            put("duplicate_of", r.duplicateOf ?: JSONObject.NULL)
            put("duplicate_reason", r.duplicateReason ?: JSONObject.NULL)
            put("duplicate_group_id", r.duplicateGroupId ?: JSONObject.NULL)
            put("first_scheduled_at", r.firstScheduledAt ?: JSONObject.NULL)
            put("next_scheduled_at", r.nextScheduledAt ?: JSONObject.NULL)
            put("last_verified_at", r.lastVerifiedAt ?: JSONObject.NULL)
            put("last_result", r.lastResult ?: JSONObject.NULL)
            put("scheduler_status", r.schedulerStatus ?: JSONObject.NULL)
            put("verification_timeframe", r.verificationTimeframe ?: "1m")
            put("entry_hit_at", r.entryHitAt ?: JSONObject.NULL)
            put("target_hit_at", r.targetHitAt ?: JSONObject.NULL)
            put("stop_loss_hit_at", r.stopLossHitAt ?: JSONObject.NULL)
            put("events", if (lean) JSONArray() else JsonUtils.eventsToJsonArray(s.events))
            put("legs", JsonUtils.legsToJsonArray(outLegs))
            put("average_leg", avgLegObj ?: JSONObject.NULL)
            put("trade_detail", r.tradeDetail ?: JSONObject.NULL)
            put("pnl_amount", outHeadlinePnl)
            put("basis_pnl_amount", s.pnlForBasis(pnlBasis, entryMode, normExec))
            put("entry1_pnl_amount", s.pnlForBasis(pnlBasis, "entry1", normExec))
            put("entry2_pnl_amount", s.pnlForBasis(pnlBasis, "entry2", normExec))
            put("avg_entry_pnl_amount", s.pnlForBasis(pnlBasis, "avg", normExec))
            put("entry_mode_filter", entryMode)
            put("execution_mode_filter", normExec)
            put("pnl_currency", s.pnlCurrency)
            put("trades_count", outTradesCount)
            put("max_tp_hit", s.maxTpHit)
            put("all_targets_hit", s.allTargetsHit)
            put("closed_by_sl_after_tp", s.closedBySlAfterTp)
            put("tp1_pnl_amount", s.tp1PnlAmount)
            put("tp2_pnl_amount", s.tp2PnlAmount)
            put("tp3_pnl_amount", s.tp3PnlAmount)
            put("highest_tp_pnl_amount", s.highestTpPnlAmount)
            put("sl_pnl_amount", s.slPnlAmount)
            put("tp_levels", JsonUtils.tpLevelsToJsonArray(s.tpLevels))
            put("closest_entry_price", r.closestEntryPrice ?: JSONObject.NULL)
            put("closest_entry_time", r.closestEntryTime ?: JSONObject.NULL)
            put("closest_entry_gap", r.closestEntryGap ?: JSONObject.NULL)
            put("closest_entry_pct", s.closestEntryPct ?: JSONObject.NULL)
            put("missed_tp_level", r.missedTpLevel ?: JSONObject.NULL)
            put("missed_outcome_time", r.missedOutcomeTime ?: JSONObject.NULL)
            put("monitoring_phase", s.monitoringPhase)
            put("age_minutes", s.ageMinutes)
            put("is_auto_scheduled", s.isAutoScheduled)
            put("is_recent", s.isRecent)
            put("is_manual_needed", s.isManualNeeded)
            put("is_historical", s.isHistorical)
            put("is_default_sl", s.isDefaultSl)
            put("is_default_tp", s.isDefaultTp)
            put("status_reason", s.statusReason)
            put("breakeven_cycles", beCycles)
            put("breakeven_confidence_score", beScore ?: JSONObject.NULL)
            put("breakeven_confidence_tier", beTier ?: JSONObject.NULL)
            put("resolved_underlying", s.resolvedUnderlying ?: JSONObject.NULL)
            put("resolved_expiry_date", s.resolvedExpiryDate ?: JSONObject.NULL)
            put("resolved_contract_symbol", s.resolvedContractSymbol ?: JSONObject.NULL)
            put("dte_days", s.dteDays ?: JSONObject.NULL)
            put("dte_label", s.dteLabel ?: JSONObject.NULL)
            put("is_expired_contract", s.isExpiredContract)
            put("is_expiry_day", s.isExpiryDay)
            put("lot_size", s.lotSize ?: JSONObject.NULL)
            put("lot_size_source", s.lotSizeSource ?: JSONObject.NULL)
            if (lean) put("is_lean", true)
        }
    }

    private fun multiStrikeSetupToJson(setup: MultiStrikeComparisonSetup): JSONObject = JSONObject().apply {
        put("signal_id", setup.signalId)
        put("channel", setup.channel)
        put("symbol", setup.symbol)
        put("option_type", setup.optionType)
        put("direction", setup.direction)
        put("signal_timestamp", setup.signalTimestamp)
        put("entry_timestamp", setup.entryTimestamp)
        put("reference_entry_price", setup.referenceEntryPrice ?: JSONObject.NULL)
        put("signal_strike_price", setup.signalStrikePrice ?: JSONObject.NULL)
        put("expiry_date", setup.expiryDate ?: JSONObject.NULL)
        put("dte_days", setup.dteDays ?: JSONObject.NULL)
        put("dte_label", setup.dteLabel ?: JSONObject.NULL)
        put("is_expired", setup.isExpired)
        put("can_edit_strikes", setup.canEditStrikes)
        put("expired_notice", setup.expiredNotice ?: JSONObject.NULL)
        put("strike_step", setup.strikeStep)
        put("lot_size", setup.lotSize)
        put("lot_size_source", setup.lotSizeSource)
        put("available_strikes", JSONArray(setup.availableStrikes))
        put("default_ladder", JSONArray(setup.defaultLadder.map { slot ->
            JSONObject().apply {
                put("bucket_code", slot.bucket.code)
                put("bucket_label", slot.bucket.label)
                put("bucket_group", slot.bucket.group)
                put("default_strike", slot.defaultStrike)
                put("selected_strike", slot.selectedStrike)
                put("is_overridden", slot.isOverridden)
            }
        }))
        put("rows", JSONArray(setup.rows.map { r ->
            JSONObject().apply {
                put("bucket_code", r.bucketCode)
                put("bucket_label", r.bucketLabel)
                put("bucket_group", r.bucketGroup)
                put("strike_price", r.strikePrice)
                put("default_strike_price", r.defaultStrikePrice)
                put("is_overridden", r.isOverridden)
                put("contract_symbol", r.contractSymbol ?: JSONObject.NULL)
                put("instrument_token", r.instrumentToken ?: JSONObject.NULL)
                put("provider", r.provider ?: JSONObject.NULL)
                put("lot_size", r.lotSize)
                put("lot_size_source", r.lotSizeSource)
                put("entry_timestamp", r.entryTimestamp ?: JSONObject.NULL)
                put("entry_premium", r.entryPremium ?: JSONObject.NULL)
                put("estimated_lot_capital", r.estimatedLotCapital ?: JSONObject.NULL)
                put("last_price", r.lastPrice ?: JSONObject.NULL)
                put("mfe_points", r.mfePoints ?: JSONObject.NULL)
                put("mfe_pct", r.mfePct ?: JSONObject.NULL)
                put("mae_points", r.maePoints ?: JSONObject.NULL)
                put("mae_pct", r.maePct ?: JSONObject.NULL)
                put("simulated_pnl_points", r.simulatedPnlPoints ?: JSONObject.NULL)
                put("simulated_pnl_amount", r.simulatedPnlAmount ?: JSONObject.NULL)
                put("simulated_return_pct", r.simulatedReturnPct ?: JSONObject.NULL)
                put("candle_count", r.candleCount)
                put("status", r.status)
                put("note", r.note ?: JSONObject.NULL)
            }
        }))
    }

    private fun notifJoinedToJson(n: NotificationJoinedRow): JSONObject = JSONObject().apply {
        put("id", n.id)
        put("received_at", n.receivedAt ?: "")
        put("notification_time", n.notificationTime ?: "")
        put("source_app", n.sourceApp ?: "")
        put("package", n.packageName ?: "")
        put("channel", n.channel ?: "")
        put("category", n.category ?: "")
        put("title", n.title ?: "")
        put("message", n.message ?: "")
        put("notification_id", n.notificationId ?: "")
        put("delivery_id", n.deliveryId ?: "")
        put("imported_at", n.importedAt)
        put("is_duplicate", n.isDuplicate)
        put("duplicate_of", n.duplicateOf ?: JSONObject.NULL)
        put("duplicate_reason", n.duplicateReason ?: JSONObject.NULL)
        put("duplicate_group_id", n.duplicateGroupId ?: JSONObject.NULL)
        put("signal_id", n.signalId ?: JSONObject.NULL)
        put("symbol", n.symbol ?: JSONObject.NULL)
        put("direction", n.direction ?: JSONObject.NULL)
        put("entry_price", n.entryPrice ?: JSONObject.NULL)
        put("additional_entries", JSONArray(JsonUtils.jsonToDoubleList(n.additionalEntries)))
        put("stop_loss", n.stopLoss ?: JSONObject.NULL)
        put("targets", JSONArray(JsonUtils.jsonToDoubleList(n.targets)))
        put("option_type", n.optionType ?: JSONObject.NULL)
        put("strike_price", n.strikePrice ?: JSONObject.NULL)
        put("expiry_date", n.expiryDate ?: JSONObject.NULL)
        put("entry_mode", n.entryMode ?: "limit")
        put("parsing_status", n.parsingStatus ?: "unparsed")
        put("manual_review_status", n.manualReviewStatus ?: "not_required")
        put("parsing_confidence", n.parsingConfidence ?: 0.0)
        put("parsing_explanation", n.parsingExplanation ?: "")
        put("verification_status", n.verificationStatus ?: "pending")
    }

    private fun eventToJson(ev: AppEvent): JSONObject = JSONObject().apply {
        put("type", ev.type)
        put("entity_id", ev.entityId ?: JSONObject.NULL)
        put("status", ev.status)
        put("detail", ev.detail ?: JSONObject.NULL)
        put("timestamp", ev.timestamp)
    }

    private fun parseStringListFlexible(raw: Any?): List<String> = when (raw) {
        is JSONArray -> (0 until raw.length()).mapNotNull { raw.opt(it)?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
        is String -> raw.split(",").mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
        else -> emptyList()
    }

    private fun channelGroupToJson(g: ChannelGroupSummary): JSONObject = JSONObject().apply {
        put("id", g.id)
        put("name", g.name)
        put("description", g.description)
        put("member_count", g.memberCount)
        put("channels", JSONArray(g.channels))
        put("created_at", g.createdAt)
        put("updated_at", g.updatedAt)
    }

    private fun channelGroupAnalyticsToJson(r: ChannelGroupAnalyticsRow): JSONObject = JSONObject().apply {
        put("group_id", r.groupId)
        put("group_name", r.groupName)
        put("description", r.description)
        put("member_count", r.memberCount)
        put("active_member_channels", r.activeMemberChannels)
        put("channels", JSONArray(r.channels))
        put("signal_count", r.signalCount)
        put("parsed_count", r.parsedCount)
        put("verified_count", r.verifiedCount)
        put("verified_coverage_pct", r.verifiedCoveragePct)
        put("trade_count", r.tradeCount)
        put("decided_trades", r.decidedTrades)
        put("tp1_hits", r.tp1Hits)
        put("tp2_hits", r.tp2Hits)
        put("tp3_hits", r.tp3Hits)
        put("all_tp_hits", r.allTpHits)
        put("tp_then_sl_hits", r.tpThenSlHits)
        put("sl_only_hits", r.slOnlyHits)
        put("pending_count", r.pendingCount)
        put("win_rate", r.winRate)
        put("pnl_inr", r.pnlInr)
        put("pnl_usd", r.pnlUsd)
        put("today_pnl_inr", r.todayPnlInr)
        put("today_pnl_usd", r.todayPnlUsd)
        put("gross_profit_inr", r.grossProfitInr)
        put("gross_loss_inr", r.grossLossInr)
        put("gross_profit_usd", r.grossProfitUsd)
        put("gross_loss_usd", r.grossLossUsd)
        put("profit_factor_inr", r.profitFactorInr ?: JSONObject.NULL)
        put("profit_factor_usd", r.profitFactorUsd ?: JSONObject.NULL)
        put("avg_return_inr", r.avgReturnInr)
        put("avg_return_usd", r.avgReturnUsd)
        put("max_drawdown_inr", r.maxDrawdownInr)
        put("max_drawdown_usd", r.maxDrawdownUsd)
        put("today_total", r.todayTotal)
        put("today_tp", r.todayTp)
        put("today_sl", r.todaySl)
        put("pnl_basis", r.pnlBasis)
        put("entry_mode", r.entryMode)
        put("execution_mode", r.executionMode)
        put("entry1_win_rate", r.entry1WinRate)
        put("entry1_pnl_inr", r.entry1PnlInr)
        put("entry1_pnl_usd", r.entry1PnlUsd)
        put("entry2_win_rate", r.entry2WinRate)
        put("entry2_pnl_inr", r.entry2PnlInr)
        put("entry2_pnl_usd", r.entry2PnlUsd)
        put("avg_entry_win_rate", r.avgEntryWinRate)
        put("avg_entry_pnl_inr", r.avgEntryPnlInr)
        put("avg_entry_pnl_usd", r.avgEntryPnlUsd)
        put("breakeven_cycles", r.breakevenCycles)
        put("avg_breakeven_confidence", r.avgBreakevenConfidence ?: JSONObject.NULL)
        put("breakeven_confidence_tier", r.breakevenConfidenceTier ?: JSONObject.NULL)
    }

    private fun aiAvailabilityToJson(avail: com.example.ai.AiProviderAvailability): JSONObject = JSONObject().apply {
        put("gemini_available", avail.geminiAvailable)
        put("gemini_device_key_configured", avail.geminiDeviceKeyConfigured)
        put("gemini_direct_model", avail.geminiDirectModel)
        put("groq_configured", avail.groqConfigured)
        put("groq_source", avail.groqSource)
        put("groq_model", avail.groqModel)
        put("local_llm_enabled", avail.localLlmEnabled)
        put("local_llm_configured", avail.localLlmConfigured)
        put("local_llm_base_url", avail.localLlmBaseUrl)
        put("local_llm_model", avail.localLlmModel)
        put("on_device_smart_available", avail.onDeviceSmartAvailable)
        put("default_provider", avail.defaultProvider)
    }

    private fun formatTemplateToJson(t: SignalFormatTemplateEntity): JSONObject = JSONObject().apply {
        put("id", t.id)
        put("name", t.name)
        put("scope", t.scope)
        put("channel_name", t.channelName ?: JSONObject.NULL)
        put("category", t.category ?: JSONObject.NULL)
        put("priority", t.priority)
        put("enabled", t.enabled == 1)
        put("source", t.source)
        put("sample_message", t.sampleMessage)
        put("template_json", t.templateJson)
        put("explanation", t.explanation ?: JSONObject.NULL)
        put("match_count", t.matchCount)
        put("last_matched_at", t.lastMatchedAt ?: JSONObject.NULL)
        put("created_at", t.createdAt)
        put("updated_at", t.updatedAt)
    }

    private fun expectedFieldsToJson(e: ExpectedSignalFields): JSONObject = JSONObject().apply {
        put("symbol", e.symbol ?: JSONObject.NULL)
        put("direction", e.direction ?: JSONObject.NULL)
        put("entry_price", e.entryPrice ?: JSONObject.NULL)
        put("additional_entries", JSONArray(e.additionalEntries))
        put("stop_loss", e.stopLoss ?: JSONObject.NULL)
        put("targets", JSONArray(e.targets))
        put("option_type", e.optionType ?: JSONObject.NULL)
        put("strike_price", e.strikePrice ?: JSONObject.NULL)
        put("expiry_date", e.expiryDate ?: JSONObject.NULL)
        put("entry_mode", e.entryMode)
        put("offset_mode", e.offsetMode)
        put("sl_offset_mode", e.slOffsetMode)
    }

    private fun parseExpectedFieldsJson(obj: JSONObject): ExpectedSignalFields = ExpectedSignalFields(
        symbol = obj.optNullableString("symbol"),
        direction = obj.optNullableString("direction"),
        entryPrice = obj.optNullableDouble("entry_price"),
        additionalEntries = parseDoubleListFlexible(obj.opt("additional_entries")),
        stopLoss = obj.optNullableDouble("stop_loss"),
        targets = parseDoubleListFlexible(obj.opt("targets")),
        optionType = obj.optNullableString("option_type"),
        strikePrice = obj.optNullableDouble("strike_price"),
        expiryDate = obj.optNullableString("expiry_date"),
        entryMode = obj.optNullableString("entry_mode") ?: "limit",
        offsetMode = obj.optNullableString("offset_mode") ?: "absolute",
        slOffsetMode = obj.optNullableString("sl_offset_mode") ?: "absolute"
    )

    private fun learnedDraftToJson(d: LearnedTemplateDraft): JSONObject = JSONObject().apply {
        put("suggested_name", d.suggestedName)
        put("template_json", d.ruleSpec.toJsonString())
        put("explanation", d.explanation)
        put(
            "verification",
            JSONObject().apply {
                put("verified", d.verification.verified)
                put("score", d.verification.score)
                put("matched_fields", JSONArray(d.verification.matchedFields))
                put("mismatched_fields", JSONArray(d.verification.mismatchedFields))
                put("summary", d.verification.summary)
                put("preview_signal", d.verification.previewSignal?.let { JsonUtils.parsedSignalToJsonObject(it) } ?: JSONObject.NULL)
            }
        )
    }

    private fun parseDoubleListFlexible(raw: Any?): List<Double> = when (raw) {
        is JSONArray -> (0 until raw.length()).mapNotNull { raw.opt(it)?.toString()?.trim()?.toDoubleOrNull() }
        is String -> raw.split(",").mapNotNull { it.trim().toDoubleOrNull() }
        else -> emptyList()
    }

    private fun JSONObject.optNullableString(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key, "").takeIf { it.isNotBlank() }

    private fun JSONObject.optNullableDouble(key: String): Double? =
        if (!has(key) || isNull(key)) null else opt(key)?.toString()?.trim()?.toDoubleOrNull()
}
