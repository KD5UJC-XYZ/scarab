# SPDX-License-Identifier: Apache-2.0
import io
import json
import sys
import unittest
from unittest import mock
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import dispatch_e2e as de
import flaky_tests as ft
from flaky_tests import Flake

LOG = ("2026-10-29T23:30:55Z \x1b[31m==> X xyz.kd5ujc.scarab.node.PipelineBackpressureSuite.a failed prefetch is "
       "landed while draining  0.038s munit.ComparisonFailException\n"
       "==> X xyz.kd5ujc.scarab.node.PipelineBackpressureSuite.a failed prefetch is landed while draining  0.040s x\n"
       "[error] Failed: Total 3111, Failed 1\n")


class FlakyCase(unittest.TestCase):
    def test_munit_failures_are_read_once_each_without_colour(self):
        self.assertEqual(ft.failures(LOG), [("PipelineBackpressureSuite", "a failed prefetch is landed while draining")])

    def test_terminal_controls_in_a_test_name_are_not_reported(self):
        self.assertEqual(ft.failures(LOG.replace("prefetch", "prefetch\x1b[2J")), [])

    def test_collect_reports_unknown_jobs_and_keeps_named_failures(self):
        run_url = "https://github.com/KD5UJC-XYZ/scarab/actions/runs/1"
        runs = [{"id": 1, "head_sha": "a", "status": "completed", "conclusion": "failure", "html_url": run_url},
                {"id": 2, "head_sha": "a", "status": "completed", "conclusion": "success"}]
        jobs = [{"id": i, "conclusion": "failure"} for i in (3, 4, 5, 6, 7)]
        actions = f"repos/{ft.REPOSITORY}/actions"
        test = "a failed prefetch is landed while draining"
        spaced = test.replace("failed prefetch", "failed\u00a0prefetch")
        gh = mock.Mock(side_effect=[
            json.dumps([{"workflow_runs": runs}]), json.dumps({"jobs": jobs}),
            ft.GhError(["api"], "gh: unknown flag: --allow-escape-sequences (HTTP 502)"),
            "Could not create the Java Virtual Machine.",
            LOG.replace(test, "  "), LOG.replace(test, f"\x1b[31m{spaced}\x1b[0m"),
            ft.GhError(["api"], "unknown flag: --allow-escape-sequences\n\nUsage: gh api"),
            LOG.replace("PipelineBackpressureSuite", "OtherSuite"),
        ])
        with mock.patch("sys.stderr", new_callable=io.StringIO) as warnings:
            flakes = ft.collect(26, gh)
        self.assertEqual([(f.suite, f.test) for f in flakes],
                         [("PipelineBackpressureSuite", spaced), ("OtherSuite", test)])
        steps = ft.plan(flakes, [], lambda *_: False, {})
        self.assertEqual([step.title for step in steps],
                         [f'Flaky: PipelineBackpressureSuite "{spaced}"', f'Flaky: OtherSuite "{test}"'])
        flagged = [mock.call(["api", "--allow-escape-sequences", f"{actions}/jobs/{job['id']}/logs"]) for job in jobs]
        self.assertEqual(gh.call_args_list[2:], flagged + [mock.call(["api", f"{actions}/jobs/7/logs"])])
        self.assertEqual(warnings.getvalue().splitlines(), [
            f"unknown: {run_url}/job/3 (unreadable job log)",
            f"unknown: {run_url}/job/4 (no MUnit failure found)",
            f"unknown: {run_url}/job/5 (no MUnit failure found)",
        ])

    def test_a_commit_that_failed_and_passed_is_flaky(self):
        runs = [{"id": 1, "head_sha": "a", "conclusion": "failure"}, {"id": 2, "head_sha": "a", "conclusion": "success"},
                {"id": 3, "head_sha": "b", "conclusion": "failure"},
                {"id": 4, "head_sha": "c", "conclusion": "success", "first_attempt": "failure"}]
        self.assertEqual([r["id"] for r in ft.flaky_runs(runs)], [1, 4])

    def test_an_existing_issue_gets_one_comment_and_a_new_suite_one_issue(self):
        f1 = Flake("PipelineBackpressureSuite", "t", "https://run/1", "a" * 40)
        f2 = Flake("PipelineBackpressureSuite", "t", "https://run/2", "b" * 40)
        f3 = Flake("NewSuite", "u", "https://run/3", "c" * 40)
        f4 = Flake("NewSuite", "v", "https://run/4", "d" * 40)
        issues = [{"number": 538, "title": "Flaky: PipelineBackpressureSuite"}]
        steps = ft.plan([f1, f2, f3, f4], issues, lambda n, url: url == "https://run/1", {"NewSuite": "node"})
        self.assertEqual([(s.number, s.flake.run_url) for s in steps], [(538, "https://run/2"), (None, "https://run/3")])
        self.assertEqual(steps[1].labels, ("bug", "area:node", "priority:P2", "status:backlog"))
        self.assertEqual(steps[1].title, 'Flaky: NewSuite "u"')

    def test_a_suite_whose_issue_closed_after_the_run_is_skipped(self):
        flake = Flake("SessionFailureSuite", "t", "https://run/5", "e" * 40, "2026-10-29T18:00:00Z")
        closed = [{"title": "test: SessionFailureSuite hangs", "closed_at": "2026-10-29T22:00:00Z"}]
        self.assertEqual(ft.plan([flake], [], lambda n, u: False, {}, closed), [])
        early = [{"title": "test: SessionFailureSuite hangs", "closed_at": "2026-10-29T17:00:00Z"}]
        self.assertEqual(len(ft.plan([flake], [], lambda n, u: False, {}, early)), 1)

    def test_suites_map_to_the_module_of_their_test_file(self):
        files = ["node/src/test/scala/xyz/kd5ujc/scarab/node/PipelineBackpressureSuite.scala", "node/src/main/A.scala",
                 "tools/scalus-ledger-eval/src/test/scala/x/NestedSuite.scala"]
        self.assertEqual(ft.suite_modules(files), {"PipelineBackpressureSuite": "node",
                                                   "NestedSuite": "scalus-ledger-eval"})


class DispatchCase(unittest.TestCase):
    def fake(self, waiting_per_check):
        calls, checks = [], iter(waiting_per_check)
        state = {"current": []}

        def run(args):
            calls.append(list(args))
            if args[0] == "api":
                if "status=queued" in args[1]:
                    state["current"] = next(checks)
                return json.dumps({"workflow_runs": [{"id": i} for i in state["current"]] if "status=queued" in args[1] else []})
            return ""
        return run, calls

    def test_it_dispatches_only_once_nothing_is_waiting(self):
        run, calls = self.fake([[7], [7], []])
        slept = []
        self.assertTrue(de.dispatch_when_free("feature", 600, 30, run, slept.append, lambda: 0))
        self.assertEqual(slept, [30, 30])
        self.assertEqual([c for c in calls if c[0] == "workflow"],
                         [["workflow", "run", "e2e.yml", "--repo", de.REPOSITORY, "--ref", "feature"]])

    def test_it_dispatches_only_the_named_scenarios(self):
        run, calls = self.fake([[]])
        scenarios = de.ci_e2e_matrix.select("restart ntc")
        self.assertTrue(de.dispatch_when_free("feature", 600, 30, run, lambda s: None, lambda: 0, scenarios))
        self.assertEqual([c for c in calls if c[0] == "workflow"],
                         [["workflow", "run", "e2e.yml", "--repo", de.REPOSITORY, "--ref", "feature",
                           "-f", "scenarios=ntc restart"]])

    def test_a_repeat_dispatches_copies_and_one_run_says_nothing(self):
        for repeat, extra in ((3, ["-f", "repeat=3"]), (1, [])):
            with self.subTest(repeat=repeat):
                run, calls = self.fake([[]])
                scenarios = de.ci_e2e_matrix.select("ntc")
                self.assertTrue(de.dispatch_when_free("feature", 600, 30, run, lambda s: None, lambda: 0, scenarios,
                                                      repeat))
                self.assertEqual([c for c in calls if c[0] == "workflow"],
                                 [["workflow", "run", "e2e.yml", "--repo", de.REPOSITORY, "--ref", "feature",
                                   "-f", "scenarios=ntc", *extra]])

    def test_an_unknown_scenario_or_a_repeat_out_of_range_is_refused_before_anything_waits(self):
        for argv in (["--scenario", "nct"], ["--scenario", "ntc", "--repeat", "0"], ["--repeat", "6"]):
            with self.subTest(argv=argv):
                with mock.patch.object(de, "dispatch_when_free") as dispatch, mock.patch("sys.stderr"):
                    self.assertEqual(de.main(["--ref", "feature", *argv]), 2)
                dispatch.assert_not_called()

    def test_it_gives_up_at_the_timeout_without_dispatching(self):
        run, calls = self.fake([[7]] * 10)
        times = iter([0, 100, 700])
        self.assertFalse(de.dispatch_when_free("feature", 600, 30, run, lambda s: None, lambda: next(times)))
        self.assertFalse(any(c[0] == "workflow" for c in calls))


if __name__ == "__main__":
    unittest.main()
