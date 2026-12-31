# SPDX-License-Identifier: Apache-2.0
"""Which epoch-boundary digests the devnet oracle compares (`scripts/oracle/finality.py`, issue 91).

Run from the repository root:  python3 -m unittest discover -s scripts/tests -v
"""
import json
import pathlib
import sys
import tempfile
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from oracle import compare, finality, ledger  # noqa: E402
from oracle.finality import Block, Cause, ChainRebuildError, Dump, FollowerChain, Verdict  # noqa: E402

K = 3


def h(n):
    return f"{n:064x}"


def blk(slot, n, no):
    """Block `n` (its hash h(n)) at `slot`, block number `no`."""
    return Block(slot, h(n), no)


def started():
    return {"event": "started"}


def connected(at=None):
    return {"event": "connected", "intersection": {"origin": True} if at is None else {"slot": at.slot, "hash": at.hash}}


def extended(b, era="Conway"):
    return {"event": "extended", "block": {"slot": b.slot, "blockNo": b.block_no, "hash": b.hash}, "era": era}


def rolled_back(tip, to, depth):
    return {"event": "rolledBack", "from": {"slot": tip.slot, "hash": tip.hash},
            "to": {"slot": to.slot, "hash": to.hash}, "depth": depth}


def numbered(events):
    return list(enumerate(events, start=1))


def session(*blocks):
    """A session from Origin that extends `blocks` in order."""
    return [started(), connected(), *[extended(b) for b in blocks]]


def chain_of(events):
    return FollowerChain.from_events(numbered(events))


def linear(n, first=1, slot_step=10, base=0, offset=0):
    """Blocks with hashes first..first+n-1 and numbers base..base+n-1 at slots (base + i + 1) * slot_step + offset."""
    return [blk((base + i + 1) * slot_step + offset, first + i, base + i) for i in range(n)]


def dump_of(b):
    return Dump(b.slot, b.hash, pathlib.Path(f"{b.slot:012d}-{b.hash}.json"))


class ReferenceChainTest(unittest.TestCase):
    def test_the_show_slot_block_no_lines_are_parsed(self):
        text = (f"[0.1s] Started ShowSlotBlockNo\n[0.2s] BlockNo 0\tSlotNo 0\t{h(1)}\n"
                f"[0.2s] BlockNo 1\tSlotNo 0\t{h(2)}\n[0.2s] BlockNo 2\tSlotNo 45\t{h(3)}\n[0.3s] Done\n")
        chain = finality.reference_chain(text)
        self.assertEqual(chain, [blk(0, 1, 0), blk(0, 2, 1), blk(45, 3, 2)])
        finality.check_reference(chain, 45)

    def test_a_listing_that_is_not_one_chain_to_the_tip_is_refused(self):
        chain = [blk(0, 1, 0), blk(10, 2, 1), blk(30, 4, 3)]
        for bad, tip in ((chain, 30), (chain[:2], 30), ([], 10), (chain[:1], None)):
            with self.subTest(blocks=len(bad), tip=tip), self.assertRaises(ChainRebuildError) as e:
                finality.check_reference(bad, tip)
            self.assertIs(e.exception.cause, Cause.REFERENCE_LISTING)
        finality.check_reference([], None)

    def test_the_first_block_at_or_after_a_slot(self):
        chain = [blk(20, 1, 0), blk(45, 2, 1)]
        self.assertEqual(finality.first_reference_block(chain, 21), {"slot": 45, "hash": h(2)})
        self.assertIsNone(finality.first_reference_block(chain, 46))


class ParseLogTest(unittest.TestCase):
    def benign(self, line):
        return line.startswith("SLF4J")

    def test_json_lines_and_known_output(self):
        text = '{"event": "started"}\nSLF4J: banner\n\n{"event": "connected", "intersection": {"origin": true}}\n'
        self.assertEqual([n for n, _ in finality.parse_log(text, self.benign)], [1, 4])

    def test_a_malformed_line_fails(self):
        # Codex's case: extensions at slots 10, 20, 30 with the slot-20 line damaged
        lines = [json.dumps(e) for e in session(*linear(3))]
        lines[3] = lines[3][:-5]
        with self.assertRaises(ChainRebuildError) as e:
            finality.parse_log("\n".join(lines) + "\n", self.benign)
        self.assertEqual((e.exception.cause, e.exception.line), (Cause.MALFORMED_LINE, 4))

    def test_a_log_that_ends_inside_a_line_fails(self):
        with self.assertRaises(ChainRebuildError) as e:
            finality.parse_log('{"event": "started"}\n{"event": "exte', self.benign)
        self.assertIs(e.exception.cause, Cause.PARTIAL_LINE)


class FollowerChainTest(unittest.TestCase):
    def test_a_rollback_removes_its_depth_back_to_its_point(self):
        a, b, c = linear(3)
        d = blk(31, 4, 2)
        chain = chain_of([*session(a, b, c), rolled_back(c, b, 1), extended(d)])
        self.assertEqual(chain.blocks, [a, b, d])
        self.assertIsNone(chain.depth(c.hash))
        self.assertEqual(chain.depth(a.hash), 2)
        self.assertEqual(chain.seen, {a.hash, b.hash, c.hash, d.hash})

    def test_a_byron_boundary_block_may_share_its_successors_slot(self):
        ebb, first = blk(0, 1, 0), blk(0, 2, 1)
        chain = FollowerChain.from_events(numbered([started(), connected(), extended(ebb, "Byron"),
                                                    extended(first, "Byron")]), 50)
        self.assertEqual(chain.blocks, [ebb._replace(boundary=True), first])
        with self.assertRaises(ChainRebuildError) as e:  # only a Byron block shares the slot
            FollowerChain.from_events(numbered([started(), connected(), extended(ebb, "Byron"),
                                                extended(first, "Shelley")]), 50)
        self.assertIs(e.exception.cause, Cause.DISCONTINUOUS)
        with self.assertRaises(ChainRebuildError) as e:  # after a boundary block no number is repeated
            FollowerChain.from_events(numbered([started(), connected(), extended(ebb, "Byron"),
                                                extended(blk(50, 2, 0), "Byron")]), 50)
        self.assertIs(e.exception.cause, Cause.DISCONTINUOUS)
        with self.assertRaises(ChainRebuildError) as e:
            chain_of([started(), connected(), extended(ebb, "Shelley"), extended(first, "Shelley")])
        self.assertIs(e.exception.cause, Cause.DISCONTINUOUS)

    def test_a_later_byron_boundary_block_repeats_its_predecessors_number(self):
        # regular -> boundary at the first slot of Byron epoch 1 -> regular at that slot, with 50-slot epochs
        regular, boundary, after = blk(49, 1, 7), blk(50, 2, 7), blk(50, 3, 8)
        events = [started(), connected(), extended(blk(0, 9, 0), "Byron"), *[extended(blk(i * 7, 10 + i, i), "Byron")
                  for i in range(1, 7)], extended(regular, "Byron"), extended(boundary, "Byron"), extended(after, "Byron")]
        chain = FollowerChain.from_events(numbered(events), 50)
        self.assertEqual([b.hash for b in chain.blocks[-3:]], [regular.hash, boundary.hash, after.hash])
        self.assertTrue(chain.blocks[-2].boundary)
        for bad in (blk(51, 2, 7), blk(50, 2, 6)):  # a repeated number off the epoch's first slot; a lower number
            with self.subTest(block=bad), self.assertRaises(ChainRebuildError) as e:
                FollowerChain.from_events(numbered(events[:-2] + [extended(bad, "Byron")]), 50)
            self.assertIs(e.exception.cause, Cause.DISCONTINUOUS)
        with self.assertRaises(ChainRebuildError):  # the same slot after a block that is not a boundary block
            FollowerChain.from_events(numbered(events[:-2] + [extended(blk(49, 4, 8), "Byron")]), 50)

    def test_a_missing_extension_is_a_gap(self):
        a, _, c = linear(3)
        with self.assertRaises(ChainRebuildError) as e:
            chain_of(session(a, c))
        self.assertIs(e.exception.cause, Cause.DISCONTINUOUS)

    def test_a_missing_rollback_line_is_a_gap(self):
        a, b, c = linear(3)
        with self.assertRaises(ChainRebuildError) as e:
            chain_of([*session(a, b, c), extended(blk(31, 9, 2))])
        self.assertIs(e.exception.cause, Cause.DISCONTINUOUS)

    def test_rollbacks_must_start_at_the_tip_remove_their_depth_and_end_on_the_chain(self):
        a, b, c = linear(3)
        cases = ((rolled_back(b, a, 1), Cause.ROLLBACK_FROM), (rolled_back(c, a, 1), Cause.ROLLBACK_DEPTH),
                 (rolled_back(c, blk(15, 9, 1), 1), Cause.ROLLBACK_TO))
        for event, cause in cases:
            with self.subTest(cause=cause), self.assertRaises(ChainRebuildError) as e:
                chain_of([*session(a, b, c), event])
            self.assertIs(e.exception.cause, cause)

    def test_a_restart_from_origin_starts_a_new_chain(self):
        # Codex's case: a run followed A -> B, the next run A -> C; B is not on the final chain
        a, b = linear(2)
        c = blk(21, 3, 1)
        chain = chain_of([*session(a, b), *session(a, c)])
        self.assertEqual(chain.blocks, [a, c])
        self.assertIsNone(chain.depth(b.hash))

    def test_replayed_hashes_and_a_fork_that_changes_across_a_restart(self):
        a, b, c = linear(3)
        d = blk(31, 4, 2)
        events = [*session(a, b, c), rolled_back(c, b, 1), extended(d), *session(a, b, c)]
        chain = chain_of(events)
        self.assertEqual(chain.blocks, [a, b, c])
        self.assertIsNone(chain.depth(d.hash))
        with self.assertRaises(ChainRebuildError) as e:
            chain_of([*session(a, b), extended(b)])
        self.assertIs(e.exception.cause, Cause.DUPLICATE_BLOCK)

    def test_a_session_restored_from_a_database_cannot_be_modelled(self):
        a, b, c = linear(3)
        with self.assertRaises(ChainRebuildError) as e:
            chain_of([*session(a, b), started(), connected(b), extended(c)])
        self.assertIs(e.exception.cause, Cause.INTERSECTION)

    def test_a_reconnection_intersects_on_the_chain(self):
        a, b, c = linear(3)
        self.assertEqual(chain_of([*session(a, b), connected(b), extended(c)]).blocks, [a, b, c])
        with self.assertRaises(ChainRebuildError) as e:
            chain_of([*session(a, b), connected(blk(15, 9, 1))])
        self.assertIs(e.exception.cause, Cause.INTERSECTION)

    def test_a_reconnection_at_origin_before_the_first_block(self):
        a = blk(10, 1, 0)
        self.assertEqual(chain_of([started(), connected(), connected(), extended(a)]).blocks, [a])

    def test_chain_events_before_the_first_start_fail(self):
        with self.assertRaises(ChainRebuildError) as e:
            chain_of([connected(), extended(blk(10, 1, 0))])
        self.assertIs(e.exception.cause, Cause.BEFORE_START)

    def test_the_final_tip_must_be_the_followers(self):
        a, b = linear(2)
        chain = chain_of(session(a, b))
        chain.check_final_tip({"slot": b.slot, "hash": b.hash})
        for final, cause in (({"slot": a.slot, "hash": a.hash}, Cause.FINAL_TIP), (None, Cause.NO_FINAL_TIP)):
            with self.subTest(cause=cause), self.assertRaises(ChainRebuildError) as e:
                chain.check_final_tip(final)
            self.assertIs(e.exception.cause, cause)

    def test_the_immutable_tip_has_k_blocks_after_it(self):
        blocks = linear(5)
        self.assertEqual(chain_of(session(*blocks)).immutable_tip(K), blocks[1])
        self.assertIsNone(chain_of(session(*blocks[:3])).immutable_tip(K))


class ClassifyTest(unittest.TestCase):
    """Reference final chain: blocks 1..6 at slots 10..60 (numbers 0..5)."""
    REFERENCE = linear(6)
    TIP = 60

    def verdict(self, b, events, reference=None):
        reference = self.REFERENCE if reference is None else reference
        chain = chain_of(events)
        agree = finality.final_chains_agree(reference, chain, K)
        return finality.classify(dump_of(b), {r.hash: r for r in reference}, reference[-1].slot, chain, K, agree)

    def test_a_block_on_both_final_chains_is_compared(self):
        blocks = linear(7)
        self.assertEqual(self.verdict(blocks[2], session(*blocks)), Verdict.COMPARE)

    def test_the_one_block_fork_of_issue_91_is_excluded(self):
        # the follower digested block 30 at slot 30 and rolled it back for the reference's block 3 at the same slot
        a, b, c = self.REFERENCE[:3]
        orphan = blk(30, 30, 2)
        events = [*session(a, b, orphan), rolled_back(orphan, b, 1), extended(c), *[extended(x) for x in linear(4, 4, base=3)]]
        self.assertEqual(self.verdict(orphan, events), Verdict.ROLLED_BACK)

    def test_a_block_the_follower_held_less_than_k_deep_is_excluded(self):
        fork = [blk(60, 66, 5), blk(70, 77, 6)]
        self.assertEqual(self.verdict(fork[0], session(*self.REFERENCE[:5], *fork)), Verdict.NOT_FINAL_ON_FOLLOWER)

    def test_a_block_the_follower_holds_k_deep_and_the_reference_does_not_is_a_divergence(self):
        a, b = self.REFERENCE[:2]
        fork = linear(5, first=100, base=2, offset=5)
        self.assertEqual(self.verdict(fork[0], session(a, b, *fork)), Verdict.DIVERGED)

    def test_a_block_after_the_immutable_tip_is_not_judged(self):
        blocks = linear(8)
        self.assertEqual(self.verdict(blocks[7], session(*blocks)), Verdict.NOT_YET_IMMUTABLE)

    def test_exactly_k_later_blocks_do_not_finalize_a_fork(self):
        # Codex's case, k = 3: shared A@10, the reference's immutable B@20, the follower A@10 -> C@30 -> D@40 -> E@50.
        # C has only two descendants: the follower's immutable tip is A, and it can still roll back to A and adopt B.
        a, b = blk(10, 1, 0), blk(20, 2, 1)
        c, d, e = blk(30, 3, 1), blk(40, 4, 2), blk(50, 5, 3)
        events = [*session(a, b), rolled_back(b, a, 1), extended(c), extended(d), extended(e)]
        chain = chain_of(events)
        self.assertEqual(chain.immutable_tip(K), a)
        self.assertTrue(finality.final_chains_agree([a, b], chain, K))
        self.assertEqual(self.verdict(b, events, [a, b]), Verdict.ROLLED_BACK_ON_FOLLOWER)

    def test_a_finalized_divergent_fork(self):
        # one block more than the exact-k case: C has three descendants and is immutable on the follower
        a, b = blk(10, 1, 0), blk(20, 2, 1)
        fork = [blk(30, 3, 1), blk(40, 4, 2), blk(50, 5, 3), blk(60, 6, 4)]
        events = [*session(a, b), rolled_back(b, a, 1), *[extended(x) for x in fork]]
        chain = chain_of(events)
        self.assertFalse(finality.final_chains_agree([a, b], chain, K))
        self.assertEqual(self.verdict(b, events, [a, b]), Verdict.DIVERGED)

    def test_a_restart_does_not_keep_a_block_of_an_earlier_session(self):
        # Codex's case: B, digested in the first run, is immutable on the reference; the final run went A -> C
        a, b = self.REFERENCE[:2]
        fork = linear(4, first=100, base=1, offset=5)
        events = [*session(a, b), *session(a, *fork)]
        self.assertNotEqual(self.verdict(b, events), Verdict.COMPARE)
        self.assertEqual(self.verdict(b, events), Verdict.DIVERGED)

    def test_same_slot_is_not_same_block(self):
        blocks = linear(7)
        twin = blk(30, 99, 2)
        self.assertEqual(self.verdict(twin, [*session(*blocks[:2], twin), rolled_back(twin, blocks[1], 1),
                                             *[extended(x) for x in blocks[2:]]]), Verdict.ROLLED_BACK)

    def test_a_digest_the_log_never_extended_is_unknown(self):
        blocks = linear(7)
        self.assertEqual(self.verdict(blk(30, 99, 2), session(*blocks)), Verdict.UNLOGGED)


class SummaryTest(unittest.TestCase):
    STATE = {"epoch": 4, "treasury": 7,
             "protocolState": {"evolvingNonce": h(5), "candidateNonce": h(6), "epochNonce": h(7)}}

    def row(self, slot, verdict, epoch, **fields):
        return {"slot": slot, "hash": h(slot), "epoch": epoch, "verdict": verdict, "followerDepth": None,
                "referenceBlock": None, **fields}

    def compared(self, slot, epoch, scala):
        with tempfile.TemporaryDirectory() as t:
            path = pathlib.Path(t) / "digest.json"
            path.write_text(json.dumps(scala))
            differences = compare.compare_files({**self.STATE, "era": "conway"}, path)
        return self.row(slot, Verdict.COMPARE, epoch, matched=not differences, differenceCount=len(differences))

    def summarize(self, rows, agree=True):
        return finality.summarize(rows, len(rows), K, 25, blk(31, 31, 3), agree)

    def test_matched_and_excluded_digests_are_counted_with_their_reasons(self):
        rows = [self.compared(10, 1, self.STATE), self.row(20, Verdict.ROLLED_BACK, 2),
                self.compared(21, 2, self.STATE), self.row(30, Verdict.NOT_YET_IMMUTABLE, 3)]
        summary, failures = self.summarize(rows)
        self.assertEqual(failures, [])
        self.assertEqual((summary["compared"], summary["matched"], summary["excluded"]), (2, 2, 2))
        self.assertEqual(summary["excludedByReason"], {"rolledBack": 1, "notYetImmutable": 1})
        self.assertEqual([e["slot"] for e in summary["exclusions"]], [20, 30])
        self.assertEqual(summary["epochsWithoutMatch"], [3])
        self.assertEqual(summary["followerTip"], {"slot": 31, "hash": h(31), "blockNo": 3})
        written = json.loads(json.dumps(summary))
        self.assertEqual([r["verdict"] for r in written["results"]],
                         ["compare", "rolledBack", "compare", "notYetImmutable"])
        self.assertEqual(written["exclusions"][0]["verdict"], "rolledBack")

    def test_a_run_where_every_digest_is_excluded_fails(self):
        _, failures = self.summarize([self.row(20, Verdict.ROLLED_BACK, 2), self.row(30, Verdict.NOT_YET_IMMUTABLE, 3)])
        self.assertEqual(len(failures), 1)
        self.assertIn("no epoch-boundary state was compared and matched", failures[0])

    def test_a_perturbed_nonce_fails(self):
        perturbed = {**self.STATE, "protocolState": {**self.STATE["protocolState"], "epochNonce": h(8)}}
        row = self.compared(10, 1, perturbed)
        self.assertFalse(row["matched"])
        _, failures = self.summarize([self.compared(20, 2, self.STATE), row])
        self.assertEqual(len(failures), 1)
        self.assertIn("1 of 2 compared epoch-boundary states differ", failures[0])

    def test_a_divergence_fails(self):
        _, failures = self.summarize([self.compared(10, 1, self.STATE), self.row(20, Verdict.DIVERGED, 2)])
        self.assertEqual(len(failures), 1)
        self.assertIn("the other cannot adopt", failures[0])

    def test_final_chains_that_disagree_fail(self):
        _, failures = self.summarize([self.compared(10, 1, self.STATE)], agree=False)
        self.assertEqual(len(failures), 1)
        self.assertIn("the final chains disagree", failures[0])

    def test_an_unlogged_digest_fails(self):
        _, failures = self.summarize([self.compared(10, 1, self.STATE), self.row(20, Verdict.UNLOGGED, 2)])
        self.assertEqual(len(failures), 1)
        self.assertIn("never extended", failures[0])

    def test_an_error_in_a_compared_digest_fails(self):
        rows = [self.compared(10, 1, self.STATE), self.row(20, Verdict.COMPARE, 2, error="db-analyser failed")]
        summary, failures = self.summarize(rows)
        self.assertEqual(summary["errors"], 1)
        self.assertEqual(len(failures), 1)


class RunTest(unittest.TestCase):
    def test_an_undecodable_log_fails_the_comparison_instead_of_raising(self):
        from oracle import devnet
        with tempfile.TemporaryDirectory() as t:
            root = pathlib.Path(t)
            (root / "dump").mkdir()
            (root / "dump" / f"{10:012d}-{h(1)}.json").write_text("{}")
            (root / "follower.jsonl").write_bytes(b'{"event": "started"}\n\xff\xfe\n')
            summary, failures = devnet.run("pw-test", root)
        self.assertEqual(summary, {"digests": 1})
        self.assertEqual(len(failures), 1)
        self.assertIn("cannot be rebuilt from its log", failures[0])

    def test_an_unreadable_final_tip_fails_the_comparison(self):
        from oracle import devnet
        with tempfile.TemporaryDirectory() as t:
            root = pathlib.Path(t)
            (root / "dump").mkdir()
            (root / "dump" / f"{10:012d}-{h(1)}.json").write_text("{}")
            events = session(blk(10, 1, 0))
            (root / "follower.jsonl").write_text("".join(json.dumps(e) + "\n" for e in events))
            (root / devnet.FINAL_TIP).write_text("{not json")
            _, failures = devnet.run("pw-test", root)
        self.assertEqual(len(failures), 1)
        self.assertIn("cannot be rebuilt from its log", failures[0])


class BoundaryCoverageTest(unittest.TestCase):
    """The boundaries owed are the follower's own chain's, whether or not a digest was written of them."""
    def coverage(self, compared=(), **rows):
        from devnet.epochs import Epochs
        slots = (5, 20, 130, 160, 210, 330)
        blocks = [finality.Block(slot, h(n), n) for n, slot in enumerate(slots)]
        named = [{"hash": h(int(n[1:])), "slot": slots[int(n[1:])], **row} for n, row in rows.items()]
        return finality.boundary_coverage(named, blocks, Epochs(1, 10, 100), compared)

    def test_a_boundary_without_a_digest_fails(self):
        matched = {"verdict": finality.Verdict.COMPARE, "matched": True}
        self.assertEqual(self.coverage(b2=matched, b4=matched, b5=matched)[1], [])
        summary, failures = self.coverage(b2=matched, b5=matched)
        self.assertEqual(summary, {"matched": [2, 4], "notMatched": {3: "noDigest"}})
        self.assertIn("epochs [3] was not compared", failures[0])

    def test_a_boundary_not_yet_final_on_the_reference_is_named_and_no_failure(self):
        matched = {"verdict": finality.Verdict.COMPARE, "matched": True}
        waiting = {"verdict": finality.Verdict.NOT_YET_IMMUTABLE}
        self.assertEqual(self.coverage(b2=matched, b4=matched, b5=waiting),
                         ({"matched": [2, 3], "notMatched": {4: "notYetImmutable"}}, []))
        self.assertEqual(len(self.coverage(b2=matched, b4=matched, b5={"verdict": finality.Verdict.COMPARE})[1]), 1)


    def test_a_boundary_the_follower_may_still_roll_back_needs_another_matched_state_of_its_epoch(self):
        """Epoch 4's first block, at slot 330, is a volatile fork: neither a failure nor a match."""
        matched = {"verdict": finality.Verdict.COMPARE, "matched": True}
        volatile = {"verdict": finality.Verdict.NOT_FINAL_ON_FOLLOWER}
        rows = {"b2": matched, "b4": matched, "b5": volatile}
        summary = {"matched": [2, 3], "notMatched": {4: "notFinalOnFollower"}}
        self.assertEqual(self.coverage(compared=[340], **rows), (summary, []))
        for elsewhere in ((), [250]):  # epoch 3's
            with self.subTest(elsewhere=elsewhere):
                became, failures = self.coverage(compared=elsewhere, **rows)
                self.assertEqual((became, len(failures)), (summary, 1))
                self.assertIn("epochs [4] is not final on the follower", failures[0])

    def test_the_matched_states_of_a_run_are_read_from_its_comparisons(self):
        from devnet.compare import matched_slots
        answers = {"DebugNewEpochState": {"matched": True}, "GetUTxOWhole": {"matched": True}}
        rows = [{"era": "conway", "wholeState": {"slot": 340, "answers": answers}},
                {"era": "conway", "wholeState": {"slot": 350, "answers": {**answers, "GetUTxOWhole": {"matched": False}}}},
                {"era": "conway", "wholeState": {"slot": 355, "answers": {"DebugNewEpochState": {"matched": True}}}},
                {"era": "conway", "wholeState": {"skipped": "no common point"}}, {"tip": {"slot": 360}, "matched": True}]
        with tempfile.TemporaryDirectory() as t:
            file = pathlib.Path(t) / "compare.jsonl"
            self.assertEqual(matched_slots(file), set())
            file.write_text("".join(json.dumps(r) + "\n" for r in rows))
            self.assertEqual(matched_slots(file), {340})


class AnalyserTest(unittest.TestCase):
    """A db-analyser judges only a run of its own release: the follower's build and pool 1's node have to be it."""
    REVISION = {"11.1": "938cba990357ae7c4b7f95c8f75dd9d31174bbeb", "11.2": "206291115de9cc2c6661827e60748468062f421b",
                "12.0": "3d11801b2dbec354dfcd66943981f553a6b0093b",
                "12.0.0": "d9ee5c7aae585c611c1f16111da100955451b998",
                "11.2.1": "90bc1cd9380a78a63091ff673f8c5693152c8f60"}

    def analyser(self, content=None, version="11.2.4"):
        """A file for `--analyser`, by default the analyser of `version`, whose hash the table then has."""
        import dataclasses
        import hashlib
        from unittest.mock import patch
        from devnet.nodebuilds import NodeBuild
        from oracle import analyse
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        file = pathlib.Path(directory.name) / "db-analyser"
        own = f"the analyser of {version}".encode()
        file.write_bytes(own if content is None else content)
        build = {"11.2.4": NodeBuild.RELEASE_11_2, "12.0.1": NodeBuild.RELEASE_12_0}[version]
        entry = dataclasses.replace(analyse.ANALYSERS[build], sha256=hashlib.sha256(own).hexdigest())
        table = patch.dict(analyse.ANALYSERS, {build: entry})
        table.start()
        self.addCleanup(table.stop)
        return str(file)

    def require(self, build, images, analyser=None):
        from types import SimpleNamespace
        from unittest.mock import patch
        from oracle import devnet
        from devnet.nodebuilds import release_of
        with patch.object(devnet, "image_release",
                          side_effect=lambda name, image: release_of(f"git rev {self.REVISION[image[4:]]}\n")):
            devnet.require_analyser(SimpleNamespace(name="n", reference_build=build, node_image=images,
                                                    analyser=analyser))

    def test_a_run_of_another_build_or_node_is_refused(self):
        from oracle.analyse import REFERENCE_IMAGE as own
        given, given_12 = self.analyser(), self.analyser(version="12.0.1")
        for build, images in ((None, None), ("11.1", None), ("11.1", ["2=ref:12.0"]), ("11.1", [own]),
                              (None, [f"1={own}"]), (None, ["ref:12.0", f"1={own}"])):
            self.require(build, images)
        self.require("11.2", ["ref:11.2"], given)
        self.require("12.0", ["ref:12.0"], given_12)
        for build, images, analyser in (
                ("12.0", ["ref:12.0"], None), ("12.0", ["ref:12.0"], given), ("12.0", None, None),
                ("12.0", None, given_12), ("12.0", ["2=ref:12.0"], given_12), ("12.0", ["ref:11.2"], given_12),
                ("11.2", ["ref:11.2"], given_12), ("leios-rc-2026w47", ["ref:12.0"], given_12),
                ("leios-rc-2026w47", ["ref:11.2"], given), (None, ["ref:12.0"], None), (None, ["1=ref:12.0"], None),
                ("11.2", ["ref:11.2"], None), ("11.2", None, given), ("11.2", ["2=ref:11.2"], given),
                ("11.2", ["ref:12.0"], given), ("11.1", None, given), ("11.2", ["ref:11.2"], given + "-absent")):
            with self.subTest(build=build, images=images, analyser=analyser), \
                    self.assertRaisesRegex(SystemExit, "cannot judge a run of --reference-build"):
                self.require(build, images, analyser)

    def test_another_release_of_the_same_build_is_refused(self):
        given = self.analyser()
        with self.assertRaisesRegex(SystemExit, "pool 1 runs cardano-node 11.2.1, and the db-analyser is of 11.2.4"):
            self.require("11.2", ["ref:11.2.1"], given)
        with self.assertRaisesRegex(SystemExit, "pool 1 runs cardano-node 12.0.0, and the db-analyser is of 12.0.1"):
            self.require("12.0", ["ref:12.0.0"], self.analyser(version="12.0.1"))
        self.assertIn("pool 1 runs cardano-node 11.2.1", self.refused_run(self.start("11.2"), "11.2.1", given))

    def test_a_comparison_that_cannot_be_made_leaves_the_follower_running(self):
        """`devnet.py oracle` beside an 11.2.4 pool 1 and a running follower, but for what each case names."""
        import hashlib
        from types import SimpleNamespace
        from unittest.mock import patch
        from devnet import oracle_cmd
        from oracle import devnet
        given = self.analyser()
        pinned = hashlib.sha256(b"the analyser of 11.2.4").hexdigest()

        def ask(analyser=given, mirrored="11.2", digests=1, in_container=pinned):
            def docker(*args, **_):
                return SimpleNamespace(stdout=f"{in_container}  db-analyser\n" if "sha256sum" in args
                                       else f"git rev {self.REVISION['11.2']}\n")
            with tempfile.TemporaryDirectory() as t, \
                    patch.object(oracle_cmd, "data_root", return_value=pathlib.Path(t)), \
                    patch.object(devnet, "docker", side_effect=docker), \
                    patch.object(oracle_cmd, "docker", return_value=SimpleNamespace(stdout="running\n")), \
                    patch.object(devnet, "stop_follower", side_effect=AssertionError("stopped")):
                (pathlib.Path(t) / "follower.jsonl").write_text(
                    "".join(json.dumps(e) + "\n" for e in self.start(mirrored)))
                (pathlib.Path(t) / "dump").mkdir()
                for n in range(digests):
                    (pathlib.Path(t) / "dump" / f"{n}-{n:064x}.json").write_text("{}")
                oracle_cmd.oracle(SimpleNamespace(name="n", analyser=analyser))
        with self.assertRaisesRegex(AssertionError, "stopped"):  # nothing in its way
            ask()
        for name, case, why in (("no file", {"analyser": None}, "give --analyser"),
                                ("another file", {"analyser": __file__}, "is not the db-analyser"),
                                ("a follower of another build", {"mirrored": "11.1"}, "names \\['11.1'\\] as what"),
                                ("no digests", {"digests": 0}, "wrote no state digests"),
                                ("another program in the container", {"in_container": "00"}, "SHA-256 is 00")):
            with self.subTest(name), self.assertRaisesRegex(SystemExit, f"{why}.*the follower was left as it is"):
                ask(**case)

    def test_a_node_of_no_known_release_is_a_failure_of_the_comparison(self):
        self.REVISION = {**self.REVISION, "unknown": "ab" * 20}
        self.assertIn("oracle: ", self.refused_run(self.start("11.2"), "unknown", self.analyser(), in_container="00"))

    def test_another_file_is_not_the_analyser(self):
        with self.assertRaisesRegex(SystemExit, "is not the db-analyser of 11.2.4"):
            self.require("11.2", ["ref:11.2"], self.analyser(b"the one of 11.1.3"))

    @staticmethod
    def start(*builds, reached=True):
        """The log of one start of the follower that names `builds`; `reached`: it got to its `started` line."""
        return [{"event": "plutusVm", "vm": "scarab"}, *({"event": "referenceBuild", "build": b} for b in builds),
                *([started()] if reached else [])]

    def refused_run(self, log, node, analyser=None, in_container=None):
        """`run` over a follower whose log is `log`, beside a pool 1 whose node is of the build `node`, where the
        analyser in the container has the SHA-256 `in_container` (None: the pinned one of `node`); its failure."""
        from types import SimpleNamespace
        from unittest.mock import patch
        from oracle import analyse, devnet
        pinned = {b.value: r.sha256 for b, r in analyse.ANALYSERS.items()}

        def docker(*args, **_):
            asked = args[-1]
            if "--version" in asked:
                return SimpleNamespace(stdout=f"cardano-node\ngit rev {self.REVISION[node]}\n")
            if args[2] == "mkdir" or "mkdir" in asked:
                raise AssertionError("the container's user may not write there")
            if args[2] == "cat":
                return SimpleNamespace(stdout="{}")
            if args[2] == "sha256sum":
                return SimpleNamespace(stdout=f"{in_container or pinned[node]}  {asked}\n")
            return SimpleNamespace(stdout="/bin/db-analyser\n")

        with tempfile.TemporaryDirectory() as t:
            root = pathlib.Path(t)
            (root / "dump").mkdir()
            (root / "dump" / f"{10:012d}-{h(1)}.json").write_text("{}")
            (root / "follower.jsonl").write_text("".join(json.dumps(e) + "\n" for e in log))
            with patch.object(devnet, "follower_chain", return_value=None), \
                    patch.object(devnet, "security_param", return_value=K), \
                    patch.object(devnet, "copy_db", side_effect=AssertionError("the analyser was used")), \
                    patch.object(devnet, "put_file"), \
                    patch.object(devnet, "docker", side_effect=docker):
                summary, failures = devnet.run("pw-test", root, log=lambda _: None, analyser=analyser)
        self.assertEqual((summary, len(failures)), ({"digests": 1}, 1))
        return failures[0]

    def test_a_follower_that_mirrored_another_build_is_not_compared(self):
        # a mixed cluster, whose pool 1 runs the container's own node
        own, start = self.start("11.1"), self.start
        for name, log in {
                "12.0": start("12.0"), "11.2": start("11.2"), "no session": [], "no build": start(),
                "a second start of 12.0": [*own, *start("12.0")], "a first one": [*start("12.0"), *own],
                "a second start that names none": [*own, *start()], "a first one that names none": [*start(), *own],
                "the build of a start that failed": [*start("11.1", reached=False), *start()],
                "a start of 12.0 that lost its line": [*own, *start("12.0", reached=False)],
                "a failed one of 12.0": [*start("12.0", reached=False), *own]}.items():
            with self.subTest(name):
                self.assertIn("the follower's log names", self.refused_run(log, "11.1"))
        for log in (own, [*own, *own], [*start("11.1", reached=False), *own]):
            with self.assertRaisesRegex(AssertionError, "the analyser was used"):
                self.refused_run(log, "11.1")

    def test_a_cluster_whose_first_pool_runs_another_node_is_not_compared(self):
        self.assertIn("give --analyser", self.refused_run(self.start("11.1"), "11.2"))
        self.assertIn("give --analyser, the one of 12.0.1", self.refused_run(self.start("12.0"), "12.0"))
        for node, version in (("11.2", "11.2.4"), ("12.0", "12.0.1")):
            self.assertIn("the follower's log names",
                          self.refused_run(self.start("11.1"), node, self.analyser(version=version)))

    def compared_run(self, build, analyser, logged=None, **said):
        """`run` over one digest of a chain of two epochs: (summary, failures, the programs the container ran, the
        layout its states were read in). `said` is what the reading says beside the state; `logged` gets the log."""
        from types import SimpleNamespace
        from unittest.mock import patch
        from oracle import analyse, compare, devnet
        pinned = {b.value: r.sha256 for b, r in analyse.ANALYSERS.items()}
        chain = [finality.Block(slot, h(n), n) for n, slot in enumerate((90, 110, 120, 130, 140, 150))]
        ran, layouts = [], []

        def docker(*args, **_):
            if args[2] in ("cat", "sha256sum"):
                return SimpleNamespace(stdout="{}" if args[2] == "cat" else f"{pinned[build]}  x\n")
            if "--version" in args[-1]:
                return SimpleNamespace(stdout=f"git rev {self.REVISION[build]}\n")
            if "--db" not in args:
                return SimpleNamespace(stdout="/bin/db-analyser\n")
            ran.append(args[2])
            blocks = "".join(f"BlockNo {b.block_no}\tSlotNo {b.slot}\t{b.hash}\n" for b in chain)
            return SimpleNamespace(returncode=0, stderr="", stdout=blocks + "ImmutableDB tip: Point (SlotNo 150, x)\n")

        def process(argv, **_):
            ran.append(argv[3])
            return SimpleNamespace(returncode=0, stderr="", stdout="Snapshot stored at SlotNo 110")

        def reduced(_, layout):
            layouts.append(layout)
            return {"point": {"hash": h(1)}, "era": "Conway", "epoch": 1, "utxo": {"count": 1}, **said}
        with tempfile.TemporaryDirectory() as t:
            root = pathlib.Path(t)
            for directory in ("dump", "genesis"):
                (root / directory).mkdir()
            (root / "genesis" / "shelley-genesis.json").write_text(json.dumps({"epochLength": 100}))
            (root / "dump" / f"{110:012d}-{h(1)}.json").write_text(json.dumps({"epoch": 1}))
            (root / "follower.jsonl").write_text("".join(json.dumps(e) + "\n" for e in self.start(build)))
            follower = finality.FollowerChain(chain, {b.hash for b in chain})
            with patch.object(devnet, "follower_chain", return_value=follower), \
                    patch.object(devnet, "security_param", return_value=K), patch.object(devnet, "copy_db"), \
                    patch.object(devnet, "put_file"), patch.object(devnet, "export_snapshot"), \
                    patch.object(devnet, "docker", side_effect=docker), \
                    patch.object(analyse.subprocess, "run", side_effect=process), \
                    patch.object(devnet.ledger, "reduced", side_effect=reduced), \
                    patch.object(compare, "compare_files", return_value=[]):
                summary, failures = devnet.run("n", root, log=(lambda _: None) if logged is None else logged.append,
                                               analyser=analyser, wait_seconds=0)
        return summary, failures, set(ran), layouts

    def test_a_run_is_compared_with_the_analyser_of_its_own_release(self):
        from oracle.analyse import GIVEN, IN_IMAGE
        from oracle.ledger import Layout
        given, given_12 = self.analyser(), self.analyser(version="12.0.1")
        for build, analyser, version, program, layout in (
                ("11.1", None, "11.1.3", IN_IMAGE, Layout.NODE_11_1), ("11.2", given, "11.2.4", GIVEN, Layout.NODE_11_2),
                ("12.0", given_12, "12.0.1", GIVEN, Layout.NODE_12_0)):
            summary, failures, ran, layouts = self.compared_run(build, analyser)
            with self.subTest(build):
                self.assertEqual((failures, summary["matched"], summary["analyser"]["version"]), ([], 1, version))
                self.assertEqual((ran, layouts), ({program}, [layout]))
                self.assertEqual(summary["boundaries"], {"matched": [1], "notMatched": {}})

    def test_a_result_says_what_was_not_compared(self):
        for said in ({}, {"notProjected": ["a pool's BLS key"]}):
            logged = []
            summary, failures, _, _ = self.compared_run("12.0", self.analyser(version="12.0.1"), logged, **said)
            with self.subTest(said):
                self.assertEqual((failures, summary["matched"]), ([], 1))
                self.assertIn("not equality of the whole state", summary["neverCompared"]["scope"])
                self.assertEqual(summary["neverCompared"]["knownOmissions"],
                                 [{"part": part, "reason": reason} for part, reason in ledger.NEVER_COMPARED])
                for row in (summary["results"][0], logged[-1]):
                    self.assertEqual({k: v for k, v in row.items() if k == "notProjected"}, said)

    def test_a_given_analyser_reads_a_configuration_with_every_genesis_hash(self):
        from types import SimpleNamespace
        from unittest.mock import patch
        from devnet.nodebuilds import NodeBuild
        from oracle import analyse, devnet
        node = {"ByronGenesisFile": "byron-genesis.json", "ShelleyGenesisFile": "shelley-genesis.json",
                "ConwayGenesisFile": "conway-genesis.json", "ConwayGenesisHash": "kept",
                "DijkstraGenesisFile": "dijkstra-genesis.json", "PeerSharing": False}

        def docker(*args, **_):
            return SimpleNamespace(stdout=json.dumps(node) if args[2] == "cat" else f"{args[3]}:{args[-1]}\n")
        with patch.object(devnet, "docker", side_effect=docker), patch.object(devnet, "put_file") as written:
            self.assertEqual(devnet.analyser_config("n", analyse.ANALYSERS[NodeBuild.RELEASE_11_1]), devnet.CONFIG)
            written.assert_not_called()
            for build in (NodeBuild.RELEASE_11_2, NodeBuild.RELEASE_12_0):
                path = devnet.analyser_config("n", analyse.ANALYSERS[build])
                self.assertNotEqual(path, devnet.CONFIG)
                self.assertEqual((written.call_args.args[1], json.loads(written.call_args.args[2])), (path, {
                    **node, "ByronGenesisHash": f"byron:{devnet.ENV}/byron-genesis.json",
                    "ShelleyGenesisHash": f"hash:{devnet.ENV}/shelley-genesis.json",
                    "DijkstraGenesisHash": f"hash:{devnet.ENV}/dijkstra-genesis.json"}))

    def test_another_program_in_the_container_judges_nothing(self):
        for build, analyser in (("11.1", None), ("11.2", self.analyser()), ("12.0", self.analyser(version="12.0.1"))):
            with self.subTest(build):
                self.assertIn("the container's /bin/db-analyser is not the db-analyser of",
                              self.refused_run(self.start(build), build, analyser, in_container=h(5)))


class StopFollowerTest(unittest.TestCase):
    """`stop_follower` against a scripted docker: SIGCONT and the follower's removal in every outcome."""
    TIP = {"point": {"slot": 40, "hash": h(4)}}

    def run_stop(self, stop=0, remove=0):
        """stop/remove: 0 (exit 0), a nonzero exit code, or "timeout" (after delivery, for stop)."""
        import subprocess
        from types import SimpleNamespace
        from oracle import devnet
        calls = []

        def docker(*args, check=True, capture=True, timeout=None):
            calls.append(args)
            if args[0] == "exec" and args[1].endswith("-ref") and "kill -STOP" in args[-1]:
                if stop == "timeout":
                    raise subprocess.TimeoutExpired(args, timeout)
                return SimpleNamespace(returncode=stop, stdout="", stderr="")
            if args[0] == "exec" and args[1].endswith("-scala"):
                return SimpleNamespace(returncode=0, stdout=json.dumps(self.TIP), stderr="")
            if args[0] == "rm":
                if remove == "timeout":
                    raise subprocess.TimeoutExpired(args, timeout)
                return SimpleNamespace(returncode=remove, stdout="", stderr="")
            if args[0] == "ps":
                return SimpleNamespace(returncode=0, stdout="" if remove == 0 else "abc\n", stderr="")
            return SimpleNamespace(returncode=0, stdout="", stderr="")

        listing = SimpleNamespace(stdout=f"7 /bin/sh -c cardano-node run --database-path {devnet.NODE_DB} \n"
                                         f"9 cardano-node run --database-path {devnet.NODE_DB} --port 1\n")
        saved = devnet.docker, devnet.in_ref
        devnet.docker, devnet.in_ref = docker, lambda name, script, timeout=300: listing
        try:
            with tempfile.TemporaryDirectory() as t:
                root = pathlib.Path(t)
                try:
                    devnet.stop_follower("pw-test", root, settle_seconds=0, attempts=2)
                    raised = None
                except SystemExit as e:
                    raised = str(e)
                recorded = (root / devnet.FINAL_TIP).exists()
        finally:
            devnet.docker, devnet.in_ref = saved
        kills = [c[-1] for c in calls if c[0] == "exec" and "kill" in c[-1]]
        return kills, recorded, raised

    def test_the_settled_tip_is_recorded_and_the_node_continued(self):
        kills, recorded, raised = self.run_stop()
        self.assertEqual(kills, ["kill -STOP 9", "kill -CONT 9"])
        self.assertTrue(recorded)
        self.assertIsNone(raised)

    def test_a_timeout_after_the_stop_was_delivered_still_continues_the_node(self):
        kills, recorded, raised = self.run_stop(stop="timeout")
        self.assertEqual(kills, ["kill -STOP 9", "kill -CONT 9"])
        self.assertFalse(recorded)
        self.assertIsNone(raised)

    def test_a_removal_that_times_out_or_fails_records_no_tip_and_fails(self):
        for remove in ("timeout", 1):
            with self.subTest(remove=remove):
                kills, recorded, raised = self.run_stop(remove=remove)
                self.assertEqual(kills, ["kill -STOP 9", "kill -CONT 9"])
                self.assertFalse(recorded)
                self.assertIn("could not be confirmed removed", raised)



class NodePidTest(unittest.TestCase):
    """`node_pid` finds a reference node by its program's file name and its database, never by the shell that
    started it."""

    def pid(self, listing, node=1):
        from types import SimpleNamespace
        from oracle import devnet
        saved = devnet.in_ref
        devnet.in_ref = lambda name, script, timeout=300: SimpleNamespace(stdout=listing)
        try:
            return devnet.node_pid("pw-test", node)
        finally:
            devnet.in_ref = saved

    def test_the_full_path_cardano_testnet_starts_is_found(self):
        from oracle import devnet
        db1, db2 = devnet.NODE_DB, devnet.NODE_DB.replace("node1", "node2")
        listing = ("5 /bin/sh -c cd /work/env && cardano-testnet cardano --node-env /work/env \n"
                   f"7 /opt/reference/bin/cardano-node run --config c.json --database-path {db1} --port 1 \n"
                   f"8 /opt/reference/bin/cardano-node run --config c.json --database-path {db2} --port 2 \n")
        self.assertEqual(self.pid(listing), 7)
        self.assertEqual(self.pid(listing, node=2), 8)
        self.assertIsNone(self.pid(listing, node=3))

    def test_a_node_started_by_name_is_found_and_not_its_shell(self):
        from oracle import devnet
        listing = (f"7 /bin/sh -c cd /work/env && cardano-node run --database-path {devnet.NODE_DB} > /work/n.log \n"
                   f"9 cardano-node run --database-path {devnet.NODE_DB} --port 1 \n")
        self.assertEqual(self.pid(listing), 9)

    def test_another_program_or_two_nodes_on_one_database_give_none(self):
        from oracle import devnet
        db = devnet.NODE_DB
        self.assertIsNone(self.pid(f"4 /opt/reference/bin/cardano-node-chairman run --database-path {db} \n"))
        self.assertIsNone(self.pid(f"4 /opt/reference/bin/cardano-node --version --database-path {db} \n"))
        self.assertIsNone(self.pid(f"4 cardano-node run --database-path {db} \n"
                                   f"6 /opt/reference/bin/cardano-node run --database-path {db} \n"))

class LoadTest(unittest.TestCase):
    def test_digests_that_share_a_slot_are_separate(self):
        with tempfile.TemporaryDirectory() as t:
            for n in (1, 2):
                (pathlib.Path(t) / f"{100:012d}-{h(n)}.json").write_text("{}")
            (pathlib.Path(t) / f"{100:012d}-{h(1)}.full").write_text("{}")
            dumps = finality.load(t)
        self.assertEqual([(d.slot, d.hash) for d in dumps], [(100, h(1)), (100, h(2))])


if __name__ == "__main__":
    unittest.main()
