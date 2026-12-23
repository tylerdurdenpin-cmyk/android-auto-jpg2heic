package com.lxp.photocompressor.media

import android.net.Uri

/** Результат одной конвертации JPEG -> HEIC. */
sealed class ConversionResult {
    data class Success(
        val heicUri: Uri,
        val heicSize: Long,
        val jpegSize: Long,
        val savedBytes: Long,
        val exifTransferred: Boolean,
        val xmpTransferred: Boolean,
    ) : ConversionResult()

    data class Skipped(val reason: String) : ConversionResult()
    data class Error(val message: String) : ConversionResult()
}