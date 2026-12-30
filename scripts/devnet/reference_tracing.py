# SPDX-License-Identifier: Apache-2.0
"""The trace options of the Haskell pools in the pool scenarios, and what the harness reads from their logs.

`cardano-testnet create-env` writes `"TraceOptions": {}`, so a node runs its built-in defaults
(`defaultCardanoConfig`, cardano-node 11.1.3 `cardano-node/src/Cardano/Node/Tracing/DefaultTraceConfig.hs`). Those
silence `ChainDB.AddBlockEvent.AddBlockValidation`, and with it `InvalidBlock`: a pool that refuses a block traces
nothing visible when the block was the tip of the peer's chain, as the ChainSync client's invalid-block rejector
skips a peer's tip under diffusion pipelining and the BlockFetch punishment spares the first invalid tentative block
(ouroboros-consensus 82ecba32, `MiniProtocol/ChainSync/Client.hs` `invalidBlockRejector`,
`Storage/ChainDB/API/Types/InvalidBlockPunishment.hs` `mkForDiffusionPipelining`). A non-empty `TraceOptions` in the
file replaces the defaults instead of adding to them (trace-dispatcher 2.13 `ConfigurationParser.hs`,
`mergeWithDefault`), so the pools get the whole default set again and one entry more, `InvalidBlock` at the severity
its parent `ChainDB` has. With the defaults written out, `cardano-node trace-documentation` of 11.1.3 gives the same
document as for the empty options (the effective options it prints are these, key for key); with the entry added,
only `InvalidBlock`'s filter changes. Options are looked up per kind, the most specific namespace first
(`Configuration.hs` `getOption`), which `effective` follows."""
import datetime
import json
import re

from .refusaltext import split_top

REFERENCE_VERSION = "11.1.3"

SILENCE = {"severity": "Silence"}

# `defaultCardanoConfig` of cardano-node 11.1.3 in the configuration file's form ("" is the namespace root).
DEFAULT_TRACE_OPTIONS = {
    "": {"severity": "Notice", "detail": "DNormal", "backends": ["Stdout MachineFormat", "EKGBackend"]},
    "BlockFetch.Decision": SILENCE,
    "ChainDB": {"severity": "Info"},
    "ChainDB.AddBlockEvent.AddBlockValidation": SILENCE,
    "ChainSync.Client": {"severity": "Warning"},
    "Net.ConnectionManager.Remote": {"severity": "Info"},
    "Startup.DiffusionInit": {"severity": "Info"},
    "Net.ErrorPolicy": {"severity": "Info"},
    "Forge.Loop": {"severity": "Info"},
    "Forge.StateInfo": {"severity": "Info"},
    "Net.InboundGovernor.Remote": {"severity": "Info"},
    "Mempool": {"severity": "Info"},
    "Net.Mux.Remote": {"severity": "Info"},
    "Net.InboundGovernor": {"severity": "Warning"},
    "Net.PeerSelection": SILENCE,
    "LedgerMetrics": SILENCE,
    "Resources": SILENCE,
    "ChainDB.AddBlockEvent.AddedBlockToQueue": {"maxFrequency": 2.0},
    "ChainDB.AddBlockEvent.AddedBlockToVolatileDB": {"maxFrequency": 2.0},
    "ChainDB.AddBlockEvent.AddBlockValidation.ValidCandidate": {"maxFrequency": 2.0},
    "ChainDB.CopyToImmutableDBEvent.CopiedBlockToImmutableDB": {"maxFrequency": 2.0},
    "BlockFetch.Client.CompletedBlockFetch": {"maxFrequency": 2.0},
}

INVALID_BLOCK = "ChainDB.AddBlockEvent.AddBlockValidation.InvalidBlock"
POOL_TRACE_OPTIONS = {**DEFAULT_TRACE_OPTIONS, INVALID_BLOCK: {"severity": "Info"}}

# The options the benchmarking workbench runs a node with (cardano-node 2d43d1c5
# `nix/workbench/service/tracing.nix`): what the log of a node under evaluation holds, so what a comparison of
# Scarab's log with a Haskell node's needs both to write (`observability.py`). Nothing is rate limited in it.
WORKBENCH_TRACE_OPTIONS = {
    "": {"severity": "Notice", "backends": ["Stdout MachineFormat", "EKGBackend"]},
    **{namespace: {"severity": "Debug"} for namespace in (
        "BlockFetch.Client", "BlockFetch.Server", "ChainDB", "ChainSync.Client", "ChainSync.ServerHeader", "Forge.Loop",
        "Forge.StateInfo", "Mempool", "Net.AcceptPolicy", "Net.ConnectionManager.Local",
        "Net.ConnectionManager.Remote", "Net.ErrorPolicy", "Net.Handshake.Local", "Net.Handshake.Remote",
        "Net.InboundGovernor.Local", "Net.InboundGovernor.Remote", "Net.InboundGovernor.Transition",
        "Net.PeerSelection.Actions", "Net.PeerSelection.Selection", "Net.Peers.Ledger", "Net.Peers.LocalRoot",
        "Net.Peers.PublicRoot", "Net.Server.Local", "Net.Server.Remote", "Resources", "Startup.DiffusionInit",
        "TxSubmission.TxInbound")},
    **{namespace: {"severity": "Info"} for namespace in (
        "Consensus.GSM", "LedgerMetrics", "Net.InboundGovernor.Local.RemoteState", "Version.NodeVersion")},
    **{namespace: {"severity": "Notice"} for namespace in (
        "BlockFetch.Decision", "BlockFetch.Remote", "BlockFetch.Remote.Serialised", "BlockchainTime",
        "ChainDB.ReplayBlock.LedgerReplay", "ChainSync.Local", "ChainSync.Remote", "ChainSync.Remote.Serialised",
        "ChainSync.ServerBlock", "Net", "Net.DNSResolver", "Net.Mux.Local", "Net.Mux.Remote",
        "Net.PeerSelection.Initiator", "Net.PeerSelection.Responder", "NodeState", "Shutdown", "Startup",
        "StateQueryServer", "TxSubmission.Local", "TxSubmission.LocalServer", "TxSubmission.MonitorClient",
        "TxSubmission.Remote", "TxSubmission.TxOutbound")},
    "Net.PeerSelection.Counters": {"severity": "Debug", "detail": "DMinimal"},
    **{namespace: SILENCE for namespace in (
        "ChainDB.LedgerEvent.Flavor.V1", "ChainDB.LedgerEvent.Flavor.V2", "ChainDB.PerasCertDbEvent",
        "ChainDB.LedgerEvent.Forker", "Mempool.AttemptAdd", "Mempool.LedgerFound", "Mempool.LedgerNotFound",
        "Mempool.Synced", "Mempool.SyncNotNeeded")},
}

# The traces the harness reads from a pool's log, with the severity 11.1.3 gives each (its `trace-documentation`):
# the refusals of a block, and the chain changes that name a block the pool adopted.
READ = {
    INVALID_BLOCK: "Notice",
    "ChainDB.AddBlockEvent.IgnoreInvalidBlock": "Info",
    "ChainSync.Client.Exception": "Warning",
    "Forge.Loop.ForgedInvalidBlock": "Error",
    "ChainDB.AddBlockEvent.AddedToCurrentChain": "Notice",
    "ChainDB.AddBlockEvent.SwitchedToAFork": "Notice",
}
TIP_CHANGES = ("ChainDB.AddBlockEvent.AddedToCurrentChain", "ChainDB.AddBlockEvent.SwitchedToAFork")

SEVERITIES = ("Debug", "Info", "Notice", "Warning", "Error", "Critical", "Alert", "Emergency")

# The refusals of a block that name it in a field: `ChainDB`'s validation traces give the block's `RealPoint` as
# `block` = {"kind": "Point", "slot", "hash"} (cardano-node 11.1.3 `Cardano/Node/Tracing/Formatting.hs` 60-65,
# `Tracers/ChainDB.hs` `InvalidBlock`, `IgnoreInvalidBlock`); a pool's own forged invalid block names none of ours.
BLOCK_REFUSALS = (INVALID_BLOCK, "ChainDB.AddBlockEvent.IgnoreInvalidBlock",
                  "ChainDB.InitChainSelEvent.Validation.InvalidBlock")
FORGED_INVALID = "Forge.Loop.ForgedInvalidBlock"

# A ChainSync client that ends a session because of what the peer sent traces the exception's `show` as `exception`
# (cardano-node 11.1.3 `Tracers/Consensus.hs`, `TraceException`). Of `ChainSyncClientException` (ouroboros-consensus
# 82ecba32 `MiniProtocol/ChainSync/Client.hs`), three blame a block, each at an argument of its own: `HeaderError`
# the point of the header that failed validation (its first argument, before the error, our tip and theirs),
# `InvalidBlock` the hash of the invalid block (its second; the first is the point that triggered the check), and
# `InFutureHeaderExceedsClockSkew` the `arrivedPoint` of the header that arrived too early. Every one of them ends a
# session with the Scala node for something it sent, and so fails the run, blamed or not.
CLIENT_EXCEPTION = "ChainSync.Client.Exception"
BLAMED_ARGUMENT = {"HeaderError": 1, "InvalidBlock": 2}
CLOCK_SKEW = "InFutureHeaderExceedsClockSkew"

# Other lines that name an invalid block, by name only: the BlockFetch punishment `PeerSentAnInvalidBlockException`
# in a connection's exit.
INVALID_MARK = "InvalidBlock"

# The trace dispatcher's own traces, which echo the configuration (`Reflection.TracerInfoConfig` prints the trace
# options, `InvalidBlock`'s entry among them) and never report a block.
OWN_TRACES = "Reflection."

HASH = re.compile(r"(?<![0-9a-f])[0-9a-f]{64}(?![0-9a-f])")

# A connection's start and end as a pool traces them at the default options: the handshake's success, and the
# connection handler's error, which it traces only once `Mx.run` has thrown (ouroboros-network 1.2.0.0
# `ConnectionHandler.hs`, `classifyExceptions` around `Mx.run`), when the mux's job pool has cancelled and joined every
# mini-protocol thread of the connection (network-mux 0.11.0.0 `Control/Concurrent/JobPool.hs`, `withJobPool`: a
# `bracket` whose `close` runs `uninterruptibleCancel` on every job). After it no ChainSync client of the connection
# validates a header. The mux's own `Dead` comes before the threads are cancelled (`Mux.hs`, the demuxer's
# `BearerClosed`), so it marks only a connection that ended before the forging cutoff.
HANDSHAKE = "Net.ConnectionManager.Remote.ConnectionHandler.HandshakeSuccess"
HANDLER_ERROR = "Net.ConnectionManager.Remote.ConnectionHandler.Error"
MUX_STATE = "Net.Mux.Remote.State"


def effective(options, namespace, kind):
    """The value of option `kind` (`severity`, `detail`, `backends`, `maxFrequency`) for `namespace` under `options`,
    from the most specific namespace that sets it, or None."""
    parts = namespace.split(".") if namespace else []
    for n in range(len(parts), -1, -1):
        value = options.get(".".join(parts[:n]), {}).get(kind)
        if value is not None:
            return value
    return None


def emitted(options, namespace, severity):
    """Whether a trace of `severity` at `namespace` passes the severity filter of `options`."""
    floor = effective(options, namespace, "severity")
    return floor is not None and floor != "Silence" and SEVERITIES.index(severity) >= SEVERITIES.index(floor)


def pool_configuration(config, options=None):
    """`config` (create-env's configuration, parsed) with the pool scenarios' trace options, or with `options`. A
    configuration that already sets trace options is refused: what it would replace is not known here."""
    if config.get("TraceOptions"):
        raise ValueError(f"the reference configuration already sets TraceOptions: {sorted(config['TraceOptions'])}")
    return {**config, "TraceOptions": options or POOL_TRACE_OPTIONS}


TX_INBOUND = "TxSubmission.TxInbound"


def with_tx_submission_logic(config, logic):
    """`config` (create-env's configuration, parsed) with `TxSubmissionLogicVersion` set to `logic` ("V1" or "V2"),
    read by cardano-node 11.1.3 (`PartialNodeConfiguration`), and the inbound side's traces at `Debug`, among them
    `TraceTxSubmissionCollected` with the number of bodies each reply carried (ouroboros-network c45735a5
    `tracing/Ouroboros/Network/Tracing/TxSubmission/Inbound.hs` 19-23). The node's default options are written out,
    as a non-empty `TraceOptions` replaces them; a configuration that already sets trace options is refused."""
    if config.get("TraceOptions"):
        raise ValueError(f"the reference configuration already sets TraceOptions: {sorted(config['TraceOptions'])}")
    return {**config, "TxSubmissionLogicVersion": f"TxSubmissionLogic{logic}",
            "TraceOptions": {**DEFAULT_TRACE_OPTIONS, TX_INBOUND: {"severity": "Debug"}}}


def single_hash(text):
    """The one block hash in `text`, or None when it holds none or more than one."""
    found = set(HASH.findall(text))
    return found.pop() if len(found) == 1 else None


def blamed_by_exception(exception):
    """The hash of the block a ChainSync client exception (its `show`) blames, read from the argument that holds it
    (`BLAMED_ARGUMENT`, `CLOCK_SKEW`), or None for an exception that blames none or whose argument cannot be read."""
    parts = split_top(exception.strip(), " ")
    constructor = parts[0]
    if constructor in BLAMED_ARGUMENT and len(parts) > BLAMED_ARGUMENT[constructor]:
        return single_hash(parts[BLAMED_ARGUMENT[constructor]])
    if constructor == CLOCK_SKEW and len(parts) > 1:
        at = parts[1].find("arrivedPoint = ")
        return None if at < 0 else single_hash(split_top(parts[1][at:], ",")[0])
    return None


def refusal(ns, data, line):
    """(refuses, blamed hash or None) of one trace: whether it is a pool's refusal of something a peer sent, or of a
    block it forged, and the block it blames, from the field that names it."""
    if ns in BLOCK_REFUSALS:
        block = data.get("block") if isinstance(data, dict) else None
        hash_ = block.get("hash") if isinstance(block, dict) else None
        return True, hash_ if isinstance(hash_, str) and HASH.fullmatch(hash_) else None
    if ns == CLIENT_EXCEPTION:
        exception = data.get("exception") if isinstance(data, dict) else None
        return True, blamed_by_exception(exception) if isinstance(exception, str) else None
    return ns == FORGED_INVALID or INVALID_MARK in line, None


def connection_id(data):
    """(local, remote) of a connection-manager trace's `connectionId` or a mux trace's `bearer`, as "host:port"."""
    cid = data.get("connectionId")
    if isinstance(cid, dict) and isinstance(cid.get("localAddress"), dict) and isinstance(cid.get("remoteAddress"), dict):
        local, remote = cid["localAddress"], cid["remoteAddress"]
        return f"{local.get('address')}:{local.get('port')}", f"{remote.get('address')}:{remote.get('port')}"
    bearer = data.get("bearer")
    parts = bearer.get("connectionId", "").split() if isinstance(bearer, dict) else []
    return tuple(parts) if len(parts) == 2 else None


def instant(stamp):
    return datetime.datetime.fromisoformat(stamp.replace("Z", "+00:00")).timestamp()


def scala_sessions(lines, haskell_ports, cutoff):
    """(the connections with the Scala node a pool's log still shows open, how many it shows). A connection with the
    Scala node is one whose remote port is not a Haskell pool's listening port (`haskell_ports`): the pool's own to the
    Scala node's listener, and the Scala node's to the pool. It is open from its `HANDSHAKE` until its `HANDLER_ERROR`,
    or until a mux `Dead` traced before `cutoff` (an ISO time), which ends one that closed before the cutoff."""
    pools = {str(p) for p in haskell_ports}
    edge = instant(cutoff)
    state = {}
    for line in lines:
        if HANDSHAKE not in line and HANDLER_ERROR not in line and MUX_STATE not in line:
            continue
        try:
            entry = json.loads(line)
        except ValueError:
            continue
        data = entry.get("data") if isinstance(entry, dict) else None
        cid = connection_id(data) if isinstance(data, dict) else None
        if cid is None or cid[1].rsplit(":", 1)[-1] in pools:
            continue
        ns = entry.get("ns")
        if ns == HANDSHAKE:
            state[cid] = "open"
        elif ns == HANDLER_ERROR:
            state[cid] = "closed"
        elif ns == MUX_STATE and isinstance(data.get("event"), dict) and data["event"].get("state") == "Dead" \
                and state.get(cid) == "open" and instant(entry.get("at", cutoff)) < edge:
            state[cid] = "closed"
    return sorted(" ".join(c) for c, s in state.items() if s == "open"), len(state)


def log_view(lines):
    """What the harness reads from a pool's log (its lines): its refusals (`refusal`: the first five lines, the hashes
    of the blocks they blame, and how many blame none they can be read for), the hashes its chain changes named as
    its new tip, and how many lines each read namespace logged. Only traces count (a JSON line with a namespace), not
    the node's start-up text, and not the trace dispatcher's own traces (`OWN_TRACES`)."""
    invalid, refused, unattributed, tips, counts = [], set(), 0, set(), {}
    for line in lines:
        if INVALID_MARK not in line and CLIENT_EXCEPTION not in line and not any(ns in line for ns in TIP_CHANGES):
            continue
        try:
            entry = json.loads(line)
        except ValueError:
            continue
        ns = entry.get("ns") if isinstance(entry, dict) else None
        if not isinstance(ns, str) or ns.startswith(OWN_TRACES):
            continue
        data = entry.get("data", {})
        if ns in READ:
            counts[ns] = counts.get(ns, 0) + 1
        refuses, blamed = refusal(ns, data, line)
        if refuses:
            if len(invalid) < 5:
                invalid.append(line.strip()[:600])
            if blamed is None:
                unattributed += 1
            else:
                refused.add(blamed)
        elif ns in TIP_CHANGES and isinstance(data, dict) and isinstance(data.get("newtip"), str):
            tips.update(HASH.findall(data["newtip"].split("@")[0]))
    return {"invalid": invalid, "refused": refused, "unattributed": unattributed, "tips": tips, "counts": counts}
