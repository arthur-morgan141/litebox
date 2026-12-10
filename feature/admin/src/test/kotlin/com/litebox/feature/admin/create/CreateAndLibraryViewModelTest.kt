package com.litebox.feature.admin.create

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.litebox.core.database.DatabaseFactory
import com.litebox.core.database.LiteAppRepository
import com.litebox.core.database.litebox.LiteBoxDatabase
import com.litebox.core.database.prefs.PrefsDatabase
import com.litebox.core.model.BrowserDestination
import com.litebox.core.model.EndpointRole
import com.litebox.core.model.LiteApp
import com.litebox.core.model.LiteAppLaunchRequest
import com.litebox.core.model.LiteAppValidators
import com.litebox.core.model.LiteAppsLibraryItem
import com.litebox.core.model.Sandbox
import com.litebox.core.model.SandboxMetadata
import com.litebox.core.network.HttpFetchResult
import com.litebox.core.network.HttpFetcher
import com.litebox.core.prefs.PrefsRepository
import com.litebox.core.ui.icons.LiteAppIconStore
import com.litebox.feature.admin.AdminRoute
import com.litebox.feature.admin.AdminToastKey
import com.litebox.feature.admin.IconDecodeGateway
import com.litebox.feature.admin.PinShortcutOutcome
import com.litebox.feature.admin.ShortcutPinGateway
import kotlinx.coroutines.CompletableDeferred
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import uniffi.litebox_core.extractPageMetadata
import uniffi.litebox_core.generateLiteAppKey
import uniffi.litebox_core.parseWebManifest
import java.io.File
import java.io.IOException
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class CreateAndLibraryViewModelTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var liteBoxDriver: JdbcSqliteDriver
    private lateinit var prefsDriver: JdbcSqliteDriver
    private lateinit var liteAppRepository: LiteAppRepository
    private lateinit var prefsRepository: PrefsRepository
    private lateinit var filesDir: File
    private lateinit var fakeHttpFetcher: FakeHttpFetcher
    private lateinit var fakeIconGateway: FakeIconDecodeGateway
    private lateinit var fakeShortcutGateway: FakeShortcutPinGateway
    private var bundledLibraryJson: String = DEFAULT_BUNDLED_LIBRARY_JSON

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
        filesDir = tempFolder.newFolder("litebox-create-files")
        fakeHttpFetcher = FakeHttpFetcher()
        fakeIconGateway = FakeIconDecodeGateway()
        fakeShortcutGateway = FakeShortcutPinGateway()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        liteBoxDriver.close()
        prefsDriver.close()
    }

    @Test
    fun discoverAndCreateLiteApp_persistsAppSelectedFeedsIconAndPinsShortcut() = runTest(testDispatcher) {
        liteAppRepository.upsertLiteApp(
            LiteApp(
                key = "existing-first",
                name = "Existing First",
                startUrl = "https://first.example/",
                displayOrder = 2L,
            ),
        )
        liteAppRepository.upsertSandboxMetadata(
            SandboxMetadata(sandbox = Sandbox.BLUE, label = "Reading", enabled = true),
        )
        prefsRepository.setCreateHomeScreenIcons(true)

        val html = """
            <!doctype html>
            <html>
              <head>
                <title>Fallback News Title</title>
                <meta name="theme-color" content="#123456">
                <link rel="manifest" href="/manifest.webmanifest">
                <link rel="icon" sizes="192x192" href="/favicon-192.png">
                <link rel="alternate" type="application/rss+xml" href="/rss.xml">
                <link rel="alternate" type="application/atom+xml" href="https://feeds.news.example/atom.xml">
              </head>
              <body></body>
            </html>
        """.trimIndent()
        val manifestJson = """
            {
              "name": "Daily Reader",
              "theme_color": "#0055aa",
              "icons": [
                { "src": "/icons/app-512.png", "sizes": "512x512" }
              ]
            }
        """.trimIndent()

        fakeHttpFetcher.onFetch = { url, _, _, _ ->
            when (url) {
                "https://news.example/" -> Result.success(
                    HttpFetchResult(
                        statusCode = 200,
                        finalUrl = "https://news.example/",
                        bodyBytes = html.toByteArray(Charsets.UTF_8),
                        contentType = "text/html; charset=utf-8",
                    ),
                )
                "https://news.example/manifest.webmanifest" -> Result.success(
                    HttpFetchResult(
                        statusCode = 200,
                        finalUrl = url,
                        bodyBytes = manifestJson.toByteArray(Charsets.UTF_8),
                        contentType = "application/manifest+json; charset=utf-8",
                    ),
                )
                else -> Result.failure(IOException("Unexpected URL: $url"))
            }
        }
        fakeIconGateway.onFetch = { Result.success(SAMPLE_PNG_BYTES) }

        val vm = createViewModel()
        val effects = mutableListOf<CreateAndLibraryEffect>()
        val collectJob = collectEffects(vm, effects)
        advanceUntilIdle()

        vm.onEvent(CreateAndLibraryEvent.PrepareCreateForm())
        advanceUntilIdle()
        assertEquals("Reading", vm.createState.value.sandboxLabels[Sandbox.BLUE])
        assertTrue(vm.createState.value.addToHomeScreen)

        vm.onEvent(CreateAndLibraryEvent.UpdateUrlInput("news.example"))
        vm.onEvent(CreateAndLibraryEvent.DiscoverPageMetadata)
        advanceUntilIdle()

        val discoveredState = vm.createState.value
        assertFalse(discoveredState.isDiscovering)
        assertNull(discoveredState.discoveryNotice)
        assertEquals("https://news.example/", discoveredState.urlInput)
        assertEquals("Daily Reader", discoveredState.nameInput)
        assertEquals("#0055AA", discoveredState.themeColorHex)
        assertEquals("#0055AA", discoveredState.discoveredPageColorHex)
        assertEquals("https://news.example/icons/app-512.png", discoveredState.selectedIconUrl)
        assertArrayEquals(SAMPLE_PNG_BYTES, discoveredState.pendingIconPngBytes)
        assertEquals(
            listOf(
                DiscoveredFeedChoiceUi("https://news.example/rss.xml", selected = true),
                DiscoveredFeedChoiceUi("https://feeds.news.example/atom.xml", selected = true),
            ),
            discoveredState.discoveredFeeds,
        )

        // Customize sandbox & theme hex and uncheck the second feed before saving
        vm.onEvent(CreateAndLibraryEvent.OpenSandboxPicker)
        assertEquals(CreateAndLibraryModal.SandboxPicker, vm.activeModal.value)
        vm.onEvent(CreateAndLibraryEvent.SelectSandbox(Sandbox.BLUE))
        assertNull(vm.activeModal.value)
        assertEquals(Sandbox.BLUE, vm.createState.value.selectedSandbox)

        vm.onEvent(CreateAndLibraryEvent.OpenThemeColorPicker)
        assertTrue(vm.activeModal.value is CreateAndLibraryModal.ThemeColorPicker)
        vm.onEvent(CreateAndLibraryEvent.ApplyCustomThemeColorHex("#abc"))
        assertNull(vm.activeModal.value)
        assertEquals("#AABBCC", vm.createState.value.themeColorHex)

        vm.onEvent(CreateAndLibraryEvent.ToggleDiscoveredFeed("https://feeds.news.example/atom.xml"))
        assertFalse(
            vm.createState.value.discoveredFeeds
                .first { it.url == "https://feeds.news.example/atom.xml" }
                .selected,
        )

        vm.onEvent(CreateAndLibraryEvent.SubmitCreate())
        advanceUntilIdle()

        val allApps = liteAppRepository.getAllLiteApps()
        val created = allApps.firstOrNull { it.key != "existing-first" }
        assertNotNull(created)
        created!!
        assertTrue(LiteAppValidators.isValidStorageKey(created.key))
        assertTrue(created.key.startsWith("news.example-"))
        assertEquals("Daily Reader", created.name)
        assertEquals("https://news.example/", created.startUrl)
        assertEquals(Sandbox.BLUE.suffix, created.sandbox)
        assertEquals("#AABBCC", created.themeColorHex)
        assertEquals(3L, created.displayOrder)

        val savedFeeds = liteAppRepository.getEndpoints(created.key, EndpointRole.FEED)
        assertEquals(listOf("https://news.example/rss.xml"), savedFeeds.map { it.url })

        val persistedIcon = LiteAppIconStore.existingIconFileOrNull(filesDir, created.key)
        assertNotNull(persistedIcon)
        assertArrayEquals(SAMPLE_PNG_BYTES, persistedIcon!!.readBytes())

        assertEquals(listOf(created.key), fakeShortcutGateway.requestedApps.map { it.key })
        assertTrue(CreateAndLibraryEffect.NotifyHomeChanged in effects)
        assertTrue(CreateAndLibraryEffect.NavigateBackToHome in effects)
        assertTrue(
            effects.any {
                it is CreateAndLibraryEffect.ShowToast &&
                    it.key == AdminToastKey.LITE_APP_CREATED &&
                    it.arg == "Daily Reader"
            },
        )

        collectJob.cancel()
    }

    @Test
    fun submitCreate_duplicateStartUrl_showsConfirmModalAndSupportsCreateAnywayOrOpenExisting() =
        runTest(testDispatcher) {
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = "example-existing",
                    name = "Original Example",
                    startUrl = "https://example.com/",
                    displayOrder = 0L,
                ),
            )

            val vm = createViewModel()
            val effects = mutableListOf<CreateAndLibraryEffect>()
            val collectJob = collectEffects(vm, effects)
            advanceUntilIdle()

            vm.onEvent(CreateAndLibraryEvent.PrepareCreateForm())
            vm.onEvent(CreateAndLibraryEvent.UpdateUrlInput("example.com"))
            vm.onEvent(CreateAndLibraryEvent.UpdateNameInput("Second Example"))
            vm.onEvent(CreateAndLibraryEvent.SubmitCreate())
            advanceUntilIdle()

            val duplicateModal = vm.activeModal.value as? CreateAndLibraryModal.ConfirmDuplicateUrl
            assertNotNull(duplicateModal)
            assertEquals("example-existing", duplicateModal!!.existingLiteAppKey)
            assertEquals("Original Example", duplicateModal.existingName)
            assertEquals("https://example.com/", duplicateModal.normalizedUrl)
            assertEquals(1, liteAppRepository.getAllLiteApps().size)

            // Branch 1: Open Existing
            vm.onEvent(CreateAndLibraryEvent.OpenExistingDuplicate("example-existing"))
            runCurrent()
            assertNull(vm.activeModal.value)
            assertEquals(
                listOf(
                    CreateAndLibraryEffect.LaunchLiteApp(
                        LiteAppLaunchRequest(
                            liteAppKey = "example-existing",
                            destination = BrowserDestination.WEB,
                        ),
                    ),
                ),
                effects,
            )

            // Branch 2: Create & Open -> duplicate modal -> ConfirmDuplicateCreateAnyway
            effects.clear()
            vm.onEvent(CreateAndLibraryEvent.SubmitCreate(openAfterCreate = true))
            advanceUntilIdle()
            assertTrue(vm.activeModal.value is CreateAndLibraryModal.ConfirmDuplicateUrl)

            vm.onEvent(CreateAndLibraryEvent.ConfirmDuplicateCreateAnyway())
            advanceUntilIdle()

            assertNull(vm.activeModal.value)
            val allApps = liteAppRepository.getAllLiteApps()
            assertEquals(2, allApps.size)
            val second = allApps.first { it.key != "example-existing" }
            assertNotEquals("example-existing", second.key)
            assertEquals("Second Example", second.name)
            assertEquals("https://example.com/", second.startUrl)
            assertEquals(1L, second.displayOrder)

            assertTrue(
                effects.any {
                    it == CreateAndLibraryEffect.LaunchLiteApp(
                        LiteAppLaunchRequest(
                            liteAppKey = second.key,
                            destination = BrowserDestination.WEB,
                        ),
                    )
                },
            )
            assertTrue(CreateAndLibraryEffect.NotifyHomeChanged in effects)
            assertTrue(CreateAndLibraryEffect.NavigateBackToHome in effects)

            collectJob.cancel()
        }

    @Test
    fun submitCreate_offlineManualFallback_createsLiteAppWithoutDiscovery() = runTest(testDispatcher) {
        // 1. External cleartext HTTP discovery skips network with polite notice
        fakeHttpFetcher.onFetch = { _, _, _, _ ->
            Result.failure(IOException("Offline"))
        }

        val vm = createViewModel()
        val effects = mutableListOf<CreateAndLibraryEffect>()
        val collectJob = collectEffects(vm, effects)
        advanceUntilIdle()

        vm.onEvent(CreateAndLibraryEvent.PrepareCreateForm())
        advanceUntilIdle()
        vm.onEvent(CreateAndLibraryEvent.UpdateUrlInput("http://legacy.example/app"))
        vm.onEvent(CreateAndLibraryEvent.DiscoverPageMetadata)
        advanceUntilIdle()

        assertEquals(0, fakeHttpFetcher.recordedCalls.size)
        assertFalse(vm.createState.value.isDiscovering)
        assertNotNull(vm.createState.value.discoveryNotice)

        // 2. HTTPS discovery failure does not block manual creation
        vm.onEvent(CreateAndLibraryEvent.UpdateUrlInput("https://offline.example/app"))
        vm.onEvent(CreateAndLibraryEvent.DiscoverPageMetadata)
        advanceUntilIdle()
        assertEquals(1, fakeHttpFetcher.recordedCalls.size)
        assertFalse(vm.createState.value.isDiscovering)
        assertNotNull(vm.createState.value.discoveryNotice)

        // 3. Invalid inputs show inline errors without DB write
        vm.onEvent(CreateAndLibraryEvent.UpdateNameInput("   "))
        vm.onEvent(CreateAndLibraryEvent.UpdateUrlInput("javascript:alert(1)"))
        vm.onEvent(CreateAndLibraryEvent.SubmitCreate())
        advanceUntilIdle()
        assertNotNull(vm.createState.value.nameError)
        assertTrue(liteAppRepository.getAllLiteApps().isEmpty())

        // 4. Fill name + bare host manually, disable shortcut pin, and save cleanly with monogram fallback
        vm.onEvent(CreateAndLibraryEvent.UpdateNameInput("Manual Offline App"))
        vm.onEvent(CreateAndLibraryEvent.UpdateUrlInput("manual.example/app"))
        vm.onEvent(CreateAndLibraryEvent.ToggleAddToHomeScreen)
        vm.onEvent(CreateAndLibraryEvent.ResetIconToMonogram)
        assertFalse(vm.createState.value.addToHomeScreen)

        vm.onEvent(CreateAndLibraryEvent.SubmitCreate())
        advanceUntilIdle()

        val saved = liteAppRepository.getAllLiteApps().single()
        assertEquals("Manual Offline App", saved.name)
        assertEquals("https://manual.example/app", saved.startUrl)
        assertNull(LiteAppIconStore.existingIconFileOrNull(filesDir, saved.key))
        assertTrue(fakeShortcutGateway.requestedApps.isEmpty())
        assertTrue(CreateAndLibraryEffect.NavigateBackToHome in effects)

        collectJob.cancel()
    }

    @Test
    fun library_bundledLoadCategorySearchAndOneTapInstall_tracksInstalledState() = runTest(testDispatcher) {
        val gate = CompletableDeferred<Unit>()
        fakeShortcutGateway.onRequest = {
            gate.await()
            PinShortcutOutcome.REQUESTED
        }

        val vm = createViewModel()
        val effects = mutableListOf<CreateAndLibraryEffect>()
        val collectJob = collectEffects(vm, effects)

        vm.onEvent(CreateAndLibraryEvent.LoadLibrary())
        advanceUntilIdle()

        val loaded = vm.libraryState.value
        assertFalse(loaded.isLoading)
        assertFalse(loaded.usingCustomCatalog)
        assertNull(loaded.bannerMessage)
        // Malicious javascript: item in fixture must be stripped by sanitizer
        assertEquals(3, loaded.recipes.size)
        assertEquals(listOf("Reference", "News", "Privacy & Search"), loaded.categories)

        // Filter by category and search query
        vm.onEvent(CreateAndLibraryEvent.SelectLibraryCategory("Reference"))
        assertEquals(listOf("Encyclopedia"), vm.libraryState.value.visibleRecipes.map { it.item.name })

        vm.onEvent(CreateAndLibraryEvent.SelectLibraryCategory(null))
        vm.onEvent(CreateAndLibraryEvent.UpdateLibrarySearch("planet"))
        assertEquals(listOf("Planet News"), vm.libraryState.value.visibleRecipes.map { it.item.name })
        vm.onEvent(CreateAndLibraryEvent.UpdateLibrarySearch(""))

        // One-tap install with single-flight installingUrl guard
        val wikiItem = loaded.recipes.first { it.item.name == "Encyclopedia" }.item
        val searchItem = loaded.recipes.first { it.item.name == "Safe Search" }.item
        vm.onEvent(CreateAndLibraryEvent.InstallRecipe(wikiItem))
        runCurrent()
        assertEquals("https://en.wikipedia.org/", vm.libraryState.value.installingUrl)

        // Second concurrent install tap must be ignored while installingUrl != null
        vm.onEvent(CreateAndLibraryEvent.InstallRecipe(searchItem))
        runCurrent()
        assertEquals("https://en.wikipedia.org/", vm.libraryState.value.installingUrl)

        gate.complete(Unit)
        advanceUntilIdle()

        assertNull(vm.libraryState.value.installingUrl)
        val installedApp = liteAppRepository.getByStartUrl("https://en.wikipedia.org/")
        assertNotNull(installedApp)
        installedApp!!
        assertEquals(Sandbox.DEFAULT.suffix, installedApp.sandbox)
        assertEquals("#3366CC", installedApp.themeColorHex)

        val searchEndpoints = liteAppRepository.getEndpoints(installedApp.key, EndpointRole.SEARCH)
        assertEquals(listOf("https://en.wikipedia.org/w/index.php?search=%s"), searchEndpoints.map { it.url })
        val feedEndpoints = liteAppRepository.getEndpoints(installedApp.key, EndpointRole.FEED)
        assertEquals(listOf("https://en.wikipedia.org/w/api.php?action=featuredfeed"), feedEndpoints.map { it.url })

        val updatedWikiUi = vm.libraryState.value.recipes.first { it.item.name == "Encyclopedia" }
        assertEquals(installedApp.key, updatedWikiUi.installedLiteAppKey)
        assertTrue(CreateAndLibraryEffect.NotifyHomeChanged in effects)
        assertTrue(
            effects.any {
                it is CreateAndLibraryEffect.ShowToast &&
                    it.key == AdminToastKey.LITE_APP_INSTALLED &&
                    it.arg == "Encyclopedia"
            },
        )

        // OpenInstalledRecipe emits LaunchLiteApp
        effects.clear()
        vm.onEvent(CreateAndLibraryEvent.OpenInstalledRecipe(installedApp.key))
        runCurrent()
        assertEquals(
            listOf(
                CreateAndLibraryEffect.LaunchLiteApp(
                    LiteAppLaunchRequest(liteAppKey = installedApp.key, destination = BrowserDestination.WEB),
                ),
            ),
            effects,
        )

        // CustomizeRecipe emits NavigateToCreateWithPrefill and pre-populates CreateLiteApp
        effects.clear()
        val newsItem = vm.libraryState.value.recipes.first { it.item.name == "Planet News" }.item
        vm.onEvent(CreateAndLibraryEvent.CustomizeRecipe(newsItem))
        runCurrent()
        val prefillEffect = effects.single() as? CreateAndLibraryEffect.NavigateToCreateWithPrefill
        assertNotNull(prefillEffect)
        assertEquals(
            AdminRoute.CreateLiteApp(
                prefillName = "Planet News",
                prefillUrl = "https://planet.example/",
                prefillThemeColorHex = "#2E7D32",
                prefillSearchUrl = null,
                prefillFeedUrl = "https://planet.example/rss.xml",
            ),
            prefillEffect!!.route,
        )

        val route = prefillEffect.route
        vm.onEvent(
            CreateAndLibraryEvent.PrepareCreateForm(
                prefillName = route.prefillName,
                prefillUrl = route.prefillUrl,
                prefillThemeColorHex = route.prefillThemeColorHex,
                prefillSearchUrl = route.prefillSearchUrl,
                prefillFeedUrl = route.prefillFeedUrl,
            ),
        )
        advanceUntilIdle()
        assertEquals("Planet News", vm.createState.value.nameInput)
        assertEquals("https://planet.example/", vm.createState.value.urlInput)
        assertEquals("#2E7D32", vm.createState.value.themeColorHex)
        assertEquals(
            listOf(DiscoveredFeedChoiceUi("https://planet.example/rss.xml", selected = true)),
            vm.createState.value.discoveredFeeds,
        )

        collectJob.cancel()
    }

    @Test
    fun library_customCatalogUrl_rejectsCleartextAndFallsBackGracefullyOnFetchFailure() =
        runTest(testDispatcher) {
            var remoteResponse: Result<HttpFetchResult> = Result.success(
                HttpFetchResult(
                    statusCode = 200,
                    finalUrl = "https://custom.example/lib.json",
                    bodyBytes = """
                        {
                          "apps": [
                            {
                              "name": "Custom Docs",
                              "start_url": "https://docs.custom.example/",
                              "category": "Developer"
                            },
                            {
                              "name": "Evil File Link",
                              "start_url": "file:///etc/passwd",
                              "category": "Developer"
                            }
                          ]
                        }
                    """.trimIndent().toByteArray(Charsets.UTF_8),
                    contentType = "application/json",
                ),
            )
            fakeHttpFetcher.onFetch = { _, _, _, _ -> remoteResponse }

            val vm = createViewModel()
            val effects = mutableListOf<CreateAndLibraryEffect>()
            val collectJob = collectEffects(vm, effects)

            vm.onEvent(CreateAndLibraryEvent.LoadLibrary())
            advanceUntilIdle()
            assertEquals(3, vm.libraryState.value.recipes.size)

            // Reject external cleartext HTTP custom catalog URL without touching fetcher or prefs
            vm.onEvent(CreateAndLibraryEvent.OpenCustomCatalogModal)
            vm.onEvent(CreateAndLibraryEvent.UpdateCustomCatalogDraft("http://evil.example/lib.json"))
            vm.onEvent(CreateAndLibraryEvent.SubmitCustomCatalogUrl)
            advanceUntilIdle()

            val modalWithError = vm.activeModal.value as? CreateAndLibraryModal.CustomCatalogUrl
            assertNotNull(modalWithError?.error)
            assertNull(prefsRepository.getCustomLiteAppsLibraryUrl())
            assertTrue(fakeHttpFetcher.recordedCalls.isEmpty())

            // Accept HTTPS custom catalog URL and enforce 1 MiB byte cap
            vm.onEvent(CreateAndLibraryEvent.UpdateCustomCatalogDraft("https://custom.example/lib.json"))
            vm.onEvent(CreateAndLibraryEvent.SubmitCustomCatalogUrl)
            advanceUntilIdle()

            assertNull(vm.activeModal.value)
            assertEquals("https://custom.example/lib.json", prefsRepository.getCustomLiteAppsLibraryUrl())
            assertEquals(1, fakeHttpFetcher.recordedCalls.size)
            assertEquals(1_048_576L, fakeHttpFetcher.recordedCalls.single().maxBytes)
            assertTrue(vm.libraryState.value.usingCustomCatalog)
            assertNull(vm.libraryState.value.bannerMessage)
            assertEquals(listOf("Custom Docs"), vm.libraryState.value.recipes.map { it.item.name })

            // Remote HTTP 500 falls back cleanly to bundled catalog with non-blocking banner
            remoteResponse = Result.success(
                HttpFetchResult(
                    statusCode = 500,
                    finalUrl = "https://custom.example/lib.json",
                    bodyBytes = "Server Error".toByteArray(Charsets.UTF_8),
                    contentType = "text/plain",
                ),
            )
            vm.onEvent(CreateAndLibraryEvent.LoadLibrary(forceNetwork = true))
            advanceUntilIdle()

            assertFalse(vm.libraryState.value.usingCustomCatalog)
            assertEquals("https://custom.example/lib.json", vm.libraryState.value.customCatalogUrl)
            assertNotNull(vm.libraryState.value.bannerMessage)
            assertEquals(3, vm.libraryState.value.recipes.size)

            // Reset to bundled clears pref, clears banner, and emits CATALOG_RESET toast
            effects.clear()
            vm.onEvent(CreateAndLibraryEvent.ResetCustomCatalogToBundled)
            advanceUntilIdle()

            assertNull(prefsRepository.getCustomLiteAppsLibraryUrl())
            assertNull(vm.libraryState.value.customCatalogUrl)
            assertFalse(vm.libraryState.value.usingCustomCatalog)
            assertNull(vm.libraryState.value.bannerMessage)
            assertEquals(3, vm.libraryState.value.recipes.size)
            assertTrue(
                effects.any { it is CreateAndLibraryEffect.ShowToast && it.key == AdminToastKey.CATALOG_RESET },
            )

            collectJob.cancel()
        }

    @Test
    fun keyCollisionTruncationAndDiscoveryCancellation_handleBoundariesSafely() = runTest(testDispatcher) {
        val longBaseKey = "a".repeat(128)
        val truncatedDashTwo = "${"a".repeat(126)}-2"
        liteAppRepository.upsertLiteApp(
            LiteApp(key = longBaseKey, name = "Long 1", startUrl = "https://one.example/", displayOrder = 0L),
        )
        liteAppRepository.upsertLiteApp(
            LiteApp(key = truncatedDashTwo, name = "Long 2", startUrl = "https://two.example/", displayOrder = 1L),
        )

        val discoverStarted = CompletableDeferred<Unit>()
        val discoverHold = CompletableDeferred<Unit>()
        fakeHttpFetcher.onFetch = { _, _, _, _ ->
            discoverStarted.complete(Unit)
            discoverHold.await()
            Result.failure(IOException("Should have been cancelled"))
        }

        val vm = createViewModel(generateLiteAppKeyFn = { longBaseKey })
        vm.onEvent(CreateAndLibraryEvent.PrepareCreateForm())
        vm.onEvent(CreateAndLibraryEvent.UpdateUrlInput("https://slow.example/"))
        vm.onEvent(CreateAndLibraryEvent.DiscoverPageMetadata)
        runCurrent()
        discoverStarted.await()
        assertTrue(vm.createState.value.isDiscovering)

        // Updating URL input must cancel active discovery job immediately
        vm.onEvent(CreateAndLibraryEvent.UpdateUrlInput("https://three.example/"))
        assertFalse(vm.createState.value.isDiscovering)
        discoverHold.complete(Unit)
        advanceUntilIdle()

        vm.onEvent(CreateAndLibraryEvent.UpdateNameInput("Long 3"))
        vm.onEvent(CreateAndLibraryEvent.SubmitCreate())
        advanceUntilIdle()

        val expectedKey = "${"a".repeat(126)}-3"
        val created = liteAppRepository.getByKey(expectedKey)
        assertNotNull(created)
        assertEquals(128, created!!.key.length)
        assertTrue(LiteAppValidators.isValidStorageKey(created.key))
    }

    @Test
    fun submitCreate_iconWriteFailure_rollsBackLiteAppAndEmitsOperationFailed() = runTest(testDispatcher) {
        // Replace filesDir with a regular file so LiteAppIconStore.writeIconPng fails atomically
        val blockingFile = tempFolder.newFile("not-a-directory")
        val vm = createViewModel(overrideFilesDir = blockingFile)
        val effects = mutableListOf<CreateAndLibraryEffect>()
        val collectJob = collectEffects(vm, effects)
        advanceUntilIdle()

        vm.onEvent(CreateAndLibraryEvent.PrepareCreateForm())
        vm.onEvent(CreateAndLibraryEvent.UpdateUrlInput("https://rollback.example/"))
        vm.onEvent(CreateAndLibraryEvent.UpdateNameInput("Rollback App"))
        vm.onEvent(CreateAndLibraryEvent.OnLocalIconPicked(SAMPLE_PNG_BYTES))
        assertArrayEquals(SAMPLE_PNG_BYTES, vm.createState.value.pendingIconPngBytes)

        vm.onEvent(CreateAndLibraryEvent.SubmitCreate())
        advanceUntilIdle()

        assertTrue(liteAppRepository.getAllLiteApps().isEmpty())
        assertFalse(vm.createState.value.isSaving)
        assertTrue(CreateAndLibraryEffect.NavigateBackToHome !in effects)
        assertTrue(
            effects.any { it is CreateAndLibraryEffect.ShowToast && it.key == AdminToastKey.OPERATION_FAILED },
        )

        collectJob.cancel()
    }

    @Test
    fun iconCandidateSelectionLocalIconValidationAndPersistenceRefresh_behaveSafely() =
        runTest(testDispatcher) {
            val secondPng = SAMPLE_PNG_BYTES.copyOf().also { it[it.lastIndex] = 0x1E }
            fakeIconGateway.onFetch = { url ->
                when (url) {
                    "https://icon.example/first.png" -> Result.success(secondPng)
                    else -> Result.failure(IOException("404"))
                }
            }

            val vm = createViewModel()
            val effects = mutableListOf<CreateAndLibraryEffect>()
            val collectJob = collectEffects(vm, effects)

            // Valid local PNG pick sets pendingIconPngBytes and preserves immutability against caller mutation
            vm.onEvent(CreateAndLibraryEvent.PrepareCreateForm())
            advanceUntilIdle()

            val mutablePick = SAMPLE_PNG_BYTES.copyOf()
            vm.onEvent(CreateAndLibraryEvent.OnLocalIconPicked(mutablePick))
            mutablePick[8] = 0x7F
            assertArrayEquals(SAMPLE_PNG_BYTES, vm.createState.value.pendingIconPngBytes)

            // Invalid non-PNG bytes or pick failure emits ICON_PICK_FAILED without overwriting valid icon
            vm.onEvent(CreateAndLibraryEvent.OnLocalIconPicked("not-a-png".toByteArray()))
            vm.onEvent(CreateAndLibraryEvent.OnLocalIconPickFailed)
            runCurrent()
            assertEquals(2, effects.count { it == CreateAndLibraryEffect.ShowToast(AdminToastKey.ICON_PICK_FAILED) })
            assertArrayEquals(SAMPLE_PNG_BYTES, vm.createState.value.pendingIconPngBytes)

            // Select discovered icon candidate: valid loads PNG, failed fetch clears preview & emits toast
            effects.clear()
            vm.onEvent(CreateAndLibraryEvent.SelectDiscoveredIcon("https://icon.example/first.png"))
            advanceUntilIdle()
            assertEquals("https://icon.example/first.png", vm.createState.value.selectedIconUrl)
            assertArrayEquals(secondPng, vm.createState.value.pendingIconPngBytes)

            vm.onEvent(CreateAndLibraryEvent.SelectDiscoveredIcon("https://icon.example/missing.png"))
            advanceUntilIdle()
            assertNull(vm.createState.value.pendingIconPngBytes)
            assertTrue(CreateAndLibraryEffect.ShowToast(AdminToastKey.ICON_PICK_FAILED) in effects)

            // Unsafe cleartext redirect on custom catalog falls back to bundled catalog cleanly
            prefsRepository.setCustomLiteAppsLibraryUrl("https://custom.example/lib.json")
            fakeHttpFetcher.onFetch = { _, _, _, _ ->
                Result.success(
                    HttpFetchResult(
                        statusCode = 200,
                        finalUrl = "http://downgraded.example/lib.json",
                        bodyBytes = DEFAULT_BUNDLED_LIBRARY_JSON.toByteArray(),
                        contentType = "application/json",
                    ),
                )
            }
            vm.onEvent(CreateAndLibraryEvent.LoadLibrary(forceNetwork = true))
            advanceUntilIdle()
            assertFalse(vm.libraryState.value.usingCustomCatalog)
            assertNotNull(vm.libraryState.value.bannerMessage)
            assertEquals(3, vm.libraryState.value.recipes.size)

            // External DB change reflected on refreshFromPersistence()
            liteAppRepository.upsertLiteApp(
                LiteApp(key = "ext-wiki", name = "Wiki", startUrl = "https://en.wikipedia.org/"),
            )
            liteAppRepository.upsertSandboxMetadata(
                SandboxMetadata(sandbox = Sandbox.GREEN, label = "Work", enabled = true),
            )
            vm.refreshFromPersistence()
            advanceUntilIdle()
            assertEquals("Work", vm.createState.value.sandboxLabels[Sandbox.GREEN])
            assertEquals(
                "ext-wiki",
                vm.libraryState.value.recipes.first { it.item.name == "Encyclopedia" }.installedLiteAppKey,
            )

            collectJob.cancel()
        }

    @Test
    fun selectDiscoveredIcon_switchingCandidate_clearsStaleBytesImmediatelyBeforeFetchCompletes() =
        runTest(testDispatcher) {
            val secondPng = SAMPLE_PNG_BYTES.copyOf().also { it[it.lastIndex] = 0x2F }
            val secondGate = CompletableDeferred<Result<ByteArray>>()
            fakeIconGateway.onFetch = { url ->
                when (url) {
                    "https://icon.example/first.png" -> Result.success(SAMPLE_PNG_BYTES)
                    "https://icon.example/second.png" -> secondGate.await()
                    else -> Result.failure(IOException("Unexpected icon URL: $url"))
                }
            }

            val vm = createViewModel()
            advanceUntilIdle()
            vm.onEvent(CreateAndLibraryEvent.PrepareCreateForm())
            advanceUntilIdle()

            vm.onEvent(CreateAndLibraryEvent.UpdateUrlInput("https://switch-icon.example/"))
            vm.onEvent(CreateAndLibraryEvent.UpdateNameInput("Switch Icon App"))
            vm.onEvent(CreateAndLibraryEvent.SelectDiscoveredIcon("https://icon.example/first.png"))
            advanceUntilIdle()
            assertArrayEquals(SAMPLE_PNG_BYTES, vm.createState.value.pendingIconPngBytes)

            // Switch to candidate 2 while its fetch is still in flight -> stale bytes cleared immediately
            vm.onEvent(CreateAndLibraryEvent.SelectDiscoveredIcon("https://icon.example/second.png"))
            runCurrent()
            assertEquals("https://icon.example/second.png", vm.createState.value.selectedIconUrl)
            assertNull(vm.createState.value.pendingIconPngBytes)

            // Saving right away must not persist candidate 1's stale bytes
            vm.onEvent(CreateAndLibraryEvent.SubmitCreate())
            advanceUntilIdle()
            val saved = liteAppRepository.getAllLiteApps().single()
            assertNull(LiteAppIconStore.existingIconFileOrNull(filesDir, saved.key))

            // Start fresh form and verify candidate 2 bytes apply once completed
            vm.onEvent(CreateAndLibraryEvent.PrepareCreateForm())
            advanceUntilIdle()
            vm.onEvent(CreateAndLibraryEvent.SelectDiscoveredIcon("https://icon.example/first.png"))
            advanceUntilIdle()
            vm.onEvent(CreateAndLibraryEvent.SelectDiscoveredIcon("https://icon.example/second.png"))
            runCurrent()
            assertNull(vm.createState.value.pendingIconPngBytes)

            secondGate.complete(Result.success(secondPng))
            advanceUntilIdle()
            assertEquals("https://icon.example/second.png", vm.createState.value.selectedIconUrl)
            assertArrayEquals(secondPng, vm.createState.value.pendingIconPngBytes)
        }

    @Test
    fun customCatalogUrl_dismissMidValidation_cancelsSaveReloadAndToast() = runTest(testDispatcher) {
        val prefsIo = PausableDispatcher(testDispatcher)
        val prefsDb = DatabaseFactory.createPrefsDatabase(prefsDriver)
        val gatedPrefsRepo = PrefsRepository(prefsDb, ioDispatcher = prefsIo)

        val vm = createViewModel(overridePrefsRepository = gatedPrefsRepo)
        val effects = mutableListOf<CreateAndLibraryEffect>()
        val collectJob = collectEffects(vm, effects)

        vm.onEvent(CreateAndLibraryEvent.LoadLibrary())
        advanceUntilIdle()
        fakeHttpFetcher.recordedCalls.clear()
        effects.clear()

        vm.onEvent(CreateAndLibraryEvent.OpenCustomCatalogModal)
        vm.onEvent(CreateAndLibraryEvent.UpdateCustomCatalogDraft("https://custom.example/lib.json"))

        prefsIo.paused = true
        vm.onEvent(CreateAndLibraryEvent.SubmitCustomCatalogUrl)
        runCurrent()
        assertTrue((vm.activeModal.value as? CreateAndLibraryModal.CustomCatalogUrl)?.isValidating == true)

        vm.onEvent(CreateAndLibraryEvent.DismissModal)
        assertNull(vm.activeModal.value)

        prefsIo.paused = false
        prefsIo.drainAll()
        advanceUntilIdle()

        assertNull(prefsRepository.getCustomLiteAppsLibraryUrl())
        assertTrue(fakeHttpFetcher.recordedCalls.isEmpty())
        assertTrue(
            effects.none { it is CreateAndLibraryEffect.ShowToast && it.key == AdminToastKey.CATALOG_UPDATED },
        )

        collectJob.cancel()
    }

    @Test
    fun submitCreate_iconWriteFailure_cascadeDeletesFeedsAndSearchEndpointsWithLiteApp() =
        runTest(testDispatcher) {
            val blockingFile = tempFolder.newFile("not-a-directory-with-feeds")
            val vm = createViewModel(overrideFilesDir = blockingFile)
            val effects = mutableListOf<CreateAndLibraryEffect>()
            val collectJob = collectEffects(vm, effects)
            advanceUntilIdle()

            vm.onEvent(
                CreateAndLibraryEvent.PrepareCreateForm(
                    prefillName = "Cascade Rollback App",
                    prefillUrl = "https://cascade-rollback.example/",
                    prefillSearchUrl = "https://cascade-rollback.example/search?q=%s",
                    prefillFeedUrl = "https://cascade-rollback.example/rss.xml",
                ),
            )
            advanceUntilIdle()
            vm.onEvent(CreateAndLibraryEvent.OnLocalIconPicked(SAMPLE_PNG_BYTES))
            vm.onEvent(CreateAndLibraryEvent.SubmitCreate())
            advanceUntilIdle()

            assertTrue(liteAppRepository.getAllLiteApps().isEmpty())
            assertEquals(0, liteAppRepository.countAllEndpoints())
            val rawEndpointCount = liteBoxDriver.executeQuery(
                identifier = null,
                sql = "SELECT COUNT(*) FROM Endpoint",
                mapper = { cursor ->
                    QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L)
                },
                parameters = 0,
            ).value
            assertEquals(0L, rawEndpointCount)
            assertFalse(vm.createState.value.isSaving)
            assertTrue(
                effects.any { it is CreateAndLibraryEffect.ShowToast && it.key == AdminToastKey.OPERATION_FAILED },
            )

            collectJob.cancel()
        }

    @Test
    fun discoveryUnexpectedExceptionFormResetAndOversizedCatalog_behaveSafely() = runTest(testDispatcher) {
        fakeHttpFetcher.onFetch = { url, _, _, _ ->
            if (url == "https://crash.example/") {
                throw IllegalStateException("Unexpected discovery throw")
            } else {
                Result.success(
                    HttpFetchResult(
                        statusCode = 200,
                        finalUrl = url,
                        bodyBytes = ByteArray(CreateAndLibraryViewModel.MAX_CATALOG_BYTES.toInt() + 1) { ' '.code.toByte() },
                        contentType = "application/json",
                    ),
                )
            }
        }

        val vm = createViewModel()
        advanceUntilIdle()

        // 1. Unexpected throwable from discoverer resets isDiscovering = false and shows discoveryNotice
        vm.onEvent(CreateAndLibraryEvent.PrepareCreateForm())
        advanceUntilIdle()
        vm.onEvent(CreateAndLibraryEvent.UpdateUrlInput("https://crash.example/"))
        vm.onEvent(CreateAndLibraryEvent.DiscoverPageMetadata)
        advanceUntilIdle()
        assertFalse(vm.createState.value.isDiscovering)
        assertNotNull(vm.createState.value.discoveryNotice)

        // 2. PrepareCreateForm resets addToHomeScreen = true even after abandoned form toggled it false
        vm.onEvent(CreateAndLibraryEvent.ToggleAddToHomeScreen)
        assertFalse(vm.createState.value.addToHomeScreen)
        vm.onEvent(CreateAndLibraryEvent.PrepareCreateForm())
        assertTrue(vm.createState.value.addToHomeScreen)
        advanceUntilIdle()
        assertTrue(vm.createState.value.addToHomeScreen)

        // 3. Custom catalog exceeding MAX_CATALOG_BYTES is rejected and falls back to bundled catalog
        prefsRepository.setCustomLiteAppsLibraryUrl("https://oversized.example/lib.json")
        vm.onEvent(CreateAndLibraryEvent.LoadLibrary(forceNetwork = true))
        advanceUntilIdle()
        assertFalse(vm.libraryState.value.usingCustomCatalog)
        assertTrue(vm.libraryState.value.bannerMessage?.contains("exceeds") == true)
        assertEquals(3, vm.libraryState.value.recipes.size)
    }

    private fun createViewModel(
        overrideFilesDir: File = filesDir,
        overridePrefsRepository: PrefsRepository = prefsRepository,
        generateLiteAppKeyFn: (String) -> String = ::generateLiteAppKey,
    ): CreateAndLibraryViewModel {
        val discoverer = LiteAppMetadataDiscoverer(
            httpFetcher = fakeHttpFetcher,
            iconDecodeGateway = fakeIconGateway,
            monitorUserAgentProvider = { "LiteBoxTest/1.0" },
            extractPageMetadataFn = { html, baseUrl -> extractPageMetadata(html, baseUrl) },
            parseWebManifestFn = { json, manifestUrl -> parseWebManifest(json, manifestUrl) },
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
        )
        return CreateAndLibraryViewModel(
            liteAppRepository = liteAppRepository,
            prefsRepository = overridePrefsRepository,
            httpFetcher = fakeHttpFetcher,
            metadataDiscoverer = discoverer,
            iconDecodeGateway = fakeIconGateway,
            shortcutPinGateway = fakeShortcutGateway,
            filesDir = overrideFilesDir,
            bundledLibraryJsonProvider = { bundledLibraryJson },
            generateLiteAppKeyFn = generateLiteAppKeyFn,
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
        )
    }

    private class PausableDispatcher(
        private val delegate: CoroutineDispatcher,
    ) : CoroutineDispatcher() {
        var paused: Boolean = false
        private val pending = ArrayDeque<Pair<CoroutineContext, Runnable>>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (paused) {
                pending.addLast(context to block)
            } else {
                delegate.dispatch(context, block)
            }
        }

        fun drainAll() {
            while (pending.isNotEmpty()) {
                val (ctx, runnable) = pending.removeFirst()
                delegate.dispatch(ctx, runnable)
            }
        }
    }

    private fun TestScope.collectEffects(
        vm: CreateAndLibraryViewModel,
        target: MutableList<CreateAndLibraryEffect>,
    ): Job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
        vm.effects.collect { target += it }
    }

    private data class RecordedFetchCall(
        val url: String,
        val forceNetwork: Boolean,
        val userAgent: String?,
        val maxBytes: Long,
    )

    private class FakeHttpFetcher : HttpFetcher {
        val recordedCalls = mutableListOf<RecordedFetchCall>()
        var onFetch: suspend (String, Boolean, String?, Long) -> Result<HttpFetchResult> = { _, _, _, _ ->
            Result.failure(IOException("Unconfigured FakeHttpFetcher"))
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
        ): Result<Int> = error("Unused in CreateAndLibraryViewModelTest")
    }

    private class FakeIconDecodeGateway : IconDecodeGateway {
        var onFetch: suspend (String) -> Result<ByteArray> = { Result.failure(IOException("No icon")) }
        var onDecode: suspend (ByteArray) -> Result<ByteArray> = { Result.success(it) }

        override suspend fun fetchRemoteIconPng(url: String): Result<ByteArray> = onFetch(url)

        override suspend fun decodeIconBytesToPng(rawBytes: ByteArray): Result<ByteArray> = onDecode(rawBytes)
    }

    private class FakeShortcutPinGateway : ShortcutPinGateway {
        val requestedApps = mutableListOf<LiteApp>()
        var onRequest: suspend (LiteApp) -> PinShortcutOutcome = { PinShortcutOutcome.REQUESTED }

        override suspend fun requestPinShortcut(liteApp: LiteApp): PinShortcutOutcome {
            requestedApps += liteApp
            return onRequest(liteApp)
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

        private val DEFAULT_BUNDLED_LIBRARY_JSON: String = """
            {
              "apps": [
                {
                  "name": "Encyclopedia",
                  "start_url": "https://en.wikipedia.org/",
                  "category": "Reference",
                  "theme_color": "#3366CC",
                  "description": "Free online encyclopedia",
                  "search_url": "https://en.wikipedia.org/w/index.php?search=%s",
                  "feed_url": "https://en.wikipedia.org/w/api.php?action=featuredfeed"
                },
                {
                  "name": "Planet News",
                  "start_url": "https://planet.example/",
                  "category": "News",
                  "theme_color": "#2E7D32",
                  "description": "Independent science and world news",
                  "feed_url": "https://planet.example/rss.xml"
                },
                {
                  "name": "Safe Search",
                  "start_url": "https://duckduckgo.com/",
                  "category": "Privacy & Search",
                  "theme_color": "#DE5833",
                  "description": "Private web search",
                  "search_url": "https://duckduckgo.com/?q=%s"
                },
                {
                  "name": "Blocked Script",
                  "start_url": "javascript:alert(1)",
                  "category": "Unsafe"
                }
              ]
            }
        """.trimIndent()
    }
}
