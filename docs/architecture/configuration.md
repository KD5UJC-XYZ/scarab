<!-- SPDX-License-Identifier: Apache-2.0 -->
# Configuration and topology files

Part of [Architecture](../architecture.md).

## Configuration and topology files (`--config`, `--topology`)

`NodeConfig` (`NodeConfig.scala`) reads the Haskell node's `config.json` as `Cardano.Node.Configuration.POM`
does: the genesis file names (`ByronGenesisFile` or `GenesisFile`, `ShelleyGenesisFile`, `AlonzoGenesisFile`,
`ConwayGenesisFile`, `DijkstraGenesisFile`, `CheckpointsFile`) with their hashes, `Test<Era>HardForkAtEpoch`,
`RequiresNetworkMagic`, `PBftSignatureThreshold`, `LastKnownBlockVersion-*`,
`ExperimentalHardForksEnabled`, `ConsensusMode`, `PeerSharing`, `DiffusionMode`, `SocketPath`, `DatabasePath`
and `MempoolCapacityBytesOverride`. Parsing is pure (`NodeConfig.parse(build)(text, strict)`; `strict`, used for
`--config`, insists on what `cardano-node run` insists on), and a failure is a `ConfigError`. The keys that do
not shape the node are kept in `ConfigSettings` and logged; `ConfigSettings.unsupported` names the ones that ask
for something not implemented (the Dijkstra era, Genesis syncing, hard forks triggered by a version, peer
sharing).

`StartFiles.read(build)(config, source)` reads the files the configuration names, in the reference's order: Byron,
Shelley, Alonzo, Conway, Dijkstra, then the checkpoints. Each is read once, checked against the hash the
configuration lists (`StartFile`) and decoded before the next is opened, so of two faulty files the first is the one
refused. The Byron hash is the blake2b-256 of the canonical JSON (sorted keys, no whitespace), the others the
blake2b-256 of the file's bytes. A mismatch is `ConfigProblem.GenesisHashMismatch(role, file, expected, actual)`. It
runs for a genesis directory and for `--config`, before anything is derived from the files; the Shelley hash is also
the initial Praos nonce, so the bytes hashed are the bytes used. `NodeSetup.fromConfigFile(build)(config, genesisDir)` resolves
the names against the configuration's directory (or `genesisDir`), as the reference does; `Main.configured`
completes the options (the peers of the topology after the `--peer` ones, and, with `--config` only, the socket,
database and mempool capacity of the file as defaults of their flags).

`Topology` (`Topology.scala`) is the P2P `topology.json` (`Cardano.Node.Configuration.TopologyP2P` and
`Ouroboros.Network.OrphanInstances`): `localRoots` (groups with `accessPoints`, `valency` or `hotValency`,
`warmValency`, `advertise`, `behindFirewall`, `diffusionMode`, `trustable`), `publicRoots`, `bootstrapPeers`,
`useLedgerAfterSlot` and `peerSnapshotFile`. `Topology.peers` is what this node follows: local roots, then
bootstrap peers, then (only if neither names one) public roots, without repeats. Its numbers are read with the
`FromJson` mirrors of the reference's types, the same under every build (#1552): the valencies as the 64-bit `Int`,
held as `Long` until `LocalRoots.fromGroups` fits them to their group, `useLedgerAfterSlot` as any number floored
into a `Word64` slot (`Scientific.floorWord64`, which refuses a number from 2^64 up that the reference wraps), and
a relay's port as an `Int` inside `parseMaybe`, so a relay without one, or with one that is not an `Int`, is a DNS
SRV name, kept as written with a `.` appended (`DnsName.fullyQualified`). The reference's refusals are kept (the
unspecified address; an empty bootstrap list with no trustable local root). A key `networkTopologyFromJSON` does
not read, the legacy `Producers` among them, is ignored under every build (#1554).
