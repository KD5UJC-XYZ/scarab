#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""List what finished work left on this machine and, with `--apply`, remove what is provably finished or yours.

    python3 scripts/cleanup.py                          dry run: each resource, `remove` or `keep`, and why
    python3 scripts/cleanup.py --apply                  remove unused worktrees whose pull request was merged
    python3 scripts/cleanup.py --owner soak-1 --apply   only the run directory and stopped labelled containers of soak-1
    python3 scripts/cleanup.py --stale-days 14 --apply  also anyone's run directories and stopped labelled
                                                        containers untouched for 14 days (a machine-wide sweep)
    python3 scripts/cleanup.py --offline                do not ask GitHub; only heads in origin/main count as merged
    python3 scripts/cleanup.py --references --apply     only the reference trees no longer needed

Machine-wide cleanup considers every `git worktree list` entry except the main checkout and the one this
runs in. Per-owner cleanup skips worktrees entirely. A worktree is removed,
with its local branch, when its checkout is clean, it is not locked, no process works or holds a file in it, no
container mounts it, nothing is mounted inside it, it holds no ignored files other than build output, and its
head commit is exactly the head of a pull request from its branch merged into `main` of this repository (a
squash merge leaves the branch's own commits outside `main`). A head that is merely in `origin/main` proves nothing (a worktree just
created from main has one), so such a worktree is removed only with `--stale-days` when its HEAD, HEAD
reflog, index and tracked files are untouched for that long (without a HEAD
reflog its activity is unknown and it is kept). Listing does not refresh the index, so it does not make a worktree
look used.

Run directories (entries of `SCARAB_DATA_DIR`, default `/tmp/scarab`) and stopped containers labelled
`xyz.kd5ujc.scarab.kind` (see `container_labels`) carry no record of being finished, so age alone never removes
them: they are removed only for an owner named with `--owner` (a devnet's name is its owner), or, with
`--stale-days`, when untouched for that long. Either way a run directory is kept while any tracked file cites it,
a devnet container `<name>-ref` exists, a process works or holds a file in it, a container mounts it, something
is mounted inside it, it holds another user's files, it is or holds a git checkout (a `.git` file or
directory), part of it could not be read, or part of it is on another device. An entry that is neither a
directory nor a symlink is not listed, and a data directory inside a git checkout is refused. A symlink is removed
as a link; its target is kept. Unlabelled and running containers, images and volumes are never touched. Evidence
that must outlive a run belongs in a dated `.workspace/data/` directory, not here.

Reference trees are the copies of upstream repositories at one revision, `IntersectMBO-<name>-<revision>`, in
`.workspace/reference` of the main checkout, beside the partial clones `git-<name>` that the reviews read
(`codex_review.py`). Machine-wide cleanup and `--references` consider them; per-owner cleanup does not. A plain copy
is removed when it is no longer needed and removing it loses nothing that its clone does not keep: its revision is
not a pin of a reference build, in force or pending, in this checkout, `origin/main` or `origin/dev` (the pins of
`ReferenceBuild` and the inventory scope, every slot of each build's newest inventory and both sides of a pending
one, so the pins taken from `cabal.project` too), nor a revision their pin registry records; no tracked file of
either, or tracked link's target, names it (a test may read it); the clone `git-<name>` holds its commit and every
file of its tree, and a branch or tag of the clone reaches the commit; and the copy holds nothing beyond that
revision. Its files are compared byte for byte with the revision's, with no index, filter or hook involved: a file
that differs or that the revision lacks (an ignored one, one under a submodule's path, any `.git`) keeps it. It is
also kept while the pins or the tracked files cannot be read, a build has no inventory scope, a slot of its
repository has no pin known as a commit, the reference directory is or lies under a symbolic link, a process works
or holds a file in it, a container mounts it, something is mounted inside it, it holds another user's files, or part
of it could not be read or is on another device. A symlink is not listed. A worktree of its clone is never removed:
its own Git state (an operation under way, a reflog, a resolution) has no copy anywhere, so it is listed with the
`git worktree remove` that removes it, for whoever made it to run.

Like every other resource, a copy is checked again against fresh state immediately before its removal: it must be
exactly as it was when its files were compared (a fingerprint of every entry, change times included), and unused. It
is renamed aside for its last checks and gets its name back on any doubt or error. Nothing guards against a process
that writes in a copy while it is being removed. A copy can be made again from the clone, offline: `git -C
git-<name> worktree add --detach <tree> <revision>`, then `git -C git-<name> worktree remove <tree>` once it is
not needed.

What needs a copy is searched for in this checkout's tracked paths, as they are on disk, and in `origin/main` and `origin/dev`, with
their pins and pin registry; untracked files, other worktrees and branches, and programs outside the repository are
not searched. A copy is only removed when its clone keeps all of it, so one such need missed is put right with the
commands above; what is lost for good, a copy's own files and a worktree's Git state, is never removed.

Every removal is checked again against fresh process, mount and container state immediately before it runs.
Process use is read from `/proc` for the processes this user can inspect, so this runs on Linux only, and a
directory holding another user's files is never removed.
"""
from __future__ import annotations

import argparse
import hashlib
import io
from collections.abc import Callable, Iterable, Mapping, Sequence
from dataclasses import dataclass, field
from datetime import datetime
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile
import time

sys.path.insert(0, str(Path(__file__).resolve().parent))
import change_base  # noqa: E402

ROOT = Path(__file__).resolve().parents[1]
LABEL = "xyz.kd5ujc.scarab"
# Ignored entries that may be discarded with a worktree; anything else ignored is kept. Build output, and the
# editor directories, which hold no settings this project keeps (owner decision, 2026-11-02, #694).
BUILD_OUTPUT = {"target", ".bsp", ".metals", ".bloop", ".scala-build", "__pycache__", ".idea", ".vscode"}
DAY = 86400
# The reference trees and clones, in the main checkout (as `codex_review.py`'s REFERENCES); a tree's name is
# `IntersectMBO-<name>-<revision>`, its clone's `git-<name>`.
REFERENCES = Path(".workspace") / "reference"
# where work lands: `main`, and `dev` once it takes the pull requests (docs/promotion-cutover.md)
TARGETS = ("main", "dev")
REVISION = re.compile(r"[0-9a-f]{40}")
TREE_NAME = re.compile(r"IntersectMBO-([a-z0-9][a-z0-9-]*[a-z0-9])-([0-9a-f]{7,40})")


def container_labels(kind: str, owner: str) -> list[str]:
    """`docker run` options naming a container's kind (`devnet`, `oracle`, `sbt`) and owner (the devnet, task or
    issue it belongs to), so `cleanup.py --owner` can find it and say whose it is."""
    return ["--label", f"{LABEL}.kind={kind}", "--label", f"{LABEL}.owner={owner}"]


@dataclass(frozen=True)
class Worktree:
    path: str
    head: str
    branch: str | None
    locked: bool
    dirty: bool
    ignored: tuple[str, ...]
    activity: float | None  # newest change to HEAD, its reflog, the index or a tracked file (epoch s); None if unknown


@dataclass(frozen=True)
class Container:
    id: str
    name: str
    running: bool
    labels: Mapping[str, str]
    mounts: tuple[str, ...]
    finished: float  # when it stopped, seconds since the epoch; 0 when unknown


@dataclass(frozen=True)
class RunDir:
    path: str  # canonical
    symlink: bool
    newest_write: float
    foreign: bool  # holds a file owned by another user
    checkout: bool = False  # is or holds a git checkout (a `.git` file or directory)
    incomplete: bool = False  # the scan could not read all of it


@dataclass(frozen=True)
class ReferenceTree:
    path: str  # canonical
    repository: str  # `IntersectMBO/<name>`
    revision: str  # as the directory's name gives it, often abbreviated
    clone: str  # the clone `git-<name>` beside it, which may not exist
    worktree: bool  # registered as a linked worktree of that clone; any other tree is a plain copy
    foreign: bool
    incomplete: bool
    unlisted: bool = False  # its clone's worktrees could not be listed
    fingerprint: str = ""  # every entry's identity and change times when listed, before its files were compared


@dataclass(frozen=True)
class Pins:
    """The pins of the reference builds, in force or pending, by repository (`IntersectMBO/<name>`), as full commits;
    `unknown` names each repository with a slot whose pin is not known as a commit, and why."""
    revisions: Mapping[str, frozenset[str]]
    unknown: Mapping[str, str]
    registered: Mapping[str, frozenset[str]] = field(default_factory=dict)  # every commit the pin registry records


@dataclass(frozen=True)
class Scope:
    owners: frozenset[str]
    stale_days: int | None


@dataclass(frozen=True)
class Facts:
    """What the machine looks like now: paths in use by processes, container mounts, host mount points and
    container names."""
    used: frozenset[str]
    mounted: tuple[str, ...]
    mount_points: tuple[str, ...]
    containers: frozenset[str]


def under(path: str, roots: Iterable[str]) -> bool:
    """Whether `path` is one of `roots` or inside one of them."""
    return any(path == root or path.startswith(root.rstrip("/") + "/") for root in roots)


def holds(path: str, used: Iterable[str]) -> bool:
    """Whether any of the `used` paths is `path` or inside it."""
    prefix = path.rstrip("/") + "/"
    return any(entry == path or entry.startswith(prefix) for entry in used)


def overlaps(path: str, others: Iterable[str]) -> bool:
    return any(under(other, [path]) or under(path, [other]) for other in others)


def build_output(entry: str) -> bool:
    return any(part in BUILD_OUTPUT for part in Path(entry).parts) or entry.rstrip("/") == "project/project"


def in_use(path: str, facts: Facts) -> str | None:
    """Why `path` is in use, or None."""
    if holds(path, facts.used):
        return "a process works or holds a file in it"
    if overlaps(path, facts.mounted):
        return "mounted by a container"
    if any(under(point, [path]) for point in facts.mount_points):
        return "something is mounted inside it"
    return None


def worktree_verdict(tree: Worktree, facts: Facts, merged: Callable[[str, str | None], str | None], stale_days: int | None,
                     now: float) -> tuple[bool, str]:
    """`(remove, reason)` for one worktree. `merged(head, branch)` is asked last, as it may query GitHub:
    `PULL_REQUEST` when a pull request from this branch with exactly this head was merged into main (the work is
    delivered), `IN_MAIN` when the
    head is only an ancestor of origin/main (as a worktree just created from main is, so that alone proves
    nothing), `UNMERGED`, or None when it cannot be established."""
    if tree.locked:
        return False, "locked"
    if tree.dirty:
        return False, "uncommitted or untracked files"
    busy = in_use(tree.path, facts)
    if busy:
        return False, busy
    kept = [entry for entry in tree.ignored if not build_output(entry)]
    if kept:
        return False, "ignored files that are not build output: " + ", ".join(kept[:3])
    state = merged(tree.head, tree.branch)
    if state is None:
        return False, "merge state unknown"
    if state == PULL_REQUEST:
        return True, "its head was merged into main or dev by a pull request"
    if state == UNMERGED:
        return False, "head is neither in main or dev nor the head of a pull request merged into them"
    if stale_days is not None and tree.activity is None:
        return False, "head is in main or dev and it has no HEAD reflog, so its last activity is unknown"
    age = None if tree.activity is None else (now - tree.activity) / DAY
    if stale_days is not None and age is not None and age >= stale_days:
        return True, f"head is in main or dev, no git activity for {age:.0f} days"
    return False, "head is in main or dev without a merged pull request; not removed without --stale-days"


def container_verdict(box: Container, scope: Scope, now: float) -> tuple[bool, str]:
    kind = box.labels.get(f"{LABEL}.kind")
    owner = box.labels.get(f"{LABEL}.owner")
    if kind is None:
        return False, "not labelled as ours"
    if box.running:
        return False, f"running ({kind}, {owner})"
    if owner and owner in scope.owners:
        return True, f"stopped, owner {owner}"
    age = (now - box.finished) / DAY if box.finished else 0
    if scope.stale_days is not None and box.finished and age >= scope.stale_days:
        return True, f"stopped {age:.0f} days ago ({kind}, {owner})"
    return False, f"stopped ({kind}, {owner}); not removed without --owner {owner} or --stale-days"


def run_dir_verdict(entry: RunDir, facts: Facts, cited: Mapping[str, str], scope: Scope,
                    now: float) -> tuple[bool, str]:
    """`(remove, reason)` for one entry of the data directory. `cited` maps an entry name to a tracked file that
    names it: a document or manifest may rely on it, so it is kept until it moves somewhere durable."""
    name = Path(entry.path).name
    if name in cited:
        return False, f"cited by {cited[name]}"
    if f"{name}-ref" in facts.containers:
        return False, f"devnet container {name}-ref exists"
    busy = None if entry.symlink else in_use(entry.path, facts)
    if busy:
        return False, busy
    if entry.foreign:
        return False, "holds another user's files"
    if entry.incomplete:
        return False, "could not read all of it"
    if entry.checkout:
        return False, "is or holds a git checkout"
    link = " (a symlink; its target is kept)" if entry.symlink else ""
    if name in scope.owners:
        return True, f"owner {name}{link}"
    age = (now - entry.newest_write) / DAY
    if scope.stale_days is not None and age >= scope.stale_days:
        return True, f"untouched for {age:.0f} days{link}"
    return False, f"written {age:.1f} days ago; not removed without --owner {name} or --stale-days"


def reference_verdict(tree: ReferenceTree, facts: Facts, root: str | None, named: Mapping[str, str],
                      pins: Pins | str, evidence: Callable[[], str | None]) -> tuple[bool, str]:
    """`reference_keep`'s verdict; a worktree of its clone, never removed, is given the command that removes it."""
    remove, reason = reference_keep(tree, facts, root, named, pins, evidence)
    if tree.worktree and not remove:
        command = f"git -C {shlex.quote(tree.clone)} worktree remove {shlex.quote(tree.path)}"
        return False, f"{reason}; a worktree of its clone, removed by hand: `{command}`, once it is not needed"
    return remove, reason


def reference_keep(tree: ReferenceTree, facts: Facts, root: str | None, named: Mapping[str, str],
                   pins: Pins | str, evidence: Callable[[], str | None]) -> tuple[bool, str]:
    """`(remove, reason)` for one reference tree. `root` is why the reference directory cannot be trusted, if it
    cannot; `named` maps a tree's name to a tracked file that names it, or to why that could not be searched; `pins`
    is the pins, or why they could not be read; `evidence()`, asked last as it reads the whole tree, is what the clone
    lacks of the tree's revision or what the tree holds beyond it, None when the clone holds all of it."""
    name = Path(tree.path).name
    if root is not None:
        return False, root
    if name in named:
        return False, named[name]
    if isinstance(pins, str):
        return False, f"the pins could not be read: {pins}"
    if tree.repository in pins.unknown:
        return False, pins.unknown[tree.repository]
    if any(pin.startswith(tree.revision) for pin in pins.revisions.get(tree.repository, ())):
        return False, "a pin of a reference build, in force or pending"
    if any(pin.startswith(tree.revision) for pin in pins.registered.get(tree.repository, ())):
        return False, "a revision the pin registry records"
    busy = in_use(tree.path, facts)
    if busy:
        return False, busy
    if tree.foreign:
        return False, "holds another user's files"
    if tree.incomplete:
        return False, "could not read all of it"
    if tree.unlisted:
        return False, "its clone's worktrees could not be listed"
    if tree.worktree:
        return False, "it keeps Git state of its own"
    gap = evidence()
    if gap is not None:
        return False, gap
    return True, "not a pin, named by no tracked file, and its clone holds all of it"


def git(*args: str, cwd: Path | None = None, check: bool = True) -> str:
    return subprocess.run(["git", "-C", str(cwd or ROOT), *args], check=check, capture_output=True, text=True).stdout


def worktree_entries() -> list[dict[str, str]]:
    entries, current = [], {}
    for line in git("worktree", "list", "--porcelain").splitlines() + [""]:
        if not line:
            if current:
                entries.append(current)
            current = {}
            continue
        key, _, value = line.partition(" ")
        current[key] = value or "true"
    return entries


def github_repo() -> str | None:
    url = git("remote", "get-url", "origin", check=False).strip()
    match = re.search(r"github\.com[:/]([^/]+/[^/]+?)(?:\.git)?$", url)
    return match.group(1) if match else None


def merged_pull_request(repo: str, head: str, branch: str) -> bool | None:
    """Whether a pull request from `branch` with exactly this head commit was merged into `main` or `dev` of `repo`, and
    that branch still holds the merge, as `dev` may be aligned anew; None when GitHub cannot say. Tying it to the branch
    keeps a new worktree made from a merged head (on a branch of its own) from counting as that pull request's."""
    result = subprocess.run(["gh", "api", f"repos/{repo}/commits/{head}/pulls"], capture_output=True, text=True)
    if result.returncode != 0:
        return False if "No commit found" in result.stdout + result.stderr else None
    try:
        pulls = json.loads(result.stdout)
    except ValueError:
        return None
    held = [still_holds(repo, pull["base"]["ref"], pull.get("merge_commit_sha")) for pull in pulls
            if pull.get("merged_at") and pull.get("head", {}).get("sha") == head
            and pull.get("head", {}).get("ref") == branch
            and pull.get("base", {}).get("ref") in TARGETS
            and (pull.get("base", {}).get("repo") or {}).get("full_name", "").lower() == repo.lower()]
    return True if True in held else None if None in held else False


def still_holds(repo: str, target: str, merge: str | None) -> bool | None:
    """Whether the branch `target`, as GitHub has it now, contains the commit `merge`; None when GitHub cannot say."""
    if not merge:
        return None
    result = subprocess.run(["gh", "api", f"repos/{repo}/compare/{merge}...{target}?per_page=1", "--jq", ".status"],
                            capture_output=True, text=True)
    status = result.stdout.strip()
    if result.returncode != 0 or status not in ("ahead", "identical", "behind", "diverged"):
        return None
    return status in ("ahead", "identical")


PULL_REQUEST, IN_MAIN, UNMERGED = "pull request", "in main", "unmerged"


def merge_state(offline: bool) -> Callable[[str, str | None], str | None]:
    """How a head reached main (see `worktree_verdict`). Its answers are remembered; the
    recheck before a removal makes a new one."""
    repo = None if offline else github_repo()
    known: dict[tuple[str, str | None], str | None] = {}

    def merged(head: str, branch: str | None) -> str | None:
        key = (head, branch)
        if key not in known:
            targets = change_base.present(ROOT)
            holding = [target for target in targets
                       if quiet_git("merge-base", "--is-ancestor", head, target, cwd=ROOT).returncode == 0]
            if branch is None:
                by_request = False  # a detached checkout belongs to no pull request
            else:
                by_request = None if offline or not repo else merged_pull_request(repo, head, branch)
            if by_request:
                known[key] = PULL_REQUEST
            elif offline:
                # a copy of dev may be from before dev was aligned anew, and nobody is asked: main's alone counts
                known[key] = IN_MAIN if "origin/main" in holding else UNMERGED
            else:
                # this checkout's copy of a branch may be from before the branch was aligned anew: GitHub's counts
                # (and it may be behind). No answer about a head that the copy lacks too, one never pushed say, is a no.
                asked = {target: still_holds(repo, target.removeprefix("origin/"), head) if repo else None
                         for target in targets}
                held = [False if answer is None and target not in holding else answer for target, answer in asked.items()]
                known[key] = (IN_MAIN if True in held else None if None in held or by_request is None else UNMERGED)
        return known[key]
    return merged


def worktrees(only: Iterable[str] | None = None) -> list[Worktree]:
    entries = worktree_entries()
    wanted = set(only) if only is not None else None
    trees = []
    for entry in entries[1:]:
        path = os.path.realpath(entry["worktree"])
        if under(str(ROOT), [path]) or not Path(path).is_dir() or (wanted is not None and path not in wanted):
            continue
        # Untracked and ignored files are listed whatever the user's status configuration says; a failed status
        # counts as uncommitted work, so the worktree is kept. `--no-optional-locks` stops status from refreshing
        # the index, whose time is part of the worktree's activity.
        listed = subprocess.run(["git", "--no-optional-locks", "-C", path, "status", "--porcelain",
                                 "--untracked-files=normal", "--ignored=traditional"], capture_output=True, text=True)
        status = listed.stdout.splitlines() if listed.returncode == 0 else ["?? (git status failed)"]
        # A commit or reset on an attached branch leaves HEAD itself untouched and is seen only in the HEAD reflog,
        # which git does not recreate when `core.logAllRefUpdates` is off; without it, or without the list of tracked
        # files, the activity is unknown.
        admin = Path(git("rev-parse", "--absolute-git-dir", cwd=Path(path), check=False).strip() or path)
        # The linking files (`.git` and the administrative `gitdir`) are rewritten when the worktree is moved.
        links = (admin / "HEAD", admin / "index", admin / "logs" / "HEAD", admin / "gitdir", Path(path) / ".git")
        stamps = change_times(links)
        # An edit undone in the working tree alone (`git restore --worktree`) touches none of those, only the file, and
        # a restore that keeps the old modification time (`cp -p`) shows only in the file's change time.
        tracked = subprocess.run(["git", "-C", path, "ls-files", "-z"], capture_output=True, text=True)
        files = change_times(Path(path) / name for name in tracked.stdout.split("\0") if name)
        known = (tracked.returncode == 0 and (admin / "logs" / "HEAD").exists() and stamps is not None
                 and files is not None)
        trees.append(Worktree(
            path=path, head=entry.get("HEAD", ""), branch=entry.get("branch", "").removeprefix("refs/heads/") or None,
            locked="locked" in entry, dirty=any(not line.startswith("!!") for line in status),
            ignored=tuple(line[3:] for line in status if line.startswith("!!")),
            activity=max([*(stamps or []), *(files or [])]) if known else None))
    return trees


def change_times(paths: Iterable[Path]) -> list[float] | None:
    """The later of each path's modification and change time, skipping paths that do not exist (a tracked file gone
    from a worktree leaves it dirty, so it is kept anyway); None if any other path cannot be read."""
    times = []
    for path in paths:
        try:
            info = os.lstat(path)
        except FileNotFoundError:
            continue
        except OSError:
            return None
        times.append(max(info.st_mtime, info.st_ctime))
    return times


def used_paths() -> frozenset[str]:
    """Canonical working directories and open files of every process this user can inspect."""
    used = set()
    for proc in Path("/proc").iterdir():
        if not proc.name.isdigit():
            continue
        links = [proc / "cwd"]
        try:
            links += list((proc / "fd").iterdir())
        except OSError:
            pass
        for link in links:
            try:
                target = os.readlink(link).removesuffix(" (deleted)")
            except OSError:
                continue
            if target.startswith("/"):
                used.add(os.path.realpath(target))
    return frozenset(used)


def mount_points() -> tuple[str, ...]:
    """Host mount points, from /proc/self/mountinfo (field 5, with octal escapes decoded)."""
    points = []
    for line in Path("/proc/self/mountinfo").read_text().splitlines():
        fields = line.split()
        if len(fields) > 4:
            points.append(re.sub(r"\\([0-7]{3})", lambda m: chr(int(m.group(1), 8)), fields[4]))
    return tuple(points)


def containers() -> list[Container]:
    ids = subprocess.run(["docker", "ps", "-aq"], check=True, capture_output=True, text=True).stdout.split()
    if not ids:
        return []
    inspected = json.loads(subprocess.run(["docker", "inspect", *ids], check=True, capture_output=True,
                                          text=True).stdout)
    return [Container(id=item["Id"][:12], name=item["Name"].lstrip("/"), running=item["State"]["Running"],
                      labels=item["Config"].get("Labels") or {},
                      mounts=tuple(os.path.realpath(mount["Source"]) for mount in item.get("Mounts", [])
                                   if mount.get("Source")),
                      finished=finished_at(item["State"].get("FinishedAt", "")))
            for item in inspected]


def finished_at(stamp: str) -> float:
    """Docker's `FinishedAt` (RFC 3339 with nanoseconds, or the zero time) in seconds since the epoch; 0 if unset."""
    match = re.match(r"(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(?:\.\d+)?(Z|[+-]\d\d:\d\d)$", stamp)
    if not match or stamp.startswith("0001-"):
        return 0.0
    zone = "+00:00" if match.group(2) == "Z" else match.group(2)
    return datetime.fromisoformat(match.group(1) + zone).timestamp()


def facts() -> tuple[Facts, list[Container]]:
    boxes = containers()
    return Facts(used=used_paths(), mounted=tuple(mount for box in boxes for mount in box.mounts),
                 mount_points=mount_points(), containers=frozenset(box.name for box in boxes)), boxes


def scan(path: Path) -> tuple[float, bool, bool, bool]:
    """The newest modification time under `path`, whether it holds anything owned by another user, whether it is
    or holds a git checkout (a `.git` file or directory), and whether the walk is incomplete: some part of it could
    not be read, or a directory in it is on another device (a mount or a subvolume, which `rmtree` would enter
    though the walk does not). The walk does not follow symlinks; a part removed while it runs is not missed."""
    me = os.getuid()
    top = path.lstat()
    newest, foreign, checkout, crossed = top.st_mtime, top.st_uid != me, False, False
    unread: list[OSError] = []

    def note(error: OSError) -> None:
        if not isinstance(error, FileNotFoundError):
            unread.append(error)

    for base, dirs, files in os.walk(path, onerror=note):
        checkout = checkout or ".git" in dirs or ".git" in files
        seen: dict[str, os.stat_result] = {}
        for name in dirs + files:
            try:
                seen[name] = os.lstat(os.path.join(base, name))
            except OSError as error:
                note(error)
        crossed = crossed or any(seen[name].st_dev != top.st_dev for name in dirs if name in seen)
        dirs[:] = [name for name in dirs if name in seen and seen[name].st_dev == top.st_dev]
        for info in seen.values():
            newest = max(newest, info.st_mtime)
            foreign = foreign or info.st_uid != me
    return newest, foreign, checkout, crossed or bool(unread)


def run_dirs(data: Path, only: Iterable[str] | None = None, owners: frozenset[str] = frozenset()) -> list[RunDir]:
    if not data.is_dir():
        return []
    wanted = set(only) if only is not None else None
    rows = []
    for entry in sorted(data.iterdir()):
        if owners and entry.name not in owners:
            continue
        canonical = str(entry) if entry.is_symlink() else os.path.realpath(entry)
        if wanted is not None and canonical not in wanted:
            continue
        if entry.is_symlink():
            info = entry.lstat()
            rows.append(RunDir(canonical, True, info.st_mtime, info.st_uid != os.getuid()))
        elif entry.is_dir():
            newest, foreign, checkout, incomplete = scan(entry)
            rows.append(RunDir(canonical, False, newest, foreign, checkout, incomplete))
    return rows


def citations(data: Path) -> dict[str, str]:
    """Entry name of the data directory -> a tracked file that cites `<data dir>/<name>` (under any spelling of
    the data directory: as given, canonical or the `/tmp/scarab` default)."""
    spellings = {str(data).rstrip("/"), os.path.realpath(data), "/tmp/scarab"}
    pattern = "(" + "|".join(re.escape(spelling) for spelling in spellings) + r")/[A-Za-z0-9._+-]+"
    found = subprocess.run(["git", "-C", str(ROOT), "grep", "-I", "-o", "-E", pattern],
                           capture_output=True, text=True).stdout
    cited: dict[str, str] = {}
    for line in found.splitlines():
        source, _, path = line.partition(":")
        cited.setdefault(path.rsplit("/", 1)[1], source)
    return cited


def references_dir() -> tuple[Path, str | None]:
    """`.workspace/reference` of the main checkout of this repository, and why it cannot be trusted: it is, or lies
    under, a symbolic link, which could lead a removal elsewhere."""
    common = os.path.realpath(git("rev-parse", "--path-format=absolute", "--git-common-dir", cwd=ROOT).strip())
    refs = Path(common).parent / REFERENCES
    if os.path.lexists(refs) and os.path.realpath(refs) != str(refs):
        return refs, "the reference directory is or lies under a symbolic link"
    return refs, None


def reference_trees(refs: Path, only: Iterable[str] | None = None) -> list[ReferenceTree]:
    if not refs.is_dir():
        return []
    wanted = set(only) if only is not None else None
    rows = []
    for entry in sorted(refs.iterdir()):
        match = TREE_NAME.fullmatch(entry.name)
        if not match or entry.is_symlink() or not entry.is_dir():
            continue
        if wanted is not None and str(entry) not in wanted:
            continue
        clone = refs / f"git-{match.group(1)}"
        linked = clone_worktrees(clone)
        _, foreign, _, incomplete = scan(entry)
        listed = "" if incomplete else fingerprint(entry) or ""
        rows.append(ReferenceTree(path=str(entry), repository=f"IntersectMBO/{match.group(1)}",
                                  revision=match.group(2), clone=str(clone),
                                  worktree=os.path.realpath(entry) in (linked or ()), foreign=foreign,
                                  incomplete=incomplete or not listed, fingerprint=listed, unlisted=linked is None))
    return rows


def fingerprint(path: Path) -> str | None:
    """A digest of every entry under `path`, itself included: its name, inode, type and mode, size, and modification
    and change times (a change time cannot be set back, as `cp -p` sets a modification time), but not the change time
    of `path` itself, which renaming it changes; None if any part could not be read or lies on another device. The walk
    does not follow symbolic links."""
    digest, top = hashlib.sha256(), os.fsencode(path)
    device = None

    def unreadable(error: OSError) -> None:
        raise error

    def add(full: bytes) -> os.stat_result:
        nonlocal device
        info = os.lstat(full)
        device = info.st_dev if device is None else device
        if info.st_dev != device:
            raise OSError(f"{os.fsdecode(full)} is on another device")
        ctime = 0 if full == top else info.st_ctime_ns
        digest.update(os.path.relpath(full, top) + b"\0" + b"%d %d %d %d %d\0" % (
            info.st_ino, info.st_mode, info.st_size, info.st_mtime_ns, ctime))
        return info

    try:
        add(top)
        for base, dirs, files in os.walk(top, onerror=unreadable):
            for name in sorted(dirs + files):
                add(os.path.join(base, name))
            dirs.sort()
    except OSError:
        return None
    return digest.hexdigest()


def clone_worktrees(clone: Path) -> frozenset[str] | None:
    """The linked worktrees of `clone`, as Git lists them (paths canonical, relative links resolved, read as bytes, so
    any name can be read); none when it is not a clone, and None when Git cannot list them, as then any tree might be
    one of them."""
    if not clone_ok(clone):
        return frozenset()
    run = quiet_git("worktree", "list", "--porcelain", "-z", cwd=clone, raw=True)
    if run.returncode != 0:
        return None
    return frozenset(os.path.realpath(os.fsdecode(fields[0].removeprefix(b"worktree ")))
                     for record in run.stdout.split(b"\0\0")[1:]
                     for fields in [[field for field in record.split(b"\0") if field]]
                     if fields and fields[0].startswith(b"worktree "))


def clone_ok(clone: Path) -> bool:
    """`clone` is a clone with a working tree's `.git` directory, neither of them a symbolic link."""
    return not clone.is_symlink() and clone.is_dir() and not (clone / ".git").is_symlink() and (clone / ".git").is_dir()


# What every git command reading evidence runs with: no prompt, no fetch (`GIT_NO_LAZY_FETCH`, which a Git older
# than 2.44 ignores, where only `rev-list --missing=print` is sure not to), no optional lock, no fsmonitor hook.
READ_ONLY = ["-c", "core.fsmonitor=false"]
READ_ONLY_ENV = {"GIT_TERMINAL_PROMPT": "0", "GIT_NO_LAZY_FETCH": "1", "GIT_OPTIONAL_LOCKS": "0"}
# What Git takes from the environment as the repository's own (its directory, object store, index, alternates,
# grafts, configuration), which would let an inherited variable make a check read another repository; as `git
# rev-parse --local-env-vars` lists them in Git 2.43 and 2.53, and whatever this Git adds.
REPOSITORY_ENV = frozenset({"GIT_ALTERNATE_OBJECT_DIRECTORIES", "GIT_CONFIG", "GIT_CONFIG_PARAMETERS",
                            "GIT_CONFIG_COUNT", "GIT_OBJECT_DIRECTORY", "GIT_DIR", "GIT_WORK_TREE",
                            "GIT_IMPLICIT_WORK_TREE", "GIT_GRAFT_FILE", "GIT_INDEX_FILE", "GIT_NO_REPLACE_OBJECTS",
                            "GIT_REPLACE_REF_BASE", "GIT_PREFIX", "GIT_SHALLOW_FILE", "GIT_COMMON_DIR"})


def read_only_env() -> dict[str, str]:
    """The environment of every read of a repository here: none of the repository's own variables inherited, so
    `-C` alone names the repository, and `READ_ONLY_ENV` set."""
    listed = subprocess.run(["git", "rev-parse", "--local-env-vars"], capture_output=True, text=True,
                            env={key: value for key, value in os.environ.items() if key not in REPOSITORY_ENV})
    local = REPOSITORY_ENV | set((listed.stdout or "").split())
    return {**{key: value for key, value in os.environ.items() if key not in local}, **READ_ONLY_ENV}


def quiet_git(*args: str, cwd: Path | str, raw: bool = False) -> subprocess.CompletedProcess:
    """A git command that reads only: none of these runs a hook or a filter, fetches or takes an optional lock.
    `raw` keeps the output as bytes, as a path may hold any byte but NUL."""
    return subprocess.run(["git", "-C", str(cwd), *READ_ONLY, *args], capture_output=True, text=not raw,
                          env=read_only_env())


def clone_gap(tree: ReferenceTree) -> str | None:
    """What the tree's clone lacks of its revision, None when it holds the commit and every file and directory of its
    tree in its own object store, and a branch, remote-tracking branch or tag of it reaches the commit. `rev-list --missing=print` lists a missing object instead of fetching it, so this reads no network; the
    revision is peeled to a commit, so a file or directory that its name abbreviates is not taken for one."""
    if not clone_ok(Path(tree.clone)):
        return f"no clone {Path(tree.clone).name} beside it"
    # A clone that borrows objects (`--shared`, `--reference`) may lose them when the lender prunes. No inherited
    # variable redirects its repository or objects (`read_only_env`).
    alternates = quiet_git("rev-parse", "--git-path", "objects/info/alternates", cwd=tree.clone).stdout.strip()
    if not alternates:
        return "its clone's object store could not be found"
    if os.path.lexists(Path(tree.clone) / alternates):
        return "its clone borrows objects from another repository, which may prune them"
    run = quiet_git("rev-list", "--objects", "--no-object-names", "--no-walk", "--missing=print",
                    f"{tree.revision}^{{commit}}", "--", cwd=tree.clone)
    lines = run.stdout.splitlines()
    if run.returncode != 0 or not lines or lines[0].startswith("?"):
        return f"its clone lacks the commit {tree.revision}"
    missing = sum(line.startswith("?") for line in lines)
    if missing:
        return f"its clone lacks {missing} of its files"
    # Only a branch or tag keeps the commit from being pruned, and so the tree from being made again.
    kept = quiet_git("for-each-ref", "--count=1", "--format=%(refname)", "--contains", lines[0], "refs/heads/",
                     "refs/remotes/", "refs/tags/", cwd=tree.clone)
    if kept.returncode != 0 or not kept.stdout.strip():
        return f"no branch or tag of its clone reaches {tree.revision}"
    return None


def local_content(tree: ReferenceTree) -> str | None:
    """What the tree holds beyond its revision, None when nothing: removing it then loses nothing its clone does not
    hold. Its files are compared byte for byte with the revision's (`git ls-tree`), with no index, filter or hook of
    the clone involved: a file or symbolic link that differs, or that the revision does not have (a file under a
    submodule's path among them, and any `.git`), keeps it. A file the tree lacks loses nothing, nor does an empty
    directory. A file's executable bit is compared as Git records it (100644 or 100755)."""
    clone = Path(tree.clone)
    listing = quiet_git("ls-tree", "-r", "-z", "--full-tree", f"{tree.revision}^{{commit}}", cwd=clone, raw=True)
    algorithm = quiet_git("rev-parse", "--show-object-format", cwd=clone).stdout.strip() or "sha1"
    if listing.returncode != 0:
        return f"could not list its revision: {listing.stderr.decode(errors='replace').strip()[:200]}"
    entries: dict[bytes, tuple[bytes, str]] = {}
    for record in listing.stdout.split(b"\0"):
        if record:
            meta, _, path = record.partition(b"\t")
            mode, _, oid = meta.split(b" ")
            entries[path] = (mode, oid.decode())
    differ, extra = [], []
    top = os.fsencode(tree.path)

    def unreadable(error: OSError) -> None:
        raise error

    def blob(full: bytes, info: os.stat_result) -> tuple[bytes, str]:
        """The entry's Git mode and blob name, read in chunks; a file whose size changes while read differs."""
        if stat.S_ISLNK(info.st_mode):
            data = os.readlink(full)
            return b"120000", hashlib.new(algorithm, b"blob %d\0" % len(data) + data).hexdigest()
        digest, size = hashlib.new(algorithm, b"blob %d\0" % info.st_size), 0
        with open(full, "rb") as handle:
            while chunk := handle.read(1 << 20):
                digest.update(chunk)
                size += len(chunk)
        mode = b"100755" if info.st_mode & stat.S_IXUSR else b"100644"
        return mode, digest.hexdigest() if size == info.st_size else ""

    try:
        for base, dirs, files in os.walk(top, onerror=unreadable):
            for name in sorted(dirs + files):
                full = os.path.join(base, name)
                relative = os.path.relpath(full, top)
                info = os.lstat(full)
                if stat.S_ISDIR(info.st_mode):
                    if name == b".git":
                        extra.append(relative)
                    continue
                if relative not in entries or not (stat.S_ISREG(info.st_mode) or stat.S_ISLNK(info.st_mode)):
                    extra.append(relative)
                    continue
                if blob(full, info) != entries[relative]:
                    differ.append(relative)
            dirs[:] = [name for name in dirs if name != b".git" and not os.path.islink(os.path.join(base, name))]
    except OSError as error:
        return f"could not read all of it: {error}"
    shown = lambda paths: ", ".join(os.fsdecode(path) for path in sorted(paths)[:3])
    if differ:
        return f"files that differ from its revision: {shown(differ)}"
    if extra:
        return f"files of its own: {shown(extra)}"
    return None


def evidence(tree: ReferenceTree) -> str | None:
    return clone_gap(tree) or local_content(tree)


def pins_at(root: Path) -> Pins | str:
    """The pins of every reference build of the checkout or extract at `root`, read as `reference_inventory.py` reads
    them, in force or pending: `ReferenceBuild`'s and the scope's, every slot of each build's newest inventory, and
    both sides of a pending one (whose old side is in force while no inventory binds); why not, when they cannot be
    read. A build without a scope, or a pin that is not a full commit, is never taken as known."""
    try:
        import reference_inventory as ri
    except ImportError as error:
        return f"reference_inventory.py: {error}"
    try:
        scope, builds = ri.load_scope(root), ri.reference_builds(root)
        registry, inventories = ri.load_registry(root), ri.load_inventories(root)
        missing = sorted(set(builds) - set(scope.get("builds", {})))
        if missing:
            return f"no inventory scope for {', '.join(missing)}"
        chains = ri.chains(scope, builds, inventories, registry)
        revisions: dict[str, set[str]] = {}
        unknown: dict[str, str] = {}
        for build in builds:
            chain, slots = chains[build], scope["builds"][build]["slots"]
            # Each set of pins on its own: those in force (ReferenceBuild's and the scope's, with the newest binding
            # inventory's new side, or a pending one's old side while none binds), and each pending one's new side.
            in_force = {slot: {revision} for slot, revision in ri.build_pins(scope, build, builds[build],
                                                                             registry).items()}
            for inventory, side in ([(chain.binding[-1], "to")] if chain.binding else []) + \
                    [(inventory, "from") for inventory in chain.pending]:
                for slot, pin in inventory.units.header[side].items():
                    in_force.setdefault(slot, set()).add(pin["revision"])
            sets = [("in force", in_force)] + [
                ("pending", {slot: {pin["revision"]} for slot, pin in inventory.units.header["to"].items()})
                for inventory in chain.pending]
            for slot, spec in slots.items():
                repository = spec["repository"]
                values = set().union(*(pins.get(slot, set()) for _, pins in sets))
                commits = {value for value in values if REVISION.fullmatch(value)}
                lacking = [what for what, pins in sets if not pins.get(slot)]
                if lacking:
                    unknown.setdefault(repository, f"the pin of {build}'s {slot} {lacking[0]} is not known here")
                elif commits != values:
                    unknown.setdefault(repository, f"a pin of {build}'s {slot} is not a commit: "
                                                   f"{', '.join(sorted(values - commits))}")
                revisions.setdefault(repository, set()).update(commits)
        recorded: dict[str, set[str]] = {}
        for entry in registry:
            if REVISION.fullmatch(str(entry.get("revision", ""))):
                recorded.setdefault(entry["repository"], set()).add(entry["revision"])
        return Pins({repository: frozenset(commits) for repository, commits in revisions.items()}, unknown,
                    {repository: frozenset(commits) for repository, commits in recorded.items()})
    except (ri.InventoryError, OSError, KeyError, ValueError, TypeError) as error:
        return str(error) or type(error).__name__


def landed() -> list[str]:
    """`origin/main`, which must be there, and `origin/dev` where it holds work that `main` lacks: an older `dev` is
    not read, as it may predate a file asked for."""
    return ["origin/main"] + [branch for branch in change_base.present(ROOT) if branch != "origin/main" and quiet_git(
        "merge-base", "--is-ancestor", branch, "origin/main", cwd=ROOT).returncode != 0]


def reference_pins() -> Pins | str:
    """The pins of this checkout and of the `landed` branches together, so a tree that either needs is kept, whichever
    checkout runs this."""
    try:
        import reference_inventory as ri
    except ImportError as error:
        return f"reference_inventory.py: {error}"
    found = [pins_at(ROOT)]
    with tempfile.TemporaryDirectory() as scratch:
        for branch in landed():
            archive = subprocess.run(["git", "-C", str(ROOT), *READ_ONLY, "archive", "--format=tar", branch, "--",
                                      ri.DIRECTORY, ri.PINS, ri.REFERENCE_BUILD], capture_output=True,
                                     env=read_only_env())
            if archive.returncode != 0:
                return f"{branch} could not be read: {archive.stderr.decode(errors='replace').strip()[:200]}"
            files = Path(scratch) / branch.replace("/", "-")
            with tarfile.open(fileobj=io.BytesIO(archive.stdout)) as tar:
                tar.extractall(files, filter="data")
            found.append(pins_at(files))
    problems = [pins for pins in found if isinstance(pins, str)]
    if problems:
        return problems[0]
    return Pins({repository: frozenset().union(*(pins.revisions.get(repository, frozenset()) for pins in found))
                 for repository in {r for pins in found for r in pins.revisions}},
                {repository: reason for pins in found for repository, reason in pins.unknown.items()},
                {repository: frozenset().union(*(pins.registered.get(repository, frozenset()) for pins in found))
                 for repository in {r for pins in found for r in pins.registered}})


def link_targets(revision: str | None) -> list[tuple[bytes, bytes]] | str:
    """What `git grep` does not read of the tracked paths of this checkout (`revision` None) or of `revision`, as
    (path, bytes): a link's target. In this checkout each path is read as it is on disk, so a tracked file now a link
    gives its target, and a tracked link now a file, or a file marked assume-unchanged or skip-worktree, gives the
    file's contents, as `git grep` goes by the index;
    a link missing from the disk gives its target as recorded. Why not, when they cannot be read."""
    command = ["ls-files", "-s", "-v", "-z"] if revision is None else ["ls-tree", "-r", "-z", "--full-tree", revision]
    run = quiet_git(*command, cwd=ROOT, raw=True)
    if run.returncode != 0:
        return run.stderr.decode(errors="replace").strip()[:200] or "git failed"
    found = []
    for record in run.stdout.split(b"\0"):
        meta, _, path = record.partition(b"\t")
        fields = meta.split(b" ")
        if not path:
            continue
        # In this checkout a tag comes first: lower case for a file marked assume-unchanged, `S` for skip-worktree,
        # either of which `git grep` reads from the index, not the disk.
        flagged = revision is None and (fields[0].islower() or fields[0] == b"S")
        fields = fields[1:] if revision is None else fields
        link = fields[0] == b"120000"
        if revision is None:
            full = os.path.join(os.fsencode(str(ROOT)), path)
            try:
                info = os.lstat(full)
                if stat.S_ISLNK(info.st_mode):
                    found.append((path, os.readlink(full)))
                    continue
                if (link or flagged) and stat.S_ISREG(info.st_mode):
                    with open(full, "rb") as handle:
                        found.append((path, handle.read()))
                    continue
            except FileNotFoundError:
                pass
            except OSError as error:
                return f"{os.fsdecode(path)}: {error}"
        if not link:
            continue
        target = quiet_git("cat-file", "blob", (fields[1] if revision is None else fields[2]).decode(), cwd=ROOT,
                           raw=True)
        if target.returncode != 0:
            return target.stderr.decode(errors="replace").strip()[:200] or "git failed"
        found.append((path, target.stdout))
    return found


def tree_names(trees: Iterable[ReferenceTree]) -> dict[str, str]:
    """Reference tree name -> a tracked file of this checkout or of `origin/main` that names it, binary files and the
    targets of symbolic links included, or why the files could not be searched. File names only (`-l -z`), so no
    setting of `git grep` changes what is read."""
    named: dict[str, str] = {}
    places = [(), *((branch,) for branch in landed())]
    links = {where: link_targets(where[0] if where else None) for where in places}
    for name in sorted({Path(tree.path).name for tree in trees}):
        for where in places:
            targets = links[where]
            if isinstance(targets, str):
                named[name] = f"the tracked links could not be read: {targets}"
                break
            linked = [path for path, target in targets if os.fsencode(name) in target]
            if linked:
                named[name] = f"named by {os.fsdecode(linked[0])}"
                break
            run = subprocess.run(["git", "-C", str(ROOT), *READ_ONLY, "grep", "-l", "-z", "-a", "-F", "--no-color",
                                  "-e", name, *where, "--"], capture_output=True, text=True,
                                 env=read_only_env())
            if run.returncode == 0:
                named[name] = f"named by {run.stdout.split(chr(0))[0]}"
                break
            if run.returncode != 1 or run.stderr:
                named[name] = f"the tracked files could not be searched: {run.stderr.strip()[:200]}"
                break
    return named


def remove_reference(tree: ReferenceTree) -> str:
    """Remove a plain copy found removable, rechecked like every other resource just before: it must be exactly as it
    was when its files were compared (its fingerprint), and unused. It is first renamed aside in the same directory, so
    that nothing reaches it by its name while it is checked; on any doubt or error it gets its name back.
    Like the other resources, nothing guards against a process that writes in the tree while it is being removed."""
    path = Path(tree.path)
    if not tree.fingerprint or tree.worktree:
        return "kept on recheck (it could not be confirmed as a plain copy, as listed)"
    aside = path.with_name(f".removing-{path.name}")
    if os.path.lexists(aside):
        return f"kept on recheck ({aside.name} already exists)"
    os.rename(path, aside)
    removed = False
    try:
        for check in ("use", "fingerprint", "use"):
            if check == "fingerprint":
                if fingerprint(aside) != tree.fingerprint:
                    return "kept on recheck (it changed while its files were compared)"
                continue
            state = facts()[0]
            busy = in_use(str(aside), state) or in_use(str(path), state)
            if busy:
                return f"kept on recheck ({busy})"
        shutil.rmtree(aside)
        removed = True
        return "removed"
    finally:
        if not removed and os.path.lexists(aside):
            if os.path.lexists(path):
                print(f"{path}: something now has its name; the tree is kept as {aside}", file=sys.stderr)
            else:
                os.rename(aside, path)


def remove_worktree(tree: Worktree) -> str:
    git("worktree", "remove", tree.path)
    if tree.branch and git("rev-parse", "--verify", "--quiet", tree.branch, check=False).strip() == tree.head:
        git("branch", "-D", tree.branch)
        return f"removed, branch {tree.branch} deleted"
    return "removed"


def remove_container(box: Container) -> str:
    subprocess.run(["docker", "rm", box.id], check=True, capture_output=True)
    return "removed"


def remove_run_dir(entry: RunDir) -> str:
    path = Path(entry.path)
    if entry.symlink:
        path.unlink()
    else:
        shutil.rmtree(path)
    return "removed"


def assess(args: argparse.Namespace, merged: Callable[[str, str | None], str | None] | None, cited: Mapping[str, str],
           only: Mapping[str, Iterable[str]] | None = None) -> list[tuple[bool, str, object, str]]:
    """`(remove, kind, resource, reason)` for every resource, from fresh facts. `only` limits each kind to the
    named resources, for the recheck just before removal."""
    now = time.time()
    state, boxes = facts()
    scope = Scope(frozenset(args.owner), args.stale_days)
    pick = (lambda kind: only.get(kind, ())) if only is not None else (lambda kind: None)
    rows: list[tuple[bool, str, object, str]] = []
    if merged is not None or args.references:
        refs, root = references_dir()
        trees = reference_trees(refs, pick("reference"))
        pins, named = (reference_pins(), tree_names(trees)) if trees else (Pins({}, {}), {})
        rows += [(*reference_verdict(tree, state, root, named, pins, lambda tree=tree: evidence(tree)), "reference",
                  tree) for tree in trees]
    if args.references:
        return [(remove, kind, resource, reason) for remove, reason, kind, resource in rows]
    if merged is not None:
        rows += [(*worktree_verdict(tree, state, merged, scope.stale_days, now), "worktree", tree)
                 for tree in worktrees(pick("worktree"))]
    chosen = pick("container")
    rows += [(*container_verdict(box, scope, now), "container", box) for box in boxes
             if (chosen is None or box.id in chosen) and
             (not scope.owners or box.labels.get(f"{LABEL}.owner") in scope.owners)]
    rows += [(*run_dir_verdict(entry, state, cited, scope, now), "run dir", entry)
             for entry in run_dirs(args.data_dir, pick("run dir"), scope.owners)]
    return [(remove, kind, resource, reason) for remove, reason, kind, resource in rows]


def label(kind: str, resource: object) -> str:
    return resource.name if kind == "container" else resource.path


def inside_checkout(path: Path) -> bool:
    """Whether `path`, as given or resolved, or a directory above it holds `.git` (a `.git` directory itself lies in
    the directory that holds it)."""
    return any(os.path.lexists(part / ".git")
               for given in (path, Path(os.path.realpath(path))) for part in (given, *given.parents))


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--apply", action="store_true", help="remove what the dry run marks `remove`")
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--owner", action="append", default=[],
                       help="only clean these owners' run directories and stopped labelled containers (repeatable)")
    modes.add_argument("--references", action="store_true",
                       help="only the reference trees of .workspace/reference, removed once no longer needed")
    modes.add_argument("--stale-days", type=int,
                       help="also remove anyone's run directories and stopped labelled containers untouched this long")
    parser.add_argument("--offline", action="store_true", help="do not ask GitHub whether a head was merged")
    parser.add_argument("--data-dir", type=Path,
                        default=Path(os.environ.get("SCARAB_DATA_DIR") or os.environ.get("CSL_DATA_DIR") or "/tmp/scarab"))
    args = parser.parse_args(argv)
    if not Path("/proc/self/mountinfo").exists():
        parser.error("needs /proc (Linux)")
    args.data_dir = Path(os.path.abspath(args.data_dir))
    if inside_checkout(args.data_dir):
        parser.error(f"the data directory {args.data_dir} is inside a git checkout; run data never goes there")

    merged = None if args.owner or args.references else merge_state(args.offline)
    cited = {} if args.references else citations(args.data_dir)
    rows = assess(args, merged, cited)
    for remove, kind, resource, reason in rows:
        if kind == "container" and reason == "not labelled as ours":
            continue
        print(f"{'remove' if remove else 'keep  '}  {kind:<9} {label(kind, resource)}  ({reason})")
    if not args.apply:
        print("dry run; pass --apply to remove what is marked `remove`")
        return 0

    actions = {"worktree": remove_worktree, "container": remove_container, "run dir": remove_run_dir,
               "reference": remove_reference}
    failures = 0
    for remove, kind, resource, _ in rows:
        if not remove:
            continue
        # Fresh facts for this one resource, immediately before its removal: anything that changed since the
        # report, including through an earlier removal, keeps it.
        key = resource.id if kind == "container" else resource.path
        again = merged and merge_state(args.offline)  # GitHub is asked again: a branch may have lost the merge
        fresh = assess(args, again, {} if args.references else citations(args.data_dir), {kind: [key]})
        if not fresh or not fresh[0][0]:
            print(f"{label(kind, resource)}: kept on recheck ({fresh[0][3] if fresh else 'gone'})")
            continue
        try:
            print(f"{label(kind, resource)}: {actions[kind](fresh[0][2])}")
        except (OSError, subprocess.CalledProcessError) as error:
            failures += 1
            print(f"{label(kind, resource)}: FAILED {error}")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
