#!/usr/bin/env bash
# Jalankan dua probe Xenon paralel, masing-masing lewat satu emulator Android (CDP).
#
#   scripts/probe_pair.sh slot-satu.xyz slot-dua.xyz
set -euo pipefail

SEED1="${1:?seed domain pertama}"
SEED2="${2:?seed domain kedua}"
OUT_ROOT="${OUT_ROOT:-out}"
CDP1="${CDP1:-http://127.0.0.1:9223}"
CDP2="${CDP2:-http://127.0.0.1:9224}"
WAIT_MS="${WAIT_MS:-3000}"
TEAM="${TEAM:-Xenon}"
AI_USED="${AI_USED:-DeepSeek Uncensored via Netra}"
PYTHON="${PYTHON:-python}"

mkdir -p "$OUT_ROOT"

run_probe() {
  local seed="$1" cdp="$2"
  "$PYTHON" xenon.py probe "$seed" "$OUT_ROOT/$seed" \
    --team "$TEAM" --ai-used "$AI_USED" \
    --cdp-url "$cdp" --mobile --wait-ms "$WAIT_MS"
  "$PYTHON" xenon.py audit "$OUT_ROOT/$seed/submission"
}

run_probe "$SEED1" "$CDP1" &
PID1=$!
run_probe "$SEED2" "$CDP2" &
PID2=$!
wait "$PID1"
wait "$PID2"

echo "Selesai:"
echo "  $OUT_ROOT/$SEED1/submission"
echo "  $OUT_ROOT/$SEED2/submission"
