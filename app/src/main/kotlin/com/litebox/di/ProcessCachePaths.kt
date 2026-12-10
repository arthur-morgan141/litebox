package com.litebox.di

import com.litebox.core.model.Sandbox
import java.io.File

/** Resolved per-process OkHttp, OAuth, and Coil 3 disk cache directories (`null` disables disk caching in `:incognito`). */
data class ResolvedCacheDirs(
    val httpCacheDir: File?,
    val oAuthCacheDir: File?,
    val coilCacheDir: File?,
)

/** Isolates disk cache directories across `:main`, `:sandbox.<color>`, and `:incognito` processes. */
object ProcessCachePaths {
    private const val OAUTH_CACHE_DIR_NAME = "oauth_hosts_cache"
    private const val COIL_CACHE_DIR_NAME = "coil_cache"
    private const val SANDBOXES_DIR_NAME = "sandboxes"

    /** Resolves isolated HTTP, OAuth, and Coil 3 disk cache directories for [sandbox] under [baseCacheDir]. */
    fun resolve(baseCacheDir: File, sandbox: Sandbox): ResolvedCacheDirs = when (sandbox) {
        Sandbox.DEFAULT -> ResolvedCacheDirs(
            httpCacheDir = baseCacheDir,
            oAuthCacheDir = File(baseCacheDir, OAUTH_CACHE_DIR_NAME),
            coilCacheDir = File(baseCacheDir, COIL_CACHE_DIR_NAME),
        )

        Sandbox.INCOGNITO -> ResolvedCacheDirs(
            httpCacheDir = null,
            oAuthCacheDir = null,
            coilCacheDir = null,
        )

        else -> {
            val sandboxDir = File(File(baseCacheDir, SANDBOXES_DIR_NAME), sandbox.suffix)
            ResolvedCacheDirs(
                httpCacheDir = sandboxDir,
                oAuthCacheDir = File(sandboxDir, OAUTH_CACHE_DIR_NAME),
                coilCacheDir = File(sandboxDir, COIL_CACHE_DIR_NAME),
            )
        }
    }
}
