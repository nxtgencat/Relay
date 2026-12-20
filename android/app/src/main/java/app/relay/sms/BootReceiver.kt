package app.relay.sms

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.relay.sms.connection.service.GatewayService
import app.relay.sms.connection.service.GatewayStarter
import app.relay.sms.connection.sync.SyncTrigger
import app.relay.sms.connection.work.SyncServicesHolder
import app.relay.sms.connection.work.WorkScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private const val TAG = "RelayBoot"

/** Shared process-lifetime scope for boot handling (receivers are ephemeral). */
private val bootScope: CoroutineScope by lazy {
    CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            CoroutineExceptionHandler { _, _ ->
                Log.e(TAG, "boot coroutine failed code=BOOT_SCOPE_FAILED")
            },
    )
}

/**
 * Boot receiver (M4 Task 3; moved from `:telephony` to `:app` — the fallback
 * needs WorkManager from `:connection`, which telephony cannot reference).
 * Manifest: exported=true, intent-filter `BOOT_COMPLETED` only (wire freeze;
 * no MY_PACKAGE_REPLACED).
 *
 * Behavior: with a credential present (prefs `credentialEnc` non-blank),
 * start the gateway FGS via [GatewayStarter]. If the platform refuses a
 * background FGS start (`ForegroundServiceStartNotAllowedException`, an
 * `IllegalStateException` subclass — caught here as `IllegalStateException`
 * so no API-31 class reference is needed on older runtimes — or
 * `SecurityException`), fall back to an expedited WorkManager sync. Without
 * a credential, enqueue the same expedited sync anyway (harmless no-op:
 * unpaired sync fails typed and the request ends).
 *
 * Refused-FGS fallback (M4 review wave): besides the expedited worker,
 * a "Relay needs reconnect — tap to open" notification (id 9012, tap ->
 * [MainActivity]) is posted — but only when POST_NOTIFICATIONS is
 * granted; otherwise the skip is logged by code.
 *
 * [credentialPresentProvider]/[starterProvider]/[expeditedEnqueuer]/
 * [reconnectNotifier]/[notificationsGrantedProvider] are test seams;
 * [handleBoot] is the directly-testable suspend core.
 */
class BootReceiver : BroadcastReceiver() {

    internal var credentialPresentProvider: suspend (Context) -> Boolean = { context ->
        val services = (context.applicationContext as? SyncServicesHolder)?.syncServices
        !services?.prefsStore?.credentialEnc?.first().isNullOrBlank()
    }

    internal var starterProvider: (Context) -> GatewayStarter? = { context ->
        (context.applicationContext as? RelayApplication)?.container
    }

    internal var expeditedEnqueuer: (Context, SyncTrigger) -> Unit = { context, trigger ->
        WorkScheduler.enqueueExpedited(context, trigger)
    }

    /** POST_NOTIFICATIONS grant check (API 33+ runtime permission; granted below). Test seam. */
    internal var notificationsGrantedProvider: (Context) -> Boolean = { context ->
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    /** Refused-FGS reconnect notification poster. Test seam (fake poster). */
    internal var reconnectNotifier: (Context) -> Unit = { context ->
        postReconnectNotification(context, notificationsGrantedProvider(context))
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val appContext = context.applicationContext
        val pending = try {
            goAsync()
        } catch (t: Throwable) {
            Log.e(TAG, "boot goAsync failed code=BOOT_GOASYNC_FAILED")
            null
        }
        bootScope.launch {
            try {
                handleBoot(appContext)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.e(TAG, "boot handling failed code=BOOT_FAILED")
            } finally {
                pending?.finish()
            }
        }
    }

    internal suspend fun handleBoot(context: Context) {
        val hasCredential = try {
            credentialPresentProvider(context)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "credential check failed code=BOOT_CRED_CHECK_FAILED")
            false
        }

        if (hasCredential) {
            val starter = starterProvider(context)
            if (starter != null) {
                try {
                    starter.startGateway()
                    Log.i(TAG, "gateway FGS start requested code=BOOT_FGS_STARTED")
                    return
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IllegalStateException) {
                    // Includes ForegroundServiceStartNotAllowedException (API 31+).
                    Log.w(TAG, "FGS start refused code=BOOT_FGS_REFUSED")
                    notifyReconnectNeeded(context)
                } catch (e: SecurityException) {
                    Log.w(TAG, "FGS start refused code=BOOT_FGS_REFUSED")
                    notifyReconnectNeeded(context)
                } catch (e: Exception) {
                    Log.e(TAG, "FGS start failed code=BOOT_FGS_FAILED")
                }
            }
        }

        try {
            expeditedEnqueuer(context, SyncTrigger.BOOT)
            Log.i(TAG, "expedited boot sync enqueued code=BOOT_EXPEDITED")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "expedited enqueue failed code=BOOT_ENQUEUE_FAILED")
        }
    }

    /** Best-effort reconnect notification; failures never break the boot fallback. */
    private fun notifyReconnectNeeded(context: Context) {
        try {
            reconnectNotifier(context)
        } catch (e: Exception) {
            Log.e(TAG, "reconnect notification failed code=BOOT_RECONNECT_NOTIFY_FAILED")
        }
    }

    companion object {
        /** Frozen notification id for the boot-reconnect fallback. */
        const val RECONNECT_NOTIFICATION_ID: Int = 9012
    }
}

/**
 * Posts the "Relay needs reconnect — tap to open" notification (id
 * [BootReceiver.RECONNECT_NOTIFICATION_ID], tap -> MainActivity with an
 * immutable PendingIntent) when POST_NOTIFICATIONS is granted ([granted]);
 * otherwise logs the skip by code and posts nothing.
 */
internal fun postReconnectNotification(context: Context, granted: Boolean): Boolean {
    // Runtime permission is re-checked here (not just trusted from the
    // caller): POST_NOTIFICATIONS is revocable at targetSdk 33+.
    val runtimeGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
    if (!granted || !runtimeGranted) {
        Log.w(TAG, "reconnect notification skipped code=BOOT_RECONNECT_NOTIFY_NO_PERMISSION")
        return false
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        val channel = NotificationChannel(
            GatewayService.CHANNEL_ID, "Relay gateway", NotificationManager.IMPORTANCE_LOW,
        )
        channel.description = "SMS gateway connection"
        manager.createNotificationChannel(channel)
    }
    val openIntent = Intent(context, MainActivity::class.java).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    val pendingIntent = PendingIntent.getActivity(
        context,
        0,
        openIntent,
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    val notification = NotificationCompat.Builder(context, GatewayService.CHANNEL_ID)
        .setSmallIcon(android.R.drawable.stat_notify_sync)
        .setContentTitle("Relay needs reconnect")
        .setContentText("Relay needs reconnect — tap to open")
        .setContentIntent(pendingIntent)
        .setAutoCancel(true)
        .build()
    NotificationManagerCompat.from(context).notify(BootReceiver.RECONNECT_NOTIFICATION_ID, notification)
    return true
}
