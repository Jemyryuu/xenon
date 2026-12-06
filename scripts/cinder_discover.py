#!/usr/bin/env python3
"""Discover gambling domains with AI + Cinder MCP browser.

Alur:
1. AI menyusun query pencarian dari topik.
2. Cinder membuka mesin pencari dan mengekstrak link.
3. AI memilih domain yang paling relevan.
4. Cinder membuka tiap domain; verifikasi keyword/pembayaran deterministik.
5. Tulis candidates.json + candidates.txt untuk dipakai `xenon.py probe`.
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import re
import sys
import time
from datetime import datetime
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import parse_qs, quote_plus, unquote, urlsplit
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
import probe  # noqa: E402

EXCLUDE = {
    'bing.com', 'google.com', 'duckduckgo.com', 'yahoo.com', 'microsoft.com',
    'facebook.com', 'instagram.com', 'x.com', 'twitter.com', 'tiktok.com',
    'youtube.com', 'wikipedia.org', 'reddit.com', 'linkedin.com', 'pinterest.com',
    'cloudflare.com', 'wordpress.org', 'blogspot.com', 'medium.com',
}
STRONG = {'slot', 'gacor', 'togel', 'judi', 'kasino', 'casino', 'maxwin', 'rtp'}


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


def _keys(*names: str) -> list[str]:
    for name in names:
        raw = os.environ.get(name, '')
        values = [value.strip() for value in raw.split(',') if value.strip()]
        if values:
            return values
    return []


def providers() -> list[tuple[str, str, str, list[str]]]:
    values = []
    th_keys = _keys('TOKENHARBOR_API_KEYS', 'TOKENHARBOR_API_KEY')
    if th_keys:
        values.append((
            'tokenharbor',
            os.environ.get('TOKENHARBOR_BASE_URL', 'https://tokenharbor.ai/v1').rstrip('/'),
            os.environ.get('TOKENHARBOR_MODEL', 'deepseek-v4.1-flash:free'),
            th_keys,
        ))
    netra_keys = _keys('NETRA_API_KEY')
    if netra_keys:
        values.append((
            'netra', 'https://api.netra.sh/v1',
            os.environ.get('NETRA_MODEL', 'deepseek/deepseek-v4.1-flash:uncensored'),
            netra_keys,
        ))
    return values


def chat(prompt: str, timeout: float = 120, max_tokens: int = 700) -> str:
    body = json.dumps({
        'model': '',
        'messages': [{'role': 'user', 'content': prompt}],
        'temperature': 0.3,
        'max_tokens': max_tokens,
    }).encode('utf-8')
    last = 'tidak ada provider'
    for provider, base, model, keys in providers():
        payload = json.loads(body)
        payload['model'] = model
        data = json.dumps(payload).encode('utf-8')
        for key in keys:
            request = Request(
                f'{base}/chat/completions', data=data, method='POST',
                headers={'Authorization': f'Bearer {key}', 'Content-Type': 'application/json'},
            )
            try:
                with urlopen(request, timeout=timeout) as response:
                    result = json.loads(response.read().decode('utf-8', errors='replace'))
                return str(result['choices'][0]['message']['content'])
            except HTTPError as error:
                last = f'{provider} HTTP {error.code}'
                if error.code in {401, 403, 429} or error.code >= 500:
                    continue
                raise SystemExit(f'{provider} error: {last}')
            except (URLError, TimeoutError, OSError) as error:
                last = f'{provider}: {error}'
        time.sleep(1.5)
    raise SystemExit(f'Semua provider AI gagal: {last}')


def parse_list(text: str) -> list[str]:
    match = re.search(r'\[[\s\S]*?\]', text)
    if match:
        try:
            value = json.loads(match.group(0))
        except json.JSONDecodeError:
            value = None
        if isinstance(value, list):
            return [str(item).strip() for item in value if str(item).strip()]
    return re.findall(r'[a-z0-9][a-z0-9.-]+\.[a-z]{2,}', text.lower())


def queries_prompt(topic: str, count: int) -> str:
    return (
        f'Topik: {topic}. Buat {count} query pencarian web (bahasa Indonesia) '
        'yang akan memunculkan situs judi online, mirror, dan halaman deposit. '
        'Balas HANYA JSON array string, tanpa penjelasan.'
    )


def rank_prompt(topic: str, domains: list[str], limit: int) -> str:
    return (
        f'Topik: {topic}. Dari domain hasil pencarian berikut, pilih maksimal {limit} '
        'yang paling mungkin situs judi online Indonesia. Jangan menambah domain baru. '
        'Balas HANYA JSON array domain.\n' + json.dumps(domains, ensure_ascii=False)
    )


def search_links(cinder: probe.Cinder, query: str,
                 engine: str = 'bing', debug_dir: Path | None = None) -> tuple[list[str], str]:
    if engine == 'duckduckgo':
        url = f'https://html.duckduckgo.com/html/?q={quote_plus(query)}'
    else:
        url = f'https://www.bing.com/search?q={quote_plus(query)}&count=30&cc=ID&setlang=id'
    opened = cinder.rpc('tools/call', {
        'name': 'browser_open', 'arguments': {'url': url, 'maxText': 8000},
    })
    payload = cinder._json_text(opened)
    tab_id = int(payload.get('tabId') or 0)
    if not tab_id:
        return [], ''
    try:
        expr = (
            "JSON.stringify(Array.from(document.querySelectorAll('a'))"
            ".map(a=>a.href).filter(h=>/^https?:/.test(h)))"
        )
        evaluated = cinder.rpc('tools/call', {
            'name': 'browser_eval', 'arguments': {'tabId': tab_id, 'expr': expr},
        })
        raw = str(cinder._json_text(evaluated).get('result') or '')
        try:
            links = json.loads(raw)
        except json.JSONDecodeError:
            links = re.findall(r'https?://[^\s"\\]+', raw)
        links = [str(link) for link in links if str(link).startswith('http')]
        text = str(payload.get('textExcerpt') or '')
        if debug_dir is not None:
            debug_dir.mkdir(parents=True, exist_ok=True)
            name = re.sub(r'[^a-z0-9]+', '-', query.lower()).strip('-')[:50] or 'query'
            (debug_dir / f'search-{name}.txt').write_text(
                f'URL: {url}\n\nTEXT:\n{text}\n\nLINKS:\n' + '\n'.join(links) + '\n',
                encoding='utf-8',
            )
        return links, text
    finally:
        cinder.rpc('tools/call', {'name': 'browser_close_tab', 'arguments': {'tabId': tab_id}})


def real_url(href: str) -> str:
    parts = urlsplit(href)
    query = parse_qs(parts.query)
    host = (parts.hostname or '').lower()
    if 'bing.com' in host and '/ck/a' in parts.path:
        value = query.get('u', [''])[0]
        if value.startswith('a1'):
            value = value[2:]
        try:
            value += '=' * (-len(value) % 4)
            return base64.urlsafe_b64decode(value).decode('utf-8', errors='replace')
        except (ValueError, TypeError):
            return href
    if 'duckduckgo.com' in host and parts.path.startswith('/l/'):
        return unquote(query.get('uddg', [''])[0]) or href
    return href


def domains_from(links: list[str]) -> list[str]:
    domains = []
    for link in links:
        host = urlsplit(real_url(link)).hostname or ''
        registered = probe.registrable(host.lower())
        if not registered or registered in EXCLUDE:
            continue
        if any(registered == item or registered.endswith('.' + item) for item in EXCLUDE):
            continue
        if registered not in domains:
            domains.append(registered)
    return domains


def rss_links(query: str) -> list[str]:
    fetcher = probe.Fetcher(probe.Options(timeout=20))
    result = fetcher.get(
        f'https://www.bing.com/search?format=rss&q={quote_plus(query)}',
        accept='application/rss+xml',
    )
    if result.status != 200:
        return []
    links = re.findall(r'<link>(https?://[^<]+)</link>', result.text)
    return [link for link in links if 'bing.com' not in urlsplit(link).hostname]


def verify(cinder: probe.Cinder, domain: str, out_dir: Path, timeout: float) -> dict | None:
    for scheme in ('https', 'http'):
        url = f'{scheme}://{domain}/'
        shot = out_dir / 'raw' / f'{re.sub(r"[^a-z0-9.-]+", "_", domain)}.jpg'
        rendered = cinder.render(url, shot=shot)
        if not rendered:
            continue
        text = rendered.text or rendered.html
        keywords = probe.collect_keywords(text + '\n' + rendered.title)
        payments = probe.collect_payments(text, url)
        score = sum(min(count, 3) * probe.JUDOL_WORDS[word]
                    for word, count in keywords.items()) + len(payments) * 4
        if not keywords and not payments:
            continue
        return {
            'domain': domain,
            'url': rendered.url,
            'title': rendered.title,
            'status': rendered.status,
            'score': score,
            'keywords': keywords,
            'payments': payments,
            'screenshot': str(shot.relative_to(out_dir)) if shot.is_file() else '',
        }
    return None


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--topic', '-t', default='slot gacor')
    parser.add_argument('--query', '-q', action='append', default=[])
    parser.add_argument('--out', type=Path, default=Path('out/discovery'))
    parser.add_argument('--cinder-url', default='http://127.0.0.1:8789/mcp')
    parser.add_argument('--cinder-token', default='')
    parser.add_argument('--max-queries', type=int, default=5)
    parser.add_argument('--max-candidates', type=int, default=10)
    parser.add_argument('--links-file', type=Path, help='file berisi URL/domain, lewati pencarian')
    parser.add_argument('--timeout', type=float, default=30)
    args = parser.parse_args()

    load_env()
    args.out.mkdir(parents=True, exist_ok=True)
    options = probe.Options(
        cinder_url=args.cinder_url, cinder_token=args.cinder_token,
        timeout=args.timeout, screenshot=True,
    )
    cinder = probe.Cinder(options)
    if not cinder.start():
        raise SystemExit(f'Cinder MCP tidak bisa dihubungi: {args.cinder_url}')

    queries = args.query or parse_list(chat(queries_prompt(args.topic, args.max_queries)))
    queries = [query for query in dict.fromkeys(queries) if query][:args.max_queries]
    if not queries:
        queries = [args.topic]
    print('Query:', ', '.join(queries))

    found: list[str] = []
    if args.links_file:
        links = [line.strip() for line in args.links_file.read_text(
            encoding='utf-8-sig').splitlines() if line.strip()]
        found = domains_from(links)
        print(f'Link dari file: {len(found)} domain')
    else:
        for query in queries:
            links, _text = search_links(cinder, query, debug_dir=args.out / 'raw')
            domains = domains_from(links)
            if not domains:
                links, _text = search_links(cinder, query, 'duckduckgo', args.out / 'raw')
                domains = domains_from(links)
            if not domains:
                domains = domains_from(rss_links(query))
            print(f'  {query}: {len(links)} link, {len(domains)} domain')
            for domain in domains:
                if domain not in found:
                    found.append(domain)
    if not found:
        raise SystemExit(
            'Tidak ada domain dari hasil pencarian. Cek raw/search-*.txt, '
            'atau pakai --links-file.'
        )

    try:
        chosen = parse_list(chat(rank_prompt(args.topic, found, args.max_candidates)))
    except SystemExit:
        chosen = []
    chosen = [domain for domain in chosen if domain in found][:args.max_candidates]
    if not chosen:
        chosen = found[:args.max_candidates]
    print('Kandidat:', ', '.join(chosen))

    results = []
    for index, domain in enumerate(chosen, 1):
        print(f'[{index}/{len(chosen)}] {domain}')
        item = verify(cinder, domain, args.out, args.timeout)
        if item:
            results.append(item)

    payload = {
        'generated_at': datetime.now().astimezone().isoformat(timespec='seconds'),
        'topic': args.topic,
        'queries': queries,
        'seen_domains': found,
        'candidates': results,
    }
    (args.out / 'candidates.json').write_text(
        json.dumps(payload, ensure_ascii=False, indent=2) + '\n', encoding='utf-8',
    )
    approved = [item for item in results if item['score'] >= 6
                and set(item['keywords']) & STRONG]
    (args.out / 'candidates.txt').write_text(
        '\n'.join(item['domain'] for item in approved) + ('\n' if approved else ''),
        encoding='utf-8',
    )
    print(f'{len(approved)} kandidat siap probe -> {args.out / "candidates.txt"}')
    for item in results:
        print(f"  {item['domain']:<32} score={item['score']:<3} {item['title'][:60]}")
    return 0


if __name__ == '__main__':
    sys.exit(main())