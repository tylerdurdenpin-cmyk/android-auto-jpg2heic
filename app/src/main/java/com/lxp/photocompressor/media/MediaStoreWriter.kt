package com.lxp.photocompressor.media

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Регистрация HEIC в MediaStore.
 *
 * Правки по ревью:
 *  - RELATIVE_PATH наследуется от исходного файла (а не жёстко "DCIM/Camera"),
 *    чтобы вложенные папки (DCIM/Camera/Burst) не терялись;
 *  - DATE_TAKEN/DATE_MODIFIED копируются из исходника (иначе фото без
 *    DateTimeOriginal в EXIF улетают в "Сегодня" в галерее);
 *  - проверка дубликата имени: если .heic с таким именем уже есть —
 *    добавляем суффикс (_1, _2, ...), а не перезаписываем/не падаем.
 *
 * Гарантия сохранения имени: IMG_0001.jpg -> IMG_0001.heic (DISPLAY_NAME = тот же stem).
 * EXIF (и вшитый в него XMP-тег 700) переносится побайтово внутри HeifWriter
 * (см. JpegToHeicConverter.writeHeic), здесь только копирование байт в MediaStore.
 */
@Singleton
class MediaStoreWriter @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    /**
     * Копирует готовый HEIC-файл в MediaStore. Возвращает URI нового объекта
     * или null, если вставить не удалось.
     */
    fun insertHeic(
        sourceFileName: String,
        heicFile: File,
        sourceUri: Uri,
        meta: JpegMetadata,
        sourceRelativePath: String,
        sourceDateTaken: Long,
    ): Uri? {
        val stem = sourceFileName.substringBeforeLast('.')
        val resolver = context.contentResolver
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)

        // Проверяем дубликаты имени и добавляем суффикс при необходимости
        var newFileName = "$stem.heic"
        var suffix = 1
        while (fileExists(collection, resolver, newFileName, sourceRelativePath)) {
            newFileName = "${stem}_$suffix.heic"
            suffix++
            if (suffix > 100) return null // защита от бесконечного цикла
        }

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, newFileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/heic")
            put(MediaStore.Images.Media.RELATIVE_PATH, sourceRelativePath)
            put(MediaStore.Images.Media.SIZE, heicFile.length())
            put(MediaStore.Images.Media.IS_PENDING, 1)
            // Копируем даты (иначе галерея сортирует по "сегодня")
            if (sourceDateTaken > 0) {
                put(MediaStore.Images.Media.DATE_TAKEN, sourceDateTaken)
                put(MediaStore.Images.Media.DATE_ADDED, sourceDateTaken / 1000)
                put(MediaStore.Images.Media.DATE_MODIFIED, sourceDateTaken / 1000)
            }
        }

        val heicUri = resolver.insert(collection, values) ?: return null

        return try {
            resolver.openOutputStream(heicUri)?.use { out ->
                heicFile.inputStream().use { input -> input.copyTo(out) }
            } ?: error("Не удалось открыть OutputStream для $heicUri")

            // Помечаем объект завершённым
            resolver.update(
                heicUri,
                ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) },
                null,
                null,
            )
            heicUri
        } catch (e: Exception) {
            runCatching { resolver.delete(heicUri, null, null) }
            null
        }
    }

    /** Есть ли уже файл с таким именем в той же папке. */
    private fun fileExists(
        collection: Uri,
        resolver: android.content.ContentResolver,
        fileName: String,
        relativePath: String,
    ): Boolean {
        val projection = arrayOf(MediaStore.Images.Media._ID)
        val selection = "${MediaStore.Images.Media.DISPLAY_NAME} = ? AND ${MediaStore.Images.Media.RELATIVE_PATH} = ?"
        val args = arrayOf(fileName, relativePath)
        resolver.query(collection, projection, selection, args, null)?.use { cursor ->
            return cursor.count > 0
        }
        return false
    }
}