package com.litebox.feature.admin.create

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.litebox.core.database.LiteAppRepository
import com.litebox.core.model.BrowserDestination
import com.litebox.core.model.DEFAULT_LITE_APP_KEY
import com.litebox.core.model.Endpoint
import com.litebox.core.model.EndpointRole
import com.litebox.core.model.LiteApp
import com.litebox.core.model.LiteAppLaunchRequest
import com.litebox.core.model.LiteAppValidators
import com.litebox.core.model.LiteAppsLibraryCatalog
import com.litebox.core.model.LiteAppsLibraryItem
import com.litebox.core.model.Sandbox
import com.litebox.core.network.HttpFetcher
import com.litebox.core.prefs.PrefsRepository
import com.litebox.core.rustbridge.RustCoreBridge
import com.litebox.core.ui.icons.LiteAppIconStore
import com.litebox.feature.admin.AdminRoute
import com.litebox.feature.admin.AdminToastKey
import com.litebox.feature.admin.IconDecodeGateway
import com.litebox.feature.admin.PinShortcutOutcome
import com.litebox.feature.admin.ShortcutPinGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import kotlin.coroutines.coroutineContext

/**
 * ViewModel owning `CreateLiteApp` (cancellable HTTP-first Rust discovery, icon/color/sandbox/feed
 * configuration, duplicate URL guard, collision-free key creation) and `LiteAppsLibrary` (bundled
 * and custom HTTPS/loopback JSON catalog loading, category/search filtering, and 1-tap install).
 */
class CreateAndLibraryViewModel(
    private val liteAppRepository: LiteAppRepository,
    private val prefsRepository: PrefsRepository,
    private val httpFetcher: HttpFetcher,
    private val metadataDiscoverer: LiteAppMetadataDiscoverer,
    private val iconDecodeGateway: IconDecodeGateway,
    private val shortcutPinGateway: ShortcutPinGateway,
    private val filesDir: File,
    private val bundledLibraryJsonProvider: () -> String,
    private val generateLiteAppKeyFn: (String) -> String = RustCoreBridge::generateLiteAppKey,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    private val _createState = MutableStateFlow(CreateLiteAppUiState())
    val createState: StateFlow<CreateLiteAppUiState> = _createState.asStateFlow()

    private val _libraryState = MutableStateFlow(LibraryUiState())
    val libraryState: StateFlow<LibraryUiState> = _libraryState.asStateFlow()

    private val _activeModal = MutableStateFlow<CreateAndLibraryModal?>(null)
    val activeModal: StateFlow<CreateAndLibraryModal?> = _activeModal.asStateFlow()

    private val _effects = Channel<CreateAndLibraryEffect>(Channel.BUFFERED)
    val effects: Flow<CreateAndLibraryEffect> = _effects.receiveAsFlow()

    private var prepareMetadataJob: Job? = null
    private var discoverJob: Job? = null
    private var iconFetchJob: Job? = null
    private var saveJob: Job? = null
    private var loadLibraryJob: Job? = null
    private var installJob: Job? = null
    private var customCatalogJob: Job? = null
    private var refreshPersistenceJob: Job? = null

    private var formGeneration: Long = 0L
    private var userEditedName: Boolean = false
    private var userSelectedThemeColor: Boolean = false
    private var userPickedCustomIcon: Boolean = false
    private var userEditedHomePinInCurrentForm: Boolean = false
    private var pendingOpenAfterDuplicateConfirm: Boolean = false
    private var prefilledFeedUrl: String? = null
    private var prefilledCanonicalStartUrl: String? = null

    init {
        loadFormMetadataAsync(expectedGeneration = formGeneration)
    }

    /** Handles a typed user event from `CreateLiteAppScreen`, `LiteAppsLibraryScreen`, or `AdminModalHost`. */
    fun onEvent(event: CreateAndLibraryEvent) {
        when (event) {
            is CreateAndLibraryEvent.PrepareCreateForm -> handlePrepareCreateForm(event)
            is CreateAndLibraryEvent.UpdateUrlInput -> handleUpdateUrlInput(event.url)
            CreateAndLibraryEvent.DiscoverPageMetadata -> handleDiscoverPageMetadata()
            is CreateAndLibraryEvent.UpdateNameInput -> handleUpdateNameInput(event.name)
            CreateAndLibraryEvent.OpenThemeColorPicker ->
                _activeModal.value = CreateAndLibraryModal.ThemeColorPicker(hexInputError = null)
            is CreateAndLibraryEvent.SelectThemeColorHex -> handleSelectThemeColorHex(event.hex)
            is CreateAndLibraryEvent.ApplyCustomThemeColorHex -> handleApplyCustomThemeColorHex(event.rawHex)
            CreateAndLibraryEvent.OpenSandboxPicker ->
                _activeModal.value = CreateAndLibraryModal.SandboxPicker
            is CreateAndLibraryEvent.SelectSandbox -> handleSelectSandbox(event.sandbox)
            CreateAndLibraryEvent.ToggleAddToHomeScreen -> handleToggleAddToHomeScreen()
            is CreateAndLibraryEvent.SelectDiscoveredIcon -> handleSelectDiscoveredIcon(event.url)
            CreateAndLibraryEvent.RequestPickLocalIcon ->
                emitEffect(CreateAndLibraryEffect.LaunchLocalIconPicker)
            is CreateAndLibraryEvent.OnLocalIconPicked -> handleOnLocalIconPicked(event.pngBytes)
            CreateAndLibraryEvent.OnLocalIconPickFailed ->
                emitEffect(CreateAndLibraryEffect.ShowToast(AdminToastKey.ICON_PICK_FAILED))
            CreateAndLibraryEvent.ResetIconToMonogram -> handleResetIconToMonogram()
            is CreateAndLibraryEvent.ToggleDiscoveredFeed -> handleToggleDiscoveredFeed(event.url)
            is CreateAndLibraryEvent.SubmitCreate ->
                handleSubmitCreate(allowDuplicate = false, openAfterCreate = event.openAfterCreate)
            is CreateAndLibraryEvent.ConfirmDuplicateCreateAnyway ->
                handleConfirmDuplicateCreateAnyway(openAfterCreate = event.openAfterCreate)
            is CreateAndLibraryEvent.OpenExistingDuplicate -> handleOpenExistingDuplicate(event.liteAppKey)
            is CreateAndLibraryEvent.LoadLibrary -> handleLoadLibrary(forceNetwork = event.forceNetwork)
            is CreateAndLibraryEvent.UpdateLibrarySearch -> handleUpdateLibrarySearch(event.query)
            is CreateAndLibraryEvent.SelectLibraryCategory -> handleSelectLibraryCategory(event.category)
            is CreateAndLibraryEvent.InstallRecipe -> handleInstallRecipe(event.item)
            is CreateAndLibraryEvent.CustomizeRecipe -> handleCustomizeRecipe(event.item)
            is CreateAndLibraryEvent.OpenInstalledRecipe -> handleOpenInstalledRecipe(event.liteAppKey)
            CreateAndLibraryEvent.OpenCustomCatalogModal -> handleOpenCustomCatalogModal()
            is CreateAndLibraryEvent.UpdateCustomCatalogDraft -> handleUpdateCustomCatalogDraft(event.url)
            CreateAndLibraryEvent.SubmitCustomCatalogUrl -> handleSubmitCustomCatalogUrl()
            CreateAndLibraryEvent.ResetCustomCatalogToBundled -> handleResetCustomCatalogToBundled()
            CreateAndLibraryEvent.DismissModal -> handleDismissModal()
        }
    }

    /** Refreshes sandbox labels and library installed-app indicators after sibling ViewModel changes. */
    fun refreshFromPersistence() {
        refreshPersistenceJob?.cancel()
        val generationAtStart = formGeneration
        refreshPersistenceJob = viewModelScope.launch {
            val sandboxLabels = loadSandboxLabelsSafe()
            if (formGeneration == generationAtStart) {
                _createState.update { it.copy(sandboxLabels = sandboxLabels) }
            }
            if (_libraryState.value.recipes.isNotEmpty()) {
                refreshLibraryInstalledState()
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        prepareMetadataJob?.cancel()
        discoverJob?.cancel()
        iconFetchJob?.cancel()
        saveJob?.cancel()
        loadLibraryJob?.cancel()
        installJob?.cancel()
        customCatalogJob?.cancel()
        refreshPersistenceJob?.cancel()
    }

    // --- CreateLiteApp Lifecycle & Discovery ---

    private fun handlePrepareCreateForm(event: CreateAndLibraryEvent.PrepareCreateForm) {
        if (_createState.value.isSaving) return
        formGeneration++
        prepareMetadataJob?.cancel()
        discoverJob?.cancel()
        discoverJob = null
        iconFetchJob?.cancel()
        iconFetchJob = null
        pendingOpenAfterDuplicateConfirm = false

        when (_activeModal.value) {
            is CreateAndLibraryModal.ThemeColorPicker,
            CreateAndLibraryModal.SandboxPicker,
            is CreateAndLibraryModal.ConfirmDuplicateUrl,
            -> _activeModal.value = null
            else -> Unit
        }

        val prefilledName = event.prefillName?.trim().orEmpty()
        val prefilledUrl = event.prefillUrl?.trim().orEmpty()
        val prefilledColor = AdminUrlValidators.normalizeThemeColorHex(event.prefillThemeColorHex)
        val prefilledSearchUrl = sanitizeOptionalSearchUrl(event.prefillSearchUrl)
        val sanitizedPrefillFeedUrl = sanitizeOptionalFeedUrl(event.prefillFeedUrl)

        userEditedName = prefilledName.isNotEmpty()
        userSelectedThemeColor = prefilledColor != null
        userPickedCustomIcon = false
        userEditedHomePinInCurrentForm = false
        prefilledFeedUrl = sanitizedPrefillFeedUrl
        prefilledCanonicalStartUrl = prefilledUrl
            .takeIf { it.isNotEmpty() }
            ?.let { AdminUrlValidators.normalizeStartUrl(it).getOrNull() }
            ?.let { AdminUrlValidators.canonicalCompareUrl(it) }

        _createState.value = CreateLiteAppUiState(
            urlInput = prefilledUrl,
            nameInput = prefilledName,
            themeColorHex = prefilledColor,
            discoveredPageColorHex = null,
            selectedSandbox = Sandbox.DEFAULT,
            sandboxLabels = _createState.value.sandboxLabels,
            addToHomeScreen = true,
            iconCandidates = emptyList(),
            selectedIconUrl = null,
            pendingIconPngBytes = null,
            discoveredFeeds = if (sanitizedPrefillFeedUrl != null) {
                listOf(DiscoveredFeedChoiceUi(url = sanitizedPrefillFeedUrl, selected = true))
            } else {
                emptyList()
            },
            prefilledSearchUrl = prefilledSearchUrl,
            isDiscovering = false,
            isSaving = false,
            discoveryNotice = null,
            urlError = null,
            nameError = null,
        )

        loadFormMetadataAsync(expectedGeneration = formGeneration)
    }

    private fun loadFormMetadataAsync(expectedGeneration: Long) {
        prepareMetadataJob?.cancel()
        prepareMetadataJob = viewModelScope.launch {
            val sandboxLabels = loadSandboxLabelsSafe()
            val defaultPinEnabled = runCancellableCatching {
                prefsRepository.isCreateHomeScreenIcons()
            }.getOrDefault(true)
            if (formGeneration != expectedGeneration) return@launch
            _createState.update { current ->
                current.copy(
                    sandboxLabels = sandboxLabels,
                    addToHomeScreen = if (userEditedHomePinInCurrentForm) {
                        current.addToHomeScreen
                    } else {
                        defaultPinEnabled
                    },
                )
            }
        }
    }

    private fun handleUpdateUrlInput(url: String) {
        discoverJob?.cancel()
        discoverJob = null
        iconFetchJob?.cancel()
        iconFetchJob = null
        pendingOpenAfterDuplicateConfirm = false
        if (_activeModal.value is CreateAndLibraryModal.ConfirmDuplicateUrl) {
            _activeModal.value = null
        }
        _createState.update { current ->
            current.copy(
                urlInput = url,
                isDiscovering = false,
                urlError = null,
                discoveryNotice = null,
            )
        }
    }

    private fun handleDiscoverPageMetadata() {
        val current = _createState.value
        if (current.isSaving) return

        discoverJob?.cancel()
        discoverJob = null
        iconFetchJob?.cancel()
        iconFetchJob = null

        val rawInput = current.urlInput
        val normalizedCheck = AdminUrlValidators.normalizeStartUrl(rawInput)
        if (normalizedCheck.isFailure) {
            _createState.update {
                it.copy(
                    isDiscovering = false,
                    urlError = normalizedCheck.exceptionOrNull()?.message ?: INVALID_URL_ERROR,
                )
            }
            return
        }

        val generationAtStart = formGeneration
        _createState.update {
            it.copy(
                isDiscovering = true,
                urlError = null,
                discoveryNotice = null,
            )
        }

        discoverJob = viewModelScope.launch {
            val outcome = runCancellableCatching {
                metadataDiscoverer.discover(rawInput)
            }.getOrElse { error ->
                val normalizedUrl = normalizedCheck.getOrDefault(rawInput.trim())
                val hostFallback = normalizedUrl.toHttpUrlOrNull()
                    ?.host
                    ?.removePrefix("[")
                    ?.removeSuffix("]")
                    ?.takeIf { it.isNotBlank() }
                    ?: normalizedUrl.ifBlank { "Lite-App" }
                DiscoveryOutcome.PartialOrFailed(
                    startUrl = normalizedUrl,
                    suggestedName = hostFallback,
                    errorMessage = error.message ?: error::class.simpleName ?: "Metadata parse error",
                )
            }
            coroutineContext.ensureActive()
            if (formGeneration != generationAtStart) return@launch
            applyDiscoveryOutcome(expectedRawInput = rawInput, outcome = outcome)
        }
    }

    private fun applyDiscoveryOutcome(
        expectedRawInput: String,
        outcome: DiscoveryOutcome,
    ) {
        when (outcome) {
            is DiscoveryOutcome.Discovered -> {
                _createState.update { current ->
                    val nextUrl = if (current.urlInput == expectedRawInput) outcome.startUrl else current.urlInput
                    val shouldReplaceName = !userEditedName || current.nameInput.isBlank()
                    val nextName = if (shouldReplaceName) outcome.suggestedName else current.nameInput
                    val nextThemeColor = if (!userSelectedThemeColor) {
                        outcome.themeColorHex
                    } else {
                        current.themeColorHex
                    }
                    val keepCustomIcon = userPickedCustomIcon && current.pendingIconPngBytes != null
                    val validatedBestIconBytes = outcome.bestIconPngBytes
                        ?.takeIf(::isValidPngPayload)
                        ?.copyOf()
                    val nextSelectedIconUrl = if (keepCustomIcon) current.selectedIconUrl else outcome.bestIconUrl
                    val nextIconBytes = if (keepCustomIcon) {
                        current.pendingIconPngBytes
                    } else {
                        validatedBestIconBytes
                    }
                    val existingSelections = current.discoveredFeeds.associate { it.url to it.selected }
                    val preservedPrefillFeed = prefilledFeedUrl?.takeIf {
                        prefilledCanonicalStartUrl != null &&
                            AdminUrlValidators.canonicalCompareUrl(nextUrl) == prefilledCanonicalStartUrl
                    }
                    val mergedFeedUrls = (listOfNotNull(preservedPrefillFeed) + outcome.discoveredFeedUrls).distinct()
                    val nextFeeds = mergedFeedUrls.map { url ->
                        DiscoveredFeedChoiceUi(url = url, selected = existingSelections[url] ?: true)
                    }

                    current.copy(
                        urlInput = nextUrl,
                        nameInput = nextName,
                        nameError = if (shouldReplaceName) null else current.nameError,
                        themeColorHex = nextThemeColor,
                        discoveredPageColorHex = outcome.themeColorHex,
                        iconCandidates = outcome.iconCandidates,
                        selectedIconUrl = nextSelectedIconUrl,
                        pendingIconPngBytes = nextIconBytes,
                        discoveredFeeds = nextFeeds,
                        isDiscovering = false,
                        discoveryNotice = null,
                    )
                }
            }

            is DiscoveryOutcome.ManualOnly -> {
                val notice = when (outcome.reason) {
                    DiscoveryNotice.CLEARTEXT_HTTP_MANUAL_ONLY -> CLEARTEXT_DISCOVERY_NOTICE
                }
                _createState.update { current ->
                    val nextUrl = if (current.urlInput == expectedRawInput) outcome.startUrl else current.urlInput
                    val shouldFillName = !userEditedName && current.nameInput.isBlank()
                    current.copy(
                        urlInput = nextUrl,
                        nameInput = if (shouldFillName) outcome.suggestedName else current.nameInput,
                        nameError = if (shouldFillName) null else current.nameError,
                        isDiscovering = false,
                        discoveryNotice = notice,
                    )
                }
            }

            is DiscoveryOutcome.PartialOrFailed -> {
                val notice = if (outcome.errorMessage.isBlank()) {
                    MANUAL_DISCOVERY_FALLBACK_NOTICE
                } else {
                    "Auto-discovery unavailable (${outcome.errorMessage}); fill details manually."
                }
                _createState.update { current ->
                    val nextUrl = if (current.urlInput == expectedRawInput) outcome.startUrl else current.urlInput
                    val shouldFillName = !userEditedName && current.nameInput.isBlank()
                    current.copy(
                        urlInput = nextUrl,
                        nameInput = if (shouldFillName) outcome.suggestedName else current.nameInput,
                        nameError = if (shouldFillName) null else current.nameError,
                        isDiscovering = false,
                        discoveryNotice = notice,
                    )
                }
            }
        }
    }

    private fun handleUpdateNameInput(name: String) {
        userEditedName = name.isNotBlank()
        _createState.update { it.copy(nameInput = name, nameError = null) }
    }

    private fun handleSelectThemeColorHex(hex: String?) {
        if (hex == null) {
            userSelectedThemeColor = true
            _createState.update { it.copy(themeColorHex = null) }
            _activeModal.value = null
            return
        }
        val normalized = AdminUrlValidators.normalizeThemeColorHex(hex)
        if (normalized == null) {
            _activeModal.value = CreateAndLibraryModal.ThemeColorPicker(hexInputError = INVALID_THEME_HEX_ERROR)
            return
        }
        userSelectedThemeColor = true
        _createState.update { it.copy(themeColorHex = normalized) }
        _activeModal.value = null
    }

    private fun handleApplyCustomThemeColorHex(rawHex: String) {
        val normalized = AdminUrlValidators.normalizeThemeColorHex(rawHex)
        if (normalized == null) {
            _activeModal.value = CreateAndLibraryModal.ThemeColorPicker(hexInputError = INVALID_THEME_HEX_ERROR)
            return
        }
        userSelectedThemeColor = true
        _createState.update { it.copy(themeColorHex = normalized) }
        _activeModal.value = null
    }

    private fun handleSelectSandbox(sandbox: Sandbox) {
        _createState.update { it.copy(selectedSandbox = sandbox) }
        _activeModal.value = null
    }

    private fun handleToggleAddToHomeScreen() {
        userEditedHomePinInCurrentForm = true
        _createState.update { it.copy(addToHomeScreen = !it.addToHomeScreen) }
    }

    private fun handleSelectDiscoveredIcon(url: String) {
        val trimmedUrl = url.trim()
        if (!AdminUrlValidators.isAllowedHttpsOrLoopbackUrl(trimmedUrl)) {
            emitEffect(CreateAndLibraryEffect.ShowToast(AdminToastKey.ICON_PICK_FAILED))
            return
        }
        val current = _createState.value
        iconFetchJob?.cancel()
        val generationAtStart = formGeneration
        if (trimmedUrl != current.selectedIconUrl) {
            userPickedCustomIcon = false
            _createState.update {
                it.copy(
                    selectedIconUrl = trimmedUrl,
                    pendingIconPngBytes = null,
                )
            }
        }
        iconFetchJob = viewModelScope.launch {
            val fetched = runCancellableCatching {
                withContext(ioDispatcher) { iconDecodeGateway.fetchRemoteIconPng(trimmedUrl) }.getOrThrow()
            }
            coroutineContext.ensureActive()
            if (formGeneration != generationAtStart || _createState.value.selectedIconUrl != trimmedUrl) {
                return@launch
            }
            fetched.onSuccess { bytes ->
                if (isValidPngPayload(bytes)) {
                    userPickedCustomIcon = false
                    _createState.update { it.copy(pendingIconPngBytes = bytes.copyOf()) }
                } else {
                    _createState.update { it.copy(pendingIconPngBytes = null) }
                    emitEffect(CreateAndLibraryEffect.ShowToast(AdminToastKey.ICON_PICK_FAILED))
                }
            }.onFailure {
                _createState.update { it.copy(pendingIconPngBytes = null) }
                emitEffect(CreateAndLibraryEffect.ShowToast(AdminToastKey.ICON_PICK_FAILED))
            }
        }
    }

    private fun handleOnLocalIconPicked(pngBytes: ByteArray) {
        if (!isValidPngPayload(pngBytes)) {
            emitEffect(CreateAndLibraryEffect.ShowToast(AdminToastKey.ICON_PICK_FAILED))
            return
        }
        iconFetchJob?.cancel()
        iconFetchJob = null
        userPickedCustomIcon = true
        _createState.update {
            it.copy(
                selectedIconUrl = null,
                pendingIconPngBytes = pngBytes.copyOf(),
            )
        }
    }

    private fun handleResetIconToMonogram() {
        iconFetchJob?.cancel()
        iconFetchJob = null
        userPickedCustomIcon = true
        _createState.update {
            it.copy(
                selectedIconUrl = null,
                pendingIconPngBytes = null,
            )
        }
    }

    private fun handleToggleDiscoveredFeed(url: String) {
        _createState.update { current ->
            val updatedFeeds = current.discoveredFeeds.map { choice ->
                if (choice.url == url) choice.copy(selected = !choice.selected) else choice
            }
            current.copy(discoveredFeeds = updatedFeeds)
        }
    }

    private fun handleConfirmDuplicateCreateAnyway(openAfterCreate: Boolean) {
        val shouldOpen = openAfterCreate || pendingOpenAfterDuplicateConfirm
        pendingOpenAfterDuplicateConfirm = false
        _activeModal.value = null
        handleSubmitCreate(allowDuplicate = true, openAfterCreate = shouldOpen)
    }

    private fun handleOpenExistingDuplicate(liteAppKey: String) {
        pendingOpenAfterDuplicateConfirm = false
        _activeModal.value = null
        emitEffect(
            CreateAndLibraryEffect.LaunchLiteApp(
                LiteAppLaunchRequest(
                    liteAppKey = liteAppKey,
                    destination = BrowserDestination.WEB,
                ),
            ),
        )
    }

    private fun handleSubmitCreate(
        allowDuplicate: Boolean,
        openAfterCreate: Boolean,
    ) {
        val current = _createState.value
        if (current.isSaving) return

        discoverJob?.cancel()
        discoverJob = null
        iconFetchJob?.cancel()
        iconFetchJob = null

        val nameError = validateLiteAppName(current.nameInput)
        val normalizedStartUrlResult = AdminUrlValidators.normalizeStartUrl(current.urlInput)
        val urlError = normalizedStartUrlResult.exceptionOrNull()?.message
            ?: normalizedStartUrlResult.getOrNull()
                ?.takeUnless { LiteAppValidators.isNavigableStartUrl(it) }
                ?.let { INVALID_URL_ERROR }

        if (nameError != null || urlError != null) {
            _createState.update {
                it.copy(
                    isDiscovering = false,
                    nameError = nameError,
                    urlError = urlError,
                )
            }
            return
        }

        val trimmedName = current.nameInput.trim()
        val normalizedStartUrl = normalizedStartUrlResult.getOrThrow()
        val themeColorHex = AdminUrlValidators.normalizeThemeColorHex(current.themeColorHex)
        val validatedSearchUrl = sanitizeOptionalSearchUrl(current.prefilledSearchUrl)
        val validatedFeeds = current.discoveredFeeds
            .filter { it.selected }
            .mapNotNull { sanitizeOptionalFeedUrl(it.url) }
            .distinct()
        val iconBytesCopy = current.pendingIconPngBytes?.copyOf()

        _createState.update {
            it.copy(
                isDiscovering = false,
                isSaving = true,
                urlError = null,
                nameError = null,
            )
        }

        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            try {
                val existingApps = liteAppRepository.getAllLiteApps()
                if (!allowDuplicate) {
                    val canonicalTarget = AdminUrlValidators.canonicalCompareUrl(normalizedStartUrl)
                    val duplicate = existingApps.firstOrNull { app ->
                        AdminUrlValidators.canonicalCompareUrl(app.startUrl) == canonicalTarget
                    }
                    if (duplicate != null) {
                        pendingOpenAfterDuplicateConfirm = openAfterCreate
                        _createState.update {
                            it.copy(
                                isSaving = false,
                                urlInput = normalizedStartUrl,
                            )
                        }
                        _activeModal.value = CreateAndLibraryModal.ConfirmDuplicateUrl(
                            existingLiteAppKey = duplicate.key,
                            existingName = duplicate.name,
                            normalizedUrl = normalizedStartUrl,
                        )
                        return@launch
                    }
                }

                val newApp = createAndPersistNewLiteApp(
                    existingApps = existingApps,
                    name = trimmedName,
                    startUrl = normalizedStartUrl,
                    sandbox = current.selectedSandbox,
                    themeColorHex = themeColorHex,
                    searchUrl = validatedSearchUrl,
                    feedUrls = validatedFeeds,
                    iconPngBytes = iconBytesCopy,
                    shouldPinShortcut = current.addToHomeScreen,
                )

                if (_libraryState.value.recipes.isNotEmpty()) {
                    refreshLibraryInstalledState()
                }

                _createState.update { it.copy(isSaving = false) }
                emitEffect(CreateAndLibraryEffect.NotifyHomeChanged)
                emitEffect(CreateAndLibraryEffect.ShowToast(AdminToastKey.LITE_APP_CREATED, arg = newApp.name))
                if (openAfterCreate) {
                    emitEffect(
                        CreateAndLibraryEffect.LaunchLiteApp(
                            LiteAppLaunchRequest(
                                liteAppKey = newApp.key,
                                destination = BrowserDestination.WEB,
                            ),
                        ),
                    )
                }
                emitEffect(CreateAndLibraryEffect.NavigateBackToHome)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                _createState.update { it.copy(isSaving = false) }
                emitEffect(CreateAndLibraryEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            }
        }
    }

    // --- LiteAppsLibrary Lifecycle, Filtering & 1-Tap Install ---

    private fun handleLoadLibrary(forceNetwork: Boolean) {
        loadLibraryJob?.cancel()
        _libraryState.update { it.copy(isLoading = true) }

        loadLibraryJob = viewModelScope.launch {
            val configuredCustomUrlRaw = runCancellableCatching {
                prefsRepository.getCustomLiteAppsLibraryUrl()?.trim()?.takeIf { it.isNotEmpty() }
            }.getOrNull()

            val validCustomUrl = configuredCustomUrlRaw?.let { raw ->
                AdminUrlValidators.normalizeStartUrl(raw)
                    .getOrNull()
                    ?.takeIf { AdminUrlValidators.isAllowedHttpsOrLoopbackUrl(it) }
            }

            var usedCustomCatalog = false
            var bannerMessage: String? = null
            var items: List<LiteAppsLibraryItem>? = null

            if (configuredCustomUrlRaw != null) {
                if (validCustomUrl == null) {
                    bannerMessage = "Custom catalog URL is invalid; showing bundled catalog."
                } else {
                    val customFetch = fetchAndParseCustomCatalog(
                        catalogUrl = validCustomUrl,
                        forceNetwork = forceNetwork,
                    )
                    customFetch.onSuccess { fetchedItems ->
                        items = fetchedItems
                        usedCustomCatalog = true
                    }.onFailure { err ->
                        val reason = err.message?.takeIf { it.isNotBlank() } ?: "Network error"
                        bannerMessage = "Could not load custom catalog ($reason); showing bundled catalog."
                    }
                }
            }

            val resolvedItems = items ?: runCancellableCatching {
                loadAndParseBundledCatalog()
            }.getOrElse {
                _libraryState.update { current ->
                    current.copy(
                        isLoading = false,
                        bannerMessage = "Unable to load Lite-Apps catalog.",
                    )
                }
                emitEffect(CreateAndLibraryEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
                return@launch
            }

            val existingApps = runCancellableCatching {
                liteAppRepository.getAllLiteApps()
            }.getOrDefault(emptyList())

            applyCatalogToLibraryState(
                items = resolvedItems,
                existingApps = existingApps,
                customCatalogUrl = validCustomUrl ?: configuredCustomUrlRaw,
                usingCustomCatalog = usedCustomCatalog,
                bannerMessage = bannerMessage,
            )
        }
    }

    private suspend fun fetchAndParseCustomCatalog(
        catalogUrl: String,
        forceNetwork: Boolean,
    ): Result<List<LiteAppsLibraryItem>> {
        val responseResult = httpFetcher.fetchBytes(
            url = catalogUrl,
            forceNetwork = forceNetwork,
            userAgent = null,
            maxBytes = MAX_CATALOG_BYTES,
        )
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
        if (response.bodyBytes.size.toLong() > MAX_CATALOG_BYTES) {
            return Result.failure(IllegalStateException("Catalog response exceeds $MAX_CATALOG_BYTES bytes"))
        }
        return runCancellableCatching {
            val rawJson = withContext(defaultDispatcher) {
                response.bodyBytes.toString(Charsets.UTF_8)
            }
            parseAndSanitizeCatalog(rawJson)
        }
    }

    private suspend fun loadAndParseBundledCatalog(): List<LiteAppsLibraryItem> {
        val rawJson = withContext(ioDispatcher) { bundledLibraryJsonProvider() }
        return parseAndSanitizeCatalog(rawJson)
    }

    private suspend fun parseAndSanitizeCatalog(rawJson: String): List<LiteAppsLibraryItem> =
        withContext(defaultDispatcher) {
            val decoded = CATALOG_JSON.decodeFromString<LiteAppsLibraryCatalog>(rawJson)
            decoded.apps.mapNotNull { sanitizeLibraryItem(it) }
        }

    private fun sanitizeLibraryItem(item: LiteAppsLibraryItem): LiteAppsLibraryItem? {
        val trimmedName = item.name.trim()
        if (trimmedName.isEmpty()) return null
        val normalizedStartUrl = AdminUrlValidators.normalizeStartUrl(item.startUrl)
            .getOrNull()
            ?.takeIf {
                AdminUrlValidators.isAllowedHttpsOrLoopbackUrl(it) &&
                    LiteAppValidators.isNavigableStartUrl(it)
            }
            ?: return null

        val category = item.category.trim().ifEmpty { DEFAULT_CATEGORY }
        val themeColorHex = AdminUrlValidators.normalizeThemeColorHex(item.themeColorHex)
        val description = item.description?.trim()?.takeIf { it.isNotEmpty() }
        val searchUrl = sanitizeOptionalSearchUrl(item.searchUrl)
        val feedUrl = sanitizeOptionalFeedUrl(item.feedUrl)

        return LiteAppsLibraryItem(
            name = trimmedName,
            startUrl = normalizedStartUrl,
            category = category,
            themeColorHex = themeColorHex,
            description = description,
            searchUrl = searchUrl,
            feedUrl = feedUrl,
        )
    }

    private fun applyCatalogToLibraryState(
        items: List<LiteAppsLibraryItem>,
        existingApps: List<LiteApp>,
        customCatalogUrl: String?,
        usingCustomCatalog: Boolean,
        bannerMessage: String?,
    ) {
        val installedByCanonical = buildInstalledKeyMap(existingApps)
        val categories = items.map { it.category }.distinct()
        _libraryState.update { current ->
            val recipes = items.map { item ->
                val canonical = AdminUrlValidators.canonicalCompareUrl(item.startUrl)
                LibraryRecipeUi(
                    item = item,
                    installedLiteAppKey = installedByCanonical[canonical],
                )
            }
            val validCategory = current.selectedCategory?.takeIf { selected ->
                categories.any { it.equals(selected, ignoreCase = true) }
            }
            current.copy(
                isLoading = false,
                recipes = recipes,
                visibleRecipes = filterLibraryRecipes(recipes, validCategory, current.searchQuery),
                categories = categories,
                selectedCategory = validCategory,
                customCatalogUrl = customCatalogUrl,
                usingCustomCatalog = usingCustomCatalog,
                bannerMessage = bannerMessage,
            )
        }
    }

    private fun handleUpdateLibrarySearch(query: String) {
        _libraryState.update { current ->
            current.copy(
                searchQuery = query,
                visibleRecipes = filterLibraryRecipes(current.recipes, current.selectedCategory, query),
            )
        }
    }

    private fun handleSelectLibraryCategory(category: String?) {
        _libraryState.update { current ->
            current.copy(
                selectedCategory = category,
                visibleRecipes = filterLibraryRecipes(current.recipes, category, current.searchQuery),
            )
        }
    }

    private fun handleInstallRecipe(item: LiteAppsLibraryItem) {
        if (_libraryState.value.installingUrl != null) return

        val normalizedStartUrl = AdminUrlValidators.normalizeStartUrl(item.startUrl)
            .getOrNull()
            ?.takeIf {
                AdminUrlValidators.isAllowedHttpsOrLoopbackUrl(it) &&
                    LiteAppValidators.isNavigableStartUrl(it)
            }
        if (normalizedStartUrl == null) {
            emitEffect(CreateAndLibraryEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            return
        }

        val trimmedName = item.name.trim().ifEmpty { normalizedStartUrl }
        val validatedSearchUrl = sanitizeOptionalSearchUrl(item.searchUrl)
        val validatedFeedUrl = sanitizeOptionalFeedUrl(item.feedUrl)
        val themeColorHex = AdminUrlValidators.normalizeThemeColorHex(item.themeColorHex)

        _libraryState.update { it.copy(installingUrl = normalizedStartUrl) }
        installJob = viewModelScope.launch {
            try {
                val existingApps = liteAppRepository.getAllLiteApps()
                val targetCanonical = AdminUrlValidators.canonicalCompareUrl(normalizedStartUrl)
                val existingApp = existingApps.firstOrNull { app ->
                    AdminUrlValidators.canonicalCompareUrl(app.startUrl) == targetCanonical
                }
                if (existingApp != null) {
                    markRecipeInstalled(targetCanonical, existingApp.key)
                    emitEffect(
                        CreateAndLibraryEffect.ShowToast(
                            AdminToastKey.LITE_APP_INSTALLED,
                            arg = existingApp.name,
                        ),
                    )
                    return@launch
                }

                val shouldPin = runCancellableCatching {
                    prefsRepository.isCreateHomeScreenIcons()
                }.getOrDefault(true)

                val newApp = createAndPersistNewLiteApp(
                    existingApps = existingApps,
                    name = trimmedName,
                    startUrl = normalizedStartUrl,
                    sandbox = Sandbox.DEFAULT,
                    themeColorHex = themeColorHex,
                    searchUrl = validatedSearchUrl,
                    feedUrls = listOfNotNull(validatedFeedUrl),
                    iconPngBytes = null,
                    shouldPinShortcut = shouldPin,
                )

                markRecipeInstalled(targetCanonical, newApp.key)
                emitEffect(CreateAndLibraryEffect.NotifyHomeChanged)
                emitEffect(CreateAndLibraryEffect.ShowToast(AdminToastKey.LITE_APP_INSTALLED, arg = newApp.name))
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                emitEffect(CreateAndLibraryEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            } finally {
                _libraryState.update { it.copy(installingUrl = null) }
            }
        }
    }

    private fun markRecipeInstalled(canonicalStartUrl: String, liteAppKey: String) {
        _libraryState.update { current ->
            val updatedRecipes = current.recipes.map { recipe ->
                if (AdminUrlValidators.canonicalCompareUrl(recipe.item.startUrl) == canonicalStartUrl) {
                    recipe.copy(installedLiteAppKey = liteAppKey)
                } else {
                    recipe
                }
            }
            current.copy(
                recipes = updatedRecipes,
                visibleRecipes = filterLibraryRecipes(
                    recipes = updatedRecipes,
                    selectedCategory = current.selectedCategory,
                    searchQuery = current.searchQuery,
                ),
            )
        }
    }

    private fun handleCustomizeRecipe(item: LiteAppsLibraryItem) {
        val route = AdminRoute.CreateLiteApp(
            prefillName = item.name.trim().takeIf { it.isNotEmpty() },
            prefillUrl = AdminUrlValidators.normalizeStartUrl(item.startUrl).getOrNull() ?: item.startUrl,
            prefillThemeColorHex = AdminUrlValidators.normalizeThemeColorHex(item.themeColorHex),
            prefillSearchUrl = sanitizeOptionalSearchUrl(item.searchUrl),
            prefillFeedUrl = sanitizeOptionalFeedUrl(item.feedUrl),
        )
        emitEffect(CreateAndLibraryEffect.NavigateToCreateWithPrefill(route))
    }

    private fun handleOpenInstalledRecipe(liteAppKey: String) {
        emitEffect(
            CreateAndLibraryEffect.LaunchLiteApp(
                LiteAppLaunchRequest(
                    liteAppKey = liteAppKey,
                    destination = BrowserDestination.WEB,
                ),
            ),
        )
    }

    private fun handleOpenCustomCatalogModal() {
        _activeModal.value = CreateAndLibraryModal.CustomCatalogUrl(
            draftUrl = _libraryState.value.customCatalogUrl.orEmpty(),
            error = null,
            isValidating = false,
        )
    }

    private fun handleUpdateCustomCatalogDraft(url: String) {
        val modal = _activeModal.value as? CreateAndLibraryModal.CustomCatalogUrl ?: return
        _activeModal.value = modal.copy(draftUrl = url, error = null)
    }

    private fun handleSubmitCustomCatalogUrl() {
        val modal = _activeModal.value as? CreateAndLibraryModal.CustomCatalogUrl ?: return
        if (modal.isValidating) return

        val normalized = AdminUrlValidators.normalizeStartUrl(modal.draftUrl).getOrElse { err ->
            _activeModal.value = modal.copy(error = err.message ?: INVALID_CATALOG_URL_ERROR)
            return
        }
        if (!AdminUrlValidators.isAllowedHttpsOrLoopbackUrl(normalized)) {
            _activeModal.value = modal.copy(error = CUSTOM_CATALOG_HTTPS_ERROR)
            return
        }

        _activeModal.value = modal.copy(error = null, isValidating = true)
        customCatalogJob?.cancel()
        customCatalogJob = viewModelScope.launch {
            val saved = runCancellableCatching {
                prefsRepository.setCustomLiteAppsLibraryUrl(normalized)
            }
            coroutineContext.ensureActive()
            val latestModal = _activeModal.value as? CreateAndLibraryModal.CustomCatalogUrl ?: return@launch
            saved.onSuccess {
                _activeModal.value = null
                emitEffect(CreateAndLibraryEffect.ShowToast(AdminToastKey.CATALOG_UPDATED))
                handleLoadLibrary(forceNetwork = true)
            }.onFailure {
                _activeModal.value = latestModal.copy(
                    error = "Unable to save catalog URL.",
                    isValidating = false,
                )
            }
        }
    }

    private fun handleResetCustomCatalogToBundled() {
        customCatalogJob?.cancel()
        customCatalogJob = viewModelScope.launch {
            val cleared = runCancellableCatching {
                prefsRepository.setCustomLiteAppsLibraryUrl(null)
            }
            cleared.onSuccess {
                if (_activeModal.value is CreateAndLibraryModal.CustomCatalogUrl) {
                    _activeModal.value = null
                }
                emitEffect(CreateAndLibraryEffect.ShowToast(AdminToastKey.CATALOG_RESET))
                handleLoadLibrary(forceNetwork = false)
            }.onFailure {
                emitEffect(CreateAndLibraryEffect.ShowToast(AdminToastKey.OPERATION_FAILED))
            }
        }
    }

    private fun handleDismissModal() {
        if (_activeModal.value is CreateAndLibraryModal.CustomCatalogUrl) {
            customCatalogJob?.cancel()
            customCatalogJob = null
        }
        pendingOpenAfterDuplicateConfirm = false
        _activeModal.value = null
    }

    // --- Shared Persistence, Key Collision & Sanitization Helpers ---

    private suspend fun createAndPersistNewLiteApp(
        existingApps: List<LiteApp>,
        name: String,
        startUrl: String,
        sandbox: Sandbox,
        themeColorHex: String?,
        searchUrl: String?,
        feedUrls: List<String>,
        iconPngBytes: ByteArray?,
        shouldPinShortcut: Boolean,
    ): LiteApp {
        val key = generateUniqueStorageKey(startUrl)
        val nextDisplayOrder = (existingApps.mapNotNull { it.displayOrder }.maxOrNull() ?: -1L) + 1L
        val defaultSettings = liteAppRepository.getSettings(DEFAULT_LITE_APP_KEY)
        val defaultPermissions = liteAppRepository.getPermissions(DEFAULT_LITE_APP_KEY)

        val newApp = LiteApp(
            key = key,
            name = name,
            startUrl = startUrl,
            sandbox = sandbox.suffix,
            themeColorHex = themeColorHex,
            displayOrder = nextDisplayOrder,
            settings = defaultSettings,
            permissions = defaultPermissions,
        )

        persistLiteAppWithRollback(
            liteApp = newApp,
            searchUrl = searchUrl,
            feedUrls = feedUrls,
            iconPngBytes = iconPngBytes,
        )

        if (shouldPinShortcut) {
            requestPinShortcutBestEffort(newApp)
        }
        return newApp
    }

    private suspend fun persistLiteAppWithRollback(
        liteApp: LiteApp,
        searchUrl: String?,
        feedUrls: List<String>,
        iconPngBytes: ByteArray?,
    ) {
        var appInserted = false
        var iconWritten = false
        try {
            liteAppRepository.upsertLiteApp(liteApp)
            appInserted = true

            if (searchUrl != null) {
                liteAppRepository.insertEndpoint(
                    Endpoint(
                        liteAppKey = liteApp.key,
                        role = EndpointRole.SEARCH,
                        url = searchUrl,
                        enabled = true,
                        name = "${liteApp.name} Search",
                        displayOrder = 0L,
                    ),
                )
            }

            feedUrls.forEachIndexed { index, feedUrl ->
                liteAppRepository.insertEndpoint(
                    Endpoint(
                        liteAppKey = liteApp.key,
                        role = EndpointRole.FEED,
                        url = feedUrl,
                        enabled = true,
                        name = if (feedUrls.size == 1) "${liteApp.name} Feed" else "Feed ${index + 1}",
                        displayOrder = index.toLong(),
                    ),
                )
            }

            if (iconPngBytes != null) {
                LiteAppIconStore.writeIconPng(
                    filesDir = filesDir,
                    liteAppKey = liteApp.key,
                    pngBytes = iconPngBytes,
                    ioDispatcher = ioDispatcher,
                ).getOrThrow()
                iconWritten = true
            }
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                if (iconWritten) {
                    runCancellableCatching { LiteAppIconStore.deleteIcon(filesDir, liteApp.key, ioDispatcher) }
                }
                if (appInserted) {
                    runCancellableCatching { liteAppRepository.deleteLiteAppByKey(liteApp.key) }
                }
            }
            throw t
        }
    }

    private suspend fun generateUniqueStorageKey(startUrl: String): String {
        val generated = withContext(defaultDispatcher) {
            generateLiteAppKeyFn(startUrl)
        }
        val base = sanitizeStorageKeyBase(generated)
        if (LiteAppValidators.isValidStorageKey(base) && liteAppRepository.getByKey(base) == null) {
            return base
        }

        var suffixIndex = 2
        while (true) {
            coroutineContext.ensureActive()
            val suffix = "-$suffixIndex"
            val maxPrefixLen = (MAX_STORAGE_KEY_LENGTH - suffix.length).coerceAtLeast(1)
            val prefix = base.take(maxPrefixLen).ifBlank { FALLBACK_KEY_PREFIX.take(maxPrefixLen) }
            val candidate = "$prefix$suffix"
            if (LiteAppValidators.isValidStorageKey(candidate) && liteAppRepository.getByKey(candidate) == null) {
                return candidate
            }
            suffixIndex++
        }
    }

    private fun sanitizeStorageKeyBase(rawKey: String): String {
        var sanitized = rawKey.trim()
            .filterNot { it == '/' || it == '\\' || it == '\u0000' || it.isISOControl() }
            .replace("..", "-")
            .trimStart('.')
        if (sanitized.isBlank() || sanitized.equals(DEFAULT_LITE_APP_KEY, ignoreCase = true)) {
            sanitized = FALLBACK_KEY_PREFIX
        }
        if (sanitized.length > MAX_STORAGE_KEY_LENGTH) {
            sanitized = sanitized.take(MAX_STORAGE_KEY_LENGTH)
        }
        return if (LiteAppValidators.isValidStorageKey(sanitized)) sanitized else FALLBACK_KEY_PREFIX
    }

    private suspend fun requestPinShortcutBestEffort(liteApp: LiteApp) {
        val outcome = runCancellableCatching {
            withContext(ioDispatcher) { shortcutPinGateway.requestPinShortcut(liteApp) }
        }.getOrDefault(PinShortcutOutcome.FAILED)
        // Best-effort shortcut pin during Create/Install; failures do not roll back the saved Lite-App.
        if (outcome == PinShortcutOutcome.FAILED) {
            Unit
        }
    }

    private suspend fun refreshLibraryInstalledState() {
        val existingApps = runCancellableCatching {
            liteAppRepository.getAllLiteApps()
        }.getOrNull() ?: return
        val installedByCanonical = buildInstalledKeyMap(existingApps)
        _libraryState.update { current ->
            val updatedRecipes = current.recipes.map { recipe ->
                val canonical = AdminUrlValidators.canonicalCompareUrl(recipe.item.startUrl)
                recipe.copy(installedLiteAppKey = installedByCanonical[canonical])
            }
            current.copy(
                recipes = updatedRecipes,
                visibleRecipes = filterLibraryRecipes(
                    recipes = updatedRecipes,
                    selectedCategory = current.selectedCategory,
                    searchQuery = current.searchQuery,
                ),
            )
        }
    }

    private suspend fun loadSandboxLabelsSafe(): Map<Sandbox, String> = runCancellableCatching {
        liteAppRepository.getSandboxMetadata()
            .mapNotNull { meta ->
                val label = meta.label?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                meta.sandbox to label
            }
            .toMap()
    }.getOrDefault(emptyMap())

    private fun buildInstalledKeyMap(existingApps: List<LiteApp>): Map<String, String> {
        val map = LinkedHashMap<String, String>(existingApps.size)
        for (app in existingApps) {
            val canonical = AdminUrlValidators.canonicalCompareUrl(app.startUrl)
            if (canonical !in map) {
                map[canonical] = app.key
            }
        }
        return map
    }

    private fun filterLibraryRecipes(
        recipes: List<LibraryRecipeUi>,
        selectedCategory: String?,
        searchQuery: String,
    ): List<LibraryRecipeUi> {
        val trimmedQuery = searchQuery.trim()
        if (selectedCategory == null && trimmedQuery.isEmpty()) {
            return recipes
        }
        return recipes.filter { recipe ->
            val matchesCategory = selectedCategory == null ||
                recipe.item.category.equals(selectedCategory, ignoreCase = true)
            val matchesSearch = trimmedQuery.isEmpty() ||
                recipe.item.name.contains(trimmedQuery, ignoreCase = true) ||
                recipe.item.startUrl.contains(trimmedQuery, ignoreCase = true) ||
                recipe.item.description?.contains(trimmedQuery, ignoreCase = true) == true
            matchesCategory && matchesSearch
        }
    }

    private fun sanitizeOptionalSearchUrl(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return AdminUrlValidators.normalizeSearchQueryUrl(trimmed).getOrNull()
    }

    private fun sanitizeOptionalFeedUrl(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return AdminUrlValidators.normalizeStartUrl(trimmed)
            .getOrNull()
            ?.takeIf {
                AdminUrlValidators.isAllowedHttpsOrLoopbackUrl(it) &&
                    LiteAppValidators.isNavigableStartUrl(it)
            }
    }

    private fun validateLiteAppName(rawName: String): String? {
        val trimmed = rawName.trim()
        return when {
            trimmed.isEmpty() -> "Name cannot be blank"
            trimmed.length > MAX_LITE_APP_NAME_LENGTH -> "Name exceeds $MAX_LITE_APP_NAME_LENGTH characters"
            trimmed.any { it.isISOControl() } -> "Name cannot contain control characters"
            else -> null
        }
    }

    private fun isValidPngPayload(bytes: ByteArray): Boolean {
        if (bytes.size < PNG_MAGIC_HEADER.size || bytes.size.toLong() > LiteAppIconStore.MAX_ICON_BYTES) {
            return false
        }
        for (i in PNG_MAGIC_HEADER.indices) {
            if (bytes[i] != PNG_MAGIC_HEADER[i]) return false
        }
        return true
    }

    private fun emitEffect(effect: CreateAndLibraryEffect) {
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

    companion object {
        const val MAX_CATALOG_BYTES: Long = 1_048_576L
        private const val MAX_STORAGE_KEY_LENGTH: Int = 128
        private const val MAX_LITE_APP_NAME_LENGTH: Int = 128
        private const val FALLBACK_KEY_PREFIX: String = "liteapp"
        private const val DEFAULT_CATEGORY: String = "General"

        private const val CLEARTEXT_DISCOVERY_NOTICE: String =
            "Cleartext HTTP auto-discovery is disabled; fill details manually."
        private const val MANUAL_DISCOVERY_FALLBACK_NOTICE: String =
            "Auto-discovery unavailable; fill details manually."
        private const val INVALID_URL_ERROR: String = "Enter a valid http:// or https:// URL"
        private const val INVALID_THEME_HEX_ERROR: String = "Enter a valid #RGB or #RRGGBB hex color"
        private const val INVALID_CATALOG_URL_ERROR: String = "Enter a valid catalog URL"
        private const val CUSTOM_CATALOG_HTTPS_ERROR: String =
            "Catalog URL must use https:// or loopback http://"

        @OptIn(ExperimentalSerializationApi::class)
        private val CATALOG_JSON: Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

        private val PNG_MAGIC_HEADER: ByteArray = byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4E,
            0x47,
            0x0D,
            0x0A,
            0x1A,
            0x0A,
        )
    }
}
