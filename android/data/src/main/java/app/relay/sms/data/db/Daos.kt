package app.relay.sms.data.db

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import kotlinx.coroutines.flow.Flow

/**
 * Marker DAO. All functions are `suspend` (Room3 requirement).
 *
 * [insertAttempted] uses INSERT OR IGNORE: it returns the new row id on a
 * fresh insert and `-1` when a row for the message already exists. Callers
 * (MarkerRepository) convert that to the Boolean "did we win the claim?"
 * contract — `true` = first attempt, `false` = duplicate, never touch radio.
 */
@Dao
interface MarkerDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAttempted(marker: MarkerEntity): Long

    @Query("SELECT * FROM markers WHERE message_id = :messageId")
    suspend fun findById(messageId: String): MarkerEntity?

    @Query("DELETE FROM markers WHERE message_id = :messageId")
    suspend fun deleteMarker(messageId: String): Int

    @Query(
        "UPDATE markers SET state = :state, updated_at = :updatedAt " +
            "WHERE message_id = :messageId",
    )
    suspend fun updateMarkerState(messageId: String, state: String, updatedAt: Long): Int
}

@Dao
interface OutboxDao {
    /** REPLACE so a re-claimed message refreshes its payload/claim time. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(entity: OutboxEntity): Long

    @Query("SELECT * FROM outbox ORDER BY claimed_at ASC, message_id ASC")
    suspend fun list(): List<OutboxEntity>

    @Query("SELECT * FROM outbox ORDER BY claimed_at ASC, message_id ASC LIMIT :limit")
    fun observe(limit: Int): Flow<List<OutboxEntity>>

    @Query("SELECT * FROM outbox WHERE message_id = :messageId")
    suspend fun findById(messageId: String): OutboxEntity?

    @Query("DELETE FROM outbox WHERE message_id = :messageId")
    suspend fun delete(messageId: String): Int
}

/**
 * Inbound queue DAO. [enqueueIgnore] relies on the `dedupe_key` PK with
 * INSERT OR IGNORE and returns `-1` for a duplicate broadcast (single row).
 */
@Dao
interface InboundDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun enqueueIgnore(entity: InboundQueueEntity): Long

    /** Due rows in (next_at, rowid) order (R-DATA-002). */
    @Query(
        "SELECT * FROM inbound_queue WHERE next_at <= :now " +
            "ORDER BY next_at ASC, rowid ASC LIMIT :limit",
    )
    suspend fun listDue(now: Long, limit: Int): List<InboundQueueEntity>

    @Query("SELECT * FROM inbound_queue ORDER BY next_at ASC, rowid ASC LIMIT :limit")
    fun observe(limit: Int): Flow<List<InboundQueueEntity>>

    @Query("DELETE FROM inbound_queue WHERE dedupe_key = :dedupeKey")
    suspend fun delete(dedupeKey: String): Int

    @Query("UPDATE inbound_queue SET attempts = attempts + 1, next_at = :nextAt WHERE dedupe_key = :dedupeKey")
    suspend fun incrementAttempts(dedupeKey: String, nextAt: Long): Int
}

/**
 * Uplink queue DAO. Drain order is `(next_at, id)` (R-DATA-002; `id` is the
 * AUTOINCREMENT alias of rowid). Ack-purge deletes exactly the listed ids —
 * the caller runs it in the same transaction pattern as the upload ack (M4).
 */
@Dao
interface UplinkDao {
    @Insert
    suspend fun enqueue(entity: UplinkQueueEntity): Long

    @Query(
        "SELECT * FROM uplink_queue WHERE next_at <= :now " +
            "ORDER BY next_at ASC, id ASC LIMIT :limit",
    )
    suspend fun listDue(now: Long, limit: Int): List<UplinkQueueEntity>

    /** All rows in insert order; the repository filters by message id (the
     *  id lives only inside the JSON payload, there is no message_id column). */
    @Query("SELECT * FROM uplink_queue ORDER BY id ASC")
    suspend fun listAll(): List<UplinkQueueEntity>

    @Query("SELECT * FROM uplink_queue ORDER BY id ASC LIMIT :limit")
    fun observe(limit: Int): Flow<List<UplinkQueueEntity>>

    @Query("DELETE FROM uplink_queue WHERE id IN (:ids)")
    suspend fun delete(ids: Collection<Long>): Int

    @Query("UPDATE uplink_queue SET attempts = attempts + 1, next_at = :nextAt WHERE id = :id")
    suspend fun incrementAttempts(id: Long, nextAt: Long): Int
}
