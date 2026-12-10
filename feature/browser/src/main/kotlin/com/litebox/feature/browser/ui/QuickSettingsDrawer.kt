package com.litebox.feature.browser.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.litebox.core.model.CoreWebViewSettings
import com.litebox.core.model.DayNightMode
import com.litebox.core.ui.sandbox.SandboxBadge
import com.litebox.feature.browser.BrowserEvent
import com.litebox.feature.browser.BrowserUiState
import com.litebox.feature.browser.BrowserViewModel
import com.litebox.feature.browser.R
import kotlin.math.roundToInt
import com.litebox.core.ui.R as CoreUiR

private const val TEXT_ZOOM_SLIDER_STEPS: Int = 19

/**
 * End-drawer Quick Settings panel offering live page toggles, 3-way Dark Mode, 50%..250% text zoom slider,
 * Sandbox selector, browser actions, and collapsible UserScripts section (non-Incognito only).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun QuickSettingsDrawer(
    state: BrowserUiState,
    onEvent: (BrowserEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    var userscriptsExpanded by rememberSaveable { mutableStateOf(true) }
    val isDesktopMode = state.settings.userAgent == CoreWebViewSettings.USER_AGENT_DESKTOP
    val showReaderAction = state.readerReadyArticle != null || state.isCurrentUrlReaderEligible
    val showInstallUserScript = !state.isIncognito && state.pendingInstallUserScriptUrl != null
    val showUserScriptsSection = !state.isIncognito && state.userscriptsVisible

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
            contentPadding = PaddingValues(vertical = 12.dp),
        ) {
            item(key = "header") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.quick_settings_title),
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.semantics { heading() },
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilledTonalButton(
                            onClick = { onEvent(BrowserEvent.OpenLiteAppSettings) },
                            enabled = state.canPersistSettings,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.lite_app_settings),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        OutlinedButton(
                            onClick = { onEvent(BrowserEvent.OpenMoreSettings) },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.more_settings),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            item(key = "display_divider") {
                HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
            }

            item(key = "display_heading") {
                DrawerSectionHeading(title = stringResource(R.string.quick_settings_display_section))
            }

            item(key = "toggle_frameless") {
                QuickSwitchRow(
                    label = stringResource(R.string.quick_toggle_frameless),
                    iconRes = CoreUiR.drawable.ic_litebox_fullscreen,
                    checked = state.settings.frameless,
                    onCheckedChange = { onEvent(BrowserEvent.SetFrameless(it)) },
                )
            }

            item(key = "toggle_fullscreen") {
                QuickSwitchRow(
                    label = stringResource(R.string.quick_toggle_fullscreen),
                    iconRes = CoreUiR.drawable.ic_litebox_fullscreen,
                    checked = state.settings.fullScreen,
                    onCheckedChange = { onEvent(BrowserEvent.SetFullScreen(it)) },
                )
            }

            item(key = "dark_mode_3way") {
                DarkModeThreeWayRow(
                    selectedMode = state.settings.dayNightMode,
                    onCycle = { onEvent(BrowserEvent.CycleDayNightMode) },
                    onSelectMode = { onEvent(BrowserEvent.SetDayNightMode(it)) },
                )
            }

            item(key = "toggle_content_blocker") {
                QuickSwitchRow(
                    label = stringResource(R.string.quick_toggle_content_blocker),
                    iconRes = CoreUiR.drawable.ic_litebox_shield,
                    checked = state.settings.blockMalware,
                    onCheckedChange = { onEvent(BrowserEvent.SetBlockMalware(it)) },
                )
            }

            item(key = "toggle_block_popups") {
                QuickSwitchRow(
                    label = stringResource(R.string.quick_toggle_block_popups),
                    iconRes = CoreUiR.drawable.ic_litebox_lock,
                    checked = state.settings.blockPopups,
                    onCheckedChange = { onEvent(BrowserEvent.SetBlockPopups(it)) },
                )
            }

            item(key = "toggle_desktop_mode") {
                QuickSwitchRow(
                    label = stringResource(R.string.quick_toggle_desktop_mode),
                    iconRes = CoreUiR.drawable.ic_litebox_open_in_browser,
                    checked = isDesktopMode,
                    onCheckedChange = { onEvent(BrowserEvent.SetDesktopMode(it)) },
                )
            }

            item(key = "text_zoom_slider") {
                val zoomLabel = stringResource(R.string.quick_text_zoom)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = zoomLabel,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = stringResource(R.string.reader_text_zoom_percent, state.settings.textZoom),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                    Slider(
                        value = state.settings.textZoom.toFloat()
                            .coerceIn(BrowserViewModel.MIN_TEXT_ZOOM.toFloat(), BrowserViewModel.MAX_TEXT_ZOOM.toFloat()),
                        onValueChange = { rawValue ->
                            val snapped = ((rawValue / 10f).roundToInt() * 10)
                                .coerceIn(BrowserViewModel.MIN_TEXT_ZOOM, BrowserViewModel.MAX_TEXT_ZOOM)
                            if (snapped != state.settings.textZoom) {
                                onEvent(BrowserEvent.SetTextZoom(snapped))
                            }
                        },
                        valueRange = BrowserViewModel.MIN_TEXT_ZOOM.toFloat()..BrowserViewModel.MAX_TEXT_ZOOM.toFloat(),
                        steps = TEXT_ZOOM_SLIDER_STEPS,
                        modifier = Modifier.semantics { contentDescription = zoomLabel },
                    )
                }
            }

            if (state.hasSavedLiteApp) {
                item(key = "sandbox_selector") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable { onEvent(BrowserEvent.OpenSandboxPicker) }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            painter = painterResource(CoreUiR.drawable.ic_litebox_swap_sandbox),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(22.dp),
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = stringResource(R.string.quick_sandbox_label),
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.weight(1f),
                        )
                        SandboxBadge(
                            sandbox = state.sandbox,
                            customLabel = state.sandboxLabels[state.sandbox],
                        )
                    }
                }
            }

            item(key = "actions_divider") {
                HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
            }

            item(key = "actions_heading") {
                DrawerSectionHeading(title = stringResource(R.string.quick_settings_actions_section))
            }

            item(key = "action_share") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clickable { onEvent(BrowserEvent.ShareCurrentPage) }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Share,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = stringResource(R.string.action_share),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            item(key = "action_copy_url") {
                QuickActionRow(
                    label = stringResource(R.string.action_copy_url),
                    iconRes = CoreUiR.drawable.ic_litebox_copy,
                    onClick = { onEvent(BrowserEvent.CopyCurrentUrl) },
                )
            }

            if (state.hasSavedLiteApp && !state.isIncognito) {
                item(key = "action_add_home") {
                    QuickActionRow(
                        label = stringResource(R.string.action_add_to_home_screen),
                        iconRes = CoreUiR.drawable.ic_litebox_add_home,
                        onClick = { onEvent(BrowserEvent.AddToHomeScreen) },
                    )
                }
            }

            item(key = "action_find_in_page") {
                QuickActionRow(
                    label = stringResource(R.string.find_in_page),
                    iconRes = CoreUiR.drawable.ic_litebox_find_in_page,
                    onClick = { onEvent(BrowserEvent.OpenFindInPage) },
                )
            }

            if (state.searchEndpoint != null) {
                item(key = "action_search") {
                    QuickActionRow(
                        label = stringResource(R.string.action_search),
                        iconRes = CoreUiR.drawable.ic_litebox_search,
                        onClick = { onEvent(BrowserEvent.OpenSearchPrompt) },
                    )
                }
            }

            if (showReaderAction) {
                item(key = "action_reader_mode") {
                    QuickActionRow(
                        label = stringResource(R.string.browser_reader_mode),
                        iconRes = CoreUiR.drawable.ic_litebox_reader,
                        onClick = { onEvent(BrowserEvent.OpenReaderMode) },
                    )
                }
            }

            item(key = "action_open_in_browser") {
                QuickActionRow(
                    label = stringResource(R.string.action_open_in_browser),
                    iconRes = CoreUiR.drawable.ic_litebox_open_in_browser,
                    onClick = { onEvent(BrowserEvent.OpenCurrentInBrowser) },
                )
            }

            item(key = "action_print") {
                QuickActionRow(
                    label = stringResource(R.string.action_print),
                    iconRes = CoreUiR.drawable.ic_litebox_print,
                    onClick = { onEvent(BrowserEvent.PrintCurrentPage) },
                )
            }

            if (showInstallUserScript) {
                item(key = "action_install_userscript") {
                    QuickActionRow(
                        label = stringResource(R.string.action_install_userscript),
                        iconRes = CoreUiR.drawable.ic_litebox_code,
                        onClick = { onEvent(BrowserEvent.PromptInstallPendingUserScript) },
                    )
                }
            }

            if (showUserScriptsSection) {
                item(key = "userscripts_divider") {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                }

                item(key = "userscripts_header") {
                    val toggleDesc = stringResource(
                        if (userscriptsExpanded) R.string.userscripts_collapse else R.string.userscripts_expand,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable(
                                onClickLabel = toggleDesc,
                                onClick = { userscriptsExpanded = !userscriptsExpanded },
                            )
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.userscripts_section_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .weight(1f)
                                .semantics { heading() },
                        )
                        Icon(
                            painter = painterResource(
                                if (userscriptsExpanded) {
                                    CoreUiR.drawable.ic_litebox_chevron_up
                                } else {
                                    CoreUiR.drawable.ic_litebox_chevron_down
                                },
                            ),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                if (userscriptsExpanded) {
                    if (state.matchingPageScripts.isEmpty()) {
                        item(key = "userscripts_empty") {
                            Text(
                                text = stringResource(R.string.userscripts_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                        }
                    } else {
                        items(
                            items = state.matchingPageScripts,
                            key = { "userscript_${it.fileName}" },
                        ) { stored ->
                            val isAttached = stored.fileName in state.attachedScriptFiles
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = isAttached,
                                        enabled = state.canPersistSettings,
                                        role = Role.Switch,
                                        onValueChange = { attach ->
                                            onEvent(BrowserEvent.ToggleUserScriptAttached(stored.fileName, attach))
                                        },
                                    )
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    painter = painterResource(CoreUiR.drawable.ic_litebox_code),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stored.record.displayName.ifBlank { stored.fileName },
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = stored.fileName,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Switch(
                                    checked = isAttached,
                                    onCheckedChange = null,
                                    enabled = state.canPersistSettings,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DrawerSectionHeading(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics { heading() },
    )
}

@Composable
private fun QuickSwitchRow(
    label: String,
    @DrawableRes iconRes: Int,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = null,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DarkModeThreeWayRow(
    selectedMode: DayNightMode,
    onCycle: () -> Unit,
    onSelectMode: (DayNightMode) -> Unit,
) {
    val groupLabel = stringResource(R.string.quick_toggle_dark_mode)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(onClick = onCycle)
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(CoreUiR.drawable.ic_litebox_dark_mode),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = groupLabel,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(modeLabelRes(selectedMode)),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }

        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup()
                .semantics { contentDescription = groupLabel },
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (mode in DayNightMode.entries) {
                val isSelected = mode == selectedMode
                val chipShape = RoundedCornerShape(12.dp)
                Surface(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clip(chipShape)
                        .selectable(
                            selected = isSelected,
                            role = Role.RadioButton,
                            onClick = { onSelectMode(mode) },
                        )
                        .semantics { selected = isSelected },
                    shape = chipShape,
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.surface
                    },
                    contentColor = if (isSelected) {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    border = BorderStroke(
                        width = if (isSelected) 2.dp else 1.dp,
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.outlineVariant
                        },
                    ),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (isSelected) {
                            Icon(
                                painter = painterResource(CoreUiR.drawable.ic_litebox_check),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        Text(
                            text = stringResource(modeLabelRes(mode)),
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickActionRow(
    label: String,
    @DrawableRes iconRes: Int,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f),
        )
    }
}

private fun modeLabelRes(mode: DayNightMode): Int = when (mode) {
    DayNightMode.DAY -> R.string.day_night_mode_day
    DayNightMode.NIGHT -> R.string.day_night_mode_night
    DayNightMode.SYSTEM -> R.string.day_night_mode_system
}
