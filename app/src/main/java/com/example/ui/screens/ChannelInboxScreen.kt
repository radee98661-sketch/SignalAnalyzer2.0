package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Preview
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.local.NotificationJoinedRow
import com.example.data.repository.EnrichedSignal
import com.example.data.repository.InboxChannelItem
import com.example.data.repository.InboxChannelStats
import com.example.data.repository.InboxDailyHeatmapBucket
import com.example.data.repository.SignalChartData
import com.example.data.repository.VerificationService
import com.example.domain.model.ContractExpiryOption
import com.example.domain.parser.DefaultRulesEngine
import com.example.domain.verification.SignalLifecyclePolicy
import com.example.ui.components.DirectionPill
import com.example.ui.components.FullscreenOhlcDialog
import com.example.ui.components.MicroBadge
import com.example.ui.components.NeedsReviewQuickFixSheet
import com.example.ui.components.formatPnl
import com.example.ui.components.formatShortTimestamp
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.CoralContainer
import com.example.ui.theme.CoralRed
import com.example.ui.theme.EmeraldAccent
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.NavyBorder
import com.example.ui.theme.NavyBorderActive
import com.example.ui.theme.NavyCanvas
import com.example.ui.theme.NavyCard
import com.example.ui.theme.NavyCardElevated
import com.example.ui.theme.NavyInput
import com.example.ui.theme.NavyWell
import com.example.ui.theme.SignalBlue
import com.example.ui.theme.SignalBlueContainer
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.viewmodel.ChannelInboxUiState
import com.example.ui.viewmodel.MainViewModel
import com.example.util.JsonUtils
import com.example.util.TimeUtils
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

private val INBOX_AVATAR_COLORS = listOf(
    Color(0xFF2563EB),
    Color(0xFF0D9488),
    Color(0xFF7C3AED),
    Color(0xFFDB2777),
    Color(0xFFD97706),
    Color(0xFF059669),
    Color(0xFF4F46E5),
    Color(0xFF0284C7)
)

private val INBOX_DAY_FMT = DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.US)
private val INBOX_CLOCK_FMT = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

private fun inboxAvatarColor(name: String): Color {
    var h = 0
    for (ch in name) {
        h = (h shl 5) - h + ch.code
    }
    return INBOX_AVATAR_COLORS[abs(h) % INBOX_AVATAR_COLORS.size]
}

private fun inboxChannelInitials(name: String): String {
    val words = name.replace(Regex("[^a-zA-Z0-9\\s]"), " ")
        .trim()
        .split(Regex("\\s+"))
        .filter { it.isNotBlank() }
    return when {
        words.isEmpty() -> "CH"
        words.size == 1 -> words[0].take(2).uppercase(Locale.US)
        else -> "${words[0][0]}${words[1][0]}".uppercase(Locale.US)
    }
}

private fun formatInboxDayDivider(iso: String?): String {
    val inst = TimeUtils.parseUtcInstant(iso) ?: return iso?.take(10)?.ifBlank { "Unknown date" } ?: "Unknown date"
    val d = inst.atZone(SignalLifecyclePolicy.IST_ZONE).toLocalDate()
    val today = SignalLifecyclePolicy.todayIst()
    return when (d) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> INBOX_DAY_FMT.format(d)
    }
}

private fun formatInboxClock(iso: String?): String {
    val inst = TimeUtils.parseUtcInstant(iso) ?: return iso?.takeLast(8)?.take(5).orEmpty()
    return INBOX_CLOCK_FMT.format(inst.atZone(SignalLifecyclePolicy.IST_ZONE))
}

private fun formatInboxParsedSummary(m: NotificationJoinedRow): String {
    if (m.signalId == null) return "Not linked to a parsed signal yet."
    val sym = m.symbol ?: "UNPARSED"
    val opt = listOfNotNull(
        m.strikePrice?.let { DefaultRulesEngine.formatG(it) },
        m.optionType
    ).joinToString(" ").let { if (it.isNotEmpty()) " $it" else "" }
    val dir = m.direction?.takeIf { it.isNotBlank() } ?: "—"
    val extraList = JsonUtils.jsonToDoubleList(m.additionalEntries)
    val entryPart = when {
        m.entryPrice != null -> {
            val extraStr = if (extraList.isNotEmpty()) {
                " (+${extraList.joinToString("/") { DefaultRulesEngine.formatG(it) }})"
            } else ""
            "Entry ${DefaultRulesEngine.formatG(m.entryPrice)}$extraStr"
        }
        m.entryMode == "market_now" -> "Entry MKT NOW"
        m.entryMode == "teaser_waiting" -> "Teaser Linked"
        else -> "Entry —"
    }
    val slPart = "SL ${m.stopLoss?.let { DefaultRulesEngine.formatG(it) } ?: "—"}"
    val targets = JsonUtils.jsonToDoubleList(m.targets)
    val tpPart = if (targets.isNotEmpty()) {
        "TP ${targets.joinToString(" / ") { DefaultRulesEngine.formatG(it) }}"
    } else {
        "TP —"
    }
    return "$sym$opt • $dir • $entryPart • $slPart • $tpPart"
}

private fun parseTeaserLinkedSignalId(duplicateReason: String?): Long? {
    if (duplicateReason.isNullOrBlank()) return null
    val match = Regex("signal\\s*#(\\d+)", RegexOption.IGNORE_CASE).find(duplicateReason) ?: return null
    return match.groupValues.getOrNull(1)?.toLongOrNull()
}

@Composable
fun ChannelInboxScreen(
    viewModel: MainViewModel,
    onJumpToSignal: (signalId: Long, channel: String, category: String) -> Unit
) {
    val state by viewModel.inboxState.collectAsStateWithLifecycle()
    val hydratedDetails by viewModel.hydratedSignalDetails.collectAsStateWithLifecycle()
    val charts by viewModel.charts.collectAsStateWithLifecycle()
    val signalExpiries by viewModel.signalExpiries.collectAsStateWithLifecycle()
    val appSettings by viewModel.settings.collectAsStateWithLifecycle()
    val defaultOilFeed = VerificationService.normalizeOilFeedId(appSettings["default_oil_feed"])
    val isBusy by viewModel.isBusy.collectAsStateWithLifecycle()
    val quickFixAiState by viewModel.formatAiState.collectAsStateWithLifecycle()
    val quickFixAiAvailability by viewModel.aiAvailability.collectAsStateWithLifecycle()

    var quickFixSignalId by remember { mutableStateOf<Long?>(null) }
    var fullscreenSignalId by remember { mutableStateOf<Long?>(null) }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(NavyCanvas)
            .testTag("channel_inbox_screen")
    ) {
        val isSplitLayout = maxWidth >= 720.dp
        val isThreePaneLayout = maxWidth >= 1040.dp

        LaunchedEffect(isSplitLayout) {
            viewModel.refreshInboxChannels(autoSelectFirst = isSplitLayout)
        }

        if (isSplitLayout) {
            Row(modifier = Modifier.fillMaxSize()) {
                // Left Channel List Column
                ChannelInboxListPane(
                    state = state,
                    onRefresh = { viewModel.refreshInboxChannels(autoSelectFirst = true) },
                    onSelectCategory = { viewModel.selectInboxCategory(it) },
                    onSearchChange = { viewModel.setInboxChannelSearch(it) },
                    onSelectChannel = { viewModel.openInboxChannel(it) },
                    modifier = Modifier
                        .width(290.dp)
                        .fillMaxHeight()
                )
                VerticalDivider(color = NavyBorder)
                // Center Chat Stream Column
                ChannelInboxChatPane(
                    state = state,
                    showBackButton = false,
                    onBack = { viewModel.clearInboxSelectedChannel() },
                    onRefreshChat = {
                        viewModel.loadInboxMessages(resetLimit = false)
                        if (state.statsOpen) viewModel.loadInboxChannelStats(forceFresh = true)
                    },
                    onToggleStats = { viewModel.toggleInboxStats() },
                    onSelectStatsDays = { viewModel.setInboxStatsDays(it) },
                    onRefreshStats = { viewModel.loadInboxChannelStats(forceFresh = true) },
                    onMessageSearchChange = { viewModel.setInboxMessageSearch(it) },
                    onSelectDate = { viewModel.selectInboxDateFilter(it) },
                    onLoadMore = { viewModel.loadMoreInboxMessages() },
                    onPreviewSignal = { sigId, raw ->
                        if (state.previewSignalId == sigId) {
                            viewModel.closeInboxPreview()
                        } else {
                            viewModel.openInboxPreview(sigId, rawRow = raw)
                        }
                    },
                    onQuickFix = { sigId ->
                        quickFixSignalId = sigId
                        viewModel.hydrateSignalDetail(sigId)
                    },
                    onJumpToSignals = { sigId ->
                        val sel = state.selectedChannel
                        onJumpToSignal(sigId, sel?.channel.orEmpty(), sel?.category.orEmpty())
                    },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                )
                // Right 3rd-Column Inline Preview Pane on wide tablets (>= 1040dp)
                if (isThreePaneLayout && state.previewSignalId != null) {
                    VerticalDivider(color = NavyBorder)
                    InboxSignalPreviewPane(
                        state = state,
                        hydratedDetails = hydratedDetails,
                        charts = charts,
                        signalExpiries = signalExpiries,
                        defaultOilFeed = defaultOilFeed,
                        onClose = { viewModel.closeInboxPreview() },
                        onJumpToSignals = { sigId ->
                            val ch = state.previewSignal?.row?.channel ?: state.selectedChannel?.channel.orEmpty()
                            val cat = state.previewSignal?.row?.category ?: state.selectedChannel?.category.orEmpty()
                            onJumpToSignal(sigId, ch, cat)
                        },
                        onOpenLinkedSignal = { linkedId -> viewModel.openInboxPreview(linkedId) },
                        onVerifyNow = { sid -> viewModel.openInboxPreview(sid, forceVerify = true) },
                        onReparse = { sid -> viewModel.reparseSingleSignal(sid) },
                        onEdit = { sid ->
                            quickFixSignalId = sid
                            viewModel.hydrateSignalDetail(sid)
                        },
                        onDelete = { sid -> viewModel.deleteSignal(sid) },
                        onSelectExpiry = { sid, opt -> viewModel.selectSignalExpiry(sid, opt) },
                        onSelectOilFeed = { sid, feedId -> viewModel.selectSignalOilFeed(sid, feedId) },
                        onSetDefaultOilFeed = { feedId -> viewModel.setDefaultOilFeed(feedId) },
                        onOpenFullscreen = { sid -> fullscreenSignalId = sid },
                        modifier = Modifier
                            .width(420.dp)
                            .fillMaxHeight()
                    )
                }
            }
        } else {
            // Single-pane Phone flow: Channel Directory <-> Chat Stream
            if (state.selectedChannel == null) {
                ChannelInboxListPane(
                    state = state,
                    onRefresh = { viewModel.refreshInboxChannels(autoSelectFirst = false) },
                    onSelectCategory = { viewModel.selectInboxCategory(it) },
                    onSearchChange = { viewModel.setInboxChannelSearch(it) },
                    onSelectChannel = { viewModel.openInboxChannel(it) },
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                ChannelInboxChatPane(
                    state = state,
                    showBackButton = true,
                    onBack = { viewModel.clearInboxSelectedChannel() },
                    onRefreshChat = {
                        viewModel.loadInboxMessages(resetLimit = false)
                        if (state.statsOpen) viewModel.loadInboxChannelStats(forceFresh = true)
                    },
                    onToggleStats = { viewModel.toggleInboxStats() },
                    onSelectStatsDays = { viewModel.setInboxStatsDays(it) },
                    onRefreshStats = { viewModel.loadInboxChannelStats(forceFresh = true) },
                    onMessageSearchChange = { viewModel.setInboxMessageSearch(it) },
                    onSelectDate = { viewModel.selectInboxDateFilter(it) },
                    onLoadMore = { viewModel.loadMoreInboxMessages() },
                    onPreviewSignal = { sigId, raw ->
                        viewModel.openInboxPreview(sigId, rawRow = raw)
                    },
                    onQuickFix = { sigId ->
                        quickFixSignalId = sigId
                        viewModel.hydrateSignalDetail(sigId)
                    },
                    onJumpToSignals = { sigId ->
                        val sel = state.selectedChannel
                        onJumpToSignal(sigId, sel?.channel.orEmpty(), sel?.category.orEmpty())
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        // Modal Preview Sheet/Dialog on Phones & Portrait Tablets (< 1040dp)
        if (!isThreePaneLayout && state.previewSignalId != null) {
            Dialog(
                onDismissRequest = { viewModel.closeInboxPreview() },
                properties = DialogProperties(usePlatformDefaultWidth = false)
            ) {
                Surface(
                    color = NavyCanvas,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, NavyBorderActive),
                    modifier = Modifier
                        .fillMaxWidth(0.96f)
                        .fillMaxHeight(0.9f)
                ) {
                    InboxSignalPreviewPane(
                        state = state,
                        hydratedDetails = hydratedDetails,
                        charts = charts,
                        signalExpiries = signalExpiries,
                        defaultOilFeed = defaultOilFeed,
                        onClose = { viewModel.closeInboxPreview() },
                        onJumpToSignals = { sigId ->
                            val ch = state.previewSignal?.row?.channel ?: state.selectedChannel?.channel.orEmpty()
                            val cat = state.previewSignal?.row?.category ?: state.selectedChannel?.category.orEmpty()
                            viewModel.closeInboxPreview()
                            onJumpToSignal(sigId, ch, cat)
                        },
                        onOpenLinkedSignal = { linkedId -> viewModel.openInboxPreview(linkedId) },
                        onVerifyNow = { sid -> viewModel.openInboxPreview(sid, forceVerify = true) },
                        onReparse = { sid -> viewModel.reparseSingleSignal(sid) },
                        onEdit = { sid ->
                            quickFixSignalId = sid
                            viewModel.hydrateSignalDetail(sid)
                        },
                        onDelete = { sid -> viewModel.deleteSignal(sid) },
                        onSelectExpiry = { sid, opt -> viewModel.selectSignalExpiry(sid, opt) },
                        onSelectOilFeed = { sid, feedId -> viewModel.selectSignalOilFeed(sid, feedId) },
                        onSetDefaultOilFeed = { feedId -> viewModel.setDefaultOilFeed(feedId) },
                        onOpenFullscreen = { sid -> fullscreenSignalId = sid },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    }

    // Quick Fix / AI Learn Bottom Sheet triggered from Inbox message or Preview Card
    quickFixSignalId?.let { qfId ->
        val targetSig = hydratedDetails[qfId] ?: state.previewSignal?.takeIf { it.row.id == qfId }
        if (targetSig != null) {
            NeedsReviewQuickFixSheet(
                queue = listOf(targetSig),
                isQueueMode = false,
                isBusy = isBusy,
                aiState = quickFixAiState,
                defaultAiProvider = quickFixAiAvailability.defaultProvider,
                onDismiss = { quickFixSignalId = null },
                onReparse = { viewModel.reparseSingleSignal(it) },
                onAnalyzeWithAi = { msg, cat, ch, prov -> viewModel.analyzeFormatWithAi(msg, cat, ch, prov) },
                onClearAiState = { viewModel.clearFormatAiState() },
                onSave = { id, payload, verify, learnReq ->
                    viewModel.saveManualSignalEdit(id, payload, verifyImmediately = verify, learnFormat = learnReq)
                }
            )
        }
    }

    // Fullscreen Interactive OHLC Chart Modal
    fullscreenSignalId?.let { fId ->
        val fSig = hydratedDetails[fId] ?: state.previewSignal?.takeIf { it.row.id == fId }
        val fChart = charts[fId]
        if (fSig != null && fChart != null) {
            FullscreenOhlcDialog(
                signal = fSig,
                chartData = fChart,
                onDismiss = { fullscreenSignalId = null }
            )
        }
    }
}

@Composable
private fun ChannelInboxListPane(
    state: ChannelInboxUiState,
    onRefresh: () -> Unit,
    onSelectCategory: (String) -> Unit,
    onSearchChange: (String) -> Unit,
    onSelectChannel: (InboxChannelItem) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .background(NavyCard)
            .testTag("inbox_channel_list_pane")
    ) {
        // Header + Chat Count + Refresh
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Channel Inbox",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = TextPrimary
                )
                Text(
                    text = "${state.filteredChannels.size} chat${if (state.filteredChannels.size == 1) "" else "s"}",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                    color = TextSecondary
                )
            }
            IconButton(
                onClick = onRefresh,
                modifier = Modifier.size(38.dp).testTag("inbox_refresh_channels")
            ) {
                Icon(Icons.Default.Refresh, contentDescription = "Refresh inbox channels", tint = TextSecondary)
            }
        }

        // Category Filter Chips
        val totalAll = state.categoryCounts.sumOf { it.second }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilterChip(
                selected = state.selectedCategory.isBlank(),
                onClick = { onSelectCategory("") },
                label = { Text("All ($totalAll)") },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = EmeraldContainer,
                    selectedLabelColor = EmeraldAccent
                ),
                modifier = Modifier.testTag("inbox_cat_all")
            )
            state.categoryCounts.forEach { (cat, count) ->
                if (count > 0 || state.selectedCategory == cat) {
                    FilterChip(
                        selected = state.selectedCategory == cat,
                        onClick = { onSelectCategory(cat) },
                        label = { Text("$cat ($count)") },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = EmeraldContainer,
                            selectedLabelColor = EmeraldAccent
                        ),
                        modifier = Modifier.testTag("inbox_cat_${cat.lowercase(Locale.US).replace(" ", "_")}")
                    )
                }
            }
        }

        // Channel Search Input
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp)
                .height(38.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(NavyWell)
                .border(1.dp, NavyBorder, RoundedCornerShape(10.dp))
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(Icons.Default.Search, contentDescription = "Search channels", tint = TextMuted, modifier = Modifier.size(16.dp))
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (state.channelSearch.isEmpty()) {
                    Text("Search channels...", style = MaterialTheme.typography.bodySmall, color = TextMuted)
                }
                BasicTextField(
                    value = state.channelSearch,
                    onValueChange = onSearchChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall.copy(color = TextPrimary),
                    cursorBrush = SolidColor(EmeraldAccent),
                    modifier = Modifier.fillMaxWidth().testTag("inbox_channel_search")
                )
            }
            if (state.channelSearch.isNotEmpty()) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Clear search",
                    tint = TextSecondary,
                    modifier = Modifier.size(16.dp).clickable { onSearchChange("") }
                )
            }
        }

        if (state.isLoadingChannels && state.filteredChannels.isEmpty()) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(2.dp), color = SignalBlue)
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Loading channels...", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
        } else if (state.filteredChannels.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(Icons.Default.Forum, contentDescription = null, tint = TextMuted, modifier = Modifier.size(32.dp))
                    Text("No channels match this filter.", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(vertical = 4.dp)
            ) {
                itemsIndexed(
                    items = state.filteredChannels,
                    key = { _, ch -> "${ch.category}::${ch.channel}" }
                ) { _, ch ->
                    val isSelected = state.selectedChannel?.channel == ch.channel &&
                        state.selectedChannel.category == ch.category
                    InboxChannelRowCard(
                        item = ch,
                        isSelected = isSelected,
                        onClick = { onSelectChannel(ch) }
                    )
                    HorizontalDivider(color = NavyBorder.copy(alpha = 0.45f))
                }
            }
        }
    }
}

@Composable
private fun InboxChannelRowCard(
    item: InboxChannelItem,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val bg = if (isSelected) SignalBlueContainer.copy(alpha = 0.5f) else Color.Transparent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("inbox_ch_${item.channel}"),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(42.dp)
                .clip(CircleShape)
                .background(inboxAvatarColor(item.channel)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = inboxChannelInitials(item.channel),
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                color = Color.White
            )
        }

        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = item.channel,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = if (isSelected) Color.White else TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 6.dp)
                )
                Text(
                    text = formatShortTimestamp(item.lastTime),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontSize = 10.sp),
                    color = TextMuted
                )
            }
            Text(
                text = item.lastMessage.replace(Regex("\\s+"), " ").trim().ifEmpty { "(empty message)" },
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MicroBadge(item.category, NavyCardElevated, TextSecondary)
                MicroBadge("${item.totalMessages} msgs", NavyWell, TextSecondary)
                item.winRate?.let { wr ->
                    val (bgWr, fgWr) = if (wr >= 50.0) EmeraldContainer to EmeraldAccent else CoralContainer to CoralRed
                    MicroBadge("${DefaultRulesEngine.roundValue(wr, 0).toInt()}% W", bgWr, fgWr)
                }
                if (item.needsReviewCount > 0) {
                    MicroBadge("${item.needsReviewCount} review", AmberContainer, AmberWarn)
                }
            }
        }
    }
}

@Composable
private fun ChannelInboxChatPane(
    state: ChannelInboxUiState,
    showBackButton: Boolean,
    onBack: () -> Unit,
    onRefreshChat: () -> Unit,
    onToggleStats: () -> Unit,
    onSelectStatsDays: (Int) -> Unit,
    onRefreshStats: () -> Unit,
    onMessageSearchChange: (String) -> Unit,
    onSelectDate: (String) -> Unit,
    onLoadMore: () -> Unit,
    onPreviewSignal: (Long, NotificationJoinedRow) -> Unit,
    onQuickFix: (Long) -> Unit,
    onJumpToSignals: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val sel = state.selectedChannel
    if (sel == null) {
        Box(
            modifier = modifier.background(NavyCanvas).padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Default.Forum, contentDescription = null, tint = SignalBlue, modifier = Modifier.size(40.dp))
                Text(
                    text = "Telegram-Style Channel Inbox",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = TextPrimary
                )
                Text(
                    text = "Pick any category and channel to inspect raw messages, parsed summaries, daily win/loss heatmaps, and signal charts.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    textAlign = TextAlign.Center
                )
            }
        }
        return
    }

    var searchExpanded by remember(sel.channel, sel.category) { mutableStateOf(false) }

    Column(
        modifier = modifier
            .background(NavyCanvas)
            .testTag("inbox_chat_pane")
    ) {
        // Chat Header
        Surface(color = NavyCard, tonalElevation = 2.dp) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (showBackButton) {
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier.size(36.dp).testTag("inbox_mobile_back")
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to channels", tint = TextPrimary)
                        }
                    }
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(inboxAvatarColor(sel.channel)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = inboxChannelInitials(sel.channel),
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                            color = Color.White
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = sel.channel,
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                            color = TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val history = state.history
                        val total = history?.totalCount ?: sel.totalMessages
                        val parsed = history?.parsedCount ?: sel.parsedCount
                        val rev = history?.needsReviewCount ?: sel.needsReviewCount
                        val revStr = if (rev > 0) " • Review $rev" else ""
                        Text(
                            text = "${sel.category} • Total $total • Parsed $parsed$revStr",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    // Stats Shortcut Pill
                    val winVal = state.channelStats?.winRate ?: sel.winRate
                    val validVal = state.channelStats?.validSignals ?: state.history?.parsedCount ?: sel.parsedCount
                    Surface(
                        onClick = onToggleStats,
                        color = if (state.statsOpen) SignalBlueContainer else NavyCardElevated,
                        shape = RoundedCornerShape(999.dp),
                        border = BorderStroke(1.dp, if (state.statsOpen) SignalBlue else NavyBorderActive),
                        modifier = Modifier.testTag("inbox_stats_button")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Default.Analytics, contentDescription = "Channel stats", tint = SignalBlue, modifier = Modifier.size(14.dp))
                            val wrTxt = winVal?.let { "${DefaultRulesEngine.roundValue(it, 0).toInt()}%W" } ?: "Stats"
                            val wrColor = when {
                                winVal == null -> TextPrimary
                                winVal >= 50.0 -> EmeraldAccent
                                else -> CoralRed
                            }
                            Text(
                                text = "$wrTxt • $validVal",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                                color = wrColor
                            )
                        }
                    }

                    IconButton(
                        onClick = { searchExpanded = !searchExpanded },
                        modifier = Modifier.size(34.dp).testTag("inbox_toggle_search")
                    ) {
                        Icon(
                            imageVector = if (searchExpanded || state.messageSearch.isNotEmpty()) Icons.Default.Close else Icons.Default.Search,
                            contentDescription = "Search messages",
                            tint = if (searchExpanded || state.messageSearch.isNotEmpty()) SignalBlue else TextSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    IconButton(
                        onClick = onRefreshChat,
                        modifier = Modifier.size(34.dp).testTag("inbox_chat_refresh")
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh chat", tint = TextSecondary, modifier = Modifier.size(18.dp))
                    }
                }

                // Inline Search Bar inside Chat
                AnimatedVisibility(visible = searchExpanded || state.messageSearch.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 12.dp, bottom = 8.dp)
                            .height(36.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(NavyWell)
                            .border(1.dp, NavyBorder, RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(Icons.Default.Search, contentDescription = null, tint = TextMuted, modifier = Modifier.size(15.dp))
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (state.messageSearch.isEmpty()) {
                                Text("Search message text or symbol...", style = MaterialTheme.typography.bodySmall, color = TextMuted)
                            }
                            BasicTextField(
                                value = state.messageSearch,
                                onValueChange = onMessageSearchChange,
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodySmall.copy(color = TextPrimary),
                                cursorBrush = SolidColor(EmeraldAccent),
                                modifier = Modifier.fillMaxWidth().testTag("inbox_message_search")
                            )
                        }
                        if (state.messageSearch.isNotEmpty()) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Clear message search",
                                tint = TextSecondary,
                                modifier = Modifier.size(15.dp).clickable { onMessageSearchChange("") }
                            )
                        }
                    }
                }

                // Selected Day Filter Strip
                if (state.selectedDate.isNotBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(NavyWell)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Filtered to day:", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                        Surface(
                            onClick = { onSelectDate("") },
                            color = SignalBlueContainer,
                            shape = RoundedCornerShape(999.dp),
                            border = BorderStroke(1.dp, SignalBlue),
                            modifier = Modifier.testTag("inbox_clear_date_filter")
                        ) {
                            Text(
                                text = "Showing ${state.selectedDate} ×",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                                color = SignalBlue,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                            )
                        }
                    }
                }

                // Expandable Channel Stats & GitHub Heatmap Popover
                AnimatedVisibility(
                    visible = state.statsOpen,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    ChannelInboxStatsPanel(
                        stats = state.channelStats,
                        loading = state.statsLoading,
                        selectedDays = state.statsDays,
                        selectedDate = state.selectedDate,
                        onSelectDays = onSelectStatsDays,
                        onRefreshStats = onRefreshStats,
                        onClose = onToggleStats,
                        onSelectDate = onSelectDate
                    )
                }

                if (state.isLoadingMessages) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(2.dp), color = SignalBlue)
                } else {
                    HorizontalDivider(color = NavyBorder)
                }
            }
        }

        // Chronological Messages Stream
        val msgs = state.history?.messages.orEmpty()
        if (!state.isLoadingMessages && msgs.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                val emptyText = when {
                    state.selectedDate.isNotBlank() -> "No messages recorded on ${state.selectedDate}."
                    state.messageSearch.isNotBlank() -> "No messages match '${state.messageSearch}' in this channel."
                    else -> "No messages recorded for this channel yet."
                }
                Text(emptyText, style = MaterialTheme.typography.bodySmall, color = TextSecondary, textAlign = TextAlign.Center)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (state.history?.hasMore == true && state.limit < 1000) {
                    item(key = "inbox_load_more") {
                        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            OutlinedButton(
                                onClick = onLoadMore,
                                modifier = Modifier.testTag("inbox_load_more_btn")
                            ) {
                                Text("Load older messages (${msgs.size} of ${state.history.totalCount})")
                            }
                        }
                    }
                }

                itemsIndexed(
                    items = msgs,
                    key = { _, m -> m.id }
                ) { idx, m ->
                    val ts = m.notificationTime ?: m.receivedAt
                    val dayLbl = formatInboxDayDivider(ts)
                    val prevDayLbl = if (idx > 0) {
                        formatInboxDayDivider(msgs[idx - 1].notificationTime ?: msgs[idx - 1].receivedAt)
                    } else null

                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (dayLbl != prevDayLbl) {
                            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                Surface(
                                    color = NavyCardElevated,
                                    shape = RoundedCornerShape(999.dp),
                                    border = BorderStroke(1.dp, NavyBorder)
                                ) {
                                    Text(
                                        text = dayLbl,
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = TextSecondary,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                                    )
                                }
                            }
                        }

                        InboxMessageBubbleCard(
                            msg = m,
                            isActivePreview = m.signalId != null && state.previewSignalId == m.signalId,
                            onPreview = { m.signalId?.let { onPreviewSignal(it, m) } },
                            onQuickFix = { m.signalId?.let { onQuickFix(it) } },
                            onJumpToSignal = { m.signalId?.let { onJumpToSignals(it) } }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChannelInboxStatsPanel(
    stats: InboxChannelStats?,
    loading: Boolean,
    selectedDays: Int,
    selectedDate: String,
    onSelectDays: (Int) -> Unit,
    onRefreshStats: () -> Unit,
    onClose: () -> Unit,
    onSelectDate: (String) -> Unit
) {
    var inspectedDay by remember(stats?.channel, stats?.days) {
        mutableStateOf<InboxDailyHeatmapBucket?>(null)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(NavyWell)
            .border(1.dp, NavyBorderActive.copy(alpha = 0.7f))
            .padding(12.dp)
            .testTag("inbox_stats_panel"),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${stats?.channel ?: "Channel"} Performance",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "Last ${stats?.days ?: selectedDays} days (IST)",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onRefreshStats, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                    Text("Refresh", style = MaterialTheme.typography.labelSmall)
                }
                IconButton(onClick = onClose, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "Close stats", tint = TextSecondary, modifier = Modifier.size(16.dp))
                }
            }
        }

        if (loading && stats == null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = SignalBlue)
                Text("Computing channel stats & daily heatmap...", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
            return@Column
        }
        if (stats == null) {
            Text("Channel statistics unavailable.", style = MaterialTheme.typography.bodySmall, color = CoralRed)
            return@Column
        }

        // KPI Tiles Row (Horizontally scrollable crisp cards)
        val pnlStr = buildList {
            if (stats.netPnlInr != 0.0) add(formatPnl(stats.netPnlInr, "INR"))
            if (stats.netPnlUsd != 0.0) add(formatPnl(stats.netPnlUsd, "USD"))
        }.ifEmpty { listOf("₹0") }.joinToString(" • ")

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            InboxStatTile(
                label = "Win Rate",
                value = "${DefaultRulesEngine.roundValue(stats.winRate, 1)}%",
                sub = "${stats.winsCount}W / ${stats.lossesCount}L / ${stats.breakevenCount}BE",
                valueColor = if (stats.winRate >= 50.0) EmeraldAccent else if (stats.resolvedCount > 0) CoralRed else TextSecondary
            )
            InboxStatTile(
                label = "Valid / Msgs",
                value = "${stats.validSignals} / ${stats.totalMessages}",
                sub = "Review ${stats.needsReviewCount} • Teaser ${stats.teaserLinkedCount}",
                valueColor = TextPrimary
            )
            InboxStatTile(
                label = "Entry Execution",
                value = "${stats.entryHitCount} hit",
                sub = "Not Hit ${stats.entryNotHitCount} (${stats.pendingCount} pend / ${stats.missedExpiredCount} miss)",
                valueColor = SignalBlue
            )
            InboxStatTile(
                label = "Targets vs SL",
                value = "TP1 ${stats.tp1Hits} • TP2 ${stats.tp2Hits} • TP3 ${stats.tp3Hits}",
                sub = "SL ${stats.slHits} • Active ${stats.activeCount}",
                valueColor = EmeraldAccent
            )
            InboxStatTile(
                label = "Net P&L",
                value = pnlStr,
                sub = "${stats.duplicatesCount} dups • ${stats.unparsedCount} unparsed",
                valueColor = if (stats.netPnlInr + stats.netPnlUsd >= 0.0) EmeraldAccent else CoralRed
            )
        }

        // GitHub-Style Day-Wise Win / Loss Heatmap
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(NavyCard)
                .border(1.dp, NavyBorder, RoundedCornerShape(10.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Day-Wise Win / Loss Heatmap",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                    color = TextPrimary
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf(30, 60, 90).forEach { d ->
                        val active = selectedDays == d
                        Surface(
                            onClick = { onSelectDays(d) },
                            color = if (active) SignalBlueContainer else NavyWell,
                            shape = RoundedCornerShape(6.dp),
                            border = BorderStroke(1.dp, if (active) SignalBlue else NavyBorder)
                        ) {
                            Text(
                                text = "${d}d",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontSize = 10.sp),
                                color = if (active) SignalBlue else TextSecondary,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
            }

            // 7-row week columns grid
            val weeks = stats.dailyHeatmap.chunked(7)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                weeks.forEach { weekDays ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        weekDays.forEach { day ->
                            val (cellFill, cellBorder) = heatmapBucketColors(day.bucket)
                            val isSelDate = selectedDate == day.date
                            val isInspected = inspectedDay?.date == day.date
                            Box(
                                modifier = Modifier
                                    .size(13.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(cellFill)
                                    .border(
                                        width = if (isSelDate || isInspected) 1.5.dp else 1.dp,
                                        color = when {
                                            isSelDate -> SignalBlue
                                            isInspected -> Color.White
                                            else -> cellBorder
                                        },
                                        shape = RoundedCornerShape(3.dp)
                                    )
                                    .clickable {
                                        inspectedDay = day
                                    }
                                    .testTag("inbox_hm_day_${day.date}")
                            )
                        }
                    }
                }
            }

            // Selected / Inspected Day Tooltip Card
            inspectedDay?.let { d ->
                val dayPnl = buildList {
                    if (d.netPnlInr != 0.0) add(formatPnl(d.netPnlInr, "INR"))
                    if (d.netPnlUsd != 0.0) add(formatPnl(d.netPnlUsd, "USD"))
                }.ifEmpty { listOf("₹0") }.joinToString(" • ")
                val wrText = d.winRate?.let { "${DefaultRulesEngine.roundValue(it, 1)}% Win" } ?: "No resolved trades"
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(NavyWell)
                        .border(1.dp, NavyBorderActive, RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "${d.date} • ${d.wins}W / ${d.losses}L${if (d.breakeven > 0) " / ${d.breakeven}BE" else ""} • $wrText",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                            color = when {
                                d.wins > d.losses -> EmeraldAccent
                                d.losses > d.wins -> CoralRed
                                else -> AmberWarn
                            }
                        )
                        Text(
                            text = "Net: $dayPnl • Valid ${d.validSignals} • Entry Not Hit ${d.entryNotHit}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontSize = 10.sp),
                            color = TextSecondary
                        )
                    }
                    FilledTonalButton(
                        onClick = { onSelectDate(d.date) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 32.dp)
                    ) {
                        Text(
                            text = if (selectedDate == d.date) "Show All" else "Filter Day",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }

            // Legend Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val rangeLbl = if (stats.dailyHeatmap.isNotEmpty()) {
                    "${stats.dailyHeatmap.first().date} → ${stats.dailyHeatmap.last().date}"
                } else ""
                Text(rangeLbl, style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp), color = TextMuted)
                Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Loss", style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp), color = TextMuted)
                    listOf("loss_heavy", "loss_light", "mixed", "empty", "win_light", "win_heavy").forEach { b ->
                        val (f, bd) = heatmapBucketColors(b)
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(f)
                                .border(0.75.dp, bd, RoundedCornerShape(2.dp))
                        )
                    }
                    Text("Win", style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp), color = TextMuted)
                }
            }
        }
    }
}

private fun heatmapBucketColors(bucket: String): Pair<Color, Color> = when (bucket) {
    "loss_heavy" -> Color(0xFFA62639) to Color(0xFFFF7285)
    "loss_light" -> Color(0xFF5C1922) to Color(0xFFA62639)
    "mixed" -> Color(0xFF664D2B) to Color(0xFFFFBB66)
    "win_light" -> Color(0xFF1B4D3E) to Color(0xFF2E856E)
    "win_heavy" -> Color(0xFF2E856E) to Color(0xFF62D6A5)
    else -> Color(0xFF141C31) to Color(0xFF263554)
}

@Composable
private fun InboxStatTile(
    label: String,
    value: String,
    sub: String,
    valueColor: Color
) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(NavyCard)
            .border(1.dp, NavyBorder, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp), color = TextMuted)
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
            color = valueColor
        )
        Text(sub, style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp), color = TextSecondary)
    }
}

@Composable
private fun InboxMessageBubbleCard(
    msg: NotificationJoinedRow,
    isActivePreview: Boolean,
    onPreview: () -> Unit,
    onQuickFix: () -> Unit,
    onJumpToSignal: () -> Unit
) {
    val clipboardManager = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var copied by remember(msg.id) { mutableStateOf(false) }

    val pStatus = msg.parsingStatus ?: "unparsed"
    val isReview = pStatus == "needs_review" || msg.manualReviewStatus == "required"
    val isParsed = pStatus == "parsed" || pStatus == "manually_corrected"
    val ts = msg.notificationTime ?: msg.receivedAt

    val summaryBg = when {
        isReview -> AmberContainer.copy(alpha = 0.25f)
        isParsed -> EmeraldContainer.copy(alpha = 0.22f)
        else -> NavyWell
    }
    val summaryBorder = when {
        isReview -> AmberWarn.copy(alpha = 0.5f)
        isParsed -> EmeraldAccent.copy(alpha = 0.4f)
        else -> NavyBorder
    }

    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (isActivePreview) NavyCardElevated else NavyCard
        ),
        border = BorderStroke(
            width = if (isActivePreview) 1.5.dp else 1.dp,
            color = if (isActivePreview) SignalBlue else NavyBorder
        ),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().testTag("inbox_msg_${msg.id}")
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(11.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Top Meta Row: #id, Clock time, Duplicate/Update badge, Copy button
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "#${msg.id}",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                        color = TextMuted
                    )
                    Text(
                        text = formatInboxClock(ts),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                        color = TextSecondary
                    )
                    if (msg.isDuplicate == 1) {
                        MicroBadge("Duplicate", NavyWell, TextSecondary)
                    } else if (msg.duplicateReason.orEmpty().startsWith("signal_update:")) {
                        MicroBadge("Update", SignalBlueContainer, SignalBlue)
                    }
                }
                Surface(
                    onClick = {
                        clipboardManager.setText(AnnotatedString(msg.message.orEmpty()))
                        copied = true
                        scope.launch {
                            delay(1500)
                            copied = false
                        }
                    },
                    color = if (copied) EmeraldContainer else NavyWell,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, if (copied) EmeraldAccent else NavyBorder)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = "Copy raw text",
                            tint = if (copied) EmeraldAccent else TextSecondary,
                            modifier = Modifier.size(12.dp)
                        )
                        Text(
                            text = if (copied) "Copied ✓" else "Copy",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = if (copied) EmeraldAccent else TextSecondary
                        )
                    }
                }
            }

            // Verbatim Raw Message Text
            Text(
                text = msg.message.orEmpty(),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
                color = TextPrimary
            )

            // Embedded Parsed Summary Box + Preview / Quick Fix / #SignalId actions
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(summaryBg)
                    .border(1.dp, summaryBorder, RoundedCornerShape(10.dp))
                    .padding(9.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Parsed Summary",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = TextSecondary
                    )
                    MicroBadge(
                        text = pStatus,
                        bg = if (isParsed) EmeraldContainer else AmberContainer,
                        fg = if (isParsed) EmeraldAccent else AmberWarn
                    )
                    msg.verificationStatus?.takeIf { it.isNotBlank() }?.let { v ->
                        val (vBg, vFg) = when (v) {
                            "target_hit" -> EmeraldContainer to EmeraldAccent
                            "stop_loss_hit" -> CoralContainer to CoralRed
                            "pending", "scheduled", "awaiting_market_data" -> AmberContainer to AmberWarn
                            else -> SignalBlueContainer to SignalBlue
                        }
                        MicroBadge(v, vBg, vFg)
                    }
                }

                Text(
                    text = formatInboxParsedSummary(msg),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                    color = TextPrimary
                )

                if (msg.signalId != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            onClick = onPreview,
                            color = if (isActivePreview) SignalBlue else SignalBlueContainer,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, SignalBlue),
                            modifier = Modifier.testTag("inbox_preview_btn_${msg.signalId}")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Preview,
                                    contentDescription = "Preview signal",
                                    tint = if (isActivePreview) NavyCanvas else SignalBlue,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = if (isActivePreview) "Previewing" else "Preview & Chart",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                    color = if (isActivePreview) NavyCanvas else SignalBlue
                                )
                            }
                        }

                        Surface(
                            onClick = onQuickFix,
                            color = AmberContainer.copy(alpha = 0.7f),
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, AmberWarn.copy(alpha = 0.7f)),
                            modifier = Modifier.testTag("inbox_quick_fix_${msg.signalId}")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Edit,
                                    contentDescription = "Quick Fix",
                                    tint = AmberWarn,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = "Quick Fix",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                    color = AmberWarn
                                )
                            }
                        }

                        Surface(
                            onClick = onJumpToSignal,
                            color = NavyCardElevated,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, NavyBorderActive),
                            modifier = Modifier.testTag("inbox_jump_sig_${msg.signalId}")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "#${msg.signalId}",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                    color = TextPrimary
                                )
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                    contentDescription = "Open in Signals",
                                    tint = TextSecondary,
                                    modifier = Modifier.size(12.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InboxSignalPreviewPane(
    state: ChannelInboxUiState,
    hydratedDetails: Map<Long, EnrichedSignal>,
    charts: Map<Long, SignalChartData>,
    signalExpiries: Map<Long, List<ContractExpiryOption>>,
    defaultOilFeed: String,
    onClose: () -> Unit,
    onJumpToSignals: (Long) -> Unit,
    onOpenLinkedSignal: (Long) -> Unit,
    onVerifyNow: (Long) -> Unit,
    onReparse: (Long) -> Unit,
    onEdit: (Long) -> Unit,
    onDelete: (Long) -> Unit,
    onSelectExpiry: (Long, ContractExpiryOption) -> Unit,
    onSelectOilFeed: (Long, String) -> Unit,
    onSetDefaultOilFeed: (String) -> Unit,
    onOpenFullscreen: (Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val sigId = state.previewSignalId ?: return
    val sig = hydratedDetails[sigId] ?: state.previewSignal?.takeIf { it.row.id == sigId }
    val r = sig?.row

    Column(
        modifier = modifier
            .background(NavyCanvas)
            .testTag("inbox_preview_pane")
    ) {
        // Sticky Preview Header
        Surface(color = NavyCard, tonalElevation = 2.dp) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val titleSym = r?.symbol ?: state.previewRawRow?.symbol ?: "Signal #$sigId"
                            val optMeta = listOfNotNull(
                                (r?.strikePrice ?: state.previewRawRow?.strikePrice)?.let { DefaultRulesEngine.formatG(it) },
                                r?.optionType ?: state.previewRawRow?.optionType
                            ).joinToString(" ").let { if (it.isNotEmpty()) " $it" else "" }
                            Text(
                                text = "$titleSym$optMeta",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                color = TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            DirectionPill(r?.direction ?: state.previewRawRow?.direction)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            sig?.dteLabel?.let { dte ->
                                val (bg, fg) = when {
                                    sig.isExpiredContract -> CoralContainer to CoralRed
                                    sig.isExpiryDay || (sig.dteDays ?: 99L) <= 1L -> AmberContainer to AmberWarn
                                    else -> SignalBlueContainer to SignalBlue
                                }
                                MicroBadge(dte, bg, fg)
                            }
                            Text(
                                text = "Signal #$sigId",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                color = TextSecondary
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(
                            onClick = { onJumpToSignals(sigId) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.heightIn(min = 34.dp).testTag("inbox_preview_jump_btn")
                        ) {
                            Text("Signals →", style = MaterialTheme.typography.labelSmall)
                        }
                        IconButton(
                            onClick = onClose,
                            modifier = Modifier.size(34.dp).testTag("inbox_preview_close_btn")
                        ) {
                            Icon(Icons.Default.Close, contentDescription = "Close preview", tint = TextSecondary, modifier = Modifier.size(18.dp))
                        }
                    }
                }
                HorizontalDivider(color = NavyBorder)
            }
        }

        // Preview Body
        when {
            state.isLoadingPreview && sig == null -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(color = SignalBlue)
                        Text("Loading signal card & 1m chart...", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    }
                }
            }
            state.previewError != null && sig == null -> {
                Box(modifier = Modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.Center) {
                    Text(state.previewError, style = MaterialTheme.typography.bodySmall, color = CoralRed)
                }
            }
            sig != null && r != null -> {
                val isTeaser = r.parsingStatus == "teaser_linked" ||
                    (r.entryMode == "teaser_waiting" && r.entryPrice == null && r.stopLoss == null && sig.targets.isEmpty())
                val linkedId = parseTeaserLinkedSignalId(r.duplicateReason ?: state.previewRawRow?.duplicateReason)

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (isTeaser) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(AmberContainer.copy(alpha = 0.35f))
                                .border(1.dp, AmberWarn.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "No entry / SL / TP yet",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                color = AmberWarn
                            )
                            Text(
                                text = if (linkedId != null) {
                                    "This teaser was linked into Signal #$linkedId."
                                } else {
                                    "Awaiting follow-up setup details from this channel."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                            if (linkedId != null) {
                                Button(onClick = { onOpenLinkedSignal(linkedId) }) {
                                    Text("Open Linked Signal #$linkedId")
                                }
                            }
                        }
                    }

                    SignalAccordionCard(
                        sig = sig,
                        isSelected = false,
                        showSelectionCheckbox = false,
                        isExpanded = !isTeaser,
                        chartData = charts[sigId],
                        expiryOptions = signalExpiries[sigId].orEmpty(),
                        onSelectExpiry = { opt -> onSelectExpiry(sigId, opt) },
                        defaultOilFeed = defaultOilFeed,
                        onSelectOilFeed = { feedId -> onSelectOilFeed(sigId, feedId) },
                        onSetDefaultOilFeed = { feedId -> onSetDefaultOilFeed(feedId) },
                        onToggleSelect = {},
                        onToggleExpand = {},
                        onVerifyNow = { onVerifyNow(sigId) },
                        onReparse = { onReparse(sigId) },
                        onEdit = { onEdit(sigId) },
                        onDelete = { onDelete(sigId) },
                        onOpenFullscreen = { onOpenFullscreen(sigId) }
                    )
                }
            }
        }
    }
}
