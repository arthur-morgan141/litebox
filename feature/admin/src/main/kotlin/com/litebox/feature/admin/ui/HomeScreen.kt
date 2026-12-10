package com.litebox.feature.admin.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.litebox.core.model.LiteAppsSortOrder
import com.litebox.core.model.LiteAppsViewMode
import com.litebox.core.ui.icons.LiteAppIconAvatar
import com.litebox.core.ui.sandbox.SandboxBadge
import com.litebox.feature.admin.R
import com.litebox.feature.admin.home.AdminHomeEvent
import com.litebox.feature.admin.home.AdminHomeUiState
import com.litebox.feature.admin.home.HomeLiteAppItemUi
import com.litebox.core.ui.R as CoreUiR

/** Launcher Home screen showing saved Lite-Apps, tag filters, search, sort/view/reorder controls, and active sandboxes pill. */
@Composable
fun HomeScreen(
    state: AdminHomeUiState,
    onEvent: (AdminHomeEvent) -> Unit,
    onOpenLibrary: () -> Unit,
    onOpenSettings: () -> Unit,
    onCreateLiteApp: () -> Unit,
    onOpenSandboxes: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            AdminTopBar(
                title = stringResource(R.string.admin_home_title),
                actions = {
                    IconButton(
                        onClick = onOpenLibrary,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            painter = painterResource(CoreUiR.drawable.ic_litebox_library),
                            contentDescription = stringResource(R.string.admin_home_library_cd),
                        )
                    }
                    IconButton(
                        onClick = onOpenSettings,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            painter = painterResource(CoreUiR.drawable.ic_litebox_settings),
                            contentDescription = stringResource(R.string.admin_home_settings_cd),
                        )
                    }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = onCreateLiteApp) {
                Icon(
                    painter = painterResource(CoreUiR.drawable.ic_litebox_add),
                    contentDescription = stringResource(R.string.admin_home_create_lite_app_cd),
                )
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                if (state.isLoading) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                HomeFilterAndControlsHeader(
                    state = state,
                    onEvent = onEvent,
                )

                val bottomClearing = if (state.activeBrowserTaskCount > 0) 96.dp else 88.dp
                when {
                    !state.isLoading && state.allItems.isEmpty() -> {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(16.dp),
                        ) {
                            AdminEmptyStateCard(
                                iconRes = CoreUiR.drawable.ic_litebox_empty_app,
                                title = stringResource(R.string.admin_home_empty_title),
                                body = stringResource(R.string.admin_home_empty_body),
                                actions = {
                                    HomeEmptyActions(
                                        onCreateLiteApp = onCreateLiteApp,
                                        onOpenLibrary = onOpenLibrary,
                                    )
                                },
                            )
                        }
                    }

                    !state.isLoading && state.visibleItems.isEmpty() -> {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(16.dp),
                        ) {
                            AdminEmptyStateCard(
                                iconRes = CoreUiR.drawable.ic_litebox_search,
                                title = stringResource(R.string.admin_home_filtered_empty_title),
                                body = stringResource(R.string.admin_home_filtered_empty_body),
                                actions = {
                                    OutlinedButton(
                                        onClick = {
                                            onEvent(AdminHomeEvent.UpdateSearchQuery(""))
                                            onEvent(AdminHomeEvent.SelectTagFilter(null))
                                        },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) {
                                        Text(text = stringResource(R.string.admin_action_clear_filters))
                                    }
                                },
                            )
                        }
                    }

                    state.viewMode == LiteAppsViewMode.GRID -> {
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(minSize = 100.dp),
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            contentPadding = PaddingValues(
                                start = 16.dp,
                                end = 16.dp,
                                top = 8.dp,
                                bottom = bottomClearing,
                            ),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            itemsIndexed(
                                items = state.visibleItems,
                                key = { _, item -> item.liteApp.key },
                            ) { index, item ->
                                HomeGridLiteAppCard(
                                    item = item,
                                    isReorderMode = state.isReorderMode,
                                    isAtFirst = index == 0,
                                    isAtLast = index == state.visibleItems.lastIndex,
                                    onEvent = onEvent,
                                )
                            }
                        }
                    }

                    else -> {
                        LazyColumn(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            contentPadding = PaddingValues(
                                start = 16.dp,
                                end = 16.dp,
                                top = 8.dp,
                                bottom = bottomClearing,
                            ),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            itemsIndexed(
                                items = state.visibleItems,
                                key = { _, item -> item.liteApp.key },
                            ) { index, item ->
                                HomeListLiteAppCard(
                                    item = item,
                                    isReorderMode = state.isReorderMode,
                                    isAtFirst = index == 0,
                                    isAtLast = index == state.visibleItems.lastIndex,
                                    onEvent = onEvent,
                                )
                            }
                        }
                    }
                }
            }

            if (state.activeBrowserTaskCount > 0) {
                ActiveSandboxesPill(
                    activeCount = state.activeBrowserTaskCount,
                    onOpenSandboxes = onOpenSandboxes,
                    onCloseAll = { onEvent(AdminHomeEvent.CloseAllActiveTasks) },
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 16.dp, end = 88.dp, bottom = 16.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HomeFilterAndControlsHeader(
    state: AdminHomeUiState,
    onEvent: (AdminHomeEvent) -> Unit,
) {
    var sortMenuExpanded by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AdminSearchField(
            query = state.searchQuery,
            onQueryChange = { onEvent(AdminHomeEvent.UpdateSearchQuery(it)) },
            label = stringResource(R.string.admin_home_search_label),
            placeholder = stringResource(R.string.admin_home_search_placeholder),
        )

        if (state.tags.isNotEmpty()) {
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "tag_all") {
                    FilterChip(
                        selected = state.selectedTagId == null,
                        onClick = { onEvent(AdminHomeEvent.SelectTagFilter(null)) },
                        label = { Text(text = stringResource(R.string.admin_home_tag_all)) },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    )
                }
                items(
                    items = state.tags,
                    key = { it.tag.id },
                ) { summary ->
                    val isSelected = state.selectedTagId == summary.tag.id
                    FilterChip(
                        selected = isSelected,
                        onClick = {
                            onEvent(AdminHomeEvent.SelectTagFilter(if (isSelected) null else summary.tag.id))
                        },
                        label = {
                            Text(
                                text = stringResource(
                                    R.string.admin_home_tag_chip_label,
                                    summary.tag.name,
                                    summary.liteAppCount,
                                ),
                            )
                        },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    )
                }
            }
        }

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val isGrid = state.viewMode == LiteAppsViewMode.GRID
            OutlinedButton(
                onClick = { onEvent(AdminHomeEvent.ToggleViewMode) },
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Icon(
                    painter = painterResource(
                        if (isGrid) CoreUiR.drawable.ic_litebox_list_view else CoreUiR.drawable.ic_litebox_grid_view,
                    ),
                    contentDescription = stringResource(
                        if (isGrid) R.string.admin_home_switch_to_list_cd else R.string.admin_home_switch_to_grid_cd,
                    ),
                    modifier = Modifier.size(18.dp),
                )
            }

            Box {
                val sortLabel = stringResource(sortOrderLabelRes(state.sortOrder))
                OutlinedButton(
                    onClick = { sortMenuExpanded = true },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Icon(
                        painter = painterResource(CoreUiR.drawable.ic_litebox_sort),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(text = stringResource(R.string.admin_home_sort_button, sortLabel))
                }

                DropdownMenu(
                    expanded = sortMenuExpanded,
                    onDismissRequest = { sortMenuExpanded = false },
                ) {
                    for (order in LiteAppsSortOrder.entries) {
                        val isSelected = state.sortOrder == order
                        DropdownMenuItem(
                            text = { Text(text = stringResource(sortOrderLabelRes(order))) },
                            trailingIcon = if (isSelected) {
                                {
                                    Icon(
                                        painter = painterResource(CoreUiR.drawable.ic_litebox_check),
                                        contentDescription = stringResource(CoreUiR.string.selected),
                                    )
                                }
                            } else {
                                null
                            },
                            onClick = {
                                sortMenuExpanded = false
                                onEvent(AdminHomeEvent.SelectSortOrder(order))
                            },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .semantics { selected = isSelected },
                        )
                    }
                }
            }

            FilterChip(
                selected = state.isReorderMode,
                enabled = state.canReorder,
                onClick = { onEvent(AdminHomeEvent.ToggleReorderMode) },
                leadingIcon = {
                    Icon(
                        painter = painterResource(CoreUiR.drawable.ic_litebox_reorder),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                },
                label = {
                    Text(
                        text = stringResource(
                            if (state.isReorderMode) R.string.admin_home_reorder_done else R.string.admin_home_reorder_button,
                        ),
                    )
                },
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
            )
        }
    }
}

@Composable
private fun HomeGridLiteAppCard(
    item: HomeLiteAppItemUi,
    isReorderMode: Boolean,
    isAtFirst: Boolean,
    isAtLast: Boolean,
    onEvent: (AdminHomeEvent) -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .clickable(
                        role = Role.Button,
                        onClick = { onEvent(AdminHomeEvent.OpenLiteApp(item.liteApp.key)) },
                    )
                    .padding(start = 8.dp, end = 8.dp, top = 12.dp, bottom = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                LiteAppIconAvatar(
                    name = item.liteApp.name,
                    themeColorHex = item.liteApp.themeColorHex,
                    iconFile = item.iconFile,
                    size = 48.dp,
                    iconVersion = item.iconVersion,
                )
                Text(
                    text = item.liteApp.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                SandboxBadge(
                    sandbox = item.sandbox,
                    customLabel = item.sandboxLabel,
                )
            }

            if (isReorderMode) {
                AdminReorderButtons(
                    itemLabel = item.liteApp.name,
                    isAtFirst = isAtFirst,
                    isAtLast = isAtLast,
                    onMoveUp = { onEvent(AdminHomeEvent.MoveLiteApp(item.liteApp.key, moveUp = true)) },
                    onMoveDown = { onEvent(AdminHomeEvent.MoveLiteApp(item.liteApp.key, moveUp = false)) },
                )
            } else {
                IconButton(
                    onClick = { onEvent(AdminHomeEvent.OpenLiteAppActions(item.liteApp.key)) },
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                ) {
                    Icon(
                        painter = painterResource(CoreUiR.drawable.ic_litebox_more_vert),
                        contentDescription = stringResource(R.string.admin_home_more_actions_cd, item.liteApp.name),
                    )
                }
            }
        }
    }
}

@Composable
private fun HomeListLiteAppCard(
    item: HomeLiteAppItemUi,
    isReorderMode: Boolean,
    isAtFirst: Boolean,
    isAtLast: Boolean,
    onEvent: (AdminHomeEvent) -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 64.dp)
                    .clip(shape)
                    .clickable(
                        role = Role.Button,
                        onClick = { onEvent(AdminHomeEvent.OpenLiteApp(item.liteApp.key)) },
                    )
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                LiteAppIconAvatar(
                    name = item.liteApp.name,
                    themeColorHex = item.liteApp.themeColorHex,
                    iconFile = item.iconFile,
                    size = 48.dp,
                    iconVersion = item.iconVersion,
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = item.liteApp.name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = item.liteApp.startUrl,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    SandboxBadge(
                        sandbox = item.sandbox,
                        customLabel = item.sandboxLabel,
                    )
                }
            }

            if (isReorderMode) {
                AdminReorderButtons(
                    itemLabel = item.liteApp.name,
                    isAtFirst = isAtFirst,
                    isAtLast = isAtLast,
                    onMoveUp = { onEvent(AdminHomeEvent.MoveLiteApp(item.liteApp.key, moveUp = true)) },
                    onMoveDown = { onEvent(AdminHomeEvent.MoveLiteApp(item.liteApp.key, moveUp = false)) },
                    modifier = Modifier.padding(end = 4.dp),
                )
            } else {
                IconButton(
                    onClick = { onEvent(AdminHomeEvent.OpenLiteAppActions(item.liteApp.key)) },
                    modifier = Modifier
                        .padding(end = 4.dp)
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                ) {
                    Icon(
                        painter = painterResource(CoreUiR.drawable.ic_litebox_more_vert),
                        contentDescription = stringResource(R.string.admin_home_more_actions_cd, item.liteApp.name),
                    )
                }
            }
        }
    }
}

@Composable
private fun ActiveSandboxesPill(
    activeCount: Int,
    onOpenSandboxes: () -> Unit,
    onCloseAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val pillShape = RoundedCornerShape(50)
    Surface(
        modifier = modifier,
        shape = pillShape,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        tonalElevation = 4.dp,
        shadowElevation = 4.dp,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp))
                    .clickable(role = Role.Button, onClick = onOpenSandboxes)
                    .padding(start = 14.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    painter = painterResource(CoreUiR.drawable.ic_litebox_sandbox_circle),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = pluralStringResource(
                        R.plurals.admin_active_tasks_count,
                        activeCount,
                        activeCount,
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            TextButton(
                onClick = onCloseAll,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .padding(end = 4.dp),
            ) {
                Text(text = stringResource(R.string.admin_home_close_all_tasks))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HomeEmptyActions(
    onCreateLiteApp: () -> Unit,
    onOpenLibrary: () -> Unit,
) {
    Spacer(modifier = Modifier.height(4.dp))
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(
            onClick = onCreateLiteApp,
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            Text(text = stringResource(R.string.admin_home_empty_create))
        }
        OutlinedButton(
            onClick = onOpenLibrary,
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            Text(text = stringResource(R.string.admin_home_empty_library))
        }
    }
}

@StringRes
private fun sortOrderLabelRes(order: LiteAppsSortOrder): Int = when (order) {
    LiteAppsSortOrder.MANUAL -> R.string.admin_home_sort_manual
    LiteAppsSortOrder.ALPHABETICAL -> R.string.admin_home_sort_alphabetical
    LiteAppsSortOrder.SANDBOX -> R.string.admin_home_sort_sandbox
}
