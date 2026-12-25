#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Where the sbt modules of `build.sbt` keep their sources: a module's directory is at the top of the repository or
directly under `tools/`, which has sources of its own as well (TOOL-1, docs/design-rules.md)."""
from __future__ import annotations

from collections.abc import Iterator
from itertools import chain
from pathlib import Path

DIRECTORIES = ('*', 'tools/*')


def glob(root: Path, below: str) -> Iterator[Path]:
    """The paths that match `below` (such as `src/main/**/*.scala`) in every module's directory."""
    return chain.from_iterable(root.glob(f'{directory}/{below}') for directory in DIRECTORIES)
