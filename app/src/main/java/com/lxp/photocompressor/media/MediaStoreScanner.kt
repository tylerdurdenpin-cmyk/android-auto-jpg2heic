package com.lxp.photocompressor.media

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.lxp.photocompressor.data.db.ProcessedFileDao
import com.lxp.photocompressor.data.prefs.AppSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** Кандидат на сжатие: одна строка MediaStore. */
data class PhotoCandidate(
    val id: Long,
    val uri: Uri,
    val fileName: String,
    val size: Long,
    /** MIME-тип (image/jpeg или image/png) — конвертер выбирает парсер по нему. */
    val mimeType: String,
    /** Относительный путь (напр. "DCIM/Camera/" или "Pictures/Screenshots/"). */
    val relativePath: String,
    /** Дата съёмки, мс; fallback на DATE_MODIFIED/DATE_ADDED, если DATE_TAKEN=0. */
    val dateTaken: Long,
    val isScreenshot: Boolean,
)

/**
 * Сканер через MediaStore.Images.Media.
 *
 * Правила отбора (ТЗ + правки по ревью):
 *  - Камера: DCIM/Camera, image/jpeg (или image/png если включён тумблер скриншотов);
 *  - Скриншоты: Pictures/Screenshots и DCIM/Screenshots, image/png (реже jpeg);
 *  - Пропуск файлов моложе N часов (защита автовыгрузки в облако);
 *    при DATE_TAKEN=0 fallback на DATE_MODIFIED/DATE_ADDED (иначе свежий файл
 *    с нулевой датой проигнорирует фильтр возраста и сожмётся сразу);
 *  - Пропуск уже обработанных (Room processed_files);
 *  - LIMIT не в sortOrder (MediaProvider кидает IllegalArgumentException),
 *    а через cursor.count() и явный LIMIT в запросе отдельно.
 */
@Singleton
class MediaStoreScanner @Inject constructor(
    @ApplicationContext private val context: Context,
    private val processedDao: ProcessedFileDao,
) {
    companion object {
        private const val CAMERA_PATH = "DCIM/Camera"
        private const val SCREENSHOT_NAME_HINT = "Screenshot"
        private const val SCREENSHOT_PATH = "Pictures/Screenshots"

        /** Медиа-расширения для таблички по папке (txt/xmp/служебные не считаются). */
        private val MEDIA_EXTENSIONS = setOf(
            "jpg", "jpeg", "png", "heic", "heif", "webp", "gif", "bmp", "dng", "raw", "cr2", "cr3", "nef", "arw", "orf", "rw2",
            "mp4", "m4v", "3gp", "mov", "mkv", "webm", "avi",
        )
    }

    /**
     * Поток кандидатов на сжатие. Фильтры применяются на лету.
     * @param limit максимум файлов за один проход (защита от перегрузки).
     * @param includeFresh если true — НЕ фильтровать по дате добавления
     *   (для триггерного режима "сразу после съёмки").
     */
    fun scanCandidates(
        settings: AppSettings,
        limit: Int = 500,
        includeFresh: Boolean = false,
    ): Flow<PhotoCandidate> = flow {
        // includeFresh=true → cutoff = Long.MAX_VALUE: фильтр по дате добавления
        // полностью отключён. НЕ 0L — иначе dateTaken > 0 истина для всех фото
        // после 1970 и цикл отбросит ВСЕ.
        val cutoff = if (includeFresh) Long.MAX_VALUE else System.currentTimeMillis()

        // Один запрос всех обработанных ID вместо N+1 (isProcessed на каждый кандидат)
        val processedIds = processedDao.allProcessedIds().toHashSet()

        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_MODIFIED,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.MIME_TYPE,
        )

        // JPEG из камеры; при включённом тумблере — ещё и PNG-скриншоты
        val mimeTypes = mutableListOf("image/jpeg")
        if (!settings.skipScreenshots) mimeTypes += "image/png"
        val mimeSelection = mimeTypes.joinToString(" OR ") { "${MediaStore.Images.Media.MIME_TYPE} = ?" }

        val pathSelection = buildString {
            append("(${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?")
            if (!settings.skipScreenshots) {
                append(" OR ${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?")
                append(" OR ${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?")
            }
            append(")")
        }
        val args = mutableListOf<String>()
        args += mimeTypes
        args += "$CAMERA_PATH%"
        if (!settings.skipScreenshots) {
            args += "$SCREENSHOT_PATH%"
            args += "DCIM/Screenshots%"
        }

        // ВАЖНО: mimeSelection ОБЯЗАТЕЛЬНО в скобках — иначе OR/AND приоритет
        // сломает фильтр пути и приложение начнёт сжимать ВСЕ jpg на телефоне.
        // LIMIT в sortOrder запрещён MediaProvider (IllegalArgumentException) —
        // ограничение через count < limit в цикле.
        context.contentResolver.query(
            collection,
            projection,
            "($mimeSelection) AND $pathSelection",
            args.toTypedArray(),
            "${MediaStore.Images.Media.DATE_TAKEN} DESC",
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
            val dateTakenCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
            val dateModifiedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)
            val dateAddedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
            val relCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)

            var count = 0
            while (cursor.moveToNext() && count < limit) {
                val id = cursor.getLong(idCol)
                val name = cursor.getString(nameCol) ?: continue
                val size = cursor.getLong(sizeCol)
                val relPath = cursor.getString(relCol) ?: CAMERA_PATH
                val mime = cursor.getString(mimeCol) ?: "image/jpeg"

                // Дата: DATE_TAKEN (мс), fallback DATE_MODIFIED/DATE_ADDED (сек -> мс)
                var dateTaken = cursor.getLong(dateTakenCol)
                if (dateTaken <= 0) {
                    val modifiedSec = cursor.getLong(dateModifiedCol)
                    val addedSec = cursor.getLong(dateAddedCol)
                    dateTaken = if (modifiedSec > 0) modifiedSec * 1000L else addedSec * 1000L
                }

                // Фильтр возраста (не мешаем автовыгрузке в облако)
                if (dateTaken > cutoff) continue

                // Скриншоты: исключаем, если включён пропуск и имя/путь указывает на скриншот
                val isScreenshot = name.contains(SCREENSHOT_NAME_HINT, ignoreCase = true) ||
                    relPath.contains("Screenshots", ignoreCase = true)
                if (isScreenshot && settings.skipScreenshots) continue

                // Уже обработанные — пропускаем (Room, один HashSet вместо N запросов)
                if (id in processedIds) continue

                emit(
                    PhotoCandidate(
                        id = id,
                        uri = Uri.withAppendedPath(collection, id.toString()),
                        fileName = name,
                        size = size,
                        mimeType = mime,
                        relativePath = relPath,
                        dateTaken = dateTaken,
                        isScreenshot = isScreenshot,
                    ),
                )
                count++
            }
        }
    }.flowOn(Dispatchers.IO)

    /** Последние N JPEG-файлов (для кнопки «Пробный прогон 10 последних»). */
    suspend fun latestJpegs(limit: Int = 10): List<PhotoCandidate> = withContext(Dispatchers.IO) {
        val result = mutableListOf<PhotoCandidate>()
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_MODIFIED,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.MIME_TYPE,
        )
        val selection = "${MediaStore.Images.Media.MIME_TYPE} = ? AND ${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
        val args = arrayOf("image/jpeg", "$CAMERA_PATH%")

        // LIMIT в sortOrder запрещён MediaProvider — ограничение через result.size
        context.contentResolver.query(
            collection,
            projection,
            selection,
            args,
            "${MediaStore.Images.Media.DATE_TAKEN} DESC",
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
            val dateTakenCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
            val dateModifiedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)
            val dateAddedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
            val relCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)

            while (cursor.moveToNext() && result.size < limit) {
                val id = cursor.getLong(idCol)
                var dateTaken = cursor.getLong(dateTakenCol)
                if (dateTaken <= 0) {
                    val modifiedSec = cursor.getLong(dateModifiedCol)
                    val addedSec = cursor.getLong(dateAddedCol)
                    dateTaken = if (modifiedSec > 0) modifiedSec * 1000L else addedSec * 1000L
                }
                result += PhotoCandidate(
                    id = id,
                    uri = Uri.withAppendedPath(collection, id.toString()),
                    fileName = cursor.getString(nameCol) ?: "unknown",
                    size = cursor.getLong(sizeCol),
                    mimeType = cursor.getString(mimeCol) ?: "image/jpeg",
                    relativePath = cursor.getString(relCol) ?: CAMERA_PATH,
                    dateTaken = dateTaken,
                    isScreenshot = false,
                )
            }
        }
        result
    }

    /** Количество кандидатов (для UI "в очереди сейчас"). */
    suspend fun countCandidates(settings: AppSettings): Int = withContext(Dispatchers.IO) {
        var count = 0
        scanCandidates(settings, limit = 10_000).collect { count++ }
        count
    }

    /**
     * Статистика по всем медиафайлам в папке камеры (DCIM/Camera, все
     * подпапки): общий размер и размер по каждому расширению.
     * txt/xmp/служебные не считаются — только типовые медиа-расширения.
     */
    suspend fun folderStats(): FolderStats = withContext(Dispatchers.IO) {
        val total = mutableMapOf<String, Long>()
        var totalBytes = 0L
        val collections = listOf(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL),
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL),
        )
        for (collection in collections) {
            val projection = arrayOf(
                MediaStore.Files.FileColumns.DISPLAY_NAME,
                MediaStore.Files.FileColumns.SIZE,
            )
            val selection = "${MediaStore.Files.FileColumns.RELATIVE_PATH} LIKE ?"
            context.contentResolver.query(
                collection,
                projection,
                selection,
                arrayOf("$CAMERA_PATH%"),
                null,
            )?.use { cursor ->
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol) ?: continue
                    val size = cursor.getLong(sizeCol)
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (ext.isEmpty() || !MEDIA_EXTENSIONS.contains(ext)) continue
                    total[ext] = (total[ext] ?: 0L) + size
                    totalBytes += size
                }
            }
        }
        FolderStats(totalBytes = totalBytes, byExtension = total.toMap())
    }
}

/** Итог по папке камеры: общий размер и по расширениям. */
data class FolderStats(
    val totalBytes: Long,
    val byExtension: Map<String, Long>,
)