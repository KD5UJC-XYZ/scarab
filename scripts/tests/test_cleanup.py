# SPDX-License-Identifier: Apache-2.0
import json
import io
import os
import sys
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import cleanup
from cleanup import (IN_MAIN, PULL_REQUEST, UNMERGED, Container, Facts, RunDir, Scope, Worktree, build_output,
                     container_labels, container_verdict, finished_at, holds, run_dir_verdict, worktree_verdict)

TREE = Worktree(path="/r/.claude/worktrees/42-x", head="abc", branch="claude/42-x", locked=False, dirty=False,
                ignored=("target/", "project/project/", "node/target/", ".idea/"), activity=10 * 86400)
IDLE = Facts(used=frozenset(), mounted=(), mount_points=("/", "/proc"), containers=frozenset())
DAY = 86400
NOBODY = Scope(frozenset(), None)


def merged(head, branch):
    return PULL_REQUEST


def verdict(tree, facts=None, state=merged, stale_days=None):
    return worktree_verdict(tree, facts or IDLE, state, stale_days, 30 * DAY)


def with_tree(**changes):
    return Worktree(**{**TREE.__dict__, **changes})


def with_facts(**changes):
    return Facts(**{**IDLE.__dict__, **changes})


class WorktreeTest(unittest.TestCase):
    def test_a_clean_unused_worktree_whose_pull_request_was_merged_is_removed(self):
        self.assertEqual(verdict(TREE), (True, "its head was merged into main or dev by a pull request"))

    def test_a_head_merely_in_main_needs_a_stale_sweep(self):
        in_main = lambda head, branch: IN_MAIN
        self.assertEqual(verdict(TREE, state=in_main), (False, "head is in main or dev without a merged pull request; "
                                                              "not removed without --stale-days"))
        self.assertEqual(verdict(TREE, state=in_main, stale_days=14),
                         (True, "head is in main or dev, no git activity for 20 days"))
        self.assertFalse(verdict(TREE, state=in_main, stale_days=21)[0])

    def test_each_doubt_keeps_it_and_says_why(self):
        cases = [
            (with_tree(locked=True), IDLE, merged, "locked"),
            (with_tree(dirty=True), IDLE, merged, "uncommitted or untracked files"),
            (TREE, with_facts(used=frozenset({TREE.path + "/node"})), merged, "a process works or holds a file in it"),
            (TREE, with_facts(mounted=(TREE.path,)), merged, "mounted by a container"),
            (TREE, with_facts(mount_points=("/", TREE.path + "/data")), merged, "something is mounted inside it"),
            (with_tree(ignored=("target/", ".workspace/")), IDLE, merged,
             "ignored files that are not build output: .workspace/"),
            (TREE, IDLE, lambda head, branch: None, "merge state unknown"),
            (TREE, IDLE, lambda head, branch: UNMERGED, "head is neither in main or dev nor the head of a pull request merged into them"),
        ]
        for tree, facts, state, reason in cases:
            with self.subTest(reason=reason):
                self.assertEqual(verdict(tree, facts, state, stale_days=0), (False, reason))

    def test_a_sibling_with_a_longer_name_is_not_inside(self):
        self.assertFalse(holds("/r/wt/42-x", ["/r/wt/42-xy/file"]))
        self.assertTrue(holds("/r/wt/42-x", ["/r/wt/42-x", "/elsewhere"]))

    def test_the_merge_state_is_asked_only_when_everything_else_allows_removal(self):
        asked = []
        verdict(with_tree(dirty=True), state=lambda head, branch: asked.append(head))
        self.assertEqual(asked, [])

    def test_build_output_is_recognised_by_any_path_part(self):
        self.assertTrue(build_output("ledger/target/"))
        self.assertTrue(build_output("project/project/"))
        self.assertTrue(build_output(".vscode/"))
        self.assertFalse(build_output(".cache/"))


class MergedPullRequestTest(unittest.TestCase):
    def answer(self, pulls, status="ahead"):
        def run(args, **_):
            compares = "/compare/" in args[2]
            self.assertTrue(not compares or args[2] == "repos/Org/repo/compare/def...main?per_page=1")
            return mock.Mock(returncode=0 if status else 1, stdout=status or "", stderr="") if compares else mock.Mock(
                returncode=0, stdout=json.dumps(pulls), stderr="")
        with mock.patch.object(cleanup.subprocess, "run", side_effect=run):
            return cleanup.merged_pull_request("Org/repo", "abc", "claude/42-x")

    def pull(self, **changes):
        base = {"merged_at": "2026-11-01T00:00:00Z", "merge_commit_sha": "def", "head": {"sha": "abc", "ref": "claude/42-x"},
                "base": {"ref": "main", "repo": {"full_name": "org/repo"}}}
        return {**base, **changes}

    def test_only_an_exact_head_merged_into_main_of_this_repository_counts(self):
        self.assertTrue(self.answer([self.pull()]))
        self.assertFalse(self.answer([self.pull(merged_at=None)]))
        self.assertFalse(self.answer([self.pull(head={"sha": "abd", "ref": "claude/42-x"})]))
        # A follow-up worktree made from the merged head, on a branch of its own, is not that pull request's.
        self.assertFalse(self.answer([self.pull(head={"sha": "abc", "ref": "claude/43-follow-up"})]))
        self.assertFalse(self.answer([self.pull(base={"ref": "integration", "repo": {"full_name": "org/repo"}})]))
        self.assertFalse(self.answer([self.pull(base={"ref": "main", "repo": {"full_name": "fork/repo"}})]))

    def test_a_merge_its_branch_no_longer_holds_does_not_count(self):
        self.assertTrue(self.answer([self.pull()], "identical"))
        for status in ("diverged", "behind"):
            self.assertIs(self.answer([self.pull()], status), False)
        self.assertIsNone(self.answer([self.pull()], None), "GitHub did not say")
        self.assertIsNone(self.answer([self.pull(merge_commit_sha=None)]))

    def test_an_unpushed_commit_is_unmerged_and_any_other_failure_is_unknown(self):
        missing = mock.Mock(returncode=1, stdout='{"message":"No commit found for SHA: abc"}', stderr="")
        broken = mock.Mock(returncode=1, stdout="", stderr="connection refused")
        with mock.patch.object(cleanup.subprocess, "run", return_value=missing):
            self.assertFalse(cleanup.merged_pull_request("org/repo", "abc", "b"))
        with mock.patch.object(cleanup.subprocess, "run", return_value=broken):
            self.assertIsNone(cleanup.merged_pull_request("org/repo", "abc", "b"))


class MergeStateTest(unittest.TestCase):
    """A head that this checkout's copy of a branch holds."""

    def state(self, held, by_request=False, offline=False, ancestor=("origin/main", "origin/dev")):
        asked = []

        def still_holds(repo, target, head):
            asked.append(target)
            return held.get(target)
        with (mock.patch.object(cleanup, "github_repo", return_value="org/repo"),
              mock.patch.object(cleanup, "merged_pull_request", return_value=by_request),
              mock.patch.object(cleanup.change_base, "present", return_value=["origin/main", "origin/dev"]),
              mock.patch.object(cleanup, "quiet_git", side_effect=lambda *args, **_: mock.Mock(returncode=0 if args[3] in ancestor else 1)),
              mock.patch.object(cleanup, "still_holds", side_effect=still_holds)):
            return cleanup.merge_state(offline)("abc", "b"), asked

    def test_github_s_branch_counts_not_this_checkout_s_copy(self):
        self.assertEqual(self.state({"main": False, "dev": True}), (cleanup.IN_MAIN, ["main", "dev"]))
        self.assertEqual(self.state({"main": False, "dev": False})[0], cleanup.UNMERGED, "dev was aligned anew")
        self.assertIsNone(self.state({"main": False, "dev": None})[0], "GitHub did not say")
        self.assertIsNone(self.state({"main": False, "dev": False}, by_request=None)[0])

    def test_a_head_that_only_github_s_branch_holds_is_in_it(self):
        self.assertEqual(self.state({"main": False, "dev": True}, ancestor=())[0], cleanup.IN_MAIN)
        self.assertEqual(self.state({}, ancestor=())[0], cleanup.UNMERGED, "GitHub does not know a commit never pushed")

    def test_offline_and_a_merged_pull_request_ask_nothing_more(self):
        self.assertEqual(self.state({}, offline=True), (cleanup.IN_MAIN, []))
        self.assertEqual(self.state({}, offline=True, ancestor=()), (cleanup.UNMERGED, []))
        self.assertEqual(self.state({}, offline=True, ancestor=["origin/dev"]), (cleanup.UNMERGED, []), "dev may be old")
        self.assertEqual(self.state({}, by_request=True), (cleanup.PULL_REQUEST, []))


class ContainerTest(unittest.TestCase):
    LABELS = dict(pair.split("=", 1) for pair in container_labels("devnet", "soak-1")[1::2])
    STOPPED = Container(id="1", name="soak-1-ref", running=False, labels=LABELS, mounts=(), finished=10 * DAY)

    def test_a_stopped_container_is_removed_only_for_its_owner_or_a_stale_sweep(self):
        now = 30 * DAY
        self.assertEqual(container_verdict(self.STOPPED, Scope(frozenset({"soak-1"}), None), now),
                         (True, "stopped, owner soak-1"))
        self.assertEqual(container_verdict(self.STOPPED, Scope(frozenset(), 14), now),
                         (True, "stopped 20 days ago (devnet, soak-1)"))
        self.assertFalse(container_verdict(self.STOPPED, Scope(frozenset(), 21), now)[0])
        self.assertFalse(container_verdict(self.STOPPED, Scope(frozenset({"other"}), None), now)[0])

    def test_running_and_unlabelled_containers_are_never_removed(self):
        everyone = Scope(frozenset({"soak-1"}), 0)
        self.assertEqual(container_verdict(Container(**{**self.STOPPED.__dict__, "running": True}), everyone, 0),
                         (False, "running (devnet, soak-1)"))
        self.assertEqual(container_verdict(Container(**{**self.STOPPED.__dict__, "labels": {}}), everyone, 0),
                         (False, "not labelled as ours"))

    def test_docker_finish_times_parse_and_the_zero_time_is_unknown(self):
        self.assertEqual(finished_at("1970-01-02T00:00:00.123456789Z"), DAY)
        self.assertEqual(finished_at("0001-01-01T00:00:00Z"), 0.0)
        self.assertEqual(finished_at(""), 0.0)


class RunDirTest(unittest.TestCase):
    OLD = RunDir("/tmp/scarab/old", False, 10 * DAY, False)

    def verdict(self, entry, facts=IDLE, cited=None, scope=NOBODY):
        return run_dir_verdict(entry, facts, cited or {}, scope, 30 * DAY)

    def test_age_alone_never_removes_a_directory(self):
        self.assertEqual(self.verdict(self.OLD),
                         (False, "written 20.0 days ago; not removed without --owner old or --stale-days"))

    def test_an_owner_or_a_stale_sweep_removes_it(self):
        self.assertEqual(self.verdict(self.OLD, scope=Scope(frozenset({"old"}), None)), (True, "owner old"))
        self.assertEqual(self.verdict(self.OLD, scope=Scope(frozenset(), 14)), (True, "untouched for 20 days"))
        self.assertFalse(self.verdict(self.OLD, scope=Scope(frozenset(), 21))[0])

    def test_citation_devnet_use_mounts_and_foreign_files_keep_it_even_for_its_owner(self):
        owner = Scope(frozenset({"old"}), 0)
        cases = [
            (self.OLD, IDLE, {"old": "docs/x.md"}, "cited by docs/x.md"),
            (self.OLD, with_facts(containers=frozenset({"old-ref"})), {}, "devnet container old-ref exists"),
            (self.OLD, with_facts(used=frozenset({"/tmp/scarab/old/node.log"})), {}, "a process works or holds a file in it"),
            (self.OLD, with_facts(mounted=("/tmp/scarab/old/db",)), {}, "mounted by a container"),
            (self.OLD, with_facts(mount_points=("/", "/tmp/scarab/old/original")), {}, "something is mounted inside it"),
            (RunDir("/tmp/scarab/old", False, 10 * DAY, True), IDLE, {}, "holds another user's files"),
            (RunDir("/tmp/scarab/old", False, 10 * DAY, False, True), IDLE, {}, "is or holds a git checkout"),
            (RunDir("/tmp/scarab/old", False, 10 * DAY, False, False, True), IDLE, {}, "could not read all of it"),
        ]
        for entry, facts, cited, reason in cases:
            with self.subTest(reason=reason):
                self.assertEqual(self.verdict(entry, facts, cited, owner), (False, reason))

    def test_a_symlink_is_removed_as_a_link(self):
        link = RunDir("/tmp/scarab/moved", True, 10 * DAY, False)
        self.assertEqual(self.verdict(link, scope=Scope(frozenset(), 7)),
                         (True, "untouched for 20 days (a symlink; its target is kept)"))


class StatusConfigurationTest(unittest.TestCase):
    def test_ignored_files_are_listed_even_when_git_is_configured_to_hide_untracked_files(self):
        import subprocess
        import tempfile
        with tempfile.TemporaryDirectory() as scratch:
            repo, tree = Path(scratch) / "repo", Path(scratch) / "tree"
            run = lambda *args, cwd=repo: subprocess.run(["git", "-C", str(cwd), *args], check=True,
                                                         capture_output=True, text=True)
            repo.mkdir()
            run("init", "-q", "-b", "main")
            run("config", "user.email", "t@example.org")
            run("config", "user.name", "t")
            (repo / ".gitignore").write_text(".workspace/\n")
            run("add", ".gitignore")
            run("commit", "-q", "-m", "init")
            run("worktree", "add", "-q", str(tree))
            run("config", "status.showUntrackedFiles", "no")
            (tree / ".workspace").mkdir()
            (tree / ".workspace" / "evidence").write_text("kept")
            with mock.patch.object(cleanup, "ROOT", repo):
                trees = cleanup.worktrees()
        self.assertEqual([entry.ignored for entry in trees], [(".workspace/",)])


class WorktreeFixture(unittest.TestCase):
    def setUp(self):
        import subprocess
        import tempfile
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.repo, self.tree = Path(scratch.name) / "repo", Path(scratch.name) / "tree"
        self.run_git = lambda *args, cwd=self.repo: subprocess.run(["git", "-C", str(cwd), *args], check=True,
                                                                  capture_output=True, text=True)
        self.repo.mkdir()
        self.run_git("init", "-q", "-b", "main")
        self.run_git("config", "user.email", "t@example.org")
        self.run_git("config", "user.name", "t")
        (self.repo / "file").write_text("one")
        self.run_git("add", "file")
        self.run_git("commit", "-q", "-m", "init")
        self.run_git("worktree", "add", "-q", str(self.tree))
        self.admin = Path(self.run_git("rev-parse", "--absolute-git-dir", cwd=self.tree).stdout.strip())


class OwnerCleanupTest(WorktreeFixture):
    def test_owner_teardown_preserves_all_checkouts_and_branches(self):
        from contextlib import redirect_stdout
        from io import StringIO
        other = self.repo.parent / "other"
        self.run_git("worktree", "add", "-q", str(other))
        checkouts = self.run_git("worktree", "list", "--porcelain").stdout
        refs = self.run_git("show-ref", "--heads").stdout
        data = self.repo.parent / "runs"
        owners = ["tree", "second"]
        for owner in owners + ["other"]:
            (data / owner).mkdir(parents=True)
        boxes = [Container(owner, owner, False, dict(pair.split("=", 1) for pair in
                           container_labels("devnet", owner)[1::2]), (), 1) for owner in owners + ["other"]]
        args = ["--data-dir", str(data), "--owner", "tree", "--owner", "second"]
        with mock.patch.object(cleanup, "ROOT", self.repo), \
             mock.patch.object(cleanup, "facts", return_value=(IDLE, boxes)), \
             mock.patch.object(cleanup, "worktrees", side_effect=AssertionError("owner mode lists no worktree")), \
             mock.patch.object(cleanup, "merge_state", side_effect=AssertionError("owner mode asks no merge state")), \
             mock.patch.object(cleanup, "remove_container") as remove:
            out = StringIO()
            with redirect_stdout(out):
                self.assertEqual(cleanup.main(args), 0)
            remove.assert_not_called()
            self.assertEqual(set(p.name for p in data.iterdir()), {"tree", "second", "other"})
            self.assertNotIn("remove  worktree", out.getvalue())
            with redirect_stdout(StringIO()):
                self.assertEqual(cleanup.main([*args, "--apply"]), 0)
            self.assertEqual([call.args[0].id for call in remove.call_args_list], owners)
        self.assertEqual([p.name for p in data.iterdir()], ["other"])
        self.assertEqual(self.run_git("worktree", "list", "--porcelain").stdout, checkouts)
        self.assertEqual(self.run_git("show-ref", "--heads").stdout, refs)
        for tree in (self.tree, other):
            self.assertEqual((tree / "file").read_text(), "one")

    def test_owner_keeps_a_run_directory_that_is_or_holds_a_checkout_and_lists_no_file(self):
        import os
        from contextlib import redirect_stdout
        from io import StringIO
        data = self.repo.parent / "runs"
        data.mkdir()
        self.run_git("worktree", "add", "-q", str(data / "direct"))
        (data / "nested" / "sources").mkdir(parents=True)
        self.run_git("init", "-q", str(data / "nested" / "sources"))
        (data / "plain").write_text("not a run directory")
        (data / "done").mkdir()
        checkouts = self.run_git("worktree", "list", "--porcelain").stdout
        args = ["--data-dir", str(data)]
        for owner in ("direct", "nested", "plain", "done"):
            args += ["--owner", owner]
        with mock.patch.object(cleanup, "ROOT", self.repo), \
             mock.patch.object(cleanup, "facts", return_value=(IDLE, [])), \
             mock.patch.object(cleanup, "worktrees", side_effect=AssertionError("owner mode lists no worktree")), \
             mock.patch.object(cleanup, "merge_state", side_effect=AssertionError("owner mode asks no merge state")):
            out = StringIO()
            with redirect_stdout(out):
                self.assertEqual(cleanup.main(args), 0)
            lines = out.getvalue().splitlines()
            for name in ("direct", "nested"):
                with self.subTest(kept=name):
                    path = os.path.realpath(data / name)
                    listed = [line for line in lines if f" {path} " in f"{line} "]
                    self.assertEqual(len(listed), 1, f"one line for {name}: {lines}")
                    self.assertTrue(listed[0].startswith("keep"), listed[0])
                    self.assertIn("is or holds a git checkout", listed[0])
            self.assertFalse([line for line in lines if "plain" in line], f"a file is not a run directory: {lines}")
            with redirect_stdout(StringIO()):
                self.assertEqual(cleanup.main([*args, "--apply"]), 0)
        self.assertEqual(sorted(p.name for p in data.iterdir()), ["direct", "nested", "plain"])
        self.assertEqual((data / "plain").read_text(), "not a run directory")
        self.assertTrue((data / "nested" / "sources" / ".git").is_dir(), "the nested checkout survives")
        self.assertEqual((data / "direct" / "file").read_text(), "one")
        self.assertEqual(self.run_git("worktree", "list", "--porcelain").stdout, checkouts)

    def test_a_data_directory_inside_a_checkout_is_refused(self):
        from contextlib import redirect_stderr
        from io import StringIO
        (self.tree / "runs").mkdir()
        for data, owner in ((self.tree / "runs", "x"), (self.repo, ".git"), (self.repo / ".git", "refs")):
            with self.subTest(data=data.name, owner=owner), \
                 mock.patch.object(cleanup, "assess") as assess, redirect_stderr(StringIO()) as err:
                with self.assertRaises(SystemExit) as refused:
                    cleanup.main(["--data-dir", str(data), "--owner", owner, "--apply"])
                self.assertEqual(refused.exception.code, 2)
                self.assertIn("inside a git checkout", err.getvalue())
                assess.assert_not_called()
        self.assertTrue((self.repo / ".git" / "refs").is_dir())

    def test_a_data_directory_that_resolves_into_a_checkout_is_refused(self):
        from contextlib import redirect_stderr
        from io import StringIO
        (self.tree / "runs").mkdir()
        link = self.repo.parent / "linked-runs"
        link.symlink_to(self.tree / "runs")
        self.assertFalse(any((part / ".git").exists() for part in (link, *link.parents)), "only the target is inside")
        with mock.patch.object(cleanup, "assess") as assess, redirect_stderr(StringIO()) as err:
            with self.assertRaises(SystemExit) as refused:
                cleanup.main(["--data-dir", str(link), "--owner", "x", "--apply"])
        self.assertEqual(refused.exception.code, 2)
        self.assertIn("inside a git checkout", err.getvalue())
        assess.assert_not_called()

    def test_a_directory_on_another_device_makes_the_scan_incomplete(self):
        import os
        run = self.repo.parent / "mounted"
        (run / "volume" / "inner").mkdir(parents=True)
        (run / "plain").mkdir()
        real = os.lstat

        def other_device(path, *args, **kwargs):
            info = real(path, *args, **kwargs)
            if os.path.basename(path) != "volume":
                return info
            fields = list(info[:10])
            fields[2] = info.st_dev + 1
            return os.stat_result(fields)

        self.assertFalse(cleanup.scan(run)[3], "one device: the scan is complete")
        with mock.patch.object(cleanup.os, "lstat", side_effect=other_device):
            self.assertTrue(cleanup.scan(run)[3], "a directory on another device makes the scan incomplete")

    @unittest.skipIf(__import__("os").geteuid() == 0, "root reads a directory whatever its mode")
    def test_a_directory_whose_walk_cannot_read_a_part_is_incomplete(self):
        import os
        run = self.repo.parent / "unreadable"
        (run / "closed" / "inner").mkdir(parents=True)
        (run / "open").mkdir()
        os.chmod(run / "closed", 0)
        try:
            self.assertTrue(cleanup.scan(run)[3], "a directory that cannot be listed makes the scan incomplete")
        finally:
            os.chmod(run / "closed", 0o700)
        self.assertFalse(cleanup.scan(run)[3], "once readable, the scan is complete")

    @unittest.skipIf(__import__("os").geteuid() == 0, "root reads a directory whatever its mode")
    def test_owner_keeps_a_run_directory_whose_files_cannot_be_examined(self):
        import os
        from contextlib import redirect_stdout
        from io import StringIO
        data = self.repo.parent / "runs"
        (data / "half").mkdir(parents=True)
        (data / "half" / "file").write_text("x")
        os.chmod(data / "half", 0o444)
        try:
            self.assertTrue(cleanup.scan(data / "half")[3], "a listed file that cannot be examined is unread")
            with mock.patch.object(cleanup, "facts", return_value=(IDLE, [])), redirect_stdout(StringIO()) as out:
                self.assertEqual(cleanup.main(["--data-dir", str(data), "--owner", "half", "--apply"]), 0)
            self.assertIn("could not read all of it", out.getvalue())
        finally:
            os.chmod(data / "half", 0o700)
        self.assertEqual((data / "half" / "file").read_text(), "x")

    def test_owner_cannot_be_combined_with_a_machine_wide_sweep(self):
        from contextlib import redirect_stderr
        from io import StringIO
        with mock.patch.object(cleanup, "assess") as assess, redirect_stderr(StringIO()):
            with self.assertRaises(SystemExit) as refused:
                cleanup.main(["--owner", "tree", "--stale-days", "0", "--apply"])
        self.assertEqual(refused.exception.code, 2)
        assess.assert_not_called()


class ActivityTest(WorktreeFixture):
    """Each case takes the activity before one operation and shows that operation alone moves it: a file's change time
    cannot be set back, so no worktree here can be made to look a month old."""

    def listed(self):
        with mock.patch.object(cleanup, "ROOT", self.repo):
            trees = cleanup.worktrees()
        self.assertEqual([entry.dirty for entry in trees], [False])
        return trees[0]

    def times(self, *names):
        import os
        return [os.lstat(self.admin / name if name != "file" else self.tree / name).st_ctime_ns for name in names]

    def before(self):
        import time
        activity = self.listed().activity
        time.sleep(0.05)
        return activity

    def test_listing_does_not_refresh_the_index(self):
        import os
        # A file whose time no longer matches the index's record, though its content does, is what makes a plain
        # `git status` rewrite the index.
        os.utime(self.tree / "file", (1_000_000_000, 1_000_000_000))
        index = self.times("index")
        activity = self.before()
        self.assertEqual(self.listed().activity, activity)
        self.assertEqual(self.times("index"), index)

    def test_a_change_to_the_index_alone_counts(self):
        activity, untouched = self.before(), self.times("HEAD", "logs/HEAD", "file")
        self.run_git("update-index", "--chmod=+x", "file", cwd=self.tree)
        self.run_git("update-index", "--chmod=-x", "file", cwd=self.tree)
        self.assertGreater(self.listed().activity, activity)
        self.assertEqual(self.times("HEAD", "logs/HEAD", "file"), untouched)

    def test_an_edit_undone_in_the_working_tree_alone_counts(self):
        activity, untouched = self.before(), self.times("HEAD", "logs/HEAD", "index")
        (self.tree / "file").write_text("two")
        self.run_git("restore", "--source=HEAD", "--worktree", "file", cwd=self.tree)
        self.assertGreater(self.listed().activity, activity)
        self.assertEqual(self.times("HEAD", "logs/HEAD", "index"), untouched)

    def test_a_restore_that_keeps_the_old_modification_time_counts(self):
        import os
        import shutil
        backup = self.tree.parent / "backup"
        shutil.copy2(self.tree / "file", backup)
        modified = os.lstat(self.tree / "file").st_mtime_ns
        activity, untouched = self.before(), self.times("HEAD", "logs/HEAD", "index")
        (self.tree / "file").write_text("two")
        shutil.copy2(backup, self.tree / "file")
        self.assertEqual(os.lstat(self.tree / "file").st_mtime_ns, modified)
        self.assertGreater(self.listed().activity, activity)
        self.assertEqual(self.times("HEAD", "logs/HEAD", "index"), untouched)

    def test_moving_the_worktree_counts(self):
        activity, untouched = self.before(), self.times("HEAD", "logs/HEAD", "index")
        moved = self.tree.parent / "moved"
        self.run_git("worktree", "move", str(self.tree), str(moved))
        self.tree = moved
        self.assertGreater(self.listed().activity, activity)
        self.assertEqual(self.times("HEAD", "logs/HEAD", "index"), untouched)

    def test_a_file_that_vanishes_during_the_scan_is_skipped_and_one_that_cannot_be_read_makes_it_unknown(self):
        import os
        lstat = os.lstat
        def failing(error):
            def fake(path, *args, **kwargs):
                if Path(path).name == "file":
                    raise error
                return lstat(path, *args, **kwargs)
            return fake
        with mock.patch.object(cleanup.os, "lstat", failing(FileNotFoundError("file"))):
            self.assertIsNotNone(self.listed().activity)
        with mock.patch.object(cleanup.os, "lstat", failing(PermissionError("file"))):
            self.assertIsNone(self.listed().activity)

    def test_without_a_head_reflog_the_activity_is_unknown_and_a_stale_sweep_keeps_it(self):
        import time
        self.run_git("config", "core.logAllRefUpdates", "false")
        (self.admin / "logs" / "HEAD").unlink()
        # A reset on the attached branch moves the branch, not HEAD, and leaves no reflog to show it.
        self.run_git("reset", "-q", "--hard", "HEAD", cwd=self.tree)
        tree = self.listed()
        self.assertIsNone(tree.activity)
        verdict = worktree_verdict(tree, IDLE, lambda head, branch: IN_MAIN, 14, time.time())
        self.assertEqual(verdict, (False, "head is in main or dev and it has no HEAD reflog, so its last activity is "
                                          "unknown"))


PIN = "0123456789abcdef0123456789abcdef01234567"
REF = cleanup.ReferenceTree(path="/w/.workspace/reference/IntersectMBO-cardano-ledger-fedcba98",
                            repository="IntersectMBO/cardano-ledger", revision="fedcba98",
                            clone="/w/.workspace/reference/git-cardano-ledger", worktree=False, foreign=False,
                            incomplete=False)
PINS = cleanup.Pins({"IntersectMBO/cardano-ledger": frozenset({PIN})}, {})


def reference(tree=REF, facts=IDLE, root=None, named=None, pins=PINS, evidence=lambda: None):
    return cleanup.reference_verdict(tree, facts, root, named or {}, pins, evidence)


def with_ref(**changes):
    return cleanup.ReferenceTree(**{**REF.__dict__, **changes})


def unasked():
    raise AssertionError("the tree's evidence is read only when nothing else keeps it")


class ReferenceTreeTest(unittest.TestCase):
    def test_a_tree_no_longer_needed_is_removed(self):
        self.assertEqual(reference(), (True, "not a pin, named by no tracked file, and its clone "
                                             "holds all of it"))

    def test_each_need_or_doubt_keeps_it_and_says_why(self):
        name = Path(REF.path).name
        cases = [
            (dict(root="the reference directory is or lies under a symbolic link"),
             "the reference directory is or lies under a symbolic link"),
            (dict(named={name: "named by scripts/tests/test_reference_inventory.py"}),
             "named by scripts/tests/test_reference_inventory.py"),
            (dict(named={name: "the tracked files could not be searched: x"}),
             "the tracked files could not be searched: x"),
            (dict(pins="scope.json: missing"), "the pins could not be read: scope.json: missing"),
            (dict(pins=cleanup.Pins({}, {"IntersectMBO/cardano-ledger": "the pin of X's ledger is not known here"})),
             "the pin of X's ledger is not known here"),
            (dict(tree=with_ref(revision=PIN[:8])), "a pin of a reference build, in force or pending"),
            (dict(tree=with_ref(revision=PIN[:7])), "a pin of a reference build, in force or pending"),
            (dict(pins=cleanup.Pins({}, {}, {"IntersectMBO/cardano-ledger": frozenset({REF.revision + "0" * 32})})),
             "a revision the pin registry records"),
            (dict(facts=with_facts(used=frozenset({REF.path + "/x.hs"}))), "a process works or holds a file in it"),
            (dict(facts=with_facts(mounted=(REF.path,))), "mounted by a container"),
            (dict(tree=with_ref(foreign=True)), "holds another user's files"),
            (dict(tree=with_ref(incomplete=True)), "could not read all of it"),
        ]
        for change, reason in cases:
            with self.subTest(reason=reason):
                self.assertEqual(reference(**change, evidence=unasked), (False, reason))
        self.assertEqual(reference(evidence=lambda: "its clone lacks 3 of its files"),
                         (False, "its clone lacks 3 of its files"))

    def test_the_pins_cover_every_slot_of_every_build_of_this_checkout_and_main(self):
        import reference_inventory as ri
        # This checkout stands in for `origin/main`, which a CI checkout of the pull request's merge lacks.
        with mock.patch.object(cleanup, "landed", lambda: ["HEAD"]):
            pins = cleanup.reference_pins()
        self.assertIsInstance(pins, cleanup.Pins)
        scope = ri.load_scope(cleanup.ROOT)
        for build in ri.reference_builds(cleanup.ROOT):
            for slot, spec in scope["builds"][build]["slots"].items():
                with self.subTest(build=build, slot=slot):
                    self.assertTrue(spec["repository"] in pins.unknown or pins.revisions.get(spec["repository"]))
        for revisions in pins.revisions.values():
            self.assertTrue(all(cleanup.REVISION.fullmatch(revision) for revision in revisions), revisions)
        # The network reference of the 11.1 build fills no inventory slot; the pin registry records it.
        self.assertIn("c45735a56c567fa977969173d18943bac6bb3821", pins.registered["IntersectMBO/ouroboros-network"])


class PinsTest(unittest.TestCase):
    """`pins_at` over stated pins and inventories."""

    OLD, NEW, NODE, LATER = "a" * 40, "b" * 40, "c" * 40, "d" * 40
    SCOPE = {"builds": {"B": {"slots": {"node": {"repository": "IntersectMBO/cardano-node"},
                                        "network": {"repository": "IntersectMBO/ouroboros-network"}}}}}

    def pins(self, scope=SCOPE, node=NODE, binding=(), pending=()):
        import types
        import reference_inventory as ri
        chain = types.SimpleNamespace(binding=binding, pending=pending)
        with mock.patch.object(ri, "load_scope", lambda root: scope), \
             mock.patch.object(ri, "reference_builds", lambda root: {"B": {}}), \
             mock.patch.object(ri, "load_registry", lambda root: []), \
             mock.patch.object(ri, "load_inventories", lambda root: []), \
             mock.patch.object(ri, "chains", lambda *a: {"B": chain}), \
             mock.patch.object(ri, "build_pins", lambda *a: {"node": node}):
            return cleanup.pins_at(Path("/r"))

    @staticmethod
    def inventory(old, new):
        import types
        # As a real inventory's header, every slot on both sides.
        header = {side: {"network": {"revision": network}, "node": {"revision": PinsTest.NODE}}
                  for side, network in (("from", old), ("to", new))}
        return types.SimpleNamespace(units=types.SimpleNamespace(header=header))

    def test_a_pending_re_pin_keeps_both_its_sides_while_no_inventory_binds(self):
        pins = self.pins(pending=(self.inventory(self.OLD, self.NEW),))
        self.assertEqual(pins.revisions["IntersectMBO/ouroboros-network"], {self.OLD, self.NEW})
        self.assertEqual(pins.revisions["IntersectMBO/cardano-node"], {self.NODE})
        self.assertEqual(pins.unknown, {})

    def test_the_newest_binding_inventory_gives_the_slots_in_force(self):
        pins = self.pins(binding=(self.inventory(self.OLD, self.NEW), self.inventory(self.NEW, self.LATER)))
        self.assertEqual(pins.revisions["IntersectMBO/ouroboros-network"], {self.LATER})

    def test_a_slot_without_a_pin_or_with_a_release_name_is_unknown_and_a_build_without_scope_fails(self):
        self.assertEqual(self.pins().unknown,
                         {"IntersectMBO/ouroboros-network": "the pin of B's network in force is not known here"})
        self.assertEqual(self.pins(node="11.2.1", pending=(self.inventory(self.OLD, self.NEW),)).unknown,
                         {"IntersectMBO/cardano-node": "a pin of B's node is not a commit: 11.2.1"})
        self.assertEqual(self.pins(scope={"builds": {}}), "no inventory scope for B")

    def test_a_slot_missing_from_one_side_of_a_pending_re_pin_is_unknown(self):
        import types
        node = {"node": {"revision": self.NODE}}
        header = {"from": {**node}, "to": {**node, "network": {"revision": self.NEW}}}
        inventory = types.SimpleNamespace(units=types.SimpleNamespace(header=header))
        self.assertEqual(self.pins(pending=(inventory,)).unknown,
                         {"IntersectMBO/ouroboros-network": "the pin of B's network in force is not known here"})
        header.update({"from": {**node, "network": {"revision": self.OLD}}, "to": {**node}})
        self.assertEqual(self.pins(pending=(inventory,)).unknown,
                         {"IntersectMBO/ouroboros-network": "the pin of B's network pending is not known here"})


class TreeNamesTest(unittest.TestCase):
    def test_a_tree_named_in_this_checkout_or_main_is_found_whatever_the_grep_settings(self):
        import subprocess
        import tempfile
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        repo = Path(scratch.name)
        run = lambda *args: subprocess.run(["git", "-C", str(repo), *args], check=True, capture_output=True)
        run("init", "-q", "-b", "main")
        for setting in ("grep.lineNumber", "grep.column", "color.grep"):
            run("config", setting, "true" if setting != "color.grep" else "always")
        (repo / "reads.py").write_text("tree = 'IntersectMBO-demo-aaaaaaaa'\n")
        (repo / "fixture.bin").write_bytes(b"\0\1IntersectMBO-demo-eeeeeeee\0")
        run("add", "reads.py", "fixture.bin")
        run("-c", "user.name=t", "-c", "user.email=t@example.org", "commit", "-qm", "main")
        run("update-ref", "refs/remotes/origin/main", "HEAD")
        (repo / "reads.py").write_text("tree = 'IntersectMBO-demo-bbbbbbbb'\n")
        (repo / "fixture").symlink_to("../.workspace/reference/IntersectMBO-demo-dddddddd/Forge.hs")
        run("add", "reads.py", "fixture")
        run("-c", "user.name=t", "-c", "user.email=t@example.org", "commit", "-qm", "branch")
        trees = [with_ref(path=f"/w/IntersectMBO-demo-{x}")
                 for x in ("aaaaaaaa", "bbbbbbbb", "cccccccc", "dddddddd", "eeeeeeee")]
        with mock.patch.object(cleanup, "ROOT", repo):
            named = cleanup.tree_names(trees)
        self.assertEqual(named, {"IntersectMBO-demo-aaaaaaaa": "named by origin/main:reads.py",
                                 "IntersectMBO-demo-bbbbbbbb": "named by reads.py",
                                 "IntersectMBO-demo-dddddddd": "named by fixture",
                                 "IntersectMBO-demo-eeeeeeee": "named by fixture.bin"})
        # A tracked file replaced by a link in the work tree, not staged, is read as the link.
        (repo / "reads.py").unlink()
        (repo / "reads.py").symlink_to("../.workspace/reference/IntersectMBO-demo-cccccccc/Forge.hs")
        with mock.patch.object(cleanup, "ROOT", repo):
            self.assertEqual(cleanup.tree_names(trees[2:3]),
                             {"IntersectMBO-demo-cccccccc": "named by reads.py"})
        run("checkout", "--", "reads.py")
        # A tracked link replaced by a file, not staged, is read as the file (`git grep` skips it by its mode).
        (repo / "fixture").unlink()
        (repo / "fixture").write_text("IntersectMBO-demo-cccccccc\n")
        with mock.patch.object(cleanup, "ROOT", repo):
            self.assertEqual(cleanup.tree_names(trees[2:3]), {"IntersectMBO-demo-cccccccc": "named by fixture"})
        (repo / "fixture").unlink()
        run("checkout", "--", "fixture")
        # A file marked assume-unchanged, which `git grep` reads from the index, is read from the disk.
        run("update-index", "--assume-unchanged", "reads.py")
        (repo / "reads.py").write_text("tree = 'IntersectMBO-demo-cccccccc'\n")
        with mock.patch.object(cleanup, "ROOT", repo):
            self.assertEqual(cleanup.tree_names(trees[2:3]), {"IntersectMBO-demo-cccccccc": "named by reads.py"})
        run("update-index", "--no-assume-unchanged", "reads.py")
        run("checkout", "--", "reads.py")
        # A link only `origin/main` tracks is read from its blob.
        run("update-ref", "refs/remotes/origin/main", "HEAD")
        run("rm", "-q", "fixture")
        run("-c", "user.name=t", "-c", "user.email=t@example.org", "commit", "-qm", "unlinked")
        with mock.patch.object(cleanup, "ROOT", repo):
            self.assertEqual(cleanup.tree_names(trees[3:4]),
                             {"IntersectMBO-demo-dddddddd": "named by fixture"})
        for stderr, shown in (("fatal: short read", "fatal: short read"), ("\n", "")):
            failed = subprocess.CompletedProcess([], 1, "", stderr)
            with mock.patch.object(cleanup, "link_targets", return_value=[]), \
                 mock.patch.object(cleanup.subprocess, "run", return_value=failed):
                self.assertEqual(cleanup.tree_names(trees[:1]),
                                 {"IntersectMBO-demo-aaaaaaaa": f"the tracked files could not be searched: {shown}"})


class ReferenceTreeFixture(unittest.TestCase):
    """A clone `git-demo` of an upstream with two commits; a worktree of it and a plain copy at each commit."""

    def setUp(self):
        import subprocess
        import tempfile
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        root = Path(scratch.name)
        self.run_git = lambda *args, cwd: subprocess.run(["git", "-C", str(cwd), *args], check=True,
                                                          capture_output=True, text=True).stdout
        self.upstream, self.refs = root / "upstream", root / "reference"
        self.upstream.mkdir()
        self.refs.mkdir()
        self.run_git("init", "-q", "-b", "main", cwd=self.upstream)
        for n in (1, 2):
            (self.upstream / "Forge.hs").write_text(f"v{n}\n")
            (self.upstream / f"Era{n}.hs").write_text(f"era {n}\n")
            self.run_git("add", "Forge.hs", f"Era{n}.hs", cwd=self.upstream)
            self.run_git("-c", "user.name=t", "-c", "user.email=t@example.org", "commit", "-qm", f"c{n}",
                         cwd=self.upstream)
        self.first, self.second = self.run_git("rev-list", "main", cwd=self.upstream).split()[::-1]
        for setting in ("uploadpack.allowFilter", "uploadpack.allowAnySHA1InWant"):
            self.run_git("config", setting, "true", cwd=self.upstream)
        self.clone = self.refs / "git-demo"
        self.run_git("clone", "-q", "--no-checkout", str(self.upstream), str(self.clone), cwd=root)
        self.worktree = self.refs / f"IntersectMBO-demo-{self.first[:8]}"
        self.run_git("worktree", "add", "-q", "--detach", str(self.worktree), self.first, cwd=self.clone)
        self.copy = self.refs / f"IntersectMBO-demo-{self.second[:8]}"
        self.copy.mkdir()
        for name in ("Forge.hs", "Era1.hs", "Era2.hs"):
            (self.copy / name).write_text(self.run_git("show", f"{self.second}:{name}", cwd=self.clone))
        (self.refs / "not-a-tree").mkdir()

    def trees(self):
        return {Path(tree.path).name: tree for tree in cleanup.reference_trees(self.refs)}


class ReferenceTreeRemovalTest(ReferenceTreeFixture):
    def test_trees_are_listed_with_their_clone_and_kind_and_hold_nothing_of_their_own(self):
        trees = self.trees()
        self.assertEqual(sorted(trees), sorted([self.worktree.name, self.copy.name]))
        worktree, copy = trees[self.worktree.name], trees[self.copy.name]
        self.assertEqual((worktree.repository, worktree.revision, worktree.worktree, worktree.path),
                         ("IntersectMBO/demo", self.first[:8], True, str(self.worktree)))
        self.assertEqual((copy.worktree, copy.clone), (False, str(self.clone)))
        self.assertIsNone(cleanup.evidence(copy))

    def test_a_copy_lacking_a_file_loses_nothing_but_an_edited_or_extra_file_keeps_it(self):
        copy = self.trees()[self.copy.name]
        (self.copy / "Era1.hs").unlink()
        self.assertIsNone(cleanup.local_content(copy))
        (self.copy / "Forge.hs").write_text("edited\n")
        self.assertEqual(cleanup.local_content(copy), "files that differ from its revision: Forge.hs")
        (self.copy / "Forge.hs").write_bytes(b"v2\r\n")
        self.run_git("config", "core.autocrlf", "input", cwd=self.clone)
        self.assertEqual(cleanup.local_content(copy), "files that differ from its revision: Forge.hs")
        (self.copy / "Forge.hs").write_text("v2\n")
        (self.copy / "empty").mkdir()
        self.assertIsNone(cleanup.local_content(copy))
        (self.copy / "Forge.hs").chmod(0o755)
        self.assertEqual(cleanup.local_content(copy), "files that differ from its revision: Forge.hs")
        (self.copy / "Forge.hs").chmod(0o644)
        (self.copy / "nested").mkdir()
        self.run_git("init", "-q", cwd=self.copy / "nested")
        self.assertEqual(cleanup.local_content(copy), "files of its own: nested/.git")

    def test_paths_are_compared_as_bytes(self):
        (self.upstream / "a\rb").write_text("x\n")
        self.run_git("add", "a\rb", cwd=self.upstream)
        self.run_git("-c", "user.name=t", "-c", "user.email=t@example.org", "commit", "-qm", "c3", cwd=self.upstream)
        self.run_git("fetch", "-q", "origin", cwd=self.clone)
        third = self.run_git("rev-parse", "main", cwd=self.upstream).strip()
        copy = self.refs / f"IntersectMBO-demo-{third[:8]}"
        copy.mkdir()
        (copy / "a\nb").write_text("x\n")
        self.assertEqual(cleanup.local_content(self.trees()[copy.name]), "files of its own: a\nb")
        (copy / "a\nb").rename(copy / "a\rb")
        self.assertIsNone(cleanup.local_content(self.trees()[copy.name]))

    def test_a_revision_with_a_path_that_is_not_utf_8_is_read(self):
        name = os.fsdecode(b"\xff.hs")
        (self.upstream / name).write_text("x\n")
        self.run_git("add", name, cwd=self.upstream)
        self.run_git("-c", "user.name=t", "-c", "user.email=t@example.org", "commit", "-qm", "c3", cwd=self.upstream)
        self.run_git("fetch", "-q", "origin", cwd=self.clone)
        third = self.run_git("rev-parse", "main", cwd=self.upstream).strip()
        copy = self.refs / f"IntersectMBO-demo-{third[:8]}"
        copy.mkdir()
        (copy / name).write_text("x\n")
        self.assertIsNone(cleanup.evidence(self.trees()[copy.name]))

    def test_a_checkout_of_its_own_at_the_revision_keeps_it_for_its_history(self):
        import shutil
        shutil.rmtree(self.copy)
        self.run_git("clone", "-q", str(self.upstream), str(self.copy), cwd=self.refs)
        self.run_git("checkout", "-q", "--detach", self.second, cwd=self.copy)
        copy = self.trees()[self.copy.name]
        self.assertFalse(copy.worktree)
        self.assertEqual(cleanup.local_content(copy), "files of its own: .git")

    def test_files_under_a_submodule_path_keep_it(self):
        self.run_git("update-index", "--add", "--cacheinfo", f"160000,{self.first},vendored", cwd=self.upstream)
        self.run_git("-c", "user.name=t", "-c", "user.email=t@example.org", "commit", "-qm", "c3", cwd=self.upstream)
        self.run_git("fetch", "-q", "origin", cwd=self.clone)
        third = self.run_git("rev-parse", "main", cwd=self.upstream).strip()
        copy = self.refs / f"IntersectMBO-demo-{third[:8]}"
        copy.mkdir()
        (copy / "vendored").mkdir()
        tree = self.trees()[copy.name]
        self.assertIsNone(cleanup.local_content(tree))
        (copy / "vendored" / "Notes.md").write_text("mine\n")
        self.assertEqual(cleanup.local_content(tree), "files of its own: vendored/Notes.md")

    def test_the_comparison_runs_no_hook_and_writes_nothing_in_the_clone(self):
        mark = self.refs.parent / "hooked"
        for hook in ("post-index-change", "post-checkout", "reference-transaction", "fsmonitor-watchman"):
            path = self.clone / ".git" / "hooks" / hook
            path.write_text(f"#!/bin/sh\ntouch {mark}\n")
            path.chmod(0o755)
        self.run_git("config", "core.fsmonitor", str(self.clone / ".git" / "hooks" / "fsmonitor-watchman"),
                     cwd=self.clone)
        def state():
            return {p.relative_to(self.clone).as_posix(): (p.stat().st_mtime_ns, p.read_bytes())
                    for p in self.clone.rglob("*") if p.is_file()}

        before = state()
        self.assertTrue(any(name.endswith("/index") for name in before), "the worktree's index is watched")
        self.assertIsNone(cleanup.evidence(self.trees()[self.copy.name]))
        self.assertTrue(self.trees()[self.worktree.name].worktree)
        self.assertFalse(mark.exists())
        self.assertEqual(state(), before)

    def test_the_evidence_commands_never_fetch(self):
        with mock.patch.object(cleanup.subprocess, "run", return_value=cleanup.subprocess.CompletedProcess([], 0)) as run:
            cleanup.quiet_git("ls-tree", "HEAD", cwd=self.clone)
        self.assertEqual(run.call_args.kwargs["env"]["GIT_NO_LAZY_FETCH"], "1")

    def test_a_worktree_of_its_clone_is_only_reported(self):
        tree = self.trees()[self.worktree.name]
        self.assertTrue(tree.worktree)
        import shlex
        for change, first in ((dict(pins=cleanup.Pins({}, {})), "it keeps Git state of its own"),
                              (dict(named={self.worktree.name: "named by t.py"}), "named by t.py")):
            remove, reason = reference(tree=tree, evidence=unasked, **change)
            self.assertFalse(remove)
            # Whatever keeps it, the command that removes it comes with it, as the shell reads it.
            kept, _, command = reason.partition("; a worktree of its clone, removed by hand: `")
            self.assertEqual(kept, first)
            self.assertEqual(shlex.split(command.removesuffix("`, once it is not needed")),
                             ["git", "-C", str(self.clone), "worktree", "remove", str(self.worktree)])
        with mock.patch.object(cleanup, "facts", lambda: (IDLE, [])):
            self.assertEqual(cleanup.remove_reference(tree),
                             "kept on recheck (it could not be confirmed as a plain copy, as listed)")
        self.assertTrue(self.worktree.exists())
        # Registered without its `.git` file, it is still its clone's.
        (self.worktree / ".git").unlink()
        self.assertTrue(self.trees()[self.worktree.name].worktree)

    def test_a_revision_no_branch_or_tag_of_the_clone_reaches_keeps_the_copy(self):
        loose = self.run_git("-c", "user.name=t", "-c", "user.email=t@example.org", "commit-tree",
                             f"{self.second}^{{tree}}", "-m", "fetched by its name alone", cwd=self.clone).strip()
        self.assertEqual(cleanup.clone_gap(with_ref(clone=str(self.clone), revision=loose[:8])),
                         f"no branch or tag of its clone reaches {loose[:8]}")
        # A stash, or any ref but a branch or a tag, is dropped at will.
        self.run_git("update-ref", "refs/stash", loose, cwd=self.clone)
        self.assertEqual(cleanup.clone_gap(with_ref(clone=str(self.clone), revision=loose[:8])),
                         f"no branch or tag of its clone reaches {loose[:8]}")
        self.assertIsNone(cleanup.clone_gap(with_ref(clone=str(self.clone), revision=self.first[:8])))

    def test_no_inherited_repository_variable_redirects_a_check(self):
        loose = self.run_git("-c", "user.name=t", "-c", "user.email=t@example.org", "commit-tree",
                             f"{self.second}^{{tree}}", "-m", "only here", cwd=self.upstream).strip()
        self.run_git("update-ref", "refs/heads/only-here", loose, cwd=self.upstream)
        tree = with_ref(clone=str(self.clone), revision=loose[:8])
        self.assertEqual(cleanup.clone_gap(tree), f"its clone lacks the commit {loose[:8]}")
        elsewhere = {"GIT_DIR": str(self.upstream / ".git"),
                     "GIT_OBJECT_DIRECTORY": str(self.upstream / ".git" / "objects")}
        with mock.patch.dict(cleanup.os.environ, elsewhere):
            self.assertEqual(cleanup.clone_gap(tree), f"its clone lacks the commit {loose[:8]}")

    def test_a_clone_that_borrows_its_objects_keeps_the_copy(self):
        borrower = self.refs / "git-borrow"
        self.run_git("clone", "-q", "--shared", "--no-checkout", str(self.upstream), str(borrower), cwd=self.refs)
        self.assertEqual(cleanup.clone_gap(with_ref(clone=str(borrower), revision=self.second[:8])),
                         "its clone borrows objects from another repository, which may prune them")
        self.assertIsNone(cleanup.clone_gap(with_ref(clone=str(self.clone), revision=self.second[:8])))

    def test_a_partial_clone_lacking_files_or_the_commit_keeps_the_tree(self):
        import shutil
        shutil.rmtree(self.clone)
        self.run_git("clone", "-q", "--filter=blob:none", "--no-checkout", self.upstream.as_uri(), str(self.clone),
                     cwd=self.refs)
        copy = self.trees()[self.copy.name]
        self.assertEqual(cleanup.clone_gap(copy), "its clone lacks 3 of its files")
        self.assertEqual(cleanup.clone_gap(with_ref(clone=str(self.clone), revision="0badc0de")),
                         "its clone lacks the commit 0badc0de")
        self.assertEqual(cleanup.clone_gap(with_ref(clone=str(self.refs / "git-absent"))),
                         "no clone git-absent beside it")

    def test_a_file_or_directory_named_by_the_revision_is_not_taken_for_its_commit(self):
        for spec in (f"{self.second}:Forge.hs", f"{self.second}^{{tree}}"):
            name = self.run_git("rev-parse", spec, cwd=self.clone).strip()
            self.assertEqual(cleanup.clone_gap(with_ref(clone=str(self.clone), revision=name[:8])),
                             f"its clone lacks the commit {name[:8]}")

    def test_a_reference_directory_under_a_symbolic_link_is_not_trusted(self):
        import subprocess
        repo = self.refs.parent / "checkout"
        subprocess.run(["git", "init", "-q", str(repo)], check=True)
        elsewhere = self.refs.parent / "elsewhere"
        (elsewhere / "reference").mkdir(parents=True)
        (repo / ".workspace").symlink_to(elsewhere)
        with mock.patch.object(cleanup, "ROOT", repo):
            refs, problem = cleanup.references_dir()
        self.assertEqual((refs, problem), (repo.resolve() / ".workspace" / "reference",
                                           "the reference directory is or lies under a symbolic link"))
        (repo / ".workspace").unlink()
        (repo / ".workspace" / "reference").mkdir(parents=True)
        with mock.patch.object(cleanup, "ROOT", repo):
            self.assertIsNone(cleanup.references_dir()[1])

    def test_a_tree_in_use_or_changed_since_it_was_listed_is_renamed_back_and_kept(self):
        import os
        trees = self.trees()
        aside = self.copy.with_name(f".removing-{self.copy.name}")
        busy = with_facts(used=frozenset({str(aside / "Forge.hs")}))
        with mock.patch.object(cleanup, "facts", lambda: (busy, [])):
            self.assertEqual(cleanup.remove_reference(trees[self.copy.name]),
                             "kept on recheck (a process works or holds a file in it)")
        self.assertTrue(self.copy.exists() and not aside.exists())
        # An overwrite that sets the old modification time back, as `cp -p` does, still changes the change time.
        before = (self.copy / "Forge.hs").stat()
        (self.copy / "Forge.hs").write_text("v9\n")
        os.utime(self.copy / "Forge.hs", ns=(before.st_atime_ns, before.st_mtime_ns))
        with mock.patch.object(cleanup, "facts", lambda: (IDLE, [])):
            self.assertEqual(cleanup.remove_reference(trees[self.copy.name]),
                             "kept on recheck (it changed while its files were compared)")
        self.assertTrue(self.copy.exists() and not aside.exists())
        aside.mkdir()
        fresh = self.trees()[self.copy.name]
        with mock.patch.object(cleanup, "facts", lambda: (IDLE, [])):
            self.assertEqual(cleanup.remove_reference(fresh), f"kept on recheck ({aside.name} already exists)")

    def test_an_edit_before_the_rename_is_seen_after_it(self):
        trees = self.trees()
        real = cleanup.fingerprint

        def edited_then_read(path):
            (path / "Forge.hs").write_text("saved just before\n")
            return real(path)

        with mock.patch.object(cleanup, "facts", lambda: (IDLE, [])), \
             mock.patch.object(cleanup, "fingerprint", edited_then_read):
            self.assertEqual(cleanup.remove_reference(trees[self.copy.name]),
                             "kept on recheck (it changed while its files were compared)")
        self.assertEqual((self.copy / "Forge.hs").read_text(), "saved just before\n")

    def test_a_copy_is_deleted_and_made_again_from_its_clone(self):
        trees = self.trees()
        with mock.patch.object(cleanup, "facts", lambda: (IDLE, [])):
            self.assertEqual(cleanup.remove_reference(trees[self.copy.name]), "removed")
        self.assertFalse(self.copy.exists())
        self.run_git("worktree", "add", "-q", "--detach", str(self.copy), self.second, cwd=self.clone)
        self.assertEqual((self.copy / "Forge.hs").read_text(), "v2\n")

    def test_a_tree_is_kept_when_its_clone_cannot_list_its_worktrees(self):
        self.run_git("config", "worktree.guessRemote", "maybe", cwd=self.clone)
        tree = self.trees()[self.worktree.name]
        self.assertTrue(tree.unlisted)
        self.assertEqual(reference(tree=tree, pins=cleanup.Pins({}, {}), evidence=unasked),
                         (False, "its clone's worktrees could not be listed"))

    def test_a_worktree_linked_with_relative_paths_is_recognised(self):
        import subprocess
        self.run_git("worktree", "remove", str(self.worktree), cwd=self.clone)
        added = subprocess.run(["git", "-C", str(self.clone), "worktree", "add", "-q", "--relative-paths", "--detach",
                                str(self.worktree), self.first], capture_output=True)
        if added.returncode != 0:
            if b"relative-paths" not in added.stderr:
                self.fail(added.stderr.decode())
            self.skipTest("this Git has no --relative-paths")
        self.assertTrue(self.trees()[self.worktree.name].worktree)

    def test_a_copy_gets_its_name_back_when_a_check_fails(self):
        trees = self.trees()

        def broken():
            raise OSError("docker inspect failed")

        with mock.patch.object(cleanup, "facts", broken), self.assertRaises(OSError):
            cleanup.remove_reference(trees[self.copy.name])
        self.assertTrue(self.copy.exists())
        self.assertFalse(self.copy.with_name(f".removing-{self.copy.name}").exists())
        aside = self.copy.with_name(f".removing-{self.copy.name}")

        def taken():
            self.copy.mkdir()
            return busy_state

        busy_state = with_facts(used=frozenset({str(aside / "Forge.hs")}))
        with mock.patch.object(cleanup, "facts", lambda: (taken(), [])), \
             mock.patch("sys.stderr", new_callable=io.StringIO) as stderr:
            self.assertEqual(cleanup.remove_reference(trees[self.copy.name]),
                             "kept on recheck (a process works or holds a file in it)")
        self.assertIn(f"the tree is kept as {aside}", stderr.getvalue())
        self.assertTrue(aside.exists(), "kept under its aside name, as reported")
        self.copy.rmdir()
        aside.rename(self.copy)
        mounted = with_facts(mounted=(str(self.copy),))
        with mock.patch.object(cleanup, "facts", lambda: (mounted, [])):
            self.assertEqual(cleanup.remove_reference(trees[self.copy.name]),
                             "kept on recheck (mounted by a container)")
        self.assertTrue(self.copy.exists())

    def test_references_mode_never_searches_for_run_directories(self):
        def searched(data):
            raise AssertionError("--references reads no run directory citations")

        with mock.patch.object(cleanup, "citations", searched), \
             mock.patch.object(cleanup, "assess", lambda args, merged, cited, only=None: []), \
             mock.patch("builtins.print"):
            self.assertEqual(cleanup.main(["--references", "--apply"]), 0)

    def test_references_mode_lists_only_the_trees(self):
        args = cleanup.argparse.Namespace(owner=[], stale_days=None, references=True,
                                          data_dir=Path(self.refs) / "data")
        with mock.patch.object(cleanup, "references_dir", lambda: (self.refs, None)), \
             mock.patch.object(cleanup, "reference_pins", lambda: cleanup.Pins({}, {})), \
             mock.patch.object(cleanup, "tree_names", lambda trees: {}), \
             mock.patch.object(cleanup, "containers", lambda: []):
            rows = cleanup.assess(args, None, {})
        self.assertEqual(sorted((kind, Path(tree.path).name, remove) for remove, kind, tree, _ in rows),
                         sorted([("reference", self.worktree.name, False), ("reference", self.copy.name, True)]))


class ApplyTest(unittest.TestCase):
    def test_each_removal_is_rechecked_alone_just_before_it_runs(self):
        first = Worktree(**{**TREE.__dict__, "path": "/r/wt/a"})
        second = Worktree(**{**TREE.__dict__, "path": "/r/wt/b"})
        rechecks, removed = [], []

        def assess(args, merged, cited, only=None):
            if only is None:
                return [(True, "worktree", first, "ok"), (True, "worktree", second, "ok")]
            rechecks.append(dict(only))
            # The first removal makes the second busy.
            busy = only["worktree"] == ["/r/wt/b"] and removed
            target = first if only["worktree"] == ["/r/wt/a"] else second
            return [(not busy, "worktree", target, "a process works or holds a file in it" if busy else "ok")]

        with mock.patch.object(cleanup, "assess", assess), \
             mock.patch.object(cleanup, "citations", lambda data: {}), \
             mock.patch.object(cleanup, "merge_state", lambda offline: merged), \
             mock.patch.object(cleanup, "remove_worktree", lambda tree: removed.append(tree.path) or "removed"), \
             mock.patch("builtins.print"):
            self.assertEqual(cleanup.main(["--apply"]), 0)
        self.assertEqual(rechecks, [{"worktree": ["/r/wt/a"]}, {"worktree": ["/r/wt/b"]}])
        self.assertEqual(removed, ["/r/wt/a"])


if __name__ == "__main__":
    unittest.main()
