package com.bracu.cse489.smartlandmarks.database

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.Update
import androidx.room.Upsert
import com.bracu.cse489.smartlandmarks.model.LandmarkEntity
import com.bracu.cse489.smartlandmarks.model.VisitHistoryEntity
import com.bracu.cse489.smartlandmarks.model.VisitStatus
import kotlinx.coroutines.flow.Flow

/**
 * ============================================================================
 * AppDatabase.kt — Room Database, TypeConverters & DAOs (Single Source of Truth)
 * ============================================================================
 *
 * WHY THIS FILE EXISTS:
 * Following Android's recommended offline-first Single Source of Truth (SSOT)
 * pattern, the UI NEVER renders directly from transient Retrofit responses.
 * Instead:
 * 1. Network fetches and WorkManager job polls write into Room.
 * 2. Jetpack Compose screens collect reactive Kotlin [Flow] streams from Room DAOs.
 * 3. Offline visits are persisted in `visit_history` with status `QUEUED_OFFLINE`,
 *    surviving process death and device reboots until synced.
 */

/**
 * Converts strongly-typed Kotlin enums into SQLite-storable strings and back.
 */
class LandmarkTypeConverters {

    @TypeConverter
    fun fromVisitStatus(status: VisitStatus): String = status.name

    /**
     * Safely restores [VisitStatus] from SQLite, falling back to [VisitStatus.FAILED]
     * if an unrecognized value is ever encountered instead of throwing.
     */
    @TypeConverter
    fun toVisitStatus(raw: String): VisitStatus =
        runCatching { VisitStatus.valueOf(raw) }.getOrDefault(VisitStatus.FAILED)
}

/**
 * Data Access Object for cached landmarks (`landmarks` table).
 */
@Dao
interface LandmarkDao {

    /**
     * Streams all active landmarks (`isActive == 1`), ordered highest-score-first.
     * Any insert, update, or soft-delete automatically triggers a Compose UI emission.
     */
    @Query("SELECT * FROM landmarks WHERE isActive = 1 ORDER BY score DESC, id ASC")
    fun observeActiveLandmarks(): Flow<List<LandmarkEntity>>

    /**
     * Streams a single landmark by ID so open detail sheets react cleanly if data updates
     * or if the landmark is soft-deleted while the user is viewing it.
     */
    @Query("SELECT * FROM landmarks WHERE id = :id LIMIT 1")
    fun observeLandmarkById(id: Int): Flow<LandmarkEntity?>

    /** One-shot lookup used by repository / background workers. */
    @Query("SELECT * FROM landmarks WHERE id = :id LIMIT 1")
    suspend fun getLandmarkById(id: Int): LandmarkEntity?

    /** Inserts new landmarks or updates existing ones by primary key `id`. */
    @Upsert
    suspend fun upsertLandmarks(landmarks: List<LandmarkEntity>)

    /** Inserts or updates a single landmark row. */
    @Upsert
    suspend fun upsertLandmark(landmark: LandmarkEntity)

    /** Sets `isActive` (`1` = active, `0` = soft-deleted) for optimistic UI updates. */
    @Query("UPDATE landmarks SET isActive = :isActive WHERE id = :id")
    suspend fun setLandmarkActive(id: Int, isActive: Int)

    /** Marks every cached landmark inactive prior to re-activating the fresh server list. */
    @Query("UPDATE landmarks SET isActive = 0")
    suspend fun markAllInactive()

    /**
     * Atomically reconciles the local cache with the latest active list from `get_landmarks`.
     *
     * Why mark-all-inactive + upsert inside a `@Transaction`?
     * - Landmarks soft-deleted on the server are omitted from `get_landmarks`.
     * - By deactivating everything and upserting the fresh active list inside ONE SQLite
     *   transaction, deleted landmarks vanish from [observeActiveLandmarks] immediately,
     *   stale scores/visit_counts refresh, and observers receive a single flicker-free emission
     *   without risking SQLite's 999-parameter `NOT IN (...)` limit.
     */
    @Transaction
    suspend fun reconcileActiveLandmarks(freshLandmarks: List<LandmarkEntity>) {
        markAllInactive()
        if (freshLandmarks.isNotEmpty()) {
            upsertLandmarks(freshLandmarks)
        }
    }
}

/**
 * Data Access Object for visit logs and the offline/async background queue (`visit_history` table).
 */
@Dao
interface VisitHistoryDao {

    /**
     * Streams all visits newest-first for the Activity screen (Req 5).
     */
    @Query("SELECT * FROM visit_history ORDER BY visitTimestamp DESC, localId DESC")
    fun observeAllVisits(): Flow<List<VisitHistoryEntity>>

    /**
     * Streams the count of visits still awaiting upload or server job completion.
     */
    @Query("SELECT COUNT(*) FROM visit_history WHERE status IN ('QUEUED_OFFLINE', 'PENDING_JOB')")
    fun observePendingWorkCount(): Flow<Int>

    /**
     * Returns all visits in a specific [VisitStatus], ordered oldest-first (FIFO) so
     * [com.bracu.cse489.smartlandmarks.worker.VisitSyncWorker] drains queued visits in order.
     */
    @Query("SELECT * FROM visit_history WHERE status = :status ORDER BY visitTimestamp ASC, localId ASC")
    suspend fun getVisitsByStatus(status: VisitStatus): List<VisitHistoryEntity>

    /** Looks up a single visit entry by its local Room primary key. */
    @Query("SELECT * FROM visit_history WHERE localId = :localId LIMIT 1")
    suspend fun getVisitByLocalId(localId: Long): VisitHistoryEntity?

    /** Inserts a new visit and returns its generated `localId`. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertVisit(visit: VisitHistoryEntity): Long

    /** Replaces all fields of an existing visit entry. */
    @Update
    suspend fun updateVisit(visit: VisitHistoryEntity)

    /** Transitions an offline/queued visit to `PENDING_JOB` once the API returns a `job_id`. */
    @Query(
        "UPDATE visit_history " +
            "SET jobId = :jobId, status = 'PENDING_JOB', errorMessage = NULL " +
            "WHERE localId = :localId"
    )
    suspend fun markSubmittedAsPendingJob(localId: Long, jobId: Int)

    /** Marks a visit as `DONE` and records the server-computed distance in meters. */
    @Query(
        "UPDATE visit_history " +
            "SET status = 'DONE', distanceMeters = :distanceMeters, errorMessage = NULL " +
            "WHERE localId = :localId"
    )
    suspend fun markVisitDone(localId: Long, distanceMeters: Double)

    /** Marks a visit as terminally `FAILED` with an explanatory error message. */
    @Query(
        "UPDATE visit_history " +
            "SET status = 'FAILED', errorMessage = :errorMessage " +
            "WHERE localId = :localId"
    )
    suspend fun markVisitFailed(localId: Long, errorMessage: String?)

    /** Increments retry counter for diagnostics and bounded retry logic. */
    @Query("UPDATE visit_history SET retryCount = retryCount + 1 WHERE localId = :localId")
    suspend fun incrementRetryCount(localId: Long)
}

/**
 * Room database singleton holding cached landmarks and the persistent visit/job queue.
 */
@Database(
    entities = [LandmarkEntity::class, VisitHistoryEntity::class],
    version = 1,
    exportSchema = true
)
@TypeConverters(LandmarkTypeConverters::class)
abstract class AppDatabase : RoomDatabase() {

    abstract fun landmarkDao(): LandmarkDao
    abstract fun visitHistoryDao(): VisitHistoryDao

    companion object {
        private const val DATABASE_NAME = "smart_landmarks.db"

        @Volatile
        private var INSTANCE: AppDatabase? = null

        /**
         * Returns the process-wide [AppDatabase] singleton using double-checked locking.
         * Always binds to `applicationContext` to avoid leaking Activity contexts.
         */
        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    DATABASE_NAME
                )
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
