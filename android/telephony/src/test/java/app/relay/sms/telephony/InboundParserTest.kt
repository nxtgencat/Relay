package app.relay.sms.telephony

import app.relay.sms.telephony.InboundParser.Part
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class InboundParserTest {
    private fun sha256Hex(input: String): String =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    @Test
    fun singlePart_fieldsAndDedupeKey() {
        val tsMillis = 1_700_000_000_123L
        val payload = InboundParser.parse(
            parts = listOf(Part("+15551234567", "hello")),
            subscriptionIndex = 1,
            timestampMillis = tsMillis,
        )!!

        assertEquals("+15551234567", payload.from)
        assertEquals("hello", payload.body)
        assertEquals(tsMillis, payload.receivedAt)
        assertEquals("slot:1", payload.subscriptionRef)
        val expected = sha256Hex("1|+15551234567|1700000000|hello|1")
        assertEquals(expected, payload.dedupeKey)
        assertEquals(64, payload.dedupeKey.length)
        // Canonical lowercase hex.
        assertTrue(payload.dedupeKey.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun dedupeKey_directMatchesWireFormula() {
        assertEquals(
            sha256Hex("-1|+15550001111|42|body text|3"),
            InboundParser.dedupeKey(-1, "+15550001111", 42L, "body text", 3),
        )
    }

    @Test
    fun missingSlotIndex_defaultsSubscriptionRef() {
        val payload = InboundParser.parse(
            parts = listOf(Part("+15551234567", "hi")),
            subscriptionIndex = -1,
            timestampMillis = 5_999L,
        )!!
        assertEquals("default", payload.subscriptionRef)
        // Seconds precision: 5999ms truncates to 5s for the dedupe key.
        assertEquals(sha256Hex("-1|+15551234567|5|hi|1"), payload.dedupeKey)
    }

    @Test
    fun multipart_concatInOrderAndPartCountInDedupe() {
        val payload = InboundParser.parse(
            parts = listOf(
                Part("+15551234567", "Hello, "),
                Part("+15551234567", "multi"),
                Part("+15551234567", "part world"),
            ),
            subscriptionIndex = 0,
            timestampMillis = 1_700_000_100_000L,
        )!!
        assertEquals("Hello, multipart world", payload.body)
        assertEquals(
            sha256Hex("0|+15551234567|1700000100|Hello, multipart world|3"),
            payload.dedupeKey,
        )
    }

    @Test
    fun emptyParts_returnsNull() {
        assertNull(InboundParser.parse(emptyList(), 0, 1_000L))
    }

    @Test
    fun nullOriginator_returnsNull() {
        assertNull(InboundParser.parse(listOf(Part(null, "hi")), 0, 1_000L))
        assertNull(InboundParser.parse(listOf(Part("  ", "hi")), 0, 1_000L))
    }

    @Test
    fun payloadJson_hasWireFieldNames() {
        val payload = InboundParser.parse(
            parts = listOf(Part("+15551234567", "hi")),
            subscriptionIndex = 2,
            timestampMillis = 1_700_000_000_000L,
        )!!
        val json = Json.encodeToString(payload)
        assertTrue("dedupe_key" in json)
        assertTrue("\"from\"" in json)
        assertTrue("\"body\"" in json)
        assertTrue("received_at" in json)
        assertTrue("subscription_ref" in json)
        assertTrue("slot:2" in json)
        // Round-trip.
        assertEquals(payload, Json.decodeFromString<app.relay.sms.core.InboundPayload>(json))
    }
}
