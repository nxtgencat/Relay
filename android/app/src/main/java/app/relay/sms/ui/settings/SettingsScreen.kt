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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.relay.sms.R
import app.relay.sms.ui.components.BackHeader
import app.relay.sms.ui.components.DangerSoftButton
import app.relay.sms.ui.components.LineButton
import app.relay.sms.ui.components.NoteCard
import app.relay.sms.ui.components.PillKind
import app.relay.sms.ui.components.PrimaryButton
import app.relay.sms.ui.components.RelayCard
import app.relay.sms.ui.components.RelayCardDivider
import app.relay.sms.ui.components.SectionCaption
import app.relay.sms.ui.components.SoftButton
import app.relay.sms.update.FailCode
import app.relay.sms.update.UpdateUiState

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onDisconnected: () -> Unit,
    onBack: () -> Unit = {},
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
            .padding(horizontal = 17.dp)
            .padding(top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BackHeader(title = stringResource(R.string.settings_title), onBack = onBack)

        SectionCaption(stringResource(R.string.settings_server_caption))
        RelayCard {
            // Server URL block: read-only mono while paired, editable + Save while unpaired.
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.paired) {
                    Text(stringResource(R.string.settings_server_url_label), style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = state.serverUrl,
                        style = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                    )
                    Text(
                        stringResource(R.string.settings_server_url_paired_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(stringResource(R.string.settings_server_url_label), style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold))
                    OutlinedTextField(
                        value = urlText,
                        onValueChange = { urlText = it },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    SoftButton(
                        onClick = { viewModel.saveServerUrl(urlText) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.settings_save_button)) }
                }
            }
            RelayCardDivider()
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.settings_device_id_label), style = MaterialTheme.typography.titleMedium)
                Text(
                    text = state.deviceId ?: stringResource(R.string.settings_not_paired),
                    style = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                )
            }
            RelayCardDivider()
            // LAN mode row: switch + description (enabling asks for confirmation first).
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.settings_lan_title),
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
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
                Text(
                    stringResource(R.string.settings_lan_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        UpdateCard(
            updateState = state.updateState,
            onCheck = { viewModel.checkForUpdates() },
            onDownload = { viewModel.downloadAndInstall() },
        )

        DangerSoftButton(onClick = { confirmDisconnect = true }, enabled = state.paired) {
            Text(stringResource(R.string.settings_disconnect_button))
        }
    }
}

/**
 * Self-update card (M6 Task 3). Pure renderer over [UpdateUiState]: the
 * direct flavor drives check/download/install from here; the F-Droid flavor
 * shows the Unsupported text only; a build with no feed URL configured
 * (`Failed(DISABLED)`) hides the card entirely.
 */
@Composable
private fun UpdateCard(
    updateState: UpdateUiState,
    onCheck: () -> Unit,
    onDownload: () -> Unit,
) {
    if (updateState is UpdateUiState.Failed && updateState.code == FailCode.DISABLED) return

    val context = LocalContext.current
    val busy = updateState is UpdateUiState.Checking ||
        updateState is UpdateUiState.Downloading ||
        updateState is UpdateUiState.Installing
    val canDownload = updateState is UpdateUiState.UpdateAvailable || updateState is UpdateUiState.ReadyToInstall

    RelayCard {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.settings_update_title), style = MaterialTheme.typography.titleMedium)

            when (updateState) {
                UpdateUiState.Unsupported -> {
                    Text(stringResource(R.string.settings_update_fdroid), style = MaterialTheme.typography.bodyMedium)
                }
                UpdateUiState.Checking -> {
                    Text(stringResource(R.string.settings_update_checking), style = MaterialTheme.typography.bodyMedium)
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                is UpdateUiState.UpdateAvailable -> {
                    Text(
                        stringResource(R.string.settings_update_available, updateState.versionName),
                        style = MaterialTheme.typography.bodyMedium,
                    )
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
                }
                UpdateUiState.Installing -> {
                    Text(stringResource(R.string.settings_update_installing), style = MaterialTheme.typography.bodyMedium)
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                UpdateUiState.NeedsPermission -> {
                    Text(stringResource(R.string.settings_update_needs_permission), style = MaterialTheme.typography.bodyMedium)
                    PrimaryButton(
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
                    ) { Text(stringResource(R.string.settings_update_open_install_settings_button)) }
                }
                is UpdateUiState.Failed -> {
                    NoteCard(
                        title = stringResource(R.string.settings_update_failed_title),
                        body = stringResource(failCodeString(updateState.code)),
                        kind = PillKind.BAD,
                    )
                }
                UpdateUiState.Idle -> {
                    Text(stringResource(R.string.settings_update_idle), style = MaterialTheme.typography.bodyMedium)
                }
                UpdateUiState.UpToDate -> {
                    Text(stringResource(R.string.settings_update_up_to_date), style = MaterialTheme.typography.bodyMedium)
                }
            }

            if (updateState !is UpdateUiState.Unsupported) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LineButton(onClick = onCheck, enabled = !busy, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.settings_update_check_button))
                    }
                    androidx.compose.foundation.layout.Box(Modifier.weight(1f)) {
                        PrimaryButton(onClick = onDownload, enabled = canDownload) {
                            Text(stringResource(R.string.settings_update_download_install_button))
                        }
                    }
                }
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
