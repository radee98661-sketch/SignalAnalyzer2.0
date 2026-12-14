package com.example.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.EmeraldAccent
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.NavyBorder
import com.example.ui.theme.SignalBlue
import com.example.ui.theme.SignalBlueContainer
import com.example.ui.theme.TextSecondary
import com.example.ui.viewmodel.MainViewModel

/**
 * Local-device AI Providers configuration card shown inside Tools -> Integrations.
 * Allows sideloaded/standalone Android phones to run ALL AI features via:
 * - Gemini AI (Firebase AI Logic OR optional device-encrypted Google AI Studio Gemini key)
 * - Groq API (device-encrypted key overriding/supplementing build key)
 * - Local / LAN LLM (Ollama, LM Studio, Termux llama.cpp OpenAI-compatible server)
 * - 100% Offline On-Device Smart Structural Analyzer
 */
@Composable
fun LocalAiProvidersCard(viewModel: MainViewModel) {
    val avail by viewModel.aiAvailability.collectAsStateWithLifecycle()
    val isBusy by viewModel.isBusy.collectAsStateWithLifecycle()

    var geminiKey by remember { mutableStateOf("") }
    var geminiModel by remember { mutableStateOf("gemini-3.5-flash-lite") }
    var groqKey by remember { mutableStateOf("") }
    var groqModel by remember { mutableStateOf("openai/gpt-oss-120b") }
    var localUrl by remember { mutableStateOf("") }
    var localModel by remember { mutableStateOf("llama3.2") }
    var localKey by remember { mutableStateOf("") }
    var localEnabled by remember { mutableStateOf(false) }

    LaunchedEffect(avail) {
        if (avail.geminiDirectModel.isNotBlank()) geminiModel = avail.geminiDirectModel
        if (avail.groqModel.isNotBlank()) groqModel = avail.groqModel
        if (avail.localLlmBaseUrl.isNotBlank() && localUrl.isBlank()) localUrl = avail.localLlmBaseUrl
        if (avail.localLlmModel.isNotBlank()) localModel = avail.localLlmModel
        localEnabled = avail.localLlmEnabled
    }

    SectionCard(
        title = "AI Providers (Local Device, Cloud & Offline)",
        subtitle = "Make all AI format analysis work on any local Android phone — even sideloaded debug APKs or offline. Keys are AES-256-GCM encrypted in Android Keystore.",
        action = {
            val badgeText = when {
                avail.geminiDeviceKeyConfigured || avail.groqConfigured || avail.localLlmEnabled -> "LOCAL READY"
                else -> "OFFLINE + CLOUD"
            }
            StatusPill(badgeText, EmeraldContainer, EmeraldAccent)
        }
    ) {
        // 1. Gemini AI (Firebase AI Logic + Optional Direct Device Key)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("1. Gemini AI (Local Device Key)", style = MaterialTheme.typography.titleSmall)
            StatusPill(
                text = if (avail.geminiDeviceKeyConfigured) "Device Key Saved" else "Firebase Only",
                bg = if (avail.geminiDeviceKeyConfigured) EmeraldContainer else SignalBlueContainer,
                fg = if (avail.geminiDeviceKeyConfigured) EmeraldAccent else SignalBlue
            )
        }
        Text(
            "Optional personal Google AI Studio Gemini key for sideloaded local devices where Firebase App Check is unavailable. Bypasses App Check 403 automatically.",
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary
        )
        OutlinedTextField(
            value = geminiKey,
            onValueChange = { geminiKey = it },
            label = { Text(if (avail.geminiDeviceKeyConfigured) "Gemini API Key (saved — enter to replace)" else "Gemini API Key (AIza...)") },
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth().testTag("ai_gemini_key_input"),
            singleLine = true
        )
        OutlinedTextField(
            value = geminiModel,
            onValueChange = { geminiModel = it },
            label = { Text("Direct Gemini Model (default: gemini-3.5-flash-lite)") },
            modifier = Modifier.fillMaxWidth().testTag("ai_gemini_model_input"),
            singleLine = true
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    viewModel.saveLocalAiProvider(
                        provider = "gemini_ai",
                        apiKey = geminiKey.takeIf { it.isNotBlank() },
                        model = geminiModel
                    )
                    geminiKey = ""
                },
                enabled = !isBusy,
                modifier = Modifier.weight(1f).testTag("save_ai_gemini_button")
            ) { Text("Save") }
            FilledTonalButton(
                onClick = { viewModel.testLocalAiProvider(if (avail.geminiDeviceKeyConfigured) "gemini_direct" else "firebase_gemini") },
                enabled = !isBusy,
                modifier = Modifier.weight(1f).testTag("test_ai_gemini_button")
            ) { Text("Test") }
            if (avail.geminiDeviceKeyConfigured) {
                OutlinedButton(
                    onClick = { viewModel.saveLocalAiProvider(provider = "gemini_ai", clearApiKey = true) },
                    enabled = !isBusy,
                    modifier = Modifier.testTag("clear_ai_gemini_button")
                ) { Text("Clear") }
            }
        }

        HorizontalDivider(color = NavyBorder)

        // 2. Groq API (Encrypted On-Device Key + BuildConfig Fallback)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("2. Groq API (GPT-OSS / Qwen / Llama)", style = MaterialTheme.typography.titleSmall)
            val groqLabel = when (avail.groqSource) {
                "device_keystore" -> "Device Key"
                "build_config" -> "Build Secret"
                else -> "Not Set"
            }
            StatusPill(
                text = groqLabel,
                bg = if (avail.groqConfigured) EmeraldContainer else AmberContainer,
                fg = if (avail.groqConfigured) EmeraldAccent else AmberWarn
            )
        }
        OutlinedTextField(
            value = groqKey,
            onValueChange = { groqKey = it },
            label = { Text(if (avail.groqSource == "device_keystore") "Groq API Key (saved — enter to replace)" else "Groq API Key (gsk_...)") },
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth().testTag("ai_groq_key_input"),
            singleLine = true
        )
        OutlinedTextField(
            value = groqModel,
            onValueChange = { groqModel = it },
            label = { Text("Groq Primary Model (default: openai/gpt-oss-120b)") },
            modifier = Modifier.fillMaxWidth().testTag("ai_groq_model_input"),
            singleLine = true
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    viewModel.saveLocalAiProvider(
                        provider = "groq_ai",
                        apiKey = groqKey.takeIf { it.isNotBlank() },
                        model = groqModel
                    )
                    groqKey = ""
                },
                enabled = !isBusy,
                modifier = Modifier.weight(1f).testTag("save_ai_groq_button")
            ) { Text("Save") }
            FilledTonalButton(
                onClick = { viewModel.testLocalAiProvider("groq_ai") },
                enabled = !isBusy && avail.groqConfigured,
                modifier = Modifier.weight(1f).testTag("test_ai_groq_button")
            ) { Text("Test") }
            if (avail.groqSource == "device_keystore") {
                OutlinedButton(
                    onClick = { viewModel.saveLocalAiProvider(provider = "groq_ai", clearApiKey = true) },
                    enabled = !isBusy,
                    modifier = Modifier.testTag("clear_ai_groq_button")
                ) { Text("Clear") }
            }
        }

        HorizontalDivider(color = NavyBorder)

        // 3. Local / On-LAN OpenAI-Compatible LLM (Ollama, LM Studio, Termux llama.cpp)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("3. Local / LAN LLM (Ollama / LM Studio)", style = MaterialTheme.typography.titleSmall)
                Text("Connect to Ollama/LM Studio on your PC Wi-Fi LAN or localhost llama.cpp on this phone.", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
            Switch(
                checked = localEnabled,
                onCheckedChange = { localEnabled = it },
                modifier = Modifier.testTag("ai_local_llm_enabled_switch")
            )
        }
        OutlinedTextField(
            value = localUrl,
            onValueChange = { localUrl = it },
            label = { Text("Local Server URL") },
            placeholder = { Text("http://192.168.1.10:11434 or http://127.0.0.1:8080") },
            modifier = Modifier.fillMaxWidth().testTag("ai_local_llm_url_input"),
            singleLine = true
        )
        OutlinedTextField(
            value = localModel,
            onValueChange = { localModel = it },
            label = { Text("Local Model Name (e.g. llama3.2, qwen2.5:7b)") },
            modifier = Modifier.fillMaxWidth().testTag("ai_local_llm_model_input"),
            singleLine = true
        )
        OutlinedTextField(
            value = localKey,
            onValueChange = { localKey = it },
            label = { Text("Optional Local Bearer Key (leave blank for Ollama)") },
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth().testTag("ai_local_llm_key_input"),
            singleLine = true
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    viewModel.saveLocalAiProvider(
                        provider = "local_llm",
                        apiKey = localKey.takeIf { it.isNotBlank() },
                        model = localModel,
                        baseUrl = localUrl,
                        enabled = localEnabled
                    )
                    localKey = ""
                },
                enabled = !isBusy,
                modifier = Modifier.weight(1f).testTag("save_ai_local_llm_button")
            ) { Text("Save") }
            FilledTonalButton(
                onClick = { viewModel.testLocalAiProvider("local_llm") },
                enabled = !isBusy && avail.localLlmConfigured,
                modifier = Modifier.weight(1f).testTag("test_ai_local_llm_button")
            ) { Text("Test") }
        }

        HorizontalDivider(color = NavyBorder)

        // 4. 100% Offline On-Device Smart Structural Analyzer
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("4. On-Device Offline Smart Analyzer", style = MaterialTheme.typography.titleSmall)
                Text("Always ready with zero internet or API keys — detects custom anchors, offsets & geometry locally.", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
            FilledTonalButton(
                onClick = { viewModel.testLocalAiProvider("on_device") },
                enabled = !isBusy,
                modifier = Modifier.testTag("test_ai_on_device_button")
            ) { Text("Verify") }
        }
    }
}
