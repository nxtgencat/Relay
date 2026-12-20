package app.relay.sms.ui.onboarding

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/** App-info settings intent (universal fallback when an OEM page is missing). */
fun appInfoIntent(context: Context): Intent =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
        data = Uri.parse("package:" + context.packageName)
    }

/**
 * Battery exemption intent (ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS),
 * guarded: if that page does not resolve (ActivityNotFoundException),
 * fall back to the battery-optimization settings list, then app-info.
 * Returns true when an intent was started.
 */
fun startBatteryExemption(context: Context): Boolean {
    val attempts = listOf(
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:" + context.packageName)
        },
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        appInfoIntent(context),
    )
    for (intent in attempts) {
        try {
            context.startActivity(intent)
            return true
        } catch (e: ActivityNotFoundException) {
            // Try the next fallback.
        } catch (e: Exception) {
            // Try the next fallback.
        }
    }
    return false
}

/** Starts one OEM autostart component; on any failure falls back to app-info. */
fun startOemAutostart(context: Context, spec: OemIntentSpec): Boolean {
    val intent = Intent().apply {
        component = ComponentName(spec.packageName, spec.className)
    }
    return try {
        context.startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        startAppInfo(context)
    } catch (e: Exception) {
        startAppInfo(context)
    }
}

fun startAppInfo(context: Context): Boolean = try {
    context.startActivity(appInfoIntent(context))
    true
} catch (e: Exception) {
    false
}
