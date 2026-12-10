package com.litebox.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class RoutingContractsTest {
    @Test
    fun fromWireValue_knownAndUnknownValues_mapsOrDefaultsToWeb() {
        assertEquals(BrowserDestination.WEB, BrowserDestination.fromWireValue("web"))
        assertEquals(BrowserDestination.READER, BrowserDestination.fromWireValue("reader"))
        assertEquals(BrowserDestination.LITE_APP_SETTINGS, BrowserDestination.fromWireValue("lite_app_settings"))
        assertEquals(BrowserDestination.WEB, BrowserDestination.fromWireValue(null))
        assertEquals(BrowserDestination.WEB, BrowserDestination.fromWireValue("unknown"))

        assertEquals("key", LaunchIntentExtras.EXTRA_LITE_APP_KEY)
        assertEquals("url", LaunchIntentExtras.EXTRA_URL)
        assertEquals("page", LaunchIntentExtras.EXTRA_PAGE)
        assertEquals("destination", LaunchIntentExtras.EXTRA_DESTINATION)
        assertEquals("destination_id", LaunchIntentExtras.EXTRA_DESTINATION_ID)

        val defaultReq = LiteAppLaunchRequest()
        assertNull(defaultReq.liteAppKey)
        assertNull(defaultReq.url)
        assertEquals(BrowserDestination.WEB, defaultReq.destination)
        assertFalse(defaultReq.forceIncognito)
    }

    @Test
    fun adminDestination_all14WireValuesAndUnknown_mapsOrDefaultsToHome() {
        val expectedByWire = mapOf(
            "home" to AdminDestination.HOME,
            "create_lite_app" to AdminDestination.CREATE_LITE_APP,
            "lite_apps_library" to AdminDestination.LITE_APPS_LIBRARY,
            "main_settings" to AdminDestination.MAIN_SETTINGS,
            "lite_apps_settings" to AdminDestination.LITE_APPS_SETTINGS,
            "sandbox_settings" to AdminDestination.SANDBOX_SETTINGS,
            "privacy_settings" to AdminDestination.PRIVACY_SETTINGS,
            "content_blocker_settings" to AdminDestination.CONTENT_BLOCKER_SETTINGS,
            "tags_settings" to AdminDestination.TAGS_SETTINGS,
            "user_scripts_settings" to AdminDestination.USER_SCRIPTS_SETTINGS,
            "user_script_library" to AdminDestination.USER_SCRIPT_LIBRARY,
            "about_settings" to AdminDestination.ABOUT_SETTINGS,
            "debug" to AdminDestination.DEBUG,
            "material_you_colors" to AdminDestination.MATERIAL_YOU_COLORS,
        )

        assertEquals(14, AdminDestination.entries.size)
        for ((wire, expected) in expectedByWire) {
            assertEquals(wire, expected.wireValue)
            assertEquals(expected, AdminDestination.fromWireValue(wire))
            assertEquals(expected, AdminDestination.fromWireValue("  ${wire.uppercase()}  "))
        }

        assertEquals(AdminDestination.MAIN_SETTINGS, AdminDestination.fromWireValue(" MAIN_SETTINGS "))
        assertEquals(AdminDestination.HOME, AdminDestination.fromWireValue(null))
        assertEquals(AdminDestination.HOME, AdminDestination.fromWireValue(""))
        assertEquals(AdminDestination.HOME, AdminDestination.fromWireValue("unknown"))
    }

    @Test
    fun liteAppsSortOrder_allWireValuesAndUnknown_mapsOrDefaultsToManual() {
        assertEquals(3, LiteAppsSortOrder.entries.size)
        assertEquals("manual", LiteAppsSortOrder.MANUAL.wireValue)
        assertEquals("alphabetical", LiteAppsSortOrder.ALPHABETICAL.wireValue)
        assertEquals("sandbox", LiteAppsSortOrder.SANDBOX.wireValue)

        assertEquals(LiteAppsSortOrder.MANUAL, LiteAppsSortOrder.fromWireValue("manual"))
        assertEquals(LiteAppsSortOrder.ALPHABETICAL, LiteAppsSortOrder.fromWireValue(" ALPHABETICAL "))
        assertEquals(LiteAppsSortOrder.SANDBOX, LiteAppsSortOrder.fromWireValue("SaNdBoX"))
        assertEquals(LiteAppsSortOrder.MANUAL, LiteAppsSortOrder.fromWireValue(null))
        assertEquals(LiteAppsSortOrder.MANUAL, LiteAppsSortOrder.fromWireValue("unknown"))
    }
}
