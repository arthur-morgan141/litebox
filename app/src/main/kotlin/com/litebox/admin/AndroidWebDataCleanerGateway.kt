package com.litebox.admin

import android.app.ActivityManager
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import com.litebox.core.model.Sandbox
import com.litebox.feature.admin.WebDataCleanerGateway
import com.litebox.routing.SandboxActivityMapper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * Android implementation of [WebDataCleanerGateway] enforcing Opsi 1 across all 21 persistent
 * sandboxes with strict canonical path containment so `:main`'s live `app_webview` and SQLite
 * `databases/` are never matched or traversed.
 */
class AndroidWebDataCleanerGateway(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : WebDataCleanerGateway {
    private val appContext: Context = context.applicationContext ?: context

    override suspend fun clearGlobalCache(): Result<Unit> = withContext(ioDispatcher) {
        try {
            clearGlobalCacheDirectories(
                cacheDir = appContext.cacheDir,
                codeCacheDir = appContext.codeCacheDir,
            )
            Result.success(Unit)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    override suspend fun clearGlobalCookiesAndSiteData(): Result<Unit> = try {
        withContext(mainDispatcher) {
            runCatching { WebStorage.getInstance().deleteAllData() }
            runCatching {
                CookieManager.getInstance().apply {
                    removeAllCookies(null)
                    flush()
                }
            }
        }
        withContext(ioDispatcher) {
            val activityManager = appContext.getSystemService(ActivityManager::class.java)
            if (activityManager != null) {
                for (sandbox in Sandbox.entries) {
                    if (sandbox.colorName != null) {
                        SandboxActivityMapper.closeSandboxTasks(activityManager, sandbox)
                    }
                }
                runCatching { activityManager.killBackgroundProcesses(appContext.packageName) }
            }
            clearColoredSandboxWebViewDirs(appContext.dataDir)
        }
        Result.success(Unit)
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }

    override suspend fun computeTotalCacheBytes(): Long = withContext(ioDispatcher) {
        computeTotalCacheBytes(
            cacheDir = appContext.cacheDir,
            codeCacheDir = appContext.codeCacheDir,
        )
    }

    internal companion object {
        internal const val SANDBOXES_DIR_NAME: String = "sandboxes"
        internal const val MAIN_APP_WEBVIEW_DIR_NAME: String = "app_webview"
        internal const val APP_WEBVIEW_PREFIX: String = "app_webview_"

        /**
         * Returns `true` only when [candidate] is not a symlink and its canonical path sits strictly
         * inside [parent]'s canonical directory (preventing traversal and symlink escapes).
         */
        internal fun isStrictlyInside(candidate: File, parent: File): Boolean = try {
            if (Files.isSymbolicLink(candidate.toPath())) {
                false
            } else {
                val canonicalParent = parent.canonicalFile.toPath()
                val canonicalCandidate = candidate.canonicalFile.toPath()
                canonicalCandidate != canonicalParent && canonicalCandidate.startsWith(canonicalParent)
            }
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }

        /** Returns `true` for every non-`:main` sandbox (`:incognito` or `:sandbox.<color>`) with a safe suffix. */
        internal fun isIsolatedSandbox(sandbox: Sandbox): Boolean =
            sandbox != Sandbox.DEFAULT &&
                sandbox.suffix.isNotEmpty() &&
                !sandbox.suffix.startsWith('.') &&
                '/' !in sandbox.suffix &&
                '\\' !in sandbox.suffix &&
                ".." !in sandbox.suffix

        /** Resolves the canonically contained `cache/sandboxes/<suffix>` directory for an isolated [sandbox]. */
        internal fun resolveIsolatedSandboxCacheTarget(cacheDir: File, sandbox: Sandbox): File? {
            if (!isIsolatedSandbox(sandbox)) return null
            val canonicalCacheDir = runCatching { cacheDir.canonicalFile }.getOrNull() ?: return null
            val sandboxesDir = File(canonicalCacheDir, SANDBOXES_DIR_NAME)
            if (Files.isSymbolicLink(sandboxesDir.toPath()) || !isStrictlyInside(sandboxesDir, canonicalCacheDir)) {
                return null
            }
            val canonicalSandboxesDir = runCatching { sandboxesDir.canonicalFile }.getOrNull() ?: return null
            val rawTarget = File(canonicalSandboxesDir, sandbox.suffix)
            if (!isStrictlyInside(rawTarget, canonicalCacheDir)) return null
            val canonicalTarget = runCatching { rawTarget.canonicalFile }.getOrNull() ?: return null
            return if (
                canonicalTarget.parentFile == canonicalSandboxesDir &&
                canonicalTarget.name == sandbox.suffix
            ) {
                canonicalTarget
            } else {
                null
            }
        }

        /** Resolves the canonically contained `cache/sandboxes/<suffix>` directory for a colored [sandbox]. */
        internal fun resolveColoredSandboxCacheTarget(cacheDir: File, sandbox: Sandbox): File? {
            if (sandbox.colorName == null || !sandbox.suffix.startsWith("sandbox.")) return null
            return resolveIsolatedSandboxCacheTarget(cacheDir, sandbox)
        }

        /** Resolves all 20 canonically validated colored `cache/sandboxes/sandbox.<color>/` directories. */
        internal fun resolveColoredSandboxCacheTargets(cacheDir: File): List<File> =
            Sandbox.entries
                .asSequence()
                .filter { it.colorName != null }
                .mapNotNull { resolveColoredSandboxCacheTarget(cacheDir, it) }
                .toList()

        /** Resolves the canonically contained `data/app_webview_<suffix>` directory for an isolated [sandbox], never `:main`. */
        internal fun resolveIsolatedSandboxWebViewTarget(dataDir: File, sandbox: Sandbox): File? {
            if (!isIsolatedSandbox(sandbox)) return null
            val expectedName = "$APP_WEBVIEW_PREFIX${sandbox.suffix}"
            if (expectedName == MAIN_APP_WEBVIEW_DIR_NAME) return null
            val canonicalDataDir = runCatching { dataDir.canonicalFile }.getOrNull() ?: return null
            val rawTarget = File(canonicalDataDir, expectedName)
            if (!isStrictlyInside(rawTarget, canonicalDataDir)) return null
            val canonicalTarget = runCatching { rawTarget.canonicalFile }.getOrNull() ?: return null
            return if (
                canonicalTarget.parentFile == canonicalDataDir &&
                canonicalTarget.name == expectedName &&
                canonicalTarget.name != MAIN_APP_WEBVIEW_DIR_NAME
            ) {
                canonicalTarget
            } else {
                null
            }
        }

        /** Resolves the canonically contained `data/app_webview_sandbox.<color>` directory for a colored [sandbox]. */
        internal fun resolveColoredSandboxWebViewTarget(dataDir: File, sandbox: Sandbox): File? {
            if (sandbox.colorName == null || !sandbox.suffix.startsWith("sandbox.")) return null
            return resolveIsolatedSandboxWebViewTarget(dataDir, sandbox)
        }

        /** Resolves all 20 canonically validated `data/app_webview_sandbox.<color>/` directories, never `:main`. */
        internal fun resolveColoredSandboxWebViewTargets(dataDir: File): List<File> =
            Sandbox.entries
                .asSequence()
                .filter { it.colorName != null }
                .mapNotNull { resolveColoredSandboxWebViewTarget(dataDir, it) }
                .toList()

        /**
         * Canonically validates and symlink-safely deletes `dataDir/app_webview_<suffix>` and
         * `cacheDir/sandboxes/<suffix>` for an isolated [sandbox] (`:incognito` or `:sandbox.<color>`).
         */
        internal fun clearIsolatedSandboxDirectories(
            dataDir: File,
            cacheDir: File,
            sandbox: Sandbox,
            expectedCacheDirOverride: File? = null,
        ) {
            if (!isIsolatedSandbox(sandbox)) return
            resolveIsolatedSandboxWebViewTarget(dataDir, sandbox)?.let { webViewDir ->
                deleteRecursivelySafely(webViewDir, dataDir)
            }
            val expectedCacheTarget = resolveIsolatedSandboxCacheTarget(cacheDir, sandbox) ?: return
            val overrideMatches = expectedCacheDirOverride == null || (
                isStrictlyInside(expectedCacheDirOverride, cacheDir) &&
                    runCatching { expectedCacheDirOverride.canonicalFile == expectedCacheTarget }.getOrDefault(false)
                )
            if (overrideMatches) {
                deleteRecursivelySafely(expectedCacheTarget, cacheDir)
            }
        }

        /** Deletes [target] recursively only if canonically contained inside [allowedParent], never following symlinks. */
        internal fun deleteRecursivelySafely(target: File, allowedParent: File): Boolean {
            if (!isStrictlyInside(target, allowedParent)) return false
            if (!target.exists() && !Files.isSymbolicLink(target.toPath())) return true
            return deleteTreeWithoutFollowingSymlinks(target)
        }

        /** Clears `:main` non-DB cache entries inside [cacheDir], preserving `sandboxes/` for explicit sandbox cleanup. */
        internal fun clearMainCacheEntries(cacheDir: File) {
            if (!cacheDir.isDirectory || Files.isSymbolicLink(cacheDir.toPath())) return
            val children = cacheDir.listFiles() ?: return
            for (child in children) {
                if (child.name == SANDBOXES_DIR_NAME) continue
                deleteRecursivelySafely(child, cacheDir)
            }
        }

        /** Clears `:main` caches, `codeCacheDir` contents, and all 20 colored sandbox cache partitions without closing tasks. */
        internal fun clearGlobalCacheDirectories(cacheDir: File, codeCacheDir: File? = null) {
            clearMainCacheEntries(cacheDir)
            for (target in resolveColoredSandboxCacheTargets(cacheDir)) {
                deleteRecursivelySafely(target, cacheDir)
            }
            if (codeCacheDir != null &&
                codeCacheDir.isDirectory &&
                !Files.isSymbolicLink(codeCacheDir.toPath()) &&
                isDistinctNonNestedDirectory(candidate = codeCacheDir, container = cacheDir)
            ) {
                for (child in codeCacheDir.listFiles().orEmpty()) {
                    deleteRecursivelySafely(child, codeCacheDir)
                }
            }
        }

        /** Deletes all 20 canonically validated `app_webview_sandbox.<color>/` directories without touching `:main` or DBs. */
        internal fun clearColoredSandboxWebViewDirs(dataDir: File) {
            for (target in resolveColoredSandboxWebViewTargets(dataDir)) {
                deleteRecursivelySafely(target, dataDir)
            }
        }

        /** Sums regular file bytes across [cacheDir] and distinct non-symlink [codeCacheDir] without double-counting. */
        internal fun computeTotalCacheBytes(cacheDir: File, codeCacheDir: File? = null): Long {
            val cacheBytes = computeDirectoryBytes(cacheDir)
            if (codeCacheDir == null ||
                !codeCacheDir.isDirectory ||
                Files.isSymbolicLink(codeCacheDir.toPath()) ||
                !isDistinctNonNestedDirectory(candidate = codeCacheDir, container = cacheDir)
            ) {
                return cacheBytes
            }
            return cacheBytes + computeDirectoryBytes(codeCacheDir)
        }

        private fun isDistinctNonNestedDirectory(candidate: File, container: File): Boolean = try {
            val canonicalCandidate = candidate.canonicalFile.toPath()
            val canonicalContainer = container.canonicalFile.toPath()
            canonicalCandidate != canonicalContainer && !canonicalCandidate.startsWith(canonicalContainer)
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }

        /** Sums regular file bytes inside [root] iteratively without following symbolic links. */
        internal fun computeDirectoryBytes(root: File): Long {
            if (!root.exists() || Files.isSymbolicLink(root.toPath())) return 0L
            if (root.isFile) return root.length().coerceAtLeast(0L)
            var totalBytes = 0L
            val stack = ArrayDeque<File>()
            stack.addLast(root)
            while (stack.isNotEmpty()) {
                val current = stack.removeLast()
                if (Files.isSymbolicLink(current.toPath())) continue
                if (current.isFile) {
                    totalBytes += current.length().coerceAtLeast(0L)
                } else if (current.isDirectory) {
                    current.listFiles()?.forEach { child ->
                        if (!Files.isSymbolicLink(child.toPath())) {
                            stack.addLast(child)
                        }
                    }
                }
            }
            return totalBytes
        }

        private fun deleteTreeWithoutFollowingSymlinks(file: File): Boolean {
            val path = file.toPath()
            if (Files.isSymbolicLink(path)) {
                return runCatching { Files.deleteIfExists(path) }.getOrDefault(false)
            }
            var allDeleted = true
            if (file.isDirectory) {
                file.listFiles()?.forEach { child ->
                    if (!deleteTreeWithoutFollowingSymlinks(child)) {
                        allDeleted = false
                    }
                }
            }
            return (file.delete() || !file.exists()) && allDeleted
        }
    }
}
