package app.relay.sms.ui.health

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.relay.sms.R
import app.relay.sms.ui.components.BackHeader
import app.relay.sms.ui.components.PillKind
import app.relay.sms.ui.components.RelayCard
import app.relay.sms.ui.components.RelayCardDivider
import app.relay.sms.ui.components.SoftButton
import app.relay.sms.ui.components.StatusPill
import app.relay.sms.ui.onboarding.startBatteryExemption

@Composable
fun HealthScreen(
    viewModel: HealthViewModel,
    onOpenPairing: () -> Unit,
    onOpenOnboarding: () -> Unit,
    onOpenHome: () -> Unit,
    onStartGateway: () -> Unit,
    onBack: () -> Unit = {},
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
        onBack = onBack,
        modifier = modifier,
    )
}

/** Stateless health list: one divided card, verdict pill + explanation + fix per row. */
@Composable
fun HealthContent(
    rows: List<HealthRow>,
    onFix: (HealthCheckId) -> Unit,
    onRefresh: () -> Unit,
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 17.dp)
            .padding(top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BackHeader(title = stringResource(R.string.health_title), onBack = onBack)
        Text(
            stringResource(R.string.health_intro),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        RelayCard {
            rows.forEachIndexed { index, row ->
                if (index > 0) RelayCardDivider()
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(titleRes(row.id)),
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f),
                        )
                        StatusPill(
                            text = stringResource(statusRes(row.status)),
                            kind = when (row.status) {
                                HealthStatus.PASS -> PillKind.GOOD
                                HealthStatus.WARN -> PillKind.WARN
                                HealthStatus.FAIL -> PillKind.BAD
                            },
                        )
                    }
                    Text(
                        detailText(row),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    fixLabelRes(row)?.let { labelRes ->
                        SoftButton(onClick = { onFix(row.id) }) {
                            Text(stringResource(labelRes))
                        }
                    }
                }
            }
        }
    }
}

/** Fix actions exist only where a fix exists (prototype): credential/gateway/battery/permissions. */
private fun fixLabelRes(row: HealthRow): Int? {
    if (row.status == HealthStatus.PASS) return null
    return when (row.id) {
        HealthCheckId.CREDENTIAL -> R.string.health_fix_pair
        HealthCheckId.GATEWAY -> R.string.health_fix_start
        HealthCheckId.BATTERY -> R.string.health_fix_battery
        HealthCheckId.PERMISSIONS -> R.string.health_fix_permissions
        else -> null
    }
}

@Composable
private fun detailText(row: HealthRow): String {
    val res = row.detailRes
        ?: fallbackDetailRes(row.id, row.status)
    val arg = row.detailArg
    return if (arg != null) {
        // Permissions-missing and heartbeat-age formats take a %1$s argument;
        // fallback rows carry no argument, so format defensively by presence.
        if (row.detailRes != null) stringResource(res, arg) else stringResource(res)
    } else {
        stringResource(res)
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

/** Fallback explanations for rows built without detail resources (tests/previews). */
private fun fallbackDetailRes(id: HealthCheckId, status: HealthStatus): Int = when (id) {
    HealthCheckId.CREDENTIAL ->
        if (status == HealthStatus.PASS) R.string.hd_credential_pass else R.string.hd_credential_fail
    HealthCheckId.WEBSOCKET -> when (status) {
        HealthStatus.PASS -> R.string.hd_websocket_pass
        HealthStatus.WARN -> R.string.hd_ws_disconnected
        HealthStatus.FAIL -> R.string.hd_websocket_fail
    }
    HealthCheckId.GATEWAY ->
        if (status == HealthStatus.PASS) R.string.hd_gateway_pass else R.string.hd_gateway_warn
    HealthCheckId.BATTERY ->
        if (status == HealthStatus.PASS) R.string.hd_battery_pass else R.string.hd_battery_fail
    HealthCheckId.PERMISSIONS ->
        if (status == HealthStatus.PASS) R.string.hd_permissions_pass else R.string.hd_permissions_pass
    HealthCheckId.HEARTBEAT -> R.string.hd_heartbeat_none
    HealthCheckId.SERVER -> when (status) {
        HealthStatus.PASS -> R.string.hd_server_pass
        HealthStatus.WARN -> R.string.hd_server_warn
        HealthStatus.FAIL -> R.string.hd_server_fail
    }
}
