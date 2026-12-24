# SPDX-License-Identifier: Apache-2.0
"""check_uncaught_fibers: a suite that starts a fiber extends FailsOnUncaught; the exceptions only shrink."""
from contextlib import redirect_stdout
from pathlib import Path
import io
import json
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_uncaught_fibers as fibers

SUITE = 'mod/src/test/scala/ASuite.scala'
TRAIT = 'trait FailsOnUncaught extends CatsEffectSuite:\n  def seen = 0\n'
STARTS = '  test("a") {\n    for\n      fiber <- run.start\n      _ <- fiber.join\n    yield ()\n  }\n'


def found(**sources):
    return fibers.unguarded(sources)


class StartsTest(unittest.TestCase):
    def assert_starts(self, text, count=1):
        self.assertEqual(len(fibers.fiber_starts(fibers.code(text))), count, text)

    def test_every_way_of_starting_a_fiber(self):
        for text in ('fiber <- run.start\n', 'waiting <- typed(gate.accept(xs)).start\n', 'f <- job.start // why\n',
                     'x\n  .flatMap(f)\n  .start\n', 'log.update(_ :+ n).start *> settle', 'io.start.flatMap(_.join)',
                     'IO.never[A].start.flatTap(_.cancel)', 'io.start.void', 'Resource.make(reload.start)(_.cancel)',
                     'xs.traverse(answer(_).start)', '.flatTap(_.forger.run.start)', 'io.background.use(f)',
                     'io.background\n', 'io.backgroundOn(ec)', 'io.startOn(ec)', 'supervisor.supervise(io)',
                     # a statement that begins with a bracket is not the argument list of the line before
                     'fiber <- run.start\n      (a, b) = pair\n', 'fiber <- run.start\n      (a, b) <- both\n',
                     'done.complete(()).unsafeRunAndForget()(using munitIORuntime)',
                     'F.start(io)', 'Concurrent[F].start(io)', 'GenSpawn[F, Throwable].start(io)'):
            with self.subTest(text=text):
                self.assert_starts(text)

    def test_fields_threads_and_other_methods_named_start_are_not_fibers(self):
        for text in ('thread.start()', 'builder.start()', 'gate <- check.start(point)', 'Rewards.start(es, blocks)',
                     'assertEquals(next.current.start, bound(4))', 'eras.map(_.start.layout)', 'xs(0).start.slot + 1',
                     'val at = dep.current.start\n', 'copyOfRange(b.start, b.start + n)', 'if a.start == b then 1',
                     'builder.start (1)', 'dispatcher.unsafeRunAndForget(IO.unit)',
                     'val start = 1', 'def start: Int = 1', 'val background = 1',
                     '// fiber <- run.start\n', '/* io.background */', 'val s = "io.background"'):
            with self.subTest(text=text):
                self.assert_starts(text, 0)


class SuitesTest(unittest.TestCase):
    def test_a_suite_that_starts_a_fiber_needs_the_trait(self):
        self.assertEqual(found(a='class ASuite extends CatsEffectSuite:\n' + STARTS), {'a': [1]})
        for parents in ('FailsOnUncaught', 'FailsOnUncaught with ScalaCheckSuite', 'ScalaCheckSuite, FailsOnUncaught',
                        'network.FailsOnUncaught', 'Base(1, "x")\n    with FailsOnUncaught'):
            with self.subTest(parents=parents):
                self.assertEqual(found(a=f'class ASuite extends {parents}:\n' + STARTS, t=TRAIT), {})

    def test_naming_the_trait_is_not_extending_it(self):
        self.assertEqual(found(a='import n.FailsOnUncaught\n// extends FailsOnUncaught\n'
                                 'class ASuite extends CatsEffectSuite:\n  val x: FailsOnUncaught = y\n' + STARTS,
                               t=TRAIT), {'a': [3]})

    def test_only_the_suites_of_a_file_that_start_one_are_refused(self):
        self.assertEqual(found(a='class LawsSuite extends DisciplineSuite:\n  val a = 1\n\n'
                                 'final class ASuite extends CatsEffectSuite {\n' + STARTS + '}\n'), {'a': [4]})

    def test_what_a_suite_inherits_counts_as_its_own(self):
        rig = 'trait Rig extends CatsEffectSuite:\n  def go = run.start.void\n'
        self.assertEqual(found(r=rig, a='class ASuite extends Rig:\n  val a = 1\n',
                               b='class BSuite extends Rig with FailsOnUncaught:\n  val a = 1\n'), {'a': [1]})
        # the trait may come with the fixture, at any distance
        guarded = 'trait Rig extends FailsOnUncaught:\n  def go = run.start.void\n'
        self.assertEqual(found(r=guarded, m='trait More extends Rig:\n  val b = 1\n',
                               a='class ASuite extends More:\n  val a = 1\n'), {})
        # three types away, both the start and what makes the class a suite
        between = 'trait More extends Rig:\n  val b = 1\n\ntrait Most extends More:\n  val c = 1\n'
        far = 'class ASuite extends Most:\n  val a = 1\n'
        self.assertEqual(found(r=rig, m=between, a=far), {'a': [1]})
        self.assertEqual(found(r=guarded, m=between, a=far), {})

    def test_a_companion_object_counts_and_a_helper_object_does_not(self):
        self.assertEqual(found(a='class ASuite extends FunSuite:\n  val a = 1\n\n'
                                 'object ASuite:\n  def go = run.start.void\n'), {'a': [1]})
        self.assertEqual(found(a='class ASuite extends FunSuite:\n  val a = 1\n\n'
                                 'object Peers:\n  def go = run.start.void\n'), {})

    def test_a_header_over_several_lines(self):
        self.assertEqual(found(a='abstract class ASuite(\n    name: String,\n    size: Int\n) extends CatsEffectSuite\n'
                                 '    with ScalaCheckSuite:\n' + STARTS), {'a': [1]})
        # the type on the line below decides: what makes the class a suite, and what guards it
        self.assertEqual(found(a='class ASuite\n    extends Base(1, "x")\n    with CatsEffectSuite:\n' + STARTS),
                         {'a': [1]})
        self.assertEqual(found(a='class ASuite\n    extends CatsEffectSuite\n    with FailsOnUncaught:\n' + STARTS),
                         {})


class CheckTest(unittest.TestCase):
    def setUp(self):
        self.scratch = tempfile.TemporaryDirectory()
        self.addCleanup(self.scratch.cleanup)
        self.root = Path(self.scratch.name)
        subprocess.run(['git', 'init', '-q', str(self.root)], check=True)
        (self.root / 'docs/data').mkdir(parents=True)

    def write(self, path, text):
        file = self.root / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(text)
        subprocess.run(['git', '-C', str(self.root), 'add', path], check=True)

    def run_check(self, *args):
        out = io.StringIO()
        with redirect_stdout(out):
            status = fibers.main(list(args), self.root)
        return status, out.getvalue()

    def test_a_new_suite_is_refused_and_the_baseline_only_shrinks(self):
        old, new = 'class OldSuite extends CatsEffectSuite:\n', 'class ASuite extends CatsEffectSuite:\n'
        self.write('mod/src/test/scala/OldSuite.scala', old + STARTS)
        self.write('mod/src/main/scala/B.scala', 'class BSuite extends CatsEffectSuite:\n' + STARTS)
        self.assertEqual(self.run_check('--write-baseline')[0], 0)
        self.assertEqual(self.run_check()[0], 0)
        self.write(SUITE, new + STARTS)
        for args in ((), ('--write-baseline',)):
            status, said = self.run_check(*args)
            self.assertEqual(status, 1)
            self.assertIn(f'{SUITE}:1', said)
            self.assertNotIn('OldSuite.scala:1', said)
        self.write(SUITE, new.replace('CatsEffectSuite', 'FailsOnUncaught') + STARTS)
        self.assertEqual(self.run_check()[0], 0)
        self.write('mod/src/test/scala/OldSuite.scala', old)
        self.assertEqual(self.run_check()[0], 1)
        self.assertEqual(self.run_check('--write-baseline')[0], 0)
        self.assertEqual(json.loads((self.root / fibers.BASELINE.path).read_text())['files'], {})
        self.assertEqual(self.run_check()[0], 0)

    def test_the_repository_passes(self):
        with redirect_stdout(io.StringIO()) as out:
            status = fibers.main([])
        self.assertEqual(status, 0, out.getvalue())


if __name__ == '__main__':
    unittest.main()
