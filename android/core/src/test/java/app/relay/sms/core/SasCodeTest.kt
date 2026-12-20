package app.relay.sms.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SasCodeTest {

    /** Frozen wire.md vector: secret=test-secret-for-sas-vector, pairing_id=pair_test_123. */
    @Test
    fun computeSasCode_matchesFrozenWireVector() {
        assertEquals("334709", computeSasCode("test-secret-for-sas-vector", "pair_test_123"))
    }

    @Test
    fun computeSasCode_isSixDigits() {
        val code = computeSasCode("another-secret", "pair_xyz")
        assertEquals(6, code.length)
        assertTrue(code.all { it.isDigit() })
    }

    @Test
    fun parsePairingPayload_validQrPayload() {
        val parsed = parsePairingPayload(
            "relay://pair?v=1&server=https%3A%2F%2Frelay.example%3A8443&pairing_id=pair_test_123&secret=test-secret",
        )
        assertNotNull(parsed)
        assertEquals("https://relay.example:8443", parsed!!.serverUrl)
        assertEquals("pair_test_123", parsed.pairingId)
        assertEquals("test-secret", parsed.secret)
        // Secret must never leak via toString (logging safety).
        assertTrue(!parsed.toString().contains("test-secret"))
    }

    @Test
    fun parsePairingPayload_rejectsBadInputs() {
        assertNull(parsePairingPayload(null))
        assertNull(parsePairingPayload(""))
        assertNull(parsePairingPayload("https://relay.example/pair?v=1"))
        assertNull(parsePairingPayload("relay://pair?v=2&server=https%3A%2F%2Fx&pairing_id=p&secret=s"))
        assertNull(parsePairingPayload("relay://pair?v=1&pairing_id=p&secret=s"))
        assertNull(parsePairingPayload("relay://pair?v=1&server=https%3A%2F%2Fx&secret=s"))
        assertNull(parsePairingPayload("relay://pair?v=1&server=https%3A%2F%2Fx&pairing_id=p"))
        assertNull(parsePairingPayload("relay://pair?v=1&server=&pairing_id=p&secret=s"))
    }
}
