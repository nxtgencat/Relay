package app.relay.sms.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** Wire-string serializer for [SubscriptionRef] (`default|slot:<n>|sub:<id>`). */
object SubscriptionRefSerializer : KSerializer<SubscriptionRef> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("app.relay.sms.core.SubscriptionRef", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: SubscriptionRef) {
        encoder.encodeString(value.wire)
    }

    override fun deserialize(decoder: Decoder): SubscriptionRef =
        SubscriptionRef.parse(decoder.decodeString())
            ?: throw SerializationException("invalid subscription_ref wire value")
}

/**
 * Wire mirror of server `ClaimedMessageDto` (MessageDto minus account fields;
 * `server/src/protocol/schemas.ts`). `to`/`body` stay non-null here because a
 * claimed message is by construction a pending outbound message carrying a
 * destination and body (scrubbed/null-body rows are never claimed); the exact
 * nullable shape lives on [MessageDto]. New fields carry defaults so M3
 * phone-local constructions (id/to/body/subscriptionRef/expiresAt) and older
 * stored JSON keep decoding. [expiresAt] is epoch-ms.
 */
@Serializable
data class ClaimedMessage(
    @SerialName("id") val id: String,
    @SerialName("to") val to: String,
    @SerialName("body") val body: String,
    @SerialName("subscription_ref")
    @Serializable(with = SubscriptionRefSerializer::class)
    val subscriptionRef: SubscriptionRef? = SubscriptionRef.Default,
    @SerialName("expires_at") val expiresAt: Long,
    @SerialName("device_id") val deviceId: String? = null,
    @SerialName("direction") val direction: String = "out",
    @SerialName("from") val from: String? = null,
    @SerialName("state") val state: String = "pending",
    @SerialName("client_ref") val clientRef: String? = null,
    @SerialName("scheduled_at") val scheduledAt: Long = 0,
    @SerialName("attempts") val attempts: Int = 0,
    @SerialName("error_code") val errorCode: String? = null,
    @SerialName("sent_at") val sentAt: Long? = null,
    @SerialName("delivered_at") val deliveredAt: Long? = null,
    @SerialName("received_at") val receivedAt: Long? = null,
    @SerialName("created_at") val createdAt: Long = 0,
    @SerialName("updated_at") val updatedAt: Long = 0,
    @SerialName("body_hash") val bodyHash: String? = null,
) {
    init {
        require(id.isNotBlank()) { "message id must not be blank" }
        require(to.isNotBlank()) { "destination must not be blank" }
    }
}
