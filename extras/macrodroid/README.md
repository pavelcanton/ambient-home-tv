# Ambient Home — MacroDroid HTTP Action Cheat Sheet

Control Ambient Home from your Android phone or tablet using MacroDroid's **HTTP Request** action on your home LAN (`http://<TV_IP>:8765`).

> Never expose port `8765` to the public Internet. Find your 6-digit PIN on TV in **Quick Actions -> Web Remote** (or **Settings -> LAN Web Remote**).

## Common Setup in MacroDroid
1. Add Action -> **Web Interactions** -> **HTTP Request**.
2. Method: `POST` (or `GET` for `/api/ping` and `/api/status`).
3. Headers:
   - `Content-Type`: `application/json`
   - `X-Auth-Token`: `<YOUR_6_DIGIT_PIN>`
4. Content Body: paste one of the JSON payloads below.

## Ready-to-Use Recipes

| Automation Goal | Method & URL | JSON Body |
| :--- | :--- | :--- |
| Check TV online (no PIN) | `GET http://<TV_IP>:8765/api/ping` | *(empty)* |
| Toggle Night Cinema Mode | `POST http://<TV_IP>:8765/api/action` | `{"action":"night_toggle"}` |
| Start 30-min Sleep Timer | `POST http://<TV_IP>:8765/api/action` | `{"action":"sleep_timer","minutes":30}` |
| Start Ambient Screensaver | `POST http://<TV_IP>:8765/api/action` | `{"action":"ambient_now"}` |
| True OLED Audio Blackout | `POST http://<TV_IP>:8765/api/action` | `{"action":"audio_blackout"}` |
| Play / Pause Media | `POST http://<TV_IP>:8765/api/action` | `{"action":"media_play_pause"}` |
| Volume Set / Percent / Step / Mute | `POST http://<TV_IP>:8765/api/action` | `{"action":"volume_set","level":7}`, `{"action":"volume_set","percent":35}`, `{"action":"volume_step","delta":1}`, or `{"action":"volume_mute"}` |
| Switch Wallpaper / Refresh Daily | `POST http://<TV_IP>:8765/api/action` | `{"action":"next_wallpaper"}` or `{"action":"refresh_daily_wallpaper"}` |
| Launch App by Package | `POST http://<TV_IP>:8765/api/launch` | `{"package":"org.smarttube.stable"}` |
| Open URL on TV | `POST http://<TV_IP>:8765/api/open_url` | `{"url":"https://example.com"}` |
| Wake Home PC (WoL) | `POST http://<TV_IP>:8765/api/action` | `{"action":"wol"}` |
| Send UTF-8 Text (unrooted copies to clipboard; root bridge also pastes) | `POST http://<TV_IP>:8765/api/text` | `{"text":"Hello TV"}` |

> **Volume `level` vs `percent` (`STREAM_MUSIC`):** `volume_set` with `"level"` uses raw Android `STREAM_MUSIC` step indices (`0..volume.max`, typically `0..15` on Android TV — **not** `0..100` percent; passing a `"level"` above `volume.max` gets clamped to maximum volume). For normalized percentages across devices, pass `"percent": 0..100` (e.g. `{"action":"volume_set","percent":35}`), or query `GET /api/status` to read `volume.max`.
>
> **SmartTube package IDs:** Use `org.smarttube.stable` (or `org.smarttube.beta` for the beta channel).

### Optional Root-Bridge Only Actions
- **HDMI Sleep:** `POST /api/action` -> `{"action":"hdmi_sleep"}`
- **HDMI Wake:** `POST /api/action` -> `{"action":"hdmi_wake"}`
- **Press Back Key:** `POST /api/key` -> `{"code":4}`
- **Copy + Auto-Paste Text:** `POST /api/text` -> `{"text":"Hello TV"}` *(returns `"result":"pasted"` when root bridge is active; `"result":"copied_only"` without root)*
