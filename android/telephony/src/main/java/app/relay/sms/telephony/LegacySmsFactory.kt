package app.relay.sms.telephony

import android.content.Context
import android.os.Build
import android.telephony.SmsManager

/**
 * The ONLY place that obtains a per-subscription [SmsManager].
 *
 * Wire freeze (catalogs/wire.md "Android freezes"): on API 31+ the manager
 * comes from the system service (`getSystemService(SmsManager::class.java)`
 * then `createForSubscriptionId`); on API < 31 the deprecated static factory
 * is runtime-correct for those OS versions and is quarantined in [legacy]
 * below under the codebase's single deprecation suppression. Never call the
 * deprecated factories from anywhere else (CI grep gate in scripts/ci.sh).
 */
object LegacySmsFactory {
    /** Manager for [subId] (API 31+: system-service `createForSubscriptionId`). */
    fun forSubscription(context: Context, subId: Int): SmsManager =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            requireNotNull(context.getSystemService(SmsManager::class.java)) {
                "SmsManager system service unavailable"
            }.createForSubscriptionId(subId)
        } else {
            legacy(subId)
        }

    /** Base (default-subscription) manager; used only for stateless `divideMessage`. */
    fun base(context: Context): SmsManager =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            requireNotNull(context.getSystemService(SmsManager::class.java)) {
                "SmsManager system service unavailable"
            }
        } else {
            legacy(null)
        }

    // Wire freeze: the deprecated factory is compile-time-deprecated but the
    // only correct per-subscription entry point pre-API31 (minSdk 24 devices).
    @Suppress("DEPRECATION")
    private fun legacy(subId: Int?): SmsManager =
        if (subId == null) {
            SmsManager.getDefault()
        } else {
            SmsManager.getSmsManagerForSubscriptionId(subId)
        }
}
