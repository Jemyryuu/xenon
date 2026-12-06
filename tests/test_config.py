import os
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest import mock

import config


class NetraHandler(BaseHTTPRequestHandler):
    attempts = 0
    failures = 1
    fail_status = 503

    def do_POST(self):
        length = int(self.headers.get('Content-Length') or 0)
        self.rfile.read(length)
        NetraHandler.attempts += 1
        if NetraHandler.attempts <= NetraHandler.failures:
            body = b'{"error":"no capacity became free before the queue timeout"}'
            status = NetraHandler.fail_status
        else:
            body = b'{"choices":[{"message":{"content":"analisis ok"}}]}'
            status = 200
        self.send_response(status)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


class ConfigTests(unittest.TestCase):
    def setUp(self):
        workspace = tempfile.TemporaryDirectory()
        self.addCleanup(workspace.cleanup)
        self.root = Path(workspace.name)

    def test_load_env_parses_and_keeps_existing_values(self):
        env = self.root / '.env'
        env.write_text(
            '# komentar\nNETRA_API_KEY="abc123"\nSHODAN_API_KEY=xyz\n',
            encoding='utf-8',
        )
        with mock.patch.dict(os.environ, {'SHODAN_API_KEY': 'existing'}, clear=False):
            loaded = config.load_env((env,))
            self.assertEqual(loaded, [str(env)])
            self.assertEqual(os.environ['NETRA_API_KEY'], 'abc123')
            self.assertEqual(os.environ['SHODAN_API_KEY'], 'existing')

    def test_status_lines_never_print_key_values(self):
        with mock.patch.dict(os.environ, {'NETRA_API_KEY': 'rahasia-sekali'}, clear=False):
            text = '\n'.join(config.status_lines())
        self.assertIn('NETRA_API_KEY', text)
        self.assertNotIn('rahasia-sekali', text)

    def test_smtp_example_has_expected_fields(self):
        example = config.smtp_example()
        self.assertEqual(example['port'], '587')
        self.assertIn('host', example)
        self.assertIn('from', example)

    def _server(self):
        server = ThreadingHTTPServer(('127.0.0.1', 0), NetraHandler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(server.shutdown)
        self.addCleanup(server.server_close)
        return f'http://127.0.0.1:{server.server_address[1]}/v1/chat/completions'

    def test_netra_retries_capacity_errors(self):
        NetraHandler.attempts = 0
        NetraHandler.failures = 2
        NetraHandler.fail_status = 503
        url = self._server()
        with mock.patch.dict(os.environ, {'NETRA_API_KEY': 'k', 'NETRA_API_URL': url}):
            text = config.netra_chat('halo', retries=3, retry_wait=0.01)
        self.assertEqual(text, 'analisis ok')
        self.assertEqual(NetraHandler.attempts, 3)

    def test_netra_does_not_retry_auth_errors(self):
        NetraHandler.attempts = 0
        NetraHandler.failures = 99
        NetraHandler.fail_status = 401
        url = self._server()
        with mock.patch.dict(os.environ, {'NETRA_API_KEY': 'k', 'NETRA_API_URL': url}):
            with self.assertRaises(ValueError):
                config.netra_chat('halo', retries=3, retry_wait=0.01)
        self.assertEqual(NetraHandler.attempts, 1)
