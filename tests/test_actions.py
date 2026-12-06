import json
import os
import tempfile
import unittest
from email import policy
from email.parser import BytesParser
from pathlib import Path
from unittest import mock

import actions
import xenon

FOUND_AT = '2026-12-06T09:00:00+07:00'
CAPTURED = '2026-12-06T09:01:00+07:00'


def fixture() -> dict:
    return {
        'submission_id': 'SUB-ACT',
        'team': 'Xenon',
        'seed_domain': 'demo.test',
        'category_claim': 'judol',
        'found_at': FOUND_AT,
        'summary': 'Situs demo untuk uji laporan.',
        'tools_used': ['Xenon probe'],
        'ai_used': ['DeepSeek Uncensored via Netra'],
        'cluster_claim': ['demo-mirror.test'],
        'evidence': [
            {
                'title': 'Bukti situs aktif saat diperiksa',
                'url': 'https://demo.test/',
                'captured_at': CAPTURED,
                'notes': 'Aktif.',
                'fields': [['Status', '200'], ['Email abuse', 'abuse@demo.test']],
                'claims': [{'item_code': 'EVID_ACTIVE'}],
            },
            {
                'title': 'Instrumen pembayaran',
                'url': 'https://demo.test/deposit',
                'captured_at': CAPTURED,
                'notes': 'Terpampang publik.',
                'fields': [
                    ['Instrumen 1', 'Bank BCA'], ['Nomor 1', '7390118842'],
                    ['Atas nama 1', 'PT Demo Jaya'],
                ],
                'claims': [{'item_code': 'PAY_BANK'}],
            },
            {
                'title': 'Akses lebih dalam: DEEP_ENV',
                'url': 'https://demo.test/',
                'captured_at': CAPTURED,
                'notes': 'Terbuka.',
                'fields': [['Path 1', '/.env']],
                'quote': 'DB_PASSWORD=rahasia',
                'claims': [{'item_code': 'DEEP_ENV'}],
            },
            {
                'title': 'Klaster operator',
                'url': 'https://demo.test/',
                'captured_at': CAPTURED,
                'notes': 'Sepuluh domain.',
                'fields': [['Domain 1', 'demo-mirror.test']],
                'claims': [
                    {'item_code': 'KLASTER_3'},
                    {'item_code': 'KLASTER_10'},
                    {'item_code': 'KLASTER_DOSSIER'},
                ],
            },
        ],
    }


class ActionTests(unittest.TestCase):
    def setUp(self):
        workspace = tempfile.TemporaryDirectory()
        self.addCleanup(workspace.cleanup)
        self.root = Path(workspace.name)
        self.manifest_path = self.root / 'manifest.json'
        self.manifest_path.write_text(json.dumps(fixture()), encoding='utf-8')

    def test_draft_report_contains_evidence_and_payments(self):
        outcome = actions.report(
            self.manifest_path, self.root / 'reports', ['registrar'], [],
            False, None, '', 'ketua@demo.test', [], None,
        )
        self.assertIn(str(self.root / 'reports' / 'registrar.txt'), outcome['drafts'])
        body = (self.root / 'reports' / 'registrar.txt').read_text(encoding='utf-8')
        self.assertIn('demo.test', body)
        self.assertIn('7390118842', body)
        self.assertIn('DEEP_ENV', body)
        self.assertIn('demo-mirror.test', body)

    def test_report_records_ticket_and_builds_auditable_package(self):
        outcome = actions.report(
            self.manifest_path, self.root / 'reports', ['registrar'], [],
            False, None, '', '', ['ACT_TICKET=HS-2291-XYZ'], None,
        )
        self.assertTrue(outcome['drafts'])
        manifest = json.loads(self.manifest_path.read_text(encoding='utf-8'))
        codes = {claim['item_code']
                 for item in manifest['evidence'] for claim in item.get('claims', [])}
        self.assertIn('ACT_TICKET', codes)
        ticket = [claim for item in manifest['evidence'] for claim in item.get('claims', [])
                  if claim['item_code'] == 'ACT_TICKET'][0]
        self.assertEqual(ticket['ref_id'], 'HS-2291-XYZ')
        output = self.root / 'submission'
        count = xenon.build_submission(self.manifest_path, output)
        self.assertGreaterEqual(count, 6)
        xenon.audit_submission(output)

    def test_record_claim_requires_ticket_and_blocks_duplicates(self):
        with self.assertRaises(ValueError):
            actions.record_claim(self.manifest_path, 'ACT_TICKET', '', 'x', 'https://demo.test/')
        actions.record_claim(self.manifest_path, 'ACT_ADUAN', 'AD-1', 'aduan', 'https://aduankonten.id/')
        with self.assertRaises(ValueError):
            actions.record_claim(self.manifest_path, 'ACT_ADUAN', 'AD-2', 'lagi', 'https://aduankonten.id/')
        with self.assertRaises(ValueError):
            actions.record_claim(self.manifest_path, 'DEEP_ENV', '', 'bukan aksi', 'https://demo.test/')

    def test_status_claims_rules(self):
        self.assertEqual(
            actions.status_claims({'ACT_TICKET'}, True, False, False),
            ['ACT_NXDOMAIN', 'ACT_MULTIRAIL'],
        )
        existing = {'ACT_TICKET', 'KLASTER_10', 'KLASTER_DOSSIER', 'PAY_BANK'}
        self.assertEqual(
            actions.status_claims(existing, False, False, True),
            ['ACT_BLOCK', 'ACT_MULTIRAIL', 'ACT_FULL'],
        )
        self.assertEqual(actions.status_claims(existing, False, False, False), [])

    def test_send_package_writes_eml_with_both_attachments(self):
        output = self.root / 'submission'
        xenon.build_submission(self.manifest_path, output)
        eml = self.root / 'mail.eml'
        with mock.patch.dict(os.environ, {'XENON_SMTP_HOST': ''}):
            outcome = actions.send_package(
                output, ['panitia@example.test'], None, 'ketua@demo.test', '', 'catatan',
                False, eml,
            )
        self.assertTrue(eml.is_file())
        message = BytesParser(policy=policy.default).parsebytes(eml.read_bytes())
        filenames = [part.get_filename() for part in message.walk() if part.get_filename()]
        self.assertIn('dossier.pdf', filenames)
        self.assertIn('claims.json', filenames)
        self.assertIn('demo.test', message['Subject'])
        self.assertEqual(outcome['sent'], [])

    def test_send_package_zip_attaches_single_archive(self):
        output = self.root / 'submission'
        xenon.build_submission(self.manifest_path, output)
        eml = self.root / 'mail-zip.eml'
        with mock.patch.dict(os.environ, {'XENON_SMTP_HOST': ''}):
            actions.send_package(
                output, ['panitia@example.test'], None, 'ketua@demo.test', '', '',
                True, eml,
            )
        message = BytesParser(policy=policy.default).parsebytes(eml.read_bytes())
        filenames = [part.get_filename() for part in message.walk() if part.get_filename()]
        self.assertEqual(len(filenames), 1)
        self.assertTrue(filenames[0].endswith('.zip'))
        self.assertIn('SUB-ACT', filenames[0])

    def test_detect_block_markers(self):
        self.assertTrue(actions.detect_block('<h1>Situs ini diblokir</h1>', 'https://demo.test/'))
        self.assertTrue(actions.detect_block('', 'https://internetpositif.id/block'))
        self.assertFalse(actions.detect_block('<h1>Selamat datang</h1>', 'https://demo.test/'))

    def test_analyze_writes_ai_report_and_records_model(self):
        output = self.root / 'submission'
        with mock.patch('config.netra_chat', return_value='Analisis demo.'):
            text = actions.analyze(self.root, 'deepseek/test-model', 10, output)
        self.assertEqual(text, 'Analisis demo.')
        self.assertTrue((self.root / 'raw' / 'ai-analysis.md').is_file())
        manifest = json.loads(self.manifest_path.read_text(encoding='utf-8'))
        self.assertTrue(any('deepseek/test-model' in value for value in manifest['ai_used']))
        xenon.audit_submission(output)
