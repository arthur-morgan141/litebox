package com.litebox.admin

import com.litebox.core.model.Sandbox
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class WebDataCleanerPolicyTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun resolveColoredSandboxCacheTargets_returns20CanonicalDirsInsideCacheDir() {
        val root = tempFolder.newFolder("cache-root")
        val cacheDir = File(root, "cache").apply { mkdirs() }
        val outsideDir = File(root, "outside").apply { mkdirs() }

        val targets = AndroidWebDataCleanerGateway.resolveColoredSandboxCacheTargets(cacheDir)
        assertEquals(20, targets.size)

        val canonicalCacheDir = cacheDir.canonicalFile
        val canonicalSandboxesDir = File(canonicalCacheDir, "sandboxes").canonicalFile
        val expectedSuffixes = Sandbox.entries.filter { it.colorName != null }.map { it.suffix }.toSet()
        assertEquals(20, expectedSuffixes.size)

        assertEquals(expectedSuffixes, targets.map { it.name }.toSet())
        for (target in targets) {
            assertEquals(canonicalSandboxesDir, target.parentFile)
            assertTrue(AndroidWebDataCleanerGateway.isStrictlyInside(target, cacheDir))
            assertFalse(target.name.isEmpty())
            assertFalse(target.name == Sandbox.INCOGNITO.suffix)
        }

        // Reject traversal & equal path
        assertFalse(AndroidWebDataCleanerGateway.isStrictlyInside(cacheDir, cacheDir))
        assertFalse(AndroidWebDataCleanerGateway.isStrictlyInside(File(cacheDir, "../outside"), cacheDir))

        // Reject symlink escape pointing outside cacheDir
        val sandboxesDir = File(cacheDir, "sandboxes").apply { mkdirs() }
        val symlinkEscape = File(sandboxesDir, Sandbox.BLUE.suffix)
        Files.createSymbolicLink(symlinkEscape.toPath(), outsideDir.toPath())

        assertFalse(AndroidWebDataCleanerGateway.isStrictlyInside(symlinkEscape, cacheDir))
        val targetsWithSymlink = AndroidWebDataCleanerGateway.resolveColoredSandboxCacheTargets(cacheDir)
        assertFalse(targetsWithSymlink.any { it == symlinkEscape.canonicalFile || it.name == Sandbox.BLUE.suffix })
        assertEquals(19, targetsWithSymlink.size)
    }

    @Test
    fun resolveColoredSandboxWebViewTargets_returns20CanonicalAppWebViewDirsAndNeverMain() {
        val root = tempFolder.newFolder("data-root")
        val dataDir = File(root, "data").apply { mkdirs() }
        val mainWebViewDir = File(dataDir, "app_webview").apply { mkdirs() }
        val outsideDir = File(root, "outside").apply { mkdirs() }

        val targets = AndroidWebDataCleanerGateway.resolveColoredSandboxWebViewTargets(dataDir)
        assertEquals(20, targets.size)

        val canonicalDataDir = dataDir.canonicalFile
        val expectedNames = Sandbox.entries
            .filter { it.colorName != null }
            .map { "app_webview_${it.suffix}" }
            .toSet()

        assertEquals(expectedNames, targets.map { it.name }.toSet())
        for (target in targets) {
            assertEquals(canonicalDataDir, target.parentFile)
            assertTrue(AndroidWebDataCleanerGateway.isStrictlyInside(target, dataDir))
            assertFalse(target == mainWebViewDir.canonicalFile)
            assertFalse(target.name == "app_webview")
            assertFalse(target.name == "app_webview_incognito")
        }

        // Reject symlink inside dataDir pointing to :main's app_webview or outsideDir
        val symlinkToMain = File(dataDir, "app_webview_${Sandbox.RED.suffix}")
        Files.createSymbolicLink(symlinkToMain.toPath(), mainWebViewDir.toPath())
        val symlinkToOutside = File(dataDir, "app_webview_${Sandbox.GREEN.suffix}")
        Files.createSymbolicLink(symlinkToOutside.toPath(), outsideDir.toPath())

        val filteredTargets = AndroidWebDataCleanerGateway.resolveColoredSandboxWebViewTargets(dataDir)
        assertEquals(18, filteredTargets.size)
        assertFalse(filteredTargets.any { it.name == "app_webview" })
        assertFalse(filteredTargets.any { it.name == "app_webview_${Sandbox.RED.suffix}" })
        assertFalse(filteredTargets.any { it.name == "app_webview_${Sandbox.GREEN.suffix}" })
    }

    @Test
    fun deleteCacheAndComputeSize_clearsMainAndColoredSandboxCachesWithoutTouchingDatabases() {
        val dataDir = tempFolder.newFolder("app-data")
        val cacheDir = File(dataDir, "cache").apply { mkdirs() }

        val oauthFile = File(File(cacheDir, "oauth_hosts_cache").apply { mkdirs() }, "hosts.json").apply {
            writeBytes(ByteArray(120))
        }
        val coilFile = File(File(cacheDir, "coil_cache").apply { mkdirs() }, "img.bin").apply {
            writeBytes(ByteArray(300))
        }
        val httpFile = File(File(cacheDir, "http_cache").apply { mkdirs() }, "resp.0").apply {
            writeBytes(ByteArray(80))
        }
        val blueCacheFile = File(File(cacheDir, "sandboxes/${Sandbox.BLUE.suffix}").apply { mkdirs() }, "file.bin").apply {
            writeBytes(ByteArray(500))
        }

        val mainWebViewFile = File(File(dataDir, "app_webview").apply { mkdirs() }, "Cookies").apply {
            writeBytes(ByteArray(64))
        }
        val blueWebViewFile = File(File(dataDir, "app_webview_${Sandbox.BLUE.suffix}").apply { mkdirs() }, "Cookies").apply {
            writeBytes(ByteArray(128))
        }
        val dbFile = File(File(dataDir, "databases").apply { mkdirs() }, "litebox.db").apply {
            writeBytes(ByteArray(1024))
        }

        assertEquals(1000L, AndroidWebDataCleanerGateway.computeDirectoryBytes(cacheDir))

        AndroidWebDataCleanerGateway.clearGlobalCacheDirectories(cacheDir)

        assertFalse(oauthFile.exists())
        assertFalse(coilFile.exists())
        assertFalse(httpFile.exists())
        assertFalse(blueCacheFile.exists())
        assertEquals(0L, AndroidWebDataCleanerGateway.computeDirectoryBytes(cacheDir))
        assertTrue(mainWebViewFile.exists())
        assertTrue(blueWebViewFile.exists())
        assertTrue(dbFile.exists())

        AndroidWebDataCleanerGateway.clearColoredSandboxWebViewDirs(dataDir)

        assertFalse(blueWebViewFile.exists())
        assertFalse(File(dataDir, "app_webview_${Sandbox.BLUE.suffix}").exists())
        assertTrue(mainWebViewFile.exists())
        assertTrue(dbFile.exists())
    }

    @Test
    fun sandboxRuntimeHelpers_clearColoredAndMainCachesWithoutDeletingMainAppWebViewOrDatabases() {
        val dataDir = tempFolder.newFolder("sandbox-runtime-data")
        val cacheDir = File(dataDir, "cache").apply { mkdirs() }

        val mainWebViewCookies = File(File(dataDir, "app_webview").apply { mkdirs() }, "Cookies").apply {
            writeBytes(ByteArray(111))
        }
        val mainOauthFile = File(File(cacheDir, "oauth_hosts_cache").apply { mkdirs() }, "oauth.json").apply {
            writeBytes(ByteArray(22))
        }
        val blueWebViewCookies = File(File(dataDir, "app_webview_${Sandbox.BLUE.suffix}").apply { mkdirs() }, "Cookies").apply {
            writeBytes(ByteArray(333))
        }
        val blueCacheFile = File(File(cacheDir, "sandboxes/${Sandbox.BLUE.suffix}").apply { mkdirs() }, "cache.bin").apply {
            writeBytes(ByteArray(44))
        }
        val redCacheFile = File(File(cacheDir, "sandboxes/${Sandbox.RED.suffix}").apply { mkdirs() }, "cache.bin").apply {
            writeBytes(ByteArray(55))
        }
        val dbFile = File(File(dataDir, "databases").apply { mkdirs() }, "litebox.db").apply {
            writeBytes(ByteArray(999))
        }

        assertEquals(0L, AndroidSandboxRuntimeGateway.computeSandboxStorageBytes(dataDir, cacheDir, Sandbox.INCOGNITO))
        assertEquals(133L, AndroidSandboxRuntimeGateway.computeSandboxStorageBytes(dataDir, cacheDir, Sandbox.DEFAULT))
        assertEquals(377L, AndroidSandboxRuntimeGateway.computeSandboxStorageBytes(dataDir, cacheDir, Sandbox.BLUE))
        assertEquals(55L, AndroidSandboxRuntimeGateway.computeSandboxStorageBytes(dataDir, cacheDir, Sandbox.RED))

        // Clearing colored sandbox BLUE deletes only BLUE's WebView & cache dirs
        AndroidSandboxRuntimeGateway.clearIsolatedSandboxFiles(dataDir, cacheDir, Sandbox.BLUE)
        assertFalse(blueWebViewCookies.exists())
        assertFalse(blueCacheFile.exists())
        assertTrue(redCacheFile.exists())
        assertTrue(mainWebViewCookies.exists())
        assertTrue(mainOauthFile.exists())
        assertTrue(dbFile.exists())

        // Clearing DEFAULT clears :main caches while leaving app_webview, sandboxes/, and databases/ intact
        AndroidSandboxRuntimeGateway.clearDefaultMainCaches(cacheDir)
        assertFalse(mainOauthFile.exists())
        assertTrue(redCacheFile.exists())
        assertTrue(mainWebViewCookies.exists())
        assertTrue(dbFile.exists())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun clearSandboxStorage_incognito_isolatesCleanupFromMainWebViewAndRejectsSymlinkEscapes() = runTest {
        val root = tempFolder.newFolder("incognito-isolation")
        val dataDir = File(root, "data").apply { mkdirs() }
        val cacheDir = File(root, "cache").apply { mkdirs() }
        val outsideDir = File(root, "outside").apply { mkdirs() }
        val outsideSecret = File(outsideDir, "secret.txt").apply { writeText("keep") }

        val mainWebViewCookies = File(File(dataDir, "app_webview").apply { mkdirs() }, "Cookies").apply {
            writeText("main-cookies")
        }
        val mainOauthFile = File(File(cacheDir, "oauth_hosts_cache").apply { mkdirs() }, "oauth.json").apply {
            writeText("{}")
        }
        val dbFile = File(File(dataDir, "databases").apply { mkdirs() }, "litebox.db").apply {
            writeText("sqlite")
        }

        val incognitoWebViewDir = File(dataDir, "app_webview_incognito").apply { mkdirs() }
        val incognitoCookies = File(incognitoWebViewDir, "Cookies").apply { writeText("incognito") }
        val incognitoCacheDir = File(cacheDir, "sandboxes/incognito").apply { mkdirs() }
        val incognitoCacheFile = File(incognitoCacheDir, "blob.tmp").apply { writeText("temp") }

        // Target resolution maps Sandbox.INCOGNITO to canonical app_webview_incognito and sandboxes/incognito
        assertEquals(
            incognitoWebViewDir.canonicalFile,
            AndroidWebDataCleanerGateway.resolveIsolatedSandboxWebViewTarget(dataDir, Sandbox.INCOGNITO),
        )
        assertEquals(
            incognitoCacheDir.canonicalFile,
            AndroidWebDataCleanerGateway.resolveIsolatedSandboxCacheTarget(cacheDir, Sandbox.INCOGNITO),
        )
        assertNull(AndroidWebDataCleanerGateway.resolveIsolatedSandboxWebViewTarget(dataDir, Sandbox.DEFAULT))
        assertNull(AndroidWebDataCleanerGateway.resolveIsolatedSandboxCacheTarget(cacheDir, Sandbox.DEFAULT))

        val closedSandboxes = mutableListOf<Sandbox>()
        var killBgCount = 0
        var defaultWebKitClearedCount = 0
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val gateway = AndroidSandboxRuntimeGateway(
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            dataDirProvider = { dataDir },
            cacheDirProvider = { cacheDir },
            snapshotTasksFn = { emptyMap() },
            closeAllTasksFn = { 0 },
            closeSandboxTasksFn = { sandbox ->
                closedSandboxes.add(sandbox)
                1
            },
            killBackgroundProcessesFn = { killBgCount++ },
            clearDefaultWebKitStateFn = { defaultWebKitClearedCount++ },
        )

        val result = gateway.clearSandboxStorage(Sandbox.INCOGNITO)
        assertTrue(result.isSuccess)
        assertEquals(listOf(Sandbox.INCOGNITO), closedSandboxes)
        assertEquals(1, killBgCount)
        assertEquals(0, defaultWebKitClearedCount)

        assertFalse(incognitoCookies.exists())
        assertFalse(incognitoWebViewDir.exists())
        assertFalse(incognitoCacheFile.exists())
        assertFalse(incognitoCacheDir.exists())
        assertTrue(mainWebViewCookies.exists())
        assertTrue(mainOauthFile.exists())
        assertTrue(dbFile.exists())

        // Symlink escape at app_webview_incognito -> app_webview or sandboxes/incognito -> outsideDir must be rejected
        Files.createSymbolicLink(incognitoWebViewDir.toPath(), File(dataDir, "app_webview").toPath())
        Files.createSymbolicLink(incognitoCacheDir.toPath(), outsideDir.toPath())

        assertNull(AndroidWebDataCleanerGateway.resolveIsolatedSandboxWebViewTarget(dataDir, Sandbox.INCOGNITO))
        assertNull(AndroidWebDataCleanerGateway.resolveIsolatedSandboxCacheTarget(cacheDir, Sandbox.INCOGNITO))

        val symlinkResult = gateway.clearSandboxStorage(Sandbox.INCOGNITO)
        assertTrue(symlinkResult.isSuccess)
        assertEquals(0, defaultWebKitClearedCount)
        assertTrue(mainWebViewCookies.exists())
        assertTrue(outsideSecret.exists())
        assertTrue(dbFile.exists())

        // Colored sandbox cleanup also avoids :main WebKit singletons; only Sandbox.DEFAULT clears them
        val redSandboxCacheFile = File(File(cacheDir, "sandboxes/${Sandbox.RED.suffix}").apply { mkdirs() }, "x.bin").apply {
            writeText("red")
        }
        assertTrue(gateway.clearSandboxStorage(Sandbox.RED).isSuccess)
        assertEquals(0, defaultWebKitClearedCount)
        assertFalse(redSandboxCacheFile.exists())
        assertTrue(mainWebViewCookies.exists())

        assertTrue(gateway.clearSandboxStorage(Sandbox.DEFAULT).isSuccess)
        assertEquals(1, defaultWebKitClearedCount)
        assertFalse(mainOauthFile.exists())
        assertTrue(mainWebViewCookies.exists())
        assertTrue(dbFile.exists())
    }

    @Test
    fun computeTotalCacheBytes_includesDistinctCodeCacheWithoutDoubleCountingNestedOrSymlinks() {
        val root = tempFolder.newFolder("code-cache-root")
        val cacheDir = File(root, "cache").apply { mkdirs() }
        val distinctCodeCacheDir = File(root, "code_cache").apply { mkdirs() }
        val nestedCodeCacheDir = File(cacheDir, "code_cache").apply { mkdirs() }
        val outsideDir = File(root, "outside").apply { mkdirs() }

        File(cacheDir, "http.bin").writeBytes(ByteArray(1_000))
        File(nestedCodeCacheDir, "shader.bin").writeBytes(ByteArray(200))
        File(distinctCodeCacheDir, "jit.bin").writeBytes(ByteArray(250))
        File(outsideDir, "secret.bin").writeBytes(ByteArray(500))

        // Distinct non-symlink codeCacheDir is summed alongside cacheDir (1000 + 200 + 250 = 1450)
        assertEquals(
            1_450L,
            AndroidWebDataCleanerGateway.computeTotalCacheBytes(cacheDir, distinctCodeCacheDir),
        )

        // Same directory or nested directory inside cacheDir is never double-counted (1200)
        assertEquals(
            1_200L,
            AndroidWebDataCleanerGateway.computeTotalCacheBytes(cacheDir, cacheDir),
        )
        assertEquals(
            1_200L,
            AndroidWebDataCleanerGateway.computeTotalCacheBytes(cacheDir, nestedCodeCacheDir),
        )

        // Symlink codeCacheDir pointing outside is skipped (1200)
        val symlinkCodeCacheDir = File(root, "symlink_code_cache")
        Files.createSymbolicLink(symlinkCodeCacheDir.toPath(), outsideDir.toPath())
        assertEquals(
            1_200L,
            AndroidWebDataCleanerGateway.computeTotalCacheBytes(cacheDir, symlinkCodeCacheDir),
        )

        // Null or missing codeCacheDir falls back to cacheDir bytes (1200)
        assertEquals(
            1_200L,
            AndroidWebDataCleanerGateway.computeTotalCacheBytes(cacheDir, null),
        )
        assertEquals(
            1_200L,
            AndroidWebDataCleanerGateway.computeTotalCacheBytes(cacheDir, File(root, "missing_code_cache")),
        )
    }
}
