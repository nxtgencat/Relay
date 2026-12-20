package app.relay.sms.connection.sync

import app.relay.sms.connection.net.ApiError
import app.relay.sms.connection.net.RelayApi
import app.relay.sms.core.ClaimedMessage
import app.relay.sms.core.ReportPayload
import app.relay.sms.core.UplinkKind
import app.relay.sms.core.WireJson
import app.relay.sms.data.db.OutboxRepository
import app.relay.sms.data.db.UplinkQueueRepository
import app.relay.sms.telephony.SendOutcome
import app.relay.sms.telephony.SmsSender
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString

/** Outcome of one claim+dispatch pass. */
sealed interface ClaimOutcome {
    data class Dispatched(val claimed: Int, val sent: Int) : ClaimOutcome
    data class Failed(val code: String) : ClaimOutcome
}

/**
 * Claim -> outbox -> radio dispatch (FIFO, sequential per message).
 *
 * Per claimed message, in order:
 * 1. Device-binding guard: a DTO whose `device_id` is present and differs
 *    from the local device id is skipped — logged `DEVICE_MISMATCH_SKIP`,
 *    never sent and never reported (server-side bug guard; the server
 *    enforces ownership, the phone re-checks). Pool messages
 *    (`device_id == null`) always proceed.
 * 2. `outbox.put` (REPLACE refreshes re-claims), so process death between
 *    claim and radio resumes from the outbox instead of re-claiming.
 * 3. `SmsSender.send` with the production hooks wired in `:app`
 *    (credential presence + expiry vs the injected clock). The sender
 *    writes its own `failed`/`duplicate_skip` uplink rows.
 * 4. On `RadioAttempted` only: enqueue the `radio_started` uplink row
 *    (no `:telephony` path writes this kind — the dispatcher owns it),
 *    then delete the outbox row, per the wire freeze "outbox delete
 *    after `radio_started` uplink queued". `Failed`/`NoSim`/
 *    `ExpiredAborted`/`DuplicateSkip` outcomes already queued their
 *    terminal uplink row inside the sender, so the outbox row is deleted
 *    too. `PausedRetryable`/`DroppedCredential` keep the outbox row for
 *    a later pass.
 *
 * [resumeOutbox] re-dispatches stranded outbox rows (process death after
 * claim, pause-gate holds) through the same per-message path; the marker
 * inside the sender makes any repeat radio attempt a `duplicate_skip`.
 * Undecodable outbox rows are logged and deleted (they can never decode
 * on a later pass either).
 *
 * A 401 from `claim` is rethrown for the engine's credential-wipe path;
 * other claim failures return [ClaimOutcome.Failed]. One bad message
 * never aborts the rest of the batch.
 */
class ClaimDispatcher(
    private val api: RelayApi,
    private val outboxRepository: OutboxRepository,
    private val uplinkQueueRepository: UplinkQueueRepository,
    private val smsSender: SmsSender,
    private val deviceIdProvider: suspend () -> String?,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val logger: (String) -> Unit = {},
) {
    /**
     * Epoch-ms (injected [clock] domain) before which claims are paused,
     * set from a claim response's `retry_after_s`. Zero = not blocked.
     */
    @Volatile
    var nextClaimAllowedAt: Long = 0L
        private set

    /** True while `now < nextClaimAllowedAt` (server pacing window active). */
    fun isClaimBlocked(now: Long = clock()): Boolean = now < nextClaimAllowedAt

    /** Re-dispatches stranded outbox rows; returns the radio-attempted count. */
    suspend fun resumeOutbox(): Int {
        val rows = outboxRepository.list()
        if (rows.isEmpty()) return 0
        val localDeviceId = deviceIdProvider()
        var sent = 0
        for (row in rows) {
            val dto = runCatching {
                WireJson.json.decodeFromString<ClaimedMessage>(row.payloadJson)
            }.getOrNull()
            if (dto == null) {
                logger("OUTBOX_PAYLOAD_UNDECODABLE id=${row.messageId}")
                outboxRepository.delete(row.messageId)
                continue
            }
            if (dispatchGuarded(dto, localDeviceId, alreadyInOutbox = true)) sent++
        }
        return sent
    }

    /** Claims up to [max] and dispatches each FIFO; early-returns while pacing-blocked. */
    suspend fun dispatchClaim(max: Int = DEFAULT_MAX): ClaimOutcome {
        if (isClaimBlocked()) {
            logger("claim_skipped code=retry_after_active")
            return ClaimOutcome.Dispatched(claimed = 0, sent = 0)
        }
        val response = try {
            api.claim(max)
        } catch (e: ApiError.Unauthorized401) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger("claim_failed code=${errorCodeOf(e)}")
            return ClaimOutcome.Failed(errorCodeOf(e))
        }
        response.retryAfterS?.let { retryAfterS ->
            nextClaimAllowedAt = clock() + retryAfterS.coerceAtLeast(0) * 1_000L
        }
        val messages = response.messages
        if (messages.isEmpty()) return ClaimOutcome.Dispatched(claimed = 0, sent = 0)

        val localDeviceId = deviceIdProvider()
        var sent = 0
        for (dto in messages) {
            if (dispatchGuarded(dto, localDeviceId, alreadyInOutbox = false)) sent++
        }
        return ClaimOutcome.Dispatched(claimed = messages.size, sent = sent)
    }

    /** One message, isolated: an unexpected throw keeps its outbox row and logs. */
    private suspend fun dispatchGuarded(
        dto: ClaimedMessage,
        localDeviceId: String?,
        alreadyInOutbox: Boolean,
    ): Boolean = try {
        dispatchOne(dto, localDeviceId, alreadyInOutbox)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger("dispatch_failed code=${errorCodeOf(e)}")
        false
    }

    private suspend fun dispatchOne(
        dto: ClaimedMessage,
        localDeviceId: String?,
        alreadyInOutbox: Boolean,
    ): Boolean {
        if (dto.deviceId != null && dto.deviceId != localDeviceId) {
            logger("DEVICE_MISMATCH_SKIP id=${dto.id}")
            if (alreadyInOutbox) outboxRepository.delete(dto.id)
            return false
        }

        if (!alreadyInOutbox) {
            outboxRepository.put(dto.id, WireJson.json.encodeToString(dto), clock())
        }

        val outcome = smsSender.send(dto)
        return when (outcome) {
            is SendOutcome.RadioAttempted -> {
                enqueueRadioStarted(dto.id, outcome.partCount)
                outboxRepository.delete(dto.id)
                true
            }
            is SendOutcome.Failed,
            SendOutcome.NoSim,
            SendOutcome.ExpiredAborted,
            SendOutcome.DuplicateSkip,
            // Callback outcomes are never returned by send(); if one ever
            // surfaces here its uplink row is already queued by the sender.
            is SendOutcome.SentRecorded,
            is SendOutcome.DeliveredRecorded,
            -> {
                outboxRepository.delete(dto.id)
                false
            }
            SendOutcome.PausedRetryable,
            SendOutcome.DroppedCredential,
            -> false
        }
    }

    private suspend fun enqueueRadioStarted(messageId: String, partCount: Int) {
        val at = clock()
        val payload = ReportPayload(
            messageId = messageId,
            event = UplinkKind.RADIO_STARTED.wire,
            partCount = partCount.coerceAtLeast(1),
            parts = emptyList(),
            at = at,
        )
        uplinkQueueRepository.enqueue(
            UplinkKind.RADIO_STARTED,
            WireJson.json.encodeToString(payload),
            nextAt = at,
        )
    }

    private companion object {
        const val DEFAULT_MAX: Int = 10
    }
}
