<!-- SPDX-License-Identifier: Apache-2.0 -->
# Ouroboros Leios (CIP-164)

Part of the [compatibility matrix](../compatibility.md); the register entry is `ouroboros-leios` in [compatibility.json](../data/compatibility.json). The three sections below are the cells of the former matrix row, unchanged.

## Status now (2026-12-01)

Scarab runs a block-producing stake pool, `SCRB1`, on the public Leios testnet Musashi (network magic 164) under the
protocol of the build the testnet runs (`--reference-build leios`, an unstable prototype): it follows the
chain and applies its Dijkstra blocks ([Dijkstra](dijkstra.md)), forges ranking blocks and announces the endorser
blocks it forges with them, votes on endorser blocks with its committee seat, and recovers a certifying block it holds
without its endorser block across a restart (the Leios Recovery Path, #1566; `leios-traffic --follow --follow-restart`
on the devnet). Its blocks and two certificates carrying its vote are in [the evidence log, part 6](evidence-log-6.md).
What remains of the reference is #1589 and #73. The sections below are the record of 2026-10-16, before the node could
follow the chain, and are kept as recorded.

## The immutable tip's block at the start

The open gives chain selection the immutable tip's block, as rc-2026w49's does, so that after an import a block certifying
what the tip announced can be selected once that endorser block's closure is held (#1690;
[the received log](network-servers-duplex.md) says how). Checked on
2026-12-13 with a copy of a testnet relay's database, imported up to block 43,967, whose successor certifies the endorser
block it announced, and a rc-2026w49 node serving the rest. Before the change Scarab stayed at block 43,967, also after a
restart that held the 38 blocks after it; with the change, on that same database, it selected all 38, to the node's tip.

## No vote in a window open at the start

The voting thread signs votes only in an election whose window opens after the node started, the start the node
reads once as it begins and the forger takes too (#1970, an approved Deviation, the decisions register's row of
2026-12-25; the forger likewise signs no block for the slot the node started in, [block forging](block-forging.md)).
A round whose window had opened is validated as before, and where the reference would cast its votes the node logs
`leiosWindowOpenAtStart` instead, with the start and the clock's reading, while the round is still current. A start
read on a clock that was ahead holds back the windows that open before it, until the clock passes it or the node is
started again. The reference's voter starts
with the slot floor 0 and votes in a window already open (ouroboros-consensus ee9649b0
`Ouroboros/Consensus/Leios/Voting.hs` 253-254, 465-478), and nothing persisted says whether a process before voted
there. After a restart it is held back only by the announcement's age: the announcement is accepted again, and by
the time the window opens, 3 L_hdr after the onset (`MiniProtocol/LeiosNotify/Client/State.hs` 536-546), it is past
L_hdr and refused as `AnnouncedLate` (`Voting.hs` 418-426), which `LeiosVotingElectionSuite`'s restarting
scenarios exercise. The floor is a second guard that does not depend on that age. `LeiosVotingRunSuite` starts the
thread at seeded times before, at and after a window's opening, and has the tip move on while the voter takes its
last look: a round no longer current is neither concluded by the voter nor said skipped.

## Leios certificates at a block's arrival

A block whose Leios certificate the arrival check rejects is invalid, as rc-2026w49's `checkLeiosCert` makes it
(ouroboros-consensus `d6856cd1` `Storage/ChainDB/Impl/ChainSel.hs:518-540`): the node records it as invalid, blames
the peer that delivered it for the block itself and runs no chain selection for it (`LeiosCertificateFixtureSuite`
runs that check on a recorded certifying block's bytes). A certifying block that check does not refuse, because it
could not judge it (its predecessor's view not known) or because its verdict is not used (a block forged here, which
it judges), has its certificate judged in the same way, on its predecessor's committee, before its endorser block is
applied, and a rejection refuses it with the same failure, `LeiosCertRejection` (`LeiosClaimCheckSuite`,
`BlockSelectionWorkerSuite`, `MirrorDijkstraSuite`, `DijkstraCertifySuite`). A certificate neither check can judge (a
committee the node cannot compute, a failure of the BLS backend) is undecided in both and keeps the earlier path: its
endorser block is applied before BBODY judges the certificate, and one that cannot be applied stops the node.
Unchecked: neither is compared with a reference node given such a block.

Gap: two certifying blocks are not refused when they are added. A delivered block whose predecessor's view the node
does not know (`PredecessorUnknown`: a block matched after a rollback or a CSJ graft took its announcer from the
session's history, or a view the node could not make) is not judged on arrival. A block forged here is judged on
arrival, but that verdict is not used. The reference judges every certifying block it adds, a forged one included
(`addBlockAsync`, `NodeKernel/Forge.hs:657` at `d6856cd1`), with the view its header was validated against
(`CertRbInfo`); Scarab refuses either block only if chain selection later reaches it, before its endorser block is
applied, so one never reached is never recorded invalid, and the sender of a delivered one is never blamed. The view's
source is #1688 (the committee at the certifying block's slot); the block matched after a rollback and the forged
block's unused verdict are #1589.

## Inbound endorser block sizes

A body request keeps three ledger limits for the requested slot, as rc-2026w50 does (#1808). A ChainSync offer
supplies its predecessor's ledger view. For a LeiosNotify offer, the fetch decision forecasts the limits from the
immutable tip. The client checks the hash of the received EB bytes, then checks the serialized body against
`maxEndorserBlockReferencesSize` before decoding. After decoding it sums the referenced transaction sizes and
checks `maxEndorserBlockTxsSize`. Then it checks the largest single reference against `maxTxSize` plus one percent,
rounded down: as long as `maxTxSize` is at least 1 kB, as the reference assumes, a larger transaction must fail
the ledger's size check; the comparison itself applies at every value. Equality is allowed at every limit. A body
one byte over the first limit yields `ExnLeiosBlockTooBig`, including when the peer also advertised the wrong size,
and a reference over the third `ExnLeiosTxDefinitelyTooBig`. The body is never written or cached. Across the
Conway-to-Dijkstra crossing, `maxTxSize` is Conway's forecast parameter, so the third limit holds from the first
Dijkstra slot. The Haskell cases are `test_bodyTooBig`, `test_closureTooBig`, `test_txTooBig` and `test_txAtBound`,
ported with Scala boundary coverage in `RepliesSuite`.
[Request bounds](https://github.com/IntersectMBO/ouroboros-consensus/blob/e77b540d/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/LeiosFetch/Kernel.hs#L708-L719),
[the three limits](https://github.com/IntersectMBO/ouroboros-consensus/blob/e77b540d/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/Protocol.hs#L164-L174)
and [body checks](https://github.com/IntersectMBO/ouroboros-consensus/blob/e77b540d/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/LeiosFetch/Client/Replies.hs#L468-L490).

## Fetching by point

Under the Leios build the node tracks, requests, acquires and votes on an endorser block at its point, its slot and
hash, as rc-2026w49 does (ouroboros-consensus `d6856cd1` `MiniProtocol/LeiosFetch/{Decision,Jobs,Kernel}.hs` and
`Client/Replies.hs`). The same endorser block can be announced at two slots. Each is then fetched, offered, voted on
and selected on its own: holding it at one slot acquires nothing at the other, and a peer is asked only for the point
it offered. `RepliesSuite`, `LeiosForgedEbSuite`, `LeiosVotingRunSuite` and `LeiosEbGateSuite` cover an endorser block
announced again. The client, its kernel and its decision are rc-2026w51's (ouroboros-consensus `ee9649b0`
`MiniProtocol/LeiosFetch/`), and the reference's tests of them are ported: `Decision.hs` in `FetchDecisionSuite`,
`FetchOutstandingSuite`, `PriorityTiersSuite` and `FetchBookkeepingSuite`, `Replies.hs` in `RepliesSuite`,
`Preparation.hs` and `LocalReuse.hs` in `PreparationSuite`, `Ownership.hs` in `OwnershipSuite`, `FetchKernelSuite` and
`FetchClientSuite`, and `Wait.hs` in `ReadinessSuite` and `FetchFactsSuite`. Its `Node.hs` tests, which run a whole
node against a simulated peer, are not ported.

- What is asked of whom is decided as soon as something changes that can matter (an offer, an answer, a settled
  write, a claim) and when a request passes its deadline, with no pause between two decisions
  (`leiosFetchDecisionLoop`, `Kernel.hs:685-761`). A peer has at most 262,144 bytes of transactions and four bodies
  asked of it at once, all endorser blocks together, and a closure is asked for in jobs of about 20,000 bytes, one a
  request (`Config.hs:40-49`). A request carries a deadline from the connection's KeepAlive round trip and
  a rate of 300,000 bits a second; one that passes it is asked of another peer too, and the peer that let it pass comes
  later for new transactions until it is forgiven. The offers of a peer stay until their
  slot is pruned.
- A transaction of another size than its endorser block declares is refused with its job, whose commitment covers
  hashes and sizes.
- An endorser block that a verified certificate names is asked for first, the oldest first, also where it is too old to
  vote on and while the node syncs: the block that certifies it cannot be selected without its closure. Next come those
  still worth voting on, oldest first, and then the rest, freshest first. The three tiers are rc-2026w51's
  ([`fetchPriorityTiers`](https://github.com/IntersectMBO/ouroboros-consensus/blob/ee9649b0/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/LeiosFetch/Decision.hs#L688-L725)),
  with its cases in `PriorityTiersSuite`.
- A slot is worth voting on for `3 L_hdr + L_vote + L_diff`, as the ledger at the current slot has them.
- The client sends each request as soon as it has one, also while answers are outstanding, at most 150 of them; with that
  many the next request, taken already, waits for one. Its next instruction is the stop where it could be a request too.
  Having taken the stop it sends no more requests, drops the answers still to come without hashing or checking them, and
  ends with `MsgDone`; a stop that comes while a request waits at the limit is taken after that request is sent
  ([`leiosFetchClientPeerPipelined`](https://github.com/IntersectMBO/ouroboros-consensus/blob/ee9649b0/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/LeiosFetch/Client.hs#L81-L187)).
  The cases of the reference's `LeiosFetch/Client.hs` run against it (`LeiosFetchPipelinedSuite`).
- The endorser block a node forges is held once it is written, so its closure is not fetched back from a peer.
- The handler of a transactions answer returns once the store's writer has accepted its write, and that of a body once
  one of the node's two workers that prepare and write bodies has it in its queue (`withBodyWorkers`, `ee9649b0`
  `MiniProtocol/LeiosFetch/Client/Replies.hs:605-628`); a receipt task of the node waits for the write to land, settles
  it and reports what it acquired (`ReceiptTasks.hs:85-128`). Until then no peer is asked for what is being written, also
  where the peer that sent it is gone, and the same answer from another peer is dropped. A write that fails stops the
  node.
- A connection's ChainSync, LeiosNotify and LeiosFetch clients share the peer's registration with the fetch, and the
  first to end takes it from the others, which then end too (`withLeiosFetchPeer`, `Kernel.hs:320-373`). What ended the
  first is what the connection ended for.
- An announcement is accepted, and relayed to the node's peers, only together with its place in a queue of 128 whose
  worker focuses its election; an endorser block the node forged only with that and a place in a queue of four, which
  it keeps until its write is settled, and no request for it is decided from then on (`enqueueLeiosAnnouncement`,
  `onForgedLeiosEb` and `withLeiosFetchWorkers`, `ee9649b0` `MiniProtocol/LeiosFetch/Kernel.hs:553-681`). Where a queue is
  full nothing is accepted and the caller waits: a peer's client, or the forge, which has not yet submitted its ranking
  block, as in the reference. Whether its election is pruned is judged as it is accepted, after any wait
  (`onValidAnnouncement`, `Leios/AnnounceState.hs:111-137`). `LeiosAdmissionSuite` has cases of admission over the
  node's own handlers.
- An announcement is relayed if it was at most `Send` old when it was validated, or forged, whatever it waited since,
  unless what is relayed was pruned past that age meanwhile. Once a second the node drops the votes and then the
  announcements and offers whose time has passed, all as of one reading of the clock (`ee9649b0` `NodeKernel.hs:1082-1097`,
  `NotifyLog.hs:129-138`). `LeiosNotifyRelaySuite` and `LeiosAdmissionSuite` have the cases.
- What the node relays is one log, which each LeiosNotify server reads from its start at its peer's own pace, so that a
  slow peer, or one that connects late, is served all that is still relayed, in the order it was accepted: an offer or a
  vote after its announcement. A server keeps of its peer only a count of requests, at most 1,000, and its place in the
  log. Votes that follow one another go in one message, at most sixteen (`leiosNotifyServer`, `ee9649b0`
  `Network/NodeToNode/LeiosNotify.hs:189-225`, `Leios/NotifyLog.hs`). A vote is judged by its deadline, counted and put
  in the log as one step (`recordVote`, `Leios/VoteState.hs:351-402`). `LeiosNotifyLogSuite`, `LeiosNotifyRelaySuite`
  and `LeiosRelaySuite` have the reference's cases and properties.
- What is acquired is reported once its write has landed, to chain selection, the voter, the relay of offers and
  the egress credit alike. The store's receipt says so, as rc-2026w51's does (ouroboros-consensus `ee9649b0`
  `MiniProtocol/LeiosFetch/Client/Replies.hs:725-803, 1118-1195`). A point that was promoted past without its endorser
  block is reported to nobody and fetched no further, a job is done only when each of its transactions is confirmed,
  and one that is not is asked for again. Transactions the store refuses for their size end the
  fetching of that closure and the connection of the peer that sent them. A forged endorser block that the store confirms in part stops
  the node (`ExnLeiosForgedWriteIncomplete`). `RepliesSuite`
  and `RepliesOwnershipSuite` have the reference's cases.

Gaps:

- Every peer is registered as an ordinary one, also a big-ledger one, though the governor says which it is. The
  two have the same credit in rc-2026w51's configuration, which Scarab runs with, so nothing differs on the wire
  (#1809). Peers that are equal otherwise are taken in the order they connected, not by their addresses (#1688).
- What the client asks for and receives, and what the decision observes, is not traced as the reference traces it (#1573).
- The writer's queue is not traced: neither a full queue, nor a write abandoned, nor a job done (#1690).

## Fetching under the 12.0 build

cardano-node 12.0.0 fetches by an earlier policy than rc-2026w51 (ouroboros-consensus `ea09ca5b`
`MiniProtocol/LeiosFetch/{Decision,Kernel}.hs` and `Client/Replies.hs`), and the `12.0` build mirrors it (#1979). The
choice is one match over the reference builds, `LeiosFetchPolicy.of`; what the two policies share, the jobs, the
offers, the reply checks, the pipelined client, the relay and the transaction cache, is one code. The build itself is
refused at start until its other stages land, so this fetch runs only in the suites so far.

- One state of what is outstanding, which the decision, the focusers and every peer's replies take in turn. A decision
  follows each change that can matter, at most one in 20 ms (`Kernel.hs:529-613`).
- Each peer in turn is asked for what it offers and the node lacks, within a budget of bytes in flight. An answer gives
  its bytes back as it is read, and its jobs are done once its write has landed. Requests have no deadline of their own,
  and no peer is ranked or penalised by its round trips.
- The queues of announcements and of the node's own endorser blocks have no bound, so the forge never waits. What is
  queued as the node ends is dropped.
- An answer's write is waited for before the peer's next answer is taken. What is acquired is told as the write lands,
  also where the store dropped it for a point already promoted past.
  The write of transactions answers once it has committed, with no receipt read back
  (`LeiosWrite.TxsLanded`; `Storage/LeiosDB/Impl/SQLite.hs:276-279` at `ea09ca5b`).
- A store that fails under an answer stops the node, and ends the connection as the node's own failure: the governor
  records nothing against the peer (`BudgetOutboundSuite`).
- A big-ledger peer has a larger budget, 60,000,000 bytes in flight where an ordinary peer has 5,000,000. The governor
  says which a peer is as it activates the connection, from the population it chose the peer from, as the reference's
  does (ouroboros-network `e1d9cb90` `PeerSelection/Governor/ActivePeers.hs:180,406,563`).
- A voting node offers the transactions a peer's answer landed for pre-validation, as under the Leios build: the
  recorded Improvement of #79, which 12.0.0 does not have and the 12.0 build keeps.
- The LeiosFetch server is the Leios build's, with its bound of 500,000 bytes of transactions a request: an approved
  Deviation under the `12.0` build too (#1968,
  [decision](https://github.com/KD5UJC-XYZ/scarab/issues/1979#issuecomment-8167003600)). 12.0.0's server
  answers any request whole, and its client asks for at most as much (ouroboros-consensus `ea09ca5b`
  `MiniProtocol/LeiosFetch/Decision.hs:744-758,775-780`), so no unmodified client is refused.
- A promotion leaves the transaction cache as it is; only the pruning at the immutable tip evicts from it
  (`LeiosCacheRetirement.under`).

The connections are those of 12.0.0 too: node-to-node version 16 is offered without experimental protocols, its version
data the four fields without the Peras flag, and the two Leios mini-protocols run on it. A peer at 11.x agrees 15 with
it. An 11.x peer with experimental protocols offers 16 with five fields; both sides then settle on 16, find the other's
data unreadable and refuse, without trying 15, as two such Haskell nodes do (`Node12VersionTableSuite`).
Node-to-client is versions 23 and 24, and a client that offers neither is refused.

`BudgetDecisionSuite` and `BudgetBookkeepingSuite` have the cases of the reference's `Decision.hs` tests at `ea09ca5b`,
`BudgetRepliesSuite` those of its `Replies.hs`; `BudgetKernelSuite`,
`BudgetConnectionSuite` and `BudgetOutboundSuite` are Scarab's own. Its
`Node.hs` tests are not ported.

Gaps:

- No suite compares a run of this fetch with a 12.0.0 node yet (#1979, stage 5).

## Copying to the immutable store

A copy of ranking blocks to the immutable store first promotes the endorser blocks they certify, all of them or none, and
then appends the blocks, as rc-2026w49 does (ouroboros-consensus `d6856cd1` `Storage/ChainDB/Impl/Background.hs:221-268`,
`Storage/LeiosDB/Impl/SQLite/Maintenance.hs:104-168`). An endorser block the store does not hold whole stops the node
before any block is appended. The open checks each immutable block that carries a certificate against the immutable
partition and cuts the chain before the first whose endorser block it lacks (`certifiesPromotedEb`,
`Storage/ChainDB/Impl/Leios.hs:234-246`); the cut blocks are fetched again. `LeiosBackgroundSuite` stops a copy before each of its steps, reopens the database and finds
each certifying block's endorser block; `LeiosStoreSuite` covers the refusals and the copies of a promotion cut short.

Gaps:

- How far the open checks is Scarab's own: every chunk once for a Leios store without the mark that the chain was
  checked against it, then the newest chunk at each open, as Scarab keeps no clean-stop marker
  ([persistence](../architecture/persistence.md)). A certified endorser block that a block's application finds missing removes the mark before the node stops, so the next open checks every chunk, as the reference's
  next start does after that stop.

## Status as recorded (2026-10-16)

not implemented in the node; read-only decoders and header rules for the public testnet's chain (`HfcHeader`, `LeiosHeader`, `LeiosBlock`, `LeiosHeaderChain`, tools `LeiosCaptureMain` and `LeiosCheckMain`); `LeiosHeader` and `LeiosBlock` read as the build the testnet runs (the Leios reference, #711), each transaction of a block decoded by that build's Dijkstra decoders at version 12 and no ledger rule applied (#750), design and results in [leios.md](../leios.md)

## Evidence (2026-10-16)

N3 against the public Leios testnet `musashi` (2026-10-16, read-only, owner-approved): the published configuration pinned with hashes (leios.md 11.1); all 154,698 headers of the chain (blocks 0 to 154,697, epochs 0 to 159) decoded and validated from the genesis: chain links, operational certificates, KES signatures, VRF proofs under nonces evolved through 160 epochs (a wrong nonce anywhere would fail every later header), leader threshold for the 2,112 headers of the genesis epochs; six blocks decoded and matched to their headers (body hash of a Dijkstra block is the digest of the whole body); the generated `dijkstra.Header` codec reads the headers byte for byte; N2 (`crypto` package `bls`, pure): BLS12-381 MinSig keys, proofs of possession (the three proto-devnet pool proofs regenerate byte for byte), votes, aggregation, certificate verification, strict decoding (cardano-base serialisation negatives, golden `LeiosVote`), 900-seat certificate verify about 2 ms; codecs of LeiosNotify/LeiosFetch (Blueprint CDDL and the prototype source, votes bounded at sixteen; LeiosFetch follows Blueprint `0460c5a6` since #174, the older `fe4cceb9` form of `MsgLeiosBlockTxs` still read; bitmaps checked as the reference decoder does); the relay closes the connection on the first message on protocol 18 or 19 in every attempt (leios.md 10 and 11.7); the transactions of the testnet's blocks and synthetic ones at each Dijkstra decoder's boundary compared case by case with that build's verdicts (`LeiosTestnetBlockReferenceSuite`, leios.md 12.5)

The pure Praos2 header rules are compared separately with the restarted testnet build: the
2026-11-04 run accepted all 1,100 recorded headers and matched every protocol-state field, plus
61 synthetic cases (19 accepted transitions, 36 refusals, six timing results). Signed cases cover
valid announcements/certificates and counter increments. See [the as-built rules and exact scope](../leios.md#126-praos2-header-validation-746)
and [native fixtures](../../fixtures/reference/leios-praos2/README.md). This supplies header-rule
evidence with an explicit forecast; it does not establish any of the integration items below.

## Explicitly unchecked or unconfirmed (2026-10-16)

the node itself cannot follow the chain: on the network before its restart of 2026-10-18 it stopped at block 0 (a 12-element header in a Conway block), and on the restarted one every header is of era index 7, which its header gate validates with Praos2 under the Leios build, from the chain's Dijkstra genesis on, while `follow` refuses the build and no Dijkstra block is applied (leios.md 12.4, X1); the stake-dependent leader check after epoch 1 runs only from a captured ledger state of the chain (`DijkstraHeaderRulesSuite`), not along it (152,586 headers of the from-genesis run unchecked); no Leios certificate verified (no committee); no real vote, announcement message, endorser block or LeiosNotify/LeiosFetch message seen; protocols 18 and 19 never served; no Dijkstra era, ledger, transaction or Plutus V4 rule; EB storage, mempool sizing, forging

## Open items

X1 to X13 of leios.md 11.6, N4

The [OCERT KES relative-period handling](consensus-praos-headers.md#kes-relative-periods) preserves the deployed reference verifier's path without Int narrowing.
