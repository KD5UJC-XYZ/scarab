# SPDX-License-Identifier: Apache-2.0
"""Unit tests for the `leios-regimes` scenario (`devnet/scenarios/leios_regimes.py`, #1664): the registration waves and
the epoch regimes they give, the reading of the reference nodes' and Scarab's logs, what counts as an overflowing
ranking block, and the judge. No Docker.

Run from the repository root:  python3 -m unittest discover -s scripts/tests -v
"""
import contextlib
import io
import itertools
import json
import pathlib
import sys
import tempfile
import unittest
import unittest.mock
from datetime import datetime, timedelta, timezone
from fractions import Fraction
from types import SimpleNamespace

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from devnet import cli, dijkstra, leios_traces  # noqa: E402
from devnet.scenarios import leios_regimes as lr  # noqa: E402

THRESHOLD = Fraction(3, 4)
EPOCH = 800
CAPACITY = 89_088


BASE = datetime(2026, 12, 5, 19, 40, tzinfo=timezone.utc)


def at(second):
    """The log time `second` seconds into the run, with microseconds as Scarab writes them."""
    return (BASE + timedelta(seconds=second)).strftime("%Y-%m-%dT%H:%M:%S.%fZ")


# the times of lines a test gives none: increasing in the order the lines are made, before any time a test gives
CLOCK = itertools.count()


def auto_time():
    return at(-1000 + next(CLOCK) * 1e-6)


def ref_line(kind, when=None, **fields):
    """A reference node's JSON log line, at `when` or else a time after every line made before it."""
    return json.dumps({"at": at(when) if when is not None else auto_time(), "ns": "x",
                       "data": {"kind": kind, **fields}, "sev": "Info"})


def ref_text(lines, end=True):
    """A whole reference log around `lines`: the text the node writes before its records, its start and forging
    loop, and (with `end`) the closing of its ChainDB, ended by a newline."""
    head = ["cardano-config: unrecognised configuration key(s): LeiosMinOfferLead (ignored)",
            "Node configuration: NodeConfiguration {ncSocketConfig = ...}",
            ref_line("OpenedDB"), ref_line("TraceStartLeadershipCheck", slot=0)]
    return "\n".join(head + lines + ([ref_line("TraceOpenEvent.ClosedDB")] if end else [])) + "\n"


def mempool(size, when=None):
    return ref_line("TraceMempoolAddedTx", when, mempoolSize={"bytes": size, "numTxs": size // 14_000},
                    tx={"txid": "ab"})


def reference_forge(slot, size, mode="TraceForgePrepared", eb=None):
    """The lines of one reference forge at `slot` on a mempool of `size` bytes, announcing `eb` if given."""
    lines = [mempool(size), ref_line(mode, slot=slot), ref_line("TraceForgedBlock", slot=slot, block=f"rb{slot}")]
    if eb:
        lines += [ref_line("LeiosBlockForged", slot=slot, hash=eb, numTxs=3),
                  ref_line("LeiosBlockAnnounced", ebSlot=slot, ebHash=eb, rbHash=f"rb{slot}")]
    return lines


def took_in(eb, rb, body=True, closure=True, voted=True, certified=True, slot=3400):
    """A reference node's lines of an EB reaching it at its point (`slot`, #1678): its body and its closure acquired,
    its vote for the announcing block `rb`, and its vote state's certificate for it, each where asked."""
    return ([ref_line("LeiosBlockAcquired", ebSlot=slot, ebHash=eb)] if body else []) + (
        [ref_line("LeiosBlockTxsAcquired", ebSlot=slot, ebHash=eb)] if closure else []) + (
        [ref_line("LeiosVoted", ebSlot=slot, ebHash=eb, vote={"rbHash": rb, "voterId": 0})] if voted else []) + (
        [ref_line("LeiosCertified", ebSlot=slot, rbHash=rb)] if certified else [])


# Scarab's announcing block of the quorate window (`scarab_forge(3400, ..., eb="s4")`, hash `s3400`) on node 1's
# immutable chain
SCARAB_ON_CHAIN = [{"slot": 3400, "hash": "s3400", "announces": "s4"}]


def scarab_forge(slot, size, eb=None):
    """Scarab's lines of one forge at `slot` with `size` bytes in its pool, announcing `eb` if given."""
    events = [{"event": "mempoolAdded", "tx": f"t{slot}", "size": 14_000, "count": 1, "bytes": size},
              {"event": "nodeIsLeader", "slot": slot},
              {"event": "forged", "slot": slot, "epoch": slot // EPOCH, "hash": f"s{slot}", "txs": ["a"] * 6,
               "bodySize": 84_000}]
    if eb:
        events += [{"event": "leiosBlockForged", "slot": slot, "hash": eb, "numTxs": 2},
                   {"event": "leiosBlockAnnounced", "rbHash": f"s{slot}", "ebSlot": slot, "ebHash": eb}]
    return events


def scarab_events(events, end=True):
    """Scarab's whole log around `events`: its start and its forging, and (with `end`) its shutdown snapshot; an
    event without a time is given one after every line made before it."""
    whole = ([{"event": "started"}, {"event": "forgeStarted"}] + events
             + ([{"event": "shutdownSnapshot", "written": False}] if end else []))
    return [e if "at" in e else {**e, "at": auto_time()} for e in whole]


# Dijkstra at epoch 1, the early wave (pools 1 and 2) in epoch 1, the late wave in epoch 2: no quorum possible in
# epochs 1 to 3, a quorate committee from epoch 4
EARLIER_NODE = "78843ec2cf0b43fd323387224c60df66acc636c5"
EARLIER_DELAY = lr.lt.committee_delay(EARLIER_NODE)
REGIMES = lr.epoch_regimes(1, 5, [([1, 2], 1), ([3, 4, 5], 2)], 5, THRESHOLD, EARLIER_DELAY)


class WavesTest(unittest.TestCase):
    def test_the_early_wave_is_pool_1_and_the_forgers_by_default(self):
        self.assertEqual(lr.registration_waves(5, 2, []), ([1, 2], [3, 4, 5]))
        self.assertEqual(lr.registration_waves(5, 3, [4]), ([4], [1, 2, 3, 5]))

    def test_the_forger_is_not_pool_1_and_the_early_pools_exist(self):
        for forger, early in ((1, []), (6, []), (2, [7])):
            with self.assertRaises(SystemExit):
                lr.registration_waves(5, forger, early)

    def test_the_early_wave_stays_below_the_threshold_and_the_late_one_is_not_empty(self):
        lr.check_waves(5, [1, 2, 3], [4, 5], THRESHOLD)
        with self.assertRaises(SystemExit):
            lr.check_waves(5, [1, 2, 3, 4], [5], THRESHOLD)
        with self.assertRaises(SystemExit):
            lr.check_waves(5, [1, 2, 3, 4, 5], [], THRESHOLD)

    def test_announcements_are_relayed_past_their_votes_and_accepted_for_longer_than_relayed(self):
        for scale, send in ((1, 2.1), (0.2, 0.42)):
            periods = {"leiosAnnouncementPeriodLength": 100 * scale, "leiosVotePeriodLength": 400 * scale,
                       "leiosDiffusionPeriodLength": 700 * scale}
            self.assertEqual(lr.lt.announcement_age_limits(periods),
                             {"LeiosAnnouncementAgeLimits": {"Send": send, "Receive": send + 5}})

    def test_adaptive_endorsements_are_explicit(self):
        self.assertEqual(lr.adaptive_config(True), {"LeiosAdaptiveEndorsements": {"Enabled": True}})
        self.assertEqual(lr.adaptive_config(False), {"LeiosAdaptiveEndorsements": {"Enabled": False}})


class RegimeTest(unittest.TestCase):
    def test_a_wave_is_seated_two_boundaries_after_its_epoch(self):
        self.assertEqual([(r["epoch"], r["keyedPools"], r["keyedShare"], r["quorumPossible"]) for r in REGIMES],
                         [(1, [], "0", False), (2, [], "0", False), (3, [1, 2], "2/5", False),
                          (4, [1, 2, 3, 4, 5], "1", True), (5, [1, 2, 3, 4, 5], "1", True)])

    def test_final_w49_seats_each_wave_one_epoch_later(self):
        rows = lr.epoch_regimes(1, 5, [([1, 2], 1), ([3, 4, 5], 2)], 5, THRESHOLD,
                                lr.lt.committee_delay(dijkstra.LEIOS_NODE_REVISION))
        self.assertEqual([row["keyedPools"] for row in rows], [[], [], [], [1, 2], [1, 2, 3, 4, 5]])
        self.assertEqual([r["epoch"] for r in rows if r["quorumPossible"]], [5])

    def test_a_wave_not_included_seats_nothing(self):
        rows = lr.epoch_regimes(1, 4, [([1, 2], 1), ([3, 4, 5], None)], 5, THRESHOLD, EARLIER_DELAY)
        self.assertFalse(any(r["quorumPossible"] for r in rows))

    def test_a_slot_is_placed_by_its_epoch(self):
        self.assertIsNone(lr.regime_of(799, EPOCH, REGIMES), "Conway is no regime")
        self.assertFalse(lr.regime_of(3 * EPOCH + 799, EPOCH, REGIMES)["quorumPossible"])
        self.assertTrue(lr.regime_of(4 * EPOCH, EPOCH, REGIMES)["quorumPossible"])
        self.assertEqual(lr.regime_of(9 * EPOCH, EPOCH, REGIMES)["epoch"], 9, "past the last row, the last keys")


class LogTest(unittest.TestCase):
    def test_a_reference_forge_reads_its_mempool_its_path_and_its_announcement(self):
        lines = (reference_forge(900, 150_000) + reference_forge(950, 150_000, mode="TraceForgeUnprepared")
                 + reference_forge(3300, 150_000, eb="e1") + [ref_line("LeiosAdaptiveEb", ebSlot=3300,
                                                                       ebCapacityScale=0.8)])
        seen = lr.reference_log(ref_text(lines), False)
        self.assertEqual(lr.log_problems(seen["usability"]), [], "the text before the first record is no record")
        self.assertEqual([(f["slot"], f["mempoolBytes"], f["mode"]) for f in seen["forged"]],
                         [(900, 150_000, "prepared"), (950, 150_000, "unprepared"), (3300, 150_000, "prepared")])
        self.assertEqual([(a["slot"], a["ebHash"], a["ebTxs"]) for a in seen["announced"]], [(3300, "e1", 3)])
        self.assertEqual([(s["slot"], s["scale"]) for s in seen["adaptive"]], [(3300, 0.8)])

    def test_scarabs_pool_is_rebuilt_from_its_additions_and_removals(self):
        events = [{"event": "mempoolAdded", "tx": "a", "size": 50_000, "count": 1, "bytes": 50_000},
                  {"event": "mempoolAdded", "tx": "b", "size": 50_000, "count": 2, "bytes": 100_000},
                  {"event": "nodeIsLeader", "slot": 900},
                  {"event": "forged", "slot": 900, "hash": "s1", "txs": ["a"], "bodySize": 50_100},
                  {"event": "mempoolAdopted", "tx": "a"},
                  {"event": "nodeIsLeader", "slot": 950},
                  {"event": "forged", "slot": 950, "hash": "s2", "txs": ["b"], "bodySize": 50_100},
                  {"event": "mempoolSynced", "count": 0, "bytes": 0, "dropped": 1},
                  {"event": "nodeIsLeader", "slot": 990},
                  {"event": "forged", "slot": 990, "hash": "s3", "txs": [], "bodySize": 10},
                  {"event": "forged", "slot": 995, "hash": "s4", "txs": [], "bodySize": 10}]
        self.assertEqual([f["mempoolBytes"] for f in lr.scarab_log(scarab_events(events))["forged"]],
                         [100_000, None, 0, None],
                         "a forge without its leader line has no selection-time size")

    def test_scarabs_announcement_carries_its_eb(self):
        seen = lr.scarab_log(scarab_events(scarab_forge(900, 150_000, eb="e9")))
        self.assertEqual([(a["slot"], a["ebHash"], a["ebTxs"]) for a in seen["announced"]], [(900, "e9", 2)])

    def test_an_rb_overflows_on_a_fuller_mempool_and_a_reference_one_only_when_prepared(self):
        self.assertTrue(lr.overflowed({"mempoolBytes": CAPACITY + 1, "mode": None}, CAPACITY, reference=False))
        self.assertFalse(lr.overflowed({"mempoolBytes": CAPACITY, "mode": None}, CAPACITY, reference=False))
        self.assertFalse(lr.overflowed({"mempoolBytes": None, "mode": None}, CAPACITY, reference=False))
        self.assertTrue(lr.overflowed({"mempoolBytes": CAPACITY + 1, "mode": "prepared"}, CAPACITY, reference=True))
        for mode in ("unprepared", "partial", None):
            self.assertFalse(lr.overflowed({"mempoolBytes": CAPACITY + 1, "mode": mode}, CAPACITY, reference=True))


class JudgeTest(unittest.TestCase):
    def producers(self, scarab_no_quorum_eb=None, reference_no_quorum_eb=None, scarab_quorate_eb="s4",
                  reference_quorate_eb="r4", no_quorum_size=150_000):
        reference = (reference_forge(1700, no_quorum_size, eb=reference_no_quorum_eb)
                     + reference_forge(3300, 150_000, eb=reference_quorate_eb) + took_in("s4", "s3400"))
        scarab = scarab_forge(2500, no_quorum_size, eb=scarab_no_quorum_eb) + scarab_forge(3400, 150_000,
                                                                                         eb=scarab_quorate_eb)
        return {"reference node 1": lr.reference_log(ref_text(reference), False),
                lr.SCARAB: lr.scarab_log(scarab_events(scarab))}

    def test_no_announcement_without_a_quorum_and_both_sides_once_quorate_pass(self):
        verdict = lr.judge(self.producers(), REGIMES, EPOCH, CAPACITY,
                           chain=[{"slot": 3300, "announces": "r4"}, *SCARAB_ON_CHAIN])
        self.assertEqual(verdict["verdict"], "passed", verdict)
        self.assertEqual(verdict["noQuorum"]["sides"][lr.SCARAB]["overflowed"], 1)
        self.assertEqual(verdict["noQuorum"]["sides"]["reference"]["overflowed"], 1)
        self.assertEqual(verdict["quorate"]["sides"][lr.SCARAB]["announced"], 1)
        self.assertEqual(verdict["noQuorum"]["epochs"], [2, 3])

    def test_scarab_announcing_while_no_quorum_is_possible_fails(self):
        verdict = lr.judge(self.producers(scarab_no_quorum_eb="bad"), REGIMES, EPOCH, CAPACITY)
        self.assertEqual(verdict["verdict"], "failed")
        self.assertIn("scarab announced endorser block bad at slot 2500 (epoch 3, keyed stake 2/5)",
                      verdict["problems"][0])

    def test_a_reference_announcement_or_one_on_the_chain_while_no_quorum_is_possible_fails(self):
        self.assertEqual(lr.judge(self.producers(reference_no_quorum_eb="r"), REGIMES, EPOCH, CAPACITY)["verdict"],
                         "failed")
        verdict = lr.judge(self.producers(), REGIMES, EPOCH, CAPACITY, chain=[{"slot": 1700, "announces": "c" * 64}])
        self.assertEqual(verdict["verdict"], "failed")
        self.assertIn("node 1's chain holds a block at slot 1700", verdict["problems"][0])

    def test_no_overflow_while_no_quorum_is_possible_is_incomplete_not_a_pass(self):
        verdict = lr.judge(self.producers(no_quorum_size=CAPACITY), REGIMES, EPOCH, CAPACITY, chain=SCARAB_ON_CHAIN)
        self.assertEqual(verdict["verdict"], "incomplete")
        self.assertEqual(len(verdict["incomplete"]), 2, "neither side's silence shows anything")

    def test_no_endorser_block_once_quorate_fails_after_an_overflow_and_is_incomplete_without_one(self):
        verdict = lr.judge(self.producers(scarab_quorate_eb=None), REGIMES, EPOCH, CAPACITY)
        self.assertEqual(verdict["verdict"], "failed")
        self.assertIn("Scarab forged 1 ranking blocks that overflowed once the committee was quorate",
                      verdict["problems"][0])
        producers = self.producers(reference_quorate_eb=None)
        producers["reference node 1"]["forged"][-1]["mode"] = "unprepared"
        verdict = lr.judge(producers, REGIMES, EPOCH, CAPACITY)
        self.assertEqual(verdict["verdict"], "incomplete")

    def test_conway_forgings_are_in_no_window(self):
        producers = self.producers()
        producers[lr.SCARAB]["forged"].append({"slot": 10, "mempoolBytes": 0, "mode": None, "line": "{}"})
        verdict = lr.judge(producers, REGIMES, EPOCH, CAPACITY)
        self.assertEqual(verdict["noQuorum"]["sides"][lr.SCARAB]["forged"], 1)

    def test_the_adaptive_samples_are_summarised_per_window(self):
        lines = [ref_line("LeiosAdaptiveEb", ebSlot=1700, ebCapacityScale=0.8),
                 ref_line("LeiosAdaptiveEb", ebSlot=1800, ebCapacityScale=0.64),
                 ref_line("LeiosAdaptiveEb", ebSlot=3300, ebCapacityScale=0.66)]
        summary = lr.adaptive_summary({"reference node 1": lr.reference_log(ref_text(lines), False)}, REGIMES, EPOCH)
        self.assertEqual(summary["reference node 1"]["noQuorum"]["leastScale"], 0.64)
        self.assertEqual(summary["reference node 1"]["quorate"]["samples"], 1)

    def test_scarab_s_adaptive_samples_are_read_and_summarised_as_the_reference_s(self):
        samples = [{"event": "leiosAdaptiveEb", "ebSlot": 1700, "ebHash": "e1", "missedQuorum": True,
                    "certifiable": True, "ebCapacityScale": 0.8},
                   {"event": "leiosAdaptiveEb", "ebSlot": 3300, "ebHash": "e2", "missedQuorum": False,
                    "certifiable": True, "ebCapacityScale": 0.82}]
        seen = lr.scarab_log(scarab_events(samples))
        self.assertEqual([(a["slot"], a["scale"]) for a in seen["adaptive"]], [(1700, 0.8), (3300, 0.82)])
        summary = lr.adaptive_summary({lr.SCARAB: seen}, REGIMES, EPOCH)
        self.assertEqual(summary[lr.SCARAB]["noQuorum"]["leastScale"], 0.8)
        self.assertEqual(summary[lr.SCARAB]["quorate"]["samples"], 1)


class UsabilityTest(unittest.TestCase):
    """A producer's silence is evidence only when its log can be read whole (#1667 review)."""
    EXPECTED = ["reference node 1", "reference node 3", lr.SCARAB]

    def producers(self, node3):
        quiet = reference_forge(1700, 150_000) + reference_forge(3300, 150_000, eb="r4") + took_in("s4", "s3400")
        return {"reference node 1": lr.reference_log(ref_text(quiet), False),
                "reference node 3": lr.reference_log(node3, False),
                lr.SCARAB: lr.scarab_log(scarab_events(scarab_forge(2500, 150_000) + scarab_forge(3400, 150_000,
                                                                                                    eb="s4")))}

    def verdict(self, node3):
        return lr.judge(self.producers(node3), REGIMES, EPOCH, CAPACITY, chain=SCARAB_ON_CHAIN,
                        expected=self.EXPECTED)

    def test_every_expected_log_whole_passes(self):
        self.assertEqual(self.verdict(ref_text(reference_forge(1800, 150_000)
                                               + took_in("s4", "s3400", certified=False)))["verdict"], "passed")

    def test_an_empty_missing_cut_or_unreadable_reference_log_is_incomplete_not_silence(self):
        announcement = ref_line("LeiosBlockAnnounced", ebSlot=1800, ebHash="ee", rbHash="rr")
        for text, reason in (("", "empty"), (None, "missing"),
                             (ref_text([]) + announcement[:40], "cut short"),
                             (ref_text([announcement[:40]]), "1 records that do not parse"),
                             (ref_text(reference_forge(1800, 150_000), end=False), "no end record")):
            verdict = self.verdict(text)
            self.assertEqual(verdict["verdict"], "incomplete", reason)
            self.assertTrue(any("reference node 3" in i and reason in i for i in verdict["incomplete"]),
                            (reason, verdict["incomplete"]))

    def test_an_expected_producer_with_no_log_at_all_is_incomplete(self):
        producers = self.producers(ref_text([]))
        del producers["reference node 3"]
        verdict = lr.judge(producers, REGIMES, EPOCH, CAPACITY, expected=self.EXPECTED)
        self.assertEqual(verdict["verdict"], "incomplete")
        self.assertEqual(verdict["logs"]["reference node 3"], None)

    def test_scarabs_log_must_be_whole_too(self):
        whole = scarab_events(scarab_forge(2500, 150_000))
        self.assertEqual(lr.log_problems(lr.scarab_log(whole)["usability"]), [])
        self.assertEqual(lr.log_problems(lr.scarab_log(whole, other=["Exception in thread"])["usability"]),
                         ["1 records that do not parse"])
        self.assertEqual(lr.log_problems(lr.scarab_log(whole, cut='{"event":"for')["usability"]), ["cut short"])
        self.assertEqual(lr.log_problems(lr.scarab_log(whole[1:])["usability"]), ["no start record"])
        self.assertEqual(lr.log_problems(lr.scarab_log([], present=False)["usability"]), ["missing"])

    def test_a_failure_stays_a_failure_beside_an_unusable_log(self):
        producers = self.producers(None)
        producers[lr.SCARAB] = lr.scarab_log(scarab_events(scarab_forge(2500, 150_000, eb="bad")))
        self.assertEqual(lr.judge(producers, REGIMES, EPOCH, CAPACITY, expected=self.EXPECTED)["verdict"], "failed")


class SelectionTimeTest(unittest.TestCase):
    """Overflow is the pool a forge selected from, in the order of the events' times (#1667 review)."""

    def scarab(self, events):
        return lr.scarab_log(scarab_events(events))["forged"][0]["mempoolBytes"]

    def test_a_scarab_pool_line_written_before_its_forge_but_timed_after_it_does_not_count(self):
        # the pre-fix run's slot 1682: 69,215 bytes at the leader check, 166,116 only after the forge
        events = [{"event": "mempoolAdded", "at": at(1.0), "tx": "a", "size": 14_000, "count": 5, "bytes": 69_215},
                  {"event": "nodeIsLeader", "at": at(1.1), "slot": 1682},
                  {"event": "mempoolAdded", "at": at(1.3), "tx": "b", "size": 14_000, "count": 12, "bytes": 166_116},
                  {"event": "forged", "at": at(1.2), "slot": 1682, "hash": "s", "txs": ["a"] * 5}]
        self.assertEqual(self.scarab(events), 69_215)
        self.assertFalse(lr.overflowed({"mempoolBytes": self.scarab(events)}, CAPACITY, reference=False))

    def test_a_scarab_pool_line_written_after_its_forge_but_timed_before_it_counts(self):
        events = [{"event": "mempoolAdded", "at": at(1.0), "tx": "a", "size": 14_000, "count": 12, "bytes": 166_116},
                  {"event": "nodeIsLeader", "at": at(1.1), "slot": 900},
                  {"event": "forged", "at": at(1.3), "slot": 900, "hash": "s", "txs": ["a"] * 6},
                  {"event": "mempoolAdopted", "at": at(1.2), "tx": "a"}]
        self.assertIsNone(self.scarab(events), "the removal invalidated the minimum before the forge")

    def test_a_scarab_pool_that_fell_below_the_block_before_the_forge_is_no_overflow(self):
        events = [{"event": "mempoolAdded", "at": at(1.0), "tx": "a", "size": 14_000, "count": 12, "bytes": 166_116},
                  {"event": "nodeIsLeader", "at": at(1.1), "slot": 900},
                  {"event": "mempoolSynced", "at": at(1.2), "count": 4, "bytes": 55_000, "dropped": 8},
                  {"event": "mempoolAdded", "at": at(1.25), "tx": "b", "size": 14_000, "count": 12, "bytes": 166_116},
                  {"event": "forged", "at": at(1.3), "slot": 900, "hash": "s", "txs": ["a"] * 4}]
        self.assertEqual(self.scarab(events), 55_000)

    def test_raw_removal_cannot_witness_measured_overflow_and_a_new_total_restores_it(self):
        events = [{"event": "mempoolAdded", "tx": "a", "size": 10, "bytes": 1013},
                  {"event": "mempoolAdopted", "tx": "a"},
                  {"event": "forgePrepared", "slot": 900}, {"event": "forged", "slot": 900},
                  {"event": "mempoolSynced", "bytes": 1000},
                  {"event": "forgePrepared", "slot": 901}, {"event": "forged", "slot": 901},
                  {"event": "mempoolAdded", "tx": "b", "size": 10, "bytes": 1013},
                  {"event": "forgePrepared", "slot": 902}, {"event": "forged", "slot": 902}]
        forged = lr.scarab_log(scarab_events(events), prepared_forging=True)["forged"]
        self.assertEqual([f["mempoolBytes"] for f in forged], [None, 1000, 1013])
        self.assertEqual([lr.overflowed(f, 1000, reference=False) for f in forged], [False, False, True])

    def test_w49_scarab_requires_full_preparation_and_samples_the_pool_at_its_mode_trace(self):
        for kind, mode in lr.SCARAB_FORGE_MODES.items():
            events = [{"event": "mempoolSynced", "at": at(1.0), "bytes": CAPACITY + 1},
                      {"event": kind, "at": at(1.1), "slot": 900},
                      {"event": "mempoolSynced", "at": at(1.2), "bytes": 0},
                      {"event": "forged", "at": at(1.3), "slot": 900}]
            seen = lr.scarab_log(scarab_events(events), prepared_forging=True)["forged"][0]
            self.assertEqual((seen["mempoolBytes"], seen["mode"]), (CAPACITY + 1, mode))
            self.assertEqual(lr.overflowed(seen, CAPACITY, reference=False), mode == "prepared")
            untraced = lr.scarab_log(scarab_events([events[0], events[-1]]), prepared_forging=True)["forged"][0]
            self.assertFalse(lr.overflowed(untraced, CAPACITY, reference=False))

    def test_a_reference_mempool_after_its_prepared_trace_is_not_read(self):
        def forge(before, after):
            lines = [mempool(before, 1.0), ref_line("TraceForgePrepared", 1.1, slot=900, txs=6), mempool(after, 1.2),
                     ref_line("TraceForgedBlock", 1.3, slot=900, block="rb")]
            return lr.reference_log(ref_text(lines), False)["forged"][0]
        self.assertEqual(forge(150_000, 60_000)["mempoolBytes"], 150_000)
        self.assertEqual(forge(60_000, 150_000)["mempoolBytes"], 60_000)
        self.assertFalse(lr.overflowed(forge(60_000, 150_000), CAPACITY, reference=True))

    def test_an_rc_2026w50_certifying_block_is_a_forge_of_its_own(self):
        # its `TraceForgedBlock` is read beside the certificate it renders (`leios_traces.translate`)
        def w50(ns, **fields):
            return json.dumps({"at": auto_time(), "ns": ns, "data": fields, "sev": "Info"})
        lines = [mempool(60_000), ref_line("TraceForgePrepared", slot=880, txs=0),
                 w50(leios_traces.CERTIFYING, kind="TraceCertifying", slot=860, endorserBlock="e1"),
                 w50(leios_traces.FORGED_BLOCK, kind="TraceForgedBlock", slot=880, block="rb880",
                     certifiedEndorserBlock="e1"),
                 ref_line("TraceForgePrepared", slot=900, txs=6),
                 w50(leios_traces.FORGED_BLOCK, kind="TraceForgedBlock", slot=900, block="rb900")]
        self.assertEqual([f["block"] for f in lr.reference_log(ref_text(lines), True)["forged"]], ["rb880", "rb900"])

    def test_an_rc_2026w50_or_w51_forge_is_judged_by_its_selection(self):
        def forge(partial, start="TraceStartForgePrepared", select=True):
            # what arrives during the preparation may have missed the selection
            lines = [mempool(150_000, 1.0), ref_line("TraceStartPreparing", 1.05, slot=900), mempool(160_000, 1.07)]
            lines += [ref_line("TracePreparedTxs", 1.1, slot=900, rankingBlockTxs=6, endorserBlockTxs=0,
                               partial=partial)] if select else []
            # what arrives after the selection is not in the block
            lines += [mempool(200_000, 1.2), ref_line(start, 1.3, slot=900),
                      ref_line("TraceForgedBlock", 1.4, slot=900, block="rb")]
            seen = lr.reference_log(ref_text(lines), True)
            self.assertEqual(lr.log_problems(seen["usability"]), [])
            return seen["forged"][0]
        whole = forge(False)
        self.assertEqual((whole["mode"], whole["mempoolBytes"]), ("prepared", 150_000))
        self.assertTrue(lr.overflowed(whole, CAPACITY, reference=True))
        for other in (forge(True), forge(False, start="TraceStartForgeUnprepared", select=False),
                      forge(False, select=False)):
            self.assertFalse(lr.overflowed(other, CAPACITY, reference=True), other)

    def test_a_preparation_that_may_have_taken_less_witnesses_no_overflow(self):
        def forge(*between, end=True):
            lines = [mempool(150_000, 1.0), ref_line("TraceStartPreparing", 1.1, slot=900), *between]
            lines += [ref_line("TracePreparedTxs", 1.5, slot=900, partial=False)] if end else []
            lines += [ref_line("TraceStartForgePrepared", 1.6, slot=900),
                      ref_line("TraceForgedBlock", 1.7, slot=900, block="rb")]
            seen = lr.reference_log(ref_text(lines), True)
            self.assertEqual(lr.log_problems(seen["usability"]), [])
            return seen["forged"][0]
        self.assertTrue(lr.overflowed(forge(), CAPACITY, reference=True))
        dip = forge(mempool(60_000, 1.2), mempool(150_000, 1.3))
        self.assertEqual(dip["mempoolBytes"], 60_000)
        cut = forge(ref_line("TraceEndorserBlockCutShort", 1.2, slot=880, endorserBlock="e1"))
        self.assertEqual(cut["mode"], "partial")
        # a second preparation of the slot whose end the log lacks: the first says nothing of the block
        again = forge(ref_line("TracePreparedTxs", 1.2, slot=900, partial=False),
                      ref_line("TraceStartPreparing", 1.3, slot=900), end=False)
        self.assertIsNone(again["mode"])
        # another slot's preparation lies between the start and the end
        other = forge(ref_line("TraceStartPreparing", 1.2, slot=899))
        self.assertIsNone(other["mode"])
        untimed = json.dumps({"ns": "Forge.Loop.EndorserBlockCutShort",
                              "data": {"kind": "TraceEndorserBlockCutShort", "slot": 880, "endorserBlock": "e1"}})
        self.assertTrue(lr.log_problems(lr.reference_log(ref_text([untimed]), True)["usability"]))
        for f in (dip, cut, again, other):
            self.assertFalse(lr.overflowed(f, CAPACITY, reference=True), f)

    def test_a_reference_mempool_line_written_after_its_prepared_trace_but_timed_before_it_counts(self):
        lines = [mempool(60_000, 1.0), ref_line("TraceForgePrepared", 1.2, slot=900, txs=6),
                 mempool(150_000, 1.1), ref_line("TraceForgedBlock", 1.3, slot=900, block="rb")]
        self.assertEqual(lr.reference_log(ref_text(lines), False)["forged"][0]["mempoolBytes"], 150_000)

    def test_times_with_micro_and_nanoseconds_compare(self):
        self.assertLess(lr.event_time("2026-12-05T19:45:17.156348Z"), lr.event_time("2026-12-05T19:45:17.1563481Z"))
        self.assertLess(lr.event_time("2026-12-05T19:45:17.9Z"), lr.event_time("2026-12-05T19:45:18Z"))
        self.assertIsNone(lr.event_time("t"))


class RejudgeTest(unittest.TestCase):
    def test_the_enabled_controller_needs_a_quorate_scale_from_every_producer(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            setting = {"adaptiveEndorsements": {"Enabled": True}}
            reference = [ref_line("LeiosAdaptiveEb", ebSlot=3400, ebCapacityScale=1.0)]
            def sample(slot, scale):
                return {"event": "leiosAdaptiveEb", "ebSlot": slot, "ebCapacityScale": scale}
            write_run(root, setting, scarab_extra=[sample(1700, 0.8), sample(3400, True)], reference_extra=reference)
            _, verdict = rejudged(root)
            self.assertEqual(verdict["verdict"], "incomplete", verdict)
            self.assertEqual(verdict["incomplete"], [
                "scarab has no measured adaptive EB capacity scale in the quorate window"])
            write_run(root, setting, scarab_extra=[sample(3400, 1.0)], reference_extra=reference)
            self.assertEqual(rejudged(root)[1]["verdict"], "passed")

    def test_rejudge_uses_the_recorded_node_revision(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            write_run(root, {"nodeRevision": EARLIER_NODE})
            self.assertEqual(rejudged(root)[1]["verdict"], "passed")
            write_run(root, {"nodeRevision": dijkstra.LEIOS_NODE_REVISION})
            verdict = rejudged(root)[1]
            self.assertEqual(verdict["verdict"], "failed")
            self.assertTrue(any("while no quorum was possible" in p for p in verdict["problems"]))
            for unknown in (None, "other-build"):
                write_run(root, {"nodeRevision": unknown})
                with self.assertRaisesRegex(SystemExit, "INCOMPLETE: unknown committee seating order"):
                    lr.rejudge(SimpleNamespace(rejudge=str(root)))

    def test_a_run_kept_before_it_recorded_its_revision_is_judged_by_its_image(self):
        # the rc-2026w49 image as re-cut on 2026-12-04, which reports EARLIER_NODE (`leios_traces.IMAGE_REVISIONS`)
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            write_run(root)
            recorded = rejudged(root)
            summary = json.loads((root / "regimes.json").read_text())
            del summary["nodeRevision"]
            image = "ghcr.io/input-output-hk/ouroboros-leios/cardano-node-testnet@sha256:" \
                    "eb2296ddbfad5a59ab7dff9c288bfc88ef2c6021b93e119dba181ee0eb32ff3f"
            (root / "regimes.json").write_text(json.dumps({**summary, "image": image}))
            self.assertEqual(rejudged(root), recorded)
            self.assertEqual(recorded[1]["verdict"], "passed")
            (root / "regimes.json").write_text(json.dumps({**summary, "image": "x@sha256:" + "0" * 64}))
            with self.assertRaisesRegex(SystemExit, "INCOMPLETE"):
                lr.rejudge(SimpleNamespace(rejudge=str(root)))

    def test_a_run_with_the_controller_disabled_needs_no_adaptive_samples(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            write_run(root, {"adaptiveEndorsements": {"Enabled": False}})
            self.assertEqual(rejudged(root)[1]["verdict"], "passed")

    def test_a_finished_runs_files_are_judged_again(self):
        cluster = {"pools": 3, "forger": 2, "epochLength": EPOCH, "dijkstraEpoch": 1, "threshold": "3/4",
                   "rbCapacityBytes": CAPACITY}
        waves = {"early": {"pools": [2], "txid": "e", "slot": 830, "epoch": 1},
                 "late": {"pools": [1, 3], "txid": "l", "slot": 1650, "epoch": 2}}
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            (root / "regimes.json").write_text(json.dumps({"nodeRevision": EARLIER_NODE, "waves": waves, "cluster": cluster,
                                                           "chain": {"announcing": SCARAB_ON_CHAIN}}))
            for n in (1, 3):
                (root / f"node{n}.log").write_text(ref_text(reference_forge(1700 + n, 150_000)
                                                            + reference_forge(3300 + n, 150_000, eb=f"r{n}")
                                                            + took_in("s4", "s3400")))
            (root / "follower.jsonl").write_text("".join(json.dumps(e) + "\n" for e in scarab_events(
                scarab_forge(2500, 150_000) + scarab_forge(3400, 150_000, eb="s4"))))
            verdict, regimes, _ = lr.judge_run(root, waves, cluster, SCARAB_ON_CHAIN, seating_delay=EARLIER_DELAY,
                                                  translating=False)
            self.assertEqual(verdict["verdict"], "passed", verdict)
            self.assertEqual(verdict["noQuorum"]["epochs"], [2, 3])
            (root / "node3.log").write_text("")
            with self.assertRaises(SystemExit) as raised, contextlib.redirect_stdout(io.StringIO()):
                lr.rejudge(SimpleNamespace(rejudge=str(root)))
            self.assertIn("INCOMPLETE", str(raised.exception))


RUN_CLUSTER = {"pools": 3, "forger": 2, "epochLength": EPOCH, "dijkstraEpoch": 1, "threshold": "3/4",
               "rbCapacityBytes": CAPACITY}
RUN_WAVES = {"early": {"pools": [2], "txid": "e", "slot": 830, "epoch": 1},
             "late": {"pools": [1, 3], "txid": "l", "slot": 1650, "epoch": 2}}


def write_run(root, summary=None, scarab_extra=(), reference_extra=()):
    """A finished run's files in `root` that pass: reference nodes 1 and 3, Scarab as pool 2, `summary` added to its
    `regimes.json`, `scarab_extra` and `reference_extra` events added to the respective logs."""
    (root / "regimes.json").write_text(json.dumps({"nodeRevision": EARLIER_NODE, "waves": RUN_WAVES, "cluster": RUN_CLUSTER,
                                                   "chain": {"announcing": SCARAB_ON_CHAIN}, **(summary or {})}))
    for n in (1, 3):
        (root / f"node{n}.log").write_text(ref_text(reference_forge(1700 + n, 150_000)
                                                    + reference_forge(3300 + n, 150_000, eb=f"r{n}")
                                                    + took_in("s4", "s3400") + list(reference_extra)))
    (root / "follower.jsonl").write_text("".join(json.dumps(e) + "\n" for e in scarab_events(
        scarab_forge(2500, 150_000) + scarab_forge(3400, 150_000, eb="s4") + list(scarab_extra))))


def rejudged(root):
    """`--rejudge` of `root`: (its exit message or None, the verdict it printed)."""
    out = io.StringIO()
    try:
        with contextlib.redirect_stdout(out):
            lr.rejudge(SimpleNamespace(rejudge=str(root)))
        message = None
    except SystemExit as exit_:
        message = str(exit_)
    return message, json.loads(out.getvalue())["verdict"]


class FieldTest(unittest.TestCase):
    """A record the verdict reads must hold every field it reads, its time among them (#1667 second review)."""

    def test_an_announcement_without_its_slot_makes_its_producers_log_incomplete(self):
        node3 = ref_text(reference_forge(1800, 150_000) + [ref_line("LeiosBlockAnnounced", ebHash="ee", rbHash="rr")])
        verdict = UsabilityTest().verdict(node3)
        self.assertEqual(verdict["verdict"], "incomplete")
        self.assertTrue(any("reference node 3" in i and "LeiosBlockAnnounced: ebSlot" in i
                            for i in verdict["incomplete"]), verdict["incomplete"])

    def test_a_scarab_forge_without_a_time_never_overflows(self):
        # slot 1682 of the pre-fix run with the times of its leader and forge lines removed
        events = [{"event": "mempoolAdded", "at": at(1.0), "tx": "a", "size": 14_000, "count": 5, "bytes": 69_215},
                  {"event": "mempoolAdded", "at": at(1.3), "tx": "b", "size": 14_000, "count": 12, "bytes": 166_116},
                  {"event": "nodeIsLeader", "at": None, "slot": 1682},
                  {"event": "forged", "at": None, "slot": 1682, "hash": "s", "txs": ["a"] * 5}]
        seen = lr.scarab_log(scarab_events(events))
        self.assertFalse(any(lr.overflowed(f, CAPACITY, reference=False) for f in seen["forged"]))
        self.assertIn("2 records lacking a field the verdict reads (nodeIsLeader: at; forged: at)",
                      lr.log_problems(seen["usability"]))

    def test_a_reference_forge_traced_without_a_time_never_overflows(self):
        lines = [mempool(150_000, 1.0), json.dumps({"at": "t", "data": {"kind": "TraceForgePrepared", "slot": 900}}),
                 ref_line("TraceForgedBlock", 1.3, slot=900, block="rb")]
        seen = lr.reference_log(ref_text(lines), False)
        self.assertFalse(lr.overflowed(seen["forged"][0], CAPACITY, reference=True))
        self.assertTrue(any("TraceForgePrepared: at" in p for p in lr.log_problems(seen["usability"])))


class AbsenceTest(unittest.TestCase):
    """A side's announcing nothing is a failure only when every log of that side is whole (#1667 second review)."""

    def test_no_quorate_announcement_in_a_cut_reference_log_is_incomplete_not_a_failure(self):
        # the reference node's overflowing quorate forge is in its log, which ends before its announcement could
        cut = ref_text(reference_forge(1700, 150_000) + reference_forge(3300, 150_000), end=False)
        producers = {"reference node 1": lr.reference_log(cut, False),
                     lr.SCARAB: lr.scarab_log(scarab_events(scarab_forge(2500, 150_000)
                                                            + scarab_forge(3400, 150_000, eb="s4")))}
        verdict = lr.judge(producers, REGIMES, EPOCH, CAPACITY, expected=["reference node 1", lr.SCARAB])
        self.assertEqual(verdict["verdict"], "incomplete", verdict["problems"])
        self.assertTrue(any("cannot be read whole" in i for i in verdict["incomplete"]))

    def test_no_quorate_announcement_in_a_cut_scarab_log_is_incomplete_not_a_failure(self):
        producers = {"reference node 1": lr.reference_log(ref_text(reference_forge(1700, 150_000)
                                                                   + reference_forge(3300, 150_000, eb="r4")), False),
                     lr.SCARAB: lr.scarab_log(scarab_events(scarab_forge(2500, 150_000) + scarab_forge(3400, 150_000),
                                                            end=False))}
        verdict = lr.judge(producers, REGIMES, EPOCH, CAPACITY, expected=["reference node 1", lr.SCARAB])
        self.assertEqual(verdict["verdict"], "incomplete", verdict["problems"])

    def test_with_every_log_whole_no_quorate_announcement_still_fails(self):
        producers = {"reference node 1": lr.reference_log(ref_text(reference_forge(1700, 150_000)
                                                                   + reference_forge(3300, 150_000)), False),
                     lr.SCARAB: lr.scarab_log(scarab_events(scarab_forge(2500, 150_000)
                                                            + scarab_forge(3400, 150_000, eb="s4")))}
        verdict = lr.judge(producers, REGIMES, EPOCH, CAPACITY, expected=["reference node 1", lr.SCARAB])
        self.assertEqual(verdict["verdict"], "failed")


class ReadErrorTest(unittest.TestCase):
    """A log that is there and cannot be read is incomplete evidence, not a crash (#1667 second review)."""

    def test_a_reference_log_that_raises_on_reading_is_incomplete(self):
        real = pathlib.Path.read_text

        def refusing(path, *args, **kwargs):
            if path.name == "node3.log":
                raise PermissionError(13, "Permission denied", str(path))
            return real(path, *args, **kwargs)
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            write_run(root)
            with unittest.mock.patch.object(pathlib.Path, "read_text", refusing):
                verdict, _, _ = lr.judge_run(root, RUN_WAVES, RUN_CLUSTER, None, seating_delay=EARLIER_DELAY,
                                             translating=False)
        self.assertEqual(verdict["verdict"], "incomplete")
        self.assertTrue(any("reference node 3" in i and "unreadable (PermissionError)" in i
                            for i in verdict["incomplete"]), verdict["incomplete"])

    def test_a_scarab_log_that_raises_on_reading_is_incomplete(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            write_run(root)
            with unittest.mock.patch.object(lr, "read_final_log", side_effect=PermissionError(13, "denied")):
                verdict, _, _ = lr.judge_run(root, RUN_WAVES, RUN_CLUSTER, None, seating_delay=EARLIER_DELAY,
                                             translating=False)
        self.assertEqual(verdict["verdict"], "incomplete")
        self.assertTrue(any("scarab" in i and "unreadable" in i for i in verdict["incomplete"]))


class ObservedFailureTest(unittest.TestCase):
    """A failure the live run saw stays a failure when its files are judged again (#1667 second review)."""

    def test_a_kept_run_passes_again(self):
        with tempfile.TemporaryDirectory() as directory:
            write_run(pathlib.Path(directory), {"observedFailures": [], "scarabStopped": 143})
            self.assertEqual(rejudged(pathlib.Path(directory)), (None, unittest.mock.ANY))

    def test_a_recorded_live_failure_is_kept(self):
        for summary in ({"observedFailures": ["Scarab failed: the follower logged slf4j"]},
                        {"verdict": {"problems": ["Scarab failed: the follower ended with 1"]}, "scarabStopped": 143},
                        {"scarabStopped": 1}):
            with tempfile.TemporaryDirectory() as directory:
                write_run(pathlib.Path(directory), summary)
                message, verdict = rejudged(pathlib.Path(directory))
            self.assertEqual(verdict["verdict"], "failed", summary)
            self.assertIn("failed", message)

    def test_an_error_line_in_scarabs_log_fails_without_a_recorded_failure(self):
        error = {"event": "slf4j", "at": at(5000), "logger": "x", "level": "Error", "message": "boom"}
        with tempfile.TemporaryDirectory() as directory:
            write_run(pathlib.Path(directory), scarab_extra=[error])
            _, verdict = rejudged(pathlib.Path(directory))
        self.assertEqual(verdict["verdict"], "failed")
        self.assertTrue(any("logged a line at an error severity" in p for p in verdict["problems"]))


class DiffusionTest(unittest.TestCase):
    """Once quorate, the reference nodes take in, vote on and certify Scarab's endorser blocks (#1678): an EB Scarab
    never offers is never fetched. A silence counts only where the logs are whole and the chain witnessed the EB."""
    EXPECTED = ["reference node 1", "reference node 3", lr.SCARAB]

    def verdict(self, node1, node3, chain=SCARAB_ON_CHAIN, scarab_end=True):
        def text(lines):
            return lines if lines is None or isinstance(lines, str) else ref_text(
                reference_forge(1700, 150_000) + reference_forge(3300, 150_000, eb="r4") + lines)
        producers = {"reference node 1": lr.reference_log(text(node1), False),
                     "reference node 3": lr.reference_log(text(node3), False),
                     lr.SCARAB: lr.scarab_log(scarab_events(scarab_forge(2500, 150_000)
                                                            + scarab_forge(3400, 150_000, eb="s4"), end=scarab_end))}
        return lr.judge(producers, REGIMES, EPOCH, CAPACITY, chain=chain, expected=self.EXPECTED)

    def test_every_reference_node_taking_in_scarabs_eb_and_one_certifying_it_passes(self):
        verdict = self.verdict(took_in("s4", "s3400"), took_in("s4", "s3400", certified=False))
        self.assertEqual(verdict["verdict"], "passed", verdict)
        self.assertEqual(verdict["scarabEbs"], [{"ebHash": "s4", "slot": 3400,
                                                 "acquired": ["reference node 1", "reference node 3"],
                                                 "txsAcquired": ["reference node 1", "reference node 3"],
                                                 "voted": ["reference node 1", "reference node 3"],
                                                 "certified": ["reference node 1"]}])

    def test_a_reference_node_that_never_acquired_scarabs_eb_fails_the_run(self):
        # the rc-2026w47 offer lead suppressed every offer: no reference node fetched the body or the closure
        for node3, what in ((took_in("s4", "s3400", body=False), "body"),
                            (took_in("s4", "s3400", closure=False), "closure")):
            verdict = self.verdict(took_in("s4", "s3400"), node3)
            self.assertEqual(verdict["verdict"], "failed", what)
            self.assertTrue(any(f"reference node 3 never acquired the {what} of Scarab's endorser block s4" in p
                                for p in verdict["problems"]), verdict["problems"])
        verdict = self.verdict([], [])
        self.assertEqual(verdict["verdict"], "failed")
        self.assertTrue(any("no reference node certified" in p for p in verdict["problems"]), verdict["problems"])

    def test_no_certificate_for_any_of_scarabs_ebs_fails_the_run(self):
        verdict = self.verdict(took_in("s4", "s3400", certified=False), took_in("s4", "s3400", certified=False))
        self.assertEqual(verdict["verdict"], "failed")
        self.assertTrue(any("no reference node certified any of Scarab's 1 endorser blocks" in p
                            for p in verdict["problems"]), verdict["problems"])

    def test_a_silence_in_a_log_not_whole_is_incomplete_not_a_failure(self):
        cut = ref_text(reference_forge(1700, 150_000) + reference_forge(3300, 150_000, eb="r4"), end=False)
        for node3, reason in ((cut, "no end record"), (cut + took_in("s4", "s3400")[0][:40], "cut short"),
                              ("", "empty"), (None, "missing"),
                              (ref_text(reference_forge(3300, 150_000, eb="r4")
                                        + [ref_line("LeiosBlockAcquired", ebSlot=0)]), "LeiosBlockAcquired: ebHash")):
            verdict = self.verdict(took_in("s4", "s3400"), node3)
            self.assertEqual(verdict["verdict"], "incomplete", (reason, verdict["problems"]))
            self.assertTrue(any("reference node 3" in i and "cannot show it whole" in i for i in verdict["incomplete"]),
                            (reason, verdict["incomplete"]))
        # no certificate where a log is not whole: the certificate may be in what is missing
        verdict = self.verdict(took_in("s4", "s3400", certified=False), None)
        self.assertEqual(verdict["verdict"], "incomplete")
        self.assertTrue(any("no reference node certified" in i for i in verdict["incomplete"]))

    def test_without_the_chain_witnessing_scarabs_eb_the_window_shows_nothing(self):
        for chain, reason in ((None, "no chain witness"), ([], "is on node 1's immutable chain"),
                              ([{"slot": 3300, "announces": "r4"}], "is on node 1's immutable chain")):
            verdict = self.verdict([], [], chain=chain)
            self.assertEqual(verdict["verdict"], "incomplete", (chain, verdict["problems"]))
            self.assertTrue(any(reason in i for i in verdict["incomplete"]), verdict["incomplete"])

    def test_the_lines_count_in_any_order_and_an_eb_announced_without_a_quorum_is_not_judged_here(self):
        late_first = [ref_line("LeiosCertified", 0.0, ebSlot=3400, rbHash="s3400"),
                      ref_line("LeiosBlockTxsAcquired", 0.1, ebSlot=3400, ebHash="s4"),
                      ref_line("LeiosBlockAcquired", 0.2, ebSlot=3400, ebHash="s4")]
        verdict = self.verdict(late_first, took_in("s4", "s3400"))
        self.assertEqual(verdict["verdict"], "passed", verdict)
        self.assertEqual([e["ebHash"] for e in verdict["scarabEbs"]], ["s4"])

    def test_another_block_announcing_the_same_eb_does_not_stand_for_scarabs(self):
        # #1685's review: another producer's block at slot 3300 announces an EB of the same hash; the chain holds it,
        # not Scarab's announcing block, and the reference nodes acquired that point, not Scarab's
        other = [{"slot": 3300, "hash": "r3300", "announces": "s4"}]
        theirs = took_in("s4", "r3300", slot=3300)
        verdict = self.verdict(theirs, theirs, chain=other)
        self.assertEqual(verdict["verdict"], "incomplete", verdict["problems"])
        self.assertTrue(any("is on node 1's immutable chain" in i for i in verdict["incomplete"]))
        verdict = self.verdict(theirs, theirs, chain=other + SCARAB_ON_CHAIN)
        self.assertEqual(verdict["verdict"], "failed")
        self.assertTrue(any("reference node 1 never acquired the body of Scarab's endorser block s4" in p
                            for p in verdict["problems"]), verdict["problems"])
        self.assertEqual(verdict["scarabEbs"][0]["acquired"], [])

    def test_the_offer_lead_is_written_only_when_given(self):
        with unittest.mock.patch.object(sys, "argv", ["devnet.py", "leios-regimes", "--rejudge", "/nowhere"]), \
                unittest.mock.patch.object(cli, "run") as run:
            cli.main()
        self.assertIsNone(run.call_args.args[0].min_offer_lead)


class ChainTest(unittest.TestCase):
    def test_a_registration_is_placed_at_the_slot_of_its_block(self):
        chain = [{"slot": 830, "txIds": ["a"]}, {"slot": 1650, "txIds": ["b", "c"]}]
        self.assertEqual(lr.inclusion_slots(chain, ["c", "a", "z"]), {"c": 1650, "a": 830, "z": None})


class CommandTest(unittest.TestCase):
    def test_a_wave_registers_and_is_witnessed_by_its_own_pools_only(self):
        command = lr.wave_tx_command([3, 5], "late", "f#4", "addr")
        self.assertIn("--certificate-file /work/tx/pool3.cert --certificate-file /work/tx/pool5.cert ", command)
        self.assertNotIn("pool4", command)
        self.assertIn("--witness-override 5 ", command)
        self.assertIn("--out-file /work/tx/late.tx", command)

    def test_the_load_is_dealt_into_parallel_parts_and_counted(self):
        self.assertEqual(lr.build_parts(list(range(5)), 2), [[0, 2, 4], [1, 3]])
        self.assertEqual(lr.build_parts([1], 6), [[1]])
        script = lr.parallel_build_script("addr", 10, 2)
        self.assertIn("< /work/leios-load/inputs.0)", script.replace(" ) &", ")"))
        self.assertIn("< /work/leios-load/inputs.1", script)
        self.assertTrue(script.endswith("wait; ls /work/leios-load | grep -c '^t[0-9]*\\.tx$'"))


class CliTest(unittest.TestCase):
    def test_the_command_is_a_run(self):
        self.assertIn("leios-regimes", cli.RUNS)

    def test_the_command_rejudges_a_run_directory(self):
        with unittest.mock.patch.object(sys, "argv", ["devnet.py", "leios-regimes", "--rejudge", "/nowhere"]), \
                unittest.mock.patch.object(cli, "run") as run:
            cli.main()
        self.assertEqual(run.call_args.args[0].rejudge, "/nowhere")


if __name__ == "__main__":
    unittest.main()
