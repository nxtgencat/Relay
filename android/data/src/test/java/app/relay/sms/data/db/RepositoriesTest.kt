package app.relay.sms.data.db

import android.content.Context
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import app.relay.sms.core.MarkerState
import app.relay.sms.core.SubscriptionRef
import app.relay.sms.core.UplinkKind
import kotlinx.coroutines.test.runTest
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
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RepositoriesTest {
    private lateinit var db: RelayDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, RelayDatabase::class.java)
            .allowMainThreadQueries()
            .setDriver(AndroidSQLiteDriver())
            .setJournalMode(RelayDatabase.JOURNAL_MODE)
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun marker_firstAttemptTrue_secondFalse() = runTest {
        val repo = MarkerRepository(db) { 1_000L }
        assertTrue(repo.markRadioAttempted("msg_1", SubscriptionRef.Slot(1)))
        assertFalse(repo.markRadioAttempted("msg_1", SubscriptionRef.Slot(1)))

        val marker = repo.get("msg_1")
        assertNotNull(marker)
        assertEquals(MarkerState.ATTEMPTED.wire, marker?.state)
        assertEquals("slot:1", marker?.subRef)
        assertEquals(1_000L, marker?.updatedAt)
    }

    @Test
    fun marker_resetDeletesRowSoRetryCanAttemptAgain() = runTest {
        val repo = MarkerRepository(db) { 2_000L }
        assertTrue(repo.markRadioAttempted("msg_2", SubscriptionRef.Default))
        assertTrue(repo.resetMarker("msg_2"))
        assertNull(repo.get("msg_2"))
        assertTrue(repo.markRadioAttempted("msg_2", SubscriptionRef.Sub(9)))
        assertFalse(repo.resetMarker("msg_missing"))
    }

    @Test
    fun marker_setStateUpdatesExistingRowOnly() = runTest {
        val repo = MarkerRepository(db) { 3_000L }
        assertTrue(repo.markRadioAttempted("msg_3", SubscriptionRef.Default))
        assertTrue(repo.setMarkerState("msg_3", MarkerState.SENT))
        assertEquals(MarkerState.SENT.wire, repo.get("msg_3")?.state)
        assertFalse(repo.setMarkerState("msg_missing", MarkerState.FAILED))
    }

    @Test
    fun inbound_enqueueDuplicateIsSingleRowFirstWins() = runTest {
        val repo = InboundQueueRepository(db) { 4_000L }
        assertTrue(repo.enqueue("dedupe_1", """{"body":"first"}"""))
        assertFalse(repo.enqueue("dedupe_1", """{"body":"second"}"""))

        val due = repo.due(now = 5_000L, limit = 10)
        assertEquals(1, due.size)
        assertEquals("dedupe_1", due.single().dedupeKey)
        assertEquals("""{"body":"first"}""", due.single().payloadJson)
    }

    @Test
    fun uplink_dueOrderedByNextAtThenIdAndExcludesFuture() = runTest {
        val repo = UplinkQueueRepository(db) { 6_000L }
        val late = repo.enqueue(UplinkKind.SENT, "late", nextAt = 300L)
        val first = repo.enqueue(UplinkKind.RADIO_STARTED, "first", nextAt = 100L)
        val second = repo.enqueue(UplinkKind.DELIVERED, "second", nextAt = 100L)
        repo.enqueue(UplinkKind.FAILED, "future", nextAt = 9_999L)

        val due = repo.due(now = 1_000L, limit = 10)
        assertEquals(listOf(first, second, late), due.map { it.id })
        assertEquals(listOf(first, second), repo.due(now = 1_000L, limit = 2).map { it.id })
    }

    @Test
    fun uplink_ackDeletesOnlyListedIds() = runTest {
        val repo = UplinkQueueRepository(db) { 7_000L }
        val a = repo.enqueue(UplinkKind.SENT, "a", nextAt = 1L)
        val b = repo.enqueue(UplinkKind.SENT, "b", nextAt = 2L)
        val c = repo.enqueue(UplinkKind.SENT, "c", nextAt = 3L)

        repo.ack(listOf(a, c))
        assertEquals(listOf(b), repo.due(now = 10L, limit = 10).map { it.id })

        repo.ack(emptyList())
        assertEquals(listOf(b), repo.due(now = 10L, limit = 10).map { it.id })
    }

    @Test
    fun uplink_forMessageReturnsOnlyRowsForThatMessageInInsertOrder() = runTest {
        val repo = UplinkQueueRepository(db) { 6_500L }
        fun payload(id: String, part: Int) =
            """{"message_id":"$id","event":"failed","part_count":2,"parts":[{"index":$part,"result":"RADIO_OFF"}],"at":1}"""

        repo.enqueue(UplinkKind.FAILED, payload("msg_a", 0), nextAt = 9_999L)
        repo.enqueue(UplinkKind.FAILED, payload("msg_b", 0), nextAt = 1L)
        repo.enqueue(UplinkKind.FAILED, payload("msg_a", 1), nextAt = 1L)
        repo.enqueue(UplinkKind.SENT, "not-json", nextAt = 1L)

        val rows = repo.forMessage("msg_a")
        assertEquals(2, rows.size)
        assertTrue(rows[0].payloadJson.contains("\"index\":0"))
        assertTrue(rows[1].payloadJson.contains("\"index\":1"))
        assertTrue(repo.forMessage("msg_missing").isEmpty())
    }

    @Test
    fun uplink_bumpIncrementsAttemptsAndReschedules() = runTest {
        val repo = UplinkQueueRepository(db) { 8_000L }
        val id = repo.enqueue(UplinkKind.FAILED, "x", nextAt = 1L)
        assertTrue(repo.bump(id, nextAt = 5_000L))

        assertEquals(emptyList<Long>(), repo.due(now = 1_000L, limit = 10).map { it.id })
        val row = repo.due(now = 5_000L, limit = 10).single()
        assertEquals(1, row.attempts)
        assertEquals(5_000L, row.nextAt)
        assertFalse(repo.bump(999_999L, nextAt = 1L))
    }

    @Test
    fun inbound_bumpIncrementsAttemptsAndReschedules() = runTest {
        val repo = InboundQueueRepository(db) { 0L }
        assertTrue(repo.enqueue("dedupe_bump", """{"body":"x"}""", nextAt = 1L))
        assertTrue(repo.bump("dedupe_bump", nextAt = 5_000L))

        assertEquals(emptyList<String>(), repo.due(now = 1_000L, limit = 10).map { it.dedupeKey })
        val row = repo.due(now = 5_000L, limit = 10).single()
        assertEquals(1, row.attempts)
        assertEquals(5_000L, row.nextAt)
        assertFalse(repo.bump("dedupe_missing", nextAt = 1L))
    }

    @Test
    fun outbox_putListDeleteInClaimOrder() = runTest {
        val repo = OutboxRepository(db) { 9_000L }
        repo.put("msg_b", "b", claimedAt = 200L)
        repo.put("msg_a", "a", claimedAt = 100L)

        assertEquals(listOf("msg_a", "msg_b"), repo.list().map { it.messageId })
        assertTrue(repo.delete("msg_a"))
        assertEquals(listOf("msg_b"), repo.list().map { it.messageId })
    }

    @Test
    fun exportedSchemaFileExistsAndCoversDbrTables() {
        val candidates = listOf(
            File("schemas/app.relay.sms.data.db.RelayDatabase/1.json"),
            File("data/schemas/app.relay.sms.data.db.RelayDatabase/1.json"),
            File("android/data/schemas/app.relay.sms.data.db.RelayDatabase/1.json"),
        )
        val schema = candidates.firstOrNull { it.isFile }
        assertNotNull("schema export missing; tried $candidates (cwd=${File(".").absolutePath})", schema)
        val text = schema!!.readText()
        for (table in listOf("markers", "outbox", "inbound_queue", "uplink_queue")) {
            assertTrue("schema missing table $table", text.contains(table))
        }
        assertTrue(text.contains("\"version\": 1"))
    }
}
