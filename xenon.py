"""Probe public evidence, build and audit a dossier, report, and track status."""

import argparse
import json
import re
import sys
import time
from datetime import datetime
from pathlib import Path
from tempfile import TemporaryDirectory
from urllib.parse import urlsplit
from xml.sax.saxutils import escape

from pypdf import PdfReader
from pypdf.errors import PdfReadError
from reportlab.lib import colors
from reportlab.lib.enums import TA_RIGHT
from reportlab.lib.pagesizes import A4
from reportlab.lib.styles import ParagraphStyle, getSampleStyleSheet
from reportlab.platypus import (
    Flowable,
    Image,
    KeepTogether,
    PageBreak,
    Paragraph,
    SimpleDocTemplate,
    Table,
    TableStyle,
    XPreformatted,
)
from reportlab.platypus.doctemplate import LayoutError

CATEGORIES = {'judol', 'penipuan', 'ilegal_lain', 'tidak_yakin'}
CATEGORY_LABELS = {
    'judol': 'Judi daring', 'penipuan': 'Penipuan', 'ilegal_lain': 'Ilegal lain',
    'tidak_yakin': 'Tidak yakin',
}
# Lampiran A, Handbook Hackathon 303 v1.0. Kode di luar daftar ini tidak dinilai.
EVIDENCE_CODES = {'EVID_BASIC', 'EVID_ACTIVE', 'EVID_KEYWORD', 'EVID_FINGERPRINT', 'LINK_ALT'}
CLUSTER_CODES = {'KLASTER_SIG1', 'KLASTER_SIG2', 'KLASTER_3', 'KLASTER_10', 'KLASTER_DOSSIER'}
DEEP_CODES = {
    'DEEP_DIRLIST', 'DEEP_SOURCEMAP', 'DEEP_GIT', 'DEEP_LOG', 'DEEP_ENV',
    'DEEP_PMA', 'DEEP_SQL', 'DEEP_SOURCE', 'DEEP_DATA', 'DEEP_WRITE',
}
MONEY_LEGAL_CODES = {
    'LEGAL_CLAIM', 'LEGAL_INCONSISTENT', 'ADS_NETWORK', 'ADS_REDIRECT', 'ADS_AUDIT', 'ADS_STORE',
    'PAY_BANK', 'PAY_EWALLET', 'PAY_QRIS', 'PAY_VA', 'PAY_MAP', 'PAY_DOSSIER',
}
ACTION_CODES = {
    'ACT_TICKET', 'ACT_ADUAN', 'ACT_ACK', 'ACT_AD', 'ACT_NXDOMAIN', 'ACT_BLOCK',
    'ACT_MULTIRAIL', 'ACT_FULL',
}
CLAIM_CODES = EVIDENCE_CODES | CLUSTER_CODES | DEEP_CODES | MONEY_LEGAL_CODES | ACTION_CODES
DOMAIN = re.compile(r'(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z][a-z0-9-]{0,62}')
CLAIM_MARKER = re.compile(r'^Klaim: ([A-Z0-9_]+)[ \t]*$', re.MULTILINE)
MAX_PDF_BYTES = 25_000_000


def text_field(record: dict, field: str) -> str:
    value = record.get(field)
    if not isinstance(value, str) or not value.strip():
        raise ValueError(f'{field}: teks wajib diisi')
    return value.strip()


def timestamp(record: dict, field: str) -> str:
    value = text_field(record, field)
    if 'T' not in value or datetime.fromisoformat(value).utcoffset() is None:
        raise ValueError(f'{field}: gunakan ISO 8601 dengan zona waktu')
    return value


def load_object(path: Path) -> dict:
    data = json.loads(path.read_text(encoding='utf-8-sig'))
    if not isinstance(data, dict):
        raise TypeError(f'{path.name}: isi harus berupa objek JSON')
    return data


def records(record: dict, field: str) -> list[dict]:
    values = record.get(field)
    if not isinstance(values, list) or not values or not all(isinstance(v, dict) for v in values):
        raise ValueError(f'{field}: isi minimal satu objek')
    return values


def metadata(record: dict) -> dict:
    data: dict = {
        field: text_field(record, field)
        for field in ('submission_id', 'team', 'seed_domain', 'category_claim')
    }
    if not DOMAIN.fullmatch(data['seed_domain']) or data['seed_domain'].startswith('www.'):
        raise ValueError('seed_domain: gunakan domain huruf kecil tanpa www, skema, port, atau path')
    if data['category_claim'] not in CATEGORIES:
        raise ValueError('category_claim: pilih kategori sesuai handbook')
    data['found_at'] = timestamp(record, 'found_at')
    if 'method' in record:
        data['method'] = text_field(record, 'method')
    for field in ('cluster_claim', 'tools_used', 'ai_used'):
        values = record.get(field, [])
        if not isinstance(values, list) or not all(isinstance(v, str) and v.strip() for v in values):
            raise ValueError(f'{field}: gunakan daftar teks')
        if values:
            data[field] = values
    if 'contact' in record:
        data['contact'] = text_field(record, 'contact')
    return data


def claim_details(claim: dict) -> dict:
    code = text_field(claim, 'item_code')
    if code not in CLAIM_CODES:
        raise ValueError(f'{code}: kode klaim tidak ada di Lampiran A handbook')
    data = {'item_code': code}
    if code in {'ACT_TICKET', 'ACT_ADUAN'} or 'ref_id' in claim:
        data['ref_id'] = text_field(claim, 'ref_id')
    return data


def screenshot_flowable(directory: Path, filename: str) -> Image:
    path = (directory / filename).resolve()
    if not path.is_relative_to(directory) or path.suffix.lower() not in {'.png', '.jpg', '.jpeg'}:
        raise ValueError('screenshot: pilih PNG atau JPEG di dalam folder manifest')
    image = Image(str(path))
    scale = min(1, 460 / image.imageWidth, 500 / image.imageHeight)
    image.drawWidth = image.imageWidth * scale
    image.drawHeight = image.imageHeight * scale
    return image


def evidence_fields(evidence: dict) -> list[tuple[str, str]]:
    values = evidence.get('fields')
    if values is None:
        return []
    if not isinstance(values, list) or not all(
        isinstance(pair, (list, tuple)) and len(pair) == 2
        and all(isinstance(item, str) for item in pair)
        for pair in values
    ):
        raise ValueError('fields: gunakan daftar pasangan label dan nilai berupa teks')
    return [(pair[0], pair[1]) for pair in values]


def render_pdf(path: Path, manifest: dict, directory: Path, data: dict,
               pages: dict[str, int] | None = None) -> list[dict]:
    pages = pages or {}
    styles = getSampleStyleSheet()
    footer = ParagraphStyle('Footer', parent=styles['Normal'], fontSize=9, alignment=TA_RIGHT)
    code = ParagraphStyle(
        'Code', parent=styles['Code'], fontSize=7.5, leading=9.5,
        backColor=colors.HexColor('#f4f4f4'), borderPadding=5, spaceBefore=4, spaceAfter=8,
    )

    def para(value: str, style: str = 'BodyText') -> Paragraph:
        return Paragraph(escape(value).replace('\n', '<br/>'), styles[style])

    def pre(value: str) -> XPreformatted:
        return XPreformatted(escape(value), code)

    def field_table(fields: list[tuple[str, str]]) -> Table:
        rows = [[para(label), para(value)] for label, value in fields]
        table = Table(rows, colWidths=[110, 340], hAlign='LEFT')
        table.setStyle(TableStyle([
            ('GRID', (0, 0), (-1, -1), 0.4, colors.HexColor('#9a9a9a')),
            ('BACKGROUND', (0, 0), (0, -1), colors.HexColor('#f2f2f2')),
            ('VALIGN', (0, 0), (-1, -1), 'TOP'),
            ('LEFTPADDING', (0, 0), (-1, -1), 4),
            ('RIGHTPADDING', (0, 0), (-1, -1), 4),
            ('TOPPADDING', (0, 0), (-1, -1), 3),
            ('BOTTOMPADDING', (0, 0), (-1, -1), 3),
        ]))
        return table

    def page_number(canvas, doc):
        number = Paragraph(f'Halaman {doc.page}', footer)
        number.wrapOn(canvas, 490, 20)
        number.drawOn(canvas, 52, 30)

    story: list[Flowable] = [para('Dossier Temuan', 'Title'), para(data['seed_domain'], 'Heading1')]
    for key, label in (
        ('submission_id', 'Submission'), ('team', 'Tim'),
        ('found_at', 'Waktu temuan'), ('contact', 'Kontak'),
    ):
        if key in data:
            story.append(para(f'{label}: {data[key]}'))
    story.append(para(f'Waktu submit: {datetime.now().astimezone().isoformat(timespec="seconds")}'))
    story.append(para('Klasifikasi data: Publik (dossier ini akan dibaca publik)'))
    if 'category_claim' in data:
        story.append(para(f'Kategori: {CATEGORY_LABELS[data["category_claim"]]}'))
    for key, label in (('cluster_claim', 'Domain terkait'), ('tools_used', 'Alat'), ('ai_used', 'AI')):
        if key in data:
            story.append(para(f'{label}: {", ".join(data[key])}'))
    story.append(para('Ringkasan', 'Heading2'))
    story.append(para(text_field(manifest, 'summary')))
    if 'method' in data:
        story.append(para('Metode', 'Heading2'))
        for paragraph in data['method'].split('\n\n'):
            if paragraph.strip():
                story.append(para(paragraph.strip()))
    story.append(para('Pernyataan integritas', 'Heading2'))
    story.append(para(
        'Seluruh bukti diambil dari halaman publik tanpa mengubah DOM. Situs target hanya '
        'dibaca; bila klaim DEEP_WRITE dipakai, perubahan kecil dikembalikan seperti semula. '
        'Setiap klaim ditinjau manual sebelum submit dan merujuk halaman bukti yang sesuai.'
    ))

    groups = []
    claims = []
    for evidence in records(manifest, 'evidence'):
        group = [claim_details(claim) for claim in records(evidence, 'claims')]
        for claim in group:
            claim['evidence_page'] = pages.get(claim['item_code'])
        url = urlsplit(text_field(evidence, 'url'))
        if url.scheme not in {'http', 'https'} or not url.hostname or url.username is not None:
            raise ValueError('url: gunakan URL HTTP(S) tanpa kredensial')
        groups.append((evidence, url, group, evidence_fields(evidence)))
        claims.extend(group)

    block = {
        key: data[key] for key in (
            'submission_id', 'team', 'seed_domain', 'category_claim', 'found_at',
            'cluster_claim', 'tools_used', 'ai_used', 'contact',
        ) if key in data
    }
    block['claims'] = [
        dict(
            {'item_code': claim['item_code'], 'evidence_page': claim['evidence_page']},
            **({'ref_id': claim['ref_id']} if 'ref_id' in claim else {}),
        )
        for claim in claims
    ]
    story.extend([
        PageBreak(),
        para('Blok klaim terstruktur (claims.json)', 'Heading1'),
        para('Blok berikut disalin dari claims.json yang dikirim bersama dossier. '
             'Halaman bukti merujuk ke dokumen ini.'),
        pre(json.dumps(block, ensure_ascii=False, indent=2)),
    ])

    for evidence, url, group, fields in groups:
        header: list[Flowable] = [
            para(text_field(evidence, 'title'), 'Heading1'),
            para(f'URL: {url.geturl()}'),
            para(f'Waktu bukti: {timestamp(evidence, "captured_at")}'),
        ]
        for claim in group:
            header.append(para(f'Klaim: {claim["item_code"]}'))
            if 'ref_id' in claim:
                header.append(para(f'Referensi: {claim["ref_id"]}'))
        if 'screenshot' in evidence:
            header.append(screenshot_flowable(directory, text_field(evidence, 'screenshot')))
        elif any(claim['item_code'] == 'EVID_BASIC' for claim in group):
            raise ValueError('EVID_BASIC: screenshot wajib disertakan')
        story.extend([PageBreak(), KeepTogether(header)])
        if fields:
            story.append(field_table(fields))
        if evidence.get('quote'):
            story.append(pre(text_field(evidence, 'quote')))
        story.append(para(text_field(evidence, 'notes')))
    SimpleDocTemplate(
        str(path), pagesize=A4, rightMargin=52, leftMargin=52, title='Dossier Temuan',
    ).build(story, onFirstPage=page_number, onLaterPages=page_number)
    return claims


def pdf_claim_pages(path: Path) -> dict[str, int]:
    if path.stat().st_size > MAX_PDF_BYTES:
        raise ValueError('dossier.pdf melebihi 25 MB')
    pages = {}
    with path.open('rb') as stream:
        for page_number, page in enumerate(PdfReader(stream).pages, 1):
            for code in CLAIM_MARKER.findall(page.extract_text()):
                if code in pages:
                    raise ValueError(f'{code}: kode muncul lebih dari sekali di PDF')
                pages[code] = page_number
    if not pages:
        raise ValueError('dossier.pdf tidak memuat penanda klaim dalam lapisan teks')
    return pages


def audit_submission(directory: Path) -> int:
    data = load_object(directory / 'claims.json')
    metadata(data)
    pages = pdf_claim_pages(directory / 'dossier.pdf')
    seen = set()
    for claim in records(data, 'claims'):
        code = claim_details(claim)['item_code']
        page = claim.get('evidence_page')
        if code in seen or type(page) is not int or pages.get(code) != page:
            raise ValueError(f'{code}: rujukan halaman salah atau kode duplikat')
        seen.add(code)
    if seen != pages.keys():
        raise ValueError('Daftar kode pada PDF dan claims.json berbeda')
    return len(seen)


def build_submission(manifest_path: Path, output: Path) -> int:
    manifest = load_object(manifest_path)
    data = metadata(manifest)
    if output.exists():
        raise ValueError(f'{output}: folder output sudah ada')
    output.parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=output.parent) as temp:
        staged = Path(temp) / 'submission'
        staged.mkdir()
        pdf = staged / 'dossier.pdf'
        pages: dict[str, int] = {}
        for _ in range(6):
            claims = render_pdf(pdf, manifest, manifest_path.parent.resolve(), data, pages)
            actual = pdf_claim_pages(pdf)
            if actual == pages:
                break
            pages = actual
        else:
            raise ValueError('nomor halaman klaim tidak stabil setelah enam kali render')
        for claim in claims:
            code = claim['item_code']
            if code not in pages:
                raise ValueError(f'{code}: penanda klaim tidak terbaca dalam PDF')
        data['claims'] = claims
        (staged / 'claims.json').write_text(
            json.dumps(data, ensure_ascii=False, indent=2) + '\n', encoding='utf-8',
        )
        count = audit_submission(staged)
        staged.rename(output)
    return count


def main() -> int:
    from config import NETRA_MODEL, load_env, smtp_example, status_lines
    load_env()
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    build = commands.add_parser('build', help='buat dossier.pdf dan claims.json')
    build.add_argument('manifest', type=Path)
    build.add_argument('output', type=Path)
    audit = commands.add_parser('audit', help='cocokkan kode dan halaman paket Xenon')
    audit.add_argument('output', type=Path)
    probe = commands.add_parser('probe', help='ambil bukti publik lalu susun dossier')
    probe.add_argument('seed_domain')
    probe.add_argument('output', type=Path)
    probe.add_argument('--team', default='Xenon')
    probe.add_argument('--submission-id', dest='submission_id')
    probe.add_argument('--category', choices=sorted(CATEGORIES))
    probe.add_argument('--contact')
    probe.add_argument('--ai-used', dest='ai_used', action='append', default=[])
    probe.add_argument('--timeout', type=float, default=8)
    probe.add_argument('--max-hops', dest='max_hops', type=int, default=5)
    probe.add_argument('--max-mirrors', dest='max_mirrors', type=int, default=10)
    probe.add_argument('--insecure', action='store_true')
    probe.add_argument('--no-screenshot', dest='screenshot', action='store_false')
    probe.add_argument('--no-browser', dest='browser', action='store_false')
    probe.add_argument('--write', dest='write', action='store_true')
    probe.add_argument('--enum', dest='enum', action='store_true')
    probe.add_argument('--cinder-url', dest='cinder_url')
    probe.add_argument('--cinder-token', dest='cinder_token')
    probe.add_argument('--cdp-url', dest='cdp_url')
    probe.add_argument('--mobile', action='store_true')
    probe.add_argument('--wait-ms', dest='wait_ms', type=int, default=2000)
    probe.add_argument('--no-enrich', dest='enrich', action='store_false')
    probe.add_argument('--no-build', dest='build', action='store_false')
    probe.add_argument('--base-url', dest='base_url')
    report = commands.add_parser('report', help='susun dan/atau kirim laporan abuse')
    report.add_argument('manifest', type=Path)
    report.add_argument('--out-dir', dest='out_dir', type=Path, default=Path('reports'))
    report.add_argument('--target', action='append', default=[])
    report.add_argument('--to', action='append', default=[])
    report.add_argument('--send', action='store_true')
    report.add_argument('--smtp', type=Path)
    report.add_argument('--from-address', dest='from_address', default='')
    report.add_argument('--contact', default='')
    report.add_argument('--record', action='append', default=[])
    report.add_argument('--build', dest='build_output', type=Path)
    track = commands.add_parser('track', help='cek status pasca-tindakan')
    track.add_argument('probe_dir', type=Path)
    track.add_argument('--timeout', type=float, default=8)
    track.add_argument('--insecure', action='store_true')
    track.add_argument('--block-dns', dest='block_dns')
    track.add_argument('--force', action='store_true')
    track.add_argument('--build', dest='build_output', type=Path)
    send = commands.add_parser('send', help='kirim dossier.pdf + claims.json ke email')
    send.add_argument('package', type=Path)
    send.add_argument('--to', action='append', default=[], required=True)
    send.add_argument('--smtp', type=Path)
    send.add_argument('--from-address', dest='from_address', default='')
    send.add_argument('--subject', default='')
    send.add_argument('--note', default='')
    send.add_argument('--zip', dest='use_zip', action='store_true')
    send.add_argument('--eml', dest='eml_path', type=Path)
    keys = commands.add_parser('keys', help='cek API key, tool, dan browser')
    keys.add_argument('--smtp-example', dest='smtp_example', action='store_true')
    ai = commands.add_parser('ai', help='analisis bukti dengan Netra (DeepSeek Uncensored)')
    ai.add_argument('probe_dirs', nargs='+', type=Path)
    ai.add_argument('--model', default=NETRA_MODEL)
    ai.add_argument('--timeout', type=float, default=120)
    ai.add_argument('--retries', type=int, default=8)
    ai.add_argument('--retry-wait', dest='retry_wait', type=float, default=10)
    ai.add_argument('--gap', type=float, default=10)
    ai.add_argument('--max-tokens', dest='max_tokens', type=int)
    ai.add_argument('--dry-run', dest='dry_run', action='store_true')
    ai.add_argument('--build', dest='build_output', type=Path)
    args = parser.parse_args()
    try:
        if args.command == 'build':
            count = build_submission(args.manifest, args.output)
        elif args.command == 'probe':
            from probe import Options, gather
            manifest = gather(args.seed_domain, args.output, Options(
                timeout=args.timeout, max_hops=args.max_hops, max_mirrors=args.max_mirrors,
                insecure=args.insecure, screenshot=args.screenshot, enrich=args.enrich,
                browser=args.browser, cdp_url=args.cdp_url, mobile=args.mobile,
                wait_ms=args.wait_ms, write=args.write, enum=args.enum,
                cinder_url=args.cinder_url, cinder_token=args.cinder_token,
                category=args.category, team=args.team, submission_id=args.submission_id,
                contact=args.contact, ai_used=args.ai_used, base_url=args.base_url,
            ))
            if args.build:
                count = build_submission(manifest, args.output / 'submission')
                print(f'{count} klaim lolos pemeriksaan format: {args.output / "submission"}')
            else:
                print(f'Manifest tertulis: {manifest}')
            return 0
        elif args.command == 'report':
            from actions import report as run_report
            outcome = run_report(
                args.manifest, args.out_dir, args.target, args.to, args.send,
                args.smtp, args.from_address, args.contact, args.record, args.build_output,
            )
            for draft in outcome['drafts']:
                print(f'Draft: {draft}')
            for mail in outcome['sent']:
                print(f'Terkirim: {mail["target"]} -> {mail["to"]} ({mail["message_id"]})')
            return 0
        elif args.command == 'track':
            from actions import track as run_track
            codes = run_track(args.probe_dir, args.timeout, args.insecure,
                              args.block_dns, args.build_output, args.force)
            if codes:
                print('Klaim baru: ' + ', '.join(codes))
            else:
                print('Tidak ada klaim baru.')
            return 0
        elif args.command == 'send':
            from actions import send_package
            outcome = send_package(args.package, args.to, args.smtp, args.from_address,
                                   args.subject, args.note, args.use_zip, args.eml_path)
            if outcome['sent']:
                print(f'Terkirim ke {", ".join(outcome["sent"])} ({outcome["message_id"]})')
            else:
                print(f'EML tertulis: {outcome["eml"]} - kirim manual atau lewat MCP email.')
            return 0
        elif args.command == 'keys':
            for line in status_lines():
                print(line)
            if args.smtp_example:
                print(json.dumps(smtp_example(), indent=2))
            return 0
        elif args.command == 'ai':
            from actions import analysis_prompt, analyze, load_object, resolve_manifest
            for index, probe_dir in enumerate(args.probe_dirs):
                if args.dry_run:
                    data = load_object(resolve_manifest(probe_dir))
                    print(analysis_prompt(data))
                    continue
                build_target: Path | None = None
                if args.build_output is not None:
                    build_target = (args.build_output if len(args.probe_dirs) == 1
                                    else probe_dir / 'submission-ai')
                print(analyze(
                    probe_dir, args.model, args.timeout, build_target,
                    max_tokens=args.max_tokens, retries=args.retries,
                    retry_wait=args.retry_wait,
                ))
                if index < len(args.probe_dirs) - 1 and args.gap > 0:
                    print(f'Jeda {args.gap:.0f}s sebelum paket berikutnya...', file=sys.stderr)
                    time.sleep(args.gap)
            return 0
        else:
            count = audit_submission(args.output)
    except (TypeError, ValueError, OSError, LayoutError, PdfReadError) as error:
        parser.exit(1, f'Error: {error}\n')
    print(f'{count} klaim lolos pemeriksaan format dan rujukan halaman: {args.output}')
    return 0


if __name__ == '__main__':
    sys.exit(main())
