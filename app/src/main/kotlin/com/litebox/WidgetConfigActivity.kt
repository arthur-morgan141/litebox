package com.litebox

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.litebox.core.model.DayNightMode
import com.litebox.core.model.LiteApp
import com.litebox.core.rustbridge.ProcessGuard
import com.litebox.core.ui.theme.LiteBoxTheme
import com.litebox.di.LiteBoxAppContainer
import com.litebox.feature.shortcuts.widget.WidgetConfigEffect
import com.litebox.feature.shortcuts.widget.WidgetConfigViewModel
import com.litebox.feature.shortcuts.widget.WidgetShortcutPickerScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Translucent `ACTION_CREATE_SHORTCUT` picker returning adaptive and circular launcher shortcut intents. */
class WidgetConfigActivity : ComponentActivity() {
    private var activeContainer: LiteBoxAppContainer? = null

    private val viewModel: WidgetConfigViewModel by viewModels {
        WidgetConfigViewModelFactory(requireNotNull(activeContainer))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (ProcessGuard.isCurrentProcessPhoenix()) {
            finish()
            return
        }

        enableEdgeToEdge()
        setResult(RESULT_CANCELED)

        val appContainer = (application as? LiteBoxApplication)?.appContainer ?: run {
            finish()
            return
        }

        activeContainer = appContainer
        val activeViewModel = viewModel

        setContent {
            val dayNightMode by produceState(initialValue = DayNightMode.SYSTEM) {
                value = try {
                    appContainer.prefsRepository.getDarkMode()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    DayNightMode.SYSTEM
                }
            }
            val state by activeViewModel.state.collectAsStateWithLifecycle()
            val pendingEffect by activeViewModel.pendingEffect.collectAsStateWithLifecycle()

            LaunchedEffect(pendingEffect) {
                val effect = pendingEffect ?: return@LaunchedEffect
                handleEffect(effect, appContainer, activeViewModel)
            }

            LiteBoxTheme(dayNightMode = dayNightMode) {
                WidgetShortcutPickerScreen(
                    state = state,
                    onEvent = activeViewModel::onEvent,
                )
            }
        }
    }

    private suspend fun handleEffect(
        effect: WidgetConfigEffect,
        appContainer: LiteBoxAppContainer,
        viewModel: WidgetConfigViewModel,
    ) {
        executeEffect(
            effect = effect,
            canFinish = { canFinishSafely(isFinishing, isDestroyed, isChangingConfigurations) },
            buildResultIntent = { liteApp ->
                withContext(Dispatchers.IO) {
                    appContainer.appShortcutsHelper.createShortcutResultIntent(
                        context = appContainer.appContext,
                        liteApp = liteApp,
                    )
                }
            },
            clearPendingEffect = viewModel::clearPendingEffect,
            resetAfterCreationFailure = viewModel::resetAfterCreationFailure,
            onResultOk = { intent -> setResult(RESULT_OK, intent) },
            onResultCanceled = { setResult(RESULT_CANCELED) },
            finishOwnTask = ::finishOwnTaskOnly,
            finishSafely = ::finishSafely,
        )
    }

    private fun finishSafely() {
        if (canFinishSafely(isFinishing, isDestroyed, isChangingConfigurations)) {
            finish()
        }
    }

    private class WidgetConfigViewModelFactory(
        private val appContainer: LiteBoxAppContainer,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(WidgetConfigViewModel::class.java)) {
                "Unsupported ViewModel class: ${modelClass.name}"
            }
            return WidgetConfigViewModel(
                observeLiteApps = { appContainer.liteAppRepository.observeAllLiteApps() },
                filesDir = appContainer.appContext.filesDir,
            ) as T
        }
    }

    internal companion object {
        internal fun canFinishSafely(
            isFinishing: Boolean,
            isDestroyed: Boolean,
            isChangingConfigurations: Boolean,
        ): Boolean = !isFinishing && !isDestroyed && !isChangingConfigurations

        internal suspend fun executeEffect(
            effect: WidgetConfigEffect,
            canFinish: () -> Boolean,
            buildResultIntent: suspend (LiteApp) -> Intent,
            clearPendingEffect: () -> Unit,
            resetAfterCreationFailure: () -> Unit,
            onResultOk: (Intent) -> Unit,
            onResultCanceled: () -> Unit,
            finishOwnTask: () -> Unit,
            finishSafely: () -> Unit,
        ) {
            if (!canFinish()) return
            when (effect) {
                is WidgetConfigEffect.CreateShortcutResult -> {
                    val resultIntent = try {
                        buildResultIntent(effect.liteApp)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        resetAfterCreationFailure()
                        onResultCanceled()
                        finishSafely()
                        return
                    }
                    if (!canFinish()) return
                    clearPendingEffect()
                    onResultOk(resultIntent)
                    finishOwnTask()
                }
                WidgetConfigEffect.Cancel -> {
                    clearPendingEffect()
                    onResultCanceled()
                    finishSafely()
                }
            }
        }
    }
}
