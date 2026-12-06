#!/usr/bin/env bash
# Kelola dua instance Redroid (Android in Docker) + port DevTools untuk Xenon.
# Tidak butuh KVM/nested virtualization, jauh lebih murah dari emulator penuh.
#
#   scripts/redroid.sh setup     # docker + adb + modul binder + image
#   scripts/redroid.sh start     # dua container, tunggu boot
#   scripts/redroid.sh forward   # adb connect + forward DevTools (9223/9224)
#   scripts/redroid.sh status
#   scripts/redroid.sh stop
set -euo pipefail

ACTION="${1:-start}"
IMAGE="${IMAGE:-redroid/redroid:14.0.0-latest}"
NAME1="${NAME1:-redroid1}"
NAME2="${NAME2:-redroid2}"
PORT1="${PORT1:-5555}"
PORT2="${PORT2:-5556}"
CDP1="${CDP1:-9223}"
CDP2="${CDP2:-9224}"
SOCKET1="${SOCKET1:-}"
SOCKET2="${SOCKET2:-}"
WIDTH="${WIDTH:-412}"
HEIGHT="${HEIGHT:-915}"
DPI="${DPI:-420}"
GPU_MODE="${GPU_MODE:-guest}"
MEM1="${MEM1:-3072m}"
MEM2="${MEM2:-3072m}"
CPU1="${CPU1:-2}"
CPU2="${CPU2:-2}"
DATA_DIR="${DATA_DIR:-$HOME/redroid}"

adb_connect() {
  adb start-server >/dev/null
  adb connect "127.0.0.1:$PORT1" >/dev/null 2>&1 || true
  adb connect "127.0.0.1:$PORT2" >/dev/null 2>&1 || true
}

setup() {
  sudo apt-get update
  sudo apt-get install -y docker.io adb
  sudo systemctl enable --now docker
  if ! sudo modprobe binder_linux; then
    echo "binder_linux belum ada. Coba: sudo apt-get install -y linux-modules-extra-\$(uname -r)" >&2
    echo "lalu ulangi 'scripts/redroid.sh setup'." >&2
    exit 1
  fi
  sudo modprobe ashmem_linux 2>/dev/null || true
  sudo docker pull "$IMAGE"
}

start_one() {
  local name="$1" port="$2" mem="$3" cpu="$4"
  if sudo docker ps --format '{{.Names}}' | grep -qx "$name"; then
    echo "$name sudah jalan"
    return
  fi
  mkdir -p "$DATA_DIR/$name"
  sudo docker run -itd --rm --privileged --name "$name" \
    --memory "$mem" --cpus "$cpu" \
    -v "$DATA_DIR/$name:/data" \
    -p "$port:5555" \
    "$IMAGE" \
    "androidboot.redroid_width=$WIDTH" \
    "androidboot.redroid_height=$HEIGHT" \
    "androidboot.redroid_dpi=$DPI" \
    "androidboot.redroid_gpu_mode=$GPU_MODE" \
    "androidboot.redroid_fps=30" >/dev/null
  echo "$name jalan di port $port (mem=$mem, cpu=$cpu)"
}

wait_boot() {
  local serial="$1"
  adb -s "$serial" wait-for-device
  for _ in $(seq 1 150); do
    if [ "$(adb -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
      echo "$serial siap"
      return 0
    fi
    sleep 2
  done
  echo "$serial gagal boot; cek: sudo docker logs $2" >&2
  return 1
}

forward_devtools() {
  local serial="$1" cdp="$2" socket="$3"
  if [ -z "$socket" ]; then
    socket="$(adb -s "$serial" shell cat /proc/net/unix 2>/dev/null \
      | grep -oE '[a-zA-Z0-9_.-]*devtools_remote[0-9_]*' | head -n1 | tr -d '\r')"
  fi
  if [ -z "$socket" ]; then
    echo "Socket DevTools belum ada di $serial; buka dulu browser kustomnya." >&2
    return 1
  fi
  adb -s "$serial" forward "tcp:$cdp" "localabstract:$socket" >/dev/null
  echo "$serial -> http://127.0.0.1:$cdp  ($socket)"
}

case "$ACTION" in
  setup)
    setup
    ;;
  start)
    start_one "$NAME1" "$PORT1" "$MEM1" "$CPU1"
    start_one "$NAME2" "$PORT2" "$MEM2" "$CPU2"
    adb_connect
    wait_boot "127.0.0.1:$PORT1" "$NAME1"
    wait_boot "127.0.0.1:$PORT2" "$NAME2"
    echo "Pasang browser kustom:"
    echo "  adb -s 127.0.0.1:$PORT1 install -r browser.apk"
    echo "  adb -s 127.0.0.1:$PORT2 install -r browser.apk"
    ;;
  forward)
    adb_connect
    forward_devtools "127.0.0.1:$PORT1" "$CDP1" "$SOCKET1"
    forward_devtools "127.0.0.1:$PORT2" "$CDP2" "$SOCKET2"
    echo "Tes: curl -s http://127.0.0.1:$CDP1/json/version"
    ;;
  status)
    sudo docker ps --format 'table {{.Names}}\t{{.Image}}\t{{.Ports}}'
    adb devices -l
    adb forward --list
    ;;
  stop)
    sudo docker rm -f "$NAME1" "$NAME2" >/dev/null 2>&1 || true
    ;;
  *)
    echo "pakai: $0 {setup|start|forward|status|stop}" >&2
    exit 2
    ;;
esac
