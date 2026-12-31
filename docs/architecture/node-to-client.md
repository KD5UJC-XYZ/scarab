<!-- SPDX-License-Identifier: Apache-2.0 -->
# Node-to-client

Part of [Architecture](../architecture.md).

## Node-to-client (`--local-socket`)

One Unix socket serves four node-to-client mini-protocols: LocalTxSubmission and LocalStateQuery (what
`cardano-cli` uses), LocalTxMonitor (`cardano-cli query tx-mempool`, wallets) and ChainSync of whole blocks
(db-sync, Ogmios and the followers of `cardano-cli`).

**Rejections** (`ntc/ConwayFailureCbor.scala`, `ntc/LedgerFailureCbor.scala`). Conway's pool refuses
a transaction in the era's types (`Rejection.ConwayRefused`, the non-empty list of
`ConwayLedgerPredFailure`), and `ConwayFailureCbor` writes it constructor by constructor as the
ledger's `EncCBOR` instances do (constructor tag first, a `Mismatch` as two fields in line, reversed
where the ledger swaps them, sets under tag 258, `StrictMaybe` as an empty or one-element list). From
Shelley to Babbage the pool's rules refuse with the era's own typed failures (`EarlierPoolLedger`, the era's LEDGER),
which `LedgerFailureCbor.applyTxError` writes as each earlier era's own instances do. `LocalSubmission.reasonItem` wraps the failures as the hard-fork
combinator's `ApplyTxErr` of the pool's era: `[[6, [failure, ...]]]` in Conway, the era's own instances
before it (a failure that has no encoding there has no reply, `LedgerFailureCbor.NoReferenceEncoding`); a transaction of another
era that does not reach the pool's gets the era mismatch `[[era, name], [ledger era, name]]` (#934). The
node's own refusals (a duplicate, a full pool, a validation too slow, no ledger) are Conway's free-text
`ConwayMempoolFailure`, and have no reply under a Dijkstra ledger, except that a validation too slow is Dijkstra's
`MempoolFailure` under the `12.0` build. The encoders share their leaf writers and the hard-fork wrapper
(`ntc/FailureCbor.scala`). The flat rules' Conway encoder went with the flat MEMPOOL (#85): Conway's
refusals are written from its era rules' failures alone (`ConwayFailureCbor`), and Shelley through
Babbage refusals are written from each era's own `PredFailure` types (`LedgerFailureCbor`). No failure carries a rule name as its identity. In Conway the LEDGER-level checks (treasury value, reference-script size,
withdrawals), CERTS and GOV run before UTXOW, as in the ledger, and a submitted transaction is judged
by the ledger's MEMPOOL rule; from Shelley to Babbage the pool applies the era's LEDGER rule (`EarlierPoolLedger`), as
the reference's mempool does in those eras, where Conway's applies MEMPOOL (the `ApplyTx` instances,
`Shelley/API/Mempool.hs:325-344` and `Conway.hs:50-59`, cardano-ledger `f649f975`). Either is run under the
accumulating judgment (`rules/Judge.scala`,
`docs/design/rule-interpreter-as-built.md`): every rule boundary of the reference is a sub-rule
that always runs, so the failures of different rules are all reported, in the reference's order.
Within each rule every check records its failure and the rule goes on to the state the reference
makes, so a later certificate or sub-rule sees it (#412). A submitted transaction is read as the reference's decoder of a
`GenTx` reads it, a definite `[era, tx]` and, in a Shelley-based era, tag 24 around a definite byte
string (`LocalSubmission.unwrap`); the LocalTxSubmission codec asks `GenTx.prefix`, of the whole
transaction and while it has not all arrived, whether that decoder has failed on its envelopes, as far
as tag 24 and the head of its byte string, and ends the connection if it has. A transaction its era's
decoder refuses in the mempool ends it too, with no reply (`Response.Undecodable`), as the reference's
codec ends it (#924).

**LocalStateQuery** (`protocol/LocalStateQuery.scala`, `network/LocalStateQueryServer.scala`,
`node/ntc/`). The protocol codec is pure (states Idle, Acquiring, Acquired, Querying, Done; acquire at
a point, the volatile tip or the immutable tip; re-acquire; release). The server asks a `Source` to
acquire a target and gets a `Session`: the ledger state at that block, kept for as long as the client
holds it, whatever the chain does meanwhile (`StateQuerySource` reads the retained states of the
volatile chain: the tip, the anchor, or a block among the last `k`; an older point is `PointTooOld`,
one not on the chain `PointNotOnChain`). `NtcQuery` decodes the envelope (`Query`: system start, chain
block number, chain point; the hard-fork combinator's `QueryIfCurrent`, `QueryAnytime`,
`QueryHardFork`; the Shelley block queries 0 to 39 with sets under tag 258; while a query has not all
arrived, `NtcQueryPrefix` says whether the reference's decoder of queries has already failed on its
envelopes, as far as the ledger query's size and tag, and the codec then ends the connection, #924), `QueryAnswers` computes the
answer from the state of the chain as a pure function (the state is read through the `ChainRead` type class, in the vocabulary of the ledger-state mirror: `node/read/`, step 2 of the mirror, J2.7) and the Haskell state codecs (`storage/haskell/state`: `Wire`, the node-type codecs, `UtxoCodecs`) write the ledger's CBOR (the
31-element Conway protocol parameters, outputs in the canonical array or keyed form, the governance
state with its DRep pulser, stake and pool distributions, ...; containers of more than 23 elements are
indefinite as in the ledger's `variableListLenEncoding`). The only effect is reading UTxO entries not
in the retained state from the backing store (`UtxoNeeds`). Only the era the ledger is in is
answered: in Conway every query, before it the ledger states, the chain-dependent state, the UTxO
queries, the reward provenance, the queries that read nothing of the era's own and those of the
governance state, the current protocol parameters and the governance state (`QueryAnswers.inEveryEra`;
`GovStateAnswers` writes the last two with the era's codecs, and the parameters below version 21 in the
legacy encoding the reference uses before Conway), and from Shelley to Conway those of the certificate
state, the delegations, pools and deposits (`CertStateAnswers` reads the era's accounts and pools and writes
the six at the era's lowest version, but for `GetStakePools`, a plain `toCBOR` set, tag 258 around a
definite array in every era, `Shelley/Ledger/Query.hs:1024` at ouroboros-consensus 82ecba32), and the
distributions, the wallet's queries and the ledger peers: the pool distribution in force as the state holds it (`nesPd`), the
stake distributions, the reward information and the non-myopic member rewards of the current stake
(`EraFacts.currentStake`, the snapshot SNAP would take, with the pointer stake before Conway) and the ledger
peer snapshots, the distributions written at the era's lowest version; a query for another era gets the combinator's mismatch reply.
`DebugLedgerConfig` reads no state: `LedgerConfig` writes the hard-fork combinator's ledger configuration once,
from what `NodeSetup` read of the configuration and the genesis files, and `QueryEnv` holds it; under the 11.2
build it holds two forms, cardano-node 11.2.4's for V23 and 11.1.3's for V22 and below, and the negotiated version
chooses (`LedgerConfig.Answer`); the decoder
refuses it below node-to-client version 20, as the reference's `requireVersion` does. The era history is
built from the acquired state (`MirrorClock.interpreter`): the past eras' bounds and the current era's start
are the ones its telescope holds, so a version-triggered hard fork that happened before this run keeps the
bounds the saved state recorded; the current era ends where the state knows the next one starts, and otherwise
at its safe zone from the slot after the tip. As on the reference, a result has no byte or item
limit beyond what a byte array holds (`maximumMiniProtocolLimits`, codec run without limits; #353): a
`GetCBOR DebugEpochState` answer of preprod, which `leadership-schedule --next` asks, is tens of megabytes.
A client's query has the same absence of a byte or item bound (#356); only its nesting is bounded (32,767 levels, `LocalStateQuery.MaxQueryDepth`), because the node reads queries on the heap with stack-safe walkers. Deviation approved by the owner on 2026-10-25: the nesting bound stays; trade-off: it guards the JVM against stack overflow, where Haskell would not overflow, on a local socket only, and real queries nest far less deeply. Queries the node does not answer end the connection with
a protocol error that names the query (`inbound ... closed` in the log), where the reference would
answer.

**LocalTxMonitor** (`protocol/LocalTxMonitor.scala`, `network/LocalTxMonitorServer.scala`,
`node/mempool/LocalMonitor.scala`). The codec is pure (states Idle, Acquiring, Acquired and Busy of four kinds;
`AwaitAcquire` has the wire form of `Acquire`, `[1]`, and the state tells them apart; `GetMeasures`, tag 11,
is answered on every version as the reference's codec does). The server asks a `Source` for a `Snapshot`
(slot, transactions in arrival order with their measures, membership, capacity) and serves `NextTx`, `HasTx`,
`GetSizes` and `GetMeasures` from that frozen value; membership reads the id with its era's decoder
(`GenTxId.decode`) and compares the hash alone, as the hard-fork combinator's order does, and an id the
decoder refuses ends the connection with the protocol's decode error (`ProtocolError.UndecodableTxId`), and
so does a prefix of one, once the token the decoder fails on has arrived: the codec asks the `Source`'s
`TxIdReader` (`GenTxId.prefix`) while a `HasTx` has not all arrived, as the reference reads the id from the stream;
`AwaitAcquire` waits until the pool's slot or
transactions differ (`Mempool.awaitChange`, woken by `add` and by `sync`). `LocalMonitor` is the reference's
server in numbers: the snapshot's slot is the one after the tip; `NextTx` lists each transaction under the era of the
pool's ledger, the era it is held in (#934), in the form that era lists it in (`LocalMonitor.MonitorTx`,
`EraLocalTxMonitorTx`): up to Conway its submission form, the bytes of its `GenTx`; in Dijkstra, under the Leios build
(rc-2026w51), its block form `[body, wits, aux / null, is_valid]` with the phase-2 flag it was admitted with (#1873); a transaction counts for its ledger size (the
serialised transaction without the `is_valid` byte, `sizeTxF`) plus 4 bytes, its execution units and the bytes
of the reference scripts of its inputs and reference inputs (`Entry.refScriptBytes`, measured when it was
added); the capacity is the one the pool enforces (`MempoolState.capacity`, `Capacity.of`, which also does the
measures): `computeMempoolCapacity`, a whole number of units, a unit being `maxBlockBodySize -
1024` bytes, `maxBlockExUnits` and 1 MiB of reference scripts, and the number of units `ceil(--mempool-bytes /
unit)` (the reference's override rule, and 2 without one). Scarab does not wrap the capacity where the
reference's `Word32` arithmetic does; `GetSizes` sends a capacity or a size above 2^32 - 1 as 2^32 - 1, and a
measure is an integer of any size, so a reply always encodes ([approved deviation](https://github.com/KD5UJC-XYZ/scarab/issues/474#issuecomment-6747536849)). `GetSizes` describes the whole snapshot,
`GetMeasures` only the transactions `NextTx` has not handed out (the reference's quirk). A transaction is
`[6, #6.24(tx)]`, and an id is asked for as `[era, id]` in that era's form.

**Local ChainSync** (mini-protocol 5) is the `ChainSyncServer` of node-to-node with the payload
`#6.24(block)` (`CardanoBlockFetch.payloadCodec`, the block as stored, `[era, block]`) and the node-to-client
limits (`ChainSync.Limits.NodeToClient`: 2.5 MB messages, 1024 intersection candidates, where node-to-node
allows 65535 bytes). `ChainServer.blockSource` is the same cursor over the immutable store and the volatile
chain as `source`, projecting blocks instead of headers. As the reference's follower does, the first
instruction after an intersection is a roll-back to the point found (also on node-to-node); devnet `ntc` found
this by comparing the two servers.

Tests: servers against our own clients over in-memory bearers and loopback TCP (both directions,
duplex, pipelining, timeouts, refusals); a property that every follower reconstructs the served chain
across arbitrary extensions, rollbacks and reads; the chain server over a real immutable store;
mempool properties (held transactions always apply in order, byte accounting, tickets);
chain-selection properties (antisymmetric, longer wins, issue number, unsigned VRF compare,
never more than `k` rolled back, the winner among several candidates does not depend on arrival
order); the follower with several scripted peers; the local protocol over a Unix socket.
