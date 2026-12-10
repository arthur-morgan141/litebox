package com.litebox.feature.browser

import com.litebox.core.model.BrowserDestination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrowserLaunchParamsTest {
    @Test
    fun parseRaw_uriPriorityAndUnsafeSchemes_enforcesOrderAndRejectsUnsafe() {
        val dataWins = BrowserLaunchParamsParser.parseRaw(
            intentDataString = "https://data.example/1",
            pageExtra = "https://page.example/2",
            urlExtra = "https://url.example/3",
            explicitKeyExtra = "news-app",
            destinationExtra = BrowserDestination.READER.wireValue,
        )
        assertEquals("https://data.example/1", dataWins.initialUrl)
        assertEquals("news-app", dataWins.liteAppKey)
        assertEquals(BrowserDestination.READER, dataWins.destination)

        val pageWinsOverUrl = BrowserLaunchParamsParser.parseRaw(
            intentDataString = "   ",
            pageExtra = "https://page.example/2",
            urlExtra = "https://url.example/3",
            explicitKeyExtra = null,
            destinationExtra = BrowserDestination.LITE_APP_SETTINGS.wireValue,
        )
        assertEquals("https://page.example/2", pageWinsOverUrl.initialUrl)
        assertEquals(BrowserDestination.LITE_APP_SETTINGS, pageWinsOverUrl.destination)

        val urlFallback = BrowserLaunchParamsParser.parseRaw(
            intentDataString = null,
            pageExtra = "",
            urlExtra = "  https://url.example/3  ",
            explicitKeyExtra = null,
            destinationExtra = "unknown",
        )
        assertEquals("https://url.example/3", urlFallback.initialUrl)
        assertEquals(BrowserDestination.WEB, urlFallback.destination)

        val aboutBlankNormalized = BrowserLaunchParamsParser.parseRaw(
            intentDataString = "ABOUT:BLANK",
            pageExtra = null,
            urlExtra = null,
            explicitKeyExtra = null,
            destinationExtra = null,
        )
        assertEquals("about:blank", aboutBlankNormalized.initialUrl)

        val unsafeSchemes = listOf(
            "javascript:alert(1)",
            "file:///etc/passwd",
            "content://com.litebox.provider/secret",
            "data:text/html,<script>alert(1)</script>",
            "blob:https://example.com/uuid",
            "ftp://example.com/file",
            "about:config",
            "https://example.com/\nbad",
        )
        for (unsafe in unsafeSchemes) {
            val parsed = BrowserLaunchParamsParser.parseRaw(
                intentDataString = unsafe,
                pageExtra = "https://fallback.example/",
                urlExtra = null,
                explicitKeyExtra = null,
                destinationExtra = null,
            )
            assertNull("Expected unsafe URI '$unsafe' to be rejected", parsed.initialUrl)
        }
    }

    @Test
    fun parseRaw_liteAppKeyValidation_preservesValidKeyEvenOnIncognitoLaunchAndStripsInvalid() {
        val validKeyOnIncognitoLaunch = BrowserLaunchParamsParser.parseRaw(
            intentDataString = "https://github.com/explore",
            pageExtra = null,
            urlExtra = null,
            explicitKeyExtra = "github-12345678",
            destinationExtra = BrowserDestination.WEB.wireValue,
        )
        assertEquals("github-12345678", validKeyOnIncognitoLaunch.liteAppKey)

        val invalidKeys = listOf(
            "DEFAULT",
            "default",
            "../bad",
            "a/b",
            "a\\b",
            ".hidden",
            "   ",
            "k".repeat(129),
        )
        for (invalid in invalidKeys) {
            val parsed = BrowserLaunchParamsParser.parseRaw(
                intentDataString = "https://example.com/",
                pageExtra = null,
                urlExtra = null,
                explicitKeyExtra = invalid,
                destinationExtra = null,
            )
            assertNull("Expected key '$invalid' to be stripped", parsed.liteAppKey)
        }
    }
}
