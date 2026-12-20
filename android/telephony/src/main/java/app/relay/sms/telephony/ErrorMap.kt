package app.relay.sms.telephony

import android.telephony.SmsManager
import app.relay.sms.core.WireErrorCodes

/** Canonical mapping of a radio outcome to a wire error token (Round-3 table). */
data class MappedError(
    val code: String,
    val retryable: Boolean,
    val pauseRequired: Boolean = false,
)

/**
 * Exact Round-3 error table (catalogs/wire.md, supreme over older lowercase
 * examples in unit docs):
 * - sent-result codes: GENERIC_FAILURE/NULL_PDU/FDN_NOT_ALLOWED/
 *   SHORT_CODE_NOT_ALLOWED/SHORT_CODE_NEVER_ALLOWED/LIMIT_EXCEEDED are
 *   terminal; RADIO_OFF/NO_SERVICE are retryable; any unlisted code is
 *   terminal `RADIO_UNKNOWN`. LIMIT_EXCEEDED also trips the sender pause gate.
 * - synchronous exceptions: SecurityException -> terminal `PERMISSION_DENIED`,
 *   IllegalArgumentException -> terminal `INVALID_DESTINATION`, anything else
 *   -> terminal `RADIO_EXCEPTION`.
 *
 * Constant names verified against the SDK 37 stubs (`android.jar`):
 * `RESULT_ERROR_FDN_CHECK_FAILURE` is the FDN sent-result code.
 */
object ErrorMap {
    fun mapSentResult(resultCode: Int): MappedError = when (resultCode) {
        SmsManager.RESULT_ERROR_GENERIC_FAILURE ->
            MappedError(WireErrorCodes.GENERIC_FAILURE, retryable = false)
        SmsManager.RESULT_ERROR_RADIO_OFF ->
            MappedError(WireErrorCodes.RADIO_OFF, retryable = true)
        SmsManager.RESULT_ERROR_NO_SERVICE ->
            MappedError(WireErrorCodes.NO_SERVICE, retryable = true)
        SmsManager.RESULT_ERROR_NULL_PDU ->
            MappedError(WireErrorCodes.NULL_PDU, retryable = false)
        SmsManager.RESULT_ERROR_LIMIT_EXCEEDED ->
            MappedError(WireErrorCodes.LIMIT_EXCEEDED, retryable = false, pauseRequired = true)
        SmsManager.RESULT_ERROR_FDN_CHECK_FAILURE ->
            MappedError(WireErrorCodes.FDN_NOT_ALLOWED, retryable = false)
        SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED ->
            MappedError(WireErrorCodes.SHORT_CODE_NOT_ALLOWED, retryable = false)
        SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED ->
            MappedError(WireErrorCodes.SHORT_CODE_NEVER_ALLOWED, retryable = false)
        else ->
            MappedError(WireErrorCodes.RADIO_UNKNOWN, retryable = false)
    }

    fun mapSyncException(e: Throwable): MappedError = when (e) {
        is SecurityException ->
            MappedError(WireErrorCodes.PERMISSION_DENIED, retryable = false)
        is IllegalArgumentException ->
            MappedError(WireErrorCodes.INVALID_DESTINATION, retryable = false)
        else ->
            MappedError(WireErrorCodes.RADIO_EXCEPTION, retryable = false)
    }
}
