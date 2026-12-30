# SPDX-License-Identifier: Apache-2.0
"""The `leios-elections` scenario (#1677): elections that compete, and no producer, Scarab included, voting twice in
one.

An election is a slot's: a committee seat votes at most once in the election of a slot, so never for two endorser
blocks (EBs) announced in one slot by competing ranking blocks (RBs). rc-2026w49's voter guarantees it by
construction: the keeper of the vote rounds raises the slot below which no round becomes current past every slot the
node voted in, and the voter works on the current round only (`runLeiosVoting`, ouroboros-consensus a65b396b
`ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/Voting.hs:200-211, 266-270`), and its vote
state keeps one vote per seat and election slot besides (`slotVotes`, `Leios/VoteState.hs:129-137`).

The cluster is `leios-traffic`'s with the Scala node as one forging and voting pool (`--follow --follow-forge`),
under its padded load, with a higher active slot coefficient (`--active-slots-coeff`, 0.2 here against the testnet's
0.05), so that two pools often lead one slot: each forges its RB, and with the mempool past an RB both announce an
EB, so the election of that slot has two blocks, and the nodes that see both choose one by the chain's tiebreak, some
after voting for the other's EB was possible. The load runs until `--certificates` certifying blocks are forged.

The judge (`judge`) reads, after the run, every producer's log: each reference node's own votes (`LeiosVoted`: its
EB's slot, the announcing RB's hash and the seat, `voterId`), the votes it acquired from its peers (`LeiosVoteAcquired`
of the relay: RB hash and seat), and its announcements (`LeiosBlockAnnounced`: EB slot and RB hash); Scarab's votes
(`leiosVoted`: RB hash and seat), the votes it acquired (`leiosVoteAcquired`), its announcements
(`leiosBlockAnnounced`), and its vote not added because its seat had voted in the election already
(`leiosNotVoted` with `VoteNotAdded AlreadyKnown`, or the rc-2026w47 voter's `voteRejected: AlreadyKnown`), and a
reference node's (`LeiosNotVoted` with `VoteNotAdded AlreadyKnown`): a second vote a producer's voter signed, which its
vote state refused. A node's vote state keeps the first vote of a seat in an election (`hasSeenVote`, a65b396b
`Leios/VoteState.hs:152-167`), so one node's relay records show at most one vote of a seat there; a double vote shows
in two nodes' records, or in a producer's own lines. Each vote is placed in the election of its RB's slot, read from
the announcements and the reference nodes' own votes. The verdict:

- **failed** when a seat voted for two RBs in one election (any producer's evidence: its own vote, or a peer's
  relay), or a producer's voter signed a second vote in an election;
- **incomplete** (CNF-2) when a log is missing, empty, cut short, holds a record that does not parse or lacks a
  field the judge reads, or lacks its producer's start or orderly end; when a vote's RB has no known slot (its
  announcement is not in any log); when no election had two blocks that were voted for; or when Scarab voted in
  no election, or in no election that had two blocks: the absence of a double vote then shows nothing;
- **passed** otherwise.
"""
import json
import pathlib
from collections import defaultdict
from types import SimpleNamespace
from .. import leios_traces
from ..util import SINGLE_FOLLOWER, data_root, read_final_log
from . import leios_traffic as lt
from .leios_regimes import (EXAMPLES, REFERENCE_PREAMBLE, REFERENCE_RECORDS, SCARAB_RECORDS, lacking, log_problems,
                            unreadable, usability)

SCARAB = "scarab"
# the reference records the judge reads, with the fields it reads; a vote's fields are under `vote`
REFERENCE_VOTED = "LeiosVoted"
REFERENCE_ACQUIRED = "LeiosVoteAcquired"
REFERENCE_ANNOUNCED = "LeiosBlockAnnounced"
REFERENCE_NOT_VOTED = "LeiosNotVoted"
REFERENCE_FIELDS = {REFERENCE_VOTED: {"ebSlot": int, "vote": dict}, REFERENCE_ACQUIRED: {"vote": dict},
                    REFERENCE_ANNOUNCED: {"ebSlot": int, "rbHash": str},
                    REFERENCE_NOT_VOTED: {"ebSlot": int, "reason": str}}
VOTE_FIELDS = {"rbHash": str, "voterId": int}
SCARAB_FIELDS = {"leiosVoted": {"rbHash": str, "seat": int}, "leiosVoteAcquired": {"rbHash": str, "seat": int},
                 "leiosBlockAnnounced": {"ebSlot": int, "rbHash": str},
                 "leiosNotVoted": {"ebSlot": int, "reason": str}}
# Scarab's reason when its vote state refused a vote of a seat that voted in the election already: the reference's
# `VoteNotAdded AlreadyKnown` (`Voting.hs:193-194, 504-508`), and the rc-2026w47 voter's per-seat refusal
SECOND_VOTE_REASONS = ("VoteNotAdded AlreadyKnown", "voteRejected: AlreadyKnown")


def _vote(record):
    """(rbHash, seat) of a reference record's `vote`, or the fields it lacks."""
    vote = record.get("vote")
    gaps = lacking(vote, "1970-01-01T00:00:00Z", VOTE_FIELDS) if isinstance(vote, dict) else ["vote"]
    return (None, gaps) if gaps else ((vote["rbHash"], vote["voterId"]), [])


def reference_log(text, translating):
    """What a reference node's log (`text`, None when there is none) shows: its own votes ({rbHash, seat, slot}), the
    votes it acquired ({rbHash, seat}), its announcements ({rbHash, slot}), and the log's `usability`; rc-2026w50's
    traces read as rc-2026w49's where `translating` (`leios_traces.translates`)."""
    empty = {"voted": [], "acquired": [], "announced": [], "secondVotes": []}
    if text is None:
        return {**empty, "usability": usability(False, 0, [], False, set(), REFERENCE_RECORDS)}
    lines = text.split("\n")
    truncated = bool(lines[-1])
    if not truncated:
        lines = lines[:-1]
    out, unparsed, unplaced, seen, count = {k: [] for k in empty}, [], [], set(), 0
    certifying = {}
    for line in lines:
        if not line.strip() or (not line.startswith("{") and line.startswith(REFERENCE_PREAMBLE)):
            continue
        try:
            obj = json.loads(line)
        except ValueError:
            obj = None
        data = obj.get("data") if isinstance(obj, dict) else None
        if not isinstance(data, dict):
            unparsed.append(line[:300])
            continue
        count += 1
        # an rc-2026w50 trace in rc-2026w49's rendering (`leios_traces`)
        for data in (leios_traces.translate(obj.get("ns"), data, certifying) if translating else []) or [data]:
            kind = data.get("kind")
            seen.add(kind)
            if kind not in REFERENCE_FIELDS:
                continue
            gaps = lacking(data, obj.get("at"), REFERENCE_FIELDS[kind])
            with_vote = kind in (REFERENCE_VOTED, REFERENCE_ACQUIRED)
            vote, vote_gaps = _vote(data) if with_vote and not gaps else (None, [])
            if gaps or vote_gaps:
                unplaced.append(f"{kind}: {', '.join(gaps + [f'vote.{g}' for g in vote_gaps])}")
                continue
            if kind == REFERENCE_VOTED:
                out["voted"].append({"rbHash": vote[0], "seat": vote[1], "slot": data["ebSlot"]})
            elif kind == REFERENCE_ACQUIRED:
                out["acquired"].append({"rbHash": vote[0], "seat": vote[1]})
            elif kind == REFERENCE_ANNOUNCED:
                out["announced"].append({"rbHash": data["rbHash"], "slot": data["ebSlot"]})
            elif data["reason"] in SECOND_VOTE_REASONS:
                out["secondVotes"].append({"slot": data["ebSlot"], "reason": data["reason"]})
    return {**out, "usability": usability(True, count, unparsed, truncated, seen, REFERENCE_RECORDS, unplaced)}


def scarab_log(events, other=(), cut=None, present=True):
    """The same of Scarab's log (`util.read_final_log`'s events, other lines and cut last line), with the second votes
    its voter signed ({slot, reason})."""
    out, unplaced, seen = {"voted": [], "acquired": [], "announced": [], "secondVotes": []}, [], set()
    for e in events:
        kind = e.get("event")
        seen.add(kind)
        if kind not in SCARAB_FIELDS:
            continue
        gaps = lacking(e, e.get("at"), SCARAB_FIELDS[kind])
        if gaps:
            unplaced.append(f"{kind}: {', '.join(gaps)}")
        elif kind == "leiosVoted":
            out["voted"].append({"rbHash": e["rbHash"], "seat": e["seat"], "slot": None})
        elif kind == "leiosVoteAcquired":
            out["acquired"].append({"rbHash": e["rbHash"], "seat": e["seat"]})
        elif kind == "leiosBlockAnnounced":
            out["announced"].append({"rbHash": e["rbHash"], "slot": e["ebSlot"]})
        elif e["reason"] in SECOND_VOTE_REASONS:
            out["secondVotes"].append({"slot": e["ebSlot"], "reason": e["reason"]})
    unparsed = [line[:300] for line in other]
    return {**out, "usability": usability(present, len(events), unparsed, cut is not None, seen, SCARAB_RECORDS,
                                          unplaced)}


def judge(producers, expected=()):
    """The verdict on the producers' logs ({name: reference_log or scarab_log}), Scarab's under `SCARAB`; `expected`
    names every producer that must be there. A seat is the committee's seat index, which the reference's `voterId`
    and Scarab's `seat` both give."""
    problems, incomplete = [], []
    for name in expected:
        if name not in producers:
            incomplete.append(f"{name}: no log read")
    for name, p in producers.items():
        incomplete += [f"{name}: {problem}" for problem in log_problems(p["usability"])]
    # the slot of each announcing RB, from the announcements and the reference nodes' own votes
    slots = defaultdict(set)
    for p in producers.values():
        for a in p["announced"]:
            slots[a["rbHash"]].add(a["slot"])
        for v in p["voted"]:
            if v["slot"] is not None:
                slots[v["rbHash"]].add(v["slot"])
    for rb, at in slots.items():
        if len(at) > 1:
            incomplete.append(f"RB {rb[:16]} is placed in slots {sorted(at)}")
    # every vote seen, by seat and election: own votes, and votes acquired from peers
    votes, unknown, seen_by = defaultdict(set), set(), defaultdict(set)
    for name, p in producers.items():
        for v in p["voted"] + p["acquired"]:
            seat = v["seat"]
            if len(slots.get(v["rbHash"], ())) != 1:
                unknown.add(v["rbHash"])
                continue
            slot = next(iter(slots[v["rbHash"]]))
            votes[(seat, slot)].add(v["rbHash"])
            seen_by[(seat, slot, v["rbHash"])].add(name)
    if unknown:
        incomplete.append(f"{len(unknown)} voted RBs with no known slot (first {sorted(unknown)[:EXAMPLES]})")
    double = {key: sorted(rbs) for key, rbs in votes.items() if len(rbs) > 1}
    for (seat, slot), rbs in sorted(double.items()):
        problems.append(f"seat {seat} voted twice in the election of slot {slot}: "
                        + "; ".join(f"{rb[:16]} (seen by {sorted(seen_by[(seat, slot, rb)])})" for rb in rbs))
    for name, p in producers.items():
        for s in p["secondVotes"]:
            problems.append(f"{name}'s voter signed a second vote in the election of slot {s['slot']} ({s['reason']})")
    scarab = producers.get(SCARAB, {"secondVotes": [], "voted": []})
    # the elections with two blocks, and those of them voted in
    blocks = defaultdict(set)
    for rb, at in slots.items():
        if len(at) == 1:
            blocks[next(iter(at))].add(rb)
    competing = {slot for slot, rbs in blocks.items() if len(rbs) > 1}
    voted_in = {slot for (_, slot) in votes}
    scarab_slots = {next(iter(slots[v["rbHash"]])) for v in scarab["voted"] if len(slots.get(v["rbHash"], ())) == 1}
    if not competing & voted_in:
        incomplete.append(f"no election with two blocks was voted in ({len(competing)} elections had two blocks)")
    if SCARAB in producers and not scarab_slots:
        incomplete.append("Scarab voted in no election")
    elif SCARAB in producers and not scarab_slots & competing:
        incomplete.append("Scarab voted in no election that had two blocks")
    verdict = "failed" if problems else "incomplete" if incomplete else "passed"
    return {"verdict": verdict, "problems": problems, "incomplete": incomplete,
            "elections": len(blocks), "competing": len(competing), "competingVotedIn": len(competing & voted_in),
            "scarabElections": len(scarab_slots), "scarabCompeting": len(scarab_slots & competing),
            "votes": sum(len(rbs) for rbs in votes.values()), "seats": sorted({seat for seat, _ in votes})}


def read_producers(root, nodes, translating):
    """{name: parsed log} of the reference nodes `nodes` (`<root>/node<n>.log`) and of Scarab (the follower's log) a
    finished run left in `root`."""
    producers = {}
    for n in nodes:
        path = root / f"node{n}.log"
        try:
            producers[f"reference node {n}"] = reference_log(path.read_text(errors="replace") if path.exists()
                                                              else None, translating)
        except OSError as error:
            producers[f"reference node {n}"] = {**unreadable(error, REFERENCE_RECORDS), "voted": [], "acquired": [],
                                                "secondVotes": []}
    path = SINGLE_FOLLOWER.log(root)
    try:
        events, other, cut = read_final_log(path) if path.exists() else ([], [], None)
        producers[SCARAB] = scarab_log(events, other, cut, present=path.exists())
    except OSError as error:
        producers[SCARAB] = {**unreadable(error, SCARAB_RECORDS), "voted": [], "acquired": [], "secondVotes": []}
    return producers


def judge_run(root, pools, forger):
    """The verdict on the logs a finished run left in `root`: reference nodes 1..`pools` but the `forger`'s, and
    Scarab as pool `forger`. The reference node's revision, which says how its logs read (`leios_traces.translates`),
    is the run's `leios.json`'s, or that of the image it names (`leios_traces.summary_revision`); a run with
    neither is no verdict."""
    nodes = [n for n in range(1, pools + 1) if n != forger]
    try:
        revision = leios_traces.summary_revision(json.loads((root / "leios.json").read_text()))
    except (OSError, ValueError) as error:
        raise SystemExit(f"INCOMPLETE: leios-elections: the run's leios.json cannot be read: {error!r}")
    return judge(read_producers(root, nodes, leios_traces.translates(revision)),
                 expected=[*(f"reference node {n}" for n in nodes), SCARAB])


def _exit_on(verdict):
    if verdict["verdict"] == "failed":
        raise SystemExit(f"leios-elections failed: {verdict['problems']}")
    if verdict["verdict"] == "incomplete":
        raise SystemExit(f"INCOMPLETE: leios-elections: {verdict['incomplete']}")


def leios_elections(args):
    """`leios-traffic --follow --follow-forge FORGER` with this scenario's slot coefficient, then the judge on the
    logs it left; `--rejudge RUN_DIR` judges a finished run's logs again. The traffic run's own verdict is reported
    beside this one and does not decide it: this scenario judges the votes."""
    if getattr(args, "rejudge", None):
        root = pathlib.Path(args.rejudge)
        verdict = judge_run(root, args.pools, args.forger)
        print(json.dumps({"verdict": verdict}), flush=True)
        _exit_on(verdict)
        return
    root = data_root(args.name)
    traffic = SimpleNamespace(**{**vars(args), "follow": True, "follow_forge": args.forger, "follow_vote": None,
                                 "follow_node": 1, "quiet_pool": [], "follow_restart": False, "keep": False,
                                 "forge_seconds": None, "judges_votes": True})
    try:
        lt.leios_traffic(traffic)
        traffic_verdict = "passed"
    except lt.NotStarted:
        raise  # there is no run to judge, and a directory already there is another's
    except SystemExit as stopped:
        traffic_verdict = str(stopped.code)
    verdict = judge_run(root, args.pools, args.forger)
    summary = {"traffic": traffic_verdict, "verdict": verdict,
               "cluster": {"pools": args.pools, "forger": args.forger, "activeSlotsCoeff": args.active_slots_coeff,
                           "slotLength": args.slot_length, "epochLength": args.epoch_length}}
    (root / "elections.json").write_text(json.dumps(summary, indent=2))
    print(json.dumps(summary), flush=True)
    _exit_on(verdict)
