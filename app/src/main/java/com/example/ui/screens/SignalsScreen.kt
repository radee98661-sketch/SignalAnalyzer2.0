package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.repository.EnrichedSignal
import com.example.data.repository.SignalChartData
import com.example.domain.model.ContractExpiryOption
import com.example.domain.model.FilteredPnlSummary
import com.example.domain.parser.DefaultRulesEngine
import com.example.ui.components.ApiHealthAlertBanner
import com.example.ui.components.DirectionPill
import com.example.ui.components.FullscreenOhlcDialog
import com.example.ui.components.LevelPnlStrip
import com.example.ui.components.MicroBadge
import com.example.ui.components.MonitoringPhasePill
import com.example.ui.components.NeedsReviewQuickFixSheet
import com.example.ui.components.OhlcChartCanvas
import com.example.ui.components.SignalLadderRail
import com.example.ui.components.SignalsFilterSheet
import com.example.ui.components.StatusPill
import com.example.ui.components.VerificationStatusPill
import com.example.ui.components.formatFullTimestamp
import com.example.ui.components.formatPnl
import com.example.ui.components.formatShortTimestamp
import com.example.ui.components.isEditedSignal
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
import com.example.ui.viewmodel.MainViewModel
import com.example.ui.viewmodel.SignalFilterState

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SignalsScreen(
    viewModel: MainViewModel,
    onNavigateToMarkets: () -> Unit = {}
) {
    val signals by viewModel.signals.collectAsStateWithLifecycle()
    val signalsTotalCount by viewModel.signalsTotalCount.collectAsStateWithLifecycle()
    val hasMoreSignals by viewModel.hasMoreSignals.collectAsStateWithLifecycle()
    val isSignalsSyncing by viewModel.isSignalsSyncing.collectAsStateWithLifecycle()
    val isLoadingMoreSignals by viewModel.isLoadingMoreSignals.collectAsStateWithLifecycle()
    val appSettings by viewModel.settings.collectAsStateWithLifecycle()
    val defaultOilFeed = com.example.data.repository.VerificationService.normalizeOilFeedId(appSettings["default_oil_feed"])
    val hydratedDetails by viewModel.hydratedSignalDetails.collectAsStateWithLifecycle()
    val filter by viewModel.signalFilter.collectAsStateWithLifecycle()
    val categories by viewModel.categories.collectAsStateWithLifecycle()
    val channels by viewModel.channels.collectAsStateWithLifecycle()
    val channelGroups by viewModel.channelGroups.collectAsStateWithLifecycle()
    val pnlSummary by viewModel.filteredPnlSummary.collectAsStateWithLifecycle()
    val apiHealth by viewModel.apiHealth.collectAsStateWithLifecycle()
    val selectedIds by viewModel.selectedSignalIds.collectAsStateWithLifecycle()
    val charts by viewModel.charts.collectAsStateWithLifecycle()
    val signalExpiries by viewModel.signalExpiries.collectAsStateWithLifecycle()
    val isBusy by viewModel.isBusy.collectAsStateWithLifecycle()
    val batchProgress by viewModel.batchProgress.collectAsStateWithLifecycle()
    val focusedSignalId by viewModel.focusedSignalId.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()

    var expandedIds by remember { mutableStateOf(setOf<Long>()) }
    var showFilterSheet by remember { mutableStateOf(false) }
    var showReviewQueue by remember { mutableStateOf(false) }
    var singleEditSignalId by remember { mutableStateOf<Long?>(null) }
    var fullscreenSignalId by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(focusedSignalId, signals) {
        val targetId = focusedSignalId ?: return@LaunchedEffect
        val idx = signals.indexOfFirst { it.row.id == targetId }
        if (idx >= 0) {
            expandedIds = expandedIds + targetId
            viewModel.hydrateSignalDetail(targetId)
            viewModel.loadChart(targetId, forceVerify = false)
            // +1 offsets the sticky P&L ticker header item
            listState.animateScrollToItem(idx + 1)
            viewModel.clearFocusedSignalId()
        }
    }

    val needsReviewQueue by remember(signals) {
        derivedStateOf {
            signals.filter {
                it.row.parsingStatus == "needs_review" ||
                    it.row.manualReviewStatus == "required" ||
                    it.row.verificationStatus == "manual_review"
            }
        }
    }
    val manualMarketCount by remember(signals) {
        derivedStateOf { signals.count { it.monitoringPhase == "manual_required" } }
    }

    val activeFilterChips = remember(filter, channelGroups) {
        buildList<Pair<String, () -> Unit>> {
            if (filter.groupId != null) {
                val grpName = channelGroups.firstOrNull { it.id == filter.groupId }?.name ?: "#${filter.groupId}"
                add("Group: $grpName" to { viewModel.updateSignalFilter { it.copy(groupId = null) } })
            }
            if (filter.channel.isNotEmpty()) add("Ch: ${filter.channel}" to { viewModel.updateSignalFilter { it.copy(channel = "") } })
            if (filter.status.isNotEmpty()) {
                val statusLabel = when (filter.status) {
                    "manual_needed" -> "Manual Needed"
                    "missed_entry_hit" -> "Near Entry (TP/SL)"
                    "missed_entry_tp" -> "Near Entry → TP"
                    "missed_entry_sl" -> "Near Entry → SL"
                    "entry_not_hit" -> "No Entry (Closed)"
                    "needs_review" -> "Needs Review"
                    "manual_review" -> "Manual Review"
                    "scheduled" -> "Monitoring"
                    else -> filter.status
                }
                add("Status: $statusLabel" to { viewModel.updateSignalFilter { it.copy(status = "") } })
            }
            if (filter.tpFilter.isNotEmpty()) add("TP: ${filter.tpFilter}" to { viewModel.updateSignalFilter { it.copy(tpFilter = "") } })
            if (filter.datePreset != "all") {
                val dateLabel = when (filter.datePreset) {
                    "today" -> "Today (IST)"
                    "7d" -> "Last 7 Days"
                    "30d" -> "Last 30 Days"
                    else -> filter.datePreset
                }
                add("Date: $dateLabel" to { viewModel.updateSignalFilter { it.copy(datePreset = "all") } })
            }
            if (filter.notificationFilter != "primary") add("Msg: ${filter.notificationFilter}" to { viewModel.updateSignalFilter { it.copy(notificationFilter = "primary") } })
            if (filter.pnlBasis != "tp1") add("Basis: ${filter.pnlBasis.uppercase()}" to { viewModel.updateSignalFilter { it.copy(pnlBasis = "tp1") } })
            if (filter.executionMode != "standard") {
                val modeLabel = if (filter.executionMode == "breakeven_strict_manual") "Strict Manual BE" else "BE + Re-Entry"
                add("Mode: $modeLabel" to { viewModel.updateSignalFilter { it.copy(executionMode = "standard") } })
            }
        }
    }

    fun cyclePnlBasis() {
        val order = listOf("tp1", "tp2", "tp3", "highest_tp")
        val next = order[(order.indexOf(filter.pnlBasis) + 1) % order.size]
        viewModel.updateSignalFilter { it.copy(pnlBasis = next) }
    }

    fun resetAllFilters() {
        viewModel.updateSignalFilter { SignalFilterState() }
    }

    Column(modifier = Modifier.fillMaxSize().background(NavyCanvas)) {
        if (apiHealth.activeAlerts.isNotEmpty()) {
            ApiHealthAlertBanner(
                summary = apiHealth,
                onOpenDiagnostics = onNavigateToMarkets,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
            )
        }

        // Compact Terminal Top Bar (Category Strip + Search + Filter Trigger + Review Queue Pill)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(NavyCard)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Row 1: Single Category Pill Strip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(
                    selected = filter.category.isEmpty(),
                    onClick = { viewModel.updateSignalFilter { it.copy(category = "", channel = "") } },
                    label = { Text("All") },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = EmeraldContainer,
                        selectedLabelColor = EmeraldAccent
                    ),
                    modifier = Modifier.testTag("filter_cat_all")
                )
                categories.forEach { cat ->
                    FilterChip(
                        selected = filter.category == cat,
                        onClick = {
                            viewModel.updateSignalFilter {
                                it.copy(category = if (it.category == cat) "" else cat, channel = "")
                            }
                        },
                        label = { Text(cat) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = EmeraldContainer,
                            selectedLabelColor = EmeraldAccent
                        ),
                        modifier = Modifier.testTag("filter_cat_${cat.lowercase().replace(" ", "_")}")
                    )
                }
            }

            // Optional Row 1b: Channel Group Pill Strip
            if (channelGroups.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilterChip(
                        selected = filter.groupId == null,
                        onClick = { viewModel.updateSignalFilter { it.copy(groupId = null) } },
                        label = { Text("All Groups") },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = SignalBlueContainer,
                            selectedLabelColor = SignalBlue
                        ),
                        modifier = Modifier.testTag("filter_sig_group_all")
                    )
                    channelGroups.forEach { grp ->
                        FilterChip(
                            selected = filter.groupId == grp.id,
                            onClick = {
                                viewModel.updateSignalFilter {
                                    it.copy(groupId = if (it.groupId == grp.id) null else grp.id)
                                }
                            },
                            label = { Text("${grp.name} (${grp.memberCount})") },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = SignalBlueContainer,
                                selectedLabelColor = SignalBlue
                            ),
                            modifier = Modifier.testTag("filter_sig_group_${grp.id}")
                        )
                    }
                }
            }

            // Row 2: Compact Search + Filters(N) + Review(N) + Select/Refresh
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Search Box
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(NavyWell)
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = "Search signals",
                        tint = TextMuted,
                        modifier = Modifier.size(16.dp)
                    )
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (filter.searchQuery.isEmpty()) {
                            Text("Search symbol, channel...", style = MaterialTheme.typography.bodySmall, color = TextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        BasicTextField(
                            value = filter.searchQuery,
                            onValueChange = { q -> viewModel.updateSignalFilter { it.copy(searchQuery = q) } },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall.copy(color = TextPrimary),
                            cursorBrush = SolidColor(EmeraldAccent),
                            modifier = Modifier.fillMaxWidth().testTag("signals_search_input")
                        )
                    }
                    if (filter.searchQuery.isNotEmpty()) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Clear search",
                            tint = TextSecondary,
                            modifier = Modifier
                                .size(16.dp)
                                .clickable { viewModel.updateSignalFilter { it.copy(searchQuery = "") } }
                        )
                    }
                }

                // Filters(N) trigger button
                val filterCount = activeFilterChips.size
                Surface(
                    onClick = { showFilterSheet = true },
                    color = if (filterCount > 0) SignalBlueContainer else NavyCardElevated,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, if (filterCount > 0) SignalBlue else NavyBorder),
                    modifier = Modifier.height(40.dp).testTag("open_filters_sheet_btn")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.FilterList,
                            contentDescription = "Open filters",
                            tint = if (filterCount > 0) SignalBlue else TextPrimary,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = if (filterCount > 0) "Filters ($filterCount)" else "Filters",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                            color = if (filterCount > 0) SignalBlue else TextPrimary
                        )
                    }
                }

                // Quick Today (IST) Filter Pill
                val todayActive = filter.datePreset == "today"
                Surface(
                    onClick = {
                        viewModel.updateSignalFilter {
                            it.copy(datePreset = if (it.datePreset == "today") "all" else "today")
                        }
                    },
                    color = if (todayActive) EmeraldAccent else EmeraldContainer.copy(alpha = 0.45f),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, if (todayActive) EmeraldAccent else EmeraldAccent.copy(alpha = 0.55f)),
                    modifier = Modifier.height(40.dp).testTag("quick_filter_today_btn")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Today",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                            color = if (todayActive) NavyCanvas else EmeraldAccent
                        )
                    }
                }

                // Quick Manual-Needed Filter Pill (previous-day / manual market processing signals)
                if (manualMarketCount > 0 || filter.status == "manual_needed") {
                    val manualActive = filter.status == "manual_needed"
                    Surface(
                        onClick = {
                            viewModel.updateSignalFilter {
                                it.copy(status = if (it.status == "manual_needed") "" else "manual_needed")
                            }
                        },
                        color = if (manualActive) AmberWarn else AmberContainer,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, AmberWarn),
                        modifier = Modifier.height(40.dp).testTag("quick_filter_manual_needed_btn")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = if (manualMarketCount > 0) "Manual ($manualMarketCount)" else "Manual",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = if (manualActive) NavyCanvas else AmberWarn
                            )
                        }
                    }
                }

                // Needs-Review(N) Quick-Fix Pill
                if (needsReviewQueue.isNotEmpty()) {
                    Surface(
                        onClick = { showReviewQueue = true },
                        color = AmberContainer,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, AmberWarn),
                        modifier = Modifier.height(40.dp).testTag("open_needs_review_btn")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = "Open needs review queue",
                                tint = AmberWarn,
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                text = "${needsReviewQueue.size}",
                                style = MaterialTheme.typography.labelMedium.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                                color = AmberWarn
                            )
                        }
                    }
                }

                // Refresh button
                IconButton(
                    onClick = { viewModel.refreshSignals() },
                    modifier = Modifier.size(40.dp).testTag("signals_refresh")
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh signals", tint = TextSecondary)
                }
            }

            // Row 3: Dismissible Active Filter Micro-Chips (only shown if secondary filters are active)
            AnimatedVisibility(visible = activeFilterChips.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    activeFilterChips.forEach { (label, onClear) ->
                        Surface(
                            onClick = onClear,
                            color = SignalBlueContainer.copy(alpha = 0.65f),
                            shape = RoundedCornerShape(999.dp),
                            border = BorderStroke(1.dp, SignalBlue.copy(alpha = 0.5f))
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(label, style = MaterialTheme.typography.labelSmall, color = SignalBlue)
                                Icon(Icons.Default.Close, contentDescription = "Remove $label", tint = SignalBlue, modifier = Modifier.size(12.dp))
                            }
                        }
                    }
                    TextButton(
                        onClick = { resetAllFilters() },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.height(28.dp).testTag("signals_reset_filters_inline")
                    ) {
                        Text("Reset", style = MaterialTheme.typography.labelSmall, color = CoralRed)
                    }
                }
            }

            // Contextual Batch Action Bar (appears only when 1+ signals are selected)
            AnimatedVisibility(
                visible = selectedIds.isNotEmpty(),
                enter = fadeIn() + expandVertically(spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium)),
                exit = fadeOut() + shrinkVertically()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(NavyCardElevated)
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilledTonalButton(
                        onClick = { viewModel.selectAllFiltered() },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("signals_select_all")
                    ) {
                        Icon(Icons.Default.SelectAll, contentDescription = null, modifier = Modifier.size(15.dp))
                        Text(" All (${signals.size})", style = MaterialTheme.typography.labelSmall)
                    }
                    Button(
                        onClick = { viewModel.processSelectedSignals() },
                        enabled = !isBusy && !batchProgress.active,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("signals_process_selected")
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = "Process selected", modifier = Modifier.size(15.dp))
                        val procText = if (batchProgress.active && batchProgress.action == "process" && batchProgress.total > 0) {
                            " Processing ${batchProgress.completed}/${batchProgress.total}"
                        } else {
                            " Process (${selectedIds.size})"
                        }
                        Text(procText, style = MaterialTheme.typography.labelSmall)
                    }
                    FilledTonalButton(
                        onClick = { viewModel.reparseSelectedSignals() },
                        enabled = !isBusy && !batchProgress.active,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("signals_reparse_selected")
                    ) {
                        val repText = if (batchProgress.active && batchProgress.action == "reparse" && batchProgress.total > 0) {
                            "Re-parsing ${batchProgress.completed}/${batchProgress.total}"
                        } else {
                            "Re-parse"
                        }
                        Text(repText, style = MaterialTheme.typography.labelSmall)
                    }
                    Button(
                        onClick = { viewModel.deleteSelectedSignals() },
                        colors = ButtonDefaults.buttonColors(containerColor = CoralContainer, contentColor = CoralRed),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("signals_delete_selected")
                    ) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete selected", modifier = Modifier.size(15.dp))
                        Text(" Delete", style = MaterialTheme.typography.labelSmall)
                    }
                    TextButton(
                        onClick = { viewModel.clearSelection() },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text("Clear", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            // Live Batch Progress Banner (Process / Re-parse 1/500, 2/500, ...)
            AnimatedVisibility(visible = batchProgress.active && batchProgress.total > 0) {
                val frac = (batchProgress.completed.toFloat() / batchProgress.total.coerceAtLeast(1).toFloat())
                    .coerceIn(0f, 1f)
                val pctInt = (frac * 100f).toInt()
                val actionVerb = if (batchProgress.action == "reparse") "Re-parsing" else "Processing"
                val statusText = if (batchProgress.message.isNotBlank()) {
                    "$actionVerb ${batchProgress.message}"
                } else {
                    val symTag = batchProgress.symbol?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                    "$actionVerb ${batchProgress.completed}/${batchProgress.total}$symTag"
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(EmeraldContainer.copy(alpha = 0.25f))
                        .border(1.dp, EmeraldAccent.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 7.dp)
                        .testTag("signals_batch_progress"),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                            color = EmeraldAccent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "$pctInt%",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                            color = SignalBlue
                        )
                    }
                    LinearProgressIndicator(
                        progress = { frac },
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(999.dp)),
                        color = EmeraldAccent,
                        trackColor = NavyWell
                    )
                }
            }
        }

        if (isSignalsSyncing) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().height(2.dp).testTag("signals_syncing_indicator"),
                color = SignalBlue,
                trackColor = NavyBorder
            )
        } else {
            HorizontalDivider(color = NavyBorder)
        }

        if (signals.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text("No signals match the active filters.", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
                Spacer(Modifier.height(6.dp))
                Text(
                    "Clear filters or sync notifications from Google Sheets.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
                if (activeFilterChips.isNotEmpty() || filter.category.isNotEmpty() || filter.searchQuery.isNotEmpty()) {
                    Spacer(Modifier.height(14.dp))
                    FilledTonalButton(onClick = { resetAllFilters() }, modifier = Modifier.testTag("empty_clear_filters")) {
                        Text("Clear All Filters")
                    }
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Sticky P&L Ticker Bar pinned at top while scrolling
                stickyHeader(key = "sticky_pnl_ticker") {
                    StickyPnlTickerBar(
                        pnlSummary = pnlSummary,
                        activeBasis = filter.pnlBasis,
                        activeEntryMode = filter.entryMode,
                        activeExecutionMode = filter.executionMode,
                        onCycleBasis = { cyclePnlBasis() },
                        onCycleEntryMode = {
                            val order = listOf("combined", "avg", "entry1", "entry2")
                            val next = order[(order.indexOf(filter.entryMode) + 1) % order.size]
                            viewModel.updateSignalFilter { it.copy(entryMode = next) }
                        },
                        onCycleExecutionMode = {
                            val order = listOf("standard", "breakeven", "breakeven_strict_manual")
                            val next = order[(order.indexOf(filter.executionMode) + 1) % order.size]
                            viewModel.updateSignalFilter { it.copy(executionMode = next) }
                        }
                    )
                }

                items(signals, key = { it.row.id }) { sig ->
                    val isExp = sig.row.id in expandedIds
                    val displaySig = hydratedDetails[sig.row.id]?.takeIf { it.row.updatedAt == sig.row.updatedAt } ?: sig
                    SignalAccordionCard(
                        sig = displaySig,
                        activePnlBasis = filter.pnlBasis,
                        activeEntryMode = filter.entryMode,
                        activeExecutionMode = filter.executionMode,
                        isSelected = sig.row.id in selectedIds,
                        isExpanded = isExp,
                        chartData = charts[sig.row.id],
                        expiryOptions = signalExpiries[sig.row.id].orEmpty(),
                        onSelectExpiry = { opt -> viewModel.selectSignalExpiry(sig.row.id, opt) },
                        defaultOilFeed = defaultOilFeed,
                        onSelectOilFeed = { feedId -> viewModel.selectSignalOilFeed(sig.row.id, feedId) },
                        onSetDefaultOilFeed = { feedId -> viewModel.setDefaultOilFeed(feedId) },
                        onToggleSelect = { viewModel.toggleSelectSignal(sig.row.id) },
                        onToggleExpand = {
                            if (isExp) {
                                expandedIds = expandedIds - sig.row.id
                            } else {
                                expandedIds = expandedIds + sig.row.id
                                viewModel.hydrateSignalDetail(sig.row.id)
                                viewModel.loadChart(sig.row.id, forceVerify = false)
                            }
                        },
                        onVerifyNow = { viewModel.loadChart(sig.row.id, forceVerify = true) },
                        onReparse = { viewModel.reparseSingleSignal(sig.row.id) },
                        onEdit = { singleEditSignalId = sig.row.id },
                        onDelete = { viewModel.deleteSignal(sig.row.id) },
                        onOpenFullscreen = { fullscreenSignalId = sig.row.id },
                        modifier = Modifier.padding(horizontal = 12.dp)
                    )
                }

                item(key = "signals_pagination_footer") {
                    val total = maxOf(signalsTotalCount, signals.size)
                    val remaining = (total - signals.size).coerceAtLeast(0)
                    Surface(
                        color = NavyCard,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, NavyBorder),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                            .testTag("signals_pagination_footer")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (hasMoreSignals) {
                                    "Showing ${signals.size} of $total signals"
                                } else {
                                    "Showing all $total signal${if (total == 1) "" else "s"}"
                                },
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
                                color = TextSecondary
                            )
                            if (hasMoreSignals) {
                                val nextStep = minOf(50, remaining)
                                FilledTonalButton(
                                    onClick = { viewModel.loadMoreSignals(50) },
                                    enabled = !isLoadingMoreSignals,
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("load_more_signals_button")
                                ) {
                                    Text(
                                        text = if (isLoadingMoreSignals) "Loading..." else "Load $nextStep More",
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Collapsible Secondary Filter Sheet
    if (showFilterSheet) {
        SignalsFilterSheet(
            filter = filter,
            channels = channels,
            channelGroups = channelGroups,
            onUpdateFilter = { viewModel.updateSignalFilter(it) },
            onResetAll = { resetAllFilters() },
            onDismiss = { showFilterSheet = false }
        )
    }

    val quickFixAiState by viewModel.formatAiState.collectAsStateWithLifecycle()
    val quickFixAiAvailability by viewModel.aiAvailability.collectAsStateWithLifecycle()

    // Needs-Review Queue Sheet OR Single-Signal Quick-Fix Sheet
    if (showReviewQueue) {
        NeedsReviewQuickFixSheet(
            queue = needsReviewQueue,
            isQueueMode = true,
            isBusy = isBusy,
            aiState = quickFixAiState,
            defaultAiProvider = quickFixAiAvailability.defaultProvider,
            onDismiss = { showReviewQueue = false },
            onReparse = { viewModel.reparseSingleSignal(it) },
            onAnalyzeWithAi = { msg, cat, ch, prov -> viewModel.analyzeFormatWithAi(msg, cat, ch, prov) },
            onClearAiState = { viewModel.clearFormatAiState() },
            onSave = { id, payload, verify, learnReq ->
                viewModel.saveManualSignalEdit(id, payload, verifyImmediately = verify, learnFormat = learnReq)
            }
        )
    } else if (singleEditSignalId != null) {
        val target = signals.firstOrNull { it.row.id == singleEditSignalId }
        if (target != null) {
            NeedsReviewQuickFixSheet(
                queue = listOf(target),
                isQueueMode = false,
                isBusy = isBusy,
                aiState = quickFixAiState,
                defaultAiProvider = quickFixAiAvailability.defaultProvider,
                onDismiss = { singleEditSignalId = null },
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
        val fSig = signals.firstOrNull { it.row.id == fId }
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
private fun StickyPnlTickerBar(
    pnlSummary: FilteredPnlSummary,
    activeBasis: String,
    activeEntryMode: String = "combined",
    activeExecutionMode: String = "standard",
    onCycleBasis: () -> Unit,
    onCycleEntryMode: () -> Unit = {},
    onCycleExecutionMode: () -> Unit = {}
) {
    val basisLabel = when (activeBasis) {
        "tp2" -> "TP2"
        "tp3" -> "TP3"
        "highest_tp" -> "Best TP"
        else -> "TP1"
    }
    val entryLabel = when (activeEntryMode) {
        "avg" -> "Avg"
        "entry1" -> "E1"
        "entry2" -> "E2"
        else -> "Default"
    }
    val executionLabel = when (activeExecutionMode) {
        "breakeven" -> "BE + Re-Entry"
        "breakeven_strict_manual" -> "Strict Manual BE"
        else -> "Standard"
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(NavyCanvas.copy(alpha = 0.96f))
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag("signals_filtered_pnl_strip")
    ) {
        Surface(
            color = NavyCard,
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, NavyBorderActive.copy(alpha = 0.7f))
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Brush.horizontalGradient(listOf(NavyCardElevated.copy(alpha = 0.6f), NavyWell)))
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${pnlSummary.totalSignals} sigs",
                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                            color = TextPrimary
                        )
                        Text(
                            text = "Win ${pnlSummary.winRate}%",
                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                            color = if (pnlSummary.winRate >= 50.0) EmeraldAccent else AmberWarn
                        )
                        Surface(
                            onClick = onCycleEntryMode,
                            color = EmeraldContainer.copy(alpha = 0.7f),
                            shape = RoundedCornerShape(6.dp),
                            border = BorderStroke(1.dp, EmeraldAccent.copy(alpha = 0.55f)),
                            modifier = Modifier.testTag("sticky_entry_mode_cycle")
                        ) {
                            Text(
                                text = "Entry: $entryLabel ↻",
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                                color = EmeraldAccent,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                        Surface(
                            onClick = onCycleBasis,
                            color = SignalBlueContainer,
                            shape = RoundedCornerShape(6.dp),
                            border = BorderStroke(1.dp, SignalBlue.copy(alpha = 0.55f)),
                            modifier = Modifier.testTag("sticky_pnl_basis_cycle")
                        ) {
                            Text(
                                text = "Basis: $basisLabel ↻",
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                                color = SignalBlue,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                        Surface(
                            onClick = onCycleExecutionMode,
                            color = if (activeExecutionMode == "standard") NavyCardElevated else AmberContainer.copy(alpha = 0.85f),
                            shape = RoundedCornerShape(6.dp),
                            border = BorderStroke(1.dp, if (activeExecutionMode == "standard") NavyBorderActive else AmberWarn.copy(alpha = 0.65f)),
                            modifier = Modifier.testTag("sticky_execution_mode_cycle")
                        ) {
                            Text(
                                text = "$executionLabel ↻",
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                                color = if (activeExecutionMode == "standard") TextSecondary else AmberWarn,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    val e1e2Summary = buildList {
                        if (pnlSummary.avgEntryPnlInr != 0.0 || pnlSummary.avgEntryPnlUsd != 0.0) {
                            val parts = listOfNotNull(
                                pnlSummary.avgEntryPnlInr.takeIf { it != 0.0 }?.let { formatPnl(it, "INR") },
                                pnlSummary.avgEntryPnlUsd.takeIf { it != 0.0 }?.let { formatPnl(it, "USD") }
                            )
                            add("Avg: ${parts.joinToString("/")}")
                        }
                        if (pnlSummary.entry1PnlInr != 0.0 || pnlSummary.entry1PnlUsd != 0.0) {
                            val parts = listOfNotNull(
                                pnlSummary.entry1PnlInr.takeIf { it != 0.0 }?.let { formatPnl(it, "INR") },
                                pnlSummary.entry1PnlUsd.takeIf { it != 0.0 }?.let { formatPnl(it, "USD") }
                            )
                            add("E1: ${parts.joinToString("/")}")
                        }
                        if (pnlSummary.entry2PnlInr != 0.0 || pnlSummary.entry2PnlUsd != 0.0) {
                            val parts = listOfNotNull(
                                pnlSummary.entry2PnlInr.takeIf { it != 0.0 }?.let { formatPnl(it, "INR") },
                                pnlSummary.entry2PnlUsd.takeIf { it != 0.0 }?.let { formatPnl(it, "USD") }
                            )
                            add("E2: ${parts.joinToString("/")}")
                        }
                    }.joinToString(" • ")
                    val beSticky = if (pnlSummary.breakevenCycles > 0) {
                        val confStr = pnlSummary.avgBreakevenConfidence?.let { " • Conf $it (${pnlSummary.breakevenConfidenceTier ?: ""})" } ?: ""
                        "  •  BE:${pnlSummary.breakevenCycles}$confStr"
                    } else ""
                    Text(
                        text = "TP1:${pnlSummary.tp1Hits}  TP2:${pnlSummary.tp2Hits}  TP3:${pnlSummary.tp3Hits}  TP→SL:${pnlSummary.tpThenSlHits}  SL:${pnlSummary.slOnlyHits}$beSticky" +
                            if (e1e2Summary.isNotEmpty()) "  •  $e1e2Summary" else "",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontSize = 10.sp),
                        color = TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = formatPnl(pnlSummary.pnlInr, "INR"),
                        style = MaterialTheme.typography.titleSmall.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                        color = if (pnlSummary.pnlInr >= 0.0) EmeraldAccent else CoralRed
                    )
                    if (pnlSummary.pnlUsd != 0.0) {
                        Text(
                            text = formatPnl(pnlSummary.pnlUsd, "USD"),
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                            color = if (pnlSummary.pnlUsd >= 0.0) EmeraldAccent else CoralRed
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun SignalAccordionCard(
    sig: EnrichedSignal,
    activePnlBasis: String = "tp1",
    activeEntryMode: String = "combined",
    activeExecutionMode: String = "standard",
    isSelected: Boolean = false,
    showSelectionCheckbox: Boolean = true,
    isExpanded: Boolean,
    chartData: SignalChartData?,
    expiryOptions: List<ContractExpiryOption> = emptyList(),
    onSelectExpiry: (ContractExpiryOption) -> Unit = {},
    defaultOilFeed: String = "",
    onSelectOilFeed: (String) -> Unit = {},
    onSetDefaultOilFeed: (String) -> Unit = {},
    onToggleSelect: () -> Unit = {},
    onToggleExpand: () -> Unit,
    onVerifyNow: () -> Unit,
    onReparse: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onOpenFullscreen: () -> Unit,
    modifier: Modifier = Modifier
) {
    val r = sig.row
    val isMarketNow = r.entryMode == "market_now"
    val isEdited = isEditedSignal(r.parsingExplanation)
    val optionMeta = listOfNotNull(
        r.strikePrice?.let { if (it == it.toLong().toDouble()) it.toLong().toString() else it.toString() },
        r.optionType
    ).joinToString(" ").let { if (it.isNotEmpty()) " $it" else "" }

    val cardBorder = when {
        isSelected -> SignalBlue
        isExpanded -> NavyBorderActive
        r.parsingStatus == "needs_review" || r.manualReviewStatus == "required" || r.verificationStatus == "manual_review" -> AmberWarn.copy(alpha = 0.5f)
        else -> NavyBorder
    }

    Card(
        modifier = modifier.fillMaxWidth().testTag("signal_card_${r.id}"),
        colors = CardDefaults.cardColors(containerColor = NavyCard),
        border = BorderStroke(1.dp, cardBorder),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(NavyCardElevated.copy(alpha = 0.45f), NavyCard)))
        ) {
            // Card Header + Visual TP/SL Ladder
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpand)
                    .padding(horizontal = 10.dp, vertical = 11.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (showSelectionCheckbox) {
                        Checkbox(
                            checked = isSelected,
                            onCheckedChange = { onToggleSelect() },
                            modifier = Modifier.size(36.dp).testTag("signal_check_${r.id}")
                        )
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("#${r.id}", style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily), color = TextMuted)
                            Text(
                                "${r.symbol ?: "UNPARSED"}$optionMeta",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            DirectionPill(r.direction)
                            sig.dteLabel?.let { dteLbl ->
                                val (dteBg, dteFg) = when {
                                    sig.isExpiredContract -> CoralContainer to CoralRed
                                    sig.isExpiryDay || (sig.dteDays ?: 99L) <= 1L -> AmberContainer to AmberWarn
                                    else -> SignalBlueContainer to SignalBlue
                                }
                                MicroBadge(dteLbl, dteBg, dteFg)
                            }
                            if (isMarketNow) {
                                MicroBadge("MKT", SignalBlueContainer, SignalBlue)
                            }
                            if (!r.referenceSignalTime.isNullOrBlank()) {
                                MicroBadge("REF", AmberContainer, AmberWarn)
                            }
                            if (isEdited) {
                                MicroBadge("EDITED", AmberContainer, AmberWarn)
                            }
                        }
                        Text(
                            "${r.category ?: ""} • ${r.channel ?: ""} • ${formatShortTimestamp(r.notificationTime)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val expStr = sig.resolvedExpiryDate ?: r.expiryDate
                        val lotVal = sig.lotSize
                        if (!expStr.isNullOrBlank() || (lotVal != null && lotVal > 0.0 && !sig.lotSizeSource.isNullOrBlank())) {
                            val metaParts = buildList {
                                if (!expStr.isNullOrBlank()) add("Exp $expStr")
                                if (lotVal != null && lotVal > 0.0 && !sig.lotSizeSource.isNullOrBlank()) {
                                    add("Lot ${DefaultRulesEngine.formatG(lotVal)} (${DefaultRulesEngine.formatLotSizeSourceLabel(sig.lotSizeSource)})")
                                }
                            }
                            Text(
                                metaParts.joinToString(" • "),
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontSize = 10.sp),
                                color = if (sig.lotSizeSource == "fallback_default") AmberWarn else TextMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    val basisScene = sig.sceneForEntryMode(activeEntryMode, activePnlBasis, activeExecutionMode)
                    val basisPnl = basisScene.pnl
                    val effTradesCount = sig.effectiveTradesCount(activeExecutionMode)
                    val showPnlBadge = if (activeEntryMode == "combined") {
                        effTradesCount > 0 || basisPnl != 0.0
                    } else {
                        basisScene.entered || basisPnl != 0.0
                    }
                    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        if (showPnlBadge) {
                            Text(
                                text = formatPnl(basisPnl, sig.pnlCurrency),
                                style = MaterialTheme.typography.labelMedium.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                                color = if (basisPnl >= 0.0) EmeraldAccent else CoralRed
                            )
                        }
                        Icon(
                            imageVector = if (isExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = if (isExpanded) "Collapse signal" else "Expand signal",
                            tint = TextSecondary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                // Visual TP/SL Price Journey Ladder Rail
                SignalLadderRail(sig = sig)

                val nearPrice = r.closestEntryPrice
                val nearGap = r.closestEntryGap
                val nearPctVal = sig.closestEntryPct
                val nearDeltaLabel = if (nearGap != null) {
                    val pts = DefaultRulesEngine.formatG(nearGap)
                    if (nearPctVal != null) "Δ$pts / $nearPctVal%" else "Δ$pts"
                } else null

                // Status Pills + Quick Fix trigger for needs_review
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val effStatus = sig.effectiveStatus(activeExecutionMode)
                    VerificationStatusPill(
                        status = effStatus,
                        isManualNeeded = sig.isManualNeeded,
                        isAutoScheduled = sig.isAutoScheduled,
                        closedBySlAfterTp = sig.closedBySlAfterTp,
                        maxTpHit = sig.maxTpHit,
                        monitoringPhase = sig.monitoringPhase,
                        parsingStatus = r.parsingStatus,
                        nearDeltaLabel = nearDeltaLabel
                    )
                    MonitoringPhasePill(sig.monitoringPhase)
                    val modeBeCycles = sig.breakevenCyclesForMode(activeExecutionMode, activeEntryMode)
                    val (modeBeScore, modeBeTier) = sig.breakevenConfidenceForMode(activeExecutionMode, activeEntryMode)
                    if (activeExecutionMode != "standard" && modeBeCycles > 0) {
                        val tier = modeBeTier ?: ""
                        val scoreTxt = modeBeScore?.let { " $tier $it" } ?: ""
                        val (beBg, beFg) = when (tier) {
                            "HIGH" -> EmeraldContainer to EmeraldAccent
                            "MEDIUM" -> SignalBlueContainer to SignalBlue
                            "LOW" -> AmberContainer to AmberWarn
                            else -> NavyCardElevated to TextSecondary
                        }
                        StatusPill("BE×$modeBeCycles$scoreTxt", beBg, beFg)
                    }
                    if (r.parsingStatus == "needs_review" || r.manualReviewStatus == "required" || r.verificationStatus == "manual_review") {
                        Surface(
                            onClick = onEdit,
                            color = AmberContainer,
                            shape = RoundedCornerShape(999.dp),
                            border = BorderStroke(1.dp, AmberWarn.copy(alpha = 0.7f)),
                            modifier = Modifier.testTag("signal_quick_fix_${r.id}")
                        ) {
                            Text(
                                text = "Quick Fix ✎",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = AmberWarn,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                            )
                        }
                    }
                }

                LevelPnlStrip(sig = sig, activeBasis = activePnlBasis)

                if (r.verificationStatus in setOf("entry_not_hit", "missed_entry_tp", "missed_entry_sl") && nearPrice != null) {
                    val gapStr = nearGap?.let { DefaultRulesEngine.formatG(it) } ?: "0"
                    val pctStr = nearPctVal?.let { " ($it%)" } ?: ""
                    val entryLbl = r.entryPrice?.let { DefaultRulesEngine.formatG(it) } ?: "—"
                    Text(
                        text = "Closest Candle: ${DefaultRulesEngine.formatG(nearPrice)} • Δ$gapStr pts$pctStr from Entry $entryLbl • 0 P&L",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                        color = if (r.verificationStatus == "entry_not_hit") TextSecondary else AmberWarn
                    )
                }
            }

            // Spring-animated Expandable Detail Section
            AnimatedVisibility(
                visible = isExpanded,
                enter = fadeIn() + expandVertically(spring(dampingRatio = 0.85f, stiffness = 420f)),
                exit = fadeOut() + shrinkVertically(spring(dampingRatio = 0.9f, stiffness = 460f))
            ) {
                Column {
                    HorizontalDivider(color = NavyBorder)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(NavyWell.copy(alpha = 0.7f))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        // Status banner
                        val isBannerWarn = sig.isManualNeeded || r.parsingStatus == "waiting_setup" || r.verificationStatus == "manual_review"
                        Text(
                            sig.statusReason,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isBannerWarn) AmberWarn else SignalBlue,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (isBannerWarn) AmberContainer.copy(alpha = 0.45f) else SignalBlueContainer.copy(alpha = 0.45f))
                                .padding(10.dp)
                        )

                        // Teaser Reference -> Full Setup Timeline strip
                        if (!r.referenceSignalTime.isNullOrBlank()) {
                            val refPricePart = r.referenceEntryPrice?.let { " @ $it" } ?: ""
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(AmberContainer.copy(alpha = 0.35f))
                                    .border(1.dp, AmberWarn.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                                    .padding(horizontal = 10.dp, vertical = 7.dp)
                                    .testTag("signal_ref_timeline_${r.id}"),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "REF ${formatShortTimestamp(r.referenceSignalTime)}$refPricePart  →  FULL ${formatShortTimestamp(r.notificationTime)}",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                                    color = AmberWarn
                                )
                            }
                        }

                        // Action Buttons
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(onClick = onVerifyNow, modifier = Modifier.testTag("signal_verify_${r.id}")) {
                                Icon(Icons.Default.PlayArrow, contentDescription = "Fetch and verify", modifier = Modifier.size(16.dp))
                                Text(" Verify & Chart")
                            }
                            FilledTonalButton(onClick = onEdit, modifier = Modifier.testTag("signal_edit_${r.id}")) {
                                Icon(Icons.Default.Edit, contentDescription = "Edit signal", modifier = Modifier.size(16.dp))
                                Text(" Quick Fix")
                            }
                            OutlinedButton(onClick = onReparse, modifier = Modifier.testTag("signal_reparse_${r.id}")) {
                                Text("Re-parse")
                            }
                            OutlinedButton(
                                onClick = onDelete,
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = CoralRed),
                                modifier = Modifier.testTag("signal_delete_${r.id}")
                            ) {
                                Text("Delete")
                            }
                        }

                        // Multi-Entry & Average Entry Analysis
                        val effLegs = sig.effectiveLegs(activeExecutionMode)
                        val avgLeg = sig.effectiveAverageLegForMode(activeExecutionMode)
                        if (effLegs.isNotEmpty() || avgLeg != null) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(NavyInput)
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    "Entry Legs & Average Entry (Analysis)",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                effLegs.forEach { lg ->
                                    val isRefLeg = lg.leg == 1 &&
                                        r.referenceEntryPrice != null &&
                                        kotlin.math.abs(lg.entryPrice - r.referenceEntryPrice) < 1e-8
                                    val legName = if (isRefLeg) "Entry 1 (Ref)" else "Entry ${lg.leg}"
                                    val analysisSuffix = if (lg.analysisOnly) " [Analysis only]" else ""
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            "$legName @ ${lg.entryPrice} (${lg.outcome})$analysisSuffix",
                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                            color = if (lg.entered && !lg.analysisOnly) TextPrimary else TextSecondary
                                        )
                                        Text(
                                            if (lg.entered && lg.outcome != "manual_review") formatPnl(lg.moneyPnl, lg.currency.ifEmpty { sig.pnlCurrency }) else "—",
                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                                            color = if (!lg.entered || lg.outcome == "manual_review" || lg.analysisOnly) TextSecondary else if (lg.moneyPnl >= 0.0) EmeraldAccent else CoralRed
                                        )
                                    }
                                    if (activeExecutionMode != "standard" && lg.breakevenConfidenceScore != null) {
                                        val tier = lg.breakevenConfidenceTier ?: ""
                                        val tierColor = when (tier) {
                                            "HIGH" -> EmeraldAccent
                                            "MEDIUM" -> SignalBlue
                                            else -> AmberWarn
                                        }
                                        val actionLbl = if (lg.breakevenCycles > 0) "BE×${lg.breakevenCycles}" else "BE Skipped (Strict)"
                                        Text(
                                            text = "$actionLbl • $tier (${lg.breakevenConfidenceScore}/100) • Dwell ${lg.breakevenDwellBars}m, Buf ${DefaultRulesEngine.formatG(lg.breakevenPeakBufferPts)}, Pullback ${lg.breakevenPullbackBars}m",
                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontSize = 10.sp),
                                            color = tierColor
                                        )
                                    }
                                }
                                if (avgLeg != null) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            "Avg Entry (Analysis) @ ${avgLeg.entryPrice} (${avgLeg.outcome})",
                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                                            color = if (avgLeg.entered && avgLeg.outcome != "manual_review") AmberWarn else TextSecondary
                                        )
                                        Text(
                                            if (avgLeg.entered && avgLeg.outcome != "manual_review") formatPnl(avgLeg.moneyPnl, avgLeg.currency.ifEmpty { sig.pnlCurrency }) else "—",
                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                                            color = if (!avgLeg.entered || avgLeg.outcome == "manual_review") TextSecondary else if (avgLeg.moneyPnl >= 0.0) EmeraldAccent else CoralRed
                                        )
                                    }
                                    if (activeExecutionMode != "standard" && avgLeg.breakevenConfidenceScore != null) {
                                        val tier = avgLeg.breakevenConfidenceTier ?: ""
                                        val tierColor = when (tier) {
                                            "HIGH" -> EmeraldAccent
                                            "MEDIUM" -> SignalBlue
                                            else -> AmberWarn
                                        }
                                        val actionLbl = if (avgLeg.breakevenCycles > 0) "BE×${avgLeg.breakevenCycles}" else "BE Skipped (Strict)"
                                        Text(
                                            text = "$actionLbl • $tier (${avgLeg.breakevenConfidenceScore}/100) • Dwell ${avgLeg.breakevenDwellBars}m, Buf ${DefaultRulesEngine.formatG(avgLeg.breakevenPeakBufferPts)}, Pullback ${avgLeg.breakevenPullbackBars}m",
                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontSize = 10.sp),
                                            color = tierColor
                                        )
                                    }
                                }
                            }
                        }

                        // Manual Contract Expiry Selector (Indian Options, MCX & Indian Index/Stock Futures)
                        val cleanSymUpper = (r.symbol ?: "").trim().uppercase().replace("/", "").replace("-", "").replace(" ", "")
                        val catLower = (r.category ?: "").trim().lowercase().replace('_', ' ')
                        val isEligibleIndian = cleanSymUpper.isNotBlank() &&
                            catLower !in setOf("crypto", "cryptocurrency", "forex", "fx") &&
                            cleanSymUpper !in com.example.data.repository.VerificationService.FOREX_ROUTED_SYMBOLS
                        if (isEligibleIndian || expiryOptions.isNotEmpty()) {
                            var expiryMenuOpen by remember(r.id) { mutableStateOf(false) }
                            val selectedOpt = expiryOptions.firstOrNull { it.isSelected } ?: expiryOptions.firstOrNull()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(NavyInput)
                                    .border(1.dp, NavyBorder, RoundedCornerShape(8.dp))
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.DateRange,
                                        contentDescription = "Contract Expiry",
                                        tint = SignalBlue,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Column {
                                        Text(
                                            text = "Contract Expiry",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TextSecondary
                                        )
                                        Text(
                                            text = if (expiryOptions.isNotEmpty()) "${expiryOptions.size} available" else "Refresh master for expiries",
                                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                            color = TextMuted
                                        )
                                    }
                                }
                                Box {
                                    OutlinedButton(
                                        onClick = { if (expiryOptions.isNotEmpty()) expiryMenuOpen = true },
                                        enabled = expiryOptions.isNotEmpty(),
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("signal_expiry_selector_${r.id}"),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        border = BorderStroke(
                                            1.dp,
                                            if (selectedOpt?.isExpired == true) AmberWarn.copy(alpha = 0.6f) else NavyBorderActive
                                        ),
                                        shape = RoundedCornerShape(8.dp)
                                    ) {
                                        Text(
                                            text = selectedOpt?.label ?: (r.resolvedExpiryDate ?: r.expiryDate ?: "Loading..."),
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontFamily = MonoFontFamily,
                                                fontWeight = FontWeight.SemiBold
                                            ),
                                            color = if (selectedOpt?.isExpired == true) AmberWarn else TextPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (expiryOptions.isNotEmpty()) {
                                            Spacer(Modifier.size(4.dp))
                                            Icon(
                                                imageVector = Icons.Default.ExpandMore,
                                                contentDescription = "Choose contract expiry",
                                                tint = TextSecondary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                    DropdownMenu(
                                        expanded = expiryMenuOpen,
                                        onDismissRequest = { expiryMenuOpen = false },
                                        modifier = Modifier.background(NavyCardElevated)
                                    ) {
                                        expiryOptions.forEach { opt ->
                                            val provBadge = if (opt.provider == "fyers") "FYERS" else "ANGEL"
                                            DropdownMenuItem(
                                                text = {
                                                    Column {
                                                        Text(
                                                            text = opt.label + if (opt.isExpiredAtSignal) " • Before Signal" else "",
                                                            style = MaterialTheme.typography.labelMedium.copy(
                                                                fontFamily = MonoFontFamily,
                                                                fontWeight = if (opt.isSelected) FontWeight.Bold else FontWeight.Medium
                                                            ),
                                                            color = when {
                                                                opt.isSelected -> SignalBlue
                                                                opt.isExpired -> AmberWarn
                                                                else -> TextPrimary
                                                            }
                                                        )
                                                        Text(
                                                            text = "${opt.tradingSymbol} • $provBadge",
                                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontSize = 10.sp),
                                                            color = TextSecondary
                                                        )
                                                    }
                                                },
                                                onClick = {
                                                    expiryMenuOpen = false
                                                    if (!opt.isSelected) {
                                                        onSelectExpiry(opt)
                                                    }
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Crude Oil Feed Selector (USOIL / UKOIL / WTI / BRENT)
                        val isOilFeedSignal = com.example.data.repository.VerificationService.isOilFeedEligible(r.symbol, r.category)
                        if (isOilFeedSignal) {
                            var oilMenuOpen by remember(r.id) { mutableStateOf(false) }
                            val currentOilFeedId = com.example.data.repository.VerificationService.normalizeOilFeedId(r.resolvedContractSymbol)
                            val oilOptions = com.example.data.repository.VerificationService.OIL_FEED_OPTIONS
                            val selectedOilOpt = oilOptions.firstOrNull { it.id == currentOilFeedId } ?: oilOptions.first()
                            val isCurrentDefault = currentOilFeedId == defaultOilFeed
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(NavyInput)
                                    .border(1.dp, NavyBorder, RoundedCornerShape(8.dp))
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "Crude Oil Feed",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TextSecondary
                                        )
                                        Text(
                                            text = if (isCurrentDefault) "${selectedOilOpt.providerLabel} • Default for future" else selectedOilOpt.providerLabel,
                                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                            color = if (isCurrentDefault) EmeraldAccent else TextMuted
                                        )
                                    }
                                    Box {
                                        OutlinedButton(
                                            onClick = { oilMenuOpen = true },
                                            modifier = Modifier
                                                .heightIn(min = 48.dp)
                                                .testTag("signal_oil_feed_selector_${r.id}"),
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                            border = BorderStroke(1.dp, NavyBorderActive),
                                            shape = RoundedCornerShape(8.dp)
                                        ) {
                                            Text(
                                                text = selectedOilOpt.label,
                                                style = MaterialTheme.typography.labelSmall.copy(
                                                    fontFamily = MonoFontFamily,
                                                    fontWeight = FontWeight.SemiBold
                                                ),
                                                color = TextPrimary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Spacer(Modifier.size(4.dp))
                                            Icon(
                                                imageVector = Icons.Default.ExpandMore,
                                                contentDescription = "Choose crude oil feed",
                                                tint = TextSecondary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                        DropdownMenu(
                                            expanded = oilMenuOpen,
                                            onDismissRequest = { oilMenuOpen = false },
                                            modifier = Modifier.background(NavyCardElevated)
                                        ) {
                                            oilOptions.forEach { opt ->
                                                val isSelectedOpt = opt.id == currentOilFeedId
                                                val isDefOpt = opt.id == defaultOilFeed
                                                DropdownMenuItem(
                                                    text = {
                                                        Column {
                                                            Text(
                                                                text = opt.label + if (isDefOpt) " ★ Default" else "",
                                                                style = MaterialTheme.typography.labelMedium.copy(
                                                                    fontFamily = MonoFontFamily,
                                                                    fontWeight = if (isSelectedOpt) FontWeight.Bold else FontWeight.Medium
                                                                ),
                                                                color = when {
                                                                    isSelectedOpt -> SignalBlue
                                                                    isDefOpt -> EmeraldAccent
                                                                    else -> TextPrimary
                                                                }
                                                            )
                                                            Text(
                                                                text = "${opt.ticker} • ${opt.providerLabel}",
                                                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontSize = 10.sp),
                                                                color = TextSecondary
                                                            )
                                                        }
                                                    },
                                                    onClick = {
                                                        oilMenuOpen = false
                                                        if (!isSelectedOpt) {
                                                            onSelectOilFeed(opt.id)
                                                        }
                                                    }
                                                )
                                            }
                                        }
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    OutlinedButton(
                                        onClick = { onSetDefaultOilFeed(currentOilFeedId) },
                                        enabled = !isCurrentDefault,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("signal_oil_feed_set_default_${r.id}"),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        border = BorderStroke(
                                            1.dp,
                                            if (isCurrentDefault) EmeraldAccent.copy(alpha = 0.5f) else SignalBlue.copy(alpha = 0.6f)
                                        ),
                                        shape = RoundedCornerShape(8.dp)
                                    ) {
                                        Text(
                                            text = if (isCurrentDefault) "Default for Future ✓" else "Set as Default for Future",
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                            color = if (isCurrentDefault) EmeraldAccent else SignalBlue
                                        )
                                    }
                                }
                            }
                        }

                        // Interactive OHLC Chart with Fullscreen trigger
                        if (chartData != null) {
                            OhlcChartCanvas(
                                chartData = chartData,
                                height = 250.dp,
                                onOpenFullscreen = onOpenFullscreen
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(120.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(NavyInput),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("Loading 1m OHLC chart...", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                            }
                        }

                        // Execution Events Timeline
                        if (sig.events.isNotEmpty()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(NavyInput)
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text("Execution Timeline", style = MaterialTheme.typography.titleSmall)
                                sig.events.forEach { ev ->
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(
                                            "${ev.label} @ ${ev.price ?: "—"}",
                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                            color = when (ev.type) {
                                                "tp_hit", "breakeven_exit", "breakeven_closed" -> EmeraldAccent
                                                "sl_after_tp", "breakeven_rejected" -> AmberWarn
                                                "sl_hit" -> CoralRed
                                                else -> SignalBlue
                                            }
                                        )
                                        Text(
                                            formatShortTimestamp(ev.candleTime),
                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                            color = TextSecondary
                                        )
                                    }
                                }
                            }
                        }

                        // Raw Notification & Explanation
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(NavyInput)
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                "Original Raw Message (${formatFullTimestamp(r.notificationTime)})",
                                style = MaterialTheme.typography.labelMedium,
                                color = TextSecondary
                            )
                            Text(
                                r.message.orEmpty(),
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
                                color = TextPrimary
                            )
                            if (!r.parsingExplanation.isNullOrBlank()) {
                                Text("Parser: ${r.parsingExplanation}", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                            }
                        }
                    }
                }
            }
        }
    }
}
