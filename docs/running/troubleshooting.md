<!-- SPDX-License-Identifier: Apache-2.0 -->
# Stalls and failures that stop the node

Part of [Running the node and the devnet scenarios](../running.md).

## Stall watchdog

A node that is up but no longer extends its chain looks healthy from outside (the process is alive and
idle, the metrics are served). The watchdog (`StallWatchdog`) compares three facts: when a block was
last extended, our tip, and the highest tip any peer announced (every ChainSync batch of every hot
session reports its peer's tip). When no block has been extended for `--stall-minutes`
(default 10, `0` turns it off) while an announced tip is ahead of ours, it logs one `stalled` event
(`idleSeconds`, `ourBlock`, `peerBlock`, Warning), adds one to `scarab_follower_stalls_total` and sets
`scarab_follower_stalled` to 1 until the next block is extended. A node at the tip of every peer never
stalls however long the network takes to produce a block. Alert on
`scarab_follower_stalled == 1`, or on `increase(scarab_follower_stalls_total[1h]) > 0`.

A stall that cannot be reproduced on demand leaves its evidence (issue 371). Right after `stalled` the node
logs one `stallState` event with every session's pipeline: the coordinator's view (`busy`, the offers waiting for
a decision, the reservations in flight, the headers of its candidate) and, for a pipelined session, its batch
permits free of `permits`, the events queued for the consumer, the candidate's headers and those beyond the
newest point it shares with the published cursor (none when they share no point: a fork, told from lag by the
base and tip points), and the time since the last ChainSync reply was collected (before the capacity wait),
accepted (after it) and handled; and the shared block
admissions (`held` of `capacity` permits, `queued` works, and the kind of work the worker is on and for how long). The reads are `Ref` values and queue sizes behind
probes that do not block and are taken once per stall; what the block path pays is constant per item and takes no lock: three timestamps per ChainSync reply, three phase marks per BlockFetch reservation (waiting for the decision lock, holding it, waiting for the grant), a holder mark around each use of the decision lock, and, per admission, a mark while it waits for the publication lock and a work and stage mark for the worker (`reserving`, `decisionLock` and `admissions.worker`/`publishWaiting` in the event). The report is read first and logged from fibers of their own, so neither a wedged log lock nor a hung dump can keep the watchdog, a later stall check or the `--stall-exit-after` exit from happening, or the node from ending (an unfinished dump is abandoned at shutdown). At most one dump runs at a time, freed when its files are written: a stall that begins during one asks for none and says `skipped` in its `stallDump` event. The log lines of the reports go through a single-slot queue that never waits (one fiber, one waiting report, the newest), so a stuck log holds one fiber however many stalls come, and after a stall exit the final `finished` line is given 5 seconds before the exit code is returned. `--stall-dump <dir>` also writes the same line directly to `<dir>/stall-state-<epoch ms>-<n>.json` (no log lock involved) and adds the runtime's fiber dump, each in a fiber of its own so a hung file or JMX operation delays neither the `stallState` event nor later watchdog checks, written through the runtime's
`LiveFiberSnapshotTrigger` MBean (cats-effect 3.7.1 keeps `IORuntime.fiberMonitor` private); it lists the fibers
the runtime traces (`cats.effect.tracing.mode`, `cached` by default). `devnet.py e2e` passes the flag, and its
`e2e-summary.json` carries the `stalled` and `stallState` events and the dump files under `stallDiagnostics` when
the follower stalled. Copy `<run>/stall/` out before `down` removes the run directory.

A stalled process is alive, so a supervisor never restarts it. `--stall-exit-after 30m` (a number and `s`,
`m` or `h`; off by default) ends the node when the stall has lasted that long: one `stallExit` event, then the
same close-down as a signal (the stores close and the shutdown snapshot is taken), then exit code 4 (1 is an
error, 2 a bad command line; 3 was a halt on a rules divergence and is no longer used). With Docker's `unless-stopped` that is a clean
restart from the newest snapshot. It cannot loop on a healthy start: the watchdog starts counting only when the
node is following (not while it restores or replays), only a peer's announced tip ahead of ours counts, and
every block extended starts the count again. The time must be longer than `--stall-minutes`.

## Led slots skipped after a start (#1970)

A block producer signs no block for the slot it started in, and casts no Leios vote in an election whose window was
open by then: it reads its start once as it begins (the `started` line's `startedAt`) and logs each led slot it
gives up as `startSlotSkipped`, each window as `leiosWindowOpenAtStart`, both with the start (`started`) and the
clock's reading (`now`). One such line after a restart is the cost of the rule. Lines that go on, their `started`
later than their `now`, say that the node started on a clock that was ahead and was put right since: it skips its
led slots and votes until the clock passes `started`, serving and following as usual (a clock put back more than
20 seconds after the node has read it still stops the node, `SystemClockMovedBack`). Start the node again on the
right clock: the first slot it forges is then a led slot whose onset follows the new start.

## Failures that stop the node (#154)

A peer session ends in one of a closed set of ways ([ADR 0017](../adr/0017-fibers-end-with-values.md)), and the
node does something different for each. A peer that breaks the protocol, sends an invalid header, an invalid
block (a block our rules refuse) or more unread bytes on a mini-protocol than its ingress limit allows is
forgotten by the governor (`reconnecting` with a `protocol:` or `invalid block` reason, `peerSelectionDemote`
with `forgotten`). A lost connection, a timeout, a peer behind us and a block that another peer delivered and our
rules refuse are tried again after the exit policy's delay. Four outcomes stop the node without attributing a failure to the peer:

| Outcome | `fatal` kind | Exit code |
|---|---|---|
| the storage failed under the session (a write, a read, a corrupt file) | `storage` | 5 |
| the node failed itself (a local chain model that does not hold, a forging fault, ...) | `internal` | 6 |
| an exception nobody expected (a bug, a library that threw) | `defect` | 7 |
| this build cannot evaluate a script or its encoding, during replay or live adoption; no ledger verdict exists | `unavailable` | 8 |

The run closes down as it does for a stall (the stores close, the shutdown snapshot is taken), logs one `fatal`
event, and exits with the code; a supervisor that restarts the node (Docker `unless-stopped`) brings it back from
the database, where the storage layer recovers as the reference's does (`consensusRethrowPolicy` makes a storage
failure `ShutdownNode`). Exit code 4 stays the stall's, 1 an error, 2 a bad command line. Fatal outcomes release the link and do not
produce peer-loss observations or reconnects. Exit 8 requires an implementation or configuration that can
evaluate the script; a restart alone does not add that capability. Expected transport `IOException`s remain
recoverable connection closures. An exception of a connection's own work (its clients, servers and fibers)
ends that connection as `PeerError.ConnectionDefect`, uncharged, and the node goes on, as the reference's
`ShutdownPeer` default does; exit 7 is for an exception of the node's own code outside a connection, such as
a commit (`ChainError.CommitDefect`) or a failure to read the node's state.

The multiplexer's ingress limits are the reference's and are not configurable. Those of the `11.2` and Leios
builds differ by side ([the relay](../architecture/relay.md)); those of the `11.1` build are
(`IngressLimits`, ouroboros-network 1.2.0.0, network-mux 0.11.0.0): ChainSync 462,000 bytes, BlockFetch
23,068,694, TxSubmission2 721,424, KeepAlive 1,408, Handshake/PeerSharing 5,760; each node-to-client queue has the reference local-interface ceiling of 4,294,967,295 bytes. A
`--chain-sync-high` above the reference's pipelining high mark of 300 raises the ChainSync ingress limit with it.

An established connection may wait indefinitely between mux SDUs. Once header bytes arrive, that SDU
must complete within 30 s; trickled bytes do not restart the timer. A write gets 30 s per SDU in its batch,
or 10 s for handshake SDUs. Expiry is a typed transport failure handled by the normal reconnect policy.
The existing 10 s handshake receive phase also bounds an entirely silent peer. Sending is bounded in bytes,
not messages: each mini-protocol and direction has the reference's soft budget of 262,143 bytes
(`egressSoftBufferLimit`, network-mux 0.11.0.0), a send waits while that many bytes wait to be written, and
one message may pass the budget.

Message byte limits apply to complete messages too, including when multiple messages arrive in one
SDU. TxSubmission keeps at most 10 unacknowledged IDs; repeated nonblocking requests cannot grow it
without acknowledgement. Duplicate/unadvertised body requests and excess/duplicate offers are protocol
violations. Body replies have 10 s; blocking ID waits remain indefinite. A message takes the reference's
byte limit of its state (65,535 bytes for a request, 2,500,000 for a reply) and its lists any length within
it; each original transaction is still limited to 65,540 bytes. The
[network-limit matrix](../design/network-limits.md) gives every protocol state, the reference pin, queue
budgets and the remaining explicit local limits.

## The node stops at start: the database was written under another reference build

The node exits with status 1 and logs an `error` with `kind` `ReferenceBuildChanged` and a message that begins
`the database holds ledger snapshots of another reference build`. A ledger snapshot in the database passes its
checksum and holds the layout of another `--reference-build` than the one the node was started with
([flags](flags.md)), or of a build this build does not know; a file of a version before V10 holds `11.1`. The
usual cause is a restart without the flag: the default is `11.1`, so an `11.2` or Leios node started without
`--reference-build` stops here. The message names every such file and the build it was written under, and the
configured build.

Nothing was changed: the check runs before any store is opened, and no start deletes a snapshot of another
build, whichever snapshot it would restore from. The ways on:

- **Keep the database:** start again with the build the message names (`--reference-build 11.2`, for example).
- **Snapshots of more than one build, or a file known to be bad:** a start under any one build is refused while a
  snapshot of another is there, so move the snapshot files not wanted out of `<db>/snapshots`, with their
  checkpoints (`<db>/utxo/checkpoints/<the file's name without .bin>`), and start again. The message names each
  file, so what to move is known. A start trims the checkpoints no snapshot lists. A temporary file
  (`<name>.tmp`) shares its checkpoint with the published snapshot of the same anchor: when that snapshot is
  kept, move the temporary file alone.
- **Change the build on purpose:** sync the chain again under the new build. Stop the node, remove
  `<db>/snapshots` and `<db>/utxo`, and start it with the new `--reference-build`: it replays the immutable
  chunks under the new build's rules. Or sync a new database. Under `12.0` the start of a database that records no
  Dijkstra genesis also needs `--adopt-legacy-network-identity`
  ([below](#the-node-stops-at-start-the-database-records-no-dijkstra-genesis)).

A temporary file the writer left (`<name>.tmp`) is judged as the snapshot it was to become, so a complete one of
another build refuses the start too; a half-written one fails its checksum and the start deletes it, as before.
A regular file is judged, and a link to one as the file: a link that leads to nothing or cannot be followed (one of a
loop, or through a file), a directory or any other entry of such
a name is left to the start as before.
A snapshot whose checksum fails, or a V10 file whose header does not frame its build name, is not judged by its
build. A file of an unknown or retired format version stops the start at the format check, as before. One that
passes it but does not decode reaches the restore's fallback, which deletes it and tries the next older one.
Under `11.1` a file of a version before V10 goes to the migration first, as before: it is deleted when its framing or sidecar does not decode, kept unconverted for the restore to skip when
its sidecar or format is of another version, and any other failure stops the start. The reference has no such
flag, and deletes a snapshot it cannot decode, then replays from genesis; Scarab refuses the start instead, an
approved Deviation ([decisions register](../decisions/genesis-storage-and-keys.md), #1969).

## The node stops at start: the database records no Dijkstra genesis

The node, started with `--reference-build 12.0`, exits with status 1 and logs an `error` with `kind`
`DijkstraBindingNeedsConfirmation`. A store of the database holds data (in `immutable`, `volatile`, `received`,
`snapshots`, `utxo` or `leios`, or where such a name links to; a file of your own, such as a log, does not count), and its network identity
(`<db>/network-identity`) records no Dijkstra genesis. A `12.0` node records the one its configuration names before it
opens any store, so another build wrote this database, most likely one stopped before its first snapshot, which would
have named the build. Nothing was changed. `import-haskell-db` and `import-ledger-snapshot` refuse such a target for the
same reason; neither takes the option below. The ways on:

- **Keep the database:** start again with the build that wrote it, and its configuration.
- **Follow the chain under `12.0`:** sync a new database.
- **Change the build of this database on purpose:** remove `<db>/snapshots` and `<db>/utxo` if they are there, and start
  once with `--adopt-legacy-network-identity`. The start records the Dijkstra genesis and replays the stored blocks
  under `12.0`'s rules. If the start is refused with `FirstImmutable`, the other build did not stop cleanly: start and stop
  it once more, which repairs its files, and try again. A configuration that names no Dijkstra genesis no longer opens the database after that.

## The node stops at start: the Dijkstra genesis changed

cardano-node 12.0.1 corrected `minPoolMargin` in the Dijkstra genesis of mainnet, preprod and Preview from 0.015 to 0, and
the `DijkstraGenesisHash` of the configuration with it (`f1d98b8c…`, not `079b7833…`). `--network` under
`--reference-build 12.0` has the corrected files. With `--config` and files of your own, take both from
the network's page:

- **One corrected, the other not:** the node exits with status 1 and logs an `error` with `kind` `ConfigError` and a
  message that names `GenesisHashMismatch`, the file, the hash the configuration lists and the one the file has. A flat configuration without a hash is not checked;
  one in cardano-config's format 5 has to have the hash and is refused without it.
- **Neither corrected:** the node starts and says nothing, as cardano-node does. From protocol version 12 on it then
  counts 1.5% for a pool whose margin is lower, so its rewards, and with them its ledger state, are not the network's.
- **Both corrected, on a database made with the old genesis:** the node exits with status 1 and logs an `error` with
  `kind` `NetworkMismatch`. A database is bound to the exact bytes of its genesis files, and the message, `the
  database belongs to another network`, ends each of its two descriptions with the hash of the Dijkstra genesis: only
  those differ. Nothing was changed. Sync a new database; no option adopts the new genesis into the old one.

A database of the `11.1` or `11.2` build is not affected unless its configuration named the old file.

## The JVM does not take an option

On the release image and the Nix apps the node's JVM starts through a launcher, which reads its settings from
environment variables of its own ([launcher.md](launcher.md)). Its lines on standard error, which begin
`scarab-jvm:`, say what it did; the launcher page lists them exactly
([exit statuses](launcher.md#exit-statuses)).

- **The node ignores my `-Xmx` or `JAVA_TOOL_OPTIONS`.** Look for the line that begins
  `scarab-jvm: dropped`, which names every variable the launcher removed (`JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS`,
  `_JAVA_OPTIONS`, `JDK_ALTERNATE_VM`). The heap is then what `SCARAB_HEAP_SIZE` or an `-Xmx` on the launcher's
  command line sets, the Nix apps' 3g without either, else the JVM's own. Set the heap with `SCARAB_HEAP_SIZE`, the
  processors with `SCARAB_RUN_PROCESSORS`, and collector options on the launcher's command line
  ([upgrading](launcher.md#upgrading-from-an-image-before-the-launcher)).
- **`jcmd`, `jmap`, `jstack`, `jps` or `jstat` do not reach the node.** The launcher starts the JVM without the attach
  mechanism and without its performance data file, so the tools find nothing or fail; an
  `AttachNotSupportedException` such as `Unable to open socket file ...` is one form of it. Diagnostics turn both back
  on, on a separate node that has never loaded keys only, and their start prints the line that begins
  `scarab-jvm: memory diagnostics enabled` ([diagnostics](launcher.md#diagnostics)). The release image has no `jcmd`
  of its own: run it from a JDK image.
- **The rules throw a `NullPointerException` on a phase-2-invalid transaction** (`Cannot invoke
  "scala.math.BigInt.longEncoding()" because "that" is null`, from `ShelleyUtxo`), and the node stops extending its
  chain at that block, while another start of the same build may pass it. That is how the C2 miscompilation of #1521
  showed: check that the JVM runs with the JIT workaround, `-XX:+UnlockDiagnosticVMOptions
  -XX:-ReduceAllocationMerges` on its command line and no later `-XX:+ReduceAllocationMerges`
  ([the JIT workaround](launcher.md#the-jit-workaround-1521)). A node started with `java` by hand or with
  `--entrypoint java` needs the two options on its own command line. If they are there, report it on #1521.
- **The node stops at once with exit status 1** and `this JVM (...) can compile the node's code wrongly`: it was
  started with `java` by hand or with `--entrypoint java`, without the two options of the
  [JIT workaround](launcher.md#the-jit-workaround-1521), or a later argument or variable (`_JAVA_OPTIONS`) turned the
  reduction on again (`-XX:+ReduceAllocationMerges`) or locked the diagnostic options again
  (`-XX:-UnlockDiagnosticVMOptions`), which hides the workaround from the node although both options are there. Start it
  with the launcher, or put the options before `-jar` or the main class, and remove the later one.
- **The container stops at once with exit status 2** and a `scarab-jvm:` line that names `SCARAB_HEAP_SIZE`,
  `SCARAB_RUN_PROCESSORS` or `SCARAB_JVM_DIAGNOSTICS`: the value is not one the launcher accepts
  ([environment variables](launcher.md#environment-variables)).
