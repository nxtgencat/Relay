package app.relay.sms.telephony

import android.telephony.SmsManager
import app.relay.sms.core.WireErrorCodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorMapTest {
    @Test
    fun sentResult_genericFailureTerminal() {
        val mapped = ErrorMap.mapSentResult(SmsManager.RESULT_ERROR_GENERIC_FAILURE)
        assertEquals(WireErrorCodes.GENERIC_FAILURE, mapped.code)
        assertFalse(mapped.retryable)
        assertFalse(mapped.pauseRequired)
    }

    @Test
    fun sentResult_radioOffRetryable() {
        val mapped = ErrorMap.mapSentResult(SmsManager.RESULT_ERROR_RADIO_OFF)
        assertEquals(WireErrorCodes.RADIO_OFF, mapped.code)
        assertTrue(mapped.retryable)
    }

    @Test
    fun sentResult_noServiceRetryable() {
        val mapped = ErrorMap.mapSentResult(SmsManager.RESULT_ERROR_NO_SERVICE)
        assertEquals(WireErrorCodes.NO_SERVICE, mapped.code)
        assertTrue(mapped.retryable)
    }

    @Test
    fun sentResult_nullPduTerminal() {
        val mapped = ErrorMap.mapSentResult(SmsManager.RESULT_ERROR_NULL_PDU)
        assertEquals(WireErrorCodes.NULL_PDU, mapped.code)
        assertFalse(mapped.retryable)
    }

    @Test
    fun sentResult_limitExceededTerminalAndPause() {
        val mapped = ErrorMap.mapSentResult(SmsManager.RESULT_ERROR_LIMIT_EXCEEDED)
        assertEquals(WireErrorCodes.LIMIT_EXCEEDED, mapped.code)
        assertFalse(mapped.retryable)
        assertTrue(mapped.pauseRequired)
    }

    @Test
    fun sentResult_fdnTerminal() {
        val mapped = ErrorMap.mapSentResult(SmsManager.RESULT_ERROR_FDN_CHECK_FAILURE)
        assertEquals(WireErrorCodes.FDN_NOT_ALLOWED, mapped.code)
        assertFalse(mapped.retryable)
    }

    @Test
    fun sentResult_shortCodeNotAllowedTerminal() {
        val mapped = ErrorMap.mapSentResult(SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED)
        assertEquals(WireErrorCodes.SHORT_CODE_NOT_ALLOWED, mapped.code)
        assertFalse(mapped.retryable)
    }

    @Test
    fun sentResult_shortCodeNeverAllowedTerminal() {
        val mapped = ErrorMap.mapSentResult(SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED)
        assertEquals(WireErrorCodes.SHORT_CODE_NEVER_ALLOWED, mapped.code)
        assertFalse(mapped.retryable)
    }

    @Test
    fun sentResult_unlistedIsRadioUnknownTerminal() {
        for (code in listOf(999, SmsManager.RESULT_ERROR_NONE, SmsManager.RESULT_INTERNAL_ERROR)) {
            val mapped = ErrorMap.mapSentResult(code)
            assertEquals(WireErrorCodes.RADIO_UNKNOWN, mapped.code)
            assertFalse("code=$code", mapped.retryable)
            assertFalse("code=$code", mapped.pauseRequired)
        }
    }

    @Test
    fun syncSecurityExceptionIsPermissionDeniedTerminal() {
        val mapped = ErrorMap.mapSyncException(SecurityException("no permission"))
        assertEquals(WireErrorCodes.PERMISSION_DENIED, mapped.code)
        assertFalse(mapped.retryable)
    }

    @Test
    fun syncIllegalArgumentIsInvalidDestinationTerminal() {
        val mapped = ErrorMap.mapSyncException(IllegalArgumentException("bad dest"))
        assertEquals(WireErrorCodes.INVALID_DESTINATION, mapped.code)
        assertFalse(mapped.retryable)
    }

    @Test
    fun syncOtherExceptionIsRadioExceptionTerminal() {
        for (e in listOf(RuntimeException("boom"), IllegalStateException("bad state"))) {
            val mapped = ErrorMap.mapSyncException(e)
            assertEquals(WireErrorCodes.RADIO_EXCEPTION, mapped.code)
            assertFalse(mapped.retryable)
        }
    }

    @Test
    fun syncRadioUnavailableMessageIsRadioOffRetryable() {
        for (message in listOf("radio not available", "RadioNotAvailable", "RADIO is off")) {
            val mapped = ErrorMap.mapSyncException(RuntimeException(message))
            assertEquals("message=$message", WireErrorCodes.RADIO_OFF, mapped.code)
            assertTrue("message=$message", mapped.retryable)
        }
    }

    @Test
    fun syncRadioUnavailableInCauseChainIsRadioOffRetryable() {
        val nested = RuntimeException(
            "send failed",
            IllegalStateException("wrapper", RuntimeException("RadioNotAvailableException")),
        )
        val mapped = ErrorMap.mapSyncException(nested)
        assertEquals(WireErrorCodes.RADIO_OFF, mapped.code)
        assertTrue(mapped.retryable)
    }

    @Test
    fun syncCauseChainWithoutRadioStaysRadioExceptionTerminal() {
        val nested = RuntimeException("timeout", IllegalStateException("still waiting"))
        val mapped = ErrorMap.mapSyncException(nested)
        assertEquals(WireErrorCodes.RADIO_EXCEPTION, mapped.code)
        assertFalse(mapped.retryable)
    }
}
