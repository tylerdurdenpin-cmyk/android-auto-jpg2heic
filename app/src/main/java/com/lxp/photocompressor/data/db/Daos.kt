package com.lxp.photocompressor.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ProcessedFileDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(file: ProcessedFile)

    @Query("SELECT EXISTS(SELECT 1 FROM processed_files WHERE mediaStoreId = :id LIMIT 1)")
    suspend fun isProcessed(id: Long): Boolean

    /** Пачечная проверка: один запрос вместо N (N+1 fix для сканера). */
    @Query("SELECT mediaStoreId FROM processed_files")
    suspend fun allProcessedIds(): List<Long>

    @Query("DELETE FROM processed_files")
    suspend fun clearAll()
}

@Dao
interface CompressionStatDao {
    @Query("SELECT * FROM compression_stats WHERE id = 1")
    fun observe(): Flow<CompressionStat?>

    @Query(
        """
        INSERT INTO compression_stats (id, totalPhotosCompressed, totalBytesSaved)
        VALUES (1, :count, :bytes)
        ON CONFLICT(id) DO UPDATE SET
          totalPhotosCompressed = totalPhotosCompressed + :count,
          totalBytesSaved = totalBytesSaved + :bytes
        """
    )
    suspend fun add(count: Long, bytes: Long)

    @Query("UPDATE compression_stats SET totalPhotosCompressed = 0, totalBytesSaved = 0 WHERE id = 1")
    suspend fun reset()
}

@Dao
interface LogEntryDao {
    @Insert
    suspend fun insert(entry: LogEntry)

    @Query("SELECT * FROM log_entries ORDER BY timestamp DESC LIMIT :limit")
    fun observeRecent(limit: Int = 200): Flow<List<LogEntry>>

    @Query("DELETE FROM log_entries")
    suspend fun clear()
}