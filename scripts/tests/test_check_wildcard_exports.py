# SPDX-License-Identifier: Apache-2.0
"""check_wildcard_exports: an export of a main source names each member it forwards."""
from pathlib import Path
import io
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stdout

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_wildcard_exports as exports


class WildcardExportsTest(unittest.TestCase):
    def test_wildcard_forms_are_found(self):
        for text in ('  export store.*\n',
                     '  export store.{promoteToImmutable as _, *}\n',
                     '  export a.b.{\n    x,\n    *\n  }\n',
                     '  export store.given\n',
                     '  export store.{given, x}\n',
                     '  export store.{promoteToImmutable as _, _}\n',
                     'object Api { export store.* }\n',
                     '  export api.read, store.*\n',
                     '  export `store-impl`.*\n',
                     '  export instances.given Ordering[Int]\n',
                     '  export instances.{given Ordering[Int], x}\n',
                     '  export instances.{given Any}\n',
                     '  val a = 1; export b.*\n',
                     '  export api.read,\n    store.*\n',
                     '  export instances.given scala.math.Ordering[Int]\n',
                     '  export instances.given Ordering[java.time.Instant]\n',
                     '  export store.{read as _, *}\n'):
            with self.subTest(text=text):
                self.assertEqual(exports.wildcards(text), [1])

    def test_named_forms_pass(self):
        for text in ('  export store.{writeEbBody, writeTxs}\n',
                     '  export store.writeTxs\n',
                     '  export store.{x as y, z as _}\n',
                     '  export ops.*>\n',
                     '  export ops.`*`\n',
                     '  export `store-impl`.{read}\n',
                     '  val exported = 1\n',
                     '  export api.read\n  store.*\n',
                     '  export store.{read as _}\n',
                     '  export api.given$codec.encode\n',
                     '  export api.{given$codec, read}\n',
                     '  export a.b.{\n    x,\n    y\n  }\n'):
            with self.subTest(text=text):
                self.assertEqual(exports.wildcards(text), [])

    def test_comments_and_literals_do_not_count(self):
        text = '// export store.*\n/* export a.{*} */\nval s = """\n  export b.*\n"""\n'
        self.assertEqual(exports.wildcards(text), [])

    def test_the_line_is_reported(self):
        self.assertEqual(exports.wildcards('object A:\n  val x = 1\n  export b.*\n'), [3])

    def test_main_sources_only(self):
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch)
            subprocess.run(['git', 'init', '-q', str(root)], check=True)
            for path, text in (('m/src/test/scala/T.scala', 'export t.*\n'),
                               ('tools/src/main/scala/P.scala', 'export p.*\n'),
                               ('warts/src/main/scala/W.scala', 'export w.*\n'),
                               ('m/src/main/scala/A.scala', 'export a.{x}\n')):
                (root / path).parent.mkdir(parents=True, exist_ok=True)
                (root / path).write_text(text)
                subprocess.run(['git', '-C', str(root), 'add', path], check=True)
            out = io.StringIO()
            with redirect_stdout(out):
                self.assertEqual(exports.main([], root), 0)
            (root / 'm/src/main/scala/B.scala').write_text('class B:\n  export b.*\n')
            subprocess.run(['git', '-C', str(root), 'add', 'm/src/main/scala/B.scala'], check=True)
            out = io.StringIO()
            with redirect_stdout(out):
                self.assertEqual(exports.main([], root), 1)
            self.assertIn('m/src/main/scala/B.scala:2', out.getvalue())


if __name__ == '__main__':
    unittest.main()
