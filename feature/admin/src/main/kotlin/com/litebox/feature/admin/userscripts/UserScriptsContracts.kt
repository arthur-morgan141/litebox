package com.litebox.feature.admin.userscripts

import androidx.compose.runtime.Immutable
import com.litebox.core.model.Sandbox
import com.litebox.core.model.UserScriptLibraryItem
import com.litebox.feature.admin.AdminToastKey
import uniffi.litebox_core.UserScriptRunAt

/** UI projection of one installed `.user.js` file paired with its parsed header metadata and Lite-App attachments. */
@Immutable
data class UserScriptItemUi(
    val fileName: String,
    val displayName: String,
    val version: String?,
    val runAt: UserScriptRunAt,
    val matchPatterns: List<String>,
    val isCompatible: Boolean,
    val assignedLiteAppKeys: Set<String>,
)

/** Selectable Lite-App target shown inside UserScript attachment modals. */
@Immutable
data class LiteAppOptionUi(
    val key: String,
    val name: String,
    val sandbox: Sandbox,
)

/** Immutable UI state rendered by `UserScriptsSettingsScreen`. */
@Immutable
data class UserScriptsUiState(
    val isLoading: Boolean = true,
    val userscriptsVisible: Boolean = true,
    val scripts: List<UserScriptItemUi> = emptyList(),
    val allLiteApps: List<LiteAppOptionUi> = emptyList(),
    val activeModal: UserScriptsModal? = null,
)

/** Immutable UI state rendered by `TextFileEditorScreen`, tracking dirty state and Rust validation results. */
@Immutable
data class TextFileEditorUiState(
    val fileName: String = "",
    val displayName: String = "",
    val content: String = "",
    val savedContent: String = "",
    val isLoading: Boolean = false,
    val isSaving: Boolean = false,
    val loadError: String? = null,
    val isCompatible: Boolean = true,
    val parseError: String? = null,
    val parsedRunAt: UserScriptRunAt? = null,
    val matchCount: Int = 0,
) {
    /** `true` when editor buffer differs from disk-backed [savedContent] and no [loadError] occurred. */
    val isDirty: Boolean
        get() = content != savedContent && loadError == null
}

/** Curated UserScript library item paired with its matching on-disk `.user.js` filename if installed. */
@Immutable
data class UserScriptLibraryItemUi(
    val item: UserScriptLibraryItem,
    val installedFileName: String? = null,
)

/** Immutable UI state rendered by `UserScriptLibraryScreen`. */
@Immutable
data class UserScriptLibraryUiState(
    val isLoading: Boolean = false,
    val items: List<UserScriptLibraryItemUi> = emptyList(),
    val visibleItems: List<UserScriptLibraryItemUi> = emptyList(),
    val categories: List<String> = emptyList(),
    val selectedCategory: String? = null,
    val searchQuery: String = "",
    val customCatalogUrl: String? = null,
    val usingCustomCatalog: Boolean = false,
    val bannerMessage: String? = null,
    val activeInstallId: String? = null,
)

/** In-window modal dialogs owned by `UserScriptsViewModel` and rendered by `AdminModalHost`. */
sealed interface UserScriptsModal {
    @Immutable
    data class CreateScript(
        val nameDraft: String = "",
        val matchDraft: String = "https://*/*",
        val openEditorAfterCreate: Boolean = true,
        val error: String? = null,
        val isSaving: Boolean = false,
    ) : UserScriptsModal

    @Immutable
    data class ManageLiteAppAssignments(
        val fileName: String,
        val displayName: String,
        val selectedKeys: Set<String>,
        val isSaving: Boolean = false,
    ) : UserScriptsModal

    @Immutable
    data class ConfirmDeleteScript(
        val fileName: String,
        val displayName: String,
        val attachedCount: Int,
    ) : UserScriptsModal

    @Immutable
    data class InstallFromUrl(
        val urlDraft: String = "",
        val isFetching: Boolean = false,
        val error: String? = null,
    ) : UserScriptsModal

    @Immutable
    data class ReviewExternalScript(
        val suggestedFileName: String?,
        val rawSource: String,
        val parsedDisplayName: String,
        val parsedVersion: String?,
        val runAt: UserScriptRunAt,
        val matchPatterns: List<String>,
        val isCompatible: Boolean,
        val attachTargets: List<LiteAppOptionUi>,
        val selectedAttachKeys: Set<String>,
        val isSaving: Boolean = false,
        val error: String? = null,
    ) : UserScriptsModal

    @Immutable
    data class PreviewLibraryScript(
        val item: UserScriptLibraryItem,
        val rawSource: String,
        val isCompatible: Boolean,
        val isInstalling: Boolean = false,
        val error: String? = null,
    ) : UserScriptsModal

    @Immutable
    data class CustomUserScriptCatalogUrl(
        val draftUrl: String = "",
        val error: String? = null,
        val isValidating: Boolean = false,
    ) : UserScriptsModal

    @Immutable
    data class ConfirmDiscardEditorChanges(
        val fileName: String,
    ) : UserScriptsModal
}

/** User events dispatched from `UserScriptsSettingsScreen`, `TextFileEditorScreen`, `UserScriptLibraryScreen`, and `AdminActivity`. */
sealed interface UserScriptsEvent {
    data object DismissModal : UserScriptsEvent
    data class ToggleUserscriptsVisible(val visible: Boolean) : UserScriptsEvent

    data object OpenCreateScript : UserScriptsEvent
    data class UpdateCreateScriptDraft(
        val name: String? = null,
        val matchPattern: String? = null,
        val openEditorAfterCreate: Boolean? = null,
    ) : UserScriptsEvent
    data object ConfirmCreateScript : UserScriptsEvent

    data class OpenManageAssignments(val fileName: String) : UserScriptsEvent
    data class ToggleAssignmentTarget(val liteAppKey: String) : UserScriptsEvent
    data object SaveAssignments : UserScriptsEvent

    data class RequestDeleteScript(val fileName: String) : UserScriptsEvent
    data object ConfirmDeleteScript : UserScriptsEvent

    data object RequestImportLocalScript : UserScriptsEvent
    data class ImportExternalUri(val uriString: String) : UserScriptsEvent

    data object OpenInstallFromUrl : UserScriptsEvent
    data class UpdateInstallUrlDraft(val url: String) : UserScriptsEvent
    data object ConfirmFetchInstallFromUrl : UserScriptsEvent

    data class PresentExternalScriptReview(
        val suggestedFileName: String?,
        val rawSource: String,
    ) : UserScriptsEvent
    data class ToggleExternalReviewTarget(val liteAppKey: String) : UserScriptsEvent
    data object ConfirmReviewInstall : UserScriptsEvent

    data class LoadEditor(val fileName: String) : UserScriptsEvent
    data class UpdateEditorContent(val content: String) : UserScriptsEvent
    data object SaveEditor : UserScriptsEvent
    data object RequestCloseEditor : UserScriptsEvent
    data object ConfirmDiscardEditor : UserScriptsEvent

    data object OpenLibrary : UserScriptsEvent
    data class LoadLibrary(val forceNetwork: Boolean = false) : UserScriptsEvent
    data class SelectLibraryCategory(val category: String?) : UserScriptsEvent
    data class UpdateLibrarySearchQuery(val query: String) : UserScriptsEvent
    data class PreviewLibraryScript(val itemId: String) : UserScriptsEvent
    data object ConfirmInstallLibraryScript : UserScriptsEvent

    data object OpenCustomCatalogModal : UserScriptsEvent
    data class UpdateCustomCatalogUrlDraft(val url: String) : UserScriptsEvent
    data object SaveCustomCatalogUrl : UserScriptsEvent
    data object ResetCustomCatalogUrl : UserScriptsEvent
}

/** One-shot side effects emitted by `UserScriptsViewModel` for `AdminActivity` and navigation coordination. */
sealed interface UserScriptsEffect {
    data object OpenLocalScriptPicker : UserScriptsEffect
    data class NavigateToEditor(val fileName: String) : UserScriptsEffect
    data object NavigateToLibrary : UserScriptsEffect
    data object NavigateBackFromEditor : UserScriptsEffect
    data class ShowToast(val key: AdminToastKey, val arg: String? = null) : UserScriptsEffect
}
