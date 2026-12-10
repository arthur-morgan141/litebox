package com.litebox.core.webview

import com.litebox.core.model.DayNightMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WebSettingsConfiguratorTest {
    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    @Test
    fun isWebContentDark_dayNightAndSystem_evaluatesAllCases() {
        assertFalse(WebSettingsConfigurator.isWebContentDark(DayNightMode.DAY, isSystemNightMode = false))
        assertFalse(WebSettingsConfigurator.isWebContentDark(DayNightMode.DAY, isSystemNightMode = true))

        assertTrue(WebSettingsConfigurator.isWebContentDark(DayNightMode.NIGHT, isSystemNightMode = false))
        assertTrue(WebSettingsConfigurator.isWebContentDark(DayNightMode.NIGHT, isSystemNightMode = true))

        assertFalse(WebSettingsConfigurator.isWebContentDark(DayNightMode.SYSTEM, isSystemNightMode = false))
        assertTrue(WebSettingsConfigurator.isWebContentDark(DayNightMode.SYSTEM, isSystemNightMode = true))
    }

    @Test
    fun computeDarkBackgroundColor_darkAndAllowDarkening_returnsBlackElseWhite() {
        assertEquals(
            -16777216,
            WebSettingsConfigurator.computeDarkBackgroundColor(
                isWebContentDark = true,
                allowDarkening = true,
            ),
        )
        assertEquals(
            -1,
            WebSettingsConfigurator.computeDarkBackgroundColor(
                isWebContentDark = true,
                allowDarkening = false,
            ),
        )
        assertEquals(
            -1,
            WebSettingsConfigurator.computeDarkBackgroundColor(
                isWebContentDark = false,
                allowDarkening = true,
            ),
        )
        assertEquals(
            -1,
            WebSettingsConfigurator.computeDarkBackgroundColor(
                isWebContentDark = false,
                allowDarkening = false,
            ),
        )
    }

    @Test
    fun shouldEnableMultipleWindows_blockPopupsAndSupportsPopupFlag_requiresBoth() {
        assertTrue(
            WebSettingsConfigurator.shouldEnableMultipleWindows(
                blockPopups = false,
                hasPopupSupport = true,
            ),
        )
        assertFalse(
            WebSettingsConfigurator.shouldEnableMultipleWindows(
                blockPopups = false,
                hasPopupSupport = false,
            ),
        )
        assertFalse(
            WebSettingsConfigurator.shouldEnableMultipleWindows(
                blockPopups = true,
                hasPopupSupport = true,
            ),
        )
        assertFalse(
            WebSettingsConfigurator.shouldEnableMultipleWindows(
                blockPopups = true,
                hasPopupSupport = false,
            ),
        )
    }

    @Test
    fun shouldUseTextAutosizing_only100UsesTextAutosizingAndZoomIsClamped() {
        assertTrue(WebSettingsConfigurator.shouldUseTextAutosizing(100))
        assertFalse(WebSettingsConfigurator.shouldUseTextAutosizing(50))
        assertFalse(WebSettingsConfigurator.shouldUseTextAutosizing(99))
        assertFalse(WebSettingsConfigurator.shouldUseTextAutosizing(125))
        assertFalse(WebSettingsConfigurator.shouldUseTextAutosizing(250))

        assertEquals(50, WebSettingsConfigurator.clampTextZoom(10))
        assertEquals(50, WebSettingsConfigurator.clampTextZoom(50))
        assertEquals(100, WebSettingsConfigurator.clampTextZoom(100))
        assertEquals(175, WebSettingsConfigurator.clampTextZoom(175))
        assertEquals(250, WebSettingsConfigurator.clampTextZoom(250))
        assertEquals(250, WebSettingsConfigurator.clampTextZoom(400))
    }

    @Test
    fun shouldReplaceFavicon_strictlyHigherWidthAndHeight_preservesLargerBitmap() {
        // Initial valid bitmap replaces missing favicon.
        assertTrue(WebSettingsConfigurator.shouldReplaceFavicon(0, 0, 32, 32))
        // Rejects empty/invalid candidate bitmaps.
        assertFalse(WebSettingsConfigurator.shouldReplaceFavicon(0, 0, 0, 32))
        assertFalse(WebSettingsConfigurator.shouldReplaceFavicon(32, 32, 64, 0))
        // Rejects equal or one-dimension-only larger bitmaps.
        assertFalse(WebSettingsConfigurator.shouldReplaceFavicon(64, 64, 64, 64))
        assertFalse(WebSettingsConfigurator.shouldReplaceFavicon(64, 64, 128, 64))
        assertFalse(WebSettingsConfigurator.shouldReplaceFavicon(64, 64, 64, 128))
        assertFalse(WebSettingsConfigurator.shouldReplaceFavicon(64, 64, 32, 32))
        // Accepts strictly higher width AND height.
        assertTrue(WebSettingsConfigurator.shouldReplaceFavicon(64, 64, 128, 128))
    }

    @Test
    fun resolveSafeIncognitoDir_validDataDir_resolvesStrictChildAppWebviewIncognito() {
        val dataDir = tempFolder.newFolder("app_data")
        val resolved = IncognitoDataCleaner.resolveSafeIncognitoDir(dataDir)

        assertEquals(dataDir.canonicalFile, resolved.parentFile)
        assertEquals("app_webview_incognito", resolved.name)
        assertEquals(File(dataDir.canonicalFile, "app_webview_incognito"), resolved)
    }

    @Test
    fun resolveInputLoadAction_urlAndHtml_usesInjectedBlockerAndNormalizer() {
        var blockerCalls = 0
        var capturedInput: String? = null
        var capturedTemplate: String? = null
        val fakeBlocker = {
            blockerCalls++
            null
        }
        val fakeNormalizer: (String, String, uniffi.litebox_core.ContentBlockerEngine?) -> String? =
            { input, template, blocker ->
                capturedInput = input
                capturedTemplate = template
                assertEquals(null, blocker)
                if (input == "reject") null else "https://$input"
            }

        assertEquals(
            CoreWebView.InputLoadAction.Ignore,
            CoreWebView.resolveInputLoadAction("   ", "https://duckduckgo.com/?q=%s", fakeNormalizer, fakeBlocker),
        )
        assertEquals(0, blockerCalls)

        val html = "  <html><body>Hello</body></html>"
        assertEquals(
            CoreWebView.InputLoadAction.LoadHtml(html),
            CoreWebView.resolveInputLoadAction(html, "https://duckduckgo.com/?q=%s", fakeNormalizer, fakeBlocker),
        )
        assertEquals(0, blockerCalls)

        assertEquals(
            CoreWebView.InputLoadAction.LoadUrl("https://example.com"),
            CoreWebView.resolveInputLoadAction(
                "  example.com  ",
                "https://duckduckgo.com/?q=%s",
                fakeNormalizer,
                fakeBlocker,
            ),
        )
        assertEquals(1, blockerCalls)
        assertEquals("example.com", capturedInput)
        assertEquals("https://duckduckgo.com/?q=%s", capturedTemplate)

        assertEquals(
            CoreWebView.InputLoadAction.Ignore,
            CoreWebView.resolveInputLoadAction(
                "reject",
                "https://duckduckgo.com/?q=%s",
                fakeNormalizer,
                fakeBlocker,
            ),
        )
        assertEquals(2, blockerCalls)
    }
}
