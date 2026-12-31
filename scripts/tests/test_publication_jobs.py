# SPDX-License-Identifier: Apache-2.0
"""Which jobs of release-publication.yml run: a fresh publication, one that takes up a retained candidate, and one of a
release that is out already. GitHub skips a job without a status function in its condition when any job before it, however
far back, was skipped or failed, so a run could end green with nothing published."""
from pathlib import Path
import re
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from check_ci_parity import read_yaml

JOBS = read_yaml((Path(__file__).resolve().parents[2] / ".github/workflows/release-publication.yml").read_text(
    encoding="utf-8"))["jobs"]
AFTER = ["stage", "verify-staged", "publish", "verify-public", "finalize"]


def needs(name):
    found = JOBS[name].get("needs", [])
    return [found] if isinstance(found, str) else found


def before(name):
    return {name} | {job for need in needs(name) for job in before(need)}


def run(inputs, status, failed=()):
    """The result of each job, by GitHub's rules, when the jobs of `failed` fail and `stage` reports `status`."""
    results = {}

    def value(match):
        kind, job, rest = match.group("kind", "job", "rest")
        if kind == "inputs":
            return repr(inputs.get(job, ""))
        return repr(results[job] if rest == ".result" else status if results[job] == "success" else "")
    for name, job in JOBS.items():
        assert all(need in results for need in needs(name)), "the file lists a job after those it needs"
        text = re.sub(r"^\$\{\{(.*)\}\}$", r"\1", str(job.get("if", "success()")).strip()).strip()
        alone = "always()" in text or "cancelled()" in text
        text = re.sub(r"(?P<kind>needs|inputs)\.(?P<job>[a-z-]+)(?P<rest>\.result|\.outputs\.status)?", value, text)
        for old, new in (("always()", "True"), ("!cancelled()", "True"), ("success()", "True"), ("&&", " and "),
                         ("||", " or ")):
            text = text.replace(old, new)
        goes = eval(text, {"__builtins__": {}}) and (
            alone or all(results[earlier] == "success" for earlier in before(name) - {name}))
        results[name] = "skipped" if not goes else "failure" if name in failed else "success"
    return results


class PublicationJobsTest(unittest.TestCase):
    FRESH = {"operation": "publish"}
    RETAINED = {"operation": "publish", "candidate-run-id": "7"}

    def ran(self, *args, **kwargs):
        results = run(*args, **kwargs)
        return [name for name in AFTER if results[name] == "success"]

    def test_a_publication_runs_to_its_end_with_a_new_and_with_a_retained_candidate(self):
        for inputs in (self.FRESH, self.RETAINED):
            with self.subTest(inputs):
                self.assertEqual(self.ran(inputs, "draft-staged"), AFTER)
                self.assertEqual(self.ran(inputs, "verified"), AFTER)

    def test_one_that_is_out_already_is_finished(self):
        for inputs in (self.FRESH, self.RETAINED):
            with self.subTest(inputs):
                self.assertEqual(self.ran(inputs, "published"), ["stage", "verify-public", "finalize"])
                self.assertEqual(self.ran(inputs, "aliased"), ["stage"])

    def test_a_reservation_publishes_nothing(self):
        self.assertEqual(self.ran({"operation": "reserve"}, "draft-staged"), [])

    def test_nothing_goes_on_after_a_failure(self):
        for name, ran in (("preflight", []), ("exact-cut-controls", []), ("candidate", []), ("select-candidate", []),
                          ("stage", []), ("verify-staged", ["stage"]), ("publish", ["stage", "verify-staged"]),
                          ("verify-public", ["stage", "verify-staged", "publish"])):
            with self.subTest(name):
                self.assertEqual(self.ran(self.FRESH, "draft-staged", failed={name}), ran)


if __name__ == "__main__":
    unittest.main()
