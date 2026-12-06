# SPDX-License-Identifier: Apache-2.0
"""The required checks (`promotion_rules.CHECKS`) are jobs the workflows define, each reported on every pull request
to `main`: a required name that no job reports leaves a merge pending for ever."""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_ci_parity
import promotion_rules

WORKFLOWS = Path(__file__).resolve().parents[2] / ".github" / "workflows"
PULL_REQUEST_EVENTS = ("pull_request", "pull_request_target")


def workflows():
    return {path.name: check_ci_parity.read_yaml(path.read_text(encoding="utf-8"))
            for path in sorted(WORKFLOWS.glob("*.yml"))}


def jobs_named(name):
    """(workflow file, job id, job, workflow) for every job whose `name` is `name`."""
    return [(file, job_id, job, workflow) for file, workflow in workflows().items()
            for job_id, job in (workflow.get("jobs") or {}).items() if job.get("name") == name]


def triggers(workflow):
    on = workflow.get("on")
    return on if isinstance(on, dict) else {}


class RequiredChecksTests(unittest.TestCase):
    def test_every_required_name_is_one_job_that_runs_on_pull_requests_to_main(self):
        for name in promotion_rules.CHECKS:
            with self.subTest(name=name):
                found = jobs_named(name)
                self.assertEqual(len(found), 1, f"{name!r} is the name of {len(found)} jobs, not one")
                file, _, job, workflow = found[0]
                on = triggers(workflow)
                events = [event for event in PULL_REQUEST_EVENTS if event in on]
                self.assertTrue(events, f"{file} does not run on pull requests")
                for event in events:
                    branches = (on[event] or {}).get("branches")
                    self.assertTrue(branches is None or "main" in branches, f"{file}: {event} leaves out main")
                    self.assertNotIn("paths", on[event] or {}, f"{file}: a path filter can leave {name!r} pending")

    def test_the_list_names_each_check_once(self):
        self.assertEqual(len(promotion_rules.CHECKS), len(set(promotion_rules.CHECKS)))


if __name__ == "__main__":
    unittest.main()
