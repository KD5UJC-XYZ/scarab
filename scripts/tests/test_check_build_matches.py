# SPDX-License-Identifier: Apache-2.0
"""check_build_matches: a decision between reference builds is an exhaustive match, never an equality test."""
from pathlib import Path
import io
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stdout

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_build_matches as matches

CASES = ('Release11_1', 'Release11_2', 'Leios')


class BuildMatchesTest(unittest.TestCase):
    def setUp(self):
        self.scratch = tempfile.TemporaryDirectory()
        self.addCleanup(self.scratch.cleanup)
        self.root = Path(self.scratch.name)
        subprocess.run(['git', 'init', '-q', str(self.root)], check=True)

    def write(self, path, text):
        file = self.root / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(text)
        subprocess.run(['git', '-C', str(self.root), 'add', path], check=True)

    def run_check(self):
        out = io.StringIO()
        with redirect_stdout(out):
            code = matches.main([], self.root, CASES)
        return code, out.getvalue()

    def test_every_form_of_equality_with_a_build_is_found(self):
        text = ('val a = if build == ReferenceBuild.Release11_1 then x else y\n'
                'val b = ReferenceBuild.Leios != build\n'
                'val c = build.equals( ReferenceBuild.Release11_2 )\n'
                'val d = build eq ReferenceBuild.Leios\n'
                'val e = build ne\n  ReferenceBuild . Leios\n'
                'val f = ReferenceBuild.Leios.equals(build)\n'
                'val g = build.eq(ReferenceBuild.Release11_1)\n'
                'val h = build == xyz.kd5ujc.scarab.protocol.ReferenceBuild.Leios\n')
        self.assertEqual(matches.findings(text, CASES),
                         [(1, 'Release11_1'), (2, 'Leios'), (3, 'Release11_2'), (4, 'Leios'), (5, 'Leios'),
                          (7, 'Leios'), (8, 'Release11_1'), (9, 'Leios')])

    def test_a_case_imported_by_name_is_found_under_that_name(self):
        self.assertEqual(matches.findings('import xyz.kd5ujc.scarab.protocol.ReferenceBuild.Leios\n'
                                          'val x = build == Leios\n', CASES), [(2, 'Leios')])
        self.assertEqual(matches.findings('import ReferenceBuild.{Release11_1 => R1, Leios => _}\n'
                                          'val x = b == R1\nval y = b == Leios\n', CASES), [(2, 'Release11_1')])
        self.assertEqual(matches.findings('import ReferenceBuild.*\nval x = b != Release11_2\n', CASES),
                         [(2, 'Release11_2')])
        self.assertEqual(matches.findings('val x = b == Leios\nval y = q.Leios == 3\n', CASES), [])
        self.assertEqual(matches.findings('import ReferenceBuild.Leios as L\nval x = build == L\n', CASES),
                         [(2, 'Leios')])
        self.assertEqual(matches.findings('import ReferenceBuild.{Leios as L, Release11_2}\n'
                                          'val x = L.equals(build)\nval y = b != Release11_2\n', CASES),
                         [(2, 'Leios'), (3, 'Release11_2')])
        self.assertEqual(matches.findings('import ReferenceBuild.{Leios as _, *}\nimport StateLayout.Leios\n'
                                          'val x = layout == Leios\nval y = b == Release11_1\n', CASES),
                         [(4, 'Release11_1')])

    def test_matches_other_members_the_default_comments_and_strings_pass(self):
        text = ('build match\n  case ReferenceBuild.Leios => 1\n  case ReferenceBuild.Release11_1 | '
                'ReferenceBuild.Release11_2 => 2\n'
                'val d = if b == ReferenceBuild.Default then ", the default" else ""\n'
                'val s = stability == ReferenceBuild.Stability.Unstable\n'
                'val p = pins == ReferenceBuild.Pins(node, ledger, binary, consensus)\n'
                'val n = label == ReferenceBuild.Leios.name\n'
                '// build == ReferenceBuild.Leios\n'
                'val t = "build == ReferenceBuild.Leios"\n')
        self.assertEqual(matches.findings(text, CASES), [])

    def test_the_cases_are_read_from_the_enum(self):
        self.assertEqual(matches.build_cases(), CASES)

    def test_only_main_sources_outside_tools_and_warts_are_checked(self):
        self.write('mod/src/test/scala/ASuite.scala', 'assert(build == ReferenceBuild.Leios)\n')
        self.write('tools/src/main/scala/Probe.scala', 'val p = build == ReferenceBuild.Leios\n')
        self.write('warts/src/main/scala/Wart.scala', 'val w = build == ReferenceBuild.Leios\n')
        self.write('mod/src/main/scala/A.scala', 'val ok = build match\n  case _ => 1\n')
        self.assertEqual(self.run_check()[0], 0)
        self.write('mod/src/main/scala/B.scala', 'object B:\n  val x = build != ReferenceBuild.Release11_1\n')
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('mod/src/main/scala/B.scala:2: compares the build with ReferenceBuild.Release11_1', out)

if __name__ == '__main__':
    unittest.main()
