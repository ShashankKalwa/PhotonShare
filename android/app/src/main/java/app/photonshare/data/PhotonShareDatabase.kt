package app.photonshare.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "transfer_sessions")
data class TransferSessionEntity(
    @PrimaryKey val transferId: String,
    val role: String,
    val mode: String,
    val state: String,
    val manifestJson: String?,
    val completedSegmentsCsv: String,
    val bytesVerified: Long,
    val resumeOffset: Long,
    val resumeCount: Int,
    val overheadBytes: Long,
    val extraSymbols: Int,
    val avgBytesPerSec: Double,
    val verifiedSha256Match: Boolean?,
    val errorMessage: String?,
    val createdAt: Long,
    val updatedAt: Long
)

@Entity(tableName = "transfer_history")
data class TransferHistoryEntity(
    @PrimaryKey val id: String,
    val transferId: String,
    val role: String,
    val mode: String,
    val fileNamesSummary: String,
    val totalBytes: Long,
    val finalStatus: String,
    val verified: Boolean,
    val resumeCount: Int,
    val avgBytesPerSec: Double,
    val overheadBytes: Long,
    val durationMs: Long,
    val finishedAt: Long,
    val errorMessage: String?
)

@Dao
interface TransferSessionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(session: TransferSessionEntity)

    @Query("SELECT * FROM transfer_sessions WHERE transferId = :transferId LIMIT 1")
    suspend fun getById(transferId: String): TransferSessionEntity?

    @Query("SELECT * FROM transfer_sessions ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<TransferSessionEntity>>

    @Query("DELETE FROM transfer_sessions WHERE transferId = :transferId")
    suspend fun deleteById(transferId: String)

    @Query("DELETE FROM transfer_sessions WHERE updatedAt < :cutoffMs AND state NOT IN ('TRANSFERRING', 'VERIFYING')")
    suspend fun pruneExpired(cutoffMs: Long): Int
}

@Dao
interface TransferHistoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: TransferHistoryEntity)

    @Query("SELECT * FROM transfer_history ORDER BY finishedAt DESC")
    fun observeAll(): Flow<List<TransferHistoryEntity>>

    @Query("DELETE FROM transfer_history")
    suspend fun clearAll()
}

@Database(
    entities = [TransferSessionEntity::class, TransferHistoryEntity::class],
    version = 1,
    exportSchema = false
)
abstract class PhotonShareDatabase : RoomDatabase() {
    abstract fun sessionDao(): TransferSessionDao
    abstract fun historyDao(): TransferHistoryDao

    companion object {
        @Volatile
        private var instance: PhotonShareDatabase? = null

        fun getInstance(context: Context): PhotonShareDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    PhotonShareDatabase::class.java,
                    "photonshare.db"
                ).build().also { instance = it }
            }
    }
}
