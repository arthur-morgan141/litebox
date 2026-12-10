package com.litebox

import android.content.Intent
import com.litebox.core.model.LiteApp
import com.litebox.feature.shortcuts.widget.WidgetConfigEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WidgetConfigActivityTest {
    private val testDispatcher = StandardTestDispatcher()

    private val sampleApp = LiteApp(
        key = "app-1",
        name = "Alpha",
        startUrl = "https://alpha.example/",
    )

    @Test
    fun executeEffect_createShortcutSuccess_clearsSetsOkAndFinishesOwnTask() = runTest(testDispatcher) {
        val expectedIntent = Intent()
        var cleared = 0
        var reset = 0
        var resultOkIntent: Intent? = null
        var resultCanceled = 0
        var finishedOwnTask = 0
        var finishedSafely = 0

        WidgetConfigActivity.executeEffect(
            effect = WidgetConfigEffect.CreateShortcutResult(sampleApp),
            canFinish = { true },
            buildResultIntent = { expectedIntent },
            clearPendingEffect = { cleared++ },
            resetAfterCreationFailure = { reset++ },
            onResultOk = { resultOkIntent = it },
            onResultCanceled = { resultCanceled++ },
            finishOwnTask = { finishedOwnTask++ },
            finishSafely = { finishedSafely++ },
        )

        assertEquals(1, cleared)
        assertEquals(0, reset)
        assertSame(expectedIntent, resultOkIntent)
        assertEquals(0, resultCanceled)
        assertEquals(1, finishedOwnTask)
        assertEquals(0, finishedSafely)
    }

    @Test
    fun executeEffect_createShortcutCancellation_rethrowsWithoutClearingResettingOrFinishing() = runTest(testDispatcher) {
        var cleared = 0
        var reset = 0
        var resultOk = 0
        var resultCanceled = 0
        var finishedOwnTask = 0
        var finishedSafely = 0
        var rethrown = false

        try {
            WidgetConfigActivity.executeEffect(
                effect = WidgetConfigEffect.CreateShortcutResult(sampleApp),
                canFinish = { true },
                buildResultIntent = { throw CancellationException("rotation") },
                clearPendingEffect = { cleared++ },
                resetAfterCreationFailure = { reset++ },
                onResultOk = { resultOk++ },
                onResultCanceled = { resultCanceled++ },
                finishOwnTask = { finishedOwnTask++ },
                finishSafely = { finishedSafely++ },
            )
        } catch (_: CancellationException) {
            rethrown = true
        }

        assertTrue(rethrown)
        assertEquals(0, cleared)
        assertEquals(0, reset)
        assertEquals(0, resultOk)
        assertEquals(0, resultCanceled)
        assertEquals(0, finishedOwnTask)
        assertEquals(0, finishedSafely)
    }

    @Test
    fun executeEffect_createShortcutException_resetsStateSetsCanceledAndFinishesSafely() = runTest(testDispatcher) {
        var cleared = 0
        var reset = 0
        var resultOk = 0
        var resultCanceled = 0
        var finishedOwnTask = 0
        var finishedSafely = 0

        WidgetConfigActivity.executeEffect(
            effect = WidgetConfigEffect.CreateShortcutResult(sampleApp),
            canFinish = { true },
            buildResultIntent = { throw IllegalStateException("icon decode error") },
            clearPendingEffect = { cleared++ },
            resetAfterCreationFailure = { reset++ },
            onResultOk = { resultOk++ },
            onResultCanceled = { resultCanceled++ },
            finishOwnTask = { finishedOwnTask++ },
            finishSafely = { finishedSafely++ },
        )

        assertEquals(0, cleared)
        assertEquals(1, reset)
        assertEquals(0, resultOk)
        assertEquals(1, resultCanceled)
        assertEquals(0, finishedOwnTask)
        assertEquals(1, finishedSafely)
    }

    @Test
    fun executeEffect_createShortcutRotationMidFlight_preservesPendingEffect() = runTest(testDispatcher) {
        var cleared = 0
        var reset = 0
        var resultOk = 0
        var finishedOwnTask = 0
        var canFinish = true

        WidgetConfigActivity.executeEffect(
            effect = WidgetConfigEffect.CreateShortcutResult(sampleApp),
            canFinish = { canFinish },
            buildResultIntent = {
                canFinish = false
                Intent()
            },
            clearPendingEffect = { cleared++ },
            resetAfterCreationFailure = { reset++ },
            onResultOk = { resultOk++ },
            onResultCanceled = {},
            finishOwnTask = { finishedOwnTask++ },
            finishSafely = {},
        )

        assertEquals(0, cleared)
        assertEquals(0, reset)
        assertEquals(0, resultOk)
        assertEquals(0, finishedOwnTask)
    }

    @Test
    fun executeEffect_cancelAndFinishSafelyGuard_behaveAsExpected() = runTest(testDispatcher) {
        var cleared = 0
        var resultCanceled = 0
        var finishedSafely = 0

        WidgetConfigActivity.executeEffect(
            effect = WidgetConfigEffect.Cancel,
            canFinish = { true },
            buildResultIntent = { Intent() },
            clearPendingEffect = { cleared++ },
            resetAfterCreationFailure = {},
            onResultOk = {},
            onResultCanceled = { resultCanceled++ },
            finishOwnTask = {},
            finishSafely = { finishedSafely++ },
        )

        assertEquals(1, cleared)
        assertEquals(1, resultCanceled)
        assertEquals(1, finishedSafely)
        assertFalse(WidgetConfigActivity.canFinishSafely(isFinishing = false, isDestroyed = false, isChangingConfigurations = true))
        assertTrue(WidgetConfigActivity.canFinishSafely(isFinishing = false, isDestroyed = false, isChangingConfigurations = false))
    }
}
