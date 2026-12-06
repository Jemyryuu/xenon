#!/usr/bin/env bash
# Full automation: probe -> TokenHarbor audit -> AI dossier -> build/audit -> report draft.
#
#   CONTACT=ketua@tim.id scripts/automate_full.sh gacor305.app apinaga.io
set -euo pipefail

SEEDS=("$@")
if [ "${#SEEDS[@]}" -eq 0 ]; then
  echo "pakai: $0 domain1 [domain2 ...]" >&2
  exit 2
fi

CINDER_URL="${CINDER_URL:-http://127.0.0.1:8789/mcp}"
CINDER_TOKEN="${CINDER_TOKEN:-}"
OUT_ROOT="${OUT_ROOT:-out}"
TEAM="${TEAM:-Xenon}"
AI_USED="${AI_USED:-DeepSeek Uncensored via Netra}"
CONTACT="${CONTACT:-}"
MAX_MIRRORS="${MAX_MIRRORS:-4}"

for seed in "${SEEDS[@]}"; do
  probe_dir="$OUT_ROOT/$seed"
  echo "=== $seed ==="

  if [ ! -f "$probe_dir/manifest.json" ]; then
    echo "[1/4] probe"
    python xenon.py probe "$seed" "$probe_dir" \
      --cinder-url "$CINDER_URL" ${CINDER_TOKEN:+--cinder-token "$CINDER_TOKEN"} \
      --mobile --max-mirrors "$MAX_MIRRORS" --timeout 20 \
      --team "$TEAM" --ai-used "$AI_USED"
    python xenon.py audit "$probe_dir/submission"
  else
    echo "[1/4] probe: pakai manifest yang sudah ada"
  fi

  echo "[2/4] audit TokenHarbor"
  python scripts/tokenharbor_audit.py "$probe_dir" || echo "  audit AI gagal, lanjut"

  echo "[3/4] AI dossier + build + audit"
  python scripts/ai_dossier.py "$probe_dir" --out "$probe_dir/submission-final" --force

  if [ -n "$CONTACT" ]; then
    echo "[4/4] report draft"
    python xenon.py report "$probe_dir" --contact "$CONTACT" || echo "  report gagal"
  fi
  echo "selesai: $probe_dir/submission-final"
done