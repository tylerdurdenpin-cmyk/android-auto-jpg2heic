package com.lxp.photocompressor.media

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Конвертер JPEG -> HEIC с побайтовым переносом метаданных.
 *
 * Гарантии (требование пользователя — мета первозданно по содержанию и форме):
 *  - Имя файла (без расширения) сохраняется: IMG_0001.jpg -> IMG_0001.heic
 *  - EXIF-блок переносится КАК ЕСТЬ (RawExifBlock -> HeifWriter.addExifData, без перекодировки).
 *  - XMP-пакет вшивается в EXIF-блок как тег 700 (ExifBuilder) и переносится
 *    побайтово вместе с ним через HeifWriter.addExifData.
 *  - Если HEIC не меньше JPEG на 10% — исходник остаётся, HEIC удаляется.
 *  - Motion Photo и (опционально) UltraHDR/gain map — пропускаются.
 */
@Singleton
class JpegToHeicConverter @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    companion object {
        private const val MIN_SAVINGS_RATIO = 0.90 // heicSize >= jpegSize * 0.90 -> откат
        private const val MAX_BITMAP_PIXELS = 250_000_000 // ~250 Мп, защита от OOM
    }

    suspend fun convert(
        uri: Uri,
        fileName: String,
        fileSize: Long,
        settings: com.lxp.photocompressor.data.prefs.AppSettings,
        dryRun: Boolean = false,
        relativePath: String = "DCIM/Camera",
        dateTaken: Long = 0,
        mimeType: String = "image/jpeg",
    ): ConversionResult = withContext(Dispatchers.IO) {
        // 1. Метаданные. PNG не имеет EXIF/APP-маркеров — читаем только размеры
        //    через BitmapFactory, без JpegMetadataReader.
        val metaOrNull: JpegMetadata? = if (mimeType == "image/png") {
            readPngMetadataFromUri(uri)
        } else {
            readMetadataFromUri(uri)
        }
        val meta = metaOrNull ?: return@withContext ConversionResult.Error("Не удалось прочитать метаданные $mimeType")

        // 2. Фильтры
        if (meta.hasMotionVideo) return@withContext ConversionResult.Skipped("Skipped: Motion Photo")
        if (settings.skipUltraHdr && meta.hasGainMap) return@withContext ConversionResult.Skipped("Skipped: UltraHDR (gain map)")
        if (meta.width <= 0 || meta.height <= 0) return@withContext ConversionResult.Error("Не определены размеры изображения")
        if (meta.width.toLong() * meta.height.toLong() > MAX_BITMAP_PIXELS) {
            return@withContext ConversionResult.Error("Слишком большое изображение: ${meta.width}x${meta.height}")
        }

        if (dryRun) {
            val estimatedHeic = (fileSize * 0.55).toLong()
            return@withContext ConversionResult.Success(
                heicUri = uri,
                heicSize = estimatedHeic,
                jpegSize = fileSize,
                savedBytes = (fileSize - estimatedHeic).coerceAtLeast(0),
                exifTransferred = meta.exif != null,
                xmpTransferred = meta.xmp != null,
            )
        }

        // 3. Декодируем bitmap (с inSampleSize-защитой от OOM на 50+ Мп снимках)
        var bitmap: android.graphics.Bitmap? = null
        try {
            bitmap = decodeBitmapFromUri(uri) ?: return@withContext ConversionResult.Error("Не удалось декодировать JPEG")

            // 4. Пишем HEIC во временный кэш
            val cacheDir = File(context.cacheDir, "heic_out").apply { mkdirs() }
            val heicFile = File(cacheDir, "${fileName.substringBeforeLast('.')}.heic")
            heicFile.delete()

            writeHeic(bitmap, heicFile, settings.heicQuality, meta)
            val heicSize = heicFile.length()

            // 5. Порог экономии 10%
            if (heicSize >= (fileSize * MIN_SAVINGS_RATIO).toLong()) {
                heicFile.delete()
                return@withContext ConversionResult.Skipped(
                    "Skipped: Low gain (HEIC ${formatSize(heicSize)} >= JPEG ${formatSize(fileSize)})",
                )
            }

            // 6. Регистрация в MediaStore (RELATIVE_PATH и даты наследуются от исходника)
            val writer = MediaStoreWriter(context)
            val heicUri = writer.insertHeic(
                sourceFileName = fileName,
                heicFile = heicFile,
                sourceUri = uri,
                meta = meta,
                sourceRelativePath = relativePath,
                sourceDateTaken = dateTaken,
            ) ?: return@withContext ConversionResult.Error("MediaStore не принял HEIC")

            ConversionResult.Success(
                heicUri = heicUri,
                heicSize = heicSize,
                jpegSize = fileSize,
                savedBytes = fileSize - heicSize,
                exifTransferred = meta.exif != null,
                xmpTransferred = meta.xmp != null,
            )
        } catch (e: OutOfMemoryError) {
            ConversionResult.Error("OutOfMemoryError: ${e.message}")
        } catch (e: Exception) {
            ConversionResult.Error("Ошибка конвертации: ${e.message}")
        } finally {
            // 7. Освобождаем ресурсы (требование ТЗ)
            runCatching { bitmap?.recycle() }
            runCatching { File(context.cacheDir, "heic_out").listFiles()?.forEach { it.delete() } }
        }
    }

    // region private

    private fun readMetadataFromUri(uri: Uri): JpegMetadata? = try {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            // FileDescriptor -> FileInputStream -> BufferedInputStream
            // (File не принимает FileDescriptor; mark/reset не нужен — дамп один проход)
            java.io.FileInputStream(pfd.fileDescriptor).use { fis ->
                JpegMetadataReader.read(java.io.BufferedInputStream(fis))
            }
        }
    } catch (_: Exception) {
        null
    }

    /**
     * PNG не имеет EXIF/APP-маркеров — JpegMetadataReader его не поймёт.
     * Читаем только размеры через BitmapFactory; exif/xmp остаются null,
     * motion/gainmap-фильтры для PNG неприменимы (всегда false).
     */
    private fun readPngMetadataFromUri(uri: Uri): JpegMetadata? {
        return try {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                android.graphics.BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            JpegMetadata(
                width = bounds.outWidth,
                height = bounds.outHeight,
                exif = null,
                xmp = null,
                hasMotionVideo = false,
                hasGainMap = false,
                exifOrientation = 1,
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeBitmapFromUri(uri: Uri): android.graphics.Bitmap? {
        return try {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                android.graphics.BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val targetPixels = 100_000_000
            val actual = bounds.outWidth.toLong() * bounds.outHeight.toLong()
            var sample = 1
            if (actual > targetPixels) {
                sample = Math.sqrt((actual.toDouble() / targetPixels)).toInt().coerceAtLeast(1)
            }

            val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                android.graphics.BitmapFactory.decodeFileDescriptor(pfd.fileDescriptor, null, opts)
            }
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Пишет HEIC через аппаратный кодировщик (androidx.heifwriter).
     * EXIF-блок переносится побайтово через addExifData — без перекодировки.
     * XMP-пакет (если был) вшивается в EXIF-блок как тег 700 до передачи
     * в addExifData — так вся мета переносится одним побайтовым блоком.
     *
     * ВАЖНО (правки по ревью): setRotation НЕ вызываем.
     * Ориентация уже живёт в перенесённом EXIF-блоке (тег Orientation),
     * и просмотрщики применяют её сами. setRotation писал бы HEIF-бокс irot —
     * часть просмотрщиков применила бы ОБА поворота и перевернула фото.
     * Если на реальном устройстве галерея Vivo всё же игнорирует EXIF-Oriention —
     * раскомментировать ниже и проверить (см. TODO).
     */
    private fun writeHeic(
        bitmap: android.graphics.Bitmap,
        outFile: File,
        quality: Int,
        meta: JpegMetadata,
    ) {
        // Вшиваем XMP в EXIF-блок (побайтовый тег 700), если он был и EXIF есть
        val exifBlock = meta.exif?.let { exif ->
            ExifBuilder.embedXmp(exif.bytes, meta.xmp)
        }

        val writer = androidx.heifwriter.HeifWriter.Builder(
            outFile.absolutePath,
            bitmap.width,
            bitmap.height,
            androidx.heifwriter.HeifWriter.INPUT_MODE_BITMAP,
        )
            .setQuality(quality)
            .build()

        writer.use { w ->
            w.start()
            w.addBitmap(bitmap)
            // Побайтовый перенос EXIF (Exif\0\0 + TIFF header, теперь с XMP-тегом 700)
            exifBlock?.let { block ->
                w.addExifData(0, block, 0, block.size)
            }
            // TODO(device-check): если галерея OriginOS показывает вертикальные фото
            // боком — вернуть setRotation(meta.exifOrientation) здесь.
            w.stop(5000)
        }
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1_000_000_000 -> String.format("%.2f ГБ", bytes / 1_000_000_000.0)
        bytes >= 1_000_000 -> String.format("%.1f МБ", bytes / 1_000_000.0)
        bytes >= 1_000 -> String.format("%.1f КБ", bytes / 1_000.0)
        else -> "$bytes Б"
    }

    // endregion
}