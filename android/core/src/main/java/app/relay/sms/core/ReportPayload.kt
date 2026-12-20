package app.relay.sms.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** One part of a device report: [result] is `"ok"` or a canonical wire error token. */
@Serializable
data class ReportPart(
    @SerialName("index") val index: Int,
    @SerialName("result") val result: String,
)

/**
 * Phone-local uplink report payload stored as JSON in `DBR.uplink_queue`
 * (serialized via kotlinx.serialization). It mirrors the wire
 * `API.device-report` body (`{event, parts:[{index,result}], at}` plus the
 * Round-2 `part_count`) and adds `message_id`; the M4 uploader translates it
 * to the server envelope ([ReportMessageRequest], id in the URL path).
 * [messageId] defaults to empty so the exact wire body (golden
 * `report.request.json`, no `message_id`) also decodes into this type.
 * [event] is a [UplinkKind.wire] value.
 */
@Serializable
data class ReportPayload(
    @SerialName("message_id") val messageId: String = "",
    @SerialName("event") val event: String,
    @SerialName("part_count") val partCount: Int,
    @SerialName("parts") val parts: List<ReportPart> = emptyList(),
    @SerialName("at") val at: Long,
    /**
     * Phone-local origin dimension (`sent`|`delivered`), set at enqueue by
     * `:telephony` so a delivery-origin failure row (stored as
     * `event=failed`) can be told apart from a sent-dimension failure.
     * The server maps wire `failed` onto the sent dimension, so the
     * drainer forwards delivery-origin failures as wire `delivered`
     * (terminal error in the delivered dimension -> `failed` server-side).
     * Never sent on the wire (`ReportMessageRequest` drops it); null on
     * rows queued before this field existed (legacy = sent dimension,
     * except explicit `delivered` events).
     */
    @SerialName("dimension") val dimension: String? = null,
)

/** Report origin dimensions (phone-local; see [ReportPayload.dimension]). */
object ReportDimensions {
    const val SENT: String = "sent"
    const val DELIVERED: String = "delivered"

    /** Effective dimension of a stored payload (legacy nulls -> sent, except `delivered` events). */
    fun of(payload: ReportPayload): String =
        payload.dimension ?: if (payload.event == DELIVERED) DELIVERED else SENT

    /**
     * Wire event for a stored payload: a delivery-origin failure
     * (`event=failed`, `dimension=delivered`) must go out as `delivered`
     * so the server fails it via the delivered dimension instead of the
     * sent dimension (where an already-ok sent part would first-wins
     * drop the terminal error and stick the message at `sent`).
     */
    fun wireEvent(payload: ReportPayload): String =
        if (payload.event == "failed" && payload.dimension == DELIVERED) DELIVERED else payload.event
}
