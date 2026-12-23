package com.lxp.photocompressor.media

import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/**
 * Сырой EXIF/TIFF-блок JPEG: байты, начинающиеся с "Exif\0\0" + TIFF header.
 * Хранится как есть и переносится в HEIC без перекодировки (требование: мета первозданно).
 */
data class RawExifBlock(
    val bytes: ByteArray,
    val offset: Int,
    val length: Int,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        other as RawExifBlock
        return offset == other.offset && length == other.length && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int = 31 * (31 * bytes.contentHashCode() + offset) + length
}

/** Полный дамп метаданных JPEG для переноса в HEIC. */
data class JpegMetadata(
    /** APP1 "Exif\0\0" блок КАК ЕСТЬ (включая TIFF-заголовок) — переносится побайтно. */
    val exif: RawExifBlock?,
    /** ЧИСТЫЙ XMP-пакет (без 29-байтного APP1-заголовка "http://ns.adobe.com/xap/1.0/\0"). */
    val xmp: ByteArray?,
    /** Motion Photo: XMP-признаки (GCamera:MotionPhoto/MicroVideo) или MPF в APP2. */
    val hasMotionVideo: Boolean,
    val width: Int,
    val height: Int,
    val exifOrientation: Int,
    /** UltraHDR/gain map: XMP hdrgm:/Item:Semantic="GainMap" или MPF MultiFrameOffset. */
    val hasGainMap: Boolean,
)

/**
 * Читатель метаданных JPEG.
 *
 * Правки по ревью:
 *  - mark/reset убраны (FileInputStream их не поддерживает; дамп не нужен дальше);
 *  - MPF ищется в APP2 (0xFFE2 "MPF"), а не в APP1;
 *  - Motion Photo определяется по XMP-признакам (GCamera:MotionPhoto,
 *    GCamera:MicroVideo, Container:Directory) — как у Google Camera и Vivo Live Photo;
 *  - gain map — по XMP hdrgm: / Item:Semantic="GainMap" (Android UltraHDR);
 *  - XMP очищается от APP1-заголовка перед возвратом (для вшивания в тег 700).
 */
object JpegMetadataReader {

    private const val MAX_APP_SCAN = 64

    private val EXIF_HEADER = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0x00) // "Exif\0"
    private val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000"
        .toByteArray(Charsets.US_ASCII)
    private val MPF_HEADER = "MPF\u0000".toByteArray(Charsets.US_ASCII) // APP2 "MPF\0"

    fun read(file: File): JpegMetadata? {
        if (!file.exists() || file.length() < 4) return null
        return try {
            FileInputStream(file).use { read(it) }
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        }
    }

    fun read(input: InputStream): JpegMetadata? {
        return try {
            val soi = readU2(input) ?: return null
            if (soi != 0xFFD8) return null

            var exif: RawExifBlock? = null
            var xmp: ByteArray? = null
            var motion = false
            var gainMap = false
            var mpf = false
            var width = 0
            var height = 0
            var scanned = 0
            var sos = false

            while (scanned < MAX_APP_SCAN && !sos) {
                scanned++
                val b = input.read()
                if (b < 0) break
                if (b != 0xFF) continue // fill-байты
                val marker = input.read()
                if (marker < 0) break

                when {
                    // Маркеры без длины
                    marker == 0x01 || marker in 0xD0..0xD7 -> continue
                    marker == 0xD8 -> continue // SOI (вдруг повтор)
                    marker == 0xD9 -> break // EOI
                    marker == 0xDA -> sos = true // SOS — конец метаданных
                    // SOF0/1/2/3/5/6/7/9/10/11/13/14/15 — размеры кадра
                    marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC -> {
                        val len = readU2(input) ?: break
                        val frame = ByteArray((len - 2).coerceAtLeast(0))
                        if (!readFully(input, frame)) break
                        if (frame.size >= 5) {
                            height = u16(frame, 1)
                            width = u16(frame, 3)
                        }
                    }
                    // APPn
                    marker in 0xE0..0xEF -> {
                        val len = readU2(input) ?: break
                        if (len < 2) break
                        val body = ByteArray(len - 2)
                        if (!readFully(input, body)) break
                        when (marker) {
                            0xE1 -> { // APP1: EXIF или XMP
                                when {
                                    startsWith(body, EXIF_HEADER) -> {
                                        exif = RawExifBlock(body.copyOf(), 0, body.size)
                                    }
                                    startsWith(body, XMP_HEADER) -> {
                                        // ЧИСТЫЙ XMP: отрезаем 29-байтный APP1-заголовок
                                        val clean = body.copyOfRange(XMP_HEADER.size, body.size)
                                        xmp = clean
                                        motion = motion || hasMotionXmp(clean)
                                        gainMap = gainMap || hasGainMapXmp(clean)
                                    }
                                }
                            }
                            0xE2 -> { // APP2: MPF (Multi-Picture Format)
                                if (startsWith(body, MPF_HEADER)) {
                                    mpf = true
                                    // ВАЖНО: сам по себе MPF-сегмент НЕ означает Motion Photo —
                                    // Vivo/Google пишут его и в статичные UltraHDR-снимки.
                                    // Motion определяется по XMP-признакам ниже; mpf нужен
                                    // только как косвенный маркер (см. hasGainMap).
                                }
                            }
                        }
                    }
                    // Сегменты с длиной: DHT, DAC, COM, etc.
                    else -> {
                        val len = readU2(input) ?: break
                        if (len >= 2) skip(input, len - 2)
                    }
                }
            }

            val orientation = exif?.let { readOrientation(it) } ?: ExifInterface.ORIENTATION_NORMAL

            // Motion Photo: ТОЛЬКО XMP-признаки. MPF сам по себе не признак motion —
            // Vivo/Google пишут его и в статичные снимки (UltraHDR).
            // Gain map: XMP hdrgm: ИЛИ MPF-сегмент без XMP-признаков gain map
            // (Vivo может не писать XMP, но MPF+нет gain-map XMP = подозрение).
            val finalGainMap = gainMap || (mpf && xmp == null)

            JpegMetadata(
                exif = exif,
                xmp = xmp,
                hasMotionVideo = motion,
                width = width,
                height = height,
                exifOrientation = orientation,
                hasGainMap = finalGainMap,
            )
        } catch (_: Exception) {
            null
        }
    }

    /** Motion Photo по XMP: GCamera:MotionPhoto, GCamera:MicroVideo, Container:Directory. */
    private fun hasMotionXmp(xmp: ByteArray): Boolean {
        val s = String(xmp, Charsets.UTF_8)
        return s.contains("GCamera:MotionPhoto") ||
            s.contains("GCamera:MicroVideo") ||
            s.contains("Container:Directory")
    }

    /** UltraHDR/gain map по XMP: hdrgm: (Android) или Item:Semantic="GainMap" (Apple). */
    private fun hasGainMapXmp(xmp: ByteArray): Boolean {
        val s = String(xmp, Charsets.UTF_8)
        return s.contains("hdrgm:") ||
            s.contains("Item:Semantic=\"GainMap\"") ||
            s.contains("HDRGainMap")
    }

    /**
     * Ориентация из EXIF-блока через ExifInterface.
     *
     * ВАЖНО: блок начинается с "Exif\0\0" + TIFF header. Конструктор
     * ExifInterface(InputStream) по умолчанию ждёт ПОЛНЫЙ формат и без флага
     * STREAM_TYPE_EXIF_DATA_ONLY не распознаёт "Exif\0\0" — parseTiffHeaders
     * упал бы на байтах "Exif" и мы всегда получали бы ORIENTATION_NORMAL.
     * Передаём явный streamType = EXIF_DATA_ONLY.
     */
    private fun readOrientation(exif: RawExifBlock): Int = try {
        exif.bytes.inputStream().use { stream ->
            ExifInterface(
                stream,
                ExifInterface.STREAM_TYPE_EXIF_DATA_ONLY,
            ).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }
    } catch (_: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }

    // region helpers
    private fun readU2(input: InputStream): Int? {
        val a = input.read()
        val b = input.read()
        if (a < 0 || b < 0) return null
        return (a shl 8) or b
    }
    private fun u16(data: ByteArray, off: Int): Int =
        ((data[off].toInt() and 0xFF) shl 8) or (data[off + 1].toInt() and 0xFF)
    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n <= 0) return false
            off += n
        }
        return true
    }
    private fun skip(input: InputStream, n: Int) {
        var left = n
        val buf = ByteArray(8192)
        while (left > 0) {
            val r = input.read(buf, 0, minOf(left, buf.size))
            if (r <= 0) return
            left -= r
        }
    }
    private fun startsWith(data: ByteArray, prefix: ByteArray): Boolean =
        data.size >= prefix.size && data.copyOfRange(0, prefix.size).contentEquals(prefix)
    // endregion
}