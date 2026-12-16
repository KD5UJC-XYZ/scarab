# SPDX-License-Identifier: Apache-2.0
"""A reference node's Leios traces in the one rendering the devnet judges read.

rc-2026w49 (cardano-node 2d43d1c5) renders the Leios events of its forger, voter, vote state and fetch client
in cardano-node itself, as `LeiosKernelEvent`s (`Cardano/Node/Tracing/Tracers/LeiosKernel.hs:39-100, 125-200`):
`LeiosBlockForged`, `LeiosBlockAnnounced`, `LeiosBlockCertified`, `LeiosVoted`, `LeiosNotVoted`, `LeiosEbValidated`,
`LeiosCertified`, `LeiosVoteAcquired`, `LeiosBlockAcquired`, `LeiosBlockTxsAcquired`, `LeiosInvalidRequest` and
`LeiosAdaptiveEb`. rc-2026w50 (cardano-node abef1282) has no such layer: each event is traced by ouroboros-consensus
e77b540d's own tracing package under its component's namespace (`Tracers.hs:388-408`), with other kinds and fields.

`events` reads a node's log lines into (`at`, `data`) pairs in rc-2026w49's rendering: an rc-2026w49 line as it is,
an rc-2026w50 one translated from its namespace (`ns`), never from its `kind` alone, as rc-2026w50's kinds are
generic (`Voted`, `Certified`, `Done`). So a judge reads either build's log, and a run kept from either is judged
again alike. rc-2026w50 traces no sample of the adaptive endorsements (cardano-node abef1282 `Tracers.hs:492-493`, a
null tracer), so no `LeiosAdaptiveEb` comes of its log; a judge that needs one reads whether an endorser block was
certifiable from the chain (`certifiable_by_chain`), as the sample decides it.
"""

import json

# rc-2026w50's namespaces of the events translated, as cardano-node abef1282 names them (`Tracers.hs:388-408`, the
# forger's under `Forge.Loop`) and ouroboros-consensus e77b540d's tracing package names their leaves
FORGED_EB = "Forge.Loop.ForgedEndorserBlock"
FORGED_BLOCK = "Forge.Loop.ForgedBlock"
CERTIFYING = "Forge.Loop.Certifying"
VOTED = "Leios.Voting.Voted"
NOT_VOTED = "Leios.Voting.NotVoted"
EB_VALIDATED = "Leios.Voting.EbValidated"
VOTE_ADDED = "Leios.VoteState.VoteAdded"
CERTIFIED = "Leios.VoteState.Certified"
BLOCK_ACQUIRED = "LeiosFetch.Client.BlockAcquired"
TXS_ACQUIRED = "LeiosFetch.Client.BlockTxsAcquired"
UNKNOWN_BLOCK = "LeiosFetch.Server.UnknownBlock"
UNKNOWN_TXS = "LeiosFetch.Server.UnknownTxs"
# each as it stands in a log line, for a reader that passes over the lines that hold none
NAMESPACES = tuple(f'"ns":"{ns}"' for ns in (FORGED_EB, FORGED_BLOCK, CERTIFYING, VOTED, NOT_VOTED, EB_VALIDATED,
                                              VOTE_ADDED, CERTIFIED, BLOCK_ACQUIRED, TXS_ACQUIRED, UNKNOWN_BLOCK,
                                              UNKNOWN_TXS))


def _vote(data):
    """rc-2026w49's `voteObject` (`LeiosKernel.hs:302-307`) of an rc-2026w50 vote's flat fields
    (`LeiosVoteState.hs:156-158`, `LeiosVoting.hs:44-53`): the seat is the voter."""
    return {"rbHash": data.get("rbHash"), "voterId": data.get("seat")}


def _point(data):
    """rc-2026w49's `pointFields` (`ebSlot`, `ebHash`) of rc-2026w50's (`slot`, `ebHash`, `LeiosVoting.hs:126`)."""
    return {"ebSlot": data.get("slot"), "ebHash": data.get("ebHash")}


def translate(ns, data, certifying):
    """The rc-2026w49 renderings of one rc-2026w50 trace (`ns`, `data`), none for a trace rc-2026w49 has no kind for.
    `certifying` maps an endorser block's hash to its slot as the forger's last `Certifying` (`Consensus.hs:1623-1627`)
    gave it: rc-2026w49's `LeiosBlockCertified` names the certified block's point (`LeiosKernel.hs:81-82`), rc-2026w50's
    `TraceForgedBlock` its hash alone (`Consensus.hs:1552-1567`)."""
    if ns == FORGED_EB:
        # `leiosKernelFromForge` (`LeiosKernel.hs:76-80`): the endorser block forged and the ranking block announcing it
        eb = data.get("endorserBlock") if isinstance(data.get("endorserBlock"), dict) else {}
        return [{"kind": "LeiosBlockForged", "slot": data.get("slot"), "hash": eb.get("hash"),
                 "numTxs": eb.get("references"), "ebSize": eb.get("size")},
                {"kind": "LeiosBlockAnnounced", "rbHash": data.get("rankingBlock"), "ebSlot": data.get("slot"),
                 "ebHash": eb.get("hash")}]
    if ns == CERTIFYING:
        certifying[data.get("endorserBlock")] = data.get("slot")
        return []
    if ns == FORGED_BLOCK and "certifiedEndorserBlock" in data:
        eb_hash = data["certifiedEndorserBlock"]
        return [{"kind": "LeiosBlockCertified", "atSlot": data.get("slot"), "ebSlot": certifying.get(eb_hash),
                 "ebHash": eb_hash}]
    if ns == VOTED:
        return [{"kind": "LeiosVoted", **_point(data), "vote": _vote(data)}]
    if ns == NOT_VOTED:
        return [{"kind": "LeiosNotVoted", **_point(data), "reason": data.get("reason")}]
    if ns == EB_VALIDATED:
        return [{"kind": "LeiosEbValidated", **_point(data), "reapplied": data.get("reapplied"),
                 "applied": data.get("validated")}]
    if ns == VOTE_ADDED:
        return [{"kind": "LeiosVoteAcquired", "vote": _vote(data), "weight": data.get("weight"),
                 "tally": data.get("tally")}]
    if ns == CERTIFIED:
        return [{"kind": "LeiosCertified", "ebSlot": data.get("slot"), "rbHash": data.get("rbHash")}]
    if ns in (BLOCK_ACQUIRED, TXS_ACQUIRED):
        age = "bodyAgeSeconds" if ns == BLOCK_ACQUIRED else "closureAgeSeconds"
        kind = "LeiosBlockAcquired" if ns == BLOCK_ACQUIRED else "LeiosBlockTxsAcquired"
        # rc-2026w49 leaves the age out where there is none (`LeiosKernel.hs:152-156`), rc-2026w50 writes null
        return [{"kind": kind, **_point(data), **({age: data["age"]} if data.get("age") is not None else {})}]
    if ns in (UNKNOWN_BLOCK, UNKNOWN_TXS):
        # rc-2026w49 traces the server's exception as its `show` (`LeiosKernel.hs:381`)
        exn = "ExnLeiosUnknownBlockRequested" if ns == UNKNOWN_BLOCK else "ExnLeiosUnknownTxsRequested"
        offsets = f" {json.dumps(data['offsets'], separators=(',', ':'))}" if "offsets" in data else ""
        peer = {"peer": data["peer"]} if "peer" in data else {}
        return [{"kind": "LeiosInvalidRequest",
                 "error": f"{exn} ({data.get('slot')}, {data.get('ebHash')}){offsets}", **peer}]
    return []


def events(lines):
    """(`at`, `data`) of each trace of a reference node's JSON log `lines`, in rc-2026w49's rendering, in the log's
    order; a line that is not a JSON object with an object `data` is skipped."""
    certifying = {}
    for line in lines:
        try:
            trace = json.loads(line)
        except json.JSONDecodeError:
            continue
        data = trace.get("data") if isinstance(trace, dict) else None
        if not isinstance(data, dict):
            continue
        translated = translate(trace.get("ns"), data, certifying)
        if translated:
            for each in translated:
                yield trace.get("at"), each
        else:
            yield trace.get("at"), data


def lines_of(lines):
    """`lines` with each rc-2026w50 trace rewritten as its rc-2026w49 renderings, one JSON line each with `at` and
    `data`: for a judge that reads lines."""
    for at, data in events(lines):
        yield json.dumps({"at": at, "data": data})


def certifiable_by_chain(blocks, gap):
    """{(ebSlot, ebHash)} of the endorser blocks that `blocks` (described blocks in chain order: `slot`, and
    `announces`, the hash of the endorser block a block announces) let the next block certify: those whose announcing
    block's successor comes `gap` slots or more after it, `certification_gap`. That is the sample of the adaptive
    endorsements' `aebCertifiable` (ouroboros-consensus e77b540d `Leios/AdaptiveEndorsements.hs:180-187`), which asks
    header validation's `leiosAnnouncementToCertify` (`Protocol/PolyPraos.hs:901-934`): the successor's slot at least
    `minCertificationSlot` (`Leios/Types.hs`), the announcing slot plus `3 announcement + vote + diffusion` rounded up
    to whole slots."""
    return {(b["slot"], b["announces"]) for b, nxt in zip(blocks, blocks[1:])
            if b.get("announces") and nxt["slot"] >= b["slot"] + gap}
