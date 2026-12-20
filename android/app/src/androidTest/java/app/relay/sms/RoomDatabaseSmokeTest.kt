package app.relay.sms

import android.content.Context
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.relay.sms.data.db.MarkerEntity
import app.relay.sms.data.db.RelayDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented smoke (M3 Task 5): the production file database (wired by
 * RelayApplication/AppContainer, the same instance the SMS receivers write
 * through) opens on device and every DBR.* table is queryable; plus an
 * isolated in-memory build round-trips a marker row.
 */
@RunWith(AndroidJUnit4::class)
class RoomDatabaseSmokeTest {

    @Test
    fun productionFileDatabase_opensAndTablesExist() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val app = context as RelayApplication
            val db = app.container.database

            // markers table: insert -> read back -> cleanup probe row.
            val probeId = "smoke-probe-marker"
            val inserted = db.markerDao().insertAttempted(
                MarkerEntity(
                    messageId = probeId,
                    state = "attempted",
                    subRef = "default",
                    updatedAt = 1L,
                ),
            )
            assertTrue("marker insert must win on a fresh probe id", inserted != -1L)
            assertNotNull(db.markerDao().findById(probeId))
            assertEquals(1, db.markerDao().deleteMarker(probeId))

            // inbound_queue + uplink_queue + outbox tables exist and are queryable
            // (listDue/list throw if the table is missing).
            app.container.inboundQueueRepository.due(Long.MAX_VALUE, 10)
            app.container.uplinkQueueRepository.due(Long.MAX_VALUE, 10)
            app.container.outboxRepository.list()
        }
    }

    @Test
    fun inMemoryDatabase_opensAndRoundTrips() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val db = Room.inMemoryDatabaseBuilder(context, RelayDatabase::class.java)
                .setDriver(AndroidSQLiteDriver())
                .build()
            try {
                val inserted = db.markerDao().insertAttempted(
                    MarkerEntity(
                        messageId = "mem-probe",
                        state = "attempted",
                        subRef = "slot:0",
                        updatedAt = 2L,
                    ),
                )
                assertTrue(inserted != -1L)
                assertEquals("slot:0", db.markerDao().findById("mem-probe")?.subRef)
                // Duplicate insert is IGNOREd (-1): dedupe PK is live on device too.
                assertEquals(
                    -1L,
                    db.markerDao().insertAttempted(
                        MarkerEntity(
                            messageId = "mem-probe",
                            state = "attempted",
                            subRef = "slot:0",
                            updatedAt = 3L,
                        ),
                    ),
                )
            } finally {
                db.close()
            }
        }
    }
}
