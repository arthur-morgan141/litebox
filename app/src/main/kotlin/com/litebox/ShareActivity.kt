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
import com.litebox.core.model.EndpointRole
import com.litebox.core.model.LiteAppLaunchRequest
import com.litebox.core.rustbridge.ProcessGuard
import com.litebox.core.ui.theme.LiteBoxTheme
import com.litebox.di.LiteBoxAppContainer
import com.litebox.feature.shortcuts.share.ShareEffect
import com.litebox.feature.shortcuts.share.ShareSheetScreen
import com.litebox.feature.shortcuts.share.ShareViewModel
import com.litebox.routing.MultiWindowRouter
import kotlinx.coroutines.CancellationException

/** Translucent `ACTION_SEND` (`text/plain`) bottom-sheet host routing shared URLs/text to Lite-Apps, Browser, or Reader. */
class ShareActivity : ComponentActivity() {
    private var validatedSharedText: String = ""
    private var activeContainer: LiteBoxAppContainer? = null

    private val viewModel: ShareViewModel by viewModels {
        ShareViewModelFactory(
            rawText = validatedSharedText,
            appContainer = requireNotNull(activeContainer),
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (ProcessGuard.isCurrentProcessPhoenix()) {
            finish()
            return
        }

        enableEdgeToEdge()

        val sharedText = extractValidSharedText(intent) ?: run {
            finish()
            return
        }
        val appContainer = (application as? LiteBoxApplication)?.appContainer ?: run {
            finish()
            return
        }

        validatedSharedText = sharedText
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
                ShareSheetScreen(
                    state = state,
                    onEvent = activeViewModel::onEvent,
                )
            }
        }
    }

    private suspend fun handleEffect(
        effect: ShareEffect,
        appContainer: LiteBoxAppContainer,
        viewModel: ShareViewModel,
    ) {
        executeEffect(
            effect = effect,
            canFinish = { canFinishSafely(isFinishing, isDestroyed, isChangingConfigurations) },
            routeLaunchRequest = { request ->
                appContainer.createActivityRouter(this@ShareActivity)
                    .routeLaunchRequest(request)
            },
            launchSystemShare = { text ->
                MultiWindowRouter.launchExternalSystemShare(this@ShareActivity, text)
            },
            clearPendingEffect = viewModel::clearPendingEffect,
            finishSafely = ::finishSafely,
        )
    }

    private fun finishSafely() {
        if (canFinishSafely(isFinishing, isDestroyed, isChangingConfigurations)) {
            finish()
        }
    }

    private class ShareViewModelFactory(
        private val rawText: String,
        private val appContainer: LiteBoxAppContainer,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(ShareViewModel::class.java)) {
                "Unsupported ViewModel class: ${modelClass.name}"
            }
            return ShareViewModel(
                rawText = rawText,
                filesDir = appContainer.appContext.filesDir,
                loadShareEndpoints = {
                    appContainer.feedRepository.getEnabledEndpoints(EndpointRole.SHARE)
                },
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
            effect: ShareEffect,
            canFinish: () -> Boolean,
            routeLaunchRequest: suspend (LiteAppLaunchRequest) -> Unit,
            launchSystemShare: (String) -> Unit,
            clearPendingEffect: () -> Unit,
            finishSafely: () -> Unit,
        ) {
            if (!canFinish()) return
            when (effect) {
                is ShareEffect.LaunchRequest -> {
                    try {
                        routeLaunchRequest(effect.request)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        // Ensure translucent share overlay always closes cleanly on unexpected errors.
                    }
                    if (!canFinish()) return
                    clearPendingEffect()
                    finishSafely()
                }
                is ShareEffect.LaunchSystemShare -> {
                    launchSystemShare(effect.rawText)
                    clearPendingEffect()
                    finishSafely()
                }
                ShareEffect.Finish -> {
                    clearPendingEffect()
                    finishSafely()
                }
            }
        }

        /** Validates `ACTION_SEND` + `text/plain*` MIME + non-blank `EXTRA_TEXT`, isolating untrusted Parcelables. */
        internal fun extractValidSharedText(intent: Intent?): String? {
            if (intent == null) return null
            val action = runCatching { intent.action }.getOrNull()
            val mimeType = runCatching { intent.type }.getOrNull()
            val extraText = runCatching {
                intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                    ?: intent.getStringExtra(Intent.EXTRA_TEXT)
            }.getOrNull()
            return validateSharePayload(action = action, mimeType = mimeType, extraText = extraText)
        }

        /** Pure-JVM validation helper for incoming `ACTION_SEND` payloads. */
        internal fun validateSharePayload(
            action: String?,
            mimeType: String?,
            extraText: String?,
        ): String? {
            if (action != Intent.ACTION_SEND) return null
            val normalizedMime = mimeType?.trim() ?: return null
            if (!normalizedMime.startsWith("text/plain", ignoreCase = true)) return null
            return extraText?.takeIf { it.isNotBlank() }
        }
    }
}
