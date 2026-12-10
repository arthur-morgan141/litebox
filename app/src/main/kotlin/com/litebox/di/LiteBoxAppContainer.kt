package com.litebox.di

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.webkit.WebViewCompat
import app.cash.sqldelight.db.SqlDriver
import coil3.ImageLoader
import com.litebox.BuildConfig
import com.litebox.core.database.BlockListRepository
import com.litebox.core.database.DatabaseFactory
import com.litebox.core.database.FeedRepository
import com.litebox.core.database.LiteAppRepository
import com.litebox.core.database.UserAgentPresetRepository
import com.litebox.core.database.blocker.ContentBlockerDatabase
import com.litebox.core.database.litebox.LiteBoxDatabase
import com.litebox.core.database.prefs.PrefsDatabase
import com.litebox.core.model.BundledUserAgentItem
import com.litebox.core.model.BundledUserAgentsConfig
import com.litebox.core.model.ContentBlockerConfig
import com.litebox.core.model.Sandbox
import com.litebox.core.network.HttpFetcher
import com.litebox.core.network.NetworkClientProvider
import com.litebox.core.network.OAuthHostsMatcher
import com.litebox.core.network.OkHttpFetcher
import com.litebox.core.prefs.AppPreferences
import com.litebox.core.prefs.LegacyPrefsFallback
import com.litebox.core.prefs.PrefsRepository
import com.litebox.core.prefs.SharedPreferencesLegacyFallback
import com.litebox.core.prefs.SslOverrideStore
import com.litebox.core.rustbridge.ProcessGuard
import com.litebox.core.rustbridge.RustCoreBridge
import com.litebox.core.ui.icons.LiteBoxImageLoaderFactory
import com.litebox.core.webview.userscripts.UserScriptDiskStore
import com.litebox.feature.shortcuts.AppShortcutsHelper
import com.litebox.feature.shortcuts.ShortcutIconGenerator
import com.litebox.routing.AndroidActivityLauncher
import com.litebox.routing.MultiWindowRouter
import com.litebox.workers.AndroidFeedNotificationPresenter
import com.litebox.workers.AppUpgradeCoordinator
import com.litebox.workers.AssetDownloadCoordinator
import com.litebox.workers.BlockerEngineBridge
import com.litebox.workers.ChecksumVerifier
import com.litebox.workers.ContentBlockerSyncCoordinator
import com.litebox.workers.FeedParserBridge
import com.litebox.workers.FeedSyncCoordinator
import com.litebox.workers.UserAgentSyncCoordinator
import com.litebox.workers.WorkScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import uniffi.litebox_core.FeedArticleItem
import uniffi.litebox_core.ParsedHostsResult

/**
 * Process-scoped manual dependency container for non-`:phoenix` LiteBox processes.
 *
 * All heavy handles (`SqlDriver`, `OkHttpClient`, matchers, coordinators, `WorkScheduler`) remain
 * `lazy(LazyThreadSafetyMode.SYNCHRONIZED)` so sandboxed WebView processes open only what they touch.
 */
class LiteBoxAppContainer(context: Context) {
    internal val appContext: Context = context.applicationContext ?: context

    /** Process-scoped [Sandbox] resolved from the OS process suffix, defaulting safely on JVM tests. */
    val processSandbox: Sandbox = resolveProcessSandbox(appContext.packageName)

    internal val containerScope: CoroutineScope by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    init {
        ProcessGuard.requireNonPhoenix("LiteBoxAppContainer")
    }

    val liteBoxDriver: SqlDriver by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ProcessGuard.requireNonPhoenix("litebox.db")
        DatabaseFactory.createLiteBoxDriver(appContext)
    }

    val prefsDriver: SqlDriver by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ProcessGuard.requireNonPhoenix("prefs.db")
        DatabaseFactory.createPrefsDriver(appContext)
    }

    val contentBlockerDriver: SqlDriver by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ProcessGuard.requireNonPhoenix("content-blocker.db")
        DatabaseFactory.createContentBlockerDriver(appContext)
    }

    val liteBoxDatabase: LiteBoxDatabase by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        DatabaseFactory.createLiteBoxDatabase(liteBoxDriver)
    }

    val prefsDatabase: PrefsDatabase by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        DatabaseFactory.createPrefsDatabase(prefsDriver)
    }

    val contentBlockerDatabase: ContentBlockerDatabase by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        DatabaseFactory.createContentBlockerDatabase(contentBlockerDriver)
    }

    val liteAppRepository: LiteAppRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        LiteAppRepository(database = liteBoxDatabase, driver = liteBoxDriver)
    }

    val feedRepository: FeedRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        FeedRepository(database = liteBoxDatabase)
    }

    val blockListRepository: BlockListRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        BlockListRepository(database = contentBlockerDatabase)
    }

    val userAgentPresetRepository: UserAgentPresetRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        UserAgentPresetRepository(database = liteBoxDatabase)
    }

    private val legacyPrefsFallback: LegacyPrefsFallback by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        SharedPreferencesLegacyFallback(AppPreferences.sharedPreferences(appContext))
    }

    val prefsRepository: PrefsRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        PrefsRepository(database = prefsDatabase, legacyFallback = legacyPrefsFallback)
    }

    val sslOverrideStore: SslOverrideStore by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        SslOverrideStore(database = prefsDatabase)
    }

    private val resolvedCacheDirs: ResolvedCacheDirs by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ProcessCachePaths.resolve(appContext.cacheDir, processSandbox)
    }

    val okHttpClient: OkHttpClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        NetworkClientProvider.createClient(cacheDir = resolvedCacheDirs.httpCacheDir)
    }

    val httpFetcher: HttpFetcher by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        OkHttpFetcher(client = okHttpClient)
    }

    val oAuthHostsMatcher: OAuthHostsMatcher by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        OAuthHostsMatcher(
            bundledJsonProvider = { readAssetText(ASSET_OAUTH_HOSTS) },
            cacheDir = resolvedCacheDirs.oAuthCacheDir,
            httpFetcher = httpFetcher,
            customUrlProvider = { prefsRepository.getCustomOAuthHostsUrl() },
            md5Hex32 = RustCoreBridge::urlCacheMd532,
        )
    }

    private val rawBlockerEngineBridge: BlockerEngineBridge by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        object : BlockerEngineBridge {
            override suspend fun parseHostsText(rawHostsText: String): ParsedHostsResult =
                RustCoreBridge.parseHostsText(appContext, rawHostsText)

            override suspend fun replaceBlockedHosts(mergedHostsNewlineSeparated: String) {
                RustCoreBridge.replaceBlockedHosts(appContext, mergedHostsNewlineSeparated)
            }
        }
    }

    val contentBlockerHydrator: ContentBlockerHydrator by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ContentBlockerHydrator(
            blockListRepository = blockListRepository,
            blockerBridge = rawBlockerEngineBridge,
            scope = containerScope,
            ioDispatcher = Dispatchers.IO,
        )
    }

    private val blockerEngineBridge: BlockerEngineBridge by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        object : BlockerEngineBridge {
            override suspend fun parseHostsText(rawHostsText: String): ParsedHostsResult =
                rawBlockerEngineBridge.parseHostsText(rawHostsText)

            override suspend fun replaceBlockedHosts(mergedHostsNewlineSeparated: String) {
                contentBlockerHydrator.markHydratedWithHosts(mergedHostsNewlineSeparated)
            }
        }
    }

    private val checksumVerifier: ChecksumVerifier by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        object : ChecksumVerifier {
            override fun verifySha256(data: ByteArray, expectedHexLowercase: String): Boolean =
                RustCoreBridge.verifySha256(data, expectedHexLowercase)

            override fun verifyMd5(data: ByteArray, expectedHexLowercase: String): Boolean =
                RustCoreBridge.verifyMd5(data, expectedHexLowercase)
        }
    }

    private val feedParserBridge: FeedParserBridge by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        object : FeedParserBridge {
            override suspend fun parseSyndicationFeed(
                feedBytes: ByteArray,
                sourceUrl: String,
                nowMs: Long,
            ): List<FeedArticleItem> =
                RustCoreBridge.parseSyndicationFeed(feedBytes, sourceUrl, nowMs)

            override suspend fun extractMonitorEntries(
                html: String,
                pageUrl: String,
                cssSelector: String?,
                nowMs: Long,
            ): List<FeedArticleItem> =
                RustCoreBridge.extractMonitorEntries(html, pageUrl, cssSelector, nowMs)

            override suspend fun deduplicateEntries(
                candidates: List<FeedArticleItem>,
                existingTitles: List<String>,
            ): List<FeedArticleItem> =
                RustCoreBridge.deduplicateEntries(candidates, existingTitles)
        }
    }

    val notificationPresenter: AndroidFeedNotificationPresenter by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AndroidFeedNotificationPresenter(appContext)
    }

    val contentBlockerSyncCoordinator: ContentBlockerSyncCoordinator by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ContentBlockerSyncCoordinator(
            blockListRepository = blockListRepository,
            prefsRepository = prefsRepository,
            httpFetcher = httpFetcher,
            blockerBridge = blockerEngineBridge,
            bundledConfigProvider = { readAssetText(ASSET_CONTENT_BLOCKERS) },
        )
    }

    val userAgentSyncCoordinator: UserAgentSyncCoordinator by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        UserAgentSyncCoordinator(
            presetRepository = userAgentPresetRepository,
            prefsRepository = prefsRepository,
            httpFetcher = httpFetcher,
            bundledJsonProvider = { readAssetText(ASSET_USER_AGENTS) },
        )
    }

    val assetDownloadCoordinator: AssetDownloadCoordinator by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AssetDownloadCoordinator(
            filesDir = appContext.filesDir,
            httpFetcher = httpFetcher,
            checksumVerifier = checksumVerifier,
            bundledAssetProvider = { assetPath -> readAssetText(assetPath) },
        )
    }

    val userScriptDiskStore: UserScriptDiskStore by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        UserScriptDiskStore(filesDir = appContext.filesDir)
    }

    val feedSyncCoordinator: FeedSyncCoordinator by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        FeedSyncCoordinator(
            feedRepository = feedRepository,
            prefsRepository = prefsRepository,
            httpFetcher = httpFetcher,
            feedParserBridge = feedParserBridge,
            notificationPresenter = notificationPresenter,
            monitorUserAgentProvider = ::resolveMonitorUserAgent,
        )
    }

    val appUpgradeCoordinator: AppUpgradeCoordinator by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AppUpgradeCoordinator(
            prefsRepository = prefsRepository,
            debugLogger = { message ->
                if (BuildConfig.DEBUG) {
                    Log.d(UPGRADE_LOG_TAG, message)
                }
            },
        )
    }

    val workScheduler: WorkScheduler by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        WorkScheduler(
            context = appContext,
            prefsRepository = prefsRepository,
            feedRepository = feedRepository,
            notificationPresenter = notificationPresenter,
        )
    }

    val webViewDependenciesFactory: LiteBoxWebViewDependenciesFactory by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        LiteBoxWebViewDependenciesFactory(this)
    }

    val imageLoader: ImageLoader by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        LiteBoxImageLoaderFactory.create(
            context = appContext,
            okHttpClient = okHttpClient,
            diskCacheDir = resolvedCacheDirs.coilCacheDir,
        )
    }

    val shortcutIconGenerator: ShortcutIconGenerator by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ShortcutIconGenerator(imageLoader = imageLoader)
    }

    val appShortcutsHelper: AppShortcutsHelper by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        AppShortcutsHelper(
            iconGenerator = shortcutIconGenerator,
            launchIntentProvider = { liteApp ->
                MultiWindowRouter.buildShortcutLaunchIntent(appContext, liteApp)
            },
        )
    }

    val multiWindowRouter: MultiWindowRouter by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        MultiWindowRouter(
            context = appContext,
            liteAppRepository = liteAppRepository,
            feedRepository = feedRepository,
            prefsRepository = prefsRepository,
        )
    }

    /** Creates an Activity-scoped [MultiWindowRouter] avoiding unnecessary `FLAG_ACTIVITY_NEW_TASK` flags. */
    fun createActivityRouter(activity: ComponentActivity): MultiWindowRouter =
        MultiWindowRouter(
            context = appContext,
            liteAppRepository = liteAppRepository,
            feedRepository = feedRepository,
            prefsRepository = prefsRepository,
            activityLauncher = AndroidActivityLauncher(activity),
        )

    /** Seeds `BUNDLED` User-Agent presets from offline assets when none exist, preserving `USER` rows. */
    suspend fun seedBundledUserAgentsIfEmpty() {
        seedBundledUserAgentsIfEmpty(
            presetRepository = userAgentPresetRepository,
            rawJsonProvider = { readAssetText(ASSET_USER_AGENTS) },
        )
    }

    /** Seeds `BUNDLED` Content Blocker lists from offline assets when the catalog is empty. */
    suspend fun seedBundledBlockListsIfEmpty() {
        seedBundledBlockListsIfEmpty(
            blockListRepository = blockListRepository,
            rawJsonProvider = { readAssetText(ASSET_CONTENT_BLOCKERS) },
        )
    }

    internal fun resolveChromeMajorVersion(): String = runCatching {
        WebViewCompat.getCurrentWebViewPackage(appContext)
            ?.versionName
            ?.substringBefore('.')
            ?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    }.getOrNull() ?: DEFAULT_CHROME_MAJOR_VERSION

    internal fun resolveMonitorUserAgent(): String =
        RustCoreBridge.resolveUserAgent(chromeMajorVersion = resolveChromeMajorVersion(), settingValue = null).userAgent

    private fun resolveProcessSandbox(packageName: String): Sandbox = runCatching {
        val processName = Application.getProcessName()
        val suffix = processName.removePrefix(packageName).removePrefix(":")
        Sandbox.fromProcessSuffix(suffix)
    }.getOrDefault(Sandbox.DEFAULT)

    private fun readAssetText(assetPath: String): String {
        val cleanPath = assetPath.trim().removePrefix("/")
        require(
            cleanPath.isNotEmpty() &&
                !cleanPath.contains("..") &&
                !cleanPath.contains('\\') &&
                !cleanPath.contains('\u0000'),
        ) {
            "Invalid bundled asset path: $assetPath"
        }
        return appContext.assets.open(cleanPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    internal companion object {
        private const val ASSET_CONTENT_BLOCKERS = "content-blockers.json"
        private const val ASSET_OAUTH_HOSTS = "oauth-hosts.json"
        private const val ASSET_USER_AGENTS = "user-agents.json"
        private const val DEFAULT_CHROME_MAJOR_VERSION = "131"
        private const val UPGRADE_LOG_TAG = "LiteBoxUpgrade"

        private val CRLF_REGEX = Regex("[\\r\\n]+")
        private val CATALOG_JSON = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        /** Seeds `BUNDLED` User-Agent presets when bundled count is `0`, stripping CRLF to spaces. */
        internal suspend fun seedBundledUserAgentsIfEmpty(
            presetRepository: UserAgentPresetRepository,
            rawJsonProvider: () -> String,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ) {
            if (presetRepository.getBundledPresetCount() > 0) return
            val items = withContext(ioDispatcher) {
                val rawJson = try {
                    rawJsonProvider()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    return@withContext emptyList()
                }
                val decoded = try {
                    CATALOG_JSON.decodeFromString(BundledUserAgentsConfig.serializer(), rawJson)
                } catch (_: Exception) {
                    return@withContext emptyList()
                }
                decoded.userAgents.mapNotNull { item ->
                    val sanitizedTitle = item.title.replace(CRLF_REGEX, " ").trim()
                    val sanitizedUserAgent = item.userAgent.replace(CRLF_REGEX, " ").trim()
                    if (sanitizedTitle.isEmpty() || sanitizedUserAgent.isEmpty()) {
                        null
                    } else {
                        BundledUserAgentItem(title = sanitizedTitle, userAgent = sanitizedUserAgent)
                    }
                }
            }
            if (items.isNotEmpty()) {
                presetRepository.syncBundledPresets(items)
            }
        }

        /** Seeds `BUNDLED` Content Blocker lists offline when the local catalog is empty. */
        internal suspend fun seedBundledBlockListsIfEmpty(
            blockListRepository: BlockListRepository,
            rawJsonProvider: () -> String,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ) {
            if (blockListRepository.getAllBlockLists().isNotEmpty()) return
            val items = withContext(ioDispatcher) {
                val rawJson = try {
                    rawJsonProvider()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    return@withContext emptyList()
                }
                val decoded = try {
                    CATALOG_JSON.decodeFromString(ContentBlockerConfig.serializer(), rawJson)
                } catch (_: Exception) {
                    return@withContext emptyList()
                }
                decoded.lists.orEmpty()
            }
            if (items.isNotEmpty()) {
                blockListRepository.syncBundledConfig(items)
            }
        }
    }
}
