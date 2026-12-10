package com.litebox.core.webview

import com.litebox.core.model.CoreWebViewSettings
import com.litebox.core.model.OpenLinksMode
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/** Result of evaluating a WebView navigation or subframe request against LiteBox security and routing policies. */
sealed interface NavigationDecision {
    /** Invoke a matching main-frame [SpecialUrlHandler] instead of loading [url]. */
    data class InvokeSpecialHandler(val handler: SpecialUrlHandler, val url: String) : NavigationDecision

    /** Block a top-level navigation to [url] with [reason]. */
    data class Blocked(val url: String, val reason: PageBlockReason) : NavigationDecision

    /** Silently suppress a subframe load to [url] with [reason] without replacing the top-level page. */
    data class BlockSubframe(val url: String, val reason: PageBlockReason) : NavigationDecision

    /** Launch a sanitized non-HTTP(S) external intent for [url]. */
    data class LaunchNonHttpIntent(val url: String) : NavigationDecision

    /** Reload main-frame navigation with tracking-stripped [cleanedUrl] and [removedParamCount]. */
    data class ReloadCleanedUrl(val cleanedUrl: String, val removedParamCount: Int) : NavigationDecision

    /** Allow main-frame HTTP(S) navigation to [url] inside `CoreWebView`. */
    data class AllowInApp(val url: String) : NavigationDecision

    /** Allow subframe HTTP(S) or `about:blank` navigation to [url] inside Chromium. */
    data class AllowSubframe(val url: String) : NavigationDecision

    /** Route main-frame third-party HTTP(S) navigation to [url] in an external browser. */
    data class RouteExternalBrowser(val url: String) : NavigationDecision
}

/** Evaluates `shouldOverrideUrlLoading` decisions with strict main-frame vs subframe and scheme hardening. */
class NavigationDecisionEngine(
    private val contentBlocker: ContentBlockerEvaluator,
    private val trackingCleaner: TrackingUrlCleaner,
    private val oAuthAllowlist: OAuthAllowlistEvaluator,
) {
    /** Evaluates [url] for [isForMainFrame] and [hasGesture] using [settings], [incognito], and [primaryHostEtldPlusOne]. */
    fun evaluate(
        url: String,
        settings: CoreWebViewSettings,
        incognito: Boolean,
        primaryHostEtldPlusOne: String?,
        specialUrlHandlers: List<SpecialUrlHandler>,
        isForMainFrame: Boolean = true,
        hasGesture: Boolean = true,
    ): NavigationDecision {
        val trimmedUrl = url.trim()

        // 1. Special handlers run only for main-frame navigations.
        if (isForMainFrame) {
            val matchedHandler = specialUrlHandlers.firstOrNull { it.matches(trimmedUrl) }
            if (matchedHandler != null) {
                return NavigationDecision.InvokeSpecialHandler(matchedHandler, trimmedUrl)
            }
        }

        // 2. Allow about:blank cleanly without blocker or external routing.
        if (trimmedUrl.equals("about:blank", ignoreCase = true)) {
            return if (isForMainFrame) {
                NavigationDecision.AllowInApp(trimmedUrl)
            } else {
                NavigationDecision.AllowSubframe(trimmedUrl)
            }
        }

        // 3. Content blocker check (full-page block for main frame, silent suppression for subframes).
        if (settings.blockMalware && contentBlocker.isUrlBlocked(trimmedUrl, checkEtld = true)) {
            return blockForFrame(trimmedUrl, PageBlockReason.CONTENT_BLOCKER, isForMainFrame)
        }

        val scheme = extractScheme(trimmedUrl)
        val parsedHttpUrl = if (scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)) {
            trimmedUrl.toHttpUrlOrNull()
        } else {
            null
        }

        // 4. App Store install guard (market://, play.app.goo.gl, play.google.com).
        val normalizedHost = parsedHttpUrl?.host?.lowercase(Locale.ROOT)?.trimEnd('.')
        val isPlayStoreTarget = scheme.equals("market", ignoreCase = true) ||
            normalizedHost == "play.app.goo.gl" ||
            normalizedHost == "play.google.com"
        if (isPlayStoreTarget && !settings.allowAppInstalls) {
            return blockForFrame(trimmedUrl, PageBlockReason.APP_INSTALL_ATTEMPT, isForMainFrame)
        }

        // 5. Non-HTTP(S) scheme guard.
        if (!scheme.equals("http", ignoreCase = true) && !scheme.equals("https", ignoreCase = true)) {
            val normalizedScheme = scheme?.lowercase(Locale.US)
            if (normalizedScheme == null || normalizedScheme in UNSAFE_WEB_SCHEMES) {
                return blockForFrame(trimmedUrl, PageBlockReason.NON_HTTP_URL, isForMainFrame)
            }
            return if (settings.allowAppLaunches && (isForMainFrame || hasGesture)) {
                NavigationDecision.LaunchNonHttpIntent(trimmedUrl)
            } else {
                blockForFrame(trimmedUrl, PageBlockReason.NON_HTTP_URL, isForMainFrame)
            }
        }

        // 6. Legitimate HTTP(S) subframes never strip top-level URLs or launch external browsers.
        if (!isForMainFrame) {
            return NavigationDecision.AllowSubframe(trimmedUrl)
        }

        // 7. Main-frame tracking redirect/parameter stripping.
        if (trackingCleaner.isEnabled()) {
            val cleaned = trackingCleaner.cleanUrl(trimmedUrl)
            if (cleaned.changed) {
                return NavigationDecision.ReloadCleanedUrl(
                    cleanedUrl = cleaned.cleanedUrl,
                    removedParamCount = cleaned.removedParamCount.toInt(),
                )
            }
        }

        // 8. Main-frame in-app vs external browser routing.
        val targetEtld = normalizedHost?.let(contentBlocker::effectiveTldPlusOne)
        val stayInApp = settings.openLinks == OpenLinksMode.IN_APP ||
            incognito ||
            (primaryHostEtldPlusOne != null && targetEtld != null && primaryHostEtldPlusOne.equals(targetEtld, ignoreCase = true)) ||
            oAuthAllowlist.isOAuthUrlImmediate(trimmedUrl)

        return if (stayInApp) {
            NavigationDecision.AllowInApp(trimmedUrl)
        } else {
            NavigationDecision.RouteExternalBrowser(trimmedUrl)
        }
    }

    private fun blockForFrame(
        url: String,
        reason: PageBlockReason,
        isForMainFrame: Boolean,
    ): NavigationDecision = if (isForMainFrame) {
        NavigationDecision.Blocked(url, reason)
    } else {
        NavigationDecision.BlockSubframe(url, reason)
    }

    private fun extractScheme(trimmedUrl: String): String? {
        val colonIndex = trimmedUrl.indexOf(':')
        if (colonIndex <= 0) return null
        val candidate = trimmedUrl.substring(0, colonIndex)
        if (!candidate[0].isLetter()) return null
        for (index in 1 until candidate.length) {
            val ch = candidate[index]
            if (!ch.isLetterOrDigit() && ch != '+' && ch != '-' && ch != '.') {
                return null
            }
        }
        return candidate
    }

    private companion object {
        val UNSAFE_WEB_SCHEMES: Set<String> = setOf("file", "content", "javascript", "data", "blob", "about")
    }
}
