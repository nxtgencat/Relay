package app.relay.sms.update

import android.content.Context
import app.relay.sms.data.prefs.PrefsStore

/**
 * F-Droid-flavor factory, same shape as the direct-flavor
 * `UpdateCheckerProvider` (referenced from main-source `AppContainer`).
 * Returns the noop checker: no feed fetch, no download, no installer, and
 * no auto-check at startup.
 */
object UpdateCheckerProvider {
    val autoCheckEnabled: Boolean = false

    fun create(
        context: Context,
        prefsStore: PrefsStore,
        clock: () -> Long,
    ): UpdateChecker = NoopUpdateChecker()
}
