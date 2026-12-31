#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Write the tree of a commit as plain files, for the trusted PR policy to read as data (`scripts/pr_policy.py`).

    python3 scripts/head_tree.py --git-dir DIR --commit SHA --out DIR

The repository is `--git-dir`, a bare repository holding the commit and its blobs. Every file of the commit's tree
(`git ls-tree -r -l -z --full-tree`) of mode 100644 or 100755 is written under `--out` with the bytes git stores for
it, streamed from one `git cat-file --batch`. Nothing is checked out, so no filter, end-of-line conversion or export
attribute of the tree's `.gitattributes` and no hook applies, and nothing of the tree is run. A submodule (mode
160000) is left out, as a checkout without its submodules leaves an empty directory. A symbolic link (120000) refuses
the tree: a checkout would follow it to bytes that are not the tree's, so a reader of the files written would not
see what the pull request's own CI sees. So are a path with an empty, `.`, `..` or `.git` component (an absolute path
among them), a tree of more than `MAX_FILES` files or `MAX_BYTES` bytes (counted before anything is written, a blob
once for each path), and an `--out` that exists: the directory holds the commit's files and nothing else. Any failure
exits 1 and names it.

Pure standard library.
"""
import argparse
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
import tempfile

COMMIT = re.compile(r"[0-9a-f]{40}")
FILE_MODES = (b"100644", b"100755")
SUBMODULE = b"160000"
LINK = b"120000"
MAX_FILES = 200_000
MAX_BYTES = 2 << 30
CHUNK = 1 << 20


class TreeError(Exception):
    """The tree cannot be written as plain files."""


def git(git_dir, *args):
    run = subprocess.run(["git", "--git-dir", str(git_dir), *args], capture_output=True)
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
    """The (path, blob, size) of each plain file of `commit`'s tree; submodules are left out, and a link, an entry of
    another kind or a tree past the bounds is refused."""
    files = []
    for record in git(git_dir, "ls-tree", "-r", "-l", "-z", "--full-tree", commit).split(b"\0"):
        if not record:
            continue
        meta, _, raw = record.partition(b"\t")
        path = safe_path(raw)
        mode, kind, blob, size = (meta.split() + [b"", b"", b""])[:4]
        if mode == SUBMODULE and kind == b"commit":
            continue
        if mode == LINK:
            raise TreeError(f"the tree holds a symbolic link at {str(path)!r}: a checkout follows it to bytes that "
                            "are not the tree's, so its files cannot be read as data")
        if (mode not in FILE_MODES or kind != b"blob" or not COMMIT.fullmatch(blob.decode("ascii", "replace"))
                or not size.isdigit()):
            raise TreeError(f"the tree holds an entry git ls-tree describes as {meta.decode('ascii', 'replace')!r}")
        files.append((path, blob.decode("ascii"), int(size)))
        if len(files) > MAX_FILES:
            raise TreeError(f"the tree holds more than {MAX_FILES} files")
    total = sum(size for _, _, size in files)
    if total > MAX_BYTES:
        raise TreeError(f"the tree's files hold {total} bytes, more than {MAX_BYTES}")
    return files


def copy(source, blob, size, handle):
    """Copy the body of `blob` (`size` bytes and git's line break after them) from `source` to `handle`."""
    header = source.readline(128)
    if header != f"{blob} blob {size}\n".encode("ascii"):
        raise TreeError(f"git cat-file did not return the blob {blob}")
    left = size
    while left:
        chunk = source.read(min(left, CHUNK))
        if not chunk:
            raise TreeError(f"git cat-file returned the blob {blob} cut short")
        handle.write(chunk)
        left -= len(chunk)
    if source.read(1) != b"\n":
        raise TreeError(f"git cat-file returned the blob {blob} cut short")


def write(git_dir, commit, out):
    """Write `commit`'s plain files under `out`, which must not exist; the number of files written. Each blob is asked
    for when the one before it is written, and git answers each at once, so neither pipe fills."""
    if not COMMIT.fullmatch(commit):
        raise TreeError("the commit is a full forty-character SHA")
    if out.exists() or out.is_symlink():
        raise TreeError(f"{out} exists: the tree is written into a new directory")
    files = entries(git_dir, commit)
    out.mkdir(parents=True)
    with tempfile.TemporaryFile() as errors, subprocess.Popen(
            ["git", "--git-dir", str(git_dir), "cat-file", "--batch"], stdin=subprocess.PIPE,
            stdout=subprocess.PIPE, stderr=errors) as batch:
        try:
            for path, blob, size in files:
                batch.stdin.write(blob.encode("ascii") + b"\n")
                batch.stdin.flush()
                target = out.joinpath(*path.parts)
                target.parent.mkdir(parents=True, exist_ok=True)
                with open(target, "xb") as handle:
                    copy(batch.stdout, blob, size, handle)
            batch.stdin.close()
            rest = batch.stdout.read(1)
        except BrokenPipeError as error:
            raise TreeError("git cat-file stopped before the last blob") from error
        finally:
            if not batch.stdin.closed:
                batch.stdin.close()
        if batch.wait() != 0 or rest:
            errors.seek(0)
            raise TreeError(f"git cat-file failed: {errors.read(200).decode('utf-8', 'replace').strip()}")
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
