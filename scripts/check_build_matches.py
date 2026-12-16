#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""A decision that differs between reference builds is an exhaustive match, never an equality test (REF-9, #1002).

`if build == ReferenceBuild.Release11_1 then a else b` puts every other build on the `else` side without naming it:
a build added later, or one whose pin moves, takes that side silently, and no warning shows the places where it
must choose. A `match` on the build that names every case (`case ReferenceBuild.Release11_2 | ReferenceBuild.Leios
=> b`) is checked for exhaustiveness by the compiler, so each such place is a compile error until it chooses.

This guard refuses, in the Scala sources under `src/main`, an equality test with a case of `ReferenceBuild`
(`==`, `!=`, `eq`, `ne` and `.equals`, on either side). Comments and the text of string literals are removed first
(`check_imperative.code`). `ReferenceBuild.Default` may be compared: that asks whether a value is the default, not
which build's behaviour to take. A wildcard arm (`case _`) in a match on the build is not seen; review catches it.

    python3 scripts/check_build_matches.py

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
CASE = r'ReferenceBuild\s*\.\s*(?!Default\b)([A-Z]\w*)\b(?!\s*\.)'
OPERATOR = r'(?:==|!=|\beq\b|\bne\b)'
TEST = re.compile(OPERATOR + r'\s*' + CASE + '|' + CASE + r'\s*' + OPERATOR + r'|\.\s*equals\s*\(\s*' + CASE)


def findings(text: str) -> list[tuple[int, str]]:
    """(line, build case) of each equality test with a case of `ReferenceBuild` in `text`."""
    source = code(text)
    return [(source.count('\n', 0, m.start()) + 1, next(g for g in m.groups() if g)) for m in TEST.finditer(source)]


def main_sources(root: Path) -> list[str]:
    listed = subprocess.run(['git', '-C', str(root), 'ls-files', '*.scala'], check=True, capture_output=True,
                            text=True).stdout.split()
    return sorted(p for p in listed if '/src/main/' in p)


def main(argv: list[str] | None = None, root: Path = ROOT) -> int:
    del argv
    found = [f'{path}:{line}: compares the build with ReferenceBuild.{case}'
             for path in main_sources(root)
             for line, case in findings((root / path).read_text(encoding='utf-8'))]
    if found:
        print('a decision between reference builds is an exhaustive match on the build that names every case, '
              'never an equality test (REF-9 in docs/design-rules.md):')
        print('\n'.join('  ' + line for line in found))
        return 1
    print('build match check passes: no equality test with a reference build in src/main')
    return 0


if __name__ == '__main__':
    sys.exit(main())
