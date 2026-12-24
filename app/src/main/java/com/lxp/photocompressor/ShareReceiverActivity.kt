package com.lxp.photocompressor

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.lxp.photocompressor.ui.theme.PhotoCompressorTheme
import com.lxp.photocompressor.work.CompressionWorker

/**
 * Приём фото из галереи через «Отправить» (ACTION_SEND / ACTION_SEND_MULTIPLE).
 *
 * Показывает маленькую модалку: качество HEIC (90 по умолчанию) и
 * «Удалить оригинал» (включено по умолчанию). По нажатию «Сжать» —
 * OneTimeWork и finish(); пользователь возвращается в галерею.
 */
class ShareReceiverActivity : ComponentActivity() {

    companion object {
        private const val SHARE_WORK_NAME = "photo_compression_shared"
        const val KEY_SHARE_QUALITY = "share_quality"
        const val KEY_SHARE_DELETE_ORIGINAL = "share_delete_original"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uris = extractUris(intent)
        if (uris == null) {
            finish()
            return
        }

        setContent {
            PhotoCompressorTheme {
                ShareDialog(
                    count = uris.size,
                    onCancel = { finish() },
                    onCompress = { quality, deleteOriginal ->
                        enqueue(uris, quality, deleteOriginal)
                        finish()
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Повторный share поверх уже открытого диалога — игнорируем.
    }

    private fun extractUris(intent: Intent?): List<Uri>? {
        val action = intent?.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return null
        val uris = when (action) {
            Intent.ACTION_SEND ->
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { listOf(it) }
            Intent.ACTION_SEND_MULTIPLE ->
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
            else -> null
        } ?: return null
        val content = uris.filter { it.scheme == "content" }
        return content.ifEmpty { null }
    }

    private fun enqueue(uris: List<Uri>, quality: Int, deleteOriginal: Boolean) {
        val request = OneTimeWorkRequestBuilder<CompressionWorker>()
            .setInputData(
                Data.Builder()
                    .putBoolean(CompressionWorker.KEY_DRY_RUN, false)
                    .putBoolean(CompressionWorker.KEY_MANUAL, true)
                    .putStringArray(CompressionWorker.KEY_SHARED_URIS, uris.map { it.toString() }.toTypedArray())
                    .putInt(KEY_SHARE_QUALITY, quality)
                    .putBoolean(KEY_SHARE_DELETE_ORIGINAL, deleteOriginal)
                    .build(),
            )
            .build()

        // REPLACE: новый share-прогон заменяет предыдущий недоделанный
        WorkManager.getInstance(this)
            .enqueueUniqueWork(SHARE_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
    }
}

@Composable
private fun ShareDialog(
    count: Int,
    onCancel: () -> Unit,
    onCompress: (quality: Int, deleteOriginal: Boolean) -> Unit,
) {
    var quality by remember { mutableFloatStateOf(90f) }
    var deleteOriginal by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onCancel,
        confirmButton = {
            Button(onClick = { onCompress(quality.toInt(), deleteOriginal) }) {
                Text("ОК")
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onCancel) { Text("Отмена") }
        },
        title = { Text("Сжать фото (${count})") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Качество HEIC: ${quality.toInt()}")
                Slider(
                    value = quality,
                    onValueChange = { quality = it },
                    valueRange = 70f..95f,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Удалить оригинал")
                    Switch(
                        checked = deleteOriginal,
                        onCheckedChange = { deleteOriginal = it },
                    )
                }
            }
        },
    )
}