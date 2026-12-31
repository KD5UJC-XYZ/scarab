# SPDX-License-Identifier: Apache-2.0
"""Every scheduled workflow either tests the commit `nightly-source.yml` resolves, the same one in each of its jobs,
or is listed in `ON_MAIN` with the reason it stays on `main`; a promotion runs all of
them; a job on the resolved commit cannot write the caches a release build reads; and the resolution itself picks the
right commit."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_ci_parity

WORKFLOWS = Path(__file__).resolve().parents[2] / ".github" / "workflows"
SOURCE = "./.github/workflows/nightly-source.yml"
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
# scheduled test of dev -> why a promotion does not wait for it
NOT_FOR_PROMOTION = {"release-candidate-weekly.yml": "the release that follows builds and checks its own candidate"}
OWN_COMMIT = {("conformance.yml", "publish"): "publishes a run started by hand from main, never a scheduled one"}


def workflows():
    return {path.name: check_ci_parity.read_yaml(path.read_text(encoding="utf-8"))
            for path in sorted(WORKFLOWS.glob("*.yml"))}


def scheduled(workflow):
    on = workflow.get("on")
    return isinstance(on, dict) and "schedule" in on


def needs(job):
    value = job.get("needs", [])
    return [value] if isinstance(value, str) else value


def problems(name, workflow):
    """Why a scheduled workflow's jobs may not all test the resolved commit."""
    jobs, found = workflow["jobs"], []
    if jobs.get("source", {}).get("uses") != SOURCE:
        return [f"{name}: no job `source` that uses {SOURCE}, and not listed in ON_MAIN"]
    used = False
    for key, job in jobs.items():
        if key == "source" or (name, key) in OWN_COMMIT:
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

    def test_a_promotion_runs_every_nightly_test_whole(self):
        found = workflows()
        promotion = found["promotion-tests.yml"]
        nightly = {name for name, workflow in found.items()
                   if scheduled(workflow) and name not in ON_MAIN and name not in NOT_FOR_PROMOTION}
        self.assertEqual({job["uses"] for job in promotion["jobs"].values()},
                         {f"./.github/workflows/{name}" for name in nightly})
        self.assertEqual(promotion["on"], {"workflow_dispatch": None}, "no input may narrow the run")
        for key, job in promotion["jobs"].items():
            with self.subTest(key):
                self.assertEqual(set(job) - {"name", "permissions"}, {"uses"}, "no condition and no input")
            # a called workflow is told from its own runs by the caller's name, so no other run can replace it in its queue
            group = str((found[job["uses"].rsplit("/", 1)[1]].get("concurrency") or {}).get("group", "github.run_id"))
            with self.subTest(f"{key} group"):
                self.assertIn("github.run_id", group)
                self.assertTrue("github.workflow" not in group or f"github.workflow == '{promotion['name']}'" in group)
        self.assertEqual({key: spec["default"] for key, spec in
                          found["conformance.yml"]["on"]["workflow_call"]["inputs"].items()},
                         {"ledger-rules": True, "uplc-conformance": True, "cbor-decoding": True},
                         "a scenario left out is not run, and the job still passes")
        for name in nightly:
            call = found[name]["on"]["workflow_call"] or {}
            by_hand = (found[name]["on"]["workflow_dispatch"] or {}).get("inputs") or {}
            for key, spec in (call.get("inputs") or {}).items():
                with self.subTest(f"{name} {key}"):
                    self.assertEqual(spec.get("default"), by_hand[key]["default"])

    def test_the_lists_are_current(self):
        found = workflows()
        for name in ON_MAIN:
            with self.subTest(name):
                self.assertTrue(scheduled(found[name]))
                self.assertNotIn("source", found[name]["jobs"])
        for name in NOT_FOR_PROMOTION:
            self.assertTrue(scheduled(found[name]))
        for name, job in OWN_COMMIT:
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
