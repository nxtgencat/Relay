package app.relay.sms.connection

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import app.relay.sms.connection.net.WsClient
import app.relay.sms.connection.net.WsFrame
import app.relay.sms.connection.sync.SyncResult
import app.relay.sms.connection.sync.SyncRunner
import app.relay.sms.connection.sync.SyncTrigger
import app.relay.sms.connection.work.SyncServices
import app.relay.sms.data.prefs.PrefsStore
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Recording fake [SyncRunner] for worker/service tests. */
internal class FakeSyncRunner(
    var result: SyncResult = SyncResult.Ok(claimed = 0, sent = 0, uploaded = 0, reported = 0),
    var error: Throwable? = null,
) : SyncRunner {
    val triggers: MutableList<SyncTrigger> = Collections.synchronizedList(mutableListOf())

    override suspend fun syncNow(trigger: SyncTrigger): SyncResult {
        triggers.add(trigger)
        error?.let { throw it }
        return result
    }

    var heartbeatOnlyResult: SyncResult = SyncResult.Ok(0, 0, 0, 0)
    val heartbeatOnlyCalls: MutableList<Unit> = Collections.synchronizedList(mutableListOf())

    override suspend fun heartbeatOnly(): SyncResult {
        heartbeatOnlyCalls.add(Unit)
        return heartbeatOnlyResult
    }
}

/** In-memory fake DataStore (StateFlow-backed) for [PrefsStore] in tests. */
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

/** Fake [SyncServices] (the holder seam workers/service consume). */
internal class FakeSyncServices(
    val runner: FakeSyncRunner = FakeSyncRunner(),
) : SyncServices {
    override val syncRunner: SyncRunner = runner

    override val prefsStore: PrefsStore = PrefsStore(fakePreferencesDataStore())

    val wsScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Never started against a real server in worker tests; the service test
    // destroys the service (-> wsClient.stop()) before finishing.
    override val wsClient: WsClient = WsClient(
        baseUrlProvider = { "http://127.0.0.1:9" },
        credentialProvider = { null },
        onFrame = {},
        scope = wsScope,
    )

    private val _revoked = MutableStateFlow(false)
    override val revokedState: StateFlow<Boolean> = _revoked.asStateFlow()

    var markRevokedCalls: Int = 0
        private set

    override fun markRevoked() {
        markRevokedCalls++
        _revoked.value = true
    }

    override fun clearRevoked() {
        _revoked.value = false
    }

    private val _gatewayRunning = MutableStateFlow(false)
    override val gatewayRunning: StateFlow<Boolean> = _gatewayRunning.asStateFlow()

    override fun setGatewayRunning(running: Boolean) {
        _gatewayRunning.value = running
    }

    var onCredentialRevokedCalls: Int = 0
        private set

    override suspend fun onCredentialRevoked() {
        onCredentialRevokedCalls++
        markRevoked()
        prefsStore.setCredentialEnc(null)
        prefsStore.setDeviceId(null)
    }

    var frameHandler: ((WsFrame) -> Unit)? = null
        private set

    override fun setWsFrameHandler(handler: ((WsFrame) -> Unit)?) {
        frameHandler = handler
    }

    fun stopWs() {
        wsClient.stop()
        wsScope.cancel()
    }
}
