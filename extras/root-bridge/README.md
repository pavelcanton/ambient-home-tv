# Optional Root Remote Bridge (`files/remote.fifo`)

> **Ambient Home does NOT require root.** Out of the box on unrooted stock Android TV / Google TV devices, the launcher, Ambient screensaver, Night Cinema Mode, Sleep Timer (blackout), Weather, Now Playing, WoL, JSON backup, and LAN Web Remote (telemetry, app launcher, wallpaper upload, night mode, sleep timer, settings) all work without root.

This folder provides an **optional** privileged companion daemon (`ambient_remote_bridge.sh` + `ambient_remote_bridge.rc`) for **rooted Android TV / AOSP TV boxes** (such as RK3528 / HK1 RBOX K8) implementing the unified **11-verb SSOT contract** (9 interactive verbs + 2 exact zero-arg maintenance verbs, allowlisted identically in `RootBridgeClient.kt` and `ambient_remote_bridge.sh`) to unlock system-level actions from Ambient Home's LAN Web Remote and Sleep Timer:

**9 Interactive Verbs:**
- System-wide **D-pad / Media / Volume key injection** (`KEY 1..300`) across any foreground app
- **UTF-8 Clipboard Paste** (`PASTE` or `PASTE ack=<8..32 hex nonce>` -> `input keyevent 279`, writes atomic `0600` completion status to `files/bridge_paste.ack`)
- **True Hardware HDMI Sleep / Wake** (`SLEEP` -> `keyevent 223`, `WAKE` -> `keyevent 224`)
- **Force-Stop Misbehaving Apps** (`FORCESTOP <package>`) with a hard-coded protected system/Mainline/vendor denylist plus `/data/system/packages.list` `UID < 10000` rejection
- **Auto Frame Rate / Display Mode Switching** (`AFR 0|auto|24|25|30|50|60` or `AFR <w> <h> <fps>`, supporting exact fractional NTSC rates `23.976` / `29.97` / `59.94` Hz and automatic NTSC fallback when integer `24`/`30`/`60` is absent on the primary physical HDMI display)
- **Safe USB Volume Unmount** (`EJECT <volume_id>` -> resolved strictly against `sm list-volumes public`)
- **Live Screen Capture** (`SCREENSHOT` -> atomic `0600` PNG staged in `0700` `/data/adb/.bridge_stage` and moved to `files/remote_shot.png`, 2s post-completion monotonic cooldown; failures and debounces write atomic `0600` JSON diagnostics to `files/remote_shot.err` with tokens `screenshot_timeout`, `debounced`, `bridge_*`)
- **Confirmed Device Reboot** (`REBOOT` -> `svc power reboot`, requires explicit `"confirm":"REBOOT"` in the HTTP API, 60s monotonic cooldown)

**2 Exact Zero-Arg Maintenance Verbs:**
- **Cache Maintenance & Health Probe** (`TRIM_CACHES` -> `pm trim-caches 512M` with 30s post-completion cooldown; `HEALTH` -> atomic `0600` `files/bridge_health.json` with 2s post-completion cooldown and live FIFO mode/owner/inode verification — exact zero-arg verbs allowlisted in `RootBridgeClient.sendSimple()` and the daemon)

## Security Design

- **Zero Idle CPU & FD Verification:** Pre-stages and opens the FIFO inside `uid=0` `0700` `/data/adb/.bridge_stage` (`command exec 3<>`), atomically moves it into `$APP_DIR/files/remote.fifo`, and verifies `/proc/$$/fd/3` matches `$FIFO` (mode `600`, app `uid:gid`, device/inode).
- **Root-Only Staging (Zero `chmod`/`chown`/`chcon` in App Dir):** Creates FIFOs, screenshots, `bridge_paste.ack`, `remote_shot.err`, and `bridge_health.json` inside `0700` `/data/adb/.bridge_stage`, applies `chmod 600`, `chown -h`, and `chcon -h` there, rejects group/world-writable (`0770`/`0777`) or symlinked `$APP_DIR` / `$APP_DIR/files`, and atomically moves staged files into `$APP_DIR/files`.
- **Zero `eval`, Zero Shell Expansion:** Parses each line (`<= 128` bytes, idle-timeout reset of partial buffers) with pure POSIX `case` allowlists and passes literal arguments directly to `input`, `am`, `pm`, `cmd display`, and `sm`.
- **Protected Package Denylist & UID Guard:** Refuses `FORCESTOP` on core system, Mainline, GMS, and hardware-LED packages (`android`, `system`, `com.android.systemui`, `com.android.settings`, `com.android.phone`, `com.will.ambienthome`, `com.android.bluetooth`, `com.android.networkstack`, `com.google.android.networkstack`, `com.google.android.networkstack.tethering`, `com.google.android.permissioncontroller`, `com.android.providers.media.module`, `com.android.tv.settings`, `com.rockchip.settings`, `com.android.changeled`, `com.example.changeled`, etc.) and any package with `UID < 10000` in `/data/system/packages.list`.
- **Zero `/data/local/tmp` Artifacts:** Writes strictly bounded rotating logs (`<= 200` lines, `0600`) under `/data/adb/ambient-remote-bridge.log`.

## Installation (Rooted Android TV Devices Only)

Requirements: rooted Android TV box (`adb root` or `su` / Magisk / KernelSU) with Ambient Home already installed. Run commands below from the **repository root**.

> **AVB / `dm-verity` Anti-Brick Warning:** On any device with Android Verified Boot (AVB) or `dm-verity` enforcing (`ro.boot.verifiedbootstate != orange` or `ro.boot.vbmeta.device_state != unlocked` or `verity` active), remounting `/` or `/system` read-write can corrupt `dm-verity` and boot-loop the device. **Prefer Option B (Magisk / KernelSU `service.d`, zero `/system` writes)** on all modern SAR / Magisk / KernelSU boxes. Only use Option A on boxes with unlocked/disabled `dm-verity` and writable `/system`.

### Option B — Magisk / KernelSU `service.d` Boot Script (Preferred — Zero `/system` Writes)

If your system partition is read-only or protected by AVB/`dm-verity` (SAR / Magisk / KernelSU), skip `.rc` and launch the daemon from `/data/adb/service.d/`:

```sh
#!/system/bin/sh
export SCUDO_OPTIONS="hard_rss_limit_mb=128"
ulimit -d 131072 2>/dev/null || true
/system/bin/sh /data/adb/ambient_remote_bridge.sh </dev/null >/dev/null 2>&1 &
```

Save as `/data/adb/service.d/99-ambient-remote-bridge.sh` with `chown 0:0` and `chmod 700`.

### Option A — Native Android `init` Service (Legacy Writable `/system` Boxes Only)

First run the **AVB / `dm-verity` preflight check** (proceed ONLY if verified boot / `dm-verity` is disabled and `/` is writable; otherwise use Option B above):

```bash
# 0. AVB / dm-verity preflight check (abort Option A if enforcing!)
adb -s <TV_IP>:5555 shell "su -c 'getprop ro.boot.verifiedbootstate; getprop ro.boot.vbmeta.device_state; getprop ro.boot.veritymode; avbctl get-verity 2>/dev/null || true'"

# 1. Push daemon script into /data/adb/ (0700 root:root) with EXIT trap cleanup
adb -s <TV_IP>:5555 push launcher/extras/root-bridge/ambient_remote_bridge.sh /data/local/tmp/ambient_remote_bridge.sh
adb -s <TV_IP>:5555 shell "su -c 'trap \"rm -f /data/local/tmp/ambient_remote_bridge.sh\" EXIT; mkdir -p /data/adb && chmod 700 /data/adb && cp /data/local/tmp/ambient_remote_bridge.sh /data/adb/ambient_remote_bridge.sh && chown 0:0 /data/adb/ambient_remote_bridge.sh && chmod 700 /data/adb/ambient_remote_bridge.sh'"

# 2. Install init service definition (ONLY on boxes with verified disabled dm-verity & writable /system).
#    Anti-brick guard: trap EXIT removes temp file, rolls back partial .rc on failure, syncs,
#    and verifies `mount -o ro,remount /` exit status before you reboot!
adb -s <TV_IP>:5555 push launcher/extras/root-bridge/ambient_remote_bridge.rc /data/local/tmp/ambient_remote_bridge.rc
adb -s <TV_IP>:5555 shell "su -c 'rc=1; trap \"rm -f /data/local/tmp/ambient_remote_bridge.rc; [ \\\"\\\$rc\\\" -ne 0 ] && rm -f /system/etc/init/ambient_remote_bridge.rc; sync; mount -o ro,remount / || true\" EXIT; mount -o rw,remount / && cp /data/local/tmp/ambient_remote_bridge.rc /system/etc/init/ambient_remote_bridge.rc && chown 0:0 /system/etc/init/ambient_remote_bridge.rc && chmod 644 /system/etc/init/ambient_remote_bridge.rc && restorecon /system/etc/init/ambient_remote_bridge.rc && rc=0; [ \"\$rc\" -ne 0 ] && rm -f /system/etc/init/ambient_remote_bridge.rc; rm -f /data/local/tmp/ambient_remote_bridge.rc; sync; mount -o ro,remount /; ro_rc=\$?; [ \"\$rc\" -eq 0 ] && [ \"\$ro_rc\" -eq 0 ] || { echo \"ERR install rc=\$rc ro_remount_rc=\$ro_rc — DO NOT REBOOT UNTIL RESOLVED\"; exit 1; }'"

# 3. ONLY after Step 2 exits 0 (ro remount verified), reboot and verify:
adb -s <TV_IP>:5555 reboot
```

## Verification

After rebooting, verify that the FIFO exists with `0600` ownership matching Ambient Home and that the bridge reports ready:

```bash
adb -s <TV_IP>:5555 shell "su -c 'ls -lZ /data/data/com.will.ambienthome/files/remote.fifo && tail -n 5 /data/adb/ambient-remote-bridge.log'"
```

Expected log line:

```text
READY fifo=/data/data/com.will.ambienthome/files/remote.fifo
```

In Ambient Home's LAN Web Remote (`http://<TV_IP>:8765`), `GET /api/status` will now report `"bridgeAvailable": true` and automatically unlock D-pad, Touchpad, Paste (`bridge_paste.ack`), HDMI Sleep/Wake, Force-Stop, AFR (`auto` / `23.976` / `29.97` / `59.94`), Safe USB Eject, Live Screenshot (`remote_shot.png` / `remote_shot.err`), and Confirmed Reboot (`60s` cooldown) controls.
