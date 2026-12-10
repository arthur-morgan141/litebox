package com.litebox.feature.admin.userscripts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.litebox.core.database.DatabaseFactory
import com.litebox.core.database.LiteAppRepository
import com.litebox.core.database.litebox.LiteBoxDatabase
import com.litebox.core.database.prefs.PrefsDatabase
import com.litebox.core.model.DEFAULT_LITE_APP_KEY
import com.litebox.core.model.LiteApp
import com.litebox.core.model.Sandbox
import com.litebox.core.model.UserScriptRef
import com.litebox.core.network.HttpFetchResult
import com.litebox.core.network.HttpFetcher
import com.litebox.core.prefs.PrefsRepository
import com.litebox.core.webview.userscripts.UserScriptDiskStore
import com.litebox.feature.admin.AdminToastKey
import com.litebox.feature.admin.ReadExternalScriptResult
import com.litebox.feature.admin.UserScriptTransferGateway
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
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
import uniffi.litebox_core.UserScriptRecord
import uniffi.litebox_core.UserScriptRunAt
import uniffi.litebox_core.parseUserscript
import uniffi.litebox_core.sanitizeFilename
import uniffi.litebox_core.verifyMd5
import uniffi.litebox_core.verifySha256
import java.io.File
import java.io.IOException
import java.security.MessageDigest

@OptIn(ExperimentalCoroutinesApi::class)
class UserScriptsViewModelTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var liteBoxDriver: JdbcSqliteDriver
    private lateinit var prefsDriver: JdbcSqliteDriver
    private lateinit var liteAppRepository: LiteAppRepository
    private lateinit var prefsRepository: PrefsRepository
    private lateinit var filesDir: File
    private lateinit var userScriptDiskStore: UserScriptDiskStore
    private lateinit var fakeHttpFetcher: FakeHttpFetcher
    private lateinit var fakeTransferGateway: FakeTransferGateway
    private val activeStores = mutableListOf<ViewModelStore>()
    private var bundledCatalogJson: String = DEFAULT_BUNDLED_USERSCRIPTS_JSON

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
        filesDir = tempFolder.newFolder("litebox-userscripts-files")
        userScriptDiskStore = UserScriptDiskStore(
            filesDir = filesDir,
            parseUserscriptFn = { raw, name -> parseUserscript(raw, name) },
            sanitizeFilenameFn = ::sanitizeFilename,
            ioDispatcher = testDispatcher,
        )
        fakeHttpFetcher = FakeHttpFetcher()
        fakeTransferGateway = FakeTransferGateway()
    }

    @After
    fun tearDown() {
        activeStores.forEach { it.clear() }
        activeStores.clear()
        Dispatchers.resetMain()
        liteBoxDriver.close()
        prefsDriver.close()
    }

    @Test
    fun initAndToggleVisibility_loadsScriptsIncludingIncompatibleFlagAndPersistsToggle() =
        runTest(testDispatcher) {
            seedLiteApp("app-1", "Reader App", "https://reader.example/")
            val compatSource = compatibleScript(
                name = "Alpha Clean",
                version = "2.1",
                match = "https://reader.example/*",
            )
            userScriptDiskStore.saveScript(compatSource).getOrThrow()
            liteAppRepository.addUserScriptToLiteApp("app-1", UserScriptRef("Alpha Clean.user.js"))

            val userscriptsDir = File(filesDir, UserScriptDiskStore.USERSCRIPTS_DIR_NAME).apply { mkdirs() }
            val incompatSource = """
                // ==UserScript==
                // @name Beta Incompatible
                // @version 1.0
                // @require https://cdn.example/lib.js
                // @match https://*/*
                // ==/UserScript==
                console.log('blocked');
            """.trimIndent()
            File(userscriptsDir, "Beta Incompatible.user.js").writeText(incompatSource, Charsets.UTF_8)

            val vm = createViewModel()
            advanceUntilIdle()

            val state = vm.scriptsState.value
            assertFalse(state.isLoading)
            assertTrue(state.userscriptsVisible)
            assertEquals(listOf("app-1"), state.allLiteApps.map { it.key })
            assertEquals(2, state.scripts.size)

            val compat = state.scripts[0]
            assertEquals("Alpha Clean.user.js", compat.fileName)
            assertEquals("Alpha Clean", compat.displayName)
            assertEquals("2.1", compat.version)
            assertEquals(UserScriptRunAt.DOCUMENT_IDLE, compat.runAt)
            assertEquals(listOf("https://reader.example/*"), compat.matchPatterns)
            assertTrue(compat.isCompatible)
            assertEquals(setOf("app-1"), compat.assignedLiteAppKeys)

            val incompat = state.scripts[1]
            assertEquals("Beta Incompatible.user.js", incompat.fileName)
            assertEquals("Beta Incompatible", incompat.displayName)
            assertFalse(incompat.isCompatible)
            assertTrue(incompat.assignedLiteAppKeys.isEmpty())

            vm.onEvent(UserScriptsEvent.ToggleUserscriptsVisible(false))
            advanceUntilIdle()
            assertFalse(vm.scriptsState.value.userscriptsVisible)
            assertFalse(prefsRepository.isUserscriptsVisible())

            vm.onEvent(UserScriptsEvent.ToggleUserscriptsVisible(true))
            advanceUntilIdle()
            assertTrue(vm.scriptsState.value.userscriptsVisible)
            assertTrue(prefsRepository.isUserscriptsVisible())
        }

    @Test
    fun manageAssignments_compatibleUpdatesDbWhileIncompatibleBlocksAttachAndShowsToast() =
        runTest(testDispatcher) {
            seedLiteApp("app-1", "One", "https://one.example/")
            seedLiteApp("app-2", "Two", "https://two.example/")
            val savedCompat = userScriptDiskStore.saveScript(compatibleScript(name = "Safe Helper")).getOrThrow()

            val userscriptsDir = File(filesDir, UserScriptDiskStore.USERSCRIPTS_DIR_NAME).apply { mkdirs() }
            File(userscriptsDir, "Unsafe Grant.user.js").writeText(
                """
                    // ==UserScript==
                    // @name Unsafe Grant
                    // @grant GM_setValue
                    // @match https://*/*
                    // ==/UserScript==
                    console.log('nope');
                """.trimIndent(),
                Charsets.UTF_8,
            )

            val vm = createViewModel()
            val effects = mutableListOf<UserScriptsEffect>()
            val collectJob = collectEffects(vm, effects)
            advanceUntilIdle()

            // Attach compatible script to app-1
            vm.onEvent(UserScriptsEvent.OpenManageAssignments(savedCompat.fileName))
            val modal = vm.activeModal.value as? UserScriptsModal.ManageLiteAppAssignments
            assertNotNull(modal)
            assertEquals(emptySet<String>(), modal!!.selectedKeys)

            vm.onEvent(UserScriptsEvent.ToggleAssignmentTarget("app-1"))
            vm.onEvent(UserScriptsEvent.SaveAssignments)
            advanceUntilIdle()

            assertNull(vm.activeModal.value)
            assertEquals(
                listOf(UserScriptRef(savedCompat.fileName)),
                liteAppRepository.getUserScriptsForLiteApp("app-1"),
            )
            assertTrue(
                effects.any {
                    it is UserScriptsEffect.ShowToast && it.key == AdminToastKey.USERSCRIPT_ASSIGNMENTS_SAVED
                },
            )
            assertEquals(
                setOf("app-1"),
                vm.scriptsState.value.scripts.first { it.fileName == savedCompat.fileName }.assignedLiteAppKeys,
            )

            // Re-open, switch app-1 off and app-2 on
            effects.clear()
            vm.onEvent(UserScriptsEvent.OpenManageAssignments(savedCompat.fileName))
            vm.onEvent(UserScriptsEvent.ToggleAssignmentTarget("app-1"))
            vm.onEvent(UserScriptsEvent.ToggleAssignmentTarget("app-2"))
            vm.onEvent(UserScriptsEvent.SaveAssignments)
            advanceUntilIdle()

            assertTrue(liteAppRepository.getUserScriptsForLiteApp("app-1").isEmpty())
            assertEquals(
                listOf(UserScriptRef(savedCompat.fileName)),
                liteAppRepository.getUserScriptsForLiteApp("app-2"),
            )

            // Incompatible script blocks attach and emits USERSCRIPT_INCOMPATIBLE
            effects.clear()
            vm.onEvent(UserScriptsEvent.OpenManageAssignments("Unsafe Grant.user.js"))
            vm.onEvent(UserScriptsEvent.ToggleAssignmentTarget("app-1"))
            vm.onEvent(UserScriptsEvent.SaveAssignments)
            advanceUntilIdle()

            assertTrue(liteAppRepository.getUserScriptsForLiteApp("app-1").isEmpty())
            assertTrue(
                effects.any {
                    it is UserScriptsEffect.ShowToast && it.key == AdminToastKey.USERSCRIPT_INCOMPATIBLE
                },
            )

            collectJob.cancel()
        }

    @Test
    fun createScript_validTemplateSavesAndEmitsNavigateToEditorAndInvalidRejects() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            val effects = mutableListOf<UserScriptsEffect>()
            val collectJob = collectEffects(vm, effects)
            advanceUntilIdle()

            vm.onEvent(UserScriptsEvent.OpenCreateScript)
            assertTrue(vm.activeModal.value is UserScriptsModal.CreateScript)

            // Blank name rejected
            vm.onEvent(UserScriptsEvent.UpdateCreateScriptDraft(name = "   "))
            vm.onEvent(UserScriptsEvent.ConfirmCreateScript)
            advanceUntilIdle()
            val blankErr = vm.activeModal.value as? UserScriptsModal.CreateScript
            assertNotNull(blankErr?.error)
            assertTrue(userScriptDiskStore.listScripts().isEmpty())
            assertTrue(effects.none { it is UserScriptsEffect.NavigateToEditor })

            // Control-char injection rejected
            vm.onEvent(UserScriptsEvent.UpdateCreateScriptDraft(name = "Evil\nName", matchPattern = "https://*/*"))
            vm.onEvent(UserScriptsEvent.ConfirmCreateScript)
            advanceUntilIdle()
            assertNotNull((vm.activeModal.value as? UserScriptsModal.CreateScript)?.error)
            assertTrue(userScriptDiskStore.listScripts().isEmpty())

            // Non-HTTP(S)/* match pattern rejected
            vm.onEvent(UserScriptsEvent.UpdateCreateScriptDraft(name = "Good Name", matchPattern = "javascript:alert(1)"))
            vm.onEvent(UserScriptsEvent.ConfirmCreateScript)
            advanceUntilIdle()
            assertNotNull((vm.activeModal.value as? UserScriptsModal.CreateScript)?.error)
            assertTrue(userScriptDiskStore.listScripts().isEmpty())

            // Valid script with openEditorAfterCreate = true saves & emits NavigateToEditor
            vm.onEvent(
                UserScriptsEvent.UpdateCreateScriptDraft(
                    name = "Night Dimmer",
                    matchPattern = "https://*.example.com/*",
                    openEditorAfterCreate = true,
                ),
            )
            vm.onEvent(UserScriptsEvent.ConfirmCreateScript)
            advanceUntilIdle()

            assertNull(vm.activeModal.value)
            val saved = userScriptDiskStore.listScripts().single()
            assertEquals("Night Dimmer.user.js", saved.fileName)
            assertTrue(saved.record.isCompatible)
            assertEquals(
                listOf("https://*.example.com/*"),
                vm.scriptsState.value.scripts.single().matchPatterns,
            )
            assertTrue(
                effects.any {
                    it == UserScriptsEffect.ShowToast(AdminToastKey.USERSCRIPT_CREATED, "Night Dimmer")
                },
            )
            assertTrue(UserScriptsEffect.NavigateToEditor("Night Dimmer.user.js") in effects)

            // Valid script with blank matchPattern defaults to *://*/* and openEditorAfterCreate = false
            effects.clear()
            vm.onEvent(UserScriptsEvent.OpenCreateScript)
            vm.onEvent(
                UserScriptsEvent.UpdateCreateScriptDraft(
                    name = "Global Helper",
                    matchPattern = "   ",
                    openEditorAfterCreate = false,
                ),
            )
            vm.onEvent(UserScriptsEvent.ConfirmCreateScript)
            advanceUntilIdle()

            assertEquals(2, userScriptDiskStore.listScripts().size)
            assertEquals(
                listOf("*://*/*"),
                vm.scriptsState.value.scripts.first { it.fileName == "Global Helper.user.js" }.matchPatterns,
            )
            assertTrue(effects.none { it is UserScriptsEffect.NavigateToEditor })

            collectJob.cancel()
        }

    @Test
    fun deleteScript_removesDiskFileAndAllLiteAppAttachments() = runTest(testDispatcher) {
        seedLiteApp(DEFAULT_LITE_APP_KEY, "Defaults", "")
        seedLiteApp("app-1", "One", "https://one.example/")
        seedLiteApp("app-2", "Two", "https://two.example/")
        val saved = userScriptDiskStore.saveScript(compatibleScript(name = "Delete Me")).getOrThrow()
        val scriptRef = UserScriptRef(saved.fileName)
        liteAppRepository.addUserScriptToLiteApp("app-1", scriptRef)
        liteAppRepository.addUserScriptToLiteApp("app-2", scriptRef)
        liteAppRepository.addUserScriptToLiteApp(DEFAULT_LITE_APP_KEY, scriptRef)

        val vm = createViewModel()
        val effects = mutableListOf<UserScriptsEffect>()
        val collectJob = collectEffects(vm, effects)
        advanceUntilIdle()

        vm.onEvent(UserScriptsEvent.RequestDeleteScript(saved.fileName))
        val confirmModal = vm.activeModal.value as? UserScriptsModal.ConfirmDeleteScript
        assertNotNull(confirmModal)
        assertEquals(saved.fileName, confirmModal!!.fileName)
        assertEquals(2, confirmModal.attachedCount)

        vm.onEvent(UserScriptsEvent.ConfirmDeleteScript)
        advanceUntilIdle()

        assertNull(vm.activeModal.value)
        assertTrue(userScriptDiskStore.listScripts().isEmpty())
        assertTrue(userScriptDiskStore.readRawSource(saved.fileName).isFailure)
        assertTrue(liteAppRepository.getUserScriptsForLiteApp("app-1").isEmpty())
        assertTrue(liteAppRepository.getUserScriptsForLiteApp("app-2").isEmpty())
        assertTrue(liteAppRepository.getUserScriptsForLiteApp(DEFAULT_LITE_APP_KEY).isEmpty())
        assertTrue(vm.scriptsState.value.scripts.isEmpty())
        assertTrue(
            effects.any {
                it == UserScriptsEffect.ShowToast(AdminToastKey.USERSCRIPT_DELETED, "Delete Me")
            },
        )

        collectJob.cancel()
    }

    @Test
    fun textFileEditor_debouncedValidationOverwriteInPlaceWhenNameChangesAndDirtyBackPrompt() =
        runTest(testDispatcher) {
            seedLiteApp("app-1", "Reader", "https://reader.example/")
            val originalSource = compatibleScript(
                name = "Original Name",
                match = "https://reader.example/*",
                body = "console.log('v1');",
            )
            val saved = userScriptDiskStore.saveScript(originalSource).getOrThrow()
            val originalFileName = saved.fileName
            assertEquals("Original Name.user.js", originalFileName)
            liteAppRepository.addUserScriptToLiteApp("app-1", UserScriptRef(originalFileName))

            val vm = createViewModel()
            val effects = mutableListOf<UserScriptsEffect>()
            val collectJob = collectEffects(vm, effects)
            advanceUntilIdle()

            vm.onEvent(UserScriptsEvent.LoadEditor(originalFileName))
            advanceUntilIdle()

            val loaded = vm.editorState.value
            assertFalse(loaded.isLoading)
            assertFalse(loaded.isDirty)
            assertEquals(originalFileName, loaded.fileName)
            assertEquals("Original Name", loaded.displayName)
            assertEquals(originalSource, loaded.content)
            assertTrue(loaded.isCompatible)
            assertNull(loaded.parseError)
            assertEquals(UserScriptRunAt.DOCUMENT_IDLE, loaded.parsedRunAt)
            assertEquals(1, loaded.matchCount)

            // @require triggers debounced incompatibility & blocks Save
            val requireSource = """
                // ==UserScript==
                // @name Original Name
                // @require https://cdn.example/dep.js
                // @grant none
                // ==/UserScript==
                console.log('bad');
            """.trimIndent()
            vm.onEvent(UserScriptsEvent.UpdateEditorContent(requireSource))
            assertTrue(vm.editorState.value.isDirty)
            assertTrue(vm.editorState.value.isCompatible) // not yet validated before 180ms debounce

            advanceTimeBy(179)
            runCurrent()
            assertTrue(vm.editorState.value.isCompatible)

            advanceTimeBy(1)
            advanceUntilIdle()
            assertFalse(vm.editorState.value.isCompatible)
            assertNull(vm.editorState.value.parseError)

            vm.onEvent(UserScriptsEvent.SaveEditor)
            advanceUntilIdle()
            assertEquals(originalSource, userScriptDiskStore.readRawSource(originalFileName).getOrThrow())
            assertTrue(
                effects.any {
                    it is UserScriptsEffect.ShowToast && it.key == AdminToastKey.USERSCRIPT_INCOMPATIBLE
                },
            )

            // Unterminated metadata header triggers parseError & blocks Save
            effects.clear()
            vm.onEvent(UserScriptsEvent.UpdateEditorContent("// ==UserScript==\n// @name Broken\n1;"))
            advanceTimeBy(180)
            advanceUntilIdle()
            assertNotNull(vm.editorState.value.parseError)
            vm.onEvent(UserScriptsEvent.SaveEditor)
            advanceUntilIdle()
            assertEquals(originalSource, userScriptDiskStore.readRawSource(originalFileName).getOrThrow())
            assertTrue(
                effects.any {
                    it is UserScriptsEffect.ShowToast && it.key == AdminToastKey.OPERATION_FAILED
                },
            )

            // Dirty back opens ConfirmDiscardEditorChanges without navigating back
            effects.clear()
            vm.onEvent(UserScriptsEvent.RequestCloseEditor)
            val discardModal = vm.activeModal.value as? UserScriptsModal.ConfirmDiscardEditorChanges
            assertNotNull(discardModal)
            assertEquals(originalFileName, discardModal!!.fileName)
            assertTrue(UserScriptsEffect.NavigateBackFromEditor !in effects)

            vm.onEvent(UserScriptsEvent.DismissModal)
            assertNull(vm.activeModal.value)

            // Rename @name inside script and Save immediately (cancels pending debounce) -> overwrites in-place!
            val updatedSource = """
                // ==UserScript==
                // @name Renamed Script Title
                // @version 2.0
                // @run-at document-end
                // @match https://reader.example/*
                // @match https://notes.example/*
                // @grant none
                // ==/UserScript==
                console.log('v2');
            """.trimIndent()
            vm.onEvent(UserScriptsEvent.UpdateEditorContent(updatedSource))
            vm.onEvent(UserScriptsEvent.SaveEditor)
            advanceUntilIdle()

            val afterSave = vm.editorState.value
            assertFalse(afterSave.isDirty)
            assertFalse(afterSave.isSaving)
            assertEquals(originalFileName, afterSave.fileName)
            assertEquals("Renamed Script Title", afterSave.displayName)
            assertEquals(updatedSource, afterSave.savedContent)
            assertTrue(afterSave.isCompatible)
            assertNull(afterSave.parseError)
            assertEquals(UserScriptRunAt.DOCUMENT_END, afterSave.parsedRunAt)
            assertEquals(2, afterSave.matchCount)

            val diskScripts = userScriptDiskStore.listScripts()
            assertEquals(1, diskScripts.size)
            assertEquals(originalFileName, diskScripts.single().fileName)
            assertEquals("Renamed Script Title", diskScripts.single().record.displayName)
            assertEquals(updatedSource, userScriptDiskStore.readRawSource(originalFileName).getOrThrow())
            assertEquals(
                listOf(UserScriptRef(originalFileName)),
                liteAppRepository.getUserScriptsForLiteApp("app-1"),
            )
            assertTrue(
                effects.any {
                    it == UserScriptsEffect.ShowToast(AdminToastKey.USERSCRIPT_SAVED, "Renamed Script Title")
                },
            )

            // Clean back navigates directly
            effects.clear()
            vm.onEvent(UserScriptsEvent.RequestCloseEditor)
            runCurrent()
            assertNull(vm.activeModal.value)
            assertTrue(UserScriptsEffect.NavigateBackFromEditor in effects)

            // Dirty edit + ConfirmDiscardEditor navigates back & clears dirty flag
            effects.clear()
            vm.onEvent(UserScriptsEvent.LoadEditor(originalFileName))
            advanceUntilIdle()
            vm.onEvent(UserScriptsEvent.UpdateEditorContent("// dirty edit"))
            assertTrue(vm.editorState.value.isDirty)
            vm.onEvent(UserScriptsEvent.RequestCloseEditor)
            assertTrue(vm.activeModal.value is UserScriptsModal.ConfirmDiscardEditorChanges)
            vm.onEvent(UserScriptsEvent.ConfirmDiscardEditor)
            runCurrent()
            assertNull(vm.activeModal.value)
            assertFalse(vm.editorState.value.isDirty)
            assertTrue(UserScriptsEffect.NavigateBackFromEditor in effects)

            collectJob.cancel()
        }

    @Test
    fun externalScriptReview_safImportAndActionViewInspectCompatibilityAndAttach() =
        runTest(testDispatcher) {
            seedLiteApp("app-1", "Social", "https://social.example/")
            val goodSource = compatibleScript(name = "SAF Helper", version = "3.0")
            val incompatSource = """
                // ==UserScript==
                // @name Evil GM Script
                // @grant GM_setValue
                // @match https://*/*
                // ==/UserScript==
                GM_setValue('k', 'v');
            """.trimIndent()

            fakeTransferGateway.onRead = { uri ->
                when (uri) {
                    "content://docs/good.user.js" -> Result.success(
                        ReadExternalScriptResult("good-helper.user.js", goodSource),
                    )
                    else -> Result.failure(IOException("Unreadable URI"))
                }
            }

            val vm = createViewModel()
            val effects = mutableListOf<UserScriptsEffect>()
            val collectJob = collectEffects(vm, effects)
            advanceUntilIdle()

            // Request local SAF picker emits OpenLocalScriptPicker
            vm.onEvent(UserScriptsEvent.RequestImportLocalScript)
            runCurrent()
            assertTrue(UserScriptsEffect.OpenLocalScriptPicker in effects)

            // Failed SAF read emits USERSCRIPT_READ_FAILED without opening modal
            effects.clear()
            vm.onEvent(UserScriptsEvent.ImportExternalUri("content://docs/broken.user.js"))
            advanceUntilIdle()
            assertNull(vm.activeModal.value)
            assertTrue(
                effects.any {
                    it is UserScriptsEffect.ShowToast && it.key == AdminToastKey.USERSCRIPT_READ_FAILED
                },
            )

            // Successful SAF read opens ReviewExternalScript, attaches selected Lite-App, and saves
            effects.clear()
            vm.onEvent(UserScriptsEvent.ImportExternalUri("content://docs/good.user.js"))
            advanceUntilIdle()

            val reviewModal = vm.activeModal.value as? UserScriptsModal.ReviewExternalScript
            assertNotNull(reviewModal)
            assertEquals("SAF Helper", reviewModal!!.parsedDisplayName)
            assertEquals("3.0", reviewModal.parsedVersion)
            assertTrue(reviewModal.isCompatible)
            assertNull(reviewModal.error)
            assertEquals(listOf("app-1"), reviewModal.attachTargets.map { it.key })

            vm.onEvent(UserScriptsEvent.ToggleExternalReviewTarget("app-1"))
            vm.onEvent(UserScriptsEvent.ConfirmReviewInstall)
            advanceUntilIdle()

            assertNull(vm.activeModal.value)
            val installed = userScriptDiskStore.listScripts().single()
            assertEquals("SAF Helper", installed.record.displayName)
            assertEquals(
                listOf(UserScriptRef(installed.fileName)),
                liteAppRepository.getUserScriptsForLiteApp("app-1"),
            )
            assertTrue(
                effects.any {
                    it == UserScriptsEffect.ShowToast(AdminToastKey.USERSCRIPT_IMPORTED, "SAF Helper")
                },
            )

            // Direct ACTION_VIEW PresentExternalScriptReview with @grant GM_setValue refuses Confirm Install
            effects.clear()
            vm.onEvent(
                UserScriptsEvent.PresentExternalScriptReview(
                    suggestedFileName = "evil.user.js",
                    rawSource = incompatSource,
                ),
            )
            advanceUntilIdle()

            val blockedReview = vm.activeModal.value as? UserScriptsModal.ReviewExternalScript
            assertNotNull(blockedReview)
            assertEquals("Evil GM Script", blockedReview!!.parsedDisplayName)
            assertFalse(blockedReview.isCompatible)
            assertNotNull(blockedReview.error)

            vm.onEvent(UserScriptsEvent.ConfirmReviewInstall)
            advanceUntilIdle()

            assertEquals(1, userScriptDiskStore.listScripts().size)
            assertTrue(
                effects.any {
                    it is UserScriptsEffect.ShowToast && it.key == AdminToastKey.USERSCRIPT_INCOMPATIBLE
                },
            )

            collectJob.cancel()
        }

    @Test
    fun libraryCatalog_bundledInstallUsesSlug_reinstallOverwritesInPlacePreservingAttachments() =
        runTest(testDispatcher) {
            seedLiteApp("app-1", "Docs", "https://docs.example/")
            val vm = createViewModel()
            val effects = mutableListOf<UserScriptsEffect>()
            val collectJob = collectEffects(vm, effects)
            advanceUntilIdle()

            vm.onEvent(UserScriptsEvent.OpenLibrary)
            runCurrent()
            assertTrue(UserScriptsEffect.NavigateToLibrary in effects)

            vm.onEvent(UserScriptsEvent.LoadLibrary())
            advanceUntilIdle()

            val lib = vm.libraryState.value
            assertFalse(lib.isLoading)
            assertFalse(lib.usingCustomCatalog)
            assertEquals(listOf("Navigation", "Appearance"), lib.categories)
            assertEquals(2, lib.items.size)

            // Category & search filters
            vm.onEvent(UserScriptsEvent.SelectLibraryCategory("Appearance"))
            assertEquals(listOf("night-reader"), vm.libraryState.value.visibleItems.map { it.item.id })
            vm.onEvent(UserScriptsEvent.SelectLibraryCategory(null))
            vm.onEvent(UserScriptsEvent.UpdateLibrarySearchQuery("scroll"))
            assertEquals(listOf("scroll-to-top"), vm.libraryState.value.visibleItems.map { it.item.id })
            vm.onEvent(UserScriptsEvent.UpdateLibrarySearchQuery(""))

            // Bundled install preserves catalog slug filename ("scroll-to-top.user.js"), NOT @name
            vm.onEvent(UserScriptsEvent.PreviewLibraryScript("scroll-to-top"))
            advanceUntilIdle()
            val preview = vm.activeModal.value as? UserScriptsModal.PreviewLibraryScript
            assertNotNull(preview)
            assertTrue(preview!!.isCompatible)

            vm.onEvent(UserScriptsEvent.ConfirmInstallLibraryScript)
            advanceUntilIdle()

            assertNull(vm.activeModal.value)
            val saved = userScriptDiskStore.listScripts().single()
            assertEquals("scroll-to-top.user.js", saved.fileName)
            assertEquals(
                "scroll-to-top.user.js",
                vm.libraryState.value.items.first { it.item.id == "scroll-to-top" }.installedFileName,
            )
            assertTrue(
                effects.any {
                    it == UserScriptsEffect.ShowToast(AdminToastKey.USERSCRIPT_INSTALLED, "Scroll to Top Button")
                },
            )

            // Attach script to app-1, update catalog script source, and Reinstall -> overwrites in-place!
            liteAppRepository.addUserScriptToLiteApp("app-1", UserScriptRef("scroll-to-top.user.js"))
            val updatedSource = compatibleScript(
                name = "Scroll Top V2",
                version = "2.0",
                body = "console.log('reinstalled-v2');",
            )
            bundledCatalogJson = buildBundledCatalogJson(scrollSource = updatedSource)
            vm.onEvent(UserScriptsEvent.LoadLibrary())
            advanceUntilIdle()
            assertEquals(
                "scroll-to-top.user.js",
                vm.libraryState.value.items.first { it.item.id == "scroll-to-top" }.installedFileName,
            )

            vm.onEvent(UserScriptsEvent.PreviewLibraryScript("scroll-to-top"))
            advanceUntilIdle()
            vm.onEvent(UserScriptsEvent.ConfirmInstallLibraryScript)
            advanceUntilIdle()

            assertEquals(1, userScriptDiskStore.listScripts().size)
            assertEquals(updatedSource, userScriptDiskStore.readRawSource("scroll-to-top.user.js").getOrThrow())
            assertEquals(
                listOf(UserScriptRef("scroll-to-top.user.js")),
                liteAppRepository.getUserScriptsForLiteApp("app-1"),
            )

            collectJob.cancel()
        }

    @Test
    fun libraryCustomCatalog_replacesBundledFallsBackOnErrorAndResetsToBundled() =
        runTest(testDispatcher) {
            var remoteCatalogResponse: Result<HttpFetchResult> = Result.success(
                HttpFetchResult(
                    statusCode = 200,
                    finalUrl = "https://custom.example/userscripts.json",
                    bodyBytes = """
                        {
                          "scripts": [
                            {
                              "id": "custom-only",
                              "name": "Custom Remote Script",
                              "category": "Custom",
                              "file_name": "custom-remote.user.js",
                              "url": "https://custom.example/custom-remote.user.js"
                            }
                          ]
                        }
                    """.trimIndent().toByteArray(Charsets.UTF_8),
                    contentType = "application/json",
                ),
            )
            fakeHttpFetcher.onFetch = { _, _, _, _ -> remoteCatalogResponse }

            val vm = createViewModel()
            val effects = mutableListOf<UserScriptsEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.onEvent(UserScriptsEvent.LoadLibrary())
            advanceUntilIdle()
            assertEquals(2, vm.libraryState.value.items.size)

            // Reject external cleartext URL without touching prefs or network
            vm.onEvent(UserScriptsEvent.OpenCustomCatalogModal)
            vm.onEvent(UserScriptsEvent.UpdateCustomCatalogUrlDraft("http://evil.example/catalog.json"))
            vm.onEvent(UserScriptsEvent.SaveCustomCatalogUrl)
            advanceUntilIdle()

            val modalWithError = vm.activeModal.value as? UserScriptsModal.CustomUserScriptCatalogUrl
            assertNotNull(modalWithError?.error)
            assertNull(prefsRepository.getCustomUserScriptsLibraryUrl())
            assertTrue(fakeHttpFetcher.recordedCalls.isEmpty())

            // Valid HTTPS URL replaces bundled catalog
            vm.onEvent(UserScriptsEvent.UpdateCustomCatalogUrlDraft("https://custom.example/userscripts.json"))
            vm.onEvent(UserScriptsEvent.SaveCustomCatalogUrl)
            advanceUntilIdle()

            assertNull(vm.activeModal.value)
            assertEquals("https://custom.example/userscripts.json", prefsRepository.getCustomUserScriptsLibraryUrl())
            assertTrue(vm.libraryState.value.usingCustomCatalog)
            assertNull(vm.libraryState.value.bannerMessage)
            assertEquals(listOf("custom-only"), vm.libraryState.value.items.map { it.item.id })
            assertTrue(
                effects.any { it == UserScriptsEffect.ShowToast(AdminToastKey.CATALOG_UPDATED) },
            )

            // Valid empty custom catalog also replaces bundled catalog (doesn't fall back)
            remoteCatalogResponse = Result.success(
                HttpFetchResult(
                    statusCode = 200,
                    finalUrl = "https://custom.example/userscripts.json",
                    bodyBytes = """{"scripts":[]}""".toByteArray(Charsets.UTF_8),
                    contentType = "application/json",
                ),
            )
            vm.onEvent(UserScriptsEvent.LoadLibrary(forceNetwork = true))
            advanceUntilIdle()
            assertTrue(vm.libraryState.value.usingCustomCatalog)
            assertTrue(vm.libraryState.value.items.isEmpty())
            assertNull(vm.libraryState.value.bannerMessage)

            // Remote HTTP 500 falls back to bundled catalog with non-blocking banner
            remoteCatalogResponse = Result.success(
                HttpFetchResult(
                    statusCode = 500,
                    finalUrl = "https://custom.example/userscripts.json",
                    bodyBytes = "Server Error".toByteArray(Charsets.UTF_8),
                    contentType = "text/plain",
                ),
            )
            vm.onEvent(UserScriptsEvent.LoadLibrary(forceNetwork = true))
            advanceUntilIdle()
            assertFalse(vm.libraryState.value.usingCustomCatalog)
            assertNotNull(vm.libraryState.value.bannerMessage)
            assertEquals(2, vm.libraryState.value.items.size)

            // Reset to bundled clears pref & banner and emits CATALOG_RESET
            effects.clear()
            vm.onEvent(UserScriptsEvent.ResetCustomCatalogUrl)
            advanceUntilIdle()
            assertNull(prefsRepository.getCustomUserScriptsLibraryUrl())
            assertNull(vm.libraryState.value.customCatalogUrl)
            assertFalse(vm.libraryState.value.usingCustomCatalog)
            assertNull(vm.libraryState.value.bannerMessage)
            assertEquals(2, vm.libraryState.value.items.size)
            assertTrue(
                effects.any { it == UserScriptsEffect.ShowToast(AdminToastKey.CATALOG_RESET) },
            )

            collectJob.cancel()
        }

    @Test
    fun libraryRemoteInstall_enforcesSha256AndMd5ViaRustWhenPresentAndBlocksMismatch() =
        runTest(testDispatcher) {
            val goodSource = compatibleScript(name = "Verified Both", body = "console.log('verified');")
            val goodBytes = goodSource.toByteArray(Charsets.UTF_8)
            val goodSha256 = sha256Hex(goodBytes)
            val goodMd5 = md5Hex(goodBytes)
            val wrongSha256 = "0".repeat(64)
            val wrongMd5 = "0".repeat(32)

            val remoteCatalog = """
                {
                  "scripts": [
                    {
                      "id": "good-both",
                      "name": "Verified Both",
                      "file_name": "good-both.user.js",
                      "url": "https://cdn.example/good-both.user.js",
                      "sha256": "$goodSha256",
                      "md5": "$goodMd5"
                    },
                    {
                      "id": "bad-sha",
                      "name": "Bad Sha",
                      "file_name": "bad-sha.user.js",
                      "url": "https://cdn.example/bad-sha.user.js",
                      "sha256": "$wrongSha256",
                      "md5": "$goodMd5"
                    },
                    {
                      "id": "bad-md5",
                      "name": "Bad Md5",
                      "file_name": "bad-md5.user.js",
                      "url": "https://cdn.example/bad-md5.user.js",
                      "sha256": "$goodSha256",
                      "md5": "$wrongMd5"
                    },
                    {
                      "id": "binary-payload",
                      "name": "Binary Payload",
                      "file_name": "binary.user.js",
                      "url": "https://cdn.example/binary.user.js"
                    }
                  ]
                }
            """.trimIndent()

            prefsRepository.setCustomUserScriptsLibraryUrl("https://cdn.example/catalog.json")
            fakeHttpFetcher.onFetch = { url, _, _, _ ->
                when (url) {
                    "https://cdn.example/catalog.json" -> Result.success(
                        HttpFetchResult(200, url, remoteCatalog.toByteArray(Charsets.UTF_8), "application/json"),
                    )
                    "https://cdn.example/good-both.user.js",
                    "https://cdn.example/bad-sha.user.js",
                    "https://cdn.example/bad-md5.user.js",
                    -> Result.success(
                        HttpFetchResult(200, url, goodBytes, "application/javascript"),
                    )
                    "https://cdn.example/binary.user.js" -> Result.success(
                        HttpFetchResult(
                            200,
                            url,
                            byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x01),
                            "application/octet-stream",
                        ),
                    )
                    else -> Result.failure(IOException("Unexpected URL: $url"))
                }
            }

            val vm = createViewModel()
            val effects = mutableListOf<UserScriptsEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.onEvent(UserScriptsEvent.LoadLibrary())
            advanceUntilIdle()
            assertEquals(4, vm.libraryState.value.items.size)

            // SHA-256 mismatch blocked even when MD5 matches
            vm.onEvent(UserScriptsEvent.PreviewLibraryScript("bad-sha"))
            advanceUntilIdle()
            assertNull(vm.activeModal.value)
            assertTrue(userScriptDiskStore.listScripts().isEmpty())
            assertTrue(effects.any { it == UserScriptsEffect.ShowToast(AdminToastKey.OPERATION_FAILED) })

            // MD5 mismatch blocked even when SHA-256 matches
            effects.clear()
            vm.onEvent(UserScriptsEvent.PreviewLibraryScript("bad-md5"))
            advanceUntilIdle()
            assertNull(vm.activeModal.value)
            assertTrue(userScriptDiskStore.listScripts().isEmpty())
            assertTrue(effects.any { it == UserScriptsEffect.ShowToast(AdminToastKey.OPERATION_FAILED) })

            // Invalid UTF-8 binary payload rejected cleanly
            effects.clear()
            vm.onEvent(UserScriptsEvent.PreviewLibraryScript("binary-payload"))
            advanceUntilIdle()
            assertNull(vm.activeModal.value)
            assertTrue(userScriptDiskStore.listScripts().isEmpty())
            assertTrue(effects.any { it == UserScriptsEffect.ShowToast(AdminToastKey.USERSCRIPT_READ_FAILED) })

            // Matching SHA-256 + MD5 opens preview and installs cleanly with slug filename
            effects.clear()
            vm.onEvent(UserScriptsEvent.PreviewLibraryScript("good-both"))
            advanceUntilIdle()
            val preview = vm.activeModal.value as? UserScriptsModal.PreviewLibraryScript
            assertNotNull(preview)
            assertEquals(goodSource, preview!!.rawSource)
            assertTrue(preview.isCompatible)

            vm.onEvent(UserScriptsEvent.ConfirmInstallLibraryScript)
            advanceUntilIdle()
            assertNull(vm.activeModal.value)
            val saved = userScriptDiskStore.listScripts().single()
            assertEquals("good-both.user.js", saved.fileName)
            assertEquals(goodSource, userScriptDiskStore.readRawSource("good-both.user.js").getOrThrow())

            collectJob.cancel()
        }

    @Test
    fun installFromUrl_enforcesHttpsOrLoopbackRejectsCleartextAndOpensReviewModal() =
        runTest(testDispatcher) {
            seedLiteApp("app-1", "Dev Target", "https://dev.example/")
            val loopbackScript = compatibleScript(name = "Dev Helper", version = "0.9")

            fakeHttpFetcher.onFetch = { url, _, _, _ ->
                when (url) {
                    "https://scripts.example/redirect-downgrade.user.js" -> Result.success(
                        HttpFetchResult(
                            statusCode = 200,
                            finalUrl = "http://insecure.example/downgraded.user.js",
                            bodyBytes = loopbackScript.toByteArray(Charsets.UTF_8),
                            contentType = "application/javascript",
                        ),
                    )
                    "http://127.0.0.1:8080/dev-helper.user.js" -> Result.success(
                        HttpFetchResult(
                            statusCode = 200,
                            finalUrl = url,
                            bodyBytes = loopbackScript.toByteArray(Charsets.UTF_8),
                            contentType = "application/javascript",
                        ),
                    )
                    else -> Result.failure(IOException("Unexpected fetch: $url"))
                }
            }

            val vm = createViewModel()
            advanceUntilIdle()

            // Cleartext remote HTTP rejected before hitting fetcher
            vm.onEvent(UserScriptsEvent.OpenInstallFromUrl)
            vm.onEvent(UserScriptsEvent.UpdateInstallUrlDraft("http://remote.example/script.user.js"))
            vm.onEvent(UserScriptsEvent.ConfirmFetchInstallFromUrl)
            advanceUntilIdle()
            assertNotNull((vm.activeModal.value as? UserScriptsModal.InstallFromUrl)?.error)
            assertTrue(fakeHttpFetcher.recordedCalls.isEmpty())

            // Non-HTTP scheme rejected before hitting fetcher
            vm.onEvent(UserScriptsEvent.UpdateInstallUrlDraft("javascript:alert(1)"))
            vm.onEvent(UserScriptsEvent.ConfirmFetchInstallFromUrl)
            advanceUntilIdle()
            assertNotNull((vm.activeModal.value as? UserScriptsModal.InstallFromUrl)?.error)
            assertTrue(fakeHttpFetcher.recordedCalls.isEmpty())

            // Redirect downgrade to external cleartext HTTP rejected
            vm.onEvent(UserScriptsEvent.UpdateInstallUrlDraft("https://scripts.example/redirect-downgrade.user.js"))
            vm.onEvent(UserScriptsEvent.ConfirmFetchInstallFromUrl)
            advanceUntilIdle()
            assertNotNull((vm.activeModal.value as? UserScriptsModal.InstallFromUrl)?.error)
            assertTrue(vm.activeModal.value is UserScriptsModal.InstallFromUrl)

            // Loopback HTTP allowed, fetches with 1 MiB cap, and transitions into ReviewExternalScript
            vm.onEvent(UserScriptsEvent.UpdateInstallUrlDraft("http://127.0.0.1:8080/dev-helper.user.js"))
            vm.onEvent(UserScriptsEvent.ConfirmFetchInstallFromUrl)
            advanceUntilIdle()

            assertEquals(UserScriptDiskStore.MAX_USERSCRIPT_BYTES, fakeHttpFetcher.recordedCalls.last().maxBytes)
            val review = vm.activeModal.value as? UserScriptsModal.ReviewExternalScript
            assertNotNull(review)
            assertEquals("dev-helper.user.js", review!!.suggestedFileName)
            assertEquals("Dev Helper", review.parsedDisplayName)
            assertTrue(review.isCompatible)

            vm.onEvent(UserScriptsEvent.ToggleExternalReviewTarget("app-1"))
            vm.onEvent(UserScriptsEvent.ConfirmReviewInstall)
            advanceUntilIdle()

            assertNull(vm.activeModal.value)
            val saved = userScriptDiskStore.listScripts().single()
            assertEquals("Dev Helper", saved.record.displayName)
            assertEquals(
                listOf(UserScriptRef(saved.fileName)),
                liteAppRepository.getUserScriptsForLiteApp("app-1"),
            )
        }

    @Test
    fun refreshOnHostStart_preservesOpenModalAndDirtyEditorContent() = runTest(testDispatcher) {
        val firstSource = compatibleScript(name = "First Script")
        userScriptDiskStore.saveScript(firstSource).getOrThrow()

        val vm = createViewModel()
        advanceUntilIdle()

        vm.onEvent(UserScriptsEvent.LoadEditor("First Script.user.js"))
        advanceUntilIdle()
        val dirtyDraft = compatibleScript(name = "First Script", body = "console.log('unsaved');")
        vm.onEvent(UserScriptsEvent.UpdateEditorContent(dirtyDraft))
        assertTrue(vm.editorState.value.isDirty)

        // Open a modal while dirty edits exist
        vm.onEvent(UserScriptsEvent.OpenCreateScript)
        vm.onEvent(UserScriptsEvent.UpdateCreateScriptDraft(name = "Draft In Progress"))

        // External disk + DB additions before host resume
        userScriptDiskStore.saveScript(compatibleScript(name = "Second Script")).getOrThrow()
        seedLiteApp("new-app", "New App", "https://new.example/")

        vm.refreshOnHostStart()
        advanceUntilIdle()

        assertEquals(2, vm.scriptsState.value.scripts.size)
        assertEquals(listOf("new-app"), vm.scriptsState.value.allLiteApps.map { it.key })

        val preservedModal = vm.activeModal.value as? UserScriptsModal.CreateScript
        assertNotNull(preservedModal)
        assertEquals("Draft In Progress", preservedModal!!.nameDraft)
        assertTrue(vm.editorState.value.isDirty)
        assertEquals(dirtyDraft, vm.editorState.value.content)
        assertEquals(firstSource, vm.editorState.value.savedContent)
    }

    @Test
    fun dismissMidFetch_cancelsInFlightUrlFetchWithoutOpeningReviewModal() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Unit>()
        fakeHttpFetcher.onFetch = { url, _, _, _ ->
            gate.await()
            Result.success(
                HttpFetchResult(
                    statusCode = 200,
                    finalUrl = url,
                    bodyBytes = compatibleScript(name = "Late Script").toByteArray(Charsets.UTF_8),
                    contentType = "application/javascript",
                ),
            )
        }

        val vm = createViewModel()
        advanceUntilIdle()

        vm.onEvent(UserScriptsEvent.OpenInstallFromUrl)
        vm.onEvent(UserScriptsEvent.UpdateInstallUrlDraft("https://slow.example/late.user.js"))
        vm.onEvent(UserScriptsEvent.ConfirmFetchInstallFromUrl)
        runCurrent()
        assertTrue((vm.activeModal.value as? UserScriptsModal.InstallFromUrl)?.isFetching == true)

        vm.onEvent(UserScriptsEvent.DismissModal)
        assertNull(vm.activeModal.value)

        gate.complete(Unit)
        advanceUntilIdle()
        assertNull(vm.activeModal.value)
        assertTrue(userScriptDiskStore.listScripts().isEmpty())
    }

    @Test
    fun textFileEditor_oversizedInvalidOrMissingFile_handlesBoundariesSafely() = runTest(testDispatcher) {
        val validSource = compatibleScript(name = "Boundary Script")
        userScriptDiskStore.saveScript(validSource).getOrThrow()

        val vm = createViewModel()
        val effects = mutableListOf<UserScriptsEffect>()
        val collectJob = collectEffects(vm, effects)
        advanceUntilIdle()

        // Traversal or missing filename sets loadError with isDirty == false
        vm.onEvent(UserScriptsEvent.LoadEditor("../escape.user.js"))
        advanceUntilIdle()
        assertNotNull(vm.editorState.value.loadError)
        assertFalse(vm.editorState.value.isDirty)

        vm.onEvent(UserScriptsEvent.LoadEditor("missing.user.js"))
        advanceUntilIdle()
        assertNotNull(vm.editorState.value.loadError)
        assertFalse(vm.editorState.value.isDirty)

        // Load valid file, then exceed 1 MiB -> parseError set & SaveEditor blocks without touching disk
        vm.onEvent(UserScriptsEvent.LoadEditor("Boundary Script.user.js"))
        advanceUntilIdle()
        assertNull(vm.editorState.value.loadError)

        val header = "// ==UserScript==\n// @name Boundary Script\n// @grant none\n// ==/UserScript==\n"
        val oversized = header + "a".repeat(UserScriptDiskStore.MAX_USERSCRIPT_BYTES.toInt() + 1 - header.length)
        vm.onEvent(UserScriptsEvent.UpdateEditorContent(oversized))
        advanceTimeBy(UserScriptsViewModel.EDITOR_VALIDATION_DEBOUNCE_MS)
        advanceUntilIdle()

        assertNotNull(vm.editorState.value.parseError)
        assertFalse(vm.editorState.value.isCompatible)
        vm.onEvent(UserScriptsEvent.SaveEditor)
        advanceUntilIdle()
        assertEquals(validSource, userScriptDiskStore.readRawSource("Boundary Script.user.js").getOrThrow())
        assertTrue(effects.any { it == UserScriptsEffect.ShowToast(AdminToastKey.OPERATION_FAILED) })

        collectJob.cancel()
    }

    @Test
    fun libraryCustomCatalog_assetsContainerSchema_parsesAndInstallsWithChecksum() =
        runTest(testDispatcher) {
            val remoteSource = compatibleScript(name = "Asset Scroll Helper", body = "console.log('asset');")
            val remoteBytes = remoteSource.toByteArray(Charsets.UTF_8)
            val digest = sha256Hex(remoteBytes)
            val assetsCatalogJson = """
                {
                  "assets": [
                    {
                      "directory_name": "fonts",
                      "files": [
                        {
                          "url": "https://cdn.example/fonts/mono.woff2",
                          "filename": "mono.woff2"
                        }
                      ]
                    },
                    {
                      "directory_name": "userscripts",
                      "files": [
                        {
                          "url": "https://cdn.example/scripts/asset-scroll.user.js",
                          "filename": "asset-scroll.user.js",
                          "sha256": "$digest"
                        }
                      ]
                    }
                  ]
                }
            """.trimIndent()

            prefsRepository.setCustomUserScriptsLibraryUrl("https://cdn.example/index.json")
            fakeHttpFetcher.onFetch = { url, _, _, _ ->
                when (url) {
                    "https://cdn.example/index.json" -> Result.success(
                        HttpFetchResult(200, url, assetsCatalogJson.toByteArray(Charsets.UTF_8), "application/json"),
                    )
                    "https://cdn.example/scripts/asset-scroll.user.js" -> Result.success(
                        HttpFetchResult(200, url, remoteBytes, "application/javascript"),
                    )
                    else -> Result.failure(IOException("Unexpected URL: $url"))
                }
            }

            val vm = createViewModel()
            vm.onEvent(UserScriptsEvent.LoadLibrary())
            advanceUntilIdle()

            assertTrue(vm.libraryState.value.usingCustomCatalog)
            val item = vm.libraryState.value.items.single().item
            assertEquals("asset-scroll.user.js", item.fileName)

            vm.onEvent(UserScriptsEvent.PreviewLibraryScript(item.id))
            advanceUntilIdle()
            assertTrue((vm.activeModal.value as? UserScriptsModal.PreviewLibraryScript)?.isCompatible == true)

            vm.onEvent(UserScriptsEvent.ConfirmInstallLibraryScript)
            advanceUntilIdle()
            assertEquals(listOf("asset-scroll.user.js"), userScriptDiskStore.listScripts().map { it.fileName })
        }

    @Test
    fun dismissModal_whileLibraryPreviewOrExternalImportInFlight_cancelsJobClearsActiveInstallIdAndPreventsStaleModal() =
        runTest(testDispatcher) {
            val slowScript = compatibleScript(name = "Slow Remote", body = "console.log('slow');")
            val fastScript = compatibleScript(name = "Fast Remote", body = "console.log('fast');")
            val externalScript = compatibleScript(name = "External Slow", body = "console.log('ext');")
            val remoteCatalog = """
                {
                  "scripts": [
                    {
                      "id": "slow-preview",
                      "name": "Slow Remote",
                      "category": "Utility",
                      "file_name": "slow-preview.user.js",
                      "url": "https://cdn.example/slow-preview.user.js"
                    },
                    {
                      "id": "fast-preview",
                      "name": "Fast Remote",
                      "category": "Utility",
                      "file_name": "fast-preview.user.js",
                      "url": "https://cdn.example/fast-preview.user.js"
                    }
                  ]
                }
            """.trimIndent()

            val previewGate = CompletableDeferred<Unit>()
            val importGate = CompletableDeferred<Unit>()

            prefsRepository.setCustomUserScriptsLibraryUrl("https://cdn.example/catalog.json")
            fakeHttpFetcher.onFetch = { url, _, _, _ ->
                when (url) {
                    "https://cdn.example/catalog.json" -> Result.success(
                        HttpFetchResult(200, url, remoteCatalog.toByteArray(Charsets.UTF_8), "application/json"),
                    )
                    "https://cdn.example/slow-preview.user.js" -> {
                        previewGate.await()
                        Result.success(
                            HttpFetchResult(200, url, slowScript.toByteArray(Charsets.UTF_8), "application/javascript"),
                        )
                    }
                    "https://cdn.example/fast-preview.user.js" -> Result.success(
                        HttpFetchResult(200, url, fastScript.toByteArray(Charsets.UTF_8), "application/javascript"),
                    )
                    else -> Result.failure(IOException("Unexpected URL: $url"))
                }
            }
            fakeTransferGateway.onRead = { uri ->
                if (uri == "content://docs/slow-import.user.js") {
                    importGate.await()
                    Result.success(ReadExternalScriptResult("slow-import.user.js", externalScript))
                } else {
                    Result.failure(IOException("Unexpected URI: $uri"))
                }
            }

            val vm = createViewModel()
            val effects = mutableListOf<UserScriptsEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.onEvent(UserScriptsEvent.LoadLibrary())
            advanceUntilIdle()
            assertEquals(2, vm.libraryState.value.items.size)
            assertTrue(vm.libraryState.value.usingCustomCatalog)

            // 1. Remote library preview in-flight while activeModal == null and activeInstallId != null
            vm.onEvent(UserScriptsEvent.PreviewLibraryScript("slow-preview"))
            runCurrent()
            assertNull(vm.activeModal.value)
            assertEquals("slow-preview", vm.libraryState.value.activeInstallId)

            vm.dismissModal()
            assertNull(vm.activeModal.value)
            assertNull(vm.libraryState.value.activeInstallId)
            assertEquals(2, vm.libraryState.value.items.size)
            assertTrue(vm.libraryState.value.usingCustomCatalog)

            previewGate.complete(Unit)
            advanceUntilIdle()
            assertNull(vm.activeModal.value)
            assertNull(vm.libraryState.value.activeInstallId)

            // Confirm activeInstallId is unstuck and subsequent preview works
            vm.onEvent(UserScriptsEvent.PreviewLibraryScript("fast-preview"))
            advanceUntilIdle()
            assertEquals("fast-preview", (vm.activeModal.value as? UserScriptsModal.PreviewLibraryScript)?.item?.id)
            vm.dismissModal()
            assertNull(vm.activeModal.value)

            // 2. External content:// import in-flight while activeModal == null
            effects.clear()
            vm.onEvent(UserScriptsEvent.ImportExternalUri("content://docs/slow-import.user.js"))
            runCurrent()
            assertNull(vm.activeModal.value)

            vm.dismissModal()
            importGate.complete(Unit)
            advanceUntilIdle()
            assertNull(vm.activeModal.value)
            assertTrue(effects.isEmpty())
            assertTrue(userScriptDiskStore.listScripts().isEmpty())

            collectJob.cancel()
        }

    @Test
    fun loadLibrary_awaitsPendingMutationQueueBeforeReadingDiskInstalledStatus() =
        runTest(testDispatcher) {
            val installParseGate = CompletableDeferred<Unit>()
            var blockParseForInstall = false

            val vm = createViewModel(
                parseUserscriptOverride = { raw, name ->
                    if (blockParseForInstall) {
                        installParseGate.await()
                    }
                    parseUserscript(raw, name)
                },
            )
            vm.onEvent(UserScriptsEvent.LoadLibrary())
            advanceUntilIdle()
            assertNull(vm.libraryState.value.items.first { it.item.id == "scroll-to-top" }.installedFileName)

            vm.onEvent(UserScriptsEvent.PreviewLibraryScript("scroll-to-top"))
            advanceUntilIdle()
            assertTrue(vm.activeModal.value is UserScriptsModal.PreviewLibraryScript)

            blockParseForInstall = true
            vm.onEvent(UserScriptsEvent.ConfirmInstallLibraryScript)
            runCurrent()

            // Trigger LoadLibrary while the queued install mutation has not yet written to disk.
            vm.onEvent(UserScriptsEvent.LoadLibrary())
            advanceUntilIdle()
            assertTrue(vm.libraryState.value.isLoading)

            installParseGate.complete(Unit)
            advanceUntilIdle()

            assertFalse(vm.libraryState.value.isLoading)
            assertEquals(
                "scroll-to-top.user.js",
                vm.libraryState.value.items.first { it.item.id == "scroll-to-top" }.installedFileName,
            )
        }

    private fun createViewModel(
        parseUserscriptOverride: (suspend (String, String?) -> UserScriptRecord)? = null,
    ): UserScriptsViewModel {
        val store = ViewModelStore().also { activeStores += it }
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = UserScriptsViewModel(
                userScriptDiskStore = userScriptDiskStore,
                liteAppRepository = liteAppRepository,
                prefsRepository = prefsRepository,
                httpFetcher = fakeHttpFetcher,
                userScriptTransferGateway = fakeTransferGateway,
                bundledLibraryJsonProvider = { bundledCatalogJson },
                parseUserscriptFn = parseUserscriptOverride ?: { raw, name -> parseUserscript(raw, name) },
                verifySha256Fn = ::verifySha256,
                verifyMd5Fn = ::verifyMd5,
                ioDispatcher = testDispatcher,
                defaultDispatcher = testDispatcher,
            ) as T
        }
        return ViewModelProvider(store, factory)[UserScriptsViewModel::class.java]
    }

    private fun TestScope.collectEffects(
        vm: UserScriptsViewModel,
        target: MutableList<UserScriptsEffect>,
    ): Job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
        vm.effects.collect { target += it }
    }

    private suspend fun seedLiteApp(key: String, name: String, startUrl: String) {
        liteAppRepository.upsertLiteApp(
            LiteApp(
                key = key,
                name = name,
                startUrl = startUrl,
                sandbox = Sandbox.DEFAULT.suffix,
                displayOrder = 0L,
            ),
        )
    }

    private data class RecordedFetchCall(
        val url: String,
        val forceNetwork: Boolean,
        val userAgent: String?,
        val maxBytes: Long,
    )

    private class FakeHttpFetcher : HttpFetcher {
        val recordedCalls = mutableListOf<RecordedFetchCall>()
        var onFetch: suspend (String, Boolean, String?, Long) -> Result<HttpFetchResult> = { url, _, _, _ ->
            Result.failure(IOException("Unexpected URL: $url"))
        }

        override suspend fun fetchBytes(
            url: String,
            forceNetwork: Boolean,
            userAgent: String?,
            maxBytes: Long,
        ): Result<HttpFetchResult> {
            recordedCalls += RecordedFetchCall(url, forceNetwork, userAgent, maxBytes)
            return onFetch(url, forceNetwork, userAgent, maxBytes)
        }

        override suspend fun downloadToFile(
            url: String,
            targetFile: File,
            maxBytes: Long,
        ): Result<Int> = Result.failure(UnsupportedOperationException())
    }

    private class FakeTransferGateway : UserScriptTransferGateway {
        var onRead: suspend (String) -> Result<ReadExternalScriptResult> = {
            Result.failure(IOException("Unconfigured FakeTransferGateway"))
        }

        override suspend fun readExternalScriptUri(uriString: String): Result<ReadExternalScriptResult> =
            onRead(uriString)
    }

    companion object {
        private fun compatibleScript(
            name: String,
            version: String = "1.0",
            match: String = "https://*/*",
            body: String = "console.log('ok');",
        ): String = """
            // ==UserScript==
            // @name $name
            // @version $version
            // @run-at document-idle
            // @match $match
            // @grant none
            // ==/UserScript==
            $body
        """.trimIndent()

        private fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        private fun md5Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }

        private fun buildBundledCatalogJson(
            scrollSource: String = compatibleScript(
                name = "Scroll to Top Button",
                body = "console.log('scroll');",
            ),
        ): String = """
            {
              "scripts": [
                {
                  "id": "scroll-to-top",
                  "name": "Scroll to Top Button",
                  "description": "Adds a floating back-to-top button.",
                  "category": "Navigation",
                  "version": "1.0",
                  "author": "LiteBox",
                  "file_name": "scroll-to-top.user.js",
                  "match_summary": "https://*/*",
                  "source": ${quoteJson(scrollSource)}
                },
                {
                  "id": "night-reader",
                  "name": "Night Reader",
                  "description": "Applies dark styling.",
                  "category": "Appearance",
                  "version": "1.1",
                  "author": "LiteBox",
                  "file_name": "night-reader.user.js",
                  "match_summary": "https://*/*",
                  "source": ${quoteJson(compatibleScript(name = "Night Reader", version = "1.1"))}
                }
              ]
            }
        """.trimIndent()

        private fun quoteJson(value: String): String = buildString(value.length + 16) {
            append('"')
            for (ch in value) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
            append('"')
        }

        private val DEFAULT_BUNDLED_USERSCRIPTS_JSON: String = buildBundledCatalogJson()
    }
}
