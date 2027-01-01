# SPDX-License-Identifier: Apache-2.0
"""A change's base is where it left main or dev, whichever is newer: before the cutover, after it and right after a
promotion."""
import json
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

    def test_in_ci_it_is_the_first_parent_and_a_promotion_has_none(self):
        main = self.commit("main")
        merged = self.commit("merge", main, self.first)
        self.at("main", merged)
        ci = {"GITHUB_ACTIONS": "true", "GITHUB_BASE_REF": "dev", "SCARAB_PROMOTION_POLICY": "dev-only-main"}
        for event in ("pull_request", "merge_group"):
            self.assertEqual(change_base.base(self.root, ci | {"GITHUB_EVENT_NAME": event}), main)
            promotion = change_base.base(self.root, ci | {"GITHUB_EVENT_NAME": event, "GITHUB_BASE_REF": "main"})
            self.assertEqual((type(promotion), promotion.missing), (change_base.NoBase, False))
        event = self.root / "event.json"
        push = ci | {"GITHUB_BASE_REF": "", "GITHUB_REF_NAME": "main", "SCARAB_PROMOTION_POLICY": "", "GITHUB_EVENT_NAME": "push",
                     "GITHUB_EVENT_PATH": str(event)}
        event.write_text(json.dumps({"before": self.first}))
        self.assertEqual(change_base.base(self.root, push), self.first, "not origin/main, which is the pushed commit")
        event.write_text(json.dumps({"before": "0" * 40}))
        self.assertTrue(change_base.base(self.root, push).missing)
        self.git("reset", "-q", "--soft", self.first)
        self.assertTrue(change_base.base(self.root, ci | {"GITHUB_EVENT_NAME": "merge_group"}).missing)

    def test_a_release_is_compared_with_what_main_holds(self):
        promoted = self.commit("promoted")
        release = self.commit("release", self.first, promoted)
        later = self.commit("later", promoted)
        fix = self.commit("urgent fix", release)
        ci = {"GITHUB_ACTIONS": "true", "GITHUB_EVENT_NAME": "pull_request", "GITHUB_BASE_REF": "release/alpha",
              "GITHUB_REF_NAME": "7/merge"}
        self.at("main", later)
        for head, base in ((later, later), (fix, release), (self.commit("join", later, release), later),
                           (self.commit("a fix that took main", fix, later), release)):
            self.commit("merge", release, head)
            self.assertEqual(change_base.base(self.root, ci), base)
        self.assertEqual(change_base.base(self.root, {**ci, "GITHUB_BASE_REF": "dev"}), release)
        # main and the release branch each merged dev: the two have more than one newest common commit
        proposal = self.commit("proposal", promoted)
        self.at("main", self.commit("promotion", later, proposal))
        self.commit("merge", self.commit("release of main", release, later), proposal)
        self.assertEqual(change_base.base(self.root, ci), proposal)
        self.git("update-ref", "-d", "refs/remotes/origin/main")
        self.assertTrue(change_base.base(self.root, ci).missing)

    def test_a_join_brings_the_release_branch_s_proposals_alone(self):
        def tree(parents, **files):
            self.git("read-tree", "--empty")
            for name, text in files.items():
                blob = subprocess.run(["git", "-C", str(self.root), "hash-object", "-w", "--stdin"], input=text, check=True,
                                      capture_output=True, text=True, env=ENV).stdout.strip()
                path = {"receipt": ".release/proposals/1.json", "code": "code"}[name]
                self.git("update-index", "--add", "--cacheinfo", f"100644,{blob},{path}")
            return self.commit("made", *parents)
        promoted = tree((self.first,), code="new")
        released = tree((self.first,), code="old", receipt="urgent")
        later = tree((released,), code="old", receipt="urgent")
        self.at("main", promoted)
        ci = {"GITHUB_ACTIONS": "true", "GITHUB_EVENT_NAME": "pull_request", "GITHUB_BASE_REF": "release/alpha"}
        both = (promoted, released)
        for parents, files, base in (
                (both, {"code": "new", "receipt": "urgent"}, promoted),
                (both, {"code": "edited", "receipt": "urgent"}, later), (both, {"receipt": "urgent"}, later),
                (both, {"code": "new", "receipt": "edited"}, later),
                ((released, promoted), {"code": "new", "receipt": "urgent"}, later),
                ((*both, self.first), {"code": "new", "receipt": "urgent"}, later)):
            with self.subTest(parents=parents, files=files):
                self.commit("merge", later, tree(parents, **files))  # the branch moved on since the join
                self.assertEqual(change_base.base(self.root, ci), base)

    def test_a_promotion_is_what_enters_main_after_the_cutover(self):
        on = {"SCARAB_PROMOTION_POLICY": "dev-only-main"}
        queue = "refs/heads/gh-readonly-queue/{}/pr-8-" + "a" * 40
        for run, expected in [
            ({"GITHUB_BASE_REF": "main", "GITHUB_REF_NAME": "8/merge"}, True), ({"GITHUB_REF_NAME": "main"}, True),
            ({"GITHUB_REF": queue.format("main")}, True), ({"GITHUB_REF": queue.format("dev")}, False),
            ({"GITHUB_BASE_REF": "dev", "GITHUB_REF_NAME": "main"}, False), ({}, False),
        ]:
            with self.subTest(run):
                self.assertEqual(change_base.is_promotion(on | run), expected)
                for before in ({}, {"SCARAB_PROMOTION_POLICY": ""}, {"SCARAB_PROMOTION_POLICY": "transition"}):
                    self.assertFalse(change_base.is_promotion(before | run))

    def test_a_checkout_that_knows_neither_has_none(self):
        self.assertIsNone(change_base.merge_base(self.root))
        with self.assertRaisesRegex(codex_review.ReviewError, "--pr-base"):
            codex_review.change_base(self.root)


if __name__ == "__main__":
    unittest.main()
