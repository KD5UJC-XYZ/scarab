# 0014. A typed log: Tell of lines built from typed events, routed by namespace and severity

- **Status**: Accepted; amended 2026-12-10 and 2026-12-16
- **Date**: 2026-10-16
- **Issue**: #92

## Context

The node wrote one JSON object per line to stdout through `JsonLog`, about 50 kinds of line, each named by a string
inside the function that printed it. A line had no severity and no namespace, so an error and a per-block line
looked alike, and there was one sink: the per-block `extended` line alone reaches several GB on mainnet, and the
long runs wrapped the JVM in a shell pipe (`tee` to a file, a filter for stdout) that also kept `docker stop`'s
signal from reaching the JVM. The libraries' logs (http4s, fs2) went to SLF4J 1.7 with no backend bound and were
dropped, with the `StaticLoggerBinder` warning at every start. The devnet scenarios and the run watchers parse the
JSON lines, so their bytes must not change.

The reference (ADR 0001) is trace-dispatcher, the Haskell node's tracing (hermod-tracing
`trace-dispatcher/src/Cardano/Logging/Types.hs`): every message has a namespace and a severity (`MetaTrace`, lines
170-179; `SeverityS`, 266-277) and a machine and a human form (`LogFormatting`, 149-167); the configuration gives
per namespace a severity filter, backends and a frequency limit, looked up from the longest prefix
(`Configuration.hs` 420-425); the limiter passes at most so many messages per second (`FrequencyLimiter.hs` 48-88).

## Decision

- **Events are typed, lines are built only from them.** `Traced[E]` (a type class; instances in the companions of the
  node's event types, and in `Traced`'s for the event types of other modules) gives the `Line` of an event: its
  `EventKind`, its severity and its JSON fields. `EventKind` is a closed enum: each case names the namespace
  (`Area.Kind`, two closed levels) and the usual severity, and the JSON `event` name is the case name with a
  lower-case initial. `Line`'s constructor is private to the log package, so nothing logs an untyped line, and an
  instance matches on its event type, so a new case does not compile until it has a line. `NodeEvent` is the closed
  type of the node's own lines (start, stop, the state dump, the mirror check, the inbound and local-socket
  connections, the libraries' lines, ...).
- **The capability is cats-mtl's `Tell`.** `type Log[F[_]] = Tell[F, Line]`, given through `using`; `LogRouter` is
  the interpreter and `IO` appears only in `Main` and the tools. A test collects the lines with any `Tell`.
- **Routing as trace-dispatcher, with a count for the limit.** Sinks are stdout, stderr and a size-rotated file, each
  ~~JSON or human~~ JSON, human or the reference's format ([amended 2026-12-10](#amendment-2026-12-10-the-references-line-format-to-become-the-nodes-own)). Per sink and namespace a `Threshold` (a severity, or `Silence`) and a sampling (one line in `N`),
  looked up from the most specific namespace that sets them. The sampling is a count, not a rate: the lines kept do
  not depend on timing (two runs of a chain keep the same lines, a test can say which), and during a sync one
  `extended` line in `N` is a readable rate whatever the speed. The configuration is on the command line
  (`--log-*`), not the configuration file's `TraceOptions`, whose namespaces are the Haskell node's.
- **Defaults are the old log**: every line, JSON, on stdout. The JSON is `JsonLog`'s byte for byte, held by a
  golden of one line per event (`fixtures/log/golden.jsonl`), which also checks that the samples cover every case
  of every event type and every kind.
- **SLF4J 2.0 with the node's own provider.** `LibraryLogs` implements `SLF4JServiceProvider` (found by
  `ServiceLoader`) and turns each library line into a `NodeEvent.Library` (`Library.Slf4j`, the SLF4J level as
  the severity) sent to the same sinks. slf4j-simple, Logback or Log4j 2 would each be a second logging pipeline
  with their own outputs and configuration; the provider is about 60 lines. The 2.0 API replaces the 1.7.36 that
  log4cats and log4s bring (their calls are kept by 2.0), because 1.7's binding is a class with static members,
  which Scala does not express directly. SLF4J's `LoggerFactory` is static, so the route from it to the log is one
  `AtomicReference` that `LogRouter.resource` sets and clears: the only global state of the log, and documented
  there. The cats-effect runtime's CPU starvation warning (`IOApp.onCpuStarvationWarn`, also called from static
  code) takes the same route as a `Node.CpuStarvation` event.
- **Writes are serialised.** ~~One lock over all sinks, a line written before `tell` returns, as `println` was:~~
  ([amended 2026-12-16](#amendment-2026-12-16-logging-never-waits)) lines
  are whole and in the same order everywhere, ~~and the last lines of a run are out before the process exits~~.

## Consequences

- An event's name, namespace and severity are checked by the compiler; the documentation's catalogue
  (`docs/running/logging.md`, "Log events") is checked against the enum by `LogDocsSuite`.
- Three lines differ from `JsonLog`'s, on purpose: the `kind` of an `error` whose error is a case without fields is
  its name (it was the empty string, `getSimpleName` of an anonymous class); `stateDump` has an `at` like every other
  line; and there are new lines (`verificationCache`, which was a text line on stderr, and `slf4j`). The http4s
  server now logs one `slf4j` line at start ("service bound").
- The long-run scripts can drop the shell pipe and `exec` the JVM (running.md, "Logging").
- The usual severity of each kind is the node's own choice: the Haskell node's per-message severities (cardano-node
  `Cardano/Node/Tracing/Tracers/*.hs`) were not compared one by one; the levels, the namespaces, the lookup and
  the limiter are what is mirrored.
- Not mirrored: deeper namespaces, detail levels, privacy, the forwarder to `cardano-tracer`, EKG, ~~the Haskell
  node's JSON shape (`ns`, `sev`, `data`)~~ ([amended 2026-12-10](#amendment-2026-12-10-the-references-line-format-to-become-the-nodes-own): written as the format `cardano`) and its
  configuration keys. ~~A sink that cannot be written (a full disk)
  fails the run as `println` did.~~ (Since #1395 a sink that cannot be written drops the line and reports it through
  `SinkReports`, as [ADR 0028](0028-logging-never-waits.md)'s context says.) Revisit when a tool that reads the
  Haskell node's trace format must read ours, or
  when per-event detail levels are needed.

## Amendment (2026-12-10): the reference's line format, to become the node's own

The case this ADR named for revisiting has come: the reference's evaluation tools must read Scarab's log
(#1742).
- `locli` analyses the benchmarking team's cluster runs. It reads trace-dispatcher's envelope and 25 of the
  reference's namespaces (cardano-node 2d43d1c5 `bench/locli/src/Cardano/Unlog/LogObject.hs` 159-330).
- The Leios feasibility report's instruments are SQL over `ns` and `data`.

Neither reads this ADR's JSON line. The owner decided, in the chat session doing the work of #1742 (2026-12-10),
that the reference's format becomes the node's own, starting with an opt-in format.

- **A third format, `cardano`** (`--log-stdout`, `--log-stderr`, `--log-file-format`), written from the same typed
  `Line`s.
  - The line is trace-dispatcher's `MachineFormat` line: `at`, `ns`, `data`, `sev`, `thread` and `host`.
  - `ReferenceName` places every `EventKind`, by an exhaustive match. A kind whose line is the reference's trace
    (its severity and every field it writes) has the reference's namespace, and the reference's `kind` heads its
    `data`. Every other kind is written under `Scarab.<Area>.<Kind>`.
  - The first kinds placed are the forging loop's (`Forge.Loop.*`). The others follow as #1742 aligns them.
  - A golden (`fixtures/log/golden-cardano.jsonl`) holds the samples in this format. A test holds the reference's
    fields of each placed kind, and another the six keys of the envelope.
- **A line's time in every format is read where the line is emitted**, before it waits for the log's lock, as
  trace-dispatcher reads it (the libraries' lines and `cpuStarvation`, handed to one sequential `Dispatcher`, when it runs them); it was read once the line held the lock, so a line behind a slow sink was stamped late.
  A line held to be written later keeps the time it was made, as before.
- **The JSON format above is kept for now.** It stays the default while the repository's parsers (the devnet
  scenarios, the run watchers, the monitoring) move to the reference's format. Then that format becomes the
  default, and the JSON format is retired.
- **Still Scarab's own, for now:**
  - the two-level namespaces that `--log-severity` and `--log-every` name;
  - the command-line configuration in place of `TraceOptions`;
  - the missing detail levels;
  - the missing forwarder to `cardano-tracer`.

  #1742 tracks each.

## Amendment (2026-12-16): logging never waits

The serialised write above let one stalled sink stop every fiber that logs. It did so to pool1 on 2026-11-27
(#1147). [ADR 0028](0028-logging-never-waits.md) replaces it. `tell` offers the line to each sink's own bounded
queue and never waits on a sink. The offers are made under a lock held only for them, which keeps the lines in the
same order in every sink. Each sink has its own writer. A line a full queue cannot take is dropped for that sink and
counted. ~~What the log does with lines still queued or being written at shutdown is undecided, an open question
for the owner in ADR 0028.~~ At shutdown each sink has one deadline to write the lines it accepted. At the deadline
the lines still queued are discarded and counted, and a write still in flight is counted as unconfirmed
([ADR 0028, amendment of
2026-12-16](0028-logging-never-waits.md#amendment-2026-12-16-the-drain-at-shutdown-bounded-best-effort)). Lines keep
the time they were emitted, and are whole, except where the process exits while one is being written, or where a
write fails after part of the line was written (a file that fills during the write): that line is then `failed`, and
reported.
