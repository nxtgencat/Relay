package app.relay.sms.data.spike

import android.content.Context
import androidx.room3.Room
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
// Robolectric SDK 36+ sandboxes require a Java 21 test JVM; the pinned
// toolchain is JDK 17 (plan), so JVM tests run against SDK 35. See SPIKES.md.
@Config(sdk = [35])
class SpikeDatabaseTest {
    @Test
    fun inMemoryDatabase_insertThenRead() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, SpikeDatabase::class.java)
            .allowMainThreadQueries()
            .setDriver(AndroidSQLiteDriver())
            .build()
        try {
            val id = db.spikeNoteDao().insert(SpikeNote(text = "spike"))
            assertEquals(1L, id)

            val found = db.spikeNoteDao().findById(id)
            assertNotNull(found)
            assertEquals("spike", found?.text)

            assertEquals(listOf("spike"), db.spikeNoteDao().observeAll().first().map { it.text })
        } finally {
            db.close()
        }
    }
}
