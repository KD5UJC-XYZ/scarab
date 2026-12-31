<!-- SPDX-License-Identifier: Apache-2.0 -->
# Configuration, topology, peers and networks

Part of [Running the node and the devnet scenarios](../running.md).

## Configuration and topology files

`--config <config.json>` reads the Haskell node's configuration file (JSON; a YAML file written in JSON
syntax works, full YAML does not) the way `cardano-node run` reads it (`Cardano.Node.Configuration.POM`),
and `--topology <topology.json>` its P2P topology (`Cardano.Node.Configuration.TopologyP2P`). The public
Preview, preprod and mainnet files are the tests (`ConfigSuite` over `fixtures/<network>/genesis`).

The node reads the flat configuration, every key at the top level, the only form cardano-node 11.1.3
reads. cardano-node 11.2.4 also reads a second form, the cardano-config envelope (`$schema`, `Version`,
`MinNodeVersion` and every setting nested under `Configuration`), which its release ships as
`configuration/cardano/mainnet-config.json`. It tells the two apart by a top-level `Configuration` key
(`classifyConfigurationFile`). Which form the node reads depends on `--reference-build`:

- `11.2` reads both, as cardano-node 11.2.4 does. An envelope goes through cardano-config 2.2.3.0's reader and
  resolution (its format version migrated, the role's defaults under the file's sections, the command line's
  `--database-path`, `--socket-path`, `--start-as-non-producing-node` and `--forge` keys over the file, then the checks)
  and is adapted to the node's configuration as 11.2.4's `CardanoConfigAdapter` adapts it. At start the node
  prints the reference's `cardano-config:` lines: that it resolved the configuration, then each warning. The
  envelope's `HermodTracing`, a file of its own or the options inline, sets the log severities over the root's
  `Notice` alone, not over the node's defaults, as trace-dispatcher reads it. The genesis files are looked up
  next to the configuration. Of `Network`, `EgressPollInterval`, `ProtocolIdleTimeout`, `TimeWaitTimeout`,
  `ChainSyncIdleTimeout` and `TxSubmissionInitDelay` are used, under `12.0` too; a `TxSubmissionLogicVersion` or `ResponderCoreAffinityPolicy`
  other than the default is checked, not used, and named at start. What the node does not do yet is tracked in
  [#1002](https://github.com/KD5UJC-XYZ/scarab/issues/1002): a `DatabasePath` that splits the immutable and
  volatile databases is refused, and the reference's own command-line parse (its gRPC flags among them) is not
  run.
- `12.0` reads both, as cardano-node 12.0.0 does: an envelope the same way, through cardano-config 5.0.0.0, whose
  documents are of format version 5. An older document is migrated, and refused where it names no Dijkstra genesis,
  which format 5 requires under `Protocol`; under `11.2` a document of format 5 is refused as newer than its reader.
  Of a key the document repeats the last value counts, under `11.2` too.
  Of the settings the format adds, `Consensus.PreparedForging` and `Leios.AnnouncementAgeLimits` are used; `Peras.PerasEnabled`, the settings of `Network.TxSubmissionLogic`
  and `Network.ResponderCoreAffinityPolicy` are read and checked, and not used, and the start report names those that
  ask for more than the default
  ([#1979](https://github.com/KD5UJC-XYZ/scarab/issues/1979)).
- `11.1`, the default, reads every file flat, as cardano-node 11.1.3 does, and refuses an envelope, as 11.1.3
  does, for its missing `ByronGenesisFile`.
- `leios-rc-2026w51` refuses an envelope with `ConfigError` `CardanoConfigEnvelope`.

In a `--genesis-dir` directory an envelope is refused under every `--reference-build`, with `ConfigError`
`CardanoConfigEnvelope`.

Under the other builds, use the network's flat configuration: for mainnet, `configuration/cardano/mainnet-config.json`
of cardano-node 11.1.3; for any network, a published `config.json` without a top-level `Configuration`
key. The genesis files and their hashes do not depend on the form, and cardano-node 11.2.4 reads the
flat file too, so one flat file serves both nodes. Converting an envelope by hand takes more than
moving each section's keys to the top level: cardano-config renames some keys
(`TargetNumberOfRootPeers` is `DeadlineTargetNumberOfRootPeers` in the envelope,
`MempoolCapacityBytesOverride` is `CapacityBytesOverride`) and drops `LastKnownBlockVersion-Major`
and `-Minor`, which a flat `--config` file must name, with `-Alt`. The table below is the flat file's.

What the configuration does (each number is read as the reference's `FromJSON` instance of its type reads it, so a
number written as a JSON string is refused, and an exponent as written, `5e18446744073709551616` among them, wraps as
the reference's 64-bit `Int` does):

| Key | Use |
|---|---|
| `ByronGenesisFile` (or `GenesisFile`), `ShelleyGenesisFile` (or `GenesisFile`), `AlonzoGenesisFile`, `ConwayGenesisFile` | the genesis files, looked up next to the configuration (or in `--genesis-dir`); required; `GenesisFile` next to the specific name is an error |
| `ByronGenesisHash`, `ShelleyGenesisHash`, `AlonzoGenesisHash`, `ConwayGenesisHash` | verified against the files: the Byron hash is that of the canonical JSON of the file, the others the blake2b-256 of the file's bytes (`cardano-cli genesis hash`). A mismatch is a `ConfigError` of kind `GenesisHashMismatch` that names the file, the listed and the actual hash; a hash that is not 64 hexadecimal digits is refused. The check runs for `--genesis-dir` too |
| `DijkstraGenesisFile`/`Hash` | read only when experimental hard forks are enabled: the file is then required, its listed hash is verified, and it is parsed as the reference's `FromJSON DijkstraGenesis` (a file that does not parse stops start-up with a `ConfigError` naming the field). Otherwise both fields are ignored. The node does not enter the Dijkstra era. The `12.0` build always reads both, as cardano-node 12.0.0 does: it requires the file (the hash is optional), and a genesis directory without the key names it `dijkstra-genesis.json` |
| `TestDijkstraHardForkAtEpoch`/`Version` | read as unsigned 64-bit values only with experimental hard forks enabled; retained without activating Dijkstra. The `12.0` build always reads them, and its greatest major version is 12 with or without experimental hard forks: the chain enters Dijkstra at the epoch, or without one when its protocol version reaches 12 |
| `EgressBudgetMbps`, `LeiosAdaptiveEndorsements` | the `12.0` build ignores both, whatever their value, as cardano-node 12.0.0 does. W49 applies a positive egress budget and disables scheduling at nonpositive rates. W49 reads the adaptive endorsement settings for forging. |
| `PreparedForging` | the Leios build reads a boolean (default true): true prepares a block one slot before a slot the pool leads; false forges every block at its slot, and such a block certifies and announces no endorser block. It replaces `PreparedForgingLeadSlots`, which is no longer read, as in the reference since rc-2026w50. The `12.0` build reads `PreparedForging` as the Leios build does; `11.1` and `11.2` ignore both |
| `LeiosAnnouncementAgeLimits` | the Leios build and `12.0` read an object of `Send` and `Receive`, both required, in seconds (defaults 300 and 600). An announcement older than `Send`, from its slot's onset, is not relayed, nor its endorser block offered; a peer that relays one older than `Receive` is disconnected. `Send` must cover the time votes are relayed for, from the slot's onset three announcement periods, the vote period and the diffusion period, or a peer that connects late is sent votes without their announcement and disconnects. The age of every downstream peer's immutable tip, and its `Receive`, must exceed `Send` by the second the log may keep an expired entry and by what clocks and delivery differ, or that peer refuses the announcement. The node checks neither, as the reference does not. A negative `Send`, or a `Receive` not above `Send`, stops start-up. Every node's `Receive` must exceed its upstream peers' `Send`, so a test network that lowers them lowers them on all of its nodes. `11.1` and `11.2` ignore it |
| `LeiosDbConfig`, `LeiosMinOfferLead` | the Leios build and `12.0` ignore both keys. An existing configuration can retain `SQLite`, `InMemory` or any other value of `LeiosDbConfig`; the node opens its persistent endorser-block store at `<db>/leios`. Give `follow` a directory through `--db` or `DatabasePath`. `11.1` and `11.2` keep validating the legacy backend selector and report it as unused. [Persistence](../architecture/persistence.md) |
| `EgressPollInterval` | W49 reads seconds (default 0) and bounds the wait after an exhausted batch to 0–200 ms, including when the budget is disabled. The `11.2` and `12.0` builds read it the same way: their node-to-node writers send what is queued in batches and, once nothing is left to send, wait out the rest of the interval. The `11.1` build ignores it |
| `ProtocolIdleTimeout` | read by the `11.2` and `12.0` builds, in seconds (default 5): how long a connection that neither side uses stays open. Under the other builds it is ignored, though their references read it |
| `TimeWaitTimeout`, `ChainSyncIdleTimeout`, `TxSubmissionInitDelay` | read by the `11.2` and `12.0` builds, in seconds: how long a closed connection is held before its address is used again (default 60), how long a ChainSync client served may take to ask for the next header (default 3373; 0 or less is no limit), and how long the node waits, from the start of a peer's TxSubmission2, before it first asks that peer for transactions (default 60, on every connection and in either `ConsensusMode`; until it has passed, no transaction reaches the mempool from that peer). The other builds ignore them, though their references read them: they keep the first two defaults and ask at once |
| `ResponderCoreAffinityPolicy`, the older `ForkPolicy` | the `11.2` and `12.0` builds read `NoResponderCoreAffinity` or `ResponderCoreAffinity`, refuse any other value with cardano-node's words, and report the key as unused, since nothing in the node is bound to a core. The other builds ignore them |
| `LedgerDB`, deprecated `SnapshotInterval`/`NumOfDiskSnapshots` | the reference's backend, query-batch and snapshot settings are parsed and retained; explicit settings are reported as recognised and unused, and do not configure Scarab's store |
| `CheckpointsFile`/`Hash` | a configured file is required; its byte hash is verified before parsing. Unique block numbers, each a `BlockNo` read as the reference's `FromJSON Word64` reads it (any notation, never a numeric string), map to 32-byte header hashes, enforced during header and block validation across eras |
| `TestShelleyHardForkAtEpoch` ... `TestConwayHardForkAtEpoch` | the first epoch of each era (`0` for all of them: the chain starts in that era, as Preview); absent for Shelley: the Byron ledger decides |
| `RequiresNetworkMagic`, `PBftSignatureThreshold` | the Byron address magic and the PBFT signing threshold |
| `LastKnownBlockVersion-Major/Minor/Alt`, `Protocol` (must be `Cardano`), `ExperimentalHardForksEnabled`, `ConsensusMode`, `DiffusionMode` | read, validated and logged (`started`). The block version is read as the reference's types: the major and the minor each a `Word16`, the alternative a `Word8`; with `--config` all three keys are required, as the reference's `.:` requires them, and only the alternative may be `null`, which is 0. `GenesisMode` integrates GSM, LoE/GDD, LoP, ChainSync jumping, historicity and devoted BlockFetch across outbound and inbound duplex clients; full canonical header validation applies, as it does in every Praos session. It drops the topology's bootstrap peers with the reference's warning (below) and checks peer snapshots against the immutable point. Praos remains the default. Experimental hard forks (the Dijkstra era) and `Test<Era>HardForkAtVersion` remain unsupported |
| `MaxKnownMajorProtocolVersion` | not read, as no parser of the reference builds reads it: any value is accepted, and a genesis directory's configuration reports it among the keys the node does not read |
| `LowLevelGenesisOptions` | the reference's `EnableCSJ`, `EnableLoEAndGDD`, `EnableLoP`, `BlockFetchGracePeriod`, `BucketCapacity`, `BucketRate`, `CSJJumpSize` and `GDDRateLimit`, each number read as the build's aeson reads its type in `GenesisConfigFlags`: the two periods `DiffTime` (seconds), the bucket settings `Integer`, the jump size a `SlotNo` (an unsigned 64-bit word), and a JSON string never a number; [defaults and resource policy](../design/genesis.md#mechanisms-and-resource-policy) follow the pinned production configuration |
| `PeerSharing` | used by both handshakes and the governor; absent means on for a relay and off with `--forge`, an explicit Boolean wins; set on with `--forge`, the node logs the reference's start-up warning (`networkConfigUpdateWarning`, [logging](logging.md)). Both peers must enable it. Eligible connected peers are asked below the known target; only advertised, previously connected peers with no failures are shared (G1.4) |
| `StartAsNonProducingNode` | a Boolean, default false: start with forging disabled although `--forge` and its files are given, as `--start-as-non-producing-node`, which wins over it (see [dynamic block forging](forging.md#dynamic-block-forging)) |
| `ExperimentalProtocolsEnabled` (also `TestEnableDevelopmentNetworkProtocols`, which must agree) | the highest node-to-node version the node offers and accepts (G4): absent or `false`, **15**, the latest release of cardano-node 11.1.3 (14 and 15 are offered, as the reference does, `Cardano/Node.hs` 456 and `limitToLatestReleasedVersion`); `true`, **16**, which adds the Peras flag to the version data (always sent as false: the node has no Peras mini-protocols). A relay or pool of the reference's same release line needs the same key to agree on 16. An `11.1` or `11.2` node that sets it does not connect to a node of the Leios build that sets it, nor to any `12.0` node: 16 is then their highest common version, and the two sides write its version data differently, as their references do. The public Leios testnet sets it: its relay accepts 14 to 17, and so does the Leios build with the key, where 17 is the version that adds the Peras flag. The `12.0` build offers 16 without the key, as four fields without the Peras flag, and 17 with it. Node-to-client versions 16 to 23 are always accepted; under the Leios build `true` also offers and accepts version 24, as the rc-2026w51 node does (#1810); under the `12.0` build only 23 and 24 are accepted, whatever the key says. The devnet `relay` scenario takes `--max-ntn-version 16` to turn the key on for the Scala node and the Haskell relay |
| `SocketPath`, `DatabasePath`, `MempoolCapacityBytesOverride` (a byte count; `NoOverride` is the default of two blocks) | the defaults of `--local-socket`, `--db` and `--mempool-bytes`, with `--config` only; a flag wins. The reference parses `SocketPath` and never uses it, so taking it is an [approved deviation](../decisions.md#networking-and-local-clients) |
| `AcceptedConnectionsLimit` | an object with `hardLimit`, `softLimit` (each a `Word32`) and `delay` (seconds), all three required, as the reference's `FromJSON AcceptedConnectionsLimit` (`POM.hs` 373-375, cardano-node 11.1.3); default `512`, `384`, `5`. `--max-inbound` overrides `hardLimit` |
| `MaxOutboundConnections` | not a key of the reference, which has no outbound limit: an opt-in limit on the connections the node dials and still uses, a positive integer, read as the reference reads its own `Int` keys and at most 2147483647; absent or `null`, there is none, as in the reference. `--max-outbound` wins over it. A dialled connection counts from its reservation until the governor lets it go or the dial ends, whatever its state: a reused connection of the peer's never counts, nor one the node let go that the peer still uses. Connections to local roots (every local root group, `--peer` included) are left out, as the governor classifies the peer when the dial reserves its connection: a local root's dial is never counted and never refused, also when the peer became a local root while its connect was pending, and a peer that becomes a local root once connected gives its place back when it does. A counted dial at the limit is refused (`ConnectionError.OutboundLimit`, a `connection` line with `what` `refused`) and counts as a failed connection to that peer. The node refuses to start with a limit below a threshold, the governor's largest established target plus its largest established big ledger target (the `TargetNumberOf...` ones, or the defaults of the node's role; in `GenesisMode` also the `SyncTargetNumberOf...` ones), with `ConfigError` `OutboundLimitBelowTargets`, which names the limit and the threshold. The threshold is what the counted dials come to at the governor's targets, not a promise that no dial is refused: after a topology reload or a new answer for big ledger peers moves connected peers from one population to another, the counted dials can exceed it until the surplus connections close, and a limit set exactly at it can then refuse a few dials, each a failed connection. Leave room above it. A topology reload is never refused because of the limit. An [approved deviation](../decisions.md#networking-and-local-clients) |
| `MempoolTimeoutSoft`, `MempoolTimeoutHard`, `MempoolTimeoutCapacity` | the mempool's time limits on the validation of a new transaction, read as cardano-node reads them (`POM.hs` 400-402 and 889-897, cardano-node 11.1.3): each a number of seconds (aeson's `FromJSON DiffTime`, `null` as unset), all three or none; some without the others stops start-up with the reference's `Mempool timeouts must be either all set or all unset`. None set is the reference's defaults, `1`, `1.5` and `5`, so the limits are on by default, as in the reference. A Conway transaction whose validation takes longer than the soft limit is refused (`MempoolTxTooSlow`); the hard limit cuts a validation off, which a local client's Conway transaction gets as that refusal and otherwise ends the submitter's connection; while the held transactions took longer than the capacity to validate, together, a new one waits. [Relay and mempool](../compatibility/relay-and-mempool.md#validation-time-limits) has the detail |
| `EnableRpc`, `RpcSocketPath`, `RpcListenAddress`, `RpcListenPort`, `RpcTlsCertificateFile`, `RpcTlsPrivateKeyFile`, `RpcTlsChainCertificateFiles` | the reference's gRPC server, which this node does not have: the keys are read, and what the reference refuses to start on is refused with its words. Every build refuses a value of another type, and, with a flat `--config` file, `EnableRpc` without `--local-socket` (the reference looks at its flag alone, not at the file's `SocketPath`; an envelope's gRPC server under `11.2` takes the socket the envelope resolves to, its `SocketPath` included). Under `11.2` and the Leios build, `RpcSocketPath` excludes the address, the port and the TLS files; an address or TLS files need the port; the certificate and its key go together, and a chain needs both. cardano-node 11.1.3 reads only the first two keys, and so does the `11.1` build. A configuration that passes starts the node without a gRPC server |
| `MaxConcurrencyDeadline` | the target number of active fetching peers in deadline mode, a `Word` (an unsigned 64-bit word; default 1); preferred-peer handover can temporarily exceed it. A value above 2147483647 is a limit no number of peers reaches, as it is for the reference |
| `MaxConcurrencyBulkSync` | the corresponding bulk-sync fetching-peer target, a `Word` too (default 1) |
| `TargetNumberOfRootPeers`, `TargetNumberOfKnownPeers`, `TargetNumberOfEstablishedPeers`, `TargetNumberOfActivePeers`, and the three `...BigLedgerPeers` | the targets of the peer governor (see "Peer selection"), each an `Int` of the reference (signed, 64 bits wide); absent keys leave the reference defaults. `MinBigLedgerPeersForTrustedState` is such an `Int` too, of any sign: 0 or below is met with no big ledger peer active |
| `PerasEnabled`, `TxSubmissionLogicVersion`, `TxSubmissionMaxUnacknowledgedTxIds`, `TxSubmissionMaxTxIdsToRequest` | read by the `12.0` build, as cardano-node 12.0.0 reads them (a Boolean, `TxSubmissionLogicV1` or `TxSubmissionLogicV2`, and two numbers of 16 bits; any other value is refused), and not used: the node has no Peras, and the two numbers are settings of the V2 transaction submission logic, which it does not run (#1979). With `TxSubmissionLogicV2` the node does not start with a number the reference stops at: the first must be 1 to 1489, the second 1 to 65532. The `11.2` build reads `TxSubmissionLogicVersion` alone of them, in the same way, as cardano-node 11.2.4 does. Under the other builds they are ignored |
| everything else (`TraceOptions`, ...) | ignored. With `--genesis-dir` the node names these keys at start in a `configKeysIgnored` warning ([logging](logging.md)); with `--config` it says nothing of them, as cardano-node 11.1.3 says nothing. The warning is an [approved deviation](../decisions.md#genesis-storage-and-keys) |

The W49 node policy shares one egress budget across negotiated node-to-node connections. A
positive `EgressBudgetMbps` sets its decimal megabit rate (250 by default). Zero or a negative
value uses a single W49 batch writer without grants. A bearer obtains its own allowance after the raw handshake.
Local roots have first priority. Other peers draw credit from fresh chain traffic. Pool credit
follows the full registered relay list across stake reordering and is shared by the pool's
addresses, including connections from ephemeral ports. Nodes in `InitiatorAndResponder` mode with a listening address and a budget run a DNS worker that follows the
big-ledger pool map and retains earlier answers on temporary lookup failures.
[Node settings](https://github.com/IntersectMBO/cardano-node/blob/2d43d1c55d653dcdea665f638d24bc5a5349391a/cardano-node/src/Cardano/Node/Run.hs#L1034-L1045)
and [pool allowances](https://github.com/IntersectMBO/ouroboros-network/blob/7732e7ec55aebe14248b4958fd58050a7d723d71/ouroboros-network/lib/Ouroboros/Network/Diffusion/PoolAllowances.hs#L259-L356).

The native W49 oracle supplies grant order and timing for competing bearers, lane choice for
each mini-protocol direction, and pool eligibility and charging on both sides of a reindex.
Scarab's node tests cover the DNS and governor inputs to these rules. A joint native replay
that derives standing and indexes from the same governor events and DNS answers remains open.
[Native fixtures](../../network/src/test/resources/upstream/w49-egress/README.md)
and [interoperability tracking](https://github.com/KD5UJC-XYZ/scarab/issues/1573).

The Leios settings follow `cardano-node` [b004fe0c's configuration reader](https://github.com/IntersectMBO/cardano-node/blob/b004fe0c50913dcdaa827a98e68a43d0ccce152a/cardano-node/src/Cardano/Node/Configuration/POM.hs#L390)
and [Leios instances](https://github.com/IntersectMBO/cardano-node/blob/b004fe0c50913dcdaa827a98e68a43d0ccce152a/cardano-node/src/Cardano/Node/Configuration/Leios.hs#L24).
An absent adaptive-endorsement object disables adaptation; a present object defaults to enabled.
Its other fields are still checked when `Enabled` is false. Optional `null` values count as absent.
`LedgerDB.Snapshots` accepts an object or the named `Mithril` policy. It cannot coexist with non-null
flat snapshot fields inside `LedgerDB`. A nested snapshot interval or count takes precedence over
the deprecated top-level value; both values must parse. A named policy uses its complete defaults.
The selected `--reference-build` supplies the default delay range: 300–600 seconds for `11.1`
and 300–21600 seconds for `11.2` and `leios-rc-2026w51`, following `mithrilSnapshotPolicyArgs` in
[release consensus](https://github.com/IntersectMBO/ouroboros-consensus/blob/82ecba329d7d054340bf707d44fe6e9ac27cec40/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/Snapshots.hs#L673),
[11.2 consensus](https://github.com/IntersectMBO/ouroboros-consensus/blob/808e400545729b1246ba4393c69326ec4a04a730/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/Snapshots.hs#L672)
and [Leios consensus](https://github.com/IntersectMBO/ouroboros-consensus/blob/34a515b82439260f08513b6a4655a32e0caf634b/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Storage/LedgerDB/Snapshots.hs#L646).
Both `MinDelay` and `MaxDelay` must be present to override that range; an incomplete pair uses
the whole default range. These retained reference settings do not configure Scarab's snapshot scheduler.
These parsing checks do not establish Dijkstra ledger validation or public-testnet production support;
see [the integration gaps](../leios.md#124-what-still-stops-this-node-following-the-testnet).

The topology needs `localRoots` and `publicRoots`; `bootstrapPeers` (a list or `null`), `useLedgerAfterSlot`
(above 0: after that slot, `0`: always, below: never) and `peerSnapshotFile` are optional. Its numbers are read as the
reference's `FromJSON` instances read them, the same under every build: a valency (`valency`, else `hotValency`, and
`warmValency`) is an `Int` of 64 bits in any notation, never a numeric string, and a `valency` that is not one falls
back to `hotValency`. An access point with a port is `{"address": <name or IP>, "port": <Int>}`, a name kept as
written with a `.` appended, whatever it is: one that is not a valid DNS name, or not a host name (`relay..example`,
`relay_1.example`), is a root all the same, and only its lookup fails or answers. The address is an IP address when the
reference's `readMaybe` (iproute's `Read IP`) reads one: spaces around it are read, while `1.2.3.4.`, `01.2.3.4` and
`fe80::1%eth0` are domains. Without a port, or
with one that is not an `Int` (`"3001"`, `3001.5`), the address is an SRV relay, its name kept as written and
queried as it is, with no `_cardano._tcp.` put in front, as the reference queries it: write `_cardano._tcp.<domain>`
for a pool's CIP-0155 records (one that is not a valid DNS name gives no peer at its lookup). The unspecified address, an `Int` port outside 0 to 65535 (which the reference wraps), and an empty
`bootstrapPeers` with no trustable local root that names an access point are `ConfigError`s. A key the reference does
not read, the legacy `Producers` among them, is ignored, as every build's reference ignores it: a file with `Producers`
and the two roots is read as one without it, and a file with `Producers` alone is refused for its missing `localRoots`. A topology with no root at
all is not refused, as the reference does not refuse one: the node then has only its ledger peers, or no peer.
As the reference's `readTopologyFile` does, at start-up and at each reload the node logs what it makes of the topology
(`networkConfigUpdateWarning`, or `networkConfigUpdateInfo`, with the reference's text): for a block producer
(`--forge`), ledger peers on, or a `peerSnapshotFile` with ledger peers off; in PraosMode, a `peerSnapshotFile` with
ledger peers off, which is then not read; in GenesisMode, a relay without ledger peers, or with them and no
`peerSnapshotFile`; and in GenesisMode `bootstrapPeers`, even an empty list, which the node does not use: it goes on as
with `null`, from big ledger peers (cardano-node 11.1.3 `TopologyP2P.hs` 66-108).
`useLedgerAfterSlot` and `peerSnapshotFile` are acted on (ledger peers and big ledger peers, below); `advertise`,
`trustable` and the valencies feed peer selection and peer sharing; `behindFirewall` is retained in topology metadata.
SIGHUP reloads the topology, then reads its `peerSnapshotFile` again on its own, as cardano-node 11.1.3 does
(`Run.hs` 596-614, 690-757). A malformed replacement leaves the active settings running, and the snapshot is not
read again; a valid reload preserves original CLI roots and installs the new runtime/governor roots at an
acknowledged generation boundary, once. The snapshot read is then written to what the ledger-peers worker reads,
which takes it at its next rebuild of the stake maps; in GenesisMode the written snapshot, if at another block point
than the one taken last, is checked against the immutable chain again (below), as every topology installed checks the
one taken last.

- **`useLedgerAfterSlot`.** A number above 0: take peers from the ledger once the ledger's tip is at or past that slot;
  `0`: always; below 0, `null` or absent: never (`UseLedgerPeers`). Any JSON number is read, and a positive one is
  floored into a 64-bit slot as the reference floors it: `0.5` is after slot 0. A number from 2^64 up, whose floor the
  reference wraps silently, and a value that is not a number, a numeric string among them, are `ConfigError`s. The official Preview file has
  119231973.
- **`peerSnapshotFile`.** The big ledger peer snapshot, relative to the topology file's directory, read at startup and
  when topology is reloaded while ledger peers are on (`updateLedgerPeerSnapshot`, `cardano-node` `Run.hs`): in PraosMode
  a file that cannot be read is ignored with a `ledgerPeers` event `snapshotIgnored`; in GenesisMode it stops the node at
  start with a `ConfigError`, as the reference stops. Which versions can be read follows the build: under 11.1 a legacy
  (version 1, 2) file is read and then refused at start in either mode; under 11.2 and the Leios build only version 23
  (`NodeToClientVersion`) can be read, so a legacy file is one that cannot be read. A version 1 file's relays are read
  as a version 2 file's are, as 11.1's reader of them reads them alike. `NetworkMagic` is read as a `Word32`, `slotNo` and
  `blockPointSlot` as `Word64`s and a relay's `port` as an `Int`, and one that is not an `Int` is no port (an SRV
  relay); a port outside 0 to 65535, which the reference wraps, is refused. A snapshot at the origin, of another network
  (`NetworkMagic`) or older than `useLedgerAfterSlot` stops the node with a `ConfigError`. At a SIGHUP once the node
  runs, the new topology is installed first; then a file that cannot be read in GenesisMode, or a legacy file, one at
  the origin or of another network, is dropped and the node goes on without a snapshot, saying nothing, as the
  reference does, while one older than `useLedgerAfterSlot` keeps the snapshot in force, with a warning. A SIGHUP
  during start-up keeps the snapshot in force on any of them, as the reference's first handler does. The snapshot is used for the
  stake maps only while it is not older than the ledger's tip: the official Preview file is at slot 123.6 M, so a node whose
  ledger is further ahead takes its peers from the ledger (event `ledgerPeers`, `source`). In GenesisMode, when the
  judgement enters `TooOld`, the monitor waits cancelably for the exact immutable slot and checks both slot and hash;
  it emits `snapshotVerified` with the nonfatal match verdict. A storage failure remains fatal. Each pool's
  `accumulatedStake` and `relativeStake` is read as the reference's `Rational`: a JSON number, as the reference writes
  them, whose exponent is within -1024 to 1024 under every build, or a `{"numerator", "denominator"}` object whose
  components take the build's exponent bounds. A negative stake, which the reference reads, is refused
  ([tracked](https://github.com/KD5UJC-XYZ/scarab/issues/1233#issuecomment-7250989574)).

### Choosing the consensus mode

Without a `ConsensusMode` in the configuration the node runs in `PraosMode`, as cardano-node 11.1.3
does; a `--config` that sets it is honoured as written ([ADR 0022](../adr/0022-defaults-follow-the-reference-binary.md)).
The configuration files published for mainnet, preprod and preview set `GenesisMode`, and their topologies list
`bootstrapPeers`, ledger peers (`useLedgerAfterSlot`) and a `peerSnapshotFile`, `peer-snapshot.json`, published beside
them. Used as published, the node drops the bootstrap peers with the reference's warning and syncs from big ledger
peers: the snapshot's while its slot is at or after both the ledger's and `useLedgerAfterSlot`, else the ledger's own
once the ledger is at or past `useLedgerAfterSlot`, as after a Mithril import newer than the snapshot
(`LedgerPeerStake.snapshotBeatsLedger`); without the snapshot file it stops at start, as the reference does.
In GenesisMode the node stays in `PreSyncing`, where its Limit on Eagerness keeps its selection within `k` blocks of
its immutable tip, until its outbound connections are trusted (`outboundConnectionsState`): with ledger peers or peer
sharing on, once `MinBigLedgerPeersForTrustedState` (5) big ledger peers are active; with both off, while every
established peer is a trustable local root.
`--peer` roots are not trustable, so in GenesisMode a node with only `--peer` roots and ledger peers off stays in
`PreSyncing`, as the reference does with such a topology (it warns, above). In Praos mode, sync from an empty database
with the topology's `bootstrapPeers` or a local root with `"trustable": true`. A node that
starts in Praos mode with an empty or far-behind chain and neither logs the `praosSyncUntrusted`
warning once (`consensusMode`, `start`, `slotsBehind`); it changes nothing else.

### The official files built in

`--network preview`, `preprod` or `mainnet` takes the network's official files from copies built into the node's JAR
and image: `config.json` and `topology.json`, and what they name, the four genesis files, the `peer-snapshot.json` of
the topology and, for Preview and mainnet, the `checkpoints.json` of the configuration. They are read where they are
built in (the JAR, opened read-only as a file system for as long as the node runs), by the same readers and in the
same way as `--config` and `--topology` read files on disk: every hash the configuration lists is verified, the
consensus mode is the file's `GenesisMode`, and a SIGHUP reads the topology and its snapshot again. Nothing is copied
or written for it, in `--db` or anywhere else. `--network` excludes `--config`, `--topology` and `--genesis-dir`
(`ConfigError` `ExclusiveFlags`); `--peer` adds a local root group, as it does to a topology. At start the node logs
`officialConfiguration` with the network, the page the files are published on and the revision and date of the copies
([logging](logging.md)).

The copies are the files the [environment pages](https://book.play.dev.cardano.org/environments.html) publish,
unchanged. The pages publish them from `static/book.play.dev.cardano.org/environments/<network>/` of
[input-output-hk/cardano-playground](https://github.com/input-output-hk/cardano-playground) (Apache-2.0); the
copies are byte for byte the files of the revision that `OfficialNetwork.Revision`
(`node/src/main/scala/xyz/kd5ujc/scarab/node/OfficialNetwork.scala`) names, fetched on the date `Retrieved` names,
and `OfficialNetwork.pinned` holds the SHA-256 of every file, which `OfficialNetworkSuite` checks the built-in files
against. Under the `12.0` build the configuration is `config-12.0.json`, the published `config.json` of format 5 at the
later revision `OfficialNetwork.source` names, with the `dijkstra-genesis.json` it requires: those published for
cardano-node 12.0.1, whose Dijkstra genesis has a `minPoolMargin` of 0. The other files are the same. Each release refreshes them ([the playbook](../playbooks/refresh-the-official-network-files.md)).

The published files change between releases: a new peer snapshot, a configuration a network starts to need, as
Preview's configuration started to name `checkpoints.json`. To run on the files as they are published now, fetch them
(the [Preview](#preview) and [Preprod](#preprod) sections show how; for mainnet use `mainnet` in the URL and add
`checkpoints.json`) and give them with `--config` and `--topology` instead of `--network`. cardano-node always takes
its files this way; `--network` is an Improvement of Scarab's ([#1635](https://github.com/KD5UJC-XYZ/scarab/issues/1635)),
a convenience that changes nothing the node sends or validates.

## Peer selection

The outbound peers are chosen by the peer governor (roadmap G1.1, [design](../design/peer-selection.md),
[ADR 0016](../adr/0016-peer-states-and-the-governor.md)), which follows the reference
(`Ouroboros.Network.PeerSelection.Governor`) and runs for the life of the node; there is no switch to turn it off.

- **Peers.** Local roots are the `localRoots` groups of the topology and the `--peer` peers (one group of their own,
  `hotValency = warmValency =` their number). A group is kept at its `warmValency` established and its `hotValency` hot
  peers; the governor connects, activates, demotes and reconnects to hold that. The `bootstrapPeers` of the topology
  are used while the node is behind (below); the public roots are asked for when fewer peers are known than
  `TargetNumberOfRootPeers`. A peer that is a local root or a bootstrap peer is never forgotten.
- **Temperatures.** Cold is known, warm is connected with KeepAlive and negotiated PeerSharing, hot also runs ChainSync, BlockFetch and
  TxSubmission2; the transitions in between are states of their own. A warm peer is promoted to hot, and a hot peer is
  demoted, by starting and ending the hot protocols on the same connection; the blocks a hot session claimed are
  released when it ends. A successful hot-protocol return keeps the bearer warm. The asynchronous
  demotion log includes the typed return's reason and `repromoteDelaySeconds`: 10 for ordinary
  completion, 120 for no intersection, and 180 for rollback past the intersection.
- **Targets.** The relay defaults of the reference (`TargetNumberOfRootPeers` 60, `KnownPeers` 150, `EstablishedPeers` 30,
  `ActivePeers` 20, and for big ledger peers 15, 10, 5), read from the configuration file by these keys
  (`TargetNumberOfRootPeers`, `TargetNumberOfKnownPeers`, `TargetNumberOfEstablishedPeers`, `TargetNumberOfActivePeers`,
  `TargetNumberOfKnownBigLedgerPeers`, `TargetNumberOfEstablishedBigLedgerPeers`, `TargetNumberOfActiveBigLedgerPeers`); a set
  that breaks the reference's sanity rule (active <= established <= known, root <= known, and at most 100 active, 1000 established, 10000 known) is a `ConfigError`. The big ledger targets apply when `useLedgerAfterSlot` enables ledger peers; without them they are zero (there is nothing to draw from).
- **Ledger peers and big ledger peers** (roadmap G1.3). A *ledger peer* is a relay registered by a stake pool; the node reads
  them from the pool distribution of its ledger state (`nesPd`, with each pool's registered relays followed by the relays of
  its pending re-registration), once the ledger is at the `useLedgerAfterSlot` slot, and draws them in proportion to the
  square root of the pool's stake. The *big ledger peers* are the relays of the pools that hold the first 90% of the stake,
  drawn in proportion to the stake itself, and are a population of their own in every set: their targets (15 known, 10
  established, 5 active) and counters are separate, the ordinary counters leave them out, and the ordinary decisions do not
  touch them. The stake maps are rebuilt every 1847 s (30 s while empty). A relay that is a name is resolved when the
  connection is made, one that is an SRV name is not used (design D9), a pool whose relays do not decode is skipped with a
  `ledgerPeers` event `poolSkipped`. Requests for big ledger peers and the promotions of big ledger peers to warm and hot are
  off in the sensitive state; when the ledger turns `YoungEnough` the bootstrap peers that are not connected are forgotten
  and the ordinary and big ledger peers are asked for at once. The gauges `cardano_node_metrics_peerSelection_*BigLedger*`,
  `scarab_peer_selection_peers{origin}` (where the known peers came from), `scarab_peer_selection_targets{target}` (also the
  three big ledger ones) and `scarab_ledger_peers_pools{map}` tell what the governor holds; `GET /connections` gives each
  peer's `origin` (`Local`, `Public`, `Bootstrap`, `Ledger`, `BigLedger`, `Other`).
- **Peer sharing** (G1.4, mini-protocol 10). Below the known target, the governor chooses inbound peers or
  asks established peers that negotiated sharing, outside the bootstrap-sensitive state. It waits 300 s after
  connection, retries after 900 s (3600 s on request failure), and has at most two requests in flight. Fast
  answers are published as one batch within 3 s; stragglers have 10 s overall. Known and big-ledger peers
  are removed from answers and each batch stays within its original discovery objective. Discovered peers
  are advertised by default; configured local/public roots retain their `advertise` setting (`--peer` roots
  are not advertised). The server shares only advertised peers with a successful connection and zero
  failures, returns at most `min(requested,10)`, and holds its ordering salt for 823 s. IPv4 words are
  converted from the reference's little-endian host convention; IPv6 words stay in network order.
- **Peer metrics and churn.** The feedback from the chain (roadmap G1.2). Outbound hot sessions and
  inbound duplex client sessions share one metrics board, keyed by the remote socket address.
  Accepted headers retain their arrival timestamp; invalid headers do not earn usefulness credit.
  Each client session reports the headers and blocks it delivers; two boards of 180 slots keep, per slot, the peer that was *first* (`PeerMetrics`, the reference's
  `PeerMetric`: the earliest arrival wins, the join-time correction `adjustAvg` is zero in the pinned release and is not
  implemented). When the governor must demote hot peers it drops those with the lowest score, ties by the slot at which
  the peer joined, then at random. The score follows the churn mode: `upstreamness + fetchynessBlocks` in Praos deadline
  mode, the bytes of the blocks the peer delivered first (`fetchynessBytes`) in Praos bulk sync and in Genesis while the
  ledger is too old. A block counts the size its header announces (`estimateBlockSize`). The churn governor writes the
  mode together with each set of targets and alone at the start of each round, not while it sleeps, and the governor
  takes targets written with a mode, when it accepts them, before it demotes by that mode, as the reference's
  `simpleChurnModePeerSelectionPolicy` and its governor read them in one transaction. The churn governor (`ChurnLoop`, the reference's
  `peerChurnGovernor`) is the one writer of requested targets. Praos starts with a 3 s head start for local roots;
  Genesis starts with its complete selected targets. It then sleeps 3300 s plus up to 600 s in Genesis or Praos deadline
  mode, or 900 s plus up to 60 s in Praos bulk sync, and runs a
  round. A round changes one target at a time, in the reference's order, and waits for the counters or a timeout: it lowers
  the active target by 20% (at least one), so that the governor demotes the least useful hot peers, restores it so that
  others are promoted, then does the same for the established and the known sets (steps 7 to 12; steps 1 to 6 do the same for
  the big ledger peers). All twelve steps run even when ledger querying is disabled, and configured big-ledger targets
  remain intact. In Praos sync regimes the active targets follow the local roots' valency (`Regime`, design section 1.10);
  Genesis always uses the default churn regime. A regime change leaves the current sleep and targets untouched until
  the next native update point. The log events `peerSelectionChurn` and the `scarab_peer_selection_churn_*`
  metrics tell the rounds.
- **How long a demotion takes.** A hot peer is deactivated by ending its protocols cleanly, which waits for the peer's next
  blocking TxSubmission2 request and for the ChainSync reply in flight: on the devnet about a minute, at most the 300 s of
  `deactivateTimeout`; then the connection is closed. A churn round's active decrease therefore takes that long.
- **Fetch mode and BlockFetch.** Bulk sync suppresses duplicate in-flight blocks; deadline mode
  can fetch the same block through different admitted peers and uses the first delivery.
  `MaxConcurrencyBulkSync` and `MaxConcurrencyDeadline` are global fetching-peer targets,
  both defaulting to 1. The pinned preferred-peer handover exception can temporarily exceed
  a target while old requests drain. Per-peer GSV byte windows and a ten-request pipeline
  regulate outstanding work. Inbound duplex clients and recovery share the same coordinator.
  See the [as-built contract](../design/block-fetch-coordination.md).
- **Failures.** A protocol violation, an invalid header or an oversize message makes the peer forgotten (unless it is a local
  root or a bootstrap peer); a network failure, a timeout or a refused connection is backed off: 5 s doubling to 160 s
  (plus or minus 2 s) for connecting, 10 s (plus or minus 2 s) before a peer whose activation failed is activated again. One function decides, `FailurePolicy.classify`
  (owner decision, design section 8a). The node no longer stops after 30 failed attempts.
- **Bootstrap peers and the sensitive state.** The Genesis State Machine (`Ouroboros.Consensus.Node.GSM`: PreSyncing,
  Syncing, CaughtUp, the `caught_up.marker` file in the database directory, a caught-up node falls back after 20 to 25
  minutes without a block) says whether the ledger is `YoungEnough` or `TooOld`. While it is `TooOld` and the topology
  has `bootstrapPeers`, the node is in the sensitive state: targets drop to the bootstrap regime, only bootstrap peers
  are kept, local roots that are not trustable are set aside, and it must reach the clean state (no other peer
  connected) within 15 minutes or the node stops (`BootstrapPeersCriticalTimeout`). It also sets the fetch mode
  (`BulkSync` while behind, `Deadline` when caught up; logged as `fetchModeChanged`, gauge `scarab_fetch_mode`).
- **Where to look.** The log events `peerSelectionTargets`, `peerSelectionRoots`, `peerSelectionPromote`,
  `peerSelectionDemote`, `peerSelectionForget`, `peerSelectionSensitive`, `peerSelectionCounters`, `peerSelectionChurn`, `ledgerPeers`, `outboundConnections`,
  `gsmTransition` and `fetchModeChanged` (table in "Logging"); the gauges of "Peer selection (G1)" in "Metrics";
  `GET /connections` has a `peerSelection` object next to the connection table: `counters` (cold, warm, hot, known, root),
  `targets`, `judgement`, `sensitive` and each `peer` with its `temperature`, `origin`, `failCount`, `advertise`, `everConnected` and negotiated `peerSharing`.
- **Genesis.** In `GenesisMode`, LoE limits adoption while GDD compares validated candidates, LoP
  bounds withholding, and CSJ shares header work. Devoted fetching uses actual selection starvation
  and preserves outstanding request accounting during handover. Received original bodies,
  including postponed forks, are retained in a separate `received/` journal across restart.
  Normal ChainSync returns drain hot protocols and keep the bearer warm for the reference's
  120- or 180-second repromotion delay. [Design and acceptance](../design/genesis.md).
  Topology reload, SRV/TTL resolution and duplex outbound service are implemented in [#142](https://github.com/KD5UJC-XYZ/scarab/issues/142).
  The Genesis LocalRootsOnly relay on `3819a43af` passed sync, duplex following and transaction
  inclusion (2026-10-21); earlier failed relay runs remain historical evidence. See the
  [compatibility evidence](../compatibility.md).

## Preview

The node follows the public Preview testnet from genesis (network magic 2):

```sh
java -XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges -Xmx3g -cp "$(cat node/target/runtime-classpath.txt)" xyz.kd5ujc.scarab.node.Main follow \
  --config <preview config dir>/config.json --topology <preview config dir>/topology.json \
  --db "${SCARAB_DATA_DIR:-/tmp/scarab}/preview-db"
```

`--network preview` in place of `--config` and `--topology` reads the copies of these files built into the node
([the official files built in](#the-official-files-built-in)).

The `java ... -cp` commands of this page start the node from a class path in the JDK image, a developer's path that
takes JVM options such as `-Xmx3g` on its command line. The release image and the Nix apps take the heap and other
JVM settings as [launcher.md](launcher.md) describes.

(`--genesis-dir <preview config dir> --peer preview-node.play.dev.cardano.org:3001` still works, with a
flat `config.json`; in a `--genesis-dir` directory an envelope is refused, see [Configuration and topology files](#configuration-and-topology-files).)
The Preview genesis files (Byron, Shelley, Alonzo, Conway), `config.json`, `topology.json` and the
`peer-snapshot.json` the topology names and the `checkpoints.json` the configuration names come from the official Cardano network configuration (`fixtures/preview/genesis/` holds a copy of all but the snapshot for the tests). Fetch them
into the config directory, in a container like everything else:

```sh
mkdir -p "${SCARAB_DATA_DIR:-/tmp/scarab}/preview/config"
docker run --rm --user "$(id -u):$(id -g)" -w /out \
  -v "${SCARAB_DATA_DIR:-/tmp/scarab}/preview/config":/out --entrypoint bash scarab-jdk:local -c \
  'for f in config.json topology.json peer-snapshot.json checkpoints.json byron-genesis.json shelley-genesis.json alonzo-genesis.json conway-genesis.json; do
     curl -fsSL -o "$f" "https://book.play.dev.cardano.org/environments/preview/$f"; done'
```

Every hash `config.json` lists is verified against its file (Byron, Shelley, Alonzo, Conway). Preview
starts in Alonzo at epoch 0. The recorded
genesis-to-tip numbers are in [performance.md](../performance.md). The run needs about 14 GB of disk
for the immutable blocks, RocksDB and checkpoints.

**Memory.** The resident anonymous memory of the process is the heap limit plus about 0.8 GB: with
`-Xmx3g` it was 3.86 GB after 45 minutes of a Preview sync (heap 3.0, the JVM's own native memory 0.3,
RocksDB 0.26, malloc 0.23), and the page cache of the files the node writes comes on top and is given
back by the kernel under a limit. **Set `MALLOC_ARENA_MAX=2`** (the `scarab-jdk` image and the
devnet do): with glibc's default of one arena per thread the same sync grew by 0.9 GB in 30 minutes and
had reached 5.66 GB in the uninterrupted run (roadmap K6, [performance.md](../performance.md) section 8).
A container limit of `-Xmx` plus 2 GiB (5 GiB for `-Xmx3g`) is enough; `--utxo-cache-mb` is the other
number that moves native memory. The UTxO warm tier (`--utxo-warm-mb`; by default a sixteenth of `-Xmx`, at most 256 MiB, so 192 MiB
at `-Xmx3g`) is on the heap, and counts towards `-Xmx`. The page cache shows in `docker stats` only partly (as the cgroup's
active file pages) and in `memory.current` fully: bound `RssAnon`, not `memory.current`.

## Preprod

The node follows the public preprod testnet (network magic 1) from genesis through its Byron era
(an epoch 0 boundary block and 45 main blocks over four epochs) into Shelley and on:

```sh
mkdir -p "${SCARAB_DATA_DIR:-/tmp/scarab}/preprod/config"
docker run --rm --user "$(id -u):$(id -g)" -w /out \
  -v "${SCARAB_DATA_DIR:-/tmp/scarab}/preprod/config":/out --entrypoint bash scarab-jdk:local -c \
  'for f in config.json topology.json peer-snapshot.json byron-genesis.json shelley-genesis.json alonzo-genesis.json conway-genesis.json; do
     curl -fsSL -o "$f" "https://book.play.dev.cardano.org/environments/preprod/$f"; done'
java -XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges -Xmx3g -cp "$(cat node/target/runtime-classpath.txt)" xyz.kd5ujc.scarab.node.Main follow \
  --config "${SCARAB_DATA_DIR:-/tmp/scarab}/preprod/config/config.json" \
  --topology "${SCARAB_DATA_DIR:-/tmp/scarab}/preprod/config/topology.json" \
  --db "${SCARAB_DATA_DIR:-/tmp/scarab}/preprod-db"
```

`config.json` has no `TestShelleyHardForkAtEpoch`, so the Byron ledger decides when the chain
enters Shelley (epoch 4, from the update proposals the Byron blocks carry); `RequiresNetworkMagic`
and `PBftSignatureThreshold` are read from it. The `started` line shows `"byronEpochs": null` until
then, and the `eraTransition` line to Shelley the derived epoch. The mempool and the forger take the
epoch history at start-up, so run them (`--listen`, `--forge`) from a database that is already past the
transition (restart once after the Byron era); a node that starts from Origin and stays up through
the transition validates correctly but would serve its mempool with the Byron-era history.
The recorded run is in [performance.md](../performance.md).

**With one or two CPUs** (`docker run --cpus 1`, a small VM) start the JVM with a fixed 3 GiB heap, the G1 collector
and a 20 ms pause goal ([launcher.md](launcher.md#other-jvm-options) has the options and the command lines). A JVM that
finds one CPU picks the serial collector, whose pauses stop every thread: on Preview it made 7,595 collections in
420 s (11 full, the longest 396 ms) and the node's timers fired late (cats-effect starvation warnings, worst 674 ms);
with those settings a 31 min sync had none, at the same blocks per second as the base build
([performance.md](../performance.md) section 6). A fixed heap avoids the full collections that come from
growing it. The node keeps its follower on its own pool (`--cpu-threads`, default one worker per CPU)
and reports the worst timer lateness and the longest CPU-bound step of every epoch in the log.

Stopping: SIGTERM or SIGINT (`docker stop`, Ctrl-C) cancels the node, which closes its servers and
writes a snapshot at the immutable tip before it exits (a second or two on Preview; allow
`docker stop -t 60`). `kill -9` is recovered from, at the cost of replaying the stored blocks since the
newest periodic snapshot.
