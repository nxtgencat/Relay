package app.relay.sms.connection.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import app.relay.sms.connection.sync.SyncTrigger
import java.util.concurrent.TimeUnit

/**
 * Enqueue/cancel surface for all relay sync work (M4 Task 3). Every request
 * is tagged [TAG] and uses unique-work KEEP semantics (never duplicates a
 * pending run), so callers may poke freely: boot receiver, gateway service
 * (network regain), UI "Sync now", and pairing completion.
 *
 * Both request kinds run the single [SyncWorker]; the trigger rides in
 * input data. Expedited requests use
 * `setExpedited(RUN_AS_NON_EXPEDITED_WORK_REQUEST)` (WorkManager 2.12 API —
 * verified: on quota exhaustion the job degrades to a regular one-time job
 * instead of starting a foreground service), so expedited sync never needs
 * an FGS quota. CONNECTED constraints apply to both (expedited jobs still
 * honour constraints; offline boots wait for the network instead of
 * burning retries).
 */
object WorkScheduler {

    /** Unique name of the periodic pull (frozen). */
    const val PERIODIC_NAME: String = "relay-periodic-pull"

    /** Tag carried by every relay work request (for [cancelAll]). */
    const val TAG: String = "relay-sync"

    /** 15 minutes — the platform minimum for periodic work. */
    const val PERIODIC_INTERVAL_MINUTES: Long = 15L

    internal fun expeditedName(trigger: SyncTrigger): String =
        "relay-expedited-${trigger.name.lowercase()}"

    private val connectedConstraints: Constraints =
        Constraints.Builder()
            .setRequiredNetworkType(androidx.work.NetworkType.CONNECTED)
            .build()

    /** Periodic pull fallback (15m, CONNECTED). Unique KEEP. */
    fun enqueuePeriodicPull(context: Context) {
        val request = PeriodicWorkRequestBuilder<SyncWorker>(
            PERIODIC_INTERVAL_MINUTES,
            TimeUnit.MINUTES,
        )
            .setConstraints(connectedConstraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
            .setInputData(SyncWorker.triggerData(SyncTrigger.WORK_PERIODIC))
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(PERIODIC_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    /**
     * One-time expedited sync for [trigger] (unique KEEP per trigger, so a
     * boot storm / repeated network regain cannot pile up runs).
     */
    fun enqueueExpedited(context: Context, trigger: SyncTrigger = SyncTrigger.WORK_EXPEDITED) {
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setConstraints(connectedConstraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
            .setInputData(SyncWorker.triggerData(trigger))
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(expeditedName(trigger), ExistingWorkPolicy.KEEP, request)
    }

    /**
     * Cancels every relay request (call on credential revoke / unpair).
     * Re-pairing re-enqueues the periodic pull (KEEP would otherwise keep
     * the cancelled unique work out — cancelled work frees the name).
     */
    fun cancelAll(context: Context) {
        val workManager = WorkManager.getInstance(context)
        workManager.cancelAllWorkByTag(TAG)
        workManager.cancelUniqueWork(PERIODIC_NAME)
        SyncTrigger.entries.forEach { workManager.cancelUniqueWork(expeditedName(it)) }
    }
}
