package com.litebox.feature.browser.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.litebox.core.model.Endpoint
import com.litebox.core.model.Sandbox
import com.litebox.core.ui.icons.LiteAppIconAvatar
import com.litebox.core.ui.sandbox.SandboxBadge
import com.litebox.feature.browser.BrowserEvent
import com.litebox.feature.browser.BrowserUiState
import com.litebox.feature.browser.R
import java.net.URI
import com.litebox.core.ui.R as CoreUiR

/** Start-drawer UI displaying Lite-App header, Bookmark action, and persisted bookmarks list. */
@Composable
fun BookmarksDrawer(
    state: BrowserUiState,
    onEvent: (BrowserEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val startHost = remember(state.startUrl) {
        extractStartHost(state.startUrl.orEmpty())
    }
    val canBookmarkCurrentPage = !state.isIncognito &&
        state.hasSavedLiteApp &&
        isHttpOrHttpsUrl(state.displayedUrl)
    val canEditBookmarks = !state.isIncognito && state.hasSavedLiteApp
    val displayAppName = state.liteAppName.trim().ifEmpty {
        stringResource(R.string.browser_default_lite_app)
    }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    LiteAppIconAvatar(
                        name = displayAppName,
                        themeColorHex = state.themeColorHex,
                        iconFile = state.iconFile,
                        size = 96.dp,
                        iconVersion = state.iconVersion,
                    )
                    Text(
                        text = displayAppName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (startHost.isNotEmpty()) {
                        Text(
                            text = startHost,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    val badgeSandbox = when {
                        state.sandbox != Sandbox.DEFAULT -> state.sandbox
                        state.isIncognito -> Sandbox.INCOGNITO
                        else -> null
                    }
                    if (badgeSandbox != null) {
                        SandboxBadge(
                            sandbox = badgeSandbox,
                            customLabel = state.sandboxLabels[badgeSandbox],
                        )
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilledTonalButton(
                    onClick = { onEvent(BrowserEvent.PromptAddBookmark) },
                    enabled = canBookmarkCurrentPage,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Icon(
                        painter = painterResource(CoreUiR.drawable.ic_litebox_bookmark_add),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.bookmark_this_page),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (state.isIncognito && state.hasSavedLiteApp) {
                    Text(
                        text = stringResource(R.string.toast_bookmark_incognito_disabled),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }

            HorizontalDivider()

            Text(
                text = stringResource(R.string.bookmarks_drawer_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp)
                    .semantics { heading() },
            )

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                if (state.bookmarks.isEmpty()) {
                    item(key = "bookmarks_empty") {
                        Text(
                            text = stringResource(R.string.bookmarks_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 16.dp),
                        )
                    }
                } else {
                    items(
                        items = state.bookmarks,
                        key = { it.id },
                    ) { endpoint ->
                        BookmarkItemRow(
                            endpoint = endpoint,
                            canDelete = canEditBookmarks,
                            onOpen = { onEvent(BrowserEvent.OpenBookmark(endpoint.url)) },
                            onDelete = { onEvent(BrowserEvent.DeleteBookmark(endpoint.id)) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BookmarkItemRow(
    endpoint: Endpoint,
    canDelete: Boolean,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(onClick = onOpen)
            .padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(CoreUiR.drawable.ic_litebox_bookmarks),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = endpoint.name.ifBlank { endpoint.url },
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = endpoint.url,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (canDelete) {
            IconButton(
                onClick = onDelete,
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Delete,
                    contentDescription = stringResource(R.string.bookmark_delete),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private fun extractStartHost(rawUrl: String): String {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return ""
    return runCatching {
        URI(trimmed).host?.takeIf { it.isNotBlank() }
    }.getOrNull() ?: trimmed
}

private fun isHttpOrHttpsUrl(url: String): Boolean {
    val trimmed = url.trim()
    return trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
}
