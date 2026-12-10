package com.litebox.feature.admin.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.litebox.core.model.Sandbox
import com.litebox.core.ui.sandbox.SandboxBadge
import com.litebox.feature.admin.R
import com.litebox.feature.admin.settings.GlobalSettingsEvent
import com.litebox.feature.admin.settings.GlobalSettingsUiState
import com.litebox.feature.admin.settings.SandboxItemUi
import com.litebox.core.ui.R as CoreUiR

/** Lists all 22 isolation sandboxes with active task controls, rename (20 colored), and clear storage (21 persistent). */
@Composable
fun SandboxSettingsScreen(
    state: GlobalSettingsUiState,
    onBack: () -> Unit,
    onEvent: (GlobalSettingsEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            AdminTopBar(
                title = stringResource(R.string.admin_sandboxes_title),
                onBack = onBack,
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            if (state.isLoadingSandboxes) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(key = "active_tasks_summary") {
                    ActiveTasksSummaryCard(
                        totalActiveTasks = state.totalActiveBrowserTasks,
                        onCloseAll = { onEvent(GlobalSettingsEvent.CloseAllBrowserTasks) },
                    )
                }

                items(
                    items = state.sandboxes,
                    key = { it.sandbox.name },
                ) { item ->
                    SandboxRowCard(
                        item = item,
                        onRename = { onEvent(GlobalSettingsEvent.OpenRenameSandbox(item.sandbox)) },
                        onCloseTasks = { onEvent(GlobalSettingsEvent.CloseSandboxTasks(item.sandbox)) },
                        onClearStorage = { onEvent(GlobalSettingsEvent.RequestClearSandboxStorage(item.sandbox)) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ActiveTasksSummaryCard(
    totalActiveTasks: Int,
    onCloseAll: () -> Unit,
) {
    AdminGroupCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.admin_sandboxes_summary_heading),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = if (totalActiveTasks > 0) {
                    pluralStringResource(R.plurals.admin_active_tasks_count, totalActiveTasks, totalActiveTasks)
                } else {
                    stringResource(R.string.admin_sandboxes_no_active_tasks)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            FilledTonalButton(
                onClick = onCloseAll,
                enabled = totalActiveTasks > 0,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(R.string.admin_sandboxes_close_all_tasks))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SandboxRowCard(
    item: SandboxItemUi,
    onRename: () -> Unit,
    onCloseTasks: () -> Unit,
    onClearStorage: () -> Unit,
) {
    val processSuffix = if (item.sandbox.suffix.isEmpty()) ":main" else ":${item.sandbox.suffix}"
    val isIncognito = item.sandbox == Sandbox.INCOGNITO
    val isRenameable = item.sandbox.colorName != null

    AdminGroupCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                SandboxBadge(
                    sandbox = item.sandbox,
                    customLabel = item.customLabel,
                )
                Text(
                    text = stringResource(R.string.admin_sandboxes_process_suffix, processSuffix),
                    style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = pluralStringResource(
                        R.plurals.admin_sandbox_assigned_apps,
                        item.assignedLiteAppCount,
                        item.assignedLiteAppCount,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = pluralStringResource(
                        R.plurals.admin_active_tasks_count,
                        item.activeTaskCount,
                        item.activeTaskCount,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (item.activeTaskCount > 0) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }

            if (isIncognito) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            painter = painterResource(CoreUiR.drawable.ic_litebox_incognito),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = stringResource(R.string.admin_sandboxes_incognito_note),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            } else {
                val storageText = item.storageBytes?.let { bytes ->
                    stringResource(R.string.admin_sandboxes_storage_size, formatByteSize(bytes))
                } ?: stringResource(R.string.admin_sandboxes_storage_calculating)
                Text(
                    text = storageText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (item.isClearing) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isRenameable) {
                    OutlinedButton(
                        onClick = onRename,
                        enabled = !item.isClearing,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Icon(
                            painter = painterResource(CoreUiR.drawable.ic_litebox_edit),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(text = stringResource(R.string.admin_action_rename))
                    }
                }

                if (item.activeTaskCount > 0) {
                    OutlinedButton(
                        onClick = onCloseTasks,
                        enabled = !item.isClearing,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_sandboxes_close_tasks))
                    }
                }

                if (!isIncognito) {
                    OutlinedButton(
                        onClick = onClearStorage,
                        enabled = !item.isClearing,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Icon(
                            painter = painterResource(CoreUiR.drawable.ic_litebox_cleaning),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(
                                if (item.isClearing) {
                                    R.string.admin_sandboxes_clearing
                                } else {
                                    R.string.admin_sandboxes_clear_storage
                                },
                            ),
                        )
                    }
                }
            }
        }
    }
}
