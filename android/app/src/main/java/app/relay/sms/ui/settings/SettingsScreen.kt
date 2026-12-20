package app.relay.sms.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.relay.sms.R

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onDisconnected: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var urlText by remember(state.serverUrl) { mutableStateOf(state.serverUrl) }
    var confirmDisconnect by remember { mutableStateOf(false) }
    var confirmLanMode by remember { mutableStateOf(false) }

    LaunchedEffect(state.disconnected) {
        if (state.disconnected) onDisconnected()
    }

    if (confirmDisconnect) {
        AlertDialog(
            onDismissRequest = { confirmDisconnect = false },
            title = { Text(stringResource(R.string.settings_disconnect_confirm_title)) },
            text = { Text(stringResource(R.string.settings_disconnect_confirm_message)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDisconnect = false
                    viewModel.disconnect()
                }) { Text(stringResource(R.string.settings_disconnect_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDisconnect = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    if (confirmLanMode) {
        AlertDialog(
            onDismissRequest = { confirmLanMode = false },
            title = { Text(stringResource(R.string.settings_lan_confirm_title)) },
            text = { Text(stringResource(R.string.settings_lan_confirm_message)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmLanMode = false
                    viewModel.setLanMode(true)
                }) { Text(stringResource(R.string.settings_lan_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmLanMode = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.settings_title), style = MaterialTheme.typography.headlineSmall)

        OutlinedTextField(
            value = if (state.paired) state.serverUrl else urlText,
            onValueChange = { urlText = it },
            label = { Text(stringResource(R.string.settings_server_url_label)) },
            enabled = !state.paired,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (state.paired) {
            Text(
                stringResource(R.string.settings_server_url_paired_hint),
                style = MaterialTheme.typography.bodySmall,
            )
            Button(onClick = { viewModel.saveServerUrl(urlText) }, enabled = false) {
                Text(stringResource(R.string.settings_save_button))
            }
        } else {
            Button(
                onClick = { viewModel.saveServerUrl(urlText) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.settings_save_button)) }
        }

        Text(
            text = stringResource(R.string.settings_device_id_label) + ": " +
                (state.deviceId ?: stringResource(R.string.settings_not_paired)),
            style = MaterialTheme.typography.bodyLarge,
        )

        Text(stringResource(R.string.settings_lan_title), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.settings_lan_body), style = MaterialTheme.typography.bodyMedium)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.settings_lan_toggle),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = state.lanMode,
                onCheckedChange = { enabled ->
                    if (enabled) {
                        confirmLanMode = true
                    } else {
                        viewModel.setLanMode(false)
                    }
                },
            )
        }

        OutlinedButton(
            onClick = { confirmDisconnect = true },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.settings_disconnect_button)) }
    }
}
