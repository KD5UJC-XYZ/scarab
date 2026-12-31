# SPDX-License-Identifier: Apache-2.0
"""Successful comparisons cannot conceal unexpected follower output in the soak gate."""
import io
import json
import pathlib
import signal
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from types import SimpleNamespace
from unittest.mock import Mock, patch

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from devnet.scenarios import soak


class SoakTranscriptTests(unittest.TestCase):
    MATCHED = {"slot": 1, "answers": {"DebugNewEpochState": {"matched": True}, "GetUTxOWhole": {"matched": True}}}

    @staticmethod
    def process(ended, stopped):
        """A load process that has ended with `ended` when it is asked, or ends with `stopped` when it is stopped."""
        process = Mock()
        process.poll.return_value = ended
        process.wait.return_value = stopped if ended is None else ended
        return process

    def run_gate(self, diagnostics, comparison=None, comparisons=None, whole=None, exits=None, stopped=None,
                 stages=({"stage": "greg", "ok": True, "try": 1},), load=({"submitted": 1},)):
        with tempfile.TemporaryDirectory(prefix="scarab-soak-transcript-") as temporary:
            root = pathlib.Path(temporary)
            transcript = root / "follower.jsonl"
            original = json.dumps({"event": "extended"}) + "\n" + "\n".join(diagnostics) + "\n"
            transcript.write_text(original)
            streams = []

            def launch(command, stdout=None, **_kwargs):
                kind = next((k for k in ("load", "govload") if k in command), None)
                if hasattr(stdout, "write"):
                    streams.append(stdout)
                    for line in stages if kind == "govload" else load:
                        stdout.write(json.dumps(line) + "\n")
                    stdout.flush()
                return self.process((exits or {}).get(kind), (stopped or {}).get(kind, -signal.SIGTERM))

            output = io.StringIO()
            try:
                with patch.object(soak, "data_root", return_value=root), \
                        patch.object(soak, "up"), \
                        patch.object(soak, "docker"), \
                        patch.object(soak, "own_build", return_value=False), \
                        patch.object(soak.subprocess, "Popen", side_effect=launch), \
                        patch.object(soak.time, "monotonic", side_effect=[0] * (1 + len(comparisons or [0])) + [2]), \
                        patch.object(soak.time, "sleep"), \
                        patch.object(soak, "compare_or_error", side_effect=comparisons or None, return_value=comparison or {"matched": True}), \
                        patch.object(soak, "whole_state", return_value=whole or self.MATCHED), \
                        redirect_stdout(output):
                    with self.assertRaises(SystemExit) as exit_:
                        soak.soak(SimpleNamespace(name="test", seconds=1, every=1, seed=0))
            finally:
                for stream in streams:
                    stream.close()
            summary = json.loads((root / "summary.json").read_text())
            self.assertEqual(transcript.read_text(), original)
            if comparison is None and comparisons is None:
                self.assertEqual(summary["comparisons"], 1)
                self.assertEqual(summary["matched"], 1)
            self.assertEqual(summary["blocksApplied"], 1)
            self.assertTrue(summary["followerAliveAtEnd"])
            return exit_.exception.code, summary, output.getvalue()

    def test_unexpected_output_fails_despite_successful_live_comparisons(self):
        code, summary, output = self.run_gate(["uncaught worker exception"])
        self.assertEqual(code, 1)
        self.assertEqual(summary["unparsedFollowerOutput"], ["uncaught worker exception"])
        self.assertIn("unexpected follower output: uncaught worker exception", output)

    def test_expected_diagnostics_use_the_existing_follower_policy(self):
        code, summary, _ = self.run_gate([
            "SLF4J: No providers were found.",
            "Your app's responsiveness to a new asynchronous event exceeded the threshold.",
        ])
        self.assertEqual(code, 0)
        self.assertEqual(summary["unparsedFollowerOutput"], [])

    def test_a_comparison_error_beside_a_matched_one_fails_the_gate(self):
        error = {"error": "reference queries failed at the chosen block"}
        code, summary, output = self.run_gate([], comparisons=[{"matched": True}, error])
        self.assertEqual((summary["comparisons"], summary["matched"], summary["comparisonErrors"]), (1, 1, 1))
        self.assertEqual(code, 1)
        self.assertIn("1 ledger comparison errors", output)


    def test_a_whole_state_difference_beside_a_matched_projection_fails_the_gate(self):
        differs = {"slot": 1, "answers": {"DebugNewEpochState": {"matched": True},
                                          "GetUTxOWhole": {"matched": False, "firstDifference": {"offset": 3}}}}
        code, summary, output = self.run_gate([], whole=differs)
        self.assertEqual(code, 1)
        self.assertEqual(summary["wholeState"]["GetUTxOWhole"]["mismatched"], 1)
        self.assertIn("conway: 1 same-point GetUTxOWhole answers differ", output)

    def test_a_load_process_that_ended_before_the_run_fails_the_gate(self):
        for kind, key in (("load", "loadExit"), ("govload", "governanceLoadExit")):
            for status in (1, 0):
                # it had ended when the run looked, or between that look and the signal
                for ended in ({"exits": {kind: status}}, {"stopped": {kind: status}}):
                    with self.subTest(kind=kind, **ended):
                        code, summary, output = self.run_gate([], **ended)
                        self.assertEqual((code, summary[key]), (1, status))
                        self.assertIn(f"the {kind} process ended with {status} before the run did", output)

    def test_the_load_processes_the_run_stops_are_no_failure(self):
        code, summary, _ = self.run_gate([])
        self.assertEqual((code, summary["loadExit"], summary["governanceLoadExit"]), (0, None, None))

    def test_a_load_that_submitted_nothing_fails_the_gate(self):
        refused = {"rejected": "transfers", "error": "refused"}
        for load in ((), (refused,), (refused, {"submitted": 0, "rejected": 20})):
            with self.subTest(load):
                code, summary, output = self.run_gate([], load=load)
                self.assertEqual((code, summary["loadSubmitted"]), (1, 0))
                self.assertIn("the load submitted no transaction", output)
        code, summary, _ = self.run_gate([], load=({"submitted": 1, "rejected": 0}, refused))
        self.assertEqual((code, summary["loadSubmitted"]), (0, 1))

    def test_a_governance_load_without_a_successful_stage_fails_the_gate(self):
        failed = {"govloadFailed": "RuntimeError('no protocol parameters')"}
        # the wallets' funding, which submits nothing of governance
        funded = {"stage": "gfund", "ok": True, "try": 1}
        for stages, done in (((), []), ((failed, failed), []), (({"stage": "greg", "ok": False, "try": 1},), []),
                             ((funded, {"stage": "greg", "ok": False, "try": 1}), ["gfund"])):
            with self.subTest(stages):
                code, summary, output = self.run_gate([], stages=stages)
                self.assertEqual((code, summary["governanceStagesDone"]), (1, done))
                self.assertIn("the governance load submitted no registration or proposal", output)
        code, summary, _ = self.run_gate([], stages=(failed, funded, {"stage": "greg", "ok": True, "try": 2}))
        self.assertEqual((code, summary["governanceStagesDone"]), (0, ["gfund", "greg"]))

    def test_an_oracle_run_of_another_build_is_refused_before_its_cluster_starts(self):
        with patch.object(soak, "up", side_effect=AssertionError("the cluster started")), \
                self.assertRaisesRegex(SystemExit, "no db-analyser is known for leios-rc-2026w51; there is one for "
                                                   "11.1, 11.2, 12.0"):
            soak.soak(SimpleNamespace(name="test", oracle=True, reference_build="leios-rc-2026w51", node_image=None))

    def test_no_complete_comparison_fails_the_gate(self):
        code, summary, output = self.run_gate([], whole={"skipped": "the Scala node has no node-to-client socket"})
        self.assertEqual(code, 1)
        self.assertIn("conway: only 0 matched same-point DebugNewEpochState answers (need 1)", output)


if __name__ == "__main__":
    unittest.main()
