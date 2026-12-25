# SPDX-License-Identifier: Apache-2.0
"""check_json_readers: circe's parser only in the main sources the allowlist names, at their counts."""
from pathlib import Path
import io
import json
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stdout

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_json_readers as readers

MAIN = 'mod/src/main/scala/A.scala'


class JsonReadersTest(unittest.TestCase):
    def setUp(self):
        self.scratch = tempfile.TemporaryDirectory()
        self.addCleanup(self.scratch.cleanup)
        self.root = Path(self.scratch.name)
        subprocess.run(['git', 'init', '-q', str(self.root)], check=True)
        (self.root / 'docs/data').mkdir(parents=True)
        self.allow({})

    def write(self, path, text):
        file = self.root / path
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(text)
        subprocess.run(['git', '-C', str(self.root), 'add', path], check=True)

    def allow(self, files):
        (self.root / readers.ALLOWLIST).write_text(json.dumps({'files': files}))

    def run_check(self):
        out = io.StringIO()
        with redirect_stdout(out):
            code = readers.main([], self.root)
        return code, out.getvalue()

    def test_every_way_of_reaching_the_parser_counts(self):
        self.assertEqual(readers.count('import io.circe.parser\nval j = parser.parse(text)\n'), 2)
        self.assertEqual(readers.count('import io.circe.{Json, parser}\nparser\n  .decode[A](t)\n'), 2)
        self.assertEqual(readers.count('val j = io.circe.parser.parse(t)\n'), 1)
        self.assertEqual(readers.count('import io.circe.parser.*\nparse(t)\n'), 1)
        self.assertEqual(readers.count('io.circe.jawn\n  .JawnParser(allowDuplicateKeys = false)\n  .parse(t)\n'), 1)
        self.assertEqual(readers.count('import io.circe.{jawn, parser as p}\n'), 2)
        # through a name `io.circe` was imported as, and through a wildcard import of it
        self.assertEqual(readers.count('import io.circe as c\nval j = c.parser.parse(text)\n'), 1)
        self.assertEqual(readers.count('import io.{circe => c}\nc.jawn.JawnParser(false).parse(t)\n'), 1)
        self.assertEqual(readers.count('import io.circe.*\nparser.parse(t)\n'), 1)
        self.assertEqual(readers.count('import io.circe.{Json, parser as p}\np.parse(t)\np.decode[A](u)\n'), 3)
        # each call of an imported member counts, so a second call is a new use
        self.assertEqual(readers.count('import io.circe.parser.decode\nval a = decode[A](t)\n'), 1)
        self.assertEqual(readers.count('import io.circe.parser.decode\nval a = decode[A](t); val b = decode[B](u)\n'), 2)
        self.assertEqual(readers.count('import io.circe.jawn.{JawnParser as JP}\nJP(false).parse(t)\n'), 1)
        self.assertEqual(readers.count('import io.circe\nval j = circe.parser.parse(t)\n'), 1)
        self.assertEqual(readers.count('import io.circe.parser as p\nimport p.decode\ndecode[A](t); decode[B](u)\n'), 3)
        self.assertEqual(readers.count('import io.circe.jawn.*\nparseCharSequence(t)\n'), 1)
        # a rename whose new name holds the letters of `as`
        self.assertEqual(readers.count('import io.circe.parser.parse as base\nbase(t)\n'), 1)
        self.assertEqual(readers.count('import io.circe.parser.{parse as base, decode as alias}\nbase(t)\nalias(u)\n'), 2)
        self.assertEqual(readers.count('import io.circe.parser.{parse => base}\nbase(t)\n'), 1)
        # an import that `;` ends, with its use on the next line or on its own
        self.assertEqual(readers.count('import io.circe.parser.parse as base;\nbase(t)\n'), 1)
        self.assertEqual(readers.count('import io.circe.parser.parse as base; base(t)\n'), 1)
        self.assertEqual(readers.count('import io.circe.parser; import foo.Bar; parser.parse(t)\n'), 2)
        self.assertEqual(readers.count('import io.circe.parser.{parse as base, decode}; base(t); decode[A](u)\n'), 2)
        # through the root package's name, in a call and in an import
        self.assertEqual(readers.count('val j = _root_.io.circe.parser.parse(t)\n'), 1)
        self.assertEqual(readers.count('import _root_.io.circe.parser.parse\nparse(t)\n'), 1)
        self.assertEqual(readers.count('import _root_.io.circe.parser\nparser.parse(t)\n'), 2)

    def test_a_backticked_name_is_the_name_it_holds(self):
        self.assertEqual(readers.count('import io.circe.parser.parse as `base`\nbase(t)\n`base`(u)\n'), 2)
        self.assertEqual(readers.count('import io.circe.parser.{parse => `base`}\n`base`(t)\n'), 1)
        self.assertEqual(readers.count('import io.circe.parser.`parse`\nparse(t)\n'), 1)
        self.assertEqual(readers.count('import io.`circe`.`parser`\n`parser`.parse(t)\n'), 2)
        self.assertEqual(readers.count('val j = `io`.circe.`parser`.parse(t)\n'), 1)
        # a backtick ends the word before it and the word after it
        self.assertEqual(readers.count('import io.circe.parser.parse as base\nif ok then`base`(t) else x\n'), 1)
        self.assertEqual(readers.count('import io.circe.parser.parse as`base`\nbase(t)\n'), 1)
        self.assertEqual(readers.count('import io.circe.parser.`parse`as base\nbase(t)\n'), 1)
        # a letter outside ASCII, quoted in one place and bare in the other
        self.assertEqual(readers.count('import io.circe.parser.parse as `décoder`\ndécoder(t)\n'), 1)
        self.assertEqual(readers.count('import io.circe.parser.parse as décoder\n`décoder`(t)\n'), 1)
        self.assertEqual(readers.count('import io.circe.parser.{parse => décoder}\ndécoder(t)\n'), 1)
        # a combining mark is part of the name, whether it ends it or tells it from another
        self.assertEqual(readers.count('import io.circe.parser.parse as पढ़ना\nपढ़ना(t)\n'), 1)
        self.assertEqual(readers.count('import io.circe.parser.parse as `de\u0301coder`\nde\u0301coder(t)\n'), 1)
        self.assertEqual(readers.count('import io.circe.parser.parse as कल\nकला(t)\n'), 0)
        # names that exist only between backticks
        self.assertEqual(readers.count('import io.circe.parser.parse as `my; parser`\n`my; parser`(t)\n'), 1)
        self.assertEqual(readers.count('import io.circe.parser.parse as `import`\n`import`(t)\n'), 1)
        self.assertEqual(readers.count('import foo.`parser`\n`parser`.parse(t)\n'), 0)

    def test_a_wildcard_import_counts_every_reader_and_fails_closed(self):
        # circe-jawn 0.14.16's character-sequence and path readers, by a wildcard import of either module
        for reader in ('decodeCharSequenceAccumulating[A](t)', 'parsePath(p)', 'decodePath[A](p)',
                       'decodePathAccumulating[A](p)', 'parseByteArray(b)', 'finishDecode[A](e)'):
            for module in ('jawn', 'parser'):
                with self.subTest(reader=reader, module=module):
                    self.assertEqual(readers.count(f'import io.circe.{module}.*\nval a = {reader}\n'), 1)
        # a reader that no list names yet counts by its prefix, and `parser` by the value it names
        self.assertEqual(readers.count('import io.circe.jawn._\nparseSomethingNew(t)\n'), 1)
        self.assertEqual(readers.count('import io.circe.parser.*\nparser.parse(t)\n'), 1)
        self.assertEqual(readers.count('import io.circe.jawn.*\nJawnParser.apply(false)\n'), 1)
        # a name with the prefix and no wildcard import of a parser module is someone else's
        self.assertEqual(readers.count('import foo.*\nparsePath(p); decodeCharSequenceAccumulating(t)\n'), 0)
        self.assertEqual(readers.count('import io.circe.jawn.*\nval parsed = 1\nobj.parse(t)\n'), 0)

    def test_a_reader_passed_as_a_function_counts(self):
        self.assertEqual(readers.count('import io.circe.jawn.*\npaths.map(parsePath)\n'), 1)
        self.assertEqual(readers.count('import io.circe.jawn.*\npaths.map(p => parsePath(p))\n'), 1)
        self.assertEqual(readers.count('import io.circe.parser.decode\ntexts.traverse(decode[A])\n'), 1)
        self.assertEqual(readers.count('import io.circe.parser.{parse as p}\ntexts.map(p)\n'), 1)
        # a definition of the name is not a use
        self.assertEqual(readers.count('import io.circe.jawn.*\ndef parseLine(t: String) = t\nval decoded = 1\n'), 0)

    def test_a_use_that_several_imports_reach_counts_once(self):
        self.assertEqual(readers.count('import io.circe.*\nparser.parse(text)\n'), 1)
        self.assertEqual(readers.count('import io.circe.*\nimport io.circe.jawn.*\nparser.parse(text)\n'), 1)
        self.assertEqual(readers.count('import io.circe.parser.*\nimport io.circe.parser.parse\nparse(t)\n'), 1)
        both = 'import io.circe.*\nimport io.circe.jawn.*\n'
        self.assertEqual(readers.count(both + 'parser.parse(a)\nparser.parse(b)\n'), 2)

    def test_comments_literals_and_other_names_do_not_count(self):
        self.assertEqual(readers.count('// io.circe.parser.parse(t)\n/* parser.parse */\nval s = "parser.parse"\n'), 0)
        self.assertEqual(readers.count('val myparser = 1\nobj.parser.parse(x)\nAesonFile.read(bytes)\n'), 0)
        self.assertEqual(readers.count('import io.circe.{Json, ParsingFailure}\n'), 0)
        # a `parser` no import binds to circe's is another
        self.assertEqual(readers.count('def read(parser: MyParser) = parser.parse(text)\n'), 0)
        self.assertEqual(readers.count('import foo.parser\nparser.parse(text)\n'), 0)

    def test_a_use_outside_the_list_fails_in_main_only(self):
        self.write(MAIN, 'object A { io.circe.parser.parse(t) }\n')
        self.write('mod/src/test/scala/ASuite.scala', 'class ASuite { io.circe.parser.parse(t) }\n')
        self.write('tools/src/main/scala/T.scala', 'object T { io.circe.parser.parse(t) }\n')
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn(MAIN, out)
        self.assertNotIn('ASuite', out)
        self.assertNotIn('T.scala', out)

    def test_a_listed_use_passes_and_the_count_is_exact(self):
        self.write(MAIN, 'object A { io.circe.parser.parse(t) }\n')
        self.allow({MAIN: {'count': 1, 'reason': 'not-reference', 'note': 'a document no reference node reads'}})
        self.assertEqual(self.run_check()[0], 0)
        self.allow({MAIN: {'count': 2, 'reason': 'not-reference', 'note': 'a document no reference node reads'}})
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('lower or remove', out)
        self.write(MAIN, 'object A { io.circe.parser.parse(t); io.circe.parser.parse(u); io.circe.jawn.parse(v) }\n')
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('AesonFile', out)

    def test_an_entry_names_its_reason_and_a_gap_its_issue(self):
        self.write(MAIN, 'object A { io.circe.parser.parse(t) }\n')
        self.allow({MAIN: {'count': 1, 'reason': 'gap', 'note': 'a file the reference reads with aeson'}})
        code, out = self.run_check()
        self.assertEqual(code, 1)
        self.assertIn('open issue', out)
        self.allow({MAIN: {'count': 1, 'reason': 'convenient', 'note': 'x'}})
        self.assertIn('the reason is one of', self.run_check()[1])
        self.allow({MAIN: {'count': 1, 'reason': 'gap', 'issue': 7, 'note': 'a file the reference reads with aeson'}})
        self.assertEqual(self.run_check()[0], 0)

    def test_the_repository_passes(self):
        out = io.StringIO()
        with redirect_stdout(out):
            self.assertEqual(readers.main([]), 0, out.getvalue())


if __name__ == '__main__':
    unittest.main()
