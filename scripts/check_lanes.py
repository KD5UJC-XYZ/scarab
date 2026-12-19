#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The catalogue of the lanes' edges holds what the compiler cannot (ADR 0029, issue 1147).

The compiler holds what types can express: a critical component is given only nominal capabilities, whose
constructors are private to their certified interpreter's package. This guard reads the catalogue,
`docs/data/lane-edges.json`, and refuses what the types cannot show:

- a type whose parents (after `extends`, its type and value arguments aside) include `NonWaiting` without an entry,
  by its qualified name, naming its non-waiting laws, or an entry whose type no main source declares so; each law is
  a `test` or `property` declared in a tracked Scala test source;
- a type that extends `MustDeliver` without an entry of kind must-deliver with its decision or a Gap's issue number
  (not both), or an entry whose type no main source declares so;
- an allowed in-memory lock without its decision and the suite that shows it is held only for in-memory steps;
- an entry named twice, and an import that renames a marker, which the search would not follow;
- in a critical component's sources (`critical`), a call that can wait that `allowed` does not list, by an edge, a
  lock or a capability of the catalogue, with its exact count per source: an operation (`blocking`,
  `interruptible`, `offer`, `take`, `acquire`, `permit`, `lock`) keyed by its receiver as written (`F.blocking`,
  `queue.offer`), so that an allowed call is not swapped for another of the same name, and each mention, outside
  imports, of a type whose values wait (`Deferred`, `Mutex`, `Semaphore`, `Queue`, ...), since a `Deferred`'s `get`
  cannot be told from a `Ref`'s by its text.

The search is lexical, on the code with comments and the text of string literals removed
(`check_imperative.code`); review covers what it misses, such as a waiting value whose type is written in another
source.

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
MARKERS = ('NonWaiting', 'MustDeliver')
NON_WAITING_KINDS = ('lossy', 'bounded')
# the operations that can wait, each counted with its receiver (`F.blocking`, `queue.offer`), so that an allowance
# names the site's receiver and an allowed call cannot be swapped for another of the same name
OPERATIONS = ('blocking', 'interruptible', 'interruptibleMany', 'offer', 'take', 'acquire', 'permit', 'lock')
CALL = re.compile(r'\b([A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*)\.(' + '|'.join(OPERATIONS) + r')\b')
# the types whose values wait (a `Deferred`'s `get`, a lock's or a queue's operations): each mention outside an import
TYPES = ('Deferred', 'Mutex', 'Semaphore', 'Queue', 'CountDownLatch', 'CyclicBarrier')
TYPE = re.compile(r'\b(' + '|'.join(TYPES) + r')\b')
DECLARATION = re.compile(r'\b(?:class|trait|object|enum)\s+([A-Za-z_]\w*)')
PACKAGE = re.compile(r'^\s*package\s+([\w.]+)', re.M)
TEST = r'\b(?:test|property)\(\s*"{name}"'


def tracked(root: Path) -> set[str]:
    return set(subprocess.run(['git', '-C', str(root), 'ls-files'], check=True, capture_output=True,
                              text=True).stdout.split())


def main_sources(files: set[str]) -> list[str]:
    return sorted(p for p in files if p.endswith('.scala') and '/src/main/' in p and not p.startswith('tools/'))


def header(body: str, i: int) -> str:
    """The header of the declaration whose name ends at `i`: up to its body (`{`, `=`, or a `:` that ends a
    line), or up to a line break after which no `extends`, `with` or `,` continues it."""
    depth, n, start = 0, len(body), i
    while i < n:
        c = body[i]
        if c in '([':
            depth += 1
        elif c in ')]':
            depth -= 1
        elif depth == 0:
            if c in '{=':
                break
            if c == ':' and body[i + 1:].split('\n', 1)[0].strip() == '':
                break
            if c == '\n':
                rest, before = body[i + 1:].lstrip(), body[start:i].rstrip()
                continued = before.endswith(',') or re.search(r'\b(?:extends|with)$', before)
                if not continued and not re.match(r'(?:extends|with|derives)\b|,', rest):
                    break
        i += 1
    return body[start:i]


def split_top(text: str) -> list[str]:
    """`text` split at `with` and `,` outside brackets and parentheses."""
    parts, depth, current, i = [], 0, [], 0
    while i < len(text):
        c = text[i]
        if c in '([':
            depth += 1
        elif c in ')]':
            depth -= 1
        if depth == 0 and (c == ',' or re.match(r'\bwith\b', text[i:]) and (i == 0 or not text[i - 1].isalnum())):
            parts.append(''.join(current))
            current = []
            i += 1 if c == ',' else 4
            continue
        current.append(c)
        i += 1
    parts.append(''.join(current))
    return parts


def parents(head: str) -> list[str]:
    """The simple names of the parents in a declaration's header: their type and value arguments removed."""
    depth, at = 0, -1
    for match in re.finditer(r'[(\[\])]|\bextends\b', head):
        token = match.group(0)
        if token in '([':
            depth += 1
        elif token in ')]':
            depth -= 1
        elif depth == 0:
            at = match.end()
            break
    if at < 0:
        return []
    listed = re.split(r'\bderives\b', head[at:])[0]
    names = []
    for part in split_top(listed):
        plain = re.sub(r'\[[^\[\]]*\]|\([^()]*\)', '', part)
        while plain != (simpler := re.sub(r'\[[^\[\]]*\]|\([^()]*\)', '', plain)):
            plain = simpler
        words = plain.strip().split()
        if words:
            names.append(words[0].split('.')[-1])
    return names


def declared(text: str) -> dict[str, set[str]]:
    """Per marker, the qualified names of the types in `text` that list it among their parents."""
    body = code(text)
    package = '.'.join(PACKAGE.findall(body))
    found: dict[str, set[str]] = {m: set() for m in MARKERS}
    for match in DECLARATION.finditer(body):
        for marker in set(parents(header(body, match.end()))) & set(MARKERS):
            found[marker].add(f'{package}.{match.group(1)}' if package else match.group(1))
    return found


def renamed(text: str) -> list[str]:
    """The markers an import in `text` gives another name, which the search would not see."""
    body = code(text)
    return [m for m in MARKERS if re.search(rf'\b{m}\s*(?:=>|\bas\b)\s*\w', body)]


def waits(text: str) -> dict[str, int]:
    """The calls that can wait in `text`'s code, by receiver and operation, and the mentions of the types whose
    values wait, outside imports."""
    lines = [line for line in code(text).split('\n') if not line.lstrip().startswith('import')]
    body = '\n'.join(lines)
    found: dict[str, int] = {}
    for match in CALL.finditer(body):
        key = f'{match.group(1)}.{match.group(2)}'
        found[key] = found.get(key, 0) + 1
    for match in TYPE.finditer(body):
        found[match.group(1)] = found.get(match.group(1), 0) + 1
    return found


def allowable(call: str) -> bool:
    return call in TYPES or bool(re.fullmatch(r'[A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*\.(' + '|'.join(OPERATIONS) + ')',
                                              call))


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

    def text(value: object) -> bool:
        return isinstance(value, str) and value.strip() != ''

    def suite(where: str, law: object) -> None:
        if not (isinstance(law, dict) and text(law.get('suite')) and text(law.get('test'))):
            problems.append(f'{where}: a law or suite is {{"suite": path, "test": name}}')
            return
        if law['suite'] not in files or '/src/test/' not in law['suite'] or not law['suite'].endswith('.scala'):
            problems.append(f'{where}: suite {law["suite"]} is not a tracked Scala test source')
        elif not re.search(TEST.format(name=re.escape(law['test'])), (root / law['suite']).read_text(encoding='utf-8')):
            problems.append(f'{where}: {law["suite"]} declares no test "{law["test"]}"')

    ids: list[str] = []
    for entry in catalogue['capabilities']:
        where = f'capability {entry.get("type")}'
        ids.append(str(entry.get('type')))
        if entry.get('kind') not in NON_WAITING_KINDS:
            problems.append(f'{where}: kind is one of {", ".join(NON_WAITING_KINDS)}')
        if not text(entry.get('decision')):
            problems.append(f'{where}: no decision')
        if not entry.get('laws'):
            problems.append(f'{where}: no non-waiting law')
        for law in entry.get('laws', []):
            suite(where, law)
    for entry in catalogue['edges']:
        where = f'edge {entry.get("type")}'
        ids.append(str(entry.get('type')))
        if entry.get('kind') != 'must-deliver':
            problems.append(f'{where}: kind is must-deliver')
        gap = entry.get('gap')
        issue = isinstance(gap, int) and not isinstance(gap, bool) and gap > 0
        if text(entry.get('decision')) == issue or (gap is not None and not issue):
            problems.append(f'{where}: a decision, or a Gap\'s issue number, and not both')
        for law in entry.get('suites', []):
            suite(where, law)
        if text(entry.get('decision')) and not entry.get('suites'):
            problems.append(f'{where}: a decided edge names the suites that hold it')
    for entry in catalogue['locks']:
        where = f'lock {entry.get("id")}'
        if not text(entry.get('id')):
            problems.append('a lock without an id')
        ids.append(str(entry.get('id')))
        if entry.get('source') not in files:
            problems.append(f'{where}: source {entry.get("source")} is not a tracked file')
        if not text(entry.get('decision')):
            problems.append(f'{where}: no decision')
        if not entry.get('suites'):
            problems.append(f'{where}: no suite showing it is held only for in-memory steps')
        for law in entry.get('suites', []):
            suite(where, law)
    for name in sorted({i for i in ids if ids.count(i) > 1}):
        problems.append(f'{name} has more than one entry')

    found: dict[str, set[str]] = {m: set() for m in MARKERS}
    for source in sources:
        content = (root / source).read_text(encoding='utf-8')
        for marker in renamed(content):
            problems.append(f'{source} imports {marker} under another name, which this guard does not follow')
        for marker, names in declared(content).items():
            found[marker] |= names
    for marker, section, entries in (('NonWaiting', 'capabilities', catalogue['capabilities']),
                                     ('MustDeliver', 'edges', catalogue['edges'])):
        listed = {str(e.get('type')) for e in entries}
        for name in sorted(found[marker] - listed):
            problems.append(f'{name} extends {marker} but has no entry in {section}')
        for name in sorted(listed - found[marker]):
            problems.append(f'{section} lists {name}, which no main source declares as extending {marker}')

    allowed: dict[tuple[str, str], int] = {}
    for entry in catalogue['allowed']:
        key = (str(entry.get('source')), str(entry.get('call')))
        if entry.get('by') not in ids:
            problems.append(f'allowed {key[1]} in {key[0]}: by names no capability, edge or lock of the catalogue')
        if not allowable(key[1]):
            problems.append(f'allowed {key[1]} in {key[0]}: the call is a receiver and one of '
                            f'{", ".join(OPERATIONS)}, or one of {", ".join(TYPES)}')
        count = entry.get('count')
        if not isinstance(count, int) or isinstance(count, bool) or count < 1:
            problems.append(f'allowed {key[1]} in {key[0]}: count is a positive number')
            continue
        allowed[key] = allowed.get(key, 0) + count
    critical = [str(p) for p in catalogue['critical']]
    for source in critical:
        if source not in files:
            problems.append(f'critical source {source} is not a tracked file')
            continue
        calls = waits((root / source).read_text(encoding='utf-8'))
        for call in sorted(set(calls) | {c for (s, c) in allowed if s == source}):
            if calls.get(call, 0) != allowed.get((source, call), 0):
                problems.append(f'{source}: {calls.get(call, 0)} {call}, the catalogue allows '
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
