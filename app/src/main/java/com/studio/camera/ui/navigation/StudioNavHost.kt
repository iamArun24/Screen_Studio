package com.studio.camera.ui.navigation

import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.studio.camera.AppContainer
import com.studio.camera.storage.AppSettings
import com.studio.camera.ui.camera.CapabilityReportScreen
import com.studio.camera.ui.connection.ConnectionScreen
import com.studio.camera.ui.connection.ConnectionViewModel
import com.studio.camera.ui.connection.QrScannerScreen
import com.studio.camera.ui.dashboard.DashboardScreen
import com.studio.camera.ui.dashboard.DashboardViewModel
import com.studio.camera.ui.onboarding.OnboardingScreen
import com.studio.camera.ui.onboarding.OnboardingViewModel
import com.studio.camera.ui.recordings.RecordingsScreen
import com.studio.camera.ui.recordings.RecordingsViewModel
import com.studio.camera.ui.settings.SettingsScreen
import com.studio.camera.ui.settings.SettingsViewModel
import com.studio.camera.util.PermissionHelper

@Composable
fun StudioNavHost(container: AppContainer) {
    val navController = rememberNavController()
    val prefs by container.settingsRepository.settingsFlow.collectAsState(initial = AppSettings())

    val dashboardVm: DashboardViewModel = viewModel(factory = DashboardViewModel.Factory(container))
    val connectionVm: ConnectionViewModel = viewModel(factory = ConnectionViewModel.Factory(container))
    val recordingsVm: RecordingsViewModel = viewModel(factory = RecordingsViewModel.Factory(container))
    val settingsVm: SettingsViewModel = viewModel(factory = SettingsViewModel.Factory(container))
    val onboardingVm: OnboardingViewModel = viewModel(factory = OnboardingViewModel.Factory(container))

    val startDest = if (!prefs.onboardingCompleted && !PermissionHelper.hasCameraPermission(container.appContext)) {
        Routes.ONBOARDING
    } else {
        TopTab.DASHBOARD.route
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    val showBottomBar = TopTab.entries.any { it.route == currentRoute }

    Scaffold(
        bottomBar = {
            if (showBottomBar) {
                NavigationBar {
                    TopTab.entries.forEach { tab ->
                        NavigationBarItem(
                            selected = currentRoute == tab.route,
                            onClick = {
                                navController.navigate(tab.route) {
                                    popUpTo(navController.graph.findStartDestination().id) {
                                        saveState = true
                                    }
                                    launchSingleTop = true
                                    restoreState = true
                                }
                            },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label) }
                        )
                    }
                }
            }
        }
    ) { padding ->
        Box(modifier = Modifier.padding(padding)) {
            NavHost(
                navController = navController,
                startDestination = startDest,
                enterTransition = { fadeIn(tween(160)) + slideInVertically(tween(190)) { it / 40 } },
                exitTransition = { fadeOut(tween(110)) },
                popEnterTransition = { fadeIn(tween(150)) },
                popExitTransition = { fadeOut(tween(100)) }
            ) {
                composable(Routes.ONBOARDING) {
                    OnboardingScreen(
                        viewModel = onboardingVm,
                        onContinue = {
                            navController.navigate(TopTab.DASHBOARD.route) {
                                popUpTo(Routes.ONBOARDING) { inclusive = true }
                            }
                        }
                    )
                }

                composable(TopTab.DASHBOARD.route) {
                    DashboardScreen(
                        viewModel = dashboardVm,
                        onOpenCapabilities = { navController.navigate(Routes.CAPABILITIES) },
                        onOpenConnection = { navController.navigate(TopTab.CONNECTION.route) }
                    )
                }

                composable(TopTab.CONNECTION.route) {
                    ConnectionScreen(
                        viewModel = connectionVm,
                        onOpenQrScanner = { navController.navigate(Routes.QR_SCANNER) }
                    )
                }

                composable(TopTab.RECORDINGS.route) {
                    RecordingsScreen(viewModel = recordingsVm)
                }

                composable(TopTab.SETTINGS.route) {
                    SettingsScreen(
                        viewModel = settingsVm,
                        onOpenCapabilities = { navController.navigate(Routes.CAPABILITIES) },
                        onOpenOnboarding = { navController.navigate(Routes.ONBOARDING) }
                    )
                }

                composable(Routes.CAPABILITIES) {
                    val caps by container.cameraController.capabilities.collectAsState()
                    CapabilityReportScreen(
                        capabilities = caps,
                        onRescan = { dashboardVm.rescanCapabilities() },
                        onBack = { navController.popBackStack() }
                    )
                }

                composable(Routes.QR_SCANNER) {
                    QrScannerScreen(
                        onPrepareCameraFree = { container.cameraController.unbind() },
                        onCameraReleased = { container.streamController.requestRebind() },
                        onQrCodeDetected = { raw ->
                            if (connectionVm.handleQrScanned(raw)) {
                                navController.popBackStack()
                            }
                        },
                        onBack = { navController.popBackStack() }
                    )
                }
            }
        }
    }
}
