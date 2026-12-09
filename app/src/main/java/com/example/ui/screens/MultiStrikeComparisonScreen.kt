package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CompareArrows
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.domain.parser.DefaultRulesEngine
import com.example.domain.verification.MultiStrikeComparisonRow
import com.example.domain.verification.SignalLifecyclePolicy
import com.example.ui.components.MicroBadge
import com.example.ui.components.StatusPill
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
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MultiStrikeComparisonScreen(viewModel: MainViewModel) {
    val candidates by viewModel.multiStrikeCandidates.collectAsStateWithLifecycle()
    val channels by viewModel.multiStrikeChannels.collectAsStateWithLifecycle()
    val selectedChannel by viewModel.multiStrikeChannel.collectAsStateWithLifecycle()
    val selectedDate by viewModel.multiStrikeDate.collectAsStateWithLifecycle()
    val selectedSignalId by viewModel.multiStrikeSelectedSignalId.collectAsStateWithLifecycle()
    val setup by viewModel.multiStrikeSetup.collectAsStateWithLifecycle()
    val busy by viewModel.multiStrikeBusy.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        viewModel.refreshMultiStrikeCandidates()
    }

    var channelMenuOpen by remember { mutableStateOf(false) }
    var signalMenuOpen by remember { mutableStateOf(false) }
    var customDateInput by remember(selectedDate) { mutableStateOf(selectedDate) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp)
            .testTag("multistrike_screen"),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Multi-Strike Comparison",
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    color = TextPrimary
                )
                Text(
                    text = "Simulate same-timestamp entry across 6 ITM/OTM strikes (separate from primary signal P&L)",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            }
        }

        // Step 1: Channel -> Date -> Signal Selection Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = NavyCard),
                border = BorderStroke(1.dp, NavyBorder),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("1. Select Channel, Date & Option Signal", style = MaterialTheme.typography.titleSmall)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            OutlinedButton(
                                onClick = { channelMenuOpen = true },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = selectedChannel.ifBlank { "All Channels" },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            DropdownMenu(
                                expanded = channelMenuOpen,
                                onDismissRequest = { channelMenuOpen = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text("All Channels") },
                                    onClick = {
                                        channelMenuOpen = false
                                        viewModel.selectMultiStrikeChannel("")
                                    }
                                )
                                channels.forEach { ch ->
                                    DropdownMenuItem(
                                        text = { Text(ch) },
                                        onClick = {
                                            channelMenuOpen = false
                                            viewModel.selectMultiStrikeChannel(ch)
                                        }
                                    )
                                }
                            }
                        }

                        val todayIso = SignalLifecyclePolicy.todayIst().toString()
                        FilterChip(
                            selected = selectedDate == todayIso,
                            onClick = {
                                val next = if (selectedDate == todayIso) "" else todayIso
                                viewModel.selectMultiStrikeDate(next)
                            },
                            label = { Text("Today") }
                        )
                        FilterChip(
                            selected = selectedDate.isBlank(),
                            onClick = { viewModel.selectMultiStrikeDate("") },
                            label = { Text("All Dates") }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = customDateInput,
                            onValueChange = { customDateInput = it },
                            label = { Text("Date (yyyy-MM-dd)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedButton(onClick = { viewModel.selectMultiStrikeDate(customDateInput.trim()) }) {
                            Text("Filter Date")
                        }
                    }

                    Box(modifier = Modifier.fillMaxWidth()) {
                        val activeCand = candidates.firstOrNull { it.row.id == selectedSignalId }
                        OutlinedButton(
                            onClick = { signalMenuOpen = true },
                            enabled = candidates.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth().testTag("multistrike_signal_picker")
                        ) {
                            val lbl = if (activeCand != null) {
                                val r = activeCand.row
                                val strikeStr = r.strikePrice?.let { DefaultRulesEngine.formatG(it) } ?: "?"
                                "#${r.id} ${r.symbol ?: ""} $strikeStr ${r.optionType ?: ""} (${formatShortTimestamp(r.notificationTime)})"
                            } else if (candidates.isEmpty()) {
                                "No option signals match filter"
                            } else {
                                "Pick an Option Signal (${candidates.size})"
                            }
                            Text(lbl, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        DropdownMenu(
                            expanded = signalMenuOpen,
                            onDismissRequest = { signalMenuOpen = false }
                        ) {
                            candidates.take(40).forEach { sig ->
                                val r = sig.row
                                val strikeStr = r.strikePrice?.let { DefaultRulesEngine.formatG(it) } ?: "?"
                                val dteTxt = sig.dteLabel?.let { " [$it]" } ?: ""
                                DropdownMenuItem(
                                    text = {
                                        Text("#${r.id} ${r.symbol ?: ""} $strikeStr ${r.optionType ?: ""}$dteTxt • ${r.channel ?: ""} • ${formatShortTimestamp(r.notificationTime)}")
                                    },
                                    onClick = {
                                        signalMenuOpen = false
                                        viewModel.selectMultiStrikeSignal(r.id)
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        val activeSetup = setup
        if (activeSetup != null) {
            // Selected Signal Metadata + DTE + Lot Size Card
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = NavyCardElevated),
                    border = BorderStroke(1.dp, if (activeSetup.isExpired) CoralRed.copy(alpha = 0.55f) else NavyBorderActive),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${activeSetup.symbol} ${activeSetup.signalStrikePrice?.let { DefaultRulesEngine.formatG(it) } ?: ""} ${activeSetup.optionType} (${activeSetup.direction})",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                    color = TextPrimary
                                )
                                Text(
                                    text = "${activeSetup.channel} • Entry Ts ${formatShortTimestamp(activeSetup.entryTimestamp)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextSecondary
                                )
                            }
                            activeSetup.dteLabel?.let { lbl ->
                                val (bg, fg) = when {
                                    activeSetup.isExpired -> CoralContainer to CoralRed
                                    (activeSetup.dteDays ?: 99L) == 0L -> AmberContainer to AmberWarn
                                    else -> SignalBlueContainer to SignalBlue
                                }
                                StatusPill(lbl, bg, fg)
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            MicroBadge("Exp ${activeSetup.expiryDate ?: "—"}", NavyWell, TextPrimary)
                            MicroBadge("Step ${DefaultRulesEngine.formatG(activeSetup.strikeStep)}", NavyWell, SignalBlue)
                            MicroBadge(
                                "Lot ${DefaultRulesEngine.formatG(activeSetup.lotSize)} (${activeSetup.lotSizeSource})",
                                if (activeSetup.lotSizeSource == "fallback_default") AmberContainer else NavyWell,
                                if (activeSetup.lotSizeSource == "fallback_default") AmberWarn else EmeraldAccent
                            )
                            activeSetup.referenceEntryPrice?.let {
                                MicroBadge("Ref Entry ${DefaultRulesEngine.formatG(it)}", NavyWell, TextPrimary)
                            }
                        }

                        if (activeSetup.isExpired || !activeSetup.expiredNotice.isNullOrBlank()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(CoralContainer.copy(alpha = 0.45f))
                                    .border(1.dp, CoralRed.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                                    .padding(10.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Default.Lock, contentDescription = "Locked", tint = CoralRed)
                                Text(
                                    text = activeSetup.expiredNotice ?: "Contract expired — strike selection and fresh candle fetches are locked.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = CoralRed
                                )
                            }
                        }
                    }
                }
            }

            // Step 2: 6-Bucket Strike Ladder + Manual Override Controls
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = NavyCard),
                    border = BorderStroke(1.dp, NavyBorder),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("2. 6-Bucket Strike Ladder (${activeSetup.optionType})", style = MaterialTheme.typography.titleSmall)
                            if (activeSetup.canEditStrikes) {
                                OutlinedButton(onClick = { viewModel.resetMultiStrikeOverrides() }) {
                                    Text("Reset Default")
                                }
                            }
                        }

                        activeSetup.defaultLadder.forEach { slot ->
                            var menuExpanded by remember { mutableStateOf(false) }
                            val isItm = slot.bucket.group == "ITM"
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(NavyInput)
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    MicroBadge(
                                        slot.bucket.code,
                                        if (isItm) EmeraldContainer else SignalBlueContainer,
                                        if (isItm) EmeraldAccent else SignalBlue
                                    )
                                    Column {
                                        Text(
                                            slot.bucket.label,
                                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                            color = TextPrimary
                                        )
                                        if (slot.isOverridden) {
                                            Text(
                                                "Default: ${DefaultRulesEngine.formatG(slot.defaultStrike)}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = AmberWarn
                                            )
                                        }
                                    }
                                }
                                Box {
                                    OutlinedButton(
                                        onClick = { menuExpanded = true },
                                        enabled = activeSetup.canEditStrikes
                                    ) {
                                        Text(
                                            text = DefaultRulesEngine.formatG(slot.selectedStrike),
                                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = MonoFontFamily)
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = menuExpanded,
                                        onDismissRequest = { menuExpanded = false }
                                    ) {
                                        activeSetup.availableStrikes.forEach { strikeOption ->
                                            DropdownMenuItem(
                                                text = { Text("${DefaultRulesEngine.formatG(strikeOption)} ${activeSetup.optionType}") },
                                                onClick = {
                                                    menuExpanded = false
                                                    viewModel.overrideMultiStrikeBucket(slot.bucket.code, strikeOption)
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = { viewModel.runMultiStrikeComparison(fetchMissingPreExpiry = activeSetup.canEditStrikes) },
                                enabled = !busy && activeSetup.canEditStrikes,
                                modifier = Modifier.weight(1f).testTag("multistrike_compare_btn")
                            ) {
                                Icon(Icons.Default.CompareArrows, contentDescription = "Fetch & Compare")
                                Text(if (busy) " Comparing..." else " Fetch 1m Candles & Compare")
                            }
                            OutlinedButton(
                                onClick = { viewModel.runMultiStrikeComparison(fetchMissingPreExpiry = false) },
                                enabled = !busy
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = "Recalculate")
                                Text(" Recalc")
                            }
                        }
                    }
                }
            }

            // Step 3: Same-Timestamp Side-by-Side Comparison Results
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = NavyCard),
                    border = BorderStroke(1.dp, NavyBorder),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "3. Same-Timestamp Simulation Results (${formatShortTimestamp(activeSetup.entryTimestamp)})",
                            style = MaterialTheme.typography.titleSmall
                        )

                        activeSetup.rows.forEach { row ->
                            MultiStrikeResultCard(row = row)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MultiStrikeResultCard(row: MultiStrikeComparisonRow) {
    val pnl = row.simulatedPnlAmount
    val pnlColor = when {
        pnl == null -> TextSecondary
        pnl >= 0.0 -> EmeraldAccent
        else -> CoralRed
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(NavyWell)
            .border(1.dp, NavyBorder, RoundedCornerShape(10.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                MicroBadge(
                    "${row.bucketLabel} (${row.bucketCode})",
                    if (row.bucketGroup == "ITM") EmeraldContainer else SignalBlueContainer,
                    if (row.bucketGroup == "ITM") EmeraldAccent else SignalBlue
                )
                Text(
                    text = DefaultRulesEngine.formatG(row.strikePrice),
                    style = MaterialTheme.typography.titleSmall.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                    color = TextPrimary
                )
                if (row.isOverridden) {
                    MicroBadge("MOD", AmberContainer, AmberWarn)
                }
            }
            Text(
                text = if (pnl != null) {
                    val retStr = row.simulatedReturnPct?.let { " (${String.format(Locale.US, "%+.2f%%", it)})" } ?: ""
                    "${formatPnl(pnl, "INR")}$retStr"
                } else {
                    row.status
                },
                style = MaterialTheme.typography.labelMedium.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.Bold),
                color = pnlColor
            )
        }

        if (!row.contractSymbol.isNullOrBlank()) {
            Text(
                text = "${row.contractSymbol} • Lot ${DefaultRulesEngine.formatG(row.lotSize)} (${row.lotSizeSource}) • ${row.candleCount} bars",
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontSize = 10.sp),
                color = TextMuted
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            MetricMiniCol("Entry Prem", row.entryPremium?.let { DefaultRulesEngine.formatG(it) } ?: "—")
            MetricMiniCol("Est Capital", row.estimatedLotCapital?.let { "₹${DefaultRulesEngine.formatG(it)}" } ?: "—")
            MetricMiniCol(
                "MFE",
                if (row.mfePoints != null) "+${DefaultRulesEngine.formatG(row.mfePoints)} (${row.mfePct ?: 0.0}%)" else "—",
                EmeraldAccent
            )
            MetricMiniCol(
                "MAE",
                if (row.maePoints != null) "${DefaultRulesEngine.formatG(row.maePoints)} (${row.maePct ?: 0.0}%)" else "—",
                CoralRed
            )
            MetricMiniCol(
                "Last / Pts",
                if (row.lastPrice != null && row.simulatedPnlPoints != null) {
                    "${DefaultRulesEngine.formatG(row.lastPrice)} (${if (row.simulatedPnlPoints >= 0) "+" else ""}${DefaultRulesEngine.formatG(row.simulatedPnlPoints)})"
                } else "—"
            )
        }

        if (!row.note.isNullOrBlank()) {
            Text(
                text = row.note,
                style = MaterialTheme.typography.labelSmall,
                color = AmberWarn
            )
        }
    }
}

@Composable
private fun MetricMiniCol(label: String, value: String, valueColor: androidx.compose.ui.graphics.Color = TextPrimary) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp), color = TextMuted)
        Text(
            value,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.SemiBold),
            color = valueColor
        )
    }
}
