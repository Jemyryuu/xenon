"""Draft and send abuse reports, and track post-action status for a dossier."""

from __future__ import annotations

import io
import json
import os
import re
import smtplib
import zipfile
from dataclasses import dataclass
from datetime import datetime
from email.message import EmailMessage
from email.utils import make_msgid
from pathlib import Path

import probe
import config
from xenon import audit_submission, build_submission

ACTION_CODES = {'ACT_TICKET', 'ACT_ADUAN', 'ACT_ACK', 'ACT_AD', 'ACT_BLOCK', 'ACT_NXDOMAIN'}
BLOCK_MARKERS = (
    'internetpositif', 'trustpositif', 'situs ini diblokir', 'situs diblokir',
    'telah diblokir', 'diblokir oleh', 'blockpage', 'kominfo', 'komdigi',
    'akses ke situs ini dibatasi', 'nav.site', 'konten ini diblokir',
)


def now() -> str:
    return datetime.now().astimezone().isoformat(timespec='seconds')


def resolve_manifest(path: Path) -> Path:
    if path.is_dir():
        path = path / 'manifest.json'
    if not path.is_file():
        raise ValueError(f'{path}: manifest.json tidak ditemukan')
    return path


def load_object(path: Path) -> dict:
    return json.loads(path.read_text(encoding='utf-8-sig'))


def save_object(path: Path, data: dict) -> None:
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')


def evidence_list(manifest: dict) -> list[dict]:
    return [item for item in manifest.get('evidence', []) if isinstance(item, dict)]


def claim_codes(manifest: dict) -> set[str]:
    return {
        str(claim.get('item_code'))
        for item in evidence_list(manifest)
        for claim in item.get('claims', [])
        if isinstance(claim, dict)
    }


def evidence_with_claim(manifest: dict, code: str) -> dict:
    for item in evidence_list(manifest):
        if any(claim.get('item_code') == code for claim in item.get('claims', [])):
            return item
    return {}


def field_map(evidence: dict) -> dict[str, str]:
    return {
        str(key): str(value)
        for key, value in evidence.get('fields', [])
        if isinstance(key, str)
    }


def payments(manifest: dict) -> list[dict[str, str]]:
    for item in evidence_list(manifest):
        if not any(str(claim.get('item_code', '')).startswith('PAY_') for claim in item.get('claims', [])):
            continue
        rows: dict[str, dict[str, str]] = {}
        for key, value in field_map(item).items():
            match = re.fullmatch(r'(Instrumen|Nomor|Atas nama) (\d+)', key)
            if match:
                rows.setdefault(match.group(2), {})[match.group(1)] = value
        result = [
            {
                'instrument': rows[index].get('Instrumen', ''),
                'detail': rows[index].get('Nomor', ''),
                'holder': rows[index].get('Atas nama', ''),
            }
            for index in sorted(rows, key=int)
        ]
        if result:
            return result
    return []


def deep_findings(manifest: dict) -> list[dict]:
    findings = []
    for item in evidence_list(manifest):
        title = str(item.get('title', ''))
        if not title.startswith('Akses lebih dalam:'):
            continue
        fields = field_map(item)
        paths = [value for key, value in fields.items() if key.startswith('Path ')]
        quote = str(item.get('quote', ''))
        findings.append({'title': title, 'paths': paths, 'quote': quote[:400]})
    return findings


@dataclass
class Target:
    name: str
    address: str
    subject: str
    channel: str
    note: str


def report_targets(manifest: dict, extra_to: list[str] | tuple[str, ...] = ()) -> list[Target]:
    domain = str(manifest.get('seed_domain', ''))
    active = field_map(evidence_with_claim(manifest, 'EVID_ACTIVE'))
    codes = claim_codes(manifest)
    targets = []
    if active.get('Email abuse'):
        targets.append(Target(
            'registrar', active['Email abuse'],
            f'Laporan penyalahgunaan domain {domain}', 'email',
            'Kontak abuse registrar dari RDAP.',
        ))
    targets.append(Target(
        'komdigi', 'aduankonten.id', f'Aduan konten {domain}', 'form',
        'Form aduankonten.id (Komdigi); unggah dossier dan isi nomor aduan yang didapat.',
    ))
    if codes & {'PAY_BANK', 'PAY_EWALLET', 'PAY_QRIS', 'PAY_VA', 'PAY_MAP', 'PAY_DOSSIER'}:
        targets.append(Target(
            'payment', '', f'Laporan rekening terkait {domain}', 'form',
            'Kirim ke bank/PG masing-masing memakai kontak resmi; lampirkan dossier.',
        ))
    if codes & {'ADS_NETWORK', 'ADS_AUDIT'}:
        targets.append(Target(
            'ads', 'https://support.google.com/adsense/troubleshooter', f'Laporan iklan {domain}',
            'form', 'Form abuse ad network yang teridentifikasi.',
        ))
    if 'ADS_STORE' in codes:
        targets.append(Target(
            'store', 'https://support.google.com/googleplay/answer/10158799',
            f'Laporan aplikasi {domain}', 'form', 'Form laporan Play Store.',
        ))
    for address in extra_to:
        targets.append(Target(
            f'custom-{address}', address, f'Laporan {domain}', 'email',
            'Tujuan tambahan dari --to.',
        ))
    return targets


def report_body(manifest: dict, target: Target, contact: str) -> str:
    domain = str(manifest.get('seed_domain', ''))
    lines = [
        f'Kepada {target.name},', '',
        f'Kami melaporkan {domain} yang terindikasi {manifest.get("category_claim", "")}.',
        f'Ringkasan: {manifest.get("summary", "")}', '',
        'Bukti yang sudah dikumpulkan:',
    ]
    for item in evidence_list(manifest):
        codes = ', '.join(str(claim.get('item_code', '')) for claim in item.get('claims', []))
        lines.append(
            f'- {item.get("title", "")} [{codes}] {item.get("url", "")} ({item.get("captured_at", "")})'
        )
    rows = payments(manifest)
    if rows:
        lines += ['', 'Instrumen pembayaran yang terpampang publik:']
        lines += [f'- {row["instrument"]} {row["detail"]} {row["holder"]}'.strip() for row in rows]
    if manifest.get('cluster_claim'):
        lines += ['', 'Domain terkait: ' + ', '.join(manifest['cluster_claim'])]
    findings = deep_findings(manifest)
    if findings:
        lines += ['', 'Akses lebih dalam yang terbuka:']
        lines += [f'- {item["title"]}: {", ".join(item["paths"])}' for item in findings]
    lines += [
        '', 'Dossier lengkap dengan kutipan dan screenshot tersedia.',
        f'Kontak pelapor: {contact or "belum diisi"}', '', f'Disusun {now()}',
    ]
    return '\n'.join(lines)


def draft_reports(manifest: dict, out_dir: Path, targets: list[Target], contact: str,
                  from_address: str = '') -> list[Path]:
    out_dir.mkdir(parents=True, exist_ok=True)
    written = []
    for target in targets:
        body = report_body(manifest, target, contact)
        text_path = out_dir / f'{target.name}.txt'
        text_path.write_text(body + '\n', encoding='utf-8')
        message = EmailMessage()
        message['Subject'] = target.subject
        message['From'] = from_address or contact or 'xenon@localhost'
        message['To'] = target.address or 'TBD'
        message['Message-ID'] = make_msgid()
        message.set_content(body)
        (out_dir / f'{target.name}.eml').write_bytes(message.as_bytes())
        written.append(text_path)
    return written


def smtp_config(path: Path | None, from_address: str = '') -> dict[str, str]:
    if path:
        config = load_object(path)
    else:
        config = {
            'host': os.environ.get('XENON_SMTP_HOST', ''),
            'port': os.environ.get('XENON_SMTP_PORT', '587'),
            'user': os.environ.get('XENON_SMTP_USER', ''),
            'password': os.environ.get('XENON_SMTP_PASSWORD', ''),
            'from': os.environ.get('XENON_SMTP_FROM', ''),
            'ssl': os.environ.get('XENON_SMTP_SSL', ''),
        }
    if not config.get('host'):
        raise ValueError('SMTP: isi --smtp atau env XENON_SMTP_HOST')
    if from_address:
        config['from'] = from_address
    return {str(key): str(value) for key, value in config.items()}


def send_report(config: dict[str, str], target: Target, subject: str, body: str) -> str:
    message = EmailMessage()
    message['Subject'] = subject
    message['From'] = config.get('from') or config.get('user', '')
    message['To'] = target.address
    message['Message-ID'] = make_msgid()
    message.set_content(body)
    port = int(config.get('port') or 587)
    ssl_mode = str(config.get('ssl', '')).lower() in {'1', 'true', 'yes'}
    if ssl_mode or port == 465:
        server: smtplib.SMTP = smtplib.SMTP_SSL(config['host'], port, timeout=30)
    else:
        server = smtplib.SMTP(config['host'], port, timeout=30)
        server.ehlo()
        server.starttls()
        server.ehlo()
    try:
        if config.get('user'):
            server.login(config['user'], config.get('password', ''))
        server.send_message(message)
    finally:
        server.quit()
    return str(message['Message-ID'])


def send_message(config: dict[str, str], message: EmailMessage) -> str:
    port = int(config.get('port') or 587)
    ssl_mode = str(config.get('ssl', '')).lower() in {'1', 'true', 'yes'}
    if ssl_mode or port == 465:
        server: smtplib.SMTP = smtplib.SMTP_SSL(config['host'], port, timeout=60)
    else:
        server = smtplib.SMTP(config['host'], port, timeout=60)
        server.ehlo()
        server.starttls()
        server.ehlo()
    try:
        if config.get('user'):
            server.login(config['user'], config.get('password', ''))
        server.send_message(message)
    finally:
        server.quit()
    return str(message['Message-ID'])


def package_message(package_dir: Path, to_list: list[str], from_address: str,
                    subject: str, note: str, use_zip: bool) -> EmailMessage:
    dossier = package_dir / 'dossier.pdf'
    claims_path = package_dir / 'claims.json'
    if not dossier.is_file() or not claims_path.is_file():
        raise ValueError(f'{package_dir}: butuh dossier.pdf dan claims.json')
    count = audit_submission(package_dir)
    claims = load_object(claims_path)
    domain = str(claims.get('seed_domain', ''))
    submission_id = str(claims.get('submission_id', ''))
    subject = subject or f'Submission Hackathon 303 {submission_id} {domain}'.strip()
    body = '\n'.join([
        f'Lampiran submission Hackathon 303.',
        f'Submission: {submission_id}',
        f'Seed domain: {domain}',
        f'Kategori: {claims.get("category_claim", "")}',
        f'Jumlah klaim lolos audit format: {count}',
        f'Kontak: {claims.get("contact", "") or "-"}',
        '',
        note or 'Mohon diperiksa. Terima kasih.',
    ])
    message = EmailMessage()
    message['Subject'] = subject
    message['From'] = from_address or str(claims.get('contact', '')) or 'xenon@localhost'
    message['To'] = ', '.join(to_list)
    message['Message-ID'] = make_msgid()
    message.set_content(body)
    if use_zip:
        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, 'w', zipfile.ZIP_DEFLATED) as archive:
            archive.write(dossier, 'dossier.pdf')
            archive.write(claims_path, 'claims.json')
        message.add_attachment(
            buffer.getvalue(), maintype='application', subtype='zip',
            filename=f'submission-{submission_id or domain}.zip',
        )
    else:
        message.add_attachment(dossier.read_bytes(), maintype='application',
                               subtype='pdf', filename='dossier.pdf')
        message.add_attachment(claims_path.read_bytes(), maintype='application',
                               subtype='json', filename='claims.json')
    return message


def send_package(package_dir: Path, to_list: list[str], smtp_path: Path | None,
                 from_address: str, subject: str, note: str, use_zip: bool,
                 eml_path: Path | None) -> dict:
    if not to_list:
        raise ValueError('kirim: isi minimal satu --to')
    message = package_message(package_dir, to_list, from_address, subject, note, use_zip)
    if eml_path is not None:
        eml_path.parent.mkdir(parents=True, exist_ok=True)
        eml_path.write_bytes(message.as_bytes())
    config = None
    if smtp_path is not None or os.environ.get('XENON_SMTP_HOST'):
        config = smtp_config(smtp_path, from_address)
    if config is None:
        if eml_path is None:
            raise ValueError('SMTP belum dikonfigurasi: isi --smtp/env, atau pakai --eml')
        return {'message_id': str(message['Message-ID']), 'eml': str(eml_path),
                'sent': [], 'to': to_list}
    message_id = send_message(config, message)
    return {'message_id': message_id, 'eml': str(eml_path) if eml_path else '',
            'sent': to_list, 'to': to_list}


def record_claim(path: Path, code: str, ref_id: str, note: str, url: str) -> None:
    if code not in ACTION_CODES:
        raise ValueError(f'{code}: hanya kode ACT_* yang bisa dicatat')
    manifest = load_object(path)
    if code in claim_codes(manifest):
        raise ValueError(f'{code}: sudah ada di manifest')
    if code in {'ACT_TICKET', 'ACT_ADUAN'} and not ref_id:
        raise ValueError(f'{code}: butuh ref_id/nomor tiket')
    claim = {'item_code': code}
    if ref_id:
        claim['ref_id'] = ref_id
    manifest.setdefault('evidence', []).append({
        'title': f'Tindakan: {code}',
        'url': url,
        'captured_at': now(),
        'notes': note,
        'claims': [claim],
    })
    save_object(path, manifest)


def status_claims(existing: set[str], nxdomain: bool, down: bool, blocked: bool) -> list[str]:
    candidates = []
    if nxdomain or down:
        candidates.append('ACT_NXDOMAIN')
    if blocked:
        candidates.append('ACT_BLOCK')
    rails = (existing | set(candidates)) & ACTION_CODES
    if len(rails) >= 2:
        candidates.append('ACT_MULTIRAIL')
    if 'KLASTER_10' in existing and 'KLASTER_DOSSIER' in existing \
            and any(code.startswith('PAY_') for code in existing) and len(rails) >= 2:
        candidates.append('ACT_FULL')
    return [code for code in dict.fromkeys(candidates) if code not in existing]


def analysis_prompt(manifest: dict) -> str:
    lines = [
        'Kamu asisten riset untuk dokumentasi situs ilegal di Indonesia.',
        'Jangan menentukan skor. Bantu memeriksa bukti, bukan memutuskan akhir.',
        f'Domain: {manifest.get("seed_domain", "")}',
        f'Kategori yang diklaim: {manifest.get("category_claim", "")}',
        f'Ringkasan: {manifest.get("summary", "")}',
        '',
        'Bukti yang sudah dikumpulkan:',
    ]
    for item in evidence_list(manifest):
        codes = ', '.join(str(claim.get('item_code', '')) for claim in item.get('claims', []))
        fields = '; '.join(f'{key}={value}' for key, value in list(field_map(item).items())[:8])
        lines.append(f'- [{codes}] {item.get("title", "")} {item.get("url", "")} :: {fields[:400]}')
    rows = payments(manifest)
    if rows:
        lines += ['', 'Pembayaran:'] + [
            f'- {row["instrument"]} {row["detail"]} {row["holder"]}'.strip() for row in rows
        ]
    if manifest.get('cluster_claim'):
        lines += ['', 'Klaster: ' + ', '.join(str(value) for value in manifest['cluster_claim'])]
    lines += [
        '',
        'Jawab singkat dalam bahasa Indonesia dengan bagian:',
        '1. Apakah kategori yang diklaim cocok dengan bukti? Sebut alasannya.',
        '2. Klaim mana yang lemah atau berisiko dibatalkan audit, dan bukti tambahan apa yang perlu.',
        '3. Variasi kata kunci pencarian untuk memperluas temuan.',
        '4. Bagian yang wajib diverifikasi manual sebelum submit.',
    ]
    return '\n'.join(lines)


def analyze(probe_dir: Path, model: str, timeout: float,
            build_output: Path | None, max_tokens: int | None = None,
            retries: int = 8, retry_wait: float = 10.0) -> str:
    manifest_path = resolve_manifest(probe_dir)
    manifest = load_object(manifest_path)
    text = config.netra_chat(
        analysis_prompt(manifest), model=model, timeout=timeout,
        max_tokens=max_tokens, retries=retries, retry_wait=retry_wait,
    )
    out_dir = manifest_path.parent / 'raw'
    out_dir.mkdir(parents=True, exist_ok=True)
    (out_dir / 'ai-analysis.md').write_text(
        f'# Analisis AI\n\nModel: {model}\nWaktu: {now()}\n\n{text}\n', encoding='utf-8',
    )
    channel = f'{model} via https://api.netra.sh/v1'
    used = [str(value) for value in manifest.get('ai_used', [])]
    if channel not in used:
        used.append(channel)
        manifest['ai_used'] = used
        save_object(manifest_path, manifest)
    if build_output is not None:
        build_submission(manifest_path, build_output)
    return text


def detect_block(text: str, url: str) -> bool:
    lowered = text.lower()
    return 'internetpositif' in url.lower() or any(marker in lowered for marker in BLOCK_MARKERS)


def report(path: Path, out_dir: Path, target_names: list[str], extra_to: list[str],
           send: bool, smtp_path: Path | None, from_address: str, contact: str,
           records: list[str], build_output: Path | None) -> dict:
    manifest_path = resolve_manifest(path)
    manifest = load_object(manifest_path)
    if contact:
        manifest['contact'] = contact
        save_object(manifest_path, manifest)
    targets = report_targets(manifest, extra_to)
    if target_names:
        wanted = {name.lower() for name in target_names}
        targets = [target for target in targets if target.name.lower() in wanted]
        if not targets:
            raise ValueError(f'target tidak dikenal: {", ".join(target_names)}')
    written = draft_reports(manifest, out_dir, targets, contact, from_address)
    sent: list[dict[str, str]] = []
    if send:
        config = smtp_config(smtp_path, from_address)
        for target in targets:
            if target.channel != 'email' or not target.address or '@' not in target.address:
                continue
            message_id = send_report(config, target, target.subject,
                                     report_body(manifest, target, contact))
            sent.append({'target': target.name, 'to': target.address, 'message_id': message_id})
    for spec in records:
        code, _, ref = spec.partition('=')
        code = code.strip().upper()
        url = f'https://{manifest.get("seed_domain", "")}/'
        if code == 'ACT_ADUAN':
            url = 'https://aduankonten.id/'
        record_claim(manifest_path, code, ref.strip(),
                     f'Dicatat lewat report; draft di {out_dir}.', url)
    if build_output is not None:
        build_submission(manifest_path, build_output)
    return {'drafts': [str(path) for path in written], 'sent': sent,
            'targets': [target.name for target in targets]}


def track(probe_dir: Path, timeout: float, insecure: bool, block_dns: str | None,
          build_output: Path | None, force: bool) -> list[str]:
    manifest_path = resolve_manifest(probe_dir)
    manifest = load_object(manifest_path)
    domain = str(manifest.get('seed_domain', ''))
    baseline: dict = {}
    baseline_file = manifest_path.parent / 'raw' / 'probe.json'
    if baseline_file.is_file():
        baseline = load_object(baseline_file).get('baseline') or {}
    options = probe.Options(timeout=timeout, insecure=insecure, browser=False, enrich=False)
    fetcher = probe.Fetcher(options)
    records = probe.doh(fetcher, domain, 'A')
    response = fetcher.get(f'https://{domain}/')
    if response.status == 0:
        response = fetcher.get(f'http://{domain}/')
    rcode = -1
    dns_addresses: list[str] = []
    if block_dns:
        rcode, dns_addresses = probe.udp_a(block_dns, domain)
    nxdomain = (not records or rcode == 3
                or (response.status == 0 and 'name or service' in (response.error or '').lower()))
    down = response.status == 0 or 500 <= response.status < 600
    blocked = detect_block(response.text, response.url) or (rcode == 3 and bool(records))
    existing = claim_codes(manifest)
    if not (existing & ACTION_CODES) and not force:
        raise ValueError('belum ada klaim ACT_* di manifest; catat tindakan dulu lewat '
                         'report --record, atau jalankan track dengan --force')
    new_codes = status_claims(existing, nxdomain, down, blocked)
    if not new_codes:
        return []
    url = response.url if response.url.startswith('http') else f'https://{domain}/'
    item: dict = {
        'title': 'Status pasca-tindakan',
        'url': url,
        'captured_at': now(),
        'notes': 'Diperiksa ulang untuk memverifikasi efek tindakan.',
        'fields': [
            ('Status HTTP', str(response.status)),
            ('IP sekarang', ', '.join(dns_addresses or records)),
            ('Baseline status', str(baseline.get('status', ''))),
            ('Baseline IP', str(baseline.get('ip', ''))),
            ('Resolver blokir', block_dns or '-'),
            ('Penanda blokir', 'ya' if blocked else 'tidak'),
        ],
        'claims': [{'item_code': code} for code in new_codes],
    }
    if response.text.strip():
        item['quote'] = response.text[:800]
    manifest.setdefault('evidence', []).append(item)
    save_object(manifest_path, manifest)
    if build_output is not None:
        build_submission(manifest_path, build_output)
    return new_codes
