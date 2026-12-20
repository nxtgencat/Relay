package app.relay.sms.data.db

import androidx.room3.withWriteTransaction
import app.relay.sms.core.MarkerState
import app.relay.sms.core.ReportPayload
import app.relay.sms.core.SubscriptionRef
import app.relay.sms.core.UplinkKind
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json

/**
 * Marker writes (R-DATA-001: the marker transaction commits BEFORE any
 * radio call; the sender must not touch the radio when this returns false).
 *
 * Reset semantics (deliberate choice, documented per plan Task 3):
 * [resetMarker] DELETES the row instead of leaving a `state = "reset"` row.
 * The wire freeze says the phone "deletes marker on issuing" a retryable
 * failed report (server requeues), and Task 3's retryable path is
 * "delete marker row so re-claim can retry". A leftover `reset` row would
 * make the next [markRadioAttempted] return false forever and block the
 * retry. [MarkerState.RESET] stays in the vocabulary for completeness and
 * [setMarkerState] can still record it if a future flow needs the audit row.
 */
class MarkerRepository(
    private val database: RelayDatabase,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    /**
     * Atomically claims the radio attempt for [messageId].
     * Returns true if this call inserted the `attempted` marker (caller may
     * proceed to radio), false if a marker already existed (duplicate skip —
     * caller must NOT touch the radio).
     */
    suspend fun markRadioAttempted(messageId: String, subRef: SubscriptionRef): Boolean =
        database.withWriteTransaction {
            database.markerDao()
                .insertAttempted(
                    MarkerEntity(
                        messageId = messageId,
                        state = MarkerState.ATTEMPTED.wire,
                        subRef = subRef.wire,
                        updatedAt = clock(),
                    ),
                ) != -1L
        }

    /** Retryable-path reset: deletes the marker row so a re-claim can attempt again. */
    suspend fun resetMarker(messageId: String): Boolean =
        database.withWriteTransaction {
            database.markerDao().deleteMarker(messageId) > 0
        }

    /** Records a terminal/reported state (`sent|delivered|failed`) on an existing marker. */
    suspend fun setMarkerState(
        messageId: String,
        state: MarkerState,
        updatedAt: Long = clock(),
    ): Boolean =
        database.withWriteTransaction {
            database.markerDao().updateMarkerState(messageId, state.wire, updatedAt) > 0
        }

    suspend fun get(messageId: String): MarkerEntity? = database.markerDao().findById(messageId)
}

/** Claimed messages awaiting radio (claim → outbox insert → dispatch → delete). */
class OutboxRepository(
    private val database: RelayDatabase,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    suspend fun put(messageId: String, payloadJson: String, claimedAt: Long): Long =
        database.outboxDao().put(
            OutboxEntity(messageId = messageId, payloadJson = payloadJson, claimedAt = claimedAt),
        )

    /** Convenience overload stamping `claimedAt` from the wall clock (tests pass explicit times). */
    suspend fun put(messageId: String, payloadJson: String): Long = put(messageId, payloadJson, clock())

    suspend fun list(): List<OutboxEntity> = database.outboxDao().list()

    /** Live rows for the log screen (M4 T4), oldest first, capped. */
    fun observe(limit: Int = DEFAULT_LIMIT): Flow<List<OutboxEntity>> =
        database.outboxDao().observe(limit)

    suspend fun delete(messageId: String): Boolean = database.outboxDao().delete(messageId) > 0

    private companion object {
        const val DEFAULT_LIMIT: Int = 100
    }
}

/** Durable inbound SMS awaiting upload; deduped on `dedupe_key`. */
class InboundQueueRepository(
    private val database: RelayDatabase,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    /**
     * Enqueues [payloadJson] under [dedupeKey]; returns false (keep the
     * existing single row) if that key is already queued.
     */
    suspend fun enqueue(dedupeKey: String, payloadJson: String, nextAt: Long = clock()): Boolean =
        database.withWriteTransaction {
            database.inboundDao()
                .enqueueIgnore(
                    InboundQueueEntity(
                        dedupeKey = dedupeKey,
                        payloadJson = payloadJson,
                        attempts = 0,
                        nextAt = nextAt,
                    ),
                ) != -1L
        }

    suspend fun due(now: Long, limit: Int): List<InboundQueueEntity> =
        database.inboundDao().listDue(now, limit)

    /** Live rows for the log screen (M4 T4), capped. */
    fun observe(limit: Int = DEFAULT_LIMIT): Flow<List<InboundQueueEntity>> =
        database.inboundDao().observe(limit)

    suspend fun delete(dedupeKey: String): Boolean =
        database.inboundDao().delete(dedupeKey) > 0

    /** Failure backoff: bumps attempts and reschedules [dedupeKey] to [nextAt]. */
    suspend fun bump(dedupeKey: String, nextAt: Long): Boolean =
        database.inboundDao().incrementAttempts(dedupeKey, nextAt) > 0

    private companion object {
        const val DEFAULT_LIMIT: Int = 100
    }
}

/** Durable device reports (uplink) awaiting upload, in (next_at, id) drain order. */
class UplinkQueueRepository(
    private val database: RelayDatabase,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    suspend fun enqueue(kind: UplinkKind, payloadJson: String, nextAt: Long = clock()): Long =
        database.uplinkDao().enqueue(
            UplinkQueueEntity(
                kind = kind.wire,
                payloadJson = payloadJson,
                attempts = 0,
                nextAt = nextAt,
            ),
        )

    suspend fun due(now: Long = clock(), limit: Int = DEFAULT_LIMIT): List<UplinkQueueEntity> =
        database.uplinkDao().listDue(now, limit)

    /**
     * All queued reports for one message, in insert order. There is no
     * `message_id` column (frozen schema), so rows are decoded and filtered
     * by the payload's `message_id`; undecodable rows never match. Used by
     * the sender's per-part aggregation (retryable marker reset only when
     * every part of the dimension reported retryable).
     */
    suspend fun forMessage(messageId: String): List<UplinkQueueEntity> =
        database.uplinkDao().listAll().filter { row ->
            runCatching { reportJson.decodeFromString<ReportPayload>(row.payloadJson) }
                .getOrNull()?.messageId == messageId
        }

    /** All queued reports in insert order, regardless of `next_at`. */
    suspend fun listAll(): List<UplinkQueueEntity> = database.uplinkDao().listAll()

    /** Live rows for the log screen (M4 T4), capped. */
    fun observe(limit: Int = DEFAULT_LIMIT): Flow<List<UplinkQueueEntity>> =
        database.uplinkDao().observe(limit)

    /** Ack-purge: deletes exactly [ids] (no-op for an empty list). */
    suspend fun ack(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        database.withWriteTransaction {
            database.uplinkDao().delete(ids)
        }
    }

    /** Failure backoff: bumps attempts and reschedules [id] to [nextAt]. */
    suspend fun bump(id: Long, nextAt: Long): Boolean =
        database.uplinkDao().incrementAttempts(id, nextAt) > 0

    private companion object {
        const val DEFAULT_LIMIT: Int = 100
        val reportJson = Json { ignoreUnknownKeys = true }
    }
}
