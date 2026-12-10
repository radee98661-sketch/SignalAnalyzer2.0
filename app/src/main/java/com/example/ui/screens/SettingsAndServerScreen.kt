package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.VpnLock
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.domain.model.DefaultSlCategoryRule
import com.example.domain.model.DefaultSlSymbolRule
import com.example.domain.parser.DefaultRulesEngine
import com.example.service.NetworkUtils
import com.example.ui.components.BackgroundHealthCard
import com.example.ui.components.QrCodeCard
import com.example.ui.components.SectionCard
import com.example.ui.components.StatusPill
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
import com.example.ui.theme.NavyBorderActive
import com.example.ui.theme.NavyCardElevated
import com.example.ui.theme.NavyInput
import com.example.ui.theme.NavyWell
import com.example.ui.theme.SignalBlue
import com.example.ui.theme.SignalBlueContainer
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.viewmodel.MainViewModel

@Composable
fun SettingsAndServerScreen(
    viewModel: MainViewModel,
    onRequestNotificationPermission: (() -> Unit) -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("Server & LAN", "Settings & Rules", "Reports & Logs")

    Column(modifier = Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = selectedTab) {
            tabs.forEachIndexed { idx, title ->
                Tab(
                    selected = selectedTab == idx,
                    onClick = { selectedTab = idx },
                    text = { Text(title) },
                    modifier = Modifier.testTag("settings_tab_$idx")
                )
            }
        }
        when (selectedTab) {
            0 -> ServerLanTab(viewModel, onRequestNotificationPermission)
            1 -> SettingsAndRulesTab(viewModel)
            else -> ReportsImportLogsTab(viewModel)
        }
    }
}

@Composable
private fun ServerLanTab(
    viewModel: MainViewModel,
    onRequestNotificationPermission: (() -> Unit) -> Unit
) {
    val ctx = LocalContext.current
    val status by viewModel.serviceStatus.collectAsStateWithLifecycle()
    val bgHealth by viewModel.backgroundHealth.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val lanToken by viewModel.lanToken.collectAsStateWithLifecycle()
    val lanNetwork by viewModel.lanNetwork.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        viewModel.refreshBackgroundHealth()
        viewModel.refreshLanNetwork()
    }

    var portText by remember { mutableStateOf("8765") }
    LaunchedEffect(settings) {
        settings["lan_port"]?.takeIf { it.isNotBlank() }?.let { portText = it }
    }
    val portInt = (portText.toIntOrNull() ?: 8765).coerceIn(1024, 65535)
    val effectivePort = if (status.running && status.lanDashboardEnabled) status.port else portInt
    val liveLanIp = if (status.running && status.lanIp != "127.0.0.1") status.lanIp else lanNetwork.primaryIp
    val liveIface = if (status.running && status.lanInterfaceName != null) status.lanInterfaceName else lanNetwork.interfaceName
    val liveAllIps = if (status.running && status.allLanIps.isNotEmpty()) status.allLanIps else lanNetwork.allLanIps
    val liveOnWifi = if (status.running) status.onWifi else lanNetwork.onWifi
    val liveVpnActive = if (status.running) status.vpnActive else lanNetwork.vpnActive
    val liveVpnDetail = if (status.running) status.vpnDetail else lanNetwork.vpnDetail
    val liveLanUrl = "http://$liveLanIp:$effectivePort"
    val ignoringBattery = remember(status.running, bgHealth.ignoringBatteryOptimizations) {
        NetworkUtils.isIgnoringBatteryOptimizations(ctx)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            SectionCard(
                title = "Dedicated Processing & Embedded LAN Server",
                subtitle = "Runs inside a foreground dataSync service. Enabled by default and persisted across app restarts and updates.",
                action = {
                    StatusPill(
                        text = if (status.running) "ACTIVE" else "STOPPED",
                        bg = if (status.running) EmeraldContainer else AmberContainer,
                        fg = if (status.running) EmeraldAccent else AmberWarn
                    )
                }
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Dedicated Processing Mode", style = MaterialTheme.typography.titleSmall)
                        Text("10-second verification scheduler + automatic Apps Script sync loop", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    }
                    Switch(
                        checked = status.dedicatedProcessingEnabled,
                        onCheckedChange = { enable ->
                            onRequestNotificationPermission {
                                viewModel.updateServiceState(enable, status.lanDashboardEnabled, portInt)
                            }
                        },
                        modifier = Modifier.testTag("toggle_dedicated_processing")
                    )
                }

                HorizontalDivider(color = NavyBorder)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("LAN Browser Dashboard (Wi-Fi)", style = MaterialTheme.typography.titleSmall)
                        Text("Binds 0.0.0.0:$portInt — allows RFC1918 private LAN browsers only", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    }
                    Switch(
                        checked = status.lanDashboardEnabled,
                        onCheckedChange = { enable ->
                            onRequestNotificationPermission {
                                viewModel.updateServiceState(status.dedicatedProcessingEnabled, enable, portInt)
                            }
                        },
                        modifier = Modifier.testTag("toggle_lan_dashboard")
                    )
                }

                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                    label = { Text("LAN Server Port (1024–65535)") },
                    modifier = Modifier.fillMaxWidth().testTag("lan_port_input"),
                    singleLine = true
                )

                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = NavyCardElevated,
                    border = BorderStroke(1.dp, if (status.lanDashboardEnabled && liveLanIp != "127.0.0.1") EmeraldAccent.copy(alpha = 0.45f) else NavyBorder),
                    modifier = Modifier.fillMaxWidth().testTag("live_lan_url_card")
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    Icons.Default.Lan,
                                    contentDescription = "Live LAN address",
                                    tint = if (liveLanIp != "127.0.0.1") EmeraldAccent else AmberWarn,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = if (liveIface != null) "Live LAN URL ($liveIface)" else "Live LAN URL",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = TextSecondary
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = {
                                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        cm?.setPrimaryClip(ClipData.newPlainText("LAN URL", liveLanUrl))
                                        viewModel.setStatusMessage("Copied $liveLanUrl")
                                    },
                                    modifier = Modifier.testTag("copy_live_lan_url_button")
                                ) {
                                    Icon(
                                        Icons.Default.ContentCopy,
                                        contentDescription = "Copy live LAN URL",
                                        tint = SignalBlue,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        val fresh = viewModel.refreshLanNetwork()
                                        val vpnNote = if (fresh.vpnActive) " • VPN active" else ""
                                        viewModel.setStatusMessage("LAN IP: http://${fresh.primaryIp}:$effectivePort$vpnNote")
                                    },
                                    modifier = Modifier.testTag("refresh_live_lan_ip_button")
                                ) {
                                    Icon(
                                        Icons.Default.Refresh,
                                        contentDescription = "Refresh LAN IP",
                                        tint = TextSecondary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                        Text(
                            text = liveLanUrl,
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontFamily = MonoFontFamily,
                                fontWeight = FontWeight.SemiBold
                            ),
                            color = if (liveLanIp != "127.0.0.1") EmeraldAccent else AmberWarn,
                            modifier = Modifier.testTag("live_lan_url_text")
                        )
                        val extraIps = liveAllIps.filter { it.second != liveLanIp }
                        if (extraIps.isNotEmpty()) {
                            Text(
                                text = "Other LAN IPs: " + extraIps.joinToString(" • ") { (iface, ip) -> "$iface: http://$ip:$effectivePort" },
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                color = TextSecondary
                            )
                        }
                    }
                }

                AnimatedVisibility(visible = liveVpnActive) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = AmberContainer,
                        border = BorderStroke(1.dp, AmberWarn.copy(alpha = 0.6f)),
                        modifier = Modifier.fillMaxWidth().testTag("active_vpn_warning_banner")
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                Icons.Default.VpnLock,
                                contentDescription = "Active VPN warning",
                                tint = AmberWarn,
                                modifier = Modifier.size(20.dp)
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "Active VPN / Local VPN Tunnel Detected",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = AmberWarn
                                )
                                Text(
                                    text = "${liveVpnDetail ?: "VPN tunnel active"}. VPNs and local VPN ad-blockers/firewalls can block Wi-Fi LAN browsers (ERR_CONNECTION_TIMED_OUT). Pause the VPN or allow Local LAN / exclude Signal Analyzer.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }

                AnimatedVisibility(visible = status.lanDashboardEnabled && (!liveOnWifi || liveLanIp == "127.0.0.1")) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = CoralContainer,
                        border = BorderStroke(1.dp, CoralRed.copy(alpha = 0.55f)),
                        modifier = Modifier.fillMaxWidth().testTag("no_wifi_lan_warning_banner")
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                Icons.Default.WifiOff,
                                contentDescription = "No Wi-Fi LAN connection",
                                tint = CoralRed,
                                modifier = Modifier.size(20.dp)
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "No Wi-Fi LAN Address Detected",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = CoralRed
                                )
                                Text(
                                    text = "Connect this phone and your desktop to the same Wi-Fi network so the LAN dashboard gets a reachable 192.168.x.x / 10.x.x.x address.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }

                Text(
                    "Status: ${if (status.running) "Running on ${status.bindHost}:${status.port}" else "Idle (local-only mode)"} • WS Clients: ${status.activeWsClients}",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                    color = SignalBlue
                )
                if (status.lastHeartbeatAt != null) {
                    Text(
                        "Last watchdog heartbeat: ${formatShortTimestamp(status.lastHeartbeatAt)}" +
                            if (status.isSchedulerBusy) " • Verifying signals…" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = EmeraldAccent
                    )
                }
                if (status.lastSchedulerTickAt != null) {
                    val durSuffix = if (status.lastTickDurationMs > 0L) " (${status.lastTickDurationMs}ms)" else ""
                    Text(
                        "Last scheduler tick: ${formatShortTimestamp(status.lastSchedulerTickAt)}$durSuffix",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary
                    )
                }
                if (status.lastError != null) {
                    Text("Error: ${status.lastError}", style = MaterialTheme.typography.bodySmall, color = CoralRed)
                }
            }
        }

        item {
            BackgroundHealthCard(
                snapshot = bgHealth,
                isServiceRunning = status.running,
                onRefresh = { viewModel.refreshBackgroundHealth() },
                onClearHistory = { viewModel.clearBackgroundHealthHistory() }
            )
        }

        item {
            QrCodeCard(
                url = liveLanUrl,
                bearerToken = lanToken,
                onRotateToken = { viewModel.rotateLanToken() },
                onCopiedMessage = { viewModel.setStatusMessage(it) }
            )
        }

        item {
            SectionCard(
                title = "Security & Android Background Honesty",
                subtitle = "Important operational guidance for running a LAN dashboard on Android."
            ) {
                Text(
                    "• LAN clients authenticate with the per-install Bearer Token (never in URLs or localStorage). Public/non-RFC1918 IPs are blocked by default.\n" +
                        "• Plain HTTP on a trusted home/office Wi-Fi LAN only — do NOT expose this port to the public internet or untrusted public Wi-Fi.\n" +
                        "• Android Doze and OEM battery managers can throttle background loops when unplugged. For uninterrupted processing, disable battery optimization for Signal Analyzer and keep Dedicated Processing ON.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
                OutlinedButton(
                    onClick = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                            runCatching { ctx.startActivity(intent) }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().testTag("battery_opt_button")
                ) {
                    Icon(Icons.Default.BatteryAlert, contentDescription = "Battery optimization settings", modifier = Modifier.size(18.dp))
                    Text(if (ignoringBattery) " Battery Optimization: Unrestricted" else " Open Battery Optimization Settings")
                }
            }
        }
    }
}

@Composable
private fun SettingsAndRulesTab(viewModel: MainViewModel) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val rules by viewModel.defaultSlRules.collectAsStateWithLifecycle()

    var initialWait by remember { mutableStateOf("15") }
    var repeatMins by remember { mutableStateOf("15") }
    var fastPhaseMins by remember { mutableStateOf("60") }
    var extendedIntervalMins by remember { mutableStateOf("60") }
    var entryExpiryHours by remember { mutableStateOf("6") }
    var monitorDays by remember { mutableStateOf("2") }
    var dupWindow by remember { mutableStateOf("10") }
    var teaserLinkWindow by remember { mutableStateOf("15") }
    var tolerance by remember { mutableStateOf("0") }
    var autoVerify by remember { mutableStateOf(true) }
    var forexRrEnabled by remember { mutableStateOf(true) }
    var forexDefaultSlPoints by remember { mutableStateOf("10") }
    var forexDefaultSlPips by remember { mutableStateOf("100") }
    var beEnabled by remember { mutableStateOf(false) }
    var beTriggerMode by remember { mutableStateOf("tp1_ratio") }
    var beThresholdValue by remember { mutableStateOf("50") }
    var beStrictManual by remember { mutableStateOf(false) }
    var beMinConfidence by remember { mutableStateOf("60") }

    LaunchedEffect(settings) {
        initialWait = settings["verification_initial_wait_minutes"] ?: "15"
        repeatMins = settings["verification_repeat_minutes"] ?: "15"
        fastPhaseMins = settings["verification_fast_phase_minutes"] ?: "60"
        extendedIntervalMins = settings["verification_extended_interval_minutes"] ?: "60"
        entryExpiryHours = settings["verification_entry_expiry_hours"] ?: "6"
        monitorDays = settings["verification_expiry_days"] ?: "2"
        dupWindow = settings["duplicate_window_minutes"] ?: "10"
        teaserLinkWindow = settings["teaser_link_window_minutes"] ?: "15"
        tolerance = settings["entry_tolerance"] ?: "0"
        autoVerify = (settings["automatic_verification_enabled"] ?: "true").equals("true", ignoreCase = true)
        forexRrEnabled = (settings["forex_rr_1to1_enabled"] ?: "true").equals("true", ignoreCase = true)
        forexDefaultSlPoints = settings["forex_default_sl_points"] ?: "10"
        forexDefaultSlPips = settings["forex_default_sl_pips"] ?: "100"
        beEnabled = (settings["breakeven_enabled"] ?: "false").equals("true", ignoreCase = true)
        beTriggerMode = settings["breakeven_trigger_mode"] ?: "tp1_ratio"
        beThresholdValue = settings["breakeven_threshold_value"] ?: "50"
        beStrictManual = (settings["breakeven_strict_manual"] ?: "false").equals("true", ignoreCase = true)
        beMinConfidence = settings["breakeven_min_confidence"] ?: "60"
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            SectionCard(
                title = "Verification & Two-Phase Scheduler",
                subtitle = "Same-day auto-monitoring: idle wait first, fast checks in hour 1, hourly after. Untriggered entries auto-close after Entry Valid (hrs) or market close; open trades auto-close after Max Monitor (days) (default 2d). Crypto/Forex teasers link within Teaser Link (m)."
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = initialWait, onValueChange = { initialWait = it }, label = { Text("Idle Wait (m)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = repeatMins, onValueChange = { repeatMins = it }, label = { Text("Fast Interval (m)") }, modifier = Modifier.weight(1f), singleLine = true)
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = fastPhaseMins, onValueChange = { fastPhaseMins = it }, label = { Text("Fast Phase Window (m)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = extendedIntervalMins, onValueChange = { extendedIntervalMins = it }, label = { Text("Hourly Interval (m)") }, modifier = Modifier.weight(1f), singleLine = true)
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = entryExpiryHours,
                        onValueChange = { entryExpiryHours = it },
                        label = { Text("Entry Valid (hrs)") },
                        modifier = Modifier.weight(1f).testTag("settings_entry_expiry_hours"),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = monitorDays,
                        onValueChange = { monitorDays = it },
                        label = { Text("Max Monitor (days)") },
                        modifier = Modifier.weight(1f).testTag("settings_monitor_expiry_days"),
                        singleLine = true
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = dupWindow, onValueChange = { dupWindow = it }, label = { Text("Dup Window (m)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(
                        value = teaserLinkWindow,
                        onValueChange = { teaserLinkWindow = it },
                        label = { Text("Teaser Link (m)") },
                        modifier = Modifier.weight(1f).testTag("settings_teaser_link_window"),
                        singleLine = true
                    )
                }
                OutlinedTextField(value = tolerance, onValueChange = { tolerance = it }, label = { Text("Entry Tolerance") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Automatic Self-Monitoring Enabled", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = autoVerify, onCheckedChange = { autoVerify = it })
                }

                HorizontalDivider(color = NavyBorder)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Forex 1:1 RR TP Rule", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Sets 1:1 from avg entry to SL as TP1, keeps only TPs beyond 1:1, and applies fallback SL when missing.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                    Switch(
                        checked = forexRrEnabled,
                        onCheckedChange = { forexRrEnabled = it },
                        modifier = Modifier.testTag("settings_forex_rr_1to1_enabled")
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = forexDefaultSlPoints,
                        onValueChange = { forexDefaultSlPoints = it },
                        label = { Text("Gold/Index SL (pts)") },
                        enabled = forexRrEnabled,
                        modifier = Modifier.weight(1f).testTag("settings_forex_default_sl_points"),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = forexDefaultSlPips,
                        onValueChange = { forexDefaultSlPips = it },
                        label = { Text("FX Default SL (pips)") },
                        enabled = forexRrEnabled,
                        modifier = Modifier.weight(1f).testTag("settings_forex_default_sl_pips"),
                        singleLine = true
                    )
                }

                HorizontalDivider(color = NavyBorder)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Breakeven + Safe Re-Entry", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Moves SL to entry after threshold, goes flat on pullback (ignoring ghost TP/SL), and re-opens Cycle 2 only on clean re-entry.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                    Switch(
                        checked = beEnabled,
                        onCheckedChange = { beEnabled = it },
                        modifier = Modifier.testTag("settings_breakeven_enabled")
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf("tp1_ratio" to "% of TP1", "pct" to "Price %", "points" to "Points").forEach { (k, lbl) ->
                        FilterChip(
                            selected = beTriggerMode == k,
                            onClick = { beTriggerMode = k },
                            enabled = beEnabled,
                            label = { Text(lbl) }
                        )
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = beThresholdValue,
                        onValueChange = { beThresholdValue = it },
                        label = { Text(if (beTriggerMode == "points") "Threshold (pts)" else "Threshold (%)") },
                        enabled = beEnabled,
                        modifier = Modifier.weight(1f).testTag("settings_breakeven_threshold"),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = beMinConfidence,
                        onValueChange = { beMinConfidence = it },
                        label = { Text("Min Conf (0-100)") },
                        enabled = beEnabled && beStrictManual,
                        modifier = Modifier.weight(1f).testTag("settings_breakeven_min_confidence"),
                        singleLine = true
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Strict Manual Breakeven Mode", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Skips low-confidence 1-bar wick reversals below Min Conf and evaluates normal SL/TP instead.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                    Switch(
                        checked = beStrictManual,
                        onCheckedChange = { beStrictManual = it },
                        enabled = beEnabled,
                        modifier = Modifier.testTag("settings_breakeven_strict_manual")
                    )
                }

                Button(
                    onClick = {
                        val safeDays = monitorDays.trim().toLongOrNull()?.coerceIn(1L, 30L) ?: 2L
                        val safeTeaserWindow = teaserLinkWindow.trim().toLongOrNull()?.coerceIn(1L, 180L) ?: 15L
                        val safeFxPts = forexDefaultSlPoints.trim().toDoubleOrNull()?.coerceIn(0.5, 5000.0) ?: 10.0
                        val safeFxPips = forexDefaultSlPips.trim().toDoubleOrNull()?.coerceIn(1.0, 10000.0) ?: 100.0
                        val safeBeThreshold = beThresholdValue.trim().toDoubleOrNull()?.coerceAtLeast(0.01) ?: 50.0
                        val safeBeMinConf = beMinConfidence.trim().toIntOrNull()?.coerceIn(0, 100) ?: 60
                        viewModel.saveSettings(
                            mapOf(
                                "verification_initial_wait_minutes" to initialWait.trim(),
                                "verification_repeat_minutes" to repeatMins.trim(),
                                "verification_fast_phase_minutes" to fastPhaseMins.trim(),
                                "verification_extended_interval_minutes" to extendedIntervalMins.trim(),
                                "verification_entry_expiry_hours" to entryExpiryHours.trim(),
                                "verification_expiry_days" to safeDays.toString(),
                                "verification_expiry_hours" to (safeDays * 24L).toString(),
                                "duplicate_window_minutes" to dupWindow.trim(),
                                "teaser_link_window_minutes" to safeTeaserWindow.toString(),
                                "entry_tolerance" to tolerance.trim(),
                                "automatic_verification_enabled" to autoVerify.toString(),
                                "forex_rr_1to1_enabled" to forexRrEnabled.toString(),
                                "forex_default_sl_points" to com.example.domain.parser.DefaultRulesEngine.formatG(safeFxPts),
                                "forex_default_sl_pips" to com.example.domain.parser.DefaultRulesEngine.formatG(safeFxPips),
                                "breakeven_enabled" to beEnabled.toString(),
                                "breakeven_trigger_mode" to beTriggerMode,
                                "breakeven_threshold_value" to com.example.domain.parser.DefaultRulesEngine.formatG(safeBeThreshold),
                                "breakeven_strict_manual" to beStrictManual.toString(),
                                "breakeven_min_confidence" to safeBeMinConf.toString()
                            )
                        )
                    },
                    modifier = Modifier.fillMaxWidth().testTag("save_settings_button")
                ) { Text("Save Settings") }
            }
        }

        item {
            DefaultSlRulesSectionCard(
                rules = rules,
                onSaveRules = { viewModel.saveDefaultSlRules(it) },
                onApplyMissing = { viewModel.applyDefaultSlMissing() }
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DefaultSlRulesSectionCard(
    rules: Map<String, DefaultSlCategoryRule>,
    onSaveRules: (Map<String, DefaultSlCategoryRule>) -> Unit,
    onApplyMissing: () -> Unit
) {
    var selectedCatKey by rememberSaveable { mutableStateOf<String?>(null) }
    var symbolSearch by rememberSaveable { mutableStateOf("") }
    var draftRules by remember(rules) {
        mutableStateOf(
            rules.mapValues { (_, cat) ->
                cat.copy(symbols = cat.symbols.mapValues { (_, s) -> s.copy() }.toMutableMap())
            }
        )
    }

    fun displayCategoryName(catKey: String): String = when (catKey) {
        "OPTIONS" -> "Index Options"
        "STOCK_OPTIONS" -> "Stock Options"
        "MCX" -> "MCX"
        "FOREX" -> "Forex"
        "CRYPTO" -> "Crypto"
        else -> catKey
    }

    fun updateCategory(catKey: String, transform: (DefaultSlCategoryRule) -> DefaultSlCategoryRule) {
        val cur = draftRules[catKey] ?: return
        val next = draftRules.toMutableMap()
        next[catKey] = transform(cur)
        draftRules = next
    }

    fun updateSymbol(catKey: String, symKey: String, transform: (DefaultSlSymbolRule) -> DefaultSlSymbolRule) {
        val curCat = draftRules[catKey] ?: return
        val curSym = curCat.symbols[symKey] ?: return
        val nextSyms = curCat.symbols.toMutableMap()
        nextSyms[symKey] = transform(curSym)
        val next = draftRules.toMutableMap()
        next[catKey] = curCat.copy(symbols = nextSyms)
        draftRules = next
    }

    SectionCard(
        title = "Default SL, TP1–TP3 & Sizing Rules",
        subtitle = "Tap a category below to expand and edit its fallback defaults and instrument boxes."
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            draftRules.forEach { (catKey, catRule) ->
                val isSelected = selectedCatKey == catKey
                val label = displayCategoryName(catKey)
                Surface(
                    onClick = {
                        selectedCatKey = if (isSelected) null else catKey
                        symbolSearch = ""
                    },
                    shape = RoundedCornerShape(10.dp),
                    color = if (isSelected) SignalBlueContainer else NavyWell,
                    border = BorderStroke(1.dp, if (isSelected) NavyBorderActive else NavyBorder),
                    modifier = Modifier.testTag("sl_cat_chip_$catKey")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "$label (${catRule.symbols.size})",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = if (isSelected) SignalBlue else TextPrimary
                        )
                        Icon(
                            imageVector = if (isSelected) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = if (isSelected) "Collapse $label" else "Expand $label",
                            tint = if (isSelected) SignalBlue else TextSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }

        val activeKey = selectedCatKey?.takeIf { it in draftRules }
        val activeRule = activeKey?.let { draftRules[it] }

        AnimatedVisibility(visible = activeKey != null && activeRule != null) {
            if (activeKey != null && activeRule != null) {
                val isUsd = activeKey == "CRYPTO"
                val allowCategoryLotSize = activeKey !in setOf("MCX", "FOREX")
                val defaultFallbackLots = if (activeKey == "FOREX") 0.01 else 1.0
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(NavyWell)
                        .border(1.dp, NavyBorder, RoundedCornerShape(10.dp))
                        .padding(10.dp)
                        .testTag("sl_cat_panel_$activeKey"),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${displayCategoryName(activeKey)} Settings",
                            style = MaterialTheme.typography.titleSmall,
                            color = EmeraldAccent
                        )
                        OutlinedButton(onClick = { selectedCatKey = null }) {
                            Text("Shrink")
                        }
                    }

                    Text(
                        "Category Fallback Defaults",
                        style = MaterialTheme.typography.labelMedium,
                        color = TextSecondary
                    )

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        NumRuleField("SL", activeRule.categoryDefault, Modifier.weight(1f)) { v ->
                            updateCategory(activeKey) { it.copy(categoryDefault = v) }
                        }
                        NumRuleField("TP1", activeRule.tp1, Modifier.weight(1f)) { v ->
                            updateCategory(activeKey) { it.copy(tp1 = v) }
                        }
                        NumRuleField("TP2", activeRule.tp2, Modifier.weight(1f)) { v ->
                            updateCategory(activeKey) { it.copy(tp2 = v) }
                        }
                        NumRuleField("TP3", activeRule.tp3, Modifier.weight(1f)) { v ->
                            updateCategory(activeKey) { it.copy(tp3 = v) }
                        }
                    }

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (isUsd) {
                            NumRuleField("USD ($)", activeRule.usdAmount, Modifier.weight(1f)) { v ->
                                updateCategory(activeKey) { it.copy(usdAmount = v ?: 100.0) }
                            }
                        } else {
                            NumRuleField(
                                if (allowCategoryLotSize) "Lots" else "Default Lots",
                                activeRule.lots,
                                Modifier.weight(1f)
                            ) { v ->
                                updateCategory(activeKey) { it.copy(lots = v ?: defaultFallbackLots) }
                            }
                            if (allowCategoryLotSize) {
                                NumRuleField("Lot Size", activeRule.lotSize, Modifier.weight(1f)) { v ->
                                    updateCategory(activeKey) { it.copy(lotSize = v) }
                                }
                            }
                        }
                    }
                    if (!isUsd && !allowCategoryLotSize) {
                        Text(
                            text = "Contract / Lot Size is locked per instrument below (non-empty values take priority over Angel One/FYERS; leave blank to auto-fetch).",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextMuted
                        )
                    }

                    HorizontalDivider(color = NavyBorder)

                    Text(
                        text = "Instruments (${activeRule.symbols.size})",
                        style = MaterialTheme.typography.labelMedium,
                        color = TextSecondary
                    )

                    if (activeRule.symbols.size > 4) {
                        OutlinedTextField(
                            value = symbolSearch,
                            onValueChange = { symbolSearch = it },
                            label = { Text("Filter instruments") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    val q = symbolSearch.trim()
                    val filteredSyms = activeRule.symbols.entries.filter { (k, _) ->
                        q.isEmpty() || k.contains(q, ignoreCase = true)
                    }

                    if (filteredSyms.isEmpty()) {
                        Text(
                            text = if (activeRule.symbols.isEmpty()) "No per-instrument overrides in this category yet." else "No instruments match \"$q\".",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextMuted
                        )
                    } else {
                        filteredSyms.forEach { (symKey, symRule) ->
                            val hasLot = symRule.lotSize != null && symRule.lotSize > 0.0
                            val effectiveSrc = if (hasLot) symRule.lotSizeSource ?: "manual" else null
                            val srcLabel = DefaultRulesEngine.formatLotSizeSourceLabel(effectiveSrc)
                            val (pillBg, pillFg) = when (effectiveSrc?.lowercase()) {
                                "manual" -> EmeraldContainer to EmeraldAccent
                                "builtin_default", "rule_default" -> SignalBlueContainer to SignalBlue
                                "angel_one_master", "angel_one_live_search", "fyers_master" -> AmberContainer to AmberWarn
                                else -> NavyWell to TextMuted
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(NavyInput)
                                    .border(1.dp, NavyBorder, RoundedCornerShape(8.dp))
                                    .padding(8.dp)
                                    .testTag("sl_sym_box_${activeKey}_$symKey"),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = symKey,
                                        style = MaterialTheme.typography.labelMedium.copy(
                                            fontFamily = MonoFontFamily,
                                            fontWeight = FontWeight.Bold
                                        ),
                                        color = SignalBlue
                                    )
                                    if (!isUsd) {
                                        StatusPill(
                                            text = srcLabel,
                                            bg = pillBg,
                                            fg = pillFg
                                        )
                                    }
                                }
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    NumRuleField("SL", symRule.sl, Modifier.weight(1f)) { v ->
                                        updateSymbol(activeKey, symKey) { it.copy(sl = v) }
                                    }
                                    NumRuleField("TP1", symRule.tp1, Modifier.weight(1f)) { v ->
                                        updateSymbol(activeKey, symKey) { it.copy(tp1 = v) }
                                    }
                                    NumRuleField("TP2", symRule.tp2, Modifier.weight(1f)) { v ->
                                        updateSymbol(activeKey, symKey) { it.copy(tp2 = v) }
                                    }
                                    NumRuleField("TP3", symRule.tp3, Modifier.weight(1f)) { v ->
                                        updateSymbol(activeKey, symKey) { it.copy(tp3 = v) }
                                    }
                                }
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (isUsd) {
                                        NumRuleField("USD ($)", symRule.usdAmount, Modifier.weight(1f)) { v ->
                                            updateSymbol(activeKey, symKey) { it.copy(usdAmount = v) }
                                        }
                                    } else {
                                        NumRuleField("Lots", symRule.lots, Modifier.weight(1f)) { v ->
                                            updateSymbol(activeKey, symKey) { it.copy(lots = v) }
                                        }
                                        NumRuleField("Lot Size", symRule.lotSize, Modifier.weight(1f)) { v ->
                                            updateSymbol(activeKey, symKey) {
                                                it.copy(
                                                    lotSize = v,
                                                    lotSizeSource = if (v != null && v > 0.0) "manual" else null
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Button(
                        onClick = { onSaveRules(draftRules) },
                        modifier = Modifier.fillMaxWidth().testTag("save_default_sl_button")
                    ) {
                        Text("Save ${displayCategoryName(activeKey)} & All Rule Changes")
                    }
                }
            }
        }

        if (activeKey == null) {
            Text(
                "All categories shrunk — tap Index Options, Stock Options, MCX, Forex, or Crypto above to view and edit instrument boxes.",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary
            )
        }

        FilledTonalButton(
            onClick = onApplyMissing,
            modifier = Modifier.fillMaxWidth().testTag("apply_default_sl_button")
        ) {
            Text("Apply Missing Default SL & TPs to Existing Signals")
        }
    }
}

@Composable
private fun NumRuleField(
    label: String,
    initialValue: Double?,
    modifier: Modifier = Modifier,
    onValueChange: (Double?) -> Unit
) {
    var text by remember(initialValue) {
        mutableStateOf(initialValue?.let { DefaultRulesEngine.formatG(it) } ?: "")
    }
    OutlinedTextField(
        value = text,
        onValueChange = { next ->
            text = next
            val parsed = next.trim().takeIf { it.isNotEmpty() }?.toDoubleOrNull()
            if (next.isBlank() || parsed != null) {
                onValueChange(parsed)
            }
        },
        label = { Text(label) },
        singleLine = true,
        modifier = modifier
    )
}

@Composable
private fun ReportsImportLogsTab(viewModel: MainViewModel) {
    val ctx = LocalContext.current
    val logs by viewModel.systemLogs.collectAsStateWithLifecycle()
    val importReport by viewModel.legacyImportReport.collectAsStateWithLifecycle()
    val isBusy by viewModel.isBusy.collectAsStateWithLifecycle()
    var pendingSaveFile by remember { mutableStateOf<java.io.File?>(null) }

    val legacyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) viewModel.importLegacySqlite(uri)
    }

    val saveBackupLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-sqlite3")) { uri: Uri? ->
        val src = pendingSaveFile
        pendingSaveFile = null
        if (uri != null && src != null && src.exists()) {
            runCatching {
                ctx.contentResolver.openOutputStream(uri)?.use { out ->
                    src.inputStream().use { inp -> inp.copyTo(out) }
                }
            }
        }
    }

    fun shareCsv(kind: String) {
        viewModel.exportCsvToCache(kind) { file ->
            shareLocalFile(ctx, file, "text/csv")
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            SectionCard(title = "Reports, CSV Export & Local Backup") {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { shareCsv("signals") }, modifier = Modifier.weight(1f).testTag("export_signals_csv")) {
                        Icon(Icons.Default.Share, contentDescription = "Export signals CSV", modifier = Modifier.size(16.dp))
                        Text(" Signals CSV")
                    }
                    FilledTonalButton(onClick = { shareCsv("channels") }, modifier = Modifier.weight(1f).testTag("export_channels_csv")) {
                        Text("Channels CSV")
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { shareCsv("raw") }, modifier = Modifier.weight(1f).testTag("export_raw_csv")) {
                        Text("Raw CSV")
                    }
                    FilledTonalButton(onClick = { shareCsv("candles") }, modifier = Modifier.weight(1f).testTag("export_candles_csv")) {
                        Icon(Icons.Default.Share, contentDescription = "Export candles CSV", modifier = Modifier.size(16.dp))
                        Text(" Candles CSV")
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { viewModel.createBackup() }, modifier = Modifier.weight(1f).testTag("create_backup_button")) {
                        Icon(Icons.Default.Backup, contentDescription = "Create local backup", modifier = Modifier.size(16.dp))
                        Text(" Backup DB")
                    }
                    FilledTonalButton(
                        onClick = {
                            viewModel.createBackupAndReady { file ->
                                pendingSaveFile = file
                                saveBackupLauncher.launch(file.name)
                            }
                        },
                        modifier = Modifier.weight(1f).testTag("save_backup_device_button")
                    ) {
                        Icon(Icons.Default.Download, contentDescription = "Save DB backup to device", modifier = Modifier.size(16.dp))
                        Text(" Save DB")
                    }
                }
                OutlinedButton(
                    onClick = {
                        viewModel.createBackupAndReady { file ->
                            shareLocalFile(ctx, file, "application/x-sqlite3")
                        }
                    },
                    modifier = Modifier.fillMaxWidth().testTag("share_backup_button")
                ) {
                    Icon(Icons.Default.Share, contentDescription = "Share DB backup", modifier = Modifier.size(16.dp))
                    Text(" Share Full SQLite Backup (.sqlite3)")
                }
            }
        }

        item {
            SectionCard(
                title = "Opt-In Legacy SQLite Importer",
                subtitle = "Import an existing Python Flask signals.sqlite3 file safely inside a transaction. Plaintext API secrets are never imported; re-enter them in Integrations."
            ) {
                Button(
                    onClick = { legacyPicker.launch(arrayOf("*/*")) },
                    enabled = !isBusy,
                    modifier = Modifier.fillMaxWidth().testTag("import_legacy_sqlite_button")
                ) {
                    Icon(Icons.Default.FileUpload, contentDescription = "Pick legacy SQLite file", modifier = Modifier.size(18.dp))
                    Text(" Select Legacy signals.sqlite3")
                }
                importReport?.let { rep ->
                    Text(
                        rep.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (rep.success) EmeraldAccent else CoralRed
                    )
                }
            }
        }

        item {
            SectionCard(
                title = "System Logs (${logs.size})",
                action = {
                    FilledTonalButton(onClick = { viewModel.refreshSystemLogs() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh logs", modifier = Modifier.size(16.dp))
                    }
                }
            ) {
                if (logs.isEmpty()) {
                    Text("No logs yet.", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                }
            }
        }

        items(logs.take(100), key = { it.id }) { log ->
            SectionCard {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        "${log.severity} • ${log.source}",
                        style = MaterialTheme.typography.labelSmall,
                        color = when (log.severity) {
                            "ERROR" -> CoralRed
                            "WARNING" -> AmberWarn
                            else -> EmeraldAccent
                        }
                    )
                    Text(formatShortTimestamp(log.createdAt), style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                }
                Text(log.message, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
