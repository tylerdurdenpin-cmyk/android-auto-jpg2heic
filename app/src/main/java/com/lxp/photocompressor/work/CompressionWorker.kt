package com.lxp.photocompressor.work

import android.content.Context
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.lxp.photocompressor.PhotoCompressorApp
import com.lxp.photocompressor.R
import com.lxp.photocompressor.data.db.CompressionStatDao
import com.lxp.photocompressor.data.db.LogEntry
import com.lxp.photocompressor.data.db.LogEntryDao
import com.lxp.photocompressor.data.db.ProcessedFile
import com.lxp.photocompressor.data.db.ProcessedFileDao
import com.lxp.photocompressor.data.prefs.SettingsRepository
import com.lxp.photocompressor.media.ConversionResult
import com.lxp.photocompressor.media.JpegToHeicConverter
import com.lxp.photocompressor.media.MediaStoreScanner
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Периодический воркер сжатия (раз в сутки, при зарядке + не низкий заряд).
 * Переводит процесс в foreground-service, чтобы OriginOS не убивала его при выключенном экране.
 *
 * Правки по ревью:
 *  - delay: пауза ОДИН РАЗ перед батчем (в секундах), а не на каждый файл;
 *  - ручной запуск ("Сжать сейчас"/"Пробный прогон") работает даже при выключенном тумблере;
 *  - dryRun НЕ пишет в статистику;
 *  - пропущенные файлы (Skipped) сохраняются в processed_files, чтобы не гонять их по кругу;
 *  - если HEIC не удалось удалить оригинал (нет MANAGE_EXTERNAL_STORAGE) — HEIC откатывается,
 *    статистика не растёт ложными байтами.
 */
@HiltWorker
class CompressionWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val scanner: MediaStoreScanner,
    private val converter: JpegToHeicConverter,
    private val settingsRepository: SettingsRepository,
    private val processedDao: ProcessedFileDao,
    private val statDao: CompressionStatDao,
    private val logDao: LogEntryDao,
) : CoroutineWorker(appContext, params) {

    companion object {
        const val WORK_NAME = "photo_compression_periodic"
        // Ping-pong имена: воркер перепланирует триггер с ДРУГИМ именем.
        // REPLACE на СВОЁМО имя убивал текущий RUNNING-прогон ("was cancelled").
        private const val WORK_NAME_TRIGGER_A = "photo_compression_trigger_a"
        private const val WORK_NAME_TRIGGER_B = "photo_compression_trigger_b"
        const val KEY_NEXT_TRIGGER = "next_trigger"
        const val KEY_DRY_RUN = "dry_run"
        const val KEY_LIMIT = "limit"
        const val KEY_MANUAL = "manual" // ручной запуск: обходит проверку settings.enabled
        const val KEY_INCLUDE_FRESH = "include_fresh" // триггерный режим: не фильтровать по возрасту
        // Share-режим: конкретные URI (из ACTION_SEND / SEND_MULTIPLE из галереи)
        const val KEY_SHARED_URIS = "shared_uris"

        /**
         * Периодический воркер — раз в сутки (fallback для «старых» фото).
         * Триггер сюда НЕ добавляем: периодический JobScheduler-джоб с
         * content-триггером на OriginOS может не срабатывать (WorkManager
         * ставит setMinimumLatency + setPersisted(false), и триггер теряется).
         */
        fun enqueuePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<CompressionWorker>(1, TimeUnit.DAYS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiresBatteryNotLow(true)
                        .build(),
                )
                .setInputData(
                    Data.Builder()
                        .putBoolean(KEY_DRY_RUN, false)
                        .putInt(KEY_LIMIT, 500)
                        .putBoolean(KEY_MANUAL, false)
                        .build(),
                )
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }

        /**
         * ТРИГГЕРНЫЙ воркер — отдельный OneTimeWork с системным триггером
         * на MediaStore (JobScheduler). Когда появляется новый файл (фото
         * с камеры), OS сама разбудит его через ~5 секунд.
         *
         * OneTimeWork (не periodic) — чтобы не было конфликта с
         * setMinimumLatency у периодических джобов.
         *
         * includeFresh=true: фильтр возраста отключается — свежесделанное
         * фото и есть цель сжатия (иначе тумблер «24 ч» его отбросит).
         */
        /**
         * Ставит триггер на имя [triggerName] (ping-pong: A или B).
         * Вызывается из UI (HomeViewModel) и при перепланировке из воркера.
         */
        fun enqueueTriggerNamed(context: Context, triggerName: String) {
            val request = OneTimeWorkRequestBuilder<CompressionWorker>()
                .setConstraints(
                    Constraints.Builder()
                        // ВАЖНО: НЕ ставить RequiresBatteryNotLow. На Android 12+
                        // constraints с content-триггером игнорируются, и OS может
                        // не разбудить джоб (известный баг WorkManager). На
                        // OriginOS BatteryNotLow + App Standby Buckets режут
                        // запуск non-explicit джобов до минут/часов.
                        .addContentUriTrigger(
                            android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                            true, // descendants: DCIM/Camera и т.д.
                        )
                        // external_primary — отдельный URI-путь: на Android 11+
                        // MediaProvider рассылает изменения и в external, и в
                        // external_primary; JobScheduler слушает их как РАЗНЫЕ
                        // URI, и без второго триггера фото могут не разбудить.
                        .addContentUriTrigger(
                            android.provider.MediaStore.Images.Media.getContentUri(
                                android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY,
                            ),
                            true,
                        )
                        // Пауза после изменения контента: камера Vivo дорисовывает
                        // файл и снимает IS_PENDING ещё 2-10 сек (особенно 50 Мп/портрет/HDR).
                        // 5 сек может не хватить — ставим 10.
                        // ВАЖНО: maxDelay >= updateDelay, иначе WorkManager бросает
                        // IllegalArgumentException и джоб НЕ СТАВИТСЯ ВООБЩЕ —
                        // тихий отказ, воркер никогда не сработает.
                        .setTriggerContentUpdateDelay(10, TimeUnit.SECONDS)
                        // При серии снимков триггер не должен откладываться бесконечно.
                        .setTriggerContentMaxDelay(60, TimeUnit.SECONDS)
                        .build(),
                )
                .setInputData(
                    Data.Builder()
                        .putBoolean(KEY_DRY_RUN, false)
                        .putInt(KEY_LIMIT, 50) // только свежие
                        .putBoolean(KEY_MANUAL, false)
                        .putBoolean(KEY_INCLUDE_FRESH, true)
                        // Имя СЛЕДУЮЩЕГО триггера для перепланировки из finally:
                        // ping-pong A→B→A, чтобы REPLACE не убивал RUNNING-прогон.
                        .putString(
                            KEY_NEXT_TRIGGER,
                            if (triggerName == WORK_NAME_TRIGGER_A) WORK_NAME_TRIGGER_B else WORK_NAME_TRIGGER_A,
                        )
                        .build(),
                )
                .build()

            WorkManager.getInstance(context).enqueueUniqueWork(
                triggerName,
                // REPLACE допустим: имя уникально для каждого "поколения" триггера,
                // а текущий прогон перепланирует СЛЕДУЮЩЕЕ имя (ping-pong).
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }

        /** Перепланировка триггера из воркера: имя из inputData (ping-pong). */
        fun rescheduleNextTrigger(context: Context, currentName: String?) {
            val next = currentName
                ?: if (currentName == null) WORK_NAME_TRIGGER_A else WORK_NAME_TRIGGER_B
            enqueueTriggerNamed(context, next)
        }

        /** Триггер из UI (тумблеры): всегда с имени A. */
        fun enqueueTrigger(context: Context) =
            enqueueTriggerNamed(context, WORK_NAME_TRIGGER_A)

        fun cancelPeriodic(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }

        fun cancelTrigger(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME_TRIGGER_A)
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME_TRIGGER_B)
        }
    }

    override suspend fun doWork(): Result {
        val settings = settingsRepository.settings.first()
        val manual = inputData.getBoolean(KEY_MANUAL, false)
        val dryRun = inputData.getBoolean(KEY_DRY_RUN, false)
        val limit = inputData.getInt(KEY_LIMIT, 500)
        val includeFresh = inputData.getBoolean(KEY_INCLUDE_FRESH, false)
        val sharedUris = inputData.getStringArray(KEY_SHARED_URIS)
        // Имя текущего уникального воркера = текущее поколение триггера;
        // в inputData записано имя СЛЕДУЮЩЕГО (ping-pong A→B→A).
        val nextTrigger = inputData.getString(KEY_NEXT_TRIGGER)

        // finally-гарантия перепланировки триггера: даже при исключении или
        // остановке системы цепочка "сразу после съёмки" не умрёт навсегда.
        // REPLACE на имя СЛЕДУЮЩЕГО поколения не убивает текущий прогон.
        try {
            return withContext(Dispatchers.IO) {
                if (!sharedUris.isNullOrEmpty()) {
                    // Share-режим: сжать ТОЛЬКО переданные URI (из галереи)
                    doShareWork(settings, sharedUris, dryRun)
                } else {
                    doWorkInternal(settings, manual, dryRun, limit, includeFresh)
                }
            }
        } finally {
            if (includeFresh) {
                rescheduleTriggerIfEnabled(settings, nextTrigger)
            }
        }
    }

    private suspend fun doWorkInternal(
        settings: com.lxp.photocompressor.data.prefs.AppSettings,
        manual: Boolean,
        dryRun: Boolean,
        limit: Int,
        includeFresh: Boolean,
    ): Result {
        // Диагностика в logcat: видно каждое пробуждение воркера.
        android.util.Log.i(
            "CompressionWorker",
            "doWork: manual=$manual dryRun=$dryRun includeFresh=$includeFresh enabled=${settings.enabled}",
        )

        // Периодический запуск требует включённый тумблер; ручной — всегда.
        if (!manual && !settings.enabled) return@doWorkInternal Result.success()

        // Foreground service для OriginOS (тихое уведомление + прогресс).
        //
        // ВАЖНО: на Android 14-17 запуск FGS (особенно mediaProcessing) из
        // JobScheduler-триггера в фоне может выбросить
        // ForegroundServiceStartNotAllowedException — без catch воркер упадёт
        // ДО сканирования и в журнале не будет ничего.
        //
        // Для триггерного режима (≤50 свежих фото) FGS вообще не обязателен:
        // WorkManager даёт 10 минут работы и без него — с запасом хватает.
        if (!includeFresh) {
            try {
                setForeground(createForegroundInfo(0, 0))
            } catch (_: Exception) {
                // FGS не поднялся (система/OriginOS заблокировала) — продолжаем
                // без него: воркер отработает в обычном фоне.
            }
        }

        // Пауза ПЕРЕД батчем (настройка "задержка перед сжатием" в СЕКУНДАХ).
        // Не в цикле по файлам! На Android 15+ mediaProcessing-FGS имеет квоту
        // ~6 часов/сутки; сон внутри воркера её сжигал бы.
        //
        // В триггерном режиме delay ПРОПУСКАЕМ: воркер разбужен триггером,
        // свежее фото уже готово (триггерные задержки 10-30 сек сверху), а
        // лишний сон в фоне — риск, что OriginOS убьёт процесс до сжатия.
        if (!includeFresh && settings.delaySeconds > 0) {
            delay(settings.delaySeconds * 1000L)
        }

        var processed = 0
        var savedBytes = 0L
        var iterations = 0

        scanner.scanCandidates(settings, limit, includeFresh).collect { candidate ->
            // Останавливаемся, если система попросила (isStopped) или пользователь
            // отменил уникальный воркер.
            if (isStopped) return@collect

            iterations++
            android.util.Log.i("CompressionWorker", "candidate #$iterations: ${candidate.fileName} (${candidate.relativePath})")
            val result = converter.convert(
                uri = candidate.uri,
                fileName = candidate.fileName,
                fileSize = candidate.size,
                settings = settings,
                dryRun = dryRun,
                relativePath = candidate.relativePath,
                dateTaken = candidate.dateTaken,
                mimeType = candidate.mimeType,
            )

            when (result) {
                is ConversionResult.Success -> {
                    if (dryRun) {
                        // Пробный прогон: только лог, БЕЗ записи в processed и статистику
                        logDao.insert(
                            LogEntry(
                                fileName = candidate.fileName,
                                status = "Compressed (dry run)",
                                detail = "${formatSize(candidate.size)} -> ${formatSize(result.heicSize)} (оценка)",
                            ),
                        )
                    } else {
                        // Проверяем, что HEIC валиден (ftyp-заголовок), прежде чем удалять оригинал
                        val heicValid = validateHeic(result.heicUri)
                        if (!heicValid) {
                            logDao.insert(
                                LogEntry(
                                    fileName = candidate.fileName,
                                    status = "Error",
                                    detail = "HEIC не прошёл валидацию, оригинал сохранён",
                                ),
                            )
                        } else if (settings.keepOriginals) {
                            // Режим «сохранять оригиналы»: HEIC добавляется рядом,
                            // исходный JPEG НЕ удаляется.
                            processed++
                            savedBytes += result.savedBytes
                            processedDao.insert(
                                ProcessedFile(
                                    mediaStoreId = candidate.id,
                                    uriPath = candidate.uri.toString(),
                                ),
                            )
                            logDao.insert(
                                LogEntry(
                                    fileName = candidate.fileName,
                                    status = "Compressed (original kept)",
                                    detail = "${formatSize(candidate.size)} -> ${formatSize(result.heicSize)}",
                                ),
                            )
                        } else {
                            // Удаляем исходный JPEG
                            val deleted = deleteSourceJpeg(candidate.uri)
                            if (deleted) {
                                processed++
                                savedBytes += result.savedBytes
                                processedDao.insert(
                                    ProcessedFile(
                                        mediaStoreId = candidate.id,
                                        uriPath = candidate.uri.toString(),
                                    ),
                                )
                                logDao.insert(
                                    LogEntry(
                                        fileName = candidate.fileName,
                                        status = "Compressed",
                                        detail = "${formatSize(candidate.size)} -> ${formatSize(result.heicSize)}",
                                    ),
                                )
                            } else {
                                // Не удалось удалить оригинал — откатываем HEIC,
                                // чтобы не плодить дубли и не растить ложную статистику
                                runCatching {
                                    applicationContext.contentResolver.delete(result.heicUri, null, null)
                                }
                                logDao.insert(
                                    LogEntry(
                                        fileName = candidate.fileName,
                                        status = "Skipped: no delete permission",
                                        detail = "HEIC откатан (нужен полный доступ к файлам)",
                                    ),
                                )
                            }
                        }
                    }
                }
                is ConversionResult.Skipped -> {
                    // Пропущенные файлы запоминаем, чтобы не декодировать/кодировать их заново
                    if (!dryRun) {
                        processedDao.insert(
                            ProcessedFile(
                                mediaStoreId = candidate.id,
                                uriPath = candidate.uri.toString(),
                            ),
                        )
                    }
                    logDao.insert(
                        LogEntry(fileName = candidate.fileName, status = result.reason, detail = ""),
                    )
                }
                is ConversionResult.Error -> {
                    logDao.insert(
                        LogEntry(fileName = candidate.fileName, status = "Error", detail = result.message),
                    )
                }
            }

            // Обновляем прогресс в уведомлении каждые 5 обработанных кандидатов
            if (iterations % 5 == 0) {
                setProgress(
                    Data.Builder()
                        .putInt("processed", processed)
                        .putLong("saved_bytes", savedBytes)
                        .build(),
                )
                // setForeground может упасть (FGS заблокирован системой) —
                // прогресс не критичен, глотаем.
                runCatching { setForeground(createForegroundInfo(processed, savedBytes)) }
            }
        }

        android.util.Log.i("CompressionWorker", "done: iterations=$iterations processed=$processed savedBytes=$savedBytes")

        // Итоговая статистика (только для реального прогона)
        if (!dryRun && processed > 0) {
            statDao.add(processed.toLong(), savedBytes)
        }

        // ВАЖНО: триггерный воркер — OneTimeWork. После Result.success() он
        // уходит в SUCCEEDED и БОЛЬШЕ НЕ СЛЕДИТ за MediaStore. Чтобы режим
        // «сразу после съёмки» жил постоянно, перепланируем триггер здесь же.
        //
        // finally-гарантия: если внутри doWork случится исключение или система
        // попросит стоп (isStopped) — цепочка триггеров НЕ должна умереть.
        // REPLACE (не KEEP): пока текущий прогон ещё RUNNING, KEEP не поставил
        // бы новый триггер; REPLACE корректно заменяет и RUNNING, и SUCCEEDED.
        return Result.success()
    }

    /**
     * Share-режим: сжать ТОЛЬКО переданные URI (ACTION_SEND / SEND_MULTIPLE
     * из галереи). Не зависит от settings.enabled — пользователь явно выбрал
     * файлы. Метаданные и имя наследуются от исходника (как в основном цикле).
     */
    private suspend fun doShareWork(
        settings: com.lxp.photocompressor.data.prefs.AppSettings,
        uris: Array<String>,
        dryRun: Boolean,
    ): Result {
        android.util.Log.i("CompressionWorker", "shareWork: ${uris.size} uris, dryRun=$dryRun")
        var processed = 0
        var savedBytes = 0L

        uris.forEachIndexed { index, uriString ->
            if (isStopped) return@forEachIndexed
            val uri = runCatching { android.net.Uri.parse(uriString) }.getOrNull() ?: return@forEachIndexed
            val meta = queryShareMeta(uri) ?: run {
                logDao.insert(LogEntry(fileName = uriString, status = "Error", detail = "URI не найден в MediaStore"))
                return@forEachIndexed
            }
            android.util.Log.i("CompressionWorker", "share #$index: ${meta.fileName}")

            val result = converter.convert(
                uri = uri,
                fileName = meta.fileName,
                fileSize = meta.size,
                settings = settings,
                dryRun = dryRun,
                relativePath = meta.relativePath,
                dateTaken = meta.dateTaken,
                mimeType = meta.mimeType,
            )

            when (result) {
                is ConversionResult.Success -> {
                    if (dryRun) {
                        logDao.insert(
                            LogEntry(
                                fileName = meta.fileName,
                                status = "Compressed (dry run)",
                                detail = "${formatSize(meta.size)} -> ${formatSize(result.heicSize)} (оценка)",
                            ),
                        )
                    } else {
                        val heicValid = validateHeic(result.heicUri)
                        if (!heicValid) {
                            logDao.insert(
                                LogEntry(fileName = meta.fileName, status = "Error", detail = "HEIC не прошёл валидацию, оригинал сохранён"),
                            )
                        } else if (settings.keepOriginals) {
                            processed++
                            savedBytes += result.savedBytes
                            processedDao.insert(
                                ProcessedFile(mediaStoreId = meta.id, uriPath = uri.toString()),
                            )
                            logDao.insert(
                                LogEntry(
                                    fileName = meta.fileName,
                                    status = "Compressed (original kept)",
                                    detail = "${formatSize(meta.size)} -> ${formatSize(result.heicSize)}",
                                ),
                            )
                        } else {
                            val deleted = deleteSourceJpeg(uri)
                            if (deleted) {
                                processed++
                                savedBytes += result.savedBytes
                                processedDao.insert(
                                    ProcessedFile(mediaStoreId = meta.id, uriPath = uri.toString()),
                                )
                                logDao.insert(
                                    LogEntry(
                                        fileName = meta.fileName,
                                        status = "Compressed",
                                        detail = "${formatSize(meta.size)} -> ${formatSize(result.heicSize)}",
                                    ),
                                )
                            } else {
                                runCatching { applicationContext.contentResolver.delete(result.heicUri, null, null) }
                                logDao.insert(
                                    LogEntry(
                                        fileName = meta.fileName,
                                        status = "Skipped: no delete permission",
                                        detail = "HEIC откатан (нужен полный доступ к файлам)",
                                    ),
                                )
                            }
                        }
                    }
                }
                is ConversionResult.Skipped -> {
                    android.util.Log.i("CompressionWorker", "share skip: ${meta.fileName}: ${result.reason}")
                    logDao.insert(LogEntry(fileName = meta.fileName, status = result.reason, detail = ""))
                }
                is ConversionResult.Error -> {
                    android.util.Log.e("CompressionWorker", "share error: ${meta.fileName}: ${result.message}")
                    logDao.insert(LogEntry(fileName = meta.fileName, status = "Error", detail = result.message))
                }
            }
        }

        android.util.Log.i("CompressionWorker", "shareWork done: processed=$processed savedBytes=$savedBytes")
        if (!dryRun && processed > 0) {
            statDao.add(processed.toLong(), savedBytes)
        }
        return Result.success()
    }

    /** Метаданные одного URI из MediaStore (для share-режима). */
    private data class ShareMeta(
        val id: Long,
        val fileName: String,
        val size: Long,
        val relativePath: String,
        val dateTaken: Long,
        val mimeType: String,
    )

    private fun queryShareMeta(uri: android.net.Uri): ShareMeta? = try {
        val projection = arrayOf(
            android.provider.MediaStore.Images.Media._ID,
            android.provider.MediaStore.Images.Media.DISPLAY_NAME,
            android.provider.MediaStore.Images.Media.SIZE,
            android.provider.MediaStore.Images.Media.DATE_TAKEN,
            android.provider.MediaStore.Images.Media.DATE_MODIFIED,
            android.provider.MediaStore.Images.Media.DATE_ADDED,
            android.provider.MediaStore.Images.Media.RELATIVE_PATH,
            android.provider.MediaStore.Images.Media.MIME_TYPE,
        )
        applicationContext.contentResolver.query(uri, projection, null, null, null)?.use { c ->
            if (!c.moveToFirst()) return null
            var dateTaken = c.getLong(c.getColumnIndexOrThrow(android.provider.MediaStore.Images.Media.DATE_TAKEN))
            if (dateTaken <= 0) {
                val modifiedSec = c.getLong(c.getColumnIndexOrThrow(android.provider.MediaStore.Images.Media.DATE_MODIFIED))
                val addedSec = c.getLong(c.getColumnIndexOrThrow(android.provider.MediaStore.Images.Media.DATE_ADDED))
                dateTaken = if (modifiedSec > 0) modifiedSec * 1000L else addedSec * 1000L
            }
            ShareMeta(
                id = c.getLong(0),
                fileName = c.getString(1) ?: "unknown",
                size = c.getLong(2),
                relativePath = c.getString(6) ?: "DCIM/Camera/",
                dateTaken = dateTaken,
                mimeType = c.getString(7) ?: "image/jpeg",
            )
        }
    } catch (_: Exception) {
        null
    }

    /**
     * Перепланировка триггера на имя СЛЕДУЮЩЕГО поколения (ping-pong).
     * Если настройки выключены — триггер просто не ставится.
     */
    private fun rescheduleTriggerIfEnabled(
        settings: com.lxp.photocompressor.data.prefs.AppSettings,
        nextTrigger: String?,
    ) {
        runCatching {
            if (settings.enabled && settings.compressImmediately) {
                val name = nextTrigger ?: WORK_NAME_TRIGGER_B
                android.util.Log.i("CompressionWorker", "reschedule trigger → $name")
                enqueueTriggerNamed(applicationContext, name)
            }
        }
    }

    /**
     * Валидация HEIC перед удалением оригинала:
     * файл не пустой и начинается с ISO-BMFF "ftyp" (байты 4..8).
     */
    private fun validateHeic(uri: Uri): Boolean {
        return try {
            val pfd = applicationContext.contentResolver.openFileDescriptor(uri, "r") ?: return false
            pfd.use { pfd ->
                val fis = java.io.FileInputStream(pfd.fileDescriptor)
                fis.use {
                    val header = ByteArray(12)
                    val read = it.read(header)
                    read >= 8 &&
                        header[4] == 'f'.code.toByte() &&
                        header[5] == 't'.code.toByte() &&
                        header[6] == 'y'.code.toByte() &&
                        header[7] == 'p'.code.toByte()
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Удаляет исходный JPEG. На API 34+ для чужих медиа требует
     * MANAGE_EXTERNAL_STORAGE (иначе RecoverableSecurityException).
     */
    private fun deleteSourceJpeg(uri: Uri): Boolean {
        return try {
            applicationContext.contentResolver.delete(uri, null, null) > 0
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun createForegroundInfo(processed: Int, savedBytes: Long): ForegroundInfo {
        val notification = NotificationCompat.Builder(applicationContext, PhotoCompressorApp.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification) // вью-иконка (была mipmap — не рендерилась в шторке)
            .setContentTitle("Сжатие фото")
            .setContentText("Обработано: $processed, сэкономлено: ${formatSize(savedBytes)}")
            .setOngoing(true)
            .setSilent(true) // тихое уведомление (требование ТЗ)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        return ForegroundInfo(
            1001,
            notification,
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
        )
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1_000_000_000 -> String.format("%.2f ГБ", bytes / 1_000_000_000.0)
        bytes >= 1_000_000 -> String.format("%.1f МБ", bytes / 1_000_000.0)
        bytes >= 1_000 -> String.format("%.1f КБ", bytes / 1_000.0)
        else -> "$bytes Б"
    }
}