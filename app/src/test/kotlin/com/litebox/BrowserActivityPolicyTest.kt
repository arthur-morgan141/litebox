package com.litebox

import com.litebox.core.model.AdminDestination
import com.litebox.core.model.Sandbox
import com.litebox.core.model.SandboxPalette
import com.litebox.feature.browser.BrowserToastKey
import com.litebox.feature.browser.R as BrowserR
import com.litebox.feature.browser.settings.SettingsToastKey
import com.litebox.workers.SyncOutcome
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserActivityPolicyTest {
    @Test
    fun drawerLockAndPullToRefreshPolicies_enforceGesturesSavedStatePopupAndRoute() {
        val booleans = listOf(false, true)

        for (gesturesEnabled in booleans) {
            for (hasSavedLiteApp in booleans) {
                for (isOnWebRoute in booleans) {
                    val expectedStart = gesturesEnabled && hasSavedLiteApp && isOnWebRoute
                    assertEquals(
                        "Start drawer mismatch for gestures=$gesturesEnabled, saved=$hasSavedLiteApp, web=$isOnWebRoute",
                        expectedStart,
                        BrowserActivity.shouldEnableStartDrawer(
                            gesturesEnabled = gesturesEnabled,
                            hasSavedLiteApp = hasSavedLiteApp,
                            isOnWebRoute = isOnWebRoute,
                        ),
                    )
                }
            }
        }

        assertFalse(BrowserActivity.shouldEnableStartDrawer(gesturesEnabled = true, hasSavedLiteApp = false, isOnWebRoute = true))
        assertFalse(BrowserActivity.shouldEnableStartDrawer(gesturesEnabled = false, hasSavedLiteApp = true, isOnWebRoute = true))
        assertFalse(BrowserActivity.shouldEnableStartDrawer(gesturesEnabled = true, hasSavedLiteApp = true, isOnWebRoute = false))
        assertTrue(BrowserActivity.shouldEnableStartDrawer(gesturesEnabled = true, hasSavedLiteApp = true, isOnWebRoute = true))

        for (gesturesEnabled in booleans) {
            for (isOnWebRoute in booleans) {
                val expectedEnd = gesturesEnabled && isOnWebRoute
                assertEquals(
                    "End drawer mismatch for gestures=$gesturesEnabled, web=$isOnWebRoute",
                    expectedEnd,
                    BrowserActivity.shouldEnableEndDrawer(
                        gesturesEnabled = gesturesEnabled,
                        isOnWebRoute = isOnWebRoute,
                    ),
                )
            }
        }

        for (pullToRefresh in booleans) {
            for (popupVisible in booleans) {
                for (html5Fullscreen in booleans) {
                    for (isOnWebRoute in booleans) {
                        val expectedPtr = pullToRefresh && !popupVisible && !html5Fullscreen && isOnWebRoute
                        assertEquals(
                            "PTR mismatch for ptr=$pullToRefresh, popup=$popupVisible, fs=$html5Fullscreen, web=$isOnWebRoute",
                            expectedPtr,
                            BrowserActivity.shouldEnablePullToRefresh(
                                pullToRefreshSetting = pullToRefresh,
                                popupVisible = popupVisible,
                                html5Fullscreen = html5Fullscreen,
                                isOnWebRoute = isOnWebRoute,
                            ),
                        )
                    }
                }
            }
        }
    }

    @Test
    fun immersiveAndSystemBarContrastPolicies_resolveFullscreenAndStatusBarIcons() {
        assertFalse(BrowserActivity.shouldUseImmersiveFullscreen(html5Fullscreen = false, settingsFullScreen = false))
        assertTrue(BrowserActivity.shouldUseImmersiveFullscreen(html5Fullscreen = true, settingsFullScreen = false))
        assertTrue(BrowserActivity.shouldUseImmersiveFullscreen(html5Fullscreen = false, settingsFullScreen = true))
        assertTrue(BrowserActivity.shouldUseImmersiveFullscreen(html5Fullscreen = true, settingsFullScreen = true))

        val yellowToolbarArgb = requireNotNull(SandboxPalette.colorArgb(Sandbox.YELLOW))
        val purpleToolbarArgb = requireNotNull(SandboxPalette.colorArgb(Sandbox.PURPLE))
        assertTrue(BrowserActivity.isLightSystemBarInk(yellowToolbarArgb))
        assertFalse(BrowserActivity.isLightSystemBarInk(purpleToolbarArgb))
        assertFalse(BrowserActivity.isLightSystemBarInk(0xFF202124.toInt()))
        assertTrue(BrowserActivity.isLightSystemBarInk(0xFFFFFFFF.toInt()))

        assertEquals(
            0xFF202124.toInt(),
            BrowserActivity.resolveBrowserToolbarArgb(
                isIncognito = true,
                hasSavedLiteApp = true,
                themeColorHex = "#FFEB3B",
                defaultSurfaceArgb = 0xFF112233.toInt(),
            ),
        )
        assertEquals(
            0xFF112233.toInt(),
            BrowserActivity.resolveBrowserToolbarArgb(
                isIncognito = false,
                hasSavedLiteApp = false,
                themeColorHex = null,
                defaultSurfaceArgb = 0xFF112233.toInt(),
            ),
        )
        assertEquals(
            SandboxPalette.parseThemeColorOrDefault("#FFEB3B"),
            BrowserActivity.resolveBrowserToolbarArgb(
                isIncognito = false,
                hasSavedLiteApp = true,
                themeColorHex = "#FFEB3B",
                defaultSurfaceArgb = 0xFF112233.toInt(),
            ),
        )

        assertFalse(BrowserActivity.shouldClearPopupIncognitoStorage())
    }

    @Test
    fun toastMappingAndIncognitoGuards_coverAllKeysAndBlockUnsafeOperations() = runTest {
        for (key in BrowserToastKey.entries) {
            val withArg = BrowserActivity.toastStringRes(key = key, hasFormatArg = true)
            val withoutArg = BrowserActivity.toastStringRes(key = key, hasFormatArg = false)
            assertNotEquals(0, withArg)
            assertNotEquals(0, withoutArg)
        }
        assertEquals(
            BrowserR.string.toast_userscript_installed,
            BrowserActivity.toastStringRes(BrowserToastKey.USERSCRIPT_INSTALLED, hasFormatArg = true),
        )
        assertEquals(
            BrowserR.string.toast_userscript_installed_generic,
            BrowserActivity.toastStringRes(BrowserToastKey.USERSCRIPT_INSTALLED, hasFormatArg = false),
        )

        var invoked = false
        val incognitoFontResult = BrowserActivity.downloadBundledFontsGuarded(isIncognito = true) {
            invoked = true
            SyncOutcome.Success
        }
        assertTrue(incognitoFontResult.isFailure)
        assertFalse(invoked)

        val normalSuccess = BrowserActivity.downloadBundledFontsGuarded(isIncognito = false) {
            invoked = true
            SyncOutcome.Success
        }
        assertTrue(normalSuccess.isSuccess)
        assertTrue(invoked)

        val normalSkippedFresh = BrowserActivity.downloadBundledFontsGuarded(isIncognito = false) {
            SyncOutcome.SkippedFresh
        }
        assertTrue(normalSkippedFresh.isSuccess)

        val normalRetry = BrowserActivity.downloadBundledFontsGuarded(isIncognito = false) {
            SyncOutcome.Retry("offline")
        }
        assertTrue(normalRetry.isFailure)

        val normalFailure = BrowserActivity.downloadBundledFontsGuarded(isIncognito = false) {
            SyncOutcome.Failure("invalid manifest")
        }
        assertTrue(normalFailure.isFailure)

        assertTrue(BrowserActivity.isUserScriptUrl("https://greasyfork.org/scripts/123/demo.user.js?v=2#top"))
        assertTrue(BrowserActivity.isUserScriptUrl("http://127.0.0.1:8080/helper.USER.JS"))
        assertFalse(BrowserActivity.isUserScriptUrl("https://example.com/bundle.js"))
        assertFalse(BrowserActivity.isUserScriptUrl("javascript:alert('demo.user.js')"))
        assertFalse(BrowserActivity.isUserScriptUrl("file:///sdcard/demo.user.js"))
    }

    @Test
    fun settingsToastStringRes_coversAllKeysAndFormatsArg() {
        for (key in SettingsToastKey.entries) {
            val withArg = BrowserActivity.settingsToastStringRes(key = key, hasFormatArg = true)
            val withoutArg = BrowserActivity.settingsToastStringRes(key = key, hasFormatArg = false)
            assertNotEquals(0, withArg)
            assertNotEquals(0, withoutArg)
        }
        assertEquals(
            BrowserR.string.settings_toast_tag_added_named,
            BrowserActivity.settingsToastStringRes(SettingsToastKey.TAG_ADDED, hasFormatArg = true),
        )
        assertEquals(
            BrowserR.string.settings_toast_tag_added,
            BrowserActivity.settingsToastStringRes(SettingsToastKey.TAG_ADDED, hasFormatArg = false),
        )
        assertEquals(
            BrowserR.string.settings_toast_hex_copied_value,
            BrowserActivity.settingsToastStringRes(SettingsToastKey.HEX_COPIED, hasFormatArg = true),
        )
        assertEquals(
            BrowserR.string.settings_toast_hex_copied,
            BrowserActivity.settingsToastStringRes(SettingsToastKey.HEX_COPIED, hasFormatArg = false),
        )
    }

    @Test
    fun syncOutcomeToResult_mapsSuccessAndErrorsCleanly() {
        assertTrue(BrowserActivity.syncOutcomeToResult(SyncOutcome.Success).isSuccess)
        assertTrue(BrowserActivity.syncOutcomeToResult(SyncOutcome.SkippedFresh).isSuccess)

        val retryResult = BrowserActivity.syncOutcomeToResult(SyncOutcome.Retry("offline"))
        assertTrue(retryResult.isFailure)
        assertEquals("offline", retryResult.exceptionOrNull()?.message)

        val failureResult = BrowserActivity.syncOutcomeToResult(SyncOutcome.Failure("invalid catalog"))
        assertTrue(failureResult.isFailure)
        assertEquals("invalid catalog", failureResult.exceptionOrNull()?.message)
    }

    @Test
    fun taskPrimaryColor_resolvesConsistentlyViaResolveBrowserToolbarArgb() {
        val defaultSurface = 0x11223344

        val incognitoToolbar = BrowserActivity.resolveBrowserToolbarArgb(
            isIncognito = true,
            hasSavedLiteApp = true,
            themeColorHex = "#FFEB3B",
            defaultSurfaceArgb = defaultSurface,
        )
        assertEquals(
            0xFF202124.toInt(),
            BrowserActivity.resolveTaskPrimaryColor(incognitoToolbar),
        )

        val customHexToolbar = BrowserActivity.resolveBrowserToolbarArgb(
            isIncognito = false,
            hasSavedLiteApp = true,
            themeColorHex = "#EB5757",
            defaultSurfaceArgb = defaultSurface,
        )
        assertEquals(
            0xFFEB5757.toInt(),
            BrowserActivity.resolveTaskPrimaryColor(customHexToolbar),
        )

        val defaultToolbar = BrowserActivity.resolveBrowserToolbarArgb(
            isIncognito = false,
            hasSavedLiteApp = false,
            themeColorHex = null,
            defaultSurfaceArgb = defaultSurface,
        )
        assertEquals(
            0xFF223344.toInt(),
            BrowserActivity.resolveTaskPrimaryColor(defaultToolbar),
        )
    }

    @Test
    fun moreSettingsIntentExtra_targetsMainSettingsDestination() {
        assertEquals(AdminDestination.MAIN_SETTINGS.wireValue, BrowserActivity.MORE_SETTINGS_DESTINATION)
    }
}
