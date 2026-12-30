package app.relay.sms.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import app.relay.sms.RelayApplication

/**
 * PackageInstaller verdict receiver (direct flavor; declared in
 * `src/direct/AndroidManifest.xml`, `exported=false` — only the system
 * PackageInstaller can deliver to it via the session's PendingIntent).
 *
 * - `STATUS_PENDING_USER_ACTION`: launch the confirmation activity carried
 *   in the intent's `Intent.EXTRA_INTENT` extra (the documented PackageInstaller
 *   pattern; state stays Installing).
 * - `STATUS_SUCCESS`: AppUpdater resets to Idle and clears the APK.
 * - anything else: AppUpdater fails with `Failed(INSTALLER)`.
 */
class InstallResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS,
            PackageInstaller.STATUS_FAILURE,
        )
        val updater = (context.applicationContext as? RelayApplication)
            ?.container
            ?.updateChecker as? AppUpdater
            ?: return

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = pendingUserIntent(intent)
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(confirm)
                } else {
                    updater.onInstallFailed()
                }
            }
            PackageInstaller.STATUS_SUCCESS -> updater.onInstallSuccess()
            else -> updater.onInstallFailed()
        }
    }

    // The pre-API-33 branch uses the deprecated single-arg getParcelableExtra
    // (compile warning only; the repo quarantine gate forbids suppressing it).
    private fun pendingUserIntent(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }
}
