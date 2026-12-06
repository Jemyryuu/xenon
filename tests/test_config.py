import os
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import config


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
