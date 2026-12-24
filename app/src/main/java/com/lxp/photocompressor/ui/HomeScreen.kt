package com.lxp.photocompressor.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.lxp.photocompressor.ui.home.HomeViewModel
import com.lxp.photocompressor.ui.log.LogList

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(viewModel: HomeViewModel = hiltViewModel()) {
    val context = LocalContext.current
    val settings by viewModel.settings.collectAsState()
    val stats by viewModel.stats.collectAsState()
    val queueCount by viewModel.queueCount.collectAsState()
    val folderStats by viewModel.folderStats.collectAsState()
    val statsLoading by viewModel.statsLoading.collectAsState()

    var showConfirmDialog by remember { mutableStateOf(false) }
    var showDryRunDialog by remember { mutableStateOf(false) }
    // Initial state из системы (раньше всегда false — кнопка мигала после возврата из настроек)
    var hasAllFilesAccess by remember {
        mutableStateOf(Environment.isExternalStorageManager())
    }

    // Проверка MANAGE_EXTERNAL_STORAGE (для удаления originals)
    val allFilesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        hasAllFilesAccess = Environment.isExternalStorageManager()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding() // insets: статус-бар + навигация (edge-to-edge на 15-17)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Сжатие фото",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
        )

        // Главный переключатель «Фоновое сжатие» удалён: деструктивный режим
        // сжатия всего, что не сжато. Осталось: триггер «сразу после съёмки»
        // (свой тумблер ниже) и точечное сжатие через «Отправить» из галереи.

        // Карточка статистики
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Статистика", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Text("Всего сжато фото: ${stats?.totalPhotosCompressed ?: 0}")
                Text("Сэкономлено: ${formatBytes(stats?.totalBytesSaved ?: 0)}")
                Text("В очереди сейчас: $queueCount")
            }
        }

        // Таблица по папке камеры DCIM/Camera: общий размер и по расширениям
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Папка камеры (DCIM/Camera)", style = MaterialTheme.typography.titleMedium)
                    OutlinedButton(
                        onClick = { viewModel.refreshFolderStats() },
                        enabled = !statsLoading,
                    ) {
                        Text(if (statsLoading) "…" else "Обновить статистику")
                    }
                }
                Spacer(Modifier.height(8.dp))
                val fs = folderStats
                if (fs == null) {
                    Text(
                        "Нажми «Обновить статистику», чтобы посчитать размер медиафайлов в папке камеры.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text("Всего медиа: ${formatBytes(fs.totalBytes)}")
                    Spacer(Modifier.height(4.dp))
                    fs.byExtension.entries
                        .sortedByDescending { it.value }
                        .forEach { (ext, bytes) ->
                            Text(
                                "$ext: ${formatBytes(bytes)}",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                }
            }
        }

        // Качество HEIC
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Качество HEIC: ${settings?.heicQuality ?: 85}", style = MaterialTheme.typography.titleMedium)
                Slider(
                    value = (settings?.heicQuality ?: 85).toFloat(),
                    onValueChange = { viewModel.setQuality(it.toInt()) },
                    valueRange = 70f..95f,
                    steps = 24,
                )
            }
        }

        // Задержка перед сжатием (ползунок с фикс. вариантами 0/5/10/30 сек)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                val delayOptions = listOf(0 to "0 сек", 5 to "5 сек", 10 to "10 сек", 30 to "30 сек")
                val currentDelay = settings?.delaySeconds ?: 0
                Text(
                    "Задержка перед сжатием: ${delayOptions.firstOrNull { it.first == currentDelay }?.second ?: "$currentDelay сек"}",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    "Пауза перед началом батча (не на каждый файл!)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Slider(
                    value = delayOptions.indexOfFirst { it.first == currentDelay }.coerceAtLeast(0).toFloat(),
                    onValueChange = { index ->
                        val seconds = delayOptions[index.toInt().coerceIn(delayOptions.indices)].first
                        viewModel.setDelaySeconds(seconds)
                    },
                    valueRange = 0f..(delayOptions.size - 1).toFloat(),
                    steps = delayOptions.size - 2,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    delayOptions.forEach { (_, label) ->
                        Text(label, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        // Пропуск скриншотов
        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Сжимать скриншоты", style = MaterialTheme.typography.titleMedium)
                Switch(
                    checked = !(settings?.skipScreenshots ?: false),
                    onCheckedChange = { viewModel.setSkipScreenshots(!it) },
                )
            }
        }

        // Пропуск UltraHDR
        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Пропускать UltraHDR-фото", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Gain Map не переносится в HEIC надёжно — безопаснее пропустить",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings?.skipUltraHdr ?: true,
                    onCheckedChange = { viewModel.setSkipUltraHdr(it) },
                )
            }
        }

        // Сжимать сразу после съёмки
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Сжимать сразу после съёмки", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Системный триггер (JobScheduler): OS сама разбудит сжатие при появлении нового фото. Батарею не жрёт, работает даже когда приложение закрыто.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = settings?.compressImmediately ?: false,
                        onCheckedChange = { viewModel.setCompressImmediately(it) },
                    )
                }
                if (settings?.compressImmediately == true) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Сохранять оригиналы", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "HEIC добавляется рядом с JPEG, оригиналы не удаляются. Полезно для отпускных/важных фото.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = settings?.keepOriginals ?: false,
                            onCheckedChange = { viewModel.setKeepOriginals(it) },
                        )
                    }
                }
            }
        }

        // Возраст файлов (часы) — удалён по решению пользователя:
        // триггерный режим сжимает свежие фото всегда, фоновому порогу доверия нет.

        HorizontalDivider()

        // Кнопки действий
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = { showDryRunDialog = true },
                modifier = Modifier.weight(1f),
            ) {
                Text("Пробный прогон\n(10 последних)")
            }
            Button(
                onClick = { showConfirmDialog = true },
                modifier = Modifier.weight(1f),
            ) {
                Text("Сжать сейчас")
            }
        }

        HorizontalDivider()

        // Блок Vivo/OriginOS
        Text("Настройка Vivo / OriginOS", style = MaterialTheme.typography.titleMedium)
        Text(
            "OriginOS агрессивно убивает фоновые процессы. Включите:",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedButton(
            onClick = {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", context.packageName, null)
                }
                context.startActivity(intent)
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Открыть настройки приложения\n(Включить «Автозапуск» и «Фоновое энергопотребление»)")
        }

        // Полный доступ к файлам (для удаления originals после сжатия)
        if (!hasAllFilesAccess && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            OutlinedButton(
                onClick = {
                    hasAllFilesAccess = Environment.isExternalStorageManager()
                    if (!hasAllFilesAccess) {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        ).apply {
                            data = Uri.parse("package:${context.packageName}")
                        }
                        allFilesLauncher.launch(intent)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Выдать полный доступ к файлам\n(нужен для удаления исходных JPEG)")
            }
        }

        // Ignore battery optimizations
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(context.packageName)) {
            OutlinedButton(
                onClick = {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:${context.packageName}")
                    }
                    context.startActivity(intent)
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Отключить оптимизацию батареи")
            }
        }

        HorizontalDivider()

        // Журнал
        LogList()
    }

    // Диалог подтверждения
    if (showConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showConfirmDialog = false },
            title = { Text("Сжать сейчас?") },
            text = { Text("Будет обработано до 500 фото из DCIM/Camera.\nИсходники будут удалены после успешного сжатия (нужен полный доступ к файлам).") },
            confirmButton = {
                TextButton(onClick = {
                    showConfirmDialog = false
                    viewModel.startCompression(dryRun = false)
                }) {
                    Text("Сжать")
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmDialog = false }) {
                    Text("Отмена")
                }
            },
        )
    }

    // Диалог пробного прогона
    if (showDryRunDialog) {
        AlertDialog(
            onDismissRequest = { showDryRunDialog = false },
            title = { Text("Пробный прогон") },
            text = { Text("Будет подсчитана потенциальная экономия без изменения файлов (10 последних JPEG).") },
            confirmButton = {
                TextButton(onClick = {
                    showDryRunDialog = false
                    viewModel.startDryRun()
                }) {
                    Text("Запустить")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDryRunDialog = false }) {
                    Text("Отмена")
                }
            },
        )
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> String.format("%.2f ГБ", bytes / 1_000_000_000.0)
    bytes >= 1_000_000 -> String.format("%.1f МБ", bytes / 1_000_000.0)
    bytes >= 1_000 -> String.format("%.1f КБ", bytes / 1_000.0)
    else -> "$bytes Б"
}