package com.litebox.di

import com.litebox.core.model.Sandbox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class ProcessCachePathsTest {
    @Test
    fun resolve_mainSandboxAndIncognito_isolatesDirsAndDisablesIncognitoDiskCache() {
        val baseCacheDir = File("/tmp/litebox-cache")

        val mainDirs = ProcessCachePaths.resolve(baseCacheDir, Sandbox.DEFAULT)
        assertEquals(baseCacheDir, mainDirs.httpCacheDir)
        assertEquals(File(baseCacheDir, "oauth_hosts_cache"), mainDirs.oAuthCacheDir)
        assertEquals(File(baseCacheDir, "coil_cache"), mainDirs.coilCacheDir)

        val blueDirs = ProcessCachePaths.resolve(baseCacheDir, Sandbox.BLUE)
        assertEquals(File(baseCacheDir, "sandboxes/sandbox.blue"), blueDirs.httpCacheDir)
        assertEquals(File(baseCacheDir, "sandboxes/sandbox.blue/oauth_hosts_cache"), blueDirs.oAuthCacheDir)
        assertEquals(File(baseCacheDir, "sandboxes/sandbox.blue/coil_cache"), blueDirs.coilCacheDir)

        val redDirs = ProcessCachePaths.resolve(baseCacheDir, Sandbox.RED)
        assertNotEquals(blueDirs.httpCacheDir, redDirs.httpCacheDir)
        assertNotEquals(blueDirs.oAuthCacheDir, redDirs.oAuthCacheDir)
        assertNotEquals(blueDirs.coilCacheDir, redDirs.coilCacheDir)

        val incognitoDirs = ProcessCachePaths.resolve(baseCacheDir, Sandbox.INCOGNITO)
        assertNull(incognitoDirs.httpCacheDir)
        assertNull(incognitoDirs.oAuthCacheDir)
        assertNull(incognitoDirs.coilCacheDir)
    }
}
