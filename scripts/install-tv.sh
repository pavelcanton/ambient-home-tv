#!/usr/bin/env sh
# install-tv.sh — quick ADB installer for Ambient Home on Android TV / Google TV.
# Connects to a parameterized TV device IP[:port], installs the newest AmbientHome APK,
# runs AOT speed compile, and optionally grants NotificationListener ("Now Playing")
# and sets Ambient Home as default HOME.
set -eu

DEVICE="${HK1_HOST:-}"
APK_PATH=""
NOW_PLAYING=0
SET_HOME=0
SKIP_AOT=0
DRY_RUN=0
ALLOW_PUBLIC_TARGET=0
FORCE_NON_TV=0

usage() {
    cat <<'USAGE'
Usage: ./scripts/install-tv.sh --device <ip[:5555]> [options]

Options:
  --device <ip[:port]>   Target TV address (required unless HK1_HOST is set, e.g. 192.168.1.50:5555)
  --apk <path>           Path to AmbientHome.apk (default: ./AmbientHome.apk or newest AmbientHome*.apk)
  --now-playing          Grant NotificationListener for the Now Playing pill
  --set-home             Set Ambient Home as the default HOME launcher (Android TV preflight enforced)
  --skip-aot             Skip `cmd package compile -m speed`
  --dry-run              Validate device and APK resolution without invoking adb
  --allow-public-target  Permit public unicast IPv4 targets in addition to RFC 1918/6598/loopback LAN
  --force-non-tv         Allow --set-home even if device lacks leanback/television feature
  -h, --help             Show this help message
USAGE
}

while [ "$#" -gt 0 ]; do
    case "$1" in
        --device)
            [ "$#" -ge 2 ] || { echo "Missing value for --device" >&2; exit 2; }
            DEVICE="$2"
            shift 2
            ;;
        --device=*)
            DEVICE="${1#--device=}"
            shift
            ;;
        --apk)
            [ "$#" -ge 2 ] || { echo "Missing value for --apk" >&2; exit 2; }
            APK_PATH="$2"
            shift 2
            ;;
        --apk=*)
            APK_PATH="${1#--apk=}"
            shift
            ;;
        --now-playing)
            NOW_PLAYING=1
            shift
            ;;
        --set-home)
            SET_HOME=1
            shift
            ;;
        --skip-aot)
            SKIP_AOT=1
            shift
            ;;
        --dry-run)
            DRY_RUN=1
            shift
            ;;
        --allow-public-target)
            ALLOW_PUBLIC_TARGET=1
            shift
            ;;
        --force-non-tv)
            FORCE_NON_TV=1
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "Unknown option: $1 (use --help)" >&2
            exit 2
            ;;
    esac
done

if [ -z "$DEVICE" ]; then
    echo "Error: --device <ip[:5555]> is required (or set HK1_HOST)." >&2
    usage >&2
    exit 2
fi

case "$DEVICE" in
    *:*)
        HOST="${DEVICE%:*}"
        PORT="${DEVICE##*:}"
        ;;
    *)
        HOST="$DEVICE"
        PORT="5555"
        ;;
esac

case "$PORT" in
    ''|0*|*[!0-9]*|??????*)
        echo "Invalid port in --device: $PORT (must be 1..65535)" >&2
        exit 2
        ;;
esac
if [ "$PORT" -lt 1 ] || [ "$PORT" -gt 65535 ]; then
    echo "Invalid port in --device: $PORT (must be 1..65535)" >&2
    exit 2
fi

case "$HOST" in
    ''|-*|*-|.*|*\.|*..*|*[!a-zA-Z0-9.-]*)
        echo "Invalid host in --device: $HOST" >&2
        exit 2
        ;;
esac

# Validate IPv4 octets and LAN unicast restriction when host is all digits and dots; otherwise enforce RFC 1123 labels
case "$HOST" in
    *[!0-9.]*)
        if ! printf '%s\n' "$HOST" | awk -F. '
            {
                if (length($0) == 0 || length($0) > 253) exit 1
                for (i = 1; i <= NF; i++) {
                    if (length($i) < 1 || length($i) > 63) exit 1
                    if ($i !~ /^[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?$/) exit 1
                }
            }
        '; then
            echo "Invalid RFC 1123 hostname in --device: $HOST" >&2
            exit 2
        fi
        ;;
    *)
        if ! printf '%s\n' "$HOST" | awk -F. -v allow_pub="$ALLOW_PUBLIC_TARGET" '
            NF != 4 { exit 1 }
            {
                for (i = 1; i <= 4; i++) {
                    if ($i !~ /^[0-9]{1,3}$/) exit 1
                    if (length($i) > 1 && substr($i, 1, 1) == "0") exit 1
                    o[i] = $i + 0
                    if (o[i] < 0 || o[i] > 255) exit 1
                }
                if (o[1] == 0 || o[1] >= 224) exit 1
                if (o[4] == 255) exit 1
                if ((o[1] == 127 || o[1] == 10) && o[2] == 0 && o[3] == 0 && o[4] == 0) exit 1
                if (o[1] == 172 && o[2] == 16 && o[3] == 0 && o[4] == 0) exit 1
                if (o[1] == 192 && o[2] == 168 && o[4] == 0) exit 1
                if (o[1] == 100 && o[2] == 64 && o[3] == 0 && o[4] == 0) exit 1
                if (allow_pub != 1) {
                    is_lan = (o[1] == 10) || (o[1] == 172 && o[2] >= 16 && o[2] <= 31) || (o[1] == 192 && o[2] == 168) || (o[1] == 100 && o[2] >= 64 && o[2] <= 127) || (o[1] == 127)
                    if (!is_lan) exit 1
                }
            }
        '; then
            echo "Invalid or non-LAN IPv4 address in --device: $HOST (pass --allow-public-target to allow public unicast IPs)" >&2
            exit 2
        fi
        ;;
esac

TARGET="${HOST}:${PORT}"

file_mtime() {
    _fm_ts=""
    if _fm_ts=$(stat -c %Y "$1" 2>/dev/null); then
        :
    elif _fm_ts=$(stat -f %m "$1" 2>/dev/null); then
        :
    else
        _fm_ts="0"
    fi
    case "$_fm_ts" in
        ''|*[!0-9]*) _fm_ts="0" ;;
    esac
    printf '%s\n' "$_fm_ts"
}

apk_version_key() {
    printf '%s\n' "$(basename -- "$1")" | awk '
        function norm(d) {
            if (d !~ /^[0-9]+$/) return "000001:0"
            sub(/^0+/, "", d)
            if (d == "") d = "0"
            return sprintf("%06d:%s", length(d), d)
        }
        {
            s = $0
            sub(/^[^0-9]*/, "", s)
            sub(/[^0-9.].*$/, "", s)
            n = split(s, v, ".")
            a = (n >= 1) ? norm(v[1]) : "000001:0"
            b = (n >= 2) ? norm(v[2]) : "000001:0"
            c = (n >= 3) ? norm(v[3]) : "000001:0"
            printf "%s.%s.%s\n", a, b, c
        }
    '
}

select_newest_apk() {
    _sn_best=""
    _sn_best_ts=-1
    _sn_best_vk=""
    for _sn_cand in "$1"/AmbientHome*.apk "$1"/build/AmbientHome*.apk; do
        [ -f "$_sn_cand" ] || continue
        _sn_lower="$(printf '%s' "$_sn_cand" | LC_ALL=C tr '[:upper:]' '[:lower:]')"
        case "$_sn_lower" in
            *-unsigned.apk) continue ;;
        esac
        _sn_ts=$(file_mtime "$_sn_cand")
        _sn_vk=$(apk_version_key "$_sn_cand")
        _sn_take=0
        if [ -z "$_sn_best" ]; then
            _sn_take=1
        elif [ "$_sn_ts" -gt "$_sn_best_ts" ]; then
            _sn_take=1
        elif [ "$_sn_ts" -eq "$_sn_best_ts" ]; then
            case "$(printf '%s\n%s\n' "$_sn_vk" "$_sn_best_vk" | LC_ALL=C sort | tail -n 1)" in
                "$_sn_vk")
                    if [ "$_sn_vk" != "$_sn_best_vk" ] || [ "$(printf '%s\n%s\n' "$_sn_cand" "$_sn_best" | LC_ALL=C sort | tail -n 1)" = "$_sn_cand" ]; then
                        _sn_take=1
                    fi
                    ;;
            esac
        fi
        if [ "$_sn_take" -eq 1 ]; then
            _sn_best="$_sn_cand"
            _sn_best_ts="$_sn_ts"
            _sn_best_vk="$_sn_vk"
        fi
    done
    printf '%s\n' "$_sn_best"
}

TIMEOUT_BIN=""
if command -v timeout >/dev/null 2>&1 && timeout 1 true >/dev/null 2>&1; then
    TIMEOUT_BIN="timeout"
elif command -v gtimeout >/dev/null 2>&1 && gtimeout 1 true >/dev/null 2>&1; then
    TIMEOUT_BIN="gtimeout"
fi

run_adb() {
    _ra_sec="$1"
    shift
    if [ -n "$TIMEOUT_BIN" ]; then
        "$TIMEOUT_BIN" "$_ra_sec" adb "$@"
    else
        adb "$@"
    fi
}

SCRIPT_DIR="$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)"
LAUNCHER_ROOT="$(CDPATH='' cd -- "$SCRIPT_DIR/.." && pwd)"
if [ -z "$APK_PATH" ]; then
    if [ -f "$LAUNCHER_ROOT/AmbientHome.apk" ]; then
        APK_PATH="$LAUNCHER_ROOT/AmbientHome.apk"
    else
        APK_PATH="$(select_newest_apk "$LAUNCHER_ROOT")"
        [ -n "$APK_PATH" ] || APK_PATH="$LAUNCHER_ROOT/AmbientHome.apk"
    fi
fi

case "$APK_PATH" in
    -*) APK_PATH="./$APK_PATH" ;;
esac

if [ ! -f "$APK_PATH" ]; then
    echo "APK not found: $APK_PATH (build with ./build.sh or download from GitHub Releases)" >&2
    exit 1
fi

if [ "$DRY_RUN" -eq 1 ]; then
    echo "DRY-RUN: target=$TARGET apk=$APK_PATH skip_aot=$SKIP_AOT now_playing=$NOW_PLAYING set_home=$SET_HOME force_non_tv=$FORCE_NON_TV"
    exit 0
fi

if ! command -v adb >/dev/null 2>&1; then
    echo "adb not found in PATH. Install Android Platform-Tools first." >&2
    exit 1
fi

echo "== 1. Connecting to $TARGET =="
CONN_RC=0
CONN_OUT="$(run_adb 15 connect "$TARGET" 2>&1)" || CONN_RC=$?
echo "  $CONN_OUT"
if [ "$CONN_RC" -ne 0 ]; then
    echo "Error: adb connect $TARGET failed (exit=$CONN_RC): $CONN_OUT" >&2
    exit 1
fi
case "$CONN_OUT" in
    *[Uu]"nable to connect"*|*[Ff]"ailed to connect"*|*[Cc]"annot connect"*|*[Cc]"annot resolve"*|*[Rr]"efused"*)
        echo "Error: adb connect $TARGET failed: $CONN_OUT" >&2
        exit 1
        ;;
esac
DEV_STATE="$(run_adb 10 -s "$TARGET" get-state 2>/dev/null | tr -d '\r\n' || true)"
if [ "$DEV_STATE" != "device" ]; then
    echo "Error: device $TARGET is not ready (get-state='$DEV_STATE'). Accept ADB prompt on TV." >&2
    exit 1
fi

echo "== 2. Installing $(basename -- "$APK_PATH") =="
INSTALL_RC=0
INSTALL_OUT="$(run_adb 120 -s "$TARGET" install -r "$APK_PATH" 2>&1)" || INSTALL_RC=$?
printf '%s\n' "$INSTALL_OUT"
if [ "$INSTALL_RC" -ne 0 ]; then
    echo "Error: adb install failed (exit=$INSTALL_RC): $INSTALL_OUT" >&2
    exit 1
fi
if printf '%s\n' "$INSTALL_OUT" | awk 'tolower($0) ~ /failure[[:space:]]*\[/ { hit = 1 } END { exit(hit ? 0 : 1) }'; then
    echo "Error: adb install reported failure: $INSTALL_OUT" >&2
    exit 1
fi

if [ "$SKIP_AOT" -eq 0 ]; then
    echo "== 3. Running AOT speed compilation (com.will.ambienthome) =="
    run_adb 180 -s "$TARGET" shell cmd package compile -m speed -f com.will.ambienthome
else
    echo "== 3. Skipping AOT compilation (--skip-aot) =="
fi

if [ "$NOW_PLAYING" -eq 1 ]; then
    echo "== 4. Granting NotificationListener (Now Playing pill) =="
    run_adb 15 -s "$TARGET" shell cmd notification allow_listener \
        com.will.ambienthome/com.will.ambienthome.data.AmbientNotificationListener
fi

if [ "$SET_HOME" -eq 1 ]; then
    echo "== 5. Setting Ambient Home as default HOME launcher =="
    if [ "$FORCE_NON_TV" -eq 0 ]; then
        FEAT_RC=0
        TV_FEATURES="$(run_adb 15 -s "$TARGET" shell pm list features 2>&1)" || FEAT_RC=$?
        if [ "$FEAT_RC" -ne 0 ] || ! printf '%s\n' "$TV_FEATURES" | tr -d '\r' | awk '/^feature:android\.(software\.leanback|hardware\.type\.television)$/ { ok = 1 } END { exit(ok ? 0 : 1) }'; then
            echo "Error: refusing --set-home on non-Android-TV device $TARGET (missing android.software.leanback / android.hardware.type.television; pass --force-non-tv to override)" >&2
            exit 1
        fi
    fi
    PREV_HOME="$(run_adb 15 -s "$TARGET" shell cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME 2>/dev/null | tail -n 1 | tr -d '\r\n' || true)"
    if printf '%s\n' "$PREV_HOME" | awk '/^[A-Za-z0-9._]+\/[A-Za-z0-9._$]+$/ { ok = 1 } END { exit(ok ? 0 : 1) }'; then
        echo "  Rollback hint: adb -s $TARGET shell cmd package set-home-activity $PREV_HOME"
    fi
    run_adb 15 -s "$TARGET" shell cmd package set-home-activity com.will.ambienthome/.MainActivity
fi

echo ""
echo "INSTALL COMPLETE on $TARGET"
echo "  LAN Web Remote URL: http://${HOST}:8765"
echo "  (Find the 6-digit PIN in Ambient Home -> Quick Controls or Settings -> LAN Web Remote)"
