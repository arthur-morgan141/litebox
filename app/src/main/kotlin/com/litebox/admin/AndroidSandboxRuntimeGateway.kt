package com.litebox.admin

import android.app.ActivityManager
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebStorage
import com.litebox.core.model.Sandbox
import com.litebox.di.ProcessCachePaths
import com.litebox.feature.admin.ActiveSandboxTasksSnapshot
import com.litebox.feature.admin.SandboxRuntimeGateway
import com.litebox.routing.SandboxActivityMapper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files

/**
 * Android implementation of [SandboxRuntimeGateway] inspecting/closing per-sandbox `BrowserActivity`
 * tasks and computing/clearing per-sandbox WebView storage across `:main`, `:incognito`, and colored sandboxes.
 */
class AndroidSandboxRuntimeGateway internal constructor(
    private val ioDispatcher: CoroutineDispatcher,
    private val mainDispatcher: CoroutineDispatcher,
    private val dataDirProvider: () -> File,
    private val cacheDirProvider: () -> File,
    private val snapshotTasksFn: () -> Map<Sandbox, Int>,
    private val closeAllTasksFn: () -> Int,
    private val closeSandboxTasksFn: (Sandbox) -> Int,
    private val killBackgroundProcessesFn: () -> Unit,
    private val clearDefaultWebKitStateFn: () -> Unit,
) : SandboxRuntimeGateway {
    constructor(
        context: Context,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    ) : this(
        ioDispatcher = ioDispatcher,
        mainDispatcher = mainDispatcher,
        dataDirProvider = { (context.applicationContext ?: context).dataDir },
        cacheDirProvider = { (context.applicationContext ?: context).cacheDir },
        snapshotTasksFn = {
            val appContext = context.applicationContext ?: context
            appContext.getSystemService(ActivityManager::class.java)
                ?.let(SandboxActivityMapper::snapshotActiveTasks)
                ?: emptyMap()
        },
        closeAllTasksFn = {
            val appContext = context.applicationContext ?: context
            appContext.getSystemService(ActivityManager::class.java)
                ?.let(SandboxActivityMapper::closeActiveBrowserTasks)
                ?: 0
        },
        closeSandboxTasksFn = { sandbox ->
            val appContext = context.applicationContext ?: context
            appContext.getSystemService(ActivityManager::class.java)
                ?.let { SandboxActivityMapper.closeSandboxTasks(it, sandbox) }
                ?: 0
        },
        killBackgroundProcessesFn = {
            killBackgroundProcessesSafely(context.applicationContext ?: context)
        },
        clearDefaultWebKitStateFn = ::clearDefaultWebKitState,
    )

    override suspend fun snapshotActiveTasks(): ActiveSandboxTasksSnapshot = withContext(ioDispatcher) {
        val countsBySandbox = snapshotTasksFn()
        ActiveSandboxTasksSnapshot(
            totalBrowserTasks = countsBySandbox.values.sum(),
            countsBySandbox = countsBySandbox,
        )
    }

    override suspend fun closeAllBrowserTasks(): Int = withContext(ioDispatcher) {
        closeAllTasksFn()
    }

    override suspend fun closeSandboxTasks(sandbox: Sandbox): Int = withContext(ioDispatcher) {
        closeSandboxTasksFn(sandbox)
    }

    override suspend fun computeStorageBytes(sandbox: Sandbox): Long = withContext(ioDispatcher) {
        computeSandboxStorageBytes(
            dataDir = dataDirProvider(),
            cacheDir = cacheDirProvider(),
            sandbox = sandbox,
        )
    }

    override suspend fun clearSandboxStorage(sandbox: Sandbox): Result<Unit> = try {
        when {
            sandbox == Sandbox.DEFAULT -> {
                withContext(ioDispatcher) {
                    closeSandboxTasksFn(Sandbox.DEFAULT)
                }
                withContext(mainDispatcher) {
                    clearDefaultWebKitStateFn()
                }
                withContext(ioDispatcher) {
                    clearDefaultMainCaches(cacheDirProvider())
                }
            }

            AndroidWebDataCleanerGateway.isIsolatedSandbox(sandbox) -> {
                // AdminActivity runs in :main; never invoke CookieManager/WebStorage/WebViewDatabase here
                // for :incognito or :sandbox.<color> because those singletons belong to :main's app_webview.
                withContext(ioDispatcher) {
                    closeSandboxTasksFn(sandbox)
                    killBackgroundProcessesFn()
                    clearIsolatedSandboxFiles(
                        dataDir = dataDirProvider(),
                        cacheDir = cacheDirProvider(),
                        sandbox = sandbox,
                    )
                }
            }
        }
        Result.success(Unit)
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }

    internal companion object {
        private fun killBackgroundProcessesSafely(appContext: Context) {
            runCatching {
                appContext.getSystemService(ActivityManager::class.java)
                    ?.killBackgroundProcesses(appContext.packageName)
            }
        }

        private fun clearDefaultWebKitState() {
            runCatching { WebStorage.getInstance().deleteAllData() }
            runCatching {
                CookieManager.getInstance().apply {
                    removeAllCookies(null)
                    flush()
                }
            }
        }

        /** Computes storage bytes for [sandbox] across its `app_webview*` directory and isolated cache partition. */
        internal fun computeSandboxStorageBytes(
            dataDir: File,
            cacheDir: File,
            sandbox: Sandbox,
        ): Long = when {
            sandbox == Sandbox.INCOGNITO -> 0L

            sandbox == Sandbox.DEFAULT -> {
                val mainWebViewDir = File(dataDir, AndroidWebDataCleanerGateway.MAIN_APP_WEBVIEW_DIR_NAME)
                val webViewBytes = if (AndroidWebDataCleanerGateway.isStrictlyInside(mainWebViewDir, dataDir)) {
                    AndroidWebDataCleanerGateway.computeDirectoryBytes(mainWebViewDir)
                } else {
                    0L
                }
                val mainCacheBytes = if (cacheDir.isDirectory && !Files.isSymbolicLink(cacheDir.toPath())) {
                    cacheDir.listFiles().orEmpty()
                        .filter { it.name != AndroidWebDataCleanerGateway.SANDBOXES_DIR_NAME }
                        .filter { AndroidWebDataCleanerGateway.isStrictlyInside(it, cacheDir) }
                        .sumOf { AndroidWebDataCleanerGateway.computeDirectoryBytes(it) }
                } else {
                    0L
                }
                webViewBytes + mainCacheBytes
            }

            sandbox.suffix.startsWith("sandbox.") -> {
                val webViewBytes = AndroidWebDataCleanerGateway.resolveColoredSandboxWebViewTarget(dataDir, sandbox)
                    ?.let(AndroidWebDataCleanerGateway::computeDirectoryBytes)
                    ?: 0L
                val cacheBytes = AndroidWebDataCleanerGateway.resolveColoredSandboxCacheTarget(cacheDir, sandbox)
                    ?.let(AndroidWebDataCleanerGateway::computeDirectoryBytes)
                    ?: 0L
                webViewBytes + cacheBytes
            }

            else -> 0L
        }

        /** Clears `:main` caches only, leaving `cache/sandboxes/`, `data/app_webview`, and `databases/` untouched. */
        internal fun clearDefaultMainCaches(cacheDir: File) {
            AndroidWebDataCleanerGateway.clearMainCacheEntries(cacheDir)
        }

        /**
         * Canonically validates and symlink-safely deletes `dataDir/app_webview_<suffix>` and the
         * isolated sandbox's `cacheDir/sandboxes/<suffix>` directory (`:incognito` or `:sandbox.<color>`).
         */
        internal fun clearIsolatedSandboxFiles(
            dataDir: File,
            cacheDir: File,
            sandbox: Sandbox,
        ) {
            val resolvedCacheDir = ProcessCachePaths.resolve(cacheDir, sandbox).httpCacheDir
            AndroidWebDataCleanerGateway.clearIsolatedSandboxDirectories(
                dataDir = dataDir,
                cacheDir = cacheDir,
                sandbox = sandbox,
                expectedCacheDirOverride = resolvedCacheDir,
            )
        }
    }
}
