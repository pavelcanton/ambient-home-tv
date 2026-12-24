# Ambient Home 3.2.0 (`versionCode=320`)

Крупное обновление встроенного **LAN Web-пульта PWA**, QR-подключения без зависимостей, управления громкостью и медиаклавишами без root, редактора Dock, галереи обоев, бэкапа настроек с откатом из браузера и усиленной per-IP защиты (**32 072 проверки** в 14 наборах автотестов).

> **Обновление поверх v3.0.x / v3.1.x без потери настроек:** официальный релиз подписывается тем же постоянным RSA-4096 сертификатом (`CN=Ambient Home, O=pavelcanton`, SHA-256 `0011e394417345dcc87a9fdafee389db81cbf799b6aadbe9b9e372f4597ec74c`) — можно устанавливать поверх предыдущей версии напрямую или автоматически через **Open Shelf / Obtainium**.

---

## Что нового для пользователя

### LAN Web-пульт v3.2.0 (полноценное PWA)
- **Устанавливаемое PWA (`GET /manifest.json`):** пульт можно закрепить на главный экран смартфона или ПК в полноэкранном режиме `standalone` (`theme_color: #090d14`) без внешних CDN и трекеров.
- **Громкость, медиа и ссылки без root:** регулировка громкости (`volume_set` в сырых шагах `STREAM_MUSIC` `0..volume.max`, `volume_step` `delta -5..5`), отключение звука (`volume_mute`), медиаклавиши (`Play/Pause`, `Next`, `Prev`, `Rewind`, `FF`, `Stop`), `POST /api/open_url`, `audio_blackout` и копирование UTF-8 текста (`POST /api/text` -> `"result":"copied_only"` без root / `"pasted"` с root-мостом) работают даже на нерутированных ТВ-приставках.
- **Режим тачпада (Couch Touchpad) и клавиатура ПК:** мгновенное переключение между классическим D-pad и сенсорной областью свайпов/тапа, а также режим горячих клавиш компьютера (стрелки, `Enter`, `Esc`/`Backspace`, `Space`).
- **Редактор Dock и приложений прямо с телефона (`POST /api/dock`, ключ `"op"`):** закрепление/открепление, перестановка порядка (`↑`/`↓`), скрытие/показ приложений (с защитой от скрытия самого лаунчера) и защита кнопок запуска от двойного нажатия.
- **Галерея и загрузка WebP-обоев (`GET /api/wallpapers`, `POST /api/wallpaper`, `/select`, `/delete`):** поддержка `.webp` в дополнение к `.jpg`/`.jpeg`/`.png` с проверкой сигнатур, выбор/удаление пользовательских обоев и автопереключение `BUILTIN -> ALL`.
- **Экспорт, импорт и откат резервной копии в браузере (`GET/POST /api/backup`, `POST /api/backup/rollback`):** скачивание и восстановление `ambient_home_backup.json` (`<= 256 КиБ`, с валидацией схемы и 1-клик откатом; PIN никогда не экспортируется, а при импорте сохраняются текущий PIN и `lastHandledBootId`).
- **Расширенная карточка телеметрии (`GET /api/status` и `?scope=lite`):** добавлены свободное/общее место в хранилище (`storageAvailMb`/`storageTotalMb`), цветовая индикация температуры SoC, скорость Wi-Fi (`linkSpeedMbps`), governor CPU и опциональный статус локального медиасервера.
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
| **Кодовая база (Deslop)** | `52` Kotlin-файла (`15` в `data/`, `15` в `model/`, `14` в `ui/`, `8` в корне), макс. `595` строк (`< 600` лимит) |
| **Детерминированный unsigned CI APK (`-Unsigned`)** | `AmbientHome-unsigned.apk` (`3,485,288` байт / `3.32 MB`, `SOURCE_DATE_EPOCH=1704067200`), SHA-256: `ebad6ced01d3c93f005aca5589ec2870c709cec34f36816d849074e4374a94b6` |
| **Локальный debug-signed APK (`build.ps1`)** | `AmbientHome.apk` (локальный `build/debug.keystore`, `apksigner` v2+v3) |
| **Релизный подписанный APK (GitHub Releases)** | `AmbientHome-3.2.0.apk` + `AmbientHome-3.2.0.apk.sha256` (подписывается внешним приватным keystore; контрольная сумма отличается от unsigned/debug сборок из-за APK Signing Block v2+v3) |
| **R8 `classes.dex`** | `665,404` байт (`649.8 KB`, `STORED` `method=0`, 4-байтное выравнивание `mod4=0`) |
| **Автотесты (лаунчер)** | `32,072 / 32,072` PASS (`12` Kotlin pure-JVM наборов = `30,435` + `PackDexTest` = `299` + `1,338 / 1,338` Node VM PWA проверок `web_remote_test.mjs`) |
| **Гигиена и линтеры** | `0` утечек по аудиту `export-github-repo.ps1`, `0` предупреждений `shellcheck -s sh` / `shfmt -ln posix` на `ambient_remote_bridge.sh` и `install-tv.sh` |
| **Сертификат подписи (релиз)** | `CN=Ambient Home, O=pavelcanton` (RSA 4096-bit, `apksigner` v2+v3, v4 отключён) |
| **SHA-256 сертификата** | `0011e394417345dcc87a9fdafee389db81cbf799b6aadbe9b9e372f4597ec74c` |

> **Проверка перед установкой:** сверьте `sha256sum -c AmbientHome-3.2.0.apk.sha256` (Linux/macOS) или `(Get-FileHash AmbientHome-3.2.0.apk -Algorithm SHA256).Hash` (Windows) с файлом контрольной суммы из официального GitHub Release и проверьте отпечаток сертификата `0011e394417345dcc87a9fdafee389db81cbf799b6aadbe9b9e372f4597ec74c`. Для независимой воспроизводимой проверки исходников соберите `build.ps1 -Unsigned` с `SOURCE_DATE_EPOCH=1704067200` и сверьте SHA-256 `ebad6ced01d3c93f005aca5589ec2870c709cec34f36816d849074e4374a94b6`.

---

## English Summary

**Ambient Home 3.2.0 (`versionCode=320`)** delivers a major upgrade to the embedded **LAN Web Remote PWA**, zero-dependency QR pairing, unrooted volume/media controls, browser Dock editing, settings backup/restore, and per-IP rate limiting while preserving `0` external dependencies, `~25 MB` RAM, and `0%` idle GPU load.

- **LAN Web Remote PWA v3.2.0 (`web_remote.html`, `LanWebRemoteRouter.kt`, `LanWebRemoteService.kt`):** Added standalone PWA manifest (`GET /manifest.json`), unrooted volume (`volume_set`, `volume_step`, `volume_mute`), media transport keys (`Play/Pause`, `Next`, `Prev`, `Rewind`, `FF`, `Stop`), `POST /api/open_url`, `GET /api/status?scope=lite`, unrooted clipboard copy (`POST /api/text` -> `copied_only`), Couch Touchpad & desktop PC keyboard shortcuts, interactive Dock editor (`POST /api/dock` `"op"`), wallpaper gallery (`GET /api/wallpapers`, `/select`, `/delete`) + `.webp` upload, PIN-free JSON backup (`<= 256 KiB`) + rollback (`POST /api/backup/rollback`), extended telemetry, and optional root-bridge live PNG screenshots + two-step confirmed reboot (`"confirm":"REBOOT"`).
- **Zero-Dep QR Pairing & Per-IP Auth Hardening (`MiniQr.kt`, `QrCodeView.kt`, `WebRemoteProtocol.kt`, `LanWebRemoteServer.kt`):** Pure-Kotlin ISO/IEC 18004 QR encoder (Byte mode v1–4, ECC-L) rendered directly on `Canvas` (`0` Bitmaps, strict `ui ⇸ data` boundary) encoding only `http://<tv-ip>:<port>` (never embedding PIN in URL); bounded 64-IP LRU `IpRateLimiter` so 5 bad PIN attempts lock out only the offending client IP (`429 Retry-After: 15`) without affecting other LAN devices.
- **Verification & Build Hygiene:** `32,072 / 32,072` automated checks PASS across 14 suites (`12` Kotlin pure-JVM suites = `30,435` + `PackDexTest` = `299` + `web_remote_test.mjs` = `1,338/1,338`), `52` Kotlin files (max `595` lines), deterministic unsigned CI APK (`SOURCE_DATE_EPOCH=1704067200`) `3,485,288` bytes (`3.32 MB`, SHA-256 `ebad6ced01d3c93f005aca5589ec2870c709cec34f36816d849074e4374a94b6`; official release APK signed externally with cert `0011e394...` and verified via its release `.sha256`), R8 `classes.dex` `665,404` bytes (`649.8 KB`, `STORED mod4=0`), `zipalign -p 4`, `apksigner` v2+v3 (v4 disabled), `0` privacy/metadata leaks in `export-github-repo.ps1`, and clean POSIX `shellcheck`.
