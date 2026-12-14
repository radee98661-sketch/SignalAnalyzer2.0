package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.domain.parser.ExpectedSignalFields
import com.example.domain.parser.FormatTemplateRuleSpec
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.CoralContainer
import com.example.ui.theme.CoralRed
import com.example.ui.theme.EmeraldAccent
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.NavyBorder
import com.example.ui.theme.NavyInput
import com.example.ui.theme.NavyWell
import com.example.ui.theme.OnEmerald
import com.example.ui.theme.SignalBlue
import com.example.ui.theme.SignalBlueContainer
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.viewmodel.FormatAiUiState
import com.example.ui.viewmodel.MainViewModel

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FormatTrainerTab(viewModel: MainViewModel) {
    val preview by viewModel.parsePreview.collectAsStateWithLifecycle()
    val previewSource by viewModel.parsePreviewSource.collectAsStateWithLifecycle()
    val templates by viewModel.formatTemplates.collectAsStateWithLifecycle()
    val aiAvailability by viewModel.aiAvailability.collectAsStateWithLifecycle()
    val aiState by viewModel.formatAiState.collectAsStateWithLifecycle()
    val draft by viewModel.formatDraft.collectAsStateWithLifecycle()
    val reviewSamples by viewModel.needsReviewSamples.collectAsStateWithLifecycle()
    val knownChannels by viewModel.channels.collectAsStateWithLifecycle()
    val channelsByCategory by viewModel.channelsByCategory.collectAsStateWithLifecycle()
    val isBusy by viewModel.isBusy.collectAsStateWithLifecycle()

    var editingTemplateId by remember { mutableStateOf<Long?>(null) }
    var message by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("MCX") }
    var channel by remember { mutableStateOf("") }
    var scope by remember { mutableStateOf("channel") }
    var aiProviderMode by remember(aiAvailability.defaultProvider) { mutableStateOf(aiAvailability.defaultProvider) }

    // Expected fields form for teaching the local template learner
    var templateName by remember { mutableStateOf("") }
    var symbol by remember { mutableStateOf("") }
    var direction by remember { mutableStateOf("BUY") }
    var entryMode by remember { mutableStateOf("limit") }
    var entry1 by remember { mutableStateOf("") }
    var extraEntries by remember { mutableStateOf("") }
    var stopLoss by remember { mutableStateOf("") }
    var targets by remember { mutableStateOf("") }
    var offsetMode by remember { mutableStateOf("absolute") }
    var optionType by remember { mutableStateOf("") }
    var strikePrice by remember { mutableStateOf("") }
    var expiryDate by remember { mutableStateOf("") }
    var learnedSource by remember { mutableStateOf("local_learned") }
    var showNeedsReviewPicker by remember { mutableStateOf(false) }

    val cats = listOf("Index Options", "Stock Options", "MCX", "Forex", "Crypto")

    // When AI returns a structured analysis, auto-fill the form fields
    LaunchedEffect(aiState) {
        val success = aiState as? FormatAiUiState.Success ?: return@LaunchedEffect
        val exp = success.result.expectedFields
        symbol = exp.symbol.orEmpty()
        direction = exp.direction ?: direction
        entryMode = exp.entryMode
        entry1 = exp.entryPrice?.toString().orEmpty()
        extraEntries = exp.additionalEntries.joinToString(", ")
        stopLoss = exp.stopLoss?.toString().orEmpty()
        targets = exp.targets.joinToString(", ")
        offsetMode = exp.offsetMode
        optionType = exp.optionType.orEmpty()
        strikePrice = exp.strikePrice?.toString().orEmpty()
        expiryDate = exp.expiryDate.orEmpty()
        if (templateName.isBlank()) templateName = success.result.suggestedName
        learnedSource = success.result.providerUsed
    }

    fun buildExpected(): ExpectedSignalFields = ExpectedSignalFields(
        symbol = symbol.trim().uppercase().takeIf { it.isNotEmpty() },
        direction = direction.trim().uppercase().takeIf { it.isNotEmpty() },
        entryPrice = if (entryMode == "market_now") null else entry1.trim().toDoubleOrNull(),
        additionalEntries = extraEntries.split(",", "/", " ").mapNotNull { it.trim().toDoubleOrNull() },
        stopLoss = stopLoss.trim().toDoubleOrNull(),
        targets = targets.split(",", "/").mapNotNull { it.trim().toDoubleOrNull() },
        optionType = optionType.trim().uppercase().takeIf { it.isNotEmpty() },
        strikePrice = strikePrice.trim().toDoubleOrNull(),
        expiryDate = expiryDate.trim().takeIf { it.isNotEmpty() },
        entryMode = entryMode,
        offsetMode = offsetMode
    )

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            SectionCard(
                title = if (editingTemplateId != null) "Edit Learned Format #$editingTemplateId" else "Signal Format Trainer & Analyzer",
                subtitle = "Paste any new signal format, analyze locally or with Gemini / Groq AI, and save once so future & existing matching signals parse automatically."
            ) {
                // Category Chips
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

                // Channel Name + Quick Channel Suggestions
                OutlinedTextField(
                    value = channel,
                    onValueChange = { channel = it },
                    label = { Text("Channel Name (for channel-scoped template or import)") },
                    placeholder = { Text("e.g. Mcx calls or VIP Gold") },
                    modifier = Modifier.fillMaxWidth().testTag("trainer_channel_input"),
                    singleLine = true
                )
                val categoryChannels = channelsByCategory.entries
                    .firstOrNull { it.key.equals(category, ignoreCase = true) }
                    ?.value
                    .orEmpty()
                Text(
                    text = if (categoryChannels.isEmpty()) {
                        "No channels found in $category yet"
                    } else {
                        "All $category Channels (${categoryChannels.size})"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary
                )
                if (categoryChannels.isNotEmpty()) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        FilterChip(
                            selected = channel.isBlank(),
                            onClick = { channel = "" },
                            label = { Text("All ($category)") }
                        )
                        categoryChannels.forEach { ch ->
                            FilterChip(
                                selected = channel.equals(ch, ignoreCase = true),
                                onClick = { channel = ch },
                                label = { Text(ch) }
                            )
                        }
                    }
                }

                // Scope Selector (Channel-first default)
                Text("Template Scope", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        "channel" to "This Channel (Default)",
                        "category" to "Category ($category)",
                        "global" to "Global (All)"
                    ).forEach { (key, label) ->
                        FilterChip(
                            selected = scope == key,
                            onClick = { scope = key },
                            label = { Text(label) },
                            modifier = Modifier.testTag("trainer_scope_$key")
                        )
                    }
                }

                // AI Engine Selector (Cloud + Local Device + Offline Smart)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("AI Assist Engine", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                    val readyParts = buildList {
                        add(if (aiAvailability.geminiDeviceKeyConfigured) "Gemini(Key)" else "Gemini")
                        if (aiAvailability.groqConfigured) add("Groq")
                        if (aiAvailability.localLlmEnabled) add("Local LLM")
                        add("Offline")
                    }
                    StatusPill(
                        text = readyParts.joinToString(" • "),
                        bg = EmeraldContainer,
                        fg = EmeraldAccent
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        "auto" to "Auto (Smart)",
                        "gemini" to "Gemini",
                        "groq" to "Groq",
                        "local_llm" to "Local LLM",
                        "on_device" to "Offline Smart",
                        "groq_first" to "Groq First"
                    ).forEach { (key, label) ->
                        FilterChip(
                            selected = aiProviderMode == key,
                            onClick = {
                                aiProviderMode = key
                                viewModel.setDefaultAiProvider(key)
                            },
                            label = { Text(label) },
                            modifier = Modifier.testTag("trainer_ai_provider_$key")
                        )
                    }
                }

                // Needs-Review Sample Loader
                if (reviewSamples.isNotEmpty()) {
                    OutlinedButton(
                        onClick = { showNeedsReviewPicker = !showNeedsReviewPicker },
                        modifier = Modifier.fillMaxWidth().testTag("trainer_load_review_toggle")
                    ) {
                        Icon(Icons.Default.AutoFixHigh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Text(if (showNeedsReviewPicker) " Hide Needs-Review Messages (${reviewSamples.size})" else " Load a Real Needs-Review Message (${reviewSamples.size})")
                    }
                    if (showNeedsReviewPicker) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(NavyWell)
                                .border(1.dp, NavyBorder, RoundedCornerShape(8.dp))
                                .padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            reviewSamples.take(6).forEach { sample ->
                                Surface(
                                    onClick = {
                                        message = sample.message.orEmpty()
                                        channel = sample.channel.orEmpty()
                                        if (!sample.category.isNullOrBlank()) category = sample.category
                                        symbol = sample.symbol.orEmpty()
                                        direction = sample.direction?.uppercase() ?: "BUY"
                                        entry1 = sample.entryPrice?.toString().orEmpty()
                                        stopLoss = sample.stopLoss?.toString().orEmpty()
                                        showNeedsReviewPicker = false
                                        viewModel.previewParse(message, category, channel)
                                    },
                                    color = NavyInput,
                                    shape = RoundedCornerShape(6.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.padding(8.dp)) {
                                        Text(
                                            "#${sample.id} • ${sample.channel.orEmpty()} (${sample.category.orEmpty()})",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = AmberWarn
                                        )
                                        Text(
                                            sample.message.orEmpty().replace('\n', ' ').take(100),
                                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
                                            color = TextPrimary,
                                            maxLines = 2
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Raw Signal Message Input
                OutlinedTextField(
                    value = message,
                    onValueChange = { message = it },
                    label = { Text("Raw Signal Message") },
                    placeholder = { Text("Paste any Telegram call format here...") },
                    modifier = Modifier.fillMaxWidth().testTag("parse_message_input"),
                    minLines = 4
                )

                // Action Row: Test Parsers + Analyze with AI + Import
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { viewModel.previewParse(message, category, channel) },
                        enabled = message.isNotBlank() && !isBusy,
                        modifier = Modifier.weight(1f).testTag("parse_preview_button")
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = "Test parse", modifier = Modifier.size(16.dp))
                        Text(" Test")
                    }
                    Button(
                        onClick = { viewModel.analyzeFormatWithAi(message, category, channel, aiProviderMode) },
                        enabled = message.isNotBlank() && aiState !is FormatAiUiState.Loading,
                        modifier = Modifier.weight(1.3f).testTag("trainer_ai_analyze_button")
                    ) {
                        if (aiState is FormatAiUiState.Loading) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = TextPrimary)
                            Text(" Analyzing...")
                        } else {
                            Icon(Icons.Default.AutoAwesome, contentDescription = "Analyze with AI", modifier = Modifier.size(16.dp))
                            Text(" Analyze with AI")
                        }
                    }
                    FilledTonalButton(
                        onClick = { viewModel.importManualSignal(channel.ifBlank { "Manual" }, category, message) },
                        enabled = message.isNotBlank() && !isBusy,
                        modifier = Modifier.weight(0.9f).testTag("manual_import_button")
                    ) {
                        Icon(Icons.Default.Save, contentDescription = "Import signal", modifier = Modifier.size(16.dp))
                        Text(" Import")
                    }
                }

                // AI State Feedback Banner
                when (val st = aiState) {
                    is FormatAiUiState.Success -> {
                        val provLabel = when (st.result.providerUsed) {
                            "groq_ai" -> "Groq AI"
                            "gemini_direct" -> "Gemini Direct"
                            "local_llm" -> "Local LLM"
                            "on_device_smart" -> "Offline Smart"
                            else -> "Gemini AI"
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(EmeraldContainer)
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                "AI Analysis ($provLabel • ${st.result.modelUsed})",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = EmeraldAccent
                            )
                            Text(st.result.explanation, style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                        }
                    }
                    is FormatAiUiState.Error -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(CoralContainer)
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text("AI Analysis Error", style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold), color = CoralRed)
                            Text(st.message, style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                        }
                    }
                    else -> Unit
                }
            }
        }

        // Current Parser Preview Output
        if (preview.isNotEmpty()) {
            item {
                SectionCard(
                    title = "Current Parser Output (${preview.size} trade(s))",
                    subtitle = previewSource ?: "Built-in SignalParser"
                ) {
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
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "${p.symbol ?: "UNPARSED"} ${p.direction ?: ""} • ${p.status}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (p.status == "parsed") EmeraldAccent else AmberWarn
                                )
                                OutlinedButton(
                                    onClick = {
                                        symbol = p.symbol.orEmpty()
                                        direction = p.direction ?: direction
                                        entryMode = p.entryMode
                                        entry1 = p.entryPrice?.toString().orEmpty()
                                        extraEntries = p.additionalEntries.joinToString(", ")
                                        stopLoss = p.stopLoss?.toString().orEmpty()
                                        targets = p.targets.joinToString(", ")
                                        optionType = p.optionType.orEmpty()
                                        strikePrice = p.strikePrice?.toString().orEmpty()
                                        expiryDate = p.expiryDate.orEmpty()
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                                ) {
                                    Text("Copy to Form", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            Text(
                                "Entry: ${p.entryPrice ?: p.entryMode} | Extra: ${p.additionalEntries} | SL: ${p.stopLoss ?: "—"} | TP: ${p.targets}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily)
                            )
                            Text(p.explanation, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                        }
                    }
                }
            }
        }

        // Structured Teaching & Round-Trip Verification Card
        item {
            SectionCard(
                title = "Teach Reusable Format Rule (No Regex Needed)",
                subtitle = "Enter or verify the exact trade fields from the sample above. The Local Template Learner discovers anchors & verifies 100% round-trip accuracy."
            ) {
                OutlinedTextField(
                    value = templateName,
                    onValueChange = { templateName = it },
                    label = { Text("Format Template Name") },
                    placeholder = { Text("e.g. Gold COMEX Point Format") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("trainer_template_name_input")
                )

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = symbol,
                        onValueChange = { symbol = it.uppercase() },
                        label = { Text("Symbol") },
                        placeholder = { Text("GOLD / XAUUSD / NIFTY") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("trainer_symbol_input")
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        FilterChip(
                            selected = direction == "BUY",
                            onClick = { direction = "BUY" },
                            label = { Text("BUY") }
                        )
                        FilterChip(
                            selected = direction == "SELL",
                            onClick = { direction = "SELL" },
                            label = { Text("SELL") }
                        )
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = entry1,
                        onValueChange = { entry1 = it; if (it.isNotBlank()) entryMode = "limit" },
                        label = { Text("Entry 1") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("trainer_entry1_input")
                    )
                    OutlinedTextField(
                        value = extraEntries,
                        onValueChange = { extraEntries = it },
                        label = { Text("Extra Entries") },
                        placeholder = { Text("comma sep") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = stopLoss,
                        onValueChange = { stopLoss = it },
                        label = { Text("Stop Loss") },
                        singleLine = true,
                        modifier = Modifier.weight(0.9f).testTag("trainer_sl_input")
                    )
                    OutlinedTextField(
                        value = targets,
                        onValueChange = { targets = it },
                        label = { Text("Targets (comma)") },
                        placeholder = { Text("TP1, TP2, TP3") },
                        singleLine = true,
                        modifier = Modifier.weight(1.3f).testTag("trainer_targets_input")
                    )
                }

                Text("Target Offset Mode", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        "absolute" to "Absolute Prices",
                        "points_from_entry1" to "Points from Entry 1",
                        "pips_from_entry1" to "Pips from Entry 1"
                    ).forEach { (key, label) ->
                        FilterChip(
                            selected = offsetMode == key,
                            onClick = { offsetMode = key },
                            label = { Text(label) }
                        )
                    }
                }

                if (category.contains("Options", ignoreCase = true) || optionType.isNotBlank() || strikePrice.isNotBlank()) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = optionType,
                            onValueChange = { optionType = it.uppercase() },
                            label = { Text("CE/PE") },
                            singleLine = true,
                            modifier = Modifier.weight(0.7f)
                        )
                        OutlinedTextField(
                            value = strikePrice,
                            onValueChange = { strikePrice = it },
                            label = { Text("Strike") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = expiryDate,
                            onValueChange = { expiryDate = it },
                            label = { Text("Expiry") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                // Dry-Run Verification Report
                draft?.let { d ->
                    val ok = d.verification.verified
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (ok) EmeraldContainer else AmberContainer)
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = null,
                                tint = if (ok) EmeraldAccent else AmberWarn,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                d.verification.summary,
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = if (ok) EmeraldAccent else AmberWarn
                            )
                        }
                        Text(d.explanation, style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            learnedSource = if (learnedSource == "gemini_ai" || learnedSource == "groq_ai") learnedSource else "local_learned"
                            viewModel.buildLocalTemplateDraft(
                                message = message,
                                category = category,
                                channel = channel,
                                expected = buildExpected()
                            )
                        },
                        enabled = message.isNotBlank() && symbol.isNotBlank(),
                        modifier = Modifier.weight(1f).testTag("trainer_dry_run_button")
                    ) {
                        Text("Dry-Run Rule")
                    }
                    Button(
                        onClick = {
                            viewModel.saveFormatTemplate(
                                editId = editingTemplateId,
                                name = templateName,
                                scope = scope,
                                channelName = channel,
                                category = category,
                                sampleMessage = message,
                                expected = buildExpected(),
                                source = learnedSource
                            )
                            editingTemplateId = null
                        },
                        enabled = message.isNotBlank() && symbol.isNotBlank() && !isBusy,
                        colors = ButtonDefaults.buttonColors(containerColor = EmeraldAccent, contentColor = OnEmerald),
                        modifier = Modifier.weight(1.4f).testTag("trainer_save_template_button")
                    ) {
                        Text("Save & Re-Parse", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Saved Format Templates Library
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Saved Format Templates (${templates.size})",
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary
                )
                IconButton(onClick = { viewModel.refreshFormatTemplates() }) {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh templates")
                }
            }
        }

        if (templates.isEmpty()) {
            item {
                SectionCard(
                    title = "No custom formats saved yet",
                    subtitle = "Analyze a new message above or toggle 'Save & Learn Format' inside Quick Fix to create your first reusable template."
                ) {}
            }
        } else {
            items(templates, key = { it.id }) { tpl ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = NavyInput,
                    border = BorderStroke(1.dp, NavyBorder),
                    modifier = Modifier.fillMaxWidth().testTag("format_template_card_${tpl.id}")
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
                                Text(tpl.name, style = MaterialTheme.typography.titleSmall, color = TextPrimary)
                                val scopeLabel = when (tpl.scope) {
                                    "channel" -> "Channel: ${tpl.channelName.orEmpty()}"
                                    "category" -> "Category: ${tpl.category.orEmpty()}"
                                    else -> "Global (All Channels)"
                                }
                                Text(scopeLabel, style = MaterialTheme.typography.labelSmall, color = SignalBlue)
                            }
                            Switch(
                                checked = tpl.enabled == 1,
                                onCheckedChange = { viewModel.toggleFormatTemplate(tpl.id, it) }
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            val srcLabel = when (tpl.source) {
                                "gemini_ai" -> "Gemini AI"
                                "groq_ai" -> "Groq AI"
                                "quick_fix_learned" -> "Quick Fix"
                                else -> "Local Learned"
                            }
                            StatusPill(text = srcLabel, bg = SignalBlueContainer, fg = SignalBlue)
                            StatusPill(text = "Matched ${tpl.matchCount}", bg = EmeraldContainer, fg = EmeraldAccent)
                        }

                        if (!tpl.explanation.isNullOrBlank()) {
                            Text(tpl.explanation, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedButton(
                                onClick = {
                                    editingTemplateId = tpl.id
                                    templateName = tpl.name
                                    scope = tpl.scope
                                    channel = tpl.channelName.orEmpty()
                                    if (!tpl.category.isNullOrBlank()) category = tpl.category
                                    message = tpl.sampleMessage
                                    learnedSource = tpl.source
                                    val spec = FormatTemplateRuleSpec.fromJsonString(tpl.templateJson)
                                    offsetMode = spec.offsetMode
                                    viewModel.previewParse(tpl.sampleMessage, category, channel)
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Icon(Icons.Default.Edit, contentDescription = "Edit template", modifier = Modifier.size(14.dp))
                                Text(" Load")
                            }
                            OutlinedButton(
                                onClick = { viewModel.reparseFormatTemplateScope(tpl.id) },
                                enabled = !isBusy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Icon(Icons.Default.AutoFixHigh, contentDescription = "Re-parse scope", modifier = Modifier.size(14.dp))
                                Text(" Re-Parse Scope")
                            }
                            Spacer(Modifier.weight(1f))
                            IconButton(onClick = { viewModel.deleteFormatTemplate(tpl.id) }) {
                                Icon(Icons.Default.Delete, contentDescription = "Delete template", tint = CoralRed)
                            }
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}
