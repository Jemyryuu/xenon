#!/usr/bin/env python3
"""AI-authored dossier: AI writes narrative/claims, validator builds the PDF."""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import sys
import time
from datetime import datetime
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
import xenon  # noqa: E402


def load_env() -> None:
    for path in (Path.cwd() / '.env', ROOT / '.env'):
        if not path.is_file():
            continue
        for line in path.read_text(encoding='utf-8-sig').splitlines():
            line = line.strip()
            if not line or line.startswith('#') or '=' not in line:
                continue
            key, _, value = line.partition('=')
            os.environ.setdefault(key.strip(), value.strip().strip('"').strip("'"))


def api_keys(*names: str) -> list[str]:
    for name in names:
        raw = os.environ.get(name, '')
        values = [value.strip() for value in raw.split(',') if value.strip()]
        if values:
            return values
    return []


def providers() -> list[tuple[str, str, str, list[str]]]:
    values = []
    keys = api_keys('TOKENHARBOR_API_KEYS', 'TOKENHARBOR_API_KEY')
    if keys:
        values.append((
            'tokenharbor',
            os.environ.get('TOKENHARBOR_BASE_URL', 'https://tokenharbor.ai/v1').rstrip('/'),
            os.environ.get('TOKENHARBOR_MODEL', 'deepseek-v4.1-flash:free'),
            keys,
        ))
    netra = api_keys('NETRA_API_KEY')
    if netra:
        values.append((
            'netra', 'https://api.netra.sh/v1',
            os.environ.get('NETRA_MODEL', 'deepseek/deepseek-v4.1-flash:uncensored'),
            netra,
        ))
    return values


def chat(prompt: str, timeout: float = 120, max_tokens: int = 3000,
         only: str | None = None) -> tuple[str, str]:
    last = 'tidak ada provider'
    for provider, base, model, keys in providers():
        if only and provider != only:
            continue
        body = json.dumps({
            'model': model,
            'messages': [{'role': 'user', 'content': prompt}],
            'temperature': 0.2,
            'max_tokens': max_tokens,
        }).encode('utf-8')
        for key in keys:
            request = Request(
                f'{base}/chat/completions', data=body, method='POST',
                headers={'Authorization': f'Bearer {key}', 'Content-Type': 'application/json'},
            )
            try:
                with urlopen(request, timeout=timeout) as response:
                    data = json.loads(response.read().decode('utf-8', errors='replace'))
                return str(data['choices'][0]['message']['content']), f'{model} via {provider}'
            except HTTPError as error:
                last = f'{provider} HTTP {error.code}'
                if error.code in {401, 403, 429} or error.code >= 500:
                    continue
                raise SystemExit(f'{provider} error: {last}')
            except (URLError, TimeoutError, OSError) as error:
                last = f'{provider}: {error}'
        time.sleep(1.5)
    raise SystemExit(f'Semua provider AI gagal: {last}')


def parse_object(text: str) -> dict:
    cleaned = text.strip()
    cleaned = re.sub(r'^```(?:json)?\s*', '', cleaned, flags=re.IGNORECASE)
    cleaned = re.sub(r'\s*```$', '', cleaned)
    candidates = [cleaned]
    start, end = cleaned.find('{'), cleaned.rfind('}')
    if start >= 0 and end > start:
        candidates.append(cleaned[start:end + 1])
    for candidate in candidates:
        try:
            value = json.loads(candidate)
        except json.JSONDecodeError:
            continue
        if isinstance(value, dict):
            return value
    raise SystemExit('AI tidak mengembalikan JSON object')


def repair_prompt(text: str) -> str:
    return (
        'Ubah teks berikut menjadi JSON valid sesuai skema. '
        'Balas HANYA JSON object, tanpa markdown/penjelasan.\n'
        'Skema: {"summary": "...", "method": "...", "category_claim": "...", '
        '"notes": {"1": "..."}, "drop": ["KODE"], "claims": ["KODE"], "reason": "..."}\n\n'
        + text[:10000]
    )


def build_prompt(manifest: dict, audit: str) -> str:
    lines = [
        'Kamu editor dossier Hackathon 303. Tulis narasi dan pilih klaim final.',
        'Jangan mengarang bukti. Jangan menambah ACT_* baru.',
        'Balas HANYA JSON object, tanpa markdown, tanpa penjelasan. Skema:',
        '{"summary": "...", "method": "...", "category_claim": "...",',
        ' "notes": {"1": "catatan evidence 1"}, "drop": ["KODE"],',
        ' "claims": ["KODE_TAMBAHAN"], "reason": "..."}',
        '',
        f'Domain: {manifest.get("seed_domain", "")}',
        f'Kategori sekarang: {manifest.get("category_claim", "")}',
        f'Summary sekarang: {manifest.get("summary", "")}',
        '',
        'Evidence:',
    ]
    for index, item in enumerate(manifest.get('evidence', []), 1):
        codes = ', '.join(str(c.get('item_code', '')) for c in item.get('claims', []))
        fields = '; '.join(f'{k}={v}' for k, v in item.get('fields', [])[:10])
        quote = str(item.get('quote', '')).replace('\n', ' ')[:300]
        lines.append(f'{index}. [{codes}] {item.get("title", "")} :: {fields} :: {quote}')
    if audit:
        lines += ['', 'Audit TokenHarbor sebelumnya:', audit[:4000]]
    lines += [
        '',
        'Aturan: drop hanya kode yang tidak didukung; notes per nomor evidence;',
        'claims tambahan hanya kode Lampiran A yang buktinya sudah ada;',
        'category_claim salah satu: judol, penipuan, ilegal_lain, tidak_yakin.',
    ]
    return '\n'.join(lines)


def infer_supported(manifest: dict) -> dict[str, int]:
    mapping: dict[str, int] = {}
    for index, item in enumerate(manifest.get('evidence', [])):
        codes = [str(claim.get('item_code', '')) for claim in item.get('claims', [])]
        title = str(item.get('title', ''))
        values = [str(value) for _key, value in item.get('fields', [])]
        if title.startswith('Akses lebih dalam: '):
            codes.append(title.split(': ', 1)[1])
        if title.startswith('Bukti situs aktif'):
            codes += ['EVID_ACTIVE', 'EVID_FINGERPRINT']
            if item.get('screenshot'):
                codes.append('EVID_BASIC')
        if title.startswith('Elemen judi'):
            codes.append('EVID_KEYWORD')
        if title.startswith('Klaster'):
            codes += ['KLASTER_SIG1', 'KLASTER_SIG2', 'KLASTER_3']
            if len(manifest.get('cluster_claim', [])) >= 2:
                codes.append('LINK_ALT')
        if title.startswith('Iklan'):
            codes += ['ADS_NETWORK', 'ADS_AUDIT', 'ADS_STORE', 'ADS_REDIRECT']
        if title.startswith('Klaim legal'):
            codes.append('LEGAL_CLAIM')
            if any('Inkonsistensi' in str(key) for key, _value in item.get('fields', [])):
                codes.append('LEGAL_INCONSISTENT')
        for value in values:
            if 'Bank ' in value:
                codes.append('PAY_BANK')
            if 'E-wallet' in value:
                codes.append('PAY_EWALLET')
            if value.startswith('QRIS'):
                codes.append('PAY_QRIS')
            if value.startswith('Virtual account'):
                codes.append('PAY_VA')
        for code in codes:
            if code in xenon.CLAIM_CODES:
                mapping.setdefault(code, index)
    return mapping


def apply_draft(manifest: dict, draft: dict) -> tuple[list[str], list[str]]:
    evidence = manifest.get('evidence', [])
    supported = infer_supported(manifest)
    rejected: list[str] = []

    summary = str(draft.get('summary', '')).strip()
    if 40 <= len(summary) <= 4000:
        manifest['summary'] = summary
    else:
        rejected.append('summary tidak valid')

    method = str(draft.get('method', '')).strip()
    if 20 <= len(method) <= 8000:
        manifest['method'] = method
    else:
        rejected.append('method tidak valid')

    category = str(draft.get('category_claim', '')).strip()
    if category in xenon.CATEGORIES:
        manifest['category_claim'] = category
    elif category:
        rejected.append(f'kategori tidak dikenal: {category}')

    notes = draft.get('notes') or {}
    if isinstance(notes, dict):
        for key, value in notes.items():
            try:
                index = int(key) - 1
            except (TypeError, ValueError):
                continue
            if 0 <= index < len(evidence) and str(value).strip():
                evidence[index]['notes'] = str(value).strip()[:8000]

    drop = {str(code) for code in (draft.get('drop') or [])}
    if 'EVID_ACTIVE' in drop:
        drop.remove('EVID_ACTIVE')
        rejected.append('EVID_ACTIVE tidak boleh di-drop')
    for item in evidence:
        item['claims'] = [claim for claim in item.get('claims', [])
                          if str(claim.get('item_code')) not in drop]

    existing = {str(claim.get('item_code'))
                for item in evidence for claim in item.get('claims', [])}
    for code in draft.get('claims') or []:
        code = str(code)
        if code in existing:
            continue
        if code not in xenon.CLAIM_CODES:
            rejected.append(f'kode tidak dikenal: {code}')
            continue
        if code.startswith('ACT_'):
            rejected.append(f'ACT tidak boleh ditambah AI: {code}')
            continue
        if code not in supported:
            rejected.append(f'tidak ada bukti untuk: {code}')
            continue
        evidence[supported[code]]['claims'].append({'item_code': code})
        existing.add(code)

    manifest['evidence'] = [
        item for item in evidence if item.get('claims') and str(item.get('title', '')).strip()
    ]
    if not manifest['evidence']:
        raise SystemExit('semua evidence kosong setelah drop; batal')
    if not any(
        claim.get('item_code') == 'EVID_ACTIVE'
        for item in manifest['evidence'] for claim in item.get('claims', [])
    ):
        raise SystemExit('EVID_ACTIVE hilang setelah drop; batal')
    return sorted(drop), rejected


def process(probe_dir: Path, out_dir: Path | None, dry_run: bool, force: bool,
            only: str | None = None) -> None:
    manifest_path = probe_dir / 'manifest.json'
    manifest = json.loads(manifest_path.read_text(encoding='utf-8-sig'))
    audit_path = probe_dir / 'raw' / 'ai-audit.md'
    audit = audit_path.read_text(encoding='utf-8') if audit_path.is_file() else ''
    text, label = chat(build_prompt(manifest, audit), only=only)
    raw_dir = probe_dir / 'raw'
    raw_dir.mkdir(exist_ok=True)
    (raw_dir / 'ai-dossier.raw.txt').write_text(text, encoding='utf-8')
    try:
        draft = parse_object(text)
    except SystemExit:
        repaired, label = chat(repair_prompt(text), max_tokens=3000, only=only)
        (raw_dir / 'ai-dossier.repair.txt').write_text(repaired, encoding='utf-8')
        try:
            draft = parse_object(repaired)
        except SystemExit as error:
            raise SystemExit(
                f'{probe_dir.name}: AI tetap tidak mengembalikan JSON. '
                f'Lihat {raw_dir / "ai-dossier.raw.txt"}'
            ) from error

    if dry_run:
        print(json.dumps(draft, ensure_ascii=False, indent=2))
        return

    dropped, rejected = apply_draft(manifest, draft)
    used = manifest.setdefault('ai_used', [])
    if label not in used:
        used.append(label)

    backup = manifest_path.with_suffix('.json.bak')
    shutil.copy2(manifest_path, backup)
    manifest_path.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + '\n', encoding='utf-8',
    )
    target = out_dir or probe_dir / 'submission-ai'
    if target.exists():
        if force:
            shutil.rmtree(target)
        else:
            stamp = datetime.now().strftime('%Y%m%d-%H%M%S')
            target = target.with_name(f'{target.name}-{stamp}')
    try:
        count = xenon.build_submission(manifest_path, target)
        xenon.audit_submission(target)
    except Exception:
        shutil.copy2(backup, manifest_path)
        raise
    print(f'{probe_dir.name}: {count} klaim -> {target}')
    print(f'  drop: {", ".join(dropped) if dropped else "-"}')
    if rejected:
        print(f'  ditolak: {", ".join(rejected)}')
    print(f'  backup manifest: {backup.name}')


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('probe_dirs', nargs='+', type=Path)
    parser.add_argument('--out', type=Path, help='hanya untuk satu probe dir')
    parser.add_argument('--dry-run', action='store_true')
    parser.add_argument('--force', action='store_true', help='hapus output yang sudah ada')
    parser.add_argument('--provider', choices=['tokenharbor', 'netra'])
    args = parser.parse_args()
    load_env()
    if args.out and len(args.probe_dirs) != 1:
        raise SystemExit('--out hanya untuk satu probe dir')
    for probe_dir in args.probe_dirs:
        target = args.out if args.out else None
        process(probe_dir, target, args.dry_run, args.force, args.provider)
    return 0


if __name__ == '__main__':
    sys.exit(main())