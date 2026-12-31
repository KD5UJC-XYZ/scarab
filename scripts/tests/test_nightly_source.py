# SPDX-License-Identifier: Apache-2.0
"""Every scheduled workflow either tests the commit `nightly-source.yml` resolves, the same one in each of its jobs,
or is listed in `ON_MAIN` with the reason it stays on `main`; a promotion runs all of
them; a job on the resolved commit cannot write the caches a release build reads; and the resolution itself picks the
right commit."""
import json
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


def conformance_problems(workflow):
    """Why a call without inputs may not run each scenario of the `reports` job's nightly run: one left out is not run,
    and the job still passes."""
    (step,) = [s for s in workflow["jobs"]["reports"]["steps"] if s.get("name") == "Write and check the reports"]
    chosen = re.findall(r'^if \[ "\$(\w+)" = true \]; then scenarios\+=\(([\w-]+)\); fi$', step["run"], re.MULTILINE)
    inputs, found = workflow["on"]["workflow_call"]["inputs"], []
    if not chosen or len(chosen) != step["run"].count("scenarios+=") or '"${scenarios[@]}" \\\n' not in step["run"]:
        found.append("the scenarios are not each chosen by a variable of their own")
    for variable, scenario in chosen:
        if step["env"].get(variable) != f"${{{{ github.event_name == 'schedule' || inputs.{scenario} }}}}":
            found.append(f"{scenario} is not run by a schedule and by its input")
    if inputs != {scenario: {"type": "boolean", "default": True} for _, scenario in chosen}:
        found.append(f"a call's inputs {inputs} are not the scenarios, each on by default")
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
        self.assertEqual(conformance_problems(found["conformance.yml"]), [])
        for name in nightly:
            call = found[name]["on"]["workflow_call"] or {}
            by_hand = (found[name]["on"]["workflow_dispatch"] or {}).get("inputs") or {}
            for key, spec in (call.get("inputs") or {}).items():
                with self.subTest(f"{name} {key}"):
                    self.assertEqual(spec.get("default"), by_hand[key]["default"])

    def test_a_scenario_that_a_promotion_leaves_out_is_found(self):
        def changed(change):
            workflow = workflows()["conformance.yml"]
            (step,) = [s for s in workflow["jobs"]["reports"]["steps"] if s.get("name") == "Write and check the reports"]
            change(workflow, step)
            return conformance_problems(workflow)

        def fourth(condition):
            def change(_, step):
                step["env"]["FOURTH"] = condition
                step["run"] = 'if [ "$FOURTH" = true ]; then scenarios+=(fourth); fi\n' + step["run"]
            return change
        self.assertEqual(changed(lambda workflow, step: None), [])
        for change in (
                fourth("${{ github.event_name == 'schedule' }}"),
                fourth("${{ github.event_name == 'schedule' || inputs.fourth }}"),
                lambda _, step: step.update(run="scenarios+=(fourth)\n" + step["run"]),
                lambda _, step: step.update(run=step["run"].replace('"${scenarios[@]}"', '"${scenarios[@]}" fourth')),
                lambda workflow, _: workflow["on"]["workflow_call"]["inputs"]["ledger-rules"].update(default=False)):
            self.assertNotEqual(changed(change), [])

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


class FuzzPlanTest(unittest.TestCase):
    def plan(self, **inputs):
        """(exit status, {output: value}) of the script that plans the fuzz jobs."""
        step = workflows()["fuzz.yml"]["jobs"]["plan"]["steps"][0]
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp) / "output"
            output.touch()
            done = subprocess.run(["bash", "-e", "-c", step["run"]], capture_output=True, text=True, check=False, env={
                "PATH": os.environ["PATH"], "GITHUB_OUTPUT": str(output), **inputs})
            return done.returncode, dict(line.split("=", 1) for line in output.read_text(encoding="utf-8").splitlines())

    def test_every_seed_is_in_one_job(self):
        for first in (0, 7, 10**15, 10**18 - 1):
            for seeds in (1, 3, 4, 5, 8, 9):
                with self.subTest(first=first, seeds=seeds):
                    status, out = self.plan(INPUT_FIRST_SEED=str(first), INPUT_SEEDS=str(seeds))
                    runs = json.loads(out["runs"])
                    self.assertEqual((status, out["cases"], out["seeds"]), (0, "60000", str(seeds)))
                    self.assertLessEqual(len(runs), 4)
                    self.assertTrue(all(isinstance(run["first"], str) for run in runs), "a number would be rounded")
                    self.assertEqual([int(run["first"]) + i for run in runs for i in range(run["count"])],
                                     list(range(first, first + seeds)))

    def test_leading_zeros_are_dropped(self):
        _, out = self.plan(INPUT_CASES="0100", INPUT_FIRST_SEED="0008", INPUT_SEEDS="01")
        self.assertEqual((out["cases"], out["seeds"], json.loads(out["runs"])), ("100", "1", [{"first": "8", "count": 1}]))
        self.assertEqual(json.loads(self.plan(INPUT_FIRST_SEED="000", INPUT_SEEDS="1")[1]["runs"])[0]["first"], "0")

    def test_what_is_no_number_or_plans_nothing_is_refused(self):
        for inputs in ({"INPUT_FIRST_SEED": "x"}, {"INPUT_FIRST_SEED": "-1"}, {"INPUT_FIRST_SEED": "1" * 19},
                       {"INPUT_SEEDS": "0"}, {"INPUT_CASES": "1 2"}):
            with self.subTest(inputs):
                self.assertEqual(self.plan(**inputs), (1, {}))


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
