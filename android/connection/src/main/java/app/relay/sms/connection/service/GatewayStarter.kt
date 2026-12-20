package app.relay.sms.connection.service

/**
 * Start/stop seam for the gateway foreground service (M4 Task 3). Defined
 * in `:connection` (next to [GatewayService]); implemented by the app's
 * AppContainer and called by the BootReceiver (in `:app`) and the T4 UI.
 *
 * [startGateway] requests foreground-service start. It may throw
 * `ForegroundServiceStartNotAllowedException` (an `IllegalStateException`)
 * or another `IllegalStateException`/`SecurityException` when the platform
 * refuses a background FGS start — callers catch and fall back to an
 * expedited WorkManager sync (see BootReceiver).
 */
interface GatewayStarter {
    fun startGateway()

    fun stopGateway()
}
