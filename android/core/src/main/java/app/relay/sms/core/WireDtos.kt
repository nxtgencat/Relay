package app.relay.sms.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Shared wire [Json] for phone<->server DTOs: unknown server fields are
 * ignored (forward compatibility), defaults keep their kotlinx meaning —
 * properties at their default are omitted on encode (so optional request
 * fields absent from the call stay absent and pass the server's strict
 * zod objects), while required nullable response fields (e.g. [MessageDto]
 * `device_id: null`) always encode.
 */
object WireJson {
    val json: Json = Json { ignoreUnknownKeys = true }
}

/**
 * Exact mirror of server `MessageDto` (`server/src/protocol/schemas.ts`,
 * wire.md "Message DTO (frozen fields)"). All fields are required on the
 * wire except `body_hash` (present only after body scrub). `direction` and
 * `state` stay plain strings so an unknown server value never crashes the
 * phone decoder.
 */
@Serializable
data class MessageDto(
    @SerialName("id") val id: String,
    @SerialName("account_id") val accountId: String,
    @SerialName("device_id") val deviceId: String?,
    @SerialName("direction") val direction: String,
    @SerialName("to") val to: String?,
    @SerialName("from") val from: String?,
    @SerialName("state") val state: String,
    @SerialName("subscription_ref") val subscriptionRef: String?,
    @SerialName("client_ref") val clientRef: String?,
    @SerialName("scheduled_at") val scheduledAt: Long,
    @SerialName("expires_at") val expiresAt: Long,
    @SerialName("attempts") val attempts: Int,
    @SerialName("error_code") val errorCode: String?,
    @SerialName("sent_at") val sentAt: Long?,
    @SerialName("delivered_at") val deliveredAt: Long?,
    @SerialName("received_at") val receivedAt: Long?,
    @SerialName("created_at") val createdAt: Long,
    @SerialName("updated_at") val updatedAt: Long,
    @SerialName("body") val body: String?,
    @SerialName("body_hash") val bodyHash: String? = null,
)

/** One SIM entry: heartbeat `sims[]` and pairing device-info share this shape. */
@Serializable
data class Sim(
    @SerialName("slot") val slot: Int,
    @SerialName("sub_id") val subId: Int,
    @SerialName("carrier") val carrier: String? = null,
    @SerialName("number_last4") val numberLast4: String? = null,
)

/** `API.device-heartbeat` request body. */
@Serializable
data class HeartbeatPayload(
    @SerialName("battery") val battery: Int,
    @SerialName("sims") val sims: List<Sim>,
    @SerialName("app_version") val appVersion: String,
)

/** `API.device-heartbeat` response body (device-config push). */
@Serializable
data class HeartbeatResponse(
    @SerialName("server_time") val serverTime: Long,
    @SerialName("heartbeat_interval_s") val heartbeatIntervalS: Int,
    @SerialName("sms_per_minute") val smsPerMinute: Int,
)

/**
 * Exact wire `API.device-report` request body. The phone-local stored form
 * is [ReportPayload] (adds `message_id` for the uplink queue); the client
 * maps it to this shape — the id travels in the URL path, never the body.
 */
@Serializable
data class ReportMessageRequest(
    @SerialName("event") val event: String,
    @SerialName("parts") val parts: List<ReportPart>,
    @SerialName("part_count") val partCount: Int,
    @SerialName("at") val at: Long,
) {
    companion object {
        fun fromLocal(payload: ReportPayload): ReportMessageRequest = ReportMessageRequest(
            event = payload.event,
            parts = payload.parts,
            partCount = payload.partCount,
            at = payload.at,
        )
    }
}

/** `API.device-report` response body. */
@Serializable
data class ReportResponse(
    @SerialName("message") val message: MessageDto,
    @SerialName("deduplicated") val deduplicated: Boolean? = null,
)

/** `API.device-claim` request body. */
@Serializable
data class ClaimRequest(
    @SerialName("max") val max: Int? = null,
)

/** `API.device-claim` response body; `retry_after_s` present on pacing-empty claims. */
@Serializable
data class ClaimResponse(
    @SerialName("messages") val messages: List<ClaimedMessage>,
    @SerialName("retry_after_s") val retryAfterS: Int? = null,
)

/** `API.device-inbound` response body (201 fresh, 200 deduplicated). */
@Serializable
data class InboundResponse(
    @SerialName("id") val id: String,
    @SerialName("deduplicated") val deduplicated: Boolean,
)

/**
 * `API.complete-pairing` step-1 request body (server `DeviceInfoRequest`).
 * Sent with the one-time pairing secret as Bearer credential.
 */
@Serializable
data class PairingCompleteRequest(
    @SerialName("device_name") val deviceName: String,
    @SerialName("model") val model: String? = null,
    @SerialName("android_version") val androidVersion: String? = null,
    @SerialName("app_version") val appVersion: String? = null,
    @SerialName("sims") val sims: List<Sim> = emptyList(),
)

/** `API.complete-pairing` step-1 response body: phone must display the SAS code next. */
@Serializable
data class PairingCompleteResponse(
    @SerialName("sas_required") val sasRequired: Boolean,
)

/** `API.sas-confirm` request body (step 2, pairing secret as Bearer again). */
@Serializable
data class SasConfirmRequest(
    @SerialName("code") val code: String,
)

/**
 * Credential-issuing response shared by `API.sas-confirm` (201) and device
 * credential rotation: `{device_id, credential}`.
 */
@Serializable
data class CredentialResponse(
    @SerialName("device_id") val deviceId: String,
    @SerialName("credential") val credential: String,
)

/** `API.send-message` request body (dashboard/API-key side; mirrored for wire completeness). */
@Serializable
data class SendMessageRequest(
    @SerialName("to") val to: String,
    @SerialName("body") val body: String,
    @SerialName("device_id") val deviceId: String? = null,
    @SerialName("subscription_ref") val subscriptionRef: String? = null,
    @SerialName("ttl_seconds") val ttlSeconds: Int? = null,
    @SerialName("client_ref") val clientRef: String? = null,
    @SerialName("scheduled_at") val scheduledAt: Long? = null,
)

/** `API.send-message` response body. */
@Serializable
data class SendMessageResponse(
    @SerialName("message") val message: MessageDto,
)
