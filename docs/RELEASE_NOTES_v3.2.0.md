# Ambient Home 3.2.0 (`versionCode=320`)

Крупное обновление встроенного **LAN Web-пульта PWA**, QR-подключения без зависимостей, управления громкостью и медиаклавишами без root, редактора Dock, бэкапа настроек из браузера и усиленной per-IP защиты (**23 253 проверки** в 10 наборах автотестов).

> **Обновление поверх v3.0.x / v3.1.x без потери настроек:** официальный релиз подписывается тем же постоянным RSA-4096 сертификатом (`CN=Ambient Home, O=pavelcanton`, SHA-256 `0011e394417345dcc87a9fdafee389db81cbf799b6aadbe9b9e372f4597ec74c`) — можно устанавливать поверх предыдущей версии напрямую или автоматически через **Open Shelf / Obtainium**.

---

## Что нового для пользователя

### LAN Web-пульт v3.2.0 (полноценное PWA)
- **Устанавливаемое PWA (`GET /manifest.json`):** пульт можно закрепить на главный экран смартфона или ПК в полноэкранном режиме `standalone` (`theme_color: #090d14`) без внешних CDN и трекеров.
- **Громкость и управление воспроизведением без root:** регулировка громкости (`volume_set`), отключение звука (`volume_mute`) и медиаклавиши (`Play/Pause`, `Next`, `Prev`) работают через стандартный `AudioManager` поверх любых плееров даже на нерутированных ТВ-приставках.
- **Режим тачпада (Couch Touchpad) и клавиатура ПК:** мгновенное переключение между классическим D-pad и сенсорной областью свайпов/тапа, а также режим горячих клавиш компьютера (стрелки, `Enter`, `Esc`/`Backspace`, `Space`).
- **Редактор Dock и приложений прямо с телефона (`POST /api/dock`):** закрепление/открепление, перестановка порядка (`↑`/`↓`), скрытие/показ приложений (с защитой от скрытия самого лаунчера) и защита кнопок запуска от двойного нажатия.
- **Загрузка WebP-обоев и автопереключение источника (`POST /api/wallpaper`):** поддержка `.webp` в дополнение к `.jpg`/`.jpeg`/`.png` с проверкой сигнатур; если выбран источник «Встроенные фото», лаунчер автоматически переключается на «Встроенные + свои» (`ALL`) с уведомлением в интерфейсе.
- **Экспорт и импорт резервной копии в браузере (`GET/POST /api/backup`):** скачивание и восстановление `ambient_home_backup.json` (`<= 64 КиБ`, с валидацией схемы; PIN никогда не экспортируется, а при импорте сохраняются текущий PIN и `lastHandledBootId`).
- **Расширенная карточка телеметрии (`GET /api/status`):** добавлены свободное/общее место в хранилище (`storageAvailMb`/`storageTotalMb`), цветовая индикация температуры SoC, скорость Wi-Fi (`linkSpeedMbps`), governor CPU и опциональный статус локального медиасервера.
- **Скриншот экрана и защищённая перезагрузка (при наличии root-моста):** просмотр и скачивание PNG-скриншота (`GET /api/screenshot`, неблокирующий `ReentrantLock.tryLock()`, post-completion cooldown `2с`, таймаут аппаратного захвата `screencap` `8с` на RK3528 / `15с` в PWA, лимит `8 МиБ`, проверка PNG-сигнатуры и защита от symlink) и двухшаговая перезагрузка ТВ (`"confirm":"REBOOT"`), а также сериализованная вставка текста без гонки буфера обмена.

### QR-код без зависимостей и безопасность
- **Встроенный QR-кодер (`MiniQr.kt`) и `QrCodeView.kt`:** чистый Kotlin-кодер ISO/IEC 18004 (Byte mode, версии 1–4, ECC-L, 0 внешних библиотек) рисует QR-код адреса `http://<tv-ip>:<port>` напрямую на `Canvas` (`0` аллокаций `Bitmap`, `0%` нагрузки GPU в простое) в окне настроек Web-пульта. PIN никогда не включается в URL — он отображается рядом крупным текстом.
- **Per-IP защита от перебора PIN (`IpRateLimiter`):** 5 неверных попыток с одного клиента блокируют на 15 секунд (`429 Retry-After: 15`) только этот IP (ограниченный LRU на 64 адреса), не мешая другим устройствам в домашней сети.
- **Модульная архитектура (`deslop-please`):** протокольные валидаторы и лимитер вынесены в чистый JVM-модуль `model/WebRemoteProtocol.kt`, операции Dock — в `model/AppOrdering.kt`, версия унифицирована константой `APP_VERSION = "3.2.0"` в `model/Models.kt`, все файлы исходников строго `< 600` строк.

---

## Проверка сборки и качества

| Артефакт / метрика | Значение |
| :--- | :--- |
| **Версия** | `3.2.0` (`versionCode=320`, `minSdk=26`, `targetSdk=33`) |
| **Файлы релиза** | `AmbientHome-3.2.0.apk` (`3,269,596` байт / `3.12 MB`) + `AmbientHome-3.2.0.apk.sha256` |
| **SHA-256 релизного APK** | `4b78e6e39a11952ac92959016a4ab8dadedcff4546167198ceea10eb70c090c3` |
| **R8 `classes.dex`** | `498,852` байт (`487.2 KB`, `STORED` `method=0`, 4-байтное выравнивание `mod4=0`) |
| **Автотесты (лаунчер)** | `23,253 / 23,253` PASS (`9` Kotlin pure-JVM наборов = `22,846` проверок + `407 / 407` Node VM PWA проверок `web_remote_test.mjs`) |
| **Гигиена и линтеры** | `0` утечек по аудиту `export-github-repo.ps1`, `0` предупреждений `shellcheck -s sh` / `shfmt -ln posix` на `ambient_remote_bridge.sh` |
| **Сертификат подписи (релиз)** | `CN=Ambient Home, O=pavelcanton` (RSA 4096-bit, `apksigner` v2+v3, v4 отключён) |
| **SHA-256 сертификата** | `0011e394417345dcc87a9fdafee389db81cbf799b6aadbe9b9e372f4597ec74c` |

> **Проверка перед установкой:** сверьте `sha256sum -c AmbientHome-3.2.0.apk.sha256` (Linux/macOS) или `(Get-FileHash AmbientHome-3.2.0.apk -Algorithm SHA256).Hash` (Windows) с файлом контрольной суммы из официального релиза и проверьте отпечаток сертификата `0011e394417345dcc87a9fdafee389db81cbf799b6aadbe9b9e372f4597ec74c`.

---

## English Summary

**Ambient Home 3.2.0 (`versionCode=320`)** delivers a major upgrade to the embedded **LAN Web Remote PWA**, zero-dependency QR pairing, unrooted volume/media controls, browser Dock editing, settings backup/restore, and per-IP rate limiting while preserving `0` external dependencies, `~25 MB` RAM, and `0%` idle GPU load.

- **LAN Web Remote PWA v3.2.0 (`web_remote.html`, `LanWebRemoteRouter.kt`, `LanWebRemoteService.kt`):** Added standalone PWA manifest (`GET /manifest.json`), unrooted volume/mute and media transport keys via `AudioManager.dispatchMediaKeyEvent`, Couch Touchpad & desktop PC keyboard shortcut toggle, interactive Dock/app visibility editor (`POST /api/dock`), `.webp` wallpaper upload with automatic `BUILTIN -> ALL` source switching, PIN-free JSON backup export/import (`GET/POST /api/backup`), extended storage/thermal/CPU-governor telemetry, serialized clipboard paste, and optional root-bridge live PNG screenshots (`GET /api/screenshot`, non-blocking `ReentrantLock.tryLock()`, 2s post-completion cooldown, 8s RK3528 hardware `screencap` timeout / 15s PWA timeout, symlink/magic/8 MiB guards) + two-step confirmed reboot (`"confirm":"REBOOT"`).
- **Zero-Dep QR Pairing & Per-IP Auth Hardening (`MiniQr.kt`, `QrCodeView.kt`, `WebRemoteProtocol.kt`, `LanWebRemoteServer.kt`):** Pure-Kotlin ISO/IEC 18004 QR encoder (Byte mode v1–4, ECC-L) rendered directly on `Canvas` (`0` Bitmaps, strict `ui ⇸ data` boundary) encoding only `http://<tv-ip>:<port>` (never embedding PIN in URL); bounded 64-IP LRU `IpRateLimiter` so 5 bad PIN attempts lock out only the offending client IP (`429 Retry-After: 15`) without affecting other LAN devices.
- **Verification & Build Hygiene:** `23,253 / 23,253` automated checks PASS across 10 suites (`9` Kotlin pure-JVM suites = `22,846` + `web_remote_test.mjs` = `407/407`), release APK `3,269,596` bytes (`3.12 MB`, SHA-256 `4b78e6e39a11952ac92959016a4ab8dadedcff4546167198ceea10eb70c090c3`), R8 `classes.dex` `498,852` bytes (`487.2 KB`, `STORED mod4=0`), `zipalign -p 4`, `apksigner` v2+v3 (v4 disabled), `0` privacy/metadata leaks in `export-github-repo.ps1`, and clean POSIX `shellcheck`/`shfmt` on `extras/root-bridge/ambient_remote_bridge.sh`.
