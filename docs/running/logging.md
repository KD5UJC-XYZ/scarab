<!-- SPDX-License-Identifier: Apache-2.0 -->
# Logging

Part of [Running the node and the devnet scenarios](../running.md).

## Logging

Every line the node writes is a typed event (roadmap J3a, [#92](https://github.com/KD5UJC-XYZ/scarab/issues/92);
[ADR 0014](../adr/0014-typed-log.md)): it has a kind, a **namespace** `Area.Kind` (`Chain.Extended`) and a
**severity** (`Debug`, `Info`, `Notice`, `Warning`, `Error`, `Critical`, `Alert`, `Emergency`, the levels of the
Haskell node's trace-dispatcher). The JSON line is `{"event": ..., "at": ..., <fields>}`, the `event` being the
kind's name (`extended`); the catalogue below lists every kind. `at` is when the line is emitted, read where it is
emitted, as trace-dispatcher reads it, so a line can follow a line of a later time. The libraries' lines (`Library`)
and `cpuStarvation` are the exception: they reach the log through one sequential `Dispatcher` and are stamped when it
runs them, after the lines handed to it before them have been offered (#1742). The lines of a slot the forger leads are held until the slot's outcome is final (#1101): each keeps the
time it was made, and a slot's lines can follow lines of later times. Under the release builds the node builds a
block it leads up to 50 ms before its slot and hands it over at the slot's onset ([block production](../architecture/block-production.md)):
its lines, `startLeadershipCheck` to `forgedBlock` and Scarab's `forged`, come before the onset, at the times their
steps ran, so `locli` reads its leadership check as started before the slot. While the wall clock runs forward,
`adoptedBlock` and what follows come no earlier than the onset and a leadership check no more than 50 ms ahead of it
(a clock set back can make either come earlier); `devnet.py pool --observability` fails a run where one does not
(#1742). **Without a `--log-*` flag**, under `follow`, every line of the node
goes, as JSON, to stdout, except that the libraries' lines (`Library`) and the forging loop's (`Forge`, as the reference's default `Forge.Loop` setting) go from `Info` up, the Genesis traces the reference's mainnet configuration leaves out (all but `peerStarvedUs`, see [Genesis traces](#genesis-traces)) go from `Notice` up, so not at all, and nothing goes to stderr. Under `run`, stdout writes the reference's format instead, with the thresholds of the configuration file's `TraceOptions` ([flags.md](flags.md#run-the-command-line-of-cardano-node-run)). The scenarios of `devnet.py` and the run watchers parse
these lines; the field names and values are fixed by a golden (`fixtures/log/golden.jsonl`, `LogGoldenSuite`).

| Flag | Default | Meaning |
|---|---|---|
| `--log-stdout json\|human\|cardano\|off` | `json` under `follow`, `cardano` under `run` | the stdout sink and its format |
| `--log-stderr json\|human\|cardano\|off` | `off` | an error stream on stderr; it lets through `Warning` and above unless a `--log-severity stderr:...` says otherwise |
| `--log-file <path>` | off | a log file, appended to (a restart continues it) and rotated by size: at `--log-file-size` it becomes `<path>.1`, the older ones move up to `<path>.<keep>`, and a new `<path>` starts. A path that leads to stdout or stderr (`/dev/stdout`, or the file a stream is redirected to) takes turns with that stream and never turns over, nor does any other path that is no regular file. To send stdout to the log file itself, use `>>`: with `>` stdout keeps its own place in the file and overwrites what the log file's sink appended |
| `--log-file-format json\|human\|cardano` | `json` | with `--log-file` |
| `--log-file-size N[K\|M\|G]` | `100M` | with `--log-file`: the size at which the file turns over (powers of 1024, at least `1K`); a line is never split |
| `--log-file-keep N` | `10` | with `--log-file`: rotated files kept |
| `--log-severity [<sink>:]<namespace>=<Severity\|Silence>` | under `run`, for stdout and the log file, the configuration file's `TraceOptions` ([flags.md](flags.md#run-the-command-line-of-cardano-node-run)); under `follow`, and for stderr under `run`, everything but `Library` and `Forge`, which are `Info`, the Genesis traces the reference leaves out, which are `Notice`, and the [block diffusion](#block-diffusion) lines, which are `Warning` (stderr: `Warning`) | repeatable: the least severity `<sink>` (`stdout`, `stderr` or `file`; every sink without the prefix) lets through for `<namespace>`; `Silence` lets nothing through |
| `--log-every [<sink>:]<namespace>=N` | `1` | repeatable: `<sink>` keeps the first line of every `N` of `<namespace>` (one count for the namespace named) |

A namespace is `*` (everything), an area (`Node`, `Chain`, `Ledger`, `Rules`, `Net`, `Mempool`, `Forge`, `Storage`,
`Library`) or `Area.Kind` as in the catalogue. A setting applies to a namespace and everything below it unless a
longer one sets the same thing: `--log-severity Chain=Warning --log-severity Chain.EraTransition=Info` keeps the era
transitions and the warnings of `Chain`. This is how trace-dispatcher looks its options up (the namespace, then each
shorter prefix). A namespace that does not exist, a sink or severity that does not exist, or a file option without
`--log-file` is refused at start with a `ConfigError`. A setting for a sink that is off does nothing.

A sink that cannot take a line (a full disk, a log file that cannot be turned over, stdout a closed pipe) drops it,
and the node goes on: logging never stops what logged. The first failure of a streak is written to stderr directly,
with its cause, as `scarab: the log's file sink ...`, and when the sink takes a line again (or the log closes) another
line there says how many lines it dropped. These reports are written by a writer of their own, so a stderr that blocks
holds neither the node nor its shutdown: reports that cannot wait are counted, and the count is written after the next
one. The file is opened again for the next line, so it recovers once the disk has room or the rotation can move its
files. A sink that only stalls holds nothing up either ([logging never waits](#logging-never-waits)).

The human format is `[time][namespace](Severity) event key=value ...` (trace-dispatcher's without the host and the
thread):

```
[2026-10-16T14:48:18.570284Z][Chain.Reconnecting](Warning) reconnecting reason=unavailable: connect 127.0.0.1:9: Connection refused attempt=2
```

A string value is written as it is, and any other value as compact JSON. A field name with white space in it
(`current slot`) is written quoted, as Haskell's `show` writes a string. So is a field name or a string value with a
control character (`Cc`: C0 such as a newline, a carriage return, a tab, or the escape that starts a terminal sequence;
DEL; or C1), a Unicode format character (`Cf`, such as bidirectional overrides and isolates U+202A–U+202E,
U+2066–U+2069, or supplementary-plane format controls), or a Unicode line or paragraph separator (`Zl` U+2028, `Zp`
U+2029). `show` escapes each of them (`\n`, `\ESC`, `\DEL`, `\155`, `\8238`, `\8232`), and every other character above
DEL, so no top-level field name or string value holds a control, format or separator character raw. A control, bidirectional or separator character
in a peer's text, such as a handshake refusal's, can therefore neither start a line of its own, reorder what a viewer
shows, nor reach the terminal that shows the log (#1153, #1825). A top-level string value with none of those characters
is written as it is:

```
[2026-12-16T12:00:00Z][Chain.Reconnecting](Warning) reconnecting reason="handshake: handshake refused: Refused(14,a\nb\ESC[2J)" attempt=1
```

Before the log is open or after it closes, unrouted SLF4J warnings/errors and runtime warnings written to stderr by
`LibraryLogs` pass their text through the same escaping function so control, format and separator characters do not
reach stderr raw either (#1825).

The escapes are base's `showLitString`, so `read` gives the text back: base 4.18.3.0 `GHC/Show.hs` 375-401 and
425-437, of GHC 9.6.7, the compiler cardano-node 11.2.4 names (`nix/haskell.nix` 26); GHC 9.10.3 has the same
definitions. A string inside a value that is not a string (an object, a list) is escaped as JSON escapes it instead. The reference writes such a text through `show`
as well: its human format writes an event's `forHuman` text, or the event's machine object as JSON when it has none
(hermod-tracing 3d7aeb85, `trace-dispatcher/src/Cardano/Logging/Formatter.hs` 92 and 204-208), and the handshake's
`forHuman` writes the message through `show` (ouroboros-network f4bf3dd0,
`ouroboros-network/tracing/Ouroboros/Network/Tracing.hs` 69-70).

The libraries' own logs (http4s, fs2) go through SLF4J to the node's SLF4J backend (`LibraryLogs`, slf4j-api 2.0)
and from there to the same sinks as `slf4j` lines, namespace `Library.Slf4j`, with the library's level as the
severity and the logger name in `logger`. There is no "no SLF4J providers" (formerly `StaticLoggerBinder`) warning.
Without a setting for them, these lines go through from `Info` up ([#112](https://github.com/KD5UJC-XYZ/scarab/issues/112)):
a library's `Debug` (dnsjava's lookups, the native loader's search) is not formatted at all. This is the fallback when
no `--log-severity` covers `Library.Slf4j`, as the Haskell node's default configuration keeps its root at `Notice`
and lowers chosen namespaces only (cardano-node 11.1.3, `Cardano/Node/Tracing/DefaultTraceConfig.hs`). Any setting that covers them
replaces it: `--log-severity Library=Debug` (or `Library.Slf4j=Debug`, or `*=Debug`) lets them through on every
sink, `--log-severity file:Library=Debug` on the file only.

**A long run without a shell pipe.** The long runs used to pipe stdout through `tee` (everything to a file) and a
filter (stdout without the per-block `extended` lines but one in 1000). The node does both itself now, so the run
script can `exec` the JVM: it is then the container's process, `docker stop`'s SIGTERM reaches it, and the shutdown
snapshot is written (with a pipe, the signal goes to the shell and the JVM may be killed before it).

```sh
#!/bin/sh
# run.sh: the node is the container's process; no pipe
exec java -XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges -Xms3g -Xmx3g -XX:+UseG1GC -XX:MaxGCPauseMillis=20 \
  -cp "$(cat /work/node/target/runtime-classpath.txt)" xyz.kd5ujc.scarab.node.Main follow \
  --config /data/config/config.json --topology /data/config/topology.json --db /data/db \
  --log-file /data/sync.jsonl --log-file-size 256M --log-file-keep 20 \
  --log-every stdout:Chain.Extended=1000
```

This is a class path run in the JDK image. The release image's entry point already execs the JVM, through its
launcher, which takes JVM options differently ([launcher.md](launcher.md)).

`docker logs` (and the monitoring agent, [ops/monitoring](../../ops/monitoring/README.md)) then sees every line but
999 of each 1000 `extended`, and `/data/sync.jsonl` with its rotated files holds everything.

### Logging never waits

Nothing that logs waits for a line to be written ([ADR 0028](../adr/0028-logging-never-waits.md), #1147). Each sink
(stdout, stderr, the file) has a queue of its own, of 2048 lines (the size of the reference's channel), and a writer of
its own that writes its lines in order; the lines a sink keeps are in the same order as in every other sink. A line
comes out a little after it is logged, as in the reference.

- **A sink that falls behind drops lines, and says how many.** When a sink's queue is full (stdout a pipe nobody reads,
  a terminal that stalls), the sink drops the line, and only that sink: the others keep every line. In that sink, the
  next line its queue takes is preceded by a `logLinesDropped` line with the count, whatever the sink's
  `--log-severity` and `--log-every`. When that line's write fails, its count is carried forward to a later
  `logLinesDropped` line of the sink, or to the summary at the end; a `logLinesDropped` line still being written when
  the sink is cut off is reported there as a write in flight, which may or may not have reached the sink, and its count
  is not added to the summary's. The counter `scarab_log_dropped_total{sink}` ([metrics](metrics.md)) shows the
  drops while they happen. Where this node drops, the reference's caller waits for room in its channel.
- **At the end of a run, each sink has 5 seconds to write the lines it took.** A sink that keeps up writes every one
  of them before the process exits. At the deadline, a sink that has not finished is cut off: the lines still in its
  queue are discarded, a line it was writing is left unconfirmed (it may have been written in part or in whole), and
  its writer is left behind, so the process still exits with its exit code (4 after a stall exit, the fault's after a
  fatal error). One line on stderr then says, by sink, what was left unwritten, waited for at most 1 second; nothing is
  said when nothing was left. Its count of dropped lines not yet said includes those a discarded line was to say. When
  stderr is itself the stalled sink, that line is lost too. A write that fails is reported as any failure is, and does
  not hold the end up. A line logged once the run's end has begun is no longer taken by any sink, and is not counted as
  dropped: no queue was full. The sinks stop taking lines at one moment, so the end does not split a line between them; a
  threshold, a sampling or a full queue still keeps a line from one sink alone.
  Everything the node writes on stderr (the stderr sink's lines, the reports, a failed start's line, a warning with no
  log open) is written one line at a time, so none breaks into another; when stdout and stderr are one destination (one
  file, pipe or terminal, as `2>&1` makes them), the stdout sink's lines take their turn with them too. Where the two
  are not known to be one, which includes a redirect to `/dev/tty`, long lines may break into each other, and
  stdout never waits on stderr nor stderr on stdout.
  The line a failed start writes on stderr (`scarab: ...`), and the runtime's starvation warning when no log is open, are
  waited for at most 1 second each, so a stderr nobody reads does not keep the process from its exit code either; nor does
  a log file whose close does not return, waited for as long. For the
  failed start's line cardano-node waits without a bound: an approved Deviation ([decisions](../decisions/reference-fidelity.md)).

```
scarab: the log closed with lines unwritten: its stdout sink 2048 queued lines discarded, a line in flight unconfirmed
```

### The reference's format

`cardano`, the third format, writes each line as the reference writes it with its `MachineFormat`, so that the
reference's evaluation tools read Scarab's log: `locli`, which analyses the benchmarking cluster's runs, and the
instruments of the Leios feasibility report (#1742).

```
{"at":"2026-10-16T12:00:00.000000Z","ns":"Forge.Loop.NodeNotLeader","data":{"kind":"TraceNodeNotLeader","slot":8},"sev":"Info","thread":"41","host":"pool-1"}
```

The keys are trace-dispatcher's six and no others (the envelope cardano-node's `bench/trace-schemas/TraceMessage.schema.json`
describes): `at` as in the JSON format (the time the line is emitted, read where it is emitted; the libraries'
lines and `cpuStarvation` excepted, as above), `ns`, `data`, `sev` the severity, `thread` the JVM thread that emitted the
line (for the libraries' lines and `cpuStarvation`, the thread the `Dispatcher` runs them on), and `host` as trace-dispatcher names it: the value of `TRACE_DISPATCHER_LOGGING_HOSTNAME` where it is set, else
the machine's name up to its first dot. The host is read once when the log opens, and only when a sink uses this
format (`unknown` where the machine's name cannot be read). The reference's `thread` is the Haskell thread that emitted
the line, one per peer's protocol among others; a JVM thread runs many fibers, so Scarab's does not tell them apart
(#1742).

A kind whose line is the reference's trace of that name, with the reference's severity and every field the reference
writes, is written under the reference's namespace, and its `data` starts with the reference's `kind`. These are the
forging loop's lines today: `startLeadershipCheck` to `adoptedBlock` above, but `forgedInvalidBlock`, whose `reason`
is Scarab's own, under `Forge.Loop.<Name>` with the `kind` `Trace<Name>`; the lines of a block's way through the
node ([block diffusion](#block-diffusion)) and `resourceStats`, under the reference's (`ChainSync.Client.DownloadedHeader`,
`Resources` and so on); the lines of [transactions and the ledger](#transactions-and-the-ledger) (`Mempool.AddedTx`,
`LedgerMetrics` and so on); the lines of [the LeiosFetch client](#the-leiosfetch-client) (`LeiosFetch.Client.BlockArrived` and so on); the mux counters of the 11.2 build, `muxCountersRemote` and `muxCountersLocal`, under
`Net.Mux.Counters.Remote` and `Net.Mux.Counters.Local`; and the two lines of `run`'s sync limit, `shutdownArmedAt` and `requestingShutdown`, under
`Shutdown.ArmedAt` and `Shutdown.Requesting`. Every other kind is written under
`Scarab.<Area>.<Kind>` (`Scarab.Chain.Extended`), its `data` its fields alone, so that a tool reading the
reference's namespaces never takes a line of Scarab's for one of the reference's. A kind moves to the reference's
namespace when its line is aligned with the reference's (#1742). The severity and sampling flags name Scarab's
namespaces in every format. `fixtures/log/golden-cardano.jsonl` holds the line of every sample in this format.

This format is to become the node's own: the repository's parsers move to it, it becomes the default and the
JSON format above is retired ([ADR 0014's amendment of 2026-12-10](../adr/0014-typed-log.md)).

**Differences from the Haskell node's tracing.** The namespaces have two levels (area and kind) where the Haskell
node's are deeper (`ChainDB.AddBlockEvent.AddedToCurrentChain`), and both levels are closed types, so a configuration
cannot name a namespace that does not exist. The frequency limit is a count (one line in `N`), not trace-dispatcher's
rate limiter (messages per second, with a budget that starts and stops it and messages about the limiting): the lines
kept do not depend on timing, so two runs of the same chain keep the same lines, and during a sync one `extended` in
`N` is readable whatever the speed. The configuration is on the command line; the `TraceOptions` of the
configuration file are ignored under `follow`, and under `run` set the least severity each line needs to be written to stdout or the log file; stderr keeps
Scarab's thresholds ([flags.md](flags.md#run-the-command-line-of-cardano-node-run)). There is no forwarder (`cardano-tracer`), no detail level and no EKG;
the metrics are the Prometheus endpoint below. The JSON lines keep the node's own format, not the Haskell node's
`{"at", "ns", "data", "sev", "thread", "host"}`.

### The LeiosFetch client

On the Leios build the eight lines `leiosBlockArrived` to `leiosPenaltyCharged` are the reference's traces of its
LeiosFetch clients, `LeiosFetch.Client.<Name>` without the `leios` prefix, each with the reference's severity and
fields (ouroboros-consensus ee9649b0, `tracing/Ouroboros/Consensus/Tracing/LeiosFetch.hs`), so that the two nodes'
fetches of one endorser block can be compared line by line. `peer` is the connection as the reference writes it,
`{"connectionId": "<local> <remote>"}`. `load` is the transactions the cache holds over 2^22, the capacity the
reference reports; Scarab's cache has no table that fills up.

Under `follow` all eight are written by default. Under `run` the configuration file's `TraceOptions` decide, by the
reference's namespaces: a root at `Notice`, the usual one, lets none of them through, `"LeiosFetch.Client":
{"severity": "Info"}` all but the two arrivals, and `Debug` all; or, on Scarab's command line,
`--log-severity Chain.LeiosTxsArrived=Debug` and so on.

Not written yet (#1809): the reference's other client lines, `UpstreamStateChanged`, `BodyWinner`, `InvocationClosed`
and `RegistrationRemoved`; its lines under `LeiosFetch.Detail.*` and `LeiosFetch.Server.*`; and the metrics
it derives from the two arrivals.

### Genesis traces

The reference's traces of the Genesis decisions (#1397) are the events `traceGDDEvent` (the GDD), `becomingObjector`,
`blockedOnJump`, `initializedAsDynamo`, `noLongerDynamo`, `noLongerObjector` and `sentJumpInstruction` (ChainSync
jumping), `rotatedDynamo` (Devoted BlockFetch), `peerStarvedUs` (Genesis BlockFetch) and `chainSelStarvationEvent`
(the starvation of chain selection that `peerStarvedUs` reads), each with the reference's name, severity and fields
(the catalogue below). Without a flag the node writes the ones the reference's mainnet configuration writes
(cardano-node 11.1.3 `mainnet-config.json`, whose `TraceOptions` set the root at `Notice`, `BlockFetch.Decision` at
`Info` and `ChainDB` at `Info`): `peerStarvedUs` only. A `--log-severity` that covers the others turns them on, as a
`TraceOptions` severity does for the reference, for example
`--log-severity file:Chain=Debug --log-severity file:Storage.ChainSelStarvationEvent=Debug` for a log file of the
Genesis decisions alongside the default stdout. `chainSelStarvationEvent` is written in Praos mode too, as the
reference's ChainDB writes it.

### Block diffusion

A block's way through the node is seven lines, the reference's traces with their fields: `downloadedHeader`,
`sendFetchRequest` and `completedBlockFetch` as it comes in, `addedToCurrentChain` or `switchedToAFork` as it is
adopted, `serverHeaderUpdate` and `sendBlock` as it goes out. They are what an evaluation reads to tell where a
block's time goes (`sendFetchRequest` is one for each range requested, named by its last block), so under `follow` without a flag none is written and no line is built (under `run` the configuration file's `TraceOptions` decide, see [flags.md](flags.md#run-the-command-line-of-cardano-node-run)): the servers
are given nothing to tell, and the peers' observations and the adoptions are dropped before their lines are made.
What stays is mainly a reading of the wall clock as each header, or each batch of headers, arrives, as each block
request is sent and as each block arrives, and the adoption's event, still built and passed to the metrics, which do not read it.
`--log-severity file:Chain=Info` turns them on for a log file, and with `--log-file-format cardano` they carry the
reference's namespaces. `python3 scripts/devnet.py --name <yours> pool --observability 1` records them from Scarab and from the
Haskell pools of one devnet and compares the two logs (`scripts/devnet/observability.py`): the fields and severities
of each line, and the milliseconds between the steps.

### Resources

`resourceStats` is the reference's `Resources`, what the process has used, once a second, with its fields. A reading
is a few small files of `/proc/self` and the JVM's own counters, and none is taken unless a sink admits the line: under `follow` a `--log-severity`
(`--log-severity file:Node.ResourceStats=Info`), under `run` also the configuration file's `TraceOptions`
(`"Resources": {"severity": "Info"}`).

| Field | Scarab | the Haskell node |
|---|---|---|
| `CentiCpu`, `RSS`, `Threads`, `FsRd`, `FsWr`, `CentiBlkIO` | the kernel's figures of the process | the same |
| `CentiGC` | CPU time of the collector's threads | CPU time of GHC's collector |
| `CentiMut` | `CentiCpu` less `CentiGC`, so the JIT compiler's time is in it | CPU time of the program |
| `GcsMinor`, `GcsMajor` | young collections; full collections of the old generation, and the Remark and Cleanup pauses of G1's concurrent cycles | collections of the young and of all generations |
| `Alloc` | bytes the threads allocated on the heap | the same, of GHC's heap |
| `Live` | heap in use after the last collection of each part of it | live data at the last collection |
| `Heap` | committed heap | memory the GHC runtime holds |

The last six describe one runtime: they show how one node's run went, and do not compare the two nodes.

### Transactions and the ledger

Seven more of the reference's lines say what becomes of transactions and of the ledger: `txSubmissionCollected` and
`txSubmissionProcessed` around each reply of a peer's transactions, `addedTx`, `rejectedTx` and `removeTxs` as the
mempool takes, refuses and drops them, `tookSnapshot` around a ledger snapshot and `ledgerMetrics` once a slot.
None is written or built unless a sink admits it, and the figures of `ledgerMetrics` are not taken unless it is.
Under `follow`, like those of block diffusion, that takes a `--log-severity` (`file:Mempool=Debug`, `file:Storage=Info`,
`file:Node.LedgerMetrics=Info`). Under `run` the configuration file's `TraceOptions` decide, and cardano-node's
defaults, which an empty `TraceOptions` keeps, already admit `addedTx`, `rejectedTx`, `removeTxs` (`Mempool`, Info)
and `tookSnapshot` (`ChainDB`, Info), but not the two Debug lines of the inbound transactions nor `ledgerMetrics`
(`LedgerMetrics`, Silence; see [flags.md](flags.md#run-the-command-line-of-cardano-node-run)).
A transaction is named by the first 8 hex digits of its id, and a snapshot's tip as the `show` of a `RealPoint`, as
cardano-node 11.1.3 writes them. The benchmarking specification's draft asks for the whole id and `hash@slot`; it
is a proposal, given little weight for now (#1742), and `devnet.py pool --observability 3` reports the differences
from its schemas without failing on them.

### Log events

The catalogue (`node/src/main/scala/xyz/kd5ujc/scarab/node/log/EventKind.scala`; `LogDocsSuite` fails when this
table and the code differ). The severity is the kind's; the rows marked so are raised for some events.

| Event | Namespace | Severity | Fields |
|---|---|---|---|
| `started` | `Node.Started` | Notice | `build`, `peer`, `peers`, `startedAt` (the node's start, read first as it began: its forger and voter sign only after it, #1970), `networkMagic`, `systemStart`, `epochLength`, `securityParam`, `byronEpochs`, `byronEpochSlots`, `hardForkEpochs`, `genesisHashes`, `configUnsupported`, `topology` |
| `blst` | `Node.Blst` | Info | `platform`, `cpu`, `library` |
| `praosSyncUntrusted` | `Node.PraosSyncUntrusted` | Warning | `consensusMode`, `start` (`origin` or `behind`), `slotsBehind` |
| `referenceBuild` | `Node.ReferenceBuild` | Notice | `build` (the `--reference-build` value), `stability` (`stable`, `pre-release` for a release line whose pinned release upstream publishes as a pre-release, or `unstable`), `node` (the pinned release tag, or the node commit of an unstable build), `ledger`, `ledgerBinary`, `consensus` (pinned commits); logged at start, before any store opens; see [flags](flags.md) |
| `unstableReferenceBuild` | `Node.UnstableReferenceBuild` | Warning | `build`, `experimentalHardForksEnabled` (`false`): an unstable build runs without `ExperimentalHardForksEnabled`, which it is meant for |
| `jitWorkaroundMissing` | `Node.JitWorkaroundMissing` | Warning | `vm`, `version`, `reduceAllocationMerges` (what the JVM answered: `on`; `locked` when HotSpot's diagnostic options are locked, which hides the value, on by default; or `notReported` when it does not say), `recommendedOptions` (the two options to start with; a later argument can have undone them), `issue`; logged at start when the JVM, of JDK 23 or later, does not say that C2's reduction of allocation merges is off, and for `on` and `locked` only with `--jit-workaround optional`, without which the node refuses to start; its compiled code may read a field as null, 0 or false; see [the JIT workaround](launcher.md#the-jit-workaround-1521) |
| `plutusCrypto` | `Node.PlutusCrypto` | Info | `platform`, `library` (`source`, `path`, `sha256`); logged lazily at start-up only when `--plutus-vm scalus` is selected and `libscalus_crypto` passes pin, shadowing and known-answer verification ([ADR 0020](../adr/0020-plutus-native-crypto-through-scalus-crypto-jni.md#amendment-2026-12-14-optional-native-crypto-for-the-opt-in-scalus-vm)) |
| `plutusVm` | `Node.PlutusVm` | Notice | `vm` (`scarab` or `scalus`) and, when `scalus`, `eligibility` (`evaluation-only` or `production-eligible`); logged at start-up for the Plutus evaluator chosen by `--plutus-vm` ([ADR 0027](../adr/0027-own-uplc-evaluator-as-a-correctness-backend.md#amendment-2026-12-14-re-adopting-scalus-as-an-opt-in-compatible-second-vm)) |
| `officialConfiguration` | `Node.OfficialConfiguration` | Notice | `network` (the `--network` value), `page` (where the network's official files are published), `repository` and `revision` (the repository the page publishes them from, and the commit of it whose files the copies are, byte for byte), `retrieved` (the date they were fetched): the official set built into the node that `--network` reads, logged at start before any of its files is read; see [the official files built in](configuration.md#the-official-files-built-in) |
| `configKeysIgnored` | `Node.ConfigKeysIgnored` | Warning | `keys`, in the file's order: the top-level keys of a `--genesis-dir` configuration the node does not read, so their settings do not apply (tracing keys among them: the log is set with the `--log-*` flags); a `--config` file is read as cardano-node 11.1.3 reads it, which reports none. See [configuration](configuration.md#configuration-and-topology-files) |
| `listening` | `Node.Listening` | Notice | `address` |
| `createSystemdSocketForSnocketPath` | `Node.CreateSystemdSocketForSnocketPath` | Info | `path`; the node-to-client socket is about to be created. Like the rest of these lines, the reference's `Startup.DiffusionInit` trace of that name: `path` is the reference's `show` of the address, `LocalAddress "<path>"`, the path as configured; see [node-to-client](node-to-client.md#the-socket-path) |
| `createdLocalSocket` | `Node.CreatedLocalSocket` | Info | `path` |
| `configuringLocalSocket` | `Node.ConfiguringLocalSocket` | Info | `path`, `socket` (`FileDescriptor <n>`, the socket's descriptor); the bind follows |
| `insecureLocalSocketPermissions` | `Node.InsecureLocalSocketPermissions` | Warning | `path`, `mode` (the socket's whole `st_mode` in octal after `0o`, file type included); others may read or write the socket, checked once after the bind as the reference's `InsecureLocalSocketPermissions` |
| `insecureLocalSocketDirectory` | `Node.InsecureLocalSocketDirectory` | Warning | `path` (the socket's), `mode` (its directory's, as above); the group or others may write the directory that holds the socket, as the reference's `InsecureLocalSocketDirectory` |
| `configuredLocalSocket` | `Node.ConfiguredLocalSocket` | Info | `path`, `socket` |
| `listeningLocalSocket` | `Node.ListeningLocalSocket` | Info | `path`, `socket` |
| `localSocketUp` | `Node.LocalSocketUp` | Info | `path`, `socket` |
| `runLocalServer` | `Node.RunLocalServer` | Info | `localAddress` (as `path`) |
| `diffusionErrored` | `Node.DiffusionErrored` | Critical | `error`, the reference's text of the failure; the node-to-client socket could not be set up (its bind, or the status of the socket or its directory, failed), the node-to-node listener could not be set up (its socket, an option or its bind failed), or the accept loop of either stopped, and the node exits with 1 |
| `shutdownArmedAt` | `Node.ShutdownArmedAt` | Warning | `limit`, the reference's form of the limit (`{"tag":"ASlot","contents":1200}`, or `ABlock`); `--shutdown-on-slot-synced` or `--shutdown-on-block-synced` was given, and the run ends once the tip of the node's chain reaches it. The reference's `Shutdown.ArmedAt` |
| `requestingShutdown` | `Node.RequestingShutdown` | Warning | `reason`, the reference's text with the tip's slot or block number (`spawnLimitTerminator: reached target slot SlotNo 1201`); the tip reached the limit, and the node closes its stores and exits with 0. The reference's `Shutdown.Requesting` |
| `memory` | `Node.Memory` | Info | `sample` |
| `resourceStats` | `Node.ResourceStats` | Info | `CentiCpu`, `CentiBlkIO` (hundredths of a second since the process began), `RSS`, `Threads`, `FsRd`, `FsWr` (the kernel's figures); `CentiGC`, `CentiMut`, `GcsMajor`, `GcsMinor`, `Alloc`, `Live`, `Heap` (the JVM's, see [resources](#resources)); `NetRd`, `NetWr` (0: not measured, as in the reference); once a second, and not taken unless a `--log-severity` admits `Info` |
| `ledgerMetrics` | `Node.LedgerMetrics` | Info | `slot` (by the node's clock), `utxoSize`, `delegMapSize` (the credentials delegated to a registered pool), `chainDensity` (blocks per slot of the volatile chain): the ledger at the tip, 0.7 s after each slot begins; not taken unless a sink admits it (see [transactions and the ledger](#transactions-and-the-ledger)) |
| `cpuStarvation` | `Node.CpuStarvation` | Warning | `clockDriftMs`, `threshold`, `intervalMs` |
| `logLinesDropped` | `Node.LogLinesDropped` | Warning | `sink` (`stdout`, `stderr` or `file`), `dropped` (the lines that sink's full queue dropped since the line before this one it took, with those of an earlier `logLinesDropped` line of that sink whose write failed): written by that sink alone, just before the next line its queue took, with that line's `at` (and `thread`), whatever the sink's `--log-severity` and `--log-every` (see [logging never waits](#logging-never-waits)) |
| `stateDump` | `Node.StateDump` | Info | `slot`, `hash`, `epoch`, `millis` |
| `stateDumpRefused` | `Node.StateDumpRefused` | Warning | `slot`, `hash`, `epoch`, `error` |
| `stateDumpNotWritten` | `Node.StateDumpNotWritten` | Warning | `slot`, `hash`, `epoch`, `file` (absent where the dumper itself failed), `error`; a digest or optional full projection of `--dump-state` was not written, and the node goes on, adopting the block as without the dumper |
| `plutusCaseNotWritten` | `Node.PlutusCaseNotWritten` | Warning | `file` (absent where the recorder itself failed), `error`; a case of `--plutus-cases` was not written, said after the next block the node applies, and the node goes on, every block judged as without the recorder |
| `verificationCache` | `Node.VerificationCache` | Debug | `summary` |
| `error` | `Node.Error` | Error | `kind`, `message`; the run stops on the error, except for `kind` `Unwritable`: the file of `--assertions-file` could not be opened or written, which is said once, and the node goes on without its assertions |
| `socketConfigError` | `Node.SocketConfigError` | Error | `error`, the reference's `show` of its `LocalSocketError`: what was at the `--local-socket` path could not be removed (a directory, a directory the node may not write, ...); the node does not start and exits with 1 |
| `networkConfigUpdateInfo` | `Node.NetworkConfigUpdateInfo` | Info | `message`, the reference's text: what the reading of the topology says of it, at start-up and at each SIGHUP reload, as the reference's `NetworkConfigUpdateInfo`: a block producer whose topology names a `peerSnapshotFile` with ledger peers off; see [configuration](configuration.md#configuration-and-topology-files) |
| `networkConfigUpdateWarning` | `Node.NetworkConfigUpdateWarning` | Warning | `message`, as above, as the reference's `NetworkConfigUpdateWarning`: a block producer with ledger peers on; in Praos mode a `peerSnapshotFile` with ledger peers off (the file is not read); in Genesis mode a relay without ledger peers, or with them and no `peerSnapshotFile`; and in Genesis mode `bootstrapPeers`, which the node then goes on without; and, at start-up only, a block producer (`--forge`) with `PeerSharing` on, in the reference's words without the `readTopologyFile` prefix (cardano-node 11.1.3 `Run.hs` 360-366) |
| `fatal` | `Node.Fatal` | Error | `kind` (`storage`, `internal`, `defect`, `unavailable`, `unverifiable` or `leiosVoting`), `message`, `exitCode` |
| `finished` | `Node.Finished` | Notice | `tip`, `retained` |
| `connected` | `Chain.Connected` | Info | `intersection` |
| `extended` | `Chain.Extended` | Info | `block`, `epoch`, `era`, `peerTip`: the point of the tip a peer announced most recently, with the last ChainSync reply any of the node's sessions received, or null before any peer has announced one |
| `rolledBack` | `Chain.RolledBack` | Notice | `from`, `to`, `depth` |
| `addedToCurrentChain` | `Chain.AddedToCurrentChain` | Notice | `newtip` (`<hash>@<slot>`), `newSuffixSelectView` (the new tip as chain selection compares it: `blockNo`, `weightBoost`, `kind` `PraosTiebreakerView` with `slotNo`, `issuerHash`, `issueNo` and `tieBreakVRF`, or `PBftSelectView` with `isEBB`): chain selection extended our chain, one line however many blocks it added; not written unless a `--log-severity` admits `Notice` (see [block diffusion](#block-diffusion)) |
| `switchedToAFork` | `Chain.SwitchedToAFork` | Notice | `newtip`, `newSuffixSelectView`, `oldSuffixSelectView` (as above), `reason` (`reason` `Longer`, `HigherOCert` or `VRFTiebreak` with `our` and `candidate` as Haskell shows them, and the `era` of a tie-breaker; absent where the order of the two tips does not give it): chain selection replaced our chain by a fork; not written unless a `--log-severity` admits `Notice` (see [block diffusion](#block-diffusion)) |
| `appliedBlockTotals` | `Chain.AppliedBlockTotals` | Info | `block` (`<hash>@<slot>`), `txs`, `txsBytes`, `txsExUnitsMem`, `txsExUnitsSteps`: under the Leios build, the transactions a block chain selection applied brings to the ledger, its own and those of the endorser block it certifies, whether or not its candidate is then selected; zero for a block before Conway; not written unless a `--log-severity` admits `Info`, as the reference's `AddBlockValidation` is silent by default. The blocks replayed at the start have no line |
| `downloadedHeader` | `Chain.DownloadedHeader` | Info | `peer` (`connectionId`, our address and the peer's), `block`, `blockNo`, `slot`: a header came, and is not validated yet; `at` is its arrival; not written unless a `--log-severity` admits `Info` (see [block diffusion](#block-diffusion)) |
| `sendFetchRequest` | `Chain.SendFetchRequest` | Info | `peer`, `head` (the hash of the last block asked for), `length`; `at` is just before the request is sent; not written unless a `--log-severity` admits `Info` (see [block diffusion](#block-diffusion)) |
| `completedBlockFetch` | `Chain.CompletedBlockFetch` | Info | `peer`, `delay` (seconds from the onset of the block's slot to the block's arrival, before it is checked; the line is written once the block is stored), `size` (as the header announces it), `block`; not written unless a `--log-severity` admits `Info` (see [block diffusion](#block-diffusion)) |
| `serverHeaderUpdate` | `Chain.ServerHeaderUpdate` | Info | `peer`, `tip` (`block`, `blockNo`, `slot`; Origin is `genesis`, -1, 0), `addBlock` or `rollBackTo`, `blockingRead` (the peer waited at our tip), `risingEdge` (`true`): just before a header is sent to a node; not written unless a `--log-severity` admits `Info` (see [block diffusion](#block-diffusion)) |
| `sendBlock` | `Chain.SendBlock` | Info | `peer`, `block`: just before a body is sent to a node; not written unless a `--log-severity` admits `Info` (see [block diffusion](#block-diffusion)) |
| `epoch` | `Chain.Epoch` | Notice | `epoch`, `first` |
| `eraTransition` | `Chain.EraTransition` | Notice | `from`, `to`, `epoch`, `slot`, `block` |
| `epochValidated` | `Chain.EpochValidated` | Info | `era`, `epoch`, `headers`, `thresholdChecked`, `overlay`, `leaderUnchecked`, `scheduling`, `boundary`, `signatureVerified`, `offSchedule`, `transactions` |
| `reconnecting` | `Chain.Reconnecting` | Warning | `reason`, `attempt`; and `approvedDeviation` (Scarab's own) where the loss is the firing of an approved deviation: `record` (where it is approved), `rule` and `txId`. Today one, under the 11.1 build: the side that offers transactions refused a body asked for again under the same advertisement (`rule` `AlreadyRequested`, ADR 0008's amendment of 2026-11-14; the 11.2 and Leios builds refuse it as their references do, with `ProtocolErrorDuplicateTxIds`), whose `reason` is the reference's `ProtocolErrorRequestedUnavailableTx`; counting these lines checks the approval's condition, that no honest peer is refused |
| `blockNoVerdict` | `Chain.BlockNoVerdict` | Error | `block`, `kind` (`evaluation`, `verification`, `stateOutOfRange` or `defect`), `reason`, `attempt` (1 for the first judgement), `retryInMs` (when the block is judged again, from the end of this attempt: 1 s doubled after each attempt up to 30 s; null for a cause that does not pass on its own, which is judged once, and for a block of our own), `stack` (only when attempt 1 ends in a throwable of the rules, kind `defect`: its stack trace as lines, as `printStackTrace` prints them, at most 64 frames for each of at most 8 throwables of its cause chain, `... N more` counting the frames left out; a JVM that already threw often at the same site may give only the throwable's heading, and `-XX:-OmitStackTraceInFastThrow` keeps its frames) |
| `blockNoVerdictRetry` | `Chain.BlockNoVerdictRetry` | Notice | `block`, `attempt`: the node judges again a block it had no verdict on (issue 693) |
| `stalled` | `Chain.Stalled` | Warning | `idleSeconds`, `ourBlock`, `peerBlock` |
| `stallState` | `Chain.StallState` | Warning | `sessions` (per session: `session`, `busy`, `pendingOffers`, `pendingHeaders`, `active`, `candidateHeaders`, `reserving` (`phase`: `LockWait`, `LockHeld` or `GrantWait`, `runningMs`, or null), `pipeline`: `peer`, `permitsFree`, `permits`, `queued`, `candidateHeaders`, `unpublishedHeaders`, `capacityRoom`, `candidateBase`, `candidateTip`, `publishedBase`, `publishedTip`, `candidateTipSlot`, `publishedTipSlot`, `lastReplyCollectedAgoMs`, `lastReplyAcceptedAgoMs`, `lastReplyHandledAgoMs`), `admissions` (`capacity`, `held`, `queued`, `worker`: `work`, `stage`, `inStageMs`, `runningMs`, or null; `publishWaiting`, `oldestPublishWaitMs`), `decisionLock` (`heldBy`, `runningMs`, or null), `droppedReports` (stall reports replaced before they were logged because the log was stuck, so far), `withheld` (the blocks withheld for want of a verdict, by slot: `hash`, `slot`, `kind`, `attempts`, `retryInMs` or null when judged once), `fiberDump` (`requested`, `skipped`, or null) |
| `stallDump` | `Chain.StallDump` | Warning | `stateFile` and `fiberDump` (each `path`, or `failed` and `message`), logged when the files `--stall-dump` asked for have ended |
| `stallExit` | `Chain.StallExit` | Error | `idleSeconds`, `ourBlock`, `peerBlock` |
| `headersChecked` | `Chain.HeadersChecked` | Info | `validated`, `unchecked`, `waited` |
| `chainSyncRounds` | `Chain.ChainSyncRounds` | Info | `rounds`, `headers`, `avgMs`, `maxMs`, `maxDepth`; legacy batch facade only; production rolling sessions retain the per-reply header counter and do not emit round aggregates |
| `slowFetch` | `Chain.SlowFetch` | Info | `millis` |
| `leiosNotifyAnnouncement` | `Chain.LeiosNotifyAnnouncement` | Debug | `connection`, `slot`, `ebHash`, `relayed`, `ageMillis`: an announcement a peer relayed over LeiosNotify, new from that peer and processed (it may already be counted from another); `relayed` is whether its age when it was validated, `ageMillis`, lets the node relay it, as the node then does unless it had counted it already or its time to be relayed was pruned past while it waited to be accepted (Leios build) |
| `leiosNotifyOffer` | `Chain.LeiosNotifyOffer` | Debug | `connection`, `slot`, `ebHash`, `part` (`body` or `closure`), `ebSize` (a body offer only): an offer a peer made over LeiosNotify (Leios build) |
| `leiosVoteAcquired` | `Chain.LeiosVoteAcquired` | Info | `connection`, `rbHash`, `seat`, `weight`, `tally`, `threshold` (each a rational as `numerator/denominator`): a vote the vote state counted, a peer's or, with `connection` null, one of this node's own (Leios build) |
| `leiosCertified` | `Chain.LeiosCertified` | Info | `rbHash`: a counted vote completed the certificate of the endorser block that block announced (Leios build) |
| `leiosAdaptiveEb` | `Chain.LeiosAdaptiveEb` | Info | `ebHash`, `ebSlot`, `missedQuorum`, `certifiable`, `ebCapacityScale`: a sample of the adaptive-endorsement controller (`LeiosAdaptiveEndorsements`, Leios build, `Enabled` by default when the key is present), at each block that extends the last while the node is caught up: the endorser block the block before it announced, whether this block came late enough to certify it, whether it missed its quorum, and the share of the protocol's endorser-block capacity the forger forges with now (cut by `Decrease` on a miss, floor `MinScale`; back by `Increase` on a quorum), as the reference's `LeiosAdaptiveEb` line |
| `leiosVoteArrivedTooLate` | `Chain.LeiosVoteArrivedTooLate` | Info | `connection`, `rbHash`, `seat`, `slot` (its election slot): a peer's vote the LeiosNotify client accepted that the node had only after its deadline, neither counted nor relayed (Leios build) |
| `leiosAggregationFailed` | `Chain.LeiosAggregationFailed` | Warning | `rbHash`, `reason`: the votes for the endorser block that block announced reached the quorum, but the vote state could not assemble their certificate; the vote is counted all the same, and the next vote tries again (Leios build) |
| `leiosBlockArrived` | `Chain.LeiosBlockArrived` | Debug | `peer`, `slot`, `ebHash`, `invalidBytes`, `evictedBytes`, `goodBytes`, `extraBytes`: an endorser block a peer sent over LeiosFetch, its bytes by what the node already had, once its write settled ([the LeiosFetch client](#the-leiosfetch-client), Leios build, as the next seven) |
| `leiosBlockTxSources` | `Chain.LeiosBlockTxSources` | Info | `slot`, `ebHash`, `localFills`, `mempool`, `remaining`, `txCache` (`txsInEb`, `acquired`, `validated`, `txCount`, `load`; only where the transaction cache took the body in): how many of an endorser block's transactions the node copies from other points of its store, takes from its mempool, and has yet to get, as it writes the body |
| `leiosTxsArrived` | `Chain.LeiosTxsArrived` | Debug | `peer`, `slot`, `ebHash`, `invalidBytes`, `evictedBytes`, `goodBytes`, `extraBytes`: transactions of an endorser block a peer sent, once their write, if any, landed |
| `leiosBlockAcquired` | `Chain.LeiosBlockAcquired` | Info | `slot`, `ebHash`, `age` (seconds from the start of the slot, or null): the store holds the body of an endorser block fetched, which arrived at that age |
| `leiosBlockTxsAcquired` | `Chain.LeiosBlockTxsAcquired` | Info | `slot`, `ebHash`, `age`: the store holds every transaction of an endorser block fetched, the last of which arrived at that age |
| `leiosClosureSummary` | `Chain.LeiosClosureSummary` | Info | `slot`, `ebHash`, `closureBytes`, `localBytes`, `uniqueNetworkBytes`, `uniqueNetworkTransactions`, `missingAtBodyBytes` (or null), `completedByForge`: where the bytes of a complete closure came from, each transaction once: what repeated or useless answers carried is not in it |
| `leiosHedgeOpened` | `Chain.LeiosHedgeOpened` | Info | `peer`, `invocation`, `slot`, `ebHash`, `ordinal`, `job` (null for a body), `payloadBytes`, `cause` (`FetchOwnHeadExpiry` or `FetchBlockedFollower`): work asked of one peer already is asked of `peer` too, because the request for it is overdue, or waits behind one that is |
| `leiosPenaltyCharged` | `Chain.LeiosPenaltyCharged` | Info | `peer`, `invocation`, `slot`, `ebHash`, `ordinal`, `job`, `payloadBytes`, `eventAt`, `savedBefore`, `effectiveBefore`, `savedAfter` (each saved a `score` and `at`): `peer` let the deadline of a request for transactions pass, so other peers are preferred to it for closures until the score fades; the times are seconds of the process's monotonic clock |
| `traceGDDEvent` | `Chain.TraceGDDEvent` | Debug | `kind` `TraceGDDDebugInfo`, with `losingPeers`, `loeHead` (the tip of the candidates' shared prefix: `kind` `Anchor` with `slot` and `headerHash`, or `AnchorGenesis`; the reference's `blockNo` is missing, a gap of #1397) and `sgen` (the Genesis window, in slots): an evaluation of the GDD whose window is known, before it disconnects the losers; or `kind` `TraceGDDDisconnected`, with `peers`: the peers it disconnected, once told. The reference's `Consensus.GDD.TraceGDDEvent` with its default (`DNormal`) fields; a peer is `{"connectionId": "<local> <remote>"}`, each address as the reference shows a socket address (`a.b.c.d:port`, `[<IPv6>]:port`). In Genesis mode while Syncing, at most one evaluation per `GDDRateLimit` (1 s by default) |
| `becomingObjector` | `Chain.BecomingObjector` | Debug | `peer`, `previousObjector` (or null): `peer` found where it disagrees with the dynamo and becomes the ChainSync jumping objector. Like the next five, the reference's `Consensus.CSJ` trace of that name, labelled with the peer whose ChainSync client it is about |
| `blockedOnJump` | `Chain.BlockedOnJump` | Debug | `peer`: a jumper waits for its next instruction, once per wait |
| `initializedAsDynamo` | `Chain.InitializedAsDynamo` | Debug | `peer`: the first engaged peer becomes the dynamo |
| `noLongerDynamo` | `Chain.NoLongerDynamo` | Debug | `peer`, `newDynamo` (or null), `reason` (`BecauseCsjDisengage` or `BecauseCsjDisconnect`) |
| `noLongerObjector` | `Chain.NoLongerObjector` | Debug | `peer`, `newObjector` (or null), `reason`, as above |
| `sentJumpInstruction` | `Chain.SentJumpInstruction` | Debug | `peer`, `jumpTarget` (`kind` `BlockPoint` with `slot` and `headerHash`, or `GenesisPoint`): the dynamo is a jump size past its last jump and sends its jumpers the next one; once per jump size (`CSJJumpSize`) of chain |
| `rotatedDynamo` | `Chain.RotatedDynamo` | Info | `oldPeer`, `newPeer`: the dynamo was demoted (after `peerStarvedUs`) and another engaged peer replaces it, the reference's `Consensus.DevotedBlockFetch.RotatedDynamo` |
| `peerStarvedUs` | `Chain.PeerStarvedUs` | Info | `peer` (`localAddress` and `remoteAddress`, each an `address` and a `port`, as the reference's `toJSON` of the connection writes them): chain selection starved while `peer` was the peer Genesis BlockFetch fetched from, past the grace period, so it goes to the back of the order and is demoted from dynamo; the reference's `BlockFetch.Decision.PeerStarvedUs`. On by default, as in the reference's mainnet configuration (`BlockFetch.Decision` at `Info`). A decision that makes no request leaves the peer current, so a starvation that lasts is reported at each decision |
| `ledgerEpoch` | `Ledger.LedgerEpoch` | Info | `epoch`, `utxo`, `accounts`, `pools`, `treasury`, `reserves`, `protocolVersion`, `phase2`, `scriptIntegrityHashChecked`, `scheduling` |
| `connection` | `Net.Connection` | Info (Warning when `what` is `refused` or `acceptHardLimit`) | `remote`, `what`, `provenance`, `from`, `to`, `reason`; the accept loop's `acceptRateLimited` (`delaySeconds`, exact, and `connections`), `acceptHardLimit` (`limit`) and `acceptResumed` (`connections`) are the reference's `AcceptConnectionsPolicyTrace` |
| `muxCountersRemote` | `Net.MuxCountersRemote` | Info | `writeTimeouts`, `writeErrors`, `readTimeouts`, `overruns`, `protocolErrors`, `readErrors`, `peerClosed`, `otherErrors` (the node-to-node muxes dropped, by why), `miniProtocolFailures` and `miniProtocolFailuresByProtocol` (`protocol`, `direction`, `failures`), `bytesSent`, `bytesSentByProtocol`, `bytesReceived`, `bytesReceivedByProtocol` (`protocol`, `direction` as `InitiatorDir` or `ResponderDir`, `bytes`): the node-wide counters of the node-to-node muxes every 7 s while the peer network runs, under the 11.2 build only, the reference's `Net.Mux.Counters.Remote`; not written unless a `--log-severity`, or under `run` the configuration's `TraceOptions` (`Net.Mux.Counters` at `Info`), admits it, as cardano-node's defaults do not; its metrics are set anyway (see [metrics](metrics.md#peers-and-connections)) |
| `muxCountersLocal` | `Net.MuxCountersLocal` | Info | as `muxCountersRemote`, of the node-to-client muxes, with `--local-socket`; the reference's `Net.Mux.Counters.Local` |
| `inbound` | `Net.Inbound` | Info (Warning when `state` is `refused` or `cachedBlockRejected`) | `remote`, `state`, `reason` |
| `serverStarted` | `Net.ServerStarted` | Notice | `addresses` (each `path`); the node-to-client server accepts clients. Like the next four, the reference's `Net.Server.Local` trace (`Started`, `AcceptConnection`, `AcceptError`, `Stopped`, `Error`) |
| `acceptConnection` | `Net.AcceptConnection` | Debug | `address` (`localAddress`, the socket's path, and `remoteAddress`, `<path>@<n>` for the `n`th client accepted) |
| `acceptError` | `Net.AcceptError` | Error | `reason`; an accept failed: after `ECONNABORTED` the server accepts again half a second later, any other failure stops it |
| `serverStopped` | `Net.ServerStopped` | Notice | none |
| `serverError` | `Net.ServerError` | Critical | `reason`; the accept loop stopped on a failure (a `diffusionErrored` line follows) |
| `debugStateInOlderLayout` | `Net.DebugStateInOlderLayout` | Notice | `query` (`DebugNewEpochState` or `DebugEpochState`), `version` (the negotiated node-to-client version, 16 to 22), `heldIn` (`11.2`), `writtenIn` (`11.1`), `leftOut` (`markSnapshotEpoch`); under `--reference-build 11.2`, a client at V16 to V22 was answered in cardano-node 11.1.3's form, which has no place for the mark snapshot's epoch the 11.2 layout records ([node-to-client](node-to-client.md)). Scarab's own line, `Scarab.Net.DebugStateInOlderLayout` in the reference's format; at `Notice`, so the reference's default `TraceOptions` let it through under `run` |
| `remoteAcceptError` | `Net.RemoteAcceptError` | Error | `reason`; an accept of the node-to-node server failed. Like the next two, the reference's `Net.Server.Remote` trace (`AcceptError`, `Stopped`, `Error`): after `ECONNABORTED` the server accepts again half a second later (the JDK retries that one itself, so it is not seen: an approved deviation, #944), any other failure stops the node |
| `remoteServerStopped` | `Net.RemoteServerStopped` | Notice | none; the node-to-node server stopped accepting |
| `remoteServerError` | `Net.RemoteServerError` | Critical | `reason`; its accept loop stopped on a failure (a `diffusionErrored` line follows) |
| `peerSelectionTargets` | `Net.PeerSelectionTargets` | Notice | `root`, `known`, `established`, `active`, `knownBigLedger`, `establishedBigLedger`, `activeBigLedger` |
| `peerSelectionRoots` | `Net.PeerSelectionRoots` | Info (Warning when `action` is `failure`) | `action`, `bigLedger`, `before`, `after`, `target`, `current`, `found`, `backoffs`, `retryInSeconds`, `defect` (a `failure` whose request raised: the exception; absent otherwise); sharing actions `pickInbound`, `peerShareRequests`, `peerShareResults` add `peers`, `amount`, `results`, `added` |
| `peerSelectionPromote` | `Net.PeerSelectionPromote` | Info (Warning when `action` is `failed`) | `action`, `bigLedger`, `from`, `to`, `peers`, `peer`, `local`, `target`, `current`, `failure`, `retryInSeconds`, `forgotten`, `reason`, `operation` |
| `peerSelectionDemote` | `Net.PeerSelectionDemote` | Info (Warning when `action` is `failed`, or `asynchronous` with a `failure`) | `action`, `bigLedger`, `from`, `to`, `peers`, `peer`, `local`, `target`, `current`, `timedOut`, `failure`, `reason`, `returned` (an `asynchronous` demotion of a hot peer whose ChainSync client returned: `Returned`, `NoMoreIntersection`, `RolledBackPastIntersection` or `AskedToTerminate`, the type of its `reason`; otherwise null), `operation`, `repromoteDelaySeconds` |
| `peerSelectionSource` | `Net.PeerSelectionSource` | Warning | `action`, `peer`, `reason`, `sourceGeneration`, `sourceLive` |
| `peerSelectionForget` | `Net.PeerSelectionForget` | Info | `action`, `bigLedger`, `target`, `known`, `peers` |
| `peerSelectionSensitive` | `Net.PeerSelectionSensitive` | Notice | `action`, `judgement` |
| `peerSelectionCounters` | `Net.PeerSelectionCounters` | Info | `root`, `cold`, `warm`, `hot`, `known`, `established`, `active`, `availableToConnect`, `coldPromotions`, `warmPromotions`, `warmDemotions`, `activeDemotions`, `localRoots`, `bootstrap`, `bigLedger`, `origins` |
| `peerSelectionChurn` | `Net.PeerSelectionChurn` | Info | `action` (`round`, `step`, `timeout`, `wait`), `mode` (the churn mode of a round: `Deadline`, `BulkSync` or `Genesis`), `step`, `number`, `tookSeconds`, `change`, `delaySeconds` |
| `ledgerPeers` | `Net.LedgerPeers` | Info (Warning when `action` is `snapshotIgnored`, `poolSkipped` or `unreadable`; Error when it is `snapshotVerificationFailed`) | `action` (`snapshotLoaded`, `snapshotIgnored`, `snapshotVerified`, `snapshotVerificationFailed`, `refreshed`, `poolSkipped`, `unreadable`), `matchesImmutablePoint`, `slot`, `pools`, `source`, `bigLedgerPools`, `ledgerSlot`, `pool`, `reason` |
| `localRoots` | `Net.LocalRoots` | Info | `action` (`error`), `domainAddress`, `reason`; a local root's DNS lookup threw. As the reference's `LocalRootError` (Info, ouroboros-network `c45735a5` `RootPeersDNS/LocalRootPeers.hs`), the node goes on and the lookups start again at once |
| `outboundConnections` | `Net.OutboundConnections` | Info | `state`, `trusted` |
| `gsmTransition` | `Net.GsmTransition` | Notice | `transition`, `state`, `peers`, `tipTooOld` |
| `fetchModeChanged` | `Net.FetchModeChanged` | Info | `mode` |
| `mempoolAdded` | `Mempool.MempoolAdded` | Info | `tx`, `size`, `count`, `bytes` |
| `mempoolRejected` | `Mempool.MempoolRejected` | Info | `tx`, `reason` (not for a local client's transaction its decoder refuses: that one never reaches the mempool, and its connection's `inbound` `closed` line gives the reason) |
| `mempoolWaiting` | `Mempool.MempoolWaiting` | Info | `tx`, `reason`, and, when the held transactions took longer than the pool's capacity of time to validate (`MempoolTimeoutCapacity`, [configuration](configuration.md)), `usedSeconds` and `capacitySeconds` |
| `mempoolDropped` | `Mempool.MempoolDropped` | Info | `tx`, `reason`, `cause`: `Revalidation` (the pool, validated again at a new tip or after a removal, no longer admits it) or `Withdrawal` (the forger had no verdict on it while it built a block) |
| `mempoolAdopted` | `Mempool.MempoolAdopted` | Info | `tx` |
| `mempoolRemoved` | `Mempool.MempoolRemoved` | Info | `tx` |
| `mempoolSynced` | `Mempool.MempoolSynced` | Info | `count`, `bytes`, `dropped` |
| `getSnapshotFor` | `Mempool.GetSnapshotFor` | Debug | `timeLimit`, `slot`, `ledgerState`, `duration`, `steps` and `done` (`EndReached` or `TimeoutReached`). Times are seconds. |
| `addedTx` | `Mempool.AddedTx` | Info | `tx` (`txid`: the first 8 hex digits of its id), `mempoolSize` (`numTxs`, `bytes`) after it; the reference's line beside `mempoolAdded`, not written unless a sink admits it (see [transactions and the ledger](#transactions-and-the-ledger)) |
| `rejectedTx` | `Mempool.RejectedTx` | Info | `tx`, `mempoolSize`: a refusal by the rules, by the soft time limit or as a transaction already held, beside `mempoolRejected`; none for a transaction that is not decoded, that the validation found no verdict on or met a defect of the node's own state with, that is larger than the whole pool (the reference waits for room) or that came while the node had no ledger state, as the reference traces none |
| `removeTxs` | `Mempool.RemoveTxs` | Info | `txs` (each `tx`), `mempoolSize`: the transactions a synchronisation with the ledger removed, those a block took among them |
| `txSubmissionCollected` | `Mempool.TxSubmissionCollected` | Debug | `peer`, `count`: the transactions of a peer's reply go to the mempool, counted as the reply's bodies, a body sent twice counted twice, as the reference counts them |
| `txSubmissionProcessed` | `Mempool.TxSubmissionProcessed` | Debug | `peer`, `accepted`, `rejected`: the mempool has answered for them; `rejected` is `count` less `accepted` |
| `forgeStarted` | `Forge.ForgeStarted` | Notice | `pool`, `vrfKeyHash`, `kesStart`, `kesEvolutions`, `opCertCounter`, `kesPeriod`, `remainingKesPeriods` |
| `blockForgingUpdate` | `Forge.BlockForgingUpdate` | Info | `enabled` |
| `startLeadershipCheck` | `Forge.StartLeadershipCheck` | Info | `slot`; the first trace of a slot the pool leads. This and the rows down to `adoptedBlock` are cardano-node 11.1.3 `Forge.Loop.*` (one level shallower) with its severities and machine fields (`kind` is the event name), in the order `forkBlockForging` traces them, all of them for a led slot; a slot not led logs this line and the line that ends it (the first of `slotIsImmutable`, `blockFromFuture`, `noLedgerView`, `forgeFailed` and `forgeStateUpdateError` that applies, else `nodeNotLeader`), with `stateInfo` between them where its checks reached the key's update and it succeeded, and none of the led slot's other lines (an approved Deviation, [#1101](https://github.com/KD5UJC-XYZ/scarab/issues/1101), amended by [#1742](https://github.com/KD5UJC-XYZ/scarab/issues/1742)); see [block production](../architecture/block-production.md#the-slots-a-pool-leads) |
| `slotIsImmutable` | `Forge.SlotIsImmutable` | Error | `slot`, `tip` (`<hash>@<slot>`), `tipBlockNo`: no volatile block, and the immutable tip is in the slot or a later one |
| `blockFromFuture` | `Forge.BlockFromFuture` | Error | `current slot` (the key has a space, as in the reference; quoted in the human format), `tip` (the tip's slot): the chain's tip is in a later slot |
| `blockContext` | `Forge.BlockContext` | Debug | `current slot`, `tip` (the predecessor of the block to forge, `<hash>@<slot>` or `genesis (origin)`), `tipBlockNo` (the number of the block to forge, as the reference fills it) |
| `ledgerState` | `Forge.LedgerState` | Debug | `slot` |
| `noLedgerView` | `Forge.NoLedgerView` | Error | `slot`: the slot is outside the forecast range of the predecessor's ledger state (the stability window after its successor) |
| `ledgerView` | `Forge.LedgerView` | Debug | `slot` |
| `forgeStateUpdateError` | `Forge.ForgeStateUpdateError` | Critical | `slot`, `reason` (`kind` `HardForkForgeStateUpdateError`, `forgeStateUpdateError`: `kind` `KESCouldNotEvolve` or `KESKeyAlreadyPoisoned`, `kesInfo` as in `stateInfo`, `targetPeriod`): the KES key's window has passed and the key is poisoned |
| `nodeCannotForge` | `Forge.NodeCannotForge` | Error | `slot`, `reason` (`kind` `PraosCannotForgeKeyNotUsableYet`, `currentKesPeriod`, `opCertStartingKesPeriod`): the pool leads the slot but its certificate's window has not begun |
| `nodeNotLeader` | `Forge.NodeNotLeader` | Info | `slot`: the pool does not lead the slot, and no check before the leader check refused it; one line per slot not led |
| `nodeIsLeader` | `Forge.NodeIsLeader` | Info | `slot` |
| `forgeTickedLedgerState` | `Forge.ForgeTickedLedgerState` | Debug | `slot`, `prev` |
| `forgePrepared` | `Forge.ForgePrepared` | Info | `slot`, `txs` prepared for the block and its endorser block |
| `forgePreparedPartial` | `Forge.ForgePreparedPartial` | Warning | `slot`, `txs` prepared; additional tickets were pending and space remained |
| `forgeUnprepared` | `Forge.ForgeUnprepared` | Info | `slot`; the slot-time selection announces no endorser block |
| `forgingMempoolSnapshot` | `Forge.ForgingMempoolSnapshot` | Debug | `slot`, `prev`, `mempoolHash` (the tip the mempool was last synchronised with, or `GenesisHash`), `mempoolSlot` |
| `forgedBlock` | `Forge.ForgedBlock` | Info | `slot`, `block`, `blockNo`, `blockPrev` (or `GenesisHash`) |
| `didntAdoptBlock` | `Forge.DidntAdoptBlock` | Error | `slot`: the block, not refused by our rules, did not become the tip (a slot battle lost at adoption; as in the reference, a block chain selection does not take is not validated) |
| `forgedInvalidBlock` | `Forge.ForgedInvalidBlock` | Error | `slot`, `reason` (`rule`, `reason`: Scarab's rendering of its own rules' refusal, not the reference's `ExtValidationError`): its transactions leave the mempool. Under the Leios build, `rule` `header` is a header a peer would refuse: nothing of the block was sent, and its transactions stay |
| `adoptedBlock` | `Forge.AdoptedBlock` | Info | `slot`, `blockHash`, `blockSize` (`estimateBlockSize`: header bytes, body size and 10) |
| `forgeNoLeiosCert` | `Forge.ForgeNoLeiosCert` | Info | `announcingBlock` (`<hash>@<slot>`): the node aggregated no certificate for the endorser block its parent announced, whether it holds the closure or not, so the block it forges certifies none (rc-2026w49's `TraceForgeNoLeiosCert`) |
| `noEndorserBlock` | `Forge.NoEndorserBlock` | Warning | `slot`, `endorserBlock` (the endorser block's slot and hash): the node has a certificate for the endorser block its parent announced but does not hold its closure, so the block it forges certifies nothing (rc-2026w51's `TraceNoEndorserBlock`) |
| `endorserBlockNotApplicable` | `Forge.EndorserBlockNotApplicable` | Error | `slot`, `endorserBlock`, `error` (Scarab's rendering): the node holds the closure, but it does not apply, so the block certifies nothing (rc-2026w51's `TraceEndorserBlockNotApplicable`) |
| `endorserBlockCutShort` | `Forge.EndorserBlockCutShort` | Warning | `slot`, `endorserBlock`: the slot began while the closure applied, so the block certifies the endorser block and carries no transactions (rc-2026w51's `TraceEndorserBlockCutShort`) |
| `startTimeInTheFuture` | `BlockchainTime.StartTimeInTheFuture` | Warning | `systemStart`, `toWait`: the forger's clock waits for the system start. This and the next two rows are cardano-node 11.1.3 `BlockchainTime.*` with its severities and machine fields |
| `currentSlotUnknown` | `BlockchainTime.CurrentSlotUnknown` | Warning | `time`: the wall clock is past the horizon of the era history at the tip, so the slot is unknown; the forger's clock asks again after 60 s |
| `systemClockMovedBack` | `BlockchainTime.SystemClockMovedBack` | Warning | `prevTime`, `newTime`: the wall clock moved back by 20 s or less, so the slot is kept; further back the node stops (`fatal`, `ClockProblem.SystemClockMovedBack`) |
| `stateInfo` | `Forge.StateInfo` | Info (Warning with seven KES periods left or fewer, Alert with one or none) | `credentials` (`Cardano`), `kind` (`KESInfo`, or `ExpiryLogMessage` with `keyExpiresIn` when seven periods or fewer are left), `startPeriod`, `endPeriod` (the key's current period), `evolution` (the end of the certificate's window): the reference's labels. Logged in every slot whose checks reach the key's update, led or not (on a slot not led between its `startLeadershipCheck` and `nodeNotLeader`), as the reference writes it every time it updates the forge state (#1742) |
| `forged` | `Forge.Forged` | Info | `slot`, `epoch`, `blockNo`, `hash`, `prev`, `txs`, `bodySize`, `kesPeriod`, `relativeKesPeriod`, `stake`, `totalStake`, `opCertCounter`; Scarab's account of a block, after `forgedBlock` |
| `adopted` | `Forge.Adopted` | Info | `block`, `latencyMs`; after `adoptedBlock` |
| `lost` | `Forge.Lost` | Notice | `slot`, `hash`, `reason`; after `didntAdoptBlock`, or when an adopted block is replaced later |
| `notKept` | `Forge.NotKept` | Warning | `slot`, `hash`, `reason`: the forged block could not be kept for a later chain selection, a failure of the node's own that does not stop it (a storage failure does); what selection made of the block is logged as it is otherwise; an approved deviation ([decisions](../decisions.md#what-stops-the-node)) |
| `adoptionPending` | `Forge.AdoptionPending` | Warning | `slot`, `hash`, `waitedMs`: the block forged in `slot` had no verdict from chain selection when the timer ran at the onset of the next slot (a verdict that comes first is not counted), after waiting `waitedMs` since it was handed over. It is not a verdict (`didntAdoptBlock` is): the forging fiber goes on waiting, without a deadline, as the reference's does, and that wait holds back the next slot's check. One line per block at most, offered by a timer beside the wait; `scarab_forge_adoption_pending_total` counts such waits and `scarab_forge_adoption_pending_seconds` shows how long the one still waiting has waited. With one-second slots it can come for a block whose adoption is slow for a known reason, such as the first block a cold JVM adopts; it is still a wait that held the next slot. The reference waits silently: an approved deviation ([ADR 0029](../adr/0029-lanes-the-critical-path-never-waits.md#amendment-2026-12-16-the-open-questions-settled)) |
| `kesEvolved` | `Forge.KesEvolved` | Info | `kesPeriod`, `relativeKesPeriod` |
| `kesReloaded` | `Forge.KesReloaded` | Notice | `opCertCounter`, `kesStart`, `kesEvolutions`, `kesPeriod`, `remainingKesPeriods` |
| `kesReloadRefused` | `Forge.KesReloadRefused` | Error | `kind`, `message` |
| `kesPersistFailed` | `Forge.KesPersistFailed` | Error | `kesPeriod`, `retry` (`node`: the node tries the file work again; `sighup`: another SIGHUP is needed), `kind`, `message` |
| `kesFileAbsent` | `Forge.KesFileAbsent` | Warning | `kesPeriod`, `file` |
| `kesWrittenByRename` | `Forge.KesWrittenByRename` | Warning | `reason`, `errno` |
| `kesKeyAhead` | `Forge.KesKeyAhead` | Warning | `keyPeriod`, `kesPeriod`, `message`: at start-up, the KES key read from its file is at a later period than the current one by the wall clock, so it cannot sign before then; restore the unevolved key, or issue a new KES key and operational certificate |
| `keyFileGroupAccess` | `Forge.KeyFileGroupAccess` | Warning | `file`, `mode` |
| `forgeFailed` | `Forge.ForgeFailed` | Error | `slot`, `kind`, `message`: a slot given up for a reason of Scarab's own, which the reference does not have |
| `forgeDefect` | `Forge.ForgeDefect` | Critical | `slot`, `kind` (`BodySize` with `bodySize` and `maxBodySize` or `BlockDecode` with `cause`), `evicted` (the ids of the transactions the block held, which left the mempool): the block built in the slot failed a check only a bug of Scarab's can fail; no block, and the node goes on (#987) |
| `forgeEpoch` | `Forge.ForgeEpoch` | Notice | `epoch`, `slotsChecked`, `leaderSlots`, `notLeader`, `cannotForge`, `stateUpdateError`, `forged`, `adopted`, `lostSlotBattles`, `forgedInvalid`, `replaced`, `failed`, `defects`, `skipped`, `skippedByReason`, `forgeLatencyMs`; after every slot of the epoch has been published |
| `leaderSchedule` | `Forge.LeaderSchedule` | Info | `epoch`, `slots` (the slots the pool leads in it), `expected` (the number a pool of its stake leads on average, for comparison), `settled` (whether a block at or after the epoch's freeze slot is immutable, so that no fork can change its nonce): an epoch's leader schedule is complete, or a recomputation changed it. `slots` are the led slots of the range the schedule covers: from the epoch's first slot or, for an epoch computed after it began (the node started, forging was switched on, or a new VRF key or a fork changed its inputs, during it) or a computation that fell behind the clock, from the clock's slot where its computation started or resumed; `expected` is the whole epoch's. Whoever reads the log learns when the pool will lead ([#1101](https://github.com/KD5UJC-XYZ/scarab/issues/1101), decision 7) |
| `forgeDiscarded` | `Forge.ForgeDiscarded` | Debug | `slot`, `reason` (`blockContext`, `inputs` or `credentials`: a block forged ahead of its slot that the chain, the slot's inputs or a reload made stale by the onset, and forged again; `credentials` also for a block whose credentials a reload replaced, or whose forging it disabled, after the block was signed: it is not handed over and the slot ends, as the reference's forging thread of replaced credentials ends; `refused`: an attempt refused before the onset and made again; `notLeader`: the slot is not led under the inputs in force; `certificate`: built ahead without a certificate the node holds at the onset, forged again to certify; no build logs it now, since the Leios build builds no block ahead and the release builds do not certify), `hash` (the block not handed over, or null): an attempt that does not count, its lines dropped, so the log shows one attempt per slot (#1101, Q4); a slot that `credentials` ends after its onset keeps the attempt's lines up to `nodeIsLeader` (`startLeadershipCheck`, `blockContext`, `ledgerState`, `ledgerView`, `stateInfo`, `nodeIsLeader`) before this line, as the reference's thread of the replaced credentials wrote them before the reload ended it, and counts as led (#1742) |
| `startSlotSkipped` | `Forge.StartSlotSkipped` | Notice | `slot`, `started`, `now`, `message`: the pool leads this slot, but it had begun when the node started (`started`, read once as the node began), so no block is forged for it (or for an earlier slot the clock returns to); one line per such led slot, after its `nodeIsLeader`, with the clock's reading as it is given up (`now`). A `started` later than `now` is a start read on a clock that was ahead: the led slots up to it are skipped until the clock passes it or the node is started again ([troubleshooting](troubleshooting.md#led-slots-skipped-after-a-start-1970)). Nothing the node persists says whether the process before signed a block for the slot, and the reference forges in the slot its forging thread starts in (an approved Deviation, #1970) |
| `formatMigrated` | `Storage.FormatMigrated` | Notice | `kind`, `from`, `to`, `count` |
| `immutableOpened` | `Storage.ImmutableOpened` | Info | `tip`, `blocks`, `chunks`, `truncatedEntries`, `truncatedBytes` |
| `volatileOpened` | `Storage.VolatileOpened` | Info | `blocks`, `files`, `truncatedBytes`, `removedFiles` |
| `receivedOpened` | `Storage.ReceivedOpened` | Info | `blocks`, `files`, `truncatedBytes`: the received-block log opened, as `volatileOpened` reports the selected-chain log |
| `receivedTruncated` | `Storage.ReceivedTruncated` | Debug | `file`, `offset`, `cause`: `readFailed`, with `failure` (`unreadable`: the record there cannot be read; `undecodable`, with `reason`: its block does not decode), as the reference's `BlockReadErr`; `corrupted`, with `hash`: its block decodes and fails the start-up check, as `BlockCorruptedErr`, and `hash` is the decoded block's hash, as the reference's is, not the hash the record names when the two differ; `duplicated`, with `hash`, `first` (the file that holds the block) and `second` (this file), as `DuplicatedBlock`. A cut of a file of the received-block log when the log is opened, one line per truncation, logged just before it is attempted (two for a file cut where its parse stopped and then at an earlier repeat; a truncation that then fails fails the open), as the reference's VolatileDB traces `Truncate`, at Debug as it does |
| `receivedInvalidFileNames` | `Storage.ReceivedInvalidFileNames` | Debug | `files`: the files of the received-block log's directory whose names the open does not read as log files, which it leaves alone, as the reference's VolatileDB traces `InvalidFileNames`, at Debug as it does |
| `receivedBlockAlreadyHere` | `Storage.ReceivedBlockAlreadyHere` | Debug | `hash`: a block put in the received-block log that it holds already, not logged again, as the reference's VolatileDB traces `BlockAlreadyHere`, at Debug as it does |
| `scheduledGC` | `Storage.ScheduledGC` | Debug | `slot`, `dueMillis` (the node's monotonic clock): a collection of the received-block log scheduled after a copy to the immutable store, as the reference's ChainDB traces `ScheduledGC`, at Debug as it does |
| `performedGC` | `Storage.PerformedGC` | Debug | `slot`: a collection of the received-block log done, as the reference's ChainDB traces `PerformedGC`, at Debug as it does |
| `immutableIncomplete` | `Storage.ImmutableIncomplete` | Warning | `block` (`slot`, `blockNo`, `hash`): the open of the immutable store cut the chain before this block, whose certified endorser block the Leios store's immutable partition does not hold, and every block after it, as the reference's ImmutableDB traces `InvalidChunkFile` with `ChunkErrIncomplete`; the blocks are fetched again |
| `chainSelStarvationEvent` | `Storage.ChainSelStarvationEvent` | Debug | `kind` (`ChainSelStarvation`, as the reference writes it), then `risingEdge` (true) or `fallingEdge` (`kind` `Point`, `slot`, `hash`: the block that ended it): chain selection ran out of blocks to add, or a block ended that, as the reference's ChainDB traces `ChainSelStarvationEvent`, at Debug as it does; the reference's mainnet configuration (`ChainDB` at `Info`) leaves it out. Up to two lines per block added while the blocks arrive slower than they are added |
| `receivedBlockDiscarded` | `Storage.ReceivedBlockDiscarded` | Warning | `hash`, `reason`: a block the start leaves out. Either a block of the selected chain that the received log lacks and that fails the log's start-up check, which is not added to the log; or a block of the received log whose header (or, for a Dijkstra block, body) does not decode when the block pool is seeded, which is not seeded (the log's open has already cut every record that fails its check, so this is not expected) |
| `volatileResumed` | `Storage.VolatileResumed` | Info | `resumed`, `dropped`, `millis` |
| `networkRecorded` | `Storage.NetworkRecorded` | Info | `magic`, `shelleyGenesis`, `byronGenesis`, `alonzoGenesis`, `conwayGenesis`, `dijkstraGenesis` (null without one), `adoptedExisting`, `adoptedDijkstraGenesis` (the identity recorded no Dijkstra genesis and adopted the configured one) |
| `snapshotSkipped` | `Storage.SnapshotSkipped` | Warning | `file`, `reason` |
| `snapshotDeleted` | `Storage.SnapshotDeleted` | Info | `file`: a skipped snapshot deleted with its checkpoint, as the reference deletes a temporary snapshot it cannot use (`DeletedSnapshot`); every native snapshot is temporary |
| `snapshotNotDeleted` | `Storage.SnapshotNotDeleted` | Warning | `file`, `reason`: a skipped snapshot that could not be deleted; the restore goes on, as the reference's best-effort deletion does |
| `checkpointNotDeleted` | `Storage.CheckpointNotDeleted` | Warning | `checkpoint`, `reason`: a UTxO checkpoint that no snapshot lists could not be deleted at the start; the start goes on, as the reference's best-effort deletion of a snapshot's tables does |
| `snapshotRestored` | `Storage.SnapshotRestored` | Info | `file`, `anchor` |
| `snapshotUnbound` | `Storage.SnapshotUnbound` | Warning | `file`, `anchor`: the restored snapshot predates checkpoint binding (V5 migrated through V7, V8 and V9 to V10) and its checkpoint was admitted by directory name. |
| `snapshotWritten` | `Storage.SnapshotWritten` | Info | `file`, `anchor`, `bytes`, `millis` |
| `tookSnapshot` | `Storage.TookSnapshot` | Info | `snapshot` (`kind` `snapshot`), `tip` (`RealPoint (SlotNo <slot>) <hash>`), `enclosedTime` (`edge`: `Starting` as the snapshot begins, then the seconds it took): the reference's lines of a ledger snapshot, not written unless a sink admits it (see [transactions and the ledger](#transactions-and-the-ledger)) |
| `snapshotFailed` | `Storage.SnapshotFailed` | Error | `reason` |
| `snapshotRefused` | `Storage.SnapshotRefused` | Error | `file`, `anchor`, `reason` |
| `replayStarted` | `Storage.ReplayStarted` | Info | `from`, `immutableTip` |
| `replayProgress` | `Storage.ReplayProgress` | Info | `tip`, `replayed`, `millis` |
| `replayFinished` | `Storage.ReplayFinished` | Info | `tip`, `replayed`, `millis` |
| `shutdownSnapshot` | `Storage.ShutdownSnapshot` | Info | `anchor`, `written` |
| `leiosKernelMsg` | `Chain.LeiosKernelMsg` | Info | `message`: the reference's `LeiosKernelMsg` lines of the voting thread, under the Leios build: `runLeiosVoting: disabled because no topLevelConfigVotingKeys` at start without `--shelley-bls-key` |
| `leiosVoteScheduled` | `Chain.LeiosVoteScheduled` | Info | `ebHash`, `ebSlot`, `voteIn`, `deadlineIn` (seconds, negative when past): an endorser block's closure was acquired and a vote round kept for it, its election seated, until its window to vote ends |
| `leiosEbValidating` | `Chain.LeiosEbValidating` | Info | `ebHash`, `ebSlot`: the node started validating the endorser block of its current vote round (the reference's `EbValidating`) |
| `leiosEbTxValidated` | `Chain.LeiosEbTxValidated` | Debug | `ebHash`, `ebSlot`, and the transaction's hash as `applied` (validated in full) or `reapplied` (the transaction cache held it validated): one line for each transaction of the endorser block the node validates, once it validated; none for one that is refused (the reference's `EbTxValidated`) |
| `leiosEbValidated` | `Chain.LeiosEbValidated` | Info | `ebHash`, `ebSlot`, `reapplied`, `applied`, `duration` (seconds): an endorser block's closure checked valid before a vote, with how many of its transactions were reapplied because the transaction cache held them validated, how many were validated in full, and how long the check took, from after the endorser block's body and closure were read, as the reference's `EbValidated` times it |
| `leiosTxsPrevalidated` | `Chain.LeiosTxsPrevalidated` | Info | `ebHash`, `ebSlot`, `offered`, `independent`, `validated`, `duration` (seconds): a peer's transactions of an endorser block's closure pre-validated before its vote (a voting node only, #79): of the offered ones, those whose every input is on the chain, and those of them validated in full and so tagged in the transaction cache, which the closure check then reapplies |
| `leiosPrevalidationSkipped` | `Chain.LeiosPrevalidationSkipped` | Info | `ebHash`, `ebSlot`, `reason` (`noDijkstraTip`, `otherEpoch`, `tick`, `store`), `detail`: none of a reply's transactions pre-validated, and why; the closure check validates them in full at the vote |
| `leiosVoted` | `Chain.LeiosVoted` | Info | `ebHash`, `ebSlot`, `rbHash`, `seat`: a vote of this node's, one per committee seat its keys hold, decided on and then given to its vote state (rc-2026w50's `Leios.Voting.Voted`); counted, `leiosVoteAcquired` (with `connection` null, and the seat's weight) and, when it completes the certificate, `leiosCertified` follow it, and its LeiosNotify servers relay it; not counted, `leiosNotVoted` with reason `VoteNotAdded` |
| `leiosNotVoted` | `Chain.LeiosNotVoted` | Info | `ebHash`, `ebSlot`, `reason`, written as the reference's `NotVoted` line writes it (`show` of its `NotVotedReason`): `NoLeiosLedgerView`, `NotOnCommittee`, `NotAccepted`, `AnnouncedLate <age>s`, `TipDoesNotAnnounce`, `BodyUnavailable`, `TxsUnavailable`, `EbInvalid (InvalidEndorserBlock (<refusal>))` with the refusal in Scarab's rendering (or `EbInvalid NotSupportedValidateEndorserBlock`), `Equivocated`, `TooLate`, `VoteNotAdded <answer>` with the vote state's answer to one seat's vote it did not add, one line per such seat, after that vote's `leiosVoted` and whether or not another seat's vote was added, and `Superseded (SlotNo <slot>)` for a round below the slot the node had moved on to or voted past. Every reason but `VoteNotAdded` means no vote was cast for the block. A round's reason is decided when its window closes, unless the voter concluded it first |
| `leiosWindowOpenAtStart` | `Chain.LeiosWindowOpenAtStart` | Notice | `ebHash`, `ebSlot`, `started`, `now`: no vote for this endorser block, its election's vote window having opened when the node started (`started`, seconds since the Unix epoch to the picosecond, as the voter's clock reads); said once the window is open and the block validated, where the votes would be cast, with the clock's reading then (`now`, likewise). A `started` later than `now` is a start read on a clock that was ahead. The reference's voter votes in a window already open when it starts, held back after a restart only by the announcement's age (`AnnouncedLate`); an approved Deviation, #1970 |
| `leiosValidClaim` | `Chain.LeiosValidClaim` | Debug | `blockSlot`, `blockHash`, `announcingSlot`, `announcingHash`, `claimsHeld`: a certifying block's certificate passed the precheck when the block was added (or added again after the start forgot it), and its claim was recorded; the endorser block it certifies is listed to fetch if it was not (the reference's `TraceLeiosValidClaim`) |
| `leiosClaimNotRecorded` | `Chain.LeiosClaimNotRecorded` | Info | `blockSlot`, `blockHash`, `outcome` (`alreadyEstablished`, `rejected`, `predecessorUnknown`, `undecided`), `detail` (for `rejected`, `AfterGenesis`, `NothingCertifiable`, `MissingCommittee <announcing hash>` or `InvalidCertificate <announcing hash> <error>`; for `undecided`, the defect): a certifying block's claim the certificate precheck did not record when the block was added. Scarab's own. `alreadyEstablished` is also a claim older than the slot the claims were pruned to; `predecessorUnknown` a block with no value from its header's validation here (one re-added at start-up, or a forged block whose predecessor left the selection), whose certificate is judged when the block is applied; `NothingCertifiable` a block whose validated header revealed nothing certifiable (the reference's `LeiosCertWithoutCommittee`). A delivered block whose claim is `rejected` is then invalid, as the reference's `checkLeiosCert` makes it at w51: recorded as invalid, its sender blamed for the block itself, and no chain selection run for it. For a block forged here the verdict is not used when it is added: nobody is blamed, and its rules refuse it when selection reaches it, before its endorser block is applied |
| `forgotLeiosCertBlocks` | `Storage.ForgotLeiosCertBlocks` | Info | `count`: at the start, after its chain selection, the received-block log forgets the certifying blocks not selected: it answers every read as though it did not hold them, block fetch fetches one again when a candidate needs it, and its admission prechecks its certificate (the reference's `ForgotLeiosCertBlocks`) |
| `readmittedForgottenBlock` | `Storage.ReadmittedForgottenBlock` | Debug | `blockId`: a block the received-block log forgot at the start, put again: nothing is written, and it is read again (the reference's `ReadmittedForgottenBlock`, with its name, field and severity) |
| `leiosBlockForged` | `Chain.LeiosBlockForged` | Info | `slot`, `hash`, `numTxs`, `ebSize`, `closureSize` (bytes of its transactions), `mempoolRestSize` (0, as the reference writes it): an endorser block forged with a ranking block |
| `leiosBlockAnnounced` | `Chain.LeiosBlockAnnounced` | Info | `rbHash`, `ebSlot`, `ebHash`: the forged ranking block announces the endorser block |
| `leiosBlockCertified` | `Chain.LeiosBlockCertified` | Info | `atSlot`, `ebSlot`, `ebHash`: the block forged in the slot certifies the endorser block its parent announced |
| `leiosCertifiedAndAnnounced` | `Chain.LeiosCertifiedAndAnnounced` | Info | `slotNo`, `rbHash`: the forged ranking block both certifies an endorser block and announces one |
| `slf4j` | `Library.Slf4j` | Info (the library's level: TRACE and DEBUG are Debug, WARN is Warning) | `logger`, `level`, `message`, `thrown` |
