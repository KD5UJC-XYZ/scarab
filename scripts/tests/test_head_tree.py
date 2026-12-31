# SPDX-License-Identifier: Apache-2.0
"""A commit's tree is written as its plain files, byte for byte, from git's objects: no checkout, no attribute, no
link or submodule, and a path that could lead outside the directory refuses the whole tree."""
from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import head_tree

ENV = {"GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": os.devnull, "GIT_AUTHOR_NAME": "Test",
       "GIT_AUTHOR_EMAIL": "test@example.com", "GIT_COMMITTER_NAME": "Test",
       "GIT_COMMITTER_EMAIL": "test@example.com", "PATH": os.environ["PATH"]}


def git(repo, *args, stdin=None):
    return subprocess.run(["git", "--git-dir", str(repo), *args], input=stdin, capture_output=True, check=True,
                          env=ENV).stdout


def blob(repo, data):
    return git(repo, "hash-object", "-w", "--stdin", stdin=data).decode().strip()


def tree(repo, entries):
    """A tree of `entries`, (mode, kind, object, name) each, written with `git mktree`, which checks no name."""
    listing = b"".join(f"{mode} {kind} {obj}\t".encode() + name + b"\0" for mode, kind, obj, name in entries)
    return git(repo, "mktree", "-z", stdin=listing).decode().strip()


def commit(repo, tree_id):
    return git(repo, "commit-tree", tree_id, "-m", "head", stdin=b"").decode().strip()


class HeadTreeTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.repo = self.root / "head.git"
        subprocess.run(["git", "init", "-q", "--bare", str(self.repo)], check=True, env=ENV)

    def tearDown(self):
        self.tmp.cleanup()

    def write(self, commit_id, name="out"):
        return head_tree.write(self.repo, commit_id, self.root / name), self.root / name

    def test_every_plain_file_is_written_with_the_bytes_git_stores(self):
        attributes = blob(self.repo, b"* text eol=crlf filter=lfs ident\nhidden.scala export-ignore\n")
        source = blob(self.repo, b'object A:\n  val id = "$Id$"\n')
        tool = blob(self.repo, b"#!/bin/sh\nexit 0\n")
        empty = blob(self.repo, b"")
        odd = blob(self.repo, b"\xff\x00bytes\r\n")
        inner = tree(self.repo, [("100644", "blob", source, b"A.scala"), ("100644", "blob", source, b"hidden.scala")])
        top = tree(self.repo, [("100644", "blob", attributes, b".gitattributes"), ("040000", "tree", inner, b"src"),
                               ("100755", "blob", tool, b"run"), ("100644", "blob", empty, b"empty"),
                               ("100644", "blob", odd, b"name with\nnewline \xe9")])
        count, out = self.write(commit(self.repo, top))
        self.assertEqual(count, 6)
        self.assertEqual((out / "src" / "A.scala").read_bytes(), b'object A:\n  val id = "$Id$"\n',
                         "no attribute of the tree applies: no end-of-line conversion, filter or ident expansion")
        self.assertEqual((out / "src" / "hidden.scala").read_bytes(), b'object A:\n  val id = "$Id$"\n',
                         "an export-ignore attribute does not hide a file")
        self.assertEqual((out / "empty").read_bytes(), b"")
        self.assertEqual((out / os.fsdecode(b"name with\nnewline \xe9")).read_bytes(), b"\xff\x00bytes\r\n")
        self.assertEqual((out / "run").read_bytes(), b"#!/bin/sh\nexit 0\n")

    def test_a_link_or_a_submodule_is_left_out_so_nothing_leads_outside(self):
        target = blob(self.repo, b"/etc/passwd")
        plain = blob(self.repo, b"kept\n")
        top = tree(self.repo, [("120000", "blob", target, b"link"), ("160000", "commit", "a" * 40, b"module"),
                               ("100644", "blob", plain, b"kept")])
        count, out = self.write(commit(self.repo, top))
        self.assertEqual(count, 1)
        self.assertEqual(sorted(p.name for p in out.iterdir()), ["kept"])
        self.assertFalse(any(p.is_symlink() for p in out.rglob("*")))

    def test_a_path_that_could_lead_outside_refuses_the_tree(self):
        plain = blob(self.repo, b"x\n")
        for name in [b"..", b".", b".git", b".GIT"]:
            with self.subTest(name=name):
                top = tree(self.repo, [("100644", "blob", plain, name)])
                with self.assertRaisesRegex(head_tree.TreeError, "not a plain relative path"):
                    self.write(commit(self.repo, top), name=f"out-{name.hex()}")
                self.assertFalse((self.root / f"out-{name.hex()}").exists(), "nothing is written on a refusal")
        inner = tree(self.repo, [("100644", "blob", plain, b"config")])
        top = tree(self.repo, [("040000", "tree", inner, b".git")])
        with self.assertRaisesRegex(head_tree.TreeError, "not a plain relative path"):
            self.write(commit(self.repo, top), name="nested")

    def test_an_existing_directory_a_short_commit_or_a_missing_object_fails(self):
        plain = blob(self.repo, b"x\n")
        head = commit(self.repo, tree(self.repo, [("100644", "blob", plain, b"a")]))
        (self.root / "taken").mkdir()
        with self.assertRaisesRegex(head_tree.TreeError, "exists"):
            self.write(head, name="taken")
        with self.assertRaisesRegex(head_tree.TreeError, "forty-character"):
            self.write("HEAD", name="short")
        with self.assertRaisesRegex(head_tree.TreeError, "git ls-tree failed"):
            self.write("0" * 40, name="missing")

    def test_the_command_line_writes_the_tree_and_names_a_failure(self):
        plain = blob(self.repo, b"x\n")
        head = commit(self.repo, tree(self.repo, [("100644", "blob", plain, b"a")]))
        out = StringIO()
        with redirect_stdout(out):
            status = head_tree.main(["--git-dir", str(self.repo), "--commit", head, "--out", str(self.root / "cli")])
        self.assertEqual(status, 0)
        self.assertEqual(out.getvalue(), f"wrote 1 files of {head}\n")
        self.assertEqual((self.root / "cli" / "a").read_bytes(), b"x\n")
        err = StringIO()
        with redirect_stderr(err):
            status = head_tree.main(["--git-dir", str(self.repo), "--commit", head, "--out", str(self.root / "cli")])
        self.assertEqual(status, 1)
        self.assertIn("head_tree:", err.getvalue())


if __name__ == "__main__":
    unittest.main()
