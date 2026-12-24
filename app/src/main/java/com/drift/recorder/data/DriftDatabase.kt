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
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "recordings")
data class RecordingEntity(
    @PrimaryKey val id: String,
    val title: String,
    val createdAtMs: Long,
    val durationMs: Long,
    val inputSource: String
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
    val originalText: String,
    val translatedText: String?,
    val detectedLang: String
)

@Dao
interface DriftDao {
    @Query("SELECT * FROM recordings ORDER BY createdAtMs DESC")
    fun observeRecordings(): Flow<List<RecordingEntity>>

    @Query("""
        SELECT DISTINCT r.* FROM recordings r
        LEFT JOIN segments s ON r.id = s.recordingId
        WHERE r.title LIKE '%' || :query || '%'
           OR s.originalText LIKE '%' || :query || '%'
           OR s.translatedText LIKE '%' || :query || '%'
        ORDER BY r.createdAtMs DESC
    """)
    fun searchRecordings(query: String): Flow<List<RecordingEntity>>

    @Query("SELECT * FROM segments WHERE recordingId = :recordingId ORDER BY timestampMs ASC")
    fun observeSegments(recordingId: String): Flow<List<SegmentEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRecording(recording: RecordingEntity)

    @Query("UPDATE recordings SET durationMs = :durationMs WHERE id = :id")
    suspend fun updateDuration(id: String, durationMs: Long)

    @Insert
    suspend fun insertSegment(segment: SegmentEntity)

    @Query("DELETE FROM recordings WHERE id = :id")
    suspend fun deleteRecording(id: String)
}

@Database(entities = [RecordingEntity::class, SegmentEntity::class], version = 1, exportSchema = false)
abstract class DriftDatabase : RoomDatabase() {
    abstract fun dao(): DriftDao

    companion object {
        @Volatile private var instance: DriftDatabase? = null

        fun get(context: Context): DriftDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    DriftDatabase::class.java,
                    "drift_local.db"
                ).build().also { instance = it }
            }
    }
}
