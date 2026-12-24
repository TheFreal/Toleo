package de.freal.toleo.stats

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

/**
 * One stretch of reading: from opening a book (or coming back to it) until the reader leaves the
 * screen. Title and authors are copied in, so statistics outlive the book's library row.
 */
@Serializable
@Entity(tableName = "reading_session", indices = [Index("publicationId"), Index("start")])
data class ReadingSession(
    @PrimaryKey val id: String,
    val publicationId: String,
    val title: String,
    val authors: String,
    val format: String,
    /** Epoch millis. [end] moves along while the session runs, so a killed process loses little. */
    val start: Long,
    val end: Long,
    /** Time zone the session was read in, so days and hours stay right after travelling. */
    val zone: String,
    /** Time spent reading: like [end] - [start], minus pages left lying open (see [ReadingRecorder.IDLE_CAP_MS]). */
    val activeMs: Long = 0,
    /** Text read, where it could be measured, and the time it took; their ratio is the reading speed. */
    val charsRead: Long = 0,
    val charsMs: Long = 0,
    val pageTurns: Int = 0,
    /** Progress through the book, 0..1. */
    val startProgress: Double? = null,
    val endProgress: Double? = null,
)

/** One entry of the activity log. [type] is an [EventType] name; other builds may know other types. */
@Serializable
@Entity(tableName = "event", indices = [Index("time"), Index("type"), Index("publicationId")])
data class ActivityEvent(
    @PrimaryKey val id: String,
    /** Epoch millis. */
    val time: Long,
    val type: String,
    val publicationId: String? = null,
    val sessionId: String? = null,
    val durationMs: Long? = null,
    val chars: Long? = null,
    val progress: Double? = null,
    /** Anything else worth keeping, as a JSON object. */
    val detail: String? = null,
)

@Dao
interface ActivityDao {
    @Upsert
    suspend fun save(session: ReadingSession)

    @Insert
    suspend fun add(event: ActivityEvent)

    /** Restoring a backup: rows that are already here stay as they are. Returns -1 for those. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun restoreSessions(sessions: List<ReadingSession>): List<Long>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun restoreEvents(events: List<ActivityEvent>): List<Long>

    @Query("SELECT * FROM reading_session ORDER BY start")
    fun observeSessions(): Flow<List<ReadingSession>>

    @Query("SELECT * FROM reading_session ORDER BY start")
    suspend fun sessions(): List<ReadingSession>

    @Query("SELECT * FROM event WHERE type IN (:types) ORDER BY time")
    fun observeEvents(types: List<String>): Flow<List<ActivityEvent>>

    @Query("SELECT * FROM event ORDER BY time DESC, id DESC LIMIT :limit")
    fun observeNewest(limit: Int): Flow<List<ActivityEvent>>

    /** The events after ([time], [id]) in log order, for walking through the whole log in pages. */
    @Query("SELECT * FROM event WHERE time > :time OR (time = :time AND id > :id) ORDER BY time, id LIMIT :limit")
    suspend fun eventsAfter(time: Long, id: String, limit: Int): List<ActivityEvent>

    @Query("UPDATE reading_session SET publicationId = :to WHERE publicationId = :from")
    suspend fun moveSessions(from: String, to: String)

    @Query("UPDATE event SET publicationId = :to WHERE publicationId = :from")
    suspend fun moveEvents(from: String, to: String)
}

/**
 * The activity log, in a file of its own rather than in [de.freal.toleo.db.ToleoDatabase]: signing out
 * clears that one, and the reading history should outlast it.
 */
@Database(entities = [ReadingSession::class, ActivityEvent::class], version = 1)
abstract class ActivityDatabase : RoomDatabase() {
    abstract fun activity(): ActivityDao

    companion object {
        fun create(context: Context) =
            Room.databaseBuilder(context, ActivityDatabase::class.java, "activity.db").build()
    }
}
