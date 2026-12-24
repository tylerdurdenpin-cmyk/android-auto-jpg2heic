# PhotoCompressor — умное сжатие JPEG → HEIC

> ⚡ **Оптимизировано под vivo X300 FE** (Snapdragon 8 Gen 5, Android 17, OriginOS 7). На этом устройстве всё проверено вживую: триггер после съёмки, удаление оригиналов, фоновый режим. На других Android-устройствах может потребоваться дополнительная настройка (см. раздел «Настройка Vivo / OriginOS» и грабли 11–22).

Нативное Android-приложение (Kotlin, Jetpack Compose, Material 3, minSdk 35, targetSdk 36) для автоматического сжатия фотографий из `DCIM/Camera` из JPEG в HEIC с **полной побайтовой сохранностью EXIF/XMP-метаданных**.

Целевое устройство: **vivo X300 FE** (Snapdragon 8 Gen 5, Android 17, OriginOS 7).

---

## Цель

Уменьшить использование места на устройстве за счёт конвертации JPEG в HEIC (аппаратный кодек HEVC), при этом:

- **Имя файла** (без расширения) сохраняется: `IMG_0001.jpg` → `IMG_0001.heic`
- **EXIF-блок** переносится **как есть** (RawExifBlock → `HeifWriter.addExifData`, без перекодировки)
- **XMP-пакет** вшивается в EXIF-блок как тег 700 (`ExifBuilder`) и переносится побайтово вместе с ним
- **Motion Photo** и **UltraHDR/gain map** — пропускаются (не ломаем видеослепк и HDR)
- Если HEIC не меньше JPEG на 10% — исходник остаётся, HEIC удаляется
- **Безопасность**: проверка XMP-метаданных перед сжатием, обработка OutOfMemoryError на 50+ Мп снимках

---

## Архитектура

### Стек

- **WorkManager** + `PeriodicWorkRequest` (раз в сутки, при зарядке + idle + не низкий заряд)
- **Foreground Service** (`FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING`) — чтобы OriginOS не убивала процесс при выключенном экране
- **Room** — история обработанных `MediaStore ID`, статистика, журнал
- **DataStore** — настройки (вкл/выкл, качество, задержка, skip-hours, UltraHDR)
- **Hilt** — DI
- **Jetpack Compose** + Material 3 — UI
- **androidx.heifwriter** 1.2.0 — аппаратный кодек HEIC/HEIF
- **androidx.exifinterface** 1.4.1 — чтение/запись EXIF

### Потоки данных

```
MediaStoreScanner (DCIM/Camera, JPEG, age filter, processed filter)
    ↓
CompressionWorker (WorkManager, foreground service)
    ↓
JpegToHeicConverter
    ├─ JpegMetadataReader (побайтовый разбор APP1 EXIF, XMP, Motion Photo, gain map)
    ├─ ExifBuilder (вшивание XMP в EXIF-блок как тег 700)
    ├─ HeifWriter (аппаратный кодек HEIC, addExifData побайтово)
    └─ MediaStoreWriter (регистрация HEIC в MediaStore, копирование байт)
    ↓
Room (processed_files, compression_stats, log_entries)
```

---

## Ключевые классы

| Файл | Назначение |
|------|------------|
| `media/JpegMetadata.kt` | Побайтовый разбор JPEG: APP1 EXIF-блок, XMP, Motion Photo (MPF-тег 0xB000/0xB001), gain map (0xB002 / HDRGainMap) |
| `media/ExifBuilder.kt` | Вшивание XMP-пакета в EXIF-блок как тег 700 (побайтово, с корректным сдвигом IFD/next-IFD) |
| `media/JpegToHeicConverter.kt` | Конвертация JPEG → HEIC через `HeifWriter` + побайтовый перенос EXIF+XMP |
| `media/MediaStoreWriter.kt` | Регистрация HEIC в MediaStore (копирование байт, наследование RELATIVE_PATH и дат) |
| `media/MediaStoreScanner.kt` | Скан `DCIM/Camera`, фильтры (возраст, скриншоты, обработанные) |
| `work/CompressionWorker.kt` | Периодический воркер + foreground-уведомление |
| `work/CompressionService.kt` | Foreground Service для OriginOS |
| `ui/HomeScreen.kt` | Главный экран: переключатели, статистика, кнопки, журнал |
| `ui/home/HomeViewModel.kt` | ViewModel: настройки, статистика, запуск воркеров |
| `data/db/` | Room: ProcessedFile, CompressionStat, LogEntry |
| `data/prefs/SettingsRepository.kt` | DataStore: вкл/выкл, качество, задержка, skip-hours, UltraHDR |

---

## Процесс конвертации (детально)

### 1. Сканирование (`MediaStoreScanner`)

- Запрос к `MediaStore.Images.Media` с фильтрами:
  - `MIME_TYPE = image/jpeg` (или `image/png` если включён тумблер скриншотов)
  - `RELATIVE_PATH LIKE "DCIM/Camera%"` (или `Pictures/Screenshots%`)
  - `DATE_TAKEN < (now - skipAgeHours)` — защита автовыйгрузки в облако
- Исключение уже обработанных (Room `processed_files`)
- Fallback даты: если `DATE_TAKEN = 0`, используется `DATE_MODIFIED`/`DATE_ADDED` (сек → мс)

### 2. Чтение метаданных (`JpegMetadataReader`)

- Потоковый разбор JPEG (без загрузки файла в память):
  - **APP1 EXIF-блок**: байты, начинающиеся с `"Exif\0\0"` + TIFF header — сохраняются **как есть**
  - **APP1 XMP-пакет**: байты, начинающиеся с `"http://ns.adobe.com/xap/1.0/\0"` — сохраняются как есть
  - **Motion Photo**: проверка MPF-тегов (0xB000/0xB001) в EXIF-блоке
  - **Gain map / UltraHDR**: проверка MPF-тега 0xB002 или XMP-признака `HDRGainMap`
  - **Ориентация**: чтение тега `TAG_ORIENTATION` через `ExifInterface`
  - **Размеры**: чтение из SOF-маркеров (0xC0..0xCF)

### 3. Вшивание XMP в EXIF (`ExifBuilder`)

**Проблема**: `ExifInterface.setAttribute` принимает только `String`, а XMP-пакет бинарный (может содержать произвольные UTF-8 байты). Побайтовый перенос XMP через `ExifInterface` невозможен.

**Решение**: XMP-пакет добавляется в TIFF-поток EXIF-блока как тег 700 (type=UNDEFINED, т.е. сырые байты):

1. Читаем IFD0: `entryCount`, список записей, `next-IFD offset`
2. Новая запись XMP вставляется **в конец списка записей IFD0** (перед `next-IFD offset`)
3. Данные XMP (>4 байт) размещаются в конец всего блока; в записи пишется offset на них
4. `entryCount += 1`, `next-IFD offset` сдвигается на `ENTRY_SIZE` (12 байт)
5. Всё остальное (прочие IFD, thumbnail) сдвигается без изменений

**Формат тега 700** (Exif 2.31, 4.6.5.1):
- Tag `0x02BC` (700), Type 7 (UNDEFINED), Count = длина XMP-пакета
- Если длина ≤ 4 байт — значение в inline-поле; иначе — offset в TIFF-потоке

**Если в исходном EXIF уже есть тег 700** — он не дублируется (проверка `hasXmpTag`).

### 4. Конвертация в HEIC (`JpegToHeicConverter`)

1. **Декодирование bitmap**:
   - Сначала `BitmapFactory.Options(inJustDecodeBounds = true)` для получения реальных размеров
   - Подбор `inSampleSize` так, чтобы bitmap не превысил ~100 Мп (защита от OOM)
   - Декодирование с учётом `inSampleSize`

2. **Запись HEIC** через `HeifWriter`:
   - `HeifWriter.Builder(path, width, height, INPUT_MODE_BITMAP)`
   - `.setQuality(quality)` (70–95, по умолчанию 85)
   - `.setRotation(rotationDegrees)` (из EXIF-ориентации: 0/90/180/270)
   - `writer.start()` → `writer.addBitmap(bitmap)` → `writer.addExifData(0, exifBlock, 0, exifBlock.size)` → `writer.stop(5000)`

3. **Побайтовый перенос EXIF**:
   - `meta.exif` (исходный APP1 EXIF-блок) + вшитый XMP-тег 700 → `HeifWriter.addExifData()`
   - `HeifWriter` пишет блок **как есть** в HEIF-контейнер (проверено в исходниках `WriterBase.java`)

4. **Порог экономии 10%**:
   - Если `heicSize >= jpegSize * 0.90` — HEIC удаляется, исходник остаётся
   - Логируется как `Skipped: Low gain`

### 5. Регистрация в MediaStore (`MediaStoreWriter`)

- `ContentValues`:
  - `DISPLAY_NAME` = исходное имя с расширением `.heic`
  - `MIME_TYPE` = `image/heic`
  - `RELATIVE_PATH` = наследуется от исходника (напр. `DCIM/Camera/`)
  - `SIZE` = размер HEIC-файла
  - `IS_PENDING` = 1 (завершается после копирования байт)
- Копирование байт HEIC-файла в `ContentResolver.openOutputStream(heicUri)`
- `IS_PENDING = 0` — объект завершён

### 6. Удаление исходного JPEG (`CompressionWorker`)

- `ContentResolver.delete(sourceUri, null, null)`
- Требует либо `MANAGE_EXTERNAL_STORAGE` (полный доступ), либо `createDeleteRequest` (API 34+, пользователь подтверждает)
- Если удаление не удалось — файл помечается как обработанный в Room, но исходник остаётся (логируется в журнал)

---

## Настройка Vivo / OriginOS

OriginOS агрессивно убивает фоновые процессы. После установки:

1. Откройте **Настройки приложения** (кнопка в UI)
2. Включите:
   - **Автозапуск**
   - **Фоновое энергопотребление** (или «Без ограничений»)
3. Отключите **оптимизацию батареи** (кнопка в UI)

**Почему это критично**: WorkManager с `PeriodicWorkRequest` и foreground service (`FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING`) должен переживать выключение экрана. OriginOS убивает фоновые процессы даже с foreground-уведомлением, если не granted «Автозапуск» и «Фоновое энергопотребление».

---

## Сборка

### Требования

- **JDK 17+** ( Corretto 21.0.13.1 установлен в `$HOME/.local/jdk`)
- **Android SDK** (`$HOME/Android/Sdk`):
  - `platform-tools`
  - `platforms;android-35`, `platforms;android-36`, `platforms;android-37.2`
  - `build-tools;36.0.0`, `build-tools;37.0.0`
- **Gradle 8.13** (wrapper в проекте)

### Окружение

```bash
export JAVA_HOME="$HOME/.local/jdk"
export ANDROID_HOME="$HOME/Android/Sdk"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"
```

Эти переменные уже прописаны в `~/.bashrc`.

### Сборка

```bash
cd /home/lxp/Android/PhotoCompressor

# Debug APK (без минификации)
./gradlew assembleDebug
# → app/build/outputs/apk/debug/app-debug.apk (31 MB)

# Release APK (с минификацией + shrink resources)
./gradlew assembleRelease
# → app/build/outputs/apk/release/app-release.apk (3.6 MB)
```

### Подпись release

Keystore НЕ хранится в репозитории. Для локальной сборки release:

```bash
keytool -genkeypair -v -keystore ~/photocompressor.jks -alias myalias -keyalg RSA -keysize 2048 -validity 10000

export RELEASE_STORE_FILE=$HOME/photocompressor.jks
export RELEASE_STORE_PASSWORD="..."
export RELEASE_KEY_ALIAS="myalias"
export RELEASE_KEY_PASSWORD="..."

./gradlew assembleRelease
```

Без переменных окружения release собирается **без подписи** (для тестовой установки используй debug-сборку).

---

## Технические детали и грабли

### 1. `compileSdk = 36`, не 37

AGP 8.13 официально поддерживает до API 36. Platform 37 доступен, но AGP не знает про хэш `android-37` и падает с ошибкой `Failed to find target with hash string 'android-37'`.

**Решение**: `compileSdk = 36`, `targetSdk = 36`. Это не мешает запуску на Android 17 (vivo X300 FE), потому что `targetSdk` — это не ограничение запуска, а indication что приложение тестировалось до API 36.

### 2. `ContentResolver.query()` не имеет 6-аргументной перегрузки со строкой LIMIT

Шестой аргумент `query()` — это `CancellationSignal`, а не строка LIMIT. MediaProvider принимает `"ORDER BY ... LIMIT n"` внутри sortOrder-строки.

**Решение**: LIMIT переносится в sortOrder:
```kotlin
context.contentResolver.query(
    collection,
    projection,
    selection,
    args,
    "${MediaStore.Images.Media.DATE_TAKEN} DESC LIMIT $limit",
)
```

### 3. `ExifInterface.saveAttributes()` не поддерживает HEIC

`saveAttributes()` работает только для JPEG, PNG, WebP. HEIC не пишется.

**Решение**: XMP-пакет вшивается в EXIF-блок как тег 700 **до** передачи в `HeifWriter.addExifData()`. Весь блок (EXIF + XMP) переносится побайтово.

### 4. `HeifWriter.addExifData()` требует блок, начинающийся с `"Exif\0\0"` + TIFF header

`HeifWriter` не принимает произвольные байты — только валидный EXIF-блок (JEITA CP-3451C Section 4.5.2).

**Решение**: `JpegMetadataReader` извлекает APP1 EXIF-блок **как есть** (включая `"Exif\0\0"` + TIFF header), без перекодировки.

### 5. Motion Photo и Gain map — пропускаются

- **Motion Photo**: содержит встроенное видео от камеры Vivo (MPF-тег 0xB000/0xB001). Конвертация в HEIC сломает видео.
- **Gain map / UltraHDR**: содержит HDR-информацию (MPF-тег 0xB002 или XMP-признак `HDRGainMap`). `HeifWriter` не поддерживает запись ISO 21496-1 Gain Map в HEIC.

**Решение**: файлы с Motion Photo или gain map пропускаются (`Skipped: Motion Photo`, `Skipped: UltraHDR (gain map)`). Это безопаснее, чем потерять HDR-информацию или видео.

### 6. OutOfMemoryError на 50+ Мп снимках

50-Мп JPEG при декодировании в ARGB_8888 занимает ~200 MB. На устройствах с ограниченной памятью это вызывает OOM.

**Решение**: 
- Сначала `BitmapFactory.Options(inJustDecodeBounds = true)` для получения реальных размеров
- Подбор `inSampleSize` так, чтобы bitmap не превысил ~100 Мп
- Освобождение ресурсов в `finally` (`bitmap.recycle()`)

### 7. Бэкап: БД не переносится

`mediaStoreId` привязаны к конкретному устройству. При восстановлении на другом устройстве сканер пропустил бы файлы, которых на новом устройстве нет.

**Решение**: в `backup_rules.xml` и `data_extraction_rules.xml` — `<include domain="database" path="."/>` + `<exclude domain="database" path="photocompressor.db"/>`. Бэкапятся только настройки (DataStore) и журнал.

### 8. Deprecated `hiltViewModel`

`androidx.hilt.navigation.compose.hiltViewModel` deprecated в пользу `androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel`.

**Решение**: импорт обновлён в `HomeScreen.kt` и `LogList.kt`.

### 9. KT-73255: `@ApplicationContext` применяется только к value-параметру

В Kotlin 2.2+ аннотации типа `@ApplicationContext` применяются только к value-параметру конструктора, но в будущем — и к полю. Это вызывает warning.

**Решение**: добавлен compiler flag `-Xannotation-default-target=param-property` в `app/build.gradle.kts`:
```kotlin
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.add("-Xannotation-default-target=param-property")
    }
}
```

### 10. `WorkManager.getWorkInfosFlow(uniqueWorkName=...)` не существует

В WorkManager 2.10.4 метод `getWorkInfosFlow` принимает `WorkQuery`, а не строку. Для unique work есть отдельный метод `getWorkInfosForUniqueWorkFlow(uniqueWorkName)`.

**Решение**: заменено на `getWorkInfosForUniqueWorkFlow("manual_compression")` и `getWorkInfosForUniqueWorkFlow("dry_run")`.

---

## Грабли живого устройства (vivo X300 FE / OriginOS 7, отладка 2026-12-22)

Всё ниже вычищено экспериментально через `adb` (dumpsys jobscheduler, logcat, run-as + sqlite).

### 11. `RequiresBatteryNotLow` глушит content-триггер на OriginOS

Триггерный джоб с `setRequiresBatteryNotLow(true)` + `addContentUriTrigger` висел в `Unsatisfied: CONTENT_TRIGGER` часами и НИКОГДА не срабатывал, хотя фото сделались. На Android 12+ OS может не будить джобы с комбинацией контент-триггера и battery-констрейнта.

**Решение**: у триггерного воркера battery-констрейнт УБРАН. У периодического (раз в сутки) оставлен — там TIMING_DELAY и так главный.

### 12. REPLACE на своё имя убивает RUNNING-воркер → ping-pong A/B

Перепланировка триггера в конце `doWork()` через `ExistingWorkPolicy.REPLACE` на то же unique-имя приводила к `Worker was cancelled`: WorkManager отменял текущий RUNNING-прогон и ставил новый. Два воркера гнались по кругу и портили журнал двойными записями.

**Решение**: два имени三代 — `photo_compression_trigger_a` / `_b`. Каждое поколение получает в inputData имя СЛЕДУЮЩЕГО и в `finally` перепланирует его. REPLACE нового имени не трогает текущий прогон.

### 13. Перепланировка триггера только в `finally`

Если исключение/остановка внутри `doWork()` обрывала код перепланировки — цепочка «сразу после съёмки» умирала НАВСЕГДА (OneTimeWork после SUCCEEDED не следит за MediaStore).

**Решение**: тело вынесено в `doWorkInternal()`,外面 обёртка `try { doWorkInternal() } finally { rescheduleTriggerIfEnabled() }`.

### 14. `cutoff = 0L` отбрасывал ВСЕ фото

В триггерном режиме фильтр возраста «отключался» через `cutoff = 0L`, но условие `dateTaken > cutoff` истина для всех фото после 1970 → цикл делал `continue` на каждой записи.

**Решение**: `cutoff = Long.MAX_VALUE` при `includeFresh = true`.

### 15. `setForeground()` роняет воркер на Android 14–17

FGS `mediaProcessing` из JobScheduler-триггера в фоне может кинуть `ForegroundServiceStartNotAllowedException` — воркер падал ДО сканирования, в журнале тишина.

**Решение**: в триггерном режиме FGS не поднимается вовсе (≤50 фото, 10-минутной квоты WorkManager хватает); в остальных — `try/catch`, при неудаче продолжаем без FGS.

### 16. `setTriggerContentMaxDelay` < `updateDelay` → тихий отказ

WorkManager бросает `IllegalArgumentException`, джоб НЕ СТАВИТСЯ ВООБЩЕ — воркер никогда не сработает без единой ошибки в UI.

**Решение**: updateDelay 10 с, maxDelay 60 с (maxDelay ≥ updateDelay всегда).

### 17. Два URI-триггера: `external` + `external_primary`

На Android 11+ MediaProvider шлёт изменения в оба volume-URI, а JobScheduler слушает их как РАЗНЫЕ пути. Один `EXTERNAL_CONTENT_URI` с `descendants=true` может не поймать события записи в `external_primary`.

**Решение**: `addContentUriTrigger` на оба: `MediaStore.Images.Media.EXTERNAL_CONTENT_URI` и `getContentUri(VOLUME_EXTERNAL_PRIMARY)`.

### 18. Камера Vivo дорисовывает файл 2–10 с (`IS_PENDING`)

Триггер срабатывает на INSERT (is_pending=1), а воркер стартует раньше, чем камера снимет `IS_PENDING=0` — сканер файл не видит, «тихо» 0 кандидатов.

**Решение**: `setTriggerContentUpdateDelay(10, TimeUnit.SECONDS)` — пауза после первого изменения контента.

### 19. Удаление оригинала: только `MANAGE_EXTERNAL_STORAGE`, и adb его не выдаст

Android 14+: `contentResolver.delete()` чужого медиа без полного доступа к файлам → HEIC откатывается, `Skipped: no delete permission`. **OriginOS блокирует `adb shell appops set ... MANAGE_EXTERNAL_STORAGE allow`** (команда exit=0, но статус `default`).

**Решение**: разрешение «Управлять всеми файлами» выдаётся ТОЛЬКО вручную в настройках. Без него сжатие работает, но оригиналы остаются (дубли).

### 20. Частичный доступ к фото = скрытый фильтр по своему пакету

Если пользователь при запросе `READ_MEDIA_IMAGES` нажал «Выбрать фото» (а не «Разрешить всё»), MediaStore добавляет к запросу `owner_package_name IN ('<наш пакет>')` — чужие фото (камеры) невидимы. Симптом: сканер всегда находит 0.

**ВАЖНО (подтверждено на устройстве)**: фильтр накладывается не только на скан, но и на **любой** запрос к MediaStore — включая чтение метаданных конкретного share-URI (`queryShareMeta`). При частичном доступе share-режим тоже молчит («URI не найден в MediaStore», processed=0).

**Решение**: только «Разрешить всё» (или «Управлять всеми файлами»). В логах MediaProvider видно `owner_package_name IN (...)` — быстрый признак проблемы.

### 21. Debug ↔ release: подписи не совпадают, `run-as` только в debug

- Установка release поверх debug: `INSTALL_FAILED_UPDATE_INCOMPATIBLE` → нужен `adb uninstall` (сбрасывает данные и разрешения!).
- Release-сборка не debuggable → `run-as` для чтения БД журнала не работает. Для отладки ставить debug.

### 22. Отладочный контур: logcat вместо журнала

Для диагностики триггера в `CompressionWorker` добавлен `Log.i("CompressionWorker", ...)`: каждое пробуждение (`doWork: ... includeFresh=...`), каждый кандидат, итог (`done: iterations=... processed=...`), перепланировка (`reschedule trigger → ...`). Смотреть: `adb logcat -s CompressionWorker`.

---

## Известные ограничения

1. **HEIC не поддерживает запись Gain Map (ISO 21496-1)** в текущей конфигурации `HeifWriter`. Файлы с UltraHDR/gain map пропускаются.

2. **Motion Photo не конвертируется**: встроенное видео от камеры Vivo теряется при конвертации в HEIC. Файлы пропускаются.

3. **Удаление исходного JPEG** требует `MANAGE_EXTERNAL_STORAGE` или подтверждения пользователя через `createDeleteRequest` (API 34+). Без этого исходник остаётся, но помечается как обработанный.

4. **OriginOS убивает фоновые процессы** даже с foreground service, если не granted «Автозапуск» и «Фоновое энергопотребление». Без этого воркер может не запуститься по расписанию.

5. **`compileSdk = 36`**, не 37: AGP 8.13 не поддерживает API 37. Это не мешает запуску на Android 17, но новые API 37 недоступны на этапе компиляции.

---

## Лицензия

MIT

---

## История изменений

### v1.0 (2026-12-22)

- Первый релиз
- Побайтовый перенос EXIF + XMP через `HeifWriter.addExifData()`
- Вшивание XMP в EXIF-блок как тег 700 (`ExifBuilder`)
- Пропуск Motion Photo и UltraHDR/gain map
- Порог экономии 10%
- Foreground service для OriginOS
- UI: переключатели, статистика, журнал, кнопки «Пробный прогон» / «Сжать сейчас»
- Сборка debug (31 MB) + release (3.6 MB, минификация)

### v1.1 (2026-12-22) — отладка на устройстве

- **Триггерный режим «сразу после съёмки» заработал** (WorkManager content-trigger, отдельный OneTimeWork)
- Ping-pong перепланировка триггера A/B — воркер больше не отменяется REPLACE'ом
- finally-гарантия перепланировки — цепочка не умирает при исключении
- Убран `RequiresBatteryNotLow` с триггерного джоба (глушил триггер на OriginOS)
- Два URI-триггера: `external` + `external_primary`
- Проверено на vivo X300 FE: фото → HEIC за ~10–60 с, метаданные побайтово, 7.4 МБ сэкономлено на 5 фото