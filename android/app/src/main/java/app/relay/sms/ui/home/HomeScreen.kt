package app.relay.sms.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.relay.sms.R
import app.relay.sms.connection.net.WsState

@Composable
fun HomeScreen(
    viewModel: HomeViewModel,
    onOpenOnboarding: () -> Unit,
    onOpenPairing: () -> Unit,
    onOpenHealth: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenLog: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }

    HomeContent(
        state = state,
        onStartGateway = { viewModel.startGateway() },
        onStopGateway = { viewModel.stopGateway() },
        onSyncNow = { viewModel.syncNow() },
        onOpenOnboarding = onOpenOnboarding,
        onOpenPairing = onOpenPairing,
        onOpenHealth = onOpenHealth,
        onOpenSettings = onOpenSettings,
        onOpenLog = onOpenLog,
        modifier = modifier,
    )
}

/** Stateless home status card + actions + links. */
@Composable
fun HomeContent(
    state: HomeUiState,
    onStartGateway: () -> Unit,
    onStopGateway: () -> Unit,
    onSyncNow: () -> Unit,
    onOpenOnboarding: () -> Unit,
    onOpenPairing: () -> Unit,
    onOpenHealth: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenLog: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.home_title), style = MaterialTheme.typography.headlineSmall)

        if (state.revoked) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.home_revoked_banner),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Button(onClick = onOpenPairing) { Text(stringResource(R.string.home_revoked_action)) }
                }
            }
        } else if (state.onboardingIncomplete) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.home_onboarding_banner),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedButton(onClick = onOpenOnboarding) {
                        Text(stringResource(R.string.home_onboarding_action))
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.home_device_label) + ": " +
                        (state.deviceIdShort ?: stringResource(R.string.home_not_paired)),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    text = stringResource(R.string.home_ws_label) + ": " + stringResource(wsStateRes(state.wsState)),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    stringResource(
                        if (state.gatewayRunning) R.string.home_gateway_running else R.string.home_gateway_stopped,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    stringResource(
                        when (state.lastSyncOk) {
                            true -> R.string.home_last_sync_ok
                            false -> R.string.home_last_sync_failed
                            null -> R.string.home_last_sync_never
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onStartGateway, enabled = !state.gatewayRunning) {
                        Text(stringResource(R.string.home_start_gateway_button))
                    }
                    OutlinedButton(onClick = onStopGateway, enabled = state.gatewayRunning) {
                        Text(stringResource(R.string.home_stop_gateway_button))
                    }
                }
                Button(onClick = onSyncNow, enabled = !state.syncing) {
                    Text(
                        stringResource(
                            if (state.syncing) R.string.home_syncing else R.string.home_sync_now_button,
                        ),
                    )
                }
            }
        }

        OutlinedButton(onClick = onOpenHealth, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.home_link_health))
        }
        OutlinedButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.home_link_settings))
        }
        OutlinedButton(onClick = onOpenLog, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.home_link_log))
        }
    }
}

private fun wsStateRes(ws: WsState): Int = when (ws) {
    WsState.Connected -> R.string.home_ws_connected
    WsState.Connecting -> R.string.home_ws_connecting
    WsState.Disconnected -> R.string.home_ws_disconnected
    WsState.Revoked -> R.string.home_ws_revoked
}
