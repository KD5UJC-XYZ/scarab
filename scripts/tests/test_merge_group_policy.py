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
from unittest import mock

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
    (Q9), as GitHub does, each built here by writing the expected files onto the parent, independently of the
    policy's `git merge-tree`. #9 also has a later head with other content, H9b, and a reworded one, H9r."""

    def __init__(self, tmp, nine=None):
        nine = nine or {"b.txt": "new\n"}
        self.work, self.remote = Path(tmp) / "work", Path(tmp) / "remote.git"
        self.work.mkdir()
        self.git("init", "-q", "-b", "main")
        self.base = self.commit({"a.txt": "one\n", "README.md": "docs\n"})
        self.git("checkout", "-q", "-b", "pr8")
        self.h8 = self.commit({"a.txt": "one, changed\n"})
        self.git("checkout", "-q", "-b", "pr9", self.base)
        self.h9 = self.commit(nine)
        self.h9b = self.commit({"b.txt": "new, pushed after queuing\n"})
        self.git("checkout", "-q", self.h9)
        self.git("commit", "-q", "--amend", "-m", "reworded")
        self.h9r = self.git("rev-parse", "HEAD")
        self.q8 = self.squash(self.base, {"a.txt": "one, changed\n"})
        self.q9 = self.squash(self.q8, nine)
        self.git("checkout", "-q", "main")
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
            (self.work / name).parent.mkdir(parents=True, exist_ok=True)
            (self.work / name).write_text(text, encoding="utf-8")
        self.git("add", "-A")
        self.git("commit", "-q", "-m", "change")
        return self.git("rev-parse", "HEAD")

    def squash(self, parent, files):
        self.git("checkout", "-q", "--detach", parent)
        return self.commit(files)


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

    def __init__(self, q, heads=None, comments=None, entries=None, queue=True, page=None, total=None):
        self.q = q
        self.heads = heads or {8: q.h8, 9: q.h9}
        self.comments = comments if comments is not None else {8: [stamp(q.h8, q.base)], 9: [stamp(q.h9, q.base)]}
        self.entries = entries if entries is not None else [(1, q.q8, 8), (2, q.q9, 9)]
        self.queue, self.calls, self.page, self.total = queue, [], page, total

    def __call__(self, *args):
        self.calls.append(args)
        path = next((a for a in args if a.startswith("repos/") or a == "graphql"), None)
        if path == "graphql":
            if self.queue is None:
                raise policy.PolicyError("the API did not answer gh api graphql")
            nodes = [{"position": p, "headCommit": {"oid": h} if h else None, "pullRequest": {"number": n}}
                     for p, h, n in self.entries]
            first = int(next(a for a in args if a.startswith("first=")).split("=", 1)[1])
            after = next((int(a.split("=", 1)[1]) for a in args if a.startswith("after=")), 0)
            size = self.page or first
            page = nodes[after:after + size]
            more = after + size < len(nodes)
            total = self.total(after) if callable(self.total) else len(nodes)
            queue = {"entries": {"totalCount": total, "nodes": page,
                                 "pageInfo": {"hasNextPage": more, "endCursor": str(after + size) if more else None}}}
            return json.dumps({"data": {"repository": {"mergeQueue": queue if self.queue else None}}})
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

    def test_the_storage_check_receives_each_validated_constituent(self):
        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(
                policy, "check_storage_format", wraps=policy.check_storage_format) as storage:
            q = Queue(tmp)
            self.check(q, Api(q), tmp=tmp)
            self.assertEqual(storage.call_args_list, [
                mock.call(pull_request(9, q.h9, q.base), ["b.txt"], NOW, queued=True),
                mock.call(pull_request(8, q.h8, q.base), ["a.txt"], NOW, queued=True),
            ])

    def test_the_control_check_receives_each_constituent_with_its_guard_registry(self):
        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(
                policy, "check_control", wraps=policy.check_control) as control:
            q = Queue(tmp)
            self.check(q, Api(q), tmp=tmp)
            self.assertEqual(control.call_args_list, [
                mock.call(pull_request(9, q.h9, q.base), ["b.txt"], False, None),
                mock.call(pull_request(8, q.h8, q.base), ["a.txt"], False, None),
            ])
        registry = json.loads((Path(__file__).resolve().parents[2] / policy.GUARDS_REGISTRY).read_text())
        for name, guards, refused in [("adds a guard", registry["guards"] + [{"id": "new", "title": "new",
                                                                               "argv": ["scripts/new.py"]}], False),
                                      ("drops a guard", registry["guards"][1:], True)]:
            with self.subTest(name=name), tempfile.TemporaryDirectory() as tmp:
                q = Queue(tmp, nine={policy.GUARDS_REGISTRY: json.dumps(dict(registry, guards=guards))})
                if refused:
                    with self.assertRaisesRegex(policy.PolicyError, "#9: .*titled with the type ci"):
                        self.check(q, Api(q), tmp=tmp)
                else:
                    self.assertEqual(len(self.check(q, Api(q), tmp=tmp)["pullRequests"]), 2)
        real = group_policy.Git.run

        def unreadable(git, *args, check=True, **kwargs):
            if args[:1] == ("show",) and args[1].endswith(":" + policy.GUARDS_REGISTRY):
                if check:
                    raise policy.PolicyError("git show failed: the blob was not fetched")
                return subprocess.CompletedProcess(args, 128, "", "the blob was not fetched")
            return real(git, *args, check=check, **kwargs)

        # the target's own guards pass when read, so only the failed read refuses #9; a read that did not check its
        # status would take the registry for removed and refuse #9 for its title instead
        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(group_policy.Git, "run", unreadable):
            q = Queue(tmp, nine={policy.GUARDS_REGISTRY: json.dumps(registry)})
            with self.assertRaisesRegex(policy.PolicyError, "git show failed"):
                self.check(q, Api(q), tmp=tmp)

    def test_evidence_deleted_after_queuing_fails_the_group(self):
        with tempfile.TemporaryDirectory() as tmp:
            q = Queue(tmp)
            for number in (8, 9):
                comments = {8: [stamp(q.h8, q.base)], 9: [stamp(q.h9, q.base)]}
                comments[number] = []
                with self.subTest(number=number), self.assertRaisesRegex(
                        policy.PolicyError, f"#{number}: no review covers the final head"):
                    self.check(q, Api(q, comments=comments), tmp=tmp)

    def test_a_head_whose_content_is_not_the_queued_change_fails_the_group(self):
        with tempfile.TemporaryDirectory() as tmp:
            q = Queue(tmp)
            comments = {8: [stamp(q.h8, q.base)], 9: [stamp(q.h9b, q.base)]}
            with self.assertRaisesRegex(policy.PolicyError,
                                        f"#9: the queue's commit {q.q9[:9]} does not hold its head"):
                self.check(q, Api(q, heads={8: q.h8, 9: q.h9b}, comments=comments), tmp=tmp)
            # the content is bound, not the head's name: a reworded head with the same content passes
            comments = {8: [stamp(q.h8, q.base)], 9: [stamp(q.h9r, q.base)]}
            self.assertEqual(len(self.check(q, Api(q, heads={8: q.h8, 9: q.h9r}, comments=comments),
                                            tmp=tmp)["pullRequests"]), 2)

    def test_the_queue_is_read_page_by_page_and_fails_closed(self):
        with tempfile.TemporaryDirectory() as tmp:
            q = Queue(tmp)
            entries = [(1, q.q8, 8), (2, q.q9, 9)] + [(3 + i, None, 100 + i) for i in range(150)]
            api = Api(q, entries=entries, page=1)
            self.assertEqual([p["number"] for p in self.check(q, api, tmp=tmp)["pullRequests"]], [9, 8])
            self.assertEqual(sum(1 for call in api.calls if call[0] == "graphql"), len(entries))
            self.assertEqual([p["number"] for p in self.check(q, Api(q, entries=entries), tmp=tmp)["pullRequests"]],
                             [9, 8])
            for name, total in [("count changes", lambda after: 152 + after), ("count short", lambda after: 1),
                                ("count long", lambda after: 153)]:
                with self.subTest(name=name), self.assertRaisesRegex(
                        policy.PolicyError, "changed while it was read|were not all read"):
                    self.check(q, Api(q, entries=entries, page=50, total=total), tmp=tmp)

    def test_the_queue_order_must_be_the_commit_chain(self):
        with tempfile.TemporaryDirectory() as tmp:
            q = Queue(tmp)
            for name, entries, message in [
                ("an entry ahead without a commit", [(1, None, 7), (2, q.q8, 8), (3, q.q9, 9)], "have no commit: #7"),
                ("an entry ahead off the chain", [(1, q.h9b, 7), (2, q.q8, 8), (3, q.q9, 9)], "the queue's order puts"),
                ("out of order", [(1, q.q9, 9), (2, q.q8, 8)], "is the commit of another entry"),
                ("out of order, the later group", [(1, q.q8, 8), (2, q.h9b, 10), (3, q.q9, 9)],
                 "the queue's order puts"),
                ("a commit named twice", [(1, q.q8, 8), (2, q.q9, 9), (3, q.q9, 10)], "a commit for two entries"),
                ("a position named twice", [(1, q.q8, 8), (1, q.q9, 9)], "a position twice"),
                ("an entry ahead missing", [(2, q.q9, 9)], "is the commit of another entry|not a commit of the target"),
            ]:
                with self.subTest(name=name), self.assertRaisesRegex(policy.PolicyError, message):
                    self.check(q, Api(q, entries=entries), tmp=tmp)

    def test_what_cannot_be_read_or_bound_fails_the_group(self):
        with tempfile.TemporaryDirectory() as tmp:
            q = Queue(tmp)
            for name, api, message in [
                ("no answer", Api(q, queue=None), "did not answer"),
                ("no queue", Api(q, queue=False), "no merge queue"),
                ("not an entry", Api(q, entries=[(1, q.q8, 8)]), "no entry of the merge queue has"),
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


class PromotionGroupTests(unittest.TestCase):
    """main: B; dev: B, D1, D2; the queue of main merges D1, as GitHub does, into one commit with parents B and D1."""

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = Path(tmp.name)
        self.work = self.tmp / "work"
        self.work.mkdir()
        self.git("init", "-q", "-b", "main")
        self.base = self.commit("a.txt", "one")
        self.git("checkout", "-q", "-b", "dev")
        self.snapshot = self.commit("a.txt", "two")
        self.commit("a.txt", "three")
        self.merged = self.merge(self.base, self.snapshot)
        self.evidence = mock.patch.object(group_policy.promotion_evidence, "check_commit", return_value=7)
        self.asked = self.evidence.start()
        self.addCleanup(self.evidence.stop)

    def git(self, *args):
        return subprocess.run(["git", "-C", str(self.work), *args], check=True, capture_output=True, text=True,
                              env=ENV).stdout.strip()

    def commit(self, name, text):
        (self.work / name).write_text(text, encoding="utf-8")
        self.git("add", name)
        self.git("commit", "-q", "-m", text)
        return self.git("rev-parse", "HEAD")

    def merge(self, *parents, tree=None):
        args = [arg for parent in parents for arg in ("-p", parent)]
        return self.git("commit-tree", tree or parents[-1] + "^{tree}", *args, "-m", "promotion")

    def check(self, head=None, ref=None, source=None, entries=None, mode="dev-only-main"):
        head = head or self.merged
        self.git("update-ref", f"refs/heads/gh-readonly-queue/main/pr-8-{self.base}", head)
        remote = self.tmp / "remote.git"
        if not remote.exists():
            self.git("clone", "-q", "--bare", str(self.work), str(remote))
            for key in ("uploadpack.allowAnySHA1InWant", "uploadpack.allowFilter"):
                subprocess.run(["git", "-C", str(remote), "config", key, "true"], check=True, env=ENV)
        else:
            self.git("push", "-q", "--force", str(remote), "refs/heads/*:refs/heads/*")
        source = source or self.snapshot
        pr = pull_request(8, source, self.base)
        pr["head"]["ref"] = ref or f"promote/{source}"
        pr["body"] = ""

        def api(*args):
            path = next((a for a in args if a.startswith("repos/") or a == "graphql"), None)
            if path == "graphql":
                nodes = [{"position": p, "headCommit": {"oid": h}, "pullRequest": {"number": n}}
                         for p, h, n in entries or [(1, head, 8)]]
                return json.dumps({"data": {"repository": {"mergeQueue": {"entries": {
                    "totalCount": len(nodes), "nodes": nodes, "pageInfo": {"hasNextPage": False}}}}}})
            return json.dumps(pr) if path == "repos/example/scarab/pulls/8" else ""
        group = {"repository": {"id": 42}, "merge_group": {
            "base_ref": "refs/heads/main", "base_sha": self.base, "head_sha": head,
            "head_ref": f"refs/heads/gh-readonly-queue/main/pr-8-{self.base}"}}
        store = tempfile.mkdtemp(dir=self.tmp)
        git = group_policy.Git(Path(store) / "group.git", f"file://{remote}", dict(ENV))
        return group_policy.check(group, "example/scarab", 42, mode, api, git, NOW)

    def refused(self, message, **kwargs):
        with self.assertRaisesRegex(policy.PolicyError, message):
            self.check(**kwargs)

    def test_a_snapshot_with_its_evidence_passes(self):
        self.assertEqual([p["number"] for p in self.check()["pullRequests"]], [8])
        self.assertEqual(self.asked.call_args.args[1:], ("example/scarab", self.snapshot))

    def test_a_snapshot_without_its_evidence_is_refused_in_the_queue(self):
        self.asked.side_effect = policy.PolicyError("the promotion's tests have not run")
        self.refused("#8: the promotion's tests have not run")

    def test_another_pull_request_on_the_same_commit_is_refused(self):
        for ref in ("feature", "dev", f"promote/{self.base}"):
            with self.subTest(ref):
                self.refused("does not merge its promote/", ref=ref)
        self.refused("does not merge its promote/", source=self.base)

    def test_a_commit_that_is_not_the_merge_of_main_and_the_snapshot_is_refused(self):
        self.refused("must merge", head=self.merge(self.base, tree=self.snapshot + "^{tree}"))
        self.refused("must merge", head=self.merge(self.base, self.git("rev-parse", "dev"), self.snapshot))
        self.refused("another entry is ahead", head=self.merge(self.git("rev-parse", "dev"), self.snapshot))
        self.refused("main has a change that dev lacks",
                     head=self.merge(self.base, self.snapshot, tree=self.base + "^{tree}"))

    def test_before_the_cutover_main_squashes_as_before(self):
        self.refused("the queue must squash", mode="transition")

    def test_before_the_cutover_a_promotion_does_not_pass_as_a_squashed_entry(self):
        squashed = self.merge(self.base, tree=self.snapshot + "^{tree}")
        self.refused("after the cutover only|does not hold its head", head=squashed, mode="transition")


if __name__ == "__main__":
    unittest.main()
