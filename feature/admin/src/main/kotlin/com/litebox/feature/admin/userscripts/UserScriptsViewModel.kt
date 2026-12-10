package com.litebox.feature.admin.userscripts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.litebox.core.database.LiteAppRepository
import com.litebox.core.model.Sandbox
import com.litebox.core.model.UserScriptLibraryItem
import com.litebox.core.model.UserScriptRef
import com.litebox.core.network.HttpFetcher
import com.litebox.core.prefs.PrefsRepository
import com.litebox.core.rustbridge.RustCoreBridge
import com.litebox.core.webview.userscripts.StoredUserScript
import com.litebox.core.webview.userscripts.UserScriptDiskStore
import com.litebox.feature.admin.AdminToastKey
import com.litebox.feature.admin.UserScriptTransferGateway
import com.litebox.feature.admin.create.AdminUrlValidators
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import uniffi.litebox_core.UserScriptHeaderEntry
import uniffi.litebox_core.UserScriptRecord
import uniffi.litebox_core.UserScriptRunAt
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/**
 * ViewModel owning `UserScriptsSettings`, `TextFileEditor`, `UserScriptLibrary`, and
 * `ACTION_VIEW content://` / SAF script intake & review flows.
 *
 * Serializes disk/DB persistence mutations through a single-writer FIFO queue, executes all
 * Rust FFI calls on [defaultDispatcher], executes disk/DB/HTTP/SAF I/O on [ioDispatcher], and
 * preserves active modals and dirty editor buffers across [refreshOnHostStart].
 */
class UserScriptsViewModel(
    private val userScriptDiskStore: UserScriptDiskStore,
    private val liteAppRepository: LiteAppRepository,
    private val prefsRepository: PrefsRepository,
    private val httpFetcher: HttpFetcher,
    private val userScriptTransferGateway: UserScriptTransferGateway,
    private val bundledLibraryJsonProvider: () -> String,
    private val parseUserscriptFn: suspend (String, String?) -> UserScriptRecord = RustCoreBridge::parseUserscript,
    private val verifySha256Fn: (ByteArray, String) -> Boolean = RustCoreBridge::verifySha256,
    private val verifyMd5Fn: (ByteArray, String) -> Boolean = RustCoreBridge::verifyMd5,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    private val _scriptsState = MutableStateFlow(UserScriptsUiState(isLoading = true))
    val scriptsState: StateFlow<UserScriptsUiState> = _scriptsState.asStateFlow()

    private val _editorState = MutableStateFlow(TextFileEditorUiState())
    val editorState: StateFlow<TextFileEditorUiState> = _editorState.asStateFlow()

    private val _libraryState = MutableStateFlow(UserScriptLibraryUiState())
    val libraryState: StateFlow<UserScriptLibraryUiState> = _libraryState.asStateFlow()

    private val _activeModal = MutableStateFlow<UserScriptsModal?>(null)
    val activeModal: StateFlow<UserScriptsModal?> = _activeModal.asStateFlow()

    private val _effects = Channel<UserScriptsEffect>(Channel.BUFFERED)
    val effects: Flow<UserScriptsEffect> = _effects.receiveAsFlow()

    private val mutationQueueLock = Any()
    private val mutationQueue = ArrayDeque<suspend () -> Unit>()
    private var mutationDrainJob: Job? = null
    private val mutationCounter = AtomicLong(0L)

    private var refreshJob: Job? = null
    private var editorLoadJob: Job? = null
    private var validationJob: Job? = null
    private var saveEditorJob: Job? = null
    private var externalImportJob: Job? = null
    private var installFromUrlJob: Job? = null
    private var loadLibraryJob: Job? = null
    private var previewLibraryJob: Job? = null
    private var customCatalogJob: Job? = null

    init {
        launchRefresh(showLoading = true)
    }

    /** Reloads scripts, visibility, and Lite-App attachments on host resume without wiping active modals or dirty editor buffers. */
    fun refreshOnHostStart() {
        launchRefresh(showLoading = _scriptsState.value.isLoading)
    }

    /** Reloads scripts, Lite-App targets, and library installed status after sibling ViewModel persistence changes. */
    fun refreshFromPersistence() {
        launchRefresh(showLoading = _scriptsState.value.isLoading)
    }

    /** Dismisses any active modal and cancels in-flight modal fetch/validation work cleanly. */
    fun dismissModal() {
        handleDismissModal()
    }

    /** Handles a typed user or host event across UserScripts settings, editor, library, and SAF/`ACTION_VIEW` intake. */
    fun onEvent(event: UserScriptsEvent) {
        when (event) {
            UserScriptsEvent.DismissModal -> handleDismissModal()
            is UserScriptsEvent.ToggleUserscriptsVisible -> handleToggleUserscriptsVisible(event.visible)
            UserScriptsEvent.OpenCreateScript -> handleOpenCreateScript()
            is UserScriptsEvent.UpdateCreateScriptDraft -> handleUpdateCreateScriptDraft(event)
            UserScriptsEvent.ConfirmCreateScript -> handleConfirmCreateScript()
            is UserScriptsEvent.OpenManageAssignments -> handleOpenManageAssignments(event.fileName)
            is UserScriptsEvent.ToggleAssignmentTarget -> handleToggleAssignmentTarget(event.liteAppKey)
            UserScriptsEvent.SaveAssignments -> handleSaveAssignments()
            is UserScriptsEvent.RequestDeleteScript -> handleRequestDeleteScript(event.fileName)
            UserScriptsEvent.ConfirmDeleteScript -> handleConfirmDeleteScript()
            UserScriptsEvent.RequestImportLocalScript ->
                emitEffect(UserScriptsEffect.OpenLocalScriptPicker)
            is UserScriptsEvent.ImportExternalUri -> handleImportExternalUri(event.uriString)
            UserScriptsEvent.OpenInstallFromUrl ->
                setActiveModal(UserScriptsModal.InstallFromUrl())
            is UserScriptsEvent.UpdateInstallUrlDraft -> handleUpdateInstallUrlDraft(event.url)
            UserScriptsEvent.ConfirmFetchInstallFromUrl -> handleConfirmFetchInstallFromUrl()
            is UserScriptsEvent.PresentExternalScriptReview ->
                handlePresentExternalScriptReview(event.suggestedFileName, event.rawSource)
            is UserScriptsEvent.ToggleExternalReviewTarget -> handleToggleExternalReviewTarget(event.liteAppKey)
            UserScriptsEvent.ConfirmReviewInstall -> handleConfirmReviewInstall()
            is UserScriptsEvent.LoadEditor -> handleLoadEditor(event.fileName)
            is UserScriptsEvent.UpdateEditorContent -> handleUpdateEditorContent(event.content)
            UserScriptsEvent.SaveEditor -> handleSaveEditor()
            UserScriptsEvent.RequestCloseEditor -> handleRequestCloseEditor()
            UserScriptsEvent.ConfirmDiscardEditor -> handleConfirmDiscardEditor()
            UserScriptsEvent.OpenLibrary -> emitEffect(UserScriptsEffect.NavigateToLibrary)
            is UserScriptsEvent.LoadLibrary -> handleLoadLibrary(forceNetwork = event.forceNetwork)
            is UserScriptsEvent.SelectLibraryCategory -> handleSelectLibraryCategory(event.category)
            is UserScriptsEvent.UpdateLibrarySearchQuery -> handleUpdateLibrarySearchQuery(event.query)
            is UserScriptsEvent.PreviewLibraryScript -> handlePreviewLibraryScript(event.itemId)
            UserScriptsEvent.ConfirmInstallLibraryScript -> handleConfirmInstallLibraryScript()
            UserScriptsEvent.OpenCustomCatalogModal -> handleOpenCustomCatalogModal()
            is UserScriptsEvent.UpdateCustomCatalogUrlDraft -> handleUpdateCustomCatalogUrlDraft(event.url)
            UserScriptsEvent.SaveCustomCatalogUrl -> handleSaveCustomCatalogUrl()
            UserScriptsEvent.ResetCustomCatalogUrl -> handleResetCustomCatalogUrl()
        }
    }

    override fun onCleared() {
        super.onCleared()
        refreshJob?.cancel()
        refreshJob = null
        editorLoadJob?.cancel()
        editorLoadJob = null
        validationJob?.cancel()
        validationJob = null
        saveEditorJob?.cancel()
        saveEditorJob = null
        externalImportJob?.cancel()
        externalImportJob = null
        installFromUrlJob?.cancel()
        installFromUrlJob = null
        loadLibraryJob?.cancel()
        loadLibraryJob = null
        previewLibraryJob?.cancel()
        previewLibraryJob = null
        customCatalogJob?.cancel()
        customCatalogJob = null
        synchronized(mutationQueueLock) {
            mutationDrainJob?.cancel()
            mutationDrainJob = null
            mutationQueue.clear()
        }
    }

    // --- Modal Dismissal & Settings Visibility ---

    private fun handleDismissModal() {
        installFromUrlJob?.cancel()
        installFromUrlJob = null
        customCatalogJob?.cancel()
        customCatalogJob = null
        previewLibraryJob?.cancel()
        previewLibraryJob = null
        externalImportJob?.cancel()
        externalImportJob = null
        _libraryState.update { current ->
            if (current.activeInstallId != null) current.copy(activeInstallId = null) else current
        }
        setActiveModal(null)
    }

    private fun handleToggleUserscriptsVisible(visible: Boolean) {
        mutationCounter.incrementAndGet()
        _scriptsState.update { it.copy(userscriptsVisible = visible) }
        enqueueMutation {
            runCancellableCatching {
                prefsRepository.setUserscriptsVisible(visible)
            }.onFailure {
                emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
                reloadScriptsIntoState()
            }
        }
    }

    // --- Create New UserScript ---

    private fun handleOpenCreateScript() {
        setActiveModal(
            UserScriptsModal.CreateScript(
                nameDraft = "",
                matchDraft = DEFAULT_CREATE_MATCH_PATTERN,
                openEditorAfterCreate = true,
                error = null,
                isSaving = false,
            ),
        )
    }

    private fun handleUpdateCreateScriptDraft(event: UserScriptsEvent.UpdateCreateScriptDraft) {
        updateActiveModal { modal ->
            val current = modal as? UserScriptsModal.CreateScript ?: return@updateActiveModal modal
            current.copy(
                nameDraft = event.name ?: current.nameDraft,
                matchDraft = event.matchPattern ?: current.matchDraft,
                openEditorAfterCreate = event.openEditorAfterCreate ?: current.openEditorAfterCreate,
                error = null,
            )
        }
    }

    private fun handleConfirmCreateScript() {
        val modal = _activeModal.value as? UserScriptsModal.CreateScript ?: return
        if (modal.isSaving) return

        val validationError = validateCreateDraft(modal.nameDraft, modal.matchDraft)
        if (validationError != null) {
            setActiveModal(modal.copy(error = validationError))
            return
        }

        val cleanName = modal.nameDraft.trim()
        val effectiveMatch = modal.matchDraft.trim().ifEmpty { ALL_HTTP_MATCH_PATTERN }
        val template = UserScriptsCatalogParser.buildNewUserScriptTemplate(
            scriptName = cleanName,
            matchPattern = effectiveMatch,
        )

        mutationCounter.incrementAndGet()
        setActiveModal(modal.copy(isSaving = true, error = null))
        enqueueMutation {
            val saveResult = runCancellableCatching {
                userScriptDiskStore.saveScript(rawSource = template, overwriteExisting = false).getOrThrow()
            }
            saveResult.onSuccess { saved ->
                reloadScriptsIntoState()
                if (_activeModal.value is UserScriptsModal.CreateScript) {
                    setActiveModal(null)
                }
                emitEffect(
                    UserScriptsEffect.ShowToast(
                        key = AdminToastKey.USERSCRIPT_CREATED,
                        arg = saved.record.displayName,
                    ),
                )
                if (modal.openEditorAfterCreate) {
                    emitEffect(UserScriptsEffect.NavigateToEditor(saved.fileName))
                }
            }.onFailure { err ->
                updateActiveModal { current ->
                    (current as? UserScriptsModal.CreateScript)?.copy(
                        isSaving = false,
                        error = err.message ?: DEFAULT_CREATE_ERROR,
                    ) ?: current
                }
                emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            }
        }
    }

    private fun validateCreateDraft(rawName: String, rawMatch: String): String? {
        if (rawName.any { it.isISOControl() }) return "Script name cannot contain control characters"
        val trimmedName = rawName.trim()
        if (trimmedName.isEmpty()) return "Script name cannot be blank"
        if (trimmedName.length > MAX_SCRIPT_NAME_LENGTH) {
            return "Script name exceeds $MAX_SCRIPT_NAME_LENGTH characters"
        }
        if (rawMatch.any { it.isISOControl() }) return "Match pattern cannot contain control characters"
        val trimmedMatch = rawMatch.trim()
        if (trimmedMatch.isNotEmpty() && !isValidMatchPattern(trimmedMatch)) {
            return "Enter a valid match pattern such as https://*/* or *://*/*"
        }
        return null
    }

    // --- Manage Lite-App Assignments & Delete ---

    private fun handleOpenManageAssignments(fileName: String) {
        val script = _scriptsState.value.scripts.firstOrNull { it.fileName == fileName } ?: return
        setActiveModal(
            UserScriptsModal.ManageLiteAppAssignments(
                fileName = script.fileName,
                displayName = script.displayName,
                selectedKeys = script.assignedLiteAppKeys,
                isSaving = false,
            ),
        )
    }

    private fun handleToggleAssignmentTarget(liteAppKey: String) {
        val validKeys = _scriptsState.value.allLiteApps.mapTo(hashSetOf()) { it.key }
        if (liteAppKey !in validKeys) return
        updateActiveModal { modal ->
            val current = modal as? UserScriptsModal.ManageLiteAppAssignments ?: return@updateActiveModal modal
            if (current.isSaving) return@updateActiveModal current
            val nextKeys = if (liteAppKey in current.selectedKeys) {
                current.selectedKeys - liteAppKey
            } else {
                current.selectedKeys + liteAppKey
            }
            current.copy(selectedKeys = nextKeys)
        }
    }

    private fun handleSaveAssignments() {
        val modal = _activeModal.value as? UserScriptsModal.ManageLiteAppAssignments ?: return
        if (modal.isSaving) return

        val script = _scriptsState.value.scripts.firstOrNull { it.fileName == modal.fileName }
        if (script == null) {
            setActiveModal(null)
            emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.USERSCRIPT_READ_FAILED))
            return
        }

        val validKeys = _scriptsState.value.allLiteApps.mapTo(hashSetOf()) { it.key }
        val desiredKeys = modal.selectedKeys.intersect(validKeys)
        val toAdd = desiredKeys - script.assignedLiteAppKeys
        val toRemove = script.assignedLiteAppKeys - desiredKeys

        if (toAdd.isNotEmpty() && !script.isCompatible) {
            emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.USERSCRIPT_INCOMPATIBLE))
            return
        }

        mutationCounter.incrementAndGet()
        setActiveModal(modal.copy(isSaving = true))
        enqueueMutation {
            val outcome = runCancellableCatching {
                if (toAdd.isNotEmpty()) {
                    val rawSource = userScriptDiskStore.readRawSource(modal.fileName).getOrThrow()
                    val parsed = withContext(defaultDispatcher) {
                        parseUserscriptFn(rawSource, modal.fileName)
                    }
                    if (!parsed.isCompatible) {
                        return@runCancellableCatching AssignmentSaveOutcome.Incompatible
                    }
                }
                val ref = UserScriptRef(modal.fileName)
                for (key in toAdd) {
                    liteAppRepository.addUserScriptToLiteApp(key, ref)
                }
                for (key in toRemove) {
                    liteAppRepository.removeUserScriptFromLiteApp(key, ref)
                }
                AssignmentSaveOutcome.Saved
            }

            outcome.onSuccess { result ->
                when (result) {
                    AssignmentSaveOutcome.Saved -> {
                        reloadScriptsIntoState()
                        if (_activeModal.value is UserScriptsModal.ManageLiteAppAssignments) {
                            setActiveModal(null)
                        }
                        emitEffect(
                            UserScriptsEffect.ShowToast(
                                key = AdminToastKey.USERSCRIPT_ASSIGNMENTS_SAVED,
                                arg = modal.displayName,
                            ),
                        )
                    }
                    AssignmentSaveOutcome.Incompatible -> {
                        reloadScriptsIntoState()
                        updateActiveModal { current ->
                            (current as? UserScriptsModal.ManageLiteAppAssignments)?.copy(isSaving = false)
                                ?: current
                        }
                        emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.USERSCRIPT_INCOMPATIBLE))
                    }
                }
            }.onFailure {
                updateActiveModal { current ->
                    (current as? UserScriptsModal.ManageLiteAppAssignments)?.copy(isSaving = false) ?: current
                }
                emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            }
        }
    }

    private fun handleRequestDeleteScript(fileName: String) {
        val script = _scriptsState.value.scripts.firstOrNull { it.fileName == fileName } ?: return
        setActiveModal(
            UserScriptsModal.ConfirmDeleteScript(
                fileName = script.fileName,
                displayName = script.displayName,
                attachedCount = script.assignedLiteAppKeys.size,
            ),
        )
    }

    private fun handleConfirmDeleteScript() {
        val modal = _activeModal.value as? UserScriptsModal.ConfirmDeleteScript ?: return
        setActiveModal(null)
        mutationCounter.incrementAndGet()
        enqueueMutation {
            val result = runCancellableCatching {
                liteAppRepository.removeUserScriptFromAllLiteApps(UserScriptRef(modal.fileName))
                userScriptDiskStore.deleteScript(modal.fileName).getOrThrow()
            }
            reloadScriptsIntoState()
            result.onSuccess {
                emitEffect(
                    UserScriptsEffect.ShowToast(
                        key = AdminToastKey.USERSCRIPT_DELETED,
                        arg = modal.displayName,
                    ),
                )
            }.onFailure {
                emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            }
        }
    }

    // --- External SAF / ACTION_VIEW / Install-from-URL Intake ---

    private fun handleImportExternalUri(uriString: String) {
        if (uriString.isBlank()) {
            emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.USERSCRIPT_READ_FAILED))
            return
        }
        externalImportJob?.cancel()
        externalImportJob = viewModelScope.launch {
            val readResult = runCancellableCatching {
                withContext(ioDispatcher) {
                    userScriptTransferGateway.readExternalScriptUri(uriString)
                }.getOrThrow()
            }
            coroutineContext.ensureActive()
            val payload = readResult.getOrElse {
                emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.USERSCRIPT_READ_FAILED))
                return@launch
            }
            presentExternalReviewSuspending(
                suggestedFileName = payload.suggestedFileName,
                rawSource = payload.rawSource,
            )
        }
    }

    private fun handlePresentExternalScriptReview(
        suggestedFileName: String?,
        rawSource: String,
    ) {
        externalImportJob?.cancel()
        externalImportJob = viewModelScope.launch {
            presentExternalReviewSuspending(
                suggestedFileName = suggestedFileName,
                rawSource = rawSource,
            )
        }
    }

    private suspend fun presentExternalReviewSuspending(
        suggestedFileName: String?,
        rawSource: String,
    ) {
        val byteSize = rawSource.toByteArray(Charsets.UTF_8).size.toLong()
        if (rawSource.isBlank() || byteSize > UserScriptDiskStore.MAX_USERSCRIPT_BYTES) {
            emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.USERSCRIPT_READ_FAILED))
            return
        }

        val parsedResult = runCancellableCatching {
            withContext(defaultDispatcher) {
                parseUserscriptFn(rawSource, suggestedFileName)
            }
        }
        val attachTargets = loadLiteAppOptionsSafe()
        coroutineContext.ensureActive()

        val modal = parsedResult.fold(
            onSuccess = { parsed ->
                UserScriptsModal.ReviewExternalScript(
                    suggestedFileName = suggestedFileName,
                    rawSource = rawSource,
                    parsedDisplayName = parsed.displayName,
                    parsedVersion = parsed.headers.firstNonBlankValue("@version"),
                    runAt = parsed.runAt,
                    matchPatterns = extractMatchPatterns(parsed.headers),
                    isCompatible = parsed.isCompatible,
                    attachTargets = attachTargets,
                    selectedAttachKeys = emptySet(),
                    isSaving = false,
                    error = if (parsed.isCompatible) null else INCOMPATIBLE_SCRIPT_ERROR,
                )
            },
            onFailure = { err ->
                UserScriptsModal.ReviewExternalScript(
                    suggestedFileName = suggestedFileName,
                    rawSource = rawSource,
                    parsedDisplayName = suggestedFileName?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_DISPLAY_NAME,
                    parsedVersion = null,
                    runAt = UserScriptRunAt.DOCUMENT_IDLE,
                    matchPatterns = emptyList(),
                    isCompatible = false,
                    attachTargets = attachTargets,
                    selectedAttachKeys = emptySet(),
                    isSaving = false,
                    error = err.message ?: INVALID_HEADER_ERROR,
                )
            },
        )
        setActiveModal(modal)
    }

    private fun handleUpdateInstallUrlDraft(url: String) {
        updateActiveModal { modal ->
            val current = modal as? UserScriptsModal.InstallFromUrl ?: return@updateActiveModal modal
            current.copy(urlDraft = url, error = null)
        }
    }

    private fun handleConfirmFetchInstallFromUrl() {
        val modal = _activeModal.value as? UserScriptsModal.InstallFromUrl ?: return
        if (modal.isFetching) return

        val normalizedUrl = AdminUrlValidators.normalizeStartUrl(modal.urlDraft).getOrElse { err ->
            setActiveModal(modal.copy(error = err.message ?: INVALID_URL_ERROR))
            return
        }
        if (!AdminUrlValidators.isAllowedHttpsOrLoopbackUrl(normalizedUrl)) {
            setActiveModal(modal.copy(error = HTTPS_OR_LOOPBACK_ERROR))
            return
        }

        setActiveModal(modal.copy(isFetching = true, error = null))
        installFromUrlJob?.cancel()
        installFromUrlJob = viewModelScope.launch {
            val outcome = fetchAndDecodeRemoteScript(
                url = normalizedUrl,
                forceNetwork = true,
                suggestedFileName = null,
                sha256 = null,
                md5 = null,
            )
            coroutineContext.ensureActive()
            if (_activeModal.value !is UserScriptsModal.InstallFromUrl) return@launch

            when (outcome) {
                is RemoteScriptFetchOutcome.Success -> {
                    val attachTargets = loadLiteAppOptionsSafe()
                    coroutineContext.ensureActive()
                    if (_activeModal.value !is UserScriptsModal.InstallFromUrl) return@launch
                    val parsed = outcome.parsed
                    setActiveModal(
                        UserScriptsModal.ReviewExternalScript(
                            suggestedFileName = outcome.suggestedFileName,
                            rawSource = outcome.rawSource,
                            parsedDisplayName = parsed.displayName,
                            parsedVersion = parsed.headers.firstNonBlankValue("@version"),
                            runAt = parsed.runAt,
                            matchPatterns = extractMatchPatterns(parsed.headers),
                            isCompatible = parsed.isCompatible,
                            attachTargets = attachTargets,
                            selectedAttachKeys = emptySet(),
                            isSaving = false,
                            error = if (parsed.isCompatible) null else INCOMPATIBLE_SCRIPT_ERROR,
                        ),
                    )
                }
                is RemoteScriptFetchOutcome.Failure -> {
                    updateActiveModal { current ->
                        (current as? UserScriptsModal.InstallFromUrl)?.copy(
                            isFetching = false,
                            error = outcome.message,
                        ) ?: current
                    }
                }
            }
        }
    }

    private fun handleToggleExternalReviewTarget(liteAppKey: String) {
        updateActiveModal { modal ->
            val current = modal as? UserScriptsModal.ReviewExternalScript ?: return@updateActiveModal modal
            if (current.isSaving) return@updateActiveModal current
            if (current.attachTargets.none { it.key == liteAppKey }) return@updateActiveModal current
            val nextKeys = if (liteAppKey in current.selectedAttachKeys) {
                current.selectedAttachKeys - liteAppKey
            } else {
                current.selectedAttachKeys + liteAppKey
            }
            current.copy(selectedAttachKeys = nextKeys)
        }
    }

    private fun handleConfirmReviewInstall() {
        val modal = _activeModal.value as? UserScriptsModal.ReviewExternalScript ?: return
        if (modal.isSaving) return
        if (!modal.isCompatible) {
            setActiveModal(modal.copy(error = modal.error ?: INCOMPATIBLE_SCRIPT_ERROR))
            emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.USERSCRIPT_INCOMPATIBLE))
            return
        }

        val validAttachKeys = modal.attachTargets.mapTo(hashSetOf()) { it.key }
        val selectedAttachKeys = modal.selectedAttachKeys.intersect(validAttachKeys)

        mutationCounter.incrementAndGet()
        setActiveModal(modal.copy(isSaving = true, error = null))
        enqueueMutation {
            val outcome = runCancellableCatching {
                val parsedCheck = withContext(defaultDispatcher) {
                    parseUserscriptFn(modal.rawSource, modal.suggestedFileName)
                }
                if (!parsedCheck.isCompatible) {
                    return@runCancellableCatching ReviewSaveOutcome.Incompatible
                }
                val saved = userScriptDiskStore.saveScript(
                    rawSource = modal.rawSource,
                    suggestedFileName = modal.suggestedFileName,
                    overwriteExisting = false,
                    preferSuggestedFileName = false,
                ).getOrThrow()

                val ref = UserScriptRef(saved.fileName)
                for (appKey in selectedAttachKeys) {
                    liteAppRepository.addUserScriptToLiteApp(appKey, ref)
                }
                ReviewSaveOutcome.Saved(saved)
            }

            outcome.onSuccess { result ->
                when (result) {
                    is ReviewSaveOutcome.Saved -> {
                        reloadScriptsIntoState()
                        if (_activeModal.value is UserScriptsModal.ReviewExternalScript) {
                            setActiveModal(null)
                        }
                        emitEffect(
                            UserScriptsEffect.ShowToast(
                                key = AdminToastKey.USERSCRIPT_IMPORTED,
                                arg = result.saved.record.displayName,
                            ),
                        )
                    }
                    ReviewSaveOutcome.Incompatible -> {
                        updateActiveModal { current ->
                            (current as? UserScriptsModal.ReviewExternalScript)?.copy(
                                isCompatible = false,
                                isSaving = false,
                                error = INCOMPATIBLE_SCRIPT_ERROR,
                            ) ?: current
                        }
                        emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.USERSCRIPT_INCOMPATIBLE))
                    }
                }
            }.onFailure { err ->
                updateActiveModal { current ->
                    (current as? UserScriptsModal.ReviewExternalScript)?.copy(
                        isSaving = false,
                        error = err.message ?: DEFAULT_SAVE_ERROR,
                    ) ?: current
                }
                emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            }
        }
    }

    // --- TextFileEditor (Debounced Validation + In-Place Overwrite + Dirty Guard) ---

    private fun handleLoadEditor(fileName: String) {
        editorLoadJob?.cancel()
        validationJob?.cancel()
        saveEditorJob?.cancel()

        if (!UserScriptDiskStore.isValidScriptFileName(fileName)) {
            _editorState.value = TextFileEditorUiState(
                fileName = fileName,
                displayName = fileName,
                isLoading = false,
                loadError = "Invalid UserScript filename",
            )
            return
        }

        _editorState.value = TextFileEditorUiState(
            fileName = fileName,
            displayName = fileName,
            isLoading = true,
        )

        editorLoadJob = viewModelScope.launch {
            val rawSource = userScriptDiskStore.readRawSource(fileName).getOrElse { err ->
                _editorState.value = TextFileEditorUiState(
                    fileName = fileName,
                    displayName = fileName,
                    isLoading = false,
                    loadError = err.message ?: "Unable to read UserScript",
                )
                return@launch
            }
            coroutineContext.ensureActive()

            val validation = validateEditorText(rawSource, fileName)
            coroutineContext.ensureActive()

            _editorState.value = TextFileEditorUiState(
                fileName = fileName,
                displayName = validation.displayName ?: fileName,
                content = rawSource,
                savedContent = rawSource,
                isLoading = false,
                isSaving = false,
                loadError = null,
                isCompatible = validation.isCompatible,
                parseError = validation.parseError,
                parsedRunAt = validation.parsedRunAt,
                matchCount = validation.matchCount,
            )
        }
    }

    private fun handleUpdateEditorContent(content: String) {
        val current = _editorState.value
        if (current.isLoading || current.loadError != null || current.isSaving) return

        val fileName = current.fileName
        _editorState.update { it.copy(content = content) }

        validationJob?.cancel()
        validationJob = viewModelScope.launch {
            delay(EDITOR_VALIDATION_DEBOUNCE_MS)
            val validation = validateEditorText(content, fileName)
            coroutineContext.ensureActive()
            _editorState.update { latest ->
                if (latest.fileName != fileName || latest.content != content || latest.loadError != null) {
                    return@update latest
                }
                latest.copy(
                    displayName = validation.displayName ?: latest.displayName,
                    isCompatible = validation.isCompatible,
                    parseError = validation.parseError,
                    parsedRunAt = validation.parsedRunAt,
                    matchCount = validation.matchCount,
                )
            }
        }
    }

    private fun handleSaveEditor() {
        val current = _editorState.value
        if (current.isLoading || current.isSaving || current.loadError != null || current.fileName.isBlank()) {
            return
        }

        validationJob?.cancel()
        validationJob = null
        saveEditorJob?.cancel()

        val targetFileName = current.fileName
        val draftContent = current.content
        _editorState.update { it.copy(isSaving = true) }

        saveEditorJob = viewModelScope.launch {
            val validation = validateEditorText(draftContent, targetFileName)
            coroutineContext.ensureActive()

            _editorState.update { latest ->
                if (latest.fileName != targetFileName) return@update latest
                latest.copy(
                    displayName = validation.displayName ?: latest.displayName,
                    isCompatible = validation.isCompatible,
                    parseError = validation.parseError,
                    parsedRunAt = validation.parsedRunAt,
                    matchCount = validation.matchCount,
                )
            }

            if (validation.parseError != null) {
                _editorState.update { it.copy(isSaving = false) }
                emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
                return@launch
            }
            if (!validation.isCompatible) {
                _editorState.update { it.copy(isSaving = false) }
                emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.USERSCRIPT_INCOMPATIBLE))
                return@launch
            }

            mutationCounter.incrementAndGet()
            val done = CompletableDeferred<Unit>()
            enqueueMutation {
                try {
                    // Overwrite exact fileName in-place even if @name changed so LiteAppUserScript FK links stay intact.
                    val result = runCancellableCatching {
                        userScriptDiskStore.overwriteScript(targetFileName, draftContent).getOrThrow()
                    }
                    result.onSuccess { saved ->
                        _editorState.update { latest ->
                            if (latest.fileName != targetFileName) return@update latest
                            latest.copy(
                                displayName = saved.record.displayName,
                                savedContent = if (latest.content == draftContent) draftContent else latest.savedContent,
                                isSaving = false,
                                isCompatible = saved.record.isCompatible,
                                parseError = null,
                                parsedRunAt = saved.record.runAt,
                                matchCount = extractMatchPatterns(saved.record.headers).size,
                            )
                        }
                        reloadScriptsIntoState()
                        emitEffect(
                            UserScriptsEffect.ShowToast(
                                key = AdminToastKey.USERSCRIPT_SAVED,
                                arg = saved.record.displayName,
                            ),
                        )
                    }.onFailure {
                        _editorState.update { latest ->
                            if (latest.fileName == targetFileName) latest.copy(isSaving = false) else latest
                        }
                        emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
                    }
                } finally {
                    _editorState.update { latest ->
                        if (latest.fileName == targetFileName) latest.copy(isSaving = false) else latest
                    }
                    done.complete(Unit)
                }
            }
            done.await()
        }
    }

    private fun handleRequestCloseEditor() {
        val current = _editorState.value
        if (current.isDirty) {
            setActiveModal(UserScriptsModal.ConfirmDiscardEditorChanges(fileName = current.fileName))
        } else {
            validationJob?.cancel()
            validationJob = null
            editorLoadJob?.cancel()
            editorLoadJob = null
            emitEffect(UserScriptsEffect.NavigateBackFromEditor)
        }
    }

    private fun handleConfirmDiscardEditor() {
        validationJob?.cancel()
        validationJob = null
        editorLoadJob?.cancel()
        editorLoadJob = null
        saveEditorJob?.cancel()
        saveEditorJob = null
        setActiveModal(null)
        _editorState.value = TextFileEditorUiState()
        emitEffect(UserScriptsEffect.NavigateBackFromEditor)
    }

    private suspend fun validateEditorText(
        rawSource: String,
        fileName: String,
    ): EditorValidationResult {
        if (rawSource.isBlank()) {
            return EditorValidationResult(
                displayName = null,
                isCompatible = false,
                parseError = "UserScript cannot be blank",
                parsedRunAt = null,
                matchCount = 0,
            )
        }
        val byteCount = rawSource.toByteArray(Charsets.UTF_8).size.toLong()
        if (byteCount > UserScriptDiskStore.MAX_USERSCRIPT_BYTES) {
            return EditorValidationResult(
                displayName = null,
                isCompatible = false,
                parseError = "UserScript exceeds ${UserScriptDiskStore.MAX_USERSCRIPT_BYTES} bytes",
                parsedRunAt = null,
                matchCount = 0,
            )
        }

        val parsed = runCancellableCatching {
            withContext(defaultDispatcher) {
                parseUserscriptFn(rawSource, fileName)
            }
        }.getOrElse { err ->
            return EditorValidationResult(
                displayName = null,
                isCompatible = false,
                parseError = err.message ?: INVALID_HEADER_ERROR,
                parsedRunAt = null,
                matchCount = 0,
            )
        }

        return EditorValidationResult(
            displayName = parsed.displayName,
            isCompatible = parsed.isCompatible,
            parseError = null,
            parsedRunAt = parsed.runAt,
            matchCount = extractMatchPatterns(parsed.headers).size,
        )
    }

    // --- UserScriptLibrary (Bundled, Custom Catalog, Remote Checksum Verification & Reinstall) ---

    private fun handleLoadLibrary(forceNetwork: Boolean) {
        loadLibraryJob?.cancel()
        _libraryState.update { it.copy(isLoading = true) }

        loadLibraryJob = viewModelScope.launch {
            val configuredUrlRaw = runCancellableCatching {
                prefsRepository.getCustomUserScriptsLibraryUrl()?.trim()?.takeIf { it.isNotEmpty() }
            }.getOrNull()

            val validCustomUrl = configuredUrlRaw?.let { raw ->
                AdminUrlValidators.normalizeStartUrl(raw)
                    .getOrNull()
                    ?.takeIf { AdminUrlValidators.isAllowedHttpsOrLoopbackUrl(it) }
            }

            var usedCustomCatalog = false
            var bannerMessage: String? = null
            var resolvedItems: List<UserScriptLibraryItem>? = null

            if (configuredUrlRaw != null) {
                if (validCustomUrl == null) {
                    bannerMessage = "Custom catalog URL is invalid; showing bundled catalog."
                } else {
                    fetchAndParseCustomCatalog(
                        catalogUrl = validCustomUrl,
                        forceNetwork = forceNetwork,
                    ).onSuccess { fetchedItems ->
                        resolvedItems = fetchedItems
                        usedCustomCatalog = true
                    }.onFailure { err ->
                        val reason = err.message?.takeIf { it.isNotBlank() } ?: "Network error"
                        bannerMessage = "Could not load custom catalog ($reason); showing bundled catalog."
                    }
                }
            }

            if (resolvedItems == null) {
                resolvedItems = runCancellableCatching {
                    val rawBundled = withContext(ioDispatcher) { bundledLibraryJsonProvider() }
                    withContext(defaultDispatcher) {
                        UserScriptsCatalogParser.parseCatalogJson(rawBundled, isBundled = true)
                    }
                }.getOrElse {
                    _libraryState.update { current ->
                        current.copy(
                            isLoading = false,
                            bannerMessage = "Unable to load UserScripts catalog.",
                        )
                    }
                    emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
                    return@launch
                }
            }

            awaitPendingMutations()
            val diskScripts = runCancellableCatching {
                userScriptDiskStore.listScripts()
            }.getOrDefault(emptyList())
            coroutineContext.ensureActive()

            val items = resolvedItems.orEmpty()
            val categories = items.map { it.category }.distinct()
            val mappedItems = items.map { item ->
                UserScriptLibraryItemUi(
                    item = item,
                    installedFileName = findInstalledFileName(item, diskScripts),
                )
            }

            _libraryState.update { current ->
                val validCategory = current.selectedCategory?.takeIf { selected ->
                    categories.any { it.equals(selected, ignoreCase = true) }
                }
                current.copy(
                    isLoading = false,
                    items = mappedItems,
                    visibleItems = filterLibraryItems(mappedItems, validCategory, current.searchQuery),
                    categories = categories,
                    selectedCategory = validCategory,
                    customCatalogUrl = validCustomUrl ?: configuredUrlRaw,
                    usingCustomCatalog = usedCustomCatalog,
                    bannerMessage = bannerMessage,
                )
            }
        }
    }

    private suspend fun fetchAndParseCustomCatalog(
        catalogUrl: String,
        forceNetwork: Boolean,
    ): Result<List<UserScriptLibraryItem>> {
        val responseResult = withContext(ioDispatcher) {
            httpFetcher.fetchBytes(
                url = catalogUrl,
                forceNetwork = forceNetwork,
                userAgent = null,
                maxBytes = UserScriptsCatalogParser.MAX_USERSCRIPTS_CATALOG_BYTES,
            )
        }
        responseResult.exceptionOrNull()?.let { err ->
            if (err is CancellationException) throw err
            return Result.failure(err)
        }

        val response = responseResult.getOrThrow()
        if (response.statusCode !in 200..299) {
            return Result.failure(IllegalStateException("HTTP ${response.statusCode}"))
        }
        if (!AdminUrlValidators.isAllowedHttpsOrLoopbackUrl(response.finalUrl)) {
            return Result.failure(SecurityException("Redirected to disallowed URL scheme"))
        }
        if (response.bodyBytes.isEmpty()) {
            return Result.failure(IllegalStateException("Empty catalog response"))
        }
        if (response.bodyBytes.size.toLong() > UserScriptsCatalogParser.MAX_USERSCRIPTS_CATALOG_BYTES) {
            return Result.failure(
                IllegalStateException(
                    "Catalog exceeds ${UserScriptsCatalogParser.MAX_USERSCRIPTS_CATALOG_BYTES} bytes",
                ),
            )
        }

        return runCancellableCatching {
            withContext(defaultDispatcher) {
                val rawJson = decodeStrictUtf8(response.bodyBytes).getOrThrow()
                UserScriptsCatalogParser.parseCatalogJson(rawJson, isBundled = false)
            }
        }
    }

    private fun handleSelectLibraryCategory(category: String?) {
        _libraryState.update { current ->
            current.copy(
                selectedCategory = category,
                visibleItems = filterLibraryItems(current.items, category, current.searchQuery),
            )
        }
    }

    private fun handleUpdateLibrarySearchQuery(query: String) {
        _libraryState.update { current ->
            current.copy(
                searchQuery = query,
                visibleItems = filterLibraryItems(current.items, current.selectedCategory, query),
            )
        }
    }

    private fun handlePreviewLibraryScript(itemId: String) {
        if (_libraryState.value.activeInstallId != null) return
        val itemUi = _libraryState.value.items.firstOrNull { it.item.id == itemId } ?: return
        val item = itemUi.item

        val inlineSource = item.source
        if (inlineSource != null) {
            previewLibraryJob?.cancel()
            val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
                val currentJob = checkNotNull(coroutineContext[Job])
                try {
                    val byteSize = inlineSource.toByteArray(Charsets.UTF_8).size.toLong()
                    if (inlineSource.isBlank() || byteSize > UserScriptDiskStore.MAX_USERSCRIPT_BYTES) {
                        emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.USERSCRIPT_READ_FAILED))
                        return@launch
                    }
                    val parsed = runCancellableCatching {
                        withContext(defaultDispatcher) {
                            parseUserscriptFn(inlineSource, item.fileName)
                        }
                    }.getOrElse {
                        emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.USERSCRIPT_READ_FAILED))
                        return@launch
                    }
                    coroutineContext.ensureActive()
                    if (previewLibraryJob !== currentJob) return@launch
                    setActiveModal(
                        UserScriptsModal.PreviewLibraryScript(
                            item = item,
                            rawSource = inlineSource,
                            isCompatible = parsed.isCompatible,
                            isInstalling = false,
                            error = if (parsed.isCompatible) null else INCOMPATIBLE_SCRIPT_ERROR,
                        ),
                    )
                } finally {
                    if (previewLibraryJob === currentJob) {
                        previewLibraryJob = null
                    }
                }
            }
            previewLibraryJob = job
            job.start()
            return
        }

        val remoteUrl = item.url?.trim()?.takeIf { AdminUrlValidators.isAllowedHttpsOrLoopbackUrl(it) }
        if (remoteUrl == null) {
            emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            return
        }

        _libraryState.update { it.copy(activeInstallId = item.id) }
        previewLibraryJob?.cancel()
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val currentJob = checkNotNull(coroutineContext[Job])
            try {
                val outcome = fetchAndDecodeRemoteScript(
                    url = remoteUrl,
                    forceNetwork = false,
                    suggestedFileName = item.fileName,
                    sha256 = item.sha256,
                    md5 = item.md5,
                )
                coroutineContext.ensureActive()
                if (previewLibraryJob !== currentJob) return@launch
                when (outcome) {
                    is RemoteScriptFetchOutcome.Success -> {
                        setActiveModal(
                            UserScriptsModal.PreviewLibraryScript(
                                item = item,
                                rawSource = outcome.rawSource,
                                isCompatible = outcome.parsed.isCompatible,
                                isInstalling = false,
                                error = if (outcome.parsed.isCompatible) null else INCOMPATIBLE_SCRIPT_ERROR,
                            ),
                        )
                    }
                    is RemoteScriptFetchOutcome.Failure -> {
                        emitEffect(UserScriptsEffect.ShowToast(outcome.toastKey))
                    }
                }
            } finally {
                if (previewLibraryJob === currentJob) {
                    previewLibraryJob = null
                    _libraryState.update { current ->
                        if (current.activeInstallId == item.id) current.copy(activeInstallId = null) else current
                    }
                }
            }
        }
        previewLibraryJob = job
        job.start()
    }

    private fun handleConfirmInstallLibraryScript() {
        val modal = _activeModal.value as? UserScriptsModal.PreviewLibraryScript ?: return
        if (modal.isInstalling) return
        if (!modal.isCompatible) {
            setActiveModal(modal.copy(error = modal.error ?: INCOMPATIBLE_SCRIPT_ERROR))
            emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.USERSCRIPT_INCOMPATIBLE))
            return
        }

        mutationCounter.incrementAndGet()
        setActiveModal(modal.copy(isInstalling = true, error = null))
        _libraryState.update { it.copy(activeInstallId = modal.item.id) }

        enqueueMutation {
            try {
                val outcome = runCancellableCatching {
                    val parsedCheck = withContext(defaultDispatcher) {
                        parseUserscriptFn(modal.rawSource, modal.item.fileName)
                    }
                    if (!parsedCheck.isCompatible) {
                        return@runCancellableCatching ReviewSaveOutcome.Incompatible
                    }

                    val diskScripts = userScriptDiskStore.listScripts()
                    val existingFileName = findInstalledFileName(modal.item, diskScripts)
                    val saved = if (existingFileName != null) {
                        // Reinstall preserves the on-disk filename and existing LiteAppUserScript attachments.
                        userScriptDiskStore.overwriteScript(
                            fileName = existingFileName,
                            rawSource = modal.rawSource,
                        ).getOrThrow()
                    } else {
                        // Fresh library install preserves the curated catalog slug filename.
                        userScriptDiskStore.saveScript(
                            rawSource = modal.rawSource,
                            suggestedFileName = modal.item.fileName,
                            overwriteExisting = false,
                            preferSuggestedFileName = true,
                        ).getOrThrow()
                    }
                    ReviewSaveOutcome.Saved(saved)
                }

                outcome.onSuccess { result ->
                    when (result) {
                        is ReviewSaveOutcome.Saved -> {
                            reloadScriptsIntoState()
                            if (_activeModal.value is UserScriptsModal.PreviewLibraryScript) {
                                setActiveModal(null)
                            }
                            emitEffect(
                                UserScriptsEffect.ShowToast(
                                    key = AdminToastKey.USERSCRIPT_INSTALLED,
                                    arg = modal.item.name,
                                ),
                            )
                        }
                        ReviewSaveOutcome.Incompatible -> {
                            updateActiveModal { current ->
                                (current as? UserScriptsModal.PreviewLibraryScript)?.copy(
                                    isCompatible = false,
                                    isInstalling = false,
                                    error = INCOMPATIBLE_SCRIPT_ERROR,
                                ) ?: current
                            }
                            emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.USERSCRIPT_INCOMPATIBLE))
                        }
                    }
                }.onFailure { err ->
                    updateActiveModal { current ->
                        (current as? UserScriptsModal.PreviewLibraryScript)?.copy(
                            isInstalling = false,
                            error = err.message ?: DEFAULT_SAVE_ERROR,
                        ) ?: current
                    }
                    emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
                }
            } finally {
                _libraryState.update { current ->
                    if (current.activeInstallId == modal.item.id) {
                        current.copy(activeInstallId = null)
                    } else {
                        current
                    }
                }
            }
        }
    }

    private fun handleOpenCustomCatalogModal() {
        setActiveModal(
            UserScriptsModal.CustomUserScriptCatalogUrl(
                draftUrl = _libraryState.value.customCatalogUrl.orEmpty(),
                error = null,
                isValidating = false,
            ),
        )
    }

    private fun handleUpdateCustomCatalogUrlDraft(url: String) {
        updateActiveModal { modal ->
            val current = modal as? UserScriptsModal.CustomUserScriptCatalogUrl ?: return@updateActiveModal modal
            current.copy(draftUrl = url, error = null)
        }
    }

    private fun handleSaveCustomCatalogUrl() {
        val modal = _activeModal.value as? UserScriptsModal.CustomUserScriptCatalogUrl ?: return
        if (modal.isValidating) return

        val normalized = AdminUrlValidators.normalizeStartUrl(modal.draftUrl).getOrElse { err ->
            setActiveModal(modal.copy(error = err.message ?: INVALID_URL_ERROR))
            return
        }
        if (!AdminUrlValidators.isAllowedHttpsOrLoopbackUrl(normalized)) {
            setActiveModal(modal.copy(error = HTTPS_OR_LOOPBACK_ERROR))
            return
        }

        setActiveModal(modal.copy(error = null, isValidating = true))
        customCatalogJob?.cancel()
        customCatalogJob = viewModelScope.launch {
            val saved = runCancellableCatching {
                prefsRepository.setCustomUserScriptsLibraryUrl(normalized)
            }
            coroutineContext.ensureActive()
            val latestModal = _activeModal.value as? UserScriptsModal.CustomUserScriptCatalogUrl ?: return@launch
            saved.onSuccess {
                setActiveModal(null)
                emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.CATALOG_UPDATED))
                handleLoadLibrary(forceNetwork = true)
            }.onFailure {
                setActiveModal(
                    latestModal.copy(
                        error = "Unable to save catalog URL.",
                        isValidating = false,
                    ),
                )
            }
        }
    }

    private fun handleResetCustomCatalogUrl() {
        customCatalogJob?.cancel()
        customCatalogJob = viewModelScope.launch {
            val cleared = runCancellableCatching {
                prefsRepository.setCustomUserScriptsLibraryUrl(null)
            }
            coroutineContext.ensureActive()
            cleared.onSuccess {
                if (_activeModal.value is UserScriptsModal.CustomUserScriptCatalogUrl) {
                    setActiveModal(null)
                }
                emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.CATALOG_RESET))
                handleLoadLibrary(forceNetwork = false)
            }.onFailure {
                emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            }
        }
    }

    // --- Shared Network, Snapshot, Validation & Queue Helpers ---

    private suspend fun fetchAndDecodeRemoteScript(
        url: String,
        forceNetwork: Boolean,
        suggestedFileName: String?,
        sha256: String?,
        md5: String?,
    ): RemoteScriptFetchOutcome {
        val responseResult = withContext(ioDispatcher) {
            httpFetcher.fetchBytes(
                url = url,
                forceNetwork = forceNetwork,
                userAgent = null,
                maxBytes = UserScriptDiskStore.MAX_USERSCRIPT_BYTES,
            )
        }
        responseResult.exceptionOrNull()?.let { err ->
            if (err is CancellationException) throw err
            return RemoteScriptFetchOutcome.Failure(
                message = err.message ?: "Network error",
                toastKey = AdminToastKey.OPERATION_FAILED,
            )
        }

        val response = responseResult.getOrThrow()
        if (response.statusCode !in 200..299) {
            return RemoteScriptFetchOutcome.Failure(
                message = "HTTP ${response.statusCode}",
                toastKey = AdminToastKey.OPERATION_FAILED,
            )
        }
        if (!AdminUrlValidators.isAllowedHttpsOrLoopbackUrl(response.finalUrl)) {
            return RemoteScriptFetchOutcome.Failure(
                message = HTTPS_OR_LOOPBACK_ERROR,
                toastKey = AdminToastKey.OPERATION_FAILED,
            )
        }
        val bytes = response.bodyBytes
        if (bytes.isEmpty() || bytes.size.toLong() > UserScriptDiskStore.MAX_USERSCRIPT_BYTES) {
            return RemoteScriptFetchOutcome.Failure(
                message = "UserScript response size is invalid",
                toastKey = AdminToastKey.USERSCRIPT_READ_FAILED,
            )
        }

        val checksumOk = withContext(defaultDispatcher) {
            val shaPass = sha256 == null || verifySha256Fn(bytes, sha256)
            val md5Pass = md5 == null || verifyMd5Fn(bytes, md5)
            shaPass && md5Pass
        }
        if (!checksumOk) {
            return RemoteScriptFetchOutcome.Failure(
                message = "UserScript checksum verification failed",
                toastKey = AdminToastKey.OPERATION_FAILED,
            )
        }

        val rawSource = withContext(defaultDispatcher) {
            decodeStrictUtf8(bytes)
        }.getOrElse { err ->
            return RemoteScriptFetchOutcome.Failure(
                message = err.message ?: "UserScript payload is not valid UTF-8",
                toastKey = AdminToastKey.USERSCRIPT_READ_FAILED,
            )
        }

        val resolvedSuggestion = suggestedFileName ?: response.finalUrl.toHttpUrlOrNull()
            ?.pathSegments
            ?.lastOrNull { it.isNotBlank() }

        val parsed = runCancellableCatching {
            withContext(defaultDispatcher) {
                parseUserscriptFn(rawSource, resolvedSuggestion)
            }
        }.getOrElse { err ->
            return RemoteScriptFetchOutcome.Failure(
                message = err.message ?: INVALID_HEADER_ERROR,
                toastKey = AdminToastKey.USERSCRIPT_READ_FAILED,
            )
        }

        return RemoteScriptFetchOutcome.Success(
            suggestedFileName = resolvedSuggestion,
            rawSource = rawSource,
            parsed = parsed,
        )
    }

    private fun launchRefresh(showLoading: Boolean) {
        if (showLoading) {
            _scriptsState.update { it.copy(isLoading = true) }
        }
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            while (true) {
                awaitPendingMutations()
                val seqBefore = mutationCounter.get()
                val snapshotResult = runCancellableCatching {
                    loadScriptsSnapshot()
                }
                coroutineContext.ensureActive()
                val snapshot = snapshotResult.getOrElse {
                    _scriptsState.update { it.copy(isLoading = false) }
                    emitEffect(UserScriptsEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
                    return@launch
                }
                if (mutationCounter.get() != seqBefore || hasPendingMutations()) {
                    continue
                }
                applySnapshotToState(snapshot)
                break
            }
        }
    }

    private suspend fun reloadScriptsIntoState() {
        val snapshot = runCancellableCatching { loadScriptsSnapshot() }.getOrNull() ?: return
        applySnapshotToState(snapshot)
    }

    private suspend fun loadScriptsSnapshot(): ScriptsSnapshot = withContext(ioDispatcher) {
        val visible = prefsRepository.isUserscriptsVisible()
        val storedScripts = userScriptDiskStore.listScripts()
        val allApps = liteAppRepository.getAllLiteApps().map { app ->
            LiteAppOptionUi(
                key = app.key,
                name = app.name,
                sandbox = Sandbox.fromProcessSuffix(app.sandbox.orEmpty()),
            )
        }
        val validAppKeys = allApps.mapTo(hashSetOf()) { it.key }
        val attachmentsByFileName = liteAppRepository.getUserScriptAttachmentsByFileName()

        // Keep incompatible scripts visible so users can inspect, edit, or delete them.
        val scriptItems = storedScripts.map { stored ->
            UserScriptItemUi(
                fileName = stored.fileName,
                displayName = stored.record.displayName,
                version = stored.record.headers.firstNonBlankValue("@version"),
                runAt = stored.record.runAt,
                matchPatterns = extractMatchPatterns(stored.record.headers),
                isCompatible = stored.record.isCompatible,
                assignedLiteAppKeys = attachmentsByFileName[stored.fileName]
                    .orEmpty()
                    .intersect(validAppKeys),
            )
        }

        ScriptsSnapshot(
            userscriptsVisible = visible,
            storedScripts = storedScripts,
            scripts = scriptItems,
            allLiteApps = allApps,
        )
    }

    private fun applySnapshotToState(snapshot: ScriptsSnapshot) {
        _scriptsState.update { current ->
            current.copy(
                isLoading = false,
                userscriptsVisible = snapshot.userscriptsVisible,
                scripts = snapshot.scripts,
                allLiteApps = snapshot.allLiteApps,
            )
        }
        if (_libraryState.value.items.isNotEmpty()) {
            _libraryState.update { current ->
                val refreshedItems = current.items.map { itemUi ->
                    itemUi.copy(
                        installedFileName = findInstalledFileName(itemUi.item, snapshot.storedScripts),
                    )
                }
                current.copy(
                    items = refreshedItems,
                    visibleItems = filterLibraryItems(
                        items = refreshedItems,
                        selectedCategory = current.selectedCategory,
                        searchQuery = current.searchQuery,
                    ),
                )
            }
        }
    }

    private suspend fun loadLiteAppOptionsSafe(): List<LiteAppOptionUi> = runCancellableCatching {
        liteAppRepository.getAllLiteApps().map { app ->
            LiteAppOptionUi(
                key = app.key,
                name = app.name,
                sandbox = Sandbox.fromProcessSuffix(app.sandbox.orEmpty()),
            )
        }
    }.getOrDefault(_scriptsState.value.allLiteApps)

    private fun enqueueMutation(block: suspend () -> Unit) {
        synchronized(mutationQueueLock) {
            mutationQueue.addLast(block)
            if (mutationDrainJob?.isActive == true) return
            mutationDrainJob = viewModelScope.launch {
                while (true) {
                    val next = synchronized(mutationQueueLock) {
                        if (mutationQueue.isEmpty()) {
                            mutationDrainJob = null
                            null
                        } else {
                            mutationQueue.removeFirst()
                        }
                    } ?: break
                    next()
                }
            }
        }
    }

    private suspend fun awaitPendingMutations() {
        while (true) {
            val activeDrain = synchronized(mutationQueueLock) { mutationDrainJob }
            if (activeDrain == null || !activeDrain.isActive) {
                if (!hasPendingMutations()) return
            } else {
                activeDrain.join()
            }
        }
    }

    private fun hasPendingMutations(): Boolean = synchronized(mutationQueueLock) {
        mutationQueue.isNotEmpty() || mutationDrainJob?.isActive == true
    }

    private fun setActiveModal(modal: UserScriptsModal?) {
        _activeModal.value = modal
        _scriptsState.update { it.copy(activeModal = modal) }
    }

    private inline fun updateActiveModal(transform: (UserScriptsModal?) -> UserScriptsModal?) {
        val next = transform(_activeModal.value)
        if (next != _activeModal.value) {
            setActiveModal(next)
        }
    }

    private fun findInstalledFileName(
        item: UserScriptLibraryItem,
        diskScripts: List<StoredUserScript>,
    ): String? {
        val byFileName = diskScripts.firstOrNull {
            it.fileName.equals(item.fileName, ignoreCase = true)
        }?.fileName
        if (byFileName != null) return byFileName

        val trimmedName = item.name.trim()
        if (trimmedName.isEmpty()) return null
        return diskScripts.firstOrNull {
            it.record.displayName.trim().equals(trimmedName, ignoreCase = true)
        }?.fileName
    }

    private fun filterLibraryItems(
        items: List<UserScriptLibraryItemUi>,
        selectedCategory: String?,
        searchQuery: String,
    ): List<UserScriptLibraryItemUi> {
        val trimmedQuery = searchQuery.trim()
        if (selectedCategory == null && trimmedQuery.isEmpty()) {
            return items
        }
        return items.filter { entry ->
            val matchesCategory = selectedCategory == null ||
                entry.item.category.equals(selectedCategory, ignoreCase = true)
            val matchesQuery = trimmedQuery.isEmpty() ||
                entry.item.name.contains(trimmedQuery, ignoreCase = true) ||
                entry.item.description.contains(trimmedQuery, ignoreCase = true) ||
                entry.item.fileName.contains(trimmedQuery, ignoreCase = true) ||
                entry.item.author?.contains(trimmedQuery, ignoreCase = true) == true ||
                entry.item.matchSummary.contains(trimmedQuery, ignoreCase = true)
            matchesCategory && matchesQuery
        }
    }

    private fun extractMatchPatterns(headers: List<UserScriptHeaderEntry>): List<String> {
        val matches = headers.collectNonBlankValues("@match")
        if (matches.isNotEmpty()) return matches
        return headers.collectNonBlankValues("@include")
    }

    private fun List<UserScriptHeaderEntry>.firstNonBlankValue(key: String): String? =
        firstOrNull { it.key.equals(key, ignoreCase = true) }
            ?.values
            ?.firstOrNull { it.isNotBlank() }
            ?.trim()

    private fun List<UserScriptHeaderEntry>.collectNonBlankValues(key: String): List<String> =
        filter { it.key.equals(key, ignoreCase = true) }
            .flatMap { it.values }
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    private fun isValidMatchPattern(pattern: String): Boolean {
        if (pattern.any { it.isWhitespace() || it.isISOControl() }) return false
        if (HEADER_MARKER_REGEX.containsMatchIn(pattern)) return false
        val schemeSplit = pattern.indexOf("://")
        if (schemeSplit <= 0) return false
        val scheme = pattern.substring(0, schemeSplit).lowercase(Locale.ROOT)
        if (scheme != "*" && scheme != "http" && scheme != "https") return false
        val rest = pattern.substring(schemeSplit + 3)
        if (rest.isEmpty() || "://" in rest) return false
        val pathSlash = rest.indexOf('/')
        if (pathSlash <= 0) return false
        val host = rest.substring(0, pathSlash)
        return host.isNotEmpty() && !host.endsWith(".*")
    }

    private fun decodeStrictUtf8(bytes: ByteArray): Result<String> {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            val decoded = decoder.decode(ByteBuffer.wrap(bytes)).toString()
            if (decoded.isBlank()) {
                Result.failure(IllegalArgumentException("UserScript payload is blank"))
            } else {
                Result.success(decoded)
            }
        } catch (e: CharacterCodingException) {
            Result.failure(IllegalArgumentException("Payload is not valid UTF-8", e))
        }
    }

    private fun emitEffect(effect: UserScriptsEffect) {
        val result = _effects.trySend(effect)
        if (!result.isSuccess) {
            viewModelScope.launch { _effects.send(effect) }
        }
    }

    private inline fun <T> runCancellableCatching(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        Result.failure(e)
    }

    private data class ScriptsSnapshot(
        val userscriptsVisible: Boolean,
        val storedScripts: List<StoredUserScript>,
        val scripts: List<UserScriptItemUi>,
        val allLiteApps: List<LiteAppOptionUi>,
    )

    private data class EditorValidationResult(
        val displayName: String?,
        val isCompatible: Boolean,
        val parseError: String?,
        val parsedRunAt: UserScriptRunAt?,
        val matchCount: Int,
    )

    private sealed interface AssignmentSaveOutcome {
        data object Saved : AssignmentSaveOutcome
        data object Incompatible : AssignmentSaveOutcome
    }

    private sealed interface ReviewSaveOutcome {
        data class Saved(val saved: StoredUserScript) : ReviewSaveOutcome
        data object Incompatible : ReviewSaveOutcome
    }

    private sealed interface RemoteScriptFetchOutcome {
        data class Success(
            val suggestedFileName: String?,
            val rawSource: String,
            val parsed: UserScriptRecord,
        ) : RemoteScriptFetchOutcome

        data class Failure(
            val message: String,
            val toastKey: AdminToastKey,
        ) : RemoteScriptFetchOutcome
    }

    companion object {
        const val EDITOR_VALIDATION_DEBOUNCE_MS: Long = 180L
        private const val MAX_SCRIPT_NAME_LENGTH: Int = 128
        private const val DEFAULT_CREATE_MATCH_PATTERN: String = "https://*/*"
        private const val ALL_HTTP_MATCH_PATTERN: String = "*://*/*"
        private const val DEFAULT_DISPLAY_NAME: String = "UserScript"
        private const val INVALID_URL_ERROR: String = "Enter a valid URL"
        private const val HTTPS_OR_LOOPBACK_ERROR: String = "URL must use https:// or loopback http://"
        private const val INVALID_HEADER_ERROR: String = "Invalid UserScript metadata header"
        private const val INCOMPATIBLE_SCRIPT_ERROR: String =
            "Incompatible UserScript: @require and non-'none' @grant are unsupported"
        private const val DEFAULT_CREATE_ERROR: String = "Unable to create UserScript"
        private const val DEFAULT_SAVE_ERROR: String = "Unable to save UserScript"

        private val HEADER_MARKER_REGEX: Regex = Regex("==/?UserScript==", RegexOption.IGNORE_CASE)
    }
}
