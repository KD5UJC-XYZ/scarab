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
  * `fixtures/reference/cardano-config-defaults`, which a test compares these with. Those of
  * cardano-config 5.0.0.0 (a0a47d43) differ in what its format adds or renames: `PreparedForging`,
  * `TxSubmissionLogic`, and the sections `Leios` and `Peras`; the copies are in
  * `fixtures/reference/cardano-config-defaults-12.0`.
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

  private def configuration(format: ConfigFormat, role: Role): JsonValue =
    val (deadlineKnown, deadlineRoot, peerSharing) = role match
      case Role.BlockProducer => (100L, 100L, false)
      case Role.Relay         => (150L, 60L, true)
    val (preparedForging, txSubmissionLogic, sections) = format match
      case ConfigFormat.V2 =>
        (Nil, "TxSubmissionLogicVersion" -> str("TxSubmissionLogicV1"), Nil)
      case ConfigFormat.V5 =>
        (
          List("PreparedForging" -> bool(true)),
          "TxSubmissionLogic" -> str("V1"),
          List("Leios" -> obj(), "Peras" -> obj("PerasEnabled" -> bool(false)))
        )
    val fields = List(
      "Consensus" -> obj(
        ("ConsensusMode" -> str("PraosMode") :: preparedForging)*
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
        txSubmissionLogic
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
    obj((fields ++ sections)*)

  private val ofFormat2: (JsonValue, JsonValue) = both(ConfigFormat.V2)
  private val ofFormat5: (JsonValue, JsonValue) = both(ConfigFormat.V5)

  private def both(format: ConfigFormat): (JsonValue, JsonValue) =
    (configuration(format, Role.BlockProducer), configuration(format, Role.Relay))

  /** The defaults of `role` in `format`: `defaultConfiguration`. */
  def of(format: ConfigFormat, role: Role): JsonValue =
    val (blockProducer, relay) = format match
      case ConfigFormat.V2 => ofFormat2
      case ConfigFormat.V5 => ofFormat5
    role match
      case Role.BlockProducer => blockProducer
      case Role.Relay         => relay
