package com.litebox

import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.GravityCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.compose.rememberNavController
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.litebox.core.model.AdminDestination
import com.litebox.core.model.BrowserDestination
import com.litebox.core.model.ColorContrast
import com.litebox.core.model.LaunchIntentExtras
import com.litebox.core.model.PermissionCategory
import com.litebox.core.model.Sandbox
import com.litebox.core.model.SandboxPalette
import com.litebox.core.model.ToolbarPosition
import com.litebox.core.rustbridge.ProcessGuard
import com.litebox.core.rustbridge.RustCoreBridge
import com.litebox.core.ui.icons.MonogramBitmapRenderer
import com.litebox.core.ui.theme.LiteBoxTheme
import com.litebox.core.ui.theme.ReaderColorPalette
import com.litebox.core.webview.CoreWebView
import com.litebox.core.webview.CoreWebViewConfig
import com.litebox.core.webview.DownloadCompletionEvent
import com.litebox.core.webview.DownloadRequest
import com.litebox.core.webview.ExternalIntentSanitizer
import com.litebox.core.webview.HttpAuthChallenge
import com.litebox.core.webview.PageBlockReason
import com.litebox.core.webview.RuntimePermissionRequester
import com.litebox.core.webview.SpecialUrlHandler
import com.litebox.core.webview.SslCertificateInfo
import com.litebox.core.webview.SslErrorAction
import com.litebox.core.webview.WebNavigationError
import com.litebox.core.webview.WebViewDependencies
import com.litebox.core.webview.WebViewHostCallbacks
import com.litebox.core.webview.WebViewPageMetadataEvent
import com.litebox.core.webview.userscripts.UserScriptDiskStore
import com.litebox.di.LiteBoxAppContainer
import com.litebox.feature.browser.BrowserEffect
import com.litebox.feature.browser.BrowserEvent
import com.litebox.feature.browser.BrowserLaunchParamsParser
import com.litebox.feature.browser.BrowserToastKey
import com.litebox.feature.browser.BrowserUiState
import com.litebox.feature.browser.BrowserViewModel
import com.litebox.feature.browser.WebViewTarget
import com.litebox.feature.browser.navigation.BrowserRoute
import com.litebox.feature.browser.reader.ReaderUiState
import com.litebox.feature.browser.reader.ReaderViewModel
import com.litebox.feature.browser.settings.EndpointTester
import com.litebox.feature.browser.settings.LiteAppSettingsEffect
import com.litebox.feature.browser.settings.LiteAppSettingsViewModel
import com.litebox.feature.browser.settings.SettingsToastKey
import com.litebox.feature.browser.ui.BookmarksDrawer
import com.litebox.feature.browser.ui.BrowserDialogHost
import com.litebox.feature.browser.ui.BrowserNavContainer
import com.litebox.feature.browser.ui.BrowserProgressBar
import com.litebox.feature.browser.ui.FindInPageBar
import com.litebox.feature.browser.ui.QuickSettingsDrawer
import com.litebox.feature.shortcuts.PinShortcutResult
import com.litebox.icons.IconPngDecoder
import com.litebox.routing.MultiWindowRouter
import com.litebox.workers.SyncOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.IOException
import com.litebox.feature.browser.R as BrowserR
import com.litebox.feature.shortcuts.R as ShortcutsR

/**
 * Multi-process Lite-App and browsing host integrating `DrawerLayout` drawers, persistent
 * `screen_browser.xml` (`CoreWebView` main + popup), Compose `NavHost`, and 8-tier Back priority.
 */
open class BrowserActivity : ComponentActivity() {
    protected open val isIncognitoActivity: Boolean = false

    private lateinit var appContainer: LiteBoxAppContainer
    private lateinit var sharedWebViewDependencies: WebViewDependencies

    private val isIncognitoProcess: Boolean
        get() = isIncognitoActivity || appContainer.processSandbox == Sandbox.INCOGNITO

    private val browserViewModel: BrowserViewModel by viewModels {
        BrowserViewModelFactory(
            appContainer = appContainer,
            isIncognitoProcess = isIncognitoProcess,
        )
    }

    private val readerViewModel: ReaderViewModel by viewModels {
        ReaderViewModelFactory(
            appContainer = appContainer,
            isIncognitoProcess = isIncognitoProcess,
        )
    }

    private val iconPngDecoder: IconPngDecoder by lazy(LazyThreadSafetyMode.NONE) {
        IconPngDecoder(
            context = appContainer.appContext,
            imageLoader = appContainer.imageLoader,
        )
    }

    private val liteAppSettingsViewModel: LiteAppSettingsViewModel by viewModels {
        LiteAppSettingsViewModelFactory(
            appContainer = appContainer,
            isIncognitoProcess = isIncognitoProcess,
            fetchFaviconPngFn = { url -> iconPngDecoder.fetchRemoteIconPng(url) },
        )
    }

    private lateinit var drawerLayout: DrawerLayout
    private lateinit var navHostComposeView: ComposeView
    private lateinit var quickSettingsComposeView: ComposeView
    private lateinit var leftNavComposeView: ComposeView
    private lateinit var dialogHostComposeView: ComposeView

    private lateinit var webContainerView: View
    private lateinit var swipeRefreshLayout: SwipeRefreshLayout
    private lateinit var mainCoreWebView: CoreWebView
    private lateinit var popupContainer: View
    private lateinit var popupInfobar: View
    private lateinit var popupCoreWebView: CoreWebView
    private lateinit var fullScreenContainer: FrameLayout
    private lateinit var searchToolbarComposeView: ComposeView
    private lateinit var progressComposeView: ComposeView

    private var mainWebViewInitialized: Boolean = false
    private var initializedPrimaryHost: String? = null
    private var popupInitialized: Boolean = false
    private var activeCustomView: View? = null
    private var activeCustomViewCallback: WebChromeClient.CustomViewCallback? = null
    private var activeCustomViewTarget: WebViewTarget? = null
    private var lastRouteWasWeb: Boolean = true
    private var lastImmersiveFullscreen: Boolean? = null

    private var pendingRuntimePermissionCallback: ((Boolean) -> Unit)? = null
    private var pendingFileChooserTarget: WebViewTarget? = null
    private var iconDecodeJob: Job? = null
    private val navCommands = Channel<NavCommand>(Channel.UNLIMITED)

    private val requestPermissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val callback = pendingRuntimePermissionCallback
            pendingRuntimePermissionCallback = null
            val allGranted = results.isNotEmpty() && results.values.all { it }
            callback?.invoke(allGranted)
        }

    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val target = pendingFileChooserTarget ?: return@registerForActivityResult
            pendingFileChooserTarget = null
            coreWebViewFor(target).onFileChooserActivityResult(result.resultCode, result.data)
        }

    private val pickIconImageLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null) return@registerForActivityResult
            if (isIncognitoProcess) {
                liteAppSettingsViewModel.onIconPickFailed()
                return@registerForActivityResult
            }
            iconDecodeJob?.cancel()
            iconDecodeJob = lifecycleScope.launch {
                val pngBytes = iconPngDecoder.decodeToBoundedPng(uri).getOrNull()
                if (pngBytes != null) {
                    liteAppSettingsViewModel.onIconPngBytesPicked(pngBytes)
                } else {
                    liteAppSettingsViewModel.onIconPickFailed()
                }
            }
        }

    private val runtimePermissionRequester = object : RuntimePermissionRequester {
        override fun requestRuntimePermissions(
            permissions: List<String>,
            onResult: (granted: Boolean) -> Unit,
        ) {
            if (permissions.isEmpty()) {
                onResult(true)
                return
            }
            val alreadyGranted = permissions.all { permission ->
                ContextCompat.checkSelfPermission(this@BrowserActivity, permission) == PackageManager.PERMISSION_GRANTED
            }
            if (alreadyGranted) {
                onResult(true)
                return
            }
            pendingRuntimePermissionCallback?.invoke(false)
            pendingRuntimePermissionCallback = onResult
            try {
                requestPermissionsLauncher.launch(permissions.toTypedArray())
            } catch (_: Throwable) {
                pendingRuntimePermissionCallback = null
                onResult(false)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        if (ProcessGuard.isCurrentProcessPhoenix()) {
            finish()
            return
        }

        enableEdgeToEdge()
        val container = (application as? LiteBoxApplication)?.appContainer ?: run {
            finish()
            return
        }
        appContainer = container

        setContentView(R.layout.activity_browser)
        bindActivityViews()
        configureComposeViewStrategies()

        sharedWebViewDependencies = appContainer.webViewDependenciesFactory.create(
            incognito = isIncognitoProcess,
            runtimePermissionRequester = runtimePermissionRequester,
        )

        wireWebContainerInteractions()
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    handleBrowserBack()
                }
            },
        )

        bindComposeViews()
        collectViewModelUpdates()
        browserViewModel.initialize(BrowserLaunchParamsParser.parse(intent))
    }

    override fun onStart() {
        super.onStart()
        if (!::appContainer.isInitialized) return
        browserViewModel.onHostStart()
        val state = browserViewModel.state.value
        val key = state.liteAppKey
        if (state.currentRoute.isSettingsRoute && state.canPersistSettings && !key.isNullOrBlank()) {
            liteAppSettingsViewModel.refreshOnHostStart(
                liteAppKey = key,
                discoveredPageMetadata = state.discoveredPageMetadata,
                activePageUrl = state.main.url.takeIf { it.isNotBlank() },
            )
        }
    }

    override fun onResume() {
        super.onResume()
        if (!::appContainer.isInitialized) return
        if (browserViewModel.state.value.currentRoute is BrowserRoute.Web) {
            forEachInitializedWebView { it.onHostResume() }
        }
        lifecycleScope.launch {
            try {
                appContainer.webViewDependenciesFactory.refreshTrackingEnabled()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Non-fatal refresh failure preserves cached tracking/search values.
            }
        }
    }

    override fun onPause() {
        if (::appContainer.isInitialized) {
            if (popupInitialized) popupCoreWebView.onHostPause()
            if (mainWebViewInitialized) mainCoreWebView.onHostPause()
        }
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!::appContainer.isInitialized) return
        browserViewModel.onNewLaunchParams(BrowserLaunchParamsParser.parse(intent))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::appContainer.isInitialized) return
        val currentState = browserViewModel.state.value
        if (!currentState.isInitialized) return
        val effectiveSettings = currentState.settings.copy(dayNightMode = currentState.effectiveDayNightMode)
        forEachInitializedWebView { it.applySettings(effectiveSettings, reload = false) }
    }

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && ::appContainer.isInitialized) {
            openStartDrawerIfAllowed()
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    override fun onDestroy() {
        pendingRuntimePermissionCallback?.invoke(false)
        pendingRuntimePermissionCallback = null
        pendingFileChooserTarget = null
        iconDecodeJob?.cancel()
        iconDecodeJob = null
        navCommands.close()
        if (::appContainer.isInitialized) {
            browserViewModel.clearPendingHandlers()
            exitHtml5FullScreenUi(notifyWebKitCallback = true)
            closePopupWindowUi()
            if (mainWebViewInitialized) {
                mainWebViewInitialized = false
                mainCoreWebView.destroyWebView()
            }
        }
        super.onDestroy()
    }

    private fun bindActivityViews() {
        drawerLayout = findViewById(R.id.browser_drawer_container)
        navHostComposeView = findViewById(R.id.browser_nav_host_compose_view)
        quickSettingsComposeView = findViewById(R.id.browser_quick_settings_compose_view)
        leftNavComposeView = findViewById(R.id.browser_left_nav_compose_view)
        dialogHostComposeView = findViewById(R.id.compose_dialog_host)

        webContainerView = layoutInflater.inflate(R.layout.screen_browser, null, false)
        swipeRefreshLayout = webContainerView.findViewById(R.id.browser_swipe_refresh)
        mainCoreWebView = webContainerView.findViewById(R.id.browser_main_web_view)
        popupContainer = webContainerView.findViewById(R.id.browser_popup_container)
        popupInfobar = webContainerView.findViewById(R.id.browser_popup_infobar)
        popupCoreWebView = webContainerView.findViewById(R.id.browser_popup_web_view)
        fullScreenContainer = webContainerView.findViewById(R.id.browser_full_screen_view_container)
        searchToolbarComposeView = webContainerView.findViewById(R.id.browser_search_toolbar)
        progressComposeView = webContainerView.findViewById(R.id.browser_progress_compose_view)
    }

    private fun configureComposeViewStrategies() {
        val strategy = ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed
        navHostComposeView.setViewCompositionStrategy(strategy)
        quickSettingsComposeView.setViewCompositionStrategy(strategy)
        leftNavComposeView.setViewCompositionStrategy(strategy)
        dialogHostComposeView.setViewCompositionStrategy(strategy)
        searchToolbarComposeView.setViewCompositionStrategy(strategy)
        progressComposeView.setViewCompositionStrategy(strategy)
    }

    private fun wireWebContainerInteractions() {
        swipeRefreshLayout.setOnChildScrollUpCallback { _, _ ->
            activeWebView().getWebViewScrollY() > 0
        }
        swipeRefreshLayout.setOnRefreshListener {
            swipeRefreshLayout.isRefreshing = false
            browserViewModel.onEvent(BrowserEvent.Reload)
        }
        popupInfobar.setOnClickListener {
            browserViewModel.onEvent(BrowserEvent.ClosePopup)
        }
    }

    private fun bindComposeViews() {
        navHostComposeView.setContent {
            val browserState by browserViewModel.state.collectAsStateWithLifecycle()
            val readerState by readerViewModel.state.collectAsStateWithLifecycle()
            val settingsState by liteAppSettingsViewModel.state.collectAsStateWithLifecycle()
            val navController = rememberNavController()

            val isSettingsRoute = browserState.currentRoute.isSettingsRoute
            var wasInSettings by remember { mutableStateOf(false) }
            var lastBoundLiteAppKey by remember { mutableStateOf<String?>(null) }

            LaunchedEffect(
                isSettingsRoute,
                browserState.canPersistSettings,
                browserState.liteAppKey,
            ) {
                val key = browserState.liteAppKey
                if (!isSettingsRoute || !browserState.canPersistSettings || key.isNullOrBlank()) {
                    wasInSettings = false
                    return@LaunchedEffect
                }
                val enteringSettings = !wasInSettings
                val keyChanged = lastBoundLiteAppKey != key
                if (enteringSettings || keyChanged) {
                    wasInSettings = true
                    lastBoundLiteAppKey = key
                    liteAppSettingsViewModel.bindLiteApp(
                        liteAppKey = key,
                        discoveredPageMetadata = browserState.discoveredPageMetadata,
                        activePageUrl = browserState.main.url.takeIf { it.isNotBlank() },
                        forceReload = true,
                    )
                }
            }

            LaunchedEffect(navController) {
                for (command in navCommands) {
                    when (command) {
                        is NavCommand.NavigateTo -> navController.navigate(command.route) {
                            launchSingleTop = true
                        }
                        NavCommand.PopBackStack -> navController.popBackStack()
                        NavCommand.PopToWebRoute -> navController.popBackStack(BrowserRoute.Web, inclusive = false)
                    }
                }
            }

            LiteBoxTheme(dayNightMode = browserState.effectiveDayNightMode) {
                SyncSystemBarsAndTaskDescription(
                    browserState = browserState,
                    readerState = readerState,
                )
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    BrowserNavContainer(
                        navController = navController,
                        webContainerView = webContainerView,
                        browserState = browserState,
                        readerState = readerState,
                        onBrowserEvent = browserViewModel::onEvent,
                        onReaderBack = ::handleBrowserBack,
                        onOpenInWebView = { url ->
                            browserViewModel.onEvent(BrowserEvent.OpenReaderLinkInWeb(url))
                        },
                        onShareFromReader = { url, title ->
                            launchSystemShare(url = url, title = title)
                        },
                        onLinkFromReader = { url ->
                            browserViewModel.onEvent(BrowserEvent.OpenReaderLinkInWeb(url))
                        },
                        onSelectReaderTheme = readerViewModel::selectTheme,
                        onStepReaderZoom = readerViewModel::stepTextZoom,
                        onOpenFontPicker = readerViewModel::openFontPicker,
                        onDismissFontPicker = readerViewModel::dismissFontPicker,
                        onSelectFont = readerViewModel::selectFont,
                        onDownloadBundledFonts = readerViewModel::downloadBundledFonts,
                        onSettingsBack = ::handleBrowserBack,
                        onRouteChanged = browserViewModel::onRouteChanged,
                        onOpenQuickSettings = ::openEndDrawerIfAllowed,
                        settingsState = settingsState,
                        onSettingsEvent = liteAppSettingsViewModel::onEvent,
                        onCopyHex = { hex ->
                            copyUrlToClipboard(hex)
                            showSettingsToast(SettingsToastKey.HEX_COPIED, hex)
                        },
                    )
                }
            }
        }

        leftNavComposeView.setThemedContent { browserState ->
            BookmarksDrawer(
                state = browserState,
                onEvent = browserViewModel::onEvent,
            )
        }

        quickSettingsComposeView.setThemedContent { browserState ->
            QuickSettingsDrawer(
                state = browserState,
                onEvent = browserViewModel::onEvent,
            )
        }

        dialogHostComposeView.setThemedContent { browserState ->
            BrowserDialogHost(
                dialog = browserState.activeDialog,
                onEvent = browserViewModel::onEvent,
                onBackPressed = ::handleBrowserBack,
            )
        }

        searchToolbarComposeView.setThemedContent { browserState ->
            FindInPageBar(
                state = browserState,
                onEvent = browserViewModel::onEvent,
            )
        }

        progressComposeView.setThemedContent { browserState ->
            val showProgress = !browserState.html5Fullscreen &&
                browserState.displayedIsLoading &&
                browserState.displayedProgress < 100
            BrowserProgressBar(
                progress = browserState.displayedProgress,
                isVisible = showProgress,
            )
        }
    }

    private fun ComposeView.setThemedContent(content: @Composable (BrowserUiState) -> Unit) {
        setContent {
            val browserState by browserViewModel.state.collectAsStateWithLifecycle()
            LiteBoxTheme(dayNightMode = browserState.effectiveDayNightMode) {
                content(browserState)
            }
        }
    }

    @Composable
    private fun SyncSystemBarsAndTaskDescription(
        browserState: BrowserUiState,
        readerState: ReaderUiState,
    ) {
        val backgroundArgb = MaterialTheme.colorScheme.background.toArgb()
        val surfaceArgb = MaterialTheme.colorScheme.surface.toArgb()
        val surfaceContainerHighArgb = MaterialTheme.colorScheme.surfaceContainerHigh.toArgb()
        val toolbarArgb = resolveBrowserToolbarArgb(
            isIncognito = browserState.isIncognito,
            hasSavedLiteApp = browserState.hasSavedLiteApp,
            themeColorHex = browserState.themeColorHex,
            defaultSurfaceArgb = surfaceContainerHighArgb,
        )

        val route = browserState.currentRoute
        val (topBarArgb, bottomBarArgb) = when {
            route is BrowserRoute.Reader -> {
                val tokens = ReaderColorPalette.tokensFor(readerState.colorTheme)
                tokens.backgroundArgb to tokens.controlSurfaceArgb
            }
            route is BrowserRoute.Web -> {
                val showToolbar = !browserState.settings.frameless && !browserState.html5Fullscreen
                val top = if (showToolbar && browserState.toolbarPosition == ToolbarPosition.TOP) {
                    toolbarArgb
                } else {
                    backgroundArgb
                }
                val bottom = if (showToolbar && browserState.toolbarPosition == ToolbarPosition.BOTTOM) {
                    toolbarArgb
                } else {
                    backgroundArgb
                }
                top to bottom
            }
            route.isSettingsRoute -> surfaceArgb to backgroundArgb
            else -> surfaceArgb to backgroundArgb
        }

        LaunchedEffect(topBarArgb, bottomBarArgb) {
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            controller.isAppearanceLightStatusBars = isLightSystemBarInk(topBarArgb)
            controller.isAppearanceLightNavigationBars = isLightSystemBarInk(bottomBarArgb)
        }

        val taskLabel = when {
            browserState.isIncognito && !browserState.hasSavedLiteApp -> stringResource(R.string.incognito)
            else -> browserState.liteAppName.trim()
                .ifEmpty { browserState.displayedTitle.trim() }
                .ifEmpty { stringResource(R.string.app_name) }
        }
        val taskPrimaryColor = resolveTaskPrimaryColor(toolbarArgb)

        LaunchedEffect(
            taskLabel,
            taskPrimaryColor,
            browserState.hasSavedLiteApp,
            browserState.iconFile?.absolutePath,
            browserState.iconVersion,
        ) {
            applyTaskDescription(
                label = taskLabel,
                primaryColor = taskPrimaryColor,
                hasSavedLiteApp = browserState.hasSavedLiteApp,
                iconFile = browserState.iconFile,
            )
        }
    }

    private suspend fun applyTaskDescription(
        label: String,
        primaryColor: Int,
        hasSavedLiteApp: Boolean,
        iconFile: File?,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setTaskDescription(
                ActivityManager.TaskDescription.Builder()
                    .setLabel(label)
                    .setPrimaryColor(primaryColor)
                    .build(),
            )
            return
        }

        val iconBitmap: Bitmap? = withContext(Dispatchers.IO) {
            val decoded = iconFile?.takeIf { it.isFile && it.length() > 0L }?.let { file ->
                runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
            }
            decoded ?: if (hasSavedLiteApp) {
                MonogramBitmapRenderer.renderMonogramBitmap(
                    name = label,
                    backgroundArgb = primaryColor,
                    sizePx = LEGACY_TASK_ICON_PX,
                )
            } else {
                null
            }
        }
        @Suppress("DEPRECATION")
        setTaskDescription(ActivityManager.TaskDescription(label, iconBitmap, primaryColor))
    }

    private fun collectViewModelUpdates() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    browserViewModel.effects.collect { effect ->
                        handleBrowserEffect(effect)
                    }
                }
                launch {
                    liteAppSettingsViewModel.effects.collect { effect ->
                        handleSettingsEffect(effect)
                    }
                }
                launch {
                    browserViewModel.state.collect { state ->
                        syncHostViews(state)
                    }
                }
            }
        }
    }

    private fun syncHostViews(state: BrowserUiState) {
        val isOnWebRoute = state.currentRoute is BrowserRoute.Web
        if (lastRouteWasWeb != isOnWebRoute) {
            lastRouteWasWeb = isOnWebRoute
            if (isOnWebRoute) {
                forEachInitializedWebView { it.onHostResume() }
            } else {
                drawerLayout.closeDrawers()
                forEachInitializedWebView { it.onHostPause() }
            }
        }

        val startEnabled = shouldEnableStartDrawer(
            gesturesEnabled = state.gesturesEnabled,
            hasSavedLiteApp = state.hasSavedLiteApp,
            isOnWebRoute = isOnWebRoute,
        )
        val endEnabled = shouldEnableEndDrawer(
            gesturesEnabled = state.gesturesEnabled,
            isOnWebRoute = isOnWebRoute,
        )
        drawerLayout.setDrawerLockMode(
            if (startEnabled) DrawerLayout.LOCK_MODE_UNLOCKED else DrawerLayout.LOCK_MODE_LOCKED_CLOSED,
            GravityCompat.START,
        )
        drawerLayout.setDrawerLockMode(
            if (endEnabled) DrawerLayout.LOCK_MODE_UNLOCKED else DrawerLayout.LOCK_MODE_LOCKED_CLOSED,
            GravityCompat.END,
        )

        val ptrEnabled = shouldEnablePullToRefresh(
            pullToRefreshSetting = state.settings.pullToRefresh,
            popupVisible = state.popupVisible,
            html5Fullscreen = state.html5Fullscreen,
            isOnWebRoute = isOnWebRoute,
        )
        if (swipeRefreshLayout.isEnabled != ptrEnabled) {
            swipeRefreshLayout.isEnabled = ptrEnabled
        }
        if (!ptrEnabled && swipeRefreshLayout.isRefreshing) {
            swipeRefreshLayout.isRefreshing = false
        }

        val showProgress = !state.html5Fullscreen &&
            state.displayedIsLoading &&
            state.displayedProgress < 100
        progressComposeView.isVisible = showProgress

        val immersive = shouldUseImmersiveFullscreen(
            html5Fullscreen = state.html5Fullscreen,
            settingsFullScreen = state.settings.fullScreen,
        )
        if (lastImmersiveFullscreen != immersive) {
            lastImmersiveFullscreen = immersive
            val controller = WindowInsetsControllerCompat(window, window.decorView)
            if (immersive) {
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    private suspend fun handleBrowserEffect(effect: BrowserEffect) {
        when (effect) {
            is BrowserEffect.LoadWebUrl -> {
                if (effect.target == WebViewTarget.MAIN) {
                    ensureMainWebViewInitialized()
                }
                coreWebViewFor(effect.target).loadInput(effect.url)
            }
            is BrowserEffect.WebGoBack -> coreWebViewFor(effect.target).goBack()
            is BrowserEffect.WebGoForward -> coreWebViewFor(effect.target).goForward()
            is BrowserEffect.WebReload -> coreWebViewFor(effect.target).reload()
            is BrowserEffect.WebStopLoading -> coreWebViewFor(effect.target).stopLoading()
            BrowserEffect.ClosePopupWindow -> closePopupWindowUi()
            is BrowserEffect.ApplyWebSettings -> {
                ensureMainWebViewInitialized()
                forEachInitializedWebView { it.applySettings(effect.settings, reload = effect.reload) }
            }
            is BrowserEffect.UpdateWebPermissions -> {
                forEachInitializedWebView { it.updatePermissions(effect.permissions) }
            }
            is BrowserEffect.UpdateWebUserScripts -> {
                if (!isIncognitoProcess) {
                    forEachInitializedWebView { it.setUserScripts(effect.records) }
                }
            }
            is BrowserEffect.RunMatchingUserScripts -> {
                if (!isIncognitoProcess) {
                    activeWebView().runUserScripts(effect.runAt, effect.url)
                }
            }
            is BrowserEffect.StartFindInPage -> coreWebViewFor(effect.target).findAllAsync(effect.query)
            is BrowserEffect.FindNext -> coreWebViewFor(effect.target).findNext(effect.forward)
            is BrowserEffect.ClearFindMatches -> coreWebViewFor(effect.target).clearMatches()
            is BrowserEffect.RetryFailedNavigation -> coreWebViewFor(effect.target).retryFailedNavigation()
            BrowserEffect.ExitHtml5FullScreen -> exitHtml5FullScreenUi(notifyWebKitCallback = true)
            is BrowserEffect.NavigateTo -> {
                drawerLayout.closeDrawers()
                val route = effect.route
                if (route is BrowserRoute.Reader) {
                    readerViewModel.openArticle(
                        url = route.url,
                        preExtractedArticle = browserViewModel.state.value.readerReadyArticle,
                    )
                }
                navCommands.trySend(NavCommand.NavigateTo(route))
            }
            BrowserEffect.PopNavBackStack -> navCommands.trySend(NavCommand.PopBackStack)
            BrowserEffect.PopToWebRoute -> navCommands.trySend(NavCommand.PopToWebRoute)
            BrowserEffect.CloseDrawers -> drawerLayout.closeDrawers()
            BrowserEffect.OpenStartDrawer -> openStartDrawerIfAllowed()
            is BrowserEffect.CopyToClipboard -> copyUrlToClipboard(effect.url)
            is BrowserEffect.ShareUrl -> launchSystemShare(url = effect.url, title = effect.title)
            is BrowserEffect.OpenExternalBrowser -> {
                val opened = MultiWindowRouter.launchExternalBrowserExcludingSelf(this@BrowserActivity, effect.url)
                if (!opened) {
                    showToast(BrowserToastKey.EXTERNAL_BROWSER_UNAVAILABLE)
                }
            }
            is BrowserEffect.PinShortcut -> pinShortcut(effect.liteApp)
            BrowserEffect.OpenMoreSettings -> {
                startActivity(
                    Intent(this@BrowserActivity, AdminActivity::class.java).apply {
                        action = Intent.ACTION_MAIN
                        putExtra(LaunchIntentExtras.EXTRA_DESTINATION, MORE_SETTINGS_DESTINATION)
                    },
                )
            }
            is BrowserEffect.PrintPage -> {
                coreWebViewFor(effect.target).printCurrentPage(
                    fallbackTitle = getString(R.string.default_print_document_name),
                )
            }
            is BrowserEffect.RelaunchInSandbox -> {
                try {
                    appContainer.createActivityRouter(this@BrowserActivity).routeLaunchRequest(effect.launchRequest)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Best-effort guard so failed sandbox relaunches still exit cleanly.
                }
            }
            BrowserEffect.RestartWindow -> restartCurrentWindow()
            BrowserEffect.FinishTask -> finishOwnTaskOnly()
            is BrowserEffect.TriggerDownload -> {
                coreWebViewFor(effect.target).triggerDownloadUrl(url = effect.url, mimeType = effect.mimeType)
            }
            is BrowserEffect.ShowToastMessageRes -> showToast(effect.key, effect.formatArg)
        }
    }

    private fun ensureMainWebViewInitialized() {
        val currentState = browserViewModel.state.value
        val desiredHost = currentState.primaryHostEtldPlusOne
        if (mainWebViewInitialized && initializedPrimaryHost == desiredHost) {
            return
        }

        mainWebViewInitialized = true
        initializedPrimaryHost = desiredHost

        initializeCoreWebView(
            webView = mainCoreWebView,
            target = WebViewTarget.MAIN,
            tag = MAIN_WEBVIEW_TAG,
            state = currentState,
            supportsPopupWindows = true,
        )
        if (currentState.currentRoute !is BrowserRoute.Web) {
            mainCoreWebView.onHostPause()
        }
    }

    private fun openPopupWindow(isUserGesture: Boolean, resultMsg: Message): Boolean {
        val currentState = browserViewModel.state.value
        if (!isUserGesture || currentState.settings.blockPopups) {
            return false
        }
        if (popupInitialized) {
            closePopupWindowUi()
        }

        initializeCoreWebView(
            webView = popupCoreWebView,
            target = WebViewTarget.POPUP,
            tag = POPUP_WEBVIEW_TAG,
            state = currentState,
            supportsPopupWindows = false,
        )
        if (!isIncognitoProcess && currentState.hasSavedLiteApp) {
            val attachedRecords = currentState.compatibleScripts
                .filter { it.fileName in currentState.attachedScriptFiles }
                .map { it.record }
            popupCoreWebView.setUserScripts(attachedRecords)
        }

        val attached = popupCoreWebView.attachToPopupTransport(resultMsg)
        if (!attached) {
            popupCoreWebView.destroyWebView(clearIncognitoStorage = shouldClearPopupIncognitoStorage())
            return false
        }

        popupInitialized = true
        popupContainer.isVisible = true
        browserViewModel.onCreatePopupWindow()
        return true
    }

    private fun initializeCoreWebView(
        webView: CoreWebView,
        target: WebViewTarget,
        tag: String,
        state: BrowserUiState,
        supportsPopupWindows: Boolean,
    ) {
        webView.setSpecialUrlHandlers(buildSpecialUrlHandlers())
        webView.setFindListener { activeMatchOrdinal, numberOfMatches, isDoneCounting ->
            browserViewModel.onFindResults(
                target = target,
                activeMatchOrdinal = activeMatchOrdinal,
                numberOfMatches = numberOfMatches,
                isDoneCounting = isDoneCounting,
            )
        }
        webView.setOnWebHitTestLongPressListener { hitTarget ->
            browserViewModel.onWebHitTestLongPress(hitTarget)
        }
        webView.initialize(
            deps = sharedWebViewDependencies,
            config = buildCoreWebViewConfig(
                tag = tag,
                state = state,
                supportsPopupWindows = supportsPopupWindows,
            ),
            callbacks = createWebViewCallbacks(target = target, webView = webView),
        )
    }

    private inline fun forEachInitializedWebView(action: (CoreWebView) -> Unit) {
        if (mainWebViewInitialized) action(mainCoreWebView)
        if (popupInitialized) action(popupCoreWebView)
    }

    private fun closePopupWindowUi() {
        if (activeCustomView != null && activeCustomViewTarget != WebViewTarget.MAIN) {
            exitHtml5FullScreenUi(notifyWebKitCallback = false)
        }
        if (pendingFileChooserTarget == WebViewTarget.POPUP) {
            pendingFileChooserTarget = null
        }
        popupContainer.isVisible = false
        if (popupInitialized) {
            popupInitialized = false
            // Never clear Incognito storage when closing popup while mainCoreWebView remains alive.
            popupCoreWebView.destroyWebView(clearIncognitoStorage = shouldClearPopupIncognitoStorage())
        }
    }

    private fun buildCoreWebViewConfig(
        tag: String,
        state: BrowserUiState,
        supportsPopupWindows: Boolean,
    ): CoreWebViewConfig = CoreWebViewConfig(
        tag = tag,
        incognito = isIncognitoProcess,
        primaryHostEtldPlusOne = state.primaryHostEtldPlusOne,
        supportsPopupWindows = supportsPopupWindows,
        initialSettings = state.settings.copy(dayNightMode = state.effectiveDayNightMode),
        initialPermissions = state.permissions,
        shouldFetchFaviconsAggressively = !isIncognitoProcess && state.hasSavedLiteApp,
        isDebugBuild = BuildConfig.DEBUG,
    )

    private fun buildSpecialUrlHandlers(): List<SpecialUrlHandler> = listOf(
        SpecialUrlHandler(
            id = USERSCRIPT_HANDLER_ID,
            matches = ::isUserScriptUrl,
            onHandle = { url ->
                if (isIncognitoProcess) {
                    showToast(BrowserToastKey.USERSCRIPT_INCOGNITO_DISABLED)
                } else {
                    browserViewModel.onSpecialUserScriptUrl(url)
                }
            },
        ),
    )

    private fun createWebViewCallbacks(
        target: WebViewTarget,
        webView: CoreWebView,
    ): WebViewHostCallbacks = object : WebViewHostCallbacks {
        override fun onPageStarted(url: String) {
            browserViewModel.onPageStarted(
                target = target,
                url = url,
                canGoBack = webView.canGoBack(),
                canGoForward = webView.canGoForward(),
            )
        }

        override fun onPageCommitVisible(url: String) {
            browserViewModel.onPageCommitVisible(
                target = target,
                url = url,
                canGoBack = webView.canGoBack(),
                canGoForward = webView.canGoForward(),
            )
        }

        override fun onPageFinished(url: String, title: String?) {
            browserViewModel.onPageFinished(
                target = target,
                url = url,
                title = title,
                canGoBack = webView.canGoBack(),
                canGoForward = webView.canGoForward(),
            )
        }

        override fun onVisitedHistoryUpdated(url: String, title: String?) {
            browserViewModel.onVisitedHistoryUpdated(
                target = target,
                url = url,
                title = title,
                canGoBack = webView.canGoBack(),
                canGoForward = webView.canGoForward(),
            )
        }

        override fun onProgressChanged(progress: Int) {
            browserViewModel.onProgressChanged(target, progress)
        }

        override fun onTitleChanged(title: String?) {
            browserViewModel.onTitleChanged(target, title)
        }

        override fun onResourceBlocked(url: String) {
            browserViewModel.onResourceBlocked(target, url)
        }

        override fun onPageBlocked(url: String, reason: PageBlockReason) {
            browserViewModel.onPageBlocked(target, url, reason)
        }

        override fun onNavigationError(error: WebNavigationError) {
            browserViewModel.onNavigationError(target, error)
        }

        override fun onRenderProcessGone(
            didCrash: Boolean,
            failingUrl: String?,
            reloadAction: () -> Unit,
        ) {
            browserViewModel.onRenderProcessGone(target, didCrash, failingUrl, reloadAction)
        }

        override fun onSslError(
            info: SslCertificateInfo,
            respond: (SslErrorAction) -> Unit,
        ) {
            browserViewModel.onSslError(target, info, respond)
        }

        override fun onHttpAuthRequest(
            challenge: HttpAuthChallenge,
            proceed: (user: String, pass: String) -> Unit,
            cancel: () -> Unit,
        ) {
            browserViewModel.onHttpAuthRequest(target, challenge, proceed, cancel)
        }

        override fun onRequestPermission(
            category: PermissionCategory,
            resources: Array<String>,
            onDecision: (granted: Boolean) -> Unit,
        ) {
            browserViewModel.onRequestPermission(target, category, resources, onDecision)
        }

        override fun onPermissionDenied(category: PermissionCategory) {
            browserViewModel.onPermissionDenied(target, category)
        }

        override fun onRequestStartActivityForResult(intent: Intent) {
            launchFileChooserForTarget(target, intent)
        }

        override fun onOpenExternalHttpUrl(url: String): Boolean {
            val opened = MultiWindowRouter.launchExternalBrowserExcludingSelf(this@BrowserActivity, url)
            if (!opened) {
                showToast(BrowserToastKey.EXTERNAL_BROWSER_UNAVAILABLE)
            }
            return true
        }

        override fun onCreatePopupWindow(isUserGesture: Boolean, resultMsg: Message): Boolean =
            if (target == WebViewTarget.MAIN) {
                openPopupWindow(isUserGesture, resultMsg)
            } else {
                false
            }

        override fun onClosePopupWindow() {
            if (target == WebViewTarget.POPUP) {
                browserViewModel.onClosePopupWindow()
            }
        }

        override fun onShowFullScreen(
            view: View,
            callback: WebChromeClient.CustomViewCallback,
        ) {
            showHtml5FullScreenUi(target, view, callback)
        }

        override fun onHideFullScreen() {
            if (activeCustomViewTarget == null || activeCustomViewTarget == target) {
                exitHtml5FullScreenUi(notifyWebKitCallback = false)
            }
            browserViewModel.onHideFullScreen(target)
        }

        override fun onDownloadRequested(
            request: DownloadRequest,
            confirmHttpDownload: (filename: String, mimeType: String) -> Unit,
        ) {
            browserViewModel.onDownloadRequested(target, request, confirmHttpDownload)
        }

        override fun onDownloadCompleted(event: DownloadCompletionEvent) {
            browserViewModel.onDownloadCompleted(target, event)
        }

        override fun onPageMetadataExtracted(event: WebViewPageMetadataEvent) {
            browserViewModel.onPageMetadataExtracted(target, event)
        }
    }

    private fun launchFileChooserForTarget(target: WebViewTarget, intent: Intent) {
        val previousTarget = pendingFileChooserTarget
        if (previousTarget != null && previousTarget != target) {
            coreWebViewFor(previousTarget).onFileChooserActivityResult(RESULT_CANCELED, null)
        }
        pendingFileChooserTarget = target
        try {
            fileChooserLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            pendingFileChooserTarget = null
            coreWebViewFor(target).onFileChooserActivityResult(RESULT_CANCELED, null)
        } catch (_: RuntimeException) {
            pendingFileChooserTarget = null
            coreWebViewFor(target).onFileChooserActivityResult(RESULT_CANCELED, null)
        }
    }

    private fun showHtml5FullScreenUi(
        target: WebViewTarget,
        view: View,
        callback: WebChromeClient.CustomViewCallback,
    ) {
        if (activeCustomView != null) {
            exitHtml5FullScreenUi(notifyWebKitCallback = true)
        }
        activeCustomView = view
        activeCustomViewCallback = callback
        activeCustomViewTarget = target
        fullScreenContainer.setBackgroundColor(Color.BLACK)
        fullScreenContainer.removeAllViews()
        (view.parent as? ViewGroup)?.removeView(view)
        fullScreenContainer.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        fullScreenContainer.isVisible = true
        browserViewModel.onShowFullScreen(target)
    }

    private fun exitHtml5FullScreenUi(notifyWebKitCallback: Boolean) {
        val view = activeCustomView
        val callback = activeCustomViewCallback
        activeCustomView = null
        activeCustomViewCallback = null
        activeCustomViewTarget = null

        if (view != null) {
            fullScreenContainer.removeView(view)
        }
        fullScreenContainer.removeAllViews()
        fullScreenContainer.isVisible = false

        if (notifyWebKitCallback) {
            runCatching { callback?.onCustomViewHidden() }
        }
    }

    private fun handleBrowserBack() {
        val isDrawerOpen = drawerLayout.isDrawerOpen(GravityCompat.START) ||
            drawerLayout.isDrawerOpen(GravityCompat.END)
        browserViewModel.handleBackPressed(isDrawerOpen = isDrawerOpen)
    }

    private fun openStartDrawerIfAllowed() {
        val state = browserViewModel.state.value
        if (state.hasSavedLiteApp &&
            state.currentRoute is BrowserRoute.Web &&
            state.activeDialog == null &&
            !state.html5Fullscreen
        ) {
            drawerLayout.openDrawer(GravityCompat.START)
        }
    }

    private fun openEndDrawerIfAllowed() {
        val state = browserViewModel.state.value
        if (state.currentRoute is BrowserRoute.Web &&
            state.activeDialog == null &&
            !state.html5Fullscreen
        ) {
            drawerLayout.openDrawer(GravityCompat.END)
        }
    }

    private fun coreWebViewFor(target: WebViewTarget): CoreWebView = when (target) {
        WebViewTarget.MAIN -> mainCoreWebView
        WebViewTarget.POPUP -> popupCoreWebView
    }

    private fun activeWebView(): CoreWebView =
        if (popupInitialized && popupContainer.isVisible) popupCoreWebView else mainCoreWebView

    private fun copyUrlToClipboard(url: String) {
        val clipboard = getSystemService(ClipboardManager::class.java) ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(CLIPBOARD_URL_LABEL, url))
    }

    private fun launchSystemShare(url: String, title: String?) {
        val trimmedUrl = url.trim()
        if (!ExternalIntentSanitizer.isAllowedHttpRedirectFallback(trimmedUrl)) {
            showToast(BrowserToastKey.INVALID_URL)
            return
        }
        val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() && !it.equals(trimmedUrl, ignoreCase = true) }
        val shareText = if (cleanTitle != null) "$cleanTitle\n$trimmedUrl" else trimmedUrl
        MultiWindowRouter.launchExternalSystemShare(this@BrowserActivity, shareText)
    }

    private suspend fun pinShortcut(liteApp: com.litebox.core.model.LiteApp) {
        val result = try {
            appContainer.appShortcutsHelper.requestPinShortcut(this@BrowserActivity, liteApp)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            PinShortcutResult.Failed(t)
        }
        if (result is PinShortcutResult.Unsupported || result is PinShortcutResult.Failed) {
            Toast.makeText(
                this@BrowserActivity,
                ShortcutsR.string.pinned_shortcuts_unsupported,
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun restartCurrentWindow() {
        val baseIntent = intent?.let(::Intent) ?: Intent(this@BrowserActivity, this@BrowserActivity::class.java)
        val restartIntent = baseIntent.apply {
            component = ComponentName(this@BrowserActivity, this@BrowserActivity::class.java)
            putExtra(LaunchIntentExtras.EXTRA_DESTINATION, BrowserDestination.WEB.wireValue)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_NEW_DOCUMENT or
                    Intent.FLAG_ACTIVITY_MULTIPLE_TASK,
            )
        }
        startActivity(restartIntent)
        finishOwnTaskOnly()
    }

    private suspend fun handleSettingsEffect(effect: LiteAppSettingsEffect) {
        when (effect) {
            is LiteAppSettingsEffect.NotifyBrowserChanged -> {
                browserViewModel.refreshFromPersistence(reloadWebView = effect.reloadWebView)
            }
            is LiteAppSettingsEffect.RelaunchInSandbox -> {
                try {
                    appContainer.createActivityRouter(this@BrowserActivity).routeLaunchRequest(effect.request)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Best-effort guard so failed sandbox relaunches still finish cleanly.
                }
                finishOwnTaskOnly()
            }
            LiteAppSettingsEffect.LiteAppDeleted -> {
                finishOwnTaskOnly()
            }
            LiteAppSettingsEffect.LaunchIconPicker -> {
                try {
                    pickIconImageLauncher.launch(ICON_PICKER_MIME_TYPE)
                } catch (_: Throwable) {
                    liteAppSettingsViewModel.onIconPickFailed()
                }
            }
            is LiteAppSettingsEffect.CopyToClipboard -> {
                copyUrlToClipboard(effect.text)
            }
            is LiteAppSettingsEffect.ShowToast -> {
                showSettingsToast(effect.key, effect.arg)
            }
        }
    }

    private fun showToast(key: BrowserToastKey, formatArg: String? = null) {
        val cleanArg = formatArg?.trim()?.takeIf { it.isNotEmpty() }
        val resId = toastStringRes(key = key, hasFormatArg = cleanArg != null)
        displayToast(resId = resId, formatArg = cleanArg?.takeIf { key.supportsFormatArg() })
    }

    private fun showSettingsToast(key: SettingsToastKey, formatArg: String? = null) {
        val cleanArg = formatArg?.trim()?.takeIf { it.isNotEmpty() }
        val resId = settingsToastStringRes(key = key, hasFormatArg = cleanArg != null)
        displayToast(resId = resId, formatArg = cleanArg?.takeIf { key.supportsFormatArg() })
    }

    private fun displayToast(@StringRes resId: Int, formatArg: String?) {
        val message = if (formatArg != null) getString(resId, formatArg) else getString(resId)
        Toast.makeText(this@BrowserActivity, message, Toast.LENGTH_SHORT).show()
    }

    private fun BrowserToastKey.supportsFormatArg(): Boolean = when (this) {
        BrowserToastKey.USERSCRIPT_INSTALLED,
        BrowserToastKey.DOWNLOAD_COMPLETED,
        BrowserToastKey.DOWNLOAD_FAILED,
        -> true
        else -> false
    }

    private fun SettingsToastKey.supportsFormatArg(): Boolean = when (this) {
        SettingsToastKey.TAG_ADDED,
        SettingsToastKey.ENDPOINT_SAVED,
        SettingsToastKey.ENDPOINT_DELETED,
        SettingsToastKey.BLOCKLIST_ADDED,
        SettingsToastKey.BLOCKLIST_DELETED,
        SettingsToastKey.HEX_COPIED,
        -> true
        else -> false
    }

    private sealed interface NavCommand {
        data class NavigateTo(val route: BrowserRoute) : NavCommand
        data object PopBackStack : NavCommand
        data object PopToWebRoute : NavCommand
    }

    private class BrowserViewModelFactory(
        private val appContainer: LiteBoxAppContainer,
        private val isIncognitoProcess: Boolean,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(BrowserViewModel::class.java)) {
                "Unsupported ViewModel class: ${modelClass.name}"
            }
            return BrowserViewModel(
                liteAppRepository = appContainer.liteAppRepository,
                prefsRepository = appContainer.prefsRepository,
                userScriptDiskStore = appContainer.userScriptDiskStore,
                httpFetcher = appContainer.httpFetcher,
                filesDir = appContainer.appContext.filesDir,
                isIncognitoProcess = isIncognitoProcess,
                processSandbox = if (isIncognitoProcess) Sandbox.INCOGNITO else appContainer.processSandbox,
                effectiveTldPlusOneFn = { host ->
                    runCatching { RustCoreBridge.effectiveTldPlusOne(appContainer.appContext, host) }.getOrNull()
                },
            ) as T
        }
    }

    private class ReaderViewModelFactory(
        private val appContainer: LiteBoxAppContainer,
        private val isIncognitoProcess: Boolean,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(ReaderViewModel::class.java)) {
                "Unsupported ViewModel class: ${modelClass.name}"
            }
            return ReaderViewModel(
                prefsRepository = appContainer.prefsRepository,
                httpFetcher = appContainer.httpFetcher,
                filesDir = appContainer.appContext.filesDir,
                isIncognito = isIncognitoProcess,
                onDownloadBundledFonts = {
                    downloadBundledFontsGuarded(isIncognito = isIncognitoProcess) {
                        appContainer.assetDownloadCoordinator.downloadAssets(
                            bundledAssetPath = FONT_BUNDLE_ASSET_PATH,
                        )
                    }
                },
            ) as T
        }
    }

    private class LiteAppSettingsViewModelFactory(
        private val appContainer: LiteBoxAppContainer,
        private val isIncognitoProcess: Boolean,
        private val fetchFaviconPngFn: suspend (String) -> Result<ByteArray>,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(LiteAppSettingsViewModel::class.java)) {
                "Unsupported ViewModel class: ${modelClass.name}"
            }
            return LiteAppSettingsViewModel(
                liteAppRepository = appContainer.liteAppRepository,
                userAgentPresetRepository = appContainer.userAgentPresetRepository,
                blockListRepository = appContainer.blockListRepository,
                prefsRepository = appContainer.prefsRepository,
                httpFetcher = appContainer.httpFetcher,
                endpointTester = EndpointTester(
                    httpFetcher = appContainer.httpFetcher,
                    monitorUserAgentProvider = appContainer::resolveMonitorUserAgent,
                ),
                filesDir = appContainer.appContext.filesDir,
                isIncognitoProcess = isIncognitoProcess,
                chromeMajorVersionProvider = appContainer::resolveChromeMajorVersion,
                resolveUserAgentFn = RustCoreBridge::resolveUserAgent,
                parseHostsTextFn = { rawHostsText ->
                    RustCoreBridge.parseHostsText(appContainer.appContext, rawHostsText)
                },
                seedBundledUserAgentsIfEmptyFn = appContainer::seedBundledUserAgentsIfEmpty,
                seedBundledBlockListsIfEmptyFn = appContainer::seedBundledBlockListsIfEmpty,
                ensureContentBlockerHydratedFn = { appContainer.contentBlockerHydrator.ensureHydrated() },
                reloadContentBlockerEngineFn = { appContainer.contentBlockerHydrator.reloadFromDatabase() },
                blockedHostCountFn = {
                    withContext(Dispatchers.IO) {
                        RustCoreBridge.blockedHostCount(appContainer.appContext).toLong()
                    }
                },
                syncContentBlockersFn = {
                    syncOutcomeToResult(appContainer.contentBlockerSyncCoordinator.sync(force = true))
                },
                fetchFaviconPngFn = fetchFaviconPngFn,
                downloadBundledFontsFn = {
                    downloadBundledFontsGuarded(isIncognito = isIncognitoProcess) {
                        appContainer.assetDownloadCoordinator.downloadAssets(
                            bundledAssetPath = FONT_BUNDLE_ASSET_PATH,
                        )
                    }
                },
            ) as T
        }
    }

    internal companion object {
        private const val MAIN_WEBVIEW_TAG: String = "browser_main"
        private const val POPUP_WEBVIEW_TAG: String = "browser_popup"
        private const val USERSCRIPT_HANDLER_ID: String = "userscript"
        private const val CLIPBOARD_URL_LABEL: String = "URL"
        private const val ICON_PICKER_MIME_TYPE: String = "image/*"
        private const val FONT_BUNDLE_ASSET_PATH: String = "fonts/v1/index.json"
        private const val INCOGNITO_TOOLBAR_ARGB: Int = 0xFF202124.toInt()
        private const val PURE_BLACK_INK_ARGB: Int = 0xFF000000.toInt()
        private const val OPAQUE_ALPHA_MASK: Int = 0xFF000000.toInt()
        private const val LEGACY_TASK_ICON_PX: Int = 128

        /** Intent extra destination wire value sent when opening global Admin settings from the browser drawer. */
        internal val MORE_SETTINGS_DESTINATION: String = AdminDestination.MAIN_SETTINGS.wireValue

        /** Unlocks the Start (Bookmarks) drawer only when gestures, a saved Lite-App, and Web route are active. */
        internal fun shouldEnableStartDrawer(
            gesturesEnabled: Boolean,
            hasSavedLiteApp: Boolean,
            isOnWebRoute: Boolean,
        ): Boolean = gesturesEnabled && hasSavedLiteApp && isOnWebRoute

        /** Unlocks the End (Quick Settings) drawer only when gestures and Web route are active. */
        internal fun shouldEnableEndDrawer(
            gesturesEnabled: Boolean,
            isOnWebRoute: Boolean,
        ): Boolean = gesturesEnabled && isOnWebRoute

        /** Enables Pull-to-Refresh only on the Web route with setting enabled and no popup/fullscreen overlay. */
        internal fun shouldEnablePullToRefresh(
            pullToRefreshSetting: Boolean,
            popupVisible: Boolean,
            html5Fullscreen: Boolean,
            isOnWebRoute: Boolean,
        ): Boolean = pullToRefreshSetting && !popupVisible && !html5Fullscreen && isOnWebRoute

        /** Returns `true` when system bars should hide in immersive mode for video or Lite-App full-screen. */
        internal fun shouldUseImmersiveFullscreen(
            html5Fullscreen: Boolean,
            settingsFullScreen: Boolean,
        ): Boolean = html5Fullscreen || settingsFullScreen

        /** Never wipes shared Incognito WebView storage when closing only the secondary popup window. */
        internal fun shouldClearPopupIncognitoStorage(): Boolean = false

        /** Returns `true` when dark `#000000` system-bar icons provide higher WCAG contrast over [toolbarArgb]. */
        internal fun isLightSystemBarInk(toolbarArgb: Int): Boolean =
            ColorContrast.pickHigherContrastForeground(
                backgroundArgb = toolbarArgb,
                darkCandidateArgb = PURE_BLACK_INK_ARGB,
            ) == PURE_BLACK_INK_ARGB

        /** Resolves the effective toolbar container ARGB color matching `BrowserToolbar`. */
        internal fun resolveBrowserToolbarArgb(
            isIncognito: Boolean,
            hasSavedLiteApp: Boolean,
            themeColorHex: String?,
            defaultSurfaceArgb: Int,
        ): Int = when {
            isIncognito -> INCOGNITO_TOOLBAR_ARGB
            hasSavedLiteApp || !themeColorHex.isNullOrBlank() ->
                SandboxPalette.parseThemeColorOrDefault(themeColorHex)
            else -> defaultSurfaceArgb
        }

        /** Resolves the opaque `ActivityManager.TaskDescription` primary color from [toolbarArgb]. */
        internal fun resolveTaskPrimaryColor(toolbarArgb: Int): Int =
            toolbarArgb or OPAQUE_ALPHA_MASK

        /** Maps a resource-free [BrowserToastKey] to its localized `:feature:browser` string resource. */
        @StringRes
        internal fun toastStringRes(key: BrowserToastKey, hasFormatArg: Boolean = false): Int = when (key) {
            BrowserToastKey.URL_COPIED -> BrowserR.string.toast_url_copied
            BrowserToastKey.BOOKMARK_ADDED -> BrowserR.string.toast_bookmark_added
            BrowserToastKey.BOOKMARK_ALREADY_EXISTS -> BrowserR.string.toast_bookmark_already_exists
            BrowserToastKey.BOOKMARK_INVALID -> BrowserR.string.toast_bookmark_invalid
            BrowserToastKey.BOOKMARK_INCOGNITO_DISABLED -> BrowserR.string.toast_bookmark_incognito_disabled
            BrowserToastKey.USERSCRIPT_INCOGNITO_DISABLED -> BrowserR.string.toast_userscript_incognito_disabled
            BrowserToastKey.USERSCRIPT_INSTALLED -> if (hasFormatArg) {
                BrowserR.string.toast_userscript_installed
            } else {
                BrowserR.string.toast_userscript_installed_generic
            }
            BrowserToastKey.USERSCRIPT_INSTALL_FAILED -> BrowserR.string.toast_userscript_install_failed
            BrowserToastKey.USERSCRIPT_INVALID_URL -> BrowserR.string.toast_userscript_invalid_url
            BrowserToastKey.PERMISSION_DENIED_LOCATION -> BrowserR.string.toast_permission_denied_location
            BrowserToastKey.PERMISSION_DENIED_FILES -> BrowserR.string.toast_permission_denied_files
            BrowserToastKey.PERMISSION_DENIED_AUDIO_VIDEO -> BrowserR.string.toast_permission_denied_audio_video
            BrowserToastKey.DOWNLOAD_COMPLETED -> if (hasFormatArg) {
                BrowserR.string.toast_download_completed
            } else {
                BrowserR.string.toast_download_completed_generic
            }
            BrowserToastKey.DOWNLOAD_FAILED -> if (hasFormatArg) {
                BrowserR.string.toast_download_failed
            } else {
                BrowserR.string.toast_download_failed_generic
            }
            BrowserToastKey.EXTERNAL_BROWSER_UNAVAILABLE -> BrowserR.string.toast_external_browser_unavailable
            BrowserToastKey.INVALID_URL -> BrowserR.string.toast_invalid_url
            BrowserToastKey.SEARCH_INVALID -> BrowserR.string.toast_search_invalid
        }

        /** Maps a resource-free [SettingsToastKey] to its localized `:feature:browser` string resource. */
        @StringRes
        internal fun settingsToastStringRes(key: SettingsToastKey, hasFormatArg: Boolean = false): Int = when (key) {
            SettingsToastKey.IDENTITY_SAVED -> BrowserR.string.settings_toast_identity_saved
            SettingsToastKey.ICON_UPDATED -> BrowserR.string.settings_toast_icon_updated
            SettingsToastKey.ICON_RESET -> BrowserR.string.settings_toast_icon_reset
            SettingsToastKey.ICON_PICK_FAILED -> BrowserR.string.settings_toast_icon_pick_failed
            SettingsToastKey.USER_AGENT_PRESET_SAVED -> BrowserR.string.settings_toast_ua_preset_saved
            SettingsToastKey.USER_AGENT_PRESET_DELETED -> BrowserR.string.settings_toast_ua_preset_deleted
            SettingsToastKey.TAG_ADDED -> if (hasFormatArg) {
                BrowserR.string.settings_toast_tag_added_named
            } else {
                BrowserR.string.settings_toast_tag_added
            }
            SettingsToastKey.ENDPOINT_SAVED -> if (hasFormatArg) {
                BrowserR.string.settings_toast_endpoint_saved_named
            } else {
                BrowserR.string.settings_toast_endpoint_saved
            }
            SettingsToastKey.ENDPOINT_DELETED -> if (hasFormatArg) {
                BrowserR.string.settings_toast_endpoint_deleted_named
            } else {
                BrowserR.string.settings_toast_endpoint_deleted
            }
            SettingsToastKey.BLOCKLIST_ADDED -> if (hasFormatArg) {
                BrowserR.string.settings_toast_blocklist_added_named
            } else {
                BrowserR.string.settings_toast_blocklist_added
            }
            SettingsToastKey.BLOCKLIST_DELETED -> if (hasFormatArg) {
                BrowserR.string.settings_toast_blocklist_deleted_named
            } else {
                BrowserR.string.settings_toast_blocklist_deleted
            }
            SettingsToastKey.BLOCKLIST_REFRESHED -> BrowserR.string.settings_toast_blocklist_refreshed
            SettingsToastKey.HEX_COPIED -> if (hasFormatArg) {
                BrowserR.string.settings_toast_hex_copied_value
            } else {
                BrowserR.string.settings_toast_hex_copied
            }
            SettingsToastKey.INCOGNITO_LOCKED -> BrowserR.string.settings_toast_incognito_locked
            SettingsToastKey.INVALID_INPUT -> BrowserR.string.settings_toast_invalid_input
        }

        /** Blocks bundled font downloads strictly inside `:incognito` and adapts [SyncOutcome] to `Result`. */
        internal suspend fun downloadBundledFontsGuarded(
            isIncognito: Boolean,
            downloadAssetsFn: suspend () -> SyncOutcome,
        ): Result<Unit> {
            if (isIncognito) {
                return Result.failure(IllegalStateException("Font downloads are disabled in Incognito mode."))
            }
            return syncOutcomeToResult(downloadAssetsFn())
        }

        /** Converts a coordinator [SyncOutcome] into `Result<Unit>` for ViewModel callbacks. */
        internal fun syncOutcomeToResult(outcome: SyncOutcome): Result<Unit> = when (outcome) {
            SyncOutcome.Success, SyncOutcome.SkippedFresh -> Result.success(Unit)
            is SyncOutcome.Retry -> Result.failure(IOException(outcome.reason))
            is SyncOutcome.Failure -> Result.failure(IllegalStateException(outcome.reason))
        }

        /** Returns `true` only for HTTP(S) URLs whose path ends with `.user.js` (case-insensitive). */
        internal fun isUserScriptUrl(url: String): Boolean {
            val parsed = url.trim().toHttpUrlOrNull() ?: return false
            return parsed.encodedPath.endsWith(UserScriptDiskStore.SCRIPT_SUFFIX, ignoreCase = true)
        }
    }
}
