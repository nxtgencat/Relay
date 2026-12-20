package app.relay.sms.core

/**
 * Subscription reference wire strings (catalogs/wire.md):
 * `"default"` | `"slot:<0..3>"` | `"sub:<id>"`.
 *
 * Precedence slot > sub > default applies only to missing/`default` refs:
 * an explicit slot/sub that does not resolve is a terminal `no_sim` on the
 * phone, never a fallback to the default SIM (Round-3 freeze).
 */
sealed interface SubscriptionRef {
    /** Wire representation, e.g. `"slot:2"`. */
    val wire: String

    data object Default : SubscriptionRef {
        override val wire: String = "default"

        override fun toString(): String = wire
    }

    data class Slot(val slot: Int) : SubscriptionRef {
        init {
            require(slot in 0..3) { "slot must be in 0..3, was $slot" }
        }

        override val wire: String = "slot:$slot"

        override fun toString(): String = wire
    }

    data class Sub(val id: Int) : SubscriptionRef {
        init {
            require(id >= 0) { "subscription id must be >= 0, was $id" }
        }

        override val wire: String = "sub:$id"

        override fun toString(): String = wire
    }

    companion object {
        /** Parses a wire string; returns null for anything malformed/out of range. */
        fun parse(raw: String?): SubscriptionRef? {
            if (raw == null) return null
            if (raw == "default") return Default
            val prefix: String
            val valueText: String
            when {
                raw.startsWith("slot:") -> {
                    prefix = "slot:"
                    valueText = raw.removePrefix(prefix)
                }
                raw.startsWith("sub:") -> {
                    prefix = "sub:"
                    valueText = raw.removePrefix(prefix)
                }
                else -> return null
            }
            val value = valueText.toIntOrNull() ?: return null
            // Reject spellings toIntOrNull tolerates but the wire does not
            // (signs, leading zeros are tolerated by servers that parse ints;
            // keep the check strict on range only via the constructors).
            if (valueText.startsWith("-") || valueText.startsWith("+")) return null
            return try {
                if (prefix == "slot:") Slot(value) else Sub(value)
            } catch (e: IllegalArgumentException) {
                null
            }
        }

        /** Convenience: [wire] of this ref. */
        fun format(ref: SubscriptionRef): String = ref.wire
    }
}
