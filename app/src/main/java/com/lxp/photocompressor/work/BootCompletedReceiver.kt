package com.lxp.photocompressor.work

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.lxp.photocompressor.data.prefs.SettingsRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Ре-планирует периодическую задачу после перезагрузки,
 * если автозапуск включён в настройках.
 *
 * Правки по ревью: goAsync() — система может завершить ресивер
 * до того, как WorkManager поставит задачу.
 */
@AndroidEntryPoint
class BootCompletedReceiver : BroadcastReceiver() {

    @Inject
    lateinit var settingsRepository: SettingsRepository

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val pendingResult = goAsync()
        scope.launch {
            try {
                val settings = settingsRepository.settings.first()
                if (settings.enabled && settings.autoStartOnBoot) {
                    CompressionWorker.enqueuePeriodic(context)
                    if (settings.compressImmediately) {
                        CompressionWorker.enqueueTrigger(context)
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}