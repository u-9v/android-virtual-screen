#!/usr/bin/env bash
# Pull the newest CI debug build from GitHub and install it over ADB.
#
# The watcher is intentionally host-side: GitHub-hosted runners cannot reach the
# phone. This host already has adb access, so it polls the rolling `ci-latest`
# release and installs only when the commit changes.
set -euo pipefail

REPO="${AVS_REPO:-u-9v/android-virtual-screen}"
ASSET="${AVS_ASSET:-virtual-screen-multi-debug.apk}"
PACKAGE="${AVS_PACKAGE:-io.github.u9v.virtualscreen}"
INTERVAL="${AVS_INTERVAL:-60}"
ONCE=0
[ "${1:-}" = "--once" ] && ONCE=1

STATE_DIR="${AVS_STATE_DIR:-${XDG_STATE_HOME:-$HOME/.local/state}/avs-auto-install}"
mkdir -p "$STATE_DIR"
MARKER="$STATE_DIR/last-installed-commit"
LOG="$STATE_DIR/install.log"

log() { printf '%s %s\n' "$(date -Is)" "$*" | tee -a "$LOG"; }

adb_cmd() {
  # This host ships an adb that picks up the agent runtime's older libstdc++;
  # the system libraries are correct once LD_LIBRARY_PATH is cleared.
  env -u LD_LIBRARY_PATH "${ADB:-adb}" "$@"
}

serial_args() {
  if [ -n "${ANDROID_SERIAL:-}" ]; then printf '%s\n' "-s" "$ANDROID_SERIAL"; fi
}

device_ready() {
  local out
  out=$(adb_cmd devices 2>/dev/null | awk 'NR>1 && $2=="device" {print $1}')
  [ -n "$out" ]
}

device_unlocked() {
  adb_cmd shell dumpsys power 2>/dev/null | grep -q 'mWakefulness=Awake' || return 1
  ! adb_cmd shell dumpsys window 2>/dev/null | grep -q 'mDreamingLockscreen=true'
}

install_once() {
  local info url tmp commit installed
  info=$(curl -fsSL --retry 3 --connect-timeout 15 "https://github.com/$REPO/releases/download/ci-latest/build-info.json?t=$(date +%s)") || {
    log "build-info unavailable; will retry"
    return 0
  }
  commit=$(printf '%s' "$info" | python3 -c 'import json,sys; print(json.load(sys.stdin)["commit"])')
  installed=$(cat "$MARKER" 2>/dev/null || true)
  if [ "$commit" = "$installed" ]; then
    return 0
  fi
  if ! device_ready; then
    log "no adb device; waiting"
    return 0
  fi
  url="https://github.com/$REPO/releases/download/ci-latest/$ASSET?t=$(date +%s)"
  tmp="$STATE_DIR/$ASSET"
  log "new build $commit; downloading $url"
  curl -fL --retry 3 --connect-timeout 20 -o "$tmp.part" "$url"
  mv "$tmp.part" "$tmp"
  log "installing $tmp"
  # The shell package-manager path installs without the visible installer dialog,
  # so a locked phone can still receive CI builds. It never touches the owner's UI.
  # shellcheck disable=SC2046
  adb_cmd $(serial_args) push "$tmp" /data/local/tmp/avs-auto-install.apk >>"$LOG" 2>&1
  # shellcheck disable=SC2046
  if adb_cmd $(serial_args) shell cmd package install -r -d -g /data/local/tmp/avs-auto-install.apk >>"$LOG" 2>&1; then
    printf '%s' "$commit" >"$MARKER"
    log "installed commit $commit"
    # Keep only the current APK to bound disk use.
    find "$STATE_DIR" -maxdepth 1 -name '*.apk' ! -name "$ASSET" -delete
  elif device_unlocked && adb_cmd $(serial_args) install -r -d -g "$tmp" >>"$LOG" 2>&1; then
    printf '%s' "$commit" >"$MARKER"
    log "installed commit $commit (adb fallback)"
    find "$STATE_DIR" -maxdepth 1 -name '*.apk' ! -name "$ASSET" -delete
  else
    log "install failed; marker unchanged"
    return 1
  fi
}

log "watcher started: repo=$REPO package=$PACKAGE interval=${INTERVAL}s state=$STATE_DIR"
while true; do
  install_once || true
  [ "$ONCE" = "1" ] && break
  sleep "$INTERVAL"
done
