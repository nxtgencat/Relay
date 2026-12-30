package app.relay.sms.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import java.io.File
import java.io.IOException

/**
 * PackageInstaller-backed [UpdateInstaller] (direct flavor only).
 *
 * Commits a `MODE_FULL_INSTALL` session for the already-downloaded,
 * checksum-verified APK and reports the verdict asynchronously through
 * [InstallResultReceiver] (a mutable broadcast PendingIntent — PackageInstaller
 * fills in `EXTRA_STATUS*`). On API 31+ a self-update of a sideloaded app may
 * be granted without user action, in which case the receiver gets
 * `STATUS_SUCCESS` directly; otherwise it gets `STATUS_PENDING_USER_ACTION`
 * and the receiver launches the confirmation activity.
 */
class PackageInstallerUpdateInstaller(
    private val context: Context,
) : UpdateInstaller {

    override fun canRequestPackageInstalls(): Boolean {
        // canRequestPackageInstalls() is API 26+; pre-26 has no such gate.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        return context.packageManager.canRequestPackageInstalls()
    }

    override suspend fun install(apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        params.setSize(apk.length())

        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            session.openWrite("update.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { input -> input.copyTo(out) }
                session.fsync(out)
            }
            val intent = Intent(context, InstallResultReceiver::class.java).apply {
                action = ACTION_INSTALL_RESULT
            }
            val pending = PendingIntent.getBroadcast(
                context,
                sessionId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            session.commit(pending.intentSender)
        } catch (e: Exception) {
            try {
                session.abandon()
            } catch (abandonError: Exception) {
                // Session is already abandoned/closed; surface the original failure.
                e.addSuppressed(abandonError)
            }
            throw IOException("install session failed", e)
        } finally {
            session.close()
        }
    }

    companion object {
        const val ACTION_INSTALL_RESULT: String = "app.relay.sms.update.INSTALL_RESULT"
    }
}
