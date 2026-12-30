// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.{HaskellShow, WordedError}
import xyz.kd5ujc.scarab.ledger.ConfigError
import xyz.kd5ujc.scarab.ledger.json.JsonKind
import xyz.kd5ujc.scarab.network.{ChainSyncRuntime, DiffTime, ProtocolDeadline}
import xyz.kd5ujc.scarab.node.cardanoconfig.Sections.ResponderCoreAffinityPolicy
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** What the node takes of the network settings under the `11.2` and `12.0` builds, from a flat file
  * or a cardano-config envelope; every other build has the defaults, which are what it did before.
  * The lines named are cardano-node 12.0.0's; 11.2.4 (206291115) reads the same keys and has the
  * same defaults (`Configuration/POM.hs:370-371,400,412-423,795-798,802-808,841-845`,
  * `CardanoConfigAdapter.hs:155-160,177-179`, `Run.hs:538-542`).
  *
  * @param protocolIdleTimeout
  *   `ProtocolIdleTimeout` (cardano-node d9ee5c7a `Configuration/POM.hs:402`,
  *   `CardanoConfigAdapter.hs:162`), the reference's 5 s where none is stated.
  * @param timeWaitTimeout
  *   `TimeWaitTimeout` (`POM.hs:403`, `CardanoConfigAdapter.hs:163`): how long the connection
  *   manager holds a closed connection, the reference's 60 s where none is stated.
  * @param chainSyncIdle
  *   `ChainSyncIdleTimeout` ([[NetworkSettings.idleOf]]): how long a ChainSync client served may
  *   take to ask for the next header.
  * @param txSubmissionInitDelay
  *   `TxSubmissionInitDelay` (`POM.hs:456-459`, `CardanoConfigAdapter.hs:166-167`): the wait before
  *   a peer is first asked for transactions, 60 s where none is stated
  *   (`defaultTxSubmissionInitDelay`, `TxSubmission/Inbound/V2/Types.hs:1236-1237`,
  *   ouroboros-network e1d9cb90; `:856-857` at f4bf3dd0). It is counted from the peer's `MsgInit`
  *   ([[xyz.kd5ujc.scarab.network.TxSubmission2Runtime.ServerSettings]]), so on every connection,
  *   and again each time the peer makes this node hot. The `11.1` and Leios builds' servers do not
  *   wait, though their references do.
  */
final case class NetworkSettings(
    protocolIdleTimeout: Option[DiffTime] = None,
    timeWaitTimeout: Option[DiffTime] = None,
    chainSyncIdle: ProtocolDeadline = ChainSyncRuntime.DefaultIdle,
    txSubmissionInitDelay: DiffTime = DiffTime.Zero,
    txSubmission: TxSubmissionLogic = TxSubmissionLogic.V1
):
  /** How long a closed connection is held; a negative time is none (`threadDelay`, `Core.hs:668`,
    * ouroboros-network e1d9cb90).
    */
  def timeWait: FiniteDuration = timeWaitTimeout.fold(60.seconds)(_.toTimeout)

object NetworkSettings:
  /** `defaultTxSubmissionInitDelay` of cardano-node 11.2.4 and 12.0.0. */
  val DefaultInitDelay: DiffTime = DiffTime.of(60.seconds)

  /** The idle limit of a stated `ChainSyncIdleTimeout`: 0 is none (`customizeChainSyncTimeout`,
    * cardano-node d9ee5c7a `cardano-node/src/Cardano/Node/Run.hs:547-551`), and so is a negative
    * time, which the driver gives to `timeout` as it gives -1 where a state has no limit
    * (`mkDriverWithLimits`, `Ouroboros/Network/Driver/Limits.hs:130-131`, ouroboros-network
    * e1d9cb90).
    */
  def idleOf(stated: DiffTime): ProtocolDeadline =
    if stated.toPicoseconds <= 0 then ProtocolDeadline.Unbounded
    else ProtocolDeadline.After(stated.toTimeout)

  /** `.:?` of the flat file's keys (cardano-node d9ee5c7a
    * `Configuration/POM.hs:402-403,432,448-463`; 11.2.4's, 206291115 `:370-371,400,412-423`). The
    * `11.1` and Leios builds read none.
    */
  private[node] def parse(
      k: ConfigFields[NodeConfig.TopLevelKey],
      build: ReferenceBuild
  ): Either[ConfigError, NetworkSettings] = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Leios => Right(NetworkSettings())
    case ReferenceBuild.Release11_2 | ReferenceBuild.Release12_0 =>
      given ReferenceBuild = build
      for
        idle <- k.diffTime("ProtocolIdleTimeout")
        timeWait <- k.diffTime("TimeWaitTimeout")
        chainSyncIdle <- k.diffTime("ChainSyncIdleTimeout")
        _ <- coreAffinity(k)
        second <- secondLogic(k)
        delay <- k.diffTime("TxSubmissionInitDelay")
        window <- secondWindow(k, build)
      yield NetworkSettings(
        idle,
        timeWait,
        chainSyncIdle.fold(ChainSyncRuntime.DefaultIdle)(idleOf),
        delay.getOrElse(DefaultInitDelay),
        if second then window else TxSubmissionLogic.V1
      )

  /** The second logic with the window a flat file states, two counts, each a `Word16`, read
    * whatever the logic. Only 12.0 has their keys: 11.2.4's second logic has a fixed window.
    */
  private def secondWindow(
      k: ConfigFields[NodeConfig.TopLevelKey],
      build: ReferenceBuild
  ): Either[ConfigError, TxSubmissionLogic] =
    val default = TxSubmissionLogic.DefaultWindow
    build match
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
        Right(TxSubmissionLogic.V2(default, default))
      case ReferenceBuild.Release12_0 =>
        for
          window <- k.word(16)("TxSubmissionMaxUnacknowledgedTxIds")
          request <- k.word(16)("TxSubmissionMaxTxIdsToRequest")
        yield TxSubmissionLogic.V2(
          window.fold(default)(_.toInt),
          request.fold(default)(_.toInt)
        )

  /** `ResponderCoreAffinityPolicy` and its older name `ForkPolicy` (cardano-node d9ee5c7a
    * `Configuration/POM.hs:242,448-451`; 206291115 `:218,412-415`): read for the values the
    * reference refuses. The node has no use for either, since its fibers belong to no core. The
    * refusals are those of the derived `FromJSON ResponderCoreAffinityPolicy`
    * ([[CoreAffinityError]]).
    */
  private[node] def coreAffinity(
      k: ConfigFields[NodeConfig.TopLevelKey]
  ): Either[ConfigError, Unit] =
    def policy(key: NodeConfig.TopLevelKey): Either[ConfigError, Unit] =
      def refused(cause: CoreAffinityError) =
        Left(ConfigFields.error(ConfigFieldError.CoreAffinity(k.name, key, cause)))
      k.value(key)
        .fold(Right(()))(json =>
          json.asString match
            case None => refused(CoreAffinityError.NotText(JsonKind.of(json)))
            case Some("NoResponderCoreAffinity" | "ResponderCoreAffinity") => Right(())
            case Some(tag) => refused(CoreAffinityError.UnknownTag(tag))
        )
    policy("ResponderCoreAffinityPolicy") *> policy("ForkPolicy")

  /** `FromJSON TxSubmissionLogicVersion` (ouroboros-network e1d9cb90 `OrphanInstances.hs:112-116`,
    * f4bf3dd0 `:107-111`): whether the file asks for the second logic. A value it refuses is
    * refused in its words, and one that is no text in those of `withText`.
    */
  private[node] def secondLogic(
      k: ConfigFields[NodeConfig.TopLevelKey]
  ): Either[ConfigError, Boolean] =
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

/** Why a flat file's `ResponderCoreAffinityPolicy` or `ForkPolicy` is refused, in the words of the
  * derived `FromJSON` of a type whose constructors have no fields (`parseAllNullarySum`, aeson
  * v2.2.5.1 `src/Data/Aeson/Types/FromJSON.hs:1123-1147`), under the type's name (`:1049`; module
  * `Cardano.Node.Configuration.POM`, cardano-node d9ee5c7a `Configuration/POM.hs:15,242`).
  */
enum CoreAffinityError extends WordedError:
  /** A text that names none of the constructors. */
  case UnknownTag(tag: String)

  /** `withText` of another type. */
  case NotText(found: JsonKind)

  def message: String =
    val cause = this match
      case UnknownTag(tag) =>
        val tags = ResponderCoreAffinityPolicy.values.map(p => HaskellShow.text(p.toString))
        s"expected one of the tags ${tags.mkString("[", ",", "]")}, but found tag ${HaskellShow.text(tag)}"
      case NotText(found) => s"expected String, but encountered $found"
    s"parsing Cardano.Node.Configuration.POM.ResponderCoreAffinityPolicy failed, $cause"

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
