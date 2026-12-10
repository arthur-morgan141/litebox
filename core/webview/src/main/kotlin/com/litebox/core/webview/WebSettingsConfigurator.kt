package com.litebox.core.webview

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.litebox.core.model.CoreWebViewSettings
import com.litebox.core.model.DayNightMode

/** Configures hardened `WebSettings`, `WebSettingsCompat`, cookies, dark mode, and pure-Kotlin view policies. */
object WebSettingsConfigurator {
    /** Minimum allowed WebView text zoom percentage (`50%`). */
    const val MIN_TEXT_ZOOM: Int = 50

    /** Maximum allowed WebView text zoom percentage (`250%`). */
    const val MAX_TEXT_ZOOM: Int = 250

    /** Opaque black background used when web content is dark and algorithmic darkening is allowed. */
    const val COLOR_DARK_BACKGROUND: Int = -16777216

    /** Opaque white background used when web content is light or darkening is disabled. */
    const val COLOR_LIGHT_BACKGROUND: Int = -1

    /** Evaluates whether web content should render in dark mode given [dayNightMode] and [isSystemNightMode]. */
    fun isWebContentDark(dayNightMode: DayNightMode, isSystemNightMode: Boolean): Boolean = when (dayNightMode) {
        DayNightMode.DAY -> false
        DayNightMode.NIGHT -> true
        DayNightMode.SYSTEM -> isSystemNightMode
    }

    /** Returns the WebView surface background color for [isWebContentDark] and [allowDarkening]. */
    fun computeDarkBackgroundColor(isWebContentDark: Boolean, allowDarkening: Boolean): Int =
        if (isWebContentDark && allowDarkening) COLOR_DARK_BACKGROUND else COLOR_LIGHT_BACKGROUND

    /** Clamps [textZoom] into `[MIN_TEXT_ZOOM, MAX_TEXT_ZOOM]`. */
    fun clampTextZoom(textZoom: Int): Int = textZoom.coerceIn(MIN_TEXT_ZOOM, MAX_TEXT_ZOOM)

    /** Returns `true` only when clamped [textZoom] equals `100` (`TEXT_AUTOSIZING` vs `NORMAL`). */
    fun shouldUseTextAutosizing(textZoom: Int): Boolean = clampTextZoom(textZoom) == 100

    /** Requires both `!blockPopups` and host [hasPopupSupport] before enabling Chromium multi-window popups. */
    fun shouldEnableMultipleWindows(blockPopups: Boolean, hasPopupSupport: Boolean): Boolean =
        !blockPopups && hasPopupSupport

    /** Returns `true` only when [newWidth] and [newHeight] are positive and strictly exceed current dimensions. */
    fun shouldReplaceFavicon(
        currentWidth: Int,
        currentHeight: Int,
        newWidth: Int,
        newHeight: Int,
    ): Boolean {
        if (newWidth <= 0 || newHeight <= 0) return false
        if (currentWidth <= 0 || currentHeight <= 0) return true
        return newWidth > currentWidth && newHeight > currentHeight
    }

    /** Returns `true` when [candidate] has strictly greater width and height than [current]. */
    fun shouldReplaceFavicon(current: Bitmap?, candidate: Bitmap?): Boolean {
        if (candidate == null) return false
        return shouldReplaceFavicon(
            currentWidth = current?.width ?: 0,
            currentHeight = current?.height ?: 0,
            newWidth = candidate.width,
            newHeight = candidate.height,
        )
    }

    /** Returns `true` when Android's current UI mode is configured for night mode. */
    fun isSystemDarkMode(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    /** Applies baseline hardened WebView and `WebSettings` defaults to [webView]. */
    fun applyDefaultSettings(
        webView: WebView,
        chromeMajorVersion: String,
        incognito: Boolean,
        isDebugBuild: Boolean,
        userAgentHeaderBuilder: UserAgentHeaderBuilder = UserAgentHeaderBuilder(),
    ) {
        webView.id = View.generateViewId()
        webView.setNetworkAvailable(true)
        webView.importantForAutofill = if (incognito) {
            View.IMPORTANT_FOR_AUTOFILL_NO
        } else {
            View.IMPORTANT_FOR_AUTOFILL_YES
        }
        if (isDebugBuild) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        runCatching { CookieManager.getInstance().setAcceptCookie(true) }

        val defaultHeaders = userAgentHeaderBuilder.build(chromeMajorVersion, CoreWebViewSettings())
        webView.settings.apply {
            userAgentString = defaultHeaders.userAgentString
            javaScriptEnabled = true
            loadsImagesAutomatically = true
            blockNetworkImage = false
            setGeolocationEnabled(true)
            mediaPlaybackRequiresUserGesture = false
            setSupportZoom(true)
            displayZoomControls = false
            builtInZoomControls = true
            useWideViewPort = true
            loadWithOverviewMode = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
    }

    /** Applies all 16 [CoreWebViewSettings] properties to [webView] and returns custom HTTP request headers. */
    fun applyDynamicSettings(
        webView: WebView,
        settings: CoreWebViewSettings,
        chromeMajorVersion: String,
        isSystemNightMode: Boolean,
        hasPopupSupport: Boolean,
        userAgentHeaderBuilder: UserAgentHeaderBuilder = UserAgentHeaderBuilder(),
    ): Map<String, String> {
        val resolvedHeaders = userAgentHeaderBuilder.build(chromeMajorVersion, settings)
        val clampedZoom = clampTextZoom(settings.textZoom)

        webView.settings.apply {
            textZoom = clampedZoom
            layoutAlgorithm = if (shouldUseTextAutosizing(clampedZoom)) {
                WebSettings.LayoutAlgorithm.TEXT_AUTOSIZING
            } else {
                WebSettings.LayoutAlgorithm.NORMAL
            }
            userAgentString = resolvedHeaders.userAgentString
            blockNetworkImage = !settings.loadImages
            javaScriptEnabled = settings.javascript
            setSupportMultipleWindows(shouldEnableMultipleWindows(settings.blockPopups, hasPopupSupport))
            javaScriptCanOpenWindowsAutomatically = !settings.blockPopups

            if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                runCatching {
                    WebSettingsCompat.setAlgorithmicDarkeningAllowed(this, settings.allowDarkening)
                }
            }
        }

        runCatching {
            CookieManager.getInstance().setAcceptThirdPartyCookies(webView, !settings.blockThirdPartyCookies)
        }

        val webContentDark = isWebContentDark(settings.dayNightMode, isSystemNightMode)
        webView.setBackgroundColor(computeDarkBackgroundColor(webContentDark, settings.allowDarkening))

        return resolvedHeaders.requestHeaders
    }
}
