package com.litebox.feature.admin.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.litebox.core.database.DatabaseFactory
import com.litebox.core.database.LiteAppRepository
import com.litebox.core.database.litebox.LiteBoxDatabase
import com.litebox.core.database.prefs.PrefsDatabase
import com.litebox.core.model.BrowserDestination
import com.litebox.core.model.LiteApp
import com.litebox.core.model.LiteAppLaunchRequest
import com.litebox.core.model.LiteAppsSortOrder
import com.litebox.core.model.LiteAppsViewMode
import com.litebox.core.model.Sandbox
import com.litebox.core.model.SandboxMetadata
import com.litebox.core.prefs.PrefsKeys
import com.litebox.core.prefs.PrefsRepository
import com.litebox.core.ui.icons.LiteAppIconStore
import com.litebox.feature.admin.ActiveSandboxTasksSnapshot
import com.litebox.feature.admin.AdminToastKey
import com.litebox.feature.admin.PinShortcutOutcome
import com.litebox.feature.admin.SandboxRuntimeGateway
import com.litebox.feature.admin.ShortcutPinGateway
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class AdminHomeViewModelTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var liteBoxDriver: JdbcSqliteDriver
    private lateinit var prefsDriver: JdbcSqliteDriver
    private lateinit var liteAppRepository: LiteAppRepository
    private lateinit var prefsRepository: PrefsRepository
    private lateinit var filesDir: File
    private lateinit var fakeSandboxGateway: FakeSandboxRuntimeGateway
    private lateinit var fakeShortcutGateway: FakeShortcutPinGateway
    private var fakeClockMs: Long = 1_750_000_000_000L

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        liteBoxDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { driver ->
            LiteBoxDatabase.Schema.create(driver)
            driver.execute(null, "PRAGMA foreign_keys = ON", 0)
        }
        prefsDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { driver ->
            PrefsDatabase.Schema.create(driver)
            driver.execute(null, "PRAGMA foreign_keys = ON", 0)
        }
        val liteBoxDb = DatabaseFactory.createLiteBoxDatabase(liteBoxDriver)
        val prefsDb = DatabaseFactory.createPrefsDatabase(prefsDriver)

        liteAppRepository = LiteAppRepository(liteBoxDb, liteBoxDriver, testDispatcher)
        prefsRepository = PrefsRepository(prefsDb, ioDispatcher = testDispatcher)
        filesDir = tempFolder.newFolder("litebox-admin-files")
        fakeSandboxGateway = FakeSandboxRuntimeGateway()
        fakeShortcutGateway = FakeShortcutPinGateway()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        liteBoxDriver.close()
        prefsDriver.close()
    }

    @Test
    fun initialLoadAndRefreshOnHostStart_loadsAppsTagsIconsAndActiveTasksWithoutClearingModalOrSearch() =
        runTest(testDispatcher) {
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = "news-app",
                    name = "Daily News",
                    startUrl = "https://news.example/",
                    sandbox = Sandbox.BLUE.suffix,
                    displayOrder = 0L,
                ),
            )
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = "docs-app",
                    name = "Kotlin Docs",
                    startUrl = "https://kotlinlang.org/docs",
                    sandbox = Sandbox.DEFAULT.suffix,
                    displayOrder = 1L,
                ),
            )
            liteAppRepository.upsertSandboxMetadata(
                SandboxMetadata(sandbox = Sandbox.BLUE, label = "Reading", enabled = true),
            )
            liteAppRepository.insertTag("News", displayOrder = 0L)
            val newsTag = liteAppRepository.getAllTags().single()
            liteAppRepository.addTagToLiteApp("news-app", newsTag.id)

            val iconInfo = LiteAppIconStore.writeIconPng(filesDir, "news-app", SAMPLE_PNG_BYTES, testDispatcher)
                .getOrThrow()
            prefsRepository.setLiteAppsViewMode(LiteAppsViewMode.GRID)
            prefsRepository.setLiteAppsSortOrder(LiteAppsSortOrder.MANUAL)
            fakeSandboxGateway.activeSnapshot = ActiveSandboxTasksSnapshot(
                totalBrowserTasks = 3,
                countsBySandbox = mapOf(Sandbox.BLUE to 2, Sandbox.DEFAULT to 1),
            )

            val vm = createViewModel()
            advanceUntilIdle()

            val initial = vm.state.value
            assertFalse(initial.isLoading)
            assertEquals(2, initial.allItems.size)
            assertEquals(2, initial.visibleItems.size)
            assertEquals(LiteAppsViewMode.GRID, initial.viewMode)
            assertEquals(LiteAppsSortOrder.MANUAL, initial.sortOrder)
            assertEquals(3, initial.activeBrowserTaskCount)
            assertEquals("Reading", initial.sandboxLabels[Sandbox.BLUE])
            assertEquals(1, initial.tags.size)
            assertEquals(1, initial.tags.single().liteAppCount)

            val newsItem = initial.allItems.first { it.liteApp.key == "news-app" }
            assertEquals(Sandbox.BLUE, newsItem.sandbox)
            assertEquals("Reading", newsItem.sandboxLabel)
            assertEquals(iconInfo.file.canonicalPath, newsItem.iconFile?.canonicalPath)
            assertTrue(newsItem.iconVersion > 0L)
            assertEquals(setOf(newsTag.id), newsItem.tagIds)

            // User sets active search filter, tag filter, and opens a modal before host pause/resume.
            vm.onEvent(AdminHomeEvent.UpdateSearchQuery("news"))
            vm.onEvent(AdminHomeEvent.SelectTagFilter(newsTag.id))
            vm.onEvent(AdminHomeEvent.OpenCreateTag)
            vm.onEvent(AdminHomeEvent.UpdateTagDraft("Draft Tag"))
            assertEquals(1, vm.state.value.visibleItems.size)

            // External persistence updates while Activity was backgrounded.
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = "news-world",
                    name = "World News",
                    startUrl = "https://worldnews.example/",
                    sandbox = Sandbox.RED.suffix,
                    displayOrder = 2L,
                ),
            )
            liteAppRepository.addTagToLiteApp("news-world", newsTag.id)
            fakeSandboxGateway.activeSnapshot = ActiveSandboxTasksSnapshot(
                totalBrowserTasks = 5,
                countsBySandbox = mapOf(Sandbox.BLUE to 3, Sandbox.RED to 2),
            )

            vm.refreshOnHostStart()
            assertFalse(vm.state.value.isLoading)
            advanceUntilIdle()

            val refreshed = vm.state.value
            assertFalse(refreshed.isLoading)
            assertEquals("news", refreshed.searchQuery)
            assertEquals(newsTag.id, refreshed.selectedTagId)
            val preservedModal = refreshed.activeModal as? AdminHomeModal.CreateTag
            assertNotNull(preservedModal)
            assertEquals("Draft Tag", preservedModal!!.draftName)
            assertEquals(3, refreshed.allItems.size)
            assertEquals(2, refreshed.visibleItems.size)
            assertEquals(5, refreshed.activeBrowserTaskCount)
        }

    @Test
    fun searchTagFilterAndSortOrders_filterAndSortDeterministically() = runTest(testDispatcher) {
        liteAppRepository.upsertLiteApp(
            LiteApp(
                key = "k-beta",
                name = "Beta Reader",
                startUrl = "https://beta.example/feed",
                sandbox = Sandbox.RED.suffix,
                displayOrder = 2L,
            ),
        )
        liteAppRepository.upsertLiteApp(
            LiteApp(
                key = "k-alpha",
                name = "alpha Portal",
                startUrl = "https://portal.example/home",
                sandbox = Sandbox.DEFAULT.suffix,
                displayOrder = 5L,
            ),
        )
        liteAppRepository.upsertLiteApp(
            LiteApp(
                key = "k-gamma",
                name = "Gamma Hub",
                startUrl = "https://gamma.example/search",
                sandbox = Sandbox.GREEN.suffix,
                displayOrder = 0L,
            ),
        )
        liteAppRepository.insertTag("Work", displayOrder = 0L)
        liteAppRepository.insertTag("Media", displayOrder = 1L)
        val tags = liteAppRepository.getAllTags()
        val workTag = tags.first { it.name == "Work" }
        val mediaTag = tags.first { it.name == "Media" }
        liteAppRepository.addTagToLiteApp("k-alpha", workTag.id)
        liteAppRepository.addTagToLiteApp("k-gamma", workTag.id)
        liteAppRepository.addTagToLiteApp("k-beta", mediaTag.id)

        val vm = createViewModel()
        advanceUntilIdle()

        // Default MANUAL sort: displayOrder ASC -> k-gamma (0), k-beta (2), k-alpha (5)
        assertEquals(LiteAppsSortOrder.MANUAL, vm.state.value.sortOrder)
        assertEquals(listOf("k-gamma", "k-beta", "k-alpha"), vm.state.value.visibleItems.map { it.liteApp.key })
        assertTrue(vm.state.value.canReorder)

        vm.onEvent(AdminHomeEvent.ToggleReorderMode)
        assertTrue(vm.state.value.isReorderMode)

        // ALPHABETICAL sort (case-insensitive): alpha Portal, Beta Reader, Gamma Hub
        vm.onEvent(AdminHomeEvent.SelectSortOrder(LiteAppsSortOrder.ALPHABETICAL))
        advanceUntilIdle()
        assertEquals(listOf("k-alpha", "k-beta", "k-gamma"), vm.state.value.visibleItems.map { it.liteApp.key })
        assertFalse(vm.state.value.canReorder)
        assertFalse(vm.state.value.isReorderMode)
        assertEquals(LiteAppsSortOrder.ALPHABETICAL, prefsRepository.getLiteAppsSortOrder())

        // SANDBOX sort: DEFAULT (index 0), RED (index 2), GREEN (index 3)
        vm.onEvent(AdminHomeEvent.SelectSortOrder(LiteAppsSortOrder.SANDBOX))
        advanceUntilIdle()
        assertEquals(listOf("k-alpha", "k-beta", "k-gamma"), vm.state.value.visibleItems.map { it.liteApp.key })
        assertFalse(vm.state.value.canReorder)

        // Back to MANUAL restores canReorder = true when unfiltered and > 1 items
        vm.onEvent(AdminHomeEvent.SelectSortOrder(LiteAppsSortOrder.MANUAL))
        advanceUntilIdle()
        assertTrue(vm.state.value.canReorder)
        vm.onEvent(AdminHomeEvent.ToggleReorderMode)
        assertTrue(vm.state.value.isReorderMode)

        // Tag filter disables canReorder and resets isReorderMode
        vm.onEvent(AdminHomeEvent.SelectTagFilter(workTag.id))
        assertEquals(listOf("k-gamma", "k-alpha"), vm.state.value.visibleItems.map { it.liteApp.key })
        assertFalse(vm.state.value.canReorder)
        assertFalse(vm.state.value.isReorderMode)

        // Case-insensitive search matches URL substring inside active tag filter
        vm.onEvent(AdminHomeEvent.UpdateSearchQuery("PORTAL.EXAMPLE"))
        assertEquals(listOf("k-alpha"), vm.state.value.visibleItems.map { it.liteApp.key })
        assertFalse(vm.state.value.canReorder)

        // Clear tag filter while search remains active -> matches name/URL case-insensitively across all items
        vm.onEvent(AdminHomeEvent.SelectTagFilter(null))
        assertEquals(listOf("k-alpha"), vm.state.value.visibleItems.map { it.liteApp.key })
        assertFalse(vm.state.value.canReorder)

        vm.onEvent(AdminHomeEvent.UpdateSearchQuery("FEED"))
        assertEquals(listOf("k-beta"), vm.state.value.visibleItems.map { it.liteApp.key })

        // Clearing search restores full list & canReorder = true
        vm.onEvent(AdminHomeEvent.UpdateSearchQuery("   "))
        assertEquals(listOf("k-gamma", "k-beta", "k-alpha"), vm.state.value.visibleItems.map { it.liteApp.key })
        assertTrue(vm.state.value.canReorder)

        // ToggleViewMode persists GRID/LIST cleanly
        assertEquals(LiteAppsViewMode.LIST, vm.state.value.viewMode)
        vm.onEvent(AdminHomeEvent.ToggleViewMode)
        advanceUntilIdle()
        assertEquals(LiteAppsViewMode.GRID, vm.state.value.viewMode)
        assertEquals(LiteAppsViewMode.GRID, prefsRepository.getLiteAppsViewMode())

        // With <= 1 item, canReorder must be false even in MANUAL with no filter
        liteAppRepository.deleteLiteAppByKey("k-beta")
        liteAppRepository.deleteLiteAppByKey("k-gamma")
        vm.refreshFromPersistence()
        advanceUntilIdle()
        assertEquals(1, vm.state.value.allItems.size)
        assertFalse(vm.state.value.canReorder)
    }

    @Test
    fun moveLiteApp_manualReorder_persistsContiguousDisplayOrder() = runTest(testDispatcher) {
        liteAppRepository.upsertLiteApp(
            LiteApp(key = "app-0", name = "First", startUrl = "https://0.example/", displayOrder = 0L),
        )
        liteAppRepository.upsertLiteApp(
            LiteApp(key = "app-1", name = "Second", startUrl = "https://1.example/", displayOrder = 1L),
        )
        liteAppRepository.upsertLiteApp(
            LiteApp(key = "app-2", name = "Third", startUrl = "https://2.example/", displayOrder = 2L),
        )

        val vm = createViewModel()
        advanceUntilIdle()
        assertEquals(listOf("app-0", "app-1", "app-2"), vm.state.value.visibleItems.map { it.liteApp.key })

        // Move bottom item up twice -> reaches index 0
        vm.onEvent(AdminHomeEvent.MoveLiteApp(key = "app-2", moveUp = true))
        assertEquals(listOf("app-0", "app-2", "app-1"), vm.state.value.visibleItems.map { it.liteApp.key })

        vm.onEvent(AdminHomeEvent.MoveLiteApp(key = "app-2", moveUp = true))
        assertEquals(listOf("app-2", "app-0", "app-1"), vm.state.value.visibleItems.map { it.liteApp.key })

        // Boundary move up at index 0 is a safe no-op
        vm.onEvent(AdminHomeEvent.MoveLiteApp(key = "app-2", moveUp = true))
        advanceUntilIdle()
        assertEquals(listOf("app-2", "app-0", "app-1"), vm.state.value.visibleItems.map { it.liteApp.key })

        val persisted = liteAppRepository.getAllLiteApps()
        assertEquals(listOf("app-2", "app-0", "app-1"), persisted.map { it.key })
        assertEquals(listOf(0L, 1L, 2L), persisted.map { it.displayOrder })
    }

    @Test
    fun editLiteApp_incognitoAssigned_opensIncognitoEditPromptInsteadOfLaunchingBrowser() =
        runTest(testDispatcher) {
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = "normal-app",
                    name = "Normal App",
                    startUrl = "https://normal.example/",
                    sandbox = Sandbox.BLUE.suffix,
                ),
            )
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = "incog-app",
                    name = "Secret App",
                    startUrl = "https://secret.example/",
                    sandbox = Sandbox.INCOGNITO.suffix,
                ),
            )

            val vm = createViewModel()
            val effects = mutableListOf<AdminHomeEffect>()
            val collectJob = collectEffects(vm, effects)
            advanceUntilIdle()

            // Normal sandbox launches BrowserDestination.LITE_APP_SETTINGS
            vm.onEvent(AdminHomeEvent.RequestEditLiteApp("normal-app"))
            runCurrent()
            assertNull(vm.state.value.activeModal)
            assertEquals(
                listOf(
                    AdminHomeEffect.LaunchLiteApp(
                        LiteAppLaunchRequest(
                            liteAppKey = "normal-app",
                            destination = BrowserDestination.LITE_APP_SETTINGS,
                        ),
                    ),
                ),
                effects,
            )

            // Incognito sandbox opens IncognitoEditPrompt and NEVER emits LaunchLiteApp
            effects.clear()
            vm.onEvent(AdminHomeEvent.RequestEditLiteApp("incog-app"))
            runCurrent()
            val promptModal = vm.state.value.activeModal as? AdminHomeModal.IncognitoEditPrompt
            assertNotNull(promptModal)
            assertEquals("incog-app", promptModal!!.liteAppKey)
            assertEquals("Secret App", promptModal.liteAppName)
            assertTrue(effects.none { it is AdminHomeEffect.LaunchLiteApp })

            // User clicks Change Sandbox -> opens ChangeSandbox -> confirms Sandbox.RED
            vm.onEvent(AdminHomeEvent.RequestChangeSandbox("incog-app"))
            val sandboxModal = vm.state.value.activeModal as? AdminHomeModal.ChangeSandbox
            assertNotNull(sandboxModal)
            assertEquals(Sandbox.INCOGNITO, sandboxModal!!.currentSandbox)

            vm.onEvent(AdminHomeEvent.ConfirmSandboxChange("incog-app", Sandbox.RED))
            advanceUntilIdle()

            assertNull(vm.state.value.activeModal)
            assertEquals(Sandbox.RED.suffix, liteAppRepository.getByKey("incog-app")?.sandbox)
            assertEquals(
                Sandbox.RED,
                vm.state.value.allItems.first { it.liteApp.key == "incog-app" }.sandbox,
            )
            assertTrue(AdminHomeEffect.NotifyOtherViewModelsChanged in effects)
            assertTrue(
                effects.any { it is AdminHomeEffect.ShowToast && it.key == AdminToastKey.SANDBOX_UPDATED },
            )

            // Now editing the switched app launches LITE_APP_SETTINGS cleanly
            effects.clear()
            vm.onEvent(AdminHomeEvent.RequestEditLiteApp("incog-app"))
            runCurrent()
            assertEquals(
                listOf(
                    AdminHomeEffect.LaunchLiteApp(
                        LiteAppLaunchRequest(
                            liteAppKey = "incog-app",
                            destination = BrowserDestination.LITE_APP_SETTINGS,
                        ),
                    ),
                ),
                effects,
            )

            collectJob.cancel()
        }

    @Test
    fun deleteLiteApp_removesDbRowAndIconWithoutClosingSandboxTasks() = runTest(testDispatcher) {
        val targetKey = "delete-me"
        val siblingKey = "keep-me"
        liteAppRepository.upsertLiteApp(
            LiteApp(
                key = targetKey,
                name = "Delete Me",
                startUrl = "https://delete.example/",
                sandbox = Sandbox.GREEN.suffix,
                displayOrder = 0L,
            ),
        )
        liteAppRepository.upsertLiteApp(
            LiteApp(
                key = siblingKey,
                name = "Keep Me",
                startUrl = "https://keep.example/",
                sandbox = Sandbox.GREEN.suffix,
                displayOrder = 1L,
            ),
        )
        val iconInfo = LiteAppIconStore.writeIconPng(filesDir, targetKey, SAMPLE_PNG_BYTES, testDispatcher)
            .getOrThrow()
        assertTrue(iconInfo.file.exists())

        val vm = createViewModel()
        val effects = mutableListOf<AdminHomeEffect>()
        val collectJob = collectEffects(vm, effects)
        advanceUntilIdle()

        vm.onEvent(AdminHomeEvent.RequestDeleteLiteApp(targetKey))
        val confirmModal = vm.state.value.activeModal as? AdminHomeModal.ConfirmDeleteLiteApp
        assertNotNull(confirmModal)
        assertEquals(targetKey, confirmModal!!.liteAppKey)

        vm.onEvent(AdminHomeEvent.ConfirmDeleteLiteApp(targetKey))
        advanceUntilIdle()

        assertNull(vm.state.value.activeModal)
        assertNull(liteAppRepository.getByKey(targetKey))
        assertNotNull(liteAppRepository.getByKey(siblingKey))
        assertFalse(iconInfo.file.exists())
        assertEquals(listOf(siblingKey), vm.state.value.allItems.map { it.liteApp.key })
        assertEquals(0, fakeSandboxGateway.closeSandboxTasksCalls.size)
        assertEquals(0, fakeSandboxGateway.closeAllBrowserTasksCalls)
        assertTrue(
            effects.any { it is AdminHomeEffect.ShowToast && it.key == AdminToastKey.LITE_APP_DELETED },
        )
        assertTrue(AdminHomeEffect.NotifyOtherViewModelsChanged in effects)

        collectJob.cancel()
    }

    @Test
    fun tagsCrud_createDuplicatePreCheckRenameReorderDelete_updatesDbAndClearsDeletedFilter() =
        runTest(testDispatcher) {
            liteAppRepository.upsertLiteApp(
                LiteApp(key = "app-one", name = "One", startUrl = "https://one.example/", displayOrder = 0L),
            )
            liteAppRepository.upsertLiteApp(
                LiteApp(key = "app-two", name = "Two", startUrl = "https://two.example/", displayOrder = 1L),
            )

            val vm = createViewModel()
            val effects = mutableListOf<AdminHomeEffect>()
            val collectJob = collectEffects(vm, effects)
            advanceUntilIdle()

            // Create Tag: blank rejected without DB write
            vm.onEvent(AdminHomeEvent.OpenCreateTag)
            vm.onEvent(AdminHomeEvent.UpdateTagDraft("   "))
            vm.onEvent(AdminHomeEvent.SubmitCreateTag)
            advanceUntilIdle()
            val blankErrorModal = vm.state.value.activeModal as? AdminHomeModal.CreateTag
            assertNotNull(blankErrorModal?.error)
            assertTrue(liteAppRepository.getAllTags().isEmpty())

            // Create Tag: > 40 chars rejected
            vm.onEvent(AdminHomeEvent.UpdateTagDraft("X".repeat(41)))
            vm.onEvent(AdminHomeEvent.SubmitCreateTag)
            advanceUntilIdle()
            assertNotNull((vm.state.value.activeModal as? AdminHomeModal.CreateTag)?.error)
            assertTrue(liteAppRepository.getAllTags().isEmpty())

            // Create two valid tags
            vm.onEvent(AdminHomeEvent.UpdateTagDraft("  News  "))
            vm.onEvent(AdminHomeEvent.SubmitCreateTag)
            advanceUntilIdle()
            assertNull(vm.state.value.activeModal)

            vm.onEvent(AdminHomeEvent.OpenCreateTag)
            vm.onEvent(AdminHomeEvent.UpdateTagDraft("Tools"))
            vm.onEvent(AdminHomeEvent.SubmitCreateTag)
            advanceUntilIdle()

            // Case-insensitive duplicate rejected before DB insert
            vm.onEvent(AdminHomeEvent.OpenCreateTag)
            vm.onEvent(AdminHomeEvent.UpdateTagDraft("news"))
            vm.onEvent(AdminHomeEvent.SubmitCreateTag)
            advanceUntilIdle()
            assertNotNull((vm.state.value.activeModal as? AdminHomeModal.CreateTag)?.error)
            assertEquals(2, liteAppRepository.getAllTags().size)
            vm.onEvent(AdminHomeEvent.DismissModal)

            val newsTag = vm.state.value.tags.first { it.tag.name == "News" }.tag
            val toolsTag = vm.state.value.tags.first { it.tag.name == "Tools" }.tag

            // Assign News tag to app-one and select it as filter
            liteAppRepository.addTagToLiteApp("app-one", newsTag.id)
            vm.refreshFromPersistence()
            advanceUntilIdle()
            assertEquals(1, vm.state.value.tags.first { it.tag.id == newsTag.id }.liteAppCount)

            vm.onEvent(AdminHomeEvent.SelectTagFilter(newsTag.id))
            assertEquals(listOf("app-one"), vm.state.value.visibleItems.map { it.liteApp.key })

            // Rename News -> duplicate "TOOLS" rejected; self case-change "NEWS" allowed; rename to "Reading" succeeds
            vm.onEvent(AdminHomeEvent.OpenRenameTag(newsTag.id))
            vm.onEvent(AdminHomeEvent.UpdateTagDraft("TOOLS"))
            vm.onEvent(AdminHomeEvent.SubmitRenameTag)
            advanceUntilIdle()
            assertNotNull((vm.state.value.activeModal as? AdminHomeModal.RenameTag)?.error)
            assertEquals("News", liteAppRepository.getAllTags().first { it.id == newsTag.id }.name)

            vm.onEvent(AdminHomeEvent.UpdateTagDraft("  Reading  "))
            vm.onEvent(AdminHomeEvent.SubmitRenameTag)
            advanceUntilIdle()
            assertNull(vm.state.value.activeModal)
            assertEquals("Reading", liteAppRepository.getAllTags().first { it.id == newsTag.id }.name)
            assertTrue(effects.any { it is AdminHomeEffect.ShowToast && it.key == AdminToastKey.TAG_RENAMED })

            // Move Tools up -> order becomes [Tools, Reading] with contiguous 0, 1 displayOrder
            vm.onEvent(AdminHomeEvent.MoveTag(toolsTag.id, moveUp = true))
            advanceUntilIdle()
            val reorderedTags = liteAppRepository.getAllTags()
            assertEquals(listOf("Tools", "Reading"), reorderedTags.map { it.name })
            assertEquals(listOf(0L, 1L), reorderedTags.map { it.displayOrder })
            assertEquals(listOf("Tools", "Reading"), vm.state.value.tags.map { it.tag.name })

            // Delete currently selected filter tag (Reading) -> clears selectedTagId = null without deleting Lite Apps
            vm.onEvent(AdminHomeEvent.RequestDeleteTag(newsTag.id))
            val deleteModal = vm.state.value.activeModal as? AdminHomeModal.ConfirmDeleteTag
            assertNotNull(deleteModal)
            assertEquals(1, deleteModal!!.assignedCount)

            vm.onEvent(AdminHomeEvent.ConfirmDeleteTag(newsTag.id))
            advanceUntilIdle()

            assertNull(vm.state.value.activeModal)
            assertNull(vm.state.value.selectedTagId)
            assertEquals(listOf("Tools"), liteAppRepository.getAllTags().map { it.name })
            assertEquals(2, liteAppRepository.getAllLiteApps().size)
            assertEquals(listOf("app-one", "app-two"), vm.state.value.visibleItems.map { it.liteApp.key })
            assertTrue(vm.state.value.canReorder)
            assertTrue(effects.any { it is AdminHomeEffect.ShowToast && it.key == AdminToastKey.TAG_DELETED })

            collectJob.cancel()
        }

    @Test
    fun pinShortcutCloseAllTasksAndFifoQueue_executeSafelyWithCancellationRecovery() =
        runTest(testDispatcher) {
            liteAppRepository.upsertLiteApp(
                LiteApp(key = "a", name = "App A", startUrl = "https://a.example/", displayOrder = 0L),
            )
            liteAppRepository.upsertLiteApp(
                LiteApp(key = "b", name = "App B", startUrl = "https://b.example/", displayOrder = 1L),
            )
            liteAppRepository.upsertLiteApp(
                LiteApp(key = "c", name = "App C", startUrl = "https://c.example/", displayOrder = 2L),
            )

            val outOfOrderIo = OutOfOrderIoDispatcher(testDispatcher)
            val liteBoxDb = DatabaseFactory.createLiteBoxDatabase(liteBoxDriver)
            val prefsDb = DatabaseFactory.createPrefsDatabase(prefsDriver)
            val outOfOrderLiteRepo = LiteAppRepository(liteBoxDb, liteBoxDriver, outOfOrderIo)
            val outOfOrderPrefsRepo = PrefsRepository(prefsDb, ioDispatcher = outOfOrderIo)
            fakeSandboxGateway.activeSnapshot = ActiveSandboxTasksSnapshot(totalBrowserTasks = 4)

            val store = ViewModelStore()
            val factory = object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AdminHomeViewModel(
                    liteAppRepository = outOfOrderLiteRepo,
                    prefsRepository = outOfOrderPrefsRepo,
                    sandboxRuntimeGateway = fakeSandboxGateway,
                    shortcutPinGateway = fakeShortcutGateway,
                    filesDir = filesDir,
                    ioDispatcher = outOfOrderIo,
                    clock = { fakeClockMs },
                ) as T
            }
            val vm = ViewModelProvider(store, factory)[AdminHomeViewModel::class.java]
            val effects = mutableListOf<AdminHomeEffect>()
            val collectJob = collectEffects(vm, effects)
            advanceUntilIdle()

            // Pin shortcut outcomes
            fakeShortcutGateway.nextOutcome = PinShortcutOutcome.REQUESTED
            vm.onEvent(AdminHomeEvent.RequestPinShortcut("a"))
            advanceUntilIdle()
            assertTrue(effects.any { it is AdminHomeEffect.ShowToast && it.key == AdminToastKey.SHORTCUT_PINNED })

            effects.clear()
            fakeShortcutGateway.nextOutcome = PinShortcutOutcome.UNSUPPORTED
            vm.onEvent(AdminHomeEvent.RequestPinShortcut("a"))
            advanceUntilIdle()
            assertTrue(effects.any { it is AdminHomeEffect.ShowToast && it.key == AdminToastKey.SHORTCUT_UNSUPPORTED })

            effects.clear()
            fakeShortcutGateway.nextOutcome = PinShortcutOutcome.FAILED
            vm.onEvent(AdminHomeEvent.RequestPinShortcut("a"))
            advanceUntilIdle()
            assertTrue(effects.any { it is AdminHomeEffect.ShowToast && it.key == AdminToastKey.SHORTCUT_FAILED })

            // CloseAllActiveTasks
            effects.clear()
            vm.onEvent(AdminHomeEvent.CloseAllActiveTasks)
            advanceUntilIdle()
            assertEquals(1, fakeSandboxGateway.closeAllBrowserTasksCalls)
            assertEquals(0, vm.state.value.activeBrowserTaskCount)
            assertTrue(effects.any { it is AdminHomeEffect.ShowToast && it.key == AdminToastKey.TASKS_CLOSED })
            assertTrue(AdminHomeEffect.NotifyOtherViewModelsChanged in effects)

            // FIFO persistence queue ordering even when IO dispatcher drains LIFO
            outOfOrderIo.reverseQueuedBlocks = true
            vm.onEvent(AdminHomeEvent.MoveLiteApp("c", moveUp = true)) // [a, c, b]
            vm.onEvent(AdminHomeEvent.MoveLiteApp("c", moveUp = true)) // [c, a, b]
            vm.onEvent(AdminHomeEvent.ConfirmSandboxChange("b", Sandbox.TEAL))
            outOfOrderIo.drainLifoUntilIdle { advanceUntilIdle() }

            val persisted = liteAppRepository.getAllLiteApps()
            assertEquals(listOf("c", "a", "b"), persisted.map { it.key })
            assertEquals(Sandbox.TEAL.suffix, persisted.first { it.key == "b" }.sandbox)

            // ViewModelStore.clear() cancels queue cleanly without throwing
            outOfOrderIo.reverseQueuedBlocks = true
            vm.onEvent(AdminHomeEvent.ToggleViewMode)
            runCurrent()
            store.clear()
            outOfOrderIo.drainLifoUntilIdle { advanceUntilIdle() }
            assertEquals(LiteAppsViewMode.LIST, prefsRepository.getLiteAppsViewMode())

            collectJob.cancel()
        }

    @Test
    fun renameTag_selfCaseChange_succeedsAndEmitsRenamedToast() = runTest(testDispatcher) {
        liteAppRepository.insertTag("News", displayOrder = 0L)
        liteAppRepository.insertTag("Tools", displayOrder = 1L)

        val vm = createViewModel()
        val effects = mutableListOf<AdminHomeEffect>()
        val collectJob = collectEffects(vm, effects)
        advanceUntilIdle()

        val newsTag = vm.state.value.tags.first { it.tag.name == "News" }.tag
        vm.onEvent(AdminHomeEvent.OpenRenameTag(newsTag.id))
        vm.onEvent(AdminHomeEvent.UpdateTagDraft("NEWS"))
        vm.onEvent(AdminHomeEvent.SubmitRenameTag)
        advanceUntilIdle()

        assertNull(vm.state.value.activeModal)
        assertEquals("NEWS", liteAppRepository.getAllTags().first { it.id == newsTag.id }.name)
        assertEquals("NEWS", vm.state.value.tags.first { it.tag.id == newsTag.id }.tag.name)
        assertTrue(
            effects.any {
                it is AdminHomeEffect.ShowToast &&
                    it.key == AdminToastKey.TAG_RENAMED &&
                    it.arg == "NEWS"
            },
        )
        assertTrue(AdminHomeEffect.NotifyOtherViewModelsChanged in effects)

        collectJob.cancel()
    }

    @Test
    fun sortItems_manualEqualAndNullDisplayOrder_tieBreaksByLowercaseNameThenKey() = runTest(testDispatcher) {
        liteAppRepository.upsertLiteApp(
            LiteApp(key = "k-b", name = "Beta", startUrl = "https://b.example/", displayOrder = 1L),
        )
        liteAppRepository.upsertLiteApp(
            LiteApp(key = "k-a", name = "alpha", startUrl = "https://a.example/", displayOrder = 1L),
        )
        liteAppRepository.upsertLiteApp(
            LiteApp(key = "k-c2", name = "Same", startUrl = "https://c2.example/", displayOrder = 2L),
        )
        liteAppRepository.upsertLiteApp(
            LiteApp(key = "k-c1", name = "same", startUrl = "https://c1.example/", displayOrder = 2L),
        )
        liteAppRepository.upsertLiteApp(
            LiteApp(key = "k-null-z", name = "Zeta", startUrl = "https://z.example/", displayOrder = null),
        )
        liteAppRepository.upsertLiteApp(
            LiteApp(key = "k-null-a", name = "Alpha Null", startUrl = "https://an.example/", displayOrder = null),
        )

        val vm = createViewModel()
        advanceUntilIdle()

        assertEquals(LiteAppsSortOrder.MANUAL, vm.state.value.sortOrder)
        assertEquals(
            listOf("k-a", "k-b", "k-c1", "k-c2", "k-null-a", "k-null-z"),
            vm.state.value.visibleItems.map { it.liteApp.key },
        )
    }

    @Test
    fun toggleViewModeAndSortOrder_writeFailures_reloadPersistedPrefsImmediatelyAndAfterQueuedWrites() =
        runTest(testDispatcher) {
            prefsDriver.execute(
                null,
                """
                CREATE TRIGGER fail_view_mode_insert BEFORE INSERT ON Pref
                WHEN NEW.key = '${PrefsKeys.LITE_APPS_VIEW}'
                BEGIN
                    SELECT RAISE(ABORT, 'simulated view mode insert failure');
                END;
                """.trimIndent(),
                0,
            )
            prefsDriver.execute(
                null,
                """
                CREATE TRIGGER fail_view_mode_update BEFORE UPDATE ON Pref
                WHEN NEW.key = '${PrefsKeys.LITE_APPS_VIEW}'
                BEGIN
                    SELECT RAISE(ABORT, 'simulated view mode update failure');
                END;
                """.trimIndent(),
                0,
            )

            val vm = createViewModel()
            val effects = mutableListOf<AdminHomeEffect>()
            val collectJob = collectEffects(vm, effects)
            advanceUntilIdle()
            assertEquals(LiteAppsViewMode.LIST, vm.state.value.viewMode)
            assertEquals(LiteAppsSortOrder.MANUAL, vm.state.value.sortOrder)

            // 1. Direct ToggleViewMode failure with empty queue reverts viewMode back to LIST
            vm.onEvent(AdminHomeEvent.ToggleViewMode)
            assertEquals(LiteAppsViewMode.GRID, vm.state.value.viewMode)
            advanceUntilIdle()
            assertEquals(LiteAppsViewMode.LIST, vm.state.value.viewMode)
            assertEquals(LiteAppsViewMode.LIST, prefsRepository.getLiteAppsViewMode())
            assertTrue(
                effects.any { it is AdminHomeEffect.ShowToast && it.key == AdminToastKey.OPERATION_FAILED },
            )

            // 2. ToggleViewMode fails while SelectSortOrder is queued behind it -> pendingSnapshotReload drains after queue empties
            effects.clear()
            vm.onEvent(AdminHomeEvent.ToggleViewMode)
            vm.onEvent(AdminHomeEvent.SelectSortOrder(LiteAppsSortOrder.ALPHABETICAL))
            assertEquals(LiteAppsViewMode.GRID, vm.state.value.viewMode)
            assertEquals(LiteAppsSortOrder.ALPHABETICAL, vm.state.value.sortOrder)
            advanceUntilIdle()
            assertEquals(LiteAppsViewMode.LIST, vm.state.value.viewMode)
            assertEquals(LiteAppsSortOrder.ALPHABETICAL, vm.state.value.sortOrder)
            assertEquals(LiteAppsSortOrder.ALPHABETICAL, prefsRepository.getLiteAppsSortOrder())
            assertTrue(
                effects.any { it is AdminHomeEffect.ShowToast && it.key == AdminToastKey.OPERATION_FAILED },
            )

            // 3. SelectSortOrder write failure reverts sortOrder back to persisted ALPHABETICAL
            prefsDriver.execute(
                null,
                """
                CREATE TRIGGER fail_sort_order_update BEFORE UPDATE ON Pref
                WHEN NEW.key = '${PrefsKeys.LITE_APPS_SORT_ORDER}'
                BEGIN
                    SELECT RAISE(ABORT, 'simulated sort order failure');
                END;
                """.trimIndent(),
                0,
            )
            effects.clear()
            vm.onEvent(AdminHomeEvent.SelectSortOrder(LiteAppsSortOrder.SANDBOX))
            assertEquals(LiteAppsSortOrder.SANDBOX, vm.state.value.sortOrder)
            advanceUntilIdle()
            assertEquals(LiteAppsSortOrder.ALPHABETICAL, vm.state.value.sortOrder)
            assertEquals(LiteAppsSortOrder.ALPHABETICAL, prefsRepository.getLiteAppsSortOrder())
            assertTrue(
                effects.any { it is AdminHomeEffect.ShowToast && it.key == AdminToastKey.OPERATION_FAILED },
            )

            collectJob.cancel()
        }

    @Test
    fun confirmDeleteTag_missingOrAlreadyDeletedId_closesModalWithoutDeleteOrTagDeletedToast() =
        runTest(testDispatcher) {
            liteAppRepository.insertTag("News", displayOrder = 0L)

            val vm = createViewModel()
            val effects = mutableListOf<AdminHomeEffect>()
            val collectJob = collectEffects(vm, effects)
            advanceUntilIdle()

            val tag = vm.state.value.tags.single().tag
            vm.onEvent(AdminHomeEvent.RequestDeleteTag(tag.id))
            assertTrue(vm.state.value.activeModal is AdminHomeModal.ConfirmDeleteTag)

            // Unknown tag ID closes modal and exits without emitting TAG_DELETED
            vm.onEvent(AdminHomeEvent.ConfirmDeleteTag(999_999L))
            advanceUntilIdle()
            assertNull(vm.state.value.activeModal)
            assertEquals(listOf("News"), liteAppRepository.getAllTags().map { it.name })
            assertTrue(effects.none { it is AdminHomeEffect.ShowToast && it.key == AdminToastKey.TAG_DELETED })
            assertTrue(AdminHomeEffect.NotifyOtherViewModelsChanged !in effects)

            // Rapid double-confirm on valid tag emits TAG_DELETED once
            vm.onEvent(AdminHomeEvent.RequestDeleteTag(tag.id))
            vm.onEvent(AdminHomeEvent.ConfirmDeleteTag(tag.id))
            vm.onEvent(AdminHomeEvent.ConfirmDeleteTag(tag.id))
            advanceUntilIdle()
            assertNull(vm.state.value.activeModal)
            assertTrue(liteAppRepository.getAllTags().isEmpty())
            assertEquals(
                1,
                effects.count { it is AdminHomeEffect.ShowToast && it.key == AdminToastKey.TAG_DELETED },
            )

            collectJob.cancel()
        }

    private fun createViewModel(): AdminHomeViewModel = AdminHomeViewModel(
        liteAppRepository = liteAppRepository,
        prefsRepository = prefsRepository,
        sandboxRuntimeGateway = fakeSandboxGateway,
        shortcutPinGateway = fakeShortcutGateway,
        filesDir = filesDir,
        ioDispatcher = testDispatcher,
        clock = { fakeClockMs },
    )

    private fun TestScope.collectEffects(
        vm: AdminHomeViewModel,
        target: MutableList<AdminHomeEffect>,
    ): Job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
        vm.effects.collect { target += it }
    }

    private class FakeSandboxRuntimeGateway : SandboxRuntimeGateway {
        var activeSnapshot = ActiveSandboxTasksSnapshot()
        var closeAllBrowserTasksCalls = 0
        val closeSandboxTasksCalls = mutableListOf<Sandbox>()

        override suspend fun snapshotActiveTasks(): ActiveSandboxTasksSnapshot = activeSnapshot

        override suspend fun closeAllBrowserTasks(): Int {
            closeAllBrowserTasksCalls++
            val closed = activeSnapshot.totalBrowserTasks
            activeSnapshot = ActiveSandboxTasksSnapshot()
            return closed
        }

        override suspend fun closeSandboxTasks(sandbox: Sandbox): Int {
            closeSandboxTasksCalls += sandbox
            return 0
        }

        override suspend fun computeStorageBytes(sandbox: Sandbox): Long = 0L

        override suspend fun clearSandboxStorage(sandbox: Sandbox): Result<Unit> = Result.success(Unit)
    }

    private class FakeShortcutPinGateway : ShortcutPinGateway {
        var nextOutcome: PinShortcutOutcome = PinShortcutOutcome.REQUESTED
        val requestedApps = mutableListOf<LiteApp>()

        override suspend fun requestPinShortcut(liteApp: LiteApp): PinShortcutOutcome {
            requestedApps += liteApp
            return nextOutcome
        }
    }

    private class OutOfOrderIoDispatcher(
        private val delegate: CoroutineDispatcher,
    ) : CoroutineDispatcher() {
        var reverseQueuedBlocks: Boolean = false
        private val held = ArrayDeque<Pair<CoroutineContext, Runnable>>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (!reverseQueuedBlocks) {
                delegate.dispatch(context, block)
                return
            }
            held.addLast(context to block)
        }

        fun drainLifoUntilIdle(advance: () -> Unit) {
            do {
                while (held.isNotEmpty()) {
                    val (ctx, block) = held.removeLast()
                    delegate.dispatch(ctx, block)
                }
                advance()
            } while (held.isNotEmpty())
        }
    }

    companion object {
        private val SAMPLE_PNG_BYTES: ByteArray = byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4E,
            0x47,
            0x0D,
            0x0A,
            0x1A,
            0x0A,
            0x00,
            0x00,
            0x00,
            0x0D,
        )
    }
}
