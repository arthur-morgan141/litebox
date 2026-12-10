package com.litebox.feature.admin.home

import androidx.compose.runtime.Immutable
import com.litebox.core.model.LiteApp
import com.litebox.core.model.LiteAppLaunchRequest
import com.litebox.core.model.LiteAppsSortOrder
import com.litebox.core.model.LiteAppsViewMode
import com.litebox.core.model.Sandbox
import com.litebox.core.model.Tag
import com.litebox.feature.admin.AdminToastKey
import java.io.File

/** UI item projecting a persisted [LiteApp] together with resolved sandbox, icon snapshot, and tag memberships. */
@Immutable
data class HomeLiteAppItemUi(
    val liteApp: LiteApp,
    val sandbox: Sandbox,
    val sandboxLabel: String? = null,
    val iconFile: File? = null,
    val iconVersion: Long = 0L,
    val tagIds: Set<Long> = emptySet(),
)

/** Tag row with the number of saved Lite-Apps currently assigned to it. */
@Immutable
data class TagSummaryUi(
    val tag: Tag,
    val liteAppCount: Int,
)

/** Immutable UI state rendered by `HomeScreen` and `TagsSettingsScreen`. */
@Immutable
data class AdminHomeUiState(
    val isLoading: Boolean = true,
    val allItems: List<HomeLiteAppItemUi> = emptyList(),
    val visibleItems: List<HomeLiteAppItemUi> = emptyList(),
    val tags: List<TagSummaryUi> = emptyList(),
    val selectedTagId: Long? = null,
    val searchQuery: String = "",
    val viewMode: LiteAppsViewMode = LiteAppsViewMode.LIST,
    val sortOrder: LiteAppsSortOrder = LiteAppsSortOrder.MANUAL,
    val isReorderMode: Boolean = false,
    val canReorder: Boolean = false,
    val sandboxLabels: Map<Sandbox, String> = emptyMap(),
    val activeBrowserTaskCount: Int = 0,
    val activeModal: AdminHomeModal? = null,
)

/** In-window modal dialog states owned by `AdminHomeViewModel`. */
sealed interface AdminHomeModal {
    @Immutable
    data class LiteAppActions(val item: HomeLiteAppItemUi) : AdminHomeModal

    @Immutable
    data class ChangeSandbox(
        val liteAppKey: String,
        val liteAppName: String,
        val currentSandbox: Sandbox,
    ) : AdminHomeModal

    @Immutable
    data class ConfirmDeleteLiteApp(
        val liteAppKey: String,
        val liteAppName: String,
    ) : AdminHomeModal

    @Immutable
    data class IncognitoEditPrompt(
        val liteAppKey: String,
        val liteAppName: String,
    ) : AdminHomeModal

    @Immutable
    data class CreateTag(
        val draftName: String = "",
        val error: String? = null,
    ) : AdminHomeModal

    @Immutable
    data class RenameTag(
        val tagId: Long,
        val originalName: String,
        val draftName: String,
        val error: String? = null,
    ) : AdminHomeModal

    @Immutable
    data class ConfirmDeleteTag(
        val tagId: Long,
        val tagName: String,
        val assignedCount: Int,
    ) : AdminHomeModal
}

/** User events dispatched from `HomeScreen` and `TagsSettingsScreen`. */
sealed interface AdminHomeEvent {
    data class UpdateSearchQuery(val query: String) : AdminHomeEvent
    data class SelectTagFilter(val tagId: Long?) : AdminHomeEvent
    data object ToggleViewMode : AdminHomeEvent
    data class SelectSortOrder(val sortOrder: LiteAppsSortOrder) : AdminHomeEvent
    data object ToggleReorderMode : AdminHomeEvent
    data class MoveLiteApp(val key: String, val moveUp: Boolean) : AdminHomeEvent
    data class OpenLiteApp(val key: String) : AdminHomeEvent
    data class OpenLiteAppActions(val key: String) : AdminHomeEvent
    data class RequestEditLiteApp(val key: String) : AdminHomeEvent
    data class RequestPinShortcut(val key: String) : AdminHomeEvent
    data class RequestChangeSandbox(val key: String) : AdminHomeEvent
    data class ConfirmSandboxChange(val key: String, val sandbox: Sandbox) : AdminHomeEvent
    data class RequestDeleteLiteApp(val key: String) : AdminHomeEvent
    data class ConfirmDeleteLiteApp(val key: String) : AdminHomeEvent
    data object CloseAllActiveTasks : AdminHomeEvent
    data object OpenCreateTag : AdminHomeEvent
    data class UpdateTagDraft(val name: String) : AdminHomeEvent
    data object SubmitCreateTag : AdminHomeEvent
    data class OpenRenameTag(val tagId: Long) : AdminHomeEvent
    data object SubmitRenameTag : AdminHomeEvent
    data class MoveTag(val tagId: Long, val moveUp: Boolean) : AdminHomeEvent
    data class RequestDeleteTag(val tagId: Long) : AdminHomeEvent
    data class ConfirmDeleteTag(val tagId: Long) : AdminHomeEvent
    data object DismissModal : AdminHomeEvent
}

/** One-shot side effects emitted by `AdminHomeViewModel` for `AdminActivity` coordination. */
sealed interface AdminHomeEffect {
    data class LaunchLiteApp(val request: LiteAppLaunchRequest) : AdminHomeEffect
    data object NotifyOtherViewModelsChanged : AdminHomeEffect
    data class ShowToast(val key: AdminToastKey, val arg: String? = null) : AdminHomeEffect
}
