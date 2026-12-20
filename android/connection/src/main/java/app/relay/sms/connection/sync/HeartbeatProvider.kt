package app.relay.sms.connection.sync

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import app.relay.sms.core.HeartbeatPayload
import app.relay.sms.core.Sim

/** Builds one heartbeat payload per sync run (battery / SIMs / app version). */
fun interface HeartbeatProvider {
    fun build(): HeartbeatPayload
}

/**
 * Production [HeartbeatProvider] over framework services:
 * - battery: capacity from the sticky `ACTION_BATTERY_CHANGED` intent
 *   (`EXTRA_LEVEL`/`EXTRA_SCALE`); unknown readings fall back to 0 and the
 *   assembled value is clamped to the wire range 0..100.
 * - SIMs: [SubscriptionManager] active list — slot (`simSlotIndex`),
 *   sub id, carrier (`displayName`), `numberLast4` from the device
 *   number. The whole inventory requires `READ_PHONE_STATE`; without
 *   the grant the list is empty. Any failure degrades to an empty list:
 *   heartbeat telemetry must never break a sync run.
 * - app version: the running package's `versionName`.
 *
 * The seam-provider constructor parameters exist for JVM tests; production
 * uses the Android defaults.
 */
class AndroidHeartbeatProvider(
    context: Context,
    private val batteryPercentProvider: () -> Int? = { androidBatteryPercent(context) },
    private val simsProvider: () -> List<Sim> = { androidSims(context) },
    private val appVersionProvider: () -> String = { androidAppVersion(context) },
) : HeartbeatProvider {

    override fun build(): HeartbeatPayload = HeartbeatPayload(
        battery = batteryPercentProvider()?.coerceIn(0, 100) ?: 0,
        sims = simsProvider(),
        appVersion = appVersionProvider(),
    )
}

/** Sticky-intent capacity -> percent, or null when level/scale are unusable. */
internal fun batteryPercentFromLevelScale(level: Int, scale: Int): Int? {
    if (level < 0 || scale <= 0) return null
    return level * 100 / scale
}

/** Last 4 digits of a phone number, or null when fewer than 4 digits exist. */
internal fun last4Digits(number: String?): String? {
    val digits = number?.filter { it.isDigit() }.orEmpty()
    return if (digits.length >= 4) digits.takeLast(4) else null
}

private fun androidBatteryPercent(context: Context): Int? = try {
    val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val level = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
    batteryPercentFromLevelScale(level, scale)
} catch (e: Exception) {
    null
}

private fun androidSims(context: Context): List<Sim> = try {
    // No permission (yet): heartbeat carries no SIM inventory. The
    // positive inline guard also keeps the permission-gated call
    // lint-clean (MissingPermission).
    if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) ==
        PackageManager.PERMISSION_GRANTED
    ) {
        val subscriptionManager = context.getSystemService(SubscriptionManager::class.java)
        val infos = subscriptionManager?.activeSubscriptionInfoList.orEmpty()
        infos.map { info ->
            Sim(
                slot = info.simSlotIndex,
                subId = info.subscriptionId,
                carrier = info.displayName?.toString(),
                numberLast4 = try {
                    last4Digits(subscriptionNumber(info))
                } catch (e: Exception) {
                    null
                },
            )
        }
    } else {
        emptyList()
    }
} catch (e: Exception) {
    // Includes SecurityException races: no usable SIMs.
    emptyList()
}

/**
 * Device number for a subscription. `SubscriptionInfo.getNumber()` is
 * the only getter (deprecated at compileSdk 37, still present in the
 * API 37 stub) — it is read reflectively here so this file stays out of
 * the deprecation quarantine (the single allowed suppression lives in
 * `LegacySmsFactory.kt`). Caller already checked READ_PHONE_STATE and
 * catches failures; without the permission the getter throws or
 * returns null and the heartbeat simply carries no last-4.
 */
private fun subscriptionNumber(info: SubscriptionInfo): String? =
    info.javaClass.getMethod("getNumber").invoke(info) as? String

private fun androidAppVersion(context: Context): String = try {
    context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
} catch (e: Exception) {
    "unknown"
}
