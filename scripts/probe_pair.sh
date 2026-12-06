#!/usr/bin/env bash
# Jalankan dua probe Xenon paralel, masing-masing lewat satu emulator Android.
#
#   scripts/probe_pair.sh seed1.xyz seed2.xyz                 # backend CDP (Playwright)
#   BACKEND=cinder scripts/probe_pair.sh seed1.xyz seed2.xyz  # backend Cinder MCP
set -euo pipefail

SEED1="${1:?seed domain pertama}"
SEED2="${2:?seed domain kedua}"
OUT_ROOT="${OUT_ROOT:-out}"
WAIT_MS="${WAIT_MS:-3000}"
TEAM="${TEAM:-Xenon}"
AI_USED="${AI_USED:-DeepSeek Uncensored via Netra}"
PYTHON="${PYTHON:-python}"
BACKEND="${BACKEND:-cdp}"

CDP1="${CDP1:-http://127.0.0.1:9223}"
CDP2="${CDP2:-http://127.0.0.1:9224}"
CINDER1="${CINDER1:-http://127.0.0.1:8789/mcp}"
CINDER2="${CINDER2:-http://127.0.0.1:8790/mcp}"
CINDER_TOKEN="${CINDER_TOKEN:-}"

mkdir -p "$OUT_ROOT"

run_probe() {
  local seed="$1" endpoint="$2"
  local args=(--team "$TEAM" --ai-used "$AI_USED" --wait-ms "$WAIT_MS")
  if [ "$BACKEND" = "cinder" ]; then
    args+=(--cinder-url "$endpoint")
    if [ -n "$CINDER_TOKEN" ]; then
      args+=(--cinder-token "$CINDER_TOKEN")
    fi
  else
    args+=(--cdp-url "$endpoint" --mobile)
  fi
  "$PYTHON" xenon.py probe "$seed" "$OUT_ROOT/$seed" "${args[@]}"
  "$PYTHON" xenon.py audit "$OUT_ROOT/$seed/submission"
}

if [ "$BACKEND" = "cinder" ]; then
  ENDPOINT1="$CINDER1"
  ENDPOINT2="$CINDER2"
else
  ENDPOINT1="$CDP1"
  ENDPOINT2="$CDP2"
fi

run_probe "$SEED1" "$ENDPOINT1" &
PID1=$!
run_probe "$SEED2" "$ENDPOINT2" &
PID2=$!
wait "$PID1"
wait "$PID2"

echo "Selesai (backend=$BACKEND):"
echo "  $OUT_ROOT/$SEED1/submission"
echo "  $OUT_ROOT/$SEED2/submission"
