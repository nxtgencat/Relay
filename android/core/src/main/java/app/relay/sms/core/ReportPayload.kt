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
)
