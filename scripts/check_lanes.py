#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The catalogue of the lanes' edges holds what the compiler cannot (ADR 0029, issue 1147).

The compiler holds what types can express: a critical component is given only nominal capabilities, whose
constructors are private to their certified interpreter's package. This guard reads the catalogue,
`docs/data/lane-edges.json`, and refuses what the types cannot show:

- a capability that extends `NonWaiting` in a main source without an entry naming its non-waiting law, or an entry
  whose type no main source declares so; each law is a test, named in its suite, which must exist;
- a capability that extends `MustDeliver` without an entry of kind must-deliver with its decision or a Gap's issue,
  or an entry whose type no main source declares so;
- an allowed in-memory lock without the suite that shows it is held only for in-memory steps;
- in a critical component's sources (`critical`), a call that can wait (`blocking`, `interruptible`, a queue's
  `offer` or `take`, a `Mutex`, a `Semaphore`, a `Deferred`, a `lock`) that `allowed` does not list, by an edge, a
  lock or a capability of the catalogue, with its exact count per source.

The search is lexical, on the code with comments and the text of string literals removed
(`check_imperative.code`); review covers what it misses.

    python3 scripts/check_lanes.py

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
CATALOGUE = 'docs/data/lane-edges.json'
SECTIONS = ('critical', 'capabilities', 'edges', 'locks', 'allowed')
NON_WAITING_KINDS = ('lossy', 'bounded')
WAITS = {
    'blocking': re.compile(r'\bblocking\b'),
    'interruptible': re.compile(r'\binterruptible(?:Many)?\b'),
    'offer': re.compile(r'\.offer\b'),
    'take': re.compile(r'\.take\b'),
    'Mutex': re.compile(r'\bMutex\b'),
    'Semaphore': re.compile(r'\bSemaphore\b'),
    'Deferred': re.compile(r'\bDeferred\b'),
    'lock': re.compile(r'\.lock\b'),
}
DECLARATION = re.compile(r'\b(?:class|trait|object|enum)\s+(\w+)')
# what may stand between `extends` and the marker: the other parents, their type and value arguments, `with`
PARENTS = re.compile(r'[\w\s\[\],.]*(?:\([^()]*\))?[\w\s\[\],.]*')
KEYWORDS = re.compile(r'\b(?:val|var|def|type|given|class|trait|object|enum|case)\b')


def tracked(root: Path) -> set[str]:
    return set(subprocess.run(['git', '-C', str(root), 'ls-files'], check=True, capture_output=True,
                              text=True).stdout.split())


def main_sources(files: set[str]) -> list[str]:
    return sorted(p for p in files if p.endswith('.scala') and '/src/main/' in p and not p.startswith('tools/'))


def extending(text: str, marker: str) -> set[str]:
    """The types whose header names `marker` among what they extend, in `text`'s code."""
    found = set()
    body = code(text)
    for match in re.finditer(rf'\b{marker}\b', body):
        line_start = body.rfind('\n', 0, match.start()) + 1
        if body[line_start:match.start()].lstrip().startswith('import'):
            continue
        if re.search(r'\b(?:class|trait|object|enum)\s+$', body[:match.start()]):
            continue
        before = list(DECLARATION.finditer(body, 0, match.start()))
        if not before:
            continue
        declared = before[-1]
        header = body[declared.end():match.start()]
        if not re.search(r'\bextends\b', header):
            continue
        parents = re.split(r'\bextends\b', header)[-1]
        if PARENTS.fullmatch(parents) and not KEYWORDS.search(parents):
            found.add(declared.group(1))
    return found


def declared(root: Path, sources: list[str], marker: str) -> set[str]:
    return {name for path in sources for name in extending((root / path).read_text(encoding='utf-8'), marker)}


def waits(text: str) -> dict[str, int]:
    body = code(text)
    return {call: n for call, pattern in WAITS.items() if (n := len(pattern.findall(body)))}


def check(root: Path) -> list[str]:
    problems: list[str] = []
    path = root / CATALOGUE
    if not path.is_file():
        return [f'{CATALOGUE} is missing']
    catalogue = json.loads(path.read_text())
    missing = [s for s in SECTIONS if not isinstance(catalogue.get(s), list)]
    if missing:
        return [f'{CATALOGUE}: no list {s}' for s in missing]
    files = tracked(root)
    sources = main_sources(files)

    def suite(where: str, law: object) -> None:
        if not (isinstance(law, dict) and isinstance(law.get('suite'), str) and isinstance(law.get('test'), str)):
            problems.append(f'{where}: a law or suite is {{"suite": path, "test": name}}')
            return
        if law['suite'] not in files:
            problems.append(f'{where}: suite {law["suite"]} is not a tracked file')
        elif f'"{law["test"]}"' not in (root / law['suite']).read_text(encoding='utf-8'):
            problems.append(f'{where}: {law["suite"]} has no test "{law["test"]}"')

    ids: set[str] = set()
    for entry in catalogue['capabilities']:
        where = f'capability {entry.get("type")}'
        ids.add(str(entry.get('type')))
        if entry.get('kind') not in NON_WAITING_KINDS:
            problems.append(f'{where}: kind is one of {", ".join(NON_WAITING_KINDS)}')
        if not entry.get('decision'):
            problems.append(f'{where}: no decision')
        if not entry.get('laws'):
            problems.append(f'{where}: no non-waiting law')
        for law in entry.get('laws', []):
            suite(where, law)
    for entry in catalogue['edges']:
        where = f'edge {entry.get("type")}'
        ids.add(str(entry.get('type')))
        if entry.get('kind') != 'must-deliver':
            problems.append(f'{where}: kind is must-deliver')
        decided, gap = bool(entry.get('decision')), entry.get('gap')
        if decided == isinstance(gap, int):
            problems.append(f'{where}: a decision, or a Gap\'s issue number, and not both')
        for law in entry.get('suites', []):
            suite(where, law)
        if decided and not entry.get('suites'):
            problems.append(f'{where}: a decided edge names the suites that hold it')
    for entry in catalogue['locks']:
        where = f'lock {entry.get("id")}'
        ids.add(str(entry.get('id')))
        if entry.get('source') not in files:
            problems.append(f'{where}: source {entry.get("source")} is not a tracked file')
        if not entry.get('suites'):
            problems.append(f'{where}: no suite showing it is held only for in-memory steps')
        for law in entry.get('suites', []):
            suite(where, law)

    for marker, section, entries in (('NonWaiting', 'capabilities', catalogue['capabilities']),
                                     ('MustDeliver', 'edges', catalogue['edges'])):
        found = declared(root, sources, marker)
        listed = {str(e.get('type')) for e in entries}
        for name in sorted(found - listed):
            problems.append(f'{name} extends {marker} but has no entry in {section}')
        for name in sorted(listed - found):
            problems.append(f'{section} lists {name}, which no main source declares as extending {marker}')

    allowed: dict[tuple[str, str], int] = {}
    for entry in catalogue['allowed']:
        key = (str(entry.get('source')), str(entry.get('call')))
        if entry.get('by') not in ids:
            problems.append(f'allowed {key[1]} in {key[0]}: by names no capability, edge or lock of the catalogue')
        if key[1] not in WAITS:
            problems.append(f'allowed {key[1]} in {key[0]}: the call is one of {", ".join(WAITS)}')
        if not isinstance(entry.get('count'), int) or entry['count'] < 1:
            problems.append(f'allowed {key[1]} in {key[0]}: count is a positive number')
            continue
        allowed[key] = allowed.get(key, 0) + entry['count']
    critical = [str(p) for p in catalogue['critical']]
    for source in critical:
        if source not in files:
            problems.append(f'critical source {source} is not a tracked file')
    for source in critical:
        if source not in files:
            continue
        found = waits((root / source).read_text(encoding='utf-8'))
        for call in sorted(set(found) | {c for (s, c) in allowed if s == source}):
            if found.get(call, 0) != allowed.get((source, call), 0):
                problems.append(f'{source}: {found.get(call, 0)} {call}, the catalogue allows '
                                f'{allowed.get((source, call), 0)}')
    for (source, call) in sorted(allowed):
        if source not in critical:
            problems.append(f'allowed {call} in {source}, which is not a critical source')
    return problems


def main(argv: list[str] | None = None, root: Path = ROOT) -> int:
    problems = check(root)
    if problems:
        print(f'the lanes\' catalogue ({CATALOGUE}) does not hold (ADR 0029):')
        print('\n'.join('  ' + p for p in problems))
        return 1
    catalogue = json.loads((root / CATALOGUE).read_text())
    print(f'lanes check passes: {len(catalogue["capabilities"])} non-waiting capabilities, '
          f'{len(catalogue["edges"])} must-deliver edges, {len(catalogue["locks"])} locks, '
          f'{len(catalogue["critical"])} critical sources')
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
