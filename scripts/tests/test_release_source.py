#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Tests of scripts/release_source.py: which pull requests bring a release branch only what `main` holds."""
import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import pr_policy as policy  # noqa: E402
import promotion_rules  # noqa: E402
import release_source as source  # noqa: E402

HEAD, BASE, PROMOTED, RELEASED, BLOB, OTHER = (c * 40 for c in "abcdef")
FILE = ".release/proposals/alpha.json"


def pull_request(base="release/alpha", source_id=42, head=HEAD):
    name = "example/scarab"
    return {"base": {"ref": base, "sha": BASE, "repo": {"id": 42, "full_name": name}},
            "head": {"ref": "anything", "sha": head,
                     "repo": {"id": source_id, "full_name": name if source_id == 42 else "fork/scarab"}}}


class Api:
    """GitHub's answers about a small history: `held` are the (commit, tip) pairs where the tip holds the commit."""

    def __init__(self, held=(), parents=(PROMOTED,), files=(), blobs=None):
        self.held, self.parents, self.files, self.blobs = set(held), parents, files, blobs or {}
        self.calls = []

    def __call__(self, path):
        self.calls.append(path)
        path = path.removeprefix("repos/example/scarab/")
        if path.startswith("git/commits/"):
            return json.dumps({"parents": [{"sha": sha} for sha in self.parents]})
        if path.startswith("contents/"):
            return json.dumps({"sha": self.blobs[path.removeprefix("contents/")]})
        commit, tip = path.removeprefix("compare/").split("?")[0].split("...")
        return json.dumps({"merge_base_commit": {"sha": commit if (commit, tip) in self.held else OTHER},
                           "files": list(self.files)})


JOINED = dict(held={(PROMOTED, "main"), (RELEASED, BASE)}, parents=(PROMOTED, RELEASED),
              files=[{"filename": FILE, "status": "modified", "sha": BLOB}], blobs={f"{FILE}?ref={RELEASED}": BLOB})


class ReleaseSourceTest(unittest.TestCase):
    def answer(self, pr=None, **history):
        self.api = Api(**history)
        return source.on_main(self.api, "example/scarab", pull_request() if pr is None else pr)

    def test_a_commit_of_main(self):
        self.assertTrue(self.answer(held={(HEAD, "main")}))

    def test_an_urgent_fix_is_judged_whole(self):
        self.assertFalse(self.answer())
        self.assertFalse(self.answer(parents=(RELEASED,), held={(RELEASED, BASE)}))

    def test_another_target_or_a_fork_is_none_and_nothing_is_asked(self):
        for pr in (pull_request(base="main"), pull_request(base="dev"), pull_request(base="release/other"),
                   pull_request(source_id=900)):
            with self.subTest(pr["base"]["ref"]):
                self.assertFalse(self.answer(pr, held={(HEAD, "main")}))
                self.assertEqual(self.api.calls, [])

    def test_a_join_takes_only_the_release_branchs_proposals(self):
        self.assertTrue(self.answer(**JOINED))
        changed = {"filename": FILE, "status": "modified", "sha": BLOB}
        for name, change in {
            "the first parent is not on main": {"held": {(RELEASED, BASE)}},
            "the second is not on the release branch": {"held": {(PROMOTED, "main")}},
            "the parents the other way round": {"parents": (RELEASED, PROMOTED)},
            "three parents": {"parents": (PROMOTED, RELEASED, OTHER)},
            "another file": {"files": [changed, dict(changed, filename="node/A.scala")]},
            "a name that only starts like it": {"files": [dict(changed, filename=".release/proposalsX/a")]},
            "a removed proposal": {"files": [dict(changed, status="removed")]},
            "a renamed file": {"files": [dict(changed, status="renamed")]},
            "a proposal the release branch does not have so": {"blobs": {f"{FILE}?ref={RELEASED}": OTHER}},
            "a list GitHub may have cut": {"files": [changed] * source.FILES},
        }.items():
            with self.subTest(name):
                self.assertFalse(self.answer(**dict(JOINED, **change)))

    def test_an_answer_that_was_not_read_fails(self):
        for answer in ("[]", "no JSON", "{}", '{"merge_base_commit": {"sha": "short"}}'):
            with self.subTest(answer), self.assertRaises(policy.PolicyError):
                source.on_main(lambda path, answer=answer: answer, "example/scarab", pull_request())

    def test_the_release_branches_are_the_protected_ones(self):
        self.assertEqual(list(policy.RELEASE_BRANCHES), promotion_rules.RELEASE_BRANCHES)


if __name__ == "__main__":
    unittest.main()
