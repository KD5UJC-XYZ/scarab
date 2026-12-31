# SPDX-License-Identifier: Apache-2.0
"""A change's base is where it left main or dev, whichever is newer: before the cutover, after it and right after a
promotion."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import change_base
import codex_review

ENV = {"GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": os.devnull, "PATH": os.environ["PATH"],
       **{f"GIT_{who}_{what}": "test@example.com" for who in ("AUTHOR", "COMMITTER") for what in ("NAME", "EMAIL")}}


class ChangeBaseTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.git("init", "-q", "-b", "work")
        self.first = self.commit("first")

    def git(self, *args):
        return subprocess.run(["git", "-C", str(self.root), *args], check=True, capture_output=True, text=True,
                              env=ENV).stdout.strip()

    def commit(self, message, *parents):
        tree = self.git("write-tree")
        at = parents or ([self.git("rev-parse", "HEAD")] if message != "first" else [])
        made = self.git("commit-tree", tree, "-m", message, *[a for p in at for a in ("-p", p)])
        self.git("reset", "-q", "--soft", made)
        return made

    def at(self, branch, commit):
        self.git("update-ref", f"refs/remotes/origin/{branch}", commit)

    def base(self, expected):
        self.assertEqual(change_base.merge_base(self.root), expected)
        self.assertEqual(codex_review.change_base(self.root), expected)

    def test_before_the_cutover_it_is_main(self):
        main = self.commit("main")
        self.commit("change")
        self.at("main", main)
        self.base(main)
        self.at("dev", self.first)
        self.base(main)

    def test_after_the_cutover_it_is_dev(self):
        dev = self.commit("dev")
        self.commit("change")
        self.at("main", self.first)
        self.at("dev", dev)
        self.base(dev)
        self.at("main", self.commit("promotion", self.first, dev))
        self.git("reset", "-q", "--soft", dev)
        self.commit("change")
        self.base(dev)

    def test_a_checkout_that_knows_neither_has_none(self):
        self.assertIsNone(change_base.merge_base(self.root))
        with self.assertRaisesRegex(codex_review.ReviewError, "--pr-base"):
            codex_review.change_base(self.root)


if __name__ == "__main__":
    unittest.main()
