"""Build and audit a dossier from locally reviewed public evidence."""

import argparse
import json
import re
import sys
from datetime import datetime
from pathlib import Path
from tempfile import TemporaryDirectory
from urllib.parse import urlsplit
from xml.sax.saxutils import escape

from pypdf import PdfReader
from pypdf.errors import PdfReadError
from reportlab.lib.enums import TA_RIGHT
from reportlab.lib.pagesizes import A4
from reportlab.lib.styles import ParagraphStyle, getSampleStyleSheet
from reportlab.platypus import (
    Image,
    KeepTogether,
    PageBreak,
    Paragraph,
    SimpleDocTemplate,
)
from reportlab.platypus.doctemplate import LayoutError

CATEGORIES = {'judol', 'penipuan', 'ilegal_lain', 'tidak_yakin'}
CLAIM_CODES = {
    'EVID_BASIC', 'EVID_ACTIVE', 'EVID_KEYWORD', 'EVID_FINGERPRINT', 'LINK_ALT',
    'KLASTER_SIG1', 'KLASTER_SIG2', 'KLASTER_3', 'KLASTER_10', 'KLASTER_DOSSIER',
    'LEGAL_CLAIM', 'LEGAL_INCONSISTENT', 'ADS_NETWORK', 'ADS_REDIRECT', 'ADS_AUDIT', 'ADS_STORE',
    'PAY_BANK', 'PAY_EWALLET', 'PAY_QRIS', 'PAY_VA', 'PAY_MAP', 'PAY_DOSSIER',
    'ACT_TICKET', 'ACT_ADUAN', 'ACT_ACK', 'ACT_AD', 'ACT_NXDOMAIN', 'ACT_BLOCK', 'ACT_MULTIRAIL', 'ACT_FULL',
}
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
        raise ValueError(f'{code}: kode klaim di luar cakupan bukti publik CLI')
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


def render_pdf(path: Path, manifest: dict, directory: Path, data: dict) -> list[dict]:
    styles = getSampleStyleSheet()
    footer = ParagraphStyle('Footer', parent=styles['Normal'], fontSize=9, alignment=TA_RIGHT)

    def para(value: str, style: str = 'BodyText') -> Paragraph:
        return Paragraph(escape(value).replace('\n', '<br/>'), styles[style])

    def page_number(canvas, doc):
        number = Paragraph(f'Halaman {doc.page}', footer)
        number.wrapOn(canvas, 490, 20)
        number.drawOn(canvas, 52, 30)

    story = [para('Dossier Temuan', 'Title'), para(data['seed_domain'], 'Heading1')]
    for key, label in (
        ('submission_id', 'Submission'), ('team', 'Tim'), ('category_claim', 'Kategori'),
        ('found_at', 'Waktu temuan'), ('contact', 'Kontak'),
    ):
        if key in data:
            story.append(para(f'{label}: {data[key]}'))
    for key, label in (('cluster_claim', 'Domain terkait'), ('tools_used', 'Alat'), ('ai_used', 'AI')):
        if key in data:
            story.append(para(f'{label}: {", ".join(data[key])}'))
    story.extend([para('Ringkasan', 'Heading2'), para(text_field(manifest, 'summary'))])
    claims = []
    for evidence in records(manifest, 'evidence'):
        group = [claim_details(claim) for claim in records(evidence, 'claims')]
        url = urlsplit(text_field(evidence, 'url'))
        if url.scheme not in {'http', 'https'} or not url.hostname or url.username is not None:
            raise ValueError('url: gunakan URL HTTP(S) tanpa kredensial')
        header = [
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
        story.extend([PageBreak(), KeepTogether(header), para(text_field(evidence, 'notes'))])
        claims.extend(group)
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
        claims = render_pdf(pdf, manifest, manifest_path.parent.resolve(), data)
        pages = pdf_claim_pages(pdf)
        for claim in claims:
            code = claim['item_code']
            if code not in pages:
                raise ValueError(f'{code}: penanda klaim tidak terbaca dalam PDF')
            claim['evidence_page'] = pages[code]
        data['claims'] = claims
        (staged / 'claims.json').write_text(
            json.dumps(data, ensure_ascii=False, indent=2) + '\n', encoding='utf-8',
        )
        count = audit_submission(staged)
        staged.rename(output)
    return count


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)
    build = commands.add_parser('build', help='buat dossier.pdf dan claims.json')
    build.add_argument('manifest', type=Path)
    build.add_argument('output', type=Path)
    audit = commands.add_parser('audit', help='cocokkan kode dan halaman paket Xenon')
    audit.add_argument('output', type=Path)
    args = parser.parse_args()
    try:
        if args.command == 'build':
            count = build_submission(args.manifest, args.output)
        else:
            count = audit_submission(args.output)
    except (TypeError, ValueError, OSError, LayoutError, PdfReadError) as error:
        parser.exit(1, f'Error: {error}\n')
    print(f'{count} klaim lolos pemeriksaan format dan rujukan halaman: {args.output}')
    return 0


if __name__ == '__main__':
    sys.exit(main())
