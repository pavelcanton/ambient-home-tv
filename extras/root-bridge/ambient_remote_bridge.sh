#!/system/bin/sh
# ambient_remote_bridge.sh — root remote bridge daemon for AmbientHome (HK1 RBOX K8 / Android TV).
# Launched by native init service /system/etc/init/ambient_remote_bridge.rc (u:r:su:s0).
# Blocks on AmbientHome's private 0600 FIFO (0.0% idle CPU) and executes ONLY
# strictly allowlisted, shell-expansion-free commands. Never uses eval or /data/local/tmp.

export LC_ALL=C

if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ]; then
  APP_DIR="${REMOTE_BRIDGE_APP_DIR:-/data/data/com.will.ambienthome}"
  FIFO="${REMOTE_BRIDGE_FIFO:-$APP_DIR/files/remote.fifo}"
  LOG="${REMOTE_BRIDGE_LOG:-/data/adb/ambient-remote-bridge.log}"
  STAGE_DIR="${BRIDGE_STAGE_DIR:-/data/adb/.bridge_stage}"
  VOLATILE_STAGE_DIR="${BRIDGE_VOLATILE_STAGE_DIR:-$STAGE_DIR}"
  BOOT_ID_FILE="${REMOTE_BRIDGE_BOOT_ID_FILE:-/proc/sys/kernel/random/boot_id}"
  PACKAGES_LIST="${REMOTE_BRIDGE_PACKAGES_LIST:-/data/system/packages.list}"
  IDLE_CHECK_SEC="${REMOTE_BRIDGE_IDLE_CHECK_SEC:-30}"
  CMD_TIMEOUT_SEC="${REMOTE_BRIDGE_CMD_TIMEOUT_SEC:-10}"
  SCREENSHOT_TIMEOUT_SEC="${REMOTE_BRIDGE_SCREENSHOT_TIMEOUT_SEC:-5}"
  SCREENSHOT_COOLDOWN_SEC="${REMOTE_BRIDGE_SCREENSHOT_COOLDOWN_SEC:-2}"
  HEALTH_COOLDOWN_SEC="${REMOTE_BRIDGE_HEALTH_COOLDOWN_SEC:-2}"
  TRIM_COOLDOWN_SEC="${REMOTE_BRIDGE_TRIM_COOLDOWN_SEC:-30}"
  REBOOT_COOLDOWN_SEC="${REMOTE_BRIDGE_REBOOT_COOLDOWN_SEC:-60}"
else
  APP_DIR="/data/data/com.will.ambienthome"
  FIFO="/data/data/com.will.ambienthome/files/remote.fifo"
  LOG="/data/adb/ambient-remote-bridge.log"
  STAGE_DIR="/data/adb/.bridge_stage"
  VOLATILE_STAGE_DIR="/dev/.bridge_stage"
  BOOT_ID_FILE="/proc/sys/kernel/random/boot_id"
  PACKAGES_LIST="/data/system/packages.list"
  IDLE_CHECK_SEC=30
  CMD_TIMEOUT_SEC=10
  SCREENSHOT_TIMEOUT_SEC=5
  SCREENSHOT_COOLDOWN_SEC=2
  HEALTH_COOLDOWN_SEC=2
  TRIM_COOLDOWN_SEC=30
  REBOOT_COOLDOWN_SEC=60
fi
case "$IDLE_CHECK_SEC" in
  ''|0*|*[!0-9]*) IDLE_CHECK_SEC=30 ;;
esac
case "$CMD_TIMEOUT_SEC" in
  ''|0*|*[!0-9]*) CMD_TIMEOUT_SEC=10 ;;
esac
if [ "${#CMD_TIMEOUT_SEC}" -gt 3 ] || [ "$CMD_TIMEOUT_SEC" -gt 300 ]; then
  CMD_TIMEOUT_SEC=10
fi
case "$SCREENSHOT_TIMEOUT_SEC" in
  ''|0*|*[!0-9]*) SCREENSHOT_TIMEOUT_SEC=5 ;;
esac
if [ "${#SCREENSHOT_TIMEOUT_SEC}" -gt 2 ] || [ "$SCREENSHOT_TIMEOUT_SEC" -gt 6 ]; then
  SCREENSHOT_TIMEOUT_SEC=5
fi
case "$SCREENSHOT_COOLDOWN_SEC" in
  ''|*[!0-9]*|0[0-9]*) SCREENSHOT_COOLDOWN_SEC=2 ;;
esac
case "$HEALTH_COOLDOWN_SEC" in
  ''|*[!0-9]*|0[0-9]*) HEALTH_COOLDOWN_SEC=2 ;;
esac
case "$TRIM_COOLDOWN_SEC" in
  ''|*[!0-9]*|0[0-9]*) TRIM_COOLDOWN_SEC=30 ;;
esac
case "$REBOOT_COOLDOWN_SEC" in
  ''|*[!0-9]*|0[0-9]*) REBOOT_COOLDOWN_SEC=60 ;;
esac

FIFO_MAX_LINE_BYTES=256
LAST_SCREENSHOT_TS=-1
LAST_SHOT_DEBOUNCE_ERR_TS=-1
LAST_HEALTH_TS=-1
LAST_TRIM_TS=-1
LAST_REBOOT_TS=-1
ACTIVE_BRIDGE_LOCK=""
ACTIVE_BRIDGE_LOCK_INO=""
ACTIVE_BRIDGE_REAP=""
ACTIVE_BRIDGE_REAP_INO=""
ACTIVE_BRIDGE_GC=""
ACTIVE_BRIDGE_GC_INO=""
ACTIVE_BRIDGE_TRASH=""
ACTIVE_SLEEP_PID=""
ACTIVE_READ_PID=""
ACTIVE_CMD_PID=""
ACTIVE_PROBE_PID=""
ACTIVE_VOL_STAGE=""
BRIDGE_LOCK_HELD=0
_BRIDGE_UMASK_077=0
_BRIDGE_SDK_CACHE=""
_HAS_READ_D_NUL=0
_FD3_OPEN_ID=""
_FD3_OPEN_META=""
_MV_PROBED_PATH=""
_MV_PROBED_BIN=""
_MV_HAS_T=""
_TIMEOUT_PROBED_PATH=""
_TIMEOUT_PROBED_BIN=""
_TIMEOUT_HAS_K=""
_BRIDGE_UID=""
_HAS_STAGE_OPEN_FIFO=0
_PASTE_SEQ=0
_BOOT_ID_CACHE=""
_BOOT_ID_FILE_CACHED=""
_lo_pid=""
_lo_boot=""
_bl_gc_stale=0
_bl_gc_ino=""
_cb_now=0
_ha_invalid=0
_ha_unsupported=0
_rev_out=""

CR=$(printf '\r')
TAB=$(printf '\t')
SOH=$(printf '\001')
NL='
'

now_ts() {
  date '+%F %T' 3<&- 3>&- </dev/null 2>/dev/null
}

_split_parent_dir() {
  _spd_p="$1"
  while [ "${#_spd_p}" -gt 1 ]; do
    case "$_spd_p" in
      */) _spd_p=${_spd_p%/} ;;
      *) break ;;
    esac
  done
  case "$_spd_p" in
    */*)
      _spd_out=${_spd_p%/*}
      while [ "${#_spd_out}" -gt 1 ]; do
        case "$_spd_out" in
          */) _spd_out=${_spd_out%/} ;;
          *) break ;;
        esac
      done
      [ -n "$_spd_out" ] || _spd_out="/"
      ;;
    *) _spd_out="." ;;
  esac
}

_ensure_private_root_dir() {
  _es_dir="$1"
  while [ "${#_es_dir}" -gt 1 ]; do
    case "$_es_dir" in
      */) _es_dir=${_es_dir%/} ;;
      *) break ;;
    esac
  done
  _split_parent_dir "$_es_dir"
  _es_parent="$_spd_out"
  if [ -L "$_es_parent" ] || [ -L "$_es_dir" ]; then
    return 1
  fi
  if [ -e "$_es_dir" ] && [ ! -d "$_es_dir" ]; then
    return 1
  fi
  _es_check_uid=0
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" != "1" ] || [ "${REMOTE_BRIDGE_ENFORCE_STAGE_UID0:-0}" = "1" ]; then
    _es_check_uid=1
  fi
  if [ -d "$_es_dir" ] && [ "$_es_check_uid" -eq 1 ]; then
    _es_pre=$(stat -c '%u:%a' "$_es_dir" 3<&- 3>&- </dev/null 2>/dev/null)
    case "$_es_pre" in
      *:*) _es_puid=${_es_pre%%:*} ;;
      *) return 1 ;;
    esac
    case "$_es_puid" in ''|*[!0-9]*) return 1 ;; esac
    [ "$_es_puid" -eq 0 ] || return 1
  fi
  if [ ! -d "$_es_dir" ]; then
    (umask 077; mkdir -p "$_es_dir") 3<&- 3>&- </dev/null 2>/dev/null || return 1
  fi
  [ -d "$_es_dir" ] && [ ! -L "$_es_dir" ] || return 1
  if [ "$_es_check_uid" -eq 1 ]; then
    _es_meta=$(stat -c '%u:%a' "$_es_dir" 3<&- 3>&- </dev/null 2>/dev/null)
    case "$_es_meta" in
      *:*) _es_uid=${_es_meta%%:*}; _es_mode=${_es_meta#*:} ;;
      *) return 1 ;;
    esac
    case "$_es_uid" in ''|*[!0-9]*) return 1 ;; esac
    case "$_es_mode" in ''|*[!0-7]*) return 1 ;; esac
    [ "$_es_uid" -eq 0 ] || return 1
  fi
  chmod 700 "$_es_dir" 3<&- 3>&- 2>/dev/null || return 1
  if is_dir_world_writable "$_es_dir"; then
    return 1
  fi
  return 0
}

ensure_stage_dir() {
  _ensure_private_root_dir "$STAGE_DIR"
}

ensure_volatile_stage_dir() {
  _evs_cand="${VOLATILE_STAGE_DIR:-}"
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -z "${BRIDGE_VOLATILE_STAGE_DIR:-}" ]; then
    _evs_cand="$STAGE_DIR"
  fi
  if [ -n "$_evs_cand" ] && [ "$_evs_cand" != "$STAGE_DIR" ] && _ensure_private_root_dir "$_evs_cand"; then
    ACTIVE_VOL_STAGE="$_evs_cand"
    return 0
  fi
  ensure_stage_dir || return 1
  ACTIVE_VOL_STAGE="$STAGE_DIR"
  return 0
}

_no_symlink_ancestors() {
  _nsa_p="$1"
  while [ "${#_nsa_p}" -gt 1 ]; do
    case "$_nsa_p" in
      */) _nsa_p=${_nsa_p%/} ;;
      *) break ;;
    esac
  done
  while [ -n "$_nsa_p" ] && [ "$_nsa_p" != "/" ] && [ "$_nsa_p" != "." ]; do
    [ -L "$_nsa_p" ] && return 1
    case "$_nsa_p" in
      */*) _nsa_next=${_nsa_p%/*}; [ -n "$_nsa_next" ] || _nsa_next="/" ;;
      *) break ;;
    esac
    [ "$_nsa_next" = "$_nsa_p" ] && break
    _nsa_p="$_nsa_next"
  done
  return 0
}

_read_boot_id_var() {
  _rbi_f="$BOOT_ID_FILE"
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -n "${REMOTE_BRIDGE_BOOT_ID_FILE:-}" ]; then
    _rbi_f="$REMOTE_BRIDGE_BOOT_ID_FILE"
  fi
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" != "1" ] && [ -n "${_BOOT_ID_CACHE:-}" ] && [ "$_rbi_f" = "${_BOOT_ID_FILE_CACHED:-}" ]; then
    return 0
  fi
  _rbi_v=""
  if [ -r "$_rbi_f" ] && [ ! -d "$_rbi_f" ]; then
    IFS= read -r _rbi_v < "$_rbi_f" 2>/dev/null || true
    _rbi_v=${_rbi_v%"$CR"}
    _rbi_v=${_rbi_v%%' '*}
    _rbi_v=${_rbi_v%%"$TAB"*}
  fi
  case "$_rbi_v" in ''|*[!0-9a-fA-F-]*) _rbi_v="unknown" ;; esac
  _BOOT_ID_CACHE="$_rbi_v"
  _BOOT_ID_FILE_CACHED="$_rbi_f"
}

_read_uptime_var() {
  _bu=""
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -n "${REMOTE_BRIDGE_CLOCK_CMD:-}" ]; then
    _bu=$("$REMOTE_BRIDGE_CLOCK_CMD" 3<&- 3>&- </dev/null 2>/dev/null)
  elif [ -r /proc/uptime ]; then
    read -r _bu _ < /proc/uptime 2>/dev/null || true
  fi
  _bu=${_bu%%.*}
  case "$_bu" in
    ''|*[!0-9]*|0[0-9]*) _bu=0 ;;
  esac
  if [ "${#_bu}" -gt 9 ]; then
    _bu=0
  fi
}

get_bridge_uptime_sec() {
  _read_uptime_var
  printf '%s\n' "$_bu"
}

check_bridge_cooldown() {
  _cb_name="$1"
  _cb_last="$2"
  _cb_cd="$3"
  _cb_now=0
  if [ "${_cb_cd:-0}" -le 0 ]; then
    return 0
  fi
  _read_uptime_var
  _cb_now="$_bu"
  if [ "${_cb_now:-0}" -le 0 ]; then
    if [ "$_cb_last" -ge 0 ]; then
      log_bridge "DEBOUNCE $_cb_name (clock unavailable)"
      return 1
    fi
    return 0
  fi
  if [ "$_cb_last" -ge 0 ]; then
    if [ "$_cb_now" -lt "$_cb_last" ] || [ $((_cb_now - _cb_last)) -lt "$_cb_cd" ]; then
      log_bridge "DEBOUNCE $_cb_name"
      return 1
    fi
  fi
  return 0
}

rotate_bridge_log() {
  if [ -L "$LOG" ] || [ -d "$LOG" ]; then
    return 1
  fi
  _split_parent_dir "$LOG"
  if [ -L "$_spd_out" ]; then
    return 1
  fi
  [ -f "$LOG" ] || return 0
  _rb_lines=0
  while IFS= read -r _; do
    _rb_lines=$((_rb_lines + 1))
    [ "$_rb_lines" -gt 200 ] && break
  done < "$LOG" 2>/dev/null || _rb_lines=0
  if [ "$_rb_lines" -gt 200 ]; then
    ensure_stage_dir || return 1
    _rb_tmp="$STAGE_DIR/.bridge_log.$$.tmp"
    rm -f "$_rb_tmp" 3<&- 3>&- 2>/dev/null
    if [ -e "$_rb_tmp" ] || [ -L "$_rb_tmp" ]; then
      return 1
    fi
    if (set -C; umask 077; tail -n 100 "$LOG" > "$_rb_tmp") 3<&- 3>&- </dev/null 2>/dev/null && \
       chmod 600 "$_rb_tmp" 3<&- 3>&- 2>/dev/null && \
       [ ! -L "$LOG" ] && [ ! -d "$LOG" ] && \
       move_staged_atomic "LOG_ROTATE" 1 "$_rb_tmp" "$LOG" 1; then
      return 0
    fi
    rm -f "$_rb_tmp" 3<&- 3>&- 2>/dev/null
    return 1
  fi
  return 0
}

log_bridge() {
  if [ -L "$LOG" ] || [ -d "$LOG" ]; then
    return 1
  fi
  _split_parent_dir "$LOG"
  _lb_dir="$_spd_out"
  if [ -L "$_lb_dir" ] || { [ -e "$_lb_dir" ] && [ ! -d "$_lb_dir" ]; }; then
    return 1
  fi
  if [ ! -d "$_lb_dir" ]; then
    (umask 077; mkdir -p "$_lb_dir") 3<&- 3>&- </dev/null 2>/dev/null || return 1
  fi
  [ -d "$_lb_dir" ] && [ ! -L "$_lb_dir" ] || return 1
  if [ "${BRIDGE_LOCK_HELD:-0}" -ne 1 ] && [ -f "$LOG" ]; then
    _lb_pre=0
    while IFS= read -r _; do
      _lb_pre=$((_lb_pre + 1))
      [ "$_lb_pre" -ge 200 ] && break
    done < "$LOG" 2>/dev/null || _lb_pre=0
    [ "$_lb_pre" -ge 200 ] && return 0
  fi
  _lb_ts=$(now_ts)
  if [ "${_BRIDGE_UMASK_077:-0}" -eq 1 ]; then
    printf '%s %s\n' "$_lb_ts" "$1" >> "$LOG" 3<&- 3>&- 2>/dev/null || return 1
  else
    (umask 077; printf '%s %s\n' "$_lb_ts" "$1" >> "$LOG") 3<&- 3>&- </dev/null 2>/dev/null || return 1
  fi
  if [ "${BRIDGE_LOCK_HELD:-0}" -eq 1 ]; then
    rotate_bridge_log 3<&- 3>&- </dev/null || true
  fi
}

_is_proc_zombie() {
  [ -r "/proc/$1/stat" ] || return 1
  _pz_st=""
  IFS= read -r _pz_st < "/proc/$1/stat" 2>/dev/null || return 1
  _pz_after=${_pz_st##*') '}
  case "$_pz_after" in Z*) return 0 ;; esac
  return 1
}

_proc_pid_ppid_start() {
  _pps_ppid=""
  _pps_start=""
  [ -r "/proc/$1/stat" ] || return 1
  _pps_st=""
  IFS= read -r _pps_st < "/proc/$1/stat" 2>/dev/null || return 1
  _pps_after=${_pps_st##*') '}
  _pps_rem=${_pps_after#*' '}
  _pps_ppid=${_pps_rem%%' '*}
  case "$_pps_ppid" in ''|*[!0-9]*) _pps_ppid=""; return 1 ;; esac
  # Field 22 (starttime) is token 20 after ') ' (token 1=state, 2=ppid, ..., 20=starttime)
  _pps_i=1
  _pps_t="$_pps_after"
  while [ "$_pps_i" -lt 20 ]; do
    case "$_pps_t" in
      *' '*) _pps_t=${_pps_t#*' '} ;;
      *) _pps_t=""; break ;;
    esac
    _pps_i=$((_pps_i + 1))
  done
  _pps_start=${_pps_t%%' '*}
  case "$_pps_start" in ''|*[!0-9]*) _pps_start="" ;; esac
  return 0
}

_collect_proc_tree() {
  _cpt_root="$1"
  _cpt_out=""
  [ -d "/proc/$$" ] || return 0
  _cpt_kids=""
  for _cpt_sf in /proc/[0-9]*/stat; do
    [ -r "$_cpt_sf" ] || continue
    _cpt_p=${_cpt_sf#/proc/}
    _cpt_p=${_cpt_p%/stat}
    if [ "$_cpt_p" = "$$" ] || [ "$_cpt_p" = "$_cpt_root" ]; then continue; fi
    _proc_pid_ppid_start "$_cpt_p" || continue
    if [ "$_pps_ppid" = "$_cpt_root" ]; then
      _cpt_kids="${_cpt_kids} ${_cpt_p}:${_pps_start}"
    fi
  done
  _cpt_gkids=""
  if [ -n "$_cpt_kids" ]; then
    for _cpt_sf in /proc/[0-9]*/stat; do
      [ -r "$_cpt_sf" ] || continue
      _cpt_p=${_cpt_sf#/proc/}
      _cpt_p=${_cpt_p%/stat}
      if [ "$_cpt_p" = "$$" ] || [ "$_cpt_p" = "$_cpt_root" ]; then continue; fi
      _proc_pid_ppid_start "$_cpt_p" || continue
      case " $_cpt_kids " in
        *" ${_pps_ppid}:"*) _cpt_gkids="${_cpt_gkids} ${_cpt_p}:${_pps_start}" ;;
      esac
    done
  fi
  _cpt_out="${_cpt_gkids}${_cpt_kids}"
}

_kill_pid_with_escalation() {
  _kp_pid="$1"
  case "$_kp_pid" in ''|0*|*[!0-9]*) return 0 ;; esac
  [ "$_kp_pid" != "$$" ] || return 0
  if ! kill -0 "$_kp_pid" 2>/dev/null; then
    wait "$_kp_pid" 2>/dev/null || true
    return 0
  fi
  _kp_root_start=""
  if _proc_pid_ppid_start "$_kp_pid"; then
    _kp_root_start="$_pps_start"
  fi
  _collect_proc_tree "$_kp_pid"
  _kp_pre="$_cpt_out"
  kill -TERM "$_kp_pid" 2>/dev/null || true
  for _kp_ent in $_kp_pre; do
    _kp_cp=${_kp_ent%%:*}
    _kp_cs=${_kp_ent#*:}
    if [ -n "$_kp_cs" ] && _proc_pid_ppid_start "$_kp_cp" && [ "$_pps_start" = "$_kp_cs" ]; then
      kill -TERM "$_kp_cp" 2>/dev/null || true
    fi
  done
  _kp_i=0
  while [ "$_kp_i" -lt 6 ]; do
    _kp_any=0
    if kill -0 "$_kp_pid" 2>/dev/null && ! _is_proc_zombie "$_kp_pid"; then
      _kp_any=1
    else
      for _kp_ent in $_kp_pre; do
        _kp_cp=${_kp_ent%%:*}
        _kp_cs=${_kp_ent#*:}
        if kill -0 "$_kp_cp" 2>/dev/null && ! _is_proc_zombie "$_kp_cp" && [ -n "$_kp_cs" ] && _proc_pid_ppid_start "$_kp_cp" && [ "$_pps_start" = "$_kp_cs" ]; then
          _kp_any=1
          break
        fi
      done
    fi
    [ "$_kp_any" -eq 0 ] && break
    sleep 0.1 3<&- 3>&- 2>/dev/null || { _kp_i=6; break; }
    _kp_i=$((_kp_i + 1))
  done
  if kill -0 "$_kp_pid" 2>/dev/null; then
    _collect_proc_tree "$_kp_pid"
    for _kp_ent in $_cpt_out; do
      _kp_cp=${_kp_ent%%:*}
      _kp_cs=${_kp_ent#*:}
      if [ -z "$_kp_cs" ] || { _proc_pid_ppid_start "$_kp_cp" && [ "$_pps_start" = "$_kp_cs" ]; }; then
        kill -KILL "$_kp_cp" 2>/dev/null || true
      fi
    done
    if [ -z "$_kp_root_start" ] || { _proc_pid_ppid_start "$_kp_pid" && [ "$_pps_start" = "$_kp_root_start" ]; }; then
      kill -KILL "$_kp_pid" 2>/dev/null || true
    fi
  fi
  for _kp_ent in $_kp_pre; do
    _kp_cp=${_kp_ent%%:*}
    _kp_cs=${_kp_ent#*:}
    if kill -0 "$_kp_cp" 2>/dev/null && [ -n "$_kp_cs" ] && _proc_pid_ppid_start "$_kp_cp" && [ "$_pps_start" = "$_kp_cs" ]; then
      kill -KILL "$_kp_cp" 2>/dev/null || true
    fi
  done
  wait "$_kp_pid" 2>/dev/null || true
}

bridge_sleep() {
  sleep "$1" 3<&- 3>&- >/dev/null 2>&1 &
  ACTIVE_SLEEP_PID=$!
  wait "$ACTIVE_SLEEP_PID" 2>/dev/null || true
  ACTIVE_SLEEP_PID=""
}

_probe_timeout_k() {
  if [ "$PATH" = "${_TIMEOUT_PROBED_PATH:-}" ] && [ -n "${_TIMEOUT_HAS_K:-}" ]; then
    [ -n "${_TIMEOUT_PROBED_BIN:-}" ]; return $?
  fi
  _TIMEOUT_PROBED_PATH="$PATH"
  _pt_bin=$(command -v timeout 2>/dev/null) || { _TIMEOUT_PROBED_BIN=""; _TIMEOUT_HAS_K=0; return 1; }
  if [ "$_pt_bin" = "${_TIMEOUT_PROBED_BIN:-}" ] && [ -n "${_TIMEOUT_HAS_K:-}" ]; then return 0; fi
  _TIMEOUT_PROBED_BIN="$_pt_bin"
  if timeout -k 1 1 true 3<&- 3>&- </dev/null >/dev/null 2>&1; then _TIMEOUT_HAS_K=1; else _TIMEOUT_HAS_K=0; fi
  return 0
}

run_with_timeout() {
  _rt_sec="$1"; shift
  if [ "${_rt_sec:-0}" -gt 0 ] && _probe_timeout_k; then
    if [ "${_TIMEOUT_HAS_K:-0}" -eq 1 ]; then
      timeout -k 2 "$_rt_sec" "$@" &
    else
      timeout "$_rt_sec" "$@" &
    fi
  else
    "$@" &
  fi
  ACTIVE_CMD_PID=$!
  wait "$ACTIVE_CMD_PID"
  _rt_rc=$?
  ACTIVE_CMD_PID=""
  return "$_rt_rc"
}

_rb_cap_to_file() {
  _rcf_dst="$1"; shift
  ensure_volatile_stage_dir || return 1
  if [ -L "$_rcf_dst" ] || [ -d "$_rcf_dst" ]; then
    return 1
  fi
  rm -f "$_rcf_dst" 3<&- 3>&- 2>/dev/null
  if [ -e "$_rcf_dst" ] || [ -L "$_rcf_dst" ]; then
    return 1
  fi
  if ! (set -C; umask 077; : > "$_rcf_dst") 3<&- 3>&- </dev/null 2>/dev/null; then
    rm -f "$_rcf_dst" 3<&- 3>&- 2>/dev/null
    return 1
  fi
  chmod 600 "$_rcf_dst" 3<&- 3>&- 2>/dev/null || { rm -f "$_rcf_dst" 3<&- 3>&- 2>/dev/null; return 1; }
  "$@" > "$_rcf_dst" 2>/dev/null
  return $?
}

run_input() {
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -n "${REMOTE_BRIDGE_INPUT_CMD:-}" ]; then
    run_with_timeout "$CMD_TIMEOUT_SEC" "$REMOTE_BRIDGE_INPUT_CMD" "$@" 3<&- 3>&- </dev/null
  else
    run_with_timeout "$CMD_TIMEOUT_SEC" input "$@" 3<&- 3>&- </dev/null
  fi
}

run_am() {
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -n "${REMOTE_BRIDGE_AM_CMD:-}" ]; then
    run_with_timeout "$CMD_TIMEOUT_SEC" "$REMOTE_BRIDGE_AM_CMD" "$@" 3<&- 3>&- </dev/null
  else
    run_with_timeout "$CMD_TIMEOUT_SEC" am "$@" 3<&- 3>&- </dev/null
  fi
}

run_cmd_display() {
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -n "${REMOTE_BRIDGE_CMD_DISPLAY:-}" ]; then
    run_with_timeout "$CMD_TIMEOUT_SEC" "$REMOTE_BRIDGE_CMD_DISPLAY" "$@" 3<&- 3>&- </dev/null
  else
    run_with_timeout "$CMD_TIMEOUT_SEC" cmd display "$@" 3<&- 3>&- </dev/null
  fi
}

run_dumpsys_display() {
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -n "${REMOTE_BRIDGE_DUMPSYS_DISPLAY_CMD:-}" ]; then
    run_with_timeout "$CMD_TIMEOUT_SEC" "$REMOTE_BRIDGE_DUMPSYS_DISPLAY_CMD" 3<&- 3>&- </dev/null
  else
    run_with_timeout "$CMD_TIMEOUT_SEC" dumpsys -t 5 display 3<&- 3>&- </dev/null
  fi
}

run_sm() {
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -n "${REMOTE_BRIDGE_SM_CMD:-}" ]; then
    run_with_timeout "$CMD_TIMEOUT_SEC" "$REMOTE_BRIDGE_SM_CMD" "$@" 3<&- 3>&- </dev/null
  else
    run_with_timeout "$CMD_TIMEOUT_SEC" sm "$@" 3<&- 3>&- </dev/null
  fi
}

run_screencap() {
  _rs_to="$SCREENSHOT_TIMEOUT_SEC"
  [ "${CMD_TIMEOUT_SEC:-10}" -lt "$_rs_to" ] && _rs_to="$CMD_TIMEOUT_SEC"
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -n "${REMOTE_BRIDGE_SCREENCAP_CMD:-}" ]; then
    run_with_timeout "$_rs_to" "$REMOTE_BRIDGE_SCREENCAP_CMD" "$@" 3<&- 3>&- </dev/null
  else
    run_with_timeout "$_rs_to" screencap "$@" 3<&- 3>&- </dev/null
  fi
}

run_reboot() {
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -n "${REMOTE_BRIDGE_REBOOT_CMD:-}" ]; then
    run_with_timeout "$CMD_TIMEOUT_SEC" "$REMOTE_BRIDGE_REBOOT_CMD" 3<&- 3>&- </dev/null
  else
    run_with_timeout "$CMD_TIMEOUT_SEC" svc power reboot 3<&- 3>&- </dev/null
  fi
}

run_pm() {
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -n "${REMOTE_BRIDGE_PM_CMD:-}" ]; then
    run_with_timeout "$CMD_TIMEOUT_SEC" "$REMOTE_BRIDGE_PM_CMD" "$@" 3<&- 3>&- </dev/null
  else
    run_with_timeout "$CMD_TIMEOUT_SEC" pm "$@" 3<&- 3>&- </dev/null
  fi
}

run_chown() {
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ]; then
    if [ -n "${REMOTE_BRIDGE_CHOWN_CMD:-}" ]; then
      "$REMOTE_BRIDGE_CHOWN_CMD" "$@" 3<&- 3>&- </dev/null
    else
      [ -n "${_BRIDGE_UID:-}" ] || _BRIDGE_UID=$(id -u 3<&- 3>&- 2>/dev/null)
      if [ "${_BRIDGE_UID:-1}" -eq 0 ]; then
        chown "$@" 3<&- 3>&-
      else
        return 0
      fi
    fi
  else
    chown "$@" 3<&- 3>&-
  fi
}

run_chcon() {
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ]; then
    if [ -n "${REMOTE_BRIDGE_CHCON_CMD:-}" ]; then
      "$REMOTE_BRIDGE_CHCON_CMD" "$@" 3<&- 3>&- </dev/null
    else
      return 0
    fi
  else
    if command -v chcon >/dev/null 2>&1; then
      chcon "$@" 3<&- 3>&- </dev/null >/dev/null 2>&1
    else
      return 0
    fi
  fi
}

get_selinux_context() {
  _sc_path="$1"
  _sc_val=$(stat -c '%C' "$_sc_path" 3<&- 3>&- </dev/null 2>/dev/null)
  case "$_sc_val" in
    u:object_r:*)
      printf '%s\n' "$_sc_val"
      return 0
      ;;
  esac
  # SELinux label fallback for toybox/Android builds without `stat -c %C`
  # shellcheck disable=SC2012
  _sc_val=$(ls -Zd "$_sc_path" 3<&- 3>&- 2>/dev/null | awk '{print $1}' 3<&- 3>&-)
  case "$_sc_val" in
    u:object_r:*)
      printf '%s\n' "$_sc_val"
      return 0
      ;;
  esac
  return 1
}

verify_pkg_uid_list() {
  _vp_uid="$1"
  _vp_file="${2:-/data/system/packages.list}"
  case "$_vp_uid" in
    ''|*[!0-9]*) return 1 ;;
  esac
  _split_parent_dir "$_vp_file"
  [ ! -L "$_spd_out" ] || return 1
  [ -f "$_vp_file" ] && [ -r "$_vp_file" ] && [ ! -L "$_vp_file" ] || return 1
  _vp_found=$(awk '$1 == "com.will.ambienthome" { print $2; exit }' "$_vp_file" 3<&- 3>&- </dev/null 2>/dev/null) || return 1
  case "$_vp_found" in
    ''|*[!0-9]*) return 1 ;;
  esac
  [ "$_vp_found" = "$_vp_uid" ]
}

probe_mv_no_target_dir() {
  if [ "$PATH" = "${_MV_PROBED_PATH:-}" ] && [ -n "${_MV_HAS_T:-}" ]; then
    [ "$_MV_HAS_T" -eq 1 ]; return $?
  fi
  _pm_bin=$(command -v mv 2>/dev/null) || return 1
  if [ "$_pm_bin" = "${_MV_PROBED_BIN:-}" ] && [ -n "${_MV_HAS_T:-}" ]; then
    _MV_PROBED_PATH="$PATH"; [ "$_MV_HAS_T" -eq 1 ]; return $?
  fi
  ensure_stage_dir || return 1
  _pm_a="$STAGE_DIR/.mv_probe_a.$$.tmp"
  _pm_b="$STAGE_DIR/.mv_probe_b.$$.tmp"
  _pm_d="$STAGE_DIR/.mv_probe_d.$$.tmp"
  rm -rf "$_pm_a" "$_pm_b" "$_pm_d" 3<&- 3>&- 2>/dev/null || true
  if ! (set -C; umask 077; printf 'p\n' > "$_pm_a") 3<&- 3>&- </dev/null 2>/dev/null; then
    rm -f "$_pm_a" 3<&- 3>&- 2>/dev/null || true; return 1
  fi
  _pm_err=$({ mv -f -T -- "$_pm_a" "$_pm_b"; } 3<&- 3>&- </dev/null 2>&1)
  _pm_rc=$?
  if [ "$_pm_rc" -ne 0 ]; then
    rm -f "$_pm_a" "$_pm_b" 3<&- 3>&- 2>/dev/null || true
    case "$_pm_err" in *[Cc]ross-device*|*EXDEV*|*exdev*) return 0 ;; esac
    _MV_PROBED_PATH="$PATH"; _MV_PROBED_BIN="$_pm_bin"; _MV_HAS_T=0; return 1
  fi
  if ! (umask 077; mkdir "$_pm_d") 3<&- 3>&- </dev/null 2>/dev/null; then
    rm -f "$_pm_a" "$_pm_b" 3<&- 3>&- 2>/dev/null || true; return 1
  fi
  if { mv -f -T -- "$_pm_b" "$_pm_d"; } 3<&- 3>&- </dev/null >/dev/null 2>&1 || [ -e "$_pm_d/.mv_probe_b.$$.tmp" ]; then
    rm -rf "$_pm_a" "$_pm_b" "$_pm_d" 3<&- 3>&- 2>/dev/null || true
    _MV_PROBED_PATH="$PATH"; _MV_PROBED_BIN="$_pm_bin"; _MV_HAS_T=0; return 1
  fi
  rm -rf "$_pm_a" "$_pm_b" "$_pm_d" 3<&- 3>&- 2>/dev/null || true
  _MV_PROBED_PATH="$PATH"; _MV_PROBED_BIN="$_pm_bin"; _MV_HAS_T=1; return 0
}

move_staged_atomic() {
  _ms_op="$1"; _ms_force="$2"; _ms_src="$3"; _ms_dst="$4"; _ms_quiet="${5:-0}"
  if ! probe_mv_no_target_dir; then
    [ "$_ms_quiet" -eq 0 ] && log_bridge "ERR $_ms_op mv -T unsupported"
    return 1
  fi
  if [ -d "$_ms_dst" ]; then
    [ "$_ms_quiet" -eq 0 ] && log_bridge "ERR $_ms_op refusing directory dest"
    return 1
  fi
  if [ "$_ms_op" != "open_fifo" ] && [ -L "$_ms_dst" ]; then
    [ "$_ms_quiet" -eq 0 ] && log_bridge "ERR $_ms_op refusing symlink dest"
    return 1
  fi
  if [ "$_ms_force" = "1" ]; then
    _ms_err=$({ mv -f -T -- "$_ms_src" "$_ms_dst"; } 3<&- 3>&- </dev/null 2>&1)
  else
    _ms_err=$({ mv -T -- "$_ms_src" "$_ms_dst"; } 3<&- 3>&- </dev/null 2>&1)
  fi
  _ms_rc=$?
  [ "$_ms_rc" -eq 0 ] && return 0
  if [ "$_ms_quiet" -eq 0 ]; then
    case "$_ms_err" in
      *[Cc]ross-device*|*EXDEV*|*exdev*) log_bridge "ERR $_ms_op cross-fs EXDEV mv failed" ;;
      *) log_bridge "ERR $_ms_op mv failed rc=$_ms_rc" ;;
    esac
  fi
  return 1
}

resolve_app_owner() {
  _ef_owner=$(stat -c '%u:%g' "$APP_DIR" 3<&- 3>&- </dev/null 2>/dev/null)
  case "$_ef_owner" in
    *:*)
      _ef_uid=${_ef_owner%%:*}
      _ef_gid=${_ef_owner#*:}
      ;;
    *)
      log_bridge "ERR cannot resolve app uid:gid"
      return 1
      ;;
  esac
  case "$_ef_uid" in
    ''|*[!0-9]*)
      log_bridge "ERR cannot resolve app uid:gid"
      return 1
      ;;
  esac
  case "$_ef_gid" in
    ''|*[!0-9]*)
      log_bridge "ERR cannot resolve app uid:gid"
      return 1
      ;;
  esac
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" != "1" ]; then
    if [ "$_ef_uid" -lt 10000 ] || [ "$_ef_gid" -lt 10000 ]; then
      log_bridge "ERR refusing non-app uid:gid $_ef_owner"
      return 1
    fi
    if ! verify_pkg_uid_list "$_ef_uid" "/data/system/packages.list"; then
      log_bridge "ERR app uid mismatch with packages.list"
      return 1
    fi
  fi
  return 0
}

stage_app_files_dir() {
  _saf_dir="$1"
  _saf_ctx="$2"
  ensure_stage_dir || return 1
  _saf_st="$STAGE_DIR/.files_dir.$$.tmp"
  rm -rf "$_saf_st" 3<&- 3>&- 2>/dev/null
  if [ -e "$_saf_st" ] || [ -L "$_saf_st" ]; then
    return 1
  fi
  (umask 077; mkdir -m 700 "$_saf_st") 3<&- 3>&- </dev/null 2>/dev/null || return 1
  chmod 700 "$_saf_st" 3<&- 3>&- 2>/dev/null || { rmdir "$_saf_st" 3<&- 3>&- 2>/dev/null; return 1; }
  if ! run_chown -h "$_ef_owner" "$_saf_st"; then
    rmdir "$_saf_st" 3<&- 3>&- 2>/dev/null
    return 1
  fi
  if [ -n "$_saf_ctx" ] && ! run_chcon -h "$_saf_ctx" "$_saf_st"; then
    log_bridge "WARN chcon failed on files dir"
  fi
  if [ ! -d "$APP_DIR" ] || [ -L "$APP_DIR" ] || [ -L "$_saf_dir" ] || [ -e "$_saf_dir" ]; then
    rmdir "$_saf_st" 3<&- 3>&- 2>/dev/null
    return 1
  fi
  if ! move_staged_atomic "files_dir" 0 "$_saf_st" "$_saf_dir"; then
    rmdir "$_saf_st" 3<&- 3>&- 2>/dev/null
    return 1
  fi
  [ -d "$_saf_dir" ] && [ ! -L "$_saf_dir" ]
}

is_dir_world_writable() {
  _dw_m=$(stat -c '%a' "$1" 3<&- 3>&- </dev/null 2>/dev/null)
  case "$_dw_m" in
    ''|*[!0-7]*|*[2367]?|*[2367]) return 0 ;;
    *) return 1 ;;
  esac
}

_is_app_files_mode_safe() {
  _afm="$1"
  _afu="$2"
  _afg="$3"
  case "$_afm" in
    ''|*[!0-7]*|????*|*[2367]) return 1 ;;
    *[2367]?)
      [ -n "$_afu" ] && [ "$_afu" = "$_afg" ] && [ "$_afu" = "${_ef_uid:-}" ] && [ "$_afg" = "${_ef_gid:-}" ] || return 1
      return 0
      ;;
    *) return 0 ;;
  esac
}

_verify_existing_app_files_dir() {
  _vaf_dir="$1"
  [ -d "$_vaf_dir" ] && [ ! -L "$_vaf_dir" ] || return 1
  _no_symlink_ancestors "$_vaf_dir" || return 1
  _vaf_own=$(stat -c '%u:%g' "$_vaf_dir" 3<&- 3>&- </dev/null 2>/dev/null)
  if [ "$_vaf_own" != "$_ef_owner" ]; then
    return 2
  fi
  _vaf_mode=$(stat -c '%a' "$_vaf_dir" 3<&- 3>&- </dev/null 2>/dev/null)
  _vaf_u=${_vaf_own%%:*}
  _vaf_g=${_vaf_own#*:}
  if ! _is_app_files_mode_safe "$_vaf_mode" "$_vaf_u" "$_vaf_g"; then
    return 3
  fi
  return 0
}

_stage_fifo_tmp() {
  _sf_tmp="$1"
  _sf_ctx="$2"
  ensure_stage_dir || { log_bridge "ERR ensure_fifo stage dir failed"; return 1; }
  rm -f "$_sf_tmp" 3<&- 3>&- 2>/dev/null || true
  if [ -e "$_sf_tmp" ] || [ -L "$_sf_tmp" ]; then
    log_bridge "ERR ensure_fifo stage tmp busy"; return 1
  fi
  if ! (umask 077; mkfifo -m 0600 "$_sf_tmp") 3<&- 3>&- </dev/null 2>/dev/null; then
    rm -f "$_sf_tmp" 3<&- 3>&- 2>/dev/null || true
    log_bridge "ERR ensure_fifo mkfifo failed"; return 1
  fi
  if ! chmod 0600 "$_sf_tmp" 3<&- 3>&- 2>/dev/null || ! run_chown -h "$_ef_owner" "$_sf_tmp"; then
    rm -f "$_sf_tmp" 3<&- 3>&- 2>/dev/null || true
    log_bridge "ERR ensure_fifo chmod/chown failed"; return 1
  fi
  if [ -n "$_sf_ctx" ] && ! run_chcon -h "$_sf_ctx" "$_sf_tmp"; then
    log_bridge "WARN chcon failed on fifo"
  fi
  return 0
}

ensure_fifo() {
  _ef_mode="${1:-full}"
  if [ ! -d "$APP_DIR" ] || [ -L "$APP_DIR" ]; then return 1; fi
  if is_dir_world_writable "$APP_DIR"; then log_bridge "ERR refusing writable app dir"; return 1; fi
  _split_parent_dir "$FIFO"; _ef_files="$_spd_out"
  if [ -L "$_ef_files" ]; then log_bridge "ERR refusing symlink files dir"; return 1; fi
  if [ -e "$_ef_files" ] && [ ! -d "$_ef_files" ]; then log_bridge "ERR refusing non-dir files path"; return 1; fi
  resolve_app_owner || return 1
  _ef_ctx=""
  [ -d "$_ef_files" ] && _ef_ctx=$(get_selinux_context "$_ef_files")
  [ -n "$_ef_ctx" ] || _ef_ctx=$(get_selinux_context "$APP_DIR")
  if [ ! -d "$_ef_files" ]; then
    stage_app_files_dir "$_ef_files" "$_ef_ctx" || return 1
  else
    _verify_existing_app_files_dir "$_ef_files"
    _ef_vrc=$?
    if [ "$_ef_vrc" -ne 0 ]; then
      if [ "$_ef_vrc" -eq 2 ]; then
        log_bridge "ERR files dir owner mismatch"
      else
        log_bridge "ERR refusing world-writable files dir"
      fi
      return 1
    fi
  fi
  if [ "$_ef_mode" = "dir_only" ]; then
    if [ ! -L "$FIFO" ] && [ -d "$FIFO" ]; then
      log_bridge "ERR refusing directory at fifo path"; return 1
    fi
    return 0
  fi
  _ef_need_stage=0
  if [ -L "$FIFO" ]; then
    log_bridge "WARN removing symlink at fifo path"
    rm -f "$FIFO" 3<&- 3>&- 2>/dev/null || { log_bridge "ERR ensure_fifo unlink symlink failed"; return 1; }
    _ef_need_stage=1
  elif [ -d "$FIFO" ]; then
    log_bridge "ERR refusing directory at fifo path"; return 1
  elif [ -e "$FIFO" ] && [ ! -p "$FIFO" ]; then
    log_bridge "WARN removing non-fifo at fifo path"
    rm -f "$FIFO" 3<&- 3>&- 2>/dev/null || { log_bridge "ERR ensure_fifo unlink non-fifo failed"; return 1; }
    _ef_need_stage=1
  elif [ ! -p "$FIFO" ]; then
    _ef_need_stage=1
  else
    _ef_fmeta=$(stat -c '%a:%u:%g' "$FIFO" 3<&- 3>&- </dev/null 2>/dev/null)
    if [ "$_ef_fmeta" != "600:${_ef_uid}:${_ef_gid}" ]; then
      _ef_need_stage=1
    elif [ -n "$_ef_ctx" ]; then
      _ef_fctx=$(get_selinux_context "$FIFO")
      [ "$_ef_fctx" = "$_ef_ctx" ] || _ef_need_stage=1
    fi
  fi
  if [ "$_ef_need_stage" -eq 1 ]; then
    _ef_st="$STAGE_DIR/.remote.fifo.$$.tmp"
    _stage_fifo_tmp "$_ef_st" "$_ef_ctx" || return 1
    if [ ! -d "$APP_DIR" ] || [ -L "$APP_DIR" ] || ! _no_symlink_ancestors "$_ef_files" || [ ! -d "$_ef_files" ] || [ -L "$_ef_files" ] || [ -L "$FIFO" ] || [ -d "$FIFO" ]; then
      rm -f "$_ef_st" 3<&- 3>&- 2>/dev/null; log_bridge "ERR ensure_fifo destination changed"; return 1
    fi
    if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -p "$FIFO" ] && [ ! -L "$FIFO" ]; then
      if ! move_staged_atomic "ensure_fifo" 1 "$_ef_st" "$FIFO" 1; then
        rm -f "$FIFO" 3<&- 3>&- 2>/dev/null || true
        if ! move_staged_atomic "ensure_fifo" 1 "$_ef_st" "$FIFO"; then
          rm -f "$_ef_st" 3<&- 3>&- 2>/dev/null; return 1
        fi
      fi
    elif ! move_staged_atomic "ensure_fifo" 1 "$_ef_st" "$FIFO"; then
      rm -f "$_ef_st" 3<&- 3>&- 2>/dev/null; return 1
    fi
  fi
  [ -p "$FIFO" ] && [ ! -L "$FIFO" ]
}

ensure_shot_files_dir() {
  if [ ! -d "$APP_DIR" ] || [ -L "$APP_DIR" ] || ! _no_symlink_ancestors "$APP_DIR" || is_dir_world_writable "$APP_DIR"; then
    log_bridge "ERR screenshot unsafe app dir"
    return 1
  fi
  _hs_files="$APP_DIR/files"
  if [ -L "$_hs_files" ] || { [ -e "$_hs_files" ] && [ ! -d "$_hs_files" ]; }; then
    log_bridge "ERR screenshot unsafe files dir"
    return 1
  fi
  resolve_app_owner || return 1
  _hs_ctx=""
  [ -d "$_hs_files" ] && _hs_ctx=$(get_selinux_context "$_hs_files")
  [ -n "$_hs_ctx" ] || _hs_ctx=$(get_selinux_context "$APP_DIR")
  if [ ! -d "$_hs_files" ]; then
    stage_app_files_dir "$_hs_files" "$_hs_ctx" || return 1
  else
    _verify_existing_app_files_dir "$_hs_files"
    _hs_vrc=$?
    if [ "$_hs_vrc" -ne 0 ]; then
      if [ "$_hs_vrc" -eq 2 ]; then
        log_bridge "ERR files dir owner mismatch"
      else
        log_bridge "ERR refusing world-writable files dir"
      fi
      return 1
    fi
  fi
  return 0
}

validate_png_file() {
  _vp_path="$1"
  [ -f "$_vp_path" ] && [ ! -L "$_vp_path" ] || return 1
  _vp_sz=$(stat -c '%s' "$_vp_path" 3<&- 3>&- </dev/null 2>/dev/null)
  case "$_vp_sz" in ''|*[!0-9]*) _vp_sz=$(wc -c < "$_vp_path" 3<&- 3>&- 2>/dev/null | tr -d ' \t\r\n') ;; esac
  case "$_vp_sz" in ''|*[!0-9]*) return 1 ;; esac
  [ "$_vp_sz" -ge 67 ] && [ "$_vp_sz" -le 8388608 ] || return 1
  _vp_head=$(dd if="$_vp_path" bs=24 count=1 3<&- 3>&- </dev/null 2>/dev/null | od -An -v -tx1 3<&- 3>&- 2>/dev/null | tr -d ' \t\r\n' | tr '[:upper:]' '[:lower:]')
  [ "${#_vp_head}" -eq 48 ] || return 1
  case "$_vp_head" in
    89504e470d0a1a0a0000000d49484452*)
      _vp_wh=${_vp_head#89504e470d0a1a0a0000000d49484452}
      _vp_w=${_vp_wh%????????}; _vp_h=${_vp_wh#????????}
      [ "$_vp_w" != "00000000" ] && [ "$_vp_h" != "00000000" ] || return 1 ;;
    *) return 1 ;;
  esac
  _vp_tail=$(tail -c 12 "$_vp_path" 3<&- 3>&- </dev/null 2>/dev/null | od -An -v -tx1 3<&- 3>&- 2>/dev/null | tr -d ' \t\r\n' | tr '[:upper:]' '[:lower:]')
  [ "$_vp_tail" = "0000000049454e44ae426082" ]
}

write_app_status_atomic() {
  _was_op="$1"; _was_name="$2"; _was_tmp_name="$3"; _was_json="$4"; _was_quiet="${5:-1}"
  ensure_shot_files_dir || return 1
  _was_dst="$_hs_files/$_was_name"
  [ ! -L "$_was_dst" ] && [ ! -d "$_was_dst" ] || return 1
  ensure_stage_dir || return 1
  _was_tmp="$STAGE_DIR/$_was_tmp_name"
  [ ! -L "$_was_tmp" ] && [ ! -d "$_was_tmp" ] || return 1
  rm -f "$_was_tmp" 3<&- 3>&- 2>/dev/null
  [ ! -e "$_was_tmp" ] && [ ! -L "$_was_tmp" ] || return 1
  if ! (set -C; umask 077; printf '%s\n' "$_was_json" > "$_was_tmp") 3<&- 3>&- </dev/null 2>/dev/null; then
    rm -f "$_was_tmp" 3<&- 3>&- 2>/dev/null; return 1
  fi
  if ! chmod 600 "$_was_tmp" 3<&- 3>&- 2>/dev/null || ! run_chown -h "$_ef_owner" "$_was_tmp"; then
    rm -f "$_was_tmp" 3<&- 3>&- 2>/dev/null; return 1
  fi
  if [ -n "$_hs_ctx" ] && ! run_chcon -h "$_hs_ctx" "$_was_tmp"; then
    log_bridge "WARN chcon failed on $_was_op"
  fi
  _was_ino=$(stat -c '%d:%i' "$_was_tmp" 3<&- 3>&- </dev/null 2>/dev/null)
  if [ -z "$_was_ino" ]; then rm -f "$_was_tmp" 3<&- 3>&- 2>/dev/null; return 1; fi
  if [ ! -d "$APP_DIR" ] || [ -L "$APP_DIR" ] || ! _no_symlink_ancestors "$_hs_files" || [ ! -d "$_hs_files" ] || [ -L "$_hs_files" ] || \
     [ -L "$_was_dst" ] || [ -d "$_was_dst" ] || ! move_staged_atomic "$_was_op" 1 "$_was_tmp" "$_was_dst" "$_was_quiet"; then
    rm -f "$_was_tmp" 3<&- 3>&- 2>/dev/null; return 1
  fi
  _was_post=$(stat -c '%d:%i' "$_was_dst" 3<&- 3>&- </dev/null 2>/dev/null)
  [ -f "$_was_dst" ] && [ ! -L "$_was_dst" ] && [ -n "$_was_post" ] && [ "$_was_post" = "$_was_ino" ]
}

write_screenshot_err() {
  _wse_reason="$1"
  _wse_rc="${2:-1}"
  _wse_ts=$(now_ts)
  _wse_json=$(printf '{"ok":false,"error":"%s","rc":%s,"ts":"%s"}' "$_wse_reason" "$_wse_rc" "$_wse_ts")
  write_app_status_atomic "SCREENSHOT_ERR" "remote_shot.err" ".remote_shot_err.$$.tmp" "$_wse_json" 1 || true
}

_refresh_screenshot_ts() {
  if [ "$SCREENSHOT_COOLDOWN_SEC" -gt 0 ]; then
    _read_uptime_var
    [ "${_bu:-0}" -gt 0 ] && LAST_SCREENSHOT_TS="$_bu"
  fi
}

handle_screenshot() {
  if ! check_bridge_cooldown "SCREENSHOT" "$LAST_SCREENSHOT_TS" "$SCREENSHOT_COOLDOWN_SEC"; then
    _hs_emit_db=0
    if [ ! -f "$APP_DIR/files/remote_shot.err" ] || [ "${_cb_now:-0}" -le 0 ] || [ "${LAST_SHOT_DEBOUNCE_ERR_TS:- -1}" -lt 0 ]; then
      _hs_emit_db=1
    elif [ "$_cb_now" -lt "$LAST_SHOT_DEBOUNCE_ERR_TS" ] || [ $((_cb_now - LAST_SHOT_DEBOUNCE_ERR_TS)) -ge "$SCREENSHOT_COOLDOWN_SEC" ]; then
      _hs_emit_db=1
    fi
    if [ "$_hs_emit_db" -eq 1 ]; then
      write_screenshot_err "debounced" 1
      [ "${_cb_now:-0}" -gt 0 ] && LAST_SHOT_DEBOUNCE_ERR_TS="$_cb_now"
    fi
    return 1
  fi
  LAST_SHOT_DEBOUNCE_ERR_TS=-1
  ensure_shot_files_dir || return 1
  _hs_dst="$_hs_files/remote_shot.png"
  _hs_err="$_hs_files/remote_shot.err"
  if [ -L "$_hs_dst" ] || [ -d "$_hs_dst" ]; then
    log_bridge "ERR screenshot refusing symlink or dir"
    write_screenshot_err "bridge_unsafe_dest" 1
    return 1
  fi
  ensure_stage_dir || return 1
  _hs_tmp="$STAGE_DIR/.remote_shot.$$.tmp"
  if [ -L "$_hs_tmp" ] || [ -d "$_hs_tmp" ]; then
    log_bridge "ERR screenshot refusing temp symlink or dir"
    write_screenshot_err "bridge_unsafe_stage" 1
    return 1
  fi
  rm -f "$_hs_tmp" 3<&- 3>&- 2>/dev/null
  if [ -e "$_hs_tmp" ] || [ -L "$_hs_tmp" ]; then
    write_screenshot_err "bridge_stage_busy" 1
    return 1
  fi
  if [ "$SCREENSHOT_COOLDOWN_SEC" -gt 0 ] && [ "${_cb_now:-0}" -gt 0 ]; then
    LAST_SCREENSHOT_TS="$_cb_now"
  fi
  if ! (set -C; umask 077; : > "$_hs_tmp") 3<&- 3>&- </dev/null 2>/dev/null; then
    rm -f "$_hs_tmp" 3<&- 3>&- 2>/dev/null
    write_screenshot_err "bridge_stage_busy" 1
    return 1
  fi
  if ! chmod 600 "$_hs_tmp" 3<&- 3>&- 2>/dev/null; then
    rm -f "$_hs_tmp" 3<&- 3>&- 2>/dev/null
    write_screenshot_err "bridge_perm_failed" 1
    return 1
  fi
  run_screencap -p > "$_hs_tmp" 2>/dev/null
  _hs_rc=$?
  _refresh_screenshot_ts
  if [ "$_hs_rc" -ne 0 ]; then
    rm -f "$_hs_tmp" 3<&- 3>&- 2>/dev/null
    log_bridge "ERR SCREENSHOT rc=$_hs_rc"
    if [ "$_hs_rc" -eq 124 ] || [ "$_hs_rc" -eq 137 ]; then
      write_screenshot_err "screenshot_timeout" "$_hs_rc"
    else
      write_screenshot_err "bridge_screencap_failed" "$_hs_rc"
    fi
    return 1
  fi
  if [ ! -f "$_hs_tmp" ] || [ -L "$_hs_tmp" ] || [ ! -s "$_hs_tmp" ]; then
    rm -f "$_hs_tmp" 3<&- 3>&- 2>/dev/null
    log_bridge "ERR SCREENSHOT empty output"
    write_screenshot_err "bridge_empty_output" 1
    return 1
  fi
  if ! validate_png_file "$_hs_tmp"; then
    rm -f "$_hs_tmp" 3<&- 3>&- 2>/dev/null
    log_bridge "ERR SCREENSHOT invalid png payload"
    write_screenshot_err "bridge_invalid_png" 1
    return 1
  fi
  if ! chmod 600 "$_hs_tmp" 3<&- 3>&- 2>/dev/null || ! run_chown -h "$_ef_owner" "$_hs_tmp"; then
    rm -f "$_hs_tmp" 3<&- 3>&- 2>/dev/null
    log_bridge "ERR SCREENSHOT chmod/chown failed"
    write_screenshot_err "bridge_perm_failed" 1
    return 1
  fi
  if [ -n "$_hs_ctx" ] && ! run_chcon -h "$_hs_ctx" "$_hs_tmp"; then
    log_bridge "WARN chcon failed on screenshot"
  fi
  _hs_ino=$(stat -c '%d:%i' "$_hs_tmp" 3<&- 3>&- </dev/null 2>/dev/null)
  if [ -z "$_hs_ino" ]; then
    rm -f "$_hs_tmp" 3<&- 3>&- 2>/dev/null
    log_bridge "ERR SCREENSHOT stat staged failed"
    write_screenshot_err "bridge_stat_failed" 1
    return 1
  fi
  if [ ! -d "$APP_DIR" ] || [ -L "$APP_DIR" ] || ! _no_symlink_ancestors "$_hs_files" || [ ! -d "$_hs_files" ] || [ -L "$_hs_files" ] || \
     [ -L "$_hs_dst" ] || [ -d "$_hs_dst" ] || ! move_staged_atomic "SCREENSHOT" 0 "$_hs_tmp" "$_hs_dst"; then
    rm -f "$_hs_tmp" 3<&- 3>&- 2>/dev/null
    write_screenshot_err "bridge_move_failed" 1
    return 1
  fi
  _hs_post=$(stat -c '%d:%i' "$_hs_dst" 3<&- 3>&- </dev/null 2>/dev/null)
  if [ ! -f "$_hs_dst" ] || [ -L "$_hs_dst" ] || [ -z "$_hs_post" ] || [ "$_hs_post" != "$_hs_ino" ]; then
    log_bridge "ERR SCREENSHOT post-move inode mismatch"
    write_screenshot_err "bridge_inode_mismatch" 1
    return 1
  fi
  if [ -d "$APP_DIR" ] && [ ! -L "$APP_DIR" ] && _no_symlink_ancestors "$_hs_files" && [ -d "$_hs_files" ] && [ ! -L "$_hs_files" ] && [ -f "$_hs_err" ] && [ ! -L "$_hs_err" ]; then
    rm -f "$_hs_err" 3<&- 3>&- 2>/dev/null || true
  fi
  return 0
}

handle_health() {
  check_bridge_cooldown "HEALTH" "$LAST_HEALTH_TS" "$HEALTH_COOLDOWN_SEC" || return 1
  if [ "$HEALTH_COOLDOWN_SEC" -gt 0 ] && [ "${_cb_now:-0}" -gt 0 ]; then
    LAST_HEALTH_TS="$_cb_now"
  fi
  _hh_up=$(get_bridge_uptime_sec)
  _hh_ts=$(now_ts)
  _hh_fifo_ok="false"
  if [ -d "$APP_DIR" ] && [ ! -L "$APP_DIR" ] && ! is_dir_world_writable "$APP_DIR" && \
     [ -p "$FIFO" ] && [ ! -L "$FIFO" ]; then
    _split_parent_dir "$FIFO"; _hh_fdir="$_spd_out"
    if resolve_app_owner && _verify_existing_app_files_dir "$_hh_fdir"; then
      _hh_fm=$(stat -c '%d:%i:%a:%u:%g' "$FIFO" 3<&- 3>&- </dev/null 2>/dev/null)
      if _parse_fifo_stat "$_hh_fm" && [ "$_pfs_mode" = "600" ] && [ "${_pfs_uid}:${_pfs_gid}" = "${_ef_uid}:${_ef_gid}" ]; then
        if [ -z "${_FD3_OPEN_ID:-}" ] || [ "${_pfs_dev}:${_pfs_ino}" = "$_FD3_OPEN_ID" ]; then
          _hh_fifo_ok="true"
        fi
      fi
    fi
  fi
  _hh_json=$(printf '{"ok":true,"pid":%s,"uptimeSec":%s,"fifoOk":%s,"ts":"%s"}' "$$" "$_hh_up" "$_hh_fifo_ok" "$_hh_ts")
  write_app_status_atomic "HEALTH" "bridge_health.json" ".bridge_health.$$.tmp" "$_hh_json" 0
  _hh_rc=$?
  if [ "$HEALTH_COOLDOWN_SEC" -gt 0 ]; then
    _read_uptime_var
    [ "${_bu:-0}" -gt 0 ] && LAST_HEALTH_TS="$_bu"
  fi
  return "$_hh_rc"
}

handle_paste() {
  _hp_has_sp="$1"
  _hp_arg="$2"
  _hp_tok=""
  if [ "$_hp_has_sp" -ne 0 ] || [ -n "$_hp_arg" ]; then
    case "$_hp_arg" in
      ack=*)
        _hp_tok=${_hp_arg#ack=}
        case "$_hp_tok" in
          ''|*[!0-9a-fA-F]*)
            log_bridge "REJECT PASTE invalid ack"
            return 1
            ;;
        esac
        if [ "${#_hp_tok}" -lt 8 ] || [ "${#_hp_tok}" -gt 32 ]; then
          log_bridge "REJECT PASTE invalid ack len"
          return 1
        fi
        ;;
      *)
        log_bridge "REJECT PASTE unexpected arg"
        return 1
        ;;
    esac
  fi
  run_input keyevent 279 >/dev/null 2>&1
  _hp_rc=$?
  if [ "$_hp_rc" -ne 0 ]; then
    log_bridge "ERR PASTE rc=$_hp_rc"
  fi
  _PASTE_SEQ=$((_PASTE_SEQ + 1))
  _hp_ok="false"
  if [ "$_hp_rc" -eq 0 ]; then
    _hp_ok="true"
  fi
  _hp_ts=$(now_ts)
  if [ -n "$_hp_tok" ]; then
    _hp_json=$(printf '{"ok":%s,"rc":%s,"seq":%s,"ack":"%s","ts":"%s"}' "$_hp_ok" "$_hp_rc" "$_PASTE_SEQ" "$_hp_tok" "$_hp_ts")
  else
    _hp_json=$(printf '{"ok":%s,"rc":%s,"seq":%s,"ts":"%s"}' "$_hp_ok" "$_hp_rc" "$_PASTE_SEQ" "$_hp_ts")
  fi
  write_app_status_atomic "PASTE_ACK" "bridge_paste.ack" ".bridge_paste_ack.$$.tmp" "$_hp_json" 1 || true
  return "$_hp_rc"
}

handle_reboot() {
  check_bridge_cooldown "REBOOT" "$LAST_REBOOT_TS" "$REBOOT_COOLDOWN_SEC" || return 1
  if [ "$REBOOT_COOLDOWN_SEC" -gt 0 ] && [ "${_cb_now:-0}" -gt 0 ]; then
    LAST_REBOOT_TS="$_cb_now"
  fi
  log_bridge "EXEC REBOOT"
  run_reboot >/dev/null 2>&1
  _hr_rc=$?
  if [ "$REBOOT_COOLDOWN_SEC" -gt 0 ]; then
    _read_uptime_var
    [ "${_bu:-0}" -gt 0 ] && LAST_REBOOT_TS="$_bu"
  fi
  if [ "$_hr_rc" -ne 0 ]; then
    log_bridge "ERR REBOOT rc=$_hr_rc"
  fi
  return "$_hr_rc"
}

handle_trim_caches() {
  check_bridge_cooldown "TRIM_CACHES" "$LAST_TRIM_TS" "$TRIM_COOLDOWN_SEC" || return 1
  if [ "$TRIM_COOLDOWN_SEC" -gt 0 ] && [ "${_cb_now:-0}" -gt 0 ]; then
    LAST_TRIM_TS="$_cb_now"
  fi
  log_bridge "EXEC TRIM_CACHES"
  run_pm trim-caches 512M >/dev/null 2>&1
  _ht_rc=$?
  if [ "$TRIM_COOLDOWN_SEC" -gt 0 ]; then
    _read_uptime_var
    [ "${_bu:-0}" -gt 0 ] && LAST_TRIM_TS="$_bu"
  fi
  if [ "$_ht_rc" -ne 0 ]; then
    log_bridge "ERR TRIM_CACHES rc=$_ht_rc"
  fi
  return "$_ht_rc"
}

is_strict_public_vol_id() {
  case "$1" in
    public:[0-9]*,[0-9]*)
      _pv_rest=${1#public:}
      _pv_a=${_pv_rest%%,*}
      _pv_b=${_pv_rest#*,}
      case "$_pv_a" in ''|*[!0-9]*) return 1 ;; esac
      case "$_pv_b" in ''|*[!0-9]*) return 1 ;; esac
      [ "${#_pv_a}" -le 10 ] && [ "${#_pv_b}" -le 10 ] && [ "${#1}" -le 64 ]
      return $?
      ;;
    public:[0-9]*_[0-9]*)
      _pv_rest=${1#public:}
      _pv_a=${_pv_rest%%_*}
      _pv_b=${_pv_rest#*_}
      case "$_pv_a" in ''|*[!0-9]*) return 1 ;; esac
      case "$_pv_b" in ''|*[!0-9]*) return 1 ;; esac
      [ "${#_pv_a}" -le 10 ] && [ "${#_pv_b}" -le 10 ] && [ "${#1}" -le 64 ]
      return $?
      ;;
    *)
      return 1
      ;;
  esac
}

_resolve_eject_volume_var() {
  _rev_out=""
  _ev_in="$1"; _ev_mode=""; _ev_want=""
  case "$_ev_in" in
    [Nn][Uu][Ll][Ll]) log_bridge "REJECT EJECT null vol"; return 1 ;;
    [Pp][Uu][Bb][Ll][Ii][Cc]:*)
      _ev_raw=${_ev_in#*:}
      if is_strict_public_vol_id "public:$_ev_raw"; then
        _ev_mode="id"; _ev_want="public:$_ev_raw"
      else
        case "$_ev_raw" in
          ''|[Nn][Uu][Ll][Ll]|*..*|*:*|*,*) log_bridge "REJECT EJECT invalid public suffix"; return 1 ;;
          *) _ev_mode="uuid"; _ev_want="$_ev_raw" ;;
        esac
      fi ;;
    [Uu][Uu][Ii][Dd]:*) _ev_mode="uuid"; _ev_want=${_ev_in#*:} ;;
    [0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F]-[0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F])
      _ev_mode="uuid"; _ev_want="$_ev_in" ;;
    ????????????????)
      case "$_ev_in" in
        *[!0-9a-fA-F]*) log_bridge "REJECT EJECT non-public vol"; return 1 ;;
        *) _ev_mode="uuid"; _ev_want="$_ev_in" ;;
      esac ;;
    ????????-????-????-????-????????????)
      _ev_stripped=$(printf '%s' "$_ev_in" | tr -d '-' 3<&- 3>&-)
      case "$_ev_stripped" in
        *[!0-9a-fA-F]*) log_bridge "REJECT EJECT non-public vol"; return 1 ;;
        *) _ev_mode="uuid"; _ev_want="$_ev_in" ;;
      esac ;;
    *) log_bridge "REJECT EJECT non-public vol"; return 1 ;;
  esac
  case "$_ev_want" in
    ''|[Nn][Uu][Ll][Ll]) log_bridge "REJECT EJECT invalid uuid"; return 1 ;;
  esac
  ensure_volatile_stage_dir || return 1
  _ev_tmp="${ACTIVE_VOL_STAGE:-$STAGE_DIR}/.cmd_cap.$$.tmp"
  _rb_cap_to_file "$_ev_tmp" run_sm list-volumes public
  _ev_lrc=$?
  if [ "$_ev_lrc" -ne 0 ]; then
    rm -f "$_ev_tmp" 3<&- 3>&- 2>/dev/null
    log_bridge "ERR EJECT list-volumes rc=$_ev_lrc"; return "$_ev_lrc"
  fi
  if [ "$_ev_mode" = "id" ]; then
    _ev_id=$(RB_VOL="$_ev_want" awk '
      BEGIN { want = ENVIRON["RB_VOL"] }
      { sub(/\r$/, ""); if (NF >= 1 && $1 == want && $1 ~ /^public:[0-9]+[,_][0-9]+$/) { print $1; exit } }
    ' "$_ev_tmp" 3<&- 3>&- </dev/null 2>/dev/null)
  else
    _ev_id=$(RB_UUID="$_ev_want" awk '
      BEGIN { want = tolower(ENVIRON["RB_UUID"]) }
      { sub(/\r$/, ""); if (NF >= 3 && tolower($3) != "null" && tolower($3) == want && $1 ~ /^public:[0-9]+[,_][0-9]+$/) { print $1; exit } }
    ' "$_ev_tmp" 3<&- 3>&- </dev/null 2>/dev/null)
  fi
  rm -f "$_ev_tmp" 3<&- 3>&- 2>/dev/null
  if ! is_strict_public_vol_id "$_ev_id"; then
    log_bridge "ERR EJECT volume not present in public volumes"; return 1
  fi
  _rev_out="$_ev_id"
}

resolve_eject_volume() {
  _resolve_eject_volume_var "$1" || return $?
  printf '%s\n' "$_rev_out"
}

_check_bridge_sdk_afr() {
  _cbs_sdk=""
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -n "${REMOTE_BRIDGE_SDK_INT:-}" ]; then
    _cbs_sdk="$REMOTE_BRIDGE_SDK_INT"
  elif [ -n "${_BRIDGE_SDK_CACHE:-}" ]; then
    _cbs_sdk="$_BRIDGE_SDK_CACHE"
  elif command -v getprop >/dev/null 2>&1; then
    _cbs_sdk=$(getprop ro.build.version.sdk 3<&- 3>&- </dev/null 2>/dev/null)
    _cbs_sdk=${_cbs_sdk%"$CR"}
    case "$_cbs_sdk" in ''|*[!0-9]*) _cbs_sdk="" ;; *) _BRIDGE_SDK_CACHE="$_cbs_sdk" ;; esac
  fi
  if [ -n "$_cbs_sdk" ]; then
    case "$_cbs_sdk" in ''|*[!0-9]*) return 1 ;; esac
    [ "$_cbs_sdk" -ge 33 ] || return 1
  fi
  return 0
}

_awk_match_afr_mode_in_file() {
  _amf_file="$1"; _amf_w="$2"; _amf_h="$3"; _amf_fps="$4"
  [ -s "$_amf_file" ] || return 1
  RB_W="$_amf_w" RB_H="$_amf_h" RB_FPS="$_amf_fps" awk '
    BEGIN {
      want_w = ENVIRON["RB_W"] + 0; want_h = ENVIRON["RB_H"] + 0; want_fps = ENVIRON["RB_FPS"] + 0
      found = 0; skip_disp = 0; bad_adapter = 0; seen_primary_ddi = 0; primary_done = 0; in_dmd = 0
    }
    function check_fps(val,    d) { d = (val + 0) - want_fps; if (d < 0) d = -d; if (d <= 0.01) found = 1 }
    function is_non_phys(s) {
      if (s ~ /(^|[^A-Za-z0-9_])(mType|type)[= ]+(VIRTUAL|WIFI|OVERLAY|UNKNOWN)([^A-Za-z0-9_]|$)/) return 1
      if (s ~ /uniqueId[= ]+[^A-Za-z0-9_]*(virtual|wifi|overlay):/) return 1
      if (s ~ /VirtualDisplay|WifiDisplay|OverlayDisplay/) return 1
      if (s ~ /(^|[^A-Za-z0-9_])(mDisplayId|displayId)[= ]+[1-9][0-9]*([^0-9]|$)/) return 1
      if (s ~ /FLAG_PRIVATE|FLAG_PRESENTATION/ && s !~ /FLAG_DEFAULT_DISPLAY/) return 1
      return 0
    }
    function is_phys_marker(s) {
      if (s ~ /(^|[^A-Za-z0-9_])(mType|type)[= ]+(INTERNAL|EXTERNAL|HDMI)([^A-Za-z0-9_]|$)/) return 1
      if (s ~ /uniqueId[= ]+[^A-Za-z0-9_]*local:/) return 1
      return 0
    }
    {
      sub(/\r$/, "")
      if (found || primary_done) next
      if (/VirtualDisplayAdapter|WifiDisplayAdapter|OverlayDisplayAdapter/) {
        bad_adapter = 1; skip_disp = 1
        if (seen_primary_ddi) primary_done = 1
        next
      }
      if (/LocalDisplayAdapter|Display Devices:/) {
        bad_adapter = 0
        if (seen_primary_ddi) { primary_done = 1; skip_disp = 1; next }
        skip_disp = 0; in_dmd = 0
        if ($0 !~ /(^|[^A-Za-z0-9_])DisplayDeviceInfo\{/) next
      }
      if (/(^|[^A-Za-z0-9_])DisplayDeviceInfo\{/) {
        if (seen_primary_ddi) { primary_done = 1; skip_disp = 1; next }
        if (is_non_phys($0) || (bad_adapter && !is_phys_marker($0))) { skip_disp = 1; next }
        seen_primary_ddi = 1; bad_adapter = 0; in_dmd = 0; skip_disp = 0
      } else if (/Logical Displays|DisplayModeDirector|mSupportedModesByDisplay/ || /(^|[^A-Za-z0-9_])DisplayInfo\{/) {
        if (seen_primary_ddi) { primary_done = 1; skip_disp = 1; next }
        if (/mSupportedModesByDisplay/) {
          in_dmd = 1
          if (is_non_phys($0)) { skip_disp = 1; next }
          if ($0 ~ /(^|[^0-9])0[ ]*->/) { sub(/(^|[^0-9])[1-9][0-9]*[ ]*->.*$/, ""); skip_disp = 0 }
          else { skip_disp = 1; next }
        } else if (/DisplayModeDirector/) {
          in_dmd = 1; skip_disp = 1; next
        } else if (/(^|[^A-Za-z0-9_])DisplayInfo\{/) {
          in_dmd = 0
          if (is_non_phys($0)) { skip_disp = 1; next }
          if ($0 ~ /(^|[^A-Za-z0-9_])(mDisplayId|displayId)[= ]+0([^0-9]|$)/) { skip_disp = 0 }
          else if (bad_adapter) { skip_disp = 1; next }
        } else {
          in_dmd = 0; skip_disp = 0; next
        }
      } else {
        if (is_non_phys($0)) { skip_disp = 1; next }
        if (/^[ ]*Display [1-9][0-9]*:/) { skip_disp = 1; next }
        if (/^[ ]*Display 0:/ && !seen_primary_ddi && !bad_adapter) { skip_disp = 0 }
        if ($0 ~ /(^|[^0-9])[1-9][0-9]*[ ]*->/) {
          if (seen_primary_ddi) primary_done = 1
          skip_disp = 1; next
        }
        if (in_dmd) {
          if ($0 ~ /(^|[^0-9])0[ ]*->/) { skip_disp = 0 }
          else if (/^[ ]*m[A-Z]/) { in_dmd = 0; skip_disp = 1; next }
          else if (skip_disp) { next }
        } else if (!seen_primary_ddi && !bad_adapter && ($0 ~ /(^|[^0-9])0[ ]*->/)) {
          skip_disp = 0
        }
      }
      if (skip_disp) next
      n = split($0, recs, /mMode=\{|\{id=/)
      for (i = 2; i <= n && !found; i++) {
        seg = recs[i]
        b = index(seg, "}")
        if (b > 0) seg = substr(seg, 1, b - 1)
        if (!match(seg, /(^|[^A-Za-z0-9_])width=[0-9]+/)) continue
        kv = substr(seg, RSTART, RLENGTH); sub(/^.*width=/, "", kv); w = kv + 0
        if (!match(seg, /(^|[^A-Za-z0-9_])height=[0-9]+/)) continue
        kv = substr(seg, RSTART, RLENGTH); sub(/^.*height=/, "", kv); h = kv + 0
        if (w != want_w || h != want_h) continue
        if (match(seg, /(^|[^A-Za-z0-9_])(fps|vsyncRate)=[0-9]+(\.[0-9]+)?/)) {
          kv = substr(seg, RSTART, RLENGTH); sub(/^.*=/, "", kv); check_fps(kv)
        }
        if (!found && match(seg, /(^|[^A-Za-z0-9_])alternativeRefreshRates=\[[0-9., ]*\]/)) {
          al = substr(seg, RSTART, RLENGTH); sub(/^.*alternativeRefreshRates=\[/, "", al); sub(/\]$/, "", al)
          m = split(al, rates, /,[ ]*/)
          for (j = 1; j <= m && !found; j++) {
            gsub(/[ ]+/, "", rates[j])
            if (rates[j] ~ /^[0-9]+(\.[0-9]+)?$/) check_fps(rates[j])
          }
        }
      }
    }
    END { exit(found ? 0 : 1) }
  ' "$_amf_file" 3<&- 3>&- </dev/null
}

verify_afr_supported_mode() {
  _am_w="$1"; _am_h="$2"; _am_fps="$3"; _am_alt="${4:-}"
  _VASM_SELECTED_FPS=""
  ensure_volatile_stage_dir || return 1
  _am_tmp="${ACTIVE_VOL_STAGE:-$STAGE_DIR}/.cmd_cap.$$.tmp"
  _rb_cap_to_file "$_am_tmp" run_dumpsys_display
  _am_rc=$?
  if [ "$_am_rc" -ne 0 ] || [ ! -s "$_am_tmp" ]; then
    rm -f "$_am_tmp" 3<&- 3>&- 2>/dev/null
    return 1
  fi
  if _awk_match_afr_mode_in_file "$_am_tmp" "$_am_w" "$_am_h" "$_am_fps"; then
    rm -f "$_am_tmp" 3<&- 3>&- 2>/dev/null
    _VASM_SELECTED_FPS="$_am_fps"
    return 0
  fi
  if [ -n "$_am_alt" ] && _awk_match_afr_mode_in_file "$_am_tmp" "$_am_w" "$_am_h" "$_am_alt"; then
    rm -f "$_am_tmp" 3<&- 3>&- 2>/dev/null
    _VASM_SELECTED_FPS="$_am_alt"
    return 0
  fi
  rm -f "$_am_tmp" 3<&- 3>&- 2>/dev/null
  return 1
}

handle_afr_arg() {
  _ha_arg="$1"
  _ha_invalid=0
  _ha_unsupported=0
  if ! _check_bridge_sdk_afr; then
    _ha_unsupported=1
    return 1
  fi
  case "$_ha_arg" in
    0|auto)
      run_cmd_display clear-user-preferred-display-mode >/dev/null 2>&1
      return $?
      ;;
    24|25|30|50|60)
      _ha_ntsc=""
      case "$_ha_arg" in
        24) _ha_ntsc="23.976" ;;
        30) _ha_ntsc="29.97" ;;
        60) _ha_ntsc="59.94" ;;
      esac
      if ! verify_afr_supported_mode 1920 1080 "$_ha_arg" "$_ha_ntsc"; then
        _ha_unsupported=1
        return 1
      fi
      _ha_use_fps="${_VASM_SELECTED_FPS:-$_ha_arg}"
      run_cmd_display set-user-preferred-display-mode 1920 1080 "$_ha_use_fps" >/dev/null 2>&1
      return $?
      ;;
    *" "*" "*)
      _ha_w=${_ha_arg%%" "*}
      _ha_rest=${_ha_arg#*" "}
      _ha_h=${_ha_rest%%" "*}
      _ha_fps=${_ha_rest#*" "}
      case "$_ha_fps" in
        *" "*) _ha_invalid=1; return 1 ;;
      esac
      case "$_ha_w" in
        ''|0*|*[!0-9]*) _ha_invalid=1; return 1 ;;
      esac
      case "$_ha_h" in
        ''|0*|*[!0-9]*) _ha_invalid=1; return 1 ;;
      esac
      if [ "${#_ha_w}" -gt 4 ] || [ "${#_ha_h}" -gt 4 ]; then
        _ha_invalid=1; return 1
      fi
      if [ "$_ha_w" -lt 640 ] || [ "$_ha_w" -gt 4096 ]; then
        _ha_invalid=1; return 1
      fi
      if [ "$_ha_h" -lt 480 ] || [ "$_ha_h" -gt 2160 ]; then
        _ha_invalid=1; return 1
      fi
      _ha_ff=""
      case "$_ha_fps" in
        *.*.*) _ha_invalid=1; return 1 ;;
        *.*)
          _ha_fi=${_ha_fps%%.*}
          _ha_ff=${_ha_fps#*.}
          case "$_ha_ff" in
            ''|*[!0-9]*) _ha_invalid=1; return 1 ;;
          esac
          if [ "${#_ha_ff}" -gt 6 ]; then
            _ha_invalid=1; return 1
          fi
          ;;
        *)
          _ha_fi="$_ha_fps"
          ;;
      esac
      case "$_ha_fi" in
        ''|0*|*[!0-9]*) _ha_invalid=1; return 1 ;;
      esac
      if [ "${#_ha_fi}" -gt 3 ] || [ "$_ha_fi" -lt 23 ] || [ "$_ha_fi" -gt 120 ]; then
        _ha_invalid=1; return 1
      fi
      if [ "$_ha_fi" -eq 120 ]; then
        case "$_ha_ff" in
          *[1-9]*) _ha_invalid=1; return 1 ;;
        esac
      fi
      if ! verify_afr_supported_mode "$_ha_w" "$_ha_h" "$_ha_fps"; then
        _ha_unsupported=1
        return 1
      fi
      run_cmd_display set-user-preferred-display-mode "$_ha_w" "$_ha_h" "$_ha_fps" >/dev/null 2>&1
      return $?
      ;;
    *)
      _ha_invalid=1
      return 1
      ;;
  esac
}

is_privileged_pkg_uid() {
  _ppu_pkg="$1"
  _ppu_file="$PACKAGES_LIST"
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -n "${REMOTE_BRIDGE_PACKAGES_LIST:-}" ]; then
    _ppu_file="$REMOTE_BRIDGE_PACKAGES_LIST"
  fi
  _split_parent_dir "$_ppu_file"
  [ ! -L "$_spd_out" ] || return 0
  [ -f "$_ppu_file" ] && [ ! -L "$_ppu_file" ] && [ -r "$_ppu_file" ] || return 0
  _ppu_uid=$(RB_PKG="$_ppu_pkg" awk '
    BEGIN { want = ENVIRON["RB_PKG"] }
    {
      sub(/\r$/, "")
      if (NF >= 2 && $1 == want && $2 ~ /^[0-9]+$/) {
        print ($2 + 0)
        exit
      }
    }
  ' "$_ppu_file" 3<&- 3>&- </dev/null 2>/dev/null) || return 0
  case "$_ppu_uid" in
    ''|*[!0-9]*) return 0 ;;
  esac
  [ $((_ppu_uid % 100000)) -lt 10000 ]
}

dispatch_command() {
  _dc_line="$1"
  case "$_dc_line" in
    *"$CR") _dc_line=${_dc_line%"$CR"} ;;
  esac

  [ -n "$_dc_line" ] || return 0
  if [ "${#_dc_line}" -gt 128 ]; then
    log_bridge "REJECT oversized line len=${#_dc_line}"
    return 1
  fi
  case "$_dc_line" in
    *[!' '-'~']*)
      log_bridge "REJECT control/non-ascii bytes"
      return 1
      ;;
  esac

  _dc_has_space=0
  case "$_dc_line" in
    *" "*)
      _dc_has_space=1
      _dc_cmd=${_dc_line%%" "*}
      _dc_arg=${_dc_line#*" "}
      ;;
    *)
      _dc_cmd="$_dc_line"
      _dc_arg=""
      ;;
  esac

  case "$_dc_cmd" in
    KEY)
      case "$_dc_arg" in
        ''|0*|*[!0-9]*)
          log_bridge "REJECT KEY invalid arg"
          return 1
          ;;
      esac
      if [ "${#_dc_arg}" -gt 3 ] || [ "$_dc_arg" -lt 1 ] || [ "$_dc_arg" -gt 300 ]; then
        log_bridge "REJECT KEY out of range"
        return 1
      fi
      run_input keyevent "$_dc_arg" >/dev/null 2>&1
      _dc_rc=$?
      [ "$_dc_rc" -ne 0 ] && log_bridge "ERR KEY rc=$_dc_rc"
      return "$_dc_rc"
      ;;

    PASTE)
      handle_paste "$_dc_has_space" "$_dc_arg"
      return $?
      ;;

    SLEEP)
      if [ "$_dc_has_space" -ne 0 ] || [ -n "$_dc_arg" ]; then
        log_bridge "REJECT SLEEP unexpected arg"
        return 1
      fi
      run_input keyevent 223 >/dev/null 2>&1
      _dc_rc=$?
      [ "$_dc_rc" -ne 0 ] && log_bridge "ERR SLEEP rc=$_dc_rc"
      return "$_dc_rc"
      ;;

    WAKE)
      if [ "$_dc_has_space" -ne 0 ] || [ -n "$_dc_arg" ]; then
        log_bridge "REJECT WAKE unexpected arg"
        return 1
      fi
      run_input keyevent 224 >/dev/null 2>&1
      _dc_rc=$?
      [ "$_dc_rc" -ne 0 ] && log_bridge "ERR WAKE rc=$_dc_rc"
      return "$_dc_rc"
      ;;

    FORCESTOP)
      case "$_dc_arg" in
        ''|.*|*.|*..*|[0-9]*|*.[0-9]*|*[!a-zA-Z0-9._]*)
          log_bridge "REJECT FORCESTOP invalid pkg"
          return 1
          ;;
        *.*) ;;
        *)
          log_bridge "REJECT FORCESTOP missing dot"
          return 1
          ;;
      esac
      _dc_pkg_lc=$(printf '%s' "$_dc_arg" | tr '[:upper:]' '[:lower:]' 3<&- 3>&-)
      case "$_dc_pkg_lc" in
        android|system|com.android.systemui|com.will.ambienthome|com.android.bluetooth|com.android.shell|com.android.networkstack|com.android.networkstack.tethering|com.google.android.networkstack|com.google.android.networkstack.tethering|com.android.providers.settings|com.android.wifi.resources|com.android.keychain|com.android.bootfix|com.android.changeled|com.example.changeled|com.android.inputmethod.latin|com.android.tv.settings|com.android.settings|com.rockchip.settings|com.android.permissioncontroller|com.google.android.permissioncontroller|com.android.packageinstaller|com.google.android.packageinstaller|com.android.phone|com.android.providers.telephony|com.android.providers.media.module)
          log_bridge "REJECT FORCESTOP protected pkg=$_dc_arg"
          return 1
          ;;
      esac
      if is_privileged_pkg_uid "$_dc_arg"; then
        log_bridge "REJECT FORCESTOP privileged uid pkg=$_dc_arg"
        return 1
      fi
      run_am force-stop "$_dc_arg" >/dev/null 2>&1
      _dc_rc=$?
      [ "$_dc_rc" -ne 0 ] && log_bridge "ERR FORCESTOP rc=$_dc_rc"
      return "$_dc_rc"
      ;;

    AFR)
      handle_afr_arg "$_dc_arg"
      _dc_rc=$?
      if [ "$_dc_rc" -ne 0 ]; then
        if [ "${_ha_invalid:-0}" -eq 1 ]; then
          log_bridge "REJECT AFR invalid arg"
        elif [ "${_ha_unsupported:-0}" -eq 1 ]; then
          log_bridge "REJECT AFR unsupported mode"
        else
          log_bridge "ERR AFR rc=$_dc_rc"
        fi
      fi
      return "$_dc_rc"
      ;;

    EJECT)
      case "$_dc_arg" in
        ''|[!a-zA-Z0-9]*|*..*|*[!a-zA-Z0-9:._,-]*)
          log_bridge "REJECT EJECT invalid vol"
          return 1
          ;;
        [Ee][Mm][Uu][Ll][Aa][Tt][Ee][Dd]|[Ee][Mm][Uu][Ll][Aa][Tt][Ee][Dd]:*|[Pp][Rr][Ii][Vv][Aa][Tt][Ee]|[Pp][Rr][Ii][Vv][Aa][Tt][Ee]:*|[Ss][Tt][Uu][Bb]|[Ss][Tt][Uu][Bb]:*)
          log_bridge "REJECT EJECT protected vol=$_dc_arg"
          return 1
          ;;
      esac
      if [ "${#_dc_arg}" -gt 64 ]; then
        log_bridge "REJECT EJECT oversized vol"
        return 1
      fi
      _resolve_eject_volume_var "$_dc_arg"
      _dc_rc=$?
      _dc_vol="$_rev_out"
      if [ "$_dc_rc" -ne 0 ]; then
        if [ "$_dc_rc" -ne 1 ]; then
          log_bridge "ERR EJECT rc=$_dc_rc"
        fi
        return "$_dc_rc"
      fi
      if ! is_strict_public_vol_id "$_dc_vol"; then
        log_bridge "REJECT EJECT non-public resolved vol"
        return 1
      fi
      run_sm unmount "$_dc_vol" >/dev/null 2>&1
      _dc_rc=$?
      [ "$_dc_rc" -ne 0 ] && log_bridge "ERR EJECT rc=$_dc_rc"
      return "$_dc_rc"
      ;;

    SCREENSHOT)
      if [ "$_dc_has_space" -ne 0 ] || [ -n "$_dc_arg" ]; then
        log_bridge "REJECT SCREENSHOT unexpected arg"
        return 1
      fi
      handle_screenshot
      return $?
      ;;

    HEALTH)
      if [ "$_dc_has_space" -ne 0 ] || [ -n "$_dc_arg" ]; then
        log_bridge "REJECT HEALTH unexpected arg"
        return 1
      fi
      handle_health
      return $?
      ;;

    TRIM_CACHES)
      if [ "$_dc_has_space" -ne 0 ] || [ -n "$_dc_arg" ]; then
        log_bridge "REJECT TRIM_CACHES unexpected arg"
        return 1
      fi
      handle_trim_caches
      return $?
      ;;

    REBOOT)
      if [ "$_dc_has_space" -ne 0 ] || [ -n "$_dc_arg" ]; then
        log_bridge "REJECT REBOOT unexpected arg"
        return 1
      fi
      handle_reboot
      return $?
      ;;

    *)
      log_bridge "REJECT unknown command"
      return 1
      ;;
  esac
}

is_bridge_pid_alive() {
  _bp_pid="$1"
  case "$_bp_pid" in
    ''|0*|*[!0-9]*) return 1 ;;
  esac
  [ "$_bp_pid" -ge 2 ] 2>/dev/null || return 1
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -n "${REMOTE_BRIDGE_PID_CHECK_CMD:-}" ]; then
    "$REMOTE_BRIDGE_PID_CHECK_CMD" "$_bp_pid" 3<&- 3>&- </dev/null
    return $?
  fi
  kill -0 "$_bp_pid" 2>/dev/null || return 1
  if [ -d "/proc/$$" ]; then
    if [ -r "/proc/$_bp_pid/stat" ]; then
      _bp_stat=$(cat "/proc/$_bp_pid/stat" 3<&- 3>&- 2>/dev/null)
      _bp_after=${_bp_stat##*') '}
      case "$_bp_after" in
        Z*) return 1 ;;
      esac
    fi
    [ -r "/proc/$_bp_pid/cmdline" ] || return 1
    _bp_cmd=$(tr '\0' ' ' < "/proc/$_bp_pid/cmdline" 3<&- 3>&- 2>/dev/null)
    [ -n "$_bp_cmd" ] || return 1
    case "$_bp_cmd" in
      *remote_bridge*) return 0 ;;
      *) return 1 ;;
    esac
  fi
  return 0
}

_lock_stat_ino() {
  _lsi_raw=$(stat -c '%d:%i' "$1" 3<&- 3>&- </dev/null 2>/dev/null) || return 1
  case "$_lsi_raw" in
    ''|*:*:*) return 1 ;;
    *:*)
      _lsi_d=${_lsi_raw%%:*}
      _lsi_i=${_lsi_raw#*:}
      case "${_lsi_d}${_lsi_i}" in
        ''|*[!0-9]*) return 1 ;;
      esac
      [ -n "$_lsi_d" ] && [ -n "$_lsi_i" ] || return 1
      printf '%s\n' "$_lsi_raw"
      return 0
      ;;
    *) return 1 ;;
  esac
}

_read_lock_owner() {
  _lo_pid=""
  _lo_boot=""
  [ -f "$1" ] && [ ! -L "$1" ] || return 1
  _rlo_raw=""
  IFS= read -r _rlo_raw < "$1" 2>/dev/null || true
  _rlo_raw=${_rlo_raw%"$CR"}
  case "$_rlo_raw" in
    *" "*)
      _lo_pid=${_rlo_raw%%" "*}
      _lo_boot=${_rlo_raw#*" "}
      _lo_boot=${_lo_boot%%" "*}
      ;;
    *)
      _lo_pid="$_rlo_raw"
      _lo_boot=""
      ;;
  esac
  case "$_lo_pid" in
    ''|0*|*[!0-9]*) _lo_pid=""; _lo_boot=""; return 1 ;;
  esac
  case "$_lo_boot" in
    ''|unknown) ;;
    *[!0-9a-fA-F-]*) _lo_boot="" ;;
  esac
  return 0
}

_is_lock_owner_alive() {
  _loa_pid="$1"
  _loa_boot="${2:-}"
  case "$_loa_pid" in ''|0*|*[!0-9]*) return 1 ;; esac
  [ "$_loa_pid" != "$$" ] || return 1
  _read_boot_id_var
  if [ -n "$_loa_boot" ] && [ "$_loa_boot" != "unknown" ] && \
     [ -n "${_BOOT_ID_CACHE:-}" ] && [ "$_BOOT_ID_CACHE" != "unknown" ] && \
     [ "$_loa_boot" != "$_BOOT_ID_CACHE" ]; then
    return 1
  fi
  is_bridge_pid_alive "$_loa_pid"
}

_write_lock_owner_atomic() {
  _wlo_dir="$1"
  _wlo_ino="$2"
  [ -n "$_wlo_ino" ] || return 1
  _wlo_cur=$(_lock_stat_ino "$_wlo_dir") || return 1
  [ "$_wlo_cur" = "$_wlo_ino" ] || return 1
  if [ -e "$_wlo_dir/owner" ] || [ -L "$_wlo_dir/owner" ]; then
    return 1
  fi
  _read_boot_id_var
  _wlo_val="$$ ${_BOOT_ID_CACHE:-unknown}"
  _wlo_tmp="$_wlo_dir/.owner.$$.tmp"
  rm -f "$_wlo_tmp" 3<&- 3>&- 2>/dev/null || true
  if [ -e "$_wlo_tmp" ] || [ -L "$_wlo_tmp" ]; then
    return 1
  fi
  if ! (set -C; umask 077; printf '%s\n' "$_wlo_val" > "$_wlo_tmp") 3<&- 3>&- </dev/null 2>/dev/null; then
    _wlo_cur=$(_lock_stat_ino "$_wlo_dir") || _wlo_cur=""
    if [ "$_wlo_cur" = "$_wlo_ino" ]; then rm -f "$_wlo_tmp" 3<&- 3>&- 2>/dev/null || true; fi
    return 1
  fi
  _wlo_cur=$(_lock_stat_ino "$_wlo_dir") || { return 1; }
  if [ "$_wlo_cur" != "$_wlo_ino" ] || [ -e "$_wlo_dir/owner" ] || [ -L "$_wlo_dir/owner" ]; then
    if [ "$_wlo_cur" = "$_wlo_ino" ]; then rm -f "$_wlo_tmp" 3<&- 3>&- 2>/dev/null || true; fi
    return 1
  fi
  if ln "$_wlo_tmp" "$_wlo_dir/owner" 3<&- 3>&- 2>/dev/null; then
    _wlo_cur=$(_lock_stat_ino "$_wlo_dir") || _wlo_cur=""
    if [ "$_wlo_cur" = "$_wlo_ino" ]; then rm -f "$_wlo_tmp" 3<&- 3>&- 2>/dev/null || true; fi
  else
    _wlo_cur=$(_lock_stat_ino "$_wlo_dir") || return 1
    if [ "$_wlo_cur" != "$_wlo_ino" ] || [ -e "$_wlo_dir/owner" ] || [ -L "$_wlo_dir/owner" ]; then
      if [ "$_wlo_cur" = "$_wlo_ino" ]; then rm -f "$_wlo_tmp" 3<&- 3>&- 2>/dev/null || true; fi
      return 1
    fi
    if ! { mv -n -T -- "$_wlo_tmp" "$_wlo_dir/owner"; } 3<&- 3>&- </dev/null 2>/dev/null; then
      _wlo_cur=$(_lock_stat_ino "$_wlo_dir") || _wlo_cur=""
      if [ "$_wlo_cur" = "$_wlo_ino" ]; then rm -f "$_wlo_tmp" 3<&- 3>&- 2>/dev/null || true; fi
      return 1
    fi
    _wlo_cur=$(_lock_stat_ino "$_wlo_dir") || _wlo_cur=""
    if [ "$_wlo_cur" = "$_wlo_ino" ] && { [ -e "$_wlo_tmp" ] || [ -L "$_wlo_tmp" ]; }; then
      rm -f "$_wlo_tmp" 3<&- 3>&- 2>/dev/null || true
    fi
  fi
  _wlo_post=$(_lock_stat_ino "$_wlo_dir") || return 1
  [ "$_wlo_post" = "$_wlo_ino" ] || return 1
  if _read_lock_owner "$_wlo_dir/owner" && [ "$_lo_pid" = "$$" ]; then
    if [ -z "$_lo_boot" ] || [ "$_lo_boot" = "unknown" ] || [ "$_lo_boot" = "${_BOOT_ID_CACHE:-unknown}" ]; then
      return 0
    fi
  fi
  return 1
}

_trash_bridge_lockdir() {
  _tbl_dir="$1"
  _tbl_trash="${_tbl_dir}.trash.$$"
  rm -rf "$_tbl_trash" 3<&- 3>&- 2>/dev/null || true
  if [ -d "$_tbl_dir" ] && [ ! -L "$_tbl_dir" ] && { mv -T -- "$_tbl_dir" "$_tbl_trash"; } 3<&- 3>&- </dev/null 2>/dev/null; then
    ACTIVE_BRIDGE_TRASH="$_tbl_trash"
    rm -f "$_tbl_trash/owner" "$_tbl_trash"/.owner.*.tmp 3<&- 3>&- 2>/dev/null || true
    rmdir "$_tbl_trash" 3<&- 3>&- 2>/dev/null || true
    ACTIVE_BRIDGE_TRASH=""
    return 0
  fi
  return 1
}

_release_lockdir_owned() {
  _rlo_dir="$1"
  _rlo_exp_ino="$2"
  if [ -n "$_rlo_exp_ino" ] && [ -d "$_rlo_dir" ] && [ ! -L "$_rlo_dir" ]; then
    _rlo_cur_ino=$(_lock_stat_ino "$_rlo_dir") || _rlo_cur_ino=""
    if [ -n "$_rlo_cur_ino" ] && [ "$_rlo_cur_ino" = "$_rlo_exp_ino" ]; then
      rm -f "$_rlo_dir/.owner.$$.tmp" 3<&- 3>&- 2>/dev/null || true
      if _read_lock_owner "$_rlo_dir/owner" && [ "$_lo_pid" = "$$" ]; then
        _read_boot_id_var
        if [ -z "$_lo_boot" ] || [ "$_lo_boot" = "unknown" ] || \
           [ -z "${_BOOT_ID_CACHE:-}" ] || [ "$_BOOT_ID_CACHE" = "unknown" ] || \
           [ "$_lo_boot" = "$_BOOT_ID_CACHE" ]; then
          rm -f "$_rlo_dir/owner" 3<&- 3>&- 2>/dev/null || true
          rmdir "$_rlo_dir" 3<&- 3>&- 2>/dev/null || true
        fi
      fi
    fi
  fi
}

_cleanup_empty_lockdir_if_same_ino() {
  _cel_dir="$1"
  _cel_exp_ino="$2"
  [ -n "$_cel_exp_ino" ] && [ -d "$_cel_dir" ] && [ ! -L "$_cel_dir" ] || return 0
  _cel_cur=$(_lock_stat_ino "$_cel_dir") || return 0
  if [ "$_cel_cur" = "$_cel_exp_ino" ]; then
    rm -f "$_cel_dir/.owner.$$.tmp" 3<&- 3>&- 2>/dev/null || true
    if [ ! -e "$_cel_dir/owner" ] && [ ! -L "$_cel_dir/owner" ]; then
      rmdir "$_cel_dir" 3<&- 3>&- 2>/dev/null || true
    fi
  fi
}

release_bridge_lock() {
  _rbl_dir="${ACTIVE_BRIDGE_LOCK:-$STAGE_DIR/.bridge.lock}"
  _release_lockdir_owned "$_rbl_dir" "${ACTIVE_BRIDGE_LOCK_INO:-}"
  _cleanup_empty_lockdir_if_same_ino "$_rbl_dir" "${ACTIVE_BRIDGE_LOCK_INO:-}"
  ACTIVE_BRIDGE_LOCK=""
  ACTIVE_BRIDGE_LOCK_INO=""
  BRIDGE_LOCK_HELD=0
}

_release_bridge_reap() {
  _release_lockdir_owned "$1" "${ACTIVE_BRIDGE_REAP_INO:-}"
  _cleanup_empty_lockdir_if_same_ino "$1" "${ACTIVE_BRIDGE_REAP_INO:-}"
  ACTIVE_BRIDGE_REAP=""
  ACTIVE_BRIDGE_REAP_INO=""
}

_release_bridge_gc() {
  _release_lockdir_owned "$1" "${ACTIVE_BRIDGE_GC_INO:-}"
  _cleanup_empty_lockdir_if_same_ino "$1" "${ACTIVE_BRIDGE_GC_INO:-}"
  ACTIVE_BRIDGE_GC=""
  ACTIVE_BRIDGE_GC_INO=""
}

_try_clear_bridge_reap() {
  _tcbr_reap="$1"
  _tcbr_gc="${_tcbr_reap}.gc"
  if [ -L "$_tcbr_gc" ]; then
    return 1
  fi
  if [ ! -e "$_tcbr_reap" ] && [ ! -L "$_tcbr_reap" ]; then
    _bl_reap_stale=0
    _bl_reap_ino=""
    _bl_gc_stale=0
    _bl_gc_ino=""
    return 0
  fi
  if [ -L "$_tcbr_reap" ]; then
    return 1
  fi
  if [ ! -d "$_tcbr_reap" ]; then
    rm -f "$_tcbr_reap" 3<&- 3>&- 2>/dev/null || true
    _bl_reap_stale=0
    _bl_reap_ino=""
    _bl_gc_stale=0
    _bl_gc_ino=""
    return 0
  fi
  _tcbr_ino=$(_lock_stat_ino "$_tcbr_reap") || {
    _bl_reap_stale=0
    _bl_reap_ino=""
    return 0
  }
  if _read_lock_owner "$_tcbr_reap/owner"; then
    if _is_lock_owner_alive "$_lo_pid" "$_lo_boot"; then
      _bl_reap_stale=0
      _bl_reap_ino=""
      _bl_gc_stale=0
      _bl_gc_ino=""
    elif [ "$_tcbr_ino" != "$_bl_reap_ino" ]; then
      _bl_reap_stale=1
      _bl_reap_ino="$_tcbr_ino"
    else
      _bl_reap_stale=$((_bl_reap_stale + 1))
    fi
  else
    if [ "$_tcbr_ino" != "$_bl_reap_ino" ]; then
      _bl_reap_stale=1
      _bl_reap_ino="$_tcbr_ino"
    else
      _bl_reap_stale=$((_bl_reap_stale + 1))
    fi
  fi
  if [ "$_bl_reap_stale" -ge 8 ] && [ -n "$_bl_reap_ino" ] && [ -d "$_tcbr_reap" ] && [ ! -L "$_tcbr_reap" ]; then
    if [ -L "$_tcbr_gc" ]; then
      return 1
    fi
    if [ -e "$_tcbr_gc" ] && [ ! -d "$_tcbr_gc" ]; then
      rm -f "$_tcbr_gc" 3<&- 3>&- 2>/dev/null || true
    fi
    if [ ! -L "$_tcbr_gc" ] && (umask 077; mkdir "$_tcbr_gc") 3<&- 3>&- </dev/null 2>/dev/null; then
      _tcbr_gc_ino=$(_lock_stat_ino "$_tcbr_gc") || _tcbr_gc_ino=""
      if [ -z "$_tcbr_gc_ino" ]; then
        rmdir "$_tcbr_gc" 3<&- 3>&- 2>/dev/null || true
        return 0
      fi
      ACTIVE_BRIDGE_GC="$_tcbr_gc"
      ACTIVE_BRIDGE_GC_INO="$_tcbr_gc_ino"
      if _write_lock_owner_atomic "$_tcbr_gc" "$_tcbr_gc_ino"; then
        _tcbr_cino=$(_lock_stat_ino "$_tcbr_reap") || _tcbr_cino=""
        if [ -n "$_tcbr_cino" ] && [ "$_tcbr_cino" = "$_bl_reap_ino" ]; then
          _trash_bridge_lockdir "$_tcbr_reap" || true
        fi
        _release_bridge_gc "$_tcbr_gc"
        _bl_reap_stale=0
        _bl_reap_ino=""
        _bl_gc_stale=0
        _bl_gc_ino=""
        return 0
      fi
      _release_bridge_gc "$_tcbr_gc"
      return 0
    fi
    # .reap.gc already exists — verify whether its holder is alive or orphaned
    if [ -L "$_tcbr_gc" ]; then
      return 1
    fi
    if [ -e "$_tcbr_gc" ] && [ ! -d "$_tcbr_gc" ]; then
      rm -f "$_tcbr_gc" 3<&- 3>&- 2>/dev/null || true
      _bl_gc_stale=0
      _bl_gc_ino=""
      return 0
    fi
    if [ -d "$_tcbr_gc" ]; then
      _tcbr_gino=$(_lock_stat_ino "$_tcbr_gc") || _tcbr_gino=""
      if [ -n "$_tcbr_gino" ]; then
        if _read_lock_owner "$_tcbr_gc/owner"; then
          if _is_lock_owner_alive "$_lo_pid" "$_lo_boot"; then
            _bl_gc_stale=0
            _bl_gc_ino=""
          elif [ "$_tcbr_gino" != "$_bl_gc_ino" ]; then
            _bl_gc_stale=1
            _bl_gc_ino="$_tcbr_gino"
          else
            _bl_gc_stale=$((_bl_gc_stale + 1))
          fi
        else
          if [ "$_tcbr_gino" != "$_bl_gc_ino" ]; then
            _bl_gc_stale=1
            _bl_gc_ino="$_tcbr_gino"
          else
            _bl_gc_stale=$((_bl_gc_stale + 1))
          fi
        fi
        if [ "$_bl_gc_stale" -ge 4 ] && [ -n "$_bl_gc_ino" ]; then
          _tcbr_gc_chk=$(_lock_stat_ino "$_tcbr_gc") || _tcbr_gc_chk=""
          if [ -n "$_tcbr_gc_chk" ] && [ "$_tcbr_gc_chk" = "$_bl_gc_ino" ]; then
            _tcbr_gc_live=0
            if _read_lock_owner "$_tcbr_gc/owner" && _is_lock_owner_alive "$_lo_pid" "$_lo_boot"; then
              _tcbr_gc_live=1
            fi
            if [ "$_tcbr_gc_live" -eq 0 ]; then
              _trash_bridge_lockdir "$_tcbr_gc" || true
              _bl_gc_stale=0
              _bl_gc_ino=""
            fi
          fi
        fi
      fi
    fi
  fi
  return 0
}

_enter_bridge_reap() {
  _ebr="$1"
  if [ -L "$_ebr" ] || [ -L "${_ebr}.gc" ]; then log_bridge "ERR refusing symlink bridge reap"; return 2; fi
  if [ -e "$_ebr" ] && [ ! -d "$_ebr" ]; then rm -f "$_ebr" 3<&- 3>&- 2>/dev/null || true; fi
  if (umask 077; mkdir "$_ebr") 3<&- 3>&- </dev/null 2>/dev/null; then
    _ebr_ino=$(_lock_stat_ino "$_ebr") || _ebr_ino=""
    if [ -z "$_ebr_ino" ]; then rmdir "$_ebr" 3<&- 3>&- 2>/dev/null || true; return 1; fi
    ACTIVE_BRIDGE_REAP="$_ebr"
    ACTIVE_BRIDGE_REAP_INO="$_ebr_ino"
    if _write_lock_owner_atomic "$_ebr" "$_ebr_ino"; then return 0; fi
    _cleanup_empty_lockdir_if_same_ino "$_ebr" "$_ebr_ino"
    _release_bridge_reap "$_ebr"
    return 1
  fi
  _try_clear_bridge_reap "$_ebr" || { log_bridge "ERR refusing symlink bridge reap"; return 2; }
  return 1
}

acquire_bridge_lock() {
  ensure_stage_dir || { log_bridge "ERR cannot prepare stage dir for singleton lock"; return 1; }
  _bl_lock="$STAGE_DIR/.bridge.lock"; _bl_reap="${_bl_lock}.reap"
  _bl_try=0; _bl_stale=""; _bl_empty=0; _bl_empty_ino=""; _bl_reap_stale=0; _bl_reap_ino=""; _bl_gc_stale=0; _bl_gc_ino=""
  while [ "$_bl_try" -lt 60 ]; do
    if [ -L "$_bl_lock" ]; then log_bridge "ERR refusing symlink bridge lock"; return 1; fi
    if [ -e "$_bl_lock" ] && [ ! -d "$_bl_lock" ]; then
      rm -f "$_bl_lock" 3<&- 3>&- 2>/dev/null || true; _bl_try=$((_bl_try + 1)); continue
    fi
    if (umask 077; mkdir "$_bl_lock") 3<&- 3>&- </dev/null 2>/dev/null; then
      _bl_my_ino=$(_lock_stat_ino "$_bl_lock") || _bl_my_ino=""
      if [ -z "$_bl_my_ino" ]; then
        rmdir "$_bl_lock" 3<&- 3>&- 2>/dev/null || true; log_bridge "ERR failed stat on bridge lockdir"; return 1
      fi
      ACTIVE_BRIDGE_LOCK="$_bl_lock"; ACTIVE_BRIDGE_LOCK_INO="$_bl_my_ino"
      if _write_lock_owner_atomic "$_bl_lock" "$_bl_my_ino"; then BRIDGE_LOCK_HELD=1; return 0; fi
      _cleanup_empty_lockdir_if_same_ino "$_bl_lock" "$_bl_my_ino"
      ACTIVE_BRIDGE_LOCK=""; ACTIVE_BRIDGE_LOCK_INO=""; BRIDGE_LOCK_HELD=0
      log_bridge "ERR failed writing bridge lock owner"; return 1
    fi
    _bl_ow=""; _bl_ob=""; _bl_bad_ow=0
    if _read_lock_owner "$_bl_lock/owner"; then
      _bl_ow="$_lo_pid"; _bl_ob="$_lo_boot"
    elif [ -f "$_bl_lock/owner" ] || [ -L "$_bl_lock/owner" ]; then
      _bl_bad_ow=1
    fi
    if [ -n "$_bl_ow" ] || [ "$_bl_bad_ow" -eq 1 ]; then
      _bl_empty=0; _bl_empty_ino=""
      if [ -n "$_bl_ow" ] && [ "$_bl_ow" = "$$" ] && [ "${BRIDGE_LOCK_HELD:-0}" -eq 1 ]; then
        _bl_self_ino=$(_lock_stat_ino "$_bl_lock") || return 1
        if [ -n "${ACTIVE_BRIDGE_LOCK_INO:-}" ] && [ "$_bl_self_ino" = "$ACTIVE_BRIDGE_LOCK_INO" ]; then
          ACTIVE_BRIDGE_LOCK="$_bl_lock"; ACTIVE_BRIDGE_LOCK_INO="$_bl_self_ino"; BRIDGE_LOCK_HELD=1; return 0
        fi
      fi
      if [ -n "$_bl_ow" ] && _is_lock_owner_alive "$_bl_ow" "$_bl_ob"; then log_bridge "ERR bridge already running (pid=$_bl_ow)"; return 1; fi
      _bl_cino0=$(_lock_stat_ino "$_bl_lock") || _bl_cino0=""
      _bl_ow_sig="${_bl_ow:-corrupt}:${_bl_ob}:${_bl_cino0}"
      if [ -n "$_bl_cino0" ] && [ "$_bl_ow_sig" = "$_bl_stale" ]; then
        _enter_bridge_reap "$_bl_reap"; _bl_rrc=$?
        [ "$_bl_rrc" -eq 2 ] && return 1
        if [ "$_bl_rrc" -eq 0 ]; then
          _bl_chk=""; _bl_chkb=""; _bl_chk_bad=0; _bl_chk_ino=$(_lock_stat_ino "$_bl_lock") || _bl_chk_ino=""
          if [ -d "$_bl_lock" ] && [ ! -L "$_bl_lock" ]; then
            if _read_lock_owner "$_bl_lock/owner"; then _bl_chk="$_lo_pid"; _bl_chkb="$_lo_boot"
            elif [ -f "$_bl_lock/owner" ] || [ -L "$_bl_lock/owner" ]; then _bl_chk_bad=1; fi
          fi
          if [ "${_bl_chk:-corrupt}:${_bl_chkb}:${_bl_chk_ino}" = "$_bl_ow_sig" ] && \
             { [ "$_bl_chk_bad" -eq 1 ] || { [ -n "$_bl_chk" ] && ! _is_lock_owner_alive "$_bl_chk" "$_bl_chkb"; }; }; then
            log_bridge "WARN recovering stale bridge lock (old_pid=${_bl_ow:-corrupt})"
            _trash_bridge_lockdir "$_bl_lock" || true
          fi
          _release_bridge_reap "$_bl_reap"
          _bl_reap_stale=0; _bl_reap_ino=""; _bl_gc_stale=0; _bl_gc_ino=""; _bl_stale=""; _bl_try=$((_bl_try + 1)); continue
        fi
      else
        _bl_stale="$_bl_ow_sig"
      fi
    else
      _bl_stale=""
      _bl_ino=$(_lock_stat_ino "$_bl_lock") || _bl_ino=""
      if [ -z "$_bl_ino" ]; then _bl_empty=0; _bl_empty_ino=""
      elif [ "$_bl_ino" != "$_bl_empty_ino" ]; then _bl_empty=1; _bl_empty_ino="$_bl_ino"
      else _bl_empty=$((_bl_empty + 1)); fi
      if [ "$_bl_empty" -ge 8 ] && [ -n "$_bl_empty_ino" ]; then
        _enter_bridge_reap "$_bl_reap"; _bl_rrc=$?
        [ "$_bl_rrc" -eq 2 ] && return 1
        if [ "$_bl_rrc" -eq 0 ]; then
          _bl_cino=$(_lock_stat_ino "$_bl_lock") || _bl_cino=""
          if [ -d "$_bl_lock" ] && [ ! -L "$_bl_lock" ] && [ ! -e "$_bl_lock/owner" ] && [ ! -L "$_bl_lock/owner" ] && \
             [ -n "$_bl_cino" ] && [ "$_bl_cino" = "$_bl_empty_ino" ]; then
            rmdir "$_bl_lock" 3<&- 3>&- 2>/dev/null || true
          fi
          _release_bridge_reap "$_bl_reap"
          _bl_reap_stale=0; _bl_reap_ino=""; _bl_gc_stale=0; _bl_gc_ino=""; _bl_empty=0; _bl_empty_ino=""; _bl_try=$((_bl_try + 1)); continue
        fi
      fi
    fi
    sleep 0.1 3<&- 3>&- 2>/dev/null || sleep 1 3<&- 3>&-
    _bl_try=$((_bl_try + 1))
  done
  log_bridge "ERR bridge singleton lock busy"
  return 1
}

sweep_orphan_stage_entries() {
  [ "${BRIDGE_LOCK_HELD:-0}" -eq 1 ] || return 0
  [ -d "$STAGE_DIR" ] && [ ! -L "$STAGE_DIR" ] || return 0
  for _sw_p in "$STAGE_DIR"/.*.tmp "$STAGE_DIR"/*.tmp "$STAGE_DIR"/.bridge.lock*.trash.*; do
    [ -e "$_sw_p" ] || [ -L "$_sw_p" ] || continue
    [ -L "$_sw_p" ] && continue
    _sw_bn=${_sw_p##*/}
    _sw_pid=""
    case "$_sw_bn" in
      *.tmp)
        _sw_pre=${_sw_bn%.tmp}
        _sw_pid=${_sw_pre##*.}
        ;;
      *.trash.*)
        _sw_pid=${_sw_bn##*.trash.}
        ;;
    esac
    case "$_sw_pid" in ''|0*|*[!0-9]*) continue ;; esac
    [ "$_sw_pid" != "$$" ] || continue
    if is_bridge_pid_alive "$_sw_pid"; then
      continue
    fi
    if [ -d "$_sw_p" ] && [ ! -L "$_sw_p" ]; then
      case "$_sw_bn" in
        .bridge.lock*.trash.*)
          _clean_own_trash_dir "$_sw_p"
          ;;
        .files_dir.*.tmp|.mv_probe_d.*.tmp)
          rmdir "$_sw_p" 3<&- 3>&- 2>/dev/null || true
          ;;
      esac
    elif [ ! -L "$_sw_p" ]; then
      rm -f "$_sw_p" 3<&- 3>&- 2>/dev/null || true
    fi
  done
}

_clean_own_trash_dir() {
  _ctd="$1"
  if [ -d "$_ctd" ] && [ ! -L "$_ctd" ]; then
    rm -f "$_ctd/owner" "$_ctd"/.owner.*.tmp 3<&- 3>&- 2>/dev/null || true
    rmdir "$_ctd" 3<&- 3>&- 2>/dev/null || true
  fi
}

# shellcheck disable=SC2329
cleanup_bridge_state() {
  trap - EXIT
  trap '' INT TERM HUP
  command exec 3<&- 3>&- 4<&- 4>&- 2>/dev/null || true
  if [ -n "${ACTIVE_PROBE_PID:-}" ]; then
    _cbp_pf="$STAGE_DIR/.probe_rdr_p.$$.tmp"
    if [ -f "$_cbp_pf" ] && [ ! -L "$_cbp_pf" ]; then
      _cbp_ch=""
      IFS= read -r _cbp_ch < "$_cbp_pf" 2>/dev/null || true
      case "$_cbp_ch" in ''|0*|*[!0-9]*) ;; *) _kill_pid_with_escalation "$_cbp_ch" ;; esac
    fi
    _kill_pid_with_escalation "$ACTIVE_PROBE_PID"
    ACTIVE_PROBE_PID=""
  fi
  if [ -n "${ACTIVE_CMD_PID:-}" ]; then
    _kill_pid_with_escalation "$ACTIVE_CMD_PID"
    ACTIVE_CMD_PID=""
  fi
  if [ -n "${ACTIVE_SLEEP_PID:-}" ]; then
    _kill_pid_with_escalation "$ACTIVE_SLEEP_PID"
    ACTIVE_SLEEP_PID=""
  fi
  if [ -n "${ACTIVE_READ_PID:-}" ]; then
    _kill_pid_with_escalation "$ACTIVE_READ_PID"
    ACTIVE_READ_PID=""
  fi
  rm -rf "$STAGE_DIR/.files_dir.$$.tmp" "$STAGE_DIR/.mv_probe_d.$$.tmp" 3<&- 3>&- 2>/dev/null || true
  rm -f "$STAGE_DIR/.bridge_log.$$.tmp" "$STAGE_DIR/.remote_shot.$$.tmp" "$STAGE_DIR/.remote_shot_err.$$.tmp" \
        "$STAGE_DIR/.bridge_health.$$.tmp" "$STAGE_DIR/.bridge_paste_ack.$$.tmp" "$STAGE_DIR/.remote.fifo.$$.tmp" \
        "$STAGE_DIR/.rx.$$.tmp" "$STAGE_DIR/.cmd_cap.$$.tmp" "$STAGE_DIR/.mv_probe_a.$$.tmp" "$STAGE_DIR/.mv_probe_b.$$.tmp" \
        "$STAGE_DIR/.probe_fifo_a.$$.tmp" "$STAGE_DIR/.probe_fifo_b.$$.tmp" \
        "$STAGE_DIR/.probe_rdr.$$.tmp" "$STAGE_DIR/.probe_rdr_o.$$.tmp" \
        "$STAGE_DIR/.probe_rdr_p.$$.tmp" "$STAGE_DIR/.probe_rdr_d.$$.tmp" 3<&- 3>&- 2>/dev/null || true
  if [ -n "${ACTIVE_VOL_STAGE:-}" ] && [ "$ACTIVE_VOL_STAGE" != "$STAGE_DIR" ] && [ -d "$ACTIVE_VOL_STAGE" ] && [ ! -L "$ACTIVE_VOL_STAGE" ]; then
    rm -f "$ACTIVE_VOL_STAGE/.rx.$$.tmp" "$ACTIVE_VOL_STAGE/.cmd_cap.$$.tmp" 3<&- 3>&- 2>/dev/null || true
  fi
  if [ -d "$STAGE_DIR/.bridge.lock" ] && [ ! -L "$STAGE_DIR/.bridge.lock" ] && \
     [ -f "$STAGE_DIR/.bridge.lock/.owner.$$.tmp" ] && [ ! -L "$STAGE_DIR/.bridge.lock/.owner.$$.tmp" ]; then
    rm -f "$STAGE_DIR/.bridge.lock/.owner.$$.tmp" 3<&- 3>&- 2>/dev/null || true
  fi
  if [ -d "$STAGE_DIR/.bridge.lock.reap" ] && [ ! -L "$STAGE_DIR/.bridge.lock.reap" ] && \
     [ -f "$STAGE_DIR/.bridge.lock.reap/.owner.$$.tmp" ] && [ ! -L "$STAGE_DIR/.bridge.lock.reap/.owner.$$.tmp" ]; then
    rm -f "$STAGE_DIR/.bridge.lock.reap/.owner.$$.tmp" 3<&- 3>&- 2>/dev/null || true
  fi
  if [ -d "$STAGE_DIR/.bridge.lock.reap.gc" ] && [ ! -L "$STAGE_DIR/.bridge.lock.reap.gc" ] && \
     [ -f "$STAGE_DIR/.bridge.lock.reap.gc/.owner.$$.tmp" ] && [ ! -L "$STAGE_DIR/.bridge.lock.reap.gc/.owner.$$.tmp" ]; then
    rm -f "$STAGE_DIR/.bridge.lock.reap.gc/.owner.$$.tmp" 3<&- 3>&- 2>/dev/null || true
  fi
  _clean_own_trash_dir "$STAGE_DIR/.bridge.lock.trash.$$"
  _clean_own_trash_dir "$STAGE_DIR/.bridge.lock.reap.trash.$$"
  _clean_own_trash_dir "$STAGE_DIR/.bridge.lock.reap.gc.trash.$$"
  if [ -n "${ACTIVE_BRIDGE_TRASH:-}" ]; then
    _clean_own_trash_dir "$ACTIVE_BRIDGE_TRASH"
    ACTIVE_BRIDGE_TRASH=""
  fi
  if [ -n "${ACTIVE_BRIDGE_GC:-}" ]; then
    _release_bridge_gc "$ACTIVE_BRIDGE_GC"
  fi
  command exec 3<&- 3>&- 2>/dev/null || true
  if [ -n "${ACTIVE_BRIDGE_REAP:-}" ]; then
    _release_bridge_reap "$ACTIVE_BRIDGE_REAP"
  fi
  if [ -n "${ACTIVE_BRIDGE_LOCK:-}" ]; then
    release_bridge_lock
  fi
}

_parse_fifo_stat() {
  _pfs_raw="$1"
  _pfs_dev=""
  _pfs_ino=""
  _pfs_mode=""
  _pfs_uid=""
  _pfs_gid=""
  _pfs_rem="$_pfs_raw"
  case "$_pfs_rem" in
    *:*:*:*:*)
      _pfs_dev=${_pfs_rem%%:*}
      _pfs_rem=${_pfs_rem#*:}
      _pfs_ino=${_pfs_rem%%:*}
      _pfs_rem=${_pfs_rem#*:}
      _pfs_mode=${_pfs_rem%%:*}
      _pfs_rem=${_pfs_rem#*:}
      _pfs_uid=${_pfs_rem%%:*}
      _pfs_gid=${_pfs_rem#*:}
      ;;
    *) return 1 ;;
  esac
  case "$_pfs_gid" in *:*) return 1 ;; esac
  case "${_pfs_dev}${_pfs_ino}${_pfs_uid}${_pfs_gid}" in ''|*[!0-9]*) return 1 ;; esac
  case "$_pfs_mode" in ''|*[!0-7]*) return 1 ;; esac
  [ -n "$_pfs_dev" ] && [ -n "$_pfs_ino" ] && [ -n "$_pfs_mode" ] && [ -n "$_pfs_uid" ] && [ -n "$_pfs_gid" ]
}

verify_fd3_fifo() {
  _vf_canon="$1"
  _FD3_OPEN_ID=""
  _FD3_OPEN_META=""
  if [ ! -d "$APP_DIR" ] || [ -L "$APP_DIR" ] || ! _no_symlink_ancestors "$APP_DIR" || is_dir_world_writable "$APP_DIR"; then
    return 1
  fi
  _split_parent_dir "$FIFO"
  _vf_parent="$_spd_out"
  if [ ! -p "$FIFO" ] || [ -L "$FIFO" ]; then
    return 1
  fi
  resolve_app_owner || return 1
  _verify_existing_app_files_dir "$_vf_parent" || return 1
  _vf_fd="/proc/$$/fd/3"
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -p "/proc/self/fd/3" ]; then
    _vf_fd="/proc/self/fd/3"
  fi
  if [ -e "$_vf_fd" ]; then
    [ -p "$_vf_fd" ] || return 1
    _vf_link=$(readlink "$_vf_fd" 2>/dev/null)
    if [ "$_vf_link" != "$FIFO" ]; then
      if [ -z "$_vf_canon" ] || [ "$_vf_link" != "$_vf_canon" ]; then
        return 1
      fi
    fi
    _vf_meta=$(stat -L -c '%d:%i:%a:%u:%g' "$_vf_fd" </dev/null 2>/dev/null)
    _parse_fifo_stat "$_vf_meta" || return 1
    if [ "$_pfs_mode" != "600" ] || [ "${_pfs_uid}:${_pfs_gid}" != "${_ef_uid}:${_ef_gid}" ]; then
      return 1
    fi
    _vf_id="${_pfs_dev}:${_pfs_ino}"
    _vf_cur=$(stat -c '%d:%i:%a:%u:%g' "$FIFO" 3<&- 3>&- </dev/null 2>/dev/null)
    if [ -z "$_vf_cur" ] || [ "$_vf_cur" != "$_vf_meta" ]; then
      return 1
    fi
    _FD3_OPEN_ID="$_vf_id"
    _FD3_OPEN_META="$_vf_meta"
    return 0
  fi
  return 1
}

_probe_stage_open_fifo() {
  _HAS_STAGE_OPEN_FIFO=0
  ensure_stage_dir || return 1
  probe_mv_no_target_dir || return 1
  _ps_canon=$(cd "$STAGE_DIR" 3<&- 3>&- 2>/dev/null && pwd -P)
  _ps_dir="${_ps_canon:-$STAGE_DIR}"
  _ps_a="$_ps_dir/.probe_fifo_a.$$.tmp"
  _ps_b="$_ps_dir/.probe_fifo_b.$$.tmp"
  rm -f "$_ps_a" "$_ps_b" 3<&- 3>&- 2>/dev/null || true
  if ! (umask 077; mkfifo -m 0600 "$_ps_a") 3<&- 3>&- </dev/null 2>/dev/null; then
    return 1
  fi
  if ! command exec 4<>"$_ps_a" 2>/dev/null; then
    rm -f "$_ps_a" 3<&- 3>&- 2>/dev/null || true
    return 1
  fi
  if { mv -f -T -- "$_ps_a" "$_ps_b"; } 3<&- 3>&- </dev/null 2>/dev/null; then
    _ps_fd="/proc/$$/fd/4"
    if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ ! -p "$_ps_fd" ] && [ -p "/proc/self/fd/4" ]; then
      _ps_fd="/proc/self/fd/4"
    fi
    if [ -p "$_ps_fd" ]; then
      _ps_rl=$(readlink "$_ps_fd" 2>/dev/null)
      _ps_s1=$(stat -L -c '%d:%i' "$_ps_fd" </dev/null 2>/dev/null)
      _ps_s2=$(stat -c '%d:%i' "$_ps_b" 3<&- 3>&- </dev/null 2>/dev/null)
      if [ "$_ps_rl" = "$_ps_b" ] && [ -n "$_ps_s1" ] && [ "$_ps_s1" = "$_ps_s2" ]; then
        _HAS_STAGE_OPEN_FIFO=1
      fi
    fi
  fi
  command exec 4<&- 4>&- 2>/dev/null || true
  rm -f "$_ps_a" "$_ps_b" 3<&- 3>&- 2>/dev/null || true
  return 0
}

_probe_fifo_reader() {
  _FIFO_READER="dd"
  _HAS_READ_D_NUL=0
  ensure_stage_dir || return 1
  _pr_f="$STAGE_DIR/.probe_rdr.$$.tmp"
  _pr_o="$STAGE_DIR/.probe_rdr_o.$$.tmp"
  _pr_p="$STAGE_DIR/.probe_rdr_p.$$.tmp"
  _pr_d="$STAGE_DIR/.probe_rdr_d.$$.tmp"
  rm -f "$_pr_f" "$_pr_o" "$_pr_p" "$_pr_d" 3<&- 3>&- 2>/dev/null || true
  if ! (umask 077; mkfifo -m 0600 "$_pr_f") 3<&- 3>&- </dev/null 2>/dev/null; then
    return 1
  fi
  if ! command exec 4<>"$_pr_f" 2>/dev/null; then
    rm -f "$_pr_f" 3<&- 3>&- 2>/dev/null || true
    return 1
  fi
  printf 'OK\n' >&4 2>/dev/null || true
  # Probe dd directly (without consuming timeout) so only a blocking short-read dd (Android toybox) switches reader.
  (
    dd bs=256 count=1 <&4 3<&- 3>&- 4<&- 4>&- > "$_pr_o" 2>/dev/null &
    _pr_sub=$!
    printf '%d\n' "$_pr_sub" > "$_pr_p"
    wait "$_pr_sub" 2>/dev/null
    printf '%d\n' "$?" > "$_pr_d"
  ) 3<&- 3>&- &
  _pr_dpid=$!
  ACTIVE_PROBE_PID="$_pr_dpid"
  if sleep 0.1 2>/dev/null; then _pr_slp=0.1; _pr_max=10; else _pr_slp=1; _pr_max=1; fi
  _pr_i=0
  while [ ! -s "$_pr_d" ] && [ "$_pr_i" -lt "$_pr_max" ]; do
    sleep "$_pr_slp" 2>/dev/null || sleep 1
    _pr_i=$((_pr_i + 1))
  done
  _pr_timed_out=0
  if [ ! -s "$_pr_d" ]; then
    _pr_timed_out=1
    _pr_child=""
    [ -f "$_pr_p" ] && { IFS= read -r _pr_child < "$_pr_p" 2>/dev/null || true; }
    case "$_pr_child" in
      ''|0*|*[!0-9]*) ;;
      *) _kill_pid_with_escalation "$_pr_child" ;;
    esac
    _kill_pid_with_escalation "$_pr_dpid"
  fi
  wait "$_pr_dpid" 2>/dev/null || true
  ACTIVE_PROBE_PID=""
  if [ "$_pr_timed_out" -eq 1 ]; then
    # Toybox dd blocks until full bs=256/EOF; probe bounded shell read (-t -n) for Android mksh.
    _FIFO_READER=""
    command exec 4<&- 4>&- 2>/dev/null || true
    rm -f "$_pr_f" "$_pr_o" "$_pr_p" "$_pr_d" 3<&- 3>&- 2>/dev/null || true
    if (umask 077; mkfifo -m 0600 "$_pr_f") 3<&- 3>&- </dev/null 2>/dev/null && command exec 4<>"$_pr_f" 2>/dev/null; then
      printf 'OK\n' >&4 2>/dev/null || true
      _pr_v=""
      # shellcheck disable=SC3045
      if IFS= read -r -t 1 -n 4 _pr_v <&4 2>/dev/null; then
        if [ "$_pr_v" = "OK${NL}" ]; then
          _FIFO_READER="read_n_raw"
        elif [ "$_pr_v" = "OK" ]; then
          _FIFO_READER="read_n_line"
        fi
      fi
      if [ -n "$_FIFO_READER" ]; then
        printf '\000' >&4 2>/dev/null || true
        _pr_nv="X"
        # shellcheck disable=SC3045
        if IFS= read -r -d '' -t 1 -n 1 _pr_nv <&4 2>/dev/null && [ -z "$_pr_nv" ]; then
          _HAS_READ_D_NUL=1
        fi
      fi
    fi
    if [ -z "$_FIFO_READER" ]; then
      command exec 4<&- 4>&- 2>/dev/null || true
      rm -f "$_pr_f" "$_pr_o" "$_pr_p" "$_pr_d" 3<&- 3>&- 2>/dev/null || true
      log_bridge "ERR _probe_fifo_reader both short-read dd and bounded read -t -n failed"
      return 1
    fi
  fi
  command exec 4<&- 4>&- 2>/dev/null || true
  rm -f "$_pr_f" "$_pr_o" "$_pr_p" "$_pr_d" 3<&- 3>&- 2>/dev/null || true
  return 0
}

_read_fifo_chunk_shell() {
  _rfc_to="$1"; _rfc_max="$2"
  [ "$_rfc_max" -gt "$FIFO_MAX_LINE_BYTES" ] && _rfc_max="$FIFO_MAX_LINE_BYTES"
  _rx_chunk=""; _rx_had_data=0; _rd_rc=0
  if [ "${_HAS_READ_D_NUL:-0}" -eq 1 ]; then
    _rfc_c=""
    # shellcheck disable=SC3045
    IFS= read -r -d '' -t "$_rfc_to" -n 1 _rfc_c <&3 2>/dev/null || _rd_rc=$?
    if [ "$_rd_rc" -eq 0 ]; then
      _rx_had_data=1; _rd_err_streak=0
      if [ -z "$_rfc_c" ]; then _rx_chunk="$SOH"; else _rx_chunk="$_rfc_c"; fi
      while [ "${#_rx_chunk}" -lt "$_rfc_max" ] && [ "$_rfc_c" != "$NL" ]; do
        if [ $(( ${#_rx_chunk} % 8 )) -eq 0 ] && [ "${_rd_t0:-0}" -gt 0 ]; then
          _read_uptime_var
          [ "${_bu:-0}" -ge $((_rd_t0 + 2)) ] && break
        fi
        _rfc_c=""; _rfc_src=0
        # shellcheck disable=SC3045
        IFS= read -r -d '' -t 1 -n 1 _rfc_c <&3 2>/dev/null || _rfc_src=$?
        [ "$_rfc_src" -eq 0 ] || break
        if [ -z "$_rfc_c" ]; then _rx_chunk="${_rx_chunk}${SOH}"; else _rx_chunk="${_rx_chunk}${_rfc_c}"; fi
      done
      return 0
    fi
  else
    _rfc_c=""
    # shellcheck disable=SC3045
    IFS= read -r -t "$_rfc_to" -n 1 _rfc_c <&3 2>/dev/null || _rd_rc=$?
    if [ "$_rd_rc" -eq 0 ]; then
      _rx_had_data=1; _rd_err_streak=0
      if [ -z "$_rfc_c" ]; then
        if [ "${_FIFO_READER:-}" = "read_n_line" ]; then _rx_chunk="$NL"; else _rx_chunk="$SOH"; fi
      elif [ "$_rfc_c" = "$NL" ]; then
        _rx_chunk="$NL"
      else
        _rx_chunk="$_rfc_c"
      fi
      while [ "${#_rx_chunk}" -lt "$_rfc_max" ] && [ "$_rx_chunk" != "$NL" ]; do
        case "$_rx_chunk" in *"$NL") break ;; esac
        if [ $(( ${#_rx_chunk} % 8 )) -eq 0 ] && [ "${_rd_t0:-0}" -gt 0 ]; then
          _read_uptime_var
          [ "${_bu:-0}" -ge $((_rd_t0 + 2)) ] && break
        fi
        _rfc_c=""; _rfc_src=0
        # shellcheck disable=SC3045
        IFS= read -r -t 1 -n 1 _rfc_c <&3 2>/dev/null || _rfc_src=$?
        [ "$_rfc_src" -eq 0 ] || break
        if [ -z "$_rfc_c" ]; then
          if [ "${_FIFO_READER:-}" = "read_n_line" ]; then _rx_chunk="${_rx_chunk}${NL}"; break; else _rx_chunk="${_rx_chunk}${SOH}"; fi
        else
          _rx_chunk="${_rx_chunk}${_rfc_c}"
        fi
      done
      return 0
    fi
  fi
  if [ "$_rd_rc" -gt 128 ]; then
    _rd_rc=124
  elif [ "$_rd_rc" -eq 1 ]; then
    if { true <&3; } 2>/dev/null; then
      _read_uptime_var
      if [ "${_rd_t0:-0}" -gt 0 ] && [ "${_bu:-0}" -ge "$_rd_t0" ] && [ $((_bu - _rd_t0)) -ge 1 ]; then
        _rd_rc=124
      fi
    fi
  fi
}

open_fifo_fd3() {
  _of_canon="$1"
  if [ ! -d "$APP_DIR" ] || [ -L "$APP_DIR" ] || ! _no_symlink_ancestors "$APP_DIR" || is_dir_world_writable "$APP_DIR"; then return 1; fi
  _split_parent_dir "$FIFO"; _of_dir="$_spd_out"
  resolve_app_owner || return 1
  _verify_existing_app_files_dir "$_of_dir" || return 1
  if [ "${_HAS_STAGE_OPEN_FIFO:-0}" -eq 1 ]; then
    _of_ctx=$(get_selinux_context "$_of_dir")
    [ -n "$_of_ctx" ] || _of_ctx=$(get_selinux_context "$APP_DIR")
    _of_st="$STAGE_DIR/.remote.fifo.$$.tmp"
    _stage_fifo_tmp "$_of_st" "$_of_ctx" || return 1
    if ! command exec 3<>"$_of_st" 2>/dev/null; then
      rm -f "$_of_st" 3<&- 3>&- 2>/dev/null || true; return 1
    fi
    if [ ! -d "$APP_DIR" ] || [ -L "$APP_DIR" ] || ! _no_symlink_ancestors "$_of_dir" || [ ! -d "$_of_dir" ] || [ -L "$_of_dir" ] || [ -d "$FIFO" ] || \
       ! move_staged_atomic "open_fifo" 1 "$_of_st" "$FIFO"; then
      command exec 3<&- 3>&- 2>/dev/null || true
      rm -f "$_of_st" 3<&- 3>&- 2>/dev/null || true; return 1
    fi
    return 0
  fi
  _no_symlink_ancestors "$FIFO" || return 1
  [ -p "$FIFO" ] && [ ! -L "$FIFO" ] || return 1
  _of_meta=$(stat -c '%a:%u:%g' "$FIFO" 3<&- 3>&- </dev/null 2>/dev/null)
  [ "$_of_meta" = "600:${_ef_uid}:${_ef_gid}" ] || return 1
  command exec 3<>"$FIFO" 2>/dev/null
}

main_loop() {
  umask 077
  _BRIDGE_UMASK_077=1
  trap 'cleanup_bridge_state' EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM
  trap 'exit 129' HUP
  acquire_bridge_lock || return 1
  sweep_orphan_stage_entries || true
  log_bridge "=== start ambient_remote_bridge pid=$$ ==="

  _probe_timeout_k || true
  _probe_stage_open_fifo || true
  _probe_fifo_reader || return 1
  ensure_volatile_stage_dir || true

  while : ; do
    if [ "${_HAS_STAGE_OPEN_FIFO:-0}" -eq 1 ]; then
      if ! ensure_fifo dir_only; then
        log_bridge "WARN ensure_fifo failed, retrying"
        bridge_sleep 5
        continue
      fi
    else
      if ! ensure_fifo; then
        log_bridge "WARN ensure_fifo failed, retrying"
        bridge_sleep 5
        continue
      fi
    fi

    if [ ! -d "$APP_DIR" ] || [ -L "$APP_DIR" ] || is_dir_world_writable "$APP_DIR"; then
      bridge_sleep 2
      continue
    fi
    if [ "${_HAS_STAGE_OPEN_FIFO:-0}" -ne 1 ]; then
      if [ ! -p "$FIFO" ] || [ -L "$FIFO" ]; then
        bridge_sleep 2
        continue
      fi
    fi

    _split_parent_dir "$FIFO"
    _fifo_dir="$_spd_out"
    _fifo_base=${FIFO##*/}
    if ! _verify_existing_app_files_dir "$_fifo_dir"; then
      bridge_sleep 2
      continue
    fi
    _exp_fifo=""
    if [ "$_fifo_dir" = "$APP_DIR/files" ]; then
      _canon_app=$(cd "$APP_DIR" 3<&- 3>&- 2>/dev/null && pwd -P)
      if [ -n "$_canon_app" ]; then
        _exp_fifo="${_canon_app}/files/${_fifo_base}"
      fi
    else
      _canon_dir=$(cd "$_fifo_dir" 3<&- 3>&- 2>/dev/null && pwd -P)
      if [ -n "$_canon_dir" ]; then
        _exp_fifo="${_canon_dir}/${_fifo_base}"
      fi
    fi

    if [ "${_HAS_STAGE_OPEN_FIFO:-0}" -ne 1 ]; then
      if [ ! -p "$FIFO" ] || [ -L "$FIFO" ]; then
        bridge_sleep 1
        continue
      fi
    fi

    # Open FIFO read-write on FD 3 safely (pre-staged inside root-only STAGE_DIR on Linux/Android,
    # command exec so transient open errors retry cleanly instead of aborting POSIX sh).
    if ! open_fifo_fd3 "$_exp_fifo"; then
      log_bridge "ERR failed to open fifo"
      bridge_sleep 3
      continue
    fi

    if ! verify_fd3_fifo "$_exp_fifo" || [ -z "$_FD3_OPEN_ID" ] || [ -z "$_FD3_OPEN_META" ]; then
      log_bridge "ERR fd3 fifo verification failed, closing"
      command exec 3<&- 3>&- 2>/dev/null || true
      bridge_sleep 2
      continue
    fi

    _open_id="$_FD3_OPEN_ID"
    _open_meta="$_FD3_OPEN_META"
    if [ ! -p "$FIFO" ] || [ -L "$FIFO" ]; then
      command exec 3<&- 3>&- 2>/dev/null || true
      bridge_sleep 1
      continue
    fi

    log_bridge "READY fifo=$FIFO"
    ensure_volatile_stage_dir || true
    _rx_stage="${ACTIVE_VOL_STAGE:-$STAGE_DIR}"
    _rd_err_streak=0
    _rx_buf=""
    _rx_drop=0
    _rx_tmp="$_rx_stage/.rx.$$.tmp"
    _read_uptime_var
    _last_stat_ts="$_bu"
    while : ; do
      if [ ! -d "$STAGE_DIR" ] || [ -L "$STAGE_DIR" ] || [ ! -d "$_rx_stage" ] || [ -L "$_rx_stage" ]; then
        log_bridge "WARN stage dir missing, reopening"
        break
      fi
      if [ -L "$_rx_tmp" ] || [ -d "$_rx_tmp" ]; then
        log_bridge "WARN unsafe rx tmp, reopening"
        break
      fi
      _read_uptime_var
      _rd_t0="$_bu"
      _rx_bs="$FIFO_MAX_LINE_BYTES"
      [ "$_rx_drop" -eq 1 ] && _rx_bs=16384
      _rx_had_data=0
      _rx_chunk=""
      if [ "${_FIFO_READER:-dd}" = "read_n_raw" ] || [ "${_FIFO_READER:-dd}" = "read_n_line" ]; then
        _read_fifo_chunk_shell "$IDLE_CHECK_SEC" "$_rx_bs"
      else
        rm -f "$_rx_tmp" 3<&- 3>&- 2>/dev/null || true
        if [ -e "$_rx_tmp" ] || [ -L "$_rx_tmp" ]; then
          log_bridge "WARN unsafe rx tmp, reopening"
          break
        fi
        if [ "${_TIMEOUT_HAS_K:-0}" -eq 1 ]; then
          timeout -k 2 "$IDLE_CHECK_SEC" dd bs="$_rx_bs" count=1 <&3 3<&- 3>&- > "$_rx_tmp" 2>/dev/null &
        elif [ -n "${_TIMEOUT_PROBED_BIN:-}" ]; then
          timeout "$IDLE_CHECK_SEC" dd bs="$_rx_bs" count=1 <&3 3<&- 3>&- > "$_rx_tmp" 2>/dev/null &
        else
          dd bs="$_rx_bs" count=1 <&3 3<&- 3>&- > "$_rx_tmp" 2>/dev/null &
        fi
        ACTIVE_READ_PID=$!
        wait "$ACTIVE_READ_PID" 2>/dev/null
        _rd_rc=$?
        ACTIVE_READ_PID=""
        if [ "$_rd_rc" -eq 137 ] && [ "${_rd_t0:-0}" -gt 0 ]; then
          _read_uptime_var
          if [ "${_bu:-0}" -ge "$_rd_t0" ] && [ $((_bu - _rd_t0)) -ge 1 ]; then _rd_rc=124; fi
        fi
        if [ -f "$_rx_tmp" ] && [ ! -L "$_rx_tmp" ] && [ -s "$_rx_tmp" ]; then
          _rx_had_data=1
          _rd_err_streak=0
          _rx_chunk=$(tr '\000' '\001' < "$_rx_tmp" 3<&- 3>&- 2>/dev/null; printf 'X')
          rm -f "$_rx_tmp" 3<&- 3>&- 2>/dev/null || true
          _rx_chunk=${_rx_chunk%X}
        else
          rm -f "$_rx_tmp" 3<&- 3>&- 2>/dev/null || true
        fi
      fi

      if [ "$_rx_had_data" -eq 1 ]; then
        _fd3_broken=0
        while [ -n "$_rx_chunk" ]; do
          if [ "$_rx_drop" -eq 1 ]; then
            case "$_rx_chunk" in
              *"$NL"*)
                _rx_chunk=${_rx_chunk#*"$NL"}
                _rx_drop=0
                ;;
              *)
                _rx_chunk=""
                ;;
            esac
            continue
          fi
          case "$_rx_chunk" in
            *"$NL"*)
              _rx_head=${_rx_chunk%%"$NL"*}
              _rx_chunk=${_rx_chunk#*"$NL"}
              if [ $(( ${#_rx_buf} + ${#_rx_head} )) -gt "$FIFO_MAX_LINE_BYTES" ]; then
                log_bridge "REJECT oversized line len>$FIFO_MAX_LINE_BYTES"
                _rx_buf=""
              else
                _rx_frame="${_rx_buf}${_rx_head}"
                _rx_buf=""
                dispatch_command "$_rx_frame"
                if ! { true <&3; } 2>/dev/null; then
                  log_bridge "WARN fd3 closed after dispatch, reopening"
                  _fd3_broken=1
                  break
                fi
              fi
              ;;
            *)
              if [ $(( ${#_rx_buf} + ${#_rx_chunk} )) -ge "$FIFO_MAX_LINE_BYTES" ]; then
                log_bridge "REJECT oversized line len>$FIFO_MAX_LINE_BYTES"
                _rx_buf=""
                _rx_drop=1
              else
                _rx_buf="${_rx_buf}${_rx_chunk}"
              fi
              _rx_chunk=""
              ;;
          esac
        done
        if [ "$_fd3_broken" -eq 1 ]; then
          break
        fi
      fi

      if [ "$_rd_rc" -eq 124 ]; then
        _rd_err_streak=0
        if [ -n "$_rx_buf" ] || [ "$_rx_drop" -eq 1 ]; then
          log_bridge "WARN idle timeout resetting stale partial rx state"
          _rx_buf=""
          _rx_drop=0
        fi
      elif [ "$_rx_had_data" -eq 0 ]; then
        if ! { true <&3; } 2>/dev/null; then
          log_bridge "WARN fd3 closed or broken, reopening"
          break
        fi
        _read_uptime_var
        _rd_t1="$_bu"
        if [ "${_rd_t0:-0}" -le 0 ] || [ "${_rd_t1:-0}" -le 0 ] || [ "$_rd_t1" -lt "$_rd_t0" ] || [ $((_rd_t1 - _rd_t0)) -lt 1 ]; then
          _rd_err_streak=$((_rd_err_streak + 1))
          if [ "$_rd_err_streak" -ge 3 ]; then
            log_bridge "WARN fd3 fast-error streak, reopening"
            break
          fi
        else
          _rd_err_streak=0
        fi
      fi

      if [ ! -d "$APP_DIR" ] || [ -L "$APP_DIR" ] || ! _no_symlink_ancestors "$_fifo_dir" || \
         [ ! -d "$_fifo_dir" ] || [ -L "$_fifo_dir" ] || \
         [ ! -p "$FIFO" ] || [ -L "$FIFO" ]; then
        log_bridge "WARN fifo or parent missing/unsafe, reopening"
        break
      fi
      _need_stat=1
      if [ "$_rx_had_data" -eq 1 ] && [ "$_rd_rc" -ne 124 ] && [ "$_rx_drop" -eq 0 ] && [ "${_rd_err_streak:-0}" -eq 0 ]; then
        _read_uptime_var
        if [ "${_bu:-0}" -gt 0 ] && [ "${_last_stat_ts:-0}" -gt 0 ] && [ "$_bu" -ge "$_last_stat_ts" ] && \
           [ $((_bu - _last_stat_ts)) -lt "$IDLE_CHECK_SEC" ]; then
          _need_stat=0
        fi
      fi
      if [ "$_need_stat" -eq 1 ]; then
        _cur_all=$(stat -c '%d:%i:%a:%u:%g' "$STAGE_DIR" "$APP_DIR" "$_fifo_dir" "$FIFO" 3<&- 3>&- </dev/null 2>/dev/null)
        _ca_stg=${_cur_all%%"$NL"*}; _ca_r1=${_cur_all#*"$NL"}
        _ca_app=${_ca_r1%%"$NL"*}; _ca_r2=${_ca_r1#*"$NL"}
        _cur_dir=${_ca_r2%%"$NL"*}; _cur_meta=${_ca_r2#*"$NL"}
        if [ "$_ca_r1" = "$_cur_all" ] || [ "$_ca_r2" = "$_ca_r1" ] || [ "$_cur_meta" = "$_ca_r2" ]; then
          if [ ! -d "$APP_DIR" ] || [ -L "$APP_DIR" ] || [ ! -d "$_fifo_dir" ] || [ -L "$_fifo_dir" ] || [ ! -p "$FIFO" ] || [ -L "$FIFO" ]; then
            log_bridge "WARN fifo or parent missing/unsafe, reopening"
          else
            log_bridge "WARN coalesced stat failed, reopening"
          fi
          break
        fi
        if ! _parse_fifo_stat "$_ca_stg"; then
          log_bridge "WARN stage dir stat failed, reopening"
          break
        fi
        case "$_pfs_mode" in ''|*[!0-7]*|*[2367]?|*[2367]) log_bridge "WARN stage dir world-writable, reopening"; break ;; esac
        if ! _parse_fifo_stat "$_ca_app"; then
          log_bridge "WARN app dir stat failed, reopening"
          break
        fi
        case "$_pfs_mode" in ''|*[!0-7]*|*[2367]?|*[2367]) log_bridge "WARN app dir world-writable, reopening"; break ;; esac
        if ! _parse_fifo_stat "$_cur_dir"; then
          log_bridge "WARN fifo parent stat failed, reopening"
          break
        fi
        if [ "${_pfs_uid}:${_pfs_gid}" != "${_ef_uid}:${_ef_gid}" ] || ! _is_app_files_mode_safe "$_pfs_mode" "$_pfs_uid" "$_pfs_gid"; then
          log_bridge "WARN fifo parent world-writable or owner drifted, reopening"
          break
        fi
        if [ -z "$_cur_meta" ] || [ "$_cur_meta" != "$_open_meta" ]; then
          log_bridge "WARN fifo metadata or inode drifted, reopening"
          break
        fi
        _read_uptime_var
        _last_stat_ts="$_bu"
      fi
    done

    rm -f "$_rx_tmp" 3<&- 3>&- 2>/dev/null || true
    command exec 3<&- 3>&- 2>/dev/null || true
    bridge_sleep 1
  done
}

if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" != "1" ]; then
  main_loop
fi
