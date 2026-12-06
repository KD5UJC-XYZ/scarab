# SPDX-License-Identifier: Apache-2.0
"""A merge group passes the PR policy only when every pull request its commit holds still passes it, read anew:
real git (a remote holding the queue's squashed commits) and a stand-in for the API."""
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_ci_parity
import merge_group_policy as group_policy
import pr_policy as policy

WORKFLOW = Path(__file__).resolve().parents[2] / ".github" / "workflows" / "pr-policy.yml"
ENV = {"GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": os.devnull, "GIT_AUTHOR_NAME": "Test",
       "GIT_AUTHOR_EMAIL": "test@example.com", "GIT_COMMITTER_NAME": "Test",
       "GIT_COMMITTER_EMAIL": "test@example.com", "PATH": os.environ["PATH"]}
NOW = datetime(2026, 12, 6, 12, 0, tzinfo=timezone.utc)
AUTHOR = 1
BODY = "- Level: 1\n\n## Deviations from the reference\n\nNone\n\n## Gaps\n\nNone\n"


class Queue:
    """main: B; #8 changes a.txt and #9 adds b.txt, both from B; the queue squashed #8 onto B (Q8) and #9 onto Q8
    (Q9), as GitHub does. #9 also has a later head, H9b, pushed after it was queued."""

    def __init__(self, tmp):
        self.work, self.remote = Path(tmp) / "work", Path(tmp) / "remote.git"
        self.work.mkdir()
        self.git("init", "-q", "-b", "main")
        self.base = self.commit({"a.txt": "one\n", "README.md": "docs\n"})
        self.git("checkout", "-q", "-b", "pr8")
        self.h8 = self.commit({"a.txt": "one, changed\n"})
        self.git("checkout", "-q", "-b", "pr9", self.base)
        self.h9 = self.commit({"b.txt": "new\n"})
        self.h9b = self.commit({"b.txt": "new, pushed after queuing\n"})
        self.git("checkout", "-q", "main")
        self.q8 = self.squash(self.base, self.h8)
        self.q9 = self.squash(self.q8, self.h9)
        self.git("update-ref", f"refs/heads/gh-readonly-queue/main/pr-9-{self.base}", self.q9)
        subprocess.run(["git", "clone", "-q", "--bare", str(self.work), str(self.remote)], check=True, env=ENV,
                       capture_output=True)
        for key in ("uploadpack.allowAnySHA1InWant", "uploadpack.allowFilter"):
            subprocess.run(["git", "-C", str(self.remote), "config", key, "true"], check=True, env=ENV)

    def git(self, *args):
        return subprocess.run(["git", "-C", str(self.work), *args], check=True, capture_output=True, text=True,
                              env=ENV).stdout.strip()

    def commit(self, files):
        for name, text in files.items():
            (self.work / name).write_text(text, encoding="utf-8")
        self.git("add", "-A")
        self.git("commit", "-q", "-m", "change")
        return self.git("rev-parse", "HEAD")

    def squash(self, parent, head):
        base = self.git("merge-base", parent, head)
        tree = self.git("merge-tree", "--write-tree", f"--merge-base={base}", parent, head).split("\n")[0]
        return self.git("commit-tree", tree, "-p", parent, "-m", "squashed")


def pull_request(number, head, base):
    repo = {"id": 42, "full_name": "example/scarab"}
    return {"number": number, "title": "fix(node): repair", "state": "open", "draft": False,
            "created_at": "2026-12-06T00:00:00Z", "user": {"id": AUTHOR, "type": "User"}, "body": BODY,
            "body_html": "<p>Level: 1</p>", "changed_files": 1,
            "base": {"ref": "main", "sha": base, "repo": repo}, "head": {"ref": f"pr{number}", "sha": head, "repo": repo}}


def stamp(head, start):
    fields = {"model": policy.codex_review.MODEL, "effort": "high", "level": 1, "head": head, "from": start,
              "scope": "full"}
    return {"id": 11, "body": policy.codex_review.stamp(fields) + "\nNo findings.",
            "user": {"id": AUTHOR, "type": "User"}, "html_url": "x"}


class Api:
    """A stand-in for `gh api`: the queue's entries, the pull requests, their comments and reviews."""

    def __init__(self, q, heads=None, comments=None, entries=None, queue=True):
        self.q = q
        self.heads = heads or {8: q.h8, 9: q.h9}
        self.comments = comments if comments is not None else {8: [stamp(q.h8, q.base)], 9: [stamp(q.h9, q.base)]}
        self.entries = entries if entries is not None else [(1, q.q8, 8), (2, q.q9, 9)]
        self.queue, self.calls = queue, []

    def __call__(self, *args):
        self.calls.append(args)
        path = next((a for a in args if a.startswith("repos/") or a == "graphql"), None)
        if path == "graphql":
            if self.queue is None:
                raise policy.PolicyError("the API did not answer gh api graphql")
            nodes = [{"position": p, "headCommit": {"oid": h} if h else None, "pullRequest": {"number": n}}
                     for p, h, n in self.entries]
            queue = {"entries": {"totalCount": len(nodes), "nodes": nodes}} if self.queue else None
            return json.dumps({"data": {"repository": {"mergeQueue": queue}}})
        for number in (8, 9):
            if path == f"repos/example/scarab/pulls/{number}":
                return json.dumps(pull_request(number, self.heads[number], self.q.base))
            if path == f"repos/example/scarab/issues/{number}/comments":
                return "".join(json.dumps(c) + "\n" for c in self.comments[number])
            if path == f"repos/example/scarab/pulls/{number}/reviews":
                return ""
        raise policy.PolicyError(f"unexpected call {args}")


def event(q, head=None):
    head = head or q.q9
    return {"repository": {"id": 42}, "merge_group": {
        "base_ref": "refs/heads/main", "base_sha": q.q8, "head_sha": head,
        "head_ref": f"refs/heads/gh-readonly-queue/main/pr-9-{q.base}"}}


class MergeGroupPolicyTests(unittest.TestCase):
    def check(self, q, api, group=None, tmp=None):
        git = group_policy.Git(Path(tmp) / "group.git", f"file://{q.remote}", dict(ENV))
        return group_policy.check(group or event(q), "example/scarab", 42, "transition", api, git, NOW)

    def test_a_group_whose_pull_requests_all_still_pass_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            q = Queue(tmp)
            result = self.check(q, Api(q), tmp=tmp)
            self.assertEqual([(p["number"], p["queueCommit"], p["level"]) for p in result["pullRequests"]],
                             [(9, q.q9, 1), (8, q.q8, 1)])
            # the entry ahead is checked again too, from the first entry's own group
            first = self.check(q, Api(q), event(q, q.q8), tmp=tmp)
            self.assertEqual([p["number"] for p in first["pullRequests"]], [8])

    def test_evidence_deleted_after_queuing_fails_the_group(self):
        with tempfile.TemporaryDirectory() as tmp:
            q = Queue(tmp)
            for number in (8, 9):
                comments = {8: [stamp(q.h8, q.base)], 9: [stamp(q.h9, q.base)]}
                comments[number] = []
                with self.subTest(number=number), self.assertRaisesRegex(
                        policy.PolicyError, f"#{number}: no review covers the final head"):
                    self.check(q, Api(q, comments=comments), tmp=tmp)

    def test_a_head_that_is_not_the_queued_change_fails_the_group(self):
        with tempfile.TemporaryDirectory() as tmp:
            q = Queue(tmp)
            comments = {8: [stamp(q.h8, q.base)], 9: [stamp(q.h9b, q.base)]}
            with self.assertRaisesRegex(policy.PolicyError, f"#9: the queue's commit {q.q9[:9]} is not its head"):
                self.check(q, Api(q, heads={8: q.h8, 9: q.h9b}, comments=comments), tmp=tmp)

    def test_what_cannot_be_read_or_bound_fails_the_group(self):
        with tempfile.TemporaryDirectory() as tmp:
            q = Queue(tmp)
            for name, api, message in [
                ("no answer", Api(q, queue=None), "did not answer"),
                ("no queue", Api(q, queue=False), "no merge queue"),
                ("not an entry", Api(q, entries=[(1, q.q8, 8)]), "no entry of the merge queue has"),
                ("an entry ahead missing", Api(q, entries=[(2, q.q9, 9)]), "is not a commit of the target branch"),
                ("a pull request unreadable", Api(q, entries=[(1, q.q8, 7), (2, q.q9, 9)]), "unexpected call"),
            ]:
                with self.subTest(name=name), self.assertRaisesRegex(policy.PolicyError, message):
                    self.check(q, api, tmp=tmp)
            with self.assertRaisesRegex(policy.PolicyError, "no full commit in head_sha"):
                self.check(q, Api(q), event(q, "HEAD"), tmp=tmp)

    def test_the_workflow_runs_it_on_a_merge_group_from_the_target_branch(self):
        steps = check_ci_parity.read_yaml(WORKFLOW.read_text(encoding="utf-8"))["jobs"]["metadata"]["steps"]
        step = next(s for s in steps if s.get("name") == "Validate the merge group")
        self.assertEqual(step["if"], "github.event_name == 'merge_group'")
        self.assertEqual(step["env"]["GH_TOKEN"], "${{ github.token }}")
        self.assertEqual(step["run"], 'python3 scripts/merge_group_policy.py --git-dir "$RUNNER_TEMP/merge-group.git"')


if __name__ == "__main__":
    unittest.main()
