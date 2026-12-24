package com.drift.recorder.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

object TranscriptionStatus {
    const val RECORDING = "RECORDING"
    const val PENDING_CHARGE = "PENDING_CHARGE"
    const val TRANSCRIBING = "TRANSCRIBING"
    const val VERIFIED = "VERIFIED"
    const val NEEDS_REVIEW = "NEEDS_REVIEW"
}

object SyncStatus {
    const val NOT_SYNCED = "NOT_SYNCED"
    const val PENDING_SYNC = "PENDING_SYNC"
    const val SYNCED = "SYNCED"
    const val SYNC_FAILED = "SYNC_FAILED"
}

@Entity(tableName = "recordings")
data class RecordingEntity(
    @PrimaryKey val id: String,
    val title: String,
    val createdAtMs: Long,
    val durationMs: Long,
    val speechDurationMs: Long = 0L,
    val inputSource: String,
    val transcriptionStatus: String = TranscriptionStatus.RECORDING,
    val validationSummary: String? = null,
    val audioDeleted: Boolean = false,
    val audioBytesFreed: Long = 0L,
    val syncStatus: String = SyncStatus.NOT_SYNCED,
    val syncedAtMs: Long? = null,
    val tagLabel: String? = null,
    val tagColorHex: String? = null
)

@Entity(
    tableName = "segments",
    foreignKeys = [
        ForeignKey(
            entity = RecordingEntity::class,
            parentColumns = ["id"],
            childColumns = ["recordingId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("recordingId")]
)
data class SegmentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val recordingId: String,
    val timestampMs: Long,
    val wallClockMs: Long = 0L,
    val speakerLabel: String = "Speaker 1",
    val originalText: String,
    val isOverlapping: Boolean = false
)

@Dao
interface DriftDao {
    @Query("SELECT * FROM recordings ORDER BY createdAtMs DESC")
    fun observeRecordings(): Flow<List<RecordingEntity>>

    @Query("""
        SELECT DISTINCT r.* FROM recordings r
        LEFT JOIN segments s ON r.id = s.recordingId
        WHERE r.title LIKE '%' || :query || '%'
           OR r.tagLabel LIKE '%' || :query || '%'
           OR s.originalText LIKE '%' || :query || '%'
           OR s.speakerLabel LIKE '%' || :query || '%'
        ORDER BY r.createdAtMs DESC
    """)
    fun searchRecordings(query: String): Flow<List<RecordingEntity>>

    @Query("SELECT * FROM segments WHERE recordingId = :recordingId ORDER BY timestampMs ASC, id ASC")
    fun observeSegments(recordingId: String): Flow<List<SegmentEntity>>

    @Query("SELECT * FROM segments WHERE recordingId = :recordingId ORDER BY timestampMs ASC, id ASC")
    suspend fun getSegmentsOnce(recordingId: String): List<SegmentEntity>

    @Query("SELECT * FROM recordings WHERE id = :id LIMIT 1")
    suspend fun getRecordingById(id: String): RecordingEntity?

    @Query("""
        SELECT * FROM recordings
        WHERE transcriptionStatus IN ('PENDING_CHARGE', 'TRANSCRIBING', 'NEEDS_REVIEW')
          AND audioDeleted = 0
        ORDER BY createdAtMs ASC
    """)
    suspend fun getPendingTranscriptions(): List<RecordingEntity>

    @Query("""
        SELECT * FROM recordings
        WHERE transcriptionStatus = 'VERIFIED'
          AND syncStatus IN ('NOT_SYNCED', 'PENDING_SYNC', 'SYNC_FAILED')
        ORDER BY createdAtMs ASC
    """)
    suspend fun getPendingCloudSyncs(): List<RecordingEntity>

    @Query("SELECT COUNT(*) FROM recordings WHERE transcriptionStatus = 'PENDING_CHARGE' AND audioDeleted = 0")
    fun observePendingCount(): Flow<Int>

    @Query("""
        SELECT COUNT(*) FROM recordings
        WHERE transcriptionStatus = 'VERIFIED'
          AND syncStatus IN ('NOT_SYNCED', 'PENDING_SYNC', 'SYNC_FAILED')
    """)
    fun observePendingSyncCount(): Flow<Int>

    @Query("SELECT COALESCE(SUM(audioBytesFreed), 0) FROM recordings WHERE audioDeleted = 1")
    fun observeTotalBytesFreed(): Flow<Long>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRecording(recording: RecordingEntity)

    @Query("""
        UPDATE recordings
        SET durationMs = :durationMs,
            speechDurationMs = :speechDurationMs,
            transcriptionStatus = :status
        WHERE id = :id
    """)
    suspend fun finalizeCapture(
        id: String,
        durationMs: Long,
        speechDurationMs: Long,
        status: String
    )

    @Query("""
        UPDATE recordings
        SET transcriptionStatus = :status,
            validationSummary = :summary,
            audioDeleted = :audioDeleted,
            audioBytesFreed = :audioBytesFreed,
            syncStatus = :syncStatus
        WHERE id = :id
    """)
    suspend fun updateTranscriptionResult(
        id: String,
        status: String,
        summary: String?,
        audioDeleted: Boolean,
        audioBytesFreed: Long,
        syncStatus: String = SyncStatus.PENDING_SYNC
    )

    @Query("UPDATE recordings SET transcriptionStatus = :status WHERE id = :id")
    suspend fun updateStatus(id: String, status: String)

    @Query("UPDATE recordings SET syncStatus = :syncStatus, syncedAtMs = :syncedAtMs WHERE id = :id")
    suspend fun updateSyncStatus(id: String, syncStatus: String, syncedAtMs: Long?)

    @Query("UPDATE recordings SET title = :title WHERE id = :id")
    suspend fun renameRecording(id: String, title: String)

    @Query("UPDATE recordings SET tagLabel = :tagLabel, tagColorHex = :tagColorHex WHERE id = :id")
    suspend fun updateTag(id: String, tagLabel: String?, tagColorHex: String?)

    @Insert
    suspend fun insertSegment(segment: SegmentEntity)

    @Insert
    suspend fun insertSegments(segments: List<SegmentEntity>)

    @Query("DELETE FROM segments WHERE recordingId = :recordingId")
    suspend fun deleteSegmentsForRecording(recordingId: String)

    @Query("""
        UPDATE segments
        SET speakerLabel = :newLabel
        WHERE recordingId = :recordingId AND speakerLabel = :oldLabel
    """)
    suspend fun renameSpeaker(recordingId: String, oldLabel: String, newLabel: String)

    @Query("""
        UPDATE recordings
        SET audioDeleted = 1,
            audioBytesFreed = audioBytesFreed + :freedBytes
        WHERE id = :id
    """)
    suspend fun markAudioDeletedManually(id: String, freedBytes: Long)

    @Query("DELETE FROM recordings WHERE id = :id")
    suspend fun deleteRecording(id: String)
}

@Database(entities = [RecordingEntity::class, SegmentEntity::class], version = 5, exportSchema = false)
abstract class DriftDatabase : RoomDatabase() {
    abstract fun dao(): DriftDao

    companion object {
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE recordings ADD COLUMN tagLabel TEXT")
                db.execSQL("ALTER TABLE recordings ADD COLUMN tagColorHex TEXT")
            }
        }

        @Volatile private var instance: DriftDatabase? = null

        fun get(context: Context): DriftDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    DriftDatabase::class.java,
                    "drift_local.db"
                )
                    .addMigrations(MIGRATION_4_5)
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { instance = it }
            }
    }
}
