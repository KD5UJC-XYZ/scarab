<!-- SPDX-License-Identifier: Apache-2.0 -->
# Ledger state against the Haskell node

Part of [Running the node and the devnet scenarios](../running.md).

## Ledger state against the Haskell node (the oracle, roadmap K1)

Following a chain shows that valid blocks are accepted. The oracle compares the ledger state too, in a
projection (what that leaves out is listed below): at the first block of every epoch the Scala node
writes a digest of its state (`--dump-state`), the
reference image's `db-analyser` stores the Haskell ledger state after the same block, and
`scripts/oracle_compare.py` decodes that snapshot (`scripts/oracle/`) into the same projection and
compares. The projection is the one the devnet comparison uses (`Projection.node`): UTxO, fees,
deposits, treasury, reserves, accounts, pools and their parameters, DReps, the three stake snapshots,
the reward update, the pool distribution, protocol parameters, block counts, the Praos nonces and
opcert counters and, from Conway, the governance state (proposals and votes, committee, constitution,
ratification state, DRep distribution, committee hot keys, donations).

A map with more than 64 entries is reduced to its entry count and the sum, modulo 2^256, of the
SHA-256 of each entry's text (key, a NUL byte, compact JSON with sorted keys), plus that sum for each
of sixteen buckets of the key hash; a difference names the buckets, which narrows it to a sixteenth of
the entries. The UTxO set is one such map (`StateDump.scala`, `scripts/oracle/digest.py`; a
shared test vector keeps the two in step). A difference is drilled down with `--dump-state-full` on the Scala
side and `oracle_compare.py project --full` on the Haskell side.

On a public network (Preview shown; the configuration files are those of "Preview" above):

```sh
# 1. A Haskell node that syncs the network. PraosMode and a plain topology (the peer snapshot and the
#    checkpoints file of the official Preview configuration are not needed); 6 CPUs, db outside the checkout.
D="${SCARAB_DATA_DIR:-/tmp/scarab}"
mkdir -p "$D/haskell-preview-config" "$D/haskell-preview-db" "$D/haskell-preview-ipc"
cp "$D"/preview/config/*.json "$D/haskell-preview-config/"
#    edit config.json: "ConsensusMode": "PraosMode", remove CheckpointsFile and CheckpointsFileHash;
#    topology.json: {"bootstrapPeers": null, "localRoots": [{"accessPoints": [{"address":
#    "preview-node.play.dev.cardano.org", "port": 3001}], "advertise": false, "valency": 1, "trustable": true}],
#    "publicRoots": [{"accessPoints": [], "advertise": false}]}
docker run -d --name scarab-k1-haskell-preview --cpus 6 --memory 32g --user "$(id -u):$(id -g)" \
  -v "$D/haskell-preview-config":/config:ro -v "$D/haskell-preview-db":/db -v "$D/haskell-preview-ipc":/ipc \
  --entrypoint cardano-node cardano-reference-11.1.3:local run --config /config/config.json \
  --topology /config/topology.json --database-path /db --socket-path /ipc/node.socket --port 3001 --host-addr 0.0.0.0

# 2. The Scala node from genesis, writing a digest at every epoch boundary (the same configuration as above).
java -XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges -Xmx3g -cp "$(cat node/target/runtime-classpath.txt)" xyz.kd5ujc.scarab.node.Main follow --genesis-dir "$D/preview/config" \
  --peer preview-node.play.dev.cardano.org:3001 --db "$D/preview-scala-db" --keep-snapshots 2000 \
  --dump-state "$D/preview-dump" --dump-state-at epoch-boundaries

# 3. The Haskell side: db-analyser over the node's ChainDB, one projection per epoch (Docker, parallel
#    segments; 86400 slots per epoch on Preview). It reads the ChainDB in place, read-only; --live leaves
#    out the chunk a running node still appends to. A chain that begins with Byron epochs names them:
#    preprod --epoch-slots 432000 --byron-epochs 4 --byron-epoch-slots 21600 (mainnet: --byron-epochs 208).
python3 scripts/oracle_compare.py reference --config "$D/haskell-preview-config" --db "$D/haskell-preview-db" --live \
  --work "$D/preview-ref-work" --out "$D/preview-ref" --epoch-slots 86400 --jobs 5 --seed-every 60

# 4. Pair the projections with the Scala digests by block and compare (run it again as either side grows).
python3 scripts/oracle_compare.py diff --reference "$D/preview-ref" --dump "$D/preview-dump" --results "$D/preview-diff.json"
```

`reference` chains `db-analyser --store-ledger <slot> --analyse-from <previous snapshot>` (Docker, `--cpus 2
--memory 16g` each): a seed pass over the chain stores the state at every `--seed-every`-th epoch, and each
segment of that many epochs then continues from its seed in a worker of its own. Each epoch costs one
snapshot load, one epoch of blocks and one snapshot write (5 s with a tiny state, about 30 s at one
million UTxO entries); the snapshot is projected, the previous one deleted, and the projection written to
`<out>/<slot>-<hash>.json` with a line in `<out>/index.jsonl`; a restart skips the epochs in the index. Each line names the
version of the projection (`PROJECTION`, [`scripts/oracle/ledger.py`](../../scripts/oracle/ledger.py)): `reference` and `diff` refuse an
index with a line of another version or of none, whose projections have to be made again.
`<out>/source.json` has what the rows were made of: a hash of the database's `secondary` files, one of `config.json`
and the genesis files it names, the analyser's release,
`--live`, `--full-ledger-validation`, `--threshold` and the epoch lengths. An `--out` whose rows are of another source,
or which has rows and no `source.json`, is refused; a chain that has only grown since is the same one. The command
checks both hashes again at its end. It ends with an error when `db-analyser` fails, rejects a block, or stores no state for an epoch its
chain reaches.
`db-analyser` needs a ChainDB of its own, which it may repair: it opens the newest chunk for writing, and rewrites that
chunk's index when it finds the chunk finished. The one it gets, in `--work`, holds copies of the chunks from the newest
back to the first with a block in it, and symbolic links to the older ones, which its container has read-only. When it
wants to repair an older one too, as when the newest was cut inside its first block, it fails, and so does the command:
let a node open the database first. The command also fails when `db-analyser` cut a copy at a damaged block, as its chain
would end there. `--db` is never written to and has to stay in place until the command ends. It is
refused when its `immutable` directory or a file in it is a link, or when it has `.epoch` files, which `db-analyser`
would convert, or a chunk with blocks but without its `secondary` file; `--work` and `--out` have to be outside it and apart from each other, and must be directories of the
command's own: it refuses a symbolic link directly in either, but does not look for hard links or mounts there. `--work` keeps nothing for the next run.
`--network-none` runs each `db-analyser` with Docker networking disabled, and `--full-ledger-validation`
has it apply every block with the full ledger rules instead of reapplying it, as the reference-loading
acceptance does ([haskell-snapshots.md](../design/haskell-snapshots.md) section 12).

The Scala side does not need the network either: a Scala `--db` directory that holds only `immutable/` is
replayed from genesis (about 200 to 1,100 blocks/s depending on load and era) and writes the same digests.

Without a Haskell node that has synced the network, the Scala node's own immutable store can be exported
as a Haskell ImmutableDB (`oracle_compare.py export --scala-immutable <db>/immutable --out <dir>
--chunk-slots 4320 --magic-file <a protocolMagicId file> --verify-against <a Haskell node's ChainDB>`). The
blocks are the same bytes; only the chunk, primary and secondary index files are written. Against the chunks a
Haskell node synced from the Preview relay, the first 2,943 chunks (slots up to 12.7 million, epoch 147)
of the export are identical byte for byte, files and indexes. `--chunk-slots` is ten times the security
parameter of the Byron genesis (Preview 4320, Preprod and Mainnet 21600).

The recorded Preview run (2026-10-14) ran the Haskell node
(`csl-k1-haskell-preview`, `--cpus 6`), the Scala node from a frozen copy of the build (`csl-k1-scala-preview`,
`--cpus 6 --memory 10g`, `-Xms3g -Xmx3g -XX:+UseG1GC -XX:MaxGCPauseMillis=20`; `run.sh` resumes from its
database) and a loop (`watch.sh`) that repeats steps 3 and 4 every 20 minutes. About 1.8 epochs per minute on
both sides while the other is also syncing.

On a devnet cluster: `python3 scripts/devnet.py e2e --oracle` (or `soak --oracle`, or `follow --dump-state`
then `oracle`) runs `db-analyser` inside the reference container on a copy of node 1's ImmutableDB and
compares at every epoch boundary the follower digested (`scripts/oracle/devnet.py`); the summary is in
`oracle-summary.json` of the run directory and in the `oracle` block of `e2e-summary.json`.
An analyser applies its own release's rules and writes that release's `state` layout, so each build is judged by
one of its own (`ANALYSERS`, [`scripts/oracle/analyse.py`](../../scripts/oracle/analyse.py)): the `11.1` build by the
one every reference image has, 11.1.3's, the `11.2` build by 11.2.4's and the `12.0` build by 12.0.1's. No image has the
last two. Take the one you need out of its pinned release archive once and name it in the run:

```sh
python3 scripts/prepare_reference_image.py --release 11.2.4 --download --analyser "$D/analyser-11.2.4"
python3 scripts/devnet.py e2e --node-image cardano-reference-11.2.4:local --reference-build 11.2 \
  --oracle --analyser "$D/analyser-11.2.4/db-analyser"

python3 scripts/prepare_reference_image.py --release 12.0.1 --download --analyser "$D/analyser-12.0.1"
python3 scripts/devnet.py soak --node-image cardano-reference-12.0.1:local --reference-build 12.0 \
  --oracle --analyser "$D/analyser-12.0.1/db-analyser"
```

`e2e` runs no pool of 12.0.1, so the `12.0` build is judged in `soak`, whose chain is in Conway.

The comparison checks the SHA-256 of the program the container runs and records it under `analyser` in the summary.
11.2.4's refuses a node configuration that names a genesis file without its hash, and `cardano-testnet` writes none, so
on a devnet it reads a copy of the configuration with the hashes filled in. 12.0.1's gets the same copy, and would do without the hashes.
It compares nothing when pool 1's node is not of the analyser's own release (11.2.1's is not 11.2.4's, although both
are build 11.2; nor is a node of 12.0.0 judged, although its archive holds the same `db-analyser` as 12.0.1's) or a start in the follower's log is not of its build; `devnet.py oracle` finds that out before it stops
the follower. A build without an analyser of its own is refused. `oracle_compare.py reference`, `project` and `compare` take
`--reference-build 11.2` and `12.0` too, `reference` with the same `--analyser`.

The projection and the digest must have the same fields, and every ledger map the same keys. Only the Scala digest may have more, and
only the fields its one form for all eras has for another era: `ppup` from Conway and `gov` before it but for its `donation`, both
only with the empty value the Scala node can write there, the parameters the era does not have, and `format`, the digest's own (`scala_only`, [`scripts/oracle/compare.py`](../../scripts/oracle/compare.py)).
A snapshot is read only when its `state` and `tables` end where their content does and have the checksum in `meta`, which the
three releases compute alike.

**A match is not equality of the whole state.** What is compared is a projection of it. The table names the omissions known, in any
era that has the part; it does not claim to be complete. The list is `NEVER_COMPARED` in
[`scripts/oracle/ledger.py`](../../scripts/oracle/ledger.py), and each summary has it once, under `neverCompared`:

| Never compared | Why |
|---|---|
| the block number of the tip | the Scala digest has no field for it |
| the tip in the header state | only the ledger state's own tip is projected |
| the slot, time, epoch and Peras round at which each era began and ended | the Scala digest has no field for it |
| the transition counter of the hard fork | the Scala digest has no field for it |
| the Peras state | the Scala digest has no field for it |
| the last slot of the protocol state | the Scala digest has no field for it |
| the nonce of the previous epoch | the Scala digest has no field for it |
| the slot of the last tick | the Scala digest has no field for it |
| the AVVM addresses set aside for Allegra | the Scala digest has no field for it |
| a reward update still in progress | projected as null, as the Scala node projects its own |
| the non-myopic likelihoods of the pools and their pot, in the epoch state and in a reward update | the Scala digest has no field for it |
| the pool and the kind of each part of a reward, and a reward of zero | both sides write the amount a credential is paid, where there is one |
| the instant stake | the Scala digest has no field for it |
| the cost models of the parameters | the Scala digest has no field for it |
| the encoding of the cost models proposed before Conway | their values are compared |
| the parameters of the previous epoch and those of the next | the Scala digest has no field for it |
| what a rational parameter has beyond a double | both sides write a double |
| the values a parameter change proposes, from Conway | both sides write the keys it sets |
| the parameters of the enact state but the protocol version, and its treasury | the Scala digest has no field for it |
| the actions the governance pulser enacts, but for their ids | both sides write the ids |
| the proposals, DRep states and pool distribution saved for the governance pulser | the Scala digest has no field for it |
| a pool's record in a stake snapshot: its stake and stake ratio, its owners and their stake, its VRF key, pledge, cost, margin, number of delegators and account | the Scala digest has the pools' ids only; under 12.0 the set snapshot's pools with a delegator, and their stake, are compared as `stakeDistrib` |
| the stake ratio and VRF key of a pool in the leaders' distribution, which 11.1 and 11.2 store | the Scala digest has no field for it |
| the epoch of the mark snapshot | the Scala digest has no field for it |
| the index of the pools' VRF keys | the Scala digest has no field for it |
| the operator and the VRF key in a pending re-registration | the Scala digest has no field for it |
| a pool's relays, metadata and delegators | the Scala digest has no field for it |
| the network of a reward account, and whether a pool's is a key's or a script's | the Scala digest has no field for it |
| the certificate pointers of the accounts before Conway | the Scala digest has no field for it |
| what the Scala node alone holds of Dijkstra's own parts: its parameters, the pools' BLS keys, the Leios committee and the endorser-block announcements | the Scala digest has no field for them; `notProjected` names what the reference held |

The state queries of `soak` do compare the whole new-epoch state, byte for byte: `DebugNewEpochState`, asked of both nodes at the
same point while the network runs ([`scripts/devnet/ledgercompare.py`](../../scripts/devnet/ledgercompare.py)).

What only a Dijkstra state can hold is named for the state that holds it: Dijkstra's own protocol parameters, a pool's BLS key,
the Leios committee with its size and the age limit of its keys, and the two endorser-block announcements. Any of it in a state before
Dijkstra stops the comparison with an error. A Dijkstra state, which only 12.0.0's layout is read in, is compared
without it, and the digest's log line, its row in `oracle-summary.json` and the output of `compare` and `diff` list what the state held of it
under `notProjected`: a match there says nothing about those parts. 12.0.0's files are read in Conway and Dijkstra only. They hold no
pool distribution, so `stakeDistrib` is derived from the set snapshot as 12.0.0 derives it. The commands do not
copy a node's endorser-block store (`leios.*.db`), without which `db-analyser` cannot apply a block that certifies an
endorser block.

The first epoch of a chain the follower started in Byron has no digest (the follower digests an epoch
when it sees the epoch number change in Shelley-based blocks).

A digest is compared only when its block, by header hash, is on both final chains: in node 1's ImmutableDB
(`db-analyser --show-slot-block-no`) and on the follower's final chain
([`scripts/oracle/finality.py`](../../scripts/oracle/finality.py), #91). The follower's chain is rebuilt from its
whole log and the rebuild fails rather than guess:
- Every `started` line begins a session from Origin. A session restored from a database cannot be modelled from
  the log and fails.
- Every `extended` must follow the tip by block number and slot. Every `rolledBack` must start at the tip and
  remove exactly its `depth`, and every `connected` must intersect on the chain.
- A malformed line, or a log that ends inside a line, fails.
- The rebuilt tip must be the follower's final tip. To record it, the harness stops the follower's only peer,
  reference node 1 (SIGSTOP inside the reference container; nodes 2 and 3 keep the chain growing), reads the
  follower's `/tip` until two readings agree, removes the follower and continues node 1 in cleanup, and
  writes the tip to `follower-tip.json` only once the follower is confirmed gone (`stop_follower`;
  `devnet.py oracle` does the same when the follower is still running).

Any other digest is excluded with its reason, and the summary counts both kinds (`compared`, `matched`,
`excluded`, `excludedByReason`, `exclusions`, `epochsWithoutMatch`, `finalChainsAgree`, `scope`):

| Reason | Meaning |
|---|---|
| `rolledBack` | Neither final chain holds the block: the follower's log shows it rolled back a short fork's block. |
| `notFinalOnFollower` | The reference's final chain does not hold it; the follower still held it, less than `k` deep, when it stopped. |
| `notYetImmutable` | The block is after the reference's immutable tip when the comparison ran. |
| `rolledBackOnFollower` | Immutable on the reference; the follower rolled it back within its volatile part (after its immutable tip), so it can still adopt it. |

The comparison fails in five cases:
- on any difference or error in a compared digest;
- when the final chains disagree: the follower's immutable tip, the block with `k` blocks after it as in the
  reference's ChainDB, is not on the reference's chain, and the reference's immutable tip is not on the
  follower's (`diverged`);
- on a digest of a block the follower's log never extended (`unlogged`);
- when the first block of an epoch on the follower's final chain has no digest that was compared and matched
  (`boundaries`; the epochs are counted from the genesis files). A block after the reference's immutable tip is named
  there and does not fail, and neither does one that is `notFinalOnFollower`, provided another whole state of its epoch
  matched, a digest's or one of the run's own comparisons (`compare.jsonl`);
- when no digest was compared and matched.

An excluded digest is not evidence of agreement: `epochsWithoutMatch` lists the epochs that have only such
digests, and `boundaries` every epoch without a match. When a boundary block is rolled back, the follower digests its
replacement too.
