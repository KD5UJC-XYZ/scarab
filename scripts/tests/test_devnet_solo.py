# SPDX-License-Identifier: Apache-2.0
"""The `solo` scenario's verdict: a chain only the Scala node made, a tip that grows, a transfer in its block."""
import pathlib
import subprocess
import sys
import unittest
from unittest import mock

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from devnet.scenarios import solo

TXID = "aa" * 32
PAYEE = "addr_test1payee"


def block_hash(n):
    return f"{n:064x}"


def forged(n, txs=(), prev="genesis", block_no=None):
    """The `forged`, `adopted` and `extended` events of block `n`, numbered `block_no` (n by default), whose previous
    block is block n - 1 (None for block 0) unless `prev` names another."""
    number = n if block_no is None else block_no
    before = (None if n == 0 else block_hash(n - 1)) if prev == "genesis" else prev
    block = {"slot": n + 3, "blockNo": number, "hash": block_hash(n)}
    return [{"event": "forged", "slot": n + 3, "blockNo": number, "hash": block_hash(n), "prev": before,
             "txs": list(txs)},
            {"event": "adopted", "block": block, "latencyMs": 4},
            {"event": "extended", "block": block, "era": "Conway"}]


SHUTDOWN = {"event": "shutdownSnapshot", "anchor": {"slot": 3, "blockNo": 0}, "written": True}


def chain(count, tx_at=4):
    """A chain of `count` blocks only the node forged, the transfer `TXID` in block `tx_at` (None: in no block), and
    the shutdown snapshot the node wrote when it stopped."""
    events = [{"event": "forgeStarted", "pool": "ab"}]
    for n in range(count):
        events += forged(n, (TXID,) if n == tx_at else ())
    return events + [SHUTDOWN]


def tip(block, epoch=0, era="Conway"):
    """`query tip` at block `block` of `chain`."""
    return {"block": block, "hash": block_hash(block), "slot": block + 3, "epoch": epoch, "era": era}


def readings(*blocks, every=5):
    return [{"t": i * every, "tip": None if b is None else tip(b)} for i, b in enumerate(blocks)]


LANDED = {"txid": TXID, "payee": PAYEE, "block": {"slot": 7, "blockNo": 4, "hash": block_hash(4)}, "paid": True}


def failures(events, before=None, window=None, transaction=None, other=(), min_blocks=5, stall_limit=30,
             min_epoch=0):
    """The verdict on `events`, the tip readings `before` the observation window and those of the `window`; every
    reading of the run is both together, as `solo` takes them."""
    window = readings(5, 6, 7) if window is None else window
    samples = (readings(3) if before is None else before) + window
    return solo.solo_failures(events, list(other), solo.chain_view(events), samples, window,
                              LANDED if transaction is None else transaction, min_blocks, stall_limit, min_epoch)


def mentions(text, found):
    return any(text in f for f in found)


class ChainViewTests(unittest.TestCase):
    def test_a_chain_only_the_node_forged_passes(self):
        self.assertEqual(failures(chain(8)), [])
        view = solo.chain_view(chain(8))
        self.assertEqual([e["blockNo"] for e in view["onChain"]], list(range(8)))
        self.assertEqual(view["eras"], ["Conway"])

    def test_a_block_the_node_did_not_forge_fails(self):
        events = chain(8) + [{"event": "extended", "block": {"slot": 20, "blockNo": 8, "hash": "ff" * 32},
                              "era": "Conway"}]
        self.assertTrue(mentions("not forged by the Scala node", failures(events)))

    def test_a_gap_in_block_numbers_or_links_fails(self):
        skipped = chain(7) + forged(8, prev=block_hash(6))
        self.assertTrue(mentions("does not follow block 6", failures(skipped)))
        unlinked = chain(7) + forged(7, prev="ee" * 32)
        self.assertTrue(mentions("does not follow block 6", failures(unlinked)))

    def test_the_first_block_is_block_0_after_the_genesis(self):
        after_another = [{"event": "forgeStarted"}] + forged(0, prev="dd" * 32)
        self.assertTrue(mentions("not block 0 after the genesis", solo.chain_view(after_another)["problems"]))
        numbered_1 = [{"event": "forgeStarted"}] + forged(0, block_no=1)
        self.assertTrue(mentions("is block 1", solo.chain_view(numbered_1)["problems"]))
        self.assertEqual(solo.chain_view(chain(1))["problems"], [])

    def test_a_block_extended_with_another_number_or_slot_than_it_was_forged_with_fails(self):
        for field, value in (("blockNo", 50), ("slot", 99)):
            with self.subTest(field):
                events = chain(8)
                at = next(n for n, e in enumerate(events) if e["event"] == "extended" and e["block"]["blockNo"] == 4)
                events[at] = dict(events[at], block=dict(events[at]["block"], **{field: value}))
                self.assertTrue(mentions("extended with another block number or slot", failures(events)))

    def test_a_block_of_another_era_fails(self):
        events = chain(8)
        events[3] = dict(events[3], era="Babbage")
        self.assertTrue(mentions("not only Conway", failures(events)))

    def test_too_few_blocks_on_the_chain_fail(self):
        self.assertTrue(mentions("8 Scala-forged blocks on its chain, 9 required", failures(chain(8), min_blocks=9)))
        self.assertEqual(failures(chain(8), min_blocks=8), [])

    def test_a_rolled_back_block_leaves_the_chain(self):
        events = chain(8) + [{"event": "rolledBack", "to": {"hash": block_hash(6)}, "depth": 1}]
        view = solo.chain_view(events)
        self.assertEqual(len(view["onChain"]), 7)
        self.assertTrue(mentions("rolledBack", failures(events, window=readings(4, 5, 6))))


class VerdictTests(unittest.TestCase):
    def test_no_forger_fails(self):
        self.assertTrue(mentions("forgeStarted", failures(chain(8)[1:])))

    def test_forging_problems_and_errors_fail(self):
        for kind in ("error", "lost", "forgeDefect", "forgeFailed", "forgeStateUpdateError", "nodeCannotForge",
                     "forgedInvalidBlock"):
            with self.subTest(kind):
                self.assertTrue(mentions(f"1 {kind} events", failures(chain(8) + [{"event": kind}])))

    def test_a_stop_without_a_shutdown_snapshot_fails(self):
        self.assertTrue(mentions("without a shutdown snapshot", failures(chain(8)[:-1])))
        unwritten = chain(8)[:-1] + [dict(SHUTDOWN, written=False)]
        self.assertTrue(mentions("without a shutdown snapshot", failures(unwritten)))

    def test_unparsed_output_fails(self):
        self.assertTrue(mentions("unexpected Scala output: boom", failures(chain(8), other=["boom"])))

    def test_an_opened_connection_fails_but_a_local_client_does_not(self):
        opened = {"event": "connection", "what": "opened", "remote": "127.0.0.1:1"}
        self.assertTrue(mentions("opened node-to-node", failures(chain(8) + [opened])))
        local = {"event": "inbound", "state": "closed", "reason": "client finished"}
        self.assertEqual(failures(chain(8) + [local]), [])

    def test_the_socket_must_answer_conway(self):
        self.assertTrue(mentions("never answered", failures(chain(8), before=readings(None), window=readings(None))))
        babbage = readings(3)
        babbage[0]["tip"]["era"] = "Babbage"
        self.assertTrue(mentions("named eras other than Conway: ['Babbage']", failures(chain(8), before=babbage)))

    def test_an_answer_that_names_no_block_is_judged(self):
        for answer in ({"era": "Conway"}, {"unreadable": "garbage"}, {"era": "Conway", "hash": block_hash(6)},
                       {"era": "Conway", "hash": block_hash(1), "block": True},
                       {"era": "Conway", "hash": [block_hash(6)], "block": 6}):
            with self.subTest(answer=answer):
                window = readings(5, 6, 7)
                window[1]["tip"] = answer
                self.assertTrue(mentions("not blocks of the node's chain", failures(chain(8), window=window)))
        for era in (None, ["Conway"]):
            with self.subTest(era=era):
                window = readings(5, 6, 7)
                window[1]["tip"]["era"] = era
                self.assertTrue(mentions(f"named eras other than Conway: [{era!r}]", failures(chain(8), window=window)))

    def test_what_query_tip_answered_is_kept(self):
        for answer, kept in (((0, '{"era": "Conway", "block": 4}', ""), {"era": "Conway", "block": 4}),
                             ((0, "garbage", ""), {"unreadable": "garbage"}),
                             ((0, "[1]", ""), {"unreadable": "[1]"}),
                             ((1, "", "connection refused"), None)):
            with self.subTest(answer=answer):
                with mock.patch.object(solo, "cli", lambda args, text, timeout=90: answer):
                    self.assertEqual(solo.tip(None), kept)
        with mock.patch.object(solo, "cli", lambda args, text, timeout=90: (0, "garbage", "")):
            window = readings(5, 6, 7)
            window[1]["tip"] = solo.tip(None)
        self.assertTrue(mentions("not blocks of the node's chain", failures(chain(8), window=window)))

    def test_every_tip_answered_has_a_whole_slot_and_epoch(self):
        for where, field, value in ((2, "slot", False), (1, "epoch", []), (0, "slot", "11"), (1, "epoch", True)):
            with self.subTest(where=where, field=field, value=value):
                window = readings(5, 6, 7)
                window[where]["tip"][field] = value
                self.assertTrue(mentions("lack a whole slot or epoch", failures(chain(8), window=window)))

    def test_the_tip_readings_are_kept_whole(self):
        samples = [{"t": 0.123456, "end": 30.004321, "tip": tip(5)}, {"t": 35.0, "end": 35.2, "tip": None}]
        record = solo.tips_record(samples, samples[:1])
        self.assertEqual(record["readings"][0], {"sent": 0.123456, "answered": 30.004321, "tip": tip(5)})
        self.assertIsNone(record["readings"][1]["tip"])
        self.assertEqual(record["window"], 1)
        self.assertIsNone(solo.tips_record([], [])["longestStallSeconds"])

    def test_every_tip_answered_is_a_block_of_the_chain(self):
        stranger = readings(3)
        stranger[0]["tip"]["hash"] = "ff" * 32
        self.assertTrue(mentions("1 tips the socket answered are not blocks", failures(chain(8), before=stranger)))
        misnumbered = readings(5, 6, 7)
        misnumbered[1]["tip"]["block"] = 9
        self.assertTrue(mentions("not blocks of the node's chain", failures(chain(8), window=misnumbered)))
        beyond = readings(5, 6, 8)  # a tip past the chain the log holds
        self.assertTrue(mentions("not blocks of the node's chain", failures(chain(8), window=beyond)))

    def test_the_tip_must_grow_over_the_window_and_reach_the_epoch(self):
        self.assertTrue(mentions("did not grow over the observation window", failures(chain(8), window=readings(5, 5))))
        self.assertTrue(mentions("epoch 0, 1 required", failures(chain(8), min_epoch=1)))
        later = readings(5, 6, 7)
        later[-1]["tip"]["epoch"] = 1
        self.assertEqual(failures(chain(8), window=later, min_epoch=1), [])

    def test_growth_before_the_window_does_not_count(self):
        self.assertTrue(mentions("did not grow over the observation window",
                                 failures(chain(8), before=readings(1, 3), window=readings(7, 7))))

    def test_the_window_needs_a_tip_at_its_first_and_its_last_reading(self):
        for window in (readings(None, 6, 7), readings(5, 6, None), []):
            with self.subTest(window=window):
                self.assertTrue(mentions("no tip at its first or its last reading",
                                         failures(chain(8), window=window)))

    def test_a_stall_over_the_limit_fails(self):
        stalled = readings(3, 4, 4, 4, 4, 4, 4, 4, 7)  # block 4 may have come just after 0 s, block 5 just before 40 s
        self.assertEqual(solo.longest_stall(stalled), 40)
        self.assertTrue(mentions("may not have grown for 40.00 s", failures(chain(8), window=stalled)))
        self.assertEqual(failures(chain(8), window=stalled, stall_limit=40), [])

    def test_a_stall_is_bounded_from_above(self):
        self.assertEqual(solo.longest_stall([]), 0.0)
        self.assertEqual(solo.longest_stall(readings(3, 4, 5)), 10)  # from before one growth to the next
        self.assertEqual(solo.longest_stall(readings(3, 4, 4, 4, 5, every=10)), 40)
        self.assertEqual(solo.longest_stall(readings(3, None, None, 4)), 15)  # no tip shows no growth
        self.assertEqual(solo.longest_stall(readings(None, None, 3, 4)), 15)  # block 3 may have come before 0 s
        self.assertEqual(solo.longest_stall(readings(3, 4, 4, 4)), 15)  # to the last reading
        self.assertEqual(solo.longest_stall(readings(5, 4, 4, 6)), 15)  # a lower block is no growth
        self.assertEqual(solo.longest_stall([{"t": 0, "tip": {"block": 3}}, {"t": 0, "tip": {"era": "Conway"}},
                                             {"t": 5, "tip": {"block": 4}}]), 5)  # an answer with no block number

    def test_a_failed_reading_bounds_nothing(self):
        failed = [{"t": t, "tip": None if b is None else tip(b)} for t, b in ((0, 3), (10, None), (20, 4), (38, 5))]
        self.assertEqual(solo.longest_stall(failed), 38)  # block 4 may have come just after 0 s, block 5 at 38 s
        self.assertTrue(mentions("may not have grown for 38.00 s", failures(chain(8), window=failed)))

    def test_a_stall_counts_to_the_answer_and_is_not_rounded(self):
        answered = [{"t": t, "end": t + 1, "tip": tip(b)} for t, b in ((0, 3), (5, 4), (10, 4))]
        self.assertEqual(solo.longest_stall(answered), 11)  # from the sending of the first to the last answer
        late = [{"t": 0, "tip": tip(5)}, {"t": 1, "end": 30.04, "tip": tip(6)}]
        self.assertEqual(solo.longest_stall(late), 30.04)
        self.assertTrue(mentions("may not have grown for 30.04 s", failures(chain(8), window=late)))

    def test_the_transaction_must_land_on_the_chain_and_pay(self):
        self.assertTrue(mentions("the transaction: transaction build: no",
                                 failures(chain(8), transaction={"error": "transaction build: no"})))
        self.assertTrue(mentions(f"the transaction {TXID} reached no Scala-forged block", failures(chain(8, None))))
        rolled_back = chain(8) + [{"event": "rolledBack", "to": {"hash": block_hash(3)}, "depth": 4}]
        self.assertTrue(mentions("reached no Scala-forged block",
                                 failures(rolled_back, before=readings(1), window=readings(1, 2, 3))))
        self.assertTrue(mentions("did not show the payee", failures(chain(8), transaction={**LANDED, "paid": False})))
        unasked = {k: v for k, v in LANDED.items() if k not in ("block", "paid")}
        self.assertTrue(mentions("query utxo was not asked", failures(chain(8), transaction=unasked)))


class StopTests(unittest.TestCase):
    def test_the_end_of_a_sigterm_passes(self):
        self.assertEqual(solo.stop_failures({"stopExit": 0, "seconds": 0.7, "exitCode": 143}), [])

    def test_a_failed_slow_or_killed_stop_fails(self):
        self.assertTrue(mentions("docker stop exited with 1",
                                 solo.stop_failures({"stopExit": 1, "seconds": 0.7, "exitCode": 143})))
        self.assertTrue(mentions("did not end within 30 s of SIGTERM (30.0 s)",
                                 solo.stop_failures({"stopExit": 0, "seconds": 30.0, "exitCode": 143})))
        self.assertEqual(solo.stop_failures({"stopExit": 0, "seconds": 29.99, "exitCode": 143}), [])
        for code in (137, 0, 1, None):
            with self.subTest(code=code):
                self.assertTrue(mentions(f"ended with {code} on the run's stop",
                                         solo.stop_failures({"stopExit": 0, "seconds": 0.7, "exitCode": code})))


class ReleaseTests(unittest.TestCase):
    def run_release(self, names, kept, remain, answers=True):
        """`release` against a Docker that removes every container but those in `remain` (and lists them with
        another container's), or, unless it `answers`, fails every command; the commands it ran."""
        commands = []

        def docker(*args, check=True, timeout=None):
            commands.append(args)
            if not answers:
                return subprocess.CompletedProcess(args, 1, "", "Cannot connect to the Docker daemon")
            listed = "\n".join(sorted(remain | {"other-ref"})) if args[:2] == ("container", "ls") else ""
            return subprocess.CompletedProcess(args, 0, listed, "")
        with mock.patch.object(solo, "docker", docker):
            return solo.release(names, kept), commands

    def test_only_the_runs_containers_but_the_kept_ones_are_removed(self):
        found, commands = self.run_release(["n-ref", "n-scala", "n-cli"], ["n-ref"], set())
        self.assertEqual(found, [])
        self.assertEqual(commands[0], ("rm", "-f", "n-scala", "n-cli"))
        self.assertNotIn("n-ref", [a for c in commands for a in c])

    def test_a_container_still_there_fails(self):
        found, _ = self.run_release(["n-ref", "n-cli"], [], {"n-cli"})
        self.assertEqual(found, ["the run could not remove its containers ['n-cli']"])

    def test_nothing_created_runs_nothing(self):
        self.assertEqual(self.run_release([], [], set()), ([], []))

    def test_a_docker_that_does_not_answer_fails(self):
        found, _ = self.run_release(["n-cli"], [], set(), answers=False)
        self.assertTrue(mentions("could not confirm the removal of its containers ['n-cli']", found))
        for error in (subprocess.TimeoutExpired(["docker"], 60), FileNotFoundError("docker")):
            with self.subTest(error=error):
                def docker(*args, check=True, timeout=None):
                    raise error
                with mock.patch.object(solo, "docker", docker):
                    self.assertTrue(mentions("could not confirm the removal of its containers ['n-cli']",
                                             solo.release(["n-cli"], [])))

    def test_present_needs_an_answer(self):
        with mock.patch.object(solo, "docker", lambda *args, check=True, timeout=None:
                               subprocess.CompletedProcess(args, 0, "a-ref\nb-cli,b-alias\n", "")):
            self.assertEqual(solo.present(["a-ref", "a-cli", "b-cli"]), ["a-ref", "b-cli"])
        with mock.patch.object(solo, "docker", lambda *args, check=True, timeout=None:
                               subprocess.CompletedProcess(args, 1, "", "Cannot connect")):
            with self.assertRaises(SystemExit):
                solo.present(["a-ref"])


class TransactionBlockTests(unittest.TestCase):
    def test_the_block_holding_the_transaction_must_be_on_the_chain(self):
        events = chain(6)
        found = solo.tx_block(events, solo.chain_view(events)["chain"], TXID)
        self.assertEqual(found["blockNo"], 4)
        self.assertIsNone(solo.tx_block(events, solo.chain_view(events)["chain"][:3], TXID))
        self.assertIsNone(solo.tx_block(events, solo.chain_view(events)["chain"], "dd" * 32))


class PaysTests(unittest.TestCase):
    def output(self, address=PAYEE, lovelace=solo.AMOUNT, index=0):
        return {f"{TXID}#{index}": {"address": address, "value": {"lovelace": lovelace}}}

    def test_the_payees_output_at_index_0(self):
        self.assertTrue(solo.pays(self.output(), TXID, PAYEE))

    def test_another_address_amount_or_index_does_not_pay(self):
        self.assertFalse(solo.pays(self.output(address="addr_test1faucet"), TXID, PAYEE))
        self.assertFalse(solo.pays(self.output(lovelace=solo.AMOUNT - 1), TXID, PAYEE))
        self.assertFalse(solo.pays(self.output(index=1), TXID, PAYEE))
        self.assertFalse(solo.pays({}, TXID, PAYEE))
        self.assertFalse(solo.pays([], TXID, PAYEE))
        self.assertFalse(solo.pays({f"{TXID}#0": "?"}, TXID, PAYEE))


class WaitTests(unittest.TestCase):
    def setUp(self):
        self.now = [0.0]
        self.pauses = []

    def clock(self):
        return self.now[0]

    def pause(self, seconds):
        self.pauses.append(seconds)
        self.now[0] += seconds

    def test_the_first_true_value_within_the_timeout(self):
        answers = iter([None, False, "yes"])
        got = solo.wait_until(lambda: next(answers), 10, clock=self.clock, pause=self.pause)
        self.assertEqual(got, "yes")
        self.assertEqual(self.now[0], 2.0)

    def test_none_at_the_timeout_and_no_pause_past_it(self):
        got = solo.wait_until(lambda: None, 2.5, clock=self.clock, pause=self.pause)
        self.assertIsNone(got)
        self.assertEqual(self.now[0], 2.5)
        self.assertEqual(self.pauses, [1.0, 1.0, 0.5])

    def test_a_value_found_past_the_deadline_is_not_taken(self):
        def late():
            self.now[0] += 4
            return "late"
        self.assertIsNone(solo.wait_until(late, 3, clock=self.clock, pause=self.pause))
        self.assertEqual(self.pauses, [])


if __name__ == "__main__":
    unittest.main()
