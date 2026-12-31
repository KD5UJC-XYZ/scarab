# SPDX-License-Identifier: Apache-2.0
"""The `leios-regimes` scenario (#1664, #1663): reference producers and a Scarab producer on one Leios devnet, through
the regimes the `leios-traffic` cluster never reaches, each producer judged from its own log.

`leios-traffic` seats every pool's BLS key at once and starts its load only when the committee holds the keys, so no
producer ever forges under load while the committee cannot reach a quorum. The public Leios testnet spent its first
Dijkstra epochs in that regime, and there Scarab alone forged endorser blocks (EBs), none of which any committee could
certify (#1663). This scenario starts the same cluster from `leios_traffic`'s helpers (`dijkstra.make_network`,
`dijkstra.start_nodes`, the padded load), with Scarab as pool `--forger`, forging and voting with that pool's
throwaway keys of the run, as `leios-traffic --follow --follow-forge` runs it, and drives three regimes:

- **No quorum possible.** A committee seat counts towards a quorum only with a voting key: the forger's EB capacity is
  zero unless the seats with a key weigh at least `leiosQuorumStakeThreshold` (`leiosQuorumPossible` and Dijkstra's
  `ebCapacityTxMeasure`, ouroboros-consensus d6856cd1
  `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:861-869, 954-956`). The prepared forge takes that capacity
  (`emptyPreparedTxs`, a65b396b `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/PreparedTxs.hs:74-93`),
  and the mempool reserves room for it (`computeMempoolCapacity`, `Mempool/Capacity.hs:64-89` at a65b396b), so while
  no quorum is possible no producer announces an EB, however full its mempool, and the mempool holds two ranking
  blocks (RBs). The chain starts in Conway, as the testnet's did, and a BLS key is registered only by a Dijkstra pool
  registration, so no seat has a key at Dijkstra's start. The keys are registered in two waves: the `--keyed-early`
  pools (pool 1 and Scarab's by default, 0.4 of the stake, below the 0.75 threshold) when the chain enters Dijkstra,
  every other pool one epoch after that wave's. On final W49, a re-registration in epoch e first reaches the
  committee at e + 3. SNAP takes the old pool parameters before POOLUPDATE at e + 1. The older pins activate the key before SNAP and seat it
  at e + 2 (`leios_traffic.committee_delay`). The pools hold equal stake (`create-testnet-data` delegates the
  delegated supply equally), and with five pools and 900 seats every pool is seated by its share.
- **Adaptive endorsements.** `LeiosAdaptiveEndorsements` is set explicitly (`--adaptive-endorsements`, on by
  default, as the testnet's published configuration has it): a reference node cuts its EB capacity by a factor of 0.8
  for each announced EB that could certify and missed its quorum, and adds back 0.02 of it for each certified one
  (`stepAdaptiveEb`, `defaultLeiosAdaptiveEbConfig`, a65b396b
  `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/AdaptiveEndorsements.hs:75-91, 152-172`),
  so EBs announced while no quorum is possible step every reference node's capacity down. The run checks the setting
  in the configuration the nodes read. Scarab follows reference node 1 as a trusted local root, so its GSM can enter
  CaughtUp and its controller can sample. With the controller enabled, a complete run has a numeric capacity scale
  from each producer in the quorate window. With no EB announced, a no-quorum window can have no samples.
- **Sustained load.** Shortly after the chain enters Dijkstra, once the early registrations and the load's funding
  are in blocks, waves of padded transactions keep reference node 1's mempool at `--overflow` (1.75) RBs, under the
  two RBs it holds while no quorum is possible, so the RBs overflow: a forger has more than an RB can take. The
  Dijkstra slots before the load are judged as the rest; they hold no overflow.

A reference forge's silence is evidence only on the prepared path. Unprepared (`TraceForgeUnprepared`), the block
takes only the transactions it carries itself and announces no EB whatever the committee (a65b396b
`ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel/Forge.hs:215-240`).
Prepared, it forges the transactions prepared ahead of the slot (`Forge.hs:161-172`): `TraceForgePrepared` when they
filled the block and its EB, or nothing more had arrived, `TraceForgePreparedPartial` when they did not and more had,
so a partial forge does not show that its mempool overflowed the block. So an RB a reference node forged counts as
overflowed only when the forge was `TraceForgePrepared` and the node's mempool, at its last mempool line before that
trace, held more than the RB's transaction bytes (what the mempool does after the trace, the forge does not take).
rc-2026w50 and w51 trace the selection apart from the forge (ouroboros-consensus ee9649b0 `NodeKernel/Forge.hs:288, 304,
626, 675`, the same file at e77b540d): `TraceStartPreparing`, then `TracePreparedTxs`, whose `partial` says that the time limit stopped it before the transactions filled the block and
its EB or ran out (`Mempool/API.hs:568-570`), then `TraceStartForgePrepared` or `TraceStartForgeUnprepared` at the
slot. Its mode is read from the last three, and its mempool's size from the slot's last preparation: the least size
throughout it, since the selection is traced only when it ends. A closure whose application the slot's beginning cut
short (`TraceEndorserBlockCutShort`) takes no transaction whatever the mempool holds (`Forge.hs:665-668`), so its
selection counts as partial.
The W49 Scarab producer uses the same three modes. Its last mempool size at the prepared trace is rebuilt from
`mempoolAdded` and `mempoolSynced` totals. After a removal the total is unknown until the next measured total. Historical runs recorded before Scarab implemented preparation
use the least size throughout the interval from `nodeIsLeader` to `forged`. Every log is read in the order of its lines' times, not of the
file: a node writes some lines later than the events they record.

The judge (`judge`) reads every producer's forgings and announcements from its log after the run (the reference
nodes' `TraceForgedBlock`, `LeiosBlockForged` and `LeiosBlockAnnounced`; Scarab's `forged`, `leiosBlockForged` and
`leiosBlockAnnounced`), places each by its slot's epoch in the epoch regime (`epoch_regimes`, from the slots of the
blocks holding the two registrations on node 1's ImmutableDB), and requires:

- every producer's log whole (`log_problems`): there and readable, not empty, not cut short, every record parsed,
  every record of a kind the verdict reads holding the fields it reads and a readable time (`REFERENCE_FIELDS`,
  `SCARAB_FIELDS`; one that does not is not used, so a forge whose selection time is unknown never overflows), and
  holding the producer's start, its forging loop and its orderly end; a producer whose log is not can have announced
  anything, so the run is incomplete;
- while no quorum is possible, no producer, Scarab included, announced an EB (any announcement fails, as does a block
  of node 1's chain that announces one), and Scarab and the reference producers each forged an RB that overflowed:
  without one, their silence shows nothing and the run is incomplete (CNF-2);
- once the committee is quorate, Scarab and the reference producers each announced an EB: none from a side that
  forged an overflowing RB there fails when every log of that side is whole, and is incomplete otherwise (the
  announcement may be in what is missing); none from a side that forged none is incomplete. An announcement needs no
  measured overflow: an EB holds the transactions its RB could not, and none is forged without them (`forgedEb`,
  a65b396b `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Forge.hs:101-110`);
- once the committee is quorate, the reference nodes take Scarab's EBs in (#1678; `diffusion`): every reference node
  acquired the body and the closure of each EB Scarab announced there that node 1's immutable chain shows announced,
  which it can only fetch once a peer offered it, Scarab first, and some reference node's vote state certified at
  least one of them (`LeiosCertified`). A node whose log is not whole leaves what it lacks incomplete; no chain
  witness, or no such EB on the chain, leaves the window incomplete. The live run waits, once both sides announced
  while quorate, until a reference node certifies one of Scarab's EBs or `--diffusion-seconds` pass. The cluster's
  configuration holds no `LeiosMinOfferLead` unless `--min-offer-lead` is given: rc-2026w49's nodes read none, and a
  Scala build that still reads it (rc-2026w47's rule) takes its default of 3,600 slots, as on the public testnet,
  where it suppressed every offer of Scarab's;
- no line of Scarab's log at an error severity, and no failure the live run saw (`observedFailures` of
  `regimes.json`: the follower failing while the load ran, or ending otherwise than on SIGTERM); `--rejudge` keeps
  those, so a run judged again never passes where it failed.
"""
import hashlib
import json
import os
import pathlib
import subprocess
import time
from datetime import datetime
from fractions import Fraction
from types import SimpleNamespace
from ..cluster import claim_run_dir
from ..dijkstra import (IMAGE_CONFIG, dijkstra_plan, describe_block, make_network, running_reference, socket,
                        split_chunk, start_nodes, start_reference, tip, verify_reference_image)
from ..load import submission_outcomes, submit_all_script
from ..util import (ENV, MAGIC, SINGLE_FOLLOWER, data_root, in_ref, put_file, read_final_log, read_json, read_log,
                    ref)
from .. import leios_traces
from . import leios_follow
from . import leios_traffic as lt

CLI = lt.CLI
LOAD, TX = lt.LOAD, lt.TX
# the reference's forge traces of the prepared and unprepared paths (`Forge.hs:161-172, 215` at a65b396b)
PREPARED = "TraceForgePrepared"
FORGE_MODES = {PREPARED: "prepared", "TraceForgePreparedPartial": "partial", "TraceForgeUnprepared": "unprepared"}
# rc-2026w50's and w51's (ouroboros-consensus ee9649b0 `NodeKernel/Forge.hs:288, 304, 626, 675`): a slot's preparation begun, the
# transactions it selected, and the forge of what was selected or of a block with only its own transactions
START_PREPARING = "TraceStartPreparing"
CUT_SHORT = "TraceEndorserBlockCutShort"
PREPARED_TXS = "TracePreparedTxs"
START_PREPARED = "TraceStartForgePrepared"
START_UNPREPARED = "TraceStartForgeUnprepared"
SCARAB_FORGE_MODES = {"forgePrepared": "prepared", "forgePreparedPartial": "partial", "forgeUnprepared": "unprepared"}
# a reference node's announcements, its EBs and its forged RBs (`LeiosDemoTypes.hs` of the build's consensus)
REFERENCE_ANNOUNCED = "LeiosBlockAnnounced"
REFERENCE_EB = "LeiosBlockForged"
REFERENCE_FORGED = "TraceForgedBlock"
REFERENCE_ADAPTIVE = "LeiosAdaptiveEb"
# a reference node's traces of an endorser block reaching it and of its vote state certifying one: its body and its
# closure acquired at a point (`ebSlot`, `ebHash`), its own vote for an announcing block (`vote.rbHash`), and a
# certificate its vote state assembled for an announcing block (`rbHash`)
REFERENCE_ACQUIRED = "LeiosBlockAcquired"
REFERENCE_TXS_ACQUIRED = "LeiosBlockTxsAcquired"
REFERENCE_VOTED = "LeiosVoted"
REFERENCE_CERTIFIED = "LeiosCertified"
DIFFUSION_KINDS = {REFERENCE_ACQUIRED: "acquired", REFERENCE_TXS_ACQUIRED: "txsAcquired", REFERENCE_VOTED: "voted",
                   REFERENCE_CERTIFIED: "certified"}
# Scarab's lines removing a held transaction from its pool (`MempoolEvent`): its size comes off the pool's bytes
SCARAB_REMOVALS = ("mempoolAdopted", "mempoolRemoved", "mempoolDropped")
# the records a producer's log must hold to be read as evidence: its start, its forging loop, and its orderly end
# (a reference node is stopped with SIGINT and closes its ChainDB; Scarab with SIGTERM and writes its shutdown
# snapshot under `--db`)
REFERENCE_RECORDS = {"start": "OpenedDB", "forging": "TraceStartLeadershipCheck", "end": "TraceOpenEvent.ClosedDB"}
SCARAB_RECORDS = {"start": "started", "forging": "forgeStarted", "end": "shutdownSnapshot"}
# the text a reference node writes to its log before its first record, which is not a record
REFERENCE_PREAMBLE = ("cardano-config: ", "Node configuration: ")
# the fields the verdict reads of each record it reads, with their types; every such record also needs a readable
# `at`, by which it is ordered: one without them cannot be placed, and makes its producer's log incomplete
REFERENCE_FIELDS = {REFERENCE_ANNOUNCED: {"ebSlot": int}, REFERENCE_EB: {"slot": int}, REFERENCE_FORGED: {"slot": int},
                    **{kind: {"slot": int} for kind in (*FORGE_MODES, START_PREPARING, START_PREPARED, START_UNPREPARED)},
                    PREPARED_TXS: {"slot": int, "partial": bool}, CUT_SHORT: {"slot": int},
                    REFERENCE_ACQUIRED: {"ebSlot": int, "ebHash": str},
                    REFERENCE_TXS_ACQUIRED: {"ebSlot": int, "ebHash": str},
                    REFERENCE_VOTED: {"vote": dict}, REFERENCE_CERTIFIED: {"rbHash": str}}
SCARAB_FIELDS = {**{kind: {"slot": int} for kind in SCARAB_FORGE_MODES}, "forged": {"slot": int}, "nodeIsLeader": {"slot": int}, "leiosBlockAnnounced": {"ebSlot": int},
                 "leiosBlockForged": {"slot": int}, "mempoolAdded": {"tx": str, "size": int, "bytes": int},
                 "mempoolSynced": {"bytes": int}, **{kind: {"tx": str} for kind in SCARAB_REMOVALS}}
# the announcements of every reference node, read while the load runs
# (rc-2026w50's: its forged endorser blocks', `leios_traces`)
ANNOUNCED_COMMAND = (f"grep -h '\"kind\":\"{REFERENCE_ANNOUNCED}\"\\|\"ns\":\"{leios_traces.FORGED_EB}\"' "
                     "/work/node*.log || true")
# the certificates every reference node's vote state assembled, read once both sides announced while quorate
CERTIFIED_COMMAND = (f"grep -h '\"kind\":\"{REFERENCE_CERTIFIED}\"\\|\"ns\":\"{leios_traces.CERTIFIED}\"' "
                     "/work/node*.log || true")
EXAMPLES = 3
SCARAB = "scarab"


# ---------------------------------------------------------------- the regimes

def registration_waves(pools, forger, early):
    """(early, late): the pools whose BLS key is registered when the chain enters Dijkstra, and the others, registered
    one epoch later. `early` defaults to pool 1 and the forger's."""
    if not 2 <= forger <= pools:
        raise SystemExit(f"--forger {forger} needs a pool 2..{pools}: node 1 answers the scenario's queries")
    chosen = sorted(set(early if early else (1, forger)))
    if not set(chosen) <= set(range(1, pools + 1)):
        raise SystemExit(f"--keyed-early {chosen} names a pool outside 1..{pools}")
    late = [n for n in range(1, pools + 1) if n not in chosen]
    return chosen, late


def check_waves(pools, early, late, threshold):
    """Refuse waves that do not give the regimes: the early wave's share must stay below the threshold and the two
    together must reach it (every pool holds an equal share)."""
    if not late:
        raise SystemExit("every pool is in --keyed-early: no committee would be without a quorum once keys are seated")
    if Fraction(len(early), pools) >= threshold:
        raise SystemExit(f"--keyed-early {early} holds {Fraction(len(early), pools)} of the stake, not below the "
                         f"quorum threshold {threshold}")
    if Fraction(pools, pools) < threshold:
        raise SystemExit(f"the threshold {threshold} exceeds the whole stake")


def adaptive_config(enabled):
    """The node configuration's `LeiosAdaptiveEndorsements`, explicit."""
    return {"LeiosAdaptiveEndorsements": {"Enabled": enabled}}


def epoch_regimes(dijkstra_epoch, last_epoch, waves, pools, threshold, seating_delay):
    """[{epoch, keyedPools, keyedShare, quorumPossible}] of the Dijkstra epochs `dijkstra_epoch`..`last_epoch`, from
    `waves` [(pools, inclusion epoch or None)]: a wave included in epoch e is seated in the committee of
    `e + seating_delay`, and each pool weighs 1/`pools`."""
    rows = []
    for epoch in range(dijkstra_epoch, last_epoch + 1):
        keyed = sorted(p for wave, included in waves if included is not None and included + seating_delay <= epoch
                       for p in wave)
        share = Fraction(len(keyed), pools)
        rows.append({"epoch": epoch, "keyedPools": keyed, "keyedShare": str(share),
                     "quorumPossible": share >= threshold})
    return rows


def regime_of(slot, epoch_length, regimes):
    """The row of `regimes` of the slot's epoch; None before Dijkstra; past the last row, the last row's keys."""
    epoch = slot // epoch_length
    if not regimes or epoch < regimes[0]["epoch"]:
        return None
    row = next((r for r in regimes if r["epoch"] == epoch), None)
    return row if row is not None else {**regimes[-1], "epoch": epoch}


# ---------------------------------------------------------------- the logs

def event_time(at):
    """The nanoseconds since 1970 of a log line's `at` (`2026-12-05T19:45:17.156348Z`: Scarab writes microseconds, the
    reference nanoseconds), or None."""
    if not isinstance(at, str) or not at.endswith("Z"):
        return None
    whole, _, fraction = at[:-1].partition(".")
    if fraction and not fraction.isdigit():
        return None
    try:
        seconds = int(datetime.fromisoformat(whole + "+00:00").timestamp())
    except ValueError:
        return None
    return seconds * 10**9 + int((fraction + "0" * 9)[:9])


def in_time_order(records):
    """`records` ([(at, record)]) in the order of their `at`, file order among equal times; a record without a time
    keeps the place of the one before it. A node writes some lines later than the events they record (Scarab's
    `forged` after mempool lines of later events), so file order is not event order."""
    keyed, last = [], 0
    for index, (at, record) in enumerate(records):
        t = event_time(at)
        last = t if t is not None else last
        keyed.append((last, index, record))
    return [record for _, _, record in sorted(keyed, key=lambda k: k[:2])]


def usability(present, lines, unparsed, truncated, seen, required, unplaced=(), read_error=None):
    """What can be read of a producer's log: whether it is there, the error reading it raised, its records, those
    that did not parse, those of a kind the verdict reads that lack a field it reads (`unplaced`, `kind: fields`),
    whether it ends cut short, and which of the `required` records ({role: kind}) it lacks."""
    return {"present": present, "readError": read_error, "records": lines, "unparsed": len(unparsed),
            "unparsedExamples": unparsed[:EXAMPLES], "unplaced": len(unplaced), "unplacedExamples": list(unplaced)[:EXAMPLES],
            "truncated": truncated, "missing": sorted(role for role, kind in required.items() if kind not in seen)}


def unreadable(error, required):
    """The reading of a log that exists and could not be read (`error`, an `OSError`)."""
    return {"forged": [], "announced": [], "adaptive": [], "errors": [], **nothing_taken_in(),
            "usability": usability(True, 0, [], False, set(), required, read_error=type(error).__name__)}


def nothing_taken_in():
    """A reference node's `DIFFUSION_KINDS` sets, empty."""
    return {k: set() for k in DIFFUSION_KINDS.values()}


def lacking(record, at, fields):
    """The fields of `fields` ({name: type}) that `record` lacks or holds as another type, and `at` when its time
    cannot be read."""
    missing = [] if event_time(at) is not None else ["at"]
    return missing + [f for f, kind in fields.items()
                      if not isinstance(record.get(f), kind) or (kind is not bool and isinstance(record.get(f), bool))]


def log_problems(usable):
    """Why a producer's log cannot stand for what the producer did, or nothing: a log that is missing, empty, cut
    short, holds a record that does not parse, or lacks the producer's start, forging loop or end."""
    if not usable["present"]:
        return ["missing"]
    if usable.get("readError"):
        return [f"unreadable ({usable['readError']})"]
    problems = [] if usable["records"] else ["empty"]
    if usable["unparsed"]:
        problems.append(f"{usable['unparsed']} records that do not parse")
    if usable.get("unplaced"):
        problems.append(f"{usable['unplaced']} records lacking a field the verdict reads "
                        f"({'; '.join(usable['unplacedExamples'])})")
    if usable["truncated"]:
        problems.append("cut short")
    problems += [f"no {role} record" for role in usable["missing"]]
    return problems


def _slot(data, *keys):
    for key in keys:
        value = data.get(key)
        if isinstance(value, int):
            return value
    return None


def reference_log(text, translating):
    """What a reference node's log (`text`, None when there is none) shows of its forging: its forged RBs ({slot,
    block, mempoolBytes, mode, line}), each with the size its mempool last reported (`mempoolSize.bytes` of any line)
    when the forge's path was traced (`FORGE_MODES`): the prepared forge selected its transactions before
    `TraceForgePrepared` and forges them whatever the mempool does after it (`Forge.hs:161-172` at a65b396b), so a
    later size is not read; its announcements ({slot, ebHash, rbHash, line}) with the EB's transactions; its
    adaptive-endorsement samples ({slot, scale, line}); the points (ebSlot, ebHash) it acquired the body
    (`acquired`) and the closure (`txsAcquired`) of, the announcing blocks it voted for (`voted`, `vote.rbHash`) and
    those its vote state certified (`certified`) (`DIFFUSION_KINDS`); and the log's `usability`. The records are read in the order of their
    times."""
    if text is None:
        return {"forged": [], "announced": [], "adaptive": [], "errors": [], **nothing_taken_in(),
                "usability": usability(False, 0, [], False, set(), REFERENCE_RECORDS)}
    lines = text.split("\n")
    truncated = bool(lines[-1])
    if not truncated:
        lines = lines[:-1]
    records, unparsed, unplaced, count = [], [], [], 0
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
        # an rc-2026w50 trace in rc-2026w49's rendering where `translating` (`leios_traces.translates`), each
        # rendering a record of the line
        for data in (leios_traces.translate(obj.get("ns"), data, certifying) if translating else []) or [data]:
            kind = data.get("kind")
            fields = dict(REFERENCE_FIELDS.get(kind, {}))
            if "mempoolSize" in data:
                fields["mempoolSize"] = dict
            gaps = lacking(data, obj.get("at"), fields) if fields else []
            if not gaps and "mempoolSize" in data and not isinstance(data["mempoolSize"].get("bytes"), int):
                gaps = ["mempoolSize.bytes"]
            if gaps:
                unplaced.append(f"{kind}: {', '.join(gaps)}")
                continue
            records.append((obj.get("at"), (data, line.strip())))
    size, selected, modes, forged, ebs, announced, adaptive, seen = None, {}, {}, [], {}, [], [], set()
    # the open preparation: its slot, the least mempool size since it began, and whether its closure was cut short
    preparing, least, cut_short = None, None, False
    prepared = {}  # by slot: the mode and mempool size of its last preparation, once that one ended
    diffusion = nothing_taken_in()
    for data, line in in_time_order(records):
        kind = data.get("kind")
        seen.add(kind)
        if kind in (REFERENCE_ACQUIRED, REFERENCE_TXS_ACQUIRED):
            diffusion[DIFFUSION_KINDS[kind]].add((data["ebSlot"], data["ebHash"]))
        elif kind == REFERENCE_VOTED:
            diffusion["voted"].add(data["vote"].get("rbHash"))
        elif kind == REFERENCE_CERTIFIED:
            diffusion["certified"].add(data["rbHash"])
        if "mempoolSize" in data:
            size = data["mempoolSize"]["bytes"]
            least = None if least is None else min(least, size)
        if kind in FORGE_MODES:
            modes[data["slot"]], selected[data["slot"]] = FORGE_MODES[kind], size
        elif kind == START_PREPARING:
            preparing, least, cut_short = data["slot"], size, False
            prepared.pop(data["slot"], None)
        elif kind == CUT_SHORT:
            cut_short = True
        elif kind == PREPARED_TXS:
            if preparing == data["slot"]:
                prepared[preparing] = ("partial" if data["partial"] or cut_short else "prepared", least)
            preparing, least, cut_short = None, None, False
        elif kind == START_PREPARED:
            modes[data["slot"]], selected[data["slot"]] = prepared.get(data["slot"], (None, None))
        elif kind == START_UNPREPARED:
            modes[data["slot"]], selected[data["slot"]] = "unprepared", size
        elif kind == REFERENCE_FORGED:
            forged.append({"slot": data["slot"], "block": data.get("block"), "mempoolBytes": None, "line": line})
        elif kind == REFERENCE_EB:
            ebs[data["slot"]] = data.get("numTxs")
        elif kind == REFERENCE_ANNOUNCED:
            announced.append({"slot": data["ebSlot"], "ebHash": data.get("ebHash"), "rbHash": data.get("rbHash"),
                              "line": line})
        elif kind == REFERENCE_ADAPTIVE:
            adaptive.append({"slot": _slot(data, "ebSlot", "slot"), "scale": data.get("ebCapacityScale"), "line": line})
    for f in forged:
        f["mode"], f["mempoolBytes"] = modes.get(f["slot"]), selected.get(f["slot"])
    for a in announced:
        a["ebTxs"] = ebs.get(a["slot"])
    return {"forged": forged, "announced": announced, "adaptive": adaptive, "errors": [], **diffusion,
            "usability": usability(True, count, unparsed, truncated, seen, REFERENCE_RECORDS, unplaced)}


def scarab_log(events, other=(), cut=None, present=True, severities=None, *, prepared_forging=False):
    """The same of Scarab's log (`util.read_final_log`: its events, its lines that are not, its last line when the
    log ends without a newline), read in the order of the events' times: its `forged` RBs, each with the least its
    pool held from leader to forge on a historical run. For a producer with prepared forging the pool is sampled
    when the slot's mode is traced, as in reference_log; only full preparation can witness overflow. In each case, the pool rebuilt from `mempoolAdded` and `mempoolSynced` (the pool's whole
    size), with a removal invalidating the last total; its `leiosBlockAnnounced`
    lines with the `leiosBlockForged` transactions of their EB; its adaptive-endorsement samples (`leiosAdaptiveEb`,
    {slot, scale, line}, as the reference's); with `severities` (`leios_follow.severities`), its
    lines written at an error severity or above (`errors`); and the log's `usability`."""
    placed, unplaced, seen = [], [], set()
    for e in events:
        kind = e.get("event")
        seen.add(kind)
        gaps = lacking(e, e.get("at"), SCARAB_FIELDS[kind]) if kind in SCARAB_FIELDS else []
        if gaps:
            unplaced.append(f"{kind}: {', '.join(gaps)}")
        else:
            placed.append((e.get("at"), e))
    size, leading, forged, ebs, announced, adaptive = None, {}, [], {}, [], []
    modes = {}
    for e in in_time_order(placed):
        kind = e.get("event")
        if kind == "leiosAdaptiveEb":
            adaptive.append({"slot": e.get("ebSlot"), "scale": e.get("ebCapacityScale"), "line": json.dumps(e)})
        elif kind in ("mempoolAdded", "mempoolSynced"):
            size = e["bytes"]
        elif kind in SCARAB_REMOVALS:
            # Added.size is the raw wire length; Added.bytes is the whole pool's measured size.
            # A removal supplies neither the measured contribution nor the new total.
            size = None
        elif prepared_forging and kind in SCARAB_FORGE_MODES:
            modes[e["slot"]] = SCARAB_FORGE_MODES[kind]
            leading[e["slot"]] = size
        elif not prepared_forging and kind == "nodeIsLeader":
            leading[e["slot"]] = size
        elif kind == "forged":
            forged.append({"slot": e["slot"], "block": e.get("hash"), "mempoolBytes": leading.pop(e["slot"], None),
                           "mode": modes.pop(e["slot"], None), "txs": len(e.get("txs") or ()), "bodySize": e.get("bodySize"),
                           "line": json.dumps(e)})
        elif kind == "leiosBlockForged":
            ebs[e["slot"]] = e.get("numTxs")
        elif kind == "leiosBlockAnnounced":
            announced.append({"slot": e["ebSlot"], "ebHash": e.get("ebHash"), "rbHash": e.get("rbHash"),
                              "line": json.dumps(e)})
        if not prepared_forging and kind in ("mempoolAdded", "mempoolSynced", *SCARAB_REMOVALS):
            leading = {slot: None if least is None or size is None else min(least, size)
                       for slot, least in leading.items()}
    for a in announced:
        a["ebTxs"] = ebs.get(a["slot"])
    unparsed = [line[:300] for line in other]
    errors = [json.dumps(e)[:600] for e in leios_follow.failing(events, severities)] if severities else []
    return {"forged": forged, "announced": announced, "adaptive": adaptive, "errors": errors,
            "usability": usability(present, len(events), unparsed, cut is not None, seen, SCARAB_RECORDS, unplaced)}


def overflowed(forging, rb_capacity, reference):
    """Whether a forged RB overflowed: the producer's mempool held more than the RB's transaction bytes when it was
    forged, and a reference forge was `TraceForgePrepared` (an unprepared one announces no EB whatever the committee,
    and a partly prepared one forged transactions that did not fill the block and its EB, `Forge.hs:161-172,
    215-240` at a65b396b)."""
    held = forging.get("mempoolBytes")
    mode = forging.get("mode")
    return isinstance(held, int) and held > rb_capacity and (mode == "prepared" or (not reference and mode is None))


# ---------------------------------------------------------------- the judge

def _side(name):
    return SCARAB if name == SCARAB else "reference"


def judge(producers, regimes, epoch_length, rb_capacity, chain=None, expected=()):
    """The verdict on the producers' logs ({name: `reference_log` or `scarab_log`}, Scarab's under `SCARAB`, every
    other a reference node's) in the epoch regimes (`epoch_regimes`), with `chain` node 1's immutable chain
    ([{slot, announces}]) as a second witness of the announcements. Each producer of `expected` must have a log that
    `log_problems` finds nothing wrong with: a producer whose log is missing, empty, cut short or unreadable announced
    nothing as far as its log shows, which shows nothing, so the run is incomplete. An announcement a log shows while
    no quorum is possible fails the run whatever the other logs are; a side's announcing nothing once the committee is
    quorate fails it only when every log of that side (`expected`, else the producers given) is whole, and is
    incomplete otherwise. A line Scarab wrote at an error severity (`scarab_log`'s `errors`) fails the run.

    Returns {"verdict": "passed" | "incomplete" | "failed", "problems", "incomplete", "logs", "noQuorum", "quorate"};
    each window counts, per side and per producer, the RBs forged, those that overflowed and the EBs announced, with
    the first lines of each as examples."""
    def blank():
        return {"forged": 0, "overflowed": 0, "announced": 0, "overflowExamples": [], "announcedExamples": []}
    windows = {False: {"sides": {SCARAB: blank(), "reference": blank()}, "producers": {}, "epochs": set()},
               True: {"sides": {SCARAB: blank(), "reference": blank()}, "producers": {}, "epochs": set()}}
    problems, incomplete = [], []
    logs = {name: producers[name]["usability"] if name in producers else None for name in sorted(expected)}
    unusable = set()
    for name, usable in logs.items():
        found = ["missing"] if usable is None else log_problems(usable)
        if found:
            unusable.add(name)
            incomplete.append(f"the log of {name} cannot show what it forged ({', '.join(found)}): its silence shows "
                              f"nothing")
    members = {side: [n for n in (sorted(expected) or sorted(producers)) if _side(n) == side]
               for side in (SCARAB, "reference")}
    for name, seen in sorted(producers.items()):
        for line in seen.get("errors", [])[:EXAMPLES]:
            problems.append(f"{name} logged a line at an error severity: {line}")
    for name, seen in sorted(producers.items()):
        reference = name != SCARAB
        for f in seen["forged"]:
            row = regime_of(f["slot"], epoch_length, regimes)
            if row is None:
                continue
            w = windows[row["quorumPossible"]]
            w["epochs"].add(row["epoch"])
            for counts in (w["sides"][_side(name)], w["producers"].setdefault(name, blank())):
                counts["forged"] += 1
                if overflowed(f, rb_capacity, reference):
                    counts["overflowed"] += 1
                    if len(counts["overflowExamples"]) < EXAMPLES:
                        counts["overflowExamples"].append(f["line"])
        for a in seen["announced"]:
            row = regime_of(a["slot"], epoch_length, regimes)
            if row is None:
                continue
            w = windows[row["quorumPossible"]]
            for counts in (w["sides"][_side(name)], w["producers"].setdefault(name, blank())):
                counts["announced"] += 1
                if len(counts["announcedExamples"]) < EXAMPLES:
                    counts["announcedExamples"].append(a["line"])
            if not row["quorumPossible"]:
                problems.append(f"{name} announced endorser block {str(a['ebHash'])[:16]} at slot {a['slot']} (epoch "
                                f"{row['epoch']}, keyed stake {row['keyedShare']}), while no quorum was possible")
    for b in chain or ():
        row = regime_of(b["slot"], epoch_length, regimes)
        if b.get("announces") and row is not None and not row["quorumPossible"]:
            problems.append(f"node 1's chain holds a block at slot {b['slot']} (epoch {row['epoch']}) that announces "
                            f"endorser block {b['announces'][:16]}, while no quorum was possible")
    none_quorum, quorate = windows[False]["sides"], windows[True]["sides"]
    for side in (SCARAB, "reference"):
        who = "Scarab" if side == SCARAB else "the reference producers"
        if none_quorum[side]["overflowed"] == 0:
            incomplete.append(f"{who} forged no ranking block that overflowed while no quorum was possible: their "
                              f"announcing none there shows nothing")
        if quorate[side]["announced"] == 0:
            unread = sorted(set(members[side]) & unusable)
            if quorate[side]["overflowed"] and unread:
                incomplete.append(f"{who} forged {quorate[side]['overflowed']} ranking blocks that overflowed once the "
                                  f"committee was quorate and showed no endorser block, but the logs of {unread} "
                                  f"cannot be read whole: an announcement may be in what is missing")
            elif quorate[side]["overflowed"]:
                problems.append(f"{who} forged {quorate[side]['overflowed']} ranking blocks that overflowed once the "
                                f"committee was quorate, and announced no endorser block")
            else:
                incomplete.append(f"{who} forged no ranking block that overflowed once the committee was quorate")
    reached = diffusion(producers, regimes, epoch_length, chain, members["reference"], unusable)
    problems += reached["problems"]
    incomplete += reached["incomplete"]
    verdict = "failed" if problems else "incomplete" if incomplete else "passed"

    def shown(w):
        return {"epochs": sorted(w["epochs"]), "sides": w["sides"],
                "producers": {n: {k: v for k, v in c.items() if not k.endswith("Examples")}
                              for n, c in sorted(w["producers"].items())}}
    return {"verdict": verdict, "problems": problems, "incomplete": incomplete, "logs": logs,
            "noQuorum": shown(windows[False]), "quorate": shown(windows[True]), "scarabEbs": reached["ebs"]}


def diffusion(producers, regimes, epoch_length, chain, references, unusable):
    """Whether the reference nodes took in, voted on and certified the EBs Scarab announced once the committee was
    quorate (#1678): an EB no peer of Scarab's was offered is never fetched, and one never fetched is never voted on.

    Judged are Scarab's announcements of the quorate window whose announcing block node 1's immutable chain holds
    (`chain`, [{slot, hash, announces}], matched by the block's hash, `rbHash`, and the EB it announces): such a block
    is k blocks deep when the run stops, so its EB had time to diffuse; an announcement after it did not, and is only
    counted. Every reference node of `references` must have acquired the body and the closure of each at its point
    (`LeiosBlockAcquired`, `LeiosBlockTxsAcquired`, by `ebSlot` and `ebHash`: another producer's EB of the same
    transactions has the same hash at another slot), which it can only fetch once some peer offered it, and Scarab
    first; and some reference node's vote state must have certified at least one of them (`LeiosCertified` naming its
    announcing block), which takes the votes of a quorum. A node whose log is in
    `unusable` (`log_problems`) shows nothing by its silence: what it lacks is incomplete, not a failure. With no
    chain witness, or no judged EB, the window shows nothing either, and is incomplete (CNF-2).

    Returns {"problems", "incomplete", "ebs"}, `ebs` per judged EB the reference nodes that acquired its body, its
    closure, voted for it, and whether one certified it."""
    scarab = producers.get(SCARAB)
    quorate = [a for a in (scarab or {}).get("announced", ())
               if (row := regime_of(a["slot"], epoch_length, regimes)) is not None and row["quorumPossible"]]
    problems, incomplete, ebs = [], [], []
    if chain is None:
        return {"problems": [], "ebs": [],
                "incomplete": ["no chain witness: which of Scarab's endorser blocks had time to diffuse is unknown"]}
    on_chain = {(b.get("hash"), b.get("announces")) for b in chain}
    judged = [a for a in quorate if (a["rbHash"], a["ebHash"]) in on_chain]
    if not judged:
        incomplete.append(f"none of Scarab's {len(quorate)} endorser blocks announced once the committee was quorate "
                          f"is on node 1's immutable chain: nothing shows whether the reference nodes took one in")
        return {"problems": problems, "incomplete": incomplete, "ebs": ebs}
    seen = {name: producers.get(name) for name in references}
    for a in judged:
        keys = {"acquired": (a["slot"], a["ebHash"]), "txsAcquired": (a["slot"], a["ebHash"]),
                "voted": a["rbHash"], "certified": a["rbHash"]}
        took = {k: sorted(n for n, p in seen.items() if p is not None and keys[k] in p.get(k, ()))
                for k in DIFFUSION_KINDS.values()}
        ebs.append({"ebHash": a["ebHash"], "slot": a["slot"], **took})
        for k, what in (("acquired", "body"), ("txsAcquired", "closure")):
            for name in references:
                if name in took[k]:
                    continue
                message = (f"{name} never acquired the {what} of Scarab's endorser block {str(a['ebHash'])[:16]} "
                           f"(slot {a['slot']}): it was not offered, or not fetched")
                if name in unusable:
                    incomplete.append(message + "; its log cannot show it whole")
                else:
                    problems.append(message)
    if not any(e["certified"] for e in ebs):
        message = (f"no reference node certified any of Scarab's {len(judged)} endorser blocks on node 1's chain once "
                   f"the committee was quorate (votes: {[len(e['voted']) for e in ebs]})")
        if set(references) & unusable:
            incomplete.append(message + f"; the logs of {sorted(set(references) & unusable)} cannot be read whole")
        else:
            problems.append(message)
    return {"problems": problems, "incomplete": incomplete, "ebs": ebs}


def adaptive_summary(producers, regimes, epoch_length):
    """Per producer (the reference nodes and Scarab) and window, the adaptive-endorsement samples and the least
    capacity scale they show."""
    out = {}
    for name, seen in sorted(producers.items()):
        for sample in seen["adaptive"]:
            row = regime_of(sample["slot"], epoch_length, regimes) if isinstance(sample["slot"], int) else None
            window = "unplaced" if row is None else "quorate" if row["quorumPossible"] else "noQuorum"
            entry = out.setdefault(name, {}).setdefault(window, {"samples": 0, "leastScale": None, "examples": []})
            entry["samples"] += 1
            if type(sample["scale"]) in (int, float) and 0 <= sample["scale"] <= 1:
                least = entry["leastScale"]
                entry["leastScale"] = sample["scale"] if least is None else min(least, sample["scale"])
            if len(entry["examples"]) < EXAMPLES:
                entry["examples"].append(sample["line"])
    return out


# ---------------------------------------------------------------- the chain

def inclusion_slots(chain, txids):
    """{txid: slot of the block of `chain` ([{slot, txIds}]) that holds it, or None}."""
    found = {}
    for txid in txids:
        found[txid] = next((b["slot"] for b in chain if txid in b["txIds"]), None)
    return found


def node_chain(name, node=1):
    """Node `node`'s immutable chain: per block its slot, block number, hash, the EB it announces and its transaction
    ids."""
    db = f"{ENV}/node-data/node{node}/db/immutable"
    blocks = []
    for chunk in in_ref(name, f"ls {db} | grep '\\.chunk$' | sort").stdout.split():
        data = subprocess.run(["docker", "exec", ref(name), "cat", f"{db}/{chunk}"],
                              capture_output=True, check=True).stdout
        for raw in split_chunk(data):
            described = lt.describe_leios_block(raw)
            blocks.append({"slot": described["slot"], "blockNo": described["blockNo"], "hash": described["hash"],
                           "announces": described["announces"], "txIds": describe_block(raw)["txIds"]})
    return blocks


# ---------------------------------------------------------------- a finished run

def read_producers(root, nodes, translating, *, prepared_forging=False):
    """{name: parsed log} of the reference nodes `nodes` (`<root>/node<n>.log`) and of Scarab (`follower.jsonl`) a
    finished run left in `root`, rc-2026w50's reference logs read where `translating`; a log that is not there is
    read as missing."""
    producers = {}
    for n in nodes:
        path = root / f"node{n}.log"
        try:
            producers[f"reference node {n}"] = reference_log(path.read_text(errors="replace") if path.exists()
                                                              else None, translating)
        except OSError as error:
            producers[f"reference node {n}"] = unreadable(error, REFERENCE_RECORDS)
    path = SINGLE_FOLLOWER.log(root)
    severities = lt.forging_severities(leios_follow.severities(leios_follow.EVENT_KINDS.read_text()))
    try:
        events, other, cut = read_final_log(path) if path.exists() else ([], [], None)
        producers[SCARAB] = scarab_log(events, other, cut, present=path.exists(), severities=severities,
                                       prepared_forging=prepared_forging)
    except OSError as error:
        producers[SCARAB] = unreadable(error, SCARAB_RECORDS)
    return producers


def judge_run(root, waves, cluster, chain, observed=(), *, seating_delay, translating, adaptive_enabled=False):
    """The verdict on the logs a finished run left in `root`, with the epoch regimes from `waves` ({label: {pools,
    txid, slot, epoch}}, the epochs of the registrations' blocks) and `cluster` (the run's `cluster` summary), and
    `chain` the blocks of node 1's immutable chain that announce an EB ([{slot, announces}], None when the run kept
    none). `observed` are the failures the live run saw that its files do not hold (`observed_failures`): each fails
    the verdict, whatever the logs show; the reference logs are rc-2026w50's, translated, where `translating`. Returns
    (verdict, regimes, adaptive samples)."""
    nodes = [n for n in range(1, cluster["pools"] + 1) if n != cluster["forger"]]
    producers = read_producers(root, nodes, translating,
                               prepared_forging=cluster.get("scarabPreparedForging", False))
    last_slot = max([b["slot"] for b in chain or ()] + [f["slot"] for p in producers.values() for f in p["forged"]]
                    + [0])
    regimes = epoch_regimes(cluster["dijkstraEpoch"], last_slot // cluster["epochLength"],
                            [(w["pools"], w.get("epoch")) for w in waves.values()], cluster["pools"],
                            Fraction(cluster["threshold"]), seating_delay)
    verdict = judge(producers, regimes, cluster["epochLength"], cluster["rbCapacityBytes"], chain,
                    expected=[*(f"reference node {n}" for n in nodes), SCARAB])
    missing = [w["txid"] for w in waves.values() if w.get("slot") is None]
    if missing or "late" not in waves:
        verdict["problems"].append(f"registrations not on node 1's immutable chain: {missing or 'the late wave'}")
    verdict["problems"] += list(observed)
    adaptive = adaptive_summary(producers, regimes, cluster["epochLength"])
    if adaptive_enabled:
        for name in sorted(producers):
            if adaptive.get(name, {}).get("quorate", {}).get("leastScale") is None:
                verdict["incomplete"].append(f"{name} has no measured adaptive EB capacity scale in the quorate window")
    if verdict["problems"]:
        verdict["verdict"] = "failed"
    elif verdict["incomplete"]:
        verdict["verdict"] = "incomplete"
    return verdict, regimes, adaptive


def observed_failures(summary):
    """The failures a run's `regimes.json` records the live run saw (`observedFailures`); for a run written before it
    kept them, its verdict's `Scarab failed` problems and a Scarab exit other than SIGTERM's."""
    if "observedFailures" in summary:
        return list(summary["observedFailures"])
    kept = [p for p in (summary.get("verdict") or {}).get("problems", []) if p.startswith("Scarab failed")]
    stopped = summary.get("scarabStopped")
    return kept + ([f"Scarab ended with {stopped}"] if "scarabStopped" in summary and stopped not in (0, 143) else [])


def rejudge(args):
    """`--rejudge RUN_DIR`: judge again the logs a finished run left in RUN_DIR, with its `regimes.json`; no devnet
    runs. A run that kept no chain witness is judged from the logs alone."""
    root = pathlib.Path(args.rejudge)
    try:
        summary = json.loads((root / "regimes.json").read_text())
    except (OSError, ValueError) as error:
        raise SystemExit(f"INCOMPLETE: leios-regimes: the run's regimes.json cannot be read: {error!r}")
    chain = (summary.get("chain") or {}).get("announcing")
    observed = observed_failures(summary)
    setting = summary.get("adaptiveEndorsements")
    # its recorded revision, or that of the image it names, for both what the revision decides
    revision = leios_traces.summary_revision(summary)
    verdict, regimes, adaptive = judge_run(root, summary["waves"], summary["cluster"], chain, observed,
                                          seating_delay=lt.committee_delay(revision),
                                          translating=leios_traces.translates(revision),
                                          adaptive_enabled=isinstance(setting, dict) and setting.get("Enabled") is True)
    print(json.dumps({"verdict": verdict, "regimes": regimes, "adaptiveEndorsements": setting, "adaptiveSamples": adaptive,
                      "chainWitness": chain is not None, "observedFailures": observed}), flush=True)
    _exit_on(verdict)


def _exit_on(verdict):
    if verdict["verdict"] == "failed":
        raise SystemExit(f"leios-regimes failed: {verdict['problems']}")
    if verdict["verdict"] == "incomplete":
        raise SystemExit(f"INCOMPLETE: leios-regimes: {verdict['incomplete']}")


# ---------------------------------------------------------------- commands

def wave_tx_command(wave, label, txin, address):
    """One transaction re-registering the pools of `wave` with their BLS keys (`leios_traffic`'s certificates),
    witnessed by the funding key and each pool's cold and reward keys; prints its id. Its only output is the change,
    `<id>#0`."""
    net = f"--testnet-magic {MAGIC} --socket-path {socket()}"
    certs = " ".join(f"--certificate-file {TX}/pool{n}.cert" for n in wave)
    keys = " ".join(f"--signing-key-file {ENV}/pools-keys/pool{n}/{k}.skey" for n in wave
                    for k in ("cold", "staking-reward"))
    body, signed = f"{TX}/{label}.body", f"{TX}/{label}.tx"
    return (f"{CLI} transaction build {net} --tx-in {txin} --change-address {address} {certs} "
            f"--witness-override {1 + 2 * len(wave)} --out-file {body} && "
            f"{CLI} transaction sign --tx-body-file {body} --signing-key-file {ENV}/utxo-keys/utxo1/utxo.skey {keys} "
            f"--testnet-magic {MAGIC} --out-file {signed} && {CLI} transaction submit {net} --tx-file {signed} && "
            f"{CLI} transaction txid --output-text --tx-file {signed}")


def build_parts(inputs, parts):
    """`inputs` ([(index, txin)]) dealt into `parts` lists for the parallel build, in order within each."""
    dealt = [[] for _ in range(max(1, parts))]
    for k, item in enumerate(inputs):
        dealt[k % len(dealt)].append(item)
    return [d for d in dealt if d]


def parallel_build_script(address, fee, parts):
    """Build and sign the load transactions of `parts` input files (`LOAD/inputs.<k>`) at once, one loop each
    (`leios_traffic.load_txs_script`); prints how many signed transactions there are."""
    loops = " ".join(f"( {lt.load_txs_script(address, fee, inputs=f'{LOAD}/inputs.{k}')} ) &" for k in range(parts))
    return f"{loops} wait; ls {LOAD} | grep -c '^t[0-9]*\\.tx$'"


def class_digest(root):
    """The SHA-256 of the frozen `Capacity$` class the run's Scarab node ran (`<run dir>/classes`), which tells the
    builds apart."""
    path = SINGLE_FOLLOWER.directory(root, "classes") / "node/xyz/kd5ujc/scarab/node/mempool/Capacity$.class"
    return hashlib.sha256(path.read_bytes()).hexdigest() if path.exists() else None


# ---------------------------------------------------------------- the run

def _json(name, command, timeout=60):
    return json.loads(in_ref(name, command, timeout=timeout).stdout)


def leios_regimes(args):
    if getattr(args, "rejudge", None):
        return rejudge(args)
    started = time.monotonic()
    root = data_root(args.name)
    if root.exists():
        raise SystemExit(f"{root} exists; run `devnet.py down` first")
    leios_follow.require_classes(args, store_check=False)
    early, late = registration_waves(args.pools, args.forger, args.keyed_early)
    dijkstra_plan(args.dijkstra_epoch, args.genesis_protocol_major)
    verify_reference_image()
    ref_launch = claim_run_dir(
        args.name, root, marker_file="ref.launch",
        exist_message=f"{root} exists; run `devnet.py down` first",
        subdirs=("genesis",),
    )
    args.launches = []
    args.reference = start_reference(args.name, cpus=args.cpus, memory=args.memory, work=args.work_size,
                                     launch_id=ref_launch, expect_launch=True).stdout.strip()
    try:
        _drive(args, root, started, early, late)
    finally:
        leios_follow.remove(args)
        remove_reference(args.reference, root, args.pools)


def remove_reference(container, root, pools):
    """The reference container, removed on every exit, its nodes' logs kept in the run directory first."""
    for n in range(1, pools + 1):
        log = subprocess.run(["docker", "exec", container, "cat", f"/work/node{n}.log"], capture_output=True)
        if log.returncode == 0:
            (root / f"node{n}.log").write_bytes(log.stdout)
    subprocess.run(["docker", "rm", "-f", container], capture_output=True)


def _drive(args, root, started, early, late):
    log = lambda m: print(json.dumps(m), flush=True)  # noqa: E731
    image_slot = read_json(args.name, f"{IMAGE_CONFIG}/shelley-genesis.json")["slotLength"]
    spec = lt.dijkstra_spec(read_json(args.name, f"{IMAGE_CONFIG}/dijkstra-genesis.json"), image_slot, args.slot_length)
    threshold = Fraction(str(spec["leiosQuorumStakeThreshold"]))
    check_waves(args.pools, early, late, threshold)
    adaptive = args.adaptive_endorsements == "on"
    in_ref(args.name, f"mkdir -p {ENV}-spec {TX} {LOAD}")
    put_file(args.name, f"{ENV}-spec/dijkstra.json", json.dumps(spec, indent=2))
    # the offer lead is written only when given: rc-2026w49's nodes and Scarab's read none, and a build that still
    # reads one (rc-2026w47's rule) then takes its default, as on the public testnet, whose configuration has none
    lead = {} if args.min_offer_lead is None else {"LeiosMinOfferLead": args.min_offer_lead}
    make_network(args, spec_dijkstra=f"{ENV}-spec/dijkstra.json",
                 config_extra={**lead, **lt.announcement_age_limits(spec), **adaptive_config(adaptive)},
                 lead=leios_follow.CLOCK_LEAD)
    written = read_json(args.name, f"{ENV}/config.json").get("LeiosAdaptiveEndorsements")
    if written != adaptive_config(adaptive)["LeiosAdaptiveEndorsements"]:
        raise SystemExit(f"the nodes' configuration has LeiosAdaptiveEndorsements {written}, not {adaptive}")
    image, revision = running_reference(args.name)
    seating_delay = lt.committee_delay(revision)
    translating = leios_traces.translates(revision)
    log({"image": image, "nodeRevision": revision, "threshold": str(threshold), "keyedEarly": early, "keyedLate": late,
         "adaptiveEndorsements": written})
    for n in range(1, args.pools + 1):
        in_ref(args.name, lt.bls_keygen_command(n))
    # Scarab is pool `forger`: that pool's throwaway keys of the run, its reference node never started
    keys = root / "voter"
    keys.mkdir(mode=0o700)
    for f in lt.VOTER_FILES:
        raw = subprocess.run(["docker", "exec", ref(args.name), "cat", f"{ENV}/pools-keys/pool{args.forger}/{f}"],
                             capture_output=True, check=True).stdout
        (keys / f).write_bytes(raw)
        (keys / f).chmod(0o600)
    ports = start_nodes(args, root, bls_key=lambda n: f"{ENV}/pools-keys/pool{n}/bls.skey",
                        extra_roots=lambda n: (lt.VOTER_PORT,), skip=args.forger)
    deadline = started + args.timeout
    severities = lt.forging_severities(leios_follow.severities(leios_follow.EVENT_KINDS.read_text()))
    net = f"--testnet-magic {MAGIC} --socket-path {socket()}"

    def wait_for(what, done, poll=1.0):
        while True:
            t = tip(args.name)
            result = done(t) if t is not None and "epoch" in t else None
            if time.monotonic() > deadline:  # also for an answer that came after it
                raise SystemExit(f"{what} did not happen within {args.timeout} s (tip {t})")
            if result:
                return result
            time.sleep(poll)

    def included(txid):
        r = in_ref(args.name, f"{CLI} query utxo --tx-in {txid}#0 {net} --output-json", check=False)
        try:
            return r.returncode == 0 and bool(json.loads(r.stdout))
        except json.JSONDecodeError:
            return False

    follower_args = SimpleNamespace(name=args.name, follow_node=1, scala_cpus=args.scala_cpus,
                                    launches=args.launches)
    follower = leios_follow.start(follower_args, (f"127.0.0.1:{lt.VOTER_PORT}", keys), forges=True, trust_node=True)
    log({"scarabStarted": {"pool": args.forger, "follows": 1}})
    started_late = leios_follow.late_start(root, follower, severities, deadline)
    if started_late:
        raise SystemExit(f"INCOMPLETE: leios-regimes: {started_late}")
    entered = wait_for("Dijkstra", lambda t: t if t.get("era", "").lower() == "dijkstra" else None)
    log({"dijkstra": entered})
    pparams = _json(args.name, f"{CLI} query protocol-parameters {net}")
    capacity = lt.rb_capacity(pparams)
    stake = in_ref(args.name, f"{CLI} query stake-distribution {net} --output-json", check=False)
    log({"stakeDistribution": (stake.stdout or stake.stderr).strip()[:2000]})
    for n in range(1, args.pools + 1):
        in_ref(args.name, lt.registration_certificate_command(n, pparams["minPoolCost"], spec["minPoolMargin"]))
    address = in_ref(args.name, f"{CLI} address build --payment-verification-key-file "
                                f"{ENV}/utxo-keys/utxo1/utxo.vkey --testnet-magic {MAGIC}").stdout.strip()
    utxo = _json(args.name, f"{CLI} query utxo --address {address} {net} --output-json")
    txin = max(utxo, key=lambda i: utxo[i]["value"]["lovelace"])
    waves = {}
    if early:
        r = in_ref(args.name, wave_tx_command(early, "early", txin, address), check=False, timeout=120)
        if r.returncode != 0:
            raise SystemExit(f"the early BLS registrations were refused: {(r.stderr or r.stdout).strip()[:800]}")
        txid = r.stdout.strip().splitlines()[-1]
        at = wait_for("the early registrations' inclusion", lambda t: t if included(txid) else None, poll=0.5)
        waves["early"] = {"pools": early, "txid": txid, "seenAtEpoch": at["epoch"]}
        log({"registered": waves["early"]})
        txin = f"{txid}#0"

    # the load: chained fan-outs, then one padded transaction per fan-out output, built in parallel
    fee = pparams["txFeePerByte"] * pparams["maxTxSize"] + pparams["txFeeFixed"]
    value = _json(args.name, f"{CLI} query utxo --tx-in {txin} {net} --output-json")[txin]["value"]["lovelace"]
    fans, inputs = [], []
    for k, outputs in enumerate(lt.fan_out_plan(args.load_txs, lt.FAN_OUT_PER_TX)):
        command, value = lt.fan_out_command(k, txin, value, address, outputs, fee)
        fan_txid = in_ref(args.name, command).stdout.strip().splitlines()[-1]
        fans.append(f"{TX}/fan{k}.tx")
        inputs += [f"{fan_txid}#{i}" for i in range(outputs)]
        txin = f"{fan_txid}#{outputs}"
    ok, failed = submission_outcomes(fans, in_ref(args.name, submit_all_script(fans, parallelism=1, cli=CLI),
                                                  timeout=120, check=False))
    if failed:
        raise SystemExit(f"the fan-out transactions were refused: {failed}")
    put_file(args.name, f"{LOAD}/meta.json", json.dumps(lt.padding_metadata(args.load_tx_bytes)))
    parts = build_parts(list(enumerate(inputs)), args.build_parallelism)
    for k, part in enumerate(parts):
        put_file(args.name, f"{LOAD}/inputs.{k}", "".join(f"{i} {txin_i}\n" for i, txin_i in part))
    built = in_ref(args.name, parallel_build_script(address, fee, len(parts)), timeout=60 + args.load_txs)
    if int(built.stdout.strip().splitlines()[-1]) != args.load_txs:
        raise SystemExit(f"{built.stdout.strip()} load transactions built, not {args.load_txs}")
    funding = txin  # the last fan-out's change: the late wave's input
    wait_for("the fan-outs' inclusion", lambda t: t if included(funding.split("#")[0]) else None, poll=0.5)
    tx_bytes = len(bytes.fromhex(json.loads(in_ref(args.name, f"cat {LOAD}/t0.tx").stdout)["cborHex"]))
    if tx_bytes > pparams["maxTxSize"]:
        raise SystemExit(f"a load transaction of {tx_bytes} bytes exceeds maxTxSize {pparams['maxTxSize']}")
    target = int(capacity * args.overflow)
    log({"loadTxs": args.load_txs, "loadTxBytes": tx_bytes, "rbCapacityBytes": capacity, "mempoolTargetBytes": target,
         "loadStartsAt": tip(args.name)})

    # the load runs from here; the late wave goes in one epoch after the early wave's, and the load runs until
    # Scarab and a reference node have announced an EB once the committee is quorate
    early_epoch = waves["early"]["seenAtEpoch"] if early else entered["epoch"] - 1
    left = list(range(args.load_txs))
    submitted, rejected, last_check = 0, 0, time.monotonic()
    quorate_from, failure, counts, announced_both, settled_at = None, None, {}, None, None
    window = {"passes": 0, "waves": 0, "mempoolMin": None, "mempoolMax": 0}
    while time.monotonic() < deadline and left:
        size = _json(args.name, f"{CLI} query tx-mempool info {net}")["sizeInBytes"]
        window.update(passes=window["passes"] + 1, mempoolMax=max(window["mempoolMax"], size),
                      mempoolMin=size if window["mempoolMin"] is None else min(window["mempoolMin"], size))
        wave = lt.wave_size(size, target, tx_bytes, len(left))
        if wave:
            files = [f"{LOAD}/t{i}.tx" for i in left[:wave]]
            left = left[wave:]
            ok, failed = submission_outcomes(files, in_ref(args.name, submit_all_script(files, cli=CLI), timeout=120,
                                                           check=False))
            window["waves"] += 1
            submitted, rejected = submitted + len(ok), rejected + len(failed)
            for f, error in failed.items():
                log({"rejected": f, "error": error})
        now = tip(args.name)
        if "late" not in waves and now is not None and now.get("epoch", 0) >= early_epoch + 1:
            r = in_ref(args.name, wave_tx_command(late, "late", funding, address), check=False, timeout=120)
            if r.returncode != 0:
                raise SystemExit(f"the late BLS registrations were refused: {(r.stderr or r.stdout).strip()[:800]}")
            waves["late"] = {"pools": late, "txid": r.stdout.strip().splitlines()[-1], "submittedAtEpoch": now["epoch"]}
            log({"submitted": waves["late"]})
        if "late" in waves and "seenAtEpoch" not in waves["late"] and included(waves["late"]["txid"]):
            waves["late"]["seenAtEpoch"] = tip(args.name)["epoch"]
            # The observed tip can be later than inclusion; this is an upper bound on the first quorate slot.
            quorate_from = (waves["late"]["seenAtEpoch"] + seating_delay) * args.epoch_length
            log({"registered": waves["late"], "quorateFromSlotAtMost": quorate_from})
        if time.monotonic() - last_check > args.check_seconds:
            last_check = time.monotonic()
            failure = leios_follow.problem(root, follower, severities)
            if failure:
                log({"scarabFailed": failure})
                break
            scarab_seen = scarab_log(read_log(SINGLE_FOLLOWER.log(root))[0], prepared_forging=True)
            reference_seen = reference_log(in_ref(args.name, ANNOUNCED_COMMAND, check=False).stdout, translating)
            counts = {"scarabForged": len(scarab_seen["forged"]), "scarabAnnounced": len(scarab_seen["announced"]),
                      "referenceAnnounced": len(reference_seen["announced"])}
            log({"submitted": submitted, "left": len(left), **window, **counts, "tip": now})
            window = {"passes": 0, "waves": 0, "mempoolMin": None, "mempoolMax": 0}
            if announced_both is None and quorate_from is not None and all(
                    any(a["slot"] >= quorate_from for a in seen["announced"]) for seen in (scarab_seen, reference_seen)):
                announced_both = time.monotonic()
                log({"announcedOnceQuorate": True})
            # then until a reference node certifies an EB Scarab announced once quorate, or --diffusion-seconds pass,
            # and after that until the chain is k blocks longer, so that node 1's immutable chain holds the
            # announcing block, which the judge requires of the EBs it judges
            if announced_both is not None and settled_at is None:
                ours = {a["rbHash"] for a in scarab_seen["announced"] if a["slot"] >= quorate_from}
                certified = reference_log(in_ref(args.name, CERTIFIED_COMMAND, check=False).stdout,
                                          translating)["certified"]
                if ours & certified or time.monotonic() - announced_both > args.diffusion_seconds:
                    settled_at = (now or {}).get("block", 0) + args.security_param + 1
                    log({"scarabCertified": sorted(ours & certified), "stopAtBlock": settled_at})
        if settled_at is not None and now is not None and now.get("block", 0) >= settled_at:
            break
        time.sleep(0.5)
    log({"loadStopped": submitted, "left": len(left), "rejected": rejected, "scarabFailure": failure})
    status = leios_follow.stop(follower_args, follower)
    lt.stop_nodes(args.reference)
    for n in ports:
        # kept before the judge reads them; a log that cannot be read is judged missing
        r = subprocess.run(["docker", "exec", ref(args.name), "cat", f"/work/node{n}.log"], capture_output=True)
        if r.returncode == 0:
            (root / f"node{n}.log").write_bytes(r.stdout)
    blocks = node_chain(args.name)
    slots = inclusion_slots(blocks, [w["txid"] for w in waves.values()])
    for w in waves.values():
        w["slot"] = slots.get(w["txid"])
        w["epoch"] = None if w["slot"] is None else w["slot"] // args.epoch_length
    chain = [{"slot": b["slot"], "hash": b["hash"], "announces": b["announces"]} for b in blocks if b["announces"]]
    cluster = {"scarabPreparedForging": True, "pools": args.pools, "forger": args.forger, "epochLength": args.epoch_length,
               "slotLength": args.slot_length, "activeSlotsCoeff": args.active_slots_coeff,
               "securityParam": args.security_param, "dijkstraEpoch": args.dijkstra_epoch,
               "threshold": str(threshold), "leiosMinOfferLead": args.min_offer_lead,
               "rbCapacityBytes": capacity, "loadTxBytes": tx_bytes, "mempoolTargetBytes": target}
    observed = ([f"Scarab failed: {failure}"] if failure else []) + (
        [f"Scarab ended with {status}"] if status not in (0, 143) else [])
    verdict, regimes, adaptive_samples = judge_run(root, waves, cluster, chain, observed, seating_delay=seating_delay,
                                                 translating=translating,
                                                 adaptive_enabled=adaptive)
    try:
        other = read_final_log(SINGLE_FOLLOWER.log(root))[1] if SINGLE_FOLLOWER.log(root).exists() else []
    except OSError:
        other = []
    summary = {"image": image, "nodeRevision": revision, "scarabCapacityClass": class_digest(root),
               "scarabOwnBuild": not os.environ.get("SCARAB_FOLLOW_CLASSES"),
               "seconds": round(time.monotonic() - started), "verdict": verdict, "regimes": regimes,
               "waves": waves, "adaptiveEndorsements": written, "adaptiveSamples": adaptive_samples,
               "chain": {"lastSlot": max((b["slot"] for b in blocks), default=None), "announcing": chain},
               "scarabStopped": status, "observedFailures": observed, "scarabUnparsed": other[:5],
               "loadSubmitted": submitted, "loadRejected": rejected, "cluster": cluster}
    (root / "regimes.json").write_text(json.dumps(summary, indent=2))
    print(json.dumps(summary), flush=True)
    _exit_on(verdict)
