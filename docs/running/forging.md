<!-- SPDX-License-Identifier: Apache-2.0 -->
# Forging

Part of [Running the node and the devnet scenarios](../running.md).

## Forging

```sh
follow ... --listen 127.0.0.1:3001 --forge --vrf-skey vrf.skey --kes-skey kes.skey --opcert opcert.cert
```

The pool must already be registered with stake in the ledger the node follows. Only Praos (Conway)
blocks are forged. Keep key files outside the repository and readable only by the node's user. The KES
key file must be writable by the node (mode 0600, in a directory it can write): the node writes the evolved
key back (see below); the VRF key and the certificate can stay read-only.

The headers the node forges carry the reference's major protocol version and, as their minor, Scarab's block
producer identifier 73 under CIP-0203's layout (cardano-foundation/CIPs#1276; registry entry requested in
cardano-foundation/CIPs#1334), where cardano-node writes
its own release minor: an approved Deviation (#1348). `--producer-id opt-out` writes the opt-out identifier 255
instead ([flags](flags.md)).

At start the node checks the VRF key file as `cardano-node` does ([IN-83](../implementer-notes.md)): a file with any
"other" permission bit (`0o007`, for example 0644) is refused with a typed `ConfigError`-style key-file error, a file with
a "group" bit (for example 0640) starts with a `keyFileGroupAccess` warning, and 0600 or 0400 passes. Only the VRF
key is checked, and nothing is checked on a file system without POSIX permissions. Unlike the reference the node also
locks a hidden file for the KES key (`--key-lock on`, the default), so a second Scarab instance on the same key
paths stops with an `InstanceLocked` error even with another `--db`; `--key-lock off` skips the lock (for a key
directory the node cannot write to, which the KES write-back needs anyway). The lock is taken before any credential
file is read, so the second instance reads none, and does not finish or remove a key replacement the first is
writing (see "Rotating the KES key"). The lock file is `.kes.skey.scarab-lock` beside a key at `keys/kes.skey`. When
the key's directory is a symbolic link, as `current` is in the rotation layout below, the file sits beside the link
instead, in the directory that holds it, and is named after both (`keys/.current.kes.skey.scarab-lock` for
`keys/current/kes.skey`): switching the link and removing the old generation neither moves it nor removes it. The
node must be able to create it there. An instance that reaches the same key by another path, for example through
the generation directory itself, is not stopped by it. See
[architecture.md](../architecture.md) for the forging design and [compatibility.md](../compatibility.md) for what
is not covered (no KES agent; preprod since epoch 321, mainnet not run).

#### A public pool on a test network (H1/H1a, [#37](https://github.com/KD5UJC-XYZ/scarab/issues/37)/[#115](https://github.com/KD5UJC-XYZ/scarab/issues/115))

The node has forged on preprod since epoch 321; the evidence row with the pool ID and block hashes is
in [compatibility.md](../compatibility.md). The procedure that got there, without deployment specifics:

1. **Registration and stake.** Register the pool, have faucet stake delegated to it and wait for the
   stake snapshot: the pool can lead slots from the epoch after the one the snapshot was taken in.
   Keys come from `cardano-cli` (`node key-gen-KES`, `node key-gen-VRF`, `node issue-op-cert`). The
   cold signing key stays on the machine that issued the certificate and is never copied to the node.
2. **A database at the tip.** Start from a synced database (`--db`, or an imported one, see above):
   the mempool and the forger take the epoch history at start-up and do not run from an empty database.
3. **Run with `--forge`.** `--vrf-skey`, `--kes-skey` and `--opcert` as above, with `--listen` for the
   node-to-node address. `--max-inbound` counts connections per address and port, so behind a front
   proxy or NAT it limits connections rather than peers; that accounting is the operator's decision
   and the protocol option is tracked in [#35](https://github.com/KD5UJC-XYZ/scarab/issues/35).
4. **Verify the first leader slot.** The `forged` and `adopted` events carry the same slot and header
   hash, the block appears at that height on an explorer, and a Haskell node's tip contains it. A
   `lost` line for the slot, after its `forged` or later when another block replaces it, is a lost
   block, not a success.
5. **Leave it running.** Unattended operation needs the rotation below; a restart on the same key
   files continues from the period the file records.

A slot lost to another pool's block at the same height is normal: when the competing block has not
arrived by the slot, the node forges, then takes the network's block by the chain-selection tie-break
and rolls back, which is what the reference does. Start-up on a small host is dominated by the
volatile resume (minutes rather than seconds) and the forger waits for it. A KES agent
([H2 / #38](https://github.com/KD5UJC-XYZ/scarab/issues/38)) and a mainnet pool, whose cold key stays
offline ([#120](https://github.com/KD5UJC-XYZ/scarab/issues/120)), are not covered here.

### Rotating the KES key (H2a, [#116](https://github.com/KD5UJC-XYZ/scarab/issues/116))

A KES key signs for at most `maxKESEvolutions` periods (62 on mainnet, one period is `slotsPerKESPeriod` slots,
36 hours on mainnet), and so does the operational certificate that names it. A pool that is to run unattended
has to change both before they run out. The node does four things for that; a driver script does the rest.

- **Forward security.** The Haskell node never writes its KES key: it reads the period-0 file at every start
  and evolves it in memory (`Ouroboros.Consensus.Protocol.Ledger.HotKey.evolveKey`, which calls
  `forgetSignKeyKES` on the old key: `HotKey.hs` lines 385 to 436 in ouroboros-consensus-protocol at the tag
  `release-ouroboros-consensus-4.2.1.0`, the release series that cardano-node 11.1.3 requires, `^>= 4.2.0.1`
  in `cardano-node.cabal` line 179), so the period-0 key stays on
  disk for ever. Scarab retains a different file-backed policy ([ADR 0015](../adr/0015-kes-key-written-back-and-checked-reload.md)): the key evolves in memory at the first slot of each
  KES period, whether or not the pool leads, also while the node has no ledger view for the slot
  ([#1101](https://github.com/KD5UJC-XYZ/scarab/issues/1101)), and at a reload; once a slot of that period, or a later
  one, has passed the forecast check (its ledger view can be forecast from the tip of the chain), the node
  attempts to write the new key back to the `--kes-skey` file and to overwrite the earlier key,
  before the key signs in the new period; it signs whether or not that succeeds (below). The period written is never later than that of such a
  slot ([ADR 0015's amendment of 2026-11-18](../adr/0015-kes-key-written-back-and-checked-reload.md#amendment-2026-11-18-only-a-confirmed-period-is-written-back)):
  a key moved on a reading of the clock ahead of the true time, at a period's first slot past the forecast range or
  at a reload, is not written, and a restart reads the file as it is. At start-up, a key in its file at a later
  period than the current one is logged as `kesKeyAhead` (Warning): it cannot sign before that period; restore the
  unevolved key, or issue a new KES key and operational certificate. A remaining limit, until the KES agent: a
  reading ahead that stays inside the forecast range (one KES period past the tip on mainnet parameters) passes the
  check, and the key evolved to it is written; `kesKeyAhead` at the next start says so.
  The file stays a `cardano-cli` envelope: the period
  is read off the key itself (the erased seeds of the tree spell it), so there is no new format and no
  migration. A restart needs no earlier key than the live file contains. Before a pool moves to `cardano-node`, issue a new KES key and operational certificate: a file Scarab has written back is not a credential for it ([ADR 0015's amendment of 2026-11-22](../adr/0015-kes-key-written-back-and-checked-reload.md#amendment-2026-11-22-the-period-0-key-is-not-kept)). This reduces the state available from
  a later read of that path if earlier copies have not been retained; it does not establish complete
  past-key erasure. The replacement protocol writes every byte to `<file>.next`,
  forces the file, decodes it again to check the key structure, verification key, period and serialized bytes,
  then forces its directory entry before it erases any predecessor byte. On Linux `.next` then takes the
  file's place in one atomic exchange (`renameat2` with `RENAME_EXCHANGE`), the directory is forced, and the
  predecessor, now at `.next`, is overwritten fully, forced and removed, and the directory is forced again; elsewhere it overwrites the predecessor
  fully, forces that file, renames `.next` over the file atomically and forces the directory again, and logs
  `kesWrittenByRename` once. Neither writes to a key file that is not there (see "Dynamic block forging").
  Recovery applies
  the same readback and pre-erasure directory force; a valid `.next` is retained and retried if rename fails,
  and a retry after a post-rename sync failure forces the main directory entry again. An erasure that fails is a
  persistence failure too, at a start, a reload or a write-back, and the file it could not erase keeps its name, so
  that a later write-back or the next start tries again; see "When the KES key file and its stage disagree" below. Thus process-crash recovery
  has a complete replacement after predecessor erasure. Power-loss durability depends on the filesystem,
  mount, device and storage controller honoring file and directory force and same-filesystem atomic rename, and not
  damaging a sector they are writing over;
  unsupported or failed directory force is surfaced as a typed persistence failure, but for the force a start or a
  SIGHUP makes of a key file it found in order: if that one fails, the key is taken and nothing is reported. A key file
  you put in place yourself is only as durable as your copy: run `sync` after it, before you start the node or send
  SIGHUP (`scripts/pool/rotate_kes.py` forces its files itself). Injected tests do not
  reproduce physical power loss. If persistence fails the node reports `kesPersistFailed`, counts
  `scarab_kes_persist_failures_total` and signs on with the key in memory
  ([ADR 0015](../adr/0015-kes-key-written-back-and-checked-reload.md#amendment-2026-12-28-a-failed-write-back-does-not-stop-the-node)).
  With `retry` `node` in that line it makes the whole write-back again at the first confirmed slot 300 slots later, and
  at once in a new KES period or after a SIGHUP that takes the same file and key; each attempt that fails is logged and
  counted. With `retry` `sighup` the node cannot put it right by itself, so send another SIGHUP once the cause is
  corrected: the failure was in reading credentials the node did not take, or came while forging is disabled, and it does
  not try again. Whatever `retry` says, credentials a SIGHUP offered and `kesReloadRefused` turned down are taken only by
  another SIGHUP: the node tries the file work again, not the reload. Correct the cause (permissions, space, the mount):
  no restart is needed. Until a write-back succeeds the disk may still hold an earlier key. A write that never returns, as on a hung network mount, holds the key's lock, and
  the node forges nothing until it returns. A
  file system that keeps old blocks (copy-on-write, journalling) may keep the overwritten key; overwriting is
  not physical secure erasure. Use an encrypted filesystem and restrict key-directory access;
  encryption does not block plaintext reads of a mounted volume. The owner accepts this file-backed
  policy for now. The separate upstream KES agent process is tracked in [H2 / #38](https://github.com/KD5UJC-XYZ/scarab/issues/38). The key signs only after the lock that also guards a
  reload is held, so a block is never signed with a key and certificate of two different reloads, and the key
  only moves forward in memory, except that a reload starts again from the file, as the reference's does; a
  period's signature is deterministic in the key, so it never signs one period with two states.
- **Reload on SIGHUP.** `kill -HUP` (or `docker kill -s HUP`) makes the node read the VRF key, the certificate
  and the KES key again, as the Haskell node does: `Cardano.Node.Run.installSigHUPHandler` (cardano-node 11.1.3,
  `cardano-node/src/Cardano/Node/Run.hs` line 596) runs `updateBlockForging` (line 626), which reads the
  credentials with `mkConsensusProtocol` (line 627) and hands them to `setBlockForging` (line 648; the
  consensus side is `NodeKernel.setBlockForging` and `blockForgingController`, ouroboros-consensus-diffusion
  `NodeKernel.hs` lines 194, 416 and 428 at the same tag). The Haskell node checks that the KES key
  is the one the certificate names (`opCertKesKeyCheck`, `cardano-node/src/Cardano/Node/Protocol/Shelley.hs`
  line 214) and then switches; it does not check the certificate's signature, its window or its counter, so a
  bad one shows up as rejected blocks. Scarab, by a documented improvement, checks all of that first
  and switches only when all of these hold, and otherwise keeps the old credentials and logs a typed
  `kesReloadRefused` (`kind` is the case of `ReloadRefusal`) and counts `scarab_kes_reloads_total{outcome="refused"}`:
  the cold verification key hashes to the pool this node forges for (`WrongPool`); the certificate names the
  KES key in the file (`KeyNotCertified`) and carries the cold key's signature (`BadCertificateSignature`);
  malformed certificate input or a certificate verifier failure retains its typed cause as
  `CertificateFailure`, separately from a signature that was checked and rejected; the
  current KES period is inside `[start, start + maxKESEvolutions)` (`NotYetValid`, `Expired`); the key has not
  been evolved past the period it must sign in, neither the key in the file nor the key in use the reload keeps
  (`KeyPastPeriod`); and the certificate counter is the pool's
  counter on the chain or one above it (`Counter`, the rule of `doValidateKESSignature` in ouroboros-consensus-protocol
  `Protocol/Praos.hs` lines 620 to 647 at the tag above, which the node's header validation shares), so the chain will
  take the blocks. A good reload logs `kesReloaded` (`opCertCounter`, `kesStart`, `remainingKesPeriods`),
  erases the old key from memory and brings a period-0 key to the present period at once. Putting the same key
  back (a spurious HUP, or someone restoring the period-0 file) keeps the key in memory, which is further on,
  unless the key in memory is past the present period (as a reload while the clock read ahead leaves it): then the
  reload starts again from the key read from the file, as the reference's reload always does, and brings it to the
  present; a file's key past the present is refused (`KeyPastPeriod`), whatever the key in use. So after a fault of the clock that leaves led
  slots given up with `forgeFailed` (`KesEvolution`), a SIGHUP once the clock is right recovers, with no restart.
  No reload that finds the files can leave the node with a mixture; a reload while a block is being signed
  waits for it. A credential file that does not exist disables forging instead, as in the reference (see
  "Dynamic block forging" below); a file that disappears between that check and its read is a refusal
  (`Unreadable`), as the reference keeps its forging on such a read error.
  An I/O error on the KES key file or its stage is a refusal too, logged with `kesPersistFailed` as well. An I/O error
  on the VRF key or the certificate, and a verifier defect, stop the node, with their typed cause preserved. An interrupted key update prevents later signing until restart;
  cancellation itself remains cancellation.
- **Alerts.** `cardano_node_metrics_remainingKESPeriods_int`, `currentKESPeriod_int` and
  `operationalCertificate{Start,Expiry}KESPeriod_int` are set with each `stateInfo`, in every slot whose checks
  reach the key (#1742), as the reference's `Forge.StateInfo` sets them (a failed update, for a key past its
  window, zeroes the first two),
  and `scarab_opcert_counter` at start-up and after every reload; `forgeStarted` and `kesReloaded` carry the
  certificate's numbers. A key past its window is poisoned as in the reference: every slot then logs
  `forgeStateUpdateError` until a reload installs a new key, and with seven periods or fewer left the `stateInfo`
  of every slot is at Warning (Alert with one). Alert on `remainingKESPeriods_int` falling below the driver's threshold while the driver's service is
  failing: the driver's exit status is the signal (below), and "Pool monitoring" lists the alerts and the dashboard.
- **Nothing in the node needs the cold key.** It is never read by the node and need not be mounted into its
  container.

**The rotation driver** `scripts/pool/rotate_kes.py` (Python 3 standard library, `cardano-cli` from the
`ghcr.io/intersectmbo/cardano-node:11.1.3` image, pinned by digest, through `docker run`) does the cold-key work. Run it from
a timer: `scripts/pool/rotate-kes.service`, `rotate-kes.timer` and `rotate-kes.env.example` are generic
systemd examples. The node's key directory has the shape

```
keys/current -> gen-000003-00000120      a relative link
keys/gen-000003-00000120/kes.skey, node.cert
keys/vrf.skey
```

and the node runs with `--kes-skey keys/current/kes.skey --opcert keys/current/node.cert --local-socket <socket>`
(the driver needs the socket). Each run reads the tip through the socket, computes the KES period from the
genesis' `slotsPerKESPeriod`, reads the certificate in use, and when it has `--threshold` periods or fewer left:
generates a KES pair and a certificate with the next counter (the pool's counter on the chain plus one, from
`query kes-period-info`) and the current period as its start, checks the certificate, switches `current` to
the new generation with one atomic rename, sends SIGHUP, waits up to `--confirm-timeout` seconds for the
`kesReloaded` line (counter and start period equal to the new certificate's) and then overwrites and removes
the old generation. It can be stopped at any step and run again. The rotation is recorded in `rotation.json` before the
new generation is moved into place, and there is at most one: until the node has confirmed it, every run offers the same pair again (the
signal is sent again, which is harmless), erases nothing and issues no other. The confirmation must be the last line on
the node's credentials since the signal: after `kesReloaded`, a restart (`forgeStarted`), a refusal or forging switched
off leaves the rotation to the next run. A `kesReloadRefused` puts the link back to the previous pair, if the node can
load that one, and keeps the new pair, because the node may have taken it after an earlier signal and forged with it.
Exit status: 0 done or
nothing to do, 1 the node refused (link restored, new pair kept), 2 not finished (not confirmed in time, not signalled,
the log not readable, or a state the driver does not decide; the message says which), 3 the socket
does not answer, 4 configuration or tools wrong, with the link not moved. When the node's `query kes-period-info` is not answered, the driver
says so and counts from the last counter it issued (the larger of `last-counter` and that of the certificate in use,
the file being read in this case only); that fallback can issue a counter the
chain refuses if a rotation was not yet followed by a block, and the node then refuses the reload (typed, the old
pair stays).

**Settling a rotation by hand.** Statuses 1 and 2 often end by themselves: the next run offers the pair again. They do
not when the node refuses the new pair for good (`kind` `Expired`; `Counter` with the chain's counter past the pair's,
or two or more below it), when a file of it is missing or damaged or its key is not the certificate's, or when `current`
names neither pair. No other pair is issued meanwhile, so settle it before the pair in use runs out:

1. Stop the timer, and see that no run is going on. It stays stopped until the last step. Copy both pairs to a private
   place outside the key directory. `rotation.json` names them (`old`, `new`; a record of an earlier version may name one
   pair twice, and there is then no other to try). If the file cannot be read, they are the `gen-...` directories.
2. Choose the pair whose files are whole and whose counter the chain has (`query kes-period-info`), or one above it. Let
   `current` name it (`ln -s <generation> keys/next && mv -T keys/next keys/current`), send SIGHUP, and wait for a
   `kesReloaded` line with the counter and start period of its certificate. On a refusal, read its `kind` and try the
   other pair.
3. If the node took one, remove `rotation.json`, move the other generation out of the key directory, and run the driver
   once. It issues a new pair if one is due.
4. If the node refused both, it goes on with the credentials it had in memory, if any. A refused reload does not say what
   a start would do with either pair, so do not restart the node to find out. Leave `current` at a pair whose certificate
   can be read, remove `rotation.json`, move the other out, and run the driver once. If it issues none, its `checked` line
   gives the periods left as `remaining`: run it again with `--threshold` at that number or above, and it issues a pair
   however much time the old one has left. The counter is the one above the chain's, unless a `warning` line says that the
   node did not report the chain's. If the run ends with status 4 because that pair is in use, wait for the next KES
   period and repeat; if it does because its directory is there, do as the message says.
5. Start the timer only when the driver ended with status 0 and the node's last word on its credentials is a
   `kesReloaded` with the numbers of the certificate in `current`. Status 0 alone says that nothing was due, not that the
   node has the pair.

Keep the copies until the chain can no longer switch to a fork that has the counter of one of them, since it may be the
only pair that fork takes. Then erase them: a key can sign from its period to the end of its certificate.

**What the driver checks of a pair.** Before it moves `current`, it looks whether both files can be parsed, and whether
the key has its length and its last 64 bytes belong to the certificate. It does not check the rest of the key, the
certificate's signature, window, counter or cold key, or the files' modes. So a previous pair whose key is damaged within is put back
as if it were good, with status 1, and the node may refuse it, at a start too
([#2003](https://github.com/KD5UJC-XYZ/scarab/issues/2003)): look for a `kesReloadRefused` after the driver's last signal.

**What the confirmation does not show.** The node's log names a counter and a start period, not a key or the signal it
answers ([#2003](https://github.com/KD5UJC-XYZ/scarab/issues/2003)). An answer to an earlier signal that is logged only
after the driver took the time for its own, which it does just before it sends it, passes for the answer to it if the pair
has the same counter and start period; so does a `kesReloaded` when the refusal after it was dropped from the
log or not yet written. The driver never issues a pair with the numbers of the one in use, but two others can have the same: a pair made by hand, or one that was moved away when a
rotation was settled by hand and that the driver then issued anew in the same period. A confirmation also speaks for the chain the node
has then: after a rollback of the block that first carried the previous counter, the chain takes neither the new pair nor
one that is still there, and a new one has to be issued by hand.

**What the driver finds in the key directory.** The node writes there, so the driver follows no link in what it
erases, removes, completes or locks, and works on the staging directory through a descriptor of it.

- A key file with a second name (a hard link) is removed with a `warning` line and not overwritten, because the zeros
  would reach the file under its other name. A backup made with hard links therefore keeps the old KES key.
- A FIFO or a device in place of `.lock`, `rotation.json`, `last-counter` or the certificate in use ends the run with
  status 4. So do a link in place of `.lock` or `rotation.json`, and a file over 1 MiB in place of any of them but
  `.lock`. Remove it and run again; before you remove a `rotation.json`, copy both pairs to a private place and settle the
  rotation by hand (above). While a recorded rotation is being finished the status is 2 instead: a pair with such a file is one
  the node cannot load, and `--log-file` that is no file confirms nothing.
- `node.cert` of the generation in use may be a link of the operator's. `last-counter` is read through a link too, and
  the next confirmed rotation puts a file in the link's place. The driver queries the pool's counter with a copy of the
  certificate, since a container that mounts the key directory cannot follow a link out of it.
- `docker run -v` takes the staging directory by path. The driver compares the path with its descriptor before and
  after each command and stops when they differ (status 4), keeping what it finds there as `.exchanged-<random>`, but a node that exchanges the directory while a container
  starts can have that container write its new `kes.vkey`, `kes.skey`, `issue.counter` or `node.cert` into another
  directory the rotation user can write. Keep no files of those names beside the cold key.
- A `.staging-...` directory that a stopped run left, and that is not the pair of `rotation.json`, is erased when it holds only the files of a generation. One that
  holds anything else, or a file over 1 MiB, is renamed to `.exchanged-<random>` whole, with a `warning` line, and so is
  such a file in an old generation: look for a KES key in it and remove it by hand.
- A `gen-...` directory that is not in use and that no `rotation.json` names is never erased: each run names it in a
  `warning` line. Remove it by hand when nothing needs its key, no link of yours and no fork.
- None of this holds against a node that exchanges entries while a run is going on: another `.lock` lets a second run
  in, `kes.vkey` or `issue.counter` changed in the staging directory changes what the cold key signs, and the new pair
  can be exchanged between its confirmation and the erasure of the old one. That needs a directory the node cannot write
  ([#2005](https://github.com/KD5UJC-XYZ/scarab/issues/2005)), as does the `docker run -v` case above.

**Cold key.** The driver signs with the pool's cold key, so on a *test network* the cold key is online, on the
machine of the driver; the owner accepts that for a pool whose stake is test stake. It is never mounted into the
node's container, and of the `cardano-cli` containers only two get a part of it, one file each and read-only: the
verification key for `node new-counter`, the signing key for `node issue-op-cert`. `--cli-image` is run
from the local image store and never pulled (`--pull=never`). The default names it by digest, so pull that reference
once before the first run (`rotate-kes.env.example` has it); without it every run that
queries the node ends with status 3 and "No such image" (one that only finishes a recorded rotation does not need it). An image you name by tag is whatever the store holds under the tag. The driver does not refuse mainnet (no `--testnet-magic`): a run that finds the signing key there prints a `warning`
line and goes on. A *mainnet* pool keeps the cold key offline: do the same steps by hand
on the offline machine (`cardano-cli node key-gen-KES`, `node new-counter --counter-value <on-chain + 1>`,
`node issue-op-cert --kes-period <current period>`), carry only the new `kes.skey` and `node.cert` to the producer
as a new `gen-...` directory, switch `current`, and send SIGHUP; the node performs the same checks. Keep the previous
generation until the node logs `kesReloaded` for the new one, and any timer of the driver stopped until then.

Not covered yet: a node that is killed in the middle of a rotation, and a rotation the node refuses, are tested
in units only, not in a scenario ([#122](https://github.com/KD5UJC-XYZ/scarab/issues/122)); a KES agent that
holds the key instead of a file is H2 ([#38](https://github.com/KD5UJC-XYZ/scarab/issues/38)).

### Dynamic block forging

Forging can be switched off and on while the node runs, without a restart
([#906](https://github.com/KD5UJC-XYZ/scarab/issues/906)), as cardano-node 11.1.3 does it
(`updateBlockForging`, `cardano-node/src/Cardano/Node/Run.hs` lines 620 to 668). This is how a pool hands
forging from one block producer to a standby: stop it on one, start it on the other.

- **Off.** Move away or delete the credential files (`--vrf-skey`, `--opcert`, `--kes-skey`) and send SIGHUP.
  The node reads them in the reference's order (the VRF key, the certificate, the KES key) and when one does
  not exist (the reference's `FileDoesNotExistError`: the path, followed through links, is missing or is a
  directory) it stops forging. It logs `blockForgingUpdate` with `enabled` `DisabledBlockForging`, sets
  `cardano_node_metrics_forging_enabled_int` to 0 and `/forging`'s `enabled` to false, and erases the KES key
  from memory. From then on it starts no slot (no leader check, no trace of the slot, no block) and writes
  nothing back, so a key file moved away does not reappear. The line is logged once the switch is made: a
  script that waits for it knows that the node forges no more blocks. It does not mean that nothing signs: a node of a
  Leios build started with `--shelley-bls-key` goes on voting with the keys it read at start ("Keys in memory" below).
  Stop such a node before a standby with the same BLS keys starts: both would vote. Every SIGHUP that finds a
  file absent logs it again, as the reference does.
- **On.** Put the files back and send SIGHUP. They are read and checked as at any reload (the cold key, the
  certificate's signature, its window and its counter, above). If they pass, the node logs `kesReloaded` and
  `blockForgingUpdate` `EnabledBlockForging`, sets the gauge to 1 and forges from the next slot with the key
  as the file holds it, brought to the present period (and written back if that moved it), and the VRF key
  read with it (below). Files that are
  present but refused are reported as any refused reload (`kesReloadRefused`), and forging stays as it was:
  disabled.
- **Start disabled.** `--start-as-non-producing-node` (or `"StartAsNonProducingNode": true` in the
  configuration file; the flag wins, and `--non-producing-node` is its deprecated alias) starts the node with
  forging disabled although its files are given. As in the reference the files are read and checked at
  start-up all the same, so a standby with broken keys stops at start rather than at failover. The node logs
  `blockForgingUpdate` `DisabledBlockForging` and forges once a SIGHUP finds the files. A node without
  `--forge` logs `DisabledBlockForging` at start and at each SIGHUP, and reports 0.

**A key file moved away stays away.** Scarab writes the evolved KES key back
([ADR 0015](../adr/0015-kes-key-written-back-and-checked-reload.md)), but never to a key file that is not there:
a period change between the move and the SIGHUP writes nothing, logs `kesFileAbsent` (`kesPeriod`, `file`), and
the key in memory signs on until the SIGHUP, as the reference's does: its key lives in memory only
(ouroboros-consensus-protocol `release-ouroboros-consensus-4.2.1.0`, `HotKey.hs` 385-436). On Linux the evolved
key takes the file's place in one atomic exchange (`renameat2` with `RENAME_EXCHANGE`), which fails when the file
is gone, so a move at any moment is safe; a restart's recovery does not make a missing key file from a stage
either (the start fails, as the reference's does). On another system, or a file system that refuses the
exchange, the node logs `kesWrittenByRename` once, checks that the file is there before it erases and renames,
and a move in the instant between that check and the rename can still put the key back; move the VRF key or the
certificate too there, since any absent credential file disables forging
([#918](https://github.com/KD5UJC-XYZ/scarab/issues/918)).

The KES key's lock (`--key-lock`) stays held while forging is disabled: a SIGHUP can enable forging at
any time, so the lock keeps stopping a second Scarab instance on the same key paths. It is a hidden file of its
own, made at start-up, and nothing else is written in the key directory while forging is off. A standby on the
same machine and the same key paths therefore needs its own copy of the files or `--key-lock off`.

**The VRF key** read at a reload is the one forging takes from then on, as the reference's new block forging
does; like the reference, the node does not check it against the pool's registration, so a key the chain does
not know makes blocks the chain refuses. A slot whose leader check used another VRF key than the one in force
when the block would be signed is given up unsigned, as the reference's forging thread ends when its block
forging is replaced ([#919](https://github.com/KD5UJC-XYZ/scarab/issues/919)).

**SIGHUP during start-up.** As in the reference, a SIGHUP ends the process only while the configuration, the
genesis, the credentials and the topology are first read. From the moment the node opens its stores it has
the reference's initial handler (`Run.hs` 412-435): it reads the topology again, and the network starts from
what it read, and it logs `blockForgingUpdate` `NotEffective` (and sets `forging_enabled_int` to 0 once the
metrics exist), since credentials are not read until the forger runs; not when the topology or its peer snapshot is
refused, which ends the reference's handler before that
([peer selection](../compatibility/peer-selection-governor.md#reading-the-topology-924)). Once the node runs, every node has the
full handler, with `--forge` or not and with `--topology` or not
([#919](https://github.com/KD5UJC-XYZ/scarab/issues/919)).

The reference's bulk credentials file
(`--bulk-credentials-file`), any failure to read which also disables forging (`CredentialsReadError`,
`Run.hs` 664-667), does not exist in Scarab ([#222](https://github.com/KD5UJC-XYZ/scarab/issues/222)); with a
KES agent ([#38](https://github.com/KD5UJC-XYZ/scarab/issues/38)) the reference reads only the VRF key and the
certificate. The devnet scenario `dynamic-forging` runs the off-and-on cycle beside two Haskell pools
([devnet](devnet.md)).

The devnet scenario `kes-rotate` (below) runs all of this unattended: a short KES period, a small
`maxKESEvolutions`, the driver on a loop, several rotations while the node forges beside two Haskell pools.

### When the KES key file and its stage disagree

A start and a SIGHUP read the operational certificate first and then `kes.skey`, and put right what an interrupted
write-back left beside it, a stage at `kes.skey.next`. When the key file holds a key the certificate does not name,
the start or the SIGHUP is refused and neither file is touched: install the key and the certificate that belong
together. Otherwise, beside a key file that can be read, a stage of the same key at a later period replaces it, one of
the same key at the same period or an earlier one is erased and removed, and so is one that is no whole key. Another
key, a KES key or another file of the pool such as a VRF key, is never erased: it stays at `kes.skey.next`, the start or
the SIGHUP goes on, and the next write-back fails until you move it away. When the key file cannot be read as a key,
its stage replaces it only if both hold:

- the stage's verification key is the one the operational certificate names;
- the key file holds a zero byte, which no envelope does: Scarab was erasing it, and erases a key file only once the
  stage beside it, the later key, is on disk.

Otherwise a start is refused with the key file's own error, a SIGHUP is refused and the node keeps the credentials it
has (`kesReloadRefused`), and both files stay as they are. The stage may then hold an *earlier* period than the damaged file did
(the predecessor, after the exchange), or another key. To recover, install a new KES key and certificate ("Rotating
the KES key" above), and remove `kes.skey.next` with them. Do not rename the stage over the key file: a key of an
earlier period in use again is what the write-back exists to prevent.

If the node reports that it could not erase `kes.skey.next` (operation `ScrubWrite` or `ScrubSync`), the file still
holds a KES key, perhaps of an earlier period, and was not removed. Correct the cause (a full, read-only or failing
disk, or permissions): a running node erases it at a later write-back, and a start refused for it erases it when run
again.

A file that an I/O error keeps from being looked up or read is never erased or replaced. At a start the node refuses to
run. At a SIGHUP it refuses the reload and keeps the credentials it has, and after a failed write-back it signs on with
the key in memory and tries again; both log `kesPersistFailed` with the file's name. (A credential file that is not there at that check, or whose lookup fails then,
disables forging, as in the reference.)

**No symbolic link may be at `kes.skey.next`, nor at the file that `--kes-skey` led to when the node read it.** The
node makes only regular files there. It refuses a link wherever it leads, and neither follows nor removes it
(`SymbolicLink`; the message names the file; a pipe, a socket or a device at either name is refused too): one at `kes.skey.next` refuses a start or a SIGHUP and fails a
write-back, and one put at the key file later fails the write-backs until the next SIGHUP. Remove the link, or put the
file itself there. The path you give with `--kes-skey` may lead through links, which are followed when the key is
read.

A write-back succeeds only if `kes.skey` then holds the key in memory, on disk, with nothing at `kes.skey.next`. It
erases a key only once the same key, at the same period or later, is on disk under the other name; a damaged
`kes.skey.next` it erases once `kes.skey` is whole and on disk. What it finds at either name it first writes over itself,
the same bytes, because a file can read back whole after a failed write to the disk (what a loss of power can do then is
the last of the limits below); so the node needs write access to
`kes.skey`, also at a start that finds a stage beside it. Otherwise it fails (`kesPersistFailed`) and keeps both
files, among others in these cases:

- `kes.skey.next` holds another key, a KES key or another file of the pool. Every attempt fails while it is there,
  also when `kes.skey` holds the key in memory already; the message names this file unless another cause was met
  first. If it is a KES key that belongs to a new pair whose certificate is in place and `kes.skey` is damaged, send
  SIGHUP: the recovery takes it if `kes.skey` holds a zero byte, as the node's own erasure leaves. If the reload is
  refused, install the pair again. Otherwise move it away.
- `kes.skey` holds a file of another type, such as a VRF key or a certificate. The node keeps it and signs on; a restart
  would be refused. Move it away and put the pool's KES key file back, or install a new pair and send SIGHUP: with no
  file there the node writes none (`kesFileAbsent`).
- A key was put at `kes.skey` while the node was writing it. The node leaves it, or moves it back; `kes.skey.next` may
  then hold the node's own evolved key. If the message says that it could not be moved back, look at both files before
  you remove either (`cardano-cli` derives the verification key): the new key can be at either name.
- One of the files holds the key in use at a later period than the key in memory: it was put there from outside. Nothing
  is to be done: once the key in memory has evolved to that period, a write-back succeeds.
- Both files are damaged. The node cannot tell that neither is worth keeping: remove `kes.skey.next`, and the next
  attempt writes the key in memory. Do so before a restart: that key is then nowhere else.

**Publish a new pair in a directory of its own and switch a link to it, as the rotation driver does, never over the
live `kes.skey`.** A `cp` over the live file can be read half written: a start or a SIGHUP then refuses it, and a
write-back takes it for a damaged key file and replaces it. The node looks at the file right before each step, but no
system call makes the look and the step one. In the instant between them a key put over the live file can be lost: without the atomic exchange
(`kesWrittenByRename`) it can be erased or renamed over, and with it a crash before the node has moved the key back
leaves the key in `kes.skey.next`. The path given with `--kes-skey` may lead through links, but must lead to a file: a
link whose target is missing is a missing key file.

**Let no other program change `kes.skey` or `kes.skey.next` while the node runs**: no backup restore, sync tool or
script of your own. If one does at the very moment the node saves or loads the key, the node can lose the key file, so
that a restart needs a new KES key and certificate, and in very rare cases a start or a SIGHUP can load an older copy of
the key. This is an accepted limit ([ADR
0015](../adr/0015-kes-key-written-back-and-checked-reload.md#two-rules-for-both-files)).

Nor put a copy of the same key over the live file while the node runs: in the instant between the node's force of the
file and its readback it is taken for the file already on disk, and the stage is erased although the copy may not be on
disk yet ([#2022](https://github.com/KD5UJC-XYZ/scarab/issues/2022)).

If `kes.skey.next` is a hard link to `kes.skey`, the node removes that name and erases nothing.

Four limits remain:

- Damage from outside that puts zeros in the key file while the predecessor lies at the stage's name, between the
  exchange and the predecessor's erasure, cannot be told from the node's own erasure: the predecessor is installed.
- A write-back beside a damaged key file first installs an earlier stage of the same key, then the key in memory. A
  crash between the two leaves that earlier period, the newest that was whole on disk, in the key file.
- A running node repairs a key file that was damaged from outside. If it crashes once the stage is whole and before
  the key file is replaced, the next start is refused although the stage holds the latest key, because nothing on disk
  shows that it is not a predecessor. Install a new KES key and certificate and remove `kes.skey.next`, as above.
- A stop of the node, a short write or a refused one while a file is written over itself leaves the same bytes. A loss
  of power at that moment relies on the disk not damaging a sector it is writing over. If the disk does damage it, the
  only whole key can be unreadable: the next start is refused, and you install a new KES key and certificate. Or, if an
  older whole key lies at `kes.skey.next` and the damage put a zero byte in `kes.skey`, the next start takes that older
  key ([ADR 0015](../adr/0015-kes-key-written-back-and-checked-reload.md#a-limit-of-the-disk)).

### Keys in memory

A forging node holds its VRF signing key, its current KES key and any BLS voting keys (`--shelley-bls-key`) in the
JVM heap for as long as it runs. A node started with `--start-as-non-producing-node` reads its key files at start too,
and erases its VRF and KES keys once the start is done; the Leios voting thread keeps its copies of the BLS keys. Whatever writes the process's
memory to disk can write the keys with it: a core file or a heap dump holds the whole heap, and a crash report, a
swapped-out page or a hibernation image holds whatever was in the memory it covers. (The KES key file is on disk by
design, see "Rotating the KES key" above; this section is about the copies in memory.) The node does not lock the heap
in memory, and cannot erase every copy of a key in it: the collector moves objects and leaves the earlier copies in
memory it has not reused yet, which no program can address, and locking the whole process would pin a heap of
gigabytes and the stores' native memory. What the node does erase is each key's own array, when a reload replaces it
or forging is disabled, and the working storage of each use. The Leios voting thread is the exception: it votes with
copies of the BLS keys read at start, also on a node started with `--start-as-non-producing-node`, and goes on with
them after a reload replaces the keys or disables forging. To retire those keys, stop the node, and never run a second
node with the same BLS keys, a non-producing one included: both would vote. The reference differs ([#2014](https://github.com/KD5UJC-XYZ/scarab/issues/2014); ouroboros-consensus
`ee9649b0`, `Voting.hs` 275-287 and `NodeKernel.hs` 833-844): it opens each new vote round with the keys of the
credentials in force, and with none while forging is disabled; a round already open keeps its keys. The
[threat model](../security/threat-model.md) lists what that leaves. [ADR 0024](../adr/0024-adopt-the-upstream-kes-agent.md) accepts that copy;
what follows keeps it off disk.

**The launcher.** The release image and the Nix network apps start the node through `scripts/scarab-jvm`, which sets
the core file limit to 0, removes the variables that add JVM options from the JVM's environment, and starts the JVM
with no crash report, no core file of its own on a crash (the host's `kernel.core_pattern` can still take one, see
below), no heap dump and no attach. [launcher.md](launcher.md) lists what it sets and what each option stops, the
variables it reads and removes, and which JVM options may be added on a forging node. A JVM started without it, by a
command of your own or an entry point that does not go through it, gets none of this.

**Never diagnostics on a forging node.** Diagnostics ([launcher.md](launcher.md#diagnostics)) turn all of it off. A
crash report, a core file or a heap dump of a node that has loaded keys can then hold them: keep such a file as you
keep the key files, never attach it to a bug report, and delete it. Run diagnostics only on a separate node that has
never loaded keys, such as a relay with no key files. A node started with `--start-as-non-producing-node` has read its
key files at start and is not such a node. A KES key that may have leaked is replaced by a new KES key and certificate
("Rotating the KES key" above); a VRF key only by a new pool registration.

**What stays with the operator.** The launcher cannot set the rest: where the host puts core files, swap and
hibernation, who can read the process, and the account it runs as.

- **Core files.** `kernel.core_pattern` is the host's, for containers too. When it pipes cores to a program
  (`|/usr/lib/systemd/systemd-coredump ...`), the kernel hands the program the dump whatever the core file limit, and
  the program decides: systemd-coredump stores no core for a limit of 0, and with `Storage=none` and
  `ProcessSizeMax=0` in `coredump.conf` it stores none at all. A JVM started without the launcher, or in diagnostics,
  needs the limit where it starts: `docker run --ulimit core=0`, `ulimits: {core: 0}` in a compose file,
  `LimitCORE=0` in a systemd unit, `ulimit -c 0` in a shell.
- **Swap and hibernation.** A page of the heap can be swapped out, and stays on the swap device until it is
  overwritten; hibernation writes all of memory to disk. Run the producer with no swap, or with swap encrypted under a
  key made at each boot, and with hibernation off. `--memory-swap` equal to `--memory` keeps a container out of swap
  where the kernel accounts for swap; `MemorySwapMax=0` does it in a systemd unit, with cgroup v2's memory controller.
- **Reading the process.** A process of the node's user, or root, can read the node's whole memory through
  `/proc/<pid>/mem` or `ptrace`, attach or no attach, unless `kernel.yama.ptrace_scope` limits it: 1 allows it only
  to the node's ancestors, to a tracer the node declares (it declares none) and to root, 2 only to root
  (`CAP_SYS_PTRACE`), 3 to nobody until the next boot. The setting is the host's, and holds in containers: a
  `docker exec` into the node's container runs as its user, so at 0 it can read the node's memory, and whoever can
  use a rootful Docker daemon's socket is root on the host. Do not checkpoint a producing container
  (`docker checkpoint`): that writes its memory to disk.
- **A user of its own.** Run the node as a dedicated user that runs nothing else, and owns the key directory. The
  image runs as `10001:10001`; on a host, make an account for the node rather than sharing one.
- **Where files land.** When a crash report or a heap dump is turned on, point `-XX:ErrorFile` or
  `-XX:HeapDumpPath` at a directory only the node's user can read, on an encrypted file system, and delete the files
  once they have been read.

The [threat model](../security/threat-model.md) reviews key material in the running node under boundary B7.
