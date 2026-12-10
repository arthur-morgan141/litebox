package com.litebox.feature.browser.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.litebox.core.model.ColorContrast
import com.litebox.core.model.Sandbox
import com.litebox.core.model.SandboxPalette
import com.litebox.core.model.ToolbarPosition
import com.litebox.core.ui.sandbox.SandboxBadge
import com.litebox.core.ui.theme.toComposeColor
import com.litebox.feature.browser.BrowserEvent
import com.litebox.feature.browser.BrowserUiState
import com.litebox.feature.browser.R
import java.net.URI
import com.litebox.core.ui.R as CoreUiR

private const val INCOGNITO_TOOLBAR_ARGB: Int = 0xFF202124.toInt()
private const val PURE_BLACK_INK_ARGB: Int = 0xFF000000.toInt()
internal val COMPACT_TOOLBAR_MAX_WIDTH: Dp = 410.dp

internal fun isCompactToolbarWidth(maxWidth: Dp): Boolean = maxWidth < COMPACT_TOOLBAR_MAX_WIDTH

/**
 * Top or bottom browser navigation bar themed with per-Lite-App color or dark Incognito surface,
 * pure-black WCAG ink selection (`>= 4.5:1`), `>= 48.dp` targets, safe system bar insets,
 * and responsive compact-width overflow for Forward and Bookmarks.
 */
@Composable
fun BrowserToolbar(
    state: BrowserUiState,
    position: ToolbarPosition,
    onEvent: (BrowserEvent) -> Unit,
    modifier: Modifier = Modifier,
    onOpenQuickSettings: () -> Unit = {},
) {
    val toolbarArgb = when {
        state.isIncognito -> INCOGNITO_TOOLBAR_ARGB
        state.hasSavedLiteApp -> SandboxPalette.parseThemeColorOrDefault(state.themeColorHex)
        !state.themeColorHex.isNullOrBlank() -> SandboxPalette.parseThemeColorOrDefault(state.themeColorHex)
        else -> MaterialTheme.colorScheme.surfaceContainerHigh.toArgb()
    }
    val containerColor = toolbarArgb.toComposeColor()
    val contentColor = ColorContrast.pickHigherContrastForeground(
        backgroundArgb = toolbarArgb,
        darkCandidateArgb = PURE_BLACK_INK_ARGB,
    ).toComposeColor()
    val iconColors = IconButtonDefaults.iconButtonColors(
        contentColor = contentColor,
        disabledContentColor = contentColor.copy(alpha = 0.38f),
    )

    val insetModifier = when (position) {
        ToolbarPosition.TOP -> Modifier.statusBarsPadding()
        ToolbarPosition.BOTTOM -> Modifier.navigationBarsPadding()
    }

    val titleText = state.displayedTitle.trim()
        .ifEmpty { state.liteAppName.trim() }
        .ifEmpty { stringResource(R.string.browser_untitled_page) }
    val hostOrUrl = remember(state.displayedUrl, state.startUrl) {
        extractDisplayHost(state.displayedUrl.ifBlank { state.startUrl.orEmpty() })
    }
    val badgeSandbox = when {
        state.sandbox != Sandbox.DEFAULT -> state.sandbox
        state.isIncognito -> Sandbox.INCOGNITO
        else -> null
    }
    val showReaderAction = state.readerReadyArticle != null || state.isCurrentUrlReaderEligible
    val isReaderReady = state.readerReadyArticle != null
    var overflowExpanded by remember { mutableStateOf(false) }

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = containerColor,
        contentColor = contentColor,
        shadowElevation = 2.dp,
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val isCompactWidth = isCompactToolbarWidth(maxWidth)
            LaunchedEffect(isCompactWidth) {
                if (!isCompactWidth) {
                    overflowExpanded = false
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(insetModifier)
                    .heightIn(min = 56.dp)
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = { onEvent(BrowserEvent.GoBack) },
                    enabled = state.displayedCanGoBack,
                    colors = iconColors,
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                ) {
                    Icon(
                        painter = painterResource(CoreUiR.drawable.ic_litebox_arrow_back),
                        contentDescription = stringResource(R.string.browser_back),
                    )
                }

                if (!isCompactWidth) {
                    IconButton(
                        onClick = { onEvent(BrowserEvent.GoForward) },
                        enabled = state.displayedCanGoForward,
                        colors = iconColors,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            painter = painterResource(CoreUiR.drawable.ic_litebox_arrow_forward),
                            contentDescription = stringResource(R.string.browser_forward),
                        )
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 4.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = titleText,
                        style = MaterialTheme.typography.titleSmall,
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (hostOrUrl.isNotEmpty() || badgeSandbox != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (hostOrUrl.isNotEmpty()) {
                                Text(
                                    text = hostOrUrl,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = contentColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                            }
                            if (badgeSandbox != null) {
                                SandboxBadge(
                                    sandbox = badgeSandbox,
                                    customLabel = state.sandboxLabels[badgeSandbox],
                                )
                            }
                        }
                    }
                }

                if (showReaderAction) {
                    IconButton(
                        onClick = { onEvent(BrowserEvent.OpenReaderMode) },
                        colors = iconColors,
                        modifier = Modifier
                            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                            .clip(CircleShape)
                            .background(if (isReaderReady) contentColor.copy(alpha = 0.16f) else Color.Transparent),
                    ) {
                        Icon(
                            painter = painterResource(CoreUiR.drawable.ic_litebox_reader),
                            contentDescription = stringResource(
                                if (isReaderReady) R.string.browser_reader_available else R.string.browser_reader_mode,
                            ),
                        )
                    }
                }

                if (state.displayedIsLoading) {
                    IconButton(
                        onClick = { onEvent(BrowserEvent.StopLoading) },
                        colors = iconColors,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.browser_stop),
                        )
                    }
                } else {
                    IconButton(
                        onClick = { onEvent(BrowserEvent.Reload) },
                        colors = iconColors,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            painter = painterResource(CoreUiR.drawable.ic_litebox_refresh),
                            contentDescription = stringResource(R.string.browser_refresh),
                        )
                    }
                }

                if (!isCompactWidth && state.hasSavedLiteApp) {
                    IconButton(
                        onClick = { onEvent(BrowserEvent.OpenBookmarksDrawer) },
                        colors = iconColors,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            painter = painterResource(CoreUiR.drawable.ic_litebox_bookmarks),
                            contentDescription = stringResource(R.string.browser_bookmarks),
                        )
                    }
                }

                IconButton(
                    onClick = onOpenQuickSettings,
                    colors = iconColors,
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                ) {
                    Icon(
                        painter = painterResource(CoreUiR.drawable.ic_litebox_tune),
                        contentDescription = stringResource(R.string.browser_quick_settings),
                    )
                }

                if (isCompactWidth) {
                    Box {
                        IconButton(
                            onClick = { overflowExpanded = true },
                            colors = iconColors,
                            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                        ) {
                            Icon(
                                painter = painterResource(CoreUiR.drawable.ic_litebox_more_vert),
                                contentDescription = stringResource(R.string.browser_more_options),
                            )
                        }
                        DropdownMenu(
                            expanded = overflowExpanded,
                            onDismissRequest = { overflowExpanded = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(text = stringResource(R.string.browser_forward)) },
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(CoreUiR.drawable.ic_litebox_arrow_forward),
                                        contentDescription = null,
                                    )
                                },
                                enabled = state.displayedCanGoForward,
                                onClick = {
                                    overflowExpanded = false
                                    onEvent(BrowserEvent.GoForward)
                                },
                                modifier = Modifier.heightIn(min = 48.dp),
                            )
                            if (state.hasSavedLiteApp) {
                                DropdownMenuItem(
                                    text = { Text(text = stringResource(R.string.browser_bookmarks)) },
                                    leadingIcon = {
                                        Icon(
                                            painter = painterResource(CoreUiR.drawable.ic_litebox_bookmarks),
                                            contentDescription = null,
                                        )
                                    },
                                    onClick = {
                                        overflowExpanded = false
                                        onEvent(BrowserEvent.OpenBookmarksDrawer)
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun extractDisplayHost(rawUrl: String): String {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return ""
    return runCatching {
        URI(trimmed).host?.takeIf { it.isNotBlank() }
    }.getOrNull() ?: trimmed
}
