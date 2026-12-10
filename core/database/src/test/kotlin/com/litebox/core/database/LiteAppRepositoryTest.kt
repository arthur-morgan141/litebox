package com.litebox.core.database

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.litebox.core.database.litebox.LiteBoxDatabase
import com.litebox.core.model.CoreWebViewSettings
import com.litebox.core.model.DEFAULT_LITE_APP_KEY
import com.litebox.core.model.DayNightMode
import com.litebox.core.model.Endpoint
import com.litebox.core.model.EndpointRole
import com.litebox.core.model.LiteApp
import com.litebox.core.model.OpenLinksMode
import com.litebox.core.model.PendingUrlAction
import com.litebox.core.model.PermissionState
import com.litebox.core.model.Permissions
import com.litebox.core.model.Sandbox
import com.litebox.core.model.SandboxMetadata
import com.litebox.core.model.UserScriptRef
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LiteAppRepositoryTest {
    private val testDispatcher = StandardTestDispatcher()
    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: LiteBoxDatabase
    private lateinit var repository: LiteAppRepository

    @Before
    fun setUp() {
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        LiteBoxDatabase.Schema.create(driver)
        driver.execute(null, "PRAGMA foreign_keys = ON", 0)
        database = DatabaseFactory.createLiteBoxDatabase(driver)
        repository = LiteAppRepository(database, driver, testDispatcher)
    }

    @After
    fun tearDown() {
        driver.close()
    }

    @Test
    fun upsertLiteApp_existingKeyWithChildren_preservesEndpointsTagsAndUserScripts() = runTest(testDispatcher) {
        val initial = LiteApp(
            key = "news-app",
            name = "News",
            startUrl = "https://news.example/",
            sandbox = Sandbox.BLUE.suffix,
            themeColorHex = "#112233",
            displayOrder = 1L,
            priority = 10L,
        )
        repository.upsertLiteApp(initial)

        repository.insertEndpoint(
            Endpoint(
                liteAppKey = "news-app",
                role = EndpointRole.BOOKMARK,
                url = "https://news.example/world",
                enabled = true,
                name = "World",
                displayOrder = 0L,
            )
        )
        repository.insertTag("Reading", displayOrder = 1L)
        val tag = repository.getAllTags().single { it.name == "Reading" }
        repository.addTagToLiteApp("news-app", tag.id)
        val scriptRef = UserScriptRef("reader-fix.user.js")
        repository.addUserScriptToLiteApp("news-app", scriptRef)

        val updated = initial.copy(
            name = "News Updated",
            startUrl = "https://news.example/home",
            sandbox = Sandbox.GREEN.suffix,
            themeColorHex = "#445566",
            displayOrder = 2L,
            priority = 20L,
        )
        repository.upsertLiteApp(updated)

        val stored = repository.getByKey("news-app")
        assertNotNull(stored)
        assertEquals("News Updated", stored?.name)
        assertEquals("https://news.example/home", stored?.startUrl)
        assertEquals(Sandbox.GREEN.suffix, stored?.sandbox)
        assertEquals(1, repository.getAllEndpoints("news-app").size)
        assertEquals(listOf("Reading"), repository.getTagNamesForLiteApp("news-app"))
        assertEquals(listOf(scriptRef), repository.getUserScriptsForLiteApp("news-app"))
    }

    @Test
    fun deleteLiteAppByKey_withForeignKeysEnabled_cascadesChildRows() = runTest(testDispatcher) {
        repository.upsertLiteApp(
            LiteApp(
                key = "cascade-app",
                name = "Cascade",
                startUrl = "https://cascade.example/",
            )
        )
        repository.insertEndpoint(
            Endpoint(
                liteAppKey = "cascade-app",
                role = EndpointRole.FEED,
                url = "https://cascade.example/rss.xml",
                enabled = true,
                name = "RSS",
            )
        )
        repository.insertTag("TempTag")
        val tag = repository.getAllTags().single { it.name == "TempTag" }
        repository.addTagToLiteApp("cascade-app", tag.id)
        repository.addUserScriptToLiteApp("cascade-app", UserScriptRef("dark.user.js"))

        repository.deleteLiteAppByKey("cascade-app")

        assertNull(repository.getByKey("cascade-app"))
        assertTrue(repository.getAllEndpoints("cascade-app").isEmpty())
        assertTrue(repository.getTagNamesForLiteApp("cascade-app").isEmpty())
        assertTrue(repository.getUserScriptsForLiteApp("cascade-app").isEmpty())
    }

    @Test
    fun liteAppsForHome_withDefaultKeyRow_excludesDefaultAndSortsByDisplayOrder() = runTest(testDispatcher) {
        repository.upsertLiteApp(
            LiteApp(
                key = DEFAULT_LITE_APP_KEY,
                name = "Defaults",
                startUrl = "https://default.invalid/",
                displayOrder = -1L,
            )
        )
        repository.upsertLiteApp(
            LiteApp(
                key = "app-b",
                name = "Beta",
                startUrl = "https://beta.example/",
                sandbox = Sandbox.DEFAULT.suffix,
                displayOrder = 2L,
            )
        )
        repository.upsertLiteApp(
            LiteApp(
                key = "app-a",
                name = "Alpha",
                startUrl = "https://alpha.example/",
                sandbox = Sandbox.RED.suffix,
                displayOrder = 1L,
            )
        )

        val homeApps = repository.observeHomeLiteApps().first()
        assertEquals(listOf("app-a", "app-b"), homeApps.map { it.key })
        assertFalse(homeApps.any { it.key == DEFAULT_LITE_APP_KEY })

        val allApps = repository.getAllLiteApps()
        assertEquals(listOf("app-a", "app-b"), allApps.map { it.key })

        val defaultSandboxApps = repository.getLiteAppsInSandbox(Sandbox.DEFAULT)
        assertEquals(listOf("app-b"), defaultSandboxApps.map { it.key })
        assertFalse(defaultSandboxApps.any { it.key == DEFAULT_LITE_APP_KEY })
        assertNull(repository.getByStartUrl("https://default.invalid/"))

        val redSandboxApps = repository.getLiteAppsInSandbox(Sandbox.RED)
        assertEquals(listOf("app-a"), redSandboxApps.map { it.key })
        assertEquals("app-a", repository.getByStartUrl("https://alpha.example/")?.key)

        repository.updateDisplayOrder("app-b", 0L)
        repository.updateSandbox("app-b", Sandbox.RED)
        val reorderedHome = repository.observeHomeLiteApps().first()
        assertEquals(listOf("app-b", "app-a"), reorderedHome.map { it.key })
        assertEquals(2, repository.getLiteAppsInSandbox(Sandbox.RED).size)
    }

    @Test
    fun consumePendingUrl_existingPendingAction_returnsOnceThenNull() = runTest(testDispatcher) {
        val action = PendingUrlAction(
            liteAppKey = "mail-app",
            url = "https://mail.example/inbox/42",
            navigateToSettings = true,
        )
        repository.putPendingUrl(action)

        val consumedFirst = repository.consumePendingUrl("mail-app")
        val consumedSecond = repository.consumePendingUrl("mail-app")

        assertEquals(action, consumedFirst)
        assertNull(consumedSecond)
    }

    @Test
    fun settingsAndPermissions_jsonAdapters_roundtripAndUpdateCleanly() = runTest(testDispatcher) {
        assertEquals(CoreWebViewSettings(), repository.getSettings(DEFAULT_LITE_APP_KEY))
        assertEquals(Permissions(), repository.getPermissions(DEFAULT_LITE_APP_KEY))

        val customSettings = CoreWebViewSettings(
            dayNightMode = DayNightMode.NIGHT,
            allowDarkening = false,
            loadImages = false,
            userAgent = CoreWebViewSettings.USER_AGENT_DESKTOP,
            textZoom = 130,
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
        val customPermissions = Permissions(
            location = PermissionState.GRANTED,
            files = PermissionState.DENIED,
            cameraMic = PermissionState.GRANTED,
        )

        repository.upsertLiteApp(
            LiteApp(
                key = "custom-app",
                name = "Custom",
                startUrl = "https://custom.example/",
                settings = customSettings,
                permissions = customPermissions,
            )
        )

        assertEquals(customSettings, repository.getSettings("custom-app"))
        assertEquals(customPermissions, repository.getPermissions("custom-app"))

        val updatedSettings = customSettings.copy(textZoom = 90, openLinks = OpenLinksMode.IN_APP)
        val updatedPermissions = customPermissions.copy(files = PermissionState.GRANTED)
        repository.updateSettings("custom-app", updatedSettings)
        repository.updatePermissions("custom-app", updatedPermissions)

        assertEquals(updatedSettings, repository.getSettings("custom-app"))
        assertEquals(updatedPermissions, repository.getPermissions("custom-app"))

        repository.updateSettings(DEFAULT_LITE_APP_KEY, updatedSettings)
        assertEquals(updatedSettings, repository.getSettings(DEFAULT_LITE_APP_KEY))
    }

    @Test
    fun sandboxMetadataAndVacuum_roundtripAndExecuteOutsideTransaction() = runTest(testDispatcher) {
        val blueMeta = SandboxMetadata(
            sandbox = Sandbox.BLUE,
            label = "Work",
            enabled = true,
        )
        repository.upsertSandboxMetadata(blueMeta)
        repository.updateSandboxLabel(Sandbox.BLUE, "Work Account")
        repository.updateSandboxLabel(Sandbox.GREEN, "Personal")

        val metadataBySandbox = repository.getSandboxMetadata().associateBy { it.sandbox }
        assertEquals("Work Account", metadataBySandbox[Sandbox.BLUE]?.label)
        assertEquals(true, metadataBySandbox[Sandbox.BLUE]?.enabled)
        assertEquals("Personal", metadataBySandbox[Sandbox.GREEN]?.label)
        assertEquals(true, metadataBySandbox[Sandbox.GREEN]?.enabled)

        repository.vacuum()
    }

    @Test
    fun endpointsTagsAndUserScripts_crudOperations_updateToggleAndDeleteCleanly() = runTest(testDispatcher) {
        repository.upsertLiteApp(
            LiteApp(
                key = "crud-app",
                name = "CRUD App",
                startUrl = "https://crud.example/",
            )
        )
        repository.insertEndpoint(
            Endpoint(
                liteAppKey = "crud-app",
                role = EndpointRole.BOOKMARK,
                url = "https://crud.example/docs",
                enabled = true,
                name = "Docs",
                displayOrder = 1L,
            )
        )
        val inserted = repository.getEndpoints("crud-app", EndpointRole.BOOKMARK).single()
        repository.updateEndpoint(inserted.copy(name = "API Docs", url = "https://crud.example/api", displayOrder = 0L))
        repository.setEndpointEnabled(inserted.id, enabled = false)
        val updated = repository.getEndpoints("crud-app", EndpointRole.BOOKMARK).single()
        assertEquals("API Docs", updated.name)
        assertEquals("https://crud.example/api", updated.url)
        assertFalse(updated.enabled)
        repository.deleteEndpoint(inserted.id)
        assertTrue(repository.getEndpoints("crud-app", EndpointRole.BOOKMARK).isEmpty())

        repository.insertTag("TagA", displayOrder = 1L)
        repository.insertTag("TagB", displayOrder = 2L)
        val tags = repository.getAllTags()
        repository.addTagToLiteApp("crud-app", tags[0].id)
        repository.addTagToLiteApp("crud-app", tags[1].id)
        assertEquals(listOf("TagA", "TagB"), repository.getTagNamesForLiteApp("crud-app"))
        repository.removeTagFromLiteApp("crud-app", tags[0].id)
        assertEquals(listOf("TagB"), repository.getTagNamesForLiteApp("crud-app"))
        repository.deleteTag(tags[1].id)
        assertTrue(repository.getTagNamesForLiteApp("crud-app").isEmpty())

        val script = UserScriptRef("cleanup.user.js")
        repository.addUserScriptToLiteApp("crud-app", script)
        assertEquals(listOf(script), repository.getUserScriptsForLiteApp("crud-app"))
        repository.removeUserScriptFromLiteApp("crud-app", script)
        assertTrue(repository.getUserScriptsForLiteApp("crud-app").isEmpty())
    }

    @Test
    fun observeAllLiteApps_withDefaultRowAndMutations_emitsFullLiteAppsIncludingThemeColor() = runTest(testDispatcher) {
        repository.upsertLiteApp(
            LiteApp(
                key = DEFAULT_LITE_APP_KEY,
                name = "Defaults",
                startUrl = "https://default.invalid/",
                displayOrder = -1L,
            )
        )
        repository.upsertLiteApp(
            LiteApp(
                key = "app-b",
                name = "Beta",
                startUrl = "https://beta.example/",
                themeColorHex = "#112233",
                displayOrder = 2L,
            )
        )
        repository.upsertLiteApp(
            LiteApp(
                key = "app-a",
                name = "Alpha",
                startUrl = "https://alpha.example/",
                themeColorHex = "#445566",
                displayOrder = 1L,
            )
        )

        val observed = repository.observeAllLiteApps().first()
        assertEquals(listOf("app-a", "app-b"), observed.map { it.key })
        assertFalse(observed.any { it.key == DEFAULT_LITE_APP_KEY })
        assertEquals("#445566", observed[0].themeColorHex)
        assertEquals("#112233", observed[1].themeColorHex)
    }

    @Test
    fun tagWrappersAndReorder_persistOrderUpdatesAndAssignmentsAtomically() = runTest(testDispatcher) {
        repository.upsertLiteApp(
            LiteApp(
                key = "app-a",
                name = "Alpha",
                startUrl = "https://alpha.example/",
                displayOrder = 0L,
            ),
        )
        repository.upsertLiteApp(
            LiteApp(
                key = "app-b",
                name = "Beta",
                startUrl = "https://beta.example/",
                displayOrder = 1L,
            ),
        )
        repository.upsertLiteApp(
            LiteApp(
                key = "app-c",
                name = "Gamma",
                startUrl = "https://gamma.example/",
                displayOrder = 2L,
            ),
        )

        repository.insertTag("Work", displayOrder = 0L)
        repository.insertTag("News", displayOrder = 1L)
        val initialTags = repository.getAllTags()
        val workTag = initialTags.single { it.name == "Work" }
        val newsTag = initialTags.single { it.name == "News" }

        repository.updateTag(workTag.id, "Office", displayOrder = 5L)
        val afterUpdate = repository.getAllTags()
        assertEquals(listOf("News", "Office"), afterUpdate.map { it.name })
        assertEquals(5L, afterUpdate.single { it.id == workTag.id }.displayOrder)

        repository.addTagToLiteApp("app-b", workTag.id)
        repository.addTagToLiteApp("app-a", workTag.id)
        repository.addTagToLiteApp("app-a", newsTag.id)

        assertEquals(listOf("app-a", "app-b"), repository.getLiteAppKeysForTag(workTag.id))
        assertEquals(listOf("app-a"), repository.getLiteAppKeysForTag(newsTag.id))

        val tagMap = repository.getTagIdsByLiteApp()
        assertEquals(setOf(workTag.id, newsTag.id), tagMap["app-a"])
        assertEquals(setOf(workTag.id), tagMap["app-b"])
        assertNull(tagMap["app-c"])

        val updatedWorkTag = afterUpdate.single { it.id == workTag.id }
        val updatedNewsTag = afterUpdate.single { it.id == newsTag.id }
        repository.reorderTags(listOf(updatedWorkTag, updatedNewsTag))
        val reorderedTags = repository.getAllTags()
        assertEquals(listOf(workTag.id, newsTag.id), reorderedTags.map { it.id })
        assertEquals(listOf(0L, 1L), reorderedTags.map { it.displayOrder })

        repository.reorderLiteApps(listOf("app-c", "app-a", "app-b"))
        val reorderedApps = repository.getAllLiteApps()
        assertEquals(listOf("app-c", "app-a", "app-b"), reorderedApps.map { it.key })
        assertEquals(listOf(0L, 1L, 2L), reorderedApps.map { it.displayOrder })

        repository.updateSandboxLabel(Sandbox.BLUE, "Work Account")
        repository.setSandboxEnabled(Sandbox.BLUE, enabled = false)
        repository.setSandboxEnabled(Sandbox.RED, enabled = true)
        val sandboxByType = repository.getSandboxMetadata().associateBy { it.sandbox }
        assertEquals("Work Account", sandboxByType[Sandbox.BLUE]?.label)
        assertEquals(false, sandboxByType[Sandbox.BLUE]?.enabled)
        assertNull(sandboxByType[Sandbox.RED]?.label)
        assertEquals(true, sandboxByType[Sandbox.RED]?.enabled)

        assertEquals(0, repository.countAllEndpoints())
        repository.insertEndpoint(
            Endpoint(
                liteAppKey = "app-a",
                role = EndpointRole.BOOKMARK,
                url = "https://alpha.example/bm",
                enabled = true,
                name = "Bookmark",
            ),
        )
        repository.insertEndpoint(
            Endpoint(
                liteAppKey = "app-a",
                role = EndpointRole.FEED,
                url = "https://alpha.example/feed.xml",
                enabled = false,
                name = "Feed",
            ),
        )
        repository.insertEndpoint(
            Endpoint(
                liteAppKey = "app-b",
                role = EndpointRole.SEARCH,
                url = "https://beta.example/search?q=%s",
                enabled = true,
                name = "Search",
            ),
        )
        assertEquals(3, repository.countAllEndpoints())
    }

    @Test
    fun userScriptAttachmentsAndRemoveAll_tracksNonDefaultAppsAndDetachesEveryWhere() = runTest(testDispatcher) {
        repository.upsertLiteApp(
            LiteApp(
                key = DEFAULT_LITE_APP_KEY,
                name = "Defaults",
                startUrl = "",
            ),
        )
        repository.upsertLiteApp(
            LiteApp(
                key = "app-a",
                name = "Alpha",
                startUrl = "https://alpha.example/",
                displayOrder = 0L,
            ),
        )
        repository.upsertLiteApp(
            LiteApp(
                key = "app-b",
                name = "Beta",
                startUrl = "https://beta.example/",
                displayOrder = 1L,
            ),
        )
        repository.upsertLiteApp(
            LiteApp(
                key = "app-c",
                name = "Gamma",
                startUrl = "https://gamma.example/",
                displayOrder = 2L,
            ),
        )

        val darkScript = UserScriptRef("dark.user.js")
        val scrollScript = UserScriptRef("scroll.user.js")
        repository.addUserScriptToLiteApp(DEFAULT_LITE_APP_KEY, darkScript)
        repository.addUserScriptToLiteApp("app-a", darkScript)
        repository.addUserScriptToLiteApp("app-b", darkScript)
        repository.addUserScriptToLiteApp("app-b", scrollScript)

        val attachments = repository.getUserScriptAttachmentsByFileName()
        assertEquals(setOf("app-a", "app-b"), attachments["dark.user.js"])
        assertEquals(setOf("app-b"), attachments["scroll.user.js"])
        assertEquals(2, attachments.size)

        repository.removeUserScriptFromAllLiteApps(darkScript)

        assertTrue(repository.getUserScriptsForLiteApp(DEFAULT_LITE_APP_KEY).isEmpty())
        assertTrue(repository.getUserScriptsForLiteApp("app-a").isEmpty())
        assertEquals(listOf(scrollScript), repository.getUserScriptsForLiteApp("app-b"))
        assertEquals(mapOf("scroll.user.js" to setOf("app-b")), repository.getUserScriptAttachmentsByFileName())
    }

    @Test
    fun exportAndRestoreBundles_skipOverwriteNewTagsDisplayOrderAndDefaultRejection() = runTest(testDispatcher) {
        repository.upsertLiteApp(
            LiteApp(
                key = DEFAULT_LITE_APP_KEY,
                name = "Defaults",
                startUrl = "",
                displayOrder = 99L,
            ),
        )
        repository.upsertLiteApp(
            LiteApp(
                key = "app-1",
                name = "App One",
                startUrl = "https://one.example/",
                sandbox = Sandbox.BLUE.suffix,
                themeColorHex = "#112233",
                displayOrder = 2L,
                priority = 5L,
            ),
        )
        repository.insertEndpoint(
            Endpoint(
                liteAppKey = "app-1",
                role = EndpointRole.BOOKMARK,
                url = "https://one.example/docs",
                enabled = true,
                name = "Docs",
                displayOrder = 0L,
            ),
        )
        repository.insertTag("Work", displayOrder = 0L)
        repository.insertTag("News", displayOrder = 1L)
        val initialTags = repository.getAllTags()
        repository.addTagToLiteApp("app-1", initialTags.single { it.name == "Work" }.id)
        repository.addTagToLiteApp("app-1", initialTags.single { it.name == "News" }.id)
        repository.addUserScriptToLiteApp("app-1", UserScriptRef("alpha.user.js"))
        val pendingAction = PendingUrlAction(
            liteAppKey = "app-1",
            url = "https://one.example/pending",
            navigateToSettings = true,
        )
        repository.putPendingUrl(pendingAction)

        assertNull(repository.getLiteAppExportBundle(DEFAULT_LITE_APP_KEY))
        assertNull(repository.getLiteAppExportBundle("default"))
        assertNull(repository.getLiteAppExportBundle("missing-key"))

        val singleBundle = repository.getLiteAppExportBundle("app-1")
        assertNotNull(singleBundle)
        assertEquals("App One", singleBundle!!.liteApp.name)
        assertEquals(1, singleBundle.endpoints.size)
        assertEquals(listOf("Work", "News"), singleBundle.tagNames)
        assertEquals(listOf(UserScriptRef("alpha.user.js")), singleBundle.userScripts)

        val allBundles = repository.getAllLiteAppExportBundles()
        assertEquals(listOf("app-1"), allBundles.map { it.liteApp.key })

        for (badKey in listOf(DEFAULT_LITE_APP_KEY, "default", "", "../evil", ".hidden")) {
            var threw = false
            try {
                repository.restoreLiteAppBundle(
                    LiteAppRestoreBundle(
                        liteApp = LiteApp(key = badKey, name = "Invalid", startUrl = "https://bad.example/"),
                        endpoints = emptyList(),
                        tagNames = emptyList(),
                        userScripts = emptyList(),
                    ),
                    overwriteExisting = true,
                )
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected IllegalArgumentException for key '$badKey'", threw)
        }

        val originalId = repository.getByKey("app-1")!!.id
        val overwriteBundle = LiteAppRestoreBundle(
            liteApp = LiteApp(
                key = "app-1",
                name = "App One Restored",
                startUrl = "https://one.example/home",
                sandbox = Sandbox.GREEN.suffix,
                themeColorHex = "#445566",
                displayOrder = null,
                priority = 9L,
                settings = CoreWebViewSettings(textZoom = 125),
                permissions = Permissions(location = PermissionState.GRANTED),
            ),
            endpoints = listOf(
                Endpoint(
                    liteAppKey = "other-source-key",
                    role = EndpointRole.SEARCH,
                    url = "https://one.example/search?q=%s",
                    enabled = true,
                    name = "Search",
                    displayOrder = 0L,
                ),
            ),
            tagNames = listOf(" work ", "Reading", "reading"),
            userScripts = listOf(UserScriptRef("beta.user.js")),
        )

        // overwriteExisting = false skips conflict and preserves original app & children.
        assertFalse(repository.restoreLiteAppBundle(overwriteBundle, overwriteExisting = false))
        assertEquals("App One", repository.getByKey("app-1")?.name)
        assertEquals(listOf("Work", "News"), repository.getTagNamesForLiteApp("app-1"))
        assertEquals(listOf(UserScriptRef("alpha.user.js")), repository.getUserScriptsForLiteApp("app-1"))

        // overwriteExisting = true preserves _id, existing displayOrder (when null), and PendingUrl.
        assertTrue(repository.restoreLiteAppBundle(overwriteBundle, overwriteExisting = true))
        val restoredOne = repository.getByKey("app-1")!!
        assertEquals(originalId, restoredOne.id)
        assertEquals("App One Restored", restoredOne.name)
        assertEquals("https://one.example/home", restoredOne.startUrl)
        assertEquals(Sandbox.GREEN.suffix, restoredOne.sandbox)
        assertEquals(2L, restoredOne.displayOrder)
        assertEquals(125, restoredOne.settings.textZoom)
        assertEquals(PermissionState.GRANTED, restoredOne.permissions.location)
        assertEquals(pendingAction, repository.consumePendingUrl("app-1"))

        val restoredEndpoints = repository.getAllEndpoints("app-1")
        assertEquals(1, restoredEndpoints.size)
        assertEquals("app-1", restoredEndpoints.single().liteAppKey)
        assertEquals(EndpointRole.SEARCH, restoredEndpoints.single().role)
        assertEquals(listOf("Work", "Reading"), repository.getTagNamesForLiteApp("app-1"))
        assertEquals(listOf(UserScriptRef("beta.user.js")), repository.getUserScriptsForLiteApp("app-1"))

        // New insert with displayOrder == null gets (max existing non-DEFAULT 2L) + 1L = 3L.
        val newBundle = LiteAppRestoreBundle(
            liteApp = LiteApp(
                key = "app-2",
                name = "App Two",
                startUrl = "https://two.example/",
                displayOrder = null,
            ),
            endpoints = listOf(
                Endpoint(
                    liteAppKey = "app-2",
                    role = EndpointRole.FEED,
                    url = "https://two.example/rss.xml",
                    enabled = true,
                    name = "Feed",
                    displayOrder = 0L,
                ),
            ),
            tagNames = listOf("Tech", "reading"),
            userScripts = emptyList(),
        )
        assertTrue(repository.restoreLiteAppBundle(newBundle, overwriteExisting = false))
        val insertedTwo = repository.getByKey("app-2")!!
        assertEquals(3L, insertedTwo.displayOrder)
        assertEquals(listOf("Reading", "Tech"), repository.getTagNamesForLiteApp("app-2"))

        val tagsAfterRestore = repository.getAllTags().associateBy { it.name }
        assertEquals(0L, tagsAfterRestore["Work"]?.displayOrder)
        assertEquals(1L, tagsAfterRestore["News"]?.displayOrder)
        assertEquals(2L, tagsAfterRestore["Reading"]?.displayOrder)
        assertEquals(3L, tagsAfterRestore["Tech"]?.displayOrder)
        assertEquals(4, tagsAfterRestore.size)
    }
}
