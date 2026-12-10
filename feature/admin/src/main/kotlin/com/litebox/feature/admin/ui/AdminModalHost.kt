package com.litebox.feature.admin.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.litebox.core.prefs.PrefsKeys
import com.litebox.core.ui.blocker.AddBlockListModal
import com.litebox.core.ui.sandbox.SandboxBadge
import com.litebox.core.ui.sandbox.SandboxPickerSheet
import com.litebox.core.ui.theme.ThemeColorPickerSection
import com.litebox.feature.admin.R
import com.litebox.feature.admin.backup.BackupRestoreEvent
import com.litebox.feature.admin.backup.BackupRestoreModal
import com.litebox.feature.admin.backup.RestoreConflictPolicy
import com.litebox.feature.admin.create.CreateAndLibraryEvent
import com.litebox.feature.admin.create.CreateAndLibraryModal
import com.litebox.feature.admin.create.CreateLiteAppUiState
import com.litebox.feature.admin.home.AdminHomeEvent
import com.litebox.feature.admin.home.AdminHomeModal
import com.litebox.feature.admin.home.AdminHomeUiState
import com.litebox.feature.admin.settings.GlobalSettingsEvent
import com.litebox.feature.admin.settings.GlobalSettingsModal
import com.litebox.feature.admin.settings.SEARCH_ENGINE_PRESETS
import com.litebox.feature.admin.userscripts.UserScriptLibraryUiState
import com.litebox.feature.admin.userscripts.UserScriptsEvent
import com.litebox.feature.admin.userscripts.UserScriptsModal
import com.litebox.feature.admin.userscripts.UserScriptsUiState
import com.litebox.core.ui.R as CoreUiR

private const val MAX_PREVIEW_SOURCE_CHARS: Int = 2_000

/**
 * Renders every modal dialog and sheet across `:feature:admin`'s 5 ViewModels strictly as
 * in-window Compose overlays (zero `AlertDialog` or `Dialog` windows), reusing `:core:ui` pickers.
 */
@Composable
fun AdminModalHost(
    homeModal: AdminHomeModal?,
    homeState: AdminHomeUiState,
    onHomeEvent: (AdminHomeEvent) -> Unit,
    onExportLiteApp: (key: String, name: String) -> Unit,
    createLibraryModal: CreateAndLibraryModal?,
    createState: CreateLiteAppUiState,
    onCreateLibraryEvent: (CreateAndLibraryEvent) -> Unit,
    settingsModal: GlobalSettingsModal?,
    onSettingsEvent: (GlobalSettingsEvent) -> Unit,
    userScriptsModal: UserScriptsModal?,
    onUserScriptsEvent: (UserScriptsEvent) -> Unit,
    backupModal: BackupRestoreModal?,
    onBackupEvent: (BackupRestoreEvent) -> Unit,
    modifier: Modifier = Modifier,
    userScriptsState: UserScriptsUiState = UserScriptsUiState(),
    userScriptLibraryState: UserScriptLibraryUiState = UserScriptLibraryUiState(),
) {
    if (homeModal != null) {
        HomeModalContent(
            modal = homeModal,
            homeState = homeState,
            onEvent = onHomeEvent,
            onExportLiteApp = onExportLiteApp,
            modifier = modifier,
        )
    }

    if (createLibraryModal != null) {
        CreateLibraryModalContent(
            modal = createLibraryModal,
            createState = createState,
            onEvent = onCreateLibraryEvent,
            modifier = modifier,
        )
    }

    if (settingsModal != null) {
        GlobalSettingsModalContent(
            modal = settingsModal,
            onEvent = onSettingsEvent,
            modifier = modifier,
        )
    }

    if (userScriptsModal != null) {
        UserScriptsModalContent(
            modal = userScriptsModal,
            userScriptsState = userScriptsState,
            userScriptLibraryState = userScriptLibraryState,
            onEvent = onUserScriptsEvent,
            modifier = modifier,
        )
    }

    if (backupModal != null) {
        BackupRestoreModalContent(
            modal = backupModal,
            onEvent = onBackupEvent,
            modifier = modifier,
        )
    }
}

@Composable
private fun HomeModalContent(
    modal: AdminHomeModal,
    homeState: AdminHomeUiState,
    onEvent: (AdminHomeEvent) -> Unit,
    onExportLiteApp: (key: String, name: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dismiss = { onEvent(AdminHomeEvent.DismissModal) }

    when (modal) {
        is AdminHomeModal.LiteAppActions -> {
            AdminModalFrame(
                title = modal.item.liteApp.name,
                onDismiss = dismiss,
                modifier = modifier,
                actions = {
                    TextButton(
                        onClick = dismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_close))
                    }
                },
            ) {
                SandboxBadge(
                    sandbox = modal.item.sandbox,
                    customLabel = modal.item.sandboxLabel,
                )
                ModalActionRowCard(
                    iconRes = CoreUiR.drawable.ic_litebox_open_new,
                    label = stringResource(R.string.admin_modal_action_open),
                    onClick = { onEvent(AdminHomeEvent.OpenLiteApp(modal.item.liteApp.key)) },
                )
                ModalActionRowCard(
                    iconRes = CoreUiR.drawable.ic_litebox_edit,
                    label = stringResource(R.string.admin_modal_action_edit),
                    onClick = { onEvent(AdminHomeEvent.RequestEditLiteApp(modal.item.liteApp.key)) },
                )
                ModalActionRowCard(
                    iconRes = CoreUiR.drawable.ic_litebox_add_home,
                    label = stringResource(R.string.admin_modal_action_pin),
                    onClick = { onEvent(AdminHomeEvent.RequestPinShortcut(modal.item.liteApp.key)) },
                )
                ModalActionRowCard(
                    iconRes = CoreUiR.drawable.ic_litebox_swap_sandbox,
                    label = stringResource(R.string.admin_modal_action_change_sandbox),
                    onClick = { onEvent(AdminHomeEvent.RequestChangeSandbox(modal.item.liteApp.key)) },
                )
                ModalActionRowCard(
                    iconRes = CoreUiR.drawable.ic_litebox_backup,
                    label = stringResource(R.string.admin_modal_action_export_litebox),
                    onClick = {
                        onEvent(AdminHomeEvent.DismissModal)
                        onExportLiteApp(modal.item.liteApp.key, modal.item.liteApp.name)
                    },
                )
                ModalActionRowCard(
                    iconRes = CoreUiR.drawable.ic_litebox_delete,
                    label = stringResource(R.string.admin_modal_action_delete),
                    destructive = true,
                    onClick = { onEvent(AdminHomeEvent.RequestDeleteLiteApp(modal.item.liteApp.key)) },
                )
            }
        }

        is AdminHomeModal.ChangeSandbox -> {
            SandboxPickerSheet(
                selectedSandbox = modal.currentSandbox,
                sandboxLabels = homeState.sandboxLabels,
                onSelectSandbox = { sandbox ->
                    onEvent(AdminHomeEvent.ConfirmSandboxChange(modal.liteAppKey, sandbox))
                },
                onDismiss = dismiss,
                modifier = modifier,
            )
        }

        is AdminHomeModal.ConfirmDeleteLiteApp -> {
            AdminConfirmModal(
                title = stringResource(R.string.admin_modal_delete_app_title),
                message = stringResource(R.string.admin_modal_delete_app_message, modal.liteAppName),
                confirmLabel = stringResource(R.string.admin_action_delete),
                destructive = true,
                onConfirm = { onEvent(AdminHomeEvent.ConfirmDeleteLiteApp(modal.liteAppKey)) },
                onDismiss = dismiss,
                modifier = modifier,
            )
        }

        is AdminHomeModal.IncognitoEditPrompt -> {
            AdminConfirmModal(
                title = stringResource(R.string.admin_modal_incognito_edit_title),
                message = stringResource(R.string.admin_modal_incognito_edit_message, modal.liteAppName),
                confirmLabel = stringResource(R.string.admin_modal_incognito_switch_sandbox),
                destructive = false,
                onConfirm = { onEvent(AdminHomeEvent.RequestChangeSandbox(modal.liteAppKey)) },
                onDismiss = dismiss,
                modifier = modifier,
            )
        }

        is AdminHomeModal.CreateTag -> {
            AdminSingleInputModal(
                title = stringResource(R.string.admin_modal_create_tag_title),
                label = stringResource(R.string.admin_modal_tag_name_label),
                value = modal.draftName,
                error = modal.error,
                confirmLabel = stringResource(R.string.admin_action_create),
                onValueChange = { onEvent(AdminHomeEvent.UpdateTagDraft(it)) },
                onConfirm = { onEvent(AdminHomeEvent.SubmitCreateTag) },
                onDismiss = dismiss,
                modifier = modifier,
            )
        }

        is AdminHomeModal.RenameTag -> {
            AdminSingleInputModal(
                title = stringResource(R.string.admin_modal_rename_tag_title),
                label = stringResource(R.string.admin_modal_tag_name_label),
                value = modal.draftName,
                error = modal.error,
                confirmLabel = stringResource(R.string.admin_action_save),
                onValueChange = { onEvent(AdminHomeEvent.UpdateTagDraft(it)) },
                onConfirm = { onEvent(AdminHomeEvent.SubmitRenameTag) },
                onDismiss = dismiss,
                modifier = modifier,
            )
        }

        is AdminHomeModal.ConfirmDeleteTag -> {
            val message = if (modal.assignedCount > 0) {
                stringResource(
                    R.string.admin_modal_delete_tag_message_assigned,
                    modal.tagName,
                    modal.assignedCount,
                )
            } else {
                stringResource(R.string.admin_modal_delete_tag_message, modal.tagName)
            }
            AdminConfirmModal(
                title = stringResource(R.string.admin_modal_delete_tag_title),
                message = message,
                confirmLabel = stringResource(R.string.admin_action_delete),
                destructive = true,
                onConfirm = { onEvent(AdminHomeEvent.ConfirmDeleteTag(modal.tagId)) },
                onDismiss = dismiss,
                modifier = modifier,
            )
        }
    }
}

@Composable
private fun CreateLibraryModalContent(
    modal: CreateAndLibraryModal,
    createState: CreateLiteAppUiState,
    onEvent: (CreateAndLibraryEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dismiss = { onEvent(CreateAndLibraryEvent.DismissModal) }

    when (modal) {
        is CreateAndLibraryModal.ThemeColorPicker -> {
            AdminModalFrame(
                title = stringResource(R.string.admin_modal_theme_color_title),
                onDismiss = dismiss,
                modifier = modifier,
                actions = {
                    TextButton(
                        onClick = dismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_close))
                    }
                },
            ) {
                ThemeColorPickerSection(
                    selectedThemeColorHex = createState.themeColorHex,
                    sampleAppName = createState.nameInput.ifBlank { createState.urlInput },
                    discoveredPageColorHex = createState.discoveredPageColorHex,
                    hexInputError = modal.hexInputError,
                    onSelectPresetHex = { hex ->
                        onEvent(CreateAndLibraryEvent.SelectThemeColorHex(hex))
                    },
                    onApplyCustomHex = { rawHex ->
                        onEvent(CreateAndLibraryEvent.ApplyCustomThemeColorHex(rawHex))
                    },
                )
            }
        }

        CreateAndLibraryModal.SandboxPicker -> {
            SandboxPickerSheet(
                selectedSandbox = createState.selectedSandbox,
                sandboxLabels = createState.sandboxLabels,
                onSelectSandbox = { sandbox ->
                    onEvent(CreateAndLibraryEvent.SelectSandbox(sandbox))
                },
                onDismiss = dismiss,
                modifier = modifier,
            )
        }

        is CreateAndLibraryModal.ConfirmDuplicateUrl -> {
            AdminModalFrame(
                title = stringResource(R.string.admin_modal_duplicate_title),
                onDismiss = dismiss,
                modifier = modifier,
                actions = {
                    TextButton(
                        onClick = dismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_cancel))
                    }
                    OutlinedButton(
                        onClick = {
                            onEvent(CreateAndLibraryEvent.OpenExistingDuplicate(modal.existingLiteAppKey))
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_modal_duplicate_open_existing))
                    }
                    Button(
                        onClick = { onEvent(CreateAndLibraryEvent.ConfirmDuplicateCreateAnyway()) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_modal_duplicate_create_anyway))
                    }
                },
            ) {
                Text(
                    text = stringResource(
                        R.string.admin_modal_duplicate_message,
                        modal.existingName,
                        modal.normalizedUrl,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        is CreateAndLibraryModal.CustomCatalogUrl -> {
            CustomCatalogUrlModal(
                title = stringResource(R.string.admin_modal_custom_catalog_title),
                label = stringResource(R.string.admin_modal_custom_catalog_label),
                placeholder = stringResource(R.string.admin_modal_custom_catalog_placeholder),
                draftUrl = modal.draftUrl,
                error = modal.error,
                isSubmitting = modal.isValidating,
                onDraftChange = { onEvent(CreateAndLibraryEvent.UpdateCustomCatalogDraft(it)) },
                onUseBundled = { onEvent(CreateAndLibraryEvent.ResetCustomCatalogToBundled) },
                onSave = { onEvent(CreateAndLibraryEvent.SubmitCustomCatalogUrl) },
                onDismiss = dismiss,
                modifier = modifier,
            )
        }
    }
}

@Composable
private fun GlobalSettingsModalContent(
    modal: GlobalSettingsModal,
    onEvent: (GlobalSettingsEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dismiss = { onEvent(GlobalSettingsEvent.DismissModal) }

    when (modal) {
        is GlobalSettingsModal.SearchEnginePicker -> {
            AdminModalFrame(
                title = stringResource(R.string.admin_modal_search_engine_title),
                onDismiss = dismiss,
                modifier = modifier,
                actions = {
                    TextButton(
                        onClick = dismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_cancel))
                    }
                    Button(
                        onClick = { onEvent(GlobalSettingsEvent.SubmitCustomSearchUrl) },
                        enabled = modal.customDraft.isNotBlank(),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_modal_custom_search_apply))
                    }
                },
            ) {
                Column(modifier = Modifier.selectableGroup()) {
                    SEARCH_ENGINE_PRESETS.forEachIndexed { index, preset ->
                        if (index > 0) HorizontalDivider()
                        AdminRadioOptionRow(
                            title = preset.name,
                            subtitle = preset.queryUrlPrefix,
                            selected = modal.selectedOrCustomUrl == preset.queryUrlPrefix,
                            onClick = {
                                onEvent(GlobalSettingsEvent.SelectSearchEnginePreset(preset.queryUrlPrefix))
                            },
                        )
                    }
                }
                HorizontalDivider()
                OutlinedTextField(
                    value = modal.customDraft,
                    onValueChange = { onEvent(GlobalSettingsEvent.UpdateCustomSearchUrlDraft(it)) },
                    label = { Text(text = stringResource(R.string.admin_modal_custom_search_label)) },
                    placeholder = { Text(text = stringResource(R.string.admin_modal_custom_search_placeholder)) },
                    singleLine = true,
                    isError = modal.error != null,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            if (modal.customDraft.isNotBlank()) {
                                onEvent(GlobalSettingsEvent.SubmitCustomSearchUrl)
                            }
                        },
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                ModalErrorText(error = modal.error)
            }
        }

        is GlobalSettingsModal.SyncFrequencyPicker -> {
            AdminModalFrame(
                title = stringResource(R.string.admin_modal_sync_frequency_title),
                onDismiss = dismiss,
                modifier = modifier,
                actions = {
                    TextButton(
                        onClick = dismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_cancel))
                    }
                },
            ) {
                Column(modifier = Modifier.selectableGroup()) {
                    PrefsKeys.VALID_SYNC_FREQUENCIES_SEC.forEachIndexed { index, frequencySec ->
                        if (index > 0) HorizontalDivider()
                        AdminRadioOptionRow(
                            title = stringResource(syncFrequencyLabelRes(frequencySec)),
                            selected = modal.selectedSec == frequencySec,
                            onClick = {
                                onEvent(GlobalSettingsEvent.SelectNotificationsSyncFrequency(frequencySec))
                            },
                        )
                    }
                }
            }
        }

        is GlobalSettingsModal.RenameSandbox -> {
            AdminSingleInputModal(
                title = stringResource(R.string.admin_modal_rename_sandbox_title),
                label = stringResource(R.string.admin_modal_rename_sandbox_label),
                value = modal.draftLabel,
                error = modal.error,
                confirmLabel = stringResource(R.string.admin_action_save),
                helperText = stringResource(R.string.admin_modal_rename_sandbox_hint),
                headerContent = {
                    SandboxBadge(sandbox = modal.sandbox, customLabel = null)
                },
                onValueChange = { onEvent(GlobalSettingsEvent.UpdateRenameSandboxDraft(it)) },
                onConfirm = { onEvent(GlobalSettingsEvent.SubmitRenameSandbox) },
                onDismiss = dismiss,
                modifier = modifier,
            )
        }

        is GlobalSettingsModal.ConfirmClearSandbox -> {
            val message = if (modal.activeTaskCount > 0) {
                stringResource(
                    R.string.admin_modal_clear_sandbox_message_active,
                    modal.displayName,
                    modal.activeTaskCount,
                )
            } else {
                stringResource(R.string.admin_modal_clear_sandbox_message, modal.displayName)
            }
            AdminConfirmModal(
                title = stringResource(R.string.admin_modal_clear_sandbox_title),
                message = message,
                confirmLabel = stringResource(R.string.admin_sandboxes_clear_storage),
                destructive = true,
                onConfirm = { onEvent(GlobalSettingsEvent.ConfirmClearSandboxStorage(modal.sandbox)) },
                onDismiss = dismiss,
                modifier = modifier,
            )
        }

        GlobalSettingsModal.ConfirmClearCache -> {
            AdminConfirmModal(
                title = stringResource(R.string.admin_modal_clear_cache_title),
                message = stringResource(R.string.admin_modal_clear_cache_message),
                confirmLabel = stringResource(R.string.admin_privacy_clear_cache),
                destructive = false,
                onConfirm = { onEvent(GlobalSettingsEvent.ConfirmClearCache) },
                onDismiss = dismiss,
                modifier = modifier,
            )
        }

        is GlobalSettingsModal.ConfirmClearCookiesAndSiteData -> {
            val message = if (modal.activeColoredSandboxTasks > 0) {
                stringResource(
                    R.string.admin_modal_clear_cookies_active_warning,
                    modal.activeColoredSandboxTasks,
                )
            } else {
                stringResource(R.string.admin_modal_clear_cookies_message)
            }
            AdminConfirmModal(
                title = stringResource(R.string.admin_modal_clear_cookies_title),
                message = message,
                confirmLabel = stringResource(R.string.admin_privacy_clear_cookies),
                destructive = true,
                onConfirm = { onEvent(GlobalSettingsEvent.ConfirmClearCookiesAndSiteData) },
                onDismiss = dismiss,
                modifier = modifier,
            )
        }

        GlobalSettingsModal.ConfirmClearSslOverrides -> {
            AdminConfirmModal(
                title = stringResource(R.string.admin_modal_clear_ssl_title),
                message = stringResource(R.string.admin_modal_clear_ssl_message),
                confirmLabel = stringResource(R.string.admin_privacy_clear_ssl),
                destructive = true,
                onConfirm = { onEvent(GlobalSettingsEvent.ConfirmClearSslOverrides) },
                onDismiss = dismiss,
                modifier = modifier,
            )
        }

        is GlobalSettingsModal.AddBlockList -> {
            AddBlockListModal(
                name = modal.name,
                url = modal.url,
                validationError = modal.error,
                isSubmitting = modal.isSubmitting,
                onNameChange = { onEvent(GlobalSettingsEvent.UpdateAddBlockListFields(it, modal.url)) },
                onUrlChange = { onEvent(GlobalSettingsEvent.UpdateAddBlockListFields(modal.name, it)) },
                onConfirm = { onEvent(GlobalSettingsEvent.SubmitAddBlockList) },
                onDismiss = dismiss,
                modifier = modifier,
            )
        }

        is GlobalSettingsModal.ConfirmDeleteBlockList -> {
            AdminConfirmModal(
                title = stringResource(R.string.admin_modal_delete_blocklist_title),
                message = stringResource(
                    R.string.admin_modal_delete_blocklist_message,
                    modal.blockList.name,
                    modal.blockList.sourceUrl,
                ),
                confirmLabel = stringResource(R.string.admin_action_delete),
                destructive = true,
                onConfirm = { onEvent(GlobalSettingsEvent.ConfirmDeleteBlockList(modal.blockList)) },
                onDismiss = dismiss,
                modifier = modifier,
            )
        }

        is GlobalSettingsModal.CustomBlockerCatalogUrl -> {
            CustomCatalogUrlModal(
                title = stringResource(R.string.admin_modal_custom_blocker_title),
                label = stringResource(R.string.admin_modal_custom_blocker_label),
                placeholder = stringResource(R.string.admin_modal_custom_blocker_placeholder),
                draftUrl = modal.draftUrl,
                error = modal.error,
                isSubmitting = false,
                onDraftChange = { onEvent(GlobalSettingsEvent.UpdateCustomBlockerCatalogDraft(it)) },
                onUseBundled = { onEvent(GlobalSettingsEvent.ResetCustomBlockerCatalogToBundled) },
                onSave = { onEvent(GlobalSettingsEvent.SubmitCustomBlockerCatalogUrl) },
                onDismiss = dismiss,
                modifier = modifier,
            )
        }

        GlobalSettingsModal.OpenSourceLicenses -> {
            OpenSourceLicensesModal(
                onDismiss = dismiss,
                modifier = modifier,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UserScriptsModalContent(
    modal: UserScriptsModal,
    userScriptsState: UserScriptsUiState,
    userScriptLibraryState: UserScriptLibraryUiState,
    onEvent: (UserScriptsEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dismiss = { onEvent(UserScriptsEvent.DismissModal) }

    when (modal) {
        is UserScriptsModal.CreateScript -> {
            AdminModalFrame(
                title = stringResource(R.string.admin_modal_create_script_title),
                onDismiss = dismiss,
                modifier = modifier,
                actions = {
                    TextButton(
                        onClick = dismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_cancel))
                    }
                    Button(
                        onClick = { onEvent(UserScriptsEvent.ConfirmCreateScript) },
                        enabled = !modal.isSaving,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_create))
                    }
                },
            ) {
                OutlinedTextField(
                    value = modal.nameDraft,
                    onValueChange = { onEvent(UserScriptsEvent.UpdateCreateScriptDraft(name = it)) },
                    enabled = !modal.isSaving,
                    label = { Text(text = stringResource(R.string.admin_modal_create_script_name_label)) },
                    placeholder = { Text(text = stringResource(R.string.admin_modal_create_script_name_placeholder)) },
                    singleLine = true,
                    isError = modal.error != null,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = modal.matchDraft,
                    onValueChange = { onEvent(UserScriptsEvent.UpdateCreateScriptDraft(matchPattern = it)) },
                    enabled = !modal.isSaving,
                    label = { Text(text = stringResource(R.string.admin_modal_create_script_match_label)) },
                    placeholder = { Text(text = stringResource(R.string.admin_modal_create_script_match_placeholder)) },
                    singleLine = true,
                    isError = modal.error != null,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = { if (!modal.isSaving) onEvent(UserScriptsEvent.ConfirmCreateScript) },
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                ModalCheckboxRow(
                    title = stringResource(R.string.admin_modal_create_script_open_editor),
                    checked = modal.openEditorAfterCreate,
                    enabled = !modal.isSaving,
                    onCheckedChange = {
                        onEvent(UserScriptsEvent.UpdateCreateScriptDraft(openEditorAfterCreate = it))
                    },
                )
                if (modal.isSaving) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                ModalErrorText(error = modal.error)
            }
        }

        is UserScriptsModal.ManageLiteAppAssignments -> {
            val isCompatible = userScriptsState.scripts
                .firstOrNull { it.fileName == modal.fileName }
                ?.isCompatible ?: true

            AdminModalFrame(
                title = stringResource(R.string.admin_modal_assign_scripts_title, modal.displayName),
                onDismiss = dismiss,
                modifier = modifier,
                actions = {
                    TextButton(
                        onClick = dismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_cancel))
                    }
                    Button(
                        onClick = { onEvent(UserScriptsEvent.SaveAssignments) },
                        enabled = !modal.isSaving,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_save))
                    }
                },
            ) {
                if (!isCompatible) {
                    ModalStatusBanner(
                        text = stringResource(R.string.admin_modal_assign_scripts_incompatible),
                        isError = true,
                        isLiveRegion = true,
                    )
                }
                if (userScriptsState.allLiteApps.isEmpty()) {
                    Text(
                        text = stringResource(R.string.admin_modal_assign_scripts_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    userScriptsState.allLiteApps.forEachIndexed { index, app ->
                        if (index > 0) HorizontalDivider()
                        ModalCheckboxRow(
                            title = app.name,
                            checked = app.key in modal.selectedKeys,
                            enabled = !modal.isSaving,
                            onCheckedChange = {
                                onEvent(UserScriptsEvent.ToggleAssignmentTarget(app.key))
                            },
                            trailingContent = {
                                SandboxBadge(sandbox = app.sandbox, customLabel = null)
                            },
                        )
                    }
                }
                if (modal.isSaving) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }

        is UserScriptsModal.ConfirmDeleteScript -> {
            val message = if (modal.attachedCount > 0) {
                pluralStringResource(
                    R.plurals.admin_userscript_delete_attached_apps,
                    modal.attachedCount,
                    modal.displayName,
                    modal.fileName,
                    modal.attachedCount,
                )
            } else {
                stringResource(R.string.admin_modal_delete_script_message, modal.displayName, modal.fileName)
            }
            AdminConfirmModal(
                title = stringResource(R.string.admin_modal_delete_script_title),
                message = message,
                confirmLabel = stringResource(R.string.admin_action_delete),
                destructive = true,
                onConfirm = { onEvent(UserScriptsEvent.ConfirmDeleteScript) },
                onDismiss = dismiss,
                modifier = modifier,
            )
        }

        is UserScriptsModal.InstallFromUrl -> {
            AdminModalFrame(
                title = stringResource(R.string.admin_modal_install_url_title),
                onDismiss = dismiss,
                modifier = modifier,
                actions = {
                    TextButton(
                        onClick = dismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_cancel))
                    }
                    Button(
                        onClick = { onEvent(UserScriptsEvent.ConfirmFetchInstallFromUrl) },
                        enabled = !modal.isFetching && modal.urlDraft.isNotBlank(),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_fetch))
                    }
                },
            ) {
                OutlinedTextField(
                    value = modal.urlDraft,
                    onValueChange = { onEvent(UserScriptsEvent.UpdateInstallUrlDraft(it)) },
                    enabled = !modal.isFetching,
                    label = { Text(text = stringResource(R.string.admin_modal_install_url_label)) },
                    placeholder = { Text(text = stringResource(R.string.admin_modal_install_url_placeholder)) },
                    singleLine = true,
                    isError = modal.error != null,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            if (!modal.isFetching && modal.urlDraft.isNotBlank()) {
                                onEvent(UserScriptsEvent.ConfirmFetchInstallFromUrl)
                            }
                        },
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.admin_modal_install_url_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (modal.isFetching) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                ModalErrorText(error = modal.error)
            }
        }

        is UserScriptsModal.ReviewExternalScript -> {
            AdminModalFrame(
                title = stringResource(R.string.admin_modal_review_script_title),
                onDismiss = dismiss,
                modifier = modifier,
                actions = {
                    TextButton(
                        onClick = dismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_cancel))
                    }
                    Button(
                        onClick = { onEvent(UserScriptsEvent.ConfirmReviewInstall) },
                        enabled = modal.isCompatible && !modal.isSaving,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_install))
                    }
                },
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = modal.parsedDisplayName,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (!modal.parsedVersion.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ) {
                            Text(
                                text = stringResource(R.string.admin_userscripts_version_prefix, modal.parsedVersion),
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }
                    UserScriptCompatibilityBadge(isCompatible = modal.isCompatible)
                }

                if (!modal.suggestedFileName.isNullOrBlank()) {
                    Text(
                        text = stringResource(R.string.admin_modal_review_filename, modal.suggestedFileName),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Text(
                    text = stringResource(runAtLabelRes(modal.runAt)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (!modal.isCompatible) {
                    ModalStatusBanner(
                        text = modal.error?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.admin_userscripts_incompatible_note),
                        isError = true,
                        isLiveRegion = true,
                    )
                }

                Text(
                    text = stringResource(R.string.admin_modal_review_matches_heading),
                    style = MaterialTheme.typography.labelLarge,
                )
                Text(
                    text = if (modal.matchPatterns.isEmpty()) {
                        stringResource(R.string.admin_userscripts_no_matches)
                    } else {
                        modal.matchPatterns.joinToString("\n")
                    },
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Text(
                    text = stringResource(R.string.admin_modal_review_source_heading),
                    style = MaterialTheme.typography.labelLarge,
                )
                ScriptSourcePreviewBox(rawSource = modal.rawSource)

                if (modal.isCompatible && modal.attachTargets.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.admin_modal_review_attach_heading),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    modal.attachTargets.forEachIndexed { index, app ->
                        if (index > 0) HorizontalDivider()
                        ModalCheckboxRow(
                            title = app.name,
                            checked = app.key in modal.selectedAttachKeys,
                            enabled = !modal.isSaving,
                            onCheckedChange = {
                                onEvent(UserScriptsEvent.ToggleExternalReviewTarget(app.key))
                            },
                            trailingContent = {
                                SandboxBadge(sandbox = app.sandbox, customLabel = null)
                            },
                        )
                    }
                }

                if (modal.isSaving) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (modal.isCompatible) {
                    ModalErrorText(error = modal.error)
                }
            }
        }

        is UserScriptsModal.PreviewLibraryScript -> {
            val isInstalled = userScriptLibraryState.items
                .firstOrNull { it.item.id == modal.item.id }
                ?.let(::isUserScriptLibraryInstalled)
                ?: userScriptsState.scripts.any {
                    it.fileName.equals(modal.item.fileName, ignoreCase = true) ||
                        it.displayName.trim().equals(modal.item.name.trim(), ignoreCase = true)
                }

            AdminModalFrame(
                title = stringResource(R.string.admin_modal_preview_library_title),
                onDismiss = dismiss,
                modifier = modifier,
                actions = {
                    TextButton(
                        onClick = dismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_cancel))
                    }
                    Button(
                        onClick = { onEvent(UserScriptsEvent.ConfirmInstallLibraryScript) },
                        enabled = modal.isCompatible && !modal.isInstalling,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(
                            text = stringResource(
                                if (isInstalled) {
                                    R.string.admin_action_reinstall
                                } else {
                                    R.string.admin_action_install
                                },
                            ),
                        )
                    }
                },
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = modal.item.name,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ) {
                        Text(
                            text = modal.item.category,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ) {
                        Text(
                            text = stringResource(R.string.admin_userscripts_version_prefix, modal.item.version),
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                    UserScriptCompatibilityBadge(isCompatible = modal.isCompatible)
                }

                Text(
                    text = modal.item.fileName,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!modal.item.author.isNullOrBlank()) {
                    Text(
                        text = stringResource(R.string.admin_userscripts_library_author, modal.item.author.orEmpty()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = modal.item.matchSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (modal.item.description.isNotBlank()) {
                    Text(
                        text = modal.item.description,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }

                if (isInstalled) {
                    ModalStatusBanner(
                        text = stringResource(R.string.admin_modal_preview_reinstall_note),
                        isError = false,
                    )
                }
                if (!modal.isCompatible) {
                    ModalStatusBanner(
                        text = modal.error?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.admin_userscripts_incompatible_note),
                        isError = true,
                        isLiveRegion = true,
                    )
                }

                Text(
                    text = stringResource(R.string.admin_modal_review_source_heading),
                    style = MaterialTheme.typography.labelLarge,
                )
                ScriptSourcePreviewBox(rawSource = modal.rawSource)

                if (modal.isInstalling) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (modal.isCompatible) {
                    ModalErrorText(error = modal.error)
                }
            }
        }

        is UserScriptsModal.CustomUserScriptCatalogUrl -> {
            CustomCatalogUrlModal(
                title = stringResource(R.string.admin_modal_custom_scripts_catalog_title),
                label = stringResource(R.string.admin_modal_custom_scripts_catalog_label),
                placeholder = stringResource(R.string.admin_modal_custom_scripts_catalog_placeholder),
                draftUrl = modal.draftUrl,
                error = modal.error,
                isSubmitting = modal.isValidating,
                onDraftChange = { onEvent(UserScriptsEvent.UpdateCustomCatalogUrlDraft(it)) },
                onUseBundled = { onEvent(UserScriptsEvent.ResetCustomCatalogUrl) },
                onSave = { onEvent(UserScriptsEvent.SaveCustomCatalogUrl) },
                onDismiss = dismiss,
                modifier = modifier,
            )
        }

        is UserScriptsModal.ConfirmDiscardEditorChanges -> {
            AdminConfirmModal(
                title = stringResource(R.string.admin_modal_discard_editor_title),
                message = stringResource(R.string.admin_modal_discard_editor_message, modal.fileName),
                confirmLabel = stringResource(R.string.admin_action_discard),
                destructive = true,
                onConfirm = { onEvent(UserScriptsEvent.ConfirmDiscardEditor) },
                onDismiss = dismiss,
                modifier = modifier,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BackupRestoreModalContent(
    modal: BackupRestoreModal,
    onEvent: (BackupRestoreEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dismiss = { onEvent(BackupRestoreEvent.DismissModal) }

    when (modal) {
        is BackupRestoreModal.ExportOptions -> {
            val isSingle = modal.targetKey != null
            AdminModalFrame(
                title = stringResource(
                    if (isSingle) {
                        R.string.admin_modal_export_single_title
                    } else {
                        R.string.admin_modal_export_batch_title
                    },
                ),
                onDismiss = dismiss,
                modifier = modifier,
                actions = {
                    TextButton(
                        onClick = dismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_cancel))
                    }
                    Button(
                        onClick = { onEvent(BackupRestoreEvent.ConfirmExportOptions) },
                        enabled = modal.totalCount > 0,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_export))
                    }
                },
            ) {
                val summaryText = if (isSingle) {
                    stringResource(R.string.admin_modal_export_single_summary, modal.targetName.orEmpty())
                } else {
                    pluralStringResource(
                        R.plurals.admin_backup_export_batch_summary,
                        modal.totalCount,
                        modal.totalCount,
                    )
                }
                Text(
                    text = summaryText,
                    style = MaterialTheme.typography.bodyMedium,
                )

                AdminGroupCard {
                    AdminSwitchRow(
                        title = stringResource(R.string.admin_modal_export_encrypt_toggle),
                        subtitle = stringResource(R.string.admin_modal_export_encrypt_desc),
                        iconRes = CoreUiR.drawable.ic_litebox_lock,
                        checked = modal.encryptWithPassphrase,
                        onCheckedChange = { onEvent(BackupRestoreEvent.ToggleEncryptExport(it)) },
                    )
                }

                if (modal.encryptWithPassphrase) {
                    PassphraseField(
                        value = modal.passphraseDraft,
                        label = stringResource(R.string.admin_modal_export_passphrase_label),
                        isError = modal.error != null,
                        enabled = true,
                        imeAction = ImeAction.Next,
                        onValueChange = { onEvent(BackupRestoreEvent.UpdateExportPassphrase(it)) },
                    )
                    PassphraseField(
                        value = modal.confirmPassphraseDraft,
                        label = stringResource(R.string.admin_modal_export_confirm_passphrase_label),
                        isError = modal.error != null,
                        enabled = true,
                        imeAction = ImeAction.Done,
                        onDone = {
                            if (modal.totalCount > 0) {
                                onEvent(BackupRestoreEvent.ConfirmExportOptions)
                            }
                        },
                        onValueChange = { onEvent(BackupRestoreEvent.UpdateExportConfirmPassphrase(it)) },
                    )
                }

                ModalErrorText(error = modal.error)
            }
        }

        is BackupRestoreModal.RestorePassphrasePrompt -> {
            AdminModalFrame(
                title = stringResource(R.string.admin_modal_restore_passphrase_title),
                onDismiss = dismiss,
                modifier = modifier,
                actions = {
                    TextButton(
                        onClick = dismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_cancel))
                    }
                    OutlinedButton(
                        onClick = { onEvent(BackupRestoreEvent.SkipEncryptedAndContinue) },
                        enabled = !modal.isDecrypting,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_modal_restore_skip_encrypted))
                    }
                    Button(
                        onClick = { onEvent(BackupRestoreEvent.SubmitRestorePassphrase) },
                        enabled = !modal.isDecrypting,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_unlock))
                    }
                },
            ) {
                Text(
                    text = pluralStringResource(
                        R.plurals.admin_restore_locked_archives_count,
                        modal.lockedCount,
                        modal.lockedCount,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (modal.decodedSoFarCount > 0) {
                    Text(
                        text = pluralStringResource(
                            R.plurals.admin_restore_decoded_so_far_count,
                            modal.decodedSoFarCount,
                            modal.decodedSoFarCount,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                PassphraseField(
                    value = modal.passphraseDraft,
                    label = stringResource(R.string.admin_modal_restore_passphrase_label),
                    isError = modal.error != null,
                    enabled = !modal.isDecrypting,
                    imeAction = ImeAction.Done,
                    onDone = {
                        if (!modal.isDecrypting) {
                            onEvent(BackupRestoreEvent.SubmitRestorePassphrase)
                        }
                    },
                    onValueChange = { onEvent(BackupRestoreEvent.UpdateRestorePassphrase(it)) },
                )

                if (modal.isDecrypting) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                ModalErrorText(error = modal.error)
            }
        }

        is BackupRestoreModal.RestorePreview -> {
            val conflictCount = remember(modal.items) { modal.items.count { it.conflictsWithExisting } }
            val allMissingScripts = remember(modal.items) {
                modal.items.flatMap { it.missingUserScripts }.distinct()
            }

            AdminModalFrame(
                title = stringResource(R.string.admin_modal_restore_preview_title),
                onDismiss = dismiss,
                modifier = modifier,
                actions = {
                    TextButton(
                        onClick = dismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_cancel))
                    }
                    Button(
                        onClick = { onEvent(BackupRestoreEvent.ConfirmApplyRestore) },
                        enabled = !modal.isApplying && modal.items.isNotEmpty(),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_restore))
                    }
                },
            ) {
                Text(
                    text = pluralStringResource(
                        R.plurals.admin_restore_preview_ready_count,
                        modal.items.size,
                        modal.items.size,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )

                if (conflictCount > 0) {
                    Text(
                        text = pluralStringResource(
                            R.plurals.admin_restore_conflicts_count,
                            conflictCount,
                            conflictCount,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                if (modal.skippedFileNames.isNotEmpty()) {
                    ModalStatusBanner(
                        text = stringResource(
                            R.string.admin_modal_restore_skipped_files,
                            modal.skippedFileNames.joinToString(", "),
                        ),
                        isError = true,
                    )
                }

                if (allMissingScripts.isNotEmpty()) {
                    ModalStatusBanner(
                        text = stringResource(
                            R.string.admin_modal_restore_missing_scripts_warning,
                            allMissingScripts.joinToString(", "),
                        ),
                        isError = true,
                    )
                }

                Text(
                    text = stringResource(R.string.admin_modal_restore_policy_heading),
                    style = MaterialTheme.typography.labelLarge,
                )
                AdminGroupCard {
                    Column(modifier = Modifier.selectableGroup()) {
                        RestoreConflictPolicy.entries.forEachIndexed { index, policy ->
                            if (index > 0) HorizontalDivider()
                            val (titleRes, descRes) = when (policy) {
                                RestoreConflictPolicy.SKIP ->
                                    R.string.admin_modal_restore_policy_skip to
                                        R.string.admin_modal_restore_policy_skip_desc
                                RestoreConflictPolicy.OVERWRITE ->
                                    R.string.admin_modal_restore_policy_overwrite to
                                        R.string.admin_modal_restore_policy_overwrite_desc
                                RestoreConflictPolicy.IMPORT_AS_COPY ->
                                    R.string.admin_modal_restore_policy_copy to
                                        R.string.admin_modal_restore_policy_copy_desc
                            }
                            AdminRadioOptionRow(
                                title = stringResource(titleRes),
                                subtitle = stringResource(descRes),
                                selected = modal.conflictPolicy == policy,
                                enabled = !modal.isApplying,
                                onClick = { onEvent(BackupRestoreEvent.SelectConflictPolicy(policy)) },
                            )
                        }
                    }
                }

                modal.items.forEach { candidate ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = candidate.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                SandboxBadge(sandbox = candidate.sandbox, customLabel = null)
                                if (candidate.conflictsWithExisting) {
                                    Surface(
                                        shape = RoundedCornerShape(50),
                                        color = MaterialTheme.colorScheme.errorContainer,
                                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                    ) {
                                        Text(
                                            text = stringResource(R.string.admin_modal_restore_conflict_badge),
                                            style = MaterialTheme.typography.labelSmall,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                                if (candidate.hasIcon) {
                                    Surface(
                                        shape = RoundedCornerShape(50),
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    ) {
                                        Text(
                                            text = stringResource(R.string.admin_modal_restore_has_icon_badge),
                                            style = MaterialTheme.typography.labelSmall,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                            }
                            Text(
                                text = candidate.startUrl,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = stringResource(
                                    R.string.admin_modal_restore_source_file,
                                    candidate.sourceFileName,
                                ),
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (candidate.missingUserScripts.isNotEmpty()) {
                                Text(
                                    text = stringResource(
                                        R.string.admin_modal_restore_missing_scripts_warning,
                                        candidate.missingUserScripts.joinToString(", "),
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }

                if (modal.isApplying) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }

        is BackupRestoreModal.BackupResultSummary -> {
            val hasFailures = modal.failedNames.isNotEmpty()
            val primaryCountText = pluralStringResource(
                if (modal.isRestore) {
                    R.plurals.admin_backup_summary_restored_count
                } else {
                    R.plurals.admin_backup_summary_exported_count
                },
                modal.succeededCount,
                modal.succeededCount,
            )
            val statusMessage = if (modal.skippedCount > 0) {
                "$primaryCountText ${
                    pluralStringResource(
                        R.plurals.admin_backup_summary_skipped_count,
                        modal.skippedCount,
                        modal.skippedCount,
                    )
                }"
            } else {
                primaryCountText
            }

            AdminModalFrame(
                title = stringResource(
                    if (modal.isRestore) {
                        R.string.admin_modal_restore_result_title
                    } else {
                        R.string.admin_modal_backup_result_title
                    },
                ),
                onDismiss = dismiss,
                modifier = modifier,
                actions = {
                    Button(
                        onClick = dismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(text = stringResource(R.string.admin_action_close))
                    }
                },
            ) {
                ModalStatusBanner(
                    text = statusMessage,
                    isError = modal.succeededCount == 0 && hasFailures,
                    isLiveRegion = true,
                )

                if (hasFailures) {
                    Text(
                        text = stringResource(R.string.admin_modal_summary_failed_heading),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    ModalStatusBanner(
                        text = modal.failedNames.joinToString("\n"),
                        isError = true,
                    )
                }

                if (modal.missingUserScripts.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.admin_modal_summary_missing_scripts_heading),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Text(
                        text = stringResource(R.string.admin_modal_summary_missing_scripts_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ModalStatusBanner(
                        text = modal.missingUserScripts.joinToString("\n"),
                        isError = true,
                    )
                }
            }
        }
    }
}

@Composable
private fun ModalCheckboxRow(
    title: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    trailingContent: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Checkbox,
                onValueChange = onCheckedChange,
            )
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
        )
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        trailingContent?.invoke()
    }
}

@Composable
private fun ScriptSourcePreviewBox(rawSource: String) {
    val snippet = remember(rawSource) {
        if (rawSource.length > MAX_PREVIEW_SOURCE_CHARS) {
            rawSource.take(MAX_PREVIEW_SOURCE_CHARS) + "\n…"
        } else {
            rawSource
        }
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Text(
            text = snippet,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier.padding(10.dp),
        )
    }
}

@Composable
private fun ModalStatusBanner(
    text: String,
    isError: Boolean,
    isLiveRegion: Boolean = false,
) {
    val containerColor = if (isError) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val contentColor = if (isError) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = containerColor,
        contentColor = contentColor,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                painter = painterResource(
                    if (isError) CoreUiR.drawable.ic_litebox_warning else CoreUiR.drawable.ic_litebox_info,
                ),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                modifier = if (isLiveRegion) {
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                } else {
                    Modifier
                },
            )
        }
    }
}

@Composable
private fun PassphraseField(
    value: String,
    label: String,
    isError: Boolean,
    enabled: Boolean,
    imeAction: ImeAction,
    onValueChange: (String) -> Unit,
    onDone: () -> Unit = {},
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        label = { Text(text = label) },
        singleLine = true,
        isError = isError,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            autoCorrectEnabled = false,
            imeAction = imeAction,
        ),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ModalActionRowCard(
    @DrawableRes iconRes: Int,
    label: String,
    onClick: () -> Unit,
    destructive: Boolean = false,
) {
    val shape = RoundedCornerShape(12.dp)
    val contentColor = if (destructive) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(shape)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = if (destructive) contentColor else MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                color = contentColor,
            )
        }
    }
}

@Composable
private fun AdminConfirmModal(
    title: String,
    message: String,
    confirmLabel: String,
    destructive: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AdminModalFrame(
        title = title,
        onDismiss = onDismiss,
        modifier = modifier,
        actions = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(R.string.admin_action_cancel))
            }
            Button(
                onClick = onConfirm,
                colors = if (destructive) {
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    )
                } else {
                    ButtonDefaults.buttonColors()
                },
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = confirmLabel)
            }
        },
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun AdminSingleInputModal(
    title: String,
    label: String,
    value: String,
    error: String?,
    confirmLabel: String,
    onValueChange: (String) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    helperText: String? = null,
    headerContent: (@Composable () -> Unit)? = null,
) {
    AdminModalFrame(
        title = title,
        onDismiss = onDismiss,
        modifier = modifier,
        actions = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(R.string.admin_action_cancel))
            }
            Button(
                onClick = onConfirm,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = confirmLabel)
            }
        },
    ) {
        headerContent?.invoke()
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(text = label) },
            singleLine = true,
            isError = error != null,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onConfirm() }),
            modifier = Modifier.fillMaxWidth(),
        )
        if (!helperText.isNullOrBlank()) {
            Text(
                text = helperText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        ModalErrorText(error = error)
    }
}

@Composable
private fun CustomCatalogUrlModal(
    title: String,
    label: String,
    placeholder: String,
    draftUrl: String,
    error: String?,
    isSubmitting: Boolean,
    onDraftChange: (String) -> Unit,
    onUseBundled: () -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AdminModalFrame(
        title = title,
        onDismiss = onDismiss,
        modifier = modifier,
        actions = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(R.string.admin_action_cancel))
            }
            OutlinedButton(
                onClick = onUseBundled,
                enabled = !isSubmitting,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(R.string.admin_modal_custom_catalog_use_bundled))
            }
            Button(
                onClick = onSave,
                enabled = !isSubmitting,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(R.string.admin_action_save))
            }
        },
    ) {
        OutlinedTextField(
            value = draftUrl,
            onValueChange = onDraftChange,
            enabled = !isSubmitting,
            label = { Text(text = label) },
            placeholder = { Text(text = placeholder) },
            singleLine = true,
            isError = error != null,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(
                onDone = { if (!isSubmitting) onSave() },
            ),
            modifier = Modifier.fillMaxWidth(),
        )
        if (isSubmitting) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        ModalErrorText(error = error)
    }
}

@Composable
private fun OpenSourceLicensesModal(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AdminModalFrame(
        title = stringResource(R.string.admin_modal_licenses_title),
        onDismiss = onDismiss,
        modifier = modifier,
        actions = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(R.string.admin_action_close))
            }
        },
    ) {
        Text(
            text = stringResource(R.string.admin_modal_licenses_intro),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OPEN_SOURCE_NOTICES.forEachIndexed { index, notice ->
            if (index > 0) HorizontalDivider()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = notice.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = notice.license,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ModalErrorText(error: String?) {
    if (error.isNullOrBlank()) return
    Text(
        text = error,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

private data class OpenSourceNotice(
    val name: String,
    val license: String,
)

private val OPEN_SOURCE_NOTICES: List<OpenSourceNotice> = listOf(
    OpenSourceNotice("AndroidX & Jetpack Compose / Material 3 / Navigation", "Apache License 2.0"),
    OpenSourceNotice("AndroidX Room, WorkManager, WebKit & Core KTX", "Apache License 2.0"),
    OpenSourceNotice("Kotlin, Coroutines & kotlinx.serialization", "Apache License 2.0"),
    OpenSourceNotice("SQLDelight", "Apache License 2.0"),
    OpenSourceNotice("OkHttp & Okio", "Apache License 2.0"),
    OpenSourceNotice("Coil 3", "Apache License 2.0"),
    OpenSourceNotice("AndroidSVG", "Apache License 2.0"),
    OpenSourceNotice("ProcessPhoenix", "Apache License 2.0"),
    OpenSourceNotice("Java Native Access (JNA)", "Apache License 2.0 / LGPL-2.1-or-later"),
    OpenSourceNotice("UniFFI (uniffi-rs)", "Mozilla Public License 2.0"),
    OpenSourceNotice("Public Suffix List (publicsuffix.org)", "Mozilla Public License 2.0"),
    OpenSourceNotice("Rust Crates (aes-gcm, argon2, feed-rs, md-5, rand, regex, scraper, serde, serde_json, sha2, thiserror, url, zip)", "MIT / Apache License 2.0"),
)
