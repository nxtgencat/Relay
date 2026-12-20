package app.relay.sms.core

/**
 * Phone-side `DBR.markers.state` vocabulary (wire Android freeze):
 * `attempted|sent|delivered|failed|reset`.
 *
 * Note: the retryable reset path in `:data` deletes the marker row rather
 * than leaving a `reset` row behind (see MarkerRepository header).
 */
enum class MarkerState(val wire: String) {
    ATTEMPTED("attempted"),
    SENT("sent"),
    DELIVERED("delivered"),
    FAILED("failed"),
    RESET("reset"),
    ;

    companion object {
        fun fromWire(wire: String?): MarkerState? = entries.firstOrNull { it.wire == wire }
    }
}
