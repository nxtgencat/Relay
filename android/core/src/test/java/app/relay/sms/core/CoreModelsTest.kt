package app.relay.sms.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreModelsTest {
    @Test
    fun msgState_wireValuesMatchServerStates() {
        assertEquals(
            listOf(
                "pending", "claimed", "sending", "sent", "delivered",
                "failed", "unknown", "expired", "cancelled",
            ),
            MsgState.entries.map { it.wire },
        )
        assertEquals(MsgState.SENDING, MsgState.fromWire("sending"))
        assertNull(MsgState.fromWire("nope"))
        assertNull(MsgState.fromWire(null))
    }

    @Test
    fun markerState_wireValuesMatchFreeze() {
        assertEquals(
            listOf("attempted", "sent", "delivered", "failed", "reset"),
            MarkerState.entries.map { it.wire },
        )
        assertEquals(MarkerState.ATTEMPTED, MarkerState.fromWire("attempted"))
    }

    @Test
    fun subscriptionRef_wireRoundTrip() {
        assertEquals("default", SubscriptionRef.Default.wire)
        assertEquals(SubscriptionRef.Default, SubscriptionRef.parse("default"))
        assertEquals("slot:2", SubscriptionRef.Slot(2).wire)
        assertEquals(SubscriptionRef.Slot(2), SubscriptionRef.parse("slot:2"))
        assertEquals("sub:7", SubscriptionRef.Sub(7).wire)
        assertEquals(SubscriptionRef.Sub(7), SubscriptionRef.parse("sub:7"))
        assertEquals("slot:0", SubscriptionRef.parse("slot:0")?.wire)
    }

    @Test
    fun subscriptionRef_invalidWireParsesToNull() {
        assertNull(SubscriptionRef.parse(null))
        assertNull(SubscriptionRef.parse(""))
        assertNull(SubscriptionRef.parse("SLOT:1"))
        assertNull(SubscriptionRef.parse("slot:9"))
        assertNull(SubscriptionRef.parse("slot:-1"))
        assertNull(SubscriptionRef.parse("slot:x"))
        assertNull(SubscriptionRef.parse("sub:-1"))
        assertNull(SubscriptionRef.parse("unknown"))
    }

    @Test
    fun uplinkKind_wireValuesMatchFreeze() {
        assertEquals(
            listOf("radio_started", "sent", "delivered", "failed", "duplicate_skip"),
            UplinkKind.entries.map { it.wire },
        )
        assertEquals(UplinkKind.DUPLICATE_SKIP, UplinkKind.fromWire("duplicate_skip"))
        assertNull(UplinkKind.fromWire("start"))
    }

    @Test
    fun wireErrorCodes_exactUpperSnakeTokens() {
        assertEquals("GENERIC_FAILURE", WireErrorCodes.GENERIC_FAILURE)
        assertEquals("RADIO_OFF", WireErrorCodes.RADIO_OFF)
        assertEquals("NO_SERVICE", WireErrorCodes.NO_SERVICE)
        assertEquals("NULL_PDU", WireErrorCodes.NULL_PDU)
        assertEquals("LIMIT_EXCEEDED", WireErrorCodes.LIMIT_EXCEEDED)
        assertEquals("FDN_NOT_ALLOWED", WireErrorCodes.FDN_NOT_ALLOWED)
        assertEquals("SHORT_CODE_NOT_ALLOWED", WireErrorCodes.SHORT_CODE_NOT_ALLOWED)
        assertEquals("SHORT_CODE_NEVER_ALLOWED", WireErrorCodes.SHORT_CODE_NEVER_ALLOWED)
        assertEquals("RADIO_UNKNOWN", WireErrorCodes.RADIO_UNKNOWN)
        assertEquals("RADIO_EXCEPTION", WireErrorCodes.RADIO_EXCEPTION)
        assertEquals("PERMISSION_DENIED", WireErrorCodes.PERMISSION_DENIED)
        assertEquals("INVALID_DESTINATION", WireErrorCodes.INVALID_DESTINATION)
        assertEquals("NO_SIM", WireErrorCodes.NO_SIM)
        assertEquals("ABORTED_LOCAL", WireErrorCodes.ABORTED_LOCAL)
        assertTrue(WireErrorCodes.ALL.containsAll(listOf(WireErrorCodes.RADIO_OFF, WireErrorCodes.NO_SIM)))
    }
}
