package app.relay.sms.telephony

import app.relay.sms.data.db.InboundQueueRepository
import app.relay.sms.data.db.MarkerRepository
import app.relay.sms.data.db.UplinkQueueRepository

/**
 * The `:data` + sender services the broadcast receivers persist through.
 *
 * `:telephony` cannot depend on `:app` (the dependency runs the other way:
 * the app manual-DI root `AppContainer` wires this module), so the app's
 * application class registers its container — which implements this
 * interface with the real repository/sender instances — in
 * [ReceiverServicesHolder] at startup. Receivers read the holder; unit
 * tests substitute an in-memory implementation.
 */
interface ReceiverServices {
    val inboundQueueRepository: InboundQueueRepository
    val uplinkQueueRepository: UplinkQueueRepository
    val markerRepository: MarkerRepository

    /** Real sender used for sent/delivery callback handling; null only in tests that do not exercise it. */
    val smsSender: SmsSender?
}

/** Process-wide holder for [ReceiverServices], set by the app at startup. */
object ReceiverServicesHolder {
    @Volatile
    var services: ReceiverServices? = null
}
