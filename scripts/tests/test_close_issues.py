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
MERGED = "2026-12-31T00:00:00Z"
BEFORE, ONE, TWO = "a" * 40, "b" * 40, "c" * 40


def pull(number, sha, body, base="dev", merged="2026-12-31T00:00:00Z"):
    return {"number": number, "merged_at": merged, "merge_commit_sha": sha, "base": {"ref": base}, "body": body}


class Api:
    def __init__(self, pulls, closed=(), total=None, messages=None):
        self.pulls, self.closed, self.total, self.did = pulls, set(closed), total, []
        self.messages, self.comments, self.events, self.edited = messages or {}, {}, {}, None
        self.clock, self.broken, self.created = 0, False, {}

    def reopen(self, number):
        self.closed.discard(number)
        self.events.setdefault(number, []).append({"event": "reopened", "created_at": self.now()})

    def now(self):
        self.clock += 1
        return f"2026-12-31T00:00:{self.clock:02}Z"

    def __call__(self, *args):
        if args[0] == "graphql":
            return json.dumps({"data": {"repository": {"pullRequest": {"lastEditedAt": self.edited}}}})
        if args[0] == "-X":
            if args[1] == "PATCH" and self.broken:
                raise PolicyError("gh: no answer (HTTP 502)")
            self.did.append((args[1], args[2].removeprefix(f"repos/{REPO}/issues/")))
            if args[1] == "PATCH":
                self.closed.add(int(args[2].rsplit("/", 1)[1]))
                self.events.setdefault(int(args[2].rsplit("/", 1)[1]), []).append(
                    {"event": "closed", "created_at": self.now()})
            else:
                self.comments.setdefault(int(args[2].split("/issues/")[1].split("/")[0]), []).append(
                    {"body": args[4].removeprefix("body="), "created_at": self.now()})
            return "{}"
        path, = args
        if "/compare/" in path:
            page = int(path.rsplit("page=", 1)[1])
            commits = [{"sha": sha, "commit": {"message": self.messages.get(sha, ""), "committer": {"date": MERGED}}} for sha in self.pulls][page - 1:page]
            return json.dumps({"total_commits": self.total or len(self.pulls), "commits": commits})
        if "/commits/" in path:
            return json.dumps(self.pulls[path.split("/commits/")[1].split("/")[0]])
        if "/events?" in path:
            number, page = int(path.split("/issues/")[1].split("/")[0]), int(path.rsplit("page=", 1)[1])
            return json.dumps(self.events.get(number, []) if page == 1 else [])
        if "/comments?" in path:
            number, page = int(path.split("/issues/")[1].split("/")[0]), int(path.rsplit("page=", 1)[1])
            return json.dumps(self.comments.get(number, []) if page == 1 else [])
        number = int(path.rsplit("/", 1)[1])
        if number in (404, 500):
            raise PolicyError(f"gh: no answer (HTTP {number})")
        issue = {"state": "closed" if number in self.closed else "open",
                 "created_at": self.created.get(number, "2026-12-01T00:00:00Z")}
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
                     "  ~~~\ncloses #5\n  ~~~", "- ~~~text\n  closes #5\n  ~~~", "1. ```\n   closes #5\n   ```", "10. ```\n    closes #5\n    ```", "- a\n\n  ```\n  closes #5\n  ```", "    closes #5\n", "\tcloses #5\n",
                     "<code>closes #5</code>", "<PRE class='x'>\ncloses #5\n</PRE>", "~~~\n~~~example\ncloses #5\n~~~",
                     "~~~\n    ~~~\ncloses #5\n~~~", "~~~\n~~~`\ncloses #5\n~~~", "~~~~\n~~~\ncloses #5\n~~~~~",
                     "<!-- closes #5 -->", "<!-- closes #5"):
            with self.subTest(body):
                self.assertEqual(close_issues.named(body + "\n\ncloses #6" * (body[-1] != "5"), REPO),
                                 [6] if body[-1] != "5" else [])


    def test_what_only_looks_like_an_element_hides_nothing(self):
        self.assertEqual(close_issues.named("Contact <code@example.com>.\n\nFixes #5", REPO), [5])
        self.assertEqual(close_issues.named("<codex>\n\nFixes #5", REPO), [5])

    def test_a_list_item_is_read_and_one_indented_as_code_is_not(self):
        self.assertEqual(close_issues.named("- a\n  - closes #5\n\n    - closes #6", REPO), [5])


class CloseTest(unittest.TestCase):
    def close(self, api, **kwargs):
        return close_issues.close(api, REPO, BEFORE, TWO, **kwargs)

    def test_every_merged_pull_request_of_the_push(self):
        api = Api({ONE: [pull(1, ONE, "closes #5")], TWO: [pull(2, TWO, "closes #5, fixes #6")]})
        self.assertEqual(self.close(api), [5, 6])
        self.assertEqual(api.did, [("POST", "5/comments"), ("PATCH", "5"), ("POST", "6/comments"), ("PATCH", "6")])

    def test_only_what_was_merged_into_dev_as_that_commit(self):
        for other in (pull(1, ONE, "closes #5", base="release/alpha"), pull(1, TWO, "closes #5"),
                      pull(1, ONE, "closes #5", merged=None), pull(1, ONE, None), pull(1, ONE, "closes #404"),
                      pull(1, ONE, "closes #77")):
            api = Api({ONE: [other]})
            with self.subTest(other):
                self.assertEqual((self.close(api), api.did), ([], []))
        self.assertEqual(self.close(Api({ONE: [pull(1, ONE, "closes #5")]}, closed=[5])), [])

    def test_the_squashed_commit_s_own_message_is_read(self):
        api = Api({ONE: [pull(1, ONE, "closes #5")]}, messages={ONE: "fix: x (#1)\n\nFixes #6, closes #5"})
        self.assertEqual(self.close(api), [5, 6])
        self.assertIn(f"commit {ONE}", api.comments[6][0]["body"])

    def test_a_repeated_run_leaves_an_issue_opened_again_alone(self):
        api = Api({ONE: [pull(1, ONE, "closes #5")], TWO: [pull(2, TWO, "closes #5")]})
        self.assertEqual(self.close(api), [5])
        api.reopen(5)
        self.assertEqual(self.close(api), [], "whichever commit of the push names it")
        api.pulls[ONE][0]["merged_at"] = "2026-12-31T00:01:00Z"
        self.assertEqual(close_issues.close(api, REPO, TWO, "d" * 40), [5], "a later merge closes it again")

    def test_an_issue_opened_again_while_the_queue_held_the_pull_request_is_closed(self):
        api = Api({ONE: [pull(1, ONE, "closes #5", merged="2026-12-31T00:03:00Z")]}, messages={ONE: "fixes #6"})
        for number in (5, 6):
            api.reopen(number)
        api.edited = "2026-12-31T00:04:00Z"
        self.assertEqual(self.close(api, dry_run=True), [6], "the message counts as of the merge, whatever became of the description")
        api.edited = None
        self.assertEqual(self.close(api), [5, 6])

    def test_an_issue_opened_after_the_merge_is_not_the_one_it_named(self):
        api = Api({ONE: [pull(1, ONE, "closes #5")]})
        api.created[5] = "2026-12-31T00:00:01Z"
        self.assertEqual((self.close(api), api.did), ([], []))

    def test_an_issue_somebody_else_closed_and_opened_again_is_left_alone(self):
        api = Api({ONE: [pull(1, ONE, "closes #5")]}, closed=[5])
        self.assertEqual(self.close(api), [])
        api.reopen(5)
        self.assertEqual((self.close(api), api.did), ([], []))

    def test_a_closing_that_failed_after_its_record_is_finished(self):
        api = Api({ONE: [pull(1, ONE, "closes #5")]})
        api.broken = True
        with self.assertRaisesRegex(PolicyError, "#5, named by #1"):
            self.close(api)
        api.broken = False
        self.assertEqual(self.close(api), [5])
        self.assertEqual((len(api.comments[5]), api.closed), (1, {5}))

    def test_a_description_edited_after_the_merge_is_not_read(self):
        api = Api({ONE: [pull(1, ONE, "closes #5")]}, messages={ONE: "fixes #6"})
        api.edited = "2026-12-31T00:00:01Z"
        self.assertEqual(self.close(api), [6])
        api.edited = "2026-12-30T23:59:59Z"
        self.assertEqual(self.close(api), [5])

    def test_a_failed_read_fails_the_run_after_the_rest(self):
        api = Api({ONE: [pull(1, ONE, "closes #500, closes #6")]})
        with self.assertRaisesRegex(PolicyError, "#500, named by #1"):
            self.close(api)
        self.assertEqual(api.closed, {6})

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
        self.assertIn("vars.SCARAB_PROMOTION_POLICY == 'dev-only-main' && ", workflow["jobs"]["close"]["if"])


if __name__ == "__main__":
    unittest.main()
