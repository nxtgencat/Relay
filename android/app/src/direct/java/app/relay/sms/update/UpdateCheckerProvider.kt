package app.relay.sms.update

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import app.relay.sms.BuildConfig
import app.relay.sms.data.prefs.PrefsStore

/**
 * Direct-flavor factory, referenced from main-source `AppContainer` as
 * `app.relay.sms.update.UpdateCheckerProvider`. The F-Droid flavor source set
 * ships the same object shape (see `src/fdroid/.../UpdateCheckerProvider.kt`)
 * returning the noop checker, so main code compiles unchanged for both
 * flavors and the fdroid APK contains no updater/installer code at all.
 */
object UpdateCheckerProvider {
    val autoCheckEnabled: Boolean = true

    fun create(
        context: Context,
        prefsStore: PrefsStore,
        clock: () -> Long,
    ): UpdateChecker {
        val appContext = context.applicationContext
        return AppUpdater(
            feedUrl = BuildConfig.FEED_URL,
            currentVersionCode = currentVersionCode(appContext),
            cacheDir = appContext.cacheDir,
            fetcher = OkHttpUpdateFetcher(),
            installer = PackageInstallerUpdateInstaller(appContext),
            clock = clock,
            onCheckTimestamp = { at -> prefsStore.setLastUpdateCheckAt(at) },
        )
    }

    private fun currentVersionCode(context: Context): Long = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            // Pre-P branch: versionCode is deprecated in favour of
            // longVersionCode (compile warning only; suppressions are
            // quarantined to LegacySmsFactory.kt by CI).
            info.versionCode.toLong()
        }
    } catch (e: PackageManager.NameNotFoundException) {
        1L
    }
}
