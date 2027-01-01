# SPDX-License-Identifier: Apache-2.0
"""Unit tests for the pure parts of the db-analyser oracle (no Docker, stdlib unittest).

Run from the repository root:  python3 -m unittest discover -s scripts/tests -v
"""
import dataclasses
import hashlib
import pathlib
import re
import json
import shutil
import struct
import sys
import subprocess
import tempfile
import unittest
import unittest.mock
import zlib
from fractions import Fraction

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from oracle import analyse, compare, digest, ledger, mempack, reference  # noqa: E402


class EpochStartTest(unittest.TestCase):
    def test_uniform_epochs_without_byron(self):
        # Preview: no Byron epoch, 86,400 slots each
        self.assertEqual([reference.epoch_start(e, 86400) for e in (0, 1, 1451)], [0, 86400, 125366400])

    def test_epochs_after_a_byron_prefix(self):
        # preprod: four Byron epochs of 21,600 slots, Shelley from slot 86,400
        starts = [reference.epoch_start(e, 432000, 4, 21600) for e in (0, 3, 4, 5)]
        self.assertEqual(starts, [0, 64800, 86400, 518400])
        # mainnet: Shelley from epoch 208, slot 4,492,800
        self.assertEqual(reference.epoch_start(208, 432000, 208, 21600), 4492800)
        self.assertEqual(reference.epoch_start(209, 432000, 208, 21600), 4924800)

class DigestTest(unittest.TestCase):
    ENTRIES = [("keyHash-aa", {"b": 1, "a": [1, "z", None, True], "c": {"y": "é\"q", "x": 0}}),
               ("txid#0", "abc"), ("zz", 12345678901234567890)]

    def test_canonical_text(self):
        self.assertEqual(digest.canon(self.ENTRIES[0][1]), '{"a":[1,"z",null,true],"b":1,"c":{"x":0,"y":"é\\"q"}}')

    def test_vector_shared_with_the_scala_suite(self):
        # node/src/test/scala/xyz/kd5ujc/scarab/node/StateDumpSuite.scala asserts the same digest
        d = digest.digest_of(self.ENTRIES)
        self.assertEqual(d["count"], 3)
        self.assertEqual(d["digest"], "a5b1f3f957573bb07fd0d8397839851cbc5245c80cac5d46ca04e58e0dda1cad")
        self.assertEqual([i for i, b in enumerate(d["buckets"]) if not b.startswith("0:")], [0, 9, 10])
        self.assertEqual(d["buckets"][0], "1:3d307e8b04b3a97dc95e798cf0204230ddaf8425115050259ce1801807418247")

    def test_order_does_not_matter(self):
        self.assertEqual(digest.digest_of(self.ENTRIES), digest.digest_of(reversed(self.ENTRIES)))

    def test_reduce_threshold(self):
        small = {f"k{i}": i for i in range(digest.THRESHOLD)}
        big = {f"k{i}": i for i in range(digest.THRESHOLD + 1)}
        out = digest.reduce({"small": small, "big": big, "list": [big]})
        self.assertEqual(out["small"], small)
        self.assertEqual(out["big"]["count"], digest.THRESHOLD + 1)
        self.assertEqual(out["list"][0]["count"], digest.THRESHOLD + 1)


class MemPackTest(unittest.TestCase):
    def test_varlen_is_most_significant_group_first(self):
        self.assertEqual(mempack.Reader(bytes.fromhex("82b19640")).varlen(), 5_000_000)
        self.assertEqual(mempack.Reader(bytes([0x7f])).varlen(), 127)
        self.assertEqual(mempack.Reader(bytes([0x81, 0x00])).varlen(), 128)

    def test_alonzo_ada_only_output_with_a_compact_base_address(self):
        value = bytes.fromhex("0201ba149e2e2379097e65f0c03f2733d3103151e7f100d36dfdb01a0b22b33943c9f08e804f40ea4f06"
                              "3de3afc98d3ea5864f7acbab01000000e578e8130096deb183e98000")
        out = mempack.tx_out(4, value)
        self.assertEqual(out["lovelace"], 100000000000000)
        self.assertEqual(out["address"], "004f808ef0c94339b3c9afe33d064fea40abcb7a4f86a53e8d13e878e5"
                                         "ba149e2e2379097e65f0c03f2733d3103151e7f100d36dfdb01a0b22")

    def test_conway_output_with_an_inline_datum_has_no_datum_tag(self):
        value = bytes.fromhex("0439002303edceebc0fdc68bebade2d158af4eb5af0f397975f94e372256dee7cf166ce689d6ca8546027c"
                              "511462c695a769ecf74128a163c900e40082b196400a82182a46696e6c696e65")
        out = mempack.tx_out(6, value)
        self.assertEqual(out["lovelace"], 5_000_000)
        self.assertEqual(out["inlineDatum"], "82182a46696e6c696e65")

    def test_multi_asset_value(self):
        # two assets with the same policy; names "ab" and "" (the empty name points past the end)
        policy = bytes(range(28))
        names = b"ab"
        header = 8 * 2 + 2 * 2 + 2 * 2
        pid_at = header
        name_at = pid_at + 28
        rep = struct.pack("<2Q2H2H", 7, 9, pid_at, pid_at, name_at, name_at + len(names)) + policy + names
        addr = bytes([0x61]) + bytes(28)
        value = bytes([0]) + bytes([len(addr)]) + addr + bytes([1, 5, 2, len(rep)]) + rep
        out = mempack.tx_out(5, value)
        self.assertEqual(out["lovelace"], 5)
        self.assertEqual(out["assets"], {policy.hex(): {b"ab".hex(): 7, "": 9}})

    def packed(self, rep):
        """The assets of a Conway output of 12.0.0 whose multi-asset is `rep`."""
        addr = bytes([0x61]) + bytes(28)
        value = bytes([0, len(addr)]) + addr + bytes([1, 5, len(rep)]) + rep
        return mempack.tx_out(6, value, packed=True)["assets"]

    def test_packed_multi_asset_value(self):
        high, low = b"\x02" * 28, b"\x01" * 28
        rep = (bytes([2]) + high + bytes([2, 2 << 2 | 1, 0x34, 0x12]) + b"ab" + bytes([0, 7])
               + low + bytes([2, 1 << 2 | 3]) + (2**64 - 1).to_bytes(8, "little") + b"b"
               + bytes([1 << 2 | 2]) + (65536).to_bytes(4, "little") + b"a")
        self.assertEqual(self.packed(rep), {high.hex(): {b"ab".hex(): 0x1234, "": 7},
                                            low.hex(): {b"b".hex(): 2**64 - 1, b"a".hex(): 65536}})

    def test_a_packed_multi_asset_the_reference_does_not_write_is_refused(self):
        policy = b"\x01" * 28
        one = bytes([1]) + policy + bytes([1, 0, 7])
        self.assertEqual(self.packed(one), {policy.hex(): {"": 7}})
        for name, rep, why in (("no policy", bytes([0]), "no entries"),
                               ("no asset", bytes([1]) + policy + bytes([0]), "no entries"),
                               ("a policy twice", bytes([2]) + one[1:] * 2, "descending"),
                               ("names that ascend", bytes([1]) + policy + bytes([2, 0, 7, 1 << 2, 7]) + b"a", "descending"),
                               ("a quantity of zero", one[:-1] + bytes([0]), "zero"),
                               ("bytes after it", one + bytes([0]), "bytes after"),
                               ("bytes missing", one[:-1], "ended early")):
            with self.subTest(name), self.assertRaisesRegex(ValueError, why):
                self.packed(rep)

    def test_dijkstra_has_a_fourth_plutus_version(self):
        addr = bytes([0x61]) + bytes(28)
        value = bytes([5, len(addr)]) + addr + bytes([0, 9, 0, 1, 3, 1, 0x42])
        self.assertEqual(mempack.tx_out(7, value, packed=True)["scriptRef"], mempack.blake2b224(bytes([4, 0x42])))
        with self.assertRaisesRegex(ValueError, "PlutusScript tag"):
            mempack.tx_out(6, value, packed=True)

    def test_reference_script_hash_uses_the_language_prefix(self):
        addr = bytes([0x61]) + bytes(28)
        # AlonzoScript tag 1 (Plutus), PlutusV2 (tag 1), five bytes
        script = bytes([1]) + bytes([1]) + bytes([5]) + b"\x01\x02\x03\x04\x05"
        value = bytes([5, len(addr)]) + addr + bytes([0, 9]) + bytes([0]) + script
        out = mempack.tx_out(5, value)
        self.assertEqual(out["scriptRef"], mempack.blake2b224(bytes([2]) + b"\x01\x02\x03\x04\x05"))

    def test_tables_with_definite_and_indefinite_maps(self):
        key = bytes(32) + b"\x00\x01"
        entry = bytes([0x58, 34]) + key + bytes([0x41]) + b"\x00"
        definite = bytes([0x81, 0xa1]) + entry
        indefinite = bytes([0x81, 0xbf]) + entry + bytes([0xff])
        self.assertEqual(list(mempack.read_tables(definite)), [(f"{'00' * 32}#1", b"\x00")])
        self.assertEqual(list(mempack.read_tables(indefinite)), [(f"{'00' * 32}#1", b"\x00")])


class CompareTest(unittest.TestCase):
    def test_digest_difference_names_the_buckets(self):
        a = digest.digest_of([("a", 1), ("b", 2)])
        b = digest.digest_of([("a", 1), ("b", 3)])
        found = compare.diff({"m": a}, {"m": b})
        self.assertEqual(len(found), 1)
        self.assertIn("buckets", found[0][1])

    def test_proposals_reduced_to_a_digest_are_compared_as_one(self):
        proposals = {f"{i:056x}": {"0": "01"} for i in range(65)}
        other = {**proposals, f"{0:056x}": {"0": "02"}}
        reference = {"era": "babbage", "ppup": {"current": digest.digest_of(proposals.items()), "future": {}}}
        with tempfile.TemporaryDirectory() as root:
            scala = pathlib.Path(root) / "scala.json"
            for theirs, differences in ((proposals, 0), (other, 1)):
                scala.write_text(json.dumps({"ppup": {"current": digest.digest_of(theirs.items()), "future": {}}}))
                self.assertEqual(len(compare.compare_files(reference, scala)), differences)

    def test_a_digest_is_compared_with_an_unreduced_object(self):
        plain = {"a": 1, "b": 2}
        self.assertEqual(compare.diff({"m": digest.digest_of(plain.items())}, {"m": plain}), [])
        self.assertEqual(len(compare.diff({"m": digest.digest_of(plain.items())}, {"m": {"a": 1}})), 1)

    def test_what_a_reading_says_of_itself_is_no_part_of_the_state(self):
        with tempfile.TemporaryDirectory() as t:
            scala = pathlib.Path(t) / "digest.json"
            scala.write_text('{"epoch": 1}')
            reference = {"era": "dijkstra", "notProjected": ["x"], "epoch": 1}
            self.assertEqual(compare.compare_files(reference, scala), [])
            self.assertEqual(compare.not_projected(reference), {"notProjected": ["x"]})

    def test_a_key_of_one_side_only_is_a_difference(self):
        self.assertEqual(compare.diff({"x": 1, "y": 2}, {"x": 1}), [("/y", 2, compare.ABSENT)])
        self.assertEqual(compare.diff({"x": 1}, {"x": 1, "y": 2}), [("/y", compare.ABSENT, 2)])
        for path in ("pools", "accounts", "dreps", "retiring", "blocksCurrent"):
            with self.subTest(path):
                self.assertEqual(compare.diff({path: {}}, {path: {"a": 1}}, compare.scala_only("conway")),
                                 [(f"/{path}/a", compare.ABSENT, 1)])
        nested = compare.diff({"gov": {"proposals": [{"drepVotes": {}}]}, "stakeDistrib": {"pools": {}}},
                              {"gov": {"proposals": [{"drepVotes": {"d": "Yes"}}]}, "stakeDistrib": {"pools": {"p": 1}}},
                              compare.scala_only("conway"))
        self.assertEqual([path for path, _, _ in nested], ["/gov/proposals[0]/drepVotes/d", "/stakeDistrib/pools/p"])

    def test_only_the_fields_of_other_eras_may_be_the_scala_sides_alone(self):
        def found(era, scala):
            return [path for path, _, _ in compare.diff({"params": {}}, scala, compare.scala_only(era))]
        both = {"params": {"decentralization": 0, "dRepDeposit": 0, "txFeeFixed": 1}, "format": "f", "gov": {}, "mir": {},
                "ppup": {}, "other": 1}
        self.assertEqual(found("shelley", both), ["/gov", "/mir", "/other", "/params/decentralization", "/params/txFeeFixed", "/ppup"])
        self.assertEqual(found("conway", both), ["/gov", "/mir", "/other", "/params/dRepDeposit", "/params/txFeeFixed", "/ppup"])
        self.assertEqual(found("dijkstra", both), found("conway", both))
        self.assertEqual(compare.diff({"gov": {"donation": 0}}, {"gov": {"donation": 1, "proposals": [], "ratify": None}},
                                      compare.scala_only("babbage")), [("/gov/donation", 0, 1)])

    def test_a_field_of_another_era_has_the_empty_value_only(self):
        def found(era, reference, scala):
            return [path for path, _, _ in compare.diff(reference, scala, compare.scala_only(era))]
        for era in ("conway", "dijkstra"):
            self.assertEqual(found(era, {}, {"ppup": {"current": {}, "future": {}}}), [])
            self.assertEqual(found(era, {}, {"ppup": {"current": {"g": {}}, "future": {}}}), ["/ppup"])
        empty = {"donation": 0, **compare.NO_GOV}
        self.assertEqual(found("babbage", {"gov": {"donation": 0}}, {"gov": empty}), [])
        for field, value in (("proposals", [{}]), ("committee", {}), ("committeeState", {"c": 1}), ("drepDistr", {}),
                             ("ratify", {}), ("prevGovActionIds", {}), ("constitution", None)):
            with self.subTest(field):
                self.assertEqual(found("babbage", {"gov": {"donation": 0}}, {"gov": {**empty, field: value}}), [f"/gov/{field}"])

    def test_proposed_cost_models_are_compared_by_value(self):
        def verdict(reference, scala):
            with tempfile.TemporaryDirectory() as t:
                path = pathlib.Path(t) / "digest.json"
                path.write_text(json.dumps({"ppup": {"current": {"g": {"18": scala}}, "future": {}}}))
                return compare.compare_files({"era": "babbage", "ppup": {"current": {"g": {"18": reference}}, "future": {}}}, path)
        self.assertEqual(verdict("a1008101", "a1009f01ff"), [])
        self.assertEqual(verdict("a1008101", "bf008101ff"), [])
        self.assertEqual(verdict("a1008101", "a1009f02ff"), [("/ppup/current/g/18/0[0]", 1, 2)])

    def test_a_rational_is_rounded_as_the_scala_projection_rounds_it(self):
        # what Scala 3.9.0's BigDecimal(n) / BigDecimal(d, DECIMAL64) gave
        for n, d, double in ((2, 3, 0.6666666666666666), (1, 3, 0.3333333333333333), (0, 1, 0.0), (577, 10000, 0.0577)):
            self.assertEqual(ledger.double(Fraction(n, d)), double)

    def test_a_scala_digest_of_every_era_has_no_other_field(self):
        """The fields `Projection.params` writes, whatever the era, are those of the eras' parameters."""
        source = (pathlib.Path(__file__).resolve().parents[2] / "node/src/main/scala/xyz/kd5ujc/scarab/node/Query.scala").read_text()
        body = source.split("def params(p: ProtocolParams): Json = Json.obj(", 1)[1].split("\n  )\n", 1)[0]
        written = set(re.findall(r'^    "(\w+)" ->', body, re.M))
        for era in range(1, 8):
            own = {name for name in ledger.ERA_PP[era] if name and name != "costModels"}
            with self.subTest(ledger.ERA_NAMES[era]):
                self.assertEqual(written - own, ledger.params_absent(era))
                self.assertEqual(own - written, set())

    def test_doubles_are_compared_without_a_rounding_tolerance(self):
        self.assertEqual(compare.diff({"d": 0.3333333333}, {"d": 0.33333333333333}),
                         [("/d", 0.3333333333, 0.33333333333333)])
        self.assertEqual(len(compare.diff({"d": 0.3}, {"d": 0.31})), 1)


class LayoutTest(unittest.TestCase):
    """The records 11.2.4 and 12.0.0 write differently (`ledger.Layout`), as cardano-ledger 95b36905 and 89d02d31 (its
    core package 48bf9494) encode them."""
    OLD, NEW, NODE_12 = ledger.Layout.NODE_11_1, ledger.Layout.NODE_11_2, ledger.Layout.NODE_12_0
    SNAPSHOT = [{(0, b"a"): [5, b"p"]}, {b"p": []}]
    SNAPSHOT_NEW = [SNAPSHOT[0], {b"p": [5, 1, [], 0, b"vrf", [], 1, 2, 3, 1, b"r"]}]
    POOL = [b"vrf", 1, 2, Fraction(1, 2), [0, b"r"], [], [], None, 500, []]

    def test_each_layout_reads_its_own_snapshots_and_pools(self):
        plain, committee = [self.SNAPSHOT] * 3, []
        self.assertEqual(self.OLD.snapshots([*plain, 7]), (plain, set()))
        new = self.SNAPSHOT_NEW
        self.assertEqual(self.NEW.snapshots([[new, 4, 0], [new, committee], [new], 7]), ([new] * 3, set()))
        self.assertEqual(self.NODE_12.snapshots([[new, 4, 0, 0], [new, committee], [new], 7]), ([new] * 3, set()))
        self.assertEqual(self.OLD.pool_state(self.POOL), (self.POOL, set()))
        for layout in (self.NEW, self.NODE_12):
            self.assertEqual(layout.pool_state([self.POOL[0], [], *self.POOL[1:]]), (self.POOL, set()))

    def test_a_layout_refuses_the_other_ones_records(self):
        wrapped = [[self.SNAPSHOT, 4, 0], [self.SNAPSHOT, []], [self.SNAPSHOT], 7]
        for layout, snapshots, pool in ((self.OLD, wrapped, [b"vrf", [], *self.POOL[1:]]),
                                        (self.NEW, [self.SNAPSHOT] * 3 + [7], self.POOL)):
            with self.subTest(layout), self.assertRaisesRegex(ValueError, "expected"):
                layout.snapshots(snapshots)
            with self.subTest(layout), self.assertRaisesRegex(ValueError, "expected"):
                layout.pool_state(pool)

    def test_what_the_projection_would_lose_is_named(self):
        new, keyed = self.SNAPSHOT_NEW, self.keyed(self.SNAPSHOT_NEW)
        for layout, more in ((self.NEW, []), (self.NODE_12, [0])):
            for mark, committee in (([new, 4, 9, *more], []), ([new, 4, 0, *more], [[1, []]])):
                self.assertEqual(layout.snapshots([mark, [new, committee], [new], 7]), ([new] * 3, {ledger.COMMITTEE}))
            for parts in ((keyed, new, new), (new, keyed, new), (new, new, keyed)):
                mark, set_, go = parts
                self.assertEqual(layout.snapshots([[mark, 4, 0, *more], [set_, []], [go], 7]),
                                 (list(parts), {ledger.BLS_KEY}))
            with self.assertRaisesRegex(ValueError, "expected 11"):
                layout.snapshots([[self.SNAPSHOT, 4, 0, *more], [new, []], [new], 7])
            self.assertEqual(layout.pool_state([self.POOL[0], [[[b"k", b"s"], 3]], *self.POOL[1:]]),
                             (self.POOL, {ledger.BLS_KEY}))
        self.assertEqual(self.NODE_12.snapshots([[new, 4, 0, 5], [new, []], [new], 7])[1], {ledger.COMMITTEE})

    @staticmethod
    def keyed(snapshot):
        return [snapshot[0], {p: [*v[:5], [b"k"], *v[6:]] for p, v in snapshot[1].items()}]

    def test_future_parameters_have_a_key_only_in_12_0(self):
        params = [b"id", b"vrf", 1, 2, Fraction(1, 2), b"\xe0r", [], [], None]
        with_key = [*params[:2], [b"k", b"s"], *params[2:]]
        for layout in (self.OLD, self.NEW, self.NODE_12):
            self.assertEqual(layout.future_pool(params), (params, set()))
        self.assertEqual(self.NODE_12.future_pool(with_key), (params, {ledger.BLS_KEY}))
        with self.assertRaisesRegex(ValueError, "expected 9"):
            self.NEW.future_pool(with_key)

    def test_12_0_derives_the_pool_distribution_from_the_set_snapshot(self):
        def pool(stake, delegators):
            return [stake, 1, [], 0, b"vrf", [], 1, 2, 3, delegators, b"r"]
        stake = {(0, b"a"): [5, b"p"], (0, b"b"): [6, b"p"], (0, b"c"): [2, b"q"]}
        pools = {b"p": pool(11, 2), b"q": pool(2, 1), b"no delegator": pool(0, 0)}
        self.assertEqual(self.NODE_12.stake_distribution([], [stake, pools])[0],
                         {"total": 13, "pools": {b"p".hex(): 11, b"q".hex(): 2}})
        self.assertEqual(self.NODE_12.stake_distribution([], [{}, {}])[0], {"total": 1, "pools": {}})


class LeaderKeyTest(unittest.TestCase):
    def test_a_bls_key_in_the_leaders_distribution_of_11_2_is_refused(self):
        fixture = pathlib.Path(__file__).resolve().parents[2] / "fixtures/haskell-state-11.2/conway-3184"
        snapshot = ledger.Snapshot(fixture, ledger.Layout.NODE_11_2)
        snapshot.projection(with_utxo=False)
        pools = snapshot.state[1][5][0]
        pool = next(iter(pools))
        three = pools[pool]
        pools[pool] = [*three, []]
        snapshot.projection(with_utxo=False)
        pools[pool] = [*three, [b"key"]]
        with self.assertRaisesRegex(ValueError, "a pool's BLS key: no era before Dijkstra has it"):
            snapshot.projection(with_utxo=False)


class InstantaneousRewardsTest(unittest.TestCase):
    def test_they_are_projected_in_every_era_an_entry_of_zero_included(self):
        fixtures = pathlib.Path(__file__).resolve().parents[2] / "fixtures"
        for name, layout in (("haskell-state/shelley-1000", ledger.Layout.NODE_11_1),
                             ("haskell-state/babbage-4000", ledger.Layout.NODE_11_1),
                             ("haskell-state-11.2/conway-317", ledger.Layout.NODE_11_2),
                             ("haskell-state-12.0/conway-43", ledger.Layout.NODE_12_0),
                             ("haskell-state-12.0/dijkstra-341", ledger.Layout.NODE_12_0)):
            with self.subTest(name):
                snapshot = ledger.Snapshot(fixtures / name, layout)
                self.assertEqual(snapshot.projection(with_utxo=False)["mir"],
                                 {"reserves": {}, "treasury": {}, "deltaReserves": 0, "deltaTreasury": 0})
                epoch_state = snapshot.layout.new_epoch(snapshot.state[1])[3]
                epoch_state[1][0][-1][3] = [{(0, b"a"): 0}, {(0, b"b"): 5}, -7, 7]
                self.assertEqual(snapshot.projection(with_utxo=False)["mir"],
                                 {"reserves": {"keyHash-61": 0}, "treasury": {"keyHash-62": 5},
                                  "deltaReserves": -7, "deltaTreasury": 7})


class Node12StateTest(unittest.TestCase):
    """`ledger.Snapshot` over the files cardano-node 12.0.0 itself wrote (`fixtures/haskell-state-12.0`)."""
    FIXTURES = pathlib.Path(__file__).resolve().parents[2] / "fixtures" / "haskell-state-12.0"
    LAYOUT = ledger.Layout.NODE_12_0

    def read(self, name):
        snapshot = ledger.Snapshot(self.FIXTURES / name, self.LAYOUT)
        return snapshot, snapshot.projection()

    def altered(self, name, change):
        """The snapshot `name` after `change` of [ledger state, protocol state]; a fresh one each time."""
        snapshot = ledger.Snapshot(self.FIXTURES / name, self.LAYOUT)
        change(snapshot)
        return snapshot

    def test_a_conway_state_is_projected_whole(self):
        for name, epoch, proposals in (("conway-43", 0, 0), ("conway-239", 0, 1)):
            with self.subTest(name):
                snapshot, view = self.read(name)
                self.assertEqual((snapshot.era, view["epoch"], snapshot.not_projected), (6, epoch, []))
                self.assertEqual(view["point"]["slot"], int(name.split("-")[1]))
                self.assertEqual((view["params"]["protocolVersion"]["major"], len(view["gov"]["proposals"])),
                                 (10, proposals))
                self.assertEqual(set(view["stakeDistrib"]["pools"]), set(view["snapshots"]["set"]["pools"]))
                self.assertEqual(sum(view["stakeDistrib"]["pools"].values()), view["stakeDistrib"]["total"])
                self.assertEqual(view["utxo"]["count"], 14)
        self.assertEqual(len(view["futurePools"]), 2)  # of conway-239, whose README says what was re-registered

    def test_a_dijkstra_state_names_what_it_holds_beyond_the_projection(self):
        for name, epoch, more in (("dijkstra-341", 1, []), ("dijkstra-1259", 4, [ledger.BLS_KEY])):
            with self.subTest(name):
                snapshot, view = self.read(name)
                self.assertEqual((snapshot.era, view["epoch"]), (7, epoch))
                self.assertEqual(snapshot.not_projected, sorted([ledger.PARAMETERS, ledger.COMMITTEE, *more]))
                self.assertEqual(set(view["params"]), set(ledger.CONWAY_PP) - {"costModels"})
        reduced = ledger.reduced(self.FIXTURES / "dijkstra-341", layout=self.LAYOUT)
        self.assertEqual((reduced["era"], reduced["notProjected"]), ("dijkstra", sorted([ledger.PARAMETERS, ledger.COMMITTEE])))

    def test_the_announcements_are_named_and_stop_a_conway_state(self):
        def announce(snapshot):
            snapshot.state[1][4][1][2] = [[b"announcement", 1, b"hash", False]]

        def certifiable(snapshot):
            snapshot.dep[8] = [2, [b"announcement"]]
        for change, part in ((announce, ledger.ANNOUNCEMENT), (certifiable, ledger.CERTIFIABLE)):
            snapshot = self.altered("dijkstra-341", change)
            snapshot.projection(with_utxo=False)
            self.assertIn(part, snapshot.not_projected)
        with self.assertRaisesRegex(ValueError, "last endorser-block announcement: no era before Dijkstra"):
            self.altered("conway-43", announce).projection(with_utxo=False)

    def test_what_only_dijkstra_has_stops_a_conway_state(self):
        def committee(snapshot):
            snapshot.state[1][4][2][0][2] = 9

        def keyed(snapshot):
            mark = snapshot.state[1][4][2][0]
            mark[0] = LayoutTest.keyed(mark[0])

        def key_hash(snapshot):
            snapshot.state[1][4][1][0][1][4] = [b"hash"]
        for change, part in ((committee, ledger.COMMITTEE), (keyed, ledger.BLS_KEY), (key_hash, ledger.BLS_KEY)):
            with self.subTest(change.__name__), self.assertRaisesRegex(ValueError, f"{part}: no era before Dijkstra"):
                self.altered("conway-43", change).projection(with_utxo=False)

    def test_a_committee_stops_a_state_of_11_2_too(self):
        snapshot = ledger.Snapshot(self.FIXTURES.parent / "haskell-state-11.2" / "conway-317", ledger.Layout.NODE_11_2)
        snapshot.projection(with_utxo=False)
        snapshot.state[1][3][2][0][2] = 9
        with self.assertRaisesRegex(ValueError, f"{ledger.COMMITTEE}: no era before Dijkstra"):
            snapshot.projection(with_utxo=False)

    def test_every_quantity_and_name_of_the_packed_assets_is_read(self):
        # the README lists the names and quantities that were minted
        snapshot, _ = self.read("conway-43")
        assets = [names for out in snapshot.utxo_map().values() for names in out.get("assets", {}).values()]
        self.assertEqual(sum(map(len, assets)), 18)
        self.assertEqual({len(name) // 2 for names in assets for name in names}, {0, 1, 2, 5, 31, 32})
        self.assertLessEqual({1, 255, 256, 65535, 65536, 2**32 - 1, 2**32, 2**63 - 1},
                             {quantity for names in assets for quantity in names.values()})

    def test_no_layout_reads_the_files_of_another(self):
        for layout in (ledger.Layout.NODE_11_1, ledger.Layout.NODE_11_2):
            with self.subTest(layout), self.assertRaisesRegex(ValueError, "ExtLedgerState version 3"):
                ledger.Snapshot(self.FIXTURES / "conway-43", layout)
        with self.assertRaisesRegex(ValueError, "ExtLedgerState version 1"):
            ledger.Snapshot(self.FIXTURES.parent / "haskell-state-11.2" / "conway-317", self.LAYOUT)

    def test_only_the_eras_a_layout_is_read_in(self):
        def decoded(version, eras, parts):
            state = [[], [], []]
            return [version, [[*[[]] * (eras - 1), [0, state]], [[], [[0, [0, []]]]], []][:parts]]
        for layout, version, parts, eras in ((self.LAYOUT, 3, 3, 6), (ledger.Layout.NODE_11_2, 1, 3, 8),
                                             (ledger.Layout.NODE_11_1, 1, 2, 8)):
            with self.subTest(layout), self.assertRaisesRegex(ValueError, "is not read in"):
                layout.states(decoded(version, eras, parts))


class ReferenceRunTest(unittest.TestCase):
    """`reference.run` over a chain of three epochs, with the analyser's process and the projection faked."""
    HASHES = {epoch: bytes([epoch]) * 32 for epoch in (1, 2, 3)}

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = pathlib.Path(directory.name)
        self.launched, self.logged, self.broken = [], [], False
        self.opened = lambda immutable: None  # what the analyser does to the database it opens
        self.said = lambda slot: f"Snapshot stored at SlotNo {slot}"
        self.source("db", self.HASHES)
        self.configure({"ShelleyGenesisFile": "shelley.json"}, "{}")

    def configure(self, settings, shelley):
        (self.root / "config.json").write_text(json.dumps(settings))
        (self.root / "shelley.json").write_text(shelley)

    def source(self, name, hashes):
        immutable = self.root / name / "immutable"
        immutable.mkdir(parents=True)
        (immutable / "00000.secondary").write_bytes(b"\0" * 16 + b"".join(hashes.values()))

    @staticmethod
    def tip(slot):
        return f"Point (At (Block {{blockPointSlot = SlotNo {slot}, blockPointHash = ab}}))"

    def run_reference(self, release=reference.OWN, db="db", work="work", analyser=None, seed_every=2, hashes=None,
                      live=False, out="out", **options):
        """`run` on a daemon thread, as a run that waits for ever must fail its test and not hold it."""
        import threading
        from unittest import mock

        def process(argv, **_):
            self.launched.append(argv)
            slot = argv[argv.index("--store-ledger") + 1]
            ledger_dir = pathlib.Path(next(a for a in argv if a.endswith(":/db"))[:-4]) / "ledger"
            (ledger_dir / f"{slot}_db-analyser").mkdir()
            self.opened(ledger_dir.parent / "immutable")
            if self.broken:
                return subprocess.CompletedProcess(argv, 1, "", f"cannot read the chain, CallStack{'x' * 5000}")
            return subprocess.CompletedProcess(argv, 0, self.said(int(slot)), "")

        def reduced(snapshot, **_):
            slot = int(snapshot.name.split("_")[0])
            return {"point": {"slot": slot, "hash": (hashes or self.HASHES)[slot // 100].hex()}, "era": "Conway",
                    "epoch": slot // 100, "utxo": {"count": 1}}
        ended = []

        def body():
            try:
                ended.append(reference.run(self.root, self.root / db, self.root / work, self.root / out, 100, 1, 3,
                                           jobs=2, seed_every=seed_every, log=self.logged.append, release=release,
                                           analyser=analyser, live=live, **options))
            except BaseException as error:
                ended.append(error)
        real = subprocess.run
        with mock.patch.object(analyse.subprocess, "run",
                               side_effect=lambda argv, **kw: process(argv) if argv[0] == "docker" else real(argv, **kw)), \
                mock.patch.object(ledger, "reduced", side_effect=reduced):
            thread = threading.Thread(target=body, daemon=True)
            thread.start()
            thread.join(20)
        self.assertFalse(thread.is_alive(), "the run waits for ever")
        if isinstance(ended[0], BaseException):
            raise ended[0]
        return ended[0]

    def given_analyser(self, build):
        """(the release that judges `build`, pinned at a file of the test, that file)"""
        file = self.root / "given-analyser"
        file.write_bytes(b"the pinned one")
        return dataclasses.replace(analyse.ANALYSERS[build], sha256=hashlib.sha256(b"the pinned one").hexdigest()), file

    def test_a_fresh_run_projects_every_epoch_with_the_analyser_of_its_release(self):
        given = [self.given_analyser(build)
                 for build in (analyse.NodeBuild.RELEASE_11_2, analyse.NodeBuild.RELEASE_12_0)]
        for release, analyser in ((reference.OWN, None), *given):
            with self.subTest(release.version):
                self.launched.clear()
                shutil.rmtree(self.root / "out", ignore_errors=True)
                rows = self.run_reference(release, analyser=analyser)
                self.assertEqual({e: r["analyser"] for e, r in rows.items()}, dict.fromkeys((1, 2, 3), release.version))
                self.assertEqual(len(self.launched), 3)
                for argv in self.launched:
                    self.assertEqual(argv[argv.index("--entrypoint") + 1], release.program)
                    self.assertEqual(any(a.endswith(f":{analyse.GIVEN}:ro") for a in argv), analyser is not None)
                self.assertEqual(self.checked_copies(), [])

    def test_every_epoch_runs_the_analyser_that_was_checked(self):
        release, file = self.given_analyser(analyse.NodeBuild.RELEASE_12_0)
        ran = []

        def replaced(_):
            mounted = next(a for a in self.launched[-1] if a.endswith(f":{analyse.GIVEN}:ro"))
            ran.append(pathlib.Path(mounted.split(":")[0]).read_bytes())
            file.write_bytes(b"another one")
        self.opened = replaced
        self.run_reference(release, analyser=file, seed_every=5)
        self.assertEqual(ran, [b"the pinned one"] * 3)

    def checked_copies(self):
        return list((self.root / "work").glob("checked-analyser-*"))

    def test_an_analyser_replaced_or_gone_before_the_run_is_refused(self):
        release, file = self.given_analyser(analyse.NodeBuild.RELEASE_12_0)
        for change, said in ((lambda: file.write_bytes(b"another one"), "is not the db-analyser of 12.0.1"),
                             (file.unlink, "No such file")):
            change()
            with self.subTest(said), self.assertRaisesRegex(analyse.NoAnalyser, said):
                self.run_reference(release, analyser=file)
            self.assertEqual((self.launched, self.checked_copies()), ([], []))

    def test_an_analyser_in_the_working_directory_is_left_there(self):
        release, given = self.given_analyser(analyse.NodeBuild.RELEASE_12_0)
        for name in ("db-analyser", "checked-analyser-backup/db-analyser"):
            file = self.root / "work" / name
            file.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(given, file)
            for run in ("a fresh run", "one with nothing left to do"):
                with self.subTest(name, run=run):
                    self.assertEqual(len(self.run_reference(release, analyser=file)), 3)
                    self.assertEqual(file.read_bytes(), b"the pinned one")
            shutil.rmtree(self.root / "out")

    def test_an_analyser_that_cannot_be_started_ends_the_run(self):
        from unittest import mock
        with mock.patch.object(reference, "docker_launch", side_effect=OSError("no docker")), \
                self.assertRaisesRegex(OSError, "no docker"):
            self.run_reference()

    def test_an_analyser_that_fails_is_no_finished_run(self):
        self.broken = True
        with self.assertRaisesRegex(reference.NotProjected, "cannot read the chain"):
            self.run_reference()

    def test_the_rows_of_another_analyser_are_not_returned(self):
        self.run_reference()
        with self.assertRaisesRegex(reference.OtherSource, "analyser 11.1.3, not 11.2.4"):
            self.run_reference(analyse.ANALYSERS[analyse.NodeBuild.RELEASE_11_2], analyser="/files/db-analyser")
        self.launched.clear()
        self.assertEqual((len(self.run_reference()), self.launched), (3, []))

    def test_rows_that_name_no_source_are_refused(self):
        self.run_reference()
        (self.root / "out" / "source.json").unlink()
        self.launched.clear()
        with self.assertRaisesRegex(reference.OtherSource, "source.json is missing.* give another --out"):
            self.run_reference()
        self.assertEqual(self.launched, [])

    def test_rows_made_with_other_options_are_refused(self):
        self.chunks("db", self.HELD, b"b")
        self.run_reference()
        self.launched.clear()
        for option in ({"live": True}, {"full_ledger_validation": True}, {"threshold": 1.0}, {"byron_epochs": 1}):
            with self.subTest(option), self.assertRaisesRegex(reference.OtherSource, "of another run"):
                self.run_reference(**option)
        self.assertEqual(self.launched, [])
        self.assertEqual(len(self.run_reference()), 3)

    def test_the_threshold_reaches_the_analyser(self):
        self.run_reference(threshold=1.0)
        self.assertEqual([argv[argv.index("--threshold") + 1] for argv in self.launched], ["1.0"] * 3)

    def test_a_chain_that_has_grown_is_the_same_and_a_shorter_one_is_not(self):
        self.chunks("db", self.HELD, b"b")
        self.run_reference()
        self.chunks("db", self.HELD, b"b and more", b"c")
        self.assertEqual(len(self.run_reference()), 3)
        self.chunks("db", self.HELD, b"b and more", b"")
        with self.assertRaisesRegex(reference.OtherSource, "of another chain"):
            self.run_reference()

    def test_a_database_that_changes_during_the_run_fails_it_and_the_next(self):
        self.chunks("db", self.HELD, b"b")
        self.opened = lambda _: self.chunks("db", self.HELD, b"x")
        with self.assertRaisesRegex(reference.OtherSource, "changed during the run"):
            self.run_reference()
        self.opened = lambda _: None
        self.chunks("db", self.HELD, b"b")
        with self.assertRaisesRegex(reference.OtherSource, "source.json is missing"):
            self.run_reference()

    def test_a_database_that_changes_while_nothing_is_to_do_is_noticed(self):
        from unittest import mock
        self.chunks("db", self.HELD, b"b")
        self.run_reference()
        (self.root / "work" / "seed").mkdir(exist_ok=True)
        real = shutil.rmtree

        def remove(directory, **options):
            self.chunks("db", self.HELD, b"x")
            real(directory, **options)
        with mock.patch.object(reference.shutil, "rmtree", side_effect=remove), \
                self.assertRaisesRegex(reference.OtherSource, "changed during the run"):
            self.run_reference()

    def test_rows_of_another_configuration_or_genesis_are_refused(self):
        self.run_reference()
        self.launched.clear()
        for settings, shelley in (({"ShelleyGenesisFile": "shelley.json", "TestConwayHardForkAtEpoch": 1}, "{}"),
                                  ({"ShelleyGenesisFile": "shelley.json"}, '{"k": 5}')):
            self.configure(settings, shelley)
            with self.subTest(settings), self.assertRaisesRegex(reference.OtherSource, "of another run .configuration"):
                self.run_reference()
        self.assertEqual(self.launched, [])

    def test_a_source_that_changes_before_a_run_fails_is_not_taken_up_again(self):
        self.chunks("db", self.HELD, b"b")
        for change, said in ((lambda: self.chunks("db", self.HELD, b"x"), "changed during the run"),
                             (lambda: self.configure({"a": 1}, "{}"), "changed during the run"),
                             (lambda: (self.root / "config.json").write_text("{"), "Expecting")):
            self.chunks("db", self.HELD, b"b")
            self.configure({"ShelleyGenesisFile": "shelley.json"}, "{}")
            shutil.rmtree(self.root / "out", ignore_errors=True)
            self.opened, self.broken = (lambda _, change=change: change()), True
            with self.assertRaisesRegex(ValueError, said):
                self.run_reference()
            self.assertFalse((self.root / "out" / "source.json").exists())

    def test_a_source_that_changes_before_a_worker_dies_is_not_taken_up_again(self):
        from unittest import mock
        self.chunks("db", self.HELD, b"b")

        def copy(*_, **options):
            self.chunks("db", self.HELD, b"x")
            raise OSError("no space left")
        with mock.patch.object(reference.shutil, "copytree", side_effect=copy), \
                self.assertRaisesRegex(reference.OtherSource, "changed during the run"):
            self.run_reference()
        self.assertFalse((self.root / "out" / "source.json").exists())

    def test_a_genesis_file_named_by_its_path_in_the_container_is_found(self):
        for name in ("/config/shelley.json", "/config//shelley.json"):
            self.configure({"ShelleyGenesisFile": name}, "{}")
            before = reference.configuration_of(self.root)
            (self.root / "shelley.json").write_text('{"k": 5}')
            with self.subTest(name):
                self.assertNotEqual(reference.configuration_of(self.root), before)

    def test_a_genesis_file_an_envelope_names_is_part_of_the_configuration(self):
        for section in ("Protocol", "Testing"):
            envelope = {"Version": 2, "Configuration": {section: {"ShelleyGenesisFile": "shelley.json"}}}
            self.configure(envelope, "{}")
            before = reference.configuration_of(self.root)
            self.assertEqual(reference.configuration_of(self.root), before)
            self.configure(envelope, '{"k": 5}')
            self.assertNotEqual(reference.configuration_of(self.root), before)
            (self.root / "shelley.json").unlink()
            with self.subTest(section):
                self.assertNotEqual(reference.configuration_of(self.root), before)

    def test_a_chunk_without_its_index_is_refused(self):
        (self.chunks("db", self.HELD, b"b") / "00001.secondary").unlink()
        with self.assertRaisesRegex(reference.UnsafeSource, "00001.chunk has no .secondary file"):
            self.run_reference()
        self.assertEqual(self.launched, [])

    def test_an_index_the_analyser_writes_anew_is_no_damage(self):
        self.chunks("db", self.HELD, b"bbbb")
        self.opened = lambda copy: (copy / "00001.secondary").write_bytes(b"s")
        self.assertEqual(len(self.run_reference()), 3)

    def test_a_chunk_the_analyser_cut_ends_the_run_with_an_error(self):
        self.chunks("db", self.HELD, b"bbbb")
        for name, cut in (("00001.chunk", lambda f: f.write_bytes(b"chunk")), ("00001.chunk", lambda f: f.unlink())):
            self.opened = lambda copy: cut(copy / name)
            shutil.rmtree(self.root / "out", ignore_errors=True)
            with self.subTest(name), self.assertRaisesRegex(reference.NotProjected, f"cut {name} from "):
                self.run_reference()
            self.assertFalse((self.root / "out" / "index.jsonl").exists())

    def test_a_run_ends_without_a_state_only_where_the_chain_does(self):
        self.said = lambda slot: f"ImmutableDB tip: {self.tip(250)}\n" + (
            f"Snapshot stored at SlotNo {slot}" if slot <= 250 else "Done")
        self.assertEqual(sorted(self.run_reference()), [1, 2])
        self.said = lambda slot: f"ImmutableDB tip: {self.tip(350)}\n" + (
            f"Snapshot stored at SlotNo {slot}" if slot < 300 else "Applying block at 260 failed: bad\n"
                                                                    "Snapshot stored at SlotNo 259")
        shutil.rmtree(self.root / "out")
        with self.assertRaisesRegex(reference.NotProjected, "Applying block at 260 failed: bad"):
            self.run_reference()

    def test_directories_of_the_command_that_overlap_are_refused(self):
        for work, out in (("work", "work"), ("work", "work/seed"), ("o/work", "o")):
            for exist in (False, True):
                if exist:
                    (self.root / work).mkdir(parents=True, exist_ok=True)
                    (self.root / out).mkdir(parents=True, exist_ok=True)
                with self.subTest(work=work, out=out, exist=exist), \
                        self.assertRaisesRegex(reference.UnsafeSource, "have to be apart"):
                    self.run_reference(work=work, out=out)
        self.assertEqual(self.launched, [])

    def test_what_an_interrupted_run_left_is_removed_even_when_nothing_is_to_do(self):
        self.run_reference()
        for left in ("seed", "seeds", "seg0", "seg17"):
            (self.root / "work" / left / "ledger").mkdir(parents=True, exist_ok=True)
        (self.root / "work" / "segment").mkdir()
        self.launched.clear()
        self.run_reference()
        self.assertEqual((self.launched, [d.name for d in (self.root / "work").iterdir()]), ([], ["segment"]))

    def chunks(self, name, *contents, magic="1"):
        """A database `name` of the chunks `contents`: the bytes of each one's three files, the hashes in the index.
        Each file is replaced in one step: a segment of the run may be copying it, and must not find it empty."""
        immutable = self.root / name / "immutable"
        immutable.mkdir(parents=True, exist_ok=True)
        (self.root / name / "protocolMagicId").write_text(magic)
        for n, content in enumerate(contents):
            for ext in reference.EXTENSIONS:
                with tempfile.NamedTemporaryFile(dir=self.root, delete=False) as file:
                    file.write(ext.encode() + content)
                pathlib.Path(file.name).replace(immutable / f"{n:05d}.{ext}")
        return immutable

    @staticmethod
    def content(immutable):
        return {f.name: f.read_bytes() for f in immutable.iterdir()}

    HELD = b"".join(HASHES.values())

    def in_container(self, immutable, source):
        """What the analyser finds in `immutable`: (the content of every file, the files it can write)."""
        links = [f for f in immutable.iterdir() if f.is_symlink()]
        self.assertLessEqual({str(f.readlink().parent) for f in links}, {reference.INPUT})
        return ({f.name: (source / f.name if f.is_symlink() else f).read_bytes() for f in immutable.iterdir()},
                {f.name for f in immutable.iterdir() if not f.is_symlink()})

    def test_the_analyser_can_write_into_no_file_of_the_database(self):
        """It gets copies of the files of the newest chunk with a block in it (the fourth is empty, so the third's) and
        of the later ones; the others are links to a read-only mount."""
        source = self.chunks("db", b"a" + self.HELD, b"b", b"c", b"d")
        (source / "00003.chunk").write_bytes(b"")
        before = self.content(source)
        for live, own in ((False, ("00002", "00003")), (True, ("00002",))):
            found = []

            def opened(copy):
                found.append(self.in_container(copy, source))
                for name in found[-1][1]:
                    (copy / name).write_bytes(b"!" * max(1, (copy / name).stat().st_size))
            self.opened = opened
            shutil.rmtree(self.root / "out", ignore_errors=True)
            self.launched.clear()
            with self.subTest(live=live):
                self.run_reference(live=live)
                self.assertEqual(self.content(source), before)
                self.assertEqual(found[0][1], {f"{c}.{ext}" for c in own for ext in reference.EXTENSIONS})
                self.assertEqual(found[0][0], {k: v for k, v in before.items() if not (live and k.startswith("00003"))})
                for argv in self.launched:
                    mounts = [argv[i + 1] for i, a in enumerate(argv) if a == "-v"]
                    self.assertEqual([m for m in mounts if m.startswith(str(self.root / "db"))],
                                     [f"{source}:{reference.INPUT}:ro"])

    def test_a_database_that_is_not_plain_files_is_refused(self):
        def link_directory(db):
            (db / "immutable").rename(db / "elsewhere")
            (db / "immutable").symlink_to(db / "elsewhere")

        def link_file(name):
            def change(db):
                (db / name).rename(db / "elsewhere")
                (db / name).symlink_to(db / "elsewhere")
            return change
        cases = {"a link to one": link_directory, "not a directory": lambda db: shutil.rmtree(db / "immutable"),
                 "00000.primary is not a plain": link_file("immutable/00000.primary"),
                 "protocolMagicId is not a plain": link_file("protocolMagicId"),
                 "00001.d is not a plain": lambda db: (db / "immutable" / "00001.d").mkdir(),
                 "old database format": lambda db: (db / "immutable" / "00001.epoch").write_bytes(b"")}
        for n, (message, change) in enumerate(cases.items()):
            self.chunks(f"db{n}", self.HELD, b"b")
            change(self.root / f"db{n}")
            with self.subTest(message), self.assertRaisesRegex(reference.UnsafeSource, message):
                self.run_reference(db=f"db{n}")
        self.assertEqual(self.launched, [])
        self.assertFalse((self.root / "work").exists() or (self.root / "out").exists())

    def test_directories_that_overlap_the_database_are_refused(self):
        source = self.chunks("data/base", self.HELD, b"b")
        before = self.content(source)
        (self.root / "name").symlink_to(self.root / "data" / "base")
        for db, work, out in (("data/base", "data/base", "out"), ("data/base", "data", "out"),
                              ("data/base", "data/base/immutable/work", "out"), ("data/base", "name", "out"),
                              ("name", "data", "out"), ("data/base", "work", "data/base/out")):
            with self.subTest(db=db, work=work, out=out), \
                    self.assertRaisesRegex(reference.UnsafeSource, "have to be outside"):
                self.run_reference(db=db, work=work, out=out)
        self.assertEqual((self.content(source), self.launched), (before, []))
        self.assertEqual({f.name for f in (self.root / "data/base").iterdir()}, {"immutable", "protocolMagicId"})
        self.assertEqual(len(self.run_reference(db="name")), 3)

    def test_a_link_in_a_directory_of_the_command_is_refused(self):
        source = self.chunks("db", self.HELD, b"b")
        for option, name, to in (("work", "seed", "db"), ("work", "seeds", "db"), ("work", "seg0", "db"),
                                 ("out", "index.jsonl", "db/immutable/00000.chunk"), ("out", "x.json.tmp", "nowhere")):
            directory = f"{option}-{name}"
            (self.root / directory).mkdir()
            (self.root / directory / name).symlink_to(self.root / to)
            with self.subTest(name), self.assertRaisesRegex(reference.UnsafeSource, f"{name} is a link"):
                self.run_reference(**{option: directory})
        self.assertEqual({f.name for f in (self.root / "db").iterdir()}, {"immutable", "protocolMagicId"})
        self.assertEqual(len(self.content(source)), 6)

    def test_an_offline_run_after_an_interrupted_live_one_reads_the_whole_chain(self):
        """The working directory of an earlier version, and what a run cut short left, hold a shorter chain."""
        source = self.chunks("db", self.HELD, b"b", b"c")
        for left in ("base", "seed", "seg0"):
            (self.root / "work" / left / "immutable").mkdir(parents=True)
            (self.root / "work" / left / "immutable" / "00000.chunk").write_bytes(b"chunk")
        (self.root / "work" / "seeds" / "0" / "7_db-analyser").mkdir(parents=True)
        found = []
        self.opened = lambda copy: found.append(self.in_container(copy, source)[0])
        self.assertEqual(len(self.run_reference()), 3)
        self.assertEqual(found, [self.content(source)] * 3)
        self.assertFalse((self.root / "work" / "seeds" / "0" / "7_db-analyser").exists())

    def test_every_chain_of_a_run_has_the_chunks_it_started_with(self):
        source = self.chunks("db", self.HELD, b"b", b"c")
        found = []

        def opened(copy):
            found.append({f.name for f in copy.iterdir()})
            self.chunks("db", self.HELD, b"b", b"c", b"d", b"e")
        self.opened = opened
        self.run_reference(live=True)
        self.assertEqual(found, [{f"0000{c}.{ext}" for c in (0, 1) for ext in reference.EXTENSIONS}] * 3)
        self.assertTrue((source / "00004.chunk").exists())

    def test_another_chain_needs_its_own_output_directory(self):
        self.run_reference()
        self.source("fork", {**self.HASHES, 3: b"\x09" * 32})
        with self.assertRaisesRegex(reference.OtherSource, "give another --out"):
            self.run_reference(db="fork")
        shutil.rmtree(self.root / "out")
        self.assertEqual(len(self.run_reference(db="fork")), 3)


class LedgerPiecesTest(unittest.TestCase):
    def test_credentials_dreps_and_reward_accounts(self):
        h = bytes(range(28))
        self.assertEqual(ledger.cred((0, h)), f"keyHash-{h.hex()}")
        self.assertEqual(ledger.cred((1, h)), f"scriptHash-{h.hex()}")
        self.assertEqual(ledger.drep((2,)), "drep-alwaysAbstain")
        self.assertEqual(ledger.drep([3]), "drep-alwaysNoConfidence")
        self.assertEqual(ledger.drep((1, h)), f"drep-scriptHash-{h.hex()}")
        self.assertEqual(ledger.reward_account_cred(bytes([0xe1]) + h), f"keyHash-{h.hex()}")
        self.assertEqual(ledger.reward_account_cred(bytes([0xf0]) + h), f"scriptHash-{h.hex()}")

    def test_rationals(self):
        self.assertEqual(ledger.ratio(Fraction(6, 8)), "3/4")
        self.assertEqual(ledger.ratio([1, 3]), "1/3")
        self.assertEqual(ledger.double(Fraction(1, 3)), 0.3333333333333333)

    def test_anchor_encodings(self):
        a = ["https://x", bytes(32)]
        self.assertIsNone(ledger.maybe_anchor(None))
        self.assertIsNone(ledger.maybe_anchor([]))
        self.assertEqual(ledger.maybe_anchor([a]), ledger.anchor(a))
        self.assertEqual(ledger.maybe_anchor(a), ledger.anchor(a))

    def test_babbage_parameters_keep_the_era_names(self):
        pp = [44, 155381, 65536, 16384, 1100, 2000000, 500000000, 18, 150, Fraction(3, 10), Fraction(3, 1000),
              Fraction(1, 5), [8, 0], 340000000, 4310, {}, [Fraction(577, 10000), Fraction(721, 10000000)],
              [14000000, 10000000000], [62000000, 20000000000], 5000, 150, 3]
        out = ledger.params(5, pp)
        self.assertEqual(out["protocolVersion"], {"major": 8, "minor": 0})
        self.assertEqual(out["utxoCostPerByte"], 4310)
        self.assertEqual(out["executionUnitPrices"], {"priceMemory": 0.0577, "priceSteps": 0.0000721})
        self.assertNotIn("costModels", out)
        with self.assertRaises(ValueError):
            ledger.params(6, pp)

    def test_an_analyser_run_that_ends_early_is_an_error(self):
        from unittest import mock
        at = "ImmutableDB tip: " + ReferenceRunTest.tip(90) + "\n"
        rejected = "Applying block at (99) failed: ExtValidationErrorLedger\nSnapshot stored at SlotNo 99\nDone"
        for said, ended in ((at + "Snapshot stored at SlotNo 104", 104), (at + "Done", None),
                            ("ImmutableDB tip: Point Origin\nDone", None), (at + rejected, "ExtValidationErrorLedger"),
                            (at + "Applying block at (3) failed: x\nDone", "Applying"),
                            (at + "Snapshot stored at SlotNo 99", "before slot 100"),
                            ("Done", "does not end before"),
                            ("ImmutableDB tip: " + ReferenceRunTest.tip(100) + "\nDone", "does not end before")):
            a = analyse.Analyser(lambda args: args, "/db", "/c")
            with self.subTest(said), mock.patch.object(analyse.subprocess, "run", return_value=subprocess.CompletedProcess(
                    [], 0, said, "")):
                if isinstance(ended, str):
                    with self.assertRaisesRegex(analyse.AnalyserError, ended):
                        a.store(100)
                else:
                    self.assertEqual(a.store(100), ended)

    def test_the_analyser_output_is_parsed(self):
        self.assertEqual(analyse.STORED.findall("[1.5s] Snapshot stored at SlotNo 4600\n")[-1], "4600")
        tip = "ImmutableDB tip: Point (At (Block {blockPointSlot = SlotNo 12862, blockPointHash = ab}))"
        self.assertEqual(analyse.TIP.search(tip).group(1), "12862")


class ExportTest(unittest.TestCase):
    def block(self, header_len):
        # `82 <era> 85 <header: a byte string of header_len bytes> 80 80 80 80`
        from devnet import cbor
        header = cbor.enc(bytes(header_len))
        return bytes([0x82, 0x07, 0x85]) + header + bytes([0x80] * 4)

    def test_header_span_is_the_first_element_of_the_block_array(self):
        from oracle import export
        b = self.block(200)
        offset, size = export.header_span(b)
        self.assertEqual(offset, 3)
        self.assertEqual(size, 202)  # byte string head (0x58 0xc8) and 200 bytes
        self.assertEqual(b[offset:offset + size][:2], bytes([0x58, 200]))

    def test_primary_index_marks_filled_relative_slots(self):
        from oracle import export
        # chunk 2 of 10-slot chunks holds slots 20..29; slots 20 and 23 are filled
        p = export.primary_index(2, 10, [20, 23])
        self.assertEqual(p[0], 1)
        offsets = struct.unpack(f">{(len(p) - 1) // 4}I", p[1:])
        self.assertEqual(len(offsets), 10 + 2)
        # index 0: epoch boundary block (none); index 1: slot 20; index 4: slot 23
        self.assertEqual(offsets, (0, 0, 56, 56, 56, 112, 112, 112, 112, 112, 112, 112))

    def test_secondary_entry_layout(self):
        from oracle import export
        b = self.block(10)
        e = export.secondary_entry(1234, b, bytes(range(32)), 0xdeadbeef, 99)
        self.assertEqual(len(e), 56)
        self.assertEqual(struct.unpack(">QHHI", e[:16]), (1234, 3, 11, 0xdeadbeef))
        self.assertEqual(e[16:48], bytes(range(32)))
        self.assertEqual(struct.unpack(">Q", e[48:])[0], 99)


class ScalaIndexMagicTest(unittest.TestCase):
    """The exporter reads a Scala immutable directory of either format version (magic CSLIDX01 or SCRBIDX2)."""

    def directory(self, magic):
        import tempfile
        d = pathlib.Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, d, ignore_errors=True)
        raw = b"\x82\x07\x80"
        entry = struct.pack(">QIIQQ", 0, len(raw), zlib.crc32(raw), 5, 1) + bytes(range(32)) + b"\x00\x00\x00\x00"
        (d / "00000.chunk").write_bytes(raw)
        (d / "00000.index").write_bytes(magic + entry)
        return d

    def test_both_magics_read_the_same_block(self):
        from oracle import export
        for magic in (b"CSLIDX01", b"SCRBIDX2"):
            blocks = list(export.scala_blocks(self.directory(magic)))
            self.assertEqual(blocks, [(5, bytes(range(32)), zlib.crc32(b"\x82\x07\x80"), b"\x82\x07\x80")])

    def test_another_magic_is_refused(self):
        from oracle import export
        with self.assertRaises(AssertionError):
            list(export.scala_blocks(self.directory(b"SCRBIDX9")))


class WholeFilesTest(unittest.TestCase):
    """A snapshot whose files are damaged is refused, in the layout of every release."""
    FIXTURES = pathlib.Path(__file__).resolve().parents[2] / "fixtures"
    ONE_EACH = (("haskell-state/babbage-4000", ledger.Layout.NODE_11_1), ("haskell-state-11.2/conway-317", ledger.Layout.NODE_11_2),
                ("haskell-state-12.0/conway-43", ledger.Layout.NODE_12_0))

    def damaged(self, root, name, change, checked):
        """A copy of the fixture `name` after `change` of its directory; `checked` gives it the checksum of its files."""
        copy = pathlib.Path(root) / name.replace("/", "-")
        shutil.copytree(self.FIXTURES / name, copy)
        change(copy)
        if checked:
            meta = json.loads((copy / "meta").read_text())
            (copy / "meta").write_text(json.dumps({**meta, "checksum": ledger.snapshot_checksum(copy)}))
        return copy

    def test_the_checksum_is_the_one_every_fixture_has(self):
        metas = sorted(self.FIXTURES.glob("haskell-state*/*/meta"))
        self.assertGreaterEqual(len(metas), 14)
        for meta in metas:
            with self.subTest(meta.parent.name):
                self.assertEqual(json.loads(meta.read_text())["checksum"], ledger.snapshot_checksum(meta.parent))

    def test_a_changed_file_is_refused_by_its_checksum(self):
        def flip(part):
            def change(directory):
                raw = bytearray((directory / part).read_bytes())
                raw[-2] ^= 1
                (directory / part).write_bytes(raw)
            return change
        for name, layout in self.ONE_EACH:
            for part in ("state", "tables"):
                with self.subTest(name=name, part=part), tempfile.TemporaryDirectory() as root:
                    with self.assertRaisesRegex(ValueError, "is damaged"):
                        ledger.reduced(self.damaged(root, name, flip(part), False), layout=layout)

    def test_bytes_after_the_content_are_refused_whatever_the_checksum_says(self):
        def longer(part):
            def change(directory):
                with (directory / part).open("ab") as stream:
                    stream.write(b"\x00")
            return change
        for name, layout in self.ONE_EACH:
            for part, said in (("state", "1 bytes after the state"), ("tables", "1 bytes after the map")):
                with self.subTest(name=name, part=part), tempfile.TemporaryDirectory() as root:
                    copy = self.damaged(root, name, longer(part), True)
                    with self.assertRaisesRegex(ValueError, said):
                        ledger.reduced(copy, layout=layout)
                    if part == "tables":
                        with self.assertRaisesRegex(ValueError, said):
                            ledger.Snapshot(copy, layout).utxo_map()

    def test_tables_that_end_early_or_late_are_refused(self):
        for raw in (b"\x81\xa0", b"\x81\xbf\xff"):
            self.assertEqual(list(mempack.table_entries(raw)[0]), [])
        for raw in (b"", b"\x81", b"\x81\xbf", b"\x81\xa1", b"\x81\xa0\x00", b"\x81\xbf\xff\x00", b"\x82\xa0\xa0"):
            with self.subTest(raw.hex()), self.assertRaises(ValueError):
                mempack.table_entries(raw)

    def test_keys_and_values_have_to_be_byte_strings(self):
        key = b"\x58\x22" + bytes(34)
        self.assertEqual(len(mempack.table_entries(b"\x81\xa1" + key + b"\x41v")[0]), 1)
        with self.assertRaisesRegex(ValueError, "a key of 35 bytes"):
            mempack.table_entries(b"\x81\xa1\x58\x23" + bytes(35) + b"\x41v")
        for raw in (b"\x81\xa1\x61k\x41v", b"\x81\xa1" + key + b"\x61v", b"\x81\xa1\x5fk\x41v"):
            with self.subTest(raw.hex()), self.assertRaisesRegex(ValueError, "major type 2 expected"):
                mempack.table_entries(raw)

    def test_a_full_projection_checks_the_tables_and_says_what_it_leaves_out(self):
        import contextlib
        import io
        import oracle_compare

        def full(directory):
            out = io.StringIO()
            command = ["oracle_compare.py", "project", str(directory), "--full", "--reference-build", "12.0"]
            with contextlib.redirect_stdout(out), unittest.mock.patch.object(sys, "argv", command):
                oracle_compare.main()
            return json.loads(out.getvalue())

        def longer(directory):
            with (directory / "tables").open("ab") as stream:
                stream.write(b"\x00")
        self.assertEqual(full(self.FIXTURES / "haskell-state-12.0/dijkstra-341")["notProjected"],
                         sorted([ledger.PARAMETERS, ledger.COMMITTEE]))
        with tempfile.TemporaryDirectory() as root:
            copy = self.damaged(root, "haskell-state-12.0/dijkstra-341", longer, True)
            with self.assertRaisesRegex(ValueError, "1 bytes after the map"):
                full(copy)


class NeverComparedTest(unittest.TestCase):
    ROOT = pathlib.Path(__file__).resolve().parents[2]

    def test_the_document_has_the_same_list(self):
        text = (self.ROOT / "docs/running/oracle.md").read_text()
        table = text.split("| Never compared | Why |\n|---|---|\n", 1)[1].split("\n\n", 1)[0]
        rows = [tuple(cell.strip() for cell in line.strip("|").split("|")) for line in table.splitlines()]
        self.assertEqual(rows, [tuple(row) for row in ledger.NEVER_COMPARED])

    def test_the_commands_say_what_they_did_not_compare(self):
        import contextlib
        import io
        import oracle_compare
        fixture = self.ROOT / "fixtures/haskell-state-12.0/dijkstra-341"
        reference = ledger.reduced(fixture, layout=ledger.Layout.NODE_12_0)
        with tempfile.TemporaryDirectory() as t:
            root = pathlib.Path(t)
            row = {"projection": ledger.PROJECTION, "epoch": 1, "slot": 341, "hash": "aa", "era": "dijkstra", "utxoSize": 14}
            for directory in ("ref", "dump"):
                (root / directory).mkdir()
                (root / directory / f"{341:012d}-aa.json").write_text(json.dumps(reference))
            (root / "ref" / "index.jsonl").write_text(json.dumps(row) + "\n")
            scala = root / "dump" / f"{341:012d}-aa.json"
            scala.write_text(json.dumps({k: v for k, v in reference.items() if k not in ("era", "notProjected")}))
            for command in (["compare", str(fixture), str(scala), "--reference-build", "12.0"],
                            ["diff", "--reference", str(root / "ref"), "--dump", str(root / "dump"), "--results",
                             str(root / "results.json")]):
                out = io.StringIO()
                with self.subTest(command[0]), contextlib.redirect_stdout(out), \
                        unittest.mock.patch.object(sys, "argv", ["oracle_compare.py", *command]), \
                        self.assertRaises(SystemExit) as ended:
                    oracle_compare.main()
                said = json.loads(out.getvalue())
                self.assertEqual((ended.exception.code, said["notProjected"]), (0, reference["notProjected"]))
                self.assertEqual(said["neverCompared"], compare.never_compared())


class CompareDirsTest(unittest.TestCase):
    def corpus(self, epochs=(1, 2)):
        root = pathlib.Path(self.enterContext(tempfile.TemporaryDirectory()))
        ref, dump = root / "ref", root / "dump"
        ref.mkdir()
        dump.mkdir()
        rows = []
        for epoch in epochs:
            h, slot = f"{epoch:064x}", epoch * 100
            row = {"projection": ledger.PROJECTION, "epoch": epoch, "slot": slot, "hash": h, "era": "babbage", "utxoSize": 1}
            rows.append(row)
            name = f"{slot:012d}-{h}.json"
            (ref / name).write_text(json.dumps({"treasury": epoch, "era": "babbage"}))
            (dump / name).write_text(json.dumps({"treasury": epoch}))
        (ref / "index.jsonl").write_text("".join(json.dumps(r) + "\n" for r in rows))
        return ref, dump, root / "results.json"

    def test_complete_requires_nonempty_unique_reference_and_expected_count(self):
        for epochs, expected, complete in (((1, 2), 2, True), ((), None, False),
                                           ((1, 1), None, False), ((1, 2), 3, False)):
            with self.subTest(epochs=epochs, expected=expected):
                ref, dump, result = self.corpus(epochs)
                summary = compare.compare_dirs(ref, dump, result, expected)
                self.assertEqual(summary["complete"], complete)
                self.assertEqual(summary["duplicateEpochs"], len(epochs) - len(set(epochs)))

    def test_projections_of_another_version_are_refused(self):
        with tempfile.TemporaryDirectory() as t:
            root = pathlib.Path(t)
            row = {"epoch": 1, "slot": 100, "hash": "aa", "era": "babbage", "utxoSize": 1}
            for version in ({}, {"projection": ledger.PROJECTION - 1}):
                (root / "index.jsonl").write_text(json.dumps({**row, **version}) + "\n")
                for use in (lambda: compare.compare_dirs(root, root, root / "results.json"), lambda: reference.Index(root)):
                    with self.subTest(version), self.assertRaisesRegex(ledger.OldProjection, "regenerate them"):
                        use()
            now = json.dumps({**row, "projection": ledger.PROJECTION}) + "\n"
            (root / "index.jsonl").write_text(json.dumps(row) + "\n" + now)
            with self.assertRaises(ledger.OldProjection):
                reference.Index(root)
            (root / "index.jsonl").write_text(now)
            self.assertEqual(list(reference.Index(root).rows), [1])

    def test_complete_rejects_missing_or_wrong_block_even_when_projection_matches(self):
        for wrong_hash in (False, True):
            with self.subTest(wrong_hash=wrong_hash):
                ref, dump, result = self.corpus()
                target = dump / f"{200:012d}-{2:064x}.json"
                if wrong_hash:
                    target.rename(dump / f"{200:012d}-{3:064x}.json")
                else:
                    target.unlink()
                self.assertFalse(compare.compare_dirs(ref, dump, result)["complete"])

    def test_cli_strict_mode_rejects_incomplete_capture_and_accepts_complete_capture(self):
        ref, dump, result = self.corpus()
        command = [sys.executable, str(pathlib.Path(__file__).resolve().parents[1] / "oracle_compare.py"),
                   "diff", "--reference", str(ref), "--dump", str(dump), "--results", str(result)]
        target = dump / f"{200:012d}-{2:064x}.json"
        content = target.read_text()
        target.unlink()
        self.assertEqual(subprocess.run(command, capture_output=True).returncode, 0)
        self.assertEqual(subprocess.run(command + ["--require-complete"], capture_output=True).returncode, 1)
        target.write_text(content)
        self.assertEqual(subprocess.run(command + ["--expected-epochs", "2"], capture_output=True).returncode, 0)
        self.assertEqual(subprocess.run(command + ["--expected-epochs", "3"], capture_output=True).returncode, 1)

    def test_pairs_by_block_and_reports_waiting_and_mismatches(self):
        import json
        import tempfile
        with tempfile.TemporaryDirectory() as t:
            t = pathlib.Path(t)
            ref, dump = t / "ref", t / "dump"
            ref.mkdir()
            dump.mkdir()
            rows = []
            for epoch, slot, treasury in ((1, 100, 5), (2, 200, 6), (3, 300, 7)):
                h = f"{epoch:064x}"
                rows.append({"projection": ledger.PROJECTION, "epoch": epoch, "slot": slot, "hash": h, "era": "babbage", "utxoSize": 1})
                (ref / f"{slot:012d}-{h}.json").write_text(json.dumps({"treasury": treasury, "era": "babbage"}))
            (ref / "index.jsonl").write_text("".join(json.dumps(r) + "\n" for r in rows))
            (dump / f"{100:012d}-{1:064x}.json").write_text(json.dumps({"treasury": 5, "format": "f"}))
            (dump / f"{200:012d}-{2:064x}.json").write_text(json.dumps({"treasury": 99}))
            summary = compare.compare_dirs(ref, dump, t / "results.json")
            self.assertEqual((summary["compared"], summary["matched"], summary["mismatched"],
                              summary["waitingForScala"]), (2, 1, 1, 1))
            self.assertEqual(summary["firstMismatch"]["epoch"], 2)
            self.assertEqual(summary["firstMismatch"]["differences"][0]["path"], "/treasury")
            self.assertFalse(summary["complete"])



class DockerLaunchTest(unittest.TestCase):
    """db-analyser's `docker run`: as before by default, isolated and fully validating when asked."""
    ARGS = ["--db", "/db", "--store-ledger", "302"]

    def test_the_default_adds_neither_option(self):
        argv = reference.docker_launch("/cfg", "/chain", "/source", 2, "4g", "dba")(self.ARGS)
        self.assertNotIn("--network", argv)
        self.assertNotIn("--full-ledger-validation", argv)
        self.assertEqual(argv[argv.index(reference.REFERENCE_IMAGE) + 1:], self.ARGS)

    def test_network_none_goes_to_docker_and_full_validation_to_db_analyser(self):
        argv = reference.docker_launch("/cfg", "/chain", "/source", 2, "4g", "dba", network_none=True,
                                       full_ledger_validation=True)(self.ARGS)
        image = argv.index(reference.REFERENCE_IMAGE)
        network = argv.index("--network")
        self.assertLess(network, image, "--network is an option of `docker run`")
        self.assertEqual(argv[network + 1], "none")
        self.assertEqual(argv[image + 1:], self.ARGS + ["--full-ledger-validation"])

    def test_a_given_analyser_is_mounted_and_run_instead_of_the_images(self):
        release = analyse.ANALYSERS[analyse.NodeBuild.RELEASE_11_2]
        own = reference.docker_launch("/cfg", "/chain", "/source", 2, "4g", "dba")(self.ARGS)
        argv = reference.docker_launch("/cfg", "/chain", "/source", 2, "4g", "dba", release=release,
                                       analyser="/a/db")(self.ARGS)
        self.assertEqual(own[own.index("--entrypoint") + 1], "db-analyser")
        self.assertEqual(argv[argv.index("--entrypoint") + 1], analyse.GIVEN)
        self.assertIn(f"/a/db:{analyse.GIVEN}:ro", argv)

    def test_the_reference_command_passes_both_options_on(self):
        import contextlib
        import io
        import oracle_compare
        seen = {}

        def run(*args, **options):
            seen.update(options)
            return {}
        command = ["oracle_compare.py", "reference", "--config", "c", "--db", "d", "--work", "w", "--out", "o",
                   "--epoch-slots", "500"]
        saved_run, saved_argv = oracle_compare.reference.run, sys.argv
        oracle_compare.reference.run = run
        try:
            for extra, expected in (([], False),
                                    (["--network-none", "--full-ledger-validation", "--threshold", "1"], True)):
                with self.subTest(extra=extra):
                    seen.clear()
                    sys.argv = command + extra
                    with contextlib.redirect_stdout(io.StringIO()):
                        oracle_compare.main()
                    self.assertEqual((seen["network_none"], seen["full_ledger_validation"]), (expected, expected))
                    self.assertEqual(seen["threshold"], 1.0 if expected else None)
        finally:
            oracle_compare.reference.run, sys.argv = saved_run, saved_argv

if __name__ == "__main__":
    unittest.main()
