# SPDX-License-Identifier: Apache-2.0
from contextlib import redirect_stderr, redirect_stdout
import copy
from io import StringIO
import json
import os
from datetime import datetime, timezone
from pathlib import Path
import json
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from check_ci_parity import read_yaml
import check_storage_format as fmt
import pr_policy as policy


BEFORE_CUTOFF, AFTER_CUTOFF = "2026-12-03T23:59:59Z", "2026-12-04T00:00:00Z"
# The checkout, as the pull request's tree: its surface is its manifest's, so the target branch's guard passes on it.
TREE = Path(__file__).resolve().parents[2]


# the branch a promotion of `dev` comes from: the snapshot named by its own commit
PROMOTION = "promote/" + "a" * 40


def pull_request(base="main", head=PROMOTION, source_id=42, created=BEFORE_CUTOFF):
    repo = {"id": 42, "full_name": "example/scarab"}
    return {"number": 8, "title": "feat(node)!: validate original bytes", "state": "open", "draft": False,
            "mergeable": True, "mergeable_state": "clean", "created_at": created,
            "base": {"ref": base, "sha": "b" * 40, "repo": repo},
            "head": {"ref": head, "sha": "a" * 40,
                     "repo": {"id": source_id, "full_name": "example/scarab" if source_id == 42 else "fork/scarab"}}}


class PrPolicyTests(unittest.TestCase):
    def evaluate(self, pr, mode="dev-only-main"):
        return policy.evaluate(pr, "example/scarab", 42, mode)

    def test_cutover_requires_same_repository_dev_for_main(self):
        self.assertEqual(self.evaluate(pull_request())["head"], PROMOTION)
        for head, source in [("feature", 42), ("dev", 42), (PROMOTION, 900), ("promote/" + "b" * 40, 42),
                             ("release/prod", 42)]:
            with self.subTest(head=head, source=source), self.assertRaisesRegex(policy.PolicyError, "only a promotion of dev"):
                self.evaluate(pull_request(head=head, source_id=source))

    def test_other_targets_accept_any_source_including_forks(self):
        for base in ["dev", "release/alpha", "release/beta", "release/preprod", "release/prod", "feature"]:
            with self.subTest(base=base):
                self.assertEqual(self.evaluate(pull_request(base, "anything", 900))["base"], base)

    def test_transition_keeps_main_open_to_feature_prs(self):
        self.assertEqual(self.evaluate(pull_request(head="feature", source_id=900), "transition")["mode"], "transition")
        with self.assertRaisesRegex(policy.PolicyError, "unknown"):
            self.evaluate(pull_request(), "dev-only-mian")

    def test_source_policy_does_not_treat_a_shared_commit_as_branch_authority(self):
        allowed = pull_request()
        refused = pull_request(head="feature")
        self.assertEqual(allowed["head"]["sha"], refused["head"]["sha"])
        self.evaluate(allowed)
        with self.assertRaises(policy.PolicyError):
            self.evaluate(refused)

    def test_conventional_titles_and_breaking_markers(self):
        for title in ["fix: repair parsing", "feat(node): accept witness", "chore(main): release 0.2.0", "feat!: change interface"]:
            pr = pull_request()
            pr["title"] = title
            with self.subTest(title=title):
                self.evaluate(pr)
        for title in ["Fix parsing", "fix:", "fix:  ", "feat(node): first\n::error::injected", " feat: title"]:
            pr = pull_request()
            pr["title"] = title
            with self.subTest(title=title), self.assertRaises(policy.PolicyError):
                self.evaluate(pr)

    def test_policy_failure_is_literal_text_in_the_annotation_and_summary(self):
        with tempfile.TemporaryDirectory() as tmp:
            summary = Path(tmp) / "summary.md"
            summary.write_text("Earlier step\n")
            stderr = StringIO()
            with mock.patch.dict("os.environ", {"SCARAB_REPORT_POLICY_FAILURE": "true",
                                                "GITHUB_STEP_SUMMARY": str(summary)}), redirect_stderr(stderr):
                with self.assertRaises(SystemExit) as failure:
                    policy.report_failure("bad  path :rocket: #1709 </p>\t\n::warning::100%25")
            self.assertEqual(failure.exception.code, 1)
            self.assertEqual(stderr.getvalue(), "::error title=PR policy failed::bad  path :rocket: #1709 </p>\\t\\n::warning::100%2525\n")
            self.assertEqual(summary.read_text(), "Earlier step\n## PR policy failed\n\n"
                             "<pre><code>bad  path :rocket: #1709 &lt;/p&gt;\\t\\n::warning::100%25</code></pre>\n\n")

    def test_trusted_validation_steps_report_cli_refusals(self):
        steps = read_yaml(WORKFLOW.read_text())["jobs"]["metadata"]["steps"]
        with tempfile.TemporaryDirectory() as tmp:
            event = Path(tmp) / "event.json"
            event.write_text(json.dumps({"repository": {"id": 42}, "pull_request": dict(pull_request(), title="Docs")}))
            release = Path(tmp) / "release.json"
            release.write_text(json.dumps({"pull_request": pull_request(base="release/alpha", head="release-1")}))
            cases = [
                ("Validate event metadata", "pr_policy.py", [], "Edit the PR title"),
                ("Check the preflight waiver in GitHub's rendered PR body", "check_preflight_waiver.py",
                 [str(event), str(event)], "rendered PR body differs"),
                ("Read the evidence of a promotion", "promotion_evidence.py", ["--event", str(event)], "gh api"),
                ("Read whether a release brings only what main holds", "release_source.py",
                 ["--event", str(release)], "gh api"),
                ("Validate the merge group", "merge_group_policy.py", ["--git-dir", tmp], "not both"),
            ]
            enabled = {s["name"] for s in steps if s.get("env", {}).get("SCARAB_REPORT_POLICY_FAILURE") == "true"}
            self.assertEqual(enabled, {name for name, *_ in cases})
            for name, script, args, reason in cases:
                with self.subTest(step=name):
                    summary = Path(tmp) / script
                    step = next(s for s in steps if s.get("name") == name)
                    self.assertIn(f"python3 scripts/{script}", step["run"])
                    env = {"GITHUB_EVENT_PATH": str(event), "GITHUB_REPOSITORY": "example/scarab",
                           "GITHUB_REPOSITORY_ID": "42", "GITHUB_STEP_SUMMARY": str(summary),
                           "SCARAB_REPORT_POLICY_FAILURE": step["env"]["SCARAB_REPORT_POLICY_FAILURE"]}
                    run = subprocess.run([sys.executable, str(WORKFLOW.parents[2] / "scripts" / script), *args],
                                         env=env, capture_output=True, text=True)
                    self.assertEqual(run.returncode, 1, run.stderr)
                    self.assertEqual(run.stdout, "")
                    self.assertIn("::error title=PR policy failed::", run.stderr)
                    self.assertIn(reason, summary.read_text())

    def test_missing_or_mismatched_repository_and_commit_fail(self):
        for field, value in [("repo", None), ("sha", "a" * 7)]:
            pr = pull_request()
            pr["head"][field] = value
            with self.subTest(field=field), self.assertRaises(policy.PolicyError):
                self.evaluate(pr)
        pr = copy.deepcopy(pull_request())
        pr["base"]["repo"]["id"] = 900
        with self.assertRaisesRegex(policy.PolicyError, "expected repository"):
            self.evaluate(pr)


REVIEWED = ("## Independent review\n\nCodex, no P1 or P2; the two P3 findings fixed in a1b2c3d: "
            "https://github.com/example/scarab/pull/8#issuecomment-1\n")


def body_of(level, deviations=None, gaps=None, review=REVIEWED):
    parts = [f"## Level and gates\n\n- Level: {level}\n"]
    if deviations is not None:
        parts.append(f"## Deviations from the reference\n\n<!-- None, or a table -->\n{deviations}\n")
    if gaps is not None:
        parts.append(f"## Gaps\n\n{gaps}\n")
    if review is not None:
        parts.append(review)
    return "\n".join(parts)


TABLE = ("| Behaviour | Reference (pinned) | Scarab | Approval |\n|---|---|---|---|\n"
         "| accept limit per address | network 2fb69829 `Server.hs:40` | 64 per address | "
         "[#474](https://github.com/KD5UJC-XYZ/scarab/issues/474#issuecomment-6404228543) |")


class PrBodyTests(unittest.TestCase):
    def check(self, body, head="feature", user_type="User"):
        pr = pull_request(head=head)
        pr["body"], pr["user"] = body, {"type": user_type}
        return policy.check_body(pr)

    def test_the_level_is_read_in_its_usual_forms_and_the_unfilled_template_is_none(self):
        for text, level in [("- Level: 1 (tooling)", 1), ("**Level 1** (scripts)", 1), ("Level 0 docs.", 0),
                            ("- Level: 0 docs / 1 small code / 2 behaviour", None), ("a level 2 change", None), ("", None)]:
            with self.subTest(text=text):
                self.assertEqual(policy.level_of(text), level)

    def test_a_body_without_a_level_fails_unless_a_bot_or_a_promotion_opened_it(self):
        with self.assertRaisesRegex(policy.PolicyError, "state the level"):
            self.check("## What and why\n\nNo level here.")
        self.assertIsNone(self.check("", user_type="Bot"))
        self.assertIsNone(self.check("", head=PROMOTION))

    def test_levels_below_one_need_no_sections_and_level_one_needs_both(self):
        self.assertEqual(self.check(body_of(0)), 0)
        for body in [body_of(1), body_of(1, "", "")]:
            with self.subTest(body=body), self.assertRaisesRegex(policy.PolicyError, "Deviations from the reference"):
                self.check(body)

    def test_level_two_needs_both_sections_none_or_well_formed(self):
        self.assertEqual(self.check(body_of(2, "None", "None.")), 2)
        self.assertEqual(self.check(body_of(2, "None. This removes one deviation of #474.", "None: all tracked.")), 2)
        for opening in ["Nonetheless, see below", "Non-blocking", "Some: none recorded"]:
            with self.subTest(opening=opening), self.assertRaises(policy.PolicyError):
                self.check(body_of(2, opening, "None"))
        self.assertEqual(self.check(body_of(3, TABLE, "- #612: the owner-decision label check\n  continued")), 3)
        self.assertEqual(self.check(body_of(2, "None", "- [#605](https://github.com/o/r/issues/605): forms")), 2)
        for body, message in [
            (body_of(2, gaps="None"), "Deviations from the reference"),
            (body_of(2, deviations="None"), "Gaps"),
            (body_of(2, "Some, see below", "None"), "a table"),
            (body_of(2, TABLE.replace("[#474](https://github.com/KD5UJC-XYZ/scarab/issues/474#issuecomment-6404228543)",
                                      "approved"), "None"), "approval cell"),
            (body_of(2, TABLE.rsplit("|", 2)[0] + "|", "None"), "four nonempty cells"),
            (body_of(2, "None", "- the label is missing (#612)"), "starts with the issue"),
            (body_of(2, "None", "the label is missing"), "starts with the issue"),
        ]:
            with self.subTest(message=message), self.assertRaisesRegex(policy.PolicyError, message):
                self.check(body)

    def test_the_changed_files_set_a_floor_under_the_stated_level(self):
        pr = pull_request(head="feature")
        pr["body"], pr["user"] = body_of(0), {"type": "User"}
        self.assertEqual(policy.check_body(pr, ["docs/a.md", "changes/x.md", "README.md"]), 0)
        with self.assertRaisesRegex(policy.PolicyError, "level 0 is below 1"):
            policy.check_body(pr, ["docs/a.md", "node/src/main/scala/A.scala"])
        pr["body"] = body_of(2, "None", "None")
        with self.assertRaisesRegex(policy.PolicyError, "level 2 is below 3: the persisted-format"):
            policy.check_body(pr, [policy.PERSISTED_FORMAT])
        pr["body"] = body_of(3, "None", "None")
        self.assertEqual(policy.check_body(pr, [policy.PERSISTED_FORMAT]), 3)

    def test_a_draft_needs_no_review_and_a_pull_request_that_is_not_a_draft_links_its_review(self):
        pr = pull_request(head="feature")
        pr["user"], pr["draft"] = {"type": "User"}, True
        for review in [None, "## Independent review\n\n<!-- the link -->\n", "## Independent review\n\npending\n"]:
            pr["body"] = body_of(1, "None", "None", review)
            with self.subTest(review=review, draft=True):
                self.assertEqual(policy.check_body(pr), 1)
        pr["draft"] = False
        for review in [None, "## Independent review\n\n<!-- https://github.com/example/scarab/pull/8#issuecomment-1 -->\n",
                       "## Independent review\n\nCodex found nothing; see the comment below.\n",
                       "## Independent reviews\n\nhttps://github.com/example/scarab/pull/8#issuecomment-1\n"]:
            pr["body"] = body_of(1, "None", "None", review)
            with self.subTest(review=review, draft=False), self.assertRaisesRegex(
                    policy.PolicyError, 'not a draft needs an "## Independent review" section'):
                policy.check_body(pr)
        pr["body"] = body_of(0, review=None)
        with self.assertRaisesRegex(policy.PolicyError, "Independent review"):
            policy.check_body(pr)
        pr["body"] = body_of(0)
        self.assertEqual(policy.check_body(pr), 0)
        link = "https://github.com/example/scarab/pull/8#issuecomment-1"
        for review in [f"## Independent review\n\n`{link}`\n",
                       f"## Independent review\n\n` a``b````{link} `\n",
                       f"## Independent review\n\nThe review:\n\n    {link}\n",
                       f"## Independent review\n\n[review]: {link}\n",
                       f"## Independent review\n\n[review]:\n  {link}\n",
                       f"## Independent review\n    {link}\n",
                       f"```\n## Independent review\n\n{link}\n```\n",
                       f"## Independent review\n\n~~~\n{link}\n~~~\n",
                       f"## Independent review\n\n# Evidence\n\n{link}\n"]:
            pr["body"] = body_of(1, "None", "None", review)
            with self.subTest(review=review), self.assertRaisesRegex(policy.PolicyError, "not a draft needs"):
                policy.check_body(pr)
        for review in [f"## Independent review\n\nCodex, clean: [the review]({link}).\n",
                       f"## Independent review\n\n### Findings\n\nnone; <{link}>\n",
                       f"## Independent review\n\n- verdict: clean\n- comment: {link}\n",
                       f"## Independent review\n\n\\`[review]({link})\\`\n",
                       f"## Independent review\n\n`code` and {link}\n",
                       f"## Independent review\n\nClean: [review].\n\n[review]: {link}\n",
                       f"## Independent review\n\nClean: [the comment][r].\n\n[R]:\n  {link}\n"]:
            pr["body"] = body_of(1, "None", "None", review)
            with self.subTest(review=review):
                self.assertEqual(policy.check_body(pr), 1)
        pr.pop("draft")
        with self.subTest(draft="absent"):
            pr["body"] = body_of(0, review=None)
            with self.assertRaisesRegex(policy.PolicyError, "Independent review"):
                policy.check_body(pr)

    def test_the_review_link_names_a_comment_or_a_review_of_this_pull_request(self):
        pr = pull_request(head="feature")
        pr["user"], pr["draft"] = {"type": "User"}, False
        footer = "\n🤖 Generated with [Claude Code](https://claude.com/claude-code)\n"
        for review in ["## Independent review\n\nCodex, clean: https://github.com/example/scarab/pull/8#issuecomment-7076\n",
                       "## Independent review\n\n[the review](https://github.com/example/scarab/pull/8#pullrequestreview-9).\n",
                       "## Independent review\n\n<https://github.com/Example/Scarab/pull/8#issuecomment-1>\n",
                       "## Independent review\n\nClean: [review].\n\n[review]: https://github.com/example/scarab/pull/8#issuecomment-1\n",
                       REVIEWED + footer]:
            pr["body"] = body_of(1, "None", "None", review)
            with self.subTest(review=review):
                self.assertEqual(policy.check_body(pr), 1)
        for review in ["## Independent review\n\nPending.\n" + footer,
                       "## Independent review\n\nPending.\n",
                       "## Independent review\n\nhttps://github.com/example/scarab/pull/8\n",
                       "## Independent review\n\nhttps://github.com/example/scarab/pull/80#issuecomment-1\n",
                       "## Independent review\n\nhttps://github.com/example/scarab/pull/7#issuecomment-1\n",
                       "## Independent review\n\nhttps://github.com/example/scarab/issues/8#issuecomment-1\n",
                       "## Independent review\n\nhttps://github.com/fork/scarab/pull/8#issuecomment-1\n",
                       "## Independent review\n\nhttps://github.com/example/scarab/pull/8#issuecomment-1x\n",
                       "## Independent review\n\nhttps://example.org/github.com/example/scarab/pull/8#issuecomment-1\n",
                       "## Independent review\n\n[review]: https://github.com/example/scarab/pull/8#issuecomment-1\n",
                       "## Independent review\n\nSee https://github.com/IntersectMBO/ouroboros-consensus/blob/82ecba329/A.hs#L343\n"]:
            pr["body"] = body_of(1, "None", "None", review)
            with self.subTest(review=review), self.assertRaisesRegex(policy.PolicyError, "a comment or a review of this "
                                                                     "pull request"):
                policy.check_body(pr)
        pr["body"] = body_of(1, "None", "None")
        for broken in [{"number": None}, {"base": {"ref": "main", "repo": {"id": 42}}}]:
            with self.subTest(broken=broken), self.assertRaisesRegex(policy.PolicyError, "Independent review"):
                policy.check_body(dict(pr, **broken))

    def test_a_review_written_in_the_section_passes_without_a_link(self):
        pr = pull_request(head="feature")
        pr["user"], pr["draft"] = {"type": "User"}, False
        footer = "\n🤖 Generated with [Claude Code](https://claude.com/claude-code)\n"
        inline = ("## Independent review\n\nCodex (read-only), two rounds. Round 1 found a missing bound on the "
                  "queue and a stale comment; both are fixed in the second commit. Round 2 at the final head found "
                  "no P0 to P3 findings and confirmed the bound holds on every path.\n")
        for review in [inline, inline + footer]:
            pr["body"] = body_of(1, "None", "None", review)
            with self.subTest(review=review):
                self.assertEqual(policy.check_body(pr), 1)
        short = "## Independent review\n\nCodex: clean, nothing found at the final head.\n"
        hidden = ["## Independent review\n\nPending.\n\n" + "".join(f"[label {i} words here]: https://example.org/{i}\n"
                                                            for i in range(10)),
                  "## Independent review\n\nPending. <code>" + "word " * 30 + "</code>\n",
                  "## Independent review\n\nPending.\n<pre>\n" + "word " * 30 + "\n</pre>\n",
                  "## Independent review\n\nPending. " + " ".join(f"https://example.org/a/b/c/{i}" for i in range(30)) + "\n"]
        hidden += ["## Independent review\n\nPending.\n\n" + "".join(f"[label {i} words here]: <https://example.org/{i}>\n"
                                                             for i in range(10)),
                   "## Independent review\n\nPending. <code>https://github.com/example/scarab/pull/8#issuecomment-1</code>\n"]
        for review in [short, short + footer, "## Independent review\n\n`" + "word " * 30 + "`\n" + footer] + hidden:
            pr["body"] = body_of(1, "None", "None", review)
            with self.subTest(review=review), self.assertRaisesRegex(policy.PolicyError, "Independent review"):
                policy.check_body(pr)

    def test_the_review_link_is_read_by_its_destination_never_its_visible_text(self):
        pr = pull_request(head="feature")
        pr["user"], pr["draft"] = {"type": "User"}, False
        this, other = ("https://github.com/example/scarab/pull/8#issuecomment-1",
                       "https://github.com/example/scarab/pull/9#issuecomment-1")
        for review in [f"## Independent review\n\n[{this}]({other})\n",
                       f"## Independent review\n\n[{this}](<{other}>)\n",
                       f"## Independent review\n\n[{this}]({other} \"the review\")\n",
                       f"## Independent review\n\n[see [{this}]]({other})\n",
                       f"## Independent review\n\n[{this}][r]\n\n[r]: {other}\n",
                       f"## Independent review\n\n![{this}]({this})\n"]:
            pr["body"] = body_of(1, "None", "None", review)
            with self.subTest(review=review), self.assertRaisesRegex(policy.PolicyError, "a comment or a review of this "
                                                                     "pull request"):
                policy.check_body(pr)
        for review in [f"## Independent review\n\n[{other}]({this})\n",
                       f"## Independent review\n\n[the review](<{this}>)\n",
                       f"## Independent review\n\n[{other}][r]\n\n[r]: {this}\n"]:
            pr["body"] = body_of(1, "None", "None", review)
            with self.subTest(review=review):
                self.assertEqual(policy.check_body(pr), 1)

    def test_reference_definitions_are_read_from_the_whole_body_and_only_used_links_count(self):
        pr = pull_request(head="feature")
        pr["user"], pr["draft"] = {"type": "User"}, False
        this = "https://github.com/example/scarab/pull/8#issuecomment-1"
        later = "\n## Evidence and docs\n\n- [x] tests\n\n"
        for review, rest in [("Clean: [the review][r].", f"[r]: {this}"),
                             ("Clean: [the review][r].", f"[r]: <{this}>"),
                             ("Clean: [Review].", f"[review]:\n  {this}"),
                             ("Clean: [the review][R  1].", f"[r 1]: {this}")]:
            pr["body"] = body_of(1, "None", "None", f"## Independent review\n\n{review}\n") + later + rest + "\n"
            with self.subTest(review=review):
                self.assertEqual(policy.check_body(pr), 1)
        for review, rest in [("Pending.", f"[r]: {this}"),
                             ("Clean: [the review][r].", f"```\n[r]: {this}\n```"),
                             ("Clean: [the review][r].", f"<!--\n[r]: {this}\n-->"),
                             ("Clean: [the review][s].", f"[r]: {this}"),
                             ("Clean: [the review][r].",
                              "[r]: https://github.com/example/scarab/pull/9#issuecomment-1\n" f"[r]: {this}")]:
            pr["body"] = body_of(1, "None", "None", f"## Independent review\n\n{review}\n") + later + rest + "\n"
            with self.subTest(review=review, rest=rest), self.assertRaisesRegex(policy.PolicyError, "Independent review"):
                policy.check_body(pr)
        pr["body"] = body_of(1, "None", "None", "## Independent review\n\nPending.\n") + later + f"Done: [r].\n\n[r]: {this}\n"
        with self.assertRaisesRegex(policy.PolicyError, "Independent review"):
            policy.check_body(pr)

    def test_a_bot_and_a_promotion_need_no_review_section(self):
        pr = pull_request()
        pr["body"], pr["user"] = "", {"type": "User"}
        self.assertIsNone(policy.check_body(pr))
        pr = pull_request(head="feature")
        pr["body"], pr["user"] = "", {"type": "Bot"}
        self.assertIsNone(policy.check_body(pr))

    def test_a_branch_named_dev_in_a_fork_gets_the_body_checks(self):
        fork = pull_request(source_id=900)
        fork["body"], fork["user"] = "", {"type": "User"}
        with self.assertRaisesRegex(policy.PolicyError, "state the level"):
            policy.check_body(fork)
        fork["body"] = body_of(1, "None", "None", None)
        with self.assertRaisesRegex(policy.PolicyError, "Independent review"):
            policy.check_body(fork)
        renamed = pull_request()
        renamed["body"], renamed["user"] = "", {"type": "User"}
        renamed["head"]["repo"] = {"id": 42, "full_name": "example/renamed"}
        with self.assertRaisesRegex(policy.PolicyError, "state the level"):
            policy.check_body(renamed)

    def test_the_promotion_controller_path_does_not_read_the_body(self):
        pr = pull_request()
        pr["body"] = ""
        self.assertEqual(policy.evaluate(pr, "example/scarab", 42, "dev-only-main")["head"], PROMOTION)


AUTHOR, MAINTAINER = 1, 2
URL = "https://github.com/example/scarab/pull/8"
INLINE = ("Codex (read-only), two rounds. Round 1 found a missing bound on the queue and a stale comment; both are "
          "fixed in the second commit. Round 2 at the final head found no findings and confirmed the bound holds.\n")


def comment(number, body, user=AUTHOR, user_type="User"):
    return {"id": number, "body": body, "user": {"id": user, "type": user_type}}


def review_of(number, body="", user=MAINTAINER, state="APPROVED", user_type="User", commit="a" * 40):
    return {"id": number, "state": state, "body": body, "commit_id": commit, "user": {"id": user, "type": user_type}}


REVIEW_BASE = "e" * 40


def stamp(effort, model=None, head="a" * 40, scope="full", start=REVIEW_BASE):
    fields = {"model": model or policy.codex_review.MODEL, "effort": effort, "level": 1}
    fields.update({k: v for k, v in (("head", head), ("from", start), ("scope", scope)) if v is not None})
    return policy.codex_review.stamp(fields)


def stamped(effort, model=None, text="No findings; checked the diff.", head="a" * 40, scope="full", start=REVIEW_BASE):
    return stamp(effort, model, head, scope, start) + "\n" + text


class StampTests(unittest.TestCase):
    """From the cutoff the review is posted on the pull request, never in its description, and covers its final head:
    a chain of the author's Codex stamps at the floor down to a review of the whole diff from the merge base, or a
    person's review of the final head."""

    HEAD, EARLIER, OTHER = "a" * 40, "c" * 40, "d" * 40

    def pr(self, level, section=None, created=AFTER_CUTOFF, draft=False):
        pr = pull_request(head="feature", created=created)
        pr["user"], pr["draft"] = {"login": "author", "id": AUTHOR, "type": "User"}, draft
        pr["body"] = body_of(level, "None", "None", None if section is None else "## Independent review\n\n" + section)
        return pr

    def check(self, level, comments=(), reviews=(), files=None, created=AFTER_CUTOFF, evidence=True, section=None,
              merge_base=REVIEW_BASE):
        files = files if files is not None else (["docs/running.md"] if level == 0 else ["scripts/x.py"])
        return policy.check_body(self.pr(level, section, created), list(files),
                                 (list(comments), list(reviews)) if evidence else None, merge_base)

    def linked(self, *links):
        return "Clean: " + ", ".join(URL + link for link in links) + "\n"

    def test_a_pull_request_created_before_the_cutoff_keeps_the_rule_of_a_link_or_a_review_written_there(self):
        self.assertEqual(self.check(1, [comment(11, "Looks fine.")], created=BEFORE_CUTOFF,
                                    section=self.linked("#issuecomment-11")), 1)
        self.assertEqual(self.check(1, created=BEFORE_CUTOFF, evidence=False, section=INLINE), 1)
        self.assertEqual(self.check(1, created=BEFORE_CUTOFF, evidence=False,
                                    section=self.linked("#issuecomment-11")), 1)
        with self.assertRaisesRegex(policy.PolicyError, "or holds that review written in the section"):
            self.check(1, created=BEFORE_CUTOFF, evidence=False, section="Pending.\n")

    def test_the_cutoff_is_the_creation_time_and_an_unreadable_time_is_held_to_the_stamp(self):
        for created, required in [(BEFORE_CUTOFF, False), (AFTER_CUTOFF, True), ("2027-01-01T00:00:00Z", True),
                                  (None, True), ("", True), ("2026-12-01", True), ("2026-12-01T00:00:00+00:00", True),
                                  (1764806400, True), ("2026-02-31T00:00:00Z", True), ("2026-11-30T24:00:00Z", True),
                                  ("199\uff19-01-01T00:00:00Z", True)]:
            with self.subTest(created=created):
                self.assertEqual(policy.stamp_required({"created_at": created}), required)
                self.assertEqual(policy.posted_review_required({"created_at": created}), required)
        self.assertEqual(policy.STAMP_CUTOFF, "2026-12-04T00:00:00Z")

    def test_from_the_cutoff_a_review_section_in_the_description_fails_whatever_it_holds(self):
        for section in [INLINE, self.linked("#issuecomment-11"), "Pending.\n", stamp("high") + "\n" + INLINE]:
            with self.subTest(section=section), self.assertRaisesRegex(
                    policy.PolicyError, "never written or linked in its description"):
                self.check(1, [comment(11, stamped("high"))], section=section)

    def test_a_stamped_comment_on_the_final_head_at_or_above_the_floor_passes(self):
        for level, effort in [(0, "medium"), (1, "high"), (2, "xhigh"), (3, "xhigh"), (4, "max")]:
            with self.subTest(level=level, effort=effort):
                self.assertEqual(self.check(level, [comment(11, stamped(effort))]), level)

    def test_a_stamp_below_the_floor_or_on_a_model_not_accepted_covers_nothing(self):
        for level, effort, model, message in [(1, "medium", None, "below high"), (3, "high", None, "below xhigh"),
                                              (0, "low", None, "below medium"),
                                              (1, "high", "gpt-daybreak-blue-latest", "not on an accepted model"),
                                              (1, "bogus", None, "unknown")]:
            with self.subTest(level=level, effort=effort, model=model), \
                    self.assertRaisesRegex(policy.PolicyError, "no review covers.*the comment 11: .*" + message):
                self.check(level, [comment(11, stamped(effort, model))])

    def test_every_model_on_the_list_is_accepted(self):
        with mock.patch.object(policy.codex_review, "MODELS", ("gpt-next", policy.codex_review.MODEL)):
            for model in ["gpt-next", policy.codex_review.MODEL]:
                with self.subTest(model=model):
                    self.assertEqual(self.check(1, [comment(11, stamped("high", model))]), 1)

    def test_a_design_document_or_adr_raises_a_level_zero_floor_to_high(self):
        for files in [["docs/design/leios.md"], ["docs/notes.md", "docs/adr/0002-old.md"]]:
            with self.subTest(files=files):
                with self.assertRaisesRegex(policy.PolicyError, "below high"):
                    self.check(0, [comment(11, stamped("medium"))], files=files)
                self.assertEqual(self.check(0, [comment(11, stamped("high"))], files=files), 0)

    def test_a_review_must_cover_the_final_head_named_in_full(self):
        # #1666 passed with its last commits unreviewed: a review of an earlier head no longer counts.
        with self.assertRaisesRegex(policy.PolicyError, "no review covers the final head aaaaaaaaa"):
            self.check(1, [comment(11, stamped("high", head=self.EARLIER))])
        for fields in [dict(head=self.HEAD[:9]), dict(head=self.HEAD + "0"), dict(scope=None),
                       dict(scope="partial"), dict(start=None), dict(start=REVIEW_BASE[:12])]:
            body = stamped("high", **fields).replace(" scope=None", "").replace(" from=None", "")
            with self.subTest(fields=fields), self.assertRaisesRegex(
                    policy.PolicyError, "no review covers.*the comment 11: the stamp needs scope"):
                self.check(1, [comment(11, body)])

    def test_a_review_of_the_whole_diff_starts_at_the_merge_base(self):
        # A review of a narrower range, from a wrong --pr-base or before a retarget, is not a review of the whole diff.
        with self.assertRaisesRegex(policy.PolicyError, "reviews the whole diff from ddddddddd, not from the merge base"):
            self.check(1, [comment(11, stamped("high", start=self.OTHER))])
        with self.assertRaisesRegex(policy.PolicyError, "merge base of the pull request was not read"):
            self.check(1, [comment(11, stamped("high"))], merge_base=None)

    def test_a_review_of_the_fix_commits_chains_down_to_a_review_of_the_whole_diff(self):
        full = comment(11, stamped("high", head=self.EARLIER))
        fixes = comment(12, stamped("high", head=self.HEAD, scope="fixes", start=self.EARLIER))
        self.assertEqual(self.check(1, [full, fixes]), 1)
        self.assertEqual(self.check(1, [fixes, full]), 1)
        # A fix review whose start no review covers leaves the commits before it unreviewed (a rebase among them).
        gap = comment(12, stamped("high", head=self.HEAD, scope="fixes", start=self.OTHER))
        with self.assertRaisesRegex(policy.PolicyError, "no review covers the final head"):
            self.check(1, [full, gap])
        # Every stamp of the chain meets the floor; a stamp off the chain is not judged.
        low_full = comment(11, stamped("medium", head=self.EARLIER))
        with self.assertRaisesRegex(policy.PolicyError, "no review covers.*the comment 11: .*below high"):
            self.check(1, [low_full, fixes])
        self.assertEqual(self.check(1, [comment(10, stamped("low", head=self.OTHER)), full, fixes]), 1)
        middle = comment(13, stamped("high", head=self.OTHER, scope="fixes", start=self.EARLIER))
        last = comment(14, stamped("high", head=self.HEAD, scope="fixes", start=self.OTHER))
        self.assertEqual(self.check(1, [full, middle, last]), 1)
        loop = comment(15, stamped("high", head=self.HEAD, scope="fixes", start=self.HEAD))
        with self.assertRaisesRegex(policy.PolicyError, "no review covers"):
            self.check(1, [loop])

    def test_an_amended_tip_or_a_moved_merge_base_needs_a_review_of_the_whole_diff(self):
        # The reviewed tip B is amended to B': codex_review.py's --base B resolves to the common ancestor A, which no
        # review names, so the chain breaks; a review of the whole diff from the merge base covers B'.
        full_b = comment(11, stamped("high", head=self.EARLIER))
        fixes_from_a = comment(12, stamped("high", head=self.HEAD, scope="fixes", start=self.OTHER))
        with self.assertRaisesRegex(policy.PolicyError, "no review covers the final head"):
            self.check(1, [full_b, fixes_from_a])
        self.assertEqual(self.check(1, [full_b, fixes_from_a, comment(13, stamped("high"))]), 1)
        # The target merged into the branch moves the merge base: the full review's root no longer matches.
        fixes_from_b = comment(12, stamped("high", head=self.HEAD, scope="fixes", start=self.EARLIER))
        with self.assertRaisesRegex(policy.PolicyError, "not from the merge base"):
            self.check(1, [full_b, fixes_from_b], merge_base="f" * 40)
        self.assertEqual(self.check(1, [full_b, fixes_from_b, comment(13, stamped("high", start="f" * 40))],
                                    merge_base="f" * 40), 1)
        # Unless the commits from the new merge base are the reviewed ones with only the base changed: then the
        # review carries over (scripts/patch_series.py reads the series; test_patch_series.py runs it on real git).
        pr = self.pr(1, None, AFTER_CUTOFF)
        same, other = ["1" * 64, "2" * 64], ["1" * 64, "3" * 64]
        evidence = ([full_b, fixes_from_b], [])
        self.assertEqual(policy.carry_ranges(pr, ["scripts/x.py"], evidence, "f" * 40),
                         sorted([(REVIEW_BASE, self.EARLIER), (REVIEW_BASE, self.HEAD), ("f" * 40, self.EARLIER),
                                 ("f" * 40, self.HEAD)]))
        # the carried commit may be one the head's chain reaches: the rebased B, with a review of fixes after it
        self.assertEqual(policy.check_body(pr, ["scripts/x.py"], evidence, "f" * 40,
                                           {(REVIEW_BASE, self.EARLIER): same, ("f" * 40, self.EARLIER): same}), 1)
        self.assertEqual(policy.check_body(pr, ["scripts/x.py"], evidence, "f" * 40,
                                           {(REVIEW_BASE, self.HEAD): same, ("f" * 40, self.HEAD): same}), 1)
        with self.assertRaisesRegex(policy.PolicyError, "does not carry over"):
            policy.check_body(pr, ["scripts/x.py"], evidence, "f" * 40,
                              {(REVIEW_BASE, self.HEAD): same, ("f" * 40, self.HEAD): other})

    def test_any_valid_chain_passes_whatever_else_is_posted(self):
        # A below-floor or narrower duplicate at the same head, a cycle, or a malformed stamp does not hide a valid one.
        good = comment(12, stamped("high"))
        for noise in [review_of(21, stamped("medium"), AUTHOR, "COMMENTED"),
                      comment(13, stamped("high", start=self.OTHER)),
                      comment(14, stamped("high", scope="fixes", start=self.HEAD)),
                      comment(15, stamp("high")), comment(16, stamp("high").replace(" effort=high", "") + "\nx")]:
            with self.subTest(noise=noise):
                reviews = [noise] if "state" in noise else []
                comments = [] if reviews else [noise]
                self.assertEqual(self.check(1, comments + [good], reviews), 1)
                self.assertEqual(self.check(1, [good] + comments, reviews), 1)

    def test_only_the_authors_stamps_count(self):
        for user, user_type in [(MAINTAINER, "User"), (3, "Bot")]:
            with self.subTest(user=user), self.assertRaisesRegex(policy.PolicyError, "no review covers"):
                self.check(1, [comment(11, stamped("high"), user=user, user_type=user_type)])
        # Another account's malformed stamp neither counts nor vetoes the author's chain.
        self.assertEqual(self.check(1, [comment(11, stamp("high"), user=MAINTAINER), comment(12, stamped("high"))]), 1)

    def test_the_stamp_may_start_a_submitted_review_by_the_author(self):
        # A workspace fork of a security advisory takes no issue comments: a review by the author is the vehicle.
        for state in ["COMMENTED", "APPROVED", "CHANGES_REQUESTED"]:
            with self.subTest(state=state):
                self.assertEqual(self.check(1, reviews=[review_of(21, stamped("high"), AUTHOR, state)]), 1)
        with self.assertRaisesRegex(policy.PolicyError, "the review 21: .*below high"):
            self.check(1, reviews=[review_of(21, stamped("medium"), AUTHOR)])
        for state in ["PENDING", "DISMISSED", None]:
            with self.subTest(state=state), self.assertRaisesRegex(policy.PolicyError, "no review covers"):
                self.check(1, reviews=[review_of(21, stamped("high"), AUTHOR, state)])

    def test_a_persons_review_counts_only_on_the_final_head(self):
        for state in ["APPROVED", "CHANGES_REQUESTED", "COMMENTED"]:
            with self.subTest(state=state):
                self.assertEqual(self.check(1, reviews=[review_of(21, "Fine.", state=state)]), 1)
        # A maintainer's review of commit A does not survive a push of commit B.
        with self.assertRaisesRegex(policy.PolicyError, "no review covers"):
            self.check(1, reviews=[review_of(21, "Fine.", commit=self.EARLIER)])
        for review in [review_of(21, user=AUTHOR), review_of(21, user_type="Bot"), review_of(21, state="PENDING"),
                       review_of(21, state="DISMISSED"), review_of(21, user="2"), {"id": 21, "state": "APPROVED"}]:
            with self.subTest(review=review), self.assertRaisesRegex(policy.PolicyError, "no review covers"):
                self.check(1, reviews=[review])
        with self.assertRaisesRegex(policy.PolicyError, "no review covers"):
            self.check(1, [comment(11, "Approved.", user=MAINTAINER)])

    def test_the_stamp_is_the_first_line_with_a_review_after_it(self):
        for body in ["Dispositions.\n\n> " + stamped("high"), "\n" + stamped("high"), "    " + stamped("high")]:
            with self.subTest(body=body), self.assertRaisesRegex(policy.PolicyError, "no review covers"):
                self.check(1, [comment(11, body)])
        for body, message in [(stamp("high"), "has no review after"),
                              (stamp("high") + "\n<!-- only hidden text -->\n", "has no review after"),
                              (stamp("high") + "\n<!-- left open\nto the end\n", "has no review after"),
                              (stamp("high") + "\n" + policy.codex_review.ATTRIBUTION + "`x`.\n", "has no review after"),
                              (stamp("high").replace(" effort=high", "") + "\nx", "lacks effort")]:
            with self.subTest(body=body), self.assertRaisesRegex(policy.PolicyError, "the comment 11: the stamp " + message):
                self.check(1, [comment(11, body)])

    def test_without_the_comments_and_reviews_the_check_fails_and_a_draft_needs_none(self):
        with self.assertRaisesRegex(policy.PolicyError, "were not read"):
            self.check(1, evidence=False)
        pr = self.pr(1, "Pending.", draft=True)
        self.assertEqual(policy.check_body(pr, ["scripts/x.py"]), 1)

    def test_the_command_line_reads_the_comments_and_reviews(self):
        script = Path(__file__).resolve().parents[1] / "pr_policy.py"
        with tempfile.TemporaryDirectory() as tmp:
            def write(name, text):
                (Path(tmp) / name).write_text(text, encoding="utf-8")
                return str(Path(tmp) / name)
            pr = self.pr(1)
            pr["title"], pr["changed_files"] = "fix(node): repair", 1
            argv = [sys.executable, str(script), "--event", write("event.json", json.dumps(
                {"repository": {"id": 42}, "pull_request": pr})), "--repository", "example/scarab",
                    "--repository-id", "42", "--files-nul", write("files.nul", "scripts/x.py\0"),
                    "--merge-base", write("merge-base.txt", REVIEW_BASE + "\n"), "--head-tree", str(TREE)]
            def run(comments, reviews="", *extra):
                return subprocess.run(argv + ["--comments", write("comments.jsonl", comments),
                                              "--reviews", write("reviews.jsonl", reviews), *extra],
                                      capture_output=True, text=True, env={})
            good = run(json.dumps(comment(11, stamped("high"))) + "\n")
            self.assertEqual(good.returncode, 0, good.stderr)
            self.assertEqual(json.loads(good.stdout)["level"], 1)
            low = run(json.dumps(comment(11, stamped("medium"))) + "\n")
            self.assertNotEqual(low.returncode, 0)
            self.assertIn("below high", low.stderr)
            broken = run("not json\n")
            self.assertNotEqual(broken.returncode, 0)
            self.assertIn("the review evidence in comments.jsonl: line 1", broken.stderr)
            missing = subprocess.run(argv, capture_output=True, text=True, env={})
            self.assertNotEqual(missing.returncode, 0)
            self.assertIn("were not read", missing.stderr)

    # Pages of the API's answers, as GitHub sends them: more fields than the policy reads, a body over several lines.
    COMMENT_PAGES = [[{"id": 11, "body": "Thanks.\r\nMore below.", "html_url": "u", "user": {"login": "a", "id": 1,
                                                                                         "type": "User"}},
                      {"id": 12, "body": stamped("high"), "user": {"login": "a", "id": 1, "type": "User"}}],
                     [{"id": 13, "body": "late", "user": {"login": "bot", "id": 3, "type": "Bot"}}]]
    REVIEW_PAGES = [[{"id": 21, "state": "APPROVED", "body": "", "commit_id": "a" * 40, "submitted_at": "t",
                      "user": {"login": "m", "id": 2, "type": "User"}}],
                    [{"id": 22, "state": "COMMENTED", "body": stamped("high"), "commit_id": "a" * 40,
                      "user": {"login": "a", "id": 1, "type": "User"}}]]

    def evidence_step(self, tmp, number="8", fail=""):
        import check_ci_parity
        steps = check_ci_parity.read_yaml(WORKFLOW.read_text(encoding="utf-8"))["jobs"]["metadata"]["steps"]
        step = next(s for s in steps if s.get("name") == "Read the comments and reviews")
        bin_dir, pages = Path(tmp) / "bin", Path(tmp) / "pages"
        bin_dir.mkdir(exist_ok=True)
        pages.mkdir(exist_ok=True)
        for kind, answers in [("comments", self.COMMENT_PAGES), ("reviews", self.REVIEW_PAGES)]:
            for i, page in enumerate(answers):
                (pages / f"{kind}.{i}.json").write_text(json.dumps(page), encoding="utf-8")
        log = Path(tmp) / "calls.log"
        # A stand-in for `gh api --paginate --jq`: the step's own filter, applied to each page with jq.
        (bin_dir / "gh").write_text(
            "#!/bin/bash\n" f'echo "gh $*" >> "{log}"\n'
            'args=("$@"); filter=""\n'
            'for i in "${!args[@]}"; do [ "${args[$i]}" = --jq ] && filter="${args[$((i+1))]}"; done\n'
            'case "$*" in\n'
            f'  *issues/*/comments*) [ "{fail}" = comments ] && exit 1; kind=comments;;\n'
            f'  *pulls/*/reviews*) [ "{fail}" = reviews ] && exit 1; kind=reviews;;\n'
            "  *) exit 1;;\nesac\n"
            f'for page in "{pages}/$kind".*.json; do "{shutil.which("jq")}" -c "$filter" "$page" || exit 1; done\n',
            encoding="utf-8")
        (bin_dir / "gh").chmod(0o755)
        env = {"PATH": f"{bin_dir}:/usr/bin:/bin", "RUNNER_TEMP": tmp, "GITHUB_REPOSITORY": "example/scarab",
               "GH_TOKEN": "token", "PR_NUMBER": number}
        run = subprocess.run(["bash", "-e", "-c", step["run"]], capture_output=True, text=True, env=env)
        return step, run, (log.read_text(encoding="utf-8") if log.exists() else "")

    @unittest.skipUnless(shutil.which("jq"), "jq applies the step's filter")
    def test_the_workflow_reads_the_comments_and_reviews_with_their_bodies_and_passes_them(self):
        with tempfile.TemporaryDirectory() as tmp:
            step, run, calls = self.evidence_step(tmp)
            self.assertEqual(run.returncode, 0, run.stderr)
            self.assertEqual(step["env"]["PR_NUMBER"], "${{ github.event.pull_request.number }}")
            self.assertNotIn("${{", step["run"])
            self.assertIn("gh api --paginate repos/example/scarab/issues/8/comments", calls)
            self.assertIn("gh api --paginate repos/example/scarab/pulls/8/reviews", calls)
            comments = policy.review_evidence(Path(tmp) / "comments.jsonl")
            reviews = policy.review_evidence(Path(tmp) / "reviews.jsonl")
            self.assertEqual(comments, [{"id": 11, "body": "Thanks.\r\nMore below.", "user": {"id": 1, "type": "User"}},
                                        {"id": 12, "body": stamped("high"), "user": {"id": 1, "type": "User"}},
                                        {"id": 13, "body": "late", "user": {"id": 3, "type": "Bot"}}])
            self.assertEqual(reviews, [{"id": 21, "state": "APPROVED", "body": "", "commit_id": "a" * 40,
                                        "user": {"id": 2, "type": "User"}},
                                       {"id": 22, "state": "COMMENTED", "body": stamped("high"), "commit_id": "a" * 40,
                                        "user": {"id": 1, "type": "User"}}])
            self.assertEqual(policy.check_body(self.pr(1), ["scripts/x.py"], (comments, reviews), REVIEW_BASE), 1)
            self.assertEqual(policy.check_body(self.pr(1), ["scripts/x.py"], (comments[:1], reviews), REVIEW_BASE), 1)
            self.assertEqual(policy.check_body(self.pr(1), ["scripts/x.py"], (comments[:1], reviews[1:]),
                                               REVIEW_BASE), 1)
        for number, fail in [("8", "comments"), ("8", "reviews"), ("8; true", ""), ("", "")]:
            with self.subTest(number=number, fail=fail), tempfile.TemporaryDirectory() as tmp:
                _, run, _ = self.evidence_step(tmp, number, fail)
                self.assertNotEqual(run.returncode, 0)
        import check_ci_parity
        steps = check_ci_parity.read_yaml(WORKFLOW.read_text(encoding="utf-8"))["jobs"]["metadata"]["steps"]
        validate = next(s for s in steps if s.get("name") == "Validate event metadata")
        self.assertIn('--comments "$RUNNER_TEMP/comments.jsonl"', validate["run"])
        self.assertIn('--reviews "$RUNNER_TEMP/reviews.jsonl"', validate["run"])
        self.assertIn('--merge-base "$RUNNER_TEMP/merge-base.txt"', validate["run"])
        paths = next(s for s in steps if s.get("name") == "Read the changed paths")
        self.assertIn('printf \'%s\\n\' "$base" > "$RUNNER_TEMP/merge-base.txt"', paths["run"])


NOW = datetime(2026, 11, 14, 12, 0, tzinfo=timezone.utc)
STORAGE_TITLE = "fix(storage)!: storage format V10 drops the bootstrap sidecar fields"
STORAGE_FILES = [fmt.MANIFEST, "storage/src/main/scala/xyz/kd5ujc/scarab/storage/SnapshotSidecar.scala",
                 "node/src/test/scala/xyz/kd5ujc/scarab/storage/CodecSuite.scala",
                 "fixtures/snapshot-v10/preview-4320.bin", "docs/storage-migrations.md", "changes/994-sidecar.md"]
RECORD = ("## Storage format change\n\n"
          "- Question: May I change the storage format? The V10 sidecar drops the bootstrap fields; V8 stores are\n"
          "  unaffected; V9 and V10 files are refused; the alternative keeps the fields unused.\n"
          "- Asked at: `2026-11-14T09:30:00Z`\n"
          "- Decision: approved, the V10 sidecar is edited in place\n"
          "- **Decided at:** 2026-11-14T09:41:07Z\n")


class StorageFormatTests(unittest.TestCase):
    def pr(self, title=STORAGE_TITLE, body=None, user_type="User", head="feature"):
        pr = pull_request(head=head)
        pr["title"], pr["body"], pr["user"] = title, body_of(3, "None", "None") + RECORD if body is None else body, \
            {"type": user_type}
        return pr

    def check(self, pr, files=STORAGE_FILES):
        return policy.check_storage_format(pr, files, NOW)

    def test_ordinary_storage_paths_require_agreement_of_the_events_at_the_cli(self):
        pr = self.pr(head="format-change")
        path = ".gitleaks.toml"
        pr.update(changed_files=2, draft=True)
        event = {"repository": {"id": 42}, "pull_request": pr}
        # A synthetic entry works both before the scoped guard lands and after its temporary W49 entry is removed.
        with tempfile.TemporaryDirectory() as tmp, mock.patch.dict(fmt.ONE_OFF_PATHS, {8: (path,)}, clear=True), \
                mock.patch.object(fmt, "ONE_OFF_REFS", {8: (42, "example/scarab", "format-change", "main")}, create=True):
            selected, runner, files = (Path(tmp) / f for f in ("selected.json", "runner.json", "files.nul"))
            selected.write_text(json.dumps(event), encoding="utf-8")
            files.write_bytes(b"\0".join(f.encode() for f in (fmt.MANIFEST, path)) + b"\0")
            argv = ["pr_policy.py", "--event", str(selected), "--repository", "example/scarab", "--repository-id",
                    "42", "--mode", "transition", "--files-nul", str(files), "--head-tree", str(TREE)]
            with mock.patch.object(sys, "argv", argv), mock.patch.dict("os.environ", {"GITHUB_EVENT_PATH": str(runner)}):
                runner.write_text(json.dumps(event), encoding="utf-8")
                with redirect_stdout(StringIO()) as output:
                    policy.main()
                self.assertTrue(json.loads(output.getvalue())["storageFormatChange"])
                adjacent = dict(event, pull_request=dict(pr, number=9))
                for selected_event, runner_event in [(event, adjacent), (adjacent, event)]:
                    with self.subTest(selected=selected_event["pull_request"]["number"]):
                        selected.write_text(json.dumps(selected_event), encoding="utf-8")
                        runner.write_text(json.dumps(runner_event), encoding="utf-8")
                        with self.assertRaisesRegex(policy.PolicyError, "gitleaks"):
                            policy.main()

    def test_queued_storage_paths_are_checked_with_the_constituent_pr(self):
        approved = self.pr(head="feat/1573-w49")
        approved["number"] = 1721
        adjacent = dict(approved, number=1722)
        files = [fmt.MANIFEST, ".gitleaks.toml"]
        with mock.patch.object(policy, "outside_format_change", side_effect=[[], [files[1]]]) as check:
            self.assertTrue(policy.check_storage_format(approved, files, NOW, queued=True))
            with self.assertRaisesRegex(policy.PolicyError, "gitleaks"):
                policy.check_storage_format(adjacent, files, NOW, queued=True)
            self.assertEqual(check.call_args_list, [mock.call(files, pull_request=approved),
                                                    mock.call(files, pull_request=adjacent)])

    def test_a_complete_storage_format_change_passes_and_is_at_least_level_three(self):
        self.assertTrue(self.check(self.pr()))
        self.assertEqual(policy.check_body(self.pr(), STORAGE_FILES), 3)
        low = self.pr(body=body_of(2, "None", "None") + RECORD)
        with self.assertRaisesRegex(policy.PolicyError, "level 2 is below 3: the persisted-format register, the "
                                                        "storage format manifest or its guard"):
            policy.check_body(low, STORAGE_FILES)
        with self.assertRaisesRegex(policy.PolicyError, "level 3 or more, not 2"):
            self.check(low)
        with self.assertRaisesRegex(policy.PolicyError, "level 2 is below 3"):
            policy.check_body(low, [fmt.GUARD])

    def test_a_pull_request_that_leaves_the_manifest_and_the_guard_alone_is_not_one(self):
        self.assertFalse(self.check(self.pr(title="feat(node): accept witness", body=""), ["node/src/main/A.scala"]))
        self.assertTrue(self.check(self.pr(), ["scripts/check_storage_format.py"]))

    def test_the_title_is_conventional_storage_scoped_breaking_and_names_the_storage_format(self):
        for title in ["feat(storage)!: storage format V11 for the Leios state",
                      "fix(storage)!: the Storage Format of V10 keeps its binding"]:
            with self.subTest(title=title):
                self.assertTrue(self.check(self.pr(title=title)))
        for title in ["STORAGE FORMAT: V10 drops the bootstrap sidecar fields",
                      "fix(storage): storage format V10 drops the bootstrap sidecar fields",
                      "fix(node)!: storage format V10 drops the bootstrap sidecar fields",
                      "fix(storage)!: V10 drops the bootstrap sidecar fields",
                      "fix(storage)!: storage formats move", "fix(storage)!:"]:
            with self.subTest(title=title), self.assertRaisesRegex(policy.PolicyError, r"\(storage\)!"):
                self.check(self.pr(title=title))

    def test_it_is_a_pull_request_of_its_own(self):
        for extra in ["consensus/src/main/scala/xyz/kd5ujc/scarab/consensus/NodeState.scala", "AGENTS.md",
                      "changes/README.md", "scripts/pr_policy.py"]:
            with self.subTest(extra=extra), self.assertRaisesRegex(policy.PolicyError, "must be its own pull request.*"
                                                                   + re.escape(extra)):
                self.check(self.pr(), STORAGE_FILES + [extra])

    def test_the_body_records_the_question_and_the_decision_with_their_utc_times(self):
        record = policy.approval_record(policy.sections(RECORD)["storage format change"])
        self.assertEqual(record["asked_at"], "2026-11-14T09:30:00Z")
        self.assertEqual(record["decided_at"], "2026-11-14T09:41:07Z")
        self.assertEqual(record["decision"], "approved, the V10 sidecar is edited in place")
        self.assertTrue(record["question"].endswith("the alternative keeps the fields unused."))
        base = body_of(3, "None", "None")
        for body, message in [
            (base, "Storage format change\" section"),
            (base + "<!--\n" + RECORD + "-->", "Storage format change\" section"),
            (base + RECORD.replace("- Decision: approved, the V10 sidecar is edited in place\n", ""), "decision is missing"),
            (base + RECORD.replace("`2026-11-14T09:30:00Z`", "this morning"), "asked_at is not a UTC"),
            (base + RECORD.replace("2026-11-14T09:41:07Z", "2026-11-14T09:00:00Z"), "decided_at is not after asked_at"),
            (base + RECORD.replace("May I change the storage format?", "May I?"), "does not say plainly"),
        ]:
            with self.subTest(message=message), self.assertRaisesRegex(policy.PolicyError, message):
                self.check(self.pr(body=body))

    def test_a_bot_is_checked_and_a_promotion_of_dev_is_not(self):
        with self.assertRaisesRegex(policy.PolicyError, "level 3 or more, not None"):
            self.check(self.pr(body="", user_type="Bot"))
        with self.assertRaisesRegex(policy.PolicyError, 'needs a "## Storage format change" section'):
            self.check(self.pr(body=body_of(3, "None", "None"), user_type="Bot"))
        self.assertFalse(self.check(self.pr(title="chore: promote dev", body="", head=PROMOTION), STORAGE_FILES + ["a"]))

    def test_a_branch_named_dev_in_a_fork_is_not_a_promotion(self):
        fork = self.pr(title="chore: promote dev", body="", head=PROMOTION)
        fork["head"]["repo"] = {"id": 900, "full_name": "fork/scarab"}
        with self.assertRaisesRegex(policy.PolicyError, r"\(storage\)!"):
            self.check(fork, STORAGE_FILES)
        renamed = self.pr(title="chore: promote dev", body="", head=PROMOTION)
        renamed["head"]["repo"] = {"id": 42, "full_name": "example/renamed"}
        self.assertFalse(policy.promotion(renamed))

    def test_the_record_is_read_as_github_renders_it(self):
        base = body_of(3, "None", "None")
        trailing = RECORD + "Evidence: checked the migration.\n### Notes\nmore prose\n"
        record = policy.approval_record(policy.rendered_section(base + trailing, "storage format change"))
        self.assertEqual(record["decided_at"], "2026-11-14T09:41:07Z")
        self.assertTrue(self.check(self.pr(body=base + trailing)))
        quoted = RECORD.replace("- Decision: approved, the V10 sidecar is edited in place\n",
                                "- Decision:\n  > approved, the V10 sidecar\n  > is edited in place\n")
        self.assertEqual(policy.approval_record(policy.rendered_section(quoted, "storage format change"))["decision"],
                         "approved, the V10 sidecar\nis edited in place")
        for hidden in ["```\n" + RECORD + "```\n", "~~~~\n" + RECORD + "~~~~\n"]:
            with self.subTest(hidden=hidden[:4]), self.assertRaisesRegex(policy.PolicyError, "section"):
                self.check(self.pr(body=base + hidden))
        ended = "## Storage format change\n\n# Other\n\n" + RECORD.split("\n\n", 1)[1]
        with self.assertRaisesRegex(policy.PolicyError, "section"):
            self.check(self.pr(body=base + ended))
        record = RECORD.split("\n\n", 1)[1]
        for hidden in ["```text\n```still-code\n" + RECORD + "```\n",
                       "## Storage format change\n\nOther\n=====\n\n" + record,
                       "## Storage format change\n\n" + "".join("    " + line + "\n" for line in record.splitlines()),
                       "## Storage format change\n" + "".join("    " + line + "\n" for line in record.splitlines())]:
            with self.subTest(hidden=hidden[:30]), self.assertRaisesRegex(policy.PolicyError, "section|is missing"):
                self.check(self.pr(body=base + hidden))
        self.assertTrue(self.check(self.pr(body=base + RECORD + "---\n\nmore prose\n")))


WORKFLOW = Path(__file__).resolve().parents[2] / ".github" / "workflows" / "pr-policy.yml"
HEAD, BASE, MERGE_BASE = "a" * 40, "b" * 40, "c" * 40


def paths_step():
    import check_ci_parity
    steps = check_ci_parity.read_yaml(WORKFLOW.read_text(encoding="utf-8"))["jobs"]["metadata"]["steps"]
    return next(step for step in steps if step.get("name") == "Read the changed paths")


class FileListTests(unittest.TestCase):
    """The path checks decide on every changed path, read from git at the event's commits, or the policy fails."""

    def pr(self, changed, head="feature", body=None):
        pr = pull_request(head=head)
        pr["title"], pr["user"] = "fix(node): repair", {"type": "User"}
        pr["body"], pr["changed_files"] = body_of(1, "None", "None") if body is None else body, changed
        return pr

    def test_a_list_shorter_than_the_pull_request_fails(self):
        listed = [f"node/src/main/scala/A{i}.scala" for i in range(3000)]
        with self.assertRaisesRegex(policy.PolicyError, "changes 3001 files, but the policy read 3000 changed paths"):
            policy.check_file_list(self.pr(3001), listed)
        for count in [None, "3000"]:
            with self.subTest(count=count), self.assertRaisesRegex(policy.PolicyError, "changed paths"):
                policy.check_file_list(self.pr(count), listed)

    def test_a_complete_list_passes_and_both_sides_of_a_rename_may_make_it_longer(self):
        listed = [f"node/src/main/scala/A{i}.scala" for i in range(3000)]
        policy.check_file_list(self.pr(3000), listed)
        policy.check_file_list(self.pr(2999), listed)
        policy.check_file_list(self.pr(0), [])

    def test_a_promotion_of_dev_reads_no_path_and_is_not_checked(self):
        policy.check_file_list(self.pr(5000, head=PROMOTION), [])

    def test_the_list_is_read_as_bytes_split_on_nul_so_a_newline_stays_in_its_path(self):
        data = b"docs/a b.md\0" + b"node/x\n" + fmt.MANIFEST.encode() + b"\0README.md\0"
        paths = policy.changed_paths(data)
        self.assertEqual(paths, ["docs/a b.md", "node/x\n" + fmt.MANIFEST, "README.md"])
        # one path that looks like two lines is neither the manifest nor a second path
        self.assertFalse(policy.touches_freeze(paths))
        policy.check_file_list(self.pr(3), paths)
        with self.assertRaisesRegex(policy.PolicyError, "changes 4 files, but the policy read 3"):
            policy.check_file_list(self.pr(4), paths)
        self.assertEqual(policy.changed_paths(b""), [])
        self.assertEqual(policy.changed_paths(b"docs/caf\xe9.md\0"), ["docs/caf\udce9.md"])

    def test_a_renamed_protected_file_keeps_its_level_floor(self):
        # `git diff --no-renames` names the rename's source: the register moved away still sets level 3
        renamed = [policy.PERSISTED_FORMAT, "ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/Formats.scala"]
        self.assertEqual(policy.level_floor(renamed), 3)
        with self.assertRaisesRegex(policy.PolicyError, "level 1 is below 3"):
            policy.check_body(self.pr(1), renamed)
        self.assertEqual(policy.check_body(self.pr(1, body=body_of(3, "None", "None")), renamed), 3)

    def test_the_command_line_refuses_a_short_list_and_checks_a_complete_one(self):
        # A pull request of 3,001 files whose 3,001st is the storage format manifest: a list without it is refused;
        # the complete list makes it a storage format change, which this title is not.
        script = Path(__file__).resolve().parents[1] / "pr_policy.py"
        listed = [f"node/src/main/scala/A{i}.scala" for i in range(3000)]
        with tempfile.TemporaryDirectory() as tmp:
            event = Path(tmp) / "event.json"
            event.write_text(json.dumps({"repository": {"id": 42}, "pull_request": self.pr(3001)}), encoding="utf-8")
            def run(paths):
                files = Path(tmp) / "files.nul"
                files.write_bytes(b"".join(f.encode() + b"\0" for f in paths))
                argv = [sys.executable, str(script), "--event", str(event), "--repository", "example/scarab",
                        "--repository-id", "42", "--files-nul", str(files), "--head-tree", str(TREE)]
                return subprocess.run(argv, capture_output=True, text=True, env={})
            short = run(listed)
            self.assertNotEqual(short.returncode, 0)
            self.assertIn("changes 3001 files, but the policy read 3000 changed paths", short.stderr)
            complete = run(listed + [fmt.MANIFEST])
            self.assertNotEqual(complete.returncode, 0)
            self.assertIn("a storage format change (FMT-1) needs a title", complete.stderr)
            plain = run(listed + ["node/src/main/scala/B.scala"])
            self.assertEqual(plain.returncode, 0, plain.stderr)
            self.assertEqual(json.loads(plain.stdout)["level"], 1)


class PathsStepTests(unittest.TestCase):
    """The workflow's step reads the paths from git at the event's SHAs, and fails the job when it cannot."""

    def run_step(self, tmp, head=HEAD, base=BASE, fail=""):
        bin_dir = Path(tmp) / "bin"
        bin_dir.mkdir(exist_ok=True)
        log = Path(tmp) / "calls.log"
        (bin_dir / "gh").write_text(
            "#!/bin/bash\n" f'echo "gh $*" >> "{log}"\n' f'[ "{fail}" = gh ] && exit 1\n' f'echo {MERGE_BASE}\n',
            encoding="utf-8")
        (bin_dir / "git").write_text(
            "#!/bin/bash\n" f'echo "git $* GIT_CONFIG_KEY_0=$GIT_CONFIG_KEY_0" >> "{log}"\n'
            'case " $* " in\n'
            f'  *" fetch "*) [ "{fail}" = fetch ] && exit 128; exit 0;;\n'
            f'  *" diff "*) [ "{fail}" = diff ] && exit 128; printf \'%s\\0\' docs/a.md "odd\nname.md"; exit 0;;\n'
            "  *) exit 0;;\nesac\n", encoding="utf-8")
        for tool in ("gh", "git"):
            (bin_dir / tool).chmod(0o755)
        step = paths_step()
        env = {"PATH": f"{bin_dir}:/usr/bin:/bin", "RUNNER_TEMP": tmp, "GITHUB_REPOSITORY": "example/scarab",
               "GH_TOKEN": "token", "HEAD_SHA": head, "BASE_SHA": base}
        run = subprocess.run(["bash", "-e", "-c", step["run"]], capture_output=True, text=True, env=env)
        return run, (log.read_text(encoding="utf-8") if log.exists() else ""), Path(tmp) / "files.nul"

    def test_the_step_takes_its_shas_from_the_event_and_no_expression_reaches_the_script(self):
        step = paths_step()
        self.assertEqual(step["env"]["HEAD_SHA"], "${{ github.event.pull_request.head.sha }}")
        self.assertEqual(step["env"]["BASE_SHA"], "${{ github.event.pull_request.base.sha }}")
        self.assertNotIn("${{", step["run"])
        self.assertNotIn("pulls/", step["run"])

    def test_the_step_lists_the_paths_of_the_event_commits_nul_delimited(self):
        with tempfile.TemporaryDirectory() as tmp:
            run, calls, files = self.run_step(tmp)
            self.assertEqual(run.returncode, 0, run.stderr)
            self.assertIn(f"gh api repos/example/scarab/compare/{BASE}...{HEAD}", calls)
            fetch = next(line for line in calls.splitlines() if " fetch " in line)
            self.assertIn("--depth=1 --filter=blob:none https://github.com/example/scarab.git", fetch)
            self.assertIn(f"{HEAD} {MERGE_BASE}", fetch)
            self.assertIn("GIT_CONFIG_KEY_0=http.https://github.com/.extraheader", fetch)
            self.assertNotIn("token", fetch.split("GIT_CONFIG_KEY_0")[0])
            diff = next(line for line in calls.splitlines() if " diff " in line)
            self.assertIn(f"diff --name-only --no-renames -z {MERGE_BASE} {HEAD}", diff)
            self.assertEqual(policy.changed_paths(files.read_bytes()), ["docs/a.md", "odd\nname.md"])

    def test_a_failed_read_fails_the_job(self):
        for fail in ["gh", "fetch", "diff"]:
            with self.subTest(fail=fail), tempfile.TemporaryDirectory() as tmp:
                run, _, _ = self.run_step(tmp, fail=fail)
                self.assertNotEqual(run.returncode, 0)
        for head, base in [("HEAD", BASE), (HEAD, "main"), ("", BASE)]:
            with self.subTest(head=head, base=base), tempfile.TemporaryDirectory() as tmp:
                run, calls, _ = self.run_step(tmp, head=head, base=base)
                self.assertNotEqual(run.returncode, 0)
                self.assertEqual(calls, "")


def guard_with(entries):
    """A version of the guard whose `ONE_OFF_PATHS` is `entries`, written as the guard writes it."""
    return ("# SPDX-License-Identifier: Apache-2.0\nFORMAT_CHANGE_PATHS = ('docs/storage-migrations.md',)\n"
            + entries + "\n\n\ndef outside_format_change(files):\n    return ONE_OFF_PATHS.get(1, ())\n")


def states(*entries):
    return "\n".join(json.dumps({"number": n, "state": s, "merged": m}) for n, s, m in entries) + "\n"


class OneOffTests(unittest.TestCase):
    """A pull request that changes the guard leaves no one-off exception of a pull request that merged."""

    def pr(self, head="feature"):
        return pull_request(head=head)

    def check(self, guard, read, files=(fmt.GUARD,), head="feature"):
        return policy.check_one_off(self.pr(head), list(files), guard, policy.one_off_states(read))

    def test_an_entry_naming_a_merged_pull_request_fails(self):
        guard = guard_with("ONE_OFF_PATHS = {\n    1127: ('a.scala',),\n    1400: ('b.scala',),\n    1401: (),\n}")
        with self.assertRaisesRegex(policy.PolicyError, r"still holds the one-off exception of #1127, which merged: .*"
                                                        r"remove it"):
            self.check(guard, states((1127, "closed", True), (1400, "open", False), (1401, "closed", False)))
        with self.assertRaisesRegex(policy.PolicyError, r"exception of #1127, #1401, which merged"):
            self.check(guard, states((1127, "closed", True), (1400, "open", False), (1401, "closed", True)))

    def test_an_entry_naming_a_closed_pull_request_that_did_not_merge_passes(self):
        guard = guard_with("ONE_OFF_PATHS = {1400: ('b.scala',), 1401: ()}")
        self.assertEqual(self.check(guard, states((1400, "closed", False), (1401, "open", False))), [1400, 1401])

    def test_an_entry_naming_an_open_pull_request_passes(self):
        guard = guard_with("ONE_OFF_PATHS: dict[int, tuple[str, ...]] = {1400: ('b.scala',), 1401: ()}")
        self.assertEqual(self.check(guard, states((1401, "open", False), (1400, "open", False))), [1400, 1401])

    def test_a_guard_without_entries_passes(self):
        for entries in ["ONE_OFF_PATHS = {}", "ONE_OFF_PATHS: dict[int, tuple[str, ...]] = {}"]:
            with self.subTest(entries=entries):
                self.assertEqual(self.check(guard_with(entries), ""), [])

    def test_the_guard_on_this_branch_is_read(self):
        source = (Path(__file__).resolve().parents[1] / "check_storage_format.py").read_text(encoding="utf-8")
        self.assertEqual(policy.one_off_keys(source), sorted(fmt.ONE_OFF_PATHS))

    def test_a_pull_request_that_leaves_the_guard_alone_is_unaffected(self):
        stale = guard_with("ONE_OFF_PATHS = {1127: ('a.scala',)}")
        for files in [(), ("node/src/main/scala/A.scala",), (fmt.MANIFEST, fmt.GUARD_TESTS)]:
            with self.subTest(files=files):
                self.assertEqual(self.check(stale, states((1127, "closed", True)), files), [])
                self.assertEqual(policy.check_one_off(self.pr(), list(files), None, {}), [])

    def test_a_promotion_of_dev_is_unaffected(self):
        stale = guard_with("ONE_OFF_PATHS = {1127: ('a.scala',)}")
        self.assertEqual(self.check(stale, states((1127, "closed", True)), head=PROMOTION), [])
        self.assertEqual(self.check("not python (", "", head=PROMOTION), [])

    def test_a_missing_state_or_an_unread_guard_fails(self):
        guard = guard_with("ONE_OFF_PATHS = {1400: ('b.scala',), 1401: ()}")
        with self.assertRaisesRegex(policy.PolicyError, "no state was read for #1401"):
            self.check(guard, states((1400, "open", False)))
        with self.assertRaisesRegex(policy.PolicyError, "its version of the guard was not read"):
            policy.check_one_off(self.pr(), [fmt.GUARD], None, {})
        for read in ["{not json\n", json.dumps({"number": 1400, "state": "draft", "merged": False}),
                     json.dumps({"number": "1400", "state": "open", "merged": False}),
                     json.dumps({"number": 1400, "state": "open"}), "[1400]"]:
            with self.subTest(read=read), self.assertRaisesRegex(policy.PolicyError, "one-off state"):
                policy.one_off_states(read)

    def test_the_command_line_prints_the_keys_and_checks_the_states_it_is_given(self):
        script = Path(__file__).resolve().parents[1] / "pr_policy.py"
        with tempfile.TemporaryDirectory() as tmp:
            def write(name, text):
                path = Path(tmp) / name
                path.write_text(text, encoding="utf-8")
                return str(path)
            def nul(name, paths):
                path = Path(tmp) / name
                path.write_bytes(b"".join(f.encode() + b"\0" for f in paths))
                return str(path)
            guard = write("guard.py", guard_with("ONE_OFF_PATHS = {1400: (), 1127: ()}"))
            keys = subprocess.run([sys.executable, str(script), "--print-one-off-keys", guard],
                                  capture_output=True, text=True, check=True, env={})
            self.assertEqual(keys.stdout, "1127\n1400\n")
            none = subprocess.run([sys.executable, str(script), "--print-one-off-keys",
                                   write("empty.py", guard_with("ONE_OFF_PATHS = {}"))],
                                  capture_output=True, text=True, check=True, env={})
            self.assertEqual(none.stdout, "")
            pr = self.pr()
            pr["title"], pr["user"], pr["body"] = "fix(node): repair", {"type": "User"}, body_of(1, "None", "None")
            pr["changed_files"] = 1
            event = write("event.json", json.dumps({"repository": {"id": 42}, "pull_request": pr}))
            files = nul("files.nul", ["node/src/main/scala/A.scala"])
            argv = [sys.executable, str(script), "--event", event, "--repository", "example/scarab",
                    "--repository-id", "42", "--files-nul", files, "--head-guard", str(Path(tmp) / "absent.py"),
                    "--head-tree", str(TREE), "--one-off-states", write("none.jsonl", "")]
            run = subprocess.run(argv, capture_output=True, text=True, env={})
            self.assertEqual(run.returncode, 0, run.stderr)
            self.assertEqual(json.loads(run.stdout)["oneOffPullRequests"], [])
            pr["title"], pr["body"] = STORAGE_TITLE, body_of(3, "None", "None") + RECORD
            argv[argv.index(event)] = write("storage.json", json.dumps({"repository": {"id": 42}, "pull_request": pr}))
            argv[argv.index(files)] = nul("guard-files.nul", [fmt.GUARD])
            run = subprocess.run(argv, capture_output=True, text=True, env={})
            self.assertNotEqual(run.returncode, 0)
            self.assertIn("its version of the guard was not read", run.stderr)
            argv[argv.index(str(Path(tmp) / "absent.py"))] = guard
            argv[-1] = write("states.jsonl", states((1127, "closed", True), (1400, "open", False)))
            run = subprocess.run(argv, capture_output=True, text=True, env={})
            self.assertNotEqual(run.returncode, 0)
            self.assertIn("still holds the one-off exception of #1127, which merged", run.stderr)
            argv[-1] = write("open.jsonl", states((1127, "open", False), (1400, "open", False)))
            run = subprocess.run(argv, capture_output=True, text=True, env={})
            self.assertEqual(run.returncode, 0, run.stderr)
            self.assertEqual(json.loads(run.stdout)["oneOffPullRequests"], [1127, 1400])

    def one_off_step(self, tmp, paths, fail=""):
        import check_ci_parity
        steps = check_ci_parity.read_yaml(WORKFLOW.read_text(encoding="utf-8"))["jobs"]["metadata"]["steps"]
        step = next(s for s in steps if s.get("name") == "Read the one-off exceptions of the pull request's guard")
        bin_dir = Path(tmp) / "bin"
        bin_dir.mkdir(exist_ok=True)
        log = Path(tmp) / "calls.log"
        (bin_dir / "gh").write_text(
            "#!/bin/bash\n" f'echo "gh $*" >> "{log}"\n'
            'case "$*" in\n'
            f'  *contents/*) [ "{fail}" = guard ] && exit 1; printf "ONE_OFF_PATHS = {{1127: ()}}\\n";;\n'
            f'  *pulls/1127*) [ "{fail}" = state ] && exit 1; echo \'{{"number": 1127, "state": "closed", "merged": true}}\';;\n'
            "esac\n", encoding="utf-8")
        (bin_dir / "gh").chmod(0o755)
        (Path(tmp) / "files.nul").write_bytes(b"".join(f.encode() + b"\0" for f in paths))
        env = {"PATH": f"{bin_dir}:{Path(sys.executable).parent}:/usr/bin:/bin", "RUNNER_TEMP": tmp,
               "GITHUB_REPOSITORY": "example/scarab", "GH_TOKEN": "token", "HEAD_SHA": HEAD}
        run = subprocess.run(["bash", "-e", "-c", step["run"]], capture_output=True, text=True, env=env,
                             cwd=Path(__file__).resolve().parents[2])
        self.assertEqual(run.returncode, 0, run.stderr)
        self.assertNotIn("${{", step["run"])
        read = lambda name: (Path(tmp) / name).read_text(encoding="utf-8") if (Path(tmp) / name).exists() else None
        return read("calls.log") or "", read("head-guard.py"), read("one-off-states.jsonl")

    def test_the_step_reads_the_guard_and_its_states_when_the_guard_is_a_changed_path(self):
        with tempfile.TemporaryDirectory() as tmp:
            calls, guard, read = self.one_off_step(tmp, ["docs/a.md", fmt.GUARD])
            self.assertIn(f"contents/scripts/check_storage_format.py?ref={HEAD}", calls)
            self.assertEqual(policy.one_off_keys(guard), [1127])
            self.assertEqual(policy.one_off_states(read), {1127: "merged"})
        # a path that only looks like the guard on a line of its own is not the guard
        for paths in [["docs/a.md"], ["docs/x\n" + fmt.GUARD]]:
            with self.subTest(paths=paths), tempfile.TemporaryDirectory() as tmp:
                calls, guard, read = self.one_off_step(tmp, paths)
                self.assertEqual((calls, guard, read), ("", None, ""))

    def test_a_failed_read_in_the_step_leaves_nothing_the_policy_would_pass(self):
        with tempfile.TemporaryDirectory() as tmp:
            _, guard, read = self.one_off_step(tmp, [fmt.GUARD], fail="guard")
            self.assertIsNone(guard)
            with self.assertRaisesRegex(policy.PolicyError, "its version of the guard was not read"):
                policy.check_one_off(self.pr(), [fmt.GUARD], guard, policy.one_off_states(read))
        with tempfile.TemporaryDirectory() as tmp:
            _, guard, read = self.one_off_step(tmp, [fmt.GUARD], fail="state")
            with self.assertRaisesRegex(policy.PolicyError, "no state was read for #1127"):
                policy.check_one_off(self.pr(), [fmt.GUARD], guard, policy.one_off_states(read))

    def test_the_guard_is_parsed_never_run_and_anything_unusual_is_refused(self):
        self.assertEqual(policy.one_off_keys(guard_with("ONE_OFF_PATHS = {7: (), 7: ('x',), 3: ()}")), [3, 7])
        # the source runs nothing: a call in it would raise if it were executed
        self.assertEqual(policy.one_off_keys(guard_with("raise SystemExit(1)\nONE_OFF_PATHS = {5: ()}")), [5])
        for source, message in [
            ("not python (", "does not parse"),
            ("", "binds ONE_OFF_PATHS once"),
            (guard_with("ONE_OFF_PATHS = dict()"), "binds ONE_OFF_PATHS once"),
            (guard_with("ONE_OFF_PATHS: dict[int, tuple[str, ...]]"), "binds ONE_OFF_PATHS once"),
            (guard_with("ONE_OFF_PATHS = {}\nONE_OFF_PATHS = {1127: ()}"), "binds ONE_OFF_PATHS once"),
            (guard_with("ONE_OFF_PATHS = {}\nONE_OFF_PATHS |= {1127: ()}"), "binds ONE_OFF_PATHS once"),
            (guard_with("ONE_OFF_PATHS = {}\nONE_OFF_PATHS[1127] = ()"), "assigns none of its items"),
            (guard_with("ONE_OFF_PATHS = OTHER = {}"), "binds ONE_OFF_PATHS once"),
            (guard_with("ONE_OFF_PATHS, OTHER = {1127: ()}, 0"), "binds ONE_OFF_PATHS once"),
            (guard_with("def f():\n    global ONE_OFF_PATHS\n    ONE_OFF_PATHS = {1127: ()}\nONE_OFF_PATHS = {}"),
             "binds ONE_OFF_PATHS once"),
            (guard_with("ONE_OFF_PATHS = {}\nfrom elsewhere import OTHER as ONE_OFF_PATHS"), "binds ONE_OFF_PATHS once"),
            (guard_with("ONE_OFF_PATHS = {}\nimport ONE_OFF_PATHS"), "binds ONE_OFF_PATHS once"),
            (guard_with("ONE_OFF_PATHS = {}\ndef ONE_OFF_PATHS():\n    pass"), "binds ONE_OFF_PATHS once"),
            (guard_with("ONE_OFF_PATHS = {}\nif (ONE_OFF_PATHS := {1127: ()}):\n    pass"), "binds ONE_OFF_PATHS once"),
            (guard_with("ONE_OFF_PATHS = {'1127': ()}"), "integer literals"),
            (guard_with("ONE_OFF_PATHS = {True: ()}"), "integer literals"),
            (guard_with("ONE_OFF_PATHS = {0: ()}"), "integer literals"),
            (guard_with("ONE_OFF_PATHS = {1000 + 127: ()}"), "integer literals"),
            (guard_with("ONE_OFF_PATHS = {**OTHER}"), "integer literals"),
        ]:
            with self.subTest(source=source[-60:]), self.assertRaisesRegex(policy.PolicyError, message):
                policy.one_off_keys(source)


def registry_text(change=None):
    """The guard registry of this checkout as JSON text, its guards passed through `change` first."""
    registry = json.loads((TREE / policy.GUARDS_REGISTRY).read_text(encoding="utf-8"))
    if change is not None:
        registry["guards"] = change(registry["guards"])
    return json.dumps(registry)


def control_pull_request(title="ci(policy): the policy names the control files", user_type="User", head="feature"):
    pr = pull_request(head=head)
    pr["title"], pr["user"] = title, {"type": user_type}
    return pr


class ControlTests(unittest.TestCase):
    """A pull request that changes a control file is a pull request of its own, titled `ci`; no other one changes a
    control file its own CI runs."""

    def check(self, files, pr=None, storage=False, registry=None):
        return policy.check_control(control_pull_request() if pr is None else pr, files, storage, registry)

    def test_every_named_path_is_in_the_tree_or_a_pattern_that_matches(self):
        files = [p.relative_to(TREE).as_posix() for p in TREE.rglob("*")
                 if p.is_file() and ".git" not in p.relative_to(TREE).parts[:1]
                 and ".workspace" not in p.relative_to(TREE).parts[:1]]
        # a file whose arrival would change a check, which the tree need not hold: an action of our own, and
        # Semgrep's ignore file
        may_be_absent = {".github/actions/**", ".semgrepignore", "**/.semgrepignore"}
        for glob in policy.CONTROL_PATHS:
            with self.subTest(glob=glob):
                if glob in may_be_absent:
                    continue
                elif "*" not in glob:
                    self.assertTrue((TREE / glob).is_file(), f"{glob} names no file: a typo protects nothing")
                else:
                    self.assertTrue(any(fmt.pattern(glob).fullmatch(f) for f in files), f"{glob} matches no file")

    def test_the_control_files_are_the_named_scripts_and_the_modules_they_import(self):
        found = policy.control_files(TREE)
        for path in ["scripts/pr_policy.py", "scripts/guards.py", "scripts/ci_changes.py", "scripts/codex_review.py",
                     # imported by scripts/merge_group_policy.py, never named
                     "scripts/promotion_evidence.py",
                     # what the publisher reads GitHub and the retained audit with
                     "scripts/publication_common.py",
                     # the bot runs it, and it makes branches and opens promotions
                     "scripts/open_promotion.py",
                     # the fuzz gate's oracle, named, not only imported by the JDK set-up
                     "scripts/sodium_oracle.py"]:
            with self.subTest(path=path):
                self.assertIn(path, found)
        self.assertNotIn("scripts/check_docs.py", found, "a guard's own rules change with the code it checks")
        self.assertIn(fmt.GUARD, found, "the policy imports the storage format guard")
        self.assertEqual(policy.control_changes([fmt.GUARD, fmt.MANIFEST, fmt.GUARD_TESTS], None, TREE), [],
                         "FMT-1 holds the storage format guard, its tests and the manifest, not this check")

    def test_the_publication_parameters_change_with_their_workflow_only(self):
        for path in ["release/publication-policy.json"]:
            with self.subTest(path=path):
                files = [path, ".github/workflows/release-publication.yml", "scripts/promotion_rules.py"]
                self.assertEqual(self.check(files), sorted(files))
                self.assertEqual(self.check([path]), [path])
                with self.assertRaisesRegex(policy.PolicyError, "a pull request of its own"):
                    self.check([path, "node/src/main/scala/Node.scala"])
                with self.assertRaisesRegex(policy.PolicyError, "titled with the type ci"):
                    self.check([path], pr=dict(control_pull_request(), title="docs: a changed limit"))

    def test_imports_are_read_from_the_source_never_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for path, text in {
                "scripts/guards.py": "raise SystemExit(1)\nimport helper\nfrom pkg import mod\nimport json\n"
                                     "import dotted.leaf\n",
                "scripts/dotted/__init__.py": "import initialised\n",
                "scripts/dotted/leaf.py": "",
                "scripts/initialised.py": "",
                "scripts/helper.py": "from deeper import thing\n",
                "scripts/deeper.py": "thing = 1\n",
                "scripts/pkg/__init__.py": "",
                "scripts/pkg/mod.py": "from . import sibling\nfrom .. import top\nfrom ... import outside\n",
                "scripts/pkg/sibling.py": "",
                "scripts/top.py": "",
                "scripts/unrelated.py": "",
                "outside.py": "",
            }.items():
                (root / path).parent.mkdir(parents=True, exist_ok=True)
                (root / path).write_text(text, encoding="utf-8")
            self.assertEqual(policy.imported_modules(root, "scripts/guards.py"),
                             {"scripts/helper.py", "scripts/pkg/__init__.py", "scripts/pkg/mod.py",
                              "scripts/dotted/__init__.py", "scripts/dotted/leaf.py"},
                             "a dotted import runs each package's __init__.py on its way")
            self.assertEqual(policy.imported_modules(root, "scripts/pkg/mod.py"),
                             {"scripts/pkg/sibling.py", "scripts/top.py"})
            scripts, names = policy.control_closure(root)
            self.assertEqual(scripts,
                             {"scripts/guards.py", "scripts/helper.py", "scripts/deeper.py", "scripts/pkg/__init__.py",
                              "scripts/pkg/mod.py", "scripts/pkg/sibling.py", "scripts/top.py",
                              "scripts/dotted/__init__.py", "scripts/dotted/leaf.py", "scripts/initialised.py"})
            self.assertLessEqual({"helper", "deeper", "pkg", "json", "re", "sitecustomize"}, names)
            self.assertFalse({"sibling", "top", "outside", "unrelated", "mod"} & names,
                             "a relative import is looked for beside its file, and a module not imported is no name")
            (root / "scripts/helper.py").write_text("not python (", encoding="utf-8")
            with self.assertRaisesRegex(policy.PolicyError, "scripts/helper.py of the target branch cannot be read"):
                policy.control_files(root)

    def test_each_kind_of_control_file_and_what_is_not_one(self):
        for path in [".github/workflows/new.yml", ".github/actionlint.yaml", ".github/actions/setup/action.yml",
                     # what the required check of a release proposal runs
                     "scripts/release_proposal.py", "scripts/release-please/recheck.cjs",
                     "scripts/release-please/package-lock.json", "scripts/check_build_identity.py",
                     "scripts/release_proposal_fragments.py", "scripts/release/requirements.txt",
                     "scripts/guards.py", "scripts/ci_changes.py", "scripts/ci_test_shards.py",
                     # the commit the guards compare a change with
                     "scripts/change_base.py",
                     "scripts/script_tests.py", "scripts/check_crypto_guard.py", ".semgrep/scarab-crypto.yaml",
                     ".semgrepignore", "crypto/.semgrepignore", "scripts/security/requirements.txt",
                     "scripts/check_differential_fuzz.py", "scripts/cddl_crosscheck.py", "docker/cuddle.Dockerfile",
                     "scripts/head_tree.py", "scripts/merge_group_policy.py", "scripts/codex_review.py", "AGENTS.md",
                     "CLAUDE.md", "scripts/promotion_evidence.py", ".github/workflows/a\nb.yml"]:
            with self.subTest(path=path):
                self.assertEqual(policy.control_changes([path], None, TREE), [path])
        for path in ["scripts/check_docs.py", "scripts/ci_test_skips.json", "scripts/devnet.py", ".gitleaks.toml",
                     "scripts/tests/test_pr_policy.py", ".github/pull_request_template.md",
                     ".github/ISSUE_TEMPLATE/bug.yml", "docs/design-rules.md", "build.sbt",
                     # they start the pull request's own build, and their pins change with the JDK image's and the build's
                     "scripts/sbtw", "scripts/ci_jdk.py", "docker/jdk.Dockerfile", "scripts/scarab-jvm"]:
            with self.subTest(path=path):
                self.assertEqual(policy.control_changes([path], None, TREE), [])

    def test_a_file_python_would_load_in_place_of_a_module_a_control_script_loads_is_a_control_file(self):
        for path in ["scripts/json.py", "json.py", "scripts/re/__init__.py", "venv/__init__.py", "scripts/enum.pyc",
                     # named, not imported by a control script: the publisher imports it
                     "scripts/publication_common/__init__.py", "scripts/publication_common.so",
                     "scripts/promotion_evidence.cpython-312-x86_64-linux-gnu.so", "scripts/pr_policy.abi3.so",
                     "scripts/codex_review.so", "scripts/__pycache__/promotion_evidence.cpython-312.pyc",
                     "__pycache__/x.pyc", "scripts/sitecustomize.py", "_sysconfigdata__linux_x86_64-linux-gnu.py",
                     "scripts/_sysconfigdata__linux_x86_64-linux-gnu.py"]:
            with self.subTest(path=path):
                self.assertEqual(policy.control_changes([path], None, TREE), [path])
        for path in ["scripts/no_module_here.py", "scripts/tests/json.py", "node/json.py", "scripts/json.md",
                     "scripts/a\nb.py", "docs/json/a.md"]:
            with self.subTest(path=path):
                self.assertEqual(policy.control_changes([path], None, TREE), [])
        tracked = subprocess.run(["git", "-C", str(TREE), "ls-files", "-z"], capture_output=True, check=True).stdout
        scripts = policy.control_files(TREE)
        clashes = [path for path in os.fsdecode(tracked).split("\0")
                   if path and policy.importable(path, policy.SHADOWED) and path not in scripts]
        self.assertEqual(clashes, [], "no tracked file takes the name of a module of the standard library")

    def test_the_pull_requests_workflows_run_python_isolated_where_the_working_directory_is_searched(self):
        found = []
        for path in sorted((TREE / ".github/workflows").glob("*.yml")):
            text = path.read_text(encoding="utf-8")
            if re.search(r"(?m)^  (pull_request|merge_group):", text):
                for line in re.findall(r"(?m)^.*\bpython3?(?: +-[A-Za-z]+)* +-[cm]\b.*$", text):
                    found.append(path.name)
                    self.assertRegex(line, r"\bpython3? +-I\b", f"{path.name}: {line.strip()}")
        self.assertGreaterEqual(len(found), 3, "the test finds the steps it checks")
        import script_tests
        self.assertEqual(script_tests.environment(Path("env"))[0][1:3], ["-I", "-m"])

    def test_what_scarab_ships_from_scripts_is_named_and_never_rides_with_a_control_change(self):
        shipped = set(re.findall(r"\.\./(scripts/[\w.-]+)", "".join(
            p.read_text(encoding="utf-8") for p in (TREE / "perSystem").glob("*.nix"))))
        shipped |= set(re.findall(r"^LAUNCHER_SOURCE = '([^']+)'$",
                                  (TREE / "scripts/candidate_oci.py").read_text(encoding="utf-8"), re.M))
        self.assertEqual(shipped, set(policy.SHIPPED))
        for path in policy.SHIPPED:
            with self.subTest(path=path), self.assertRaisesRegex(
                    policy.PolicyError, f"but what Scarab ships, and these are outside them: {re.escape(path)}"):
                self.check([".github/workflows/ci.yml", path])

    def test_a_pull_request_without_a_control_file_is_unaffected(self):
        files = ["node/src/main/scala/A.scala", "scripts/devnet.py", "docs/a.md", "scripts/check_docs.py"]
        self.assertEqual(self.check(files, control_pull_request("fix(node): repair")), [])

    def test_a_control_change_is_its_own_pull_request_titled_ci(self):
        files = [".github/workflows/ci.yml", "scripts/tests/test_x.py", "docs/a.md", "changes/2073-x.md",
                 "scripts/devnet.py", ".github/ISSUE_TEMPLATE/bug.yml", "AGENTS.md"]
        for title in ["ci: run the guards", "ci(policy)!: name the control files"]:
            with self.subTest(title=title):
                self.assertEqual(self.check(files, control_pull_request(title)),
                                 [".github/workflows/ci.yml", "AGENTS.md"])
        for title in ["fix(scripts): repair", "docs(agents): reword", "build(ci): pin", "cix: x"]:
            with self.subTest(title=title), self.assertRaisesRegex(policy.PolicyError, "titled with the type ci"):
                self.check(files, control_pull_request(title))
        for product in ["node/src/main/scala/A.scala", "build.sbt", "fixtures/vrf/x.json", "project/plugins.sbt",
                        "docker/jdk.Dockerfile", "docs/a\nb.md"]:
            with self.subTest(product=product), self.assertRaisesRegex(
                    policy.PolicyError, f"is a pull request of its own.*these are outside them: {re.escape(product)}"):
                self.check(files + [product])

    def test_the_guard_registry_may_gain_guards_with_the_code_they_check(self):
        files = [policy.GUARDS_REGISTRY, "node/src/main/scala/A.scala"]
        fix = control_pull_request("fix(node): repair")
        added = registry_text(lambda guards: guards + [{"id": "new", "title": "new", "argv": ["scripts/new.py"]}])
        self.assertEqual(self.check(files, fix, registry=added), [])
        self.assertEqual(self.check(files, fix, registry=registry_text(lambda guards: guards[::-1])), [],
                         "the order of the guards decides nothing")
        for name, head in [("removed", registry_text(lambda guards: guards[:-1])),
                           ("changed", registry_text(lambda guards: guards[:-1] + [dict(guards[-1], argv=["true"])])),
                           ("not a registry", '{"guards": {}}'), ("not JSON", "{"), ("not read", None)]:
            with self.subTest(name=name), self.assertRaisesRegex(policy.PolicyError, "titled with the type ci"):
                self.check(files, fix, registry=head)

    def test_a_promotion_and_a_storage_format_change_are_left_to_their_rules_and_a_bot_is_checked(self):
        files = [".github/workflows/ci.yml", "node/src/main/scala/A.scala"]
        self.assertEqual(self.check(files, control_pull_request("fix(node): repair", head=PROMOTION)), [])
        self.assertEqual(self.check(files, control_pull_request("fix(node): repair"), storage=True), [])
        with self.assertRaisesRegex(policy.PolicyError, "is a pull request of its own"):
            self.check(files, control_pull_request(user_type="Bot"))

    def test_the_command_line_reads_the_registry_from_the_tree_and_reports_the_control_files(self):
        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(policy, "format_problems", return_value=[]):
            tree_dir = Path(tmp) / "tree"
            (tree_dir / "scripts").mkdir(parents=True)
            event, files = Path(tmp) / "event.json", Path(tmp) / "files.nul"
            def run(title, paths, registry):
                pr = dict(control_pull_request(title), changed_files=len(paths), draft=True,
                          body=body_of(1, "None", "None"))
                event.write_text(json.dumps({"repository": {"id": 42}, "pull_request": pr}), encoding="utf-8")
                files.write_bytes(b"".join(p.encode() + b"\0" for p in paths))
                (tree_dir / policy.GUARDS_REGISTRY).write_text(registry, encoding="utf-8")
                argv = ["pr_policy.py", "--event", str(event), "--repository", "example/scarab", "--repository-id",
                        "42", "--mode", "transition", "--files-nul", str(files), "--head-tree", str(tree_dir)]
                with mock.patch.object(sys, "argv", argv), redirect_stdout(StringIO()) as output:
                    policy.main()
                return json.loads(output.getvalue())
            paths = [policy.GUARDS_REGISTRY, "node/src/main/scala/A.scala"]
            added = registry_text(lambda guards: guards + [{"id": "new", "title": "new", "argv": ["scripts/new.py"]}])
            self.assertEqual(run("fix(node): repair", paths, added)["controlFiles"], [])
            with self.assertRaisesRegex(policy.PolicyError, "titled with the type ci"):
                run("fix(node): repair", paths, registry_text(lambda guards: guards[1:]))
            result = run("ci(guards): drop a guard", [policy.GUARDS_REGISTRY, "docs/a.md"],
                         registry_text(lambda guards: guards[1:]))
            self.assertEqual(result["controlFiles"], [policy.GUARDS_REGISTRY])
            self.assertTrue(result["storageGuardOfTarget"])


class HeadFormatTests(unittest.TestCase):
    """The storage format guard of the default branch judges the pull request's tree, read as data."""

    def copy(self, tmp):
        """The files the guard reads, copied from this checkout: a tree whose surface is its manifest's."""
        tree_dir = Path(tmp) / "tree"
        for path in fmt.surface_paths(TREE) + [fmt.MANIFEST]:
            (tree_dir / path).parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(TREE / path, tree_dir / path)
        return tree_dir

    def check(self, tree_dir, files=("node/src/main/scala/A.scala",), head="feature"):
        return policy.check_head_format(pull_request(head=head), list(files), tree_dir, datetime.now(timezone.utc))

    def test_a_tree_whose_surface_is_its_manifests_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertTrue(self.check(self.copy(tmp)))

    def test_a_persisted_code_change_without_the_manifest_is_refused_whatever_the_registry_says(self):
        with tempfile.TemporaryDirectory() as tmp:
            tree_dir = self.copy(tmp)
            (tree_dir / "scripts").mkdir(exist_ok=True)
            (tree_dir / policy.GUARDS_REGISTRY).write_text('{"guards": []}', encoding="utf-8")
            registry = tree_dir / fmt.REGISTRY
            registry.write_text(registry.read_text(encoding="utf-8") + "\nobject Added:\n  val x = 1\n",
                                encoding="utf-8")
            with self.assertRaisesRegex(policy.PolicyError,
                                        "(?s)storage format guard of the default branch refuses.*STORAGE FORMAT CHANGE"):
                self.check(tree_dir)

    def test_a_file_it_cannot_read_or_a_tree_not_read_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            tree_dir = self.copy(tmp)
            (tree_dir / fmt.REGISTRY).write_bytes(b"\xff\xfe not text")
            with self.assertRaisesRegex(policy.PolicyError, "storage format guard of the default branch"):
                self.check(tree_dir)
            for missing in [None, Path(tmp) / "absent"]:
                with self.subTest(tree=missing), self.assertRaisesRegex(policy.PolicyError, "tree was not read"):
                    self.check(missing)

    def test_a_change_of_the_guard_and_a_promotion_are_not_judged_by_it(self):
        self.assertFalse(self.check(None, files=[fmt.GUARD, fmt.MANIFEST]))
        self.assertFalse(self.check(None, head=PROMOTION))


class ReleaseOfMainTests(unittest.TestCase):
    """A pull request that brings a release branch only what `main` holds is spared what a promotion is; the word for it
    is the trusted script's file, bound to the head commit."""

    def run_policy(self, base="release/alpha", source_id=42, on_main="a" * 40, **event):
        paths = [".github/workflows/ci.yml", "node/src/main/scala/A.scala", fmt.MANIFEST]
        with tempfile.TemporaryDirectory() as tmp:
            pr = dict(pull_request(base=base, head="release-1", source_id=source_id), body="", changed_files=len(paths),
                      user={"type": "User"}, **event)
            (Path(tmp) / "event.json").write_text(json.dumps({"repository": {"id": 42}, "pull_request": pr}),
                                                  encoding="utf-8")
            (Path(tmp) / "files.nul").write_bytes(b"".join(p.encode() + b"\0" for p in paths))
            argv = ["pr_policy.py", "--event", f"{tmp}/event.json", "--repository", "example/scarab",
                    "--repository-id", "42", "--mode", "transition", "--files-nul", f"{tmp}/files.nul",
                    "--head-tree", f"{tmp}/absent"]
            if on_main is not None:
                (Path(tmp) / "on-main.txt").write_text(on_main + "\n", encoding="utf-8")
                argv += ["--on-main", f"{tmp}/on-main.txt"]
            with mock.patch.object(sys, "argv", argv), redirect_stdout(StringIO()) as output:
                policy.main()
            return json.loads(output.getvalue())

    def test_its_changes_are_not_judged_as_one(self):
        result = self.run_policy()
        self.assertTrue(result["releaseOfMain"])
        self.assertEqual((result["controlFiles"], result["storageFormatChange"], result["level"]), ([], False, None))

    def test_any_other_is_judged_whole(self):
        for name, change in {"no answer": {"on_main": None}, "an empty answer": {"on_main": ""},
                             "another commit": {"on_main": "b" * 40}, "a fork": {"source_id": 900},
                             "another target": {"base": "dev"}, "main": {"base": "main"},
                             "the event's own word": {"on_main": "", policy.ON_MAIN: True}}.items():
            with self.subTest(name), self.assertRaisesRegex(policy.PolicyError, "storage format change"):
                self.run_policy(**change)


def tree_step():
    import check_ci_parity
    steps = check_ci_parity.read_yaml(WORKFLOW.read_text(encoding="utf-8"))["jobs"]["metadata"]["steps"]
    return steps, next(step for step in steps if step.get("name") == "Read the pull request's tree as data")


class TreeStepTests(unittest.TestCase):
    """The workflow fetches the head with its blobs and writes its files as data, outside the checkout."""

    def test_the_step_writes_the_head_commits_files_and_the_policy_reads_them(self):
        steps, step = tree_step()
        self.assertEqual(step["env"]["HEAD_SHA"], "${{ github.event.pull_request.head.sha }}")
        self.assertNotIn("${{", step["run"])
        validate = next(s for s in steps if s.get("name") == "Validate event metadata")
        self.assertIn('--head-tree "$RUNNER_TEMP/head-tree"', validate["run"])
        self.assertLess(steps.index(step), steps.index(validate))
        env = {"GIT_CONFIG_NOSYSTEM": "1", "GIT_AUTHOR_NAME": "Test", "GIT_AUTHOR_EMAIL": "test@example.com",
               "GIT_COMMITTER_NAME": "Test", "GIT_COMMITTER_EMAIL": "test@example.com", "PATH": os.environ["PATH"]}
        with tempfile.TemporaryDirectory() as tmp:
            work, remote = Path(tmp) / "work", Path(tmp) / "remote.git"
            subprocess.run(["git", "init", "-q", str(work)], check=True, env=dict(env, GIT_CONFIG_GLOBAL=os.devnull))
            (work / "a.scala").write_text("object A\n", encoding="utf-8")
            (work / ".gitattributes").write_text("* text eol=crlf\n", encoding="utf-8")
            for args in (["add", "-A"], ["commit", "-q", "-m", "head"]):
                subprocess.run(["git", "-C", str(work), *args], check=True, capture_output=True,
                               env=dict(env, GIT_CONFIG_GLOBAL=os.devnull))
            head = subprocess.run(["git", "-C", str(work), "rev-parse", "HEAD"], check=True, capture_output=True,
                                  text=True, env=dict(env, GIT_CONFIG_GLOBAL=os.devnull)).stdout.strip()
            subprocess.run(["git", "clone", "-q", "--bare", str(work), str(remote)], check=True, capture_output=True,
                           env=dict(env, GIT_CONFIG_GLOBAL=os.devnull))
            subprocess.run(["git", "-C", str(remote), "config", "uploadpack.allowAnySHA1InWant", "true"], check=True,
                           env=dict(env, GIT_CONFIG_GLOBAL=os.devnull))
            # GitHub, as the step names it, is the local repository
            config = Path(tmp) / "gitconfig"
            config.write_text(f'[url "file://{remote}"]\n\tinsteadOf = https://github.com/example/scarab.git\n'
                              '[protocol "file"]\n\tallow = always\n', encoding="utf-8")
            runner = Path(tmp) / "runner"
            runner.mkdir()
            run = subprocess.run(["bash", "-e", "-c", step["run"]], capture_output=True, text=True,
                                 cwd=TREE, env=dict(env, GIT_CONFIG_GLOBAL=str(config), RUNNER_TEMP=str(runner),
                                                    GITHUB_REPOSITORY="example/scarab", GH_TOKEN="token",
                                                    HEAD_SHA=head))
            self.assertEqual(run.returncode, 0, run.stderr)
            self.assertEqual((runner / "head-tree" / "a.scala").read_bytes(), b"object A\n")
            self.assertEqual(sorted(p.name for p in (runner / "head-tree").iterdir()), [".gitattributes", "a.scala"])
            bad = subprocess.run(["bash", "-e", "-c", step["run"]], capture_output=True, text=True, cwd=TREE,
                                 env=dict(env, RUNNER_TEMP=str(Path(tmp) / "other"), HEAD_SHA="HEAD"))
            self.assertNotEqual(bad.returncode, 0)
            self.assertFalse((Path(tmp) / "other" / "head-tree").exists())


GROUP_BASE, GROUP_HEAD = "b" * 40, "9" * 40


def merge_group(**fields):
    group = {"base_ref": "refs/heads/main", "base_sha": GROUP_BASE, "head_sha": GROUP_HEAD,
             "head_ref": f"refs/heads/gh-readonly-queue/main/pr-8-{GROUP_BASE}",
             "head_commit": {"id": GROUP_HEAD, "message": "feat(node): validate original bytes (#8)"}}
    group.update(fields)
    return {"action": "checks_requested", "repository": {"id": 42, "full_name": "example/scarab"},
            "merge_group": {k: v for k, v in group.items() if v is not None}}


class MergeGroupTests(unittest.TestCase):
    """The merge queue's event is read for its form here; scripts/merge_group_policy.py checks every pull request of the
    group again (test_merge_group_policy.py)."""

    def run_policy(self, event, mode=None):
        script = Path(__file__).resolve().parents[1] / "pr_policy.py"
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "event.json"
            path.write_text(json.dumps(event), encoding="utf-8")
            env = {"GITHUB_EVENT_PATH": str(path), "GITHUB_REPOSITORY": "example/scarab", "GITHUB_REPOSITORY_ID": "42"}
            if mode is not None:
                env["SCARAB_PROMOTION_POLICY"] = mode
            return subprocess.run([sys.executable, str(script)], capture_output=True, text=True, env=env)

    def test_a_well_formed_merge_group_is_read_and_left_to_the_group_policy(self):
        for mode in ("transition", "dev-only-main"):
            with self.subTest(mode=mode):
                self.assertEqual(policy.check_merge_group(merge_group(), "example/scarab", 42, mode)["mergeGroup"],
                                 {"base": "main", "baseSha": GROUP_BASE, "headSha": GROUP_HEAD,
                                  "head": f"gh-readonly-queue/main/pr-8-{GROUP_BASE}"})
        # this program never passes a merge group: scripts/merge_group_policy.py checks its pull requests
        run = self.run_policy(merge_group())
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("scripts/merge_group_policy.py checks it", run.stderr)
        release = merge_group(base_ref="refs/heads/release/beta", head_ref="refs/heads/gh-readonly-queue/release/beta/x")
        self.assertEqual(policy.check_merge_group(release, "example/scarab", 42, "transition")["mergeGroup"]["base"],
                         "release/beta")

    def test_a_malformed_merge_group_fails(self):
        for fields, message in [
            (dict(base_ref=None), "no target branch"), (dict(base_ref="main"), "no target branch"),
            (dict(base_ref="refs/heads/"), "no target branch"),
            (dict(head_ref=None), "not a queue branch of main"),
            (dict(head_ref="refs/heads/feature"), "not a queue branch of main"),
            (dict(head_ref="refs/heads/gh-readonly-queue/dev/pr-8"), "not a queue branch of main"),
            (dict(head_ref="refs/heads/gh-readonly-queue/main/"), "not a queue branch of main"),
            (dict(head_ref="refs/heads/gh-readonly-queue/mainline/pr-8"), "not a queue branch of main"),
            (dict(base_sha=None), "no full commit in base_sha"), (dict(base_sha="b" * 7), "no full commit in base_sha"),
            (dict(head_sha="HEAD"), "no full commit in head_sha"), (dict(head_sha=7), "no full commit in head_sha"),
        ]:
            with self.subTest(fields=fields), self.assertRaisesRegex(policy.PolicyError, message):
                policy.check_merge_group(merge_group(**fields), "example/scarab", 42, "transition")
        for event, message in [({"merge_group": None}, "no merge_group"), ({"merge_group": "x"}, "no merge_group"),
                               (dict(merge_group(), pull_request=pull_request()), "not both")]:
            with self.subTest(event=event), self.assertRaisesRegex(policy.PolicyError, message):
                policy.check_merge_group(event, "example/scarab", 42, "transition")
        with self.assertRaisesRegex(policy.PolicyError, "unknown promotion policy mode"):
            policy.check_merge_group(merge_group(), "example/scarab", 42, "other")

    def test_the_command_line_refuses_a_foreign_repository_and_an_event_of_neither_kind(self):
        foreign = merge_group()
        foreign["repository"]["id"] = 900
        for event, message in [(foreign, "event repository identity differs"),
                               ({"repository": {"id": 42}}, "missing pull-request number"),
                               ({"repository": {"id": 42}, "pull_request": {}}, "missing pull-request number"),
                               (dict(merge_group(), pull_request=pull_request()), "merge_group_policy.py checks it"),
                               (merge_group(head_sha="9" * 39), "merge_group_policy.py checks it")]:
            with self.subTest(message=message):
                run = self.run_policy(event)
                self.assertNotEqual(run.returncode, 0)
                self.assertIn(message, run.stderr)

    def test_the_workflow_reports_the_check_on_a_merge_group_and_reads_the_pull_request_only_on_its_event(self):
        import check_ci_parity
        spec = check_ci_parity.read_yaml(WORKFLOW.read_text(encoding="utf-8"))
        self.assertEqual(spec["on"]["merge_group"], {"types": ["checks_requested"]})
        self.assertIn("pull_request_target", spec["on"])
        # every queue entry has a group of its own: one shared group would cancel the queue's other runs
        self.assertEqual(spec["concurrency"]["group"], "pr-policy-${{ github.event.pull_request.number || github.ref }}")
        job = spec["jobs"]["metadata"]
        self.assertEqual(job["name"], "PR title and promotion source")
        self.assertNotIn("if", job)
        checkout, *steps = job["steps"]
        # the policy that runs is the target branch's, never the queue commit's
        self.assertEqual(checkout["with"]["ref"],
                         "${{ github.event_name == 'merge_group' && github.event.merge_group.base_ref || github.sha }}")
        for step in steps:
            reads_pull_request = "pull_request" in json.dumps(step.get("env", {})) or "--files-nul" in step["run"]
            with self.subTest(step=step["name"]):
                if step["name"] == "Validate the merge group":
                    self.assertEqual(step["if"], "github.event_name == 'merge_group'")
                    self.assertEqual(step["run"],
                                     'python3 scripts/merge_group_policy.py --git-dir "$RUNNER_TEMP/merge-group.git"')
                else:
                    self.assertEqual(step["if"], "github.event_name == 'pull_request_target'")
                    self.assertTrue(reads_pull_request or "GITHUB_EVENT_PATH" in step["run"]
                                    or "RUNNER_TEMP" in step["run"])
        self.assertEqual([s["name"] for s in steps if s["if"].endswith("'merge_group'")], ["Validate the merge group"])


if __name__ == "__main__":
    unittest.main()
