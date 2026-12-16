#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""A decision that differs between reference builds is an exhaustive match, never an equality test (REF-9, #1002).

`if build == ReferenceBuild.Release11_1 then a else b` puts every other build on the `else` side without naming it:
a build added later takes that side silently, and no warning shows the places where it must choose. A `match` on
the build that names every case (`case ReferenceBuild.Release11_2 | ReferenceBuild.Leios => b`) is checked for
exhaustiveness by the compiler, so each such place is a compile error until it chooses.

This guard refuses, in the Scala sources under `src/main` of every module but `tools` and `warts` (REF-9's scope,
*main*), an equality test with a case of the `ReferenceBuild` enum: `==`, `!=`, `eq`, `ne` and `equals`, on either
side, as an operator or as a method call (`ReferenceBuild.Leios.equals(build)`, `build.eq(ReferenceBuild.Leios)`).
A case is written `ReferenceBuild.<case>`, or by its name alone in a file that imports it (`import
ReferenceBuild.Leios`, `ReferenceBuild.{Leios, ...}` or `ReferenceBuild.*`). The cases are read from the enum's
source (`CASES_SOURCE`), so another member of the companion, such as `ReferenceBuild.Pins` or
`ReferenceBuild.Default`, is not one. Comments and the text of string literals are removed first
(`check_imperative.code`). The guard reads text, not types: a wildcard arm (`case _`) in a match on the build, a
comparison through a collection or a helper (`Set(ReferenceBuild.Leios).contains(build)`) and one through a value
bound to a case are not seen; review catches them.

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
CASES_SOURCE = 'protocol/src/main/scala/xyz/kd5ujc/scarab/protocol/ReferenceBuild.scala'
OUT_OF_SCOPE = ('tools/', 'warts/')
OPERATOR = r'(?:==|!=|\beq\b|\bne\b|\bequals\b)'


def build_cases(root: Path = ROOT) -> tuple[str, ...]:
    """The cases of `enum ReferenceBuild`, as its source declares them (`  case Name` in the enum's body)."""
    cases, inside = [], False
    for line in (root / CASES_SOURCE).read_text(encoding='utf-8').splitlines():
        if line.startswith('enum ReferenceBuild'):
            inside = True
        elif inside and line[:1].isalpha():
            break
        elif inside and (m := re.fullmatch(r'  case ([A-Z]\w*)\s*', line)):
            cases.append(m.group(1))
    if not cases:
        raise SystemExit(f'check_build_matches: no case of enum ReferenceBuild found in {CASES_SOURCE}')
    return tuple(cases)


def imported(source: str, cases: tuple[str, ...]) -> dict[str, str]:
    """The names `source` gives the cases it imports from `ReferenceBuild` (a case renamed with `as` or `=>`
    under its new name), each with its case; for a wildcard import every case not otherwise selected in the same
    import, under its own name."""
    names: dict[str, str] = {}
    pattern = r'\bimport\s+[\w.]*\bReferenceBuild\s*\.\s*(\{[^}]*\}|\*|_|[A-Z]\w*(?:\s+as\s+\w+)?)'
    for m in re.finditer(pattern, source):
        selectors = [re.split(r'\s*(?:=>|\bas\b)\s*', s.strip()) for s in m.group(1).strip('{}').split(',')]
        selected = {parts[0] for parts in selectors}
        for parts in selectors:
            original, alias = parts[0], (parts[1] if len(parts) > 1 else parts[0])
            if original in ('*', '_', 'given'):
                names.update({case: case for case in cases if case not in selected})
            elif original in cases and alias != '_':
                names[alias] = original
    return names


def findings(text: str, cases: tuple[str, ...] | None = None) -> list[tuple[int, str]]:
    """(line, build case) of each equality test with a case of `ReferenceBuild` in `text`."""
    cases = cases if cases is not None else build_cases()
    source = code(text)
    names = imported(source, cases)
    qualified = r'(?:\b[a-z]\w*\s*\.\s*)*\bReferenceBuild\s*\.\s*(?P<{g}>' + '|'.join(map(re.escape, cases)) + r')\b'
    bare = (r'|(?<![\w.])(?P<{g}b>' + '|'.join(map(re.escape, sorted(names, key=len, reverse=True))) + r')\b'
            if names else '')
    case = '(?:' + qualified + bare + ')'
    # after an operator a case ends the operand (`ReferenceBuild.Leios.name` is not the build); before one it may be
    # the receiver of a method call (`ReferenceBuild.Leios.equals(build)`)
    test = re.compile(OPERATOR + r'\s*\(?\s*' + case.format(g='r') + r'(?!\s*[.(\[])'
                      + '|' + case.format(g='l') + r'\s*\.?\s*' + OPERATOR)
    found = []
    for m in test.finditer(source):
        name = next(v for v in m.groupdict().values() if v)
        found.append((source.count('\n', 0, m.start()) + 1, names.get(name, name) if name not in cases else name))
    return found


def main_sources(root: Path) -> list[str]:
    listed = subprocess.run(['git', '-C', str(root), 'ls-files', '*.scala'], check=True, capture_output=True,
                            text=True).stdout.split()
    return sorted(p for p in listed if '/src/main/' in p and not p.startswith(OUT_OF_SCOPE))


def main(argv: list[str] | None = None, root: Path = ROOT, cases: tuple[str, ...] | None = None) -> int:
    del argv
    cases = cases if cases is not None else build_cases(root)
    found = [f'{path}:{line}: compares the build with ReferenceBuild.{case}'
             for path in main_sources(root)
             for line, case in findings((root / path).read_text(encoding='utf-8'), cases)]
    if found:
        print('a decision between reference builds is an exhaustive match on the build that names every case, '
              'never an equality test (REF-9 in docs/design-rules.md):')
        print('\n'.join('  ' + line for line in found))
        return 1
    print('build match check passes: no equality test with a reference build in src/main')
    return 0


if __name__ == '__main__':
    sys.exit(main())
