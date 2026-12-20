package app.relay.sms.data.db

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.PrimaryKey

/**
 * Phone Room schema, exactly `catalogs/data-model.md` DBR.*:
 * `markers`, `outbox`, `inbound_queue`, `uplink_queue`.
 * Column names are the frozen snake_case names from the catalog.
 */

/** `DBR.markers` — one row per message that has touched (or is about to touch) the radio. */
@Entity(tableName = "markers")
data class MarkerEntity(
    @PrimaryKey
    @ColumnInfo(name = "message_id")
    val messageId: String,
    /** [app.relay.sms.core.MarkerState] wire value. */
    @ColumnInfo(name = "state")
    val state: String,
    /** [app.relay.sms.core.SubscriptionRef] wire value. */
    @ColumnInfo(name = "sub_ref")
    val subRef: String,
    @ColumnInfo(name = "updated_at")
    val updatedAt: Long,
)

/** `DBR.outbox` — claimed messages awaiting radio dispatch. */
@Entity(tableName = "outbox")
data class OutboxEntity(
    @PrimaryKey
    @ColumnInfo(name = "message_id")
    val messageId: String,
    @ColumnInfo(name = "payload_json")
    val payloadJson: String,
    @ColumnInfo(name = "claimed_at")
    val claimedAt: Long,
)

/** `DBR.inbound_queue` — received SMS awaiting upload; `dedupe_key` is the PK (IGNORE on dup). */
@Entity(tableName = "inbound_queue")
data class InboundQueueEntity(
    @PrimaryKey
    @ColumnInfo(name = "dedupe_key")
    val dedupeKey: String,
    @ColumnInfo(name = "payload_json")
    val payloadJson: String,
    @ColumnInfo(name = "attempts")
    val attempts: Int = 0,
    @ColumnInfo(name = "next_at")
    val nextAt: Long,
)

/** `DBR.uplink_queue` — device reports awaiting upload, drained in (next_at, id) order. */
@Entity(tableName = "uplink_queue")
data class UplinkQueueEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0,
    /** [app.relay.sms.core.UplinkKind] wire value. */
    @ColumnInfo(name = "kind")
    val kind: String,
    @ColumnInfo(name = "payload_json")
    val payloadJson: String,
    @ColumnInfo(name = "attempts")
    val attempts: Int = 0,
    @ColumnInfo(name = "next_at")
    val nextAt: Long,
)
