# SPDX-License-Identifier: Apache-2.0
"""A push to dev closes the open issues that its merged pull requests name, and nothing else."""
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_ci_parity
import close_issues
from pr_policy import PolicyError

REPO = "example/scarab"
BEFORE, ONE, TWO = "a" * 40, "b" * 40, "c" * 40


def pull(number, sha, body, base="dev", merged="2026-12-31T00:00:00Z"):
    return {"number": number, "merged_at": merged, "merge_commit_sha": sha, "base": {"ref": base}, "body": body}


class Api:
    def __init__(self, pulls, closed=(), total=None):
        self.pulls, self.closed, self.total, self.did = pulls, set(closed), total, []

    def __call__(self, *args):
        if args[0] == "-X":
            self.did.append((args[1], args[2].removeprefix(f"repos/{REPO}/issues/")))
            if args[1] == "PATCH":
                self.closed.add(int(args[2].rsplit("/", 1)[1]))
            return "{}"
        path, = args
        if "/compare/" in path:
            page = int(path.rsplit("page=", 1)[1])
            commits = [{"sha": sha} for sha in self.pulls][page - 1:page]
            return json.dumps({"total_commits": self.total or len(self.pulls), "commits": commits})
        if "/commits/" in path:
            return json.dumps(self.pulls[path.split("/commits/")[1].split("/")[0]])
        number = int(path.rsplit("/", 1)[1])
        if number == 404:
            raise PolicyError("not found")
        issue = {"state": "closed" if number in self.closed else "open"}
        return json.dumps(issue | ({"pull_request": {}} if number == 77 else {}))


class NamedTest(unittest.TestCase):
    def test_what_github_reads(self):
        for body, numbers in [
            ("Closes #5", [5]), ("fixes: #5, resolves #6", [5, 6]), ("FIXED example/scarab#7", [7]),
            ("close https://github.com/example/scarab/issues/8.", [8]), ("Part of #5", []), ("closes 5", []),
            ("closes other/repo#5", []), ("discloses #5", []), ("prefix #5", []), ("Closes #5 and #6", [5]),
        ]:
            with self.subTest(body):
                self.assertEqual(close_issues.named(body, REPO), numbers)

    def test_code_and_comments_are_not_read(self):
        for body in ("`closes #5`", "``a ` closes #5``", "```\ncloses #5\n```", "~~~\r\ncloses #5\r\n~~~",
                     "<!-- closes #5 -->", "<!-- closes #5"):
            with self.subTest(body):
                self.assertEqual(close_issues.named(body + "\n\ncloses #6" * (body[-1] != "5"), REPO),
                                 [6] if body[-1] != "5" else [])


class CloseTest(unittest.TestCase):
    def close(self, api, **kwargs):
        return close_issues.close(api, REPO, BEFORE, TWO, **kwargs)

    def test_every_merged_pull_request_of_the_push(self):
        api = Api({ONE: [pull(1, ONE, "closes #5")], TWO: [pull(2, TWO, "closes #5, fixes #6")]})
        self.assertEqual(self.close(api), [5, 6])
        self.assertEqual(api.did, [("PATCH", "5"), ("POST", "5/comments"), ("PATCH", "6"), ("POST", "6/comments")])

    def test_only_what_was_merged_into_dev_as_that_commit(self):
        for other in (pull(1, ONE, "closes #5", base="release/alpha"), pull(1, TWO, "closes #5"),
                      pull(1, ONE, "closes #5", merged=None), pull(1, ONE, None), pull(1, ONE, "closes #404"),
                      pull(1, ONE, "closes #77")):
            api = Api({ONE: [other]})
            with self.subTest(other):
                self.assertEqual((self.close(api), api.did), ([], []))
        self.assertEqual(self.close(Api({ONE: [pull(1, ONE, "closes #5")]}, closed=[5])), [])

    def test_a_dry_run_writes_nothing_and_a_short_answer_fails(self):
        api = Api({ONE: [pull(1, ONE, "closes #5")]})
        self.assertEqual((self.close(api, dry_run=True), api.did), ([5], []))
        with self.assertRaisesRegex(PolicyError, "not all read"):
            self.close(Api({ONE: []}, total=3))

    def test_the_workflow_runs_it_on_dev_alone(self):
        workflow = check_ci_parity.read_yaml((Path(__file__).resolve().parents[2] / ".github" / "workflows" /
                                              "close-issues.yml").read_text(encoding="utf-8"))
        self.assertEqual(workflow["on"], {"push": {"branches": [close_issues.BRANCH]}})
        self.assertEqual(workflow["permissions"]["issues"], "write")


if __name__ == "__main__":
    unittest.main()
