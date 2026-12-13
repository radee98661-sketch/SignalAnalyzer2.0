package com.example.ui.screens

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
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
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.provider.OkHttpMarketDataProviders
import com.example.ui.components.FormatTrainerTab
import com.example.ui.components.LocalAiProvidersCard
import com.example.ui.components.SectionCard
import com.example.ui.components.StatusPill
import com.example.ui.components.formatShortTimestamp
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.EmeraldAccent
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.NavyBorder
import com.example.ui.theme.NavyCardElevated
import com.example.ui.theme.NavyInput
import com.example.ui.theme.TextSecondary
import com.example.ui.viewmodel.MainViewModel
import org.json.JSONArray
import org.json.JSONObject

@Composable
fun ToolsScreen(viewModel: MainViewModel) {
    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("Parse & Train", "Integrations", "Notifications")

    Column(modifier = Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = selectedTab) {
            tabs.forEachIndexed { idx, title ->
                Tab(
                    selected = selectedTab == idx,
                    onClick = { selectedTab = idx },
                    text = { Text(title) },
                    modifier = Modifier.testTag("tools_tab_$idx")
                )
            }
        }
        when (selectedTab) {
            0 -> FormatTrainerTab(viewModel)
            1 -> IntegrationsTab(viewModel)
            else -> NotificationsLogTab(viewModel)
        }
    }
}

@Composable
private fun ParseAndImportTab(viewModel: MainViewModel) {
    val preview by viewModel.parsePreview.collectAsStateWithLifecycle()
    var message by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("Crypto") }
    var channel by remember { mutableStateOf("Manual") }

    val cats = listOf("Index Options", "Stock Options", "MCX", "Forex", "Crypto")

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            SectionCard(
                title = "Signal Parser & Manual Import",
                subtitle = "Test parsing safely without saving, or import directly into your local Room database."
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    cats.forEach { c ->
                        FilterChip(
                            selected = category == c,
                            onClick = { category = c },
                            label = { Text(c) }
                        )
                    }
                }
                OutlinedTextField(
                    value = channel,
                    onValueChange = { channel = it },
                    label = { Text("Channel Name (for import)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                OutlinedTextField(
                    value = message,
                    onValueChange = { message = it },
                    label = { Text("Raw Signal Message") },
                    placeholder = { Text("XAUUSD SELL NOW 4073\nSL 4082\nTP 4065 4058") },
                    modifier = Modifier.fillMaxWidth().testTag("parse_message_input"),
                    minLines = 4
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { viewModel.previewParse(message, category) },
                        enabled = message.isNotBlank(),
                        modifier = Modifier.weight(1f).testTag("parse_preview_button")
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = "Preview parse", modifier = Modifier.size(18.dp))
                        Text(" Preview Parse")
                    }
                    FilledTonalButton(
                        onClick = { viewModel.importManualSignal(channel, category, message) },
                        enabled = message.isNotBlank(),
                        modifier = Modifier.weight(1f).testTag("manual_import_button")
                    ) {
                        Icon(Icons.Default.Save, contentDescription = "Import signal", modifier = Modifier.size(18.dp))
                        Text(" Import Signal")
                    }
                }
            }
        }

        if (preview.isNotEmpty()) {
            item {
                SectionCard(title = "Parsed Preview (${preview.size} trade(s))") {
                    preview.forEachIndexed { idx, p ->
                        if (idx > 0) HorizontalDivider(color = NavyBorder)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(NavyInput)
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                "${p.symbol ?: "UNPARSED"} ${p.direction ?: ""} • ${p.status} (${p.confidence})",
                                style = MaterialTheme.typography.titleSmall,
                                color = if (p.status == "parsed") EmeraldAccent else AmberWarn
                            )
                            Text(
                                "Entry: ${p.entryPrice ?: p.entryMode} | Extra: ${p.additionalEntries} | SL: ${p.stopLoss ?: "—"} | TP: ${p.targets}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily)
                            )
                            if (p.optionType != null || p.strikePrice != null) {
                                Text(
                                    "Option: ${p.strikePrice ?: ""} ${p.optionType ?: ""} ${p.expiryDate ?: ""}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextSecondary
                                )
                            }
                            Text(p.explanation, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun IntegrationsTab(viewModel: MainViewModel) {
    val integrations by viewModel.integrations.collectAsStateWithLifecycle()
    val secretFields by viewModel.integrationSecretFields.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val isBusy by viewModel.isBusy.collectAsStateWithLifecycle()

    val byProvider = remember(integrations) { integrations.associateBy { it.provider } }
    val twelveFields = secretFields["twelve_data"].orEmpty()
    val angelFields = secretFields["angel_one"].orEmpty()
    val fyersFields = secretFields["fyers"].orEmpty()
    val hasTwelveBackup = "backup_api_key" in twelveFields
    val hasAngelBackup = listOf("backup_api_key", "backup_client_id", "backup_password", "backup_totp_secret").all { it in angelFields }
    val hasFyersPrimaryAuto = "app_id" in fyersFields &&
        listOf("secret_id", "totp_secret", "pin", "redirect_uri").all { it in fyersFields } &&
        ("user_id" in fyersFields || "fy_id" in fyersFields)
    val hasFyersBackup = listOf("backup_app_id", "backup_access_token").all { it in fyersFields } ||
        ("backup_app_id" in fyersFields &&
            listOf("backup_secret_id", "backup_totp_secret", "backup_pin", "backup_redirect_uri").all { it in fyersFields } &&
            ("backup_user_id" in fyersFields || "backup_fy_id" in fyersFields))

    var sheetsUrl by remember { mutableStateOf("") }
    var sheetsToken by remember { mutableStateOf("") }
    var syncInterval by remember { mutableStateOf("30") }
    var autoSync by remember { mutableStateOf(false) }

    var binanceBaseUrl by remember { mutableStateOf("https://fapi.binance.com") }
    var twelveApiKey by remember { mutableStateOf("") }
    var twelveBackupApiKey by remember { mutableStateOf("") }
    var twelveBaseUrl by remember { mutableStateOf("https://api.twelvedata.com") }

    var angelApiKey by remember { mutableStateOf("") }
    var angelClientId by remember { mutableStateOf("") }
    var angelPassword by remember { mutableStateOf("") }
    var angelTotp by remember { mutableStateOf("") }
    var angelBackupApiKey by remember { mutableStateOf("") }
    var angelBackupClientId by remember { mutableStateOf("") }
    var angelBackupPassword by remember { mutableStateOf("") }
    var angelBackupTotp by remember { mutableStateOf("") }

    var fyersAppId by remember { mutableStateOf("") }
    var fyersSecretId by remember { mutableStateOf("") }
    var fyersTotpSecret by remember { mutableStateOf("") }
    var fyersPin by remember { mutableStateOf("") }
    var fyersUserId by remember { mutableStateOf("") }
    var fyersRedirectUri by remember { mutableStateOf("") }
    var fyersAccessToken by remember { mutableStateOf("") }
    var fyersBackupAppId by remember { mutableStateOf("") }
    var fyersBackupSecretId by remember { mutableStateOf("") }
    var fyersBackupTotpSecret by remember { mutableStateOf("") }
    var fyersBackupPin by remember { mutableStateOf("") }
    var fyersBackupUserId by remember { mutableStateOf("") }
    var fyersBackupRedirectUri by remember { mutableStateOf("") }
    var fyersBackupAccessToken by remember { mutableStateOf("") }
    var fyersBaseUrl by remember { mutableStateOf("https://api-t1.fyers.in") }
    var fyersAuthCodeInput by remember { mutableStateOf("") }
    var fyersWebViewRequest by remember { mutableStateOf<Triple<String, String, String>?>(null) } // (slot, loginUrl, redirectUri)
    var indianProviderMode by remember { mutableStateOf("angel_one_then_fyers") }

    LaunchedEffect(integrations, settings) {
        byProvider["google_sheets"]?.configJson?.let { raw ->
            try {
                val o = JSONObject(raw)
                if (sheetsUrl.isEmpty()) sheetsUrl = o.optString("apps_script_url", "")
            } catch (_: Exception) {}
        }
        byProvider["binance"]?.configJson?.let { raw ->
            try {
                val o = JSONObject(raw)
                o.optString("base_url", "").takeIf { it.isNotBlank() }?.let { binanceBaseUrl = it }
            } catch (_: Exception) {}
        }
        byProvider["twelve_data"]?.configJson?.let { raw ->
            try {
                val o = JSONObject(raw)
                o.optString("base_url", "").takeIf { it.isNotBlank() }?.let { twelveBaseUrl = it }
            } catch (_: Exception) {}
        }
        byProvider["fyers"]?.configJson?.let { raw ->
            try {
                val o = JSONObject(raw)
                o.optString("base_url", "").takeIf { it.isNotBlank() }?.let { fyersBaseUrl = it }
            } catch (_: Exception) {}
        }
        indianProviderMode = settings["indian_market_provider"]?.takeIf { it.isNotBlank() } ?: "angel_one_then_fyers"
        syncInterval = settings["sync_interval_seconds"] ?: "30"
        autoSync = (settings["google_sheets_auto_sync"] ?: "false").equals("true", ignoreCase = true)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Google Sheets
        item {
            SectionCard(
                title = "Google Sheets — Apps Script Sync",
                subtitle = "Secrets are encrypted in Android Keystore and never stored in plaintext SQLite."
            ) {
                OutlinedTextField(
                    value = sheetsUrl,
                    onValueChange = { sheetsUrl = it },
                    label = { Text("Apps Script Web App URL (HTTPS)") },
                    modifier = Modifier.fillMaxWidth().testTag("sheets_url_input"),
                    singleLine = true
                )
                OutlinedTextField(
                    value = sheetsToken,
                    onValueChange = { sheetsToken = it },
                    label = { Text("Optional Access Token (leave blank to keep saved)") },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = syncInterval,
                        onValueChange = { syncInterval = it },
                        label = { Text("Sync Interval (s)") },
                        modifier = Modifier.weight(1f),
                        singleLine = true
                    )
                    FilterChip(
                        selected = autoSync,
                        onClick = { autoSync = !autoSync },
                        label = { Text(if (autoSync) "Auto-Sync ON" else "Auto-Sync OFF") },
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val cfg = JSONObject().apply {
                                put("apps_script_url", sheetsUrl.trim())
                                put("worksheets", JSONArray(listOf("Index Options", "Stock Options", "MCX", "Forex", "Crypto")))
                            }
                            val sec = if (sheetsToken.isNotBlank()) mapOf("access_token" to sheetsToken.trim()) else emptyMap()
                            viewModel.saveIntegration("google_sheets", cfg, sec)
                            viewModel.saveSettings(mapOf("sync_interval_seconds" to syncInterval.trim(), "google_sheets_auto_sync" to autoSync.toString()))
                            sheetsToken = ""
                        },
                        modifier = Modifier.weight(1f).testTag("save_sheets_button")
                    ) { Text("Save") }
                    FilledTonalButton(
                        onClick = { viewModel.syncGoogleSheetsNow() },
                        enabled = !isBusy,
                        modifier = Modifier.weight(1f).testTag("sync_sheets_now_button")
                    ) {
                        Icon(Icons.Default.CloudSync, contentDescription = "Sync now", modifier = Modifier.size(16.dp))
                        Text(" Sync Now")
                    }
                }
            }
        }

        // Binance
        item {
            SectionCard(title = "Binance USD-M Futures", subtitle = "Public market data — no API key required.") {
                OutlinedTextField(
                    value = binanceBaseUrl,
                    onValueChange = { binanceBaseUrl = it },
                    label = { Text("Base URL") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { viewModel.saveIntegration("binance", JSONObject().put("base_url", binanceBaseUrl.trim()), emptyMap()) },
                        modifier = Modifier.weight(1f).testTag("save_binance_button")
                    ) { Text("Save") }
                    FilledTonalButton(
                        onClick = { viewModel.testBinance() },
                        enabled = !isBusy,
                        modifier = Modifier.weight(1f).testTag("test_binance_button")
                    ) { Text("Test Public API") }
                }
            }
        }

        // Twelve Data
        item {
            SectionCard(
                title = "Twelve Data — Forex",
                subtitle = "Forex & metals historical candles (XAU/USD, EUR/USD, WTI/USD). Automatically routes to Backup API key when Primary hits daily/minute limit.",
                action = {
                    if (hasTwelveBackup) {
                        StatusPill("BACKUP READY", EmeraldContainer, EmeraldAccent)
                    } else {
                        StatusPill("1 KEY", NavyCardElevated, TextSecondary)
                    }
                }
            ) {
                OutlinedTextField(
                    value = twelveApiKey,
                    onValueChange = { twelveApiKey = it },
                    label = { Text(if ("api_key" in twelveFields) "Primary API Key (saved — leave blank to keep)" else "Primary API Key") },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth().testTag("twelve_key_input"),
                    singleLine = true
                )
                OutlinedTextField(
                    value = twelveBackupApiKey,
                    onValueChange = { twelveBackupApiKey = it },
                    label = { Text(if (hasTwelveBackup) "Secondary / Backup API Key (saved — leave blank to keep)" else "Secondary / Backup API Key (Auto-Failover)") },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth().testTag("twelve_backup_key_input"),
                    singleLine = true
                )
                OutlinedTextField(
                    value = twelveBaseUrl,
                    onValueChange = { twelveBaseUrl = it },
                    label = { Text("Base URL") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val cfg = JSONObject().apply {
                                put("base_url", twelveBaseUrl.trim())
                                put("timezone", "UTC")
                                put("outputsize", 5000)
                            }
                            val sec = buildMap {
                                if (twelveApiKey.isNotBlank()) put("api_key", twelveApiKey.trim())
                                if (twelveBackupApiKey.isNotBlank()) put("backup_api_key", twelveBackupApiKey.trim())
                            }
                            viewModel.saveIntegration("twelve_data", cfg, sec)
                            twelveApiKey = ""
                            twelveBackupApiKey = ""
                        },
                        modifier = Modifier.weight(1f).testTag("save_twelve_button")
                    ) { Text("Save") }
                    FilledTonalButton(
                        onClick = { viewModel.testTwelveData("primary") },
                        enabled = !isBusy,
                        modifier = Modifier.weight(1f).testTag("test_twelve_primary_button")
                    ) { Text("Test Primary") }
                }
                if (hasTwelveBackup) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = { viewModel.testTwelveData("backup") },
                            enabled = !isBusy,
                            modifier = Modifier.weight(1f).testTag("test_twelve_backup_button")
                        ) { Text("Test Backup") }
                        OutlinedButton(
                            onClick = { viewModel.clearBackupCredentials("twelve_data") },
                            enabled = !isBusy,
                            modifier = Modifier.weight(1f).testTag("clear_twelve_backup_button")
                        ) { Text("Clear Backup") }
                    }
                }
            }
        }

        // Angel One
        item {
            SectionCard(
                title = "Angel One SmartAPI",
                subtitle = "Index Options, Stock Options & MCX verification. Automatically fails over to Backup account on rate limit or auth error.",
                action = {
                    if (hasAngelBackup) {
                        StatusPill("BACKUP READY", EmeraldContainer, EmeraldAccent)
                    } else {
                        StatusPill("PRIMARY ONLY", NavyCardElevated, TextSecondary)
                    }
                }
            ) {
                Text("Primary Account", style = MaterialTheme.typography.labelMedium, color = TextSecondary)
                OutlinedTextField(value = angelApiKey, onValueChange = { angelApiKey = it }, label = { Text(if ("api_key" in angelFields) "Primary API Key (saved)" else "Primary API Key") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(value = angelClientId, onValueChange = { angelClientId = it }, label = { Text(if ("client_id" in angelFields) "Primary Client ID (saved)" else "Primary Client ID") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(value = angelPassword, onValueChange = { angelPassword = it }, label = { Text(if ("password" in angelFields) "Primary Password / PIN (saved)" else "Primary Password / PIN") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(value = angelTotp, onValueChange = { angelTotp = it }, label = { Text(if ("totp_secret" in angelFields) "Primary TOTP Secret (saved)" else "Primary TOTP Secret (Base32)") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), singleLine = true)

                HorizontalDivider(color = NavyBorder)
                Text("Secondary / Backup Account (Auto-Failover)", style = MaterialTheme.typography.labelMedium, color = EmeraldAccent)
                OutlinedTextField(value = angelBackupApiKey, onValueChange = { angelBackupApiKey = it }, label = { Text(if ("backup_api_key" in angelFields) "Backup API Key (saved)" else "Backup API Key") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().testTag("angel_backup_key_input"), singleLine = true)
                OutlinedTextField(value = angelBackupClientId, onValueChange = { angelBackupClientId = it }, label = { Text(if ("backup_client_id" in angelFields) "Backup Client ID (saved)" else "Backup Client ID") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(value = angelBackupPassword, onValueChange = { angelBackupPassword = it }, label = { Text(if ("backup_password" in angelFields) "Backup Password / PIN (saved)" else "Backup Password / PIN") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(value = angelBackupTotp, onValueChange = { angelBackupTotp = it }, label = { Text(if ("backup_totp_secret" in angelFields) "Backup TOTP Secret (saved)" else "Backup TOTP Secret (Base32)") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), singleLine = true)

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val sec = buildMap {
                                if (angelApiKey.isNotBlank()) put("api_key", angelApiKey.trim())
                                if (angelClientId.isNotBlank()) put("client_id", angelClientId.trim())
                                if (angelPassword.isNotBlank()) put("password", angelPassword.trim())
                                if (angelTotp.isNotBlank()) put("totp_secret", angelTotp.trim())
                                if (angelBackupApiKey.isNotBlank()) put("backup_api_key", angelBackupApiKey.trim())
                                if (angelBackupClientId.isNotBlank()) put("backup_client_id", angelBackupClientId.trim())
                                if (angelBackupPassword.isNotBlank()) put("backup_password", angelBackupPassword.trim())
                                if (angelBackupTotp.isNotBlank()) put("backup_totp_secret", angelBackupTotp.trim())
                            }
                            viewModel.saveIntegration("angel_one", JSONObject(), sec)
                            angelApiKey = ""; angelClientId = ""; angelPassword = ""; angelTotp = ""
                            angelBackupApiKey = ""; angelBackupClientId = ""; angelBackupPassword = ""; angelBackupTotp = ""
                        },
                        modifier = Modifier.weight(1f).testTag("save_angel_button")
                    ) { Text("Save") }
                    FilledTonalButton(
                        onClick = { viewModel.testAngelOne("primary") },
                        enabled = !isBusy,
                        modifier = Modifier.weight(1f).testTag("test_angel_button")
                    ) { Text("Test Primary") }
                    FilledTonalButton(
                        onClick = { viewModel.refreshAngelMaster() },
                        enabled = !isBusy,
                        modifier = Modifier.weight(1f).testTag("refresh_angel_master_button")
                    ) { Text("Master") }
                }
                if (hasAngelBackup) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = { viewModel.testAngelOne("backup") },
                            enabled = !isBusy,
                            modifier = Modifier.weight(1f).testTag("test_angel_backup_button")
                        ) { Text("Test Backup") }
                        OutlinedButton(
                            onClick = { viewModel.clearBackupCredentials("angel_one") },
                            enabled = !isBusy,
                            modifier = Modifier.weight(1f).testTag("clear_angel_backup_button")
                        ) { Text("Clear Backup") }
                    }
                }
            }
        }

        // FYERS API v3
        item {
            SectionCard(
                title = "FYERS API v3 — Indian F&O / Cash / MCX",
                subtitle = "Automated daily TOTP token generation or manual fallback (GET /data/history). Enforces 1250ms spacing & quota guards.",
                action = {
                    when {
                        hasFyersPrimaryAuto && hasFyersBackup -> StatusPill("AUTO + BACKUP", EmeraldContainer, EmeraldAccent)
                        hasFyersPrimaryAuto -> StatusPill("AUTO-LOGIN READY", EmeraldContainer, EmeraldAccent)
                        hasFyersBackup -> StatusPill("BACKUP READY", EmeraldContainer, EmeraldAccent)
                        "app_id" in fyersFields && "access_token" in fyersFields -> StatusPill("MANUAL TOKEN", EmeraldContainer, EmeraldAccent)
                        else -> StatusPill("OPTIONAL", NavyCardElevated, TextSecondary)
                    }
                }
            ) {
                Text("Indian Market Routing", style = MaterialTheme.typography.labelMedium, color = TextSecondary)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        "angel_one_then_fyers" to "Angel One -> FYERS Backup",
                        "fyers_then_angel_one" to "FYERS -> Angel One Backup",
                        "fyers" to "FYERS Only",
                        "angel_one_only" to "Angel One Only"
                    ).forEach { (modeKey, modeLbl) ->
                        FilterChip(
                            selected = indianProviderMode == modeKey,
                            onClick = {
                                indianProviderMode = modeKey
                                viewModel.saveSettings(mapOf("indian_market_provider" to modeKey))
                            },
                            label = { Text(modeLbl) }
                        )
                    }
                }
                HorizontalDivider(color = NavyBorder)
                Text("Primary FYERS Auto-Login & Manual Token Fallback", style = MaterialTheme.typography.labelMedium, color = TextSecondary)
                OutlinedTextField(
                    value = fyersAppId,
                    onValueChange = { fyersAppId = it },
                    label = { Text(if ("app_id" in fyersFields) "Primary App ID (saved — leave blank to keep)" else "Primary App ID (e.g. XXXXXXXX-100)") },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth().testTag("fyers_app_id_input"),
                    singleLine = true
                )
                OutlinedTextField(
                    value = fyersSecretId,
                    onValueChange = { fyersSecretId = it },
                    label = { Text(if ("secret_id" in fyersFields) "Primary Secret ID (saved)" else "Primary Secret ID (for auto-login)") },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth().testTag("fyers_secret_id_input"),
                    singleLine = true
                )
                OutlinedTextField(
                    value = fyersTotpSecret,
                    onValueChange = { fyersTotpSecret = it },
                    label = { Text(if ("totp_secret" in fyersFields) "Primary TOTP Secret (saved)" else "Primary TOTP Secret (Base32)") },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth().testTag("fyers_totp_input"),
                    singleLine = true
                )
                OutlinedTextField(
                    value = fyersPin,
                    onValueChange = { fyersPin = it },
                    label = { Text(if ("pin" in fyersFields) "Primary Login PIN (saved)" else "Primary 4-digit Login PIN") },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth().testTag("fyers_pin_input"),
                    singleLine = true
                )
                OutlinedTextField(
                    value = fyersUserId,
                    onValueChange = { fyersUserId = it },
                    label = { Text(if ("user_id" in fyersFields || "fy_id" in fyersFields) "Primary FYERS User ID (saved)" else "Primary FYERS User / Client ID (e.g. FA12345)") },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth().testTag("fyers_user_id_input"),
                    singleLine = true
                )
                OutlinedTextField(
                    value = fyersRedirectUri,
                    onValueChange = { fyersRedirectUri = it },
                    label = { Text(if ("redirect_uri" in fyersFields) "Primary Redirect URL (saved)" else "Primary Registered Redirect URL") },
                    modifier = Modifier.fillMaxWidth().testTag("fyers_redirect_input"),
                    singleLine = true
                )
                OutlinedTextField(
                    value = fyersAccessToken,
                    onValueChange = { fyersAccessToken = it },
                    label = { Text(if ("access_token" in fyersFields) "Manual Access Token (saved — optional fallback)" else "Manual Daily Access Token (optional fallback)") },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth().testTag("fyers_token_input"),
                    singleLine = true
                )
                HorizontalDivider(color = NavyBorder)
                Text("Secondary / Backup Session (Optional Auto-Failover)", style = MaterialTheme.typography.labelMedium, color = EmeraldAccent)
                OutlinedTextField(value = fyersBackupAppId, onValueChange = { fyersBackupAppId = it }, label = { Text(if ("backup_app_id" in fyersFields) "Backup App ID (saved)" else "Backup App ID") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(value = fyersBackupSecretId, onValueChange = { fyersBackupSecretId = it }, label = { Text(if ("backup_secret_id" in fyersFields) "Backup Secret ID (saved)" else "Backup Secret ID") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(value = fyersBackupTotpSecret, onValueChange = { fyersBackupTotpSecret = it }, label = { Text(if ("backup_totp_secret" in fyersFields) "Backup TOTP Secret (saved)" else "Backup TOTP Secret (Base32)") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(value = fyersBackupPin, onValueChange = { fyersBackupPin = it }, label = { Text(if ("backup_pin" in fyersFields) "Backup Login PIN (saved)" else "Backup 4-digit Login PIN") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(value = fyersBackupUserId, onValueChange = { fyersBackupUserId = it }, label = { Text(if ("backup_user_id" in fyersFields || "backup_fy_id" in fyersFields) "Backup User ID (saved)" else "Backup FYERS User / Client ID") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(value = fyersBackupRedirectUri, onValueChange = { fyersBackupRedirectUri = it }, label = { Text(if ("backup_redirect_uri" in fyersFields) "Backup Redirect URL (saved)" else "Backup Redirect URL") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(
                    value = fyersBackupAccessToken,
                    onValueChange = { fyersBackupAccessToken = it },
                    label = { Text(if ("backup_access_token" in fyersFields) "Backup Manual Access Token (saved)" else "Backup Manual Daily Access Token") },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                OutlinedTextField(
                    value = fyersBaseUrl,
                    onValueChange = { fyersBaseUrl = it },
                    label = { Text("Base URL") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val cfg = JSONObject().apply {
                                put("base_url", fyersBaseUrl.trim())
                            }
                            val sec = buildMap {
                                if (fyersAppId.isNotBlank()) put("app_id", fyersAppId.trim())
                                if (fyersSecretId.isNotBlank()) put("secret_id", fyersSecretId.trim())
                                if (fyersTotpSecret.isNotBlank()) put("totp_secret", fyersTotpSecret.trim())
                                if (fyersPin.isNotBlank()) put("pin", fyersPin.trim())
                                if (fyersUserId.isNotBlank()) put("user_id", fyersUserId.trim())
                                if (fyersRedirectUri.isNotBlank()) put("redirect_uri", fyersRedirectUri.trim())
                                if (fyersAccessToken.isNotBlank()) put("access_token", fyersAccessToken.trim())
                                if (fyersBackupAppId.isNotBlank()) put("backup_app_id", fyersBackupAppId.trim())
                                if (fyersBackupSecretId.isNotBlank()) put("backup_secret_id", fyersBackupSecretId.trim())
                                if (fyersBackupTotpSecret.isNotBlank()) put("backup_totp_secret", fyersBackupTotpSecret.trim())
                                if (fyersBackupPin.isNotBlank()) put("backup_pin", fyersBackupPin.trim())
                                if (fyersBackupUserId.isNotBlank()) put("backup_user_id", fyersBackupUserId.trim())
                                if (fyersBackupRedirectUri.isNotBlank()) put("backup_redirect_uri", fyersBackupRedirectUri.trim())
                                if (fyersBackupAccessToken.isNotBlank()) put("backup_access_token", fyersBackupAccessToken.trim())
                            }
                            viewModel.saveIntegration("fyers", cfg, sec)
                            fyersAppId = ""; fyersSecretId = ""; fyersTotpSecret = ""; fyersPin = ""
                            fyersUserId = ""; fyersRedirectUri = ""; fyersAccessToken = ""
                            fyersBackupAppId = ""; fyersBackupSecretId = ""; fyersBackupTotpSecret = ""; fyersBackupPin = ""
                            fyersBackupUserId = ""; fyersBackupRedirectUri = ""; fyersBackupAccessToken = ""
                        },
                        modifier = Modifier.weight(1f).testTag("save_fyers_button")
                    ) { Text("Save") }
                    FilledTonalButton(
                        onClick = { viewModel.generateFyersToken("primary") },
                        enabled = !isBusy,
                        modifier = Modifier.weight(1f).testTag("generate_fyers_token_button")
                    ) { Text("Generate Token") }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = {
                            val cfg = JSONObject().put("base_url", fyersBaseUrl.trim())
                            val sec = buildMap {
                                if (fyersAppId.isNotBlank()) put("app_id", fyersAppId.trim())
                                if (fyersSecretId.isNotBlank()) put("secret_id", fyersSecretId.trim())
                                if (fyersRedirectUri.isNotBlank()) put("redirect_uri", fyersRedirectUri.trim())
                            }
                            viewModel.prepareFyersWebViewLogin("primary", cfg, sec) { loginUrl, redir ->
                                fyersWebViewRequest = Triple("primary", loginUrl, redir)
                            }
                        },
                        enabled = !isBusy,
                        modifier = Modifier.weight(1f).testTag("fyers_webview_login_button")
                    ) { Text("Login via FYERS WebView") }
                }
                OutlinedTextField(
                    value = fyersAuthCodeInput,
                    onValueChange = { fyersAuthCodeInput = it },
                    label = { Text("Redirect URL or auth_code (optional paste)") },
                    modifier = Modifier.fillMaxWidth().testTag("fyers_auth_code_input"),
                    singleLine = true
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = {
                            val codeOrUrl = fyersAuthCodeInput.trim()
                            if (codeOrUrl.isNotEmpty()) {
                                viewModel.exchangeFyersAuthCode(codeOrUrl, "primary")
                                fyersAuthCodeInput = ""
                            }
                        },
                        enabled = !isBusy && fyersAuthCodeInput.isNotBlank(),
                        modifier = Modifier.weight(1f).testTag("fyers_exchange_code_button")
                    ) { Text("Exchange Auth Code") }
                    FilledTonalButton(
                        onClick = { viewModel.testFyers("primary") },
                        enabled = !isBusy,
                        modifier = Modifier.weight(1f).testTag("test_fyers_button")
                    ) { Text("Test Primary") }
                    FilledTonalButton(
                        onClick = { viewModel.refreshFyersMaster() },
                        enabled = !isBusy,
                        modifier = Modifier.weight(1f).testTag("refresh_fyers_master_button")
                    ) { Text("Master") }
                }
                if (hasFyersBackup) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = { viewModel.testFyers("backup") },
                            enabled = !isBusy,
                            modifier = Modifier.weight(1f).testTag("test_fyers_backup_button")
                        ) { Text("Test Backup") }
                        OutlinedButton(
                            onClick = { viewModel.clearBackupCredentials("fyers") },
                            enabled = !isBusy,
                            modifier = Modifier.weight(1f).testTag("clear_fyers_backup_button")
                        ) { Text("Clear Backup") }
                    }
                }
            }
        }

        item {
            LocalAiProvidersCard(viewModel)
        }
    }

    fyersWebViewRequest?.let { (slot, loginUrl, redirectUri) ->
        FyersWebViewLoginDialog(
            loginUrl = loginUrl,
            redirectUri = redirectUri,
            onAuthCodeCaptured = { capturedUrl ->
                fyersWebViewRequest = null
                viewModel.exchangeFyersAuthCode(capturedUrl, slot)
            },
            onError = { errMsg ->
                fyersWebViewRequest = null
                viewModel.reportFyersLoginError(errMsg)
            },
            onDismiss = { fyersWebViewRequest = null }
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun FyersWebViewLoginDialog(
    loginUrl: String,
    redirectUri: String,
    onAuthCodeCaptured: (String) -> Unit,
    onError: (String) -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp)
                .clip(RoundedCornerShape(16.dp)),
            tonalElevation = 6.dp
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("FYERS v3 OAuth Login", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Complete login; auth_code will be captured automatically on redirect.",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextSecondary
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Close FYERS login")
                    }
                }
                HorizontalDivider(color = NavyBorder)
                AndroidView(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 460.dp, max = 640.dp),
                    factory = { ctx ->
                        var handled = false
                        fun checkRedirectUrl(view: WebView?, url: String?): Boolean {
                            if (handled || url.isNullOrBlank()) return false
                            val authCode = OkHttpMarketDataProviders.extractAuthCodeFromUrl(url)
                            if (!authCode.isNullOrBlank()) {
                                handled = true
                                view?.stopLoading()
                                onAuthCodeCaptured(url)
                                return true
                            }
                            val matchesRedirect = redirectUri.isNotBlank() &&
                                url.startsWith(redirectUri.trimEnd('/'), ignoreCase = true)
                            if (matchesRedirect && ("s=error" in url.lowercase() || "error=" in url.lowercase())) {
                                handled = true
                                view?.stopLoading()
                                onError("FYERS login returned an error redirect.")
                                return true
                            }
                            return false
                        }
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                    return checkRedirectUrl(view, request?.url?.toString())
                                }

                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    checkRedirectUrl(view, url)
                                }

                                override fun onReceivedError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    error: WebResourceError?
                                ) {
                                    checkRedirectUrl(view, request?.url?.toString())
                                }
                            }
                            loadUrl(loginUrl)
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun NotificationsLogTab(viewModel: MainViewModel) {
    val rows by viewModel.notifications.collectAsStateWithLifecycle()
    val syncs by viewModel.syncLogs.collectAsStateWithLifecycle()
    val filter by viewModel.notifFilter.collectAsStateWithLifecycle()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            SectionCard(
                title = "Notification Log (${rows.size})",
                action = {
                    FilledTonalButton(onClick = { viewModel.refreshNotifications() }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh notifications", modifier = Modifier.size(16.dp))
                    }
                }
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf("" to "All", "needs_review" to "Needs Review", "parsed" to "Parsed", "unparsed" to "Unparsed").forEach { (k, lbl) ->
                        FilterChip(
                            selected = filter.parsingStatus == k,
                            onClick = { viewModel.updateNotificationFilter { it.copy(parsingStatus = k) } },
                            label = { Text(lbl) }
                        )
                    }
                }
            }
        }

        items(rows, key = { "${it.id}_${it.signalId ?: 0}" }) { n ->
            SectionCard {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("#${n.id} • ${n.channel ?: "—"} (${n.category ?: "—"})", style = MaterialTheme.typography.titleSmall)
                    StatusPill(
                        text = n.parsingStatus ?: "unparsed",
                        bg = if (n.parsingStatus == "parsed") EmeraldContainer else AmberContainer,
                        fg = if (n.parsingStatus == "parsed") EmeraldAccent else AmberWarn
                    )
                }
                Text(formatShortTimestamp(n.notificationTime ?: n.receivedAt), style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                Text(n.message.orEmpty(), style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily))
                if (!n.parsingExplanation.isNullOrBlank()) {
                    Text(n.parsingExplanation, style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                }
            }
        }

        if (syncs.isNotEmpty()) {
            item {
                SectionCard(title = "Recent Sync History") {
                    syncs.take(10).forEachIndexed { idx, s ->
                        if (idx > 0) HorizontalDivider(color = NavyBorder)
                        Text(
                            "${formatShortTimestamp(s.startedAt)} • ${s.status.uppercase()} • +${s.importedRows} imp / ${s.duplicateRows} dup / ${s.failedRows} fail",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (s.status == "success") EmeraldAccent else AmberWarn
                        )
                        if (!s.detail.isNullOrBlank()) {
                            Text(s.detail, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                        }
                    }
                }
            }
        }
    }
}
