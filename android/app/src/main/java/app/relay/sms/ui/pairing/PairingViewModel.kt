package app.relay.sms.ui.pairing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.relay.sms.connection.net.ApiError
import app.relay.sms.connection.net.RelayApi
import app.relay.sms.core.PairingCompleteRequest
import app.relay.sms.core.PairingPayload
import app.relay.sms.core.computeSasCode
import app.relay.sms.core.parsePairingPayload
import app.relay.sms.data.prefs.PrefsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** User-facing pairing failure kinds; the UI maps each to a string resource. */
enum class PairingErrorKind {
    INVALID_PAYLOAD,
    PAIRING_INVALID,
    SAS_MISMATCH,
    NETWORK,
    SERVER,
    VALIDATION,
    UNKNOWN,
}

sealed interface PairingUiState {
    data object Idle : PairingUiState

    data object Submitting : PairingUiState

    /**
     * Step 1 done: the phone-computed SAS [sasCode] is displayed for the
     * operator to compare with the dashboard. [error] is set after a failed
     * confirm (mismatch/network) — the screen stays here for retry.
     */
    data class AwaitingSas(
        val sasCode: String,
        val pairingId: String,
        val serverUrl: String,
        val submitting: Boolean = false,
        val error: PairingErrorKind? = null,
    ) : PairingUiState

    data class Done(val deviceId: String) : PairingUiState

    data class Error(val kind: PairingErrorKind, val retryable: Boolean = false) : PairingUiState
}

/**
 * Pairing ceremony state machine (wire.md API.complete-pairing):
 * step1 (`completePairing` with the one-time secret as Bearer) -> phone
 * computes the SAS code via the frozen formula ([computeSasCode]) and
 * displays it -> `confirmSas` -> credential sealed via [sealer], prefs
 * saved (`credentialEnc`/`deviceId`/`serverUrl`), then [postPairing]
 * (periodic pull enqueue + gateway start, wired by the container).
 *
 * No credential is stored on any failure path. A 401 at step 1 is
 * `PAIRING_INVALID` (wrong/expired/used are indistinguishable server-side);
 * a 401 at confirm is `SAS_MISMATCH` and the state stays on the SAS screen
 * so the operator can retry/re-pair. The pairing secret is held only in
 * private fields, never in the UI state and never logged.
 */
class PairingViewModel(
    private val apiFactory: (baseUrl: String) -> RelayApi,
    private val prefsStore: PrefsStore,
    private val sealer: (plain: String) -> String,
    private val deviceInfoProvider: () -> PairingCompleteRequest,
    private val postPairing: () -> Unit,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Persists LAN mode before an http:// submit (container wiring updates its cache synchronously). */
    private val setLanMode: suspend (Boolean) -> Unit = { enabled -> prefsStore.setLanMode(enabled) },
) : ViewModel() {

    private val _state = MutableStateFlow<PairingUiState>(PairingUiState.Idle)
    val state: StateFlow<PairingUiState> = _state.asStateFlow()

    private var lastPayload: PairingPayload? = null
    private var awaitingPayload: PairingPayload? = null
    private var awaitingCode: String? = null

    /** QR scan result (raw payload text). Unparseable payloads never reach the API. */
    fun onPayloadScanned(raw: String) {
        val parsed = parsePairingPayload(raw)
        if (parsed == null) {
            _state.value = PairingUiState.Error(PairingErrorKind.INVALID_PAYLOAD)
            return
        }
        submit(parsed)
    }

    /** Paste fallback: server URL + pairing id + pairing secret fields. */
    fun submitManual(serverUrl: String, pairingId: String, secret: String) {
        val server = serverUrl.trim()
        val id = pairingId.trim()
        val sec = secret.trim()
        if (server.isEmpty() || id.isEmpty() || sec.isEmpty()) {
            _state.value = PairingUiState.Error(PairingErrorKind.INVALID_PAYLOAD)
            return
        }
        submit(PairingPayload(serverUrl = server, pairingId = id, secret = sec))
    }

    fun submit(payload: PairingPayload) {
        lastPayload = payload
        awaitingPayload = null
        awaitingCode = null
        _state.value = PairingUiState.Submitting
        viewModelScope.launch(dispatcher) { runStep1(payload) }
    }

    /**
     * Confirm path for the plain-http warning dialog: enable LAN mode
     * FIRST (sequentially, in the same coroutine), then submit — the API
     * client's cleartext policy reads the flag per call, so the write
     * must land before step 1 runs.
     */
    fun enableLanModeAndSubmit(payload: PairingPayload) {
        lastPayload = payload
        awaitingPayload = null
        awaitingCode = null
        _state.value = PairingUiState.Submitting
        viewModelScope.launch(dispatcher) {
            try {
                setLanMode(true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Fall through: the client policy will reject http with a
                // typed error the step-1 mapping surfaces as NETWORK.
            }
            runStep1(payload)
        }
    }

    fun confirmSas() {
        val payload = awaitingPayload ?: return
        val code = awaitingCode ?: computeSasCode(payload.secret, payload.pairingId)
        val current = _state.value as? PairingUiState.AwaitingSas ?: return
        if (current.submitting) return
        _state.value = current.copy(submitting = true, error = null)
        viewModelScope.launch(dispatcher) { runConfirm(payload, code) }
    }

    /** Retry the last step-1 submission (network/server errors). Confirm retries via [confirmSas]. */
    fun retry() {
        val payload = lastPayload ?: return
        if (_state.value is PairingUiState.AwaitingSas) {
            confirmSas()
            return
        }
        submit(payload)
    }

    private suspend fun runStep1(payload: PairingPayload) {
        try {
            val response = apiFactory(payload.serverUrl).completePairing(
                pairingId = payload.pairingId,
                secret = payload.secret,
                deviceInfo = deviceInfoProvider(),
            )
            if (!response.sasRequired) {
                _state.value = PairingUiState.Error(PairingErrorKind.UNKNOWN, retryable = true)
                return
            }
            val code = computeSasCode(payload.secret, payload.pairingId)
            awaitingPayload = payload
            awaitingCode = code
            _state.value = PairingUiState.AwaitingSas(
                sasCode = code,
                pairingId = payload.pairingId,
                serverUrl = payload.serverUrl,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiError.Unauthorized401) {
            _state.value = PairingUiState.Error(PairingErrorKind.PAIRING_INVALID)
        } catch (e: ApiError.Network) {
            _state.value = PairingUiState.Error(PairingErrorKind.NETWORK, retryable = true)
        } catch (e: ApiError.Server5xx) {
            _state.value = PairingUiState.Error(PairingErrorKind.SERVER, retryable = true)
        } catch (e: ApiError.Validation400) {
            _state.value = PairingUiState.Error(PairingErrorKind.VALIDATION)
        } catch (e: ApiError) {
            _state.value = PairingUiState.Error(PairingErrorKind.UNKNOWN, retryable = true)
        } catch (e: Exception) {
            _state.value = PairingUiState.Error(PairingErrorKind.UNKNOWN, retryable = true)
        }
    }

    private suspend fun runConfirm(payload: PairingPayload, code: String) {
        try {
            val credential = apiFactory(payload.serverUrl).confirmSas(
                pairingId = payload.pairingId,
                secret = payload.secret,
                code = code,
            )
            val sealed = sealer(credential.credential)
            prefsStore.setServerUrl(payload.serverUrl)
            prefsStore.setDeviceId(credential.deviceId)
            prefsStore.setCredentialEnc(sealed)
            try {
                postPairing()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Pairing itself succeeded and is persisted; gateway/work
                // kick failures must not resurrect the SAS screen.
            }
            _state.value = PairingUiState.Done(deviceId = credential.deviceId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiError.Unauthorized401) {
            stayOnSas(payload, PairingErrorKind.SAS_MISMATCH)
        } catch (e: ApiError.Validation400) {
            stayOnSas(payload, PairingErrorKind.SAS_MISMATCH)
        } catch (e: ApiError.Network) {
            stayOnSas(payload, PairingErrorKind.NETWORK)
        } catch (e: ApiError.Server5xx) {
            stayOnSas(payload, PairingErrorKind.SERVER)
        } catch (e: Exception) {
            stayOnSas(payload, PairingErrorKind.UNKNOWN)
        }
    }

    private fun stayOnSas(payload: PairingPayload, error: PairingErrorKind) {
        _state.value = PairingUiState.AwaitingSas(
            sasCode = awaitingCode ?: computeSasCode(payload.secret, payload.pairingId),
            pairingId = payload.pairingId,
            serverUrl = payload.serverUrl,
            submitting = false,
            error = error,
        )
    }
}
