# SPDX-License-Identifier: Apache-2.0
"""The relay scenario's `--tx-submission-logic`: the configuration every reference node of the cluster runs."""
import pathlib
import sys
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from devnet import reference_tracing  # noqa: E402


class WithTxSubmissionLogicTest(unittest.TestCase):
    def test_the_key_and_the_inbound_traces_over_the_default_options(self):
        config = reference_tracing.with_tx_submission_logic({"Protocol": "Cardano", "TraceOptions": {}}, "V2")
        self.assertEqual(config["TxSubmissionLogicVersion"], "TxSubmissionLogicV2")
        self.assertEqual(config["Protocol"], "Cardano")
        options = config["TraceOptions"]
        self.assertEqual(options[reference_tracing.TX_INBOUND], {"severity": "Debug"})
        # a non-empty TraceOptions replaces the node's defaults, so they are written out too
        for namespace, option in reference_tracing.DEFAULT_TRACE_OPTIONS.items():
            self.assertEqual(options[namespace], option)
        self.assertTrue(reference_tracing.emitted(options, "TxSubmission.TxInbound.Collected", "Debug"))
        self.assertFalse(reference_tracing.emitted(options, "Mempool.AddedTx", "Debug"))

    def test_a_configuration_with_trace_options_of_its_own_is_refused(self):
        with self.assertRaises(ValueError):
            reference_tracing.with_tx_submission_logic({"TraceOptions": {"Mempool": {"severity": "Debug"}}}, "V1")


if __name__ == "__main__":
    unittest.main()
