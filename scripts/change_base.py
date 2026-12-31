# SPDX-License-Identifier: Apache-2.0
"""Where a local change starts: work lands on `dev` and `main` takes promotions of it (docs/promotion-cutover.md), so
the base is the newest commit the change shares with either. That holds before the cutover too, when `dev` has nothing
that `main` lacks, and right after a promotion; nothing here depends on which branch is in use.

`codex_review.py` holds the same rule itself, as it runs as a single file.

    python3 scripts/change_base.py --is-promotion      in CI: exit 0 for a promotion, 1 for anything else"""
from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass
from pathlib import Path
import os
import subprocess
import sys

BRANCHES = ("origin/main", "origin/dev")


def git(root: Path, *args: str) -> subprocess.CompletedProcess:
    return subprocess.run(["git", "-C", str(root), *args], capture_output=True, text=True)


def present(root: Path) -> list[str]:
    """Those of BRANCHES this checkout knows; a CI checkout may have none, an outside clone no `dev`."""
    return [branch for branch in BRANCHES
            if git(root, "rev-parse", "--verify", "--quiet", f"refs/remotes/{branch}^{{commit}}").returncode == 0]


@dataclass(frozen=True)
class NoBase:
    """There is nothing to compare with, and why; `missing` when CI should have had it, which is a failure."""
    reason: str
    missing: bool = False


def is_promotion(environment: Mapping[str, str]) -> bool:
    """Whether this CI run is of a promotion: after the cutover (`SCARAB_PROMOTION_POLICY`), whatever enters `main` or is
    `main`, as `pr_policy.py` lets nothing else in. Each of its changes was compared with its own base when it entered
    `dev`, and a rule about one change does not hold for hundreds of them together."""
    return environment.get("SCARAB_PROMOTION_POLICY") == "dev-only-main" and (
        (environment.get("GITHUB_BASE_REF") or environment.get("GITHUB_REF_NAME")) == "main"
        or environment.get("GITHUB_REF", "").startswith("refs/heads/gh-readonly-queue/main/"))


def base(root: Path, environment: Mapping[str, str]) -> str | NoBase:
    """The commit a guard compares the change with. In CI, on a pull request and in the merge queue, it is the first
    parent of the commit checked out, which must be there. A promotion has none."""
    if environment.get("GITHUB_ACTIONS") == "true":
        if is_promotion(environment):
            return NoBase("a promotion: each change was compared with its base when it entered dev")
        if environment.get("GITHUB_EVENT_NAME") in ("pull_request", "merge_group"):
            parent = git(root, "rev-parse", "--verify", "--quiet", "HEAD^1")
            return parent.stdout.strip() if parent.returncode == 0 else NoBase(
                "the pull request's target is not in this checkout: check it out two commits deep", missing=True)
    return merge_base(root) or NoBase("no history of origin/main here")


def merge_base(root: Path) -> str | None:
    """The commit `HEAD` starts from, or None where neither branch is at hand."""
    branches = present(root)
    found = git(root, "merge-base", "HEAD", *branches) if branches else None
    return found.stdout.strip() if found and found.returncode == 0 else None


if __name__ == "__main__":
    if sys.argv[1:] != ["--is-promotion"]:
        sys.exit(__doc__)
    sys.exit(0 if is_promotion(os.environ) else 1)
