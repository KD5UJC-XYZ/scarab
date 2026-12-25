// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.cardanoconfig

import xyz.kd5ujc.scarab.ledger.json.JsonKey

/** The component sections of a cardano-config configuration (`rawComponentSchemas`,
  * `src/Cardano/Configuration/Schema.hs:80-92` at 6ab54503 and `:92-106` at a0a47d43), in its
  * order, each with the keys it reads in every format, the ones it reads in one format only
  * (`componentPropertyNames`, `344-346` at 6ab54503: the properties of the section's schema, as the
  * node's `config schema` prints them) and the name it had with its `Config` suffix, for those that
  * had one (`sectionRenames`, `Migrate.hs:492-501` at 6ab54503). A property belongs to one section.
  * Peras and Leios are sections of format 5 alone ([[Section.of]]).
  */
enum Section(
    val name: String,
    previous: Option[String],
    propertyNames: List[String],
    inOneFormat: ConfigFormat => List[String] = _ => Nil
):
  case Storage extends Section("Storage", Some("StorageConfig"), List("DatabasePath", "LedgerDB"))
  case Consensus
      extends Section(
        "Consensus",
        Some("ConsensusConfig"),
        List("ConsensusMode", "LowLevelGenesisOptions"),
        {
          case ConfigFormat.V2 => Nil
          case ConfigFormat.V5 => List("PreparedForging")
        }
      )
  case Protocol
      extends Section(
        "Protocol",
        Some("ProtocolConfig"),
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
        ),
        {
          case ConfigFormat.V2 => Nil
          case ConfigFormat.V5 => List("DijkstraGenesisFile", "DijkstraGenesisHash")
        }
      )
  case Network
      extends Section(
        "Network",
        Some("NetworkConfig"),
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
          "TxSubmissionInitDelay"
        ),
        {
          case ConfigFormat.V2 => List("TxSubmissionLogicVersion")
          case ConfigFormat.V5 => List("TxSubmissionLogic")
        }
      )
  case LocalConnections
      extends Section(
        "LocalConnections",
        Some("LocalConnectionsConfig"),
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
        Some("MempoolConfig"),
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
        Some("TestingConfig"),
        List(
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
        ),
        {
          case ConfigFormat.V2 => List("DijkstraGenesisFile", "DijkstraGenesisHash")
          case ConfigFormat.V5 => Nil
        }
      )
  case Peras extends Section("Peras", None, List("PerasEnabled"))
  case Leios extends Section("Leios", None, List("AnnouncementAgeLimits"))

  /** The section's key under `Configuration`. */
  val key: JsonKey = JsonKey.fromString(name)

  /** Its key before the `Config` suffix was dropped, for a section that had it. */
  val previousKey: Option[JsonKey] = previous.map(JsonKey.fromString)

  /** The keys it reads in `format`. */
  def properties(format: ConfigFormat): List[JsonKey] =
    (propertyNames ++ inOneFormat(format)).map(JsonKey.fromString)

object Section:
  /** The sections of `format`, in the order of `rawComponentSchemas`. */
  def of(format: ConfigFormat): List[Section] =
    val shared = List(Storage, Consensus, Protocol, Network, LocalConnections, Mempool, Testing)
    format match
      case ConfigFormat.V2 => shared
      case ConfigFormat.V5 => shared ++ List(Peras, Leios)

  /** The section that reads `key`, a key of a flat configuration (`propertyToSection`,
    * `Migrate.hs:510-512` at 6ab54503).
    */
  def owning(format: ConfigFormat, key: JsonKey): Option[Section] =
    of(format).find(_.properties(format).contains(key))

  /** The section under its current key. */
  def named(format: ConfigFormat, key: JsonKey): Option[Section] = of(format).find(_.key == key)

  /** The section under the key it had with its `Config` suffix. */
  def previouslyNamed(format: ConfigFormat, key: JsonKey): Option[Section] =
    of(format).find(_.previousKey.contains(key))
