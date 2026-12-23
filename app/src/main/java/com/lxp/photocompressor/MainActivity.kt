package com.lxp.photocompressor

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.lxp.photocompressor.ui.HomeScreen
import com.lxp.photocompressor.ui.theme.PhotoCompressorTheme
import com.lxp.photocompressor.work.CompressionWorker
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    companion object {
        private const val SHARE_WORK_NAME = "photo_compression_shared"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleShareIntent(intent)
        setContent {
            PhotoCompressorTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    HomeScreen()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    /**
     * Приём фото из галереи через «Отправить»: ACTION_SEND (одно фото) и
     * ACTION_SEND_MULTIPLE (несколько). Все URI уходят в отдельный
     * OneTimeWork (share-режим) — сжимаются ТОЛЬКО выбранные, независимо
     * от того, включено ли фоновое сжатие.
     */
    private fun handleShareIntent(intent: Intent?) {
        val action = intent?.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
        val src = intent ?: return

        val uris = when (action) {
            Intent.ACTION_SEND ->
                src.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)?.let { listOf(it) }
            Intent.ACTION_SEND_MULTIPLE ->
                src.getParcelableArrayListExtra<android.net.Uri>(Intent.EXTRA_STREAM)
            else -> null
        } ?: return

        val imageUris = uris
            .filter { it.scheme == "content" }
            .map { it.toString() }
            .toTypedArray()
        if (imageUris.isEmpty()) return

        val request = OneTimeWorkRequestBuilder<CompressionWorker>()
            .setInputData(
                Data.Builder()
                    .putBoolean(CompressionWorker.KEY_DRY_RUN, false)
                    .putBoolean(CompressionWorker.KEY_MANUAL, true)
                    .putStringArray(CompressionWorker.KEY_SHARED_URIS, arrayOf(*imageUris))
                    .build(),
            )
            .build()

        // REPLACE: новый share-прогон заменяет предыдущий недоделанный
        WorkManager.getInstance(this)
            .enqueueUniqueWork(SHARE_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
    }
}