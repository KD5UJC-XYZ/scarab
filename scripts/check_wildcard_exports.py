#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""No wildcard export in main Scala sources: an `export` names each member it forwards (#1688).

The forwarders of `export store.{promoteToImmutable as _, *}` were emitted in an order that changed from one
compilation to the next, so two builds of the same commit gave different class files and the release
candidate's reproducibility check failed (`scripts/reproducible_build.py`). Naming the members keeps the order
of the source; a member the exported type gains and the list lacks leaves the class abstract, which does not
compile, so a named list forwards everything a wildcard would have. This guard refuses an `export` clause of a
main source whose selectors hold `*` or a bare `given` (every given), with comments and string literals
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
EXPORT = re.compile(
    r'(?m)^[ \t]*export\s+[\w`]+(?:\s*\.\s*[\w`]+)*?\s*\.\s*(\{[^}]*\}|\*|given\b)'
)


def wildcards(source: str) -> list[int]:
    """The 1-based lines of `source` where an export clause forwards by wildcard."""
    text = code(source)
    found = []
    for match in EXPORT.finditer(text):
        tail = match.group(1)
        selectors = [s.strip() for s in tail.strip('{}').split(',')] if tail.startswith('{') else [tail]
        if any(s in ('*', 'given') for s in selectors):
            found.append(text.count('\n', 0, match.start()) + 1)
    return found


def main_sources(root: Path) -> list[str]:
    listed = subprocess.run(['git', '-C', str(root), 'ls-files', '*.scala'], check=True, capture_output=True,
                            text=True).stdout.split()
    return sorted(p for p in listed if '/src/main/' in p and '/src_managed/' not in p)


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
