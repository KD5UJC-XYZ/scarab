# 0028. Logging never waits: a bounded queue per sink, and a line that does not fit is dropped and counted

- **Status**: Accepted
- **Date**: 2026-12-16
- **Issue**: #1147

## Context

[ADR 0014](0014-typed-log.md) serialises the writes: one lock over every sink, a line written before `tell`
returns. `LogRouter.tell` holds that lock while each admitted sink writes, and the stdout sink's write is a blocking
`println` (`LogRouter.scala`, `tell` and `output`). A sink that stops taking lines therefore stops every fiber that
logs, and `FatalReporter.report` signals the halt only after the `fatal` line has been written
(`poll(log(fault)).guarantee(halt(fault))`), so a stalled log also holds back the node's stop.

That happened on 2026-11-27 to pool1 on the Leios testnet. Docker Desktop's engine hung, and the container shim
stopped reading the node's stdout. At 16:06:35Z the 64 KiB pipe filled. One thread blocked in
`System.out.println` and 103 threads waited on the log's lock. The node did nothing more: 0% CPU, no allocation, no
GC. It missed every vote and a leader slot until the pipe drained
([#1147](https://github.com/KD5UJC-XYZ/scarab/issues/1147#issuecomment-7226327698)). Part 1 of #1147, a failed
write raising into the fiber that logged, was fixed in #1395. A sink that can no longer write now drops the line
and reports it through `SinkReports`. A sink that only stalls is part 2, this ADR.

The reference does not write on the caller's thread either. trace-dispatcher's stdout backend hands each formatted
message to a bounded channel, and a thread of its own (`StdoutTrace`) writes it. The reference's backends are
stdout, the forwarder to `cardano-tracer`, EKG, datapoints and Prometheus. It has no file backend (hermod-tracing
3d7aeb85, trace-dispatcher 2.13.0, `trace-dispatcher/src/Cardano/Logging/Types.hs` 372-378).
- `standardTracer`'s `output` calls `writeChan` on the channel (`trace-dispatcher/src/Cardano/Logging/Tracer/Standard.hs`
  45-54).
- `startStdoutThread` creates the channel with `newChan 2048`, starts the writer under `async` and `link`s it
  (`Standard.hs` 66-71).
- `stdoutThread` takes each message, writes it with `putStrLn` and flushes (`Standard.hs` 75-81).
- The channel is unagi-chan's `Control.Concurrent.Chan.Unagi.Bounded`. Its `writeChan`, as its documentation
  states, may block once the channel holds `size` elements and blocks from `2 × size`, `size` being the argument
  rounded up to a power of two. Here that is from 2048 to 4096 lines.

`Standard.hs` is byte-identical at the next trace-dispatcher patch release, which the #1147 incident analysis cited.

So under a stalled stdout the reference also stops a thread whose enabled traces reach stdout, after 2048 to 4096 buffered lines; on Musashi, as in the incident, the root routing sent every enabled trace to stdout, forging and voting included. That gives it seconds to
minutes of headroom on a slow or briefly stalled reader, where Scarab stops at once. Neither keeps forging or voting
through a stall that lasts.

## Decision

Logging never waits on a sink. Nothing that logs waits for a line to be written, whatever the sinks do.

- **A bounded queue and a writer per sink, filled by the fiber that logs.**
  - `tell` reads the line's time and thread where it is emitted, as now (ADR 0014, amendment of 2026-12-10). For
    each sink that admits the line, it hands the line to that sink's queue with `tryOffer`.
  - Each sink (stdout, stderr, the file) has its own queue of 2048 lines, the reference's channel size, and its own
    writer fiber. The writer renders the line in its sink's format and writes it with `Sync[F].blocking`, as now.
    Rendering leaves the fiber that logs.
  - The offers of one line to its sinks are made under a lock held only for those `tryOffer` calls: no rendering,
    no write, nothing outside the node's memory. That keeps ADR 0014's guarantee that the lines kept are in the
    same order in every sink. A fiber that logs can wait for that lock only while another fiber makes its offers.
  - There is no queue in front of the sinks. A line is lost only for a sink whose own queue is full. A sink that
    stalls fills only its own queue, and the other sinks keep every line, where today one sink holds them all.
- **A line that does not fit is dropped and counted.**
  - When a sink's queue is full, `tell` drops the line for that sink and counts it.
  - The count rides on the next line the sink's queue accepts, and its writer writes a line saying how many were
    dropped just before that line. The notice never takes a slot of its own, so it can never displace a line. It
    is a new event of ADR 0014's catalogue, written under `Scarab.*` in the `cardano` format.
  - A counter, by sink, shows the drops while they happen.
  - A failing sink's reports keep their own path (`SinkReports`, #1395), so a sink both failing and full is
    reported once for each cause.
- **The fatal line, then the halt, as now.** `FatalReporter.report` keeps its order: the `fatal` line, then the halt
  signal, under `uncancelable`. Offering the line no longer waits, so a stalled log can no longer keep the node from
  stopping, and the line is in every sink whose queue had room before the halt can cancel anything.
- **Release waits for acknowledged writes, except on the stall exit, whose bound stays.**
  - Each writer counts the lines it has finished writing. When the log closes, it waits until every writer has
    finished every line it took, not only until the queues are empty. A line taken but still being written counts
    as unfinished.
  - The one bound that exists today stays as it is. On a stall exit, the final `finished` line is written under
    `StallDiagnostics.bounded` with a limit of 5 seconds (`Main.finishedLine`), so `--stall-exit-after` still ends
    the process with exit code 4 when the log is stalled.
  - The reference does not wait for its writer at shutdown. trace-dispatcher starts the stdout writer under `async`
    and `link`s it, and never joins it (`Standard.hs` 66-81). cardano-node starts the tracers in `initTraceDispatcher`
    and runs `handleSimpleNode` last, and nothing in `Run.hs` waits for the writer after it (cardano-node 11.1.3
    938cba99 `cardano-node/src/Cardano/Node/Run.hs` 235-257). Lines still in its channel when the node ends are not
    waited for.
  - Giving up at a bound anywhere else would lose a line that no queue refused: a line accepted into a queue with
    room, whose write then stalls. The approval of this ADR covers a full queue only. So a bounded release beyond
    the stall exit is an open question for the owner, to be classified against the reference first. Until then the
    release waits for every acknowledged write there, as it does today.
  - The guarantee, scoped: every line a sink accepted is written before the process exits, except a line still
    unwritten when the stall exit's 5 seconds run out. A line a full queue refused is counted, not written.
  - If a wider bound is approved, it reports by sink the lines not confirmed written, on stderr, best effort:
    stderr may itself be the stalled sink.
- **A caller that must know asks for the outcome, by type.**
  - `Log[F]` stays ADR 0014's `Tell[F, Line]` and returns `Unit`. Every caller gets that, and the type promises it
    never waits.
  - The few callers whose next step depends on whether the log took the line get `Log.Accounted[F]`. Its `offer`
    takes a pure value for each outcome:
    `offer[A](line: Line)(queued: A, dropped: Dropped => A): F[A]`.
    The call site states what a drop means. There is no returned value to throw away with `*>`. The handlers are
    pure values, not effects, so the certified operation ends when it produces the outcome. What the caller does
    next is checked by the capabilities it is given, not by the log.
  - `Dropped` names the sinks whose queues were full, a non-empty list. A line some sinks took and others refused
    is `Dropped` for those others. The caller learns this when `offer` returns, without waiting for any write.

## Consequences

- **Classification (REF-4): a Deviation, approved.**
  - When a sink's queue has room, Scarab mirrors the reference: the line goes to a bounded queue and a writer of its
    own writes it.
  - When a sink's queue is full, the reference's caller waits, and Scarab drops the line for that sink, counts it and
    says so. That is the only case in which a line is refused when it is emitted, and only for that sink.
  - The count line and the counter are Scarab's own.
  - The owner approved this Deviation in the chat session doing the work of #1147: asked 2026-12-16T18:32:14Z
    whether to drop log lines when a sink's queue is full rather than wait, a Deviation from trace-dispatcher's
    blocking queue, answered 2026-12-16T18:45:34Z: approved, to be written as an ADR
    ([decisions register](../decisions/reference-fidelity.md)).
- **What is lost:** lines that a stalled or too-slow sink cannot take. They are counted, never silently lost, and
  only the lines of the sink that could not take them are lost.
- **What is kept:** the order of the kept lines in every sink; the time each line is stamped with; and every line
  while the sinks keep up. Under no backpressure each sink's bytes are what they are today, held by
  `fixtures/log/golden.jsonl` and `fixtures/log/golden-cardano.jsonl`.
- **What changes for a reader:** `tell` returning no longer means the line was written. Under no backpressure, a
  line comes out a little after `tell` returns, as it does in the reference.
- **Amends [ADR 0014](0014-typed-log.md):** its decision "Writes are serialised" (amendment of 2026-12-16 there).
- **Tests:**
  - Under `TestControl`, a sink whose write never returns: `tell` completes in no virtual time, the other sinks get
    every line in the same order, and the count line follows once the sink takes lines again.
  - A fatal error with stdout's queue filled first: the halt is signalled (the fault is reported to the run's owner)
    at once, the `fatal` line reaches every other sink, and it is counted as dropped for stdout. Signalling the halt
    and the process exiting are asserted apart. The process exits once stdout's writer finishes the lines it
    accepted. While that writer stays stalled, the release waits, under the open question below.
  - Cancellation at each step of `report` after the fault is claimed: the halt is signalled, and the `fatal` line is in
    every admitting sink whose queue had room. `report` offers the line inside the `uncancelable` region, outside
    `poll`, since offering can no longer wait.
  - A sink whose writer has room but stalls on a write: the release waits for it, and `tell` meanwhile still never
    waits.
  - A law for every `Log[F]` interpreter: `tell` completes while its sinks are stalled. ADR
    [0029](0029-lanes-the-critical-path-never-waits.md) relies on it.
- **Open question** (for the owner): beyond the stall exit's existing 5-second bound, may the release give up on a
  stalled write at a bound, losing a line that a sink accepted? This includes the fatal path, where the halt is
  signalled at once but the process exits only when the stalled write finishes. The reference does not join its
  writer at shutdown (`Standard.hs` 66-81, `Run.hs` 235-257). It is to be classified against the reference first;
  until then the release waits.
- **Revisit** if a reference build drops instead of waiting (then this becomes a Mirror), or if an operator needs a
  log that never loses a line at the cost of waiting.
