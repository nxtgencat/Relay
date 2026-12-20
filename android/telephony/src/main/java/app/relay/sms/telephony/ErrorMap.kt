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
 *   by cause (Round-3): radio-unavailable -> retryable `RADIO_OFF`, other ->
 *   terminal `RADIO_EXCEPTION`.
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
            if (indicatesRadioUnavailable(e)) {
                MappedError(WireErrorCodes.RADIO_OFF, retryable = true)
            } else {
                MappedError(WireErrorCodes.RADIO_EXCEPTION, retryable = false)
            }
    }

    /**
     * Radio-unavailable heuristic for otherwise-unmapped sync exceptions.
     *
     * The framework exposes no typed "radio off" exception for a synchronous
     * `SmsManager` send, so the Round-3 freeze maps by cause instead: walk
     * the exception's cause chain and treat any message containing "radio"
     * (case-insensitive — covering `RadioNotAvailable`, `RADIO_OFF`, ...)
     * as radio-unavailable. Trade-offs, accepted deliberately: a false
     * negative (telephony stack wording without "radio") lands on terminal
     * `RADIO_EXCEPTION` (safe: never auto-resends a possibly-sent SMS),
     * while a false positive requeues via the server's retryable path
     * (bounded by attempts/TTL). Only the else-branch above uses this —
     * SecurityException/IllegalArgumentException keep their exact mappings.
     */
    private fun indicatesRadioUnavailable(e: Throwable): Boolean =
        generateSequence(e) { it.cause }
            .any { it.message?.contains("radio", ignoreCase = true) == true }
}
