package app.relay.sms.ui

import app.relay.sms.data.db.InboundQueueEntity
import app.relay.sms.data.db.OutboxEntity
import app.relay.sms.data.db.UplinkQueueEntity
import app.relay.sms.ui.log.LogSection
import app.relay.sms.ui.log.LogViewModel
import app.relay.sms.ui.log.uplinkErrorCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LogViewModelTest {

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun rowsShowKindAttemptsTimes_errorCodesOnly_neverBodiesOrNumbers() {
        val outbox = MutableStateFlow(
            listOf(
                OutboxEntity(
                    messageId = "msg_1",
                    payloadJson = """{"to":"+15551234567","body":"secret body"}""",
                    claimedAt = 111L,
                ),
            ),
        )
        val inbound = MutableStateFlow(
            listOf(
                InboundQueueEntity(
                    dedupeKey = "abcdef0123456789deadbeef",
                    payloadJson = """{"from":"+15557654321","body":"incoming secret"}""",
                    attempts = 2,
                    nextAt = 222L,
                ),
            ),
        )
        val uplink = MutableStateFlow(
            listOf(
                UplinkQueueEntity(
                    id = 7L,
                    kind = "failed",
                    payloadJson = """{"message_id":"msg_9","event":"failed","part_count":1,"parts":[{"index":0,"result":"NO_SERVICE"}],"at":333}""",
                    attempts = 3,
                    nextAt = 444L,
                ),
            ),
        )
        val vm = LogViewModel(outbox = outbox, inbound = inbound, uplink = uplink)

        val state = vm.state.value
        val outRow = state.outbox.single()
        assertEquals(LogSection.OUTBOX, outRow.section)
        assertEquals("msg_1", outRow.idLabel)
        assertEquals(111L, outRow.timeMs)

        val inRow = state.inbound.single()
        assertEquals(LogSection.INBOUND, inRow.section)
        assertEquals("abcdef012345", inRow.idLabel)
        assertEquals(2, inRow.attempts)
        assertEquals(222L, inRow.nextAt)

        val upRow = state.uplink.single()
        assertEquals(LogSection.UPLINK, upRow.section)
        assertEquals("7", upRow.idLabel)
        assertEquals("failed", upRow.kind)
        assertEquals("NO_SERVICE", upRow.errorCode)
        assertEquals(3, upRow.attempts)

        // Minimization: no body text and no phone numbers anywhere in rows.
        val rendered = listOf(outRow, inRow, upRow).joinToString("\n")
        assertFalse(rendered.contains("secret"))
        assertFalse(rendered.contains("+1555"))
        assertFalse(rendered.contains("incoming"))
    }

    @Test
    fun uplinkErrorCode_extraction() {
        assertEquals(
            "RADIO_OFF",
            uplinkErrorCode("""{"message_id":"m","event":"failed","part_count":2,"parts":[{"index":0,"result":"ok"},{"index":1,"result":"RADIO_OFF"}],"at":1}"""),
        )
        assertNull(uplinkErrorCode("""{"message_id":"m","event":"sent","part_count":1,"parts":[{"index":0,"result":"ok"}],"at":1}"""))
        assertNull(uplinkErrorCode("not json"))
        assertTrue(true)
    }

    @Test
    fun cappedAt100PerSection() {
        val many = (1..150).map { i ->
            OutboxEntity(messageId = "msg_$i", payloadJson = "{}", claimedAt = i.toLong())
        }
        val vm = LogViewModel(
            outbox = MutableStateFlow(many),
            inbound = MutableStateFlow(emptyList()),
            uplink = MutableStateFlow(emptyList()),
        )
        assertEquals(100, vm.state.value.outbox.size)
    }
}
