package app.relay.sms.connection.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import app.relay.sms.connection.net.WsFrame
import app.relay.sms.connection.net.WsState
import app.relay.sms.connection.sync.SyncResult
import app.relay.sms.connection.sync.SyncTrigger
import app.relay.sms.connection.work.SyncServices
import app.relay.sms.connection.work.SyncServicesHolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "RelayGateway"

/**
 * Persistent gateway foreground service (M4 Task 3; blueprint
 * UNIT.android-connection): type `specialUse` (manifest + subtype property,
 * see app manifest), START_STICKY, persistent SECRET-visibility
 * notification. Owns the [app.relay.sms.connection.net.WsClient] loop while
 * running and funnels every wakeup into `SyncEngine.syncNow`:
 * - WS `Connected` transition -> `WS_CONNECTED`
 * - WS `messages.available` doorbell -> `WS_DOORBELL`
 * - default-network regain -> `MANUAL` (coalesced by the engine)
 * - `device.revoked` frame / WS `Revoked` state / sync `Revoked` result ->
 *   wipe credential + device id, mark container revoked state, cancel all
 *   relay work, stopSelf (never a retry loop).
 *
 * The service obtains services by casting the application to
 * [SyncServicesHolder] (tests override [servicesProvider]). All sync work
 * runs on [Dispatchers.IO] in [lifecycleScope] — nothing blocks the main
 * thread (the container's runBlocking provider fallback is cold-start only;
 * see AppContainer). Never throws out of lifecycle callbacks.
 */
class GatewayService : LifecycleService() {

    /** Test seam; production casts the application to [SyncServicesHolder]. */
    internal var servicesProvider: () -> SyncServices? = {
        (applicationContext as? SyncServicesHolder)?.syncServices
    }

    private var services: SyncServices? = null

    private var networkCallbackRegistered = false

    /** Keepalive loop cadence (test seam; production 60s). */
    internal var heartbeatIntervalMs: Long = HEARTBEAT_INTERVAL_MS

    private var heartbeatJob: Job? = null

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            lifecycleScope.launch { runSync(SyncTrigger.MANUAL) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createGatewayChannel()
        startGatewayForeground(buildNotification())

        val resolved = servicesProvider()
        services = resolved
        if (resolved == null) {
            Log.e(TAG, "sync services unavailable code=GATEWAY_NO_SERVICES")
            stopSelf()
            return
        }
        // NOTE: clearRevoked() deliberately NOT called here — it happens in
        // onStartCommand only after the credential-present check passes,
        // so a revoked verdict survives a bare service restart.
        resolved.setWsFrameHandler { frame -> onWsFrame(frame) }
        registerNetworkCallback()
        resolved.wsClient.start()
        startHeartbeatLoop(resolved)

        lifecycleScope.launch {
            var wasConnected = false
            resolved.wsClient.state.collect { state ->
                when (state) {
                    WsState.Connected -> {
                        if (!wasConnected) {
                            wasConnected = true
                            runSync(SyncTrigger.WS_CONNECTED)
                        }
                    }
                    WsState.Revoked -> {
                        wasConnected = false
                        onRevokedNow()
                    }
                    else -> wasConnected = false
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        // START_STICKY restart (or a fresh start) without a credential is
        // pointless: check asynchronously (never block the main thread) and
        // stop if unpaired. The foreground notification is already posted
        // (onCreate), satisfying the startForegroundService deadline.
        lifecycleScope.launch {
            val resolved = services ?: return@launch
            val credentialEnc = try {
                resolved.prefsStore.credentialEnc.first()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "credential check failed code=GATEWAY_CRED_CHECK_FAILED")
                null
            }
            if (credentialEnc.isNullOrBlank()) {
                Log.i(TAG, "no credential present code=GATEWAY_NO_CREDENTIAL")
                stopSelf()
            } else {
                // Credential check passed: the gateway is live for the UI
                // probe and any earlier revoked verdict is stale.
                resolved.clearRevoked()
                resolved.setGatewayRunning(true)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        try {
            services?.setGatewayRunning(false)
        } catch (e: Exception) {
            Log.e(TAG, "gateway running reset failed code=GATEWAY_RUNNING_RESET_FAILED")
        }
        unregisterNetworkCallback()
        services?.setWsFrameHandler(null)
        try {
            services?.wsClient?.stop()
        } catch (e: Exception) {
            Log.e(TAG, "ws stop failed code=GATEWAY_WS_STOP_FAILED")
        }
        super.onDestroy()
    }

    /** Frame handler runs on the OkHttp reader thread — hop to lifecycleScope. */
    private fun onWsFrame(frame: WsFrame) {
        when (frame) {
            is WsFrame.MessagesAvailable -> lifecycleScope.launch {
                runSync(SyncTrigger.WS_DOORBELL)
            }
            WsFrame.DeviceRevoked -> lifecycleScope.launch { onRevokedNow() }
            // MessageUpdated/DevicePresence/Unknown: pull-is-truth — the
            // next doorbell/connect/periodic pull covers them.
            else -> Unit
        }
    }

    private suspend fun runSync(trigger: SyncTrigger) {
        val resolved = services ?: return
        val result = try {
            withContext(Dispatchers.IO) { resolved.syncRunner.syncNow(trigger) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "sync failed trigger=$trigger code=GATEWAY_SYNC_FAILED")
            return
        }
        if (result is SyncResult.Revoked) onRevokedNow()
    }

    /**
     * Periodic heartbeat keepalive: every [heartbeatIntervalMs] (60s in
     * production) POST a heartbeat only, so the server sees the device as
     * present between WS doorbells/pulls. A `Revoked` result funnels into
     * the central revoke path and ends the loop; the job is cancelled in
     * [onDestroy] (and again on revoke) so it never outlives the service.
     */
    private fun startHeartbeatLoop(resolved: SyncServices) {
        heartbeatJob?.cancel()
        heartbeatJob = lifecycleScope.launch {
            while (isActive) {
                delay(heartbeatIntervalMs)
                val result = try {
                    withContext(Dispatchers.IO) { resolved.syncRunner.heartbeatOnly() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "heartbeat failed code=GATEWAY_HEARTBEAT_FAILED")
                    null
                }
                if (result is SyncResult.Revoked) {
                    onRevokedNow()
                    break
                }
            }
        }
    }

    /**
     * Revocation path (idempotent): delegates to the container's central
     * [SyncServices.onCredentialRevoked] (mark revoked for the UI, wipe
     * credential + device id, stop WS, cancel relay work, stop gateway),
     * then stops this service. Queued outbox/uplink/inbound rows stay put
     * for a future re-pair (SyncEngine 401 contract).
     */
    private suspend fun onRevokedNow() {
        val resolved = services ?: return
        try {
            resolved.onCredentialRevoked()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "central revoke handling failed code=GATEWAY_REVOKE_FAILED")
        }
        Log.i(TAG, "device revoked code=GATEWAY_REVOKED")
        stopSelf()
    }

    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return
            cm.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
        } catch (e: Exception) {
            Log.e(TAG, "network callback register failed code=GATEWAY_NETCB_FAILED")
        }
    }

    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) return
        networkCallbackRegistered = false
        try {
            getSystemService(ConnectivityManager::class.java)
                ?.unregisterNetworkCallback(networkCallback)
        } catch (e: Exception) {
            Log.e(TAG, "network callback unregister failed code=GATEWAY_NETCB_FAILED")
        }
    }

    private fun createGatewayChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(CHANNEL_ID, "Relay gateway", NotificationManager.IMPORTANCE_LOW)
        channel.description = "SMS gateway connection"
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(Intent.ACTION_MAIN).setPackage(packageName)
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Relay connected")
            .setContentText("SMS gateway active")
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun startGatewayForeground(notification: Notification) {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                startForegroundWithType(notification)
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                startForeground(NOTIFICATION_ID, notification, 0)
            }
            else -> {
                startForeground(NOTIFICATION_ID, notification)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun startForegroundWithType(notification: Notification) {
        startForeground(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
    }

    companion object {
        const val CHANNEL_ID: String = "relay-gateway"
        const val NOTIFICATION_ID: Int = 9011

        /** Heartbeat keepalive cadence (production). */
        const val HEARTBEAT_INTERVAL_MS: Long = 60_000L

        /** Starts the gateway as a foreground service (API 26+ guard). */
        fun start(context: Context) {
            val intent = Intent(context, GatewayService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, GatewayService::class.java))
        }
    }
}
