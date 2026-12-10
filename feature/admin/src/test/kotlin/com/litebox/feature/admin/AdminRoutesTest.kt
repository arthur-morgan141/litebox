package com.litebox.feature.admin

import com.litebox.core.model.AdminDestination
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class AdminRoutesTest {
    @Test
    fun toAdminRoute_all14DestinationsMapBijectively() {
        assertEquals(14, AdminDestination.entries.size)

        val expectedByDestination = mapOf(
            AdminDestination.HOME to AdminRoute.Home,
            AdminDestination.CREATE_LITE_APP to AdminRoute.CreateLiteApp(),
            AdminDestination.LITE_APPS_LIBRARY to AdminRoute.LiteAppsLibrary,
            AdminDestination.MAIN_SETTINGS to AdminRoute.MainSettings,
            AdminDestination.LITE_APPS_SETTINGS to AdminRoute.LiteAppsSettings,
            AdminDestination.SANDBOX_SETTINGS to AdminRoute.SandboxSettings,
            AdminDestination.PRIVACY_SETTINGS to AdminRoute.PrivacySettings,
            AdminDestination.CONTENT_BLOCKER_SETTINGS to AdminRoute.ContentBlockerSettings,
            AdminDestination.TAGS_SETTINGS to AdminRoute.TagsSettings,
            AdminDestination.USER_SCRIPTS_SETTINGS to AdminRoute.UserScriptsSettings,
            AdminDestination.USER_SCRIPT_LIBRARY to AdminRoute.UserScriptLibrary,
            AdminDestination.ABOUT_SETTINGS to AdminRoute.AboutSettings,
            AdminDestination.DEBUG to AdminRoute.Debug,
            AdminDestination.MATERIAL_YOU_COLORS to AdminRoute.MaterialYouColors,
        )

        assertEquals(AdminDestination.entries.toSet(), expectedByDestination.keys)

        val mappedRoutes = AdminDestination.entries.map { destination ->
            val route = destination.toAdminRoute()
            assertEquals(expectedByDestination[destination], route)
            route
        }
        assertEquals(14, mappedRoutes.toSet().size)
    }

    @Test
    fun adminRoute_createLiteAppAndAllRoutesRoundTripViaJson() {
        val routes: List<AdminRoute> = listOf(
            AdminRoute.Home,
            AdminRoute.CreateLiteApp(),
            AdminRoute.CreateLiteApp(
                prefillName = "Encyclopedia",
                prefillUrl = "https://en.wikipedia.org/",
                prefillThemeColorHex = "#3366CC",
                prefillSearchUrl = "https://en.wikipedia.org/w/index.php?search=%s",
                prefillFeedUrl = "https://en.wikipedia.org/w/api.php?action=featuredfeed",
            ),
            AdminRoute.LiteAppsLibrary,
            AdminRoute.MainSettings,
            AdminRoute.LiteAppsSettings,
            AdminRoute.SandboxSettings,
            AdminRoute.PrivacySettings,
            AdminRoute.ContentBlockerSettings,
            AdminRoute.TagsSettings,
            AdminRoute.UserScriptsSettings,
            AdminRoute.TextFileEditor("night.user.js"),
            AdminRoute.UserScriptLibrary,
            AdminRoute.AboutSettings,
            AdminRoute.Debug,
            AdminRoute.MaterialYouColors,
        )

        routes.forEach { route ->
            val encoded = Json.encodeToString(route)
            val decoded = Json.decodeFromString<AdminRoute>(encoded)
            assertEquals(route, decoded)
        }
    }

    @Test
    fun adminToastKey_includesAllUserScriptsAndBackupKeys() {
        val expectedNewKeys = setOf(
            AdminToastKey.USERSCRIPT_CREATED,
            AdminToastKey.USERSCRIPT_SAVED,
            AdminToastKey.USERSCRIPT_IMPORTED,
            AdminToastKey.USERSCRIPT_INSTALLED,
            AdminToastKey.USERSCRIPT_DELETED,
            AdminToastKey.USERSCRIPT_ASSIGNMENTS_SAVED,
            AdminToastKey.USERSCRIPT_INCOMPATIBLE,
            AdminToastKey.USERSCRIPT_READ_FAILED,
            AdminToastKey.BACKUP_EXPORTED,
            AdminToastKey.BACKUP_BATCH_EXPORTED,
            AdminToastKey.BACKUP_EXPORT_FAILED,
            AdminToastKey.BACKUP_RESTORED,
            AdminToastKey.BACKUP_RESTORE_FAILED,
        )
        assertEquals(13, expectedNewKeys.size)
        assertEquals(47, AdminToastKey.entries.size)
    }

    @Test
    fun resolveInitialDestination_handlesCaseWhitespaceNullAndUnknownSafely() {
        for (destination in AdminDestination.entries) {
            assertEquals(destination, resolveInitialDestination(destination.wireValue))
            assertEquals(destination, resolveInitialDestination("  ${destination.wireValue.uppercase()}  "))
        }

        assertEquals(AdminDestination.SANDBOX_SETTINGS, resolveInitialDestination("Sandbox_Settings"))
        assertEquals(AdminDestination.HOME, resolveInitialDestination(null))
        assertEquals(AdminDestination.HOME, resolveInitialDestination(""))
        assertEquals(AdminDestination.HOME, resolveInitialDestination("   "))
        assertEquals(AdminDestination.HOME, resolveInitialDestination("unknown_destination"))
    }
}
