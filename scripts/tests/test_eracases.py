# SPDX-License-Identifier: Apache-2.0
"""What `e2e` requires of its load in each era (`eracases`), and how the load records it, without a devnet."""
import pathlib
import subprocess
import sys
import unittest
from types import SimpleNamespace
from unittest import mock

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
from devnet import eracases, eraload, erarefusal  # noqa: E402
from devnet.eracases import CASES, ON_CHAIN, Cases, Ending  # noqa: E402
from devnet.scenarios import e2e  # noqa: E402

ERAS = [{"era": era, "epoch": epoch} for era, epoch in
        (("byron", 0), ("shelley", 1), ("allegra", 4), ("mary", 5), ("alonzo", 6), ("babbage", 8), ("conway", 10))]


def complete():
    """A run in which every case ended as it has to."""
    cases = Cases()
    for era, table in CASES.items():
        for label, expected in table.items():
            cases.record(era, label, Ending.ON_CHAIN if expected is ON_CHAIN else Ending.REFUSED)
    return cases


class JudgeTest(unittest.TestCase):
    def test_a_run_with_every_case_leaves_nothing_out(self):
        self.assertEqual(complete().judge(list(CASES)), ([], []))

    def test_any_case_that_is_missing_is_named(self):
        for era, table in CASES.items():
            for label in table:
                cases = complete()
                del cases.seen[era, label]
                with self.subTest(era=era, label=label):
                    self.assertEqual(cases.judge(list(CASES)), ([f"{label} in {era}: never sent"], []))

    def test_an_ending_that_is_not_the_one_required_is_left_out_or_wrong(self):
        for label, ending, wrong in (
                ("repool", Ending.NOT_BUILT, False), ("repool", Ending.UNCONFIRMED, False),
                ("repool", Ending.LEFT_OUT, False), ("repool", Ending.OTHER_REFUSAL, True),
                ("min-low", Ending.ACCEPTED, True), ("min-low", Ending.OTHER_REFUSAL, True)):
            cases = complete()
            cases.seen["shelley", label] = eracases.Case(ending, "why")
            left_out, decided = cases.judge(list(CASES))
            with self.subTest(label=label, ending=ending):
                self.assertEqual((len(left_out), len(decided)), (0, 1) if wrong else (1, 0))
                self.assertIn(f"{label} in shelley", (left_out + decided)[0])
                self.assertEqual(e2e.exit_status(decided, left_out), 1)

    def test_a_case_tried_again_keeps_the_ending_it_needed(self):
        cases = Cases()
        for ending in (Ending.LEFT_OUT, Ending.ON_CHAIN, Ending.LEFT_OUT):
            cases.record("conway", "gfund", ending)
        self.assertTrue(cases.as_expected("conway", "gfund"))
        cases.record("conway", "transfer", Ending.LEFT_OUT)
        self.assertEqual(len(cases.report()), 1)

    def test_a_shorter_run_owes_only_the_eras_it_went_through(self):
        for target, eras in ((17, list(CASES)), (16, list(CASES)[:-1]), (6, ["shelley", "allegra", "mary"])):
            with self.subTest(target=target):
                self.assertEqual([e for e in e2e.eras_run_through(ERAS, target) if e != "byron"], eras)
        self.assertEqual(Cases().judge([]), ([], []))
        self.assertIsNone(e2e.not_held_line([]))
        self.assertIn("the cases of conway; it is no full coverage", e2e.not_held_line(["conway"]))

    def test_only_the_batterys_rows_leave_the_exit_status_0(self):
        self.assertEqual([e2e.exit_status([], []), e2e.exit_status([], ["x"]), e2e.exit_status(["x"], [])], [0, 1, 1])


class RecordTest(unittest.TestCase):
    """`EraLoad.act` and the refusals of `erarefusal`, beside a reference that answers as told."""
    RENDERED = "Command failed: (ApplyTxError ({} (Coin 1) :| []))"

    def load(self, returncode=0, stderr="", confirmed=True):
        load = eraload.EraLoad("n", lambda: None, log=lambda _: None)
        load.funds = lambda address: [((("ab" * 32), 0), 900_000_000, {}), ((("cd" * 32), 0), 500_000_000, {})]
        load.tip = {"slot": 100, "epoch": 4}
        load.sh = lambda *_, **__: subprocess.CompletedProcess((), returncode, "", stderr)
        load.confirm = lambda *_: confirmed
        load.keep_raw_reason = lambda *_: None
        return load

    def ending(self, load, era, label):
        return load.cases.seen[era, label].ending

    def test_each_way_a_transaction_ends_is_recorded(self):
        too_small = self.RENDERED.format("OutputTooSmallUTxO")
        for label, expect, node, ending in (
                ("fund", None, {}, Ending.ON_CHAIN), ("fund", None, {"confirmed": False}, Ending.UNCONFIRMED),
                ("fund", None, {"returncode": 1, "stderr": too_small}, Ending.OTHER_REFUSAL),
                ("min-low", "OutputTooSmallUTxO", {}, Ending.ACCEPTED),
                ("min-low", "OutputTooSmallUTxO", {"returncode": 1, "stderr": too_small}, Ending.REFUSED),
                ("min-low", "OutputTooSmallUTxO", {"returncode": 1, "stderr": "no socket"}, Ending.OTHER_REFUSAL)):
            load = self.load(**node)
            load.act("shelley", label, load.wallets[0], expect_reject=expect)
            with self.subTest(label=label, node=node):
                self.assertIs(self.ending(load, "shelley", label), ending)

    def test_a_transaction_that_was_not_built_or_paid_for_is_recorded(self):
        load = self.load()
        with mock.patch.object(eraload.eratx, "build_tx", side_effect=KeyError("x")):
            load.act("shelley", "fund", load.wallets[0])
        load.funds = lambda _: []
        load.act("shelley", "delegate", load.wallets[0])
        self.assertEqual([self.ending(load, "shelley", c) for c in ("fund", "delegate")],
                         [Ending.NOT_BUILT, Ending.LEFT_OUT])

    def test_a_refusal_is_judged_by_the_failure_its_case_is_about(self):
        shown = "conway-" + eracases.REFERENCE_SCRIPT_SHOWN
        for era, label, reason, text, confirmed, ending in (
                ("babbage", "babbage-bad-translation-reference-script", b"\x81", "ReferenceScriptsNotSupported", True,
                 Ending.REFUSED),
                ("babbage", "babbage-bad-translation-reference-script", b"\x81", "BadInputsUTxO", True,
                 Ending.OTHER_REFUSAL),
                ("babbage", "babbage-bad-translation-reference-script", None, "", True, Ending.ACCEPTED),
                ("babbage", "babbage-bad-translation-reference-script", b"\x81", "", True, Ending.LEFT_OUT),
                ("conway", shown, None, "", True, Ending.ON_CHAIN), ("conway", shown, None, "", False, Ending.UNCONFIRMED),
                ("conway", shown, b"\x81", "ReferenceScriptsNotSupported", True, Ending.OTHER_REFUSAL)):
            load = self.load(confirmed=confirmed)
            session = mock.MagicMock()
            session.__enter__.return_value.submit.return_value = reason
            load.lsq_factory = lambda: session
            load.keep_tx = lambda *_: None
            with self.subTest(label=label, reason=reason, text=text), mock.patch.object(erarefusal, "run_context", lambda *_: {}), \
                    mock.patch.object(erarefusal, "rendering", lambda *_: text):
                erarefusal.record(load, era, b"\x80", "ab" * 32, label)
                self.assertIs(self.ending(load, era, label), ending)

    def test_the_cases_sent_are_the_cases_required(self):
        """`erarefusal.exercise` sends each of its era's cases, by the names of the table."""
        for era in ("alonzo", "babbage", "conway"):
            sent = []

            def act(_era, label, *_, build_only=None, **__):
                sent.append(label)
                return "ab" * 32
            load = SimpleNamespace(
                act=act, log=sent.append, done=set(), wallets=self.load().wallets, ERA_INDEX=eraload.EraLoad.ERA_INDEX,
                protocol_params=lambda: {"stakeAddressDeposit": 1, "costModels": {"PlutusV1": [0]}},
                read_key=lambda _: SimpleNamespace(hash=b"\x01" * 28), funds=lambda _: [(("cd" * 32, 0), 9, {})])
            with self.subTest(era), mock.patch.object(erarefusal, "redeemer_index",
                                                      lambda *_: sent.extend(erarefusal.redeemer_index_cases(era))):
                erarefusal.exercise(load, era)
                self.assertEqual((sorted(sent), len(set(sent))), (sorted(eracases.refusals(era)), len(sent)))


class LoadCasesTest(unittest.TestCase):
    """The two cases no run had ever sent."""
    def test_the_time_locked_output_is_spent_later_in_the_epoch_that_funded_it(self):
        timed = [(ordinal, lo) for era, ordinal, lo, _, action in eraload.EraLoad.TIMED if action == "spend_script"]
        self.assertEqual(timed, [(0, 150)])

    def test_a_wallet_with_one_output_is_split_for_the_collateral(self):
        load = eraload.EraLoad("n", lambda: None, log=lambda _: None)
        load.tip, load.done = {"slot": 1}, {"mir-transfer", "mir-cancel", "value-5000", "datum-hash"}
        outputs, sent = [(("ab" * 32, 0), 90_000_000, {})], []

        def act(_era, label, *_, collateral=None, **__):
            sent.append((label, collateral))
            if label == "split-for-collateral":
                outputs.append((("cd" * 32, 0), 10_000_000, {}))
        load.funds, load.act = (lambda _: list(outputs)), act
        load.alonzo_features("alonzo")
        self.assertEqual(sent, [("split-for-collateral", None), ("collateral", [("cd" * 32, 0)])])


if __name__ == "__main__":
    unittest.main()
