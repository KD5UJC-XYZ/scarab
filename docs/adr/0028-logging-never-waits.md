# 0028. Logging never waits: a bounded queue per sink, and a line that does not fit is dropped and counted

- **Status**: Accepted; amended 2026-12-16 and 2026-12-28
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
- ~~**The drain at shutdown is not decided by this ADR.** What happens to lines still queued or being written when
  the log closes is one open question for the owner (below). This ADR promises no delivery at shutdown, and no
  implementation of it lands before the owner's decision.~~
  ([amended 2026-12-16](#amendment-2026-12-16-the-drain-at-shutdown-bounded-best-effort): one deadline per sink, then
  what is left is dropped and counted.)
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
- **What is lost:** lines that a stalled or too-slow sink cannot take. They are counted, ~~never silently lost,~~
  ([amended 2026-12-16](#amendment-2026-12-16-the-drain-at-shutdown-bounded-best-effort): at shutdown the
  count's own summary is lost when stderr is the stalled sink) and only the lines of the sink that could not take them
  are lost.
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
    at once, the `fatal` line reaches every other sink's queue, and it is counted as dropped for stdout. ~~The test
    asserts the halt signal only; when the process exits depends on the drain decision below.~~
    ([amended 2026-12-16](#amendment-2026-12-16-the-drain-at-shutdown-bounded-best-effort): a test of a real process
    also asserts its exit.)
  - Cancellation at each step of `report` after the fault is claimed: the halt is signalled, and the `fatal` line is in
    every admitting sink whose queue had room. `report` offers the line inside the `uncancelable` region, outside
    `poll`, since offering can no longer wait.
  - A sink whose writer has room but stalls on a write: `tell` still never waits. ~~What the release does with that
    sink is tested once the drain is decided.~~
    ([amended 2026-12-16](#amendment-2026-12-16-the-drain-at-shutdown-bounded-best-effort): the release's tests.)
  - A law for every `Log[F]` interpreter: `tell` completes while its sinks are stalled. ADR
    [0029](0029-lanes-the-critical-path-never-waits.md) relies on it.
- ~~**Open question, undecided** (for the owner): the drain at shutdown. What does the log do, when it closes, with
  lines a sink accepted but has not finished writing? Any decision must meet three constraints:~~
  - (a) **The stall exit still ends with exit code 4.** So any deadline must cover the drain itself, a write in
    flight that never returns included. The 5-second bound that `Main.finishedLine` puts on the stall exit's
    `finished` line (`StallDiagnostics.bounded`) times only the enqueue once `tell` enqueues; it does not time the
    write, so it does not bound the drain.
  - (b) **A write that fails is a terminal, accounted outcome** (a full disk, a failed rotation). It counts as
    finished and is reported (`SinkReports`, #1395), never as pending.
  - (c) ~~**The reference does not wait.**~~
    ([amended 2026-12-16](#amendment-2026-12-16-the-drain-at-shutdown-bounded-best-effort): **The reference does
    not wait for its tracer's channel**; its top-level handler flushes stdout before it reports an error.) It starts
    and `link`s its writer and never joins it (hermod-tracing 3d7aeb85 `Standard.hs` 66-81; cardano-node 11.1.3 938cba99
    `cardano-node/src/Cardano/Node/Run.hs` 235-257),
    so lines still queued can be lost when it exits. Whether Scarab waits at all, bounded or not, is therefore a
    classification question.

  ~~The options:~~
  1. ~~**Do not wait:** a Mirror. Lines still queued or being written can be lost at exit.~~
  2. ~~**Wait with a deadline that covers the drain**, in-flight writes included: a Deviation. Lines left at the
     deadline are lost, and counted where a sink can still report.~~
  3. ~~**Wait without a bound:** a Deviation. A stalled sink can hang shutdown, the stall exit included, so it
     conflicts with (a).~~

  ([Amended 2026-12-16](#amendment-2026-12-16-the-drain-at-shutdown-bounded-best-effort): settled as option 2, a
  deadline that covers the drain, within constraints (a) to (c).)
- **Revisit** if a reference build drops instead of waiting (then this becomes a Mirror), or if an operator needs a
  log that never loses a line at the cost of waiting.

## Amendment (2026-12-16): the drain at shutdown, bounded best effort

The open question above is settled. When the log closes, each sink gets one deadline to write the lines it accepted.
At the deadline, the lines still queued are discarded and counted, and a write still in flight is counted as
unconfirmed. Every line a sink accepted thus ends in one of four outcomes: written, failed (terminal, reported),
discarded (counted) or unconfirmed (counted). The owner decided it in the chat session doing the work of
#1147; the record is under "Classification" below.

- **One deadline per sink, for the whole drain.** The sinks drain at the same time, each under its own deadline,
  started when the log closes. A sink's deadline covers the lines still in its queue and the write in flight. The
  default is 5 seconds, the bound `Main.finishedLine` already puts on a stall exit's `finished` line
  (`StallDiagnostics.bounded`). The drain itself is now bounded, as constraint (a) asks, so a stall exit with a
  stalled sink still ends with exit code 4.
- **Done means written or failed.** The release waits for the writers' acknowledgements, not for empty queues. A write
  that fails (a full disk, a failed rotation) is acknowledged as done: a terminal outcome, counted and reported through
  `SinkReports` (#1395), never pending, as constraint (b) asks.
  - A `PrintStream` does not throw: `println` on stdout or stderr returns even when the stream failed, and only sets
    an error flag, which stays set and so cannot say which write failed. So the stdout and stderr writers do not
    write through `System.out` and `System.err`: each writes the encoded line to a `FileOutputStream` on the
    descriptor (the `FileDescriptor` of stdout or of stderr), whose `write` throws an `IOException` for that write.
    A throw is a failed write, reported through `SinkReports` like the file's, and the next write that returns is a
    success again, as `LogRouter` reports a sink's recovery today. A write that returns is what an acknowledgement
    certifies: the bytes were handed to the operating system, not that a reader took them.
- **A stalled writer is abandoned, not cancelled.**
  - A write blocked in the operating system, such as a `println` into a full pipe nobody reads, cannot be cancelled
    on the JVM. `Sync[F].blocking` is not cancelable, so cancelling or joining the writer's fiber would wait for the
    write to return.
  - At the deadline the release therefore neither cancels nor joins that sink's writer: it leaves it, as
    `StallDiagnostics.bounded` leaves its fiber.
  - **The cutoff is one atomic step.** At the deadline the sink is closed in one update of its state: from then on
    it accepts no offer, and its writer takes no further line from its queue, even if the write in flight later
    returns. The lines still queued at the cutoff are discarded.
  - Each sink's writer writes on a daemon thread, so a writer left blocked cannot keep the process alive. The node
    exits with the exit code of how the run ended: 4 for a stall exit, a fatal error's own code (`FaultExitCode`),
    0 for a normal stop.
- **What is lost is counted and said.**
  - At the cutoff the release counts, by sink, two things apart: the lines discarded from the queue, which were not
    written, and whether a write was in flight. The in-flight line's fate is unknown: it may have been written in
    part or in whole, or may still complete after the cutoff. The summary names it as unconfirmed, not as lost.
  - It writes one summary of those counts to stderr, under a bound of its own of 1 second, in
    `StallDiagnostics.bounded`'s form: the release waits for the write and gives up at the bound, never cancelling or
    joining it. With a working stderr the summary is out before the process exits; the release never waits longer
    than the bound for it.
  - If stderr is the stalled sink, that summary is lost too, and nothing else reports those counts. This ADR accepts
    that: the process must end, and no sink is left that can take the summary.
- **Where every sink keeps up and no write fails, nothing is lost.** Every line a sink accepted is written before
  the process exits, provided each sink finishes within its deadline. A failed write is reported, as at any time. A
  sink that is making progress but does not finish in time has its queued lines discarded and its write in flight
  unconfirmed, both counted; that write may still complete before the process ends. A line a full queue refused
  when it was emitted is counted, not written, as the decision above says.

**Classification (REF-4): a Deviation, approved.**
- The reference has no drain of its tracer's channel. It starts its stdout writer under `async`, `link`s it and never
  joins it (hermod-tracing 3d7aeb85 `trace-dispatcher/src/Cardano/Logging/Tracer/Standard.hs` 66-81), and nothing in
  the node's run waits for that writer before the process ends (cardano-node 11.1.3 938cba99
  `cardano-node/src/Cardano/Node/Run.hs` 235-257). Lines still in its channel when the process ends are lost, and
  not counted. It does flush stdout, without a bound, before its top-level handler reports an error and exits with 1
  (`cardano-node/src/Cardano/Node/Handlers/TopLevel.hs` 189-195 at the same commit); that flushes the handle's
  buffer, not the channel.
- Scarab waits up to the deadline. Where the reference ends with lines unwritten, Scarab keeps writing them until
  each sink's deadline, so a slow sink that finishes in time loses nothing, and it counts and reports what it does
  lose. Option 1 above would have been the Mirror; this is option 2.
- The owner approved it in the chat session doing the work of #1147: asked 2026-12-16T19:46:06Z what the log does
  with the lines a sink accepted but has not written when the log closes (the open question above, with its three
  options), answered 2026-12-16T19:49:55Z: write them as a best effort, and drop what cannot be written
  ([decisions register](../decisions/reference-fidelity.md)). The details were then put to the owner and confirmed:
  the 5-second deadline per sink, abandoning a stalled writer, the four outcomes and the 1-second summary;
  asked 2026-12-16T20:41:25Z, confirmed in the answer read at 2026-12-16T20:45:25Z.

**Tests.** These replace the two tests above that waited for this decision.
- **A stalled stdout at a stall exit gives exit code 4.** A child JVM runs the node into a stall exit with its stdout
  a pipe the test never reads, filled first. The process exits with code 4 within the bound "What the bound covers"
  gives, measured from the trigger, and its stderr holds the summary, with stdout's counts. This test runs a real
  process, since
  `TestControl` cannot show a process ending.
- **The fatal path ends too.** The same child-process form, with a fatal error in place of the stall: the process exits
  within the same bound with the fault's own exit code. The fatal test above keeps its assertion on the halt signal.
- **A run that ends with code 0 ends too.** The same child-process form, for a run that ends with code 0, such as one
  that reaches `--shutdown-on-slot-synced`: the process exits within the same bound with code 0. A JVM that ends with
  code 0 can be held open by a thread that is not a daemon, so this is the test that shows the abandoned writer's
  thread does not keep the process alive.
- **The count of lost lines.** Under `TestControl`, a sink whose write never returns, with `n` lines queued behind the
  one in flight: the release completes at the deadline, measured from the log's closing, in virtual time, and counts
  `n` discarded and one unconfirmed for that sink. The other sinks write every line and count 0.
- **A write that returns after the cutoff.** The same, but the stalled write is released after the deadline: it
  completes, the writer takes no further line, and the counts stay as they were at the cutoff.
- **A failed write counts as done.** A sink whose writes fail, as `LogSinkFailureSuite`'s full disk, and stdout
  writing into a closed pipe: the release does not wait for the deadline on it, and the failed lines are reported
  through `SinkReports`, not counted as discarded.
- **One failure, then a success.** On the same stream, a write that fails and then one that succeeds: the first is
  reported failed, the second acknowledged as written, and the sink's recovery reported.
- **A stalled stderr.** The release still returns, at the deadline and the summary's bound; that the summary is lost
  is the expected outcome, not an error.
- **What the bound covers.** The deadline and the summary's bound bound the sinks' drain only, not the process's
  exit. The log's other finalizers keep their own behaviour: `SinkReports`' release waits at most 1 second, and the
  file's close is a blocking call with no bound of its own, which a stalled file sink could hold.
  ([Amended 2026-12-28](#amendment-2026-12-28-one-step-at-the-closing-and-one-turn-per-destination): it is waited for at
  most 1 second.) A daemon writer
  cannot keep the JVM alive, but a finalizer that waits can. The child-process tests stall stdout only, establish
  the blocked write first, then trigger the shutdown, and measure from the trigger: the exit must come within the
  drain's deadline, the summary's bound, `SinkReports`' release and a margin.

## Amendment (2026-12-28): one step at the closing, and one turn per destination

The decisions above are unchanged. This amendment settles what happens where two of their parts meet: a line offered
as the log closes, a write that returns as its sink is cut off, and two writers that lead to one place. Each was a
race the first implementation left open (#1147).

- **The sinks stop taking lines in one step.** The log's closing shuts every queue under the lock the offers of a
  line are made under. So the closing cannot split an offer: a line is offered to every sink that admits it, or, once
  the log is closing, to none. A threshold, a sampling or a full queue still keeps a line from one sink alone.
- **A write's acknowledgement and its sink's cutoff are one step each.** Whichever comes first decides. A write
  acknowledged first is written or failed, and a failure is counted and reported with its cause. A write that returns
  after the cutoff stays unconfirmed: its outcome is neither counted nor reported, so no line has two outcomes, and
  no report is offered once `SinkReports` has ended.
- **What writes to one destination takes turns there.** stdout and stderr each have one owner in the process
  (`StandardStream`): its descriptor, and the turn held for one write. The sinks write through it. What is said outside
  the log (`SinkReports`, a failed start's line, the runtime's warning and a library's line with no log open) goes
  through `System.err` at stderr's turn; a stream a program put in its place is written directly, without that turn. A
  turn is held by a thread that may block, never by a fiber that logs.
  - A log file that leads to stdout or stderr (`--log-file /dev/stdout`, or the file `>>` redirects to) is opened as any
    log file is, takes that stream's turn, and never turns over. Nor does any other path that is no regular file. A
    rotation would replace the path.
  - Two descriptors are one destination when their device and inode are the same. A character device counts only where
    its number is one terminal's: two masters of pseudo-terminals share the identity of `/dev/ptmx`, and two sessions'
    terminals that of `/dev/tty`. Destinations whose identity is not established are apart: their lines may mix, but a
    stalled one cannot hold back the other.
- **A library's line never meets a closed route.** Handing an event to the log and closing the way to it exclude each
  other, so the dispatcher behind it is released only when no thread is on its way there. Only that submission is
  exclusive: the event's line is made in the dispatcher.

**Tests.** The two races are run under `TestControl` over seeds that reach both of their ways (`LogClosingSuite`). The
child-process form also covers stdout and stderr stalled at once, stdout closed, SIGTERM, and large lines into one
pipe or file from the sinks, a log file and a failed start together (`LogExitSuite`).

**One more bound, approved 2026-12-28.** The log file's close, which had none, is waited for at most 1 second,
as the summary is. A close that fails by then raises, as before; past it only the wait is given up: the file is closed
whenever its file system answers. The reference has no file backend, so this has no counterpart there. The release's
timed waits are then the drain's deadline (5 seconds), the summary (1), `SinkReports`' release (1) and the close (1). Their
sum does not bound the whole release: the dispatcher first hands over the libraries' lines it was given, untimed. The
owner approved the bound ([recorded 2026-12-28T22:22:50Z](https://github.com/KD5UJC-XYZ/scarab/issues/1147#issuecomment-8166226613),
[decisions register](../decisions/reference-fidelity.md)).
