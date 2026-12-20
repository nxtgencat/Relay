package app.relay.sms.telephony

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Placeholder receivers (Task 4 implements the real callback handling and
 * manifest entries, exported=false). They exist now so SmsSender can build
 * explicit-component per-part PendingIntents against stable class names:
 * `app.relay.sms.telephony.SentResultReceiver` /
 * `app.relay.sms.telephony.DeliveryResultReceiver`.
 */
class SentResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) = Unit
}

/** Placeholder; see [SentResultReceiver]. */
class DeliveryResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) = Unit
}
