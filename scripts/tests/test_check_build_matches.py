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
            code = matches.main([], self.root)
        return code, out.getvalue()

    def test_every_form_of_equality_with_a_build_is_found(self):
        text = ('val a = if build == ReferenceBuild.Release11_1 then x else y\n'
                'val b = ReferenceBuild.Leios != build\n'
                'val c = build.equals( ReferenceBuild.Release11_2 )\n'
                'val d = build eq ReferenceBuild.Leios\n'
                'val e = build ne\n  ReferenceBuild . Leios\n')
        self.assertEqual(matches.findings(text),
                         [(1, 'Release11_1'), (2, 'Leios'), (3, 'Release11_2'), (4, 'Leios'), (5, 'Leios')])

    def test_matches_the_default_nested_types_comments_and_strings_pass(self):
        text = ('build match\n  case ReferenceBuild.Leios => 1\n  case ReferenceBuild.Release11_1 | '
                'ReferenceBuild.Release11_2 => 2\n'
                'val d = if b == ReferenceBuild.Default then ", the default" else ""\n'
                'val s = stability == ReferenceBuild.Stability.Unstable\n'
                '// build == ReferenceBuild.Leios\n'
                'val t = "build == ReferenceBuild.Leios"\n')
        self.assertEqual(matches.findings(text), [])

    def test_only_main_sources_are_checked(self):
        self.write('mod/src/test/scala/ASuite.scala', 'assert(build == ReferenceBuild.Leios)\n')
        self.write('mod/src/main/scala/A.scala', 'val ok = build match\n  case _ => 1\n')
        self.assertEqual(self.run_check()[0], 0)
        self.write('mod/src/main/scala/B.scala', 'object B:\n  val x = build != ReferenceBuild.Release11_1\n')
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('mod/src/main/scala/B.scala:2: compares the build with ReferenceBuild.Release11_1', out)


if __name__ == '__main__':
    unittest.main()
