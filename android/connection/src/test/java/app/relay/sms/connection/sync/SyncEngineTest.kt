package app.relay.sms.connection.sync

import android.content.Context
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import app.relay.sms.connection.net.ApiError
import app.relay.sms.connection.net.RelayApi
import app.relay.sms.core.ClaimResponse
import app.relay.sms.core.ClaimedMessage
import app.relay.sms.core.CredentialResponse
import app.relay.sms.core.HeartbeatPayload
import app.relay.sms.core.HeartbeatResponse
import app.relay.sms.core.InboundPayload
import app.relay.sms.core.InboundResponse
import app.relay.sms.core.MessageDto
import app.relay.sms.core.PairingCompleteRequest
import app.relay.sms.core.PairingCompleteResponse
import app.relay.sms.core.ReportPayload
import app.relay.sms.core.ReportPart
import app.relay.sms.core.ReportResponse
import app.relay.sms.core.Sim
import app.relay.sms.core.SubscriptionRef
import app.relay.sms.core.UplinkKind
import app.relay.sms.core.WireErrorCodes
import app.relay.sms.data.db.InboundQueueRepository
import app.relay.sms.data.db.MarkerRepository
import app.relay.sms.data.db.OutboxRepository
import app.relay.sms.data.db.RelayDatabase
import app.relay.sms.data.db.UplinkQueueRepository
import app.relay.sms.data.prefs.PrefsStore
import app.relay.sms.telephony.ActiveSubscription
import app.relay.sms.telephony.PauseGate
import app.relay.sms.telephony.RadioGateway
import app.relay.sms.telephony.SendHooks
import app.relay.sms.telephony.SmsSender
import app.relay.sms.telephony.SubscriptionResolver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * SyncEngine integration tests (M4 Task 2): real in-memory Room queues,
 * real [PrefsStore], real [SmsSender] over a fake radio gateway (the M3
 * telephony test pattern) and a fake [RelayApi] seam. The sender hooks
 * mirror production semantics (`AppContainer.realSendHooks`: credential
 * presence var, expiry = `expiresAt < now`); the hook implementations
 * themselves are covered in `:app` AppContainerTest.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncEngineTest {
    private lateinit var db: RelayDatabase
    private lateinit var context: Context
    private lateinit var markers: MarkerRepository
    private lateinit var outbox: OutboxRepository
    private lateinit var uplink: UplinkQueueRepository
    private lateinit var inbound: InboundQueueRepository
    private lateinit var prefs: PrefsStore
    private lateinit var api: FakeRelayApi
    private lateinit var radio: FakeRadioGateway

    private var now: Long = 100_000L
    private var credentialValid: Boolean = true
    private var revokedCalls: Int = 0
    private val logs = mutableListOf<String>()
    private val json = Json { encodeDefaults = true }

    private val defaultHeartbeat =
        HeartbeatPayload(battery = 73, sims = listOf(Sim(0, 7, "Carrier", "4567")), appVersion = "0.1.0")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, RelayDatabase::class.java)
            .allowMainThreadQueries()
            .setDriver(AndroidSQLiteDriver())
            .setJournalMode(RelayDatabase.JOURNAL_MODE)
            .build()
        markers = MarkerRepository(db) { now }
        outbox = OutboxRepository(db) { now }
        uplink = UplinkQueueRepository(db) { now }
        inbound = InboundQueueRepository(db) { now }
        prefs = PrefsStore(context)
        api = FakeRelayApi()
        radio = FakeRadioGateway()
        now = 100_000L
        credentialValid = true
        revokedCalls = 0
        logs.clear()
        runBlocking {
            prefs.setServerUrl(null)
            prefs.setDeviceId("dev_local")
            prefs.setCredentialEnc("sealed-blob")
        }
    }

    @After
    fun tearDown() {
        runBlocking {
            prefs.setDeviceId(null)
            prefs.setCredentialEnc(null)
        }
        db.close()
    }

    private fun sender(): SmsSender = SmsSender(
        context = context,
        markerRepository = markers,
        uplinkQueueRepository = uplink,
        subscriptionResolver = SubscriptionResolver(
            defaultSmsSubscriptionIdProvider = { 7 },
            activeSubscriptionsProvider = { listOf(ActiveSubscription(7, 0)) },
        ),
        radioGateway = radio,
        hooks = SendHooks(
            isCredentialValid = { credentialValid },
            isExpired = { msg -> msg.expiresAt < now },
        ),
        clock = { now },
        pauseGate = PauseGate(clock = { now }),
    )

    private fun engine(
        heartbeatPayload: HeartbeatPayload = defaultHeartbeat,
    ): SyncEngine = SyncEngine(
        api = api,
        prefsStore = prefs,
        smsSender = sender(),
        outboxRepository = outbox,
        uplinkQueueRepository = uplink,
        inboundQueueRepository = inbound,
        heartbeatProvider = { heartbeatPayload },
        clock = { now },
        onRevoked = { revokedCalls++ },
        logger = { logs += it },
    )

    private fun claimed(
        id: String = "msg_1",
        deviceId: String? = null,
        expiresAt: Long = now + 600_000L,
    ): ClaimedMessage = ClaimedMessage(
        id = id,
        to = "+15551234567",
        body = "hello",
        subscriptionRef = SubscriptionRef.Slot(0),
        expiresAt = expiresAt,
        deviceId = deviceId,
    )

    private suspend fun seedUplink(kind: UplinkKind, payload: ReportPayload, nextAt: Long = now) =
        uplink.enqueue(kind, json.encodeToString(payload), nextAt = nextAt)

    private suspend fun seedInbound(dedupeKey: String = "dedupe_1", nextAt: Long = now) {
        val payload = InboundPayload(
            dedupeKey = dedupeKey,
            from = "+15557654321",
            body = "reply",
            receivedAt = now,
            subscriptionRef = "slot:0",
        )
        inbound.enqueue(dedupeKey, json.encodeToString(payload), nextAt = nextAt)
    }

    private suspend fun uplinkPayloads(): List<ReportPayload> =
        uplink.due(now = now + 10_000_000L, limit = 100)
            .map { json.decodeFromString<ReportPayload>(it.payloadJson) }

    @Test
    fun claimOutboxSendOrder_radioStartedQueuedOutboxDeleted() = runTest {
        val msg = claimed()
        api.claimHandler = { ClaimResponse(messages = listOf(msg)) }
        var outboxIdsAtRadio: List<String>? = null
        radio.onSend = {
            outboxIdsAtRadio = runBlocking { outbox.list().map { it.messageId } }
        }

        val result = engine().syncNow(SyncTrigger.MANUAL)

        assertEquals(SyncResult.Ok(claimed = 1, sent = 1, uploaded = 0, reported = 0), result)
        assertEquals(listOf(msg.id), outboxIdsAtRadio)
        assertEquals(1, radio.calls.size)
        assertEquals("+15551234567", radio.calls.single().dest)
        assertEquals(listOf("hello"), radio.calls.single().parts)
        assertNotNull("marker must exist after radio", markers.get(msg.id))
        assertTrue("outbox row deleted after radio_started queued", outbox.list().isEmpty())
        val payloads = uplinkPayloads()
        assertEquals(1, payloads.size)
        assertEquals(UplinkKind.RADIO_STARTED.wire, payloads.single().event)
        assertEquals(msg.id, payloads.single().messageId)
        assertEquals(1, payloads.single().partCount)
        assertTrue(payloads.single().parts.isEmpty())
        assertEquals(listOf("heartbeat", "claim"), api.calls)
    }

    @Test
    fun frozenOrder_heartbeatThenUplinkThenClaimThenInbound() = runTest {
        seedUplink(
            UplinkKind.SENT,
            ReportPayload(
                messageId = "msg_up",
                event = UplinkKind.SENT.wire,
                partCount = 1,
                parts = listOf(ReportPart(0, "ok")),
                at = now,
            ),
        )
        seedInbound()
        api.claimHandler = { ClaimResponse(messages = listOf(claimed(id = "msg_claim"))) }

        val result = engine().syncNow(SyncTrigger.WORK_PERIODIC)

        assertEquals(SyncResult.Ok(claimed = 1, sent = 1, uploaded = 1, reported = 1), result)
        assertEquals(
            listOf("heartbeat", "report:msg_up", "claim", "inbound"),
            api.calls,
        )
    }

    @Test
    fun duplicateClaimSameId_markerBlocksSecondRadio() = runTest {
        val msg = claimed()
        api.claimHandler = { ClaimResponse(messages = listOf(msg)) }
        val engine = engine()

        assertEquals(
            SyncResult.Ok(claimed = 1, sent = 1, uploaded = 0, reported = 0),
            engine.syncNow(SyncTrigger.MANUAL),
        )
        assertEquals(1, radio.calls.size)

        // Second sync: uplink drains the radio_started row first, then the
        // duplicate claim is dispatched and the marker blocks the radio.
        val second = engine.syncNow(SyncTrigger.WS_DOORBELL)

        assertEquals(SyncResult.Ok(claimed = 1, sent = 0, uploaded = 0, reported = 1), second)
        assertEquals("marker must block the second radio call", 1, radio.calls.size)
        val payloads = uplinkPayloads()
        assertEquals(1, payloads.size)
        assertEquals(UplinkKind.DUPLICATE_SKIP.wire, payloads.single().event)
        assertTrue(outbox.list().isEmpty())
    }

    @Test
    fun deviceMismatch_skipsSendNoReportNoOutbox() = runTest {
        api.claimHandler = {
            ClaimResponse(messages = listOf(claimed(deviceId = "dev_other")))
        }

        val result = engine().syncNow(SyncTrigger.MANUAL)

        assertEquals(SyncResult.Ok(claimed = 1, sent = 0, uploaded = 0, reported = 0), result)
        assertTrue("mismatched message must never reach the radio", radio.calls.isEmpty())
        assertTrue(outbox.list().isEmpty())
        assertTrue(uplinkPayloads().isEmpty())
        assertTrue(logs.any { it.contains("DEVICE_MISMATCH_SKIP") })
    }

    @Test
    fun expiredClaimed_abortedLocalReportedNoRadio() = runTest {
        val msg = claimed(expiresAt = now - 1)
        api.claimHandler = { ClaimResponse(messages = listOf(msg)) }

        val result = engine().syncNow(SyncTrigger.MANUAL)

        assertEquals(SyncResult.Ok(claimed = 1, sent = 0, uploaded = 0, reported = 0), result)
        assertTrue(radio.calls.isEmpty())
        assertTrue(outbox.list().isEmpty())
        val payloads = uplinkPayloads()
        assertEquals(UplinkKind.FAILED.wire, payloads.single().event)
        assertEquals(WireErrorCodes.ABORTED_LOCAL, payloads.single().parts.single().result)
    }

    @Test
    fun credentialInvalidHook_droppedKeepsOutboxThenResumeSends() = runTest {
        val msg = claimed()
        api.claimHandler = { ClaimResponse(messages = listOf(msg)) }
        credentialValid = false

        val dropped = engine().syncNow(SyncTrigger.MANUAL)

        assertEquals(SyncResult.Ok(claimed = 1, sent = 0, uploaded = 0, reported = 0), dropped)
        assertTrue(radio.calls.isEmpty())
        assertEquals(listOf(msg.id), outbox.list().map { it.messageId })

        // Credential returns; the stranded outbox row resumes on the next
        // sync without any new claim.
        credentialValid = true
        api.claimHandler = { ClaimResponse(messages = emptyList()) }
        val resumed = engine().syncNow(SyncTrigger.MANUAL)

        assertEquals(SyncResult.Ok(claimed = 0, sent = 1, uploaded = 0, reported = 0), resumed)
        assertEquals(1, radio.calls.size)
        assertTrue(outbox.list().isEmpty())
    }

    @Test
    fun resumeStrandedOutboxRow_dispatchesWithoutClaim() = runTest {
        val msg = claimed(id = "msg_stranded")
        outbox.put(msg.id, json.encodeToString(msg), claimedAt = now - 60_000L)
        api.claimHandler = { ClaimResponse(messages = emptyList()) }

        val result = engine().syncNow(SyncTrigger.BOOT)

        assertEquals(SyncResult.Ok(claimed = 0, sent = 1, uploaded = 0, reported = 0), result)
        assertEquals(1, radio.calls.size)
        assertTrue(outbox.list().isEmpty())
        assertEquals(UplinkKind.RADIO_STARTED.wire, uplinkPayloads().single().event)
    }

    @Test
    fun uplinkMergesPerPartRowsPerEvent_andAcksAll() = runTest {
        fun partRow(kind: UplinkKind, index: Int, result: String) = ReportPayload(
            messageId = "msg_m",
            event = kind.wire,
            partCount = 2,
            parts = listOf(ReportPart(index, result)),
            at = now,
        )
        seedUplink(UplinkKind.SENT, partRow(UplinkKind.SENT, 0, "ok"))
        seedUplink(UplinkKind.DELIVERED, partRow(UplinkKind.DELIVERED, 0, "ok"))
        seedUplink(UplinkKind.SENT, partRow(UplinkKind.SENT, 1, "ok"))
        seedUplink(UplinkKind.DELIVERED, partRow(UplinkKind.DELIVERED, 1, "ok"))

        val result = engine().syncNow(SyncTrigger.MANUAL)

        assertEquals(SyncResult.Ok(claimed = 0, sent = 0, uploaded = 0, reported = 2), result)
        val reports = api.reports
        assertEquals(listOf("sent", "delivered"), reports.map { it.second.event })
        assertEquals(listOf(0, 1), reports[0].second.parts.map { it.index })
        assertTrue(reports[0].second.parts.all { it.result == "ok" })
        assertEquals(2, reports[0].second.partCount)
        assertEquals(listOf(0, 1), reports[1].second.parts.map { it.index })
        assertTrue(uplinkPayloads().isEmpty())
    }

    @Test
    fun uplink500_bumpsAttemptsAndNextAt_andRunStillClaims() = runTest {
        seedUplink(
            UplinkKind.SENT,
            ReportPayload("msg_500", UplinkKind.SENT.wire, 1, listOf(ReportPart(0, "ok")), now),
        )
        api.reportHandler = { _, _ -> throw ApiError.Server5xx(500, "server_error") }
        api.claimHandler = { ClaimResponse(messages = listOf(claimed())) }

        val result = engine().syncNow(SyncTrigger.MANUAL)

        val failed = result as SyncResult.Failed
        assertEquals("server_error", failed.code)
        assertTrue("claim must still run after an uplink failure", api.calls.contains("claim"))
        assertEquals(1, radio.calls.size)
        // The seeded row was bumped; the claimed message's radio_started
        // row is separate queued work.
        val seeded = uplink.due(now = now + 10_000_000L, limit = 10)
            .single { json.decodeFromString<ReportPayload>(it.payloadJson).messageId == "msg_500" }
        assertEquals(1, seeded.attempts)
        assertEquals(now + 5_000L, seeded.nextAt)
    }

    @Test
    fun uplink401_wipesCredentialAbortsRunRowKept() = runTest {
        seedUplink(
            UplinkKind.SENT,
            ReportPayload("msg_401", UplinkKind.SENT.wire, 1, listOf(ReportPart(0, "ok")), now),
        )
        api.reportHandler = { _, _ -> throw ApiError.Unauthorized401("unauthorized") }

        val result = engine().syncNow(SyncTrigger.WS_CONNECTED)

        assertEquals(SyncResult.Revoked, result)
        assertNull(prefs.credentialEnc.first())
        assertNull(prefs.deviceId.first())
        assertEquals(1, revokedCalls)
        assertEquals(listOf("heartbeat", "report:msg_401"), api.calls)
        val rows = uplink.due(now = now + 10_000_000L, limit = 10)
        assertEquals(1, rows.size)
        assertEquals(0, rows.single().attempts)
    }

    @Test
    fun claim401_wipesCredentialRevoked() = runTest {
        api.claimHandler = { throw ApiError.Unauthorized401("unauthorized") }

        val result = engine().syncNow(SyncTrigger.MANUAL)

        assertEquals(SyncResult.Revoked, result)
        assertNull(prefs.credentialEnc.first())
        assertNull(prefs.deviceId.first())
        assertEquals(1, revokedCalls)
    }

    @Test
    fun inboundUploadOnce_deduplicatedReplayDeletesRow() = runTest {
        seedInbound()
        api.inboundHandler = { InboundResponse(id = "in_1", deduplicated = true) }
        val engine = engine()

        val first = engine.syncNow(SyncTrigger.MANUAL)
        assertEquals(SyncResult.Ok(claimed = 0, sent = 0, uploaded = 1, reported = 0), first)
        assertTrue(inbound.due(now = now + 10_000_000L, limit = 10).isEmpty())

        val second = engine.syncNow(SyncTrigger.MANUAL)
        assertEquals(SyncResult.Ok(claimed = 0, sent = 0, uploaded = 0, reported = 0), second)
        assertEquals(1, api.calls.count { it == "inbound" })
    }

    @Test
    fun inbound500_bumpsAttemptsAndNextAt() = runTest {
        seedInbound()
        api.inboundHandler = { throw ApiError.Server5xx(503, "queue_backpressure") }

        val result = engine().syncNow(SyncTrigger.MANUAL)

        assertEquals(SyncResult.Failed("queue_backpressure"), result)
        val rows = inbound.due(now = now + 10_000_000L, limit = 10)
        assertEquals(1, rows.size)
        assertEquals(1, rows.single().attempts)
        assertEquals(now + 5_000L, rows.single().nextAt)
    }

    @Test
    fun inbound401_wipesCredentialRevoked() = runTest {
        seedInbound()
        api.inboundHandler = { throw ApiError.Unauthorized401("unauthorized") }

        val result = engine().syncNow(SyncTrigger.MANUAL)

        assertEquals(SyncResult.Revoked, result)
        assertNull(prefs.credentialEnc.first())
        assertNull(prefs.deviceId.first())
        assertEquals(1, revokedCalls)
    }

    @Test
    fun heartbeatPayloadSentVerbatimFromProvider() = runTest {
        val syncEngine = engine()
        val result = syncEngine.syncNow(SyncTrigger.MANUAL)

        assertEquals(SyncResult.Ok(claimed = 0, sent = 0, uploaded = 0, reported = 0), result)
        assertEquals(defaultHeartbeat, api.lastHeartbeat)
        // M4 T4 health input: successful heartbeat stamps lastHeartbeatAt + lastResult.
        assertEquals(now, prefs.lastHeartbeatAt.first())
        assertEquals(result, syncEngine.lastResult.value)
    }

    @Test
    fun heartbeatFailure_doesNotStampLastHeartbeatAt() = runTest {
        api.heartbeatHandler = { throw ApiError.Server5xx(500, "server_error") }
        prefs.setLastHeartbeatAt(null)

        engine().syncNow(SyncTrigger.MANUAL)

        assertNull(prefs.lastHeartbeatAt.first())
    }

    @Test
    fun heartbeat500_loggedRestOfRunProceedsOk() = runTest {
        api.heartbeatHandler = { throw ApiError.Server5xx(500, "server_error") }
        api.claimHandler = { ClaimResponse(messages = listOf(claimed())) }

        val result = engine().syncNow(SyncTrigger.MANUAL)

        assertEquals(SyncResult.Ok(claimed = 1, sent = 1, uploaded = 0, reported = 0), result)
        assertEquals(1, radio.calls.size)
        assertTrue(logs.any { it.contains("heartbeat") })
    }

    @Test
    fun heartbeat401_wipesCredentialAbortsRun() = runTest {
        api.heartbeatHandler = { throw ApiError.Unauthorized401("unauthorized") }

        val result = engine().syncNow(SyncTrigger.MANUAL)

        assertEquals(SyncResult.Revoked, result)
        assertNull(prefs.credentialEnc.first())
        assertNull(prefs.deviceId.first())
        assertEquals(listOf("heartbeat"), api.calls)
    }

    @Test
    fun concurrentSyncNow_coalescesToSingleRerun() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        api.heartbeatHandler = {
            api.heartbeatCalls++
            entered.complete(Unit)
            release.await()
            HeartbeatResponse(serverTime = now, heartbeatIntervalS = 60, smsPerMinute = 10)
        }
        val engine = engine()

        val first = async(start = CoroutineStart.UNDISPATCHED) {
            engine.syncNow(SyncTrigger.MANUAL)
        }
        // The holder is parked inside the first heartbeat.
        entered.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            engine.syncNow(SyncTrigger.WS_DOORBELL)
        }
        val third = async(start = CoroutineStart.UNDISPATCHED) {
            engine.syncNow(SyncTrigger.WORK_EXPEDITED)
        }

        release.complete(Unit)
        val results = listOf(first.await(), second.await(), third.await())

        assertEquals("one run + exactly one coalesced rerun", 2, api.heartbeatCalls)
        assertTrue(results.all { it == SyncResult.Ok(0, 0, 0, 0) })
    }

}

/** Fake [RelayApi] seam: records an ordered call log and delegates to handlers. */
private class FakeRelayApi : RelayApi {
    val calls = mutableListOf<String>()
    val reports = mutableListOf<Pair<String, ReportPayload>>()
    var lastHeartbeat: HeartbeatPayload? = null
    var heartbeatCalls: Int = 0

    var claimHandler: suspend (Int) -> ClaimResponse = { ClaimResponse(messages = emptyList()) }
    var reportHandler: suspend (String, ReportPayload) -> ReportResponse =
        { id, _ -> ReportResponse(message = fakeMessageDto(id)) }
    var inboundHandler: suspend (InboundPayload) -> InboundResponse =
        { payload -> InboundResponse(id = payload.dedupeKey, deduplicated = false) }
    var heartbeatHandler: suspend (HeartbeatPayload) -> HeartbeatResponse =
        { HeartbeatResponse(serverTime = 1, heartbeatIntervalS = 60, smsPerMinute = 10) }

    override suspend fun claim(max: Int): ClaimResponse {
        calls += "claim"
        return claimHandler(max)
    }

    override suspend fun report(id: String, payload: ReportPayload): ReportResponse {
        calls += "report:$id"
        reports += id to payload
        return reportHandler(id, payload)
    }

    override suspend fun uploadInbound(payload: InboundPayload): InboundResponse {
        calls += "inbound"
        return inboundHandler(payload)
    }

    override suspend fun heartbeat(payload: HeartbeatPayload): HeartbeatResponse {
        calls += "heartbeat"
        lastHeartbeat = payload
        return heartbeatHandler(payload)
    }

    override suspend fun completePairing(
        pairingId: String,
        secret: String,
        deviceInfo: PairingCompleteRequest,
    ): PairingCompleteResponse = throw AssertionError("unused in sync tests")

    override suspend fun confirmSas(
        pairingId: String,
        secret: String,
        code: String,
    ): CredentialResponse = throw AssertionError("unused in sync tests")

    private fun fakeMessageDto(id: String): MessageDto = MessageDto(
        id = id,
        accountId = "acc_1",
        deviceId = "dev_local",
        direction = "out",
        to = "+15551234567",
        from = null,
        state = "sent",
        subscriptionRef = "slot:0",
        clientRef = null,
        scheduledAt = 0,
        expiresAt = 0,
        attempts = 0,
        errorCode = null,
        sentAt = null,
        deliveredAt = null,
        receivedAt = null,
        createdAt = 0,
        updatedAt = 0,
        body = "hello",
    )
}

/** Fake [RadioGateway] (M3 telephony test pattern): records calls, optional probe at send time. */
private class FakeRadioGateway(
    var parts: List<String> = listOf("hello"),
) : RadioGateway {
    data class Call(
        val dest: String,
        val parts: List<String>,
        val subId: Int,
        val sentIntentCount: Int,
        val deliveryIntentCount: Int,
    )

    val calls = mutableListOf<Call>()
    var onSend: (() -> Unit)? = null

    override fun divide(text: String): List<String> = parts

    override fun send(
        dest: String,
        parts: List<String>,
        subId: Int,
        sentIntents: List<android.app.PendingIntent>,
        deliveryIntents: List<android.app.PendingIntent>,
    ) {
        onSend?.invoke()
        calls += Call(dest, parts, subId, sentIntents.size, deliveryIntents.size)
    }
}
