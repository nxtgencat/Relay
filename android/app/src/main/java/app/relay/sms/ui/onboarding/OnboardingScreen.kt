package app.relay.sms.ui.onboarding

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.Switch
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

private data class PermissionRowSpec(val permission: String, val titleRes: Int, val bodyRes: Int)

private val PERMISSION_ROWS = listOf(
    PermissionRowSpec(Manifest.permission.SEND_SMS, R.string.perm_send_sms_title, R.string.perm_send_sms_body),
    PermissionRowSpec(Manifest.permission.RECEIVE_SMS, R.string.perm_receive_sms_title, R.string.perm_receive_sms_body),
    PermissionRowSpec(
        Manifest.permission.READ_PHONE_STATE,
        R.string.perm_read_phone_state_title,
        R.string.perm_read_phone_state_body,
    ),
    PermissionRowSpec(
        Manifest.permission.POST_NOTIFICATIONS,
        R.string.perm_post_notifications_title,
        R.string.perm_post_notifications_body,
    ),
)

@Composable
fun OnboardingScreen(
    viewModel: OnboardingViewModel,
    onContinue: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val localNetworkLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { viewModel.refresh() }
    val localNetworkGranted =
        context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    // Permission/battery answers come back on resume: re-probe then.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }

    val oemSpecs = OemAutostart.intentsFor(state.manufacturer, state.brand)

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.onboarding_title), style = MaterialTheme.typography.headlineSmall)
        Text(stringResource(R.string.onboarding_intro), style = MaterialTheme.typography.bodyMedium)

        Text(
            stringResource(R.string.onboarding_permissions_title),
            style = MaterialTheme.typography.titleMedium,
        )
        for (row in PERMISSION_ROWS) {
            PermissionRow(
                spec = row,
                granted = row.permission in state.granted,
                onResult = { viewModel.refresh() },
            )
        }

        Text(stringResource(R.string.onboarding_lan_title), style = MaterialTheme.typography.titleMedium)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.onboarding_lan_body), style = MaterialTheme.typography.bodyMedium)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.onboarding_lan_toggle),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = state.lanMode,
                        onCheckedChange = { enabled ->
                            viewModel.setLanMode(enabled)
                            if (enabled) {
                                localNetworkLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                            }
                        },
                    )
                }
                if (state.lanMode) {
                    Text(
                        stringResource(
                            if (localNetworkGranted) {
                                R.string.onboarding_lan_granted
                            } else {
                                R.string.onboarding_lan_not_granted
                            },
                        ),
                        color = if (localNetworkGranted) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        Text(stringResource(R.string.onboarding_battery_title), style = MaterialTheme.typography.titleMedium)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.onboarding_battery_body), style = MaterialTheme.typography.bodyMedium)
                Text(
                    stringResource(
                        if (state.batteryUnrestricted) {
                            R.string.onboarding_battery_unrestricted
                        } else {
                            R.string.onboarding_battery_restricted
                        },
                    ),
                    color = if (state.batteryUnrestricted) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedButton(
                    onClick = {
                        startBatteryExemption(context)
                        viewModel.refresh()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.onboarding_battery_button)) }
            }
        }

        Text(stringResource(R.string.onboarding_oem_title), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.onboarding_oem_body), style = MaterialTheme.typography.bodyMedium)
        if (oemSpecs.isEmpty()) {
            OutlinedButton(
                onClick = { startAppInfo(context) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.onboarding_oem_fallback_button)) }
        } else {
            oemSpecs.forEach { spec ->
                OutlinedButton(
                    onClick = { startOemAutostart(context, spec) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.onboarding_oem_button)) }
            }
            OutlinedButton(
                onClick = { startAppInfo(context) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.onboarding_oem_fallback_button)) }
        }

        Button(
            onClick = onContinue,
            enabled = state.canContinue,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.onboarding_continue_button)) }
    }
}

@Composable
private fun PermissionRow(spec: PermissionRowSpec, granted: Boolean, onResult: () -> Unit) {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        onResult()
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(spec.titleRes), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(spec.bodyRes), style = MaterialTheme.typography.bodySmall)
                Text(
                    stringResource(if (granted) R.string.onboarding_granted else R.string.onboarding_not_granted),
                    color = if (granted) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (!granted) {
                Button(onClick = { launcher.launch(spec.permission) }) {
                    Text(stringResource(R.string.onboarding_grant_button))
                }
            }
        }
    }
}
