#!/usr/bin/env sh
# build.sh — standalone POSIX/Linux/macOS/CI builder for Ambient Home (0 Gradle).
# Runs all 12 JVM unit test suites (+ PackDexTest.java + web_remote_test.mjs), aapt2, javac,
# Kotlin 2.1.10, R8 shrinking (single-DEX guard), true ZIP STORED classes.dex + THIRD_PARTY_NOTICES packing,
# zipalign (-p 4), staged apksigner (v2+v3) or --unsigned mode, PackDex --verify (STORED mod4=0),
# and publishes AmbientHome.apk + build/AmbientHome-<version>.apk.sha256 atomically only after verification.
set -eu

SKIP_TESTS=0
UNSIGNED=0
for arg in "$@"; do
    case "$arg" in
        --skip-tests) SKIP_TESTS=1 ;;
        --unsigned) UNSIGNED=1 ;;
        -h|--help)
            cat <<'USAGE'
Usage: ./build.sh [--skip-tests] [--unsigned]

Toolchain lookup (first match wins):
  AMBIENT_TOOLCHAIN_ROOT (fail-fast if set & missing) -> ./tools/android-build -> ../tools/android-build
Individual overrides (precedence):
  AMBIENT_JAVA_HOME -> $TC/jdk (pinned JDK 17) -> JAVA_HOME -> javac in PATH
  AMBIENT_KOTLIN_HOME, AMBIENT_BUILD_TOOLS, AMBIENT_ANDROID_JAR
  (also falls back to ANDROID_HOME / ANDROID_SDK_ROOT on Linux/macOS/CI)

Release signing (optional; falls back to build/debug.keystore if unset; skipped with --unsigned):
  AMBIENT_KEYSTORE, AMBIENT_KEYSTORE_PASS, AMBIENT_KEY_ALIAS, [AMBIENT_KEY_PASS]
USAGE
            exit 0
            ;;
        *)
            echo "Unknown option: $arg (use --help)" >&2
            exit 2
            ;;
    esac
done

ROOT="$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)"
OUT="$ROOT/build"

FINAL_TMP=""
VER_TMP=""
SHA_TMP=""
KS_TMP=""
PRE_PACKDEX_DIR=""
LOCK_DIR=""
LOCK_HELD=0
LOCK_TOKEN=""
_CLEANED=0

cleanup_build() {
    [ "$_CLEANED" -eq 1 ] && return 0
    _CLEANED=1
    if [ -n "${PRE_PACKDEX_DIR:-}" ]; then rm -rf "$PRE_PACKDEX_DIR" 2>/dev/null || true; fi
    if [ -n "$KS_TMP" ]; then rm -f "$KS_TMP" 2>/dev/null || true; fi
    if [ -n "$FINAL_TMP" ]; then rm -f "$FINAL_TMP" 2>/dev/null || true; fi
    if [ -n "$VER_TMP" ]; then rm -f "$VER_TMP" 2>/dev/null || true; fi
    if [ -n "$SHA_TMP" ]; then rm -f "$SHA_TMP" 2>/dev/null || true; fi
    if [ "$LOCK_HELD" -eq 1 ] && [ -n "$LOCK_DIR" ]; then
        _cur_owner="$(cat "$LOCK_DIR/pid" 2>/dev/null || true)"
        if [ -n "${LOCK_TOKEN:-}" ] && [ "$_cur_owner" = "$$ $LOCK_TOKEN" ]; then
            rm -f "$LOCK_DIR/pid" 2>/dev/null || true
            rmdir "$LOCK_DIR" 2>/dev/null || true
        elif [ -z "${LOCK_TOKEN:-}" ] && [ "$_cur_owner" = "$$" ]; then
            rm -f "$LOCK_DIR/pid" 2>/dev/null || true
            rmdir "$LOCK_DIR" 2>/dev/null || true
        fi
    fi
}
on_exit() {
    _exit_rc=$?
    cleanup_build
    exit "$_exit_rc"
}
trap on_exit EXIT
trap 'cleanup_build; exit 129' HUP
trap 'cleanup_build; exit 130' INT
trap 'cleanup_build; exit 143' TERM

fsync_file() {
    _fsf_target="$1"
    if command -v python3 >/dev/null 2>&1; then
        python3 -c 'import os,sys; fd=os.open(sys.argv[1], os.O_RDONLY); os.fsync(fd); os.close(fd)' "$_fsf_target" 2>/dev/null || sync 2>/dev/null || true
    elif command -v python >/dev/null 2>&1; then
        python -c 'import os,sys; fd=os.open(sys.argv[1], os.O_RDONLY); os.fsync(fd); os.close(fd)' "$_fsf_target" 2>/dev/null || sync 2>/dev/null || true
    else
        sync 2>/dev/null || true
    fi
}

abs_dir_path() {
    _adp_in="$1"
    if [ -d "$_adp_in" ]; then
        (CDPATH='' cd -- "$_adp_in" && pwd)
    else
        printf '%s\n' "$_adp_in"
    fi
}

abs_file_path() {
    _afp_in="$1"
    _afp_dir="$(dirname -- "$_afp_in")"
    _afp_base="$(basename -- "$_afp_in")"
    if [ -d "$_afp_dir" ]; then
        _afp_abs="$(CDPATH='' cd -- "$_afp_dir" && pwd)"
        case "$_afp_abs" in
            /) printf '/%s\n' "$_afp_base" ;;
            *) printf '%s/%s\n' "$_afp_abs" "$_afp_base" ;;
        esac
    else
        printf '%s\n' "$_afp_in"
    fi
}

TC=""
if [ -n "${AMBIENT_TOOLCHAIN_ROOT:-}" ]; then
    if [ ! -d "$AMBIENT_TOOLCHAIN_ROOT" ]; then
        echo "AMBIENT_TOOLCHAIN_ROOT does not exist: $AMBIENT_TOOLCHAIN_ROOT" >&2
        exit 1
    fi
    TC="$(CDPATH='' cd -- "$AMBIENT_TOOLCHAIN_ROOT" && pwd)"
else
    for cand in "$ROOT/tools/android-build" "$ROOT/../tools/android-build"; do
        if [ -d "$cand" ]; then
            TC="$(CDPATH='' cd -- "$cand" && pwd)"
            break
        fi
    done
fi

# Precedence: explicit AMBIENT_JAVA_HOME -> pinned toolchain $TC/jdk (JDK 17) -> ambient JAVA_HOME -> PATH
JDK_HOME=""
if [ -n "${AMBIENT_JAVA_HOME:-}" ]; then
    JDK_HOME="$AMBIENT_JAVA_HOME"
elif [ -n "$TC" ] && [ -x "$TC/jdk/bin/javac" ]; then
    JDK_HOME="$TC/jdk"
elif [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
    JDK_HOME="$JAVA_HOME"
elif command -v javac >/dev/null 2>&1; then
    JAVAC_PATH="$(command -v javac)"
    if command -v readlink >/dev/null 2>&1; then
        JAVAC_REAL="$(readlink -f "$JAVAC_PATH" 2>/dev/null || printf '%s' "$JAVAC_PATH")"
    else
        JAVAC_REAL="$JAVAC_PATH"
    fi
    JDK_HOME="$(dirname -- "$(dirname -- "$JAVAC_REAL")")"
fi

if [ -z "$JDK_HOME" ] || [ ! -x "$JDK_HOME/bin/java" ] || [ ! -x "$JDK_HOME/bin/javac" ] || [ ! -x "$JDK_HOME/bin/jar" ]; then
    echo "JDK 17 (java, javac, jar) not found. Install JDK 17 (set AMBIENT_JAVA_HOME) or populate tools/android-build/jdk." >&2
    exit 1
fi
JDK_HOME="$(abs_dir_path "$JDK_HOME")"
JAVA_BIN="$JDK_HOME/bin/java"
JAVAC_BIN="$JDK_HOME/bin/javac"
JAR_BIN="$JDK_HOME/bin/jar"
KEYTOOL_BIN="$JDK_HOME/bin/keytool"

if [ "${AMBIENT_ALLOW_UNVERIFIED_JDK:-0}" != "1" ]; then
    JAVAC_VER_OUT="$("$JAVAC_BIN" -J-Dfile.encoding=UTF-8 -version 2>&1 || true)"
    JAVAC_MAJOR="$(printf '%s\n' "$JAVAC_VER_OUT" | sed -n 's/.*javac[[:space:]]\{1,\}\([0-9]\{1,\}\).*/\1/p' | head -n 1)"
    if [ "$JAVAC_MAJOR" != "17" ]; then
        echo "JDK 17 is required (detected major='${JAVAC_MAJOR:-unknown}' from '$JAVAC_VER_OUT' in $JDK_HOME). Use pinned tools/android-build/jdk or set AMBIENT_ALLOW_UNVERIFIED_JDK=1." >&2
        exit 1
    fi
fi

KT="${AMBIENT_KOTLIN_HOME:-}"
if [ -z "$KT" ] && [ -n "$TC" ] && [ -d "$TC/kotlinc" ]; then
    KT="$TC/kotlinc"
elif [ -z "$KT" ] && command -v kotlinc >/dev/null 2>&1; then
    KT_PATH="$(command -v kotlinc)"
    if command -v readlink >/dev/null 2>&1; then
        KT_REAL="$(readlink -f "$KT_PATH" 2>/dev/null || printf '%s' "$KT_PATH")"
    else
        KT_REAL="$KT_PATH"
    fi
    KT="$(dirname -- "$(dirname -- "$KT_REAL")")"
fi
if [ -z "$KT" ] || [ ! -f "$KT/lib/kotlin-compiler.jar" ] || [ ! -f "$KT/lib/kotlin-stdlib.jar" ]; then
    echo "Kotlin compiler (kotlinc/lib/kotlin-compiler.jar) not found. Set AMBIENT_KOTLIN_HOME or AMBIENT_TOOLCHAIN_ROOT." >&2
    exit 1
fi
KT="$(abs_dir_path "$KT")"

pick_version_dir() {
    _pvd_root="$1"
    _pvd_pat="$2"
    if [ -n "$_pvd_pat" ]; then
        _pvd_hit="$(find "$_pvd_root" -mindepth 1 -maxdepth 1 -type d -name "$_pvd_pat" 2>/dev/null | LC_ALL=C sort -V 2>/dev/null | tail -n 1 || true)"
        if [ -z "$_pvd_hit" ]; then
            _pvd_hit="$(find "$_pvd_root" -mindepth 1 -maxdepth 1 -type d -name "$_pvd_pat" 2>/dev/null | LC_ALL=C sort | tail -n 1 || true)"
        fi
        if [ -n "$_pvd_hit" ]; then
            printf '%s\n' "$_pvd_hit"
            return 0
        fi
    fi
    _pvd_all="$(find "$_pvd_root" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | LC_ALL=C sort -V 2>/dev/null | tail -n 1 || true)"
    if [ -z "$_pvd_all" ]; then
        _pvd_all="$(find "$_pvd_root" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | LC_ALL=C sort | tail -n 1 || true)"
    fi
    printf '%s\n' "$_pvd_all"
}

SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -n "$SDK_ROOT" ] && [ -d "$SDK_ROOT" ]; then
    SDK_ROOT="$(abs_dir_path "$SDK_ROOT")"
fi
BT="${AMBIENT_BUILD_TOOLS:-}"
if [ -z "$BT" ] && [ -n "$TC" ] && [ -d "$TC/build-tools" ]; then
    BT="$TC/build-tools"
elif [ -z "$BT" ] && [ -n "$SDK_ROOT" ] && [ -d "$SDK_ROOT/build-tools" ]; then
    BT="$(pick_version_dir "$SDK_ROOT/build-tools" '34.*')"
fi
if [ -z "$BT" ] || [ ! -x "$BT/aapt2" ] || [ ! -x "$BT/zipalign" ] || [ ! -f "$BT/lib/d8.jar" ]; then
    echo "Android build-tools (aapt2, zipalign, lib/d8.jar) not found. Set AMBIENT_BUILD_TOOLS or AMBIENT_TOOLCHAIN_ROOT." >&2
    exit 1
fi
BT="$(abs_dir_path "$BT")"

ANDROID_JAR="${AMBIENT_ANDROID_JAR:-}"
if [ -z "$ANDROID_JAR" ] && [ -n "$TC" ] && [ -f "$TC/platform/android.jar" ]; then
    ANDROID_JAR="$TC/platform/android.jar"
elif [ -z "$ANDROID_JAR" ] && [ -n "$SDK_ROOT" ] && [ -f "$SDK_ROOT/platforms/android-34/android.jar" ]; then
    ANDROID_JAR="$SDK_ROOT/platforms/android-34/android.jar"
elif [ -z "$ANDROID_JAR" ] && [ -n "$SDK_ROOT" ] && [ -d "$SDK_ROOT/platforms" ]; then
    ANDROID_JAR="$(find "$SDK_ROOT/platforms" -maxdepth 2 -name android.jar 2>/dev/null | LC_ALL=C sort -V 2>/dev/null | tail -n 1 || true)"
    if [ -z "$ANDROID_JAR" ]; then
        ANDROID_JAR="$(find "$SDK_ROOT/platforms" -maxdepth 2 -name android.jar 2>/dev/null | LC_ALL=C sort | tail -n 1 || true)"
    fi
fi
if [ -z "$ANDROID_JAR" ] || [ ! -f "$ANDROID_JAR" ]; then
    echo "Android platform android.jar not found. Set AMBIENT_ANDROID_JAR or AMBIENT_TOOLCHAIN_ROOT." >&2
    exit 1
fi
ANDROID_JAR="$(abs_file_path "$ANDROID_JAR")"

PACK_JAVA="$ROOT/scripts/build/PackDex.java"
if [ ! -f "$PACK_JAVA" ]; then
    echo "PackDex.java not found: $PACK_JAVA" >&2
    exit 1
fi
NOTICES_FILE="$ROOT/THIRD_PARTY_NOTICES.txt"
if [ ! -f "$NOTICES_FILE" ] || [ ! -s "$NOTICES_FILE" ]; then
    echo "THIRD_PARTY_NOTICES.txt missing or empty: $NOTICES_FILE" >&2
    exit 1
fi
if [ ! -f "$ROOT/proguard-rules.pro" ]; then
    echo "proguard-rules.pro not found: $ROOT/proguard-rules.pro" >&2
    exit 1
fi

USE_RELEASE_KS=0
RELEASE_KS=""
if [ "$UNSIGNED" -eq 0 ]; then
    if [ ! -f "$BT/lib/apksigner.jar" ] && [ ! -x "$BT/apksigner" ]; then
        echo "apksigner (lib/apksigner.jar or apksigner) not found in $BT (required unless --unsigned)" >&2
        exit 1
    fi
    _any_rel_ks=0
    if [ -n "${AMBIENT_KEYSTORE:-}" ] || [ -n "${AMBIENT_KEYSTORE_PASS:-}" ] || [ -n "${AMBIENT_KEY_ALIAS:-}" ] || [ -n "${AMBIENT_KEY_PASS:-}" ] || [ -n "${AMBIENT_KEYSTORE+x}" ] || [ -n "${AMBIENT_KEYSTORE_PASS+x}" ] || [ -n "${AMBIENT_KEY_ALIAS+x}" ] || [ -n "${AMBIENT_KEY_PASS+x}" ]; then
        if [ -n "${AMBIENT_KEYSTORE:-}" ] || [ -n "${AMBIENT_KEYSTORE_PASS:-}" ] || [ -n "${AMBIENT_KEY_ALIAS:-}" ] || [ -n "${AMBIENT_KEY_PASS:-}" ]; then
            _any_rel_ks=1
        elif [ "${AMBIENT_KEYSTORE+x}" = "x" ] || [ "${AMBIENT_KEYSTORE_PASS+x}" = "x" ] || [ "${AMBIENT_KEY_ALIAS+x}" = "x" ] || [ "${AMBIENT_KEY_PASS+x}" = "x" ]; then
            _any_rel_ks=1
        fi
    fi
    if [ "$_any_rel_ks" -eq 1 ]; then
        USE_RELEASE_KS=1
        if [ -z "${AMBIENT_KEYSTORE:-}" ] || [ -z "${AMBIENT_KEYSTORE_PASS:-}" ] || [ -z "${AMBIENT_KEY_ALIAS:-}" ]; then
            echo "Incomplete release signing configuration: AMBIENT_KEYSTORE, AMBIENT_KEYSTORE_PASS, and AMBIENT_KEY_ALIAS must all be non-empty when any AMBIENT_KEY* variable is set" >&2
            exit 1
        fi
        if [ "${AMBIENT_KEY_PASS+x}" = "x" ] && [ -z "${AMBIENT_KEY_PASS:-}" ]; then
            echo "Incomplete release signing configuration: AMBIENT_KEY_PASS is set to empty (unset it or provide non-empty key password alongside AMBIENT_KEYSTORE)" >&2
            exit 1
        fi
        if [ ! -f "$AMBIENT_KEYSTORE" ] || [ ! -s "$AMBIENT_KEYSTORE" ]; then
            echo "AMBIENT_KEYSTORE not found or empty: $AMBIENT_KEYSTORE" >&2
            exit 1
        fi
        RELEASE_KS="$(abs_file_path "$AMBIENT_KEYSTORE")"
    elif [ ! -x "$KEYTOOL_BIN" ]; then
        echo "keytool not found: $KEYTOOL_BIN (required for debug signing)" >&2
        exit 1
    fi
fi

run_apksigner() {
    if [ -f "$BT/lib/apksigner.jar" ]; then
        "$JAVA_BIN" -XX:ActiveProcessorCount=4 -Dfile.encoding=UTF-8 -jar "$BT/lib/apksigner.jar" "$@"
    else
        JAVA_HOME="$JDK_HOME" PATH="$JDK_HOME/bin:$PATH" "$BT/apksigner" "$@"
    fi
}

run_packdex() {
    if [ -f "$OUT/packdex-classes/PackDex.class" ]; then
        "$JAVA_BIN" -XX:ActiveProcessorCount=4 -Dfile.encoding=UTF-8 -cp "$OUT/packdex-classes" PackDex "$@"
    elif [ -n "${PRE_PACKDEX_DIR:-}" ] && [ -f "$PRE_PACKDEX_DIR/PackDex.class" ]; then
        "$JAVA_BIN" -XX:ActiveProcessorCount=4 -Dfile.encoding=UTF-8 -cp "$PRE_PACKDEX_DIR" PackDex "$@"
    else
        "$JAVA_BIN" -XX:ActiveProcessorCount=4 -Dfile.encoding=UTF-8 "$PACK_JAVA" "$@"
    fi
}

# Precompile PackDex.java once before manifest version check (falls back cleanly under stub javac harnesses)
if [ -n "${TMPDIR:-}" ]; then
    if [ ! -d "$TMPDIR" ] || [ ! -w "$TMPDIR" ] || [ ! -x "$TMPDIR" ]; then
        echo "Invalid or inaccessible TMPDIR: $TMPDIR" >&2
        exit 1
    fi
    _PRE_TMP_BASE="$(abs_dir_path "$TMPDIR")"
else
    _PRE_TMP_BASE="$ROOT"
fi
PRE_PACKDEX_DIR="$_PRE_TMP_BASE/.packdex-pre.$$"
rm -rf "$PRE_PACKDEX_DIR" 2>/dev/null || true
mkdir -p "$PRE_PACKDEX_DIR"
"$JAVAC_BIN" -J-Dfile.encoding=UTF-8 -encoding UTF-8 -source 11 -target 11 -d "$PRE_PACKDEX_DIR" "$PACK_JAVA"

# Real XML parser for android:versionName (handles comments, quotes, whitespace; rejects traversal)
VER_NAME="$(run_packdex --manifest-version "$ROOT/AndroidManifest.xml")"
if [ -z "$VER_NAME" ]; then
    echo "Failed to parse android:versionName from $ROOT/AndroidManifest.xml" >&2
    exit 1
fi
case "$VER_NAME" in
    *..*|*/*|*\\*|*.)
        echo "Unsafe android:versionName rejected: $VER_NAME" >&2
        exit 1
        ;;
esac
if [ "$(printf '%s\n' "$VER_NAME" | wc -l | tr -d ' ')" != "1" ] || ! printf '%s\n' "$VER_NAME" | grep -Eq '^[0-9A-Za-z][0-9A-Za-z._-]{0,63}$'; then
    echo "Invalid android:versionName format rejected: $VER_NAME" >&2
    exit 1
fi

if [ "$SKIP_TESTS" -eq 0 ]; then
    if [ ! -d "$ROOT/test" ]; then
        echo "Unit test directory missing: $ROOT/test" >&2
        exit 1
    fi
    if [ ! -f "$ROOT/test/PackDexTest.java" ]; then
        echo "Required PackDexTest.java missing: $ROOT/test/PackDexTest.java" >&2
        exit 1
    fi
    if [ ! -f "$ROOT/test/web_remote_test.mjs" ]; then
        echo "Required web_remote_test.mjs missing: $ROOT/test/web_remote_test.mjs" >&2
        exit 1
    fi
    if ! command -v node >/dev/null 2>&1; then
        if [ "${AMBIENT_ALLOW_NO_NODE:-0}" != "1" ] || [ "${AMBIENT_REQUIRE_NODE:-0}" = "1" ]; then
            echo "node binary not found in PATH for web_remote_test.mjs (install Node.js or set AMBIENT_ALLOW_NO_NODE=1)" >&2
            exit 1
        fi
    fi
fi

# Acquire exclusive per-workspace build lock BEFORE modifying/cleaning build/
LOCK_TIMEOUT="${AMBIENT_BUILD_LOCK_TIMEOUT_SEC:-300}"
case "$LOCK_TIMEOUT" in
    ''|*[!0-9]*)
        echo "Invalid AMBIENT_BUILD_LOCK_TIMEOUT_SEC: $LOCK_TIMEOUT" >&2
        exit 1
        ;;
esac
if [ -n "${TMPDIR:-}" ]; then
    if [ ! -d "$TMPDIR" ] || [ ! -w "$TMPDIR" ] || [ ! -x "$TMPDIR" ]; then
        echo "Invalid or inaccessible TMPDIR for build lock: $TMPDIR" >&2
        exit 1
    fi
    _LOCK_UID="$(id -u 2>/dev/null || printf '0')"
    LOCK_BASE="$( (CDPATH='' cd -- "$TMPDIR" && pwd) )/ambient-uid-${_LOCK_UID}"
    ( umask 077 && mkdir -p "$LOCK_BASE" ) 2>/dev/null || true
    if [ ! -d "$LOCK_BASE" ] || [ ! -w "$LOCK_BASE" ] || [ ! -x "$LOCK_BASE" ]; then
        echo "Failed to create private user lock directory under TMPDIR: $LOCK_BASE" >&2
        exit 1
    fi
else
    LOCK_BASE="$ROOT"
fi
LOCK_KEY="$(printf '%s' "$ROOT" | cksum | awk '{print $1 "_" $2}')"
LOCK_DIR="$LOCK_BASE/.ambient-home-build-${LOCK_KEY}.lock.d"
LOCK_TOKEN="$$_$(date +%s 2>/dev/null || printf '0')"
LOCK_WAITED=0
_EMPTY_SEEN=0
while ! mkdir "$LOCK_DIR" 2>/dev/null; do
    _RECLAIMED=0
    if [ -f "$LOCK_DIR/pid" ]; then
        _EMPTY_SEEN=0
        _owner_raw="$(cat "$LOCK_DIR/pid" 2>/dev/null || true)"
        _owner_pid="$(printf '%s' "$_owner_raw" | awk '{print $1}')"
        case "$_owner_pid" in
            ''|*[!0-9]*) ;;
            *)
                _owner_alive=0
                if kill -0 "$_owner_pid" 2>/dev/null || [ -d "/proc/$_owner_pid" ]; then
                    _owner_alive=1
                elif command -v ps >/dev/null 2>&1 && ps -p "$_owner_pid" >/dev/null 2>&1; then
                    _owner_alive=1
                fi
                if [ "$_owner_alive" -eq 0 ] && mkdir "$LOCK_DIR/.reclaim" 2>/dev/null; then
                    _recheck_raw="$(cat "$LOCK_DIR/pid" 2>/dev/null || true)"
                    if [ "$_recheck_raw" = "$_owner_raw" ]; then
                        rm -f "$LOCK_DIR/pid" 2>/dev/null || true
                    fi
                    rmdir "$LOCK_DIR/.reclaim" 2>/dev/null || true
                    if rmdir "$LOCK_DIR" 2>/dev/null; then
                        _RECLAIMED=1
                    fi
                fi
                ;;
        esac
    else
        _EMPTY_SEEN=$((_EMPTY_SEEN + 1))
        if [ "$_EMPTY_SEEN" -ge 2 ] && [ ! -f "$LOCK_DIR/pid" ]; then
            if rmdir "$LOCK_DIR" 2>/dev/null; then
                _RECLAIMED=1
            fi
        fi
    fi
    if [ "$_RECLAIMED" -eq 1 ] && mkdir "$LOCK_DIR" 2>/dev/null; then
        break
    fi
    if [ "$LOCK_WAITED" -ge "$LOCK_TIMEOUT" ]; then
        echo "Concurrent build lock timeout (${LOCK_TIMEOUT}s): another build is running for $ROOT" >&2
        exit 1
    fi
    sleep 1
    LOCK_WAITED=$((LOCK_WAITED + 1))
done
LOCK_HELD=1
printf '%s %s\n' "$$" "$LOCK_TOKEN" > "$LOCK_DIR/pid"

DEBUG_KS="$OUT/debug.keystore"
LEGACY_KS="$ROOT/debug.keystore"
if [ -f "$LEGACY_KS" ] && [ ! -f "$DEBUG_KS" ]; then
    mkdir -p "$OUT"
    mv "$LEGACY_KS" "$DEBUG_KS"
    echo "  Migrated legacy debug.keystore -> build/debug.keystore (signing cert preserved)"
fi
if [ -d "$OUT" ]; then
    find "$OUT" -mindepth 1 -maxdepth 1 ! -name 'debug.keystore' -exec rm -rf {} +
fi
mkdir -p "$OUT/gen" "$OUT/r-classes" "$OUT/kt-classes" "$OUT/test-classes" "$OUT/dex" "$OUT/packdex-classes"
if [ -n "${PRE_PACKDEX_DIR:-}" ] && [ -f "$PRE_PACKDEX_DIR/PackDex.class" ]; then
    cp "$PRE_PACKDEX_DIR"/*.class "$OUT/packdex-classes/"
    rm -rf "$PRE_PACKDEX_DIR" 2>/dev/null || true
    PRE_PACKDEX_DIR=""
else
    "$JAVAC_BIN" -J-Dfile.encoding=UTF-8 -encoding UTF-8 -source 11 -target 11 -d "$OUT/packdex-classes" "$PACK_JAVA"
fi

cd "$ROOT"

echo "== 1. aapt2 compile =="
"$BT/aapt2" compile --dir "$ROOT/res" -o "$OUT/res.zip"

echo "== 2. aapt2 link =="
"$BT/aapt2" link -o "$OUT/app-unsigned.apk" -I "$ANDROID_JAR" \
    --manifest "$ROOT/AndroidManifest.xml" \
    -R "$OUT/res.zip" --java "$OUT/gen" \
    --min-sdk-version 26 --target-sdk-version 33 --auto-add-overlay

echo "== 3. javac (R.java) =="
R_LIST="build/r-sources.lst"
find build/gen -type f -name '*.java' | LC_ALL=C sort | sed 's/\\/\\\\/g; s/"/\\"/g; s/^/"/; s/$/"/' > "$R_LIST"
"$JAVAC_BIN" -J-Dfile.encoding=UTF-8 -encoding UTF-8 -source 11 -target 11 -nowarn \
    -classpath "$ANDROID_JAR" -d "build/r-classes" "@$R_LIST"

if [ "$SKIP_TESTS" -eq 1 ]; then
    echo "== 0. Kotlin unit tests (SKIPPED via --skip-tests) =="
else
    if [ ! -d "$ROOT/test" ]; then
        echo "Unit test directory missing: $ROOT/test" >&2
        exit 1
    fi
    echo "== 0. Kotlin unit tests (12 suites + PackDexTest + Web Remote, Ambient Home $VER_NAME) =="
    TEST_SUITES="
com.will.ambienthome.model.HomeLogicTest
com.will.ambienthome.model.HomeNavigationTest
com.will.ambienthome.model.AmbientFeaturesTest
com.will.ambienthome.data.LauncherStoreTest
com.will.ambienthome.data.DataServicesHardTest
com.will.ambienthome.data.DataAndRemoteTest
com.will.ambienthome.data.LanWebRemoteTest
com.will.ambienthome.data.WallpaperMediaTest
com.will.ambienthome.LanWebRemoteBackendTest
com.will.ambienthome.AppLifecycleHardTest
com.will.ambienthome.ui.UiGeometryHardTest
com.will.ambienthome.ui.UiRendererDialogsTest
"
    # Dynamic *Test.kt parity guard: every launcher/test/*Test.kt must be registered and executed
    DISCOVERED_FILES="$OUT/discovered-test-files.lst"
    DISCOVERED_SUITES="$OUT/discovered-suites.lst"
    REGISTERED_SUITES="$OUT/registered-suites.lst"
    BOM_UTF8="$(printf '\357\273\277')"
    find test -type f -name '*Test.kt' | LC_ALL=C sort > "$DISCOVERED_FILES"
    : > "$DISCOVERED_SUITES"
    while IFS= read -r tf; do
        [ -n "$tf" ] || continue
        _pkg="$(sed -n "1s/^${BOM_UTF8}//; s/^[[:space:]]*package[[:space:]]\\{1,\\}\\([A-Za-z0-9_.]*\\).*/\\1/p" "$tf" | head -n 1)"
        _cls="$(basename -- "$tf" .kt)"
        if [ -n "$_pkg" ]; then
            printf '%s.%s\n' "$_pkg" "$_cls" >> "$DISCOVERED_SUITES"
        else
            printf '%s\n' "$_cls" >> "$DISCOVERED_SUITES"
        fi
    done < "$DISCOVERED_FILES"
    LC_ALL=C sort -u "$DISCOVERED_SUITES" -o "$DISCOVERED_SUITES"
    printf '%s\n' "$TEST_SUITES" | sed '/^$/d' | LC_ALL=C sort -u > "$REGISTERED_SUITES"
    if ! cmp -s "$DISCOVERED_SUITES" "$REGISTERED_SUITES"; then
        echo "Test suite parity mismatch between test/*Test.kt and build.sh:" >&2
        diff -u "$REGISTERED_SUITES" "$DISCOVERED_SUITES" >&2 || true
        exit 1
    fi

    TEST_LIST="build/test-sources.lst"
    {
        find src/com/will/ambienthome/model -type f -name '*.kt' | LC_ALL=C sort
        # Full 15/15 data/ coverage (including WallpaperRepository.kt & WallpaperController.kt)
        find src/com/will/ambienthome/data -type f -name '*.kt' | LC_ALL=C sort
        # Full root app-shell coverage (AppLifecyclePolicy.kt, LanWebRemoteBackend.kt, LanWebRemoteService.kt,
        # MainActivity.kt, MainFeatureCoordinator.kt, MainSystemObservers.kt, SettingsActivity.kt, SettingsExtraHelper.kt)
        find src/com/will/ambienthome -maxdepth 1 -type f -name '*.kt' | LC_ALL=C sort
        find src/com/will/ambienthome/ui -type f -name '*.kt' | LC_ALL=C sort
        find test -type f -name '*.kt' | LC_ALL=C sort
    } | sed 's/\\/\\\\/g; s/"/\\"/g; s/^/"/; s/$/"/' > "$TEST_LIST"
    "$JAVA_BIN" -XX:ActiveProcessorCount=4 -Dfile.encoding=UTF-8 -Xmx1024m -cp "$KT/lib/kotlin-compiler.jar" \
        org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
        -no-stdlib -jvm-target 11 -classpath "$ANDROID_JAR:$KT/lib/kotlin-stdlib.jar:build/r-classes" \
        -d "build/test-classes" "@$TEST_LIST"
    for suite in $TEST_SUITES; do
        if [ "$suite" = "com.will.ambienthome.AppLifecycleHardTest" ]; then
            "$JAVA_BIN" -XX:ActiveProcessorCount=4 -Dfile.encoding=UTF-8 -Dambient.requireAppShellClasses=true -cp "$OUT/test-classes:$KT/lib/kotlin-stdlib.jar:$ANDROID_JAR:$OUT/r-classes" "$suite"
        else
            "$JAVA_BIN" -XX:ActiveProcessorCount=4 -Dfile.encoding=UTF-8 -cp "$OUT/test-classes:$KT/lib/kotlin-stdlib.jar:$ANDROID_JAR:$OUT/r-classes" "$suite"
        fi
    done

    if [ ! -f "$ROOT/test/PackDexTest.java" ]; then
        echo "Required PackDexTest.java missing: $ROOT/test/PackDexTest.java" >&2
        exit 1
    fi
    echo "== 0a. PackDex deterministic & verification unit tests (PackDexTest.java) =="
    mkdir -p "$OUT/packdex-test-classes"
    "$JAVAC_BIN" -J-Dfile.encoding=UTF-8 -encoding UTF-8 -source 11 -target 11 -d "$OUT/packdex-test-classes" "$ROOT/test/PackDexTest.java"
    "$JAVA_BIN" -XX:ActiveProcessorCount=4 -Dfile.encoding=UTF-8 -cp "$OUT/packdex-test-classes" PackDexTest "$PACK_JAVA"

    if [ ! -f "$ROOT/test/web_remote_test.mjs" ]; then
        echo "Required web_remote_test.mjs missing: $ROOT/test/web_remote_test.mjs" >&2
        exit 1
    fi
    if command -v node >/dev/null 2>&1; then
        echo "== 0b. Web Remote JS/PWA tests (node test/web_remote_test.mjs) =="
        node "$ROOT/test/web_remote_test.mjs"
    elif [ "${AMBIENT_ALLOW_NO_NODE:-0}" = "1" ] && [ "${AMBIENT_REQUIRE_NODE:-0}" != "1" ]; then
        echo "== 0b. Web Remote JS/PWA tests (SKIPPED: AMBIENT_ALLOW_NO_NODE=1 and node not in PATH) =="
    else
        echo "node binary not found in PATH for web_remote_test.mjs (install Node.js or set AMBIENT_ALLOW_NO_NODE=1)" >&2
        exit 1
    fi
fi

echo "== 4. kotlinc (Kotlin 2.1.10 -> JVM 11) =="
KT_LIST="build/kt-sources.lst"
find src -type f -name '*.kt' | LC_ALL=C sort | sed 's/\\/\\\\/g; s/"/\\"/g; s/^/"/; s/$/"/' > "$KT_LIST"
"$JAVA_BIN" -XX:ActiveProcessorCount=4 -Dfile.encoding=UTF-8 -Xmx1024m -cp "$KT/lib/kotlin-compiler.jar" \
    org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -no-stdlib -jvm-target 11 -classpath "$ANDROID_JAR:$KT/lib/kotlin-stdlib.jar:build/r-classes" \
    -d "build/kt-classes" "@$KT_LIST"

echo "== 5. jar + R8 shrinking (kotlin-stdlib -> lean DEX) =="
"$JAR_BIN" -J-Dfile.encoding=UTF-8 --create --file "$OUT/app-classes.jar" -C "$OUT/r-classes" . -C "$OUT/kt-classes" .
"$JAVA_BIN" -XX:ActiveProcessorCount=4 -Dfile.encoding=UTF-8 -Xmx1024m -cp "$BT/lib/d8.jar" com.android.tools.r8.R8 \
    --release --min-api 26 --lib "$ANDROID_JAR" --pg-conf "$ROOT/proguard-rules.pro" \
    --pg-map-output "$OUT/dex/r8-mapping.txt" \
    --output "$OUT/dex" "$OUT/app-classes.jar" "$KT/lib/kotlin-stdlib.jar"
EXTRA_DEX="$(find "$OUT/dex" -maxdepth 1 -type f -name 'classes*.dex' ! -name 'classes.dex' | LC_ALL=C sort)"
if [ -f "$OUT/dex/classes2.dex" ] || [ -n "$EXTRA_DEX" ]; then
    echo "Multidex emitted (${EXTRA_DEX:-classes2.dex} detected); single-DEX invariant violated" >&2
    exit 1
fi
if [ ! -f "$OUT/dex/classes.dex" ]; then
    echo "R8 did not emit classes.dex" >&2
    exit 1
fi
DEX_BYTES="$(wc -c < "$OUT/dex/classes.dex" | tr -d ' ')"
echo "  classes.dex (R8-shrunk Kotlin): $DEX_BYTES bytes"

echo "== 6. pack classes.dex (STORED) + META-INF/THIRD_PARTY_NOTICES.txt deterministically =="
run_packdex "$OUT/app-unsigned.apk" "$OUT/dex/classes.dex" "$OUT/app-packed.apk" --notice "$NOTICES_FILE"

echo "== 7. zipalign (-f -p 4) =="
"$BT/zipalign" -f -p 4 "$OUT/app-packed.apk" "$OUT/aligned.apk"

STAGED="$OUT/signed.apk"
if [ "$UNSIGNED" -eq 1 ]; then
    echo "== 8. unsigned reproducible mode (--unsigned: skipping apksigner) =="
    STAGED="$OUT/aligned.apk"
else
    echo "== 8. sign into staged build/signed.apk (apksigner v2+v3, v1/v4 off) =="
    rm -f "$STAGED" "$STAGED.idsig"
    if [ "$USE_RELEASE_KS" -eq 1 ]; then
        if [ -n "${AMBIENT_KEY_PASS:-}" ]; then
            KEY_PASS_ARG="env:AMBIENT_KEY_PASS"
        else
            KEY_PASS_ARG="env:AMBIENT_KEYSTORE_PASS"
        fi
        run_apksigner sign --v1-signing-enabled false --v4-signing-enabled false --ks "$RELEASE_KS" \
            --ks-pass env:AMBIENT_KEYSTORE_PASS --key-pass "$KEY_PASS_ARG" \
            --ks-key-alias "$AMBIENT_KEY_ALIAS" --out "$STAGED" "$OUT/aligned.apk"
        echo "  Signed with RELEASE keystore (alias: $AMBIENT_KEY_ALIAS)"
    else
        NEED_DEBUG_KS=1
        if [ -f "$DEBUG_KS" ] && [ -s "$DEBUG_KS" ]; then
            if "$KEYTOOL_BIN" -J-Dfile.encoding=UTF-8 -list -keystore "$DEBUG_KS" -storepass android -alias androiddebugkey >/dev/null 2>&1; then
                NEED_DEBUG_KS=0
            fi
        fi
        if [ "$NEED_DEBUG_KS" -eq 1 ]; then
            if [ -f "$DEBUG_KS" ]; then
                echo "  Regenerating empty/corrupt build/debug.keystore atomically (umask 077)"
            fi
            KS_TMP="$DEBUG_KS.tmp.$$"
            rm -f "$KS_TMP"
            if ! KT_ERR="$( ( umask 077 && "$KEYTOOL_BIN" -J-Dfile.encoding=UTF-8 -genkeypair -keystore "$KS_TMP" -alias androiddebugkey \
                -storepass android -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
                -dname "CN=Android Debug,O=Android,C=US" ) 2>&1 )"; then
                echo "keytool failed: $KT_ERR" >&2
                exit 1
            fi
            mv -f "$KS_TMP" "$DEBUG_KS"
            KS_TMP=""
        fi
        run_apksigner sign --v1-signing-enabled false --v4-signing-enabled false --ks "$DEBUG_KS" \
            --ks-pass pass:android --key-pass pass:android \
            --ks-key-alias androiddebugkey --out "$STAGED" "$OUT/aligned.apk"
        echo "  Signed with DEBUG keystore (set AMBIENT_KEYSTORE_* for release signing)"
    fi
fi

echo "== 9. verify staged APK before publishing (apksigner + zipalign + PackDex --verify + SHA-256) =="
if [ "$UNSIGNED" -eq 0 ]; then
    if ! run_apksigner verify --verbose --print-certs "$STAGED" > "$OUT/apksigner.log" 2>&1; then
        cat "$OUT/apksigner.log" >&2
        exit 1
    fi
    grep -E 'Verifies|Verified using|Signer #1 certificate DN|Signer #1 certificate SHA-256' "$OUT/apksigner.log" || true
fi

if ! "$BT/zipalign" -c -v -p 4 "$STAGED" > "$OUT/zipalign.log" 2>&1; then
    cat "$OUT/zipalign.log" >&2
    exit 1
fi
# Anchored entry match so decoy names like foo_classes.dex never satisfy the alignment check
DEX_ZA_LINE="$(grep -E '^[[:space:]]*[0-9]+[[:space:]]+classes\.dex[[:space:]]+\(' "$OUT/zipalign.log" || true)"
echo "  zipalign: $DEX_ZA_LINE"
if [ "$(printf '%s\n' "$DEX_ZA_LINE" | sed '/^$/d' | wc -l | tr -d ' ')" != "1" ]; then
    echo "classes.dex missing or duplicated in zipalign: $DEX_ZA_LINE" >&2
    exit 1
fi
case "$DEX_ZA_LINE" in
    *"(OK)"*) ;;
    *) echo "classes.dex not aligned in zipalign: $DEX_ZA_LINE" >&2; exit 1 ;;
esac
case "$DEX_ZA_LINE" in
    *compressed*) echo "classes.dex is compressed in zipalign: $DEX_ZA_LINE" >&2; exit 1 ;;
esac
ARSC_ZA_LINE="$(grep -E '^[[:space:]]*[0-9]+[[:space:]]+resources\.arsc[[:space:]]+\(' "$OUT/zipalign.log" || true)"
echo "  zipalign: $ARSC_ZA_LINE"
if [ "$(printf '%s\n' "$ARSC_ZA_LINE" | sed '/^$/d' | wc -l | tr -d ' ')" != "1" ]; then
    echo "resources.arsc missing or duplicated in zipalign: $ARSC_ZA_LINE" >&2
    exit 1
fi
case "$ARSC_ZA_LINE" in
    *"(OK)"*) ;;
    *) echo "resources.arsc not aligned in zipalign: $ARSC_ZA_LINE" >&2; exit 1 ;;
esac
case "$ARSC_ZA_LINE" in
    *compressed*) echo "resources.arsc is compressed in zipalign: $ARSC_ZA_LINE" >&2; exit 1 ;;
esac

run_packdex --verify --require-notice "$STAGED"

if [ "$UNSIGNED" -eq 1 ]; then
    FINAL="$ROOT/AmbientHome-unsigned.apk"
    VER_APK_NAME="AmbientHome-$VER_NAME-unsigned.apk"
else
    FINAL="$ROOT/AmbientHome.apk"
    VER_APK_NAME="AmbientHome-$VER_NAME.apk"
fi
if [ ! -f "$STAGED" ] || [ ! -s "$STAGED" ]; then
    echo "Staged APK missing or empty before SHA-256 hashing: $STAGED" >&2
    exit 1
fi
RAW_SHA_OUT=""
if command -v sha256sum >/dev/null 2>&1; then
    if ! RAW_SHA_OUT="$(sha256sum < "$STAGED")"; then
        echo "sha256sum failed on staged APK: $STAGED" >&2
        exit 1
    fi
elif command -v shasum >/dev/null 2>&1; then
    if ! RAW_SHA_OUT="$(shasum -a 256 < "$STAGED")"; then
        echo "shasum -a 256 failed on staged APK: $STAGED" >&2
        exit 1
    fi
else
    SHA_CLASSES="$OUT/sha256-classes"
    SHA_JAVA="$OUT/Sha256File.java"
    mkdir -p "$SHA_CLASSES"
    cat <<'EOF' > "$SHA_JAVA"
import java.nio.file.*;
import java.security.*;

public class Sha256File {
    public static void main(String[] args) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(Files.readAllBytes(Paths.get(args[0])));
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(String.format("%02x", b));
        System.out.println(sb.toString());
    }
}
EOF
    "$JAVAC_BIN" -J-Dfile.encoding=UTF-8 -encoding UTF-8 -source 11 -target 11 -d "$SHA_CLASSES" "$SHA_JAVA"
    if ! RAW_SHA_OUT="$("$JAVA_BIN" -XX:ActiveProcessorCount=4 -Dfile.encoding=UTF-8 -cp "$SHA_CLASSES" Sha256File "$STAGED")"; then
        echo "Sha256File failed on staged APK: $STAGED" >&2
        exit 1
    fi
fi
APK_SHA256="$(printf '%s\n' "$RAW_SHA_OUT" | awk 'NR==1 {print tolower($1)}')"
if ! printf '%s\n' "$APK_SHA256" | grep -Eq '^[0-9a-f]{64}$'; then
    echo "Invalid SHA-256 digest computed for staged APK ('$APK_SHA256' from '$RAW_SHA_OUT')" >&2
    exit 1
fi

rm -f "$FINAL.idsig"
FINAL_TMP="$FINAL.tmp.$$"
VER_TMP="$OUT/$VER_APK_NAME.tmp.$$"
SHA_FILE="$OUT/$VER_APK_NAME.sha256"
SHA_TMP="$SHA_FILE.tmp.$$"
cp "$STAGED" "$FINAL_TMP"
cp "$STAGED" "$VER_TMP"
printf '%s  %s\n' "$APK_SHA256" "$VER_APK_NAME" > "$SHA_TMP"
fsync_file "$FINAL_TMP"
fsync_file "$VER_TMP"
fsync_file "$SHA_TMP"
mv -f "$FINAL_TMP" "$FINAL"
FINAL_TMP=""
mv -f "$VER_TMP" "$OUT/$VER_APK_NAME"
VER_TMP=""
mv -f "$SHA_TMP" "$SHA_FILE"
SHA_TMP=""
echo "  SHA-256: $APK_SHA256 -> $SHA_FILE"

APK_BYTES="$(wc -c < "$FINAL" | tr -d ' ')"
echo "OK: $FINAL ($APK_BYTES bytes, DEX $DEX_BYTES bytes)"
