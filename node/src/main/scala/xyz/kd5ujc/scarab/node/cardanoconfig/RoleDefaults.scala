// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.cardanoconfig

import xyz.kd5ujc.scarab.ledger.json.{JsonKey, JsonObject, JsonText, JsonValue, Scientific}

/** What the node's credentials make it, for the defaults resolution starts from
  * (`BlockProducerOrRelay`, `File/Network.hs` at cardano-config 6ab54503).
  */
enum Role:
  case BlockProducer, Relay

/** The `Configuration` objects of cardano-config 2.2.3.0's `defaults/config.blockproducer.json` and
  * `defaults/config.relay.json` (6ab54503), which the reference compiles into its binary and
  * resolution merges the user's configuration over (`defaultConfiguration`). The two differ only in
  * the deadline known and root targets, 100 and 100 for a block producer against a relay's 150 and
  * 60, and in `PeerSharing`, off for a block producer. Copies of the files are in
  * `fixtures/reference/cardano-config-defaults`, which a test compares these with.
  */
object RoleDefaults:
  private def obj(fields: (String, JsonValue)*): JsonValue =
    JsonValue.Object(
      fields.foldLeft(JsonObject.empty)((o, kv) => o.updated(JsonKey.fromString(kv._1), kv._2))
    )
  private def str(text: String): JsonValue = JsonValue.String(JsonText.pack(text))
  private def num(n: Long): JsonValue = JsonValue.Number(Scientific(BigInt(n), 0))
  private def bool(b: Boolean): JsonValue = JsonValue.Bool(b)
  private def arr(items: JsonValue*): JsonValue = JsonValue.Array(items.toVector)

  private def configuration(role: Role): JsonValue =
    val (deadlineKnown, deadlineRoot, peerSharing) = role match
      case Role.BlockProducer => (100L, 100L, false)
      case Role.Relay         => (150L, 60L, true)
    obj(
      "Consensus" -> obj(
        "ConsensusMode" -> str("PraosMode")
      ),
      "HermodTracing" -> obj(
        "Options" -> obj(
          "" -> obj(
            "severity" -> str("Notice"),
            "detail" -> str("DNormal"),
            "backends" -> arr(str("Stdout MachineFormat"))
          )
        )
      ),
      "LocalConnections" -> obj(
        "EnableGrpc" -> bool(false)
      ),
      "Mempool" -> obj(),
      "Network" -> obj(
        "AcceptedConnectionsLimit" -> obj(
          "HardLimit" -> num(512),
          "SoftLimit" -> num(384),
          "Delay" -> num(5)
        ),
        "ChainSyncIdleTimeout" -> num(3373),
        "DeadlineTargetNumberOfActiveBigLedgerPeers" -> num(5),
        "DeadlineTargetNumberOfActivePeers" -> num(20),
        "DeadlineTargetNumberOfEstablishedBigLedgerPeers" -> num(10),
        "DeadlineTargetNumberOfEstablishedPeers" -> num(30),
        "DeadlineTargetNumberOfKnownBigLedgerPeers" -> num(15),
        "DeadlineTargetNumberOfKnownPeers" -> num(deadlineKnown),
        "DeadlineTargetNumberOfRootPeers" -> num(deadlineRoot),
        "DiffusionMode" -> str("InitiatorAndResponder"),
        "EgressPollInterval" -> num(0),
        "ExperimentalProtocolsEnabled" -> bool(false),
        "MaxConcurrencyBulkSync" -> num(1),
        "MaxConcurrencyDeadline" -> num(1),
        "MinBigLedgerPeersForTrustedState" -> num(5),
        "PeerSharing" -> bool(peerSharing),
        "ProtocolIdleTimeout" -> num(5),
        "ResponderCoreAffinityPolicy" -> str("NoResponderCoreAffinity"),
        "SyncTargetNumberOfActiveBigLedgerPeers" -> num(30),
        "SyncTargetNumberOfActivePeers" -> num(5),
        "SyncTargetNumberOfEstablishedBigLedgerPeers" -> num(40),
        "SyncTargetNumberOfEstablishedPeers" -> num(10),
        "SyncTargetNumberOfKnownBigLedgerPeers" -> num(100),
        "SyncTargetNumberOfKnownPeers" -> num(150),
        "SyncTargetNumberOfRootPeers" -> num(0),
        "TimeWaitTimeout" -> num(60),
        "TxSubmissionInitDelay" -> num(60),
        "TxSubmissionLogicVersion" -> str("TxSubmissionLogicV1")
      ),
      "Protocol" -> obj(
        "RequiresNetworkMagic" -> str("RequiresNoMagic"),
        "StartAsNonProducingNode" -> bool(false)
      ),
      "Storage" -> obj(
        "DatabasePath" -> str("mainnet/db/"),
        "LedgerDB" -> obj(
          "Backend" -> str("V2InMemory"),
          "Snapshots" -> obj(
            "Interval" -> num(86400),
            "Offset" -> num(0),
            "RateLimit" -> num(600),
            "MinDelay" -> num(300),
            "MaxDelay" -> num(21600),
            "NumOfDiskSnapshots" -> num(2)
          ),
          "QueryBatchSize" -> num(100000)
        )
      ),
      "Testing" -> obj(
        "ExperimentalHardForksEnabled" -> bool(false)
      )
    )

  private val blockProducer: JsonValue = configuration(Role.BlockProducer)
  private val relay: JsonValue = configuration(Role.Relay)

  /** The defaults of `role`: `defaultConfiguration`. */
  def of(role: Role): JsonValue = role match
    case Role.BlockProducer => blockProducer
    case Role.Relay         => relay
