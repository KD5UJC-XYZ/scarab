# SPDX-License-Identifier: Apache-2.0
"""Tests of scripts/scala_modules.py: every module of build.sbt is one whose sources the checks read."""
from pathlib import Path
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts'))
import render_codemap  # noqa: E402
import scala_modules  # noqa: E402


class ScalaModules(unittest.TestCase):
    def test_a_module_at_the_top_one_under_tools_and_tools_itself(self):
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch)
            files = ['ledger/src/main/A.scala', 'tools/src/main/B.scala', 'tools/eval/src/main/C.scala']
            for name in [*files, 'docs/a/src/main/D.scala']:
                (root / name).parent.mkdir(parents=True)
                (root / name).touch()
            found = [p.relative_to(root).as_posix() for p in scala_modules.glob(root, 'src/main/**/*.scala')]
            self.assertEqual(sorted(found), sorted(files))

    def test_every_module_of_the_build_is_read_once(self):
        modules = set(render_codemap.parse_build((ROOT / 'build.sbt').read_text(encoding='utf-8')))
        read = [p.parent.relative_to(ROOT).as_posix() for p in scala_modules.glob(ROOT, 'src')]
        self.assertEqual(len(read), len(set(read)))
        self.assertEqual(sorted(modules - set(read)), [])


class ConfigurationTests(unittest.TestCase):
    def test_a_source_of_either_depth_is_named_and_another_path_is_not(self):
        self.assertEqual([scala_modules.configuration(path) for path in
                          ("node/src/test/scala/A.scala", "tools/x/src/test/scala/B.scala", "tools/src/main/scala/C.scala",
                           "docs/example/src/test/scala/D.scala", "scripts/tests/e.py")],
                         ["test", "test", "main", None, None])


if __name__ == '__main__':
    unittest.main()
