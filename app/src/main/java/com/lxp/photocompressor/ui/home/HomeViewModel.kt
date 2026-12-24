package com.lxp.photocompressor.ui.home

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.lxp.photocompressor.data.db.CompressionStat
import com.lxp.photocompressor.data.db.CompressionStatDao
import com.lxp.photocompressor.data.prefs.AppSettings
import com.lxp.photocompressor.data.prefs.SettingsRepository
import com.lxp.photocompressor.media.FolderStats
import com.lxp.photocompressor.media.MediaStoreScanner
import com.lxp.photocompressor.work.CompressionWorker
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val statDao: CompressionStatDao,
    private val scanner: MediaStoreScanner,
    private val application: Application,
) : ViewModel() {

    val settings: StateFlow<AppSettings?> =
        settingsRepository.settings.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = null,
        )

    val stats: StateFlow<CompressionStat?> = statDao.observe().stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = null,
    )

    private val _queueCount = MutableStateFlow(0)
    val queueCount: StateFlow<Int> = _queueCount.asStateFlow()

    private val _folderStats = MutableStateFlow<FolderStats?>(null)
    val folderStats: StateFlow<FolderStats?> = _folderStats.asStateFlow()

    private val _statsLoading = MutableStateFlow(false)
    val statsLoading: StateFlow<Boolean> = _statsLoading.asStateFlow()

    init {
        // Пересоздаём воркеры при старте (периодический + триггерный),
        // чтобы после перезапуска приложения/телефона настройки применялись.
        viewModelScope.launch { rescheduleWorker() }

        // Реальный подсчёт очереди (раньше был хардкод 0)
        viewModelScope.launch {
            settingsRepository.settings.collect { settings ->
                _queueCount.value = scanner.countCandidates(settings)
            }
        }
        // После завершения ручного прогона очередь меняется — пересчитываем.
        // WorkInfosFlow statt WorkerListener: интерфейс listener хрупкий между версиями work.
        viewModelScope.launch {
            WorkManager.getInstance(application)
                .getWorkInfosForUniqueWorkFlow("manual_compression")
                .collect { refreshQueueIfNeeded(it) }
        }
        viewModelScope.launch {
            WorkManager.getInstance(application)
                .getWorkInfosForUniqueWorkFlow("dry_run")
                .collect { refreshQueueIfNeeded(it) }
        }
    }

    /** Кнопка «Обновить статистику»: пересчёт таблицы по папке DCIM/Camera. */
    fun refreshFolderStats() {
        if (_statsLoading.value) return
        _statsLoading.value = true
        viewModelScope.launch {
            try {
                _folderStats.value = scanner.folderStats()
            } finally {
                _statsLoading.value = false
            }
        }
    }

    private suspend fun refreshQueueIfNeeded(workInfos: List<WorkInfo>) {
        val finished = workInfos.any {
            it.state == WorkInfo.State.SUCCEEDED ||
                it.state == WorkInfo.State.FAILED ||
                it.state == WorkInfo.State.CANCELLED
        }
        if (finished) {
            settingsRepository.settings.first().let { settings ->
                _queueCount.value = scanner.countCandidates(settings)
            }
        }
    }

    fun setCompressImmediately(value: Boolean) {
        viewModelScope.launch {
            settingsRepository.setCompressImmediately(value)
            rescheduleWorker()
        }
    }

    /**
     * Пересоздаёт воркеры с учётом текущих настроек:
     *  - триггерный (OneTimeWork + системный content-триггер, свежие фото) —
     *    при тумблере «Сжимать сразу после съёмки».
     * Периодического (деструктивного) режима больше нет.
     */
    private suspend fun rescheduleWorker() {
        val settings = settingsRepository.settings.first()
        if (settings.compressImmediately) {
            CompressionWorker.enqueueTrigger(application)
        } else {
            CompressionWorker.cancelTrigger(application)
        }
    }

    fun setQuality(value: Int) {
        viewModelScope.launch { settingsRepository.setQuality(value) }
    }

    fun setDelaySeconds(value: Int) {
        viewModelScope.launch { settingsRepository.setDelaySeconds(value) }
    }

    fun setSkipScreenshots(value: Boolean) {
        viewModelScope.launch { settingsRepository.setSkipScreenshots(value) }
    }

    fun setSkipUltraHdr(value: Boolean) {
        viewModelScope.launch { settingsRepository.setSkipUltraHdr(value) }
    }

    fun setKeepOriginals(value: Boolean) {
        viewModelScope.launch { settingsRepository.setKeepOriginals(value) }
    }

    /** Ручной запуск сжатия (с подтверждением из UI). Работает даже при выключенном тумблере. */
    fun startCompression(dryRun: Boolean) {
        viewModelScope.launch {
            val request = OneTimeWorkRequestBuilder<CompressionWorker>()
                .setInputData(
                    androidx.work.Data.Builder()
                        .putBoolean(CompressionWorker.KEY_DRY_RUN, dryRun)
                        .putInt(CompressionWorker.KEY_LIMIT, 500)
                        .putBoolean(CompressionWorker.KEY_MANUAL, true)
                        .build(),
                )
                .build()
            WorkManager.getInstance(application)
                .enqueueUniqueWork("manual_compression", ExistingWorkPolicy.REPLACE, request)
        }
    }

    /** Пробный прогон: 10 последних JPEG, только подсчёт. Работает даже при выключенном тумблере. */
    fun startDryRun() {
        viewModelScope.launch {
            val request = OneTimeWorkRequestBuilder<CompressionWorker>()
                .setInputData(
                    androidx.work.Data.Builder()
                        .putBoolean(CompressionWorker.KEY_DRY_RUN, true)
                        .putInt(CompressionWorker.KEY_LIMIT, 10)
                        .putBoolean(CompressionWorker.KEY_MANUAL, true)
                        .build(),
                )
                .build()
            WorkManager.getInstance(application)
                .enqueueUniqueWork("dry_run", ExistingWorkPolicy.REPLACE, request)
        }
    }
}