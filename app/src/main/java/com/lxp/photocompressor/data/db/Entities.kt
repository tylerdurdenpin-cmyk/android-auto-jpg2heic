package com.lxp.photocompressor.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Уже обработанные файлы (по MediaStore ID + пути),
 * чтобы не проверять их повторно при каждом запуске.
 *
 * Unique-индекс на mediaStoreId: повторная вставка одного и того же
 * файла (dry-run, ретрай, смена решения) не плодит дубликаты строк.
 */
@Entity(tableName = "processed_files", indices = [Index(value = ["mediaStoreId"], unique = true)])
data class ProcessedFile(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val mediaStoreId: Long,
    val uriPath: String,
    val processedAt: Long = System.currentTimeMillis(),
)

/** Агрегированная статистика сжатия. */
@Entity(tableName = "compression_stats")
data class CompressionStat(
    @PrimaryKey val id: Int = 1, // singleton
    val totalPhotosCompressed: Long = 0,
    val totalBytesSaved: Long = 0,
)

/** Запись журнала (для экрана/шторки логов). */
@Entity(tableName = "log_entries")
data class LogEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestamp: Long = System.currentTimeMillis(),
    val fileName: String,
    val status: String, // Compressed / Skipped: ... / Error
    val detail: String, // "8.4MB -> 3.1MB"
)