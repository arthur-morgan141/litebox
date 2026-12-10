package com.litebox.core.model

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreWebViewSettingsTest {
    @OptIn(ExperimentalSerializationApi::class)
    private val json = Json {
        prettyPrint = false
        ignoreUnknownKeys = true
        isLenient = true
        decodeEnumsCaseInsensitive = true
        encodeDefaults = false
    }

    @Test
    fun coreWebViewSettings_defaults_matchExpected16Fields() {
        val settings = CoreWebViewSettings()

        assertEquals(DayNightMode.SYSTEM, settings.dayNightMode)
        assertTrue(settings.allowDarkening)
        assertTrue(settings.loadImages)
        assertEquals(CoreWebViewSettings.USER_AGENT_MOBILE, settings.userAgent)
        assertEquals("mobile", settings.userAgent)
        assertEquals("desktop", CoreWebViewSettings.USER_AGENT_DESKTOP)
        assertEquals(100, settings.textZoom)
        assertFalse(settings.saveData)
        assertTrue(settings.javascript)
        assertTrue(settings.blockMalware)
        assertFalse(settings.blockPopups)
        assertFalse(settings.blockThirdPartyCookies)
        assertTrue(settings.allowAppLaunches)
        assertTrue(settings.allowAppInstalls)
        assertFalse(settings.fullScreen)
        assertFalse(settings.frameless)
        assertFalse(settings.pullToRefresh)
        assertEquals(OpenLinksMode.IN_APP, settings.openLinks)
    }

    @Test
    fun coreWebViewSettings_jsonRoundtripAndLegacyEmptyOpenLinks_preservesFields() {
        val custom = CoreWebViewSettings(
            dayNightMode = DayNightMode.NIGHT,
            allowDarkening = false,
            loadImages = false,
            userAgent = CoreWebViewSettings.USER_AGENT_DESKTOP,
            textZoom = 125,
            saveData = true,
            javascript = false,
            blockMalware = false,
            blockPopups = true,
            blockThirdPartyCookies = true,
            allowAppLaunches = false,
            allowAppInstalls = false,
            fullScreen = true,
            frameless = true,
            pullToRefresh = true,
            openLinks = OpenLinksMode.BROWSER,
        )

        val encoded = json.encodeToString(custom)
        assertTrue(encoded.contains("\"day_night_mode\":\"night\""))
        assertTrue(encoded.contains("\"allow_darkening\":false"))
        assertTrue(encoded.contains("\"load_images\":false"))
        assertTrue(encoded.contains("\"user_agent\":\"desktop\""))
        assertTrue(encoded.contains("\"text_zoom\":125"))
        assertTrue(encoded.contains("\"save_data\":true"))
        assertTrue(encoded.contains("\"javascript\":false"))
        assertTrue(encoded.contains("\"block_malware\":false"))
        assertTrue(encoded.contains("\"block_popups\":true"))
        assertTrue(encoded.contains("\"block_third_party_cookies\":true"))
        assertTrue(encoded.contains("\"allow_app_launches\":false"))
        assertTrue(encoded.contains("\"allow_app_installs\":false"))
        assertTrue(encoded.contains("\"full_screen\":true"))
        assertTrue(encoded.contains("\"frameless\":true"))
        assertTrue(encoded.contains("\"pull_to_refresh\":true"))
        assertTrue(encoded.contains("\"open_links\":\"browser\""))

        val decoded = json.decodeFromString<CoreWebViewSettings>(encoded)
        assertEquals(custom, decoded)

        val legacyDecoded = json.decodeFromString<CoreWebViewSettings>("""{"open_links":""}""")
        assertEquals(OpenLinksMode.IN_APP, legacyDecoded.openLinks)

        val browserDecoded = json.decodeFromString<CoreWebViewSettings>("""{"open_links":"browser"}""")
        assertEquals(OpenLinksMode.BROWSER, browserDecoded.openLinks)
    }

    @Test
    fun permissionsAndManifest_jsonRoundtrip_preservesValues() {
        val defaults = Permissions()
        assertEquals(PermissionState.UNKNOWN, defaults.location)
        assertEquals(PermissionState.UNKNOWN, defaults.files)
        assertEquals(PermissionState.UNKNOWN, defaults.cameraMic)

        val customPermissions = Permissions(
            location = PermissionState.GRANTED,
            files = PermissionState.DENIED,
            cameraMic = PermissionState.GRANTED,
        )
        val encodedPermissions = json.encodeToString(customPermissions)
        assertTrue(encodedPermissions.contains("\"camera_mic\""))
        assertEquals(customPermissions, json.decodeFromString<Permissions>(encodedPermissions))

        val scriptRef = UserScriptRef(fileName = "dark-mode.user.js")
        val encodedScriptRef = json.encodeToString(scriptRef)
        assertTrue(encodedScriptRef.contains("\"file_name\":\"dark-mode.user.js\""))
        assertEquals(scriptRef, json.decodeFromString<UserScriptRef>(encodedScriptRef))

        val manifest = LiteBoxManifest(
            manifestVersion = 5,
            key = "example.com-a1b2c3d4",
            name = "Example App",
            startUrl = "https://example.com/",
            sandbox = "sandbox.blue",
            themeColor = "#336699",
            displayOrder = 2,
            icons = listOf(ManifestIcon(src = "icon.png", sizes = "192x192", type = "image/png")),
            tags = listOf("News", "Tech"),
            display = "standalone",
            userScripts = setOf(scriptRef),
            settings = CoreWebViewSettings(dayNightMode = DayNightMode.DAY),
            permissions = customPermissions,
            bookmarks = listOf(ManifestEndpoint(name = "Home", url = "https://example.com/home", displayOrder = 0)),
            feeds = listOf(ManifestEndpoint(name = "RSS", url = "https://example.com/feed.xml", enabled = true)),
            monitors = listOf(ManifestEndpoint(name = "Main", url = "https://example.com/", selector = "main")),
            search = listOf(ManifestEndpoint(name = "Search", url = "https://example.com/search?q=%s")),
            share = listOf(ManifestEndpoint(name = "Share", url = "https://example.com/share?u=%s")),
        )

        val encodedManifest = json.encodeToString(manifest)
        assertTrue(encodedManifest.contains("\"manifest_version\":5"))
        assertTrue(encodedManifest.contains("\"start_url\":\"https://example.com/\""))
        assertTrue(encodedManifest.contains("\"theme_color\":\"#336699\""))
        assertTrue(encodedManifest.contains("\"display_order\":2"))
        assertTrue(encodedManifest.contains("\"user_scripts\""))
        assertEquals(manifest, json.decodeFromString<LiteBoxManifest>(encodedManifest))
    }
}
