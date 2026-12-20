package app.relay.sms.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Phone-local inbound payload stored as JSON in `DBR.inbound_queue`. It
 * mirrors the wire `API.device-inbound` body
 * `{dedupe_key, from, body, received_at, subscription_ref}` (catalogs/wire.md);
 * the M4 uploader posts it verbatim. [receivedAt] is epoch-ms (carrier
 * timestamp); [dedupeKey] is computed at carrier-seconds precision (see
 * `:telephony` InboundParser) so duplicate SMS_RECEIVED broadcasts collapse
 * to one queue row.
 */
@Serializable
data class InboundPayload(
    @SerialName("dedupe_key") val dedupeKey: String,
    @SerialName("from") val from: String,
    @SerialName("body") val body: String,
    @SerialName("received_at") val receivedAt: Long,
    // Optional on the wire (server `subscriptionRefSchema.optional()`): null
    // is omitted on encode and decodes to null when absent.
    @SerialName("subscription_ref") val subscriptionRef: String? = null,
)
