package app.relay.sms.connection.work

import app.relay.sms.connection.net.WsClient
import app.relay.sms.connection.net.WsFrame
import app.relay.sms.connection.sync.SyncRunner
import app.relay.sms.data.prefs.PrefsStore
import kotlinx.coroutines.flow.StateFlow

/**
 * The `:connection` services a WorkManager worker / the gateway FGS needs
 * from the app's DI root. `:connection` cannot depend on `:app`, so the
 * AppContainer implements this (as itself) and the application class
 * implements [SyncServicesHolder] delegating to it — workers/service cast
 * `applicationContext` to the holder interface (the same seam pattern as
 * telephony's `ReceiverServicesHolder`, typed instead of static).
 *
 * [revokedState] is the container-level revocation signal for the UI (T4):
 * set when a sync returns `Revoked`, when the WS reports [WsClient] revoked,
 * or on a `device.revoked` frame. `WsClient.stop()` alone reports
 * `Disconnected`, so the UI must key re-pair state off this flag / wiped
 * prefs, not the WS state alone (M4 Task 2 handoff).
 */
interface SyncServices {
    /** Single sync entry point (the real `SyncEngine`, or a fake in tests). */
    val syncRunner: SyncRunner

    /** Prefs for credential-presence checks and the revoke wipe. */
    val prefsStore: PrefsStore

    /** Device WebSocket whose state/frames the gateway service drives. */
    val wsClient: WsClient

    /** True once the credential was revoked (401 / device.revoked) until cleared. */
    val revokedState: StateFlow<Boolean>

    /** Marks the credential revoked for UI consumption. Idempotent. */
    fun markRevoked()

    /** Clears the revoked flag (fresh start / re-pair). Default: no-op. */
    fun clearRevoked() {}

    /**
     * True while the gateway FGS is actually running (set by the service
     * after its credential check passes, cleared on destroy). Replaces the
     * old notification-presence probe: UI consumes this flow directly.
     */
    val gatewayRunning: StateFlow<Boolean>

    /** Service-side setter for [gatewayRunning]. */
    fun setGatewayRunning(running: Boolean)

    /**
     * Central, idempotent credential-revoked handling: clear the stored
     * credential + device id, cancel all relay work, stop the gateway
     * (and the WS client). Called by every revoke path (worker `Revoked`
     * result, manual sync `Revoked`, gateway WS/heartbeat/sync revoke);
     * the engine's prefs wipe on 401 remains the first line. Default:
     * no-op for minimal fakes.
     */
    suspend fun onCredentialRevoked() {}

    /**
     * Registers the single WS frame consumer (the running [GatewayService]);
     * null on service destroy. Frames arrive on the OkHttp reader thread —
     * implementations/consumers must hop threads.
     */
    fun setWsFrameHandler(handler: ((WsFrame) -> Unit)?)
}

/** Implemented by the app's `Application` class; workers cast to this. */
interface SyncServicesHolder {
    val syncServices: SyncServices
}
