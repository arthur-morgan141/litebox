package com.litebox.feature.browser.ui

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.litebox.core.webview.PageBlockReason
import com.litebox.feature.browser.BrowserEvent
import com.litebox.feature.browser.BrowserUiState
import com.litebox.feature.browser.R
import com.litebox.core.ui.R as CoreUiR

/**
 * Full-surface error, policy-block, and renderer-crash recovery overlay rendered over the active WebView.
 * Distinguishes network/policy Retry from renderer-crash Reload Page and Restart Window actions.
 */
@Composable
fun BrowserErrorOverlay(
    state: BrowserUiState,
    onEvent: (BrowserEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val crash = state.activeRendererCrash
    val blocked = state.activeBlockedReason
    val navError = state.activeErrorOverlay
    if (crash == null && blocked == null && navError == null) return

    Surface(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) { detectTapGestures { } },
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier.widthIn(max = 400.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (crash != null) {
                    Icon(
                        painter = painterResource(CoreUiR.drawable.ic_litebox_warning),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(48.dp),
                    )
                    Text(
                        text = stringResource(R.string.renderer_crash_title),
                        style = MaterialTheme.typography.headlineSmall,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = stringResource(R.string.renderer_crash_message),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    val failingUrl = crash.failingUrl?.trim().orEmpty()
                    if (failingUrl.isNotEmpty()) {
                        Text(
                            text = failingUrl,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Button(
                        onClick = { onEvent(BrowserEvent.ReloadCrashedRenderer) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.renderer_crash_reload))
                    }
                    FilledTonalButton(
                        onClick = { onEvent(BrowserEvent.RestartWindow) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.renderer_crash_restart_window))
                    }
                } else {
                    val iconRes = if (blocked != null) {
                        CoreUiR.drawable.ic_litebox_shield
                    } else {
                        CoreUiR.drawable.ic_litebox_warning
                    }
                    val titleRes = if (blocked != null) {
                        R.string.error_blocked_title
                    } else {
                        R.string.error_page_title
                    }
                    val reasonText = when (blocked) {
                        PageBlockReason.CONTENT_BLOCKER -> stringResource(R.string.error_blocked_content_blocker)
                        PageBlockReason.APP_INSTALL_ATTEMPT -> stringResource(R.string.error_blocked_app_install)
                        PageBlockReason.NON_HTTP_URL -> stringResource(R.string.error_blocked_non_http)
                        null -> navError?.description?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.browser_error_code, navError?.errorCode ?: 0)
                    }
                    val failedUrl = navError?.url?.trim().orEmpty()

                    Icon(
                        painter = painterResource(iconRes),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(48.dp),
                    )
                    Text(
                        text = stringResource(titleRes),
                        style = MaterialTheme.typography.headlineSmall,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = reasonText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    if (failedUrl.isNotEmpty()) {
                        Text(
                            text = failedUrl,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Button(
                        onClick = { onEvent(BrowserEvent.RetryFailedNavigation) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.error_retry))
                    }
                }

                if (crash == null && state.displayedCanGoBack) {
                    OutlinedButton(
                        onClick = { onEvent(BrowserEvent.GoBack) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.error_go_back))
                    }
                }
            }
        }
    }
}
