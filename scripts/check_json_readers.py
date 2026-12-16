#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""A file the reference reads with aeson is not read with circe's parser (REF-10, issue 1572).

circe's parser and aeson's differ on input a reference node refuses or reads otherwise: a repeated key, invalid
UTF-8, an escaped unpaired surrogate, deep nesting, a number's text (the list is in
docs/compatibility/native-genesis-start.md, "JSON files read as aeson reads them"). A JSON file the reference reads
with aeson is read through `AesonFile` (ledger), aeson's grammar, instead. This guard counts, per main Scala source
of every module but `tools` (which follows the rules of tests, TOOL-2), the uses of circe's text parsers, with
comments and the text of string literals removed first (`check_imperative.code`):

- a reference to `io.circe.parser` or `io.circe.jawn`, in an import or a qualified call;
- `parser` or `jawn` among the selectors of an `import io.circe.{...}`;
- a call `parser.parse...` or `parser.decode...` (or `jawn.`) on a name imported that way, not counted again when it
  is written `io.circe.parser.parse`.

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

sys.path.insert(0, str(Path(__file__).resolve().parent))
from check_imperative import code  # noqa: E402

ROOT = Path(__file__).resolve().parents[1]
ALLOWLIST = 'docs/data/json-readers.json'
REASONS = ('yaml', 'not-reference', 'gap')
QUALIFIED = re.compile(r'\bio\s*\.\s*circe\s*\.\s*(?:parser|jawn)\b')
SELECTORS = re.compile(r'\bimport\s+io\s*\.\s*circe\s*\.\s*\{([^}]*)\}')
SELECTED = re.compile(r'\b(?:parser|jawn)\b')
CALL = re.compile(r'(?<![.\w])(?:parser|jawn)\s*\.\s*(?:parse|decode)\w*')


def count(text: str) -> int:
    """The uses of circe's text parsers in a Scala source."""
    source = code(text)
    selected = sum(len(SELECTED.findall(m.group(1))) for m in SELECTORS.finditer(source))
    return len(QUALIFIED.findall(source)) + selected + len(CALL.findall(source))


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
