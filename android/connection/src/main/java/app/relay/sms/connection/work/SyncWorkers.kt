package app.relay.sms.connection.work

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import app.relay.sms.connection.sync.SyncResult
import app.relay.sms.connection.sync.SyncTrigger
import kotlinx.coroutines.CancellationException

private const val TAG = "RelaySyncWorker"

/**
 * The ONE sync worker (M4 Task 3): periodic pull, expedited/one-time sync
 * (boot, network regain, manual poke) and uplink retry all run the same
 * `SyncEngine.syncNow` pass — the engine drains the uplink queue as step 2
 * of every run, so a separate UplinkRetryWorker would be a duplicate.
 * The trigger travels as input data ([KEY_TRIGGER]); see [WorkScheduler].
 *
 * Result mapping: `Ok` -> success, `Revoked` -> failure (credential already
 * wiped by the engine; never a retry loop, and all relay work is cancelled
 * so the periodic pull cannot resurrect a dead credential), `Failed` ->
 * retry (WorkManager backoff). Catch-all: nothing throws out of [doWork]
 * except cancellation — a worker must never crash the process.
 *
 * The engine comes from the application via [SyncServicesHolder] (cast in
 * [servicesProvider]); tests override [servicesProvider] with a fake holder.
 */
class SyncWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    /** Test seam; production casts the application to [SyncServicesHolder]. */
    internal var servicesProvider: () -> SyncServices? = {
        (applicationContext as? SyncServicesHolder)?.syncServices
    }

    override suspend fun doWork(): Result {
        try {
            val services = servicesProvider() ?: run {
                Log.e(TAG, "sync services unavailable code=SYNC_NO_SERVICES")
                return Result.failure()
            }
            val trigger = parseTrigger(inputData.getString(KEY_TRIGGER))
            return when (val result = services.syncRunner.syncNow(trigger)) {
                is SyncResult.Ok -> Result.success()
                SyncResult.Revoked -> {
                    services.markRevoked()
                    try {
                        WorkScheduler.cancelAll(applicationContext)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "cancel work on revoke failed code=SYNC_CANCEL_FAILED")
                    }
                    Result.failure()
                }
                is SyncResult.Failed -> {
                    Log.w(TAG, "sync failed code=${result.code} trigger=$trigger")
                    Result.retry()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.e(TAG, "sync worker failed code=SYNC_WORKER_FAILED")
            return Result.retry()
        }
    }

    companion object {
        const val KEY_TRIGGER: String = "trigger"

        fun triggerData(trigger: SyncTrigger): Data =
            Data.Builder().putString(KEY_TRIGGER, trigger.name).build()

        internal fun parseTrigger(name: String?): SyncTrigger =
            name?.let {
                try {
                    SyncTrigger.valueOf(it)
                } catch (e: IllegalArgumentException) {
                    null
                }
            } ?: SyncTrigger.WORK_EXPEDITED
    }
}
