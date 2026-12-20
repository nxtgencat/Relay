package app.relay.sms.telephony

import android.app.Activity
import android.content.Context
import android.telephony.SmsManager
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import app.relay.sms.core.ClaimedMessage
import app.relay.sms.core.ReportPayload
import app.relay.sms.core.SubscriptionRef
import app.relay.sms.core.UplinkKind
import app.relay.sms.core.WireErrorCodes
import app.relay.sms.data.db.MarkerRepository
import app.relay.sms.data.db.RelayDatabase
import app.relay.sms.data.db.UplinkQueueRepository
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SmsSenderTest {
    private lateinit var db: RelayDatabase
    private lateinit var context: Context
    private lateinit var markers: MarkerRepository
    private lateinit var uplink: UplinkQueueRepository

    private var now: Long = 10_000L

    private val activeSubs = listOf(
        ActiveSubscription(subscriptionId = 9, slotIndex = 1),
        ActiveSubscription(subscriptionId = 7, slotIndex = 0),
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, RelayDatabase::class.java)
            .allowMainThreadQueries()
            .setDriver(AndroidSQLiteDriver())
            .setJournalMode(RelayDatabase.JOURNAL_MODE)
            .build()
        markers = MarkerRepository(db) { now }
        uplink = UplinkQueueRepository(db) { now }
        now = 10_000L
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun resolver(
        defaultId: Int = 7,
        subs: List<ActiveSubscription> = activeSubs,
    ): SubscriptionResolver = SubscriptionResolver(
        defaultSmsSubscriptionIdProvider = { defaultId },
        activeSubscriptionsProvider = { subs },
    )

    private fun sender(
        radio: RadioGateway,
        resolver: SubscriptionResolver = resolver(),
        hooks: SendHooks = SendHooks(isCredentialValid = { true }, isExpired = { false }),
        pauseGate: PauseGate = PauseGate(clock = { now }),
    ): SmsSender = SmsSender(
        context = context,
        markerRepository = markers,
        uplinkQueueRepository = uplink,
        subscriptionResolver = resolver,
        radioGateway = radio,
        hooks = hooks,
        clock = { now },
        pauseGate = pauseGate,
    )

    private fun msg(
        id: String = "msg_1",
        ref: SubscriptionRef = SubscriptionRef.Slot(0),
        body: String = "hello",
        expiresAt: Long = 999_999L,
    ): ClaimedMessage = ClaimedMessage(
        id = id,
        to = "+15551234567",
        body = body,
        subscriptionRef = ref,
        expiresAt = expiresAt,
    )

    private suspend fun uplinkRows(): List<app.relay.sms.data.db.UplinkQueueEntity> =
        uplink.due(now = now, limit = 100)

    private fun decodePayload(json: String): ReportPayload = Json.decodeFromString(json)

    @Test
    fun markerExistsBeforeRadioCall_singlePart() = runTest {
        val msg = msg()
        var markerSeenAtRadio: Boolean? = null
        val radio = FakeRadioGateway(
            parts = listOf("hello"),
            onSend = {
                // Ordering seam: the fake radio reads marker state at call time.
                markerSeenAtRadio = runBlocking { markers.get(msg.id) != null }
            },
        )

        val outcome = sender(radio).send(msg)

        assertEquals(SendOutcome.RadioAttempted(partCount = 1), outcome)
        assertEquals("marker row must exist before any radio call", true, markerSeenAtRadio)
        assertEquals(1, radio.calls.size)
        val call = radio.calls.single()
        assertEquals("+15551234567", call.dest)
        assertEquals(listOf("hello"), call.parts)
        assertEquals(7, call.subId)
        assertEquals(1, call.sentIntentCount)
        assertEquals(1, call.deliveryIntentCount)
        assertNotNull(markers.get(msg.id))
        // Radio accepted synchronously: no failure/duplicate uplink from the sender.
        assertTrue(uplinkRows().isEmpty())
    }

    @Test
    fun multipart_partAndIntentCountsMatchDivide() = runTest {
        val radio = FakeRadioGateway(parts = listOf("part1", "part2", "part3"))

        val outcome = sender(radio).send(msg(body = "a long body"))

        assertEquals(SendOutcome.RadioAttempted(partCount = 3), outcome)
        val call = radio.calls.single()
        assertEquals(3, call.parts.size)
        assertEquals(3, call.sentIntentCount)
        assertEquals(3, call.deliveryIntentCount)
    }

    @Test
    fun duplicateMarkerSkipsRadioAndReportsDuplicateSkip() = runTest {
        val msg = msg()
        assertTrue(markers.markRadioAttempted(msg.id, msg.subscriptionRef ?: SubscriptionRef.Default))
        val radio = FakeRadioGateway()

        val outcome = sender(radio).send(msg)

        assertEquals(SendOutcome.DuplicateSkip, outcome)
        assertTrue("duplicate must never touch radio", radio.calls.isEmpty())
        val rows = uplinkRows()
        assertEquals(1, rows.size)
        assertEquals(UplinkKind.DUPLICATE_SKIP.wire, rows.single().kind)
        val payload = decodePayload(rows.single().payloadJson)
        assertEquals(msg.id, payload.messageId)
        assertEquals(UplinkKind.DUPLICATE_SKIP.wire, payload.event)
    }

    @Test
    fun explicitSlotMiss_markerThenNoSimUplinkNoRadioNoFallback() = runTest {
        val msg = msg(ref = SubscriptionRef.Slot(3))
        val radio = FakeRadioGateway()

        val outcome = sender(radio).send(msg)

        assertEquals(SendOutcome.NoSim, outcome)
        assertTrue("no radio on unresolved explicit slot", radio.calls.isEmpty())
        assertNotNull("marker must be written for NO_SIM", markers.get(msg.id))
        val rows = uplinkRows()
        assertEquals(1, rows.size)
        assertEquals(UplinkKind.FAILED.wire, rows.single().kind)
        val payload = decodePayload(rows.single().payloadJson)
        assertEquals(UplinkKind.FAILED.wire, payload.event)
        assertEquals(WireErrorCodes.NO_SIM, payload.parts.single().result)
        assertEquals(1, payload.partCount)
    }

    @Test
    fun explicitSubMiss_noSimMarkerNoRadio() = runTest {
        val msg = msg(ref = SubscriptionRef.Sub(404))
        val radio = FakeRadioGateway()

        val outcome = sender(radio).send(msg)

        assertEquals(SendOutcome.NoSim, outcome)
        assertTrue(radio.calls.isEmpty())
        assertNotNull(markers.get(msg.id))
        assertEquals(
            WireErrorCodes.NO_SIM,
            decodePayload(uplinkRows().single().payloadJson).parts.single().result,
        )
    }

    @Test
    fun defaultRefResolvesToDefaultSubscription() = runTest {
        val radio = FakeRadioGateway()

        val outcome = sender(radio).send(msg(ref = SubscriptionRef.Default))

        assertEquals(SendOutcome.RadioAttempted(partCount = 1), outcome)
        assertEquals(7, radio.calls.single().subId)
    }

    @Test
    fun defaultRefInvalidSentinel_noSimMarkerNoRadio() = runTest {
        // Documented treatment: an unresolvable Default ref gets the same
        // marker-then-NO_SIM path as an explicit miss (there is no other SIM
        // to fall back to).
        val msg = msg(ref = SubscriptionRef.Default)
        val radio = FakeRadioGateway()

        val outcome = sender(radio, resolver = resolver(defaultId = -1)).send(msg)

        assertEquals(SendOutcome.NoSim, outcome)
        assertTrue(radio.calls.isEmpty())
        assertNotNull(markers.get(msg.id))
        assertEquals(
            WireErrorCodes.NO_SIM,
            decodePayload(uplinkRows().single().payloadJson).parts.single().result,
        )
    }

    @Test
    fun credentialInvalid_dropsSilentlyNoMarkerNoRadioNoUplink() = runTest {
        val msg = msg()
        val radio = FakeRadioGateway()
        val hooks = SendHooks(isCredentialValid = { false }, isExpired = { false })

        val outcome = sender(radio, hooks = hooks).send(msg)

        assertEquals(SendOutcome.DroppedCredential, outcome)
        assertNull(markers.get(msg.id))
        assertTrue(radio.calls.isEmpty())
        assertTrue(uplinkRows().isEmpty())
    }

    @Test
    fun expired_reportsAbortedLocalNoMarkerNoRadio() = runTest {
        val msg = msg(expiresAt = 5_000L) // now == 10_000
        val radio = FakeRadioGateway()
        val hooks = SendHooks(
            isCredentialValid = { true },
            isExpired = { m -> m.expiresAt <= now },
        )

        val outcome = sender(radio, hooks = hooks).send(msg)

        assertEquals(SendOutcome.ExpiredAborted, outcome)
        assertNull(markers.get(msg.id))
        assertTrue(radio.calls.isEmpty())
        val rows = uplinkRows()
        assertEquals(1, rows.size)
        assertEquals(UplinkKind.FAILED.wire, rows.single().kind)
        assertEquals(
            WireErrorCodes.ABORTED_LOCAL,
            decodePayload(rows.single().payloadJson).parts.single().result,
        )
    }

    @Test
    fun syncSecurityException_permissionDeniedTerminalKeepsMarker() = runTest {
        val msg = msg()
        val radio = FakeRadioGateway(error = SecurityException("denied"))

        val outcome = sender(radio).send(msg)

        val failed = outcome as SendOutcome.Failed
        assertEquals(WireErrorCodes.PERMISSION_DENIED, failed.mapped.code)
        assertFalse(failed.mapped.retryable)
        assertNotNull("terminal sync failure keeps marker", markers.get(msg.id))
        assertEquals(
            WireErrorCodes.PERMISSION_DENIED,
            decodePayload(uplinkRows().single().payloadJson).parts.single().result,
        )
    }

    @Test
    fun syncIllegalArgument_invalidDestinationTerminalKeepsMarker() = runTest {
        val msg = msg()
        val radio = FakeRadioGateway(error = IllegalArgumentException("bad address"))

        val outcome = sender(radio).send(msg)

        val failed = outcome as SendOutcome.Failed
        assertEquals(WireErrorCodes.INVALID_DESTINATION, failed.mapped.code)
        assertFalse(failed.mapped.retryable)
        assertNotNull(markers.get(msg.id))
    }

    @Test
    fun syncOtherException_radioExceptionTerminalKeepsMarker() = runTest {
        val msg = msg()
        val radio = FakeRadioGateway(error = RuntimeException("boom"))

        val outcome = sender(radio).send(msg)

        val failed = outcome as SendOutcome.Failed
        assertEquals(WireErrorCodes.RADIO_EXCEPTION, failed.mapped.code)
        assertFalse(failed.mapped.retryable)
        assertNotNull(markers.get(msg.id))
    }

    @Test
    fun sentResultRetryable_resetsMarkerAndReportsFailed() = runTest {
        val msg = msg()
        val radio = FakeRadioGateway()
        val sender = sender(radio)
        assertEquals(SendOutcome.RadioAttempted(partCount = 1), sender.send(msg))
        assertNotNull(markers.get(msg.id))

        val outcome = sender.onSentResult(
            msg = msg,
            resultCode = SmsManager.RESULT_ERROR_RADIO_OFF,
            partCount = 1,
        )

        val failed = outcome as SendOutcome.Failed
        assertEquals(WireErrorCodes.RADIO_OFF, failed.mapped.code)
        assertTrue(failed.mapped.retryable)
        assertNull("retryable sent failure deletes marker for re-claim retry", markers.get(msg.id))
        val rows = uplinkRows()
        assertEquals(1, rows.size)
        assertEquals(UplinkKind.FAILED.wire, rows.single().kind)
        assertEquals(
            WireErrorCodes.RADIO_OFF,
            decodePayload(rows.single().payloadJson).parts.single().result,
        )
        // A re-claim after the reset can attempt the radio again.
        assertTrue(markers.markRadioAttempted(msg.id, msg.subscriptionRef ?: SubscriptionRef.Default))
    }

    @Test
    fun sentResultTerminal_keepsMarkerAndReportsFailed() = runTest {
        val msg = msg()
        val radio = FakeRadioGateway()
        val sender = sender(radio)
        assertEquals(SendOutcome.RadioAttempted(partCount = 1), sender.send(msg))

        val outcome = sender.onSentResult(
            msg = msg,
            resultCode = SmsManager.RESULT_ERROR_GENERIC_FAILURE,
            partCount = 1,
        )

        val failed = outcome as SendOutcome.Failed
        assertEquals(WireErrorCodes.GENERIC_FAILURE, failed.mapped.code)
        assertFalse(failed.mapped.retryable)
        assertNotNull("terminal sent failure keeps marker", markers.get(msg.id))
    }

    @Test
    fun sentResultOk_recordsSentAndMarksSent() = runTest {
        val msg = msg()
        val sender = sender(FakeRadioGateway())
        assertEquals(SendOutcome.RadioAttempted(partCount = 1), sender.send(msg))

        val outcome = sender.onSentResult(msg = msg, resultCode = Activity.RESULT_OK, partCount = 1)

        assertEquals(SendOutcome.SentRecorded(partCount = 1), outcome)
        assertEquals("sent", markers.get(msg.id)?.state)
        val rows = uplinkRows()
        assertEquals(UplinkKind.SENT.wire, rows.single().kind)
        val payload = decodePayload(rows.single().payloadJson)
        assertEquals("ok", payload.parts.single().result)
    }

    @Test
    fun limitExceededSetsPauseGate_secondSendPausedWithoutMarkerRadioUplink() = runTest {
        val gate = PauseGate(clock = { now })
        val first = msg(id = "msg_limit_1")
        val sender = sender(FakeRadioGateway(), pauseGate = gate)
        assertEquals(SendOutcome.RadioAttempted(partCount = 1), sender.send(first))

        val failed = sender.onSentResult(
            msg = first,
            resultCode = SmsManager.RESULT_ERROR_LIMIT_EXCEEDED,
            partCount = 1,
        ) as SendOutcome.Failed
        assertEquals(WireErrorCodes.LIMIT_EXCEEDED, failed.mapped.code)
        assertTrue(failed.mapped.pauseRequired)
        assertTrue(gate.isPaused())
        assertNotNull("LIMIT_EXCEEDED is terminal: marker kept", markers.get(first.id))

        val uplinkCountBefore = uplinkRows().size
        val radio2 = FakeRadioGateway()
        val second = msg(id = "msg_limit_2")
        val pausedOutcome = sender(
            radio = radio2,
            pauseGate = gate,
        ).send(second)

        assertEquals(SendOutcome.PausedRetryable, pausedOutcome)
        assertNull("paused send writes no marker (M4 scheduler delays it)", markers.get(second.id))
        assertTrue("paused send touches no radio", radio2.calls.isEmpty())
        assertEquals(uplinkCountBefore, uplinkRows().size)

        // After the 60 s pause elapses the gate opens again.
        now += 60_001L
        assertFalse(gate.isPaused())
        val after = sender(radio = radio2, pauseGate = gate).send(second)
        assertEquals(SendOutcome.RadioAttempted(partCount = 1), after)
        assertEquals(1, radio2.calls.size)
    }

    @Test
    fun duplicateClaimAfterSimRemoval_duplicateSkipNotNoSim() = runTest {
        // Marker FIRST: an already-claimed message stays duplicate_skip even
        // when resolution would now fail (SIM removed since the first claim).
        val msg = msg(id = "msg_dup_nosim")
        assertTrue(markers.markRadioAttempted(msg.id, msg.subscriptionRef ?: SubscriptionRef.Default))
        val radio = FakeRadioGateway()
        val noSims = resolver(subs = emptyList())

        val outcome = sender(radio, resolver = noSims).send(msg)

        assertEquals(SendOutcome.DuplicateSkip, outcome)
        assertTrue(radio.calls.isEmpty())
        val rows = uplinkRows()
        assertEquals(1, rows.size)
        assertEquals(UplinkKind.DUPLICATE_SKIP.wire, rows.single().kind)
        assertEquals(
            UplinkKind.DUPLICATE_SKIP.wire,
            decodePayload(rows.single().payloadJson).event,
        )
    }

    @Test
    fun expired_usesRealDividedPartCountInPayload() = runTest {
        val msg = msg(id = "msg_expired_parts", expiresAt = 5_000L)
        val radio = FakeRadioGateway(parts = listOf("a", "b", "c"))
        val hooks = SendHooks(
            isCredentialValid = { true },
            isExpired = { m -> m.expiresAt <= now },
        )

        val outcome = sender(radio, hooks = hooks).send(msg)

        assertEquals(SendOutcome.ExpiredAborted, outcome)
        assertTrue(radio.calls.isEmpty())
        val payload = decodePayload(uplinkRows().single().payloadJson)
        assertEquals(3, payload.partCount)
        assertEquals(3, payload.parts.size)
        assertTrue(payload.parts.all { it.result == WireErrorCodes.ABORTED_LOCAL })
        assertEquals(listOf(0, 1, 2), payload.parts.map { it.index })
    }

    @Test
    fun noSim_usesRealDividedPartCountInPayload() = runTest {
        val msg = msg(id = "msg_nosim_parts", ref = SubscriptionRef.Slot(3))
        val radio = FakeRadioGateway(parts = listOf("a", "b"))

        val outcome = sender(radio).send(msg)

        assertEquals(SendOutcome.NoSim, outcome)
        assertTrue(radio.calls.isEmpty())
        val payload = decodePayload(uplinkRows().single().payloadJson)
        assertEquals(2, payload.partCount)
        assertEquals(2, payload.parts.size)
        assertTrue(payload.parts.all { it.result == WireErrorCodes.NO_SIM })
    }

    @Test
    fun sentResultPartBothRadioOff_markerResetOnlyAfterSecondPart() = runTest {
        val msg = msg(id = "msg_twopart_radiooff")
        val radio = FakeRadioGateway(parts = listOf("a", "b"))
        val sender = sender(radio)
        assertEquals(SendOutcome.RadioAttempted(partCount = 2), sender.send(msg))

        val first = sender.onSentResultPart(
            messageId = msg.id, part = 0, partCount = 2,
            resultCode = SmsManager.RESULT_ERROR_RADIO_OFF,
        ) as SendOutcome.Failed
        assertEquals(WireErrorCodes.RADIO_OFF, first.mapped.code)
        assertNotNull(
            "first retryable part must NOT reset the marker (part 1 pending)",
            markers.get(msg.id),
        )

        val second = sender.onSentResultPart(
            messageId = msg.id, part = 1, partCount = 2,
            resultCode = SmsManager.RESULT_ERROR_RADIO_OFF,
        ) as SendOutcome.Failed
        assertEquals(WireErrorCodes.RADIO_OFF, second.mapped.code)
        assertNull(
            "all parts retryable -> marker reset for re-claim",
            markers.get(msg.id),
        )
        assertEquals(2, uplinkRows().size)
    }

    @Test
    fun sentResultPartMixedOkAndRetryable_noMarkerReset() = runTest {
        val msg = msg(id = "msg_twopart_mixed")
        val radio = FakeRadioGateway(parts = listOf("a", "b"))
        val sender = sender(radio)
        assertEquals(SendOutcome.RadioAttempted(partCount = 2), sender.send(msg))

        sender.onSentResultPart(
            messageId = msg.id, part = 0, partCount = 2,
            resultCode = Activity.RESULT_OK,
        )
        val failed = sender.onSentResultPart(
            messageId = msg.id, part = 1, partCount = 2,
            resultCode = SmsManager.RESULT_ERROR_RADIO_OFF,
        ) as SendOutcome.Failed
        assertEquals(WireErrorCodes.RADIO_OFF, failed.mapped.code)

        val marker = markers.get(msg.id)
        assertNotNull("mixed ok+retryable must NOT reset the marker", marker)
        assertEquals("failed", marker?.state)
    }

    @Test
    fun sentResultTerminal_setsMarkerFailedState() = runTest {
        val msg = msg(id = "msg_terminal_state")
        val sender = sender(FakeRadioGateway())
        assertEquals(SendOutcome.RadioAttempted(partCount = 1), sender.send(msg))

        sender.onSentResult(
            msg = msg,
            resultCode = SmsManager.RESULT_ERROR_GENERIC_FAILURE,
            partCount = 1,
        )

        assertEquals("failed", markers.get(msg.id)?.state)
    }

    @Test
    fun divideExceptionAfterMarker_mapsSyncAndKeepsMarker() = runTest {
        val msg = msg()
        val radio = FakeRadioGateway(divideError = SecurityException("denied"))

        val outcome = sender(radio).send(msg)

        val failed = outcome as SendOutcome.Failed
        assertEquals(WireErrorCodes.PERMISSION_DENIED, failed.mapped.code)
        assertNotNull(markers.get(msg.id))
        assertTrue(radio.calls.isEmpty())
    }
}

/** Fake [RadioGateway]: records calls, optionally probes state at radio-call time, optionally throws. */
private class FakeRadioGateway(
    var parts: List<String> = listOf("hello"),
    var error: Throwable? = null,
    var divideError: Throwable? = null,
    var onSend: (() -> Unit)? = null,
) : RadioGateway {
    data class Call(
        val dest: String,
        val parts: List<String>,
        val subId: Int,
        val sentIntentCount: Int,
        val deliveryIntentCount: Int,
    )

    val calls = mutableListOf<Call>()

    override fun divide(text: String): List<String> {
        divideError?.let { throw it }
        return parts
    }

    override fun send(
        dest: String,
        parts: List<String>,
        subId: Int,
        sentIntents: List<android.app.PendingIntent>,
        deliveryIntents: List<android.app.PendingIntent>,
    ) {
        onSend?.invoke()
        calls += Call(
            dest = dest,
            parts = parts,
            subId = subId,
            sentIntentCount = sentIntents.size,
            deliveryIntentCount = deliveryIntents.size,
        )
        error?.let { throw it }
    }
}
