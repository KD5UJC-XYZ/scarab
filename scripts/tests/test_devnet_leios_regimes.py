# SPDX-License-Identifier: Apache-2.0
"""Unit tests for the `leios-regimes` scenario (`devnet/scenarios/leios_regimes.py`, #1664): the registration waves and
the epoch regimes they give, the reading of the reference nodes' and Scarab's logs, what counts as an overflowing
ranking block, and the judge. No Docker.

Run from the repository root:  python3 -m unittest discover -s scripts/tests -v
"""
import json
import pathlib
import sys
import unittest
from fractions import Fraction

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from devnet import cli  # noqa: E402
from devnet.scenarios import leios_regimes as lr  # noqa: E402

THRESHOLD = Fraction(3, 4)
EPOCH = 800
CAPACITY = 89_088


def ref_line(kind, **fields):
    return json.dumps({"at": "t", "ns": "x", "data": {"kind": kind, **fields}, "sev": "Info"})


def mempool(size):
    return ref_line("TraceMempoolAddedTx", mempoolSize={"bytes": size, "numTxs": size // 14_000}, tx={"txid": "ab"})


def reference_forge(slot, size, mode="TraceForgePrepared", eb=None):
    """The lines of one reference forge at `slot` on a mempool of `size` bytes, announcing `eb` if given."""
    lines = [mempool(size), ref_line(mode, slot=slot), ref_line("TraceForgedBlock", slot=slot, block=f"rb{slot}")]
    if eb:
        lines += [ref_line("LeiosBlockForged", slot=slot, hash=eb, numTxs=3),
                  ref_line("LeiosBlockAnnounced", ebSlot=slot, ebHash=eb, rbHash=f"rb{slot}")]
    return lines


def scarab_forge(slot, size, eb=None):
    """Scarab's lines of one forge at `slot` with `size` bytes in its pool, announcing `eb` if given."""
    events = [{"event": "mempoolAdded", "tx": f"t{slot}", "size": 14_000, "count": 1, "bytes": size},
              {"event": "forged", "slot": slot, "epoch": slot // EPOCH, "hash": f"s{slot}", "txs": ["a"] * 6,
               "bodySize": 84_000}]
    if eb:
        events += [{"event": "leiosBlockForged", "slot": slot, "hash": eb, "numTxs": 2},
                   {"event": "leiosBlockAnnounced", "rbHash": f"s{slot}", "ebSlot": slot, "ebHash": eb}]
    return events


# Dijkstra at epoch 1, the early wave (pools 1 and 2) in epoch 1, the late wave in epoch 2: no quorum possible in
# epochs 1 to 3, a quorate committee from epoch 4
REGIMES = lr.epoch_regimes(1, 5, [([1, 2], 1), ([3, 4, 5], 2)], 5, THRESHOLD)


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

    def test_adaptive_endorsements_are_explicit(self):
        self.assertEqual(lr.adaptive_config(True), {"LeiosAdaptiveEndorsements": {"Enabled": True}})
        self.assertEqual(lr.adaptive_config(False), {"LeiosAdaptiveEndorsements": {"Enabled": False}})


class RegimeTest(unittest.TestCase):
    def test_a_wave_is_seated_two_boundaries_after_its_epoch(self):
        self.assertEqual([(r["epoch"], r["keyedPools"], r["keyedShare"], r["quorumPossible"]) for r in REGIMES],
                         [(1, [], "0", False), (2, [], "0", False), (3, [1, 2], "2/5", False),
                          (4, [1, 2, 3, 4, 5], "1", True), (5, [1, 2, 3, 4, 5], "1", True)])

    def test_a_wave_not_included_seats_nothing(self):
        rows = lr.epoch_regimes(1, 4, [([1, 2], 1), ([3, 4, 5], None)], 5, THRESHOLD)
        self.assertFalse(any(r["quorumPossible"] for r in rows))

    def test_a_slot_is_placed_by_its_epoch(self):
        self.assertIsNone(lr.regime_of(799, EPOCH, REGIMES), "Conway is no regime")
        self.assertFalse(lr.regime_of(3 * EPOCH + 799, EPOCH, REGIMES)["quorumPossible"])
        self.assertTrue(lr.regime_of(4 * EPOCH, EPOCH, REGIMES)["quorumPossible"])
        self.assertEqual(lr.regime_of(9 * EPOCH, EPOCH, REGIMES)["epoch"], 9, "past the last row, the last keys")


class LogTest(unittest.TestCase):
    def test_a_reference_forge_reads_its_mempool_its_path_and_its_announcement(self):
        lines = (reference_forge(900, 150_000) + reference_forge(950, 150_000, mode="TraceForgeUnprepared")
                 + reference_forge(3300, 150_000, eb="e1") + ["not json", ref_line("LeiosAdaptiveEb", ebSlot=3300,
                                                                                   ebCapacityScale=0.8)])
        seen = lr.reference_log(lines)
        self.assertEqual([(f["slot"], f["mempoolBytes"], f["mode"]) for f in seen["forged"]],
                         [(900, 150_000, "prepared"), (950, 150_000, "unprepared"), (3300, 150_000, "prepared")])
        self.assertEqual([(a["slot"], a["ebHash"], a["ebTxs"]) for a in seen["announced"]], [(3300, "e1", 3)])
        self.assertEqual([(s["slot"], s["scale"]) for s in seen["adaptive"]], [(3300, 0.8)])

    def test_scarabs_pool_is_rebuilt_from_its_additions_and_removals(self):
        events = [{"event": "mempoolAdded", "tx": "a", "size": 50_000, "count": 1, "bytes": 50_000},
                  {"event": "mempoolAdded", "tx": "b", "size": 50_000, "count": 2, "bytes": 100_000},
                  {"event": "forged", "slot": 900, "hash": "s1", "txs": ["a"], "bodySize": 50_100},
                  {"event": "mempoolAdopted", "tx": "a"},
                  {"event": "forged", "slot": 950, "hash": "s2", "txs": ["b"], "bodySize": 50_100},
                  {"event": "mempoolSynced", "count": 0, "bytes": 0, "dropped": 1},
                  {"event": "forged", "slot": 990, "hash": "s3", "txs": [], "bodySize": 10}]
        self.assertEqual([f["mempoolBytes"] for f in lr.scarab_log(events)["forged"]], [100_000, 50_000, 0])

    def test_scarabs_announcement_carries_its_eb(self):
        seen = lr.scarab_log(scarab_forge(900, 150_000, eb="e9"))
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
                     + reference_forge(3300, 150_000, eb=reference_quorate_eb))
        scarab = scarab_forge(2500, no_quorum_size, eb=scarab_no_quorum_eb) + scarab_forge(3400, 150_000,
                                                                                         eb=scarab_quorate_eb)
        return {"reference node 1": lr.reference_log(reference), lr.SCARAB: lr.scarab_log(scarab)}

    def test_no_announcement_without_a_quorum_and_both_sides_once_quorate_pass(self):
        verdict = lr.judge(self.producers(), REGIMES, EPOCH, CAPACITY, chain=[{"slot": 3300, "announces": "r4"}])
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
        verdict = lr.judge(self.producers(no_quorum_size=CAPACITY), REGIMES, EPOCH, CAPACITY)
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
        summary = lr.adaptive_summary({"reference node 1": lr.reference_log(lines)}, REGIMES, EPOCH)
        self.assertEqual(summary["reference node 1"]["noQuorum"]["leastScale"], 0.64)
        self.assertEqual(summary["reference node 1"]["quorate"]["samples"], 1)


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


if __name__ == "__main__":
    unittest.main()
