package com.example.ui.screens

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.domain.model.ChannelDirectoryItem
import com.example.domain.model.ChannelGroupSummary
import com.example.ui.components.SectionCard
import com.example.ui.components.StatusPill
import com.example.ui.components.formatPnl
import com.example.ui.components.formatShortTimestamp
import com.example.ui.components.shareLocalFile
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.CoralContainer
import com.example.ui.theme.CoralRed
import com.example.ui.theme.EmeraldAccent
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.NavyBorder
import com.example.ui.theme.NavyCardElevated
import com.example.ui.theme.NavyInput
import com.example.ui.theme.SignalBlue
import com.example.ui.theme.SignalBlueContainer
import com.example.ui.theme.TextSecondary
import com.example.ui.viewmodel.MainViewModel
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale

@Composable
fun MarketAndAnalyticsScreen(viewModel: MainViewModel) {
    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("Channel Analytics", "Market Data & API Health")

    Column(modifier = Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = selectedTab) {
            tabs.forEachIndexed { idx, title ->
                Tab(
                    selected = selectedTab == idx,
                    onClick = { selectedTab = idx },
                    text = { Text(title) },
                    modifier = Modifier.testTag("market_tab_$idx")
                )
            }
        }
        if (selectedTab == 0) {
            AnalyticsTab(viewModel)
        } else {
            MarketDataTab(viewModel)
        }
    }
}

@Composable
private fun AnalyticsTab(viewModel: MainViewModel) {
    val rows by viewModel.filteredAnalytics.collectAsStateWithLifecycle()
    val groupRows by viewModel.groupAnalytics.collectAsStateWithLifecycle()
    val channelGroups by viewModel.channelGroups.collectAsStateWithLifecycle()
    val availableChannelItems by viewModel.availableChannelItems.collectAsStateWithLifecycle()
    val filter by viewModel.analyticsFilter.collectAsStateWithLifecycle()
    val categories by viewModel.categories.collectAsStateWithLifecycle()
    val channels by viewModel.analyticsChannels.collectAsStateWithLifecycle()

    var showGroupDialog by remember { mutableStateOf(false) }
    var editingGroup by remember { mutableStateOf<ChannelGroupSummary?>(null) }
    var analyticsSearch by remember { mutableStateOf("") }
    var analyticsSort by remember { mutableStateOf("total") }

    val basisLabel = when (filter.pnlBasis) {
        "tp2" -> "TP2"
        "tp3" -> "TP3"
        "highest_tp" -> "Highest TP"
        else -> "TP1"
    }

    val displayedChannels = remember(rows, analyticsSearch, analyticsSort) {
        val q = analyticsSearch.trim().lowercase(Locale.US)
        val filtered = if (q.isEmpty()) rows else rows.filter { it.channel.lowercase(Locale.US).contains(q) }
        when (analyticsSort) {
            "win_rate" -> filtered.sortedWith(compareByDescending<com.example.domain.model.FilteredChannelAnalyticsRow> { it.winRate }.thenByDescending { it.total })
            "pnl_inr" -> filtered.sortedWith(compareByDescending<com.example.domain.model.FilteredChannelAnalyticsRow> { it.pnlInr }.thenByDescending { it.total })
            "pnl_usd" -> filtered.sortedWith(compareByDescending<com.example.domain.model.FilteredChannelAnalyticsRow> { it.pnlUsd }.thenByDescending { it.total })
            else -> filtered
        }
    }

    if (showGroupDialog) {
        ChannelGroupEditorDialog(
            initialGroup = editingGroup,
            availableChannelItems = availableChannelItems,
            onDismiss = { showGroupDialog = false },
            onSave = { id, name, desc, selectedChannels ->
                viewModel.saveChannelGroup(id, name, desc, selectedChannels)
                showGroupDialog = false
            },
            onDelete = { id ->
                viewModel.deleteChannelGroup(id)
                showGroupDialog = false
            }
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            SectionCard(
                title = "Channel Analytics & Grouped P&L",
                subtitle = "Compare custom channel groups and individual channels across category, verification status, date window, and P&L basis.",
                action = {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(
                            onClick = {
                                editingGroup = null
                                showGroupDialog = true
                            },
                            modifier = Modifier.testTag("new_channel_group_button")
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Group")
                        }
                        FilledTonalButton(onClick = { viewModel.refreshAnalytics() }, modifier = Modifier.testTag("analytics_refresh")) {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh analytics", modifier = Modifier.size(16.dp))
                        }
                    }
                }
            ) {
                // Channel Group filter chips
                if (channelGroups.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        FilterChip(
                            selected = filter.groupId == null,
                            onClick = { viewModel.updateAnalyticsFilter { it.copy(groupId = null, channel = "") } },
                            label = { Text("All Groups (${channelGroups.size})") },
                            modifier = Modifier.testTag("analytics_group_all")
                        )
                        channelGroups.forEach { grp ->
                            FilterChip(
                                selected = filter.groupId == grp.id,
                                onClick = {
                                    viewModel.updateAnalyticsFilter {
                                        it.copy(groupId = if (it.groupId == grp.id) null else grp.id, channel = "")
                                    }
                                },
                                label = { Text("${grp.name} (${grp.memberCount})") },
                                modifier = Modifier.testTag("analytics_group_${grp.id}")
                            )
                        }
                    }
                }

                // Category chips
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterChip(
                        selected = filter.category.isEmpty(),
                        onClick = { viewModel.updateAnalyticsFilter { it.copy(category = "", channel = "") } },
                        label = { Text("All Categories") }
                    )
                    categories.forEach { cat ->
                        FilterChip(
                            selected = filter.category == cat,
                            onClick = {
                                viewModel.updateAnalyticsFilter {
                                    it.copy(category = if (it.category == cat) "" else cat, channel = "")
                                }
                            },
                            label = { Text(cat) }
                        )
                    }
                }

                // Verification filter chips
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        "" to "Status: All",
                        "verified" to "Verified Only",
                        "decided" to "Decided (TP/SL)",
                        "target_hit" to "TP Hit",
                        "stop_loss_hit" to "SL Hit",
                        "pending" to "Pending"
                    ).forEach { (st, lbl) ->
                        FilterChip(
                            selected = filter.verificationStatus == st,
                            onClick = { viewModel.updateAnalyticsFilter { it.copy(verificationStatus = st) } },
                            label = { Text(lbl) },
                            modifier = Modifier.testTag("analytics_status_${st.ifBlank { "all" }}")
                        )
                    }
                }

                // Date window + P&L Basis chips
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf("all" to "All Time", "today" to "Today", "7d" to "7d", "30d" to "30d").forEach { (k, lbl) ->
                        FilterChip(
                            selected = filter.datePreset == k,
                            onClick = { viewModel.updateAnalyticsFilter { it.copy(datePreset = k) } },
                            label = { Text(lbl) },
                            modifier = Modifier.testTag("analytics_date_$k")
                        )
                    }
                    listOf("tp1" to "Basis: TP1", "tp2" to "Basis: TP2", "tp3" to "Basis: TP3", "highest_tp" to "Basis: Best").forEach { (k, lbl) ->
                        FilterChip(
                            selected = filter.pnlBasis == k,
                            onClick = { viewModel.updateAnalyticsFilter { it.copy(pnlBasis = k) } },
                            label = { Text(lbl) },
                            modifier = Modifier.testTag("analytics_basis_$k")
                        )
                    }
                    listOf("combined" to "Entry: Default", "avg" to "Entry: Average", "entry1" to "Entry: E1", "entry2" to "Entry: E2").forEach { (k, lbl) ->
                        FilterChip(
                            selected = filter.entryMode == k,
                            onClick = { viewModel.updateAnalyticsFilter { it.copy(entryMode = k) } },
                            label = { Text(lbl) },
                            modifier = Modifier.testTag("analytics_entry_$k")
                        )
                    }
                    listOf("standard" to "Standard", "breakeven" to "BE + Re-Entry", "breakeven_strict_manual" to "Strict Manual BE").forEach { (k, lbl) ->
                        FilterChip(
                            selected = filter.executionMode == k,
                            onClick = { viewModel.updateAnalyticsFilter { it.copy(executionMode = k) } },
                            label = { Text(lbl) },
                            modifier = Modifier.testTag("analytics_execution_$k")
                        )
                    }
                }

                // Channel chips
                if (channels.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        FilterChip(
                            selected = filter.channel.isEmpty(),
                            onClick = { viewModel.updateAnalyticsFilter { it.copy(channel = "") } },
                            label = { Text("All Channels") }
                        )
                        channels.forEach { ch ->
                            FilterChip(
                                selected = filter.channel == ch,
                                onClick = {
                                    viewModel.updateAnalyticsFilter {
                                        it.copy(channel = if (it.channel == ch) "" else ch)
                                    }
                                },
                                label = { Text(ch) }
                            )
                        }
                    }
                }
            }
        }

        // Channel Groups comparison section
        if (channelGroups.isEmpty()) {
            item {
                SectionCard(
                    title = "Channel Groups",
                    subtitle = "Create custom groups (many-to-many) to track combined P&L, profit factor, drawdown, and verified coverage without duplicating signals.",
                    action = {
                        FilledTonalButton(
                            onClick = {
                                editingGroup = null
                                showGroupDialog = true
                            }
                        ) {
                            Text("+ Create Group")
                        }
                    }
                ) {
                    Text(
                        "No channel groups created yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                }
            }
        } else {
            items(groupRows, key = { "grp_${it.groupId}" }) { grp ->
                val pfInrStr = when {
                    grp.profitFactorInr != null -> String.format(Locale.US, "%.2f", grp.profitFactorInr)
                    grp.grossProfitInr > 0.0 -> "∞"
                    else -> "—"
                }
                val pfUsdStr = when {
                    grp.profitFactorUsd != null -> String.format(Locale.US, "%.2f", grp.profitFactorUsd)
                    grp.grossProfitUsd > 0.0 -> "∞"
                    else -> "—"
                }
                SectionCard(
                    title = grp.groupName,
                    subtitle = grp.description.ifBlank {
                        val preview = grp.channels.take(4).joinToString(", ")
                        val extra = if (grp.channels.size > 4) " +${grp.channels.size - 4} more" else ""
                        if (grp.channels.isEmpty()) "No member channels assigned" else "$preview$extra"
                    },
                    action = {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            StatusPill(
                                text = "${grp.memberCount} ch",
                                bg = SignalBlueContainer,
                                fg = SignalBlue
                            )
                            StatusPill(
                                text = "Win ${grp.winRate}%",
                                bg = if (grp.winRate >= 50.0) EmeraldContainer else AmberContainer,
                                fg = if (grp.winRate >= 50.0) EmeraldAccent else AmberWarn
                            )
                            IconButton(
                                onClick = {
                                    editingGroup = channelGroups.firstOrNull { it.id == grp.groupId }
                                    showGroupDialog = true
                                },
                                modifier = Modifier.size(28.dp).testTag("edit_group_${grp.groupId}")
                            ) {
                                Icon(Icons.Default.Edit, contentDescription = "Edit group", modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                ) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            "Signals: ${grp.signalCount} • Trades: ${grp.tradeCount} (Decided: ${grp.decidedTrades})",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                        Text(
                            "Verified: ${grp.verifiedCount}/${grp.signalCount} (${grp.verifiedCoveragePct}%)",
                            style = MaterialTheme.typography.labelSmall,
                            color = SignalBlue
                        )
                    }
                    Text(
                        "TP1: ${grp.tp1Hits}  •  TP2: ${grp.tp2Hits}  •  TP3: ${grp.tp3Hits}  •  SL: ${grp.slOnlyHits}  •  Pending: ${grp.pendingCount}" +
                            if (grp.breakevenCycles > 0) "  •  BE×${grp.breakevenCycles} (${grp.breakevenConfidenceTier ?: ""} ${grp.avgBreakevenConfidence ?: ""})" else "",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                        color = EmeraldAccent
                    )
                    HorizontalDivider(color = NavyBorder)
                    val hasInrGrp = grp.pnlInr != 0.0 || grp.grossProfitInr > 0.0 || grp.grossLossInr > 0.0
                    val hasUsdGrp = grp.pnlUsd != 0.0 || grp.grossProfitUsd > 0.0 || grp.grossLossUsd > 0.0
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("$basisLabel Net P&L (INR)", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                            Text(
                                if (!hasInrGrp && grp.pnlInr == 0.0) "—" else formatPnl(grp.pnlInr, "INR"),
                                style = MaterialTheme.typography.titleMedium.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                                color = if (!hasInrGrp && grp.pnlInr == 0.0) TextSecondary else if (grp.pnlInr >= 0.0) EmeraldAccent else CoralRed
                            )
                            Text(
                                if (!hasInrGrp) "PF: — • Avg: — • DD: —"
                                else "PF: $pfInrStr • Avg: ${formatPnl(grp.avgReturnInr, "INR")} • DD: ${if (grp.maxDrawdownInr > 0.0) formatPnl(-grp.maxDrawdownInr, "INR") else "—"}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                color = TextSecondary
                            )
                        }
                        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("$basisLabel Net P&L (USD)", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                            Text(
                                if (!hasUsdGrp && grp.pnlUsd == 0.0) "—" else formatPnl(grp.pnlUsd, "USD"),
                                style = MaterialTheme.typography.titleMedium.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                                color = if (!hasUsdGrp && grp.pnlUsd == 0.0) TextSecondary else if (grp.pnlUsd >= 0.0) EmeraldAccent else CoralRed
                            )
                            Text(
                                if (!hasUsdGrp) "PF: — • Avg: — • DD: —"
                                else "PF: $pfUsdStr • Avg: ${formatPnl(grp.avgReturnUsd, "USD")} • DD: ${if (grp.maxDrawdownUsd > 0.0) formatPnl(-grp.maxDrawdownUsd, "USD") else "—"}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                color = TextSecondary
                            )
                        }
                    }
                    Text(
                        text = "Scenes — Avg: ${grp.avgEntryWinRate}% (${if (hasInrGrp) formatPnl(grp.avgEntryPnlInr, "INR") else formatPnl(grp.avgEntryPnlUsd, "USD")}) • E1: ${grp.entry1WinRate}% (${if (hasInrGrp) formatPnl(grp.entry1PnlInr, "INR") else formatPnl(grp.entry1PnlUsd, "USD")}) • E2: ${grp.entry2WinRate}% (${if (hasInrGrp) formatPnl(grp.entry2PnlInr, "INR") else formatPnl(grp.entry2PnlUsd, "USD")})",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                        color = TextSecondary
                    )
                }
            }
        }

        // Calm summary strip & quick channel search/sort
        item {
            val totSigs = displayedChannels.sumOf { it.total }
            val totTp = displayedChannels.sumOf { it.targets }
            val totSl = displayedChannels.sumOf { it.stops }
            val totDec = totTp + totSl
            val ovWin = if (totDec > 0) String.format(Locale.US, "%.1f%%", 100.0 * totTp / totDec) else "—"
            val totInr = displayedChannels.sumOf { it.pnlInr }
            val totUsd = displayedChannels.sumOf { it.pnlUsd }
            SectionCard(
                title = "Per-Channel Breakdown (${displayedChannels.size})",
                subtitle = "Signals: $totSigs • Win Rate: $ovWin • Net INR: ${if (totInr == 0.0) "—" else formatPnl(totInr, "INR")} • Net USD: ${if (totUsd == 0.0) "—" else formatPnl(totUsd, "USD")}"
            ) {
                OutlinedTextField(
                    value = analyticsSearch,
                    onValueChange = { analyticsSearch = it },
                    label = { Text("Search channel analytics...") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("analytics_search_input")
                )
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        "total" to "Sort: Signals",
                        "win_rate" to "Sort: Win %",
                        "pnl_inr" to "Sort: INR P&L",
                        "pnl_usd" to "Sort: USD P&L"
                    ).forEach { (k, lbl) ->
                        FilterChip(
                            selected = analyticsSort == k,
                            onClick = { analyticsSort = k },
                            label = { Text(lbl) }
                        )
                    }
                }
                if (displayedChannels.isEmpty()) {
                    Text(
                        "No individual channel analytics match the selected filters.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                }
            }
        }

        items(displayedChannels, key = { "ch_${it.channel}" }) { ch ->
            val hasInr = ch.pnlInr != 0.0 || ch.todayPnlInr != 0.0 || ch.categories.any { it in setOf("Index Options", "Stock Options", "MCX") }
            val hasUsd = ch.pnlUsd != 0.0 || ch.todayPnlUsd != 0.0 || ch.categories.any { it in setOf("Forex", "Crypto") }
            val chSubtitle = buildList {
                if (ch.categories.isNotEmpty()) add(ch.categories.joinToString(", "))
                if (ch.groups.isNotEmpty()) add("Groups: ${ch.groups.joinToString(", ")}")
            }.joinToString(" • ")
            SectionCard(
                title = ch.channel,
                subtitle = chSubtitle.ifBlank { null },
                action = {
                    val decided = ch.targets + ch.stops
                    StatusPill(
                        text = if (decided > 0) "Win ${ch.winRate}%" else "No Decided",
                        bg = if (decided == 0) NavyCardElevated else if (ch.winRate >= 50.0) EmeraldContainer else AmberContainer,
                        fg = if (decided == 0) TextSecondary else if (ch.winRate >= 50.0) EmeraldAccent else AmberWarn
                    )
                }
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Signals: ${ch.total} (Today: ${ch.todayTotal})", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    Text("Triggered: ${ch.tradesTriggered}", style = MaterialTheme.typography.labelSmall, color = SignalBlue)
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        "TP1: ${ch.tp1Hits}  •  TP2: ${ch.tp2Hits}  •  TP3: ${ch.tp3Hits}  •  All TPs: ${ch.allTpHits}",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                        color = EmeraldAccent
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("TP→SL: ${ch.tpThenSlHits} • SL Only: ${ch.stops} • Pending: ${ch.pending}", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    Text("Today TP:${ch.todayTp} SL:${ch.todaySl}", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                }
                if (ch.breakevenCycles > 0) {
                    val tier = ch.breakevenConfidenceTier ?: ""
                    val scoreStr = ch.avgBreakevenConfidence?.let { "Avg Conf $it ($tier)" } ?: ""
                    Text(
                        text = "Breakeven Cycles: ${ch.breakevenCycles}${if (scoreStr.isNotEmpty()) " • $scoreStr" else ""}",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                        color = when (tier) {
                            "HIGH" -> EmeraldAccent
                            "MEDIUM" -> SignalBlue
                            else -> AmberWarn
                        }
                    )
                }
                HorizontalDivider(color = NavyBorder)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column {
                        Text("$basisLabel P&L (INR)", style = MaterialTheme.typography.labelMedium, color = TextSecondary)
                        Text(
                            if (!hasInr && ch.pnlInr == 0.0) "—" else formatPnl(ch.pnlInr, "INR"),
                            style = MaterialTheme.typography.titleMedium.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                            color = if (!hasInr && ch.pnlInr == 0.0) TextSecondary else if (ch.pnlInr >= 0.0) EmeraldAccent else CoralRed
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text("$basisLabel P&L (USD)", style = MaterialTheme.typography.labelMedium, color = TextSecondary)
                        Text(
                            if (!hasUsd && ch.pnlUsd == 0.0) "—" else formatPnl(ch.pnlUsd, "USD"),
                            style = MaterialTheme.typography.titleMedium.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                            color = if (!hasUsd && ch.pnlUsd == 0.0) TextSecondary else if (ch.pnlUsd >= 0.0) EmeraldAccent else CoralRed
                        )
                    }
                }
                Text(
                    text = "Avg: ${ch.avgEntryWinRate}% (${if (hasInr) formatPnl(ch.avgEntryPnlInr, "INR") else formatPnl(ch.avgEntryPnlUsd, "USD")}) • E1: ${ch.entry1WinRate}% (${if (hasInr) formatPnl(ch.entry1PnlInr, "INR") else formatPnl(ch.entry1PnlUsd, "USD")}) • E2: ${ch.entry2WinRate}% (${if (hasInr) formatPnl(ch.entry2PnlInr, "INR") else formatPnl(ch.entry2PnlUsd, "USD")})",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                    color = TextSecondary
                )
            }
        }
    }
}

@Composable
private fun ChannelGroupEditorDialog(
    initialGroup: ChannelGroupSummary?,
    availableChannelItems: List<ChannelDirectoryItem>,
    onDismiss: () -> Unit,
    onSave: (id: Long?, name: String, description: String, channels: List<String>) -> Unit,
    onDelete: (id: Long) -> Unit
) {
    var name by remember(initialGroup?.id) { mutableStateOf(initialGroup?.name ?: "") }
    var description by remember(initialGroup?.id) { mutableStateOf(initialGroup?.description ?: "") }
    var activeCategory by remember(initialGroup?.id) { mutableStateOf("") }
    var channelSearch by remember(initialGroup?.id) { mutableStateOf("") }
    var customChannel by remember(initialGroup?.id) { mutableStateOf("") }
    var selectedChannels by remember(initialGroup?.id) {
        mutableStateOf(initialGroup?.channels.orEmpty().toSet())
    }
    var customAdded by remember(initialGroup?.id) { mutableStateOf(listOf<String>()) }

    val allCandidateItems = remember(availableChannelItems, selectedChannels, customAdded) {
        val byKey = linkedMapOf<String, ChannelDirectoryItem>()
        for (it in availableChannelItems) {
            val clean = it.channel.trim()
            if (clean.isNotEmpty()) byKey[clean.lowercase(Locale.US)] = it
        }
        for (extra in (selectedChannels + customAdded)) {
            val clean = extra.trim()
            if (clean.isNotEmpty()) {
                val key = clean.lowercase(Locale.US)
                if (key !in byKey) byKey[key] = ChannelDirectoryItem(clean, emptyList(), 0)
            }
        }
        byKey.values.sortedBy { it.channel.lowercase(Locale.US) }
    }

    val categoryCounts = remember(allCandidateItems) {
        val counts = linkedMapOf<String, Int>()
        for (it in allCandidateItems) {
            val cats = it.categories.ifEmpty { listOf("Uncategorized") }
            for (c in cats) counts[c] = (counts[c] ?: 0) + 1
        }
        val preferred = listOf("Index Options", "Stock Options", "MCX", "Forex", "Crypto")
        (preferred.filter { it in counts } + counts.keys.filter { it !in preferred }.sorted()).map { it to (counts[it] ?: 0) }
    }

    val visibleItems = remember(allCandidateItems, activeCategory, channelSearch, selectedChannels) {
        val q = channelSearch.trim().lowercase(Locale.US)
        val selLower = selectedChannels.map { it.lowercase(Locale.US) }.toSet()
        allCandidateItems.filter { it ->
            val catOk = when (activeCategory) {
                "" -> true
                "__SELECTED__" -> it.channel.lowercase(Locale.US) in selLower
                else -> {
                    val cats = it.categories.ifEmpty { listOf("Uncategorized") }
                    cats.any { c -> c.equals(activeCategory, ignoreCase = true) }
                }
            }
            catOk && (q.isEmpty() || it.channel.lowercase(Locale.US).contains(q))
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (initialGroup == null) "Create Channel Group" else "Edit '${initialGroup.name}'")
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 500.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Group Name *") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("cg_dialog_name")
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Description (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("cg_dialog_desc")
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = customChannel,
                        onValueChange = { customChannel = it },
                        label = { Text("Add channel name") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("cg_dialog_custom_channel")
                    )
                    FilledTonalButton(
                        onClick = {
                            val clean = customChannel.trim()
                            if (clean.isNotEmpty()) {
                                customAdded = customAdded + clean
                                selectedChannels = selectedChannels + clean
                                customChannel = ""
                            }
                        }
                    ) {
                        Text("Add")
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterChip(
                        selected = activeCategory == "",
                        onClick = { activeCategory = "" },
                        label = { Text("All (${allCandidateItems.size})") }
                    )
                    categoryCounts.forEach { (cat, cnt) ->
                        FilterChip(
                            selected = activeCategory == cat,
                            onClick = { activeCategory = if (activeCategory == cat) "" else cat },
                            label = { Text("$cat ($cnt)") }
                        )
                    }
                    FilterChip(
                        selected = activeCategory == "__SELECTED__",
                        onClick = { activeCategory = if (activeCategory == "__SELECTED__") "" else "__SELECTED__" },
                        label = { Text("Selected (${selectedChannels.size})") }
                    )
                }
                OutlinedTextField(
                    value = channelSearch,
                    onValueChange = { channelSearch = it },
                    label = { Text("Filter channels (${visibleItems.size} shown • ${selectedChannels.size} selected)") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("cg_dialog_search")
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = {
                        selectedChannels = selectedChannels + visibleItems.map { it.channel }
                    }) {
                        Text("Select visible")
                    }
                    TextButton(onClick = {
                        val visLower = visibleItems.map { it.channel.lowercase(Locale.US) }.toSet()
                        selectedChannels = selectedChannels.filterNot { it.lowercase(Locale.US) in visLower }.toSet()
                    }) {
                        Text("Clear visible")
                    }
                    TextButton(onClick = { selectedChannels = emptySet() }) {
                        Text("Clear all")
                    }
                }
                if (visibleItems.isEmpty()) {
                    Text(
                        "No channels match the current category and search filter.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                } else {
                    visibleItems.forEach { item ->
                        val ch = item.channel
                        val isChecked = selectedChannels.any { it.equals(ch, ignoreCase = true) }
                        val meta = buildList {
                            if (item.categories.isNotEmpty()) add(item.categories.joinToString(", "))
                            if (item.signalCount > 0) add("${item.signalCount} sig")
                        }.joinToString(" • ")
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(NavyInput)
                                .clickable {
                                    selectedChannels = if (isChecked) {
                                        selectedChannels.filterNot { it.equals(ch, ignoreCase = true) }.toSet()
                                    } else {
                                        selectedChannels + ch
                                    }
                                }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = isChecked,
                                onCheckedChange = { checked ->
                                    selectedChannels = if (checked) {
                                        selectedChannels + ch
                                    } else {
                                        selectedChannels.filterNot { it.equals(ch, ignoreCase = true) }.toSet()
                                    }
                                }
                            )
                            Column {
                                Text(ch, style = MaterialTheme.typography.bodySmall)
                                if (meta.isNotEmpty()) {
                                    Text(meta, style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                                }
                            }
                        }
                    }
                }
                if (initialGroup != null) {
                    Text(
                        "Removing channels or deleting this group keeps all signal & trade history intact.",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary
                    )
                    OutlinedButton(
                        onClick = { onDelete(initialGroup.id) },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = CoralRed),
                        modifier = Modifier.fillMaxWidth().testTag("cg_dialog_delete")
                    ) {
                        Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Delete Group")
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmed = name.trim()
                    if (trimmed.isNotEmpty()) {
                        onSave(initialGroup?.id, trimmed, description.trim(), selectedChannels.toList())
                    }
                },
                enabled = name.trim().isNotEmpty(),
                modifier = Modifier.testTag("cg_dialog_save")
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun MarketDataTab(viewModel: MainViewModel) {
    val ctx = LocalContext.current
    val coverage by viewModel.marketCoverage.collectAsStateWithLifecycle()
    val usage by viewModel.twelveUsage.collectAsStateWithLifecycle()
    val apiHealth by viewModel.apiHealth.collectAsStateWithLifecycle()
    val instruments by viewModel.instrumentResults.collectAsStateWithLifecycle()
    val isBusy by viewModel.isBusy.collectAsStateWithLifecycle()

    var provider by remember { mutableStateOf("binance") }
    var symbol by remember { mutableStateOf("BTCUSDT") }
    var exchange by remember { mutableStateOf("NFO") }
    var interval by remember { mutableStateOf("1m") }
    var hoursBack by remember { mutableStateOf("2") }

    var searchQ by remember { mutableStateOf("") }
    var searchExch by remember { mutableStateOf("NFO") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Provider API Health & Rate-Limit Diagnostics
        item {
            SectionCard(
                title = "Provider API Health & Rate Limits",
                subtitle = "Live 24h status, rate-limit alerts, quota meters, and recent API errors.",
                action = {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        val (ovBg, ovFg) = when (apiHealth.overallStatus) {
                            "error" -> CoralContainer to CoralRed
                            "degraded" -> AmberContainer to AmberWarn
                            else -> EmeraldContainer to EmeraldAccent
                        }
                        StatusPill(apiHealth.overallStatus.uppercase(), ovBg, ovFg)
                        FilledTonalButton(
                            onClick = { viewModel.refreshApiHealth() },
                            modifier = Modifier.testTag("api_health_refresh")
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh API health", modifier = Modifier.size(16.dp))
                        }
                    }
                }
            ) {
                apiHealth.providers.forEachIndexed { idx, p ->
                    if (idx > 0) HorizontalDivider(color = NavyBorder)
                    val (pBg, pFg, pLbl) = when (p.status) {
                        "rate_limited" -> Triple(CoralContainer, CoralRed, "RATE LIMITED")
                        "error" -> Triple(CoralContainer, CoralRed, "ERROR")
                        "degraded" -> Triple(AmberContainer, AmberWarn, "DEGRADED")
                        "unconfigured" -> Triple(NavyCardElevated, TextSecondary, "UNCONFIGURED")
                        else -> Triple(EmeraldContainer, EmeraldAccent, "HEALTHY")
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(p.displayName, style = MaterialTheme.typography.titleSmall)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (p.activeSlot == "backup") {
                                    StatusPill("BACKUP ACTIVE", AmberContainer, AmberWarn)
                                } else if (p.backupConfigured) {
                                    StatusPill("BACKUP READY", EmeraldContainer, EmeraldAccent)
                                }
                                StatusPill(pLbl, pBg, pFg)
                            }
                        }
                        Text(
                            "24h Calls: ${p.calls24h} • Errors: ${p.errors24h} • Rate/Quota Hits: ${p.rateLimitHits24h}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                            color = TextSecondary
                        )
                        if (!p.failoverNote.isNullOrBlank()) {
                            Text(
                                p.failoverNote,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (p.activeSlot == "backup") AmberWarn else EmeraldAccent
                            )
                        }
                        if (!p.lastErrorMessage.isNullOrBlank()) {
                            Text(
                                "Last issue (${p.lastErrorCategory ?: "error"}${p.lastHttpCode?.let { " HTTP $it" } ?: ""} • ${formatShortTimestamp(p.lastErrorAt)}): ${p.lastErrorMessage}",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (p.status in setOf("error", "rate_limited")) CoralRed else AmberWarn
                            )
                        }
                    }
                }

                // Twelve Data & FYERS quota bars
                if (usage.isNotEmpty()) {
                    HorizontalDivider(color = NavyBorder)
                    val minUsed = usage["minute_used"] ?: 0.0
                    val minAllow = (usage["minute_allowance"] ?: 8.0).coerceAtLeast(1.0)
                    val dayUsed = usage["daily_used"] ?: 0.0
                    val dayAllow = (usage["daily_allowance"] ?: 800.0).coerceAtLeast(1.0)
                    val minPct = (minUsed / minAllow).toFloat().coerceIn(0f, 1f)
                    val dayPct = (dayUsed / dayAllow).toFloat().coerceIn(0f, 1f)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "Twelve Data Minute Quota: ${minUsed.toInt()} / ${minAllow.toInt()} credits",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (minPct >= 0.9f) CoralRed else TextSecondary
                        )
                        LinearProgressIndicator(
                            progress = { minPct },
                            modifier = Modifier.fillMaxWidth(),
                            color = if (minPct >= 0.9f) CoralRed else if (minPct >= 0.7f) AmberWarn else EmeraldAccent
                        )
                        Text(
                            "Twelve Data Daily Quota: ${dayUsed.toInt()} / ${dayAllow.toInt()} credits",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (dayPct >= 0.9f) CoralRed else TextSecondary
                        )
                        LinearProgressIndicator(
                            progress = { dayPct },
                            modifier = Modifier.fillMaxWidth(),
                            color = if (dayPct >= 0.9f) CoralRed else if (dayPct >= 0.75f) AmberWarn else SignalBlue
                        )
                    }
                }
                val aoUsage = apiHealth.angelOneUsage
                val aoCalls24h = apiHealth.providers.firstOrNull { it.provider == "angel_one" }?.calls24h ?: 0
                if ((aoUsage["configured_keys"] ?: 0.0) > 0.0 || (aoUsage["daily_used"] ?: 0.0) > 0.0 || aoCalls24h > 0) {
                    HorizontalDivider(color = NavyBorder)
                    val aMinUsed = aoUsage["minute_used"] ?: 0.0
                    val aMinAllow = (aoUsage["minute_allowance"] ?: 120.0).coerceAtLeast(1.0)
                    val aDayUsed = aoUsage["daily_used"] ?: 0.0
                    val aDayAllow = (aoUsage["daily_allowance"] ?: 5_000.0).coerceAtLeast(1.0)
                    val aMinPct = (aMinUsed / aMinAllow).toFloat().coerceIn(0f, 1f)
                    val aDayPct = (aDayUsed / aDayAllow).toFloat().coerceIn(0f, 1f)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "Angel One Minute Guard: ${aMinUsed.toInt()} / ${aMinAllow.toInt()} req/min",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (aMinPct >= 0.9f) CoralRed else TextSecondary
                        )
                        LinearProgressIndicator(
                            progress = { aMinPct },
                            modifier = Modifier.fillMaxWidth(),
                            color = if (aMinPct >= 0.9f) CoralRed else if (aMinPct >= 0.7f) AmberWarn else EmeraldAccent
                        )
                        Text(
                            "Angel One Daily Requests: ${aDayUsed.toInt()} / ${aDayAllow.toInt()} req",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (aDayPct >= 0.9f) CoralRed else TextSecondary
                        )
                        LinearProgressIndicator(
                            progress = { aDayPct },
                            modifier = Modifier.fillMaxWidth(),
                            color = if (aDayPct >= 0.9f) CoralRed else if (aDayPct >= 0.75f) AmberWarn else SignalBlue
                        )
                    }
                }
                val fUsage = apiHealth.fyersUsage
                if ((fUsage["configured_keys"] ?: 0.0) > 0.0 || (fUsage["daily_used"] ?: 0.0) > 0.0) {
                    HorizontalDivider(color = NavyBorder)
                    val fMinUsed = fUsage["minute_used"] ?: 0.0
                    val fMinAllow = (fUsage["minute_allowance"] ?: 45.0).coerceAtLeast(1.0)
                    val fDayUsed = fUsage["daily_used"] ?: 0.0
                    val fDayAllow = (fUsage["daily_allowance"] ?: 10_000.0).coerceAtLeast(1.0)
                    val fMinPct = (fMinUsed / fMinAllow).toFloat().coerceIn(0f, 1f)
                    val fDayPct = (fDayUsed / fDayAllow).toFloat().coerceIn(0f, 1f)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "FYERS Minute Guard: ${fMinUsed.toInt()} / ${fMinAllow.toInt()} req/min",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (fMinPct >= 0.9f) CoralRed else TextSecondary
                        )
                        LinearProgressIndicator(
                            progress = { fMinPct },
                            modifier = Modifier.fillMaxWidth(),
                            color = if (fMinPct >= 0.9f) CoralRed else if (fMinPct >= 0.7f) AmberWarn else EmeraldAccent
                        )
                        Text(
                            "FYERS Daily Requests: ${fDayUsed.toInt()} / ${fDayAllow.toInt()} req",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (fDayPct >= 0.9f) CoralRed else TextSecondary
                        )
                        LinearProgressIndicator(
                            progress = { fDayPct },
                            modifier = Modifier.fillMaxWidth(),
                            color = if (fDayPct >= 0.9f) CoralRed else if (fDayPct >= 0.75f) AmberWarn else SignalBlue
                        )
                    }
                }

                // Recent API Incidents
                if (apiHealth.recentIncidents.isNotEmpty()) {
                    HorizontalDivider(color = NavyBorder)
                    Text("Recent API Issues (${apiHealth.recentIncidents.size})", style = MaterialTheme.typography.titleSmall, color = AmberWarn)
                    apiHealth.recentIncidents.take(8).forEach { inc ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(NavyInput)
                                .padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(
                                    "${inc.provider.uppercase()} • ${inc.errorCategory}${inc.httpCode?.let { " ($it)" } ?: ""}",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                    color = if (inc.errorCategory in setOf("rate_limited", "quota_exceeded", "auth_error")) CoralRed else AmberWarn
                                )
                                Text(formatShortTimestamp(inc.requestedAt), style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                            }
                            Text(
                                inc.error ?: inc.endpoint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        }

        item {
            SectionCard(
                title = "Download Historical Candles",
                subtitle = "Fetch OHLC bars directly into the local Room cache."
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf("binance" to "Binance", "twelve_data" to "Twelve Data", "angel_one" to "Angel One", "fyers" to "FYERS").forEach { (id, lbl) ->
                        FilterChip(
                            selected = provider == id,
                            onClick = {
                                provider = id
                                when (id) {
                                    "binance" -> { symbol = "BTCUSDT"; interval = "1m" }
                                    "twelve_data" -> { symbol = "XAU/USD"; interval = "1min" }
                                    "angel_one" -> { symbol = ""; interval = "ONE_MINUTE"; exchange = "NFO" }
                                    "fyers" -> { symbol = "NSE:NIFTY50-INDEX"; interval = "1" }
                                }
                            },
                            label = { Text(lbl) },
                            modifier = Modifier.testTag("market_provider_$id")
                        )
                    }
                }

                OutlinedTextField(
                    value = symbol,
                    onValueChange = { symbol = it },
                    label = {
                        Text(
                            when (provider) {
                                "angel_one" -> "Contract Token (from search below)"
                                "fyers" -> "FYERS Symbol (e.g. NSE:NIFTY50-INDEX)"
                                else -> "Symbol (e.g. BTCUSDT or XAU/USD)"
                            }
                        )
                    },
                    modifier = Modifier.fillMaxWidth().testTag("market_symbol_input"),
                    singleLine = true
                )
                if (provider == "angel_one") {
                    OutlinedTextField(
                        value = exchange,
                        onValueChange = { exchange = it.uppercase() },
                        label = { Text("Exchange Segment (NFO, MCX, BFO, NSE)") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = interval,
                        onValueChange = { interval = it },
                        label = { Text("Interval") },
                        modifier = Modifier.weight(1f),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = hoursBack,
                        onValueChange = { hoursBack = it },
                        label = { Text("Hours Back") },
                        modifier = Modifier.weight(1f),
                        singleLine = true
                    )
                }
                Button(
                    onClick = {
                        val end = Instant.now()
                        val hrs = (hoursBack.toLongOrNull() ?: 2L).coerceIn(1L, 168L)
                        val start = end.minus(hrs, ChronoUnit.HOURS)
                        viewModel.downloadCandles(provider, symbol.trim(), exchange.trim(), interval.trim(), start.toString(), end.toString())
                    },
                    enabled = !isBusy && symbol.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().testTag("market_download_button")
                ) {
                    Icon(Icons.Default.Download, contentDescription = "Download candles", modifier = Modifier.size(18.dp))
                    Text(" Download Range")
                }

                if (usage.isNotEmpty()) {
                    Text(
                        "Twelve Data Credits — Today: ${usage["daily_used"]?.toInt() ?: 0}/${usage["daily_allowance"]?.toInt() ?: 800} • Minute: ${usage["minute_used"]?.toInt() ?: 0}/${usage["minute_allowance"]?.toInt() ?: 8}",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary
                    )
                }
            }
        }

        item {
            SectionCard(
                title = "Local Candle Cache Coverage (${coverage.size})",
                action = {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (coverage.isNotEmpty()) {
                            FilledTonalButton(
                                onClick = {
                                    viewModel.exportCsvToCache("candles") { file ->
                                        shareLocalFile(ctx, file, "text/csv")
                                    }
                                },
                                modifier = Modifier.testTag("export_all_candles_csv")
                            ) {
                                Icon(Icons.Default.Share, contentDescription = "Export all candles CSV", modifier = Modifier.size(16.dp))
                                Text(" CSV")
                            }
                        }
                        FilledTonalButton(onClick = { viewModel.refreshMarketData() }) {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh coverage", modifier = Modifier.size(16.dp))
                        }
                    }
                }
            ) {
                if (coverage.isEmpty()) {
                    Text("No cached candles yet.", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                } else {
                    coverage.forEachIndexed { idx, row ->
                        if (idx > 0) HorizontalDivider(color = NavyBorder)
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("${row.provider} • ${row.symbol} (${row.interval})", style = MaterialTheme.typography.titleSmall)
                                Text(
                                    "${row.candles} bars • ${formatShortTimestamp(row.earliest)} → ${formatShortTimestamp(row.latest)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextSecondary
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = {
                                        viewModel.exportCsvToCache("candles", row.provider, row.rawSymbol, row.interval) { file ->
                                            shareLocalFile(ctx, file, "text/csv")
                                        }
                                    },
                                    modifier = Modifier.testTag("export_cache_${row.provider}_${row.rawSymbol}")
                                ) {
                                    Icon(Icons.Default.Share, contentDescription = "Export candles CSV", tint = SignalBlue)
                                }
                                IconButton(
                                    onClick = { viewModel.deleteCache(row.provider, row.symbol) },
                                    modifier = Modifier.testTag("delete_cache_${row.provider}_${row.symbol}")
                                ) {
                                    Icon(Icons.Default.Delete, contentDescription = "Delete cached candles", tint = CoralRed)
                                }
                            }
                        }
                    }
                }
            }
        }

        item {
            SectionCard(
                title = "Angel One Instrument Search",
                subtitle = "Search downloaded OpenAPIScripMaster contracts by symbol or token."
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = searchQ,
                        onValueChange = { searchQ = it },
                        label = { Text("Query (e.g. NIFTY)") },
                        modifier = Modifier.weight(1.4f),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = searchExch,
                        onValueChange = { searchExch = it.uppercase() },
                        label = { Text("Exch") },
                        modifier = Modifier.weight(0.7f),
                        singleLine = true
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { viewModel.searchInstruments(searchQ, searchExch) },
                        modifier = Modifier.weight(1f).testTag("angel_search_button")
                    ) {
                        Icon(Icons.Default.Search, contentDescription = "Search instruments", modifier = Modifier.size(16.dp))
                        Text(" Search")
                    }
                    FilledTonalButton(
                        onClick = { viewModel.refreshAngelMaster() },
                        enabled = !isBusy,
                        modifier = Modifier.weight(1f).testTag("angel_refresh_master_market")
                    ) {
                        Text("Refresh Master")
                    }
                }
                instruments.take(25).forEach { inst ->
                    HorizontalDivider(color = NavyBorder)
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(inst.tradingSymbol, style = MaterialTheme.typography.titleSmall)
                            Text(
                                "${inst.exchangeSegment} • Token: ${inst.instrumentToken} • Lot: ${inst.lotSize?.toInt() ?: 0}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary
                            )
                        }
                        FilledTonalButton(onClick = {
                            provider = "angel_one"
                            symbol = inst.instrumentToken
                            exchange = inst.exchangeSegment
                        }) {
                            Text("Use")
                        }
                    }
                }
            }
        }
    }
}
