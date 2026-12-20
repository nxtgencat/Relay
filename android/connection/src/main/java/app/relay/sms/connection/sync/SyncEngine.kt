package app.relay.sms.connection.sync

import app.relay.sms.connection.net.ApiError
import app.relay.sms.connection.net.RelayApi
import app.relay.sms.connection.net.WsClient
import app.relay.sms.data.db.InboundQueueRepository
import app.relay.sms.data.db.OutboxRepository
import app.relay.sms.data.db.UplinkQueueRepository
import app.relay.sms.data.prefs.PrefsStore
import app.relay.sms.telephony.SmsSender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Fakeable seam over [SyncEngine.syncNow] consumed by the WorkManager
 * workers and the gateway service (M4 Task 3) via `SyncServices`.
 */
fun interface SyncRunner {
    suspend fun syncNow(trigger: SyncTrigger): SyncResult

    /**
     * Heartbeat POST only (the gateway FGS keepalive loop): stamps
     * `lastHeartbeatAt` on success, runs the same 401 wipe/revoke path as
     * a full run, and never drains/reports/claims/uploads. Default:
     * unsupported (fakes that only implement [syncNow] stay valid).
     */
    suspend fun heartbeatOnly(): SyncResult = SyncResult.Failed("heartbeat_unsupported")
}

/** What poked a sync run; every trigger funnels into [SyncEngine.syncNow]. */
enum class SyncTrigger {
    WS_DOORBELL,
    WS_CONNECTED,
    WORK_PERIODIC,
    WORK_EXPEDITED,
    MANUAL,
    BOOT,
}

/** Result of a sync run; workers (M4 Task 3) map this to WorkManager Result. */
sealed interface SyncResult {
    data class Ok(
        /** Messages returned by this run's claim call. */
        val claimed: Int,
        /** Messages the radio accepted (`RadioAttempted`) this run. */
        val sent: Int,
        /** Inbound rows acked 2xx this run. */
        val uploaded: Int,
        /** (message, event) reports acked 2xx this run. */
        val reported: Int,
    ) : SyncResult

    /** A 401 was seen: credential/device id wiped locally, run aborted. */
    data object Revoked : SyncResult

    /** A non-401 step failure was recorded (rows bumped for retry). */
    data class Failed(val code: String) : SyncResult
}

/**
 * Single entry point for all phone<->server sync work. Every trigger
 * (WS doorbell/connect, WorkManager, manual, boot) funnels into
 * [syncNow], which is mutex-serialized with coalescing: concurrent
 * callers set a dirty flag, the running pass re-runs exactly once after
 * it completes, and coalesced callers return that rerun's result.
 *
 * Frozen step order per run (documented contract, covered by tests):
 * 1. **Heartbeat** (best-effort telemetry): payload from
 *    [heartbeatProvider]; any non-401 failure is logged and never blocks
 *    the rest of the run.
 * 2. **Uplink drain** ([UplinkDrainer]): queued reports go out first so
 *    the server sees `radio_started`/`sent` outcomes before new claims.
 * 3. **Claim dispatch** ([ClaimDispatcher]): stranded outbox rows resume
 *    first (process-death recovery), then `claim(max)` -> outbox ->
 *    radio per message FIFO.
 * 4. **Inbound upload** ([InboundUploader]): queued inbound SMS.
 *
 * Any 401 (`ApiError.Unauthorized401`) from any step — heartbeat
 * included — wipes the local credential + device id from prefs, stops
 * the [wsClient] (if wired) via [onRevoked], and aborts the run with
 * [SyncResult.Revoked]; queued rows stay put for a future re-pair.
 * Other step failures bump their rows with backoff, are recorded as the
 * run's first failure code, and the remaining steps still run; the run
 * then returns [SyncResult.Failed]. A clean run returns [SyncResult.Ok].
 *
 * The engine suspends in the caller's coroutine (no internal scope):
 * WorkManager workers and the gateway service own the lifecycle scopes,
 * and caller cancellation cancels the run between steps.
 */
class SyncEngine(
    private val api: RelayApi,
    private val prefsStore: PrefsStore,
    private val smsSender: SmsSender,
    private val outboxRepository: OutboxRepository,
    private val uplinkQueueRepository: UplinkQueueRepository,
    private val inboundQueueRepository: InboundQueueRepository,
    private val heartbeatProvider: HeartbeatProvider,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val wsClient: WsClient? = null,
    private val onRevoked: () -> Unit = {},
    private val logger: (String) -> Unit = {},
) : SyncRunner {
    private val claimDispatcher = ClaimDispatcher(
        api = api,
        outboxRepository = outboxRepository,
        uplinkQueueRepository = uplinkQueueRepository,
        smsSender = smsSender,
        deviceIdProvider = { prefsStore.deviceId.first() },
        clock = clock,
        logger = logger,
    )
    private val uplinkDrainer = UplinkDrainer(
        api = api,
        uplinkQueueRepository = uplinkQueueRepository,
        clock = clock,
        logger = logger,
    )
    private val inboundUploader = InboundUploader(
        api = api,
        inboundQueueRepository = inboundQueueRepository,
        clock = clock,
        logger = logger,
    )

    private val gate = Mutex()

    @Volatile
    private var dirty: Boolean = false

    @Volatile
    private var latest: SyncResult? = null

    private val _lastResult = MutableStateFlow<SyncResult?>(null)

    /** Result of the most recent completed run (null before the first) — UI health input (M4 T4). */
    val lastResult: StateFlow<SyncResult?> = _lastResult.asStateFlow()

    private fun record(result: SyncResult) {
        latest = result
        _lastResult.value = result
    }

    /**
     * Runs one sync pass for [trigger], coalescing concurrent calls:
     * while a pass is in flight, extra callers only set [dirty] and wait;
     * the holder re-runs once when it sees the flag, and every caller
     * returns the final pass's result.
     */
    override suspend fun syncNow(trigger: SyncTrigger): SyncResult {
        if (gate.tryLock()) {
            try {
                var result = runOnce(trigger)
                record(result)
                while (dirty) {
                    dirty = false
                    result = runOnce(trigger)
                    record(result)
                }
                return result
            } finally {
                gate.unlock()
            }
        }

        // A pass is in flight: ask for one rerun and wait for the gate.
        // If the holder already passed its dirty check, this waiter owns
        // the gate next and runs the rerun itself (dirty still set).
        dirty = true
        var waiterResult: SyncResult? = null
        gate.withLock {
            if (dirty) {
                dirty = false
                waiterResult = runOnce(trigger)
                record(waiterResult)
            }
        }
        return waiterResult ?: latest ?: SyncResult.Failed("sync_superseded")
    }

    /**
     * Heartbeat-only pass for the gateway FGS keepalive loop: POSTs the
     * heartbeat (and stamps `lastHeartbeatAt`), nothing else. A 401 runs
     * the same wipe/revoke path as [syncNow]; other failures are logged
     * and reported as [SyncResult.Failed] (never thrown).
     */
    override suspend fun heartbeatOnly(): SyncResult {
        logger("heartbeat_only")
        return try {
            postHeartbeat()
            SyncResult.Ok(claimed = 0, sent = 0, uploaded = 0, reported = 0)
        } catch (e: ApiError.Unauthorized401) {
            wipeAndRevoke()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger("heartbeat_failed code=${errorCodeOf(e)}")
            SyncResult.Failed(errorCodeOf(e))
        }
    }

    /**
     * One heartbeat POST + stamp. Throws the typed API error on failure
     * (401 included); stamp failures are logged and swallowed.
     */
    private suspend fun postHeartbeat() {
        api.heartbeat(heartbeatProvider.build())
        try {
            prefsStore.setLastHeartbeatAt(clock())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger("heartbeat_stamp_failed code=${errorCodeOf(e)}")
        }
    }

    private suspend fun runOnce(trigger: SyncTrigger): SyncResult {
        logger("sync_start trigger=$trigger")
        var failureCode: String? = null

        // 1. Heartbeat (best-effort; only a 401 aborts, via wipe below).
        try {
            postHeartbeat()
        } catch (e: ApiError.Unauthorized401) {
            return wipeAndRevoke()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger("heartbeat_failed code=${errorCodeOf(e)}")
        }

        // 2. Uplink drain (queued reports before new claims).
        var reported = 0
        try {
            val drained = uplinkDrainer.drain()
            reported = drained.reported
            if (failureCode == null) failureCode = drained.failureCode
        } catch (e: ApiError.Unauthorized401) {
            return wipeAndRevoke()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger("uplink_drain_failed code=${errorCodeOf(e)}")
            if (failureCode == null) failureCode = errorCodeOf(e)
        }

        // 3. Claim dispatch: resume stranded outbox, then claim + send.
        // While a server `retry_after_s` pacing window is active the whole
        // claim step is skipped (claimed stays 0); heartbeat, uplink drain
        // and inbound upload above/below still run.
        var claimed = 0
        var sent = 0
        try {
            if (claimDispatcher.isClaimBlocked()) {
                logger("claim_skipped code=retry_after_active")
            } else {
            sent += claimDispatcher.resumeOutbox()
            when (val outcome = claimDispatcher.dispatchClaim()) {
                is ClaimOutcome.Dispatched -> {
                    claimed = outcome.claimed
                    sent += outcome.sent
                }
                is ClaimOutcome.Failed -> {
                    if (failureCode == null) failureCode = outcome.code
                }
            }
            }
        } catch (e: ApiError.Unauthorized401) {
            return wipeAndRevoke()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger("claim_dispatch_failed code=${errorCodeOf(e)}")
            if (failureCode == null) failureCode = errorCodeOf(e)
        }

        // 4. Inbound upload.
        var uploaded = 0
        try {
            val result = inboundUploader.upload()
            uploaded = result.uploaded
            if (failureCode == null) failureCode = result.failureCode
        } catch (e: ApiError.Unauthorized401) {
            return wipeAndRevoke()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger("inbound_upload_failed code=${errorCodeOf(e)}")
            if (failureCode == null) failureCode = errorCodeOf(e)
        }

        return failureCode?.let { SyncResult.Failed(it) }
            ?: SyncResult.Ok(claimed = claimed, sent = sent, uploaded = uploaded, reported = reported)
    }

    /**
     * 401 path: wipe the sealed credential reference and the device id,
     * stop the WS client / fire the revocation callback, abort the run.
     * Wipe failures are logged, never thrown — the run still reports
     * [SyncResult.Revoked] (cancellation still propagates).
     */
    private suspend fun wipeAndRevoke(): SyncResult.Revoked {
        try {
            prefsStore.setCredentialEnc(null)
            prefsStore.setDeviceId(null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger("credential_wipe_failed code=${errorCodeOf(e)}")
        }
        try {
            wsClient?.stop()
            onRevoked()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger("revoke_callback_failed code=${errorCodeOf(e)}")
        }
        logger("credential_revoked")
        return SyncResult.Revoked
    }
}
