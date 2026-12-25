#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""A file the reference reads with aeson is not read with circe's parser (REF-10, issue 1572).

circe's parser and aeson's differ on input a reference node refuses or reads otherwise: a repeated key, invalid
UTF-8, an escaped unpaired surrogate, deep nesting, a number's text (the list is in
docs/compatibility/native-genesis-start.md, "JSON files read as aeson reads them"). A JSON file the reference reads
with aeson is read through `AesonFile` (ledger), aeson's grammar, instead. This guard counts, per main Scala source
of every module but `tools` (which follows the rules of tests, TOOL-2), the uses of circe's text parsers, with
comments and the text of string literals removed first (`check_imperative.code`):

- a reference to `io.circe.parser` or `io.circe.jawn`, in an import or a qualified call, with `io.circe` written out or
  through a name it was imported as (`import io.circe as c`, then `c.parser`);
- `parser` or `jawn` among the selectors of an import from `io.circe` (`import io.circe.{Json, parser}`), or brought
  in by a wildcard import of `io.circe`, and each use of the name it binds (`parser.parse(text)`); a `parser` that
  no such import binds is someone else's and does not count;
- each use of a member imported from `io.circe.parser` or `io.circe.jawn` (`import io.circe.parser.decode`, then
  `decode[A](text)`, or `paths.map(decode[A])` that passes it as a function), by its name or the name it was
  imported as. A wildcard import of either counts the use of any
  name that starts with `parse`, `decode` or `finishDecode`, and of `parser`, `JawnParser` and `CirceSupportParser`.
  A prefix, not a list, so that a reader the list missed fails closed: circe-jawn 0.14.16's public readers are
  `parse`, `decode` and `decodeAccumulating` with the `ByteBuffer`, `ByteArray`, `CharSequence`, `File`, `Path` and
  `Channel` forms of each (`JawnParser.scala` and the JVM's `JawnParserPlatform.scala` at circe v0.14.16), and
  `io.circe.parser`'s are `parse`, `decode`, `decodeAccumulating` and `parser`.

An import ends at a line break or a `;` outside selector braces, and a backticked identifier is the name it holds. A
use matched by more than one of these counts once. The guard reads imports, not scopes: a local name that shadows an
imported `parser`, or a name of a wildcard import's prefixes, still counts. That errs towards a failure, which the
change resolves by renaming the local name.

The counts are compared with the allowlist `docs/data/json-readers.json`, where each file that may use circe's parser
has its count and its reason, one of:

- `yaml`: a file the reference reads with the `yaml` package, not aeson's parser (the node configuration);
- `not-reference`: a document no reference node reads (a Mithril aggregator's answers, its ancillary manifest);
- `gap`: a file the reference reads with aeson that is not moved yet, with the open issue that tracks it (`issue`).

A file not on the list must have no use; a listed file must have exactly its count, so a new use fails and a use
removed fails until the change also lowers or removes the entry. The list only shrinks.

    python3 scripts/check_json_readers.py

Pure standard library.
"""
from __future__ import annotations

from pathlib import Path
import json
import re
import subprocess
import sys
import unicodedata

sys.path.insert(0, str(Path(__file__).resolve().parent))
from check_imperative import code  # noqa: E402

ROOT = Path(__file__).resolve().parents[1]
ALLOWLIST = 'docs/data/json-readers.json'
REASONS = ('yaml', 'not-reference', 'gap')
IDENT = r'[^\W\d]\w*'  # letters of any alphabet, as Scala's
MODULES = ('parser', 'jawn')
# the names a wildcard import of `io.circe.parser` or `io.circe.jawn` brings in that read text: every reader's name
# starts with one of these prefixes, or is one of these names
WILDCARD = r'(?:parse|decode|finishDecode)\w*|parser|JawnParser|CirceSupportParser'
# an import ends at a line break or a `;` outside selector braces
IMPORT = re.compile(r'\bimport\s+((?:[^\n;{]|\{[^}]*\})+)')
RENAME = re.compile(rf'^({IDENT})=>({IDENT})$')
BACKTICKED = re.compile(r'`([^`\n]+)`')
WORD = re.compile(r'\w')
# words the patterns of this guard read as syntax, which between backticks are names
SYNTAX = ('import', 'as', 'def', 'val', 'var', '_')


def bare(source: str) -> str:
    """`source` with each backticked identifier as the bare one that names the same thing (`` `base` `` is `base`). One
    that has no bare form (`` `my parser` ``, `` `import` ``) becomes a made-up name, the same at each of its uses. A
    backtick ends the word it touches (``then`base` ``), so a space takes its place there. A combining mark, which Scala
    takes within a name and `\\w` does not, becomes letters."""
    source = ''.join(f'u{ord(c):x}' if unicodedata.category(c) in ('Mn', 'Mc') else c for c in source)

    def name(match: re.Match[str]) -> str:
        text = match.group(1)
        held = text if re.fullmatch(IDENT, text) and text not in SYNTAX else f'backticked_{text.encode().hex()}'
        before, after = source[match.start() - 1:match.start()], source[match.end():match.end() + 1]
        return (' ' if WORD.fullmatch(before) else '') + held + (' ' if WORD.fullmatch(after) else '')
    return BACKTICKED.sub(name, source)


def dotted(path: str) -> str:
    return re.sub(r'\s', '', path)


def selectors(text: str) -> list[tuple[str, str]]:
    """The selectors of one import clause's braces or last segment, each with the name it binds."""
    found = []
    for item in text.split(','):
        item = item.strip()
        rename = RENAME.match(item)
        if rename:
            found.append((rename.group(1), rename.group(2)))
        elif re.fullmatch(IDENT, item) or item in ('*', '_'):
            found.append((item, item))
    return found


def clauses(source: str) -> list[tuple[str, list[tuple[str, str]]]]:
    """Each imported clause as (the path before its last segment, its selectors)."""
    found = []
    for match in IMPORT.finditer(source):
        # one import may list clauses separated by commas outside braces
        for clause in re.split(r',(?![^{]*\})', match.group(1)):
            # a rename (`parse as base`, `parse => base`) is read while its white space still sets `as` apart from a
            # name that holds those letters (`base`)
            clause = dotted(re.sub(r'\s+as\s+|\s*=>\s*', '=>', clause))
            if '{' in clause:
                path, _, rest = clause.partition('.{')
                found.append((path, selectors(rest.rstrip('}'))))
            elif '.' in clause:
                path, _, last = clause.rpartition('.')
                found.append((path, selectors(last)))
            else:
                found.append(('', selectors(clause)))
    return found


def count(text: str) -> int:
    """The uses of circe's text parsers in a Scala source."""
    # `_root_.io.circe` names the package `io.circe` names, in an import and in a qualified call alike
    source = re.sub(r'(?<![\w.])_root_\s*\.\s*', '', bare(code(text)))
    imports = clauses(source)
    # the names `io.circe` goes by: written out, or as imported (`import io.circe as c`, `import io.{circe as c}`)
    circe = {'io.circe'} | {bound for path, sel in imports if path == 'io' for name, bound in sel
                            if name == 'circe'}
    total = 0
    modules: set[str] = set()
    for path, sel in imports:
        if path in circe:
            for name, bound in sel:
                if name in MODULES:
                    total += 1
                    modules.add(bound)
                elif name in ('*', '_'):
                    modules.update(MODULES)
    # a member imported from a parser module, named through `io.circe` or through a name the module was imported as
    paths = {f'{c}.{m}' for c in circe for m in MODULES} | modules
    members: set[str] = set()
    wildcard = False
    for path, sel in imports:
        if path in paths:
            for name, bound in sel:
                if name in ('*', '_'):
                    wildcard = True
                else:
                    members.add(bound)
    body = IMPORT.sub('', source)
    # each use counts once, where it starts, however many of the patterns below match it
    starts: set[int] = set()
    prefixes = '|'.join(re.escape(c).replace(r'\.', r'\s*\.\s*') for c in sorted(circe))
    qualified = re.compile(rf'(?<![\w.])(?:{prefixes})\s*\.\s*(?:parser|jawn)\b')
    starts.update(m.start() for m in qualified.finditer(body))
    if modules:
        uses = re.compile(rf'(?<![\w.])(?:{"|".join(map(re.escape, sorted(modules)))})\s*\.\s*{IDENT}')
        starts.update(m.start() for m in uses.finditer(body))
    names = [re.escape(m) for m in sorted(members)] + ([WILDCARD] if wildcard else [])
    if names:
        # any reference to an imported reader: a call (`decode[A](text)`), a member of the value it names
        # (`parser.parse(text)`) or the reader passed as a function (`paths.map(parsePath)`); a definition of the
        # name is not a use
        refs = re.compile(rf'(?<![\w.])(?<!def )(?<!val )(?<!var )(?:{"|".join(names)})(?!\w)')
        starts.update(m.start() for m in refs.finditer(body))
    total += len(starts)
    return total


def main_sources(root: Path) -> list[str]:
    listed = subprocess.run(['git', '-C', str(root), 'ls-files', '*.scala'], check=True, capture_output=True,
                            text=True).stdout.split()
    return sorted(p for p in listed if '/src/main/' in p and not p.startswith('tools/'))


def current(root: Path) -> dict[str, int]:
    found = {path: count((root / path).read_text(encoding='utf-8')) for path in main_sources(root)}
    return {path: n for path, n in found.items() if n}


def entry_problems(path: str, entry: object) -> list[str]:
    if not isinstance(entry, dict):
        return [f'{path}: an entry is an object with a count, a reason and a note']
    found = []
    if not isinstance(entry.get('count'), int) or entry['count'] < 1:
        found.append(f'{path}: the count is a positive whole number')
    if entry.get('reason') not in REASONS:
        found.append(f'{path}: the reason is one of {", ".join(REASONS)}')
    if entry.get('reason') == 'gap' and not isinstance(entry.get('issue'), int):
        found.append(f'{path}: a gap names the open issue that tracks it (issue)')
    if not isinstance(entry.get('note'), str) or not entry['note'].strip():
        found.append(f'{path}: the note says which file it reads and how the reference reads it')
    return found


def check(now: dict[str, int], allowed: dict[str, object]) -> list[str]:
    """What is wrong, one line each; nothing when the tree and the list agree."""
    problems = [p for path in sorted(allowed) for p in entry_problems(path, allowed[path])]
    for path in sorted(set(now) | set(allowed)):
        entry = allowed.get(path)
        was = entry.get('count', 0) if isinstance(entry, dict) else 0
        is_now = now.get(path, 0)
        if is_now > was:
            problems.append(f'{path}: {is_now} uses of circe\'s parser, {was} allowed: read a file the reference reads '
                            f'with aeson through AesonFile (REF-10)')
        elif is_now < was:
            problems.append(f'{path}: {is_now} uses of circe\'s parser, {was} allowed: lower or remove its entry in '
                            f'{ALLOWLIST}')
    return problems


def main(argv: list[str] | None = None, root: Path = ROOT) -> int:
    del argv
    try:
        allowed = json.loads((root / ALLOWLIST).read_text())['files']
    except (OSError, ValueError, KeyError) as e:
        print(f'{ALLOWLIST} is not readable: {e}')
        return 1
    now = current(root)
    problems = check(now, allowed)
    if problems:
        print('circe\'s parser outside its allowlist (REF-10, docs/design-rules.md):')
        print('\n'.join('  ' + line for line in problems))
        return 1
    print(f'JSON reader check passes: {sum(now.values())} uses of circe\'s parser in {len(now)} listed main sources')
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
