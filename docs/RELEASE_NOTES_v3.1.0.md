# Ambient Home 3.1.0 (`versionCode=21`)

Крупное визуальное обновление **«Obsidian Glass & Warm Cinema Horology»** и масштабное укрепление надёжности, безопасности и автотестов (**22 890 проверок** в 9 наборах).

> **Обновление поверх v3.0.x без потери настроек:** релиз подписан тем же постоянным RSA-4096 сертификатом (`CN=Ambient Home, O=pavelcanton`, SHA-256 `0011e394417345dcc87a9fdafee389db81cbf799b6aadbe9b9e372f4597ec74c`) — можно устанавливать поверх предыдущей версии напрямую или автоматически через **Open Shelf / Obtainium**.

---

## Что нового для пользователя

### Новый дизайн «Obsidian Glass»
- **Глубокие дымчатые стеклянные панели с верхним бликом:** док, сетка всех приложений (6×3), капсулы верхней панели, контекстные меню и строки настроек получили единую палитру полуночного стекла с мягким верхним световым ребром и высоким контрастом (`10:1–16:1`) поверх любых обоев.
- **Чёткий фокус на 10-футовом экране:** выбранная плитка плавно приподнимается, получает мягкий цветовой ореол, защитный тёмный внутренний контур (белое кольцо не сливается с белыми иконками Chrome / Яндекс / LocalSend) и аккуратную дымчатую подпись сверху.
- **Бесшовные часы и чистая Ambient-заставка:** в заставке полностью убрана прямоугольная подложка — часы и дата мягко лежат в бесшовной радиальной виньетке и легко читаются даже поверх ярких горных пейзажей (`14.7:1`–`15.7:1`); аналоговый циферблат получил улучшенную читаемость и нулевые аллокации при сдвиге пикселей.
- **Ноль системных эмодзи в диалогах:** все значки в контекстном меню и быстрых действиях заменены на аккуратные векторные иконки единой толщины; исправлена 8-зубая шестерёнка Настроек; добавлены табличные цифры (`tnum`) для часов и прогноза погоды, а также подтверждение ввода по аппаратной кнопке `Enter`.

### Надёжность, безопасность и Web-пульт
- **Защита таймера сна и жизненного цикла:** закрыт внешний спуфинг перехода в чёрный ночной экран (`SleepBlackoutMachine` с одноразовым токеном), устранены гонки при обновлении списка приложений (`GenerationGate` CAS) и сохранена защита свежесгенерированного 6-значного PIN-кода.
- **Устойчивость хранилища, погоды и «Фото дня»:** атомарная запись бэкапов и кэша с `fd.sync()`, защита текстовых полей от управляющих/BiDi-символов и разорванных суррогатов, отключение небезопасных HTTP-редиректов и строгий белый список HTTPS-хостов для погоды и ежедневных обоев, защита декодера обоев от `50M×1` изображений.
- **Усиление LAN Web-пульта и root-моста:** переработан встроенный HTTP/1.1 сервер (RFC 9110/9112 `Host`, `Allow`, `417`, `Retry-After`, инкрементальное чтение 8 KiB без upfront OOM, полная очистка CTL в заголовках и wrap-safe linger), устранены гонки выхода/обновления статуса в браузерном пульте (`sessionEpoch`), и синхронизирован регистронезависимый блоклист защищённых томов (`emulated`/`private`/`stub`) и пакетов между приложением и `ambient_remote_bridge.sh`.
- **Исправление Android Canvas `Paint.alpha × Shader`:** устранён тонкий эффект наследования прозрачности кисти при отрисовке градиентов, выявленный на живой ТВ-приставке — сетка приложений и капсулы дока всегда рендерятся с полной глубиной стекла.

---

## Проверка сборки и контрольные суммы

| Артефакт | Значение |
| :--- | :--- |
| **Версия** | `3.1.0` (`versionCode=21`, `minSdk=26`, `targetSdk=33`) |
| **Файлы релиза** | `AmbientHome-3.1.0.apk` (+ `AmbientHome-3.1.0.apk.sha256`) |
| **Размер релизного APK** | `3,240,924` байт (`3.09 MB`) |
| **SHA-256 релизного APK** | `1c9b5a14d791ba0ec1d4f1a6d7af71852d3c82ba7776132d9301e05d1719b352` |
| **R8 `classes.dex`** | `479,320` байт (`468.1 KB`, `STORED`, 4-байтное выравнивание `mod4=0`, SHA-256 `e9a1fb6ed00d92939071fb3b8f32b90aef8fb8142880a263ea9d7a0574c758b9`) |
| **Автотесты (лаунчер)** | `22,890 / 22,890` PASS (`8` Kotlin pure-JVM наборов + `280` Node VM PWA проверок; также `22,610 / 22,610` PASS в турецкой локали `tr_TR`) |
| **Сертификат подписи** | `CN=Ambient Home, O=pavelcanton` (RSA 4096-bit, `apksigner` v2+v3, v4 отключён) |
| **SHA-256 сертификата** | `0011e394417345dcc87a9fdafee389db81cbf799b6aadbe9b9e372f4597ec74c` |

> **Проверка перед установкой:** сверьте `sha256sum -c AmbientHome-3.1.0.apk.sha256` (Linux/macOS) или `(Get-FileHash AmbientHome-3.1.0.apk -Algorithm SHA256).Hash` (Windows) с `1c9b5a14d791ba0ec1d4f1a6d7af71852d3c82ba7776132d9301e05d1719b352`.

---

## English Summary

**Ambient Home 3.1.0 (`versionCode=21`)** brings the **"Obsidian Glass & Warm Cinema Horology"** visual redesign alongside comprehensive 6-module security, concurrency, and test hardening while keeping `0` external dependencies, `~25 MB` RAM, and `0%` idle GPU load.

- **Obsidian Glass Visual Redesign & Zero-Emoji Vector UI:** Unified smoked-glass surfaces with top-lit specular rims across Dock, App Grid, Top Bar capsules, modals, and Settings (`row_bg.xml`); seamless `(0,0)` clock vignette and slab-free feathered radial Ambient vignette (`14.7:1–15.7:1` live contrast); optical focus lift with a `1.9u` unobstructed dark keyline; 20dp monochrome/tinted vector dialog icons; fixed 8-tooth Settings gear; hardware Enter support and `tnum` tabular numerals; fixed Android Canvas `Paint.alpha × Shader` state-leak bug verified on live 1080p hardware.
- **Security, Concurrency & Protocol Hardening:** Pure `AppLifecyclePolicy` closing external blackout intent spoofing, CAS `GenerationGate`, and PIN rotation races; `fd.sync()` + atomic writes across backups/caches; redirect-off HTTPS/443 host checks for weather & daily wallpapers; `50M×1` decode header-bomb protection; RFC 9110/9112 Web Remote server hardening (`Host`, `Allow`, `417`, `Retry-After`, incremental 8 KiB reads, full CTL sanitization, wrap-safe linger), PWA `sessionEpoch` logout-race fix, and case-insensitive `RootBridgeClient` / `ambient_remote_bridge.sh` protected volume & package parity.
- **Verified Official Release Build:** `AmbientHome-3.1.0.apk` (`3,240,924` bytes / `3.09 MB`), SHA-256 `1c9b5a14d791ba0ec1d4f1a6d7af71852d3c82ba7776132d9301e05d1719b352`, R8 `classes.dex` `479,320` bytes (`STORED mod4=0`, SHA-256 `e9a1fb6ed00d92939071fb3b8f32b90aef8fb8142880a263ea9d7a0574c758b9`), `22,890 / 22,890` automated checks PASS, signed with permanent RSA-4096 certificate `CN=Ambient Home, O=pavelcanton` (`apksigner` v2+v3, cert SHA-256 `0011e394417345dcc87a9fdafee389db81cbf799b6aadbe9b9e372f4597ec74c`).
