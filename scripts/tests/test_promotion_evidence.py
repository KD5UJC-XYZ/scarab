# SPDX-License-Identifier: Apache-2.0
"""A commit may be promoted only when it is on dev and the newest run of the promotion's tests on its own branch passed,
job by job."""
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_ci_parity
import pr_policy as policy
import promotion_evidence as evidence

WORKFLOWS = Path(__file__).resolve().parents[2] / ".github" / "workflows"
SHA, OTHER = "a" * 40, "b" * 40


def run(number=1, **changes):
    return {"id": number, "head_branch": f"promote/{SHA}", "head_sha": SHA, "event": "workflow_dispatch",
            "path": ".github/workflows/promotion-tests.yml", "status": "completed", "conclusion": "success",
            "run_attempt": 1, "head_repository": {"full_name": "example/scarab"}, **changes}


def job(name, conclusion="success"):
    return {"name": name, "status": "completed" if conclusion else "in_progress", "conclusion": conclusion}


def passed():
    return [job(f"{test} / {part}") for test in sorted(evidence.TESTS) for part in ("source / commit under test", "run")
            ] + [job(name) for name in sorted(evidence.PREPARES)
                 ] + [job(name, "skipped") for name in sorted(evidence.MAY_SKIP)]


class Api:
    def __init__(self, runs=None, jobs=None, base=SHA, page=100, total=None):
        self.runs, self.base, self.page, self.total = [run()] if runs is None else runs, base, page, total
        jobs = jobs if isinstance(jobs, dict) else {1: passed() if jobs is None else jobs}
        self.jobs = {number: [{"id": at, **job} for at, job in enumerate(held)] for number, held in jobs.items()}

    def __call__(self, path):
        if "/compare/" in path:
            return json.dumps({"merge_base_commit": {"sha": self.base}})
        if "/workflows/" in path:
            at = (int(path.rsplit("page=", 1)[1]) - 1) * self.page
            return json.dumps({"total_count": len(self.runs), "workflow_runs": self.runs[at:at + self.page]})
        jobs = self.jobs[int(path.split("/runs/")[1].split("/")[0])]
        assert "/attempts/1/jobs?" in path
        at = (int(path.rsplit("page=", 1)[1]) - 1) * self.page
        return json.dumps({"total_count": self.total or len(jobs), "jobs": jobs[at:at + self.page]})


class PromotionEvidenceTest(unittest.TestCase):
    def check(self, **kwargs):
        return evidence.check_commit(Api(**kwargs), "example/scarab", SHA)

    def refused(self, message, **kwargs):
        with self.assertRaisesRegex(policy.PolicyError, message):
            self.check(**kwargs)

    def test_a_commit_of_dev_whose_tests_passed(self):
        self.assertEqual(self.check(), 1)
        self.assertEqual(self.check(page=4), 1, "every page of jobs is read")

    def test_a_commit_that_is_not_on_dev(self):
        self.refused("not a commit of dev", base=OTHER)

    def test_only_a_run_of_the_promotion_itself_counts(self):
        self.refused("have not run", runs=[])
        for change in ({"head_branch": "dev"}, {"head_branch": "main"}, {"head_sha": OTHER}, {"event": "push"},
                       {"path": ".github/workflows/e2e.yml"}, {"head_repository": {"full_name": "fork/scarab"}}):
            with self.subTest(change):
                self.refused("have not run", runs=[run(**change)])

    def test_every_page_of_runs_is_read(self):
        self.assertEqual(self.check(runs=[run(n) for n in range(5, 0, -1)], page=2, jobs={5: passed()}), 5)

    def test_a_run_that_starts_between_two_pages_is_not_missed(self):
        pages = ([3, 2], [2, 1])
        for name, totals in (("the total grew", (3, 4)), ("a run came twice", (4, 4))):
            def api(path, totals=totals):
                at = int(path.rsplit("page=", 1)[1]) - 1
                return json.dumps({"total_count": totals[at], "workflow_runs": [run(n) for n in pages[at]]})
            with self.subTest(name), self.assertRaisesRegex(policy.PolicyError, "ask again"):
                evidence.runs(api, "example/scarab", SHA)

    def test_the_newest_run_counts(self):
        failed = [job("e2e / run", "failure")]
        self.refused("did not all pass: e2e / run: failure", runs=[run(1), run(2)], jobs={1: passed(), 2: failed})
        self.assertEqual(self.check(runs=[run(2), run(1)], jobs={1: failed, 2: passed()}), 2)
        self.refused("still running", runs=[run(1), run(2, status="in_progress", conclusion=None)])

    def test_a_run_that_was_run_again_does_not_count(self):
        self.refused(f"only a first attempt counts.*--repository example/scarab --commit {SHA} --test-again",
                     runs=[run(run_attempt=2)])
        self.refused("only a first attempt counts", runs=[run(1), run(2, run_attempt=2)])

    def test_an_incomplete_record_hides_nothing(self):
        for change in ({"head_sha": None}, {"id": "2"}, {"path": None}, {"run_attempt": None},
                       {"head_repository": None}, {"head_repository": {}}, {"head_repository": {"full_name": ""}}):
            with self.subTest(change):
                self.refused("incomplete", runs=[run(1), run(2) | change])

    def test_every_job_counts_whatever_the_run_says(self):
        for conclusion in ("failure", "cancelled", "skipped", "timed_out", None):
            with self.subTest(conclusion):
                self.refused("did not all pass", jobs=passed() + [job("e2e / pool", conclusion)])
        self.refused("ended failure", runs=[run(conclusion="failure")])

    def test_a_missing_test_or_one_with_only_its_first_job(self):
        for keep in (lambda name: not name.startswith("fuzz"), lambda name: name != "fuzz / run",
                     lambda name: name != "e2e / run"):
            self.refused("lacked tests", jobs=[j for j in passed() if keep(j["name"])])

    def test_jobs_that_were_not_all_read(self):
        self.refused("not all read", total=99)
        jobs = passed()
        self.refused("not all read", jobs=[{"id": 1, **jobs[0]}, {"id": 1, **jobs[0]}, *jobs[2:]])

    def test_a_test_that_main_does_not_know_yet_must_pass_and_refuses_nothing(self):
        self.assertEqual(self.check(jobs=passed() + [job("soak / run")]), 1)
        self.refused("did not all pass", jobs=passed() + [job("soak / run", "failure")])
        self.refused("lacked tests: .'soak'.", jobs=passed() + [job("soak / source / commit under test")])

    def test_the_names_are_those_of_the_workflows(self):
        workflow = check_ci_parity.read_yaml((WORKFLOWS / evidence.WORKFLOW).read_text(encoding="utf-8"))
        self.assertEqual({job["name"] for job in workflow["jobs"].values()}, evidence.TESTS)
        conformance = check_ci_parity.read_yaml((WORKFLOWS / "conformance.yml").read_text(encoding="utf-8"))["jobs"]
        self.assertEqual({f"conformance / {conformance[key]['name']}" for key in ("drift", "turbo", "publish")},
                         evidence.MAY_SKIP)
        plans = {test: check_ci_parity.read_yaml((WORKFLOWS / f"{test}.yml").read_text(encoding="utf-8"))["jobs"]["plan"]
                 for test in ("e2e", "fuzz")}
        self.assertEqual({f"{test} / {plan['name']}" for test, plan in plans.items()}, evidence.PREPARES)


if __name__ == "__main__":
    unittest.main()
