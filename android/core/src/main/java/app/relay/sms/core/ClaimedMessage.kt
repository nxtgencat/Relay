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
 * Minimal claimed-message DTO the phone sender needs (wire `API.device-claim`
 * shape, reduced to the fields dispatch uses in M3). [expiresAt] is epoch-ms.
 */
@Serializable
data class ClaimedMessage(
    @SerialName("id") val id: String,
    @SerialName("to") val to: String,
    @SerialName("body") val body: String,
    @SerialName("subscription_ref")
    @Serializable(with = SubscriptionRefSerializer::class)
    val subscriptionRef: SubscriptionRef = SubscriptionRef.Default,
    @SerialName("expires_at") val expiresAt: Long,
) {
    init {
        require(id.isNotBlank()) { "message id must not be blank" }
        require(to.isNotBlank()) { "destination must not be blank" }
    }
}
