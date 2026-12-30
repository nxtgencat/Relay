package app.relay.sms

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import app.relay.sms.connection.net.RelayApi
import app.relay.sms.connection.net.RelayApiClient
import app.relay.sms.connection.net.WsClient
import app.relay.sms.connection.net.WsFrame
import app.relay.sms.connection.service.GatewayService
import app.relay.sms.connection.service.GatewayStarter
import app.relay.sms.connection.sync.AndroidHeartbeatProvider
import app.relay.sms.connection.sync.SyncEngine
import app.relay.sms.connection.sync.SyncResult
import app.relay.sms.connection.sync.SyncRunner
import app.relay.sms.connection.work.SyncServices
import app.relay.sms.connection.work.WorkScheduler
import app.relay.sms.connection.work.SyncServicesHolder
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
import app.relay.sms.update.UpdateChecker
import app.relay.sms.update.UpdateCheckerProvider
import app.relay.sms.update.isUpdateCheckStale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Production log line format (pure, unit-tested): a single-line JSON-ish
 * object with `unit` + `code` fields. The code is the caller's `code=…`
 * token when present, else the first whitespace-delimited token,
 * sanitized to `[A-Za-z0-9_.-]` (everything else becomes `_`) so quotes,
 * newlines and stray values can never break the line or leak through the
 * formatter itself. Call sites already log codes only — bodies, numbers
 * and tokens are never interpolated (wire freeze) and stay that way.
 */
internal fun formatLogLine(message: String): String {
    val singleLine = message.replace('\n', ' ').replace('\r', ' ')
    val rawCode = Regex("""code=([A-Za-z0-9_.\-]+)""").find(singleLine)?.groupValues?.get(1)
        ?: singleLine.substringBefore(' ')
    val code = rawCode.map { ch ->
        if (ch.isLetterOrDigit() || ch == '_' || ch == '.' || ch == '-') ch else '_'
    }.joinToString("").ifBlank { "unknown" }
    return """{"unit":"relay","code":"$code"}"""
}

/** Production `(String) -> Unit` logger: formatted single-line JSON-ish via Logcat. */
internal val productionRelayLogger: (String) -> Unit = { message ->
    android.util.Log.i("RelaySync", formatLogLine(message))
}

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
 * radio gateway/resolver/shared pause gate. [syncEngine] (M4 Task 2) is
 * the lazy `:connection` entry point over the same repositories/sender:
 * a real [RelayApiClient] (base URL + sealed credential read fresh from
 * prefs per call) and a lazily-built [wsClient] that the engine stops on
 * revocation. The `*Override` constructor parameters exist only as test
 * seams (in-memory key/clock/hooks, per the existing [SecretStore]
 * JVM-test seam); production passes none of them.
 */
class AppContainer(
    context: Context,
    private val clock: () -> Long = { System.currentTimeMillis() },
    secretStoreOverride: SecretStore? = null,
    prefsStoreOverride: PrefsStore? = null,
    sendHooksOverride: SendHooks? = null,
    updateCheckerOverride: UpdateChecker? = null,
) : ReceiverServices, SyncServicesHolder, SyncServices, GatewayStarter {
    private val appContext: Context = context.applicationContext

    val database: RelayDatabase = RelayDatabase.create(appContext)

    override val markerRepository: MarkerRepository = MarkerRepository(database)

    val outboxRepository: OutboxRepository = OutboxRepository(database)

    override val inboundQueueRepository: InboundQueueRepository =
        InboundQueueRepository(database)

    override val uplinkQueueRepository: UplinkQueueRepository =
        UplinkQueueRepository(database)

    override val prefsStore: PrefsStore = prefsStoreOverride ?: PrefsStore(appContext)

    val secretStore: SecretStore = secretStoreOverride ?: SecretStore()

    /** Shared `LIMIT_EXCEEDED` pause gate for the process-wide sender. */
    val pauseGate: PauseGate = PauseGate(clock = clock)

    /** Process-scope for the lazily-built WS client loop (M4 Task 3 drives start/stop). */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Self-update checker (M6 Task 3), flavor-selected by
     * [UpdateCheckerProvider] (direct = real PackageInstaller updater,
     * fdroid = noop). `updateCheckerOverride` is a test seam only.
     */
    val updateChecker: UpdateChecker = updateCheckerOverride
        ?: UpdateCheckerProvider.create(appContext, prefsStore, clock)

    /** This container is its own [SyncServices] (workers/service cast the application to the holder). */
    override val syncServices: SyncServices get() = this

    override val syncRunner: SyncRunner get() = syncEngine

    // --- Cached prefs (M4 Task 3) -------------------------------------
    // Base-URL/credential providers below used to runBlocking a DataStore
    // read per network call. They now read StateFlow caches populated in
    // [appScope] at init (first load, then continuous collectors), so after
    // the cold-start load they are safe from ANY thread including main.
    // Constraint: during the brief cold window (before [prefsCacheLoaded])
    // the runBlocking fallback must only run on worker/OkHttp threads,
    // never the UI thread — T4's "Sync now" must call syncNow from a
    // background scope (the gateway service already hops to IO). The real
    // SendHooks keep their runBlocking read (sender runs on IO/Default).
    private val cachedServerUrl = MutableStateFlow<String?>(null)
    private val cachedCredentialEnc = MutableStateFlow<String?>(null)
    private val cachedLanMode = MutableStateFlow(false)
    private val prefsCacheLoaded = MutableStateFlow(false)

    init {
        appScope.launch {
            try {
                cachedServerUrl.value = prefsStore.serverUrl.first()
                cachedCredentialEnc.value = prefsStore.credentialEnc.first()
                cachedLanMode.value = prefsStore.lanMode.first()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Providers stay on the runBlocking fallback until a later
                // successful first() via the collectors below.
            }
            prefsCacheLoaded.value = true
            launch { prefsStore.serverUrl.collect { cachedServerUrl.value = it } }
            launch { prefsStore.credentialEnc.collect { cachedCredentialEnc.value = it } }
            launch { prefsStore.lanMode.collect { cachedLanMode.value = it } }
        }
        // Self-update auto-check (M6 Task 3, direct flavor only — provider
        // disables it for fdroid): at most once per 24h, check only (never
        // auto-downloads); failures are silent and still stamp the attempt
        // via the direct updater's timestamp callback.
        if (UpdateCheckerProvider.autoCheckEnabled) {
            appScope.launch {
                try {
                    val lastCheck = prefsStore.lastUpdateCheckAt.first()
                    if (isUpdateCheckStale(lastCheck, clock())) {
                        updateChecker.checkNow()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Silent: a failed background check must never break startup.
                }
            }
        }
    }

    /**
     * LAN-mode setter: persists the pref AND updates the cache
     * synchronously, so a pairing submit immediately following the
     * http-warning confirmation sees the new value (no collector race).
     */
    suspend fun setLanModeEnabled(enabled: Boolean) {
        prefsStore.setLanMode(enabled)
        cachedLanMode.value = enabled
    }

    /** LAN-mode flag for the API-client cleartext policy (same cache rules as [currentServerUrl]). */
    internal fun currentLanMode(): Boolean {
        if (prefsCacheLoaded.value) return cachedLanMode.value
        return try {
            runBlocking { prefsStore.lanMode.first() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    // --- Revocation state for the UI (M4 Task 3) -----------------------
    private val _revokedState = MutableStateFlow(false)

    /** True after a 401/`device.revoked` until [clearRevoked] (start/re-pair). */
    override val revokedState: StateFlow<Boolean> = _revokedState.asStateFlow()

    override fun markRevoked() {
        _revokedState.value = true
    }

    override fun clearRevoked() {
        _revokedState.value = false
        revokeHandled.set(false)
    }

    // --- Gateway-running state for the UI (item: replaces notification probe) ---
    private val _gatewayRunning = MutableStateFlow(false)

    /** True while the gateway FGS runs (set by the service post-credential-check). */
    override val gatewayRunning: StateFlow<Boolean> = _gatewayRunning.asStateFlow()

    override fun setGatewayRunning(running: Boolean) {
        _gatewayRunning.value = running
    }

    private val revokeHandled = AtomicBoolean(false)

    /**
     * Central, idempotent credential-revoked handling — the single funnel
     * for every revoke path (engine 401 callback, worker `Revoked`,
     * manual-sync `Revoked`, gateway WS/sync/heartbeat revoke): mark the
     * UI revoked flag, clear the sealed credential + device id from prefs,
     * stop the WS client, cancel all relay work, stop the gateway. The
     * engine's own prefs wipe on 401 remains the first line; repeat calls
     * (e.g. engine callback + worker result) collapse to one execution
     * until [clearRevoked] (fresh start / re-pair) re-arms it.
     */
    override suspend fun onCredentialRevoked() {
        markRevoked()
        if (!revokeHandled.compareAndSet(false, true)) return
        try {
            prefsStore.setCredentialEnc(null)
            prefsStore.setDeviceId(null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Logged by unit/code only; the remaining effects still run.
            android.util.Log.e("RelaySync", formatLogLine("credential_wipe_failed code=${e.javaClass.simpleName}"))
        }
        cachedCredentialEnc.value = null
        try {
            wsClient.stop()
        } catch (e: Exception) {
            android.util.Log.e("RelaySync", formatLogLine("ws_stop_failed code=revoke_ws_stop_failed"))
        }
        try {
            WorkScheduler.cancelAll(appContext)
        } catch (e: Exception) {
            android.util.Log.e("RelaySync", formatLogLine("cancel_work_failed code=revoke_cancel_failed"))
        }
        try {
            stopGateway()
        } catch (e: Exception) {
            android.util.Log.e("RelaySync", formatLogLine("stop_gateway_failed code=revoke_stop_failed"))
        }
    }

    /** Single WS frame consumer registered by the running GatewayService. */
    @Volatile
    private var wsFrameHandler: ((WsFrame) -> Unit)? = null

    override fun setWsFrameHandler(handler: ((WsFrame) -> Unit)?) {
        wsFrameHandler = handler
    }

    /** Gateway FGS start (BootReceiver / T4 UI). May throw IllegalStateException when the platform refuses a background FGS start. */
    override fun startGateway() {
        clearRevoked()
        ContextCompat.startForegroundService(appContext, Intent(appContext, GatewayService::class.java))
    }

    override fun stopGateway() {
        appContext.stopService(Intent(appContext, GatewayService::class.java))
    }

    /**
     * Pairing-step API client bound to a candidate server URL from the QR /
     * paste flow (unpaired: prefs hold no URL yet, and the device credential
     * provider must stay empty — pairing endpoints use the one-time secret).
     */
    fun pairingApi(baseUrl: String): RelayApi = RelayApiClient(
        baseUrlProvider = { baseUrl },
        credentialProvider = { null },
        http = OkHttpClient(),
        lanModeProvider = { currentLanMode() },
    )

    /** Last completed sync verdict for health/home (true=Ok, false=Failed/Revoked, null=never run). */
    fun lastSyncOkFlow(): Flow<Boolean?> = syncEngine.lastResult.map { result ->
        when (result) {
            null -> null
            is SyncResult.Ok -> true
            else -> false
        }
    }

    /**
     * Device WebSocket (constructed lazily, started by the Task 3 gateway
     * service). Credential/base-URL providers read the cached prefs (see
     * cache note above). Frame routing: frames delegate to the handler the
     * running GatewayService registers via [setWsFrameHandler] (doorbell ->
     * `syncNow`); with no service running, frames are dropped here.
     */
    override val wsClient: WsClient by lazy {
        WsClient(
            baseUrlProvider = { currentServerUrl() },
            credentialProvider = { currentCredential() },
            onFrame = { frame -> wsFrameHandler?.invoke(frame) },
            scope = appScope,
            logger = productionRelayLogger,
        )
    }

    /**
     * Lazy sync entry point (M4 Task 2): heartbeat -> uplink drain ->
     * claim dispatch -> inbound upload, coalesced. On a 401 the engine
     * wipes prefs credential/device id itself and stops [wsClient] via
     * the revocation callback.
     */
    val syncEngine: SyncEngine by lazy {
        SyncEngine(
            api = RelayApiClient(
                baseUrlProvider = { currentServerUrl() },
                credentialProvider = { currentCredential() },
                http = OkHttpClient(),
                lanModeProvider = { currentLanMode() },
            ),
            prefsStore = prefsStore,
            smsSender = smsSender,
            outboxRepository = outboxRepository,
            uplinkQueueRepository = uplinkQueueRepository,
            inboundQueueRepository = inboundQueueRepository,
            heartbeatProvider = AndroidHeartbeatProvider(appContext),
            clock = clock,
            wsClient = wsClient,
            logger = productionRelayLogger,
            onRevoked = {
                // Engine already wiped prefs (first line); the central
                // handler cancels work + stops the gateway as well.
                appScope.launch { onCredentialRevoked() }
            },
        )
    }

    /**
     * Server URL per network call; "" (unpaired) fails typed in the client.
     * Cached after cold load (any thread); runBlocking fallback only during
     * the cold window — call from worker/OkHttp threads only, never main.
     */
    internal fun currentServerUrl(): String {
        if (prefsCacheLoaded.value) return cachedServerUrl.value ?: ""
        return try {
            runBlocking { prefsStore.serverUrl.first() } ?: ""
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ""
        }
    }

    /**
     * Device credential per network call: prefs blob unsealed, never logged.
     * Same threading constraint as [currentServerUrl] during the cold window.
     */
    internal fun currentCredential(): String? {
        val credentialEnc = if (prefsCacheLoaded.value) {
            cachedCredentialEnc.value
        } else {
            try {
                runBlocking { prefsStore.credentialEnc.first() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return null
            }
        }
        if (credentialEnc.isNullOrBlank()) return null
        return secretStore.unseal(credentialEnc)?.takeIf { it.isNotBlank() }
    }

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
