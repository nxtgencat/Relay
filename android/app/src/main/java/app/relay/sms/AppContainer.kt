package app.relay.sms

import android.content.Context
import app.relay.sms.data.db.InboundQueueRepository
import app.relay.sms.data.db.MarkerRepository
import app.relay.sms.data.db.OutboxRepository
import app.relay.sms.data.db.RelayDatabase
import app.relay.sms.data.db.UplinkQueueRepository
import app.relay.sms.data.prefs.PrefsStore
import app.relay.sms.data.prefs.SecretStore
import app.relay.sms.telephony.PauseGate
import app.relay.sms.telephony.ReceiverServices
import app.relay.sms.telephony.SendHooks
import app.relay.sms.telephony.SmsRadioGateway
import app.relay.sms.telephony.SmsSender
import app.relay.sms.telephony.SubscriptionResolver

/**
 * Manual DI root (ADR-006). Wires the :data layer (Room queues, DataStore
 * prefs, Keystore secrets) and the :telephony sender/receivers in Tasks
 * 2–4. The container implements [ReceiverServices] so broadcast receivers
 * (which live in :telephony and cannot reference :app) persist through
 * these exact instances; `RelayApplication` registers the container in
 * `ReceiverServicesHolder` at startup.
 *
 * [smsSender] hooks are permissive stubs in M3 (credential/expiry checks
 * are sync predicates with no M4 claim loop yet — M4 wires the real
 * DataStore-backed checks); the sender instance itself (radio gateway,
 * subscription resolver, shared pause gate) is the production one.
 */
class AppContainer(context: Context) : ReceiverServices {
    private val appContext: Context = context.applicationContext

    val database: RelayDatabase = RelayDatabase.create(appContext)

    override val markerRepository: MarkerRepository = MarkerRepository(database)

    val outboxRepository: OutboxRepository = OutboxRepository(database)

    override val inboundQueueRepository: InboundQueueRepository =
        InboundQueueRepository(database)

    override val uplinkQueueRepository: UplinkQueueRepository =
        UplinkQueueRepository(database)

    val prefsStore: PrefsStore = PrefsStore(appContext)

    val secretStore: SecretStore = SecretStore()

    /** Shared `LIMIT_EXCEEDED` pause gate for the process-wide sender. */
    val pauseGate: PauseGate = PauseGate(clock = { System.currentTimeMillis() })

    override val smsSender: SmsSender by lazy {
        SmsSender(
            context = appContext,
            markerRepository = markerRepository,
            uplinkQueueRepository = uplinkQueueRepository,
            subscriptionResolver = SubscriptionResolver(appContext),
            radioGateway = SmsRadioGateway(appContext),
            hooks = SendHooks(
                isCredentialValid = { true },
                isExpired = { false },
            ),
            pauseGate = pauseGate,
        )
    }
}
