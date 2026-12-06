import json
import unittest

import probe


class ProbeUnitTests(unittest.TestCase):
    def test_murmur3_known_vectors(self):
        self.assertEqual(probe.murmur3_32(b''), 0)
        self.assertEqual(probe.murmur3_32(b'hello'), 613153351)
        self.assertEqual(probe.murmur3_32(b'foo'), 4138058784)

    def test_payments_survive_column_breaks(self):
        text = (
            'BCA\n7390118842\na.n. PT Demo Jaya\nDeposit\n'
            'DANA 0812-8899-1122 a.n. DEMO\nVA 3901 0812 8899 1122\n'
            'QRIS NMID ID2024339812001'
        )
        found = {(item['instrument'], item['detail'], item['holder'])
                 for item in probe.collect_payments(text, 'https://example.test/')}
        self.assertIn(('Bank BCA', '7390118842', 'PT Demo Jaya'), found)
        self.assertIn(('E-wallet DANA', '0812-8899-1122', 'DEMO'), found)
        self.assertIn(('QRIS', 'ID2024339812001', ''), found)
        self.assertIn(('Virtual account (prefix BCA)', '3901 0812 8899 1122', ''), found)

    def test_payment_holder_stops_at_next_instrument(self):
        text = 'Bank BRI 0021 01 004455 30 1 a.n. PT Contoh Deposit via DANA 081288991122 a.n. X'
        found = probe.collect_payments(text, 'https://example.test/')
        self.assertEqual(found[0]['holder'], 'PT Contoh')

    def test_registrable_handles_indonesian_suffixes(self):
        self.assertEqual(probe.registrable('login.slot123.co.id'), 'slot123.co.id')
        self.assertEqual(probe.registrable('a.b.slot123.xyz'), 'slot123.xyz')
        self.assertEqual(probe.registrable('127.0.0.2'), '127.0.0.2')

    def test_normalize_strips_scheme_www_and_path(self):
        self.assertEqual(probe.normalize('HTTPS://WWW.Contoh.xyz/path?q=1'), 'contoh.xyz')
        self.assertEqual(probe.normalize('contoh.xyz:8080/'), 'contoh.xyz')
        with self.assertRaises(ValueError):
            probe.normalize('localhost')

    def test_deep_signatures(self):
        self.assertTrue(probe._signature('env', b'APP=1\nDB_HOST=2\n', 'text/plain'))
        self.assertFalse(probe._signature('env', b'<html>404</html>', 'text/html'))
        self.assertTrue(probe._signature('git-head', b'ref: refs/heads/main\n', 'text/plain'))
        self.assertTrue(probe._signature('git-config', b'[core]\nrepositoryformatversion = 0\n', 'text/plain'))
        self.assertTrue(probe._signature('dirlist', b'<title>Index of /files</title>', 'text/html'))
        self.assertTrue(probe._signature(
            'sourcemap', b'{"version":3,"sources":[],"mappings":""}', 'application/json'))
        self.assertTrue(probe._signature('log', b'[2026-12-05 10:00:00] local.ERROR boom\n', 'text/plain'))
        self.assertTrue(probe._signature('sql', b'-- MySQL dump 10\n', 'application/sql'))
        self.assertFalse(probe._signature('sql', b'<html>404</html>', 'text/html'))

    def test_legal_inconsistency_rules(self):
        anchors = [('https://example.test/pagcor', 'PAGCOR'), ('https://mga.org.mt', 'MGA')]
        text = 'Situs berlisensi PAGCOR dan MGA. Pemilik: PT Contoh Digital.'
        findings = probe.collect_legal(text, anchors, ['PT Lain Sejahtera'])
        self.assertIn('PAGCOR', findings.licenses)
        self.assertTrue(any('tanpa nomor' in note for note in findings.inconsistencies))
        self.assertTrue(any('bukan domain resmi' in note for note in findings.inconsistencies))
        self.assertTrue(any('badan hukum pembayaran' in note for note in findings.inconsistencies))

    def test_legal_license_number_clears_first_rule(self):
        text = 'Berlisensi MGA dengan nomor MGA/B2C/123/2024. Operator PT Contoh Digital.'
        anchors = [('https://mga.org.mt/license', 'MGA')]
        findings = probe.collect_legal(text, anchors, [''])
        self.assertIn('MGA/B2C/123/2024', findings.numbers)
        self.assertFalse(any('tanpa nomor' in note for note in findings.inconsistencies))

    def test_guess_kind(self):
        self.assertEqual(probe.guess_kind('/uploads/'), 'dirlist')
        self.assertEqual(probe.guess_kind('/.env.production'), 'env')
        self.assertEqual(probe.guess_kind('/backup.tar.gz'), 'sql')
        self.assertEqual(probe.guess_kind('/debug.log'), 'log')
        self.assertEqual(probe.guess_kind('/static/js/main.js.map'), 'sourcemap')
        self.assertEqual(probe.guess_kind('/phpmyadmin/'), 'pma')
        self.assertEqual(probe.guess_kind('/.git/config'), 'git-text')
        self.assertIsNone(probe.guess_kind('/about'))

    def test_sql_summary_counts_rows(self):
        text = ('CREATE TABLE users (id INT);\nCREATE TABLE bets (id INT);\n'
                'INSERT INTO users VALUES (1);\nINSERT INTO users VALUES (2);\n'
                'INSERT INTO bets VALUES (1);')
        tables, counts = probe.sql_summary(text)
        self.assertEqual(tables, ['users', 'bets'])
        self.assertEqual(counts['users'], 2)
        self.assertEqual(counts['bets'], 1)

    def test_sourcemap_sources(self):
        payload = json.dumps({
            'version': 3, 'sources': ['a.js', 'b.js'],
            'sourcesContent': ['one', 'two'], 'mappings': '',
        })
        self.assertEqual(probe.sourcemap_sources(payload), [('a.js', 'one'), ('b.js', 'two')])
        self.assertEqual(probe.sourcemap_sources('{'), [])
        self.assertEqual(
            probe.sourcemap_sources(json.dumps({'sources': ['a'], 'sourcesContent': [None]})), [],
        )

    def test_crt_names_filters_and_dedupes(self):
        payload = json.dumps([
            {'name_value': 'a.slot123.xyz\n*.slot123.xyz'},
            {'name_value': 'b.slot123.xyz'},
            {'name_value': 'other.tld'},
            {'name_value': 'slot123.xyz'},
        ])
        self.assertEqual(probe.crt_names(payload, 'slot123.xyz'),
                         ['a.slot123.xyz', 'b.slot123.xyz'])

    def test_tracker_values_compare_ids_not_types(self):
        left = {'google': ['G-AAA111']}
        right = {'google': ['G-AAA111']}
        other = {'google': ['GTM-BBB222']}
        self.assertTrue(probe._tracker_values(left) & probe._tracker_values(right))
        self.assertFalse(probe._tracker_values(left) & probe._tracker_values(other))
