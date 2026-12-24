#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""A suite that starts a fiber extends `FailsOnUncaught` (TST-3, docs/design-rules.md, issue 1168).

The runtime reports the failure of a fiber nobody joined to its failure reporter, and the suite passes all the
same. `FailsOnUncaught` (in codec's test tree, which the tests of every module that starts a fiber depend on)
turns the report into a failed test. This guard reads every Scala source under a `src/test/` directory, finds the
places that start a fiber and refuses a suite that has one, in its class, its companion object or a test trait or
class it extends, without `FailsOnUncaught` among the types it extends, directly or not.

A fiber start is `x.start` with no argument list, `.startOn(`, `.background`, `.backgroundOn(`, `.supervise(`,
`F.start(` or `Concurrent[F].start(` and the like, and an `IO`'s `.unsafeRunAndForget()`. `start` is also a field (`era.start`), and the text does not tell
them apart by type, so `.start` counts where the code around it is that of an effect:

  * what follows is an effect's method or operator (`.start.flatMap`, `.start *>`); or
  * nothing follows on the expression, and it starts a line (`.start`, the last call of a chain), or it is called on a
    closed bracket (`f(x).start`) or on a method or a value that is named as an effect (`run.start`, `attempt.start`),
    or it ends a `<-` binding, or it is the first argument of a `make`.

Comments and the text of string literals are removed first (`check_imperative.code`). What the check misses:

  * a fiber started by a helper object or function that the suite calls (`Peers`, `NodeScope`): only what a suite
    inherits is followed;
  * a start on any other name outside a `<-` binding or a `make` (`val f = reload.start`), and one hidden behind
    another method;
  * an effect given to a `Dispatcher` (`dispatcher.unsafeRunAndForget(io)`);
  * whether the suite's fibers run on its own runtime. One started with `cats.effect.unsafe.implicits.global`, or in
    `TestControl`, is not seen by the trait either.

A field read on a closed bracket as a last word (`eras(0).start)`) is taken for a fiber; bind the value first.

A suite counts once. The counts are compared with the committed baseline `docs/data/uncaught-fiber-baseline.json`,
which only shrinks (`shrinking_baseline`).

    python3 scripts/check_uncaught_fibers.py                    check (the default)
    python3 scripts/check_uncaught_fibers.py --write-baseline   record lower counts; refuses any increase

Pure standard library.
"""
from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
import argparse
import re
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
from check_imperative import code  # noqa: E402
import shrinking_baseline  # noqa: E402

ROOT = Path(__file__).resolve().parents[1]
GUARD = 'FailsOnUncaught'
# the types that make a class a suite; the traits of the test trees that extend them are followed by name
MUNIT = frozenset(('CatsEffectSuite', 'DisciplineSuite', 'FunSuite', 'ScalaCheckEffectSuite', 'ScalaCheckSuite',
                   'Suite', GUARD))
BASELINE = shrinking_baseline.Baseline(
    path='docs/data/uncaught-fiber-baseline.json',
    sites='suites that start a fiber without FailsOnUncaught',
    refusal='a suite that starts a fiber extends FailsOnUncaught, so that a failure nobody joined fails it '
            '(TST-3, docs/design-rules.md#tst-3):',
    comment='suites that start a fiber and do not extend FailsOnUncaught (TST-3), per test source; written by '
            'scripts/check_uncaught_fibers.py --write-baseline, which refuses an increase. It only shrinks. '
            'LeiosStoreSuite waits for the work in flight on that file (#1168).')

EFFECT_METHODS = ('flatMap', 'flatTap', 'flatten', 'map', 'void', 'as', 'attempt', 'allocated', 'bracket',
                  'guarantee', 'onCancel', 'replicateA', 'replicateA_', 'timeout', 'uncancelable', 'use', 'whenA',
                  'unlessA', 'productL', 'productR', 'toResource')
FOLLOWED = re.compile(r'\s*(?:\.\s*(?:' + '|'.join(EFFECT_METHODS) + r')\b|\*>|<\*|>>|&>|<&)')
# the expression ends: a closing bracket, a comma, a semicolon or the end of the line with no operator after it
ENDS = re.compile(r'[ \t]*(?:[)\]},;]|\n|$)')
CONTINUED = re.compile(r'\s*\.')
# an argument list stands on the line of the name: a bracket that begins the next line is the next statement's
START = re.compile(r'\.\s*start\b(?![ \t]*[(\[])')
NAMED = re.compile(r'\.\s*(?:background\b|(?:backgroundOn|startOn|supervise)\s*\(|unsafeRunAndForget\s*\(\s*\))'
                   r'|\b(?:F|(?:Async|Concurrent|GenConcurrent|GenSpawn|GenTemporal|Spawn|Temporal)\s*'
                   r'\[[^\[\]\n]*\])\s*\.\s*start\s*\(')
BINDING = re.compile(r'<-[^\n]*$')
EFFECT_NAMED = re.compile(r'\b(?:attempt|cancel|drain|parSequence|parTupled|run|void)$')
MAKE = re.compile(r'\bmake\s*\(\s*[\w.]*$')
DECLARATION = re.compile(r'^(?:(?:private|protected|final|sealed|abstract|case|open)(?:\[\w+\])?\s+)*'
                         r'(class|trait|object)\s+(\w+)', re.MULTILINE)
PARENT = re.compile(r'(?:\bextends|\bwith|,)\s+([\w.]+)')
NESTED = re.compile(r'\([^()\[\]{}]*\)|\[[^()\[\]{}]*\]')


@dataclass(frozen=True)
class Type:
    """A top-level class, trait or object of a test source, its companion's fiber starts among its own."""
    path: str
    name: str
    kind: str
    line: int
    parents: tuple[str, ...]
    starts: bool


def is_fiber(text: str, begin: int, end: int) -> bool:
    """Whether the `.start` of `text[begin:end]` is an effect's and not a field."""
    if FOLLOWED.match(text, end):
        return True
    if not ENDS.match(text, end) or CONTINUED.match(text, end):
        return False
    line = text[text.rfind('\n', 0, begin) + 1:begin]
    return (not line.strip() or line.rstrip()[-1] in ')}' or BINDING.search(line) is not None
            or EFFECT_NAMED.search(line) is not None or MAKE.search(line) is not None)


def fiber_starts(text: str) -> list[int]:
    """The offsets of the fiber starts in code whose comments and literals are removed."""
    found = [m.start() for m in START.finditer(text) if is_fiber(text, m.start(), m.end())]
    return sorted(found + [m.start() for m in NAMED.finditer(text)])


def header(text: str, begin: int) -> str:
    """The rest of a declaration after its name, its bracketed parts removed: up to its body, or to a blank line or
    the next line at the margin, neither of which stands inside a declaration's header."""
    depth = 0
    for at in range(begin, len(text)):
        char = text[at]
        if char in '([':
            depth += 1
        elif char in ')]':
            depth -= 1
        elif depth == 0 and (char == '{' or (char == ':' and text[at + 1:at + 2] in ('\n', ''))
                             or (char == '\n' and re.match(r'\n(?:[ \t]*\n|[^\s)]|$)', text[at:at + 80]))):
            break
    else:
        at = len(text)
    flat, previous = text[begin:at], None
    while flat != previous:
        previous, flat = flat, NESTED.sub('', flat)
    return flat


def types(path: str, source: str) -> list[Type]:
    text = code(source)
    declared = list(DECLARATION.finditer(text))
    starts = fiber_starts(text)
    ends = [m.start() for m in declared[1:]] + [len(text)]
    starting = {m.group(2) for m, end in zip(declared, ends) if any(m.start() <= s < end for s in starts)}
    return [Type(path, m.group(2), m.group(1), text.count('\n', 0, m.start()) + 1,
                 tuple(p.rpartition('.')[2] for p in PARENT.findall(header(text, m.end()))),
                 m.group(2) in starting)
            for m in declared]


def unguarded(sources: dict[str, str]) -> shrinking_baseline.Sites:
    """The line of each suite that starts a fiber without `FailsOnUncaught`, by path."""
    every = [t for path, source in sources.items() for t in types(path, source) if t.kind != 'object']
    named: dict[str, list[Type]] = {}
    for t in every:
        named.setdefault(t.name, []).append(t)

    def ancestors(of: Type) -> tuple[set[str], list[Type]]:
        """The names of every type `of` extends, and the declarations of those in the test trees."""
        names, reached, pending = set(), [of], [of]
        while pending:
            for parent in pending.pop().parents:
                if parent not in names:
                    names.add(parent)
                    found = named.get(parent, [])
                    reached += found
                    pending += found
        return names, reached

    found: shrinking_baseline.Sites = {}
    for t in every:
        names, reached = ancestors(t)
        if t.kind == 'class' and names & MUNIT and GUARD not in names and any(r.starts for r in reached):
            found.setdefault(t.path, []).append(t.line)
    return found


def test_sources(root: Path) -> dict[str, str]:
    listed = subprocess.run(['git', '-C', str(root), 'ls-files', '*.scala'], check=True, capture_output=True,
                            text=True).stdout.split()
    return {p: (root / p).read_text(encoding='utf-8') for p in sorted(listed)
            if '/src/test/' in p and (root / p).is_file()}


def main(argv: list[str] | None = None, root: Path = ROOT) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    parser.add_argument('--write-baseline', action='store_true', help='record lower counts; refuses any increase')
    args = parser.parse_args(argv)
    return shrinking_baseline.check(root, BASELINE, unguarded(test_sources(root)), args.write_baseline)


if __name__ == '__main__':
    sys.exit(main())
