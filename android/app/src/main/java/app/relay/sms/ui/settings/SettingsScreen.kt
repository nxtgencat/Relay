package app.relay.sms.ui.settings

import android.content.Intent
import android.net.Uri
import android.provider.Settings as AndroidSettings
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
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.relay.sms.R
import app.relay.sms.update.FailCode
import app.relay.sms.update.UpdateUiState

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

        UpdateRow(
            updateState = state.updateState,
            onCheck = { viewModel.checkForUpdates() },
            onDownload = { viewModel.downloadAndInstall() },
        )

        OutlinedButton(
            onClick = { confirmDisconnect = true },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.settings_disconnect_button)) }
    }
}

/**
 * Self-update row (M6 Task 3). Pure renderer over [UpdateUiState]: the
 * direct flavor drives check/download/install from here; the F-Droid flavor
 * shows the Unsupported text with a disabled button; a build with no feed
 * URL configured (`Failed(DISABLED)`) hides the row entirely.
 */
@Composable
private fun UpdateRow(
    updateState: UpdateUiState,
    onCheck: () -> Unit,
    onDownload: () -> Unit,
) {
    if (updateState is UpdateUiState.Failed && updateState.code == FailCode.DISABLED) return

    val context = LocalContext.current
    val busy = updateState is UpdateUiState.Checking ||
        updateState is UpdateUiState.Downloading ||
        updateState is UpdateUiState.Installing

    Text(stringResource(R.string.settings_update_title), style = MaterialTheme.typography.titleMedium)

    when (updateState) {
        UpdateUiState.Unsupported -> {
            Text(stringResource(R.string.settings_update_fdroid), style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onCheck, enabled = false, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.settings_update_check_button))
            }
        }
        UpdateUiState.Checking -> {
            Text(stringResource(R.string.settings_update_checking), style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onCheck, enabled = false, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.settings_update_check_button))
            }
        }
        is UpdateUiState.UpdateAvailable -> {
            Text(
                stringResource(R.string.settings_update_available, updateState.versionName),
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(onClick = onDownload, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.settings_update_download_install_button))
            }
        }
        is UpdateUiState.Downloading -> {
            Text(
                stringResource(R.string.settings_update_downloading, updateState.pct),
                style = MaterialTheme.typography.bodyMedium,
            )
            LinearProgressIndicator(
                progress = { updateState.pct / 100f },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        UpdateUiState.ReadyToInstall -> {
            Text(stringResource(R.string.settings_update_ready), style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onDownload, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.settings_update_download_install_button))
            }
        }
        UpdateUiState.Installing -> {
            Text(stringResource(R.string.settings_update_installing), style = MaterialTheme.typography.bodyMedium)
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        UpdateUiState.NeedsPermission -> {
            Text(stringResource(R.string.settings_update_needs_permission), style = MaterialTheme.typography.bodyMedium)
            Button(
                onClick = {
                    try {
                        context.startActivity(
                            Intent(
                                AndroidSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:${context.packageName}"),
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    } catch (e: Exception) {
                        // No settings activity on this device; the text above remains the guidance.
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.settings_update_open_install_settings_button)) }
            OutlinedButton(onClick = onDownload, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.settings_update_download_install_button))
            }
        }
        is UpdateUiState.Failed -> {
            Text(stringResource(failCodeString(updateState.code)), style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onCheck, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.settings_update_check_button))
            }
        }
        UpdateUiState.Idle, UpdateUiState.UpToDate -> {
            if (updateState is UpdateUiState.UpToDate) {
                Text(stringResource(R.string.settings_update_up_to_date), style = MaterialTheme.typography.bodyMedium)
            }
            Button(onClick = onCheck, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.settings_update_check_button))
            }
        }
    }
}

private fun failCodeString(code: FailCode): Int = when (code) {
    FailCode.NETWORK -> R.string.settings_update_error_network
    FailCode.FEED_INVALID -> R.string.settings_update_error_feed_invalid
    FailCode.URL_NOT_ALLOWED -> R.string.settings_update_error_url_not_allowed
    FailCode.TOO_LARGE -> R.string.settings_update_error_too_large
    FailCode.CHECKSUM_MISMATCH -> R.string.settings_update_error_checksum
    FailCode.SIZE_MISMATCH -> R.string.settings_update_error_size
    FailCode.INSTALLER -> R.string.settings_update_error_installer
    FailCode.DISABLED -> R.string.settings_update_error_feed_invalid
}
