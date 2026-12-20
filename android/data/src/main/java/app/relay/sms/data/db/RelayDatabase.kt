package app.relay.sms.data.db

import android.content.Context
import androidx.room3.Database
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.sqlite.driver.AndroidSQLiteDriver

/**
 * Relay phone database v1 (Room3 3.0.3, `androidx.room3`).
 *
 * Schema is exported (`exportSchema = true`); the Room Gradle plugin
 * (`androidx.room3`) copies `1.json` into `data/schemas/` and that file is
 * committed so migration diffs are reviewable in CI.
 */
@Database(
    entities = [
        MarkerEntity::class,
        OutboxEntity::class,
        InboundQueueEntity::class,
        UplinkQueueEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class RelayDatabase : RoomDatabase() {
    abstract fun markerDao(): MarkerDao

    abstract fun outboxDao(): OutboxDao

    abstract fun inboundDao(): InboundDao

    abstract fun uplinkDao(): UplinkDao

    companion object {
        const val DATABASE_NAME: String = "relay.db"

        /**
         * WAL journal mode. Verified against Room3 3.0.3: `JournalMode`
         * still exists on `RoomDatabase.Builder.setJournalMode(...)`;
         * `WRITE_AHEAD_LOGGING` is the explicit WAL choice (AUTOMATIC
         * resolves to the same thing on supported APIs).
         */
        val JOURNAL_MODE: RoomDatabase.JournalMode = RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING

        /** Production builder: framework SQLite driver + WAL. */
        fun create(context: Context): RelayDatabase =
            Room.databaseBuilder(context, RelayDatabase::class.java, DATABASE_NAME)
                .setDriver(AndroidSQLiteDriver())
                .setJournalMode(JOURNAL_MODE)
                .build()
    }
}
