package com.example.data.repository

import com.example.ai.AiFormatAnalysisResult
import com.example.ai.AiProviderAvailability
import com.example.ai.SignalFormatAiService
import com.example.data.local.AppDatabase
import com.example.data.local.ApplicationSettingEntity
import com.example.data.local.SignalFormatTemplateEntity
import com.example.data.local.SignalJoinedRow
import com.example.data.local.SystemLogEntity
import com.example.domain.model.AppEvent
import com.example.domain.model.ParsedSignal
import com.example.domain.parser.CustomFormatTemplateEngine
import com.example.domain.parser.DefaultRulesEngine
import com.example.domain.parser.ExpectedSignalFields
import com.example.domain.parser.FormatTemplateRuleSpec
import com.example.domain.parser.LearnedTemplateDraft
import com.example.domain.parser.SignalParser
import com.example.domain.parser.TemplateAnchorHints
import com.example.util.TimeUtils
import java.util.Locale

data class FormatParseDecision(
    val signals: List<ParsedSignal>,
    val matchedTemplateId: Long? = null,
    val matchedTemplateName: String? = null,
    val matchedTemplateScope: String? = null
)

data class SaveFormatTemplateResult(
    val template: SignalFormatTemplateEntity,
    val reparsedCount: Int,
    val fixedCount: Int
)

data class LocalAnalysisPreview(
    val currentParsed: List<ParsedSignal>,
    val matchedTemplateId: Long?,
    val matchedTemplateName: String?,
    val matchedTemplateScope: String?,
    val draft: LearnedTemplateDraft?
)

/**
 * Coordinates local template CRUD, offline template learning, dual-provider AI analysis
 * (Gemini via Firebase AI Logic + Groq API), live template matching, and immediate
 * retroactive re-parsing of matching Needs-Review signals.
 */
class FormatTemplateRepository(
    private val db: AppDatabase,
    private val eventBus: EventBus,
    val aiService: SignalFormatAiService = SignalFormatAiService(),
    private val secretStore: com.example.data.local.SecretStore? = null
) {

    suspend fun listTemplates(): List<SignalFormatTemplateEntity> =
        db.formatTemplateDao().getAllTemplates()

    suspend fun getTemplate(id: Long): SignalFormatTemplateEntity? =
        db.formatTemplateDao().getTemplateById(id)

    suspend fun getAiAvailability(): AiProviderAvailability {
        val saved = db.coreDao().getSetting("ai_format_provider").orEmpty().ifBlank { "auto" }
        return aiService.getAvailability(saved)
    }

    suspend fun setDefaultAiProvider(mode: String) {
        val clean = when (mode.trim().lowercase(Locale.US)) {
            "groq_first", "gemini", "gemini_direct", "groq", "local_llm", "on_device" -> mode.trim().lowercase(Locale.US)
            else -> "auto"
        }
        db.coreDao().upsertSetting(ApplicationSettingEntity("ai_format_provider", clean, TimeUtils.utcNowIso()))
        eventBus.emit(AppEvent("templates.changed", null, "ai_provider_changed", clean, TimeUtils.utcNowIso()))
    }

    suspend fun testAiProvider(provider: String): com.example.ai.AiProviderTestResult =
        aiService.testProviderConnection(provider)

    suspend fun saveLocalAiProviderConfig(
        provider: String,
        apiKey: String? = null,
        clearApiKey: Boolean = false,
        model: String? = null,
        baseUrl: String? = null,
        enabled: Boolean? = null
    ): AiProviderAvailability {
        val store = secretStore ?: throw IllegalStateException("Encrypted SecretStore unavailable.")
        val norm = provider.trim().lowercase(Locale.US)
        val now = TimeUtils.utcNowIso()
        val existingJson = runCatching {
            org.json.JSONObject(db.coreDao().getIntegration(norm)?.configJson ?: "{}")
        }.getOrElse { org.json.JSONObject() }

        when (norm) {
            "gemini_ai", "groq_ai" -> {
                if (clearApiKey) {
                    store.removeProviderSecretKeys(norm, listOf("api_key"))
                } else if (!apiKey.isNullOrBlank()) {
                    store.putProviderSecrets(norm, mapOf("api_key" to apiKey.trim()))
                }
                if (model != null) {
                    val m = model.trim()
                    if (m.isNotEmpty()) existingJson.put("model", m) else existingJson.remove("model")
                }
            }
            "local_llm" -> {
                if (clearApiKey) {
                    store.removeProviderSecretKeys(norm, listOf("api_key"))
                } else if (!apiKey.isNullOrBlank()) {
                    store.putProviderSecrets(norm, mapOf("api_key" to apiKey.trim()))
                }
                if (baseUrl != null) existingJson.put("base_url", baseUrl.trim())
                if (model != null) existingJson.put("model", model.trim().ifBlank { "llama3.2" })
                if (enabled != null) existingJson.put("enabled", enabled)
            }
            else -> throw IllegalArgumentException("Unsupported AI provider: $provider")
        }

        val status = when (norm) {
            "local_llm" -> if (existingJson.optBoolean("enabled", false) && existingJson.optString("base_url").isNotBlank()) "configured" else "disabled"
            else -> if (store.getProviderSecrets(norm)["api_key"].isNullOrBlank()) "not_configured" else "configured"
        }
        db.coreDao().upsertIntegration(norm, existingJson.toString(), status, now)
        db.coreDao().insertSystemLog(
            SystemLogEntity(
                createdAt = now,
                severity = "INFO",
                source = "ai_providers",
                message = "Updated local-device AI provider '$norm' (status=$status)"
            )
        )
        eventBus.emit(AppEvent("templates.changed", null, "ai_provider_saved", norm, now))
        return getAiAvailability()
    }

    /**
     * Parses a message using enabled custom templates (Channel -> Category -> Global) alongside
     * the built-in SignalParser. Records template match telemetry when recordTelemetry = true.
     */
    suspend fun parseMessage(
        rawMessage: String,
        channel: String,
        category: String,
        recordTelemetry: Boolean = false
    ): FormatParseDecision {
        val builtin = SignalParser.parseSignals(rawMessage, category, slRules = null, forexRrConfig = null)
        val templates = runCatching { db.formatTemplateDao().getEnabledTemplates() }.getOrDefault(emptyList())
        if (templates.isEmpty()) {
            return FormatParseDecision(signals = builtin)
        }
        val outcome = CustomFormatTemplateEngine.parseWithTemplates(
            rawMessage = rawMessage,
            channel = channel,
            category = category,
            templates = templates,
            builtinResults = builtin
        ) ?: return FormatParseDecision(signals = builtin)

        if (recordTelemetry) {
            runCatching {
                db.formatTemplateDao().incrementMatchCount(outcome.template.id, TimeUtils.utcNowIso())
            }
        }
        return FormatParseDecision(
            signals = outcome.signals,
            matchedTemplateId = outcome.template.id,
            matchedTemplateName = outcome.template.name,
            matchedTemplateScope = outcome.template.scope
        )
    }

    /**
     * Runs current parsers (custom templates + built-in + DefaultRulesEngine) for live preview,
     * and optionally synthesizes & round-trip verifies a new local template draft when expectedFields is supplied.
     */
    suspend fun analyzeLocally(
        rawMessage: String,
        category: String = "",
        channel: String = "",
        expectedFields: ExpectedSignalFields? = null,
        preferOverBuiltin: Boolean = true,
        aiHints: TemplateAnchorHints? = null
    ): LocalAnalysisPreview {
        val decision = parseMessage(rawMessage, channel, category, recordTelemetry = false)
        val slRules = DefaultRulesEngine.rulesFromJson(db.coreDao().getSetting("default_sl_rules"))
        val settings = db.coreDao().getAllSettings().associate { it.key to it.value }
        val forexRr = DefaultRulesEngine.resolveForexRrConfig(settings)
        val ruledSignals = decision.signals.map { sig ->
            val effCat = category.ifBlank { sig.category }
            DefaultRulesEngine.applyPostParseRules(sig, effCat, slRules, forexRr)
        }
        val draft = if (expectedFields != null) {
            CustomFormatTemplateEngine.learnFromExample(
                rawMessage = rawMessage,
                expected = expectedFields,
                category = category,
                channel = channel,
                preferOverBuiltin = preferOverBuiltin,
                aiHints = aiHints
            )
        } else null

        return LocalAnalysisPreview(
            currentParsed = ruledSignals,
            matchedTemplateId = decision.matchedTemplateId,
            matchedTemplateName = decision.matchedTemplateName,
            matchedTemplateScope = decision.matchedTemplateScope,
            draft = draft
        )
    }

    suspend fun analyzeWithAi(
        rawMessage: String,
        category: String = "",
        channel: String = "",
        providerOverride: String? = null
    ): AiFormatAnalysisResult {
        val effectiveMode = providerOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: db.coreDao().getSetting("ai_format_provider").orEmpty().ifBlank { "auto" }
        return aiService.analyzeSignalFormat(
            rawMessage = rawMessage,
            category = category,
            channel = channel,
            providerMode = effectiveMode
        )
    }

    /**
     * Saves or updates a format template and optionally re-parses all matching needs_review / unparsed
     * signals within the template's scope (Channel, Category, or Global) immediately.
     */
    suspend fun saveTemplate(
        id: Long? = null,
        name: String,
        scope: String,
        channelName: String?,
        category: String?,
        priority: Int = 100,
        enabled: Boolean = true,
        source: String = "local_learned",
        sampleMessage: String,
        ruleSpec: FormatTemplateRuleSpec,
        explanation: String? = null,
        reparseMatchingNow: Boolean = true,
        reparseSignalCallback: (suspend (Long, String) -> ParsedSignal?)? = null,
        mergeExistingInScope: Boolean = true
    ): SaveFormatTemplateResult {
        val now = TimeUtils.utcNowIso()
        val normScope = when (scope.trim().lowercase(Locale.US)) {
            "category" -> "category"
            "global" -> "global"
            else -> "channel"
        }
        val cleanChannel = if (normScope == "channel") channelName?.trim()?.takeIf { it.isNotEmpty() } else null
        val cleanCategory = category?.trim()?.takeIf { it.isNotEmpty() }
        val finalScope = if (normScope == "channel" && cleanChannel == null) {
            if (cleanCategory != null) "category" else "global"
        } else if (normScope == "category" && cleanCategory == null) {
            "global"
        } else {
            normScope
        }

        val explicitExisting = if (id != null && id > 0) db.formatTemplateDao().getTemplateById(id) else null
        val scopeMatchedExisting = if (explicitExisting == null && mergeExistingInScope) {
            findMatchingActiveTemplate(finalScope, cleanChannel, cleanCategory)
        } else null
        val existing = explicitExisting ?: scopeMatchedExisting
        val mergedSpec = if (scopeMatchedExisting != null) {
            val prevSpec = FormatTemplateRuleSpec.fromJsonString(scopeMatchedExisting.templateJson)
            CustomFormatTemplateEngine.mergeRuleSpecs(prevSpec, ruleSpec)
        } else {
            ruleSpec
        }
        val mergedSample = if (scopeMatchedExisting != null && sampleMessage.isNotBlank() &&
            !scopeMatchedExisting.sampleMessage.contains(sampleMessage.trim())
        ) {
            "${scopeMatchedExisting.sampleMessage.trim()}\n---\n${sampleMessage.trim()}".take(4000)
        } else {
            sampleMessage.ifBlank { existing?.sampleMessage.orEmpty() }
        }
        val mergedExplanation = if (scopeMatchedExisting != null && !explanation.isNullOrBlank()) {
            val base = existing?.explanation.orEmpty().trim()
            if (base.isBlank() || explanation == base) explanation else "$base | Merged: $explanation".take(1000)
        } else {
            explanation ?: existing?.explanation
        }

        val entity = if (existing != null) {
            existing.copy(
                name = if (explicitExisting != null) name.trim().ifBlank { existing.name } else existing.name.ifBlank { name.trim() },
                scope = finalScope,
                channelName = if (finalScope == "channel") cleanChannel else null,
                category = cleanCategory ?: existing.category,
                priority = if (explicitExisting != null) priority.coerceIn(1, 1000) else maxOf(existing.priority, priority.coerceIn(1, 1000)),
                enabled = if (enabled) 1 else 0,
                source = source.ifBlank { existing.source },
                sampleMessage = mergedSample,
                templateJson = mergedSpec.toJsonString(),
                explanation = mergedExplanation,
                updatedAt = now
            )
        } else {
            SignalFormatTemplateEntity(
                name = name.trim().ifBlank { "Custom Signal Format" },
                scope = finalScope,
                channelName = if (finalScope == "channel") cleanChannel else null,
                category = cleanCategory,
                priority = priority.coerceIn(1, 1000),
                enabled = if (enabled) 1 else 0,
                source = source.ifBlank { "local_learned" },
                sampleMessage = sampleMessage,
                templateJson = mergedSpec.toJsonString(),
                explanation = explanation,
                matchCount = 0,
                lastMatchedAt = null,
                createdAt = now,
                updatedAt = now
            )
        }

        val savedId = if (existing != null) {
            db.formatTemplateDao().updateTemplate(entity)
            existing.id
        } else {
            db.formatTemplateDao().insertTemplate(entity)
        }
        val saved = db.formatTemplateDao().getTemplateById(savedId) ?: entity.copy(id = savedId)

        var reparsedCount = 0
        var fixedCount = 0
        if (reparseMatchingNow && saved.enabled == 1 && reparseSignalCallback != null) {
            val (rep, fix) = reparseMatchingNeedsReview(saved, reparseSignalCallback)
            reparsedCount = rep
            fixedCount = fix
        }

        db.coreDao().insertSystemLog(
            SystemLogEntity(
                createdAt = now,
                severity = "INFO",
                source = "format_templates",
                message = "Saved format template '${saved.name}' (scope=${saved.scope}, source=${saved.source}); reparsed=$reparsedCount, fixed=$fixedCount"
            )
        )
        eventBus.emit(AppEvent("templates.changed", saved.id, "saved", "fixed=$fixedCount", now))
        if (fixedCount > 0) {
            eventBus.emit(AppEvent("signal.changed", null, "template_reparsed", "fixed=$fixedCount", now))
        }
        return SaveFormatTemplateResult(saved, reparsedCount, fixedCount)
    }

    suspend fun findMatchingActiveTemplate(
        scope: String,
        channelName: String?,
        category: String?
    ): SignalFormatTemplateEntity? {
        val normScope = scope.trim().lowercase(Locale.US)
        val normChannel = channelName.orEmpty().trim().lowercase(Locale.US)
        val normCategory = category.orEmpty().trim().lowercase(Locale.US)
        return db.formatTemplateDao().getEnabledTemplates().firstOrNull { tpl ->
            if (!tpl.scope.equals(normScope, ignoreCase = true)) return@firstOrNull false
            when (normScope) {
                "channel" -> normChannel.isNotEmpty() && tpl.channelName.orEmpty().trim().lowercase(Locale.US) == normChannel
                "category" -> normCategory.isNotEmpty() && tpl.category.orEmpty().trim().lowercase(Locale.US) == normCategory
                "global" -> true
                else -> false
            }
        }
    }

    /**
     * Retroactively re-parses ONLY needs_review / unparsed / partial signals within the template's
     * scope, never overwriting manually_corrected signals or already-decided trades.
     */
    suspend fun reparseMatchingNeedsReview(
        template: SignalFormatTemplateEntity,
        reparseSignalCallback: suspend (Long, String) -> ParsedSignal?
    ): Pair<Int, Int> {
        val candidates = findNeedsReviewCandidatesInScope(template)
        var reparsed = 0
        var fixed = 0
        for (row in candidates) {
            reparsed++
            val updated = runCatching {
                reparseSignalCallback(row.id, "template_auto_reparse")
            }.getOrNull()
            if (updated != null && updated.status == "parsed") {
                fixed++
            }
        }
        return reparsed to fixed
    }

    suspend fun toggleTemplateEnabled(id: Long, enabled: Boolean): Boolean {
        val now = TimeUtils.utcNowIso()
        val updated = db.formatTemplateDao().setTemplateEnabled(id, if (enabled) 1 else 0, now)
        if (updated > 0) {
            eventBus.emit(AppEvent("templates.changed", id, if (enabled) "enabled" else "disabled", "", now))
        }
        return updated > 0
    }

    suspend fun deleteTemplate(id: Long): Boolean {
        val deleted = db.formatTemplateDao().deleteTemplateById(id)
        if (deleted > 0) {
            val now = TimeUtils.utcNowIso()
            eventBus.emit(AppEvent("templates.changed", id, "deleted", "", now))
        }
        return deleted > 0
    }

    suspend fun getRecentNeedsReviewSamples(limit: Int = 25): List<SignalJoinedRow> {
        return db.coreDao().getSignalsJoined(limit = 300)
            .filter { row ->
                row.parsingStatus != "manually_corrected" &&
                    (row.parsingStatus in setOf("needs_review", "unparsed", "partial") ||
                        row.manualReviewStatus == "required") &&
                    !row.message.isNullOrBlank()
            }
            .take(limit)
    }

    private suspend fun findNeedsReviewCandidatesInScope(template: SignalFormatTemplateEntity): List<SignalJoinedRow> {
        val normChannel = template.channelName.orEmpty().trim().lowercase(Locale.US)
        val normCategory = template.category.orEmpty().trim().lowercase(Locale.US)
        val allRecent = db.coreDao().getSignalsJoined(limit = 1000)
        return allRecent.filter { row ->
            if (row.parsingStatus == "manually_corrected") return@filter false
            val isNeedsReview = row.parsingStatus in setOf("needs_review", "unparsed", "partial") ||
                row.manualReviewStatus == "required"
            if (!isNeedsReview) return@filter false
            if (row.finalResult in setOf("target_hit", "stop_loss_hit", "tp_then_sl", "breakeven_exit")) {
                return@filter false
            }
            when (template.scope.lowercase(Locale.US)) {
                "channel" -> normChannel.isNotEmpty() && row.channel.orEmpty().trim().lowercase(Locale.US) == normChannel
                "category" -> normCategory.isNotEmpty() && row.category.orEmpty().trim().lowercase(Locale.US) == normCategory
                "global" -> true
                else -> false
            }
        }
    }
}
