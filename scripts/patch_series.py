#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""The patch series of commit ranges, for the review carry-over of `scripts/pr_policy.py` (`check_posted_review`).

Reads ranges from standard input, one per line as `<base> <tip>` (full commits, as `pr_policy.py
--print-carry-ranges` prints them), and writes one JSON object per range and line: `{"base", "tip", "series"}`, the
patch id of each commit from `base` (excluded) to `tip`, oldest first, or `{"base", "tip", "incomplete"}` with the
reason no series was read. A range is incomplete, never a series, when the repository is shallow (a range would stop
at its boundary), either commit is missing, `base` is not an ancestor of `tip`, the range is empty or holds a merge
commit, or one of its commits changes nothing; `pr_policy.py` carries nothing over an incomplete range.

A commit's patch id is the SHA-256 of what it changes against its parent, path by path: each touched path with its
mode and blob before and after (`git diff-tree -r --raw --full-index`, no rename detection). Two commits have the
same id only when they turn the same files into the same files, byte for byte. A patch read as text is not enough:
two blocks of a file with the same context let an edit move from one to the other with the same hunk, and so the
same text once the line numbers are set aside. So a rebase keeps a commit's id only when the target did not touch the
files the commit touches; a rebase onto a target that changed one of them, a changed hunk, a resolved conflict or a
white-space change gives a different id, and its review does not carry over. That is the conservative side: a
rebase past an unrelated change of the target needs no new review, any other does.

The repository is `--git-dir`, a bare partial clone the workflow fetched: commits and trees of the whole history, and
blobs on demand from its promisor remote, with the credentials of the environment.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys

COMMIT = re.compile(r"[0-9a-f]{40}")
DIFF = ("diff-tree", "-r", "-z", "--raw", "--no-renames", "--full-index", "--no-abbrev")


class Incomplete(Exception):
    """The range has no series to compare."""


def git(git_dir, *args, check=True):
    run = subprocess.run(["git", "--git-dir", str(git_dir), *args], capture_output=True)
    if check and run.returncode != 0:
        raise Incomplete(f"git {args[0]} failed: {run.stderr.decode('utf-8', 'replace').strip()[:200]}")
    return run


def patch_id(git_dir, commit):
    parents = git(git_dir, "rev-list", "--parents", "-n", "1", commit).stdout.split()
    if len(parents) != 2:
        raise Incomplete(f"{commit[:9]} is a merge or a root commit")
    changes = git(git_dir, *DIFF, parents[1].decode(), commit).stdout
    if not changes.strip(b"\0\n"):
        raise Incomplete(f"{commit[:9]} changes nothing")
    return hashlib.sha256(changes).hexdigest()


def series(git_dir, base, tip):
    """The patch ids of the commits from `base` to `tip`, oldest first; `Incomplete` when there is none to compare."""
    if not (COMMIT.fullmatch(base) and COMMIT.fullmatch(tip)):
        raise Incomplete("a range names two full commits")
    for commit in (base, tip):
        if git(git_dir, "cat-file", "-e", commit + "^{commit}", check=False).returncode != 0:
            raise Incomplete(f"the commit {commit[:9]} was not read")
    if git(git_dir, "merge-base", "--is-ancestor", base, tip, check=False).returncode != 0:
        raise Incomplete(f"{base[:9]} is not an ancestor of {tip[:9]}")
    if git(git_dir, "rev-list", "--merges", f"{base}..{tip}").stdout.strip():
        raise Incomplete(f"the commits from {base[:9]} to {tip[:9]} hold a merge")
    commits = git(git_dir, "rev-list", "--reverse", "--topo-order", f"{base}..{tip}").stdout.decode().split()
    if not commits:
        raise Incomplete(f"no commit from {base[:9]} to {tip[:9]}")
    return [patch_id(git_dir, commit) for commit in commits]


def read(git_dir, lines):
    """One record per range line; a shallow or unreadable repository makes every range incomplete."""
    shallow = git(git_dir, "rev-parse", "--is-shallow-repository", check=False)
    whole = None if shallow.returncode == 0 and shallow.stdout.strip() == b"false" else \
        "the repository is shallow or unreadable"
    records = []
    for line in lines:
        if not line.strip():
            continue
        fields = line.split()
        base, tip = (fields + ["", ""])[:2] if len(fields) == 2 else ("", "")
        record = {"base": base, "tip": tip}
        try:
            if whole is not None:
                raise Incomplete(whole)
            record["series"] = series(git_dir, base, tip)
        except Incomplete as reason:
            record["incomplete"] = str(reason)
        records.append(record)
    return records


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--git-dir", type=Path, required=True)
    args = parser.parse_args()
    for record in read(args.git_dir, sys.stdin.read().splitlines()):
        print(json.dumps(record, sort_keys=True))


if __name__ == "__main__":
    main()
