"""Probe a seed domain and write a manifest for `xenon.py build`."""

from __future__ import annotations

import gzip
import json
import os
import re
import shutil
import socket
import ssl
import struct
import subprocess
import tempfile
import time
import zlib
from dataclasses import dataclass, field
from datetime import datetime
from html.parser import HTMLParser
from http.cookiejar import CookieJar
from pathlib import Path
from typing import Any
from urllib.error import HTTPError, URLError
from urllib.parse import parse_qs, urljoin, urlsplit
from urllib.request import HTTPCookieProcessor, HTTPSHandler, Request, build_opener
from urllib.request import BaseHandler, HTTPRedirectHandler

from xenon import DOMAIN

USER_AGENT = (
    'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 '
    '(KHTML, like Gecko) Chrome/131.0 Safari/537.36 Xenon/1.0'
)
MOBILE_UA = (
    'Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 '
    '(KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36 Xenon/1.0'
)
MAX_BODY = 1_500_000
MAX_DECOMPRESSED = 4_000_000
SCREENSHOTS = (
    'msedge', 'chrome', 'chromium', 'google-chrome', 'chromium-browser',
    r'C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe',
    r'C:\Program Files\Google\Chrome\Application\chrome.exe',
)
ALT_WORDS = ('link alternatif', 'alternatif', 'mirror', 'link login', 'situs resmi')
SOCIAL = {
    'facebook.com', 'instagram.com', 'twitter.com', 'x.com', 't.me',
    'telegram.me', 'youtube.com', 'tiktok.com', 'play.google.com',
    'apps.apple.com', 'whatsapp.com', 'wa.me', '1688.com', 'alibaba.com',
    'aliexpress.com', 'shopee.co.id', 'tokopedia.com', 'lazada.co.id',
    'amazon.com', 'apachefriends.org',
}
PARKED_WORDS = (
    'parked', 'domain for sale', 'buy this domain', 'namecheap',
    'afternic', 'sedo', 'hugedomains', 'domain ini dijual',
)
LICENSE_TERMS = {
    'pagcor': 'PAGCOR', 'malta gaming authority': 'MGA', 'mga': 'MGA',
    'curacao': 'Curacao', 'ukgc': 'UKGC', 'gibraltar': 'Gibraltar',
    'kahnawake': 'Kahnawake', 'isle of man': 'Isle of Man',
    'bmm testlabs': 'BMM', 'wla': 'WLA',
}
OFFICIAL_REGULATORS = {
    'pagcor': ('pagcor.ph',),
    'mga': ('mga.org.mt',), 'malta gaming authority': ('mga.org.mt',),
    'curacao': ('curacao-egaming.com',),
    'ukgc': ('gamblingcommission.gov.uk',),
    'gibraltar': ('gibraltar.gov.gi',),
    'kahnawake': ('kahnawake.com',),
}
RE_LICENSE_NUMBER = re.compile(
    r'\b(?:OGL|MGA|B2C|B2B)[/ -]?[A-Z0-9/.-]{4,}\b|\b8048/JAZ\b|\b\d{4}/[A-Z]{2,}/\d{2,}\b',
    re.IGNORECASE,
)
RE_LEGAL_ENTITY = re.compile(
    r"\b(?:PT|CV|Ltd\.?|Limited|LLC|L\.L\.C\.?|Inc\.?|B\.V\.?|N\.V\.?|S\.A\.?|Pte\.?\s+Ltd\.?)"
    r"\s+[A-Z][A-Za-z0-9&.,'\- ]{2,60}",
)
JUDOL_WORDS = {
    'slot': 3, 'gacor': 2, 'rtp': 2, 'maxwin': 2, 'scatter': 2, 'jackpot': 2,
    'togel': 2, 'pasaran': 2, 'kasino': 2, 'casino': 2, 'taruhan': 1,
    'deposit': 1, 'withdraw': 1, 'bonus': 1, 'judi': 2, 'pragmatic': 2,
    'pg soft': 2, 'habanero': 2, 'minimal deposit': 2, 'proses cepat': 1,
    'daftar': 1, 'login': 1, 'slot gacor': 3,
}
BANKS = (
    'BCA', 'BRI', 'BNI', 'MANDIRI', 'CIMB', 'PERMATA', 'DANAMON', 'BSI',
    'BANK SYARIAH INDONESIA', 'BTN', 'BJB', 'MEGA', 'OCBC', 'PANIN',
)
EWALLETS = ('DANA', 'OVO', 'GOPAY', 'GO-PAY', 'SHOPEEPAY', 'SHOPEE PAY', 'LINKAJA', 'SAKUKU')
VA_PREFIX = {
    '3901': 'BCA', '888': 'Mandiri', '8810': 'BNI', '8894': 'BRI',
    '8950': 'CIMB', '8795': 'Permata', '8901': 'Danamon', '9001': 'BSI',
}
AD_HOSTS = (
    'googlesyndication', 'doubleclick', 'adsbygoogle', 'facebook.net',
    'connect.facebook', 'adsterra', 'propellerads', 'taboola', 'mgid',
    'popads', 'criteo', 'media.net', 'revcontent',
)
LEGAL_WORDS = (
    'syarat', 'ketentuan', 'kebijakan', 'privacy', 'privasi', 'lisensi',
    'license', 'pagcor', 'malta', 'curacao', 'bmm', 'wla', '18+',
)
SUFFIXES = {
    'co.id', 'ac.id', 'or.id', 'web.id', 'my.id', 'biz.id', 'net.id',
    'sch.id', 'go.id', 'mil.id', 'desa.id', 'ponpes.id', 'co.uk',
    'com.au', 'co.jp', 'com.sg', 'com.my',
}
RE_ENV_LINE = re.compile(rb'^[A-Z][A-Z0-9_]{2,}\s*=')
RE_BANK = re.compile(r'\b(' + '|'.join(BANKS) + r')\b', re.IGNORECASE)
RE_ACCOUNT = re.compile(r'(?<![\d.])(\d{2}[\d .-]{5,22}\d)(?![\d])')
RE_HOLDER = re.compile(r"(?:a\.?\s?n\.?|atas\s+nama)\s*[:.]?\s*([A-Z][A-Za-z0-9 .'()-]{2,40})")
RE_EWALLET = re.compile(r'\b(' + '|'.join(EWALLETS) + r')\b', re.IGNORECASE)
RE_PHONE = re.compile(r'(?:\+?62|0)8[1-9][0-9\s.-]{6,12}')
RE_NMID = re.compile(r'\bID\d{10,16}\b')
RE_VA = re.compile(r'\b(?:VA|VIRTUAL\s*ACCOUNT)\b[:\s]*([0-9][0-9 .-]{5,30}[0-9])', re.IGNORECASE)
BOUNDARY = re.compile(
    r'\b(?:deposit|minimal|withdraw|wd|bonus|rekening|qris|va|e-wallet|dana|ovo|gopay|'
    r'shopeepay|linkaja|sakuku)\b', re.IGNORECASE,
)
RE_TRACKER = (
    (re.compile(r'\b(?:G|UA|AW|DC|GTM)-[A-Z0-9-]{5,}\b'), 'google'),
    (re.compile(r'\bca-pub-\d{10,}\b'), 'adsense'),
    (re.compile(r"fbq\(\s*['\"]init['\"]\s*,\s*['\"](\d{10,})"), 'meta pixel'),
    (re.compile(r'\bTT-[A-Z0-9]{8,}\b'), 'tiktok'),
)
RE_TOKEN = re.compile(r'[a-z0-9]{4,}')


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


@dataclass
class Result:
    url: str
    status: int
    headers: dict[str, str]
    body: bytes
    chain: list[tuple[str, int, str]] = field(default_factory=list)
    error: str | None = None
    encoding: str = 'utf-8'

    @property
    def text(self) -> str:
        return self.body.decode(self.encoding, errors='replace')

    @property
    def ctype(self) -> str:
        return self.headers.get('content-type', '')


@dataclass
class Options:
    timeout: float = 8
    max_hops: int = 5
    max_mirrors: int = 10
    insecure: bool = False
    screenshot: bool = True
    enrich: bool = True
    browser: bool = True
    cdp_url: str | None = None
    mobile: bool = False
    wait_ms: int = 2000
    category: str | None = None
    team: str = 'Xenon'
    submission_id: str | None = None
    contact: str | None = None
    ai_used: list[str] = field(default_factory=list)
    base_url: str | None = None


def normalize(value: str) -> str:
    host = value.strip().lower()
    if '://' in host:
        host = urlsplit(host).hostname or ''
    host = host.split('/')[0].split(':')[0].removeprefix('www.')
    if not DOMAIN.fullmatch(host):
        raise ValueError('domain: gunakan domain huruf kecil tanpa www, skema, port, atau path')
    return host


def registrable(host: str) -> str:
    if re.fullmatch(r'[\d.]+', host):
        return host
    parts = host.split('.')
    if len(parts) < 2:
        return host
    size = 3 if '.'.join(parts[-2:]) in SUFFIXES else 2
    return '.'.join(parts[-size:])


def _charset(headers) -> str:
    match = re.search(r'charset=["\']?([\w-]+)', headers.get('content-type', ''))
    return match.group(1) if match else 'utf-8'


def _decompress(body: bytes, headers) -> bytes:
    encoding = headers.get('content-encoding', '').lower()
    try:
        if 'gzip' in encoding:
            body = gzip.decompress(body)
        elif 'deflate' in encoding:
            body = zlib.decompress(body, -zlib.MAX_WBITS)
    except (OSError, zlib.error):
        pass
    return body[:MAX_DECOMPRESSED]


class Fetcher:
    def __init__(self, options: Options):
        self.options = options
        self.jar = CookieJar()
        handlers: list[BaseHandler] = [HTTPCookieProcessor(self.jar)]
        if options.insecure:
            handlers.append(HTTPSHandler(context=ssl._create_unverified_context()))
        self.opener = build_opener(*handlers, NoRedirect)
        self.log: list[str] = []

    def get(self, url: str, accept: str = '*/*', max_bytes: int = MAX_BODY,
            extra: dict[str, str] | None = None, timeout: float | None = None) -> Result:
        chain: list[tuple[str, int, str]] = []
        current = url
        headers = {
            'User-Agent': USER_AGENT,
            'Accept': accept,
            'Accept-Language': 'id-ID,id;q=0.9,en;q=0.7',
            'Accept-Encoding': 'gzip, deflate',
            **(extra or {}),
        }
        for _ in range(self.options.max_hops + 1):
            try:
                response = self.opener.open(Request(current, headers=headers),
                                            timeout=timeout or self.options.timeout)
            except HTTPError as error:
                status, raw_headers = error.code, error.headers
                body = error.read(max_bytes)
            except (URLError, TimeoutError, ssl.SSLError, OSError, ValueError) as error:
                self.log.append(f'ERR {current} {error}')
                return Result(current, 0, {}, b'', chain, str(error))
            else:
                status, raw_headers = response.status, response.headers
                body = response.read(max_bytes)
                response.close()
            body = _decompress(body, raw_headers)
            location = raw_headers.get('Location') if raw_headers else None
            if status in {301, 302, 303, 307, 308} and location:
                target = urljoin(current, location)
                chain.append((current, status, target))
                current = target
                continue
            plain = {str(k).lower(): v for k, v in (raw_headers.items() if raw_headers else ())}
            self.log.append(f'{status} {current} {len(body)}B')
            return Result(current, status, plain, body, chain, None,
                          _charset(raw_headers or {}))
        return Result(current, 0, {}, b'', chain, 'terlalu banyak redirect')


class Page(HTMLParser):
    def __init__(self, base: str):
        super().__init__(convert_charrefs=True)
        self.base = base
        self.title = ''
        self.meta: dict[str, str] = {}
        self.headings: list[str] = []
        self.anchors: list[tuple[str, str]] = []
        self.scripts: list[str] = []
        self.links: list[tuple[str, str]] = []
        self.images: list[str] = []
        self.text: list[str] = []
        self._skip = 0
        self._in_title = False
        self._anchor: list | None = None

    def handle_starttag(self, tag, attrs):
        values = dict(attrs)
        if tag in {'script', 'style', 'svg', 'noscript'}:
            self._skip += 1
        if tag == 'script' and values.get('src'):
            self.scripts.append(urljoin(self.base, values['src']))
        elif tag == 'link' and values.get('href'):
            self.links.append((values.get('rel', ''), urljoin(self.base, values['href'])))
        elif tag == 'img' and values.get('src'):
            self.images.append(urljoin(self.base, values['src']))
        elif tag == 'a' and values.get('href'):
            self._anchor = [urljoin(self.base, values['href']), '']
        elif tag == 'title':
            self._in_title = True
        elif tag in {'h1', 'h2', 'h3'}:
            self.text.append('\n')
        elif tag == 'meta':
            key = (values.get('name') or values.get('property') or '').lower()
            if key and values.get('content'):
                self.meta[key] = values['content']

    def handle_endtag(self, tag):
        if tag in {'script', 'style', 'svg', 'noscript'} and self._skip:
            self._skip -= 1
        if tag == 'title':
            self._in_title = False
        if tag == 'a' and self._anchor is not None:
            self.anchors.append((self._anchor[0], self._anchor[1].strip()))
            self._anchor = None
        if tag in {'h1', 'h2', 'h3', 'p', 'div', 'br', 'li', 'tr'}:
            self.text.append('\n')

    def handle_data(self, data):
        if self._in_title:
            self.title += data
            return
        if self._anchor is not None:
            self._anchor[1] += data
        if not self._skip:
            self.text.append(data)

    def body_text(self) -> str:
        value = re.sub(r'[ \t\r\f\v]+', ' ', ''.join(self.text))
        value = re.sub(r' *\n *', '\n', value)
        return re.sub(r'\n{3,}', '\n\n', value).strip()


def parse(html: str, base: str) -> Page:
    page = Page(base)
    try:
        page.feed(html)
    except Exception:
        pass
    return page


def murmur3_32(data: bytes, seed: int = 0) -> int:
    c1, c2 = 0xCC9E2D51, 0x1B873593
    value, length = seed, len(data)
    for start in range(0, length - length % 4, 4):
        chunk = int.from_bytes(data[start:start + 4], 'little')
        chunk = (chunk * c1) & 0xFFFFFFFF
        chunk = ((chunk << 15) | (chunk >> 17)) & 0xFFFFFFFF
        chunk = (chunk * c2) & 0xFFFFFFFF
        value ^= chunk
        value = ((value << 13) | (value >> 19)) & 0xFFFFFFFF
        value = (value * 5 + 0xE6546B64) & 0xFFFFFFFF
    tail = data[length - length % 4:]
    chunk = 0
    for index, byte in enumerate(tail):
        chunk |= byte << (8 * index)
    if tail:
        chunk = (chunk * c1) & 0xFFFFFFFF
        chunk = ((chunk << 15) | (chunk >> 17)) & 0xFFFFFFFF
        chunk = (chunk * c2) & 0xFFFFFFFF
        value ^= chunk
    value ^= length
    value ^= value >> 16
    value = (value * 0x85EBCA6B) & 0xFFFFFFFF
    value ^= value >> 13
    value = (value * 0xC2B2AE35) & 0xFFFFFFFF
    value ^= value >> 16
    return value


def _tokens(value: str) -> set[str]:
    return set(RE_TOKEN.findall(value.lower()))


def _overlap(left: str, right: str) -> float:
    a, b = _tokens(left), _tokens(right)
    return len(a & b) / len(a | b) if a and b else 0.0


def collect_payments(text: str, url: str) -> list[dict[str, str]]:
    text = re.sub(r'\s+', ' ', text)
    found: dict[tuple[str, str], dict[str, str]] = {}
    for match in RE_BANK.finditer(text):
        window = text[match.end():match.end() + 120]
        account = RE_ACCOUNT.search(window)
        if not account:
            continue
        holder = RE_HOLDER.search(_holder_zone(window[account.end():]))
        digits = re.sub(r'\D', '', account.group(1))
        if len(digits) < 7:
            continue
        key = ('bank', digits)
        found.setdefault(key, {
            'instrument': f'Bank {match.group(1).upper()}',
            'detail': account.group(1).strip(),
            'holder': _holder(holder),
            'source': url,
        })
    for match in RE_EWALLET.finditer(text):
        window = text[match.end():match.end() + 100]
        phone = RE_PHONE.search(window)
        if not phone:
            continue
        holder = RE_HOLDER.search(_holder_zone(window[phone.end():]))
        digits = re.sub(r'\D', '', phone.group(0))
        key = ('ewallet', digits)
        found.setdefault(key, {
            'instrument': f'E-wallet {match.group(1).upper()}',
            'detail': phone.group(0).strip(),
            'holder': _holder(holder),
            'source': url,
        })
    for match in RE_NMID.finditer(text):
        found.setdefault(('qris', match.group(0)), {
            'instrument': 'QRIS', 'detail': match.group(0), 'holder': '', 'source': url,
        })
    for match in RE_VA.finditer(text):
        detail = match.group(1).strip()
        digits = re.sub(r'\D', '', detail)
        if len(digits) < 6:
            continue
        gateway = VA_PREFIX.get(digits[:4]) or VA_PREFIX.get(digits[:3]) or 'tidak dikenal'
        found.setdefault(('va', digits), {
            'instrument': f'Virtual account (prefix {gateway})',
            'detail': detail, 'holder': '', 'source': url,
        })
    if 'qris' in text.lower() and not any(k[0] == 'qris' for k in found):
        found.setdefault(('qris', 'teks'), {
            'instrument': 'QRIS (tanpa NMID)', 'detail': 'teks QRIS terpampang',
            'holder': '', 'source': url,
        })
    return list(found.values())


def _holder(match: re.Match | None) -> str:
    if not match:
        return ''
    value = re.split(r'\b(?:deposit|minimal|withdraw|wd|bonus|rekening|qris|va)\b',
                     match.group(1), maxsplit=1, flags=re.IGNORECASE)[0]
    return value.strip(' .,-')


@dataclass
class LegalFindings:
    present: bool
    licenses: list[str]
    numbers: list[str]
    regulator_links: list[str]
    entities: list[str]
    inconsistencies: list[str]


def collect_legal(text: str, anchors: list[tuple[str, str]],
                  holders: list[str]) -> LegalFindings:
    lowered = text.lower()
    licenses = sorted({label for term, label in LICENSE_TERMS.items() if term in lowered})
    numbers = sorted(set(RE_LICENSE_NUMBER.findall(text)))
    regulator_links: list[str] = []
    mismatched_links: list[str] = []
    for href, label in anchors:
        host = (urlsplit(href).hostname or '').lower()
        for term, official in OFFICIAL_REGULATORS.items():
            if term not in label.lower():
                continue
            if any(host == value or host.endswith('.' + value) for value in official):
                regulator_links.append(host)
            else:
                mismatched_links.append(f'{label.strip()} -> {host or href}')
    entities = sorted({match.strip(' .,-') for match in RE_LEGAL_ENTITY.findall(text)})
    inconsistencies: list[str] = []
    if licenses and not numbers:
        inconsistencies.append('klaim lisensi tanpa nomor lisensi')
    if licenses and not regulator_links:
        inconsistencies.append('tidak ada tautan ke domain regulator resmi')
    if len(licenses) >= 2 and not numbers:
        inconsistencies.append('beberapa regulator diklaim sekaligus tanpa nomor')
    if re.search(r'\b(?:berlisensi|terlisensi|licensed)\b', lowered) \
            and not numbers and not regulator_links:
        inconsistencies.append('mengaku berlisensi tanpa nomor atau tautan resmi')
    for value in dict.fromkeys(mismatched_links):
        inconsistencies.append(f'tautan regulator bukan domain resmi: {value}')
    for holder in dict.fromkeys(holders):
        if not holder or not RE_LEGAL_ENTITY.search(holder):
            continue
        if entities and not any(_overlap(holder, entity) >= 0.5 for entity in entities):
            inconsistencies.append(
                f'badan hukum pembayaran "{holder}" berbeda dari entitas di halaman legal')
    return LegalFindings(
        present=bool(licenses or numbers or regulator_links),
        licenses=licenses, numbers=numbers,
        regulator_links=sorted(set(regulator_links)),
        entities=entities, inconsistencies=list(dict.fromkeys(inconsistencies)),
    )


def crt_names(text: str, domain: str) -> list[str]:
    try:
        payload = json.loads(text)
    except json.JSONDecodeError:
        return []
    names = set()
    for item in payload if isinstance(payload, list) else []:
        for value in str(item.get('name_value', '')).split('\n'):
            name = value.strip().lower().removeprefix('*.')
            if name and name != domain and name.endswith(domain):
                names.add(name)
    return sorted(names)


def subdomains(domain: str, fetcher: Fetcher, options: Options) -> list[str]:
    executable = shutil.which('subfinder')
    if executable:
        try:
            result = subprocess.run([executable, '-d', domain, '-silent', '-all'],
                                    capture_output=True, text=True, timeout=90, check=False)
            names = {line.strip().lower() for line in result.stdout.splitlines() if line.strip()}
            if names:
                return sorted(names)
        except (OSError, subprocess.TimeoutExpired):
            pass
    payload = fetcher.get(f'https://crt.sh/?q=%25.{domain}&output=json',
                          accept='application/json', max_bytes=2_000_000,
                          timeout=min(options.timeout * 2, 20))
    if payload.status != 200:
        return []
    return crt_names(payload.text, domain)


def dnsx_summary(domain: str, options: Options) -> str:
    executable = shutil.which('dnsx')
    if not executable:
        return ''
    try:
        result = subprocess.run(
            [executable, '-d', domain, '-a', '-aaaa', '-ns', '-mx', '-txt', '-cname',
             '-resp', '-silent'],
            capture_output=True, text=True, timeout=60, check=False,
        )
    except (OSError, subprocess.TimeoutExpired):
        return ''
    return result.stdout.strip()[:2000]


def urlscan(fetcher: Fetcher, domain: str) -> dict[str, str]:
    result = fetcher.get(f'https://urlscan.io/api/v1/search/?q=domain%3A{domain}&size=20',
                         accept='application/json', max_bytes=1_500_000, timeout=15)
    if result.status != 200:
        return {}
    try:
        payload = json.loads(result.text)
    except json.JSONDecodeError:
        return {}
    results = payload.get('results') or []
    if not results:
        return {}
    newest = results[0]
    titles = {item.get('page', {}).get('title', '').strip() for item in results} - {''}
    servers = {item.get('page', {}).get('server', '').strip() for item in results} - {''}
    return {
        'urlscan jumlah scan': str(len(results)),
        'urlscan scan terakhir': str(newest.get('task', {}).get('time', '')),
        'urlscan judul': '; '.join(sorted(titles)[:3]),
        'urlscan server': ', '.join(sorted(servers)[:4]),
    }


def shodan(fetcher: Fetcher, address: str) -> dict[str, str]:
    key = os.environ.get('SHODAN_API_KEY', '')
    if not key or not address:
        return {}
    result = fetcher.get(f'https://api.shodan.io/shodan/host/{address}?key={key}',
                         accept='application/json', max_bytes=1_000_000, timeout=15)
    if result.status != 200:
        return {}
    try:
        payload = json.loads(result.text)
    except json.JSONDecodeError:
        return {}
    ports = payload.get('ports') or []
    return {
        'Shodan organisasi': str(payload.get('org', '')),
        'Shodan ISP': str(payload.get('isp', '')),
        'Shodan port': ', '.join(str(port) for port in ports[:20]),
        'Shodan hostname': ', '.join((payload.get('hostnames') or [])[:5]),
    }


def censys(fetcher: Fetcher, address: str) -> dict[str, str]:
    token = os.environ.get('CENSYS_API_TOKEN', '')
    if not token or not address:
        return {}
    result = fetcher.get(f'https://search.censys.io/api/v2/hosts/{address}',
                         accept='application/json', max_bytes=1_000_000, timeout=15,
                         extra={'Authorization': f'Bearer {token}'})
    if result.status != 200:
        return {}
    try:
        payload = json.loads(result.text).get('result', {})
    except json.JSONDecodeError:
        return {}
    services = payload.get('services') or []
    return {
        'Censys ASN': str(payload.get('autonomous_system', {}).get('asn', '')),
        'Censys organisasi': str(payload.get('autonomous_system', {}).get('name', '')),
        'Censys layanan': ', '.join(
            f'{service.get("port", "")}/{service.get("service_name", "")}' for service in services[:15]
        ),
    }


def collect_trackers(html: str) -> dict[str, list[str]]:
    found: dict[str, set[str]] = {}
    for pattern, label in RE_TRACKER:
        for match in pattern.finditer(html):
            value = match.group(match.lastindex or 0)
            found.setdefault(label, set()).add(value)
    return {key: sorted(values) for key, values in found.items()}


def _tracker_values(trackers: dict[str, list[str]]) -> set[str]:
    return {value for values in trackers.values() for value in values}


def collect_keywords(text: str) -> dict[str, int]:
    lowered = text.lower()
    return {
        word: lowered.count(word)
        for word, _ in JUDOL_WORDS.items() if word in lowered
    }


def certificate(host: str, options: Options, port: int = 443) -> dict:
    context = ssl._create_unverified_context()
    with socket.create_connection((host, port), timeout=min(options.timeout, 5)) as raw:
        with context.wrap_socket(raw, server_hostname=host) as tls:
            der = tls.getpeercert(binary_form=True)
    if not der:
        raise ValueError('sertifikat kosong')
    pem = ssl.DER_cert_to_PEM_cert(der)
    handle, name = tempfile.mkstemp(suffix='.pem')
    try:
        with os.fdopen(handle, 'w', encoding='ascii') as stream:
            stream.write(pem)
        data = ssl._ssl._test_decode_cert(name)  # type: ignore[attr-defined]
    finally:
        os.unlink(name)
    return {
        'subject': data.get('subject', []),
        'issuer': data.get('issuer', []),
        'sans': [value for kind, value in data.get('subjectAltName', []) if kind == 'DNS'],
        'not_after': data.get('notAfter', ''),
    }


def doh(fetcher: Fetcher, name: str, rtype: str) -> list[str]:
    answers = []
    for base in ('https://cloudflare-dns.com/dns-query?name=', 'https://dns.google/resolve?name='):
        result = fetcher.get(f'{base}{name}&type={rtype}', accept='application/dns-json', max_bytes=200_000)
        if result.status != 200:
            continue
        try:
            payload = json.loads(result.text)
        except json.JSONDecodeError:
            continue
        answers = [item.get('data', '').rstrip('.') for item in payload.get('Answer', [])]
        if answers:
            break
    return answers


def _dns_name(data: bytes, offset: int) -> tuple[str, int]:
    labels: list[str] = []
    position = offset
    end = offset
    jumped = False
    for _ in range(20):
        if position >= len(data):
            break
        length = data[position]
        if length == 0:
            position += 1
            if not jumped:
                end = position
            break
        if length & 0xC0 == 0xC0:
            if position + 1 >= len(data):
                break
            if not jumped:
                end = position + 2
            jumped = True
            position = ((length & 0x3F) << 8) | data[position + 1]
            continue
        position += 1
        labels.append(data[position:position + length].decode('ascii', 'replace'))
        position += length
    return '.'.join(labels), end


def udp_a(server: str, name: str, timeout: float = 5) -> tuple[int, list[str]]:
    query = struct.pack('>HHHHHH', 0x7A21, 0x0100, 1, 0, 0, 0)
    for label in name.split('.'):
        query += bytes([len(label)]) + label.encode('ascii')
    query += b'\x00' + struct.pack('>HH', 1, 1)
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.settimeout(timeout)
        sock.sendto(query, (server, 53))
        data, _ = sock.recvfrom(4096)
    except OSError:
        return -1, []
    finally:
        sock.close()
    if len(data) < 12:
        return -1, []
    rcode = data[3] & 0x0F
    answers = struct.unpack('>H', data[6:8])[0]
    offset = 12
    _, offset = _dns_name(data, offset)
    offset += 4
    addresses: list[str] = []
    for _ in range(answers):
        _, offset = _dns_name(data, offset)
        if offset + 10 > len(data):
            break
        rtype, _class, _ttl, length = struct.unpack('>HHIH', data[offset:offset + 10])
        offset += 10
        if rtype == 1 and length == 4:
            addresses.append('.'.join(str(byte) for byte in data[offset:offset + 4]))
        offset += length
    return rcode, addresses


def asn_for(fetcher: Fetcher, address: str) -> str:
    result = fetcher.get(f'https://stat.ripe.net/data/prefix-overview/data.json?resource={address}',
                         accept='application/json', max_bytes=200_000)
    if result.status != 200:
        return ''
    try:
        payload = json.loads(result.text).get('data') or {}
        asns = payload.get('asns') or []
        if asns and isinstance(asns[0], dict):
            return ', '.join(
                f'AS{item.get("asn", "")} {item.get("holder", "")}'.strip()
                for item in asns
            )
        prefixes = payload.get('prefixes') or []
        return ', '.join(f'AS{value}' for value in prefixes[0].get('asns', []))
    except (json.JSONDecodeError, IndexError, AttributeError):
        return ''


def rdap(fetcher: Fetcher, domain: str) -> dict:
    result = fetcher.get(f'https://rdap.org/domain/{domain}', accept='application/rdap+json', max_bytes=300_000)
    if result.status != 200:
        return {}
    try:
        payload = json.loads(result.text)
    except json.JSONDecodeError:
        return {}
    registrar = ''
    abuse_email = ''
    for entity in payload.get('entities', []):
        roles = entity.get('roles', [])
        for item in entity.get('vcardArray', [[], []])[1]:
            if not item:
                continue
            if item[0] == 'fn' and 'registrar' in roles:
                registrar = item[3]
            if item[0] == 'email':
                value = str(item[3])
                if 'abuse' in roles:
                    abuse_email = value
                elif not abuse_email:
                    abuse_email = value
    events = {item.get('eventAction'): item.get('eventDate') for item in payload.get('events', [])}
    return {
        'registrar': registrar,
        'abuse_email': abuse_email,
        'created': events.get('registration', ''),
        'updated': events.get('last changed', ''),
        'status': ', '.join(payload.get('status', [])),
        'nameservers': [item.get('ldhName', '').lower() for item in payload.get('nameservers', [])],
    }


def browser() -> str | None:
    for candidate in SCREENSHOTS:
        if os.path.isabs(candidate):
            if Path(candidate).is_file():
                return candidate
        else:
            found = shutil.which(candidate)
            if found:
                return found
    return None


def screenshot(url: str, path: Path, options: Options) -> bool:
    if not options.screenshot:
        return False
    executable = browser()
    if not executable:
        return False
    target = path.resolve()
    temporary = target.with_suffix('.raw.png')
    args = [
        executable, '--headless=new', '--disable-gpu', '--hide-scrollbars',
        '--no-first-run', '--no-default-browser-check', '--window-size=1280,2400',
        '--virtual-time-budget=8000', f'--screenshot={temporary}', url,
    ]
    if options.insecure:
        args.insert(1, '--ignore-certificate-errors')
    try:
        subprocess.run(args, capture_output=True, timeout=45, check=False)
    except (OSError, subprocess.TimeoutExpired):
        return False
    if not temporary.is_file() or not temporary.stat().st_size:
        return False
    try:
        from PIL import Image as PILImage
        with PILImage.open(temporary) as image:
            image.thumbnail((1100, 2200))
            image.convert('RGB').save(target, 'JPEG', quality=82, optimize=True)
        temporary.unlink()
    except (ImportError, OSError):
        temporary.replace(target)
    return target.is_file() and target.stat().st_size > 0


@dataclass
class Rendered:
    url: str
    status: int
    html: str
    text: str
    title: str
    screenshot: Path | None = None


def playwright_available() -> bool:
    try:
        import playwright.sync_api  # noqa: F401
    except ImportError:
        return False
    return True


class Browser:
    def __init__(self, options: Options):
        self.options = options
        self._playwright: Any = None
        self._browser: Any = None
        self._context: Any = None
        self.available = False

    def _context_args(self) -> dict[str, object]:
        if self.options.mobile:
            return {
                'viewport': {'width': 412, 'height': 915}, 'device_scale_factor': 2,
                'is_mobile': True, 'has_touch': True, 'user_agent': MOBILE_UA,
            }
        return {'viewport': {'width': 1280, 'height': 900}, 'user_agent': USER_AGENT}

    def _launch(self) -> Any:
        for channel in ('msedge', 'chrome'):
            try:
                return self._playwright.chromium.launch(channel=channel, headless=True)
            except Exception:
                continue
        try:
            return self._playwright.chromium.launch(headless=True)
        except Exception:
            return None

    def start(self) -> None:
        if not self.options.browser or not playwright_available():
            return
        try:
            from playwright.sync_api import sync_playwright
            self._playwright = sync_playwright().start()
            if self.options.cdp_url:
                self._browser = self._playwright.chromium.connect_over_cdp(self.options.cdp_url)
            else:
                self._browser = self._launch()
            if self._browser is None:
                self.stop()
                return
            self._context = self._browser.new_context(**self._context_args())
            self.available = True
        except Exception:
            self.stop()

    def render(self, url: str, shot: Path | None = None,
               wait_ms: int | None = None) -> Rendered | None:
        if not self.available or self._context is None:
            return None
        page = self._context.new_page()
        try:
            response = page.goto(url, wait_until='domcontentloaded',
                                 timeout=int(self.options.timeout * 1000))
            page.wait_for_timeout(self.options.wait_ms if wait_ms is None else wait_ms)
            html = page.content()
            try:
                text = page.inner_text('body')
            except Exception:
                text = ''
            screenshot_path = None
            if shot is not None and self.options.screenshot:
                target = shot.resolve()
                target.parent.mkdir(parents=True, exist_ok=True)
                page.screenshot(path=str(target), full_page=True, type='jpeg', quality=82)
                try:
                    from PIL import Image as PILImage
                    with PILImage.open(target) as image:
                        image.thumbnail((1100, 2400))
                        image.convert('RGB').save(target, 'JPEG', quality=82, optimize=True)
                except (ImportError, OSError):
                    pass
                if target.is_file() and target.stat().st_size:
                    screenshot_path = target
            return Rendered(
                page.url, response.status if response else 0,
                html, text, page.title(), screenshot_path,
            )
        except Exception:
            return None
        finally:
            page.close()

    def stop(self) -> None:
        try:
            if self._context is not None:
                self._context.close()
        except Exception:
            pass
        try:
            if self._browser is not None:
                self._browser.close()
        except Exception:
            pass
        try:
            if self._playwright is not None:
                self._playwright.stop()
        except Exception:
            pass
        self._context = None
        self._browser = None
        self._playwright = None
        self.available = False


def _signature(kind: str, body: bytes, ctype: str) -> bool:
    text = body[:200_000].decode('utf-8', errors='replace')
    if kind == 'git-head':
        return text.startswith('ref: refs/') or bool(re.fullmatch(r'[0-9a-f]{40}\s*', text))
    if kind == 'git-config':
        return '[core]' in text and 'repositoryformatversion' in text
    if kind == 'env':
        return sum(bool(RE_ENV_LINE.match(line)) for line in body[:100_000].splitlines()) >= 2
    if kind == 'dirlist':
        return any(mark in text for mark in ('Index of /', 'Directory listing for', '<title>Index of'))
    if kind == 'sourcemap':
        return '"version"' in text and '"sources"' in text and '"mappings"' in text
    if kind == 'log':
        return bool(re.search(r'^\[\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}', text, re.MULTILINE)) \
            or bool(re.search(r'^#\d+ /', text, re.MULTILINE))
    if kind == 'pma':
        return 'phpMyAdmin' in text or 'Adminer' in text
    if kind == 'sql':
        return any(mark in text[:4000] for mark in ('MySQL dump', 'SQLDump', 'PostgreSQL database dump')) \
            or (body[:4] == b'PK\x03\x04' and ('zip' in ctype or 'sql' in ctype))
    return False


DEEP_CANDIDATES = (
    ('/.git/HEAD', 'DEEP_GIT', 'git-head'),
    ('/.git/config', 'DEEP_GIT', 'git-config'),
    ('/.env', 'DEEP_ENV', 'env'),
    ('/.env.local', 'DEEP_ENV', 'env'),
    ('/.env.production', 'DEEP_ENV', 'env'),
    ('/.env.backup', 'DEEP_ENV', 'env'),
    ('/uploads/', 'DEEP_DIRLIST', 'dirlist'),
    ('/assets/', 'DEEP_DIRLIST', 'dirlist'),
    ('/files/', 'DEEP_DIRLIST', 'dirlist'),
    ('/backup/', 'DEEP_DIRLIST', 'dirlist'),
    ('/storage/', 'DEEP_DIRLIST', 'dirlist'),
    ('/logs/', 'DEEP_DIRLIST', 'dirlist'),
    ('/telescope', 'DEEP_LOG', 'log'),
    ('/horizon', 'DEEP_LOG', 'log'),
    ('/storage/logs/laravel.log', 'DEEP_LOG', 'log'),
    ('/debug.log', 'DEEP_LOG', 'log'),
    ('/error.log', 'DEEP_LOG', 'log'),
    ('/phpmyadmin/', 'DEEP_PMA', 'pma'),
    ('/pma/', 'DEEP_PMA', 'pma'),
    ('/adminer.php', 'DEEP_PMA', 'pma'),
    ('/adminer/', 'DEEP_PMA', 'pma'),
    ('/db/', 'DEEP_PMA', 'pma'),
    ('/backup.sql', 'DEEP_SQL', 'sql'),
    ('/db.sql', 'DEEP_SQL', 'sql'),
    ('/database.sql', 'DEEP_SQL', 'sql'),
    ('/backup.zip', 'DEEP_SQL', 'sql'),
    ('/www.zip', 'DEEP_SQL', 'sql'),
    ('/public_html.zip', 'DEEP_SQL', 'sql'),
    ('/app.js.map', 'DEEP_SOURCEMAP', 'sourcemap'),
    ('/js/app.js.map', 'DEEP_SOURCEMAP', 'sourcemap'),
    ('/assets/js/app.js.map', 'DEEP_SOURCEMAP', 'sourcemap'),
)


def _slug(value: str) -> str:
    return re.sub(r'[^a-z0-9]+', '-', value.lower()).strip('-')[:60] or 'x'


def _now() -> str:
    return datetime.now().astimezone().isoformat(timespec='seconds')


def gather(seed: str, output: Path, options: Options) -> Path:
    browser = Browser(options)
    browser.start()
    try:
        return _gather(seed, output, options, browser)
    finally:
        browser.stop()


def _gather(seed: str, output: Path, options: Options, browser: Browser) -> Path:
    if output.exists():
        raise ValueError(f'{output}: folder output sudah ada')
    domain = normalize(seed)
    output.mkdir(parents=True)
    raw = output / 'raw'
    screens = output / 'screens'
    raw.mkdir()
    screens.mkdir()
    fetcher = Fetcher(options)
    found_at = _now()
    started = time.monotonic()
    tools = ['Xenon probe (urllib)', 'parser HTML lokal']
    base = (options.base_url or f'https://{domain}/').rstrip('/') + '/'

    home = fetcher.get(base, accept='text/html,application/xhtml+xml')
    if home.status == 0 and 'CERTIFICATE_VERIFY_FAILED' in (home.error or '') and not options.insecure:
        options.insecure = True
        previous_log = fetcher.log
        fetcher = Fetcher(options)
        fetcher.log = previous_log
        home = fetcher.get(base, accept='text/html,application/xhtml+xml')
    if home.status == 0 and not options.base_url:
        home = fetcher.get(f'http://{domain}/', accept='text/html,application/xhtml+xml')
    if home.status == 0:
        shutil.rmtree(output, ignore_errors=True)
        raise ValueError(f'domain tidak dapat dijangkau: {home.error}')
    raw.joinpath('00-home.raw.html').write_bytes(home.body)
    home_render = browser.render(home.url, shot=screens / 'page-1.jpg')
    home_shot = 'screens/page-1.jpg' if home_render and home_render.screenshot else ''
    html = home_render.html if home_render else home.text
    home_url = home_render.url if home_render else home.url
    home_page = parse(html, home_url)
    home_text = home_render.text if home_render and home_render.text.strip() else home_page.body_text()
    raw.joinpath('00-home.html').write_text(html, encoding='utf-8')
    raw.joinpath('00-home.txt').write_text(home_text, encoding='utf-8')

    content = html + '\n' + home_text
    display_url = home_url
    address = urlsplit(home_url).hostname or domain
    parked = [word for word in PARKED_WORDS if word in content.lower()]

    ip = ''
    try:
        ip = socket.gethostbyname(address)
    except OSError:
        pass
    if not ip:
        answers = doh(fetcher, domain, 'A')
        ip = answers[0] if answers else ''
    asn = asn_for(fetcher, ip) if ip and options.enrich else ''
    if asn:
        tools.append('RIPE Stat')

    nameservers, txt, mx, cname = [], [], [], []
    cert, registry, intel = {}, {}, []
    if options.enrich:
        nameservers = doh(fetcher, domain, 'NS')
        txt = doh(fetcher, domain, 'TXT')
        mx = doh(fetcher, domain, 'MX')
        cname = doh(fetcher, domain, 'CNAME')
        registry = rdap(fetcher, domain)
        tools.extend(['DoH Cloudflare', 'RDAP'])
        if address and not re.fullmatch(r'[\d.]+', address):
            cert_port = (urlsplit(home_url).port or 443) if urlsplit(home_url).scheme == 'https' else 443
            try:
                cert = certificate(address, options, cert_port)
                tools.append('TLS handshake')
            except (OSError, ssl.SSLError, ValueError):
                cert = {}
        found_subdomains = subdomains(domain, fetcher, options)
        if found_subdomains:
            intel.append(('Subdomain', f'{len(found_subdomains)}: ' + ', '.join(found_subdomains[:12])))
            raw.joinpath('subdomains.txt').write_text('\n'.join(found_subdomains) + '\n', encoding='utf-8')
            tools.append('subfinder/crt.sh')
        dnsx_text = dnsx_summary(domain, options)
        if dnsx_text:
            intel.append(('dnsx', dnsx_text))
            tools.append('dnsx')
        for name, values in (
            ('urlscan.io', urlscan(fetcher, domain)),
            ('Shodan', shodan(fetcher, ip)),
            ('Censys', censys(fetcher, ip)),
        ):
            if values:
                intel.extend(values.items())
                tools.append(name)

    server = home.headers.get('server', '')
    powered = home.headers.get('x-powered-by', '')
    cdn = next((key for key in ('cf-ray', 'x-vercel-id', 'x-amz-cf-id', 'x-served-by', 'via')
                if key in home.headers), '')
    generator = home_page.meta.get('generator', '')
    favicon_url = next(
        (href for rel, href in home_page.links
         if 'icon' in rel and not href.startswith(('data:', 'javascript:'))), '',
    )
    favicon_url = favicon_url or urljoin(home_url, '/favicon.ico')
    favicon_hash = ''
    if favicon_url.startswith(('http://', 'https://')):
        favicon = fetcher.get(favicon_url, max_bytes=300_000)
        if favicon.status == 200 and favicon.body:
            favicon_hash = str(murmur3_32(favicon.body))
            raw.joinpath(f'favicon-{favicon_hash}.ico').write_bytes(favicon.body[:300_000])

    trackers = collect_trackers(content)
    keyword_hits = collect_keywords(home_text + '\n' + home_page.title)
    score = sum(min(count, 3) * JUDOL_WORDS[word] for word, count in keyword_hits.items())
    ad_hosts: set[str] = set()
    for src in home_page.scripts:
        hostname = urlsplit(src).hostname
        if hostname and any(mark in hostname for mark in AD_HOSTS):
            ad_hosts.add(hostname.removeprefix('www.'))
    ad_host_names = sorted(ad_hosts)

    deposit_url = ''
    for href, label in home_page.anchors:
        if 'deposit' in label.lower() or 'deposit' in href.lower():
            deposit_url = href
            break
    deposit_page = None
    deposit_text = ''
    deposit_shot = ''
    deposit_host = registrable(urlsplit(deposit_url).hostname or '') if deposit_url else ''
    if deposit_url and (
        urlsplit(deposit_url).netloc == urlsplit(home_url).netloc
        or deposit_host in {registrable(domain), registrable(address)}
    ):
        deposit = fetcher.get(deposit_url, accept='text/html')
        if deposit.status == 200:
            rendered = browser.render(deposit.url, shot=screens / 'page-2.jpg')
            if rendered:
                deposit_page = parse(rendered.html, rendered.url)
                deposit_text = rendered.text if rendered.text.strip() else deposit_page.body_text()
                raw.joinpath('01-deposit.html').write_text(rendered.html, encoding='utf-8')
                if rendered.screenshot:
                    deposit_shot = 'screens/page-2.jpg'
            else:
                deposit_page = parse(deposit.text, deposit.url)
                deposit_text = deposit_page.body_text()
                raw.joinpath('01-deposit.html').write_bytes(deposit.body)
    payment_text = home_text + '\n' + deposit_text
    payments = collect_payments(payment_text, deposit_page.base if deposit_page else home_url)

    if not home_shot:
        home_shot = 'screens/page-1.jpg' if screenshot(home_url, screens / 'page-1.jpg', options) else ''
    if deposit_page and not deposit_shot and deposit_page.base != home_url and screenshot(
            deposit_page.base, screens / 'page-2.jpg', options):
        deposit_shot = 'screens/page-2.jpg'
    primary_shot = home_shot or deposit_shot
    if primary_shot:
        tools.append('headless browser')
    elif options.screenshot:
        print('Peringatan: screenshot tidak dibuat; EVID_BASIC tidak diklaim.')

    mirror_candidates: dict[str, str] = {}
    for href, label in home_page.anchors:
        host = urlsplit(href).hostname
        if not host or registrable(host) in {registrable(domain), registrable(address)}:
            continue
        if registrable(host) in SOCIAL or host.startswith('t.me'):
            continue
        if any(word in label.lower() for word in ALT_WORDS) or re.search(
            r'slot|togel|gacor|maxwin|hoki|judi|rtp', host):
            mirror_candidates.setdefault(registrable(host), href)
        if len(mirror_candidates) >= options.max_mirrors:
            break

    mirrors: list[dict] = []
    mirror_deadline = time.monotonic() + 45
    for host, href in mirror_candidates.items():
        if time.monotonic() > mirror_deadline:
            break
        url = href if '://' in href else f'https://{host}/'
        rendered = browser.render(url, shot=screens / f'mirror-{_slug(host)}.jpg')
        if rendered and rendered.html:
            result_url, status = rendered.url, rendered.status or 0
            page = parse(rendered.html, result_url)
            page_trackers = collect_trackers(rendered.html)
        else:
            result = fetcher.get(url, accept='text/html', timeout=min(options.timeout, 6))
            if result.status == 0:
                result = fetcher.get(f'http://{host}/', accept='text/html',
                                     timeout=min(options.timeout, 6))
            if result.status != 200 or ('html' not in result.ctype and result.ctype):
                continue
            result_url, status = result.url, result.status
            page = parse(result.text, result_url)
            page_trackers = collect_trackers(result.text)
        page_hash = ''
        icon = next(
            (value for rel, value in page.links
             if 'icon' in rel and not value.startswith(('data:', 'javascript:'))), '',
        )
        icon_result = fetcher.get(icon or urljoin(result_url, '/favicon.ico'),
                                  max_bytes=200_000, timeout=min(options.timeout, 6))
        if icon_result.status == 200 and icon_result.body:
            page_hash = str(murmur3_32(icon_result.body))
        mirror_sans: set[str] = set()
        mirror_ns: list[str] = []
        if options.enrich and not re.fullmatch(r'[\d.]+', host):
            try:
                mirror_cert = certificate(host, options, 443)
                mirror_sans = {
                    value.removeprefix('*.').lower()
                    for value in mirror_cert.get('sans', [])
                }
            except (OSError, ssl.SSLError, ValueError):
                mirror_sans = set()
            mirror_ns = [value.lower() for value in doh(fetcher, registrable(host), 'NS')]
        classes = set()
        if favicon_hash and page_hash == favicon_hash:
            classes.add('favicon')
        if _tracker_values(trackers) & _tracker_values(page_trackers):
            classes.add('tracker')
        if mirror_sans & {value.removeprefix('*.').lower() for value in cert.get('sans', [])}:
            classes.add('sertifikat')
        if nameservers and set(mirror_ns) == {value.lower() for value in nameservers}:
            classes.add('infra NS')
        if _overlap(home_page.title, page.title) >= 0.5:
            classes.add('konten')
        if _tokens(host) & _tokens(domain):
            classes.add('pola nama')
        if classes:
            created = rdap(fetcher, registrable(host)).get('created', '') if options.enrich else ''
            mirrors.append({
                'domain': host, 'url': result_url, 'status': status,
                'title': page.title[:120], 'favicon': page_hash, 'created': created,
                'trackers': page_trackers, 'signals': sorted(classes),
            })
            raw.joinpath(f'mirror-{_slug(host)}.html').write_bytes(result.body[:MAX_BODY])
    mirrors.sort(key=lambda item: (-len(item['signals']), item['domain']))

    deep: list[dict] = []
    seen_paths = set()
    paths = list(DEEP_CANDIDATES)
    for src in [value for value in home_page.scripts if urlsplit(value).hostname == address][:5]:
        src_path = urlsplit(src).path
        if src_path.endswith('.js'):
            paths.append((src_path + '.map', 'DEEP_SOURCEMAP', 'sourcemap'))
    fetch_origin = f'{urlsplit(home_url).scheme}://{urlsplit(home_url).netloc}'
    deep_deadline = time.monotonic() + 70
    for path, code, kind in paths:
        if time.monotonic() > deep_deadline:
            break
        if path in seen_paths:
            continue
        seen_paths.add(path)
        result = fetcher.get(fetch_origin + path, timeout=min(options.timeout, 5))
        if result.status == 200 and _signature(kind, result.body, result.ctype):
            name = f'deep-{_slug(path)}'
            raw.joinpath(name).write_bytes(result.body[:2_000_000])
            deep.append({
                'path': path, 'code': code, 'status': result.status,
                'ctype': result.ctype, 'size': len(result.body),
                'excerpt': result.text[:1800],
            })
            if kind == 'sql' and 'INSERT INTO' in result.text:
                deep.append({
                    'path': path, 'code': 'DEEP_DATA', 'status': result.status,
                    'ctype': result.ctype, 'size': len(result.body),
                    'excerpt': _data_excerpt(result.text),
                })
        time.sleep(0.15)

    evidence: list[dict] = []

    def add(title: str, url: str, notes: str, claims: list[str] | tuple[str, ...] = (),
            fields: list[tuple[str, str]] | None = None, quote: str = '', shot: str = ''):
        item: dict[str, object] = {'title': title, 'url': url, 'captured_at': _now(), 'notes': notes}
        if claims:
            item['claims'] = [{'item_code': code} for code in dict.fromkeys(claims)]
        if fields:
            item['fields'] = [list(pair) for pair in fields]
        if quote:
            item['quote'] = quote
        if shot:
            item['screenshot'] = shot
        evidence.append(item)

    active_fields = [
        ('Status', str(home.status)),
        ('URL akhir', display_url),
        ('IP', ip),
        ('ASN', asn),
        ('Server', server),
        ('X-Powered-By', powered),
        ('CDN', cdn),
        ('NS', ', '.join(nameservers)),
        ('TXT', ' | '.join(txt)),
        ('MX', ', '.join(mx)),
        ('CNAME', ', '.join(cname)),
        ('Registrar', registry.get('registrar', '')),
        ('Email abuse', registry.get('abuse_email', '')),
        ('Dibuat', registry.get('created', '')),
        ('Diperbarui', registry.get('updated', '')),
        ('Status domain', registry.get('status', '')),
        ('Sertifikat', ' / '.join(cert.get('sans', []))),
        ('Sertifikat berlaku sampai', cert.get('not_after', '')),
        ('Generator', generator),
        ('Indikasi parkir', ', '.join(parked)),
        ('Panjang HTML', f'{len(home.body)} bita'),
    ]
    active_fields.extend(intel)
    active_fields = [(key, value) for key, value in active_fields if value]
    if primary_shot and primary_shot == deposit_shot:
        active_fields.append(('Screenshot dari', deposit_page.base if deposit_page else ''))
    active_claims = ['EVID_ACTIVE']
    if primary_shot:
        active_claims.append('EVID_BASIC')
    if any(key in {k for k, _ in active_fields} for key in ('Server', 'CDN', 'Registrar', 'Sertifikat')):
        active_claims.append('EVID_FINGERPRINT')
    add(
        'Bukti situs aktif saat diperiksa',
        display_url,
        f'Diambil langsung dari VM peneliti pada {found_at}. Respons mentah tersimpan '
        f'di raw/00-home.html. Status HTTP: {home.status}.',
        active_claims, active_fields, home_text[:1200], primary_shot,
    )

    if keyword_hits and len(keyword_hits) >= 3:
        snippets = []
        lowered = home_text.lower()
        for word in sorted(keyword_hits, key=lambda item: -keyword_hits[item])[:8]:
            index = lowered.find(word)
            snippets.append(f'[{word}] {home_text[max(0, index - 80):index + 120].strip()}')
        add(
            'Elemen judi daring terverifikasi',
            home_url,
            'Kata kunci dihitung dari teks yang terlihat dan judul halaman. Cuplikan diambil '
            'dari konteks kemunculannya.',
            ['EVID_KEYWORD'],
            [(word, str(count)) for word, count in sorted(keyword_hits.items(), key=lambda item: -item[1])],
            '\n\n'.join(snippets),
        )

    if mirrors:
        cluster_fields: list[tuple[str, str]] = []
        for index, mirror in enumerate(mirrors, 1):
            cluster_fields.extend([
                (f'Domain {index}', mirror['domain']),
                (f'Sinyal {index}', ', '.join(mirror['signals'])),
                (f'Favicon {index}', mirror['favicon'] or '-'),
                (f'Judul {index}', mirror['title'] or '-'),
                (f'Dibuat {index}', mirror['created'] or '-'),
                (f'Pelacak {index}', json.dumps(mirror['trackers'], ensure_ascii=False)),
            ])
        cluster_claims = ['LINK_ALT'] if len(mirrors) >= 2 else []
        classes = {signal for mirror in mirrors for signal in mirror['signals']}
        if classes:
            cluster_claims.append('KLASTER_SIG1')
        if any(len(mirror['signals']) >= 2 for mirror in mirrors):
            cluster_claims.append('KLASTER_SIG2')
        if sum(len(mirror['signals']) >= 2 for mirror in mirrors) >= 3:
            cluster_claims.append('KLASTER_3')
        if len(mirrors) >= 10:
            cluster_claims.append('KLASTER_10')
        if len(mirrors) >= 3 and {'favicon', 'tracker'} & classes \
                and sum(bool(mirror['created']) for mirror in mirrors) >= 3:
            cluster_claims.append('KLASTER_DOSSIER')
        add(
            'Klaster operator dan link alternatif',
            home_url,
            'Setiap mirror diambil ulang dan hanya dicatat bila punya sinyal yang sama. '
            'Sinyal lemah (pola nama) tidak dipakai sendirian.',
            cluster_claims, cluster_fields,
            '\n'.join(f'{m["domain"]} -> {m["url"]} [{", ".join(m["signals"])}]' for m in mirrors),
        )

    if payments:
        pay_fields: list[tuple[str, str]] = []
        for index, payment in enumerate(payments, 1):
            pay_fields.extend([
                (f'Instrumen {index}', payment['instrument']),
                (f'Nomor {index}', payment['detail']),
                (f'Atas nama {index}', payment['holder'] or '-'),
                (f'Sumber {index}', payment['source']),
            ])
        pay_claims = []
        if any(item['instrument'].startswith('Bank') for item in payments):
            pay_claims.append('PAY_BANK')
        if any(item['instrument'].startswith('E-wallet') for item in payments):
            pay_claims.append('PAY_EWALLET')
        if any(item['instrument'].startswith('QRIS') for item in payments):
            pay_claims.append('PAY_QRIS')
        if any(item['instrument'].startswith('Virtual account') for item in payments):
            pay_claims.append('PAY_VA')
        payment_shot = deposit_shot or ('' if deposit_page else primary_shot)
        add(
            'Instrumen pembayaran pada halaman deposit' if deposit_page else 'Instrumen pembayaran pada halaman utama',
            deposit_page.base if deposit_page else home_url,
            'Seluruh data terpampang terbuka tanpa login. Nomor dan atas nama disalin apa adanya.',
            pay_claims, pay_fields, '', payment_shot,
        )

    ads_claims = []
    ads_fields = [(f'Pelacak {label}', ', '.join(values)) for label, values in trackers.items()]
    ads_fields += [('Host iklan', host) for host in ad_host_names]
    if ad_host_names or {'adsense', 'meta pixel'} & set(trackers):
        ads_claims.append('ADS_NETWORK')
    if sum(len(values) for values in trackers.values()) >= 3:
        ads_claims.append('ADS_AUDIT')
    if len(home.chain) >= 2:
        ads_claims.append('ADS_REDIRECT')
    store_links = [href for href, _ in home_page.anchors
                   if 'play.google.com' in href or href.split('?')[0].endswith('.apk')]
    if store_links:
        ads_claims.append('ADS_STORE')
        ads_fields.append(('Toko/APK', store_links[0]))
        packages = [
            parse_qs(urlsplit(href).query).get('id', [''])[0]
            for href in store_links if 'play.google.com' in href
        ]
        packages = [package for package in packages if package]
        if packages:
            ads_fields.append(('Paket Play Store', ', '.join(dict.fromkeys(packages))))
    if ads_claims:
        redirect_text = '\n'.join(f'{src} -> {code} -> {target}' for src, code, target in home.chain)
        add(
            'Iklan dan pelacak pihak ketiga',
            home_url,
            'ID pelacak dibaca dari HTML mentah. Rantai redirect dicatat per hop.',
            ads_claims, [(key, value) for key, value in ads_fields if value],
            redirect_text or json.dumps(trackers, ensure_ascii=False, indent=2),
        )

    if deep:
        by_code: dict[str, list[dict]] = {}
        for item in deep:
            by_code.setdefault(str(item['code']), []).append(item)
        for code, items in by_code.items():
            deep_fields: list[tuple[str, str]] = []
            for index, item in enumerate(items, 1):
                deep_fields.extend([
                    (f'Path {index}', item['path']),
                    (f'Status {index}', str(item['status'])),
                    (f'Ukuran {index}', f'{item["size"]} bita'),
                    (f'Tipe {index}', item['ctype'] or '-'),
                ])
            add(
                f'Akses lebih dalam: {code}',
                home_url,
                'Hanya path yang isinya cocok dengan tanda tangan yang dicatat. File mentah '
                'disimpan di raw/ untuk verifikasi ulang.',
                [code], deep_fields,
                '\n\n'.join(f'=== {item["path"]} ===\n{item["excerpt"]}' for item in items),
            )

    legal_text = home_text + '\n' + '\n'.join(label for _, label in home_page.anchors)
    legal_hits = [word for word in LEGAL_WORDS if word in legal_text.lower()]
    findings = collect_legal(legal_text, home_page.anchors,
                             [payment['holder'] for payment in payments])
    legal_claims = []
    if findings.present or legal_hits:
        legal_claims.append('LEGAL_CLAIM')
    if findings.inconsistencies:
        legal_claims.append('LEGAL_INCONSISTENT')
    if legal_claims:
        lowered = legal_text.lower()
        anchor_word = next(
            (word for word in (findings.licenses or legal_hits) if word.lower() in lowered),
            None,
        )
        index = lowered.find(anchor_word.lower()) if anchor_word else 0
        legal_fields: list[tuple[str, str]] = []
        if findings.licenses:
            legal_fields.append(('Lisensi diklaim', ', '.join(findings.licenses)))
        if findings.numbers:
            legal_fields.append(('Nomor lisensi', ', '.join(findings.numbers)))
        if findings.regulator_links:
            legal_fields.append(('Tautan regulator', ', '.join(findings.regulator_links)))
        if findings.entities:
            legal_fields.append(('Entitas legal', '; '.join(findings.entities[:5])))
        legal_fields += [
            (f'Inkonsistensi {position}', note)
            for position, note in enumerate(findings.inconsistencies, 1)
        ]
        legal_fields += [(word, str(lowered.count(word))) for word in legal_hits]
        add(
            'Klaim legal dan kontak resmi',
            home_url,
            'Kata legal dan entitas dicatat dari teks yang terlihat dan label tautan. '
            'Inkonsistensi ditandai otomatis oleh aturan, tetap wajib ditinjau manual.',
            legal_claims, legal_fields,
            legal_text[max(0, index - 150):index + 500],
        )

    category = options.category
    if not category:
        strong = {'slot', 'togel', 'kasino', 'casino'} & set(keyword_hits)
        category = 'judol' if score >= 8 and strong else 'tidak_yakin'

    summary = (
        f'Probe otomatis Xenon pada {domain} menghasilkan {len(evidence)} blok bukti: '
        f'{len(keyword_hits)} kata kunci judi, {len(payments)} instrumen pembayaran, '
        f'{len(mirrors)} mirror terverifikasi, {len(deep)} akses lebih dalam, dan '
        f'{len(trackers)} jenis pelacak. Kategori disarankan: {category}. '
        f'Skor kata kunci: {score}.' + (f' Indikasi parkir: {", ".join(parked)}.' if parked else '')
    )
    method = (
        f'Pengambilan dilakukan sekali pada {found_at} memakai Xenon probe dari satu VM '
        f'peneliti, lalu seluruh respons mentah disimpan di folder raw/. Homepage diambil '
        f'ulang panitia dapat berbeda karena rotasi domain.\n\n'
        f'Alat: {", ".join(dict.fromkeys(tools))}. Tidak ada perubahan pada situs target.\n\n'
        f'Batas: probe tidak mengeksekusi JavaScript untuk menunggu konten dinamis, tidak '
        f'login, dan tidak memakai proxy residensial. Semua klaim tetap harus ditinjau '
        f'manual sebelum submit.\n\n'
        f'Bagian yang dikerjakan AI: {", ".join(options.ai_used) if options.ai_used else "belum dicatat"}.'
    )

    data: dict[str, object] = {
        'submission_id': options.submission_id or 'SUB-' + datetime.now().strftime('%Y%m%d-%H%M%S'),
        'team': options.team,
        'seed_domain': domain,
        'category_claim': category,
        'found_at': found_at,
        'summary': summary,
        'method': method,
        'tools_used': list(dict.fromkeys(tools)),
        'ai_used': options.ai_used,
        'evidence': evidence,
    }
    if options.contact:
        data['contact'] = options.contact
    if mirrors:
        data['cluster_claim'] = [mirror['domain'] for mirror in mirrors]

    manifest = output / 'manifest.json'
    manifest.write_text(json.dumps(data, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    raw.joinpath('fetch-log.txt').write_text('\n'.join(fetcher.log) + '\n', encoding='utf-8')
    claim_codes = [
        str(claim['item_code'])
        for item in evidence for claim in item.get('claims', [])
    ]
    raw.joinpath('probe.json').write_text(json.dumps({
        'seed_domain': domain, 'started': found_at,
        'seconds': round(time.monotonic() - started, 2),
        'baseline': {
            'url': display_url, 'status': home.status, 'ip': ip,
            'title': home_page.title[:200],
        },
        'claims': claim_codes,
    }, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    return manifest


def _holder_zone(text: str) -> str:
    boundary = BOUNDARY.search(text)
    return text[:boundary.start()] if boundary else text[:80]


def _data_excerpt(text: str) -> str:
    index = text.find('INSERT INTO')
    return text[max(0, index - 200):index + 1600] if index >= 0 else text[:1800]
