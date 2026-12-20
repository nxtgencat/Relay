package app.relay.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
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
 * Known simplification (recorded in the M4 Task 3 report): the refused-FGS
 * fallback is the expedited worker only — no "tap to reconnect"
 * notification is posted (that would need a POST_NOTIFICATIONS check from
 * the receiver; the periodic pull also heals within 15m).
 *
 * [credentialPresentProvider]/[starterProvider]/[expeditedEnqueuer] are test
 * seams; [handleBoot] is the directly-testable suspend core.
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
                } catch (e: SecurityException) {
                    Log.w(TAG, "FGS start refused code=BOOT_FGS_REFUSED")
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
}
