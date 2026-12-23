# PhotoCompressor — указатель

Все детали — в [README.md](README.md), особенно раздел **«Грабли живого устройства»** (22 пункта, отладка 2026-12-22 на vivo X300 FE).

## Рантайм

```
JAVA_HOME=$HOME/.local/jdk          # Corretto 21 (apt не нужен)
ANDROID_HOME=$HOME/Android/Sdk
./gradlew assembleDebug|assembleRelease
```

APK: `app/build/outputs/apk/{debug,release}/app-*.apk`. Keystore НЕ в репозитории — для release задай `RELEASE_STORE_FILE/STORE_PASSWORD/KEY_ALIAS/KEY_PASSWORD` (см. README).

## Ключевые факты (кратко)

- **Триггер «сразу после съёмки»** — отдельный OneTimeWork `CompressionWorker` с `addContentUriTrigger` на `external` + `external_primary`, updateDelay 10 с / maxDelay 60 с. Ping-pong перепланировка A/B в `finally` (REPLACE на своё имя убивал RUNNING-воркер).
- **Battery-констрейнт у триггера убран** — на OriginOS глушил content-trigger.
- **Удаление оригинала требует `MANAGE_EXTERNAL_STORAGE`**, выданного вручную в настройках (adb appops set блокируется OriginOS).
- **Отладка**: debug-сборка (run-as работает, release не debuggable; подписи debug/release конфликтуют — нужен uninstall). Лог воркера: `adb logcat -s CompressionWorker`.
- **compileSdk = 36** (AGP 8.13 не знает android-37), minSdk 35.