# SPDX-License-Identifier: Apache-2.0
"""The LocalTxMonitor walk of the `e2e` era battery (`eramonitor`, #934), without a devnet."""
import hashlib
import json
import pathlib
import sys
import unittest
from types import SimpleNamespace
from unittest import mock

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
from devnet import eramonitor  # noqa: E402
from devnet.cbor import Tag, enc  # noqa: E402
from devnet.ntcquery import decode_all  # noqa: E402

SOURCE = b"\x51" * 32  # the transaction whose output the payment spends
BODY = enc({0: [[SOURCE, 0]], 1: [], 2: 0})


def tx(items=4):
    """A transaction of `items` items whose body is `BODY`."""
    return bytes([0x80 + items]) + BODY + b"\xa0" + (b"\xf5" if items == 4 else b"") + b"\xf6"


def item(era, raw):
    return enc([era, Tag(24, raw)])


def refused(era, *failures):
    """A ledger's refusal, as LocalTxSubmission sends it."""
    return enc([[eramonitor.INDEX[era], list(failures)]])


TXID = hashlib.blake2b(BODY, digest_size=32).hexdigest()


class FakeSession:
    """A LocalTxMonitor session over a fixed snapshot."""

    def __init__(self, items):
        self.replies = [b"\x82\x06" + i for i in items] + [eramonitor.DONE]
        self.calls = []

    def acquire_snapshot(self):
        self.calls.append("acquire")
        return 1

    def next_tx(self):
        return self.replies.pop(0)

    def release_snapshot(self):
        self.calls.append("release")


class Listing(unittest.TestCase):
    def test_a_snapshot_is_walked_to_its_end_and_released(self):
        session = FakeSession([item(5, tx())])
        self.assertEqual(eramonitor.listed(session), {TXID: item(5, tx())})
        self.assertEqual(session.calls, ["acquire", "release"])

    def test_the_era_of_an_item(self):
        self.assertEqual(eramonitor.item_era(item(3, tx(3))), 3)


class Judging(unittest.TestCase):
    def test_the_same_bytes_on_both_nodes_pass(self):
        listing = {TXID: item(4, tx())}
        row = eramonitor.judge("alonzo", "earlier", TXID, listing, dict(listing))
        self.assertEqual(row["verdict"], "passed")
        self.assertEqual(row["listedEra"], 4)

    def test_other_bytes_or_another_era_fail(self):
        row = eramonitor.judge("alonzo", "earlier", TXID, {TXID: item(3, tx(3))}, {TXID: item(4, tx())})
        self.assertEqual(row["verdict"], "failed")
        self.assertIn("differ", row["problems"][0])

    def test_a_transaction_a_node_does_not_list_is_not_observed(self):
        row = eramonitor.judge("mary", "tip", TXID, {}, {TXID: item(3, tx(3))})
        self.assertEqual(row["verdict"], "notObserved")
        self.assertFalse(row["scalaListed"])
        self.assertTrue(row["referenceListed"])

    def test_a_payment_both_list_in_the_next_era_is_no_check_of_this_one(self):
        """The chain left the era after it was read."""
        for kind in ("tip", "earlier"):
            listing = {TXID: item(5, tx())}
            row = eramonitor.judge("alonzo", kind, TXID, listing, dict(listing))
            self.assertEqual((row["verdict"], row["listedEra"]), ("notObserved", 5))
            self.assertIn("under era 5", row["reason"])

    def test_a_refusal_for_spent_inputs_needs_the_payment_at_the_node_that_gave_it(self):
        spent, held = refused("shelley", [0, [4, [0, [[SOURCE, 0]]]]]), {TXID: item(1, tx(3))}
        inputs = eramonitor.payment_inputs(tx())
        for name, listings, replies in (("Scala node", ({}, held), (spent, None)),
                                        ("reference", (held, {}), (None, spent))):
            for on_chain, verdict in ((False, "failed"), (True, "notObserved")):
                row = eramonitor.judge("shelley", "tip", TXID, *listings, *replies, inputs=inputs,
                                       on_chain=lambda node: on_chain and node == name)
                with self.subTest(name, on_chain=on_chain):
                    self.assertEqual(row["verdict"], verdict)
        row = eramonitor.judge("shelley", "tip", TXID, held, dict(held), spent, None, inputs=inputs)
        self.assertEqual(row["verdict"], "passed")

    def test_the_payment_is_looked_for_in_the_utxo_of_the_refusing_node(self):
        asked = []

        class Node:
            def __init__(self, container, socket, *_, host=False):
                self.where = container, socket, host

            def __enter__(self):
                return self

            def __exit__(self, *_):
                return False

            def acquire(self):
                asked.append(self.where)

            def ledger_query(self, era, query):
                asked.append((era, enc(query)))
                return held
        for era, named in ((3, [[bytes.fromhex(TXID), 0]]), (6, Tag(258, [[bytes.fromhex(TXID), 0]]))):
            asked_for = (bytes.fromhex(TXID), 0)
            for held in ({}, {(bytes(32), 0): "another's"}, {(asked_for[0], 1): "its other"}, {asked_for: "output"}):
                asked.clear()
                with mock.patch.object(eramonitor, "Session", Node), \
                        mock.patch.object(eramonitor, "acquired_shelley_era", lambda _: era):
                    for node, where in (("Scala node", (None, "s", True)), ("reference", ("n-ref", "r", False))):
                        with self.subTest(node, era=era, held=held):
                            self.assertIs(eramonitor.has_on_chain("s", "r", "n", TXID, node), asked_for in held)
                            self.assertEqual(asked[-2:], [where, (era, enc([15, named]))])

    def test_a_later_era_transaction_must_be_refused_alike(self):
        mismatch = bytes.fromhex("8282066643") + b"onway" + bytes.fromhex("82056742") + b"abbage"
        self.assertEqual(eramonitor.judge("babbage", "later", TXID, {}, {}, mismatch, mismatch)["verdict"], "passed")
        accepted = eramonitor.judge("babbage", "later", TXID, {}, {}, None, mismatch)
        self.assertEqual(accepted["verdict"], "failed")
        other = eramonitor.judge("babbage", "later", TXID, {}, {}, mismatch[:-1] + b"f", mismatch)
        self.assertIn("differ", other["problems"][0])


class LaterEraReread(unittest.TestCase):
    """A later era's payment beside a reference that reads it again in the ledger's era (11.2.4), Alonzo's here."""
    MISMATCH = bytes.fromhex("8282056742") + b"abbage" + bytes.fromhex("820466") + b"Alonzo"
    # what 11.2.4 answered to a payment whose relayed copy it already held: Alonzo's `UTXOW` failures
    SPENT = bytes.fromhex("81820482820082008204820582001a85293d48820082008204820081825820") + SOURCE + b"\x00"
    HELD = {TXID: item(4, tx())}

    def judge(self, scala, reference, reply_scala, reply_reference, on_chain=False):
        return eramonitor.judge("alonzo", "later", TXID, scala, reference, reply_scala, reply_reference, rereads=True,
                                inputs=eramonitor.payment_inputs(tx()),
                                on_chain=lambda node: on_chain and node == "Scala node")

    def test_taken_by_both_under_the_current_era_with_the_same_bytes_passes(self):
        row = self.judge(self.HELD, dict(self.HELD), None, None)
        self.assertEqual((row["verdict"], row["accepted"], row["listedEra"]), ("passed", True, 4))

    def test_the_same_era_mismatch_passes(self):
        row = self.judge({}, {}, self.MISMATCH, self.MISMATCH)
        self.assertEqual((row["verdict"], row["accepted"]), ("passed", False))

    def test_any_other_outcome_fails(self):
        later = {TXID: item(5, tx())}
        for name, outcome in {
                "only the Scala node took it": (self.HELD, {}, None, self.MISMATCH),
                "only the reference took it": ({}, self.HELD, self.MISMATCH, None),
                "other replies": ({}, {}, self.MISMATCH[:-1] + b"a", self.MISMATCH),
                "the Scala node refuses its era": (self.HELD, dict(self.HELD), self.MISMATCH, None),
                "the Scala node lists other bytes": ({TXID: item(4, tx(3))}, self.HELD, self.SPENT, None),
                "refused by both ledgers": ({}, {}, self.SPENT, self.SPENT),
                "refused for its input by a Scala node that never had it": ({}, self.HELD, self.SPENT, None),
                "other bytes": ({TXID: item(4, tx(3))}, self.HELD, None, None),
                "listed under the later era": (later, dict(later), None, None)}.items():
            with self.subTest(name):
                self.assertEqual(self.judge(*outcome)["verdict"], "failed")

    def test_a_payment_a_node_met_before_its_submission_is_not_observed(self):
        for name, outcome in {
                "relayed to the Scala node first": (self.HELD, self.HELD, self.SPENT, None),
                "in a block the Scala node has first": ({}, self.HELD, self.SPENT, None, True),
                "in a block before the second submission": ({}, {}, self.SPENT, None, True),
                "in a block before the snapshots": ({}, {}, None, None)}.items():
            with self.subTest(name):
                self.assertEqual(self.judge(*outcome)["verdict"], "notObserved")

    def test_only_a_refusal_for_spent_inputs_is_explained_by_the_race(self):
        """A missing key witness of a payment the reference took is a disagreement, whatever the listings show."""
        witness = [0, [0, [1, [b"\x07" * 28]]]]
        spent = [0, [0, [4, [0, [[SOURCE, 0]]]]]]
        for name, reply in {"a missing key witness": refused("alonzo", witness),
                            "another failure beside the spent input": refused("alonzo", spent, witness),
                            "another transaction's input": refused("alonzo", [0, [0, [4, [0, [[b"\x52" * 32, 0]]]]]]),
                            "no input at all": refused("alonzo", [0, [0, [4, [5, [0, 1]]]]]),
                            "another era's ledger": enc([[3, [[0, [4, [0, [[SOURCE, 0]]]]]]]])}.items():
            for listings in ((self.HELD, dict(self.HELD)), ({}, self.HELD), ({}, {})):
                with self.subTest(name, listed=[bool(x) for x in listings]):
                    row = self.judge(*listings, reply, None, on_chain=True)
                    self.assertEqual(row["verdict"], "failed")
                    self.assertIn("refused by the Scala node", row["problems"][0])

    def test_the_spent_inputs_of_each_era(self):
        inputs, named = eramonitor.payment_inputs(tx()), [[SOURCE, 0]]
        for era, failure in {"shelley": [0, [4, [0, named]]], "mary": [0, [4, [0, named]]],
                             "alonzo": [0, [0, [4, [0, named]]]], "babbage": [0, [2, [1, [0, named]]]],
                             "conway": [1, [0, [1, named]]]}.items():
            with self.subTest(era):
                self.assertTrue(eramonitor.only_spent(refused(era, failure), era, inputs))
        self.assertTrue(eramonitor.only_spent(refused("conway", eramonitor.MEMPOOL_SPENT), "conway", inputs))
        self.assertFalse(eramonitor.only_spent(self.MISMATCH, "alonzo", inputs))

    def test_the_tags_are_those_of_the_recorded_refusals(self):
        """cardano-node 11.1.3's refusals of an input the UTxO does not have."""
        rows = (pathlib.Path(__file__).resolve().parents[2] / "fixtures/devnet/refused-raw-plutus.jsonl").read_text()
        missing = {(b"\xab" * 32, 0)}
        by_era = {r["era"]: bytes.fromhex(r["reason"]) for r in map(json.loads, rows.splitlines())
                  if r["label"].endswith("missing-input")}
        self.assertTrue(eramonitor.only_spent(by_era["alonzo"], "alonzo", missing))
        for era in ("babbage", "conway"):  # with the script context's failure beside it
            ledger, failures = decode_all(by_era[era])[0]
            spent = [f for f in failures if not str(f).count("[3, [")]
            with self.subTest(era):
                self.assertFalse(eramonitor.only_spent(by_era[era], era, missing))
                self.assertTrue(eramonitor.only_spent(enc([[ledger, spent]]), era, missing))

    def test_a_reference_that_does_not_reread_is_judged_as_before(self):
        row = eramonitor.judge("alonzo", "later", TXID, self.HELD, dict(self.HELD), None, None)
        self.assertEqual(row["verdict"], "failed")

    def test_the_payment_goes_to_a_rereading_reference_first_and_is_waited_for(self):
        for rereads, order, confirmed in ((True, ["reference", "scala"], True), (False, ["scala", "reference"], False)):
            sent, waited = [], []

            class Node:
                def __init__(self, container, *_, **__):
                    self.name = "scala" if container is None else "reference"

                def __enter__(self):
                    return self

                def __exit__(self, *_):
                    return False

                def submit(self, _, index):
                    if index == 5:
                        sent.append(self.name)
            load = SimpleNamespace(wallets=[None], monitor_evidence=[], name="n", log=lambda _: None,
                                   reading=lambda: {"era": "Alonzo"}, confirm=waited.append)
            with self.subTest(rereads=rereads), mock.patch.object(eramonitor, "Session", Node), \
                    mock.patch.object(eramonitor, "listed", lambda _: dict(self.HELD)), \
                    mock.patch.object(eramonitor, "payment", lambda *a: (tx(), TXID)):
                eramonitor.walk(load, "alonzo", "s", "r", rereads=rereads)
                self.assertEqual((sent, len(waited) == 3), (order, confirmed))


class RacedCheckTest(unittest.TestCase):
    """A check a block beat is made again at once with a new payment, a few times."""
    def walk(self, unlisted, reply=None, on_chain=False):
        """The first row of a walk in which the node does not list the first `unlisted` payments, and the payments
        that check took."""
        sent = []

        def payment(*_):
            sent.append(None)
            return tx(), f"{len(sent):02d}"

        def exchange(*_, **__):
            seen = {} if len(sent) <= unlisted else {f"{len(sent):02d}": item(1, tx(3))}
            return reply if len(sent) <= unlisted else None, None, seen, dict(seen)
        rows = []
        load = SimpleNamespace(wallets=[None], monitor_evidence=rows, name="n", log=lambda _: taken.append(len(sent)),
                               reading=lambda: {"era": "Shelley"}, confirm=lambda _: None)
        taken = []
        with mock.patch.object(eramonitor, "payment", payment), mock.patch.object(eramonitor, "exchange", exchange), \
                mock.patch.object(eramonitor, "has_on_chain", lambda s, r, name, txid, node: on_chain and (
                    (s, r, name, txid, node) == ("s", "r", "n", f"{len(sent):02d}", "Scala node"))):
            eramonitor.walk(load, "shelley", "s", "r")
        return rows[0], taken[0]

    def test_it_passes_once_a_payment_is_observed_and_says_how_many_were_not(self):
        for unlisted in range(eramonitor.ATTEMPTS):
            row, taken = self.walk(unlisted)
            with self.subTest(unlisted=unlisted):
                self.assertEqual((row["verdict"], len(row.get("raced", [])), taken), ("passed", unlisted, unlisted + 1))

    def test_a_refusal_the_race_does_not_explain_is_not_tried_again(self):
        """The Scala node refuses the first payment, and would have taken the second."""
        row, taken = self.walk(1, refused("shelley", [0, [1, [b"\x07" * 28]]]))
        self.assertEqual((row["verdict"], taken), ("failed", 1))
        self.assertIn("the Scala node refused the payment", eramonitor.failures([row])[0])
        spent = refused("shelley", [0, [4, [0, [[SOURCE, 0]]]]])
        row, taken = self.walk(1, spent)
        self.assertEqual((row["verdict"], taken), ("failed", 1))
        row, taken = self.walk(1, spent, on_chain=True)
        self.assertEqual((row["verdict"], taken, len(row["raced"])), ("passed", 2, 1))

    def test_it_gives_up_after_the_last_payment(self):
        row, taken = self.walk(eramonitor.ATTEMPTS)
        self.assertEqual((row["verdict"], taken), ("notObserved", eramonitor.ATTEMPTS))


class Verdicts(unittest.TestCase):
    def test_the_checks_of_each_era(self):
        self.assertEqual(eramonitor.kinds("shelley"), {"tip", "later"})
        self.assertEqual(eramonitor.kinds("mary"), {"tip", "earlier", "later"})
        self.assertEqual(eramonitor.kinds("conway"), {"tip", "earlier"})

    def test_a_failed_check_fails_the_run(self):
        evidence = [{"era": "mary", "kind": "tip", "verdict": "failed", "problems": ["x"]}]
        self.assertEqual(eramonitor.failures(evidence), ["LocalTxMonitor mary tip: x"])

    def test_an_era_without_every_check_passed_is_incomplete_not_failed(self):
        evidence = [{"era": "shelley", "kind": "tip", "verdict": "passed"},
                    {"era": "shelley", "kind": "later", "verdict": "notObserved"},
                    {"era": "allegra", "kind": "tip", "verdict": "passed"},
                    {"era": "allegra", "kind": "earlier", "verdict": "passed"},
                    {"era": "allegra", "kind": "later", "verdict": "passed"}]
        self.assertEqual(eramonitor.failures(evidence), [])
        self.assertEqual(eramonitor.incomplete(evidence, ["shelley", "allegra", "mary"]),
                         ["LocalTxMonitor shelley: no passed check of later",
                          "LocalTxMonitor mary: no passed check of earlier, later, tip"])


if __name__ == "__main__":
    unittest.main()
