package com.example.data.repository

import android.content.Context
import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import com.example.data.local.*
import com.example.data.provider.FyersSymbolMapper
import com.example.data.provider.GoogleSheetsSyncClient
import com.example.data.provider.MarketDataProviders
import com.example.data.provider.OkHttpMarketDataProviders
import com.example.data.provider.ProviderError
import com.example.data.provider.ProviderErrorClassifier
import com.example.ai.SignalFormatAiService
import com.example.domain.model.*
import com.example.domain.parser.CustomFormatTemplateEngine
import com.example.domain.parser.DefaultRulesEngine
import com.example.domain.parser.ExpectedSignalFields
import com.example.domain.parser.FormatTemplateRuleSpec
import com.example.domain.parser.ParserConstants
import com.example.domain.parser.SignalParser
import com.example.domain.parser.TemplateAnchorHints
import com.example.domain.verification.BucketStrikeSlot
import com.example.domain.verification.MultiStrikeComparisonRow
import com.example.domain.verification.OptionsContractHelper
import com.example.domain.verification.SignalLifecyclePolicy
import com.example.domain.verification.StrikeBucket
import com.example.util.JsonUtils
import com.example.util.TimeUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

data class EntrySceneStats(
    val applicable: Boolean,
    val entered: Boolean,
    val outcome: String,
    val maxTpHit: Int,
    val allTargetsHit: Boolean,
    val closedBySlAfterTp: Boolean,
    val pnl: Double
)

data class EnrichedSignal(
    val row: SignalJoinedRow,
    val targets: List<Double>,
    val additionalEntries: List<Double>,
    val events: List<TradeEvent>,
    val legs: List<LegResult>,
    val pnlAmount: Double,
    val pnlCurrency: String,
    val tradesCount: Int,
    val ageMinutes: Double,
    val isAutoScheduled: Boolean,
    val isRecent: Boolean,
    val isManualNeeded: Boolean,
    val isHistorical: Boolean,
    val isDefaultSl: Boolean,
    val isDefaultTp: Boolean,
    val statusReason: String,
    val maxTpHit: Int = 0,
    val allTargetsHit: Boolean = false,
    val closedBySlAfterTp: Boolean = false,
    val tp1PnlAmount: Double = 0.0,
    val tp2PnlAmount: Double = 0.0,
    val tp3PnlAmount: Double = 0.0,
    val highestTpPnlAmount: Double = 0.0,
    val slPnlAmount: Double = 0.0,
    val tpLevels: List<TargetLevelPnl> = emptyList(),
    val monitoringPhase: String = "unscheduled",
    val averageLeg: LegResult? = null,
    val resolvedUnderlying: String? = null,
    val resolvedExpiryDate: String? = null,
    val resolvedContractSymbol: String? = null,
    val dteDays: Long? = null,
    val dteLabel: String? = null,
    val isExpiredContract: Boolean = false,
    val isExpiryDay: Boolean = false,
    val lotSize: Double? = null,
    val lotSizeSource: String? = null,
    val sentAtInstant: Instant? = null
) {
    val closestEntryPct: Double?
        get() {
            val gap = row.closestEntryGap ?: return null
            val entry = row.entryPrice ?: return null
            if (entry <= 0.0) return null
            return DefaultRulesEngine.roundValue(100.0 * gap / entry, 2)
        }

    val averageEntryPrice: Double?
        get() {
            val all = buildList {
                row.entryPrice?.let { add(it) }
                for (ex in additionalEntries) if (ex !in this) add(ex)
            }
            return all.takeIf { it.isNotEmpty() }?.average()?.let { DefaultRulesEngine.roundValue(it, 6) }
        }

    val entry1Leg: LegResult?
        get() = legs.firstOrNull { it.leg == 1 } ?: legs.firstOrNull()

    val entry2Leg: LegResult?
        get() = legs.firstOrNull { it.leg == 2 } ?: legs.getOrNull(1)

    val effectiveAverageLeg: LegResult?
        get() = averageLeg ?: if (legs.size <= 1) legs.firstOrNull() else null

    val breakevenCycles: Int
        get() = legs.filter { !it.analysisOnly }.sumOf { it.breakevenCycles }

    val breakevenConfidenceScore: Int?
        get() = legs.filter { !it.analysisOnly }
            .mapNotNull { it.breakevenConfidenceScore }
            .takeIf { it.isNotEmpty() }
            ?.average()
            ?.let { kotlin.math.round(it).toInt() }

    val breakevenConfidenceTier: String?
        get() = breakevenConfidenceScore?.let {
            when {
                it >= 75 -> "HIGH"
                it >= 45 -> "MEDIUM"
                else -> "LOW"
            }
        }

    fun projectLegForExecutionMode(lg: LegResult, executionMode: String = "standard"): LegResult {
        val normExec = when (executionMode.trim().lowercase(Locale.US)) {
            "breakeven", "be" -> "breakeven"
            "breakeven_strict_manual", "strict", "strict_manual" -> "breakeven_strict_manual"
            else -> "standard"
        }
        if (normExec == "standard") {
            return lg.copy(
                breakevenCycles = 0,
                breakevenConfidenceScore = null,
                breakevenConfidenceTier = null,
                breakevenDwellBars = 0,
                breakevenPeakBufferPts = 0.0,
                breakevenPullbackBars = 0,
                breakevenArmedAt = null,
                breakevenExitAt = null,
                reentryAt = null
            )
        }
        val proj = if (normExec == "breakeven_strict_manual") lg.beStrictSim else lg.beSim
        if (proj == null) return lg
        return lg.copy(
            entered = proj.entered,
            outcome = proj.outcome,
            exitPrice = proj.exitPrice,
            exitTime = proj.exitTime,
            pointsPnl = proj.pointsPnl,
            targetsHit = proj.targetsHit,
            moneyPnl = proj.moneyPnl,
            closedBySlAfterTp = proj.closedBySlAfterTp,
            tp1Pnl = proj.tp1Pnl,
            tp2Pnl = proj.tp2Pnl,
            tp3Pnl = proj.tp3Pnl,
            highestTpPnl = proj.highestTpPnl,
            slPnl = proj.slPnl,
            analysisOnly = proj.analysisOnly,
            breakevenCycles = proj.breakevenCycles,
            breakevenConfidenceScore = proj.confidenceScore,
            breakevenConfidenceTier = proj.confidenceTier,
            breakevenDwellBars = proj.dwellBars,
            breakevenPeakBufferPts = proj.peakBufferPts,
            breakevenPullbackBars = proj.pullbackBars,
            reentryAt = proj.reentryAt
        )
    }

    fun effectiveLegs(executionMode: String = "standard"): List<LegResult> =
        legs.map { projectLegForExecutionMode(it, executionMode) }

    fun effectiveAverageLegForMode(executionMode: String = "standard"): LegResult? =
        effectiveAverageLeg?.let { projectLegForExecutionMode(it, executionMode) }

    fun breakevenCyclesForMode(executionMode: String = "standard", entryMode: String = "combined"): Int {
        val normExec = executionMode.trim().lowercase(Locale.US)
        if (normExec != "breakeven" && normExec != "breakeven_strict_manual" && normExec != "be" && normExec != "strict") {
            return 0
        }
        val normEntry = when (entryMode.trim().lowercase(Locale.US)) {
            "avg", "average", "average_entry" -> "avg"
            "entry1", "entry_1", "e1" -> "entry1"
            "entry2", "entry_2", "e2" -> "entry2"
            else -> "combined"
        }
        return when (normEntry) {
            "entry1" -> entry1Leg?.let { projectLegForExecutionMode(it, normExec).breakevenCycles } ?: 0
            "entry2" -> entry2Leg?.let { projectLegForExecutionMode(it, normExec).breakevenCycles } ?: 0
            "avg" -> effectiveAverageLegForMode(normExec)?.breakevenCycles ?: 0
            else -> effectiveLegs(normExec).filter { !it.analysisOnly }.sumOf { it.breakevenCycles }
        }
    }

    fun breakevenConfidenceForMode(executionMode: String = "standard", entryMode: String = "combined"): Pair<Int?, String?> {
        val normExec = executionMode.trim().lowercase(Locale.US)
        if (normExec != "breakeven" && normExec != "breakeven_strict_manual" && normExec != "be" && normExec != "strict") {
            return null to null
        }
        val normEntry = when (entryMode.trim().lowercase(Locale.US)) {
            "avg", "average", "average_entry" -> "avg"
            "entry1", "entry_1", "e1" -> "entry1"
            "entry2", "entry_2", "e2" -> "entry2"
            else -> "combined"
        }
        val score: Int? = when (normEntry) {
            "entry1" -> entry1Leg?.let { projectLegForExecutionMode(it, normExec).breakevenConfidenceScore }
            "entry2" -> entry2Leg?.let { projectLegForExecutionMode(it, normExec).breakevenConfidenceScore }
            "avg" -> effectiveAverageLegForMode(normExec)?.breakevenConfidenceScore
            else -> effectiveLegs(normExec)
                .filter { !it.analysisOnly }
                .mapNotNull { it.breakevenConfidenceScore }
                .takeIf { it.isNotEmpty() }
                ?.average()
                ?.let { kotlin.math.round(it).toInt() }
        }
        val tier = score?.let {
            when {
                it >= 75 -> "HIGH"
                it >= 45 -> "MEDIUM"
                else -> "LOW"
            }
        }
        return score to tier
    }

    fun effectiveStatus(executionMode: String = "standard"): String {
        val normExec = executionMode.trim().lowercase(Locale.US)
        if (normExec != "breakeven" && normExec != "breakeven_strict_manual" && normExec != "be" && normExec != "strict") {
            return row.verificationStatus
        }
        if (row.verificationStatus == "manual_review") return "manual_review"
        val mainLegs = effectiveLegs(normExec).filter { it.entered && !it.analysisOnly }
        if (mainLegs.isEmpty()) return row.verificationStatus
        return when {
            mainLegs.any { it.outcome == "target_hit" } -> "target_hit"
            mainLegs.any { it.outcome == "ambiguous" } -> "ambiguous"
            mainLegs.any { it.outcome == "entry_hit" } -> "entry_hit"
            mainLegs.any { it.outcome == "breakeven_waiting" } -> "breakeven_waiting"
            mainLegs.any { it.outcome == "stop_loss_hit" } -> "stop_loss_hit"
            mainLegs.all { it.outcome in setOf("breakeven_closed", "missed_reentry") } ->
                if (mainLegs.any { it.outcome == "breakeven_closed" }) "breakeven_closed" else "missed_reentry"
            else -> row.verificationStatus
        }
    }

    fun effectiveTradesCount(executionMode: String = "standard"): Int {
        val normExec = executionMode.trim().lowercase(Locale.US)
        if (normExec != "breakeven" && normExec != "breakeven_strict_manual" && normExec != "be" && normExec != "strict") {
            return tradesCount
        }
        if (row.verificationStatus == "manual_review") return 0
        val effLegs = effectiveLegs(normExec)
        return if (effLegs.isNotEmpty()) effLegs.count { it.entered && !it.analysisOnly } else tradesCount
    }

    private fun pnlForRowOnly(basis: String): Double {
        val b = basis.trim().lowercase(Locale.US)
        val vStatus = row.verificationStatus
        return when (b) {
            "tp2" -> when {
                maxTpHit >= 2 -> tp2PnlAmount
                maxTpHit == 1 -> tp1PnlAmount
                vStatus == "stop_loss_hit" -> slPnlAmount
                else -> 0.0
            }
            "tp3" -> when {
                maxTpHit >= 3 -> tp3PnlAmount
                maxTpHit == 2 -> tp2PnlAmount
                maxTpHit == 1 -> tp1PnlAmount
                vStatus == "stop_loss_hit" -> slPnlAmount
                else -> 0.0
            }
            "highest_tp" -> when {
                vStatus == "target_hit" -> highestTpPnlAmount
                vStatus == "stop_loss_hit" -> slPnlAmount
                else -> 0.0
            }
            else -> when {
                vStatus == "target_hit" -> if (maxTpHit >= 1 && tp1PnlAmount != 0.0) tp1PnlAmount else pnlAmount
                vStatus == "stop_loss_hit" -> if (slPnlAmount != 0.0) slPnlAmount else pnlAmount
                else -> 0.0
            }
        }
    }

    private fun legPnlForBasis(lg: LegResult, basis: String): Double {
        if (!lg.entered) return 0.0
        val b = basis.trim().lowercase(Locale.US)
        val legMaxTp = lg.targetsHit.maxOrNull() ?: 0
        return when (b) {
            "tp2" -> when {
                legMaxTp >= 2 -> lg.tp2Pnl ?: lg.highestTpPnl
                legMaxTp == 1 -> lg.tp1Pnl ?: lg.moneyPnl
                lg.outcome == "stop_loss_hit" -> if (lg.slPnl != 0.0) lg.slPnl else lg.moneyPnl
                else -> 0.0
            }
            "tp3" -> when {
                legMaxTp >= 3 -> lg.tp3Pnl ?: lg.highestTpPnl
                legMaxTp == 2 -> lg.tp2Pnl ?: lg.highestTpPnl
                legMaxTp == 1 -> lg.tp1Pnl ?: lg.moneyPnl
                lg.outcome == "stop_loss_hit" -> if (lg.slPnl != 0.0) lg.slPnl else lg.moneyPnl
                else -> 0.0
            }
            "highest_tp" -> when {
                lg.outcome == "target_hit" -> lg.highestTpPnl
                lg.outcome == "stop_loss_hit" -> if (lg.slPnl != 0.0) lg.slPnl else lg.moneyPnl
                else -> 0.0
            }
            else -> when {
                lg.outcome == "target_hit" -> if (legMaxTp >= 1 && lg.tp1Pnl != null) lg.tp1Pnl else lg.moneyPnl
                lg.outcome == "stop_loss_hit" -> if (lg.slPnl != 0.0) lg.slPnl else lg.moneyPnl
                else -> 0.0
            }
        }
    }

    fun sceneForEntryMode(
        entryMode: String = "combined",
        tpBasis: String = "tp1",
        executionMode: String = "standard"
    ): EntrySceneStats {
        if (row.verificationStatus == "manual_review") {
            return EntrySceneStats(
                applicable = true,
                entered = false,
                outcome = "manual_review",
                maxTpHit = 0,
                allTargetsHit = false,
                closedBySlAfterTp = false,
                pnl = 0.0
            )
        }
        val normExec = when (executionMode.trim().lowercase(Locale.US)) {
            "breakeven", "be" -> "breakeven"
            "breakeven_strict_manual", "strict", "strict_manual" -> "breakeven_strict_manual"
            else -> "standard"
        }
        val normMode = when (entryMode.trim().lowercase(Locale.US)) {
            "avg", "average", "average_entry" -> "avg"
            "entry1", "entry_1", "e1" -> "entry1"
            "entry2", "entry_2", "e2" -> "entry2"
            else -> "combined"
        }
        val useOverlay = normExec != "standard"
        val effLegs = if (useOverlay) effectiveLegs(normExec) else legs
        if (normMode == "combined") {
            if (!useOverlay) {
                return EntrySceneStats(
                    applicable = true,
                    entered = tradesCount > 0 || legs.any { it.entered && !it.analysisOnly },
                    outcome = row.verificationStatus,
                    maxTpHit = maxTpHit,
                    allTargetsHit = allTargetsHit,
                    closedBySlAfterTp = closedBySlAfterTp,
                    pnl = pnlForRowOnly(tpBasis)
                )
            }
            val mainEff = effLegs.filter { it.entered && !it.analysisOnly }
            if (effLegs.isNotEmpty() && mainEff.isNotEmpty()) {
                val effStat = effectiveStatus(normExec)
                val combPnl = DefaultRulesEngine.roundValue(mainEff.sumOf { legPnlForBasis(it, tpBasis) }, 2)
                val combMaxTp = mainEff.flatMap { it.targetsHit }.maxOrNull() ?: 0
                val combAll = targets.isNotEmpty() && mainEff.all { it.targetsHit.size == targets.size }
                val combSlAfterTp = mainEff.any { it.closedBySlAfterTp } &&
                    mainEff.all { it.closedBySlAfterTp || it.outcome == "stop_loss_hit" || it.outcome == "ambiguous" || (targets.isNotEmpty() && it.targetsHit.size == targets.size) }
                return EntrySceneStats(
                    applicable = true,
                    entered = true,
                    outcome = effStat,
                    maxTpHit = combMaxTp,
                    allTargetsHit = combAll,
                    closedBySlAfterTp = combSlAfterTp,
                    pnl = combPnl
                )
            }
            return EntrySceneStats(
                applicable = true,
                entered = tradesCount > 0,
                outcome = row.verificationStatus,
                maxTpHit = maxTpHit,
                allTargetsHit = allTargetsHit,
                closedBySlAfterTp = closedBySlAfterTp,
                pnl = pnlForRowOnly(tpBasis)
            )
        }
        val rawLg: LegResult? = when (normMode) {
            "entry1" -> entry1Leg
            "entry2" -> entry2Leg
            else -> effectiveAverageLeg
        }
        val lg: LegResult? = rawLg?.let { if (useOverlay) projectLegForExecutionMode(it, normExec) else it }
        if (lg != null) {
            val maxHit = lg.targetsHit.maxOrNull() ?: 0
            val allHits = targets.isNotEmpty() && lg.targetsHit.size == targets.size
            val effectiveOutcome = if (!lg.entered && row.verificationStatus in setOf("entry_not_hit", "missed_entry_tp", "missed_entry_sl")) {
                row.verificationStatus
            } else {
                lg.outcome
            }
            return EntrySceneStats(
                applicable = true,
                entered = lg.entered,
                outcome = effectiveOutcome,
                maxTpHit = maxHit,
                allTargetsHit = allHits,
                closedBySlAfterTp = lg.closedBySlAfterTp,
                pnl = legPnlForBasis(lg, tpBasis)
            )
        }
        if (normMode == "entry2") {
            return EntrySceneStats(
                applicable = additionalEntries.isNotEmpty(),
                entered = false,
                outcome = if (additionalEntries.isNotEmpty()) "pending" else "not_applicable",
                maxTpHit = 0,
                allTargetsHit = false,
                closedBySlAfterTp = false,
                pnl = 0.0
            )
        }
        // Fallback for legacy/synthetic rows lacking legs_json (e.g. direct DB fixtures or un-reverified rows)
        if (normMode == "avg" && legs.size >= 2) {
            val enteredLegs = legs.filter { it.entered }
            if (enteredLegs.isNotEmpty()) {
                val avgPnl = DefaultRulesEngine.roundValue(enteredLegs.map { legPnlForBasis(it, tpBasis) }.average(), 2)
                return EntrySceneStats(
                    applicable = true,
                    entered = true,
                    outcome = row.verificationStatus,
                    maxTpHit = maxTpHit,
                    allTargetsHit = allTargetsHit,
                    closedBySlAfterTp = closedBySlAfterTp,
                    pnl = avgPnl
                )
            }
        }
        return EntrySceneStats(
            applicable = true,
            entered = tradesCount > 0,
            outcome = row.verificationStatus,
            maxTpHit = maxTpHit,
            allTargetsHit = allTargetsHit,
            closedBySlAfterTp = closedBySlAfterTp,
            pnl = pnlForRowOnly(tpBasis)
        )
    }

    fun pnlForBasis(basis: String, entryMode: String = "combined", executionMode: String = "standard"): Double =
        sceneForEntryMode(entryMode = entryMode, tpBasis = basis, executionMode = executionMode).pnl
}

data class OverviewData(
    val notifications: Int,
    val parsed: Int,
    val today: Int,
    val todayParsed: Int = 0,
    val selectedCategory: String = "",
    val targetHits: Int,
    val stopLossHits: Int,
    val pending: Int,
    val entryRate: Double,
    val winRate: Double,
    val pnlInr: Double,
    val pnlUsd: Double,
    val categories: List<Pair<String, Int>>,
    val channels: List<Pair<String, Int>>,
    val recentNotifications: List<RawNotificationEntity>,
    val recentSignals: List<EnrichedSignal>,
    val latestSync: SynchronizationLogEntity?,
    val integrations: List<IntegrationEntity>,
    val todayIstLabel: String = ""
)

data class PagedSignalsResult(
    val items: List<EnrichedSignal>,
    val totalCount: Int,
    val offset: Int,
    val limit: Int,
    val hasMore: Boolean,
    val needsReviewCount: Int,
    val summary: FilteredPnlSummary? = null
)

data class InboxChannelItem(
    val channel: String,
    val category: String,
    val totalMessages: Int,
    val todayMessages: Int,
    val parsedCount: Int,
    val needsReviewCount: Int,
    val winsCount: Int = 0,
    val lossesCount: Int = 0,
    val winRate: Double? = null,
    val lastMessage: String,
    val lastTime: String,
    val lastRawId: Long
)

data class InboxChannelHistory(
    val channel: String,
    val category: String,
    val totalCount: Int,
    val parsedCount: Int,
    val needsReviewCount: Int,
    val hasMore: Boolean,
    val messages: List<NotificationJoinedRow>
)

data class SignalChartData(
    val signalId: Long,
    val symbol: String?,
    val resolvedSymbol: String,
    val tradingSymbol: String?,
    val provider: String,
    val direction: String?,
    val notificationTime: String,
    val entryPrice: Double?,
    val additionalEntries: List<Double>,
    val entryMode: String,
    val stopLoss: Double?,
    val targets: List<Double>,
    val verificationStatus: String,
    val detail: String?,
    val entryHitAt: String?,
    val targetHitAt: String?,
    val stopLossHitAt: String?,
    val events: List<TradeEvent>,
    val candles: List<Candle>,
    val referenceSignalTime: String? = null,
    val referenceEntryPrice: Double? = null,
    val priceScaleFactor: Double? = null,
    val rawLevelsJson: String? = null,
    val averageEntryPrice: Double? = null,
    val averageLeg: LegResult? = null,
    val expiryDate: String? = null,
    val resolvedExpiryDate: String? = null,
    val resolvedContractSymbol: String? = null,
    val dteDays: Long? = null,
    val dteLabel: String? = null,
    val isExpiredContract: Boolean = false,
    val expiredNotice: String? = null,
    val lotSize: Double? = null,
    val lotSizeSource: String? = null
)

data class VerifyAndChartResult(
    val verify: ProcessSignalOutput,
    val signal: EnrichedSignal,
    val chart: SignalChartData
)

data class MultiStrikeComparisonSetup(
    val signalId: Long,
    val channel: String,
    val symbol: String,
    val optionType: String,
    val direction: String,
    val signalTimestamp: String,
    val entryTimestamp: String,
    val referenceEntryPrice: Double?,
    val signalStrikePrice: Double?,
    val expiryDate: String?,
    val dteDays: Long?,
    val dteLabel: String?,
    val isExpired: Boolean,
    val canEditStrikes: Boolean,
    val expiredNotice: String?,
    val strikeStep: Double,
    val lotSize: Double,
    val lotSizeSource: String,
    val availableStrikes: List<Double>,
    val defaultLadder: List<BucketStrikeSlot>,
    val rows: List<MultiStrikeComparisonRow>
)

data class SignalEditPayload(
    val symbol: String? = null,
    val hasSymbol: Boolean = false,
    val direction: String? = null,
    val hasDirection: Boolean = false,
    val entryPrice: Double? = null,
    val hasEntryPrice: Boolean = false,
    val additionalEntries: List<Double>? = null,
    val stopLoss: Double? = null,
    val hasStopLoss: Boolean = false,
    val targets: List<Double>? = null,
    val optionType: String? = null,
    val hasOptionType: Boolean = false,
    val strikePrice: Double? = null,
    val hasStrikePrice: Boolean = false,
    val expiryDate: String? = null,
    val hasExpiryDate: Boolean = false,
    val entryMode: String? = null,
    val manualReviewStatus: String? = null,
    val notificationTime: String? = null,
    val verificationTimeframe: String? = null,
    val reschedule: Boolean = false,
    val revertToRawScale: Boolean = false
)

data class SignalUpdateOutcome(
    val updated: Boolean,
    val normalizedSymbol: String? = null,
    val forexRrApplied: Boolean = false,
    val forexRrNote: String? = null
)

class SignalRepository(
    private val context: Context?,
    val db: AppDatabase,
    val secretStore: SecretStore,
    val providers: MarketDataProviders,
    val ingestionService: SignalIngestionService,
    val verificationService: VerificationService,
    val syncClient: GoogleSheetsSyncClient,
    val eventBus: EventBus,
    aiService: SignalFormatAiService? = null
) {
    val aiService: SignalFormatAiService = aiService ?: SignalFormatAiService(
        runtimeCredentialsProvider = { readRuntimeAiCredentials() }
    )
    val formatTemplates = FormatTemplateRepository(db, eventBus, this.aiService, secretStore)
    val playground = PlaygroundRepository(db, verificationService, eventBus)

    private suspend fun readRuntimeAiCredentials(): com.example.ai.RuntimeAiCredentials {
        val geminiSecrets = secretStore.getProviderSecrets("gemini_ai")
        val groqSecrets = secretStore.getProviderSecrets("groq_ai")
        val localSecrets = secretStore.getProviderSecrets("local_llm")
        val geminiCfg = runCatching { JSONObject(db.coreDao().getIntegration("gemini_ai")?.configJson ?: "{}") }.getOrElse { JSONObject() }
        val groqCfg = runCatching { JSONObject(db.coreDao().getIntegration("groq_ai")?.configJson ?: "{}") }.getOrElse { JSONObject() }
        val localCfg = runCatching { JSONObject(db.coreDao().getIntegration("local_llm")?.configJson ?: "{}") }.getOrElse { JSONObject() }
        return com.example.ai.RuntimeAiCredentials(
            geminiDeviceApiKey = geminiSecrets["api_key"].orEmpty(),
            geminiDirectModel = geminiCfg.optString("model", "gemini-3.5-flash-lite").ifBlank { "gemini-3.5-flash-lite" },
            groqDeviceApiKey = groqSecrets["api_key"].orEmpty(),
            groqModel = groqCfg.optString("model", "openai/gpt-oss-120b").ifBlank { "openai/gpt-oss-120b" },
            localLlmEnabled = localCfg.optBoolean("enabled", false),
            localLlmBaseUrl = localCfg.optString("base_url", "").trim(),
            localLlmModel = localCfg.optString("model", "llama3.2").ifBlank { "llama3.2" },
            localLlmApiKey = localSecrets["api_key"].orEmpty()
        )
    }
    private val istZone = ZoneOffset.ofHoursMinutes(5, 30)
    private val angelDateFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(istZone)

    private data class CachedSettingsBundle(
        val version: Long,
        val settings: Map<String, String>,
        val rules: Map<String, DefaultSlCategoryRule>,
        val initialWait: Int,
        val repeatMins: Int,
        val fastPhaseMins: Int,
        val extendedIntervalMins: Int,
        val entryExpiryHours: Long,
        val monitorDays: Long,
        val teaserWindowMins: Long
    )

    private data class CachedEntry<T>(
        val version: Long,
        val savedAtMs: Long,
        val value: T
    )

    @Volatile
    private var settingsCache: CachedSettingsBundle? = null
    @Volatile
    private var channelsByCategoryCache: CachedEntry<Pair<List<String>, Map<String, List<String>>>>? = null
    @Volatile
    private var channelGroupsCache: CachedEntry<List<ChannelGroupSummary>>? = null
    private val overviewCache = ConcurrentHashMap<String, CachedEntry<OverviewData>>()
    private val analyticsCache = ConcurrentHashMap<String, CachedEntry<List<FilteredChannelAnalyticsRow>>>()
    private val signalsSetCache = ConcurrentHashMap<String, CachedEntry<List<EnrichedSignal>>>()
    private val sqlSummaryCache = ConcurrentHashMap<String, CachedEntry<Pair<Int, FilteredPnlSummary>>>()
    private val inboxChannelsCache = ConcurrentHashMap<String, CachedEntry<List<InboxChannelItem>>>()
    private val inboxMessagesCache = ConcurrentHashMap<String, CachedEntry<InboxChannelHistory>>()
    private val inboxChannelStatsCache = ConcurrentHashMap<String, CachedEntry<InboxChannelStats>>()
    @Volatile
    private var apiHealthCache: CachedEntry<ApiHealthSummary>? = null

    fun invalidateCaches(bumpVersion: Boolean = false) {
        if (bumpVersion) eventBus.bumpMutationVersion()
        settingsCache = null
        channelsByCategoryCache = null
        channelGroupsCache = null
        overviewCache.clear()
        analyticsCache.clear()
        signalsSetCache.clear()
        sqlSummaryCache.clear()
        inboxChannelsCache.clear()
        inboxMessagesCache.clear()
        inboxChannelStatsCache.clear()
        apiHealthCache = null
    }

    private suspend fun getCachedSettingsBundle(): CachedSettingsBundle {
        val ver = eventBus.mutationVersion
        val existing = settingsCache
        if (existing != null && existing.version == ver) return existing
        val map = db.coreDao().getAllSettings().associate { it.key to it.value }
        val bundle = CachedSettingsBundle(
            version = ver,
            settings = map,
            rules = DefaultRulesEngine.rulesFromJson(map["default_sl_rules"]),
            initialWait = map["verification_initial_wait_minutes"]?.toIntOrNull() ?: 15,
            repeatMins = map["verification_repeat_minutes"]?.toIntOrNull() ?: 15,
            fastPhaseMins = map["verification_fast_phase_minutes"]?.toIntOrNull() ?: 60,
            extendedIntervalMins = map["verification_extended_interval_minutes"]?.toIntOrNull() ?: 60,
            entryExpiryHours = map["verification_entry_expiry_hours"]?.toLongOrNull()
                ?: SignalLifecyclePolicy.DEFAULT_ENTRY_EXPIRY_HOURS,
            monitorDays = SignalLifecyclePolicy.resolveTradeMonitorDays(map),
            teaserWindowMins = (map["teaser_link_window_minutes"]?.toLongOrNull()
                ?: SignalIngestionService.DEFAULT_TEASER_LINK_WINDOW_MINUTES).coerceAtLeast(1L)
        )
        settingsCache = bundle
        return bundle
    }

    suspend fun saveFormatTemplateAndReparse(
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
        reparseMatchingNow: Boolean = true
    ): SaveFormatTemplateResult {
        return formatTemplates.saveTemplate(
            id = id,
            name = name,
            scope = scope,
            channelName = channelName,
            category = category,
            priority = priority,
            enabled = enabled,
            source = source,
            sampleMessage = sampleMessage,
            ruleSpec = ruleSpec,
            explanation = explanation,
            reparseMatchingNow = reparseMatchingNow,
            reparseSignalCallback = { sid, runType -> reparseSignal(sid, runType) }
        )
    }

    suspend fun reparseScopeForTemplate(templateId: Long): Pair<Int, Int> {
        val tpl = formatTemplates.getTemplate(templateId) ?: return 0 to 0
        val res = formatTemplates.reparseMatchingNeedsReview(tpl) { sid, runType ->
            reparseSignal(sid, runType)
        }
        if (res.second > 0) {
            eventBus.emit(AppEvent("signal.changed", null, "template_reparsed", "fixed=${res.second}", TimeUtils.utcNowIso()))
        }
        return res
    }

    suspend fun learnFormatFromQuickFix(
        signalId: Long,
        edit: SignalEditPayload,
        templateName: String,
        scope: String,
        offsetMode: String = "absolute",
        reparseMatchingNow: Boolean = true,
        aiHints: TemplateAnchorHints? = null
    ): SaveFormatTemplateResult? {
        val joined = db.coreDao().getSignalJoinedById(signalId) ?: return null
        val rawMessage = joined.message.orEmpty().trim()
        if (rawMessage.isEmpty()) return null
        val effCat = joined.signalCategory?.takeIf { it.isNotBlank() } ?: joined.category.orEmpty()
        val rawSymbol = (edit.symbol ?: joined.symbol)?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
        val optType = edit.optionType ?: joined.optionType
        val normalizedSym = if (rawSymbol != null &&
            DefaultRulesEngine.normalizeSlCategory(effCat, rawSymbol, optType) == "FOREX"
        ) {
            val compact = rawSymbol.replace("/", "").replace(" ", "")
            ParserConstants.FOREX_SYMBOL_ALIASES[compact] ?: compact
        } else {
            rawSymbol
        }
        val expected = ExpectedSignalFields(
            symbol = normalizedSym,
            direction = edit.direction ?: joined.direction,
            entryPrice = edit.entryPrice ?: joined.entryPrice,
            additionalEntries = edit.additionalEntries.orEmpty(),
            stopLoss = edit.stopLoss,
            targets = edit.targets.orEmpty(),
            optionType = optType,
            strikePrice = edit.strikePrice,
            expiryDate = edit.expiryDate,
            entryMode = edit.entryMode.orEmpty().ifBlank { "limit" },
            offsetMode = offsetMode
        )
        val draft = CustomFormatTemplateEngine.learnFromExample(
            rawMessage = rawMessage,
            expected = expected,
            category = effCat,
            channel = joined.channel.orEmpty(),
            preferOverBuiltin = true,
            aiHints = aiHints
        )
        return saveFormatTemplateAndReparse(
            name = templateName.trim().ifBlank { draft.suggestedName },
            scope = scope,
            channelName = joined.channel,
            category = joined.category,
            source = if (aiHints != null) "ai_quick_fix_learned" else "quick_fix_learned",
            sampleMessage = rawMessage,
            ruleSpec = draft.ruleSpec,
            explanation = draft.explanation,
            reparseMatchingNow = reparseMatchingNow
        )
    }

    suspend fun getSettings(): Map<String, String> = getCachedSettingsBundle().settings

    suspend fun saveSettings(values: Map<String, String>) {
        val now = TimeUtils.utcNowIso()
        val core = db.coreDao()
        val normalized = linkedMapOf<String, String>()
        normalized.putAll(values)
        val rawDays = values["verification_expiry_days"]
        if (rawDays != null) {
            val safeDays = SignalLifecyclePolicy.resolveTradeMonitorDays(rawDays)
            normalized["verification_expiry_days"] = safeDays.toString()
            normalized["verification_expiry_hours"] = (safeDays * 24L).toString()
        }
        values["forex_rr_1to1_enabled"]?.let { rawEnabled ->
            normalized["forex_rr_1to1_enabled"] = rawEnabled.trim().equals("true", ignoreCase = true).toString()
        }
        values["forex_default_sl_points"]?.let { rawPts ->
            val safePts = rawPts.trim().toDoubleOrNull()?.coerceIn(0.5, 5000.0) ?: DefaultRulesEngine.DEFAULT_FOREX_SL_POINTS
            normalized["forex_default_sl_points"] = DefaultRulesEngine.formatG(safePts)
        }
        values["forex_default_sl_pips"]?.let { rawPips ->
            val safePips = rawPips.trim().toDoubleOrNull()?.coerceIn(1.0, 10000.0) ?: DefaultRulesEngine.DEFAULT_FOREX_SL_PIPS
            normalized["forex_default_sl_pips"] = DefaultRulesEngine.formatG(safePips)
        }
        values["default_oil_feed"]?.let { rawOil ->
            normalized["default_oil_feed"] = VerificationService.normalizeOilFeedId(rawOil)
        }
        for ((k, v) in normalized) {
            core.upsertSetting(ApplicationSettingEntity(k, v, now))
        }
        invalidateCaches()
        eventBus.emit(AppEvent("server.status", null, "settings_updated", null, now))
    }

    suspend fun getDefaultOilFeed(): String =
        VerificationService.normalizeOilFeedId(getSettings()["default_oil_feed"])

    suspend fun setDefaultOilFeed(oilFeed: String): String {
        val normalized = VerificationService.normalizeOilFeedId(oilFeed)
        if (oilFeed.isNotBlank() && normalized.isBlank()) {
            throw IllegalArgumentException("Unsupported crude oil feed: $oilFeed")
        }
        saveSettings(mapOf("default_oil_feed" to normalized))
        return normalized
    }

    suspend fun reconcileStaleSchedules(): Int = verificationService.reconcileStaleSchedules()

    suspend fun getDefaultSlRules(): MutableMap<String, DefaultSlCategoryRule> =
        DefaultRulesEngine.rulesFromJson(db.coreDao().getSetting("default_sl_rules"))

    suspend fun getDefaultSlRulesWithRecordedSymbols(): MutableMap<String, DefaultSlCategoryRule> {
        val rules = getDefaultSlRules()
        val recorded = db.coreDao().getDistinctSignalSymbols()
        for (rec in recorded) {
            val sym = rec.symbol?.trim()?.uppercase(Locale.US).orEmpty()
            if (sym.isEmpty()) continue
            val cat = DefaultRulesEngine.normalizeSlCategory(rec.category, sym, rec.optionType)
            val block = rules.getOrPut(cat) { DefaultSlCategoryRule() }
            val key = DefaultRulesEngine.canonicalRuleSymbolKey(cat, sym, rec.optionType)
            if (key.isNotEmpty() && !block.symbols.containsKey(key)) {
                block.symbols[key] = DefaultSlSymbolRule()
            }
        }
        val sorted = linkedMapOf<String, DefaultSlCategoryRule>()
        for ((cat, block) in rules) {
            val sortedSymbols = linkedMapOf<String, DefaultSlSymbolRule>()
            block.symbols.keys.sorted().forEach { k ->
                block.symbols[k]?.let { sortedSymbols[k] = it }
            }
            sorted[cat] = block.copy(
                lotSize = if (cat in setOf("MCX", "FOREX")) null else block.lotSize,
                symbols = sortedSymbols
            )
        }
        return sorted
    }

    suspend fun saveDefaultSlRules(rules: Map<String, DefaultSlCategoryRule>): Int {
        val now = TimeUtils.utcNowIso()
        val sanitized = linkedMapOf<String, DefaultSlCategoryRule>()
        for ((cat, block) in rules) {
            sanitized[cat] = if (cat in setOf("MCX", "FOREX")) block.copy(lotSize = null) else block
        }
        db.coreDao().upsertSetting(ApplicationSettingEntity("default_sl_rules", DefaultRulesEngine.rulesToJson(sanitized), now))
        val recalculated = verificationService.recalculateAllTradeResultsPnl(sanitized)
        db.coreDao().insertSystemLog(
            SystemLogEntity(
                createdAt = now,
                severity = "INFO",
                source = "settings",
                message = "Updated Default SL, TP1-TP3, and Lot/Dollar sizing rules (recalculated $recalculated verified trades)"
            )
        )
        invalidateCaches()
        eventBus.emit(AppEvent("signal.changed", null, "rules_updated", "recalculated=$recalculated", now))
        return recalculated
    }

    suspend fun applyDefaultRulesToMissing(): Pair<Int, Int> {
        val rules = getDefaultSlRules()
        val forexRrConfig = DefaultRulesEngine.resolveForexRrConfig(getSettings())
        val candidates = db.coreDao().getSignalsMissingDefaults()
        var updated = 0
        val now = TimeUtils.utcNowIso()
        db.withTransaction {
            val core = db.coreDao()
            for (row in candidates) {
                val origSl = row.stopLoss
                val origTargets = JsonUtils.jsonToDoubleList(row.targets)
                var item = ParsedSignal(
                    category = row.category.orEmpty(),
                    symbol = row.symbol,
                    direction = row.direction,
                    entryPrice = row.entryPrice,
                    additionalEntries = JsonUtils.jsonToDoubleList(row.additionalEntries),
                    stopLoss = origSl,
                    targets = origTargets,
                    optionType = row.optionType,
                    status = row.parsingStatus.ifBlank { "parsed" },
                    explanation = row.parsingExplanation.orEmpty()
                )
                item = DefaultRulesEngine.applyPostParseRules(item, row.category.orEmpty(), rules, forexRrConfig)
                if (item.stopLoss != origSl || item.targets != origTargets) {
                    core.updateSignalDefaults(
                        id = row.id,
                        stopLoss = item.stopLoss,
                        targets = JsonUtils.doubleListToJson(item.targets),
                        explanation = item.explanation,
                        updatedAt = now
                    )
                    updated++
                }
            }
            core.insertSystemLog(SystemLogEntity(createdAt = now, severity = "INFO", source = "settings", message = "Applied Default SL/TPs to $updated existing signals"))
        }
        if (updated > 0) eventBus.emit(AppEvent("signal.changed", null, "defaults_applied", "updated=$updated", now))
        return candidates.size to updated
    }

    suspend fun getOverview(
        category: String = "",
        now: Instant = Instant.now(),
        includeExtras: Boolean = true
    ): OverviewData {
        val core = db.coreDao()
        val todayIst = SignalLifecyclePolicy.todayIst(now)
        val todayIstLabel = SignalLifecyclePolicy.formatIstDateLabel(todayIst)
        val (todayStartUtc, todayEndUtc) = SignalLifecyclePolicy.istDayBoundsUtc(todayIst)
        val todayStartIso = todayStartUtc.toString()
        val todayEndIso = todayEndUtc.toString()
        val wideStartIso = todayStartUtc.minusSeconds(86_400L).toString()
        val selectedCat = if (category.isBlank()) "" else canonicalCategory(category)
        val ver = eventBus.mutationVersion
        val cacheKey = "$selectedCat|$todayIst|${if (includeExtras) "full" else "lean"}"
        val nowWallMs = System.currentTimeMillis()
        overviewCache[cacheKey]?.let { cached ->
            if (cached.version == ver && (nowWallMs - cached.savedAtMs) < 15_000L) {
                return cached.value
            }
        }

        val catMap = linkedMapOf<String, Int>()
        for (name in CATEGORY_ALIASES.keys) catMap[name] = 0
        for (item in core.getCategoryDistribution()) {
            val canon = canonicalCategory(item.name.orEmpty())
            catMap[canon] = (catMap[canon] ?: 0) + item.value
        }

        val cfg = getCachedSettingsBundle()
        val initWait = cfg.initialWait
        val repeatMins = cfg.repeatMins
        val fastPhaseMins = cfg.fastPhaseMins
        val extendedIntervalMins = cfg.extendedIntervalMins
        val entryExpiryHours = cfg.entryExpiryHours
        val monitorDays = cfg.monitorDays
        val teaserWindowMins = cfg.teaserWindowMins
        val rules = cfg.rules

        val aliases = if (selectedCat.isBlank()) null else categoryAliasesFor(selectedCat)
        val placeholders = aliases?.joinToString(",") { "?" }
        val aliasArgs = aliases?.toTypedArray<Any>() ?: emptyArray()
        val notTeaserRef = "(r.duplicate_reason IS NULL OR r.duplicate_reason NOT LIKE 'teaser_reference:%')"
        val effCatSql = "LOWER(COALESCE(NULLIF(TRIM(s.signal_category),''), r.category, ''))"
        val rawCatWhere = if (placeholders != null) " AND LOWER(COALESCE(r.category,'')) IN ($placeholders)" else ""
        val sigCatWhere = if (placeholders != null) " AND $effCatSql IN ($placeholders)" else ""

        val rawCounts = core.queryOverviewRawCounts(
            SimpleSQLiteQuery(
                "SELECT COUNT(*) AS total_notifications, " +
                    "COALESCE(SUM(CASE WHEN COALESCE(r.notification_time, r.received_at) >= ? " +
                    "AND COALESCE(r.notification_time, r.received_at) < ? THEN 1 ELSE 0 END), 0) AS today_notifications " +
                    "FROM raw_notifications r WHERE r.is_duplicate = 0 AND $notTeaserRef$rawCatWhere",
                arrayOf<Any>(todayStartIso, todayEndIso, *aliasArgs)
            )
        )
        val total = rawCounts?.totalNotifications ?: 0
        val today = rawCounts?.todayNotifications ?: 0

        val sigStats = core.queryOverviewSignalStats(
            SimpleSQLiteQuery(
                "SELECT " +
                    "COALESCE(SUM(CASE WHEN s.parsing_status = 'parsed' THEN 1 ELSE 0 END), 0) AS parsed, " +
                    "COALESCE(SUM(CASE WHEN s.parsing_status <> 'teaser_linked' AND s.verification_status IN ('target_hit','stop_loss_hit') THEN 1 ELSE 0 END), 0) AS verified, " +
                    "COALESCE(SUM(CASE WHEN s.parsing_status <> 'teaser_linked' AND s.verification_status = 'target_hit' THEN 1 ELSE 0 END), 0) AS targets, " +
                    "COALESCE(SUM(CASE WHEN s.parsing_status <> 'teaser_linked' AND s.verification_status = 'stop_loss_hit' THEN 1 ELSE 0 END), 0) AS stops, " +
                    "COALESCE(SUM(CASE WHEN s.parsing_status NOT IN ('waiting_setup','teaser_linked') AND s.verification_status = 'pending' THEN 1 ELSE 0 END), 0) AS pending, " +
                    "COALESCE(SUM(CASE WHEN s.parsing_status <> 'teaser_linked' AND s.verification_status IN ('entry_hit','target_hit','stop_loss_hit','ambiguous') THEN 1 ELSE 0 END), 0) AS entered, " +
                    "COALESCE(SUM(CASE WHEN s.parsing_status = 'parsed' AND COALESCE(r.notification_time, r.received_at) >= ? AND COALESCE(r.notification_time, r.received_at) < ? THEN 1 ELSE 0 END), 0) AS today_parsed, " +
                    "ROUND(COALESCE(SUM(CASE WHEN tr.signal_id IS NOT NULL AND s.parsing_status <> 'teaser_linked' AND s.verification_status <> 'manual_review' AND tr.pnl_currency = 'INR' THEN tr.pnl_amount ELSE 0.0 END), 0.0), 2) AS pnl_inr, " +
                    "ROUND(COALESCE(SUM(CASE WHEN tr.signal_id IS NOT NULL AND s.parsing_status <> 'teaser_linked' AND s.verification_status <> 'manual_review' AND tr.pnl_currency = 'USD' THEN tr.pnl_amount ELSE 0.0 END), 0.0), 2) AS pnl_usd " +
                    "FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id " +
                    "LEFT JOIN trade_results tr ON tr.signal_id = s.id " +
                    "WHERE r.is_duplicate = 0 AND $notTeaserRef$sigCatWhere",
                arrayOf<Any>(todayStartIso, todayEndIso, *aliasArgs)
            )
        )
        val parsed = sigStats?.parsed ?: 0
        val verified = sigStats?.verified ?: 0
        val targets = sigStats?.targets ?: 0
        val stops = sigStats?.stops ?: 0
        val pending = sigStats?.pending ?: 0
        val entered = sigStats?.entered ?: 0
        val todayParsed = sigStats?.todayParsed ?: 0
        val pnlInr = sigStats?.pnlInr ?: 0.0
        val pnlUsd = sigStats?.pnlUsd ?: 0.0

        val recentWhere = buildList {
            add("r.is_duplicate = 0")
            add(notTeaserRef)
            add("s.parsing_status <> 'teaser_linked'")
            add("(r.notification_time >= ? OR ((r.notification_time IS NULL OR r.notification_time = '') AND r.received_at >= ?))")
            if (placeholders != null) add("$effCatSql IN ($placeholders)")
        }
        val recentArgs = mutableListOf<Any>(wideStartIso, wideStartIso)
        recentArgs.addAll(aliasArgs)
        val recentSql =
            "SELECT s.*, r.received_at, r.notification_time, r.source_app, r.channel, " +
                "COALESCE(NULLIF(TRIM(s.signal_category),''), r.category) AS category, r.title, r.message, " +
                "r.notification_id, r.is_duplicate, r.duplicate_of, r.duplicate_reason, r.duplicate_group_id, " +
                "vs.first_scheduled_at, vs.next_scheduled_at, vs.last_verified_at, vs.last_result, " +
                "vs.status AS scheduler_status, vs.timeframe AS verification_timeframe, " +
                "tr.entry_hit_at, tr.target_hit_at, tr.stop_loss_hit_at, tr.events_json, tr.detail AS trade_detail, " +
                "tr.pnl_amount, tr.pnl_currency, tr.trades_count, tr.legs_json, " +
                "tr.max_tp_hit, tr.all_targets_hit, tr.closed_by_sl_after_tp, " +
                "tr.tp1_pnl_amount, tr.tp2_pnl_amount, tr.tp3_pnl_amount, tr.highest_tp_pnl_amount, tr.sl_pnl_amount, tr.tp_levels_json " +
                "FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id " +
                "LEFT JOIN verification_schedules vs ON vs.signal_id = s.id " +
                "LEFT JOIN trade_results tr ON tr.signal_id = s.id " +
                "WHERE ${recentWhere.joinToString(" AND ")} " +
                "ORDER BY COALESCE(r.notification_time, r.received_at) DESC, s.id DESC LIMIT 250"
        val recentSignals = core.querySignalsJoined(SimpleSQLiteQuery(recentSql, recentArgs.toTypedArray()))
            .map { it to TimeUtils.notificationInstant(it.notificationTime, it.receivedAt) }
            .filter { (_, sentAt) -> SignalLifecyclePolicy.isOnIstDate(sentAt, todayIst) }
            .sortedWith(
                compareByDescending<Pair<SignalJoinedRow, Instant>> { it.second }
                    .thenByDescending { it.first.id }
            )
            .take(30)
            .map { (row, sentAt) ->
                enrichSignal(
                    row = row,
                    initialWait = initWait,
                    repeatMins = repeatMins,
                    fastPhaseMins = fastPhaseMins,
                    extendedIntervalMins = extendedIntervalMins,
                    rules = rules,
                    entryExpiryHours = entryExpiryHours,
                    monitorDays = monitorDays,
                    teaserWindowMins = teaserWindowMins,
                    leanListMode = true,
                    nowUtc = now,
                    precomputedSentAt = sentAt
                )
            }

        val channels = if (placeholders == null) {
            core.getChannelDistribution().map { (it.name ?: "Unknown") to it.value }
        } else {
            core.queryNamedCounts(
                SimpleSQLiteQuery(
                    "SELECT COALESCE(NULLIF(TRIM(r.channel),''), 'Unknown') AS name, COUNT(*) AS value " +
                        "FROM raw_notifications r WHERE r.is_duplicate = 0 AND $notTeaserRef$rawCatWhere " +
                        "GROUP BY COALESCE(NULLIF(TRIM(r.channel),''), 'Unknown') ORDER BY value DESC LIMIT 12",
                    aliasArgs
                )
            ).map { (it.name ?: "Unknown") to it.value }
        }

        val recentRaw = if (!includeExtras) {
            emptyList()
        } else if (placeholders == null) {
            core.getRecentRawNotifications()
        } else {
            core.queryRawNotifications(
                SimpleSQLiteQuery(
                    "SELECT * FROM raw_notifications r WHERE LOWER(COALESCE(r.category,'')) IN ($placeholders) ORDER BY r.id DESC LIMIT 8",
                    aliasArgs
                )
            )
        }

        val result = OverviewData(
            notifications = total,
            parsed = parsed,
            today = today,
            todayParsed = todayParsed,
            selectedCategory = selectedCat,
            targetHits = targets,
            stopLossHits = stops,
            pending = pending,
            entryRate = DefaultRulesEngine.roundValue(100.0 * entered / maxOf(parsed, 1), 1),
            winRate = DefaultRulesEngine.roundValue(100.0 * targets / maxOf(verified, 1), 1),
            pnlInr = pnlInr,
            pnlUsd = pnlUsd,
            categories = catMap.entries.map { it.key to it.value },
            channels = channels,
            recentNotifications = recentRaw,
            recentSignals = recentSignals,
            latestSync = core.getLatestSyncLog(),
            integrations = if (includeExtras) core.getAllIntegrations() else emptyList(),
            todayIstLabel = todayIstLabel
        )
        if (overviewCache.size > 12) overviewCache.clear()
        overviewCache[cacheKey] = CachedEntry(ver, System.currentTimeMillis(), result)
        return result
    }

    suspend fun getSignals(
        category: String = "",
        channel: String = "",
        symbol: String = "",
        status: String = "",
        notificationFilter: String = "all",
        dateFrom: String = "",
        dateTo: String = "",
        tpFilter: String = "",
        groupId: Long? = null,
        limit: Int = 500,
        executionMode: String = "standard",
        leanListMode: Boolean = false
    ): List<EnrichedSignal> {
        val normExec = normalizeExecutionMode(executionMode)
        val safeLimit = limit.coerceIn(1, 10000)
        val ver = eventBus.mutationVersion
        val cacheKey = buildString {
            append(category.trim().lowercase(Locale.US)).append('|')
            append(channel.trim().lowercase(Locale.US)).append('|')
            append(symbol.trim().uppercase(Locale.US)).append('|')
            append(status.trim().lowercase(Locale.US)).append('|')
            append(notificationFilter.trim().lowercase(Locale.US)).append('|')
            append(dateFrom.trim()).append('|')
            append(dateTo.trim()).append('|')
            append(tpFilter.trim().lowercase(Locale.US)).append('|')
            append(groupId ?: 0L).append('|')
            append(safeLimit).append('|')
            append(normExec).append('|')
            append(leanListMode)
        }
        signalsSetCache[cacheKey]?.let { cached ->
            if (cached.version == ver) return cached.value
        }

        val cfg = getCachedSettingsBundle()
        val initialWait = cfg.initialWait
        val repeatMins = cfg.repeatMins
        val fastPhaseMins = cfg.fastPhaseMins
        val extendedIntervalMins = cfg.extendedIntervalMins
        val entryExpiryHours = cfg.entryExpiryHours
        val monitorDays = cfg.monitorDays
        val teaserWindowMins = cfg.teaserWindowMins
        val rules = cfg.rules

        val where = mutableListOf<String>()
        val args = mutableListOf<Any>()

        val parsedFromIst = dateFrom.trim().takeIf { it.isNotEmpty() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val parsedToIst = dateTo.trim().takeIf { it.isNotEmpty() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

        if (category.isNotBlank()) {
            val aliases = categoryAliasesFor(category)
            where += "LOWER(COALESCE(NULLIF(TRIM(s.signal_category),''), r.category, '')) IN (${aliases.joinToString(",") { "?" }})"
            args.addAll(aliases)
        }
        if (channel.isNotBlank()) {
            where += "LOWER(TRIM(COALESCE(r.channel,''))) = LOWER(TRIM(?))"
            args += channel
        }
        if (groupId != null && groupId > 0L) {
            where += "EXISTS (SELECT 1 FROM channel_group_members cgm WHERE cgm.group_id = ? AND LOWER(TRIM(cgm.channel_name)) = LOWER(TRIM(COALESCE(r.channel,''))))"
            args += groupId
        }
        if (symbol.isNotBlank()) {
            where += "s.symbol = ?"
            args += symbol
        }
        if (parsedFromIst != null) {
            where += "substr(COALESCE(r.notification_time, r.received_at), 1, 10) >= ?"
            args += parsedFromIst.minusDays(1).toString()
        } else if (dateFrom.isNotBlank()) {
            where += "substr(COALESCE(r.notification_time, r.received_at), 1, 10) >= ?"
            args += dateFrom.trim()
        }
        if (parsedToIst != null) {
            where += "substr(COALESCE(r.notification_time, r.received_at), 1, 10) <= ?"
            args += parsedToIst.plusDays(1).toString()
        } else if (dateTo.isNotBlank()) {
            where += "substr(COALESCE(r.notification_time, r.received_at), 1, 10) <= ?"
            args += dateTo.trim()
        }

        when (notificationFilter.lowercase(Locale.US)) {
            "primary" -> where += "r.is_duplicate = 0 AND (r.duplicate_reason IS NULL OR (r.duplicate_reason NOT LIKE 'signal_update:%' AND r.duplicate_reason NOT LIKE 'teaser_reference:%')) AND s.parsing_status <> 'teaser_linked'"
            "duplicates" -> where += "r.is_duplicate = 1"
            "updates" -> where += "r.is_duplicate = 0 AND r.duplicate_reason LIKE 'signal_update:%'"
            "references" -> where += "r.is_duplicate = 0 AND (r.duplicate_reason LIKE 'teaser_reference:%' OR s.parsing_status = 'teaser_linked')"
        }

        val st = status.trim().lowercase(Locale.US)
        val deferStatusToSimulation = normExec != "standard" && st in setOf(
            "verified", "decided", "entry_hit", "target_hit", "stop_loss_hit",
            "breakeven_closed", "missed_reentry", "breakeven_waiting", "ambiguous"
        )
        if (!deferStatusToSimulation) {
            when (st) {
                "waiting_setup" -> where += "s.parsing_status = 'waiting_setup'"
                "needs_review" -> where += "(s.parsing_status = 'needs_review' OR s.manual_review_status = 'required' OR s.verification_status = 'manual_review')"
                "manual_needed" -> where += "(s.parsing_status = 'needs_review' OR s.manual_review_status = 'required' OR s.verification_status = 'manual_review' OR (vs.status = 'manual_required' AND s.verification_status NOT IN ('target_hit','stop_loss_hit','ambiguous','entry_not_hit','missed_entry_tp','missed_entry_sl','breakeven_closed','missed_reentry')))"
                "scheduled" -> where += "(vs.status IN ('scheduled','processing') OR vs.next_scheduled_at IS NOT NULL)"
                "pending" -> where += "s.verification_status = 'pending' AND s.parsing_status NOT IN ('waiting_setup', 'teaser_linked')"
                "verified" -> where += "s.verification_status IN ('entry_hit','target_hit','stop_loss_hit','entry_not_hit','missed_entry_tp','missed_entry_sl','ambiguous','breakeven_closed','missed_reentry')"
                "decided" -> where += "s.verification_status IN ('target_hit','stop_loss_hit')"
                "missed_entry_hit" -> where += "s.verification_status IN ('missed_entry_tp','missed_entry_sl')"
                "awaiting_market_data", "historical_data_missing", "entry_hit", "target_hit", "stop_loss_hit", "entry_not_hit", "missed_entry_tp", "missed_entry_sl", "ambiguous", "manual_review", "breakeven_closed", "missed_reentry", "breakeven_waiting" -> {
                    where += "s.verification_status = ?"
                    args += st
                }
            }
        }

        val selectEventsCol = if (leanListMode) "'' AS events_json" else "tr.events_json"
        val sql = buildString {
            append(
                "SELECT s.*, r.received_at, r.notification_time, r.source_app, r.channel, " +
                    "COALESCE(NULLIF(TRIM(s.signal_category),''), r.category) AS category, r.title, r.message, " +
                    "r.notification_id, r.is_duplicate, r.duplicate_of, r.duplicate_reason, r.duplicate_group_id, " +
                    "vs.first_scheduled_at, vs.next_scheduled_at, vs.last_verified_at, vs.last_result, " +
                    "vs.status AS scheduler_status, vs.timeframe AS verification_timeframe, " +
                    "tr.entry_hit_at, tr.target_hit_at, tr.stop_loss_hit_at, $selectEventsCol, tr.detail AS trade_detail, " +
                    "tr.pnl_amount, tr.pnl_currency, tr.trades_count, tr.legs_json, " +
                    "tr.max_tp_hit, tr.all_targets_hit, tr.closed_by_sl_after_tp, " +
                    "tr.tp1_pnl_amount, tr.tp2_pnl_amount, tr.tp3_pnl_amount, tr.highest_tp_pnl_amount, " +
                    "tr.sl_pnl_amount, tr.tp_levels_json, " +
                    "tr.closest_entry_price, tr.closest_entry_time, tr.closest_entry_gap, tr.missed_tp_level, tr.missed_outcome_time " +
                    "FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id " +
                    "LEFT JOIN verification_schedules vs ON vs.signal_id = s.id " +
                    "LEFT JOIN trade_results tr ON tr.signal_id = s.id"
            )
            if (where.isNotEmpty()) append(" WHERE ").append(where.joinToString(" AND "))
            append(" ORDER BY COALESCE(r.notification_time, r.received_at) DESC, s.id DESC LIMIT $safeLimit")
        }

        val nowUtc = Instant.now()
        val rawRowsWithSentAt = db.coreDao().querySignalsJoined(SimpleSQLiteQuery(sql, args.toTypedArray()))
            .map { row -> row to TimeUtils.notificationInstant(row.notificationTime, row.receivedAt) }
            .filter { (_, sentAt) ->
                if (parsedFromIst == null && parsedToIst == null) return@filter true
                val sentDateIst = sentAt.atZone(SignalLifecyclePolicy.IST_ZONE).toLocalDate()
                val afterFrom = parsedFromIst == null || !sentDateIst.isBefore(parsedFromIst)
                val beforeTo = parsedToIst == null || !sentDateIst.isAfter(parsedToIst)
                afterFrom && beforeTo
            }
            .sortedWith(
                compareByDescending<Pair<SignalJoinedRow, Instant>> { it.second }
                    .thenByDescending { it.first.id }
            )
        val enriched = rawRowsWithSentAt.map { (row, sentAt) ->
            enrichSignal(
                row = row,
                initialWait = initialWait,
                repeatMins = repeatMins,
                fastPhaseMins = fastPhaseMins,
                extendedIntervalMins = extendedIntervalMins,
                rules = rules,
                entryExpiryHours = entryExpiryHours,
                monitorDays = monitorDays,
                teaserWindowMins = teaserWindowMins,
                leanListMode = leanListMode,
                nowUtc = nowUtc,
                precomputedSentAt = sentAt
            )
        }
        val statusFiltered = if (!deferStatusToSimulation) {
            enriched
        } else {
            enriched.filter { sig ->
                val eff = sig.effectiveStatus(normExec)
                when (st) {
                    "verified" -> eff in setOf("entry_hit", "target_hit", "stop_loss_hit", "entry_not_hit", "missed_entry_tp", "missed_entry_sl", "ambiguous", "breakeven_closed", "missed_reentry")
                    "decided" -> eff in setOf("target_hit", "stop_loss_hit")
                    else -> eff == st
                }
            }
        }
        val finalResult = when (tpFilter.trim().lowercase(Locale.US)) {
            "tp1_plus" -> statusFiltered.filter { it.sceneForEntryMode("combined", "tp1", normExec).maxTpHit >= 1 }
            "tp2_plus" -> statusFiltered.filter { it.sceneForEntryMode("combined", "tp1", normExec).maxTpHit >= 2 }
            "tp3_plus" -> statusFiltered.filter { it.sceneForEntryMode("combined", "tp1", normExec).maxTpHit >= 3 }
            "all_tps" -> statusFiltered.filter {
                val sc = it.sceneForEntryMode("combined", "tp1", normExec)
                sc.allTargetsHit || (it.targets.isNotEmpty() && sc.maxTpHit >= it.targets.size)
            }
            "tp1_only" -> statusFiltered.filter {
                val sc = it.sceneForEntryMode("combined", "tp1", normExec)
                sc.maxTpHit == 1 && !sc.allTargetsHit
            }
            "tp_then_sl" -> statusFiltered.filter { it.sceneForEntryMode("combined", "tp1", normExec).closedBySlAfterTp }
            "sl_only" -> statusFiltered.filter { it.effectiveStatus(normExec) == "stop_loss_hit" }
            "active" -> statusFiltered.filter { it.monitoringPhase in setOf("idle_15m", "fast_15m", "hourly_1h") }
            else -> statusFiltered
        }
        if (signalsSetCache.size >= 16) signalsSetCache.clear()
        signalsSetCache[cacheKey] = CachedEntry(ver, System.currentTimeMillis(), finalResult)
        return finalResult
    }

    private fun buildStandardSqlWhere(
        category: String,
        channel: String,
        symbol: String,
        status: String,
        notificationFilter: String,
        groupId: Long?,
        searchQuery: String
    ): Pair<List<String>, List<Any>> {
        val where = mutableListOf<String>()
        val args = mutableListOf<Any>()

        if (category.isNotBlank()) {
            val aliases = categoryAliasesFor(category)
            where += "LOWER(COALESCE(NULLIF(TRIM(s.signal_category),''), r.category, '')) IN (${aliases.joinToString(",") { "?" }})"
            args.addAll(aliases)
        }
        if (channel.isNotBlank()) {
            where += "LOWER(TRIM(COALESCE(r.channel,''))) = LOWER(TRIM(?))"
            args += channel
        }
        if (groupId != null && groupId > 0L) {
            where += "EXISTS (SELECT 1 FROM channel_group_members cgm WHERE cgm.group_id = ? AND LOWER(TRIM(cgm.channel_name)) = LOWER(TRIM(COALESCE(r.channel,''))))"
            args += groupId
        }
        if (symbol.isNotBlank()) {
            where += "s.symbol = ?"
            args += symbol
        }
        when (notificationFilter.lowercase(Locale.US)) {
            "primary" -> where += "r.is_duplicate = 0 AND (r.duplicate_reason IS NULL OR (r.duplicate_reason NOT LIKE 'signal_update:%' AND r.duplicate_reason NOT LIKE 'teaser_reference:%')) AND s.parsing_status <> 'teaser_linked'"
            "duplicates" -> where += "r.is_duplicate = 1"
            "updates" -> where += "r.is_duplicate = 0 AND r.duplicate_reason LIKE 'signal_update:%'"
            "references" -> where += "r.is_duplicate = 0 AND (r.duplicate_reason LIKE 'teaser_reference:%' OR s.parsing_status = 'teaser_linked')"
        }
        val st = status.trim().lowercase(Locale.US)
        when (st) {
            "waiting_setup" -> where += "s.parsing_status = 'waiting_setup'"
            "needs_review" -> where += "(s.parsing_status = 'needs_review' OR s.manual_review_status = 'required' OR s.verification_status = 'manual_review')"
            "manual_needed" -> where += "(s.parsing_status = 'needs_review' OR s.manual_review_status = 'required' OR s.verification_status = 'manual_review' OR (vs.status = 'manual_required' AND s.verification_status NOT IN ('target_hit','stop_loss_hit','ambiguous','entry_not_hit','missed_entry_tp','missed_entry_sl','breakeven_closed','missed_reentry')))"
            "scheduled" -> where += "(vs.status IN ('scheduled','processing') OR vs.next_scheduled_at IS NOT NULL)"
            "pending" -> where += "s.verification_status = 'pending' AND s.parsing_status NOT IN ('waiting_setup', 'teaser_linked')"
            "verified" -> where += "s.verification_status IN ('entry_hit','target_hit','stop_loss_hit','entry_not_hit','missed_entry_tp','missed_entry_sl','ambiguous','breakeven_closed','missed_reentry')"
            "decided" -> where += "s.verification_status IN ('target_hit','stop_loss_hit')"
            "missed_entry_hit" -> where += "s.verification_status IN ('missed_entry_tp','missed_entry_sl')"
            "awaiting_market_data", "historical_data_missing", "entry_hit", "target_hit", "stop_loss_hit", "entry_not_hit", "missed_entry_tp", "missed_entry_sl", "ambiguous", "manual_review", "breakeven_closed", "missed_reentry", "breakeven_waiting" -> {
                where += "s.verification_status = ?"
                args += st
            }
        }
        val q = searchQuery.trim().lowercase(Locale.US)
        if (q.isNotEmpty()) {
            val like = "%$q%"
            where += "(LOWER(COALESCE(s.symbol,'')) LIKE ? OR LOWER(COALESCE(r.channel,'')) LIKE ? OR LOWER(COALESCE(s.signal_category,'')) LIKE ? OR LOWER(COALESCE(r.category,'')) LIKE ? OR LOWER(COALESCE(r.title,'')) LIKE ? OR LOWER(COALESCE(r.message,'')) LIKE ? OR LOWER(COALESCE(s.verification_status,'')) LIKE ? OR LOWER(COALESCE(s.parsing_status,'')) LIKE ? OR CAST(s.id AS TEXT) LIKE ?)"
            repeat(9) { args += like }
        }
        return where to args
    }

    private suspend fun getSqlSummaryAndCounts(
        where: List<String>,
        args: List<Any>,
        pnlBasis: String,
        cacheKey: String,
        mutationVersion: Long
    ): Pair<Int, FilteredPnlSummary> {
        sqlSummaryCache[cacheKey]?.let { cached ->
            if (cached.version == mutationVersion) return cached.value
        }
        val normBasis = pnlBasis.trim().lowercase(Locale.US).ifBlank { "tp1" }
        val pnlExpr = when (normBasis) {
            "tp2" -> "CASE WHEN s.verification_status = 'manual_review' THEN 0.0 WHEN COALESCE(tr.max_tp_hit, 0) >= 2 THEN COALESCE(tr.tp2_pnl_amount, 0.0) WHEN COALESCE(tr.max_tp_hit, 0) = 1 THEN COALESCE(tr.tp1_pnl_amount, 0.0) WHEN s.verification_status = 'stop_loss_hit' THEN COALESCE(tr.sl_pnl_amount, 0.0) ELSE 0.0 END"
            "tp3" -> "CASE WHEN s.verification_status = 'manual_review' THEN 0.0 WHEN COALESCE(tr.max_tp_hit, 0) >= 3 THEN COALESCE(tr.tp3_pnl_amount, 0.0) WHEN COALESCE(tr.max_tp_hit, 0) = 2 THEN COALESCE(tr.tp2_pnl_amount, 0.0) WHEN COALESCE(tr.max_tp_hit, 0) = 1 THEN COALESCE(tr.tp1_pnl_amount, 0.0) WHEN s.verification_status = 'stop_loss_hit' THEN COALESCE(tr.sl_pnl_amount, 0.0) ELSE 0.0 END"
            "highest_tp" -> "CASE WHEN s.verification_status = 'manual_review' THEN 0.0 WHEN s.verification_status = 'target_hit' THEN COALESCE(tr.highest_tp_pnl_amount, 0.0) WHEN s.verification_status = 'stop_loss_hit' THEN COALESCE(tr.sl_pnl_amount, 0.0) ELSE 0.0 END"
            else -> "CASE WHEN s.verification_status = 'manual_review' THEN 0.0 WHEN s.verification_status = 'target_hit' THEN CASE WHEN COALESCE(tr.max_tp_hit, 0) >= 1 AND COALESCE(tr.tp1_pnl_amount, 0.0) <> 0.0 THEN COALESCE(tr.tp1_pnl_amount, 0.0) ELSE COALESCE(tr.pnl_amount, 0.0) END WHEN s.verification_status = 'stop_loss_hit' THEN CASE WHEN COALESCE(tr.sl_pnl_amount, 0.0) <> 0.0 THEN COALESCE(tr.sl_pnl_amount, 0.0) ELSE COALESCE(tr.pnl_amount, 0.0) END ELSE 0.0 END"
        }
        val sql = buildString {
            append(
                "SELECT COUNT(*) AS total_count, " +
                    "COALESCE(SUM(CASE WHEN s.parsing_status = 'needs_review' OR s.manual_review_status = 'required' OR s.verification_status = 'manual_review' THEN 1 ELSE 0 END), 0) AS needs_review_count, " +
                    "COALESCE(SUM(CASE WHEN s.verification_status = 'target_hit' THEN 1 ELSE 0 END), 0) AS targets, " +
                    "COALESCE(SUM(CASE WHEN s.verification_status = 'stop_loss_hit' THEN 1 ELSE 0 END), 0) AS stops, " +
                    "COALESCE(SUM(CASE WHEN s.verification_status <> 'manual_review' AND COALESCE(tr.max_tp_hit, 0) >= 1 THEN 1 ELSE 0 END), 0) AS tp1_hits, " +
                    "COALESCE(SUM(CASE WHEN s.verification_status <> 'manual_review' AND COALESCE(tr.max_tp_hit, 0) >= 2 THEN 1 ELSE 0 END), 0) AS tp2_hits, " +
                    "COALESCE(SUM(CASE WHEN s.verification_status <> 'manual_review' AND COALESCE(tr.max_tp_hit, 0) >= 3 THEN 1 ELSE 0 END), 0) AS tp3_hits, " +
                    "COALESCE(SUM(CASE WHEN s.verification_status <> 'manual_review' AND COALESCE(tr.all_targets_hit, 0) = 1 THEN 1 ELSE 0 END), 0) AS all_tp_hits, " +
                    "COALESCE(SUM(CASE WHEN s.verification_status <> 'manual_review' AND COALESCE(tr.closed_by_sl_after_tp, 0) = 1 THEN 1 ELSE 0 END), 0) AS tp_then_sl_hits, " +
                    "COALESCE(SUM(CASE WHEN s.parsing_status IN ('parsed','manually_corrected') AND s.verification_status IN ('pending','awaiting_market_data','entry_hit','breakeven_waiting') AND COALESCE(vs.status, '') IN ('scheduled','processing') THEN 1 ELSE 0 END), 0) AS active_monitoring, " +
                    "ROUND(COALESCE(SUM(CASE WHEN UPPER(COALESCE(tr.pnl_currency, '')) <> 'USD' THEN ($pnlExpr) ELSE 0.0 END), 0.0), 2) AS pnl_inr, " +
                    "ROUND(COALESCE(SUM(CASE WHEN UPPER(COALESCE(tr.pnl_currency, '')) = 'USD' THEN ($pnlExpr) ELSE 0.0 END), 0.0), 2) AS pnl_usd " +
                    "FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id " +
                    "LEFT JOIN verification_schedules vs ON vs.signal_id = s.id " +
                    "LEFT JOIN trade_results tr ON tr.signal_id = s.id"
            )
            if (where.isNotEmpty()) append(" WHERE ").append(where.joinToString(" AND "))
        }
        val agg = db.coreDao().querySignalsSummaryAggregate(SimpleSQLiteQuery(sql, args.toTypedArray()))
            ?: SqlSignalsSummaryRow(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0.0, 0.0)
        val decided = agg.targets + agg.stops
        val winRate = if (decided > 0) DefaultRulesEngine.roundValue(100.0 * agg.targets / decided, 1) else 0.0
        val summary = FilteredPnlSummary(
            basis = normBasis,
            entryMode = "combined",
            executionMode = "standard",
            totalSignals = agg.totalCount,
            tp1Hits = agg.tp1Hits,
            tp2Hits = agg.tp2Hits,
            tp3Hits = agg.tp3Hits,
            allTpHits = agg.allTpHits,
            tpThenSlHits = agg.tpThenSlHits,
            slOnlyHits = agg.stops,
            activeMonitoring = agg.activeMonitoring,
            winRate = winRate,
            pnlInr = DefaultRulesEngine.roundValue(agg.pnlInr, 2),
            pnlUsd = DefaultRulesEngine.roundValue(agg.pnlUsd, 2)
        )
        val pair = agg.needsReviewCount to summary
        if (sqlSummaryCache.size >= 32) sqlSummaryCache.clear()
        sqlSummaryCache[cacheKey] = CachedEntry(mutationVersion, System.currentTimeMillis(), pair)
        return pair
    }

    suspend fun getSignalsPage(
        category: String = "",
        channel: String = "",
        symbol: String = "",
        status: String = "",
        notificationFilter: String = "all",
        dateFrom: String = "",
        dateTo: String = "",
        tpFilter: String = "",
        groupId: Long? = null,
        offset: Int = 0,
        limit: Int = 50,
        executionMode: String = "standard",
        pnlBasis: String = "tp1",
        entryMode: String = "combined",
        includeSummary: Boolean = true,
        searchQuery: String = "",
        leanListMode: Boolean = true
    ): PagedSignalsResult {
        val safeOffset = offset.coerceAtLeast(0)
        val safeLimit = limit.coerceIn(1, 5000)
        val normExec = normalizeExecutionMode(executionMode)
        val normEntry = normalizeEntryMode(entryMode)
        val normBasis = pnlBasis.trim().lowercase(Locale.US).ifBlank { "tp1" }

        // True SQL-level LIMIT/OFFSET fast path for all standard category/group/channel/status/search browsing:
        // Fetches and enriches ONLY the requested page (e.g. 50 rows) instead of scanning & enriching 5,000 rows!
        val canUseSqlFastPath = normExec == "standard" &&
            normEntry == "combined" &&
            tpFilter.isBlank() &&
            dateFrom.isBlank() &&
            dateTo.isBlank()

        if (canUseSqlFastPath) {
            val ver = eventBus.mutationVersion
            val (where, args) = buildStandardSqlWhere(
                category = category,
                channel = channel,
                symbol = symbol,
                status = status,
                notificationFilter = notificationFilter,
                groupId = groupId,
                searchQuery = searchQuery
            )
            val cfg = getCachedSettingsBundle()
            val selectEventsCol = if (leanListMode) "'' AS events_json" else "tr.events_json"
            val pageSql = buildString {
                append(
                    "SELECT s.*, r.received_at, r.notification_time, r.source_app, r.channel, " +
                        "COALESCE(NULLIF(TRIM(s.signal_category),''), r.category) AS category, r.title, r.message, " +
                        "r.notification_id, r.is_duplicate, r.duplicate_of, r.duplicate_reason, r.duplicate_group_id, " +
                        "vs.first_scheduled_at, vs.next_scheduled_at, vs.last_verified_at, vs.last_result, " +
                        "vs.status AS scheduler_status, vs.timeframe AS verification_timeframe, " +
                        "tr.entry_hit_at, tr.target_hit_at, tr.stop_loss_hit_at, $selectEventsCol, tr.detail AS trade_detail, " +
                        "tr.pnl_amount, tr.pnl_currency, tr.trades_count, tr.legs_json, " +
                        "tr.max_tp_hit, tr.all_targets_hit, tr.closed_by_sl_after_tp, " +
                        "tr.tp1_pnl_amount, tr.tp2_pnl_amount, tr.tp3_pnl_amount, tr.highest_tp_pnl_amount, " +
                        "tr.sl_pnl_amount, tr.tp_levels_json, " +
                        "tr.closest_entry_price, tr.closest_entry_time, tr.closest_entry_gap, tr.missed_tp_level, tr.missed_outcome_time " +
                        "FROM signals s JOIN raw_notifications r ON r.id = s.raw_notification_id " +
                        "LEFT JOIN verification_schedules vs ON vs.signal_id = s.id " +
                        "LEFT JOIN trade_results tr ON tr.signal_id = s.id"
                )
                if (where.isNotEmpty()) append(" WHERE ").append(where.joinToString(" AND "))
                append(" ORDER BY COALESCE(r.notification_time, r.received_at) DESC, s.id DESC LIMIT $safeLimit OFFSET $safeOffset")
            }

            val nowUtc = Instant.now()
            val pageRows = db.coreDao().querySignalsJoined(SimpleSQLiteQuery(pageSql, args.toTypedArray()))
            val pageItems = pageRows.map { row ->
                val sentAt = TimeUtils.notificationInstant(row.notificationTime, row.receivedAt)
                enrichSignal(
                    row = row,
                    initialWait = cfg.initialWait,
                    repeatMins = cfg.repeatMins,
                    fastPhaseMins = cfg.fastPhaseMins,
                    extendedIntervalMins = cfg.extendedIntervalMins,
                    rules = cfg.rules,
                    entryExpiryHours = cfg.entryExpiryHours,
                    monitorDays = cfg.monitorDays,
                    teaserWindowMins = cfg.teaserWindowMins,
                    leanListMode = leanListMode,
                    nowUtc = nowUtc,
                    precomputedSentAt = sentAt
                )
            }
            val summaryCacheKey = buildString {
                append(category.trim().lowercase(Locale.US)).append('|')
                append(channel.trim().lowercase(Locale.US)).append('|')
                append(symbol.trim().uppercase(Locale.US)).append('|')
                append(status.trim().lowercase(Locale.US)).append('|')
                append(notificationFilter.trim().lowercase(Locale.US)).append('|')
                append(groupId ?: 0L).append('|')
                append(searchQuery.trim().lowercase(Locale.US)).append('|')
                append(normBasis)
            }
            val (needsReviewCount, sqlSummary) = getSqlSummaryAndCounts(
                where = where,
                args = args,
                pnlBasis = normBasis,
                cacheKey = summaryCacheKey,
                mutationVersion = ver
            )
            val totalCount = sqlSummary.totalSignals
            return PagedSignalsResult(
                items = pageItems,
                totalCount = totalCount,
                offset = safeOffset,
                limit = safeLimit,
                hasMore = (safeOffset + pageItems.size) < totalCount,
                needsReviewCount = needsReviewCount,
                summary = if (includeSummary) sqlSummary else null
            )
        }

        val baseList = getSignals(
            category = category,
            channel = channel,
            symbol = symbol,
            status = status,
            notificationFilter = notificationFilter,
            dateFrom = dateFrom,
            dateTo = dateTo,
            tpFilter = tpFilter,
            groupId = groupId,
            limit = 5000,
            executionMode = normExec,
            leanListMode = leanListMode
        )
        val q = searchQuery.trim().lowercase(Locale.US)
        val matched = if (q.isEmpty()) {
            baseList
        } else {
            baseList.filter { s ->
                val r = s.row
                (r.symbol?.lowercase(Locale.US)?.contains(q) == true) ||
                    (r.channel?.lowercase(Locale.US)?.contains(q) == true) ||
                    (r.category?.lowercase(Locale.US)?.contains(q) == true) ||
                    (r.title?.lowercase(Locale.US)?.contains(q) == true) ||
                    (r.message?.lowercase(Locale.US)?.contains(q) == true) ||
                    r.verificationStatus.lowercase(Locale.US).contains(q) ||
                    r.parsingStatus.lowercase(Locale.US).contains(q) ||
                    r.id.toString().contains(q)
            }
        }
        val pageItems = if (safeOffset >= matched.size) {
            emptyList()
        } else {
            matched.subList(safeOffset, minOf(safeOffset + safeLimit, matched.size))
        }
        val needsReviewCount = matched.count {
            it.row.parsingStatus == "needs_review" ||
                it.row.manualReviewStatus == "required" ||
                it.row.verificationStatus == "manual_review"
        }
        val summary = if (includeSummary) {
            computeFilteredPnlSummary(
                signals = matched,
                basis = normBasis,
                entryMode = normEntry,
                executionMode = normExec
            )
        } else null
        return PagedSignalsResult(
            items = pageItems,
            totalCount = matched.size,
            offset = safeOffset,
            limit = safeLimit,
            hasMore = (safeOffset + pageItems.size) < matched.size,
            needsReviewCount = needsReviewCount,
            summary = summary
        )
    }

    private data class ModeRollup(
        val targets: Int,
        val stops: Int,
        val pending: Int,
        val tp1Hits: Int,
        val tp2Hits: Int,
        val tp3Hits: Int,
        val allTpHits: Int,
        val tpThenSlHits: Int,
        val tradesTriggered: Int,
        val winRate: Double,
        val pnlInr: Double,
        val pnlUsd: Double,
        val todayTp: Int,
        val todaySl: Int,
        val todayPnlInr: Double,
        val todayPnlUsd: Double,
        val grossProfitInr: Double,
        val grossLossInr: Double,
        val grossProfitUsd: Double,
        val grossLossUsd: Double,
        val inrReturnUnits: Int,
        val usdReturnUnits: Int,
        val breakevenCycles: Int = 0,
        val avgBreakevenConfidence: Double? = null,
        val breakevenConfidenceTier: String? = null
    )

    private fun rollupSignalsForMode(
        items: List<EnrichedSignal>,
        normBasis: String,
        entryMode: String,
        todayIst: LocalDate,
        executionMode: String = "standard"
    ): ModeRollup {
        val normExec = normalizeExecutionMode(executionMode)
        var targets = 0
        var stops = 0
        var pending = 0
        var tp1Hits = 0
        var tp2Hits = 0
        var tp3Hits = 0
        var allTpHits = 0
        var tpThenSlHits = 0
        var tradesTriggered = 0
        var pnlInr = 0.0
        var pnlUsd = 0.0
        var todayTp = 0
        var todaySl = 0
        var todayPnlInr = 0.0
        var todayPnlUsd = 0.0
        var grossProfitInr = 0.0
        var grossLossInr = 0.0
        var grossProfitUsd = 0.0
        var grossLossUsd = 0.0
        var inrReturnUnits = 0
        var usdReturnUnits = 0
        var breakevenCycles = 0
        val beScores = mutableListOf<Int>()

        for (s in items) {
            val scene = s.sceneForEntryMode(entryMode, normBasis, normExec)
            if (!scene.applicable) continue
            val sentAt = s.sentAtInstant ?: TimeUtils.notificationInstant(s.row.notificationTime, s.row.receivedAt)
            val isToday = SignalLifecyclePolicy.isOnIstDate(sentAt, todayIst)
            if (scene.entered) tradesTriggered++
            if (normExec != "standard") {
                breakevenCycles += s.breakevenCyclesForMode(normExec, entryMode)
                s.breakevenConfidenceForMode(normExec, entryMode).first?.let { beScores += it }
            }
            when (scene.outcome) {
                "target_hit" -> {
                    targets++
                    if (isToday) todayTp++
                }
                "stop_loss_hit" -> {
                    stops++
                    if (isToday) todaySl++
                }
                "pending", "awaiting_market_data", "entry_hit", "breakeven_waiting" -> pending++
            }
            if (scene.maxTpHit >= 1) tp1Hits++
            if (scene.maxTpHit >= 2) tp2Hits++
            if (scene.maxTpHit >= 3) tp3Hits++
            if (scene.allTargetsHit) allTpHits++
            if (scene.closedBySlAfterTp) tpThenSlHits++

            val pnl = scene.pnl
            val isRealized = scene.outcome in setOf("target_hit", "stop_loss_hit") || pnl != 0.0
            if (s.pnlCurrency.equals("USD", ignoreCase = true)) {
                pnlUsd += pnl
                if (isToday) todayPnlUsd += pnl
                if (pnl > 0.0) grossProfitUsd += pnl else if (pnl < 0.0) grossLossUsd += abs(pnl)
                if (isRealized) usdReturnUnits++
            } else {
                pnlInr += pnl
                if (isToday) todayPnlInr += pnl
                if (pnl > 0.0) grossProfitInr += pnl else if (pnl < 0.0) grossLossInr += abs(pnl)
                if (isRealized) inrReturnUnits++
            }
        }
        val decided = targets + stops
        val winRate = if (decided > 0) DefaultRulesEngine.roundValue(100.0 * targets / decided, 1) else 0.0
        val avgBeConf = beScores.takeIf { it.isNotEmpty() }?.average()?.let { DefaultRulesEngine.roundValue(it, 1) }
        val beTier = avgBeConf?.let {
            when {
                it >= 75.0 -> "HIGH"
                it >= 45.0 -> "MEDIUM"
                else -> "LOW"
            }
        }
        return ModeRollup(
            targets = targets,
            stops = stops,
            pending = pending,
            tp1Hits = tp1Hits,
            tp2Hits = tp2Hits,
            tp3Hits = tp3Hits,
            allTpHits = allTpHits,
            tpThenSlHits = tpThenSlHits,
            tradesTriggered = tradesTriggered,
            winRate = winRate,
            pnlInr = DefaultRulesEngine.roundValue(pnlInr, 2),
            pnlUsd = DefaultRulesEngine.roundValue(pnlUsd, 2),
            todayTp = todayTp,
            todaySl = todaySl,
            todayPnlInr = DefaultRulesEngine.roundValue(todayPnlInr, 2),
            todayPnlUsd = DefaultRulesEngine.roundValue(todayPnlUsd, 2),
            grossProfitInr = DefaultRulesEngine.roundValue(grossProfitInr, 2),
            grossLossInr = DefaultRulesEngine.roundValue(grossLossInr, 2),
            grossProfitUsd = DefaultRulesEngine.roundValue(grossProfitUsd, 2),
            grossLossUsd = DefaultRulesEngine.roundValue(grossLossUsd, 2),
            inrReturnUnits = inrReturnUnits,
            usdReturnUnits = usdReturnUnits,
            breakevenCycles = breakevenCycles,
            avgBreakevenConfidence = avgBeConf,
            breakevenConfidenceTier = beTier
        )
    }

    fun normalizeEntryMode(entryMode: String): String = when (entryMode.trim().lowercase(Locale.US)) {
        "avg", "average", "average_entry" -> "avg"
        "entry1", "entry_1", "e1" -> "entry1"
        "entry2", "entry_2", "e2" -> "entry2"
        else -> "combined"
    }

    fun normalizeExecutionMode(executionMode: String?): String = when ((executionMode ?: "").trim().lowercase(Locale.US)) {
        "breakeven", "be" -> "breakeven"
        "breakeven_strict_manual", "strict", "strict_manual" -> "breakeven_strict_manual"
        else -> "standard"
    }

    fun computeFilteredPnlSummary(
        signals: List<EnrichedSignal>,
        basis: String = "tp1",
        entryMode: String = "combined",
        executionMode: String = "standard"
    ): FilteredPnlSummary {
        val normBasis = basis.trim().lowercase(Locale.US).ifBlank { "tp1" }
        val normMode = normalizeEntryMode(entryMode)
        val normExec = normalizeExecutionMode(executionMode)
        val todayIst = SignalLifecyclePolicy.todayIst()
        val activeRoll = rollupSignalsForMode(signals, normBasis, normMode, todayIst, normExec)
        val e1Roll = if (normMode == "entry1") activeRoll else rollupSignalsForMode(signals, normBasis, "entry1", todayIst, normExec)
        val e2Roll = if (normMode == "entry2") activeRoll else rollupSignalsForMode(signals, normBasis, "entry2", todayIst, normExec)
        val avgRoll = if (normMode == "avg") activeRoll else rollupSignalsForMode(signals, normBasis, "avg", todayIst, normExec)
        val activeMon = signals.count { it.monitoringPhase in setOf("idle_15m", "fast_15m", "hourly_1h") }
        return FilteredPnlSummary(
            basis = normBasis,
            entryMode = normMode,
            executionMode = normExec,
            totalSignals = signals.size,
            tp1Hits = activeRoll.tp1Hits,
            tp2Hits = activeRoll.tp2Hits,
            tp3Hits = activeRoll.tp3Hits,
            allTpHits = activeRoll.allTpHits,
            tpThenSlHits = activeRoll.tpThenSlHits,
            slOnlyHits = activeRoll.stops,
            activeMonitoring = activeMon,
            winRate = activeRoll.winRate,
            pnlInr = activeRoll.pnlInr,
            pnlUsd = activeRoll.pnlUsd,
            entry1PnlInr = e1Roll.pnlInr,
            entry1PnlUsd = e1Roll.pnlUsd,
            entry2PnlInr = e2Roll.pnlInr,
            entry2PnlUsd = e2Roll.pnlUsd,
            avgEntryPnlInr = avgRoll.pnlInr,
            avgEntryPnlUsd = avgRoll.pnlUsd,
            breakevenCycles = activeRoll.breakevenCycles,
            avgBreakevenConfidence = activeRoll.avgBreakevenConfidence,
            breakevenConfidenceTier = activeRoll.breakevenConfidenceTier
        )
    }

    suspend fun getFilteredChannelAnalytics(
        category: String = "",
        channel: String = "",
        dateFrom: String = "",
        dateTo: String = "",
        pnlBasis: String = "tp1",
        groupId: Long? = null,
        verificationStatus: String = "",
        entryMode: String = "combined",
        executionMode: String = "standard"
    ): List<FilteredChannelAnalyticsRow> {
        val normBasis = pnlBasis.trim().lowercase(Locale.US).ifBlank { "tp1" }
        val normMode = normalizeEntryMode(entryMode)
        val normExec = normalizeExecutionMode(executionMode)
        val todayIst = SignalLifecyclePolicy.todayIst()
        val ver = eventBus.mutationVersion
        val cacheKey = "${category.trim().lowercase(Locale.US)}|${channel.trim().lowercase(Locale.US)}|${dateFrom.trim()}|${dateTo.trim()}|$normBasis|${groupId ?: 0L}|${verificationStatus.trim().lowercase(Locale.US)}|$normMode|$normExec|$todayIst"
        analyticsCache[cacheKey]?.let { cached ->
            if (cached.version == ver) return cached.value
        }
        val all = getSignals(
            category = category,
            channel = channel,
            status = verificationStatus,
            notificationFilter = "primary",
            dateFrom = dateFrom,
            dateTo = dateTo,
            groupId = groupId,
            limit = 5000,
            executionMode = normExec,
            leanListMode = true
        )
        val groupNamesByChannel = mutableMapOf<String, MutableList<String>>()
        for (grp in listChannelGroups()) {
            for (member in grp.channels) {
                val key = member.trim().lowercase(Locale.US)
                if (key.isNotEmpty()) {
                    groupNamesByChannel.getOrPut(key) { mutableListOf() }.add(grp.name)
                }
            }
        }
        val result = all.groupBy { it.row.channel?.ifBlank { "Unknown" } ?: "Unknown" }
            .map { (ch, items) ->
                var todayTotal = 0
                var parsed = 0
                for (s in items) {
                    val sentAt = s.sentAtInstant ?: TimeUtils.notificationInstant(s.row.notificationTime, s.row.receivedAt)
                    if (SignalLifecyclePolicy.isOnIstDate(sentAt, todayIst)) todayTotal++
                    if (s.row.parsingStatus in setOf("parsed", "manually_corrected")) parsed++
                }
                val activeRoll = rollupSignalsForMode(items, normBasis, normMode, todayIst, normExec)
                val e1Roll = if (normMode == "entry1") activeRoll else rollupSignalsForMode(items, normBasis, "entry1", todayIst, normExec)
                val e2Roll = if (normMode == "entry2") activeRoll else rollupSignalsForMode(items, normBasis, "entry2", todayIst, normExec)
                val avgRoll = if (normMode == "avg") activeRoll else rollupSignalsForMode(items, normBasis, "avg", todayIst, normExec)
                val chCategories = items.mapNotNull { it.row.category?.trim()?.takeIf { c -> c.isNotEmpty() } }
                    .map { canonicalCategory(it) }
                    .distinct()
                    .sorted()
                val chGroups = groupNamesByChannel[ch.trim().lowercase(Locale.US)].orEmpty().distinct()
                FilteredChannelAnalyticsRow(
                    channel = ch,
                    total = items.size,
                    todayTotal = todayTotal,
                    todayTp = activeRoll.todayTp,
                    todaySl = activeRoll.todaySl,
                    parsed = parsed,
                    tradesTriggered = activeRoll.tradesTriggered,
                    targets = activeRoll.targets,
                    tp1Hits = activeRoll.tp1Hits,
                    tp2Hits = activeRoll.tp2Hits,
                    tp3Hits = activeRoll.tp3Hits,
                    allTpHits = activeRoll.allTpHits,
                    tpThenSlHits = activeRoll.tpThenSlHits,
                    stops = activeRoll.stops,
                    pending = activeRoll.pending,
                    winRate = activeRoll.winRate,
                    pnlInr = activeRoll.pnlInr,
                    pnlUsd = activeRoll.pnlUsd,
                    todayPnlInr = activeRoll.todayPnlInr,
                    todayPnlUsd = activeRoll.todayPnlUsd,
                    pnlBasis = normBasis,
                    entryMode = normMode,
                    executionMode = normExec,
                    entry1WinRate = e1Roll.winRate,
                    entry1PnlInr = e1Roll.pnlInr,
                    entry1PnlUsd = e1Roll.pnlUsd,
                    entry2WinRate = e2Roll.winRate,
                    entry2PnlInr = e2Roll.pnlInr,
                    entry2PnlUsd = e2Roll.pnlUsd,
                    avgEntryWinRate = avgRoll.winRate,
                    avgEntryPnlInr = avgRoll.pnlInr,
                    avgEntryPnlUsd = avgRoll.pnlUsd,
                    categories = chCategories,
                    groups = chGroups,
                    breakevenCycles = activeRoll.breakevenCycles,
                    avgBreakevenConfidence = activeRoll.avgBreakevenConfidence,
                    breakevenConfidenceTier = activeRoll.breakevenConfidenceTier
                )
            }
            .sortedWith(compareByDescending<FilteredChannelAnalyticsRow> { it.total }.thenBy { it.channel })
        if (analyticsCache.size >= 16) analyticsCache.clear()
        analyticsCache[cacheKey] = CachedEntry(ver, System.currentTimeMillis(), result)
        return result
    }

    // ==================== Channel Groups CRUD & Grouped P&L ====================

    private fun normalizeDistinctChannels(channels: List<String>): List<String> {
        val dedup = linkedMapOf<String, String>()
        for (raw in channels) {
            val clean = raw.trim()
            if (clean.isEmpty()) continue
            val key = clean.lowercase(Locale.US)
            if (key !in dedup) dedup[key] = clean
        }
        return dedup.values.toList()
    }

    suspend fun getAvailableChannels(): List<String> =
        getAvailableChannelItems().map { it.channel }

    suspend fun getAvailableChannelItems(): List<ChannelDirectoryItem> {
        val core = db.coreDao()
        val groupDao = db.channelGroupDao()

        data class Accum(
            var displayName: String,
            val categories: MutableSet<String> = linkedSetOf(),
            var count: Int = 0
        )

        val map = linkedMapOf<String, Accum>()
        fun ensureEntry(rawName: String?): Accum? {
            val clean = rawName?.trim().orEmpty()
            if (clean.isEmpty()) return null
            val key = clean.lowercase(Locale.US)
            return map.getOrPut(key) { Accum(displayName = clean) }
        }

        for (row in core.getChannelCategoryCounts()) {
            val acc = ensureEntry(row.channel) ?: continue
            acc.count += row.signalCount
            val rawCat = row.category?.trim().orEmpty()
            if (rawCat.isNotEmpty()) {
                acc.categories += canonicalCategory(rawCat)
            }
        }
        for (ch in core.getRegisteredChannels()) {
            val acc = ensureEntry(ch.name) ?: continue
            val rawCat = ch.category?.trim().orEmpty()
            if (rawCat.isNotEmpty()) {
                acc.categories += canonicalCategory(rawCat)
            }
        }
        for (assigned in groupDao.getDistinctAssignedChannelNames()) {
            ensureEntry(assigned)
        }

        return map.values
            .map { acc ->
                ChannelDirectoryItem(
                    channel = acc.displayName,
                    categories = acc.categories.sorted(),
                    signalCount = acc.count
                )
            }
            .sortedBy { it.channel.lowercase(Locale.US) }
    }

    /**
     * Returns (allChannels, channelsByCategory) uniting both raw_notifications and the registered
     * channels table so every channel belonging to any category is always returned without omission.
     */
    suspend fun getChannelsByCategoryMap(): Pair<List<String>, Map<String, List<String>>> {
        val ver = eventBus.mutationVersion
        channelsByCategoryCache?.let { cached ->
            if (cached.version == ver) return cached.value
        }
        val items = getAvailableChannelItems()
        val enabledCats = db.coreDao().getEnabledCategoryNames()
        val allChannels = items.map { it.channel }
        val categoryKeys = linkedSetOf<String>().apply {
            addAll(listOf("Index Options", "Stock Options", "MCX", "Forex", "Crypto"))
            addAll(enabledCats.map { canonicalCategory(it) })
            items.forEach { addAll(it.categories) }
        }
        val byCategory = linkedMapOf<String, List<String>>()
        for (cat in categoryKeys) {
            val canon = canonicalCategory(cat)
            byCategory[cat] = items
                .filter { item -> item.categories.any { it.equals(canon, ignoreCase = true) } }
                .map { it.channel }
        }
        val result = allChannels to byCategory
        channelsByCategoryCache = CachedEntry(ver, System.currentTimeMillis(), result)
        return result
    }

    suspend fun listChannelGroups(): List<ChannelGroupSummary> {
        val ver = eventBus.mutationVersion
        channelGroupsCache?.let { cached ->
            if (cached.version == ver) return cached.value
        }
        val groupDao = db.channelGroupDao()
        val summaries = groupDao.getGroupSummaries()
        val membersByGroup = groupDao.getAllMemberships().groupBy { it.groupId }
        val result = summaries.map { row ->
            val members = membersByGroup[row.id].orEmpty().map { it.channelName }
            ChannelGroupSummary(
                id = row.id,
                name = row.name,
                description = row.description.orEmpty(),
                memberCount = members.size,
                channels = members,
                createdAt = row.createdAt,
                updatedAt = row.updatedAt
            )
        }
        channelGroupsCache = CachedEntry(ver, System.currentTimeMillis(), result)
        return result
    }

    suspend fun getChannelGroup(groupId: Long): ChannelGroupSummary? {
        val groupDao = db.channelGroupDao()
        val row = groupDao.getGroupById(groupId) ?: return null
        val members = groupDao.getGroupMemberNames(groupId)
        return ChannelGroupSummary(
            id = row.id,
            name = row.name,
            description = row.description.orEmpty(),
            memberCount = members.size,
            channels = members,
            createdAt = row.createdAt,
            updatedAt = row.updatedAt
        )
    }

    suspend fun createChannelGroup(
        name: String,
        description: String = "",
        channels: List<String> = emptyList()
    ): ChannelGroupSummary {
        val cleanName = name.trim()
        if (cleanName.isBlank()) throw IllegalArgumentException("Group name cannot be empty.")
        val cleanDesc = description.trim().ifBlank { null }
        val normalizedChannels = normalizeDistinctChannels(channels)
        val now = TimeUtils.utcNowIso()

        val groupId = db.withTransaction {
            val dao = db.channelGroupDao()
            if (dao.getGroupByNameIgnoreCase(cleanName) != null) {
                throw IllegalArgumentException("Channel group '$cleanName' already exists.")
            }
            val newId = dao.insertGroup(
                ChannelGroupEntity(
                    name = cleanName,
                    description = cleanDesc,
                    createdAt = now,
                    updatedAt = now
                )
            )
            if (normalizedChannels.isNotEmpty()) {
                dao.insertMembers(
                    normalizedChannels.map { ch ->
                        ChannelGroupMemberEntity(groupId = newId, channelName = ch, addedAt = now)
                    }
                )
            }
            newId
        }
        eventBus.emit(AppEvent("channel_group.changed", groupId, "created", cleanName, now))
        return getChannelGroup(groupId)!!
    }

    suspend fun renameChannelGroup(
        groupId: Long,
        newName: String,
        description: String? = null
    ): ChannelGroupSummary {
        val cleanName = newName.trim()
        if (cleanName.isBlank()) throw IllegalArgumentException("Group name cannot be empty.")
        val now = TimeUtils.utcNowIso()

        db.withTransaction {
            val dao = db.channelGroupDao()
            val existing = dao.getGroupById(groupId)
                ?: throw NoSuchElementException("Channel group #$groupId not found.")
            val conflict = dao.getGroupByNameIgnoreCase(cleanName)
            if (conflict != null && conflict.id != groupId) {
                throw IllegalArgumentException("Another channel group named '$cleanName' already exists.")
            }
            val finalDesc = if (description != null) description.trim().ifBlank { null } else existing.description
            dao.updateGroup(groupId, cleanName, finalDesc, now)
        }
        eventBus.emit(AppEvent("channel_group.changed", groupId, "updated", cleanName, now))
        return getChannelGroup(groupId)!!
    }

    suspend fun deleteChannelGroup(groupId: Long): Boolean {
        val deleted = db.withTransaction {
            db.channelGroupDao().deleteGroupById(groupId) > 0
        }
        if (deleted) {
            eventBus.emit(AppEvent("channel_group.changed", groupId, "deleted", null, TimeUtils.utcNowIso()))
        }
        return deleted
    }

    suspend fun addChannelsToGroup(groupId: Long, channels: List<String>): ChannelGroupSummary {
        val normalized = normalizeDistinctChannels(channels)
        val now = TimeUtils.utcNowIso()
        db.withTransaction {
            val dao = db.channelGroupDao()
            dao.getGroupById(groupId) ?: throw NoSuchElementException("Channel group #$groupId not found.")
            if (normalized.isNotEmpty()) {
                val existingLower = dao.getGroupMemberNames(groupId).map { it.trim().lowercase(Locale.US) }.toSet()
                val toAdd = normalized.filter { it.lowercase(Locale.US) !in existingLower }
                if (toAdd.isNotEmpty()) {
                    dao.insertMembers(toAdd.map { ChannelGroupMemberEntity(groupId, it, now) })
                    dao.touchGroup(groupId, now)
                }
            }
        }
        eventBus.emit(AppEvent("channel_group.changed", groupId, "members_updated", "${normalized.size} added", now))
        return getChannelGroup(groupId)!!
    }

    suspend fun removeChannelsFromGroup(groupId: Long, channels: List<String>): ChannelGroupSummary {
        val normToRemove = channels.map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }.distinct()
        val now = TimeUtils.utcNowIso()
        db.withTransaction {
            val dao = db.channelGroupDao()
            dao.getGroupById(groupId) ?: throw NoSuchElementException("Channel group #$groupId not found.")
            if (normToRemove.isNotEmpty()) {
                dao.deleteMembersByNormalizedNames(groupId, normToRemove)
                dao.touchGroup(groupId, now)
            }
        }
        eventBus.emit(AppEvent("channel_group.changed", groupId, "members_updated", "${normToRemove.size} removed", now))
        return getChannelGroup(groupId)!!
    }

    suspend fun setGroupChannels(groupId: Long, channels: List<String>): ChannelGroupSummary {
        val normalized = normalizeDistinctChannels(channels)
        val now = TimeUtils.utcNowIso()
        db.withTransaction {
            val dao = db.channelGroupDao()
            dao.getGroupById(groupId) ?: throw NoSuchElementException("Channel group #$groupId not found.")
            dao.clearGroupMembers(groupId)
            if (normalized.isNotEmpty()) {
                dao.insertMembers(normalized.map { ChannelGroupMemberEntity(groupId, it, now) })
            }
            dao.touchGroup(groupId, now)
        }
        eventBus.emit(AppEvent("channel_group.changed", groupId, "members_replaced", "${normalized.size} members", now))
        return getChannelGroup(groupId)!!
    }

    suspend fun assignChannelsToGroups(channels: List<String>, groupIds: List<Long>): Int {
        val normalized = normalizeDistinctChannels(channels)
        val distinctGroupIds = groupIds.filter { it > 0L }.distinct()
        if (normalized.isEmpty() || distinctGroupIds.isEmpty()) return 0
        val now = TimeUtils.utcNowIso()
        var updatedGroups = 0
        db.withTransaction {
            val dao = db.channelGroupDao()
            for (gid in distinctGroupIds) {
                dao.getGroupById(gid) ?: continue
                val existingLower = dao.getGroupMemberNames(gid).map { it.trim().lowercase(Locale.US) }.toSet()
                val toAdd = normalized.filter { it.lowercase(Locale.US) !in existingLower }
                if (toAdd.isNotEmpty()) {
                    dao.insertMembers(toAdd.map { ChannelGroupMemberEntity(gid, it, now) })
                    dao.touchGroup(gid, now)
                }
                updatedGroups++
            }
        }
        if (updatedGroups > 0) {
            eventBus.emit(AppEvent("channel_group.changed", null, "bulk_assigned", "$updatedGroups groups", now))
        }
        return updatedGroups
    }

    suspend fun getChannelGroupAnalytics(
        groupId: Long? = null,
        category: String = "",
        dateFrom: String = "",
        dateTo: String = "",
        verificationStatus: String = "",
        pnlBasis: String = "tp1",
        entryMode: String = "combined",
        executionMode: String = "standard"
    ): List<ChannelGroupAnalyticsRow> {
        val normBasis = pnlBasis.trim().lowercase(Locale.US).ifBlank { "tp1" }
        val normMode = normalizeEntryMode(entryMode)
        val normExec = normalizeExecutionMode(executionMode)
        val todayIst = SignalLifecyclePolicy.todayIst()
        val groups = if (groupId != null && groupId > 0L) {
            listOfNotNull(getChannelGroup(groupId))
        } else {
            listChannelGroups()
        }
        if (groups.isEmpty()) return emptyList()

        // Fetch primary signals matching global filters once; group memberships filter each group's slice without duplicating signals.
        val signals = getSignals(
            category = category,
            status = verificationStatus,
            notificationFilter = "primary",
            dateFrom = dateFrom,
            dateTo = dateTo,
            groupId = groupId,
            limit = 5000,
            executionMode = normExec
        )

        return groups.map { grp ->
            val memberKeys = grp.channels.map { it.trim().lowercase(Locale.US) }.toSet()
            val items = if (memberKeys.isEmpty()) {
                emptyList()
            } else {
                signals.filter { sig ->
                    val ch = sig.row.channel?.trim()?.lowercase(Locale.US).orEmpty()
                    ch in memberKeys
                }
            }
            computeGroupAnalyticsRow(grp, items, normBasis, normMode, todayIst, normExec)
        }
    }

    private fun computeGroupAnalyticsRow(
        group: ChannelGroupSummary,
        items: List<EnrichedSignal>,
        normBasis: String,
        entryMode: String,
        todayIst: LocalDate,
        executionMode: String = "standard"
    ): ChannelGroupAnalyticsRow {
        val activeMemberSet = linkedSetOf<String>()
        var parsedCount = 0
        var verifiedCount = 0
        var todayTotal = 0

        for (s in items) {
            s.row.channel?.trim()?.takeIf { it.isNotEmpty() }?.let { activeMemberSet.add(it.lowercase(Locale.US)) }
            val sentAt = TimeUtils.notificationInstant(s.row.notificationTime, s.row.receivedAt)
            if (SignalLifecyclePolicy.isOnIstDate(sentAt, todayIst)) todayTotal++
            if (s.row.parsingStatus in setOf("parsed", "manually_corrected")) parsedCount++
            val vStatus = s.row.verificationStatus
            if (vStatus in setOf("entry_hit", "target_hit", "stop_loss_hit", "entry_not_hit", "missed_entry_tp", "missed_entry_sl", "ambiguous", "breakeven_closed", "missed_reentry", "breakeven_waiting")) {
                verifiedCount++
            }
        }

        val activeRoll = rollupSignalsForMode(items, normBasis, entryMode, todayIst, executionMode)
        val e1Roll = if (entryMode == "entry1") activeRoll else rollupSignalsForMode(items, normBasis, "entry1", todayIst, executionMode)
        val e2Roll = if (entryMode == "entry2") activeRoll else rollupSignalsForMode(items, normBasis, "entry2", todayIst, executionMode)
        val avgRoll = if (entryMode == "avg") activeRoll else rollupSignalsForMode(items, normBasis, "avg", todayIst, executionMode)

        // Chronological peak-to-trough realized drawdown per currency for selected entryMode
        val chronological = items.sortedWith(
            compareBy<EnrichedSignal> { TimeUtils.notificationInstant(it.row.notificationTime, it.row.receivedAt) }
                .thenBy { it.row.id }
        )
        var eqInr = 0.0
        var peakInr = 0.0
        var maxDdInr = 0.0
        var eqUsd = 0.0
        var peakUsd = 0.0
        var maxDdUsd = 0.0
        for (s in chronological) {
            val scene = s.sceneForEntryMode(entryMode, normBasis, executionMode)
            if (!scene.applicable) continue
            val pnl = scene.pnl
            val isRealized = scene.outcome in setOf("target_hit", "stop_loss_hit") || pnl != 0.0
            if (!isRealized) continue
            if (s.pnlCurrency.equals("USD", ignoreCase = true)) {
                eqUsd += pnl
                if (eqUsd > peakUsd) peakUsd = eqUsd
                val dd = peakUsd - eqUsd
                if (dd > maxDdUsd) maxDdUsd = dd
            } else {
                eqInr += pnl
                if (eqInr > peakInr) peakInr = eqInr
                val dd = peakInr - eqInr
                if (dd > maxDdInr) maxDdInr = dd
            }
        }

        val decided = activeRoll.targets + activeRoll.stops
        val coverage = if (items.isNotEmpty()) DefaultRulesEngine.roundValue(100.0 * verifiedCount / items.size, 1) else 0.0
        val pfInr = if (activeRoll.grossLossInr > 0.0) DefaultRulesEngine.roundValue(activeRoll.grossProfitInr / activeRoll.grossLossInr, 2) else null
        val pfUsd = if (activeRoll.grossLossUsd > 0.0) DefaultRulesEngine.roundValue(activeRoll.grossProfitUsd / activeRoll.grossLossUsd, 2) else null

        return ChannelGroupAnalyticsRow(
            groupId = group.id,
            groupName = group.name,
            description = group.description,
            memberCount = group.memberCount,
            activeMemberChannels = activeMemberSet.size,
            channels = group.channels,
            signalCount = items.size,
            parsedCount = parsedCount,
            verifiedCount = verifiedCount,
            verifiedCoveragePct = coverage,
            tradeCount = activeRoll.tradesTriggered,
            decidedTrades = decided,
            tp1Hits = activeRoll.tp1Hits,
            tp2Hits = activeRoll.tp2Hits,
            tp3Hits = activeRoll.tp3Hits,
            allTpHits = activeRoll.allTpHits,
            tpThenSlHits = activeRoll.tpThenSlHits,
            slOnlyHits = activeRoll.stops,
            pendingCount = activeRoll.pending,
            winRate = activeRoll.winRate,
            pnlInr = activeRoll.pnlInr,
            pnlUsd = activeRoll.pnlUsd,
            todayPnlInr = activeRoll.todayPnlInr,
            todayPnlUsd = activeRoll.todayPnlUsd,
            grossProfitInr = activeRoll.grossProfitInr,
            grossLossInr = activeRoll.grossLossInr,
            grossProfitUsd = activeRoll.grossProfitUsd,
            grossLossUsd = activeRoll.grossLossUsd,
            profitFactorInr = pfInr,
            profitFactorUsd = pfUsd,
            avgReturnInr = if (activeRoll.inrReturnUnits > 0) DefaultRulesEngine.roundValue(activeRoll.pnlInr / activeRoll.inrReturnUnits, 2) else 0.0,
            avgReturnUsd = if (activeRoll.usdReturnUnits > 0) DefaultRulesEngine.roundValue(activeRoll.pnlUsd / activeRoll.usdReturnUnits, 2) else 0.0,
            maxDrawdownInr = DefaultRulesEngine.roundValue(maxDdInr, 2),
            maxDrawdownUsd = DefaultRulesEngine.roundValue(maxDdUsd, 2),
            todayTotal = todayTotal,
            todayTp = activeRoll.todayTp,
            todaySl = activeRoll.todaySl,
            pnlBasis = normBasis,
            entryMode = entryMode,
            executionMode = executionMode,
            entry1WinRate = e1Roll.winRate,
            entry1PnlInr = e1Roll.pnlInr,
            entry1PnlUsd = e1Roll.pnlUsd,
            entry2WinRate = e2Roll.winRate,
            entry2PnlInr = e2Roll.pnlInr,
            entry2PnlUsd = e2Roll.pnlUsd,
            avgEntryWinRate = avgRoll.winRate,
            avgEntryPnlInr = avgRoll.pnlInr,
            avgEntryPnlUsd = avgRoll.pnlUsd,
            breakevenCycles = activeRoll.breakevenCycles,
            avgBreakevenConfidence = activeRoll.avgBreakevenConfidence,
            breakevenConfidenceTier = activeRoll.breakevenConfidenceTier
        )
    }

    suspend fun getApiHealthSummary(): ApiHealthSummary {
        val healthVer = eventBus.apiHealthVersion
        val nowWallMs = System.currentTimeMillis()
        apiHealthCache?.let { cached ->
            if (cached.version == healthVer && (nowWallMs - cached.savedAtMs) < 5_000L) {
                return cached.value
            }
        }
        val now = Instant.now()
        val since24h = now.minus(Duration.ofHours(24)).toString()
        val alertCutoff = now.minus(Duration.ofMinutes(30))
        val logs24h = db.marketDao().getApiLogsSince(since24h, 500)
        val twelveUsage = getTwelveDataUsage()
        val fyersUsage = getFyersUsage()
        val angelOneUsage = getAngelOneUsage()
        val integrations = db.coreDao().getAllIntegrations().associateBy { it.provider }

        val providersOrder = listOf(
            "binance" to "Binance Futures",
            "twelve_data" to "Twelve Data",
            "angel_one" to "Angel One SmartAPI",
            "fyers" to "FYERS API v3",
            "google_sheets" to "Google Sheets Sync"
        )

        val providerCards = mutableListOf<ApiProviderHealth>()
        val alerts = mutableListOf<ApiHealthAlert>()

        for ((id, label) in providersOrder) {
            val pLogs = logs24h.filter { it.provider.equals(id, ignoreCase = true) }
            val calls24h = pLogs.size
            val errLogs = pLogs.filter { it.status != "success" }
            val errors24h = errLogs.size
            val rateLimitHits24h = errLogs.count { it.errorCategory in setOf("rate_limited", "quota_exceeded") }
            val lastSuccess = pLogs.firstOrNull { it.status == "success" }
            val lastError = errLogs.firstOrNull()
            val latest = pLogs.firstOrNull()

            val lastErrorDt = lastError?.requestedAt?.let { TimeUtils.parseUtcInstant(it) }
            val latestIsRecentError = latest != null && latest.status != "success" &&
                (lastErrorDt == null || !lastErrorDt.isBefore(alertCutoff))

            val pSecrets = if (id in setOf("twelve_data", "angel_one", "fyers")) secretStore.getProviderSecrets(id) else emptyMap()
            val failoverStatus = verificationService.failover.getFailoverStatus(id, pSecrets)

            var status = when {
                failoverStatus.activeSlot == "exhausted" -> "rate_limited"
                latestIsRecentError && lastError?.errorCategory in setOf("rate_limited", "quota_exceeded") -> {
                    if (failoverStatus.activeSlot == ProviderFailoverManager.SLOT_BACKUP) "degraded" else "rate_limited"
                }
                latestIsRecentError && lastError?.errorCategory == "auth_error" -> {
                    if (failoverStatus.activeSlot == ProviderFailoverManager.SLOT_BACKUP) "degraded" else "error"
                }
                latestIsRecentError -> "degraded"
                calls24h == 0 && id != "binance" && integrations[id] == null -> "unconfigured"
                else -> "healthy"
            }

            if (id == "angel_one") {
                val dailyRem = angelOneUsage["daily_remaining"] ?: 5_000.0
                val dailyAllow = angelOneUsage["daily_allowance"] ?: 5_000.0
                val minRem = angelOneUsage["minute_remaining"] ?: 120.0
                val minAllow = angelOneUsage["minute_allowance"] ?: 120.0
                if (dailyRem <= 0.0 || minRem <= 0.0) {
                    status = "rate_limited"
                    alerts += ApiHealthAlert(
                        provider = id,
                        severity = "error",
                        category = if (dailyRem <= 0.0) "quota_exceeded" else "rate_limited",
                        httpCode = lastError?.httpCode ?: 403,
                        message = if (dailyRem <= 0.0) {
                            "Angel One daily request guard reached (${angelOneUsage["daily_used"]?.toInt() ?: 0}/${dailyAllow.toInt()}). Paused until IST midnight."
                        } else {
                            "Angel One per-minute request guard reached (${angelOneUsage["minute_used"]?.toInt() ?: 0}/${minAllow.toInt()}). Cooldown active to prevent HTTP 403 block."
                        },
                        occurredAt = lastError?.requestedAt ?: now.toString()
                    )
                }
            }

            if (id == "fyers") {
                val dailyRem = fyersUsage["daily_remaining"] ?: 10_000.0
                val dailyAllow = fyersUsage["daily_allowance"] ?: 10_000.0
                val minRem = fyersUsage["minute_remaining"] ?: 45.0
                if (dailyRem <= 0.0 || minRem <= 0.0) {
                    status = "rate_limited"
                    alerts += ApiHealthAlert(
                        provider = id,
                        severity = "error",
                        category = if (dailyRem <= 0.0) "quota_exceeded" else "rate_limited",
                        httpCode = lastError?.httpCode ?: 429,
                        message = if (dailyRem <= 0.0) {
                            "FYERS daily request guard reached (${fyersUsage["daily_used"]?.toInt() ?: 0}/${dailyAllow.toInt()}). Paused until IST midnight."
                        } else {
                            "FYERS per-minute request guard reached (${fyersUsage["minute_used"]?.toInt() ?: 0}/${fyersUsage["minute_allowance"]?.toInt() ?: 45}). Cooldown active to prevent API block."
                        },
                        occurredAt = lastError?.requestedAt ?: now.toString()
                    )
                }
            }

            if (id == "twelve_data") {
                val dailyRem = twelveUsage["daily_remaining"] ?: 800.0
                val dailyAllow = twelveUsage["daily_allowance"] ?: 800.0
                val minRem = twelveUsage["minute_remaining"] ?: 8.0
                if (dailyRem <= 0.0 || minRem <= 0.0) {
                    status = "rate_limited"
                    alerts += ApiHealthAlert(
                        provider = id,
                        severity = "error",
                        category = if (dailyRem <= 0.0) "quota_exceeded" else "rate_limited",
                        httpCode = lastError?.httpCode,
                        message = if (dailyRem <= 0.0) {
                            "Twelve Data daily credit limit reached (${twelveUsage["daily_used"]?.toInt() ?: 0}/${dailyAllow.toInt()}). Forex/XAU fetches paused until quota resets."
                        } else {
                            "Twelve Data per-minute credit limit reached (${twelveUsage["minute_used"]?.toInt() ?: 0}/${twelveUsage["minute_allowance"]?.toInt() ?: 8}). Retrying next minute."
                        },
                        occurredAt = lastError?.requestedAt ?: now.toString()
                    )
                } else if (dailyAllow > 0.0 && dailyRem <= dailyAllow * 0.1) {
                    if (status == "healthy") status = "degraded"
                    alerts += ApiHealthAlert(
                        provider = id,
                        severity = "warning",
                        category = "quota_exceeded",
                        httpCode = null,
                        message = "Twelve Data daily credits low (${dailyRem.toInt()} remaining of ${dailyAllow.toInt()}).",
                        occurredAt = now.toString()
                    )
                }
            }

            if (latestIsRecentError && lastError != null) {
                val alreadyHasTwelveQuota = id == "twelve_data" && alerts.any { it.provider == id }
                if (!alreadyHasTwelveQuota) {
                    val sev = if (lastError.errorCategory in setOf("rate_limited", "quota_exceeded", "auth_error") &&
                        failoverStatus.activeSlot != ProviderFailoverManager.SLOT_BACKUP
                    ) "error" else "warning"
                    alerts += ApiHealthAlert(
                        provider = id,
                        severity = sev,
                        category = lastError.errorCategory,
                        httpCode = lastError.httpCode,
                        message = "$label (${lastError.errorCategory}${lastError.httpCode?.let { " HTTP $it" } ?: ""}): ${lastError.error ?: "Request failed"}",
                        occurredAt = lastError.requestedAt
                    )
                }
            }

            providerCards += ApiProviderHealth(
                provider = id,
                displayName = label,
                status = status,
                calls24h = calls24h,
                errors24h = errors24h,
                rateLimitHits24h = rateLimitHits24h,
                lastSuccessAt = lastSuccess?.requestedAt,
                lastErrorAt = lastError?.requestedAt,
                lastErrorCategory = lastError?.errorCategory,
                lastHttpCode = lastError?.httpCode,
                lastErrorMessage = lastError?.error,
                backupConfigured = failoverStatus.backupConfigured,
                activeSlot = failoverStatus.activeSlot,
                failoverNote = failoverStatus.failoverNote
            )
        }

        val overall = when {
            providerCards.any { it.status in setOf("error", "rate_limited") } -> "error"
            providerCards.any { it.status == "degraded" } || alerts.isNotEmpty() -> "degraded"
            else -> "healthy"
        }

        val recentIncidents = logs24h.filter { it.status != "success" }.take(20)
        return ApiHealthSummary(
            overallStatus = overall,
            activeAlerts = alerts,
            providers = providerCards,
            twelveDataUsage = twelveUsage,
            fyersUsage = fyersUsage,
            angelOneUsage = angelOneUsage,
            recentIncidents = recentIncidents
        ).also { summary ->
            apiHealthCache = CachedEntry(healthVer, System.currentTimeMillis(), summary)
        }
    }

    suspend fun getSignalEnriched(signalId: Long, leanListMode: Boolean = false): EnrichedSignal? {
        val row = db.coreDao().getSignalJoinedById(signalId) ?: return null
        val cfg = getCachedSettingsBundle()
        return enrichSignal(
            row = row,
            initialWait = cfg.initialWait,
            repeatMins = cfg.repeatMins,
            fastPhaseMins = cfg.fastPhaseMins,
            extendedIntervalMins = cfg.extendedIntervalMins,
            rules = cfg.rules,
            entryExpiryHours = cfg.entryExpiryHours,
            monitorDays = cfg.monitorDays,
            teaserWindowMins = cfg.teaserWindowMins,
            leanListMode = leanListMode
        )
    }

    suspend fun getFilters(category: String = ""): Pair<List<String>, List<String>> {
        val core = db.coreDao()
        val cats = core.getEnabledCategoryNames()
        val (allChans, byCat) = getChannelsByCategoryMap()
        val chans = if (category.isNotBlank()) {
            val canon = canonicalCategory(category)
            byCat.entries.firstOrNull { it.key.equals(canon, ignoreCase = true) || it.key.equals(category, ignoreCase = true) }
                ?.value
                ?: core.getDistinctChannelsByCategoryAliases(categoryAliasesFor(category))
        } else {
            allChans
        }
        return cats to chans
    }

    suspend fun updateSignal(signalId: Long, edit: SignalEditPayload): Boolean =
        updateSignalWithResult(signalId, edit).updated

    suspend fun updateSignalWithResult(signalId: Long, edit: SignalEditPayload): SignalUpdateOutcome {
        val existing = db.coreDao().getSignalById(signalId) ?: return SignalUpdateOutcome(false)
        val now = TimeUtils.utcNowIso()
        var finalNormSymbol: String? = null
        var forexRrApplied = false
        var forexRrNote: String? = null

        db.withTransaction {
            val core = db.coreDao()
            val verDao = db.verificationDao()
            if (edit.revertToRawScale && !existing.rawLevelsJson.isNullOrBlank()) {
                val rawObj = try { JSONObject(existing.rawLevelsJson) } catch (_: Exception) { null }
                val rawEntry = if (rawObj != null && rawObj.has("entry_price") && !rawObj.isNull("entry_price")) rawObj.optDouble("entry_price") else existing.entryPrice
                val rawExtras = if (rawObj != null && rawObj.has("additional_entries")) JsonUtils.jsonToDoubleList(rawObj.optJSONArray("additional_entries")?.toString() ?: "[]") else JsonUtils.jsonToDoubleList(existing.additionalEntries)
                val rawSl = if (rawObj != null && rawObj.has("stop_loss") && !rawObj.isNull("stop_loss")) rawObj.optDouble("stop_loss") else existing.stopLoss
                val rawTargets = if (rawObj != null && rawObj.has("targets")) JsonUtils.jsonToDoubleList(rawObj.optJSONArray("targets")?.toString() ?: "[]") else JsonUtils.jsonToDoubleList(existing.targets)
                val rawRefEntry = if (rawObj != null && rawObj.has("reference_entry_price") && !rawObj.isNull("reference_entry_price")) rawObj.optDouble("reference_entry_price") else existing.referenceEntryPrice
                val baseExpl = com.example.domain.verification.PriceScaleNormalizer.stripScaleNote(existing.parsingExplanation)
                val revertNote = if (baseExpl.isBlank()) "Reverted decimal scaling to raw parsed levels." else "${baseExpl.trimEnd('.')} | Reverted decimal scaling to raw parsed levels."
                core.updateSignalParsedFields(
                    id = signalId,
                    symbol = existing.symbol,
                    direction = existing.direction,
                    entryPrice = rawEntry,
                    additionalEntries = JsonUtils.doubleListToJson(rawExtras),
                    stopLoss = rawSl,
                    targets = JsonUtils.doubleListToJson(rawTargets),
                    optionType = existing.optionType,
                    strikePrice = existing.strikePrice,
                    expiryDate = existing.expiryDate,
                    entryMode = existing.entryMode,
                    parsingStatus = "manually_corrected",
                    parsingConfidence = existing.parsingConfidence,
                    manualReviewStatus = edit.manualReviewStatus ?: "resolved",
                    parsingExplanation = revertNote,
                    updatedAt = now,
                    signalCategory = existing.signalCategory
                )
                core.updateSignalScaledLevels(
                    id = signalId,
                    entryPrice = rawEntry,
                    additionalEntries = JsonUtils.doubleListToJson(rawExtras),
                    stopLoss = rawSl,
                    targets = JsonUtils.doubleListToJson(rawTargets),
                    referenceEntryPrice = rawRefEntry,
                    priceScaleFactor = null,
                    rawLevelsJson = null,
                    explanation = revertNote,
                    updatedAt = now
                )
                finalNormSymbol = existing.symbol
            } else {
                val joinedNow = core.getSignalJoinedById(signalId)
                val effCatSource = existing.signalCategory?.takeIf { it.isNotBlank() }
                    ?: joinedNow?.category.orEmpty()
                val rawSymInput = if (edit.hasSymbol) edit.symbol else existing.symbol
                val updDir = (if (edit.hasDirection) edit.direction else existing.direction)?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
                val updEntry = if (edit.hasEntryPrice) edit.entryPrice else existing.entryPrice
                val updExtras = edit.additionalEntries ?: JsonUtils.jsonToDoubleList(existing.additionalEntries)
                var updSl = if (edit.hasStopLoss) edit.stopLoss else existing.stopLoss
                var updTargets = edit.targets ?: JsonUtils.jsonToDoubleList(existing.targets)
                val updOptType = if (edit.hasOptionType) edit.optionType else existing.optionType
                val updStrike = if (edit.hasStrikePrice) edit.strikePrice else existing.strikePrice
                val updExp = if (edit.hasExpiryDate) edit.expiryDate else existing.expiryDate
                val updEntryMode = (edit.entryMode ?: existing.entryMode).ifBlank { "limit" }

                val effSlCat = DefaultRulesEngine.normalizeSlCategory(effCatSource, rawSymInput, updOptType)
                val updSym = if (effSlCat == "FOREX" && !rawSymInput.isNullOrBlank()) {
                    val compact = rawSymInput.trim().uppercase(Locale.US).replace("/", "").replace(" ", "")
                    ParserConstants.FOREX_SYMBOL_ALIASES[compact] ?: rawSymInput.trim().uppercase(Locale.US)
                } else {
                    rawSymInput
                }
                finalNormSymbol = updSym

                var cleanExpl = com.example.domain.verification.PriceScaleNormalizer.stripScaleNote(existing.parsingExplanation)
                    .ifBlank { existing.parsingExplanation.orEmpty() }

                val settingsMap = core.getAllSettings().associate { it.key to it.value }
                val forexRrConfig = DefaultRulesEngine.resolveForexRrConfig(settingsMap)
                if (effSlCat == "FOREX" && forexRrConfig.enabled && !updSym.isNullOrBlank() && updDir in setOf("BUY", "SELL")) {
                    val candidateParsed = ParsedSignal(
                        category = effCatSource,
                        symbol = updSym,
                        direction = updDir,
                        entryPrice = updEntry,
                        additionalEntries = updExtras,
                        stopLoss = updSl,
                        targets = updTargets,
                        optionType = updOptType,
                        strikePrice = updStrike,
                        expiryDate = updExp,
                        entryMode = updEntryMode,
                        status = "parsed",
                        explanation = cleanExpl
                    )
                    val rrApplied = DefaultRulesEngine.applyForexOneToOneRule(candidateParsed, effCatSource, forexRrConfig)
                    val slAdjusted = updSl == null && rrApplied.stopLoss != null
                    val tpAdjusted = rrApplied.targets != updTargets
                    if (slAdjusted || tpAdjusted) {
                        updSl = rrApplied.stopLoss
                        updTargets = rrApplied.targets
                        cleanExpl = rrApplied.explanation
                        forexRrApplied = true
                        val parts = buildList {
                            if (slAdjusted && updSl != null) add("SL=${DefaultRulesEngine.formatG(updSl)}")
                            if (tpAdjusted && updTargets.isNotEmpty()) add("TP1=${DefaultRulesEngine.formatG(updTargets.first())}")
                        }
                        forexRrNote = "Forex 1:1 RR adjusted ${parts.joinToString(", ")}"
                    }
                }

                core.updateSignalParsedFields(
                    id = signalId,
                    symbol = updSym,
                    direction = updDir,
                    entryPrice = updEntry,
                    additionalEntries = JsonUtils.doubleListToJson(updExtras),
                    stopLoss = updSl,
                    targets = JsonUtils.doubleListToJson(updTargets),
                    optionType = updOptType,
                    strikePrice = updStrike,
                    expiryDate = updExp,
                    entryMode = updEntryMode,
                    parsingStatus = "manually_corrected",
                    parsingConfidence = existing.parsingConfidence,
                    manualReviewStatus = edit.manualReviewStatus ?: existing.manualReviewStatus,
                    parsingExplanation = cleanExpl,
                    updatedAt = now,
                    signalCategory = existing.signalCategory
                )
                core.clearSignalScaleMetadata(signalId, now)
                core.clearSignalResolvedContract(signalId, now)
                val sigEditDate = TimeUtils.notificationInstant(
                    edit.notificationTime ?: joinedNow?.notificationTime,
                    joinedNow?.receivedAt
                ).atZone(SignalLifecyclePolicy.IST_ZONE).toLocalDate()
                val editUnderlying = updSym?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { FyersSymbolMapper.normalizeUnderlying(it) }
                val parsedEditHint = OptionsContractHelper.parseExpiryHint(updExp, sigEditDate)
                val editExpIso = if (parsedEditHint != null && !parsedEditHint.isMonthOnly) {
                    OptionsContractHelper.formatIsoDate(parsedEditHint.date)
                } else null
                if (editUnderlying != null || editExpIso != null) {
                    core.updateSignalResolvedContract(
                        id = signalId,
                        resolvedUnderlying = editUnderlying,
                        resolvedExpiryDate = editExpIso,
                        resolvedContractSymbol = null,
                        resolvedProvider = null,
                        resolvedLotSize = null,
                        resolvedLotSource = null,
                        updatedAt = now
                    )
                }
            }
            if (edit.notificationTime != null) {
                core.updateNotificationTimeForSignal(signalId, edit.notificationTime)
            }
            if (edit.verificationTimeframe != null) {
                verDao.updateScheduleTimeframe(signalId, edit.verificationTimeframe, now)
            }
            if (edit.reschedule) {
                val joined = core.getSignalJoinedById(signalId)
                val start = TimeUtils.parseUtcInstant(edit.notificationTime ?: joined?.notificationTime) ?: Instant.now()
                val sched = verDao.getScheduleForSignal(signalId)
                if (sched != null) {
                    val first = start.plus(Duration.ofMinutes(sched.initialWaitMinutes.toLong())).toString()
                    verDao.rescheduleSignal(signalId, start.toString(), first, first, now)
                }
            }
            core.insertSystemLog(SystemLogEntity(createdAt = now, severity = "INFO", source = "signals", message = "Manual correction for signal $signalId${forexRrNote?.let { " ($it)" } ?: ""}"))
        }
        eventBus.emit(AppEvent("signal.changed", signalId, "updated", null, now))
        return SignalUpdateOutcome(
            updated = true,
            normalizedSymbol = finalNormSymbol,
            forexRrApplied = forexRrApplied,
            forexRrNote = forexRrNote
        )
    }

    suspend fun deleteSignal(signalId: Long): Int {
        val deleted = db.coreDao().deleteSignalById(signalId)
        if (deleted > 0) {
            val now = TimeUtils.utcNowIso()
            db.coreDao().insertSystemLog(SystemLogEntity(createdAt = now, severity = "WARNING", source = "signals", message = "Deleted signal $signalId"))
            eventBus.emit(AppEvent("signal.changed", signalId, "deleted", null, now))
        }
        return deleted
    }

    suspend fun deleteSignals(ids: List<Long>): Int {
        val clean = ids.distinct().take(500)
        if (clean.isEmpty()) return 0
        val deleted = db.coreDao().deleteSignalsByIds(clean)
        val now = TimeUtils.utcNowIso()
        db.coreDao().insertSystemLog(SystemLogEntity(createdAt = now, severity = "WARNING", source = "signals", message = "Deleted $deleted selected signals"))
        eventBus.emit(AppEvent("signal.changed", null, "deleted_batch", "count=$deleted", now))
        return deleted
    }

    suspend fun reparseSignal(signalId: Long, runType: String = "manual_reparse"): ParsedSignal? {
        val joined = db.coreDao().getSignalJoinedById(signalId) ?: return null
        val rules = getDefaultSlRules()
        val origRaw = db.coreDao().getRawNotificationById(joined.rawNotificationId)
        val rawCat = origRaw?.category.orEmpty().ifBlank { joined.category.orEmpty() }
        val parseDecision = formatTemplates.parseMessage(
            rawMessage = joined.message.orEmpty(),
            channel = joined.channel.orEmpty(),
            category = rawCat,
            recordTelemetry = true
        )
        var items = parseDecision.signals
        val sigDt = TimeUtils.notificationInstant(joined.notificationTime, joined.receivedAt)
        val isDup = joined.isDuplicate == 1
        val now = TimeUtils.utcNowIso()

        val primary = db.withTransaction {
            val core = db.coreDao()
            val verDao = db.verificationDao()

            if (!isDup && rawCat.trim().lowercase(Locale.US) in setOf("forex", "fx")) {
                val cutoff = sigDt.minus(Duration.ofMinutes(30)).toString()
                val recentFx = core.findRecentForexSymbolForReparse(
                    channel = joined.channel.orEmpty(),
                    cutoffIso = cutoff,
                    upperIso = sigDt.toString(),
                    excludeRawId = joined.rawNotificationId
                )
                if (!recentFx.isNullOrBlank()) {
                    items = items.map { it ->
                        if (it.symbol.isNullOrBlank() && !it.direction.isNullOrBlank() &&
                            (it.entryPrice != null || it.entryMode == "market_now")
                        ) {
                            it.copy(
                                symbol = recentFx,
                                status = "parsed",
                                review = "not_required",
                                confidence = 0.85,
                                explanation = it.explanation.trimEnd('.') + " | Inherited symbol $recentFx from recent channel message."
                            )
                        } else it
                    }
                }
            }

            val existingSiblings = core.getSignalsByRawId(joined.rawNotificationId).sortedBy { it.id }
            val sigIdx = existingSiblings.indexOfFirst { it.id == signalId }.coerceAtLeast(0)
            var firstItem = items.getOrElse(sigIdx) { items.first() }
            val settings = core.getAllSettings().associate { it.key to it.value }
            val forexRrConfig = DefaultRulesEngine.resolveForexRrConfig(settings)
            val teaserWindowMinutes = (settings["teaser_link_window_minutes"]?.toLongOrNull()
                ?: SignalIngestionService.DEFAULT_TEASER_LINK_WINDOW_MINUTES).coerceAtLeast(1L)
            val teaserAliases = SignalIngestionService.teaserCategoryAliases(rawCat)
            val isTeaserCat = SignalIngestionService.isTeaserSupportedCategory(rawCat)

            // If this full signal already had a linked teaser reference, preserve and re-merge its reference entry
            var linkedRefRawId = joined.referenceRawNotificationId
            var linkedRefTimeIso = joined.referenceSignalTime
            var linkedRefEntry = joined.referenceEntryPrice
            var newlyLinkedTeaser: SignalJoinedRow? = null

            if (!isDup && isTeaserCat && teaserAliases.isNotEmpty() &&
                firstItem.status == "parsed" && !firstItem.symbol.isNullOrBlank() && firstItem.direction in setOf("BUY", "SELL")
            ) {
                if (linkedRefRawId != null) {
                    val existingRefAdditional = core.getSignalsByRawId(linkedRefRawId).firstOrNull()
                        ?.let { JsonUtils.jsonToDoubleList(it.additionalEntries) }
                        .orEmpty()
                    val (mergedEntry, mergedAdditional) = SignalIngestionService.mergeTeaserAndFullEntries(
                        teaserEntry = linkedRefEntry,
                        fullPrimary = firstItem.entryPrice,
                        fullAdditional = firstItem.additionalEntries,
                        teaserAdditional = existingRefAdditional
                    )
                    val resolvedMode = if (firstItem.entryPrice == null && linkedRefEntry != null) "limit" else firstItem.entryMode
                    firstItem = firstItem.copy(
                        entryPrice = mergedEntry ?: firstItem.entryPrice,
                        additionalEntries = mergedAdditional,
                        entryMode = resolvedMode
                    )
                } else {
                    val teaserCandidates = core.findUnlinkedTeaserSignalsForChannel(
                        channel = joined.channel.orEmpty(),
                        categoryAliases = teaserAliases,
                        symbol = firstItem.symbol!!,
                        direction = firstItem.direction!!,
                        excludeRawId = joined.rawNotificationId
                    )
                    val matched = teaserCandidates.firstOrNull { cand ->
                        val candTime = TimeUtils.notificationInstant(cand.notificationTime, cand.receivedAt)
                        val deltaSec = Duration.between(candTime, sigDt).seconds
                        deltaSec in 0L..(teaserWindowMinutes * 60L)
                    }
                    if (matched != null) {
                        newlyLinkedTeaser = matched
                        linkedRefRawId = matched.rawNotificationId
                        linkedRefTimeIso = TimeUtils.notificationInstant(matched.notificationTime, matched.receivedAt).toString()
                        linkedRefEntry = matched.entryPrice
                        val matchedAdditional = JsonUtils.jsonToDoubleList(matched.additionalEntries)
                        val (mergedEntry, mergedAdditional) = SignalIngestionService.mergeTeaserAndFullEntries(
                            teaserEntry = matched.entryPrice,
                            fullPrimary = firstItem.entryPrice,
                            fullAdditional = firstItem.additionalEntries,
                            teaserAdditional = matchedAdditional
                        )
                        val resolvedMode = if (firstItem.entryPrice == null && matched.entryPrice != null) "limit" else firstItem.entryMode
                        val allRefEntries = listOfNotNull(matched.entryPrice) + matchedAdditional
                        val refPriceSuffix = if (allRefEntries.isNotEmpty()) {
                            " @ ${allRefEntries.joinToString("/") { DefaultRulesEngine.formatG(it) }}"
                        } else ""
                        val linkNote = "Linked teaser #${matched.id} ($linkedRefTimeIso$refPriceSuffix)"
                        firstItem = firstItem.copy(
                            entryPrice = mergedEntry ?: firstItem.entryPrice,
                            additionalEntries = mergedAdditional,
                            entryMode = resolvedMode,
                            explanation = (firstItem.explanation.trimEnd('.') + " | $linkNote.").trim()
                        )
                    }
                }
            }

            // Resolve per-signal category override (e.g. COMEX block inside an MCX message -> Forex)
            val firstCatOverride = SignalIngestionService.resolveSignalCategoryOverride(
                rawCat, firstItem.category, firstItem.symbol, firstItem.optionType
            )
            val firstEffCat = firstCatOverride ?: rawCat
            // Apply default SL/TP or Forex 1:1 RR ONCE after symbol inheritance & teaser entry merge
            firstItem = DefaultRulesEngine.applyPostParseRules(firstItem, firstEffCat, rules, forexRrConfig)

            core.updateSignalParsedFields(
                id = signalId,
                symbol = firstItem.symbol,
                direction = firstItem.direction,
                entryPrice = firstItem.entryPrice,
                additionalEntries = JsonUtils.doubleListToJson(firstItem.additionalEntries),
                stopLoss = firstItem.stopLoss,
                targets = JsonUtils.doubleListToJson(firstItem.targets),
                optionType = firstItem.optionType,
                strikePrice = firstItem.strikePrice,
                expiryDate = firstItem.expiryDate,
                entryMode = firstItem.entryMode.ifBlank { "limit" },
                parsingStatus = firstItem.status,
                parsingConfidence = firstItem.confidence,
                manualReviewStatus = firstItem.review,
                parsingExplanation = firstItem.explanation,
                updatedAt = now,
                signalCategory = firstCatOverride
            )
            core.clearSignalScaleMetadata(signalId, now)
            core.clearSignalResolvedContract(signalId, now)
            val sigEditDate = TimeUtils.notificationInstant(joined.notificationTime, joined.receivedAt)
                .atZone(SignalLifecyclePolicy.IST_ZONE).toLocalDate()
            val editUnderlying = firstItem.symbol?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { FyersSymbolMapper.normalizeUnderlying(it) }
            val parsedReparseHint = OptionsContractHelper.parseExpiryHint(firstItem.expiryDate, sigEditDate)
            val editExpIso = if (parsedReparseHint != null && !parsedReparseHint.isMonthOnly) {
                OptionsContractHelper.formatIsoDate(parsedReparseHint.date)
            } else null
            if (editUnderlying != null || editExpIso != null) {
                core.updateSignalResolvedContract(
                    id = signalId,
                    resolvedUnderlying = editUnderlying,
                    resolvedExpiryDate = editExpIso,
                    resolvedContractSymbol = null,
                    resolvedProvider = null,
                    resolvedLotSize = null,
                    resolvedLotSource = null,
                    updatedAt = now
                )
            }

            if (newlyLinkedTeaser != null) {
                core.updateSignalReferenceLink(
                    id = signalId,
                    entryPrice = firstItem.entryPrice,
                    additionalEntries = JsonUtils.doubleListToJson(firstItem.additionalEntries),
                    entryMode = firstItem.entryMode.ifBlank { "limit" },
                    referenceRawNotificationId = linkedRefRawId,
                    referenceSignalTime = linkedRefTimeIso,
                    referenceEntryPrice = linkedRefEntry,
                    parsingExplanation = firstItem.explanation,
                    updatedAt = now
                )
                if (joined.duplicateReason?.startsWith("signal_update:") == true) {
                    core.clearFalseSignalUpdate(joined.rawNotificationId)
                }
                val teaserGroup = "teaser-${newlyLinkedTeaser.rawNotificationId}-${java.util.UUID.randomUUID().toString().replace("-", "").take(8)}"
                val teaserReason = "${SignalIngestionService.TEASER_REFERENCE_PREFIX}linked to signal #$signalId"
                core.markRawTeaserReference(newlyLinkedTeaser.rawNotificationId, teaserGroup, teaserReason)
                val archivedExpl = (newlyLinkedTeaser.parsingExplanation.orEmpty().trimEnd('.') +
                    " | Linked into signal #$signalId.").trim()
                core.updateSignalTeaserLinked(newlyLinkedTeaser.id, archivedExpl, now)
                verDao.deleteScheduleForSignal(newlyLinkedTeaser.id)
            } else if (firstItem.status == "waiting_setup") {
                // Waiting teasers must never remain scheduled for auto-verification
                verDao.deleteScheduleForSignal(signalId)
                // If an unlinked matching full setup already exists right after this teaser, link forward now
                if (!isDup && isTeaserCat && teaserAliases.isNotEmpty() &&
                    !firstItem.symbol.isNullOrBlank() && firstItem.direction in setOf("BUY", "SELL")
                ) {
                    val fullCandidates = core.findUnlinkedFullSignalsForChannel(
                        channel = joined.channel.orEmpty(),
                        categoryAliases = teaserAliases,
                        symbol = firstItem.symbol!!,
                        direction = firstItem.direction!!,
                        excludeRawId = joined.rawNotificationId
                    )
                    val matchedFull = fullCandidates.firstOrNull { cand ->
                        val candTime = TimeUtils.notificationInstant(cand.notificationTime, cand.receivedAt)
                        val deltaSec = Duration.between(sigDt, candTime).seconds
                        deltaSec in 0L..(teaserWindowMinutes * 60L)
                    }
                    if (matchedFull != null) {
                        val refTimeIso = sigDt.toString()
                        val fullAdditional = JsonUtils.jsonToDoubleList(matchedFull.additionalEntries)
                        val (mergedEntry, mergedAdditional) = SignalIngestionService.mergeTeaserAndFullEntries(
                            teaserEntry = firstItem.entryPrice,
                            fullPrimary = matchedFull.entryPrice,
                            fullAdditional = fullAdditional,
                            teaserAdditional = firstItem.additionalEntries
                        )
                        val resolvedMode = if (matchedFull.entryPrice == null && firstItem.entryPrice != null) {
                            "limit"
                        } else {
                            matchedFull.entryMode.ifBlank { "limit" }
                        }
                        val allRefEntries = listOfNotNull(firstItem.entryPrice) + firstItem.additionalEntries
                        val refPriceSuffix = if (allRefEntries.isNotEmpty()) {
                            " @ ${allRefEntries.joinToString("/") { DefaultRulesEngine.formatG(it) }}"
                        } else ""
                        var fullExpl = (matchedFull.parsingExplanation.orEmpty().trimEnd('.') +
                            " | Linked teaser #$signalId ($refTimeIso$refPriceSuffix).").trim()
                        // If Forex 1:1 RR is active and teaser supplied an entry price, recompute 1:1 SL/TP from raw full message + merged avg entry
                        val fullCat = matchedFull.category.orEmpty()
                        if (forexRrConfig.enabled &&
                            firstItem.entryPrice != null &&
                            DefaultRulesEngine.normalizeSlCategory(fullCat, matchedFull.symbol, matchedFull.optionType) == "FOREX"
                        ) {
                            val rawFullParsed = SignalParser.parseSignal(
                                matchedFull.message.orEmpty(),
                                fullCat,
                                slRules = null,
                                forexRrConfig = null
                            ).copy(
                                symbol = matchedFull.symbol,
                                direction = matchedFull.direction,
                                entryPrice = mergedEntry ?: matchedFull.entryPrice,
                                additionalEntries = mergedAdditional,
                                entryMode = resolvedMode,
                                status = "parsed"
                            )
                            val rrUpdated = DefaultRulesEngine.applyForexOneToOneRule(rawFullParsed, fullCat, forexRrConfig)
                            fullExpl = (rrUpdated.explanation.trimEnd('.') +
                                " | Linked teaser #$signalId ($refTimeIso$refPriceSuffix).").trim()
                            core.updateSignalDefaults(
                                id = matchedFull.id,
                                stopLoss = rrUpdated.stopLoss,
                                targets = JsonUtils.doubleListToJson(rrUpdated.targets),
                                explanation = fullExpl,
                                updatedAt = now
                            )
                        }
                        core.updateSignalReferenceLink(
                            id = matchedFull.id,
                            entryPrice = mergedEntry ?: matchedFull.entryPrice,
                            additionalEntries = JsonUtils.doubleListToJson(mergedAdditional),
                            entryMode = resolvedMode,
                            referenceRawNotificationId = joined.rawNotificationId,
                            referenceSignalTime = refTimeIso,
                            referenceEntryPrice = firstItem.entryPrice,
                            parsingExplanation = fullExpl,
                            updatedAt = now
                        )
                        if (matchedFull.duplicateReason?.startsWith("signal_update:") == true) {
                            core.clearFalseSignalUpdate(matchedFull.rawNotificationId)
                        }
                        val teaserGroup = "teaser-${joined.rawNotificationId}-${java.util.UUID.randomUUID().toString().replace("-", "").take(8)}"
                        val teaserReason = "${SignalIngestionService.TEASER_REFERENCE_PREFIX}linked to signal #${matchedFull.id}"
                        core.markRawTeaserReference(joined.rawNotificationId, teaserGroup, teaserReason)
                        val archivedExpl = (firstItem.explanation.trimEnd('.') +
                            " | Linked into signal #${matchedFull.id}.").trim()
                        core.updateSignalTeaserLinked(signalId, archivedExpl, now)
                        firstItem = firstItem.copy(status = "teaser_linked", explanation = archivedExpl)
                    }
                }
            }

            core.insertParsingRun(
                ParsingRunEntity(
                    signalId = signalId,
                    runType = runType,
                    parsedAt = now,
                    status = firstItem.status,
                    confidence = firstItem.confidence,
                    explanation = firstItem.explanation,
                    snapshotJson = JsonUtils.parsedSignalToJsonObject(firstItem).toString()
                )
            )
            if (firstItem.status != "waiting_setup" && firstItem.status != "teaser_linked") {
                ensureScheduleForSignal(core, verDao, signalId, sigDt, firstItem, isDup, now)
            }

            val siblings = core.getSiblingSignals(joined.rawNotificationId, signalId)
            val extraItems = items.drop(1)
            for (idx in extraItems.indices) {
                val rawExtra = extraItems[idx]
                val extraCatOverride = SignalIngestionService.resolveSignalCategoryOverride(
                    rawCat, rawExtra.category, rawExtra.symbol, rawExtra.optionType
                )
                val extra = DefaultRulesEngine.applyPostParseRules(
                    rawExtra, extraCatOverride ?: rawCat, rules, forexRrConfig
                )
                val extraId: Long
                if (idx < siblings.size) {
                    extraId = siblings[idx].id
                    core.updateSignalParsedFields(
                        id = extraId,
                        symbol = extra.symbol,
                        direction = extra.direction,
                        entryPrice = extra.entryPrice,
                        additionalEntries = JsonUtils.doubleListToJson(extra.additionalEntries),
                        stopLoss = extra.stopLoss,
                        targets = JsonUtils.doubleListToJson(extra.targets),
                        optionType = extra.optionType,
                        strikePrice = extra.strikePrice,
                        expiryDate = extra.expiryDate,
                        entryMode = extra.entryMode.ifBlank { "limit" },
                        parsingStatus = extra.status,
                        parsingConfidence = extra.confidence,
                        manualReviewStatus = extra.review,
                        parsingExplanation = extra.explanation,
                        updatedAt = now,
                        signalCategory = extraCatOverride
                    )
                } else {
                    extraId = core.insertSignal(
                        SignalEntity(
                            rawNotificationId = joined.rawNotificationId,
                            signalCategory = extraCatOverride,
                            symbol = extra.symbol,
                            direction = extra.direction,
                            entryPrice = extra.entryPrice,
                            additionalEntries = JsonUtils.doubleListToJson(extra.additionalEntries),
                            stopLoss = extra.stopLoss,
                            targets = JsonUtils.doubleListToJson(extra.targets),
                            optionType = extra.optionType,
                            strikePrice = extra.strikePrice,
                            expiryDate = extra.expiryDate,
                            entryMode = extra.entryMode.ifBlank { "limit" },
                            parsingStatus = extra.status,
                            parsingConfidence = extra.confidence,
                            manualReviewStatus = extra.review,
                            parsingExplanation = extra.explanation,
                            updatedAt = now
                        )
                    )
                }
                core.insertParsingRun(
                    ParsingRunEntity(
                        signalId = extraId,
                        runType = runType,
                        parsedAt = now,
                        status = extra.status,
                        confidence = extra.confidence,
                        explanation = extra.explanation,
                        snapshotJson = JsonUtils.parsedSignalToJsonObject(extra).toString()
                    )
                )
                ensureScheduleForSignal(core, verDao, extraId, sigDt, extra, isDup, now)
            }
            if (siblings.size > extraItems.size) {
                val staleIds = siblings.drop(extraItems.size).map { it.id }
                core.deleteSignalsByIds(staleIds)
            }
            core.insertSystemLog(SystemLogEntity(createdAt = now, severity = "INFO", source = "parser", message = "Re-parsed signal $signalId (${items.size} trade(s))"))
            firstItem
        }

        eventBus.emit(AppEvent("signal.changed", signalId, "reparsed", null, now))
        return primary
    }

    suspend fun reparseSignalsBatch(
        signalIds: List<Long>,
        runType: String = "batch_reparse",
        jobId: String = "",
        emitProgress: Boolean = false,
        onProgress: suspend (completed: Int, total: Int, signalId: Long, status: String) -> Unit = { _, _, _, _ -> }
    ): List<Pair<Long, String>> {
        val cleanIds = signalIds.distinct()
        if (cleanIds.isEmpty()) return emptyList()
        val total = cleanIds.size
        val effectiveJobId = jobId.ifBlank { "reparse-${System.currentTimeMillis()}" }
        fun pushProgress(active: Boolean, completed: Int, phase: String, signalId: Long?, symbol: String?, msg: String) {
            if (!emitProgress) return
            eventBus.updateBatchProgress(
                BatchProgressState(
                    active = active,
                    action = "reparse",
                    jobId = effectiveJobId,
                    completed = completed,
                    total = total,
                    currentSignalId = signalId,
                    symbol = symbol,
                    phase = phase,
                    message = msg,
                    updatedAt = TimeUtils.utcNowIso()
                )
            )
        }

        val out = ArrayList<Pair<Long, String>>(total)
        pushProgress(true, 0, "reparsing", null, null, "0/$total")
        try {
            for ((idx, sid) in cleanIds.withIndex()) {
                val p = reparseSignal(sid, runType)
                val status = p?.status ?: "missing"
                out += sid to status
                val completed = idx + 1
                val sym = p?.symbol
                val symTag = sym?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                pushProgress(true, completed, "reparsing", sid, sym, "$completed/$total$symTag")
                onProgress(completed, total, sid, status)
            }
            return out
        } finally {
            pushProgress(false, out.size, "done", null, null, "${out.size}/$total")
        }
    }

    private suspend fun ensureScheduleForSignal(
        core: CoreDao,
        verDao: VerificationDao,
        signalId: Long,
        sigDt: Instant,
        item: ParsedSignal,
        isDuplicate: Boolean,
        nowIso: String
    ) {
        val canVerify = item.status == "parsed" &&
            !isDuplicate &&
            !item.symbol.isNullOrBlank() &&
            item.direction in setOf("BUY", "SELL") &&
            (item.entryPrice != null || item.entryMode == "market_now")
        if (!canVerify || verDao.getScheduleForSignal(signalId) != null) return

        val settings = core.getAllSettings().associate { it.key to it.value }
        val initial = settings["verification_initial_wait_minutes"]?.toIntOrNull() ?: 15
        val interval = settings["verification_repeat_minutes"]?.toIntOrNull() ?: 15
        val entryExpiryHours = settings["verification_entry_expiry_hours"]?.toLongOrNull()
            ?: SignalLifecyclePolicy.DEFAULT_ENTRY_EXPIRY_HOURS
        val monitorDays = SignalLifecyclePolicy.resolveTradeMonitorDays(settings)
        val first = sigDt.plus(Duration.ofMinutes(initial.toLong()))
        val expires = SignalLifecyclePolicy.tradeMonitorUntil(sigDt, monitorDays)
        val now = Instant.now()
        val eligibleForAuto = SignalLifecyclePolicy.isEligibleForAutoMonitoring(
            signalStart = sigDt,
            now = now,
            category = item.category,
            symbol = item.symbol,
            optionType = item.optionType,
            entryExpiryHours = entryExpiryHours
        )
        val nextAt = if (eligibleForAuto) (if (first.isAfter(now)) first else now).toString() else null

        verDao.insertSchedule(
            VerificationScheduleEntity(
                signalId = signalId,
                signalStartAt = sigDt.toString(),
                initialWaitMinutes = initial,
                intervalMinutes = interval,
                timeframe = settings["verification_timeframe"] ?: "1m",
                firstScheduledAt = first.toString(),
                nextScheduledAt = nextAt,
                expiresAt = expires.toString(),
                status = if (eligibleForAuto) "scheduled" else "manual_required",
                lastResult = if (eligibleForAuto) null else "Previous-day signal — manual market verification needed",
                createdAt = nowIso,
                updatedAt = nowIso
            )
        )
    }

    suspend fun verifySignalAndGetChart(signalId: Long): VerifyAndChartResult? {
        val verifyOut = verificationService.processSignal(signalId, "manual")
        if (verifyOut.status == "missing") return null
        val enriched = getSignalEnriched(signalId, leanListMode = false) ?: return null
        val candles = verifyOut.chartCandles
        if (candles == null) {
            val fallbackChart = getSignalChart(signalId, refresh = false) ?: return null
            return VerifyAndChartResult(verify = verifyOut, signal = enriched, chart = fallbackChart)
        }
        val record = enriched.row
        val sigDt = TimeUtils.notificationInstant(record.notificationTime, record.receivedAt)
        val sigDateIst = sigDt.atZone(SignalLifecyclePolicy.IST_ZONE).toLocalDate()
        val provider = verifyOut.resolvedProvider ?: record.resolvedProvider ?: "twelve_data"
        val cacheSym = verifyOut.resolvedCacheSymbol
            ?: VerificationService.normalizeCacheSymbol(provider, record.resolvedContractSymbol ?: record.symbol.orEmpty())
        val dte = OptionsContractHelper.computeDte(
            record.resolvedExpiryDate?.takeIf { it.isNotBlank() } ?: record.expiryDate,
            refDate = sigDateIst
        )
        val resolvedContractSym = verifyOut.resolvedContractSymbol
            ?: record.resolvedContractSymbol
            ?: cacheSym.takeIf { it.isNotBlank() && !it.startsWith(VerificationService.FYERS_UNRESOLVED_PREFIX) }
        val expiredNotice = if (dte.isExpired) {
            OptionsContractHelper.buildExpiredContractMessage(
                underlying = record.symbol,
                contractSymbol = resolvedContractSym,
                expiryIso = dte.expiryIso,
                signalDateIso = sigDateIst.toString(),
                hasPreservedCache = candles.isNotEmpty()
            )
        } else null
        val allEntriesChart = buildList {
            record.entryPrice?.let { add(it) }
            for (ex in JsonUtils.jsonToDoubleList(record.additionalEntries)) if (ex !in this) add(ex)
        }
        val avgEntryChart = allEntriesChart.takeIf { it.isNotEmpty() }?.average()?.let { DefaultRulesEngine.roundValue(it, 6) }
        val chart = SignalChartData(
            signalId = signalId,
            symbol = record.symbol,
            resolvedSymbol = cacheSym,
            tradingSymbol = verifyOut.resolvedTradingSymbol ?: VerificationService.oilFeedDisplayLabel(cacheSym),
            provider = provider,
            direction = record.direction,
            notificationTime = sigDt.toString(),
            entryPrice = record.entryPrice,
            additionalEntries = JsonUtils.jsonToDoubleList(record.additionalEntries),
            entryMode = record.entryMode.ifBlank { "limit" },
            stopLoss = record.stopLoss,
            targets = JsonUtils.jsonToDoubleList(record.targets),
            verificationStatus = record.verificationStatus,
            detail = record.tradeDetail,
            entryHitAt = record.entryHitAt,
            targetHitAt = record.targetHitAt,
            stopLossHitAt = record.stopLossHitAt,
            events = JsonUtils.jsonToEvents(record.eventsJson),
            candles = candles,
            referenceSignalTime = record.referenceSignalTime,
            referenceEntryPrice = record.referenceEntryPrice,
            priceScaleFactor = record.priceScaleFactor,
            rawLevelsJson = record.rawLevelsJson,
            averageEntryPrice = avgEntryChart,
            averageLeg = JsonUtils.jsonToAverageLeg(record.legsJson),
            expiryDate = record.expiryDate,
            resolvedExpiryDate = dte.expiryIso,
            resolvedContractSymbol = resolvedContractSym,
            dteDays = dte.dteDays,
            dteLabel = dte.label,
            isExpiredContract = dte.isExpired,
            expiredNotice = expiredNotice,
            lotSize = verifyOut.lotSize,
            lotSizeSource = verifyOut.lotSizeSource
        )
        return VerifyAndChartResult(verify = verifyOut, signal = enriched, chart = chart)
    }

    suspend fun getSignalChart(signalId: Long, refresh: Boolean = false): SignalChartData? {
        val record = db.coreDao().getSignalJoinedById(signalId) ?: return null
        val (provider, resolvedSym) = verificationService.resolveSignalProvider(record, allowNetworkResolution = refresh)
        val rawCacheSym = if (":" in resolvedSym) resolvedSym.substringAfter(":") else resolvedSym
        val cacheSym = VerificationService.normalizeCacheSymbol(provider, rawCacheSym)
        val instRow = if (provider == "angel_one") {
            if (":" in resolvedSym) {
                val exch = resolvedSym.substringBefore(":")
                db.marketDao().getInstrumentByTokenAndExchange(cacheSym, exch)
                    ?: db.marketDao().getInstrumentByToken(cacheSym)
            } else {
                db.marketDao().getInstrumentByToken(cacheSym)
            }
        } else null
        val sigDt = TimeUtils.notificationInstant(record.notificationTime, record.receivedAt)
        val sigDateIst = sigDt.atZone(SignalLifecyclePolicy.IST_ZONE).toLocalDate()
        val refDt = record.referenceSignalTime?.let { TimeUtils.parseUtcInstant(it) }
        val earliestChartDt = if (refDt != null && refDt.isBefore(sigDt)) refDt else sigDt
        val chartStart = TimeUtils.truncateToMinute(earliestChartDt).toString()

        val dte = OptionsContractHelper.computeDte(
            record.resolvedExpiryDate?.takeIf { it.isNotBlank() } ?: record.expiryDate,
            refDate = sigDateIst
        )
        var activeProvider = provider
        var activeResolvedSym = resolvedSym
        var activeCacheSym = cacheSym
        var activeInstRow = instRow
        var expiredNotice: String? = null
        if (refresh) {
            try {
                verificationService.fetchCandlesForResolvedContract(
                    provider = activeProvider,
                    resolvedSym = activeResolvedSym,
                    start = earliestChartDt,
                    end = Instant.now(),
                    sampleItem = record,
                    bypassEmptyCooldown = true
                )
            } catch (e: ProviderError) {
                if (e.category == "expired_contract" || dte.isExpired) {
                    expiredNotice = e.message
                } else {
                    val fallback = verificationService.attemptCrossProviderFallback(
                        failedProvider = activeProvider,
                        error = e,
                        record = record,
                        start = earliestChartDt,
                        end = Instant.now(),
                        bypassEmptyCooldown = true,
                        failedResolvedSym = activeResolvedSym
                    )
                    if (fallback != null) {
                        activeProvider = fallback.first
                        activeResolvedSym = fallback.second
                        val rawFallbackSym = if (":" in activeResolvedSym) activeResolvedSym.substringAfter(":") else activeResolvedSym
                        activeCacheSym = VerificationService.normalizeCacheSymbol(activeProvider, rawFallbackSym)
                        activeInstRow = if (activeProvider == "angel_one") {
                            if (":" in activeResolvedSym) {
                                val exch = activeResolvedSym.substringBefore(":")
                                db.marketDao().getInstrumentByTokenAndExchange(activeCacheSym, exch)
                                    ?: db.marketDao().getInstrumentByToken(activeCacheSym)
                            } else {
                                db.marketDao().getInstrumentByToken(activeCacheSym)
                            }
                        } else null
                    }
                }
            } catch (_: Exception) {
            }
        }

        val candles = verificationService.loadSignalCandlesWithSiblingCache(
            record = record,
            provider = activeProvider,
            resolvedSym = activeResolvedSym,
            cacheSym = activeCacheSym,
            startIso = chartStart,
            limit = VerificationService.CHART_CANDLE_LIMIT,
            fallbackPersistedPair = provider to cacheSym
        )
        if (dte.isExpired && expiredNotice == null) {
            expiredNotice = OptionsContractHelper.buildExpiredContractMessage(
                underlying = record.symbol,
                contractSymbol = record.resolvedContractSymbol ?: activeResolvedSym.takeIf { !it.startsWith(VerificationService.FYERS_UNRESOLVED_PREFIX) },
                expiryIso = dte.expiryIso,
                signalDateIso = sigDateIst.toString(),
                hasPreservedCache = candles.isNotEmpty()
            )
        }
        val allEntriesChart = buildList {
            record.entryPrice?.let { add(it) }
            for (ex in JsonUtils.jsonToDoubleList(record.additionalEntries)) if (ex !in this) add(ex)
        }
        val avgEntryChart = allEntriesChart.takeIf { it.isNotEmpty() }?.average()?.let { DefaultRulesEngine.roundValue(it, 6) }
        val rules = getDefaultSlRules()
        val (lotSize, lotSource) = verificationService.resolveDynamicLotSize(record, activeProvider, activeResolvedSym, rules)
        val oilFeedLabel = VerificationService.oilFeedDisplayLabel(activeCacheSym)
        return SignalChartData(
            signalId = signalId,
            symbol = record.symbol,
            resolvedSymbol = activeCacheSym,
            tradingSymbol = activeInstRow?.tradingSymbol ?: oilFeedLabel,
            provider = activeProvider,
            direction = record.direction,
            notificationTime = sigDt.toString(),
            entryPrice = record.entryPrice,
            additionalEntries = JsonUtils.jsonToDoubleList(record.additionalEntries),
            entryMode = record.entryMode.ifBlank { "limit" },
            stopLoss = record.stopLoss,
            targets = JsonUtils.jsonToDoubleList(record.targets),
            verificationStatus = record.verificationStatus,
            detail = record.tradeDetail,
            entryHitAt = record.entryHitAt,
            targetHitAt = record.targetHitAt,
            stopLossHitAt = record.stopLossHitAt,
            events = JsonUtils.jsonToEvents(record.eventsJson),
            candles = candles,
            referenceSignalTime = record.referenceSignalTime,
            referenceEntryPrice = record.referenceEntryPrice,
            priceScaleFactor = record.priceScaleFactor,
            rawLevelsJson = record.rawLevelsJson,
            averageEntryPrice = avgEntryChart,
            averageLeg = JsonUtils.jsonToAverageLeg(record.legsJson),
            expiryDate = record.expiryDate,
            resolvedExpiryDate = dte.expiryIso,
            resolvedContractSymbol = record.resolvedContractSymbol ?: resolvedSym.takeIf { !it.startsWith(VerificationService.FYERS_UNRESOLVED_PREFIX) },
            dteDays = dte.dteDays,
            dteLabel = dte.label,
            isExpiredContract = dte.isExpired,
            expiredNotice = expiredNotice,
            lotSize = lotSize,
            lotSizeSource = lotSource
        )
    }

    fun isIndianContractEligible(record: SignalJoinedRow): Boolean {
        val rawSym = (record.symbol ?: "").trim().uppercase(Locale.US)
        if (rawSym.isBlank()) return false
        val cleanSym = rawSym.replace("/", "").replace("-", "").replace(" ", "")
        if (cleanSym in VerificationService.FOREX_ROUTED_SYMBOLS) return false
        val cat = (record.category ?: "").trim().lowercase(Locale.US).replace('_', ' ')
        if (cat in setOf("crypto", "cryptocurrency", "forex", "fx")) return false
        return true
    }

    suspend fun getAvailableExpiriesForSignal(signalId: Long): List<ContractExpiryOption> {
        val record = db.coreDao().getSignalJoinedById(signalId) ?: return emptyList()
        if (!isIndianContractEligible(record)) return emptyList()

        val rawSym = (record.symbol ?: "").trim()
        val strike = record.strikePrice
        val optType = (record.optionType ?: "").trim().uppercase(Locale.US)
        val isOption = strike != null && strike > 0.0 && optType in setOf("CE", "PE")
        val trimmedUpper = Regex("\\s+").replace(rawSym.uppercase(Locale.US), " ")
        val aliased = VerificationService.SYMBOL_ALIASES[trimmedUpper] ?: trimmedUpper
        val targetUnderlying = FyersSymbolMapper.normalizeUnderlying(aliased)
        if (targetUnderlying.isBlank()) return emptyList()

        val (angelExch, instTypes) = verificationService.segmentAndTypesFor(record.category.orEmpty(), targetUnderlying, isOption)
        val fyersExchSeg = when (angelExch.firstOrNull()) {
            "BFO" -> "FYERS_BSE"
            "MCX" -> "FYERS_MCX"
            else -> "FYERS_NSE"
        }
        val fyersRawExch = when (angelExch.firstOrNull()) {
            "BFO" -> "BSE"
            "MCX" -> "MCX"
            else -> "NSE"
        }
        val allExchanges = (angelExch + listOf(fyersExchSeg, "FYERS")).distinct()
        val allowedExchanges = (angelExch + listOf(fyersExchSeg, fyersRawExch))
            .map { it.uppercase(Locale.US) }
            .toSet()

        val sqlHint = if (targetUnderlying.length >= 5) targetUnderlying.take(5) else targetUnderlying
        val rawRows = if (isOption && strike != null) {
            db.marketDao().findOptionInstruments(allExchanges, instTypes, strike * 100.0, strike, "%$optType")
        } else {
            db.marketDao().findFutureInstruments(allExchanges, instTypes, "%$sqlHint%")
        }
        val matchingRows = rawRows.filter { row ->
            FyersSymbolMapper.rowMatchesExactRootAndExchange(row, targetUnderlying, allowedExchanges)
        }

        val sigDateIst = TimeUtils.notificationInstant(record.notificationTime, record.receivedAt)
            .atZone(SignalLifecyclePolicy.IST_ZONE).toLocalDate()
        val todayIst = LocalDate.now(SignalLifecyclePolicy.IST_ZONE)
        val mode = (db.coreDao().getSetting("india_market_provider_mode") ?: "angel_one_then_fyers")
            .trim().lowercase(Locale.US)
        val preferredProvider = when {
            !record.resolvedProvider.isNullOrBlank() && record.resolvedProvider.lowercase(Locale.US) in setOf("angel_one", "fyers") ->
                record.resolvedProvider.lowercase(Locale.US)
            mode.startsWith("fyers") -> "fyers"
            else -> "angel_one"
        }
        val currentContractUpper = (record.resolvedContractSymbol ?: "").trim().uppercase(Locale.US)
        val currentExpiryIso = record.resolvedExpiryDate?.takeIf { it.isNotBlank() }?.let {
            OptionsContractHelper.parseExpiryHint(it, sigDateIst)?.takeIf { h -> !h.isMonthOnly }?.date?.toString()
        } ?: record.expiryDate?.takeIf { it.isNotBlank() }?.let {
            OptionsContractHelper.parseExpiryHint(it, sigDateIst)?.takeIf { h -> !h.isMonthOnly }?.date?.toString()
        }

        val dispFmt = java.time.format.DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.US)

        data class CandidateItem(
            val expDate: LocalDate,
            val tradingSymbol: String,
            val contractSymbol: String,
            val provider: String,
            val exchange: String,
            val lotSize: Double?,
            val matchesCurrentContract: Boolean
        )

        val candidatesByDate = linkedMapOf<LocalDate, MutableList<CandidateItem>>()
        for (row in matchingRows) {
            val expDate = verificationService.parseMasterExpiry(row.expiry) ?: continue
            val isFyersRow = row.exchangeSegment.startsWith("FYERS", ignoreCase = true) ||
                row.tradingSymbol.startsWith("NSE:", ignoreCase = true) ||
                row.tradingSymbol.startsWith("BSE:", ignoreCase = true) ||
                row.tradingSymbol.startsWith("MCX:", ignoreCase = true)
            val provider = if (isFyersRow) "fyers" else "angel_one"
            val contractSym = if (isFyersRow) {
                row.tradingSymbol.ifBlank { row.instrumentToken }.trim().uppercase(Locale.US)
            } else {
                "${row.exchangeSegment.trim().uppercase(Locale.US)}:${row.instrumentToken.trim()}"
            }
            val exch = if (isFyersRow) {
                contractSym.substringBefore(":", fyersRawExch)
            } else {
                row.exchangeSegment.trim().uppercase(Locale.US)
            }
            val tsym = row.tradingSymbol.ifBlank { contractSym }.trim().uppercase(Locale.US)
            val lot = row.lotSize?.takeIf { it > 0.0 }
            val matchesCur = currentContractUpper.isNotBlank() && contractSym.equals(currentContractUpper, ignoreCase = true)
            candidatesByDate.getOrPut(expDate) { mutableListOf() } += CandidateItem(
                expDate = expDate,
                tradingSymbol = tsym,
                contractSymbol = contractSym,
                provider = provider,
                exchange = exch,
                lotSize = lot,
                matchesCurrentContract = matchesCur
            )
        }

        val options = mutableListOf<ContractExpiryOption>()
        for ((expDate, list) in candidatesByDate) {
            val best = list.sortedWith(
                compareByDescending<CandidateItem> { it.matchesCurrentContract }
                    .thenByDescending { it.provider == preferredProvider }
                    .thenByDescending { it.tradingSymbol.isNotBlank() }
            ).first()
            val iso = expDate.toString()
            val dteDays = java.time.temporal.ChronoUnit.DAYS.between(todayIst, expDate)
            val isExpired = expDate.isBefore(todayIst)
            val isExpiredAtSignal = expDate.isBefore(sigDateIst)
            val dteTag = when {
                isExpired -> "Expired"
                dteDays == 0L -> "0 DTE • Today"
                else -> "$dteDays DTE"
            }
            val isSelected = best.matchesCurrentContract || (currentExpiryIso != null && currentExpiryIso == iso)
            options += ContractExpiryOption(
                expiryDate = iso,
                label = "${expDate.format(dispFmt)} ($dteTag)",
                tradingSymbol = best.tradingSymbol,
                contractSymbol = best.contractSymbol,
                provider = best.provider,
                exchange = best.exchange,
                dteDays = dteDays,
                isExpired = isExpired,
                isExpiredAtSignal = isExpiredAtSignal,
                isSelected = isSelected,
                lotSize = best.lotSize
            )
        }

        // Preserve currently persisted contract in list if it has already been purged from broker master
        if (currentExpiryIso != null && options.none { it.expiryDate == currentExpiryIso }) {
            val curDate = runCatching { LocalDate.parse(currentExpiryIso) }.getOrNull()
            if (curDate != null) {
                val dteDays = java.time.temporal.ChronoUnit.DAYS.between(todayIst, curDate)
                val isExpired = curDate.isBefore(todayIst)
                val dteTag = when {
                    isExpired -> "Expired"
                    dteDays == 0L -> "0 DTE • Today"
                    else -> "$dteDays DTE"
                }
                val fallbackContract = currentContractUpper.ifBlank { "${angelExch.firstOrNull() ?: "NFO"}:$targetUnderlying" }
                options += ContractExpiryOption(
                    expiryDate = currentExpiryIso,
                    label = "${curDate.format(dispFmt)} ($dteTag)",
                    tradingSymbol = fallbackContract,
                    contractSymbol = fallbackContract,
                    provider = preferredProvider,
                    exchange = fallbackContract.substringBefore(":", angelExch.firstOrNull() ?: "NFO"),
                    dteDays = dteDays,
                    isExpired = isExpired,
                    isExpiredAtSignal = curDate.isBefore(sigDateIst),
                    isSelected = true,
                    lotSize = record.resolvedLotSize
                )
            }
        }

        val activeAtSignal = options.filter { !it.isExpiredAtSignal }.sortedBy { it.expiryDate }
        val expiredBeforeSignal = options.filter { it.isExpiredAtSignal }.sortedByDescending { it.expiryDate }
        return activeAtSignal + expiredBeforeSignal
    }

    suspend fun selectContractExpiryForSignal(
        signalId: Long,
        expiryIso: String,
        contractSymbol: String? = null,
        provider: String? = null,
        reverify: Boolean = true
    ): SignalChartData? {
        val core = db.coreDao()
        val record = core.getSignalJoinedById(signalId) ?: return null
        val available = getAvailableExpiriesForSignal(signalId)
        val cleanExpiry = expiryIso.trim()
        val cleanContract = contractSymbol?.trim()?.takeIf { it.isNotBlank() }
        val matched = available.firstOrNull { opt ->
            opt.expiryDate == cleanExpiry && (cleanContract == null || opt.contractSymbol.equals(cleanContract, ignoreCase = true))
        } ?: available.firstOrNull { it.expiryDate == cleanExpiry }

        val targetExpiry = matched?.expiryDate ?: cleanExpiry.takeIf { it.isNotBlank() } ?: return null
        val targetContract = matched?.contractSymbol ?: cleanContract
        val targetProvider = matched?.provider ?: provider?.trim()?.lowercase(Locale.US)?.takeIf { it in setOf("angel_one", "fyers") }
        val targetUnderlying = FyersSymbolMapper.normalizeUnderlying(record.resolvedUnderlying ?: record.symbol.orEmpty())
            .ifBlank { record.symbol }
        val now = TimeUtils.utcNowIso()

        val rules = getDefaultSlRules()
        val prof = DefaultRulesEngine.resolveInstrumentProfile(rules, record.category, record.symbol, record.optionType)
        val lockedLot = prof.symbolLotSize?.takeIf { it > 0.0 }
        val resolvedLot = lockedLot ?: matched?.lotSize?.takeIf { it > 0.0 } ?: record.resolvedLotSize
        val resolvedLotSrc = if (lockedLot != null) {
            prof.lotSizeSource?.takeIf { it.isNotBlank() } ?: "manual"
        } else {
            record.resolvedLotSource
        }

        core.updateSignalExpiryOnly(signalId, targetExpiry, now)
        core.updateSignalResolvedContract(
            id = signalId,
            resolvedUnderlying = targetUnderlying,
            resolvedExpiryDate = targetExpiry,
            resolvedContractSymbol = targetContract,
            resolvedProvider = targetProvider,
            resolvedLotSize = resolvedLot,
            resolvedLotSource = resolvedLotSrc,
            updatedAt = now
        )
        if (reverify) {
            verificationService.processSignal(signalId, "manual")
        }
        eventBus.emit(AppEvent("signal.changed", signalId, "expiry_updated", targetExpiry, now))
        return getSignalChart(signalId, refresh = reverify)
    }

    suspend fun selectOilFeedForSignal(
        signalId: Long,
        oilFeed: String,
        reverify: Boolean = true,
        setAsDefault: Boolean = false
    ): SignalChartData? {
        val core = db.coreDao()
        val record = core.getSignalJoinedById(signalId) ?: return null
        if (!VerificationService.isOilFeedEligible(record.symbol, record.category)) {
            throw IllegalArgumentException("Crude oil feed switching is only supported for oil signals (USOIL / UKOIL / WTI / BRENT).")
        }
        val normalizedFeed = VerificationService.normalizeOilFeedId(oilFeed)
        if (oilFeed.isNotBlank() && normalizedFeed.isBlank()) {
            throw IllegalArgumentException("Unsupported crude oil feed: $oilFeed")
        }
        val now = TimeUtils.utcNowIso()
        if (setAsDefault) {
            core.upsertSetting(ApplicationSettingEntity("default_oil_feed", normalizedFeed, now))
        }
        core.updateSignalResolvedContract(
            id = signalId,
            resolvedUnderlying = record.resolvedUnderlying,
            resolvedExpiryDate = record.resolvedExpiryDate,
            resolvedContractSymbol = normalizedFeed.ifBlank { null },
            resolvedProvider = if (normalizedFeed.isNotBlank()) "twelve_data" else null,
            resolvedLotSize = record.resolvedLotSize,
            resolvedLotSource = record.resolvedLotSource,
            updatedAt = now
        )
        invalidateCaches(bumpVersion = true)
        if (reverify) {
            verificationService.processSignal(signalId, "manual")
        }
        eventBus.emit(AppEvent("signal.changed", signalId, "oil_feed_updated", normalizedFeed.ifBlank { "default" }, now))
        return getSignalChart(signalId, refresh = false)
    }

    suspend fun getMultiStrikeCandidateSignals(
        channel: String = "",
        dateIso: String = "",
        limit: Int = 250
    ): List<EnrichedSignal> {
        val all = getSignals(notificationFilter = "primary", limit = limit)
        return all.filter { sig ->
            val optType = (sig.row.optionType ?: "").trim().uppercase(Locale.US)
            val isOption = sig.row.strikePrice != null && sig.row.strikePrice > 0.0 && optType in setOf("CE", "PE")
            if (!isOption) return@filter false
            if (sig.row.parsingStatus in setOf("waiting_setup", "teaser_linked")) return@filter false
            if (channel.isNotBlank() && !(sig.row.channel ?: "").equals(channel.trim(), ignoreCase = true)) {
                return@filter false
            }
            if (dateIso.isNotBlank()) {
                val sigDate = TimeUtils.notificationInstant(sig.row.notificationTime, sig.row.receivedAt)
                    .atZone(SignalLifecyclePolicy.IST_ZONE).toLocalDate().toString()
                if (sigDate != dateIso.trim()) return@filter false
            }
            true
        }
    }

    suspend fun compareMultiStrikeSignal(
        signalId: Long,
        overrides: Map<String, Double> = emptyMap(),
        fetchMissingPreExpiry: Boolean = false
    ): MultiStrikeComparisonSetup? {
        val record = db.coreDao().getSignalJoinedById(signalId) ?: return null
        val optType = (record.optionType ?: "").trim().uppercase(Locale.US)
        val sigStrike = record.strikePrice
        if (optType !in setOf("CE", "PE") || sigStrike == null || sigStrike <= 0.0) return null

        val rawSym = (record.symbol ?: "").trim().uppercase(Locale.US)
        if (rawSym.isEmpty()) return null
        val underlying = (record.resolvedUnderlying ?: "").takeIf { it.isNotBlank() }
            ?: FyersSymbolMapper.normalizeUnderlying(rawSym)

        val sigDt = TimeUtils.notificationInstant(record.notificationTime, record.receivedAt)
        val sigDateIst = sigDt.atZone(SignalLifecyclePolicy.IST_ZONE).toLocalDate()
        val expDate = verificationService.effectiveLockedExpiry(record)
        val dte = OptionsContractHelper.computeDte(
            expDate?.toString() ?: record.resolvedExpiryDate ?: record.expiryDate,
            refDate = sigDateIst
        )
        val canEdit = !dte.isExpired

        var expiredNotice: String? = null
        val effectiveOverrides = if (canEdit) {
            overrides
        } else {
            if (overrides.isNotEmpty() || fetchMissingPreExpiry) {
                expiredNotice = "Strike changes and fresh strike candle fetches are locked because $underlying ($optType) expired on ${dte.expiryIso ?: "past expiry"} (signal date: $sigDateIst). Showing preserved pre-expiry cached candles."
            }
            emptyMap()
        }

        val catKey = DefaultRulesEngine.normalizeSlCategory(record.category, record.symbol, record.optionType)
        val exchList = when {
            catKey == "MCX" || underlying in VerificationService.MCX_SYMBOLS -> listOf("MCX", "FYERS_MCX")
            underlying in VerificationService.INDEX_BFO -> listOf("BFO", "FYERS_BSE")
            else -> listOf("NFO", "FYERS_NSE")
        }
        val instTypes = when {
            catKey == "MCX" || underlying in VerificationService.MCX_SYMBOLS -> listOf("OPTFUT")
            underlying in VerificationService.INDEX_BFO || underlying in VerificationService.INDEX_NFO -> listOf("OPTIDX", "OPTFUT")
            else -> listOf("OPTSTK", "OPTIDX")
        }
        val masterRows = db.marketDao().findInstrumentsForUnderlying(exchList, instTypes, "$underlying%")
            .filter { r ->
                FyersSymbolMapper.rowMatchesExactRootAndExchange(r, underlying, exchList.toSet()) &&
                    (dte.expiryDate == null || OptionsContractHelper.parseExpiryLocalDate(r.expiry, sigDateIst) == dte.expiryDate)
            }
        val masterStrikes = masterRows.mapNotNull { r ->
            val rawS = r.strike ?: 0.0
            when {
                rawS <= 0.0 -> null
                rawS >= 10000.0 && sigStrike < 1000.0 -> DefaultRulesEngine.roundValue(rawS / 100.0, 2)
                rawS > sigStrike * 50.0 -> DefaultRulesEngine.roundValue(rawS / 100.0, 2)
                else -> DefaultRulesEngine.roundValue(rawS, 2)
            }
        }.distinct().sorted()

        val entryInstant = record.entryHitAt?.let { TimeUtils.parseUtcInstant(it) }
            ?: record.referenceSignalTime?.let { TimeUtils.parseUtcInstant(it) }
            ?: sigDt
        val entryMinuteIso = TimeUtils.truncateToMinute(entryInstant).toString()

        val strikeStep = OptionsContractHelper.inferStrikeStep(underlying, masterStrikes, sigStrike)
        val ladder = OptionsContractHelper.generateDefault6BucketLadder(
            optionType = optType,
            spotOrAnchorPrice = sigStrike,
            strikeStep = strikeStep,
            availableStrikes = masterStrikes,
            manualOverrides = effectiveOverrides
        )

        val rules = getDefaultSlRules()
        val (baseProvider, baseResolved) = verificationService.resolveSignalProvider(record, allowNetworkResolution = false)
        val (resolvedLotSize, lotSource) = verificationService.resolveDynamicLotSize(record, baseProvider, baseResolved, rules)

        val rows = mutableListOf<MultiStrikeComparisonRow>()
        val fetchEnd = if (dte.expiryDate != null) {
            minOf(Instant.now(), OptionsContractHelper.expiryCloseInstant(dte.expiryDate))
        } else {
            Instant.now()
        }
        var networkBlocked = false

        for (slot in ladder) {
            val synthetic = record.copy(
                symbol = underlying,
                strikePrice = slot.selectedStrike,
                optionType = optType,
                resolvedUnderlying = underlying,
                resolvedExpiryDate = dte.expiryIso ?: record.resolvedExpiryDate,
                resolvedContractSymbol = null,
                resolvedProvider = null
            )
            val (provider, resolvedSym) = verificationService.resolveSignalProvider(
                synthetic,
                allowNetworkResolution = fetchMissingPreExpiry && canEdit && !networkBlocked
            )
            val rawCacheSym = if (":" in resolvedSym) resolvedSym.substringAfter(":") else resolvedSym
            val cacheSym = VerificationService.normalizeCacheSymbol(provider, rawCacheSym)
            val hasValidToken = !resolvedSym.startsWith(VerificationService.FYERS_UNRESOLVED_PREFIX) && ":" in resolvedSym

            var slotNote: String? = null
            if (fetchMissingPreExpiry && canEdit && hasValidToken && !networkBlocked) {
                try {
                    verificationService.fetchCandlesForResolvedContract(
                        provider = provider,
                        resolvedSym = resolvedSym,
                        start = TimeUtils.truncateToMinute(entryInstant),
                        end = fetchEnd,
                        sampleItem = synthetic,
                        bypassEmptyCooldown = true
                    )
                } catch (e: ProviderError) {
                    slotNote = e.message
                    if (e.category in setOf("rate_limited", "quota_exhausted", "auth_error")) {
                        networkBlocked = true
                    }
                } catch (_: Exception) {
                }
            }

            val candles = if (hasValidToken && cacheSym.isNotBlank()) {
                db.marketDao().getCandlesSince(
                    provider = provider,
                    symbol = cacheSym,
                    startIso = entryMinuteIso,
                    limit = VerificationService.CHART_CANDLE_LIMIT,
                    intervals = MarketDao.ONE_MINUTE_INTERVALS
                ).map {
                    Candle(it.provider, it.symbol, it.exchange, it.interval, it.candleTimestamp, it.open, it.high, it.low, it.close, it.volume ?: 0.0)
                }
            } else {
                emptyList()
            }

            val (slotLot, slotLotSrc) = if (hasValidToken) {
                verificationService.resolveDynamicLotSize(synthetic, provider, resolvedSym, rules)
            } else {
                resolvedLotSize to lotSource
            }

            val rowInst = if (provider == "angel_one" && hasValidToken) {
                val (ex, tok) = resolvedSym.split(":", limit = 2)
                db.marketDao().getInstrumentByTokenAndExchange(tok, ex)
                    ?: db.marketDao().getInstrumentByToken(tok)
            } else null
            val displayContract = rowInst?.tradingSymbol?.takeIf { it.isNotBlank() }
                ?: resolvedSym.takeIf { hasValidToken }

            val simRow = OptionsContractHelper.simulateStrikeAtTimestamp(
                bucket = slot.bucket,
                strikePrice = slot.selectedStrike,
                defaultStrikePrice = slot.defaultStrike,
                isOverridden = slot.isOverridden,
                direction = record.direction ?: "BUY",
                entryTimestampIso = entryMinuteIso,
                candles = candles,
                lotSize = slotLot,
                lotSizeSource = slotLotSrc,
                contractSymbol = displayContract,
                instrumentToken = if (hasValidToken) cacheSym else null,
                provider = provider,
                isExpiredWithoutCache = dte.isExpired && candles.isEmpty(),
                expiredNotice = slotNote ?: if (dte.isExpired && candles.isEmpty()) {
                    "Contract expired on ${dte.expiryIso ?: "past expiry"}; no pre-expiry cache for ${DefaultRulesEngine.formatG(slot.selectedStrike)} $optType"
                } else null
            )
            rows += simRow
        }

        val allAvailable = (masterStrikes + ladder.map { it.defaultStrike } + ladder.map { it.selectedStrike })
            .filter { it > 0.0 }
            .distinct()
            .sorted()

        return MultiStrikeComparisonSetup(
            signalId = signalId,
            channel = record.channel ?: "Unknown",
            symbol = underlying,
            optionType = optType,
            direction = record.direction ?: "BUY",
            signalTimestamp = sigDt.toString(),
            entryTimestamp = entryMinuteIso,
            referenceEntryPrice = record.entryPrice,
            signalStrikePrice = sigStrike,
            expiryDate = dte.expiryIso ?: record.expiryDate,
            dteDays = dte.dteDays,
            dteLabel = dte.label,
            isExpired = dte.isExpired,
            canEditStrikes = canEdit,
            expiredNotice = expiredNotice ?: if (dte.isExpired) {
                "Contract expired on ${dte.expiryIso ?: record.expiryDate}. Strike selection/new fetches are locked; displaying preserved pre-expiry cached candles."
            } else null,
            strikeStep = strikeStep,
            lotSize = resolvedLotSize,
            lotSizeSource = lotSource,
            availableStrikes = allAvailable,
            defaultLadder = ladder,
            rows = rows
        )
    }

    suspend fun getNotifications(
        limit: Int = 100,
        afterId: Long? = null,
        category: String = "",
        channel: String = "",
        dateFrom: String = "",
        dateTo: String = "",
        parsingStatus: String = "",
        notificationFilter: String = "all",
        groupId: Long? = null
    ): List<NotificationJoinedRow> {
        val clampedLimit = limit.coerceIn(1, 500)
        val where = mutableListOf<String>()
        val args = mutableListOf<Any>()

        if (afterId != null && afterId > 0) {
            where += "r.id > ?"
            args += afterId
        }
        if (category.isNotBlank()) {
            val aliases = categoryAliasesFor(category)
            where += "LOWER(COALESCE(r.category,'')) IN (${aliases.joinToString(",") { "?" }})"
            args.addAll(aliases)
        }
        if (channel.isNotBlank()) {
            where += "LOWER(TRIM(COALESCE(r.channel,''))) = LOWER(TRIM(?))"
            args += channel
        }
        if (groupId != null && groupId > 0L) {
            where += "EXISTS (SELECT 1 FROM channel_group_members cgm WHERE cgm.group_id = ? AND LOWER(TRIM(cgm.channel_name)) = LOWER(TRIM(COALESCE(r.channel,''))))"
            args += groupId
        }
        if (dateFrom.isNotBlank()) {
            where += "substr(COALESCE(r.notification_time, r.received_at), 1, 10) >= ?"
            args += dateFrom
        }
        if (dateTo.isNotBlank()) {
            where += "substr(COALESCE(r.notification_time, r.received_at), 1, 10) <= ?"
            args += dateTo
        }
        when (val ps = parsingStatus.trim().lowercase(Locale.US)) {
            "needs_review" -> where += "(s.parsing_status = 'needs_review' OR s.manual_review_status = 'required')"
            "parsed", "manually_corrected" -> {
                where += "s.parsing_status = ?"
                args += ps
            }
            "unparsed" -> where += "s.id IS NULL"
        }
        when (notificationFilter.lowercase(Locale.US)) {
            "primary" -> where += "r.is_duplicate = 0 AND (r.duplicate_reason IS NULL OR (r.duplicate_reason NOT LIKE 'signal_update:%' AND r.duplicate_reason NOT LIKE 'teaser_reference:%'))"
            "duplicates" -> where += "r.is_duplicate = 1"
            "updates" -> where += "r.is_duplicate = 0 AND r.duplicate_reason LIKE 'signal_update:%'"
            "references" -> where += "r.is_duplicate = 0 AND r.duplicate_reason LIKE 'teaser_reference:%'"
        }

        val sql = buildString {
            append(
                "SELECT r.*, s.id AS signal_id, s.symbol, s.direction, s.entry_price, s.additional_entries, " +
                    "s.stop_loss, s.targets, s.option_type, s.strike_price, s.expiry_date, s.entry_mode, " +
                    "s.parsing_status, s.manual_review_status, s.parsing_confidence, s.parsing_explanation, s.verification_status " +
                    "FROM raw_notifications r LEFT JOIN signals s ON s.raw_notification_id = r.id"
            )
            if (where.isNotEmpty()) append(" WHERE ").append(where.joinToString(" AND "))
            append(" ORDER BY r.id DESC LIMIT ?")
        }
        args += clampedLimit
        return db.coreDao().queryNotificationsJoined(SimpleSQLiteQuery(sql, args.toTypedArray()))
    }

    suspend fun getInboxChannels(category: String = ""): List<InboxChannelItem> {
        val core = db.coreDao()
        val todayDate = LocalDate.now().toString()
        val ver = eventBus.inboxVersion
        val cacheKey = "${category.trim().lowercase(Locale.US)}|$todayDate"
        inboxChannelsCache[cacheKey]?.let { cached ->
            if (cached.version == ver) return cached.value
        }

        // Fast filter from cached full list if available
        if (category.isNotBlank()) {
            inboxChannelsCache["|$todayDate"]?.let { allCached ->
                if (allCached.version == ver) {
                    val canon = canonicalCategory(category)
                    val filtered = allCached.value.filter { it.category.equals(canon, ignoreCase = true) }
                    inboxChannelsCache[cacheKey] = CachedEntry(ver, System.currentTimeMillis(), filtered)
                    return filtered
                }
            }
        }

        val where = mutableListOf<String>()
        val args = mutableListOf<Any>(todayDate)

        if (category.isNotBlank()) {
            val aliases = categoryAliasesFor(category)
            where += "LOWER(COALESCE(r.category,'')) IN (${aliases.joinToString(",") { "?" }})"
            args.addAll(aliases)
        }

        val sql = buildString {
            append(
                "SELECT agg.channel, agg.category, agg.total_messages, agg.today_messages, " +
                    "agg.parsed_count, agg.needs_review_count, agg.wins_count, agg.losses_count, " +
                    "r2.message AS last_message, agg.last_time, agg.last_raw_id " +
                    "FROM (" +
                    "SELECT COALESCE(NULLIF(TRIM(r.channel),''), 'Unknown') AS channel, " +
                    "COALESCE(NULLIF(TRIM(r.category),''), 'Uncategorized') AS category, " +
                    "COUNT(*) AS total_messages, " +
                    "COALESCE(SUM(CASE WHEN substr(COALESCE(r.notification_time, r.received_at), 1, 10) = ? THEN 1 ELSE 0 END), 0) AS today_messages, " +
                    "COALESCE(SUM(CASE WHEN s.parsing_status IN ('parsed','manually_corrected') THEN 1 ELSE 0 END), 0) AS parsed_count, " +
                    "COALESCE(SUM(CASE WHEN s.parsing_status = 'needs_review' OR s.manual_review_status = 'required' THEN 1 ELSE 0 END), 0) AS needs_review_count, " +
                    "COALESCE(SUM(CASE WHEN r.is_duplicate = 0 AND s.parsing_status IN ('parsed','manually_corrected') AND (s.verification_status = 'target_hit' OR s.final_result = 'target_hit') THEN 1 ELSE 0 END), 0) AS wins_count, " +
                    "COALESCE(SUM(CASE WHEN r.is_duplicate = 0 AND s.parsing_status IN ('parsed','manually_corrected') AND (s.verification_status = 'stop_loss_hit' OR s.final_result = 'stop_loss_hit') THEN 1 ELSE 0 END), 0) AS losses_count, " +
                    "MAX(COALESCE(r.notification_time, r.received_at)) AS last_time, " +
                    "MAX(r.id) AS last_raw_id " +
                    "FROM raw_notifications r LEFT JOIN signals s ON s.raw_notification_id = r.id"
            )
            if (where.isNotEmpty()) append(" WHERE ").append(where.joinToString(" AND "))
            append(" GROUP BY COALESCE(NULLIF(TRIM(r.channel),''), 'Unknown'), COALESCE(NULLIF(TRIM(r.category),''), 'Uncategorized')")
            append(") agg LEFT JOIN raw_notifications r2 ON r2.id = agg.last_raw_id ")
            append("ORDER BY agg.last_time DESC, agg.last_raw_id DESC")
        }

        val rawRows = core.queryInboxChannelSummaries(SimpleSQLiteQuery(sql, args.toTypedArray()))
        // Merge any legacy category alias rows for the same (channel, canonicalCategory) pair
        val merged = linkedMapOf<Pair<String, String>, InboxChannelItem>()
        for (row in rawRows) {
            val ch = row.channel?.trim()?.ifEmpty { "Unknown" } ?: "Unknown"
            val canonCat = canonicalCategory(row.category.orEmpty())
            val key = ch to canonCat
            val prev = merged[key]
            if (prev == null) {
                val decided = row.winsCount + row.lossesCount
                val wr = if (decided > 0) DefaultRulesEngine.roundValue(100.0 * row.winsCount / decided.toDouble(), 1) else null
                merged[key] = InboxChannelItem(
                    channel = ch,
                    category = canonCat,
                    totalMessages = row.totalMessages,
                    todayMessages = row.todayMessages,
                    parsedCount = row.parsedCount,
                    needsReviewCount = row.needsReviewCount,
                    winsCount = row.winsCount,
                    lossesCount = row.lossesCount,
                    winRate = wr,
                    lastMessage = row.lastMessage.orEmpty(),
                    lastTime = row.lastTime.orEmpty(),
                    lastRawId = row.lastRawId
                )
            } else {
                val useNew = row.lastRawId > prev.lastRawId
                val nextWins = prev.winsCount + row.winsCount
                val nextLosses = prev.lossesCount + row.lossesCount
                val decided = nextWins + nextLosses
                val wr = if (decided > 0) DefaultRulesEngine.roundValue(100.0 * nextWins / decided.toDouble(), 1) else null
                merged[key] = prev.copy(
                    totalMessages = prev.totalMessages + row.totalMessages,
                    todayMessages = prev.todayMessages + row.todayMessages,
                    parsedCount = prev.parsedCount + row.parsedCount,
                    needsReviewCount = prev.needsReviewCount + row.needsReviewCount,
                    winsCount = nextWins,
                    lossesCount = nextLosses,
                    winRate = wr,
                    lastMessage = if (useNew) row.lastMessage.orEmpty() else prev.lastMessage,
                    lastTime = if (useNew) row.lastTime.orEmpty() else prev.lastTime,
                    lastRawId = maxOf(prev.lastRawId, row.lastRawId)
                )
            }
        }
        val sorted = merged.values.sortedWith(compareByDescending<InboxChannelItem> { it.lastTime }.thenByDescending { it.lastRawId })
        if (inboxChannelsCache.size >= 16) inboxChannelsCache.clear()
        inboxChannelsCache[cacheKey] = CachedEntry(ver, System.currentTimeMillis(), sorted)
        return sorted
    }

    suspend fun getInboxMessages(
        channel: String,
        category: String = "",
        search: String = "",
        limit: Int = 200,
        date: String = ""
    ): InboxChannelHistory {
        val core = db.coreDao()
        val clampedLimit = limit.coerceIn(1, 1000)
        val cleanChannel = channel.trim().ifEmpty { "Unknown" }
        val canonCat = if (category.isNotBlank()) canonicalCategory(category) else ""
        val q = search.trim()
        val cleanDate = date.trim()
        val parsedDate = cleanDate.takeIf { it.isNotEmpty() }?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val dateBounds = parsedDate?.let { SignalLifecyclePolicy.istDayBoundsUtc(it) }
        val ver = eventBus.inboxVersion

        val msgCacheKey = "$cleanChannel|$canonCat|${q.lowercase(Locale.US)}|${parsedDate?.toString().orEmpty()}|$clampedLimit"
        inboxMessagesCache[msgCacheKey]?.let { cached ->
            if (cached.version == ver) return cached.value
        }

        // Fast indexed path: direct `r.channel = ?` uses `idx_raw_channel` B-Tree lookup (<1ms)
        // instead of scanning all raw_notifications rows via COALESCE(NULLIF(TRIM(...))).
        val useDirectIndex = cleanChannel != "Unknown"

        suspend fun queryRows(directIndex: Boolean): List<NotificationJoinedRow> {
            val where = mutableListOf<String>()
            val args = mutableListOf<Any>()
            if (directIndex) {
                where += "r.channel = ?"
                args += cleanChannel
            } else {
                where += "COALESCE(NULLIF(TRIM(r.channel),''), 'Unknown') = ?"
                args += cleanChannel
            }
            if (canonCat.isNotBlank()) {
                val aliases = categoryAliasesFor(canonCat)
                where += "LOWER(COALESCE(r.category,'')) IN (${aliases.joinToString(",") { "?" }})"
                args.addAll(aliases)
            }
            if (q.isNotEmpty()) {
                where += "(LOWER(COALESCE(r.message,'')) LIKE ? OR LOWER(COALESCE(s.symbol,'')) LIKE ?)"
                val pat = "%${q.lowercase(Locale.US)}%"
                args += pat
                args += pat
            }
            if (dateBounds != null) {
                where += "COALESCE(r.notification_time, r.received_at) >= ? AND COALESCE(r.notification_time, r.received_at) < ?"
                args += dateBounds.first.toString()
                args += dateBounds.second.toString()
            }
            val msgSql = "SELECT r.*, s.id AS signal_id, s.symbol, s.direction, s.entry_price, s.additional_entries, " +
                "s.stop_loss, s.targets, s.option_type, s.strike_price, s.expiry_date, s.entry_mode, " +
                "s.parsing_status, s.manual_review_status, s.parsing_confidence, s.parsing_explanation, s.verification_status " +
                "FROM raw_notifications r LEFT JOIN signals s ON s.raw_notification_id = r.id " +
                "WHERE ${where.joinToString(" AND ")} " +
                "ORDER BY COALESCE(r.notification_time, r.received_at) DESC, r.id DESC LIMIT ?"
            args += (clampedLimit + 1)
            return core.queryNotificationsJoined(SimpleSQLiteQuery(msgSql, args.toTypedArray()))
        }

        var usedDirect = useDirectIndex
        var fetchedDesc = queryRows(useDirectIndex)
        if (useDirectIndex && fetchedDesc.isEmpty() && q.isEmpty() && dateBounds == null) {
            // Fallback only if legacy rows have leading/trailing whitespace in r.channel
            usedDirect = false
            fetchedDesc = queryRows(false)
        }

        val hasMore = fetchedDesc.size > clampedLimit
        val trimmedChrono = fetchedDesc.take(clampedLimit).reversed()

        // Reuse exact channel counts from inboxChannelsCache when available so we avoid a second SQL scan
        val todayDate = LocalDate.now().toString()
        val cachedChannelSummary = if (q.isEmpty() && dateBounds == null) {
            inboxChannelsCache["|$todayDate"]
                ?.takeIf { it.version == ver }
                ?.value
                ?.firstOrNull { ch ->
                    ch.channel == cleanChannel && (canonCat.isBlank() || ch.category.equals(canonCat, ignoreCase = true))
                }
        } else null

        val totalCount: Int
        val parsedCount: Int
        val needsReviewCount: Int
        if (cachedChannelSummary != null) {
            totalCount = cachedChannelSummary.totalMessages
            parsedCount = cachedChannelSummary.parsedCount
            needsReviewCount = cachedChannelSummary.needsReviewCount
        } else if (!hasMore && q.isEmpty() && dateBounds == null) {
            // All messages for this channel are already in trimmedChrono — count in memory in 0ms
            totalCount = trimmedChrono.size
            parsedCount = trimmedChrono.count { it.parsingStatus == "parsed" || it.parsingStatus == "manually_corrected" }
            needsReviewCount = trimmedChrono.count { it.parsingStatus == "needs_review" || it.manualReviewStatus == "required" }
        } else {
            val baseWhere = mutableListOf<String>()
            val baseArgs = mutableListOf<Any>()
            if (usedDirect) {
                baseWhere += "r.channel = ?"
                baseArgs += cleanChannel
            } else {
                baseWhere += "COALESCE(NULLIF(TRIM(r.channel),''), 'Unknown') = ?"
                baseArgs += cleanChannel
            }
            if (canonCat.isNotBlank()) {
                val aliases = categoryAliasesFor(canonCat)
                baseWhere += "LOWER(COALESCE(r.category,'')) IN (${aliases.joinToString(",") { "?" }})"
                baseArgs.addAll(aliases)
            }
            if (dateBounds != null) {
                baseWhere += "COALESCE(r.notification_time, r.received_at) >= ? AND COALESCE(r.notification_time, r.received_at) < ?"
                baseArgs += dateBounds.first.toString()
                baseArgs += dateBounds.second.toString()
            }
            val countsRow = core.queryInboxMessageCounts(
                SimpleSQLiteQuery(
                    "SELECT COUNT(*) AS total_count, " +
                        "COALESCE(SUM(CASE WHEN s.parsing_status IN ('parsed','manually_corrected') THEN 1 ELSE 0 END), 0) AS parsed_count, " +
                        "COALESCE(SUM(CASE WHEN s.parsing_status = 'needs_review' OR s.manual_review_status = 'required' THEN 1 ELSE 0 END), 0) AS needs_review_count " +
                        "FROM raw_notifications r LEFT JOIN signals s ON s.raw_notification_id = r.id WHERE ${baseWhere.joinToString(" AND ")}",
                    baseArgs.toTypedArray()
                )
            )
            totalCount = countsRow?.totalCount ?: trimmedChrono.size
            parsedCount = countsRow?.parsedCount ?: 0
            needsReviewCount = countsRow?.needsReviewCount ?: 0
        }

        val result = InboxChannelHistory(
            channel = cleanChannel,
            category = canonCat.ifBlank { trimmedChrono.lastOrNull()?.category?.let { canonicalCategory(it) }.orEmpty() },
            totalCount = totalCount,
            parsedCount = parsedCount,
            needsReviewCount = needsReviewCount,
            hasMore = hasMore,
            messages = trimmedChrono
        )
        if (inboxMessagesCache.size >= 40) inboxMessagesCache.clear()
        inboxMessagesCache[msgCacheKey] = CachedEntry(ver, System.currentTimeMillis(), result)
        return result
    }

    suspend fun getInboxChannelStats(
        channel: String,
        category: String = "",
        days: Int = 90
    ): InboxChannelStats {
        val core = db.coreDao()
        val cleanChannel = channel.trim().ifEmpty { "Unknown" }
        val canonCat = if (category.isNotBlank()) canonicalCategory(category) else ""
        val clampedDays = days.coerceIn(7, 365)
        val ver = eventBus.mutationVersion
        val todayIst = SignalLifecyclePolicy.todayIst()
        val cacheKey = "$cleanChannel|$canonCat|$clampedDays|$todayIst"
        inboxChannelStatsCache[cacheKey]?.let { cached ->
            if (cached.version == ver) return cached.value
        }

        suspend fun queryStats(directIndex: Boolean): List<InboxStatsRawRow> {
            val where = mutableListOf<String>()
            val args = mutableListOf<Any>()
            if (directIndex) {
                where += "r.channel = ?"
                args += cleanChannel
            } else {
                where += "COALESCE(NULLIF(TRIM(r.channel),''), 'Unknown') = ?"
                args += cleanChannel
            }
            if (canonCat.isNotBlank()) {
                val aliases = categoryAliasesFor(canonCat)
                where += "LOWER(COALESCE(r.category,'')) IN (${aliases.joinToString(",") { "?" }})"
                args.addAll(aliases)
            }
            val sql = "SELECT r.notification_time, r.received_at, r.is_duplicate, r.duplicate_reason, " +
                "s.parsing_status, s.manual_review_status, s.verification_status, s.final_result, " +
                "tr.entry_hit_at, COALESCE(tr.max_tp_hit, 0) AS max_tp_hit, " +
                "COALESCE(tr.closed_by_sl_after_tp, 0) AS closed_by_sl_after_tp, " +
                "COALESCE(tr.tp1_pnl_amount, 0.0) AS tp1_pnl_amount, " +
                "COALESCE(tr.sl_pnl_amount, 0.0) AS sl_pnl_amount, " +
                "COALESCE(tr.pnl_amount, 0.0) AS pnl_amount, " +
                "tr.pnl_currency " +
                "FROM raw_notifications r " +
                "LEFT JOIN signals s ON s.raw_notification_id = r.id " +
                "LEFT JOIN trade_results tr ON tr.signal_id = s.id " +
                "WHERE ${where.joinToString(" AND ")}"
            return core.queryInboxStatsRows(SimpleSQLiteQuery(sql, args.toTypedArray()))
        }

        var rows = queryStats(cleanChannel != "Unknown")
        if (rows.isEmpty() && cleanChannel != "Unknown") {
            rows = queryStats(false)
        }
        val computed = InboxStatsAggregator.computeChannelStats(
            channel = cleanChannel,
            category = canonCat,
            rows = rows,
            days = clampedDays,
            todayIst = todayIst
        )
        if (inboxChannelStatsCache.size >= 32) inboxChannelStatsCache.clear()
        inboxChannelStatsCache[cacheKey] = CachedEntry(ver, System.currentTimeMillis(), computed)
        return computed
    }

    suspend fun saveIntegration(
        provider: String,
        configJson: String,
        secrets: Map<String, String>,
        removeSecretKeys: Collection<String> = emptyList()
    ) {
        if (provider !in SUPPORTED_PROVIDERS) throw IllegalArgumentException("Unsupported provider")
        val now = TimeUtils.utcNowIso()
        val effectiveSecrets = secrets.toMutableMap()
        if (provider == "fyers") {
            if (!effectiveSecrets["access_token"].isNullOrBlank() && effectiveSecrets["access_token_generated_at"].isNullOrBlank()) {
                effectiveSecrets["access_token_generated_at"] = now
            }
            if (!effectiveSecrets["backup_access_token"].isNullOrBlank() && effectiveSecrets["backup_access_token_generated_at"].isNullOrBlank()) {
                effectiveSecrets["backup_access_token_generated_at"] = now
            }
        }
        if (removeSecretKeys.isNotEmpty()) {
            secretStore.removeProviderSecretKeys(provider, removeSecretKeys)
        }
        if (effectiveSecrets.isNotEmpty()) {
            secretStore.putProviderSecrets(provider, effectiveSecrets)
        }
        // Reset failover cooldowns immediately whenever credentials are updated
        verificationService.failover.resetProvider(provider)
        db.coreDao().upsertIntegration(provider, configJson, "configured", now)
        db.coreDao().insertSystemLog(SystemLogEntity(createdAt = now, severity = "INFO", source = "integrations", message = "Updated $provider configuration"))
        apiHealthCache = null
        eventBus.bumpApiHealthVersion()
        eventBus.emit(AppEvent("server.status", null, "integration_updated", provider, now))
    }

    suspend fun clearBackupCredentials(provider: String) {
        val keysToRemove = when (provider) {
            "twelve_data" -> ProviderFailoverManager.TWELVE_DATA_BACKUP_KEYS
            "angel_one" -> ProviderFailoverManager.ANGEL_ONE_BACKUP_KEYS
            "fyers" -> ProviderFailoverManager.FYERS_BACKUP_KEYS
            else -> throw IllegalArgumentException("Backup credentials not supported for $provider")
        }
        val now = TimeUtils.utcNowIso()
        secretStore.removeProviderSecretKeys(provider, keysToRemove)
        verificationService.failover.resetProvider(provider)
        db.coreDao().insertSystemLog(SystemLogEntity(createdAt = now, severity = "INFO", source = "integrations", message = "Cleared $provider backup API credentials"))
        apiHealthCache = null
        eventBus.bumpApiHealthVersion()
        eventBus.emit(AppEvent("server.status", null, "integration_updated", provider, now))
    }

    suspend fun deleteIntegration(provider: String) {
        val now = TimeUtils.utcNowIso()
        secretStore.deleteProviderSecrets(provider)
        verificationService.failover.resetProvider(provider)
        db.coreDao().deleteIntegration(provider)
        db.coreDao().insertSystemLog(SystemLogEntity(createdAt = now, severity = "INFO", source = "integrations", message = "Deleted $provider credentials"))
        apiHealthCache = null
        eventBus.bumpApiHealthVersion()
        eventBus.emit(AppEvent("server.status", null, "integration_deleted", provider, now))
    }

    suspend fun testBinance(): Pair<Int, String> {
        val end = Instant.now()
        val start = TimeUtils.truncateToMinute(end)
        val integration = db.coreDao().getIntegration("binance")
        val cfg = integration?.let { jsonToMap(it.configJson) } ?: emptyMap()
        return try {
            val candles = providers.fetchBinanceCandles("BTCUSDT", "1m", start, end, cfg)
            verificationService.recordApiCall("binance", "/fapi/v1/klines", "success", 200, "ok", 0.0, candles.size)
            candles.size to "Public USD-M Futures endpoint responded."
        } catch (e: ProviderError) {
            verificationService.recordApiCall("binance", "/fapi/v1/klines", "error", e.httpCode, e.category, 0.0, 0, e.message)
            throw e
        } catch (e: Exception) {
            val cat = ProviderErrorClassifier.classify(null, e.message)
            verificationService.recordApiCall("binance", "/fapi/v1/klines", "error", null, cat, 0.0, 0, e.message)
            throw e
        }
    }

    suspend fun testTwelveData(slot: String = ProviderFailoverManager.SLOT_PRIMARY): Triple<Int, Double, String> {
        val normSlot = if (slot.equals(ProviderFailoverManager.SLOT_BACKUP, ignoreCase = true)) {
            ProviderFailoverManager.SLOT_BACKUP
        } else {
            ProviderFailoverManager.SLOT_PRIMARY
        }
        val integration = db.coreDao().getIntegration("twelve_data")
        val cfg = (integration?.let { jsonToMap(it.configJson) } ?: emptyMap()).toMutableMap().apply {
            put("outputsize", 2)
        }
        val secrets = secretStore.getProviderSecrets("twelve_data")
        val apiKey = if (normSlot == ProviderFailoverManager.SLOT_BACKUP) {
            secrets["backup_api_key"].orEmpty()
        } else {
            secrets["api_key"].orEmpty()
        }
        if (apiKey.isBlank()) {
            val label = if (normSlot == ProviderFailoverManager.SLOT_BACKUP) "Backup" else "Primary"
            throw ProviderError("Twelve Data $label API key is not configured.", null, "auth_error")
        }
        return try {
            val (candles, credits) = providers.fetchTwelveDataCandles("EUR/USD", "1min", null, null, cfg, apiKey)
            verificationService.failover.recordSlotSuccess("twelve_data", normSlot)
            val now = TimeUtils.utcNowIso()
            db.coreDao().updateIntegrationStatus("twelve_data", "connected", now)
            verificationService.recordApiCall("twelve_data", "/time_series", "success", 200, "ok", credits, candles.size, null, "EUR/USD [$normSlot]")
            Triple(candles.size, credits, normSlot)
        } catch (e: ProviderError) {
            verificationService.failover.recordSlotFailure("twelve_data", normSlot, e.category, e.httpCode, e.message)
            verificationService.recordApiCall("twelve_data", "/time_series", "error", e.httpCode, e.category, 0.0, 0, "[$normSlot] ${e.message}", "EUR/USD [$normSlot]")
            throw e
        } catch (e: Exception) {
            val cat = ProviderErrorClassifier.classify(null, e.message)
            verificationService.failover.recordSlotFailure("twelve_data", normSlot, cat, null, e.message)
            verificationService.recordApiCall("twelve_data", "/time_series", "error", null, cat, 0.0, 0, "[$normSlot] ${e.message}", "EUR/USD [$normSlot]")
            throw e
        }
    }

    suspend fun testAngelOne(slot: String = ProviderFailoverManager.SLOT_PRIMARY): String {
        val normSlot = if (slot.equals(ProviderFailoverManager.SLOT_BACKUP, ignoreCase = true)) {
            ProviderFailoverManager.SLOT_BACKUP
        } else {
            ProviderFailoverManager.SLOT_PRIMARY
        }
        val rawSecrets = secretStore.getProviderSecrets("angel_one")
        val accountSecrets = if (normSlot == ProviderFailoverManager.SLOT_BACKUP) {
            mapOf(
                "api_key" to rawSecrets["backup_api_key"].orEmpty(),
                "client_id" to rawSecrets["backup_client_id"].orEmpty(),
                "password" to rawSecrets["backup_password"].orEmpty(),
                "totp_secret" to rawSecrets["backup_totp_secret"].orEmpty()
            )
        } else {
            mapOf(
                "api_key" to rawSecrets["api_key"].orEmpty(),
                "client_id" to rawSecrets["client_id"].orEmpty(),
                "password" to rawSecrets["password"].orEmpty(),
                "totp_secret" to rawSecrets["totp_secret"].orEmpty()
            )
        }
        return try {
            verificationService.rateLimiter.acquire(
                ProviderRateLimiter.angelSlotBucket(normSlot),
                ProviderRateLimiter.ANGEL_HISTORICAL_SPACING_MS
            )
            verificationService.failover.recordAngelRequest(normSlot)
            val (_, authAt) = providers.authenticateAngelOne(accountSecrets, forceRefresh = true)
            verificationService.failover.recordSlotSuccess("angel_one", normSlot)
            val now = TimeUtils.utcNowIso()
            db.coreDao().updateIntegrationStatus("angel_one", "connected", now)
            db.coreDao().insertSystemLog(SystemLogEntity(createdAt = now, severity = "INFO", source = "angel_one", message = "Authentication succeeded ($normSlot account)."))
            verificationService.recordApiCall("angel_one", "/loginByPassword", "success", 200, "ok", 1.0, 0, null, "auth [$normSlot]")
            authAt
        } catch (e: ProviderError) {
            verificationService.failover.recordSlotFailure("angel_one", normSlot, e.category, e.httpCode, e.message)
            verificationService.recordApiCall("angel_one", "/loginByPassword", "error", e.httpCode, e.category, 0.0, 0, "[$normSlot] ${e.message}", "auth [$normSlot]")
            throw e
        } catch (e: Exception) {
            val cat = ProviderErrorClassifier.classify(null, e.message)
            verificationService.failover.recordSlotFailure("angel_one", normSlot, cat, null, e.message)
            verificationService.recordApiCall("angel_one", "/loginByPassword", "error", null, cat, 0.0, 0, "[$normSlot] ${e.message}", "auth [$normSlot]")
            throw e
        }
    }

    suspend fun refreshAngelInstrumentMaster(): Int {
        val arr = try {
            val res = providers.downloadAngelScripMaster()
            verificationService.recordApiCall("angel_one", "/OpenAPIScripMaster.json", "success", 200, "ok", 0.0, res.length())
            res
        } catch (e: ProviderError) {
            verificationService.recordApiCall("angel_one", "/OpenAPIScripMaster.json", "error", e.httpCode, e.category, 0.0, 0, e.message)
            throw e
        } catch (e: Exception) {
            val cat = ProviderErrorClassifier.classify(null, e.message)
            verificationService.recordApiCall("angel_one", "/OpenAPIScripMaster.json", "error", null, cat, 0.0, 0, e.message)
            throw e
        }
        val now = TimeUtils.utcNowIso()
        val market = db.marketDao()
        var count = 0
        val lotCache = mutableMapOf<String, InstrumentLotSizeEntity>()
        db.withTransaction {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val token = obj.optString("token", "").trim()
                if (token.isEmpty()) continue
                val tSym = obj.optString("symbol", "")
                val exch = obj.optString("exch_seg", "")
                val instType = obj.optString("instrumenttype", null)
                val lotSz = obj.optString("lotsize", "0").toDoubleOrNull() ?: 0.0
                market.upsertInstrument(
                    symbol = tSym.ifBlank { null },
                    tradingSymbol = tSym,
                    token = token,
                    exchange = exch,
                    instType = instType,
                    expiry = obj.optString("expiry", null),
                    strike = obj.optString("strike", "0").toDoubleOrNull() ?: 0.0,
                    lotSize = lotSz,
                    tickSize = obj.optString("tick_size", "0").toDoubleOrNull() ?: 0.0,
                    rawJson = obj.toString(),
                    updatedAt = now
                )
                if (lotSz > 0.0 && exch.uppercase(Locale.US) in setOf("NFO", "BFO", "MCX")) {
                    val nameRoot = obj.optString("name", "").trim().uppercase(Locale.US)
                        .ifEmpty { FyersSymbolMapper.extractRootFromTradingSymbol(tSym) }
                    if (nameRoot.isNotBlank()) {
                        val normRoot = FyersSymbolMapper.normalizeUnderlying(nameRoot)
                        lotCache[normRoot] = InstrumentLotSizeEntity(
                            underlying = normRoot,
                            exchangeSegment = exch.uppercase(Locale.US),
                            lotSize = lotSz,
                            source = "angel_one_master",
                            updatedAt = now
                        )
                    }
                }
                count++
            }
            if (lotCache.isNotEmpty()) {
                market.upsertInstrumentLotSizes(lotCache.values.toList())
            }
            db.coreDao().upsertSetting(ApplicationSettingEntity("angel_master_auto_refreshed_at", now, now))
            db.coreDao().insertSystemLog(SystemLogEntity(createdAt = now, severity = "INFO", source = "angel_one", message = "Instrument master refreshed: $count records."))
        }
        eventBus.emit(AppEvent("market.cache.changed", null, "angel_master_refreshed", "count=$count", now))
        return count
    }

    suspend fun fetchManualBinanceCandles(symbol: String, timeframe: String, startIso: String, endIso: String): Pair<Int, Int> {
        val cleanSym = OkHttpMarketDataProviders.normalizeBinanceSymbol(symbol)
        if (cleanSym.isBlank()) throw IllegalArgumentException("Symbol is required for Binance fetch.")
        val start = TimeUtils.parseUtcInstant(startIso) ?: throw IllegalArgumentException("Invalid start time")
        val end = TimeUtils.parseUtcInstant(endIso) ?: throw IllegalArgumentException("Invalid end time")
        if (!end.isAfter(start)) throw IllegalArgumentException("End time must be later than start time.")
        val integration = db.coreDao().getIntegration("binance")
        val cfg = integration?.let { jsonToMap(it.configJson) } ?: emptyMap()
        return try {
            val candles = providers.fetchBinanceCandles(cleanSym, timeframe, start, end, cfg)
            val stored = verificationService.storeCandles(candles)
            verificationService.recordApiCall("binance", "/fapi/v1/klines", "success", 200, "ok", 0.0, candles.size)
            candles.size to stored
        } catch (e: ProviderError) {
            verificationService.recordApiCall("binance", "/fapi/v1/klines", "error", e.httpCode, e.category, 0.0, 0, e.message)
            throw e
        } catch (e: Exception) {
            val cat = ProviderErrorClassifier.classify(null, e.message)
            verificationService.recordApiCall("binance", "/fapi/v1/klines", "error", null, cat, 0.0, 0, e.message)
            throw e
        }
    }

    suspend fun fetchManualTwelveDataCandles(symbol: String, interval: String, startIso: String?, endIso: String?): Triple<Int, Int, Double> {
        val trimmed = symbol.trim()
        if (trimmed.isBlank()) throw IllegalArgumentException("Symbol is required for Twelve Data fetch.")
        val cacheSym = VerificationService.normalizeCacheSymbol("twelve_data", trimmed)
        val tdSym = OkHttpMarketDataProviders.normalizeTwelveDataSymbol(trimmed)
        val integration = db.coreDao().getIntegration("twelve_data")
        val cfg = integration?.let { jsonToMap(it.configJson) } ?: emptyMap()
        val start = startIso?.takeIf { it.isNotBlank() }?.let { TimeUtils.parseUtcInstant(it) }
        val end = endIso?.takeIf { it.isNotBlank() }?.let { TimeUtils.parseUtcInstant(it) }
        if (start != null && end != null && end.isAfter(start) && interval == "1min") {
            val fetched = verificationService.fetchTwelveDataRangeWithFuturesFallback(cacheSym, start, end, cfg)
            val stored = verificationService.storeCandles(fetched)
            return Triple(fetched.size, stored, 0.0)
        }
        val (batch, credits, _) = verificationService.fetchTwelveDataWithFailover(tdSym, interval, start, end, cfg)
        val normalizedBatch = batch.map { it.copy(symbol = cacheSym) }
        val stored = verificationService.storeCandles(normalizedBatch)
        return Triple(normalizedBatch.size, stored, credits)
    }

    suspend fun fetchManualAngelCandles(exchange: String, token: String, rawInterval: String, startIso: String, endIso: String): Pair<Int, Int> {
        val start = TimeUtils.parseUtcInstant(startIso) ?: throw IllegalArgumentException("Invalid start time")
        val end = TimeUtils.parseUtcInstant(endIso) ?: throw IllegalArgumentException("Invalid end time")
        if (!end.isAfter(start)) throw IllegalArgumentException("End time must be later than start time.")
        val exch = exchange.trim().uppercase(Locale.US)
        val tok = token.trim()
        if (exch.isEmpty() || tok.isEmpty()) throw IllegalArgumentException("Select a valid exchange and contract token first.")
        val interval = ANGEL_INTERVAL_MAP[rawInterval.trim()] ?: rawInterval.trim()
        val collected = mutableListOf<Candle>()
        if (interval == "ONE_MINUTE") {
            val windows = VerificationService.sliceTimeWindow(
                start,
                end,
                Duration.ofDays(VerificationService.ANGEL_ONE_1M_CHUNK_DAYS)
            )
            for ((idx, w) in windows.withIndex()) {
                val (batch, _) = verificationService.fetchAngelCandlesWithFailover(
                    exchange = exch,
                    token = tok,
                    interval = interval,
                    fromStr = angelDateFmt.format(w.first),
                    toStr = angelDateFmt.format(w.second),
                    requestKey = "$exch:$tok"
                )
                collected += batch
                if (idx + 1 < windows.size) delay(120)
            }
        } else {
            val (batch, _) = verificationService.fetchAngelCandlesWithFailover(
                exchange = exch,
                token = tok,
                interval = interval,
                fromStr = angelDateFmt.format(start),
                toStr = angelDateFmt.format(end),
                requestKey = "$exch:$tok"
            )
            collected += batch
        }
        val stored = verificationService.storeCandles(collected)
        return collected.size to stored
    }

    suspend fun generateFyersToken(slot: String = ProviderFailoverManager.SLOT_PRIMARY): Pair<String, String> {
        val normSlot = if (slot.equals(ProviderFailoverManager.SLOT_BACKUP, ignoreCase = true)) {
            ProviderFailoverManager.SLOT_BACKUP
        } else {
            ProviderFailoverManager.SLOT_PRIMARY
        }
        val integration = db.coreDao().getIntegration("fyers")
        val cfg = integration?.let { jsonToMap(it.configJson) } ?: emptyMap()
        val secrets = secretStore.getProviderSecrets("fyers")
        val acc = verificationService.failover.fyersAccounts(secrets).firstOrNull { it.slot == normSlot }
        if (acc == null || !acc.hasAutoLoginConfig) {
            val label = if (normSlot == ProviderFailoverManager.SLOT_BACKUP) "Backup" else "Primary"
            throw ProviderError(
                "FYERS $label auto-login requires App ID, Secret ID, TOTP Secret, PIN, User ID, and Redirect URL.",
                null,
                "auth_error"
            )
        }
        val (_, generatedAt) = verificationService.ensureFyersAccessToken(acc, cfg, forceRefresh = true)
        val now = TimeUtils.utcNowIso()
        if (integration == null) {
            db.coreDao().upsertIntegration("fyers", JSONObject(cfg).toString(), "connected", now)
        } else {
            db.coreDao().updateIntegrationStatus("fyers", "connected", now)
        }
        db.coreDao().insertSystemLog(
            SystemLogEntity(createdAt = now, severity = "INFO", source = "fyers", message = "FYERS ($normSlot) daily access token generated.")
        )
        eventBus.emit(AppEvent("server.status", null, "integration_updated", "fyers", now))
        return normSlot to generatedAt
    }

    suspend fun getFyersLoginUrl(slot: String = ProviderFailoverManager.SLOT_PRIMARY): Pair<String, String> {
        val normSlot = if (slot.equals(ProviderFailoverManager.SLOT_BACKUP, ignoreCase = true)) {
            ProviderFailoverManager.SLOT_BACKUP
        } else {
            ProviderFailoverManager.SLOT_PRIMARY
        }
        val integration = db.coreDao().getIntegration("fyers")
        val cfg = integration?.let { jsonToMap(it.configJson) } ?: emptyMap()
        val baseUrl = (cfg["base_url"] as? String)?.ifBlank { null } ?: "https://api-t1.fyers.in"
        val secrets = secretStore.getProviderSecrets("fyers")
        val appId = if (normSlot == ProviderFailoverManager.SLOT_BACKUP) secrets["backup_app_id"].orEmpty() else secrets["app_id"].orEmpty()
        val redirectUri = if (normSlot == ProviderFailoverManager.SLOT_BACKUP) secrets["backup_redirect_uri"].orEmpty() else secrets["redirect_uri"].orEmpty()
        val loginUrl = OkHttpMarketDataProviders.buildFyersAuthUrl(
            appId = appId,
            redirectUri = redirectUri,
            baseUrl = baseUrl
        )
        return loginUrl to redirectUri.trim()
    }

    suspend fun exchangeFyersAuthCode(
        authCodeOrRedirectUrl: String,
        slot: String = ProviderFailoverManager.SLOT_PRIMARY
    ): Pair<String, String> {
        val normSlot = if (slot.equals(ProviderFailoverManager.SLOT_BACKUP, ignoreCase = true)) {
            ProviderFailoverManager.SLOT_BACKUP
        } else {
            ProviderFailoverManager.SLOT_PRIMARY
        }
        val integration = db.coreDao().getIntegration("fyers")
        val cfg = integration?.let { jsonToMap(it.configJson) } ?: emptyMap()
        val (_, generatedAt) = verificationService.exchangeAndStoreFyersAuthCode(
            slot = normSlot,
            authCodeOrRedirectUrl = authCodeOrRedirectUrl,
            configMap = cfg
        )
        val now = TimeUtils.utcNowIso()
        if (integration == null) {
            db.coreDao().upsertIntegration("fyers", JSONObject(cfg).toString(), "connected", now)
        } else {
            db.coreDao().updateIntegrationStatus("fyers", "connected", now)
        }
        db.coreDao().insertSystemLog(
            SystemLogEntity(createdAt = now, severity = "INFO", source = "fyers", message = "FYERS ($normSlot) daily access token generated via OAuth auth_code exchange.")
        )
        eventBus.emit(AppEvent("server.status", null, "integration_updated", "fyers", now))
        return normSlot to generatedAt
    }

    suspend fun testFyers(slot: String = ProviderFailoverManager.SLOT_PRIMARY): Triple<Int, String, String> {
        val normSlot = if (slot.equals(ProviderFailoverManager.SLOT_BACKUP, ignoreCase = true)) {
            ProviderFailoverManager.SLOT_BACKUP
        } else {
            ProviderFailoverManager.SLOT_PRIMARY
        }
        val integration = db.coreDao().getIntegration("fyers")
        val cfg = integration?.let { jsonToMap(it.configJson) } ?: emptyMap()
        val secrets = secretStore.getProviderSecrets("fyers")
        val acc = verificationService.failover.fyersAccounts(secrets).firstOrNull { it.slot == normSlot }
        if (acc == null || !acc.isUsable) {
            val label = if (normSlot == ProviderFailoverManager.SLOT_BACKUP) "Backup" else "Primary"
            throw ProviderError("FYERS $label App ID and Access Token (or auto-login credentials) are required.", null, "auth_error")
        }
        val end = Instant.now()
        val start = end.minus(Duration.ofDays(5))
        return try {
            var token = verificationService.ensureFyersAccessToken(acc, cfg, forceRefresh = false).first
            verificationService.rateLimiter.acquire(
                ProviderRateLimiter.fyersSlotBucket(normSlot),
                ProviderRateLimiter.FYERS_HISTORICAL_SPACING_MS
            )
            verificationService.failover.checkAndRecordFyersRequest(normSlot)?.let { throw it }
            val candles = try {
                providers.fetchFyersCandles("NSE:NIFTY50-INDEX", "1D", start, end, cfg, acc.appId, token)
            } catch (e: ProviderError) {
                if (e.category == "auth_error" && acc.hasAutoLoginConfig) {
                    token = verificationService.ensureFyersAccessToken(acc, cfg, forceRefresh = true).first
                    verificationService.rateLimiter.acquire(
                        ProviderRateLimiter.fyersSlotBucket(normSlot),
                        ProviderRateLimiter.FYERS_HISTORICAL_SPACING_MS
                    )
                    verificationService.failover.checkAndRecordFyersRequest(normSlot)?.let { throw it }
                    providers.fetchFyersCandles("NSE:NIFTY50-INDEX", "1D", start, end, cfg, acc.appId, token)
                } else {
                    throw e
                }
            }
            verificationService.failover.recordSlotSuccess("fyers", normSlot)
            val now = TimeUtils.utcNowIso()
            db.coreDao().updateIntegrationStatus("fyers", "connected", now)
            db.coreDao().insertSystemLog(SystemLogEntity(createdAt = now, severity = "INFO", source = "fyers", message = "FYERS ($normSlot) test succeeded (${candles.size} candles)."))
            verificationService.recordApiCall("fyers", "/data/history", "success", 200, "ok", 1.0, candles.size, null, "NSE:NIFTY50-INDEX [$normSlot]")
            Triple(candles.size, now, normSlot)
        } catch (e: ProviderError) {
            verificationService.failover.recordSlotFailure("fyers", normSlot, e.category, e.httpCode, e.message)
            verificationService.recordApiCall("fyers", "/data/history", "error", e.httpCode, e.category, 0.0, 0, "[$normSlot] ${e.message}", "NSE:NIFTY50-INDEX [$normSlot]")
            throw e
        } catch (e: Exception) {
            val cat = ProviderErrorClassifier.classify(null, e.message)
            verificationService.failover.recordSlotFailure("fyers", normSlot, cat, null, e.message)
            verificationService.recordApiCall("fyers", "/data/history", "error", null, cat, 0.0, 0, "[$normSlot] ${e.message}", "NSE:NIFTY50-INDEX [$normSlot]")
            throw e
        }
    }

    suspend fun fetchManualFyersCandles(
        symbol: String,
        rawInterval: String,
        startIso: String,
        endIso: String
    ): Pair<Int, Int> {
        val start = TimeUtils.parseUtcInstant(startIso) ?: throw IllegalArgumentException("Invalid start time")
        val end = TimeUtils.parseUtcInstant(endIso) ?: throw IllegalArgumentException("Invalid end time")
        if (!end.isAfter(start)) throw IllegalArgumentException("End time must be later than start time.")
        val rawSym = symbol.trim().uppercase(Locale.US)
        if (rawSym.isEmpty()) throw IllegalArgumentException("Enter a valid FYERS symbol (e.g. NSE:NIFTY50-INDEX).")
        val fyersSym = if (":" in rawSym) rawSym else FyersSymbolMapper.toFyersSpotSymbol(rawSym)
        val resolution = OkHttpMarketDataProviders.FYERS_INTERVAL_MAP[rawInterval.trim()] ?: rawInterval.trim()
        val integration = db.coreDao().getIntegration("fyers")
        val cfg = integration?.let { jsonToMap(it.configJson) } ?: emptyMap()

        val maxDays = if (resolution in OkHttpMarketDataProviders.FYERS_DAILY_INTERVALS) {
            OkHttpMarketDataProviders.FYERS_DAILY_CHUNK_DAYS
        } else {
            VerificationService.FYERS_1M_CHUNK_DAYS
        }
        val windows = VerificationService.sliceTimeWindow(start, end, Duration.ofDays(maxDays))
        val collected = mutableListOf<Candle>()
        for (w in windows) {
            val (batch, _) = verificationService.fetchFyersCandlesWithFailover(
                fyersSymbol = fyersSym,
                resolution = resolution,
                start = w.first,
                end = w.second,
                configMap = cfg,
                requestKey = fyersSym
            )
            collected += batch
        }
        val stored = verificationService.storeCandles(collected)
        return collected.size to stored
    }

    suspend fun refreshFyersSymbolMaster(
        segments: List<String> = listOf("NSE_FO", "NSE_CM", "BSE_FO", "MCX_COM")
    ): Int {
        val market = db.marketDao()
        val now = TimeUtils.utcNowIso()
        var total = 0
        for (seg in segments) {
            val csv = try {
                val body = providers.downloadFyersSymbolMaster(seg)
                verificationService.recordApiCall("fyers", "/sym_details/$seg.csv", "success", 200, "ok", 0.0, 0)
                body
            } catch (e: ProviderError) {
                verificationService.recordApiCall("fyers", "/sym_details/$seg.csv", "error", e.httpCode, e.category, 0.0, 0, e.message)
                throw e
            }
            val parsed = FyersSymbolMapper.parseSymbolMasterCsv(csv, seg)
            if (parsed.isNotEmpty()) {
                val lotCache = mutableMapOf<String, InstrumentLotSizeEntity>()
                db.withTransaction {
                    for (r in parsed) {
                        market.upsertInstrument(
                            symbol = r.underlying,
                            tradingSymbol = r.symTicker,
                            token = r.symTicker,
                            exchange = r.exchangeSegment,
                            instType = r.instrumentType,
                            expiry = r.expiry,
                            strike = r.strike,
                            lotSize = r.lotSize,
                            tickSize = r.tickSize,
                            rawJson = FyersSymbolMapper.masterRowToRawJson(r),
                            updatedAt = now
                        )
                        if (r.lotSize > 0.0 && r.underlying.isNotBlank() &&
                            r.exchangeSegment in setOf("FYERS_NSE", "FYERS_BSE", "FYERS_MCX") &&
                            !(r.exchangeSegment == "FYERS_MCX" && r.lotSize <= 1.0) &&
                            (r.instrumentType ?: "").uppercase(Locale.US) in setOf("CE", "PE", "OPTIDX", "OPTSTK", "OPTFUT", "FUTIDX", "FUTSTK", "FUTCOM", "XX", "FUT")
                        ) {
                            val normRoot = FyersSymbolMapper.normalizeUnderlying(r.underlying)
                            lotCache[normRoot] = InstrumentLotSizeEntity(
                                underlying = normRoot,
                                exchangeSegment = r.exchangeSegment,
                                lotSize = r.lotSize,
                                source = "fyers_master",
                                updatedAt = now
                            )
                        }
                    }
                    if (lotCache.isNotEmpty()) {
                        market.upsertInstrumentLotSizes(lotCache.values.toList())
                    }
                }
                total += parsed.size
            }
        }
        db.coreDao().upsertSetting(ApplicationSettingEntity("fyers_master_auto_refreshed_at", now, now))
        db.coreDao().insertSystemLog(SystemLogEntity(createdAt = now, severity = "INFO", source = "fyers", message = "FYERS symbol master refreshed: $total contracts."))
        eventBus.emit(AppEvent("market.cache.changed", null, "fyers_master_refreshed", "count=$total", now))
        return total
    }

    fun getFyersUsage(): Map<String, Double> {
        val secrets = secretStore.getProviderSecrets("fyers")
        return verificationService.failover.getFyersUsage(secrets)
    }

    suspend fun getAngelOneUsage(): Map<String, Double> {
        val secrets = secretStore.getProviderSecrets("angel_one")
        val memUsage = verificationService.failover.getAngelOneUsage(secrets)
        val todayIstStart = SignalLifecyclePolicy.istDayBoundsUtc(SignalLifecyclePolicy.todayIst()).first.toString()
        val minuteAgoIso = Instant.now().minusSeconds(60).toString()
        val dbDayUsed = db.marketDao().countProviderCallsSince("angel_one", todayIstStart).toDouble()
        val dbMinUsed = db.marketDao().countProviderCallsSince("angel_one", minuteAgoIso).toDouble()
        val dailyAllow = memUsage["daily_allowance"] ?: 5_000.0
        val minuteAllow = memUsage["minute_allowance"] ?: 120.0
        val effDayUsed = minOf(dailyAllow, maxOf(memUsage["daily_used"] ?: 0.0, dbDayUsed))
        val effMinUsed = minOf(minuteAllow, maxOf(memUsage["minute_used"] ?: 0.0, dbMinUsed))
        return mapOf(
            "daily_allowance" to dailyAllow,
            "daily_used" to effDayUsed,
            "daily_remaining" to maxOf(0.0, dailyAllow - effDayUsed),
            "minute_allowance" to minuteAllow,
            "minute_used" to effMinUsed,
            "minute_remaining" to maxOf(0.0, minuteAllow - effMinUsed),
            "configured_keys" to (memUsage["configured_keys"] ?: 0.0)
        )
    }

    suspend fun getTwelveDataUsage(): Map<String, Double> {
        val now = Instant.now()
        val day = now.toString().take(10)
        val minute = now.toString().take(16)
        val settings = getSettings()
        val secrets = secretStore.getProviderSecrets("twelve_data")
        val keyCount = verificationService.failover.twelveDataAccounts(secrets).size.coerceAtLeast(1)
        val dailyPerKey = settings["twelve_daily_credits"]?.toDoubleOrNull() ?: 800.0
        val perMinPerKey = settings["twelve_minute_credits"]?.toDoubleOrNull() ?: 8.0
        val daily = dailyPerKey * keyCount
        val perMin = perMinPerKey * keyCount
        val used = db.marketDao().sumCreditsForDay("twelve_data", day)
        val minUsed = db.marketDao().sumCreditsForMinute("twelve_data", minute)
        return mapOf(
            "daily_allowance" to daily,
            "daily_used" to used,
            "daily_remaining" to maxOf(0.0, daily - used),
            "minute_allowance" to perMin,
            "minute_used" to minUsed,
            "minute_remaining" to maxOf(0.0, perMin - minUsed),
            "configured_keys" to keyCount.toDouble()
        )
    }

    suspend fun searchAngelInstruments(q: String, exchange: String): List<InstrumentEntity> {
        val where = mutableListOf<String>()
        val args = mutableListOf<Any>()
        if (q.isNotBlank()) {
            where += "(trading_symbol LIKE ? OR symbol LIKE ? OR instrument_token = ?)"
            args += "%${q.trim()}%"
            args += "%${q.trim()}%"
            args += q.trim()
        }
        if (exchange.isNotBlank()) {
            where += "exchange_segment = ?"
            args += exchange.trim().uppercase(Locale.US)
        }
        val sql = "SELECT * FROM instruments" +
            (if (where.isNotEmpty()) " WHERE " + where.joinToString(" AND ") else "") +
            " ORDER BY trading_symbol LIMIT 100"
        return db.marketDao().searchInstrumentsRaw(SimpleSQLiteQuery(sql, args.toTypedArray()))
    }

    suspend fun saveAngelMapping(lookupKey: String, token: String, exchange: String, note: String = "") {
        val valid = db.marketDao().getInstrumentByTokenAndExchange(token, exchange)
            ?: throw IllegalArgumentException("Token is not present in the downloaded Angel One instrument master.")
        db.marketDao().upsertInstrumentMapping(lookupKey, valid.instrumentToken, valid.exchangeSegment, note, TimeUtils.utcNowIso())
    }

    suspend fun deleteMarketCache(provider: String, symbol: String): Int {
        val trimmed = symbol.trim()
        val candidates = linkedSetOf(trimmed)
        if (provider.equals("angel_one", ignoreCase = true)) {
            val parenMatch = Regex("\\(([^()]+)\\)\\s*$").find(trimmed)
            parenMatch?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { candidates += it }
        }
        val normalized = VerificationService.normalizeCacheSymbol(provider, trimmed)
        if (normalized.isNotEmpty()) candidates += normalized

        var deleted = 0
        for (sym in candidates) {
            deleted += db.marketDao().deleteCacheForSymbol(provider, sym)
        }
        val now = TimeUtils.utcNowIso()
        db.coreDao().insertSystemLog(SystemLogEntity(createdAt = now, severity = "WARNING", source = "market_data", message = "Deleted $deleted cached candles for $provider:$trimmed."))
        eventBus.emit(AppEvent("market.cache.changed", null, "deleted", "$provider:$trimmed", now))
        return deleted
    }

    suspend fun getAngelCatalogJson(exchange: String, instType: String, underlying: String, expiry: String, q: String): JSONObject {
        val total = db.marketDao().countInstruments()
        val ex = exchange.ifBlank { "NFO" }.trim().uppercase(Locale.US)
        val it = instType.ifBlank { "FUTIDX" }.trim().uppercase(Locale.US)
        val und = underlying.trim().uppercase(Locale.US)
        val exp = expiry.trim().uppercase(Locale.US)
        val query = q.trim().uppercase(Locale.US)

        if (total == 0 && it == "AMXIDX") {
            val spot = BUILTIN_SPOT_INDICES.filter { it.optString("exchange_segment") == ex }.ifEmpty { BUILTIN_SPOT_INDICES }
            val uList = spot.map { it.optString("underlying") }
            val selU = if (und in uList) und else uList.firstOrNull().orEmpty()
            val contracts = spot.filter { selU.isEmpty() || it.optString("underlying") == selU }
            return JSONObject().apply {
                put("total_instruments", 0)
                put("selected_underlying", selU)
                put("selected_expiry", "")
                put("underlyings", JSONArray(uList))
                put("expiries", JSONArray())
                put("contracts", JSONArray(contracts))
            }
        }
        if (total == 0) {
            return JSONObject().apply {
                put("total_instruments", 0)
                put("underlyings", JSONArray())
                put("expiries", JSONArray())
                put("contracts", JSONArray())
            }
        }

        val fetched = db.marketDao().getInstrumentsForCatalog(ex, it)
        val items = mutableListOf<Pair<InstrumentEntity, String>>()
        val underlyingSet = linkedSetOf<String>()
        for (r in fetched) {
            val name = try {
                JSONObject(r.rawJson ?: "{}").optString("name", "").ifBlank { r.symbol.orEmpty() }.trim().uppercase(Locale.US)
            } catch (_: Exception) {
                r.symbol.orEmpty().trim().uppercase(Locale.US)
            }
            if (name.isEmpty()) continue
            underlyingSet += name
            items += r to name
        }
        val prioRank = CATALOG_PRIORITY.withIndex().associate { it.value to it.index }
        val underlyings = underlyingSet.sortedWith(compareBy({ prioRank[it] ?: 999 }, { it }))
        val activeUnderlying = if (und.isNotEmpty() && und in underlyingSet) und else underlyings.firstOrNull().orEmpty()
        val byUnderlying = items.filter { activeUnderlying.isEmpty() || it.second == activeUnderlying }
        val expirySet = byUnderlying.mapNotNull { it.first.expiry?.trim()?.uppercase(Locale.US)?.takeIf { s -> s.isNotEmpty() } }.toSet()
        val expiries = expirySet.sortedBy { parseCatalogExpiry(it) }
        val activeExpiry = if (exp.isNotEmpty() && exp in expirySet) exp else expiries.firstOrNull().orEmpty()

        val filtered = byUnderlying.filter { (r, _) ->
            (activeExpiry.isEmpty() || (r.expiry ?: "").trim().uppercase(Locale.US) == activeExpiry) &&
                (query.isEmpty() || query in r.tradingSymbol.uppercase(Locale.US) || query == r.instrumentToken)
        }.sortedWith(compareBy({ parseCatalogExpiry(it.first.expiry) }, { it.first.strike ?: 0.0 }, { it.first.tradingSymbol }))

        val contractsArr = JSONArray()
        for ((r, uName) in filtered.take(300)) {
            val rawStrike = r.strike ?: 0.0
            contractsArr.put(
                JSONObject().apply {
                    put("trading_symbol", r.tradingSymbol)
                    put("instrument_token", r.instrumentToken)
                    put("exchange_segment", r.exchangeSegment)
                    put("instrument_type", r.instrumentType.orEmpty())
                    put("expiry", r.expiry.orEmpty())
                    put("strike", if (rawStrike > 0.0) DefaultRulesEngine.roundValue(rawStrike / 100.0, 2) else 0.0)
                    put("lot_size", (r.lotSize ?: 0.0).toInt())
                    put("underlying", uName)
                }
            )
        }
        return JSONObject().apply {
            put("total_instruments", total)
            put("selected_underlying", activeUnderlying)
            put("selected_expiry", activeExpiry)
            put("underlyings", JSONArray(underlyings))
            put("expiries", JSONArray(expiries))
            put("contracts", contractsArr)
        }
    }

    suspend fun getChannelAnalytics(): List<ChannelAnalyticsRow> =
        db.coreDao().getChannelAnalytics(LocalDate.now().toString())

    suspend fun exportCsv(
        kind: String,
        provider: String = "",
        symbol: String = "",
        interval: String = "",
        startIso: String = "",
        endIso: String = ""
    ): Pair<String, String> {
        return when (kind) {
            "raw" -> {
                val rows = db.coreDao().getAllRawNotifications()
                val header = listOf("id", "received_at", "notification_time", "source_app", "package", "channel", "category", "title", "message", "notification_id", "delivery_id", "imported_at", "is_duplicate", "duplicate_of", "duplicate_reason", "duplicate_group_id")
                val lines = rows.map { r ->
                    listOf(r.id, r.receivedAt, r.notificationTime, r.sourceApp, r.packageName, r.channel, r.category, r.title, r.message, r.notificationId, r.deliveryId, r.importedAt, r.isDuplicate, r.duplicateOf, r.duplicateReason, r.duplicateGroupId)
                }
                "raw_notifications.csv" to buildCsv(header, lines)
            }
            "signals" -> {
                val rows = getSignals(notificationFilter = "all")
                val header = listOf("id", "raw_notification_id", "channel", "category", "notification_time", "symbol", "direction", "entry_price", "additional_entries", "stop_loss", "targets", "option_type", "strike_price", "expiry_date", "entry_mode", "parsing_status", "verification_status", "max_tp_hit", "closed_by_sl_after_tp", "pnl_amount", "tp1_pnl", "tp2_pnl", "tp3_pnl", "highest_tp_pnl", "sl_pnl", "pnl_currency", "closest_entry_price", "closest_entry_gap", "closest_entry_pct", "closest_entry_time", "missed_tp_level", "monitoring_phase")
                val lines = rows.map { s ->
                    listOf(s.row.id, s.row.rawNotificationId, s.row.channel, s.row.category, s.row.notificationTime, s.row.symbol, s.row.direction, s.row.entryPrice, s.row.additionalEntries, s.row.stopLoss, s.row.targets, s.row.optionType, s.row.strikePrice, s.row.expiryDate, s.row.entryMode, s.row.parsingStatus, s.row.verificationStatus, s.maxTpHit, s.closedBySlAfterTp, s.pnlAmount, s.tp1PnlAmount, s.tp2PnlAmount, s.tp3PnlAmount, s.highestTpPnlAmount, s.slPnlAmount, s.pnlCurrency, s.row.closestEntryPrice, s.row.closestEntryGap, s.closestEntryPct, s.row.closestEntryTime, s.row.missedTpLevel, s.monitoringPhase)
                }
                "signals.csv" to buildCsv(header, lines)
            }
            "channels" -> {
                val rows = getChannelAnalytics()
                val header = listOf("channel", "total", "today_total", "today_tp", "today_sl", "parsed", "trades_triggered", "targets", "stops", "pending", "pnl_inr", "pnl_usd", "today_pnl_inr", "today_pnl_usd")
                val lines = rows.map { r ->
                    listOf(r.channel, r.total, r.todayTotal, r.todayTp, r.todaySl, r.parsed, r.tradesTriggered, r.targets, r.stops, r.pending, r.pnlInr, r.pnlUsd, r.todayPnlInr, r.todayPnlUsd)
                }
                "channel_report.csv" to buildCsv(header, lines)
            }
            "candles" -> {
                val cleanProvider = provider.trim()
                val cleanSymbol = normalizeCandleExportSymbol(cleanProvider, symbol)
                val cleanInterval = interval.trim()
                val rows = db.marketDao().getCandlesForExport(
                    provider = cleanProvider,
                    symbol = cleanSymbol,
                    interval = cleanInterval,
                    startIso = startIso.trim(),
                    endIso = endIso.trim()
                )
                val header = listOf("provider", "symbol", "trading_symbol", "exchange", "interval", "candle_timestamp", "open", "high", "low", "close", "volume", "retrieved_at")
                val lines = rows.map { c ->
                    listOf(c.provider, c.symbol, c.tradingSymbol.orEmpty(), c.exchange, c.interval, c.candleTimestamp, c.open, c.high, c.low, c.close, c.volume ?: 0.0, c.retrievedAt.orEmpty())
                }
                val filename = buildCandlesExportFilename(cleanProvider, cleanSymbol, cleanInterval)
                filename to buildCsv(header, lines)
            }
            else -> throw IllegalArgumentException("Unknown export kind")
        }
    }

    private fun normalizeCandleExportSymbol(provider: String, symbol: String): String {
        val trimmed = symbol.trim()
        if (trimmed.isEmpty()) return ""
        if (provider.equals("angel_one", ignoreCase = true)) {
            val parenMatch = Regex("\\(([^()]+)\\)\\s*$").find(trimmed)
            val extracted = parenMatch?.groupValues?.getOrNull(1)?.trim().orEmpty()
            if (extracted.isNotEmpty()) return extracted
        }
        return if (provider.isNotBlank()) {
            VerificationService.normalizeCacheSymbol(provider, trimmed)
        } else {
            trimmed
        }
    }

    private fun buildCandlesExportFilename(provider: String, symbol: String, interval: String): String {
        val parts = listOf(provider, symbol, interval)
            .map { Regex("[^A-Za-z0-9._-]+").replace(it.trim(), "_").trim('_') }
            .filter { it.isNotEmpty() }
        return if (parts.isEmpty()) "market_candles.csv" else "candles_${parts.joinToString("_")}.csv"
    }

    suspend fun createLocalBackup(): Pair<String, String> {
        val (_, name, detail) = createLocalBackupFile()
        return name to detail
    }

    suspend fun createLocalBackupFile(): Triple<File, String, String> = withContext(Dispatchers.IO) {
        val ctx = context ?: throw IllegalStateException("Context required for backup")
        // Checkpoint WAL so the copied file is self-contained
        db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").close()
        val src = ctx.getDatabasePath(AppDatabase.DB_NAME)
        if (!src.exists()) throw IllegalStateException("Database file not found on disk.")
        val backupDir = File(ctx.filesDir, "backups").apply { mkdirs() }
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC).format(Instant.now())
        val dest = File(backupDir, "signals-backup-$stamp.sqlite3")
        src.copyTo(dest, overwrite = true)
        val now = TimeUtils.utcNowIso()
        db.coreDao().insertSystemLog(SystemLogEntity(createdAt = now, severity = "INFO", source = "backup", message = "Created local SQLite backup: ${dest.name}"))
        val detail = "Backup saved to app-private storage (${dest.name}). API keys & TOTP secrets remain encrypted in Android Keystore and are NOT included in SQLite backups."
        Triple(dest, dest.name, detail)
    }

    fun resolveExistingBackupFile(fileName: String? = null): File? {
        val ctx = context ?: return null
        val backupDir = File(ctx.filesDir, "backups")
        if (!backupDir.exists()) return null
        if (fileName.isNullOrBlank()) {
            return backupDir.listFiles { f -> f.isFile && f.name.endsWith(".sqlite3") }
                ?.maxByOrNull { it.lastModified() }
        }
        if ('/' in fileName || '\\' in fileName || ".." in fileName) return null
        val candidate = File(backupDir, fileName)
        val canonicalDir = backupDir.canonicalFile
        val canonicalFile = candidate.canonicalFile
        if (canonicalFile.parentFile != canonicalDir || !canonicalFile.isFile) return null
        return canonicalFile
    }

    private fun buildCsv(headers: List<String>, rows: List<List<Any?>>): String {
        val sb = StringBuilder()
        sb.append(headers.joinToString(",") { escapeCsv(it) }).append('\n')
        for (r in rows) {
            sb.append(r.joinToString(",") { escapeCsv(it?.toString().orEmpty()) }).append('\n')
        }
        return sb.toString()
    }

    private fun escapeCsv(value: String): String {
        return if (value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"" + value.replace("\"", "\"\"") + "\""
        } else value
    }

    private fun enrichSignal(
        row: SignalJoinedRow,
        initialWait: Int,
        repeatMins: Int,
        fastPhaseMins: Int = 60,
        extendedIntervalMins: Int = 60,
        rules: Map<String, DefaultSlCategoryRule> = emptyMap(),
        entryExpiryHours: Long = SignalLifecyclePolicy.DEFAULT_ENTRY_EXPIRY_HOURS,
        monitorDays: Long = SignalLifecyclePolicy.DEFAULT_TRADE_MONITOR_DAYS,
        teaserWindowMins: Long = SignalIngestionService.DEFAULT_TEASER_LINK_WINDOW_MINUTES,
        leanListMode: Boolean = false,
        nowUtc: Instant = Instant.now(),
        precomputedSentAt: Instant? = null
    ): EnrichedSignal {
        val sigDt = precomputedSentAt ?: TimeUtils.notificationInstant(row.notificationTime, row.receivedAt)
        val ageMins = maxOf(0.0, Duration.between(sigDt, nowUtc).seconds / 60.0)
        val sStatus = row.schedulerStatus
        val isWaitingTeaser = row.parsingStatus == "waiting_setup"
        val isLinkedTeaser = row.parsingStatus == "teaser_linked"
        val closedBySlAfterTp = row.verificationStatus != "manual_review" && (row.closedBySlAfterTp ?: 0) == 1
        val allTargetsHit = row.verificationStatus != "manual_review" && (row.allTargetsHit ?: 0) == 1
        val maxTpHit = if (row.verificationStatus == "manual_review") 0 else (row.maxTpHit ?: 0)
        val isManualReviewVerification = row.verificationStatus == "manual_review"
        val isTerminalStatus = row.verificationStatus in setOf("stop_loss_hit", "ambiguous", "entry_not_hit", "missed_entry_tp", "missed_entry_sl", "breakeven_closed", "missed_reentry") ||
            allTargetsHit || closedBySlAfterTp
        val isAutoScheduled = !isWaitingTeaser && !isLinkedTeaser && !isTerminalStatus && !isManualReviewVerification && sStatus != "expired" && sStatus != "completed" &&
            (sStatus in setOf("scheduled", "processing") || !row.nextScheduledAt.isNullOrBlank())
        val isRecent = ageMins <= fastPhaseMins.toDouble()
        val isManualMarket = !isWaitingTeaser && !isLinkedTeaser && sStatus == "manual_required" && !isTerminalStatus && row.verificationStatus != "target_hit"
        val isManualNeeded = !isWaitingTeaser && !isLinkedTeaser &&
            (row.parsingStatus == "needs_review" || row.manualReviewStatus == "required" || isManualReviewVerification || isManualMarket)
        val expl = row.parsingExplanation.orEmpty()
        val targets = JsonUtils.jsonToDoubleList(row.targets)
        val additionalEntries = JsonUtils.jsonToDoubleList(row.additionalEntries)
        val events = if (leanListMode) emptyList() else JsonUtils.jsonToEvents(row.eventsJson)
        val (legs, averageLeg) = JsonUtils.parseLegsAndAverage(row.legsJson)

        val firstDt = row.firstScheduledAt?.let { TimeUtils.parseUtcInstant(it) }
            ?: sigDt.plus(Duration.ofMinutes(initialWait.toLong()))
        val monitoringPhase = when {
            isWaitingTeaser -> "waiting_setup"
            isLinkedTeaser -> "completed"
            isManualReviewVerification -> "manual_required"
            sStatus == "completed" || isTerminalStatus -> "completed"
            sStatus == "expired" -> "expired"
            isManualMarket -> "manual_required"
            isAutoScheduled && nowUtc.isBefore(firstDt) -> "idle_15m"
            isAutoScheduled && ageMins < fastPhaseMins.toDouble() -> "fast_15m"
            isAutoScheduled -> "hourly_1h"
            else -> "unscheduled"
        }

        val catKey = DefaultRulesEngine.normalizeSlCategory(row.category, row.symbol, row.optionType)
        val prof = DefaultRulesEngine.resolveInstrumentProfile(rules, row.category, row.symbol, row.optionType)
        val defaultCurrency = if (catKey == "FOREX" || catKey == "CRYPTO") "USD" else "INR"
        val resolvedCurrency = row.pnlCurrency?.takeIf { it.isNotBlank() } ?: defaultCurrency
        val storedLevels = JsonUtils.jsonToTpLevels(row.tpLevelsJson)
        val tpLevels: List<TargetLevelPnl>
        val tp1Pnl: Double
        val tp2Pnl: Double
        val tp3Pnl: Double
        val highestTpPnl: Double
        val slPnl: Double

        if (storedLevels.isNotEmpty() || row.tp1PnlAmount != null || row.slPnlAmount != null) {
            tpLevels = storedLevels
            tp1Pnl = DefaultRulesEngine.roundValue(row.tp1PnlAmount ?: 0.0, 2)
            tp2Pnl = DefaultRulesEngine.roundValue(row.tp2PnlAmount ?: 0.0, 2)
            tp3Pnl = DefaultRulesEngine.roundValue(row.tp3PnlAmount ?: 0.0, 2)
            highestTpPnl = DefaultRulesEngine.roundValue(row.highestTpPnlAmount ?: 0.0, 2)
            slPnl = DefaultRulesEngine.roundValue(row.slPnlAmount ?: 0.0, 2)
        } else {
            // Compute projected per-level P&L across parsed entries (matching standard combined multi-entry P&L)
            val dirMult = if ((row.direction ?: "BUY").equals("BUY", ignoreCase = true)) 1.0 else -1.0
            val allProjEntries = buildList {
                row.entryPrice?.let { add(it) }
                for (ex in additionalEntries) if (ex !in this) add(ex)
            }.filter { it > 0.0 }
            val projectedLot = prof.symbolLotSize?.takeIf { it > 0.0 }
                ?: row.resolvedLotSize?.takeIf { it > 0.0 }
                ?: prof.lotSize?.takeIf { it > 0.0 }
                ?: 1.0
            fun qtyForEntry(ep: Double): Double = when {
                ep <= 0.0 -> 0.0
                catKey == "CRYPTO" -> prof.usdAmount / ep
                else -> prof.lots * projectedLot
            }
            val builtLevels = mutableListOf<TargetLevelPnl>()
            if (allProjEntries.isNotEmpty()) {
                targets.forEachIndexed { idx, tpPrice ->
                    val pts = DefaultRulesEngine.roundValue(
                        allProjEntries.map { ep -> (tpPrice - ep) * dirMult }.average(),
                        4
                    )
                    val money = DefaultRulesEngine.roundValue(
                        allProjEntries.sumOf { ep -> (tpPrice - ep) * dirMult * qtyForEntry(ep) },
                        2
                    )
                    builtLevels += TargetLevelPnl(
                        index = idx + 1,
                        targetPrice = tpPrice,
                        pointsPnl = pts,
                        moneyPnl = money,
                        hit = false,
                        hitAt = null
                    )
                }
            }
            tpLevels = builtLevels
            tp1Pnl = builtLevels.getOrNull(0)?.moneyPnl ?: 0.0
            tp2Pnl = builtLevels.getOrNull(1)?.moneyPnl ?: 0.0
            tp3Pnl = builtLevels.getOrNull(2)?.moneyPnl ?: 0.0
            highestTpPnl = 0.0
            slPnl = if (allProjEntries.isNotEmpty() && row.stopLoss != null) {
                DefaultRulesEngine.roundValue(
                    allProjEntries.sumOf { ep -> (row.stopLoss - ep) * dirMult * qtyForEntry(ep) },
                    2
                )
            } else 0.0
        }

        val sigDateIst = sigDt.atZone(SignalLifecyclePolicy.IST_ZONE).toLocalDate()
        val effExpiryRaw = row.resolvedExpiryDate?.takeIf { it.isNotBlank() } ?: row.expiryDate
        val dteInfo = OptionsContractHelper.computeDte(effExpiryRaw, refDate = sigDateIst)
        val effUnderlying = row.resolvedUnderlying?.takeIf { it.isNotBlank() }
            ?: row.symbol?.trim()?.takeIf { it.isNotBlank() }?.let { FyersSymbolMapper.normalizeUnderlying(it) }
        val effLotSize = when {
            catKey == "CRYPTO" -> null
            prof.symbolLotSize != null && prof.symbolLotSize > 0.0 -> prof.symbolLotSize
            catKey == "FOREX" -> prof.lotSize
            row.resolvedLotSize != null && row.resolvedLotSize > 0.0 -> row.resolvedLotSize
            prof.lotSize != null && prof.lotSize > 0.0 -> prof.lotSize
            else -> 1.0
        }
        val effLotSource = when {
            catKey == "CRYPTO" -> null
            prof.symbolLotSize != null && prof.symbolLotSize > 0.0 -> prof.lotSizeSource?.takeIf { it.isNotBlank() } ?: "manual"
            catKey == "FOREX" -> if (prof.lotSize != null && prof.lotSize > 0.0) "rule_default" else "fallback_default"
            !row.resolvedLotSource.isNullOrBlank() -> row.resolvedLotSource
            prof.lotSize != null && prof.lotSize > 0.0 -> "rule_default"
            else -> "fallback_default"
        }

        return EnrichedSignal(
            row = row,
            targets = targets,
            additionalEntries = additionalEntries,
            events = events,
            legs = legs,
            pnlAmount = if (isManualReviewVerification) 0.0 else DefaultRulesEngine.roundValue(row.pnlAmount ?: 0.0, 2),
            pnlCurrency = resolvedCurrency,
            tradesCount = if (isManualReviewVerification) 0 else (row.tradesCount ?: 0),
            ageMinutes = DefaultRulesEngine.roundValue(ageMins, 1),
            isAutoScheduled = isAutoScheduled,
            isRecent = isRecent,
            isManualNeeded = isManualNeeded,
            isHistorical = !(isRecent || isAutoScheduled),
            isDefaultSl = "Default SL:" in expl,
            isDefaultTp = "Default TPs:" in expl,
            statusReason = buildStatusReason(
                row = row,
                initialWait = initialWait,
                repeatMins = repeatMins,
                fastPhaseMins = fastPhaseMins,
                extendedIntervalMins = extendedIntervalMins,
                monitoringPhase = monitoringPhase,
                maxTpHit = maxTpHit,
                allTargetsHit = allTargetsHit,
                closedBySlAfterTp = closedBySlAfterTp,
                entryExpiryHours = entryExpiryHours,
                monitorDays = monitorDays,
                teaserWindowMins = teaserWindowMins
            ),
            maxTpHit = maxTpHit,
            allTargetsHit = allTargetsHit,
            closedBySlAfterTp = closedBySlAfterTp,
            tp1PnlAmount = tp1Pnl,
            tp2PnlAmount = tp2Pnl,
            tp3PnlAmount = tp3Pnl,
            highestTpPnlAmount = if (isManualReviewVerification) 0.0 else highestTpPnl,
            slPnlAmount = slPnl,
            tpLevels = tpLevels,
            monitoringPhase = monitoringPhase,
            averageLeg = averageLeg,
            resolvedUnderlying = effUnderlying,
            resolvedExpiryDate = dteInfo.expiryIso ?: effExpiryRaw?.takeIf { it.isNotBlank() },
            resolvedContractSymbol = row.resolvedContractSymbol,
            dteDays = dteInfo.dteDays,
            dteLabel = dteInfo.label,
            isExpiredContract = dteInfo.isExpired,
            isExpiryDay = dteInfo.isExpiryDay,
            lotSize = effLotSize,
            lotSizeSource = effLotSource,
            sentAtInstant = sigDt
        )
    }

    private fun buildStatusReason(
        row: SignalJoinedRow,
        initialWait: Int,
        repeatMins: Int,
        fastPhaseMins: Int,
        extendedIntervalMins: Int,
        monitoringPhase: String,
        maxTpHit: Int,
        allTargetsHit: Boolean,
        closedBySlAfterTp: Boolean,
        entryExpiryHours: Long = SignalLifecyclePolicy.DEFAULT_ENTRY_EXPIRY_HOURS,
        monitorDays: Long = SignalLifecyclePolicy.DEFAULT_TRADE_MONITOR_DAYS,
        teaserWindowMins: Long = SignalIngestionService.DEFAULT_TEASER_LINK_WINDOW_MINUTES
    ): String {
        val pStatus = row.parsingStatus
        val vStatus = row.verificationStatus
        val nextAt = row.nextScheduledAt
        val lastRes = row.lastResult
        val tradeDetail = row.tradeDetail

        if (pStatus == "waiting_setup") {
            val ch = row.channel?.takeIf { it.isNotBlank() } ?: "this channel"
            val entryHint = row.entryPrice?.let { " (ref entry ${DefaultRulesEngine.formatG(it)} saved)" } ?: ""
            return "Waiting for full setup within ${teaserWindowMins}m on $ch$entryHint — auto-verification starts once the full trade arrives."
        }
        if (pStatus == "teaser_linked") {
            return "Archived teaser reference — merged into follow-up full setup."
        }
        if (pStatus == "needs_review") {
            return "Needs manual review: parser could not extract all required fields (Symbol, Direction, or Entry)."
        }
        if (closedBySlAfterTp) {
            return "Closed at SL after TP${maxOf(1, maxTpHit)} (Profitable trade) — monitoring automatically stopped."
        }
        if (vStatus == "target_hit" && allTargetsHit) {
            return "${tradeDetail ?: "All targets achieved!"} Monitoring automatically stopped."
        }
        if (vStatus == "stop_loss_hit") {
            return "${tradeDetail ?: "Stop loss hit."} Monitoring automatically stopped."
        }
        if (vStatus == "breakeven_closed" || vStatus == "missed_reentry") {
            return "${tradeDetail ?: "Closed at breakeven while flat (0 P&L)."} Monitoring automatically stopped."
        }
        if (vStatus == "breakeven_waiting") {
            return tradeDetail ?: "Cycle 1 closed at breakeven — flat and waiting for safe re-entry at Entry."
        }
        if (vStatus == "missed_entry_tp" || vStatus == "missed_entry_sl") {
            val outcomeLbl = if (vStatus == "missed_entry_tp") {
                val tpLvl = row.missedTpLevel ?: 1
                "TP$tpLvl touched"
            } else "SL touched"
            val nearStr = row.closestEntryPrice?.let { cp ->
                val gapStr = row.closestEntryGap?.let { DefaultRulesEngine.formatG(it) } ?: ""
                " Closest candle: ${DefaultRulesEngine.formatG(cp)}${if (gapStr.isNotEmpty()) " (Δ$gapStr)" else ""}."
            }.orEmpty()
            return tradeDetail ?: "Entry not hit within validity window (${entryExpiryHours}h); $outcomeLbl without fill (not counted in P&L).$nearStr"
        }
        if (vStatus == "entry_not_hit") {
            val nearStr = row.closestEntryPrice?.let { cp ->
                val nearGap = row.closestEntryGap
                val gapStr = nearGap?.let { DefaultRulesEngine.formatG(it) } ?: "0"
                val pctStr = row.entryPrice?.takeIf { it > 0.0 && nearGap != null }?.let { ep ->
                    " (${DefaultRulesEngine.roundValue(100.0 * nearGap!! / ep, 2)}%)"
                }.orEmpty()
                " Closest candle: ${DefaultRulesEngine.formatG(cp)} (Δ$gapStr pts$pctStr away)."
            }.orEmpty()
            return tradeDetail ?: "Entry not hit within the validity window (${entryExpiryHours}h / same-day cutoff). Trade automatically closed.$nearStr"
        }
        if (monitoringPhase == "expired") {
            return when (vStatus) {
                "target_hit" -> "${tradeDetail ?: "TP${maxOf(1, maxTpHit)} hit."} Auto-monitoring stopped after ${monitorDays}-day limit — trade closed."
                "entry_hit" -> "Entry hit — auto-monitoring stopped after ${monitorDays}-day limit and trade closed."
                else -> "Auto-monitoring stopped after ${monitorDays}-day limit — trade closed."
            }
        }
        if (vStatus == "historical_data_missing" && !tradeDetail.isNullOrBlank()) return tradeDetail

        val sigDt = TimeUtils.notificationInstant(row.notificationTime, row.receivedAt)
        val entryCutoffLabel = SignalLifecyclePolicy.formatIstCutoff(
            SignalLifecyclePolicy.entryValidUntil(sigDt, row.category, row.symbol, row.optionType, entryExpiryHours)
        )

        if (monitoringPhase == "manual_required") {
            val detailHint = tradeDetail?.trim()?.takeIf {
                it.isNotEmpty() && !it.equals("Awaiting market data.", ignoreCase = true)
            }
            return if (detailHint != null) {
                "Manual intervention needed (previous-day signal): $detailHint — tap Verify & Chart or bulk-select from the Manual Needed filter."
            } else {
                "Manual intervention needed (previous-day signal): auto-monitoring runs for active same-day signals only. Tap Verify & Chart or use the Manual Needed filter."
            }
        }

        val cadenceLabel = when (monitoringPhase) {
            "idle_15m" -> "Idle wait (${initialWait}m before first fetch)"
            "fast_15m" -> "Fast ${repeatMins}m interval (first ${fastPhaseMins}m)"
            "hourly_1h" -> "Hourly (${extendedIntervalMins}m) interval"
            else -> "Auto-monitoring"
        }

        val specificDetail = tradeDetail?.trim()?.takeIf {
            it.isNotEmpty() &&
                !it.equals("Awaiting market data.", ignoreCase = true) &&
                !it.equals("Awaiting market data", ignoreCase = true)
        }

        return when (vStatus) {
            "awaiting_market_data" -> when {
                specificDetail != null && !nextAt.isNullOrBlank() ->
                    "$specificDetail • Next automatic retry: $nextAt."
                specificDetail != null ->
                    specificDetail
                monitoringPhase == "idle_15m" && !nextAt.isNullOrBlank() ->
                    "Idle wait (${initialWait}m): no candles fetched yet. First automatic check at $nextAt (entry valid until $entryCutoffLabel)."
                !nextAt.isNullOrBlank() ->
                    "$cadenceLabel — awaiting market data. Next automatic fetch: $nextAt."
                !lastRes.isNullOrBlank() ->
                    "Awaiting market data ($lastRes)."
                else -> "Awaiting market data — self-monitored automatically."
            }
            "pending" -> if (!nextAt.isNullOrBlank()) {
                "$cadenceLabel — entry price not touched yet (valid until $entryCutoffLabel). Next automatic check: $nextAt."
            } else tradeDetail ?: "Candles checked; entry price was not touched."
            "entry_hit" -> if (!nextAt.isNullOrBlank()) {
                "$cadenceLabel — entry hit! Monitoring for TP1/TP2/TP3/SL (next check: $nextAt)."
            } else tradeDetail ?: "Entry hit; monitoring for targets or stop loss."
            "target_hit" -> if (!nextAt.isNullOrBlank()) {
                "${tradeDetail ?: "TP$maxTpHit hit!"} $cadenceLabel continuing for remaining targets (next: $nextAt)."
            } else tradeDetail ?: "Target achieved."
            "ambiguous" -> tradeDetail ?: "Target and stop loss were touched within the same 1m candle."
            "manual_review" -> tradeDetail ?: "Manual review needed: TP or SL touched before Entry triggered — excluded from P&L."
            else -> tradeDetail ?: lastRes ?: "Ready."
        }
    }

    private fun parseCatalogExpiry(exp: String?): LocalDate {
        if (exp.isNullOrBlank()) return LocalDate.MAX
        val clean = exp.trim().uppercase(Locale.US)
        for (pat in listOf("ddMMMyyyy", "yyyy-MM-dd", "dd-MMM-yyyy")) {
            try {
                return LocalDate.parse(clean, DateTimeFormatter.ofPattern(pat, Locale.US))
            } catch (_: Exception) {
            }
        }
        return LocalDate.MAX
    }

    private fun jsonToMap(raw: String): Map<String, Any?> = try {
        val o = JSONObject(raw)
        val out = linkedMapOf<String, Any?>()
        val k = o.keys()
        while (k.hasNext()) {
            val key = k.next()
            out[key] = o.opt(key)
        }
        out
    } catch (_: Exception) {
        emptyMap()
    }

    companion object {
        val SUPPORTED_PROVIDERS = setOf("google_sheets", "binance", "angel_one", "twelve_data", "fyers", "gemini_ai", "groq_ai", "local_llm")

        val CATEGORY_ALIASES = linkedMapOf(
            "Index Options" to listOf("index options", "indian options", "options"),
            "Stock Options" to listOf("stock options"),
            "MCX" to listOf("mcx"),
            "Forex" to listOf("forex", "fx"),
            "Crypto" to listOf("crypto")
        )

        val ANGEL_INTERVAL_MAP = mapOf(
            "1m" to "ONE_MINUTE", "3m" to "THREE_MINUTE", "5m" to "FIVE_MINUTE",
            "10m" to "TEN_MINUTE", "15m" to "FIFTEEN_MINUTE", "30m" to "THIRTY_MINUTE",
            "1h" to "ONE_HOUR", "1d" to "ONE_DAY"
        )

        val CATALOG_PRIORITY = listOf(
            "NIFTY", "BANKNIFTY", "FINNIFTY", "MIDCPNIFTY", "NIFTYNXT50",
            "SENSEX", "BANKEX",
            "CRUDEOIL", "CRUDEOILM", "NATURALGAS", "NATGASMINI",
            "GOLD", "GOLDM", "GOLDPETAL", "SILVER", "SILVERM", "SILVERMIC", "COPPER", "ZINC", "ALUMINIUM", "LEAD"
        )

        val BUILTIN_SPOT_INDICES: List<JSONObject> = listOf(
            JSONObject(mapOf("trading_symbol" to "NIFTY 50 (Spot Index)", "instrument_token" to "99926000", "exchange_segment" to "NSE", "instrument_type" to "AMXIDX", "expiry" to "", "strike" to 0, "lot_size" to 1, "underlying" to "NIFTY")),
            JSONObject(mapOf("trading_symbol" to "NIFTY BANK (Spot Index)", "instrument_token" to "99926009", "exchange_segment" to "NSE", "instrument_type" to "AMXIDX", "expiry" to "", "strike" to 0, "lot_size" to 1, "underlying" to "BANKNIFTY")),
            JSONObject(mapOf("trading_symbol" to "FINNIFTY (Spot Index)", "instrument_token" to "99926037", "exchange_segment" to "NSE", "instrument_type" to "AMXIDX", "expiry" to "", "strike" to 0, "lot_size" to 1, "underlying" to "FINNIFTY")),
            JSONObject(mapOf("trading_symbol" to "MIDCPNIFTY (Spot Index)", "instrument_token" to "99926074", "exchange_segment" to "NSE", "instrument_type" to "AMXIDX", "expiry" to "", "strike" to 0, "lot_size" to 1, "underlying" to "MIDCPNIFTY")),
            JSONObject(mapOf("trading_symbol" to "INDIA VIX (Spot Index)", "instrument_token" to "99926017", "exchange_segment" to "NSE", "instrument_type" to "AMXIDX", "expiry" to "", "strike" to 0, "lot_size" to 1, "underlying" to "INDIAVIX")),
            JSONObject(mapOf("trading_symbol" to "SENSEX (Spot Index)", "instrument_token" to "99919000", "exchange_segment" to "BSE", "instrument_type" to "AMXIDX", "expiry" to "", "strike" to 0, "lot_size" to 1, "underlying" to "SENSEX"))
        )

        fun canonicalCategory(value: String): String {
            val lowered = value.trim().lowercase(Locale.US)
            return CATEGORY_ALIASES.entries.firstOrNull { lowered in it.value }?.key ?: value
        }

        fun categoryAliasesFor(category: String): List<String> =
            CATEGORY_ALIASES[category] ?: listOf(category.trim().lowercase(Locale.US))
    }
}
