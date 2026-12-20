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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * Real [SendHooks] for production dispatch (no permissive stubs):
 * - credential: a sealed credential exists in DataStore AND unseals
 *   ([SecretStore.unseal]) to a non-blank plaintext. Any read/unseal
 *   failure counts as invalid (silent drop upstream), never a crash.
 * - expiry: `msg.expiresAt < clock.now()` (strictly before now).
 *
 * Extracted as a factory so tests can exercise the exact production hooks
 * with in-memory secrets/clocks while [SmsSender] stays hook-injectable.
 */
internal fun realSendHooks(
    prefsStore: PrefsStore,
    secretStore: SecretStore,
    clock: () -> Long,
): SendHooks = SendHooks(
    isCredentialValid = {
        try {
            val credentialEnc = prefsStore.credentialEnc.first()
            !credentialEnc.isNullOrBlank() &&
                !secretStore.unseal(credentialEnc).isNullOrBlank()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    },
    isExpired = { msg -> msg.expiresAt < clock() },
)

/**
 * Manual DI root (ADR-006). Wires the :data layer (Room queues, DataStore
 * prefs, Keystore secrets) and the :telephony sender/receivers in Tasks
 * 2–4. The container implements [ReceiverServices] so broadcast receivers
 * (which live in :telephony and cannot reference :app) persist through
 * these exact instances; `RelayApplication` registers the container in
 * `ReceiverServicesHolder` at startup.
 *
 * [smsSender] uses the REAL hooks from [realSendHooks] and the production
 * radio gateway/resolver/shared pause gate. The `*Override` constructor
 * parameters exist only as test seams (in-memory key/clock/hooks, per the
 * existing [SecretStore] JVM-test seam); production passes none of them.
 */
class AppContainer(
    context: Context,
    private val clock: () -> Long = { System.currentTimeMillis() },
    secretStoreOverride: SecretStore? = null,
    prefsStoreOverride: PrefsStore? = null,
    sendHooksOverride: SendHooks? = null,
) : ReceiverServices {
    private val appContext: Context = context.applicationContext

    val database: RelayDatabase = RelayDatabase.create(appContext)

    override val markerRepository: MarkerRepository = MarkerRepository(database)

    val outboxRepository: OutboxRepository = OutboxRepository(database)

    override val inboundQueueRepository: InboundQueueRepository =
        InboundQueueRepository(database)

    override val uplinkQueueRepository: UplinkQueueRepository =
        UplinkQueueRepository(database)

    val prefsStore: PrefsStore = prefsStoreOverride ?: PrefsStore(appContext)

    val secretStore: SecretStore = secretStoreOverride ?: SecretStore()

    /** Shared `LIMIT_EXCEEDED` pause gate for the process-wide sender. */
    val pauseGate: PauseGate = PauseGate(clock = clock)

    override val smsSender: SmsSender by lazy {
        SmsSender(
            context = appContext,
            markerRepository = markerRepository,
            uplinkQueueRepository = uplinkQueueRepository,
            subscriptionResolver = SubscriptionResolver(appContext),
            radioGateway = SmsRadioGateway(appContext),
            hooks = sendHooksOverride ?: realSendHooks(prefsStore, secretStore, clock),
            clock = clock,
            pauseGate = pauseGate,
        )
    }
}
