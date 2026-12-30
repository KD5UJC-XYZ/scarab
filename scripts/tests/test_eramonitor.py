# SPDX-License-Identifier: Apache-2.0
"""The LocalTxMonitor walk of the `e2e` era battery (`eramonitor`, #934), without a devnet."""
import hashlib
import pathlib
import sys
import unittest
from types import SimpleNamespace
from unittest import mock

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
from devnet import eramonitor  # noqa: E402
from devnet.cbor import Tag, enc  # noqa: E402

BODY = enc({0: [], 1: [], 2: 0})


def tx(items=4):
    """A transaction of `items` items whose body is `BODY`."""
    return bytes([0x80 + items]) + BODY + b"\xa0" + (b"\xf5" if items == 4 else b"") + b"\xf6"


def item(era, raw):
    return enc([era, Tag(24, raw)])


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
    SPENT = bytes.fromhex("81820482820082008204820582001a85293d4882008200820482008182582000")
    HELD = {TXID: item(4, tx())}

    def judge(self, scala, reference, reply_scala, reply_reference):
        return eramonitor.judge("alonzo", "later", TXID, scala, reference, reply_scala, reply_reference, rereads=True)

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
                "other bytes": ({TXID: item(4, tx(3))}, self.HELD, None, None),
                "listed under the later era": (later, dict(later), None, None)}.items():
            with self.subTest(name):
                self.assertEqual(self.judge(*outcome)["verdict"], "failed")

    def test_a_payment_a_node_met_before_its_submission_is_not_observed(self):
        for name, outcome in {
                "relayed to the Scala node first": (self.HELD, self.HELD, self.SPENT, None),
                "in a block the Scala node has first": ({}, self.HELD, self.SPENT, None),
                "in a block before the second submission": ({}, {}, self.SPENT, None),
                "in a block before the snapshots": ({}, {}, None, None)}.items():
            with self.subTest(name):
                self.assertEqual(self.judge(*outcome)["verdict"], "notObserved")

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
                    mock.patch.object(eramonitor, "payment", lambda *a: (a[-1], TXID)):
                eramonitor.walk(load, "alonzo", "s", "r", rereads=rereads)
                self.assertEqual((sent, len(waited) == 3), (order, confirmed))


class RacedCheckTest(unittest.TestCase):
    """A check a block beat is made again at once with a new payment, a few times."""
    def walk(self, unlisted):
        """The first row of a walk in which the node does not list the first `unlisted` payments, and the payments
        that check took."""
        sent = []

        def payment(*_):
            sent.append(None)
            return b"tx", f"{len(sent):02d}"

        def exchange(*_, **__):
            seen = {} if len(sent) <= unlisted else {f"{len(sent):02d}": item(1, tx(3))}
            return None, None, seen, dict(seen)
        rows = []
        load = SimpleNamespace(wallets=[None], monitor_evidence=rows, name="n", log=lambda _: taken.append(len(sent)),
                               reading=lambda: {"era": "Shelley"}, confirm=lambda _: None)
        taken = []
        with mock.patch.object(eramonitor, "payment", payment), mock.patch.object(eramonitor, "exchange", exchange):
            eramonitor.walk(load, "shelley", "s", "r")
        return rows[0], taken[0]

    def test_it_passes_once_a_payment_is_observed_and_says_how_many_were_not(self):
        for unlisted in range(eramonitor.ATTEMPTS):
            row, taken = self.walk(unlisted)
            with self.subTest(unlisted=unlisted):
                self.assertEqual((row["verdict"], len(row.get("raced", [])), taken), ("passed", unlisted, unlisted + 1))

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
