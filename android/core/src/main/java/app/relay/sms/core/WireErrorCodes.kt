package app.relay.sms.core

/**
 * Canonical UPPER_SNAKE radio/report error tokens (wire Round-3 freeze).
 * These are the exact strings sent to the server in report parts; the
 * lowercase examples in older unit docs are void.
 */
object WireErrorCodes {
    const val GENERIC_FAILURE: String = "GENERIC_FAILURE"
    const val RADIO_OFF: String = "RADIO_OFF"
    const val NO_SERVICE: String = "NO_SERVICE"
    const val NULL_PDU: String = "NULL_PDU"
    const val LIMIT_EXCEEDED: String = "LIMIT_EXCEEDED"
    const val FDN_NOT_ALLOWED: String = "FDN_NOT_ALLOWED"
    const val SHORT_CODE_NOT_ALLOWED: String = "SHORT_CODE_NOT_ALLOWED"
    const val SHORT_CODE_NEVER_ALLOWED: String = "SHORT_CODE_NEVER_ALLOWED"
    const val RADIO_UNKNOWN: String = "RADIO_UNKNOWN"
    const val RADIO_EXCEPTION: String = "RADIO_EXCEPTION"
    const val PERMISSION_DENIED: String = "PERMISSION_DENIED"
    const val INVALID_DESTINATION: String = "INVALID_DESTINATION"
    const val NO_SIM: String = "NO_SIM"
    const val ABORTED_LOCAL: String = "ABORTED_LOCAL"

    /** Retryable codes (server requeues when every part reports one). */
    val RETRYABLE: Set<String> = setOf(RADIO_OFF, NO_SERVICE)

    val ALL: Set<String> = setOf(
        GENERIC_FAILURE,
        RADIO_OFF,
        NO_SERVICE,
        NULL_PDU,
        LIMIT_EXCEEDED,
        FDN_NOT_ALLOWED,
        SHORT_CODE_NOT_ALLOWED,
        SHORT_CODE_NEVER_ALLOWED,
        RADIO_UNKNOWN,
        RADIO_EXCEPTION,
        PERMISSION_DENIED,
        INVALID_DESTINATION,
        NO_SIM,
        ABORTED_LOCAL,
    )
}
