package app.relay.sms

import android.app.Application
import app.relay.sms.telephony.ReceiverServicesHolder

class RelayApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        // Receivers live in :telephony (which cannot depend on :app); hand
        // them this container's real repositories/sender at startup.
        ReceiverServicesHolder.services = container
    }
}
