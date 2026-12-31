[🇷🇺 Русский](README.md) · **🇬🇧 English**

# Ambient Home

[![Release](https://img.shields.io/github/v/release/pavelcanton/ambient-home-tv)](https://github.com/pavelcanton/ambient-home-tv/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/pavelcanton/ambient-home-tv/total?color=brightgreen&label=Downloads)](https://github.com/pavelcanton/ambient-home-tv/releases)
[![CI](https://github.com/pavelcanton/ambient-home-tv/actions/workflows/ci.yml/badge.svg)](https://github.com/pavelcanton/ambient-home-tv/actions/workflows/ci.yml)
[![Android 8+](https://img.shields.io/badge/Android%20TV-8.0%2B%20(API%2026)-3DDC84)](https://github.com/pavelcanton/ambient-home-tv/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

**A calm, ultra-fast, completely free home screen for Android TV and Google TV — zero ads, zero clutter, zero lag.**

Ambient Home replaces the busy, ad-heavy stock TV launcher with a clean Apple TV-style *Obsidian Glass* dock, full-bleed nature photography, burn-in-safe ambient clocks, sunset-aware Night Cinema Mode, and a built-in phone web remote. It weighs just **~3.4 MB**, works **without root** on any **Android 8.0+** TV box, and stays cool and snappy even on modest hardware.

[Why Ambient Home](#why-ambient-home) · [What's New in 3.2.2](#whats-new-in-322) · [Screenshots](#screenshots) · [Features](#what-ambient-home-does) · [Install in 2 Minutes](#install-in-2-minutes) · [Remote Controls](#remote-control-cheat-sheet) · [Phone Web Remote](#control-your-tv-from-your-phone) · [FAQ](#faq) · [For Developers](#for-developers--power-users)

---

## Why Ambient Home

| Living-Room Experience | Stock Android TV / Google TV | Ambient Home |
| :--- | :--- | :--- |
| **Ads & Sponsored Rows** | Full-screen promos and autoplay carousels | **Zero ads, zero trackers, zero clutter** |
| **Memory & Responsiveness** | 150–300+ MB RAM, micro-stutters on budget boxes | **~22–24 MB RAM, 0% idle GPU load** |
| **Phone Remote Control** | Separate app or cloud account required | **Built-in LAN Web Remote PWA + QR code** |
| **Night Viewing & Sleep** | Harsh glare in dark rooms, no fade-out timer | **Sunset/Schedule Night Cinema Mode + gentle Sleep Timer** |
| **OLED / QLED Burn-In Safety** | Static UI chrome | **4 Ambient Clock styles hopping corners + 1-press audio blackout** |
| **Privacy & Offline Use** | Constant cloud telemetry | **100% offline by default** (Weather & Photo of the Day are opt-in) |

---

## What's New in 3.2.2

- **Grab-and-Slide Inline Reorder on TV** — long-press `OK` on any app tile → choose **Move** and slide left/right with D-pad arrows (or jump straight to start) without reopening menus.
- **Sunset/Sunrise Auto-Night Cinema Mode** — automatically tracks seasonal twilight using already-fetched Open-Meteo weather data (`0` extra network calls), plus editable Night Dimming (`30–82%`).
- **1-Press True OLED Audio Blackout** — press `↓` during the Ambient screensaver (or tap **Dark Screen** in Web Remote) to blank the wallpaper while listening to music; press `↓` again to cycle subtle clock brightness.
- **Mobile-First Web Remote Upgrade** — above-the-fold Quick Favorites strip (`#favStrip`) for 1-tap app launches, compact collapsible mobile telemetry putting Volume & Media within thumb reach, normalized `0–100%` volume control, and field-level **Before → After** backup diff previews.
- **Unified *Obsidian Glass* Settings & Lighter 4K RAM** — on-TV wallpaper item picker, Force-Refresh Photo of the Day, extended rotation schedules (`1m–24h`), zero-bitmap vector 4K dock glass (`-11+ MB` peak RAM), and **219 verified security, concurrency & legal fixes** ([see RELEASE_NOTES_v3.2.2.md](docs/RELEASE_NOTES_v3.2.2.md)).

---

## Screenshots

| Home Dock (*Obsidian Glass*) | Full-Screen All Apps Grid (6×3) |
| :---: | :---: |
| ![Ambient Home Dock](docs/screenshots/dock.png) | ![All Apps Grid](docs/screenshots/grid_all16.png) |

| Clean App Context Menu | Ambient Clock Screensaver |
| :---: | :---: |
| ![App Context Menu](docs/screenshots/context_menu.png) | ![Ambient Screensaver](docs/screenshots/ambient_thin.png) |

| Night Cinema Mode + Analog Clock + Weather + Sleep Timer | 24h & 3-Day Weather Forecast |
| :---: | :---: |
| ![Night Cinema Analog Clock](docs/screenshots/analog_night_sleep.png) | ![Weather Forecast](docs/screenshots/weather_forecast.png) |

| Live Now Playing Bar | Settings & Hardware Diagnostics (`v3.2.2`) |
| :---: | :---: |
| ![Now Playing](docs/screenshots/now_playing.png) | ![Ambient Home 3.2.2 Settings](docs/screenshots/settings.png) |

| TV QR Code Pairing Dialog | Built-In Browser Web Remote PWA (Zero App Install) |
| :---: | :---: |
| ![Web Remote QR Code Pairing](docs/screenshots/web_remote_qr.png) | ![LAN Web Remote Ambient Home 3.2.2](docs/screenshots/web_remote.png) |

---

## What Ambient Home Does

- **Clean Dock & App Grid** — keep your favorite apps neatly along the bottom dock and browse everything else in a calm 6×3 grid. Pin favorites (`★`), optionally switch the dock to **pinned-only mode** (`dockPinnedOnly` in Settings and `ambient_home_backup.json`, automatically falling back to all apps when none are pinned), slide tiles inline with the D-pad, and hide unwanted system icons.
- **Beautiful Wallpapers** — 5 bundled Full HD nature landscapes, your own photos (uploaded from your phone or placed in `/sdcard/Pictures/Wallpapers`), on-TV specific wallpaper picker, optional daily Photo of the Day with manual refresh, or soft gradients. Auto-rotation spans `1m` to `24h`.
- **Burn-In-Safe Ambient Clocks & Audio Blackout** — 4 clock styles (*Thin*, *Cinema*, *Minimal*, and *Analog*) that gently move between screen corners every 15 minutes, plus a **1-press true OLED audio blackout** (`↓`) for music and podcasts.
- **Automatic Night Cinema Mode** — dims and warms your screen on a custom schedule (`22:00–07:00`) or automatically **from local sunset to sunrise**, with adjustable night dimming (`30–82%`).
- **Living-Room Sleep Timer** — 15, 30, 45, 60, or 90 minutes. Shows a cancelable 15-second warning, gently fades volume, pauses media, and switches to an ultra-dark night screen.
- **Control from Your Phone Browser (PWA + QR Pairing)** — scan the built-in QR code on your TV, enter the 6-digit PIN, and install it as a standalone PWA: 1-tap Quick Favorites, normalized `0–100%` or step volume and media transport keys **without root**, app launcher, Dock editor, `.webp`/`.jpg`/`.png` wallpaper gallery & upload, JSON backups with **Before → After** diff preview and 1-click rollback, Couch Touchpad, PC keyboard shortcuts, UTF-8 clipboard copy, Night Mode, and Sleep Timer.
- **Thoughtful Extras (all optional, zero bloat):**
  - **Weather** — compact top-bar temperature and 3-day forecast (powered by `Open-Meteo.com`, `CC BY 4.0` non-commercial free tier, no API key or account needed).
  - **Now Playing** — displays the current track or video on Home and Ambient screens.
  - **Bluetooth Audio Badge** — appears only when BT headphones or speakers are connected (0 background scans).
  - **Cold-Boot Auto-Launch** — optionally opens your favorite streaming app on TV startup (with a 3-second cancel countdown).
  - **Wake-on-LAN Tile** — wake your home PC from the couch.
  - **One-File Settings Backup** — export/import your dock layout and preferences to `ambient_home_backup.json` (never stores your PIN) with field-level diff preview and undo.
- **100% Private** — **zero ads, zero analytics, zero telemetry**. Works offline; network calls happen only if you explicitly enable Weather or Daily Wallpapers.

> **UI Language Note:** The on-screen TV UI and embedded Web Remote UI are currently **Russian-first (`ru`)**. Community PRs adding English (`res/values/strings.xml`) and other languages are very welcome — see [CONTRIBUTING.md](CONTRIBUTING.md).

---

## Install in 2 Minutes

### Option 1: Directly on Your TV Box (No PC Needed)

1. Download **`AmbientHome-3.2.2.apk`** from the **[Latest Release](https://github.com/pavelcanton/ambient-home-tv/releases/latest)**.
2. Copy the APK to your TV box (USB drive, [LocalSend](https://localsend.org/), file manager, or browser) and install it.
3. Press **HOME** on your TV remote and select **Ambient Home → Always**.  
   *On Google TV without a launcher chooser popup:* open **Android Settings → Apps → Default apps → Home app** (or use the ADB command below).

> **Want automatic updates?** Import the ready-made config [extras/obtainium/ambient-home.json](extras/obtainium/ambient-home.json) into **Obtainium** (or add `https://github.com/pavelcanton/ambient-home-tv` in **Open Shelf** / **Obtainium**). All official releases share the same permanent signing key so updates install smoothly without losing settings.

### Option 2: From Your Computer over ADB

The included installer script connects to your TV, installs `AmbientHome-3.2.2.apk`, optimizes launch speed (AOT `speed`), optionally enables Now Playing, and sets Ambient Home as your default launcher. Replace `192.168.50.x` with your TV's local IP:

**Windows (PowerShell):**
```powershell
.\scripts\install-tv.ps1 -Device 192.168.50.x:5555 -NowPlaying -SetHome
```

**Linux / macOS:**
```bash
chmod +x ./scripts/install-tv.sh
./scripts/install-tv.sh --device 192.168.50.x:5555 --now-playing --set-home
```

<details>
<summary>Manual ADB commands</summary>

```bash
adb connect 192.168.50.x:5555
adb install -r AmbientHome-3.2.2.apk
adb shell cmd package compile -m speed -f com.will.ambienthome
adb shell cmd package set-home-activity com.will.ambienthome/.MainActivity

# Optional: enable the Now Playing bar (one-time grant)
adb shell cmd notification allow_listener com.will.ambienthome/com.will.ambienthome.data.AmbientNotificationListener
```

</details>

### Switching Back Anytime

Open **Android Settings → Apps → Default apps → Home app** and choose your original launcher (or simply uninstall Ambient Home).

---

## Remote Control Cheat Sheet

| Remote Button | Action |
| :--- | :--- |
| **Left / Right** | Navigate tiles in the Dock or Grid; during Ambient screensaver — previous/next wallpaper (`←`/`→`) |
| **OK (short press)** | Launch the selected app |
| **OK (long press ~1s)** | Open App Menu: **Move** (`←`/`→` inline reorder), **Move to Start**, pin (`★`), hide, or App Info |
| **Up** | Jump to the Top Bar (Weather, Bluetooth, Sleep Timer, Wi-Fi, Quick Controls, Android Settings, Launcher Settings) |
| **Down (in Ambient)** | Enter **True OLED Audio Blackout**; press again to cycle subtle clock brightness presets |
| **MENU** *(or top-right sliders button)* | Opens **App Menu** on a focused app tile; from the Top Bar or Now Playing opens **Quick Controls**: Ambient Now, Next Wallpaper, Night Mode, Sleep Timer, Web Remote, Wi-Fi, Safe USB Eject |
| **Back** | Exit inline reorder, close Grid/Menu, or wake from Ambient screensaver |
| **Digits `1–9` / Color Keys** *(if present)* | Launch slots 1–9; Red = Night Mode, Green = Next Wallpaper, Yellow = Ambient Now, Blue = Settings |

---

## Control Your TV from Your Phone

1. On your TV, open **Quick Controls → Web Remote** (or **Settings → LAN Web Remote**).
2. Scan the on-screen **QR code** (encodes only `http://192.168.50.x:8765`, never the PIN) or open the URL in your phone/PC browser on the same Wi-Fi.
3. Enter the **6-digit PIN** shown on the TV screen — done! Optionally install it to your home screen as a standalone **PWA**.

The Web Remote is **enabled by default** (`0.0.0.0:8765` on your local home LAN only — never expose port `8765` to the public Internet) and protected by a random 6-digit PIN with per-IP brute-force lockout. On **Android 13+ (API 33+)**, Ambient Home requests the runtime `POST_NOTIFICATIONS` permission on startup so the persistent foreground-service notification stays visible and transparent. You can turn it off in one click anytime in Settings.

---

## FAQ

- **Does it require root?**  
  **No.** Everything works out of the box on unrooted Android TV and Google TV devices. (An optional external root bridge exists only for power users who want system-wide D-pad keys, live PNG screenshots, or hardware HDMI sleep via the Web Remote.)
- **Will it run smoothly on a budget TV box?**  
  **Yes.** Requires Android 8.0 (API 26)+. Uses ~22–24 MB of RAM and 0% idle GPU, keeping budget boxes cool and responsive.
- **Are there ads, subscriptions, or tracking?**  
  **No.** Open-source MIT license, zero analytics, zero ads.
- **Will updates erase my settings?**  
  **No.** Updating in place preserves your dock, favorites, hidden apps, and preferences. You can also export/import `ambient_home_backup.json` anytime with a field-level diff preview and 1-click rollback.
- **Why does the Now Playing strip stay empty?**  
  Android requires a one-time Notification Access grant (**Settings → Now Playing** or the ADB `allow_listener` command above). It is completely passive and uses zero idle CPU.

---

## For Developers & Power Users

<details>
<summary><strong>Architecture, Performance & Verification (v3.2.2)</strong></summary>

Built in pure **Kotlin `2.1.10`** + Android SDK (`android.jar` API 34) with **0 external dependencies** (0 AndroidX, 0 Jetpack, 0 Compose, 0 Gradle).

| Metric | Value |
| :--- | :--- |
| **Memory Footprint (verified on HK1 RBOX K8, RK3528, Android 13)** | **~22–24 MB Total PSS** (`1` Activity, `7` Views, `0` WebViews); zero-bitmap vector 4K dock glass (`0 MB` Bitmap, `-11+ MB` peak 4K RAM) |
| **Idle GPU Load** | **0%** — wallpapers, night tints, *Obsidian Glass* panels, and Canvas QR code (`0` Bitmaps) run with zero idle GPU load; `0` per-frame draw allocations |
| **Codebase Structure (Deslop)** | **52 Kotlin files** (`15` in `data/`, `15` in `model/`, `14` in `ui/`, `8` root), every file `< 600` lines (max `598`), strict acyclic DAG (`root -> {ui, data, model}`, `0` `data.*` imports in `ui/`), `0` `EnumMap`, `0` HWUI `.recycle()` |
| **Automated Tests** | **34,907 checks** across 14 suites (`12` pure-JVM Kotlin suites = `32,996` + `PackDexTest` `343` + `web_remote_test.mjs` `1,568/1,568` on Node.js) — runs in seconds without an emulator |
| **APK Build (v3.2.2)** | **3.38 MB** (`3,547,332` bytes) deterministic unsigned CI APK (`SOURCE_DATE_EPOCH=1704067200`, SHA-256 `e3ef4e84aa6f43119e133e8a4b7e0385f6c9775121053e2d98ca534c2d354898`), official signed `AmbientHome-3.2.2.apk` **3.39 MB** (`3,556,428` bytes, SHA-256 `77422a01776cf453f41149a45083eb3a5436899ba4c15899416ba19db80d24a7`), R8 `classes.dex` (`698.7 KB` / `715,436` bytes, `STORED mod4=0`) for zero-copy ART `mmap`, `zipalign -p 4`, official releases signed with `apksigner` v2+v3 (`CN=Ambient Home, O=pavelcanton`, cert SHA-256 `0011e394417345dcc87a9fdafee389db81cbf799b6aadbe9b9e372f4597ec74c`) |

Field notes for optional Rockchip RK3528 / Android 13 tuning: [docs/HK1_RBOX_K8_NOTES.md](docs/HK1_RBOX_K8_NOTES.md).

</details>

<details>
<summary><strong>Unrooted Stock Android TV vs Optional Root Bridge</strong></summary>

Ambient Home never calls `su` and bundles no root daemon. Power users on rooted boxes can optionally pair it with [extras/root-bridge/README.md](extras/root-bridge/README.md):

| Feature | Unrooted Stock Android TV | With Optional Root Bridge (`files/remote.fifo`) |
| :--- | :---: | :---: |
| Dock / Grid, Pinning, Inline Reordering, Hiding, JSON Backup | Yes | Yes |
| Bundled / Custom / Daily Wallpapers & Night Cinema Mode (incl. Sunset/Sunrise) | Yes | Yes |
| 4 Ambient Clock Styles, OLED Audio Blackout, Weather, BT Badge, Auto-Launch, WoL | Yes | Yes |
| Now Playing Bar (`NotificationListener`) | Yes | Yes |
| Sleep Timer (volume fade + media pause + dark Night Ambient) | Yes | Yes + hardware HDMI sleep (`KEYCODE_SLEEP`) |
| Web Remote: Telemetry, Quick Favorites (`#favStrip`), Volume (`volume_set` `level`/`percent`, `volume_step`, `volume_mute`), Media (`Play`/`Next`/`Prev`/`Rewind`/`FF`/`Stop`), App Launch, Open URL, Dock Editor, JSON Backup (`dryRun=1`) + Rollback, Wallpaper Gallery, UTF-8 Clipboard Copy (`copied_only`), Night Mode, Sleep Timer, Audio Blackout, Config, WoL | Yes | Yes |
| Web Remote: System D-pad/Touchpad, UTF-8 Clipboard Auto-Paste (`pasted`), Force-Stop, AFR, Safe USB Eject, Live PNG Screenshot, Confirmed Reboot | Graceful notice (disabled) | Yes (unified 11-verb FIFO allowlist) |

</details>

<details>
<summary><strong>LAN Web Remote REST API (MacroDroid / Home Assistant / curl)</strong></summary>

All `/api/*` endpoints (except `/api/ping`) require `X-Auth-Token: <6-digit PIN>` (constant-time check, per-IP 15s `429` lockout after 5 failures, 64-IP bounded LRU). **Never port-forward port `8765` to the Internet** — see [SECURITY.md](SECURITY.md).

| Method | Endpoint | Auth | Description |
| :--- | :--- | :---: | :--- |
| `GET` | `/` | No | Single-file Web Remote PWA (never embeds the PIN) |
| `GET` | `/manifest.json` | No | Standalone PWA web manifest (`#090d14`) |
| `GET` | `/api/ping` | No | Health check (`{"ok":true,"app":"AmbientHome","version":"3.2.2"}`) |
| `GET` | `/api/status` *(or `/api/status?scope=lite`)* | PIN | Full telemetry (SoC/RAM/Storage/Wi-Fi/TorrServe), volume (`volume.max`), Night Mode (incl. `nightDimPercent`, `useSunSchedule`, `sunrise`/`sunset`), Sleep Timer, Weather, `nowPlaying` (including `appLabel`), apps, USB volumes, `bridgeAvailable`, `bridgeError`, `balEligible`, `notifListenerGranted`; `?scope=lite` returns lightweight status (including `uptimeSec`) without the full app list |
| `POST` | `/api/launch` | PIN | Launch an app: `{"package":"org.example.app"}` |
| `POST` | `/api/open_url` | PIN | Open an `http://`/`https://` URL on TV: `{"url":"https://example.com"}` (optional `"package":"org.example.browser"` targets a specific app) |
| `POST` | `/api/action` | PIN | `volume_set` (`level` in raw `STREAM_MUSIC` steps `0..volume.max` or normalized `percent` `0..100`), `volume_step` (`delta` `-5..5`), `volume_mute`, `media_play_pause`, `media_play`, `media_pause`, `media_next`, `media_prev`, `media_rewind`, `media_ff`, `media_stop`, `night_toggle`, `night_on`, `night_off`, `night_auto`, `sleep_timer` (`minutes` `0..240`), `next_wallpaper`, `prev_wallpaper`, `refresh_daily_wallpaper`, `ambient_now`, `audio_blackout`, `app_info` (`package`), `open_bt_settings`, `open_wifi_settings`, `open_android_settings`, `wol`, `wifi_reconnect`, `undo_backup`, `select_wallpaper` and `delete_wallpaper` (`name` / `filename`) |
| `POST` | `/api/dock` | PIN | Dock & visibility editor via `"op"` key (`pin`, `unpin`, `hide`, `unhide`, `move` with `direction: up/down`, `reset`): e.g. `{"op":"pin","package":"org.smarttube.stable"}` (protects launcher from self-hide) |
| `GET`/`POST` | `/api/backup` | PIN | Export/import `ambient_home_backup.json` (`<= 256 KiB`, PIN-free; preserves existing PIN and stores pre-import rollback snapshot; `POST /api/backup?dryRun=1` returns a read-only before/after diff & warning preview without mutating state) |
| `POST` | `/api/backup/rollback` | PIN | Roll back the last imported settings backup from the saved pre-import snapshot (with undo summary & `savedAtMs` metadata) |
| `POST` | `/api/config` | PIN | Update `weatherCity`, `weatherLat`/`weatherLon`, `wolName`/`wolMac`/`wolBroadcastIp`, `nightStart`/`nightEnd`, `nightDimPercent` (`30..82`), `useSunSchedule`, `clockStyle`, `sleepHdmiOff`, `wallpaperSource`, `wallpaperLocked`, `wallpaperIntervalMin` (`0..1440`), `dimPercent` (`0..70`), `ambientTimeoutMin` (`0..240`), `dockPinnedOnly`, `showClock`, `homeMode` |
| `GET` | `/api/wallpapers` | PIN | List user-uploaded custom wallpapers for gallery selection/management |
| `POST` | `/api/wallpaper` | PIN | Upload WebP/JPEG/PNG wallpaper (`<= 10 MiB`, raw body, `X-Filename: photo.webp`, auto-switches `BUILTIN -> ALL`) |
| `POST` | `/api/wallpaper/select` | PIN | Select an uploaded custom wallpaper by `name` / `filename` |
| `POST` | `/api/wallpaper/delete` | PIN | Delete a user-uploaded custom wallpaper |
| `POST` | `/api/text` | PIN | Copy UTF-8 text to TV clipboard (`{"text":"hello"}`): **works unrooted** (returns `200`, `"result":"copied_only"`), and auto-pastes when the optional root bridge is active (`"result":"pasted"`) |
| `GET` | `/api/screenshot` | PIN | *(Root bridge)* Live PNG screen capture (`<= 8 MiB`, `Cache-Control: no-store`, `ReentrantLock`, 2s cooldown) |
| `POST` | `/api/key` | PIN | *(Root bridge)* Send Android keycode `1..300`: `{"code":23}` |
| `POST` | `/api/forcestop` | PIN | *(Root bridge)* Force-stop a user app: `{"package":"org.example.app"}` |
| `POST` | `/api/action` (bridge) | PIN | *(Root bridge)* `hdmi_sleep`, `hdmi_wake`, `afr` (`{"action":"afr","fps":24}` or fractional `refreshRate`/`refreshRateStr` and `w`/`h`), `usb_eject` (`{"action":"usb_eject","volume":"public:8,1"}`), `reboot` (`{"action":"reboot","confirm":"REBOOT"}`) |

```bash
# Example: set volume to 35% (or toggle Night Cinema Mode) from MacroDroid / Home Assistant / curl
curl -X POST "http://192.168.50.x:8765/api/action" \
  -H "Content-Type: application/json" \
  -H "X-Auth-Token: <6-digit PIN>" \
  -d '{"action":"volume_set","percent":35}'
```

</details>

<details>
<summary><strong>Build from Source (Windows / Linux / macOS — Zero Gradle)</strong></summary>

**Windows (PowerShell 5.1+ / PowerShell 7):**
```powershell
# 1. One-time portable toolchain download (Temurin JDK 17, Kotlin 2.1.10, build-tools r34, platform-34)
#    Verifies pinned SHA-256 and extracts locally into .\tools\android-build\
.\fetch-toolchain.ps1

# 2. Run all 14 test suites (34,907 checks) + R8 build + zipalign + apksigner verify
.\build.ps1
```

**Linux / macOS (POSIX sh / Bash):**
```bash
chmod +x ./build.sh
./build.sh
# Skip tests for quick UI iteration: ./build.sh --skip-tests
```

For release signing with your own keystore, set environment variables (without them, `build/debug.keystore` is used automatically):
- `AMBIENT_KEYSTORE` — path to your `.jks` / `.keystore` outside the repo;
- `AMBIENT_KEYSTORE_PASS` — keystore password;
- `AMBIENT_KEY_ALIAS` — signing key alias;
- `AMBIENT_KEY_PASS` *(optional)* — key password (defaults to `AMBIENT_KEYSTORE_PASS`).

</details>

<details>
<summary><strong>Privacy, Wallpaper Attribution & Documentation</strong></summary>

- **Weather Data (Open-Meteo):** `Weather data by Open-Meteo.com (CC BY 4.0)` (`https://open-meteo.com/`, license `https://creativecommons.org/licenses/by/4.0/`) — the Open-Meteo free tier (`<= 10,000` calls/day) is strictly **non-commercial** and requires `CC BY 4.0` attribution; commercial forks or redistributions require a paid Open-Meteo plan or self-hosting.
- **Bundled Wallpapers (`res/drawable-nodpi/w1..w5.webp`):** exact `1920×1080` WebP (`q=85`), all EXIF metadata stripped:
  - `w4.webp` (Grand Teton Sunrise): C.J. Adams / U.S. National Park Service (Public Domain).
  - `w5.webp` (Denali from Wonder Lake): Mary Lewandowski / U.S. National Park Service (Public Domain).
  - `w1.webp`, `w2.webp`, `w3.webp`: Wikimedia Commons nature photography (CC0 / Public Domain).
  - Optional **Wikimedia Commons** Photo of the Day wallpapers retain creator attribution, exact Creative Commons license URIs (`CC BY 4.0` / `CC BY-SA 4.0`), and crop/dim modification notices on the Home screen and saved custom wallpaper sidecars (see [THIRD_PARTY_NOTICES.txt](THIRD_PARTY_NOTICES.txt)).
- **Project Docs:**
  - [Русская версия README](README.md)
  - [Release Notes v3.2.2](docs/RELEASE_NOTES_v3.2.2.md) · [v3.2.1](docs/RELEASE_NOTES_v3.2.1.md) · [v3.2.0](docs/RELEASE_NOTES_v3.2.0.md) · [v3.1.0](docs/RELEASE_NOTES_v3.1.0.md) · [v3.0.2](docs/RELEASE_NOTES_v3.0.2.md) · [v3.0.1](docs/RELEASE_NOTES_v3.0.1.md) · [v3.0.0](docs/RELEASE_NOTES_v3.0.0.md)
  - [CHANGELOG.md](CHANGELOG.md)
  - [HK1 RBOX K8 Field Notes (RK3528)](docs/HK1_RBOX_K8_NOTES.md)
  - [Optional Root Bridge](extras/root-bridge/README.md) · [Home Assistant YAML](extras/home-assistant/ambient_home_package.yaml) · [Obtainium JSON](extras/obtainium/ambient-home.json) · [MacroDroid Cheat Sheet](extras/macrodroid/README.md)
  - [SECURITY.md](SECURITY.md) · [CONTRIBUTING.md](CONTRIBUTING.md) · [THIRD_PARTY_NOTICES.txt](THIRD_PARTY_NOTICES.txt)

</details>

---

Licensed under the [MIT License](LICENSE).
