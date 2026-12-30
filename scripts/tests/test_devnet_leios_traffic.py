# SPDX-License-Identifier: Apache-2.0
"""Unit tests for the reference-only `leios-traffic` scenario (`devnet/scenarios/leios_traffic.py`, #73): the Leios
timing of the genesis spec, the registration and load commands, the reading of Leios headers and certificates, the
judge and the trace counts. No Docker.

Run from the repository root:  python3 -m unittest discover -s scripts/tests -v
"""
import contextlib
import io
import itertools
import json
import pathlib
import re
import sqlite3
import sys
import tempfile
import unittest
from unittest import mock
from unittest.mock import patch

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from devnet import cbor, cborspan, cli, dijkstra, util  # noqa: E402
from devnet.scenarios import leios_traffic as lt  # noqa: E402

TESTNET_DIJKSTRA = {"leiosAnnouncementPeriodLength": 1000, "leiosVotePeriodLength": 4000,
                    "leiosDiffusionPeriodLength": 7000, "leiosCommitteeSize": 900, "minPoolMargin": 0.015}


def leios_block(block_no, slot, prev, announces=None, signers=None, tag=8):
    """A `[tag, block]` with a 12-field header body: `announces` an EB hash, `signers` the certificate's bitfield."""
    body = [block_no, slot, prev, b"i" * 32, b"v" * 32, [b"o" * 64, b"r" * 80], 0, b"h" * 32,
            [b"k" * 32, 0, 0, b"s" * 64], [12, 0], signers is not None,
            None if announces is None else [announces, 70]]
    cert = None if signers is None else [signers, b"g" * 48]
    return cbor.enc([tag, [[body, b"x" * 448], [[], cert, None]]])


def header_digests(raw):
    """The digests of a block's whole header, which named a Dijkstra block before rc-2026w49, and of its header body's
    bytes followed by its raw KES signature, which names one from rc-2026w49."""
    block = cborspan.children(raw, 0)[1]
    header = cborspan.children(raw, block[0])[0]
    body, signature = cborspan.children(raw, header[0])[:2]
    return (lt.blake2b_256(raw[header[0]:header[1]]),
            lt.blake2b_256(raw[body[0]:body[1]] + cborspan.payload(raw, signature)))


def chain(*blocks):
    """Described blocks from (announces, signers) pairs, each extending the one before."""
    out, prev = [], None
    for n, (announces, signers) in enumerate(blocks):
        described = lt.describe_leios_block(leios_block(n, 10 * n, prev, announces, signers))
        out.append(described)
        prev = bytes.fromhex(described["hash"])
    return out


class TimingTest(unittest.TestCase):
    def test_the_periods_are_the_testnets_in_slots(self):
        spec = lt.dijkstra_spec(TESTNET_DIJKSTRA, 1, 0.1)
        self.assertEqual([spec[k] for k in lt.LEIOS_PERIODS], [100, 400, 700])
        self.assertEqual(spec["leiosCommitteeSize"], 900, "the other parameters are the testnet's")
        self.assertEqual(TESTNET_DIJKSTRA["leiosVotePeriodLength"], 4000, "the input is not changed")

    def test_the_certification_gap_is_the_testnets_14_slots(self):
        self.assertEqual(lt.certification_gap(TESTNET_DIJKSTRA, 1), 14)
        self.assertEqual(lt.certification_gap(lt.dijkstra_spec(TESTNET_DIJKSTRA, 1, 0.1), 0.1), 14)
        self.assertEqual(lt.certification_gap(lt.dijkstra_spec(TESTNET_DIJKSTRA, 1, 0.2), 0.2), 14)

    def test_the_gap_rounds_a_part_slot_up(self):
        self.assertEqual(lt.certification_gap(TESTNET_DIJKSTRA, 1.5), 10, "14,000 ms in 1,500 ms slots")

    def test_the_slot_length_is_whole_milliseconds_cut_down(self):
        # 1,509 ms of periods in slots of 100 ms, not 101 (`slotLengthToMillisec` truncates)
        self.assertEqual(lt.certification_gap(lt.dijkstra_spec(TESTNET_DIJKSTRA, 1, 0.1006), 0.1006), 15)

    def test_half_the_announcements_are_certifiable_at_the_testnets_f(self):
        self.assertAlmostEqual(lt.certifiable_share(0.05, 14), 0.513, places=3)
        self.assertLess(lt.certifiable_share(0.2, 140), 1e-12, "up-dijkstra's f with the testnet's periods")

    def test_existing_pools_seat_their_keys_at_the_boundary_selected_by_the_node_revision(self):
        self.assertEqual(lt.committee_delay("78843ec2cf0b43fd323387224c60df66acc636c5"), 2)
        self.assertEqual(lt.committee_delay(dijkstra.LEIOS_NODE_REVISION), 3)
        for revision in dijkstra.RELEASE_BUILDS:
            self.assertEqual(lt.committee_delay(revision), 3)
            self.assertTrue(lt.leios_traces.translates(revision))
            self.assertFalse(lt.samples_adaptive_endorsements(revision))


class LoadTest(unittest.TestCase):
    def test_the_rb_holds_the_body_less_its_fixed_overhead(self):
        self.assertEqual(lt.rb_capacity({"maxBlockBodySize": 90112}), 89088)

    def test_the_padding_stays_inside_the_transaction_size(self):
        metadata = lt.padding_metadata(14000)
        strings = metadata["674"]["msg"]
        self.assertTrue(all(len(s.encode()) == 64 for s in strings), "a metadatum string holds 64 bytes")
        self.assertLess(len(cbor.enc(strings)), 14000)
        self.assertGreater(len(cbor.enc(strings)), 13000)

    def test_a_wave_tops_the_mempool_up_to_the_target(self):
        self.assertEqual(lt.wave_size(0, 133632, 14000, 400), 10)
        self.assertEqual(lt.wave_size(120000, 133632, 14000, 400), 1)
        self.assertEqual(lt.wave_size(133632, 133632, 14000, 400), 0)
        self.assertEqual(lt.wave_size(0, 133632, 14000, 3), 3, "no more than are left")

    def test_the_run_reads_the_submission_helper_not_a_local_of_its_name(self):
        # a local of `_drive` named as the helper made every run fail before its first submission
        self.assertIn("submission_outcomes", lt._drive.__code__.co_names)
        self.assertNotIn("submission_outcomes", lt._drive.__code__.co_varnames)

    def test_each_input_line_makes_one_signed_load_transaction(self):
        script = lt.load_txs_script("addr", 900000)
        self.assertTrue(script.startswith("while read i txin; do "))
        self.assertIn(f"--tx-out addr+{lt.FAN_OUT_LOVELACE - 900000} --fee 900000", script)
        self.assertIn(f"--out-file {lt.LOAD}/t$i.tx || exit 1; done < {lt.LOAD}/inputs", script)

    def test_the_fan_outs_cover_the_load(self):
        self.assertEqual(lt.fan_out_plan(400, 200), [200, 200])
        self.assertEqual(lt.fan_out_plan(450, 200), [200, 200, 50])

    def test_a_fan_out_keeps_its_change_and_refuses_too_little(self):
        command, change = lt.fan_out_command(0, "aa#0", 10 * lt.FAN_OUT_LOVELACE, "addr", 2, 1_000_000)
        self.assertEqual(change, 8 * lt.FAN_OUT_LOVELACE - 1_000_000)
        self.assertEqual(command.count(f"--tx-out addr+{lt.FAN_OUT_LOVELACE}"), 2)
        self.assertIn(f"--tx-out addr+{change} --fee 1000000", command)
        with self.assertRaises(ValueError):
            lt.fan_out_command(0, "aa#0", 2 * lt.FAN_OUT_LOVELACE, "addr", 2, 1)


class RegistrationTest(unittest.TestCase):
    def test_the_certificate_carries_the_bls_key_and_the_minimum_cost_and_margin(self):
        command = lt.registration_certificate_command(2, 170000000, 0.015)
        for part in ("cardano-cli dijkstra stake-pool registration-certificate", "--pool-cost 170000000",
                     "--pool-margin 0.015", "--bls-signing-key-file /work/env/pools-keys/pool2/bls.skey",
                     "--cold-verification-key-file /work/env/pools-keys/pool2/cold.vkey",
                     "--vrf-verification-key-file /work/env/pools-keys/pool2/vrf.vkey"):
            self.assertIn(part, command)

    def test_an_undelegated_pool_has_every_key_its_registration_names(self):
        made = lt.undelegated_pool_keys_command(6)
        named = set(re.findall(r"/pools-keys/pool6/\S+", lt.registration_certificate_command(6, 0, 0)
                               + " " + lt.registration_tx_command(6, "aa#0", "addr")))
        self.assertEqual(len(named), 6)
        for file in named:
            self.assertIn(file, made)

    def test_the_transaction_is_witnessed_by_every_cold_and_reward_key(self):
        command = lt.registration_tx_command(3, "aa#0", "addr")
        self.assertEqual(command.count("--certificate-file"), 3)
        self.assertIn("--witness-override 7", command)
        for n in (1, 2, 3):
            self.assertIn(f"pool{n}/cold.skey", command)
            self.assertIn(f"pool{n}/staking-reward.skey", command)

    def test_the_node_is_given_its_bls_key(self):
        command = dijkstra.node_command(2, "/work/env/pools-keys/pool2/bls.skey")
        self.assertIn("--shelley-bls-key /work/env/pools-keys/pool2/bls.skey ", command)
        self.assertNotIn("--shelley-bls-key", dijkstra.node_command(2))


class BlockTest(unittest.TestCase):
    def test_a_captured_dijkstra_block_announces_nothing(self):
        rows = [r.split("\t") for r in (util.REPO / "fixtures/dijkstra-devnet/blocks.tsv").read_text().splitlines()[1:]]
        raws = [bytes.fromhex(r[4]) for r in rows]
        described = [lt.describe_leios_block(raw) for raw in raws]
        digests = [header_digests(raw) for raw in raws]
        self.assertEqual([whole for whole, _ in digests], [r[3] for r in rows], "the capture predates rc-2026w49")
        self.assertEqual([d["hash"] for d in described],
                         [own if d["era"] == "dijkstra" else whole for d, (whole, own) in zip(described, digests)])
        self.assertTrue(all(d["prevHash"] == r[3] for r, d in zip(rows, described[1:])))
        dijkstra_blocks = [d for d in described if d["era"] == "dijkstra"]
        self.assertTrue(dijkstra_blocks)
        self.assertTrue(all(d["announces"] is None and not d["certifies"] for d in dijkstra_blocks))

    def test_an_announcement_and_a_certificate_are_read(self):
        announcing, certifying = chain((b"e" * 32, None), (None, b"\x0f\x01"))
        self.assertEqual((announcing["announces"], announcing["ebSize"]), ((b"e" * 32).hex(), 70))
        self.assertFalse(announcing["certifies"])
        self.assertEqual((certifying["certifies"], certifying["signers"]), (True, 5))
        self.assertEqual(certifying["prevHash"], announcing["hash"])

    def test_a_header_that_disagrees_with_its_body_is_refused(self):
        raw = leios_block(1, 1, None, None, b"\x01").replace(b"\xf5", b"\xf4", 1)
        with self.assertRaises(ValueError):
            lt.describe_leios_block(raw)


class JudgeTest(unittest.TestCase):
    EB = b"e" * 32

    def test_an_announcement_certified_by_its_child_on_every_node_passes(self):
        blocks = chain((None, None), (self.EB, None), (None, b"\x0f"), (None, None))
        verdict = lt.judge({1: blocks, 2: blocks[:3]}, {1: {(10, self.EB.hex())}, 2: {(10, self.EB.hex())}},
                           {1: {"LeiosVoted": 2}, 2: {"LeiosVoted": 2}})
        self.assertTrue(verdict["pass"], verdict["problems"])
        self.assertEqual((verdict["commonBlocks"], verdict["announcingBlocks"], verdict["certifyingBlocks"]), (3, 1, 1))
        self.assertEqual((verdict["votesCast"], verdict["certificateSigners"]), (4, 4))
        self.assertEqual(verdict["certified"][0]["gapSlots"], 10)

    def test_fewer_certificates_than_asked_for_fail(self):
        blocks = chain((None, None), (self.EB, None), (None, b"\x0f"), (None, None))
        verdict = lt.judge({1: blocks, 2: blocks}, {1: {(10, self.EB.hex())}, 2: {(10, self.EB.hex())}},
                           {1: {"LeiosVoted": 2}, 2: {"LeiosVoted": 2}}, certificates=3)
        self.assertFalse(verdict["pass"])
        self.assertTrue(any("fewer than the 3 asked for" in p for p in verdict["problems"]), verdict["problems"])

    def test_a_certificate_only_one_node_holds_fails(self):
        blocks = chain((self.EB, None), (None, b"\x0f"))
        verdict = lt.judge({1: blocks, 2: blocks[:1]})
        self.assertFalse(verdict["pass"])
        self.assertIn("no block every node holds certifies an endorser block", verdict["problems"])

    def test_chains_that_differ_fail(self):
        verdict = lt.judge({1: chain((self.EB, None), (None, b"\x0f")), 2: chain((None, None))})
        self.assertFalse(verdict["pass"])
        self.assertIn("node 2's immutable chain is not a prefix of the longest", verdict["problems"])

    def test_a_missing_closure_or_no_votes_fails(self):
        blocks = chain((self.EB, None), (None, b"\x0f"))
        verdict = lt.judge({1: blocks, 2: blocks}, {1: {(0, self.EB.hex())}, 2: set()}, {1: {}, 2: {}})
        self.assertFalse(verdict["pass"])
        self.assertEqual(len(verdict["problems"]), 2, verdict["problems"])

    def test_a_closure_held_for_another_announcement_of_the_same_endorser_block_fails(self):
        blocks = chain((self.EB, None), (self.EB, None), (None, b"\x0f"))
        voted = {1: {"LeiosVoted": 2}}
        self.assertTrue(lt.judge({1: blocks}, {1: {(10, self.EB.hex())}}, voted)["pass"])
        verdict = lt.judge({1: blocks}, {1: {(0, self.EB.hex())}}, voted)
        self.assertEqual(verdict["problems"], [f"the closure of certified EB {self.EB.hex()[:16]} of slot 10 is not in "
                                               "the LeiosDB of nodes [1]"])

    def test_the_store_is_read_by_slot_and_hash_and_a_closure_is_held_when_every_marker_is_set(self):
        with tempfile.TemporaryDirectory() as d:
            partition = pathlib.Path(d) / "leios.vol.db"
            with contextlib.closing(sqlite3.connect(partition)) as connection:
                connection.execute("CREATE TABLE ebs (ebSlot INTEGER NOT NULL, ebHashBytes BLOB NOT NULL, "
                                   "txWritten BLOB NOT NULL, PRIMARY KEY (ebSlot, ebHashBytes))")
                connection.executemany("INSERT INTO ebs VALUES (?, ?, ?)",
                                       [(10, self.EB, b"\x01\x01"), (20, self.EB, b"\x01\x00")])
                connection.commit()
            self.assertEqual(lt.closures_in(partition), {(10, self.EB.hex())})

    def test_no_announcement_fails(self):
        verdict = lt.judge({1: chain((None, None))})
        self.assertIn("no block every node holds announces an endorser block", verdict["problems"])


class TraceTest(unittest.TestCase):
    def test_leios_kinds_and_not_voted_reasons_are_counted(self):
        lines = [json.dumps({"ns": "Consensus.LeiosKernel", "data": {"kind": "LeiosVoted"}}),
                 json.dumps({"ns": "Consensus.LeiosKernel", "data": {"kind": "LeiosVoted"}}),
                 json.dumps({"data": {"kind": "LeiosNotVoted", "reason": "TooLate"}}),
                 json.dumps({"data": {"kind": "TraceAddBlockEvent"}}), "not json", "[]"]
        kinds, reasons = lt.trace_kinds(lines, False)
        self.assertEqual(kinds, {"LeiosVoted": 2, "LeiosNotVoted": 1})
        self.assertEqual(reasons, {"TooLate": 1})


class EbOutcomeTest(unittest.TestCase):
    # rc-2026w49 lines (cardano-node 2d43d1c5), trimmed to their data
    LINES = [
        {"kind": "LeiosBlockAcquired", "ebHash": "aa", "ebSlot": 3209, "bodyAgeSeconds": 0.04},
        {"kind": "LeiosBlockTxsAcquired", "ebHash": "aa", "ebSlot": 3209, "closureAgeSeconds": 0.04},
        {"kind": "LeiosEbValidated", "ebHash": "aa", "ebSlot": 3209, "applied": 0, "reapplied": 4},
        {"kind": "LeiosNotVoted", "ebHash": "aa", "ebSlot": 3209, "reason": "TipDoesNotAnnounce"},
        {"kind": "LeiosAdaptiveEb", "ebHash": "aa", "ebSlot": 3209, "certifiable": False, "ebCapacityScale": 1,
         "missedQuorum": False},
        {"kind": "LeiosVoted", "ebHash": "bb", "ebSlot": 3224, "vote": {"rbHash": "cc", "voterId": 1}},
        {"kind": "LeiosNotVoted", "ebHash": "dd", "ebSlot": 2458, "reason": "Superseded (SlotNo 2458)"},
        {"kind": "LeiosAdaptiveEb", "ebHash": "bb", "ebSlot": 3224, "certifiable": True, "ebCapacityScale": 1,
         "missedQuorum": False},
    ]

    def test_each_endorser_blocks_traces_are_gathered(self):
        lines = [json.dumps({"ns": "Consensus.LeiosKernel", "data": d}) for d in self.LINES] + ["not json", "[]"]
        out = lt.eb_outcomes(lines, False)
        self.assertEqual(out[(3209, "aa")], {"acquired": True, "txsAcquired": True, "validated": True,
                                             "votedFor": set(), "notVoted": ["TipDoesNotAnnounce"],
                                             "certifiable": False})
        self.assertEqual((out[(3224, "bb")]["votedFor"], out[(3224, "bb")]["certifiable"],
                          out[(3224, "bb")]["acquired"]), ({"cc"}, True, False))
        self.assertEqual(out[(2458, "dd")]["notVoted"], ["Superseded"])


class ProgressTest(unittest.TestCase):
    def test_the_uniq_counts_of_the_logs_are_read(self):
        text = '      7 "kind":"LeiosBlockCertified"\n     35 "kind":"LeiosVoted"\n'
        self.assertEqual(lt.kind_counts(text, False), {"LeiosBlockCertified": 7, "LeiosVoted": 35})
        self.assertEqual(lt.kind_counts("", False), {})

    def test_rc_2026w50s_matches_count_as_their_kinds_only_for_its_revision(self):
        # an rc-2026w49 node traces `Forge.Loop.ForgedEndorserBlock` and a `Voted` beside its own kinds
        text = ('      2 "kind":"LeiosBlockForged"\n      2 "kind":"TraceForgedEndorserBlock"\n'
                '      9 "kind":"Voted"\n      1 "certifiedEndorserBlock"\n')
        self.assertEqual(lt.kind_counts(text, False), {"LeiosBlockForged": 2})
        self.assertEqual(lt.kind_counts(text, True), {"LeiosBlockForged": 4, "LeiosVoted": 9, "LeiosBlockCertified": 1})

    def test_the_command_counts_the_three_progress_kinds_of_every_log(self):
        self.assertIn("/work/node*.log", lt.KIND_COUNT_COMMAND)
        for kind in ("BlockForged", "BlockCertified", "Voted"):
            self.assertIn(kind, lt.KIND_COUNT_COMMAND)


class VotingTest(unittest.TestCase):
    """`--follow-vote`: the follower's own votes, the reference nodes that counted them, and the verdict."""

    events = [{"event": "leiosVoted", "ebHash": "ea", "ebSlot": 10, "rbHash": "aa", "seat": 4},
              {"event": "leiosVoteAcquired", "connection": None, "rbHash": "aa", "seat": 4},
              {"event": "leiosVoted", "ebHash": "eb", "ebSlot": 11, "rbHash": "bb", "seat": 4},
              {"event": "leiosVoteAcquired", "connection": None, "rbHash": "bb", "seat": 4},
              # a peer's vote the follower counted
              {"event": "leiosVoteAcquired", "connection": 3, "rbHash": "aa", "seat": 1},
              # decided, then not added: never relayed
              {"event": "leiosVoted", "ebHash": "ed", "ebSlot": 12, "rbHash": "dd", "seat": 4},
              {"event": "leiosNotVoted", "ebHash": "ed", "ebSlot": 12, "reason": "VoteNotAdded ArrivedTooLate"},
              {"event": "leiosNotVoted", "ebHash": "cc", "ebSlot": 3, "reason": "tooLate"}]

    def test_the_followers_votes_are_those_its_vote_state_counted(self):
        self.assertEqual(lt.follower_votes(self.events), {("aa", 4), ("bb", 4)})

    def test_a_vote_decided_and_not_added_is_no_vote_to_relay(self):
        refused = [{"event": "leiosVoted", "ebHash": "ed", "ebSlot": 12, "rbHash": "dd", "seat": 4},
                   {"event": "leiosNotVoted", "ebHash": "ed", "ebSlot": 12, "reason": "VoteNotAdded ArrivedTooLate"}]
        cast = lt.follower_votes(refused)
        self.assertEqual(cast, set())
        self.assertEqual(lt.voting_verdict(cast, {1: 0, 2: 0})["verdict"], "incomplete")

    def test_a_reference_node_counted_only_the_votes_it_acquired_of_the_follower(self):
        def line(rb, voter, kind="LeiosVoteAcquired"):
            return json.dumps({"data": {"kind": kind, "vote": {"rbHash": rb, "voterId": voter}}})
        lines = [line("aa", 4), line("aa", 4), line("aa", 1), line("bb", 4, kind="LeiosVoted"), "not json"]
        self.assertEqual(lt.acquired_votes(lines, {("aa", 4), ("bb", 4)}, False), 1)

    def test_no_vote_is_incomplete_and_no_vote_acquired_fails(self):
        self.assertEqual(lt.voting_verdict(set(), {1: 0})["verdict"], "incomplete")
        self.assertEqual(lt.voting_verdict({("aa", 4)}, {1: 0, 2: 0})["verdict"], "failed")
        self.assertEqual(lt.voting_verdict({("aa", 4)}, {1: 0, 2: 1}), {"verdict": "passed", "problems": []})

    def test_with_quiet_pools_every_certificate_must_count_the_followers_seat(self):
        cast, acquired = {("aa", 4)}, {1: 1}
        self.assertEqual(lt.voting_verdict(cast, acquired, 2, 0)["verdict"], "passed")
        self.assertEqual(lt.voting_verdict(cast, acquired, 2, 1, needed=True)["verdict"], "failed")
        self.assertEqual(lt.voting_verdict(cast, acquired, 0, 0, needed=True)["verdict"], "incomplete")
        self.assertEqual(lt.voting_verdict(cast, acquired, 2, 2, needed=True)["verdict"], "passed")

    def test_a_certificates_seats_are_its_set_bits_most_significant_first(self):
        self.assertEqual(lt.signer_seats(bytes([0b10100000, 0b00000001])), [0, 2, 15])
        chain = [{"certifies": True, "signerSeats": [0, 1, 2, 3]}, {"certifies": True, "signerSeats": [0, 4]},
                 {"certifies": False, "signerSeats": None}]
        self.assertEqual((lt.certified_with(chain, [4]), lt.certified_with(chain, [5])), (1, 0))

    def test_the_voters_listener_is_a_further_local_root(self):
        roots = dijkstra.topology(2, 3, (lt.VOTER_PORT,))["localRoots"][0]
        self.assertEqual([a["port"] for a in roots["accessPoints"]], [3001, 3003, lt.VOTER_PORT])
        self.assertEqual(roots["valency"], 3)


class ForgingTest(unittest.TestCase):
    """`--follow-forge`: the follower's ranking, endorser and certifying blocks on every reference node's chain."""

    @staticmethod
    def block(no, era="dijkstra", announces=None, certifies=False, prev=None):
        return {"era": era, "blockNo": no, "slot": 10 * no, "hash": f"h{no}", "prevHash": prev,
                "announces": announces, "ebSize": 1 if announces else None, "certifies": certifies,
                "signers": 4 if certifies else None}

    def chains(self):
        chain = [self.block(1, era="conway"), self.block(2, announces="e2"), self.block(3, certifies=True, prev="h2"),
                 self.block(4)]
        return {1: chain, 2: chain[:3]}

    events = [{"event": "forged", "hash": "h2", "slot": 20}, {"event": "forged", "hash": "h3", "slot": 30},
              {"event": "leiosBlockForged", "slot": 20, "hash": "e2"}, {"event": "leiosBlockCertified", "atSlot": 30},
              {"event": "leiosVoted", "vote": {"rbHash": "h2", "voterId": 4}}]

    @staticmethod
    def outcome(voted=True, not_voted=(), acquired=True, certifiable=True, block="h2"):
        """One reference node's `eb_outcomes` entry for an endorser block, voted for as announced by `block`."""
        return {"acquired": acquired, "txsAcquired": acquired, "validated": voted,
                "votedFor": {block} if voted else set(), "notVoted": list(not_voted), "certifiable": certifiable}

    def outcomes(self, **outcome):
        """Both nodes' traces of the follower's endorser block e2, at its point: block 2's slot, 20."""
        return {1: {(20, "e2"): self.outcome(**outcome)}, 2: {(20, "e2"): self.outcome(**outcome)}}

    def test_the_followers_blocks_on_every_chain_with_the_closure_everywhere_pass(self):
        verdict = lt.forging_verdict(self.chains(), {1: {(20, "e2")}, 2: {(20, "e2")}}, self.events, self.outcomes())
        self.assertEqual(verdict["verdict"], "passed", verdict)
        self.assertEqual((verdict["dijkstraOnChain"], verdict["endorserBlocksCertified"],
                          verdict["endorserBlocksEverywhere"], verdict["certifyingOnChain"]), (2, 1, 1, 1))
        self.assertEqual(verdict["lines"], {"forged": 2, "leiosBlockForged": 1, "leiosBlockCertified": 1,
                                            "leiosVoted": 1})

    def test_a_certified_closure_one_node_lacks_fails(self):
        verdict = lt.forging_verdict(self.chains(), {1: {(20, "e2")}, 2: set()}, self.events, self.outcomes())
        self.assertEqual(verdict["verdict"], "failed")
        self.assertIn("not in the LeiosDB of reference nodes [2]", verdict["problems"][0])

    def test_a_closure_held_at_another_slot_is_not_the_followers(self):
        verdict = lt.forging_verdict(self.chains(), {1: {(20, "e2")}, 2: {(40, "e2")}}, self.events, self.outcomes())
        self.assertEqual(verdict["problems"], ["the closure of the follower's certified endorser block e2 of slot 20 "
                                               "is not in the LeiosDB of reference nodes [2]"])

    def uncertified(self):
        """The chains with the certifying block a plain block: the follower's endorser block is not certified, and
        no LeiosDB keeps its closure."""
        chains = {n: [dict(b, certifies=False, signers=None) for b in c] for n, c in self.chains().items()}
        events = [e for e in self.events if e["event"] != "leiosBlockCertified"]
        return chains, events

    def test_an_uncertifiable_endorser_block_needs_no_closure_and_is_incomplete_not_a_pass(self):
        # the reference drops an uncertified endorser block's closure (LeiosAdaptiveEb certifiable:false)
        chains, events = self.uncertified()
        verdict = lt.forging_verdict(chains, {1: set(), 2: set()}, events, self.outcomes(certifiable=False))
        self.assertEqual(verdict["verdict"], "incomplete", verdict)
        self.assertIn("none of the follower's 1 endorser blocks on the chain was certifiable: each next block came "
                      "inside the certification gap", verdict["problems"])

    def test_a_certifiable_endorser_block_before_the_committee_is_seated_is_incomplete(self):
        # every voter has no seat yet (NotOnCommittee): a next block late enough makes no certificate
        chains, events = self.uncertified()
        verdict = lt.forging_verdict(chains, {1: set(), 2: set()}, events,
                                     self.outcomes(voted=False, not_voted=["NotOnCommittee"], certifiable=True))
        self.assertEqual(verdict["verdict"], "incomplete", verdict)
        self.assertEqual(verdict["endorserBlocksCertifiable"], 0)

    def test_a_certifiable_endorser_block_left_uncertified_fails(self):
        chains, events = self.uncertified()
        verdict = lt.forging_verdict(chains, {1: set(), 2: set()}, events, self.outcomes(certifiable=True))
        self.assertEqual(verdict["verdict"], "failed")
        self.assertIn("though a reference node found 1 certifiable", verdict["problems"][0])

    def test_every_reference_node_acquires_and_votes_or_gives_a_reason_of_its_own(self):
        closures = {1: {(20, "e2")}, 2: {(20, "e2")}}
        for reason in ("TipDoesNotAnnounce", "Superseded", "NotOnCommittee", "TooLate"):
            verdict = lt.forging_verdict(self.chains(), closures, self.events,
                                         self.outcomes(voted=False, not_voted=[reason]))
            self.assertEqual(verdict["verdict"], "passed", (reason, verdict))
        for reason in ("EbInvalid", "Equivocated", "BodyUnavailable", "TxsUnavailable"):
            verdict = lt.forging_verdict(self.chains(), closures, self.events,
                                         self.outcomes(voted=False, not_voted=[reason]))
            self.assertEqual(verdict["verdict"], "failed", reason)
            self.assertIn(f"did not vote for the follower's endorser block e2: ['{reason}']", verdict["problems"][0])
        not_acquired = lt.forging_verdict(self.chains(), closures, self.events, self.outcomes(acquired=False))
        self.assertIn("did not acquire the body and the closure", not_acquired["problems"][0])
        # a node with no trace of the endorser block at all, and one that voted without validating it
        silent = lt.forging_verdict(self.chains(), closures, self.events, {1: {}, 2: self.outcomes()[2]})
        self.assertEqual(silent["verdict"], "failed")
        unvalidated = dict(self.outcome(), validated=False)
        self.assertEqual(lt.forging_verdict(self.chains(), closures, self.events,
                                            {1: {(20, "e2"): unvalidated}, 2: self.outcomes()[2]})["verdict"],
                         "failed")
        # a vote for another announcing block of the same endorser block is not one for the follower's
        elsewhere = {1: {(20, "e2"): self.outcome(block="h9")}, 2: self.outcomes()[2]}
        self.assertEqual(lt.forging_verdict(self.chains(), closures, self.events, elsewhere)["verdict"], "failed")

    def test_a_vote_does_not_mask_a_reason_that_indicts_the_endorser_block(self):
        for reason in ("EbInvalid", "Equivocated", "BodyUnavailable", "TxsUnavailable"):
            mixed = self.outcomes(not_voted=[reason])
            verdict = lt.forging_verdict(self.chains(), {1: {(20, "e2")}, 2: {(20, "e2")}}, self.events, mixed)
            self.assertEqual(verdict["verdict"], "failed", reason)

    def test_a_node_with_no_bls_key_needs_only_to_acquire(self):
        quiet = {1: {(20, "e2"): self.outcome(voted=False)}, 2: self.outcomes()[2]}
        closures = {1: {(20, "e2")}, 2: {(20, "e2")}}
        self.assertEqual(lt.forging_verdict(self.chains(), closures, self.events, quiet, voters=[2])["verdict"],
                         "passed")
        self.assertEqual(lt.forging_verdict(self.chains(), closures, self.events, quiet)["verdict"], "failed")
        unacquired = {1: {(20, "e2"): self.outcome(voted=False, acquired=False)}, 2: self.outcomes()[2]}
        self.assertEqual(lt.forging_verdict(self.chains(), closures, self.events, unacquired,
                                            voters=[2])["verdict"], "failed")

    def test_an_announcement_its_forge_traces_do_not_name_is_judged_and_fails(self):
        # the follower's block 4 announces e4, which no `leiosBlockForged` line names, and no node acquired
        chain = [self.block(1, era="conway"), self.block(2, announces="e2"), self.block(3, certifies=True, prev="h2"),
                 self.block(4, announces="e4", prev="h3")]
        events = self.events + [{"event": "forged", "hash": "h4", "slot": 40}]
        verdict = lt.forging_verdict({1: chain, 2: chain}, {1: {(20, "e2")}, 2: {(20, "e2")}}, events, self.outcomes())
        self.assertEqual(verdict["verdict"], "failed")
        self.assertIn("announces endorser block e4 at slot 40, which no endorser block it traced forging is",
                      verdict["problems"][0])

    def test_a_forge_trace_of_the_same_body_at_another_slot_names_no_announcement(self):
        elsewhere = [{**e, "slot": 10} if e["event"] == "leiosBlockForged" else e for e in self.events]
        verdict = lt.forging_verdict(self.chains(), {1: {(20, "e2")}, 2: {(20, "e2")}}, elsewhere, self.outcomes())
        self.assertEqual((verdict["verdict"], len(verdict["problems"])), ("failed", 1), verdict)
        self.assertIn("announces endorser block e2 at slot 20, which no endorser block it traced forging is",
                      verdict["problems"][0])

    def test_the_same_endorser_block_announced_again_later_does_not_stand_in_for_the_followers(self):
        # the follower's block 2 announces e2 at slot 20, uncertified; a reference block 4 announces the same body at
        # slot 40, and block 5 certifies it; only the later announcement has traces
        chain = [self.block(1, era="conway"), self.block(2, announces="e2"), self.block(3, prev="h2"),
                 self.block(4, announces="e2", prev="h3"), self.block(5, certifies=True, prev="h4")]
        later = {(40, "e2"): self.outcome(block="h4")}
        verdict = lt.forging_verdict({1: chain, 2: chain}, {1: {(20, "e2")}, 2: {(20, "e2")}},
                                     [e for e in self.events if e["event"] != "leiosBlockCertified"],
                                     {1: dict(later), 2: dict(later)})
        self.assertEqual(verdict["verdict"], "failed", verdict)
        self.assertEqual(verdict["endorserBlocksCertified"], 0)
        self.assertIn("did not acquire the body and the closure", verdict["problems"][0])

    def test_no_certifying_block_forged_is_incomplete_and_one_off_the_chain_fails(self):
        uncertified = [e for e in self.events if e["event"] != "leiosBlockCertified"]
        self.assertEqual(lt.forging_verdict(self.chains(), {1: {(20, "e2")}, 2: {(20, "e2")}}, uncertified,
                                            self.outcomes())["verdict"], "incomplete")
        lost = [e for e in self.events if e.get("hash") != "h3"]
        self.assertEqual(lt.forging_verdict(self.chains(), {1: {(20, "e2")}, 2: {(20, "e2")}}, lost, self.outcomes())["verdict"],
                         "failed")

    def test_the_reference_nodes_must_forge_the_certifying_blocks_asked_for(self):
        kinds = {1: {"LeiosBlockCertified": 1, "LeiosVoted": 3}, 2: {"LeiosVoted": 3}, 3: {"LeiosBlockCertified": 1}}
        self.assertEqual(lt.reference_certifying(kinds, 2), {"verdict": "passed", "forged": 2, "problems": []})
        # the follower's certifying block on the chain does not count: its log is not among the reference nodes'
        short = lt.reference_certifying({1: {"LeiosVoted": 3}, 2: {}}, 1)
        self.assertEqual((short["verdict"], short["forged"]), ("incomplete", 0))
        self.assertIn("fewer than the 1 asked for", short["problems"][0])

    def test_only_the_followers_certifying_block_on_the_chain_is_incomplete_not_a_pass(self):
        # the chain's one certifying block is the follower's: the chain judge passes it, the reference count does not
        chains = self.chains()
        self.assertTrue(lt.judge(chains, {1: {(20, "e2")}, 2: {(20, "e2")}}, certificates=1)["pass"])
        self.assertTrue(lt.forging_verdict(chains, {1: {(20, "e2")}, 2: {(20, "e2")}}, self.events,
                                           self.outcomes())["verdict"] == "passed")
        self.assertEqual(lt.reference_certifying({1: {"LeiosVoted": 2}, 2: {"LeiosVoted": 2}}, 1)["verdict"],
                         "incomplete")

    def test_a_lost_slot_battle_is_no_failure_of_a_forging_follower(self):
        kinds = lt.forging_severities({"didntAdoptBlock": "Error", "fatal": "Critical"})
        self.assertEqual(kinds, {"didntAdoptBlock": "Warning", "fatal": "Critical"})

    def test_the_forging_pools_node_is_not_started(self):
        calls = []
        args = type("A", (), {"name": "n", "pools": 3})()
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d)
            (root / "genesis").mkdir()
            with mock.patch.object(dijkstra, "in_ref"), mock.patch.object(dijkstra, "put_file"), \
                    mock.patch.object(dijkstra, "docker", side_effect=lambda *a: calls.append(a)), \
                    mock.patch.object(dijkstra.subprocess, "run", return_value=mock.Mock(stdout=b"{}")):
                ports = dijkstra.start_nodes(args, root, skip=2)
        self.assertEqual(ports, {1: 3001, 3: 3003})
        self.assertEqual(len(calls), 2)


class ForgingLoadTest(unittest.TestCase):
    """The end of the load of `--follow-forge`: what the run is for is shown, or its time is over."""

    @staticmethod
    def extended(no, block_hash=None):
        return {"event": "extended", "block": {"slot": 10 * no, "blockNo": no, "hash": block_hash or f"h{no}"}}

    def events(self):
        """The follower forges block 2, which announces e2, and block 4, which certifies e3 of a reference pool."""
        return [self.extended(1),
                {"event": "leiosBlockForged", "slot": 20, "hash": "e2"}, {"event": "forged", "slot": 20, "hash": "h2"},
                self.extended(2), self.extended(3),
                {"event": "leiosBlockCertified", "atSlot": 40, "ebSlot": 30, "ebHash": "e3"},
                {"event": "forged", "slot": 40, "hash": "h4"}, self.extended(4), self.extended(5)]

    def test_a_kept_certifying_block_and_a_certified_endorser_block_of_its_own_show_it(self):
        self.assertTrue(lt.forging_shown(self.events(), {"h3": "e2"}))

    def test_an_endorser_block_the_next_block_does_not_certify_does_not(self):
        for name, certified in {"none": {}, "another one": {"h3": "e9"}, "a later block": {"h5": "e2"},
                                "a block of the slot that lost its height": {"other3": "e2"}}.items():
            with self.subTest(name):
                self.assertFalse(lt.forging_shown(self.events(), certified))

    def test_the_follower_may_certify_its_own_endorser_block(self):
        events = [*self.events()[:4], {"event": "leiosBlockCertified", "atSlot": 30, "ebSlot": 20, "ebHash": "e2"},
                  {"event": "forged", "slot": 30, "hash": "h3"}, self.extended(3)]
        self.assertFalse(lt.forging_shown(events, {}))
        self.assertTrue(lt.forging_shown([*events, self.extended(4)], {}))

    def test_a_block_that_lost_its_height_does_not_count(self):
        back = {"event": "rolledBack", "from": {"slot": 50, "hash": "h5"}, "to": {"slot": 30, "hash": "h3"}}
        events = [*self.events(), back, self.extended(4, "other"), self.extended(5)]
        self.assertFalse(lt.forging_shown(events, {"h3": "e2"}))

    def test_the_reference_nodes_certifying_blocks_are_read_by_their_own_hashes(self):
        def forged(block, **certified):
            return json.dumps({"ns": "Forge.Loop.ForgedBlock", "data": {"kind": "TraceForgedBlock", "slot": 30,
                                                                        "block": block, "blockPrev": "h2", **certified}})
        lines = [forged("h3"), forged("other3", certifiedEndorserBlock="e2"), "not json"]
        self.assertEqual(lt.certifying_forges(lines, True), {"other3": "e2"})
        # rc-2026w49's trace of one names no block
        self.assertEqual(lt.certifying_forges(
            [json.dumps({"data": {"kind": "LeiosBlockCertified", "atSlot": 30, "ebHash": "e2"}})], False), {})

    def test_the_load_ends_once_it_is_shown_and_no_restart_is_pending(self):
        self.assertEqual(lt.load_end(True, False, True, lambda: False), "shown")
        self.assertIsNone(lt.load_end(True, False, True, lambda: True))
        self.assertIsNone(lt.load_end(False, False, True, lambda: False))

    def test_the_load_ends_at_its_limit_whatever_is_still_to_come(self):
        for shown, left, pending in itertools.product((False, True), repeat=3):
            with self.subTest(shown=shown, left=left, pending=pending):
                self.assertEqual(lt.load_end(shown, True, left, lambda p=pending: p), "the load's time limit")

    def test_the_load_ends_without_transactions_unless_a_restart_is_pending(self):
        self.assertEqual(lt.load_end(False, False, False, lambda: False), "no transactions left")
        self.assertIsNone(lt.load_end(False, False, False, lambda: True))

    def test_only_a_forging_run_has_a_limit_of_its_own_within_the_runs(self):
        forging = mock.Mock(follow_forge=2, forge_seconds=600)
        self.assertEqual(lt.load_limit(forging, 100, 1500), 700)
        self.assertEqual(lt.load_limit(forging, 1000, 1500), 1500)
        self.assertEqual(lt.load_limit(mock.Mock(follow_forge=None), 100, 1500), 1500)
        self.assertEqual(lt.load_limit(mock.Mock(follow_forge=2, forge_seconds=None), 100, 1500), 1500)

    def test_a_run_that_judges_votes_waits_for_no_certified_endorser_block(self):
        self.assertTrue(lt.forged_enough(mock.Mock(judges_votes=True), self.events(), dict))
        self.assertFalse(lt.forged_enough(mock.Mock(judges_votes=False), self.events(), dict))
        self.assertTrue(lt.forged_enough(mock.Mock(judges_votes=False), self.events(),
                                         lambda: {"h3": "e2"}))


class SnapshotRestartTest(unittest.TestCase):
    """`--snapshot-restart`: what the follower's log after its restart shows."""

    @staticmethod
    def at(no):
        return {"slot": 10 * no, "blockNo": no, "hash": f"h{no}"}

    STORED = (20, "e2")

    def verdict(self, events, forging=True, stored=(STORED,), closure=3, digest="d3"):
        """`events` after a first run whose chain is blocks 1 to 4 and whose store held `stored`."""
        return lt.snapshot_restart_verdict(events, [self.at(n) for n in range(1, 8)],
                                           {"logged": [self.at(n) for n in range(1, 5)],
                                            "stored": {point: (3, "d3") for point in stored}},
                                           {self.STORED: {"body": closure is not None, "closureTxs": closure,
                                                           "closureDigest": None if closure is None else digest}}, 20,
                                           forging)

    def events(self, anchor=2, resumed=2, dropped=0, extended=(5, 6), forged=("h6",), opened=2):
        return [{"event": "immutableOpened", "tip": self.at(opened)},
                {"event": "snapshotRestored", "anchor": None if anchor is None else self.at(anchor)},
                {"event": "volatileResumed", "resumed": resumed, "dropped": dropped},
                *({"event": "extended", "block": self.at(n)} for n in extended),
                *({"event": "forged", "hash": h, "slot": 60} for h in forged)]

    def test_a_dijkstra_snapshot_and_blocks_followed_and_forged_after_it_pass(self):
        verdict = self.verdict(self.events())
        self.assertEqual((verdict["verdict"], verdict["problems"], verdict["forgedAfterOnChain"]), ("passed", [], 1))
        self.assertEqual(self.verdict(self.events(forged=()), forging=False)["verdict"], "passed")

    def test_none_forged_after_the_restart_is_incomplete(self):
        verdict = self.verdict(self.events(forged=()))
        self.assertEqual((verdict["verdict"], len(verdict["incomplete"])), ("incomplete", 1))

    def test_each_fault_of_the_restart_fails(self):
        foreign = self.events()
        foreign[1] = {"event": "snapshotRestored", "anchor": {**self.at(3), "hash": "other"}}
        for name, events in {
                "from genesis": self.events(anchor=None), "of Conway": self.events(anchor=1),
                "of another chain": foreign, "no start": self.events()[3:],
                "dropped": self.events(resumed=1, dropped=1), "lost blocks 3 and 4": self.events(resumed=0),
                "no immutable tip": self.events()[1:],
                "cut": [*self.events(), {"event": "immutableIncomplete", "block": self.at(2)}],
                "nothing followed": self.events(extended=()), "forged off the chain": self.events(forged=("x",)),
        }.items():
            with self.subTest(name):
                self.assertEqual(self.verdict(events)["verdict"], "failed")

    def test_an_immutable_tip_of_another_branch_at_the_same_height_fails(self):
        events = self.events()
        events[0]["tip"] = {**self.at(2), "hash": "other"}
        verdict = self.verdict(events)
        self.assertEqual((verdict["verdict"], len(verdict["problems"])), ("failed", 1), verdict)
        self.assertIn("opened its immutable chain at", verdict["problems"][0])

    def test_an_immutable_tip_or_a_snapshot_the_first_run_never_held_fails(self):
        beyond = self.verdict(self.events(opened=5, resumed=0))
        self.assertEqual((beyond["verdict"], len(beyond["problems"])), ("failed", 1), beyond)
        self.assertIn("opened its immutable chain at", beyond["problems"][0])
        for name, (at, field) in {"tip": (0, "tip"), "snapshot": (1, "anchor")}.items():
            with self.subTest(name):
                events = self.events()
                events[at][field] = {**self.at(1 if name == "snapshot" else 2), "slot": 25}
                verdict = self.verdict(events)
                self.assertEqual((verdict["verdict"], len(verdict["problems"])), ("failed", 1), verdict)

    def test_a_closure_the_stopped_tip_certifies_counts_while_the_chain_keeps_that_tip(self):
        # the store lost the endorser block of block 3, which block 4, the tip of the stopped chain, certifies
        stored = (self.STORED, (30, "e3"))
        lost = self.verdict(self.events(), stored=stored)
        self.assertEqual((lost["verdict"], len(lost["problems"])), ("failed", 1), lost)
        logged = [*(self.at(n) for n in range(1, 4)), {**self.at(4), "hash": "fork4"}]
        kept = {self.STORED: {"closureTxs": 3, "closureDigest": "d3"}}
        forked = lt.snapshot_restart_verdict(self.events(), [self.at(n) for n in range(1, 8)],
                                             {"logged": logged, "stored": {point: (3, "d3") for point in stored}},
                                             kept, 20, True)
        self.assertEqual((forked["verdict"], forked["problems"]), ("passed", []))
        none = lt.snapshot_restart_verdict(self.events(), [self.at(n) for n in range(1, 8)],
                                           {"logged": logged, "stored": {(30, "e3"): (3, "d3")}}, {}, 20, True)
        self.assertEqual((none["verdict"], none["problems"], len(none["incomplete"])), ("incomplete", [], 1))

    def test_a_closure_with_other_transactions_after_the_restart_fails(self):
        for closure in (0, 2, 4):
            with self.subTest(closure):
                verdict = self.verdict(self.events(), closure=closure)
                self.assertEqual((verdict["verdict"], len(verdict["problems"])), ("failed", 1), verdict)
                self.assertIn(f"3 transactions as it stopped, {closure} after", verdict["problems"][0])

    def test_a_closure_with_as_many_transactions_but_other_bytes_after_the_restart_fails(self):
        for digest in ("d3-swapped", None):
            with self.subTest(digest):
                verdict = self.verdict(self.events(), digest=digest)
                self.assertEqual((verdict["verdict"], len(verdict["problems"])), ("failed", 1), verdict)
                self.assertIn("other transactions, or the same in another order", verdict["problems"][0])

    def test_a_store_that_lost_its_endorser_blocks_over_the_restart_fails(self):
        fetched = {"event": "leiosBlockTxsAcquired", "slot": 20, "ebHash": "e2"}
        for name, verdict in {
                "gone at the end": self.verdict(self.events(), closure=None),
                "fetched again": self.verdict([*self.events(), fetched]),
                "its body fetched again": self.verdict([*self.events(), {**fetched, "event": "leiosBlockAcquired"}]),
                "none held": self.verdict(self.events(), stored=())}.items():
            with self.subTest(name):
                self.assertEqual((verdict["verdict"], len(verdict["problems"])), ("failed", 1), verdict)
        # the same body announced at another slot, or another one, is new to the store
        for other in ({**fetched, "slot": 50}, {**fetched, "ebHash": "e5"}):
            self.assertEqual(self.verdict([*self.events(), other])["verdict"], "passed")

    def test_the_stop_waits_for_a_certified_endorser_block_the_follower_holds(self):
        extended = [{"event": "extended", "block": self.at(n)} for n in range(1, 5)]
        fetched = {"event": "leiosBlockTxsAcquired", "slot": 20, "ebHash": "e2"}
        self.assertEqual(self.held([*extended, fetched], {"h3": "e2"}), [(20, "e2")])
        # the closed log's tip counts
        self.assertEqual(self.held([*extended[:3], fetched], {"h3": "e2"}), [(20, "e2")])
        for name, (events, certifying) in {
                "not fetched": (extended, {"h3": "e2"}), "not certified": ([*extended, fetched], {}),
                "fetched for another slot": ([*extended, {**fetched, "slot": 10}], {"h3": "e2"}),
                "certified by a block that lost its height": ([*extended, fetched], {"other3": "e2"})}.items():
            with self.subTest(name):
                self.assertEqual(self.held(events, certifying), [])

    @staticmethod
    def held(events, certifying):
        return lt.certified_and_held(lt.leios_follow.selected_chain(events), events, certifying)

    def reopen(self, events, store, unread=()):
        """`_reopen_follower` over a follower whose log is `events` and whose stopped store holds `store`; the calls.
        `unread`: which reads of the reference nodes' logs fail."""
        reads = iter(range(10))
        calls = []
        patched = {"problem": None, "final_log": (events, []), "store_check": (store, [])}
        with contextlib.ExitStack() as stack:
            for name, value in patched.items():
                stack.enter_context(mock.patch.object(
                    lt.leios_follow, name, side_effect=lambda *a, n=name, v=value, **k: calls.append(n) or v))
            stack.enter_context(mock.patch.object(lt.leios_follow, "start",
                                                  side_effect=lambda *a, **k: calls.append("start") or "started"))
            stack.enter_context(mock.patch.object(lt, "_stop_for_restart",
                                                  side_effect=lambda *a: calls.append("stop") or (0, None)))
            stack.enter_context(mock.patch.object(lt, "read_log", return_value=(events, [])))
            forge = json.dumps({"ns": "Forge.Loop.ForgedBlock", "data": {
                "kind": "TraceForgedBlock", "slot": 30, "block": "h3", "certifiedEndorserBlock": "e2"}})
            stack.enter_context(mock.patch.object(lt, "in_ref", side_effect=lambda *a, **k: (
                mock.Mock(returncode=1, stdout="") if next(reads) in unread else mock.Mock(returncode=0, stdout=forge))))
            result = lt._reopen_follower(mock.Mock(), pathlib.Path("run"), "running", {}, lambda m: None, None, False,
                                         True)
        return result, calls

    def test_the_stopped_store_is_asked_before_the_follower_starts_again(self):
        extended = [{"event": "extended", "block": self.at(n)} for n in range(1, 5)]
        fetched = {"event": "leiosBlockTxsAcquired", "slot": 20, "ebHash": "e2"}
        self.assertEqual(self.reopen(extended, {}), (("running", None, None), ["problem", "final_log"]))
        # certified by the live tip alone, which may still lose its height
        self.assertEqual(self.reopen([*extended[:3], fetched], {}), (("running", None, None), ["problem", "final_log"]))
        (follower, restart, failure), calls = self.reopen(
            [*extended, fetched], {(20, "e2"): {"closureTxs": 3, "closureDigest": "d3"}})
        self.assertEqual((follower, restart["stored"], failure), ("started", {(20, "e2"): (3, "d3")}, None))
        self.assertEqual(calls[-3:], ["stop", "store_check", "start"])
        self.assertEqual(restart["logged"][-1], self.at(4))
        # the logs not read before the stop: no stop yet; after it: the run fails
        whole = ([*extended, fetched], {(20, "e2"): {"closureTxs": 3, "closureDigest": "d3"}})
        self.assertEqual(self.reopen(*whole, unread=(0,))[0], ("running", None, None))
        (_, restart, failure), calls = self.reopen(*whole, unread=(1,))
        self.assertIsNone(restart)
        self.assertIn("could not be read", failure)
        self.assertNotIn("start", calls)
        # the last: a check that gave no digest, which would match another one that gave none
        for held in ({"closureTxs": None}, {"closureTxs": 3}):
            with self.subTest(held):
                (_, restart, failure), calls = self.reopen([*extended, fetched], {(20, "e2"): held})
                self.assertIsNone(restart)
                self.assertIn("does not hold the endorser blocks it logged", failure)
                self.assertNotIn("start", calls)

    def test_a_forger_is_stopped_once_its_chain_has_kept_its_leios_blocks(self):
        extended = lambda n, h=None: {"event": "extended", "block": {**self.at(n), "hash": h or f"h{n}"}}  # noqa: E731
        forged = [{"event": "leiosBlockCertified", "atSlot": 20}, {"event": "leiosBlockForged", "slot": 20},
                  {"event": "forged", "hash": "h2", "slot": 20}]
        ours = [extended(1), *forged, extended(2)]
        self.assertFalse(lt.kept_leios_blocks(ours))
        self.assertTrue(lt.kept_leios_blocks([*ours, extended(3)]))
        lost = [*ours, {"event": "rolledBack", "from": self.at(2), "to": self.at(1), "depth": 1}, extended(2, "other")]
        self.assertFalse(lt.kept_leios_blocks([*lost, extended(3)]))
        for missing in forged[:2]:
            with self.subTest(missing["event"]):
                self.assertFalse(lt.kept_leios_blocks([e for e in [*ours, extended(3)] if e is not missing]))

    def test_only_a_block_forged_after_the_restart_ends_the_wait(self):
        events = [{"event": "forged"}, {"event": "extended"}]
        self.assertFalse(lt.forged_since(events, {"from": 1}))
        self.assertTrue(lt.forged_since([*events, {"event": "forged"}], {"from": 1}))

    def test_it_needs_a_follower_and_not_the_other_restart(self):
        refused = "--snapshot-restart needs --follow, without --follow-restart"
        for options in ({"follow": False}, {"follow": True, "follow_restart": True}):
            args = mock.Mock(**{"follow_vote": None, "follow_forge": None, "follow_restart": False,
                                "snapshot_restart": True, **options})
            with self.assertRaisesRegex(SystemExit, refused):
                lt.require_start(args)

    def test_the_poll_interval_is_in_the_configuration_only_when_asked_for(self):
        self.assertEqual(lt.egress_poll_interval(mock.Mock(egress_poll_interval=None)), {})
        self.assertEqual(lt.egress_poll_interval(mock.Mock(egress_poll_interval=0.05)), {"EgressPollInterval": 0.05})


class TimeTest(unittest.TestCase):
    """A run whose time ends writes its verdict, and never passes."""

    PASSED = {"pass": True, "problems": []}
    REFERENCE = {"verdict": "passed", "problems": []}

    def test_a_wait_after_the_load_that_runs_out_of_time_leaves_the_run_to_its_judge(self):
        with mock.patch.object(lt, "tip", return_value={"epoch": 1, "block": 3}):
            waits = lt.Waits("n", 60, deadline=float("inf"))
            waits.settle("block 2", lambda t: t["block"] >= 2)
            self.assertIsNone(waits.late)
            waits = lt.Waits("n", 60, deadline=float("-inf"))
            waits.settle("block 9", lambda t: t["block"] >= 9)
            waits.settle("block 10", lambda t: t["block"] >= 10)
            self.assertIn("block 9 did not happen within 60 s", waits.late)
            with self.assertRaises(lt.OutOfTime):
                waits.wait_for("block 9", lambda t: t["block"] >= 9)

    def test_a_query_answered_after_the_deadline_is_out_of_time(self):
        clock = [0]

        def slow(_):
            clock[0] += 61
            return {"epoch": 1, "block": 3}
        with mock.patch.object(lt, "tip", side_effect=slow), \
                mock.patch.object(lt.time, "monotonic", side_effect=lambda: clock[0]):
            waits = lt.Waits("n", 60, deadline=60)
            waits.settle("block 2", lambda t: t["block"] >= 2)
            self.assertIn("block 2 did not happen within 60 s", waits.late)
            with self.assertRaises(lt.OutOfTime):
                lt.Waits("n", 60, deadline=60).wait_for("block 2", lambda t: t["block"] >= 2)

    def test_a_run_whose_last_check_ended_after_the_deadline_is_late(self):
        for ended, seconds, late in ((59.6, 60, None), (60, 60, None), (60.4, 60, "after the 60 s")):
            with self.subTest(ended), mock.patch.object(lt.time, "monotonic", return_value=ended):
                waits = lt.Waits("n", 60, deadline=60)
                self.assertEqual(waits.ended(started=0), seconds)
                if late is None:
                    self.assertIsNone(waits.late)
                else:
                    self.assertIn(late, waits.late)
        with mock.patch.object(lt.time, "monotonic", return_value=70):
            waits = lt.Waits("n", 60, deadline=60)
            waits.late = "block 9 did not happen"
            waits.ended(started=0)
            self.assertEqual(waits.late, "block 9 did not happen")

    def test_a_run_out_of_time_is_no_pass_whatever_its_judge_found(self):
        follower = {"verdict": {"verdict": "passed", "problems": [], "incomplete": []}}
        for follow in (None, follower):
            self.assertIsNone(lt.refusal(self.PASSED, follow, self.REFERENCE, None))
            self.assertEqual(lt.refusal(self.PASSED, follow, self.REFERENCE, "late"), "INCOMPLETE: leios-traffic: late")
        failed = {"verdict": {"verdict": "failed", "problems": ["p"], "incomplete": []}}
        self.assertEqual(lt.refusal(self.PASSED, failed, self.REFERENCE, "late"), "leios-traffic --follow failed: ['p']")

    def test_the_summary_of_a_refused_run_is_no_pass(self):
        self.assertEqual(lt.run_verdict(self.PASSED, None),
                         {"pass": True, "chainPass": True, "refused": None, "problems": []})
        refused = lt.run_verdict(self.PASSED, lt.refusal(self.PASSED, None, self.REFERENCE, "late"))
        self.assertEqual((refused["pass"], refused["chainPass"], refused["refused"]),
                         (False, True, "INCOMPLETE: leios-traffic: late"))

    def stop_kept(self, answers):
        """`_stop_kept` where the nodes' listings answer `answers` in turn, the last one from then on; the signals sent
        and what it printed."""
        sent, clock, answers = [], iter(range(0, 10000, 5)), list(answers)

        def docker(*args, **_):
            self.assertEqual(args[:2], ("exec", "cid"))
            if args[-1].startswith("kill"):
                sent.append(args[-1])
                return mock.Mock(returncode=0, stdout="")
            answer = answers.pop(0) if len(answers) > 1 else answers[0]
            return mock.Mock(returncode=0 if answer else 1, stdout=answer, stderr="Error response from daemon")
        out = io.StringIO()
        with mock.patch.object(lt, "docker", docker), mock.patch.object(lt.time, "sleep"), \
                mock.patch.object(lt.time, "monotonic", side_effect=lambda: next(clock)), \
                contextlib.redirect_stdout(out):
            lt._stop_kept("cid")
        return sent, json.loads(out.getvalue() or "null")

    def test_nodes_that_stop_on_the_interrupt_are_not_killed(self):
        self.assertEqual(self.stop_kept(["7 8", "8", "none"]), (["kill -INT 7 8"], None))
        self.assertEqual(self.stop_kept(["none"]), ([], None))

    def test_only_the_interrupted_nodes_that_run_on_are_killed(self):
        sent, printed = self.stop_kept(["7 8"] + ["8 19"] * 14 + ["19"])
        self.assertEqual(sent, ["kill -INT 7 8", "kill -KILL 8"])
        self.assertIn("nodesKilled", printed)
        sent, printed = self.stop_kept(["7"])
        self.assertEqual(sent, ["kill -INT 7", "kill -KILL 7"])
        self.assertIn("nodesNotStopped", printed)

    def test_an_error_of_docker_does_not_show_that_the_nodes_stopped(self):
        for answers in (["7", ""], [""]):
            with self.subTest(answers):
                self.assertIn("cannot be listed", self.stop_kept(answers)[1]["nodesNotStopped"])

    def test_a_kept_run_stops_its_nodes_however_it_ends(self):
        for end in (None, lt.OutOfTime("Dijkstra did not happen"), SystemExit("refused"), KeyboardInterrupt()):
            for unstopped in (None, SystemExit("the nodes did not stop within 60 s")):
                with self.subTest(end=end, unstopped=unstopped), tempfile.TemporaryDirectory() as d, \
                        contextlib.ExitStack() as stack:
                    root, calls = pathlib.Path(d) / "run", []
                    for name, value in {"require_start": None, "verify_reference_image": None,
                                        "start_reference": mock.Mock(stdout="cid\n"), "data_root": root}.items():
                        stack.enter_context(mock.patch.object(lt, name, return_value=value))
                    stack.enter_context(mock.patch.object(lt, "claim_run_dir", side_effect=lambda *a, **k: root.mkdir()))
                    stack.enter_context(mock.patch.object(lt, "_drive", side_effect=end))
                    stack.enter_context(mock.patch.object(lt, "_remove_reference", side_effect=AssertionError))
                    stack.enter_context(mock.patch.object(lt.leios_follow, "remove",
                                                          side_effect=lambda *a: calls.append("follower")))

                    def stop(container, kill):
                        calls.append((container, kill))
                        if unstopped is not None:
                            raise unstopped
                    stack.enter_context(mock.patch.object(lt, "stop_nodes", side_effect=stop))
                    stack.enter_context(contextlib.redirect_stdout(io.StringIO()))
                    raised = None
                    try:
                        lt.leios_traffic(mock.Mock(node_image=None, keep=True, follow=True))
                    except BaseException as e:  # noqa: BLE001 (the run's own end, whatever it is)
                        raised = e
                    self.assertEqual(calls, ["follower", ("cid", True)])
                    self.assertEqual(type(raised), {lt.OutOfTime: SystemExit}.get(type(end), type(end)))
                    if raised is not None:
                        self.assertNotIn("did not stop", str(raised))

    def test_a_run_whose_time_ends_before_its_load_writes_that_it_did_not_pass(self):
        with tempfile.TemporaryDirectory() as d, contextlib.ExitStack() as stack:
            root = pathlib.Path(d)
            args = mock.Mock(node_image=None, keep=True)
            for name, value in {"require_start": None, "verify_reference_image": None,
                                "start_reference": mock.Mock(stdout="cid\n"), "claim_run_dir": "launch", "data_root": root / "run"}.items():
                stack.enter_context(mock.patch.object(lt, name, return_value=value))
            (root / "run").mkdir()
            stack.enter_context(mock.patch.object(pathlib.Path, "exists", return_value=False))
            stack.enter_context(mock.patch.object(lt, "_drive", side_effect=lt.OutOfTime("Dijkstra did not happen")))
            stack.enter_context(mock.patch.object(lt, "stop_nodes"))
            stack.enter_context(mock.patch.object(lt.leios_follow, "remove"))
            stack.enter_context(contextlib.redirect_stdout(io.StringIO()))
            with self.assertRaisesRegex(SystemExit, "INCOMPLETE: leios-traffic: Dijkstra did not happen"):
                lt.leios_traffic(args)
            summary = json.loads((root / "run" / "leios.json").read_text())
        self.assertEqual((summary["verdict"]["pass"], summary["outOfTime"]), (False, "Dijkstra did not happen"))


class CliTest(unittest.TestCase):
    def test_the_command_is_a_run_with_its_own_default_name(self):
        self.assertIn("leios-traffic", cli.RUNS)
        seen = {}
        with patch.object(sys, "argv", ["devnet.py", "leios-traffic"]), \
                patch.object(cli, "run", lambda args: seen.update(vars(args))):
            cli.main()
        self.assertEqual(seen["name"], "scarab-leios")
        self.assertEqual((seen["pools"], seen["active_slots_coeff"], seen["slot_length"]), (5, 0.05, 0.1))
        self.assertIs(seen["run"], lt.leios_traffic)


if __name__ == "__main__":
    unittest.main()
