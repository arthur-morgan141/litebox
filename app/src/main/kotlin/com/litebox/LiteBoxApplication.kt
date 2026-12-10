package com.litebox

import android.app.Application
import android.content.Context
import android.util.Log
import android.webkit.WebView
import androidx.work.Configuration
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.request.CachePolicy
import com.litebox.core.model.Sandbox
import com.litebox.core.rustbridge.ProcessGuard
import com.litebox.di.LiteBoxAppContainer
import com.litebox.workers.LiteBoxWorkerFactory
import com.litebox.workers.WorkScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Multi-process LiteBox [Application] guarding `:phoenix`, WebView suffixes, and `:main`-only WorkManager startup. */
class LiteBoxApplication : Application(), Configuration.Provider, SingletonImageLoader.Factory {
    internal val applicationScope: CoroutineScope by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    /** Lazily instantiated dependency container for non-`:phoenix` processes. */
    val appContainer: LiteBoxAppContainer by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ProcessGuard.requireNonPhoenix("LiteBoxAppContainer")
        LiteBoxAppContainer(this)
    }

    override val workManagerConfiguration: Configuration
        get() {
            ProcessGuard.requireNonPhoenix("WorkManagerConfiguration")
            return Configuration.Builder()
                .setDefaultProcessName(packageName)
                .setWorkerFactory(LiteBoxWorkerFactory { appContainer })
                .build()
        }

    override fun newImageLoader(context: Context): ImageLoader =
        resolveImageLoaderSafely(
            isPhoenix = ProcessGuard.isCurrentProcessPhoenix(),
            fallbackProvider = {
                ImageLoader.Builder(context)
                    .diskCache(null)
                    .diskCachePolicy(CachePolicy.DISABLED)
                    .build()
            },
            containerProvider = { appContainer.imageLoader },
        )

    override fun onCreate() {
        super.onCreate()
        val processName = getProcessName()
        if (ProcessGuard.isPhoenixProcess(processName)) {
            return
        }

        val suffix = processName.removePrefix(packageName).removePrefix(":")
        val sandbox = Sandbox.fromProcessSuffix(suffix)
        if (sandbox.suffix.isNotEmpty()) {
            WebView.setDataDirectorySuffix(sandbox.suffix)
        }

        // Eagerly resolve container outside :phoenix; internal DB/network/WorkManager handles stay lazy.
        appContainer

        if (WorkScheduler.shouldSchedulePeriodicWork(processName, packageName) &&
            WorkScheduler.shouldSchedulePeriodicWork(sandbox)
        ) {
            applicationScope.launch(Dispatchers.IO) {
                scheduleStartupWorkSafely(
                    schedule = { appContainer.workScheduler.scheduleStartupPeriodicWork() },
                )
            }
        }
    }

    internal companion object {
        private const val TAG = "LiteBoxApplication"

        /** Bypasses [LiteBoxAppContainer] in `:phoenix` so Coil 3 never triggers DB/WorkManager startup. */
        internal fun resolveImageLoaderSafely(
            isPhoenix: Boolean,
            fallbackProvider: () -> ImageLoader,
            containerProvider: () -> ImageLoader,
        ): ImageLoader = if (isPhoenix) fallbackProvider() else containerProvider()

        /** Runs startup periodic scheduling inside a cancellation-safe guard, logging non-fatal failures in debug builds. */
        internal suspend fun scheduleStartupWorkSafely(
            schedule: suspend () -> Unit,
            isDebug: Boolean = BuildConfig.DEBUG,
            logWarning: (String, String, Throwable) -> Unit = { tag, message, throwable ->
                Log.w(tag, message, throwable)
            },
        ) {
            try {
                schedule()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (isDebug) {
                    logWarning(TAG, "Startup periodic scheduling failed", t)
                }
            }
        }
    }
}
