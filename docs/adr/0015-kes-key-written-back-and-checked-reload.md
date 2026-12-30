# 0015. The evolved KES key is written back, and credentials are reloaded on SIGHUP only after a check

- **Status**: Accepted; file-backed writeback retained by owner review on 2026-10-19, amended on 2026-11-18 to write back only a KES period the node has confirmed, on 2026-11-22 to record that the period-0 key is not kept, and twice on 2026-12-28: to narrow which stage a start or a reload recovers from, and to let a running node sign on after a failed write-back. A separate KES agent is tracked in [H2 / #38](https://github.com/KD5UJC-XYZ/scarab/issues/38); the two-source policy — this path kept exactly as decided here, the agent path preferred for long-running pools — is [ADR 0023](0023-two-kes-credential-sources.md).
- **Date**: 2026-10-17
- **Issue**: [#116](https://github.com/KD5UJC-XYZ/scarab/issues/116)

## Context

The Haskell node reads the period-0 KES key file at every start and evolves the key in memory only
(ouroboros-consensus-protocol `HotKey.hs`, `evolveKey`, at the release
`release-ouroboros-consensus-4.2.1.0` that cardano-node 11.1.3 requires); the file is never rewritten, so the period-0 key
stays on disk for ever and the forward security that key-evolving signatures exist for is lost to anyone who
reads the disk. On SIGHUP it reads the credentials again, checks only that the KES key is the one the certificate names
(`opCertKesKeyCheck`) and hands them to the consensus layer (cardano-node 11.1.3 `Run.hs`,
`updateBlockForging` and `setBlockForging`); a certificate that the chain will refuse, for its signature,
window or counter, shows up later as rejected blocks. The owner wants KES rotation fully automated for the
test-network pool (#116).

## Decision

1. ~~When the KES key moves to a new period~~ ([Amended 2026-11-18](#amendment-2026-11-18-only-a-confirmed-period-is-written-back)) it is written back to the `--kes-skey` file ~~before it signs in
   that period~~ ([Amended 2026-11-13](#amendment-2026-11-13-a-moved-key-file-is-not-made-again)), and the key it replaces is overwritten: create the staged file beside it, write every byte,
   force the file, decode and validate its structure, verification key, period and serialized bytes, then
   force the containing directory. ~~Only then overwrite every predecessor byte with zeros and force that
   file, atomically rename the staged file over it, and force the directory again.~~
   ([Amended 2026-11-13](#amendment-2026-11-13-a-moved-key-file-is-not-made-again).) Directory-sync failures
   are typed persistence failures; ~~the current terminal key-update policy prevents further signing
   and stops the node. Recovery is performed on a subsequent start, not by continuing to forge.~~
   ([Amended 2026-12-28](#amendment-2026-12-28-a-failed-write-back-does-not-stop-the-node).) The file stays a
   `cardano-cli` envelope;
   the period is read off the key (the erased `r1` seeds spell it in binary), so no persisted format changes
   and [ADR 0006](0006-versioned-formats-migrate-on-open.md) needs no migration. For a process crash, the
   validated stage and its directory entry are durable before erasure, so after erasure recovery still has
   the replacement until rename. ~~The next start finishes a valid replacement or discards a torn or foreign
   stage.~~ ([Amended 2026-12-28](#amendment-2026-12-28-recovery-never-takes-the-key-back-a-period).) If rename succeeded but its directory force failed, a retry forces the directory even when the
   requested key is already at the main path.
2. On SIGHUP the node reads the key and certificate again and switches only after checks that mirror the
   chain's own rules (the cold key is the pool's, the certificate names the key and carries the cold
   signature, the period is inside the window, the key is not past the period, the counter is the chain's or
   one above, by the same `OCertRules.checkCounter` the header validation uses). A refusal keeps the old
   credentials and is a typed event. Signing and reloading share a lock.
3. The cold key is used only by the rotation driver (`scripts/pool/rotate_kes.py`), never by the node. A test
   network may keep it online for the driver; a mainnet pool runs the same steps by hand offline.

## Consequences

- The process-crash guarantee follows from the operation order and recovery checks. Power-loss durability
  depends on the file system, mount, device and storage controller honoring file and directory force and
  same-filesystem atomic rename. A failed or unsupported directory force is reported; persistence is not
  called durable in that case. Injected tests cover process-crash boundaries and sync failures, not physical
  power loss.
- After successful persistence, the live file contains the latest evolved state rather than the
  provisioned period-0 key. Under the assumption that earlier material has not been retained, this
  reduces what a later read of that path reveals. It is not an unconditional forward-security or
  physical secure-erasure guarantee: copies, backups, filesystem snapshots and retained blocks are
  outside that live-path replacement. The owner accepts this file-backed tradeoff for now.
- Use an encrypted filesystem and restrict access to the key directory. Encryption protects stored
  data under its key-management assumptions; it does not prevent a reader of the mounted filesystem
  from copying plaintext keys, or make every earlier copy inaccessible. A separate upstream KES
  agent process is the planned way to keep generated/evolved signing keys out of persistent storage
  ([#38](https://github.com/KD5UJC-XYZ/scarab/issues/38)).
- The key file must be writable by the node. A write failure is reported (`kesPersistFailed`) ~~and prevents further signing~~
  and does not stop forging ([Amended 2026-12-28](#amendment-2026-12-28-a-failed-write-back-does-not-stop-the-node)).
- A bad rotation cannot take the pool off the air: the node keeps what it has and the driver restores the
  previous pair. The Haskell node would have switched.
- Revisit if a KES agent (H2) manages secret lifecycle and distribution. The node still performs KES
  evolution and block signing locally; remote signing is not part of the plan. Any agent-backed
  persistence boundary must be reviewed explicitly before changing this file-backed policy.

## Error representation (2026-10-18, #82)

KES signing-key validation returns closed cases for missing material, incorrect lengths, periods,
seed state and verification-key consistency. Consistency failures carry the tree depth and, when
relevant, the local period and seed state. `ForgeError.KesKey` retains the cause and file name when
loading; `ForgeError.KesEvolution` retains it when advancing the key. Messages are rendered for
presentation. Key bytes, validation order, erasure and evolution are unchanged.

The rest of the string-error migration is tracked by #82; ~~infrastructure failures and defects of
the forger remain the separate G7-F3 follow-up in [#180](https://github.com/KD5UJC-XYZ/scarab/issues/180).~~
([Amended 2026-10-25](#amendment-2026-10-25-forger-failures).)

## Amendment (2026-10-25): forger failures

The forging worker ends with a value (`Forger.scoped`, [ADR 0017](0017-fibers-end-with-values.md)).
A forging refusal does not end it: `NotLeader` and other `ForgeError` values are reported and the
next slot is tried, unless `HotKeys.infrastructureFailure` classifies the error as terminal. A typed
failure that escapes to `Forger.scoped` (a storage failure, missing evaluator support, another node
error) and a defect of the worker finish it as a `Fatal`. A `Fatal` or a defect raised while the
key is in use under `HotKeys` poisons the key state, so a queued signer or reload observes the same
failure and does not sign; ~~a failure to write the evolved key back (`ForgeError.KesFileFailure`,
event `kesPersistFailed`) is one~~ ([Amended 2026-12-28](#amendment-2026-12-28-a-failed-write-back-does-not-stop-the-node)). An evolution that returns a `ForgeError` is a value, not such a
failure. A defect that one transaction triggers in the evaluator does not stop the forger:
`BlockBuilder.select` skips that transaction and selection continues.

## Amendment (2026-11-13): a moved key file is not made again

Owner decision on [#918](https://github.com/KD5UJC-XYZ/scarab/issues/918), taken while dynamic block forging was
implemented ([#906](https://github.com/KD5UJC-XYZ/scarab/issues/906)). An operator stops a producer as the
reference's runbook says: move the credential files away, then send SIGHUP. The write-back made a key file it
did not find, so a period change between the move and the SIGHUP put the key back at its path; the SIGHUP then
found every file and forging went on.

- **The write-back never makes a key file that is not there.** When the `--kes-skey` file does not exist, nothing
  is written (`Persisted.Absent`, the event `kesFileAbsent`) and the key in memory signs on, as the reference's
  does until its SIGHUP: its key lives in memory only (ouroboros-consensus-protocol
  `release-ouroboros-consensus-4.2.1.0`, `Ouroboros/Consensus/Protocol/Ledger/HotKey.hs` 385-436). So the key is
  written back before it signs in a new period except in this case, where the file it would protect is gone.
- **On Linux the stage takes the file's place by an atomic exchange**, `renameat2(RENAME_EXCHANGE)` (Linux 3.15,
  glibc 2.28) through the foreign-function interface, which fails with `ENOENT` and moves nothing when the file is
  not there. The order is: the stage written, forced, read back and checked; the directory forced; the exchange;
  the directory forced; then the predecessor, now at the stage's name, overwritten with zeros, forced and removed.
  A crash, or a failure, after the exchange leaves the predecessor at the stage's name until the next write-back
  of the same key or the next start, either of which erases a stage older than the key file: the predecessor's
  bytes can outlive a crash longer than with the rename. An `ENOENT` while the key file is there (the stage went
  missing) is a typed failure; another errno is the typed failure `KesFileFailureCause.Exchange`; a binding the
  JDK refuses is a defect, never a fall-back.
- **Where there is no atomic exchange** (another system, no `renameat2` in the C library, or a kernel or file
  system that refuses `RENAME_EXCHANGE` with `EINVAL`, `ENOSYS` or `EOPNOTSUPP`), the write-back checks that the
  key file is there, then overwrites every predecessor byte with zeros and forces that file, atomically renames
  the staged file over it, and forces the directory again. The node logs `kesWrittenByRename` (with the reason)
  the first time. A move between that check and the rename can still put the key back: a window of one erasure
  and one rename, once per KES period.
- **Recovery uses the same replacement**, and never makes a key file that is not there from a stage: with the
  key file missing, the start fails as the reference's does on a missing key file, and the stage is kept.

The cases are covered by `KesRotationSuite`: every boundary of the exchange; a key file moved before and during
the write-back with either protocol; a retry after a failure that followed the exchange; a stage that went
missing; an exchange errno and a binding defect; recovery with the key file missing; the rename said once; the
real `renameat2` on Linux; and a period change between the move and the SIGHUP.

## Amendment (2026-11-18): only a confirmed period is written back

Owner decision recorded in the [decisions register](../decisions.md) (the #1101 KES row of 2026-11-18): asked
2026-11-18T16:59:59Z and decided 2026-11-18T17:30:01Z, in the chat session doing the work. The question was the
write-back's behaviour on a reading of the wall clock ahead of the true time. The key evolves at the first slot of
each KES period, also while the node cannot forecast its slots, and at a reload, by the approved #1101 KES row of
2026-11-16; each evolution was written back at once. One reading ahead, at a period's first slot inside the era
history's horizon or at any reload inside the certificate's window, wrote the key at the period of that reading.
After the clock came back, the key in the file could not sign until the true time reached that period. The
reference evolves its key in memory only and writes nothing back (ouroboros-consensus 808e4005
`Ouroboros/Consensus/Protocol/Ledger/HotKey.hs` 385-438).

The file-backed write-back stays, as the interim until the KES agent ([H2 / #38](https://github.com/KD5UJC-XYZ/scarab/issues/38),
[ADR 0023](0023-two-kes-credential-sources.md)), but **the KES period written to the key file is never later than
that of a slot that passed the forecast check**: the slot's ledger view can be forecast from the tip of the chain
the block would extend (`ledgerViewForecastAt`).

- **The slot path.** The key evolves as before, in memory, and is written back only for a slot that passed the
  forecast check, after that check. The reference makes its forge state update after the checks that precede it:
  `forecastFor` of the ledger view, `TraceNoLedgerView` otherwise, then `checkShouldForge`, whose first step is
  `updateForgeState` (ouroboros-consensus 82ecba32 `NodeKernel.hs` 611-631 and 646-669, `Block/Forging.hs`
  192-202; the same order at 808e4005, `NodeKernel/Forge.hs` 100-111 and 334-353, `Block/Forging.hs` 175-185).
- **A reload** brings the key to the wall clock's period in memory only and writes nothing. A later slot that
  passes the forecast check and needs the key writes it, as it writes the key in use over a file that holds an
  earlier copy of it (a certificate issued again for the key in use).
- **A key in memory at a later period than such a slot's is not written.** It cannot sign in that slot, as before.
  A restart reads the file as it is.
- **At start-up**, a key in its file at a later period than the current one by the wall clock is logged
  (`kesKeyAhead`, Warning), with how to recover: restore the unevolved key, or issue a new KES key and operational
  certificate.

Everything else in this record is unchanged: the replacement protocol and its recovery, `kesPersistFailed` ~~and its
terminal failure~~ ([Amended 2026-12-28](#amendment-2026-12-28-a-failed-write-back-does-not-stop-the-node)), `kesFileAbsent`, the key erased from memory as it moves, the checked reload. The key is still
written back before it signs in a new period, except where its file is gone: a slot that signs has passed the
forecast check. So the file holds the key of the latest slot that passed the forecast check and needed it, which
can be earlier than the key in memory, never later. A reading ahead that stays inside the forecast range, at most
the stability window past the tip (one KES period on mainnet parameters), still passes the check, and the key the
reference would sign with in that slot is written.

**The remaining limit.** A reading ahead that stays inside the forecast range still passes the check, so the key
evolved to that slot's period is written; the reference would sign with that key in that slot too. On mainnet
parameters the range is one KES period past the tip. The owner accepted this limit until the KES agent (asked
2026-11-18T22:40:33Z, decided 2026-11-18T22:42:40Z); `kesKeyAhead` at start-up is the operator's signal of it.

**A key in memory past the period a slot needs** (after a reload while the clock read ahead, or a period update
on a reading ahead) gave every led slot up until a restart, and a reload of the same files was refused
(`KeyPastPeriod`), because a reload kept the key in use whenever the files held the same key. Asked
2026-11-18T23:03:14Z, with the detail at 23:32:08Z; decided 2026-11-19T01:13Z: mirror the reference's reload. The
reference's reload builds its block forging again from the files, each with a hot key made afresh from the file's
key (cardano-node 11.1.3 `Run.hs` 626-648 and 11.2.1 651-683; ouroboros-consensus 82ecba32 and 808e4005
`Protocol/Praos/Common.hs` 317-326, `instantiatePraosCredentials`, and `HotKey.hs` 215-225, `mkHotKey`); at a slot,
a key past the slot's period is not evolved and signs at its own period (`HotKey.hs` 411-414 and 336-343), so no
slot recovers it. So a reload keeps the key in use only while it is neither past the period it must sign in nor
erased (`HotKeys.kept`, which is also the key the reload's checks see); otherwise it starts again from the key read
from the file, which holds a confirmed period, and brings it to the period in memory. A file's key past the period
is refused (`KeyPastPeriod`), whatever the key in use, a poisoned key is never brought back, and no slot reads the file. The key in
memory then goes back to the file's period at such a reload, as the reference's does: it moves only forward in
memory, except that a reload starts again from the file.

The code: `Forecastable` (the forecast check's evidence) and `HotKeys.Confirmed` (a key confirmed by it, the only
key the write-back takes) in `node/src/main/scala/xyz/kd5ujc/scarab/node/forge/HotKeys.scala`; `HotKeys.confirm`,
called by the slot driver after a slot's forecast check and by a forge after its forge state update;
`Forger.keyAhead` and `ForgeEvent.KesKeyAhead`. The cases are covered by `KesWriteBackClockSuite` (a reading ahead
at a period's first slot and at a reload, then a restart at the true time; a reload at the true time; normal
operation; a second reload at the true time that starts again from the file, and one refused when the file's key is
past the present too) and `KesConfirmedWriteBackSuite` (a poisoned key and a reload).

## Amendment (2026-11-22): the period-0 key is not kept

Owner decision recorded in the [decisions register](../decisions.md) (the #1149 row of 2026-11-22): asked
2026-11-22T20:43:23Z and decided 2026-11-22T20:45:32Z, in the chat session doing the work. The question was whether
to record that a key file Scarab has written back cannot be handed to `cardano-node`, and whether to keep the
period-0 key so that a pool can move back to it on the same file.

The reference builds its KES credential from the key file at evolution 0, whatever the file holds
(`mkHotKey = mkHotKeyAtEvolution 0`, ouroboros-consensus 82ecba32 and 808e4005,
`Ouroboros/Consensus/Protocol/Ledger/HotKey.hs` 225, called from `Ouroboros/Consensus/Protocol/Praos/Common.hs`
322), and evolves it in memory to the current period. A file Scarab has written back holds the key at a later
period, with the seeds of the earlier periods erased. Its envelope, its length and the certificate's verification
key all match, so `cardano-node` loads it. Its evolution from "0" rebuilds a subtree from a stored right-half seed
where it crosses that subtree's boundary (cardano-base `SumKES`, `updateKESWith`). Where that seed is one Scarab
has erased, the key it reaches is wrong and its signatures are not expected to verify; where the seed is still
intact, a signature can verify. So whether a given period's signature fails depends on the period, and a
written-back file is not a usable credential for `cardano-node`. This is a reading of the source, not a run.

**Scarab keeps no copy of the period-0 key, and a written-back file is not supported under `cardano-node`.** A pool
that moves from Scarab to `cardano-node` gets a new KES key and a new operational certificate first. Keeping the
period-0 key on disk, as the reference does, is not taken to be a secure way to run a pool. So nothing is changed
to make a move back on the same file possible, and no run is made to confirm the reference's failure on such a
file. Everything else in this record is unchanged.

## Amendment (2026-12-28): recovery never takes the key back a period

Owner decision on [#1401](https://github.com/KD5UJC-XYZ/scarab/issues/1401), recorded there on
[2026-12-28](https://github.com/KD5UJC-XYZ/scarab/issues/1401#issuecomment-8161566317). The decision above said
that the next start finishes any valid replacement. That was written for the rename, where the file at the stage's
name is always the later key. Since the exchange of the 2026-11-13 amendment it can also be the predecessor, not yet
erased. Beside a key file that could not be read as a key, a start or a reload then installed whatever valid stage
it found: possibly a key of an earlier period, or one the operational certificate does not name. A stage whose
erasure failed was also removed without being erased, and nothing said so.

- **A key file that cannot be read as a key** is replaced by its stage, at a start and at a reload, only when both
  conditions hold: the stage's key is the one the operational certificate names, and the damage is the node's own
  unfinished erasure, which shows as a zero byte in the key file. The node begins that erasure only once the stage,
  the later key, is on disk, and no envelope holds a zero byte. Otherwise both files stay as they are; a start is
  refused with the key file's error, and a reload is refused and keeps the credentials in force. The certificate is
  therefore read before the KES key, as the reference reads them.
- **A key file that can be read** is checked against the operational certificate before either file is touched. If
  the certificate names another key, the start or the reload is refused, as it was before, and both files stay: the
  recovery used to install or erase the stage first. Otherwise a stage of the same key at a later period replaces it,
  and one of the same key at the same period or an earlier one, or one that is no key, is erased and removed. A whole
  stage of another key, which a recovery used to erase too, stays ([two rules](#two-rules-for-both-files) below).
- **An erasure that fails is a typed failure** (`ForgeError.KesFileFailure`). It refuses a start, ~~and stops a running
  node at a reload or a write-back~~ ([Amended the same day](#amendment-2026-12-28-a-failed-write-back-does-not-stop-the-node)). The file that could not be erased keeps its name, so that the next attempt can
  erase it.

The reason: blocks missed until an operator installs a new KES key and certificate are preferred to an earlier key
in use again.

Three rules are not part of that decision but follow from how decision 1 treats a persistence failure:

- **A file that cannot be read at all**, by an I/O error or a defect of the reader, says nothing of its key or period,
  and a file is absent only when its lookup says so: a lookup that fails in another way is a failed read.
  It is never erased and never replaced, by a recovery or by a write-back, and a write-back never reports the
  key as on disk beside one: it is a failed write-back. Before, a write-back
  replaced a key file it could not read when no stage lay beside it, and passed over a stage it could not read.
- **A recovery forces the directory before it erases a predecessor**, as a write-back does, and a force that fails is
  the same typed failure.
- **A stage that is the key file itself under a second name** (a hard link made from outside) holds no other key. The
  second name is removed and nothing is erased, since an erasure through either name would erase the key file.
- **A symbolic link at either name is refused**, wherever it leads (`SymbolicLink`). The path given with `--kes-skey`
  is followed once, when it is read; after that the node makes only regular files at the two names, and looks them up
  and opens them for writing without following links. A link is therefore from outside, and through it a key somewhere
  else would be read or erased. One at the stage's name refuses a start or a reload and fails a write-back; one put at
  the key file later fails the write-backs, until a reload follows the path again. Nothing is changed or removed. A
  pipe, a socket or a device at either name is refused in the same way, before it is opened: the opening of a pipe
  that nobody writes to does not return.

**Three limits remain**, beside those of the [two rules](#two-rules-for-both-files) below.

- Damage from outside that puts zeros in the key file while the predecessor still lies at the stage's name, between
  the exchange and the predecessor's erasure, cannot be told from the node's own erasure, so the predecessor is
  installed.
- At a write-back beside a damaged key file, a stage of the key in memory at an earlier period is installed first,
  because it may be the only whole key on disk, and the key in memory then replaces it. A crash between the two
  leaves that period, the newest that was whole on disk, in the key file.
- A running node repairs a key file damaged from outside by writing the key in memory to the stage and putting that in
  the key file's place. A crash after the stage is whole and before the key file is exchanged, or erased, leaves a
  usable stage beside damage that is not the node's erasure, and a start refuses it: the stage cannot be told from a
  predecessor without a durable record of which file is newer. No earlier key is used; the pool misses blocks until
  the operator installs a new KES key and certificate.

Everything else in this record is unchanged. What an operator does in each case is in
[forging.md](../running/forging.md#when-the-kes-key-file-and-its-stage-disagree). The cases are covered by
`KesFilesSpaceSuite`, which enumerates them: what each of the two files can hold at the start, both protocols, the
write-back and the recovery, and at every lookup, read, write, force, rename and removal a failure, a crash, and a file
that goes, is replaced by another key or cannot be read; then the write-back again, a reload and a restart. A symbolic
link at either name, to nothing, to the other name or to another key's file, is among the start states. It checks
which of these steps each path reaches, and that a success looks at both names after the last force. What a green run
does not show is listed in its header: changes another program makes between a look and the step after it, and a link
made during an operation, are not held against the node there. The opening, sizing
and closing of a file are not among them, a removal or a rename is not combined with a change of the very name it removes
or replaces, and neither the known limit of the readback nor that of the disk below is enumerated. `KesRotationSuite` has a sample of them with an
erasure cut short, and what the running node does.

## Amendment (2026-12-28): a failed write-back does not stop the node

Owner decision on [#1401](https://github.com/KD5UJC-XYZ/scarab/issues/1401), recorded there on
[2026-12-28](https://github.com/KD5UJC-XYZ/scarab/issues/1401#issuecomment-8166551315). It restores what this record
decided on 2026-10-17: a failure to write the key back is reported and does not stop forging. #194 (`371fa744d`,
2026-10-18) made such a failure stop the node, with no decision recorded, and `ad5288a9c` (2026-10-19) changed this
record to say so. For a running node it also replaces the second point of the decision recorded
[earlier the same day](https://github.com/KD5UJC-XYZ/scarab/issues/1401#issuecomment-8161566317), an old key that
cannot be erased.

- **A running node signs on.** When it cannot write the evolved key back, or cannot erase the key it replaced, it logs
  `kesPersistFailed`, counts `scarab_kes_persist_failures_total` and signs with the key in memory. That key has only
  moved forward: no earlier key signs. Until a write-back succeeds the disk may still hold the earlier key, which a reader
  of the disk could use for the periods since; that is the cost of the decision.
- **It tries again**: at once for the key of a new period and after a reload that takes the same file and key, and for
  the same key 300 slots after the attempt that failed. Each attempt is the whole write-back again, whichever step
  failed, until one succeeds or finds the key file to hold another KES key; a key file that is not there is no failure, and is
  looked for again at the same interval. Each failure is logged and counted, so that a lasting one keeps the alert
  firing (its window is 15 minutes) without a line per slot. The attempts are made at slots that pass the forecast
  check: while the chain stands still they go on until the slots pass the forecast horizon; from then on none is made,
  nothing is counted, and the alert clears although the failure is still there. They go on once the chain moves.
- **A reload whose recovery fails on a file operation** (the KES key file or its stage cannot be looked up, read,
  written or erased) is logged and counted the same way and refused (`kesReloadRefused`, `Unreadable`): the
  credentials in force stay. The node tries it again by itself only if the file and the key are those in use; for
  credentials it did not take, or while forging is disabled, another SIGHUP is needed, and the line says which
  (`retry`). To take credentials whose reload was refused always needs another SIGHUP.

### Two rules for both files

These are not part of the owner's decision; they are how a write-back and a recovery keep it, and replace a list of cases.
They hold while no other program changes either file, or a link on their paths, during the operation; what can happen
otherwise is the accepted limit below.

- **What is erased.** The bytes at one of the two names are erased only once a whole copy of the same key at the same
  or a later period has been forced to disk at the other name and read back from there; or they are the node's own
  stage, while the key file, judged whole, has not been touched. There is one exception: a damaged stage, whoever left
  it, is erased beside a key file that holds the key wanted whole, forced to disk and read back, though nothing says
  which key the stage held. The readback tells files apart by key and period only (the known limit of the readback below). So once the
  erasure of the key file has begun the stage stays, whatever is found next, and the attempt fails. Another key is
  never erased, by a recovery either: a whole key of another KES key, which beside a damaged key file may be the only
  key of a new pair, and an envelope of another type or an array, as a VRF key, a certificate or a file of voting keys
  is. A write-back that finds one in the key file leaves it there, and the node signs on with the key in memory: another
  KES key is somebody's new pair, and the write-back ends without a failure; a file of another type, which no start
  could load, is a failed write-back with that file's own error, made again like any other. A
  reload with a new pair's certificate takes its key from the stage only if the key file holds a zero byte, as the
  node's own erasure leaves; beside any other damage, such as a truncated file, the reload is refused and both files
  stay.
- **What "forced to disk" means.** The bytes were written by this same call and then forced without a failure. After a
  force that failed (`EIO`), the system can keep the bytes in memory as if they had been written: they read back
  whole, and the next force succeeds without them, also after a restart of the process, which cannot tell. So a stage
  that was there, before the key file is replaced with it, and a key file that was there, before the stage beside it
  is erased or a write-back succeeds, are first written over themselves: the same bytes at the same place (what
  an interruption can do is a [limit](#a-limit-of-the-disk) below). A copy this call forced is not written over itself
  again. The node needs write access to
  the key file for it. A directory has no bytes to write again: after a force of it that failed, only the force is
  made again.
- **What success means.** For a write-back, the key file holds the key in memory at its period, its directory is forced
  after the last name was moved or removed, and nothing is at the stage's name; this is read from the files at the end.
  Anything else is a failure. Where either file holds the key at a later period than the key in memory, nothing is
  changed, and the attempts fail until the key in memory has evolved as far, or a reload takes the later key.
- **What a recovery gives back.** The key the certificate names, at no earlier period than the one it had put in order:
  if an earlier one is in the key file at the final read, put there from outside meanwhile, the start or the reload is
  refused (`KeyFileReplaced`) and the file is kept. The accepted limit below is the exception.
- **What a recovery forces.** The key file and its directory, also where it finds nothing to put in order: a rename
  may have been made whose force failed. There the key file is not written again, since nothing is erased for it. If
  that force fails, the start or the reload still takes the key, and the failure is not reported. Nothing is erased
  after it, and what a loss of power could bring back after the node's own rename, the stage beside the erased
  predecessor, a start recovers. That argument does not cover a key an operator put in place: no stage lies beside it,
  and it is only as durable as the operator's copy, so a loss of power can take it. A force that fails before an
  erasure, or of the directory after the erased file's removal, is a failure.

What follows from them, and is meant:

- A stage of another key beside a good key file refuses no start or reload, but every write-back that meets it
  fails until an operator moves it away, also when the key file holds the key in memory already: the alert lasts as long
  as attempts are made, which the forecast horizon can end before the stage is gone (above). The cause named is the first one met: `OtherKeyStaged`, or, for example, the later key in the key
  file, found before the stage is looked at, or a failed force of the key file.
- Beside a damaged key file a stage that is damaged too is not erased, so a running node does not repair the pair: the
  write-back fails until the operator removes the stage.
- A key put over the live file is noticed before the next step or moved back by a second exchange, and the write-back
  fails. After such an exchange, also when it had to be made because the displaced file could not be read, the node's
  own stage stays beside the key file.

**A known limit of the readback ([#2022](https://github.com/KD5UJC-XYZ/scarab/issues/2022)).** A file with the same key at the same
period, put over the key file from outside between its force and its readback, is taken for the file that was forced,
and the stage is erased. If the new file's data had not reached the disk, a loss of power can then leave no whole key.

<a id="a-limit-of-the-disk"></a>
**A known limit of the disk ([#2022](https://github.com/KD5UJC-XYZ/scarab/issues/2022)).** While a file is written over
itself, the end of the process, a short write or a refused write leaves the same bytes. A loss of power before the force
returns is another matter: the node relies on the disk not damaging a sector it is writing over, so that each reads
back afterwards as the same bytes. A disk that does not keep to this can leave a sector unreadable, or as zeros. The
files at risk, and what can follow:

- a stage that was there and is the only whole copy, beside a key file that is erased or damaged: no whole key is left,
  the next start is refused, and the operator installs a new KES key and certificate;
- a key file that already holds the key in memory, with no stage of that key beside it, at a write-back made again after
  a failure or a reload: the same, if the loss of power ends the process too. The key file is not written over itself
  once more after a stage beside it was erased;
- a key file with an older or a damaged stage beside it: a damaged sector refuses the next start, but where it reads as
  zeros and the older stage is whole. The next start then takes the damage for the node's own erasure and the stage for
  the later key, so that an earlier period is in use again;
- a stage at a later period than a whole key file: the key file holds the earlier period, as after any write-back that
  failed, and an unreadable stage refuses the next start until it is removed.

A copy in a third file would close it and is not made.

**Accepted: another program at the key files in the middle of an operation.** Owner decision on
[#1401](https://github.com/KD5UJC-XYZ/scarab/issues/1401), asked 2026-12-29T18:58:31Z and answered 2026-12-29T20:32:02Z in
the chat session doing the work. If another program changes the key file, its stage or a link to either at the very
moment the node writes back or recovers the key, the node can lose the key file: no whole key may be left at either
name. In very rare cases a start or a SIGHUP can then load an older copy of the key, one at an earlier period. The node looks at
the files before each step and refuses what it sees, so this needs a change between a look and the step after it;
closing it needs another way to store the key. Known sequences:

- the key file is replaced by another key right before the stage beside it is erased, or the stage is removed or
  replaced right before the key file is overwritten, and no whole copy of the node's key is left;
- the stage is made a second name of the key file after the two were told apart, and overwriting one overwrites both;
- both files are changed during a recovery, so that the later key is gone before it is read, and the earlier period
  found is taken;
- a file is put at the stage's name between the removal of a second name of the key file there and the end of the
  write-back, which reports success beside it.

A running node signs on with the key in memory, which only moves forward. After a restart that finds no whole key the
operator installs a new KES key and certificate. An operator avoids the limit by never changing these files while the
node runs, but by the switch of a link described next.

**A limit of the files.** No call makes the last look at a file and the step after it one. Where there is no atomic
exchange, a key published over the live file between the two is lost. With the exchange it is moved back, but a crash in
between leaves it at the stage's name. So a new key pair is published in a directory of its own and a link switched to
it, as `scripts/pool/rotate_kes.py` does, never over the live file. The path of the key file must lead to a file: a
link whose target is missing is a missing key file.

Unchanged: a file that cannot be read is never erased or replaced, and never reported as saved; a start refuses the
files it refused before, and one that cannot erase the old key; a key file moved away is not made again
(`kesFileAbsent`); an evolution that is interrupted or fails, and a defect while the key is in use, prevent signing;
and an I/O error on the VRF key or the certificate at a reload stops the node.

The write-back holds the key's lock and has no time limit. While a file operation does not return, no block is signed (the Leios voting thread, which has copies of its keys, goes on).
