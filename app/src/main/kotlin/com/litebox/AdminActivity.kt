package com.litebox

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.compose.rememberNavController
import com.litebox.admin.AndroidBackupArchiveGateway
import com.litebox.admin.AndroidBrowserRoleGateway
import com.litebox.admin.AndroidSandboxRuntimeGateway
import com.litebox.admin.AndroidShortcutPinGateway
import com.litebox.admin.AndroidUserScriptTransferGateway
import com.litebox.admin.AndroidWebDataCleanerGateway
import com.litebox.admin.AndroidWorkScheduleGateway
import com.litebox.core.model.AdminDestination
import com.litebox.core.model.LaunchIntentExtras
import com.litebox.core.model.LiteAppLaunchRequest
import com.litebox.core.rustbridge.ProcessGuard
import com.litebox.core.rustbridge.RustCoreBridge
import com.litebox.core.ui.theme.LiteBoxTheme
import com.litebox.di.LiteBoxAppContainer
import com.litebox.feature.admin.AdminRoute
import com.litebox.feature.admin.AdminToastKey
import com.litebox.feature.admin.backup.BackupRestoreEffect
import com.litebox.feature.admin.backup.BackupRestoreEvent
import com.litebox.feature.admin.backup.BackupRestoreViewModel
import com.litebox.feature.admin.create.CreateAndLibraryEffect
import com.litebox.feature.admin.create.CreateAndLibraryEvent
import com.litebox.feature.admin.create.CreateAndLibraryViewModel
import com.litebox.feature.admin.create.LiteAppMetadataDiscoverer
import com.litebox.feature.admin.home.AdminHomeEffect
import com.litebox.feature.admin.home.AdminHomeEvent
import com.litebox.feature.admin.home.AdminHomeViewModel
import com.litebox.feature.admin.resolveInitialDestination
import com.litebox.feature.admin.settings.GlobalSettingsEffect
import com.litebox.feature.admin.settings.GlobalSettingsEvent
import com.litebox.feature.admin.settings.GlobalSettingsViewModel
import com.litebox.feature.admin.toAdminRoute
import com.litebox.feature.admin.ui.AdminNavHost
import com.litebox.feature.admin.userscripts.UserScriptsEffect
import com.litebox.feature.admin.userscripts.UserScriptsEvent
import com.litebox.feature.admin.userscripts.UserScriptsViewModel
import com.litebox.icons.IconPngDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files

/**
 * Primary `singleInstance` Compose host for LiteBox's Home launcher library, Create/Library flows,
 * Tags management, and Global Settings & Diagnostics.
 */
class AdminActivity : ComponentActivity() {
    private lateinit var appContainer: LiteBoxAppContainer

    private val gatewaysHolder: AdminGatewaysViewModel by viewModels {
        AdminGatewaysViewModelFactory(appContainer)
    }

    private val adminHomeViewModel: AdminHomeViewModel by viewModels {
        AdminHomeViewModelFactory(
            appContainer = appContainer,
            gateways = gatewaysHolder,
        )
    }

    private val createAndLibraryViewModel: CreateAndLibraryViewModel by viewModels {
        CreateAndLibraryViewModelFactory(
            appContainer = appContainer,
            gateways = gatewaysHolder,
        )
    }

    private val globalSettingsViewModel: GlobalSettingsViewModel by viewModels {
        GlobalSettingsViewModelFactory(
            appContainer = appContainer,
            gateways = gatewaysHolder,
        )
    }

    private val userScriptsViewModel: UserScriptsViewModel by viewModels {
        UserScriptsViewModelFactory(
            appContainer = appContainer,
            gateways = gatewaysHolder,
        )
    }

    private val backupRestoreViewModel: BackupRestoreViewModel by viewModels {
        BackupRestoreViewModelFactory(
            appContainer = appContainer,
            gateways = gatewaysHolder,
        )
    }

    private var iconDecodeJob: Job? = null
    private var externalScriptReadJob: Job? = null
    private val navCommands = Channel<AdminNavCommand>(Channel.BUFFERED)

    private val pickIconImageLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null || !::appContainer.isInitialized) return@registerForActivityResult
            iconDecodeJob?.cancel()
            iconDecodeJob = lifecycleScope.launch {
                val pngBytes = gatewaysHolder.iconPngDecoder.decodeToBoundedPng(uri).getOrNull()
                if (pngBytes != null) {
                    createAndLibraryViewModel.onEvent(CreateAndLibraryEvent.OnLocalIconPicked(pngBytes))
                } else {
                    createAndLibraryViewModel.onEvent(CreateAndLibraryEvent.OnLocalIconPickFailed)
                }
            }
        }

    private val pickUserScriptFileLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null || !::appContainer.isInitialized) return@registerForActivityResult
            userScriptsViewModel.onEvent(UserScriptsEvent.ImportExternalUri(uri.toString()))
        }

    private val createSingleBackupLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument(BACKUP_ARCHIVE_MIME_TYPE)) { uri ->
            if (!::appContainer.isInitialized) return@registerForActivityResult
            backupRestoreViewModel.onEvent(BackupRestoreEvent.OnSingleBackupUriSelected(uri?.toString()))
        }

    private val selectBackupTreeLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (!::appContainer.isInitialized) return@registerForActivityResult
            backupRestoreViewModel.onEvent(BackupRestoreEvent.OnBackupDirectorySelected(uri?.toString()))
        }

    private val pickRestoreArchivesLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isEmpty() || !::appContainer.isInitialized) return@registerForActivityResult
            backupRestoreViewModel.onEvent(
                BackupRestoreEvent.OnRestoreArchivesPicked(uris.map { it.toString() }),
            )
        }

    private val requestBrowserRoleLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { _ ->
            if (::appContainer.isInitialized) {
                globalSettingsViewModel.refreshOnHostStart()
            }
        }

    private val requestNotificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (::appContainer.isInitialized) {
                globalSettingsViewModel.onEvent(GlobalSettingsEvent.OnNotificationPermissionResult(granted))
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        if (shouldAbortStartup(ProcessGuard.isCurrentProcessPhoenix())) {
            finish()
            return
        }

        enableEdgeToEdge()
        val container = (application as? LiteBoxApplication)?.appContainer ?: run {
            finish()
            return
        }
        appContainer = container

        gatewaysHolder.browserRoleGateway.attachHost(
            activity = this,
            launchRoleIntent = ::launchBrowserRoleIntent,
        )

        if (savedInstanceState == null) {
            if (isExternalScriptViewIntent(intent)) {
                handleExternalScriptViewIntent(intent)
            } else {
                val initialDestination = resolveAdminDestinationFromExtras(intent)
                if (initialDestination != AdminDestination.HOME) {
                    navCommands.trySend(AdminNavCommand.ResetToRootAndNavigate(initialDestination.toAdminRoute()))
                }
            }
            launchOneShotStartupTasks()
        }

        collectViewModelUpdates()

        setContent {
            val dayNightMode by globalSettingsViewModel.dayNightMode.collectAsStateWithLifecycle()
            val homeState by adminHomeViewModel.state.collectAsStateWithLifecycle()
            val createState by createAndLibraryViewModel.createState.collectAsStateWithLifecycle()
            val libraryState by createAndLibraryViewModel.libraryState.collectAsStateWithLifecycle()
            val createLibraryModal by createAndLibraryViewModel.activeModal.collectAsStateWithLifecycle()
            val settingsState by globalSettingsViewModel.state.collectAsStateWithLifecycle()
            val userScriptsState by userScriptsViewModel.scriptsState.collectAsStateWithLifecycle()
            val editorState by userScriptsViewModel.editorState.collectAsStateWithLifecycle()
            val userScriptLibraryState by userScriptsViewModel.libraryState.collectAsStateWithLifecycle()
            val userScriptsModal by userScriptsViewModel.activeModal.collectAsStateWithLifecycle()
            val backupState by backupRestoreViewModel.state.collectAsStateWithLifecycle()

            LiteBoxTheme(dayNightMode = dayNightMode) {
                val surfaceArgb = MaterialTheme.colorScheme.surface.toArgb()
                val backgroundArgb = MaterialTheme.colorScheme.background.toArgb()
                LaunchedEffect(dayNightMode, surfaceArgb, backgroundArgb) {
                    val controller = WindowInsetsControllerCompat(window, window.decorView)
                    controller.isAppearanceLightStatusBars = BrowserActivity.isLightSystemBarInk(surfaceArgb)
                    controller.isAppearanceLightNavigationBars = BrowserActivity.isLightSystemBarInk(backgroundArgb)
                }

                val navController = rememberNavController()
                LaunchedEffect(navController) {
                    for (command in navCommands) {
                        when (command) {
                            is AdminNavCommand.ResetToRootAndNavigate -> {
                                navController.navigate(command.route) {
                                    popUpTo(AdminRoute.Home) { inclusive = false }
                                    launchSingleTop = true
                                }
                            }
                            is AdminNavCommand.PushRoute -> {
                                navController.navigate(command.route) {
                                    launchSingleTop = true
                                }
                            }
                            AdminNavCommand.PopBack -> {
                                navController.popBackStack()
                            }
                        }
                    }
                }

                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    AdminNavHost(
                        navController = navController,
                        homeState = homeState,
                        onHomeEvent = adminHomeViewModel::onEvent,
                        createState = createState,
                        libraryState = libraryState,
                        createLibraryModal = createLibraryModal,
                        onCreateLibraryEvent = createAndLibraryViewModel::onEvent,
                        settingsState = settingsState,
                        onSettingsEvent = globalSettingsViewModel::onEvent,
                        userScriptsState = userScriptsState,
                        editorState = editorState,
                        userScriptLibraryState = userScriptLibraryState,
                        userScriptsModal = userScriptsModal,
                        onUserScriptsEvent = userScriptsViewModel::onEvent,
                        backupState = backupState,
                        onBackupEvent = backupRestoreViewModel::onEvent,
                        onCopyHex = { hex ->
                            globalSettingsViewModel.onEvent(GlobalSettingsEvent.CopyColorHex(hex))
                        },
                        onEnterSandboxes = globalSettingsViewModel::onEnterSandboxesScreen,
                        onEnterContentBlocker = globalSettingsViewModel::onEnterContentBlockerScreen,
                        onEnterUserScriptsLibrary = {
                            userScriptsViewModel.onEvent(UserScriptsEvent.LoadLibrary())
                        },
                        onEnterDebug = globalSettingsViewModel::onEnterDebugScreen,
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!::appContainer.isInitialized) return
        adminHomeViewModel.refreshOnHostStart()
        globalSettingsViewModel.refreshOnHostStart()
        userScriptsViewModel.refreshOnHostStart()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!::appContainer.isInitialized) return
        dismissAllModals()
        externalScriptReadJob?.cancel()
        externalScriptReadJob = null
        if (isExternalScriptViewIntent(intent)) {
            handleExternalScriptViewIntent(intent)
        } else {
            val route = resolveAdminDestinationFromExtras(intent).toAdminRoute()
            navCommands.trySend(AdminNavCommand.ResetToRootAndNavigate(route))
        }
    }

    override fun onDestroy() {
        iconDecodeJob?.cancel()
        iconDecodeJob = null
        externalScriptReadJob?.cancel()
        externalScriptReadJob = null
        navCommands.close()
        if (::appContainer.isInitialized) {
            gatewaysHolder.browserRoleGateway.detachHost(this)
        }
        super.onDestroy()
    }

    private fun launchOneShotStartupTasks() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                appContainer.prefsRepository.incrementTimesLaunched()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Non-fatal launch counter failure must not block Admin UI.
            }
            try {
                appContainer.seedBundledBlockListsIfEmpty()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Best-effort offline blocklist seeding.
            }
            try {
                appContainer.seedBundledUserAgentsIfEmpty()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Best-effort offline User-Agent preset seeding.
            }
        }
    }

    private fun collectViewModelUpdates() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    adminHomeViewModel.effects.collect { effect ->
                        handleHomeEffect(effect)
                    }
                }
                launch {
                    createAndLibraryViewModel.effects.collect { effect ->
                        handleCreateLibraryEffect(effect)
                    }
                }
                launch {
                    globalSettingsViewModel.effects.collect { effect ->
                        handleSettingsEffect(effect)
                    }
                }
                launch {
                    userScriptsViewModel.effects.collect { effect ->
                        handleUserScriptsEffect(effect)
                    }
                }
                launch {
                    backupRestoreViewModel.effects.collect { effect ->
                        handleBackupRestoreEffect(effect)
                    }
                }
            }
        }
    }

    private fun dismissAllModals() {
        adminHomeViewModel.onEvent(AdminHomeEvent.DismissModal)
        createAndLibraryViewModel.onEvent(CreateAndLibraryEvent.DismissModal)
        globalSettingsViewModel.onEvent(GlobalSettingsEvent.DismissModal)
        userScriptsViewModel.dismissModal()
        backupRestoreViewModel.dismissModal()
    }

    private fun handleExternalScriptViewIntent(intent: Intent) {
        val uriString = runCatching { intent.data?.toString() }.getOrNull()?.trim()
        if (uriString.isNullOrEmpty()) {
            showToast(AdminToastKey.USERSCRIPT_READ_FAILED)
            return
        }
        navCommands.trySend(AdminNavCommand.ResetToRootAndNavigate(AdminRoute.UserScriptsSettings))
        externalScriptReadJob?.cancel()
        externalScriptReadJob = lifecycleScope.launch {
            val readResult = gatewaysHolder.userScriptTransferGateway.readExternalScriptUri(uriString)
            readResult.onSuccess { payload ->
                userScriptsViewModel.onEvent(
                    UserScriptsEvent.PresentExternalScriptReview(
                        suggestedFileName = payload.suggestedFileName,
                        rawSource = payload.rawSource,
                    ),
                )
            }.onFailure {
                showToast(AdminToastKey.USERSCRIPT_READ_FAILED)
            }
        }
    }

    private suspend fun handleHomeEffect(effect: AdminHomeEffect) {
        when (effect) {
            is AdminHomeEffect.LaunchLiteApp -> launchLiteApp(effect.request)
            AdminHomeEffect.NotifyOtherViewModelsChanged -> {
                createAndLibraryViewModel.refreshFromPersistence()
                globalSettingsViewModel.refreshFromPersistence()
                userScriptsViewModel.refreshFromPersistence()
            }
            is AdminHomeEffect.ShowToast -> showToast(effect.key, effect.arg)
        }
    }

    private suspend fun handleCreateLibraryEffect(effect: CreateAndLibraryEffect) {
        when (effect) {
            CreateAndLibraryEffect.LaunchLocalIconPicker -> launchIconPicker()
            CreateAndLibraryEffect.NavigateBackToHome -> {
                navCommands.trySend(AdminNavCommand.ResetToRootAndNavigate(AdminRoute.Home))
            }
            is CreateAndLibraryEffect.NavigateToCreateWithPrefill -> {
                navCommands.trySend(AdminNavCommand.PushRoute(effect.route))
            }
            is CreateAndLibraryEffect.LaunchLiteApp -> launchLiteApp(effect.request)
            CreateAndLibraryEffect.NotifyHomeChanged -> {
                adminHomeViewModel.refreshFromPersistence()
                globalSettingsViewModel.refreshFromPersistence()
                userScriptsViewModel.refreshFromPersistence()
            }
            is CreateAndLibraryEffect.ShowToast -> showToast(effect.key, effect.arg)
        }
    }

    private fun handleSettingsEffect(effect: GlobalSettingsEffect) {
        when (effect) {
            GlobalSettingsEffect.RequestNotificationPermission -> requestNotificationPermissionIfNeeded()
            GlobalSettingsEffect.NavigateToDebug -> {
                navCommands.trySend(AdminNavCommand.PushRoute(AdminRoute.Debug))
            }
            is GlobalSettingsEffect.CopyToClipboard -> copyTextToClipboard(effect.text)
            GlobalSettingsEffect.NotifyHomeChanged -> {
                adminHomeViewModel.refreshFromPersistence()
                createAndLibraryViewModel.refreshFromPersistence()
                userScriptsViewModel.refreshFromPersistence()
            }
            is GlobalSettingsEffect.ShowToast -> showToast(effect.key, effect.arg)
        }
    }

    private fun handleUserScriptsEffect(effect: UserScriptsEffect) {
        when (effect) {
            UserScriptsEffect.OpenLocalScriptPicker -> launchUserScriptPicker()
            is UserScriptsEffect.NavigateToEditor -> {
                navCommands.trySend(AdminNavCommand.PushRoute(AdminRoute.TextFileEditor(effect.fileName)))
            }
            UserScriptsEffect.NavigateToLibrary -> {
                navCommands.trySend(AdminNavCommand.PushRoute(AdminRoute.UserScriptLibrary))
            }
            UserScriptsEffect.NavigateBackFromEditor -> {
                navCommands.trySend(AdminNavCommand.PopBack)
            }
            is UserScriptsEffect.ShowToast -> showToast(effect.key, effect.arg)
        }
    }

    private fun handleBackupRestoreEffect(effect: BackupRestoreEffect) {
        when (effect) {
            is BackupRestoreEffect.LaunchCreateSingleBackupDocument -> {
                launchSingleBackupCreator(effect.suggestedFileName)
            }
            BackupRestoreEffect.LaunchSelectBackupDirectory -> {
                launchBackupDirectoryPicker()
            }
            BackupRestoreEffect.LaunchPickRestoreArchives -> {
                launchRestoreArchivesPicker()
            }
            BackupRestoreEffect.NotifyLiteAppsRestored -> {
                adminHomeViewModel.refreshFromPersistence()
                createAndLibraryViewModel.refreshFromPersistence()
                userScriptsViewModel.refreshFromPersistence()
                globalSettingsViewModel.refreshFromPersistence()
            }
            is BackupRestoreEffect.ShowToast -> showToast(effect.key, effect.arg)
        }
    }

    private suspend fun launchLiteApp(request: LiteAppLaunchRequest) {
        try {
            appContainer.createActivityRouter(this@AdminActivity).routeLaunchRequest(request)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            showToast(AdminToastKey.OPERATION_FAILED)
        }
    }

    private fun launchIconPicker() {
        try {
            pickIconImageLauncher.launch(ICON_PICKER_MIME_TYPE)
        } catch (_: Throwable) {
            createAndLibraryViewModel.onEvent(CreateAndLibraryEvent.OnLocalIconPickFailed)
        }
    }

    private fun launchUserScriptPicker() {
        try {
            pickUserScriptFileLauncher.launch(USERSCRIPT_PICKER_MIME_TYPES)
        } catch (_: Throwable) {
            showToast(AdminToastKey.USERSCRIPT_READ_FAILED)
        }
    }

    private fun launchSingleBackupCreator(suggestedFileName: String) {
        try {
            createSingleBackupLauncher.launch(suggestedFileName)
        } catch (_: Throwable) {
            backupRestoreViewModel.onEvent(BackupRestoreEvent.OnSingleBackupUriSelected(null))
            showToast(AdminToastKey.BACKUP_EXPORT_FAILED)
        }
    }

    private fun launchBackupDirectoryPicker() {
        try {
            selectBackupTreeLauncher.launch(null)
        } catch (_: Throwable) {
            backupRestoreViewModel.onEvent(BackupRestoreEvent.OnBackupDirectorySelected(null))
            showToast(AdminToastKey.BACKUP_EXPORT_FAILED)
        }
    }

    private fun launchRestoreArchivesPicker() {
        try {
            pickRestoreArchivesLauncher.launch(RESTORE_PICKER_MIME_TYPES)
        } catch (_: Throwable) {
            showToast(AdminToastKey.BACKUP_RESTORE_FAILED)
        }
    }

    private fun launchBrowserRoleIntent(intent: Intent): Boolean = try {
        requestBrowserRoleLauncher.launch(intent)
        true
    } catch (_: Throwable) {
        false
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            globalSettingsViewModel.onEvent(GlobalSettingsEvent.OnNotificationPermissionResult(true))
            return
        }
        val alreadyGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (alreadyGranted) {
            globalSettingsViewModel.onEvent(GlobalSettingsEvent.OnNotificationPermissionResult(true))
            return
        }
        try {
            requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } catch (_: Throwable) {
            globalSettingsViewModel.onEvent(GlobalSettingsEvent.OnNotificationPermissionResult(false))
        }
    }

    private fun copyTextToClipboard(text: String) {
        val clipboard = getSystemService(ClipboardManager::class.java) ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(CLIPBOARD_TEXT_LABEL, text))
    }

    private fun showToast(key: AdminToastKey, formatArg: String? = null) {
        val cleanArg = formatArg?.trim()?.takeIf { it.isNotEmpty() }
        val resId = toastStringRes(key = key, hasFormatArg = cleanArg != null)
        val arg = cleanArg?.takeIf { supportsFormatArg(key) }
        val message = if (arg != null) getString(resId, arg) else getString(resId)
        Toast.makeText(this@AdminActivity, message, Toast.LENGTH_SHORT).show()
    }

    private sealed interface AdminNavCommand {
        data class ResetToRootAndNavigate(val route: AdminRoute) : AdminNavCommand
        data class PushRoute(val route: AdminRoute) : AdminNavCommand
        data object PopBack : AdminNavCommand
    }

    internal class AdminGatewaysViewModel(
        appContainer: LiteBoxAppContainer,
    ) : ViewModel() {
        val iconPngDecoder: IconPngDecoder = IconPngDecoder(
            context = appContainer.appContext,
            imageLoader = appContainer.imageLoader,
        )
        val sandboxRuntimeGateway: AndroidSandboxRuntimeGateway =
            AndroidSandboxRuntimeGateway(appContainer.appContext)
        val webDataCleanerGateway: AndroidWebDataCleanerGateway =
            AndroidWebDataCleanerGateway(appContainer.appContext)
        val browserRoleGateway: AndroidBrowserRoleGateway =
            AndroidBrowserRoleGateway(appContainer.appContext)
        val shortcutPinGateway: AndroidShortcutPinGateway =
            AndroidShortcutPinGateway(appContainer.appContext, appContainer.appShortcutsHelper)
        val workScheduleGateway: AndroidWorkScheduleGateway = AndroidWorkScheduleGateway(
            context = appContainer.appContext,
            workScheduler = appContainer.workScheduler,
            feedSyncCoordinator = appContainer.feedSyncCoordinator,
        )
        val userScriptTransferGateway: AndroidUserScriptTransferGateway =
            AndroidUserScriptTransferGateway(appContainer.appContext)
        val backupArchiveGateway: AndroidBackupArchiveGateway =
            AndroidBackupArchiveGateway(appContainer.appContext)
    }

    private class AdminGatewaysViewModelFactory(
        private val appContainer: LiteBoxAppContainer,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(AdminGatewaysViewModel::class.java)) {
                "Unsupported ViewModel class: ${modelClass.name}"
            }
            return AdminGatewaysViewModel(appContainer) as T
        }
    }

    private class AdminHomeViewModelFactory(
        private val appContainer: LiteBoxAppContainer,
        private val gateways: AdminGatewaysViewModel,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(AdminHomeViewModel::class.java)) {
                "Unsupported ViewModel class: ${modelClass.name}"
            }
            return AdminHomeViewModel(
                liteAppRepository = appContainer.liteAppRepository,
                prefsRepository = appContainer.prefsRepository,
                sandboxRuntimeGateway = gateways.sandboxRuntimeGateway,
                shortcutPinGateway = gateways.shortcutPinGateway,
                filesDir = appContainer.appContext.filesDir,
            ) as T
        }
    }

    private class CreateAndLibraryViewModelFactory(
        private val appContainer: LiteBoxAppContainer,
        private val gateways: AdminGatewaysViewModel,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(CreateAndLibraryViewModel::class.java)) {
                "Unsupported ViewModel class: ${modelClass.name}"
            }
            val metadataDiscoverer = LiteAppMetadataDiscoverer(
                httpFetcher = appContainer.httpFetcher,
                iconDecodeGateway = gateways.iconPngDecoder,
                monitorUserAgentProvider = appContainer::resolveMonitorUserAgent,
            )
            return CreateAndLibraryViewModel(
                liteAppRepository = appContainer.liteAppRepository,
                prefsRepository = appContainer.prefsRepository,
                httpFetcher = appContainer.httpFetcher,
                metadataDiscoverer = metadataDiscoverer,
                iconDecodeGateway = gateways.iconPngDecoder,
                shortcutPinGateway = gateways.shortcutPinGateway,
                filesDir = appContainer.appContext.filesDir,
                bundledLibraryJsonProvider = {
                    appContainer.appContext.assets
                        .open(ASSET_LITEAPPS_LIBRARY)
                        .bufferedReader(Charsets.UTF_8)
                        .use { it.readText() }
                },
            ) as T
        }
    }

    private class GlobalSettingsViewModelFactory(
        private val appContainer: LiteBoxAppContainer,
        private val gateways: AdminGatewaysViewModel,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(GlobalSettingsViewModel::class.java)) {
                "Unsupported ViewModel class: ${modelClass.name}"
            }
            return GlobalSettingsViewModel(
                liteAppRepository = appContainer.liteAppRepository,
                blockListRepository = appContainer.blockListRepository,
                userAgentPresetRepository = appContainer.userAgentPresetRepository,
                feedRepository = appContainer.feedRepository,
                prefsRepository = appContainer.prefsRepository,
                sslOverrideStore = appContainer.sslOverrideStore,
                httpFetcher = appContainer.httpFetcher,
                sandboxRuntimeGateway = gateways.sandboxRuntimeGateway,
                webDataCleanerGateway = gateways.webDataCleanerGateway,
                browserRoleGateway = gateways.browserRoleGateway,
                workScheduleGateway = gateways.workScheduleGateway,
                parseHostsTextFn = { rawHostsText ->
                    RustCoreBridge.parseHostsText(appContainer.appContext, rawHostsText)
                },
                seedBundledBlockListsIfEmptyFn = appContainer::seedBundledBlockListsIfEmpty,
                ensureContentBlockerHydratedFn = { appContainer.contentBlockerHydrator.ensureHydrated() },
                reloadContentBlockerEngineFn = { appContainer.contentBlockerHydrator.reloadFromDatabase() },
                blockedHostCountFn = {
                    withContext(Dispatchers.IO) {
                        RustCoreBridge.blockedHostCount(appContainer.appContext).toLong()
                    }
                },
                syncContentBlockersFn = {
                    BrowserActivity.syncOutcomeToResult(
                        appContainer.contentBlockerSyncCoordinator.sync(force = true),
                    )
                },
                coreVersionFn = RustCoreBridge::coreVersion,
                effectiveTldPlusOneFn = { host ->
                    runCatching { RustCoreBridge.effectiveTldPlusOne(appContainer.appContext, host) }.getOrNull()
                },
                dbFileSizesProvider = { computeDatabaseFileSizes(appContainer.appContext) },
                iconCountProvider = { countSavedIconFiles(appContainer.appContext.filesDir) },
                appVersionName = BuildConfig.VERSION_NAME,
                appVersionCode = BuildConfig.VERSION_CODE,
            ) as T
        }
    }

    private class UserScriptsViewModelFactory(
        private val appContainer: LiteBoxAppContainer,
        private val gateways: AdminGatewaysViewModel,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(UserScriptsViewModel::class.java)) {
                "Unsupported ViewModel class: ${modelClass.name}"
            }
            return UserScriptsViewModel(
                userScriptDiskStore = appContainer.userScriptDiskStore,
                liteAppRepository = appContainer.liteAppRepository,
                prefsRepository = appContainer.prefsRepository,
                httpFetcher = appContainer.httpFetcher,
                userScriptTransferGateway = gateways.userScriptTransferGateway,
                bundledLibraryJsonProvider = {
                    appContainer.appContext.assets
                        .open(ASSET_USERSCRIPTS_LIBRARY)
                        .bufferedReader(Charsets.UTF_8)
                        .use { it.readText() }
                },
            ) as T
        }
    }

    private class BackupRestoreViewModelFactory(
        private val appContainer: LiteBoxAppContainer,
        private val gateways: AdminGatewaysViewModel,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(BackupRestoreViewModel::class.java)) {
                "Unsupported ViewModel class: ${modelClass.name}"
            }
            return BackupRestoreViewModel(
                liteAppRepository = appContainer.liteAppRepository,
                userScriptDiskStore = appContainer.userScriptDiskStore,
                backupArchiveGateway = gateways.backupArchiveGateway,
                iconDecodeGateway = gateways.iconPngDecoder,
                filesDir = appContainer.appContext.filesDir,
            ) as T
        }
    }

    internal companion object {
        private const val ASSET_LITEAPPS_LIBRARY: String = "liteapps-library.json"
        private const val ASSET_USERSCRIPTS_LIBRARY: String = "userscripts-library.json"
        private const val ICON_PICKER_MIME_TYPE: String = "image/*"
        private const val BACKUP_ARCHIVE_MIME_TYPE: String = "application/octet-stream"
        private val USERSCRIPT_PICKER_MIME_TYPES: Array<String> = arrayOf(
            "application/javascript",
            "text/javascript",
            "text/plain",
            "*/*",
        )
        private val RESTORE_PICKER_MIME_TYPES: Array<String> = arrayOf(
            BACKUP_ARCHIVE_MIME_TYPE,
            "*/*",
        )
        private const val CLIPBOARD_TEXT_LABEL: String = "LiteBox"
        private const val ICONS_DIRECTORY_NAME: String = "icons"
        private val DATABASE_FILE_NAMES = listOf("litebox.db", "prefs.db", "content-blocker.db")

        /** Returns `true` when [isPhoenixProcess] indicates `:phoenix`, aborting Admin startup cleanly. */
        internal fun shouldAbortStartup(isPhoenixProcess: Boolean): Boolean = isPhoenixProcess

        /** Returns `true` only when [intent] is `ACTION_VIEW` carrying a `content://` URI for UserScript intake. */
        internal fun isExternalScriptViewIntent(intent: Intent?): Boolean {
            if (intent == null) return false
            val action = runCatching { intent.action }.getOrNull()
            val dataUri = runCatching { intent.data }.getOrNull()
            return action == Intent.ACTION_VIEW && AndroidUserScriptTransferGateway.isAllowedContentUri(dataUri)
        }

        /** Pure-JVM check matching `ACTION_VIEW` paired with a `content://` URI string. */
        internal fun isExternalScriptViewIntent(
            action: String?,
            dataUriString: String?,
        ): Boolean = action == Intent.ACTION_VIEW &&
            AndroidUserScriptTransferGateway.isAllowedContentUriString(dataUriString)

        /** Returns `true` when [key] formats a single `%1$s` argument when supplied. */
        internal fun supportsFormatArg(key: AdminToastKey): Boolean = when (key) {
            AdminToastKey.LITE_APP_CREATED,
            AdminToastKey.LITE_APP_INSTALLED,
            AdminToastKey.LITE_APP_DELETED,
            AdminToastKey.SHORTCUT_PINNED,
            AdminToastKey.SANDBOX_UPDATED,
            AdminToastKey.SANDBOX_CLEARED,
            AdminToastKey.TAG_CREATED,
            AdminToastKey.TAG_RENAMED,
            AdminToastKey.TAG_DELETED,
            AdminToastKey.BLOCKLIST_ADDED,
            AdminToastKey.BLOCKLIST_DELETED,
            AdminToastKey.FEED_SYNC_COMPLETED,
            AdminToastKey.FEED_SYNC_FAILED,
            AdminToastKey.HEX_COPIED,
            AdminToastKey.USERSCRIPT_CREATED,
            AdminToastKey.USERSCRIPT_SAVED,
            AdminToastKey.USERSCRIPT_IMPORTED,
            AdminToastKey.USERSCRIPT_INSTALLED,
            AdminToastKey.USERSCRIPT_DELETED,
            AdminToastKey.USERSCRIPT_ASSIGNMENTS_SAVED,
            AdminToastKey.BACKUP_EXPORTED,
            AdminToastKey.BACKUP_BATCH_EXPORTED,
            AdminToastKey.BACKUP_RESTORED,
            -> true
            else -> false
        }

        /** Safely extracts [LaunchIntentExtras.EXTRA_DESTINATION] (or fallback ID) from [intent]. */
        internal fun resolveAdminDestinationFromExtras(intent: Intent?): AdminDestination {
            if (intent == null) return AdminDestination.HOME
            val destinationExtra = runCatching {
                intent.getStringExtra(LaunchIntentExtras.EXTRA_DESTINATION)
            }.getOrNull()
            val destinationIdExtra = runCatching {
                intent.getStringExtra(LaunchIntentExtras.EXTRA_DESTINATION_ID)
            }.getOrNull()
            return resolveAdminDestinationFromExtras(destinationExtra, destinationIdExtra)
        }

        /** Maps raw destination wire extras safely to [AdminDestination], defaulting to [AdminDestination.HOME]. */
        internal fun resolveAdminDestinationFromExtras(
            destinationExtra: String?,
            destinationIdFallback: String? = null,
        ): AdminDestination {
            val candidate = destinationExtra?.trim()?.takeIf { it.isNotEmpty() }
                ?: destinationIdFallback?.trim()?.takeIf { it.isNotEmpty() }
            return resolveInitialDestination(candidate)
        }

        /** Maps every [AdminToastKey] exhaustively to its `:app` localized string resource ID. */
        @StringRes
        internal fun toastStringRes(key: AdminToastKey, hasFormatArg: Boolean = false): Int = when (key) {
            AdminToastKey.LITE_APP_CREATED -> if (hasFormatArg) {
                R.string.admin_toast_lite_app_created_named
            } else {
                R.string.admin_toast_lite_app_created
            }
            AdminToastKey.LITE_APP_INSTALLED -> if (hasFormatArg) {
                R.string.admin_toast_lite_app_installed_named
            } else {
                R.string.admin_toast_lite_app_installed
            }
            AdminToastKey.LITE_APP_DELETED -> if (hasFormatArg) {
                R.string.admin_toast_lite_app_deleted_named
            } else {
                R.string.admin_toast_lite_app_deleted
            }
            AdminToastKey.SHORTCUT_PINNED -> if (hasFormatArg) {
                R.string.admin_toast_shortcut_pinned_named
            } else {
                R.string.admin_toast_shortcut_pinned
            }
            AdminToastKey.SHORTCUT_UNSUPPORTED -> R.string.admin_toast_shortcut_unsupported
            AdminToastKey.SHORTCUT_FAILED -> R.string.admin_toast_shortcut_failed
            AdminToastKey.SANDBOX_UPDATED -> if (hasFormatArg) {
                R.string.admin_toast_sandbox_updated_named
            } else {
                R.string.admin_toast_sandbox_updated
            }
            AdminToastKey.TASKS_CLOSED -> R.string.admin_toast_tasks_closed
            AdminToastKey.SANDBOX_CLEARED -> if (hasFormatArg) {
                R.string.admin_toast_sandbox_cleared_named
            } else {
                R.string.admin_toast_sandbox_cleared
            }
            AdminToastKey.TAG_CREATED -> if (hasFormatArg) {
                R.string.admin_toast_tag_created_named
            } else {
                R.string.admin_toast_tag_created
            }
            AdminToastKey.TAG_RENAMED -> if (hasFormatArg) {
                R.string.admin_toast_tag_renamed_named
            } else {
                R.string.admin_toast_tag_renamed
            }
            AdminToastKey.TAG_DELETED -> if (hasFormatArg) {
                R.string.admin_toast_tag_deleted_named
            } else {
                R.string.admin_toast_tag_deleted
            }
            AdminToastKey.PREF_UPDATED -> R.string.admin_toast_pref_updated
            AdminToastKey.CACHE_CLEARED -> R.string.admin_toast_cache_cleared
            AdminToastKey.COOKIES_CLEARED -> R.string.admin_toast_cookies_cleared
            AdminToastKey.SSL_OVERRIDES_CLEARED -> R.string.admin_toast_ssl_overrides_cleared
            AdminToastKey.TOOLTIPS_RESET -> R.string.admin_toast_tooltips_reset
            AdminToastKey.WARNINGS_RESET -> R.string.admin_toast_warnings_reset
            AdminToastKey.AUTOFILL_UNAVAILABLE -> R.string.admin_toast_autofill_unavailable
            AdminToastKey.DEFAULT_BROWSER_UNAVAILABLE -> R.string.admin_toast_default_browser_unavailable
            AdminToastKey.BLOCKLIST_ADDED -> if (hasFormatArg) {
                R.string.admin_toast_blocklist_added_named
            } else {
                R.string.admin_toast_blocklist_added
            }
            AdminToastKey.BLOCKLIST_DELETED -> if (hasFormatArg) {
                R.string.admin_toast_blocklist_deleted_named
            } else {
                R.string.admin_toast_blocklist_deleted
            }
            AdminToastKey.BLOCKLIST_SYNCED -> R.string.admin_toast_blocklist_synced
            AdminToastKey.NOTIFICATIONS_PERMISSION_DENIED -> R.string.admin_toast_notifications_permission_denied
            AdminToastKey.FEED_SYNC_COMPLETED -> if (hasFormatArg) {
                R.string.admin_toast_feed_sync_completed_count
            } else {
                R.string.admin_toast_feed_sync_completed
            }
            AdminToastKey.FEED_SYNC_DISABLED -> R.string.admin_toast_feed_sync_disabled
            AdminToastKey.FEED_SYNC_BUSY -> R.string.admin_toast_feed_sync_busy
            AdminToastKey.FEED_SYNC_FAILED -> if (hasFormatArg) {
                R.string.admin_toast_feed_sync_failed_reason
            } else {
                R.string.admin_toast_feed_sync_failed
            }
            AdminToastKey.DATABASE_COMPACTED -> R.string.admin_toast_database_compacted
            AdminToastKey.HEX_COPIED -> if (hasFormatArg) {
                R.string.admin_toast_hex_copied_value
            } else {
                R.string.admin_toast_hex_copied
            }
            AdminToastKey.CATALOG_UPDATED -> R.string.admin_toast_catalog_updated
            AdminToastKey.CATALOG_RESET -> R.string.admin_toast_catalog_reset
            AdminToastKey.ICON_PICK_FAILED -> R.string.admin_toast_icon_pick_failed
            AdminToastKey.OPERATION_FAILED -> R.string.admin_toast_operation_failed
            AdminToastKey.USERSCRIPT_CREATED -> if (hasFormatArg) {
                R.string.admin_toast_userscript_created_named
            } else {
                R.string.admin_toast_userscript_created
            }
            AdminToastKey.USERSCRIPT_SAVED -> if (hasFormatArg) {
                R.string.admin_toast_userscript_saved_named
            } else {
                R.string.admin_toast_userscript_saved
            }
            AdminToastKey.USERSCRIPT_IMPORTED -> if (hasFormatArg) {
                R.string.admin_toast_userscript_imported_named
            } else {
                R.string.admin_toast_userscript_imported
            }
            AdminToastKey.USERSCRIPT_INSTALLED -> if (hasFormatArg) {
                R.string.admin_toast_userscript_installed_named
            } else {
                R.string.admin_toast_userscript_installed
            }
            AdminToastKey.USERSCRIPT_DELETED -> if (hasFormatArg) {
                R.string.admin_toast_userscript_deleted_named
            } else {
                R.string.admin_toast_userscript_deleted
            }
            AdminToastKey.USERSCRIPT_ASSIGNMENTS_SAVED -> if (hasFormatArg) {
                R.string.admin_toast_userscript_assignments_saved_named
            } else {
                R.string.admin_toast_userscript_assignments_saved
            }
            AdminToastKey.USERSCRIPT_INCOMPATIBLE -> R.string.admin_toast_userscript_incompatible
            AdminToastKey.USERSCRIPT_READ_FAILED -> R.string.admin_toast_userscript_read_failed
            AdminToastKey.BACKUP_EXPORTED -> if (hasFormatArg) {
                R.string.admin_toast_backup_exported_named
            } else {
                R.string.admin_toast_backup_exported
            }
            AdminToastKey.BACKUP_BATCH_EXPORTED -> if (hasFormatArg) {
                R.string.admin_toast_backup_batch_exported_count
            } else {
                R.string.admin_toast_backup_batch_exported
            }
            AdminToastKey.BACKUP_EXPORT_FAILED -> R.string.admin_toast_backup_export_failed
            AdminToastKey.BACKUP_RESTORED -> if (hasFormatArg) {
                R.string.admin_toast_backup_restored_count
            } else {
                R.string.admin_toast_backup_restored
            }
            AdminToastKey.BACKUP_RESTORE_FAILED -> R.string.admin_toast_backup_restore_failed
        }

        internal fun computeDatabaseFileSizes(context: Context): Map<String, Long> {
            val sizes = LinkedHashMap<String, Long>(DATABASE_FILE_NAMES.size)
            for (dbName in DATABASE_FILE_NAMES) {
                val dbFile = runCatching { context.getDatabasePath(dbName) }.getOrNull() ?: continue
                val totalBytes = listOf(
                    dbFile,
                    File("${dbFile.path}-wal"),
                    File("${dbFile.path}-shm"),
                ).sumOf { file ->
                    if (file.isFile && !Files.isSymbolicLink(file.toPath())) {
                        file.length().coerceAtLeast(0L)
                    } else {
                        0L
                    }
                }
                sizes[dbName] = totalBytes
            }
            return sizes
        }

        internal fun countSavedIconFiles(filesDir: File): Int {
            val iconsDir = File(filesDir, ICONS_DIRECTORY_NAME)
            if (!iconsDir.isDirectory || Files.isSymbolicLink(iconsDir.toPath())) return 0
            return iconsDir.listFiles().orEmpty().count { file ->
                !Files.isSymbolicLink(file.toPath()) &&
                    file.isFile &&
                    file.length() > 0L &&
                    file.name.endsWith(".png", ignoreCase = true)
            }
        }
    }
}
