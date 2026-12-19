# SPDX-License-Identifier: Apache-2.0
"""check_lanes: the catalogue of the lanes' edges holds what the compiler cannot (ADR 0029)."""
from pathlib import Path
import io
import json
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stdout

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_lanes as lanes

SUITE = 'mod/src/test/scala/LawSuite.scala'
CRITICAL = 'mod/src/main/scala/Forge.scala'


class LanesTest(unittest.TestCase):
    def setUp(self):
        self.scratch = tempfile.TemporaryDirectory()
        self.addCleanup(self.scratch.cleanup)
        self.root = Path(self.scratch.name)
        subprocess.run(['git', 'init', '-q', str(self.root)], check=True)
        self.write('mod/src/main/scala/Lane.scala', 'trait NonWaiting\ntrait MustDeliver\n')
        self.write('mod/src/main/scala/Log.scala',
                   '/** extends NonWaiting, in a comment */\n'
                   'import lane.NonWaiting\n'
                   'final class CriticalLog[F[_]] private (log: Log[F])\n    extends NonWaiting:\n'
                   '  def tell(line: Line): F[Unit] = log.tell(line)\n')
        self.write(SUITE, 'class LawSuite:\n  test("the law: it never waits") {}\n')
        self.catalogue = {
            'critical': [],
            'capabilities': [{'type': 'CriticalLog', 'kind': 'lossy', 'decision': 'ADR 0028',
                              'laws': [{'suite': SUITE, 'test': 'the law: it never waits'}]}],
            'edges': [],
            'locks': [],
            'allowed': [],
        }

    def write(self, path, text):
        file = self.root / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(text)
        subprocess.run(['git', '-C', str(self.root), 'add', path], check=True)

    def run_check(self):
        self.write(lanes.CATALOGUE, json.dumps(self.catalogue))
        out = io.StringIO()
        with redirect_stdout(out):
            code = lanes.main([], self.root)
        return code, out.getvalue()

    def test_a_catalogue_that_holds_passes(self):
        code, out = self.run_check()
        self.assertEqual(code, 0, out)
        self.assertIn('1 non-waiting capabilities', out)

    def test_a_non_waiting_type_without_an_entry_is_refused(self):
        self.write('mod/src/main/scala/Handoff.scala',
                   'final class Handoff[F[_]: Functor, A] private (q: Queue[F, A]) extends NonWaiting:\n'
                   '  def tryOffer(a: A): F[Boolean] = q.tryOffer(a)\n')
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('Handoff extends NonWaiting but has no entry in capabilities', out)

    def test_an_entry_whose_type_is_not_declared_is_refused(self):
        self.catalogue['capabilities'].append({'type': 'Gone', 'kind': 'lossy', 'decision': 'x',
                                               'laws': [{'suite': SUITE, 'test': 'the law: it never waits'}]})
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('capabilities lists Gone, which no main source declares as extending NonWaiting', out)

    def test_a_mention_that_is_not_a_parent_does_not_count(self):
        self.write('mod/src/main/scala/Other.scala',
                   'class Other extends Base\nval x: NonWaiting = ???\n'
                   'class Body extends Base:\n  def f(n: NonWaiting): Unit = ()\n')
        code, out = self.run_check()
        self.assertEqual(code, 0, out)

    def test_a_law_whose_test_is_missing_is_refused(self):
        self.catalogue['capabilities'][0]['laws'] = [{'suite': SUITE, 'test': 'another law'}]
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('has no test "another law"', out)

    def test_a_capability_without_a_law_or_of_a_waiting_kind_is_refused(self):
        self.catalogue['capabilities'][0]['laws'] = []
        self.catalogue['capabilities'][0]['kind'] = 'must-deliver'
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('no non-waiting law', out)
        self.assertIn('kind is one of lossy, bounded', out)

    def test_a_must_deliver_edge_needs_its_entry_and_a_decision_or_a_gap(self):
        self.write('mod/src/main/scala/Verdict.scala', 'final class Verdict[F[_]] private () extends MustDeliver\n')
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('Verdict extends MustDeliver but has no entry in edges', out)
        self.catalogue['edges'] = [{'type': 'Verdict', 'kind': 'must-deliver'}]
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn("a decision, or a Gap's issue number, and not both", out)
        self.catalogue['edges'] = [{'type': 'Verdict', 'kind': 'must-deliver', 'gap': 1147}]
        code, out = self.run_check()
        self.assertEqual(code, 0, out)
        self.catalogue['edges'] = [{'type': 'Verdict', 'kind': 'must-deliver', 'decision': 'Mirror'}]
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('a decided edge names the suites that hold it', out)

    def test_a_lock_needs_its_source_and_a_suite(self):
        self.catalogue['locks'] = [{'id': 'offers', 'source': 'mod/src/main/scala/Gone.scala'}]
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('lock offers: source mod/src/main/scala/Gone.scala is not a tracked file', out)
        self.assertIn('lock offers: no suite', out)

    def test_a_waiting_call_in_a_critical_source_must_be_allowed_with_its_count(self):
        self.write(CRITICAL, 'def sign = F.blocking(key.sign(b))\n'
                             '// F.blocking in a comment\nval s = "q.offer(x)"\n'
                             'def hand = q.offer(x) *> q.offer(y)\n')
        self.catalogue['critical'] = [CRITICAL]
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn(f'{CRITICAL}: 1 blocking, the catalogue allows 0', out)
        self.assertIn(f'{CRITICAL}: 2 offer, the catalogue allows 0', out)
        self.catalogue['locks'] = [{'id': 'offers', 'source': CRITICAL,
                                    'suites': [{'suite': SUITE, 'test': 'the law: it never waits'}]}]
        self.catalogue['allowed'] = [{'source': CRITICAL, 'call': 'blocking', 'count': 1, 'by': 'offers'},
                                     {'source': CRITICAL, 'call': 'offer', 'count': 2, 'by': 'offers'}]
        code, out = self.run_check()
        self.assertEqual(code, 0, out)
        self.catalogue['allowed'][1]['count'] = 3
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn(f'{CRITICAL}: 2 offer, the catalogue allows 3', out)

    def test_an_allowance_must_name_an_entry_and_a_critical_source(self):
        self.catalogue['allowed'] = [{'source': CRITICAL, 'call': 'sleep', 'count': 1, 'by': 'nothing'}]
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('by names no capability, edge or lock of the catalogue', out)
        self.assertIn('the call is one of', out)
        self.assertIn('which is not a critical source', out)

    def test_a_catalogue_without_a_section_is_refused(self):
        del self.catalogue['locks']
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('no list locks', out)


if __name__ == '__main__':
    unittest.main()
