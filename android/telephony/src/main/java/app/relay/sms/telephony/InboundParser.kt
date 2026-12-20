package app.relay.sms.telephony

import app.relay.sms.core.InboundPayload
import java.security.MessageDigest

/**
 * Pure inbound-SMS parsing/dedupe logic (wire Android freeze, Round-3):
 * multipart parts are concatenated in arrival order, the sender is the
 * first part's originating address, and the dedupe key is
 * `hex SHA256("$sub|$addr|${tsSec}|$body|$partCount")` where `$sub` is the
 * subscription *slot index* extra (`-1` when absent) and `tsSec` is the
 * carrier timestamp (the first part's `SmsMessage.timestampMillis` —
 * SDK 37's stub has no `Telephony.Sms.Intents.getTimestampMillis`)
 * truncated to seconds. Extracted from the receiver so the logic is unit-testable
 * without constructing PDUs (Robolectric cannot faithfully build them);
 * [SmsReceivedReceiver] is thin glue over this object.
 */
object InboundParser {
    /** One SMS part: originating address + text (either may be null from the framework). */
    data class Part(val originatingAddress: String?, val body: String?)

    /**
     * Builds the [InboundPayload] for [parts] (already in concat order), or
     * null when there is nothing persistable (no parts, or a blank sender).
     */
    fun parse(
        parts: List<Part>,
        subscriptionIndex: Int,
        timestampMillis: Long,
    ): InboundPayload? {
        if (parts.isEmpty()) return null
        val from = parts.first().originatingAddress
        if (from.isNullOrBlank()) return null
        val body = parts.joinToString(separator = "") { it.body.orEmpty() }
        return InboundPayload(
            dedupeKey = dedupeKey(
                subscriptionIndex = subscriptionIndex,
                originatingAddress = from,
                timestampSeconds = timestampMillis / 1_000L,
                body = body,
                partCount = parts.size,
            ),
            from = from,
            body = body,
            receivedAt = timestampMillis,
            subscriptionRef = subscriptionRef(subscriptionIndex),
        )
    }

    /** Wire dedupe formula: hex SHA-256 of `sub|addr|tsSec|body|partCount`. */
    fun dedupeKey(
        subscriptionIndex: Int,
        originatingAddress: String,
        timestampSeconds: Long,
        body: String,
        partCount: Int,
    ): String {
        val material = "$subscriptionIndex|$originatingAddress|$timestampSeconds|$body|$partCount"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
        return digest.joinToString(separator = "") { "%02x".format(it) }
    }

    /** `"slot:N"` for a known slot index, `"default"` when the extra is absent (-1). */
    fun subscriptionRef(subscriptionIndex: Int): String =
        if (subscriptionIndex >= 0) "slot:$subscriptionIndex" else "default"
}
