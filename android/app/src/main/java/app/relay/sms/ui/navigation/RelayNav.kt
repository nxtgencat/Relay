package app.relay.sms.ui.navigation

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import app.relay.sms.AppContainer
import app.relay.sms.R
import app.relay.sms.connection.work.WorkScheduler
import app.relay.sms.ui.AndroidOnboardingProbe
import app.relay.sms.ui.androidDeviceInfo
import app.relay.sms.ui.grantedRequiredPermissions
import app.relay.sms.ui.components.RelayBrandHeader
import app.relay.sms.ui.health.HealthScreen
import app.relay.sms.ui.health.HealthViewModel
import app.relay.sms.ui.home.HomeScreen
import app.relay.sms.ui.home.HomeViewModel
import app.relay.sms.ui.isBatteryUnrestricted
import app.relay.sms.ui.log.LogScreen
import app.relay.sms.ui.log.LogViewModel
import app.relay.sms.ui.onboarding.OnboardingScreen
import app.relay.sms.ui.onboarding.OnboardingViewModel
import app.relay.sms.ui.pairing.PairingScreen
import app.relay.sms.ui.pairing.PairingViewModel
import app.relay.sms.ui.settings.SettingsScreen
import app.relay.sms.ui.settings.SettingsViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

object RelayRoutes {
    const val PAIRING = "pairing"
    const val ONBOARDING = "onboarding"
    const val HOME = "home"
    const val HEALTH = "health"
    const val SETTINGS = "settings"
    const val LOG = "log"
}

/** Capturing factory (the container is process-singleton, captured from composition). */
private fun <T : ViewModel> relayFactory(create: () -> T): ViewModelProvider.Factory =
    object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
            create() as T
    }

private fun NavHostController.resetTo(route: String) {
    navigate(route) {
        popUpTo(graph.findStartDestination().id) { inclusive = true }
        launchSingleTop = true
    }
}

/**
 * Single-activity navigation graph: pairing (start when unpaired) ->
 * onboarding -> home; health/settings/log are routes from home. Entry is
 * decided once from the stored credential: present -> home (incomplete
 * onboarding surfaces as a home banner), absent -> pairing.
 */
@Composable
fun RelayNav(container: AppContainer, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val appContext: Context = context.applicationContext
    val navController = rememberNavController()

    val startRoute by produceState<String?>(initialValue = null) {
        val hasCredential = !container.prefsStore.credentialEnc.first().isNullOrBlank()
        value = if (hasCredential) RelayRoutes.HOME else RelayRoutes.PAIRING
    }

    // MainActivity calls enableEdgeToEdge() (enforced at targetSdk 35+), and
    // no screen uses a Scaffold/contentPadding, so apply window insets once
    // here at the nav root: every destination (pairing/onboarding/home/
    // health/settings/log) then clears the status/navigation bars and
    // display cutouts, with no per-screen double-padding.
    val rootModifier = modifier
        .fillMaxSize()
        .windowInsetsPadding(WindowInsets.safeDrawing)

    if (startRoute == null) {
        Box(modifier = rootModifier, contentAlignment = Alignment.Center) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(22.dp),
            ) {
                RelayBrandHeader()
                CircularProgressIndicator(
                    modifier = Modifier.size(29.dp),
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    stringResource(R.string.loading_relay),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    NavHost(
        navController = navController,
        startDestination = startRoute!!,
        modifier = rootModifier,
    ) {
        composable(RelayRoutes.PAIRING) {
            val pairingVm: PairingViewModel = viewModel(factory = relayFactory {
                PairingViewModel(
                    apiFactory = { baseUrl -> container.pairingApi(baseUrl) },
                    prefsStore = container.prefsStore,
                    sealer = { plain -> container.secretStore.seal(plain) },
                    setLanMode = { enabled -> container.setLanModeEnabled(enabled) },
                    deviceInfoProvider = { androidDeviceInfo(appContext) },
                    postPairing = {
                        WorkScheduler.enqueuePeriodicPull(appContext)
                        try {
                            container.startGateway()
                        } catch (e: Exception) {
                            // Foreground start from UI should be allowed; if
                            // the platform refuses, periodic pull heals.
                        }
                    },
                )
            })
            PairingScreen(
                viewModel = pairingVm,
                onPaired = {
                    navController.navigate(RelayRoutes.ONBOARDING) {
                        popUpTo(RelayRoutes.PAIRING) { inclusive = true }
                        launchSingleTop = true
                    }
                },
            )
        }

        composable(RelayRoutes.ONBOARDING) {
            val onboardingVm: OnboardingViewModel = viewModel(factory = relayFactory {
                OnboardingViewModel(
                    AndroidOnboardingProbe(appContext),
                    lanMode = container.prefsStore.lanMode,
                    setLanModeEnabled = { enabled ->
                        container.appScope.launch { container.setLanModeEnabled(enabled) }
                    },
                )
            })
            OnboardingScreen(
                viewModel = onboardingVm,
                onContinue = { navController.resetTo(RelayRoutes.HOME) },
            )
        }

        composable(RelayRoutes.HOME) {
            val probe = AndroidOnboardingProbe(appContext)
            val homeVm: HomeViewModel = viewModel(factory = relayFactory {
                HomeViewModel(
                    deviceId = container.prefsStore.deviceId,
                    wsState = container.wsClient.state,
                    revokedState = container.revokedState,
                    lastSyncOk = container.lastSyncOkFlow(),
                    gatewayStarter = container,
                    syncRunner = container.syncRunner,
                    gatewayRunning = container.gatewayRunning,
                    onCredentialRevoked = { container.onCredentialRevoked() },
                    onboardingComplete = {
                        probe.grantedPermissions() ==
                            app.relay.sms.ui.onboarding.OnboardingPermissions.REQUIRED.toSet() &&
                            probe.isIgnoringBatteryOptimizations()
                    },
                )
            })
            HomeScreen(
                viewModel = homeVm,
                onOpenOnboarding = { navController.navigate(RelayRoutes.ONBOARDING) },
                onOpenPairing = { navController.resetTo(RelayRoutes.PAIRING) },
                onOpenHealth = { navController.navigate(RelayRoutes.HEALTH) },
                onOpenSettings = { navController.navigate(RelayRoutes.SETTINGS) },
                onOpenLog = { navController.navigate(RelayRoutes.LOG) },
            )
        }

        composable(RelayRoutes.HEALTH) {
            val healthVm: HealthViewModel = viewModel(factory = relayFactory {
                HealthViewModel(
                    credentialPresent = container.prefsStore.credentialEnc.map { !it.isNullOrBlank() },
                    wsState = container.wsClient.state,
                    lastHeartbeatAt = container.prefsStore.lastHeartbeatAt,
                    lastSyncOk = container.lastSyncOkFlow(),
                    gatewayRunning = container.gatewayRunning,
                    batteryUnrestricted = { isBatteryUnrestricted(appContext) },
                    grantedPermissions = { grantedRequiredPermissions(appContext) },
                )
            })
            HealthScreen(
                viewModel = healthVm,
                onOpenPairing = { navController.resetTo(RelayRoutes.PAIRING) },
                onOpenOnboarding = { navController.navigate(RelayRoutes.ONBOARDING) },
                onOpenHome = { navController.navigate(RelayRoutes.HOME) { launchSingleTop = true } },
                onStartGateway = {
                    try {
                        container.startGateway()
                    } catch (e: Exception) {
                        // Refused background start: periodic pull heals.
                    }
                },
                onBack = { navController.popBackStack() },
            )
        }

        composable(RelayRoutes.SETTINGS) {
            val settingsVm: SettingsViewModel = viewModel(factory = relayFactory {
                SettingsViewModel(
                    prefsStore = container.prefsStore,
                    updateChecker = container.updateChecker,
                    onDisconnect = {
                        WorkScheduler.cancelAll(appContext)
                        container.stopGateway()
                    },
                )
            })
            SettingsScreen(
                viewModel = settingsVm,
                onDisconnected = { navController.resetTo(RelayRoutes.PAIRING) },
                onBack = { navController.popBackStack() },
            )
        }

        composable(RelayRoutes.LOG) {
            val logVm: LogViewModel = viewModel(factory = relayFactory {
                LogViewModel(
                    outbox = container.outboxRepository.observe(),
                    inbound = container.inboundQueueRepository.observe(),
                    uplink = container.uplinkQueueRepository.observe(),
                )
            })
            LogScreen(viewModel = logVm, onBack = { navController.popBackStack() })
        }
    }
}
