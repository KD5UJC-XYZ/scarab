#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""No wildcard export in main Scala sources: an `export` names each member it forwards (#1688).

The forwarders of `export store.{promoteToImmutable as _, *}` were emitted in an order that changed from one
compilation to the next, so two builds of the same commit gave different class files and the release
candidate's reproducibility check failed (`scripts/reproducible_build.py`). Naming the members keeps the order
of the source; a member the exported type gains and the list lacks leaves the class abstract, which does not
compile, so a named list forwards everything a wildcard would have. This guard refuses an `export` clause of a
main source with a wildcard selector (`*`, or `_` as Scala 3 also reads it) or a `given` selector, bare or
by type, which forwards every given it matches, with comments and string literals
removed as `check_imperative` removes them.

    python3 scripts/check_wildcard_exports.py

Pure standard library.
"""
from __future__ import annotations

from pathlib import Path
import re
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
from check_imperative import code  # noqa: E402

ROOT = Path(__file__).resolve().parents[1]
# the keyword `given`, not an identifier that starts with it: Scala's identifiers take `$` as a letter
GIVEN = re.compile(r'given(?![\w$])')
EXPORT = re.compile(r'(?<![\w.`])export\b')


def clause(text: str, i: int) -> str:
    """The export clause that starts at `i`, after the keyword: to the end of its statement, a line break not
    after a comma, `;` or a closing brace outside the selector braces it holds."""
    depth, j, n = 0, i, len(text)
    while j < n:
        c = text[j]
        if c == '`':
            end = text.find('`', j + 1)
            j = n if end < 0 else end + 1
            continue
        if c == '{':
            depth += 1
        elif c == '}':
            if depth == 0:
                break
            depth -= 1
        elif depth == 0 and c == ';':
            break
        elif depth == 0 and c == '\n' and not text[i:j].rstrip().endswith(','):
            # a comma at the end of a line continues the clause on the next (Scala's `commaSeparated`)
            break
        j += 1
    return text[i:j]


def split(text: str, separator: str) -> list[str]:
    """`text` split at `separator` outside braces and backquotes."""
    parts, depth, quoted, start = [], 0, False, 0
    for k, c in enumerate(text):
        if c == '`':
            quoted = not quoted
        elif not quoted and c == '{':
            depth += 1
        elif not quoted and c == '}':
            depth -= 1
        elif not quoted and depth == 0 and c == separator:
            parts.append(text[start:k])
            start = k + 1
    parts.append(text[start:])
    return [part.strip() for part in parts]


def wild(selector: str) -> bool:
    """A selector that forwards members it does not name: `*`, `_` (a wildcard in Scala 3) or a given
    selector, bare or by type, which forwards every given it matches."""
    return selector in ('*', '_') or GIVEN.match(selector) is not None


def wildcard(expression: str) -> bool:
    """Whether an export expression (`path.selector` or `path.{selectors}`) forwards by wildcard."""
    path = split(expression, '.')
    # an unbraced given selector takes the rest of the expression as its type, dots included
    if any(GIVEN.match(segment) for segment in path[1:]):
        return True
    last = path[-1] if len(path) > 1 else ''
    if last.startswith('{') and last.endswith('}'):
        return any(wild(s) for s in split(last[1:-1], ','))
    return wild(last)


def wildcards(source: str) -> list[int]:
    """The 1-based lines of `source` where an export clause forwards by wildcard."""
    text = code(source)
    return [text.count('\n', 0, match.start()) + 1 for match in EXPORT.finditer(text)
            if any(wildcard(e) for e in split(clause(text, match.end()), ',') if e)]


def main_sources(root: Path) -> list[str]:
    listed = subprocess.run(['git', '-C', str(root), 'ls-files', '*.scala'], check=True, capture_output=True,
                            text=True).stdout.split()
    # `tools` (programs run by hand) and `warts` (compiler checks) are outside main, as in check_imperative
    return sorted(p for p in listed if '/src/main/' in p and '/src_managed/' not in p
                  and not p.startswith(('tools/', 'warts/')))


def main(argv: list[str] | None = None, root: Path = ROOT) -> int:
    if argv:
        print(__doc__)
        return 2
    sources = main_sources(root)
    found = [(path, line) for path in sources
             for line in wildcards((root / path).read_text(encoding='utf-8'))]
    if found:
        print('wildcard exports in main sources (name each member; a wildcard export did not compile '
              'reproducibly, #1688):')
        print('\n'.join(f'  {path}:{line}' for path, line in found))
        return 1
    print(f'wildcard-export check passes: {len(sources)} main sources, every export names its members')
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
