package app.relay.sms.ui

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import app.relay.sms.connection.net.ApiError
import app.relay.sms.connection.net.RelayApi
import app.relay.sms.core.ClaimResponse
import app.relay.sms.core.CredentialResponse
import app.relay.sms.core.HeartbeatPayload
import app.relay.sms.core.HeartbeatResponse
import app.relay.sms.core.InboundPayload
import app.relay.sms.core.InboundResponse
import app.relay.sms.core.PairingCompleteRequest
import app.relay.sms.core.PairingCompleteResponse
import app.relay.sms.core.ReportPayload
import app.relay.sms.core.ReportResponse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

/** In-memory fake DataStore (StateFlow-backed) for [app.relay.sms.data.prefs.PrefsStore]. */
internal fun fakePreferencesDataStore(): DataStore<Preferences> {
    val flow = MutableStateFlow(emptyPreferences())
    return object : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val updated = transform(flow.value)
            flow.value = updated
            return updated
        }
    }
}

/** Recording fake [RelayApi] for pairing tests. */
internal class FakePairingApi : RelayApi {
    var completeCalls = 0
    var confirmCalls = 0
    var lastCompleteSecret: String? = null
    var lastConfirmCode: String? = null
    var completeHandler: suspend (PairingCompleteRequest) -> PairingCompleteResponse =
        { PairingCompleteResponse(sasRequired = true) }
    var confirmHandler: suspend (String) -> CredentialResponse =
        { CredentialResponse(deviceId = "dev_123456789", credential = "rt_dev_secret_cred") }

    override suspend fun claim(max: Int): ClaimResponse = ClaimResponse(messages = emptyList())

    override suspend fun report(id: String, payload: ReportPayload): ReportResponse =
        throw AssertionError("unused")

    override suspend fun uploadInbound(payload: InboundPayload): InboundResponse =
        throw AssertionError("unused")

    override suspend fun heartbeat(payload: HeartbeatPayload): HeartbeatResponse =
        throw AssertionError("unused")

    override suspend fun completePairing(
        pairingId: String,
        secret: String,
        deviceInfo: PairingCompleteRequest,
    ): PairingCompleteResponse {
        completeCalls++
        lastCompleteSecret = secret
        return completeHandler(deviceInfo)
    }

    override suspend fun confirmSas(
        pairingId: String,
        secret: String,
        code: String,
    ): CredentialResponse {
        confirmCalls++
        lastConfirmCode = code
        return confirmHandler(code)
    }
}

internal fun networkError(): ApiError.Network =
    ApiError.Network(java.io.IOException("unreachable"))
