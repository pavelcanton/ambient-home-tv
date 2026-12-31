# Security Policy

## Supported Versions

| Version | Supported |
| --- | --- |
| 3.2.x | Yes |
| < 3.2.0 | No |

## Threat Model & Local Network Disclosure

Ambient Home is designed for **private home LANs** with zero telemetry, zero ads, and zero cloud accounts. Please understand the security boundaries of its optional features:

### 1. LAN Web Remote (`LanWebRemoteService`, port `8765`)
- **Transport:** Serves an embedded HTML5 PWA and JSON REST API over **unencrypted HTTP** on the local network (`0.0.0.0:8765`) by default when enabled. It is intended exclusively for trusted home LANs — **never expose port `8765` to the public Internet** (no router port forwarding, no DMZ).
- **Default-On Startup & Android 13+ Foreground Notification:** LAN Web Remote is enabled by default on fresh installs and runs as a foreground service (`LanWebRemoteService`) on `0.0.0.0:8765`. On **Android 13+ (API 33+)**, Ambient Home requests the runtime `POST_NOTIFICATIONS` permission on startup (once per session, never over an active Sleep Timer blackout) so the persistent foreground-service notification remains transparent and visible.
- **Authentication:** Every `/api/*` endpoint (except the unauthenticated liveness check `GET /api/ping`) requires a 6-digit `SecureRandom`-generated PIN sent in the `X-Auth-Token` header and verified with constant-time byte comparison (`WebRemoteProtocol.constantTimeEquals`).
- **Rate Limiting:** Per-IP (IPv4 exact, IPv6 `/64`) and global failure lockouts (`429 rate_limited`) block brute-force attempts across bounded client tables.
- **No PIN Leakage:** The HTML shell (`GET /`) and `GET /api/ping` never embed or reveal the PIN, and the PIN is never written to `logcat`.
- **Upload & Input Validation:** Standard JSON bodies are capped at 64 KiB, `/api/backup` JSON imports are capped at 256 KiB (with read-only `?dryRun=1` diff preview and PIN omission on export), and wallpaper uploads are capped at 10 MiB, rejecting path traversal (`..`, `/`, `\`, NUL), enforcing strict `[a-zA-Z0-9_-]{1,64}.(jpg|jpeg|png|webp)` names, and validating raw image magic bytes before atomic placement.
- **Opt-Out:** You can disable the LAN Web Remote completely in **Settings -> LAN Web Remote** (stops `LanWebRemoteService` immediately with 0% background CPU and closes port `8765`) or rotate the 6-digit PIN at any time.

### 2. Optional Root Bridge (`files/remote.fifo`) & Pure-Shell Trust Boundary
- Ambient Home works **unrooted** on stock Android TV devices. It never requests `su` or bundles a root daemon.
- If an advanced user configures the external POSIX shell bridge (`extras/root-bridge/ambient_remote_bridge.sh`), both sides enforce defense in depth:
  - **App side (`RootBridgeClient`) & Unified 11-Verb SSOT Contract:** Canonical parent directory check + `Os.lstat()` `S_ISFIFO` check + `O_WRONLY | O_NONBLOCK | O_NOFOLLOW` writes + unified 11-verb allowlist shared identically with `ambient_remote_bridge.sh` (9 interactive verbs: `KEY 1..300`, `PASTE`, `SLEEP`, `WAKE`, `FORCESTOP <package>`, `AFR`, `EJECT`, `SCREENSHOT`, `REBOOT`; plus 2 exact zero-arg maintenance verbs: `TRIM_CACHES`, `HEALTH`) + hard-coded `FORCESTOP` protected system package denylist.
  - **Daemon side (`ambient_remote_bridge.sh`):** Zero `eval`, zero `wpa_cli`, zero `chmod` on app-owned or `/data/local/tmp` paths. All FIFOs, screenshots (`remote_shot.png`), and health snapshots (`bridge_health.json`) are staged with mode `0600` inside root-only `0700` `/data/adb/.bridge_stage`, labeled with `chown -h` + `chcon -h`, checked for non-symlink `$APP_DIR` / `$APP_DIR/files`, and atomically moved into place. After `exec 3<>"$FIFO"`, the daemon verifies `/proc/$$/fd/3` is a FIFO pointing to `$FIFO`.
  - **Honest Pure-Shell Trust Boundary:** Because POSIX `sh` cannot hold directory FDs (`openat`/`renameat2` requires native C/NDK), an already-compromised process running as Ambient Home's own UID could still write allowlisted bridge verbs or race directory renames before `mv`. Ambient Home intentionally keeps **zero NDK binaries**; protect device ADB access (firewall ports `5555`/`8765` to LAN) and keep `adb root` disabled (`uid=2000`) during normal operation.

### 3. Optional Network & Local Loopback Connections
Ambient Home sends **zero analytics or telemetry**. Outbound HTTPS requests occur **only** when explicitly enabled by the user:
- **Weather widget** (disabled by default): queries `api.open-meteo.com` and `geocoding-api.open-meteo.com` at most once every 45 minutes while `HOME` is active.
- **Photo of the Day wallpapers** (disabled by default): queries `www.bing.com/HPImageArchive.aspx` (with fallback to `commons.wikimedia.org/w/api.php`) at most once every 12 hours while `HOME` is active, caching at most 3 validated JPEGs in `cacheDir/wp_daily/`.
- **Local TorrServe status probe (loopback only):** When `ru.yourok.torrserve` is installed on the same TV box and an authenticated Web Remote client requests full `GET /api/status`, `SystemStatusHelper` performs a short (`150 ms` timeout, 10s cached) loopback-only `GET /echo` check against `127.0.0.1:8090` (strictly restricted to loopback addresses; never touches LAN/WAN).

### 4. APK Signing & Target SDK Notes
- Releases are signed strictly with **APK Signature Scheme v2 + v3** (`--v1-signing-enabled false --v4-signing-enabled false`, eliminating unverified v1 `META-INF` artifacts) and built deterministically (`SOURCE_DATE_EPOCH`).
- Local developer builds without signing environment variables fall back to an ephemeral debug keystore under `build/debug.keystore`.
- Official release builds should be signed with a private release keystore via `AMBIENT_KEYSTORE`, `AMBIENT_KEYSTORE_PASS`, `AMBIENT_KEY_ALIAS`, and `AMBIENT_KEY_PASS` (never committed to git).
- Before raising `targetSdk` to `34+`, declare an explicit `android:foregroundServiceType` (e.g., `connectedDevice` or `specialUse` with corresponding permission) on `LanWebRemoteService` in `AndroidManifest.xml`.

## Reporting a Vulnerability

If you discover a security issue in Ambient Home:

1. **Do not** open a public GitHub issue with exploit details.
2. Use **GitHub Private Vulnerability Reporting** (`Security -> Advisories -> Report a vulnerability`) in this repository, or contact the repository maintainer privately through GitHub.
3. Include affected version, device/Android API level, reproduction steps, and potential impact.

We aim to acknowledge reports within 72 hours and provide a fix or mitigation plan as quickly as possible.
