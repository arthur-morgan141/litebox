package com.litebox.feature.browser.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.litebox.core.database.BlockListRepository
import com.litebox.core.database.LiteAppRepository
import com.litebox.core.database.UserAgentPresetRepository
import com.litebox.core.model.BlockList
import com.litebox.core.model.BlockListSource
import com.litebox.core.model.BrowserDestination
import com.litebox.core.model.CoreWebViewSettings
import com.litebox.core.model.DEFAULT_LITE_APP_KEY
import com.litebox.core.model.DayNightMode
import com.litebox.core.model.Endpoint
import com.litebox.core.model.EndpointRole
import com.litebox.core.model.LiteApp
import com.litebox.core.model.LiteAppLaunchRequest
import com.litebox.core.model.LiteAppValidators
import com.litebox.core.model.PendingUrlAction
import com.litebox.core.model.PermissionCategory
import com.litebox.core.model.PermissionState
import com.litebox.core.model.Permissions
import com.litebox.core.model.Sandbox
import com.litebox.core.model.Tag
import com.litebox.core.model.UserAgentPreset
import com.litebox.core.model.UserAgentSource
import com.litebox.core.network.HttpFetcher
import com.litebox.core.prefs.PrefsRepository
import com.litebox.core.rustbridge.RustCoreBridge
import com.litebox.core.ui.fonts.FontDiskStore
import com.litebox.core.ui.fonts.InstalledFont
import com.litebox.core.ui.icons.LiteAppIconStore
import com.litebox.feature.browser.DiscoveredPageMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.litebox_core.ParsedHostsResult
import uniffi.litebox_core.UserAgentResolution
import java.io.File
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

/**
 * Dedicated ViewModel for all 9 per-Lite-App settings screens and 11 in-window modals.
 *
 * Enforces fail-closed `:incognito` lockout (`isIncognitoProcess == true`) across every bind and mutation,
 * serializes DB mutations via a FIFO single-writer queue, and notifies `BrowserViewModel` of persisted changes.
 */
class LiteAppSettingsViewModel(
    private val liteAppRepository: LiteAppRepository,
    private val userAgentPresetRepository: UserAgentPresetRepository,
    private val blockListRepository: BlockListRepository,
    private val prefsRepository: PrefsRepository,
    private val httpFetcher: HttpFetcher,
    private val endpointTester: EndpointTester,
    private val filesDir: File,
    private val isIncognitoProcess: Boolean,
    private val chromeMajorVersionProvider: () -> String = { LiteAppSettingsUiState.DEFAULT_CHROME_MAJOR_VERSION },
    private val resolveUserAgentFn: (String, String?) -> UserAgentResolution = RustCoreBridge::resolveUserAgent,
    private val parseHostsTextFn: suspend (String) -> ParsedHostsResult,
    private val seedBundledUserAgentsIfEmptyFn: suspend () -> Unit = {},
    private val seedBundledBlockListsIfEmptyFn: suspend () -> Unit = {},
    private val ensureContentBlockerHydratedFn: suspend () -> Result<Unit> = { Result.success(Unit) },
    private val reloadContentBlockerEngineFn: suspend () -> Result<Unit> = { Result.success(Unit) },
    private val blockedHostCountFn: suspend () -> Long = { 0L },
    private val syncContentBlockersFn: suspend () -> Result<Unit> = { Result.success(Unit) },
    private val fetchFaviconPngFn: suspend (String) -> Result<ByteArray> = {
        Result.failure(UnsupportedOperationException("Favicon fetcher not configured"))
    },
    private val downloadBundledFontsFn: suspend () -> Result<Unit> = {
        Result.failure(UnsupportedOperationException("Font downloader not configured"))
    },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clock: () -> Long = System::currentTimeMillis,
) : ViewModel() {
    private val _state = MutableStateFlow(
        LiteAppSettingsUiState(
            isIncognito = isIncognitoProcess,
            chromeMajorVersion = resolveChromeMajorVersionSafe(),
        ),
    )
    val state: StateFlow<LiteAppSettingsUiState> = _state.asStateFlow()

    private val _effects = Channel<LiteAppSettingsEffect>(Channel.BUFFERED)
    val effects: Flow<LiteAppSettingsEffect> = _effects.receiveAsFlow()

    private val persistenceQueueLock = Any()
    private val persistenceQueue = ArrayDeque<suspend () -> Unit>()
    private var persistenceDrainJob: Job? = null

    @Volatile
    private var currentLiteApp: LiteApp? = null
    private var boundActivePageUrl: String? = null
    @Volatile
    private var bindingGeneration: Long = 0L

    private var bindJob: Job? = null
    private var hostRefreshJob: Job? = null
    private var testJob: Job? = null
    private var addBlockListJob: Job? = null
    private var addBlockListCancelFlag: AtomicBoolean? = null
    private var iconFetchJob: Job? = null
    private var syncBlockListJob: Job? = null
    private var fontDownloadJob: Job? = null
    private var fontListJob: Job? = null
    private var fontSelectJob: Job? = null
    private var uaPreviewJob: Job? = null
    private var sandboxSwitchJob: Job? = null
    private var deleteJob: Job? = null
    private var iconMutationCounter: Long = 0L
    private val inFlightEndpointInserts = HashSet<PendingEndpointInsert>()

    /** Binds [liteAppKey] and passive [discoveredPageMetadata] for editing, refusing all loads in `:incognito`. */
    fun bindLiteApp(
        liteAppKey: String,
        discoveredPageMetadata: DiscoveredPageMetadata?,
        activePageUrl: String? = null,
        forceReload: Boolean = false,
    ) {
        if (isIncognitoProcess) {
            resetToLockedIncognitoState()
            return
        }

        val trimmedKey = liteAppKey.trim()
        if (trimmedKey.isEmpty() || trimmedKey == DEFAULT_LITE_APP_KEY) {
            resetToUnboundState()
            return
        }

        val cleanActiveUrl = activePageUrl?.trim()?.takeIf { it.isNotEmpty() }
        val currentState = _state.value
        if (!forceReload && currentState.liteAppKey == trimmedKey && currentLiteApp != null && !currentState.isLoading) {
            boundActivePageUrl = cleanActiveUrl
            _state.update { it.copy(discoveredPageMetadata = discoveredPageMetadata) }
            return
        }

        cancelTransientJobs(cancelBind = true, cancelDelete = false)
        val bindGeneration = ++bindingGeneration
        currentLiteApp = null
        boundActivePageUrl = cleanActiveUrl
        val isKeySwitch = currentState.liteAppKey != trimmedKey
        _state.update {
            if (isKeySwitch) {
                LiteAppSettingsUiState(
                    isIncognito = false,
                    isLoading = true,
                    liteAppKey = trimmedKey,
                    discoveredPageMetadata = discoveredPageMetadata,
                    chromeMajorVersion = it.chromeMajorVersion,
                )
            } else {
                it.copy(
                    isLoading = true,
                    liteAppKey = trimmedKey,
                    discoveredPageMetadata = discoveredPageMetadata,
                    themeHexValidationError = null,
                    blockListError = null,
                    fontDownloadError = null,
                    isUpdatingIcon = false,
                    isSyncingBlockLists = false,
                    isDownloadingFonts = false,
                    endpointTestState = EndpointTestState(),
                    activeModal = null,
                )
            }
        }

        val activeDeleteJob = deleteJob
        bindJob = viewModelScope.launch {
            activeDeleteJob?.join()
            awaitPendingPersistenceWrites()
            val snapshot = withContext(ioDispatcher) { loadBoundSnapshot(trimmedKey) }
            coroutineContext.ensureActive()
            if (bindingGeneration != bindGeneration) return@launch

            if (snapshot == null) {
                resetToUnboundState()
                return@launch
            }

            val uaPreview = resolveUserAgentPreviewSafe(snapshot.chromeMajor, snapshot.liteApp.settings.userAgent)
            coroutineContext.ensureActive()
            if (bindingGeneration != bindGeneration) return@launch

            currentLiteApp = snapshot.liteApp
            _state.value = LiteAppSettingsUiState(
                isIncognito = false,
                isLoading = false,
                liteAppKey = snapshot.liteApp.key,
                liteAppName = snapshot.liteApp.name,
                startUrl = snapshot.liteApp.startUrl,
                sandbox = Sandbox.fromProcessSuffix(snapshot.liteApp.sandbox.orEmpty()),
                sandboxLabels = snapshot.sandboxLabels,
                themeColorHex = snapshot.liteApp.themeColorHex,
                iconFile = snapshot.iconFile,
                iconVersion = snapshot.iconVersion,
                discoveredPageMetadata = _state.value.discoveredPageMetadata,
                settings = snapshot.liteApp.settings,
                permissions = snapshot.liteApp.permissions,
                globalDayNightMode = snapshot.globalDayNightMode,
                userAgentPresets = snapshot.userAgentPresets,
                userAgentPreview = uaPreview,
                chromeMajorVersion = snapshot.chromeMajor,
                allTags = snapshot.allTags,
                assignedTagNames = snapshot.assignedTagNames,
                endpointsByRole = snapshot.endpointsByRole,
                blockLists = snapshot.blockLists,
                blockedHostCount = snapshot.blockedHostCount,
                contentBlockerLastFetchedMs = snapshot.contentBlockerLastFetchedMs,
                blockListError = snapshot.hydrateError,
                installedFonts = snapshot.installedFonts,
                selectedReaderFontPath = snapshot.selectedReaderFontPath,
            )
        }
    }

    /** Refreshes persisted snapshots on host resume while preserving open modals and active icon/form work. */
    fun refreshOnHostStart(
        liteAppKey: String,
        discoveredPageMetadata: DiscoveredPageMetadata?,
        activePageUrl: String? = null,
    ) {
        if (isIncognitoProcess) {
            resetToLockedIncognitoState()
            return
        }

        val trimmedKey = liteAppKey.trim()
        if (trimmedKey.isEmpty() || trimmedKey == DEFAULT_LITE_APP_KEY) {
            resetToUnboundState()
            return
        }

        val cleanActiveUrl = activePageUrl?.trim()?.takeIf { it.isNotEmpty() }
        val currentState = _state.value
        if (currentState.liteAppKey != trimmedKey || (currentLiteApp == null && bindJob?.isActive != true)) {
            bindLiteApp(
                liteAppKey = trimmedKey,
                discoveredPageMetadata = discoveredPageMetadata,
                activePageUrl = cleanActiveUrl,
                forceReload = true,
            )
            return
        }

        boundActivePageUrl = cleanActiveUrl
        _state.update { it.copy(discoveredPageMetadata = discoveredPageMetadata) }
        if (currentState.isLoading) {
            return
        }

        hostRefreshJob?.cancel()
        val expectedGeneration = bindingGeneration
        val activeDeleteJob = deleteJob
        hostRefreshJob = viewModelScope.launch {
            activeDeleteJob?.join()
            awaitPendingPersistenceWrites()
            val iconSeqBefore = iconMutationCounter
            val snapshot = withContext(ioDispatcher) { loadBoundSnapshot(trimmedKey) }
            coroutineContext.ensureActive()
            if (bindingGeneration != expectedGeneration) return@launch

            if (snapshot == null) {
                resetToUnboundState()
                return@launch
            }

            val uaPreview = if (uaPreviewJob?.isActive != true) {
                resolveUserAgentPreviewSafe(snapshot.chromeMajor, snapshot.liteApp.settings.userAgent)
            } else {
                null
            }
            coroutineContext.ensureActive()
            if (bindingGeneration != expectedGeneration) return@launch

            val pendingWrites = hasPendingPersistenceWrites()
            if (!pendingWrites) {
                currentLiteApp = snapshot.liteApp
            }
            _state.update { current ->
                val keepLocalDbFields = pendingWrites
                val keepIcon = current.isUpdatingIcon ||
                    iconFetchJob?.isActive == true ||
                    iconMutationCounter != iconSeqBefore
                val keepBlockLists = current.isSyncingBlockLists ||
                    syncBlockListJob?.isActive == true ||
                    addBlockListJob?.isActive == true
                val keepFonts = current.isDownloadingFonts ||
                    fontDownloadJob?.isActive == true ||
                    fontSelectJob?.isActive == true
                val keepUaPreview = keepLocalDbFields || uaPreviewJob?.isActive == true || uaPreview == null

                val resolvedLiteApp = if (keepLocalDbFields) currentLiteApp else snapshot.liteApp
                val nextIconFile = if (keepIcon) current.iconFile else snapshot.iconFile
                val nextIconVersion = when {
                    keepIcon -> current.iconVersion
                    snapshot.iconFile != null -> {
                        if (current.iconFile?.canonicalPath == snapshot.iconFile.canonicalPath) {
                            maxOf(current.iconVersion, snapshot.iconVersion)
                        } else {
                            maxOf(snapshot.iconVersion, current.iconVersion + 1L)
                        }
                    }
                    current.iconFile != null -> maxOf(clock(), current.iconVersion + 1L)
                    else -> current.iconVersion
                }

                current.copy(
                    isIncognito = false,
                    isLoading = false,
                    liteAppKey = snapshot.liteApp.key,
                    liteAppName = resolvedLiteApp?.name ?: current.liteAppName,
                    startUrl = resolvedLiteApp?.startUrl ?: current.startUrl,
                    sandbox = resolvedLiteApp?.let { Sandbox.fromProcessSuffix(it.sandbox.orEmpty()) } ?: current.sandbox,
                    sandboxLabels = snapshot.sandboxLabels,
                    themeColorHex = if (keepLocalDbFields) current.themeColorHex else snapshot.liteApp.themeColorHex,
                    iconFile = nextIconFile,
                    iconVersion = nextIconVersion,
                    settings = if (keepLocalDbFields) current.settings else snapshot.liteApp.settings,
                    permissions = if (keepLocalDbFields) current.permissions else snapshot.liteApp.permissions,
                    globalDayNightMode = snapshot.globalDayNightMode,
                    userAgentPresets = if (keepLocalDbFields) current.userAgentPresets else snapshot.userAgentPresets,
                    userAgentPreview = if (keepUaPreview) current.userAgentPreview else uaPreview,
                    chromeMajorVersion = snapshot.chromeMajor,
                    allTags = if (keepLocalDbFields) current.allTags else snapshot.allTags,
                    assignedTagNames = if (keepLocalDbFields) current.assignedTagNames else snapshot.assignedTagNames,
                    endpointsByRole = if (keepLocalDbFields) current.endpointsByRole else snapshot.endpointsByRole,
                    blockLists = if (keepBlockLists) current.blockLists else snapshot.blockLists,
                    blockedHostCount = if (keepBlockLists) current.blockedHostCount else snapshot.blockedHostCount,
                    contentBlockerLastFetchedMs = if (keepBlockLists) {
                        current.contentBlockerLastFetchedMs
                    } else {
                        snapshot.contentBlockerLastFetchedMs
                    },
                    blockListError = if (keepBlockLists) {
                        current.blockListError
                    } else {
                        snapshot.hydrateError ?: current.blockListError
                    },
                    installedFonts = if (keepFonts) current.installedFonts else snapshot.installedFonts,
                    selectedReaderFontPath = if (keepFonts) {
                        current.selectedReaderFontPath
                    } else {
                        snapshot.selectedReaderFontPath
                    },
                )
            }
        }
    }

    /** Handles a typed user event from any of the 9 per-Lite-App settings screens or 11 modals. */
    fun onEvent(event: LiteAppSettingsEvent) {
        when (event) {
            LiteAppSettingsEvent.DismissModal -> handleDismissModal()
            LiteAppSettingsEvent.ClearEndpointTest -> clearEndpointTestInternal()
            LiteAppSettingsEvent.DismissBlockListError -> _state.update { it.copy(blockListError = null) }
            is LiteAppSettingsEvent.CopyColorHex -> handleCopyColorHex(event.hexColor)

            // Identity, Icon, Sandbox & Deletion
            LiteAppSettingsEvent.OpenEditIdentityModal -> openModal {
                LiteAppSettingsModal.EditIdentity(name = it.liteAppName, startUrl = it.startUrl)
            }
            is LiteAppSettingsEvent.UpdateEditIdentityFields -> updateEditIdentityFields(event.name, event.startUrl)
            is LiteAppSettingsEvent.SaveIdentity -> handleSaveIdentity(event.name, event.startUrl)
            LiteAppSettingsEvent.OpenIconActionsModal -> openModal {
                LiteAppSettingsModal.IconActions(
                    discoveredFaviconUrl = it.discoveredPageMetadata?.faviconUrl,
                    hasCustomIcon = it.iconFile != null,
                    isUpdatingIcon = it.isUpdatingIcon,
                )
            }
            LiteAppSettingsEvent.RequestPickIconFromDevice -> {
                if (!guardMutable()) return
                emitEffect(LiteAppSettingsEffect.LaunchIconPicker)
            }
            is LiteAppSettingsEvent.SaveIconPngBytes -> saveIconPngBytesInternal(event.pngBytes)
            LiteAppSettingsEvent.FetchDiscoveredFavicon -> handleFetchDiscoveredFavicon()
            LiteAppSettingsEvent.ResetIconToMonogram -> handleResetIconToMonogram()
            LiteAppSettingsEvent.OpenSandboxPicker -> openModal { LiteAppSettingsModal.SandboxPicker }
            is LiteAppSettingsEvent.SelectSandbox -> handleSelectSandbox(event.sandbox)
            LiteAppSettingsEvent.RequestDeleteLiteApp -> openModal {
                LiteAppSettingsModal.ConfirmDeleteLiteApp(it.liteAppName)
            }
            LiteAppSettingsEvent.ConfirmDeleteLiteApp -> handleConfirmDeleteLiteApp()

            // Behavior Settings
            is LiteAppSettingsEvent.SetFullScreen ->
                updateWebSettings(reloadWebView = false) { it.copy(fullScreen = event.enabled) }
            is LiteAppSettingsEvent.SetFrameless ->
                updateWebSettings(reloadWebView = false) { it.copy(frameless = event.enabled) }
            is LiteAppSettingsEvent.SetPullToRefresh ->
                updateWebSettings(reloadWebView = false) { it.copy(pullToRefresh = event.enabled) }
            is LiteAppSettingsEvent.SetJavaScript ->
                updateWebSettings(reloadWebView = true) { it.copy(javascript = event.enabled) }
            is LiteAppSettingsEvent.SetLoadImages ->
                updateWebSettings(reloadWebView = true) { it.copy(loadImages = event.enabled) }
            is LiteAppSettingsEvent.SetSaveData ->
                updateWebSettings(reloadWebView = true) { it.copy(saveData = event.enabled) }
            is LiteAppSettingsEvent.SetOpenLinksMode ->
                updateWebSettings(reloadWebView = false) { it.copy(openLinks = event.mode) }
            is LiteAppSettingsEvent.SetAllowAppLaunches ->
                updateWebSettings(reloadWebView = false) { it.copy(allowAppLaunches = event.enabled) }
            is LiteAppSettingsEvent.SetAllowAppInstalls ->
                updateWebSettings(reloadWebView = false) { it.copy(allowAppInstalls = event.enabled) }

            // Privacy & Permissions Settings
            is LiteAppSettingsEvent.SetBlockMalware ->
                updateWebSettings(reloadWebView = true) { it.copy(blockMalware = event.enabled) }
            is LiteAppSettingsEvent.SetBlockPopups ->
                updateWebSettings(reloadWebView = false) { it.copy(blockPopups = event.enabled) }
            is LiteAppSettingsEvent.SetBlockThirdPartyCookies ->
                updateWebSettings(reloadWebView = true) { it.copy(blockThirdPartyCookies = event.enabled) }
            is LiteAppSettingsEvent.SetPermission -> handleSetPermission(event.category, event.state)
            LiteAppSettingsEvent.ResetAllPermissions -> handleResetAllPermissions()

            // Theme & Appearance Settings
            is LiteAppSettingsEvent.SelectThemeColorHex -> handleSelectThemeColorHex(event.hexColor)
            is LiteAppSettingsEvent.ApplyCustomThemeColorHex -> handleApplyCustomThemeColorHex(event.rawHex)
            is LiteAppSettingsEvent.SetDayNightMode ->
                updateWebSettings(reloadWebView = false) { it.copy(dayNightMode = event.mode) }
            is LiteAppSettingsEvent.SetAllowDarkening ->
                updateWebSettings(reloadWebView = false) { it.copy(allowDarkening = event.enabled) }
            is LiteAppSettingsEvent.SetTextZoom ->
                updateWebSettings(reloadWebView = false) {
                    it.copy(textZoom = event.zoomPercent.coerceIn(MIN_TEXT_ZOOM, MAX_TEXT_ZOOM))
                }
            LiteAppSettingsEvent.OpenReaderFontPicker -> handleOpenReaderFontPicker()
            is LiteAppSettingsEvent.SelectReaderFont -> handleSelectReaderFont(event.canonicalPath)
            LiteAppSettingsEvent.DownloadReaderFonts -> handleDownloadReaderFonts()

            // User-Agent Settings
            is LiteAppSettingsEvent.SelectUserAgent -> handleSelectUserAgent(event.userAgentValue)
            LiteAppSettingsEvent.OpenAddUserAgentPresetModal -> openModal { LiteAppSettingsModal.EditUserAgentPreset() }
            is LiteAppSettingsEvent.OpenEditUserAgentPresetModal -> handleOpenEditUserAgentPresetModal(event.preset)
            is LiteAppSettingsEvent.UpdateEditUserAgentPresetFields ->
                updateEditUserAgentPresetFields(event.title, event.userAgent)
            is LiteAppSettingsEvent.SaveUserAgentPreset ->
                handleSaveUserAgentPreset(event.editingId, event.title, event.userAgent)
            is LiteAppSettingsEvent.DeleteUserAgentPreset -> handleDeleteUserAgentPreset(event.preset)

            // Tags Settings
            is LiteAppSettingsEvent.ToggleTag -> handleToggleTag(event.tag, event.assigned)
            LiteAppSettingsEvent.OpenAddTagModal -> openModal { LiteAppSettingsModal.AddTag() }
            is LiteAppSettingsEvent.UpdateAddTagName -> updateAddTagName(event.name)
            is LiteAppSettingsEvent.CreateAndAssignTag -> handleCreateAndAssignTag(event.rawName)

            // Endpoints Settings
            is LiteAppSettingsEvent.OpenAddEndpointModal -> handleOpenAddEndpointModal(event)
            is LiteAppSettingsEvent.OpenEditEndpointModal -> handleOpenEditEndpointModal(event.endpoint)
            is LiteAppSettingsEvent.UpdateEditEndpointFields ->
                updateEditEndpointFields(event.name, event.url, event.selector)
            is LiteAppSettingsEvent.SaveEndpoint ->
                handleSaveEndpoint(event.role, event.editingId, event.name, event.url, event.selector)
            is LiteAppSettingsEvent.ToggleEndpointEnabled ->
                handleToggleEndpointEnabled(event.endpointId, event.enabled)
            is LiteAppSettingsEvent.RequestDeleteEndpoint -> openModal {
                LiteAppSettingsModal.ConfirmDeleteEndpoint(event.endpoint)
            }
            is LiteAppSettingsEvent.ConfirmDeleteEndpoint -> handleConfirmDeleteEndpoint(event.endpoint)
            is LiteAppSettingsEvent.TestEndpoint -> handleTestEndpoint(event.role, event.url, event.selector)
            is LiteAppSettingsEvent.AddDiscoveredFeed -> handleAddDiscoveredFeed(event.feedUrl)

            // Content Blocker Catalog Settings
            LiteAppSettingsEvent.RefreshBlockLists -> handleRefreshBlockLists()
            is LiteAppSettingsEvent.ToggleBlockListEnabled ->
                handleToggleBlockListEnabled(event.id, event.enabled)
            LiteAppSettingsEvent.OpenAddBlockListModal -> handleOpenAddBlockListModal()
            is LiteAppSettingsEvent.UpdateAddBlockListFields ->
                updateAddBlockListFields(event.name, event.url)
            LiteAppSettingsEvent.SubmitAddBlockList -> handleSubmitAddBlockList()
            is LiteAppSettingsEvent.RequestDeleteBlockList -> handleRequestDeleteBlockList(event.blockList)
            is LiteAppSettingsEvent.ConfirmDeleteBlockList -> handleConfirmDeleteBlockList(event.blockList)
        }
    }

    /** Persists picked PNG bytes from the system image picker into `<filesDir>/icons/<key>.png`. */
    fun onIconPngBytesPicked(pngBytes: ByteArray) {
        saveIconPngBytesInternal(pngBytes)
    }

    /** Reports an icon pick/decode failure while clearing any in-flight icon loading state. */
    fun onIconPickFailed() {
        if (!guardMutable()) return
        _state.update {
            it.copy(
                isUpdatingIcon = false,
                activeModal = updateIconActionsModalUpdating(it.activeModal, isUpdating = false),
            )
        }
        emitEffect(LiteAppSettingsEffect.ShowToast(SettingsToastKey.ICON_PICK_FAILED))
    }

    /** Suspends until all queued FIFO persistence writes have drained cleanly. */
    internal suspend fun awaitPendingPersistenceWrites() {
        while (true) {
            val job = synchronized(persistenceQueueLock) { persistenceDrainJob } ?: return
            job.join()
        }
    }

    override fun onCleared() {
        super.onCleared()
        bindingGeneration++
        cancelTransientJobs(cancelBind = true, cancelDelete = true)
        synchronized(persistenceQueueLock) {
            persistenceDrainJob?.cancel()
            persistenceDrainJob = null
            persistenceQueue.clear()
            inFlightEndpointInserts.clear()
        }
    }

    // --- Modal & Guard Helpers ---

    private fun guardMutable(): Boolean {
        if (isIncognitoProcess) {
            emitEffect(LiteAppSettingsEffect.ShowToast(SettingsToastKey.INCOGNITO_LOCKED))
            return false
        }
        val current = _state.value
        if (current.isIncognito || current.isLoading || current.liteAppKey.isNullOrBlank() || currentLiteApp == null) {
            return false
        }
        return true
    }

    private inline fun openModal(factory: (LiteAppSettingsUiState) -> LiteAppSettingsModal) {
        if (!guardMutable()) return
        _state.update { it.copy(activeModal = factory(it)) }
    }

    private fun handleDismissModal() {
        val active = _state.value.activeModal
        if (active is LiteAppSettingsModal.AddBlockList) {
            addBlockListCancelFlag?.set(true)
            addBlockListCancelFlag = null
            addBlockListJob?.cancel()
            addBlockListJob = null
        }
        if (active is LiteAppSettingsModal.EditEndpoint) {
            clearEndpointTestInternal()
        }
        _state.update { it.copy(activeModal = null) }
    }

    private fun handleCopyColorHex(rawHex: String) {
        if (isIncognitoProcess) {
            emitEffect(LiteAppSettingsEffect.ShowToast(SettingsToastKey.INCOGNITO_LOCKED))
            return
        }
        val trimmed = rawHex.trim()
        if (trimmed.isEmpty()) return
        emitEffect(LiteAppSettingsEffect.CopyToClipboard(trimmed))
        emitEffect(LiteAppSettingsEffect.ShowToast(SettingsToastKey.HEX_COPIED))
    }

    // --- Identity, Icon, Sandbox & Delete ---

    private fun updateEditIdentityFields(name: String, startUrl: String) {
        if (!guardMutable()) return
        _state.update { current ->
            val modal = current.activeModal as? LiteAppSettingsModal.EditIdentity ?: return@update current
            current.copy(activeModal = modal.copy(name = name, startUrl = startUrl, validationError = null))
        }
    }

    private fun handleSaveIdentity(name: String, startUrl: String) {
        if (!guardMutable()) return
        val key = _state.value.liteAppKey ?: return
        val baseApp = currentLiteApp ?: return

        val validated = when (val result = SettingsValidators.validateIdentity(name, startUrl)) {
            is ValidationResult.Invalid -> {
                _state.update {
                    it.copy(
                        activeModal = LiteAppSettingsModal.EditIdentity(
                            name = name,
                            startUrl = startUrl,
                            validationError = result.error,
                        ),
                    )
                }
                return
            }
            is ValidationResult.Valid -> result.value
        }

        currentLiteApp = baseApp.copy(name = validated.name, startUrl = validated.startUrl)
        _state.update {
            it.copy(
                liteAppName = validated.name,
                startUrl = validated.startUrl,
                activeModal = null,
            )
        }
        val expectedGeneration = bindingGeneration
        enqueuePersistenceWrite {
            val latest = liteAppRepository.getByKey(key) ?: baseApp
            liteAppRepository.upsertLiteApp(
                latest.copy(name = validated.name, startUrl = validated.startUrl),
            )
            if (bindingGeneration == expectedGeneration) {
                emitEffect(LiteAppSettingsEffect.NotifyBrowserChanged(reloadWebView = false))
            }
        }
        emitEffect(LiteAppSettingsEffect.ShowToast(SettingsToastKey.IDENTITY_SAVED))
    }

    private fun saveIconPngBytesInternal(pngBytes: ByteArray) {
        if (!guardMutable()) return
        val key = _state.value.liteAppKey ?: return
        if (_state.value.isUpdatingIcon || iconFetchJob?.isActive == true) return

        val expectedGeneration = bindingGeneration
        val payloadCopy = pngBytes.copyOf()
        iconMutationCounter++
        setIconUpdating(true)
        iconFetchJob = viewModelScope.launch {
            writeIconPngAndUpdateState(key = key, pngBytes = payloadCopy, expectedGeneration = expectedGeneration)
        }
    }

    private fun handleFetchDiscoveredFavicon() {
        if (!guardMutable()) return
        val key = _state.value.liteAppKey ?: return
        if (_state.value.isUpdatingIcon || iconFetchJob?.isActive == true) return

        val faviconUrl = _state.value.discoveredPageMetadata?.faviconUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (faviconUrl == null || !SettingsValidators.isAllowedHttpsOrLoopbackUrl(faviconUrl)) {
            emitEffect(LiteAppSettingsEffect.ShowToast(SettingsToastKey.INVALID_INPUT))
            return
        }

        val expectedGeneration = bindingGeneration
        iconMutationCounter++
        setIconUpdating(true)
        iconFetchJob = viewModelScope.launch {
            val fetchedBytes = try {
                withContext(ioDispatcher) { fetchFaviconPngFn(faviconUrl) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            coroutineContext.ensureActive()
            if (bindingGeneration != expectedGeneration) return@launch
            val pngBytes = fetchedBytes.getOrElse {
                finishIconUpdateFailed()
                return@launch
            }
            writeIconPngAndUpdateState(key = key, pngBytes = pngBytes, expectedGeneration = expectedGeneration)
        }
    }

    private suspend fun writeIconPngAndUpdateState(
        key: String,
        pngBytes: ByteArray,
        expectedGeneration: Long,
    ) {
        val result = LiteAppIconStore.writeIconPng(filesDir, key, pngBytes, ioDispatcher)
        coroutineContext.ensureActive()
        if (bindingGeneration != expectedGeneration) return
        val info = result.getOrElse {
            finishIconUpdateFailed()
            return
        }
        iconMutationCounter++
        _state.update { current ->
            current.copy(
                iconFile = info.file,
                iconVersion = maxOf(info.lastModifiedMs, current.iconVersion + 1L),
                isUpdatingIcon = false,
                activeModal = if (current.activeModal is LiteAppSettingsModal.IconActions) {
                    null
                } else {
                    current.activeModal
                },
            )
        }
        emitEffect(LiteAppSettingsEffect.NotifyBrowserChanged(reloadWebView = false))
        emitEffect(LiteAppSettingsEffect.ShowToast(SettingsToastKey.ICON_UPDATED))
    }

    private fun handleResetIconToMonogram() {
        if (!guardMutable()) return
        val key = _state.value.liteAppKey ?: return
        if (_state.value.isUpdatingIcon || iconFetchJob?.isActive == true) return

        val expectedGeneration = bindingGeneration
        iconMutationCounter++
        setIconUpdating(true)
        iconFetchJob = viewModelScope.launch {
            val deleted = LiteAppIconStore.deleteIcon(filesDir, key, ioDispatcher)
            coroutineContext.ensureActive()
            if (bindingGeneration != expectedGeneration) return@launch
            if (deleted.isFailure) {
                finishIconUpdateFailed()
                return@launch
            }
            iconMutationCounter++
            _state.update { current ->
                current.copy(
                    iconFile = null,
                    iconVersion = maxOf(clock(), current.iconVersion + 1L),
                    isUpdatingIcon = false,
                    activeModal = if (current.activeModal is LiteAppSettingsModal.IconActions) {
                        null
                    } else {
                        current.activeModal
                    },
                )
            }
            emitEffect(LiteAppSettingsEffect.NotifyBrowserChanged(reloadWebView = false))
            emitEffect(LiteAppSettingsEffect.ShowToast(SettingsToastKey.ICON_RESET))
        }
    }

    private fun setIconUpdating(updating: Boolean) {
        _state.update {
            it.copy(
                isUpdatingIcon = updating,
                activeModal = updateIconActionsModalUpdating(it.activeModal, updating),
            )
        }
    }

    private fun finishIconUpdateFailed() {
        setIconUpdating(false)
        emitEffect(LiteAppSettingsEffect.ShowToast(SettingsToastKey.ICON_PICK_FAILED))
    }

    private fun updateIconActionsModalUpdating(
        modal: LiteAppSettingsModal?,
        isUpdating: Boolean,
    ): LiteAppSettingsModal? = when (modal) {
        is LiteAppSettingsModal.IconActions -> modal.copy(isUpdatingIcon = isUpdating)
        else -> modal
    }

    private fun handleSelectSandbox(targetSandbox: Sandbox) {
        if (!guardMutable()) return
        val current = _state.value
        val key = current.liteAppKey ?: return
        if (targetSandbox == current.sandbox) {
            _state.update { it.copy(activeModal = null) }
            return
        }

        val relaunchUrl = boundActivePageUrl
            ?.takeIf { LiteAppValidators.isNavigableStartUrl(it) }
            ?: current.startUrl.trim().takeIf { LiteAppValidators.isNavigableStartUrl(it) }

        sandboxSwitchJob?.cancel()
        val expectedGeneration = bindingGeneration
        currentLiteApp = currentLiteApp?.copy(sandbox = targetSandbox.suffix)
        _state.update { it.copy(sandbox = targetSandbox, activeModal = null) }

        val switchOutcome = CompletableDeferred<Boolean>()
        enqueuePersistenceWrite {
            var switched = false
            try {
                if (bindingGeneration != expectedGeneration || currentLiteApp?.key != key) {
                    return@enqueuePersistenceWrite
                }
                val existingApp = liteAppRepository.getByKey(key) ?: return@enqueuePersistenceWrite
                liteAppRepository.updateSandbox(existingApp.key, targetSandbox)
                liteAppRepository.putPendingUrl(
                    PendingUrlAction(
                        liteAppKey = existingApp.key,
                        url = relaunchUrl,
                        navigateToSettings = false,
                    ),
                )
                switched = bindingGeneration == expectedGeneration && currentLiteApp?.key == key
            } finally {
                switchOutcome.complete(switched)
            }
        }

        sandboxSwitchJob = viewModelScope.launch {
            val switched = switchOutcome.await()
            coroutineContext.ensureActive()
            if (!switched || bindingGeneration != expectedGeneration || currentLiteApp?.key != key) {
                return@launch
            }
            emitEffect(
                LiteAppSettingsEffect.RelaunchInSandbox(
                    LiteAppLaunchRequest(
                        liteAppKey = key,
                        url = relaunchUrl,
                        destination = BrowserDestination.WEB,
                        forceIncognito = false,
                    ),
                ),
            )
        }
    }

    private fun handleConfirmDeleteLiteApp() {
        if (!guardMutable()) return
        val key = _state.value.liteAppKey ?: return
        _state.update { it.copy(activeModal = null) }

        val deleteGeneration = ++bindingGeneration
        val previousSandboxJob = sandboxSwitchJob
        val activeIconJob = iconFetchJob
        cancelTransientJobs(cancelBind = true, cancelDelete = false)
        currentLiteApp = null
        boundActivePageUrl = null
        _state.value = LiteAppSettingsUiState(
            isIncognito = isIncognitoProcess,
            isLoading = false,
            chromeMajorVersion = resolveChromeMajorVersionSafe(),
        )

        deleteJob = viewModelScope.launch {
            previousSandboxJob?.cancelAndJoin()
            activeIconJob?.cancelAndJoin()
            val deleted = CompletableDeferred<Unit>()
            enqueuePersistenceWrite {
                try {
                    liteAppRepository.deleteLiteAppByKey(key)
                    liteAppRepository.consumePendingUrl(key)
                    LiteAppIconStore.deleteIcon(filesDir, key, ioDispatcher)
                } finally {
                    deleted.complete(Unit)
                }
            }
            deleted.await()
            coroutineContext.ensureActive()
            if (bindingGeneration == deleteGeneration) {
                emitEffect(LiteAppSettingsEffect.LiteAppDeleted)
            }
        }
    }

    // --- CoreWebViewSettings, Permissions & Theme ---

    private fun updateWebSettings(
        reloadWebView: Boolean,
        transform: (CoreWebViewSettings) -> CoreWebViewSettings,
    ) {
        if (!guardMutable()) return
        val key = _state.value.liteAppKey ?: return
        val nextState = _state.updateAndGet { current ->
            current.copy(settings = transform(current.settings))
        }
        currentLiteApp = currentLiteApp?.copy(settings = nextState.settings)
        val snapshot = nextState.settings
        val expectedGeneration = bindingGeneration
        enqueuePersistenceWrite {
            liteAppRepository.updateSettings(key, snapshot)
            if (bindingGeneration == expectedGeneration) {
                emitEffect(LiteAppSettingsEffect.NotifyBrowserChanged(reloadWebView = reloadWebView))
            }
        }
    }

    private fun handleSetPermission(category: PermissionCategory, state: PermissionState) {
        if (!guardMutable()) return
        val key = _state.value.liteAppKey ?: return
        val nextState = _state.updateAndGet { current ->
            val updated = when (category) {
                PermissionCategory.LOCATION -> current.permissions.copy(location = state)
                PermissionCategory.FILES -> current.permissions.copy(files = state)
                PermissionCategory.AUDIO_VIDEO -> current.permissions.copy(cameraMic = state)
            }
            current.copy(permissions = updated)
        }
        persistPermissionsSnapshot(key, nextState.permissions)
    }

    private fun handleResetAllPermissions() {
        if (!guardMutable()) return
        val key = _state.value.liteAppKey ?: return
        val reset = Permissions()
        _state.update { it.copy(permissions = reset) }
        persistPermissionsSnapshot(key, reset)
    }

    private fun persistPermissionsSnapshot(key: String, permissions: Permissions) {
        currentLiteApp = currentLiteApp?.copy(permissions = permissions)
        val expectedGeneration = bindingGeneration
        enqueuePersistenceWrite {
            liteAppRepository.updatePermissions(key, permissions)
            if (bindingGeneration == expectedGeneration) {
                emitEffect(LiteAppSettingsEffect.NotifyBrowserChanged(reloadWebView = false))
            }
        }
    }

    private fun handleSelectThemeColorHex(hexColor: String?) {
        if (!guardMutable()) return
        val normalized = if (hexColor == null) {
            null
        } else {
            when (val result = SettingsValidators.validateThemeHex(hexColor)) {
                is ValidationResult.Invalid -> {
                    _state.update { it.copy(themeHexValidationError = result.error) }
                    return
                }
                is ValidationResult.Valid -> result.value
            }
        }
        persistThemeColorHex(normalized)
    }

    private fun handleApplyCustomThemeColorHex(rawHex: String) {
        if (!guardMutable()) return
        val normalized = when (val result = SettingsValidators.validateThemeHex(rawHex)) {
            is ValidationResult.Invalid -> {
                _state.update { it.copy(themeHexValidationError = result.error) }
                return
            }
            is ValidationResult.Valid -> result.value
        }
        persistThemeColorHex(normalized)
    }

    private fun persistThemeColorHex(normalizedHex: String?) {
        val key = _state.value.liteAppKey ?: return
        val baseApp = currentLiteApp ?: return
        currentLiteApp = baseApp.copy(themeColorHex = normalizedHex)
        _state.update { it.copy(themeColorHex = normalizedHex, themeHexValidationError = null) }
        val expectedGeneration = bindingGeneration
        enqueuePersistenceWrite {
            val latest = liteAppRepository.getByKey(key) ?: baseApp
            liteAppRepository.upsertLiteApp(latest.copy(themeColorHex = normalizedHex))
            if (bindingGeneration == expectedGeneration) {
                emitEffect(LiteAppSettingsEffect.NotifyBrowserChanged(reloadWebView = false))
            }
        }
    }

    private fun handleOpenReaderFontPicker() {
        if (!guardMutable()) return
        _state.update {
            it.copy(
                activeModal = LiteAppSettingsModal.ReaderFontPicker,
                fontDownloadError = null,
            )
        }
        fontListJob?.cancel()
        val expectedGeneration = bindingGeneration
        fontListJob = viewModelScope.launch {
            val fonts = FontDiskStore.listInstalledFonts(filesDir, ioDispatcher)
            coroutineContext.ensureActive()
            if (bindingGeneration != expectedGeneration) return@launch
            _state.update { it.copy(installedFonts = fonts) }
        }
    }

    private fun handleSelectReaderFont(canonicalPath: String?) {
        if (!guardMutable()) return
        fontSelectJob?.cancel()
        fontSelectJob = null
        if (canonicalPath == null) {
            _state.update {
                it.copy(
                    selectedReaderFontPath = null,
                    activeModal = closeReaderFontPickerIfOpen(it.activeModal),
                )
            }
            enqueuePersistenceWrite { prefsRepository.setReaderFontFile(null) }
            return
        }

        val expectedGeneration = bindingGeneration
        fontSelectJob = viewModelScope.launch {
            val validFile = FontDiskStore.resolveValidFontFileOrNull(filesDir, canonicalPath, ioDispatcher)
            coroutineContext.ensureActive()
            if (bindingGeneration != expectedGeneration) return@launch
            val resolvedPath = validFile?.path
            _state.update {
                it.copy(
                    selectedReaderFontPath = resolvedPath,
                    activeModal = closeReaderFontPickerIfOpen(it.activeModal),
                )
            }
            enqueuePersistenceWrite { prefsRepository.setReaderFontFile(resolvedPath) }
        }
    }

    private fun closeReaderFontPickerIfOpen(modal: LiteAppSettingsModal?): LiteAppSettingsModal? =
        if (modal is LiteAppSettingsModal.ReaderFontPicker) null else modal

    private fun handleDownloadReaderFonts() {
        if (!guardMutable()) return
        if (_state.value.isDownloadingFonts || fontDownloadJob?.isActive == true) return
        _state.update { it.copy(isDownloadingFonts = true, fontDownloadError = null) }
        val expectedGeneration = bindingGeneration
        fontDownloadJob = viewModelScope.launch {
            val result = try {
                withContext(ioDispatcher) { downloadBundledFontsFn() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            val fonts = FontDiskStore.listInstalledFonts(filesDir, ioDispatcher)
            coroutineContext.ensureActive()
            if (bindingGeneration != expectedGeneration) return@launch
            _state.update {
                it.copy(
                    installedFonts = fonts,
                    isDownloadingFonts = false,
                    fontDownloadError = result.exceptionOrNull()?.message
                        ?: if (result.isFailure) DEFAULT_FONT_DOWNLOAD_ERROR else null,
                )
            }
        }
    }

    // --- User-Agent Presets ---

    private fun handleSelectUserAgent(userAgentValue: String) {
        if (!guardMutable()) return
        val normalized = userAgentValue
            .replace(CRLF_REGEX, " ")
            .trim()
            .ifEmpty { CoreWebViewSettings.USER_AGENT_MOBILE }
        updateWebSettings(reloadWebView = true) { it.copy(userAgent = normalized) }
        launchUserAgentPreviewUpdate(normalized)
    }

    private fun handleOpenEditUserAgentPresetModal(preset: UserAgentPreset) {
        if (!guardMutable()) return
        val authoritative = _state.value.userAgentPresets.firstOrNull { it.id == preset.id } ?: preset
        if (authoritative.source != UserAgentSource.USER) return
        _state.update {
            it.copy(
                activeModal = LiteAppSettingsModal.EditUserAgentPreset(
                    editingId = authoritative.id,
                    title = authoritative.title,
                    userAgent = authoritative.userAgent,
                ),
            )
        }
    }

    private fun updateEditUserAgentPresetFields(title: String, userAgent: String) {
        if (!guardMutable()) return
        _state.update { current ->
            val modal = current.activeModal as? LiteAppSettingsModal.EditUserAgentPreset ?: return@update current
            current.copy(activeModal = modal.copy(title = title, userAgent = userAgent, validationError = null))
        }
    }

    private fun handleSaveUserAgentPreset(editingId: Long?, title: String, userAgent: String) {
        if (!guardMutable()) return
        val key = _state.value.liteAppKey ?: return
        val presets = _state.value.userAgentPresets
        val existing = if (editingId != null) presets.firstOrNull { it.id == editingId } else null
        if (editingId != null && (existing == null || existing.source != UserAgentSource.USER)) {
            return
        }

        val validated = when (
            val result = SettingsValidators.validateUserAgentPreset(
                title = title,
                userAgent = userAgent,
                existingPresets = presets,
                editingId = editingId,
            )
        ) {
            is ValidationResult.Invalid -> {
                _state.update {
                    it.copy(
                        activeModal = LiteAppSettingsModal.EditUserAgentPreset(
                            editingId = editingId,
                            title = title,
                            userAgent = userAgent,
                            validationError = result.error,
                        ),
                    )
                }
                return
            }
            is ValidationResult.Valid -> result.value
        }

        _state.update { it.copy(activeModal = null) }
        val expectedGeneration = bindingGeneration

        if (editingId == null) {
            enqueuePersistenceWrite {
                userAgentPresetRepository.addUserPreset(validated.title, validated.userAgent)
                val updated = userAgentPresetRepository.getAllPresets()
                if (bindingGeneration == expectedGeneration) {
                    _state.update { it.copy(userAgentPresets = updated) }
                }
            }
            emitEffect(LiteAppSettingsEffect.ShowToast(SettingsToastKey.USER_AGENT_PRESET_SAVED))
            return
        }

        val wasActive = existing!!.userAgent == _state.value.settings.userAgent
        val updatedSettingsSnapshot = if (wasActive) {
            applyActiveUserAgentInMemory(validated.userAgent)
        } else {
            null
        }

        enqueuePersistenceWrite {
            val dbTarget = userAgentPresetRepository.getAllPresets().firstOrNull { it.id == editingId }
            if (dbTarget?.source != UserAgentSource.USER) return@enqueuePersistenceWrite
            userAgentPresetRepository.updatePreset(editingId, validated.title, validated.userAgent)
            persistAndRefreshUserAgentPresets(key, updatedSettingsSnapshot, expectedGeneration)
            if (wasActive && bindingGeneration == expectedGeneration) {
                emitEffect(LiteAppSettingsEffect.NotifyBrowserChanged(reloadWebView = true))
            }
        }
        emitEffect(LiteAppSettingsEffect.ShowToast(SettingsToastKey.USER_AGENT_PRESET_SAVED))
    }

    private fun handleDeleteUserAgentPreset(preset: UserAgentPreset) {
        if (!guardMutable()) return
        val key = _state.value.liteAppKey ?: return
        val authoritative = _state.value.userAgentPresets.firstOrNull { it.id == preset.id } ?: preset
        if (authoritative.source != UserAgentSource.USER) return

        val wasActive = authoritative.userAgent == _state.value.settings.userAgent
        val updatedSettingsSnapshot = if (wasActive) {
            applyActiveUserAgentInMemory(CoreWebViewSettings.USER_AGENT_MOBILE)
        } else {
            null
        }
        val expectedGeneration = bindingGeneration

        enqueuePersistenceWrite {
            val dbTarget = userAgentPresetRepository.getAllPresets().firstOrNull { it.id == authoritative.id }
            if (dbTarget?.source != UserAgentSource.USER) return@enqueuePersistenceWrite
            userAgentPresetRepository.deletePreset(authoritative.id)
            persistAndRefreshUserAgentPresets(key, updatedSettingsSnapshot, expectedGeneration)
            if (wasActive && bindingGeneration == expectedGeneration) {
                emitEffect(LiteAppSettingsEffect.NotifyBrowserChanged(reloadWebView = true))
            }
        }
        emitEffect(LiteAppSettingsEffect.ShowToast(SettingsToastKey.USER_AGENT_PRESET_DELETED))
    }

    private fun applyActiveUserAgentInMemory(userAgent: String): CoreWebViewSettings {
        val nextState = _state.updateAndGet { current ->
            current.copy(settings = current.settings.copy(userAgent = userAgent))
        }
        currentLiteApp = currentLiteApp?.copy(settings = nextState.settings)
        launchUserAgentPreviewUpdate(userAgent)
        return nextState.settings
    }

    private suspend fun persistAndRefreshUserAgentPresets(
        liteAppKey: String,
        updatedSettingsSnapshot: CoreWebViewSettings?,
        expectedGeneration: Long,
    ) {
        if (updatedSettingsSnapshot != null) {
            liteAppRepository.updateSettings(liteAppKey, updatedSettingsSnapshot)
        }
        val updated = userAgentPresetRepository.getAllPresets()
        if (bindingGeneration == expectedGeneration) {
            _state.update { it.copy(userAgentPresets = updated) }
        }
    }

    private fun launchUserAgentPreviewUpdate(userAgentSetting: String) {
        val chromeMajor = _state.value.chromeMajorVersion
        uaPreviewJob?.cancel()
        uaPreviewJob = viewModelScope.launch {
            val preview = resolveUserAgentPreviewSafe(chromeMajor, userAgentSetting)
            if (_state.value.settings.userAgent == userAgentSetting) {
                _state.update { it.copy(userAgentPreview = preview) }
            }
        }
    }

    // --- Tags ---

    private fun handleToggleTag(tag: Tag, assigned: Boolean) {
        if (!guardMutable()) return
        val key = _state.value.liteAppKey ?: return
        _state.update { current ->
            val nextAssigned = if (assigned) {
                current.assignedTagNames + tag.name
            } else {
                current.assignedTagNames - tag.name
            }
            current.copy(assignedTagNames = nextAssigned)
        }
        val expectedGeneration = bindingGeneration
        enqueuePersistenceWrite {
            if (assigned) {
                liteAppRepository.addTagToLiteApp(key, tag.id)
            } else {
                liteAppRepository.removeTagFromLiteApp(key, tag.id)
            }
            if (bindingGeneration == expectedGeneration) {
                refreshTagsLocked(key)
            }
        }
    }

    private fun updateAddTagName(name: String) {
        if (!guardMutable()) return
        _state.update { current ->
            val modal = current.activeModal as? LiteAppSettingsModal.AddTag ?: return@update current
            current.copy(activeModal = modal.copy(name = name, validationError = null))
        }
    }

    private fun handleCreateAndAssignTag(rawName: String) {
        if (!guardMutable()) return
        val key = _state.value.liteAppKey ?: return
        val tagName = when (val result = SettingsValidators.validateTagName(rawName)) {
            is ValidationResult.Invalid -> {
                _state.update {
                    it.copy(activeModal = LiteAppSettingsModal.AddTag(name = rawName, validationError = result.error))
                }
                return
            }
            is ValidationResult.Valid -> result.value
        }

        _state.update { it.copy(activeModal = null) }
        val expectedGeneration = bindingGeneration
        enqueuePersistenceWrite {
            val currentTags = liteAppRepository.getAllTags()
            val existingMatch = findMatchingTag(currentTags, tagName)
            val targetTag = if (existingMatch != null) {
                existingMatch
            } else {
                liteAppRepository.insertTag(tagName)
                findMatchingTag(liteAppRepository.getAllTags(), tagName)
            }
            if (targetTag != null) {
                liteAppRepository.addTagToLiteApp(key, targetTag.id)
                if (bindingGeneration == expectedGeneration) {
                    refreshTagsLocked(key)
                    emitEffect(LiteAppSettingsEffect.ShowToast(SettingsToastKey.TAG_ADDED, arg = targetTag.name))
                }
            }
        }
    }

    private suspend fun refreshTagsLocked(liteAppKey: String) {
        val tags = liteAppRepository.getAllTags()
        val assigned = liteAppRepository.getTagNamesForLiteApp(liteAppKey).toSet()
        _state.update { it.copy(allTags = tags, assignedTagNames = assigned) }
    }

    private fun findMatchingTag(tags: List<Tag>, trimmedName: String): Tag? =
        tags.firstOrNull { it.name == trimmedName }
            ?: tags.firstOrNull { it.name.equals(trimmedName, ignoreCase = true) }

    // --- Endpoints & Live Tester ---

    private fun handleOpenAddEndpointModal(event: LiteAppSettingsEvent.OpenAddEndpointModal) {
        if (!guardMutable()) return
        clearEndpointTestInternal()
        _state.update {
            it.copy(
                activeModal = LiteAppSettingsModal.EditEndpoint(
                    role = event.role,
                    editingId = null,
                    name = event.prefillName,
                    url = event.prefillUrl,
                    selector = "",
                ),
            )
        }
    }

    private fun handleOpenEditEndpointModal(endpoint: Endpoint) {
        if (!guardMutable()) return
        clearEndpointTestInternal()
        _state.update {
            it.copy(
                activeModal = LiteAppSettingsModal.EditEndpoint(
                    role = endpoint.role,
                    editingId = endpoint.id,
                    name = endpoint.name,
                    url = endpoint.url,
                    selector = endpoint.selector.orEmpty(),
                ),
            )
        }
    }

    private fun updateEditEndpointFields(name: String, url: String, selector: String) {
        if (!guardMutable()) return
        _state.update { current ->
            val modal = current.activeModal as? LiteAppSettingsModal.EditEndpoint ?: return@update current
            current.copy(
                activeModal = modal.copy(
                    name = name,
                    url = url,
                    selector = selector,
                    validationError = null,
                ),
            )
        }
    }

    private fun handleSaveEndpoint(
        role: EndpointRole,
        editingId: Long?,
        name: String,
        url: String,
        selector: String?,
        fromDiscoveredFeed: Boolean = false,
    ) {
        if (!guardMutable()) return
        val key = _state.value.liteAppKey ?: return
        val existingForRole = _state.value.endpointsByRole[role].orEmpty()

        val validated = when (
            val result = SettingsValidators.validateEndpoint(
                role = role,
                name = name,
                rawUrl = url,
                selector = selector,
                existingEndpoints = existingForRole,
                editingId = editingId,
            )
        ) {
            is ValidationResult.Invalid -> {
                if (fromDiscoveredFeed && result.error == SettingsValidationError.ENDPOINT_DUPLICATE) {
                    return
                }
                _state.update {
                    it.copy(
                        activeModal = LiteAppSettingsModal.EditEndpoint(
                            role = role,
                            editingId = editingId,
                            name = name,
                            url = url,
                            selector = selector.orEmpty(),
                            validationError = result.error,
                        ),
                    )
                }
                return
            }
            is ValidationResult.Valid -> result.value
        }

        val insertToken = if (editingId == null) {
            PendingEndpointInsert(liteAppKey = key, role = role, url = validated.url)
        } else {
            null
        }
        if (insertToken != null) {
            val claimed = synchronized(persistenceQueueLock) { inFlightEndpointInserts.add(insertToken) }
            if (!claimed) {
                if (_state.value.activeModal is LiteAppSettingsModal.EditEndpoint) {
                    clearEndpointTestInternal()
                    _state.update { it.copy(activeModal = null) }
                }
                return
            }
        }

        clearEndpointTestInternal()
        _state.update { it.copy(activeModal = null) }
        val expectedGeneration = bindingGeneration

        enqueuePersistenceWrite {
            try {
                var mutated = false
                if (editingId == null) {
                    val currentDbEndpoints = liteAppRepository.getEndpoints(key, role)
                    if (currentDbEndpoints.none { it.url == validated.url }) {
                        liteAppRepository.insertEndpoint(
                            Endpoint(
                                liteAppKey = key,
                                role = role,
                                url = validated.url,
                                enabled = true,
                                name = validated.name,
                                selector = validated.selector,
                            ),
                        )
                        mutated = true
                    }
                } else {
                    val currentDbEndpoints = liteAppRepository.getEndpoints(key, role)
                    val previous = currentDbEndpoints.firstOrNull { it.id == editingId }
                    val urlConflict = currentDbEndpoints.any { it.url == validated.url && it.id != editingId }
                    if (previous != null && !urlConflict) {
                        liteAppRepository.updateEndpoint(
                            previous.copy(
                                url = validated.url,
                                name = validated.name,
                                selector = validated.selector,
                            ),
                        )
                        mutated = true
                    }
                }
                if (bindingGeneration == expectedGeneration) {
                    refreshEndpointsLocked(key)
                    if (mutated) {
                        if (role.affectsBrowserRuntime()) {
                            emitEffect(LiteAppSettingsEffect.NotifyBrowserChanged(reloadWebView = false))
                        }
                        emitEffect(LiteAppSettingsEffect.ShowToast(SettingsToastKey.ENDPOINT_SAVED, arg = validated.name))
                    }
                }
            } finally {
                if (insertToken != null) {
                    synchronized(persistenceQueueLock) {
                        inFlightEndpointInserts.remove(insertToken)
                    }
                }
            }
        }
    }

    private fun handleToggleEndpointEnabled(endpointId: Long, enabled: Boolean) {
        if (!guardMutable()) return
        val key = _state.value.liteAppKey ?: return
        val affectedRole = _state.value.endpointsByRole.entries
            .firstOrNull { (_, list) -> list.any { it.id == endpointId } }
            ?.key

        _state.update { current ->
            val updatedMap = current.endpointsByRole.mapValues { (_, list) ->
                list.map { endpoint ->
                    if (endpoint.id == endpointId) endpoint.copy(enabled = enabled) else endpoint
                }
            }
            current.copy(endpointsByRole = updatedMap)
        }

        val expectedGeneration = bindingGeneration
        enqueuePersistenceWrite {
            liteAppRepository.setEndpointEnabled(endpointId, enabled)
            if (bindingGeneration == expectedGeneration) {
                refreshEndpointsLocked(key)
                if (affectedRole?.affectsBrowserRuntime() == true) {
                    emitEffect(LiteAppSettingsEffect.NotifyBrowserChanged(reloadWebView = false))
                }
            }
        }
    }

    private fun handleConfirmDeleteEndpoint(endpoint: Endpoint) {
        if (!guardMutable()) return
        val key = _state.value.liteAppKey ?: return
        _state.update { it.copy(activeModal = null) }

        val expectedGeneration = bindingGeneration
        enqueuePersistenceWrite {
            liteAppRepository.deleteEndpoint(endpoint.id)
            if (bindingGeneration == expectedGeneration) {
                refreshEndpointsLocked(key)
                if (endpoint.role.affectsBrowserRuntime()) {
                    emitEffect(LiteAppSettingsEffect.NotifyBrowserChanged(reloadWebView = false))
                }
            }
        }
        emitEffect(LiteAppSettingsEffect.ShowToast(SettingsToastKey.ENDPOINT_DELETED, arg = endpoint.name))
    }

    private fun handleAddDiscoveredFeed(feedUrl: String) {
        if (!guardMutable()) return
        val trimmedUrl = feedUrl.trim()
        if (_state.value.endpointsByRole[EndpointRole.FEED].orEmpty().any { it.url == trimmedUrl }) {
            return
        }
        val derivedName = deriveFeedDisplayName(trimmedUrl, _state.value.liteAppName)
        handleSaveEndpoint(
            role = EndpointRole.FEED,
            editingId = null,
            name = derivedName,
            url = trimmedUrl,
            selector = null,
            fromDiscoveredFeed = true,
        )
    }

    private fun handleTestEndpoint(role: EndpointRole, url: String, selector: String?) {
        if (!guardMutable()) return
        testJob?.cancel()
        val trimmedUrl = url.trim()
        _state.update {
            it.copy(
                endpointTestState = EndpointTestState(
                    isTesting = true,
                    testedUrl = trimmedUrl,
                ),
            )
        }
        testJob = viewModelScope.launch {
            val outcome = endpointTester.test(role = role, rawUrl = trimmedUrl, cssSelector = selector)
            coroutineContext.ensureActive()
            val nextTestState = when (outcome) {
                is EndpointTestOutcome.Success -> EndpointTestState(
                    isTesting = false,
                    testedUrl = trimmedUrl,
                    matchedCount = outcome.totalCount,
                    previewEntries = outcome.preview,
                    errorMessage = null,
                )
                is EndpointTestOutcome.Failure -> EndpointTestState(
                    isTesting = false,
                    testedUrl = trimmedUrl,
                    matchedCount = null,
                    previewEntries = emptyList(),
                    errorMessage = outcome.detail?.takeIf { it.isNotBlank() } ?: outcome.reason.name,
                )
            }
            _state.update { it.copy(endpointTestState = nextTestState) }
        }
    }

    private fun clearEndpointTestInternal() {
        testJob?.cancel()
        testJob = null
        _state.update { it.copy(endpointTestState = EndpointTestState()) }
    }

    private suspend fun refreshEndpointsLocked(liteAppKey: String) {
        val grouped = liteAppRepository.getAllEndpoints(liteAppKey).groupBy { it.role }
        _state.update { it.copy(endpointsByRole = grouped) }
    }

    private fun EndpointRole.affectsBrowserRuntime(): Boolean =
        this == EndpointRole.BOOKMARK || this == EndpointRole.SEARCH

    private fun deriveFeedDisplayName(url: String, fallbackAppName: String): String {
        val host = runCatching {
            URI(url).host?.removePrefix("www.")
        }.getOrNull()?.takeIf { it.isNotBlank() }
        return (host ?: fallbackAppName.trim().ifEmpty { url }).take(SettingsValidators.MAX_NAME_LENGTH)
    }

    // --- Content Blocker Catalog ---

    private fun handleOpenAddBlockListModal() {
        if (!guardMutable()) return
        addBlockListCancelFlag?.set(true)
        addBlockListCancelFlag = null
        addBlockListJob?.cancel()
        addBlockListJob = null
        _state.update { it.copy(activeModal = LiteAppSettingsModal.AddBlockList()) }
    }

    private fun updateAddBlockListFields(name: String, url: String) {
        if (!guardMutable()) return
        _state.update { current ->
            val modal = current.activeModal as? LiteAppSettingsModal.AddBlockList ?: return@update current
            if (modal.isSubmitting) return@update current
            current.copy(
                activeModal = modal.copy(
                    name = name,
                    url = url,
                    validationError = null,
                    errorMessage = null,
                ),
            )
        }
    }

    private fun handleSubmitAddBlockList() {
        if (!guardMutable()) return
        val modal = _state.value.activeModal as? LiteAppSettingsModal.AddBlockList ?: return
        if (modal.isSubmitting || addBlockListJob?.isActive == true) return

        val validated = when (
            val result = SettingsValidators.validateBlockList(modal.name, modal.url, _state.value.blockLists)
        ) {
            is ValidationResult.Invalid -> {
                _state.update {
                    it.copy(
                        activeModal = modal.copy(
                            isSubmitting = false,
                            validationError = result.error,
                            errorMessage = null,
                        ),
                    )
                }
                return
            }
            is ValidationResult.Valid -> result.value
        }

        _state.update {
            it.copy(
                activeModal = modal.copy(
                    isSubmitting = true,
                    validationError = null,
                    errorMessage = null,
                ),
            )
        }

        val expectedGeneration = bindingGeneration
        val cancelFlag = AtomicBoolean(false)
        addBlockListCancelFlag = cancelFlag

        addBlockListJob = viewModelScope.launch {
            val response = httpFetcher.fetchBytes(
                url = validated.sourceUrl,
                forceNetwork = true,
                maxBytes = HttpFetcher.DEFAULT_MAX_BYTES,
            ).getOrElse { error ->
                if (error is CancellationException) throw error
                keepAddBlockListModalOpen(
                    error = SettingsValidationError.BLOCKLIST_FETCH_FAILED,
                    message = error.message ?: error::class.simpleName,
                )
                return@launch
            }

            if (response.statusCode !in 200..299) {
                keepAddBlockListModalOpen(
                    error = SettingsValidationError.BLOCKLIST_FETCH_FAILED,
                    message = "HTTP ${response.statusCode}",
                )
                return@launch
            }

            val finalUrl = response.finalUrl.trim()
            if (!SettingsValidators.isAllowedHttpsOrLoopbackUrl(finalUrl)) {
                keepAddBlockListModalOpen(
                    error = SettingsValidationError.URL_REQUIRES_HTTPS_OR_LOOPBACK,
                    message = null,
                )
                return@launch
            }

            val existingLists = withContext(ioDispatcher) { blockListRepository.getAllBlockLists() }
            if (existingLists.any { it.sourceUrl == finalUrl || it.sourceUrl == validated.sourceUrl }) {
                keepAddBlockListModalOpen(error = SettingsValidationError.BLOCKLIST_DUPLICATE, message = null)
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
                keepAddBlockListModalOpen(
                    error = SettingsValidationError.BLOCKLIST_FETCH_FAILED,
                    message = e.message ?: e::class.simpleName,
                )
                return@launch
            }

            if (parsed.hostCount == 0uL || parsed.hostsNewlineJoined.isBlank()) {
                keepAddBlockListModalOpen(error = SettingsValidationError.BLOCKLIST_EMPTY_HOSTS, message = null)
                return@launch
            }

            coroutineContext.ensureActive()
            val commitOutcome = commitValidatedBlockList(
                name = validated.name,
                requestedSourceUrl = validated.sourceUrl,
                finalSourceUrl = finalUrl,
                parsedHosts = parsed,
                expectedGeneration = expectedGeneration,
                cancelledBeforeCommit = cancelFlag,
            )

            when (commitOutcome) {
                BlockListCommitOutcome.Cancelled -> return@launch
                BlockListCommitOutcome.Duplicate ->
                    keepAddBlockListModalOpen(error = SettingsValidationError.BLOCKLIST_DUPLICATE, message = null)
                is BlockListCommitOutcome.Failed ->
                    keepAddBlockListModalOpen(
                        error = SettingsValidationError.BLOCKLIST_FETCH_FAILED,
                        message = commitOutcome.error.message ?: commitOutcome.error::class.simpleName,
                    )
                is BlockListCommitOutcome.Committed -> {
                    _state.update {
                        it.copy(
                            activeModal = null,
                            blockListError = reloadErrorMessageOrNull(commitOutcome.reloadResult),
                        )
                    }
                    emitEffect(LiteAppSettingsEffect.NotifyBrowserChanged(reloadWebView = _state.value.settings.blockMalware))
                    emitEffect(LiteAppSettingsEffect.ShowToast(SettingsToastKey.BLOCKLIST_ADDED, arg = commitOutcome.created.name))
                }
            }
        }
    }

    private suspend fun commitValidatedBlockList(
        name: String,
        requestedSourceUrl: String,
        finalSourceUrl: String,
        parsedHosts: ParsedHostsResult,
        expectedGeneration: Long,
        cancelledBeforeCommit: AtomicBoolean,
    ): BlockListCommitOutcome {
        val outcomeDeferred = CompletableDeferred<BlockListCommitOutcome>()
        enqueuePersistenceWrite {
            var completed = false
            try {
                if (cancelledBeforeCommit.get() || bindingGeneration != expectedGeneration) {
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
                } catch (e: CancellationException) {
                    outcomeDeferred.complete(BlockListCommitOutcome.Cancelled)
                    completed = true
                    throw e
                } catch (e: Exception) {
                    outcomeDeferred.complete(BlockListCommitOutcome.Failed(e))
                    completed = true
                    return@enqueuePersistenceWrite
                } ?: run {
                    outcomeDeferred.complete(BlockListCommitOutcome.Duplicate)
                    completed = true
                    return@enqueuePersistenceWrite
                }

                if (cancelledBeforeCommit.get() || bindingGeneration != expectedGeneration) {
                    withContext(NonCancellable + ioDispatcher) {
                        runCatching { blockListRepository.deleteById(inserted.id) }
                    }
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
                    withContext(NonCancellable + ioDispatcher) {
                        runCatching { blockListRepository.deleteById(inserted.id) }
                    }
                    outcomeDeferred.complete(BlockListCommitOutcome.Cancelled)
                    completed = true
                    throw ce
                } catch (e: Exception) {
                    withContext(NonCancellable + ioDispatcher) {
                        runCatching { blockListRepository.deleteById(inserted.id) }
                    }
                    outcomeDeferred.complete(BlockListCommitOutcome.Failed(e))
                    completed = true
                    return@enqueuePersistenceWrite
                } catch (t: Throwable) {
                    withContext(NonCancellable + ioDispatcher) {
                        runCatching { blockListRepository.deleteById(inserted.id) }
                    }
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

    private fun keepAddBlockListModalOpen(error: SettingsValidationError, message: String?) {
        _state.update { current ->
            val modal = current.activeModal as? LiteAppSettingsModal.AddBlockList ?: return@update current
            current.copy(
                activeModal = modal.copy(
                    isSubmitting = false,
                    validationError = error,
                    errorMessage = message,
                ),
            )
        }
    }

    private fun handleToggleBlockListEnabled(id: Long, enabled: Boolean) {
        if (!guardMutable()) return
        _state.update { current ->
            current.copy(
                blockLists = current.blockLists.map { if (it.id == id) it.copy(enabled = enabled) else it },
                blockListError = null,
            )
        }
        enqueuePersistenceWrite {
            blockListRepository.setEnabled(id, enabled)
            val reloadResult = reloadEngineAndRefreshBlockLists()
            _state.update { it.copy(blockListError = reloadErrorMessageOrNull(reloadResult)) }
            emitEffect(LiteAppSettingsEffect.NotifyBrowserChanged(reloadWebView = _state.value.settings.blockMalware))
        }
    }

    private fun handleRequestDeleteBlockList(blockList: BlockList) {
        if (!guardMutable()) return
        val authoritative = _state.value.blockLists.firstOrNull { it.id == blockList.id } ?: blockList
        if (authoritative.source != BlockListSource.USER) return
        _state.update { it.copy(activeModal = LiteAppSettingsModal.ConfirmDeleteBlockList(authoritative)) }
    }

    private fun handleConfirmDeleteBlockList(blockList: BlockList) {
        if (!guardMutable()) return
        val authoritative = _state.value.blockLists.firstOrNull { it.id == blockList.id } ?: blockList
        _state.update { it.copy(activeModal = null) }
        if (authoritative.source != BlockListSource.USER) return

        enqueuePersistenceWrite {
            val dbRow = blockListRepository.getAllBlockLists().firstOrNull { it.id == authoritative.id }
            if (dbRow?.source != BlockListSource.USER) return@enqueuePersistenceWrite
            blockListRepository.deleteById(dbRow.id)
            val reloadResult = reloadEngineAndRefreshBlockLists()
            _state.update { it.copy(blockListError = reloadErrorMessageOrNull(reloadResult)) }
            emitEffect(LiteAppSettingsEffect.NotifyBrowserChanged(reloadWebView = _state.value.settings.blockMalware))
            emitEffect(LiteAppSettingsEffect.ShowToast(SettingsToastKey.BLOCKLIST_DELETED, arg = dbRow.name))
        }
    }

    private fun handleRefreshBlockLists() {
        if (!guardMutable()) return
        if (_state.value.isSyncingBlockLists || syncBlockListJob?.isActive == true) return
        _state.update { it.copy(isSyncingBlockLists = true, blockListError = null) }

        val expectedGeneration = bindingGeneration
        syncBlockListJob = viewModelScope.launch {
            awaitPendingPersistenceWrites()
            val syncResult = runCancellableCatching {
                withContext(ioDispatcher) { syncContentBlockersFn() }
            }.fold(onSuccess = { it }, onFailure = { Result.failure(it) })
            val snapshot = withContext(ioDispatcher) {
                val lists = blockListRepository.getAllBlockLists()
                val count = runCancellableCatching { blockedHostCountFn() }.getOrDefault(_state.value.blockedHostCount)
                val lastFetched = prefsRepository.getContentBlockerLastFetchedMs()
                Triple(lists, count, lastFetched)
            }
            coroutineContext.ensureActive()
            if (bindingGeneration != expectedGeneration) return@launch
            _state.update { current ->
                current.copy(
                    blockLists = snapshot.first,
                    blockedHostCount = snapshot.second,
                    contentBlockerLastFetchedMs = snapshot.third,
                    isSyncingBlockLists = false,
                    blockListError = syncResult.exceptionOrNull()?.let {
                        it.message ?: DEFAULT_BLOCKLIST_SYNC_ERROR
                    },
                )
            }
            if (syncResult.isSuccess) {
                emitEffect(
                    LiteAppSettingsEffect.NotifyBrowserChanged(reloadWebView = _state.value.settings.blockMalware),
                )
                emitEffect(LiteAppSettingsEffect.ShowToast(SettingsToastKey.BLOCKLIST_REFRESHED))
            }
        }
    }

    private fun reloadErrorMessageOrNull(result: Result<Unit>): String? =
        if (result.isFailure) {
            result.exceptionOrNull()?.message ?: DEFAULT_BLOCKLIST_RELOAD_ERROR
        } else {
            null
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

    // --- Snapshot Loading & Infrastructure Helpers ---

    private suspend fun loadBoundSnapshot(liteAppKey: String): BoundSnapshot? {
        val liteApp = liteAppRepository.getByKey(liteAppKey)
            ?.takeUnless { it.key == DEFAULT_LITE_APP_KEY }
            ?: return null

        val iconInfo = LiteAppIconStore.existingIconInfoOrNull(filesDir, liteApp.key, ioDispatcher)
        val globalDayNight = prefsRepository.getDarkMode()
        val sandboxLabels = liteAppRepository.getSandboxMetadata()
            .mapNotNull { meta ->
                val label = meta.label?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                meta.sandbox to label
            }
            .toMap()
        val endpointsByRole = liteAppRepository.getAllEndpoints(liteApp.key).groupBy { it.role }
        val allTags = liteAppRepository.getAllTags()
        val assignedTagNames = liteAppRepository.getTagNamesForLiteApp(liteApp.key).toSet()

        if (userAgentPresetRepository.getBundledPresetCount() == 0) {
            seedBundledUserAgentsIfEmptyFn()
        }
        val userAgentPresets = userAgentPresetRepository.getAllPresets()

        if (blockListRepository.getAllBlockLists().isEmpty()) {
            seedBundledBlockListsIfEmptyFn()
        }
        val hydrateResult = runCancellableCatching { ensureContentBlockerHydratedFn() }
            .fold(onSuccess = { it }, onFailure = { Result.failure(it) })
        val blockLists = blockListRepository.getAllBlockLists()
        val blockedHostCount = runCancellableCatching { blockedHostCountFn() }.getOrDefault(0L)
        val lastFetchedMs = prefsRepository.getContentBlockerLastFetchedMs()

        val installedFonts = FontDiskStore.listInstalledFonts(filesDir, ioDispatcher)
        val storedFontPath = prefsRepository.getReaderFontFile()
        val validFontFile = FontDiskStore.resolveValidFontFileOrNull(filesDir, storedFontPath, ioDispatcher)

        return BoundSnapshot(
            liteApp = liteApp,
            iconFile = iconInfo?.file,
            iconVersion = iconInfo?.lastModifiedMs ?: 0L,
            globalDayNightMode = globalDayNight,
            sandboxLabels = sandboxLabels,
            endpointsByRole = endpointsByRole,
            allTags = allTags,
            assignedTagNames = assignedTagNames,
            userAgentPresets = userAgentPresets,
            chromeMajor = resolveChromeMajorVersionSafe(),
            blockLists = blockLists,
            blockedHostCount = blockedHostCount,
            contentBlockerLastFetchedMs = lastFetchedMs,
            hydrateError = reloadErrorMessageOrNull(hydrateResult),
            installedFonts = installedFonts,
            selectedReaderFontPath = validFontFile?.path,
        )
    }

    private fun resolveChromeMajorVersionSafe(): String =
        runCatching { chromeMajorVersionProvider() }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
            ?: LiteAppSettingsUiState.DEFAULT_CHROME_MAJOR_VERSION

    private suspend fun resolveUserAgentPreviewSafe(
        chromeMajor: String,
        userAgentSetting: String,
    ): UserAgentPreviewUi? = withContext(defaultDispatcher) {
        try {
            val resolved = resolveUserAgentFn(chromeMajor, userAgentSetting)
            UserAgentPreviewUi(
                userAgent = resolved.userAgent,
                secChUa = resolved.secChUa,
                secChUaMobile = resolved.secChUaMobile,
                secChUaPlatform = resolved.secChUaPlatform,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun resetToLockedIncognitoState() {
        bindingGeneration++
        cancelTransientJobs(cancelBind = true, cancelDelete = false)
        currentLiteApp = null
        boundActivePageUrl = null
        _state.value = LiteAppSettingsUiState(
            isIncognito = true,
            isLoading = false,
            chromeMajorVersion = resolveChromeMajorVersionSafe(),
        )
    }

    private fun resetToUnboundState() {
        bindingGeneration++
        cancelTransientJobs(cancelBind = true, cancelDelete = false)
        currentLiteApp = null
        boundActivePageUrl = null
        _state.value = LiteAppSettingsUiState(
            isIncognito = isIncognitoProcess,
            isLoading = false,
            chromeMajorVersion = resolveChromeMajorVersionSafe(),
        )
    }

    private fun cancelTransientJobs(cancelBind: Boolean, cancelDelete: Boolean = false) {
        if (cancelBind) {
            bindJob?.cancel()
            bindJob = null
            hostRefreshJob?.cancel()
            hostRefreshJob = null
        }
        if (cancelDelete) {
            deleteJob?.cancel()
            deleteJob = null
        }
        sandboxSwitchJob?.cancel()
        sandboxSwitchJob = null
        testJob?.cancel()
        testJob = null
        addBlockListCancelFlag?.set(true)
        addBlockListCancelFlag = null
        addBlockListJob?.cancel()
        addBlockListJob = null
        iconFetchJob?.cancel()
        iconFetchJob = null
        syncBlockListJob?.cancel()
        syncBlockListJob = null
        fontDownloadJob?.cancel()
        fontDownloadJob = null
        fontListJob?.cancel()
        fontListJob = null
        fontSelectJob?.cancel()
        fontSelectJob = null
        uaPreviewJob?.cancel()
        uaPreviewJob = null
    }

    private fun hasPendingPersistenceWrites(): Boolean =
        synchronized(persistenceQueueLock) {
            persistenceDrainJob?.isActive == true || persistenceQueue.isNotEmpty()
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
                inFlightEndpointInserts.clear()
            }
            throw ce
        } catch (t: Throwable) {
            synchronized(persistenceQueueLock) {
                persistenceDrainJob = null
                persistenceQueue.clear()
                inFlightEndpointInserts.clear()
            }
            throw t
        }
    }

    private fun emitEffect(effect: LiteAppSettingsEffect) {
        val result = _effects.trySend(effect)
        if (!result.isSuccess) {
            viewModelScope.launch { _effects.send(effect) }
        }
    }

    private inline fun <T> runCancellableCatching(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    private data class PendingEndpointInsert(
        val liteAppKey: String,
        val role: EndpointRole,
        val url: String,
    )

    private sealed interface BlockListCommitOutcome {
        data object Cancelled : BlockListCommitOutcome
        data object Duplicate : BlockListCommitOutcome
        data class Failed(val error: Throwable) : BlockListCommitOutcome
        data class Committed(val created: BlockList, val reloadResult: Result<Unit>) : BlockListCommitOutcome
    }

    private data class BoundSnapshot(
        val liteApp: LiteApp,
        val iconFile: File?,
        val iconVersion: Long,
        val globalDayNightMode: DayNightMode,
        val sandboxLabels: Map<Sandbox, String>,
        val endpointsByRole: Map<EndpointRole, List<Endpoint>>,
        val allTags: List<Tag>,
        val assignedTagNames: Set<String>,
        val userAgentPresets: List<UserAgentPreset>,
        val chromeMajor: String,
        val blockLists: List<BlockList>,
        val blockedHostCount: Long,
        val contentBlockerLastFetchedMs: Long,
        val hydrateError: String?,
        val installedFonts: List<InstalledFont>,
        val selectedReaderFontPath: String?,
    )

    companion object {
        const val MIN_TEXT_ZOOM: Int = 50
        const val MAX_TEXT_ZOOM: Int = 250
        private const val DEFAULT_FONT_DOWNLOAD_ERROR: String = "Unable to download bundled fonts."
        private const val DEFAULT_BLOCKLIST_SYNC_ERROR: String = "Unable to refresh blocklists."
        private const val DEFAULT_BLOCKLIST_RELOAD_ERROR: String = "Unable to reload Content Blocker engine."
        private val CRLF_REGEX = Regex("[\\r\\n]+")
    }
}
