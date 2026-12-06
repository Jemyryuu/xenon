"""API-key and environment helpers for Xenon."""

from __future__ import annotations

import importlib.util
import json
import os
import shutil
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

NETRA_URL = 'https://api.netra.sh/v1/chat/completions'
NETRA_MODEL = 'deepseek/deepseek-v4.1-flash:uncensored'
ENV_KEYS = (
    ('NETRA_API_KEY', 'Netra / DeepSeek Uncensored (wajib hackathon)'),
    ('SHODAN_API_KEY', 'Shodan host metadata'),
    ('CENSYS_API_TOKEN', 'Censys host metadata'),
    ('URLSCAN_API_KEY', 'urlscan.io untuk kirim scan (pencarian tanpa key)'),
    ('XENON_SMTP_HOST', 'SMTP host untuk report/send'),
    ('XENON_SMTP_USER', 'SMTP user'),
    ('XENON_SMTP_PASSWORD', 'SMTP password'),
    ('XENON_SMTP_FROM', 'SMTP alamat pengirim'),
)
BINARIES = (
    ('subfinder', 'subdomain discovery'),
    ('dnsx', 'rekaman DNS massal'),
    ('gowitness', 'screenshot massal (opsional)'),
)
BROWSER_PATHS = (
    r'C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe',
    r'C:\Program Files\Microsoft\Edge\Application\msedge.exe',
    r'C:\Program Files\Google\Chrome\Application\chrome.exe',
    r'C:\Program Files (x86)\Google\Chrome\Application\chrome.exe',
)
ENV_PATHS = (Path.cwd() / '.env', Path(__file__).resolve().parent / '.env')


def load_env(paths: tuple[Path, ...] | None = None) -> list[str]:
    loaded = []
    for path in (paths or ENV_PATHS):
        if not path.is_file():
            continue
        for line in path.read_text(encoding='utf-8-sig').splitlines():
            line = line.strip()
            if not line or line.startswith('#') or '=' not in line:
                continue
            key, _, value = line.partition('=')
            key = key.strip()
            value = value.strip().strip('"').strip("'")
            if key and key not in os.environ:
                os.environ[key] = value
        loaded.append(str(path))
    return loaded


def netra_chat(prompt: str, model: str = NETRA_MODEL, timeout: float = 90,
               temperature: float = 0.2) -> str:
    key = os.environ.get('NETRA_API_KEY') or os.environ.get('NETRA_KEY') or ''
    if not key:
        raise ValueError('NETRA_API_KEY belum diisi; simpan di .env atau export di shell')
    payload = json.dumps({
        'model': model,
        'messages': [{'role': 'user', 'content': prompt}],
        'temperature': temperature,
    }).encode('utf-8')
    request = Request(
        NETRA_URL, data=payload, method='POST',
        headers={'Authorization': f'Bearer {key}', 'Content-Type': 'application/json'},
    )
    try:
        with urlopen(request, timeout=timeout) as response:
            data = json.loads(response.read().decode('utf-8', errors='replace'))
    except HTTPError as error:
        detail = error.read(500).decode('utf-8', errors='replace')
        raise ValueError(f'Netra HTTP {error.code}: {detail}') from error
    except (URLError, TimeoutError, OSError) as error:
        raise ValueError(f'Netra tidak dapat dihubungi: {error}') from error
    try:
        return str(data['choices'][0]['message']['content'])
    except (KeyError, IndexError, TypeError) as error:
        raise ValueError(f'Netra: respons tidak dikenali: {str(data)[:200]}') from error


def _browser() -> str:
    for candidate in ('msedge', 'chrome', 'chromium', 'google-chrome', 'chromium-browser'):
        found = shutil.which(candidate)
        if found:
            return found
    for path in BROWSER_PATHS:
        if Path(path).is_file():
            return path
    return ''


def status_lines() -> list[str]:
    lines = ['API key (nilai tidak pernah ditampilkan):']
    for name, note in ENV_KEYS:
        mark = 'OK' if os.environ.get(name) else '--'
        lines.append(f'  [{mark}] {name}  - {note}')
    lines.append('')
    lines.append('Tool dan browser:')
    for name, note in BINARIES:
        found = shutil.which(name)
        lines.append(f'  [{"OK" if found else "--"}] {name}  - {note}')
    lines.append(f'  [{"OK" if importlib.util.find_spec("playwright") else "--"}] '
                 f'playwright  - render JavaScript + screenshot')
    browsers = _browser()
    lines.append(f'  [{"OK" if browsers else "--"}] browser headless  - {browsers or "tidak ditemukan"}')
    lines.append('')
    env_files = ', '.join(str(path) for path in ENV_PATHS if path.is_file()) or 'tidak ada'
    lines.append('Berkas .env: ' + env_files)
    return lines


def smtp_example() -> dict[str, str]:
    return {
        'host': 'smtp.example.com',
        'port': '587',
        'user': 'akun@example.com',
        'password': 'isi-password',
        'from': 'akun@example.com',
        'ssl': 'false',
    }
