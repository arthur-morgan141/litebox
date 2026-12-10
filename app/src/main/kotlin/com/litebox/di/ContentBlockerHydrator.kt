package com.litebox.di

import android.os.Looper
import com.litebox.core.database.BlockListRepository
import com.litebox.workers.BlockerEngineBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coordinates single-flight hydration of the process-local Rust `ContentBlockerEngine` from `content-blocker.db`.
 *
 * Failed DB or FFI loads leave `hydrated = false` for retry while always completing waiting handles in `finally`.
 */
class ContentBlockerHydrator(
    private val blockListRepository: BlockListRepository,
    private val blockerBridge: BlockerEngineBridge,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    @Volatile
    private var hydrated: Boolean = false

    private val mutex = Mutex()
    private val waiterLock = Any()
    private var currentWaiter: CompletableDeferred<Unit>? = null
    private var activeWaiterUsers: Int = 0

    /** Hydrates the active Rust engine once from enabled blocklists; retries on subsequent calls after failure. */
    suspend fun ensureHydrated(): Result<Unit> = runHydration(forceReload = false)

    /** Atomically pushes pre-merged [mergedHostsNewlineSeparated] into the Rust engine and marks state hydrated. */
    suspend fun markHydratedWithHosts(mergedHostsNewlineSeparated: String) {
        val waiter = acquireWaiter()
        var acquiredMutex = false
        try {
            mutex.withLock {
                acquiredMutex = true
                withContext(ioDispatcher) {
                    blockerBridge.replaceBlockedHosts(mergedHostsNewlineSeparated)
                }
                hydrated = true
            }
        } finally {
            releaseWaiter(waiter, finishedAttempt = acquiredMutex)
        }
    }

    /** Forces a fresh `SUBSTR` reload from `content-blocker.db` into the process-local Rust engine. */
    suspend fun reloadFromDatabase(): Result<Unit> = runHydration(forceReload = true)

    /** Starts an asynchronous single-flight hydration on [scope] when not yet hydrated. */
    fun triggerBackgroundHydration() {
        if (hydrated) return
        val waiter = synchronized(waiterLock) {
            if (hydrated || currentWaiter != null) return
            activeWaiterUsers++
            CompletableDeferred<Unit>().also { currentWaiter = it }
        }
        var launched = false
        try {
            val job = scope.launch(ioDispatcher) {
                try {
                    ensureHydrated()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Failure keeps hydrated = false for future retries.
                }
            }
            launched = true
            job.invokeOnCompletion {
                releaseWaiter(waiter, finishedAttempt = true)
            }
        } finally {
            if (!launched) {
                releaseWaiter(waiter, finishedAttempt = true)
            }
        }
    }

    /** Suspends up to [timeoutMs] waiting for an active or newly triggered hydration without cancelling it. */
    internal suspend fun awaitHydrated(timeoutMs: Long = DEFAULT_AWAIT_TIMEOUT_MS) {
        if (hydrated) return
        if (timeoutMs <= 0L) {
            triggerBackgroundHydration()
            return
        }
        val waiter = synchronized(waiterLock) { currentWaiter } ?: run {
            triggerBackgroundHydration()
            synchronized(waiterLock) { currentWaiter }
        }
        if (waiter != null && !hydrated) {
            withTimeoutOrNull(timeoutMs) {
                waiter.await()
            }
        }
    }

    /**
     * Blocks a background caller (such as `shouldInterceptRequest`) up to [timeoutMs] for hydration.
     *
     * Throws [IllegalStateException] immediately if called from Android's Main thread.
     */
    fun awaitHydratedBlocking(
        timeoutMs: Long = DEFAULT_AWAIT_TIMEOUT_MS,
        isMainThread: () -> Boolean = { Looper.getMainLooper()?.let { Looper.myLooper() == it } ?: false },
    ) {
        check(!isMainThread()) { "ContentBlockerHydrator.awaitHydratedBlocking must not be called on Main thread" }
        if (hydrated) return
        if (timeoutMs <= 0L) {
            triggerBackgroundHydration()
            return
        }
        runBlocking {
            awaitHydrated(timeoutMs)
        }
    }

    private suspend fun runHydration(forceReload: Boolean): Result<Unit> {
        if (!forceReload && hydrated) return Result.success(Unit)
        val waiter = acquireWaiter()
        var acquiredMutex = false
        return try {
            mutex.withLock {
                acquiredMutex = true
                if (!forceReload && hydrated) {
                    return@withLock Result.success(Unit)
                }
                if (forceReload) {
                    hydrated = false
                }
                try {
                    withContext(ioDispatcher) {
                        val mergedHosts = blockListRepository.loadMergedEnabledHosts()
                        blockerBridge.replaceBlockedHosts(mergedHosts)
                    }
                    hydrated = true
                    Result.success(Unit)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    hydrated = false
                    Result.failure(t)
                }
            }
        } finally {
            releaseWaiter(waiter, finishedAttempt = acquiredMutex)
        }
    }

    private fun acquireWaiter(): CompletableDeferred<Unit> = synchronized(waiterLock) {
        activeWaiterUsers++
        currentWaiter ?: CompletableDeferred<Unit>().also { currentWaiter = it }
    }

    private fun releaseWaiter(waiter: CompletableDeferred<Unit>, finishedAttempt: Boolean) {
        val shouldComplete = synchronized(waiterLock) {
            activeWaiterUsers = (activeWaiterUsers - 1).coerceAtLeast(0)
            val isCurrent = currentWaiter === waiter
            if (isCurrent && (finishedAttempt || activeWaiterUsers == 0)) {
                currentWaiter = null
                true
            } else {
                false
            }
        }
        if (shouldComplete) {
            waiter.complete(Unit)
        }
    }

    companion object {
        /** Default bounded subresource wait timeout (`2_000L` ms). */
        const val DEFAULT_AWAIT_TIMEOUT_MS: Long = 2_000L
    }
}
