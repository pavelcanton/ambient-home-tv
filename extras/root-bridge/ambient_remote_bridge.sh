#!/system/bin/sh
# ambient_remote_bridge.sh — optional privileged FIFO bridge daemon for Ambient Home.
# Launched by a native init service (ambient_remote_bridge.rc) or root boot script.
# Blocks on Ambient Home's private 0600 FIFO (0.0% idle CPU) and executes ONLY
# strictly allowlisted, shell-expansion-free commands. Never uses eval or /data/local/tmp.

export LC_ALL=C

if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ]; then
  APP_DIR="${REMOTE_BRIDGE_APP_DIR:-/data/data/com.will.ambienthome}"
  FIFO="${REMOTE_BRIDGE_FIFO:-$APP_DIR/files/remote.fifo}"
  LOG="${REMOTE_BRIDGE_LOG:-/data/adb/ambient-remote-bridge.log}"
  IDLE_CHECK_SEC="${REMOTE_BRIDGE_IDLE_CHECK_SEC:-30}"
else
  APP_DIR="/data/data/com.will.ambienthome"
  FIFO="/data/data/com.will.ambienthome/files/remote.fifo"
  LOG="/data/adb/ambient-remote-bridge.log"
  IDLE_CHECK_SEC=30
fi
case "$IDLE_CHECK_SEC" in
  ''|0*|*[!0-9]*) IDLE_CHECK_SEC=30 ;;
esac

CR=$(printf '\r')
TAB=$(printf '\t')

now_ts() {
  date '+%F %T' 3<&- 3>&- </dev/null 2>/dev/null
}

rotate_bridge_log() {
  if [ -L "$LOG" ] || [ -d "$LOG" ]; then
    return 1
  fi
  [ -f "$LOG" ] || return 0
  _rb_lines=$(wc -l < "$LOG" 3<&- 3>&- 2>/dev/null)
  while :; do
    case "$_rb_lines" in
      ' '*|"$TAB"*) _rb_lines=${_rb_lines#?} ;;
      *' '|*"$TAB") _rb_lines=${_rb_lines%?} ;;
      *) break ;;
    esac
  done
  case "$_rb_lines" in
    ''|*[!0-9]*) _rb_lines=0 ;;
  esac
  if [ "$_rb_lines" -gt 200 ]; then
    _rb_tmp="$LOG.$$.tmp"
    rm -f "$_rb_tmp" 3<&- 3>&- 2>/dev/null
    if [ -e "$_rb_tmp" ] || [ -L "$_rb_tmp" ]; then
      return 1
    fi
    if (set -C; umask 077; tail -n 100 "$LOG" > "$_rb_tmp") 3<&- 3>&- </dev/null 2>/dev/null && \
       chmod 600 "$_rb_tmp" 3<&- 3>&- 2>/dev/null && \
       [ ! -L "$LOG" ] && [ ! -d "$LOG" ] && \
       mv "$_rb_tmp" "$LOG" 3<&- 3>&- 2>/dev/null; then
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
  case "$LOG" in
    */*) _lb_dir=${LOG%/*}; [ -n "$_lb_dir" ] || _lb_dir="/" ;;
    *) _lb_dir="." ;;
  esac
  if [ ! -d "$_lb_dir" ]; then
    (umask 077; mkdir -p "$_lb_dir") 3<&- 3>&- </dev/null 2>/dev/null && \
      chmod 700 "$_lb_dir" 3<&- 3>&- 2>/dev/null
  fi
  _lb_ts=$(now_ts)
  (umask 077; printf '%s %s\n' "$_lb_ts" "$1" >> "$LOG") 3<&- 3>&- </dev/null 2>/dev/null || return 1
  chmod 600 "$LOG" 3<&- 3>&- 2>/dev/null
  rotate_bridge_log 3<&- 3>&- </dev/null
}

run_input() {
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -n "${REMOTE_BRIDGE_INPUT_CMD:-}" ]; then
    "$REMOTE_BRIDGE_INPUT_CMD" "$@" 3<&- 3>&- </dev/null
  else
    input "$@" 3<&- 3>&- </dev/null
  fi
}

run_am() {
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -n "${REMOTE_BRIDGE_AM_CMD:-}" ]; then
    "$REMOTE_BRIDGE_AM_CMD" "$@" 3<&- 3>&- </dev/null
  else
    am "$@" 3<&- 3>&- </dev/null
  fi
}

run_cmd_display() {
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -n "${REMOTE_BRIDGE_CMD_DISPLAY:-}" ]; then
    "$REMOTE_BRIDGE_CMD_DISPLAY" "$@" 3<&- 3>&- </dev/null
  else
    cmd display "$@" 3<&- 3>&- </dev/null
  fi
}

run_sm() {
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -n "${REMOTE_BRIDGE_SM_CMD:-}" ]; then
    "$REMOTE_BRIDGE_SM_CMD" "$@" 3<&- 3>&- </dev/null
  else
    sm "$@" 3<&- 3>&- </dev/null
  fi
}

run_screencap() {
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -n "${REMOTE_BRIDGE_SCREENCAP_CMD:-}" ]; then
    "$REMOTE_BRIDGE_SCREENCAP_CMD" "$@" 3<&- 3>&- </dev/null
  else
    screencap "$@" 3<&- 3>&- </dev/null
  fi
}

run_reboot() {
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ] && [ -n "${REMOTE_BRIDGE_REBOOT_CMD:-}" ]; then
    "$REMOTE_BRIDGE_REBOOT_CMD" 3<&- 3>&- </dev/null
  else
    svc power reboot 3<&- 3>&- </dev/null
  fi
}

run_chown() {
  if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" = "1" ]; then
    if [ -n "${REMOTE_BRIDGE_CHOWN_CMD:-}" ]; then
      "$REMOTE_BRIDGE_CHOWN_CMD" "$@" 3<&- 3>&- </dev/null
    elif [ "$(id -u)" -eq 0 ]; then
      chown "$@" 3<&- 3>&-
    else
      return 0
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
  _sc_val=$(ls -Zd "$_sc_path" 3<&- 3>&- 2>/dev/null | awk '{print $1}')
  case "$_sc_val" in
    u:object_r:*)
      printf '%s\n' "$_sc_val"
      return 0
      ;;
  esac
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
    if [ "$_ef_uid" -eq 0 ] || [ "$_ef_gid" -eq 0 ]; then
      log_bridge "ERR refusing root-owned app dir"
      return 1
    fi
  fi
  return 0
}

ensure_fifo() {
  if [ ! -d "$APP_DIR" ] || [ -L "$APP_DIR" ]; then
    return 1
  fi

  _ef_files=$(dirname "$FIFO")
  if [ -L "$_ef_files" ]; then
    log_bridge "ERR refusing symlink files dir"
    return 1
  fi
  if [ -e "$_ef_files" ] && [ ! -d "$_ef_files" ]; then
    log_bridge "ERR refusing non-dir files path"
    return 1
  fi

  resolve_app_owner || return 1

  _ef_ctx=""
  if [ -d "$_ef_files" ]; then
    _ef_ctx=$(get_selinux_context "$_ef_files")
  fi
  if [ -z "$_ef_ctx" ]; then
    _ef_ctx=$(get_selinux_context "$APP_DIR")
  fi

  if [ ! -d "$_ef_files" ]; then
    (umask 077; mkdir -p "$_ef_files") 3<&- 3>&- </dev/null 2>/dev/null || return 1
  fi
  [ -d "$_ef_files" ] && [ ! -L "$_ef_files" ] || return 1
  run_chown -h "$_ef_owner" "$_ef_files" || return 1
  _ef_dir_mode=$(stat -c '%a' "$_ef_files" 3<&- 3>&- </dev/null 2>/dev/null)
  if [ "$_ef_dir_mode" != "700" ]; then
    [ -d "$_ef_files" ] && [ ! -L "$_ef_files" ] || return 1
    chmod 700 "$_ef_files" 3<&- 3>&- 2>/dev/null || return 1
  fi
  if [ -n "$_ef_ctx" ]; then
    if ! run_chcon -h "$_ef_ctx" "$_ef_files"; then
      log_bridge "WARN chcon failed on files dir"
    fi
  fi

  if [ -L "$FIFO" ]; then
    log_bridge "WARN removing symlink at fifo path"
    rm -f "$FIFO" 3<&- 3>&- 2>/dev/null || return 1
  elif [ -d "$FIFO" ]; then
    log_bridge "ERR refusing directory at fifo path"
    return 1
  elif [ -e "$FIFO" ] && [ ! -p "$FIFO" ]; then
    log_bridge "WARN removing non-fifo at fifo path"
    rm -f "$FIFO" 3<&- 3>&- 2>/dev/null || return 1
  fi

  if [ ! -p "$FIFO" ]; then
    (umask 077; mkfifo -m 0600 "$FIFO") 3<&- 3>&- </dev/null 2>/dev/null || return 1
  fi

  [ -p "$FIFO" ] && [ ! -L "$FIFO" ] || return 1
  run_chown -h "$_ef_owner" "$FIFO" || return 1
  _ef_mode=$(stat -c '%a' "$FIFO" 3<&- 3>&- </dev/null 2>/dev/null)
  if [ "$_ef_mode" != "600" ]; then
    [ -p "$FIFO" ] && [ ! -L "$FIFO" ] || return 1
    chmod 0600 "$FIFO" 3<&- 3>&- 2>/dev/null || return 1
  fi
  if [ -n "$_ef_ctx" ]; then
    if ! run_chcon -h "$_ef_ctx" "$FIFO"; then
      log_bridge "WARN chcon failed on fifo"
    fi
  fi
  [ -p "$FIFO" ] && [ ! -L "$FIFO" ]
}

ensure_shot_files_dir() {
  if [ ! -d "$APP_DIR" ] || [ -L "$APP_DIR" ]; then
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
    (umask 077; mkdir -p "$_hs_files") 3<&- 3>&- </dev/null 2>/dev/null || return 1
    [ -d "$_hs_files" ] && [ ! -L "$_hs_files" ] || return 1
    chmod 700 "$_hs_files" 3<&- 3>&- 2>/dev/null || return 1
    run_chown -h "$_ef_owner" "$_hs_files" || return 1
    if [ -n "$_hs_ctx" ] && ! run_chcon -h "$_hs_ctx" "$_hs_files"; then
      log_bridge "WARN chcon failed on files dir"
    fi
  fi
  return 0
}

handle_screenshot() {
  ensure_shot_files_dir || return 1
  _hs_dst="$_hs_files/remote_shot.png"
  if [ -L "$_hs_dst" ] || [ -d "$_hs_dst" ]; then
    log_bridge "ERR screenshot refusing symlink or dir"
    return 1
  fi
  _hs_tmp="$_hs_files/.remote_shot.$$.tmp"
  if [ -L "$_hs_tmp" ] || [ -d "$_hs_tmp" ]; then
    log_bridge "ERR screenshot refusing temp symlink or dir"
    return 1
  fi
  rm -f "$_hs_tmp" 3<&- 3>&- 2>/dev/null
  if [ -e "$_hs_tmp" ] || [ -L "$_hs_tmp" ]; then
    return 1
  fi
  if ! (set -C; umask 077; run_screencap -p > "$_hs_tmp") 3<&- 3>&- </dev/null 2>/dev/null || \
     [ ! -f "$_hs_tmp" ] || [ -L "$_hs_tmp" ] || [ ! -s "$_hs_tmp" ]; then
    rm -f "$_hs_tmp" 3<&- 3>&- 2>/dev/null
    return 1
  fi
  _hs_mode=$(stat -c '%a' "$_hs_tmp" 3<&- 3>&- </dev/null 2>/dev/null)
  if [ "$_hs_mode" != "600" ]; then
    if [ ! -f "$_hs_tmp" ] || [ -L "$_hs_tmp" ] || ! chmod 600 "$_hs_tmp" 3<&- 3>&- 2>/dev/null; then
      rm -f "$_hs_tmp" 3<&- 3>&- 2>/dev/null
      return 1
    fi
  fi
  if ! run_chown -h "$_ef_owner" "$_hs_tmp"; then
    rm -f "$_hs_tmp" 3<&- 3>&- 2>/dev/null
    return 1
  fi
  if [ -n "$_hs_ctx" ] && ! run_chcon -h "$_hs_ctx" "$_hs_tmp"; then
    log_bridge "WARN chcon failed on screenshot"
  fi
  if [ -L "$_hs_dst" ] || [ -d "$_hs_dst" ] || ! mv "$_hs_tmp" "$_hs_dst" 3<&- 3>&- 2>/dev/null; then
    rm -f "$_hs_tmp" 3<&- 3>&- 2>/dev/null
    return 1
  fi
  return 0
}

handle_afr_arg() {
  _ha_arg="$1"
  _ha_invalid=0
  case "$_ha_arg" in
    0|auto)
      run_cmd_display clear-user-preferred-display-mode >/dev/null 2>&1
      return $?
      ;;
    24|25|30|50|60)
      run_cmd_display set-user-preferred-display-mode 1920 1080 "$_ha_arg" >/dev/null 2>&1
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
      run_cmd_display set-user-preferred-display-mode "$_ha_w" "$_ha_h" "$_ha_fps" >/dev/null 2>&1
      return $?
      ;;
    *)
      _ha_invalid=1
      return 1
      ;;
  esac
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
      return $?
      ;;

    PASTE)
      if [ "$_dc_has_space" -ne 0 ] || [ -n "$_dc_arg" ]; then
        log_bridge "REJECT PASTE unexpected arg"
        return 1
      fi
      run_input keyevent 279 >/dev/null 2>&1
      return $?
      ;;

    SLEEP)
      if [ "$_dc_has_space" -ne 0 ] || [ -n "$_dc_arg" ]; then
        log_bridge "REJECT SLEEP unexpected arg"
        return 1
      fi
      run_input keyevent 223 >/dev/null 2>&1
      return $?
      ;;

    WAKE)
      if [ "$_dc_has_space" -ne 0 ] || [ -n "$_dc_arg" ]; then
        log_bridge "REJECT WAKE unexpected arg"
        return 1
      fi
      run_input keyevent 224 >/dev/null 2>&1
      return $?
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
        android|system|com.android.systemui|com.will.ambienthome|com.android.bluetooth|com.android.shell|com.android.networkstack|com.android.networkstack.tethering|com.android.providers.settings|com.android.wifi.resources|com.android.keychain|com.android.bootfix|com.android.inputmethod.latin|com.android.tv.settings|com.android.permissioncontroller|com.android.packageinstaller)
          log_bridge "REJECT FORCESTOP protected pkg=$_dc_arg"
          return 1
          ;;
      esac
      run_am force-stop "$_dc_arg" >/dev/null 2>&1
      return $?
      ;;

    AFR)
      handle_afr_arg "$_dc_arg"
      _dc_rc=$?
      if [ "$_dc_rc" -ne 0 ] && [ "${_ha_invalid:-0}" -eq 1 ]; then
        log_bridge "REJECT AFR invalid arg"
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
      run_sm unmount "$_dc_arg" >/dev/null 2>&1
      return $?
      ;;

    SCREENSHOT)
      if [ "$_dc_has_space" -ne 0 ] || [ -n "$_dc_arg" ]; then
        log_bridge "REJECT SCREENSHOT unexpected arg"
        return 1
      fi
      handle_screenshot
      return $?
      ;;

    REBOOT)
      if [ "$_dc_has_space" -ne 0 ] || [ -n "$_dc_arg" ]; then
        log_bridge "REJECT REBOOT unexpected arg"
        return 1
      fi
      log_bridge "EXEC REBOOT"
      run_reboot >/dev/null 2>&1
      return $?
      ;;

    *)
      log_bridge "REJECT unknown command"
      return 1
      ;;
  esac
}

read_line_timeout() {
  # mksh/bash/ash timeout read (probed once in main_loop; POSIX read fallback when unsupported)
  # shellcheck disable=SC3045
  IFS= read -r -t "$1" _line
}

main_loop() {
  trap 'rm -f "$LOG.$$.tmp" "$APP_DIR/files/.remote_shot.$$.tmp" 2>/dev/null; exec 3<&- 3>&- 2>/dev/null; exit 0' INT TERM HUP
  log_bridge "=== start ambient_remote_bridge pid=$$ ==="

  _has_read_t=0
  ( read_line_timeout 1 </dev/null ) >/dev/null 2>&1
  if [ $? -ne 2 ]; then
    _has_read_t=1
  fi

  while : ; do
    if ! ensure_fifo; then
      sleep 5
      continue
    fi

    if [ ! -p "$FIFO" ] || [ -L "$FIFO" ]; then
      sleep 2
      continue
    fi

    # Keep FIFO open read-write on FD 3 so non-blocking writers (O_WRONLY|O_NONBLOCK)
    # never race against reader re-open and idle CPU stays strictly 0.0%.
    if ! exec 3<>"$FIFO"; then
      log_bridge "ERR failed to open fifo"
      sleep 3
      continue
    fi

    _open_id=$(stat -c '%d:%i' "$FIFO" 3<&- 3>&- </dev/null 2>/dev/null)
    if [ ! -p "$FIFO" ] || [ -L "$FIFO" ]; then
      exec 3<&- 3>&- 2>/dev/null
      sleep 1
      continue
    fi

    log_bridge "READY fifo=$FIFO"
    while : ; do
      if [ "$_has_read_t" -eq 1 ]; then
        if read_line_timeout "$IDLE_CHECK_SEC" <&3; then
          dispatch_command "$_line"
        else
          [ $? -eq 2 ] && _has_read_t=0
        fi
      else
        if IFS= read -r _line <&3; then
          dispatch_command "$_line"
        else
          break
        fi
      fi

      if [ ! -p "$FIFO" ] || [ -L "$FIFO" ]; then
        log_bridge "WARN fifo missing or replaced, reopening"
        break
      fi
      _cur_id=$(stat -c '%d:%i' "$FIFO" 3<&- 3>&- </dev/null 2>/dev/null)
      if [ -n "$_open_id" ] && [ "$_cur_id" != "$_open_id" ]; then
        log_bridge "WARN fifo inode changed, reopening"
        break
      fi
    done

    exec 3<&- 3>&- 2>/dev/null
    sleep 1
  done
}

if [ "${REMOTE_BRIDGE_TEST_MODE:-0}" != "1" ]; then
  main_loop
fi
