# SPDX-License-Identifier: Apache-2.0
"""Where a local change starts: work lands on `dev` and `main` takes promotions of it (docs/promotion-cutover.md), so
the base is the newest commit the change shares with either. That holds before the cutover too, when `dev` has nothing
that `main` lacks, and right after a promotion; nothing here depends on which branch is in use.

`codex_review.py` holds the same rule itself, as it runs as a single file."""
from __future__ import annotations

from pathlib import Path
import subprocess

BRANCHES = ("origin/main", "origin/dev")


def git(root: Path, *args: str) -> subprocess.CompletedProcess:
    return subprocess.run(["git", "-C", str(root), *args], capture_output=True, text=True)


def present(root: Path) -> list[str]:
    """Those of BRANCHES this checkout knows; a CI checkout may have none, an outside clone no `dev`."""
    return [branch for branch in BRANCHES
            if git(root, "rev-parse", "--verify", "--quiet", f"refs/remotes/{branch}^{{commit}}").returncode == 0]


def merge_base(root: Path) -> str | None:
    """The commit `HEAD` starts from, or None where neither branch is at hand."""
    branches = present(root)
    found = git(root, "merge-base", "HEAD", *branches) if branches else None
    return found.stdout.strip() if found and found.returncode == 0 else None
