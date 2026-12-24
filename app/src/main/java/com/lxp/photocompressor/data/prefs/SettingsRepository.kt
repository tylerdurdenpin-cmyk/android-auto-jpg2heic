package com.lxp.photocompressor.data.prefs

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore by preferencesDataStore(name = "settings")

data class AppSettings(
    val heicQuality: Int = 85,
    /** Пауза ПЕРЕД батчем сжатия, в секундах (0 = без паузы). */
    val delaySeconds: Int = 0,
    val skipScreenshots: Boolean = false,
    val skipUltraHdr: Boolean = true, // пропускать UltraHDR/gain map файлы
    /** Сжимать сразу после съёмки (ContentObserver на MediaStore). */
    val compressImmediately: Boolean = false,
    /** Не удалять исходный JPEG после сжатия (HEIC добавляется рядом). */
    val keepOriginals: Boolean = false,
)

@Singleton
class SettingsRepository @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private object Keys {
        val QUALITY = intPreferencesKey("heic_quality")
        val DELAY_SECONDS = intPreferencesKey("delay_seconds")
        val SKIP_SCREENSHOTS = booleanPreferencesKey("skip_screenshots")
        val SKIP_ULTRA_HDR = booleanPreferencesKey("skip_ultra_hdr")
        val COMPRESS_IMMEDIATELY = booleanPreferencesKey("compress_immediately")
        val KEEP_ORIGINALS = booleanPreferencesKey("keep_originals")
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map { p ->
        AppSettings(
            heicQuality = p[Keys.QUALITY] ?: 85,
            delaySeconds = p[Keys.DELAY_SECONDS] ?: 0,
            skipScreenshots = p[Keys.SKIP_SCREENSHOTS] ?: false,
            skipUltraHdr = p[Keys.SKIP_ULTRA_HDR] ?: true,
            compressImmediately = p[Keys.COMPRESS_IMMEDIATELY] ?: false,
            keepOriginals = p[Keys.KEEP_ORIGINALS] ?: false,
        )
    }

    suspend fun setQuality(value: Int) = edit { it[Keys.QUALITY] = value.coerceIn(70, 95) }
    suspend fun setDelaySeconds(value: Int) = edit { it[Keys.DELAY_SECONDS] = value }
    suspend fun setSkipScreenshots(value: Boolean) = edit { it[Keys.SKIP_SCREENSHOTS] = value }
    suspend fun setSkipUltraHdr(value: Boolean) = edit { it[Keys.SKIP_ULTRA_HDR] = value }
    suspend fun setCompressImmediately(value: Boolean) = edit { it[Keys.COMPRESS_IMMEDIATELY] = value }
    suspend fun setKeepOriginals(value: Boolean) = edit { it[Keys.KEEP_ORIGINALS] = value }

    private suspend fun edit(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        context.dataStore.edit(block)
    }
}