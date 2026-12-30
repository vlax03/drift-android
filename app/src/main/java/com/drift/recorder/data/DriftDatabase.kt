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

@Entity(
    tableName = "meeting_summaries",
    foreignKeys = [
        ForeignKey(
            entity = RecordingEntity::class,
            parentColumns = ["id"],
            childColumns = ["recordingId"],
            onDelete = ForeignKey.CASCADE
        )
    ]
)
data class MeetingSummaryEntity(
    @PrimaryKey val recordingId: String,
    val overview: String,
    val keyPointsJson: String = "[]",
    val decisionsJson: String = "[]",
    val participantsCsv: String = "",
    val engineLabel: String = "Local On-Device",
    val generatedAtMs: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "action_items",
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
data class ActionItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val recordingId: String,
    val owner: String,
    val task: String,
    val deadline: String = "",
    val deadlineIso: String? = null,
    val completed: Boolean = false,
    val sourceTimestampMs: Long = 0L
)

data class RecordingSpeakerRow(
    val recordingId: String,
    val speakerLabel: String
)

@Dao
interface DriftDao {
    @Query("SELECT * FROM recordings ORDER BY createdAtMs DESC")
    fun observeRecordings(): Flow<List<RecordingEntity>>

    @Query("SELECT * FROM recordings ORDER BY createdAtMs DESC")
    suspend fun getAllRecordingsOnce(): List<RecordingEntity>

    @Query("""
        SELECT DISTINCT r.* FROM recordings r
        LEFT JOIN segments s ON r.id = s.recordingId
        LEFT JOIN meeting_summaries ms ON r.id = ms.recordingId
        LEFT JOIN action_items ai ON r.id = ai.recordingId
        WHERE r.title LIKE '%' || :query || '%'
           OR r.tagLabel LIKE '%' || :query || '%'
           OR s.originalText LIKE '%' || :query || '%'
           OR s.speakerLabel LIKE '%' || :query || '%'
           OR ms.overview LIKE '%' || :query || '%'
           OR ms.participantsCsv LIKE '%' || :query || '%'
           OR ai.owner LIKE '%' || :query || '%'
           OR ai.task LIKE '%' || :query || '%'
           OR ai.deadline LIKE '%' || :query || '%'
        ORDER BY r.createdAtMs DESC
    """)
    fun searchRecordings(query: String): Flow<List<RecordingEntity>>

    @Query("SELECT DISTINCT recordingId, speakerLabel FROM segments ORDER BY speakerLabel ASC")
    fun observeRecordingSpeakers(): Flow<List<RecordingSpeakerRow>>

    @Query("SELECT * FROM segments WHERE recordingId = :recordingId ORDER BY timestampMs ASC, id ASC")
    fun observeSegments(recordingId: String): Flow<List<SegmentEntity>>

    @Query("SELECT * FROM segments WHERE recordingId = :recordingId ORDER BY timestampMs ASC, id ASC")
    suspend fun getSegmentsOnce(recordingId: String): List<SegmentEntity>

    @Query("SELECT * FROM segments ORDER BY timestampMs ASC, id ASC")
    suspend fun getAllSegmentsOnce(): List<SegmentEntity>

    @Query("SELECT * FROM segments WHERE recordingId IN (:recordingIds) ORDER BY timestampMs ASC, id ASC")
    suspend fun getSegmentsForRecordings(recordingIds: List<String>): List<SegmentEntity>

    @Query("SELECT * FROM recordings WHERE id = :id LIMIT 1")
    suspend fun getRecordingById(id: String): RecordingEntity?

    @Query("SELECT * FROM recordings WHERE transcriptionStatus = 'TRANSCRIBING'")
    suspend fun getStuckTranscribingRecordings(): List<RecordingEntity>

    @Query("SELECT * FROM recordings WHERE transcriptionStatus = 'RECORDING'")
    suspend fun getOrphanedActiveRecordings(): List<RecordingEntity>

    @Query("SELECT * FROM meeting_summaries WHERE recordingId = :recordingId LIMIT 1")
    fun observeSummary(recordingId: String): Flow<MeetingSummaryEntity?>

    @Query("SELECT * FROM meeting_summaries WHERE recordingId = :recordingId LIMIT 1")
    suspend fun getSummaryOnce(recordingId: String): MeetingSummaryEntity?

    @Query("SELECT * FROM meeting_summaries")
    fun observeAllSummaries(): Flow<List<MeetingSummaryEntity>>

    @Query("SELECT * FROM meeting_summaries")
    suspend fun getAllSummariesOnce(): List<MeetingSummaryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSummary(summary: MeetingSummaryEntity)

    @Query("SELECT * FROM action_items WHERE recordingId = :recordingId ORDER BY completed ASC, id ASC")
    fun observeActionItems(recordingId: String): Flow<List<ActionItemEntity>>

    @Query("SELECT * FROM action_items WHERE recordingId = :recordingId ORDER BY completed ASC, id ASC")
    suspend fun getActionItemsOnce(recordingId: String): List<ActionItemEntity>

    @Query("SELECT * FROM action_items ORDER BY completed ASC, id DESC")
    fun observeAllActionItems(): Flow<List<ActionItemEntity>>

    @Query("SELECT * FROM action_items ORDER BY completed ASC, id DESC")
    suspend fun getAllActionItemsOnce(): List<ActionItemEntity>

    @Insert
    suspend fun insertActionItems(items: List<ActionItemEntity>)

    @Query("DELETE FROM action_items WHERE recordingId = :recordingId")
    suspend fun deleteActionItemsForRecording(recordingId: String)

    @Query("UPDATE action_items SET completed = :completed WHERE id = :id")
    suspend fun setActionItemCompleted(id: Long, completed: Boolean)

    @Query("""
        UPDATE action_items
        SET owner = :newOwner
        WHERE recordingId = :recordingId AND owner = :oldOwner
    """)
    suspend fun renameActionItemOwner(recordingId: String, oldOwner: String, newOwner: String)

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

    @Query("UPDATE recordings SET transcriptionStatus = :status, validationSummary = :summary WHERE id = :id")
    suspend fun updateStatusWithSummary(id: String, status: String, summary: String?)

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

@Database(
    entities = [
        RecordingEntity::class,
        SegmentEntity::class,
        MeetingSummaryEntity::class,
        ActionItemEntity::class
    ],
    version = 6,
    exportSchema = false
)
abstract class DriftDatabase : RoomDatabase() {
    abstract fun dao(): DriftDao

    companion object {
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE recordings ADD COLUMN tagLabel TEXT")
                db.execSQL("ALTER TABLE recordings ADD COLUMN tagColorHex TEXT")
            }
        }

        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `meeting_summaries` (
                        `recordingId` TEXT NOT NULL,
                        `overview` TEXT NOT NULL,
                        `keyPointsJson` TEXT NOT NULL,
                        `decisionsJson` TEXT NOT NULL,
                        `participantsCsv` TEXT NOT NULL,
                        `engineLabel` TEXT NOT NULL,
                        `generatedAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`recordingId`),
                        FOREIGN KEY(`recordingId`) REFERENCES `recordings`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `action_items` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `recordingId` TEXT NOT NULL,
                        `owner` TEXT NOT NULL,
                        `task` TEXT NOT NULL,
                        `deadline` TEXT NOT NULL,
                        `deadlineIso` TEXT,
                        `completed` INTEGER NOT NULL,
                        `sourceTimestampMs` INTEGER NOT NULL,
                        FOREIGN KEY(`recordingId`) REFERENCES `recordings`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_action_items_recordingId` ON `action_items` (`recordingId`)")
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
                    .addMigrations(MIGRATION_4_5, MIGRATION_5_6)
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { instance = it }
            }
    }
}
