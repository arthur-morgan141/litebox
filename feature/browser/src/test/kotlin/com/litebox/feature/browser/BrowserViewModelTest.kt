package com.litebox.feature.browser

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.litebox.core.database.DatabaseFactory
import com.litebox.core.database.LiteAppRepository
import com.litebox.core.database.litebox.LiteBoxDatabase
import com.litebox.core.database.prefs.PrefsDatabase
import com.litebox.core.model.BrowserDestination
import com.litebox.core.model.CoreWebViewSettings
import com.litebox.core.model.DayNightMode
import com.litebox.core.model.Endpoint
import com.litebox.core.model.EndpointRole
import com.litebox.core.model.LiteApp
import com.litebox.core.model.PendingUrlAction
import com.litebox.core.model.PermissionCategory
import com.litebox.core.model.PermissionState
import com.litebox.core.model.Permissions
import com.litebox.core.model.Sandbox
import com.litebox.core.model.ToolbarPosition
import com.litebox.core.model.UserScriptRef
import com.litebox.core.network.HttpFetchResult
import com.litebox.core.network.HttpFetcher
import com.litebox.core.prefs.PrefsRepository
import com.litebox.core.ui.icons.LiteAppIconStore
import com.litebox.core.webview.HttpAuthChallenge
import com.litebox.core.webview.PageBlockReason
import com.litebox.core.webview.SslCertificateInfo
import com.litebox.core.webview.SslErrorAction
import com.litebox.core.webview.WebNavigationError
import com.litebox.core.webview.WebViewPageMetadataEvent
import com.litebox.core.webview.userscripts.UserScriptDiskStore
import com.litebox.feature.browser.navigation.BrowserRoute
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
import uniffi.litebox_core.PageMetadata
import uniffi.litebox_core.WebManifestResult
import uniffi.litebox_core.parseUserscript
import uniffi.litebox_core.sanitizeFilename
import uniffi.litebox_core.selectMatchingScripts
import java.io.File
import java.io.IOException
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class BrowserViewModelTest {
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
        liteAppRepository = LiteAppRepository(
            database = DatabaseFactory.createLiteBoxDatabase(liteBoxDriver),
            driver = liteBoxDriver,
            ioDispatcher = testDispatcher,
        )
        prefsRepository = PrefsRepository(
            database = DatabaseFactory.createPrefsDatabase(prefsDriver),
            ioDispatcher = testDispatcher,
        )
        filesDir = tempFolder.newFolder("litebox-files")
        userScriptDiskStore = UserScriptDiskStore(
            filesDir = filesDir,
            parseUserscriptFn = { raw, name -> parseUserscript(raw, name) },
            sanitizeFilenameFn = ::sanitizeFilename,
            ioDispatcher = testDispatcher,
        )
        fakeHttpFetcher = FakeHttpFetcher()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        liteBoxDriver.close()
        prefsDriver.close()
    }

    @Test
    fun initialize_coldStartWithPendingUrl_consumesOnceWithoutDoubleLoadingAndAppliesGlobalThemeFallback() =
        runTest(testDispatcher) {
            val key = "news-12345678"
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = key,
                    name = "News",
                    startUrl = "https://news.example/",
                    settings = CoreWebViewSettings(dayNightMode = DayNightMode.SYSTEM),
                ),
            )
            liteAppRepository.putPendingUrl(
                PendingUrlAction(
                    liteAppKey = key,
                    url = "https://news.example/article/42",
                    navigateToSettings = false,
                ),
            )
            prefsRepository.setDarkMode(DayNightMode.NIGHT)

            val vm = createViewModel()
            val effects = mutableListOf<BrowserEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.initialize(
                BrowserLaunchParams(
                    liteAppKey = key,
                    initialUrl = "https://news.example/article/42",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()

            val loadEffects = effects.filterIsInstance<BrowserEffect.LoadWebUrl>()
            assertEquals(1, loadEffects.size)
            assertEquals(BrowserEffect.LoadWebUrl(WebViewTarget.MAIN, "https://news.example/article/42"), loadEffects.single())
            assertNull(liteAppRepository.consumePendingUrl(key))

            val state = vm.state.value
            assertTrue(state.isInitialized)
            assertEquals(DayNightMode.SYSTEM, state.settings.dayNightMode)
            assertEquals(DayNightMode.NIGHT, state.globalDayNightMode)
            assertEquals(DayNightMode.NIGHT, state.effectiveDayNightMode)

            val appliedSettings = effects.filterIsInstance<BrowserEffect.ApplyWebSettings>().last()
            assertEquals(DayNightMode.NIGHT, appliedSettings.settings.dayNightMode)
            assertFalse(appliedSettings.reload)

            collectJob.cancel()
        }

    @Test
    fun initialize_savedLiteAppInIncognito_loadsBookmarksAndSandboxSwitcherButNeverPersistsTogglesOrHidesRemember() =
        runTest(testDispatcher) {
            val key = "private-12345678"
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = key,
                    name = "Private App",
                    startUrl = "https://private.example/",
                    sandbox = Sandbox.INCOGNITO.suffix,
                    settings = CoreWebViewSettings(frameless = false, blockMalware = true),
                    permissions = Permissions(),
                ),
            )
            liteAppRepository.insertEndpoint(
                Endpoint(
                    liteAppKey = key,
                    role = EndpointRole.BOOKMARK,
                    url = "https://private.example/saved",
                    enabled = true,
                    name = "Saved Bookmark",
                ),
            )

            val vm = createViewModel(
                isIncognitoProcess = true,
                processSandbox = Sandbox.INCOGNITO,
            )
            val effects = mutableListOf<BrowserEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.initialize(
                BrowserLaunchParams(
                    liteAppKey = key,
                    initialUrl = "https://private.example/",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()

            val initState = vm.state.value
            assertTrue(initState.hasSavedLiteApp)
            assertTrue(initState.isIncognito)
            assertFalse(initState.canPersistSettings)
            assertTrue(initState.canSwitchSandbox)
            assertEquals(1, initState.bookmarks.size)
            assertEquals("Saved Bookmark", initState.bookmarks.single().name)

            // Quick settings update in-memory UI/WebView but NEVER persist to litebox.db.
            vm.onEvent(BrowserEvent.SetFrameless(true))
            vm.onEvent(BrowserEvent.SetBlockMalware(false))
            advanceUntilIdle()

            assertTrue(vm.state.value.settings.frameless)
            assertFalse(vm.state.value.settings.blockMalware)
            val persisted = liteAppRepository.getByKey(key)!!
            assertFalse(persisted.settings.frameless)
            assertTrue(persisted.settings.blockMalware)

            // Bookmarks cannot be added in Incognito.
            vm.onEvent(BrowserEvent.ConfirmAddBookmark("New", "https://private.example/new"))
            advanceUntilIdle()
            assertEquals(1, liteAppRepository.getEndpoints(key, EndpointRole.BOOKMARK).size)

            // SSL warning hides Remember option in Incognito.
            val sslActions = mutableListOf<SslErrorAction>()
            vm.onSslError(
                target = WebViewTarget.MAIN,
                info = sampleSslInfo(),
                respond = { sslActions += it },
            )
            val sslDialog = vm.state.value.activeDialog as BrowserDialogState.SslWarning
            assertFalse(sslDialog.canRememberOverride)

            // Attempting to submit remember = true in Incognito fails closed to Cancel.
            vm.onEvent(
                BrowserEvent.SubmitSslDecision(
                    requestId = sslDialog.requestId,
                    remember = true,
                    ttlSeconds = BrowserDialogState.SslWarning.DEFAULT_TTL_SECONDS,
                ),
            )
            assertEquals(listOf(SslErrorAction.Cancel), sslActions)

            // .user.js install is blocked in Incognito with toast.
            vm.onSpecialUserScriptUrl("https://scripts.example/hack.user.js")
            vm.onEvent(BrowserEvent.ConfirmInstallUserScript("https://scripts.example/hack.user.js"))
            advanceUntilIdle()

            assertTrue(userScriptDiskStore.listScripts().isEmpty())
            assertTrue(liteAppRepository.getUserScriptsForLiteApp(key).isEmpty())
            assertTrue(
                effects.any {
                    it is BrowserEffect.ShowToastMessageRes &&
                        it.key == BrowserToastKey.USERSCRIPT_INCOGNITO_DISABLED
                },
            )

            collectJob.cancel()
        }

    @Test
    fun popupCallbacks_isolatedFromMain_closingPopupRestoresMainStateWithoutLoss() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            val effects = mutableListOf<BrowserEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.initialize(
                BrowserLaunchParams(
                    liteAppKey = null,
                    initialUrl = "https://app.example/",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()

            vm.onPageStarted(WebViewTarget.MAIN, "https://app.example/", canGoBack = true, canGoForward = false)
            vm.onTitleChanged(WebViewTarget.MAIN, "Main App")
            vm.onPageFinished(WebViewTarget.MAIN, "https://app.example/", "Main App", canGoBack = true, canGoForward = false)

            vm.onCreatePopupWindow()
            assertTrue(vm.state.value.popupVisible)

            vm.onPageStarted(WebViewTarget.POPUP, "https://oauth.example/login", canGoBack = true, canGoForward = false)
            vm.onTitleChanged(WebViewTarget.POPUP, "OAuth Sign In")
            vm.onNavigationError(
                WebViewTarget.POPUP,
                WebNavigationError(
                    url = "https://oauth.example/login",
                    errorCode = -2,
                    description = "ERR_NAME_NOT_RESOLVED",
                    unsupportedScheme = false,
                ),
            )

            val duringPopup = vm.state.value
            assertEquals("https://oauth.example/login", duringPopup.displayedUrl)
            assertEquals("OAuth Sign In", duringPopup.displayedTitle)
            assertNotNull(duringPopup.activeErrorOverlay)
            assertEquals("https://app.example/", duringPopup.main.url)
            assertEquals("Main App", duringPopup.main.title)
            assertTrue(duringPopup.main.canGoBack)
            assertNull(duringPopup.main.errorOverlay)

            vm.onClosePopupWindow()
            val afterClose = vm.state.value
            assertNull(afterClose.popup)
            assertFalse(afterClose.popupVisible)
            assertEquals("https://app.example/", afterClose.displayedUrl)
            assertEquals("Main App", afterClose.displayedTitle)
            assertTrue(afterClose.displayedCanGoBack)
            assertNull(afterClose.activeErrorOverlay)

            collectJob.cancel()
        }

    @Test
    fun onRenderProcessGone_didCrashTrue_retainsReloadActionAndClearsOnClose() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            val effects = mutableListOf<BrowserEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.initialize(
                BrowserLaunchParams(
                    liteAppKey = null,
                    initialUrl = "https://app.example/feed",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()

            var reloadInvocations = 0
            vm.onRenderProcessGone(
                target = WebViewTarget.MAIN,
                didCrash = true,
                failingUrl = "https://app.example/feed",
                reloadAction = { reloadInvocations++ },
            )

            assertEquals(
                RendererCrashUiState("https://app.example/feed", WebViewTarget.MAIN),
                vm.state.value.main.rendererCrash,
            )

            vm.onEvent(BrowserEvent.ReloadCrashedRenderer)
            assertEquals(1, reloadInvocations)
            assertNull(vm.state.value.main.rendererCrash)
            assertTrue(effects.none { it is BrowserEffect.RetryFailedNavigation })

            // Retained closure was cleared on invocation, so repeating the event does nothing.
            vm.onEvent(BrowserEvent.ReloadCrashedRenderer)
            assertEquals(1, reloadInvocations)

            // Verify fail-closed cancellation for pending SSL, HTTP Auth, and Permission handlers on close/clear.
            val sslActions = mutableListOf<SslErrorAction>()
            var authCancelled = 0
            val permissionDecisions = mutableListOf<Boolean>()

            // Verify invalid TTL (-1L) fails closed while valid TTL (10_800L) succeeds when non-Incognito.
            vm.onSslError(WebViewTarget.MAIN, sampleSslInfo()) { sslActions += it }
            val invalidTtlRequestId = (vm.state.value.activeDialog as BrowserDialogState.SslWarning).requestId
            vm.onEvent(BrowserEvent.SubmitSslDecision(invalidTtlRequestId, remember = true, ttlSeconds = -1L))
            assertEquals(listOf(SslErrorAction.Cancel), sslActions)

            vm.onSslError(WebViewTarget.MAIN, sampleSslInfo()) { sslActions += it }
            val validTtlRequestId = (vm.state.value.activeDialog as BrowserDialogState.SslWarning).requestId
            vm.onEvent(
                BrowserEvent.SubmitSslDecision(
                    requestId = validTtlRequestId,
                    remember = true,
                    ttlSeconds = BrowserDialogState.SslWarning.DEFAULT_TTL_SECONDS,
                ),
            )
            assertTrue(sslActions.last() is SslErrorAction.ProceedAndRemember)

            // Open pending handlers and leave them unresponded, then clearPendingHandlers() (simulating onCleared / onDestroy).
            vm.onSslError(WebViewTarget.MAIN, sampleSslInfo()) { sslActions += it }
            vm.onHttpAuthRequest(
                target = WebViewTarget.MAIN,
                challenge = HttpAuthChallenge("app.example", "Members"),
                proceed = { _, _ -> },
                cancel = { authCancelled++ },
            )
            vm.onRequestPermission(
                target = WebViewTarget.MAIN,
                category = PermissionCategory.LOCATION,
                resources = arrayOf("https://app.example"),
                onDecision = { permissionDecisions += it },
            )

            vm.clearPendingHandlers()

            assertEquals(SslErrorAction.Cancel, sslActions.last())
            assertEquals(1, authCancelled)
            assertEquals(listOf(false), permissionDecisions)

            // Verify DismissDialog cancels pending handler fail-closed.
            vm.onHttpAuthRequest(
                target = WebViewTarget.MAIN,
                challenge = HttpAuthChallenge("app.example", "Dismiss"),
                proceed = { _, _ -> },
                cancel = { authCancelled++ },
            )
            vm.onEvent(BrowserEvent.DismissDialog)
            assertEquals(2, authCancelled)
            assertNull(vm.state.value.activeDialog)

            // Verify real ViewModel.onCleared() via ViewModelStore.clear() cancels pending handlers fail-closed.
            val store = ViewModelStore()
            val storedVm = ViewModelProvider(
                store,
                object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>): T = createViewModel() as T
                },
            )[BrowserViewModel::class.java]
            val clearedSslActions = mutableListOf<SslErrorAction>()
            storedVm.onSslError(WebViewTarget.MAIN, sampleSslInfo()) { clearedSslActions += it }
            store.clear()
            assertEquals(listOf(SslErrorAction.Cancel), clearedSslActions)

            collectJob.cancel()
        }

    @Test
    fun quickSettings_desktopModeReloadsWhileLiveTogglesDoNot_andSandboxSwitchQueuesPendingUrl() =
        runTest(testDispatcher) {
            val key = "social-12345678"
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = key,
                    name = "Social",
                    startUrl = "https://social.example/",
                    sandbox = Sandbox.DEFAULT.suffix,
                ),
            )

            val vm = createViewModel()
            val effects = mutableListOf<BrowserEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.initialize(
                BrowserLaunchParams(
                    liteAppKey = key,
                    initialUrl = "https://social.example/home",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()
            vm.onPageFinished(WebViewTarget.MAIN, "https://social.example/home", "Home", canGoBack = false, canGoForward = false)
            effects.clear()

            vm.onEvent(BrowserEvent.SetFrameless(true))
            vm.onEvent(BrowserEvent.SetBlockMalware(false))
            vm.onEvent(BrowserEvent.SetTextZoom(140))
            advanceUntilIdle()

            val liveApplies = effects.filterIsInstance<BrowserEffect.ApplyWebSettings>()
            assertEquals(3, liveApplies.size)
            assertTrue(liveApplies.all { !it.reload })
            assertEquals(140, liveApplies.last().settings.textZoom)

            effects.clear()
            vm.onEvent(BrowserEvent.SetDesktopMode(true))
            advanceUntilIdle()

            val desktopApply = effects.filterIsInstance<BrowserEffect.ApplyWebSettings>().single()
            assertTrue(desktopApply.reload)
            assertEquals(CoreWebViewSettings.USER_AGENT_DESKTOP, desktopApply.settings.userAgent)

            effects.clear()
            vm.onEvent(BrowserEvent.SelectSandbox(Sandbox.RED))
            advanceUntilIdle()

            val updatedApp = liteAppRepository.getByKey(key)!!
            assertEquals(Sandbox.RED.suffix, updatedApp.sandbox)
            val pending = liteAppRepository.consumePendingUrl(key)
            assertNotNull(pending)
            assertEquals("https://social.example/home", pending!!.url)
            assertFalse(pending.navigateToSettings)

            val relaunch = effects.filterIsInstance<BrowserEffect.RelaunchInSandbox>().single()
            assertEquals(key, relaunch.launchRequest.liteAppKey)
            assertEquals("https://social.example/home", relaunch.launchRequest.url)
            assertTrue(effects.any { it is BrowserEffect.FinishTask })

            collectJob.cancel()
        }

    @Test
    fun userScriptInstall_nonIncognitoHttpsCompatible_savesAttachesAndMatchesAllThreePhases() =
        runTest(testDispatcher) {
            val key = "app-12345678"
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = key,
                    name = "App",
                    startUrl = "https://app.example/",
                ),
            )

            // Pre-save DOCUMENT_START, DOCUMENT_END, and non-matching scripts on disk.
            userScriptDiskStore.saveScript(
                """
                // ==UserScript==
                // @name Early Hook
                // @match https://app.example/*
                // @run-at document-start
                // @grant none
                // ==/UserScript==
                console.log("start");
                """.trimIndent(),
            ).getOrThrow()
            userScriptDiskStore.saveScript(
                """
                // ==UserScript==
                // @name Dom Hook
                // @match https://app.example/*
                // @run-at document-end
                // @grant none
                // ==/UserScript==
                console.log("end");
                """.trimIndent(),
            ).getOrThrow()
            userScriptDiskStore.saveScript(
                """
                // ==UserScript==
                // @name Other Site Only
                // @match https://other.example/*
                // @run-at document-idle
                // @grant none
                // ==/UserScript==
                console.log("other");
                """.trimIndent(),
            ).getOrThrow()

            val idleScriptUrl = "https://cdn.example/idle-helper.user.js"
            fakeHttpFetcher.bytesResponses[idleScriptUrl] = HttpFetchResult(
                statusCode = 200,
                finalUrl = idleScriptUrl,
                bodyBytes = """
                    // ==UserScript==
                    // @name Idle Helper
                    // @match https://app.example/*
                    // @run-at document-idle
                    // @grant none
                    // ==/UserScript==
                    console.log("idle");
                """.trimIndent().toByteArray(Charsets.UTF_8),
                contentType = "application/javascript",
            )

            val vm = createViewModel()
            val effects = mutableListOf<BrowserEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.initialize(
                BrowserLaunchParams(
                    liteAppKey = key,
                    initialUrl = "https://app.example/dashboard",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()

            vm.onSpecialUserScriptUrl(idleScriptUrl)
            assertEquals(BrowserDialogState.InstallUserScript(idleScriptUrl), vm.state.value.activeDialog)

            vm.onEvent(BrowserEvent.ConfirmInstallUserScript(idleScriptUrl))
            advanceUntilIdle()

            val attached = liteAppRepository.getUserScriptsForLiteApp(key)
            assertEquals(listOf(UserScriptRef("Idle Helper.user.js")), attached)

            val updatedScriptsEffect = effects.filterIsInstance<BrowserEffect.UpdateWebUserScripts>().last()
            assertEquals(listOf("Idle Helper.user.js"), updatedScriptsEffect.records.map { it.fileName })

            val matchingNames = vm.state.value.matchingPageScripts.map { it.fileName }.toSet()
            assertEquals(
                setOf("Early Hook.user.js", "Dom Hook.user.js", "Idle Helper.user.js"),
                matchingNames,
            )

            collectJob.cancel()
        }

    @Test
    fun onStart_afterCrossProcessPrefsAndLiteAppMutation_refreshesAndConsumesPendingUrl() =
        runTest(testDispatcher) {
            val key = "work-12345678"
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = key,
                    name = "Work",
                    startUrl = "https://work.example/",
                    themeColorHex = "#112233",
                    settings = CoreWebViewSettings(dayNightMode = DayNightMode.SYSTEM),
                ),
            )
            prefsRepository.setDarkMode(DayNightMode.NIGHT)

            val vm = createViewModel()
            val effects = mutableListOf<BrowserEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.initialize(
                BrowserLaunchParams(
                    liteAppKey = key,
                    initialUrl = "https://work.example/",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()
            effects.clear()

            // Simulate cross-process edits made in :main AdminActivity while browser process was backgrounded.
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = key,
                    name = "Work Updated",
                    startUrl = "https://work.example/",
                    themeColorHex = "#445566",
                    settings = CoreWebViewSettings(dayNightMode = DayNightMode.SYSTEM, blockPopups = true),
                ),
            )
            liteAppRepository.insertEndpoint(
                Endpoint(
                    liteAppKey = key,
                    role = EndpointRole.BOOKMARK,
                    url = "https://work.example/inbox",
                    enabled = true,
                    name = "Inbox",
                ),
            )
            prefsRepository.setDarkMode(DayNightMode.DAY)
            prefsRepository.setToolbarPosition(ToolbarPosition.BOTTOM)
            liteAppRepository.putPendingUrl(
                PendingUrlAction(
                    liteAppKey = key,
                    url = "https://work.example/fresh",
                    navigateToSettings = false,
                ),
            )

            vm.onHostStart()
            advanceUntilIdle()

            val refreshed = vm.state.value
            assertEquals("Work Updated", refreshed.liteAppName)
            assertEquals("#445566", refreshed.themeColorHex)
            assertTrue(refreshed.settings.blockPopups)
            assertEquals(ToolbarPosition.BOTTOM, refreshed.toolbarPosition)
            assertEquals(DayNightMode.DAY, refreshed.effectiveDayNightMode)
            assertEquals(listOf("Inbox"), refreshed.bookmarks.map { it.name })
            assertNull(liteAppRepository.consumePendingUrl(key))

            assertTrue(effects.any { it == BrowserEffect.LoadWebUrl(WebViewTarget.MAIN, "https://work.example/fresh") })
            assertTrue(
                effects.any {
                    it is BrowserEffect.ApplyWebSettings &&
                        it.settings.dayNightMode == DayNightMode.DAY &&
                        it.settings.blockPopups
                },
            )

            collectJob.cancel()
        }

    @Test
    fun initialize_coldStartReaderDestination_skipsEagerWebLoadAndSetsReaderRoute() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            val effects = mutableListOf<BrowserEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.initialize(
                BrowserLaunchParams(
                    liteAppKey = null,
                    initialUrl = "https://blog.example/post",
                    destination = BrowserDestination.READER,
                ),
            )
            advanceUntilIdle()

            assertTrue(effects.none { it is BrowserEffect.LoadWebUrl })
            assertEquals(BrowserRoute.Reader("https://blog.example/post"), vm.state.value.currentRoute)
            assertFalse(vm.state.value.main.hasLoadedAnyPage)
            assertTrue(effects.contains(BrowserEffect.NavigateTo(BrowserRoute.Reader("https://blog.example/post"))))

            // Cold Reader root Back -> FinishTask without popping to an unloaded WebView.
            assertTrue(vm.handleBackPressed(isDrawerOpen = false))
            assertTrue(effects.contains(BrowserEffect.FinishTask))

            collectJob.cancel()
        }

    @Test
    fun searchEndpoint_submitQuery_percentEncodesAndLoadsUrl() =
        runTest(testDispatcher) {
            val key = "docs-12345678"
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = key,
                    name = "Docs",
                    startUrl = "https://docs.example/",
                ),
            )
            liteAppRepository.insertEndpoint(
                Endpoint(
                    liteAppKey = key,
                    role = EndpointRole.SEARCH,
                    url = "https://docs.example/search?q=%s",
                    enabled = true,
                    name = "Search Docs",
                ),
            )

            val vm = createViewModel()
            val effects = mutableListOf<BrowserEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.initialize(
                BrowserLaunchParams(
                    liteAppKey = key,
                    initialUrl = "https://docs.example/",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()
            effects.clear()

            vm.onEvent(BrowserEvent.OpenSearchPrompt)
            assertTrue(vm.state.value.activeDialog is BrowserDialogState.SearchEndpoint)

            vm.onEvent(BrowserEvent.SubmitSearchQuery("hello world & c++"))
            advanceUntilIdle()
            assertNull(vm.state.value.activeDialog)
            assertEquals(
                listOf(
                    BrowserEffect.LoadWebUrl(
                        WebViewTarget.MAIN,
                        "https://docs.example/search?q=hello%20world%20%26%20c%2B%2B",
                    ),
                ),
                effects.filterIsInstance<BrowserEffect.LoadWebUrl>(),
            )

            collectJob.cancel()
        }

    @Test
    fun quickSettingsAndPermissions_outOfOrderDispatch_convergesMonotonicallyInDb() =
        runTest(testDispatcher) {
            val key = "slider-12345678"
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = key,
                    name = "Slider App",
                    startUrl = "https://slider.example/",
                    settings = CoreWebViewSettings(textZoom = 100, frameless = false, blockPopups = true),
                    permissions = Permissions(location = PermissionState.UNKNOWN),
                ),
            )

            val outOfOrderIo = OutOfOrderIoDispatcher(testDispatcher)
            val vm = createViewModel(ioDispatcher = outOfOrderIo)
            val effects = mutableListOf<BrowserEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.initialize(
                BrowserLaunchParams(
                    liteAppKey = key,
                    initialUrl = "https://slider.example/",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()

            // Hold IO dispatches and flush them in reverse (LIFO) order so unserialized
            // per-event launches would finish oldest-last and clobber the final state.
            outOfOrderIo.reverseQueuedBlocks = true

            for (zoom in listOf(100, 110, 120, 130, 140, 150, 160, 170, 180, 190)) {
                vm.onEvent(BrowserEvent.SetTextZoom(zoom))
            }
            vm.onEvent(BrowserEvent.SetFrameless(true))
            vm.onEvent(BrowserEvent.SetBlockPopups(false))

            outOfOrderIo.drainLifoUntilIdle { advanceUntilIdle() }

            val persistedAfterSlider = liteAppRepository.getByKey(key)!!
            assertEquals(190, persistedAfterSlider.settings.textZoom)
            assertTrue(persistedAfterSlider.settings.frameless)
            assertFalse(persistedAfterSlider.settings.blockPopups)

            // Rapid toggle immediately followed by onHostStart() must not reload stale DB state.
            vm.onEvent(BrowserEvent.SetTextZoom(195))
            vm.onHostStart()
            outOfOrderIo.drainLifoUntilIdle { advanceUntilIdle() }
            assertEquals(195, vm.state.value.settings.textZoom)
            assertEquals(195, liteAppRepository.getByKey(key)!!.settings.textZoom)

            // Same monotonic convergence for rapid site permission updates.
            val permissionDecisions = mutableListOf<Boolean>()
            vm.onRequestPermission(
                target = WebViewTarget.MAIN,
                category = PermissionCategory.LOCATION,
                resources = arrayOf("https://slider.example"),
                onDecision = { permissionDecisions += it },
            )
            val firstReqId = (vm.state.value.activeDialog as BrowserDialogState.SitePermission).requestId
            vm.onEvent(BrowserEvent.RespondSitePermission(firstReqId, granted = true, remember = true))

            vm.onRequestPermission(
                target = WebViewTarget.MAIN,
                category = PermissionCategory.LOCATION,
                resources = arrayOf("https://slider.example"),
                onDecision = { permissionDecisions += it },
            )
            val secondReqId = (vm.state.value.activeDialog as BrowserDialogState.SitePermission).requestId
            vm.onEvent(BrowserEvent.RespondSitePermission(secondReqId, granted = false, remember = true))

            outOfOrderIo.drainLifoUntilIdle { advanceUntilIdle() }

            assertEquals(listOf(true, false), permissionDecisions)
            assertEquals(PermissionState.DENIED, liteAppRepository.getByKey(key)!!.permissions.location)

            collectJob.cancel()
        }

    @Test
    fun onNewLaunchParams_switchingLiteAppKey_cancelsPendingHandlersClearsCrashAndResetsIncognitoOverride() =
        runTest(testDispatcher) {
            val appA = "incog-app-a1111"
            val appB = "incog-app-b2222"
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = appA,
                    name = "Incognito A",
                    startUrl = "https://a.example/",
                    sandbox = Sandbox.INCOGNITO.suffix,
                    settings = CoreWebViewSettings(textZoom = 100),
                ),
            )
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = appB,
                    name = "Incognito B",
                    startUrl = "https://b.example/",
                    sandbox = Sandbox.INCOGNITO.suffix,
                    settings = CoreWebViewSettings(textZoom = 130),
                ),
            )

            var nowMs = 1_000L
            val incogVm = createViewModel(
                isIncognitoProcess = true,
                processSandbox = Sandbox.INCOGNITO,
                elapsedClock = { nowMs },
            )
            val incogEffects = mutableListOf<BrowserEffect>()
            val incogJob = collectEffects(incogVm, incogEffects)

            incogVm.initialize(
                BrowserLaunchParams(
                    liteAppKey = appA,
                    initialUrl = "https://a.example/",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()

            // Set Incognito session override, open popup + renderer crash + exit prompt + pending SSL prompt.
            incogVm.onEvent(BrowserEvent.SetTextZoom(175))
            assertEquals(175, incogVm.state.value.settings.textZoom)

            incogVm.onCreatePopupWindow()
            var staleCrashReloads = 0
            incogVm.onRenderProcessGone(
                target = WebViewTarget.MAIN,
                didCrash = true,
                failingUrl = "https://a.example/",
                reloadAction = { staleCrashReloads++ },
            )

            val sslActions = mutableListOf<SslErrorAction>()
            incogVm.onSslError(WebViewTarget.MAIN, sampleSslInfo()) { sslActions += it }
            assertTrue(incogVm.state.value.activeDialog is BrowserDialogState.SslWarning)

            incogEffects.clear()
            incogVm.onNewLaunchParams(
                BrowserLaunchParams(
                    liteAppKey = appB,
                    initialUrl = "https://b.example/",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()

            assertEquals(listOf(SslErrorAction.Cancel), sslActions)
            assertTrue(incogEffects.contains(BrowserEffect.ClosePopupWindow))
            assertNull(incogVm.state.value.activeDialog)
            assertNull(incogVm.state.value.popup)
            assertNull(incogVm.state.value.main.rendererCrash)
            assertEquals(appB, incogVm.state.value.liteAppKey)
            assertEquals(130, incogVm.state.value.settings.textZoom)

            // Old crash reload closure was dropped on switch.
            incogVm.onEvent(BrowserEvent.ReloadCrashedRenderer)
            assertEquals(0, staleCrashReloads)

            // Verify Incognito session override flag was reset: external DB edit on appB refreshes on onHostStart().
            liteAppRepository.updateSettings(appB, CoreWebViewSettings(textZoom = 155))
            incogVm.onHostStart()
            advanceUntilIdle()
            assertEquals(155, incogVm.state.value.settings.textZoom)
            incogJob.cancel()

            // Verify pending HTTP Auth, Site Permission, and ExitConfirm timer reset on Lite-App switch.
            val appC = "std-app-c3333"
            val appD = "std-app-d4444"
            liteAppRepository.upsertLiteApp(
                LiteApp(key = appC, name = "Std C", startUrl = "https://c.example/"),
            )
            liteAppRepository.upsertLiteApp(
                LiteApp(key = appD, name = "Std D", startUrl = "https://d.example/"),
            )
            val stdVm = createViewModel(elapsedClock = { nowMs })
            val stdEffects = mutableListOf<BrowserEffect>()
            val stdJob = collectEffects(stdVm, stdEffects)
            stdVm.initialize(
                BrowserLaunchParams(
                    liteAppKey = appC,
                    initialUrl = "https://c.example/",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()

            var authCancelled = 0
            stdVm.onHttpAuthRequest(
                target = WebViewTarget.MAIN,
                challenge = HttpAuthChallenge("c.example", "Realm"),
                proceed = { _, _ -> },
                cancel = { authCancelled++ },
            )
            stdVm.onNewLaunchParams(
                BrowserLaunchParams(
                    liteAppKey = appD,
                    initialUrl = "https://d.example/",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()
            assertEquals(1, authCancelled)

            val permDecisions = mutableListOf<Boolean>()
            stdVm.onRequestPermission(
                target = WebViewTarget.MAIN,
                category = PermissionCategory.FILES,
                resources = arrayOf("https://d.example"),
                onDecision = { permDecisions += it },
            )
            stdVm.onNewLaunchParams(
                BrowserLaunchParams(
                    liteAppKey = appC,
                    initialUrl = "https://c.example/",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()
            assertEquals(listOf(false), permDecisions)

            // Trigger ExitConfirm on appC at nowMs = 1_000L, switch to appD, and back-press within 3s.
            nowMs = 1_000L
            assertTrue(stdVm.handleBackPressed(isDrawerOpen = false))
            assertTrue(stdVm.state.value.activeDialog is BrowserDialogState.ExitConfirm)
            stdEffects.clear()
            stdVm.onNewLaunchParams(
                BrowserLaunchParams(
                    liteAppKey = appD,
                    initialUrl = "https://d.example/",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()
            assertNull(stdVm.state.value.activeDialog)
            nowMs = 1_500L
            assertTrue(stdVm.handleBackPressed(isDrawerOpen = false))
            assertTrue(stdVm.state.value.activeDialog is BrowserDialogState.ExitConfirm)
            assertTrue(stdEffects.none { it is BrowserEffect.FinishTask })
            stdJob.cancel()
        }

    @Test
    fun onRenderProcessGone_didCrashTrue_resetsHistorySoBackRecoversAndPageStartedClearsPopupReload() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            val effects = mutableListOf<BrowserEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.initialize(
                BrowserLaunchParams(
                    liteAppKey = null,
                    initialUrl = "https://app.example/page1",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()

            // Navigate to page 2 in main with back/forward history, then crash main renderer.
            vm.onPageFinished(
                target = WebViewTarget.MAIN,
                url = "https://app.example/page2",
                title = "Page 2",
                canGoBack = true,
                canGoForward = true,
            )
            effects.clear()

            vm.onRenderProcessGone(
                target = WebViewTarget.MAIN,
                didCrash = true,
                failingUrl = "https://app.example/page2",
                reloadAction = {},
            )

            assertFalse(vm.state.value.main.canGoBack)
            assertFalse(vm.state.value.main.canGoForward)
            assertFalse(vm.state.value.displayedCanGoBack)
            assertFalse(vm.state.value.displayedCanGoForward)

            // Back must reach Tier #8 ExitConfirm rather than trapping in Tier #7 WebGoBack no-op.
            assertTrue(vm.handleBackPressed(isDrawerOpen = false))
            assertTrue(vm.state.value.activeDialog is BrowserDialogState.ExitConfirm)
            assertTrue(effects.none { it is BrowserEffect.WebGoBack })
            vm.onEvent(BrowserEvent.DismissDialog)

            // Open popup with history, crash popup renderer, verify Tier #6 ClosePopupWindow & onPageStarted cleanup.
            vm.onCreatePopupWindow()
            vm.onPageFinished(
                target = WebViewTarget.POPUP,
                url = "https://popup.example/step2",
                title = "Popup Step 2",
                canGoBack = true,
                canGoForward = true,
            )
            var stalePopupReloads = 0
            vm.onRenderProcessGone(
                target = WebViewTarget.POPUP,
                didCrash = true,
                failingUrl = "https://popup.example/step2",
                reloadAction = { stalePopupReloads++ },
            )

            assertFalse(vm.state.value.popup!!.canGoBack)
            assertFalse(vm.state.value.popup!!.canGoForward)

            // Fresh popup navigation clears retained popup crash reload closure.
            vm.onPageStarted(WebViewTarget.POPUP, "https://popup.example/recovered", canGoBack = false, canGoForward = false)
            vm.onEvent(BrowserEvent.ReloadCrashedRenderer)
            assertEquals(0, stalePopupReloads)

            // Crash popup again and press hardware Back -> must close popup (Tier #6) instead of WebGoBack(POPUP).
            vm.onPageFinished(
                target = WebViewTarget.POPUP,
                url = "https://popup.example/step3",
                title = "Popup Step 3",
                canGoBack = true,
                canGoForward = false,
            )
            vm.onRenderProcessGone(
                target = WebViewTarget.POPUP,
                didCrash = true,
                failingUrl = "https://popup.example/step3",
                reloadAction = {},
            )
            effects.clear()
            assertTrue(vm.handleBackPressed(isDrawerOpen = false))
            assertNull(vm.state.value.popup)
            assertTrue(effects.contains(BrowserEffect.ClosePopupWindow))
            assertTrue(effects.none { it is BrowserEffect.WebGoBack })

            collectJob.cancel()
        }

    @Test
    fun onNewLaunchParams_switchingLiteAppKeyFromReaderToSavedAndUnsaved_clearsNavBackStackAndUserScripts() =
        runTest(testDispatcher) {
            val appA = "reader-app-a1111"
            val appB = "web-app-b2222"
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = appA,
                    name = "Reader App A",
                    startUrl = "https://a.example/",
                ),
            )
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = appB,
                    name = "Web App B",
                    startUrl = "https://b.example/",
                ),
            )
            val savedScript = userScriptDiskStore.saveScript(
                """
                // ==UserScript==
                // @name App A Helper
                // @match https://a.example/*
                // @run-at document-end
                // @grant none
                // ==/UserScript==
                console.log("a");
                """.trimIndent(),
            ).getOrThrow()
            liteAppRepository.addUserScriptToLiteApp(appA, UserScriptRef(savedScript.fileName))

            val vm = createViewModel()
            val effects = mutableListOf<BrowserEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.initialize(
                BrowserLaunchParams(
                    liteAppKey = appA,
                    initialUrl = "https://a.example/post",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()
            assertEquals(
                listOf(savedScript.fileName),
                effects.filterIsInstance<BrowserEffect.UpdateWebUserScripts>().last().records.map { it.fileName },
            )

            // Navigate to Reader while on appA.
            vm.onEvent(BrowserEvent.OpenReaderMode)
            assertTrue(vm.state.value.currentRoute is BrowserRoute.Reader)

            // Switch to appB (Web) -> must pop NavHost back to Web route before loading appB.
            effects.clear()
            vm.onNewLaunchParams(
                BrowserLaunchParams(
                    liteAppKey = appB,
                    initialUrl = "https://b.example/",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()

            assertEquals(BrowserRoute.Web, vm.state.value.currentRoute)
            assertTrue(effects.contains(BrowserEffect.PopToWebRoute))
            assertEquals(
                emptyList<String>(),
                effects.filterIsInstance<BrowserEffect.UpdateWebUserScripts>().last().records.map { it.fileName },
            )

            // Switch from appB while on MainSettings -> appA in Reader: must emit PopToWebRoute BEFORE NavigateTo(Reader).
            vm.onEvent(BrowserEvent.OpenLiteAppSettings)
            advanceUntilIdle()
            assertEquals(BrowserRoute.MainSettings, vm.state.value.currentRoute)
            effects.clear()
            vm.onNewLaunchParams(
                BrowserLaunchParams(
                    liteAppKey = appA,
                    initialUrl = "https://a.example/post-2",
                    destination = BrowserDestination.READER,
                ),
            )
            advanceUntilIdle()
            assertTrue(vm.state.value.currentRoute is BrowserRoute.Reader)
            val popIdx = effects.indexOf(BrowserEffect.PopToWebRoute)
            val navIdx = effects.indexOfFirst { it is BrowserEffect.NavigateTo }
            assertTrue(popIdx >= 0)
            assertTrue(navIdx > popIdx)

            effects.clear()
            vm.onNewLaunchParams(
                BrowserLaunchParams(
                    liteAppKey = "unsaved-key-9999",
                    initialUrl = "https://unsaved.example/",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()

            assertFalse(vm.state.value.hasSavedLiteApp)
            assertEquals(BrowserRoute.Web, vm.state.value.currentRoute)
            assertTrue(effects.contains(BrowserEffect.PopToWebRoute))
            val lastScriptUpdate = effects.filterIsInstance<BrowserEffect.UpdateWebUserScripts>().lastOrNull()
            assertNotNull(lastScriptUpdate)
            assertTrue(lastScriptUpdate!!.records.isEmpty())

            collectJob.cancel()
        }

    @Test
    fun openReaderLinkInWeb_whenPopupVisible_closesPopupBeforeLoadingMainUrl() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            val effects = mutableListOf<BrowserEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.initialize(
                BrowserLaunchParams(
                    liteAppKey = null,
                    initialUrl = "https://main.example/",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()

            vm.onCreatePopupWindow()
            vm.onPageStarted(WebViewTarget.POPUP, "https://popup.example/article", canGoBack = false, canGoForward = false)
            vm.onEvent(BrowserEvent.OpenReaderMode)
            assertTrue(vm.state.value.popupVisible)
            assertTrue(vm.state.value.currentRoute is BrowserRoute.Reader)

            effects.clear()
            vm.onEvent(BrowserEvent.OpenReaderLinkInWeb("https://main.example/next"))

            assertFalse(vm.state.value.popupVisible)
            assertNull(vm.state.value.popup)
            val closeIdx = effects.indexOf(BrowserEffect.ClosePopupWindow)
            val loadIdx = effects.indexOf(BrowserEffect.LoadWebUrl(WebViewTarget.MAIN, "https://main.example/next"))
            assertTrue(closeIdx >= 0)
            assertTrue(loadIdx > closeIdx)
            assertTrue(effects.contains(BrowserEffect.PopNavBackStack))

            collectJob.cancel()
        }

    @Test
    fun onClosePopupWindow_duringPopupHtml5Fullscreen_clearsFullscreenAndEmitsExitEffect() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            val effects = mutableListOf<BrowserEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.initialize(
                BrowserLaunchParams(
                    liteAppKey = null,
                    initialUrl = "https://main.example/",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()

            vm.onCreatePopupWindow()
            vm.onShowFullScreen()
            assertTrue(vm.state.value.html5Fullscreen)

            effects.clear()
            vm.onClosePopupWindow()

            assertFalse(vm.state.value.popupVisible)
            assertFalse(vm.state.value.html5Fullscreen)
            assertTrue(effects.contains(BrowserEffect.ExitHtml5FullScreen))
            assertTrue(effects.contains(BrowserEffect.ClosePopupWindow))

            // Main fullscreen must not be cleared by a stray popup hide callback.
            vm.onShowFullScreen(WebViewTarget.MAIN)
            assertTrue(vm.state.value.html5Fullscreen)
            vm.onHideFullScreen(WebViewTarget.POPUP)
            assertTrue(vm.state.value.html5Fullscreen)

            collectJob.cancel()
        }

    @Test
    fun incognitoSavedLiteApp_locksOutLiteAppSettingsAcrossColdLaunchPendingUrlAndQuickSettings() =
        runTest(testDispatcher) {
            val key = "private-settings-1234"
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = key,
                    name = "Private Settings App",
                    startUrl = "https://private.example/",
                    sandbox = Sandbox.INCOGNITO.suffix,
                ),
            )

            val incogVm = createViewModel(
                isIncognitoProcess = true,
                processSandbox = Sandbox.INCOGNITO,
            )
            val incogEffects = mutableListOf<BrowserEffect>()
            val incogJob = collectEffects(incogVm, incogEffects)

            // 1. Cold launch into LITE_APP_SETTINGS stays on Web in :incognito.
            incogVm.initialize(
                BrowserLaunchParams(
                    liteAppKey = key,
                    initialUrl = "https://private.example/",
                    destination = BrowserDestination.LITE_APP_SETTINGS,
                ),
            )
            advanceUntilIdle()

            assertFalse(incogVm.state.value.canPersistSettings)
            assertEquals(BrowserRoute.Web, incogVm.state.value.currentRoute)
            assertTrue(incogEffects.none { it is BrowserEffect.NavigateTo })

            // 2. PendingUrlAction(navigateToSettings = true) stays on Web in :incognito.
            incogEffects.clear()
            liteAppRepository.putPendingUrl(
                PendingUrlAction(
                    liteAppKey = key,
                    url = "https://private.example/next",
                    navigateToSettings = true,
                ),
            )
            incogVm.onHostStart()
            advanceUntilIdle()

            assertEquals(BrowserRoute.Web, incogVm.state.value.currentRoute)
            assertTrue(incogEffects.none { it is BrowserEffect.NavigateTo })
            assertTrue(
                incogEffects.any {
                    it == BrowserEffect.LoadWebUrl(WebViewTarget.MAIN, "https://private.example/next")
                },
            )

            // 3. QuickSettings OpenLiteAppSettings is a no-op in :incognito.
            incogEffects.clear()
            incogVm.onEvent(BrowserEvent.OpenLiteAppSettings)
            advanceUntilIdle()

            assertEquals(BrowserRoute.Web, incogVm.state.value.currentRoute)
            assertTrue(incogEffects.none { it is BrowserEffect.NavigateTo })
            incogJob.cancel()

            // 4. Non-Incognito saved Lite-App awaits pending persistence writes then opens MainSettings.
            val stdKey = "std-settings-5678"
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = stdKey,
                    name = "Std Settings App",
                    startUrl = "https://std.example/",
                    settings = CoreWebViewSettings(textZoom = 100),
                ),
            )
            val outOfOrderIo = OutOfOrderIoDispatcher(testDispatcher)
            val stdVm = createViewModel(ioDispatcher = outOfOrderIo)
            val stdEffects = mutableListOf<BrowserEffect>()
            val stdJob = collectEffects(stdVm, stdEffects)

            stdVm.initialize(
                BrowserLaunchParams(
                    liteAppKey = stdKey,
                    initialUrl = "https://std.example/",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()
            stdEffects.clear()

            outOfOrderIo.reverseQueuedBlocks = true
            stdVm.onEvent(BrowserEvent.SetTextZoom(150))
            stdVm.onEvent(BrowserEvent.OpenLiteAppSettings)
            advanceUntilIdle()

            // Still waiting on queued DB write before navigating to MainSettings.
            assertEquals(BrowserRoute.Web, stdVm.state.value.currentRoute)
            assertTrue(stdEffects.none { it is BrowserEffect.NavigateTo })

            outOfOrderIo.drainLifoUntilIdle { advanceUntilIdle() }

            assertEquals(150, liteAppRepository.getByKey(stdKey)!!.settings.textZoom)
            assertEquals(BrowserRoute.MainSettings, stdVm.state.value.currentRoute)
            assertTrue(stdEffects.contains(BrowserEffect.NavigateTo(BrowserRoute.MainSettings)))
            stdJob.cancel()
        }

    @Test
    fun onPageMetadataExtracted_withoutReaderArticle_capturesDiscoveredMetadataAndClearsOnNewPage() =
        runTest(testDispatcher) {
            val vm = createViewModel()
            val effects = mutableListOf<BrowserEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.initialize(
                BrowserLaunchParams(
                    liteAppKey = null,
                    initialUrl = "https://news.example/post",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()

            vm.onPageStarted(WebViewTarget.MAIN, "https://news.example/post")
            vm.onPageMetadataExtracted(
                target = WebViewTarget.MAIN,
                event = WebViewPageMetadataEvent(
                    pageUrl = "https://news.example/post",
                    metadata = PageMetadata(
                        title = "Post",
                        description = "Desc",
                        siteName = "News",
                        themeColorHex = "#123456",
                        publishedAt = null,
                        canonicalUrl = "https://news.example/post",
                        faviconUrl = null,
                        rssFeedUrls = listOf("https://news.example/rss.xml", "https://news.example/shared.xml"),
                        atomFeedUrls = listOf("https://news.example/shared.xml", "https://news.example/atom.xml"),
                        manifestUrl = "https://news.example/manifest.webmanifest",
                    ),
                    manifest = WebManifestResult(
                        name = "News",
                        themeColorHex = "#ABCDEF",
                        backgroundColorHex = null,
                        lang = null,
                        display = null,
                        orientation = null,
                        bestIconUrl = "https://news.example/manifest-icon.png",
                    ),
                    article = null,
                ),
            )

            assertNull(vm.state.value.readerReadyArticle)
            assertEquals(
                DiscoveredPageMetadata(
                    pageUrl = "https://news.example/post",
                    faviconUrl = "https://news.example/manifest-icon.png",
                    themeColorHex = "#123456",
                    feedUrls = listOf(
                        "https://news.example/rss.xml",
                        "https://news.example/shared.xml",
                        "https://news.example/atom.xml",
                    ),
                ),
                vm.state.value.discoveredPageMetadata,
            )

            vm.onPageStarted(WebViewTarget.MAIN, "https://other.example")
            assertNull(vm.state.value.discoveredPageMetadata)

            collectJob.cancel()
        }

    @Test
    fun refreshFromPersistence_coalescesReloadToSingleWebReloadUponReturnFromSettings() =
        runTest(testDispatcher) {
            val key = "coalesce-1234"
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = key,
                    name = "Coalesce App",
                    startUrl = "https://coalesce.example/",
                    settings = CoreWebViewSettings(javascript = true, saveData = false),
                ),
            )

            val vm = createViewModel()
            val effects = mutableListOf<BrowserEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.initialize(
                BrowserLaunchParams(
                    liteAppKey = key,
                    initialUrl = "https://coalesce.example/",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()

            vm.onEvent(BrowserEvent.OpenLiteAppSettings)
            advanceUntilIdle()
            assertEquals(BrowserRoute.MainSettings, vm.state.value.currentRoute)
            vm.onRouteChanged(BrowserRoute.BehaviorSettings)
            assertEquals(BrowserRoute.BehaviorSettings, vm.state.value.currentRoute)

            // Queue a PendingUrl that must NOT be consumed by refreshFromPersistence.
            liteAppRepository.putPendingUrl(
                PendingUrlAction(
                    liteAppKey = key,
                    url = "https://coalesce.example/queued",
                    navigateToSettings = false,
                ),
            )

            effects.clear()
            val updatedIconBytes = byteArrayOf(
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
            val iconInfo = LiteAppIconStore.writeIconPng(filesDir, key, updatedIconBytes, testDispatcher).getOrThrow()
            liteAppRepository.updateSettings(
                key,
                CoreWebViewSettings(javascript = false, saveData = false),
            )
            vm.refreshFromPersistence(reloadWebView = true)
            advanceUntilIdle()

            assertEquals(iconInfo.file.canonicalPath, vm.state.value.iconFile?.canonicalPath)
            assertEquals(iconInfo.lastModifiedMs, vm.state.value.iconVersion)
            assertTrue(vm.state.value.iconVersion > 0L)

            liteAppRepository.updateSettings(
                key,
                CoreWebViewSettings(javascript = false, saveData = true),
            )
            vm.refreshFromPersistence(reloadWebView = true)
            advanceUntilIdle()

            assertFalse(vm.state.value.settings.javascript)
            assertTrue(vm.state.value.settings.saveData)
            assertTrue(effects.none { it is BrowserEffect.WebReload })

            vm.onRouteChanged(BrowserRoute.MainSettings)
            assertTrue(effects.none { it is BrowserEffect.WebReload })

            vm.onRouteChanged(BrowserRoute.Web)
            val reloadEffects = effects.filterIsInstance<BrowserEffect.WebReload>()
            assertEquals(listOf(BrowserEffect.WebReload(WebViewTarget.MAIN)), reloadEffects)

            val queued = liteAppRepository.consumePendingUrl(key)
            assertNotNull(queued)
            assertEquals("https://coalesce.example/queued", queued!!.url)

            collectJob.cancel()
        }

    @Test
    fun onNewLaunchParams_withNewUrlWhileInNestedSettings_emitsPopToWebRoute() =
        runTest(testDispatcher) {
            val key = "nested-1234"
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = key,
                    name = "Nested App",
                    startUrl = "https://nested.example/",
                ),
            )

            val vm = createViewModel()
            val effects = mutableListOf<BrowserEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.initialize(
                BrowserLaunchParams(
                    liteAppKey = key,
                    initialUrl = "https://nested.example/",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()

            vm.onEvent(BrowserEvent.OpenLiteAppSettings)
            advanceUntilIdle()
            vm.onRouteChanged(BrowserRoute.ThemeSettings)
            assertEquals(BrowserRoute.ThemeSettings, vm.state.value.currentRoute)

            effects.clear()
            vm.onNewLaunchParams(
                BrowserLaunchParams(
                    liteAppKey = key,
                    initialUrl = "https://next.example",
                    destination = BrowserDestination.WEB,
                ),
            )
            advanceUntilIdle()

            assertEquals(BrowserRoute.Web, vm.state.value.currentRoute)
            val popIdx = effects.indexOf(BrowserEffect.PopToWebRoute)
            val loadIdx = effects.indexOf(BrowserEffect.LoadWebUrl(WebViewTarget.MAIN, "https://next.example"))
            assertTrue(popIdx >= 0)
            assertTrue(loadIdx > popIdx)

            collectJob.cancel()
        }

    @Test
    fun openLiteAppSettings_doubleTap_emitsSingleNavigateToMainSettings() = runTest(testDispatcher) {
        val key = "settings-double-tap"
        liteAppRepository.upsertLiteApp(
            LiteApp(key = key, name = "Settings Tap", startUrl = "https://tap.example/"),
        )
        val vm = createViewModel()
        val effects = mutableListOf<BrowserEffect>()
        val collectJob = collectEffects(vm, effects)

        vm.initialize(
            BrowserLaunchParams(
                liteAppKey = key,
                initialUrl = "https://tap.example/",
                destination = BrowserDestination.WEB,
            ),
        )
        advanceUntilIdle()
        effects.clear()

        vm.onEvent(BrowserEvent.OpenLiteAppSettings)
        vm.onEvent(BrowserEvent.OpenLiteAppSettings)
        advanceUntilIdle()

        assertEquals(BrowserRoute.MainSettings, vm.state.value.currentRoute)
        assertEquals(
            listOf(BrowserEffect.NavigateTo(BrowserRoute.MainSettings)),
            effects.filterIsInstance<BrowserEffect.NavigateTo>(),
        )

        collectJob.cancel()
    }

    private fun createViewModel(
        isIncognitoProcess: Boolean = false,
        processSandbox: Sandbox = if (isIncognitoProcess) Sandbox.INCOGNITO else Sandbox.DEFAULT,
        ioDispatcher: CoroutineDispatcher = testDispatcher,
        elapsedClock: () -> Long = { 0L },
    ): BrowserViewModel = BrowserViewModel(
        liteAppRepository = liteAppRepository,
        prefsRepository = prefsRepository,
        userScriptDiskStore = userScriptDiskStore,
        httpFetcher = fakeHttpFetcher,
        filesDir = filesDir,
        isIncognitoProcess = isIncognitoProcess,
        processSandbox = processSandbox,
        effectiveTldPlusOneFn = { host -> host.split('.').takeLast(2).joinToString(".") },
        selectMatchingScriptsFn = { scripts, pageUrl, runAt ->
            selectMatchingScripts(scripts, pageUrl, runAt)
        },
        ioDispatcher = ioDispatcher,
        defaultDispatcher = testDispatcher,
        elapsedClock = elapsedClock,
    )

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

        fun flushLifo() {
            while (held.isNotEmpty()) {
                val (ctx, block) = held.removeLast()
                delegate.dispatch(ctx, block)
            }
        }

        fun drainLifoUntilIdle(advance: () -> Unit) {
            do {
                flushLifo()
                advance()
            } while (held.isNotEmpty())
        }
    }

    private fun TestScope.collectEffects(
        vm: BrowserViewModel,
        target: MutableList<BrowserEffect>,
    ): Job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
        vm.effects.collect { target += it }
    }

    private fun sampleSslInfo(): SslCertificateInfo = SslCertificateInfo(
        primaryError = 3,
        failingUrl = "https://self-signed.example/",
        host = "self-signed.example",
        spkiSha256Hex = "a".repeat(64),
        issuedToCn = "self-signed.example",
        issuedByCn = "Self CA",
        validNotBeforeMs = 1_000L,
        validNotAfterMs = 9_999_999_999_000L,
    )

    private class FakeHttpFetcher : HttpFetcher {
        val bytesResponses = mutableMapOf<String, HttpFetchResult>()

        override suspend fun fetchBytes(
            url: String,
            forceNetwork: Boolean,
            userAgent: String?,
            maxBytes: Long,
        ): Result<HttpFetchResult> {
            val hit = bytesResponses[url]
                ?: return Result.failure(IOException("No fake response for $url"))
            return Result.success(hit)
        }

        override suspend fun downloadToFile(
            url: String,
            targetFile: File,
            maxBytes: Long,
        ): Result<Int> = Result.failure(UnsupportedOperationException("Not used"))
    }
}
