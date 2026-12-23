package com.example.ui.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import android.util.Log
import com.example.AppContainer
import com.example.SignalAnalyzerApp
import com.example.ai.AiFormatAnalysisResult
import com.example.ai.AiProviderAvailability
import com.example.data.local.*
import com.example.data.repository.EnrichedSignal
import com.example.data.repository.InboxChannelHistory
import com.example.data.repository.InboxChannelItem
import com.example.data.repository.InboxChannelStats
import com.example.data.repository.OverviewData
import com.example.data.repository.SignalChartData
import com.example.data.repository.SignalEditPayload
import com.example.data.repository.SignalRepository
import com.example.domain.model.ApiHealthSummary
import com.example.domain.model.BatchProgressState
import com.example.domain.model.ChannelDirectoryItem
import com.example.domain.model.ChannelGroupAnalyticsRow
import com.example.domain.model.ChannelGroupSummary
import com.example.domain.model.ContractExpiryOption
import com.example.domain.model.DefaultSlCategoryRule
import com.example.domain.model.FilteredChannelAnalyticsRow
import com.example.domain.model.FilteredPnlSummary
import com.example.domain.model.ParsedSignal
import com.example.domain.model.SourceNotificationRow
import com.example.domain.parser.CustomFormatTemplateEngine
import com.example.domain.parser.DefaultRulesEngine
import com.example.domain.parser.ExpectedSignalFields
import com.example.domain.parser.FormatTemplateRuleSpec
import com.example.domain.parser.LearnedTemplateDraft
import com.example.domain.parser.SignalParser
import com.example.domain.parser.TemplateAnchorHints
import com.example.domain.verification.SignalLifecyclePolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import com.example.service.BackgroundHealthSnapshot
import com.example.service.LanNetworkSnapshot
import com.example.service.NetworkUtils
import com.example.service.ServiceStatus
import com.example.service.SignalProcessingService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate

data class SignalFilterState(
    val category: String = "",
    val channel: String = "",
    val groupId: Long? = null,
    val status: String = "",
    val notificationFilter: String = "primary",
    val datePreset: String = "all",
    val dateFrom: String = "",
    val dateTo: String = "",
    val tpFilter: String = "",
    val pnlBasis: String = "tp1",
    val entryMode: String = "combined",
    val executionMode: String = "standard",
    val searchQuery: String = ""
)

data class AnalyticsFilterState(
    val groupId: Long? = null,
    val category: String = "",
    val channel: String = "",
    val verificationStatus: String = "",
    val datePreset: String = "all",
    val dateFrom: String = "",
    val dateTo: String = "",
    val pnlBasis: String = "tp1",
    val entryMode: String = "combined",
    val executionMode: String = "standard"
)

data class NotificationFilterState(
    val limit: Int = 50,
    val parsingStatus: String = "",
    val notificationFilter: String = "all",
    val category: String = "",
    val channel: String = ""
)

sealed interface FormatAiUiState {
    data object Idle : FormatAiUiState
    data class Loading(val providerLabel: String) : FormatAiUiState
    data class Success(val result: AiFormatAnalysisResult) : FormatAiUiState
    data class Error(val message: String) : FormatAiUiState
}

data class QuickFixLearnRequest(
    val templateName: String,
    val scope: String = "channel",
    val offsetMode: String = "absolute",
    val aiHints: TemplateAnchorHints? = null
)

data class ChannelInboxUiState(
    val selectedCategory: String = "",
    val channelSearch: String = "",
    val messageSearch: String = "",
    val selectedDate: String = "",
    val allChannels: List<InboxChannelItem> = emptyList(),
    val filteredChannels: List<InboxChannelItem> = emptyList(),
    val categoryCounts: List<Pair<String, Int>> = emptyList(),
    val selectedChannel: InboxChannelItem? = null,
    val history: InboxChannelHistory? = null,
    val limit: Int = 50,
    val isLoadingChannels: Boolean = false,
    val isLoadingMessages: Boolean = false,
    val statsOpen: Boolean = false,
    val statsDays: Int = 90,
    val statsLoading: Boolean = false,
    val channelStats: InboxChannelStats? = null,
    val previewSignalId: Long? = null,
    val previewRawRow: NotificationJoinedRow? = null,
    val previewSignal: EnrichedSignal? = null,
    val isLoadingPreview: Boolean = false,
    val previewError: String? = null
)

class MainViewModel @JvmOverloads constructor(
    application: Application,
    containerOverride: AppContainer? = null
) : AndroidViewModel(application) {
    private val app = application
    val container = containerOverride ?: (application as SignalAnalyzerApp).container
    private val repo = container.repository

    val serviceStatus: StateFlow<ServiceStatus> = SignalProcessingService.status
    val backgroundHealth: StateFlow<BackgroundHealthSnapshot> = container.backgroundHealthTracker.snapshot
    val batchProgress: StateFlow<BatchProgressState> = container.eventBus.batchProgress

    private val _overview = MutableStateFlow<OverviewData?>(null)
    val overview: StateFlow<OverviewData?> = _overview.asStateFlow()

    private val _signals = MutableStateFlow<List<EnrichedSignal>>(emptyList())
    val signals: StateFlow<List<EnrichedSignal>> = _signals.asStateFlow()

    private val _signalsTotalCount = MutableStateFlow(0)
    val signalsTotalCount: StateFlow<Int> = _signalsTotalCount.asStateFlow()

    private val _hasMoreSignals = MutableStateFlow(false)
    val hasMoreSignals: StateFlow<Boolean> = _hasMoreSignals.asStateFlow()

    private val _isSignalsSyncing = MutableStateFlow(false)
    val isSignalsSyncing: StateFlow<Boolean> = _isSignalsSyncing.asStateFlow()

    private val _isLoadingMoreSignals = MutableStateFlow(false)
    val isLoadingMoreSignals: StateFlow<Boolean> = _isLoadingMoreSignals.asStateFlow()

    private val _hydratedSignalDetails = MutableStateFlow<Map<Long, EnrichedSignal>>(emptyMap())
    val hydratedSignalDetails: StateFlow<Map<Long, EnrichedSignal>> = _hydratedSignalDetails.asStateFlow()

    private var signalsRefreshJob: Job? = null
    private var signalsDebounceJob: Job? = null
    private var searchDebounceJob: Job? = null
    private var overviewRefreshJob: Job? = null

    private val _signalFilter = MutableStateFlow(SignalFilterState())
    val signalFilter: StateFlow<SignalFilterState> = _signalFilter.asStateFlow()

    private data class SignalsPageSnapshot(
        val items: List<EnrichedSignal>,
        val totalCount: Int,
        val hasMore: Boolean,
        val summary: FilteredPnlSummary?
    )
    private val signalsPageSnapshotCache = java.util.concurrent.ConcurrentHashMap<SignalFilterState, SignalsPageSnapshot>()

    private val _categories = MutableStateFlow<List<String>>(emptyList())
    val categories: StateFlow<List<String>> = _categories.asStateFlow()

    private val _channels = MutableStateFlow<List<String>>(emptyList())
    val channels: StateFlow<List<String>> = _channels.asStateFlow()

    private val _channelsByCategory = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val channelsByCategory: StateFlow<Map<String, List<String>>> = _channelsByCategory.asStateFlow()

    private val _selectedSignalIds = MutableStateFlow<Set<Long>>(emptySet())
    val selectedSignalIds: StateFlow<Set<Long>> = _selectedSignalIds.asStateFlow()

    private val _charts = MutableStateFlow<Map<Long, SignalChartData>>(emptyMap())
    val charts: StateFlow<Map<Long, SignalChartData>> = _charts.asStateFlow()

    private val _signalExpiries = MutableStateFlow<Map<Long, List<ContractExpiryOption>>>(emptyMap())
    val signalExpiries: StateFlow<Map<Long, List<ContractExpiryOption>>> = _signalExpiries.asStateFlow()

    private val _notifications = MutableStateFlow<List<NotificationJoinedRow>>(emptyList())
    val notifications: StateFlow<List<NotificationJoinedRow>> = _notifications.asStateFlow()

    private val _notifFilter = MutableStateFlow(NotificationFilterState())
    val notifFilter: StateFlow<NotificationFilterState> = _notifFilter.asStateFlow()

    private val _syncLogs = MutableStateFlow<List<SynchronizationLogEntity>>(emptyList())
    val syncLogs: StateFlow<List<SynchronizationLogEntity>> = _syncLogs.asStateFlow()

    private val _integrations = MutableStateFlow<List<IntegrationEntity>>(emptyList())
    val integrations: StateFlow<List<IntegrationEntity>> = _integrations.asStateFlow()

    private val _integrationSecretFields = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    val integrationSecretFields: StateFlow<Map<String, Set<String>>> = _integrationSecretFields.asStateFlow()

    private val _analytics = MutableStateFlow<List<ChannelAnalyticsRow>>(emptyList())
    val analytics: StateFlow<List<ChannelAnalyticsRow>> = _analytics.asStateFlow()

    private val _analyticsFilter = MutableStateFlow(AnalyticsFilterState())
    val analyticsFilter: StateFlow<AnalyticsFilterState> = _analyticsFilter.asStateFlow()

    private val _filteredAnalytics = MutableStateFlow<List<FilteredChannelAnalyticsRow>>(emptyList())
    val filteredAnalytics: StateFlow<List<FilteredChannelAnalyticsRow>> = _filteredAnalytics.asStateFlow()

    private val _channelGroups = MutableStateFlow<List<ChannelGroupSummary>>(emptyList())
    val channelGroups: StateFlow<List<ChannelGroupSummary>> = _channelGroups.asStateFlow()

    private val _groupAnalytics = MutableStateFlow<List<ChannelGroupAnalyticsRow>>(emptyList())
    val groupAnalytics: StateFlow<List<ChannelGroupAnalyticsRow>> = _groupAnalytics.asStateFlow()

    private val _availableChannels = MutableStateFlow<List<String>>(emptyList())
    val availableChannels: StateFlow<List<String>> = _availableChannels.asStateFlow()

    private val _availableChannelItems = MutableStateFlow<List<ChannelDirectoryItem>>(emptyList())
    val availableChannelItems: StateFlow<List<ChannelDirectoryItem>> = _availableChannelItems.asStateFlow()

    private val _analyticsChannels = MutableStateFlow<List<String>>(emptyList())
    val analyticsChannels: StateFlow<List<String>> = _analyticsChannels.asStateFlow()

    private val _filteredPnlSummary = MutableStateFlow(FilteredPnlSummary())
    val filteredPnlSummary: StateFlow<FilteredPnlSummary> = _filteredPnlSummary.asStateFlow()

    private val _apiHealth = MutableStateFlow(ApiHealthSummary())
    val apiHealth: StateFlow<ApiHealthSummary> = _apiHealth.asStateFlow()

    private val _marketCoverage = MutableStateFlow<List<MarketCoverageRow>>(emptyList())
    val marketCoverage: StateFlow<List<MarketCoverageRow>> = _marketCoverage.asStateFlow()

    private val _twelveUsage = MutableStateFlow<Map<String, Double>>(emptyMap())
    val twelveUsage: StateFlow<Map<String, Double>> = _twelveUsage.asStateFlow()

    private val _instrumentResults = MutableStateFlow<List<InstrumentEntity>>(emptyList())
    val instrumentResults: StateFlow<List<InstrumentEntity>> = _instrumentResults.asStateFlow()

    private val _settings = MutableStateFlow<Map<String, String>>(emptyMap())
    val settings: StateFlow<Map<String, String>> = _settings.asStateFlow()

    private val _defaultSlRules = MutableStateFlow<Map<String, DefaultSlCategoryRule>>(emptyMap())
    val defaultSlRules: StateFlow<Map<String, DefaultSlCategoryRule>> = _defaultSlRules.asStateFlow()

    private val _systemLogs = MutableStateFlow<List<SystemLogEntity>>(emptyList())
    val systemLogs: StateFlow<List<SystemLogEntity>> = _systemLogs.asStateFlow()

    private val _parsePreview = MutableStateFlow<List<ParsedSignal>>(emptyList())
    val parsePreview: StateFlow<List<ParsedSignal>> = _parsePreview.asStateFlow()

    private val _parsePreviewSource = MutableStateFlow<String?>(null)
    val parsePreviewSource: StateFlow<String?> = _parsePreviewSource.asStateFlow()

    private val _formatTemplates = MutableStateFlow<List<SignalFormatTemplateEntity>>(emptyList())
    val formatTemplates: StateFlow<List<SignalFormatTemplateEntity>> = _formatTemplates.asStateFlow()

    private val _aiAvailability = MutableStateFlow(AiProviderAvailability(true, false, "auto"))
    val aiAvailability: StateFlow<AiProviderAvailability> = _aiAvailability.asStateFlow()

    private val _formatAiState = MutableStateFlow<FormatAiUiState>(FormatAiUiState.Idle)
    val formatAiState: StateFlow<FormatAiUiState> = _formatAiState.asStateFlow()

    private val _formatDraft = MutableStateFlow<LearnedTemplateDraft?>(null)
    val formatDraft: StateFlow<LearnedTemplateDraft?> = _formatDraft.asStateFlow()

    private val _needsReviewSamples = MutableStateFlow<List<SignalJoinedRow>>(emptyList())
    val needsReviewSamples: StateFlow<List<SignalJoinedRow>> = _needsReviewSamples.asStateFlow()

    private val _lanToken = MutableStateFlow(container.lanAuthManager.currentBearerToken())
    val lanToken: StateFlow<String> = _lanToken.asStateFlow()

    private val _lanNetwork = MutableStateFlow(NetworkUtils.getLanNetworkSnapshot(app))
    val lanNetwork: StateFlow<LanNetworkSnapshot> = _lanNetwork.asStateFlow()

    private val _lanIp = MutableStateFlow(_lanNetwork.value.primaryIp)
    val lanIp: StateFlow<String> = _lanIp.asStateFlow()

    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val _legacyImportReport = MutableStateFlow<LegacyImportReport?>(null)
    val legacyImportReport: StateFlow<LegacyImportReport?> = _legacyImportReport.asStateFlow()

    // Dedicated Multi-Strike Comparison UI state (separate from Signal Management)
    private val _multiStrikeCandidates = MutableStateFlow<List<EnrichedSignal>>(emptyList())
    val multiStrikeCandidates: StateFlow<List<EnrichedSignal>> = _multiStrikeCandidates.asStateFlow()

    private val _multiStrikeChannels = MutableStateFlow<List<String>>(emptyList())
    val multiStrikeChannels: StateFlow<List<String>> = _multiStrikeChannels.asStateFlow()

    private val _multiStrikeChannel = MutableStateFlow("")
    val multiStrikeChannel: StateFlow<String> = _multiStrikeChannel.asStateFlow()

    private val _multiStrikeDate = MutableStateFlow("")
    val multiStrikeDate: StateFlow<String> = _multiStrikeDate.asStateFlow()

    private val _multiStrikeSelectedSignalId = MutableStateFlow<Long?>(null)
    val multiStrikeSelectedSignalId: StateFlow<Long?> = _multiStrikeSelectedSignalId.asStateFlow()

    private val _multiStrikeOverrides = MutableStateFlow<Map<String, Double>>(emptyMap())
    val multiStrikeOverrides: StateFlow<Map<String, Double>> = _multiStrikeOverrides.asStateFlow()

    private val _multiStrikeSetup = MutableStateFlow<com.example.data.repository.MultiStrikeComparisonSetup?>(null)
    val multiStrikeSetup: StateFlow<com.example.data.repository.MultiStrikeComparisonSetup?> = _multiStrikeSetup.asStateFlow()

    private val _multiStrikeBusy = MutableStateFlow(false)
    val multiStrikeBusy: StateFlow<Boolean> = _multiStrikeBusy.asStateFlow()

    // Channel Inbox state
    private val _inboxState = MutableStateFlow(ChannelInboxUiState())
    val inboxState: StateFlow<ChannelInboxUiState> = _inboxState.asStateFlow()

    private val _focusedSignalId = MutableStateFlow<Long?>(null)
    val focusedSignalId: StateFlow<Long?> = _focusedSignalId.asStateFlow()

    private var inboxChannelsJob: Job? = null
    private var inboxMessagesJob: Job? = null
    private var inboxSearchDebounceJob: Job? = null
    private var inboxStatsJob: Job? = null
    private var inboxPreviewJob: Job? = null

    init {
        refreshAll()
        observeEvents()
    }

    private fun scheduleDebouncedDataRefresh(
        refreshOverview: Boolean = true,
        refreshSignals: Boolean = true,
        refreshAnalytics: Boolean = false,
        refreshNotifications: Boolean = false,
        refreshApiHealth: Boolean = false
    ) {
        signalsDebounceJob?.cancel()
        signalsDebounceJob = viewModelScope.launch {
            delay(400)
            if (refreshOverview) this@MainViewModel.refreshOverview()
            if (refreshSignals) this@MainViewModel.refreshSignals(resetPage = false)
            if (refreshAnalytics) this@MainViewModel.refreshAnalytics()
            if (refreshNotifications) this@MainViewModel.refreshNotifications()
            if (refreshApiHealth) this@MainViewModel.refreshApiHealth()
        }
    }

    private fun observeEvents() {
        viewModelScope.launch {
            container.eventBus.events.collect { ev ->
                when (ev.type) {
                    "signal.changed", "schedule.changed" -> {
                        if (!batchProgress.value.active) {
                            _hydratedSignalDetails.value = emptyMap()
                            signalsPageSnapshotCache.clear()
                            scheduleDebouncedDataRefresh(
                                refreshOverview = true,
                                refreshSignals = true,
                                refreshAnalytics = true
                            )
                            refreshActiveInboxIfLoaded()
                        }
                    }
                    "channel_group.changed" -> {
                        signalsPageSnapshotCache.clear()
                        scheduleDebouncedDataRefresh(
                            refreshOverview = false,
                            refreshSignals = true,
                            refreshAnalytics = true
                        )
                    }
                    "templates.changed" -> {
                        refreshFormatTemplates()
                    }
                    "sync.completed" -> {
                        _hydratedSignalDetails.value = emptyMap()
                        signalsPageSnapshotCache.clear()
                        scheduleDebouncedDataRefresh(
                            refreshOverview = true,
                            refreshSignals = true,
                            refreshNotifications = true,
                            refreshApiHealth = true
                        )
                        refreshActiveInboxIfLoaded()
                    }
                    "market.cache.changed" -> {
                        refreshMarketData()
                        refreshApiHealth()
                    }
                    "api.health.changed" -> refreshApiHealth()
                    "server.status" -> {
                        refreshSettings()
                        refreshIntegrations()
                    }
                }
            }
        }
    }

    fun clearStatusMessage() { _statusMessage.value = null }
    fun setStatusMessage(msg: String) { _statusMessage.value = msg }

    fun refreshAll() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                container.db.initializeDefaults()
                runCatching { container.verificationService.repairPoisonedExpiryAndMcxLotRows() }
                runCatching { container.verificationService.repairLotPriorityAndDefaultRulesV2() }
                runCatching { container.verificationService.repairComexCategoryAndExpiredContractsV3() }
            }
            refreshOverview()
            refreshSignals()
            refreshFormatTemplates()
            refreshNotifications()
            refreshIntegrations()
            refreshAnalytics()
            refreshMarketData()
            refreshApiHealth()
            refreshSettings()
            refreshSystemLogs()
            val snap = NetworkUtils.getLanNetworkSnapshot(app)
            _lanNetwork.value = snap
            _lanIp.value = snap.primaryIp
        }
    }

    fun refreshOverview() {
        overviewRefreshJob?.cancel()
        overviewRefreshJob = viewModelScope.launch(Dispatchers.IO) {
            _overview.value = repo.getOverview()
        }
    }

    private fun resolveDateWindow(preset: String, customFrom: String, customTo: String): Pair<String, String> {
        val today = SignalLifecyclePolicy.todayIst()
        return when (preset) {
            "today" -> today.toString() to today.toString()
            "7d" -> today.minusDays(6).toString() to today.toString()
            "30d" -> today.minusDays(29).toString() to today.toString()
            "custom" -> customFrom to customTo
            else -> "" to ""
        }
    }

    fun updateSignalFilter(transform: (SignalFilterState) -> SignalFilterState) {
        val prev = _signalFilter.value
        val next = transform(prev)
        _signalFilter.value = next
        val onlySearchChanged = prev.copy(searchQuery = "") == next.copy(searchQuery = "") && prev.searchQuery != next.searchQuery
        if (onlySearchChanged) {
            searchDebounceJob?.cancel()
            searchDebounceJob = viewModelScope.launch {
                delay(200)
                refreshSignals(resetPage = true)
            }
        } else {
            searchDebounceJob?.cancel()
            refreshSignals(resetPage = true)
        }
    }

    fun refreshSignals(resetPage: Boolean = false) {
        signalsRefreshJob?.cancel()
        val fSnapshot = _signalFilter.value
        if (resetPage) {
            signalsPageSnapshotCache[fSnapshot]?.let { cached ->
                _signals.value = cached.items
                _signalsTotalCount.value = cached.totalCount
                _hasMoreSignals.value = cached.hasMore
                cached.summary?.let { _filteredPnlSummary.value = it }
            }
        }
        signalsRefreshJob = viewModelScope.launch(Dispatchers.IO) {
            _isSignalsSyncing.value = true
            try {
                val f = _signalFilter.value
                val (cats, chans) = repo.getFilters(f.category)
                _categories.value = cats
                _channels.value = chans
                val groups = repo.listChannelGroups()
                _channelGroups.value = groups
                val effectiveGroupId = f.groupId?.takeIf { gid -> groups.any { it.id == gid } }
                val (dFrom, dTo) = resolveDateWindow(f.datePreset, f.dateFrom, f.dateTo)
                val targetLimit = if (resetPage) 50 else maxOf(50, _signals.value.size.coerceAtMost(500))
                val page = repo.getSignalsPage(
                    category = f.category,
                    channel = f.channel,
                    groupId = effectiveGroupId,
                    symbol = "",
                    status = f.status,
                    notificationFilter = f.notificationFilter,
                    dateFrom = dFrom,
                    dateTo = dTo,
                    tpFilter = f.tpFilter,
                    offset = 0,
                    limit = targetLimit,
                    executionMode = f.executionMode,
                    pnlBasis = f.pnlBasis,
                    entryMode = f.entryMode,
                    includeSummary = true,
                    searchQuery = f.searchQuery,
                    leanListMode = true
                )
                _signals.value = page.items
                _signalsTotalCount.value = page.totalCount
                _hasMoreSignals.value = page.hasMore
                page.summary?.let { _filteredPnlSummary.value = it }
                if (signalsPageSnapshotCache.size >= 20) signalsPageSnapshotCache.clear()
                signalsPageSnapshotCache[f] = SignalsPageSnapshot(
                    items = page.items,
                    totalCount = page.totalCount,
                    hasMore = page.hasMore,
                    summary = page.summary
                )
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                _isSignalsSyncing.value = false
            }
        }
    }

    fun loadMoreSignals(pageSize: Int = 50) {
        if (_isLoadingMoreSignals.value || !_hasMoreSignals.value) return
        viewModelScope.launch(Dispatchers.IO) {
            _isLoadingMoreSignals.value = true
            try {
                val f = _signalFilter.value
                val groups = _channelGroups.value
                val effectiveGroupId = f.groupId?.takeIf { gid -> groups.any { it.id == gid } }
                val (dFrom, dTo) = resolveDateWindow(f.datePreset, f.dateFrom, f.dateTo)
                val current = _signals.value
                val page = repo.getSignalsPage(
                    category = f.category,
                    channel = f.channel,
                    groupId = effectiveGroupId,
                    symbol = "",
                    status = f.status,
                    notificationFilter = f.notificationFilter,
                    dateFrom = dFrom,
                    dateTo = dTo,
                    tpFilter = f.tpFilter,
                    offset = current.size,
                    limit = pageSize,
                    executionMode = f.executionMode,
                    pnlBasis = f.pnlBasis,
                    entryMode = f.entryMode,
                    includeSummary = false,
                    searchQuery = f.searchQuery,
                    leanListMode = true
                )
                val existingIds = current.mapTo(HashSet(current.size)) { it.row.id }
                val merged = ArrayList<EnrichedSignal>(current.size + page.items.size)
                merged.addAll(current)
                for (item in page.items) {
                    if (existingIds.add(item.row.id)) merged.add(item)
                }
                _signals.value = merged
                _signalsTotalCount.value = page.totalCount
                _hasMoreSignals.value = page.hasMore
            } finally {
                _isLoadingMoreSignals.value = false
            }
        }
    }

    fun hydrateSignalDetail(signalId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            val full = repo.getSignalEnriched(signalId) ?: return@launch
            _hydratedSignalDetails.value = _hydratedSignalDetails.value + (signalId to full)
        }
    }

    fun toggleSelectSignal(id: Long) {
        val s = _selectedSignalIds.value.toMutableSet()
        if (!s.add(id)) s.remove(id)
        _selectedSignalIds.value = s
    }

    fun selectAllFiltered() {
        _selectedSignalIds.value = _signals.value.map { it.row.id }.toSet()
    }

    fun clearSelection() {
        _selectedSignalIds.value = emptySet()
    }

    fun loadChart(signalId: Long, forceVerify: Boolean = false) = viewModelScope.launch(Dispatchers.IO) {
        _isBusy.value = true
        try {
            if (forceVerify) {
                val res = repo.verificationService.processSignal(signalId, "manual")
                _statusMessage.value = "Signal #$signalId → ${res.status}: ${res.detail}"
            }
            val data = repo.getSignalChart(signalId, refresh = forceVerify)
            if (data != null) {
                _charts.value = _charts.value + (signalId to data)
            }
            val full = repo.getSignalEnriched(signalId)
            if (full != null) {
                _hydratedSignalDetails.value = _hydratedSignalDetails.value + (signalId to full)
            }
            val expiries = repo.getAvailableExpiriesForSignal(signalId)
            _signalExpiries.value = _signalExpiries.value + (signalId to expiries)
            if (forceVerify) {
                refreshSignals()
                refreshOverview()
            }
        } catch (e: Exception) {
            _statusMessage.value = "Chart error: ${e.message}"
        } finally {
            _isBusy.value = false
        }
    }

    fun selectSignalExpiry(signalId: Long, option: ContractExpiryOption) = viewModelScope.launch(Dispatchers.IO) {
        _isBusy.value = true
        try {
            val chart = repo.selectContractExpiryForSignal(
                signalId = signalId,
                expiryIso = option.expiryDate,
                contractSymbol = option.contractSymbol,
                provider = option.provider,
                reverify = true
            )
            if (chart != null) {
                _charts.value = _charts.value + (signalId to chart)
            }
            val expiries = repo.getAvailableExpiriesForSignal(signalId)
            _signalExpiries.value = _signalExpiries.value + (signalId to expiries)
            refreshSignals()
            refreshOverview()
            _statusMessage.value = "Signal #$signalId switched to ${option.tradingSymbol} (${option.expiryDate})"
        } catch (e: Exception) {
            _statusMessage.value = "Expiry switch failed: ${e.message}"
        } finally {
            _isBusy.value = false
        }
    }

    fun selectSignalOilFeed(signalId: Long, feedId: String) = viewModelScope.launch(Dispatchers.IO) {
        _isBusy.value = true
        try {
            val chart = repo.selectOilFeedForSignal(
                signalId = signalId,
                oilFeed = feedId,
                reverify = true
            )
            if (chart != null) {
                _charts.value = _charts.value + (signalId to chart)
            }
            val full = repo.getSignalEnriched(signalId, leanListMode = false)
            if (full != null) {
                _hydratedSignalDetails.value = _hydratedSignalDetails.value + (signalId to full)
            }
            refreshSignals()
            refreshOverview()
            val label = com.example.data.repository.VerificationService.oilFeedDisplayLabel(feedId) ?: "Default (Auto USOIL)"
            _statusMessage.value = "Signal #$signalId switched to $label"
        } catch (e: Exception) {
            _statusMessage.value = "Crude oil feed switch failed: ${e.message}"
        } finally {
            _isBusy.value = false
        }
    }

    fun setDefaultOilFeed(feedId: String) = viewModelScope.launch(Dispatchers.IO) {
        try {
            val saved = repo.setDefaultOilFeed(feedId)
            _settings.value = repo.getSettings()
            val label = com.example.data.repository.VerificationService.oilFeedDisplayLabel(saved) ?: "Default (Auto USOIL)"
            _statusMessage.value = "Future oil signals will use $label"
        } catch (e: Exception) {
            _statusMessage.value = "Default oil feed update failed: ${e.message}"
        }
    }

    fun refreshMultiStrikeCandidates() = viewModelScope.launch(Dispatchers.IO) {
        val ch = _multiStrikeChannel.value
        val dt = _multiStrikeDate.value
        val allOptions = repo.getMultiStrikeCandidateSignals()
        _multiStrikeChannels.value = allOptions
            .mapNotNull { it.row.channel?.takeIf { c -> c.isNotBlank() } }
            .distinct()
            .sorted()
        val filtered = if (ch.isBlank() && dt.isBlank()) {
            allOptions
        } else {
            repo.getMultiStrikeCandidateSignals(channel = ch, dateIso = dt)
        }
        _multiStrikeCandidates.value = filtered
        val curId = _multiStrikeSelectedSignalId.value
        if (curId != null && filtered.none { it.row.id == curId }) {
            _multiStrikeSelectedSignalId.value = filtered.firstOrNull()?.row?.id
            _multiStrikeOverrides.value = emptyMap()
        } else if (curId == null && filtered.isNotEmpty()) {
            _multiStrikeSelectedSignalId.value = filtered.first().row.id
        }
        _multiStrikeSelectedSignalId.value?.let { sid ->
            runMultiStrikeComparisonInternal(sid, fetchMissing = false)
        } ?: run { _multiStrikeSetup.value = null }
    }

    fun selectMultiStrikeChannel(channel: String) {
        _multiStrikeChannel.value = channel
        refreshMultiStrikeCandidates()
    }

    fun selectMultiStrikeDate(dateIso: String) {
        _multiStrikeDate.value = dateIso
        refreshMultiStrikeCandidates()
    }

    fun selectMultiStrikeSignal(signalId: Long) = viewModelScope.launch(Dispatchers.IO) {
        _multiStrikeSelectedSignalId.value = signalId
        _multiStrikeOverrides.value = emptyMap()
        runMultiStrikeComparisonInternal(signalId, fetchMissing = false)
    }

    fun overrideMultiStrikeBucket(bucketCode: String, newStrike: Double) = viewModelScope.launch(Dispatchers.IO) {
        val sid = _multiStrikeSelectedSignalId.value ?: return@launch
        val setup = _multiStrikeSetup.value
        if (setup != null && !setup.canEditStrikes) {
            _statusMessage.value = setup.expiredNotice ?: "Contract expired — strike changes locked."
            return@launch
        }
        _multiStrikeOverrides.value = _multiStrikeOverrides.value + (bucketCode to newStrike)
        runMultiStrikeComparisonInternal(sid, fetchMissing = false)
    }

    fun resetMultiStrikeOverrides() = viewModelScope.launch(Dispatchers.IO) {
        val sid = _multiStrikeSelectedSignalId.value ?: return@launch
        _multiStrikeOverrides.value = emptyMap()
        runMultiStrikeComparisonInternal(sid, fetchMissing = false)
    }

    fun runMultiStrikeComparison(fetchMissingPreExpiry: Boolean = true) = viewModelScope.launch(Dispatchers.IO) {
        val sid = _multiStrikeSelectedSignalId.value ?: return@launch
        runMultiStrikeComparisonInternal(sid, fetchMissing = fetchMissingPreExpiry)
    }

    private suspend fun runMultiStrikeComparisonInternal(signalId: Long, fetchMissing: Boolean) {
        _multiStrikeBusy.value = true
        try {
            val res = repo.compareMultiStrikeSignal(
                signalId = signalId,
                overrides = _multiStrikeOverrides.value,
                fetchMissingPreExpiry = fetchMissing
            )
            _multiStrikeSetup.value = res
            if (res?.expiredNotice != null && fetchMissing) {
                _statusMessage.value = res.expiredNotice
            }
        } catch (e: Exception) {
            _statusMessage.value = "Multi-strike compare error: ${e.message}"
        } finally {
            _multiStrikeBusy.value = false
        }
    }

    fun processSelectedSignals() = viewModelScope.launch(Dispatchers.IO) {
        val ids = _selectedSignalIds.value.toList()
        if (ids.isEmpty()) {
            _statusMessage.value = "Select at least one signal to process."
            return@launch
        }
        _isBusy.value = true
        try {
            val res = repo.verificationService.processSignalsBatch(ids, "manual", emitProgress = true)
            _selectedSignalIds.value = emptySet()
            _statusMessage.value = "Processed ${res.size} signal(s)."
            refreshSignals()
            refreshOverview()
        } catch (e: Exception) {
            _statusMessage.value = "Process error: ${e.message}"
        } finally {
            _isBusy.value = false
        }
    }

    fun reparseSelectedSignals() = viewModelScope.launch(Dispatchers.IO) {
        val ids = _selectedSignalIds.value.toList()
        if (ids.isEmpty()) return@launch
        _isBusy.value = true
        try {
            val res = repo.reparseSignalsBatch(ids, "batch_reparse", emitProgress = true)
            _statusMessage.value = "Re-parsed ${res.size} signal(s)."
            refreshSignals()
            refreshOverview()
        } finally {
            _isBusy.value = false
        }
    }

    fun deleteSelectedSignals() = viewModelScope.launch(Dispatchers.IO) {
        val ids = _selectedSignalIds.value.toList()
        if (ids.isEmpty()) return@launch
        val deleted = repo.deleteSignals(ids)
        _selectedSignalIds.value = emptySet()
        _statusMessage.value = "Deleted $deleted signal(s)."
        refreshSignals()
        refreshOverview()
    }

    fun deleteSignal(id: Long) = viewModelScope.launch(Dispatchers.IO) {
        repo.deleteSignal(id)
        _selectedSignalIds.value = _selectedSignalIds.value - id
        if (_inboxState.value.previewSignalId == id) {
            closeInboxPreview()
        }
        _statusMessage.value = "Deleted signal #$id."
        refreshSignals()
        refreshOverview()
        refreshActiveInboxIfLoaded()
    }

    fun reparseSingleSignal(id: Long) = viewModelScope.launch(Dispatchers.IO) {
        repo.reparseSignal(id, "manual_reparse")
        _statusMessage.value = "Re-parsed signal #$id."
        refreshSignals()
    }

    fun saveManualSignalEdit(
        id: Long,
        edit: SignalEditPayload,
        verifyImmediately: Boolean = false,
        learnFormat: QuickFixLearnRequest? = null
    ) = viewModelScope.launch(Dispatchers.IO) {
        _isBusy.value = true
        var learnedTemplateId: Long? = null
        var learnedTemplateName: String? = null
        try {
            val outcome = repo.updateSignalWithResult(id, edit)
            if (learnFormat != null) {
                val learned = repo.learnFormatFromQuickFix(
                    signalId = id,
                    edit = edit,
                    templateName = learnFormat.templateName,
                    scope = learnFormat.scope,
                    offsetMode = learnFormat.offsetMode,
                    reparseMatchingNow = false,
                    aiHints = learnFormat.aiHints
                )
                if (learned != null) {
                    learnedTemplateId = learned.template.id
                    learnedTemplateName = learned.template.name
                }
            }
            val rrPart = outcome.forexRrNote?.let { " • $it" } ?: ""
            val learnPart = learnedTemplateName?.let { " • Learned '$it'" } ?: ""
            _statusMessage.value = if (verifyImmediately) {
                "Saved #$id$rrPart$learnPart — verifying in background..."
            } else {
                "Saved manual correction for signal #$id.$rrPart$learnPart"
            }
            refreshSignals()
            refreshOverview()
        } catch (e: Exception) {
            _statusMessage.value = "Save error for #$id: ${e.message}"
            return@launch
        } finally {
            _isBusy.value = false
        }

        // Run heavy batch re-parse & live broker verification asynchronously so UI never blocks
        if (learnedTemplateId != null || verifyImmediately) {
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    var extra = ""
                    if (learnedTemplateId != null) {
                        val (_, fixed) = repo.reparseScopeForTemplate(learnedTemplateId)
                        refreshFormatTemplates()
                        if (fixed > 0) {
                            extra += " • Auto-fixed $fixed matching signal(s)"
                        }
                    }
                    if (verifyImmediately) {
                        val res = repo.verificationService.processSignal(id, "manual")
                        val chart = repo.getSignalChart(id)
                        if (chart != null) {
                            _charts.value = _charts.value + (id to chart)
                        }
                        _statusMessage.value = "Verified #$id → ${res.status}$extra"
                    } else if (extra.isNotEmpty()) {
                        _statusMessage.value = "Learned '$learnedTemplateName'$extra"
                    }
                    refreshSignals()
                    refreshOverview()
                    refreshNotifications()
                } catch (e: Exception) {
                    _statusMessage.value = "Background verify error for #$id: ${e.message}"
                }
            }
        }
    }

    fun refreshFormatTemplates() = viewModelScope.launch(Dispatchers.IO) {
        _formatTemplates.value = repo.formatTemplates.listTemplates()
        _aiAvailability.value = repo.formatTemplates.getAiAvailability()
        _needsReviewSamples.value = repo.formatTemplates.getRecentNeedsReviewSamples(50)
        val (_, byCat) = repo.getChannelsByCategoryMap()
        _channelsByCategory.value = byCat
    }

    fun setDefaultAiProvider(mode: String) = viewModelScope.launch(Dispatchers.IO) {
        repo.formatTemplates.setDefaultAiProvider(mode)
        _aiAvailability.value = repo.formatTemplates.getAiAvailability()
    }

    fun saveLocalAiProvider(
        provider: String,
        apiKey: String? = null,
        clearApiKey: Boolean = false,
        model: String? = null,
        baseUrl: String? = null,
        enabled: Boolean? = null
    ) = viewModelScope.launch(Dispatchers.IO) {
        _isBusy.value = true
        try {
            val updated = repo.formatTemplates.saveLocalAiProviderConfig(
                provider = provider,
                apiKey = apiKey,
                clearApiKey = clearApiKey,
                model = model,
                baseUrl = baseUrl,
                enabled = enabled
            )
            _aiAvailability.value = updated
            refreshIntegrations()
            val niceName = when (provider) {
                "gemini_ai" -> "Gemini Device Key"
                "groq_ai" -> "Groq API"
                "local_llm" -> "Local / LAN LLM"
                else -> provider
            }
            _statusMessage.value = if (clearApiKey) "Cleared saved key for $niceName." else "Saved $niceName settings securely on device."
        } catch (e: Exception) {
            _statusMessage.value = "AI provider save error: ${e.message}"
        } finally {
            _isBusy.value = false
        }
    }

    fun testLocalAiProvider(provider: String) = viewModelScope.launch(Dispatchers.IO) {
        _isBusy.value = true
        try {
            val res = repo.formatTemplates.testAiProvider(provider)
            _statusMessage.value = if (res.ok) {
                "AI Test OK (${res.provider}): ${res.detail}"
            } else {
                "AI Test failed (${res.provider}): ${res.detail}"
            }
        } catch (e: Exception) {
            _statusMessage.value = "AI Test error: ${e.message}"
        } finally {
            _isBusy.value = false
        }
    }

    fun clearFormatAiState() {
        _formatAiState.value = FormatAiUiState.Idle
    }

    fun previewParse(message: String, category: String, channel: String = "") = viewModelScope.launch(Dispatchers.IO) {
        val local = repo.formatTemplates.analyzeLocally(
            rawMessage = message,
            category = category,
            channel = channel
        )
        _parsePreview.value = local.currentParsed
        _parsePreviewSource.value = if (local.matchedTemplateName != null) {
            "Matched custom format '${local.matchedTemplateName}' (${local.matchedTemplateScope})"
        } else {
            "Built-in SignalParser"
        }
    }

    fun buildLocalTemplateDraft(
        message: String,
        category: String,
        channel: String,
        expected: ExpectedSignalFields,
        preferOverBuiltin: Boolean = true
    ) = viewModelScope.launch(Dispatchers.IO) {
        val local = repo.formatTemplates.analyzeLocally(
            rawMessage = message,
            category = category,
            channel = channel,
            expectedFields = expected,
            preferOverBuiltin = preferOverBuiltin
        )
        _parsePreview.value = local.currentParsed
        _parsePreviewSource.value = if (local.matchedTemplateName != null) {
            "Matched custom format '${local.matchedTemplateName}' (${local.matchedTemplateScope})"
        } else {
            "Built-in SignalParser"
        }
        _formatDraft.value = local.draft
    }

    fun analyzeFormatWithAi(
        message: String,
        category: String,
        channel: String,
        providerMode: String
    ) = viewModelScope.launch(Dispatchers.IO) {
        val label = when (providerMode) {
            "gemini" -> "Gemini AI"
            "gemini_direct" -> "Gemini Direct"
            "groq" -> "Groq AI"
            "groq_first" -> "Groq → Auto"
            "local_llm" -> "Local / LAN LLM"
            "on_device" -> "Offline Smart"
            else -> "Smart Auto"
        }
        _formatAiState.value = FormatAiUiState.Loading(label)
        try {
            val res = repo.formatTemplates.analyzeWithAi(
                rawMessage = message,
                category = category,
                channel = channel,
                providerOverride = providerMode
            )
            _formatDraft.value = res.draft
            _formatAiState.value = FormatAiUiState.Success(res)
            val providerDisplay = when (res.providerUsed) {
                "groq_ai" -> "Groq"
                "gemini_direct" -> "Gemini Direct"
                "local_llm" -> "Local LLM"
                "on_device_smart" -> "Offline Smart"
                else -> "Gemini AI"
            }
            _statusMessage.value = "Analyzed via $providerDisplay (${res.modelUsed}). Review & save!"
        } catch (e: TimeoutCancellationException) {
            Log.e("MainViewModel", "AI format analysis timed out", e)
            _formatAiState.value = FormatAiUiState.Error("AI analysis timed out. Try switching to 'Offline Smart' or another provider.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("MainViewModel", "AI format analysis failed", e)
            _formatAiState.value = FormatAiUiState.Error(e.localizedMessage ?: "AI analysis failed.")
        }
    }

    fun saveFormatTemplate(
        editId: Long?,
        name: String,
        scope: String,
        channelName: String,
        category: String,
        sampleMessage: String,
        expected: ExpectedSignalFields,
        source: String,
        preferOverBuiltin: Boolean = true,
        existingRuleSpecOverride: FormatTemplateRuleSpec? = null
    ) = viewModelScope.launch(Dispatchers.IO) {
        _isBusy.value = true
        try {
            val draft = CustomFormatTemplateEngine.learnFromExample(
                rawMessage = sampleMessage,
                expected = expected,
                category = category,
                channel = channelName,
                preferOverBuiltin = preferOverBuiltin
            )
            val ruleSpec = existingRuleSpecOverride ?: draft.ruleSpec
            val res = repo.saveFormatTemplateAndReparse(
                id = editId,
                name = name.trim().ifBlank { draft.suggestedName },
                scope = scope,
                channelName = channelName,
                category = category,
                source = source,
                sampleMessage = sampleMessage,
                ruleSpec = ruleSpec,
                explanation = draft.explanation,
                reparseMatchingNow = true
            )
            _formatDraft.value = draft
            _statusMessage.value = "Saved '${res.template.name}' (${res.template.scope}) • Auto-fixed ${res.fixedCount} Needs-Review signal(s)"
            refreshFormatTemplates()
            refreshSignals()
            refreshOverview()
        } catch (e: Exception) {
            _statusMessage.value = "Failed to save template: ${e.message}"
        } finally {
            _isBusy.value = false
        }
    }

    fun toggleFormatTemplate(id: Long, enabled: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        repo.formatTemplates.toggleTemplateEnabled(id, enabled)
        refreshFormatTemplates()
    }

    fun reparseFormatTemplateScope(id: Long) = viewModelScope.launch(Dispatchers.IO) {
        _isBusy.value = true
        try {
            val (checked, fixed) = repo.reparseScopeForTemplate(id)
            _statusMessage.value = "Re-parsed $checked Needs-Review signal(s) in scope • Fixed $fixed"
            refreshSignals()
            refreshOverview()
            refreshFormatTemplates()
        } finally {
            _isBusy.value = false
        }
    }

    fun deleteFormatTemplate(id: Long) = viewModelScope.launch(Dispatchers.IO) {
        repo.formatTemplates.deleteTemplate(id)
        _statusMessage.value = "Deleted custom format template #$id."
        refreshFormatTemplates()
    }

    fun importManualSignal(channel: String, category: String, message: String) = viewModelScope.launch(Dispatchers.IO) {
        val now = com.example.util.TimeUtils.utcNowIso()
        val row = SourceNotificationRow(
            receivedAt = now,
            notificationTime = now,
            sourceApp = "ManualEntry",
            packageName = app.packageName,
            channel = channel.ifBlank { "Manual" },
            category = category.ifBlank { "Crypto" },
            title = channel.ifBlank { "Manual" },
            message = message,
            notificationId = "manual-${System.currentTimeMillis()}",
            deliveryId = ""
        )
        val (_, st) = repo.ingestionService.ingest(row)
        _statusMessage.value = if (st == "imported") "Signal imported and parsed." else "Duplicate notification skipped."
        refreshOverview()
        refreshSignals()
        refreshNotifications()
    }

    fun updateNotificationFilter(transform: (NotificationFilterState) -> NotificationFilterState) {
        _notifFilter.value = transform(_notifFilter.value)
        refreshNotifications()
    }

    fun refreshNotifications() = viewModelScope.launch(Dispatchers.IO) {
        val f = _notifFilter.value
        _notifications.value = repo.getNotifications(
            limit = f.limit,
            category = f.category,
            channel = f.channel,
            parsingStatus = f.parsingStatus,
            notificationFilter = f.notificationFilter
        )
        _syncLogs.value = repo.db.coreDao().getSyncLogs()
    }

    fun refreshIntegrations() = viewModelScope.launch(Dispatchers.IO) {
        _integrations.value = repo.db.coreDao().getAllIntegrations()
        _integrationSecretFields.value = SignalRepository.SUPPORTED_PROVIDERS.associateWith { prov ->
            repo.secretStore.getProviderSecretFieldNames(prov).toSet()
        }
    }

    fun saveIntegration(provider: String, config: JSONObject, secrets: Map<String, String>) = viewModelScope.launch(Dispatchers.IO) {
        try {
            repo.saveIntegration(provider, config.toString(), secrets)
            _statusMessage.value = "Saved $provider configuration (secrets encrypted in Keystore)."
            refreshIntegrations()
            refreshApiHealth()
        } catch (e: Exception) {
            _statusMessage.value = "Error: ${e.message}"
        }
    }

    fun clearBackupCredentials(provider: String) = viewModelScope.launch(Dispatchers.IO) {
        try {
            repo.clearBackupCredentials(provider)
            _statusMessage.value = "Cleared $provider backup API credentials."
            refreshIntegrations()
            refreshApiHealth()
        } catch (e: Exception) {
            _statusMessage.value = "Error: ${e.message}"
        }
    }

    fun syncGoogleSheetsNow() = viewModelScope.launch(Dispatchers.IO) {
        _isBusy.value = true
        try {
            val res = repo.syncClient.syncGoogleSheets()
            _statusMessage.value = "Sync ${res.status}: ${res.imported} imported, ${res.duplicates} dup, ${res.failed} failed — ${res.detail}"
            refreshOverview()
            refreshSignals()
            refreshNotifications()
        } finally {
            _isBusy.value = false
        }
    }

    fun testBinance() = viewModelScope.launch(Dispatchers.IO) {
        _isBusy.value = true
        try {
            val (cnt, msg) = repo.testBinance()
            _statusMessage.value = "Binance OK ($cnt candles): $msg"
        } catch (e: Exception) {
            _statusMessage.value = "Binance error: ${e.message}"
        } finally {
            _isBusy.value = false
        }
    }

    fun testTwelveData(slot: String = "primary") = viewModelScope.launch(Dispatchers.IO) {
        _isBusy.value = true
        try {
            val (cnt, credits, usedSlot) = repo.testTwelveData(slot)
            _statusMessage.value = "Twelve Data ($usedSlot) OK: $cnt candles fetched (${credits.toInt()} credit)."
            refreshIntegrations()
            refreshApiHealth()
        } catch (e: Exception) {
            _statusMessage.value = "Twelve Data ($slot) error: ${e.message}"
        } finally {
            _isBusy.value = false
        }
    }

    fun testAngelOne(slot: String = "primary") = viewModelScope.launch(Dispatchers.IO) {
        _isBusy.value = true
        try {
            val at = repo.testAngelOne(slot)
            _statusMessage.value = "Angel One ($slot) authenticated at $at"
            refreshIntegrations()
            refreshApiHealth()
        } catch (e: Exception) {
            _statusMessage.value = "Angel One ($slot) error: ${e.message}"
        } finally {
            _isBusy.value = false
        }
    }

    fun refreshAngelMaster() = viewModelScope.launch(Dispatchers.IO) {
        _isBusy.value = true
        try {
            val count = repo.refreshAngelInstrumentMaster()
            _statusMessage.value = "Angel One master refreshed: $count contracts."
        } catch (e: Exception) {
            _statusMessage.value = "Master refresh error: ${e.message}"
        } finally {
            _isBusy.value = false
        }
    }

    fun generateFyersToken(slot: String = "primary") = viewModelScope.launch(Dispatchers.IO) {
        _isBusy.value = true
        try {
            val (usedSlot, generatedAt) = repo.generateFyersToken(slot)
            _statusMessage.value = "FYERS ($usedSlot) daily token generated at $generatedAt"
            refreshIntegrations()
            refreshApiHealth()
        } catch (e: Exception) {
            _statusMessage.value = "FYERS ($slot) token error: ${e.message}"
        } finally {
            _isBusy.value = false
        }
    }

    fun prepareFyersWebViewLogin(
        slot: String = "primary",
        pendingConfig: JSONObject? = null,
        pendingSecrets: Map<String, String> = emptyMap(),
        onReady: (loginUrl: String, redirectUri: String) -> Unit
    ) = viewModelScope.launch(Dispatchers.IO) {
        try {
            if (pendingSecrets.isNotEmpty() || (pendingConfig != null && pendingConfig.length() > 0)) {
                repo.saveIntegration("fyers", (pendingConfig ?: JSONObject()).toString(), pendingSecrets)
                refreshIntegrations()
            }
            val (loginUrl, redirectUri) = repo.getFyersLoginUrl(slot)
            withContext(Dispatchers.Main) {
                onReady(loginUrl, redirectUri)
            }
        } catch (e: Exception) {
            _statusMessage.value = "FYERS login URL error: ${e.message}"
        }
    }

    fun exchangeFyersAuthCode(authCodeOrRedirectUrl: String, slot: String = "primary") = viewModelScope.launch(Dispatchers.IO) {
        _isBusy.value = true
        try {
            val (usedSlot, generatedAt) = repo.exchangeFyersAuthCode(authCodeOrRedirectUrl, slot)
            _statusMessage.value = "FYERS ($usedSlot) daily token saved via auth_code at $generatedAt"
            refreshIntegrations()
            refreshApiHealth()
        } catch (e: Exception) {
            _statusMessage.value = "FYERS ($slot) auth_code exchange error: ${e.message}"
        } finally {
            _isBusy.value = false
        }
    }

    fun reportFyersLoginError(message: String) {
        _statusMessage.value = message
    }

    fun testFyers(slot: String = "primary") = viewModelScope.launch(Dispatchers.IO) {
        _isBusy.value = true
        try {
            val (cnt, testedAt, usedSlot) = repo.testFyers(slot)
            _statusMessage.value = "FYERS ($usedSlot) OK ($cnt candles) at $testedAt"
            refreshIntegrations()
            refreshApiHealth()
        } catch (e: Exception) {
            _statusMessage.value = "FYERS ($slot) error: ${e.message}"
        } finally {
            _isBusy.value = false
        }
    }

    fun refreshFyersMaster() = viewModelScope.launch(Dispatchers.IO) {
        _isBusy.value = true
        try {
            val count = repo.refreshFyersSymbolMaster()
            _statusMessage.value = "FYERS symbol master refreshed: $count contracts."
        } catch (e: Exception) {
            _statusMessage.value = "FYERS master refresh error: ${e.message}"
        } finally {
            _isBusy.value = false
        }
    }

    fun updateAnalyticsFilter(transform: (AnalyticsFilterState) -> AnalyticsFilterState) {
        _analyticsFilter.value = transform(_analyticsFilter.value)
        refreshAnalytics()
    }

    fun refreshAnalytics() = viewModelScope.launch(Dispatchers.IO) {
        val f = _analyticsFilter.value
        val (_, chans) = repo.getFilters(f.category)
        _analyticsChannels.value = chans
        val chItems = repo.getAvailableChannelItems()
        _availableChannelItems.value = chItems
        _availableChannels.value = chItems.map { it.channel }
        val groups = repo.listChannelGroups()
        _channelGroups.value = groups
        val effectiveGroupId = f.groupId?.takeIf { gid -> groups.any { it.id == gid } }
        if (effectiveGroupId != f.groupId) {
            _analyticsFilter.value = f.copy(groupId = null)
        }
        val (dFrom, dTo) = resolveDateWindow(f.datePreset, f.dateFrom, f.dateTo)
        _analytics.value = repo.getChannelAnalytics()
        _groupAnalytics.value = repo.getChannelGroupAnalytics(
            groupId = effectiveGroupId,
            category = f.category,
            dateFrom = dFrom,
            dateTo = dTo,
            verificationStatus = f.verificationStatus,
            pnlBasis = f.pnlBasis,
            entryMode = f.entryMode,
            executionMode = f.executionMode
        )
        _filteredAnalytics.value = repo.getFilteredChannelAnalytics(
            category = f.category,
            channel = f.channel,
            dateFrom = dFrom,
            dateTo = dTo,
            pnlBasis = f.pnlBasis,
            groupId = effectiveGroupId,
            verificationStatus = f.verificationStatus,
            entryMode = f.entryMode,
            executionMode = f.executionMode
        )
    }

    fun saveChannelGroup(
        groupId: Long?,
        name: String,
        description: String,
        channels: List<String>
    ) = viewModelScope.launch(Dispatchers.IO) {
        _isBusy.value = true
        try {
            if (groupId == null) {
                val created = repo.createChannelGroup(name, description, channels)
                _statusMessage.value = "Created group '${created.name}' (${created.memberCount} channels)."
            } else {
                val updated = repo.renameChannelGroup(groupId, name, description)
                val synced = repo.setGroupChannels(groupId, channels)
                _statusMessage.value = "Saved '${updated.name}' (${synced.memberCount} channels)."
            }
            refreshAnalytics()
        } catch (e: Exception) {
            _statusMessage.value = "Group error: ${e.message}"
        } finally {
            _isBusy.value = false
        }
    }

    fun deleteChannelGroup(groupId: Long) = viewModelScope.launch(Dispatchers.IO) {
        _isBusy.value = true
        try {
            val ok = repo.deleteChannelGroup(groupId)
            if (_analyticsFilter.value.groupId == groupId) {
                _analyticsFilter.value = _analyticsFilter.value.copy(groupId = null)
            }
            _statusMessage.value = if (ok) "Deleted channel group (signal history preserved)." else "Channel group not found."
            refreshAnalytics()
        } catch (e: Exception) {
            _statusMessage.value = "Delete group error: ${e.message}"
        } finally {
            _isBusy.value = false
        }
    }

    fun removeChannelFromGroup(groupId: Long, channel: String) = viewModelScope.launch(Dispatchers.IO) {
        try {
            val updated = repo.removeChannelsFromGroup(groupId, listOf(channel))
            _statusMessage.value = "Removed '$channel' from '${updated.name}'."
            refreshAnalytics()
        } catch (e: Exception) {
            _statusMessage.value = "Error: ${e.message}"
        }
    }

    fun bulkAssignChannelsToGroups(channels: List<String>, groupIds: List<Long>) = viewModelScope.launch(Dispatchers.IO) {
        try {
            val count = repo.assignChannelsToGroups(channels, groupIds)
            _statusMessage.value = "Assigned ${channels.size} channel(s) across $count group(s)."
            refreshAnalytics()
        } catch (e: Exception) {
            _statusMessage.value = "Bulk assign error: ${e.message}"
        }
    }

    fun refreshApiHealth() = viewModelScope.launch(Dispatchers.IO) {
        _apiHealth.value = repo.getApiHealthSummary()
    }

    fun refreshMarketData() = viewModelScope.launch(Dispatchers.IO) {
        _marketCoverage.value = repo.db.marketDao().getMarketCoverage()
        _twelveUsage.value = repo.getTwelveDataUsage()
        _apiHealth.value = repo.getApiHealthSummary()
    }

    fun downloadCandles(provider: String, symbol: String, exchange: String, interval: String, startIso: String, endIso: String) =
        viewModelScope.launch(Dispatchers.IO) {
            _isBusy.value = true
            try {
                when (provider) {
                    "binance" -> {
                        val (f, s) = repo.fetchManualBinanceCandles(symbol, interval, startIso, endIso)
                        _statusMessage.value = "Binance: fetched $f candles, stored $s new."
                    }
                    "twelve_data" -> {
                        val (f, s, cr) = repo.fetchManualTwelveDataCandles(symbol, interval, startIso, endIso)
                        _statusMessage.value = "Twelve Data: fetched $f, stored $s ($cr credits)."
                    }
                    "angel_one" -> {
                        val (f, s) = repo.fetchManualAngelCandles(exchange, symbol, interval, startIso, endIso)
                        _statusMessage.value = "Angel One: fetched $f candles, stored $s new."
                    }
                    "fyers" -> {
                        val (f, s) = repo.fetchManualFyersCandles(symbol, interval, startIso, endIso)
                        _statusMessage.value = "FYERS: fetched $f candles, stored $s new."
                    }
                }
                refreshMarketData()
            } catch (e: Exception) {
                _statusMessage.value = "Download failed: ${e.message}"
            } finally {
                _isBusy.value = false
            }
        }

    fun deleteCache(provider: String, symbol: String) = viewModelScope.launch(Dispatchers.IO) {
        val del = repo.deleteMarketCache(provider, symbol)
        _statusMessage.value = "Deleted $del cached candles for $provider:$symbol."
        refreshMarketData()
    }

    fun searchInstruments(q: String, exchange: String) = viewModelScope.launch(Dispatchers.IO) {
        _instrumentResults.value = repo.searchAngelInstruments(q, exchange)
    }

    fun refreshSettings() = viewModelScope.launch(Dispatchers.IO) {
        _settings.value = repo.getSettings()
        _defaultSlRules.value = repo.getDefaultSlRulesWithRecordedSymbols()
    }

    fun saveSettings(values: Map<String, String>) = viewModelScope.launch(Dispatchers.IO) {
        repo.saveSettings(values)
        val reconciled = container.verificationService.reconcileStaleSchedules()
        _settings.value = repo.getSettings()
        refreshSignals()
        refreshOverview()
        _statusMessage.value = if (reconciled > 0) {
            "Settings saved — $reconciled schedule(s) updated."
        } else {
            "Settings saved."
        }
    }

    fun saveDefaultSlRules(rules: Map<String, DefaultSlCategoryRule>) = viewModelScope.launch(Dispatchers.IO) {
        repo.saveDefaultSlRules(rules)
        _defaultSlRules.value = repo.getDefaultSlRulesWithRecordedSymbols()
        _statusMessage.value = "Default SL, TP1–TP3, and position sizing rules saved."
    }

    fun applyDefaultSlMissing() = viewModelScope.launch(Dispatchers.IO) {
        val (checked, updated) = repo.applyDefaultRulesToMissing()
        _statusMessage.value = "Checked $checked signals — updated $updated with defaults."
        refreshSignals()
    }

    fun refreshSystemLogs() = viewModelScope.launch(Dispatchers.IO) {
        _systemLogs.value = repo.db.coreDao().getRecentSystemLogs()
    }

    fun exportCsvToCache(
        kind: String,
        provider: String = "",
        symbol: String = "",
        interval: String = "",
        onReady: (File) -> Unit
    ) = viewModelScope.launch(Dispatchers.IO) {
        try {
            val (filename, csv) = repo.exportCsv(kind, provider, symbol, interval)
            val dir = File(app.cacheDir, "exports").apply { mkdirs() }
            val file = File(dir, filename)
            file.writeText(csv)
            withContext(Dispatchers.Main) { onReady(file) }
            _statusMessage.value = "Exported $filename"
        } catch (e: Exception) {
            _statusMessage.value = "Export error: ${e.message}"
        }
    }

    fun createBackup() = viewModelScope.launch(Dispatchers.IO) {
        try {
            val (_, detail) = repo.createLocalBackup()
            _statusMessage.value = detail
            refreshSystemLogs()
        } catch (e: Exception) {
            _statusMessage.value = "Backup failed: ${e.message}"
        }
    }

    fun createBackupAndReady(onReady: (File) -> Unit) = viewModelScope.launch(Dispatchers.IO) {
        try {
            val (file, _, detail) = repo.createLocalBackupFile()
            _statusMessage.value = detail
            refreshSystemLogs()
            withContext(Dispatchers.Main) { onReady(file) }
        } catch (e: Exception) {
            _statusMessage.value = "Backup failed: ${e.message}"
        }
    }

    fun importLegacySqlite(uri: Uri) = viewModelScope.launch(Dispatchers.IO) {
        _isBusy.value = true
        try {
            val report = container.legacyImporter.importFromUri(uri)
            _legacyImportReport.value = report
            _statusMessage.value = report.message
            if (report.success) refreshAll()
        } finally {
            _isBusy.value = false
        }
    }

    fun refreshLanNetwork(): LanNetworkSnapshot {
        val snap = NetworkUtils.getLanNetworkSnapshot(app)
        _lanNetwork.value = snap
        _lanIp.value = snap.primaryIp
        return snap
    }

    fun ensureServiceAutoStarted() = viewModelScope.launch(Dispatchers.IO) {
        container.db.initializeDefaults()
        SignalProcessingService.ensureRunningIfConfigured(app, container.db)
        refreshSettings()
    }

    fun updateServiceState(dedicated: Boolean, lanEnabled: Boolean, port: Int) {
        val safePort = port.coerceIn(1024, 65535)
        viewModelScope.launch(Dispatchers.IO) {
            repo.saveSettings(
                mapOf(
                    "dedicated_processing_enabled" to dedicated.toString(),
                    "lan_dashboard_enabled" to lanEnabled.toString(),
                    "lan_port" to safePort.toString()
                )
            )
            refreshSettings()
        }
        refreshLanNetwork()
        SignalProcessingService.startOrUpdate(app, dedicated, lanEnabled, safePort)
    }

    fun rotateLanToken() {
        _lanToken.value = container.lanAuthManager.rotateBearerToken()
        _statusMessage.value = "Access token rotated. Active LAN browser sessions must re-pair."
    }

    fun refreshBackgroundHealth() = viewModelScope.launch(Dispatchers.IO) {
        container.backgroundHealthTracker.refreshNow()
    }

    fun clearBackgroundHealthHistory() = viewModelScope.launch(Dispatchers.IO) {
        container.backgroundHealthTracker.clearHistory()
        _statusMessage.value = "Background activity uptime history cleared."
    }

    fun focusSignalInSignals(signalId: Long, channel: String = "", category: String = "") {
        _focusedSignalId.value = signalId
        updateSignalFilter {
            SignalFilterState(
                category = category,
                channel = channel,
                notificationFilter = "all"
            )
        }
    }

    fun clearFocusedSignalId() {
        _focusedSignalId.value = null
    }

    private fun computeFilteredInboxChannels(
        allChannels: List<InboxChannelItem>,
        category: String,
        query: String
    ): List<InboxChannelItem> {
        val byCat = if (category.isBlank()) {
            allChannels
        } else {
            val canon = SignalRepository.canonicalCategory(category)
            allChannels.filter { it.category.equals(canon, ignoreCase = true) }
        }
        val q = query.trim().lowercase()
        return if (q.isEmpty()) {
            byCat
        } else {
            byCat.filter {
                it.channel.lowercase().contains(q) || it.category.lowercase().contains(q)
            }
        }
    }

    private fun buildInboxCategoryCounts(allChannels: List<InboxChannelItem>): List<Pair<String, Int>> {
        val counts = linkedMapOf<String, Int>()
        SourceNotificationRow.DEFAULT_CATEGORIES.forEach { counts[it] = 0 }
        allChannels.forEach { ch ->
            counts[ch.category] = (counts[ch.category] ?: 0) + ch.totalMessages
        }
        return counts.entries.map { it.key to it.value }
    }

    private fun refreshActiveInboxIfLoaded() {
        val cur = _inboxState.value
        if (cur.allChannels.isEmpty() && cur.selectedChannel == null) return
        refreshInboxChannels(autoSelectFirst = false)
        if (cur.selectedChannel != null) {
            loadInboxMessages(resetLimit = false)
            if (cur.statsOpen) loadInboxChannelStats(forceFresh = false)
        }
        cur.previewSignalId?.let { openInboxPreview(it, cur.previewRawRow, forceVerify = false) }
    }

    fun refreshInboxChannels(autoSelectFirst: Boolean = false) {
        inboxChannelsJob?.cancel()
        inboxChannelsJob = viewModelScope.launch(Dispatchers.IO) {
            _inboxState.value = _inboxState.value.copy(isLoadingChannels = _inboxState.value.allChannels.isEmpty())
            try {
                val all = repo.getInboxChannels(category = "")
                val cur = _inboxState.value
                val catCounts = buildInboxCategoryCounts(all)
                val filtered = computeFilteredInboxChannels(all, cur.selectedCategory, cur.channelSearch)
                val preservedSel = cur.selectedChannel?.let { sel ->
                    all.firstOrNull { it.channel == sel.channel && it.category == sel.category }
                }
                val nextSel = preservedSel ?: if (autoSelectFirst) filtered.firstOrNull() else null
                val selChanged = nextSel?.channel != cur.selectedChannel?.channel ||
                    nextSel?.category != cur.selectedChannel?.category
                _inboxState.value = cur.copy(
                    allChannels = all,
                    filteredChannels = filtered,
                    categoryCounts = catCounts,
                    selectedChannel = nextSel,
                    isLoadingChannels = false
                )
                if (nextSel != null && (selChanged || cur.history == null)) {
                    loadInboxMessages(resetLimit = true)
                    loadInboxChannelStats(forceFresh = false)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _inboxState.value = _inboxState.value.copy(isLoadingChannels = false)
                _statusMessage.value = "Failed to load inbox channels: ${e.message}"
            }
        }
    }

    fun selectInboxCategory(category: String) {
        val cur = _inboxState.value
        val nextCat = if (cur.selectedCategory == category) "" else category
        val filtered = computeFilteredInboxChannels(cur.allChannels, nextCat, cur.channelSearch)
        val preserved = cur.selectedChannel?.takeIf { sel ->
            filtered.any { it.channel == sel.channel && it.category == sel.category }
        }
        _inboxState.value = cur.copy(
            selectedCategory = nextCat,
            filteredChannels = filtered,
            selectedChannel = preserved
        )
        if (cur.selectedChannel != null && preserved == null) {
            closeInboxPreview()
            _inboxState.value = _inboxState.value.copy(history = null, channelStats = null, selectedDate = "", messageSearch = "")
        }
    }

    fun setInboxChannelSearch(query: String) {
        val cur = _inboxState.value
        val filtered = computeFilteredInboxChannels(cur.allChannels, cur.selectedCategory, query)
        _inboxState.value = cur.copy(channelSearch = query, filteredChannels = filtered)
    }

    fun openInboxChannel(channel: InboxChannelItem) {
        val cur = _inboxState.value
        val isSame = cur.selectedChannel?.channel == channel.channel && cur.selectedChannel.category == channel.category
        closeInboxPreview()
        _inboxState.value = _inboxState.value.copy(
            selectedChannel = channel,
            limit = if (isSame) cur.limit else 50,
            messageSearch = if (isSame) cur.messageSearch else "",
            selectedDate = if (isSame) cur.selectedDate else "",
            channelStats = if (isSame) cur.channelStats else null,
            statsLoading = false
        )
        loadInboxMessages(resetLimit = !isSame)
        loadInboxChannelStats(forceFresh = false)
    }

    fun clearInboxSelectedChannel() {
        closeInboxPreview()
        _inboxState.value = _inboxState.value.copy(
            selectedChannel = null,
            history = null,
            channelStats = null,
            statsOpen = false,
            messageSearch = "",
            selectedDate = ""
        )
    }

    fun setInboxMessageSearch(query: String) {
        _inboxState.value = _inboxState.value.copy(messageSearch = query)
        inboxSearchDebounceJob?.cancel()
        inboxSearchDebounceJob = viewModelScope.launch {
            delay(220)
            loadInboxMessages(resetLimit = false)
        }
    }

    fun selectInboxDateFilter(dateIso: String) {
        val cur = _inboxState.value
        val nextDate = if (cur.selectedDate == dateIso) "" else dateIso
        _inboxState.value = cur.copy(
            selectedDate = nextDate,
            limit = if (nextDate.isNotBlank()) 200 else 50
        )
        loadInboxMessages(resetLimit = false)
    }

    fun loadMoreInboxMessages() {
        val cur = _inboxState.value
        val nextLimit = (cur.limit + 100).coerceAtMost(1000)
        if (nextLimit == cur.limit) return
        _inboxState.value = cur.copy(limit = nextLimit)
        loadInboxMessages(resetLimit = false)
    }

    fun loadInboxMessages(resetLimit: Boolean = false) {
        val sel = _inboxState.value.selectedChannel ?: return
        inboxMessagesJob?.cancel()
        val effectiveLimit = if (resetLimit) 50 else _inboxState.value.limit
        val curSearch = _inboxState.value.messageSearch
        val curDate = _inboxState.value.selectedDate
        _inboxState.value = _inboxState.value.copy(limit = effectiveLimit, isLoadingMessages = true)
        inboxMessagesJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val history = repo.getInboxMessages(
                    channel = sel.channel,
                    category = sel.category,
                    search = curSearch,
                    limit = effectiveLimit,
                    date = curDate
                )
                val now = _inboxState.value
                if (now.selectedChannel != null && now.selectedChannel.channel == sel.channel && now.selectedChannel.category == sel.category) {
                    _inboxState.value = now.copy(history = history, isLoadingMessages = false)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _inboxState.value = _inboxState.value.copy(isLoadingMessages = false)
                _statusMessage.value = "Failed to load messages: ${e.message}"
            }
        }
    }

    fun toggleInboxStats() {
        val next = !_inboxState.value.statsOpen
        _inboxState.value = _inboxState.value.copy(statsOpen = next)
        if (next && _inboxState.value.channelStats == null) {
            loadInboxChannelStats(forceFresh = false)
        }
    }

    fun setInboxStatsDays(days: Int) {
        if (_inboxState.value.statsDays == days) return
        _inboxState.value = _inboxState.value.copy(statsDays = days)
        loadInboxChannelStats(forceFresh = false, daysOverride = days)
    }

    fun loadInboxChannelStats(forceFresh: Boolean = false, daysOverride: Int? = null) {
        val sel = _inboxState.value.selectedChannel ?: return
        val days = daysOverride ?: _inboxState.value.statsDays
        inboxStatsJob?.cancel()
        _inboxState.value = _inboxState.value.copy(statsLoading = _inboxState.value.channelStats == null || forceFresh)
        inboxStatsJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val stats = repo.getInboxChannelStats(
                    channel = sel.channel,
                    category = sel.category,
                    days = days
                )
                val now = _inboxState.value
                if (now.selectedChannel != null && now.selectedChannel.channel == sel.channel && now.selectedChannel.category == sel.category) {
                    _inboxState.value = now.copy(channelStats = stats, statsLoading = false)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                _inboxState.value = _inboxState.value.copy(statsLoading = false)
            }
        }
    }

    fun openInboxPreview(signalId: Long, rawRow: NotificationJoinedRow? = null, forceVerify: Boolean = false) {
        inboxPreviewJob?.cancel()
        _inboxState.value = _inboxState.value.copy(
            previewSignalId = signalId,
            previewRawRow = rawRow ?: _inboxState.value.previewRawRow,
            isLoadingPreview = _inboxState.value.previewSignal?.row?.id != signalId,
            previewError = null
        )
        inboxPreviewJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                if (forceVerify) {
                    val res = repo.verificationService.processSignal(signalId, "manual")
                    _statusMessage.value = "Signal #$signalId → ${res.status}: ${res.detail}"
                }
                val full = repo.getSignalEnriched(signalId, leanListMode = false)
                if (full != null) {
                    _hydratedSignalDetails.value = _hydratedSignalDetails.value + (signalId to full)
                }
                if (_inboxState.value.previewSignalId == signalId) {
                    _inboxState.value = _inboxState.value.copy(
                        previewSignal = full,
                        isLoadingPreview = false,
                        previewError = if (full == null) "Signal #$signalId details unavailable." else null
                    )
                }
                val chart = repo.getSignalChart(signalId, refresh = forceVerify)
                if (chart != null) {
                    _charts.value = _charts.value + (signalId to chart)
                }
                val expiries = repo.getAvailableExpiriesForSignal(signalId)
                _signalExpiries.value = _signalExpiries.value + (signalId to expiries)
                if (forceVerify) {
                    refreshSignals()
                    refreshOverview()
                    loadInboxChannelStats(forceFresh = false)
                    loadInboxMessages(resetLimit = false)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (_inboxState.value.previewSignalId == signalId) {
                    _inboxState.value = _inboxState.value.copy(
                        isLoadingPreview = false,
                        previewError = e.message ?: "Failed to load preview"
                    )
                }
            }
        }
    }

    fun closeInboxPreview() {
        inboxPreviewJob?.cancel()
        _inboxState.value = _inboxState.value.copy(
            previewSignalId = null,
            previewRawRow = null,
            previewSignal = null,
            isLoadingPreview = false,
            previewError = null
        )
    }
}
