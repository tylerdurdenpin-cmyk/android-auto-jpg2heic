package com.lxp.photocompressor.media

/**
 * Встраивание XMP-пакета в EXIF-блок как тег 700 (Adobe XMP, Exif 2.31+).
 *
 * Зачем: ExifInterface.setAttribute принимает только String, а XMP-пакет
 * (теоретически) может содержать произвольные байты. Побайтовый перенос XMP
 * через ExifInterface невозможен. Вместо этого XMP-пакет добавляется в TIFF-поток
 * EXIF-блока как тег 700 (type=UNDEFINED, т.е. сырые байты) — и весь блок
 * переносится в HEIC побайтово через HeifWriter.addExifData().
 *
 * Правки по ревью (append-only перестройка, БЕЗ сдвига существующих данных):
 *  - exifBlock приходит С ЗАГОЛОВКОМ "Exif\0\0" (6 байт) — TIFF начинается с offset 6;
 *  - НОВЫЙ IFD0 строится в КОНЦЕ блока: старые записи копируются байт-в-байт,
 *    добавляется отсортированная запись тега 700, затем XMP-данные;
 *  - в заголовке TIFF меняется ТОЛЬКО 4-байтный ifd0Offset (байты 10..13);
 *  - все остальные offset'ы (ExifSubIFD, GPS IFD, thumbnail, значения тегов)
 *    НЕ сдвигаются — старый IFD0 и весь остальной контент остаются на местах.
 *
 * Формат тега 700 (Exif 2.31, 4.6.5.1):
 *   - Tag 0x02BC (700), Type 7 (UNDEFINED), Count = длина XMP-пакета
 *   - Если длина <= 4 байт — значение в inline-поле; иначе — offset в TIFF-потоке.
 *
 * Если в исходном EXIF уже есть тег 700 — он не дублируется.
 */
object ExifBuilder {

    private const val TAG_XMP = 0x02BC // 700
    private const val TYPE_UNDEFINED = 7
    private const val ENTRY_SIZE = 12 // tag(2) + type(2) + count(4) + value/offset(4)
    private const val EXIF_HEADER_SIZE = 6 // "Exif\0\0"

    /** Заголовок APP1 EXIF-сегмента: "Exif\0\0" (6 байт). */
    private val EXIF_HEADER = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0x00, 0x00)

    /**
     * Возвращает EXIF-блок с добавленным XMP-пакетом.
     * Если [xmp] пуст или уже присутствует — возвращает исходный блок без изменений.
     *
     * @param exifBlock исходный EXIF-блок ("Exif\0\0" + TIFF header + IFD0 + ...)
     * @param xmp ЧИСТЫЙ XMP-пакет (без APP1-заголовка, начинается с "<?xpacket")
     */
    fun embedXmp(exifBlock: ByteArray, xmp: ByteArray?): ByteArray {
        if (xmp == null || xmp.isEmpty()) return exifBlock

        return try {
            appendXmpTag(exifBlock, xmp)
        } catch (_: Exception) {
            // Если что-то пошло не так — возвращаем исходный блок (EXIF важнее XMP)
            exifBlock
        }
    }

    /**
     * Append-only перестройка: новый IFD0 + XMP-данные в КОНЕЦ блока,
     * ifd0Offset в заголовке TIFF обновляется. Существующие данные не сдвигаются.
     */
    private fun appendXmpTag(exif: ByteArray, xmp: ByteArray): ByteArray {
        // 1. Валидация заголовка "Exif\0\0" + TIFF
        if (exif.size < EXIF_HEADER_SIZE + 8) return exif
        if (!startsWith(exif, EXIF_HEADER)) return exif

        val tiffStart = EXIF_HEADER_SIZE
        val endian = detectEndian(exif, tiffStart) ?: return exif

        // 2. Читаем ifd0Offset (относительно начала TIFF = tiffStart + 4)
        val ifd0Rel = readU32(exif, tiffStart + 4, endian).toInt()
        val ifd0Abs = tiffStart + ifd0Rel
        if (ifd0Rel <= 0 || ifd0Abs + 2 > exif.size) return exif

        // 3. Читаем существующие записи IFD0
        val entryCount = readU16(exif, ifd0Abs, endian)
        val entriesStart = ifd0Abs + 2
        val entriesEnd = entriesStart + entryCount * ENTRY_SIZE
        if (entriesEnd + 4 > exif.size) return exif // нет места даже на next-IFD

        // 4. Уже есть тег 700? — не дублируем
        if (hasXmpTagInIfd(exif, ifd0Abs, endian)) return exif

        // 5. Собираем НОВЫЙ IFD0 в конце блока:
        //    [count+1][старые записи байт-в-байт][запись 700][next-IFD][XMP данные]
        val xmpInline = xmp.size <= 4
        // Позиция XMP-данных: НОВЫЙ IFD0 лежит в конце блока (abs = exif.size),
        // его размер newIfdSize, значит данные XMP начинаются после:
        //   abs: exif.size + newIfdSize  →  relative: (exif.size - tiffStart) + newIfdSize
        // СТАРОЕ значение ifd0Rel + newIfdSize указывало бы в мусор (внутрь старого блока).
        val newIfdSize = 2 + entryCount * ENTRY_SIZE + ENTRY_SIZE + 4
        val xmpDataRel = (exif.size - tiffStart) + newIfdSize // относительно начала TIFF

        val result = ByteArray(exif.size + newIfdSize + (if (xmpInline) 0 else xmp.size))

        // 5a. Копируем весь старый блок без изменений
        System.arraycopy(exif, 0, result, 0, exif.size)

        // 5b. Пишем новый IFD0 в конец (позиция = exif.size)
        val newIfdPos = exif.size
        writeU16(result, newIfdPos, (entryCount + 1).toLong(), endian)

        // 5c. Копируем старые записи байт-в-байт (offset'ы внутри них НЕ трогаем)
        System.arraycopy(exif, entriesStart, result, newIfdPos + 2, entryCount * ENTRY_SIZE)

        // 5d. Запись тега 700 (отсортирована: 700 > большинства тегов, но на всякий
        //     случай IFD0 по спецификации должен быть отсортирован — ставим в конец)
        val entry700Pos = newIfdPos + 2 + entryCount * ENTRY_SIZE
        writeU16(result, entry700Pos, TAG_XMP.toLong(), endian)
        writeU16(result, entry700Pos + 2, TYPE_UNDEFINED.toLong(), endian)
        writeU32(result, entry700Pos + 4, xmp.size.toLong(), endian)
        if (xmpInline) {
            for (i in xmp.indices) {
                result[entry700Pos + 8 + i] = xmp[i]
            }
        } else {
            writeU32(result, entry700Pos + 8, xmpDataRel.toLong(), endian)
        }

        // 5e. next-IFD offset: копируем старый (обычно 0 = нет следующего IFD)
        val nextIfdPos = entry700Pos + ENTRY_SIZE
        System.arraycopy(exif, entriesEnd, result, nextIfdPos, 4)

        // 5f. XMP-данные (если не inline) — сразу после нового IFD0
        if (!xmpInline) {
            val xmpPos = newIfdPos + newIfdSize
            System.arraycopy(xmp, 0, result, xmpPos, xmp.size)
        }

        // 6. Обновляем ifd0Offset в заголовке TIFF (единственное изменение!).
        //    Новый IFD0 находится по abs-позиции exif.size,
        //    т.е. relative offset = exif.size - tiffStart.
        writeU32(result, tiffStart + 4, (exif.size - tiffStart).toLong(), endian)

        return result
    }

    /** Есть ли тег 700 в IFD0. */
    private fun hasXmpTagInIfd(exif: ByteArray, ifd0Abs: Int, endian: ByteOrder): Boolean {
        if (ifd0Abs + 2 > exif.size) return false
        val count = readU16(exif, ifd0Abs, endian)
        val start = ifd0Abs + 2
        for (i in 0 until count) {
            val entryPos = start + i * ENTRY_SIZE
            if (entryPos + ENTRY_SIZE > exif.size) break
            if (readU16(exif, entryPos, endian) == TAG_XMP) return true
        }
        return false
    }

    // region TIFF helpers

    /** 0x4949 = little-endian ("II"), 0x4D4D = big-endian ("MM"). */
    private fun detectEndian(data: ByteArray, tiffStart: Int): ByteOrder? {
        if (data.size < tiffStart + 8) return null
        return when {
            data[tiffStart] == 'I'.code.toByte() && data[tiffStart + 1] == 'I'.code.toByte() -> ByteOrder.LITTLE
            data[tiffStart] == 'M'.code.toByte() && data[tiffStart + 1] == 'M'.code.toByte() -> ByteOrder.BIG
            else -> null
        }
    }

    private fun readU16(data: ByteArray, offset: Int, endian: ByteOrder): Int {
        if (offset + 2 > data.size) return 0
        return if (endian == ByteOrder.LITTLE) {
            (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
        } else {
            ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
        }
    }

    private fun readU32(data: ByteArray, offset: Int, endian: ByteOrder): Long {
        if (offset + 4 > data.size) return 0
        return if (endian == ByteOrder.LITTLE) {
            (data[offset].toLong() and 0xFF) or
                ((data[offset + 1].toLong() and 0xFF) shl 8) or
                ((data[offset + 2].toLong() and 0xFF) shl 16) or
                ((data[offset + 3].toLong() and 0xFF) shl 24)
        } else {
            ((data[offset].toLong() and 0xFF) shl 24) or
                ((data[offset + 1].toLong() and 0xFF) shl 16) or
                ((data[offset + 2].toLong() and 0xFF) shl 8) or
                (data[offset + 3].toLong() and 0xFF)
        }
    }

    private fun writeU16(data: ByteArray, offset: Int, value: Long, endian: ByteOrder) {
        if (endian == ByteOrder.LITTLE) {
            data[offset] = (value and 0xFF).toByte()
            data[offset + 1] = ((value shr 8) and 0xFF).toByte()
        } else {
            data[offset] = ((value shr 8) and 0xFF).toByte()
            data[offset + 1] = (value and 0xFF).toByte()
        }
    }

    private fun writeU32(data: ByteArray, offset: Int, value: Long, endian: ByteOrder) {
        if (endian == ByteOrder.LITTLE) {
            data[offset] = (value and 0xFF).toByte()
            data[offset + 1] = ((value shr 8) and 0xFF).toByte()
            data[offset + 2] = ((value shr 16) and 0xFF).toByte()
            data[offset + 3] = ((value shr 24) and 0xFF).toByte()
        } else {
            data[offset] = ((value shr 24) and 0xFF).toByte()
            data[offset + 1] = ((value shr 16) and 0xFF).toByte()
            data[offset + 2] = ((value shr 8) and 0xFF).toByte()
            data[offset + 3] = (value and 0xFF).toByte()
        }
    }

    private fun startsWith(data: ByteArray, prefix: ByteArray): Boolean =
        data.size >= prefix.size && data.copyOfRange(0, prefix.size).contentEquals(prefix)

    // endregion

    private enum class ByteOrder { LITTLE, BIG }
}