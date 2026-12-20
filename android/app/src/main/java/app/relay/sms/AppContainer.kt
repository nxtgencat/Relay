package app.relay.sms

import android.content.Context
import app.relay.sms.data.db.InboundQueueRepository
import app.relay.sms.data.db.MarkerRepository
import app.relay.sms.data.db.OutboxRepository
import app.relay.sms.data.db.RelayDatabase
import app.relay.sms.data.db.UplinkQueueRepository
import app.relay.sms.data.prefs.PrefsStore
import app.relay.sms.data.prefs.SecretStore

/**
 * Manual DI root (ADR-006). Wires the :data layer (Room queues, DataStore
 * prefs, Keystore secrets) in Task 2; telephony/UI consume these later.
 * No Hilt/Koin by design. Constructors only — no UI use yet.
 */
class AppContainer(context: Context) {
    private val appContext: Context = context.applicationContext

    val database: RelayDatabase = RelayDatabase.create(appContext)

    val markerRepository: MarkerRepository = MarkerRepository(database)

    val outboxRepository: OutboxRepository = OutboxRepository(database)

    val inboundQueueRepository: InboundQueueRepository = InboundQueueRepository(database)

    val uplinkQueueRepository: UplinkQueueRepository = UplinkQueueRepository(database)

    val prefsStore: PrefsStore = PrefsStore(appContext)

    val secretStore: SecretStore = SecretStore()
}
