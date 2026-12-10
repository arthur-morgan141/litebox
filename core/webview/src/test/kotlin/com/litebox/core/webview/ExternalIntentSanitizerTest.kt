package com.litebox.core.webview

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalIntentSanitizerTest {
    @Test
    fun isAllowedHttpRedirectFallback_httpAndHttpsOnly_rejectsDangerousSchemes() {
        assertTrue(ExternalIntentSanitizer.isAllowedHttpRedirectFallback("https://fallback.example/a"))
        assertTrue(ExternalIntentSanitizer.isAllowedHttpRedirectFallback("http://example.com"))

        assertFalse(ExternalIntentSanitizer.isAllowedHttpRedirectFallback("intent://evil"))
        assertFalse(ExternalIntentSanitizer.isAllowedHttpRedirectFallback("file:///etc/hosts"))
        assertFalse(ExternalIntentSanitizer.isAllowedHttpRedirectFallback("content://x"))
        assertFalse(ExternalIntentSanitizer.isAllowedHttpRedirectFallback("javascript:alert(1)"))
        assertFalse(ExternalIntentSanitizer.isAllowedHttpRedirectFallback(""))
        assertFalse(ExternalIntentSanitizer.isAllowedHttpRedirectFallback("   "))
    }
}
