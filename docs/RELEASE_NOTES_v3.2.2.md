# Ambient Home 3.2.2 (`versionCode=322`)

Крупный релиз улучшений удобства (10 новых UX/фич-улучшений) и глубокого усиления безопасности, конкурентности, производительности и юридической чистоты по итогам полного слепого аудита **Crystal Clean v7** (`219` закрытых пунктов: `5 P0`, `154 P1`, `6 UX-QW`, `4 FEAT-QW`, `45 P2`, `5 W5`, `4/4` Верховный суд релиза `RELEASE_APPROVED`, `97.89%` / `98.68%` мутационное покрытие, `100%` перехват саботажа) + живая проверка на приставке HK1 RBOX K8 (`Android 13`).

> **Обновление поверх v3.0.x / v3.1.x / v3.2.0 / v3.2.1 без потери настроек:** официальный релиз подписывается тем же постоянным RSA-4096 сертификатом (`CN=Ambient Home, O=pavelcanton`, SHA-256 `0011e394417345dcc87a9fdafee389db81cbf799b6aadbe9b9e372f4597ec74c`) — можно устанавливать поверх предыдущей версии напрямую или автоматически через **Obtainium / Open Shelf**.

---

## Что нового для пользователей

### Удобство на телевизоре (*Obsidian Glass*)
- **Перестановка иконок в доке и сетке на лету (`UX-QW-01`):** в контекстном меню приложения (долгое нажатие `OK` или кнопка `MENU`) появился режим **«Переместить»** (движение стрелками `←`/`→` с подтверждением `OK`/`Назад`) и кнопка **«В начало»** — перенос плитки через весь док теперь занимает секунды вместо 10+ повторных открытий меню.
- **Авто-ночной кино-режим «По закату / рассвету» (`FEAT-QW-04`) и настраиваемое ночное затемнение (`FEAT-QW-02`):** переиспользует время восхода и заката из уже настроенной погоды Open-Meteo (`0` лишних запросов в сеть), а уровень ночного затемнения `nightDimPercent` теперь настраивается (`30–82%`) и на ТВ, и в Web-пульте.
- **Чёрный OLED-экран для аудио в одно нажатие (`FEAT-QW-02`):** нажмите `↓` в режиме заставки (или **«Тёмный экран»** в Web-пульте) для мгновенного гашения обоев при прослушивании музыки; повторное `↓` переключает пресеты яркости часов.
- **Выбор обоев на ТВ, обновление «Фото дня» и длинные интервалы (`FEAT-QW-02`):** в Настройках ТВ появились **«Выбрать обои…»**, **«Обновить Фото дня»** и расширенные пресеты автосмены (`1 мин – 24 ч` / `1440 мин`) и таймаута заставки (`1–60 мин`).
- **Единый стиль *Obsidian Glass* в Настройках и экономия памяти на 4K (`UX-QW-05`, `UX-QW-06`):** `SettingsActivity` переведена на токены `UiDesignSpec` (тёплый ночной тинт, подсказка D-pad внизу, ограничение ширины на ультрашироких экранах `<= 1480u`); 4K-док перешёл на векторный шейдер (`0 МБ` Bitmap вместо `4.38 МБ`, экономия `-11+ МБ` пиковой RAM на 4K).

### Мобильный LAN Web-пульт PWA и умный дом
- **Быстрые плитки избранного (`#favStrip`) и компактная мобильная шапка (`FEAT-QW-01`, `UX-QW-02`):** на смартфонах (`< 900px`) телеметрия сворачивается (`~382px → ~96px`, `-75%`), а избранные приложения, громкость и медиа-кнопки доступны в 1 тап прямо на первом экране без скролла.
- **Полный паритет настроек ТВ ↔ Web-пульт (`FEAT-QW-02`):** добавлены `dimPercent`, `nightDimPercent`, `useSunSchedule`, `clockStyle`, `homeMode`, `wallpaperSource`, `wallpaperIntervalMin`, `ambientTimeoutMin`, `showClock`, `dockPinnedOnly` и `wallpaperLocked`.
- **Нормализованная громкость в процентах (`0–100%`) и готовый пакет Home Assistant (`FEAT-QW-03`):** `POST /api/action` `volume_set` теперь принимает как сырые шаги `STREAM_MUSIC` (`"level"`), так и нормализованные проценты (`"percent": 0..100`), исключая случайные 100%-выстрелы громкости; обновлены готовый `extras/home-assistant/ambient_home_package.yaml` (`media_player`, `ambient_home_volume_pct`) и сниппеты с живым IP.
- **Умный предпросмотр бэкапа «Было → Станет» и локализация ошибок (`UX-QW-03`, `UX-QW-04`):** `POST /api/backup?dryRun=1` и экран Настроек ТВ показывают построчный дифф и предупреждения до применения импорта/отката, явно выводят ошибки записи на диск и локализуют 22 технических Java/schema-сообщения на русский.

---

## Безопасность, надёжность, протоколы и правовая чистота (`219` пунктов)

- **Конкурентность, жизненный цикл и сеть (`CONCURRENCY`, `BUG`, `SEC`):**
  - `SleepTimerController.onUserWake()` корректно прерывает сон даже во время 5-шагового затухания громкости (`CONCURRENCY-004`), закрыта гонка `AudioFocusRequest` (`CONCURRENCY-009`).
  - `LauncherStore.MUTATION_LOCK` больше не удерживается поверх `fsync`/`commit()`, устраняя паузы UI-потока при записи из Web-пульта (`CONCURRENCY-007`, `PERF-005`).
  - `HttpDeadlineSupport` больше не освобождает пермит семафора раньше завершения чтения, а `LanWebRemoteServer` применяет жёсткий таймаут записи ответа против Slow-Read (`CONCURRENCY-005`, `SEC-008`).
  - Исправлено застревание кнопки входа после `429` (`UX-001`), соблюдён WCAG 2.2 AA при 200% масштабе и добавлена клавиатурная доступность тоста Undo (`Alt+Z`, `UX-002`, `UX-003`); снятие галочки «Запомнить на этом устройстве» гарантированно очищает сохранённый PIN (`SEC-011`).
  - Атомарная промоция пред-импортного снимка отката (`W5-QA52-001`) и проверка `ambient_home_backup.json` (`<= 256 КиБ`) с отметкой `lastHandledBootId` (`BUG-004`, `BUG-005`).
- **Протоколы, графика и упаковка (`PROTO`, `HW`, `PERF`, `LEGAL`):**
  - Усилены валидаторы WebP (RFC 9649) и JPEG (ITU-T T.81), исправлена совместимость `WallpaperSurfaceView` с HWUI (`HW-002`), выровнен список `PROTECTED_PACKAGES` (`27` пакетов) между `RootBridgeClient` и демоном Root-моста (`PROTO-001`), а демон перестал отклонять штатные права `0771` каталога `files/` на свежем Android 13 (`BUG-006`).
  - **Юридическая чистота (`LEGAL-002`, `LEGAL-003`):** полная атрибуция **Wikimedia Commons** (`CC BY 4.0` / `CC BY-SA 4.0`, exact license URI и пометка о модификации crop/dim) на главном экране и в sidecar-файлах сохранённых обоев; кликабельная атрибуция **Open-Meteo (`CC BY 4.0`, некоммерческий Free API)** на ТВ, в заставке, в Web-пульте и в `META-INF/THIRD_PARTY_NOTICES.txt`.
  - **Сборка и тулкит (`CONCURRENCY-001..003`, `SEC-001`, `BUG-001`, `PROTO-003/004`):** атомарная замена артефактов в `build.ps1`/`fetch-toolchain.ps1`/`export-github-repo.ps1`, защита от split-brain lock во всех 4 POSIX-демонах, сохранение холодного старта `adb.exe`, усиленная редакция PII в бэкапах HK1, полная проверка CRC-32 полезной нагрузки `STORED` `classes.dex` и `resources.arsc` в `PackDex --verify` (`W5-SAB-R1-02`), и оптимизация R8 DEX ниже бюджета `700 KiB`.

---

## Проверка сборки и качества

| Артефакт / метрика | Значение |
| :--- | :--- |
| **Версия** | `3.2.2` (`versionCode=322`, `minSdk=26`, `targetSdk=33`) |
| **Кодовая база (Deslop)** | `52` Kotlin-файла (`15` в `data/`, `15` в `model/`, `14` в `ui/`, `8` в корне), макс. `598` строк (`< 600` лимит) |
| **Детерминированный unsigned CI APK (`-Unsigned`)** | `AmbientHome-unsigned.apk` (`3,547,332` байт / `3.38 MB`, `SOURCE_DATE_EPOCH=1704067200`), SHA-256: `e3ef4e84aa6f43119e133e8a4b7e0385f6c9775121053e2d98ca534c2d354898` |
| **Релизный подписанный APK (GitHub Releases)** | `AmbientHome-3.2.2.apk` (`3,556,428` байт / `3.39 MB`) + `AmbientHome-3.2.2.apk.sha256` (SHA-256: `77422a01776cf453f41149a45083eb3a5436899ba4c15899416ba19db80d24a7`) |
| **R8 `classes.dex`** | `715,436` байт (`698.7 KB`, `STORED` `method=0`, 4-байтное выравнивание `mod4=0`) |
| **Автотесты (лаунчер)** | `34,907 / 34,907` PASS (`12` Kotlin pure-JVM наборов = `32,996` + `PackDexTest` = `343` + `1,568 / 1,568` Node VM PWA проверок `web_remote_test.mjs`) |
| **Живая проверка на HK1 RBOX K8 (Android 13)** | `tv-check.ps1` `0` замечаний (`22–24 MB PSS`, AOT `speed`, `0` падений, `0` AVC, `uid=2000`), живой `/api/screenshot` через Root-мост `200 OK` (`1920×1080`, `3.42 с`) |
| **Сертификат подписи (релиз)** | `CN=Ambient Home, O=pavelcanton` (RSA 4096-bit, `apksigner` v2+v3, v1/v4 отключены) |
| **SHA-256 сертификата** | `0011e394417345dcc87a9fdafee389db81cbf799b6aadbe9b9e372f4597ec74c` |

> **Проверка перед установкой:** сверьте `sha256sum -c AmbientHome-3.2.2.apk.sha256` (Linux/macOS) или `(Get-FileHash AmbientHome-3.2.2.apk -Algorithm SHA256).Hash` (Windows) с файлом контрольной суммы из официального GitHub Release и проверьте отпечаток сертификата `0011e394417345dcc87a9fdafee389db81cbf799b6aadbe9b9e372f4597ec74c`. Для независимой воспроизводимой проверки исходников соберите `build.ps1 -Unsigned` с `SOURCE_DATE_EPOCH=1704067200` и сверьте SHA-256 `e3ef4e84aa6f43119e133e8a4b7e0385f6c9775121053e2d98ca534c2d354898` (без релизной подписи локальный `build.ps1` использует эфемерный debug keystore).

---

## English Summary

**Ambient Home 3.2.2 (`versionCode=322`)** delivers 10 high-ROI user-experience & feature upgrades alongside 219 verified security, concurrency, protocol, performance, and legal fixes (`5 P0`, `154 P1`, `6 UX-QW`, `4 FEAT-QW`, `45 P2`, `5 W5`, blind `4/4` Supreme Release Court `RELEASE_APPROVED`, `97.89%` / `98.68%` mutation score, `100%` sabotage catch rate) and live Android 13 TV box verification.

- **TV UX & Living-Room Features:** Grab-and-Slide inline Dock/Grid reorder (`←`/`→`) & **Move to Start** (`UX-QW-01`); automatic **Sunset/Sunrise Night Cinema Mode** reusing Open-Meteo solar times (`0` extra network calls, `FEAT-QW-04`) plus adjustable `nightDimPercent` (`30–82%`); **1-press True OLED Audio Blackout** (`↓` in Ambient) with clock brightness presets; on-TV wallpaper item picker, Force-Refresh Photo of the Day, and extended schedules (`1m–24h`, `FEAT-QW-02`); unified *Obsidian Glass* Settings (`UX-QW-05`) and zero-bitmap vector 4K dock glass saving `-11+ MB` peak 4K RAM (`UX-QW-06`).
- **Web Remote PWA & Smart Home:** Above-the-fold Quick Favorites strip (`#favStrip`, `FEAT-QW-01`), collapsible mobile telemetry header (`-75%` height, `UX-QW-02`), full TV ↔ Web Remote appearance parity, normalized `0–100%` volume (`volume_set` `percent`) + complete Home Assistant `media_player` package (`FEAT-QW-03`), read-only `POST /api/backup?dryRun=1` **Before → After** diff preview + localized error mapping (`UX-QW-03`, `UX-QW-04`), and WCAG 2.2 AA 200%-zoom / keyboard toast reachability (`Alt+Z`).
- **Security, Protocol, Build & Legal Hardening:** Closed all 5 `P0` issues (backup PII redaction, atomic build/export promotion, split-brain POSIX lockdirs, cold-start `adb.exe` Job-Object kill), fixed mid-fade `SleepTimerController.onUserWake()`, removed `fsync` stalls under `LauncherStore.MUTATION_LOCK`, hardened RFC 9649 WebP / ITU-T T.81 JPEG / `PackDex` CRC-32 payload verification, aligned 27 protected `FORCESTOP` packages, fixed Android 13 `0771` files-dir bridge compatibility, and completed full Wikimedia Commons `CC BY` / `CC BY-SA 4.0` and Open-Meteo `CC BY 4.0` attribution (`256 KiB` backup cap, `52` Kotlin files `< 600` LOC).
- **Verification:** `34,907 / 34,907` automated checks PASS across 14 launcher suites (`12` pure-JVM Kotlin = `32,996` + `PackDexTest` = `343` + `web_remote_test.mjs` = `1,568`), deterministic unsigned CI APK `3,547,332` bytes (`3.38 MB`, `SOURCE_DATE_EPOCH=1704067200`, SHA-256 `e3ef4e84aa6f43119e133e8a4b7e0385f6c9775121053e2d98ca534c2d354898`), official signed release `AmbientHome-3.2.2.apk` `3,556,428` bytes (`3.39 MB`, SHA-256 `77422a01776cf453f41149a45083eb3a5436899ba4c15899416ba19db80d24a7`, cert `0011e394...`), R8 `classes.dex` `715,436` bytes (`698.7 KB`, `STORED mod4=0`), and live HK1 RBOX K8 Android 13 verification (`22–24 MB PSS`, `0` crashes, `0` AVC, live `/api/screenshot` `200 OK` in `3.42s`).
