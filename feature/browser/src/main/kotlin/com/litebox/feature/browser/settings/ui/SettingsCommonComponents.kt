package com.litebox.feature.browser.settings.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.litebox.core.model.CoreWebViewSettings
import com.litebox.core.model.DayNightMode
import com.litebox.core.model.EndpointRole
import com.litebox.core.model.OpenLinksMode
import com.litebox.core.model.PermissionState
import com.litebox.core.model.UserAgentPreset
import com.litebox.feature.browser.R
import com.litebox.feature.browser.settings.LiteAppSettingsUiState
import com.litebox.feature.browser.settings.LiteAppSettingsViewModel
import com.litebox.feature.browser.settings.SettingsToastKey
import com.litebox.feature.browser.settings.SettingsValidationError
import kotlin.math.roundToInt
import com.litebox.core.ui.R as CoreUiR

/** Display label resolved for an active Lite-App User-Agent setting. */
sealed interface UserAgentSummaryLabel {
    data class Resource(@StringRes val resId: Int) : UserAgentSummaryLabel
    data class Text(val value: String) : UserAgentSummaryLabel
}

/** UI presentation metadata for a specific [EndpointRole]. */
@Immutable
data class EndpointRoleUiMeta(
    val role: EndpointRole,
    @StringRes val titleRes: Int,
    @StringRes val descriptionRes: Int,
    @StringRes val urlHintRes: Int,
    @StringRes val emptyStateRes: Int,
    @StringRes val addActionRes: Int,
    @DrawableRes val iconRes: Int,
    val supportsTest: Boolean,
    val supportsSelector: Boolean,
    val placeholderTokens: List<String> = emptyList(),
)

/** Pure UI mapping helpers for per-Lite-App settings screens, validation errors, and toasts. */
object SettingsUiPolicy {
    private const val MAX_UA_SUMMARY_LENGTH: Int = 48
    private const val TEXT_ZOOM_STEP: Int = 10
    private val WHITESPACE_RUN: Regex = Regex("\\s+")

    /** Formats [userAgentSetting] as a built-in label, matching preset title, or shortened custom UA string. */
    fun userAgentSummaryLabel(
        userAgentSetting: String,
        presets: List<UserAgentPreset>,
    ): UserAgentSummaryLabel {
        val normalized = userAgentSetting.replace(WHITESPACE_RUN, " ").trim()
        if (normalized.isEmpty() || normalized == CoreWebViewSettings.USER_AGENT_MOBILE) {
            return UserAgentSummaryLabel.Resource(R.string.settings_ua_mobile_default)
        }
        if (normalized == CoreWebViewSettings.USER_AGENT_DESKTOP) {
            return UserAgentSummaryLabel.Resource(R.string.settings_ua_desktop_mode)
        }
        val matched = presets.firstOrNull {
            it.userAgent == normalized || it.userAgent == userAgentSetting.trim()
        }
        if (matched != null && matched.title.isNotBlank()) {
            return UserAgentSummaryLabel.Text(matched.title.trim())
        }
        val shortened = if (normalized.length > MAX_UA_SUMMARY_LENGTH) {
            "${normalized.take(MAX_UA_SUMMARY_LENGTH - 1)}…"
        } else {
            normalized
        }
        return UserAgentSummaryLabel.Text(shortened)
    }

    /** Returns role-specific titles, URL hints, placeholder tokens, and test/selector flags for [role]. */
    fun endpointRoleMetadata(role: EndpointRole): EndpointRoleUiMeta = when (role) {
        EndpointRole.BOOKMARK -> EndpointRoleUiMeta(
            role = role,
            titleRes = R.string.settings_endpoints_bookmarks_title,
            descriptionRes = R.string.settings_endpoints_bookmarks_desc,
            urlHintRes = R.string.settings_endpoints_bookmarks_url_hint,
            emptyStateRes = R.string.settings_endpoints_bookmarks_empty,
            addActionRes = R.string.settings_endpoints_bookmarks_add,
            iconRes = CoreUiR.drawable.ic_litebox_bookmarks,
            supportsTest = false,
            supportsSelector = false,
            placeholderTokens = emptyList(),
        )
        EndpointRole.SEARCH -> EndpointRoleUiMeta(
            role = role,
            titleRes = R.string.settings_endpoints_search_title,
            descriptionRes = R.string.settings_endpoints_search_desc,
            urlHintRes = R.string.settings_endpoints_search_url_hint,
            emptyStateRes = R.string.settings_endpoints_search_empty,
            addActionRes = R.string.settings_endpoints_search_add,
            iconRes = CoreUiR.drawable.ic_litebox_search,
            supportsTest = false,
            supportsSelector = false,
            placeholderTokens = listOf("%s"),
        )
        EndpointRole.FEED -> EndpointRoleUiMeta(
            role = role,
            titleRes = R.string.settings_endpoints_feeds_title,
            descriptionRes = R.string.settings_endpoints_feeds_desc,
            urlHintRes = R.string.settings_endpoints_feeds_url_hint,
            emptyStateRes = R.string.settings_endpoints_feeds_empty,
            addActionRes = R.string.settings_endpoints_feeds_add,
            iconRes = CoreUiR.drawable.ic_litebox_rss_feed,
            supportsTest = true,
            supportsSelector = false,
            placeholderTokens = emptyList(),
        )
        EndpointRole.MONITOR -> EndpointRoleUiMeta(
            role = role,
            titleRes = R.string.settings_endpoints_monitors_title,
            descriptionRes = R.string.settings_endpoints_monitors_desc,
            urlHintRes = R.string.settings_endpoints_monitors_url_hint,
            emptyStateRes = R.string.settings_endpoints_monitors_empty,
            addActionRes = R.string.settings_endpoints_monitors_add,
            iconRes = CoreUiR.drawable.ic_litebox_monitor,
            supportsTest = true,
            supportsSelector = true,
            placeholderTokens = emptyList(),
        )
        EndpointRole.SHARE -> EndpointRoleUiMeta(
            role = role,
            titleRes = R.string.settings_endpoints_share_title,
            descriptionRes = R.string.settings_endpoints_share_desc,
            urlHintRes = R.string.settings_endpoints_share_url_hint,
            emptyStateRes = R.string.settings_endpoints_share_empty,
            addActionRes = R.string.settings_endpoints_share_add,
            iconRes = CoreUiR.drawable.ic_litebox_open_in_browser,
            supportsTest = false,
            supportsSelector = false,
            placeholderTokens = listOf("%s", "%u", "%t"),
        )
    }

    /** Exhaustively maps every [SettingsValidationError] to a distinct localized message resource. */
    @StringRes
    fun validationErrorMessageRes(error: SettingsValidationError): Int = when (error) {
        SettingsValidationError.NAME_BLANK -> R.string.settings_error_name_blank
        SettingsValidationError.NAME_TOO_LONG -> R.string.settings_error_name_too_long
        SettingsValidationError.URL_INVALID -> R.string.settings_error_url_invalid
        SettingsValidationError.URL_REQUIRES_HTTPS_OR_LOOPBACK -> R.string.settings_error_url_https_or_loopback
        SettingsValidationError.THEME_HEX_INVALID -> R.string.settings_error_theme_hex_invalid
        SettingsValidationError.SELECTOR_TOO_LONG -> R.string.settings_error_selector_too_long
        SettingsValidationError.ENDPOINT_DUPLICATE -> R.string.settings_error_endpoint_duplicate
        SettingsValidationError.BLOCKLIST_DUPLICATE -> R.string.settings_error_blocklist_duplicate
        SettingsValidationError.BLOCKLIST_FETCH_FAILED -> R.string.settings_error_blocklist_fetch_failed
        SettingsValidationError.BLOCKLIST_EMPTY_HOSTS -> R.string.settings_error_blocklist_empty_hosts
        SettingsValidationError.USER_AGENT_TITLE_BLANK -> R.string.settings_error_ua_title_blank
        SettingsValidationError.USER_AGENT_TITLE_TOO_LONG -> R.string.settings_error_ua_title_too_long
        SettingsValidationError.USER_AGENT_BLANK -> R.string.settings_error_ua_blank
        SettingsValidationError.USER_AGENT_TOO_LONG -> R.string.settings_error_ua_too_long
        SettingsValidationError.USER_AGENT_DUPLICATE -> R.string.settings_error_ua_duplicate
        SettingsValidationError.TAG_BLANK -> R.string.settings_error_tag_blank
        SettingsValidationError.TAG_TOO_LONG -> R.string.settings_error_tag_too_long
        SettingsValidationError.TAG_CONTROL_CHARS -> R.string.settings_error_tag_control_chars
    }

    /** Maps every [SettingsToastKey] to its localized `:feature:browser` string resource. */
    @StringRes
    fun toastStringRes(key: SettingsToastKey, hasFormatArg: Boolean = false): Int = when (key) {
        SettingsToastKey.IDENTITY_SAVED -> R.string.settings_toast_identity_saved
        SettingsToastKey.ICON_UPDATED -> R.string.settings_toast_icon_updated
        SettingsToastKey.ICON_RESET -> R.string.settings_toast_icon_reset
        SettingsToastKey.ICON_PICK_FAILED -> R.string.settings_toast_icon_pick_failed
        SettingsToastKey.USER_AGENT_PRESET_SAVED -> R.string.settings_toast_ua_preset_saved
        SettingsToastKey.USER_AGENT_PRESET_DELETED -> R.string.settings_toast_ua_preset_deleted
        SettingsToastKey.TAG_ADDED -> if (hasFormatArg) {
            R.string.settings_toast_tag_added_named
        } else {
            R.string.settings_toast_tag_added
        }
        SettingsToastKey.ENDPOINT_SAVED -> if (hasFormatArg) {
            R.string.settings_toast_endpoint_saved_named
        } else {
            R.string.settings_toast_endpoint_saved
        }
        SettingsToastKey.ENDPOINT_DELETED -> if (hasFormatArg) {
            R.string.settings_toast_endpoint_deleted_named
        } else {
            R.string.settings_toast_endpoint_deleted
        }
        SettingsToastKey.BLOCKLIST_ADDED -> if (hasFormatArg) {
            R.string.settings_toast_blocklist_added_named
        } else {
            R.string.settings_toast_blocklist_added
        }
        SettingsToastKey.BLOCKLIST_DELETED -> if (hasFormatArg) {
            R.string.settings_toast_blocklist_deleted_named
        } else {
            R.string.settings_toast_blocklist_deleted
        }
        SettingsToastKey.BLOCKLIST_REFRESHED -> R.string.settings_toast_blocklist_refreshed
        SettingsToastKey.HEX_COPIED -> if (hasFormatArg) {
            R.string.settings_toast_hex_copied_value
        } else {
            R.string.settings_toast_hex_copied
        }
        SettingsToastKey.INCOGNITO_LOCKED -> R.string.settings_toast_incognito_locked
        SettingsToastKey.INVALID_INPUT -> R.string.settings_toast_invalid_input
    }

    /** Snaps a slider [rawValue] to 10% increments within `[50, 250]`. */
    fun snapTextZoom(rawValue: Float): Int = ((rawValue / TEXT_ZOOM_STEP).roundToInt() * TEXT_ZOOM_STEP)
        .coerceIn(LiteAppSettingsViewModel.MIN_TEXT_ZOOM, LiteAppSettingsViewModel.MAX_TEXT_ZOOM)

    /** Returns the localized label resource for a Lite-App [DayNightMode] override. */
    @StringRes
    fun dayNightModeLabelRes(mode: DayNightMode): Int = when (mode) {
        DayNightMode.SYSTEM -> R.string.settings_dark_mode_system_follow
        DayNightMode.DAY -> R.string.day_night_mode_day
        DayNightMode.NIGHT -> R.string.day_night_mode_night
    }

    /** Returns the localized label resource for a [PermissionState] choice. */
    @StringRes
    fun permissionStateLabelRes(state: PermissionState): Int = when (state) {
        PermissionState.UNKNOWN -> R.string.settings_permission_ask
        PermissionState.GRANTED -> R.string.settings_permission_allow
        PermissionState.DENIED -> R.string.settings_permission_deny
    }

    /** Returns the localized label resource for an [OpenLinksMode] option. */
    @StringRes
    fun openLinksModeLabelRes(mode: OpenLinksMode): Int = when (mode) {
        OpenLinksMode.IN_APP -> R.string.settings_open_links_in_app
        OpenLinksMode.BROWSER -> R.string.settings_open_links_in_browser
    }

    /** Returns the localized description resource for an [OpenLinksMode] option. */
    @StringRes
    fun openLinksModeDescriptionRes(mode: OpenLinksMode): Int = when (mode) {
        OpenLinksMode.IN_APP -> R.string.settings_open_links_in_app_desc
        OpenLinksMode.BROWSER -> R.string.settings_open_links_in_browser_desc
    }

    /** Combines a typed blocklist validation string and optional transport detail into a single display message. */
    fun resolveBlockListModalError(
        validationErrorText: String?,
        errorMessage: String?,
    ): String? {
        val cleanValidation = validationErrorText?.trim()?.takeIf { it.isNotEmpty() }
        val cleanDetail = errorMessage?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            cleanValidation != null && cleanDetail != null -> "$cleanValidation ($cleanDetail)"
            else -> cleanValidation ?: cleanDetail
        }
    }
}

/** Resolves a [UserAgentSummaryLabel] into localized text for Compose UI. */
@Composable
fun UserAgentSummaryLabel.asString(): String = when (this) {
    is UserAgentSummaryLabel.Resource -> stringResource(resId)
    is UserAgentSummaryLabel.Text -> value
}

/**
 * Shared accessible scaffold for per-Lite-App settings destinations with a `48.dp` Back button,
 * traversal grouping, loading indicator, and fail-closed Incognito / unbound lockout handling.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScaffold(
    title: String,
    state: LiteAppSettingsUiState,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    floatingActionButton: @Composable () -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .semantics { isTraversalGroup = true },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = title,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() },
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            painter = painterResource(CoreUiR.drawable.ic_litebox_arrow_back),
                            contentDescription = stringResource(CoreUiR.string.back),
                        )
                    }
                },
            )
        },
        floatingActionButton = floatingActionButton,
    ) { innerPadding ->
        when {
            state.isIncognito -> {
                SettingsNoticeState(
                    iconRes = CoreUiR.drawable.ic_litebox_incognito,
                    title = stringResource(R.string.settings_incognito_locked_title),
                    message = stringResource(R.string.settings_incognito_locked_message),
                    onBack = onBack,
                    modifier = Modifier.padding(innerPadding),
                )
            }
            !state.isLoading && state.liteAppKey.isNullOrBlank() -> {
                SettingsNoticeState(
                    iconRes = CoreUiR.drawable.ic_litebox_empty_app,
                    title = stringResource(R.string.lite_app_settings),
                    message = stringResource(R.string.settings_unbound_message),
                    onBack = onBack,
                    modifier = Modifier.padding(innerPadding),
                )
            }
            else -> {
                Box(modifier = Modifier.fillMaxSize()) {
                    content(innerPadding)
                    if (state.isLoading) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = innerPadding.calculateTopPadding()),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsNoticeState(
    @DrawableRes iconRes: Int,
    title: String,
    message: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(36.dp),
        )
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        FilledTonalButton(
            onClick = onBack,
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            Text(text = stringResource(CoreUiR.string.back))
        }
    }
}

/** Accessible section header marked with TalkBack heading semantics. */
@Composable
fun SettingsSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 4.dp)
            .semantics { heading() },
    )
}

/** Rounded surface container grouping related settings rows. */
@Composable
fun SettingsGroupCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            content = content,
        )
    }
}

/** WCAG 2.2 AA switch row using merged `Role.Switch` `toggleable` semantics and `>= 48.dp` touch target. */
@Composable
fun SettingsSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    @DrawableRes iconRes: Int? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (iconRes != null) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
            Spacer(modifier = Modifier.width(14.dp))
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
        )
    }
}

/** WCAG 2.2 AA navigation row with optional leading icon, summary text, and trailing chevron. */
@Composable
fun SettingsNavigationRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    @DrawableRes iconRes: Int? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (iconRes != null) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
            Spacer(modifier = Modifier.width(14.dp))
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
            )
            if (!summary.isNullOrBlank()) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        Icon(
            painter = painterResource(CoreUiR.drawable.ic_litebox_chevron_right),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

/** WCAG 2.2 AA radio row using merged `Role.RadioButton` `selectable` semantics and `>= 48.dp` target. */
@Composable
fun SettingsRadioOptionRow(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    enabled: Boolean = true,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .semantics { this.selected = selected }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
            enabled = enabled,
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * Hardened in-window modal shell matching `BrowserDialogHost` (`BackHandler`, `Role.Button` scrim,
 * `safeDrawingPadding()`, `focusGroup()`, `widthIn(max = 460.dp)`, scrollable body).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun InWindowSettingsModalShell(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    actions: @Composable () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    BackHandler(onBack = onDismiss)

    val scrimInteraction = remember { MutableInteractionSource() }
    val closeLabel = stringResource(CoreUiR.string.close)

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.45f))
                .clickable(
                    interactionSource = scrimInteraction,
                    indication = null,
                    role = Role.Button,
                    onClickLabel = closeLabel,
                    onClick = onDismiss,
                ),
        )

        Box(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding(),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = Modifier
                    .padding(24.dp)
                    .fillMaxWidth()
                    .widthIn(max = 460.dp)
                    .focusGroup()
                    .pointerInput(Unit) { detectTapGestures { } },
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
                tonalElevation = 6.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { heading() },
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        content = content,
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        actions()
                    }
                }
            }
        }
    }
}
