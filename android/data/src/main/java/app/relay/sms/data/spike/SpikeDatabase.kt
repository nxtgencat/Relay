package app.relay.sms.data.spike

import androidx.room3.Dao
import androidx.room3.Database
import androidx.room3.Entity
import androidx.room3.Insert
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.RoomDatabase
import kotlinx.coroutines.flow.Flow

// Scratch spike types for the Room 2.8.5 vs Room3 3.0.3 decision (Task 1).
// Task 2 replaces these with the real DBR.* entities; see SPIKES.md.
@Entity(tableName = "spike_notes")
data class SpikeNote(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val text: String,
)

@Dao
interface SpikeNoteDao {
    @Insert
    suspend fun insert(note: SpikeNote): Long

    @Query("SELECT * FROM spike_notes WHERE id = :id")
    suspend fun findById(id: Long): SpikeNote?

    @Query("SELECT * FROM spike_notes ORDER BY id")
    fun observeAll(): Flow<List<SpikeNote>>
}

@Database(entities = [SpikeNote::class], version = 1, exportSchema = false)
abstract class SpikeDatabase : RoomDatabase() {
    abstract fun spikeNoteDao(): SpikeNoteDao
}
