package com.litebox.feature.browser.settings.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.litebox.core.ui.blocker.AddBlockListModal
import com.litebox.core.ui.fonts.FontPickerSheet
import com.litebox.core.ui.sandbox.SandboxPickerSheet
import com.litebox.feature.browser.R
import com.litebox.feature.browser.settings.LiteAppSettingsEvent
import com.litebox.feature.browser.settings.LiteAppSettingsModal
import com.litebox.feature.browser.settings.LiteAppSettingsUiState
import com.litebox.feature.browser.settings.SettingsValidationError
import com.litebox.core.ui.R as CoreUiR

/**
 * Renders all 11 [LiteAppSettingsModal] dialogs and sheets strictly as in-window Compose overlays
 * above the settings `NavHost`, delegating shared pickers/modals to `:core:ui`.
 */
@Composable
fun LiteAppSettingsModalHost(
    modal: LiteAppSettingsModal?,
    settingsState: LiteAppSettingsUiState,
    onEvent: (LiteAppSettingsEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (modal == null) return

    when (modal) {
        is LiteAppSettingsModal.EditIdentity -> EditIdentityModal(modal, onEvent, modifier)
        is LiteAppSettingsModal.IconActions -> IconActionsModal(modal, onEvent, modifier)
        LiteAppSettingsModal.SandboxPicker -> SandboxPickerSheet(
            selectedSandbox = settingsState.sandbox,
            sandboxLabels = settingsState.sandboxLabels,
            onSelectSandbox = { onEvent(LiteAppSettingsEvent.SelectSandbox(it)) },
            onDismiss = { onEvent(LiteAppSettingsEvent.DismissModal) },
            modifier = modifier,
        )
        LiteAppSettingsModal.ReaderFontPicker -> FontPickerSheet(
            fonts = settingsState.installedFonts,
            selectedFontPath = settingsState.selectedReaderFontPath,
            isDownloading = settingsState.isDownloadingFonts,
            allowDownloads = !settingsState.isIncognito,
            errorMessage = settingsState.fontDownloadError,
            onSelectFont = { onEvent(LiteAppSettingsEvent.SelectReaderFont(it)) },
            onDownloadBundledFonts = { onEvent(LiteAppSettingsEvent.DownloadReaderFonts) },
            onDismiss = { onEvent(LiteAppSettingsEvent.DismissModal) },
            modifier = modifier,
        )
        is LiteAppSettingsModal.ConfirmDeleteLiteApp -> ConfirmDeleteLiteAppModal(modal, onEvent, modifier)
        is LiteAppSettingsModal.EditUserAgentPreset -> EditUserAgentPresetModal(modal, onEvent, modifier)
        is LiteAppSettingsModal.AddTag -> AddTagModal(modal, onEvent, modifier)
        is LiteAppSettingsModal.EditEndpoint -> EditEndpointModal(modal, settingsState, onEvent, modifier)
        is LiteAppSettingsModal.ConfirmDeleteEndpoint -> ConfirmDeleteEndpointModal(modal, onEvent, modifier)
        is LiteAppSettingsModal.AddBlockList -> {
            val validationText = modal.validationError?.let {
                stringResource(SettingsUiPolicy.validationErrorMessageRes(it))
            }
            AddBlockListModal(
                name = modal.name,
                url = modal.url,
                validationError = SettingsUiPolicy.resolveBlockListModalError(validationText, modal.errorMessage),
                isSubmitting = modal.isSubmitting,
                onNameChange = { onEvent(LiteAppSettingsEvent.UpdateAddBlockListFields(it, modal.url)) },
                onUrlChange = { onEvent(LiteAppSettingsEvent.UpdateAddBlockListFields(modal.name, it)) },
                onConfirm = { onEvent(LiteAppSettingsEvent.SubmitAddBlockList) },
                onDismiss = { onEvent(LiteAppSettingsEvent.DismissModal) },
                modifier = modifier,
            )
        }
        is LiteAppSettingsModal.ConfirmDeleteBlockList -> ConfirmDeleteBlockListModal(modal, onEvent, modifier)
    }
}

@Composable
private fun EditIdentityModal(
    modal: LiteAppSettingsModal.EditIdentity,
    onEvent: (LiteAppSettingsEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val focusManager = LocalFocusManager.current
    val dismiss = { onEvent(LiteAppSettingsEvent.DismissModal) }
    val save = { onEvent(LiteAppSettingsEvent.SaveIdentity(modal.name, modal.startUrl)) }
    val nameError = modal.validationError == SettingsValidationError.NAME_BLANK ||
        modal.validationError == SettingsValidationError.NAME_TOO_LONG
    val urlError = modal.validationError == SettingsValidationError.URL_INVALID

    InWindowSettingsModalShell(
        title = stringResource(R.string.settings_modal_edit_identity_title),
        onDismiss = dismiss,
        modifier = modifier,
        actions = {
            TextButton(
                onClick = dismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(CoreUiR.string.cancel))
            }
            Button(
                onClick = save,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(R.string.dialog_save))
            }
        },
    ) {
        OutlinedTextField(
            value = modal.name,
            onValueChange = { onEvent(LiteAppSettingsEvent.UpdateEditIdentityFields(it, modal.startUrl)) },
            label = { Text(text = stringResource(R.string.settings_modal_identity_name_label)) },
            isError = nameError,
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = modal.startUrl,
            onValueChange = { onEvent(LiteAppSettingsEvent.UpdateEditIdentityFields(modal.name, it)) },
            label = { Text(text = stringResource(R.string.settings_modal_identity_url_label)) },
            isError = urlError,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { save() }),
            modifier = Modifier.fillMaxWidth(),
        )
        ValidationErrorText(error = modal.validationError)
    }
}

@Composable
private fun IconActionsModal(
    modal: LiteAppSettingsModal.IconActions,
    onEvent: (LiteAppSettingsEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dismiss = { onEvent(LiteAppSettingsEvent.DismissModal) }

    InWindowSettingsModalShell(
        title = stringResource(R.string.settings_modal_icon_title),
        onDismiss = dismiss,
        modifier = modifier,
        actions = {
            TextButton(
                onClick = dismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(CoreUiR.string.close))
            }
        },
    ) {
        if (modal.isUpdatingIcon) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        IconActionOptionCard(
            iconRes = CoreUiR.drawable.ic_litebox_image,
            title = stringResource(R.string.settings_modal_icon_pick_device),
            subtitle = stringResource(R.string.settings_modal_icon_pick_device_desc),
            enabled = !modal.isUpdatingIcon,
            onClick = { onEvent(LiteAppSettingsEvent.RequestPickIconFromDevice) },
        )

        val discoveredUrl = modal.discoveredFaviconUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (discoveredUrl != null) {
            IconActionOptionCard(
                iconRes = CoreUiR.drawable.ic_litebox_download,
                title = stringResource(R.string.settings_modal_icon_use_page_favicon),
                subtitle = discoveredUrl,
                enabled = !modal.isUpdatingIcon,
                onClick = { onEvent(LiteAppSettingsEvent.FetchDiscoveredFavicon) },
            )
        }

        if (modal.hasCustomIcon) {
            IconActionOptionCard(
                iconRes = CoreUiR.drawable.ic_litebox_refresh,
                title = stringResource(R.string.settings_modal_icon_reset_monogram),
                subtitle = stringResource(R.string.settings_modal_icon_reset_monogram_desc),
                enabled = !modal.isUpdatingIcon,
                onClick = { onEvent(LiteAppSettingsEvent.ResetIconToMonogram) },
            )
        }
    }
}

@Composable
private fun IconActionOptionCard(
    @DrawableRes iconRes: Int,
    title: String,
    subtitle: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer { alpha = if (enabled) 1f else 0.38f },
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(shape)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp),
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
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ConfirmDeleteLiteAppModal(
    modal: LiteAppSettingsModal.ConfirmDeleteLiteApp,
    onEvent: (LiteAppSettingsEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dismiss = { onEvent(LiteAppSettingsEvent.DismissModal) }
    val appLabel = modal.liteAppName.trim().ifEmpty {
        stringResource(R.string.browser_default_lite_app)
    }

    InWindowSettingsModalShell(
        title = stringResource(R.string.settings_modal_delete_app_title),
        onDismiss = dismiss,
        modifier = modifier,
        actions = {
            TextButton(
                onClick = dismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(CoreUiR.string.cancel))
            }
            Button(
                onClick = { onEvent(LiteAppSettingsEvent.ConfirmDeleteLiteApp) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(R.string.settings_delete))
            }
        },
    ) {
        Text(
            text = stringResource(R.string.settings_modal_delete_app_message, appLabel),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun EditUserAgentPresetModal(
    modal: LiteAppSettingsModal.EditUserAgentPreset,
    onEvent: (LiteAppSettingsEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val focusManager = LocalFocusManager.current
    val dismiss = { onEvent(LiteAppSettingsEvent.DismissModal) }
    val save = {
        onEvent(
            LiteAppSettingsEvent.SaveUserAgentPreset(
                editingId = modal.editingId,
                title = modal.title,
                userAgent = modal.userAgent,
            ),
        )
    }
    val titleRes = if (modal.editingId == null) {
        R.string.settings_modal_ua_add_title
    } else {
        R.string.settings_modal_ua_edit_title
    }
    val titleError = modal.validationError == SettingsValidationError.USER_AGENT_TITLE_BLANK ||
        modal.validationError == SettingsValidationError.USER_AGENT_TITLE_TOO_LONG
    val uaError = modal.validationError == SettingsValidationError.USER_AGENT_BLANK ||
        modal.validationError == SettingsValidationError.USER_AGENT_TOO_LONG ||
        modal.validationError == SettingsValidationError.USER_AGENT_DUPLICATE

    InWindowSettingsModalShell(
        title = stringResource(titleRes),
        onDismiss = dismiss,
        modifier = modifier,
        actions = {
            TextButton(
                onClick = dismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(CoreUiR.string.cancel))
            }
            Button(
                onClick = save,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(R.string.dialog_save))
            }
        },
    ) {
        OutlinedTextField(
            value = modal.title,
            onValueChange = { onEvent(LiteAppSettingsEvent.UpdateEditUserAgentPresetFields(it, modal.userAgent)) },
            label = { Text(text = stringResource(R.string.settings_modal_ua_title_label)) },
            isError = titleError,
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = modal.userAgent,
            onValueChange = { onEvent(LiteAppSettingsEvent.UpdateEditUserAgentPresetFields(modal.title, it)) },
            label = { Text(text = stringResource(R.string.settings_modal_ua_value_label)) },
            isError = uaError,
            minLines = 2,
            maxLines = 4,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { save() }),
            modifier = Modifier.fillMaxWidth(),
        )
        ValidationErrorText(error = modal.validationError)
    }
}

@Composable
private fun AddTagModal(
    modal: LiteAppSettingsModal.AddTag,
    onEvent: (LiteAppSettingsEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dismiss = { onEvent(LiteAppSettingsEvent.DismissModal) }
    val submit = { onEvent(LiteAppSettingsEvent.CreateAndAssignTag(modal.name)) }

    InWindowSettingsModalShell(
        title = stringResource(R.string.settings_modal_add_tag_title),
        onDismiss = dismiss,
        modifier = modifier,
        actions = {
            TextButton(
                onClick = dismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(CoreUiR.string.cancel))
            }
            Button(
                onClick = submit,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(R.string.settings_add))
            }
        },
    ) {
        OutlinedTextField(
            value = modal.name,
            onValueChange = { onEvent(LiteAppSettingsEvent.UpdateAddTagName(it)) },
            label = { Text(text = stringResource(R.string.settings_modal_add_tag_label)) },
            isError = modal.validationError != null,
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() }),
            modifier = Modifier.fillMaxWidth(),
        )
        ValidationErrorText(error = modal.validationError)
    }
}

@Composable
private fun EditEndpointModal(
    modal: LiteAppSettingsModal.EditEndpoint,
    settingsState: LiteAppSettingsUiState,
    onEvent: (LiteAppSettingsEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val focusManager = LocalFocusManager.current
    val meta = SettingsUiPolicy.endpointRoleMetadata(modal.role)
    val roleTitle = stringResource(meta.titleRes)
    val dialogTitle = stringResource(
        if (modal.editingId == null) {
            R.string.settings_modal_endpoint_add_title
        } else {
            R.string.settings_modal_endpoint_edit_title
        },
        roleTitle,
    )
    val dismiss = { onEvent(LiteAppSettingsEvent.DismissModal) }
    val save = {
        onEvent(
            LiteAppSettingsEvent.SaveEndpoint(
                role = modal.role,
                editingId = modal.editingId,
                name = modal.name,
                url = modal.url,
                selector = modal.selector,
            ),
        )
    }
    val nameError = modal.validationError == SettingsValidationError.NAME_BLANK ||
        modal.validationError == SettingsValidationError.NAME_TOO_LONG
    val urlError = modal.validationError == SettingsValidationError.URL_INVALID ||
        modal.validationError == SettingsValidationError.URL_REQUIRES_HTTPS_OR_LOOPBACK ||
        modal.validationError == SettingsValidationError.ENDPOINT_DUPLICATE
    val selectorError = modal.validationError == SettingsValidationError.SELECTOR_TOO_LONG
    val testState = settingsState.endpointTestState
    val showTestResult = meta.supportsTest && (
        testState.isTesting ||
            testState.testedUrl != null ||
            testState.matchedCount != null ||
            testState.errorMessage != null
        )

    InWindowSettingsModalShell(
        title = dialogTitle,
        onDismiss = dismiss,
        modifier = modifier,
        actions = {
            TextButton(
                onClick = dismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(CoreUiR.string.cancel))
            }
            if (meta.supportsTest) {
                OutlinedButton(
                    onClick = {
                        onEvent(LiteAppSettingsEvent.TestEndpoint(modal.role, modal.url, modal.selector))
                    },
                    enabled = !testState.isTesting && modal.url.isNotBlank(),
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Icon(
                        painter = painterResource(CoreUiR.drawable.ic_litebox_play_test),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(
                            if (testState.isTesting) R.string.settings_testing else R.string.settings_test,
                        ),
                    )
                }
            }
            Button(
                onClick = save,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(R.string.dialog_save))
            }
        },
    ) {
        OutlinedTextField(
            value = modal.name,
            onValueChange = { onEvent(LiteAppSettingsEvent.UpdateEditEndpointFields(it, modal.url, modal.selector)) },
            label = { Text(text = stringResource(R.string.settings_modal_endpoint_name_label)) },
            isError = nameError,
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Down) }),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = modal.url,
            onValueChange = { onEvent(LiteAppSettingsEvent.UpdateEditEndpointFields(modal.name, it, modal.selector)) },
            label = { Text(text = stringResource(R.string.settings_modal_endpoint_url_label)) },
            placeholder = { Text(text = stringResource(meta.urlHintRes)) },
            isError = urlError,
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Uri,
                imeAction = if (meta.supportsSelector) ImeAction.Next else ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(
                onNext = { focusManager.moveFocus(FocusDirection.Down) },
                onDone = { save() },
            ),
            modifier = Modifier.fillMaxWidth(),
        )
        if (meta.placeholderTokens.isNotEmpty()) {
            Text(
                text = stringResource(
                    R.string.settings_endpoints_placeholder_guide,
                    meta.placeholderTokens.joinToString(", "),
                ),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (meta.supportsSelector) {
            OutlinedTextField(
                value = modal.selector,
                onValueChange = { onEvent(LiteAppSettingsEvent.UpdateEditEndpointFields(modal.name, modal.url, it)) },
                label = { Text(text = stringResource(R.string.settings_modal_endpoint_selector_label)) },
                isError = selectorError,
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { save() }),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        ValidationErrorText(error = modal.validationError)
        if (showTestResult) {
            EndpointTestResultCard(
                testState = testState,
                onClear = { onEvent(LiteAppSettingsEvent.ClearEndpointTest) },
            )
        }
    }
}

@Composable
private fun ConfirmDeleteEndpointModal(
    modal: LiteAppSettingsModal.ConfirmDeleteEndpoint,
    onEvent: (LiteAppSettingsEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val meta = SettingsUiPolicy.endpointRoleMetadata(modal.endpoint.role)
    val dismiss = { onEvent(LiteAppSettingsEvent.DismissModal) }

    InWindowSettingsModalShell(
        title = stringResource(R.string.settings_modal_delete_endpoint_title, stringResource(meta.titleRes)),
        onDismiss = dismiss,
        modifier = modifier,
        actions = {
            TextButton(
                onClick = dismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(CoreUiR.string.cancel))
            }
            Button(
                onClick = { onEvent(LiteAppSettingsEvent.ConfirmDeleteEndpoint(modal.endpoint)) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(R.string.settings_delete))
            }
        },
    ) {
        Text(
            text = stringResource(
                R.string.settings_modal_delete_endpoint_message,
                modal.endpoint.name,
                modal.endpoint.url,
            ),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun ConfirmDeleteBlockListModal(
    modal: LiteAppSettingsModal.ConfirmDeleteBlockList,
    onEvent: (LiteAppSettingsEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val dismiss = { onEvent(LiteAppSettingsEvent.DismissModal) }

    InWindowSettingsModalShell(
        title = stringResource(R.string.settings_modal_delete_blocklist_title),
        onDismiss = dismiss,
        modifier = modifier,
        actions = {
            TextButton(
                onClick = dismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(CoreUiR.string.cancel))
            }
            Button(
                onClick = { onEvent(LiteAppSettingsEvent.ConfirmDeleteBlockList(modal.blockList)) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(text = stringResource(R.string.settings_delete))
            }
        },
    ) {
        Text(
            text = stringResource(
                R.string.settings_modal_delete_blocklist_message,
                modal.blockList.name,
                modal.blockList.sourceUrl,
            ),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun ValidationErrorText(error: SettingsValidationError?) {
    if (error == null) return
    Text(
        text = stringResource(SettingsUiPolicy.validationErrorMessageRes(error)),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}
