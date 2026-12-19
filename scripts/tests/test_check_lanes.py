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
                   'package a.log\n'
                   '/** extends NonWaiting, in a comment */\n'
                   'import lane.NonWaiting\n'
                   'final class CriticalLog[F[_]] private (log: Log[F])\n    extends NonWaiting:\n'
                   '  def tell(line: Line): F[Unit] = log.tell(line)\n')
        self.write(SUITE, 'class LawSuite:\n  test("the law: it never waits") {}\n')
        self.catalogue = {
            'critical': [],
            'capabilities': [{'type': 'a.log.CriticalLog', 'kind': 'lossy', 'decision': 'ADR 0028',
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

    def test_parents_are_read_past_their_arguments_and_a_type_argument_is_not_a_parent(self):
        self.write('mod/src/main/scala/More.scala',
                   'package b\n'
                   'final class Args extends Base(f(1), g[Int](2)) with NonWaiting\n'
                   'final class Listed[F[_]](q: Q)\n    extends Base,\n      NonWaiting\n'
                   'final class Boxed extends Box[NonWaiting]\n'
                   'final class Taking(n: NonWaiting) extends Base\n')
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('b.Args extends NonWaiting but has no entry', out)
        self.assertIn('b.Listed extends NonWaiting but has no entry', out)
        self.assertNotIn('Boxed', out)
        self.assertNotIn('Taking', out)

    def test_a_type_of_the_same_name_in_another_package_needs_its_own_entry(self):
        self.write('mod/src/main/scala/Other.scala',
                   'package other\nfinal class CriticalLog extends NonWaiting\n')
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('other.CriticalLog extends NonWaiting but has no entry', out)

    def test_a_marked_type_nested_in_another_or_in_a_package_with_a_body_is_refused(self):
        self.write('mod/src/main/scala/Nested.scala',
                   'package p\nobject A:\n  final class C extends NonWaiting\nobject B:\n  final class C extends NonWaiting\n')
        self.write('mod/src/main/scala/Braced.scala', 'package q {\nfinal class D extends NonWaiting\n}\n')
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('Nested.scala: C extends a marker but is not declared at the top level', out)
        self.assertIn('Braced.scala: D extends a marker but is not declared at the top level', out)
        self.assertNotIn('p.C', out)

    def test_a_function_type_of_the_marker_is_not_a_rename(self):
        self.write('mod/src/main/scala/Uses.scala', 'def use(k: NonWaiting => Unit) = ()\n')
        code, out = self.run_check()
        self.assertEqual(code, 0, out)

    def test_a_renamed_marker_is_refused(self):
        self.write('mod/src/main/scala/Backticked.scala',
                   'import lane.NonWaiting as `Quiet`\nfinal class Hidden2 extends Quiet\n')
        self.write('mod/src/main/scala/Alias.scala',
                   'import lane.{NonWaiting => Quiet}\nfinal class Hidden extends Quiet\n')
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('Alias.scala imports NonWaiting under another name', out)
        self.assertIn('Backticked.scala imports NonWaiting under another name', out)

    def test_an_entry_whose_type_is_not_declared_is_refused(self):
        self.catalogue['capabilities'].append({'type': 'a.log.Gone', 'kind': 'lossy', 'decision': 'x',
                                               'laws': [{'suite': SUITE, 'test': 'the law: it never waits'}]})
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('capabilities lists a.log.Gone, which no main source declares as extending NonWaiting', out)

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
        self.assertIn('declares no test "another law"', out)

    def test_a_law_named_outside_a_test_declaration_or_a_test_source_is_refused(self):
        self.write('docs/notes.md', 'the law: "it never waits"\n')
        self.write('mod/src/test/scala/Other.scala', 'val name = "a law in a string"\n')
        self.catalogue['capabilities'][0]['laws'] = [{'suite': 'docs/notes.md', 'test': 'it never waits'},
                                                     {'suite': 'mod/src/test/scala/Other.scala',
                                                      'test': 'a law in a string'}]
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('suite docs/notes.md is not a tracked Scala test source', out)
        self.assertIn('declares no test "a law in a string"', out)

    def test_a_law_commented_out_or_inside_a_string_is_refused(self):
        self.write(SUITE, 'class LawSuite:\n  // test("the law: it never waits") {}\n'
                          '  val s = """property("the law: it never waits")"""\n')
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('declares no test "the law: it never waits"', out)
        self.write(SUITE, 'class LawSuite:\n  property(\n    "the law: it never waits"\n  ) {}\n')
        code, out = self.run_check()
        self.assertEqual(code, 0, out)

    def test_a_capability_without_a_law_or_of_a_waiting_kind_is_refused(self):
        self.catalogue['capabilities'][0]['laws'] = []
        self.catalogue['capabilities'][0]['kind'] = 'must-deliver'
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('no non-waiting law', out)
        self.assertIn('kind is one of lossy, bounded', out)

    def test_a_must_deliver_edge_needs_its_entry_and_a_decision_or_a_gap(self):
        self.write('mod/src/main/scala/Verdict.scala',
                   'package a.forge\nfinal class Verdict[F[_]] private () extends MustDeliver\n')
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('a.forge.Verdict extends MustDeliver but has no entry in edges', out)
        self.catalogue['edges'] = [{'type': 'a.forge.Verdict', 'kind': 'must-deliver'}]
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn("a decision, or a Gap's issue number, and not both", out)
        for gap in (False, True, 0, '1147'):
            self.catalogue['edges'] = [{'type': 'a.forge.Verdict', 'kind': 'must-deliver', 'gap': gap}]
            code, out = self.run_check()
            self.assertEqual(code, 1, gap)
            self.assertIn("a decision, or a Gap's issue number, and not both", out)
        self.catalogue['edges'] = [{'type': 'a.forge.Verdict', 'kind': 'must-deliver', 'gap': 1147}]
        code, out = self.run_check()
        self.assertEqual(code, 0, out)
        self.catalogue['edges'] = [{'type': 'a.forge.Verdict', 'kind': 'must-deliver', 'decision': 'Mirror'}]
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('a decided edge names the suites that hold it', out)

    def test_a_lock_needs_its_source_and_a_suite(self):
        self.catalogue['locks'] = [{'id': 'offers', 'source': 'mod/src/main/scala/Gone.scala'}]
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('lock offers: source mod/src/main/scala/Gone.scala is not a tracked file', out)
        self.assertIn('lock offers: no suite', out)
        self.assertIn('lock offers: no decision', out)

    def test_a_lock_without_an_id_and_an_entry_named_twice_are_refused(self):
        law = {'suite': SUITE, 'test': 'the law: it never waits'}
        self.catalogue['locks'] = [{'source': 'mod/src/main/scala/Log.scala', 'decision': 'd', 'suites': [law]},
                                   {'id': 'a.log.CriticalLog', 'source': 'mod/src/main/scala/Log.scala',
                                    'decision': 'd', 'suites': [law]}]
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('a lock without an id', out)
        self.assertIn('a.log.CriticalLog has more than one entry', out)

    def test_a_waiting_call_in_a_critical_source_must_be_allowed_by_its_receiver_with_its_count(self):
        self.write(CRITICAL, 'import cats.effect.Deferred\n'
                             'def sign = F.blocking(key.sign(b))\n'
                             '// F.blocking in a comment\nval s = "q.offer(x)"\n'
                             'def hand = log.offer(x) *> log.offer(y)\n')
        self.catalogue['critical'] = [CRITICAL]
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn(f'{CRITICAL}: 1 F.blocking, the catalogue allows 0', out)
        self.assertIn(f'{CRITICAL}: 2 log.offer, the catalogue allows 0', out)
        self.assertNotIn('Deferred', out)
        self.catalogue['locks'] = [{'id': 'offers', 'source': CRITICAL, 'decision': 'd',
                                    'suites': [{'suite': SUITE, 'test': 'the law: it never waits'}]}]
        self.catalogue['allowed'] = [{'source': CRITICAL, 'call': 'F.blocking', 'count': 1, 'by': 'offers'},
                                     {'source': CRITICAL, 'call': 'log.offer', 'count': 2, 'by': 'offers'}]
        code, out = self.run_check()
        self.assertEqual(code, 0, out)
        # an allowed offer swapped for a queue's: the count is the same, the site is not
        self.write(CRITICAL, 'def sign = F.blocking(key.sign(b))\n'
                             'def hand = log.offer(x) *> queue.offer(y)\n')
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn(f'{CRITICAL}: 1 log.offer, the catalogue allows 2', out)
        self.assertIn(f'{CRITICAL}: 1 queue.offer, the catalogue allows 0', out)

    def test_a_deferred_in_a_critical_source_counts_where_its_type_is_written(self):
        self.write(CRITICAL, 'import cats.effect.{\n  Deferred,\n  Ref\n}\ndef step(gate: Deferred[F, Unit]) = gate.get\n')
        self.catalogue['critical'] = [CRITICAL]
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn(f'{CRITICAL}: 1 Deferred, the catalogue allows 0', out)

    def test_a_waiting_type_imported_under_another_name_is_refused(self):
        self.write(CRITICAL, 'import cats.effect.Deferred as Gate\ndef step(d: Gate[F, Unit]) = d.get\n')
        self.catalogue['critical'] = [CRITICAL]
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn(f'{CRITICAL} imports Deferred under another name', out)

    def test_receivers_with_type_arguments_across_lines_or_unreadable_are_counted(self):
        self.write(CRITICAL, 'def a = Sync[F].blocking(read())\n'
                             'def b = queue\n  .offer(x)\n'
                             'def c = make(1).take\n')
        self.catalogue['critical'] = [CRITICAL]
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn(f'{CRITICAL}: 1 Sync[F].blocking, the catalogue allows 0', out)
        self.assertIn(f'{CRITICAL}: 1 queue.offer, the catalogue allows 0', out)
        self.assertIn(f'{CRITICAL}: 1 ?.take, the catalogue allows 0', out)

    def test_an_allowance_must_name_an_entry_and_a_critical_source(self):
        self.catalogue['allowed'] = [{'source': CRITICAL, 'call': 'sleep', 'count': 1, 'by': 'nothing'}]
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('by names no capability, edge or lock of the catalogue', out)
        self.assertIn('the call is a receiver and one of', out)
        self.assertIn('which is not a critical source', out)

    def test_a_catalogue_without_a_section_is_refused(self):
        del self.catalogue['locks']
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('no list locks', out)


if __name__ == '__main__':
    unittest.main()
