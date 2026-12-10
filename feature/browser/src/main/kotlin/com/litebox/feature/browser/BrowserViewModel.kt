package com.litebox.feature.browser

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.litebox.core.database.LiteAppRepository
import com.litebox.core.model.BrowserDestination
import com.litebox.core.model.CoreWebViewSettings
import com.litebox.core.model.DEFAULT_LITE_APP_KEY
import com.litebox.core.model.DayNightMode
import com.litebox.core.model.Endpoint
import com.litebox.core.model.EndpointRole
import com.litebox.core.model.LiteApp
import com.litebox.core.model.LiteAppLaunchRequest
import com.litebox.core.model.PendingUrlAction
import com.litebox.core.model.PermissionCategory
import com.litebox.core.model.PermissionState
import com.litebox.core.model.Permissions
import com.litebox.core.model.Sandbox
import com.litebox.core.model.ShareTemplateFormatter
import com.litebox.core.model.ToolbarPosition
import com.litebox.core.model.UserScriptRef
import com.litebox.core.network.HttpFetcher
import com.litebox.core.prefs.PrefsRepository
import com.litebox.core.rustbridge.RustCoreBridge
import com.litebox.core.ui.icons.LiteAppIconStore
import com.litebox.core.webview.DownloadCompletionEvent
import com.litebox.core.webview.DownloadRequest
import com.litebox.core.webview.ExternalIntentSanitizer
import com.litebox.core.webview.HttpAuthChallenge
import com.litebox.core.webview.PageBlockReason
import com.litebox.core.webview.PageSourceProcessor
import com.litebox.core.webview.SslCertificateInfo
import com.litebox.core.webview.SslErrorAction
import com.litebox.core.webview.SslErrorPolicy
import com.litebox.core.webview.WebHitTestKind
import com.litebox.core.webview.WebHitTestTarget
import com.litebox.core.webview.WebNavigationError
import com.litebox.core.webview.WebViewPageMetadataEvent
import com.litebox.core.webview.userscripts.StoredUserScript
import com.litebox.core.webview.userscripts.UserScriptDiskStore
import com.litebox.feature.browser.navigation.BrowserRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import uniffi.litebox_core.ExtractedArticle
import uniffi.litebox_core.UserScriptRecord
import uniffi.litebox_core.UserScriptRunAt
import java.io.File
import java.net.URI
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Identifies whether a WebView callback or command targets the primary or popup `CoreWebView`. */
enum class WebViewTarget {
    MAIN,
    POPUP,
}

/** Renderer process crash state prompting user recovery (`Reload Page` or `Restart Window`). */
@Immutable
data class RendererCrashUiState(
    val failingUrl: String?,
    val target: WebViewTarget,
)

/** Isolated UI slice for the primary `CoreWebView` instance. */
@Immutable
data class MainWebUiState(
    val url: String = "",
    val title: String = "",
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val isLoading: Boolean = false,
    val progress: Int = 0,
    val lastFailedUrl: String? = null,
    val errorOverlay: WebNavigationError? = null,
    val blockedReason: PageBlockReason? = null,
    val rendererCrash: RendererCrashUiState? = null,
    val hasLoadedAnyPage: Boolean = false,
)

/** Isolated UI slice for the secondary popup `CoreWebView` (`target="_blank"` / `window.open`). */
@Immutable
data class PopupWebUiState(
    val url: String = "",
    val title: String = "",
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val isLoading: Boolean = false,
    val progress: Int = 0,
    val errorOverlay: WebNavigationError? = null,
    val blockedReason: PageBlockReason? = null,
    val rendererCrash: RendererCrashUiState? = null,
)

/** Resource-free toast message identifiers mapped to localized `R.string.*` by the host Activity. */
enum class BrowserToastKey {
    URL_COPIED,
    BOOKMARK_ADDED,
    BOOKMARK_ALREADY_EXISTS,
    BOOKMARK_INVALID,
    BOOKMARK_INCOGNITO_DISABLED,
    USERSCRIPT_INCOGNITO_DISABLED,
    USERSCRIPT_INSTALLED,
    USERSCRIPT_INSTALL_FAILED,
    USERSCRIPT_INVALID_URL,
    PERMISSION_DENIED_LOCATION,
    PERMISSION_DENIED_FILES,
    PERMISSION_DENIED_AUDIO_VIDEO,
    DOWNLOAD_COMPLETED,
    DOWNLOAD_FAILED,
    EXTERNAL_BROWSER_UNAVAILABLE,
    INVALID_URL,
    SEARCH_INVALID,
}

/** Passive page metadata captured on main-frame loads to power 1-tap Settings suggestions. */
@Immutable
data class DiscoveredPageMetadata(
    val pageUrl: String,
    val faviconUrl: String?,
    val themeColorHex: String?,
    val feedUrls: List<String>,
)

/** Immutable single source of truth rendered by `BrowserActivity`, drawers, toolbar, and dialogs. */
@Immutable
data class BrowserUiState(
    val isInitialized: Boolean = false,
    val hasSavedLiteApp: Boolean = false,
    val isIncognito: Boolean = false,
    val canPersistSettings: Boolean = hasSavedLiteApp && !isIncognito,
    val liteAppKey: String? = null,
    val liteAppName: String = "",
    val startUrl: String? = null,
    val themeColorHex: String? = null,
    val sandbox: Sandbox = Sandbox.DEFAULT,
    val primaryHostEtldPlusOne: String? = null,
    val settings: CoreWebViewSettings = CoreWebViewSettings(),
    val permissions: Permissions = Permissions(),
    val globalDayNightMode: DayNightMode = DayNightMode.SYSTEM,
    val effectiveDayNightMode: DayNightMode = DayNightMode.SYSTEM,
    val toolbarPosition: ToolbarPosition = ToolbarPosition.TOP,
    val gesturesEnabled: Boolean = false,
    val main: MainWebUiState = MainWebUiState(),
    val popup: PopupWebUiState? = null,
    val blockedResourceCount: Int = 0,
    val html5Fullscreen: Boolean = false,
    val findInPageVisible: Boolean = false,
    val findTarget: WebViewTarget = WebViewTarget.MAIN,
    val findQuery: String = "",
    val findActiveOrdinal: Int = 0,
    val findMatchCount: Int = 0,
    val findDoneCounting: Boolean = true,
    val bookmarks: List<Endpoint> = emptyList(),
    val searchEndpoint: Endpoint? = null,
    val userscriptsVisible: Boolean = true,
    val compatibleScripts: List<StoredUserScript> = emptyList(),
    val attachedScriptFiles: Set<String> = emptySet(),
    val matchingPageScripts: List<StoredUserScript> = emptyList(),
    val pendingInstallUserScriptUrl: String? = null,
    val readerReadyArticle: ExtractedArticle? = null,
    val activeDialog: BrowserDialogState? = null,
    val iconFile: File? = null,
    val iconVersion: Long = 0L,
    val discoveredPageMetadata: DiscoveredPageMetadata? = null,
    val currentRoute: BrowserRoute = BrowserRoute.Web,
    val sandboxLabels: Map<Sandbox, String> = emptyMap(),
    val isCurrentUrlReaderEligible: Boolean = false,
) {
    val popupVisible: Boolean get() = popup != null
    val displayedUrl: String get() = popup?.url ?: main.url
    val displayedTitle: String get() = popup?.title ?: main.title
    val displayedCanGoBack: Boolean get() = popup?.canGoBack ?: main.canGoBack
    val displayedCanGoForward: Boolean get() = popup?.canGoForward ?: main.canGoForward
    val displayedProgress: Int get() = popup?.progress ?: main.progress
    val displayedIsLoading: Boolean get() = popup?.isLoading ?: main.isLoading
    val activeTarget: WebViewTarget get() = if (popup != null) WebViewTarget.POPUP else WebViewTarget.MAIN
    val canSwitchSandbox: Boolean get() = hasSavedLiteApp
    val activeErrorOverlay: WebNavigationError? get() = if (popup != null) popup.errorOverlay else main.errorOverlay
    val activeBlockedReason: PageBlockReason? get() = if (popup != null) popup.blockedReason else main.blockedReason
    val activeRendererCrash: RendererCrashUiState? get() = if (popup != null) popup.rendererCrash else main.rendererCrash
}

/** One-shot side effects consumed by `BrowserActivity` and `NavHost`. */
sealed interface BrowserEffect {
    data class LoadWebUrl(val target: WebViewTarget, val url: String) : BrowserEffect
    data class WebGoBack(val target: WebViewTarget) : BrowserEffect
    data class WebGoForward(val target: WebViewTarget) : BrowserEffect
    data class WebReload(val target: WebViewTarget) : BrowserEffect
    data class WebStopLoading(val target: WebViewTarget) : BrowserEffect
    data object ClosePopupWindow : BrowserEffect
    data class ApplyWebSettings(val settings: CoreWebViewSettings, val reload: Boolean = false) : BrowserEffect
    data class UpdateWebPermissions(val permissions: Permissions) : BrowserEffect
    data class UpdateWebUserScripts(val records: List<UserScriptRecord>) : BrowserEffect
    data class RunMatchingUserScripts(val runAt: UserScriptRunAt, val url: String) : BrowserEffect
    data class StartFindInPage(val target: WebViewTarget, val query: String) : BrowserEffect
    data class FindNext(val target: WebViewTarget, val forward: Boolean) : BrowserEffect
    data class ClearFindMatches(val target: WebViewTarget) : BrowserEffect
    data class RetryFailedNavigation(val target: WebViewTarget) : BrowserEffect
    data object ExitHtml5FullScreen : BrowserEffect
    data class NavigateTo(val route: BrowserRoute) : BrowserEffect
    data object PopNavBackStack : BrowserEffect
    data object PopToWebRoute : BrowserEffect
    data object CloseDrawers : BrowserEffect
    data object OpenStartDrawer : BrowserEffect
    data class CopyToClipboard(val url: String) : BrowserEffect
    data class ShareUrl(val url: String, val title: String?) : BrowserEffect
    data class OpenExternalBrowser(val url: String) : BrowserEffect
    data class PinShortcut(val liteApp: LiteApp) : BrowserEffect
    data object OpenMoreSettings : BrowserEffect
    data class PrintPage(val target: WebViewTarget) : BrowserEffect
    data class RelaunchInSandbox(val launchRequest: LiteAppLaunchRequest) : BrowserEffect
    data object RestartWindow : BrowserEffect
    data object FinishTask : BrowserEffect
    data class TriggerDownload(val target: WebViewTarget, val url: String, val mimeType: String? = null) : BrowserEffect
    data class ShowToastMessageRes(val key: BrowserToastKey, val formatArg: String? = null) : BrowserEffect
}

/** Typed user actions emitted by browser toolbars, drawers, error overlay, and modal dialogs. */
sealed interface BrowserEvent {
    // Navigation & Page Controls
    data object GoBack : BrowserEvent
    data object GoForward : BrowserEvent
    data object Reload : BrowserEvent
    data object StopLoading : BrowserEvent
    data object ClosePopup : BrowserEvent
    data object RetryFailedNavigation : BrowserEvent
    data object ReloadCrashedRenderer : BrowserEvent
    data object RestartWindow : BrowserEvent

    // Find in Page
    data object OpenFindInPage : BrowserEvent
    data class UpdateFindQuery(val query: String) : BrowserEvent
    data class FindNext(val forward: Boolean) : BrowserEvent
    data object CloseFindInPage : BrowserEvent

    // Bookmarks Drawer
    data object OpenBookmarksDrawer : BrowserEvent
    data class OpenBookmark(val url: String) : BrowserEvent
    data object PromptAddBookmark : BrowserEvent
    data class ConfirmAddBookmark(val title: String, val url: String) : BrowserEvent
    data class DeleteBookmark(val endpointId: Long) : BrowserEvent

    // Quick Settings Toggles & Zoom
    data class SetFrameless(val enabled: Boolean) : BrowserEvent
    data class SetFullScreen(val enabled: Boolean) : BrowserEvent
    data object CycleDayNightMode : BrowserEvent
    data class SetDayNightMode(val mode: DayNightMode) : BrowserEvent
    data class SetBlockMalware(val enabled: Boolean) : BrowserEvent
    data class SetBlockPopups(val enabled: Boolean) : BrowserEvent
    data class SetDesktopMode(val enabled: Boolean) : BrowserEvent
    data class SetTextZoom(val zoomPercent: Int) : BrowserEvent

    // Quick Settings Navigation & Actions
    data object OpenLiteAppSettings : BrowserEvent
    data object OpenMoreSettings : BrowserEvent
    data object ShareCurrentPage : BrowserEvent
    data object CopyCurrentUrl : BrowserEvent
    data object AddToHomeScreen : BrowserEvent
    data object OpenCurrentInBrowser : BrowserEvent
    data object OpenSearchPrompt : BrowserEvent
    data class SubmitSearchQuery(val query: String) : BrowserEvent
    data object OpenReaderMode : BrowserEvent
    data object PrintCurrentPage : BrowserEvent
    data object OpenSandboxPicker : BrowserEvent
    data class SelectSandbox(val sandbox: Sandbox) : BrowserEvent

    // UserScripts
    data class ToggleUserScriptAttached(val fileName: String, val attached: Boolean) : BrowserEvent
    data object PromptInstallPendingUserScript : BrowserEvent
    data class ConfirmInstallUserScript(val url: String) : BrowserEvent

    // Context Menu Actions
    data class ContextMenuOpenInApp(val url: String) : BrowserEvent
    data class ContextMenuOpenInBrowser(val url: String) : BrowserEvent
    data class ContextMenuOpenReader(val url: String) : BrowserEvent
    data class ContextMenuCopyUrl(val url: String) : BrowserEvent
    data class ContextMenuShareUrl(val url: String) : BrowserEvent
    data class ContextMenuSaveImage(val url: String) : BrowserEvent

    // Modal Submit & Dismiss Actions
    data class SubmitHttpAuth(val requestId: Long, val username: String, val password: String) : BrowserEvent
    data class CancelHttpAuth(val requestId: Long) : BrowserEvent
    data class SubmitSslDecision(
        val requestId: Long,
        val remember: Boolean,
        val ttlSeconds: Long = BrowserDialogState.SslWarning.DEFAULT_TTL_SECONDS,
    ) : BrowserEvent
    data class CancelSslWarning(val requestId: Long) : BrowserEvent
    data class RespondSitePermission(val requestId: Long, val granted: Boolean, val remember: Boolean) : BrowserEvent
    data class ConfirmDownload(val requestId: Long, val filename: String, val mimeType: String) : BrowserEvent
    data class OpenDownloadInExternalBrowser(val requestId: Long, val url: String) : BrowserEvent
    data class CancelDownload(val requestId: Long) : BrowserEvent
    data object ConfirmExitTask : BrowserEvent
    data object DismissDialog : BrowserEvent

    // Reader inline link navigation
    data class OpenReaderLinkInWeb(val url: String) : BrowserEvent
}

/**
 * Coordinates the 22-process browser runtime across saved Lite-Apps, saved Lite-Apps running in `:incognito`,
 * and transient Incognito sessions with strict fail-closed modal cleanup and main/popup state isolation.
 */
class BrowserViewModel(
    private val liteAppRepository: LiteAppRepository,
    private val prefsRepository: PrefsRepository,
    private val userScriptDiskStore: UserScriptDiskStore,
    private val httpFetcher: HttpFetcher,
    private val filesDir: File,
    private val isIncognitoProcess: Boolean,
    private val processSandbox: Sandbox = if (isIncognitoProcess) Sandbox.INCOGNITO else Sandbox.DEFAULT,
    private val effectiveTldPlusOneFn: (String) -> String? = { host ->
        RustCoreBridge.currentBlockerOrNull()?.effectiveTldPlusOne(host)
    },
    private val selectMatchingScriptsFn: (
        scripts: List<UserScriptRecord>,
        pageUrl: String,
        runAt: UserScriptRunAt,
    ) -> List<UserScriptRecord> = RustCoreBridge::selectMatchingScripts,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val elapsedClock: () -> Long = { System.nanoTime() / 1_000_000L },
) : ViewModel() {
    private val _state = MutableStateFlow(
        BrowserUiState(
            isIncognito = isIncognitoProcess,
            sandbox = processSandbox,
        ),
    )
    val state: StateFlow<BrowserUiState> = _state.asStateFlow()

    private val _effects = Channel<BrowserEffect>(Channel.BUFFERED)
    val effects: Flow<BrowserEffect> = _effects.receiveAsFlow()

    private val stateSyncMutex = Mutex()
    private val persistenceQueueLock = Any()
    private val persistenceQueue = ArrayDeque<suspend () -> Unit>()
    private var persistenceDrainJob: Job? = null
    private val readerEligibilityHelper by lazy {
        PageSourceProcessor(defaultDispatcher = defaultDispatcher, mainDispatcher = ioDispatcher)
    }

    private var initializeStarted: Boolean = false
    private var hasSessionSettingsOverrideInIncognito: Boolean = false
    private var pendingWebReloadOnReturnToWeb: Boolean = false
    private var currentLiteApp: LiteApp? = null
    private var pendingMainCrashReload: (() -> Unit)? = null
    private var pendingPopupCrashReload: (() -> Unit)? = null
    private var html5FullscreenTarget: WebViewTarget? = null
    private var exitConfirmShownAtMs: Long? = null
    private var userScriptMatchJob: Job? = null

    private var nextRequestId: Long = 1L
    private val pendingHttpAuth = LinkedHashMap<Long, PendingHttpAuthHandler>()
    private val pendingSslErrors = LinkedHashMap<Long, PendingSslHandler>()
    private val pendingPermissions = LinkedHashMap<Long, PendingPermissionHandler>()
    private val pendingDownloads = LinkedHashMap<Long, PendingDownloadHandler>()

    /** Loads initial preferences, Lite-App metadata, `PendingUrl` (once), and initial route or URL load. */
    fun initialize(params: BrowserLaunchParams) {
        if (initializeStarted) return
        initializeStarted = true

        viewModelScope.launch {
            stateSyncMutex.withLock {
                if (_state.value.isInitialized) return@withLock
                performInitialize(params)
            }
        }
    }

    /** Refreshes global preferences, cross-process Lite-App edits, endpoints, scripts, and `PendingUrl` on `onStart()`. */
    fun onHostStart() {
        viewModelScope.launch {
            stateSyncMutex.withLock {
                if (!_state.value.isInitialized) return@withLock
                performHostRefresh()
            }
        }
    }

    /** Consumes newly delivered Intent parameters (`onNewIntent`) for an already running browser window. */
    fun onNewLaunchParams(params: BrowserLaunchParams) {
        viewModelScope.launch {
            stateSyncMutex.withLock {
                if (!_state.value.isInitialized) {
                    performInitialize(params)
                    return@withLock
                }
                performNewLaunchParams(params)
            }
        }
    }

    /** Updates the tracked active `NavHost` route and flushes any coalesced post-settings WebView reload. */
    fun onRouteChanged(route: BrowserRoute) {
        val previousRoute = _state.value.currentRoute
        updateState { it.copy(currentRoute = route) }
        if (previousRoute.isSettingsRoute && route is BrowserRoute.Web && pendingWebReloadOnReturnToWeb) {
            pendingWebReloadOnReturnToWeb = false
            emitEffect(BrowserEffect.WebReload(WebViewTarget.MAIN))
        }
    }

    /**
     * Re-reads persisted Lite-App metadata, settings, permissions, endpoints, and icon version
     * without consuming any queued `PendingUrl`, coalescing [reloadWebView] into a single reload
     * when returning from Settings to `BrowserRoute.Web`.
     */
    fun refreshFromPersistence(reloadWebView: Boolean = false) {
        viewModelScope.launch {
            stateSyncMutex.withLock {
                if (!_state.value.isInitialized) return@withLock
                refreshSessionFromPersistence(consumePendingUrl = false)
                if (reloadWebView) {
                    val current = _state.value
                    if (current.currentRoute.isSettingsRoute) {
                        pendingWebReloadOnReturnToWeb = true
                    } else {
                        emitEffect(BrowserEffect.WebReload(current.activeTarget))
                    }
                }
            }
        }
    }

    /** Evaluates 8-tier Back priority and dispatches the winning action; returns `true` when handled. */
    fun handleBackPressed(isDrawerOpen: Boolean): Boolean {
        val current = _state.value
        val now = elapsedClock()
        val elapsedSinceFirstBack = exitConfirmShownAtMs?.let { now - it }

        val action = BrowserBackEvaluator.evaluate(
            activeDialog = current.activeDialog,
            isDrawerOpen = isDrawerOpen,
            html5Fullscreen = current.html5Fullscreen,
            findInPageVisible = current.findInPageVisible,
            isOnWebRoute = current.currentRoute is BrowserRoute.Web,
            isReaderRoute = current.currentRoute is BrowserRoute.Reader,
            hasMainWebLoaded = current.main.hasLoadedAnyPage,
            popupVisible = current.popupVisible,
            popupCanGoBack = current.popup?.canGoBack == true,
            mainCanGoBack = current.main.canGoBack,
            elapsedSinceFirstBackMs = elapsedSinceFirstBack,
        )

        when (action) {
            BrowserBackAction.DismissDialog -> dismissActiveDialogInternal()
            BrowserBackAction.CloseDrawers -> emitEffect(BrowserEffect.CloseDrawers)
            BrowserBackAction.ExitHtml5FullScreen -> {
                html5FullscreenTarget = null
                updateState { it.copy(html5Fullscreen = false) }
                emitEffect(BrowserEffect.ExitHtml5FullScreen)
            }
            BrowserBackAction.CloseFindInPage -> closeFindInPageInternal()
            BrowserBackAction.PopNavBackStack -> emitEffect(BrowserEffect.PopNavBackStack)
            BrowserBackAction.GoBackPopup -> emitEffect(BrowserEffect.WebGoBack(WebViewTarget.POPUP))
            BrowserBackAction.ClosePopupWindow -> closePopupInternal()
            BrowserBackAction.GoBackMain -> emitEffect(BrowserEffect.WebGoBack(WebViewTarget.MAIN))
            BrowserBackAction.ShowExitConfirmDialog -> {
                exitConfirmShownAtMs = now
                val label = current.liteAppName.ifBlank { current.displayedTitle }
                showInteractiveDialog(BrowserDialogState.ExitConfirm(liteAppName = label))
            }
            BrowserBackAction.ExitTask -> {
                exitConfirmShownAtMs = null
                dismissActiveDialogInternal()
                clearPendingHandlers()
                emitEffect(BrowserEffect.FinishTask)
            }
        }
        return true
    }

    /** Handles UI events from toolbar, drawers, Find-in-Page, error overlays, and modal dialogs. */
    fun onEvent(event: BrowserEvent) {
        when (event) {
            BrowserEvent.GoBack -> handleToolbarGoBack()
            BrowserEvent.GoForward -> emitEffect(BrowserEffect.WebGoForward(_state.value.activeTarget))
            BrowserEvent.Reload -> emitEffect(BrowserEffect.WebReload(_state.value.activeTarget))
            BrowserEvent.StopLoading -> emitEffect(BrowserEffect.WebStopLoading(_state.value.activeTarget))
            BrowserEvent.ClosePopup -> closePopupInternal()
            BrowserEvent.RetryFailedNavigation -> handleRetryFailedNavigation()
            BrowserEvent.ReloadCrashedRenderer -> handleReloadCrashedRenderer()
            BrowserEvent.RestartWindow -> handleRestartWindow()

            BrowserEvent.OpenFindInPage -> openFindInPageInternal()
            is BrowserEvent.UpdateFindQuery -> updateFindQueryInternal(event.query)
            is BrowserEvent.FindNext -> emitEffect(BrowserEffect.FindNext(_state.value.findTarget, event.forward))
            BrowserEvent.CloseFindInPage -> closeFindInPageInternal()

            BrowserEvent.OpenBookmarksDrawer -> emitEffect(BrowserEffect.OpenStartDrawer)
            is BrowserEvent.OpenBookmark -> handleOpenBookmark(event.url)
            BrowserEvent.PromptAddBookmark -> handlePromptAddBookmark()
            is BrowserEvent.ConfirmAddBookmark -> handleConfirmAddBookmark(event.title, event.url)
            is BrowserEvent.DeleteBookmark -> handleDeleteBookmark(event.endpointId)

            is BrowserEvent.SetFrameless -> applyQuickSetting(reload = false) { it.copy(frameless = event.enabled) }
            is BrowserEvent.SetFullScreen -> applyQuickSetting(reload = false) { it.copy(fullScreen = event.enabled) }
            BrowserEvent.CycleDayNightMode -> {
                val nextMode = nextDayNightMode(_state.value.settings.dayNightMode)
                applyQuickSetting(reload = false) { it.copy(dayNightMode = nextMode) }
            }
            is BrowserEvent.SetDayNightMode -> applyQuickSetting(reload = false) { it.copy(dayNightMode = event.mode) }
            is BrowserEvent.SetBlockMalware -> applyQuickSetting(reload = false) { it.copy(blockMalware = event.enabled) }
            is BrowserEvent.SetBlockPopups -> applyQuickSetting(reload = false) { it.copy(blockPopups = event.enabled) }
            is BrowserEvent.SetDesktopMode -> {
                val targetAgent = if (event.enabled) {
                    CoreWebViewSettings.USER_AGENT_DESKTOP
                } else {
                    CoreWebViewSettings.USER_AGENT_MOBILE
                }
                applyQuickSetting(reload = true) { it.copy(userAgent = targetAgent) }
            }
            is BrowserEvent.SetTextZoom -> {
                val clamped = event.zoomPercent.coerceIn(MIN_TEXT_ZOOM, MAX_TEXT_ZOOM)
                applyQuickSetting(reload = false) { it.copy(textZoom = clamped) }
            }

            BrowserEvent.OpenLiteAppSettings -> handleOpenLiteAppSettings()
            BrowserEvent.OpenMoreSettings -> {
                emitEffect(BrowserEffect.CloseDrawers)
                emitEffect(BrowserEffect.OpenMoreSettings)
            }
            BrowserEvent.ShareCurrentPage -> handleShareCurrentPage()
            BrowserEvent.CopyCurrentUrl -> handleCopyCurrentUrl()
            BrowserEvent.AddToHomeScreen -> handleAddToHomeScreen()
            BrowserEvent.OpenCurrentInBrowser -> handleOpenCurrentInBrowser()
            BrowserEvent.OpenSearchPrompt -> handleOpenSearchPrompt()
            is BrowserEvent.SubmitSearchQuery -> handleSubmitSearchQuery(event.query)
            BrowserEvent.OpenReaderMode -> handleOpenReaderMode()
            BrowserEvent.PrintCurrentPage -> {
                emitEffect(BrowserEffect.CloseDrawers)
                emitEffect(BrowserEffect.PrintPage(_state.value.activeTarget))
            }
            BrowserEvent.OpenSandboxPicker -> handleOpenSandboxPicker()
            is BrowserEvent.SelectSandbox -> handleSelectSandbox(event.sandbox)

            is BrowserEvent.ToggleUserScriptAttached -> handleToggleUserScript(event.fileName, event.attached)
            BrowserEvent.PromptInstallPendingUserScript -> {
                val url = _state.value.pendingInstallUserScriptUrl ?: return
                onSpecialUserScriptUrl(url)
            }
            is BrowserEvent.ConfirmInstallUserScript -> handleConfirmInstallUserScript(event.url)

            is BrowserEvent.ContextMenuOpenInApp -> handleContextMenuOpenInApp(event.url)
            is BrowserEvent.ContextMenuOpenInBrowser -> handleContextMenuOpenInBrowser(event.url)
            is BrowserEvent.ContextMenuOpenReader -> handleContextMenuOpenReader(event.url)
            is BrowserEvent.ContextMenuCopyUrl -> handleContextMenuCopyUrl(event.url)
            is BrowserEvent.ContextMenuShareUrl -> handleContextMenuShareUrl(event.url)
            is BrowserEvent.ContextMenuSaveImage -> handleContextMenuSaveImage(event.url)

            is BrowserEvent.SubmitHttpAuth -> handleSubmitHttpAuth(event.requestId, event.username, event.password)
            is BrowserEvent.CancelHttpAuth -> handleCancelHttpAuth(event.requestId)
            is BrowserEvent.SubmitSslDecision -> handleSubmitSslDecision(event.requestId, event.remember, event.ttlSeconds)
            is BrowserEvent.CancelSslWarning -> handleCancelSslWarning(event.requestId)
            is BrowserEvent.RespondSitePermission -> handleRespondSitePermission(event.requestId, event.granted, event.remember)
            is BrowserEvent.ConfirmDownload -> handleConfirmDownload(event.requestId, event.filename, event.mimeType)
            is BrowserEvent.OpenDownloadInExternalBrowser -> handleOpenDownloadExternal(event.requestId, event.url)
            is BrowserEvent.CancelDownload -> handleCancelDownload(event.requestId)
            BrowserEvent.ConfirmExitTask -> {
                exitConfirmShownAtMs = null
                dismissActiveDialogInternal()
                clearPendingHandlers()
                emitEffect(BrowserEffect.FinishTask)
            }
            BrowserEvent.DismissDialog -> dismissActiveDialogInternal()

            is BrowserEvent.OpenReaderLinkInWeb -> handleOpenReaderLinkInWeb(event.url)
        }
    }

    /** Cancels all pending interactive handlers fail-closed and drops retained crash reload closures. */
    fun clearPendingHandlers() {
        cancelAllPendingHandlers()
        pendingMainCrashReload = null
        pendingPopupCrashReload = null
        exitConfirmShownAtMs = null
        updateState { it.copy(activeDialog = null) }
    }

    override fun onCleared() {
        super.onCleared()
        clearPendingHandlers()
        userScriptMatchJob?.cancel()
        userScriptMatchJob = null
        synchronized(persistenceQueueLock) {
            persistenceDrainJob = null
            persistenceQueue.clear()
        }
    }

    /** Returns whether [url] is an HTTP(S) document eligible for Reader Mode extraction. */
    fun isReaderEligibleUrl(url: String): Boolean =
        readerEligibilityHelper.isReaderEligibleUrl(url)

    // --- WebViewHostCallbacks-backing handlers keyed by WebViewTarget ---

    fun onPageStarted(
        target: WebViewTarget,
        url: String,
        canGoBack: Boolean? = null,
        canGoForward: Boolean? = null,
    ) {
        when (target) {
            WebViewTarget.MAIN -> pendingMainCrashReload = null
            WebViewTarget.POPUP -> pendingPopupCrashReload = null
        }
        updateWebSlice(
            target = target,
            transformMain = { main ->
                main.copy(
                    url = url,
                    canGoBack = canGoBack ?: main.canGoBack,
                    canGoForward = canGoForward ?: main.canGoForward,
                    isLoading = true,
                    progress = 0,
                    errorOverlay = null,
                    blockedReason = null,
                    rendererCrash = null,
                    hasLoadedAnyPage = true,
                )
            },
            transformPopup = { popup ->
                popup.copy(
                    url = url,
                    canGoBack = canGoBack ?: popup.canGoBack,
                    canGoForward = canGoForward ?: popup.canGoForward,
                    isLoading = true,
                    progress = 0,
                    errorOverlay = null,
                    blockedReason = null,
                    rendererCrash = null,
                )
            },
        )
        if (target == WebViewTarget.MAIN) {
            _state.update {
                it.copy(
                    blockedResourceCount = 0,
                    readerReadyArticle = null,
                    discoveredPageMetadata = null,
                )
            }
        }
        if (target == _state.value.activeTarget) {
            recomputeMatchingPageScripts(url)
        }
    }

    fun onPageCommitVisible(
        target: WebViewTarget,
        url: String,
        canGoBack: Boolean? = null,
        canGoForward: Boolean? = null,
    ) {
        updateWebSlice(
            target = target,
            transformMain = { main ->
                main.copy(
                    url = url.ifBlank { main.url },
                    canGoBack = canGoBack ?: main.canGoBack,
                    canGoForward = canGoForward ?: main.canGoForward,
                    errorOverlay = null,
                    blockedReason = null,
                    hasLoadedAnyPage = true,
                )
            },
            transformPopup = { popup ->
                popup.copy(
                    url = url.ifBlank { popup.url },
                    canGoBack = canGoBack ?: popup.canGoBack,
                    canGoForward = canGoForward ?: popup.canGoForward,
                    errorOverlay = null,
                    blockedReason = null,
                )
            },
        )
    }

    fun onVisitedHistoryUpdated(
        target: WebViewTarget,
        url: String,
        title: String?,
        canGoBack: Boolean? = null,
        canGoForward: Boolean? = null,
    ) {
        val resolvedTitle = title?.trim()?.takeIf { it.isNotEmpty() }
        updateWebSlice(
            target = target,
            transformMain = { main ->
                main.copy(
                    url = url.ifBlank { main.url },
                    title = resolvedTitle ?: main.title,
                    canGoBack = canGoBack ?: main.canGoBack,
                    canGoForward = canGoForward ?: main.canGoForward,
                )
            },
            transformPopup = { popup ->
                popup.copy(
                    url = url.ifBlank { popup.url },
                    title = resolvedTitle ?: popup.title,
                    canGoBack = canGoBack ?: popup.canGoBack,
                    canGoForward = canGoForward ?: popup.canGoForward,
                )
            },
        )
        if (target == _state.value.activeTarget && url.isNotBlank()) {
            recomputeMatchingPageScripts(url)
        }
    }

    fun onPageFinished(
        target: WebViewTarget,
        url: String,
        title: String?,
        canGoBack: Boolean? = null,
        canGoForward: Boolean? = null,
    ) {
        val resolvedTitle = title?.trim()?.takeIf { it.isNotEmpty() }
        updateWebSlice(
            target = target,
            transformMain = { main ->
                main.copy(
                    url = url.ifBlank { main.url },
                    title = resolvedTitle ?: main.title,
                    canGoBack = canGoBack ?: main.canGoBack,
                    canGoForward = canGoForward ?: main.canGoForward,
                    isLoading = false,
                    progress = 100,
                    hasLoadedAnyPage = true,
                )
            },
            transformPopup = { popup ->
                popup.copy(
                    url = url.ifBlank { popup.url },
                    title = resolvedTitle ?: popup.title,
                    canGoBack = canGoBack ?: popup.canGoBack,
                    canGoForward = canGoForward ?: popup.canGoForward,
                    isLoading = false,
                    progress = 100,
                )
            },
        )
        if (target == _state.value.activeTarget && url.isNotBlank()) {
            recomputeMatchingPageScripts(url)
        }
    }

    fun updateNavigationHistory(
        target: WebViewTarget,
        canGoBack: Boolean,
        canGoForward: Boolean,
    ) {
        updateWebSlice(
            target = target,
            transformMain = { it.copy(canGoBack = canGoBack, canGoForward = canGoForward) },
            transformPopup = { it.copy(canGoBack = canGoBack, canGoForward = canGoForward) },
        )
    }

    fun onProgressChanged(target: WebViewTarget, progress: Int) {
        val clamped = progress.coerceIn(0, 100)
        updateWebSlice(
            target = target,
            transformMain = { it.copy(progress = clamped, isLoading = clamped < 100) },
            transformPopup = { it.copy(progress = clamped, isLoading = clamped < 100) },
        )
    }

    fun onTitleChanged(target: WebViewTarget, title: String?) {
        val normalized = title.orEmpty()
        updateWebSlice(
            target = target,
            transformMain = { it.copy(title = normalized) },
            transformPopup = { it.copy(title = normalized) },
        )
    }

    @Suppress("UNUSED_PARAMETER")
    fun onResourceBlocked(target: WebViewTarget, url: String) {
        _state.update { it.copy(blockedResourceCount = it.blockedResourceCount + 1) }
    }

    fun onPageBlocked(target: WebViewTarget, url: String, reason: PageBlockReason) {
        updateWebSlice(
            target = target,
            transformMain = {
                it.copy(
                    blockedReason = reason,
                    lastFailedUrl = url.ifBlank { it.url },
                    isLoading = false,
                )
            },
            transformPopup = {
                it.copy(
                    blockedReason = reason,
                    isLoading = false,
                )
            },
        )
    }

    fun onNavigationError(target: WebViewTarget, error: WebNavigationError) {
        if (error.unsupportedScheme) return
        updateWebSlice(
            target = target,
            transformMain = {
                it.copy(
                    errorOverlay = error,
                    lastFailedUrl = error.url.ifBlank { it.url },
                    isLoading = false,
                )
            },
            transformPopup = {
                it.copy(
                    errorOverlay = error,
                    isLoading = false,
                )
            },
        )
    }

    fun onRenderProcessGone(
        target: WebViewTarget,
        didCrash: Boolean,
        failingUrl: String?,
        reloadAction: () -> Unit,
    ) {
        cancelPendingHandlersForTarget(target)
        if (!didCrash) {
            when (target) {
                WebViewTarget.MAIN -> pendingMainCrashReload = null
                WebViewTarget.POPUP -> pendingPopupCrashReload = null
            }
            updateWebSlice(
                target = target,
                transformMain = { it.copy(rendererCrash = null) },
                transformPopup = { it.copy(rendererCrash = null) },
            )
            reloadAction()
            return
        }

        when (target) {
            WebViewTarget.MAIN -> pendingMainCrashReload = reloadAction
            WebViewTarget.POPUP -> pendingPopupCrashReload = reloadAction
        }
        val crashState = RendererCrashUiState(failingUrl = failingUrl, target = target)
        updateWebSlice(
            target = target,
            transformMain = {
                it.copy(
                    canGoBack = false,
                    canGoForward = false,
                    isLoading = false,
                    progress = 0,
                    errorOverlay = null,
                    blockedReason = null,
                    rendererCrash = crashState,
                )
            },
            transformPopup = {
                it.copy(
                    canGoBack = false,
                    canGoForward = false,
                    isLoading = false,
                    progress = 0,
                    errorOverlay = null,
                    blockedReason = null,
                    rendererCrash = crashState,
                )
            },
        )
    }

    fun onSslError(
        target: WebViewTarget,
        info: SslCertificateInfo,
        respond: (SslErrorAction) -> Unit,
    ) {
        val id = nextRequestId++
        val handler = PendingSslHandler(target = target, info = info, respondFn = respond)
        val canRemember = !isIncognitoProcess &&
            info.host.isNotBlank() &&
            info.spkiSha256Hex != null &&
            SslErrorPolicy.isValidSpkiSha256Hex(info.spkiSha256Hex)
        val dialog = BrowserDialogState.SslWarning(
            requestId = id,
            info = info,
            canRememberOverride = canRemember,
        )
        showInteractiveDialogCancellingReplaced(dialog) {
            pendingSslErrors[id] = handler
        }
    }

    fun onHttpAuthRequest(
        target: WebViewTarget,
        challenge: HttpAuthChallenge,
        proceed: (user: String, pass: String) -> Unit,
        cancel: () -> Unit,
    ) {
        val id = nextRequestId++
        val handler = PendingHttpAuthHandler(target = target, proceedFn = proceed, cancelFn = cancel)
        val dialog = BrowserDialogState.HttpAuth(
            requestId = id,
            host = challenge.host,
            realm = challenge.realm,
        )
        showInteractiveDialogCancellingReplaced(dialog) {
            pendingHttpAuth[id] = handler
        }
    }

    fun onRequestPermission(
        target: WebViewTarget,
        category: PermissionCategory,
        resources: Array<String>,
        onDecision: (granted: Boolean) -> Unit,
    ) {
        val id = nextRequestId++
        val handler = PendingPermissionHandler(target = target, category = category, decisionFn = onDecision)
        val current = _state.value
        val originOrLabel = resources.firstOrNull { it.isNotBlank() }
            ?: extractHostOrNull(current.displayedUrl)
            ?: current.liteAppName
        val dialog = BrowserDialogState.SitePermission(
            requestId = id,
            category = category,
            resources = resources.toList(),
            originOrLabel = originOrLabel,
            canRememberForLiteApp = current.canPersistSettings,
        )
        showInteractiveDialogCancellingReplaced(dialog) {
            pendingPermissions[id] = handler
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun onPermissionDenied(target: WebViewTarget, category: PermissionCategory) {
        val toastKey = when (category) {
            PermissionCategory.LOCATION -> BrowserToastKey.PERMISSION_DENIED_LOCATION
            PermissionCategory.FILES -> BrowserToastKey.PERMISSION_DENIED_FILES
            PermissionCategory.AUDIO_VIDEO -> BrowserToastKey.PERMISSION_DENIED_AUDIO_VIDEO
        }
        emitEffect(BrowserEffect.ShowToastMessageRes(toastKey))
    }

    fun onDownloadRequested(
        target: WebViewTarget,
        request: DownloadRequest,
        confirmHttpDownload: (filename: String, mimeType: String) -> Unit,
    ) {
        val id = nextRequestId++
        val handler = PendingDownloadHandler(target = target, confirmFn = confirmHttpDownload)
        val dialog = BrowserDialogState.DownloadConfirm(requestId = id, request = request)
        showInteractiveDialogCancellingReplaced(dialog) {
            pendingDownloads[id] = handler
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun onDownloadCompleted(target: WebViewTarget, event: DownloadCompletionEvent) {
        val key = if (event.success) {
            BrowserToastKey.DOWNLOAD_COMPLETED
        } else {
            BrowserToastKey.DOWNLOAD_FAILED
        }
        emitEffect(BrowserEffect.ShowToastMessageRes(key, event.filename.takeIf { it.isNotBlank() }))
    }

    fun onPageMetadataExtracted(target: WebViewTarget, event: WebViewPageMetadataEvent) {
        if (target != WebViewTarget.MAIN) return
        val discovered = DiscoveredPageMetadata(
            pageUrl = event.pageUrl,
            faviconUrl = event.metadata.faviconUrl?.trim()?.takeIf { it.isNotEmpty() }
                ?: event.manifest?.bestIconUrl?.trim()?.takeIf { it.isNotEmpty() },
            themeColorHex = event.metadata.themeColorHex?.trim()?.takeIf { it.isNotEmpty() }
                ?: event.manifest?.themeColorHex?.trim()?.takeIf { it.isNotEmpty() },
            feedUrls = (event.metadata.rssFeedUrls + event.metadata.atomFeedUrls)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct(),
        )
        val article = event.article?.takeIf { it.wordCount > 0u && it.blocks.isNotEmpty() }
        _state.update { current ->
            if (current.main.url.isBlank() || current.main.url == event.pageUrl) {
                current.copy(
                    discoveredPageMetadata = discovered,
                    readerReadyArticle = article ?: current.readerReadyArticle,
                )
            } else {
                current
            }
        }
    }

    fun onCreatePopupWindow() {
        updateState { current ->
            if (current.popup != null) {
                current
            } else {
                current.copy(popup = PopupWebUiState())
            }
        }
    }

    fun onClosePopupWindow() {
        closePopupInternal()
    }

    fun onShowFullScreen(target: WebViewTarget = _state.value.activeTarget) {
        html5FullscreenTarget = target
        _state.update { it.copy(html5Fullscreen = true) }
    }

    fun onHideFullScreen(target: WebViewTarget? = null) {
        if (target != null && html5FullscreenTarget != null && html5FullscreenTarget != target) {
            return
        }
        html5FullscreenTarget = null
        _state.update { it.copy(html5Fullscreen = false) }
    }

    fun onWebHitTestLongPress(hitTarget: WebHitTestTarget) {
        val url = hitTarget.url.trim()
        if (url.isEmpty()) return
        val isHttp = ExternalIntentSanitizer.isAllowedHttpRedirectFallback(url)
        val canSaveImage = hitTarget.kind == WebHitTestKind.IMAGE && (
            isHttp ||
                url.startsWith("data:", ignoreCase = true) ||
                url.startsWith("blob:", ignoreCase = true)
            )
        showInteractiveDialog(
            BrowserDialogState.WebContextMenu(
                target = hitTarget.copy(url = url),
                canOpenInApp = isHttp,
                canOpenExternalOrReaderOrShare = isHttp,
                canSaveImage = canSaveImage,
            ),
        )
    }

    /** Handles intercepted `.user.js` navigations: blocks in `:incognito` with toast, else prompts install. */
    fun onSpecialUserScriptUrl(url: String) {
        if (isIncognitoProcess) {
            emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.USERSCRIPT_INCOGNITO_DISABLED))
            return
        }
        val httpUrl = url.trim().toHttpUrlOrNull()
        if (httpUrl == null || (!httpUrl.isHttps && httpUrl.host !in LOOPBACK_HOSTS)) {
            emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.USERSCRIPT_INVALID_URL))
            return
        }
        val normalizedUrl = httpUrl.toString()
        _state.update { it.copy(pendingInstallUserScriptUrl = normalizedUrl) }
        showInteractiveDialog(BrowserDialogState.InstallUserScript(normalizedUrl))
    }

    fun onFindResults(
        target: WebViewTarget,
        activeMatchOrdinal: Int,
        numberOfMatches: Int,
        isDoneCounting: Boolean,
    ) {
        updateState { current ->
            if (!current.findInPageVisible || current.findTarget != target) {
                current
            } else {
                val ordinal = if (numberOfMatches > 0) activeMatchOrdinal + 1 else 0
                current.copy(
                    findActiveOrdinal = ordinal,
                    findMatchCount = numberOfMatches,
                    findDoneCounting = isDoneCounting,
                )
            }
        }
    }

    // --- Initialization & Cross-Process Refresh ---

    private suspend fun performInitialize(params: BrowserLaunchParams) {
        val previousState = _state.value
        if (previousState.isInitialized && previousState.html5Fullscreen) {
            html5FullscreenTarget = null
            emitEffect(BrowserEffect.ExitHtml5FullScreen)
        }
        if (previousState.isInitialized && previousState.popup != null) {
            emitEffect(BrowserEffect.ClosePopupWindow)
        }
        clearPendingHandlers()
        hasSessionSettingsOverrideInIncognito = false
        pendingWebReloadOnReturnToWeb = false
        userScriptMatchJob?.cancel()
        userScriptMatchJob = null
        awaitPendingPersistenceWrites()

        val loaded = withContext(ioDispatcher) {
            loadSessionSnapshot(
                liteAppKey = params.liteAppKey,
                readSettingsAndPermissions = true,
            )
        }

        clearPendingHandlers()
        html5FullscreenTarget = null
        hasSessionSettingsOverrideInIncognito = false
        pendingWebReloadOnReturnToWeb = false
        userScriptMatchJob?.cancel()
        userScriptMatchJob = null
        currentLiteApp = loaded.liteApp
        val targetUrl = BrowserLaunchParamsParser.normalizeNavigableOrBlankUrl(loaded.pendingUrl?.url.orEmpty())
            ?: BrowserLaunchParamsParser.normalizeNavigableOrBlankUrl(params.initialUrl.orEmpty())
            ?: BrowserLaunchParamsParser.normalizeNavigableOrBlankUrl(loaded.liteApp?.startUrl.orEmpty())

        val canPersistSettings = loaded.liteApp != null && !isIncognitoProcess
        val openSettings = canPersistSettings && (
            params.destination == BrowserDestination.LITE_APP_SETTINGS ||
                loaded.pendingUrl?.navigateToSettings == true
            )
        val readerUrl = targetUrl?.takeIf {
            params.destination == BrowserDestination.READER && isHttpOrHttps(it)
        }

        val initialRoute: BrowserRoute = when {
            readerUrl != null -> BrowserRoute.Reader(readerUrl)
            openSettings -> BrowserRoute.MainSettings
            else -> BrowserRoute.Web
        }

        val effectiveMode = resolveEffectiveDayNightMode(
            appMode = loaded.settings.dayNightMode,
            globalMode = loaded.globalDayNightMode,
        )

        val initialMatches = if (!isIncognitoProcess && targetUrl != null) {
            computeMatchingScripts(
                compatibleScripts = loaded.compatibleScripts,
                attachedFiles = loaded.attachedScriptFiles,
                pageUrl = targetUrl,
            )
        } else {
            emptyList()
        }

        val initialMain = if (readerUrl == null && targetUrl != null) {
            MainWebUiState(url = targetUrl, hasLoadedAnyPage = true)
        } else {
            MainWebUiState()
        }

        _state.value = BrowserUiState(
            isInitialized = true,
            hasSavedLiteApp = loaded.liteApp != null,
            isIncognito = isIncognitoProcess,
            canPersistSettings = canPersistSettings,
            liteAppKey = loaded.liteApp?.key,
            liteAppName = loaded.liteApp?.name.orEmpty(),
            startUrl = loaded.liteApp?.startUrl,
            themeColorHex = loaded.liteApp?.themeColorHex,
            sandbox = loaded.effectiveSandbox,
            primaryHostEtldPlusOne = loaded.primaryHostEtldPlusOne,
            settings = loaded.settings,
            permissions = loaded.permissions,
            globalDayNightMode = loaded.globalDayNightMode,
            effectiveDayNightMode = effectiveMode,
            toolbarPosition = loaded.toolbarPosition,
            gesturesEnabled = loaded.gesturesEnabled,
            main = initialMain,
            popup = null,
            bookmarks = loaded.bookmarks,
            searchEndpoint = loaded.searchEndpoint,
            userscriptsVisible = loaded.userscriptsVisible,
            compatibleScripts = loaded.compatibleScripts,
            attachedScriptFiles = loaded.attachedScriptFiles,
            matchingPageScripts = initialMatches,
            iconFile = loaded.iconFile,
            iconVersion = loaded.iconVersion,
            currentRoute = initialRoute,
            sandboxLabels = loaded.sandboxLabels,
            isCurrentUrlReaderEligible = initialMain.url.let { isHttpOrHttps(it) && isReaderEligibleUrl(it) },
        )

        emitEffect(BrowserEffect.ApplyWebSettings(loaded.settings.copy(dayNightMode = effectiveMode), reload = false))
        emitEffect(BrowserEffect.UpdateWebPermissions(loaded.permissions))
        if (!isIncognitoProcess) {
            val records = if (loaded.liteApp != null) {
                attachedRecords(loaded.compatibleScripts, loaded.attachedScriptFiles)
            } else {
                emptyList()
            }
            emitEffect(BrowserEffect.UpdateWebUserScripts(records))
        }
        if (previousState.isInitialized && previousState.currentRoute !is BrowserRoute.Web) {
            emitEffect(BrowserEffect.PopToWebRoute)
        }

        if (readerUrl != null) {
            // Cold launch into Reader must NOT eagerly load ads/JS in mainCoreWebView.
            emitEffect(BrowserEffect.NavigateTo(BrowserRoute.Reader(readerUrl)))
        } else {
            if (targetUrl != null) {
                emitEffect(BrowserEffect.LoadWebUrl(WebViewTarget.MAIN, targetUrl))
            }
            if (openSettings) {
                emitEffect(BrowserEffect.NavigateTo(BrowserRoute.MainSettings))
            }
        }
    }

    private suspend fun performHostRefresh() {
        val refreshed = refreshSessionFromPersistence(consumePendingUrl = true)
        applyPendingOrLaunchNavigation(
            pendingUrl = refreshed.pendingUrl,
            explicitUrl = null,
            explicitDestination = BrowserDestination.WEB,
        )
    }

    private suspend fun refreshSessionFromPersistence(consumePendingUrl: Boolean): SessionSnapshot {
        awaitPendingPersistenceWrites()
        val current = _state.value
        val key = current.liteAppKey
        val shouldRefreshSettingsFromDb = !isIncognitoProcess || !hasSessionSettingsOverrideInIncognito
        val refreshed = withContext(ioDispatcher) {
            loadSessionSnapshot(
                liteAppKey = key,
                readSettingsAndPermissions = shouldRefreshSettingsFromDb,
                consumePendingUrl = consumePendingUrl,
            )
        }

        currentLiteApp = refreshed.liteApp
        val resolvedSettings = if (shouldRefreshSettingsFromDb) refreshed.settings else current.settings
        val resolvedPermissions = if (shouldRefreshSettingsFromDb) refreshed.permissions else current.permissions
        val effectiveMode = resolveEffectiveDayNightMode(resolvedSettings.dayNightMode, refreshed.globalDayNightMode)
        val activeUrl = current.displayedUrl
        val refreshedMatches = if (!isIncognitoProcess && activeUrl.isNotBlank()) {
            computeMatchingScripts(
                compatibleScripts = refreshed.compatibleScripts,
                attachedFiles = refreshed.attachedScriptFiles,
                pageUrl = activeUrl,
            )
        } else {
            emptyList()
        }

        _state.update { state ->
            state.copy(
                hasSavedLiteApp = refreshed.liteApp != null,
                canPersistSettings = refreshed.liteApp != null && !isIncognitoProcess,
                liteAppName = refreshed.liteApp?.name ?: state.liteAppName,
                startUrl = refreshed.liteApp?.startUrl ?: state.startUrl,
                themeColorHex = refreshed.liteApp?.themeColorHex,
                sandbox = refreshed.effectiveSandbox,
                primaryHostEtldPlusOne = refreshed.primaryHostEtldPlusOne ?: state.primaryHostEtldPlusOne,
                settings = resolvedSettings,
                permissions = resolvedPermissions,
                globalDayNightMode = refreshed.globalDayNightMode,
                effectiveDayNightMode = effectiveMode,
                toolbarPosition = refreshed.toolbarPosition,
                gesturesEnabled = refreshed.gesturesEnabled,
                bookmarks = refreshed.bookmarks,
                searchEndpoint = refreshed.searchEndpoint,
                userscriptsVisible = refreshed.userscriptsVisible,
                compatibleScripts = refreshed.compatibleScripts,
                attachedScriptFiles = refreshed.attachedScriptFiles,
                matchingPageScripts = refreshedMatches,
                iconFile = refreshed.iconFile,
                iconVersion = refreshed.iconVersion,
                sandboxLabels = refreshed.sandboxLabels,
            )
        }

        emitEffect(BrowserEffect.ApplyWebSettings(resolvedSettings.copy(dayNightMode = effectiveMode), reload = false))
        emitEffect(BrowserEffect.UpdateWebPermissions(resolvedPermissions))
        if (!isIncognitoProcess && refreshed.liteApp != null) {
            emitEffect(
                BrowserEffect.UpdateWebUserScripts(
                    attachedRecords(refreshed.compatibleScripts, refreshed.attachedScriptFiles),
                ),
            )
        }
        return refreshed
    }

    private suspend fun performNewLaunchParams(params: BrowserLaunchParams) {
        val current = _state.value
        val activeKey = current.liteAppKey
        if (params.liteAppKey != null && params.liteAppKey != activeKey) {
            performInitialize(params)
            return
        }
        val pendingUrl = if (activeKey != null) {
            withContext(ioDispatcher) { liteAppRepository.consumePendingUrl(activeKey) }
        } else {
            null
        }
        applyPendingOrLaunchNavigation(
            pendingUrl = pendingUrl,
            explicitUrl = params.initialUrl,
            explicitDestination = params.destination,
        )
    }

    private fun applyPendingOrLaunchNavigation(
        pendingUrl: PendingUrlAction?,
        explicitUrl: String?,
        explicitDestination: BrowserDestination,
    ) {
        val current = _state.value
        val targetUrl = BrowserLaunchParamsParser.normalizeNavigableOrBlankUrl(pendingUrl?.url.orEmpty())
            ?: BrowserLaunchParamsParser.normalizeNavigableOrBlankUrl(explicitUrl.orEmpty())
        val openSettings = current.canPersistSettings && (
            explicitDestination == BrowserDestination.LITE_APP_SETTINGS ||
                pendingUrl?.navigateToSettings == true
            )
        val readerUrl = targetUrl?.takeIf {
            explicitDestination == BrowserDestination.READER && isHttpOrHttps(it)
        }

        if (readerUrl != null) {
            updateState { it.copy(currentRoute = BrowserRoute.Reader(readerUrl)) }
            emitEffect(BrowserEffect.NavigateTo(BrowserRoute.Reader(readerUrl)))
            return
        }

        if (targetUrl != null) {
            if (current.popupVisible) {
                closePopupInternal()
            }
            if (current.currentRoute !is BrowserRoute.Web) {
                updateState { it.copy(currentRoute = BrowserRoute.Web) }
                emitEffect(BrowserEffect.PopToWebRoute)
            }
            loadMainUrl(targetUrl)
        }

        if (openSettings) {
            updateState { it.copy(currentRoute = BrowserRoute.MainSettings) }
            emitEffect(BrowserEffect.NavigateTo(BrowserRoute.MainSettings))
        }
    }

    private suspend fun loadSessionSnapshot(
        liteAppKey: String?,
        readSettingsAndPermissions: Boolean,
        consumePendingUrl: Boolean = true,
    ): SessionSnapshot {
        val globalDayNight = prefsRepository.getDarkMode()
        val toolbarPosition = prefsRepository.getToolbarPosition()
        val gesturesEnabled = prefsRepository.isGesturesEnabled()
        val userscriptsVisible = prefsRepository.isUserscriptsVisible()
        val sandboxLabels = liteAppRepository.getSandboxMetadata()
            .mapNotNull { meta ->
                val label = meta.label?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                meta.sandbox to label
            }
            .toMap()

        val liteApp = liteAppKey
            ?.takeIf { it.isNotBlank() && it != DEFAULT_LITE_APP_KEY }
            ?.let { liteAppRepository.getByKey(it) }
            ?.takeUnless { it.key == DEFAULT_LITE_APP_KEY }

        val pendingUrl = if (consumePendingUrl) {
            liteApp?.let { liteAppRepository.consumePendingUrl(it.key) }
        } else {
            null
        }

        val defaultSettings = if (readSettingsAndPermissions && liteApp == null) {
            liteAppRepository.getSettings(DEFAULT_LITE_APP_KEY)
        } else {
            CoreWebViewSettings()
        }
        val defaultPermissions = if (readSettingsAndPermissions && liteApp == null) {
            liteAppRepository.getPermissions(DEFAULT_LITE_APP_KEY)
        } else {
            Permissions()
        }

        val settings = if (readSettingsAndPermissions) {
            liteApp?.settings ?: defaultSettings
        } else {
            _state.value.settings
        }
        val permissions = if (readSettingsAndPermissions) {
            liteApp?.permissions ?: defaultPermissions
        } else {
            _state.value.permissions
        }

        val bookmarks = if (liteApp != null) {
            liteAppRepository.getEndpoints(liteApp.key, EndpointRole.BOOKMARK).filter { it.enabled }
        } else {
            emptyList()
        }
        val searchEndpoint = if (liteApp != null) {
            liteAppRepository.getEndpoints(liteApp.key, EndpointRole.SEARCH).firstOrNull { it.enabled }
        } else {
            null
        }
        val iconInfo = liteApp?.let { LiteAppIconStore.existingIconInfoOrNull(filesDir, it.key, ioDispatcher) }
        val iconFile = iconInfo?.file
        val iconVersion = iconInfo?.lastModifiedMs ?: 0L

        val compatibleScripts = if (!isIncognitoProcess) {
            userScriptDiskStore.listScripts().filter { it.record.isCompatible }
        } else {
            emptyList()
        }
        val attachedFiles = if (!isIncognitoProcess && liteApp != null) {
            liteAppRepository.getUserScriptsForLiteApp(liteApp.key).mapTo(linkedSetOf()) { it.fileName }
        } else {
            emptySet()
        }

        val effectiveSandbox = if (isIncognitoProcess) {
            Sandbox.INCOGNITO
        } else {
            liteApp?.sandbox?.let { Sandbox.fromProcessSuffix(it) } ?: processSandbox
        }

        val primaryHostEtldPlusOne = liteApp?.startUrl
            ?.let(::extractHostOrNull)
            ?.let { host -> effectiveTldPlusOneFn(host) ?: host }

        return SessionSnapshot(
            liteApp = liteApp,
            pendingUrl = pendingUrl,
            settings = settings,
            permissions = permissions,
            globalDayNightMode = globalDayNight,
            toolbarPosition = toolbarPosition,
            gesturesEnabled = gesturesEnabled,
            userscriptsVisible = userscriptsVisible,
            bookmarks = bookmarks,
            searchEndpoint = searchEndpoint,
            iconFile = iconFile,
            iconVersion = iconVersion,
            compatibleScripts = compatibleScripts,
            attachedScriptFiles = attachedFiles,
            effectiveSandbox = effectiveSandbox,
            primaryHostEtldPlusOne = primaryHostEtldPlusOne,
            sandboxLabels = sandboxLabels,
        )
    }

    // --- Event Action Handlers ---

    private fun handleToolbarGoBack() {
        val current = _state.value
        if (current.popupVisible) {
            if (current.popup?.canGoBack == true) {
                emitEffect(BrowserEffect.WebGoBack(WebViewTarget.POPUP))
            } else {
                closePopupInternal()
            }
        } else if (current.main.canGoBack) {
            emitEffect(BrowserEffect.WebGoBack(WebViewTarget.MAIN))
        }
    }

    private fun handleRetryFailedNavigation() {
        val target = _state.value.activeTarget
        updateWebSlice(
            target = target,
            transformMain = { it.copy(errorOverlay = null, blockedReason = null) },
            transformPopup = { it.copy(errorOverlay = null, blockedReason = null) },
        )
        emitEffect(BrowserEffect.RetryFailedNavigation(target))
    }

    private fun handleReloadCrashedRenderer() {
        val current = _state.value
        val target = when {
            current.popup?.rendererCrash != null -> WebViewTarget.POPUP
            current.main.rendererCrash != null -> WebViewTarget.MAIN
            else -> current.activeTarget
        }
        val action = when (target) {
            WebViewTarget.MAIN -> pendingMainCrashReload.also { pendingMainCrashReload = null }
            WebViewTarget.POPUP -> pendingPopupCrashReload.also { pendingPopupCrashReload = null }
        } ?: return

        updateWebSlice(
            target = target,
            transformMain = { it.copy(rendererCrash = null) },
            transformPopup = { it.copy(rendererCrash = null) },
        )
        action()
    }

    private fun handleRestartWindow() {
        val current = _state.value
        val activeUrl = BrowserLaunchParamsParser.normalizeNavigableOrBlankUrl(
            current.main.rendererCrash?.failingUrl.orEmpty(),
        ) ?: BrowserLaunchParamsParser.normalizeNavigableOrBlankUrl(current.main.url)
            ?: BrowserLaunchParamsParser.normalizeNavigableOrBlankUrl(current.startUrl.orEmpty())

        clearPendingHandlers()
        emitEffect(BrowserEffect.CloseDrawers)

        val key = current.liteAppKey
        if (current.hasSavedLiteApp && key != null && activeUrl != null) {
            viewModelScope.launch {
                withContext(ioDispatcher) {
                    liteAppRepository.putPendingUrl(
                        PendingUrlAction(
                            liteAppKey = key,
                            url = activeUrl,
                            navigateToSettings = false,
                        ),
                    )
                }
                emitEffect(BrowserEffect.RestartWindow)
            }
        } else {
            emitEffect(BrowserEffect.RestartWindow)
        }
    }

    private fun openFindInPageInternal() {
        val target = _state.value.activeTarget
        emitEffect(BrowserEffect.CloseDrawers)
        _state.update {
            it.copy(
                findInPageVisible = true,
                findTarget = target,
                findQuery = "",
                findActiveOrdinal = 0,
                findMatchCount = 0,
                findDoneCounting = true,
            )
        }
    }

    private fun updateFindQueryInternal(query: String) {
        val current = _state.value
        val target = current.activeTarget
        _state.update {
            it.copy(
                findTarget = target,
                findQuery = query,
                findActiveOrdinal = if (query.isEmpty()) 0 else it.findActiveOrdinal,
                findMatchCount = if (query.isEmpty()) 0 else it.findMatchCount,
                findDoneCounting = query.isEmpty(),
            )
        }
        if (query.isEmpty()) {
            emitEffect(BrowserEffect.ClearFindMatches(target))
        } else {
            emitEffect(BrowserEffect.StartFindInPage(target, query))
        }
    }

    private fun closeFindInPageInternal() {
        val current = _state.value
        val target = current.findTarget
        _state.update {
            it.copy(
                findInPageVisible = false,
                findQuery = "",
                findActiveOrdinal = 0,
                findMatchCount = 0,
                findDoneCounting = true,
            )
        }
        emitEffect(BrowserEffect.ClearFindMatches(target))
    }

    private fun handleOpenBookmark(url: String) {
        val normalized = BrowserLaunchParamsParser.normalizeNavigableOrBlankUrl(url) ?: run {
            emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.INVALID_URL))
            return
        }
        emitEffect(BrowserEffect.CloseDrawers)
        if (_state.value.popupVisible) {
            closePopupInternal()
        }
        loadMainUrl(normalized)
    }

    private fun handlePromptAddBookmark() {
        val current = _state.value
        if (!current.canPersistSettings) {
            emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.BOOKMARK_INCOGNITO_DISABLED))
            return
        }
        val activeUrl = current.displayedUrl.trim()
        if (!ExternalIntentSanitizer.isAllowedHttpRedirectFallback(activeUrl)) {
            emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.BOOKMARK_INVALID))
            return
        }
        val defaultTitle = current.displayedTitle.trim().ifEmpty { current.liteAppName }
        emitEffect(BrowserEffect.CloseDrawers)
        showInteractiveDialog(BrowserDialogState.AddBookmark(defaultTitle = defaultTitle, url = activeUrl))
    }

    private fun handleConfirmAddBookmark(title: String, url: String) {
        dismissActiveDialogInternal()
        val current = _state.value
        val key = current.liteAppKey
        if (!current.canPersistSettings || key == null) {
            emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.BOOKMARK_INCOGNITO_DISABLED))
            return
        }
        val trimmedUrl = url.trim()
        if (!ExternalIntentSanitizer.isAllowedHttpRedirectFallback(trimmedUrl)) {
            emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.BOOKMARK_INVALID))
            return
        }
        val resolvedTitle = title.trim().ifEmpty { trimmedUrl }
        viewModelScope.launch {
            val outcome = withContext(ioDispatcher) {
                val existing = liteAppRepository.getEndpoints(key, EndpointRole.BOOKMARK)
                if (existing.any { it.url == trimmedUrl }) {
                    return@withContext BookmarkInsertOutcome.Duplicate(existing.filter { it.enabled })
                }
                liteAppRepository.insertEndpoint(
                    Endpoint(
                        liteAppKey = key,
                        role = EndpointRole.BOOKMARK,
                        url = trimmedUrl,
                        enabled = true,
                        name = resolvedTitle,
                    ),
                )
                val updated = liteAppRepository.getEndpoints(key, EndpointRole.BOOKMARK).filter { it.enabled }
                BookmarkInsertOutcome.Inserted(updated)
            }
            when (outcome) {
                is BookmarkInsertOutcome.Duplicate -> {
                    _state.update { it.copy(bookmarks = outcome.bookmarks) }
                    emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.BOOKMARK_ALREADY_EXISTS))
                }
                is BookmarkInsertOutcome.Inserted -> {
                    _state.update { it.copy(bookmarks = outcome.bookmarks) }
                    emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.BOOKMARK_ADDED))
                }
            }
        }
    }

    private fun handleDeleteBookmark(endpointId: Long) {
        val current = _state.value
        val key = current.liteAppKey
        if (!current.canPersistSettings || key == null) return
        viewModelScope.launch {
            val updated = withContext(ioDispatcher) {
                liteAppRepository.deleteEndpoint(endpointId)
                liteAppRepository.getEndpoints(key, EndpointRole.BOOKMARK).filter { it.enabled }
            }
            _state.update { it.copy(bookmarks = updated) }
        }
    }

    private fun applyQuickSetting(
        reload: Boolean,
        transform: (CoreWebViewSettings) -> CoreWebViewSettings,
    ) {
        if (isIncognitoProcess) {
            hasSessionSettingsOverrideInIncognito = true
        }
        val nextState = _state.updateAndGet { state ->
            val updatedSettings = transform(state.settings)
            val effectiveMode = resolveEffectiveDayNightMode(updatedSettings.dayNightMode, state.globalDayNightMode)
            state.copy(
                settings = updatedSettings,
                effectiveDayNightMode = effectiveMode,
            )
        }
        emitEffect(
            BrowserEffect.ApplyWebSettings(
                settings = nextState.settings.copy(dayNightMode = nextState.effectiveDayNightMode),
                reload = reload,
            ),
        )
        val key = nextState.liteAppKey
        if (nextState.canPersistSettings && key != null) {
            val settingsSnapshot = nextState.settings
            enqueuePersistenceWrite {
                liteAppRepository.updateSettings(key, settingsSnapshot)
            }
        }
    }

    private fun handleOpenLiteAppSettings() {
        val initial = _state.value
        if (!initial.canPersistSettings || initial.currentRoute.isSettingsRoute) return
        emitEffect(BrowserEffect.CloseDrawers)
        viewModelScope.launch {
            stateSyncMutex.withLock {
                awaitPendingPersistenceWrites()
                val current = _state.value
                if (!current.canPersistSettings || current.currentRoute.isSettingsRoute) {
                    return@withLock
                }
                updateState { it.copy(currentRoute = BrowserRoute.MainSettings) }
                emitEffect(BrowserEffect.NavigateTo(BrowserRoute.MainSettings))
            }
        }
    }

    private fun handleShareCurrentPage() {
        val current = _state.value
        val url = current.displayedUrl.trim()
        if (!ExternalIntentSanitizer.isAllowedHttpRedirectFallback(url)) {
            emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.INVALID_URL))
            return
        }
        val title = current.displayedTitle.trim().ifEmpty { current.liteAppName.trim() }.ifEmpty { null }
        emitEffect(BrowserEffect.CloseDrawers)
        emitEffect(BrowserEffect.ShareUrl(url = url, title = title))
    }

    private fun handleCopyCurrentUrl() {
        val url = _state.value.displayedUrl.trim()
        if (url.isEmpty()) return
        emitEffect(BrowserEffect.CloseDrawers)
        emitEffect(BrowserEffect.CopyToClipboard(url))
        emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.URL_COPIED))
    }

    private fun handleAddToHomeScreen() {
        val current = _state.value
        val app = currentLiteApp ?: return
        if (!current.canPersistSettings) return
        emitEffect(BrowserEffect.CloseDrawers)
        emitEffect(BrowserEffect.PinShortcut(app))
    }

    private fun handleOpenCurrentInBrowser() {
        val url = _state.value.displayedUrl.trim()
        if (!ExternalIntentSanitizer.isAllowedHttpRedirectFallback(url)) {
            emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.INVALID_URL))
            return
        }
        emitEffect(BrowserEffect.CloseDrawers)
        emitEffect(BrowserEffect.OpenExternalBrowser(url))
    }

    private fun handleOpenSearchPrompt() {
        val endpoint = _state.value.searchEndpoint ?: return
        emitEffect(BrowserEffect.CloseDrawers)
        showInteractiveDialog(
            BrowserDialogState.SearchEndpoint(
                endpointName = endpoint.name,
                templateUrl = endpoint.url,
            ),
        )
    }

    private fun handleSubmitSearchQuery(query: String) {
        dismissActiveDialogInternal()
        val trimmedQuery = query.trim()
        if (trimmedQuery.isEmpty()) return
        val template = _state.value.searchEndpoint?.url?.trim() ?: return
        val encoded = ShareTemplateFormatter.percentEncodeUtf8(trimmedQuery)
        val expandedUrl = if ("%s" in template) {
            template.replace("%s", encoded)
        } else {
            template + encoded
        }
        if (!ExternalIntentSanitizer.isAllowedHttpRedirectFallback(expandedUrl)) {
            emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.SEARCH_INVALID))
            return
        }
        if (_state.value.popupVisible) {
            closePopupInternal()
        }
        loadMainUrl(expandedUrl)
    }

    private fun handleOpenReaderMode() {
        val url = _state.value.displayedUrl.trim()
        if (!isHttpOrHttps(url) || !isReaderEligibleUrl(url)) {
            emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.INVALID_URL))
            return
        }
        emitEffect(BrowserEffect.CloseDrawers)
        val route = BrowserRoute.Reader(url)
        _state.update { it.copy(currentRoute = route) }
        emitEffect(BrowserEffect.NavigateTo(route))
    }

    private fun handleOpenSandboxPicker() {
        val current = _state.value
        if (!current.canSwitchSandbox) return
        emitEffect(BrowserEffect.CloseDrawers)
        showInteractiveDialog(
            BrowserDialogState.SandboxPicker(
                currentSandbox = current.sandbox,
                customLabels = current.sandboxLabels,
            ),
        )
    }

    private fun handleSelectSandbox(targetSandbox: Sandbox) {
        dismissActiveDialogInternal()
        val current = _state.value
        val key = current.liteAppKey
        if (!current.canSwitchSandbox || key == null) return
        if (targetSandbox == current.sandbox) return

        val activeUrl = BrowserLaunchParamsParser.normalizeNavigableOrBlankUrl(current.main.url)
            ?: BrowserLaunchParamsParser.normalizeNavigableOrBlankUrl(current.startUrl.orEmpty())
        emitEffect(BrowserEffect.CloseDrawers)

        viewModelScope.launch {
            awaitPendingPersistenceWrites()
            withContext(ioDispatcher) {
                liteAppRepository.updateSandbox(key, targetSandbox)
                liteAppRepository.putPendingUrl(
                    PendingUrlAction(
                        liteAppKey = key,
                        url = activeUrl,
                        navigateToSettings = false,
                    ),
                )
            }
            emitEffect(
                BrowserEffect.RelaunchInSandbox(
                    LiteAppLaunchRequest(
                        liteAppKey = key,
                        url = activeUrl,
                        destination = BrowserDestination.WEB,
                        forceIncognito = false,
                    ),
                ),
            )
            emitEffect(BrowserEffect.FinishTask)
        }
    }

    private fun handleToggleUserScript(fileName: String, attach: Boolean) {
        val current = _state.value
        val key = current.liteAppKey
        if (!current.canPersistSettings || key == null) return
        val script = current.compatibleScripts.firstOrNull { it.fileName == fileName } ?: return

        viewModelScope.launch {
            val updatedAttached = withContext(ioDispatcher) {
                if (attach) {
                    liteAppRepository.addUserScriptToLiteApp(key, UserScriptRef(fileName))
                } else {
                    liteAppRepository.removeUserScriptFromLiteApp(key, UserScriptRef(fileName))
                }
                liteAppRepository.getUserScriptsForLiteApp(key).mapTo(linkedSetOf()) { it.fileName }
            }

            val updatedMatches = computeMatchingScripts(
                compatibleScripts = _state.value.compatibleScripts,
                attachedFiles = updatedAttached,
                pageUrl = _state.value.displayedUrl,
            )

            _state.update {
                it.copy(
                    attachedScriptFiles = updatedAttached,
                    matchingPageScripts = updatedMatches,
                )
            }
            emitEffect(BrowserEffect.UpdateWebUserScripts(attachedRecords(_state.value.compatibleScripts, updatedAttached)))

            val activeUrl = _state.value.displayedUrl
            if (attach && isHttpOrHttps(activeUrl)) {
                val matchesNow = withContext(defaultDispatcher) {
                    runCatching {
                        selectMatchingScriptsFn(listOf(script.record), activeUrl, script.record.runAt).isNotEmpty()
                    }.getOrDefault(false)
                }
                if (matchesNow) {
                    emitEffect(BrowserEffect.RunMatchingUserScripts(script.record.runAt, activeUrl))
                }
            }
        }
    }

    private fun handleConfirmInstallUserScript(url: String) {
        dismissActiveDialogInternal()
        if (isIncognitoProcess) {
            emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.USERSCRIPT_INCOGNITO_DISABLED))
            return
        }
        val httpUrl = url.trim().toHttpUrlOrNull()
        if (httpUrl == null || (!httpUrl.isHttps && httpUrl.host !in LOOPBACK_HOSTS)) {
            emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.USERSCRIPT_INVALID_URL))
            return
        }

        val current = _state.value
        val key = current.liteAppKey

        viewModelScope.launch {
            val saved = try {
                val fetchResult = httpFetcher.fetchBytes(
                    url = httpUrl.toString(),
                    forceNetwork = true,
                    maxBytes = UserScriptDiskStore.MAX_USERSCRIPT_BYTES,
                )
                val response = fetchResult.getOrNull()
                if (response == null || response.statusCode !in 200..299) {
                    emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.USERSCRIPT_INSTALL_FAILED))
                    return@launch
                }
                val rawSource = response.bodyBytes.toString(Charsets.UTF_8)
                val suggestedFileName = httpUrl.pathSegments.lastOrNull()?.takeIf { it.isNotBlank() }
                userScriptDiskStore.saveScript(
                    rawSource = rawSource,
                    suggestedFileName = suggestedFileName,
                    overwriteExisting = false,
                ).getOrNull()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }

            if (saved == null) {
                emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.USERSCRIPT_INSTALL_FAILED))
                return@launch
            }

            val (compatible, attached) = try {
                withContext(ioDispatcher) {
                    if (current.hasSavedLiteApp && key != null) {
                        liteAppRepository.addUserScriptToLiteApp(key, UserScriptRef(saved.fileName))
                    }
                    val scripts = userScriptDiskStore.listScripts().filter { it.record.isCompatible }
                    val attachedSet = if (current.hasSavedLiteApp && key != null) {
                        liteAppRepository.getUserScriptsForLiteApp(key).mapTo(linkedSetOf()) { it.fileName }
                    } else {
                        emptySet()
                    }
                    scripts to attachedSet
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.USERSCRIPT_INSTALL_FAILED))
                return@launch
            }

            val activeUrl = _state.value.displayedUrl
            val matches = computeMatchingScripts(
                compatibleScripts = compatible,
                attachedFiles = attached,
                pageUrl = activeUrl,
            )

            updateState { state ->
                state.copy(
                    compatibleScripts = compatible,
                    attachedScriptFiles = attached,
                    matchingPageScripts = matches,
                    pendingInstallUserScriptUrl = if (state.pendingInstallUserScriptUrl == httpUrl.toString()) {
                        null
                    } else {
                        state.pendingInstallUserScriptUrl
                    },
                )
            }

            if (current.hasSavedLiteApp) {
                emitEffect(BrowserEffect.UpdateWebUserScripts(attachedRecords(compatible, attached)))
                if (isHttpOrHttps(activeUrl)) {
                    val matchesPageNow = withContext(defaultDispatcher) {
                        runCatching {
                            selectMatchingScriptsFn(listOf(saved.record), activeUrl, saved.record.runAt).isNotEmpty()
                        }.getOrDefault(false)
                    }
                    if (matchesPageNow) {
                        emitEffect(BrowserEffect.RunMatchingUserScripts(saved.record.runAt, activeUrl))
                    }
                }
            }

            emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.USERSCRIPT_INSTALLED, saved.record.displayName))
        }
    }

    // --- Context Menu & Reader Link Handlers ---

    private fun handleContextMenuOpenInApp(url: String) {
        dismissActiveDialogInternal()
        if (!ExternalIntentSanitizer.isAllowedHttpRedirectFallback(url)) return
        val target = _state.value.activeTarget
        updateWebSlice(
            target = target,
            transformMain = { it.copy(url = url, hasLoadedAnyPage = true) },
            transformPopup = { it.copy(url = url) },
        )
        emitEffect(BrowserEffect.LoadWebUrl(target, url))
    }

    private fun handleContextMenuOpenInBrowser(url: String) {
        dismissActiveDialogInternal()
        if (!ExternalIntentSanitizer.isAllowedHttpRedirectFallback(url)) return
        emitEffect(BrowserEffect.OpenExternalBrowser(url))
    }

    private fun handleContextMenuOpenReader(url: String) {
        dismissActiveDialogInternal()
        val trimmed = url.trim()
        if (!isHttpOrHttps(trimmed)) return
        val route = BrowserRoute.Reader(trimmed)
        _state.update { it.copy(currentRoute = route) }
        emitEffect(BrowserEffect.NavigateTo(route))
    }

    private fun handleContextMenuCopyUrl(url: String) {
        dismissActiveDialogInternal()
        if (url.isBlank()) return
        emitEffect(BrowserEffect.CopyToClipboard(url))
        emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.URL_COPIED))
    }

    private fun handleContextMenuShareUrl(url: String) {
        dismissActiveDialogInternal()
        if (!ExternalIntentSanitizer.isAllowedHttpRedirectFallback(url)) return
        emitEffect(BrowserEffect.ShareUrl(url = url, title = null))
    }

    private fun handleContextMenuSaveImage(url: String) {
        dismissActiveDialogInternal()
        if (url.isBlank()) return
        emitEffect(BrowserEffect.TriggerDownload(_state.value.activeTarget, url = url, mimeType = null))
    }

    private fun handleOpenReaderLinkInWeb(url: String) {
        val trimmed = url.trim()
        if (!ExternalIntentSanitizer.isAllowedHttpRedirectFallback(trimmed)) {
            emitEffect(BrowserEffect.ShowToastMessageRes(BrowserToastKey.INVALID_URL))
            return
        }
        if (_state.value.popupVisible) {
            closePopupInternal()
        }
        loadMainUrl(trimmed)
        if (_state.value.currentRoute !is BrowserRoute.Web) {
            emitEffect(BrowserEffect.PopNavBackStack)
        }
    }

    // --- Modal Handlers (Fail-Closed) ---

    private fun handleSubmitHttpAuth(requestId: Long, username: String, password: String) {
        val handler = pendingHttpAuth.remove(requestId) ?: return
        dismissMatchingDialog(requestId)
        handler.proceed(username, password)
    }

    private fun handleCancelHttpAuth(requestId: Long) {
        val handler = pendingHttpAuth.remove(requestId) ?: return
        dismissMatchingDialog(requestId)
        handler.cancel()
    }

    private fun handleSubmitSslDecision(requestId: Long, remember: Boolean, ttlSeconds: Long) {
        val handler = pendingSslErrors.remove(requestId) ?: return
        dismissMatchingDialog(requestId)

        if (!remember) {
            handler.respond(SslErrorAction.ProceedOnce(handler.info.host))
            return
        }

        val spki = handler.info.spkiSha256Hex?.trim()?.lowercase(Locale.ROOT)
        val validTtl = ttlSeconds in BrowserDialogState.SslWarning.ALLOWED_TTL_SECONDS &&
            SslErrorPolicy.validateTtlSeconds(ttlSeconds) != null
        if (isIncognitoProcess ||
            handler.info.host.isBlank() ||
            spki == null ||
            !SslErrorPolicy.isValidSpkiSha256Hex(spki) ||
            !validTtl
        ) {
            // Fail closed on invalid TTLs, missing SPKI, or Incognito attempts.
            handler.respond(SslErrorAction.Cancel)
            return
        }

        handler.respond(
            SslErrorAction.ProceedAndRemember(
                host = handler.info.host,
                spkiSha256Hex = spki,
                ttlSeconds = ttlSeconds,
            ),
        )
    }

    private fun handleCancelSslWarning(requestId: Long) {
        val handler = pendingSslErrors.remove(requestId) ?: return
        dismissMatchingDialog(requestId)
        handler.respond(SslErrorAction.Cancel)
    }

    private fun handleRespondSitePermission(requestId: Long, granted: Boolean, remember: Boolean) {
        val handler = pendingPermissions.remove(requestId) ?: return
        dismissMatchingDialog(requestId)
        handler.onDecision(granted)

        if (!remember) return

        val current = _state.value
        val key = current.liteAppKey
        if (!current.canPersistSettings || key == null) return

        val newState = if (granted) PermissionState.GRANTED else PermissionState.DENIED
        val nextState = _state.updateAndGet { state ->
            if (!state.canPersistSettings || state.liteAppKey != key) {
                state
            } else {
                val updatedPermissions = when (handler.category) {
                    PermissionCategory.LOCATION -> state.permissions.copy(location = newState)
                    PermissionCategory.FILES -> state.permissions.copy(files = newState)
                    PermissionCategory.AUDIO_VIDEO -> state.permissions.copy(cameraMic = newState)
                }
                state.copy(permissions = updatedPermissions)
            }
        }
        if (nextState.canPersistSettings && nextState.liteAppKey == key) {
            val permissionsSnapshot = nextState.permissions
            emitEffect(BrowserEffect.UpdateWebPermissions(permissionsSnapshot))
            enqueuePersistenceWrite {
                liteAppRepository.updatePermissions(key, permissionsSnapshot)
            }
        }
    }

    private fun handleConfirmDownload(requestId: Long, filename: String, mimeType: String) {
        val handler = pendingDownloads.remove(requestId) ?: return
        dismissMatchingDialog(requestId)
        val trimmedFilename = filename.trim()
        val trimmedMime = mimeType.trim()
        if (trimmedFilename.isEmpty() || trimmedMime.isEmpty()) return
        handler.confirm(trimmedFilename, trimmedMime)
    }

    private fun handleOpenDownloadExternal(requestId: Long, url: String) {
        pendingDownloads.remove(requestId)
        dismissMatchingDialog(requestId)
        if (ExternalIntentSanitizer.isAllowedHttpRedirectFallback(url)) {
            emitEffect(BrowserEffect.OpenExternalBrowser(url))
        }
    }

    private fun handleCancelDownload(requestId: Long) {
        pendingDownloads.remove(requestId)
        dismissMatchingDialog(requestId)
    }

    // --- Internal Helpers ---

    /**
     * Serializes async DB writes in FIFO order so rapid settings/permission edits cannot
     * complete out of order on a multi-threaded IO dispatcher and clobber newer values.
     */
    private fun enqueuePersistenceWrite(op: suspend () -> Unit) {
        var jobToStart: Job? = null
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
                jobToStart = created
            }
        }
        jobToStart?.start()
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

    private suspend fun awaitPendingPersistenceWrites() {
        val job = synchronized(persistenceQueueLock) { persistenceDrainJob }
        job?.join()
    }

    private fun closePopupInternal() {
        val currentSnapshot = _state.value
        val hadPopup = currentSnapshot.popup != null
        val shouldExitPopupFullscreen = hadPopup &&
            currentSnapshot.html5Fullscreen &&
            html5FullscreenTarget != WebViewTarget.MAIN
        if (shouldExitPopupFullscreen) {
            html5FullscreenTarget = null
        }
        pendingPopupCrashReload = null
        cancelPendingHandlersForTarget(WebViewTarget.POPUP)
        val findWasOnPopup = currentSnapshot.findInPageVisible && currentSnapshot.findTarget == WebViewTarget.POPUP
        updateState { current ->
            current.copy(
                popup = null,
                html5Fullscreen = if (shouldExitPopupFullscreen) false else current.html5Fullscreen,
                findInPageVisible = if (findWasOnPopup) false else current.findInPageVisible,
                findQuery = if (findWasOnPopup) "" else current.findQuery,
                findActiveOrdinal = if (findWasOnPopup) 0 else current.findActiveOrdinal,
                findMatchCount = if (findWasOnPopup) 0 else current.findMatchCount,
                findDoneCounting = if (findWasOnPopup) true else current.findDoneCounting,
            )
        }
        if (shouldExitPopupFullscreen) {
            emitEffect(BrowserEffect.ExitHtml5FullScreen)
        }
        if (findWasOnPopup) {
            emitEffect(BrowserEffect.ClearFindMatches(WebViewTarget.POPUP))
        }
        if (hadPopup) {
            emitEffect(BrowserEffect.ClosePopupWindow)
        }
        recomputeMatchingPageScripts(_state.value.main.url)
    }

    private fun recomputeMatchingPageScripts(pageUrl: String) {
        if (isIncognitoProcess || pageUrl.isBlank()) {
            userScriptMatchJob?.cancel()
            _state.update { it.copy(matchingPageScripts = emptyList()) }
            return
        }
        val compatible = _state.value.compatibleScripts
        val attached = _state.value.attachedScriptFiles
        userScriptMatchJob?.cancel()
        userScriptMatchJob = viewModelScope.launch {
            val matched = computeMatchingScripts(
                compatibleScripts = compatible,
                attachedFiles = attached,
                pageUrl = pageUrl,
            )
            _state.update { it.copy(matchingPageScripts = matched) }
        }
    }

    private suspend fun computeMatchingScripts(
        compatibleScripts: List<StoredUserScript>,
        attachedFiles: Set<String>,
        pageUrl: String,
    ): List<StoredUserScript> {
        if (compatibleScripts.isEmpty()) return emptyList()
        return withContext(defaultDispatcher) {
            val matchedNames = linkedSetOf<String>()
            if (isHttpOrHttps(pageUrl)) {
                val records = compatibleScripts.map { it.record }
                for (runAt in UserScriptRunAt.entries) {
                    val phaseMatches = runCatching {
                        selectMatchingScriptsFn(records, pageUrl, runAt)
                    }.getOrDefault(emptyList())
                    for (match in phaseMatches) {
                        matchedNames += match.fileName
                    }
                }
            }
            matchedNames += attachedFiles
            compatibleScripts.filter { it.fileName in matchedNames }
        }
    }

    private fun attachedRecords(
        compatibleScripts: List<StoredUserScript>,
        attachedFiles: Set<String>,
    ): List<UserScriptRecord> =
        compatibleScripts.filter { it.fileName in attachedFiles }.map { it.record }

    private fun showInteractiveDialog(dialog: BrowserDialogState) {
        showInteractiveDialogCancellingReplaced(dialog) {}
    }

    private inline fun showInteractiveDialogCancellingReplaced(
        dialog: BrowserDialogState,
        registerNewHandler: () -> Unit,
    ) {
        cancelPendingHandlerForDialog(_state.value.activeDialog)
        if (dialog !is BrowserDialogState.ExitConfirm) {
            exitConfirmShownAtMs = null
        }
        registerNewHandler()
        updateState { it.copy(activeDialog = dialog) }
    }

    private fun dismissActiveDialogInternal() {
        val currentDialog = _state.value.activeDialog
        cancelPendingHandlerForDialog(currentDialog)
        if (currentDialog is BrowserDialogState.ExitConfirm) {
            exitConfirmShownAtMs = null
        }
        updateState { it.copy(activeDialog = null) }
    }

    private fun dismissMatchingDialog(requestId: Long) {
        _state.update { current ->
            val active = current.activeDialog
            if (active != null && active.requestIdOrNull() == requestId) {
                current.copy(activeDialog = null)
            } else {
                current
            }
        }
    }

    private fun cancelPendingHandlerForDialog(dialog: BrowserDialogState?) {
        when (dialog) {
            is BrowserDialogState.HttpAuth -> pendingHttpAuth.remove(dialog.requestId)?.cancel()
            is BrowserDialogState.SslWarning -> pendingSslErrors.remove(dialog.requestId)?.respond(SslErrorAction.Cancel)
            is BrowserDialogState.SitePermission -> pendingPermissions.remove(dialog.requestId)?.onDecision(false)
            is BrowserDialogState.DownloadConfirm -> pendingDownloads.remove(dialog.requestId)
            else -> Unit
        }
    }

    private fun cancelPendingHandlersForTarget(target: WebViewTarget) {
        val activeRequestId = _state.value.activeDialog?.requestIdOrNull()
        val c1 = removePendingForTarget(pendingHttpAuth, activeRequestId, target, { it.target }, { it.cancel() })
        val c2 = removePendingForTarget(
            pendingSslErrors,
            activeRequestId,
            target,
            { it.target },
            { it.respond(SslErrorAction.Cancel) },
        )
        val c3 = removePendingForTarget(
            pendingPermissions,
            activeRequestId,
            target,
            { it.target },
            { it.onDecision(false) },
        )
        val c4 = removePendingForTarget(pendingDownloads, activeRequestId, target, { it.target }, {})

        if (c1 || c2 || c3 || c4) {
            updateState { it.copy(activeDialog = null) }
        }
    }

    private inline fun <T> removePendingForTarget(
        map: LinkedHashMap<Long, T>,
        activeRequestId: Long?,
        target: WebViewTarget,
        targetOf: (T) -> WebViewTarget,
        onCancel: (T) -> Unit,
    ): Boolean {
        var clearedActive = false
        val iter = map.entries.iterator()
        while (iter.hasNext()) {
            val (id, handler) = iter.next()
            if (targetOf(handler) == target) {
                iter.remove()
                onCancel(handler)
                if (id == activeRequestId) clearedActive = true
            }
        }
        return clearedActive
    }

    private fun cancelAllPendingHandlers() {
        val authHandlers = pendingHttpAuth.values.toList()
        pendingHttpAuth.clear()
        authHandlers.forEach { it.cancel() }

        val sslHandlers = pendingSslErrors.values.toList()
        pendingSslErrors.clear()
        sslHandlers.forEach { it.respond(SslErrorAction.Cancel) }

        val permHandlers = pendingPermissions.values.toList()
        pendingPermissions.clear()
        permHandlers.forEach { it.onDecision(false) }

        pendingDownloads.clear()
    }

    private fun loadMainUrl(url: String) {
        pendingWebReloadOnReturnToWeb = false
        updateState { state ->
            state.copy(
                main = state.main.copy(
                    url = url,
                    errorOverlay = null,
                    blockedReason = null,
                    rendererCrash = null,
                    hasLoadedAnyPage = true,
                ),
                readerReadyArticle = null,
                discoveredPageMetadata = null,
            )
        }
        emitEffect(BrowserEffect.LoadWebUrl(WebViewTarget.MAIN, url))
    }

    private fun updateState(transform: (BrowserUiState) -> BrowserUiState) {
        _state.update { current ->
            val next = transform(current)
            val url = next.displayedUrl
            val eligible = if (url == current.displayedUrl && next.isInitialized == current.isInitialized) {
                next.isCurrentUrlReaderEligible
            } else {
                isHttpOrHttps(url) && isReaderEligibleUrl(url)
            }
            if (eligible == next.isCurrentUrlReaderEligible) next else next.copy(isCurrentUrlReaderEligible = eligible)
        }
    }

    private fun updateWebSlice(
        target: WebViewTarget,
        transformMain: (MainWebUiState) -> MainWebUiState,
        transformPopup: (PopupWebUiState) -> PopupWebUiState,
    ) {
        updateState { current ->
            when (target) {
                WebViewTarget.MAIN -> current.copy(main = transformMain(current.main))
                WebViewTarget.POPUP -> {
                    val existingPopup = current.popup ?: return@updateState current
                    current.copy(popup = transformPopup(existingPopup))
                }
            }
        }
    }

    private fun emitEffect(effect: BrowserEffect) {
        val result = _effects.trySend(effect)
        if (!result.isSuccess) {
            viewModelScope.launch { _effects.send(effect) }
        }
    }

    private fun resolveEffectiveDayNightMode(
        appMode: DayNightMode,
        globalMode: DayNightMode,
    ): DayNightMode = if (appMode != DayNightMode.SYSTEM) appMode else globalMode

    private fun nextDayNightMode(current: DayNightMode): DayNightMode = when (current) {
        DayNightMode.DAY -> DayNightMode.NIGHT
        DayNightMode.NIGHT -> DayNightMode.SYSTEM
        DayNightMode.SYSTEM -> DayNightMode.DAY
    }

    private fun extractHostOrNull(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        return try {
            URI(trimmed).host?.trimEnd('.')?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun isHttpOrHttps(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    private fun BrowserDialogState.requestIdOrNull(): Long? = when (this) {
        is BrowserDialogState.HttpAuth -> requestId
        is BrowserDialogState.SslWarning -> requestId
        is BrowserDialogState.SitePermission -> requestId
        is BrowserDialogState.DownloadConfirm -> requestId
        else -> null
    }

    private class PendingHttpAuthHandler(
        val target: WebViewTarget,
        private val proceedFn: (String, String) -> Unit,
        private val cancelFn: () -> Unit,
    ) {
        private val handled = AtomicBoolean(false)

        fun proceed(username: String, password: String) {
            if (handled.compareAndSet(false, true)) {
                proceedFn(username, password)
            }
        }

        fun cancel() {
            if (handled.compareAndSet(false, true)) {
                cancelFn()
            }
        }
    }

    private class PendingSslHandler(
        val target: WebViewTarget,
        val info: SslCertificateInfo,
        private val respondFn: (SslErrorAction) -> Unit,
    ) {
        private val handled = AtomicBoolean(false)

        fun respond(action: SslErrorAction) {
            if (handled.compareAndSet(false, true)) {
                respondFn(action)
            }
        }
    }

    private class PendingPermissionHandler(
        val target: WebViewTarget,
        val category: PermissionCategory,
        private val decisionFn: (Boolean) -> Unit,
    ) {
        private val handled = AtomicBoolean(false)

        fun onDecision(granted: Boolean) {
            if (handled.compareAndSet(false, true)) {
                decisionFn(granted)
            }
        }
    }

    private class PendingDownloadHandler(
        val target: WebViewTarget,
        private val confirmFn: (String, String) -> Unit,
    ) {
        private val handled = AtomicBoolean(false)

        fun confirm(filename: String, mimeType: String) {
            if (handled.compareAndSet(false, true)) {
                confirmFn(filename, mimeType)
            }
        }
    }

    private data class SessionSnapshot(
        val liteApp: LiteApp?,
        val pendingUrl: PendingUrlAction?,
        val settings: CoreWebViewSettings,
        val permissions: Permissions,
        val globalDayNightMode: DayNightMode,
        val toolbarPosition: ToolbarPosition,
        val gesturesEnabled: Boolean,
        val userscriptsVisible: Boolean,
        val bookmarks: List<Endpoint>,
        val searchEndpoint: Endpoint?,
        val iconFile: File?,
        val iconVersion: Long,
        val compatibleScripts: List<StoredUserScript>,
        val attachedScriptFiles: Set<String>,
        val effectiveSandbox: Sandbox,
        val primaryHostEtldPlusOne: String?,
        val sandboxLabels: Map<Sandbox, String>,
    )

    private sealed interface BookmarkInsertOutcome {
        data class Duplicate(val bookmarks: List<Endpoint>) : BookmarkInsertOutcome
        data class Inserted(val bookmarks: List<Endpoint>) : BookmarkInsertOutcome
    }

    companion object {
        const val MIN_TEXT_ZOOM: Int = 50
        const val MAX_TEXT_ZOOM: Int = 250
        private val LOOPBACK_HOSTS: Set<String> = setOf("localhost", "127.0.0.1", "::1")
    }
}
