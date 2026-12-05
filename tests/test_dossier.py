import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from PIL import Image
from pypdf import PdfReader

CLI = Path(__file__).resolve().parents[1] / 'xenon.py'


class DossierTests(unittest.TestCase):
    def setUp(self):
        workspace = tempfile.TemporaryDirectory()
        self.addCleanup(workspace.cleanup)
        self.root = Path(workspace.name)
        self.manifest = self.root / 'manifest.json'
        self.output = self.root / 'submission'
        self.data = {
            'submission_id': 'SUB-TEST',
            'team': 'Xenon',
            'seed_domain': 'example.com',
            'category_claim': 'tidak_yakin',
            'found_at': '2026-12-05T14:20:00+07:00',
            'summary': 'Contoh ulasan halaman publik.',
            'ai_used': ['DeepSeek Uncensored via Netra'],
            'evidence': [
                {
                    'title': 'Halaman utama',
                    'url': 'https://example.com/',
                    'captured_at': '2026-12-05T14:21:00+07:00',
                    'notes': 'Halaman utama tercatat aktif.',
                    'claims': [{'item_code': 'EVID_ACTIVE'}],
                },
                {
                    'title': 'Konfirmasi laporan',
                    'url': 'https://example.com/report',
                    'captured_at': '2026-12-05T14:22:00+07:00',
                    'notes': 'Konfirmasi tiket tercatat.',
                    'claims': [{'item_code': 'ACT_TICKET', 'ref_id': 'TEST-1'}],
                },
            ],
        }

    def cli(self, *args):
        return subprocess.run(
            [sys.executable, str(CLI), *map(str, args)],
            capture_output=True,
            check=False,
            text=True,
            cwd=self.root,
        )

    def build(self):
        self.manifest.write_text(json.dumps(self.data), encoding='utf-8')
        return self.cli('build', self.manifest, self.output)

    def test_build_derives_claim_pages_from_rendered_pdf(self):
        self.data['evidence'][0]['notes'] *= 300
        result = self.build()
        self.assertEqual(result.returncode, 0, result.stderr)
        claims = json.loads((self.output / 'claims.json').read_text(encoding='utf-8'))
        pdf = PdfReader(self.output / 'dossier.pdf')
        self.assertEqual(claims['claims'][0]['evidence_page'], 2)
        ticket = claims['claims'][1]
        self.assertGreater(ticket['evidence_page'], 3)
        self.assertEqual(ticket['ref_id'], 'TEST-1')
        self.assertIn('ACT_TICKET', pdf.pages[ticket['evidence_page'] - 1].extract_text())

    def test_audit_rejects_pointer_to_wrong_evidence_page(self):
        result = self.build()
        self.assertEqual(result.returncode, 0, result.stderr)
        path = self.output / 'claims.json'
        claims = json.loads(path.read_text(encoding='utf-8'))
        claims['claims'][1]['evidence_page'] = 2
        path.write_text(json.dumps(claims), encoding='utf-8')
        result = self.cli('audit', self.output)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('ACT_TICKET', result.stderr)

    def test_basic_claim_page_has_its_screenshot(self):
        screenshot = self.root / 'screenshot.png'
        Image.new('RGB', (800, 1100), 'white').save(screenshot)
        self.data['evidence'][0].update(
            claims=[{'item_code': 'EVID_BASIC'}],
            screenshot=screenshot.name,
            notes='Bukti halaman aktif. ' * 400,
        )
        result = self.build()
        self.assertEqual(result.returncode, 0, result.stderr)
        claims = json.loads((self.output / 'claims.json').read_text(encoding='utf-8'))
        with (self.output / 'dossier.pdf').open('rb') as stream:
            page = PdfReader(stream).pages[claims['claims'][0]['evidence_page'] - 1]
            self.assertEqual(len(page.images), 1)

    def test_failed_build_leaves_no_partial_submission(self):
        del self.data['evidence'][1]['claims'][0]['ref_id']
        result = self.build()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('ref_id', result.stderr)
        self.assertFalse(self.output.exists())
