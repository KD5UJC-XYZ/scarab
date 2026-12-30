# SPDX-License-Identifier: Apache-2.0
"""`leios-traffic --follow` (#73, #54): the Scala node follows the reference Leios cluster, and is judged against it.

The follower is the plain `devnet.py follow` of the cluster (`follower.py`), started with the build the cluster runs
(`--reference-build leios`, the alias of whichever release the Leios build is pinned at), a chain database (`--db`,
under which the Leios build keeps its endorser-block store, `LeiosStorage.follows`) and a node-to-client socket
(`--local-socket`). It reads the genesis directory `start_nodes` writes, whose `config.json` is the cluster's own,
`LeiosMinOfferLead` included. Its container joins the reference container's network namespace
(`cluster.scala_container`), so it reaches reference node `--follow-node` at `127.0.0.1:<port>` of `ports.json`,
started at once in the `CLOCK_LEAD` seconds before the network's clock; a forging one that is not running by then
makes the run incomplete (`late_start`).

The end of the run is ordered so that the whole chain the Scala node selected lies in the reference nodes'
ImmutableDBs, which `leios_traffic` reads after the nodes stop: once every reference node is past the block the load
stopped at plus `k + 2`, the follower is waited for until its own tip is that far too (`--follow-catch-up` seconds
at most), then until it is at most a block behind the reference's current tip (`near_tip`, within the same limit
again), since a restarted follower can reach that block late; then, while both run, the same-point ledger state of
both is asked (`compare.whole_state`, Dijkstra included); then the follower is stopped, and the reference nodes run on
until every one is `k + 2` blocks past the follower's last block. Its store is read afterwards, once its process has
released the store's lock, by the tool `LeiosStoreCheckMain` (`tools`), for every endorser block the reference chain
announces up to the follower's tip.

Before the load starts, LocalTxMonitor is compared on both nodes (`monitor_comparison`, #1873): one of the load's
Dijkstra transactions is submitted to the follower and to the reference node over their node-to-client sockets, and
the `NextTx` replies of both nodes for it must be the same bytes (`monitor_verdict`): rc-2026w51 lists a Dijkstra
transaction in its block form, with its phase-2 flag.

The judge (`judge_follower`) passes only when the follower's selected chain, rebuilt from its `extended` and
`rolledBack` lines (`follower_chain`), is the reference chain's prefix, compared position by position from Origin;
when the closure of the endorser block each certifying block of that matched prefix certifies is complete in the
follower's store; when its log has no line written at an error severity or above (`effective_severity`: a library
line's own `level`, the node's overrides by kind and field, else the kind's severity in `EventKind.scala`) and no
unparsed output; and when the same-point ledger state is equal on every byte. A fork within `k` blocks of the tip
(kept as `forkAtStop`), a gap in the follower's chain, a roll-back to a point it did not hold, an uncompared ledger
state or no certifying block is incomplete, never a pass (CNF-2); a deeper fork fails.

A reference node ends its connection with a peer that asks it for an endorser block, or for transactions of one, it
does not hold. Each such refusal of a request of the follower's is read from the nodes' logs (`refused_requests`)
and judged (`refused_verdict`): one for what nothing offered the follower on that connection fails the run.
"""
import calendar
import json
import os
import re
import shutil
import subprocess
import sys
import time
import uuid
from .. import compare, ledgercompare, leios_traces, ntclocal, ntcquery, refusalcorpus
from ..cbor import Tag, enc
from ..cluster import class_sources, database_mounts, freeze_classes, scala_container
from ..follower import STANDALONE_TOKEN_ENV, given_classes
from ..dijkstra import RELEASE_BUILDS, running_reference, socket as reference_socket
from ..util import ENTRY, MAGIC, REPO, SINGLE_FOLLOWER, docker, event_time, read_final_log, read_log, ref
from cleanup import LABEL

# the Leios build's alias, which follows it across re-pins; another build's classes (`given_classes`) may predate the
# alias, so they get the build's own name, `refusalcorpus.LEIOS`
BUILD = "leios"
EVENT_KINDS = REPO / "node/src/main/scala/xyz/kd5ujc/scarab/node/log/EventKind.scala"
STORE_CHECK = "xyz.kd5ujc.scarab.node.tools.LeiosStoreCheckMain"
TOOLS_CLASSES = REPO / "tools/target/scala-3.9.0/classes"
FAILING = ("Error", "Critical", "Alert", "Emergency")
# The lines the node writes at another severity than their kind's (`Line.at`), by their kind and the field that tells
# them apart: `PeerSelectionLines`, `Traced` and `NodeEvent` of node/src/main/.../log. A library line (`slf4j`) carries
# its own as `level`.
OVERRIDES = {
    ("ledgerPeers", "action", "snapshotVerificationFailed"): "Error",
    ("ledgerPeers", "action", "snapshotIgnored"): "Warning",
    ("ledgerPeers", "action", "poolSkipped"): "Warning",
    ("ledgerPeers", "action", "unreadable"): "Warning",
    ("connection", "what", "refused"): "Warning",
    ("connection", "what", "acceptHardLimit"): "Warning",
    ("inbound", "state", "refused"): "Warning",
    ("peerSelectionRoots", "action", "failure"): "Warning",
    ("peerSelectionPromote", "action", "failed"): "Warning",
    ("peerSelectionDemote", "action", "failed"): "Warning",
}
# the hard-fork era indexes of a block query: Shelley to Conway, and Dijkstra (7) under the Leios build
LEIOS_ERAS = range(1, 8)
# A refused LeiosFetch request in a reference node's log: the `error` of its `LeiosInvalidRequest` line, the `show` of
# `ExnLeiosInvalidRequest` (ouroboros-consensus d6856cd1
# `Ouroboros/Consensus/MiniProtocol/LeiosFetch/Server.hs:58-66`), which names the point asked for and the
# offsets it lacked; and the part of the endorser block a peer has to have offered before each is asked for (`part` of the follower's `leiosNotifyOffer`).
REFUSED_REQUEST = re.compile(r"(ExnLeiosUnknown(?:Block|Txs)Requested) \((\d+), ([0-9a-f]{64})\)(?: (\[[\d,]*\]))?")
OFFERED_PART = {"ExnLeiosUnknownBlockRequested": "body", "ExnLeiosUnknownTxsRequested": "closure"}
STOP_SECONDS = 30


# ---------------------------------------------------------------- pure helpers

def severities(source):
    """{event name: severity} of the `case <Kind> extends EventKind(Area.<area>, Severity.<severity>)` lines of
    `EventKind.scala`; the event name of a line is the case name with a lower-case initial (`EventKind.name`)."""
    table = {}
    for kind, severity in re.findall(r"case (\w+) extends EventKind\(Area\.\w+, Severity\.(\w+)\)", source):
        table[kind[0].lower() + kind[1:]] = severity
    return table


def effective_severity(event, kinds):
    """The severity a log line was written at: a library line's own `level`, else the override of its kind and
    distinguishing field (`OVERRIDES`), else its kind's (`kinds`, `severities`); None for a kind not in the table."""
    name = event.get("event")
    if name == "slf4j" and isinstance(event.get("level"), str):
        return event["level"]
    for (kind, field, value), severity in OVERRIDES.items():
        if name == kind and event.get(field) == value:
            return severity
    return kinds.get(name)


def failing(events, kinds):
    """The lines of `events` written at an error severity or above (`effective_severity`)."""
    return [e for e in events if effective_severity(e, kinds) in FAILING]


def follower_chain(events):
    """(chain, unrecognised): the chain the follower selected at the end of its log, its `extended` blocks
    ({slot, blockNo, hash}) in order, each `rolledBack` cutting it back to its `to` point (Origin: `to` without a
    hash); and every roll-back whose point is not on the chain rebuilt so far, which leaves the chain unknown from
    there (it is then cut to nothing). A start on the database of an earlier one (`volatileResumed`) resumes the
    chain that one logged, less the `dropped` blocks after the immutable tip it did not apply again, so a log that a
    restart continues is read whole. A start that cut its immutable chain (`immutableIncomplete`) drops the cut block
    and every block after it; its `volatileResumed` then applies again the `resumed` blocks after the cut, in order,
    and the blocks it drops were among those cut."""
    chain, unrecognised, cut = [], [], None
    for e in events:
        if e.get("event") == "immutableIncomplete":
            at = next((i for i, b in enumerate(chain) if b["hash"] == (e.get("block") or {}).get("hash")), None)
            if at is not None:
                chain, cut = chain[:at], (chain, at)
        elif e.get("event") == "volatileResumed":
            if cut is not None:
                whole, at = cut
                chain = whole[:at + e.get("resumed", 0)]
            elif e.get("dropped", 0) > 0:
                chain = chain[:max(0, len(chain) - e["dropped"])]
            cut = None
        elif e.get("event") == "extended":
            chain.append(e["block"])
        elif e.get("event") == "rolledBack":
            to = e.get("to") or {}
            if to.get("hash") is None:
                chain = []
                continue
            keep = next((i for i in range(len(chain) - 1, -1, -1) if chain[i]["hash"] == to["hash"]), None)
            if keep is None:
                unrecognised.append(to)
            chain = chain[:keep + 1] if keep is not None else []
    return chain, unrecognised


def selected_chain(events):
    """The chain of `follower_chain`, alone."""
    return follower_chain(events)[0]


def follower_command(name, node, scala_cpus, voter=None, forges=False, *, trust_node=False, own_classes=True,
                     release=None):
    """The `devnet.py follow` process of the follower of the Leios cluster; with `voter` (its listening address and
    the directory of a pool's keys) it listens and votes, and with `forges` it also forges. The checkout's classes
    (`own_classes`) are given the alias `leios`, another build's the Leios build's own name, which it knows; with
    `release`, the build of the release the cluster runs (`dijkstra.RELEASE_BUILDS`), both are given that."""
    build = release or (BUILD if own_classes else refusalcorpus.LEIOS)
    extra = [] if voter is None else ["--listen", voter[0], "--voter-keys", str(voter[1])]
    extra += ["--voter-forges"] if voter is not None and forges else []
    if trust_node:
        extra.append("--trust-node")
    return [sys.executable, str(ENTRY), "--name", name, "follow", "--reference-build", build, "--db",
            "--local-socket", "--node", str(node), "--scala-cpus", str(scala_cpus), *extra]


def tip_block(events):
    """The block number of the follower's selected tip, or None before its first block."""
    chain = selected_chain(events)
    return chain[-1]["blockNo"] if chain else None


def store_lines(text):
    """{(slot, hash): {"body", "closureTxs", "closureDigest"}} of `LeiosStoreCheckMain`'s JSON lines, and its error
    lines."""
    found, errors = {}, []
    for line in text.splitlines():
        try:
            row = json.loads(line)
        except json.JSONDecodeError:
            if line.strip():
                errors.append(line)
            continue
        if isinstance(row, dict) and "slot" in row and "hash" in row:
            found[(row["slot"], row["hash"])] = {k: row.get(k) for k in ("body", "closureTxs", "closureDigest")}
        else:
            errors.append(line)
    return found, errors


def matched_prefix(reference, scala):
    """How many blocks of the follower's chain are the reference chain's, position by position from Origin (block,
    slot and hash), and the first block that is not, or None."""
    for i, b in enumerate(scala):
        r = reference[i] if i < len(reference) else None
        if r is None or (r["blockNo"], r["slot"], r["hash"]) != (b["blockNo"], b["slot"], b["hash"]):
            return i, b
    return len(scala), None


def judge_follower(reference, scala, store, events, other, kinds, security_param, whole=None, exit_code=None,
                   unrecognised=(), removed_upto=None, monitor=None, queries=None):
    """The verdict on the follower. `reference` is the chain every reference node holds in its ImmutableDB (described
    blocks from Origin, `leios_traffic.describe_leios_block`), `scala` the follower's selected chain and
    `unrecognised` the roll-backs to a point it did not hold (`follower_chain`), `store` what its endorser-block store
    holds of each EB point (`store_lines`), `events` and `other` its log (`read_log`), `kinds` the severities of
    `severities`, `whole` the result of `compare.whole_state`, `monitor` that of `monitor_comparison` (None when
    the run did not make it: not compared, so a run that would pass is incomplete, CNF-2), `queries` that of
    `version_queries` (None, likewise, when the run did not ask them). `removed_upto`, after a restart whose
    endorser-block store the run removed (`leios_traffic --follow-restart`), is the follower's last immutable block
    then: a closure certified at or below it was applied before the removal and is not fetched again, so its absence
    is no problem.

    The follower's chain is compared with the reference's position by position from Origin (`matched_prefix`), and
    only the matched part counts: a certifying block counts once the follower's chain holds it at its position. A
    first unmatched block that is a reference block at another position is a gap in the follower's chain, one past the
    reference's immutable chain is not judged yet, and one off the reference's chain is a fork: within `k` blocks of
    the follower's tip it is kept as `forkAtStop` and the evidence is incomplete, deeper it fails. A roll-back to a
    point the follower did not hold leaves its chain unknown: incomplete.

    Returns {"verdict": "passed" | "incomplete" | "failed", "problems", "incomplete", ...counts}."""
    problems, incomplete = [], []
    matched, fork = matched_prefix(reference, scala)
    positions = {b["hash"]: i for i, b in enumerate(reference)}
    if not scala:
        problems.append("the follower applied no block")
    elif fork is not None:
        depth = len(scala) - 1 - matched
        where = f"the follower's block {fork['blockNo']} (slot {fork['slot']}, {fork['hash'][:16]}) at position {matched}"
        if fork["hash"] in positions:
            incomplete.append(f"{where} is the reference's block at position {positions[fork['hash']]}: a gap in the "
                              f"follower's chain")
        elif matched >= len(reference):
            incomplete.append(f"{where} is past the reference nodes' immutable chain")
        elif depth >= security_param:
            problems.append(f"{where} is not the reference's, {depth} blocks below its tip")
        else:
            incomplete.append(f"{where} is not the reference's, {depth} blocks below its tip: a fork at the stop")
    for to in unrecognised:
        incomplete.append(f"the follower rolled back to {to}, a point its log does not show it holding")
    upto = reference[:matched]
    by_no = {b["blockNo"]: b for b in upto}
    announced = [b for b in upto if b["announces"]]
    stored = [store.get((b["slot"], b["announces"]), {}) for b in announced]
    certifying = []
    for b in upto:
        if not b["certifies"]:
            continue
        parent = by_no.get(b["blockNo"] - 1)
        eb = parent["announces"] if parent is not None and parent["hash"] == b["prevHash"] else None
        held = store.get((parent["slot"], eb), {}) if eb else {}
        row = {"block": b["blockNo"], "slot": b["slot"], "eb": eb, "closureTxs": held.get("closureTxs")}
        certifying.append(row)
        if eb is None:
            problems.append(f"certifying block {b['blockNo']} does not extend an announcing block")
        elif held.get("closureTxs") is None and not (removed_upto is not None and b["blockNo"] <= removed_upto):
            problems.append(f"the follower applied certifying block {b['blockNo']}, but the closure of EB "
                            f"{eb[:16]} is not complete in its store (body {'held' if held.get('body') else 'absent'})")
    if not certifying:
        incomplete.append("no certifying block is on the follower's chain")
    errors = failing(events, kinds)
    for e in errors[:5]:
        problems.append(f"the follower logged {e.get('event')}: {json.dumps(e)[:600]}")
    if len(errors) > 5:
        problems.append(f"{len(errors) - 5} more error lines in the follower's log")
    if other:
        problems.append(f"unparsed follower output: {other[0][:300]}")
    if exit_code is not None and exit_code not in (0, 143):
        problems.append(f"the follower ended with {exit_code}")
    warnings = {}
    for e in events:
        if effective_severity(e, kinds) == "Warning":
            warnings[e["event"]] = warnings.get(e["event"], 0) + 1
    ledger = whole_verdict(whole)
    if ledger["status"] == "differs":
        problems.append(f"the same-point ledger state differs: {ledger['detail']}")
    elif ledger["status"] != "matched":
        incomplete.append(f"the same-point ledger state was not compared: {ledger['detail']}")
    txmonitor = monitor_verdict(monitor)
    if txmonitor["status"] == "differs":
        problems.append(f"LocalTxMonitor's NextTx differs: {txmonitor['detail']}")
    elif txmonitor["status"] != "matched":
        incomplete.append(f"LocalTxMonitor's NextTx was not compared: {txmonitor['detail']}")
    asked = queries_verdict(queries)
    if asked["status"] == "differs":
        problems.append(f"node-to-client answers differ: {asked['detail']}")
    elif asked["status"] != "matched":
        incomplete.append(f"node-to-client answers were not compared: {asked['detail']}")
    verdict = "failed" if problems else "incomplete" if incomplete else "passed"
    return {"verdict": verdict, "problems": problems, "incomplete": incomplete, "txMonitor": txmonitor,
            "versionQueries": asked,
            "blocksFollowed": len(scala), "blocksOnReferenceChain": matched,
            "dijkstraBlocks": sum(1 for b in upto if b["era"] == "dijkstra"),
            "forkAtStop": None if fork is None else {"blockNo": fork["blockNo"], "slot": fork["slot"],
                                                     "hash": fork["hash"]},
            "tip": scala[-1] if scala else None,
            "announcedEbs": len(announced),
            "ebBodiesHeld": sum(1 for held in stored if held.get("body")),
            "ebClosuresHeld": sum(1 for held in stored if held.get("closureTxs") is not None),
            "certifyingBlocksApplied": sum(1 for c in certifying if c["closureTxs"] is not None),
            "certifying": certifying, "errorLines": len(errors), "warnings": warnings, "ledger": ledger}


def node_traces(lines, kind, translating):
    """The (`at`, `data`) of a reference node's JSON log lines of the trace `kind`, in rc-2026w49's rendering: where
    `translating` (`leios_traces.translates`), an rc-2026w50 line is read into it."""
    wanted = (line for line in lines
              if kind in line or (translating and any(ns in line for ns in leios_traces.NAMESPACES)))
    for at, data in leios_traces.events(wanted, translating):
        if data.get("kind") == kind:
            yield at, data


def refused_requests(lines, ports, translating):
    """The requests of the follower's that a reference node refused, from its JSON log lines: [{at, request, slot,
    ebHash}], with the `offsets` the node lacked for a request of transactions; `request` is the exception's
    constructor, or None with the trace's `error` where the trace names no peer or no point this reads. A refusal of
    another reference node is left out: those connect from the ports they listen on (`ports`), the follower from
    another. rc-2026w50's refusals are read where `translating`."""
    refused = []
    for at, data in node_traces(lines, "LeiosInvalidRequest", translating):
        peer = data.get("peer")
        remote = re.fullmatch(r"\S+ \S+:(\d+)", str(peer.get("connectionId")) if isinstance(peer, dict) else "")
        if remote and int(remote[1]) in set(ports):
            continue
        m = REFUSED_REQUEST.fullmatch(str(data.get("error")))
        if remote is None or m is None:
            refused.append({"at": at, "request": None, "error": json.dumps(data)[:300]})
            continue
        offsets = {} if m[4] is None else {"offsets": json.loads(m[4])}
        refused.append({"at": at, "request": m[1], "slot": int(m[2]), "ebHash": m[3], **offsets})
    return refused


def certified_points(lines, translating):
    """{(ebSlot, ebHash)} of the endorser blocks the certifying blocks a reference node forged certify, from its
    `LeiosBlockCertified` lines, and rc-2026w50's certifying forges where `translating`: those of a block that a fork
    left behind are among them."""
    return {(data.get("ebSlot"), data.get("ebHash"))
            for _, data in node_traces(lines, "LeiosBlockCertified", translating)}


def forged_counts(lines, translating):
    """{ebHash: transactions} of the endorser blocks a reference node forged, from its `LeiosBlockForged` lines, and
    rc-2026w50's forges where `translating`."""
    return {data["hash"]: data["numTxs"] for _, data in node_traces(lines, "LeiosBlockForged", translating)}


def forged_by_follower(events):
    """(`certified_points`, `forged_counts`) of the follower's own forging, from its log."""
    return ({(e.get("ebSlot"), e.get("ebHash")) for e in events if e.get("event") == "leiosBlockCertified"},
            {e["hash"]: e["numTxs"] for e in events if e.get("event") == "leiosBlockForged"})


def offers_at(events, at, one_peer):
    """{(slot, ebHash, part)} the follower was offered on the connection it had at the time `at`, by its log. A
    restart begins anew, and with `one_peer` so does each connection, as such a follower has one at a time; the log
    does not say which peer a connection is to, so with more peers the offers of every connection since the start
    count. The connection is found by its first LeiosNotify line, an announcement, which the follower writes before
    it takes an offer (but for one whose operational certificate's counter is behind, which it only counts); the
    offers are all of that connection's, as the follower writes an offer just after its fetch logic knows it."""
    at = str(at).rstrip("Z")
    run, open_at = 0, None
    offers = {}
    for e in events:
        kind, begun = e.get("event"), str(e.get("at")).rstrip("Z") <= at
        if kind == "started":
            run += 1
            open_at = None if begun else open_at
        elif str(kind).startswith("leiosNotify"):
            session = (run, e.get("connection") if one_peer else None)
            if session not in offers:
                offers[session] = set()
                if begun:
                    open_at = session
            if kind == "leiosNotifyOffer":
                offers[session].add((e.get("slot"), e.get("ebHash"), e.get("part")))
    return offers.get(open_at, set())


def refused_verdict(refused, events, reference, certified=frozenset(), counts=None, one_peer=True):
    """Whether the reference nodes' refusals of the follower's requests ({node: `refused_requests`}) are explained:
    {"problems", "incomplete", "explained"}. `events` is the follower's log, `reference` the chain every reference
    node holds, `certified` the points the nodes' certifying blocks certified, on that chain or not
    (`certified_points`), and `counts` the transactions of the endorser blocks they forged (`forged_counts`), the
    follower's own among both; `one_peer` as `offers_at` takes it. The first of these that holds decides:

    - The request names an offset the endorser block does not have: a problem.
    - The reference chain certifies the endorser block: incomplete, as the nodes keep those and no log says why one
      lacked it.
    - The follower was offered that part on that connection: explained. The node refuses what it offered, for one,
      where its chain has settled past the point and left the endorser block uncertified: it then reads the point in
      its immutable partition, which holds certified ones alone (`readPartition`, ouroboros-consensus d6856cd1
      `Ouroboros/Consensus/Storage/LeiosDB/Impl/SQLite/Read.hs:115-139`). The trace does not say that this is why.
    - Another certifying block certifies it: incomplete. A certifying header the peer rolls forward offers the
      endorser block it certifies too (`recordLeiosCertOffer`, ouroboros-consensus d6856cd1
      `Ouroboros/Consensus/MiniProtocol/LeiosFetch/Kernel.hs:313-357`), and no log says whether this peer had.
    - Any other is a problem."""
    counts = counts or {}
    kept = {(parent["slot"], parent["announces"]) for parent, b in zip(reference, reference[1:]) if b["certifies"]}
    problems, incomplete, explained = [], [], []
    for node, requests in sorted(refused.items()):
        for r in requests:
            if r["request"] is None:
                problems.append(f"node {node} refused a request, and its trace names no peer or no point this reads: "
                                f"{r['error']}")
                continue
            part, point = OFFERED_PART[r["request"]], (r["slot"], r["ebHash"])
            where = f"node {node} refused the {part} of endorser block ({r['slot']}, {r['ebHash'][:16]}) at {r['at']}"
            beyond = [o for o in r.get("offsets", ()) if o >= counts.get(r["ebHash"], o + 1)]
            if beyond:
                problems.append(f"{where}: it has {counts[r['ebHash']]} transactions, none at offsets {beyond}")
            elif point in kept:
                incomplete.append(f"{where}, which a block of the reference chain certifies")
            elif (*point, part) in offers_at(events, r["at"], one_peer):
                explained.append({"node": node, **r})
            elif point in certified:
                incomplete.append(f"{where}, which the follower was not offered on that connection but by a "
                                  f"certifying block off the reference chain, if this peer sent it")
            else:
                problems.append(f"{where}, which the follower was not offered on that connection")
    return {"problems": problems, "incomplete": incomplete, "explained": explained}


def whole_verdict(whole):
    """{"status": "matched" | "differs" | "not compared", "detail"} of a `compare.whole_state` result."""
    if whole is None:
        return {"status": "not compared", "detail": "not asked"}
    if "answers" not in whole:
        return {"status": "not compared",
                "detail": {k: whole.get(k) for k in ("skipped", "error", "kind", "stage", "point") if k in whole}}
    unequal = {label: r for label, r in whole["answers"].items() if not r.get("matched")}
    if not unequal:
        return {"status": "matched", "detail": {"slot": whole.get("slot"), "era": whole.get("era"),
                                                "queries": sorted(whole["answers"])}}
    return {"status": "differs", "detail": {"slot": whole.get("slot"), "era": whole.get("era"),
                                            "queries": {k: v.get("problems") for k, v in unequal.items()}}}


# the end of a snapshot's walk: `MsgReplyNextTx` without a transaction
NO_NEXT_TX = b"\x81\x06"


def next_tx_id(raw):
    """The transaction id (hex) of one raw `MsgReplyNextTx` reply `[6, [era, #6.24(tx)]]`, read from the
    transaction's body whatever its form (`ntclocal.raw_tx_id`). Raises on a reply not so framed: not `[6, item]`,
    an item that is not an era and a byte string in tag 24 (`wrapCBORinCBOR`, ouroboros-consensus ee9649b0
    `Shelley/Ledger/Mempool.hs:331-337`), or bytes after the reply."""
    value, end = ntcquery.decode(raw, 0)
    if end != len(raw) or not (isinstance(value, list) and len(value) == 2 and value[0] == 6):
        raise ValueError("not [6, item]")
    item = value[1]
    if not (isinstance(item, list) and len(item) == 2 and type(item[0]) is int
            and isinstance(item[1], ntcquery.Tagged) and item[1].tag == 24 and isinstance(item[1].value, bytes)):
        raise ValueError("not [era, #6.24(bytes)]")
    return ntclocal.raw_tx_id(item[1].value).hex()


def next_tx_items(replies):
    """({transaction id (hex): [its replies (hex)]}, [malformed replies (hex)]) of the raw `MsgReplyNextTx` replies
    (hex) of a walk (`next_tx_id`). A reply not so framed, or whose transaction has no body to read, is kept as
    malformed. Every reply of an id is kept: a snapshot lists each of its transactions once, as the server moves past
    each one it returns (ouroboros-consensus ee9649b0 `LocalTxMonitor/Server.hs:56-63`)."""
    items, malformed = {}, []
    for r in replies:
        try:
            items.setdefault(next_tx_id(bytes.fromhex(r)), []).append(r)
        except Exception:  # whatever the decoder raises on bytes a node sent: the reply is the evidence
            malformed.append(r)
    return items, malformed


def delivered(result):
    """Whether the reference node holds the transaction of a `monitor_comparison` result: it accepted the
    submission, or its snapshot listed the transaction's id. Read from what the comparison recorded before any later
    step failed."""
    if result.get("referenceSubmission") == "accepted":
        return True
    return "txId" in result and "reference" in result and result["txId"] in next_tx_items(result["reference"])[0]


def monitor_verdict(result):
    """{"status": "matched" | "differs" | "not compared", "detail"} of a `monitor_comparison` result: the `NextTx`
    replies of both nodes for the submitted transaction, byte for byte. A malformed reply of the follower, or its
    listing the transaction more than once, is a difference, kept whatever failed after its walk; a transaction
    neither or only one node listed, a walk not made, a malformed reply of the reference's or its listing the
    transaction more than once, is not compared (CNF-2), and so is a comparison not made (`None`). `blockForm` says
    whether the matched transaction is in its block form, a list of four (`EraLocalTxMonitorTx DijkstraEra`,
    ouroboros-consensus ee9649b0 `Shelley/Eras.hs:312-314`)."""
    if result is None:
        return {"status": "not compared", "detail": "not asked"}
    tx = result.get("txId")
    if "scala" in result:
        scala, malformed = next_tx_items(result["scala"])
        if malformed:
            return {"status": "differs", "detail": {"txId": tx, "malformedScalaReplies": malformed}}
        if len(scala.get(tx, [])) > 1:
            return {"status": "differs", "detail": {"txId": tx, "repeatedByScala": scala[tx]}}
    if "scala" not in result or "reference" not in result:
        return {"status": "not compared",
                "detail": {k: result[k] for k in ("txId", "skipped", "error", "refusals") if k in result}}
    reference, unread = next_tx_items(result["reference"])
    if unread:
        return {"status": "not compared", "detail": {"txId": tx, "malformedReferenceReplies": unread}}
    if len(reference.get(tx, [])) > 1:
        return {"status": "not compared", "detail": {"txId": tx, "repeatedByReference": reference[tx]}}
    missing = [node for node, items in (("scala", scala), ("reference", reference)) if tx not in items]
    if missing:
        return {"status": "not compared", "detail": {"txId": tx, "notListedBy": missing}}
    (ours,), (theirs,) = scala[tx], reference[tx]
    if ours != theirs:
        return {"status": "differs", "detail": {"txId": tx, "scala": ours, "reference": theirs}}
    value, _ = ntcquery.decode(bytes.fromhex(ours)[2:], 0)
    inner = value[1].value
    return {"status": "matched", "detail": {"txId": tx, "era": value[0], "bytes": len(inner),
                                            "blockForm": inner[:1] == b"\x84", "flag": inner[-1:].hex()}}


def walk(session):
    """The raw `MsgReplyNextTx` replies (hex) of the acquired snapshot, up to the empty one."""
    replies = []
    while (raw := session.next_tx()) != NO_NEXT_TX:
        replies.append(raw.hex())
    return replies


def monitor_comparison(name, tx, root, relay="perl", site=SINGLE_FOLLOWER, attempts=30, awaits=5):
    """LocalTxMonitor on both nodes for one Dijkstra transaction `tx` (its bytes in the mempool form). The reference
    node's session acquires its mempool first; `tx` is submitted to the follower (`attempts` sessions at most, while
    the follower has not reached the transaction's inputs or does not answer) and the follower's snapshot walked;
    then `tx` is submitted to the reference node, whose session waits for its mempool to change (`AwaitAcquire`, at
    most `awaits` times: a new block changes it too) until its snapshot lists `tx`, and walks it. The follower relays
    a transaction it holds to the reference node, so the reference's own submission may be refused as a duplicate;
    either way it holds `tx`. Returns {"txId", "scala", "reference", "referenceSubmission"} (the replies in hex),
    or {"skipped"}; a step that fails adds {"error", "refusals"} to what the steps before it recorded, each walk
    recorded once it ends and the reference's answer to the submission as it comes. Never raises."""
    scala_socket = site.directory(root, "scala-sock") / "node.socket"
    if not scala_socket.exists():
        return {"skipped": "the Scala node has no node-to-client socket"}
    txid = ntclocal.raw_tx_id(tx).hex()
    out, refusals = {"txId": txid}, []
    try:
        with ntclocal.Session(ref(name), compare.reference_socket(), MAGIC, deadline=180, relay=relay) as reference:
            reference.acquire_snapshot()
            for _ in range(attempts):
                try:
                    with ntclocal.Session(None, str(scala_socket), MAGIC, host=True, deadline=10) as scala:
                        reason = scala.submit(tx, 7)
                except ntcquery.Deadline:
                    reason = b"no reply"
                if reason is None:
                    break
                refusals.append(reason.hex()[:300])
                time.sleep(2)
            else:
                return out | {"error": "the follower did not take the transaction", "refusals": refusals[-3:]}
            with ntclocal.Session(None, str(scala_socket), MAGIC, host=True, deadline=60) as scala:
                scala.acquire_snapshot()
                out["scala"] = walk(scala)
            submitted = reference.submit(tx, 7)
            out["referenceSubmission"] = "accepted" if submitted is None else submitted.hex()[:300]
            reference_replies = []
            for _ in range(awaits):
                reference.await_snapshot()
                reference_replies = walk(reference)
                if txid in next_tx_items(reference_replies)[0]:
                    break
            out["reference"] = reference_replies
            reference.release_snapshot()
    except Exception as e:
        return out | {"error": repr(e)[:300], "refusals": refusals[-3:]}
    return out


# ---------------------------------------------------------------- the follower's run

def require_classes(args, store_check=True):
    """Refuse a run whose follower could not start, before its cluster does: the classes the follower runs
    (`follower.given_classes`, else the checkout's). With `store_check`, those `store_check` runs at the end too:
    the checkout's and the `tools` program's, its class and the object's beside it."""
    class_sources(given_classes(args))
    if store_check:
        class_sources()
        main = TOOLS_CLASSES / STORE_CHECK.replace(".", "/")
        if not all(main.with_name(main.name + suffix).is_file() for suffix in (".class", "$.class")):
            raise SystemExit(f"no compiled {STORE_CHECK}; run tools/compile in the checkout's Docker build")


# the network's clock starts this long after its genesis is made: time for the nodes and the follower to start
CLOCK_LEAD = 60
# how long after the clock's start a line the follower logged before it may still reach the follower's log
LOG_DELAY = 10


def start(args, voter=None, forges=False, *, trust_node=False):
    """Start the follower; returns its `devnet.py follow` process, which `args.launches` keeps with the launch token
    of its container, so that the run stops and removes that one only. Its output goes to its own log in the run
    directory (`follower.jsonl`), which `follow` writes."""
    token = uuid.uuid4().hex
    command = follower_command(args.name, args.follow_node, args.scala_cpus, voter, forges, trust_node=trust_node,
                               own_classes=not given_classes(args),
                               release=RELEASE_BUILDS.get(running_reference(args.name)[1]))
    process = subprocess.Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                               env={**os.environ, STANDALONE_TOKEN_ENV: token})
    args.launches.append((token, process))
    return process


def genesis_start(root):
    """When the network's clock starts, in seconds of the Unix epoch, from the Shelley genesis of the run."""
    shelley = json.loads((root / "genesis" / "shelley-genesis.json").read_text())
    return calendar.timegm(time.strptime(shelley["systemStart"], "%Y-%m-%dT%H:%M:%SZ"))


def late_start(root, process, kinds, deadline):
    """Why a forging follower started too late to be judged, or None: its `started` line is not from before the
    network's clock, or has not come `LOG_DELAY` past the clock's start. A reference node drops a peer still at genesis
    once its own chain is more than k blocks long, so a follower that starts later can miss slot 3k/f, where the
    forecast from genesis ends, by the time it has connected again. What a follower that was in time does after this
    is the follower's own; so is a failure before it, and the end of the run's time: the run's next check of each
    reports it."""
    start = genesis_start(root)
    late = "the follower was not running when the network's clock started: too late to be judged"
    while True:
        over = time.time() >= start + LOG_DELAY
        events, _ = read_log(SINGLE_FOLLOWER.log(root))
        started = next((e for e in events if e.get("event") == "started"), None)
        if started is not None:
            return None if event_time(started) < start else late
        if problem(root, process, kinds) or time.monotonic() > deadline:
            return None
        if over:
            return late
        time.sleep(0.5)


def problem(root, process, kinds):
    """The first reason the follower already fails, or None: it ended, logged an error line or unparsed output."""
    events, other = read_log(SINGLE_FOLLOWER.log(root))
    errors = failing(events, kinds)
    if errors:
        return f"the follower logged {errors[0].get('event')}: {json.dumps(errors[0])[:600]}"
    if other:
        return f"unparsed follower output: {other[0][:300]}"
    if process.poll() is not None:
        return f"the follower ended with {process.returncode}"
    return None


def catch_up(root, process, kinds, target, seconds, log):
    """Wait until the follower's tip is at block `target` or past it, at most `seconds`; returns the reason it did
    not (None when it did). Never raises."""
    deadline, last, reported = time.monotonic() + seconds, None, 0.0
    while True:
        events, _ = read_log(SINGLE_FOLLOWER.log(root))
        last = tip_block(events)
        if last is not None and last >= target:
            return None
        failed = problem(root, process, kinds)
        if failed:
            return failed
        if time.monotonic() > deadline:
            return f"the follower's tip is block {last}, not block {target}, after {seconds} s"
        if time.monotonic() - reported > 30:
            log({"followerTip": last, "waitingFor": target})
            reported = time.monotonic()
        time.sleep(2)


NEAR_TIP = 1


def near_tip(root, process, kinds, reference_tip, seconds, log):
    """Wait until the follower's tip is at most `NEAR_TIP` blocks behind the reference's (`reference_tip(timeout)`, a
    block number, or None when it does not answer within the seconds left), at most `seconds`: a reference node acquires no state more than `k`
    blocks back, so a follower further behind has no ledger state to compare. Returns the reason the follower failed
    meanwhile, or None. One still behind at the end is logged, not failed: whether its state can be compared is for
    the comparison to say, and one that was not is incomplete (`judge_follower`)."""
    deadline = time.monotonic() + seconds
    reference, last = None, None
    left = max(1.0, seconds)  # a wait with no time left still looks once, for a second at most
    while left > 0:
        reference = reference_tip(left)
        last = tip_block(read_log(SINGLE_FOLLOWER.log(root))[0])
        # after the query, which can take long: a follower that ended meanwhile has failed, however near its tip is
        failed = problem(root, process, kinds)
        if failed:
            return failed
        if reference is not None and last is not None and last >= reference - NEAR_TIP:
            return None
        time.sleep(max(0.0, min(1.0, deadline - time.monotonic())))
        left = deadline - time.monotonic()
    log({"followerBehind": {"tip": last, "referenceTip": reference, "seconds": seconds}})
    return None


def ledger_state(args):
    """The same-point ledger state of the follower and reference node 1, at the follower's tip; never raises."""
    try:
        return compare.whole_state(args.name, "dijkstra", attempts=5, relay="perl", eras=LEIOS_ERAS,
                                   new_epoch_fields=ledgercompare.LEIOS_NEW_EPOCH_STATE_FIELDS)
    except Exception as e:  # a defect of the harness is a result to report, not the end of the run
        return {"error": repr(e)[:600], "kind": "harness"}


# The stages of `ntclocal._submission_closes` before the transaction was written: a probe that ended there made no
# submission, so it compares nothing
UNSENT_STAGES = ("open", "send")


def fee_refusal(reply, fee):
    """Whether the `MsgRejectTx` `reply` (hex) refuses a Dijkstra transaction's fee `fee` as too small:
    `[2, [[7, failures]]]`, Dijkstra's `ApplyTxErr` in the hard-fork wrapper, with a failure
    `[1, [1, [0, [5, [fee, minimum]]]]]`: MEMPOOL's `LedgerFailure`, LEDGER's UTXOW, UTXOW's UTXO and UTXO's
    `FeeTooSmallUTxO`, the mismatch `[supplied, expected]` (`Dijkstra/Rules/Mempool.hs:112-122`, `Ledger.hs:249-261`,
    `Utxow.hs:387-414`, `Utxo.hs:510-542`, cardano-ledger 8261c3ff)."""
    try:
        message = ntcquery.decode_all(bytes.fromhex(reply))
    except (ValueError, ntcquery.Incomplete):
        return False

    def pair(x, tag):
        return isinstance(x, list) and len(x) == 2 and x[0] == tag

    def too_small(failure):
        if not pair(failure, 1) or not pair(failure[1], 1) or not pair(failure[1][1], 0):
            return False
        utxo = failure[1][1][1]
        return pair(utxo, 5) and isinstance(utxo[1], list) and len(utxo[1]) == 2 and utxo[1][0] == fee

    if not pair(message, 2) or not isinstance(message[1], list) or len(message[1]) != 1:
        return False
    era = message[1][0]
    return pair(era, 7) and isinstance(era[1], list) and any(too_small(f) for f in era[1])


def refused_submission(name, root, tx, fee):
    """The answers of reference node 1 and of the follower to one Dijkstra transaction both must refuse (#1597):
    `tx`, the signed transaction's bytes paying the fee `fee`, sent as LocalTxSubmission's `[7, #6.24(tx)]` on a
    connection of its own to each node's socket (`ntclocal.submission_answers`); both must answer `MsgRejectTx` with
    the same bytes, and the reference's reason must be the fee refused as too small (`fee_refusal`), so that another
    refusal both share does not pass. A probe that ended before it wrote the transaction (`UNSENT_STAGES`) is no
    comparison. Returns {"answers", "problems"} or {"error", "kind"[, "answers"]}; never raises."""
    item = enc([7, Tag(24, tx)])

    def reference():
        return ntclocal.Session(ref(name), reference_socket(), MAGIC, deadline=30, relay="perl")

    def scala():
        return ntclocal.Session(None, str(SINGLE_FOLLOWER.directory(root, "scala-sock") / "node.socket"), MAGIC,
                                host=True, deadline=30)

    try:
        answers, problems = ntclocal.submission_answers(reference, scala, {"fee-too-small": item})
    except Exception as e:  # a defect of the harness is a result to report, not the end of the run
        return {"error": repr(e)[:600], "kind": "harness"}
    row = answers["fee-too-small"]
    unsent = sorted(node for node in ("reference", "scala") if row[node].get("stage") in UNSENT_STAGES)
    if unsent:
        return {"error": f"the transaction was not sent to {', '.join(unsent)}", "kind": "unsent",
                "answers": answers}
    reply = row["reference"].get("reply")
    if reply is not None and not fee_refusal(reply, fee):
        problems = problems + [f"the reference's reason is not the fee of {fee} refused as too small: {reply}"]
    return {"answers": answers, "problems": problems}


def submission_verdict(result):
    """{"problems", "incomplete"} of a `refused_submission` result: answers that differ, or a reply that is not
    `MsgRejectTx`, fail; a submission not made, or a harness error, leaves the run incomplete (CNF-2)."""
    if result is None:
        return {"problems": [], "incomplete": ["no refused transaction was submitted to both nodes"]}
    if "error" in result:
        return {"problems": [], "incomplete": [f"the refused submission was not compared: {result['error']}"]}
    return {"problems": result["problems"], "incomplete": []}


# The node-to-client versions `version_queries` asks at: 24, which the Leios build answers from rc-2026w50 (#1810), and
# 23, the latest released one.
QUERY_VERSIONS = (24, 23)


def version_query_set(era, pools):
    """{label: block query} that `version_queries` asks in era `era`: the Leios build's `GetStakePoolState` (40, every
    pool, without and with delegators) and `GetLeiosCommittee` (41), the pool queries `GetStakePoolParams` (17) of
    `pools` (pool key hashes, bytes), `GetPoolState` (19, every pool), `GetPoolDistr2` (36, every pool) and
    `GetStakeDistribution2` (37), and `GetGenesisConfig` (11), plain and inside `GetCBOR` (9), whose form the version
    selects (ouroboros-consensus ee9649b0 `Shelley/Ledger/Query.hs:370-375, 1004-1024`)."""
    block = {
        "GetStakePoolState": [40, [], False],
        "GetStakePoolStateDelegators": [40, [], True],
        "GetLeiosCommittee": [41],
        "GetStakePoolParams": [17, Tag(258, sorted(pools))],
        "GetPoolState": [19, []],
        "GetPoolDistr2": [36, []],
        "GetStakeDistribution2": [37],
        "GetGenesisConfig": [11],
        "GetCBOR(GetGenesisConfig)": [9, [11]],
    }
    return {label: [0, [0, [era, q]]] for label, q in block.items()}


def queries_verdict(result):
    """{"status": "matched" | "differs" | "not compared", "detail"} of a `version_queries` result: every answer of
    every version on both nodes, byte for byte. Any pair compared that differs is a difference, whatever was not
    compared after it; a pass needs every query of `version_query_set` answered at every version of
    `QUERY_VERSIONS`, at one point: the block point the first session acquired (`point`, `compare.point_json`), which
    every version's session must record too. Anything less, an empty comparison, a point missing or not a block
    point, or none (`None`) included, is not compared (CNF-2)."""
    if result is None:
        return {"status": "not compared", "detail": "not asked"}
    versions = result.get("versions") or {}
    unequal = {f"{version}/{label}": {"reference": reference[:400], "scala": scala[:400]}
               for version, run in versions.items() for label, (reference, scala) in run.get("answers", {}).items()
               if reference != scala}
    if unequal:
        return {"status": "differs", "detail": unequal}
    labels = set(version_query_set(0, []))
    missing = {str(v): sorted(labels - set(versions.get(str(v), {}).get("answers", {}))) for v in QUERY_VERSIONS}
    missing = {v: m for v, m in missing.items() if m}
    acquired = result.get("point")
    at = {str(v): versions.get(str(v), {}).get("point") for v in QUERY_VERSIONS}
    one_point = (isinstance(acquired, dict) and set(acquired) == {"slot", "hash"}
                 and all(p == acquired for p in at.values()))
    if missing or not one_point or "error" in result or "skipped" in result:
        return {"status": "not compared",
                "detail": {"missing": missing, "point": acquired, "points": at,
                           **{k: result[k] for k in ("error", "skipped") if k in result}}}
    return {"status": "matched", "detail": {"point": result.get("point"), "era": result.get("era"),
                                            "queries": {v: list(run["answers"]) for v, run in versions.items()}}}


def version_queries(name, root, relay="perl", site=SINGLE_FOLLOWER, attempts=5):
    """The answers of `version_query_set` on the follower and reference node 1 at one point, at each version of
    `QUERY_VERSIONS`, the session of each node forced to that version: the first of the follower's sessions acquires
    its volatile tip, and every other session, the follower's and the reference's, that same point (the reference's
    asked again `attempts` times, 2 s apart, while it has not reached it). The pools are those the reference node
    registers (`GetStakePools`). Each pair of answers is kept as it is completed, and each version records the
    point its follower's session answers `GetChainPoint` with. Returns {"point", "era", "versions": {version:
    {"point", "answers": {label: [reference hex, scala hex]}}}}, with "error" or "skipped" when it stopped short.
    Never raises."""
    scala_socket = site.directory(root, "scala-sock") / "node.socket"
    if not scala_socket.exists():
        return {"skipped": "the Scala node has no node-to-client socket"}
    result, point = {"versions": {}}, None
    try:
        for version in QUERY_VERSIONS:
            run = result["versions"].setdefault(str(version), {"answers": {}})
            with ntcquery.LocalStateQuery(None, str(scala_socket), MAGIC, host=True, version=version,
                                          deadline=60) as scala:
                scala.acquire(point)
                decoded = scala.query_raw([3])
                if point is None:
                    point = ntcquery.chain_point(scala.last_raw)
                    if point is None:
                        return {**result, "error": "the follower's tip is Origin"}
                    result["point"] = compare.point_json(decoded)
                run["point"] = compare.point_json(decoded)
                era = ntcquery.acquired_shelley_era(scala, LEIOS_ERAS)
                result["era"] = era
                for attempt in range(attempts):
                    try:
                        with ntcquery.LocalStateQuery(ref(name), compare.reference_socket(), MAGIC, version=version,
                                                      deadline=60, relay=relay) as reference:
                            reference.acquire(point)
                            registered = reference.query_raw([0, [0, [era, [16]]]])[0]
                            pools = sorted(registered.value if isinstance(registered, ntcquery.Tagged) else registered)
                            for label, q in version_query_set(era, pools).items():
                                answer = compare.ask_raw(reference, q).hex()
                                run["answers"][label] = [answer, compare.ask_raw(scala, q).hex()]
                        break
                    except ntcquery.AcquireRefused as e:
                        if e.failure != "PointNotOnChain" or attempt == attempts - 1:
                            raise
                        time.sleep(2)
    except Exception as e:  # a failure is a result to report: what was compared stays
        result["error"] = repr(e)[:600]
    return result


def containers(args, check=True):
    """The ids of the containers of the followers the run started (`args.launches`), running or not, by the launch
    token of each. A container of the same name that the run did not start is not among them."""
    return [cid for token, _ in args.launches
            for cid in docker("ps", "-aq", "--no-trunc", "--filter", f"label={LABEL}.launch={token}",
                              check=check).stdout.split()]


def stop(args, process):
    """Stop the follower with SIGTERM (`docker stop`), so it ends its log and releases its store; returns the exit
    status of its `follow` process (None if it did not end)."""
    started = containers(args, check=False)
    if started:
        docker("stop", "-t", str(STOP_SECONDS), *started, check=False, timeout=STOP_SECONDS + 60)
    try:
        return process.wait(timeout=60)
    except subprocess.TimeoutExpired:
        return None


def remove(args):
    """The followers the run started, removed: each `follow` process is ended first, so that one still starting makes
    no container afterwards (it defers the signal while docker creates one, which it then removes itself), then the
    containers (they live in the reference container's network namespace)."""
    for _, process in args.launches:
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=60)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
    started = containers(args, check=False)
    if started:
        docker("rm", "-f", *started, check=False)


STORE_CHECK_SECONDS = 600


def store_check(args, root, points, run=subprocess.run):
    """What the stopped follower's endorser-block store holds of each of `points`, an endorser block's (slot, hash)
    with the slot of the block that announced it, by `LeiosStoreCheckMain` run on the run's frozen classes and the
    `tools` classes; ({(slot, hash): {...}}, problems). The helper container's id is written to a file (`docker run
    --cidfile`), and on every exit, a timeout or an interruption too, that container (by its id, or by its name
    before docker wrote one) and the copies of the classes are removed. `run` runs the docker commands
    (`subprocess.run`)."""
    if not points:
        return {}, []
    if not any(TOOLS_CLASSES.rglob("LeiosStoreCheckMain*.class")):
        return {}, [f"no compiled {STORE_CHECK}; run tools/compile in the checkout's Docker build"]
    tools, checks, cidfile = root / "tools-classes", root / "check-classes", root / "leios-store.cid"
    name = f"{args.name}-leios-store"
    try:
        cidfile.unlink(missing_ok=True)
        shutil.rmtree(tools, ignore_errors=True)
        shutil.copytree(TOOLS_CLASSES, tools)
        classpath = freeze_classes(root, None, frozen=checks) + ":/run/tools"
        db = SINGLE_FOLLOWER.directory(root, "db")
        listed = ",".join(f"{slot}:{eb}" for slot, eb in points)
        command = scala_container(args, root, classpath, STORE_CHECK, ["--db", "/db", "--points", listed],
                                  mounts=[*database_mounts(db), f"{tools}:/run/tools:ro"], name=name, cpus=1,
                                  classes=checks)
        try:
            r = run(["docker", command[0], "--cidfile", str(cidfile), *command[1:]], capture_output=True, text=True,
                    timeout=STORE_CHECK_SECONDS)
        except subprocess.TimeoutExpired:
            return {}, [f"{STORE_CHECK} did not end within {STORE_CHECK_SECONDS} s"]
        found, errors = store_lines(r.stdout)
        problems = [f"{STORE_CHECK}: {e[:300]}" for e in errors]
        if r.returncode != 0:
            problems.append(f"{STORE_CHECK} ended with {r.returncode}: {r.stderr.strip()[-600:]}")
        return found, problems
    finally:
        helper = cidfile.read_text().strip() if cidfile.exists() else ""
        run(["docker", "rm", "-f", helper or name], capture_output=True, text=True)
        cidfile.unlink(missing_ok=True)
        shutil.rmtree(tools, ignore_errors=True)
        shutil.rmtree(checks, ignore_errors=True)


def final_log(root):
    events, other, cut = read_final_log(SINGLE_FOLLOWER.log(root))
    return events, other + ([cut] if cut and not cut.startswith("{") else [])
