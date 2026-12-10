package com.litebox.feature.admin.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.litebox.core.database.BlockListRepository
import com.litebox.core.database.FeedRepository
import com.litebox.core.database.LiteAppRepository
import com.litebox.core.database.UserAgentPresetRepository
import com.litebox.core.model.BlockList
import com.litebox.core.model.BlockListSource
import com.litebox.core.model.DayNightMode
import com.litebox.core.model.LiteAppValidators
import com.litebox.core.model.LiteAppsSortOrder
import com.litebox.core.model.Sandbox
import com.litebox.core.model.ToolbarPosition
import com.litebox.core.network.HttpFetcher
import com.litebox.core.prefs.PrefsKeys
import com.litebox.core.prefs.PrefsRepository
import com.litebox.core.prefs.SslOverrideStore
import com.litebox.core.rustbridge.RustCoreBridge
import com.litebox.feature.admin.ActiveSandboxTasksSnapshot
import com.litebox.feature.admin.AdminToastKey
import com.litebox.feature.admin.BrowserRoleGateway
import com.litebox.feature.admin.ManualFeedSyncResult
import com.litebox.feature.admin.PeriodicWorkStatusUi
import com.litebox.feature.admin.SandboxRuntimeGateway
import com.litebox.feature.admin.WebDataCleanerGateway
import com.litebox.feature.admin.WorkScheduleGateway
import com.litebox.feature.admin.create.AdminUrlValidators
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import uniffi.litebox_core.ParsedHostsResult
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/**
 * ViewModel owning all 7 global settings & diagnostics screens (`MainSettings`, `LiteAppsSettings`,
 * `SandboxSettings`, `PrivacySettings`, `ContentBlockerSettings`, `AboutSettings`, `Debug`) plus
 * the reactive [dayNightMode] stream consumed by `AdminActivity`'s `LiteBoxTheme`.
 */
class GlobalSettingsViewModel(
    private val liteAppRepository: LiteAppRepository,
    private val blockListRepository: BlockListRepository,
    private val userAgentPresetRepository: UserAgentPresetRepository,
    private val feedRepository: FeedRepository,
    private val prefsRepository: PrefsRepository,
    private val sslOverrideStore: SslOverrideStore,
    private val httpFetcher: HttpFetcher,
    private val sandboxRuntimeGateway: SandboxRuntimeGateway,
    private val webDataCleanerGateway: WebDataCleanerGateway,
    private val browserRoleGateway: BrowserRoleGateway,
    private val workScheduleGateway: WorkScheduleGateway,
    private val parseHostsTextFn: suspend (String) -> ParsedHostsResult,
    private val seedBundledBlockListsIfEmptyFn: suspend () -> Unit = {},
    private val ensureContentBlockerHydratedFn: suspend () -> Result<Unit> = { Result.success(Unit) },
    private val reloadContentBlockerEngineFn: suspend () -> Result<Unit> = { Result.success(Unit) },
    private val blockedHostCountFn: suspend () -> Long = { 0L },
    private val syncContentBlockersFn: suspend () -> Result<Unit> = { Result.success(Unit) },
    private val coreVersionFn: () -> String = RustCoreBridge::coreVersion,
    private val effectiveTldPlusOneFn: (String) -> String? = { host ->
        RustCoreBridge.currentBlockerOrNull()?.effectiveTldPlusOne(host)
    },
    private val dbFileSizesProvider: suspend () -> Map<String, Long> = { emptyMap() },
    private val iconCountProvider: suspend () -> Int = { 0 },
    private val appVersionName: String = "",
    private val appVersionCode: Int = 0,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clock: () -> Long = System::currentTimeMillis,
) : ViewModel() {
    private val _state = MutableStateFlow(
        GlobalSettingsUiState(
            appVersionName = appVersionName,
            appVersionCode = appVersionCode,
            diagnostics = DebugDiagnosticsUi(
                appVersionName = appVersionName,
                appVersionCode = appVersionCode,
            ),
        ),
    )
    val state: StateFlow<GlobalSettingsUiState> = _state.asStateFlow()

    /** Live global theme mode backed by `prefs.db` and shared with `AdminActivity`. */
    val dayNightMode: StateFlow<DayNightMode> = prefsRepository.observeDarkMode()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = DayNightMode.SYSTEM,
        )

    private val _effects = Channel<GlobalSettingsEffect>(Channel.BUFFERED)
    val effects: Flow<GlobalSettingsEffect> = _effects.receiveAsFlow()

    private val persistenceQueueLock = Any()
    private val persistenceQueue = ArrayDeque<suspend () -> Unit>()
    private var persistenceDrainJob: Job? = null
    private val mutationCounter = AtomicLong(0L)
    private val pendingDarkModeWrites = AtomicInteger(0)

    @Volatile
    private var optimisticDarkMode: DayNightMode? = null

    @Volatile
    private var hasVisitedSandboxes: Boolean = false

    private var refreshJob: Job? = null
    private var sandboxEnterJob: Job? = null
    private var contentBlockerEnterJob: Job? = null
    private var debugEnterJob: Job? = null
    private var manualFeedSyncJob: Job? = null
    private var clearDataJob: Job? = null
    private var addBlockListJob: Job? = null
    private var addBlockListCancelFlag: AtomicBoolean? = null
    private var syncBlockListJob: Job? = null
    private var vacuumJob: Job? = null
    private val clearingSandboxes = ConcurrentHashMap.newKeySet<Sandbox>()
    private val clearSandboxJobs = HashMap<Sandbox, Job>()

    init {
        viewModelScope.launch {
            dayNightMode.collect { mode ->
                if (pendingDarkModeWrites.get() == 0 || mode == optimisticDarkMode) {
                    _state.update { it.copy(darkMode = mode) }
                }
            }
        }
        viewModelScope.launch {
            prefsRepository.observeTrackingUrlsRemovedCount().collect { count ->
                _state.update { it.copy(trackingUrlsRemovedCount = count) }
            }
        }
        launchRefresh(recomputeSandboxStorage = false)
    }

    /** Refreshes OS role status, active tasks, prefs, and sandbox/blocker metadata on host resume without clobbering modals. */
    fun refreshOnHostStart() {
        launchRefresh(recomputeSandboxStorage = hasVisitedSandboxes)
    }

    /** Reloads persisted settings and sandbox assignment counts after sibling ViewModel changes. */
    fun refreshFromPersistence() {
        launchRefresh(recomputeSandboxStorage = hasVisitedSandboxes)
    }

    /** Loads all 22 sandboxes and lazily computes per-sandbox WebView storage bytes off the Main thread. */
    fun onEnterSandboxesScreen() {
        hasVisitedSandboxes = true
        sandboxEnterJob?.cancel()
        _state.update { it.copy(isLoadingSandboxes = true) }
        sandboxEnterJob = viewModelScope.launch {
            awaitPendingPersistenceWrites()
            val result = runCancellableCatching {
                loadSandboxes(includeStorageBytes = true)
            }
            coroutineContext.ensureActive()
            result.onSuccess { (items, totalTasks) ->
                _state.update { current ->
                    val merged = mergeSandboxItemsPreservingClearing(
                        incoming = items,
                        existing = current.sandboxes,
                    )
                    current.copy(
                        sandboxes = merged,
                        totalActiveBrowserTasks = totalTasks,
                        isLoadingSandboxes = false,
                    )
                }
            }.onFailure {
                _state.update { it.copy(isLoadingSandboxes = false) }
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            }
        }
    }

    /** Seeds bundled blocklists if empty, ensures engine hydration, and refreshes blocker catalog metrics off-Main. */
    fun onEnterContentBlockerScreen() {
        contentBlockerEnterJob?.cancel()
        contentBlockerEnterJob = viewModelScope.launch {
            awaitPendingPersistenceWrites()
            val snapshotResult = runCancellableCatching {
                withContext(ioDispatcher) {
                    if (blockListRepository.getAllBlockLists().isEmpty()) {
                        seedBundledBlockListsIfEmptyFn()
                    }
                    val hydrateResult = runCancellableCatching { ensureContentBlockerHydratedFn() }
                        .fold(onSuccess = { it }, onFailure = { Result.failure(it) })
                    val lists = blockListRepository.getAllBlockLists()
                    val count = runCancellableCatching { blockedHostCountFn() }
                        .getOrDefault(_state.value.blockedHostCount)
                    val lastFetched = prefsRepository.getContentBlockerLastFetchedMs()
                    val customUrl = prefsRepository.getCustomContentBlockersUrl()
                    ContentBlockerSnapshot(
                        blockLists = lists,
                        blockedHostCount = count,
                        lastFetchedMs = lastFetched,
                        customCatalogUrl = customUrl,
                        errorMessage = hydrateResult.exceptionOrNull()?.let {
                            it.message ?: DEFAULT_BLOCKLIST_RELOAD_ERROR
                        },
                    )
                }
            }
            coroutineContext.ensureActive()
            snapshotResult.onSuccess { snapshot ->
                _state.update { current ->
                    val keepBlockerLists = current.isSyncingBlockLists ||
                        syncBlockListJob?.isActive == true ||
                        addBlockListJob?.isActive == true
                    current.copy(
                        blockLists = if (keepBlockerLists) current.blockLists else snapshot.blockLists,
                        blockedHostCount = if (keepBlockerLists) current.blockedHostCount else snapshot.blockedHostCount,
                        contentBlockerLastFetchedMs = if (keepBlockerLists) {
                            current.contentBlockerLastFetchedMs
                        } else {
                            snapshot.lastFetchedMs
                        },
                        customContentBlockersUrl = snapshot.customCatalogUrl,
                        blockListErrorMessage = current.blockListErrorMessage ?: snapshot.errorMessage,
                    )
                }
            }.onFailure {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            }
        }
    }

    /** Computes all local versions, PSL check, DB counts, storage sizes, and WorkManager states off-Main. */
    fun onEnterDebugScreen() {
        loadDebugDiagnostics()
    }

    /** Handles a typed user event from any of the 7 global settings/diagnostics screens or `AdminModalHost`. */
    fun onEvent(event: GlobalSettingsEvent) {
        when (event) {
            GlobalSettingsEvent.DismissModal -> handleDismissModal()
            GlobalSettingsEvent.RequestDefaultBrowserRole -> handleRequestDefaultBrowserRole()
            is GlobalSettingsEvent.SetDarkMode -> handleSetDarkMode(event.mode)
            is GlobalSettingsEvent.SetToolbarPosition -> handleSetToolbarPosition(event.position)
            is GlobalSettingsEvent.SetDefaultSortOrder -> handleSetDefaultSortOrder(event.sortOrder)
            is GlobalSettingsEvent.SetCreateHomeScreenIcons -> handleSetBooleanPref(
                applyOptimistic = { copy(createHomeScreenIcons = event.enabled) },
                persist = { prefsRepository.setCreateHomeScreenIcons(event.enabled) },
            )
            is GlobalSettingsEvent.SetGesturesEnabled -> handleSetBooleanPref(
                applyOptimistic = { copy(gesturesEnabled = event.enabled) },
                persist = { prefsRepository.setGesturesEnabled(event.enabled) },
            )
            is GlobalSettingsEvent.SetOpenAfterDownloading -> handleSetBooleanPref(
                applyOptimistic = { copy(openAfterDownloading = event.enabled) },
                persist = { prefsRepository.setOpenAfterDownloading(event.enabled) },
            )
            GlobalSettingsEvent.OpenSearchEnginePicker -> handleOpenSearchEnginePicker()
            is GlobalSettingsEvent.SelectSearchEnginePreset -> handleSelectSearchEnginePreset(event.queryUrlPrefix)
            is GlobalSettingsEvent.UpdateCustomSearchUrlDraft -> handleUpdateCustomSearchUrlDraft(event.url)
            GlobalSettingsEvent.SubmitCustomSearchUrl -> handleSubmitCustomSearchUrl()
            is GlobalSettingsEvent.SetFeedNotificationsEnabled -> handleSetFeedNotificationsEnabled(event.enabled)
            is GlobalSettingsEvent.OnNotificationPermissionResult -> handleNotificationPermissionResult(event.granted)
            GlobalSettingsEvent.OpenSyncFrequencyPicker -> handleOpenSyncFrequencyPicker()
            is GlobalSettingsEvent.SelectNotificationsSyncFrequency -> handleSelectSyncFrequency(event.frequencySec)
            GlobalSettingsEvent.TriggerManualFeedSync -> handleTriggerManualFeedSync()
            GlobalSettingsEvent.CloseAllBrowserTasks -> handleCloseAllBrowserTasks()
            is GlobalSettingsEvent.CloseSandboxTasks -> handleCloseSandboxTasks(event.sandbox)
            is GlobalSettingsEvent.OpenRenameSandbox -> handleOpenRenameSandbox(event.sandbox)
            is GlobalSettingsEvent.UpdateRenameSandboxDraft -> handleUpdateRenameSandboxDraft(event.label)
            GlobalSettingsEvent.SubmitRenameSandbox -> handleSubmitRenameSandbox()
            is GlobalSettingsEvent.RequestClearSandboxStorage -> handleRequestClearSandboxStorage(event.sandbox)
            is GlobalSettingsEvent.ConfirmClearSandboxStorage -> handleConfirmClearSandboxStorage(event.sandbox)
            GlobalSettingsEvent.OpenAutofillSettings -> handleOpenAutofillSettings()
            is GlobalSettingsEvent.SetTrackingProtectionEnabled -> handleSetBooleanPref(
                applyOptimistic = { copy(trackingProtectionEnabled = event.enabled) },
                persist = { prefsRepository.setTrackingProtectionEnabled(event.enabled) },
            )
            GlobalSettingsEvent.RequestClearCache -> handleRequestClearCache()
            GlobalSettingsEvent.ConfirmClearCache -> handleConfirmClearCache()
            GlobalSettingsEvent.RequestClearCookiesAndSiteData -> handleRequestClearCookiesAndSiteData()
            GlobalSettingsEvent.ConfirmClearCookiesAndSiteData -> handleConfirmClearCookiesAndSiteData()
            GlobalSettingsEvent.RequestClearSslOverrides -> handleRequestClearSslOverrides()
            GlobalSettingsEvent.ConfirmClearSslOverrides -> handleConfirmClearSslOverrides()
            GlobalSettingsEvent.ResetTooltips -> handleResetThrottlePrefs(
                action = { prefsRepository.resetTooltips() },
                toastKey = AdminToastKey.TOOLTIPS_RESET,
            )
            GlobalSettingsEvent.ResetWarnings -> handleResetThrottlePrefs(
                action = { prefsRepository.resetWarnings() },
                toastKey = AdminToastKey.WARNINGS_RESET,
            )
            GlobalSettingsEvent.RefreshBlockLists -> handleRefreshBlockLists()
            is GlobalSettingsEvent.ToggleBlockListEnabled -> handleToggleBlockListEnabled(event.id, event.enabled)
            GlobalSettingsEvent.OpenAddBlockListModal -> handleOpenAddBlockListModal()
            is GlobalSettingsEvent.UpdateAddBlockListFields -> handleUpdateAddBlockListFields(event.name, event.url)
            GlobalSettingsEvent.SubmitAddBlockList -> handleSubmitAddBlockList()
            is GlobalSettingsEvent.RequestDeleteBlockList -> handleRequestDeleteBlockList(event.blockList)
            is GlobalSettingsEvent.ConfirmDeleteBlockList -> handleConfirmDeleteBlockList(event.blockList)
            GlobalSettingsEvent.DismissBlockListError -> _state.update { it.copy(blockListErrorMessage = null) }
            GlobalSettingsEvent.OpenCustomBlockerCatalogModal -> handleOpenCustomBlockerCatalogModal()
            is GlobalSettingsEvent.UpdateCustomBlockerCatalogDraft -> handleUpdateCustomBlockerCatalogDraft(event.url)
            GlobalSettingsEvent.SubmitCustomBlockerCatalogUrl -> handleSubmitCustomBlockerCatalogUrl()
            GlobalSettingsEvent.ResetCustomBlockerCatalogToBundled -> handleResetCustomBlockerCatalogToBundled()
            GlobalSettingsEvent.TapAboutVersion -> handleTapAboutVersion()
            GlobalSettingsEvent.LongPressAboutVersion -> handleLongPressAboutVersion()
            GlobalSettingsEvent.OpenOpenSourceLicenses ->
                _state.update { it.copy(activeModal = GlobalSettingsModal.OpenSourceLicenses) }
            GlobalSettingsEvent.RefreshDebugDiagnostics -> loadDebugDiagnostics()
            GlobalSettingsEvent.CompactDatabase -> handleCompactDatabase()
            is GlobalSettingsEvent.CopyColorHex -> handleCopyColorHex(event.hexColor)
        }
    }

    override fun onCleared() {
        super.onCleared()
        refreshJob?.cancel()
        refreshJob = null
        sandboxEnterJob?.cancel()
        sandboxEnterJob = null
        contentBlockerEnterJob?.cancel()
        contentBlockerEnterJob = null
        debugEnterJob?.cancel()
        debugEnterJob = null
        manualFeedSyncJob?.cancel()
        manualFeedSyncJob = null
        clearDataJob?.cancel()
        clearDataJob = null
        addBlockListCancelFlag?.set(true)
        addBlockListCancelFlag = null
        addBlockListJob?.cancel()
        addBlockListJob = null
        syncBlockListJob?.cancel()
        syncBlockListJob = null
        vacuumJob?.cancel()
        vacuumJob = null
        val jobs = clearSandboxJobs.values.toList()
        clearSandboxJobs.clear()
        jobs.forEach { it.cancel() }
        clearingSandboxes.clear()
        synchronized(persistenceQueueLock) {
            persistenceDrainJob?.cancel()
            persistenceDrainJob = null
            persistenceQueue.clear()
        }
    }

    // --- Modal Dismissal & MainSettings ---

    private fun handleDismissModal() {
        if (_state.value.activeModal is GlobalSettingsModal.AddBlockList) {
            addBlockListCancelFlag?.set(true)
            addBlockListCancelFlag = null
            addBlockListJob?.cancel()
            addBlockListJob = null
        }
        _state.update { it.copy(activeModal = null) }
    }

    private fun handleRequestDefaultBrowserRole() {
        val launched = runCatching { browserRoleGateway.requestDefaultBrowserRole() }.getOrDefault(false)
        if (!launched) {
            emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.DEFAULT_BROWSER_UNAVAILABLE))
        }
    }

    // --- LiteAppsSettings ---

    private fun handleSetDarkMode(mode: DayNightMode) {
        mutationCounter.incrementAndGet()
        optimisticDarkMode = mode
        pendingDarkModeWrites.incrementAndGet()
        _state.update { it.copy(darkMode = mode) }
        enqueuePersistenceWrite {
            try {
                runCancellableCatching {
                    prefsRepository.setDarkMode(mode)
                }.onFailure {
                    val actualMode = runCancellableCatching {
                        prefsRepository.getDarkMode()
                    }.getOrDefault(dayNightMode.value)
                    _state.update { it.copy(darkMode = actualMode) }
                    emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
                    reloadLatestPrefsIntoState()
                }
            } finally {
                pendingDarkModeWrites.decrementAndGet()
            }
        }
    }

    private fun handleSetToolbarPosition(position: ToolbarPosition) {
        mutationCounter.incrementAndGet()
        _state.update { it.copy(toolbarPosition = position) }
        enqueuePersistenceWrite {
            runCancellableCatching {
                prefsRepository.setToolbarPosition(position)
            }.onFailure {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
                reloadLatestPrefsIntoState()
            }
        }
    }

    private fun handleSetDefaultSortOrder(sortOrder: LiteAppsSortOrder) {
        mutationCounter.incrementAndGet()
        _state.update { it.copy(defaultSortOrder = sortOrder) }
        enqueuePersistenceWrite {
            runCancellableCatching {
                prefsRepository.setLiteAppsSortOrder(sortOrder)
            }.onSuccess {
                emitEffect(GlobalSettingsEffect.NotifyHomeChanged)
            }.onFailure {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
                reloadLatestPrefsIntoState()
            }
        }
    }

    private fun handleSetBooleanPref(
        applyOptimistic: GlobalSettingsUiState.() -> GlobalSettingsUiState,
        persist: suspend () -> Unit,
    ) {
        mutationCounter.incrementAndGet()
        _state.update { it.applyOptimistic() }
        enqueuePersistenceWrite {
            runCancellableCatching {
                persist()
            }.onFailure {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
                reloadLatestPrefsIntoState()
            }
        }
    }

    private fun handleOpenSearchEnginePicker() {
        val currentUrl = _state.value.searchQueryUrl
        val isPreset = SEARCH_ENGINE_PRESETS.any { it.queryUrlPrefix == currentUrl }
        _state.update {
            it.copy(
                activeModal = GlobalSettingsModal.SearchEnginePicker(
                    selectedOrCustomUrl = currentUrl,
                    customDraft = if (isPreset) "" else currentUrl,
                    error = null,
                ),
            )
        }
    }

    private fun handleSelectSearchEnginePreset(queryUrlPrefix: String) {
        val preset = SEARCH_ENGINE_PRESETS.firstOrNull { it.queryUrlPrefix == queryUrlPrefix } ?: return
        persistSearchQueryUrl(preset.queryUrlPrefix)
    }

    private fun handleUpdateCustomSearchUrlDraft(url: String) {
        _state.update { current ->
            val modal = current.activeModal as? GlobalSettingsModal.SearchEnginePicker ?: return@update current
            current.copy(
                activeModal = modal.copy(
                    selectedOrCustomUrl = "",
                    customDraft = url,
                    error = null,
                ),
            )
        }
    }

    private fun handleSubmitCustomSearchUrl() {
        val modal = _state.value.activeModal as? GlobalSettingsModal.SearchEnginePicker ?: return
        val normalized = AdminUrlValidators.normalizeSearchQueryUrl(modal.customDraft).getOrElse { err ->
            _state.update {
                it.copy(
                    activeModal = modal.copy(
                        error = err.message ?: DEFAULT_SEARCH_URL_ERROR,
                    ),
                )
            }
            return
        }
        persistSearchQueryUrl(normalized)
    }

    private fun persistSearchQueryUrl(normalizedUrl: String) {
        mutationCounter.incrementAndGet()
        _state.update {
            it.copy(
                searchQueryUrl = normalizedUrl,
                activeModal = if (it.activeModal is GlobalSettingsModal.SearchEnginePicker) null else it.activeModal,
            )
        }
        enqueuePersistenceWrite {
            runCancellableCatching {
                prefsRepository.setSearchQueryUrl(normalizedUrl)
            }.onSuccess {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.PREF_UPDATED))
            }.onFailure {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
                reloadLatestPrefsIntoState()
            }
        }
    }

    private fun handleSetFeedNotificationsEnabled(enabled: Boolean) {
        mutationCounter.incrementAndGet()
        _state.update { it.copy(feedNotificationsEnabled = enabled) }
        if (enabled) {
            emitEffect(GlobalSettingsEffect.RequestNotificationPermission)
        }
        enqueuePersistenceWrite {
            runCancellableCatching {
                prefsRepository.setFeedNotificationsEnabled(enabled)
                val frequencySec = prefsRepository.getNotificationsSyncFrequencySec()
                withContext(ioDispatcher) {
                    workScheduleGateway.rescheduleNotifications(enabled = enabled, frequencySec = frequencySec)
                }
            }.onFailure {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
                reloadLatestPrefsIntoState()
            }
        }
    }

    private fun handleNotificationPermissionResult(granted: Boolean) {
        if (!granted) {
            emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.NOTIFICATIONS_PERMISSION_DENIED))
        }
    }

    private fun handleOpenSyncFrequencyPicker() {
        _state.update {
            it.copy(
                activeModal = GlobalSettingsModal.SyncFrequencyPicker(
                    selectedSec = it.notificationsSyncFrequencySec,
                ),
            )
        }
    }

    private fun handleSelectSyncFrequency(frequencySec: Long) {
        if (frequencySec !in PrefsKeys.VALID_SYNC_FREQUENCIES_SEC) return
        mutationCounter.incrementAndGet()
        _state.update {
            it.copy(
                notificationsSyncFrequencySec = frequencySec,
                activeModal = if (it.activeModal is GlobalSettingsModal.SyncFrequencyPicker) null else it.activeModal,
            )
        }
        enqueuePersistenceWrite {
            runCancellableCatching {
                prefsRepository.setNotificationsSyncFrequencySec(frequencySec)
                val enabled = prefsRepository.isFeedNotificationsEnabled()
                withContext(ioDispatcher) {
                    workScheduleGateway.rescheduleNotifications(enabled = enabled, frequencySec = frequencySec)
                }
            }.onSuccess {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.PREF_UPDATED))
            }.onFailure {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
                reloadLatestPrefsIntoState()
            }
        }
    }

    private fun handleTriggerManualFeedSync() {
        if (_state.value.isSyncingFeeds || manualFeedSyncJob?.isActive == true) return
        _state.update { it.copy(isSyncingFeeds = true) }
        manualFeedSyncJob = viewModelScope.launch {
            val result = try {
                runCancellableCatching {
                    withContext(ioDispatcher) { workScheduleGateway.triggerManualFeedSync() }
                }.getOrElse { err ->
                    ManualFeedSyncResult.Failed(err.message?.takeIf { it.isNotBlank() } ?: DEFAULT_FEED_SYNC_ERROR)
                }
            } finally {
                _state.update { it.copy(isSyncingFeeds = false) }
            }
            _state.update { it.copy(lastFeedSyncSummary = result) }
            when (result) {
                is ManualFeedSyncResult.Completed -> emitEffect(
                    GlobalSettingsEffect.ShowToast(
                        AdminToastKey.FEED_SYNC_COMPLETED,
                        arg = result.insertedCount.toString(),
                    ),
                )
                ManualFeedSyncResult.AlreadyRunning -> emitEffect(
                    GlobalSettingsEffect.ShowToast(AdminToastKey.FEED_SYNC_BUSY),
                )
                ManualFeedSyncResult.Disabled -> emitEffect(
                    GlobalSettingsEffect.ShowToast(AdminToastKey.FEED_SYNC_DISABLED),
                )
                is ManualFeedSyncResult.Failed -> emitEffect(
                    GlobalSettingsEffect.ShowToast(
                        AdminToastKey.FEED_SYNC_FAILED,
                        arg = result.reason.takeIf { it.isNotBlank() },
                    ),
                )
            }
        }
    }

    // --- SandboxSettings ---

    private fun handleCloseAllBrowserTasks() {
        viewModelScope.launch {
            val result = runCancellableCatching {
                withContext(ioDispatcher) {
                    sandboxRuntimeGateway.closeAllBrowserTasks()
                    sandboxRuntimeGateway.snapshotActiveTasks()
                }
            }
            result.onSuccess { snapshot ->
                applyActiveTasksSnapshot(snapshot)
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.TASKS_CLOSED))
                emitEffect(GlobalSettingsEffect.NotifyHomeChanged)
            }.onFailure {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            }
        }
    }

    private fun handleCloseSandboxTasks(sandbox: Sandbox) {
        viewModelScope.launch {
            val result = runCancellableCatching {
                withContext(ioDispatcher) {
                    sandboxRuntimeGateway.closeSandboxTasks(sandbox)
                    sandboxRuntimeGateway.snapshotActiveTasks()
                }
            }
            result.onSuccess { snapshot ->
                applyActiveTasksSnapshot(snapshot)
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.TASKS_CLOSED))
                emitEffect(GlobalSettingsEffect.NotifyHomeChanged)
            }.onFailure {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            }
        }
    }

    private fun handleOpenRenameSandbox(sandbox: Sandbox) {
        if (!sandbox.isRenameable()) return
        val currentLabel = _state.value.sandboxes.firstOrNull { it.sandbox == sandbox }?.customLabel.orEmpty()
        _state.update {
            it.copy(
                activeModal = GlobalSettingsModal.RenameSandbox(
                    sandbox = sandbox,
                    draftLabel = currentLabel,
                    error = null,
                ),
            )
        }
    }

    private fun handleUpdateRenameSandboxDraft(label: String) {
        _state.update { current ->
            val modal = current.activeModal as? GlobalSettingsModal.RenameSandbox ?: return@update current
            current.copy(activeModal = modal.copy(draftLabel = label, error = null))
        }
    }

    private fun handleSubmitRenameSandbox() {
        val modal = _state.value.activeModal as? GlobalSettingsModal.RenameSandbox ?: return
        if (!modal.sandbox.isRenameable()) {
            _state.update { it.copy(activeModal = null) }
            return
        }
        val normalizedLabel = AdminUrlValidators.normalizeSandboxLabel(modal.draftLabel).getOrElse { err ->
            _state.update {
                it.copy(activeModal = modal.copy(error = err.message ?: DEFAULT_SANDBOX_LABEL_ERROR))
            }
            return
        }

        mutationCounter.incrementAndGet()
        _state.update { current ->
            val updatedSandboxes = current.sandboxes.map { item ->
                if (item.sandbox == modal.sandbox) item.copy(customLabel = normalizedLabel) else item
            }
            current.copy(sandboxes = updatedSandboxes, activeModal = null)
        }
        enqueuePersistenceWrite {
            runCancellableCatching {
                liteAppRepository.updateSandboxLabel(modal.sandbox, normalizedLabel)
            }.onSuccess {
                emitEffect(
                    GlobalSettingsEffect.ShowToast(
                        AdminToastKey.SANDBOX_UPDATED,
                        arg = normalizedLabel ?: modal.sandbox.colorName,
                    ),
                )
                emitEffect(GlobalSettingsEffect.NotifyHomeChanged)
            }.onFailure {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
                launchRefresh(recomputeSandboxStorage = hasVisitedSandboxes)
            }
        }
    }

    private fun handleRequestClearSandboxStorage(sandbox: Sandbox) {
        if (sandbox == Sandbox.INCOGNITO) return
        val item = _state.value.sandboxes.firstOrNull { it.sandbox == sandbox }
        val displayName = item?.customLabel ?: sandbox.colorName ?: DEFAULT_SANDBOX_DISPLAY_NAME
        val activeTaskCount = item?.activeTaskCount ?: 0
        _state.update {
            it.copy(
                activeModal = GlobalSettingsModal.ConfirmClearSandbox(
                    sandbox = sandbox,
                    displayName = displayName,
                    activeTaskCount = activeTaskCount,
                ),
            )
        }
    }

    private fun handleConfirmClearSandboxStorage(sandbox: Sandbox) {
        _state.update { it.copy(activeModal = null) }
        if (sandbox == Sandbox.INCOGNITO) return
        if (!clearingSandboxes.add(sandbox)) return

        val existingItem = _state.value.sandboxes.firstOrNull { it.sandbox == sandbox }
        val displayName = existingItem?.customLabel ?: sandbox.colorName ?: DEFAULT_SANDBOX_DISPLAY_NAME
        setSandboxClearing(sandbox, clearing = true)

        clearSandboxJobs[sandbox]?.cancel()
        clearSandboxJobs[sandbox] = viewModelScope.launch {
            var clearResult: Result<Unit> = Result.failure(IllegalStateException("Storage clear aborted"))
            var updatedSnapshot: ActiveSandboxTasksSnapshot? = null
            var updatedBytes: Long? = null
            try {
                withContext(ioDispatcher) {
                    clearResult = runCancellableCatching {
                        sandboxRuntimeGateway.clearSandboxStorage(sandbox)
                    }.fold(onSuccess = { it }, onFailure = { Result.failure(it) })
                    updatedSnapshot = runCancellableCatching {
                        sandboxRuntimeGateway.snapshotActiveTasks()
                    }.getOrNull()
                    updatedBytes = runCancellableCatching {
                        sandboxRuntimeGateway.computeStorageBytes(sandbox)
                    }.getOrNull()
                }
            } finally {
                clearingSandboxes.remove(sandbox)
                clearSandboxJobs.remove(sandbox)
                _state.update { current ->
                    val nextSandboxes = current.sandboxes.map { item ->
                        val nextTasks = updatedSnapshot?.countsBySandbox?.get(item.sandbox) ?: item.activeTaskCount
                        if (item.sandbox == sandbox) {
                            item.copy(
                                isClearing = false,
                                activeTaskCount = nextTasks,
                                storageBytes = updatedBytes ?: item.storageBytes,
                            )
                        } else {
                            item.copy(activeTaskCount = nextTasks)
                        }
                    }
                    current.copy(
                        sandboxes = nextSandboxes,
                        totalActiveBrowserTasks = updatedSnapshot?.totalBrowserTasks ?: current.totalActiveBrowserTasks,
                    )
                }
            }
            if (clearResult.isSuccess) {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.SANDBOX_CLEARED, arg = displayName))
                emitEffect(GlobalSettingsEffect.NotifyHomeChanged)
            } else {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            }
        }
    }

    private fun setSandboxClearing(sandbox: Sandbox, clearing: Boolean) {
        _state.update { current ->
            current.copy(
                sandboxes = current.sandboxes.map { item ->
                    if (item.sandbox == sandbox) item.copy(isClearing = clearing) else item
                },
            )
        }
    }

    // --- PrivacySettings ---

    private fun handleOpenAutofillSettings() {
        val supported = runCatching { browserRoleGateway.isAutofillSupported() }.getOrDefault(false)
        if (!supported) {
            emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.AUTOFILL_UNAVAILABLE))
            return
        }
        val opened = runCatching { browserRoleGateway.openAutofillSettings() }.getOrDefault(false)
        if (!opened) {
            emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.AUTOFILL_UNAVAILABLE))
        }
    }

    private fun handleRequestClearCache() {
        if (_state.value.isClearingData) return
        _state.update { it.copy(activeModal = GlobalSettingsModal.ConfirmClearCache) }
    }

    private fun handleConfirmClearCache() {
        _state.update { it.copy(activeModal = null) }
        if (_state.value.isClearingData || clearDataJob?.isActive == true) return
        _state.update { it.copy(isClearingData = true) }

        clearDataJob = viewModelScope.launch {
            val result = try {
                runCancellableCatching {
                    withContext(ioDispatcher) { webDataCleanerGateway.clearGlobalCache() }
                }.fold(onSuccess = { it }, onFailure = { Result.failure(it) })
            } finally {
                _state.update { it.copy(isClearingData = false) }
            }
            if (result.isSuccess) {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.CACHE_CLEARED))
                if (hasVisitedSandboxes) {
                    launchRefresh(recomputeSandboxStorage = true)
                }
            } else {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            }
        }
    }

    private fun handleRequestClearCookiesAndSiteData() {
        if (_state.value.isClearingData) return
        val activeColoredTasks = _state.value.sandboxes
            .filter { it.sandbox.colorName != null }
            .sumOf { it.activeTaskCount }
        _state.update {
            it.copy(
                activeModal = GlobalSettingsModal.ConfirmClearCookiesAndSiteData(
                    activeColoredSandboxTasks = activeColoredTasks,
                ),
            )
        }
    }

    private fun handleConfirmClearCookiesAndSiteData() {
        _state.update { it.copy(activeModal = null) }
        if (_state.value.isClearingData || clearDataJob?.isActive == true) return
        _state.update { it.copy(isClearingData = true) }

        clearDataJob = viewModelScope.launch {
            var clearResult: Result<Unit> = Result.failure(IllegalStateException("Clear aborted"))
            var refreshedSnapshot: ActiveSandboxTasksSnapshot? = null
            try {
                withContext(ioDispatcher) {
                    clearResult = runCancellableCatching {
                        webDataCleanerGateway.clearGlobalCookiesAndSiteData()
                    }.fold(onSuccess = { it }, onFailure = { Result.failure(it) })
                    refreshedSnapshot = runCancellableCatching {
                        sandboxRuntimeGateway.snapshotActiveTasks()
                    }.getOrNull()
                }
            } finally {
                val snapshot = refreshedSnapshot
                _state.update { current ->
                    val nextSandboxes = if (snapshot != null) {
                        current.sandboxes.map { item ->
                            item.copy(activeTaskCount = snapshot.countsBySandbox[item.sandbox] ?: 0)
                        }
                    } else {
                        current.sandboxes
                    }
                    current.copy(
                        isClearingData = false,
                        sandboxes = nextSandboxes,
                        totalActiveBrowserTasks = snapshot?.totalBrowserTasks ?: current.totalActiveBrowserTasks,
                    )
                }
            }
            if (clearResult.isSuccess) {
                emitEffect(GlobalSettingsEffect.NotifyHomeChanged)
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.COOKIES_CLEARED))
                if (hasVisitedSandboxes) {
                    launchRefresh(recomputeSandboxStorage = true)
                }
            } else {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            }
        }
    }

    private fun handleRequestClearSslOverrides() {
        _state.update { it.copy(activeModal = GlobalSettingsModal.ConfirmClearSslOverrides) }
    }

    private fun handleConfirmClearSslOverrides() {
        _state.update { it.copy(activeModal = null) }
        enqueuePersistenceWrite {
            runCancellableCatching {
                sslOverrideStore.clearAll()
            }.onSuccess {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.SSL_OVERRIDES_CLEARED))
            }.onFailure {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            }
        }
    }

    private fun handleResetThrottlePrefs(
        action: suspend () -> Unit,
        toastKey: AdminToastKey,
    ) {
        enqueuePersistenceWrite {
            runCancellableCatching {
                action()
            }.onSuccess {
                emitEffect(GlobalSettingsEffect.ShowToast(toastKey))
            }.onFailure {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            }
        }
    }

    // --- ContentBlockerSettings ---

    private fun handleOpenAddBlockListModal() {
        addBlockListCancelFlag?.set(true)
        addBlockListCancelFlag = null
        addBlockListJob?.cancel()
        addBlockListJob = null
        _state.update { it.copy(activeModal = GlobalSettingsModal.AddBlockList()) }
    }

    private fun handleUpdateAddBlockListFields(name: String, url: String) {
        _state.update { current ->
            val modal = current.activeModal as? GlobalSettingsModal.AddBlockList ?: return@update current
            if (modal.isSubmitting) return@update current
            current.copy(
                activeModal = modal.copy(
                    name = name,
                    url = url,
                    error = null,
                ),
            )
        }
    }

    private fun handleSubmitAddBlockList() {
        val modal = _state.value.activeModal as? GlobalSettingsModal.AddBlockList ?: return
        if (modal.isSubmitting || addBlockListJob?.isActive == true) return

        val validated = validateAddBlockListInput(
            rawName = modal.name,
            rawUrl = modal.url,
            existingLists = _state.value.blockLists,
        ).getOrElse { err ->
            _state.update {
                it.copy(
                    activeModal = modal.copy(
                        isSubmitting = false,
                        error = err.message ?: DEFAULT_BLOCKLIST_ADD_ERROR,
                    ),
                )
            }
            return
        }

        _state.update {
            it.copy(
                activeModal = modal.copy(
                    isSubmitting = true,
                    error = null,
                ),
            )
        }

        val cancelFlag = AtomicBoolean(false)
        addBlockListCancelFlag = cancelFlag

        addBlockListJob = viewModelScope.launch {
            val response = httpFetcher.fetchBytes(
                url = validated.sourceUrl,
                forceNetwork = true,
                maxBytes = HttpFetcher.DEFAULT_MAX_BYTES,
            ).getOrElse { error ->
                if (error is CancellationException) throw error
                keepAddBlockListModalOpen(error.message ?: DEFAULT_BLOCKLIST_FETCH_ERROR)
                return@launch
            }

            if (response.statusCode !in 200..299) {
                keepAddBlockListModalOpen("HTTP ${response.statusCode}")
                return@launch
            }

            val finalUrl = response.finalUrl.trim()
            if (!AdminUrlValidators.isAllowedHttpsOrLoopbackUrl(finalUrl)) {
                keepAddBlockListModalOpen(BLOCKLIST_HTTPS_REQUIRED_ERROR)
                return@launch
            }

            val existingLists = withContext(ioDispatcher) { blockListRepository.getAllBlockLists() }
            if (existingLists.any { it.sourceUrl == finalUrl || it.sourceUrl == validated.sourceUrl }) {
                keepAddBlockListModalOpen(BLOCKLIST_DUPLICATE_ERROR)
                return@launch
            }

            val parsed = try {
                withContext(defaultDispatcher) {
                    val rawHostsText = response.bodyBytes.toString(Charsets.UTF_8)
                    parseHostsTextFn(rawHostsText)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                keepAddBlockListModalOpen(e.message ?: DEFAULT_BLOCKLIST_PARSE_ERROR)
                return@launch
            }

            if (parsed.hostCount == 0uL || parsed.hostsNewlineJoined.isBlank()) {
                keepAddBlockListModalOpen(BLOCKLIST_EMPTY_HOSTS_ERROR)
                return@launch
            }

            coroutineContext.ensureActive()
            val commitOutcome = commitValidatedBlockList(
                name = validated.name,
                requestedSourceUrl = validated.sourceUrl,
                finalSourceUrl = finalUrl,
                parsedHosts = parsed,
                cancelledBeforeCommit = cancelFlag,
            )

            when (commitOutcome) {
                BlockListCommitOutcome.Cancelled -> return@launch
                BlockListCommitOutcome.Duplicate -> keepAddBlockListModalOpen(BLOCKLIST_DUPLICATE_ERROR)
                is BlockListCommitOutcome.Failed -> keepAddBlockListModalOpen(
                    commitOutcome.error.message ?: DEFAULT_BLOCKLIST_COMMIT_ERROR,
                )
                is BlockListCommitOutcome.Committed -> {
                    _state.update {
                        it.copy(
                            activeModal = null,
                            blockListErrorMessage = reloadErrorMessageOrNull(commitOutcome.reloadResult),
                        )
                    }
                    emitEffect(
                        GlobalSettingsEffect.ShowToast(
                            AdminToastKey.BLOCKLIST_ADDED,
                            arg = commitOutcome.created.name,
                        ),
                    )
                }
            }
        }
    }

    private suspend fun commitValidatedBlockList(
        name: String,
        requestedSourceUrl: String,
        finalSourceUrl: String,
        parsedHosts: ParsedHostsResult,
        cancelledBeforeCommit: AtomicBoolean,
    ): BlockListCommitOutcome {
        mutationCounter.incrementAndGet()
        val outcomeDeferred = CompletableDeferred<BlockListCommitOutcome>()
        enqueuePersistenceWrite {
            var completed = false
            try {
                if (cancelledBeforeCommit.get()) {
                    outcomeDeferred.complete(BlockListCommitOutcome.Cancelled)
                    completed = true
                    return@enqueuePersistenceWrite
                }

                val existingLists = blockListRepository.getAllBlockLists()
                if (existingLists.any { it.sourceUrl == finalSourceUrl || it.sourceUrl == requestedSourceUrl }) {
                    outcomeDeferred.complete(BlockListCommitOutcome.Duplicate)
                    completed = true
                    return@enqueuePersistenceWrite
                }

                val inserted = try {
                    blockListRepository.addUserBlockList(
                        name = name,
                        sourceUrl = finalSourceUrl,
                    )
                } catch (ce: CancellationException) {
                    outcomeDeferred.complete(BlockListCommitOutcome.Cancelled)
                    completed = true
                    throw ce
                } catch (e: Exception) {
                    outcomeDeferred.complete(BlockListCommitOutcome.Failed(e))
                    completed = true
                    return@enqueuePersistenceWrite
                } ?: run {
                    outcomeDeferred.complete(BlockListCommitOutcome.Duplicate)
                    completed = true
                    return@enqueuePersistenceWrite
                }

                // Roll back any newly inserted row via NonCancellable deleteById so zero NULL-hosts rows leak.
                if (cancelledBeforeCommit.get()) {
                    rollbackInsertedBlockList(inserted.id)
                    outcomeDeferred.complete(BlockListCommitOutcome.Cancelled)
                    completed = true
                    return@enqueuePersistenceWrite
                }

                try {
                    blockListRepository.updateHosts(
                        id = inserted.id,
                        hostCount = parsedHosts.hostCount.toLong(),
                        hostsNewlineJoined = parsedHosts.hostsNewlineJoined,
                        updatedAtMs = clock(),
                    )
                } catch (ce: CancellationException) {
                    rollbackInsertedBlockList(inserted.id)
                    outcomeDeferred.complete(BlockListCommitOutcome.Cancelled)
                    completed = true
                    throw ce
                } catch (e: Exception) {
                    rollbackInsertedBlockList(inserted.id)
                    outcomeDeferred.complete(BlockListCommitOutcome.Failed(e))
                    completed = true
                    return@enqueuePersistenceWrite
                } catch (t: Throwable) {
                    rollbackInsertedBlockList(inserted.id)
                    throw t
                }

                val reloadResult = reloadEngineAndRefreshBlockLists()
                outcomeDeferred.complete(
                    BlockListCommitOutcome.Committed(
                        created = inserted,
                        reloadResult = reloadResult,
                    ),
                )
                completed = true
            } finally {
                if (!completed) {
                    outcomeDeferred.complete(BlockListCommitOutcome.Cancelled)
                }
            }
        }

        return try {
            outcomeDeferred.await()
        } catch (ce: CancellationException) {
            cancelledBeforeCommit.set(true)
            throw ce
        }
    }

    private suspend fun rollbackInsertedBlockList(id: Long) {
        withContext(NonCancellable + ioDispatcher) {
            runCatching { blockListRepository.deleteById(id) }
        }
    }

    private fun keepAddBlockListModalOpen(message: String) {
        _state.update { current ->
            val modal = current.activeModal as? GlobalSettingsModal.AddBlockList ?: return@update current
            current.copy(
                activeModal = modal.copy(
                    isSubmitting = false,
                    error = message,
                ),
            )
        }
    }

    private fun handleToggleBlockListEnabled(id: Long, enabled: Boolean) {
        mutationCounter.incrementAndGet()
        _state.update { current ->
            current.copy(
                blockLists = current.blockLists.map { if (it.id == id) it.copy(enabled = enabled) else it },
                blockListErrorMessage = null,
            )
        }
        enqueuePersistenceWrite {
            runCancellableCatching {
                blockListRepository.setEnabled(id, enabled)
                reloadEngineAndRefreshBlockLists()
            }.onSuccess { reloadResult ->
                _state.update { it.copy(blockListErrorMessage = reloadErrorMessageOrNull(reloadResult)) }
            }.onFailure { err ->
                val actualLists = runCancellableCatching {
                    blockListRepository.getAllBlockLists()
                }.getOrNull()
                _state.update { current ->
                    current.copy(
                        blockLists = actualLists ?: current.blockLists,
                        blockListErrorMessage = err.message ?: DEFAULT_BLOCKLIST_RELOAD_ERROR,
                    )
                }
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            }
        }
    }

    private fun handleRequestDeleteBlockList(blockList: BlockList) {
        val authoritative = _state.value.blockLists.firstOrNull { it.id == blockList.id } ?: blockList
        if (authoritative.source != BlockListSource.USER) return
        _state.update { it.copy(activeModal = GlobalSettingsModal.ConfirmDeleteBlockList(authoritative)) }
    }

    private fun handleConfirmDeleteBlockList(blockList: BlockList) {
        val authoritative = _state.value.blockLists.firstOrNull { it.id == blockList.id } ?: blockList
        _state.update { it.copy(activeModal = null) }
        if (authoritative.source != BlockListSource.USER) return

        mutationCounter.incrementAndGet()
        enqueuePersistenceWrite {
            runCancellableCatching {
                val dbRow = blockListRepository.getAllBlockLists().firstOrNull { it.id == authoritative.id }
                    ?: return@runCancellableCatching null
                if (dbRow.source != BlockListSource.USER) return@runCancellableCatching null
                blockListRepository.deleteById(dbRow.id)
                val reloadResult = reloadEngineAndRefreshBlockLists()
                dbRow to reloadResult
            }.onSuccess { resultPair ->
                if (resultPair != null) {
                    val (dbRow, reloadResult) = resultPair
                    _state.update { it.copy(blockListErrorMessage = reloadErrorMessageOrNull(reloadResult)) }
                    emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.BLOCKLIST_DELETED, arg = dbRow.name))
                }
            }.onFailure {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            }
        }
    }

    private fun handleRefreshBlockLists() {
        if (_state.value.isSyncingBlockLists || syncBlockListJob?.isActive == true) return
        _state.update { it.copy(isSyncingBlockLists = true, blockListErrorMessage = null) }

        syncBlockListJob = viewModelScope.launch {
            var syncResult: Result<Unit> = Result.failure(IllegalStateException(DEFAULT_BLOCKLIST_SYNC_ERROR))
            var snapshot: ContentBlockerSnapshot? = null
            try {
                awaitPendingPersistenceWrites()
                syncResult = runCancellableCatching {
                    withContext(ioDispatcher) { syncContentBlockersFn() }
                }.fold(onSuccess = { it }, onFailure = { Result.failure(it) })
                snapshot = withContext(ioDispatcher) {
                    val lists = blockListRepository.getAllBlockLists()
                    val count = runCancellableCatching { blockedHostCountFn() }
                        .getOrDefault(_state.value.blockedHostCount)
                    val lastFetched = prefsRepository.getContentBlockerLastFetchedMs()
                    val customUrl = prefsRepository.getCustomContentBlockersUrl()
                    ContentBlockerSnapshot(
                        blockLists = lists,
                        blockedHostCount = count,
                        lastFetchedMs = lastFetched,
                        customCatalogUrl = customUrl,
                        errorMessage = null,
                    )
                }
            } finally {
                _state.update { current ->
                    current.copy(
                        blockLists = snapshot?.blockLists ?: current.blockLists,
                        blockedHostCount = snapshot?.blockedHostCount ?: current.blockedHostCount,
                        contentBlockerLastFetchedMs = snapshot?.lastFetchedMs ?: current.contentBlockerLastFetchedMs,
                        customContentBlockersUrl = snapshot?.customCatalogUrl ?: current.customContentBlockersUrl,
                        isSyncingBlockLists = false,
                        blockListErrorMessage = syncResult.exceptionOrNull()?.let {
                            it.message ?: DEFAULT_BLOCKLIST_SYNC_ERROR
                        },
                    )
                }
            }
            if (syncResult.isSuccess) {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.BLOCKLIST_SYNCED))
            }
        }
    }

    private fun handleOpenCustomBlockerCatalogModal() {
        _state.update {
            it.copy(
                activeModal = GlobalSettingsModal.CustomBlockerCatalogUrl(
                    draftUrl = it.customContentBlockersUrl.orEmpty(),
                    error = null,
                ),
            )
        }
    }

    private fun handleUpdateCustomBlockerCatalogDraft(url: String) {
        _state.update { current ->
            val modal = current.activeModal as? GlobalSettingsModal.CustomBlockerCatalogUrl ?: return@update current
            current.copy(activeModal = modal.copy(draftUrl = url, error = null))
        }
    }

    private fun handleSubmitCustomBlockerCatalogUrl() {
        val modal = _state.value.activeModal as? GlobalSettingsModal.CustomBlockerCatalogUrl ?: return
        val normalized = AdminUrlValidators.normalizeStartUrl(modal.draftUrl).getOrElse { err ->
            _state.update {
                it.copy(
                    activeModal = modal.copy(error = err.message ?: DEFAULT_CATALOG_URL_ERROR),
                )
            }
            return
        }
        if (!AdminUrlValidators.isAllowedHttpsOrLoopbackUrl(normalized)) {
            _state.update {
                it.copy(activeModal = modal.copy(error = BLOCKLIST_HTTPS_REQUIRED_ERROR))
            }
            return
        }

        mutationCounter.incrementAndGet()
        _state.update {
            it.copy(
                customContentBlockersUrl = normalized,
                activeModal = null,
            )
        }
        enqueuePersistenceWrite {
            runCancellableCatching {
                prefsRepository.setCustomContentBlockersUrl(normalized)
            }.onSuccess {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.CATALOG_UPDATED))
            }.onFailure {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
                reloadLatestPrefsIntoState()
            }
        }
    }

    private fun handleResetCustomBlockerCatalogToBundled() {
        mutationCounter.incrementAndGet()
        _state.update {
            it.copy(
                customContentBlockersUrl = null,
                activeModal = if (it.activeModal is GlobalSettingsModal.CustomBlockerCatalogUrl) null else it.activeModal,
            )
        }
        enqueuePersistenceWrite {
            runCancellableCatching {
                prefsRepository.setCustomContentBlockersUrl(null)
            }.onSuccess {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.CATALOG_RESET))
            }.onFailure {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
                reloadLatestPrefsIntoState()
            }
        }
    }

    private suspend fun reloadEngineAndRefreshBlockLists(): Result<Unit> {
        val reloadResult = runCancellableCatching {
            withContext(ioDispatcher) { reloadContentBlockerEngineFn() }
        }.fold(onSuccess = { it }, onFailure = { Result.failure(it) })
        val updatedLists = withContext(ioDispatcher) { blockListRepository.getAllBlockLists() }
        val updatedCount = runCancellableCatching {
            withContext(ioDispatcher) { blockedHostCountFn() }
        }.getOrDefault(_state.value.blockedHostCount)
        _state.update { it.copy(blockLists = updatedLists, blockedHostCount = updatedCount) }
        return reloadResult
    }

    private fun reloadErrorMessageOrNull(result: Result<Unit>): String? =
        if (result.isFailure) {
            result.exceptionOrNull()?.message ?: DEFAULT_BLOCKLIST_RELOAD_ERROR
        } else {
            null
        }

    // --- AboutSettings, Debug & MaterialYouColors ---

    private fun handleTapAboutVersion() {
        val nextCount = _state.value.debugTapCount + 1
        if (nextCount >= DEBUG_UNLOCK_TAPS) {
            _state.update { it.copy(debugTapCount = 0) }
            emitEffect(GlobalSettingsEffect.NavigateToDebug)
        } else {
            _state.update { it.copy(debugTapCount = nextCount) }
        }
    }

    private fun handleLongPressAboutVersion() {
        _state.update { it.copy(debugTapCount = 0) }
        emitEffect(GlobalSettingsEffect.NavigateToDebug)
    }

    private fun loadDebugDiagnostics() {
        debugEnterJob?.cancel()
        _state.update {
            it.copy(
                diagnostics = it.diagnostics.copy(isLoading = true),
            )
        }
        debugEnterJob = viewModelScope.launch {
            awaitPendingPersistenceWrites()
            val diagnosticsResult = runCancellableCatching {
                loadDiagnosticsSnapshot(isVacuuming = _state.value.diagnostics.isVacuuming)
            }
            coroutineContext.ensureActive()
            diagnosticsResult.onSuccess { diagnostics ->
                _state.update { current ->
                    current.copy(
                        rustCoreVersion = diagnostics.rustCoreVersion,
                        diagnostics = diagnostics.copy(isVacuuming = current.diagnostics.isVacuuming),
                    )
                }
            }.onFailure {
                _state.update {
                    it.copy(diagnostics = it.diagnostics.copy(isLoading = false))
                }
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            }
        }
    }

    private fun handleCompactDatabase() {
        if (_state.value.diagnostics.isVacuuming || vacuumJob?.isActive == true) return
        _state.update {
            it.copy(diagnostics = it.diagnostics.copy(isVacuuming = true))
        }
        vacuumJob = viewModelScope.launch {
            var vacuumResult: Result<Unit> = Result.failure(IllegalStateException("Vacuum aborted"))
            var updatedDbSizes: Map<String, Long>? = null
            try {
                val vacuumDone = CompletableDeferred<Result<Unit>>()
                enqueuePersistenceWrite {
                    try {
                        val outcome = runCancellableCatching {
                            liteAppRepository.vacuum()
                        }
                        vacuumDone.complete(outcome)
                    } finally {
                        if (!vacuumDone.isCompleted) {
                            vacuumDone.complete(Result.failure(IllegalStateException("Vacuum aborted")))
                        }
                    }
                }
                vacuumResult = vacuumDone.await()
                if (vacuumResult.isSuccess) {
                    updatedDbSizes = runCancellableCatching {
                        withContext(ioDispatcher) { dbFileSizesProvider() }
                    }.getOrNull()
                }
            } finally {
                _state.update { current ->
                    current.copy(
                        diagnostics = current.diagnostics.copy(
                            isVacuuming = false,
                            dbFileSizesBytes = updatedDbSizes ?: current.diagnostics.dbFileSizesBytes,
                        ),
                    )
                }
            }
            if (vacuumResult.isSuccess) {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.DATABASE_COMPACTED))
            } else {
                emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            }
        }
    }

    private fun handleCopyColorHex(rawHex: String) {
        val trimmed = rawHex.trim()
        if (trimmed.isEmpty()) return
        emitEffect(GlobalSettingsEffect.CopyToClipboard(trimmed))
        emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.HEX_COPIED))
    }

    // --- Snapshot Loaders & Validators ---

    private fun launchRefresh(recomputeSandboxStorage: Boolean) {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            while (true) {
                awaitPendingPersistenceWrites()
                val seqBefore = mutationCounter.get()
                val snapshotResult = runCancellableCatching {
                    loadLightweightSnapshot(recomputeSandboxStorage = recomputeSandboxStorage)
                }
                coroutineContext.ensureActive()
                val snapshot = snapshotResult.getOrElse {
                    emitEffect(GlobalSettingsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
                    return@launch
                }
                if (mutationCounter.get() != seqBefore || hasPendingPersistenceWrites()) {
                    continue
                }
                applySnapshotToState(snapshot)
                break
            }
        }
    }

    private suspend fun reloadLatestPrefsIntoState() {
        if (hasQueuedPersistenceWrites()) return
        val seqBefore = mutationCounter.get()
        val snapshot = runCancellableCatching {
            loadLightweightSnapshot(recomputeSandboxStorage = false)
        }.getOrNull() ?: return
        if (mutationCounter.get() != seqBefore || hasQueuedPersistenceWrites()) return
        applySnapshotToState(snapshot)
    }

    private suspend fun loadLightweightSnapshot(
        recomputeSandboxStorage: Boolean,
    ): LightweightSnapshot = withContext(ioDispatcher) {
        val isDefaultBrowser = runCancellableCatching { browserRoleGateway.isDefaultBrowser() }.getOrDefault(false)
        val canRequestDefault = runCancellableCatching {
            browserRoleGateway.canRequestDefaultBrowserRole()
        }.getOrDefault(false)
        val isAutofillSupported = runCancellableCatching {
            browserRoleGateway.isAutofillSupported()
        }.getOrDefault(false)

        val toolbarPosition = prefsRepository.getToolbarPosition()
        val sortOrder = prefsRepository.getLiteAppsSortOrder()
        val createHomeScreenIcons = prefsRepository.isCreateHomeScreenIcons()
        val gesturesEnabled = prefsRepository.isGesturesEnabled()
        val openAfterDownloading = prefsRepository.isOpenAfterDownloading()
        val searchQueryUrl = prefsRepository.getSearchQueryUrl()
        val feedNotificationsEnabled = prefsRepository.isFeedNotificationsEnabled()
        val notificationsSyncFreqSec = prefsRepository.getNotificationsSyncFrequencySec()
        val trackingProtectionEnabled = prefsRepository.isTrackingProtectionEnabled()
        val trackingUrlsRemovedCount = prefsRepository.getTrackingUrlsRemovedCount()
        val contentBlockerLastFetchedMs = prefsRepository.getContentBlockerLastFetchedMs()
        val customContentBlockersUrl = prefsRepository.getCustomContentBlockersUrl()

        val (sandboxItems, totalTasks) = loadSandboxes(includeStorageBytes = recomputeSandboxStorage)
        val blockLists = blockListRepository.getAllBlockLists()
        val blockedHostCount = runCancellableCatching { blockedHostCountFn() }
            .getOrDefault(_state.value.blockedHostCount)
        val rustCoreVersion = runCancellableCatching {
            withContext(defaultDispatcher) { coreVersionFn() }
        }.getOrDefault(_state.value.rustCoreVersion)

        LightweightSnapshot(
            isDefaultBrowser = isDefaultBrowser,
            canRequestDefaultBrowserRole = canRequestDefault,
            isAutofillSupported = isAutofillSupported,
            toolbarPosition = toolbarPosition,
            defaultSortOrder = sortOrder,
            createHomeScreenIcons = createHomeScreenIcons,
            gesturesEnabled = gesturesEnabled,
            openAfterDownloading = openAfterDownloading,
            searchQueryUrl = searchQueryUrl,
            feedNotificationsEnabled = feedNotificationsEnabled,
            notificationsSyncFrequencySec = notificationsSyncFreqSec,
            trackingProtectionEnabled = trackingProtectionEnabled,
            trackingUrlsRemovedCount = trackingUrlsRemovedCount,
            sandboxes = sandboxItems,
            totalActiveBrowserTasks = totalTasks,
            blockLists = blockLists,
            blockedHostCount = blockedHostCount,
            contentBlockerLastFetchedMs = contentBlockerLastFetchedMs,
            customContentBlockersUrl = customContentBlockersUrl,
            rustCoreVersion = rustCoreVersion,
        )
    }

    private suspend fun loadSandboxes(includeStorageBytes: Boolean): Pair<List<SandboxItemUi>, Int> =
        withContext(ioDispatcher) {
            val liteApps = liteAppRepository.getAllLiteApps()
            val metadata = liteAppRepository.getSandboxMetadata()
            val activeTasks = runCancellableCatching {
                sandboxRuntimeGateway.snapshotActiveTasks()
            }.getOrDefault(ActiveSandboxTasksSnapshot())
            val storageBySandbox = if (includeStorageBytes) {
                Sandbox.entries.associateWith { sandbox ->
                    runCancellableCatching {
                        sandboxRuntimeGateway.computeStorageBytes(sandbox)
                    }.getOrNull()
                }
            } else {
                emptyMap()
            }
            val items = buildSandboxItems(
                liteApps = liteApps,
                metadata = metadata,
                activeTasks = activeTasks,
                storageBySandbox = storageBySandbox,
            )
            items to activeTasks.totalBrowserTasks
        }

    private fun buildSandboxItems(
        liteApps: List<com.litebox.core.model.LiteApp>,
        metadata: List<com.litebox.core.model.SandboxMetadata>,
        activeTasks: ActiveSandboxTasksSnapshot,
        storageBySandbox: Map<Sandbox, Long?>,
    ): List<SandboxItemUi> {
        val labelsBySandbox = metadata.associate { meta ->
            val label = meta.label?.trim()?.takeIf { it.isNotEmpty() && meta.sandbox.isRenameable() }
            meta.sandbox to label
        }
        val assignedCounts = liteApps.groupingBy { app ->
            Sandbox.fromProcessSuffix(app.sandbox.orEmpty())
        }.eachCount()
        return Sandbox.entries.map { sandbox ->
            SandboxItemUi(
                sandbox = sandbox,
                customLabel = labelsBySandbox[sandbox],
                assignedLiteAppCount = assignedCounts[sandbox] ?: 0,
                activeTaskCount = activeTasks.countsBySandbox[sandbox] ?: 0,
                storageBytes = storageBySandbox[sandbox],
                isClearing = sandbox in clearingSandboxes,
            )
        }
    }

    private suspend fun loadDiagnosticsSnapshot(isVacuuming: Boolean): DebugDiagnosticsUi =
        withContext(ioDispatcher) {
            val rustVersion = runCancellableCatching {
                withContext(defaultDispatcher) { coreVersionFn() }
            }.getOrDefault("")
            val pslSample = runCancellableCatching {
                withContext(defaultDispatcher) { effectiveTldPlusOneFn(PSL_SAMPLE_HOST) }
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: PSL_UNAVAILABLE_RESULT
            val timesLaunched = runCancellableCatching { prefsRepository.getTimesLaunched() }.getOrDefault(0L)
            val liteAppCount = runCancellableCatching { liteAppRepository.getAllLiteApps().size }.getOrDefault(0)
            val endpointCount = runCancellableCatching { liteAppRepository.countAllEndpoints() }.getOrDefault(0)
            val tagCount = runCancellableCatching { liteAppRepository.getAllTags().size }.getOrDefault(0)
            val unacknowledgedCount = runCancellableCatching {
                feedRepository.getUnacknowledgedEntries().size
            }.getOrDefault(0)
            val blockListCount = runCancellableCatching { blockListRepository.getAllBlockLists().size }.getOrDefault(0)
            val blockedHostCount = runCancellableCatching { blockedHostCountFn() }.getOrDefault(0L)
            val userAgentCount = runCancellableCatching {
                userAgentPresetRepository.getAllPresets().size
            }.getOrDefault(0)
            val dbSizes = runCancellableCatching { dbFileSizesProvider() }.getOrDefault(emptyMap())
            val totalCacheBytes = runCancellableCatching {
                webDataCleanerGateway.computeTotalCacheBytes()
            }.getOrDefault(0L)
            val iconCount = runCancellableCatching { iconCountProvider() }.getOrDefault(0)
            val workStatuses = runCancellableCatching {
                workScheduleGateway.getPeriodicWorkSummaries()
            }.getOrDefault(emptyList())

            DebugDiagnosticsUi(
                isLoading = false,
                appVersionName = appVersionName,
                appVersionCode = appVersionCode,
                rustCoreVersion = rustVersion,
                pslSampleResult = pslSample,
                timesLaunched = timesLaunched,
                liteAppCount = liteAppCount,
                endpointCount = endpointCount,
                tagCount = tagCount,
                unacknowledgedEntryCount = unacknowledgedCount,
                blockListCount = blockListCount,
                blockedHostCount = blockedHostCount,
                userAgentPresetCount = userAgentCount,
                dbFileSizesBytes = dbSizes,
                totalCacheBytes = totalCacheBytes,
                iconFileCount = iconCount,
                periodicWorkStatuses = workStatuses,
                isVacuuming = isVacuuming,
            )
        }

    private fun applySnapshotToState(snapshot: LightweightSnapshot) {
        _state.update { current ->
            val keepBlockerLists = current.isSyncingBlockLists ||
                syncBlockListJob?.isActive == true ||
                addBlockListJob?.isActive == true
            val mergedSandboxes = mergeSandboxItemsPreservingClearing(
                incoming = snapshot.sandboxes,
                existing = current.sandboxes,
            )
            current.copy(
                isDefaultBrowser = snapshot.isDefaultBrowser,
                canRequestDefaultBrowserRole = snapshot.canRequestDefaultBrowserRole,
                toolbarPosition = snapshot.toolbarPosition,
                defaultSortOrder = snapshot.defaultSortOrder,
                createHomeScreenIcons = snapshot.createHomeScreenIcons,
                gesturesEnabled = snapshot.gesturesEnabled,
                openAfterDownloading = snapshot.openAfterDownloading,
                searchQueryUrl = snapshot.searchQueryUrl,
                feedNotificationsEnabled = snapshot.feedNotificationsEnabled,
                notificationsSyncFrequencySec = snapshot.notificationsSyncFrequencySec,
                sandboxes = mergedSandboxes,
                totalActiveBrowserTasks = snapshot.totalActiveBrowserTasks,
                isAutofillSupported = snapshot.isAutofillSupported,
                trackingProtectionEnabled = snapshot.trackingProtectionEnabled,
                trackingUrlsRemovedCount = snapshot.trackingUrlsRemovedCount,
                blockLists = if (keepBlockerLists) current.blockLists else snapshot.blockLists,
                blockedHostCount = if (keepBlockerLists) current.blockedHostCount else snapshot.blockedHostCount,
                contentBlockerLastFetchedMs = if (keepBlockerLists) {
                    current.contentBlockerLastFetchedMs
                } else {
                    snapshot.contentBlockerLastFetchedMs
                },
                customContentBlockersUrl = snapshot.customContentBlockersUrl,
                rustCoreVersion = snapshot.rustCoreVersion,
            )
        }
    }

    private fun applyActiveTasksSnapshot(snapshot: ActiveSandboxTasksSnapshot) {
        _state.update { current ->
            current.copy(
                totalActiveBrowserTasks = snapshot.totalBrowserTasks,
                sandboxes = current.sandboxes.map { item ->
                    item.copy(activeTaskCount = snapshot.countsBySandbox[item.sandbox] ?: 0)
                },
            )
        }
    }

    private fun mergeSandboxItemsPreservingClearing(
        incoming: List<SandboxItemUi>,
        existing: List<SandboxItemUi>,
    ): List<SandboxItemUi> {
        val existingBySandbox = existing.associateBy { it.sandbox }
        return incoming.map { item ->
            val prev = existingBySandbox[item.sandbox]
            item.copy(
                storageBytes = item.storageBytes ?: prev?.storageBytes,
                isClearing = item.sandbox in clearingSandboxes || (prev?.isClearing == true && item.sandbox in clearingSandboxes),
            )
        }
    }

    private fun validateAddBlockListInput(
        rawName: String,
        rawUrl: String,
        existingLists: List<BlockList>,
    ): Result<ValidatedBlockListInput> {
        val trimmedUrl = rawUrl.trim()
        if (!LiteAppValidators.isNavigableStartUrl(trimmedUrl)) {
            return Result.failure(IllegalArgumentException(DEFAULT_BLOCKLIST_ADD_ERROR))
        }
        if (!AdminUrlValidators.isAllowedHttpsOrLoopbackUrl(trimmedUrl)) {
            return Result.failure(IllegalArgumentException(BLOCKLIST_HTTPS_REQUIRED_ERROR))
        }
        if (existingLists.any { it.sourceUrl == trimmedUrl }) {
            return Result.failure(IllegalArgumentException(BLOCKLIST_DUPLICATE_ERROR))
        }
        val trimmedName = rawName.trim()
        if (trimmedName.length > MAX_BLOCKLIST_NAME_LENGTH) {
            return Result.failure(IllegalArgumentException(BLOCKLIST_NAME_TOO_LONG_ERROR))
        }
        val hostFallback = trimmedUrl.toHttpUrlOrNull()?.host?.takeIf { it.isNotBlank() } ?: trimmedUrl
        return Result.success(
            ValidatedBlockListInput(
                name = trimmedName.ifEmpty { hostFallback },
                sourceUrl = trimmedUrl,
            ),
        )
    }

    // --- Single-Writer FIFO Queue & Helpers ---

    private suspend fun awaitPendingPersistenceWrites() {
        while (true) {
            val job = synchronized(persistenceQueueLock) { persistenceDrainJob } ?: return
            job.join()
        }
    }

    private fun hasPendingPersistenceWrites(): Boolean =
        synchronized(persistenceQueueLock) {
            persistenceDrainJob?.isActive == true || persistenceQueue.isNotEmpty()
        }

    private fun hasQueuedPersistenceWrites(): Boolean =
        synchronized(persistenceQueueLock) {
            persistenceQueue.isNotEmpty()
        }

    private fun enqueuePersistenceWrite(op: suspend () -> Unit) {
        synchronized(persistenceQueueLock) {
            persistenceQueue.addLast(op)
            if (persistenceDrainJob?.isActive != true) {
                val created = viewModelScope.launch(
                    context = ioDispatcher,
                    start = CoroutineStart.LAZY,
                ) {
                    drainPersistenceQueue()
                }
                persistenceDrainJob = created
                created.start()
            }
        }
    }

    private suspend fun drainPersistenceQueue() {
        try {
            while (true) {
                val next = synchronized(persistenceQueueLock) {
                    if (persistenceQueue.isEmpty()) {
                        persistenceDrainJob = null
                        null
                    } else {
                        persistenceQueue.removeFirst()
                    }
                } ?: return
                next()
            }
        } catch (ce: CancellationException) {
            synchronized(persistenceQueueLock) {
                persistenceDrainJob = null
                persistenceQueue.clear()
            }
            throw ce
        } catch (t: Throwable) {
            synchronized(persistenceQueueLock) {
                persistenceDrainJob = null
                persistenceQueue.clear()
            }
            throw t
        }
    }

    private fun emitEffect(effect: GlobalSettingsEffect) {
        val result = _effects.trySend(effect)
        if (!result.isSuccess) {
            viewModelScope.launch { _effects.send(effect) }
        }
    }

    private inline fun <T> runCancellableCatching(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        Result.failure(e)
    }

    private fun Sandbox.isRenameable(): Boolean =
        this != Sandbox.DEFAULT && this != Sandbox.INCOGNITO

    private data class ValidatedBlockListInput(
        val name: String,
        val sourceUrl: String,
    )

    private sealed interface BlockListCommitOutcome {
        data object Cancelled : BlockListCommitOutcome
        data object Duplicate : BlockListCommitOutcome
        data class Failed(val error: Throwable) : BlockListCommitOutcome
        data class Committed(val created: BlockList, val reloadResult: Result<Unit>) : BlockListCommitOutcome
    }

    private data class ContentBlockerSnapshot(
        val blockLists: List<BlockList>,
        val blockedHostCount: Long,
        val lastFetchedMs: Long,
        val customCatalogUrl: String?,
        val errorMessage: String?,
    )

    private data class LightweightSnapshot(
        val isDefaultBrowser: Boolean,
        val canRequestDefaultBrowserRole: Boolean,
        val isAutofillSupported: Boolean,
        val toolbarPosition: ToolbarPosition,
        val defaultSortOrder: LiteAppsSortOrder,
        val createHomeScreenIcons: Boolean,
        val gesturesEnabled: Boolean,
        val openAfterDownloading: Boolean,
        val searchQueryUrl: String,
        val feedNotificationsEnabled: Boolean,
        val notificationsSyncFrequencySec: Long,
        val trackingProtectionEnabled: Boolean,
        val trackingUrlsRemovedCount: Long,
        val sandboxes: List<SandboxItemUi>,
        val totalActiveBrowserTasks: Int,
        val blockLists: List<BlockList>,
        val blockedHostCount: Long,
        val contentBlockerLastFetchedMs: Long,
        val customContentBlockersUrl: String?,
        val rustCoreVersion: String,
    )

    companion object {
        private const val DEBUG_UNLOCK_TAPS: Int = 7
        private const val MAX_BLOCKLIST_NAME_LENGTH: Int = 128
        private const val PSL_SAMPLE_HOST: String = "sub.example.co.uk"
        private const val PSL_UNAVAILABLE_RESULT: String = "unavailable"
        private const val DEFAULT_SANDBOX_DISPLAY_NAME: String = "Default"
        private const val DEFAULT_SEARCH_URL_ERROR: String = "Invalid search URL"
        private const val DEFAULT_SANDBOX_LABEL_ERROR: String = "Invalid sandbox label"
        private const val DEFAULT_FEED_SYNC_ERROR: String = "Feed sync failed"
        private const val DEFAULT_BLOCKLIST_ADD_ERROR: String = "Enter a valid blocklist URL"
        private const val BLOCKLIST_HTTPS_REQUIRED_ERROR: String = "URL must use https:// or loopback http://"
        private const val BLOCKLIST_DUPLICATE_ERROR: String = "Blocklist URL already exists"
        private const val BLOCKLIST_NAME_TOO_LONG_ERROR: String = "Name exceeds 128 characters"
        private const val DEFAULT_BLOCKLIST_FETCH_ERROR: String = "Unable to fetch blocklist"
        private const val DEFAULT_BLOCKLIST_PARSE_ERROR: String = "Unable to parse blocklist hosts"
        private const val BLOCKLIST_EMPTY_HOSTS_ERROR: String = "No valid hosts found in blocklist"
        private const val DEFAULT_BLOCKLIST_COMMIT_ERROR: String = "Unable to save blocklist"
        private const val DEFAULT_BLOCKLIST_RELOAD_ERROR: String = "Unable to reload Content Blocker engine"
        private const val DEFAULT_BLOCKLIST_SYNC_ERROR: String = "Unable to sync blocklists"
        private const val DEFAULT_CATALOG_URL_ERROR: String = "Invalid catalog URL"
    }
}
