# SPDX-License-Identifier: Apache-2.0
"""Successful comparisons cannot conceal unexpected follower output in the soak gate."""
import io
import json
import pathlib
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

    def run_gate(self, diagnostics, comparison=None, comparisons=None, whole=None, load_exit=None):
        with tempfile.TemporaryDirectory(prefix="scarab-soak-transcript-") as temporary:
            root = pathlib.Path(temporary)
            transcript = root / "follower.jsonl"
            original = json.dumps({"event": "extended"}) + "\n" + "\n".join(diagnostics) + "\n"
            transcript.write_text(original)
            streams = []

            def launch(command, stdout=None, **_kwargs):
                if hasattr(stdout, "write"):
                    streams.append(stdout)
                    stdout.write(json.dumps({"submitted": 1}) + "\n")
                    stdout.flush()
                process = Mock()
                process.poll.return_value = load_exit if "load" in command else None
                process.wait.return_value = 0
                return process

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
        for status in (1, 0):
            code, summary, output = self.run_gate([], load_exit=status)
            self.assertEqual((code, summary["loadExit"]), (1, status))
            self.assertIn(f"the load process ended with {status} before the run did", output)

    def test_an_oracle_run_of_another_build_is_refused_before_its_cluster_starts(self):
        with patch.object(soak, "up", side_effect=AssertionError("the cluster started")), \
                self.assertRaisesRegex(SystemExit, "db-analyser of 11.1.3"):
            soak.soak(SimpleNamespace(name="test", oracle=True, reference_build="12.0", node_image=None))

    def test_no_complete_comparison_fails_the_gate(self):
        code, summary, output = self.run_gate([], whole={"skipped": "the Scala node has no node-to-client socket"})
        self.assertEqual(code, 1)
        self.assertIn("conway: only 0 matched same-point DebugNewEpochState answers (need 1)", output)


if __name__ == "__main__":
    unittest.main()
