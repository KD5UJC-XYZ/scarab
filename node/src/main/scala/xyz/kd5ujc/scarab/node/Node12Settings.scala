// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.codec.WordedError
import xyz.kd5ujc.scarab.ledger.ConfigError
import xyz.kd5ujc.scarab.ledger.json.JsonKind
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
    * whether the file asks for the second logic. A value it refuses is refused in its words, and
    * one that is no text in those of `withText`.
    */
  private def secondLogic(k: ConfigFields[NodeConfig.TopLevelKey]): Either[ConfigError, Boolean] =
    def refused(cause: LogicVersionError) =
      Left(ConfigFields.error(ConfigFieldError.LogicVersion(k.name, cause)))
    k.value("TxSubmissionLogicVersion")
      .fold(Right(false))(json =>
        json.asString match
          case Some("TxSubmissionLogicV1") => Right(false)
          case Some("TxSubmissionLogicV2") => Right(true)
          case Some(_)                     => refused(LogicVersionError.Unknown)
          case None                        => refused(LogicVersionError.NotText(JsonKind.of(json)))
      )

/** Why a flat file's `TxSubmissionLogicVersion` is refused, in the reference's words. */
enum LogicVersionError extends WordedError:
  /** No version's name (ouroboros-network e1d9cb90 `OrphanInstances.hs:116`). */
  case Unknown

  /** `withText` of another type. */
  case NotText(found: JsonKind)

  def message: String = this match
    case Unknown => "Invalid JSON for TxSubmissionLogicVersion"
    case NotText(found) =>
      s"parsing TxSubmissionLogicVersion failed, expected String, but encountered $found"
