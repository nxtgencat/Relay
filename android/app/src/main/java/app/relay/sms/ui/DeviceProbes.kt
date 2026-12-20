package app.relay.sms.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.telephony.SubscriptionManager
import androidx.core.app.NotificationManagerCompat
import app.relay.sms.connection.service.GatewayService
import app.relay.sms.core.PairingCompleteRequest
import app.relay.sms.core.Sim
import app.relay.sms.ui.onboarding.OnboardingPermissions
import app.relay.sms.ui.onboarding.OnboardingProbe

/** Production [OnboardingProbe] over framework services (checkSelfPermission / PowerManager / Build). */
class AndroidOnboardingProbe(private val context: Context) : OnboardingProbe {
    override fun grantedPermissions(): Set<String> =
        OnboardingPermissions.REQUIRED.filter { isGranted(it) }.toSet()

    override fun isIgnoringBatteryOptimizations(): Boolean = isBatteryUnrestricted(context)

    override fun manufacturer(): String = Build.MANUFACTURER.orEmpty()

    override fun brand(): String = Build.BRAND.orEmpty()

    private fun isGranted(permission: String): Boolean = try {
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    } catch (e: Exception) {
        false
    }
}

/** Granted subset of the frozen required permissions (health/permissions probe). */
fun grantedRequiredPermissions(context: Context): Set<String> =
    OnboardingPermissions.REQUIRED.filter { perm ->
        try {
            context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            false
        }
    }.toSet()

/** True when the OS will not battery-optimize this app (`PowerManager` probe). */
fun isBatteryUnrestricted(context: Context): Boolean = try {
    val pm = context.getSystemService(PowerManager::class.java)
    pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
} catch (e: Exception) {
    false
}

/**
 * Gateway FGS probe: the service posts an ongoing foreground notification
 * (id [GatewayService.NOTIFICATION_ID]); its presence in our own active
 * notifications means the service is up. Any failure reads as not running.
 */
fun isGatewayRunning(context: Context): Boolean = try {
    NotificationManagerCompat.from(context).activeNotifications
        .any { it.id == GatewayService.NOTIFICATION_ID }
} catch (e: Exception) {
    false
}

/**
 * Pairing step-1 device info (wire `API.complete-pairing`): name/model from
 * [Build.MODEL], Android version `RELEASE (SDK n)`, app version from the
 * package, SIM inventory from [SubscriptionManager] guarded by
 * READ_PHONE_STATE (empty without the grant — pairing precedes onboarding).
 */
fun androidDeviceInfo(context: Context): PairingCompleteRequest = PairingCompleteRequest(
    deviceName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Relay phone",
    model = Build.MODEL,
    androidVersion = "${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
    appVersion = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
    } catch (e: Exception) {
        "unknown"
    },
    sims = androidSims(context),
)

private fun androidSims(context: Context): List<Sim> = try {
    if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) ==
        PackageManager.PERMISSION_GRANTED
    ) {
        val manager = context.getSystemService(SubscriptionManager::class.java)
        manager?.activeSubscriptionInfoList.orEmpty().map { info ->
            Sim(slot = info.simSlotIndex, subId = info.subscriptionId, carrier = info.displayName?.toString())
        }
    } else {
        emptyList()
    }
} catch (e: Exception) {
    emptyList()
}
