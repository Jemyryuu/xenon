#!/usr/bin/env bash
# Start/stop dua emulator Android dan siapkan port DevTools (CDP) untuk Xenon.
#
#   scripts/emulators.sh start     # nyalakan dua emulator, tunggu boot
#   scripts/emulators.sh forward   # buka browser kustom, lalu forward CDP
#   scripts/emulators.sh status
#   scripts/emulators.sh stop
set -euo pipefail

ACTION="${1:-start}"
AVD1="${AVD1:-xenon1}"
AVD2="${AVD2:-xenon2}"
PORT1="${PORT1:-5554}"
PORT2="${PORT2:-5556}"
CDP1="${CDP1:-9223}"
CDP2="${CDP2:-9224}"
MCP1="${MCP1:-8789}"
MCP2="${MCP2:-8790}"
EMU_CORES="${EMU_CORES:-2}"
EMU_MEMORY="${EMU_MEMORY:-3072}"
SOCKET1="${SOCKET1:-}"
SOCKET2="${SOCKET2:-}"
LOG_DIR="${LOG_DIR:-$HOME/emulator-logs}"
: "${ANDROID_SDK_ROOT:=$HOME/android-sdk}"
export ANDROID_SDK_ROOT
export ANDROID_HOME="$ANDROID_SDK_ROOT"
export PATH="$PATH:$ANDROID_SDK_ROOT/platform-tools:$ANDROID_SDK_ROOT/emulator"
mkdir -p "$LOG_DIR"

if [ "${ACCEL:-auto}" = "auto" ]; then
  if [ -e /dev/kvm ]; then ACCEL=on; else ACCEL=off; fi
fi

start_one() {
  local avd="$1" port="$2"
  if adb devices | grep -q "emulator-$port"; then
    echo "emulator-$port sudah jalan"
    return
  fi
  nohup emulator -avd "$avd" -port "$port" \
    -no-window -no-audio -no-boot-anim -no-snapshot -no-metrics \
    -gpu swiftshader_indirect -accel "$ACCEL" -cores "$EMU_CORES" -memory "$EMU_MEMORY" \
    -camera-back none -camera-front none \
    >"$LOG_DIR/emulator-$port.log" 2>&1 &
  echo "menyalakan emulator-$port ($avd, accel=$ACCEL, cores=$EMU_CORES, mem=$EMU_MEMORY)"
}

wait_boot() {
  local port="$1"
  adb -s "emulator-$port" wait-for-device
  for _ in $(seq 1 120); do
    if [ "$(adb -s "emulator-$port" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
      echo "emulator-$port siap"
      return 0
    fi
    sleep 2
  done
  echo "emulator-$port gagal boot, cek $LOG_DIR/emulator-$port.log" >&2
  return 1
}

forward_devtools() {
  local port="$1" cdp="$2" socket="$3"
  if [ -z "$socket" ]; then
    socket="$(adb -s "emulator-$port" shell cat /proc/net/unix 2>/dev/null \
      | grep -oE '[a-zA-Z0-9_.-]*devtools_remote[0-9_]*' | head -n1 | tr -d '\r')"
  fi
  if [ -z "$socket" ]; then
    echo "Socket DevTools belum ada di emulator-$port; buka dulu browser kustomnya." >&2
    return 1
  fi
  adb -s "emulator-$port" forward "tcp:$cdp" "localabstract:$socket" >/dev/null
  echo "emulator-$port -> http://127.0.0.1:$cdp  ($socket)"
}

forward_cinder() {
  local port="$1" mcp="$2"
  adb -s "emulator-$port" reverse --remove "tcp:$mcp" >/dev/null 2>&1 || true
  adb -s "emulator-$port" forward "tcp:$mcp" tcp:8789 >/dev/null 2>&1 \
    && echo "emulator-$port -> http://127.0.0.1:$mcp/mcp (Cinder MCP)" \
    || echo "emulator-$port: Cinder MCP belum bisa di-forward (aktifkan server MCP-nya)" >&2
}

case "$ACTION" in
  start)
    start_one "$AVD1" "$PORT1"
    start_one "$AVD2" "$PORT2"
    wait_boot "$PORT1"
    wait_boot "$PORT2"
    echo "Buka browser kustom di tiap emulator (mis. lewat adb shell am start), lalu: $0 forward"
    ;;
  forward)
    forward_devtools "$PORT1" "$CDP1" "$SOCKET1"
    forward_devtools "$PORT2" "$CDP2" "$SOCKET2"
    forward_cinder "$PORT1" "$MCP1"
    forward_cinder "$PORT2" "$MCP2"
    echo "CDP:    curl -s http://127.0.0.1:$CDP1/json/version"
    echo "Cinder: curl -s http://127.0.0.1:$MCP1/health"
    ;;
  status)
    adb devices -l
    adb forward --list
    ;;
  stop)
    adb -s "emulator-$PORT1" emu kill || true
    adb -s "emulator-$PORT2" emu kill || true
    ;;
  *)
    echo "pakai: $0 {start|forward|status|stop}" >&2
    exit 2
    ;;
esac
