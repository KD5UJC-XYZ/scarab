# SPDX-License-Identifier: Apache-2.0
"""Unit tests for the `leios-elections` scenario (`devnet/scenarios/leios_elections.py`, #1677): the reading of the
reference nodes' and Scarab's logs and the judge, which fails a seat that votes twice in an election and Scarab's
voter signing a second vote, and finds evidence that is missing, cut short, unreadable or shows no competing
election incomplete, not passed. No Docker.

Run from the repository root:  python3 -m unittest discover -s scripts/tests -v
"""
import itertools
import json
import pathlib
import random
import sys
import tempfile
import unittest
import unittest.mock
from datetime import datetime, timedelta, timezone

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))

from devnet import cli  # noqa: E402
from devnet.scenarios import leios_elections as le  # noqa: E402

BASE = datetime(2026, 12, 6, 1, 0, tzinfo=timezone.utc)
CLOCK = itertools.count()
# the cardano-node revision of rc-2026w49, whose logs these are
W49_REVISION = "2d43d1c55d653dcdea665f638d24bc5a5349391a"


def at():
    """A log time after every one made before it, with microseconds as Scarab writes them."""
    return (BASE + timedelta(milliseconds=next(CLOCK))).strftime("%Y-%m-%dT%H:%M:%S.%fZ")


def ref_line(kind, **fields):
    return json.dumps({"at": at(), "ns": "x", "data": {"kind": kind, **fields}, "sev": "Info"})


def ref_text(lines, end=True):
    """A whole reference log around `lines`: its preamble, its start and forging loop, and (with `end`) the closing of
    its ChainDB, ended by a newline."""
    head = ["cardano-config: unrecognised configuration key(s): LeiosMinOfferLead (ignored)",
            ref_line("OpenedDB"), ref_line("TraceStartLeadershipCheck", slot=0)]
    return "\n".join(head + lines + ([ref_line("TraceOpenEvent.ClosedDB")] if end else [])) + "\n"


def announced(slot, rb):
    return ref_line("LeiosBlockAnnounced", ebSlot=slot, ebHash=f"eb-{rb}", rbHash=rb)


def voted(slot, rb, seat):
    return ref_line("LeiosVoted", ebSlot=slot, ebHash=f"eb-{rb}", vote={"rbHash": rb, "voterId": seat})


def acquired(rb, seat):
    return ref_line("LeiosVoteAcquired", peer={"connectionId": "a b"}, tally=0.4, weight=0.2,
                    vote={"rbHash": rb, "voterId": seat})


def scarab_events(events, end=True):
    """Scarab's whole log around `events`: its start and its forging, and (with `end`) its shutdown snapshot."""
    whole = ([{"event": "started"}, {"event": "forgeStarted"}] + events
             + ([{"event": "shutdownSnapshot", "written": False}] if end else []))
    return [e if "at" in e else {**e, "at": at()} for e in whole]


def scarab_voted(rb, seat=1):
    return {"event": "leiosVoted", "ebHash": "ee", "ebSlot": 100, "rbHash": rb, "seat": seat}


# slot 100's election has two blocks: `rbA` of reference node 1 and `rbB` of Scarab, whose seat is 1; slot 104's one
def node1(extra=()):
    return ref_text([announced(100, "rbA"), voted(100, "rbA", 0), announced(104, "rbC"), voted(104, "rbC", 0),
                     acquired("rbA", 1), acquired("rbA", 2), *extra])


def node3(extra=()):
    return ref_text([voted(100, "rbA", 2), acquired("rbA", 0), acquired("rbA", 1), *extra])


def scarab(extra=()):
    return scarab_events([{"event": "leiosBlockAnnounced", "ebSlot": 100, "ebHash": "eb-rbB", "rbHash": "rbB"},
                          scarab_voted("rbA"), {"event": "leiosVoteAcquired", "connection": 3, "rbHash": "rbA",
                                                "seat": 0, "weight": "1/5", "tally": "2/5", "threshold": "3/4"},
                          *extra])


def producers(n1=None, n3=None, s=None):
    return {"reference node 1": le.reference_log(node1() if n1 is None else n1, False),
            "reference node 3": le.reference_log(node3() if n3 is None else n3, False),
            le.SCARAB: le.scarab_log(scarab() if s is None else s)}


EXPECTED = ["reference node 1", "reference node 3", le.SCARAB]


class JudgeTest(unittest.TestCase):
    def test_one_vote_per_seat_in_a_competing_election_passes(self):
        v = le.judge(producers(), EXPECTED)
        self.assertEqual(v["verdict"], "passed", v)
        self.assertEqual((v["competing"], v["competingVotedIn"], v["scarabCompeting"]), (1, 1, 1))
        self.assertEqual(v["seats"], [0, 1, 2])

    def test_a_seat_seen_voting_for_both_blocks_of_an_election_fails(self):
        # node 3 acquired seat 1's vote for Scarab's competing block
        v = le.judge(producers(n3=node3([acquired("rbB", 1)])), EXPECTED)
        self.assertEqual(v["verdict"], "failed")
        self.assertEqual(len(v["problems"]), 1)
        self.assertIn("seat 1 voted twice in the election of slot 100", v["problems"][0])
        self.assertIn("reference node 3", v["problems"][0])

    def test_a_reference_node_voting_twice_in_an_election_fails(self):
        v = le.judge(producers(n1=node1([voted(100, "rbB", 0)])), EXPECTED)
        self.assertEqual(v["verdict"], "failed")
        self.assertIn("seat 0 voted twice in the election of slot 100", v["problems"][0])

    def test_scarab_signing_a_second_vote_fails_though_none_was_relayed(self):
        for reason in ("VoteNotAdded AlreadyKnown", "voteRejected: AlreadyKnown"):
            s = scarab([{"event": "leiosNotVoted", "ebSlot": 100, "ebHash": "eb-rbB", "reason": reason}])
            v = le.judge(producers(s=s), EXPECTED)
            self.assertEqual(v["verdict"], "failed", reason)
            self.assertIn("scarab's voter signed a second vote in the election of slot 100", v["problems"][0])

    def test_a_reference_node_signing_a_second_vote_fails(self):
        n1 = node1([ref_line("LeiosNotVoted", ebSlot=100, ebHash="eb-rbB", reason="VoteNotAdded AlreadyKnown")])
        v = le.judge(producers(n1=n1), EXPECTED)
        self.assertEqual(v["verdict"], "failed")
        self.assertIn("reference node 1's voter signed a second vote in the election of slot 100", v["problems"][0])
        other = node1([ref_line("LeiosNotVoted", ebSlot=100, ebHash="eb-rbB", reason="Superseded (SlotNo 101)")])
        self.assertEqual(le.judge(producers(n1=other), EXPECTED)["verdict"], "passed")

    def test_another_reason_not_to_vote_is_no_second_vote(self):
        s = scarab([{"event": "leiosNotVoted", "ebSlot": 100, "ebHash": "eb-rbB", "reason": "Superseded (SlotNo 101)"}])
        self.assertEqual(le.judge(producers(s=s), EXPECTED)["verdict"], "passed")

    def test_a_double_vote_fails_even_where_evidence_is_also_incomplete(self):
        v = le.judge(producers(n1=node1([voted(100, "rbB", 0)]), n3=node3()[:-1]), EXPECTED)
        self.assertEqual(v["verdict"], "failed")
        self.assertTrue(v["incomplete"])


class AbsenceOfEvidenceTest(unittest.TestCase):
    """An absence of double votes is evidence only where every log was read whole: each gap is incomplete."""

    def assertIncomplete(self, v, needle):
        self.assertEqual(v["verdict"], "incomplete", v)
        self.assertTrue(any(needle in i for i in v["incomplete"]), v["incomplete"])

    def test_a_missing_log_is_incomplete(self):
        ps = producers()
        ps["reference node 3"] = le.reference_log(None, False)
        self.assertIncomplete(le.judge(ps, EXPECTED), "reference node 3: missing")
        del ps["reference node 3"]
        self.assertIncomplete(le.judge(ps, EXPECTED), "reference node 3: no log read")

    def test_an_empty_log_is_incomplete(self):
        self.assertIncomplete(le.judge(producers(n3=""), EXPECTED), "reference node 3: empty")
        self.assertIncomplete(le.judge(producers(s=[]), EXPECTED), "scarab: empty")

    def test_a_log_cut_short_is_incomplete(self):
        # its last line without a newline, and without the producer's orderly end
        self.assertIncomplete(le.judge(producers(n3=node3()[:-1]), EXPECTED), "reference node 3: cut short")
        self.assertIncomplete(le.judge(producers(n3=ref_text([voted(100, "rbA", 2)], end=False)), EXPECTED),
                              "reference node 3: no end record")
        cut = le.scarab_log(scarab_events([scarab_voted("rbA")], end=False), cut='{"event":"leiosVo')
        ps = producers()
        ps[le.SCARAB] = cut
        v = le.judge(ps, EXPECTED)
        self.assertIncomplete(v, "scarab: cut short")
        self.assertIncomplete(v, "scarab: no end record")

    def test_a_record_that_does_not_parse_or_lacks_a_field_is_incomplete(self):
        self.assertIncomplete(le.judge(producers(n3=node3(['{"at": "x", "data": [}'])), EXPECTED),
                              "records that do not parse")
        lacking = ref_line("LeiosVoted", ebSlot=100, vote={"rbHash": "rbA"})
        self.assertIncomplete(le.judge(producers(n3=node3([lacking])), EXPECTED), "vote.voterId")
        s = scarab([{"event": "leiosVoted", "rbHash": "rbA"}])
        self.assertIncomplete(le.judge(producers(s=s), EXPECTED), "leiosVoted: seat")

    def test_a_vote_for_a_block_of_no_known_slot_is_incomplete(self):
        # the block's announcement is in no log read: its election cannot be told
        self.assertIncomplete(le.judge(producers(n3=node3([acquired("rbZ", 4)])), EXPECTED), "no known slot")

    def test_no_competing_election_voted_in_is_incomplete(self):
        s = scarab_events([scarab_voted("rbC")])
        n1 = ref_text([announced(104, "rbC"), voted(104, "rbC", 0)])
        n3 = ref_text([acquired("rbC", 0), acquired("rbC", 1)])
        self.assertIncomplete(le.judge(producers(n1=n1, n3=n3, s=s), EXPECTED),
                              "no election with two blocks was voted in")

    def test_scarab_voting_in_no_competing_election_is_incomplete(self):
        s = scarab_events([{"event": "leiosBlockAnnounced", "ebSlot": 100, "ebHash": "eb-rbB", "rbHash": "rbB"},
                           scarab_voted("rbC")])
        self.assertIncomplete(le.judge(producers(s=s), EXPECTED), "Scarab voted in no election that had two blocks")
        self.assertIncomplete(le.judge(producers(s=scarab_events([])), EXPECTED), "Scarab voted in no election")

    def test_a_block_placed_in_two_slots_is_incomplete(self):
        self.assertIncomplete(le.judge(producers(n3=node3([announced(101, "rbA")])), EXPECTED),
                              "is placed in slots [100, 101]")

    def test_the_order_of_a_logs_lines_does_not_change_the_verdict(self):
        for seed in range(5):
            body = node3().split("\n")[:-1]
            shuffled = body[:1] + random.Random(seed).sample(body[1:], len(body) - 1)
            self.assertEqual(le.judge(producers(n3="\n".join(shuffled) + "\n"), EXPECTED)["verdict"], "passed")
            events = scarab()
            self.assertEqual(
                le.judge(producers(s=random.Random(seed).sample(events, len(events))), EXPECTED)["verdict"],
                "passed")
            doubled = node3([acquired("rbB", 1)]).split("\n")[:-1]
            mixed = doubled[:1] + random.Random(seed).sample(doubled[1:], len(doubled) - 1)
            self.assertEqual(le.judge(producers(n3="\n".join(mixed) + "\n"), EXPECTED)["verdict"], "failed")


class RunTest(unittest.TestCase):
    def test_a_finished_run_is_judged_from_its_files(self):
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d)
            (root / "node1.log").write_text(node1())
            (root / "node3.log").write_text(node3())
            (root / "follower.jsonl").write_text("".join(json.dumps(e) + "\n" for e in scarab()))
            (root / "leios.json").write_text(json.dumps({"nodeRevision": W49_REVISION}))
            v = le.judge_run(root, 3, 2)
            self.assertEqual(v["verdict"], "passed", v)
            (root / "node3.log").unlink()
            self.assertEqual(le.judge_run(root, 3, 2)["verdict"], "incomplete")

    def test_a_run_kept_before_it_recorded_its_revision_is_judged_by_its_image(self):
        # the rc-2026w49 image as re-cut on 2026-12-04, which reports cardano-node 78843ec2
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d)
            (root / "node1.log").write_text(node1())
            (root / "node3.log").write_text(node3())
            (root / "follower.jsonl").write_text("".join(json.dumps(e) + "\n" for e in scarab()))
            (root / "leios.json").write_text(json.dumps({"image": "ghcr.io/input-output-hk/ouroboros-leios/cardano-"
                                                                  "node-testnet@sha256:eb2296ddbfad5a59ab7dff9c288bfc88"
                                                                  "ef2c6021b93e119dba181ee0eb32ff3f"}))
            self.assertEqual(le.judge_run(root, 3, 2)["verdict"], "passed")

    def test_a_run_that_names_no_node_revision_is_no_verdict(self):
        # its logs cannot be read without knowing which build wrote them (`leios_traces.translates`)
        with tempfile.TemporaryDirectory() as d:
            root = pathlib.Path(d)
            (root / "node1.log").write_text(node1())
            unknown_image = {"image": "ghcr.io/input-output-hk/ouroboros-leios/cardano-node-testnet@sha256:" + "0" * 64}
            # a revision recorded as unknown stays unknown, whatever image is named beside it
            known_image = "x@sha256:eb2296ddbfad5a59ab7dff9c288bfc88ef2c6021b93e119dba181ee0eb32ff3f"
            for summary in (None, {}, unknown_image, {"nodeRevision": "0" * 40, **unknown_image},
                            {"nodeRevision": None, "image": known_image}):
                if summary is not None:
                    (root / "leios.json").write_text(json.dumps(summary))
                with self.assertRaises(SystemExit) as stopped:
                    le.judge_run(root, 3, 2)
                self.assertTrue(str(stopped.exception.code).startswith("INCOMPLETE"))

    def test_the_command_is_a_run_and_rejudges_a_run_directory(self):
        self.assertIn("leios-elections", cli.RUNS)
        with unittest.mock.patch.object(sys, "argv", ["devnet.py", "leios-elections", "--rejudge", "/nowhere"]), \
                unittest.mock.patch.object(cli, "run") as run:
            cli.main()
        args = run.call_args.args[0]
        self.assertEqual((args.rejudge, args.active_slots_coeff, args.forger, args.security_param, args.load_txs),
                         ("/nowhere", 0.2, 2, 10, 2000))


if __name__ == "__main__":
    unittest.main()
