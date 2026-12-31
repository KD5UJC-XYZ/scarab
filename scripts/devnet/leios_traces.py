# SPDX-License-Identifier: Apache-2.0
"""A reference node's Leios traces in the one rendering the devnet judges read.

rc-2026w49 (cardano-node 2d43d1c5) renders the Leios events of its forger, voter, vote state and fetch client
in cardano-node itself, as `LeiosKernelEvent`s (`Cardano/Node/Tracing/Tracers/LeiosKernel.hs:39-100, 125-200`):
`LeiosBlockForged`, `LeiosBlockAnnounced`, `LeiosBlockCertified`, `LeiosVoted`, `LeiosNotVoted`, `LeiosEbValidated`,
`LeiosCertified`, `LeiosVoteAcquired`, `LeiosBlockAcquired`, `LeiosBlockTxsAcquired`, `LeiosInvalidRequest` and
`LeiosAdaptiveEb`. rc-2026w50 (cardano-node abef1282) has no such layer: each event is traced by ouroboros-consensus
e77b540d's own tracing package under its component's namespace (`Tracers.hs:388-408`), with other kinds and fields.

`events` reads a node's log lines into (`at`, `data`) pairs in rc-2026w49's rendering: an rc-2026w50 line translated
from its namespace (`ns`), never from its `kind` alone, as rc-2026w50's kinds are generic (`Voted`, `Certified`,
`Done`). Whether to translate is the node's revision's (`translates`), never the log's: an rc-2026w49 node already
traces several of these namespaces beside its own renderings (its forger's `Forge.Loop.ForgedEndorserBlock`,
cardano-node 2d43d1c5 `Tracers.hs:435-441`), so its log is read as it is. So a judge reads either build's log, and
a run kept from either is judged again alike. rc-2026w50 traces no sample of the adaptive endorsements
(cardano-node abef1282 `Tracers.hs:492-493`, a null tracer), so no `LeiosAdaptiveEb` comes of its log; a judge that
needs one reads whether an endorser block was certifiable from the chain (`certifiable_by_chain`), by the rules the
sample applies. rc-2026w51 (cardano-node 644be620 `Tracers.hs:395-399, 496-497`) traces the samples again, under
their component's namespace.
"""

import json

# rc-2026w50's namespaces of the events translated, as cardano-node abef1282 names them (`Tracers.hs:388-408`, the
# forger's under `Forge.Loop`) and ouroboros-consensus e77b540d's tracing package names their leaves
FORGED_EB = "Forge.Loop.ForgedEndorserBlock"
FORGED_BLOCK = "Forge.Loop.ForgedBlock"
CERTIFYING = "Forge.Loop.Certifying"
CUT_SHORT = "Forge.Loop.EndorserBlockCutShort"
VOTED = "Leios.Voting.Voted"
NOT_VOTED = "Leios.Voting.NotVoted"
EB_VALIDATED = "Leios.Voting.EbValidated"
VOTE_ADDED = "Leios.VoteState.VoteAdded"
CERTIFIED = "Leios.VoteState.Certified"
BLOCK_ACQUIRED = "LeiosFetch.Client.BlockAcquired"
TXS_ACQUIRED = "LeiosFetch.Client.BlockTxsAcquired"
UNKNOWN_BLOCK = "LeiosFetch.Server.UnknownBlock"
UNKNOWN_TXS = "LeiosFetch.Server.UnknownTxs"
# rc-2026w51's, its leaf named by ouroboros-consensus ee9649b0 `Ouroboros/Consensus/Tracing/LeiosAdaptiveEndorsements.hs`
ADAPTIVE_SAMPLE = "Leios.AdaptiveEndorsements.Sample"
# each as it stands in a log line, for a reader that passes over the lines that hold none
NAMESPACES = tuple(f'"ns":"{ns}"' for ns in (FORGED_EB, FORGED_BLOCK, CERTIFYING, CUT_SHORT, VOTED, NOT_VOTED,
                                              EB_VALIDATED, VOTE_ADDED, CERTIFIED, BLOCK_ACQUIRED, TXS_ACQUIRED,
                                              UNKNOWN_BLOCK, UNKNOWN_TXS, ADAPTIVE_SAMPLE))

# Whether the reference node of a revision traces its Leios events only under rc-2026w50's namespaces, so that its
# log is translated: rc-2026w49 and the releases before it render them as `LeiosKernelEvent`s
TRANSLATED = {
    "b004fe0c50913dcdaa827a98e68a43d0ccce152a": False,
    "b9c1dbea7dd2affa4fe06403720c09ffcdcc2c13": False,
    "8a33f46f1a21b82190ddd90c566f47f668e03faf": False,
    "2570ee812fa2b9b604d09c09d0b75f2257ea2ae8": False,
    "78843ec2cf0b43fd323387224c60df66acc636c5": False,
    "2d43d1c55d653dcdea665f638d24bc5a5349391a": False,
    "abef1282d116c90edf22b16b859412eb19dc345d": True,
    "644be6202a64dda12d2d622b90a712af0aeccc6d": True,
    # cardano-node 12.0.0: the same namespaces (`Tracers.hs:386-406`), their leaves of ouroboros-consensus ea09ca5b
    "d9ee5c7aae585c611c1f16111da100955451b998": True,
    # cardano-node 12.0.1: 12.0.0's sources
    "3d11801b2dbec354dfcd66943981f553a6b0093b": True,
}


# The reference node revision each Leios devnet image reports, by its digest: for a run's summary written before it
# recorded `nodeRevision`, whose `image` names the digest (`docs/leios.md`, section 12, where each image's
# `--version` is recorded)
IMAGE_REVISIONS = {
    "sha256:70439665b4b93c58ecaa8f73c8919ac7b358f938dd262b6644cd515270773fca":
        "b004fe0c50913dcdaa827a98e68a43d0ccce152a",
    "sha256:9f10c52796370fc5a0aaceb81d7ffe492d9ac371970c8ea33ecfba1bae2c16cd":
        "b9c1dbea7dd2affa4fe06403720c09ffcdcc2c13",
    "sha256:eb2296ddbfad5a59ab7dff9c288bfc88ef2c6021b93e119dba181ee0eb32ff3f":
        "78843ec2cf0b43fd323387224c60df66acc636c5",
    "sha256:40f490ff4620b437f104ec26690720bcb636883ffcbcb1a305e6e3ceb90f1be4":
        "2d43d1c55d653dcdea665f638d24bc5a5349391a",
    "sha256:509b2798ee7235889c18361d95560524cf43933ff084671cd5b6dc3633932d38":
        "abef1282d116c90edf22b16b859412eb19dc345d",
    "sha256:2123455446621cab3b2f2bbfc73b4234c8915f3a8c236643565a0d71d1f59df5":
        "644be6202a64dda12d2d622b90a712af0aeccc6d",
}


def summary_revision(summary):
    """The reference node revision of a run's summary: its `nodeRevision`, or else the revision of the image digest
    its `image` names (`IMAGE_REVISIONS`); None where it records neither, or an image of no known digest."""
    if not isinstance(summary, dict):
        return None
    if "nodeRevision" in summary:
        return summary["nodeRevision"]
    image = summary.get("image")
    _, at, digest = image.partition("@") if isinstance(image, str) else ("", "", "")
    return IMAGE_REVISIONS.get(digest) if at else None


def translates(revision):
    """Whether a log of the reference node of `revision` is translated (`TRANSLATED`); an unknown revision is no
    verdict."""
    if not isinstance(revision, str) or revision not in TRANSLATED:
        raise SystemExit(f"INCOMPLETE: unknown Leios trace rendering of reference node revision {revision!r}")
    return TRANSLATED[revision]


def _vote(data):
    """rc-2026w49's `voteObject` (`LeiosKernel.hs:302-307`) of an rc-2026w50 vote's flat fields
    (`LeiosVoteState.hs:156-158`, `LeiosVoting.hs:44-53`): the seat is the voter."""
    return {"rbHash": data.get("rbHash"), "voterId": data.get("seat")}


def _point(data):
    """rc-2026w49's `pointFields` (`ebSlot`, `ebHash`) of rc-2026w50's (`slot`, `ebHash`, `LeiosVoting.hs:126`)."""
    return {"ebSlot": data.get("slot"), "ebHash": data.get("ebHash")}


def translate(ns, data, certifying):
    """The rc-2026w49 renderings of one rc-2026w50 trace (`ns`, `data`), none for a trace rc-2026w49 has no kind for.
    `certifying` maps an endorser block's hash to its slot as the forger's last `Certifying` or `EndorserBlockCutShort`
    gave it (`Consensus.hs:1617-1627`; both prepare a block that certifies it, `NodeKernel/Forge.hs:659-674`):
    rc-2026w49's `LeiosBlockCertified` names the certified block's point (`LeiosKernel.hs:81-82`), rc-2026w50's
    `TraceForgedBlock` its hash alone (`Consensus.hs:1552-1567`). The certifying `TraceForgedBlock` is kept beside its
    rendering, as a forged block of its own."""
    if ns == FORGED_EB:
        # `leiosKernelFromForge` (`LeiosKernel.hs:76-80`): the endorser block forged and the ranking block announcing it
        eb = data.get("endorserBlock") if isinstance(data.get("endorserBlock"), dict) else {}
        return [{"kind": "LeiosBlockForged", "slot": data.get("slot"), "hash": eb.get("hash"),
                 "numTxs": eb.get("references"), "ebSize": eb.get("size")},
                {"kind": "LeiosBlockAnnounced", "rbHash": data.get("rankingBlock"), "ebSlot": data.get("slot"),
                 "ebHash": eb.get("hash")}]
    if ns in (CERTIFYING, CUT_SHORT):
        certifying[data.get("endorserBlock")] = data.get("slot")
        return []
    if ns == FORGED_BLOCK and "certifiedEndorserBlock" in data:
        eb_hash = data["certifiedEndorserBlock"]
        return [data, {"kind": "LeiosBlockCertified", "atSlot": data.get("slot"), "ebSlot": certifying.get(eb_hash),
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
    if ns == ADAPTIVE_SAMPLE:
        # a sample misses its quorum where the block was certifiable and had none (`LeiosAdaptiveEndorsements.hs:22-32`
        # at ee9649b0 traces the two apart)
        return [{"kind": "LeiosAdaptiveEb", **_point(data), "certifiable": data.get("certifiable"),
                 "missedQuorum": data.get("certifiable") is True and data.get("quorumReached") is False,
                 "ebCapacityScale": data.get("capacityScale")}]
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


def events(lines, translating):
    """(`at`, `data`) of each trace of a reference node's JSON log `lines`, in the log's order: in rc-2026w49's
    rendering where `translating` (`translates`), each as it is otherwise; a line that is not a JSON object with an
    object `data` is skipped."""
    certifying = {}
    for line in lines:
        try:
            trace = json.loads(line)
        except json.JSONDecodeError:
            continue
        data = trace.get("data") if isinstance(trace, dict) else None
        if not isinstance(data, dict):
            continue
        translated = translate(trace.get("ns"), data, certifying) if translating else []
        if translated:
            for each in translated:
                yield trace.get("at"), each
        else:
            yield trace.get("at"), data


def certifiable_by_chain(blocks, gap, epoch_length):
    """{(ebSlot, ebHash)} of the endorser blocks that `blocks` (described blocks in chain order: `slot`, and
    `announces`, the hash of the endorser block a block announces) let the next block certify: those whose announcing
    block's successor comes `gap` slots or more after it, `certification_gap`, in the same epoch of `epoch_length`
    slots (a tick into the next epoch marks an announcement `AnnouncedInPreviousEpoch`, ouroboros-consensus e77b540d
    `Protocol/PolyPraos.hs:614-634`). That is the sample of the adaptive
    endorsements' `aebCertifiable` (ouroboros-consensus e77b540d `Leios/AdaptiveEndorsements.hs:180-187`), which asks
    header validation's `leiosAnnouncementToCertify` (`Protocol/PolyPraos.hs:901-934`): the successor's slot at least
    `minCertificationSlot` (`Leios/Types.hs`), the announcing slot plus `3 announcement + vote + diffusion` rounded up
    to whole slots."""
    return {(b["slot"], b["announces"]) for b, nxt in zip(blocks, blocks[1:])
            if b.get("announces") and nxt["slot"] >= b["slot"] + gap
            and nxt["slot"] // epoch_length == b["slot"] // epoch_length}
