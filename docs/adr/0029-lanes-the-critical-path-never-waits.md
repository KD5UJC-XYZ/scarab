# 0029. Lanes: the critical path never waits, checked by the capabilities a component is given

- **Status**: Accepted; amended 2026-12-16 and 2026-12-18
- **Date**: 2026-12-16
- **Issue**: #1147

## Context

A block-producing node must not miss its slots or its votes. The node's work falls into three kinds:
- work with a deadline that the protocol sets: forging, voting, and replies to peers;
- work that serves others without a deadline of its own;
- bookkeeping: storage, snapshots, logs, metrics, operator APIs.

cats-effect has no priorities between fibers. Any fiber that waits on something outside its control can hold up a
deadline fiber that shares a lock, a queue or a resource with it. The 2026-11-27 pool1 incident is the measured
case: one blocked `println` held back forging and voting through the log's lock
([ADR 0028](0028-logging-never-waits.md)). Nothing in the types today says which code is on a deadline. Nothing
stops such code from taking a capability that can wait on a pipe, a disk or a client.

The reference has no such structure. Its forging thread, for example, waits without a bound for the chain database
to process the block it forged: `addBlockAsync`, then `atomically (blockProcessed result)` (ouroboros-consensus
d6856cd1 `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel/Forge.hs`
657-659).

## Decision

Every long-running component belongs to one of three lanes. The lane is a type, and the capabilities a component is
given depend on its lane.

- **The lanes.** This is the initial classification. Each migration PR below confirms it for the components it moves.
  - **Critical:** forging (`Forger`'s loop), Leios voting (the keeper and voter loops of `LeiosVotingRun`, with their
    effectful dependencies), the selection of the chain forging and voting extend (`BlockSelection`), and the
    node-to-node replies with protocol deadlines (`ChainSyncServer`, `BlockFetchServer`, `KeepAliveServer`). A lane
    types the fiber that runs and the capabilities it is given, not a pure value it computes with.
  - **Serving:** the mempool and transaction diffusion (`Mempool`, `TxSubmissionClient`), and the node-to-client
    protocols (`LocalStateQueryServer`, `LocalTxSubmissionServer`).
    ([Amended 2026-12-16](#amendment-2026-12-16-the-open-questions-settled): the node-to-client protocols, the
    transaction monitor and local chain sync included, are settled in `Serving`.)
  - **Background:** storage writes and snapshots, the log's sinks (`LogRouter`), metrics and the HTTP endpoints,
    and the maintenance loops (`BlockPool`'s expiry, `StallWatchdog`, the memory and resource reports).
- **Lanes are types, and the evidence is bound to the interpreter, not to the capability's type.**
  - `Lane` is a closed hierarchy of phantom types: `Critical`, `Serving` and `Background`.
  - A component in lane `L` takes its capabilities through `using` clauses as capabilities in `L`. `Serving` and
    `Background` take any capability.
  - A capability in `Critical` is a nominal type of its own, not an alias of an open trait (`Log[F]` is
    `Tell[F, Line]`, which a stalled test logger also is). Its constructors are private to the package of the
    certified interpreter, so the only values of it are interpreters that passed the non-waiting law. A test double
    is one more constructor, in the test sources, and passes the same law in its suite.
    ([Amended 2026-12-16](#amendment-2026-12-16-the-open-questions-settled): the capability of a catalogued
    must-deliver edge ~~is the one kind that waits~~ ([amended 2026-12-18](#amendment-2026-12-18-compute-off-the-pool-and-inputs): and the receiving end of a catalogued input, received
    only between a fiber's steps, are the two kinds that wait); it passes no non-waiting law and is listed in the
    catalogue.)
  - It exposes only the operations certified not to wait: a queue's `tryOffer`, never the whole `Queue` with its
    `offer`; the log's `tell`, and the `offer` of [ADR 0028](0028-logging-never-waits.md)'s `Log.Accounted[F]`.
  - Not waiting means not waiting on anything outside the node's own memory: a pipe, a disk, a socket, a client, or
    a fiber of a lower lane. A lock held only while other fibers make the same constant, in-memory steps, such as
    [ADR 0028](0028-logging-never-waits.md)'s lock around its `tryOffer` calls, is allowed, and each such lock is
    named in the catalogue below. ([amended 2026-12-18](#amendment-2026-12-18-compute-off-the-pool-and-inputs): so is a lock whose holders run in-memory steps of bounded, not
    constant, length, when its entry lists every holder and its bound.)
  - So ~~a critical component that asks for a capability that can wait does not compile~~
    ([amended 2026-12-16](#amendment-2026-12-16-the-open-questions-settled): a critical component that asks for
    a capability that can wait, other than the nominal capability of a catalogued must-deliver edge such as the forged
    block's verdict, does not compile; [amended 2026-12-18](#amendment-2026-12-18-compute-off-the-pool-and-inputs): nor other than a catalogued input's receiving end, which the
    fiber's dispatch loop alone is given), and nothing at run time has to remember the rule. A compile-negative
    test (`compileErrors`) shows that a critical component given a waiting logger or a whole queue does not compile.
- **What can be non-waiting.**
  - `Ref` and atomic updates, completing a `Deferred`, `tryOffer` on a bounded queue, the clock, pure functions.
  - The log of [ADR 0028](0028-logging-never-waits.md), whose `tell` never waits on a sink.
  - The evidence is a law, run for every interpreter in its suite: under `TestControl`, with every outside resource
    stalled, the operation completes in no virtual time. An interpreter without that law gives no evidence.
  - ([Amended 2026-12-18](#amendment-2026-12-18-compute-off-the-pool-and-inputs): computation moved off the compute
    pool with `blocking`, which reads nothing outside the node's memory, is a kind of its own, not an edge.)
- **Edges between lanes.** Every place where a higher lane hands work to a lower one is one of three kinds
  ([amended 2026-12-18](#amendment-2026-12-18-compute-off-the-pool-and-inputs): where a critical fiber waits,
  between its steps, for its next work from another fiber, the edge is an input, a fourth kind):
  - **Lossy:** a bounded queue taken with `tryOffer`, the loss counted and reported. Logs, metrics and traces.
  - **A bounded hand-off with a typed result:** `tryOffer` returning `Full` as a value that the higher lane handles
    (skip, defer, count). Never a wait.
  - **Must-deliver:** the higher lane needs the lower lane's answer, as forging needs its own block adopted into
    the chain database. Such an edge is named in the catalogue below. Whether it gets a deadline is decided edge by
    edge: the reference waits without a bound there (`Forge.hs` 657-659), so a deadline that changes what the node
    does is a Deviation. It needs the owner's approval first, like any other ([REF-5](../design-rules.md#ref-5)).
    ([Amended 2026-12-16](#amendment-2026-12-16-the-open-questions-settled): the forged block's adoption keeps the
    reference's wait.)
- **The catalogue.** The migration PRs keep a table of every edge between lanes, with its kind and the suite that
  holds it, ~~in the design document of the first lanes PR~~
  ([amended 2026-12-16](#amendment-2026-12-16-the-open-questions-settled): in a data file that a guard reads). A
  must-deliver edge without a decision is a Gap with an
  issue.
- **Threads.** The lanes share the cats-effect runtime. A dedicated pool for `Critical` is added only if a
  measurement shows that pool contention, not host contention, delays it. The pool1 late votes measured so far were
  host CPU contention, not code.

## Consequences

- **Classification: an Optimisation, approved** ([REF-6](../design-rules.md#ref-6)).
  - The lane types are internal structure the reference does not have. They change nothing a peer, client or
    operator sees.
  - Their evidence is what REF-6 asks of an Optimisation: the suites the components already have against the
    reference, kept and still run, and, for each component moved, an equivalence test in which the same inputs
    through the wiring before and after the move give the same results, both while no edge between lanes is full and
    with each edge saturated and then released, comparing the eventual outcomes. A difference at a saturated edge
    is allowed only where that edge's own decision approved it, and the test asserts that difference for that edge
    alone. The non-waiting laws come on top of that; they show timing, not results.
  - An edge whose policy changes observable behaviour is not part of this Optimisation. [ADR 0028](0028-logging-never-waits.md)'s
    log drops are its own approved Deviation. Any later one is classified under [REF-4](../design-rules.md#ref-4)
    and approved one at a time.
  - The owner approved the lane typing as an Optimisation in the chat session doing the work of #1147: asked
    2026-12-16T18:32:14Z whether to approve the lane typing of capabilities (critical, serving, background) as
    internal structure the reference lacks, an Optimisation under REF-6, answered 2026-12-16T18:45:34Z: approved,
    to be written as an ADR ([decisions register](../decisions/reference-fidelity.md)).
- **The rule enters [the design rules](../design-rules.md) with its enforcement,** in the first lanes PR: an ID, its
  scope (main), and ~~the compiler as its enforcement through the `NonWaiting` given~~
  ([amended 2026-12-16](#amendment-2026-12-16-the-open-questions-settled): the compiler wherever types can express
  an edge, and a guard over the catalogue for what they cannot) as its enforcement.
- **The order of the work:**
  1. [ADR 0028](0028-logging-never-waits.md)'s log, the first non-waiting capability, with its law.
  2. `Lane`, `NonWaiting` and the given instances, with forging and Leios voting moved to `Critical`, their
     equivalence tests, and the acceptance test: under `TestControl`, with the log's stdout stalled, forging and
     voting still decide every slot and election on time. The test does not hold storage: the reference's forging
     thread waits for its block's adoption, and its slot watcher runs `forge` inline, so a held chain database also
     delays the next slot there (ouroboros-consensus d6856cd1 `NodeKernel.hs` 1011-1028, `Forge.hs` 657-659). ~~A
     test with storage held comes only with a decision on that edge.~~
     ([Amended 2026-12-16](#amendment-2026-12-16-the-open-questions-settled): the edge is decided, and its tests are
     there.)
  3. The node-to-node servers and `BlockSelection`, with their must-deliver edges listed and each decision taken.
  4. The `Serving` and `Background` components, which mostly gain a type and no new constraint.
- **What it rules out:** code on a deadline that takes a lock, a queue or a resource shared with work that can wait
  on the outside, ~~unless that resource is non-waiting~~
  ([amended 2026-12-16](#amendment-2026-12-16-the-open-questions-settled): unless that resource is non-waiting
  or is a catalogued must-deliver edge, reached through its own nominal capability; [amended 2026-12-18](#amendment-2026-12-18-compute-off-the-pool-and-inputs): or is a
  catalogued input, received only between steps, or a catalogued computation off the pool).
- ~~**Open questions** (for the owner):~~
  ([Amended 2026-12-16](#amendment-2026-12-16-the-open-questions-settled): all three are answered.)
  - ~~Should the must-deliver edge of a forged block's adoption get a deadline? That is a Deviation from `Forge.hs`
    657-659 and needs its own approval.~~
  - ~~Do the node-to-client protocols belong in `Serving` or in `Background`?~~
  - ~~Should the catalogue of edges, beyond the compiler's check, become a guard over a data file?~~
- **Revisit** if a lane's constraint blocks a Mirror the reference requires, or if measurements show that the
  lanes need threads of their own.

## Amendment (2026-12-16): the open questions settled

The three open questions above are answered. The owner answered the adoption of the node's own forged block and the
enforcement in the chat session doing the work of #1147. The parts of the adoption's design that went beyond that
answer, the form of the pending event (section 2) and the trade-offs of the forged block's order (section 3), were
then put to the owner and confirmed, as were the lane of the node-to-client protocols and a bounded start of their
query budget; the budget's full design stays open. Each record is in its section below. The reference claims were
checked at
ouroboros-consensus d6856cd1 (the Leios build's consensus) and ouroboros-network 7732e7ec (its network layer). The
chain database's queue is the same at ouroboros-consensus 82ecba32 (release 4.2.1.0, which Scarab cites for the 11.1
build's queue: `Types.hs` 554, 610-631 and 684-696, `Args.hs` 122) and at 5.5.0.0 88ae3dbc (the 11.2 build's).

### The node's own forged block

**1. It waits for chain selection, without a deadline: a Mirror.**
- The forging fiber waits for chain selection's verdict on its block without a bound, as the reference's forging
  thread waits on `blockProcessed` (`Forge.hs` 657-659). Nothing ends or abandons that wait, and a long wait does not
  stop the node.
- Not adopting the node's own block is not a protocol violation. The reference traces a block that chain selection
  processed and did not adopt as `TraceDidntAdoptBlock` and goes on (`Forge.hs` 662-670); Scarab mirrors that trace
  (`didntAdoptBlock`).
- As the reference's slot watcher runs `forge` inline (`NodeKernel.hs` 1011-1028), a long wait there also delays the
  next slot's leadership check.

**2. A wait still pending when the threshold's timer runs is never silent: a Deviation, approved.**
- **The threshold** is the onset of the slot after the forged block's slot. From then on, a wait in the reference
  holds back the next slot's check. This amendment chose it, and the owner confirmed it (record below). With
  one-second slots it can fire on a block whose adoption is slow for a known reason, such as the first block a cold
  JVM adopts (the devnet allows that one 5 seconds); the event says so, and it is still a wait that held the next
  slot.
- **The event.** If the wait is still pending when the timer runs at the threshold, the node offers one typed event
  for that block, in the `Scarab.*` namespace at `Warning`, with the block's slot and hash and how long it has waited.
  It updates two metrics:
  - a counter, `scarab_forge_adoption_pending_total`, of forged blocks whose wait was still pending when the timer ran
    at the threshold (a wait whose outcome came first is not counted, even if it reached the threshold);
  - a gauge, `scarab_forge_adoption_pending_seconds`, of how long the forged block now waiting has waited, 0 when none
    waits.
- **It ends with the outcome.** Every outcome of the submission ends it: the verdicts the existing traces report
  (`adoptedBlock`, `didntAdoptBlock`, `forgedInvalidBlock`) and a selection that ended without a verdict
  (`Follower.Adoption.NoVerdict`). The gauge returns to 0 on each. The new event means that no outcome has come yet;
  it is not `didntAdoptBlock`, which is a verdict.
- **Once per block, whichever comes first.** One `Ref` per forging node holds, together, the state of the block now
  waiting (its slot and hash, and waiting, crossed or done), the running crossing count and the gauge's source (the
  wait's start while crossed, none otherwise). A timer or an outcome acts only on the block it names, so it cannot
  touch another block's wait. The counter and the
  gauge are read from that `Ref` when they are scraped, so state and metrics change in one `Ref.modify` and can never
  disagree:
  - the timer's `modify` moves waiting to crossed, adding one to the count and setting the gauge's source, and
    returns whether it won;
  - the outcome's `modify` moves waiting or crossed to done and clears the gauge's source;
  - only one of them finds the state it acts on, since each is one atomic update; a verdict that lands right after
    the timer's update clears the gauge in its own, and none can come between a state change and its metrics;
  - the timer runs its `modify` and, if it won, the offer of the line in one `uncancelable` region, so the outcome's
    cancellation of the timer cannot fall between them. The offer never waits (ADR 0028), so that region is
    bounded;
  - so a timer that runs only after the outcome finds the state done and records nothing. No block is counted twice,
    and the gauge is never left set.
- **It changes nothing the forge does.** The event comes from a timer beside the wait, never from the waiting fiber,
  which is blocked. The wait's end cancels the timer. The timer writes through [ADR 0028](0028-logging-never-waits.md)'s
  log and in-memory metrics, so it adds no wait to the critical lane. The log may drop the line where a sink's queue
  is full, as ADR 0028 allows for any line; the counter and the gauge are updated in any case.
- **Classification: a Deviation, not an Improvement.**
  - An Improvement needs a reference defect shown at the pin ([REF-2](../design-rules.md#ref-2)). The reference's
    silent wait is none of (a) to (e): it waits on its own chain selection, does not crash or call `error`, and
    upstream has not changed it.
  - So the event and its metrics are an extension that operators see, which [REF-4](../design-rules.md#ref-4) makes a
    Deviation. The leader schedule's gauges and line (#1101) and ADR 0028's count line and counter were recorded the
    same way.
- **Approval record:** asked 2026-12-16T19:46:06Z whether the adoption of the node's own forged block gets a deadline,
  answered 2026-12-16T19:49:55Z ([decisions register](../decisions/reference-fidelity.md)). The answer:
  - no deadline that stops the node;
  - a block not adopted is not a protocol violation, but the node must never pass over it silently;
  - the node logs it and signals it in its metrics, so that how it got into that state can be investigated.
- **What the answer covers, and the confirmation.**
  - A verdict of not adopting is already logged and counted, as the reference logs it: `didntAdoptBlock`, and the
    forge statistics' `didntAdopt`. That is a Mirror, and it meets the answer for a verdict.
  - A wait with no verdict yet is the other way the state can go unreported. The pending event is this amendment's
    form for it: a threshold, a warning, a counter and a gauge. That form went beyond the answer, so it was put to
    the owner on its own ([REF-5](../design-rules.md#ref-5)): asked 2026-12-16T20:41:25Z, confirmed in the answer
    read at 2026-12-16T20:45:25Z.
- **Tests:**
  - Under `TestControl`, with chain selection held: the event, the counter and the gauge appear at the threshold, the
    forging fiber is still waiting, and the node does not stop.
  - Once selection is released, the verdict's trace follows and the gauge returns to 0.
  - A verdict before the threshold emits no event.
  - A crossing followed by each outcome (adopted, not adopted, invalid, no verdict): the gauge ends at 0 every time.
  - A timer runnable at the threshold that runs only after a later verdict: nothing is counted, and the gauge stays
    at 0.
  - A forced interleaving: the timer is held, by a test hook, right after its `modify` and before its offer; the
    verdict then lands, and the timer is released. The count is 1, the gauge is 0, and the line is offered exactly
    once.

**3. It goes ahead of network blocks: a Deviation, approved.**
- **The reference has one queue, first in, first out.**
  - The chain database adds every block through one bounded queue of messages, read in order by one background thread.
    See ouroboros-consensus d6856cd1, under
    `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/ChainDB/Impl/`:
    - `Types.hs` 605-616: the queue, "FIFO";
    - `Types.hs` 667-690: `addBlockToAdd`, `writeTBQueue`, which "can block when the queue is full";
    - `Types.hs` 751-765: `getChainSelMessage` takes the oldest message;
    - `Args.hs` 148: `cdbsBlocksToAddSize = 10`;
    - `Background.hs` 126-128 and 766-780: the one `addBlockRunner` thread.
  - A forged block and a fetched block enter that queue the same way, through `addBlockAsync` (`ChainSel.hs` 312-321).
    The forge calls it at `Forge.hs` 657. BlockFetch calls it at
    `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/BlockFetch/ClientInterface.hs`
    255-259.
  - The queue also carries the reprocessing of blocks parked on the Limit on Eagerness or on an endorser block, and
    Peras certificates (`Types.hs` 640-654).
- **What Scarab does, as built.** `Follower.submitForged` hands the forged block to chain selection directly, under
  the selection lock. It does not use the admission queue (`BlockAdmissions`, 10 entries) that network blocks and
  reprocessing go through ([the Genesis design](../design/genesis.md)).
  - The selection worker takes that lock for one queued entry at a time and releases it after each
    (`BlockSelection`'s `consume`). So the forged block waits for the lock, held for the entry in progress, and not
    behind the entries queued, nor for room in the queue.
  - Until now that order was not classified. This section classifies it; it is not new work.
  - The entry in progress is not pre-empted. The queued entries keep their first-in, first-out order among
    themselves.
- **What it changes, observably.** Chain selection switches only to a strictly preferred chain. Between chains of
  equal length, the Praos tiebreak decides (for one issuer and slot, the higher certificate issue number first, then
  the VRF); where it does not, the chain selected first stays (`comparePraos`,
  ouroboros-consensus d6856cd1
  `ouroboros-consensus-protocol/src/ouroboros-consensus-protocol/Ouroboros/Consensus/Protocol/Praos/Common.hs` 143-163).
  From Conway, the VRF tiebreak applies only to tips at most 5 slots apart (`vrfArmed`, `Common.hs` 172-175;
  `RestrictedVRFTiebreaker 5`, `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Config.hs`
  87-93). So, when a network block at the forged block's height, on the same predecessor, is queued ahead of it (a
  deeper fork behaves alike, with a longer rollback):
  - **The final chain can differ.** From Conway, with the two blocks more than 5 slots apart, the reference keeps the
    network block and reports `didntAdoptBlock`. Scarab keeps its own block, and the network block is the one not
    selected. This is the case the restricted tiebreak is written for: a block more than the maximum delay later
    than another of its height should not win over it, since its issuer should have built on the earlier one, and
    pools that fall behind should not take blocks from those that do not (`VRFTiebreakerFlavor`'s comment,
    `Common.hs` 109-133). Here Scarab is that later issuer: its node had fetched the earlier block and not yet
    selected it. The reference keeps the earlier block by the order of its queue; Scarab keeps its own, later one, and
    the network, which has the earlier block, is likely to keep that one, so Scarab's block is likely to be orphaned
    and its node to switch once the network's chain grows longer.
  - **Otherwise the final chain is the same.** Within 5 slots, or before Conway, the tiebreak decides, and the final
    chain is the same in both, unless the tiebreak finds the two equal (one issuer, slot and issue number), where the
    chain selected first stays, as above.
  - **The way there can differ.** Where the network block wins the tiebreak, or a longer network chain is queued too,
    Scarab first adopts and announces its own block and then switches away. A follower that took the forged block
    then sees a roll forward and a rollback the reference's would not show it (one block for siblings, more for a
    deeper fork); a slower follower may never see the forged block. Its forge trace is `adoptedBlock` where the
    reference's is `didntAdoptBlock`.
  - **The timing differs** whenever anything is queued: the forged block is adopted and announced sooner, and the
    queued entries, a reprocessing of parked blocks included, wait one selection longer.
  - The changes of outcome need competing work queued ahead of the forged block: a fetched network block at the same
    height not yet selected, or a queued reselection that would activate a competing branch already stored. So they
    arise when chain selection falls behind.
- **Approval record:** asked 2026-12-16T19:46:06Z whether the adoption of the node's own forged block gets a deadline;
  the answer of 2026-12-16T19:49:55Z also put the node's own forged block ahead of network blocks in chain selection
  ([decisions register](../decisions/reference-fidelity.md)). The effects above were set out after that answer, then
  put to the owner with the order ([REF-5](../design-rules.md#ref-5)): asked 2026-12-16T20:41:25Z, confirmed in the
  answer read at 2026-12-16T20:45:25Z. The order is already how Scarab runs.
- **Tests.** Two baselines, kept apart:
  - The lanes' equivalence test compares Scarab before and after the lane refactor. Both bypass the queue, so it
    asserts equal results there.
  - A separate comparison with first-in, first-out order shows the Deviation. It holds one entry in progress, fills
    the queue, establishes that the forged block's submission is waiting for the lock, then releases the worker: the
    forged block is selected next, before the queued entries, and its submission never waited for room in the queue.
  - With the same set-up, from Conway, a network block at the same height and more than 5 slots earlier is queued:
    Scarab keeps its own block, where first-in, first-out order keeps the network block.
  - Within 5 slots, and before Conway, with a fixture whose tiebreak has a strict winner, the final chains are equal.
    A fixture whose tiebreak finds the two equal asserts, apart, that each order keeps the block it selected first.

### The node-to-client protocols are in `Serving`

- **The lane.** Local transaction submission, the transaction monitor (with the mempool), local chain sync and local
  state query are `Serving`.
  - A lane belongs to the fiber that runs a protocol, not to its code. `ChainSyncServer` serving a peer is `Critical`;
    the same server serving a local client through `NodeToClientServer` is `Serving`.
  - This changes nothing observable, so it is part of the lane typing the owner approved as an Optimisation (record
    above). The owner confirmed `Serving` for these protocols: asked 2026-12-16T20:41:25Z, confirmed in the answer
    read at 2026-12-16T20:45:25Z.
- **Local clients: trusted more than peers, unable to crash the node where possible.** The owner's confirmation set
  this requirement:
  - a local client is trusted more than a network peer: nothing it sends earns it a peer's penalty;
  - where that is possible, a local client cannot crash the node.
  - This amendment's means towards the second, not part of the owner's answer: what one local client and one query
    may use (memory, a share of the compute threads) is bounded, so that a local client cannot exhaust the process.
    How those bounds are set is part of the open design item below. A bound that refused, cut short or timed out a
    query would change its answer, so it would be a Deviation, put to the owner as a question first.
- **How the reference runs them.**
  - Each mini-protocol of a connection runs in a thread of its own: the mux forks `miniProtocolJob` for it
    (ouroboros-network 7732e7ec `network-mux/src/Network/Mux.hs` 505-507, 759-770 and 869-873). GHC's runtime
    schedules those threads preemptively.
  - The node-to-client handlers are the chain database's block server, the mempool's submission and monitor servers,
    and the state query server on a read-only forker (ouroboros-consensus d6856cd1
    `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToClient.hs`
    141-160).
  - Local connections have no limit: `AcceptedConnectionsLimit maxBound maxBound 0` (ouroboros-network 7732e7ec
    `ouroboros-network/lib/Ouroboros/Network/Diffusion.hs` 384).
  - A state query is answered in full (`handleQuery`,
    `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/LocalStateQuery/Server.hs` 79-81).
    `GetUTxOWhole` and `GetUTxOByAddress` read the UTxO in batches until its end
    (`ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Query.hs` 1126-1128 and 1155-1162),
    100,000 keys a batch by default
    (`ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/Args.hs` 109-115).
  - The reference bounds no query's cost.
- **Why Scarab needs a bound.** Fibers yield only at their own steps, on a fixed pool of compute threads. A traversal of
  the whole UTxO that does not yield holds a compute thread for its length, and a few at once can starve the rest of
  `Serving`.
- **The budget: when the work runs, never what it answers; its bounded start approved.** It is an Optimisation of
  its own ([REF-6](../design-rules.md#ref-6)), not part of the lane typing's approval: it is more than a type, since
  it changes when one client's query runs. The bounded start:
  - Heavy queries (the traversals of the UTxO, and any other query whose cost grows with the ledger) read in batches,
    as the reference does, and yield between batches.
  - A heavy query is never refused, cut short or timed out, so every query gets the reference's answer.
  - The owner approved this start: asked 2026-12-16T20:41:25Z, confirmed in the answer read at 2026-12-16T20:45:25Z.
  - Its evidence: the state query's reference suites, kept, and an equivalence test that gives the same queries, at
    the same acquired ledger point, the same answers with and without the batching, heavy queries running at once
    included. A test under load shows another `Serving` protocol, such as the transaction monitor, answering before
    the traversals finish.
- **Open design item: the full budget.** A cap on how many heavy queries run at once (which makes one client wait for
  another's traversal, as the reference never does) and the per-client and per-query bounds above are designed as
  part of the lanes' thread-priority design, not here. It is tracked as a follow-up of #1147
  ([checklist item](https://github.com/KD5UJC-XYZ/scarab/issues/1147#issuecomment-7785253826)). A budget that
  refused, cut or timed out a query would change answers: a Deviation, put to the owner as a question first; none is
  proposed.

### Enforcement: the compiler first, then a guard

Approval record: asked 2026-12-16T19:46:06Z whether the catalogue of lane edges is enforced by a check, answered
2026-12-16T19:49:55Z: by the compiler wherever types can express it, and by the next best check where they cannot
([decisions register](../decisions/code.md)).

- **The catalogue is a data file** under docs/data, provisionally lane-edges.json. It holds every edge between lanes
  and every allowed in-memory lock. Each entry has its kind, its decision (or a Gap's issue) and the suites that hold
  it.
- **The guard** is a script of preflight's, provisionally check_lanes.py. It reads the catalogue and fails preflight on
  what the compiler cannot check. Neither exists yet: both come with step 2's PR, and until then nothing checks the
  catalogue.

Edge by edge:

| Edge or rule | Kind | Enforced by |
|---|---|---|
| A critical component's log (`Log`, `Log.Accounted[F]`), metrics and traces | lossy | The compiler. Each is a nominal critical capability, constructed only in its certified interpreter's package, exposing only `tell`, `offer` and in-memory updates. A compile-negative test (`compileErrors`) gives a critical component a waiting logger and a whole queue. |
| A hand-off from a critical component to a lower lane | bounded, with a typed `Full` | The compiler. The capability exposes `tryOffer` and its typed result only, and the compile-negative test tries `offer`. |
| Forging to chain selection: the verdict on the node's own block | must-deliver; waits without a bound (Mirror); first in line (Deviation); event if still pending when the threshold's timer runs (Deviation) | The compiler confines the wait. The edge is one nominal capability that only the node's wiring constructs, so no other critical code can wait on chain selection. The guard checks the edge's entry: its decisions and the suites of section 1 to 3 above. |
| Any other must-deliver edge | must-deliver | The compiler, as above: each its own nominal capability. The guard checks that every such capability type in the sources has an entry, with a decision or a Gap's issue. The types cannot show that an edge was decided. |
| A certified interpreter's evidence | — | The guard. Each certified interpreter's entry names its non-waiting law suite, and the suite must exist. The types cannot show that a law ran. |
| General effect constraints in a critical component (`Async[F]`, `Sync[F]` and `Concurrent[F]` give `blocking`, `Queue.offer`, `Deferred.get` and locks) | — | The guard, lexically. In the critical components' sources, it refuses such a call unless the catalogue lists it ~~as an edge or an allowed lock~~ ([amended 2026-12-18](#amendment-2026-12-18-compute-off-the-pool-and-inputs): as an edge, an allowed lock, an input or a computation off the pool). Review covers what a lexical check misses. The types cannot remove these operations from a constraint a component needs. |
| An allowed in-memory lock (ADR 0028's lock around its offers) | allowed wait | The guard: listed in the catalogue, with the suite that shows it is held only for in-memory steps. |
| A heavy state query's budget (`Serving`) | not an edge | Tests: the equivalence of answers and the progress of other `Serving` protocols under load. The guard checks that each traversing query of the state query's type has an entry naming its suite. |
| The log's drain at shutdown ([ADR 0028](0028-logging-never-waits.md#amendment-2026-12-16-the-drain-at-shutdown-bounded-best-effort)) | not an edge | Tests, a child-process test among them for the exit. |

The order of the work above stands, with these additions:
- step 2 brings the catalogue and the guard, and the forged block's pending event and its tests;
- step 3 records the priority's tests with `BlockSelection`;
- step 4 brings the node-to-client budget's bounded start (batched reads that yield) and its tests; the cap and the
  per-client bounds follow the open design item above.

## Amendment (2026-12-18): compute off the pool, and inputs

Written while scoping step 2 against the code at `main`, before the catalogue and the guard exist. The forging and
voting fibers wait in ways that none of the kinds above describes, so the guard, as the 2026-12-16 amendment
defines it, would refuse code that has to stay. This amendment admits four: compute off the pool and inputs, kinds of
their own; a step's bounded watch, a must-deliver edge bounded by the step's deadline; and a lock held for in-memory
steps of bounded, not constant, length. None changes what the node does; each widens the lane typing's Optimisation
(record above), so each was put to the owner apart from it.

- **Approval record:** the owner, in the chat session doing the work of #1147: asked 2026-12-19T01:12:42Z whether to
  approve these four as part of the lane typing's Optimisation ([REF-6](../design-rules.md#ref-6)): compute off the
  pool, inputs, a step's bounded watch, and locks of bounded but varying steps; confirmed in the answer read at
  2026-12-19T16:42:33Z: approved, as Optimisations. The decisions register's row of 2026-12-19 records it, and the
  row of 2026-12-16 for the lane typing points to it.

### Compute off the pool

- **What it is.** A critical component may run a long computation with `blocking` (or `interruptible`), so that it
  does not hold one of the compute pool's few threads for its length. Today's cases are in forging: the KES key's
  signature and evolution (`Forger`'s signing, `HotKeys`' `evolveTo`), the leader check's VRF evaluation, the leader
  view's forecast across an epoch boundary (`Forger.crossed`) and the block ledger's tick (`blockLedger`, in
  `Forger.forgingLedger`), the Byron-to-Shelley handover included, which traverses the Byron ledger's UTxO in memory.
- **What an entry certifies.** The transitive effects of the exact block run with `blocking`: everything it calls,
  writes, waits on and calls back. It reads and writes nothing outside the node's memory (no file, store, socket or
  client) and waits on no lock or queue of another fiber, but for an allowed lock, which is an entry of its own.
  Where the block runs a function its caller supplies, as the leader check's VRF site does, each caller's function
  is part of the entry.
- **What it does not certify.** Anything outside the block. A lock taken around it is an entry of its own, with its
  own kind: `HotKeys`' key mutex, around signing and evolution, is also held while the evolved key is persisted and
  while a reload reads the key files, so it waits on a disk and is not an allowed lock. It is a must-deliver edge, or a
  Gap with an issue, until a decision on that lock. A test of the computation alone is no evidence about it.
- **A lock inside the block.** The allowed-lock rule above admits a lock whose holders make the same constant,
  in-memory steps. A lock inside a computation can be held for steps of bounded but not constant length: the KES
  key's JVM monitor is held for a signature, for an evolution whose iterations depend on the current and target
  periods (at most the key's remaining periods), and for the reads, copies and erasure of its state. Such a lock is
  admitted only when its entry lists every holder and the bound of each, with a suite that exercises each holder and
  checks the bound on the work it does before it releases the lock. A bound on each holder does not bound another
  caller's wait across several acquisitions, and the entry claims no such bound. Without that entry it is a
  must-deliver edge or a Gap, as any other wait.
- **What is not this kind.** A `blocking` block that reads a store or a file at any point is a must-deliver edge to
  that store or file, whatever else it computes: for example the key files' reads and writes (`HotKeySource.files`).
- **Its evidence.** Each site is an entry of the catalogue, naming the site, what the block reads (the node's memory
  only) and a suite in which it completes under `TestControl` with every outside resource stalled. The types cannot
  show that a `blocking` block keeps to memory; review checks the entry's claim.

### Inputs

- **What it is.** A critical fiber waits for its next work from another fiber, of its own lane or a lower one. The
  Leios keeper waits for an acquired closure on its subscription (`LeiosVotingRun.Voting`'s `acquired`), which the
  block pool publishes, and for a wake on its own queue; a fiber of the keeper's forwards the committed chain's changes
  (`tipChanges`, read from the signal the follower publishes as chain selection commits, a `Critical` publisher) to that
  queue. Each entry names the publisher, the consuming fiber and their lanes.
- **Where it may be received.** Only in the fiber's dispatch loop, between its steps, holding no lock and no work in
  progress. The loop receives the value and passes it to the step; the step's code is given the value, never the
  receiving capability, so it cannot receive again. A compile-negative test shows that a step that tries to receive
  does not compile. A wait inside a step, for an answer the step needs before it can finish, is not an input, whatever
  the type it waits on: it is a must-deliver edge. One form of it is bounded by the step's own clock: a watch, a
  nominal capability apart from the input, that returns the next change of a signal or the step's deadline, whichever
  comes first, and nothing else. The forger's provisional slot attempt (`Forger.provisional`) is one: with the attempt
  in hand it watches the tip and the credentials' generation, raced against the slot's onset and the slot driver's
  take of the slot. Its entry names its deadline and a test in which, with the signal's publisher stalled, the
  deadline wakes the watch and the step rechecks (the clock and its claims). The test does not require the whole
  step to end at the deadline: a recheck can wait again (after a clock set back) or forge (at the onset). The watch is given only to the steps its entry names; a bare receive inside a step stays
  refused by the compile-negative test.
- **It holds up nothing else.** The fiber's idle receive is raced with every other wake the fiber has, so an input
  that does not come never holds up ready work: the keeper takes from its acquisitions and from its wakes at once, so
  a round's timer or a tip change is handled while the block pool publishes nothing. Its test: with the acquisitions'
  publisher stalled, a timer's wake and a tip change are still handled. A deadline can be running when the input
  arrives, as an election's window can be closing, or closed, when its closure is acquired; the step handles that,
  as the keeper does.
- **The capability.** An input is a nominal capability that exposes only the receiving end: `take` (and `tryTake`),
  or the stream or signal it is read from. Never `offer`, and never the whole `Queue`. Pulling a stream adds no wait
  but for the publication itself: a stream that, once a value is published, waits on anything else before it delivers
  it (an `evalMap` that reads a store, say) is not an input. Review reads the concrete stream each entry names, and
  its suite publishes a value with every unrelated resource stalled and observes the dispatch loop receive it. The
  publisher, in its own lane, waits as its lane allows.
- **Its evidence.** The compiler, through the nominal capability and the compile-negative test. The guard checks
  that every input capability in the critical sources has a catalogue entry naming its publisher and consumer and
  their lanes, and that the critical sources reach the queue or signal only through it.

### The catalogue and the guard, with these kinds

| Edge or rule | Kind | Enforced by |
|---|---|---|
| A `blocking` or `interruptible` block in a critical component that keeps to the node's memory | compute off the pool | The guard: each such site has an entry with what it reads and its suite; a site without one is refused, as the table above refuses any `blocking`. Review checks the claim that it keeps to memory. A lock around it is an entry of its own. |
| A `blocking` block that reads or writes a store or a file | must-deliver | As the table above: its own nominal capability, and an entry with a decision or a Gap's issue. |
| A critical fiber's wait, between its steps, for its next work from another fiber | input | The compiler (a nominal capability with the receiving end only, given to the dispatch loop alone; a compile-negative test of a step that receives) and the guard (an entry with its publisher, its consumer, their lanes and the suite that delivers a value with unrelated resources stalled). Review reads the concrete stream. |
| A step's watch of a signal, raced against the step's own deadline | must-deliver, bounded by that deadline | The compiler (a nominal watch capability, given only to the steps its entry names) and the guard (an entry with its deadline and the suite in which, with the publisher stalled, the deadline wakes the watch and the step rechecks). |
| A lock held for in-memory steps of bounded, not constant, length | allowed lock | The guard: an entry listing every holder and its bound, and the suite that checks each holder's work before release. |

Every entry names a suite that exists, as the 2026-12-16 table requires of a certified interpreter's law, with one
exception: the must-deliver edge of the forged block's verdict names section 3's tests of the forged block's order,
which come with step 3, so until then that entry names the Gap's issue in their place.
