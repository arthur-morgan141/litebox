package com.litebox.feature.admin.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import com.litebox.core.ui.theme.MaterialYouColorsScreen
import com.litebox.feature.admin.AdminRoute
import com.litebox.feature.admin.backup.BackupRestoreEvent
import com.litebox.feature.admin.backup.BackupRestoreUiState
import com.litebox.feature.admin.create.CreateAndLibraryEvent
import com.litebox.feature.admin.create.CreateAndLibraryModal
import com.litebox.feature.admin.create.CreateLiteAppUiState
import com.litebox.feature.admin.create.LibraryUiState
import com.litebox.feature.admin.home.AdminHomeEvent
import com.litebox.feature.admin.home.AdminHomeUiState
import com.litebox.feature.admin.settings.GlobalSettingsEvent
import com.litebox.feature.admin.settings.GlobalSettingsUiState
import com.litebox.feature.admin.userscripts.TextFileEditorUiState
import com.litebox.feature.admin.userscripts.UserScriptLibraryUiState
import com.litebox.feature.admin.userscripts.UserScriptsEvent
import com.litebox.feature.admin.userscripts.UserScriptsModal
import com.litebox.feature.admin.userscripts.UserScriptsUiState

/**
 * Type-safe Compose `NavHost` hosting all 15 `:feature:admin` destinations plus in-window [AdminModalHost].
 */
@Composable
fun AdminNavHost(
    navController: NavHostController,
    homeState: AdminHomeUiState,
    onHomeEvent: (AdminHomeEvent) -> Unit,
    createState: CreateLiteAppUiState,
    libraryState: LibraryUiState,
    createLibraryModal: CreateAndLibraryModal?,
    onCreateLibraryEvent: (CreateAndLibraryEvent) -> Unit,
    settingsState: GlobalSettingsUiState,
    onSettingsEvent: (GlobalSettingsEvent) -> Unit,
    userScriptsState: UserScriptsUiState,
    editorState: TextFileEditorUiState,
    userScriptLibraryState: UserScriptLibraryUiState,
    userScriptsModal: UserScriptsModal?,
    onUserScriptsEvent: (UserScriptsEvent) -> Unit,
    backupState: BackupRestoreUiState,
    onBackupEvent: (BackupRestoreEvent) -> Unit,
    onCopyHex: (String) -> Unit,
    onEnterSandboxes: () -> Unit,
    onEnterContentBlocker: () -> Unit,
    onEnterUserScriptsLibrary: () -> Unit,
    onEnterDebug: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val navigateSingleTop: (AdminRoute) -> Unit = { route ->
        navController.navigate(route) {
            launchSingleTop = true
        }
    }
    val navigateBack: () -> Unit = {
        navController.popBackStack()
    }

    Box(modifier = modifier.fillMaxSize()) {
        NavHost(
            navController = navController,
            startDestination = AdminRoute.Home,
            modifier = Modifier.fillMaxSize(),
        ) {
            composable<AdminRoute.Home> {
                HomeScreen(
                    state = homeState,
                    onEvent = onHomeEvent,
                    onOpenLibrary = { navigateSingleTop(AdminRoute.LiteAppsLibrary) },
                    onOpenSettings = { navigateSingleTop(AdminRoute.MainSettings) },
                    onCreateLiteApp = { navigateSingleTop(AdminRoute.CreateLiteApp()) },
                    onOpenSandboxes = { navigateSingleTop(AdminRoute.SandboxSettings) },
                )
            }

            composable<AdminRoute.CreateLiteApp> { entry ->
                val route = entry.toRoute<AdminRoute.CreateLiteApp>()
                val initGuard: EntryInitGuardViewModel = viewModel(viewModelStoreOwner = entry)
                LaunchedEffect(entry.id) {
                    if (!initGuard.initialized) {
                        initGuard.initialized = true
                        onCreateLibraryEvent(
                            CreateAndLibraryEvent.PrepareCreateForm(
                                prefillName = route.prefillName,
                                prefillUrl = route.prefillUrl,
                                prefillThemeColorHex = route.prefillThemeColorHex,
                                prefillSearchUrl = route.prefillSearchUrl,
                                prefillFeedUrl = route.prefillFeedUrl,
                            ),
                        )
                    }
                }
                CreateLiteAppScreen(
                    state = createState,
                    onBack = navigateBack,
                    onEvent = onCreateLibraryEvent,
                )
            }

            composable<AdminRoute.LiteAppsLibrary> { entry ->
                val initGuard: EntryInitGuardViewModel = viewModel(viewModelStoreOwner = entry)
                LaunchedEffect(entry.id) {
                    if (!initGuard.initialized) {
                        initGuard.initialized = true
                        onCreateLibraryEvent(CreateAndLibraryEvent.LoadLibrary())
                    }
                }
                LiteAppsLibraryScreen(
                    state = libraryState,
                    onBack = navigateBack,
                    onEvent = onCreateLibraryEvent,
                )
            }

            composable<AdminRoute.MainSettings> {
                MainSettingsScreen(
                    state = settingsState,
                    onBack = navigateBack,
                    onNavigate = navigateSingleTop,
                    onEvent = onSettingsEvent,
                )
            }

            composable<AdminRoute.LiteAppsSettings> {
                LiteAppsSettingsScreen(
                    state = settingsState,
                    backupState = backupState,
                    onBack = navigateBack,
                    onEvent = onSettingsEvent,
                    onBackupEvent = onBackupEvent,
                )
            }

            composable<AdminRoute.SandboxSettings> { entry ->
                LaunchedEffect(entry.id) {
                    onEnterSandboxes()
                }
                SandboxSettingsScreen(
                    state = settingsState,
                    onBack = navigateBack,
                    onEvent = onSettingsEvent,
                )
            }

            composable<AdminRoute.PrivacySettings> {
                PrivacySettingsScreen(
                    state = settingsState,
                    onBack = navigateBack,
                    onEvent = onSettingsEvent,
                )
            }

            composable<AdminRoute.ContentBlockerSettings> { entry ->
                LaunchedEffect(entry.id) {
                    onEnterContentBlocker()
                }
                ContentBlockerSettingsScreen(
                    state = settingsState,
                    onBack = navigateBack,
                    onEvent = onSettingsEvent,
                )
            }

            composable<AdminRoute.TagsSettings> {
                TagsSettingsScreen(
                    state = homeState,
                    onBack = navigateBack,
                    onEvent = onHomeEvent,
                )
            }

            composable<AdminRoute.UserScriptsSettings> {
                UserScriptsSettingsScreen(
                    state = userScriptsState,
                    onBack = navigateBack,
                    onOpenEditor = { fileName ->
                        navigateSingleTop(AdminRoute.TextFileEditor(fileName))
                    },
                    onOpenLibrary = { navigateSingleTop(AdminRoute.UserScriptLibrary) },
                    onEvent = onUserScriptsEvent,
                )
            }

            composable<AdminRoute.TextFileEditor> { entry ->
                val route = entry.toRoute<AdminRoute.TextFileEditor>()
                val initGuard: EntryInitGuardViewModel = viewModel(
                    key = route.fileName,
                    viewModelStoreOwner = entry,
                )
                LaunchedEffect(entry.id, route.fileName) {
                    if (!initGuard.initialized || initGuard.loadedKey != route.fileName) {
                        initGuard.initialized = true
                        initGuard.loadedKey = route.fileName
                        onUserScriptsEvent(UserScriptsEvent.LoadEditor(route.fileName))
                    }
                }
                TextFileEditorScreen(
                    state = editorState,
                    onEvent = onUserScriptsEvent,
                )
            }

            composable<AdminRoute.UserScriptLibrary> { entry ->
                val initGuard: EntryInitGuardViewModel = viewModel(viewModelStoreOwner = entry)
                LaunchedEffect(entry.id) {
                    if (!initGuard.initialized) {
                        initGuard.initialized = true
                        onEnterUserScriptsLibrary()
                    }
                }
                UserScriptLibraryScreen(
                    state = userScriptLibraryState,
                    onBack = navigateBack,
                    onEvent = onUserScriptsEvent,
                )
            }

            composable<AdminRoute.AboutSettings> {
                AboutSettingsScreen(
                    state = settingsState,
                    onBack = navigateBack,
                    onEvent = onSettingsEvent,
                )
            }

            composable<AdminRoute.Debug> { entry ->
                LaunchedEffect(entry.id) {
                    onEnterDebug()
                }
                DebugScreen(
                    state = settingsState,
                    onBack = navigateBack,
                    onOpenMaterialYouColors = { navigateSingleTop(AdminRoute.MaterialYouColors) },
                    onEvent = onSettingsEvent,
                )
            }

            composable<AdminRoute.MaterialYouColors> {
                MaterialYouColorsScreen(
                    onBack = navigateBack,
                    onCopyHex = onCopyHex,
                )
            }
        }

        AdminModalHost(
            homeModal = homeState.activeModal,
            homeState = homeState,
            onHomeEvent = onHomeEvent,
            onExportLiteApp = { key, name ->
                onBackupEvent(BackupRestoreEvent.OpenSingleExport(key, name))
            },
            createLibraryModal = createLibraryModal,
            createState = createState,
            onCreateLibraryEvent = onCreateLibraryEvent,
            settingsModal = settingsState.activeModal,
            onSettingsEvent = onSettingsEvent,
            userScriptsModal = userScriptsModal,
            onUserScriptsEvent = onUserScriptsEvent,
            backupModal = backupState.activeModal,
            onBackupEvent = onBackupEvent,
            userScriptsState = userScriptsState,
            userScriptLibraryState = userScriptLibraryState,
        )
    }
}

/**
 * Per-[NavBackStackEntry] initialization guard so one-shot route setup runs once per back-stack visit
 * and after process death, while surviving Activity configuration changes (rotation, resize, font scale).
 */
internal class EntryInitGuardViewModel : ViewModel() {
    var initialized: Boolean = false
    var loadedKey: String? = null
}
