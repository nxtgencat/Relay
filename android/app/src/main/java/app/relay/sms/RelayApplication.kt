package app.relay.sms

import android.app.Application
import app.relay.sms.connection.work.SyncServices
import app.relay.sms.connection.work.SyncServicesHolder
import app.relay.sms.telephony.ReceiverServicesHolder

/**
 * Application entry point. Builds the [AppContainer] DI root, registers it
 * as telephony's [ReceiverServices] (receivers live in `:telephony`), and
 * implements [SyncServicesHolder] so `:connection` workers/service can cast
 * `applicationContext` to the holder interface to reach the same container
 * (the container is its own [SyncServices]).
 */
class RelayApplication : Application(), SyncServicesHolder {
    lateinit var container: AppContainer
        private set

    override val syncServices: SyncServices get() = container.syncServices

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        // Receivers live in :telephony (which cannot depend on :app); hand
        // them this container's real repositories/sender at startup.
        ReceiverServicesHolder.services = container
    }
}
