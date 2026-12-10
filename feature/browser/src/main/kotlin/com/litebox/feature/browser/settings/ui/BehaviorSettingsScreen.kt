package com.litebox.feature.browser.settings.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.litebox.core.model.OpenLinksMode
import com.litebox.feature.browser.R
import com.litebox.feature.browser.navigation.BrowserRoute
import com.litebox.feature.browser.settings.LiteAppSettingsEvent
import com.litebox.feature.browser.settings.LiteAppSettingsUiState
import com.litebox.core.ui.R as CoreUiR

/** Per-Lite-App behavior settings controlling display, web content flags, external links, and UA shortcut. */
@Composable
fun BehaviorSettingsScreen(
    state: LiteAppSettingsUiState,
    onBack: () -> Unit,
    onNavigateSettings: (BrowserRoute) -> Unit,
    onEvent: (LiteAppSettingsEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val uaSummary = SettingsUiPolicy.userAgentSummaryLabel(
        userAgentSetting = state.settings.userAgent,
        presets = state.userAgentPresets,
    ).asString()

    SettingsScaffold(
        title = stringResource(R.string.settings_behavior_title),
        state = state,
        onBack = onBack,
        modifier = modifier,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "display_interaction") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingsSectionHeader(title = stringResource(R.string.settings_behavior_display_section))
                    SettingsGroupCard {
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_behavior_full_screen),
                            subtitle = stringResource(R.string.settings_behavior_full_screen_desc),
                            iconRes = CoreUiR.drawable.ic_litebox_fullscreen,
                            checked = state.settings.fullScreen,
                            onCheckedChange = { onEvent(LiteAppSettingsEvent.SetFullScreen(it)) },
                        )
                        HorizontalDivider()
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_behavior_frameless),
                            subtitle = stringResource(R.string.settings_behavior_frameless_desc),
                            iconRes = CoreUiR.drawable.ic_litebox_fullscreen,
                            checked = state.settings.frameless,
                            onCheckedChange = { onEvent(LiteAppSettingsEvent.SetFrameless(it)) },
                        )
                        HorizontalDivider()
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_behavior_pull_to_refresh),
                            subtitle = stringResource(R.string.settings_behavior_pull_to_refresh_desc),
                            iconRes = CoreUiR.drawable.ic_litebox_refresh,
                            checked = state.settings.pullToRefresh,
                            onCheckedChange = { onEvent(LiteAppSettingsEvent.SetPullToRefresh(it)) },
                        )
                    }
                }
            }

            item(key = "web_content") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingsSectionHeader(title = stringResource(R.string.settings_behavior_content_section))
                    SettingsGroupCard {
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_behavior_javascript),
                            subtitle = stringResource(R.string.settings_behavior_javascript_desc),
                            iconRes = CoreUiR.drawable.ic_litebox_code,
                            checked = state.settings.javascript,
                            onCheckedChange = { onEvent(LiteAppSettingsEvent.SetJavaScript(it)) },
                        )
                        HorizontalDivider()
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_behavior_load_images),
                            subtitle = stringResource(R.string.settings_behavior_load_images_desc),
                            iconRes = CoreUiR.drawable.ic_litebox_image,
                            checked = state.settings.loadImages,
                            onCheckedChange = { onEvent(LiteAppSettingsEvent.SetLoadImages(it)) },
                        )
                        HorizontalDivider()
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_behavior_save_data),
                            subtitle = stringResource(R.string.settings_behavior_save_data_desc),
                            iconRes = CoreUiR.drawable.ic_litebox_download,
                            checked = state.settings.saveData,
                            onCheckedChange = { onEvent(LiteAppSettingsEvent.SetSaveData(it)) },
                        )
                    }
                }
            }

            item(key = "external_links_policy") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingsSectionHeader(title = stringResource(R.string.settings_behavior_links_section))
                    SettingsGroupCard {
                        Column(modifier = Modifier.selectableGroup()) {
                            OpenLinksMode.entries.forEachIndexed { index, mode ->
                                if (index > 0) {
                                    HorizontalDivider()
                                }
                                SettingsRadioOptionRow(
                                    title = stringResource(SettingsUiPolicy.openLinksModeLabelRes(mode)),
                                    subtitle = stringResource(SettingsUiPolicy.openLinksModeDescriptionRes(mode)),
                                    selected = state.settings.openLinks == mode,
                                    onClick = { onEvent(LiteAppSettingsEvent.SetOpenLinksMode(mode)) },
                                )
                            }
                        }
                        HorizontalDivider()
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_behavior_allow_app_launches),
                            subtitle = stringResource(R.string.settings_behavior_allow_app_launches_desc),
                            iconRes = CoreUiR.drawable.ic_litebox_open_in_browser,
                            checked = state.settings.allowAppLaunches,
                            onCheckedChange = { onEvent(LiteAppSettingsEvent.SetAllowAppLaunches(it)) },
                        )
                        HorizontalDivider()
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_behavior_allow_app_installs),
                            subtitle = stringResource(R.string.settings_behavior_allow_app_installs_desc),
                            iconRes = CoreUiR.drawable.ic_litebox_download,
                            checked = state.settings.allowAppInstalls,
                            onCheckedChange = { onEvent(LiteAppSettingsEvent.SetAllowAppInstalls(it)) },
                        )
                    }
                }
            }

            item(key = "user_agent_shortcut") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingsSectionHeader(title = stringResource(R.string.settings_behavior_user_agent_section))
                    SettingsGroupCard {
                        SettingsNavigationRow(
                            title = stringResource(R.string.settings_nav_user_agent),
                            summary = uaSummary,
                            iconRes = CoreUiR.drawable.ic_litebox_devices,
                            onClick = { onNavigateSettings(BrowserRoute.UserAgentSettings) },
                        )
                    }
                }
            }
        }
    }
}
