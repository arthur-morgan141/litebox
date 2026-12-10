package com.litebox.di

import android.content.Intent
import android.net.Uri
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.litebox.core.database.BlockListRepository
import com.litebox.core.database.DatabaseFactory
import com.litebox.core.database.blocker.ContentBlockerDatabase
import com.litebox.core.database.prefs.PrefsDatabase
import com.litebox.core.model.Sandbox
import com.litebox.core.network.HttpFetchResult
import com.litebox.core.network.HttpFetcher
import com.litebox.core.network.OAuthHostsMatcher
import com.litebox.core.prefs.PrefsRepository
import com.litebox.core.prefs.SslOverrideStore
import com.litebox.core.webview.ExternalIntentLauncher
import com.litebox.core.webview.InMemorySslOverrideRepository
import com.litebox.core.webview.WebNotificationHelper
import com.litebox.workers.BlockerEngineBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import uniffi.litebox_core.ContentBlockerEngine
import uniffi.litebox_core.ParsedHostsResult
import uniffi.litebox_core.cleanUrl
import uniffi.litebox_core.urlCacheMd532
import java.io.File

class LiteBoxWebViewDependenciesFactoryTest {
    private lateinit var prefsDriver: JdbcSqliteDriver
    private lateinit var blockerDriver: JdbcSqliteDriver
    private lateinit var prefsRepository: PrefsRepository
    private lateinit var sslOverrideStore: SslOverrideStore
    private lateinit var blockListRepository: BlockListRepository
    private lateinit var oAuthHostsMatcher: OAuthHostsMatcher
    private lateinit var engine: ContentBlockerEngine
    private lateinit var hydrator: ContentBlockerHydrator
    private lateinit var factoryScope: CoroutineScope

    @Before
    fun setUp() {
        prefsDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        PrefsDatabase.Schema.create(prefsDriver)
        prefsDriver.execute(null, "PRAGMA foreign_keys = ON", 0)
        val prefsDb = DatabaseFactory.createPrefsDatabase(prefsDriver)
        prefsRepository = PrefsRepository(prefsDb, ioDispatcher = Dispatchers.IO)
        sslOverrideStore = SslOverrideStore(prefsDb, ioDispatcher = Dispatchers.IO)

        blockerDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        ContentBlockerDatabase.Schema.create(blockerDriver)
        blockerDriver.execute(null, "PRAGMA foreign_keys = ON", 0)
        val blockerDb = DatabaseFactory.createContentBlockerDatabase(blockerDriver)
        blockListRepository = BlockListRepository(blockerDb, Dispatchers.IO)

        val pslBytes = File(requireNotNull(System.getProperty("litebox.pslAssetPath"))).readBytes()
        engine = ContentBlockerEngine(pslBytes)
        factoryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        hydrator = ContentBlockerHydrator(
            blockListRepository = blockListRepository,
            blockerBridge = object : BlockerEngineBridge {
                override suspend fun parseHostsText(rawHostsText: String): ParsedHostsResult =
                    engine.parseHostsText(rawHostsText)

                override suspend fun replaceBlockedHosts(mergedHostsNewlineSeparated: String) {
                    engine.replaceHosts(mergedHostsNewlineSeparated)
                }
            },
            scope = factoryScope,
            ioDispatcher = Dispatchers.IO,
        )

        val stubFetcher = object : HttpFetcher {
            override suspend fun fetchBytes(
                url: String,
                forceNetwork: Boolean,
                userAgent: String?,
                maxBytes: Long,
            ): Result<HttpFetchResult> = Result.failure(UnsupportedOperationException("offline test"))

            override suspend fun downloadToFile(
                url: String,
                targetFile: File,
                maxBytes: Long,
            ): Result<Int> = Result.failure(UnsupportedOperationException("offline test"))
        }

        oAuthHostsMatcher = OAuthHostsMatcher(
            bundledJsonProvider = { """{"hosts":["accounts.google.com"]}""" },
            cacheDir = null,
            httpFetcher = stubFetcher,
            md5Hex32 = ::urlCacheMd532,
        )
    }

    @After
    fun tearDown() {
        factoryScope.cancel()
        engine.close()
        blockerDriver.close()
        prefsDriver.close()
    }

    @Test
    fun create_incognitoFlagOrIncognitoProcess_usesInMemorySslStoreIsolatedFromPrefsDb() = runBlocking {
        val nowMs = 1_700_000_000_000L
        val spkiNormal = "a".repeat(64)
        val spkiIncognito = "b".repeat(64)
        val spkiProcessIncognito = "c".repeat(64)

        sslOverrideStore.grantOverride("normal-only.example", spkiNormal, ttlSeconds = 3_600L, nowMs = nowMs)

        val normalFactory = createFactory(processSandbox = Sandbox.DEFAULT)
        val normalDeps = normalFactory.create(incognito = false)
        assertTrue(normalDeps.sslOverrides.isAllowed("normal-only.example", spkiNormal, nowMs))
        normalDeps.sslOverrides.clearSessionOverrides()
        assertTrue(sslOverrideStore.isAllowed("normal-only.example", spkiNormal, nowMs))

        val incognitoDeps = normalFactory.create(incognito = true)
        assertTrue(incognitoDeps.sslOverrides is InMemorySslOverrideRepository)
        assertFalse(incognitoDeps.sslOverrides.isAllowed("normal-only.example", spkiNormal, nowMs))
        incognitoDeps.sslOverrides.grantOverride("incognito-only.example", spkiIncognito, ttlSeconds = 3_600L, nowMs = nowMs)
        assertTrue(incognitoDeps.sslOverrides.isAllowed("incognito-only.example", spkiIncognito, nowMs))
        assertFalse(sslOverrideStore.isAllowed("incognito-only.example", spkiIncognito, nowMs))

        val incognitoProcessFactory = createFactory(processSandbox = Sandbox.INCOGNITO)
        val processIncognitoDeps = incognitoProcessFactory.create(incognito = false)
        assertTrue(processIncognitoDeps.sslOverrides is InMemorySslOverrideRepository)
        assertFalse(processIncognitoDeps.sslOverrides.isAllowed("normal-only.example", spkiNormal, nowMs))
        processIncognitoDeps.sslOverrides.grantOverride("process-incognito.example", spkiProcessIncognito, ttlSeconds = 3_600L, nowMs = nowMs)
        assertFalse(sslOverrideStore.isAllowed("process-incognito.example", spkiProcessIncognito, nowMs))
    }

    @Test
    fun refreshTrackingEnabled_updatesTrackingCleanerImmediately() = runBlocking {
        val factory = createFactory(processSandbox = Sandbox.DEFAULT)
        val deps = factory.create(incognito = false)
        assertFalse(deps.trackingCleaner.isEnabled())

        prefsRepository.setTrackingProtectionEnabled(true)
        factory.refreshTrackingEnabled()
        assertTrue(deps.trackingCleaner.isEnabled())

        val cleaned = deps.trackingCleaner.cleanUrl("https://example.com/item?utm_source=test&keep=1")
        assertEquals("https://example.com/item?keep=1", cleaned.cleanedUrl)
        assertEquals(1u, cleaned.removedParamCount)

        prefsRepository.setTrackingProtectionEnabled(false)
        factory.refreshTrackingEnabled()
        assertFalse(deps.trackingCleaner.isEnabled())
    }

    private fun createFactory(processSandbox: Sandbox): LiteBoxWebViewDependenciesFactory =
        LiteBoxWebViewDependenciesFactory(
            processSandbox = processSandbox,
            contentBlockerHydrator = hydrator,
            prefsRepository = prefsRepository,
            sslOverrideStore = sslOverrideStore,
            oAuthHostsMatcher = oAuthHostsMatcher,
            httpFetcher = object : HttpFetcher {
                override suspend fun fetchBytes(
                    url: String,
                    forceNetwork: Boolean,
                    userAgent: String?,
                    maxBytes: Long,
                ): Result<HttpFetchResult> = Result.failure(UnsupportedOperationException("offline test"))

                override suspend fun downloadToFile(
                    url: String,
                    targetFile: File,
                    maxBytes: Long,
                ): Result<Int> = Result.failure(UnsupportedOperationException("offline test"))
            },
            scope = factoryScope,
            notificationHelper = object : WebNotificationHelper {
                override fun notifyBlobSaved(
                    filename: String,
                    mimeType: String,
                    contentUri: Uri,
                    autoOpenIntent: Intent?,
                ) = Unit
            },
            externalIntentLauncher = object : ExternalIntentLauncher {
                override fun launchNonHttpUri(rawUri: String): Boolean = false
                override fun launchExternalHttpUrl(url: String): Boolean = false
            },
            chromeMajorVersionProvider = { "131" },
            isHostBlockedFn = { host, checkEtld ->
                if (host.isNullOrEmpty()) false else engine.isHostBlocked(host, checkEtld)
            },
            isUrlBlockedFn = { url, checkEtld -> engine.isBlocked(url, checkEtld) },
            effectiveTldPlusOneFn = { host -> engine.effectiveTldPlusOne(host) },
            cleanUrlFn = ::cleanUrl,
        )
}
