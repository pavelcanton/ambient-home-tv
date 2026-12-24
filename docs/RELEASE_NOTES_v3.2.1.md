# Ambient Home 3.2.1 (`versionCode=321`)

Крупный релиз усиления безопасности, отказоустойчивости, конкурентности и полировки по итогам полного слепого аудита **Crystal Clean v7** (262 закрытых дефекта с TDD-доказательствами, 4/4 Верховный суд релиза, 100% перехват саботажа, 93.5%/95.0% мутационное покрытие) + живая проверка на приставке HK1 RBOX K8 (`Android 13`).

> **Обновление поверх v3.0.x / v3.1.x / v3.2.0 без потери настроек:** официальный релиз подписывается тем же постоянным RSA-4096 сертификатом (`CN=Ambient Home, O=pavelcanton`, SHA-256 `0011e394417345dcc87a9fdafee389db81cbf799b6aadbe9b9e372f4597ec74c`) — можно устанавливать поверх предыдущей версии напрямую или автоматически через **Obtainium / Open Shelf**.

---

## Что улучшено и исправлено

### Надёжность, конкурентность и защита от сбоев
- **LAN Web-пульт PWA (`res/raw/web_remote.html`, `LanWebRemoteRouter.kt`, `LanWebRemoteServer.kt`, `LanWebRemoteBackend.kt`):**
  - Исправлена гонка, при которой фоновый опрос `/api/status` затирал редактируемые поля настроек (ночные часы, город погоды, MAC/имя WoL) при смене фокуса на парный input или кнопку сохранения, а также гонка параллельных сохранений `POST /api/config`.
  - Устранено потенциальное зацикливание очереди громкости (`drainVolumeQueue`) на ТВ с фиксированной HDMI/CEC громкостью и гонка выхода (`handleExternalLogout`) в нескольких вкладках.
  - Валидация активной частоты AFR больше не затирает дробное `23.976` целочисленным `24` при lite-опросе.
  - Улучшена адаптивность всплывающих тостов Undo на узких экранах `320×568` при 200% масштабе текста.
- **Сетевые клиенты, кэш и обои (`WallpaperWeatherHelpers.kt`, `WeatherClient.kt`, `OnlineWallpaperProvider.kt`, `SettingsBackupCodec.kt`):**
  - Закрыт дедлок в `DeadlineQueueInputStream` на валидных HTTP 200 ответах `>= 32 КБ`.
  - Исправлено восстановление прогноза погоды после скачка системных часов (мертвая батарейка RTC → синхронизация NTP).
  - Усилена проверка путей и симлинков при атомарной записи бэкапов (`ambient_home_backup.json`, лимит `256 КиБ`) и строгая валидация типов при импорте.
  - Полная атрибуция **Apache-2.0 / JetBrains Kotlin** (`META-INF/THIRD_PARTY_NOTICES.txt` внутри APK и в репозитории), **Open-Meteo CC BY 4.0** и **Wikimedia Commons / Bing** с корректным User-Agent.
- **Жизненный цикл, таймер сна и Android 13+/14+ (`MainActivity.kt`, `SleepTimerController.kt`, `AppLifecyclePolicy.kt`, `SettingsExtraHelper.kt`):**
  - Запрос разрешения `POST_NOTIFICATIONS` на **Android 13+ (API 33+)** при старте для прозрачности уведомления Web-пульта (`8765`, включён по умолчанию в домашней LAN).
  - Подключён UI-диалог и переход в настройки `SCHEDULE_EXACT_ALARM` на Android 14+ с безопасным откатом к неточному будильнику вместо потери таймера.
  - Защита токенов затемнения (`SleepBlackoutMachine`) от устаревших поколений и ложных пробуждений при передаче фокуса.
- **Опциональный Root-мост (`extras/root-bridge/ambient_remote_bridge.sh`):**
  - Автоопределение ридера FIFO (`_probe_fifo_reader`): мгновенное чтение без форков через `mksh read -r -t -n` на Android `toybox 0.8.6` (устраняет зависание `toybox dd bs=256 count=1`, из-за которого `/api/screenshot` и команды моста уходили в 504/таймаут на Android 13) с полным сохранением GNU `dd` пути на Linux/CI.
  - Защита от symlink TOCTOU, атомарный staging в `0700`, восстановление брошенных lock-директорий после сбоя питания и единый 11-командный белый список.

---

## Проверка сборки и качества

| Артефакт / метрика | Значение |
| :--- | :--- |
| **Версия** | `3.2.1` (`versionCode=321`, `minSdk=26`, `targetSdk=33`) |
| **Кодовая база (Deslop)** | `52` Kotlin-файла (`15` в `data/`, `15` в `model/`, `14` в `ui/`, `8` в корне), макс. `595` строк (`< 600` лимит) |
| **Детерминированный unsigned CI APK (`-Unsigned`)** | `AmbientHome-unsigned.apk` (`3,485,288` байт / `3.32 MB`, `SOURCE_DATE_EPOCH=1704067200`), SHA-256: `4eb1cdb298b37a2b68a755fdb7227fa982d6d364ac314e69413ba59788f87d67` |
| **Релизный подписанный APK (GitHub Releases)** | `AmbientHome-3.2.1.apk` (`3,494,988` байт / `3.33 MB`) + `AmbientHome-3.2.1.apk.sha256` (SHA-256: `969d7149daf7ae6fcdae458998c582ff2cfa9afa0d35bf868f174f64264cfdbc`) |
| **R8 `classes.dex`** | `665,404` байт (`649.8 KB`, `STORED` `method=0`, 4-байтное выравнивание `mod4=0`) |
| **Автотесты (лаунчер)** | `32,086 / 32,086` PASS (`12` Kotlin pure-JVM наборов = `30,441` + `PackDexTest` = `299` + `1,346 / 1,346` Node VM PWA проверок `web_remote_test.mjs`) |
| **Живая проверка на HK1 RBOX K8 (Android 13)** | `tv-check.ps1` `0` замечаний (`26 MB PSS`, AOT `speed`, `0` падений, `0` AVC), живой `/api/screenshot` через Root-мост `200 OK` (`1920×1080`, `2.95 с`) |
| **Сертификат подписи (релиз)** | `CN=Ambient Home, O=pavelcanton` (RSA 4096-bit, `apksigner` v2+v3, v1/v4 отключены) |
| **SHA-256 сертификата** | `0011e394417345dcc87a9fdafee389db81cbf799b6aadbe9b9e372f4597ec74c` |

> **Проверка перед установкой:** сверьте `sha256sum -c AmbientHome-3.2.1.apk.sha256` (Linux/macOS) или `(Get-FileHash AmbientHome-3.2.1.apk -Algorithm SHA256).Hash` (Windows) с файлом контрольной суммы из официального GitHub Release и проверьте отпечаток сертификата `0011e394417345dcc87a9fdafee389db81cbf799b6aadbe9b9e372f4597ec74c`. Для независимой воспроизводимой проверки исходников соберите `build.ps1 -Unsigned` с `SOURCE_DATE_EPOCH=1704067200` и сверьте SHA-256 `4eb1cdb298b37a2b68a755fdb7227fa982d6d364ac314e69413ba59788f87d67`.

---

## English Summary

**Ambient Home 3.2.1 (`versionCode=321`)** is a comprehensive security, concurrency, and reliability hardening release verified by a blind 4/4 Supreme Release Court audit (262 closed defects with TDD proofs, 93.5%/95.0% mutation score, 100% sabotage detection) and live Android 13 TV box testing.

- **Web Remote PWA & API Hardening:** Fixed background `/api/status` poll clobbering active Settings edits and overlapping save races; prevented infinite volume-queue loops on fixed-volume HDMI/CEC TVs; preserved exact fractional AFR refresh rates on lite polls; hardened multi-tab logout races and narrow `320×568` Undo toast hit targets.
- **Core Reliability & Legal Compliance:** Fixed `>=32 KB` HTTP stream deadlock in `DeadlineQueueInputStream`; guarded weather forecast math against dead-RTC NTP clock jumps; hardened backup JSON schema/path checks (`256 KiB` cap); wired Android 13+ `POST_NOTIFICATIONS` and Android 14+ `SCHEDULE_EXACT_ALARM` disclosure/fallback; bundled `META-INF/THIRD_PARTY_NOTICES.txt` (Apache-2.0 + JetBrains Kotlin NOTICE) and Open-Meteo `CC BY 4.0` / Wikimedia attribution.
- **Root Bridge Android `toybox` Compatibility (`extras/root-bridge/ambient_remote_bridge.sh`):** Added `_probe_fifo_reader` auto-detection using zero-fork `mksh read -r -t -n` on Android `toybox 0.8.6` (fixing `toybox dd bs=256 count=1` hanging until timeout on live Android 13) while keeping GNU `dd` on Linux/CI, plus symlink/TOCTOU and power-cut lock recovery hardening.
- **Verification:** `32,086 / 32,086` automated checks PASS across 14 suites (`12` Kotlin pure-JVM = `30,441` + `PackDexTest` = `299` + `web_remote_test.mjs` = `1,346`), `52` Kotlin files (max `595` LOC), deterministic unsigned CI APK `3,485,288` bytes (`3.32 MB`, `SOURCE_DATE_EPOCH=1704067200`, SHA-256 `4eb1cdb298b37a2b68a755fdb7227fa982d6d364ac314e69413ba59788f87d67`), official signed release `AmbientHome-3.2.1.apk` (`3.33 MB`, SHA-256 `969d7149daf7ae6fcdae458998c582ff2cfa9afa0d35bf868f174f64264cfdbc`, cert `0011e394...`), R8 `classes.dex` `665,404` bytes (`649.8 KB`, `STORED mod4=0`), and live Android 13 HK1 verification (`26 MB PSS`, `0` crashes, live `/api/screenshot` 200 OK).
