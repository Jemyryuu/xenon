import json
import subprocess
import sys
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from pypdf import PdfReader

import probe as probe_module

CLI = Path(__file__).resolve().parents[1] / 'xenon.py'
FAVICON = b'\x00\x00\x01\x00\x01\x00\x10\x10\x00\x00\x01\x00\x20\x00\x68\x00\x00\x00'
HOME = """<!doctype html>
<html><head>
<title>Slot Gacor Demo</title>
<meta name="generator" content="WordPress 6.4">
<link rel="icon" href="/favicon.ico">
</head><body>
<h1>Slot Gacor Demo</h1>
<nav><a href="/">Daftar</a> <a href="/login">Login</a></nav>
<p>Slot gacor hari ini, RTP tinggi, maxwin, scatter, jackpot, togel dan pasaran
lengkap. Bonus deposit, withdraw cepat, minimal deposit rendah.</p>
<p>Bank BCA 7390118842 a.n. PT Demo Jaya</p>
<p>E-wallet DANA 081288991122 a.n. DEMO</p>
<p>QRIS NMID ID2024339812001</p>
<p>Virtual Account VA 3901081288991122</p>
<a href="/deposit">Deposit</a> <a href="/syarat">Syarat &amp; Ketentuan 18+</a>
<a href="https://play.google.com/store/apps/details?id=com.demo">APK</a>
<a href="{mirror_a}">Link Alternatif 1</a>
<a href="{mirror_b}">Link Alternatif 2</a>
<a href="{mirror_c}">Link Alternatif 3</a>
<script src="/js/app.js"></script>
<script async src="https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js?client=ca-pub-1234567890123456"></script>
<script>gtag('config','G-ABC123XY'); gtag('config','GTM-ABC1234'); fbq('init','1234567890');</script>
</body></html>"""
MIRROR = """<!doctype html>
<html><head><title>Slot Gacor Demo</title><link rel="icon" href="/favicon.ico"></head>
<body><h1>Slot Gacor Demo</h1><p>slot gacor rtp maxwin</p>
<script>gtag('config','G-ABC123XY');</script></body></html>"""
DEPOSIT = """<!doctype html>
<html><head><title>Deposit</title></head><body>
<p>Deposit Bank BCA 7390118842 a.n. PT Demo Jaya</p>
<p>DANA 081288991122</p><p>QRIS NMID ID2024339812001</p>
</body></html>"""
ROUTES = {
    '/favicon.ico': (FAVICON, 'image/x-icon'),
    '/deposit': (DEPOSIT.encode(), 'text/html; charset=utf-8'),
    '/syarat': (b'<html><body>Syarat dan ketentuan, kebijakan privasi, 18+</body></html>', 'text/html'),
    '/js/app.js': (b'console.log(1)', 'application/javascript'),
    '/js/app.js.map': (b'{"version":3,"sources":["app.js"],"mappings":"AAAA"}', 'application/json'),
    '/.env': (b'APP_NAME=Demo\nDB_PASSWORD=rahasia\n', 'text/plain'),
    '/.git/HEAD': (b'ref: refs/heads/main\n', 'text/plain'),
    '/.git/config': (b'[core]\nrepositoryformatversion = 0\n', 'text/plain'),
    '/uploads/': (b'<html><head><title>Index of /uploads</title></head><body>Parent Directory</body></html>', 'text/html'),
    '/backup.sql': (b'-- MySQL dump 10.13\nINSERT INTO users VALUES (1, \'demo\');\n', 'application/sql'),
    '/js': (b'<html><head><title>JS Only</title></head><body><script>'
            b'document.body.insertAdjacentHTML("beforeend","<p>slot gacor js</p>")'
            b'</script></body></html>', 'text/html; charset=utf-8'),
}


class Handler(BaseHTTPRequestHandler):
    routes = dict(ROUTES)
    writable: dict[str, bytes] = {}

    def _respond(self, status, body=b'', ctype='text/plain', headers=()):
        self.send_response(status)
        self.send_header('Content-Type', ctype)
        for key, value in headers:
            self.send_header(key, value)
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        if body:
            self.wfile.write(body)

    def do_OPTIONS(self):
        self._respond(200, headers=[('Allow', 'GET, HEAD, OPTIONS, PUT, DELETE')])

    def do_PUT(self):
        length = int(self.headers.get('Content-Length') or 0)
        self.writable[self.path] = self.rfile.read(length)
        self._respond(201)

    def do_DELETE(self):
        existed = self.writable.pop(self.path, None)
        self._respond(204 if existed is not None else 404)

    def do_GET(self):
        if self.path in self.writable:
            self._respond(200, self.writable[self.path])
            return
        body, ctype = self.routes.get(self.path, (b'not found', 'text/plain'))
        self._respond(200 if self.path in self.routes else 404, body, ctype)

    def log_message(self, *args):
        pass


class ProbeTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server = ThreadingHTTPServer(('0.0.0.0', 0), Handler)
        cls.port = cls.server.server_address[1]
        routes = dict(ROUTES)
        routes['/'] = (HOME.format(
            mirror_a=f'http://127.0.0.2:{cls.port}/mirror-a',
            mirror_b=f'http://127.0.0.3:{cls.port}/mirror-b',
            mirror_c=f'http://127.0.0.4:{cls.port}/mirror-c',
        ).encode(), 'text/html; charset=utf-8')
        for name in ('a', 'b', 'c'):
            routes[f'/mirror-{name}'] = (MIRROR.encode(), 'text/html; charset=utf-8')
        Handler.routes = routes
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.server.server_close()

    def setUp(self):
        workspace = tempfile.TemporaryDirectory()
        self.addCleanup(workspace.cleanup)
        self.root = Path(workspace.name)
        Handler.writable.clear()

    def probe(self, *extra):
        return subprocess.run(
            [
                sys.executable, str(CLI), 'probe', 'demo.example', 'probe',
                '--base-url', f'http://127.0.0.1:{self.port}/',
                '--no-enrich', '--no-screenshot', '--no-browser', '--timeout', '5',
                '--max-mirrors', '4', '--ai-used', 'DeepSeek Uncensored via Netra',
                *extra,
            ],
            capture_output=True, check=False, text=True, cwd=self.root,
        )

    def test_probe_collects_payments_deep_access_and_cluster(self):
        result = self.probe()
        self.assertEqual(result.returncode, 0, result.stderr)
        manifest = json.loads((self.root / 'probe' / 'manifest.json').read_text(encoding='utf-8'))
        codes = {
            claim['item_code']
            for evidence in manifest['evidence'] for claim in evidence.get('claims', [])
        }
        expected = {
            'EVID_ACTIVE', 'EVID_FINGERPRINT', 'EVID_KEYWORD',
            'LINK_ALT', 'KLASTER_SIG1', 'KLASTER_SIG2', 'KLASTER_3',
            'PAY_BANK', 'PAY_EWALLET', 'PAY_QRIS', 'PAY_VA',
            'ADS_NETWORK', 'ADS_AUDIT', 'ADS_STORE', 'LEGAL_CLAIM',
            'DEEP_ENV', 'DEEP_GIT', 'DEEP_DIRLIST', 'DEEP_SQL', 'DEEP_DATA',
            'DEEP_SOURCEMAP',
        }
        self.assertTrue(expected <= codes, sorted(expected - codes))
        self.assertNotIn('EVID_BASIC', codes)
        self.assertNotIn('DEEP_WRITE', codes, 'DEEP_WRITE harus opt-in')
        self.assertEqual(manifest['category_claim'], 'judol')
        self.assertEqual(len(manifest['cluster_claim']), 3)
        self.assertIn('DB_PASSWORD=rahasia', (self.root / 'probe' / 'raw' / 'deep-env').read_text(encoding='utf-8'))

        audit = subprocess.run(
            [sys.executable, str(CLI), 'audit', 'probe/submission'],
            capture_output=True, check=False, text=True, cwd=self.root,
        )
        self.assertEqual(audit.returncode, 0, audit.stderr)
        claims = json.loads((self.root / 'probe' / 'submission' / 'claims.json').read_text(encoding='utf-8'))
        pages = {claim['item_code']: claim['evidence_page'] for claim in claims['claims']}
        with (self.root / 'probe' / 'submission' / 'dossier.pdf').open('rb') as stream:
            pdf = PdfReader(stream)
            env_page = pdf.pages[pages['DEEP_ENV'] - 1].extract_text()
            pay_page = pdf.pages[pages['PAY_BANK'] - 1].extract_text()
        self.assertIn('DB_PASSWORD=rahasia', env_page)
        self.assertIn('7390118842', pay_page)

    def test_probe_refuses_existing_output(self):
        (self.root / 'probe').mkdir()
        result = self.probe()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('sudah ada', result.stderr)

    def test_write_test_records_and_restores_original_state(self):
        result = self.probe('--write')
        self.assertEqual(result.returncode, 0, result.stderr)
        manifest = json.loads((self.root / 'probe' / 'manifest.json').read_text(encoding='utf-8'))
        codes = {
            claim['item_code']
            for evidence in manifest['evidence'] for claim in evidence.get('claims', [])
        }
        self.assertIn('DEEP_WRITE', codes)
        self.assertFalse(Handler.writable, 'berkas uji harus terhapus')
        claims = json.loads((self.root / 'probe' / 'submission' / 'claims.json').read_text(encoding='utf-8'))
        pages = {claim['item_code']: claim['evidence_page'] for claim in claims['claims']}
        with (self.root / 'probe' / 'submission' / 'dossier.pdf').open('rb') as stream:
            page = PdfReader(stream).pages[pages['DEEP_WRITE'] - 1].extract_text()
        self.assertIn('GET setelah DELETE', page)
        self.assertIn('kondisi awal pulih', page)

    @unittest.skipUnless(probe_module.playwright_available(), 'playwright tidak tersedia')
    def test_browser_renders_javascript_and_mobile_screenshot(self):
        options = probe_module.Options(timeout=15, mobile=True, wait_ms=300)
        browser = probe_module.Browser(options)
        browser.start()
        self.addCleanup(browser.stop)
        if not browser.available:
            self.skipTest('browser headless tidak tersedia')
        shot = self.root / 'mobile.jpg'
        rendered = browser.render(f'http://127.0.0.1:{self.port}/js', shot=shot)
        self.assertIsNotNone(rendered)
        self.assertIn('slot gacor js', rendered.text)
        self.assertEqual(rendered.title, 'JS Only')
        self.assertTrue(shot.is_file() and shot.stat().st_size > 0)
