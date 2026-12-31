# SPDX-License-Identifier: Apache-2.0
"""Every scheduled workflow either tests the commit `nightly-source.yml` resolves, the same one in each of its jobs,
or is listed in `ON_MAIN` with the reason it stays on `main`; each nightly records its verdict on that commit; a job on
the resolved commit cannot write the caches a release build reads; and the resolution itself picks the right commit."""
import copy
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_ci_parity

WORKFLOWS = Path(__file__).resolve().parents[2] / ".github" / "workflows"
SOURCE = "./.github/workflows/nightly-source.yml"
VERDICT = "./.github/workflows/nightly-verdict.yml"
RESOLVED = "${{ needs.source.outputs.sha }}"
# scheduled workflow -> why its schedule reads `main`
ON_MAIN = {
    "conformance-sources.yml": "compares the pinned upstream sources with their upstream, not Scarab's code",
    "cuddle-crosscheck.yml": "a required check: the merge queue runs it on every change that enters dev",
    "dependency-graph.yml": "GitHub keeps the dependency graph of the default branch",
    "flaky-tests.yml": "reads CI runs of every branch; its checkout is only the detector",
    "project-health.yml": "reports on CI's runs on main; its checkout is only the report's program",
    "reference-watch.yml": "watches upstream releases, not Scarab's code",
    "triage.yml": "works on issues and the roadmap snapshot with write access, from main only",
}
# (workflow, job) -> why a job of a workflow that uses the resolved commit checks out the run's own
# workflow -> why it records no verdict on the tested commit
NO_VERDICT = {"release-candidate-weekly.yml": "weekly, so a commit seldom has one; the release builds its own candidate"}
# (workflow, job) -> why the verdict does not read the job
NOT_JUDGED = {
    ("conformance.yml", "turbo"): "a measurement that never turns the run red",
    ("conformance.yml", "drift"): "red when upstream moves, with nothing changed in Scarab",
    ("conformance.yml", "publish"): "publishes what the judged jobs wrote",
}
OWN_COMMIT = {("conformance.yml", "publish"): "publishes a run started by hand from main, never a scheduled one"}


# inputs that never make a run test less than the nightly run does
NOT_NARROWING = {"repeat", "uplc-turbo", "uplc-turbo-any-cpu", "drift", "publish"}


def workflows():
    return {path.name: check_ci_parity.read_yaml(path.read_text(encoding="utf-8"))
            for path in sorted(WORKFLOWS.glob("*.yml"))}


def scheduled(workflow):
    on = workflow.get("on")
    return isinstance(on, dict) and "schedule" in on


def needs(job):
    value = job.get("needs", [])
    return [value] if isinstance(value, str) else value


def verdict_problems(name, workflow):
    """Why a nightly workflow's verdict may miss a job, or be written for a run that tested less."""
    jobs = workflow["jobs"]
    verdict = jobs.get("verdict", {})
    if verdict.get("uses") != VERDICT:
        return [f"{name}: no job `verdict` that uses {VERDICT}"]
    judged = {job for job in jobs if job not in ("source", "verdict") and (name, job) not in NOT_JUDGED}
    values, found = verdict.get("with", {}), []
    if set(needs(verdict)) != judged | {"source"}:
        found.append(f"{name}: the verdict does not need exactly the judged jobs {sorted(judged)}")
    passed = values.get("passed", "").removeprefix("${{ ").removesuffix(" }}").split(" && ")
    if sorted(passed) != sorted(f"needs.{job}.result == 'success'" for job in judged):
        found.append(f"{name}: the verdict does not pass exactly when every judged job does")
    if values.get("sha") != RESOLVED or values.get("name") != name.removesuffix(".yml"):
        found.append(f"{name}: the verdict is not on the resolved commit under the workflow's name")
    condition = verdict.get("if", "")
    if not condition.startswith("${{ !cancelled() && needs.source.result == 'success' && "
                                "(github.event_name == 'schedule' || github.event_name == 'workflow_dispatch'"):
        found.append(f"{name}: the verdict may be written for another event or a cancelled run")
    narrowing = {"scenarios", "repetitions", "measurements", "cases", "first-seed", "seeds", "seed", "duration",
                 "ledger-rules", "uplc-conformance", "cbor-decoding"}
    offered = set(((workflow["on"].get("workflow_dispatch") or {}).get("inputs") or {}))
    read = set(re.findall(r"inputs\.([a-z-]+)", condition))
    if unread := sorted((offered & narrowing) - read):
        found.append(f"{name}: a run narrowed by {unread} would record a verdict")
    if unknown := sorted(offered - narrowing - NOT_NARROWING):
        found.append(f"{name}: say whether {unknown} makes a run test less")
    return found


def problems(name, workflow):
    """Why a scheduled workflow's jobs may not all test the resolved commit."""
    jobs, found = workflow["jobs"], []
    if jobs.get("source", {}).get("uses") != SOURCE:
        return [f"{name}: no job `source` that uses {SOURCE}, and not listed in ON_MAIN"]
    used = False
    for key, job in jobs.items():
        if key == "source" or job.get("uses") == VERDICT or (name, key) in OWN_COMMIT:
            continue
        refs = [(step.get("with") or {}).get("ref") for step in job.get("steps", [])
                if str(step.get("uses", "")).startswith("actions/checkout@")]
        if "uses" in job:
            refs.append((job.get("with") or {}).get("expected-commit"))
        for ref in refs:
            used = True
            if ref != RESOLVED or "source" not in needs(job):
                found.append(f"{name}: job {key} does not check out the resolved commit")
        caches = any(str(step.get("uses", "")).startswith("actions/cache") for step in job.get("steps", []))
        if (refs or caches) and job.get("cache-mode") != "read":
            found.append(f"{name}: job {key} may write a cache")
    if not used:
        found.append(f"{name}: no job uses the resolved commit")
    return found


class ScheduledWorkflowsTest(unittest.TestCase):
    def test_each_tests_the_resolved_commit_or_is_listed(self):
        for name, workflow in workflows().items():
            if scheduled(workflow) and name not in ON_MAIN:
                with self.subTest(name):
                    self.assertEqual(problems(name, workflow), [])

    def test_each_nightly_records_its_verdict(self):
        for name, workflow in workflows().items():
            if scheduled(workflow) and name not in ON_MAIN and name not in NO_VERDICT:
                with self.subTest(name):
                    self.assertEqual(verdict_problems(name, workflow), [])

    def test_a_verdict_that_misses_a_job_or_an_input_is_found(self):
        good = workflows()["e2e.yml"]
        for change in (lambda w: w["jobs"].update(more={"steps": []}),
                       lambda w: w["jobs"].pop("verdict"),
                       lambda w: w["jobs"]["verdict"]["with"].update(passed="${{ needs.devnet.result == 'success' }}"),
                       lambda w: w["jobs"]["verdict"]["with"].update(sha="${{ github.sha }}"),
                       lambda w: w["jobs"]["verdict"].update({"if": "${{ always() }}"}),
                       lambda w: w["on"]["workflow_dispatch"]["inputs"].update(cases={}),
                       lambda w: w["on"]["workflow_dispatch"]["inputs"].update(other={})):
            bad = copy.deepcopy(good)
            change(bad)
            self.assertNotEqual(verdict_problems("e2e.yml", bad), [])

    def test_the_lists_are_current(self):
        found = workflows()
        for name in ON_MAIN:
            with self.subTest(name):
                self.assertTrue(scheduled(found[name]))
                self.assertNotIn("source", found[name]["jobs"])
        for name in NO_VERDICT:
            self.assertNotIn("verdict", found[name]["jobs"])
        for name, job in [*OWN_COMMIT, *NOT_JUDGED]:
            with self.subTest(job):
                self.assertIn(job, found[name]["jobs"])

    def test_a_job_on_another_commit_is_found(self):
        checkout = {"uses": "actions/checkout@x", "with": {"ref": RESOLVED}}
        good = {"jobs": {"source": {"uses": SOURCE}, "a": {"needs": ["source"], "cache-mode": "read", "steps": [checkout]}}}
        self.assertEqual(problems("w.yml", good), [])
        for bad in ({"needs": ["source"], "cache-mode": "read", "steps": [{"uses": "actions/checkout@x"}]},
                    {"cache-mode": "read", "steps": [checkout]},
                    {"needs": ["source"], "steps": []},
                    {"needs": ["source"], "steps": [checkout]}):
            with self.subTest(bad):
                self.assertEqual(len(problems("w.yml", {"jobs": {**good["jobs"], "a": bad}})), 1)
        saves = {"needs": ["a"], "steps": [{"uses": "actions/cache/save@x"}]}
        self.assertEqual(len(problems("w.yml", {"jobs": {**good["jobs"], "b": saves}})), 1)
        self.assertEqual(len(problems("w.yml", {"jobs": {"a": good["jobs"]["a"]}})), 1)


class ResolutionTest(unittest.TestCase):
    MAIN, DEV = "a" * 40, "b" * 40

    def resolve(self, event, ahead, dev=DEV, attempt=1):
        """The exit status and the outputs of the workflow's own script, with a stub `gh`."""
        step = workflows()["nightly-source.yml"]["jobs"]["resolve"]["steps"][0]
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            stub = root / "gh"
            stub.write_text("#!/bin/sh\ncase \"$2\" in\n"
                            f"  */git/ref/heads/dev) echo '{dev}' ;;\n"
                            f"  */compare/{self.MAIN}...{dev}*) echo '{ahead}' ;;\n"
                            "  *) exit 1 ;;\nesac\n", encoding="utf-8")
            stub.chmod(0o755)
            output = root / "output"
            output.touch()
            done = subprocess.run(["bash", "-c", step["run"]], capture_output=True, text=True, check=False, env={
                "PATH": f"{root}{os.pathsep}{os.environ['PATH']}", "EVENT": event, "GITHUB_SHA": self.MAIN,
                "GITHUB_REF_NAME": "main", "GITHUB_RUN_ATTEMPT": str(attempt), "GITHUB_REPOSITORY": "o/r", "GITHUB_OUTPUT": str(output),
                "GITHUB_STEP_SUMMARY": str(root / "summary")})
            return done.returncode, output.read_text(encoding="utf-8")

    def test_a_schedule_tests_dev_when_it_is_ahead(self):
        self.assertEqual(self.resolve("schedule", 3), (0, f"sha={self.DEV}\n"))

    def test_a_schedule_tests_main_when_dev_has_nothing_more(self):
        self.assertEqual(self.resolve("schedule", 0), (0, f"sha={self.MAIN}\n"))

    def test_another_event_tests_its_own_commit(self):
        for event in ("workflow_dispatch", "push", "pull_request"):
            with self.subTest(event):
                self.assertEqual(self.resolve(event, 3), (0, f"sha={self.MAIN}\n"))

    def test_a_schedule_is_not_resolved_again(self):
        status, output = self.resolve("schedule", 3, attempt=2)
        self.assertEqual((status, output), (1, ""))
        self.assertEqual(self.resolve("workflow_dispatch", 3, attempt=2), (0, f"sha={self.MAIN}\n"))

    def test_an_answer_that_is_no_commit_or_count_fails(self):
        for ahead, dev in (("null", self.DEV), ("", self.DEV), (3, "null")):
            with self.subTest(ahead=ahead, dev=dev):
                status, output = self.resolve("schedule", ahead, dev)
                self.assertNotEqual(status, 0)
                self.assertEqual(output, "")


if __name__ == "__main__":
    unittest.main()
