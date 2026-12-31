# Network resource limits (G5)

- **Status**: As built; final gates recorded in [compatibility](../compatibility.md).
- **Issue**: [#35](https://github.com/KD5UJC-XYZ/scarab/issues/35).
- **Reference**: the network packages reference node 11.1.3 links, ouroboros-network
  `c45735a56c567fa977969173d18943bac6bb3821` and, for `cardano-diffusion`,
  `c5117705f6d5f8ea57ce3e772b6f9c35bfdb9167` ([ADR 0008](../adr/0008-networking-mirrors-ouroboros-network.md#amendment-2026-11-13-the-packages-cardano-node-1113-links)).

Networking mirrors ouroboros-network as [REF-6](../design-rules.md#ref-6) says.
Every mini-protocol state's time limit is the pinned reference's (`timeLimits*`, cited per row), except
the BlockFetch client's cumulative request time (the BlockFetch client rework, #430). The BlockFetch
client's aggregate bounds (#430), the ChainSync intersection-list count (the ChainSync alignment) and the other local bounds that the matrix
lists remain explicit until they are aligned: each difference from the reference recorded here is
alignment work, not a permitted deviation, unless ADR 0008 lists it as approved. The node already had ingress budgets, finite outbound queues, bounded codecs and
state timers. G5 adds the missing SDU deadlines, checks completed-message byte limits and bounds
TxSubmission's retained request state. It changes no persisted format or original transaction bytes.

## Reference and implementation matrix

The pinned `ouroboros-network/api/lib/Ouroboros/Network/Protocol/Limits.hs:105-115` defines
`smallByteLimit=65535`, `largeByteLimit=2500000`, `shortWait=10s` and `longWait=60s`.
State names refer to wire agency, so KeepAlive `Client` is the server waiting for a client ping.

| Component/state | Pinned reference | Scarab and explicit local policy |
|---|---|---|
| Handshake | 5760-byte message; node-to-node 10s per state (`timeLimitsHandshake`, `Handshake/Codec.hs:80-88`), node-to-client no state limit (`noTimeLimitsHandshake`, `:91-99`); 10s handshake-SDU budgets for both | 5760-byte message, node-to-node 10s receive phase (which also limits silence before the first byte), node-to-client none; 10s per SDU read and write in both |
| Established mux read | Wait indefinitely for first header bytes; then complete that SDU within 30 s | Same partial-frame rule, using scoped `Pull.timed`; trickled header/payload bytes do not restart the deadline |
| Mux write | 30s for one SDU on the application bearer, 10s on the handshake bearer (`ConnectionHandler.hs:94-102,335,379,412,451`); a batched write gets SDU-count×timeout (`Bearer/Socket.hs:224`) | 30s per SDU, 10s for the handshake lane, which is the reference's handshake bearer. The `11.2` and `12.0` builds batch as the reference does, on local sockets too. Under `11.1`, and on the Leios build's local sockets, each write is one SDU with its own budget: no cross-protocol batch (`Egress.hs:164-186` batches up to 100 SDUs, adding none once the batch holds 131072 bytes, under SDU-count×timeout), so no donation from later SDUs |
| Mux framing | Header 8 bytes, payload at most 65535 accepted; SDUs sent are cut at the bearer's `sduSize`, 12288 for sockets (`Bearer.hs:83-86`, node-to-client `Snocket.hs:455-456`) | Same: `Mux.Config.sduSize` 12288 for sending, `maxSduPayload` 65535 for acceptance; the decoder rejects oversized and zero-byte SDUs, partial EOF and invalid headers |
| ChainSync active states | 65535 bytes; Intersect/CanAwait10s; Idle `ChainSyncIdleTimeout`, default 3373 s (`Cardano/Network/Protocol/ChainSync/Codec/TimeLimits.hs:59-64`, `Cardano/Network/Diffusion/Configuration.hs` `defaultChainSyncIdleTimeout`); MustReply uses peer trust and per-state random timeout | Same: server Idle3373s; each untrustable MustReply state draws a fresh uniform601–911s budget; trustable outbound peers wait indefinitely. The local-root activation captures trustability; inbound peers are untrustable. Partial message reads retain the sampled budget. Explicit fixed test profiles remain supported. |
| BlockFetch Idle/Busy | 65535bytes; Idle indefinite, Busy 60 s (`BlockFetch/Codec.hs:59-68`) | Same byte bound, Busy 60 s and server Idle indefinite |
| BlockFetch Streaming | 2500000bytes per message,60s per reply | Same per-reply wire limit; no cumulative request deadline or aggregate byte/range-count cap. Full candidate fragments determine request sizes; the server streams any range it holds (ouroboros-consensus `82ecba32`, `MiniProtocol/BlockFetch/Server.hs`). |
| TxSubmission Init/Idle | 65535bytes; indefinite (`TxSubmission2/Codec.hs:78-88`) | 65535bytes in codec and runtime channel; indefinite in both states |
| TxSubmission blocking IDs | 2500000bytes; indefinite | Same: 2500000 bytes, no bound on a list's length but the byte limit (#338); indefinite wait |
| TxSubmission nonblocking IDs / bodies | 2500000bytes;10s | Same: 2500000 bytes and 10 s, no bound on a list's length but the byte limit (#338). Current runtime server emits only blocking ID requests; body replies use 10 s |
| TxSubmission retained inventory | Retained+requested IDs ≤configured maximum 10; no duplicate/unadvertised body IDs in one request | Same pure credit rule checked before mempool lookup or reply-batch truncation; server also refuses excess or duplicate offers before calling its sink |
| KeepAlive Client/Server | 65535bytes; Client 97 s, Server 60 s | Same message/state bounds; existing 30 s ping interval is separate scheduling policy |
| PeerSharing Idle/Busy | 5760bytes; Idle indefinite, Busy 60 s | Same; reply cardinality ≤request; published reply capped 10 by governor policy. The governor's logical3/10s budget is separate from the draining 60 s wire request |
| Node-to-client | Reference local interfaces have large queue/message allowances; the protocols run with `runPeer`, without state time limits (ouroboros-consensus 82ecba32 `Ouroboros/Consensus/Network/NodeToClient.hs`, `mkApps`), and the handshake with `noTimeLimitsHandshake` (`Handshake/Codec.hs:91-99`) | No state time limit for the local protocols or the handshake; existing per-protocol local size limits and the shared SDU deadlines apply. This is a local-process interface, not a newly claimed public networking profile |
| Leios tools | Prototype profiles, outside ordinary node-to-node protocol set | Existing tool-specific bounds remain; G5 does not claim prototype reference limits are published |

Source locations at the pin:

- `ouroboros-network/framework/lib/Ouroboros/Network/ConnectionHandler.hs:78-102` and
  `network-mux/src/Network/Mux/Bearer/Socket.hs:72-102,182-230` (SDUs), and
  `network-mux/src/Network/Mux/Codec.hs:54-82` (including rejection of zero-length SDUs).
- `cardano-diffusion/protocols/lib/Cardano/Network/Protocol/Handshake/Codec.hs` and
  `ouroboros-network/framework/lib/Ouroboros/Network/Protocol/Handshake/Codec.hs` (handshake).
- `ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/ChainSync/Codec.hs:56-63` and
  `cardano-diffusion/protocols/lib/Cardano/Network/Protocol/ChainSync/Codec/TimeLimits.hs:43-87`.
- `ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/BlockFetch/Codec.hs:33-70`,
  `KeepAlive/Codec.hs:83-116`, `PeerSharing/Codec.hs:127-162`, `TxSubmission2/Codec.hs:50-93`.
- `ouroboros-network/lib/Ouroboros/Network/TxSubmission/Outbound.hs:99-165,171-193` and
  `TxSubmission/Inbound/V2/Policy.hs:94` (ten outstanding IDs). The refusal of a request that names
  a transaction twice follows `2fb69829` (`Outbound.hs:185-208` there); the reference looks each
  name up and sends a duplicate twice.
- `cardano-diffusion/lib/Cardano/Network/NodeToNode.hs`, `chainSyncProtocolLimits` and its
  neighbours; `network-mux/src/Network/Mux/Ingress.hs` (queue budgets and overrun).

## Queue ownership and byte checks

`IngressLimits` already derives byte budgets from the reference's maximum in-flight work, with 10%
safety margin. Defaults: ChainSync 462000, BlockFetch 23068694, TxSubmission 721424,
KeepAlive 1408, handshake/PeerSharing 5760 bytes. Under the `11.2` build the budgets are cardano-node 11.2.4's,
one per side, and count each SDU's header (`IngressLimits.directional`, `IngressLimits.Accounting.Framed`). Raising
`--chain-sync-high` above 300 increases the ChainSync budget, on accepted connections too. Each
direction/mini-protocol has its own counter; a slow consumer never blocks the demux.
On overrun, the connection ends with `NetworkError.IngressLimit`. Zero-byte SDUs are rejected by
the framing codec, so counting positive payload bytes also bounds the number of queued SDUs.

`IngressQueue` holds a queue's payloads as network-mux 1.2.0.0 does (`network-mux/src/Network/Mux/Types.hs:242-371` at
ouroboros-network `f4bf3dd0`), whichever reference build is chosen: payloads below 3,300 bytes are kept apart until
there are 16, then merged into one, which joins the large chunks once it has 3,300 bytes; a larger payload that
arrives moves them there first. Scarab also merges the short ones left when the queue is taken, and two short chunks
that become neighbours where bytes are put back; the reference copies neither. What a mini-protocol reads is a stream,
so the bytes it reads, their order and the queue's limit do not depend on the merging. The raw handshake is read one
SDU at a time, so its queue keeps each SDU apart.

Under the Leios build the budgets are rc-2026w51's, one per side with the SDU headers counted, as `11.2`'s, but for
LeiosFetch's, which differ by side (`IngressLimits.leios`). A peer of the `11.2` or the Leios build holds 72,141
bytes of ChainSync requests, 7,214 `MsgRequestNext` each in an SDU of its own, whatever `--chain-sync-high` is here,
so the node refuses a larger value under these builds (`IngressLimits.chainSyncRequestsHeld`).

Egress admission holds at most 65 messages/fences by default: the configured 64 queue slots plus
one writer allowance. One semaphore covers the inbox, staged per-channel queues and the current
write, so importing work never frees admission capacity. The default message ceiling is 2500000
bytes; an explicit positive `Mux.Config.maxMessageBytes` also sets the aggregate segmentation
bound, independently of the uint16 SDU bound. LeiosFetch's messages have no ceiling but a byte
array's, as the reference's mux sends any message (`Mux.Config.sendLimit`). Its server answers a
request of at most 500,000 bytes of transactions, the most the reference's client asks for in one, and ends the
connection beyond it (#1968, `LeiosFetchStoreHandler`); the receiving client's limit applies. Protocol-specific ingress and receive limits remain
separate. `send` waits for a credit. No additional byte budget is introduced without a measured need.
Node-to-client's separate queue ceiling is 4294967295 bytes, matching the reference local-interface
allowance; it should not be described as an unbounded queue.

`MuxChannel.recv(maxBytes)` checks both incomplete buffers and the consumed length of a completed
message. A valid oversized message that arrives in one chunk is refused too. Bytes for later
messages remain buffered: two 100-byte messages coalesced into 200 bytes are legal under a 100-byte
per-message limit. Codec structural limits remain an independent bound on decoding work.

## Typed failures and cancellation

The reader's timer is disabled between SDUs, starts on a partial frame, stays fixed across progress,
and resets only after a complete SDU when another partial frame begins. Timed pulling retains the
stream's resource scope and cancels its source/timer on completion, timeout or mux release. The
writer bounds the actual bearer write, including a stalled handshake flush. A timeout completes
`Mux.closed` with `NetworkError.SduTimeout(Read|Write)`; it does not throw a domain exception.

`TxSubmissionPolicy` is pure and immutable. The refusals of the side that offers transactions are the
reference's `TxSubmissionProtocolError`, one `Violation` case per constructor with its fields, checked in
the reference's order (a body request's ids from the last to the first, as its `foldr`), at ouroboros-network
`4646039f` (`TxSubmission/Outbound.hs:46-55, 106-209`; the pin above has no `ProtocolErrorDuplicateTxIds`
and checks a body request's ids in any order), and their
`message` is the constructor's `show`, the form the reference's peer-state traces give the reason; the
others are bad counts from a caller, a body already asked for (`AlreadyRequested`) and excess/duplicate
offers. The runtime raises `NetworkError.TxSubmission(violation)` in the calling fiber. An ID is outstanding once per advertisement
in the unacknowledged window, and a request takes its oldest advertisement not yet asked for; asking for
an ID none of whose advertisements is left is refused, a rule stricter than upstream's serving side
([ADR 0008 amendment](../adr/0008-networking-mirrors-ouroboros-network.md#amendment-2026-11-14-requests-for-transaction-bodies)).
That holds under the 11.1 build. Under the 11.2 and Leios builds each body request is checked as ouroboros-network
`f4bf3dd0` (`TxSubmission/Outbound.hs:214-241`) and `b658ab88` (`:267-294`) do, which bounds it by the same entries: an id whose entries have
all been asked for is `DuplicateTxIds`, and one with no entry `RequestedUnavailableTx`
(`TxSubmissionPolicy.BodiesRule`).
A reply carries its bodies only while it stays within `largeByteLimit` (`TxSubmissionPolicy.replyWithin`).

One transaction of a reply is held to `TxSubmission2.MaxOriginalBytes`, 65,540 bytes, a bound of Scarab's
own and a difference from the reference that [#338](https://github.com/KD5UJC-XYZ/scarab/issues/338) tracks.
The reference's codec reads `MsgReplyTxs` as a list of transactions under the state's `largeByteLimit`
alone (`TxSubmission2/Codec.hs:47-59, 432-436`), and its `GenTx` decoder reads the wrapped bytes whatever
their length (ouroboros-consensus `82ecba32`, `Shelley/Ledger/Mempool.hs:261-266`; `unwrapCBORinCBOR`,
`ouroboros-network/api/lib/Ouroboros/Network/Block.hs:465-485`). Its default inbound side
(`TxSubmissionLogicV1`, `cardano-diffusion/lib/Cardano/Network/Diffusion/Configuration.hs:99-100`) checks
that each transaction of a reply was asked for, keeps one per id, and submits to the mempool those whose
ids it can now acknowledge in order; one the mempool refuses is dropped and the peer kept
(`TxSubmission/Inbound/V1.hs:255-322`). So the reference reads a transaction past 65,540 bytes and leaves
its size to the mempool, which refuses it with the ledger's `MaxTxSizeUTxO` only if its size to the
ledger is past `maxTxSize` (ouroboros-consensus `82ecba32`, `Shelley/Ledger/Mempool.hs:402-415`), where
Scarab ends the connection
as soon as the transaction's length is read, before it awaits the transaction's bytes or asks the
transaction reader. The bound stays because the node's decoders index a
transaction whole before the ledger judges it, at a cost in memory that grows with its nesting.

The number is the reference's `max_TX_SIZE` (`TxSubmission/Inbound/V2/Policy.hs:18-27`), the transaction
size its V2 request budget and its ingress queue are sized for (`Policy.hs:95`,
`cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:430-435`); at this pin it bounds no transaction read,
and it counts a transaction's wrapped `GenTx`, where Scarab's bound counts the transaction's own bytes.
It is above 65,536 because the codec and the ledger measure different bytes. The ledger's size is the
body, the witnesses, the auxiliary data and one byte for the list (`sizeTxForFeeCalculation`,
cardano-ledger `df9c5805` `Core.hs:201-208`; `toCBORForSizeComputation`, `f649f975`
`Alonzo/Tx.hs:432-443`). The wire form of Alonzo to Conway also holds the validity flag, one byte more,
and so does Dijkstra's four-part form, which its mempool decoder reads beside the three-part form that
has no flag (`decodeDijkstraTopTxInMempool`, `Dijkstra/Tx.hs:241-265`). A transaction of exactly
`maxTxSize` = 65,536 is thus 65,537 bytes on the wire in a form with the flag and the shortest
definite list header, of one byte (65,538 with an indefinite list, whose closing break is one more
byte), and is carried.

A transaction the ledger admits can still pass the bound. The ledger counts one byte for the list
however its header is written, and a definite header may be written wider than it need be, in two,
three, five or nine bytes, which the node's reader accepts. With the flag and a nine-byte header a
transaction is nine bytes longer on the wire than to the ledger, so one of 65,532 bytes or more to
the ledger can be past 65,540 on the wire; a transaction of exactly 65,536 is carried with a header of
up to three bytes and refused with one of five. In the shortest forms the bound is passed only where
`maxTxSize` is 65,539 or more: at 65,539 with the flag and an indefinite list, from 65,540 with the
flag and a one-byte header.

An offer of a transaction the node does not know is asked for while its advertised size is at most
`TxSubmission2.MaxAdvertisedSize`, 65,552, a number of its own, not derived from the bound; an offer
above it is passed over and the peer kept.
The advertised size of a transaction is nine bytes more than its own from 65,536 bytes up
(`wrapCBORinCBOROverhead`, `Shelley/Ledger/Mempool.hs:507-520`, and the hard-fork combinator's two
bytes, `HardFork/Combinator/Mempool.hs:328-340`), so the largest transaction carried is advertised at
65,549. A transaction of 65,541 to 65,543 bytes, advertised at 65,550 to 65,552, is still asked for
and its delivery ends the connection, as before this bound was raised.

SDU timeout is a transient transport failure. A resource/agency violation is peer misbehaviour.
Within these mux/transaction scopes, unexpected library failures retain the original
`NetworkError.Defect`, except an exception thrown by a decoder on the connection's bytes, which is
`NetworkError.DecoderDefect` and closes only that connection ([ADR0017](../adr/0017-fibers-end-with-values.md));
the node network-fault classifier bypasses peer blame for `Defect`;
expected bearer `IOException` remains a recoverable closure. An uncaught exception from a local
transaction source is a defect even if its Java type is `IOException`, because mux transport errors
already arrive as typed values. The transaction background fiber establishes
its own typed scope under [ADR0017](../adr/0017-fibers-end-with-values.md). Broader independent
session/storage/listener work remains tracked by [#180](https://github.com/KD5UJC-XYZ/scarab/issues/180).

## Mux error values (#82)

The framing codec returns `Either[Mux.Error, A]`, with distinct cases and numeric payloads for
header fields, local limits, exact frame lengths and partial-header/payload EOF. Stream failures
publish neither a new decoder nor partially decoded output. Wire bytes, limit values, validation
precedence and the existing per-frame implementation are unchanged. `segmentBounded` reports its
65535-byte ceiling for nonpositive message limits too. For those inputs an invalid SDU limit still
wins; a message ceiling above 65535 is refused before checking the SDU limit.

The reader retains that cause in `NetworkError.Framing`; local decoder setup and writer encoding
retain it in `MuxSetup` and `MuxWrite`. The node carries the same value in the corresponding
`PeerError` case instead of rendering it into `Protocol` or `Unavailable` text. Framing remains
misbehaviour; setup/write retain their previous transient/backoff policy. This is an error-value
migration, not a change to that policy; the rest of the error-channel migration remains [#82](https://github.com/KD5UJC-XYZ/scarab/issues/82).
The scoped fiber ownership and SDU timer rules above still apply; only presentation calls `message`.

## Bulk/control scheduling characterization (#49)

`MuxSeededTrafficSuite` adds eight recorded local seed/SDU profiles (1, 7, 256 and 65535-byte
SDUs), 320 messages over two protocols, both roles and both directions. Bounded queues combine
pairs of actual writes and repartition their bytes across headers and payloads. The checks compare
complete per-channel FIFO bytes and observe all 256 paired SDU-write groups (the old whole-message
writer produced 160 groups in #259). They are local
production-Mux controls, not additional exported Haskell property verdicts or exhaustive seeds.

`DeadlineCleanupSuite` observes cancellation before teardown can hide it: a blocked writer finalizer
prevents publication of `mux.closed`, and a timed-out partial receive releases its lock and retains
exactly its buffered prefix for immediate reuse. These are portable observable cleanup laws;
identical timer implementations and exact real-clock scheduling are not asserted.

`BulkControlCharacterizationSuite` first measured the historical FIFO behavior in #259 using production Mux,
BlockFetch server/client and a direct KeepAlive ping through a paced, bounded transport under
virtual time. The payloads are opaque transport bytes, not valid ledger blocks or a historical chain.
Both profiles stay within existing message, range, ingress and request bounds. The bulk backlog
and ping admission are observed before releasing the writer; no admission delay is hidden.

| Bulk workload | Controlled rate | Bulk-only completion | Completion with ping | Ping arrival at responder |
|---|---|---|---|---|
| 40 × 60 KiB bodies | 32 KiB/s | 75.019 s | 75.019 s | 75.019 s |
| 3 × 2000000-byte bodies | 64 KiB/s | 91.565 s | 91.565 s | 91.565 s |

With that historical writer, the admitted ping timed out at its existing 60 s response deadline while bulk replies
continued arriving; the complete ordered bulk payloads still matched. These are simulated service-time
observations, not host throughput benchmarks. The direct probe deliberately keeps the connection
open to observe late arrival. `KeepAliveClient.pinger` aborts Mux after a failed ping by source
inspection; the characterization does not execute that background disconnect. The current assertions
now require successful pings and retain complete bulk comparisons under the same workloads.
The confirmed gap and acceptance criteria are tracked in
[#258](https://github.com/KD5UJC-XYZ/scarab/issues/258), separately from retained-intersection #152.

### Fair egress as built (#258)

The scheduler selects network traffic on one connection; it does not coordinate coding agents.
Peers and local clients can observe cross-protocol latency, SDU interleaving and connection endings.
Node-to-node and node-to-client servers use the same Mux. Protocol APIs, message schemas, original
message bytes, ingress behavior and persisted formats are unchanged.

The pinned reference `network-mux/src/Network/Mux/Egress.hs:35–59,149–213` defines no starvation and
roughly equal service under equal demand, rotating remaining SDUs between channels. Scarab's private
`MuxEgress` implements that useful contract with an immutable round-robin of `(protocol, role)` lanes.
Each turn writes one complete SDU; a lane's later messages remain behind its current message.
A newly admitted lane joins the rotation, including while another lane has a large message in flight.
There is no control-protocol priority rule or reproduction of Haskell's exact thread schedule.

Admission is a soft byte budget per lane (`egressBufferBytes`, 0x3ffff, the reference's
`egressSoftBufferLimit` in `network-mux/src/Network/Mux.hs`): `send` is queued while fewer bytes than the
limit are buffered on its lane, so one message may pass the limit, and later senders on that lane wait in
arrival order. Bytes are released as each SDU is written. Cancellation while waiting for admission retains
nothing; once admitted the message stays queued. A flush marker is not counted: the writer stops
importing at that marker, fairly drains its finite predecessor set, acknowledges it, then admits
later commands to the rotation. Thus a live `flush` covers every earlier submission across lanes,
without waiting for later traffic. Existing abort wakeups and first typed close reasons are retained.
The writer, rather than a caller capability, owns outbound work across fibers.

**Write-deadline policy:** where the writer does not batch (`11.1`, and the Leios build's local sockets),
each actual bearer write contains one SDU and receives 30 s, or 10 s for Handshake. This follows the
reference's per-SDU/batch-count rule with a batch count of one. A batched write receives that time for each
SDU in it, as the reference's does. For writes of one SDU:
A multi-SDU message no longer lends later SDUs' budgets to a stalled first write: the old two-SDU
60 s stall is now refused after 30 s. With no contention, two writes using 29 s then stalling take
59 s before refusal. Scheduling waits between turns do not consume bearer-write time; existing
protocol receive/request deadlines remain separate. No progress notification resets a write timer.

The same paced profiles now require a successful KeepAlive response in less than 5 s, full ordered
bulk bodies and at most 1 s extra bulk completion time. Observed virtual response times are about
1.876 s / 1.000 s; bulk completion remains about 75.019 s / 91.565 s. These are simulated service
times, not host benchmarks. `MuxEgressSuite` separately admits another lane during a large
in-progress message, checks both duplex roles and FIFO, blocks the last pre-fence write to rule out
an early acknowledgement, blocks later traffic to rule out an extended fence, and verifies staged
capacity plus cancelled-waiter reuse. Existing abort/lifecycle tests retain first-cause cleanup.

Fair service applies after admission within a fence prefix. A full admission budget can still delay
`send`; KeepAlive's response timer starts after that call. A flush deliberately prevents later traffic
from passing its predecessors. This is not an unconditional latency bound under arbitrary rates or
full queues. It meets the useful scheduler contract with Scarab's fs2 design; aligning the multiplexer's structure with the
reference ([ADR 0008](../adr/0008-networking-mirrors-ouroboros-network.md)) is [#477](https://github.com/KD5UJC-XYZ/scarab/issues/477) work. Broader upstream/property coverage remains #49.

## Same-connection ChainSync recovery (#152)

When another session advances the local retained window past a candidate's intersection, the
follower searches for a new intersection through the same `Peer` and protocol clients. The tracked
candidate reference remains the same. This follows `NoLongerIntersects` in pinned consensus
`82ecba329d7d054340bf707d44fe6e9ac27cec40`,
`Ouroboros/Consensus/MiniProtocol/ChainSync/Client.hs:1499–1511`.

`Peer.intersect` stops new read-ahead requests, collects outstanding ChainSync replies and waits for
their block-prefetch workers to publish. An ordered drain marker follows those batches. Consuming
a batch returns its permit before a cancellation can interrupt the handoff; the marker returns the
producer's final permit. Old buffered instructions are discarded before `FindIntersect`. A successful
intersection starts a fresh header gate and resets progress before read-ahead resumes with the same
bounded capacity. KeepAlive and TxSubmission are not restarted.

Typed producer/prefetch failures and original defects are landed in the caller's error scope rather
than hidden by recovery. Drain completion retains success, failure or cancellation, including for a
later cleanup call. A peer that shares no offered point still returns `NoIntersection`; a header that
does not extend the new intersection and a rollback outside the retained chain still fail under the
existing policies. Recovery does not authorize a rollback past the immutable anchor.

Draining may wait for an outstanding reply at the peer's tip or a pending block fetch. Existing
protocol deadlines and session cancellation still apply; recovery promises no additional fixed
wall-clock bound. Tests cover real duplex recovery with header validation and concurrent
TxSubmission, repeated intersection/gate replacement, clean quiescence, failure/defect propagation,
cancellation cleanup and a genuinely disjoint fork. The relay assertion remains unchanged.

## Validation

`MuxDeadlinesSuite` runs on `TestControl`: idle 90 s, partial header/payload, 5 s slow-loris progress,
completed-plus-partial frames in the same chunk, independent subsequent deadlines, EOF, writer
per-SDU/handshake budgets, source cancellation and coalesced/oversized complete messages.
`TxSubmissionLimitsSuite` generates 300-command hostile traces, checks credit/FIFO against an
independent model, and executes real mux conversations for credit exhaustion, bad requests,
overshare, duplicates, body deadlines, blocking idle and original defect preservation.
`PeerSuite` pins transient versus misbehaved attribution. A 100000-SDU traversal uses a real 256 KiB
worker and asserts the observed execution thread. These suites fail on uncaught fibers.
Full check, extended decoder fuzz and private soak/relay results belong to the compatibility evidence
log; no public-network run is claimed for this change.

### Original upstream generator replay

The [native starvation corpus](../../network/src/test/resources/upstream/mux-starvation/README.md)
retains 32 original Uneven samples and their unchanged property outcomes (22 passes, 10 implication
discards). Eighteen original conversations replay through Scarab with the upstream SDU-order
assertion; four oversized native passes remain explicit mock-domain exclusions. Twelve applicable
unequal generated pairs are supplemental local controls because the pinned native property uses
response1 twice. Original CBOR bytes, hashes, header observations and provenance are retained.
Controlled overlap separately rules out the original assertion's vacuous serial-trace case. These
are bounded original-generator checks, not native/Scala thread-schedule identity or all-seed coverage.
