# SPDX-License-Identifier: Apache-2.0
"""Where a local change starts: work lands on `dev` and `main` takes promotions of it (docs/promotion-cutover.md), so
the base is the newest commit the change shares with either. That holds before the cutover too, when `dev` has nothing
that `main` lacks, and right after a promotion; nothing here depends on which branch is in use.

`codex_review.py` holds the same rule itself, as it runs as a single file."""
from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass
import json
from pathlib import Path
import subprocess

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


def is_release(environment: Mapping[str, str]) -> bool:
    """Whether this CI run is of a pull request into a `release/*` branch, or of such a branch."""
    return (environment.get("GITHUB_BASE_REF") or environment.get("GITHUB_REF_NAME", "")).startswith("release/")


def release_base(root: Path) -> str | NoBase:
    """A release whose head `main` holds has no change of its own, as each was compared with its base before. So its base is
    that head, or, when the head is the join of docs/release-publication.md, the commit that was joined with the branch.
    Anything else is an urgent fix, compared with the release branch."""
    def commit(name: str) -> str | None:
        found = git(root, "rev-parse", "--verify", "--quiet", name + "^{commit}")
        return found.stdout.strip() if found.returncode == 0 else None
    main, branch, head = commit("refs/remotes/origin/main"), commit("HEAD^1"), commit("HEAD^2")
    if not main or not branch:
        return NoBase("origin/main or the release branch is not in this checkout: check out the whole history", missing=True)
    joined = commit("HEAD^2^1") if head and commit("HEAD^2^2") == branch else None
    for brought in (head, joined):
        if brought and git(root, "merge-base", "--is-ancestor", brought, main).returncode == 0:
            return brought
    return branch


def base(root: Path, environment: Mapping[str, str]) -> str | NoBase:
    """The commit a guard compares the change with. In CI, on a pull request and in the merge queue, it is the first
    parent of the commit checked out, which must be there. On a push it is where the branch stood before, which must be
    there too: `origin/main` is the pushed commit already. A promotion has none, and a release has `release_base`."""
    if environment.get("GITHUB_ACTIONS") == "true":
        if is_promotion(environment):
            return NoBase("a promotion: each change was compared with its base when it entered dev")
        if is_release(environment):
            return release_base(root)
        if environment.get("GITHUB_EVENT_NAME") in ("pull_request", "merge_group"):
            parent = git(root, "rev-parse", "--verify", "--quiet", "HEAD^1")
            return parent.stdout.strip() if parent.returncode == 0 else NoBase(
                "the pull request's target is not in this checkout: check out the whole history", missing=True)
        if environment.get("GITHUB_EVENT_NAME") == "push":
            before = json.loads(Path(environment["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8")).get("before", "")
            known = git(root, "rev-parse", "--verify", "--quiet", f"{before}^{{commit}}")
            return known.stdout.strip() if known.returncode == 0 else NoBase(
                "the commit this push started from is not in this checkout: check out the whole history", missing=True)
    return merge_base(root) or NoBase("no history of origin/main here")


def merge_base(root: Path) -> str | None:
    """The commit `HEAD` starts from, or None where neither branch is at hand."""
    branches = present(root)
    found = git(root, "merge-base", "HEAD", *branches) if branches else None
    return found.stdout.strip() if found and found.returncode == 0 else None
