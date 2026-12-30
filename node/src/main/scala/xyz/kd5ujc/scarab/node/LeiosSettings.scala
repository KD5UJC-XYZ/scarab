// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.network.DiffTime
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.node.forge.PreparationLeadSlots
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

enum LeiosDbBackend:
  case InMemory, SQLite

/** Configuration/Leios.hs:24-131 and POM.hs:390,443-445,828,876 at cardano-node b004fe0c.
  * `LeiosMinOfferLead` is no key of the node's: the node of rc-2026w49 has no offer lead
  * (cardano-node 78843ec2 `cardano-node/src/Cardano/Node/Configuration/POM.hs` reads no such key,
  * nor does its re-tag 2d43d1c5, and ouroboros-consensus a65b396b offers by the notify log,
  * `Ouroboros/Consensus/Leios/NotifyLog.hs:180-217`), so a configuration that sets it is read as
  * one with any other key the node does not know (`ignoredKeys`). `configured` names explicit keys
  * so an unused-setting diagnostic does not report defaults the operator never requested.
  */
final case class LeiosSettings(
    egressBudgetMbps: Double = 250,
    database: LeiosDbBackend = LeiosDbBackend.SQLite,
    adaptiveEndorsements: Option[LeiosAdaptiveEndorsements.Config] = None,
    configured: Set[String] = Set.empty,
    preparedForging: PreparationLeadSlots = PreparationLeadSlots.OneSlotBefore,
    egressPollInterval: FiniteDuration = Duration.Zero,
    announcementAges: LeiosAnnouncementAgeLimits = LeiosAnnouncementAgeLimits.Default
):
  def unused: List[String] = configured.toList.sorted.map(key => s"$key: recognised but unused")

object LeiosSettings:
  private val keys: List[NodeConfig.TopLevelKey] =
    List[NodeConfig.TopLevelKey](
      "EgressBudgetMbps",
      "LeiosDbConfig",
      "LeiosMinOfferLead",
      "LeiosAdaptiveEndorsements"
    )

  /** The keys of cardano-node 12.0.0's flat reader whose settings the node does not use: Peras is
    * not implemented, the transaction submission window is `TxSubmissionLogicV2` 's, which it does
    * not run (#1979), and its fibers belong to no core. It reads them, so that a value the
    * reference refuses is refused.
    */
  private[node] val Unused12: List[NodeConfig.TopLevelKey] =
    List[NodeConfig.TopLevelKey](
      "PerasEnabled",
      "TxSubmissionLogicVersion",
      "TxSubmissionMaxUnacknowledgedTxIds",
      "TxSubmissionMaxTxIdsToRequest",
      "ResponderCoreAffinityPolicy",
      "ForkPolicy"
    )

  /** Those of [[Unused12]] that cardano-node 11.2.4 reads too (206291115
    * `Configuration/POM.hs:412-419`), which has no key for Peras or for the submission window.
    */
  private[node] val Unused11_2: List[NodeConfig.TopLevelKey] =
    List[NodeConfig.TopLevelKey](
      "TxSubmissionLogicVersion",
      "ResponderCoreAffinityPolicy",
      "ForkPolicy"
    )

  /** Only the release parsers read the old backend selector. W49 opens its on-disk LeiosDB directly
    * (ouroboros-consensus d6856cd1 `Node.hs:1315-1321`).
    */
  private[node] def parse(
      k: ConfigFields[NodeConfig.TopLevelKey],
      build: ReferenceBuild
  ): Either[ConfigError, LeiosSettings] =
    for
      _ <- build match
        case ReferenceBuild.Release12_0 =>
          // `.:?` of a `Bool` (cardano-node d9ee5c7a `Configuration/POM.hs:375`);
          // [[NetworkSettings]] reads the others of [[Unused12]]
          k.optional[Boolean]("PerasEnabled").void
        case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
          Right(())
      poll <- pollInterval(k, build)
      // 12.0 reads neither this key nor `LeiosAdaptiveEndorsements`, so it takes any value of them
      // (none in cardano-node d9ee5c7a or ouroboros-consensus ea09ca5b)
      egress <- build match
        case ReferenceBuild.Release12_0 => Right(None)
        case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
          k.realFloat("EgressBudgetMbps")
      database <- build match
        case ReferenceBuild.Leios | ReferenceBuild.Release12_0       => Right(None)
        case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => readReleaseBackend(k)
      prepared <- build match
        case ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
          k.optional[Boolean]("PreparedForging")
        case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
          k.word64("LeiosMinOfferLead").as(None)
      adaptive <- build match
        case ReferenceBuild.Release12_0 => Right(None)
        case ReferenceBuild.Leios =>
          k.obj("LeiosAdaptiveEndorsements").flatMap(_.flatTraverse(readAdaptive))
        case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
          k.obj("LeiosAdaptiveEndorsements")
            .flatMap(_.traverse(validateReleaseAdaptive))
            .as(None)
      ages <- build match
        case ReferenceBuild.Leios | ReferenceBuild.Release12_0       => announcementAges(k, build)
        case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => Right(None)
    yield
      val unused = build match
        case ReferenceBuild.Leios       => List.empty[NodeConfig.TopLevelKey]
        case ReferenceBuild.Release12_0 => Unused12
        case ReferenceBuild.Release11_1 => keys
        case ReferenceBuild.Release11_2 => keys ++ Unused11_2
      LeiosSettings(
        egress.getOrElse(250),
        database.getOrElse(LeiosDbBackend.SQLite),
        adaptive,
        unused.filter(key => k.value(key).nonEmpty).toSet[String],
        PreparationLeadSlots.of(prepared),
        poll,
        ages.getOrElse(LeiosAnnouncementAgeLimits.Default)
      )

  /** W49 POM.hs:388,821,952-954 (cardano-node 2d43d1c5) and 12.0's `Configuration/POM.hs:404,844`
    * (cardano-node d9ee5c7a), whose diffusion bounds it ([[boundedPoll]]), as 11.2.4's `:372,799`
    * (206291115). The 11.1 build has none here.
    */
  private[node] def pollInterval(
      k: ConfigFields[NodeConfig.TopLevelKey],
      build: ReferenceBuild
  ): Either[ConfigError, FiniteDuration] = build match
    case ReferenceBuild.Release11_1 => Right(Duration.Zero)
    case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
      k.diffTime("EgressPollInterval")(using build)
        .map(_.fold[FiniteDuration](Duration.Zero)(boundedPoll))

  /** The poll interval of the node-to-node writers, `max 0 (min 0.200 stated)` (`mkInterfaces`,
    * `Ouroboros/Network/Diffusion.hs:948-953` at ouroboros-network e1d9cb90, 1062-1067 at
    * 7732e7ec, 949 at f4bf3dd0).
    */
  private[node] def boundedPoll(stated: DiffTime): FiniteDuration =
    (stated.toPicoseconds.max(0).min(BigInt(200000000000L)) / 1000).toLong.nanos

  /** `parseLeiosAnnouncementAgeLimits` (cardano-node 644be620
    * `cardano-node/src/Cardano/Node/Configuration/POM.hs:454-455, 1191-1196`): `Send` and
    * `Receive`, both required, in seconds; none where the file does not set them, for which the
    * node takes the defaults (ouroboros-consensus ee9649b0 `Node.hs:1212, 1427-1431`).
    */
  private[node] def announcementAges(
      k: ConfigFields[NodeConfig.TopLevelKey],
      build: ReferenceBuild
  ): Either[ConfigError, Option[LeiosAnnouncementAgeLimits]] =
    given ReferenceBuild = build
    k.obj("LeiosAnnouncementAgeLimits")
      .flatMap(_.traverse { ages =>
        for
          send <- ages.requiredDiffTime("Send")
          receive <- ages.requiredDiffTime("Receive")
          limits <- LeiosAnnouncementAgeLimits
            .of(send, receive)
            .leftMap(e =>
              ConfigFields.error(ConfigFieldError.AnnouncementAges("LeiosAnnouncementAgeLimits", e))
            )
        yield limits
      })

  private def readReleaseBackend(
      k: ConfigFields[NodeConfig.TopLevelKey]
  ): Either[ConfigError, Option[LeiosDbBackend]] =
    k
      .obj("LeiosDbConfig")
      .flatMap(_.traverse { db =>
        db.required[String]("Backend").flatMap {
          case "InMemory" => Right(LeiosDbBackend.InMemory)
          case "SQLite"   => Right(LeiosDbBackend.SQLite)
          case other =>
            Left(
              ConfigError(
                ConfigProblem.Selection("LeiosDbConfig.Backend", other, Set("InMemory", "SQLite"))
              )
            )
        }
      })

  /** Release builds validate the historical keys before reporting this controller as unused. */
  private def validateReleaseAdaptive(k: ConfigFields[String]): Either[ConfigError, Unit] =
    for
      _ <- k.optional[Boolean]("Enabled")
      _ <- k.realFloat("GainP")
      _ <- k.realFloat("Attack")
      _ <- k.realFloat("Release")
      _ <- k.realFloat("MinScale")
      _ <- k.int("AliveWindow")
    yield ()

  /** `FromJSON LeiosAdaptiveEndorsements` (cardano-node 2d43d1c5
    * `cardano-node/src/Cardano/Node/Configuration/Leios.hs:30-38`): `Enabled` (true when absent),
    * and `Decrease`, `Increase` and `MinScale`, each defaulting to `defaultLeiosAdaptiveEbConfig`
    * 's, read as the reference reads them, without range checks; disabled, no controller runs and
    * the forger forges at the whole capacity.
    */
  private def readAdaptive(
      k: ConfigFields[String]
  ): Either[ConfigError, Option[LeiosAdaptiveEndorsements.Config]] =
    val defaults = LeiosAdaptiveEndorsements.Config.default
    for
      enabled <- k.optional[Boolean]("Enabled")
      decrease <- k.realFloat("Decrease")
      increase <- k.realFloat("Increase")
      minScale <- k.realFloat("MinScale")
    yield Option.when(enabled.getOrElse(true))(
      LeiosAdaptiveEndorsements.Config(
        decrease.getOrElse(defaults.decrease),
        increase.getOrElse(defaults.increase),
        minScale.getOrElse(defaults.minScale)
      )
    )
