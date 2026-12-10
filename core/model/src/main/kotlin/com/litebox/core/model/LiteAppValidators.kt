package com.litebox.core.model

import java.net.URI
import java.net.URISyntaxException

/** Pure-Kotlin validation guards for Lite-App storage keys and start URLs. */
object LiteAppValidators {
    private const val MAX_STORAGE_KEY_LENGTH: Int = 128

    /** Validates that [key] is a safe, non-reserved storage identifier (`<= 128` chars, no traversal). */
    fun isValidStorageKey(key: String): Boolean {
        if (key.isBlank() || key.length > MAX_STORAGE_KEY_LENGTH) return false
        if (key.equals(DEFAULT_LITE_APP_KEY, ignoreCase = true)) return false
        if (key.startsWith('.')) return false
        if ('/' in key || '\\' in key || ".." in key || '\u0000' in key) return false
        if (key.any { it.isISOControl() }) return false
        return true
    }

    /** Validates that [url] is a trimmed `http://` or `https://` URL with a non-blank host and no userinfo. */
    fun isNavigableStartUrl(url: String): Boolean {
        if (url.isEmpty() || url != url.trim()) return false
        if (url.any { it.isWhitespace() || it.isISOControl() }) return false

        val uri = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return false
        }

        if (uri.isOpaque) return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        if (uri.rawUserInfo != null) return false

        val host = uri.host ?: return false
        return host.isNotBlank()
    }
}
