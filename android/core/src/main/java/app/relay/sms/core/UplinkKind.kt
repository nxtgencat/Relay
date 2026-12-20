package app.relay.sms.core

/**
 * `DBR.uplink_queue.kind` / `API.device-report` event enum (wire freeze):
 * `radio_started|sent|delivered|failed|duplicate_skip`.
 */
enum class UplinkKind(val wire: String) {
    RADIO_STARTED("radio_started"),
    SENT("sent"),
    DELIVERED("delivered"),
    FAILED("failed"),
    DUPLICATE_SKIP("duplicate_skip"),
    ;

    companion object {
        fun fromWire(wire: String?): UplinkKind? = entries.firstOrNull { it.wire == wire }
    }
}
