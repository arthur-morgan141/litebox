package com.litebox.feature.browser.navigation

import com.litebox.core.model.EndpointRole
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserRoutesTest {
    @Test
    fun isSettingsRoute_distinguishesWebAndReaderFromAll9SettingsRoutes() {
        assertFalse(BrowserRoute.Web.isSettingsRoute)
        assertFalse(BrowserRoute.Reader("https://a.test").isSettingsRoute)

        val settingsRoutes = listOf(
            BrowserRoute.MainSettings,
            BrowserRoute.BehaviorSettings,
            BrowserRoute.PrivacySettings,
            BrowserRoute.ThemeSettings,
            BrowserRoute.UserAgentSettings,
            BrowserRoute.TagsSettings,
            BrowserRoute.EndpointsSettings(EndpointRole.MONITOR),
            BrowserRoute.ContentBlockerSettings,
            BrowserRoute.MaterialYouColors,
        )

        assertEquals(9, settingsRoutes.size)
        settingsRoutes.forEach { route ->
            assertTrue("Expected $route to be a settings route", route.isSettingsRoute)
        }

        val feedRoute: BrowserRoute = BrowserRoute.EndpointsSettings(EndpointRole.FEED)
        val encoded = Json.encodeToString(feedRoute)
        val decoded = Json.decodeFromString<BrowserRoute>(encoded)
        assertEquals(feedRoute, decoded)
        assertTrue(decoded.isSettingsRoute)
    }
}
