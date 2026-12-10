package com.litebox.core.webview

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.view.View
import android.webkit.WebChromeClient
import com.litebox.core.model.CoreWebViewSettings
import com.litebox.core.model.PermissionCategory
import uniffi.litebox_core.CleanedUrlResult

/** Evaluates host/URL blocklists and PSL registrable domains without exposing SQLite handles. */
interface ContentBlockerEvaluator {
    /** Suspends up to [timeoutMs] so the process-local blocker engine is hydrated before subresource checks. */
    suspend fun ensureHydratedForSubresource(timeoutMs: Long = 2_000L)

    /** Returns `true` when [host] (or its eTLD+1 when [checkEtld] is `true`) is blocked. */
    fun isHostBlocked(host: String?, checkEtld: Boolean = true): Boolean

    /** Returns `true` when [url]'s host is blocked. */
    fun isUrlBlocked(url: String, checkEtld: Boolean = true): Boolean

    /** Computes the registrable eTLD+1 domain for [host], or `null` if unknown or an IP address. */
    fun effectiveTldPlusOne(host: String): String?
}

/** Strips tracking redirects/parameters and records removal counters off the Main thread. */
interface TrackingUrlCleaner {
    /** Returns the cached tracking-protection enabled state without performing blocking I/O. */
    fun isEnabled(): Boolean

    /** Refreshes the cached enabled flag from preferences across process boundaries. */
    suspend fun refreshEnabled()

    /** Unwraps redirectors and removes tracked query parameters from [rawUrl]. */
    fun cleanUrl(rawUrl: String): CleanedUrlResult

    /** Records [removedCount] stripped tracking parameters asynchronously. */
    fun onTrackingParamsRemoved(removedCount: Int)
}

/** Stores and validates temporary TLS certificate overrides keyed by `(host, spkiSha256Hex)`. */
interface SslOverrideRepository {
    /** Returns `true` when an unexpired override matches ([host], [spkiSha256Hex]) at [nowMs]. */
    suspend fun isAllowed(host: String, spkiSha256Hex: String, nowMs: Long): Boolean

    /** Persists a bounded override for ([host], [spkiSha256Hex]) valid for [ttlSeconds] from [nowMs]. */
    suspend fun grantOverride(host: String, spkiSha256Hex: String, ttlSeconds: Long, nowMs: Long)

    /** Clears ephemeral session overrides (no-op for persistent normal-mode storage). */
    suspend fun clearSessionOverrides() {}
}

/** Checks whether a third-party authentication URL belongs to the in-app OAuth allowlist. */
interface OAuthAllowlistEvaluator {
    /** Pre-warms the OAuth allowlist in memory off the Main thread. */
    suspend fun warmUp()

    /** Returns `true` synchronously without network I/O when [url] matches an OAuth host. */
    fun isOAuthUrlImmediate(url: String): Boolean
}

/** Fetches Web App Manifest payloads using validated HTTPS or loopback HTTP transport. */
interface PageMetadataFetcher {
    /** Downloads manifest JSON from [url] capped at [maxBytes]. */
    suspend fun fetchManifestJson(url: String, maxBytes: Long = 1_048_576L): Result<String>
}

/** Provides download post-action preferences to [WebDownloadManager]. */
interface WebDownloadPreferenceProvider {
    /** Returns `true` when completed downloads should be opened automatically. */
    suspend fun isOpenAfterDownloading(): Boolean
}

/** Emits user notifications for saved `blob:` and `data:` downloads. */
interface WebNotificationHelper {
    /** Posts a notification for [filename] saved at [contentUri] with an optional [autoOpenIntent]. */
    fun notifyBlobSaved(
        filename: String,
        mimeType: String,
        contentUri: Uri,
        autoOpenIntent: Intent?,
    )
}

/** Requests Android OS runtime permissions on behalf of [CoreWebChromeClient]. */
interface RuntimePermissionRequester {
    /** Requests [permissions] and invokes [onResult], failing closed when no host launcher is wired. */
    fun requestRuntimePermissions(
        permissions: List<String>,
        onResult: (granted: Boolean) -> Unit,
    ) {
        onResult(false)
    }
}

/** Launches sanitized external `intent://` / non-HTTP URIs or external browser HTTP(S) URLs. */
interface ExternalIntentLauncher {
    /** Sanitizes and launches a non-HTTP(S) [rawUri], returning `true` if handled safely. */
    fun launchNonHttpUri(rawUri: String): Boolean

    /** Opens an external HTTP(S) [url] in the system browser or matching target, returning `true` if launched. */
    fun launchExternalHttpUrl(url: String): Boolean
}

/** Immutable container of engine collaborators injected into [CoreWebView]. */
data class WebViewDependencies(
    val contentBlocker: ContentBlockerEvaluator,
    val trackingCleaner: TrackingUrlCleaner,
    val sslOverrides: SslOverrideRepository,
    val oAuthAllowlist: OAuthAllowlistEvaluator,
    val pageMetadataFetcher: PageMetadataFetcher,
    val downloadPreferences: WebDownloadPreferenceProvider,
    val notificationHelper: WebNotificationHelper,
    val runtimePermissionRequester: RuntimePermissionRequester = object : RuntimePermissionRequester {},
    val externalIntentLauncher: ExternalIntentLauncher,
    val chromeMajorVersionProvider: () -> String,
    val searchTemplateProvider: () -> String,
)

/** Host callbacks notified by [CoreWebView], all providing safe fail-closed default implementations. */
interface WebViewHostCallbacks {
    /** Called when Chromium starts loading top-level [url]. */
    fun onPageStarted(url: String) {}

    /** Called when Chromium commits the first visual paint for [url]. */
    fun onPageCommitVisible(url: String) {}

    /** Called when Chromium finishes loading [url] with optional [title]. */
    fun onPageFinished(url: String, title: String?) {}

    /** Called when visited history updates for [url] and [title]. */
    fun onVisitedHistoryUpdated(url: String, title: String?) {}

    /** Called as page loading [progress] (`0..100`) changes. */
    fun onProgressChanged(progress: Int) {}

    /** Called when the active page [title] changes. */
    fun onTitleChanged(title: String?) {}

    /** Called when a higher-resolution favicon [bitmap] or touch [iconUrl] is received. */
    fun onIconChanged(bitmap: Bitmap?, iconUrl: String?) {}

    /** Called when a subresource request or blocked subframe targeting [url] is suppressed. */
    fun onResourceBlocked(url: String) {}

    /** Called when a top-level navigation to [url] is blocked for [reason]. */
    fun onPageBlocked(url: String, reason: PageBlockReason) {}

    /** Called when a main-frame navigation fails with [error]. */
    fun onNavigationError(error: WebNavigationError) {}

    /** Called when the WebView renderer process terminates; invoke [reloadAction] to reinitialize and reload. */
    fun onRenderProcessGone(
        didCrash: Boolean,
        failingUrl: String?,
        reloadAction: () -> Unit,
    ) {}

    /** Called on a TLS error challenge without a valid stored override; defaults fail-closed to [SslErrorAction.Cancel]. */
    fun onSslError(
        info: SslCertificateInfo,
        respond: (SslErrorAction) -> Unit,
    ) {
        respond(SslErrorAction.Cancel)
    }

    /** Called on HTTP authentication [challenge]; defaults fail-closed by invoking [cancel]. */
    fun onHttpAuthRequest(
        challenge: HttpAuthChallenge,
        proceed: (user: String, pass: String) -> Unit,
        cancel: () -> Unit,
    ) {
        cancel()
    }

    /** Called when site permission [category] is `UNKNOWN`; defaults fail-closed by invoking `onDecision(false)`. */
    fun onRequestPermission(
        category: PermissionCategory,
        resources: Array<String>,
        onDecision: (granted: Boolean) -> Unit,
    ) {
        onDecision(false)
    }

    /** Called when a previously denied site permission [category] is requested again. */
    fun onPermissionDenied(category: PermissionCategory) {}

    /** Called to launch an OS chooser [intent] for `<input type="file">`. */
    fun onRequestStartActivityForResult(intent: Intent) {}

    /** Gives the host an opportunity to handle external HTTP(S) [url]; returns `false` to fall back to [ExternalIntentLauncher]. */
    fun onOpenExternalHttpUrl(url: String): Boolean = false

    /** Called to attach a gesture-initiated popup WebView via [resultMsg]; returns `false` to reject. */
    fun onCreatePopupWindow(
        isUserGesture: Boolean,
        resultMsg: Message,
    ): Boolean = false

    /** Called when an active popup WebView requests closure. */
    fun onClosePopupWindow() {}

    /** Called when HTML5 media enters fullscreen with [view] and [callback]. */
    fun onShowFullScreen(
        view: View,
        callback: WebChromeClient.CustomViewCallback,
    ) {}

    /** Called when HTML5 media exits fullscreen. */
    fun onHideFullScreen() {}

    /** Called when a download [request] requires host handling or confirmation via [confirmHttpDownload]. */
    fun onDownloadRequested(
        request: DownloadRequest,
        confirmHttpDownload: (filename: String, mimeType: String) -> Unit,
    ) {}

    /** Called after a download finishes or fails with [event]. */
    fun onDownloadCompleted(event: DownloadCompletionEvent) {}

    /** Called when HTML metadata, manifest, and/or Reader article extraction completes. */
    fun onPageMetadataExtracted(event: WebViewPageMetadataEvent) {}

    /** Called after [settings] are applied to the underlying WebView. */
    fun onSettingsApplied(settings: CoreWebViewSettings) {}
}
