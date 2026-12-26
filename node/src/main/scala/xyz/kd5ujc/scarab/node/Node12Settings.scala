// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.network.DiffTime
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** What the node takes of the `12.0` build's network settings, from a flat file or a cardano-config
  * envelope; every other build has the defaults.
  *
  * @param protocolIdleTimeout
  *   `ProtocolIdleTimeout` (cardano-node d9ee5c7a `Configuration/POM.hs:402`,
  *   `CardanoConfigAdapter.hs:162`), the reference's 5 s where none is stated.
  */
final case class Node12Settings(
    protocolIdleTimeout: Option[DiffTime] = None,
    txSubmission: TxSubmissionLogic = TxSubmissionLogic.V1
)

object Node12Settings:
  /** `.:?` of the flat file's keys (cardano-node d9ee5c7a `Configuration/POM.hs:402,455-463`), the
    * window's two counts each a `Word16`, read whatever the logic; the other builds read none.
    */
  private[node] def parse(
      k: ConfigFields[NodeConfig.TopLevelKey],
      build: ReferenceBuild
  ): Either[ConfigError, Node12Settings] = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
      Right(Node12Settings())
    case ReferenceBuild.Release12_0 =>
      given ReferenceBuild = build
      for
        idle <- k.diffTime("ProtocolIdleTimeout")
        second <- secondLogic(k)
        window <- k.word(16)("TxSubmissionMaxUnacknowledgedTxIds")
        request <- k.word(16)("TxSubmissionMaxTxIdsToRequest")
      yield
        def count(stated: Option[BigInt]) =
          stated.fold(TxSubmissionLogic.DefaultWindow)(_.toInt)
        Node12Settings(
          idle,
          if second then TxSubmissionLogic.V2(count(window), count(request))
          else TxSubmissionLogic.V1
        )

  /** `FromJSON TxSubmissionLogicVersion` (ouroboros-network e1d9cb90 `OrphanInstances.hs:112-116`):
    * whether the file asks for the second logic.
    */
  private def secondLogic(k: ConfigFields[NodeConfig.TopLevelKey]): Either[ConfigError, Boolean] =
    k.optional[String]("TxSubmissionLogicVersion").flatMap {
      case None | Some("TxSubmissionLogicV1") => Right(false)
      case Some("TxSubmissionLogicV2")        => Right(true)
      case Some(other) =>
        Left(
          ConfigError(
            ConfigProblem.Selection(
              "TxSubmissionLogicVersion",
              other,
              Set("TxSubmissionLogicV1", "TxSubmissionLogicV2")
            )
          )
        )
    }
