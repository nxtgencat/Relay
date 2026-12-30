package app.relay.sms.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.relay.sms.data.prefs.PrefsStore
import app.relay.sms.update.UpdateChecker
import app.relay.sms.update.UpdateUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SettingsUiState(
    val serverUrl: String = "",
    val deviceId: String? = null,
    /** True while a sealed credential exists; the server URL is then display-only. */
    val paired: Boolean = false,
    val disconnected: Boolean = false,
    /** LAN mode: permits plain http:// server URLs (trusted local network only). Default off. */
    val lanMode: Boolean = false,
    /** Self-update state (mirrored from the container's [UpdateChecker]; Idle when unwired). */
    val updateState: UpdateUiState = UpdateUiState.Idle,
)

/**
 * Settings ViewModel. Server URL is editable only while unpaired.
 * [disconnect] is the local-only wipe: every prefs key cleared (the sealed
 * credential blob included), then [onDisconnect] (WorkManager cancel-all +
 * gateway stop, wired by the container) runs.
 */
class SettingsViewModel(
    private val prefsStore: PrefsStore,
    private val onDisconnect: () -> Unit,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val updateChecker: UpdateChecker? = null,
) : ViewModel() {

    private val _state = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            prefsStore.serverUrl.collect { url -> _state.update { it.copy(serverUrl = url.orEmpty()) } }
        }
        viewModelScope.launch {
            prefsStore.deviceId.collect { id -> _state.update { it.copy(deviceId = id) } }
        }
        viewModelScope.launch {
            prefsStore.credentialEnc.collect { enc ->
                _state.update { it.copy(paired = !enc.isNullOrBlank()) }
            }
        }
        viewModelScope.launch {
            prefsStore.lanMode.collect { enabled -> _state.update { it.copy(lanMode = enabled) } }
        }
        updateChecker?.let { checker ->
            viewModelScope.launch {
                checker.state.collect { update -> _state.update { it.copy(updateState = update) } }
            }
        }
    }

    /** Manual self-update check (Settings row); the checker owns every state transition. */
    fun checkForUpdates() {
        val checker = updateChecker ?: return
        viewModelScope.launch(dispatcher) {
            try {
                checker.checkNow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The checker surfaces failures as Failed states; never crash from here.
            }
        }
    }

    /** Download + install the previously announced update (permission-gated inside the checker). */
    fun downloadAndInstall() {
        val checker = updateChecker ?: return
        viewModelScope.launch(dispatcher) {
            try {
                checker.downloadAndInstall()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The checker surfaces failures as Failed states; never crash from here.
            }
        }
    }

    fun setLanMode(enabled: Boolean) {
        viewModelScope.launch(dispatcher) { prefsStore.setLanMode(enabled) }
    }

    fun saveServerUrl(url: String) {
        if (_state.value.paired) return
        val trimmed = url.trim()
        viewModelScope.launch(dispatcher) { prefsStore.setServerUrl(trimmed) }
    }

    fun disconnect() {
        viewModelScope.launch(dispatcher) {
            try {
                prefsStore.setCredentialEnc(null)
                prefsStore.setDeviceId(null)
                prefsStore.setServerUrl(null)
                prefsStore.setLastHeartbeatAt(null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Still fire the effects: a stuck prefs write must not keep
                // relay work/gateway alive after the user opted out.
            }
            try {
                onDisconnect()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Effects are best-effort (work cancel + service stop).
            }
            _state.update {
                it.copy(serverUrl = "", deviceId = null, paired = false, disconnected = true)
            }
        }
    }
}
