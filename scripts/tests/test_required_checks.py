# SPDX-License-Identifier: Apache-2.0
"""The required checks (`promotion_rules.CHECKS`) are jobs the workflows define, each reported on every pull request
to `main` and on every merge group: a required name that no job reports leaves a merge pending for ever.

Only the trigger and condition forms below are read; any other form is refused rather than judged, so a new form
comes here with the events it holds on.

- A pull request trigger (`pull_request` or `pull_request_target`) may filter `branches`, plain names among which
  `main` is one (a pattern that negates, `!main`, is not read), and `types`, which must keep `opened`, `synchronize`
  and `reopened`; nothing else (no `paths`, `paths-ignore` or `branches-ignore`). The merge group trigger is exactly
  `types: [checks_requested]`.
- A job's condition is one of `CONDITIONS`, and so is that of every job it needs, down the chain: a needed job left
  out of an event either leaves the required job pending or makes its `always()` summary fail there. A condition
  that reads no event (a needed job's output) holds on both events as far as this test is concerned, but only on a
  job the required one needs: the required job itself runs on no condition, on `always()` or on the events alone,
  since one that a needed job's output can turn off would leave its check skipped.
"""
import copy
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_ci_parity
import promotion_rules

WORKFLOWS = Path(__file__).resolve().parents[2] / ".github" / "workflows"
PULL_REQUEST_EVENTS = ("pull_request", "pull_request_target")
PULL_REQUEST_TYPES = {"opened", "synchronize", "reopened"}
EVENTS = ("pull_request", "merge_group")
# condition -> the events among EVENTS on which it holds
CONDITIONS = {
    None: set(EVENTS),
    "always()": set(EVENTS),
    "${{ always() }}": set(EVENTS),
    "github.event_name == 'pull_request' || github.event_name == 'merge_group'": set(EVENTS),
    "needs.detect.outputs.run == 'true'": set(EVENTS),
}
# the conditions a required job itself may have: none reads what a needed job produced
REQUIRED_CONDITIONS = {condition for condition in CONDITIONS if not str(condition).startswith("needs.")}


def workflows():
    return {path.name: check_ci_parity.read_yaml(path.read_text(encoding="utf-8"))
            for path in sorted(WORKFLOWS.glob("*.yml"))}


def triggers(workflow):
    on = workflow.get("on")
    return on if isinstance(on, dict) else {}


def trigger_problems(file, workflow):
    on, problems = triggers(workflow), []
    events = [event for event in PULL_REQUEST_EVENTS if event in on]
    if not events:
        problems.append(f"{file} does not run on pull requests")
    for event in events:
        spec = on[event] or {}
        if not isinstance(spec, dict) or set(spec) - {"branches", "types"}:
            problems.append(f"{file}: {event} has a filter other than branches and types")
            continue
        branches = spec.get("branches")
        if branches is not None and (not isinstance(branches, list)
                                     or any(not isinstance(b, str) or b.startswith("!") for b in branches)):
            problems.append(f"{file}: {event} has a branch pattern that negates, which this test does not read")
        elif branches is not None and "main" not in branches:
            problems.append(f"{file}: {event} leaves out main")
        if "types" in spec and not PULL_REQUEST_TYPES <= set(spec["types"]):
            problems.append(f"{file}: {event} leaves out opened, synchronize or reopened")
    if on.get("merge_group") != {"types": ["checks_requested"]}:
        problems.append(f"{file} does not run on a merge group")
    return problems


def job_problems(file, workflow, job_id):
    """Why the job, or a job it needs to run, may not run on a pull request or a merge group."""
    problems, seen, todo = [], set(), [job_id]
    while todo:
        current = todo.pop()
        if current in seen:
            continue
        seen.add(current)
        job = (workflow.get("jobs") or {}).get(current)
        if not isinstance(job, dict):
            problems.append(f"{file}: job {current} is not defined")
            continue
        condition = job.get("if")
        if condition not in CONDITIONS:
            problems.append(f"{file}: job {current}: the condition {condition!r} is not a form this test reads")
            continue
        problems += [f"{file}: job {current} does not run on {event}" for event in EVENTS
                     if event not in CONDITIONS[condition]]
        needs = job.get("needs") or []
        todo += [needs] if isinstance(needs, str) else list(needs)
    return problems


def problems(found):
    """Every way a required name may go unreported in the workflows `found` (file name -> workflow)."""
    out = []
    for name in promotion_rules.CHECKS:
        jobs = [(file, job_id, workflow) for file, workflow in found.items()
                for job_id, job in (workflow.get("jobs") or {}).items() if job.get("name") == name]
        if len(jobs) != 1:
            out.append(f"{name!r} is the name of {len(jobs)} jobs, not one")
            continue
        (file, job_id, workflow), = jobs
        condition = workflow["jobs"][job_id].get("if")
        if condition in CONDITIONS and condition not in REQUIRED_CONDITIONS:
            out.append(f"{file}: job {job_id}, a required check, runs on {condition!r}: what a needed job produced "
                       "can skip it; give it always() and judge the output inside")
        out += trigger_problems(file, workflow) + job_problems(file, workflow, job_id)
    return out


class RequiredChecksTests(unittest.TestCase):
    def test_every_required_name_is_one_job_reported_on_pull_requests_and_merge_groups(self):
        self.assertEqual(problems(workflows()), [])

    def test_the_list_names_each_check_once(self):
        self.assertEqual(len(promotion_rules.CHECKS), len(set(promotion_rules.CHECKS)))

    def mutated(self, file, change):
        found = copy.deepcopy(workflows())
        change(found[file])
        return problems(found)

    def test_each_evasion_is_refused(self):
        def set_in(*path_and_value):
            *path, value = path_and_value
            def change(workflow):
                at = workflow
                for key in path[:-1]:
                    at = at[key]
                at[path[-1]] = value
            return change
        def delete(*path):
            def change(workflow):
                at = workflow
                for key in path[:-1]:
                    at = at[key]
                del at[path[-1]]
            return change
        for file, change, message in [
            ("security.yml", set_in("on", "pull_request", {"paths-ignore": ["docs/**"]}), "other than branches"),
            ("security.yml", set_in("on", "pull_request", {"paths": ["scripts/**"]}), "other than branches"),
            ("ci.yml", set_in("on", "pull_request", "branches-ignore", ["main"]), "other than branches"),
            ("ci.yml", set_in("on", "pull_request", "branches", ["dev"]), "leaves out main"),
            ("ci.yml", set_in("on", "pull_request", "branches", ["main", "!main"]), "negates"),
            ("fuzz-gate.yml", set_in("on", "pull_request", "branches", ["!release/*", "main"]), "negates"),
            ("fuzz-gate.yml", set_in("jobs", "gate", "if", "needs.detect.outputs.run == 'true'"),
             "can skip it"),
            ("ci.yml", set_in("on", "pull_request", "types", ["opened", "reopened"]), "synchronize"),
            ("pr-policy.yml", set_in("on", "pull_request_target", "types", ["opened", "edited"]), "synchronize"),
            ("security.yml", delete("on", "pull_request"), "does not run on pull requests"),
            ("security.yml", delete("on", "merge_group"), "does not run on a merge group"),
            ("security.yml", set_in("on", "merge_group", {"types": ["destroyed"]}), "does not run on a merge group"),
            ("ci.yml", set_in("jobs", "dependency-review", "if", "github.event_name == 'pull_request'"),
             "not a form this test reads"),
            ("ci.yml", set_in("jobs", "scripts", "if", "github.event_name != 'pull_request'"),
             "not a form this test reads"),
            ("ci.yml", set_in("jobs", "scala", "if", "${{ always() && github.event_name != 'merge_group' }}"),
             "not a form this test reads"),
            ("ci.yml", set_in("jobs", "scala-build", "if", "github.event_name == 'push'"),
             "not a form this test reads"),
            ("cuddle-crosscheck.yml", set_in("jobs", "gate", "needs", ["missing"]), "job missing is not defined"),
            ("security.yml", set_in("jobs", "semgrep", "name", "semgrep"), "is the name of 0 jobs"),
        ]:
            with self.subTest(file=file, message=message):
                found = self.mutated(file, change)
                self.assertTrue(any(message in problem for problem in found), found)
        # a job needed down the chain that does not run is refused, behind an always() summary too
        found = self.mutated("ci.yml", set_in("jobs", "changes", "if", "github.event_name == 'push'"))
        self.assertTrue(any("job changes" in problem for problem in found), found)


if __name__ == "__main__":
    unittest.main()
