package app.relay.sms.telephony

import android.app.Activity
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import app.relay.sms.core.ClaimedMessage
import app.relay.sms.core.MarkerState
import app.relay.sms.core.ReportPart
import app.relay.sms.core.ReportPayload
import app.relay.sms.core.UplinkKind
import app.relay.sms.core.WireErrorCodes
import app.relay.sms.data.db.MarkerRepository
import app.relay.sms.data.db.UplinkQueueRepository
import kotlinx.serialization.json.Json

/** Pre-radio recheck hooks injected into [SmsSender] (Task 4/M4 wire real checks). */
class SendHooks(
    val isCredentialValid: suspend () -> Boolean,
    val isExpired: (ClaimedMessage) -> Boolean,
)

/** Outcome of a send attempt; every branch is covered by SmsSenderTest. */
sealed interface SendOutcome {
    /** Credential invalid: dropped silently (no marker, no radio, no uplink). */
    data object DroppedCredential : SendOutcome

    /** Locally expired pre-radio: reported failed `ABORTED_LOCAL`, no marker/radio. */
    data object ExpiredAborted : SendOutcome

    /** Ref unresolvable (explicit slot/sub, or default): marker written, then failed `NO_SIM`. */
    data object NoSim : SendOutcome

    /** Marker already existed: radio untouched, `duplicate_skip` reported. */
    data object DuplicateSkip : SendOutcome

    /**
     * LIMIT_EXCEEDED pause gate is active: no marker/radio/uplink. M4's
     * scheduler is responsible for delaying and re-presenting the message.
     */
    data object PausedRetryable : SendOutcome

    /** Radio accepted the message synchronously (callbacks carry the result). */
    data class RadioAttempted(val partCount: Int) : SendOutcome

    /** A failure was mapped/reported (sync exception or sent-result callback). */
    data class Failed(val mapped: MappedError) : SendOutcome

    /** Sent-result callback reported OK for every part. */
    data class SentRecorded(val partCount: Int) : SendOutcome
}

/**
 * Claimed-message -> radio dispatcher (the only path that touches the radio).
 *
 * Order is frozen (R-TEL-001 marker-before-radio; wire Round-3):
 * 1. credential invalid -> drop silently (revoke flow lives in UI);
 * 2. locally expired -> uplink failed `ABORTED_LOCAL` (server requeues or
 *    expires it), no marker, no radio;
 * 3. pause gate (`LIMIT_EXCEEDED`, 60 s) -> [SendOutcome.PausedRetryable]
 *    with no marker/radio/uplink (checked here so a paused sender stays
 *    completely inert; M4's scheduler delays retries);
 * 4. resolve the subscription ref: unresolvable (explicit slot/sub miss, or
 *    a `Default` ref with no valid default subscription — same treatment,
 *    there is no other SIM to fall back to) -> marker (`attempted`) THEN
 *    uplink failed `NO_SIM`, no radio;
 * 5. marker transaction commits BEFORE any radio call; an existing marker
 *    -> uplink `duplicate_skip`, radio untouched;
 * 6. `divideMessage` + per-part explicit PendingIntents (unique
 *    `relay://sent/<msgId>/<part>` data URIs, FLAG_IMMUTABLE) -> radio;
 * 7. synchronous exceptions are mapped by [ErrorMap]: retryable resets the
 *    marker (row deleted so a re-claim can retry) and reports failed,
 *    terminal keeps the marker and reports failed.
 *
 * Pre-radio failures (steps 2/4) report a single-part payload: the message
 * was never divided, and the server treats the report as terminal/no-op for
 * its dimension accounting.
 *
 * Sent-result callbacks arrive asynchronously (Task 4 receivers); after
 * extracting the result code they call [onSentResult], which applies the
 * same retryable/terminal/pause handling to the sent dimension. Delivery
 * results (`RESULT_CANCELED` = ignored) stay the receiver's concern.
 *
 * Bodies/destinations are never logged; only ids, counts and error codes.
 */
class SmsSender(
    context: Context,
    private val markerRepository: MarkerRepository,
    private val uplinkQueueRepository: UplinkQueueRepository,
    private val subscriptionResolver: SubscriptionResolver,
    private val radioGateway: RadioGateway,
    private val hooks: SendHooks,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val pauseGate: PauseGate = PauseGate(clock),
) {
    private val appContext: Context = context.applicationContext

    private val json = Json { encodeDefaults = true }

    suspend fun send(msg: ClaimedMessage): SendOutcome {
        // 1. Credential recheck: silent drop (no marker, no radio, no uplink).
        if (!hooks.isCredentialValid()) return SendOutcome.DroppedCredential

        // 2. Local expiry: report ABORTED_LOCAL; server requeues or expires.
        if (hooks.isExpired(msg)) {
            enqueueFailed(msg, WireErrorCodes.ABORTED_LOCAL, partCount = 1)
            return SendOutcome.ExpiredAborted
        }

        // 3. LIMIT_EXCEEDED pause: inert by design (see class doc).
        if (pauseGate.isPaused()) return SendOutcome.PausedRetryable

        // 4. Resolve ref. Explicit misses never fall back to the default SIM;
        //    a Default miss gets the identical NO_SIM terminal treatment.
        val subId = try {
            subscriptionResolver.resolve(msg.subscriptionRef)
        } catch (e: Exception) {
            null
        }
        if (subId == null) {
            markerRepository.markRadioAttempted(msg.id, msg.subscriptionRef)
            enqueueFailed(msg, WireErrorCodes.NO_SIM, partCount = 1)
            return SendOutcome.NoSim
        }

        // 5. Marker BEFORE radio. Existing marker => duplicate, never re-send.
        if (!markerRepository.markRadioAttempted(msg.id, msg.subscriptionRef)) {
            enqueueReport(msg, UplinkKind.DUPLICATE_SKIP, parts = emptyList(), partCount = 1)
            return SendOutcome.DuplicateSkip
        }

        // 6. Divide + radio handoff with per-part PendingIntents.
        val parts: List<String>
        try {
            parts = radioGateway.divide(msg.body)
        } catch (e: Exception) {
            return failAfterRadio(msg, ErrorMap.mapSyncException(e), partCount = 1)
        }
        if (parts.isEmpty()) {
            return failAfterRadio(
                msg,
                ErrorMap.mapSyncException(
                    IllegalArgumentException("divideMessage returned no parts"),
                ),
                partCount = 1,
            )
        }
        val sentIntents = createPendingIntents(msg, parts.size, sent = true)
        val deliveryIntents = createPendingIntents(msg, parts.size, sent = false)
        try {
            radioGateway.send(msg.to, parts, subId, sentIntents, deliveryIntents)
        } catch (e: Exception) {
            return failAfterRadio(msg, ErrorMap.mapSyncException(e), partCount = parts.size)
        }
        return SendOutcome.RadioAttempted(partCount = parts.size)
    }

    /**
     * Sent-dimension callback seam for Task 4 receivers, which extract the
     * result code from the PendingIntent broadcast. `Activity.RESULT_OK`
     * records a `sent` uplink (parts `"ok"`) and marks the marker `sent`;
     * any other code goes through [ErrorMap.mapSentResult] — retryable codes
     * reset the marker, terminal codes keep it, `LIMIT_EXCEEDED` also trips
     * the pause gate. Callers must not pass delivery-dimension results here
     * (delivery `RESULT_CANCELED` means "ignore", handled by the receiver).
     */
    suspend fun onSentResult(msg: ClaimedMessage, resultCode: Int, partCount: Int): SendOutcome {
        val count = partCount.coerceAtLeast(1)
        if (resultCode == Activity.RESULT_OK) {
            markerRepository.setMarkerState(msg.id, MarkerState.SENT)
            enqueueReport(
                msg,
                UplinkKind.SENT,
                parts = List(count) { index -> ReportPart(index = index, result = "ok") },
                partCount = count,
            )
            return SendOutcome.SentRecorded(partCount = count)
        }
        return failAfterRadio(msg, ErrorMap.mapSentResult(resultCode), partCount = count)
    }

    /** Shared failure tail: pause trip, retryable marker reset, failed uplink. */
    private suspend fun failAfterRadio(
        msg: ClaimedMessage,
        mapped: MappedError,
        partCount: Int,
    ): SendOutcome.Failed {
        if (mapped.pauseRequired) pauseGate.trip()
        if (mapped.retryable) markerRepository.resetMarker(msg.id)
        enqueueFailed(msg, mapped.code, partCount = partCount)
        return SendOutcome.Failed(mapped)
    }

    private suspend fun enqueueFailed(msg: ClaimedMessage, code: String, partCount: Int) {
        val count = partCount.coerceAtLeast(1)
        enqueueReport(
            msg,
            UplinkKind.FAILED,
            parts = List(count) { index -> ReportPart(index = index, result = code) },
            partCount = count,
        )
    }

    private suspend fun enqueueReport(
        msg: ClaimedMessage,
        kind: UplinkKind,
        parts: List<ReportPart>,
        partCount: Int,
    ) {
        val at = clock()
        val payload = ReportPayload(
            messageId = msg.id,
            event = kind.wire,
            partCount = partCount,
            parts = parts,
            at = at,
        )
        uplinkQueueRepository.enqueue(kind, json.encodeToString(payload), nextAt = at)
    }

    private fun createPendingIntents(
        msg: ClaimedMessage,
        partCount: Int,
        sent: Boolean,
    ): List<PendingIntent> = (0 until partCount).map { part ->
        val receiverClass = if (sent) {
            SentResultReceiver::class.java.name
        } else {
            DeliveryResultReceiver::class.java.name
        }
        val kind = if (sent) "sent" else "delivery"
        val intent = Intent().apply {
            component = ComponentName(appContext.packageName, receiverClass)
            action = if (sent) ACTION_SENT_RESULT else ACTION_DELIVERY_RESULT
            data = Uri.parse("relay://$kind/${msg.id}/$part")
        }
        PendingIntent.getBroadcast(
            appContext,
            part,
            intent,
            PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private companion object {
        const val ACTION_SENT_RESULT: String = "app.relay.sms.telephony.SENT_RESULT"
        const val ACTION_DELIVERY_RESULT: String = "app.relay.sms.telephony.DELIVERY_RESULT"
    }
}
