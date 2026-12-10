package com.litebox

import coil3.ImageLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

@OptIn(ExperimentalCoroutinesApi::class)
class LiteBoxApplicationTest {
    private val testDispatcher = StandardTestDispatcher()

    @Test
    fun scheduleStartupWorkSafely_nonCancellationFailure_catchesExceptionAndLogsOnlyInDebug() = runTest(testDispatcher) {
        val uncaught = mutableListOf<Throwable>()
        val scope = CoroutineScope(
            SupervisorJob() + testDispatcher + CoroutineExceptionHandler { _, throwable ->
                uncaught += throwable
            },
        )
        val logged = mutableListOf<Triple<String, String, Throwable>>()

        scope.launch {
            LiteBoxApplication.scheduleStartupWorkSafely(
                schedule = { throw IllegalStateException("WorkManager init failed") },
                isDebug = true,
                logWarning = { tag, message, throwable ->
                    logged += Triple(tag, message, throwable)
                },
            )
        }
        advanceUntilIdle()

        assertTrue("Expected startup exception to be caught, got $uncaught", uncaught.isEmpty())
        assertEquals(1, logged.size)
        assertEquals("LiteBoxApplication", logged.single().first)
        assertEquals("Startup periodic scheduling failed", logged.single().second)
        assertTrue(logged.single().third is IllegalStateException)

        logged.clear()
        scope.launch {
            LiteBoxApplication.scheduleStartupWorkSafely(
                schedule = { throw IllegalStateException("release mode failure") },
                isDebug = false,
                logWarning = { tag, message, throwable ->
                    logged += Triple(tag, message, throwable)
                },
            )
        }
        advanceUntilIdle()

        assertTrue(uncaught.isEmpty())
        assertTrue("Expected no warning log when isDebug is false", logged.isEmpty())
    }

    @Test
    fun scheduleStartupWorkSafely_cancellationException_rethrowsWithoutLogging() = runTest(testDispatcher) {
        val logged = mutableListOf<Throwable>()
        var rethrown = false

        try {
            LiteBoxApplication.scheduleStartupWorkSafely(
                schedule = { throw CancellationException("scope cancelled") },
                isDebug = true,
                logWarning = { _, _, throwable -> logged += throwable },
            )
        } catch (_: CancellationException) {
            rethrown = true
        }

        assertTrue("Expected CancellationException to rethrow", rethrown)
        assertTrue(logged.isEmpty())
    }

    @Test
    fun resolveImageLoaderSafely_phoenixAndNormalProcesses_bypassesContainerOnlyInPhoenix() {
        val fallbackLoader = fakeImageLoader("fallback")
        val containerLoader = fakeImageLoader("container")
        var containerInvoked = false
        var fallbackInvoked = false

        val phoenixResult = LiteBoxApplication.resolveImageLoaderSafely(
            isPhoenix = true,
            fallbackProvider = {
                fallbackInvoked = true
                fallbackLoader
            },
            containerProvider = {
                containerInvoked = true
                containerLoader
            },
        )
        assertTrue(fallbackInvoked)
        assertFalse(containerInvoked)
        assertSame(fallbackLoader, phoenixResult)

        fallbackInvoked = false
        containerInvoked = false

        val normalResult = LiteBoxApplication.resolveImageLoaderSafely(
            isPhoenix = false,
            fallbackProvider = {
                fallbackInvoked = true
                fallbackLoader
            },
            containerProvider = {
                containerInvoked = true
                containerLoader
            },
        )
        assertFalse(fallbackInvoked)
        assertTrue(containerInvoked)
        assertSame(containerLoader, normalResult)
    }

    private fun fakeImageLoader(label: String): ImageLoader =
        Proxy.newProxyInstance(
            ImageLoader::class.java.classLoader,
            arrayOf(ImageLoader::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> label
                else -> throw UnsupportedOperationException("Unexpected call: ${method.name}")
            }
        } as ImageLoader
}
