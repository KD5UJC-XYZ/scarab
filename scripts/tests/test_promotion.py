# SPDX-License-Identifier: Apache-2.0
"""The rulesets of the cutover, their owner's audit, and the tool that opens a promotion."""
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import open_promotion
from pr_policy import PolicyError
import promotion_rules as rules
from test_promotion_evidence import OTHER, SHA, job, passed, run

REPO = "example/scarab"


def installed():
    """The rulesets as GitHub returns them to the owner."""
    return [dict(rule, id=index, updated_at="2026-10-21T12:00:00Z", source_type="Repository", source=REPO,
                 current_user_can_bypass="always" if rule["rules"] == [{"type": "creation"}] else "never")
            for index, rule in enumerate(rules.rulesets(200, 300), 1)]


def redacted(actual):
    """As GitHub returns them to an App without administration."""
    return [{key: value for key, value in rule.items() if key != "bypass_actors"} for rule in actual]


def named(name):
    return next(rule for rule in rules.rulesets(200, 300) if rule["name"] == name)


class RulesetTests(unittest.TestCase):
    def test_two_apps_have_one_exception_each_and_main_has_none(self):
        self.assertEqual([(rule["name"], actor["actor_id"], actor["bypass_mode"])
                          for rule in rules.rulesets(200, 300) for actor in rule["bypass_actors"]],
                         [("Scarab dev", 300, "pull_request"), ("Scarab authorized release tags", 200, "always")])
        for apps in ((0, 300), (200, None), ("200", 300), (200, 200), (rules.ACTIONS_APP_ID, 300)):
            with self.subTest(apps), self.assertRaises(PolicyError):
                rules.rulesets(*apps)

    def test_every_reviewed_branch_is_in_one_ruleset_with_every_check(self):
        reviewed = [rule for rule in rules.rulesets(200, 300) if any(r["type"] == "pull_request" for r in rule["rules"])]
        self.assertEqual(sorted(ref for rule in reviewed for ref in rule["conditions"]["ref_name"]["include"]),
                         sorted("refs/heads/" + branch for branch in rules.BRANCHES))
        for rule in reviewed:
            by_type = {r["type"]: r.get("parameters") for r in rule["rules"]}
            queue = by_type.get("merge_queue")
            with self.subTest(rule["name"]):
                self.assertEqual([c["context"] for c in by_type["required_status_checks"]["required_status_checks"]],
                                 rules.CHECKS)
                self.assertEqual(by_type["required_status_checks"]["strict_required_status_checks_policy"],
                                 queue is None, "a queue tests the merged commit; without one the head must be current")
                if queue is not None:
                    self.assertEqual([queue["merge_method"].lower()], by_type["pull_request"]["allowed_merge_methods"])

    def test_main_merges_one_promotion_at_a_time(self):
        queue = next(r["parameters"] for r in named("Scarab main")["rules"] if r["type"] == "merge_queue")
        self.assertEqual((queue["merge_method"], queue["max_entries_to_build"], queue["max_entries_to_merge"]),
                         ("MERGE", 1, 1))

    def verify(self, actual, audit=None, role="release"):
        rules.verify_rulesets(actual, 200, 300, audit=audit, actor_role=role, repository=REPO)

    def test_the_release_app_reads_redacted_rules_against_the_owners_audit(self):
        actual = installed()
        audit = rules.owner_audit(actual, 200, 300, REPO)
        self.verify(actual)
        self.verify(redacted(actual), audit)
        with self.assertRaisesRegex(PolicyError, "owner-reviewed"):
            self.verify(redacted(actual))

    def test_a_changed_rule_or_authority_is_refused(self):
        for index, patch in [(0, {"id": 90}), (0, {"updated_at": "2026-10-21T12:00:01Z"}), (0, {"source": "o/s"}),
                             (0, {"enforcement": "disabled"}), (0, {"current_user_can_bypass": "always"}),
                             (4, {"current_user_can_bypass": "never"}), (5, {"current_user_can_bypass": "always"})]:
            actual = installed()
            audit = rules.owner_audit(actual, 200, 300, REPO)
            actual[index].update(patch)
            with self.subTest(patch), self.assertRaises(PolicyError):
                self.verify(redacted(actual), audit)
        actual = installed()
        audit = rules.owner_audit(actual, 200, 300, REPO)
        actual[0]["bypass_actors"] = [{"actor_id": 200, "actor_type": "Integration", "bypass_mode": "always"}]
        with self.assertRaises(PolicyError):
            self.verify(actual, audit)

    def test_the_audit_needs_the_servers_identity_and_the_actors(self):
        for field in ("bypass_actors", "id", "updated_at", "source", "source_type"):
            actual = installed()
            del actual[0][field]
            with self.subTest(field), self.assertRaises(PolicyError):
                rules.owner_audit(actual, 200, 300, REPO)


def pull(url, **head):
    return {"html_url": url, "number": 7, "head": {"ref": f"promote/{SHA}", "sha": SHA, "repo": {"full_name": REPO}, **head}}


class GitHub:
    """dev at SHA, `ahead` commits before main; a dispatched run ends after `ends` more looks with `jobs`."""

    def __init__(self, runs=(), jobs=None, branch=None, pulls=(), ahead=3, base=SHA, ends=2):
        self.runs, self.jobs, self.branch, self.pulls = list(runs), jobs or {}, branch, list(pulls)
        self.ahead, self.base, self.ends, self.did, self.slept = ahead, base, ends, [], 0
        self.opened = {}

    def __call__(self, *args):
        if args[:2] == ("-X", "PATCH"):
            assert args[3:] == ("-f", "state=closed")
            self.did.append("closed " + args[2].removeprefix(f"repos/{REPO}/"))
            return "{}"
        if args[:2] == ("-X", "POST"):
            fields = dict(a.split("=", 1) for a in args[3:] if a != "-f")
            self.did.append(args[2].removeprefix(f"repos/{REPO}/"))
            if args[2].endswith("/git/refs"):
                self.branch = fields["sha"]
            elif args[2].endswith("/dispatches"):
                assert fields == {"ref": f"promote/{SHA}"}
                self.runs.append(run(len(self.runs) + 1, status="in_progress", conclusion=None))
            else:
                self.pull = fields
                return json.dumps(pull("new", **self.opened))
            return ""
        path, = args
        if path.endswith("/git/ref/heads/dev"):
            return json.dumps({"object": {"sha": SHA}})
        if "/compare/main..." in path:
            return json.dumps({"ahead_by": self.ahead})
        if "/compare/" in path:
            return json.dumps({"merge_base_commit": {"sha": self.base}})
        if "/matching-refs/" in path:
            return json.dumps([{"ref": f"refs/heads/promote/{SHA}", "object": {"sha": self.branch}}]
                              if self.branch else [])
        if "/workflows/promotion-tests.yml/" in path:
            return json.dumps({"total_count": len(self.runs), "workflow_runs": self.runs})
        if "/workflows/" in path:
            return json.dumps({"workflow_runs": [{"conclusion": "failure", "created_at": "2026-12-30T01:00:00Z",
                                                  "html_url": "nightly"}]})
        if "/jobs?" in path:
            jobs = self.jobs.get(int(path.split("/runs/")[1].split("/")[0]), passed())
            return json.dumps({"total_count": len(jobs),
                               "jobs": [{"id": at, **job} for at, job in enumerate(jobs)]})
        assert "/pulls?" in path, path
        return json.dumps(self.pulls)

    def sleep(self, seconds):
        self.slept += seconds
        if self.slept >= 60 * self.ends:
            self.runs[-1].update(status="completed", conclusion="success")

    def promote(self, **kwargs):
        return open_promotion.promote(self, REPO, sleep=self.sleep, clock=lambda: self.slept, **kwargs)


class OpenPromotionTests(unittest.TestCase):
    ALL = ["git/refs", "actions/workflows/promotion-tests.yml/dispatches", "pulls"]

    def test_from_nothing_it_makes_the_branch_tests_it_and_opens_the_pull_request(self):
        api = GitHub()
        self.assertEqual(api.promote(), "new")
        self.assertEqual(api.did, self.ALL)
        self.assertEqual((api.pull["base"], api.pull["head"]), ("main", f"promote/{SHA}"))
        self.assertIn("/actions/runs/1", api.pull["body"])
        self.assertIn("- fuzz: failure, 2026-12-30, nightly", api.pull["body"])

    def test_what_is_done_is_not_done_again(self):
        api = GitHub(runs=[run()], branch=SHA)
        api.promote()
        self.assertEqual(api.did, ["pulls"])
        api = GitHub(runs=[run()], branch=SHA, pulls=[pull("there")])
        self.assertEqual((api.promote(), api.did), ("there", []))
        api = GitHub(runs=[run(status="in_progress", conclusion=None)], branch=SHA)
        api.promote()
        self.assertEqual(api.did, ["pulls"], "a run that is going is waited for")

    def test_a_failure_opens_nothing_and_is_repeated_only_when_asked(self):
        failed = {1: [job("e2e / run", "failure")]}
        api = GitHub(runs=[run(conclusion="failure")], jobs=failed, branch=SHA)
        with self.assertRaisesRegex(PolicyError, "did not all pass"):
            api.promote()
        self.assertEqual(api.did, [])
        api.promote(again=True)
        self.assertEqual(api.did, self.ALL[1:])

    def test_a_nightly_that_cannot_be_read_does_not_stop_a_tested_promotion(self):
        class Unread(GitHub):
            answer = None

            def __call__(self, *args):
                if "/workflows/faults.yml/" in args[0]:
                    if self.answer is None:
                        raise PolicyError("no answer")
                    return self.answer
                return super().__call__(*args)
        for answer in (None, "{}", "[]", '{"workflow_runs": null}', '{"workflow_runs": [{"conclusion": "success"}]}'):
            with self.subTest(answer):
                api = Unread(runs=[run()], branch=SHA)
                api.answer = answer
                self.assertEqual(api.promote(), "new")
                self.assertIn("- faults: could not be read", api.pull["body"])

    def test_what_cannot_be_promoted_is_refused_before_anything_is_made(self):
        for kwargs, message in [(dict(base=OTHER), "not a commit of dev"), (dict(ahead=0), "already holds"),
                                (dict(branch=OTHER), "not at its commit")]:
            api = GitHub(**kwargs)
            with self.subTest(message), self.assertRaisesRegex(PolicyError, message):
                api.promote()
            self.assertEqual(api.did, [])

    def test_a_pull_request_at_another_commit_than_the_tested_one_is_not_presented(self):
        for head in ({"sha": OTHER}, {"ref": f"promote/{OTHER}"}, {"repo": {"full_name": "fork/scarab"}}, {"repo": None}):
            there = GitHub(runs=[run()], branch=SHA, pulls=[pull("there", **head)])
            made = GitHub(runs=[run()], branch=SHA)
            made.opened = head
            for api in (there, made):
                with self.subTest(head):
                    with self.assertRaisesRegex(PolicyError, "was not at the tested commit"):
                        api.promote()
                    self.assertEqual(api.did[-1], "closed pulls/7")

    def test_a_branch_moved_during_the_tests_opens_nothing(self):
        api = GitHub()
        slept = api.sleep

        def moved(seconds):
            slept(seconds)
            api.branch = OTHER
        api.sleep = moved
        with self.assertRaisesRegex(PolicyError, "not at its commit"):
            api.promote()
        self.assertEqual(api.did, self.ALL[:2])

    def test_a_run_that_does_not_end_opens_nothing(self):
        api = GitHub(ends=1000)
        with self.assertRaisesRegex(PolicyError, "not ended in time"):
            api.promote(timeout=300)
        self.assertEqual(api.did, self.ALL[:2])


if __name__ == "__main__":
    unittest.main()
