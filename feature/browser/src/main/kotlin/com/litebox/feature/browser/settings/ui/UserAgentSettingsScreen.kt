package com.litebox.feature.browser.settings.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.litebox.core.model.CoreWebViewSettings
import com.litebox.core.model.UserAgentPreset
import com.litebox.core.model.UserAgentSource
import com.litebox.feature.browser.R
import com.litebox.feature.browser.settings.LiteAppSettingsEvent
import com.litebox.feature.browser.settings.LiteAppSettingsUiState
import com.litebox.feature.browser.settings.UserAgentPreviewUi
import com.litebox.core.ui.R as CoreUiR

/** User-Agent configuration screen featuring live Rust Client Hints resolution, built-ins, and preset CRUD. */
@Composable
fun UserAgentSettingsScreen(
    state: LiteAppSettingsUiState,
    onBack: () -> Unit,
    onEvent: (LiteAppSettingsEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeUa = state.settings.userAgent
    val isMobileSelected = activeUa.isBlank() || activeUa == CoreWebViewSettings.USER_AGENT_MOBILE
    val isDesktopSelected = activeUa == CoreWebViewSettings.USER_AGENT_DESKTOP
    val activeProfileSummary = SettingsUiPolicy.userAgentSummaryLabel(
        userAgentSetting = activeUa,
        presets = state.userAgentPresets,
    ).asString()

    SettingsScaffold(
        title = stringResource(R.string.settings_ua_title),
        state = state,
        onBack = onBack,
        modifier = modifier,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .selectableGroup(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "ua_resolution_card") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingsSectionHeader(title = stringResource(R.string.settings_ua_resolution_heading))
                    UserAgentResolutionCard(
                        activeProfileLabel = activeProfileSummary,
                        rawSettingValue = activeUa,
                        preview = state.userAgentPreview,
                    )
                }
            }

            item(key = "ua_builtin_profiles") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingsSectionHeader(title = stringResource(R.string.settings_ua_builtin_section))
                    SettingsGroupCard {
                        SettingsRadioOptionRow(
                            title = stringResource(R.string.settings_ua_mobile_default),
                            subtitle = stringResource(R.string.settings_ua_mobile_default_desc),
                            selected = isMobileSelected,
                            onClick = {
                                onEvent(
                                    LiteAppSettingsEvent.SelectUserAgent(CoreWebViewSettings.USER_AGENT_MOBILE),
                                )
                            },
                        )
                        HorizontalDivider()
                        SettingsRadioOptionRow(
                            title = stringResource(R.string.settings_ua_desktop_mode),
                            subtitle = stringResource(R.string.settings_ua_desktop_mode_desc),
                            selected = isDesktopSelected,
                            onClick = {
                                onEvent(
                                    LiteAppSettingsEvent.SelectUserAgent(CoreWebViewSettings.USER_AGENT_DESKTOP),
                                )
                            },
                        )
                    }
                }
            }

            item(key = "ua_presets_header") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SettingsSectionHeader(title = stringResource(R.string.settings_ua_presets_section))
                    FilledTonalButton(
                        onClick = { onEvent(LiteAppSettingsEvent.OpenAddUserAgentPresetModal) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Icon(
                            painter = painterResource(CoreUiR.drawable.ic_litebox_add),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = stringResource(R.string.settings_ua_add_custom))
                    }
                }
            }

            if (state.userAgentPresets.isEmpty()) {
                item(key = "ua_presets_empty") {
                    Text(
                        text = stringResource(R.string.settings_ua_presets_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            } else {
                items(
                    items = state.userAgentPresets,
                    key = { it.id },
                ) { preset ->
                    UserAgentPresetRow(
                        preset = preset,
                        isSelected = activeUa == preset.userAgent,
                        onSelect = { onEvent(LiteAppSettingsEvent.SelectUserAgent(preset.userAgent)) },
                        onEdit = { onEvent(LiteAppSettingsEvent.OpenEditUserAgentPresetModal(preset)) },
                        onDelete = { onEvent(LiteAppSettingsEvent.DeleteUserAgentPreset(preset)) },
                    )
                }
            }
        }
    }
}

@Composable
private fun UserAgentResolutionCard(
    activeProfileLabel: String,
    rawSettingValue: String,
    preview: UserAgentPreviewUi?,
) {
    val emptyDash = stringResource(R.string.settings_ua_header_empty)

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.settings_ua_active_profile, activeProfileLabel),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
            )
            if (preview != null) {
                ResolutionHeaderField(
                    label = stringResource(R.string.settings_ua_header_user_agent),
                    value = preview.userAgent.ifBlank { emptyDash },
                )
                ResolutionHeaderField(
                    label = stringResource(R.string.settings_ua_header_sec_ch_ua),
                    value = preview.secChUa.ifBlank { emptyDash },
                )
                ResolutionHeaderField(
                    label = stringResource(R.string.settings_ua_header_sec_ch_ua_mobile),
                    value = preview.secChUaMobile.ifBlank { emptyDash },
                )
                ResolutionHeaderField(
                    label = stringResource(R.string.settings_ua_header_sec_ch_ua_platform),
                    value = preview.secChUaPlatform.ifBlank { emptyDash },
                )
            } else {
                ResolutionHeaderField(
                    label = stringResource(R.string.settings_ua_header_user_agent),
                    value = rawSettingValue.ifBlank { CoreWebViewSettings.USER_AGENT_MOBILE },
                )
            }
        }
    }
}

@Composable
private fun ResolutionHeaderField(
    label: String,
    value: String,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        )
    }
}

@Composable
private fun UserAgentPresetRow(
    preset: UserAgentPreset,
    isSelected: Boolean,
    onSelect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val isUserPreset = preset.source == UserAgentSource.USER
    val shape = RoundedCornerShape(16.dp)
    val borderStroke = if (isSelected) {
        BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
    } else {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        color = if (isSelected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.2f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        border = borderStroke,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(shape)
                    .selectable(
                        selected = isSelected,
                        role = Role.RadioButton,
                        onClick = onSelect,
                    )
                    .semantics { selected = isSelected }
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = isSelected,
                    onClick = null,
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = preset.title,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        UserAgentSourceBadge(isUserPreset = isUserPreset)
                    }
                    Text(
                        text = preset.userAgent,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (isUserPreset) {
                IconButton(
                    onClick = onEdit,
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                ) {
                    Icon(
                        painter = painterResource(CoreUiR.drawable.ic_litebox_edit),
                        contentDescription = stringResource(R.string.settings_ua_edit_cd, preset.title),
                    )
                }
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier
                        .padding(end = 4.dp)
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                ) {
                    Icon(
                        painter = painterResource(CoreUiR.drawable.ic_litebox_delete),
                        contentDescription = stringResource(R.string.settings_ua_delete_cd, preset.title),
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

@Composable
private fun UserAgentSourceBadge(isUserPreset: Boolean) {
    Surface(
        shape = RoundedCornerShape(50),
        color = if (isUserPreset) {
            MaterialTheme.colorScheme.tertiaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest
        },
        contentColor = if (isUserPreset) {
            MaterialTheme.colorScheme.onTertiaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
    ) {
        Text(
            text = stringResource(
                if (isUserPreset) R.string.settings_ua_source_custom else R.string.settings_ua_source_bundled,
            ),
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}
