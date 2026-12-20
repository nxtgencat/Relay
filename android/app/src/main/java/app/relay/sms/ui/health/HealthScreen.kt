package app.relay.sms.ui.health

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.relay.sms.R
import app.relay.sms.ui.onboarding.startBatteryExemption

@Composable
fun HealthScreen(
    viewModel: HealthViewModel,
    onOpenPairing: () -> Unit,
    onOpenOnboarding: () -> Unit,
    onOpenHome: () -> Unit,
    onStartGateway: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val rows by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }

    fun handleFix(id: HealthCheckId) {
        when (id) {
            HealthCheckId.CREDENTIAL -> onOpenPairing()
            HealthCheckId.PERMISSIONS -> onOpenOnboarding()
            HealthCheckId.BATTERY -> {
                startBatteryExemption(context)
                viewModel.refresh()
            }
            HealthCheckId.GATEWAY -> {
                onStartGateway()
                viewModel.refresh()
            }
            HealthCheckId.WEBSOCKET,
            HealthCheckId.HEARTBEAT,
            HealthCheckId.SERVER -> onOpenHome()
        }
    }

    HealthContent(
        rows = rows,
        onFix = { handleFix(it) },
        onRefresh = { viewModel.refresh() },
        modifier = modifier,
    )
}

/** Stateless health list (one row per check: title, verdict chip, detail, Fix when not passing). */
@Composable
fun HealthContent(
    rows: List<HealthRow>,
    onFix: (HealthCheckId) -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.health_title), style = MaterialTheme.typography.headlineSmall)
        Text(stringResource(R.string.health_intro), style = MaterialTheme.typography.bodyMedium)
        OutlinedButton(onClick = onRefresh, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.health_refresh_button))
        }
        for (row in rows) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(titleRes(row.id)),
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f),
                        )
                        AssistChip(
                            onClick = {},
                            label = { Text(stringResource(statusRes(row.status))) },
                        )
                    }
                    Text(stringResource(detailRes(row.id, row.status)), style = MaterialTheme.typography.bodyMedium)
                    if (row.status != HealthStatus.PASS) {
                        Button(onClick = { onFix(row.id) }) {
                            Text(stringResource(R.string.health_fix_button))
                        }
                    }
                }
            }
        }
    }
}

private fun titleRes(id: HealthCheckId): Int = when (id) {
    HealthCheckId.CREDENTIAL -> R.string.hc_credential
    HealthCheckId.WEBSOCKET -> R.string.hc_websocket
    HealthCheckId.GATEWAY -> R.string.hc_gateway
    HealthCheckId.BATTERY -> R.string.hc_battery
    HealthCheckId.PERMISSIONS -> R.string.hc_permissions
    HealthCheckId.HEARTBEAT -> R.string.hc_heartbeat
    HealthCheckId.SERVER -> R.string.hc_server
}

private fun statusRes(status: HealthStatus): Int = when (status) {
    HealthStatus.PASS -> R.string.health_pass
    HealthStatus.WARN -> R.string.health_warn
    HealthStatus.FAIL -> R.string.health_fail
}

private fun detailRes(id: HealthCheckId, status: HealthStatus): Int = when (id) {
    HealthCheckId.CREDENTIAL ->
        if (status == HealthStatus.PASS) R.string.hd_credential_pass else R.string.hd_credential_fail
    HealthCheckId.WEBSOCKET -> when (status) {
        HealthStatus.PASS -> R.string.hd_websocket_pass
        HealthStatus.WARN -> R.string.hd_websocket_warn
        HealthStatus.FAIL -> R.string.hd_websocket_fail
    }
    HealthCheckId.GATEWAY ->
        if (status == HealthStatus.PASS) R.string.hd_gateway_pass else R.string.hd_gateway_warn
    HealthCheckId.BATTERY ->
        if (status == HealthStatus.PASS) R.string.hd_battery_pass else R.string.hd_battery_fail
    HealthCheckId.PERMISSIONS ->
        if (status == HealthStatus.PASS) R.string.hd_permissions_pass else R.string.hd_permissions_fail
    HealthCheckId.HEARTBEAT -> when (status) {
        HealthStatus.PASS -> R.string.hd_heartbeat_pass
        HealthStatus.WARN -> R.string.hd_heartbeat_warn
        HealthStatus.FAIL -> R.string.hd_heartbeat_fail
    }
    HealthCheckId.SERVER -> when (status) {
        HealthStatus.PASS -> R.string.hd_server_pass
        HealthStatus.WARN -> R.string.hd_server_warn
        HealthStatus.FAIL -> R.string.hd_server_fail
    }
}
