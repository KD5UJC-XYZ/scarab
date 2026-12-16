# 0029. Lanes: the critical path never waits, checked by the capabilities a component is given

- **Status**: Accepted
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
  - It exposes only the operations certified not to wait: a queue's `tryOffer`, never the whole `Queue` with its
    `offer`; the log's `tell`, and the `offer` of [ADR 0028](0028-logging-never-waits.md)'s `Log.Accounted[F]`.
  - Not waiting means not waiting on anything outside the node's own memory: a pipe, a disk, a socket, a client, or
    a fiber of a lower lane. A lock held only while other fibers make the same constant, in-memory steps, such as
    [ADR 0028](0028-logging-never-waits.md)'s lock around its `tryOffer` calls, is allowed, and each such lock is
    named in the catalogue below.
  - So a critical component that asks for a capability that can wait does not compile, and nothing at run time has
    to remember the rule. A compile-negative test (`compileErrors`) shows that a critical component given a waiting
    logger or a whole queue does not compile.
- **What can be non-waiting.**
  - `Ref` and atomic updates, completing a `Deferred`, `tryOffer` on a bounded queue, the clock, pure functions.
  - The log of [ADR 0028](0028-logging-never-waits.md), whose `tell` never waits on a sink.
  - The evidence is a law, run for every interpreter in its suite: under `TestControl`, with every outside resource
    stalled, the operation completes in no virtual time. An interpreter without that law gives no evidence.
- **Edges between lanes.** Every place where a higher lane hands work to a lower one is one of three kinds:
  - **Lossy:** a bounded queue taken with `tryOffer`, the loss counted and reported. Logs, metrics and traces.
  - **A bounded hand-off with a typed result:** `tryOffer` returning `Full` as a value that the higher lane handles
    (skip, defer, count). Never a wait.
  - **Must-deliver:** the higher lane needs the lower lane's answer, as forging needs its own block adopted into
    the chain database. Such an edge is named in the catalogue below. Whether it gets a deadline is decided edge by
    edge: the reference waits without a bound there (`Forge.hs` 657-659), so a deadline that changes what the node
    does is a Deviation. It needs the owner's approval first, like any other ([REF-5](../design-rules.md#ref-5)).
- **The catalogue.** The migration PRs keep a table of every edge between lanes, with its kind and the suite that
  holds it, in the design document of the first lanes PR. A must-deliver edge without a decision is a Gap with an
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
  scope (main), and the compiler as its enforcement through the `NonWaiting` given.
- **The order of the work:**
  1. [ADR 0028](0028-logging-never-waits.md)'s log, the first non-waiting capability, with its law.
  2. `Lane`, `NonWaiting` and the given instances, with forging and Leios voting moved to `Critical`, their
     equivalence tests, and the acceptance test: under `TestControl`, with the log's stdout stalled, forging and
     voting still decide every slot and election on time. The test does not hold storage: the reference's forging
     thread waits for its block's adoption, and its slot watcher runs `forge` inline, so a held chain database also
     delays the next slot there (ouroboros-consensus d6856cd1 `NodeKernel.hs` 1011-1028, `Forge.hs` 657-659). A
     test with storage held comes only with a decision on that edge.
  3. The node-to-node servers and `BlockSelection`, with their must-deliver edges listed and each decision taken.
  4. The `Serving` and `Background` components, which mostly gain a type and no new constraint.
- **What it rules out:** code on a deadline that takes a lock, a queue or a resource shared with work that can wait
  on the outside, unless that resource is non-waiting.
- **Open questions** (for the owner):
  - Should the must-deliver edge of a forged block's adoption get a deadline? That is a Deviation from `Forge.hs`
    657-659 and needs its own approval.
  - Do the node-to-client protocols belong in `Serving` or in `Background`?
  - Should the catalogue of edges, beyond the compiler's check, become a guard over a data file?
- **Revisit** if a lane's constraint blocks a Mirror the reference requires, or if measurements show that the
  lanes need threads of their own.
