# SPDX-License-Identifier: Apache-2.0
"""A review carries over a rebase only when every commit's patch is unchanged: `scripts/patch_series.py` on real
repositories, `pr_policy.check_posted_review` on what it reads, and the workflow step that fetches and reads it."""
import json
import re
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_ci_parity
import patch_series
import pr_policy as policy

SCRIPTS = Path(__file__).resolve().parents[1]
WORKFLOW = SCRIPTS.parent / ".github" / "workflows" / "pr-policy.yml"
AUTHOR = 1
ENV = {"GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": os.devnull, "GIT_AUTHOR_NAME": "Test",
       "GIT_AUTHOR_EMAIL": "test@example.com", "GIT_COMMITTER_NAME": "Test",
       "GIT_COMMITTER_EMAIL": "test@example.com", "PATH": os.environ["PATH"]}


class Repository:
    """A work tree whose commits a test makes and rebases, with real git."""

    def __init__(self, path):
        self.path = Path(path)
        self.path.mkdir(parents=True, exist_ok=True)
        self.git("init", "-q", "-b", "main")

    def git(self, *args, check=True):
        return subprocess.run(["git", "-C", str(self.path), *args], capture_output=True, text=True, env=ENV,
                              check=check).stdout.strip()

    def commit(self, files, message="change"):
        for name, text in files.items():
            target = self.path / name
            if text is None:
                target.unlink()
                continue
            target.parent.mkdir(parents=True, exist_ok=True)
            if isinstance(text, bytes):
                target.write_bytes(text)
            else:
                target.write_text(text, encoding="utf-8")
        self.git("add", "-A")
        self.git("commit", "-q", "--allow-empty", "-m", message)
        return self.git("rev-parse", "HEAD")

    def checkout(self, *args):
        self.git("checkout", "-q", *args)

    def rebase(self, onto, upstream, branch):
        self.git("rebase", "-q", "--onto", onto, upstream, branch)
        return self.git("rev-parse", "HEAD")


LINES = "".join(f"line {i}\n" for i in range(1, 41))


def range_of(repo, base, tip):
    record, = patch_series.read(repo.path / ".git", [f"{base} {tip}"])
    return record


class Scenario:
    """main: B0 -> B1 (a file the pull request does not touch changed); the pull request: two commits on B0, then
    rebased onto B1."""

    def __init__(self, tmp):
        self.repo = repo = Repository(tmp)
        self.b0 = repo.commit({"a.txt": LINES, "other.txt": "x\n", "code.py": "def f():\n    return 1\n"})
        repo.checkout("-b", "pr")
        self.c1 = repo.commit({"a.txt": LINES.replace("line 5\n", "line five\n")}, "one")
        self.c2 = repo.commit({"b.txt": "new\n"}, "two")
        repo.checkout("main")
        self.b1 = repo.commit({"other.txt": "y\n"})
        repo.checkout("-q", "-b", "rebased", "pr")
        self.r2 = repo.rebase(self.b1, self.b0, "rebased")


class PatchSeriesTests(unittest.TestCase):
    def test_a_pure_rebase_has_the_same_series(self):
        with tempfile.TemporaryDirectory() as tmp:
            s = Scenario(tmp)
            old, new = range_of(s.repo, s.b0, s.c2), range_of(s.repo, s.b1, s.r2)
            self.assertNotEqual(s.c2, s.r2)
            self.assertEqual(len(old["series"]), 2)
            self.assertEqual(old["series"], new["series"])
            # a reworded commit message is the same patch
            s.repo.checkout("-q", "-b", "reworded", s.r2)
            s.repo.git("commit", "-q", "--amend", "-m", "two, reworded")
            self.assertEqual(range_of(s.repo, s.b1, s.repo.git("rev-parse", "HEAD"))["series"], old["series"])

    def test_a_changed_hunk_an_added_dropped_or_reordered_commit_or_white_space_differs(self):
        with tempfile.TemporaryDirectory() as tmp:
            s = Scenario(tmp)
            old = range_of(s.repo, s.b0, s.c2)["series"]
            r = s.repo
            r.checkout("-q", "-b", "hunk", s.b1)
            r.commit({"a.txt": (r.path / "a.txt").read_text().replace("line 5\n", "line FIVE\n")}, "one")
            changed = r.commit({"b.txt": "new\n"}, "two")
            r.checkout("-q", "-b", "added", s.r2)
            added = r.commit({"c.txt": "more\n"}, "three")
            r.checkout("-q", "-b", "dropped", s.b1)
            dropped = r.commit({"b.txt": "new\n"}, "two")
            r.checkout("-q", "-b", "reordered", s.b1)
            r.commit({"b.txt": "new\n"}, "two")
            reordered = r.commit({"a.txt": (r.path / "a.txt").read_text().replace("line 5\n", "line five\n")}, "one")
            r.checkout("-q", "-b", "spaces", s.b1)
            r.commit({"a.txt": (r.path / "a.txt").read_text().replace("line 5\n", "line five \n")}, "one")
            spaces = r.commit({"b.txt": "new\n"}, "two")
            for name, tip in [("changed hunk", changed), ("added", added), ("dropped", dropped),
                              ("reordered", reordered), ("white space", spaces)]:
                with self.subTest(name=name):
                    self.assertNotEqual(range_of(r, s.b1, tip)["series"], old)

    def test_indentation_and_context_count(self):
        with tempfile.TemporaryDirectory() as tmp:
            r = Repository(tmp)
            base = r.commit({"code.py": "if x:\n    a()\nb()\n"})
            indented = r.commit({"code.py": "if x:\n    a()\n    b()\n"})
            r.checkout("-q", "-b", "other", base)
            flat = r.commit({"code.py": "if x:\n    a()\n\tb()\n"})
            self.assertNotEqual(range_of(r, base, indented)["series"], range_of(r, base, flat)["series"])
            # the same hunk in a different context (the base changed the line beside it) is a different patch
            r.checkout("-q", "-b", "context", base)
            moved = r.commit({"code.py": "if y:\n    a()\nb()\n"})
            again = r.commit({"code.py": "if y:\n    a()\n    b()\n"})
            self.assertNotEqual(range_of(r, base, indented)["series"], range_of(r, moved, again)["series"])

    def test_a_rebase_past_a_change_to_a_touched_file_does_not_carry(self):
        # The conservative side: the target changed the pull request's file, far from its hunk; the resulting file
        # differs from the one reviewed, so the series differ.
        with tempfile.TemporaryDirectory() as tmp:
            s = Scenario(tmp)
            r = s.repo
            r.checkout("main")
            b2 = r.commit({"a.txt": LINES.replace("line 35\n", "line 35 on main\n")})
            r.checkout("-q", "-b", "past", "pr")
            moved = r.rebase(b2, s.b0, "past")
            self.assertNotEqual(range_of(r, s.b0, s.c2)["series"], range_of(r, b2, moved)["series"])

    def test_an_edit_moved_between_blocks_with_the_same_context_does_not_carry(self):
        # Two blocks of one function with the same three lines of context on each side: an edit of the first and the
        # same edit of the second have the same hunk once its line numbers are set aside, and different files.
        block = "    a()\n    b()\n    c()\n    d()\n    e()\n    f()\n    g()\n"
        with tempfile.TemporaryDirectory() as tmp:
            r = Repository(tmp)
            base = r.commit({"code.py": "def run():\n" + block + block})
            first = r.commit({"code.py": "def run():\n" + block.replace("d()", "D()") + block})
            r.checkout("-q", "-b", "second", base)
            second = r.commit({"code.py": "def run():\n" + block + block.replace("d()", "D()")})
            def hunk_text(commit):
                patch = r.git("diff", "-U3", base, commit)
                return [re.sub(r"^@@ -\d+(,\d+)? \+\d+(,\d+)? @@", "@@", line) for line in patch.splitlines()
                        if not line.startswith("index ")]
            self.assertEqual(hunk_text(first), hunk_text(second))
            self.assertNotEqual(range_of(r, base, first)["series"], range_of(r, base, second)["series"])

    def test_a_binary_change_is_compared_in_full(self):
        with tempfile.TemporaryDirectory() as tmp:
            r = Repository(tmp)
            base = r.commit({"blob.bin": bytes(range(256)) * 4})
            one = r.commit({"blob.bin": bytes(range(256)) * 3 + b"\x00" * 256})
            r.checkout("-q", "-b", "other", base)
            two = r.commit({"blob.bin": bytes(range(256)) * 3 + b"\x01" * 256})
            self.assertNotEqual(range_of(r, base, one)["series"], range_of(r, base, two)["series"])

    def test_what_cannot_be_compared_is_incomplete(self):
        with tempfile.TemporaryDirectory() as tmp:
            s = Scenario(tmp)
            r = s.repo
            r.checkout("-q", "-b", "merged", s.c2)
            r.git("merge", "-q", "--no-edit", s.b1)
            merged = r.git("rev-parse", "HEAD")
            r.checkout("-q", "-b", "empty", s.c2)
            empty = r.commit({}, "nothing")
            for base, tip, reason in [(s.b0, merged, "hold a merge"), (s.b1, s.c2, "not an ancestor"),
                                      (s.c2, s.c2, "no commit"), (s.b0, empty, "changes nothing"),
                                      (s.b0, "f" * 40, "was not read"), ("f" * 40, s.c2, "was not read"),
                                      (s.b0, s.c2[:12], "two full commits"), (s.b0, "HEAD", "two full commits")]:
                with self.subTest(reason=reason):
                    record = range_of(r, base, tip)
                    self.assertNotIn("series", record)
                    self.assertIn(reason, record["incomplete"])
            records = patch_series.read(r.path / ".git", ["", f"{s.b0} {s.c2} extra", "garbage"])
            self.assertEqual([("series" in x) for x in records], [False, False])

    def test_a_shallow_repository_reads_no_series(self):
        with tempfile.TemporaryDirectory() as tmp:
            s = Scenario(Path(tmp) / "work")
            shallow = Path(tmp) / "shallow.git"
            subprocess.run(["git", "clone", "-q", "--bare", "--depth=1", "--branch", "rebased",
                            f"file://{s.repo.path}", str(shallow)], check=True, env=ENV)
            record, = patch_series.read(shallow, [f"{s.b1} {s.r2}"])
            self.assertIn("shallow", record["incomplete"])

    def test_the_command_line_writes_one_record_a_range(self):
        with tempfile.TemporaryDirectory() as tmp:
            s = Scenario(tmp)
            run = subprocess.run([sys.executable, str(SCRIPTS / "patch_series.py"), "--git-dir",
                                  str(s.repo.path / ".git")], input=f"{s.b0} {s.c2}\n{s.b1} {s.c2}\n",
                                 capture_output=True, text=True, env=ENV)
            self.assertEqual(run.returncode, 0, run.stderr)
            first, second = (json.loads(line) for line in run.stdout.splitlines())
            self.assertEqual((first["base"], first["tip"], len(first["series"])), (s.b0, s.c2, 2))
            self.assertIn("not an ancestor", second["incomplete"])


def stamp(head, start, scope="full", effort="high", user=AUTHOR):
    fields = {"model": policy.codex_review.MODEL, "effort": effort, "level": 1, "head": head, "from": start,
              "scope": scope}
    return {"id": 11, "body": policy.codex_review.stamp(fields) + "\nNo findings.", "user": {"id": user,
                                                                                           "type": "User"}}


def pull_request(head, created="2026-12-06T00:00:00Z"):
    return {"number": 8, "title": "fix(node): repair", "draft": False, "created_at": created,
            "user": {"id": AUTHOR, "type": "User"}, "body": "- Level: 1\n\n## Deviations from the reference\n\nNone\n\n"
            "## Gaps\n\nNone\n", "changed_files": 2,
            "base": {"ref": "main", "sha": "b" * 40, "repo": {"id": 42, "full_name": "example/scarab"}},
            "head": {"ref": "feature", "sha": head, "repo": {"id": 42, "full_name": "example/scarab"}}}


class CarryOverTests(unittest.TestCase):
    """The review of an earlier head carries to the final head when the commits from the merge base to it are the
    reviewed commits with only the base changed."""

    def check(self, s, final, comments, merge_base=None):
        merge_base = merge_base or s.b1
        pr = pull_request(final)
        ranges = policy.carry_ranges(pr, ["a.txt"], (comments, []), merge_base)
        records = patch_series.read(s.repo.path / ".git", [f"{b} {t}" for b, t in ranges])
        series, _ = policy.patch_series("\n".join(json.dumps(r) for r in records))
        return policy.check_posted_review(pr, 1, ["a.txt"], (comments, []), merge_base, series), ranges

    def test_a_pure_rebase_carries_the_review(self):
        with tempfile.TemporaryDirectory() as tmp:
            s = Scenario(tmp)
            _, ranges = self.check(s, s.r2, [stamp(s.c2, s.b0)])
            self.assertEqual(ranges, sorted([(s.b0, s.c2), (s.b1, s.r2)]))
            # a review of the fix commits after the rebase chains down to the carried head
            s.repo.checkout("-q", "rebased")
            fixed = s.repo.commit({"b.txt": "new, fixed\n"}, "fix")
            self.check(s, fixed, [stamp(s.c2, s.b0), dict(stamp(fixed, s.r2, "fixes"), id=12)])
            # a head directly covered needs no series
            self.assertEqual(policy.carry_ranges(pull_request(s.c2), ["a.txt"], ([stamp(s.c2, s.b0)], []), s.b0), [])
            # nor one a person reviewed, whatever old stamps there are: no history is fetched for it
            person = {"id": 21, "state": "APPROVED", "body": "", "commit_id": s.r2, "user": {"id": 2, "type": "User"}}
            self.assertEqual(policy.carry_ranges(pull_request(s.r2), ["a.txt"], ([stamp(s.c2, s.b0)], [person]), s.b1),
                             [])

    def test_no_ranges_where_the_policy_reads_no_posted_review(self):
        # a draft, a bot's pull request, a promotion of dev and one created before the cutoff are exempt from the
        # posted review, so nothing is fetched for them, however many old stamps they carry
        with tempfile.TemporaryDirectory() as tmp:
            s = Scenario(tmp)
            evidence = ([stamp(s.c2, s.b0)], [])
            self.assertNotEqual(policy.carry_ranges(pull_request(s.r2), ["a.txt"], evidence, s.b1), [])
            for name, change in [("draft", lambda pr: pr.update(draft=True)),
                                 ("bot", lambda pr: pr.update(user={"id": AUTHOR, "type": "Bot"})),
                                 ("promotion", lambda pr: (pr["head"].update(ref=f"promote/{s.r2}"),
                                                           pr["base"].update(ref="main"))),
                                 ("before the cutoff", lambda pr: pr.update(created_at="2026-12-03T23:59:59Z"))]:
                with self.subTest(name=name):
                    pr = pull_request(s.r2)
                    change(pr)
                    self.assertEqual(policy.carry_ranges(pr, ["a.txt"], evidence, s.b1), [])

    def test_a_rebase_with_a_changed_hunk_or_an_added_commit_does_not(self):
        with tempfile.TemporaryDirectory() as tmp:
            s = Scenario(tmp)
            r = s.repo
            r.checkout("-q", "-b", "hunk", s.b1)
            r.commit({"a.txt": (r.path / "a.txt").read_text().replace("line 5\n", "line FIVE\n")}, "one")
            changed = r.commit({"b.txt": "new\n"}, "two")
            r.checkout("-q", "-b", "added", s.r2)
            added = r.commit({"c.txt": "more\n"}, "three")
            for name, tip in [("changed hunk", changed), ("added commit", added)]:
                with self.subTest(name=name), self.assertRaisesRegex(
                        policy.PolicyError, "no review covers the final head.*does not carry over"):
                    self.check(s, tip, [stamp(s.c2, s.b0)])

    def test_a_review_of_a_narrower_range_carries_no_more_than_it_reviewed(self):
        # A full stamp whose from= was the first commit of the pull request reviewed one commit; the new side is
        # always the commits from the merge base, two of them.
        with tempfile.TemporaryDirectory() as tmp:
            s = Scenario(tmp)
            with self.assertRaisesRegex(policy.PolicyError, "does not carry over"):
                self.check(s, s.r2, [stamp(s.c2, s.c1)])

    def test_only_a_review_that_would_cover_the_earlier_head_carries(self):
        # #1703's rule stands: a stamp below the floor, or another account's, covered nothing and carries nothing,
        # however equal the series.
        with tempfile.TemporaryDirectory() as tmp:
            s = Scenario(tmp)
            pr = pull_request(s.r2)
            series, _ = policy.patch_series("\n".join(json.dumps(r) for r in patch_series.read(
                s.repo.path / ".git", [f"{s.b0} {s.c2}", f"{s.b1} {s.r2}"])))
            self.assertEqual(series[(s.b0, s.c2)], series[(s.b1, s.r2)])
            for name, old in [("below the floor", stamp(s.c2, s.b0, effort="medium")),
                              ("another account", stamp(s.c2, s.b0, user=AUTHOR + 1))]:
                with self.subTest(name=name):
                    self.assertEqual(policy.carry_ranges(pr, ["a.txt"], ([old], []), s.b1), [])
                    with self.assertRaisesRegex(policy.PolicyError, "no review covers"):
                        policy.check_posted_review(pr, 1, ["a.txt"], ([old], []), s.b1, series)

    def test_series_not_read_carry_nothing(self):
        with tempfile.TemporaryDirectory() as tmp:
            s = Scenario(tmp)
            pr = pull_request(s.r2)
            evidence = ([stamp(s.c2, s.b0)], [])
            good, _ = policy.patch_series("\n".join(json.dumps(r) for r in patch_series.read(
                s.repo.path / ".git", [f"{s.b0} {s.c2}", f"{s.b1} {s.r2}"])))
            policy.check_posted_review(pr, 1, ["a.txt"], evidence, s.b1, good)
            old, new = good[(s.b0, s.c2)], good[(s.b1, s.r2)]
            for name, series in [("none", None), ("empty", {}), ("old missing", {(s.b1, s.r2): new}),
                                 ("new missing", {(s.b0, s.c2): old}),
                                 ("incomplete", {(s.b0, s.c2): old, (s.b1, s.r2): None}),
                                 ("truncated", {(s.b0, s.c2): old, (s.b1, s.r2): new[:1]}),
                                 ("both empty", {(s.b0, s.c2): [], (s.b1, s.r2): []}),
                                 ("out of order", {(s.b0, s.c2): old, (s.b1, s.r2): new[::-1]})]:
                with self.subTest(name=name), self.assertRaisesRegex(policy.PolicyError, "no review covers"):
                    policy.check_posted_review(pr, 1, ["a.txt"], evidence, s.b1, series)

    def test_the_series_file_is_read_strictly(self):
        base, tip, ident = "b" * 40, "c" * 40, "0" * 64
        text = "\n".join([json.dumps({"base": base, "tip": tip, "series": [ident]}),
                          json.dumps({"base": tip, "tip": base, "incomplete": "shallow"}),
                          json.dumps({"base": base, "tip": base, "series": [ident], "incomplete": "x"}),
                          json.dumps({"base": tip, "tip": tip, "series": ["short"]}),
                          json.dumps({"base": "HEAD", "tip": tip, "series": [ident]}), "not json", ""])
        series, notes = policy.patch_series(text)
        self.assertEqual(series, {(base, tip): [ident], (tip, base): None, (base, base): None, (tip, tip): None})
        self.assertEqual(notes, ["the patch series, line 5, is not a record", "the patch series, line 6, is not a record"])


class WorkflowStepTests(unittest.TestCase):
    """The workflow reads the ranges, fetches the history without depth and blobs on demand, and reads the series."""

    def step(self):
        steps = check_ci_parity.read_yaml(WORKFLOW.read_text(encoding="utf-8"))["jobs"]["metadata"]["steps"]
        return next(s for s in steps if s.get("name") == "Read the patch series of the reviewed heads")

    def test_the_step_reads_the_series_of_a_rebased_pull_request_from_a_full_history(self):
        step = self.step()
        self.assertEqual(step["if"], "github.event_name == 'pull_request_target'")
        self.assertNotIn("${{", step["run"])
        self.assertNotIn("--depth", step["run"])
        with tempfile.TemporaryDirectory() as tmp:
            s = Scenario(Path(tmp) / "work")
            remote = Path(tmp) / "remote.git"
            subprocess.run(["git", "clone", "-q", "--bare", str(s.repo.path), str(remote)], check=True, env=ENV)
            # the force-pushed head is no branch any more, as on GitHub, but still fetched by its name
            subprocess.run(["git", "-C", str(remote), "branch", "-D", "pr"], check=True, env=ENV, capture_output=True)
            subprocess.run(["git", "-C", str(remote), "config", "uploadpack.allowAnySHA1InWant", "true"], check=True)
            subprocess.run(["git", "-C", str(remote), "config", "uploadpack.allowFilter", "true"], check=True)
            temp = Path(tmp) / "runner"
            temp.mkdir()
            event = temp / "event.json"
            event.write_text(json.dumps({"repository": {"id": 42}, "pull_request": pull_request(s.r2)}))
            (temp / "files.nul").write_bytes(b"a.txt\0b.txt\0")
            (temp / "merge-base.txt").write_text(s.b1 + "\n")
            (temp / "on-main.txt").write_text("")
            # a second, older review names a head the remote never had: its range is incomplete, the step goes on
            lost = dict(stamp("f" * 40, s.b0), id=10)
            (temp / "comments.jsonl").write_text(json.dumps(lost) + "\n" + json.dumps(stamp(s.c2, s.b0)) + "\n")
            (temp / "reviews.jsonl").write_text("")
            # the step names GitHub; this git reads the test's remote in its place
            bin_dir = Path(tmp) / "bin"
            bin_dir.mkdir()
            real = shutil.which("git")
            (bin_dir / "git").write_text(
                "#!/bin/bash\n" f'exec "{real}" -c "url.file://{remote}.insteadOf=https://github.com/example/scarab.git" '
                '"$@"\n', encoding="utf-8")
            (bin_dir / "git").chmod(0o755)
            work = Path(tmp) / "checkout"
            shutil.copytree(SCRIPTS, work / "scripts", ignore=shutil.ignore_patterns("tests", "__pycache__"))
            env = dict(ENV, PATH=f"{bin_dir}:{ENV['PATH']}", RUNNER_TEMP=str(temp), GITHUB_REPOSITORY="example/scarab",
                       GITHUB_REPOSITORY_ID="42", GITHUB_EVENT_PATH=str(event), GH_TOKEN="token")
            run = subprocess.run(["bash", "-e", "-c", step["run"]], cwd=work, capture_output=True, text=True, env=env)
            self.assertEqual(run.returncode, 0, run.stderr)
            self.assertEqual((temp / "carry-ranges.txt").read_text().split("\n")[:-1],
                             [f"{b} {t}" for b, t in sorted([(s.b0, s.c2), (s.b0, "f" * 40), (s.b1, s.r2)])])
            self.assertIn(f"the commit {'f' * 40} was not fetched", run.stdout)
            series, notes = policy.patch_series((temp / "patch-series.jsonl").read_text())
            self.assertEqual(notes, [])
            self.assertIsNone(series[(s.b0, "f" * 40)])
            self.assertEqual(series[(s.b0, s.c2)], series[(s.b1, s.r2)])
            self.assertEqual(len(series[(s.b1, s.r2)]), 2)
            policy.check_posted_review(pull_request(s.r2), 1, ["a.txt"], ([stamp(s.c2, s.b0)], []), s.b1, series)

    def test_the_validation_reads_the_series(self):
        steps = check_ci_parity.read_yaml(WORKFLOW.read_text(encoding="utf-8"))["jobs"]["metadata"]["steps"]
        validate = next(s for s in steps if s.get("name") == "Validate event metadata")
        self.assertIn('--patch-series "$RUNNER_TEMP/patch-series.jsonl"', validate["run"])


if __name__ == "__main__":
    unittest.main()
