// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.cardanoconfig

import xyz.kd5ujc.scarab.ledger.json.JsonKey

/** The component sections of a cardano-config 2.2.3.0 configuration (`rawComponentSchemas`,
  * `src/Cardano/Configuration/Schema.hs:80-92`), in its order, each with the keys it reads
  * (`componentPropertyNames`, `344-346`: the properties of the section's schema, as cardano-node
  * 11.2.4's `config schema` prints them) and the name it had with its `Config` suffix
  * (`sectionRenames`, `Migrate.hs:492-501`). A property belongs to one section.
  */
enum Section(val name: String, previous: String, propertyNames: List[String]):
  case Storage extends Section("Storage", "StorageConfig", List("DatabasePath", "LedgerDB"))
  case Consensus
      extends Section(
        "Consensus",
        "ConsensusConfig",
        List("ConsensusMode", "LowLevelGenesisOptions")
      )
  case Protocol
      extends Section(
        "Protocol",
        "ProtocolConfig",
        List(
          "AlonzoGenesisFile",
          "AlonzoGenesisHash",
          "ByronGenesisFile",
          "ByronGenesisHash",
          "CheckpointsFile",
          "CheckpointsFileHash",
          "ConwayGenesisFile",
          "ConwayGenesisHash",
          "RequiresNetworkMagic",
          "ShelleyGenesisFile",
          "ShelleyGenesisHash",
          "StartAsNonProducingNode"
        )
      )
  case Network
      extends Section(
        "Network",
        "NetworkConfig",
        List(
          "AcceptedConnectionsLimit",
          "ChainSyncIdleTimeout",
          "DeadlineTargetNumberOfActiveBigLedgerPeers",
          "DeadlineTargetNumberOfActivePeers",
          "DeadlineTargetNumberOfEstablishedBigLedgerPeers",
          "DeadlineTargetNumberOfEstablishedPeers",
          "DeadlineTargetNumberOfKnownBigLedgerPeers",
          "DeadlineTargetNumberOfKnownPeers",
          "DeadlineTargetNumberOfRootPeers",
          "DiffusionMode",
          "EgressPollInterval",
          "ExperimentalProtocolsEnabled",
          "MaxConcurrencyBulkSync",
          "MaxConcurrencyDeadline",
          "MinBigLedgerPeersForTrustedState",
          "PeerSharing",
          "ProtocolIdleTimeout",
          "ResponderCoreAffinityPolicy",
          "SyncTargetNumberOfActiveBigLedgerPeers",
          "SyncTargetNumberOfActivePeers",
          "SyncTargetNumberOfEstablishedBigLedgerPeers",
          "SyncTargetNumberOfEstablishedPeers",
          "SyncTargetNumberOfKnownBigLedgerPeers",
          "SyncTargetNumberOfKnownPeers",
          "SyncTargetNumberOfRootPeers",
          "TimeWaitTimeout",
          "TxSubmissionInitDelay",
          "TxSubmissionLogicVersion"
        )
      )
  case LocalConnections
      extends Section(
        "LocalConnections",
        "LocalConnectionsConfig",
        List(
          "EnableGrpc",
          "GrpcListenAddress",
          "GrpcListenPort",
          "GrpcSocketPath",
          "GrpcTlsCertificateFile",
          "GrpcTlsChainCertificateFiles",
          "GrpcTlsPrivateKeyFile",
          "SocketPath"
        )
      )
  case Mempool
      extends Section(
        "Mempool",
        "MempoolConfig",
        List(
          "CapacityBytesOverride",
          "MempoolTimeoutCapacity",
          "MempoolTimeoutHard",
          "MempoolTimeoutSoft"
        )
      )
  case Testing
      extends Section(
        "Testing",
        "TestingConfig",
        List(
          "DijkstraGenesisFile",
          "DijkstraGenesisHash",
          "ExperimentalHardForksEnabled",
          "TestAllegraHardForkAtEpoch",
          "TestAllegraHardForkAtVersion",
          "TestAlonzoHardForkAtEpoch",
          "TestAlonzoHardForkAtVersion",
          "TestBabbageHardForkAtEpoch",
          "TestBabbageHardForkAtVersion",
          "TestConwayHardForkAtEpoch",
          "TestConwayHardForkAtVersion",
          "TestDijkstraHardForkAtEpoch",
          "TestDijkstraHardForkAtVersion",
          "TestMaryHardForkAtEpoch",
          "TestMaryHardForkAtVersion",
          "TestShelleyHardForkAtEpoch",
          "TestShelleyHardForkAtVersion"
        )
      )

  /** The section's key under `Configuration`. */
  val key: JsonKey = JsonKey.fromString(name)

  /** Its key before the `Config` suffix was dropped. */
  val previousKey: JsonKey = JsonKey.fromString(previous)

  /** The keys it reads. */
  val properties: List[JsonKey] = propertyNames.map(JsonKey.fromString)

object Section:
  /** The section that reads `key`, a key of a flat configuration (`propertyToSection`,
    * `Migrate.hs:510-512` at 6ab54503).
    */
  def owning(key: JsonKey): Option[Section] = values.find(_.properties.contains(key))

  /** The section under its current key. */
  def named(key: JsonKey): Option[Section] = values.find(_.key == key)

  /** The section under the key it had with its `Config` suffix. */
  def previouslyNamed(key: JsonKey): Option[Section] = values.find(_.previousKey == key)
