package com.litebox.core.webview

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.print.PrintAttributes
import android.print.PrintManager
import android.util.AttributeSet
import android.view.View
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.webkit.WebViewClientCompat
import com.litebox.core.model.CoreWebViewSettings
import com.litebox.core.model.Permissions
import com.litebox.core.rustbridge.RustCoreBridge
import com.litebox.core.webview.bridge.AndroidBlobMediaStoreWriter
import com.litebox.core.webview.bridge.BlobDownloaderBridge
import com.litebox.core.webview.bridge.PageSourceBridge
import com.litebox.core.webview.bridge.PrintingBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import uniffi.litebox_core.ContentBlockerEngine
import uniffi.litebox_core.UserScriptRecord
import uniffi.litebox_core.UserScriptRunAt

/** Headless `FrameLayout` browser container wrapping [TrackedWebView], JS bridges, clients, and overlay slot. */
class CoreWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {
    internal var selectMatchingScriptsFn: (
        List<UserScriptRecord>,
        String,
        UserScriptRunAt,
    ) -> List<UserScriptRecord> = RustCoreBridge::selectMatchingScripts

    internal var normalizeUrlFn: (
        String,
        String,
        ContentBlockerEngine?,
    ) -> String? = RustCoreBridge::normalizeUrlOrSearch

    internal var currentBlockerFn: () -> ContentBlockerEngine? = RustCoreBridge::currentBlockerOrNull

    internal var sanitizeFilenameFn: (String) -> String = RustCoreBridge::sanitizeFilename

    private var trackedWebView: TrackedWebView? = null
    private var overlayView: View? = null
    private var webViewClient: CoreWebViewClient? = null
    private var webChromeClient: CoreWebChromeClient? = null
    private var downloadManager: WebDownloadManager? = null
    private var pageSourceProcessor: PageSourceProcessor? = null
    private var scope: CoroutineScope? = null

    private var dependencies: WebViewDependencies? = null
    private var config: CoreWebViewConfig? = null
    private var callbacks: WebViewHostCallbacks = object : WebViewHostCallbacks {}

    private var currentSettings: CoreWebViewSettings = CoreWebViewSettings()
    private var currentPermissions: Permissions = Permissions()
    private var extraHeaders: Map<String, String> = emptyMap()
    private var specialUrlHandlers: List<SpecialUrlHandler> = emptyList()
    private var activeUserScripts: LinkedHashSet<UserScriptRecord> = linkedSetOf()
    private var currentFavicon: Bitmap? = null
    private var findListener: WebView.FindListener? = null
    private var hitTestLongPressListener: ((WebHitTestTarget) -> Unit)? = null

    /** Initializes the underlying [TrackedWebView], bridges, clients, settings, and async OAuth warmup. */
    fun initialize(
        deps: WebViewDependencies,
        config: CoreWebViewConfig,
        callbacks: WebViewHostCallbacks = object : WebViewHostCallbacks {},
    ) {
        if (trackedWebView != null) {
            destroyInternal(runIncognitoCleanup = false)
        }

        this.dependencies = deps
        this.config = config
        this.callbacks = callbacks
        this.currentSettings = config.initialSettings
        this.currentPermissions = config.initialPermissions
        this.tag = config.tag

        val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        this.scope = engineScope

        engineScope.launch(Dispatchers.IO) {
            warmUpOAuthAllowlist(deps.oAuthAllowlist)
        }

        val webView = TrackedWebView(context).apply {
            tag = config.tag
        }
        this.trackedWebView = webView
        addView(webView, 0, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        WebSettingsConfigurator.applyDefaultSettings(
            webView = webView,
            chromeMajorVersion = deps.chromeMajorVersionProvider(),
            incognito = config.incognito,
            isDebugBuild = config.isDebugBuild,
        )

        val processor = PageSourceProcessor(metadataFetcher = deps.pageMetadataFetcher)
        this.pageSourceProcessor = processor

        val mediaStoreWriter = AndroidBlobMediaStoreWriter(context)
        val blobBridge = BlobDownloaderBridge(
            scope = engineScope,
            mediaStoreWriter = mediaStoreWriter,
            sanitizeFilename = sanitizeFilenameFn,
            onBlobSaved = { filename, mimeType, contentUriString ->
                val uri = Uri.parse(contentUriString)
                val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mimeType)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                deps.notificationHelper.notifyBlobSaved(filename, mimeType, uri, viewIntent)
            },
            onCompleted = { event -> callbacks.onDownloadCompleted(event) },
        )
        val printingBridge = PrintingBridge(onPrintRequested = { printCurrentPage() })
        val pageSrcBridge = PageSourceBridge(
            onSourceReceived = { url, src ->
                val activeScope = scope ?: return@PageSourceBridge
                processor.processAsync(
                    scope = activeScope,
                    url = url,
                    html = src,
                    shouldFetchFaviconsAggressively = config.shouldFetchFaviconsAggressively,
                ) { event ->
                    callbacks.onPageMetadataExtracted(event)
                }
            },
        )

        webView.addJavascriptInterface(blobBridge, BRIDGE_BLOB_DOWNLOADER)
        webView.addJavascriptInterface(printingBridge, BRIDGE_PRINTING)
        webView.addJavascriptInterface(pageSrcBridge, BRIDGE_PAGE_SOURCE)

        val navEngine = NavigationDecisionEngine(
            contentBlocker = deps.contentBlocker,
            trackingCleaner = deps.trackingCleaner,
            oAuthAllowlist = deps.oAuthAllowlist,
        )
        val client = CoreWebViewClient(
            scope = engineScope,
            dependencies = deps,
            navigationEngine = navEngine,
            callbacks = callbacks,
            incognito = config.incognito,
            primaryHostEtldPlusOne = config.primaryHostEtldPlusOne,
            settingsProvider = { currentSettings },
            extraHeadersProvider = { extraHeaders },
            onRunUserScripts = { runAt, pageUrl -> runUserScripts(runAt, pageUrl) },
            onResetPageState = { currentFavicon = null },
            onClearErrorOverlay = { setOverlayView(null) },
            onLoadUrlInput = { target -> loadInput(target) },
            onRendererProcessGone = { didCrash, failingUrl ->
                handleRenderProcessGone(didCrash, failingUrl)
            },
        ).also {
            it.setSpecialUrlHandlers(specialUrlHandlers)
        }
        this.webViewClient = client

        val chromeClient = CoreWebChromeClient(
            context = context,
            permissionsProvider = { currentPermissions },
            shouldSuppressJsAlertsProvider = { config.shouldSuppressJsAlerts },
            runtimePermissionRequester = deps.runtimePermissionRequester,
            callbacks = callbacks,
            currentFaviconProvider = { currentFavicon },
            onFaviconAccepted = { bitmap -> currentFavicon = bitmap },
        )
        this.webChromeClient = chromeClient

        val dm = WebDownloadManager(
            context = context,
            scope = engineScope,
            webViewProvider = { trackedWebView },
            dependencies = deps,
            callbacks = callbacks,
            mediaStoreWriter = mediaStoreWriter,
            sanitizeFilename = sanitizeFilenameFn,
        )
        this.downloadManager = dm

        webView.webViewClient = client
        webView.webChromeClient = chromeClient
        webView.setDownloadListener(dm)
        webView.setFindListener(findListener)
        applyHitTestLongPressListener(webView)

        applySettings(config.initialSettings, reload = false)
        overlayView?.let { activeOverlay ->
            if (activeOverlay.parent !== this) {
                addView(activeOverlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            } else {
                activeOverlay.bringToFront()
            }
        }
    }

    /** Applies [settings] to the active WebView and optionally reloads the active page. */
    fun applySettings(settings: CoreWebViewSettings, reload: Boolean = true) {
        currentSettings = settings
        val webView = trackedWebView ?: return
        val cfg = config ?: return
        val deps = dependencies ?: return

        extraHeaders = WebSettingsConfigurator.applyDynamicSettings(
            webView = webView,
            settings = settings,
            chromeMajorVersion = deps.chromeMajorVersionProvider(),
            isSystemNightMode = WebSettingsConfigurator.isSystemDarkMode(context),
            hasPopupSupport = cfg.supportsPopupWindows,
        )
        callbacks.onSettingsApplied(settings)
        if (reload && !webView.url.isNullOrBlank()) {
            webView.reload()
        }
    }

    /** Updates site-level [permissions] evaluated by [CoreWebChromeClient]. */
    fun updatePermissions(permissions: Permissions) {
        currentPermissions = permissions
    }

    /** Replaces main-frame [handlers] checked prior to navigation routing. */
    fun setSpecialUrlHandlers(handlers: List<SpecialUrlHandler>) {
        specialUrlHandlers = handlers.toList()
        webViewClient?.setSpecialUrlHandlers(specialUrlHandlers)
    }

    /** Replaces the active set of UserScripts eligible for lifecycle injection. */
    fun setUserScripts(scripts: Collection<UserScriptRecord>) {
        activeUserScripts = LinkedHashSet(scripts)
    }

    /** Selects and injects all compatible UserScripts matching [runAt] for the active or [pageUrl] page. */
    fun runUserScripts(runAt: UserScriptRunAt, pageUrl: String? = trackedWebView?.url) {
        val url = pageUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (activeUserScripts.isEmpty()) return
        val matching = runCatching {
            selectMatchingScriptsFn(activeUserScripts.toList(), url, runAt)
        }.getOrDefault(emptyList())
        for (script in matching) {
            executeUserScript(script)
        }
    }

    /** Executes [script] immediately inside the active WebView when compatible and non-blank. */
    fun executeUserScript(script: UserScriptRecord) {
        if (!script.isCompatible) return
        val body = script.script
        if (body.isBlank()) return
        trackedWebView?.evaluateJavascript(JsInjectionScripts.wrapIife(body), null)
    }

    /** Loads raw HTML starting with `<` or normalizes URL/search [input] with current headers. */
    fun loadInput(input: String) {
        val webView = trackedWebView ?: return
        val deps = dependencies ?: return
        webChromeClient?.cancelPendingFileChooser()

        when (
            val action = resolveInputLoadAction(
                input = input,
                searchTemplate = deps.searchTemplateProvider(),
                normalizeUrl = normalizeUrlFn,
                currentBlocker = currentBlockerFn,
            )
        ) {
            InputLoadAction.Ignore -> return
            is InputLoadAction.LoadHtml -> webView.loadDataWithBaseURL(null, action.html, "text/html", "UTF-8", null)
            is InputLoadAction.LoadUrl -> webView.loadUrl(action.url, extraHeaders)
        }
    }

    /** Retries the most recent failed navigation by loading `about:blank` and reloading on commit-visible. */
    fun retryFailedNavigation() {
        val webView = trackedWebView ?: return
        val client = webViewClient ?: return
        val failedUrl = client.lastFailedUrl ?: webView.url ?: return
        client.setRetryFailedUrl(failedUrl)
        webView.loadUrl(ABOUT_BLANK)
    }

    /** Forwards file chooser Activity results to [CoreWebChromeClient]. */
    fun onFileChooserActivityResult(resultCode: Int, data: Intent?) {
        webChromeClient?.onActivityResult(resultCode, data)
    }

    /** Attaches or clears an optional host-supplied overlay [view] above the WebView surface. */
    fun setOverlayView(view: View?) {
        val previous = overlayView
        if (previous === view) return
        if (previous != null && previous.parent === this) {
            removeView(previous)
        }
        overlayView = view
        if (view != null) {
            addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
    }

    /** Returns `true` when the active WebView has back navigation history. */
    fun canGoBack(): Boolean = trackedWebView?.canGoBack() == true

    /** Navigates back one step in WebView history. */
    fun goBack() {
        trackedWebView?.goBack()
    }

    /** Returns `true` when the active WebView has forward navigation history. */
    fun canGoForward(): Boolean = trackedWebView?.canGoForward() == true

    /** Navigates forward one step in WebView history. */
    fun goForward() {
        trackedWebView?.goForward()
    }

    /** Returns the current URL loaded in the active WebView, or `null`. */
    fun getCurrentUrl(): String? = trackedWebView?.url

    /** Returns the current page title reported by the active WebView, or `null`. */
    fun getCurrentTitle(): String? = trackedWebView?.title

    /** Forwards host resume lifecycle state to the active WebView. */
    fun onHostResume() {
        trackedWebView?.onResume()
    }

    /** Forwards host pause lifecycle state to the active WebView. */
    fun onHostPause() {
        trackedWebView?.onPause()
    }

    /** Attaches the active WebView to [resultMsg]'s `WebViewTransport` and delivers it to Chromium. */
    fun attachToPopupTransport(resultMsg: Message): Boolean {
        val webView = trackedWebView ?: return false
        val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
        transport.webView = webView
        resultMsg.sendToTarget()
        return true
    }

    /** Reloads the active page. */
    fun reload() {
        trackedWebView?.reload()
    }

    /** Stops the active page load. */
    fun stopLoading() {
        trackedWebView?.stopLoading()
    }

    /** Registers a find-in-page [listener] preserved across WebView re-initializations. */
    fun setFindListener(listener: WebView.FindListener?) {
        findListener = listener
        trackedWebView?.setFindListener(listener)
    }

    /** Registers a selective long-press [listener] invoked only for image and link hit-test targets. */
    fun setOnWebHitTestLongPressListener(listener: ((WebHitTestTarget) -> Unit)?) {
        hitTestLongPressListener = listener
        trackedWebView?.let(::applyHitTestLongPressListener)
    }

    /** Routes an explicit download [url] (such as an image-save action) through [WebDownloadManager]. */
    fun triggerDownloadUrl(url: String, mimeType: String? = null) {
        downloadManager?.onDownloadStart(
            url = url,
            userAgent = trackedWebView?.settings?.userAgentString,
            contentDisposition = null,
            mimetype = mimeType,
            contentLength = -1L,
        )
    }

    /** Asynchronously highlights all occurrences of [find] in the active page. */
    fun findAllAsync(find: String) {
        trackedWebView?.findAllAsync(find)
    }

    /** Jumps to the next (`forward == true`) or previous find-in-page match. */
    fun findNext(forward: Boolean) {
        trackedWebView?.findNext(forward)
    }

    /** Clears active find-in-page highlights. */
    fun clearMatches() {
        trackedWebView?.clearMatches()
    }

    /** Launches Android's system print dialog for the current WebView page. */
    fun printCurrentPage(fallbackTitle: String = DEFAULT_PRINT_DOCUMENT_TITLE) {
        val webView = trackedWebView ?: return
        val printManager = context.getSystemService(Context.PRINT_SERVICE) as? PrintManager ?: return
        val rawTitle = webView.title?.trim()?.takeIf { it.isNotEmpty() }
            ?: webView.url?.toHttpUrlOrNull()?.host
            ?: fallbackTitle
        val sanitizedTitle = sanitizeFilenameFn(rawTitle).ifBlank { fallbackTitle }
        val adapter = webView.createPrintDocumentAdapter(sanitizedTitle)
        printManager.print(sanitizedTitle, adapter, PrintAttributes.Builder().build())
    }

    /** Returns the latest recorded horizontal scroll offset of [TrackedWebView]. */
    fun getWebViewScrollX(): Int = trackedWebView?.getWebViewScrollX() ?: 0

    /** Returns the latest recorded vertical scroll offset of [TrackedWebView]. */
    fun getWebViewScrollY(): Int = trackedWebView?.getWebViewScrollY() ?: 0

    /** Returns the highest-resolution favicon bitmap received for the active page, or `null`. */
    fun getCurrentFavicon(): Bitmap? = currentFavicon

    /** Tears down clients, bridges, downloads, and optional Incognito storage before destroying the WebView. */
    fun destroyWebView(clearIncognitoStorage: Boolean = (config?.incognito == true)) {
        destroyInternal(runIncognitoCleanup = clearIncognitoStorage)
    }

    private fun applyHitTestLongPressListener(webView: TrackedWebView) {
        val listener = hitTestLongPressListener
        if (listener == null) {
            webView.setOnLongClickListener(null)
            return
        }
        webView.setOnLongClickListener {
            val result = webView.hitTestResult
            val target = resolveHitTestTarget(result.type, result.extra)
                ?: return@setOnLongClickListener false
            listener(target)
            true
        }
    }

    private fun handleRenderProcessGone(didCrash: Boolean, failingUrl: String?) {
        val savedDeps = dependencies ?: return
        val savedConfig = config ?: return
        val savedCallbacks = callbacks
        val savedSettings = currentSettings
        val savedPermissions = currentPermissions
        val savedSpecialHandlers = specialUrlHandlers
        val savedScripts = activeUserScripts.toList()

        destroyInternal(runIncognitoCleanup = false)

        val reloadAction: () -> Unit = {
            initialize(
                deps = savedDeps,
                config = savedConfig.copy(
                    initialSettings = savedSettings,
                    initialPermissions = savedPermissions,
                ),
                callbacks = savedCallbacks,
            )
            setSpecialUrlHandlers(savedSpecialHandlers)
            setUserScripts(savedScripts)
            if (!failingUrl.isNullOrBlank()) {
                loadInput(failingUrl)
            }
        }

        if (!didCrash) {
            reloadAction()
        } else {
            savedCallbacks.onRenderProcessGone(
                didCrash = true,
                failingUrl = failingUrl,
                reloadAction = reloadAction,
            )
        }
    }

    private fun destroyInternal(runIncognitoCleanup: Boolean) {
        webViewClient?.cancelPendingInteractions()
        webChromeClient?.cancelPendingFileChooser()
        pageSourceProcessor?.cancelPending()
        downloadManager?.destroy()

        val webView = trackedWebView
        val activeDeps = dependencies
        val appContext = context.applicationContext ?: context

        if (runIncognitoCleanup) {
            webView?.clearCache(true)
            webView?.clearHistory()
            val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            cleanupScope.launch {
                IncognitoDataCleaner.cleanIncognitoData(
                    context = appContext,
                    webView = null,
                    sslOverrideRepository = activeDeps?.sslOverrides,
                )
            }
        }

        if (webView != null) {
            removeView(webView)
            webView.stopLoading()
            webView.onPause()
            webView.visibility = View.GONE
            webView.setDownloadListener(null)
            webView.setFindListener(null)
            webView.setOnLongClickListener(null)
            webView.webChromeClient = null
            webView.webViewClient = WebViewClientCompat()
            runCatching { webView.removeJavascriptInterface(BRIDGE_BLOB_DOWNLOADER) }
            runCatching { webView.removeJavascriptInterface(BRIDGE_PRINTING) }
            runCatching { webView.removeJavascriptInterface(BRIDGE_PAGE_SOURCE) }
            webView.destroy()
        }

        trackedWebView = null
        webViewClient = null
        webChromeClient = null
        downloadManager = null
        pageSourceProcessor = null
        currentFavicon = null
        scope?.cancel()
        scope = null
    }

    internal sealed interface InputLoadAction {
        data object Ignore : InputLoadAction
        data class LoadHtml(val html: String) : InputLoadAction
        data class LoadUrl(val url: String) : InputLoadAction
    }

    internal companion object {
        const val ABOUT_BLANK: String = "about:blank"
        const val BRIDGE_BLOB_DOWNLOADER: String = "blobdownloader"
        const val BRIDGE_PRINTING: String = "printing"
        const val BRIDGE_PAGE_SOURCE: String = "pageSrc"
        const val DEFAULT_PRINT_DOCUMENT_TITLE: String = "LiteBox Document"

        internal suspend fun warmUpOAuthAllowlist(oAuthAllowlist: OAuthAllowlistEvaluator) {
            try {
                oAuthAllowlist.warmUp()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
            }
        }

        fun resolveInputLoadAction(
            input: String,
            searchTemplate: String,
            normalizeUrl: (String, String, ContentBlockerEngine?) -> String?,
            currentBlocker: () -> ContentBlockerEngine?,
        ): InputLoadAction {
            val trimmed = input.trim()
            if (trimmed.isEmpty()) return InputLoadAction.Ignore
            if (trimmed.startsWith("<")) return InputLoadAction.LoadHtml(input)

            val normalizedUrl = normalizeUrl(
                trimmed,
                searchTemplate,
                currentBlocker(),
            ) ?: return InputLoadAction.Ignore
            return InputLoadAction.LoadUrl(normalizedUrl)
        }
    }
}
