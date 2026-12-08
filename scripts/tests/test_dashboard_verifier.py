# SPDX-License-Identifier: Apache-2.0
"""Verify selector escaping and the instant/range API distinction without network access."""
import importlib.util
import pathlib
import tempfile
import contextlib
import io
import unittest
import urllib.parse

PATH = pathlib.Path(__file__).resolve().parents[1] / 'verify_dashboards.py'
SPEC = importlib.util.spec_from_file_location('dashboard_verifier', PATH)
VERIFIER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(VERIFIER)


class DashboardVerifierTest(unittest.TestCase):
    def test_literal_selector_and_query_mode_survive_url_encoding(self):
        expr = VERIFIER.substitute('rate(x{host=~"$host",container=~"$container"}[$__rate_interval])',
                                   'node.example', 'scarab+test')
        self.assertEqual(expr, 'rate(x{host=~"node\\\\.example",container=~"scarab\\\\+test"}[5m])')
        panel = {'datasource': {'type': 'prometheus'}}
        requests = VERIFIER.requests_for_target(panel, {'instant': True, 'range': True}, expr,
                                               'http://prom', 'http://loki', 1000, 300, selected_window='1h')
        self.assertEqual([r['mode'] for r in requests], ['instant', 'range'])
        instant, ranged = [urllib.parse.urlsplit(r['url']) for r in requests]
        self.assertEqual(instant.path, '/api/v1/query')
        self.assertEqual(ranged.path, '/api/v1/query_range')
        self.assertEqual(urllib.parse.parse_qs(instant.query)['query'], [expr])
        self.assertNotIn('start', urllib.parse.parse_qs(instant.query))
        self.assertEqual(urllib.parse.parse_qs(ranged.query)['start'], ['700.000'])
        loki = VERIFIER.requests_for_target({'datasource': {'type': 'loki'}},
            {'queryType': 'instant'}, '{host="test"}', 'http://prom', 'http://loki', 1000, 300, selected_window='1h')[0]
        self.assertEqual(urllib.parse.urlsplit(loki['url']).path, '/loki/api/v1/query')
        self.assertEqual(urllib.parse.parse_qs(urllib.parse.urlsplit(loki['url']).query)['time'], ['1000000000000'])

    def test_unknown_variables_and_datasources_are_errors(self):
        with self.assertRaisesRegex(ValueError, 'unresolved'):
            VERIFIER.substitute('$new_dimension', 'host', 'container')
        with self.assertRaisesRegex(ValueError, 'unsupported datasource'):
            VERIFIER.requests_for_target({'datasource': {'type': 'other'}}, {}, 'expr',
                                        'http://prom', 'http://loki', 1000, 300, selected_window='1h')
        for url in ['file:///etc/passwd', 'http://host/path?query=x', 'https://user:secret@host']:
            with self.assertRaises(ValueError):
                VERIFIER.base_url(url)

    def test_loki_cannot_use_the_prometheus_rate_interval(self):
        with self.assertRaisesRegex(ValueError, 'unresolved'):
            VERIFIER.substitute('$__rate_interval', 'host', 'container', datasource='loki')
        self.assertEqual(VERIFIER.substitute('$__auto', 'host', 'container', datasource='loki'), '$__auto')

    def test_loki_auto_uses_request_step_or_full_instant_span(self):
        panel = {'datasource': {'type': 'loki', 'uid': 'loki'}}
        for mode, expected in [('range', '30s'), ('instant', '1h')]:
            request, = VERIFIER.requests_for_target(panel, {'queryType': mode}, 'count_over_time({a="b"}[$__auto])',
                                                    'http://prom', 'http://loki', 10000, 7200, selected_window='1h')
            query = urllib.parse.parse_qs(urllib.parse.urlsplit(request['url']).query)
            self.assertEqual(query['query'], [request['expression']])
            self.assertIn('[' + expected + ']', request['expression'])
            if mode == 'range':
                self.assertEqual(query['step'], [expected])

    def test_mixed_and_nonmixed_datasource_routing(self):
        target = {'datasource': {'uid': 'loki', 'type': 'loki'}}
        for parent in [{'type': 'prometheus'}, {'uid': 'different-loki', 'type': 'loki'}]:
            with self.assertRaisesRegex(ValueError, 'conflicts'):
                VERIFIER.effective_source({'datasource': parent}, target)
        for uid in ['absent-loki', 'prometheus']:
            source = {'datasource': {'uid': uid, 'type': 'loki'}}
            with self.assertRaisesRegex(ValueError, 'unprovisioned'):
                VERIFIER.requests_for_target(source, source, 'expr', 'http://prom', 'http://loki', 1000, 300, selected_window='1h')
        with self.assertRaisesRegex(ValueError, 'unsupported Loki macro'):
            VERIFIER.substitute('${__auto}', 'h', 'c', datasource='loki')
        expr = VERIFIER.substitute('$__range $__auto', 'h', 'c', datasource='loki')
        instant, = VERIFIER.requests_for_target({'datasource': {'uid':'loki'}}, {'queryType':'instant'},
                                                expr, 'http://prom', 'http://loki', 1000, 300, selected_window='1h')
        self.assertEqual(instant['expression'], '1h 1h')
        prom_expr = VERIFIER.substitute('$__range', 'h', 'c', datasource='prometheus')
        prom, = VERIFIER.requests_for_target({'datasource': {'uid': 'prometheus'}}, {'instant': True},
                                             prom_expr, 'http://prom', 'http://loki', 1000, 300, selected_window='1h')
        self.assertEqual(prom['expression'], instant['expression'].split()[0])
        mixed = {'datasource': {'uid': '-- Mixed --', 'type': 'datasource'}}
        self.assertEqual(VERIFIER.effective_source(mixed, target), target['datasource'])
        with self.assertRaisesRegex(ValueError, 'no datasource'):
            VERIFIER.effective_source(mixed, {})

    def test_requesting_leios_requires_its_provisioned_model(self):
        with tempfile.TemporaryDirectory() as folder, contextlib.redirect_stderr(io.StringIO()) as err:
            (pathlib.Path(folder) / 'other.json').write_text('{"uid":"other","panels":[]}')
            with self.assertRaises(SystemExit):
                VERIFIER.main(['--host', 'worker', '--container', 'node', '--output', folder + '/receipt.json',
                               '--dashboard-dir', folder, '--leios-node', 'a', '--leios-threshold', '0.8',
                               '--prometheus-url', 'http://localhost', '--loki-url', 'http://localhost'])
            self.assertIn('requires the generated scarab-leios dashboard', err.getvalue())
