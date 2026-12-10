package com.litebox.core.webview

import com.litebox.core.model.CoreWebViewSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.litebox_core.resolveUserAgent

class UserAgentHeaderBuilderTest {
    private val builder = UserAgentHeaderBuilder(
        resolveUserAgent = ::resolveUserAgent,
    )

    @Test
    fun build_mobileDesktopAndCustomProfiles_mapsClientHintsAndOmitsSaveDataWhenFalse() {
        val mobile = builder.build(
            chromeMajorVersion = "134",
            settings = CoreWebViewSettings(
                userAgent = CoreWebViewSettings.USER_AGENT_MOBILE,
                saveData = false,
            ),
        )
        assertTrue(mobile.userAgentString.contains("Chrome/134.0.0.0 Mobile"))
        assertEquals("?1", mobile.requestHeaders["Sec-CH-UA-Mobile"])
        assertEquals("\"Android\"", mobile.requestHeaders["Sec-CH-UA-Platform"])
        assertTrue(mobile.requestHeaders["Sec-CH-UA"].orEmpty().contains("v=\"134\""))
        assertFalse(mobile.requestHeaders.containsKey("Save-Data"))

        val desktop = builder.build(
            chromeMajorVersion = "134",
            settings = CoreWebViewSettings(
                userAgent = CoreWebViewSettings.USER_AGENT_DESKTOP,
                saveData = false,
            ),
        )
        assertTrue(desktop.userAgentString.contains("X11; Linux x86_64"))
        assertEquals("?0", desktop.requestHeaders["Sec-CH-UA-Mobile"])
        assertEquals("\"Linux\"", desktop.requestHeaders["Sec-CH-UA-Platform"])
        assertTrue(desktop.requestHeaders["Sec-CH-UA"].orEmpty().contains("v=\"134\""))
        assertFalse(desktop.requestHeaders.containsKey("Save-Data"))

        val custom = builder.build(
            chromeMajorVersion = "134",
            settings = CoreWebViewSettings(
                userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_7) CustomBrowser/1.0",
                saveData = false,
            ),
        )
        assertEquals("Mozilla/5.0 (Macintosh; Intel Mac OS X 14_7) CustomBrowser/1.0", custom.userAgentString)
        assertEquals("?0", custom.requestHeaders["Sec-CH-UA-Mobile"])
        assertEquals("\"macOS\"", custom.requestHeaders["Sec-CH-UA-Platform"])
        assertTrue(custom.requestHeaders["Sec-CH-UA"].orEmpty().contains("v=\"134\""))
        assertFalse(custom.requestHeaders.containsKey("Save-Data"))
    }

    @Test
    fun build_saveDataEnabled_addsSaveDataOnHeader() {
        val resolved = builder.build(
            chromeMajorVersion = "131",
            settings = CoreWebViewSettings(saveData = true),
        )
        assertEquals("on", resolved.requestHeaders["Save-Data"])
        assertEquals("?1", resolved.requestHeaders["Sec-CH-UA-Mobile"])
    }
}
