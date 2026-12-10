package com.litebox.core.webview

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URISyntaxException
import java.util.Locale

/** Sanitized external launch plan containing the stripped [primaryIntent] and validated [fallbackHttpUrl]. */
data class SanitizedIntentPlan(
    val primaryIntent: Intent,
    val fallbackHttpUrl: String?,
)

/** Sanitizes `intent://` / non-HTTP(S) URIs and external browser intents against component, grant, and fallback abuse. */
object ExternalIntentSanitizer {
    private const val EXTRA_BROWSER_FALLBACK_URL: String = "browser_fallback_url"
    private val UNSAFE_SCHEMES: Set<String> = setOf("file", "content", "javascript", "data", "blob")
    private val BLOCKED_EXTRA_KEYS: Set<String> = setOf(
        EXTRA_BROWSER_FALLBACK_URL,
        "com.android.browser.application_id",
        "com.android.browser.headers",
        "trusted_application_code_extra",
    )
    private const val URI_GRANT_FLAGS_MASK: Int =
        Intent.FLAG_GRANT_READ_URI_PERMISSION or
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION

    /** Returns `true` only for valid `http://` or `https://` URLs with a non-blank host, rejecting dangerous schemes. */
    fun isAllowedHttpRedirectFallback(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        val httpUrl = trimmed.toHttpUrlOrNull() ?: return false
        val isHttpOrHttps = httpUrl.scheme.equals("http", ignoreCase = true) ||
            httpUrl.scheme.equals("https", ignoreCase = true)
        return isHttpOrHttps && httpUrl.host.isNotBlank()
    }

    /** Parses [rawUri] and strips component, selector, URI grant flags, and unsafe extras/fallback URLs. */
    fun parseAndSanitizeIntent(rawUri: String): SanitizedIntentPlan? {
        val trimmed = rawUri.trim()
        if (trimmed.isEmpty()) return null

        val parsed = try {
            Intent.parseUri(trimmed, Intent.URI_INTENT_SCHEME)
        } catch (_: URISyntaxException) {
            return null
        }

        val scheme = parsed.scheme?.lowercase(Locale.US)
        if (scheme != null && scheme in UNSAFE_SCHEMES) {
            return null
        }

        val rawFallback = parsed.getStringExtra(EXTRA_BROWSER_FALLBACK_URL)
        val validFallback = rawFallback?.takeIf(::isAllowedHttpRedirectFallback)

        sanitizeParsedIntent(parsed)

        return SanitizedIntentPlan(
            primaryIntent = parsed,
            fallbackHttpUrl = validFallback,
        )
    }

    /** Sanitizes [intent] in place by removing component, selector, grant flags, clipData, and internal extras. */
    fun sanitizeParsedIntent(intent: Intent) {
        intent.component = null
        intent.selector = null
        intent.clipData = null
        intent.addCategory(Intent.CATEGORY_BROWSABLE)
        intent.setFlags(intent.flags and URI_GRANT_FLAGS_MASK.inv())

        val extras = intent.extras ?: return
        val keysToRemove = extras.keySet().filter { key ->
            key in BLOCKED_EXTRA_KEYS ||
                key.startsWith("com.litebox.", ignoreCase = true) ||
                key.startsWith("io.github.arthur_morgan141.litebox.", ignoreCase = true) ||
                key.startsWith("androidx.", ignoreCase = true) ||
                key.startsWith("android.support.", ignoreCase = true)
        }
        for (key in keysToRemove) {
            intent.removeExtra(key)
        }
    }

    /** Sanitizes and launches a non-HTTP(S) [rawUri], falling back only to validated `browser_fallback_url`. */
    fun launchNonHttpUri(context: Context, rawUri: String): Boolean {
        val plan = parseAndSanitizeIntent(rawUri) ?: return false
        return try {
            startActivityWithNewTaskRetry(context, plan.primaryIntent)
        } catch (_: ActivityNotFoundException) {
            val fallback = plan.fallbackHttpUrl ?: return false
            launchExternalHttpUrl(context, fallback)
        } catch (_: SecurityException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    /** Launches an external `http://` or `https://` [url] with `ACTION_VIEW` + `CATEGORY_BROWSABLE`. */
    fun launchExternalHttpUrl(context: Context, url: String): Boolean {
        if (!isAllowedHttpRedirectFallback(url)) return false
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url.trim())).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        return try {
            startActivityWithNewTaskRetry(context, intent)
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun startActivityWithNewTaskRetry(context: Context, intent: Intent): Boolean {
        if (context !is Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            true
        } catch (notFound: ActivityNotFoundException) {
            throw notFound
        } catch (runtimeError: RuntimeException) {
            if ((intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) == 0) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                true
            } else {
                throw runtimeError
            }
        }
    }
}
