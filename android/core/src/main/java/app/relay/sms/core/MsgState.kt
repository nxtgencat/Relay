package app.relay.sms.core

/** Message states mirroring the server `DB.messages.state` enum (wire/catalogs). */
enum class MsgState(val wire: String) {
    PENDING("pending"),
    CLAIMED("claimed"),
    SENDING("sending"),
    SENT("sent"),
    DELIVERED("delivered"),
    FAILED("failed"),
    UNKNOWN("unknown"),
    EXPIRED("expired"),
    CANCELLED("cancelled"),
    ;

    companion object {
        fun fromWire(wire: String?): MsgState? = entries.firstOrNull { it.wire == wire }
    }
}
