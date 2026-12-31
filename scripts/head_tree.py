#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Write the tree of a commit as plain files, for the trusted PR policy to read as data (`scripts/pr_policy.py`).

    python3 scripts/head_tree.py --git-dir DIR --commit SHA --out DIR

The repository is `--git-dir`, a bare repository holding the commit and its blobs. Every file of the commit's tree
(`git ls-tree -r -z --full-tree`) of mode 100644 or 100755 is written under `--out` with the bytes git stores for it
(`git cat-file --batch`). Nothing is checked out, so no filter, end-of-line conversion or export attribute of the
tree's `.gitattributes` and no hook applies, and nothing of the tree is run. A symbolic link (mode 120000) or a
submodule (160000) is not written, so no path under `--out` leads outside it, and a reader of the tree sees such an
entry as missing. A path with an empty, `.`, `..` or `.git` component (an absolute path among them) is refused, and
so is an `--out` that exists: the directory holds the commit's files and nothing else. Any failure exits 1 and names
it.

Pure standard library.
"""
import argparse
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys

COMMIT = re.compile(r"[0-9a-f]{40}")
FILE_MODES = (b"100644", b"100755")
SKIPPED_MODES = (b"120000", b"160000")


class TreeError(Exception):
    """The tree cannot be written as plain files."""


def git(git_dir, *args, stdin=None):
    run = subprocess.run(["git", "--git-dir", str(git_dir), *args], input=stdin, capture_output=True)
    if run.returncode != 0:
        raise TreeError(f"git {args[0]} failed: {run.stderr.decode('utf-8', 'replace').strip()[:200]}")
    return run.stdout


def safe_path(raw):
    """The relative path of a tree entry, or `TreeError` when it could name a place outside the directory. A name
    that is not UTF-8 keeps its bytes (as surrogates), so the file is written under the name git holds."""
    text = raw.decode("utf-8", "surrogateescape")
    if any(part in ("", ".", "..") or part.lower() == ".git" for part in text.split("/")):
        raise TreeError(f"the tree holds the path {text!r}, which is not a plain relative path")
    return PurePosixPath(text)


def entries(git_dir, commit):
    """The (path, blob) of each plain file of `commit`'s tree; links and submodules are left out."""
    files = []
    for record in git(git_dir, "ls-tree", "-r", "-z", "--full-tree", commit).split(b"\0"):
        if not record:
            continue
        meta, _, raw = record.partition(b"\t")
        mode, kind, blob = (meta.split(b" ") + [b"", b""])[:3]
        if mode in SKIPPED_MODES:
            continue
        if mode not in FILE_MODES or kind != b"blob" or not COMMIT.fullmatch(blob.decode("ascii", "replace")):
            raise TreeError(f"the tree holds an entry git ls-tree describes as {meta.decode('ascii', 'replace')!r}")
        files.append((safe_path(raw), blob.decode("ascii")))
    return files


def contents(git_dir, blobs):
    """The bytes of each blob, in order, from one `git cat-file --batch`."""
    out = git(git_dir, "cat-file", "--batch", stdin=b"".join(b.encode("ascii") + b"\n" for b in blobs))
    found, at = [], 0
    for blob in blobs:
        end = out.find(b"\n", at)
        header = out[at:end].split(b" ")
        if end < 0 or len(header) != 3 or header[0].decode("ascii", "replace") != blob or header[1] != b"blob":
            raise TreeError(f"git cat-file did not return the blob {blob}")
        size = int(header[2])
        found.append(out[end + 1:end + 1 + size])
        at = end + 1 + size + 1
        if len(found[-1]) != size or out[at - 1:at] != b"\n":
            raise TreeError(f"git cat-file returned the blob {blob} cut short")
    return found


def write(git_dir, commit, out):
    """Write `commit`'s plain files under `out`, which must not exist; the number of files written."""
    if not COMMIT.fullmatch(commit):
        raise TreeError("the commit is a full forty-character SHA")
    if out.exists() or out.is_symlink():
        raise TreeError(f"{out} exists: the tree is written into a new directory")
    files = entries(git_dir, commit)
    data = contents(git_dir, [blob for _, blob in files])
    out.mkdir(parents=True)
    for (path, _), body in zip(files, data):
        target = out.joinpath(*path.parts)
        target.parent.mkdir(parents=True, exist_ok=True)
        with open(target, "xb") as handle:
            handle.write(body)
    return len(files)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--git-dir", type=Path, required=True)
    parser.add_argument("--commit", required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        count = write(args.git_dir, args.commit, args.out)
    except (TreeError, OSError, ValueError) as error:
        print(f"head_tree: {error}", file=sys.stderr)
        return 1
    print(f"wrote {count} files of {args.commit}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
