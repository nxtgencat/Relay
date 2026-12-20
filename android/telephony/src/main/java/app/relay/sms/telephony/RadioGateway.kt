package app.relay.sms.telephony

import android.app.PendingIntent
import android.content.Context

/**
 * Seam over the framework SMS radio.
 *
 * Design: the sender (SmsSender) owns all policy (marker-before-radio,
 * resolution, error mapping, uplink reports); this interface owns only the
 * two framework calls Robolectric shadows cannot faithfully perform —
 * `SmsManager.divideMessage` and `sendTextMessage`/`sendMultipartTextMessage`
 * for a resolved subscription id. Production uses [SmsRadioGateway]; unit
 * tests use a fake that records calls (and can read marker state at call
 * time to assert ordering). Implementations may throw synchronously
 * (e.g. SecurityException); SmsSender maps those via ErrorMap. Results of a
 * successful handoff arrive asynchronously via the per-part PendingIntents
 * (Task 4 receivers), never through this interface.
 */
interface RadioGateway {
    /** Splits [text] into SMS parts (`SmsManager.divideMessage`). */
    fun divide(text: String): List<String>

    /**
     * Hands [parts] for [dest] to the radio on subscription [subId].
     * [sentIntents]/[deliveryIntents] are per-part (same order/size as [parts]).
     */
    fun send(
        dest: String,
        parts: List<String>,
        subId: Int,
        sentIntents: List<PendingIntent>,
        deliveryIntents: List<PendingIntent>,
    )
}

/** Real [RadioGateway] wrapping the framework [android.telephony.SmsManager]. */
class SmsRadioGateway(context: Context) : RadioGateway {
    private val appContext: Context = context.applicationContext

    override fun divide(text: String): List<String> =
        LegacySmsFactory.base(appContext).divideMessage(text)

    override fun send(
        dest: String,
        parts: List<String>,
        subId: Int,
        sentIntents: List<PendingIntent>,
        deliveryIntents: List<PendingIntent>,
    ) {
        val manager = LegacySmsFactory.forSubscription(appContext, subId)
        if (parts.size == 1) {
            manager.sendTextMessage(
                dest,
                null,
                parts.first(),
                sentIntents.firstOrNull(),
                deliveryIntents.firstOrNull(),
            )
        } else {
            manager.sendMultipartTextMessage(
                dest,
                null,
                ArrayList(parts),
                ArrayList(sentIntents),
                ArrayList(deliveryIntents),
            )
        }
    }
}
