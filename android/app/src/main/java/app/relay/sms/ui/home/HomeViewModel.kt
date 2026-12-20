package app.relay.sms.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.relay.sms.connection.net.WsState
import app.relay.sms.connection.service.GatewayStarter
import app.relay.sms.connection.sync.SyncResult
import app.relay.sms.connection.sync.SyncRunner
import app.relay.sms.connection.sync.SyncTrigger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class HomeUiState(
    val deviceIdShort: String? = null,
    val wsState: WsState = WsState.Disconnected,
    val gatewayRunning: Boolean = false,
    val revoked: Boolean = false,
    val syncing: Boolean = false,
    val lastSyncOk: Boolean? = null,
    val onboardingIncomplete: Boolean = false,
)

/**
 * Home status ViewModel. `Sync now` runs the engine on [dispatcher] (IO in
 * production — never the main thread: the container's cold-cache provider
 * fallback may block, see AppContainer). Revocation state comes from the
 * container's revoked flow (WS/sync 401), not the WS state alone.
 */
class HomeViewModel(
    deviceId: Flow<String?>,
    wsState: Flow<WsState>,
    revokedState: Flow<Boolean>,
    lastSyncOk: Flow<Boolean?>,
    private val gatewayStarter: GatewayStarter,
    private val syncRunner: SyncRunner,
    gatewayRunning: Flow<Boolean>,
    private val onboardingComplete: () -> Boolean,
    private val onCredentialRevoked: suspend () -> Unit = {},
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val _state = MutableStateFlow(HomeUiState())
    val state: StateFlow<HomeUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            deviceId.collect { id ->
                _state.update { it.copy(deviceIdShort = id?.take(8)?.takeIf { s -> s.isNotBlank() }) }
            }
        }
        viewModelScope.launch { wsState.collect { ws -> _state.update { it.copy(wsState = ws) } } }
        viewModelScope.launch { revokedState.collect { rev -> _state.update { it.copy(revoked = rev) } } }
        viewModelScope.launch {
            lastSyncOk.collect { ok -> _state.update { it.copy(lastSyncOk = ok) } }
        }
        viewModelScope.launch {
            gatewayRunning.collect { running -> _state.update { it.copy(gatewayRunning = running) } }
        }
        refresh()
    }

    fun refresh() {
        _state.update {
            it.copy(onboardingIncomplete = !onboardingComplete())
        }
    }

    fun startGateway() {
        try {
            gatewayStarter.startGateway()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Platform refused (background FGS limits): health/home surface
            // gatewayRunning=false on refresh; periodic pull still heals.
        }
        refresh()
    }

    fun stopGateway() {
        try {
            gatewayStarter.stopGateway()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Best-effort stop; refresh below reflects the probe truth.
        }
        refresh()
    }

    fun syncNow() {
        if (_state.value.syncing) return
        _state.update { it.copy(syncing = true) }
        viewModelScope.launch(dispatcher) {
            val result = try {
                syncRunner.syncNow(SyncTrigger.MANUAL)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (result is SyncResult.Revoked) {
                try {
                    onCredentialRevoked()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Best-effort: the engine already wiped prefs (first line).
                }
            }
            _state.update { it.copy(syncing = false, lastSyncOk = result is SyncResult.Ok) }
        }
    }
}
