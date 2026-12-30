# SPDX-License-Identifier: Apache-2.0
"""What `e2e` requires of its load in each era (`eracases`), and how the load records it, without a devnet."""
import json
import pathlib
import subprocess
import sys
import unittest
from types import SimpleNamespace
from unittest import mock

REPO = pathlib.Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / "scripts"))
from devnet import eracases, eraload, erarefusal  # noqa: E402
from devnet.eracases import CASES, ON_CHAIN, Cases, Ending, Held  # noqa: E402
from devnet.refusaltext import failure_list  # noqa: E402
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
        for ending in (Ending.LEFT_OUT, Ending.SEEN, Ending.LEFT_OUT):
            cases.record("conway", "gfund", ending, tx="t1")
        cases.settle({"t1": Held("conway", 5300, "h1")})
        self.assertTrue(cases.as_expected("conway", "gfund"))
        cases.record("conway", "transfer", Ending.LEFT_OUT)
        self.assertEqual(len(cases.report()), 1)

    def test_a_later_round_is_owed_by_no_run_and_fails_when_the_reference_refuses_it(self):
        late = [f"{label} in conway" for label in eracases.LATE["conway"]]
        cases = complete()
        self.assertEqual((cases.judge(list(CASES)), cases.not_judged()), (([], []), late))
        cases.record("conway", "gproposals3", Ending.SEEN, tx="t1")
        cases.record("conway", "gproposals3-votes", Ending.UNCONFIRMED, tx="t2")
        cases.settle({"t1": Held("conway", 8000, "h1")})
        self.assertEqual((cases.judge(list(CASES)), cases.not_judged()), (([], []), late[1:]))
        cases.refused("conway", "gproposals3-votes", "TxValidationError ShelleyBasedEraConway")
        left_out, wrong = cases.judge(list(CASES))
        self.assertEqual((left_out, len(wrong)), ([], 1))
        self.assertIn("gproposals3-votes in conway had to reach the ledger", wrong[0])

    def test_a_refusal_the_reference_gave_outlives_a_try_it_did_not_decide(self):
        for later in (Ending.NOT_BUILT, Ending.LEFT_OUT, Ending.UNCONFIRMED):
            cases = complete()
            cases.refused("conway", "gproposals3", "TxValidationError ShelleyBasedEraConway")
            cases.record("conway", "gproposals3", later, "why")
            with self.subTest(later):
                self.assertEqual(len(cases.judge(list(CASES))[1]), 1)
            cases.record("conway", "gproposals3", Ending.SEEN, tx="t1")
            cases.settle({"t1": Held("conway", 8000, "h1")})
            self.assertEqual(cases.judge(list(CASES)), ([], []))

    def test_an_accepted_transaction_outlives_a_try_that_was_not_built(self):
        cases = Cases()
        cases.record("conway", "gfund", Ending.UNCONFIRMED, tx="t1")
        cases.record("conway", "gfund", Ending.NOT_BUILT, "why")
        self.assertIs(cases.seen["conway", "gfund"].ending, Ending.UNCONFIRMED)

    def test_the_governance_rounds_no_other_judge_covers_are_cases(self):
        for label in ("gdonate", "gmore", "gvotes9", "gproposals2-votes"):
            cases = complete()
            del cases.seen["conway", label]
            with self.subTest(label):
                self.assertEqual(cases.judge(list(CASES)), ([f"{label} in conway: never sent"], []))

    def test_a_run_owes_the_eras_its_chain_went_through_whatever_epoch_it_was_asked_for(self):
        def log(*epochs):
            return [{"event": "started"}, *({"event": "extended", "epoch": e} for e in epochs)]
        # `--until-epoch 6` waits for a Conway block all the same, and that is in epoch 10 at the earliest
        self.assertEqual(e2e.last_epoch([log(0, 5, 10)], {"epoch": 10}), 10)
        self.assertEqual([e2e.last_epoch([log(0, 5), log(0, 7)], None), e2e.last_epoch([log(3)], {"epoch": 8})], [7, 8])
        self.assertEqual(e2e.eras_run_through(ERAS, 10), ["byron", *list(CASES)[:-1]])

        cases = complete()
        cases.seen["alonzo", "collateral"] = eracases.Case(Ending.NOT_BUILT, "why")
        not_held, left_out, wrong = e2e.judge_cases(cases, ERAS, [log(0, 5, 10)], {"epoch": 9})
        self.assertEqual((not_held, left_out, wrong), (["conway"], ["collateral in alonzo: notBuilt why"], []))
        self.assertEqual(e2e.exit_status(wrong, left_out), 1)

    def test_a_shorter_run_owes_only_the_eras_it_went_through(self):
        for target, eras in ((17, list(CASES)), (16, list(CASES)[:-1]), (6, ["shelley", "allegra", "mary"])):
            with self.subTest(target=target):
                self.assertEqual([e for e in e2e.eras_run_through(ERAS, target) if e != "byron"], eras)
        self.assertEqual(Cases().judge([]), ([], []))
        self.assertIsNone(e2e.not_held_line([]))
        self.assertIn("the cases of conway; it is no full coverage", e2e.not_held_line(["conway"]))

    def test_only_the_batterys_rows_leave_the_exit_status_0(self):
        self.assertEqual([e2e.exit_status([], []), e2e.exit_status([], ["x"]), e2e.exit_status(["x"], [])], [0, 1, 1])


class SettleTest(unittest.TestCase):
    """An accepted case is judged by the block that holds its transaction on the final chain."""
    def ending(self, held, seen=Ending.SEEN):
        cases = Cases()
        cases.record("allegra", "timelock-spend", seen, tx="t1")
        cases.settle(held)
        return cases.seen["allegra", "timelock-spend"], cases.judge(["allegra"])[0]

    def test_a_block_of_the_cases_era_passes(self):
        case, left_out = self.ending({"t1": Held("allegra", 1900, "h1")})
        self.assertEqual((case.ending, case.block.slot), (Ending.ON_CHAIN, 1900))
        self.assertFalse([x for x in left_out if x.startswith("timelock-spend")])
        self.assertIs(self.ending({"t1": Held("allegra", 1900, "h1")}, Ending.UNCONFIRMED)[0].ending, Ending.ON_CHAIN)

    def test_a_block_of_the_next_era_does_not(self):
        case, left_out = self.ending({"t1": Held("mary", 2051, "h1")})
        self.assertIs(case.ending, Ending.OTHER_ERA)
        self.assertIn("timelock-spend in allegra: otherEra in mary at slot 2051, block h1", left_out)

    def test_a_first_try_that_reached_the_chain_late_is_the_case(self):
        """The first transaction was not seen in time, and spent the inputs of the next."""
        cases = Cases()
        cases.record("conway", "gdonate", Ending.UNCONFIRMED, tx="t1")
        cases.refused("conway", "gdonate", "TxValidationError ShelleyBasedEraConway")
        self.assertIs(cases.seen["conway", "gdonate"].ending, Ending.OTHER_REFUSAL)
        cases.settle({})
        self.assertIs(cases.seen["conway", "gdonate"].ending, Ending.OTHER_REFUSAL)
        cases.settle({"t1": Held("conway", 6100, "h1")})
        self.assertTrue(cases.as_expected("conway", "gdonate"))

    def test_a_transaction_sent_again_after_the_first_was_seen_is_the_case(self):
        """The proposal was seen and rolled back, and proposed again when its votes failed."""
        cases = Cases()
        for tx in ("t1", "t2"):
            cases.record("conway", "gproposals2", Ending.SEEN, tx=tx)
        self.assertEqual(cases.seen["conway", "gproposals2"].accepted, ("t1", "t2"))
        cases.settle({"t2": Held("conway", 6100, "h2")})
        self.assertTrue(cases.as_expected("conway", "gproposals2"))

    def test_an_output_seen_in_a_block_that_was_rolled_back_does_not(self):
        self.assertIs(self.ending({"t2": Held("allegra", 1900, "h1")})[0].ending, Ending.UNCONFIRMED)

    def test_the_load_looks_its_cases_up_on_the_chain_of_the_node_it_sends_to(self):
        load, asked = eraload.EraLoad("n", lambda: None, log=lambda _: None), []
        load.cases.record("allegra", "timelock-spend", Ending.SEEN, tx="t1")

        def session(*args, **_):
            asked.append(args)
            return mock.MagicMock()
        with mock.patch.object(eraload.ntclocal, "Session", session), \
                mock.patch.object(eraload.ntclocal, "transactions_held", lambda _: {"t1": Held("allegra", 1900, "h1")}):
            load.settle_cases()
        self.assertEqual(asked, [("n-ref", eraload.SOCKET, eraload.MAGIC)])
        self.assertTrue(load.cases.as_expected("allegra", "timelock-spend"))

    def test_a_case_whose_block_was_never_looked_up_is_left_out(self):
        cases = Cases()
        cases.record("allegra", "timelock-spend", Ending.SEEN, tx="t1")
        self.assertIn("timelock-spend in allegra: seen", cases.judge(["allegra"])[0])


class RefusalListTest(unittest.TestCase):
    """The table's expected failures against the refusals cardano-node 11.1.3 gave (the fixtures of the Scala suites)."""
    @staticmethod
    def recorded():
        for file in ("refused-raw-plutus.jsonl", "redeemer-index.jsonl"):
            for line in (REPO / "fixtures" / "devnet" / file).read_text().splitlines():
                row = json.loads(line)
                if "cli" in row and row["label"] in CASES[row["era"]]:
                    yield row["era"], row["label"], row["cli"]

    def ending(self, era, label, text):
        cases = Cases()
        cases.refused(era, label, text)
        return cases.seen[era, label].ending

    def test_every_expected_list_is_the_recorded_one(self):
        recorded = {label for _, label, _ in self.recorded()}
        self.assertEqual({label for era in ("alonzo", "babbage", "conway")
                          for label, expected in eracases.refusals(era).items() if expected is not ON_CHAIN}, recorded)
        for era, label, text in self.recorded():
            with self.subTest(label):
                self.assertIs(self.ending(era, label, text), Ending.REFUSED)

    def test_a_list_that_lacks_a_failure_or_has_another_is_another_refusal(self):
        for era, label, text in self.recorded():
            failures = failure_list(text)
            shorter = [failures[:i] + failures[i + 1:] for i in range(len(failures))] if len(failures) > 1 else []
            for changed in (*shorter, [*failures, "ConwayUtxowFailure InputSetEmptyUTxO"]):
                printed = (f"TxValidationError ShelleyBasedEra{era.capitalize()} "
                           f"(ApplyTxError ({changed[0]} :| [{','.join(changed[1:])}]))")
                with self.subTest(label=label, failures=len(changed)):
                    self.assertIs(self.ending(era, label, printed), Ending.OTHER_REFUSAL)

    def test_the_redeemers_named_are_part_of_the_case(self):
        texts = {label: (era, text) for era, label, text in self.recorded()}
        for label, had, now in (("alonzo-missing-redeemers-every-purpose", "AlonzoMinting", "AlonzoSpending"),
                                ("babbage-repeated-certificate-redeemers-0-1", "unAsIx = 1", "unAsIx = 0")):
            era, text = texts[label]
            with self.subTest(label):
                self.assertIs(self.ending(era, label, text.replace(had, now)), Ending.OTHER_REFUSAL)

    def test_the_missing_input_is_part_of_its_case(self):
        for era, label, text in self.recorded():
            if label.endswith("missing-input"):
                for now in (text.replace("ab" * 32, "ac" * 32), text.replace("unTxIx = 0", "unTxIx = 1"),
                            text.replace("ab" * 32, "ac" * 32, 1)):
                    with self.subTest(label):
                        self.assertIs(self.ending(era, label, now), Ending.OTHER_REFUSAL)

    def test_another_error_that_kept_the_scripts_from_running_is_another_refusal(self):
        changed = set()
        for era, label, text in self.recorded():
            at = text.find("CollectErrors (")
            if at >= 0:
                changed.add(era)
                end = text.index(" :| [", at) + len(" :| [")
                more = f"{text[:end]}NoCostModel PlutusV1{',' if text[end] != ']' else ''}{text[end:]}"
                with self.subTest(label):
                    self.assertEqual(len(failure_list(more)), len(failure_list(text)))
                    self.assertIs(self.ending(era, label, more), Ending.OTHER_REFUSAL)
        self.assertEqual(changed, {"alonzo", "babbage", "conway"})

    def test_a_refusal_by_another_eras_ledger_is_no_case_of_this_one(self):
        era, label, text = next(self.recorded())
        self.assertEqual(era, "alonzo")
        self.assertIs(self.ending(era, label, text.replace("ShelleyBasedEraAlonzo", "ShelleyBasedEraBabbage")),
                      Ending.OTHER_ERA)


class RecordTest(unittest.TestCase):
    """`EraLoad.act` and the refusals of `erarefusal`, beside a reference that answers as told."""
    RENDERED = "Command failed: TxValidationError ShelleyBasedEra{} (ApplyTxError ({} :| []))"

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
        too_small = self.RENDERED.format("Shelley", "OutputTooSmallUTxO")
        for label, expect, node, ending in (
                ("fund", None, {}, Ending.SEEN), ("fund", None, {"confirmed": False}, Ending.UNCONFIRMED),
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
        script = self.RENDERED.format("Babbage", "ReferenceScriptsNotSupported")
        for era, label, reason, text, confirmed, ending in (
                ("babbage", "babbage-bad-translation-reference-script", b"\x81", script, True, Ending.REFUSED),
                ("babbage", "babbage-bad-translation-reference-script", b"\x81",
                 self.RENDERED.format("Babbage", "BadInputsUTxO"), True, Ending.OTHER_REFUSAL),
                ("babbage", "babbage-bad-translation-reference-script", None, "", True, Ending.ACCEPTED),
                ("babbage", "babbage-bad-translation-reference-script", b"\x81", "", True, Ending.LEFT_OUT),
                ("conway", shown, None, "", True, Ending.SEEN), ("conway", shown, None, "", False, Ending.UNCONFIRMED),
                ("conway", shown, b"\x81", script, True, Ending.OTHER_REFUSAL)):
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
