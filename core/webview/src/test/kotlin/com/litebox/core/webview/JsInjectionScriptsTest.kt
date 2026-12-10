package com.litebox.core.webview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JsInjectionScriptsTest {
    @Test
    fun wrapIife_wrapsBodySafely() {
        assertEquals("(function(){alert(1);})();", JsInjectionScripts.wrapIife("alert(1);"))
    }

    @Test
    fun quoteJsString_specialAndControlCharacters_escapesRfc8259() {
        val raw = "a\\b\"c'd\ne\rf\u0000g<script></script>\uD83D\uDE00"
        val quoted = JsInjectionScripts.quoteJsString(raw)

        assertTrue(quoted.startsWith("\"") && quoted.endsWith("\""))
        assertTrue(quoted.contains("\\\\"))
        assertTrue(quoted.contains("\\\""))
        assertTrue(quoted.contains("\\n"))
        assertTrue(quoted.contains("\\r"))
        assertTrue(quoted.contains("\\u0000"))
        assertTrue(quoted.contains("\\u003Cscript\\u003E\\u003C/script\\u003E"))
        assertTrue(quoted.contains("\uD83D\uDE00"))
        val inner = quoted.substring(1, quoted.length - 1)
        assertFalse("Raw single quote should be escaped", inner.contains("'"))
        assertFalse("Raw '<' must not appear", inner.contains("<"))
        assertFalse("Raw '>' must not appear", inner.contains(">"))
        assertFalse("Raw newline must not appear", inner.contains("\n"))
        assertFalse("Raw CR must not appear", inner.contains("\r"))
        assertFalse("Raw NUL must not appear", inner.contains("\u0000"))
    }

    @Test
    fun buildBlobDownloadScript_validAndMaliciousBlobUrls_enforcesSchemeAndEscaping() {
        val validScript = JsInjectionScripts.buildBlobDownloadScript("blob:https://example.com/uuid")
        assertNotNull(validScript)
        assertTrue(validScript!!.contains("window.blobdownloader.onReceiveBlobContents(blobUrl, reader.result)"))
        assertTrue(validScript.contains("initiateBlobDownload(\"blob:https://example.com/uuid\")"))

        val breakoutPayload = "blob:https://example.com/');alert(1);//"
        val escapedScript = JsInjectionScripts.buildBlobDownloadScript(breakoutPayload)
        assertNotNull(escapedScript)
        assertFalse(escapedScript!!.contains("');alert(1);//"))
        assertTrue(escapedScript.contains("initiateBlobDownload(\"blob:https://example.com/\\u0027);alert(1);//\")"))

        assertNull(JsInjectionScripts.buildBlobDownloadScript("https://evil"))
        assertNull(JsInjectionScripts.buildBlobDownloadScript(""))
        assertNull(JsInjectionScripts.buildBlobDownloadScript("blob:"))
        assertNull(JsInjectionScripts.buildBlobDownloadScript("javascript:alert(1)"))
        assertNull(JsInjectionScripts.buildBlobDownloadScript("blob:https://example.com/a\rb"))
        assertNull(JsInjectionScripts.buildBlobDownloadScript("blob:https://example.com/a\nb"))
        assertNull(JsInjectionScripts.buildBlobDownloadScript("blob:https://example.com/a\u0000b"))
    }

    @Test
    fun extractChromeMajorVersion_validAndFallbackUa_extractsMajorOrDefault() {
        val androidUa =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.6998.135 Mobile Safari/537.36"
        assertEquals("134", JsInjectionScripts.extractChromeMajorVersion(androidUa))
        assertEquals("131", JsInjectionScripts.extractChromeMajorVersion(null))
        assertEquals("131", JsInjectionScripts.extractChromeMajorVersion("   "))
        assertEquals("131", JsInjectionScripts.extractChromeMajorVersion("Mozilla/5.0 (Android 14; Mobile) Firefox/130.0"))
    }
}
