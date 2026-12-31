# SPDX-License-Identifier: Apache-2.0
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_ci_parity
import roadmap_sync as rs


def pr(**overrides):
    base = {"headRefName": rs.BRANCH, "baseRefName": "dev", "headRefOid": "a" * 40, "author": {"login": "app/scarab-sync"},
            "files": [{"path": "docs/data/issue-states.json"}, {"path": "docs/roadmap.md"}],
            "statusCheckRollup": [*({"name": name, "workflowName": "CI", "status": "COMPLETED", "conclusion": "SUCCESS"}
                                    for name in rs.CHECKS),
                                  {"name": "preview", "status": "COMPLETED", "conclusion": "SKIPPED"}],
            "mergeable": "MERGEABLE"}
    base.update(overrides)
    return base


class VerdictCase(unittest.TestCase):
    def test_the_apps_green_snapshot_pull_request_merges(self):
        self.assertTrue(rs.verdict(pr(), "scarab-sync", "dev").merge)
        self.assertTrue(rs.verdict(pr(author={"login": "scarab-sync[bot]"}, files=[{"path": "docs/roadmap.md"}]),
                                   "scarab-sync", "dev").merge)

    def test_anything_else_stays_open(self):
        for case, reason in [
            (pr(headRefName="feature"), "not the bot/roadmap-sync branch"),
            (pr(baseRefName="main"), "targets main, not dev"),
            (pr(author={"login": "ottobot-ai"}), "is not the sync App"),
            (pr(files=[{"path": "docs/roadmap.md"}, {"path": "scripts/render_roadmap.py"}]), "scripts/render_roadmap.py"),
            (pr(files=[]), "changes files other"),
            (pr(statusCheckRollup=[]), "no checks have run"),
            (pr(statusCheckRollup=[{"name": "scripts", "status": "IN_PROGRESS", "conclusion": ""}]), "pending"),
            (pr(statusCheckRollup=[{"name": "scripts", "status": "COMPLETED", "conclusion": "FAILURE"}]), "FAILURE"),
            (pr(statusCheckRollup=pr()["statusCheckRollup"][1:]), f"not passed: {rs.CHECKS[0]}"),
            (pr(statusCheckRollup=[*pr()["statusCheckRollup"][1:], {"context": rs.CHECKS[0], "state": "SUCCESS"}]),
             f"not passed: {rs.CHECKS[0]}"),
            (pr(mergeable="CONFLICTING"), "CONFLICTING"),
        ]:
            with self.subTest(reason=reason):
                decided = rs.verdict(case, "scarab-sync", "dev")
                self.assertFalse(decided.merge)
                self.assertIn(reason, decided.reason)


def no_sleep(seconds):
    raise AssertionError(f"slept {seconds}s for a pull request whose mergeable state was known")


class MergeCase(unittest.TestCase):
    def test_the_merge_is_pinned_to_the_checked_head(self):
        calls = []

        def run(args):
            calls.append(list(args))
            if args[:2] == ["pr", "list"]:
                return json.dumps([{"number": 76, "isCrossRepository": True}, {"number": 77, "isCrossRepository": False}])
            if args[:2] == ["pr", "view"]:
                return json.dumps(pr())
            if args[0] == "api":
                return '{"files": [{"filename": "docs/other.md"}]}'
            return ""
        self.assertIn("merged #77", rs.merge("scarab-sync", "dev", False, run, no_sleep))
        self.assertEqual(calls[-1], ["pr", "merge", "77", "--repo", rs.REPOSITORY, "--squash", "--admin",
                                     "--match-head-commit", "a" * 40])
        calls.clear()
        self.assertIn("would merge #77", rs.merge("scarab-sync", "dev", True, run, no_sleep))
        self.assertFalse(any(c[:2] == ["pr", "merge"] for c in calls))

    def test_an_unknown_mergeable_state_is_read_again(self):
        answers = iter(["UNKNOWN", "UNKNOWN", "MERGEABLE"])
        calls, slept = [], []

        def run(args):
            calls.append(list(args))
            if args[:2] == ["pr", "list"]:
                return json.dumps([{"number": 76, "isCrossRepository": True}, {"number": 77, "isCrossRepository": False}])
            if args[:2] == ["pr", "view"]:
                return json.dumps(pr(mergeable=next(answers)))
            if args[0] == "api":
                return '{"files": []}'
            return ""
        self.assertIn("merged #77", rs.merge("scarab-sync", "dev", False, run, slept.append))
        self.assertEqual(sum(c[:2] == ["pr", "view"] for c in calls), 3)
        self.assertEqual(slept, [rs.MERGEABLE_WAIT_SECONDS] * 2)

    def test_a_state_that_stays_unknown_leaves_it_open(self):
        calls, slept = [], []

        def run(args):
            calls.append(list(args))
            if args[:2] == ["pr", "list"]:
                return json.dumps([{"number": 76, "isCrossRepository": True}, {"number": 77, "isCrossRepository": False}])
            return json.dumps(pr(mergeable="UNKNOWN"))
        self.assertIn("left open: GitHub reports it UNKNOWN", rs.merge("scarab-sync", "dev", False, run, slept.append))
        self.assertEqual(sum(c[:2] == ["pr", "view"] for c in calls), rs.MERGEABLE_ATTEMPTS)
        self.assertEqual(len(slept), rs.MERGEABLE_ATTEMPTS - 1)
        self.assertFalse(any(c[:2] == ["pr", "merge"] for c in calls))

    def test_a_target_that_changed_what_is_rendered_leaves_it_open(self):
        for files, reason in [([{"filename": "docs/data/roadmap.json"}], "dev changed since: docs/data/roadmap.json"),
                              ([{"filename": "scripts/x.py", "previous_filename": "scripts/render_roadmap.py"}],
                               "scripts/render_roadmap.py"),
                              ([{"filename": f"f{n}"} for n in range(rs.COMPARED_FILES)], "not read whole"),
                              (None, "not read whole")]:
            calls = []

            def run(args, files=files, calls=calls):
                calls.append(list(args))
                if args[:2] == ["pr", "list"]:
                    return json.dumps([{"number": 77, "isCrossRepository": False}])
                return json.dumps(pr() if args[0] == "pr" else {"files": files})
            with self.subTest(reason=reason):
                self.assertIn(reason, rs.merge("scarab-sync", "dev", False, run, no_sleep))
                self.assertFalse(any(c[:2] == ["pr", "merge"] for c in calls))

    def test_a_fork_s_branch_of_the_same_name_is_not_taken_for_it(self):
        self.assertIn("no open", rs.merge("scarab-sync", "dev", False,
                                          lambda args: '[{"number": 76, "isCrossRepository": true}]', no_sleep))

    def test_no_open_pull_request_is_nothing_to_do(self):
        self.assertIn("no open", rs.merge("scarab-sync", "dev", False, lambda args: "[]", no_sleep))


class CommitCase(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root, self.files = Path(temporary.name) / "repo", Path(temporary.name) / "files"
        for place, states in ((self.root, "{}"), (self.files, '{"1": "open"}')):
            (place / "docs/data").mkdir(parents=True)
            (place / "docs/data/issue-states.json").write_text(states)
            (place / "docs/roadmap.md").write_text(states)
        self.git("init", "-q", "-b", "main")
        self.git("add", "docs")
        self.git("commit", "-q", "-m", "base")
        self.base = self.git("rev-parse", "HEAD")
        self.git("update-ref", "refs/remotes/origin/dev", self.base)

    def git(self, *args):
        return subprocess.run(["git", "-C", str(self.root), *args], check=True, capture_output=True, text=True,
                              env={**os.environ, **rs.COMMITTER}).stdout.strip()

    def test_it_commits_the_two_files_on_the_commit_they_were_rendered_from(self):
        made = rs.commit(self.files, self.base, "dev", self.root)
        self.assertEqual(self.git("rev-parse", f"{made}^"), self.base)
        self.assertEqual(set(self.git("diff", "--name-only", self.base, made).splitlines()), rs.SYNC_FILES)
        self.assertEqual(self.git("show", f"{made}:docs/data/issue-states.json"), '{"1": "open"}')
        self.assertEqual((self.git("rev-parse", "HEAD"), self.git("status", "--porcelain")), (self.base, ""))

    def test_a_link_in_the_target_s_tree_leads_no_write_elsewhere(self):
        outside = self.files.parent / "outside"
        outside.write_text("untouched")
        (self.root / "docs/roadmap.md").unlink()
        (self.root / "docs/roadmap.md").symlink_to(outside)
        self.git("add", "docs")
        self.git("commit", "-q", "-m", "link")
        self.git("update-ref", "refs/remotes/origin/dev", "HEAD")
        made = rs.commit(self.files, self.git("rev-parse", "HEAD"), "dev", self.root)
        self.assertEqual(outside.read_text(), "untouched")
        self.assertTrue(self.git("ls-tree", made, "docs/roadmap.md").startswith("100644 blob"))

    def test_anything_else_is_refused(self):
        def extra():
            (self.files / "docs/more.md").write_text("x")

        def link():
            (self.files / "docs/roadmap.md").unlink()
            (self.files / "docs/roadmap.md").symlink_to("/etc/hostname")

        def malformed():
            (self.files / "docs/data/issue-states.json").write_text("{")
        for change, reason in ((extra, "more.md"), (link, "not a regular file"), (malformed, "malformed")):
            with self.subTest(reason):
                self.setUp()
                change()
                with self.assertRaisesRegex(RuntimeError, reason):
                    rs.commit(self.files, self.base, "dev", self.root)
                self.assertEqual(self.git("rev-parse", "HEAD"), self.base)
        self.setUp()
        self.git("commit", "-q", "--allow-empty", "-m", "elsewhere")
        with self.assertRaisesRegex(RuntimeError, "merge-base"):
            rs.commit(self.files, self.git("rev-parse", "HEAD"), "dev", self.root)

    def test_the_target_s_code_never_runs_beside_the_app_s_key(self):
        jobs = check_ci_parity.read_yaml((Path(__file__).resolve().parents[2] / ".github/workflows/triage.yml")
                                         .read_text(encoding="utf-8"))["jobs"]
        for name, job in jobs.items():
            keyed = "SCARAB_SYNC_APP_PRIVATE_KEY" in json.dumps(job)
            with self.subTest(name):
                self.assertEqual(job.get("environment") == "roadmap-sync", keyed)
                if keyed:
                    self.assertFalse(any("render_roadmap.py" in step.get("run", "").split("--body")[0]
                                         for step in job["steps"]))
                    self.assertTrue(all("ref" not in (step.get("with") or {}) for step in job["steps"]))
        self.assertEqual(jobs["render"]["permissions"], {"contents": "read", "issues": "read"})


MAIN_ONLY = {"name": "roadmap-sync", "deployment_branch_policy": {"protected_branches": False,
                                                                   "custom_branch_policies": True}}


class EnvironmentCase(unittest.TestCase):
    def test_an_environment_that_deploys_from_main_alone_may_start_the_job(self):
        self.assertTrue(rs.environment_verdict([MAIN_ONLY], [{"type": "branch", "name": "main"}]).merge)

    def test_anything_else_skips_the_job(self):
        for environments, policies, reason in [
            ([], [], "does not exist"),
            ([dict(MAIN_ONLY, name="release-prod")], [], "does not exist"),
            ([dict(MAIN_ONLY, deployment_branch_policy=None)], [], "selected branches"),
            ([dict(MAIN_ONLY, deployment_branch_policy={"protected_branches": True, "custom_branch_policies": False})],
             [], "selected branches"),
            ([MAIN_ONLY], [], "not from main alone"),
            ([MAIN_ONLY], [{"type": "branch", "name": "main"}, {"type": "branch", "name": "*"}], "not from main alone"),
            ([MAIN_ONLY], [{"type": "tag", "name": "main"}], "not from main alone"),
        ]:
            with self.subTest(reason=reason, policies=policies):
                decided = rs.environment_verdict(environments, policies)
                self.assertFalse(decided.merge)
                self.assertIn(reason, decided.reason)

    def test_a_missing_environment_is_not_asked_for_its_policies(self):
        calls = []

        def run(args):
            calls.append(list(args))
            return "[]"
        self.assertIn("does not exist", rs.environment(run).reason)
        self.assertEqual(len(calls), 1)

    def test_an_existing_environment_is_judged_by_its_branch_policies(self):
        calls = []

        def run(args):
            calls.append(list(args))
            if args[1].endswith("/deployment-branch-policies"):
                return json.dumps([{"type": "branch", "name": "main"}])
            return json.dumps([MAIN_ONLY])
        self.assertTrue(rs.environment(run).merge)
        self.assertEqual([c[1] for c in calls], [f"repos/{rs.REPOSITORY}/environments",
                                                 f"repos/{rs.REPOSITORY}/environments/roadmap-sync/deployment-branch-policies"])


if __name__ == "__main__":
    unittest.main()
