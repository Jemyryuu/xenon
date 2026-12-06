import json
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import probe

PNG_B64 = (
    'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8z8BQDwAEhQGA'
    'hKmMIQAAAABJRU5ErkJggg=='
)


class McpHandler(BaseHTTPRequestHandler):
    calls: list[tuple[str, dict]] = []
    require_token = ''

    def do_POST(self):
        length = int(self.headers.get('Content-Length') or 0)
        body = json.loads(self.rfile.read(length) or b'{}')
        if self.require_token:
            expected = f'Bearer {self.require_token}'
            if self.headers.get('Authorization') != expected:
                self._json(401, {'error': {'code': -32001, 'message': 'Unauthorized'}})
                return
        method = body.get('method')
        params = body.get('params') or {}
        if 'id' not in body or str(method).startswith('notifications/'):
            self._json(202, {})
            return
        result = {}
        if method == 'initialize':
            result = {'protocolVersion': '2025-03-26', 'capabilities': {},
                      'serverInfo': {'name': 'cinder-mcp-browser', 'version': '0.9.0'}}
        elif method == 'tools/call':
            name = str(params.get('name'))
            args = params.get('arguments') or {}
            self.calls.append((name, args))
            if name == 'browser_open':
                payload = {'tabId': 7, 'url': args.get('url'), 'title': 'Demo',
                           'textExcerpt': 'slot gacor maxwin'}
                content = [{'type': 'text', 'text': json.dumps(payload)}]
            elif name == 'browser_eval':
                payload = {'tabId': args.get('tabId'),
                           'result': '<html><body>slot gacor maxwin</body></html>'}
                content = [{'type': 'text', 'text': json.dumps(payload)}]
            elif name == 'browser_screenshot':
                content = [{'type': 'image', 'data': PNG_B64, 'mimeType': 'image/png'}]
            elif name == 'browser_close_tab':
                content = [{'type': 'text', 'text': json.dumps({'ok': True})}]
            else:
                content = [{'type': 'text', 'text': '{}'}]
            result = {'content': content, 'isError': False}
        self._json(200, {'jsonrpc': '2.0', 'id': body.get('id'), 'result': result},
                   session='sid-1')

    def _json(self, status, payload, session=''):
        data = json.dumps(payload).encode('utf-8') if payload else b''
        self.send_response(status)
        self.send_header('Content-Type', 'application/json')
        if session:
            self.send_header('Mcp-Session-Id', session)
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        if data:
            self.wfile.write(data)

    def log_message(self, *args):
        pass


class CinderTests(unittest.TestCase):
    server: ThreadingHTTPServer
    port: int
    thread: threading.Thread

    @classmethod
    def setUpClass(cls):
        cls.server = ThreadingHTTPServer(('127.0.0.1', 0), McpHandler)
        cls.port = cls.server.server_address[1]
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
        McpHandler.calls = []
        McpHandler.require_token = ''

    def client(self) -> probe.Cinder:
        return probe.Cinder(probe.Options(
            cinder_url=f'http://127.0.0.1:{self.port}/mcp', timeout=5,
        ))

    def test_render_exports_dom_and_screenshot_and_closes_tab(self):
        client = self.client()
        self.assertTrue(client.start())
        rendered = client.render('https://demo.test/', shot=self.root / 'page.jpg')
        self.assertIsNotNone(rendered)
        self.assertIn('slot gacor', rendered.html)
        self.assertIn('slot gacor', rendered.text)
        self.assertEqual(rendered.title, 'Demo')
        self.assertTrue((self.root / 'page.jpg').is_file())
        names = [name for name, _args in McpHandler.calls]
        self.assertEqual(names[0], 'browser_open')
        self.assertIn('browser_eval', names)
        self.assertIn('browser_screenshot', names)
        self.assertEqual(names[-1], 'browser_close_tab')

    def test_bearer_token_is_used_when_set(self):
        McpHandler.require_token = 'secret-token'
        self.assertFalse(self.client().start())
        authorized = probe.Cinder(probe.Options(
            cinder_url=f'http://127.0.0.1:{self.port}/mcp', cinder_token='secret-token',
            timeout=5,
        ))
        self.assertTrue(authorized.start())

    def test_unreachable_server_falls_back(self):
        client = probe.Cinder(probe.Options(cinder_url='http://127.0.0.1:1/mcp', timeout=1))
        self.assertFalse(client.start())

    def test_browser_uses_cinder_when_configured(self):
        options = probe.Options(cinder_url=f'http://127.0.0.1:{self.port}/mcp', timeout=5)
        browser = probe.Browser(options)
        browser.start()
        self.addCleanup(browser.stop)
        self.assertIsNotNone(browser.cinder)
        rendered = browser.render('https://demo.test/', shot=self.root / 'browser.jpg')
        self.assertIsNotNone(rendered)
        self.assertIn('slot gacor', rendered.html)


if __name__ == '__main__':
    unittest.main()
