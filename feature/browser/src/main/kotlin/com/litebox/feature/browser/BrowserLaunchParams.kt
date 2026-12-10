package com.litebox.feature.browser

import android.content.Intent
import com.litebox.core.model.BrowserDestination
import com.litebox.core.model.LaunchIntentExtras
import com.litebox.core.model.LiteAppValidators
import com.litebox.core.webview.ExternalIntentSanitizer
import java.util.Locale

/** Validated launch parameters extracted from an Activity `Intent` for `BrowserViewModel`. */
data class BrowserLaunchParams(
    val liteAppKey: String?,
    val initialUrl: String?,
    val destination: BrowserDestination,
)

/** Hardened parser converting incoming `BrowserActivity` / `IncognitoActivity` `Intent`s to [BrowserLaunchParams]. */
object BrowserLaunchParamsParser {
    private const val ABOUT_BLANK: String = "about:blank"

    /**
     * Parses [intent] isolating malformed Parcelable extras from external callers.
     *
     * Preserves valid [LaunchIntentExtras.EXTRA_LITE_APP_KEY] even on `IncognitoActivity` so saved
     * Lite-Apps assigned `Sandbox.INCOGNITO` keep read-only bookmarks, `PendingUrl`, and Sandbox Switcher.
     */
    fun parse(intent: Intent?): BrowserLaunchParams {
        if (intent == null) {
            return BrowserLaunchParams(
                liteAppKey = null,
                initialUrl = null,
                destination = BrowserDestination.WEB,
            )
        }

        val intentDataString = runCatching { intent.dataString }.getOrNull()
        val pageExtra = runCatching { intent.getStringExtra(LaunchIntentExtras.EXTRA_PAGE) }.getOrNull()
        val urlExtra = runCatching { intent.getStringExtra(LaunchIntentExtras.EXTRA_URL) }.getOrNull()
        val explicitKeyExtra = runCatching { intent.getStringExtra(LaunchIntentExtras.EXTRA_LITE_APP_KEY) }.getOrNull()
        val destinationExtra = runCatching { intent.getStringExtra(LaunchIntentExtras.EXTRA_DESTINATION) }.getOrNull()

        return parseRaw(
            intentDataString = intentDataString,
            pageExtra = pageExtra,
            urlExtra = urlExtra,
            explicitKeyExtra = explicitKeyExtra,
            destinationExtra = destinationExtra,
        )
    }

    /** Pure-JVM parser enforcing URI priority (`data` -> `page` -> `url`), key validation, and scheme allowlisting. */
    fun parseRaw(
        intentDataString: String?,
        pageExtra: String?,
        urlExtra: String?,
        explicitKeyExtra: String?,
        destinationExtra: String?,
    ): BrowserLaunchParams {
        val liteAppKey = explicitKeyExtra
            ?.trim()
            ?.takeIf { LiteAppValidators.isValidStorageKey(it) }

        val rawUri = firstNonBlank(intentDataString, pageExtra, urlExtra)
        val initialUrl = rawUri?.let(::normalizeNavigableOrBlankUrl)

        val destination = BrowserDestination.fromWireValue(
            destinationExtra?.trim()?.lowercase(Locale.ROOT),
        )

        return BrowserLaunchParams(
            liteAppKey = liteAppKey,
            initialUrl = initialUrl,
            destination = destination,
        )
    }

    internal fun normalizeNavigableOrBlankUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.equals(ABOUT_BLANK, ignoreCase = true)) return ABOUT_BLANK
        val hasControlChars = trimmed.any { it.isISOControl() }
        return if (!hasControlChars && ExternalIntentSanitizer.isAllowedHttpRedirectFallback(trimmed)) {
            trimmed
        } else {
            null
        }
    }

    private fun firstNonBlank(vararg candidates: String?): String? =
        candidates.asSequence()
            .mapNotNull { it?.trim() }
            .firstOrNull { it.isNotEmpty() }
}
