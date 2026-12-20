package app.relay.sms.telephony

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Telephony
import android.telephony.SmsManager
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import app.relay.sms.core.ClaimedMessage
import app.relay.sms.core.InboundPayload
import app.relay.sms.core.ReportPayload
import app.relay.sms.core.SubscriptionRef
import app.relay.sms.core.UplinkKind
import app.relay.sms.core.WireErrorCodes
import app.relay.sms.data.db.InboundQueueRepository
import app.relay.sms.data.db.MarkerRepository
import app.relay.sms.data.db.RelayDatabase
import app.relay.sms.data.db.UplinkQueueRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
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
import org.robolectric.shadows.ShadowLog
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReceiversTest {
    private lateinit var db: RelayDatabase
    private lateinit var context: Context
    private lateinit var markers: MarkerRepository
    private lateinit var inbound: InboundQueueRepository
    private lateinit var uplink: UplinkQueueRepository
    private lateinit var sender: SmsSender

    private var now: Long = 10_000L

    private fun sha256Hex(input: String): String =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private class TestServices(
        override val inboundQueueRepository: InboundQueueRepository,
        override val uplinkQueueRepository: UplinkQueueRepository,
        override val markerRepository: MarkerRepository,
        override val smsSender: SmsSender?,
    ) : ReceiverServices

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, RelayDatabase::class.java)
            .allowMainThreadQueries()
            .setDriver(AndroidSQLiteDriver())
            .setJournalMode(RelayDatabase.JOURNAL_MODE)
            .build()
        markers = MarkerRepository(db) { now }
        inbound = InboundQueueRepository(db) { now }
        uplink = UplinkQueueRepository(db) { now }
        now = 10_000L
        val resolver = SubscriptionResolver(
            defaultSmsSubscriptionIdProvider = { 7 },
            activeSubscriptionsProvider = {
                listOf(ActiveSubscription(subscriptionId = 7, slotIndex = 0))
            },
        )
        sender = SmsSender(
            context = context,
            markerRepository = markers,
            uplinkQueueRepository = uplink,
            subscriptionResolver = resolver,
            radioGateway = object : RadioGateway {
                override fun divide(text: String): List<String> = listOf(text)
                override fun send(
                    dest: String,
                    parts: List<String>,
                    subId: Int,
                    sentIntents: List<android.app.PendingIntent>,
                    deliveryIntents: List<android.app.PendingIntent>,
                ) = Unit
            },
            hooks = SendHooks(isCredentialValid = { true }, isExpired = { false }),
            clock = { now },
            pauseGate = PauseGate(clock = { now }),
        )
        ReceiverServicesHolder.services = TestServices(inbound, uplink, markers, sender)
    }

    @After
    fun tearDown() {
        ReceiverServicesHolder.services = null
        db.close()
    }

    private fun msg(id: String = "msg_1"): ClaimedMessage = ClaimedMessage(
        id = id,
        to = "+15551234567",
        body = "hello",
        subscriptionRef = SubscriptionRef.Slot(0),
        expiresAt = 999_999L,
    )

    private suspend fun inboundRows() = inbound.due(now = Long.MAX_VALUE, limit = 100)
    private suspend fun uplinkRows() = uplink.due(now = now, limit = 100)
    private fun decodeReport(json: String): ReportPayload = Json.decodeFromString(json)
    private fun decodeInbound(json: String): InboundPayload = Json.decodeFromString(json)

    private fun unconfinedScope(): CoroutineScope =
        CoroutineScope(Dispatchers.Unconfined + SupervisorJob())

    /** Polls (glue tests run the receiver coroutine on Unconfined/IO) until [cond] holds. */
    private fun awaitCondition(description: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(25L)
        }
        throw AssertionError("timed out waiting for: $description")
    }

    // ---------- InboundParser -> inbound_queue via receiver handle ----------

    @Test
    fun inboundHandle_persistsExactlyOneRowWithExpectedDedupeKey() = runTest {
        val receiver = SmsReceivedReceiver()
        val tsMillis = 1_700_000_000_123L

        receiver.handleInbound(
            parts = listOf(InboundParser.Part("+15559876543", "hello inbound")),
            subscriptionIndex = 1,
            timestampMillis = tsMillis,
        )

        val rows = inboundRows()
        assertEquals(1, rows.size)
        val expectedDedupe = sha256Hex("1|+15559876543|1700000000|hello inbound|1")
        assertEquals(expectedDedupe, rows.single().dedupeKey)
        val payload = decodeInbound(rows.single().payloadJson)
        assertEquals(expectedDedupe, payload.dedupeKey)
        assertEquals("+15559876543", payload.from)
        assertEquals("hello inbound", payload.body)
        assertEquals(tsMillis, payload.receivedAt)
        assertEquals("slot:1", payload.subscriptionRef)
    }

    @Test
    fun inboundHandle_duplicateIntent_stillOneRow() = runTest {
        val receiver = SmsReceivedReceiver()
        val parts = listOf(InboundParser.Part("+15559876543", "same body"))

        receiver.handleInbound(parts, subscriptionIndex = -1, timestampMillis = 2_000L)
        receiver.handleInbound(parts, subscriptionIndex = -1, timestampMillis = 2_999L)

        val rows = inboundRows()
        assertEquals("duplicate broadcast must dedupe to a single row", 1, rows.size)
        // Both timestamps truncate to second 2, so the dedupe keys collide.
        assertEquals(sha256Hex("-1|+15559876543|2|same body|1"), rows.single().dedupeKey)
        assertEquals("default", decodeInbound(rows.single().payloadJson).subscriptionRef)
    }

    @Test
    fun inboundHandle_multipart_concatOrder() = runTest {
        val receiver = SmsReceivedReceiver()

        receiver.handleInbound(
            parts = listOf(
                InboundParser.Part("+15551234567", "part-one "),
                InboundParser.Part("+15551234567", "part-two"),
            ),
            subscriptionIndex = 0,
            timestampMillis = 1_700_000_000_000L,
        )

        val payload = decodeInbound(inboundRows().single().payloadJson)
        assertEquals("part-one part-two", payload.body)
        assertEquals(
            sha256Hex("0|+15551234567|1700000000|part-one part-two|2"),
            payload.dedupeKey,
        )
    }

    @Test
    fun inboundOnReceive_duplicateBroadcasts_singleRow() {
        val receiver = SmsReceivedReceiver()
        receiver.scopeFactory = { unconfinedScope() }
        receiver.extractor = {
            SmsReceivedReceiver.ExtractedInbound(
                parts = listOf(InboundParser.Part("+15559876543", "glue body")),
                subscriptionIndex = 0,
                timestampMillis = 3_000L,
            )
        }
        val intent = Intent(Telephony.Sms.Intents.SMS_RECEIVED_ACTION)

        receiver.onReceive(context, intent)
        receiver.onReceive(context, intent)

        awaitCondition("one inbound row") { runBlocking { inboundRows().size == 1 } }
        Thread.sleep(200L)
        assertEquals(1, runBlocking { inboundRows().size })
    }

    @Test
    fun inboundOnReceive_malformedNoPdus_noCrashNoRow() {
        val receiver = SmsReceivedReceiver()
        receiver.scopeFactory = { unconfinedScope() }
        // Default extractor: intent with the right action but no PDU extras.
        val intent = Intent(Telephony.Sms.Intents.SMS_RECEIVED_ACTION)

        receiver.onReceive(context, intent) // must not throw

        Thread.sleep(300L)
        assertEquals(0, runBlocking { inboundRows().size })
    }

    // ---------- Callback URI parsing ----------

    @Test
    fun callbackUri_parsesSentAndDeliveryWithAndWithoutCount() {
        assertEquals(
            CallbackUri.Ref("msg_1", 0, 1),
            CallbackUri.parse(Uri.parse("relay://sent/msg_1/0"), "sent"),
        )
        assertEquals(
            CallbackUri.Ref("msg_1", 2, 3),
            CallbackUri.parse(Uri.parse("relay://sent/msg_1/2/3"), "sent"),
        )
        assertEquals(
            CallbackUri.Ref("msg_9", 1, 4),
            CallbackUri.parse(Uri.parse("relay://delivery/msg_9/1/4"), "delivery"),
        )
        assertNull(CallbackUri.parse(Uri.parse("relay://delivery/msg_9/1"), "sent"))
        assertNull(CallbackUri.parse(Uri.parse("relay://sent//0"), "sent"))
        assertNull(CallbackUri.parse(Uri.parse("relay://sent/msg_1/x"), "sent"))
        assertNull(CallbackUri.parse(null, "sent"))
    }

    // ---------- SentResultReceiver ----------

    @Test
    fun sentHandle_resultOk_enqueuesSentRowAndMarksSent() = runTest {
        val m = msg()
        assertTrue(markers.markRadioAttempted(m.id, m.subscriptionRef ?: SubscriptionRef.Default))
        val receiver = SentResultReceiver()

        receiver.handleSent(m.id, part = 0, partCount = 1, resultCode = Activity.RESULT_OK)

        val rows = uplinkRows()
        assertEquals(1, rows.size)
        assertEquals(UplinkKind.SENT.wire, rows.single().kind)
        val payload = decodeReport(rows.single().payloadJson)
        assertEquals(m.id, payload.messageId)
        assertEquals("ok", payload.parts.single().result)
        assertEquals(0, payload.parts.single().index)
        assertEquals(1, payload.partCount)
        assertEquals("sent", markers.get(m.id)?.state)
    }

    @Test
    fun sentHandle_genericFailure_terminalFailedMarkerKept() = runTest {
        val m = msg()
        assertTrue(markers.markRadioAttempted(m.id, m.subscriptionRef ?: SubscriptionRef.Default))
        val receiver = SentResultReceiver()

        receiver.handleSent(
            m.id, part = 0, partCount = 1,
            resultCode = SmsManager.RESULT_ERROR_GENERIC_FAILURE,
        )

        val rows = uplinkRows()
        assertEquals(UplinkKind.FAILED.wire, rows.single().kind)
        assertEquals(
            WireErrorCodes.GENERIC_FAILURE,
            decodeReport(rows.single().payloadJson).parts.single().result,
        )
        assertNotNull("GENERIC_FAILURE is terminal: marker kept", markers.get(m.id))
    }

    @Test
    fun sentHandle_retryable_resetsMarkerViaSeam() = runTest {
        val m = msg()
        assertTrue(markers.markRadioAttempted(m.id, m.subscriptionRef ?: SubscriptionRef.Default))
        val receiver = SentResultReceiver()

        receiver.handleSent(
            m.id, part = 0, partCount = 1,
            resultCode = SmsManager.RESULT_ERROR_RADIO_OFF,
        )

        val rows = uplinkRows()
        assertEquals(UplinkKind.FAILED.wire, rows.single().kind)
        assertEquals(
            WireErrorCodes.RADIO_OFF,
            decodeReport(rows.single().payloadJson).parts.single().result,
        )
        assertNull("retryable sent failure resets marker for re-claim", markers.get(m.id))
    }

    @Test
    fun sentOnReceive_resultOk_enqueuesSentRow() {
        runBlocking { markers.markRadioAttempted("msg_glue", SubscriptionRef.Slot(0)) }
        val receiver = SentResultReceiver()
        receiver.scopeFactory = { unconfinedScope() }
        receiver.resultCodeProvider = { Activity.RESULT_OK }
        val intent = Intent().apply { data = Uri.parse("relay://sent/msg_glue/0/1") }

        receiver.onReceive(context, intent)

        awaitCondition("sent uplink row") { runBlocking { uplinkRows().size == 1 } }
        val row = runBlocking { uplinkRows().single() }
        assertEquals(UplinkKind.SENT.wire, row.kind)
    }

    @Test
    fun sentOnReceive_unparseableData_noCrashNoRow() {
        val receiver = SentResultReceiver()
        receiver.scopeFactory = { unconfinedScope() }
        receiver.resultCodeProvider = { Activity.RESULT_OK }
        val intent = Intent() // no data URI at all

        receiver.onReceive(context, intent) // must not throw

        Thread.sleep(300L)
        assertEquals(0, runBlocking { uplinkRows().size })
    }

    // ---------- DeliveryResultReceiver ----------

    @Test
    fun deliveryHandle_resultCanceled_zeroRows() = runTest {
        val m = msg()
        assertTrue(markers.markRadioAttempted(m.id, m.subscriptionRef ?: SubscriptionRef.Default))
        val receiver = DeliveryResultReceiver()

        receiver.handleDelivery(
            m.id, part = 0, partCount = 1,
            resultCode = Activity.RESULT_CANCELED, errorCode = null,
        )

        assertTrue("RESULT_CANCELED delivery must be ignored (no failed row)", uplinkRows().isEmpty())
        assertNotNull("marker untouched by ignored delivery", markers.get(m.id))
    }

    @Test
    fun deliveryHandle_resultOk_deliveredRow() = runTest {
        val m = msg()
        assertTrue(markers.markRadioAttempted(m.id, m.subscriptionRef ?: SubscriptionRef.Default))
        val receiver = DeliveryResultReceiver()

        receiver.handleDelivery(
            m.id, part = 0, partCount = 1,
            resultCode = Activity.RESULT_OK, errorCode = null,
        )

        val rows = uplinkRows()
        assertEquals(1, rows.size)
        assertEquals(UplinkKind.DELIVERED.wire, rows.single().kind)
        val payload = decodeReport(rows.single().payloadJson)
        assertEquals("ok", payload.parts.single().result)
        assertEquals("delivered", markers.get(m.id)?.state)
    }

    @Test
    fun deliveryHandle_otherCodeNoExtra_failedRadioUnknown() = runTest {
        val receiver = DeliveryResultReceiver()

        receiver.handleDelivery(
            "msg_1", part = 0, partCount = 1, resultCode = 99, errorCode = null,
        )

        val rows = uplinkRows()
        assertEquals(UplinkKind.FAILED.wire, rows.single().kind)
        val payload = decodeReport(rows.single().payloadJson)
        assertEquals(
            WireErrorCodes.RADIO_UNKNOWN,
            payload.parts.single().result,
        )
        // Stored as failed + delivered dimension so the drainer forwards
        // wire `delivered` (server fails via the delivered dimension).
        assertEquals("delivered", payload.dimension)
        assertEquals(UplinkKind.FAILED.wire, payload.event)
    }

    @Test
    fun deliveryHandle_otherCodeWithErrorCodeExtra_failedMapped() = runTest {
        val m = msg()
        assertTrue(markers.markRadioAttempted(m.id, m.subscriptionRef ?: SubscriptionRef.Default))
        val receiver = DeliveryResultReceiver()

        receiver.handleDelivery(
            m.id, part = 0, partCount = 1, resultCode = 99,
            errorCode = SmsManager.RESULT_ERROR_GENERIC_FAILURE,
        )

        val rows = uplinkRows()
        assertEquals(UplinkKind.FAILED.wire, rows.single().kind)
        val payload = decodeReport(rows.single().payloadJson)
        assertEquals(
            WireErrorCodes.GENERIC_FAILURE,
            payload.parts.single().result,
        )
        assertEquals("delivered", payload.dimension)
    }

    @Test
    fun deliveryOnReceive_canceled_noRow_glue() {
        runBlocking { markers.markRadioAttempted("msg_dglue", SubscriptionRef.Slot(0)) }
        val receiver = DeliveryResultReceiver()
        receiver.scopeFactory = { unconfinedScope() }
        receiver.resultCodeProvider = { Activity.RESULT_CANCELED }
        val intent = Intent().apply { data = Uri.parse("relay://delivery/msg_dglue/0/1") }

        receiver.onReceive(context, intent)

        Thread.sleep(300L)
        assertEquals(0, runBlocking { uplinkRows().size })
    }

    @Test
    fun deliveryOnReceive_errorCodeExtra_failedMapped_glue() {
        runBlocking { markers.markRadioAttempted("msg_derr", SubscriptionRef.Slot(0)) }
        val receiver = DeliveryResultReceiver()
        receiver.scopeFactory = { unconfinedScope() }
        receiver.resultCodeProvider = { 99 }
        val intent = Intent().apply {
            data = Uri.parse("relay://delivery/msg_derr/0/1")
            putExtra("errorCode", SmsManager.RESULT_ERROR_GENERIC_FAILURE)
        }

        receiver.onReceive(context, intent)

        awaitCondition("failed uplink row") { runBlocking { uplinkRows().size == 1 } }
        val row = runBlocking { uplinkRows().single() }
        assertEquals(UplinkKind.FAILED.wire, row.kind)
        val payload = decodeReport(row.payloadJson)
        assertEquals(
            WireErrorCodes.GENERIC_FAILURE,
            payload.parts.single().result,
        )
        assertEquals("delivered", payload.dimension)
    }

    @Test
    fun sentOnReceive_hangingPersist_timesOutWithCodeOnlyLog() {
        runBlocking { markers.markRadioAttempted("msg_stimeout", SubscriptionRef.Slot(0)) }
        val receiver = SentResultReceiver()
        receiver.scopeFactory = {
            CoroutineScope(Dispatchers.Default + SupervisorJob())
        }
        receiver.callbackBudgetMs = 50L
        receiver.sentHandler = { _, _, _, _ -> delay(5_000L) }
        receiver.resultCodeProvider = { Activity.RESULT_OK }
        val intent = Intent().apply { data = Uri.parse("relay://sent/msg_stimeout/0/1") }

        receiver.onReceive(context, intent) // must not throw; timeout is logged by code

        awaitCondition("SENT_TIMEOUT log") {
            ShadowLog.getLogs().any { it.msg.contains("SENT_TIMEOUT") }
        }
        assertEquals(0, runBlocking { uplinkRows().size })
    }

    @Test
    fun deliveryOnReceive_hangingPersist_timesOutWithCodeOnlyLog() {
        runBlocking { markers.markRadioAttempted("msg_dtimeout", SubscriptionRef.Slot(0)) }
        val receiver = DeliveryResultReceiver()
        receiver.scopeFactory = {
            CoroutineScope(Dispatchers.Default + SupervisorJob())
        }
        receiver.callbackBudgetMs = 50L
        receiver.deliveryHandler = { _, _, _, _, _ -> delay(5_000L) }
        receiver.resultCodeProvider = { Activity.RESULT_OK }
        val intent = Intent().apply { data = Uri.parse("relay://delivery/msg_dtimeout/0/1") }

        receiver.onReceive(context, intent) // must not throw; timeout is logged by code

        awaitCondition("DELIVERY_TIMEOUT log") {
            ShadowLog.getLogs().any { it.msg.contains("DELIVERY_TIMEOUT") }
        }
        assertEquals(0, runBlocking { uplinkRows().size })
    }
}
