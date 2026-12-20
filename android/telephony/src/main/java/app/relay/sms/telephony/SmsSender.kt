package app.relay.sms.telephony

import android.app.Activity
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import app.relay.sms.core.ClaimedMessage
import app.relay.sms.core.MarkerState
import app.relay.sms.core.ReportDimensions
import app.relay.sms.core.ReportPart
import app.relay.sms.core.ReportPayload
import app.relay.sms.core.SubscriptionRef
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

    /** Delivery-result callback reported OK for one part. */
    data class DeliveredRecorded(val partCount: Int) : SendOutcome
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
 * 4. marker transaction FIRST (before resolution): an existing marker ->
 *    uplink `duplicate_skip`, radio untouched — even if the SIM has since
 *    vanished, a duplicate claim is never reclassified as `NO_SIM`;
 * 5. only a newly-marked message resolves its subscription ref:
 *    unresolvable (explicit slot/sub miss, or a `Default` ref with no valid
 *    default subscription — same treatment, there is no other SIM to fall
 *    back to) -> uplink failed `NO_SIM`, no radio;
 * 6. `divideMessage` + per-part explicit PendingIntents (unique
 *    `relay://sent/<msgId>/<part>/<partCount>` data URIs, FLAG_IMMUTABLE) -> radio;
 * 7. synchronous exceptions are mapped by [ErrorMap]: retryable resets the
 *    marker (row deleted so a re-claim can retry) and reports failed,
 *    terminal marks the marker `failed` and reports failed.
 *
 * Per-part async callbacks ([onSentResultPart]/[onDeliveryResultPart])
 * reset the marker ONLY when every part of that dimension has reported
 * retryable (prior uplink rows for the message are aggregated with the
 * current part, first result per index wins — the server's rule). A
 * complete ok/retryable mix or any terminal part is terminal handling
 * (marker `failed`); an incomplete retryable-only prefix leaves the
 * marker untouched awaiting the remaining parts.
 *
 * Pre-radio failures (steps 2/4/5) report the REAL divided part count:
 * `divide` is pure (no radio), so it runs before those reports and their
 * payloads carry `parts.size` parts (falling back to 1 if divide itself
 * throws). The radio `send` still happens only after the marker commits.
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
        //    Divide is pure, so the payload carries the real part count.
        if (hooks.isExpired(msg)) {
            enqueueFailed(msg, WireErrorCodes.ABORTED_LOCAL, partCount = dividePartCount(msg))
            return SendOutcome.ExpiredAborted
        }

        // 3. LIMIT_EXCEEDED pause: inert by design (see class doc).
        if (pauseGate.isPaused()) return SendOutcome.PausedRetryable

        // 4. Marker BEFORE resolution and BEFORE radio. An existing marker
        //    => duplicate_skip, never re-send and never NO_SIM — even if
        //    the SIM vanished after the first claim.
        if (!markerRepository.markRadioAttempted(msg.id, msg.subscriptionRef ?: SubscriptionRef.Default)) {
            enqueueReport(
                msg,
                UplinkKind.DUPLICATE_SKIP,
                parts = emptyList(),
                partCount = dividePartCount(msg),
            )
            return SendOutcome.DuplicateSkip
        }

        // 5. Newly marked: resolve ref. Explicit misses never fall back to
        //    the default SIM; a Default miss gets the identical NO_SIM
        //    terminal treatment.
        val subId = try {
            subscriptionResolver.resolve(msg.subscriptionRef ?: SubscriptionRef.Default)
        } catch (e: Exception) {
            null
        }
        if (subId == null) {
            markerRepository.setMarkerState(msg.id, MarkerState.FAILED)
            enqueueFailed(msg, WireErrorCodes.NO_SIM, partCount = dividePartCount(msg))
            return SendOutcome.NoSim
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
     * reset the marker, terminal codes set it `failed`, `LIMIT_EXCEEDED` trips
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
                dimension = ReportDimensions.SENT,
            )
            return SendOutcome.SentRecorded(partCount = count)
        }
        return failAfterRadio(msg, ErrorMap.mapSentResult(resultCode), partCount = count)
    }

    /**
     * Per-part sent-result callback used by the Task 4 receivers. The
     * PendingIntent only carries msgId + part (+ part count in the data
     * URI), never the claimed message, so this id-based entry point exists
     * alongside [onSentResult] (kept for the aggregated T3 tests): it
     * reports exactly one part — `Activity.RESULT_OK` records a `sent`
     * uplink part `"ok"` and marks the marker `sent`; any other code goes
     * through [ErrorMap.mapSentResult] with aggregated marker handling
     * (reset only once EVERY part reported retryable; terminal/mixed ->
     * marker `failed`; incomplete retryable prefix leaves the marker) and
     * `LIMIT_EXCEEDED` pause handling. The server aggregates parts by
     * index (wire Round-2), so per-part rows compose.
     */
    suspend fun onSentResultPart(
        messageId: String,
        part: Int,
        partCount: Int,
        resultCode: Int,
    ): SendOutcome {
        val count = partCount.coerceAtLeast(part + 1)
        if (resultCode == Activity.RESULT_OK) {
            markerRepository.setMarkerState(messageId, MarkerState.SENT)
            enqueueReportById(
                messageId,
                UplinkKind.SENT,
                parts = listOf(ReportPart(index = part, result = "ok")),
                partCount = count,
                dimension = ReportDimensions.SENT,
            )
            return SendOutcome.SentRecorded(partCount = count)
        }
        return failAfterRadioPerPartById(
            messageId = messageId,
            mapped = ErrorMap.mapSentResult(resultCode),
            partIndex = part,
            partCount = count,
            dimension = ReportDimensions.SENT,
        )
    }

    /**
     * Per-part delivery-result callback used by the Task 4 receivers.
     * `Activity.RESULT_OK` records a `delivered` uplink part `"ok"` and
     * marks the marker `delivered`; any other code reports `failed` with
     * the mapped [errorCode] extra when present, else terminal
     * `RADIO_UNKNOWN`. Callers must NOT pass delivery `RESULT_CANCELED`
     * here — the receiver ignores it (Round-3: dimension stays incomplete,
     * no row). Delivery extras (`pdu`) are never consulted.
     */
    suspend fun onDeliveryResultPart(
        messageId: String,
        part: Int,
        partCount: Int,
        resultCode: Int,
        errorCode: Int? = null,
    ): SendOutcome {
        val count = partCount.coerceAtLeast(part + 1)
        if (resultCode == Activity.RESULT_OK) {
            markerRepository.setMarkerState(messageId, MarkerState.DELIVERED)
            enqueueReportById(
                messageId,
                UplinkKind.DELIVERED,
                parts = listOf(ReportPart(index = part, result = "ok")),
                partCount = count,
                dimension = ReportDimensions.DELIVERED,
            )
            return SendOutcome.DeliveredRecorded(partCount = count)
        }
        val mapped = errorCode?.let { ErrorMap.mapSentResult(it) }
            ?: MappedError(WireErrorCodes.RADIO_UNKNOWN, retryable = false)
        return failAfterRadioPerPartById(
            messageId = messageId,
            mapped = mapped,
            partIndex = part,
            partCount = count,
            dimension = ReportDimensions.DELIVERED,
        )
    }

    /** Shared failure tail: pause trip, retryable marker reset, failed uplink. */
    private suspend fun failAfterRadio(
        msg: ClaimedMessage,
        mapped: MappedError,
        partCount: Int,
    ): SendOutcome.Failed {
        val count = partCount.coerceAtLeast(1)
        return failAfterRadioById(
            msg.id,
            mapped,
            partIndices = (0 until count).toList(),
            partCount = count,
        )
    }

    /** Id-based failure tail for the aggregated (all-parts-at-once) paths. */
    private suspend fun failAfterRadioById(
        messageId: String,
        mapped: MappedError,
        partIndices: List<Int>,
        partCount: Int,
    ): SendOutcome.Failed {
        if (mapped.pauseRequired) pauseGate.trip()
        if (mapped.retryable) {
            markerRepository.resetMarker(messageId)
        } else {
            markerRepository.setMarkerState(messageId, MarkerState.FAILED)
        }
        val failedParts = partIndices.map { index -> ReportPart(index = index, result = mapped.code) }
        enqueueReportById(
            messageId, UplinkKind.FAILED, parts = failedParts, partCount = partCount,
            dimension = ReportDimensions.SENT,
        )
        return SendOutcome.Failed(mapped)
    }

    /**
     * Per-part async failure tail (sent/delivery callbacks). The marker is
     * reset ONLY when every part of this dimension has reported retryable
     * (wire Round-2/Round-3): prior uplink rows for the message in this
     * dimension are aggregated with the current part BEFORE the current row
     * is enqueued, first result per part index wins (the server's
     * duplicate rule). Any terminal part, or a complete mix containing
     * `ok`/retryable parts, is terminal handling (marker `failed`); an
     * incomplete prefix of only ok/retryable parts leaves the marker as-is.
     */
    private suspend fun failAfterRadioPerPartById(
        messageId: String,
        mapped: MappedError,
        partIndex: Int,
        partCount: Int,
        dimension: String,
    ): SendOutcome.Failed {
        val count = partCount.coerceAtLeast(partIndex + 1)
        if (mapped.pauseRequired) pauseGate.trip()

        val aggregated = priorPartResults(messageId, dimension).toMutableMap()
        aggregated.putIfAbsent(partIndex, mapped.code)
        val reported = (0 until count).mapNotNull { aggregated[it] }
        val complete = reported.size == count
        val allRetryable = complete && reported.all { it in WireErrorCodes.RETRYABLE }
        val anyTerminal = reported.any { it != OK_RESULT && it !in WireErrorCodes.RETRYABLE }
        when {
            allRetryable -> markerRepository.resetMarker(messageId)
            anyTerminal || complete -> markerRepository.setMarkerState(messageId, MarkerState.FAILED)
            else -> Unit // incomplete ok/retryable prefix: await remaining parts
        }

        enqueueReportById(
            messageId,
            UplinkKind.FAILED,
            parts = listOf(ReportPart(index = partIndex, result = mapped.code)),
            partCount = count,
            dimension = dimension,
        )
        return SendOutcome.Failed(mapped)
    }

    /** Prior per-part results for [messageId] within one report [dimension]. */
    private suspend fun priorPartResults(
        messageId: String,
        dimension: String,
    ): Map<Int, String> {
        val results = LinkedHashMap<Int, String>()
        for (row in uplinkQueueRepository.forMessage(messageId)) {
            val payload = runCatching {
                json.decodeFromString<ReportPayload>(row.payloadJson)
            }.getOrNull() ?: continue
            if (ReportDimensions.of(payload) != dimension) continue
            for (part in payload.parts) {
                results.putIfAbsent(part.index, part.result)
            }
        }
        return results
    }

    /**
     * Pure pre-radio divide used only to size pre-radio report payloads
     * truthfully. Never touches the radio `send`; a divide failure falls
     * back to a single-part payload rather than masking the real report.
     */
    private fun dividePartCount(msg: ClaimedMessage): Int = try {
        radioGateway.divide(msg.body).size.coerceAtLeast(1)
    } catch (e: Exception) {
        1
    }

    private suspend fun enqueueFailed(msg: ClaimedMessage, code: String, partCount: Int) {
        val count = partCount.coerceAtLeast(1)
        enqueueReport(
            msg,
            UplinkKind.FAILED,
            parts = List(count) { index -> ReportPart(index = index, result = code) },
            partCount = count,
            dimension = ReportDimensions.SENT,
        )
    }

    private suspend fun enqueueReport(
        msg: ClaimedMessage,
        kind: UplinkKind,
        parts: List<ReportPart>,
        partCount: Int,
        dimension: String? = null,
    ) = enqueueReportById(msg.id, kind, parts, partCount, dimension)

    private suspend fun enqueueReportById(
        messageId: String,
        kind: UplinkKind,
        parts: List<ReportPart>,
        partCount: Int,
        dimension: String? = null,
    ) {
        val at = clock()
        val payload = ReportPayload(
            messageId = messageId,
            event = kind.wire,
            partCount = partCount,
            parts = parts,
            at = at,
            dimension = dimension,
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
            // Third segment is the total part count (Task 4): per-part callbacks
            // otherwise cannot report a truthful ReportPayload.part_count
            // process-death-safely. Receivers also accept the legacy
            // two-segment form (falls back to a derived lower bound).
            data = Uri.parse("relay://$kind/${msg.id}/$part/$partCount")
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
        const val OK_RESULT: String = "ok"

        // Aggregation dimensions are carried explicitly on each stored
        // payload (`dimension` field): sent callbacks aggregate against
        // ReportDimensions.SENT rows, delivery callbacks against
        // DELIVERED rows — including the delivery-origin FAILED rows the
        // drainer forwards as wire `delivered`.
    }
}
