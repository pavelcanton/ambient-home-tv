**🇷🇺 Русский** · [🇬🇧 English](README.en.md)

# Ambient Home

[![Release](https://img.shields.io/github/v/release/pavelcanton/ambient-home-tv?label=%D0%A0%D0%B5%D0%BB%D0%B8%D0%B7)](https://github.com/pavelcanton/ambient-home-tv/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/pavelcanton/ambient-home-tv/total?color=brightgreen&label=%D0%A1%D0%BA%D0%B0%D1%87%D0%B8%D0%B2%D0%B0%D0%BD%D0%B8%D1%8F)](https://github.com/pavelcanton/ambient-home-tv/releases)
[![CI](https://github.com/pavelcanton/ambient-home-tv/actions/workflows/ci.yml/badge.svg)](https://github.com/pavelcanton/ambient-home-tv/actions/workflows/ci.yml)
[![Android 8+](https://img.shields.io/badge/Android%20TV-8.0%2B%20(API%2026)-3DDC84)](https://github.com/pavelcanton/ambient-home-tv/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

**Спокойный, молниеносный и полностью бесплатный главный экран для Android TV и Google TV — без рекламы, тормозов и навязанных рекомендаций.**

Ambient Home превращает стандартный перегруженный экран приставки в аккуратный интерфейс *Obsidian Glass* в духе Apple TV: нижний док с любимыми приложениями, живые пейзажные обои, OLED-безопасные часы-заставка и полноценный пульт прямо в браузере телефона. Весит всего **~3,3 МБ**, работает **без root** на любом ТВ-боксе с **Android 8 и выше** и оставляет приставку холодной и отзывчивой даже на скромном железе.

[Почему Ambient Home](#почему-ambient-home) · [Скриншоты](#как-это-выглядит) · [Возможности](#что-умеет-ambient-home) · [Установка за 2 минуты](#как-установить-за-2-минуты) · [Управление пультом](#управление-пультом) · [Пульт с телефона](#пульт-с-телефона-без-установки-приложений) · [FAQ](#частые-вопросы-faq) · [Для разработчиков](#для-разработчиков-и-энтузиастов)

---

## Почему Ambient Home

| Что важно дома | Стандартный Android TV / Google TV | Ambient Home |
| :--- | :--- | :--- |
| **Реклама и баннеры фильмов** | Постоянные карусели и автоплей | **Ноль рекламы и ноль трекеров** |
| **Память и плавность** | 150–300+ МБ RAM, микрофризы на бюджетных ТВ-боксах | **~25 МБ RAM, 0% нагрузки на GPU в простое** |
| **Управление с телефона** | Отдельное приложение / облачный аккаунт | **Встроенный Web-пульт PWA + QR-код в локальной сети** |
| **Вечерний просмотр и сон** | Слепит в темноте, нет таймера затухания | **Авто-ночной кино-режим + мягкий таймер сна** |
| **Защита матрицы (OLED/QLED)** | Статичный интерфейс | **4 стиля Ambient-часов со смещением по углам каждые 15 мин** |
| **Приватность и интернет** | Постоянные запросы в облако | **100% офлайн по умолчанию** (погода и «Фото дня» — только по желанию) |

---

## Как это выглядит

| Главный экран с доком (*Obsidian Glass*) | Сетка всех приложений (6×3) |
| :---: | :---: |
| ![Главный экран Ambient Home](docs/screenshots/dock.png) | ![Сетка всех приложений](docs/screenshots/grid_all16.png) |

| Удобное контекстное меню приложения | Заставка с часами поверх обоев |
| :---: | :---: |
| ![Контекстное меню приложения](docs/screenshots/context_menu.png) | ![Заставка с часами](docs/screenshots/ambient_thin.png) |

| Ночной кино-режим + аналоговые часы + погода + таймер сна | Прогноз погоды на 24 ч и 3 дня |
| :---: | :---: |
| ![Ночной режим и аналоговые часы](docs/screenshots/analog_night_sleep.png) | ![Прогноз погоды](docs/screenshots/weather_forecast.png) |

| Полоска «Сейчас играет» | Настройки и диагностика приставки (`v3.2.1`) |
| :---: | :---: |
| ![Сейчас играет](docs/screenshots/now_playing.png) | ![Настройки Ambient Home 3.2.1](docs/screenshots/settings.png) |

| Подключение телефона по QR-коду с экрана ТВ | Встроенный Web-пульт PWA в браузере (без установки) |
| :---: | :---: |
| ![QR-подключение Web-пульта на ТВ](docs/screenshots/web_remote_qr.png) | ![Встроенный Web-пульт Ambient Home 3.2.1](docs/screenshots/web_remote.png) |

---

## Что умеет Ambient Home

- **Чистый док и сетка приложений** — самые нужные приложения всегда внизу под рукой, а остальные аккуратно спрятаны в сетке 6×3. Можно закреплять избранное (`★`), включить режим дока **«только закреплённые»** (`dockPinnedOnly` в Настройках и `ambient_home_backup.json`, с автопоказом всех при отсутствии `★`), менять порядок плиток и скрывать лишние системные иконки.
- **Красивые обои на любой вкус** — 5 встроенных пейзажей в Full HD, ваши собственные фото (загрузка с телефона или папка `/sdcard/Pictures/Wallpapers`), автоматическое «Фото дня» из интернета или спокойные градиенты.
- **Заставка с часами и защитой экрана** — 4 стиля часов (*Тонкие*, *Кино*, *Минимал* и *Аналоговые*). Часы мягко переезжают по углам экрана каждые 15 минут, защищая матрицу телевизора от выгорания.
- **Автоматический ночной кино-режим** — вечером (по умолчанию с `22:00` до `07:00`, расписание настраивается) экран сам становится темнее и теплее, чтобы телевизор не слепил в тёмной комнате.
- **Таймер сна для гостиной** — на 15, 30, 45, 60 или 90 минут. За 15 секунд до срабатывания появится отменяемое предупреждение, затем плавно снизится громкость, видео встанет на паузу, а экран уйдёт в почти чёрный ночной режим.
- **Пульт прямо с телефона (PWA + QR-код)** — отсканируйте встроенный QR-код с экрана ТВ, введите 6-значный PIN и управляйте телевизором из любого браузера (можно закрепить на рабочий стол как PWA-приложение): регулировка громкости, медиаклавиши, запуск приложений, редактор дока, загрузка `.webp`/`.jpg`/`.png` обоев, экспорт/импорт настроек с 1-клик откатом, тачпад, горячие клавиши ПК, копирование текста, ночной режим и таймер сна работают **без root**.
- **Полезные мелочи без лишней нагрузки:**
  - **Погода** — компактная температура сверху и подробный прогноз (данные `Open-Meteo.com`, `CC BY 4.0`, бесплатный некоммерческий тариф без API-ключей, включается по желанию).
  - **«Сейчас играет»** — показывает текущий трек или видео на главном экране и в заставке.
  - **Значок Bluetooth-наушников** — появляется только когда реально подключены наушники или колонка (0 фоновых сканирований).
  - **Автозапуск при включении ТВ** — при желании сразу откроет любимый кинотеатр после холодного старта приставки (с отменой за 3 секунды).
  - **Пробуждение домашнего ПК (Wake-on-LAN)** — отдельная плитка для включения компьютера по домашней сети.
  - **Сохранение и перенос настроек** — все настройки и порядок иконок сохраняются в один файл `ambient_home_backup.json` (без PIN-кода).
- **Полная приватность** — **ноль рекламы, ноль трекеров и ноль аналитики**. Работает без интернета; в сеть выходит только если вы сами включили погоду или «Фото дня».

> **Язык интерфейса:** сейчас интерфейс лаунчера и Web-пульта выполнен на **русском языке**. Желающие помочь с переводом на английский и другие языки — добро пожаловать в [CONTRIBUTING.md](CONTRIBUTING.md).

---

## Как установить за 2 минуты

### Способ 1: Прямо на приставке (без компьютера — проще всего)

1. Скачайте файл **`AmbientHome-3.2.1.apk`** из раздела **[Последний релиз (Releases)](https://github.com/pavelcanton/ambient-home-tv/releases/latest)**.
2. Передайте APK на приставку удобным способом (через флешку, [LocalSend](https://localsend.org/), файловый менеджер X-plore или браузер) и установите.
3. Нажмите кнопку **Домой (HOME)** на пульте и выберите **Ambient Home → Всегда**.  
   *На Google TV без всплывающего выбора:* откройте **Настройки Android → Приложения → Приложения по умолчанию → Главный экран** (или задайте через ADB ниже).

> **Хотите автоматические обновления?** Импортируйте готовый конфиг [extras/obtainium/ambient-home.json](extras/obtainium/ambient-home.json) в **Obtainium** (или добавьте `https://github.com/pavelcanton/ambient-home-tv` в **Open Shelf** / **Obtainium**). Все релизы подписаны одним и тем же постоянным сертификатом — обновления устанавливаются поверх без потери настроек.

### Способ 2: С компьютера по сети (если включена отладка по ADB)

Скрипт сам подключится к приставке, установит `AmbientHome.apk`, ускорит первый запуск (AOT `speed`), включит полоску «Сейчас играет» и сделает Ambient Home главным экраном. Подставьте IP-адрес вашей приставки вместо `192.168.1.x`:

**Windows (PowerShell):**
```powershell
.\scripts\install-tv.ps1 -Device 192.168.1.x:5555 -NowPlaying -SetHome
```

**Linux / macOS:**
```bash
chmod +x ./scripts/install-tv.sh
./scripts/install-tv.sh --device 192.168.1.x:5555 --now-playing --set-home
```

<details>
<summary>Ручные команды ADB (если устанавливаете без скрипта)</summary>

```bash
adb connect 192.168.1.x:5555
adb install -r AmbientHome-3.2.1.apk
adb shell cmd package compile -m speed -f com.will.ambienthome
adb shell cmd package set-home-activity com.will.ambienthome/.MainActivity

# Опционально: включить полоску «Сейчас играет» (делается один раз)
adb shell cmd notification allow_listener com.will.ambienthome/com.will.ambienthome.data.AmbientNotificationListener
```

</details>

### Как вернуться на стандартный экран (если передумали)

Откройте **Настройки Android → Приложения → Приложения по умолчанию → Главный экран** и выберите родной лаунчер (или просто удалите Ambient Home).

---

## Управление пультом

| Кнопка пульта | Что делает |
| :--- | :--- |
| **Влево / Вправо** | Перемещение по иконкам в доке или сетке |
| **OK (короткое нажатие)** | Открыть выбранное приложение |
| **OK (удержать 1 секунду)** | Меню приложения: сдвинуть, закрепить в избранном (`★`), скрыть или открыть свойства |
| **Вверх** | Переход к верхней панели (**Погода**, **Bluetooth**, **Таймер сна**, **Wi-Fi**, **Быстрые действия**, **Настройки Android**, **Настройки лаунчера**) |
| **MENU** *(или кнопка «Быстрые действия» сверху)* | На плитке приложения открывает **Меню приложения**; с верхней панели или «Сейчас играет» открывает **Быстрые действия**: Заставка сейчас, Сменить обои, Ночной режим, Таймер сна, Web-пульт, Wi-Fi, Безопасное извлечение USB |
| **Назад** | Закрыть сетку / меню или проснуться из заставки |

---

## Пульт с телефона (без установки приложений)

1. На телевизоре откройте **Быстрые действия → Web-пульт** (или **Настройки → LAN Web-пульт**).
2. Отсканируйте **QR-код** на экране ТВ (он кодирует только адрес `http://192.168.1.x:8765`, без PIN) или откройте этот адрес в браузере телефона/ПК в той же домашней Wi-Fi сети.
3. Введите **6-значный PIN** с экрана телевизора — готово! При желании добавьте пульт на рабочий стол как **PWA-приложение**.

Web-пульт включён **по умолчанию** (`0.0.0.0:8765` только в вашей локальной домашней сети — не пробрасывайте порт `8765` в интернет) и защищён случайным 6-значным PIN-кодом с индивидуальной per-IP защитой от подбора. На **Android 13+ (API 33+)** при старте лаунчер запрашивает разрешение `POST_NOTIFICATIONS`, чтобы постоянное уведомление foreground-сервиса Web-пульта было явно видно в системе. Если он вам не нужен, его можно в один клик выключить в Настройках.

---

## Частые вопросы (FAQ)

- **Нужен ли root?**  
  **Нет.** Ambient Home полностью работает на обычных нерутированных Android TV и Google TV приставках. (Опциональный root-мост нужен только продвинутым пользователям, которые хотят нажимать системные кнопки D-pad с Web-пульта, делать живые скриншоты или усыплять HDMI.)
- **Подойдёт ли для недорогой или старой приставки?**  
  **Да.** Нужен Android 8.0 (API 26) и выше. Лаунчер занимает около `25 МБ` оперативной памяти и не нагружает видеочип в простое — приставка работает холоднее и отзывчивее.
- **Есть ли реклама, подписки или скрытая телеметрия?**  
  **Нет.** Код полностью открыт под лицензией MIT; реклама и сбор данных полностью отсутствуют.
- **Сохранятся ли мои настройки при обновлении?**  
  **Да.** Обновляйтесь поверх старой версии — порядок дока, избранное, обои и все параметры сохранятся. На всякий случай в Настройках есть кнопка **«Бэкап настроек»** в файл `ambient_home_backup.json`.
- **Почему на кнопках «Сейчас играет» ничего не отображается?**  
  Android требует один раз выдать приложению доступ к уведомлениям (раздел «Настройки → Полоска Сейчас играет» или команда ADB выше). Это безопасно и не расходует ресурсы в простое.

---

## Для разработчиков и энтузиастов

Вся техническая информация, сборка без Gradle, REST API и детали архитектуры собраны ниже — чтобы не перегружать основное описание.

<details>
<summary><strong>Архитектура, производительность и тестирование (v3.2.1)</strong></summary>

Ambient Home написан с нуля без внешних библиотек — чистый **Kotlin `2.1.10`** + Android SDK (`android.jar` API 34), **0 AndroidX, 0 Jetpack, 0 Compose, 0 Gradle**.

| Показатель | Значение |
| :--- | :--- |
| **Память (проверено 24/7 на HK1 RBOX K8, RK3528)** | **~25–27 МБ Total PSS** (`1` Activity, `7` Views, `0` WebViews) |
| **Нагрузка на GPU в простое** | **0%** — обои, затемнение, ночной янтарный тинт, панели *Obsidian Glass* и QR-код (`Canvas`, `0` Bitmap) работают без холостой нагрузки; `0` аллокаций в `onDraw()` |
| **Модульность (Deslop)** | **52 Kotlin-файла** (`15` в `data/`, `15` в `model/`, `14` в `ui/`, `8` в корне), каждый `< 600` строк (макс. `595`), строгий ациклический DAG (`root -> {ui, data, model}`, `0` импортов `data.*` в `ui/`), `0` `EnumMap`, `0` HWUI `.recycle()` |
| **Автотесты** | **32 086 проверок** в 14 наборах (`12` Kotlin pure-JVM = `30 441` + `PackDexTest` `299` + `web_remote_test.mjs` `1 346/1 346` на Node.js) — выполняются за секунды без эмулятора |
| **APK (v3.2.1)** | **3.32 МБ** (`3 485 288` байт) детерминированный unsigned CI APK (`SOURCE_DATE_EPOCH=1704067200`, SHA-256 `4eb1cdb298b37a2b68a755fdb7227fa982d6d364ac314e69413ba59788f87d67`), R8 `classes.dex` (`649.8 KB` / `665 404` байт, `STORED mod4=0`) для zero-copy ART `mmap`, `zipalign -p 4`, релизная подпись `apksigner` v2+v3 (`CN=Ambient Home, O=pavelcanton`, SHA-256 сертификата `0011e394417345dcc87a9fdafee389db81cbf799b6aadbe9b9e372f4597ec74c`) |

Полевые заметки по тонкой настройке Rockchip RK3528 / Android 13: [docs/HK1_RBOX_K8_NOTES.md](docs/HK1_RBOX_K8_NOTES.md).

</details>

<details>
<summary><strong>Работа без root vs опциональный Root-мост</strong></summary>

Приложение никогда не вызывает `su` и не содержит встроенного root-демона. При желании на рутированной приставке можно подключить внешний скрипт-мост ([extras/root-bridge/README.md](extras/root-bridge/README.md)):

| Функция | Обычный Android TV (без root) | С опциональным Root-мостом (`files/remote.fifo`) |
| :--- | :---: | :---: |
| Док / сетка, избранное, порядок, скрытие, бэкап JSON | Да | Да |
| Встроенные / свои / ежедневные обои, ночной кино-режим | Да | Да |
| 4 стиля Ambient-часов, погода, BT-индикатор, автозапуск, WoL | Да | Да |
| Полоска «Сейчас играет» (`NotificationListener`) | Да | Да |
| Таймер сна (затухание звука + пауза + чёрный Ambient) | Да | Да + аппаратный сон HDMI (`KEYCODE_SLEEP`) |
| Web-пульт: телеметрия, громкость (`volume_set`/`volume_step`/`volume_mute`), медиа (`Play`/`Next`/`Prev`/`Rewind`/`FF`/`Stop`), запуск, открытие URL, редактор дока, JSON-бэкап + откат, галерея обоев, копирование UTF-8 текста (`copied_only`), ночной режим, таймер сна, аудио-затемнение, настройки, WoL | Да | Да |
| Web-пульт: D-pad/тачпад, авто-вставка UTF-8 текста (`pasted`), Force-Stop, AFR, USB Eject, живой PNG-скриншот, подтверждённый Reboot | Отключено (понятное уведомление) | Да (строгий 11-командный белый список FIFO) |

</details>

<details>
<summary><strong>REST API Web-пульта (MacroDroid / Home Assistant / curl)</strong></summary>

Все эндпоинты `/api/*` (кроме `/api/ping`) требуют заголовок `X-Auth-Token: <6-значный PIN>` (сравнение за постоянное время, per-IP блокировка `429` на 15 с после 5 неверных попыток, LRU на 64 IP). **Никогда не пробрасывайте порт `8765` в Интернет** — подробнее в [SECURITY.md](SECURITY.md).

| Метод | Эндпоинт | Авторизация | Описание |
| :--- | :--- | :---: | :--- |
| `GET` | `/` | Нет | Однофайловый Web-пульт PWA (никогда не содержит PIN) |
| `GET` | `/manifest.json` | Нет | Веб-манифест PWA (`standalone`, `#090d14`) |
| `GET` | `/api/ping` | Нет | Проверка доступности (`{"ok":true,"app":"AmbientHome","version":"3.2.1"}`) |
| `GET` | `/api/status` *(или `/api/status?scope=lite`)* | PIN | Полная телеметрия (SoC/RAM/диск/Wi-Fi/TorrServe), громкость (`volume.max`), ночной режим, таймер сна, погода, `nowPlaying` (включая `appLabel`), приложения, USB-тома, `bridgeAvailable`, `bridgeError`, `balEligible`, `notifListenerGranted`; `?scope=lite` возвращает лёгкий статус (включая `uptimeSec`) без полного списка приложений |
| `POST` | `/api/launch` | PIN | Запуск приложения: `{"package":"org.example.app"}` |
| `POST` | `/api/open_url` | PIN | Открыть `http://`/`https://` ссылку в браузере/приложении на ТВ: `{"url":"https://example.com"}` (опционально `"package":"org.example.browser"` для выбора конкретного приложения) |
| `POST` | `/api/action` | PIN | `volume_set` (`level` в сырых шагах `STREAM_MUSIC` `0..volume.max`), `volume_step` (`delta` `-5..5`), `volume_mute`, `media_play_pause`, `media_play`, `media_pause`, `media_next`, `media_prev`, `media_rewind`, `media_ff`, `media_stop`, `night_toggle`/`on`/`off`/`auto`, `sleep_timer`, `next_wallpaper`, `prev_wallpaper`, `ambient_now`, `audio_blackout`, `app_info` (`package`), `open_bt_settings`, `open_wifi_settings`, `open_android_settings`, `wol`, `wifi_reconnect`, `undo_backup`, `select_wallpaper`, `delete_wallpaper` |
| `POST` | `/api/dock` | PIN | Редактор дока и видимости через ключ `"op"` (`pin`, `unpin`, `hide`, `unhide`, `move` с `direction: up/down`, `reset`): например `{"op":"pin","package":"org.smarttube.stable"}` (защита от скрытия лаунчера) |
| `GET`/`POST` | `/api/backup` | PIN | Экспорт/импорт `ambient_home_backup.json` (`<= 256 КиБ`, без PIN; сохраняет текущий PIN и снимок для отката) |
| `POST` | `/api/backup/rollback` | PIN | Откат последнего импорта настроек из сохранённого пред-импортного снимка |
| `POST` | `/api/config` | PIN | Обновить `weatherCity`, `weatherLat`/`weatherLon`, `wolName`/`wolMac`/`wolBroadcastIp`, `nightStart`/`nightEnd`, `clockStyle`, `sleepHdmiOff`, `wallpaperSource`, `wallpaperLocked`, `homeMode` |
| `GET` | `/api/wallpapers` | PIN | Список загруженных пользовательских обоев для выбора/удаления в галерее Web-пульта |
| `POST` | `/api/wallpaper` | PIN | Загрузка обоев WebP/JPEG/PNG (`<= 10 МиБ`, сырые байты, `X-Filename: photo.webp`, авто-переключение `BUILTIN -> ALL`) |
| `POST` | `/api/wallpaper/select` | PIN | Выбор активных пользовательских обоев по полю `name` / `filename` |
| `POST` | `/api/wallpaper/delete` | PIN | Удаление загруженных пользовательских обоев |
| `POST` | `/api/text` | PIN | Запись UTF-8 текста в буфер обмена ТВ (`{"text":"привет"}`): **работает без root** (возвращает `200`, `"result":"copied_only"`), а с root-мостом дополнительно вставляет текст (`"result":"pasted"`) |
| `GET` | `/api/screenshot` | PIN | *(Root-мост)* Живой PNG-скриншот экрана (`<= 8 МиБ`, `Cache-Control: no-store`, `ReentrantLock`, cooldown 2с) |
| `POST` | `/api/key` | PIN | *(Root-мост)* Отправка Android keycode `1..300`: `{"code":23}` |
| `POST` | `/api/forcestop` | PIN | *(Root-мост)* Остановка пользовательского приложения: `{"package":"org.example.app"}` |
| `POST` | `/api/action` (мост) | PIN | *(Root-мост)* `hdmi_sleep`, `hdmi_wake`, `afr` (`{"action":"afr","fps":24}` или дробные `refreshRate`/`refreshRateStr` и `w`/`h`), `usb_eject` (`{"action":"usb_eject","volume":"public:8,1"}`), `reboot` (`{"action":"reboot","confirm":"REBOOT"}`) |

```bash
# Пример: переключить ночной кино-режим из MacroDroid / Home Assistant / curl
curl -X POST "http://192.168.1.x:8765/api/action" \
  -H "Content-Type: application/json" \
  -H "X-Auth-Token: <6-значный PIN>" \
  -d '{"action":"night_toggle"}'
```

</details>

<details>
<summary><strong>Сборка из исходников (Windows / Linux / macOS — без Gradle и Android Studio)</strong></summary>

**Windows (PowerShell 5.1+ / PowerShell 7):**
```powershell
# 1. Однократная загрузка портативного тулчейна (Temurin JDK 17, Kotlin 2.1.10, build-tools r34, platform-34)
#    Проверяет SHA-256 и распаковывает локально в .\tools\android-build\
.\fetch-toolchain.ps1

# 2. Запуск всех 14 тестовых наборов (32 086 проверок) + R8 + zipalign + проверка apksigner
.\build.ps1
```

**Linux / macOS (POSIX sh / Bash):**
```bash
chmod +x ./build.sh
./build.sh
# Быстрая сборка без тестов: ./build.sh --skip-tests
```

Для релизной подписи собственным ключом передайте переменные окружения (без указания переменных используется локальный `build/debug.keystore`):
- `AMBIENT_KEYSTORE` — путь к `.jks` / `.keystore` вне репозитория;
- `AMBIENT_KEYSTORE_PASS` — пароль хранилища;
- `AMBIENT_KEY_ALIAS` — псевдоним ключа;
- `AMBIENT_KEY_PASS` *(опционально)* — пароль ключа (по умолчанию равен `AMBIENT_KEYSTORE_PASS`).

</details>

<details>
<summary><strong>Приватность, атрибуция обоев и документация</strong></summary>

- **Данные о погоде (Open-Meteo):** `Weather data by Open-Meteo.com (CC BY 4.0)` — бесплатный тариф Open-Meteo (`<= 10 000` запросов/день) предназначен строго для **некоммерческого** использования с обязательной атрибуцией `CC BY 4.0`; коммерческие форки и дистрибутивы требуют платного тарифа Open-Meteo или собственного сервера (self-hosting).
- **Встроенные обои (`res/drawable-nodpi/w1..w5.webp`):** точный размер `1920×1080` WebP (`q=85`), EXIF-метаданные полностью очищены:
  - `w4.webp` (Grand Teton Sunrise): C.J. Adams / U.S. National Park Service (Public Domain).
  - `w5.webp` (Denali from Wonder Lake): Mary Lewandowski / U.S. National Park Service (Public Domain).
  - `w1.webp`, `w2.webp`, `w3.webp`: фотографии природы из Wikimedia Commons (CC0 / Public Domain).
- **Документы проекта:**
  - [English README](README.en.md)
  - [Примечания к релизу v3.2.1](docs/RELEASE_NOTES_v3.2.1.md) · [v3.2.0](docs/RELEASE_NOTES_v3.2.0.md) · [v3.1.0](docs/RELEASE_NOTES_v3.1.0.md) · [v3.0.2](docs/RELEASE_NOTES_v3.0.2.md) · [v3.0.1](docs/RELEASE_NOTES_v3.0.1.md) · [v3.0.0](docs/RELEASE_NOTES_v3.0.0.md)
  - [История изменений (CHANGELOG.md)](CHANGELOG.md)
  - [Полевые заметки HK1 RBOX K8 (RK3528)](docs/HK1_RBOX_K8_NOTES.md)
  - [Опциональный Root-мост](extras/root-bridge/README.md) · [Home Assistant YAML](extras/home-assistant/ambient_home_package.yaml) · [Obtainium JSON](extras/obtainium/ambient-home.json) · [MacroDroid рецепты](extras/macrodroid/README.md)
  - [Политика безопасности (SECURITY.md)](SECURITY.md) · [Участие в разработке (CONTRIBUTING.md)](CONTRIBUTING.md)

</details>

---

Лицензия: [MIT License](LICENSE).
