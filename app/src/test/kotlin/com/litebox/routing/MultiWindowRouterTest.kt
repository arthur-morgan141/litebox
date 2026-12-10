package com.litebox.routing

import android.content.Intent
import app.cash.sqldelight.Query
import app.cash.sqldelight.Transacter
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.litebox.AdminActivity
import com.litebox.BrowserActivity
import com.litebox.BrowserActivityBlue
import com.litebox.IncognitoActivity
import com.litebox.core.database.DatabaseFactory
import com.litebox.core.database.FeedRepository
import com.litebox.core.database.LiteAppRepository
import com.litebox.core.database.litebox.LiteBoxDatabase
import com.litebox.core.database.prefs.PrefsDatabase
import com.litebox.core.model.BrowserDestination
import com.litebox.core.model.FeedEntry
import com.litebox.core.model.LiteApp
import com.litebox.core.model.LiteAppLaunchRequest
import com.litebox.core.model.PendingUrlAction
import com.litebox.core.model.Sandbox
import com.litebox.core.prefs.PrefsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import uniffi.litebox_core.ContentBlockerEngine
import uniffi.litebox_core.cleanUrl
import java.io.File

class MultiWindowRouterTest {
    private val testDispatcher = StandardTestDispatcher()
    private lateinit var rawLiteBoxDriver: JdbcSqliteDriver
    private lateinit var interceptedLiteBoxDriver: InterceptingSqlDriver
    private lateinit var prefsDriver: JdbcSqliteDriver
    private lateinit var liteAppRepository: LiteAppRepository
    private lateinit var feedRepository: FeedRepository
    private lateinit var prefsRepository: PrefsRepository
    private lateinit var blockerEngine: ContentBlockerEngine
    private lateinit var fakeTasks: MutableList<AppTaskSnapshot>
    private lateinit var fakeLauncher: FakeActivityLauncher
    private var currentClockMs: Long = 1_750_000_000_000L

    @Before
    fun setUp() {
        rawLiteBoxDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        LiteBoxDatabase.Schema.create(rawLiteBoxDriver)
        rawLiteBoxDriver.execute(null, "PRAGMA foreign_keys = ON", 0)
        interceptedLiteBoxDriver = InterceptingSqlDriver(rawLiteBoxDriver)
        val liteBoxDb = DatabaseFactory.createLiteBoxDatabase(interceptedLiteBoxDriver)
        liteAppRepository = LiteAppRepository(liteBoxDb, interceptedLiteBoxDriver, testDispatcher)
        feedRepository = FeedRepository(liteBoxDb, testDispatcher)

        prefsDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        PrefsDatabase.Schema.create(prefsDriver)
        prefsDriver.execute(null, "PRAGMA foreign_keys = ON", 0)
        val prefsDb = DatabaseFactory.createPrefsDatabase(prefsDriver)
        prefsRepository = PrefsRepository(prefsDb, ioDispatcher = testDispatcher)

        val pslBytes = File(requireNotNull(System.getProperty("litebox.pslAssetPath"))).readBytes()
        blockerEngine = ContentBlockerEngine(pslBytes)

        fakeTasks = mutableListOf()
        fakeLauncher = FakeActivityLauncher()
    }

    @After
    fun tearDown() {
        blockerEngine.close()
        rawLiteBoxDriver.close()
        prefsDriver.close()
    }

    @Test
    fun routeExternalIntent_trackingEnabled_unwrapsStripsParamsIncrementsCounterAndMatches3TierHost() =
        runTest(testDispatcher) {
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = "news-app",
                    name = "News App",
                    startUrl = "https://www.example.co.uk/",
                    sandbox = Sandbox.BLUE.suffix,
                ),
            )
            prefsRepository.setTrackingProtectionEnabled(true)

            val router = createRouter()
            val parsed = WebIntentParser.parseRaw(
                intentDataString = "https://www.google.com/url?q=https%3A%2F%2Fm.example.co.uk%2Fstory%3Futm_source%3Dx%26id%3D5",
                pageExtra = null,
                urlExtra = null,
                explicitKeyExtra = null,
                destinationExtra = null,
                hasAppBrowserCategory = false,
                feedSourceUrlExtra = null,
                entryIdsExtra = null,
                hasNotificationId = false,
                notificationIdExtra = 0,
            )

            val outcome = router.routeExternalIntent(parsed)

            assertEquals(
                RouteOutcome.LaunchedNewDocument(
                    targetClass = BrowserActivityBlue::class.java,
                    liteAppKey = "news-app",
                    url = "https://m.example.co.uk/story?id=5",
                    destination = BrowserDestination.WEB,
                ),
                outcome,
            )
            assertEquals(1, fakeLauncher.browserLaunches.size)
            assertEquals(
                LaunchCall(
                    targetClass = BrowserActivityBlue::class.java,
                    url = "https://m.example.co.uk/story?id=5",
                    liteAppKey = "news-app",
                    destination = BrowserDestination.WEB,
                ),
                fakeLauncher.browserLaunches.single(),
            )
            assertEquals(
                PendingUrlAction(
                    liteAppKey = "news-app",
                    url = "https://m.example.co.uk/story?id=5",
                    navigateToSettings = false,
                ),
                liteAppRepository.consumePendingUrl("news-app"),
            )
            assertTrue(prefsRepository.getTrackingUrlsRemovedCount() > 0L)
        }

    @Test
    fun routeExternalIntent_matchingRunningTask_reusesOnlyWhenSandboxClassMatches() =
        runTest(testDispatcher) {
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = "news-app",
                    name = "News App",
                    startUrl = "https://www.example.co.uk/",
                    sandbox = Sandbox.BLUE.suffix,
                ),
            )

            var staleDefaultMoved = 0
            var ignoredAdminMoved = 0
            fakeTasks += AppTaskSnapshot(
                componentClassName = AdminActivity::class.java.name,
                categories = setOf("news-app"),
                dataHost = "www.example.co.uk",
                moveToFront = { ignoredAdminMoved++ },
            )
            fakeTasks += AppTaskSnapshot(
                componentClassName = BrowserActivity::class.java.name,
                categories = setOf("news-app"),
                dataHost = "www.example.co.uk",
                moveToFront = { staleDefaultMoved++ },
            )

            val router = createRouter()
            val intentForNews = WebIntentParser.parseRaw(
                intentDataString = "https://m.example.co.uk/article",
                pageExtra = null,
                urlExtra = null,
                explicitKeyExtra = null,
                destinationExtra = null,
                hasAppBrowserCategory = false,
                feedSourceUrlExtra = null,
                entryIdsExtra = null,
                hasNotificationId = false,
                notificationIdExtra = 0,
            )

            // Wrong sandbox class task must NOT be reused.
            val firstOutcome = router.routeExternalIntent(intentForNews)
            assertTrue(firstOutcome is RouteOutcome.LaunchedNewDocument)
            assertEquals(BrowserActivityBlue::class.java, (firstOutcome as RouteOutcome.LaunchedNewDocument).targetClass)
            assertEquals(0, staleDefaultMoved)
            assertEquals(0, ignoredAdminMoved)
            assertEquals(1, fakeLauncher.browserLaunches.size)

            // Task on BrowserActivityBlue with category "news-app" must be reused.
            var blueCategoryTaskMoved = 0
            fakeTasks.clear()
            fakeTasks += AppTaskSnapshot(
                componentClassName = BrowserActivityBlue::class.java.name,
                categories = setOf("news-app"),
                dataHost = null,
                moveToFront = { blueCategoryTaskMoved++ },
            )

            val categoryOutcome = router.routeExternalIntent(intentForNews)
            assertEquals(
                RouteOutcome.ReusedTask(
                    targetClass = BrowserActivityBlue::class.java,
                    liteAppKey = "news-app",
                    url = "https://m.example.co.uk/article",
                ),
                categoryOutcome,
            )
            assertEquals(1, blueCategoryTaskMoved)
            assertEquals(1, fakeLauncher.browserLaunches.size)

            // Task on BrowserActivityBlue with another Lite-App category must NOT be reused even if host matches.
            var otherAppTaskMoved = 0
            var noCategoryHostTaskMoved = 0
            fakeTasks.clear()
            fakeTasks += AppTaskSnapshot(
                componentClassName = BrowserActivityBlue::class.java.name,
                categories = setOf("other-app"),
                dataHost = "m.example.co.uk",
                moveToFront = { otherAppTaskMoved++ },
            )
            fakeTasks += AppTaskSnapshot(
                componentClassName = BrowserActivityBlue::class.java.name,
                categories = setOf(Intent.CATEGORY_DEFAULT, Intent.CATEGORY_BROWSABLE),
                dataHost = "M.EXAMPLE.CO.UK.",
                moveToFront = { noCategoryHostTaskMoved++ },
            )

            val hostFallbackOutcome = router.routeExternalIntent(intentForNews)
            assertEquals(
                RouteOutcome.ReusedTask(
                    targetClass = BrowserActivityBlue::class.java,
                    liteAppKey = "news-app",
                    url = "https://m.example.co.uk/article",
                ),
                hostFallbackOutcome,
            )
            assertEquals(0, otherAppTaskMoved)
            assertEquals(1, noCategoryHostTaskMoved)
        }

    @Test
    fun routeExternalIntent_unmatchedUrl_opensIncognitoAndNeverReusesExistingIncognitoTask() =
        runTest(testDispatcher) {
            var incognitoMoved = 0
            fakeTasks += AppTaskSnapshot(
                componentClassName = IncognitoActivity::class.java.name,
                categories = emptySet(),
                dataHost = "unmatched.example",
                moveToFront = { incognitoMoved++ },
            )

            val router = createRouter()
            val parsed = WebIntentParser.parseRaw(
                intentDataString = "https://unmatched.example/2",
                pageExtra = null,
                urlExtra = null,
                explicitKeyExtra = null,
                destinationExtra = null,
                hasAppBrowserCategory = false,
                feedSourceUrlExtra = null,
                entryIdsExtra = null,
                hasNotificationId = false,
                notificationIdExtra = 0,
            )

            val outcome = router.routeExternalIntent(parsed)

            assertEquals(
                RouteOutcome.LaunchedNewDocument(
                    targetClass = IncognitoActivity::class.java,
                    liteAppKey = null,
                    url = "https://unmatched.example/2",
                    destination = BrowserDestination.WEB,
                ),
                outcome,
            )
            assertEquals(0, incognitoMoved)
            assertEquals(1, fakeLauncher.browserLaunches.size)

            // forceIncognito = true on a saved Lite-App must also bypass its sandbox and task reuse.
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = "work-app",
                    name = "Work App",
                    startUrl = "https://work.example/",
                    sandbox = Sandbox.BLUE.suffix,
                ),
            )
            var workMoved = 0
            fakeTasks += AppTaskSnapshot(
                componentClassName = BrowserActivityBlue::class.java.name,
                categories = setOf("work-app"),
                dataHost = "work.example",
                moveToFront = { workMoved++ },
            )
            val forcedIncognito = router.routeLaunchRequest(
                LiteAppLaunchRequest(
                    liteAppKey = "work-app",
                    url = "https://work.example/doc",
                    destination = BrowserDestination.WEB,
                    forceIncognito = true,
                ),
            )
            assertEquals(
                RouteOutcome.LaunchedNewDocument(
                    targetClass = IncognitoActivity::class.java,
                    liteAppKey = null,
                    url = "https://work.example/doc",
                    destination = BrowserDestination.WEB,
                ),
                forcedIncognito,
            )
            assertEquals(0, workMoved)
            assertNull(liteAppRepository.consumePendingUrl("work-app"))
        }

    @Test
    fun routeLaunchRequest_readerDestination_skipsTaskReuseAndPassesReaderDestination() =
        runTest(testDispatcher) {
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = "news-app",
                    name = "News App",
                    startUrl = "https://www.example.co.uk/",
                    sandbox = Sandbox.BLUE.suffix,
                ),
            )
            var blueTaskMoved = 0
            fakeTasks += AppTaskSnapshot(
                componentClassName = BrowserActivityBlue::class.java.name,
                categories = setOf("news-app"),
                dataHost = "www.example.co.uk",
                moveToFront = { blueTaskMoved++ },
            )

            val router = createRouter()
            val outcome = router.routeLaunchRequest(
                LiteAppLaunchRequest(
                    liteAppKey = "news-app",
                    url = null,
                    destination = BrowserDestination.READER,
                    forceIncognito = false,
                ),
            )

            assertEquals(
                RouteOutcome.LaunchedNewDocument(
                    targetClass = BrowserActivityBlue::class.java,
                    liteAppKey = "news-app",
                    url = "https://www.example.co.uk/",
                    destination = BrowserDestination.READER,
                ),
                outcome,
            )
            assertEquals(0, blueTaskMoved)
            assertNull(liteAppRepository.consumePendingUrl("news-app"))
            assertEquals(1, fakeLauncher.browserLaunches.size)

            // LITE_APP_SETTINGS destination persists navigateToSettings = true in PendingUrlAction.
            val settingsOutcome = router.routeLaunchRequest(
                LiteAppLaunchRequest(
                    liteAppKey = "news-app",
                    url = null,
                    destination = BrowserDestination.LITE_APP_SETTINGS,
                    forceIncognito = false,
                ),
            )
            assertEquals(
                RouteOutcome.ReusedTask(
                    targetClass = BrowserActivityBlue::class.java,
                    liteAppKey = "news-app",
                    url = "https://www.example.co.uk/",
                ),
                settingsOutcome,
            )
            assertEquals(1, blueTaskMoved)
            assertEquals(
                PendingUrlAction(
                    liteAppKey = "news-app",
                    url = "https://www.example.co.uk/",
                    navigateToSettings = true,
                ),
                liteAppRepository.consumePendingUrl("news-app"),
            )
        }

    @Test
    fun routeExternalIntent_keyOnlyIntent_fallsBackToStartUrlAndRejectsStaleKey() =
        runTest(testDispatcher) {
            liteAppRepository.upsertLiteApp(
                LiteApp(
                    key = "news-app",
                    name = "News App",
                    startUrl = "https://www.example.co.uk/",
                    sandbox = Sandbox.BLUE.suffix,
                ),
            )

            val router = createRouter()

            val keyOnlyOutcome = router.routeExternalIntent(
                WebIntentParser.parseRaw(
                    intentDataString = null,
                    pageExtra = null,
                    urlExtra = null,
                    explicitKeyExtra = "news-app",
                    destinationExtra = null,
                    hasAppBrowserCategory = false,
                    feedSourceUrlExtra = null,
                    entryIdsExtra = null,
                    hasNotificationId = false,
                    notificationIdExtra = 0,
                ),
            )
            assertEquals(
                RouteOutcome.LaunchedNewDocument(
                    targetClass = BrowserActivityBlue::class.java,
                    liteAppKey = "news-app",
                    url = "https://www.example.co.uk/",
                    destination = BrowserDestination.WEB,
                ),
                keyOnlyOutcome,
            )

            val staleKeyOutcome = router.routeExternalIntent(
                WebIntentParser.parseRaw(
                    intentDataString = null,
                    pageExtra = null,
                    urlExtra = null,
                    explicitKeyExtra = "deleted-app",
                    destinationExtra = null,
                    hasAppBrowserCategory = false,
                    feedSourceUrlExtra = null,
                    entryIdsExtra = null,
                    hasNotificationId = false,
                    notificationIdExtra = 0,
                ),
            )
            assertEquals(RouteOutcome.Rejected, staleKeyOutcome)

            val emptyOutcome = router.routeExternalIntent(
                WebIntentParser.parseRaw(
                    intentDataString = null,
                    pageExtra = null,
                    urlExtra = null,
                    explicitKeyExtra = null,
                    destinationExtra = null,
                    hasAppBrowserCategory = false,
                    feedSourceUrlExtra = null,
                    entryIdsExtra = null,
                    hasNotificationId = false,
                    notificationIdExtra = 0,
                ),
            )
            assertEquals(RouteOutcome.Rejected, emptyOutcome)

            val adminOutcome = router.routeExternalIntent(
                WebIntentParser.parseRaw(
                    intentDataString = null,
                    pageExtra = null,
                    urlExtra = null,
                    explicitKeyExtra = null,
                    destinationExtra = null,
                    hasAppBrowserCategory = true,
                    feedSourceUrlExtra = null,
                    entryIdsExtra = null,
                    hasNotificationId = false,
                    notificationIdExtra = 0,
                ),
            )
            assertEquals(RouteOutcome.OpenedAdmin, adminOutcome)
            assertEquals(1, fakeLauncher.adminHomeLaunches)
            assertEquals(1, fakeLauncher.browserLaunches.size)
        }

    @Test
    fun routeExternalIntent_notificationAck_marksEntriesAcknowledgedAndIsolatesFailure() =
        runTest(testDispatcher) {
            val feedUrl = "https://feed.example/rss.xml"
            val inserted = feedRepository.insertEntries(
                feedSourceUrl = feedUrl,
                entries = listOf(
                    FeedEntry(title = "Entry 1", url = "https://feed.example/1"),
                    FeedEntry(title = "Entry 2", url = "https://feed.example/2"),
                ),
            )

            val router = createRouter()
            val ackIntent = WebIntentParser.parseRaw(
                intentDataString = "https://feed.example/1",
                pageExtra = null,
                urlExtra = null,
                explicitKeyExtra = null,
                destinationExtra = null,
                hasAppBrowserCategory = false,
                feedSourceUrlExtra = feedUrl,
                entryIdsExtra = longArrayOf(inserted[0].id),
                hasNotificationId = true,
                notificationIdExtra = 11,
            )

            val successOutcome = router.routeExternalIntent(ackIntent)
            assertTrue(successOutcome is RouteOutcome.LaunchedNewDocument)

            val afterAck = feedRepository.getEntriesForFeed(feedUrl)
            assertNotNull(afterAck[0].acknowledgedAtMs)
            assertEquals(currentClockMs, afterAck[0].acknowledgedAtMs)
            assertNull(afterAck[1].acknowledgedAtMs)

            // Non-cancellation DB failure must be isolated and routing must proceed.
            interceptedLiteBoxDriver.onAckExecute = {
                throw IllegalStateException("Simulated transient SQLITE_BUSY on ack")
            }
            val isolatedOutcome = router.routeExternalIntent(ackIntent)
            assertTrue(isolatedOutcome is RouteOutcome.LaunchedNewDocument)
            assertEquals(2, fakeLauncher.browserLaunches.size)

            // CancellationException must propagate cleanly without being swallowed.
            interceptedLiteBoxDriver.onAckExecute = {
                throw CancellationException("Simulated coroutine cancellation")
            }
            var caughtCancellation = false
            try {
                router.routeExternalIntent(ackIntent)
            } catch (_: CancellationException) {
                caughtCancellation = true
            }
            assertTrue("Expected CancellationException to rethrow", caughtCancellation)
        }

    private fun createRouter(): MultiWindowRouter =
        MultiWindowRouter(
            liteAppRepository = liteAppRepository,
            feedRepository = feedRepository,
            prefsRepository = prefsRepository,
            appTaskGateway = AppTaskGateway { fakeTasks.toList() },
            activityLauncher = fakeLauncher,
            effectiveTldPlusOneFn = blockerEngine::effectiveTldPlusOne,
            cleanUrlFn = ::cleanUrl,
            ioDispatcher = testDispatcher,
            clock = { currentClockMs },
        )

    private data class LaunchCall(
        val targetClass: Class<out BrowserActivity>,
        val url: String?,
        val liteAppKey: String?,
        val destination: BrowserDestination,
    )

    private class FakeActivityLauncher : ActivityLauncher {
        val browserLaunches = mutableListOf<LaunchCall>()
        var adminHomeLaunches = 0

        override fun startBrowserActivity(
            targetClass: Class<out BrowserActivity>,
            url: String?,
            liteAppKey: String?,
            destination: BrowserDestination,
        ) {
            browserLaunches += LaunchCall(targetClass, url, liteAppKey, destination)
        }

        override fun startAdminHome() {
            adminHomeLaunches++
        }
    }

    private class InterceptingSqlDriver(
        private val delegate: SqlDriver,
    ) : SqlDriver {
        @Volatile
        var onAckExecute: (() -> Unit)? = null

        override fun <R> executeQuery(
            identifier: Int?,
            sql: String,
            mapper: (SqlCursor) -> QueryResult<R>,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<R> = delegate.executeQuery(identifier, sql, mapper, parameters, binders)

        override fun execute(
            identifier: Int?,
            sql: String,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<Long> {
            if (sql.contains("acknowledgedAtMs")) {
                onAckExecute?.invoke()
            }
            return delegate.execute(identifier, sql, parameters, binders)
        }

        override fun newTransaction(): QueryResult<Transacter.Transaction> = delegate.newTransaction()

        override fun currentTransaction(): Transacter.Transaction? = delegate.currentTransaction()

        override fun addListener(vararg queryKeys: String, listener: Query.Listener) =
            delegate.addListener(*queryKeys, listener = listener)

        override fun removeListener(vararg queryKeys: String, listener: Query.Listener) =
            delegate.removeListener(*queryKeys, listener = listener)

        override fun notifyListeners(vararg queryKeys: String) = delegate.notifyListeners(*queryKeys)

        override fun close() = delegate.close()
    }
}
