#!/usr/bin/env python3
"""Audit dossier evidence with TokenHarbor (OpenAI-compatible, key rotation)."""

from __future__ import annotations

import json
import os
import sys
import time
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[1]


def base_url() -> str:
    return os.environ.get('TOKENHARBOR_BASE_URL', 'https://tokenharbor.ai/v1').rstrip('/')


def model_name() -> str:
    return os.environ.get('TOKENHARBOR_MODEL', 'deepseek-v4.1-flash:free')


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


def api_keys() -> list[str]:
    raw = (os.environ.get('TOKENHARBOR_API_KEYS')
           or os.environ.get('TOKENHARBOR_API_KEY', ''))
    keys = [key.strip() for key in raw.split(',') if key.strip()]
    if not keys:
        raise SystemExit('TOKENHARBOR_API_KEYS / TOKENHARBOR_API_KEY kosong')
    return keys


def manifest_path(value: str) -> Path:
    path = Path(value)
    return path / 'manifest.json' if path.is_dir() else path


def prompt(manifest: dict) -> str:
    lines = [
        'Kamu auditor dossier Hackathon 303 (anti-judi online).',
        'Periksa apakah klaim benar-benar didukung bukti. Jangan mengarang bukti.',
        f'Domain: {manifest.get("seed_domain", "")}',
        f'Kategori: {manifest.get("category_claim", "")}',
        f'Ringkasan: {manifest.get("summary", "")}',
        '',
        'Klaim dan bukti:',
    ]
    for item in manifest.get('evidence', []):
        codes = ', '.join(str(c.get('item_code', '')) for c in item.get('claims', []))
        fields = '; '.join(f'{k}={v}' for k, v in item.get('fields', [])[:10])
        quote = str(item.get('quote', '')).replace('\n', ' ')[:300]
        lines.append(f'- [{codes}] {item.get("title", "")} :: {fields} :: {quote}')
    lines += [
        '',
        'Jawab singkat, bahasa Indonesia, dengan bagian:',
        '1. Klaim mana yang lemah/tidak didukung dan sebaiknya dihapus.',
        '2. Klaim yang salah kategori atau berisiko dikoreksi.',
        '3. Inkonsistensi pembayaran/legal yang terlihat.',
        '4. Klaim yang masih kurang (mis. ACT_*, DEEP_*, klaster).',
        '5. Ringkasan 3 kalimat yang aman untuk dossier.',
    ]
    return '\n'.join(lines)


def ask(text: str, keys: list[str]) -> str:
    body = json.dumps({
        'model': model_name(),
        'messages': [{'role': 'user', 'content': text}],
        'temperature': 0.2,
        'max_tokens': 900,
    }).encode('utf-8')
    last = 'unknown'
    for attempt in range(3):
        for key in keys:
            request = Request(
                f'{base_url()}/chat/completions', data=body, method='POST',
                headers={'Authorization': f'Bearer {key}', 'Content-Type': 'application/json'},
            )
            try:
                with urlopen(request, timeout=120) as response:
                    data = json.loads(response.read().decode('utf-8', errors='replace'))
                return str(data['choices'][0]['message']['content'])
            except HTTPError as error:
                last = f'HTTP {error.code}'
                if error.code in {401, 403, 429} or error.code >= 500:
                    continue
                detail = error.read(300).decode('utf-8', errors='replace')
                raise SystemExit(f'TokenHarbor {last}: {detail}')
            except (URLError, TimeoutError, OSError) as error:
                last = str(error)
        time.sleep(2 * (attempt + 1))
    raise SystemExit(f'TokenHarbor gagal: {last}')


def main() -> int:
    if len(sys.argv) < 2:
        raise SystemExit('pakai: tokenharbor_audit.py out/domain [out/domain2 ...]')
    load_env()
    keys = api_keys()
    for value in sys.argv[1:]:
        path = manifest_path(value)
        manifest = json.loads(path.read_text(encoding='utf-8-sig'))
        text = ask(prompt(manifest), keys)
        out = path.parent / 'raw' / 'ai-audit.md'
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(
            f'# Audit TokenHarbor\n\nModel: {model_name()}\n\n{text}\n', encoding='utf-8',
        )
        label = f'{model_name()} via TokenHarbor (audit)'
        used = manifest.setdefault('ai_used', [])
        if label not in used:
            used.append(label)
            path.write_text(
                json.dumps(manifest, ensure_ascii=False, indent=2) + '\n', encoding='utf-8',
            )
        print(out)
    return 0


if __name__ == '__main__':
    sys.exit(main())