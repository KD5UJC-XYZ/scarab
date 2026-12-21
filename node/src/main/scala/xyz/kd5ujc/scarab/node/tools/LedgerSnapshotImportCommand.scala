// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.tools

import cats.effect.{ExitCode, IO}
import cats.mtl.{Ask, Handle}
import cats.syntax.all.*
import fs2.io.file.Path as FsPath
import io.circe.Json
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.WordedError
import xyz.kd5ujc.scarab.consensus.state.{ConsensusMirrorEnv, EraLedgerState}
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.ledger.rules.EraLedger
import xyz.kd5ujc.scarab.node.{NodeSetup, ReferenceBuildFlag}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.storage.LedgerSnapshotImport
import xyz.kd5ujc.scarab.storage.haskell.state.AncillaryManifest

object LedgerSnapshotImportCommand:
  /** The verification key of the snapshot's manifest could not be read from `file`. */
  private final case class KeyUnread(file: String, cause: AncillaryManifest.KeyFailure)
      extends WordedError:
    def message: String = s"no verification key in $file: ${cause.message}"

  val Usage =
    "usage: import-ledger-snapshot --haskell-ledger <dir> --db <dir> (--config <file> | --genesis-dir <dir>) [--ancillary-manifest <file>] (--ancillary-verification-key <file> | --no-verify-ancillary) [--reference-build <build>]\n" +
      "--reference-build names the build that wrote the input database. " + ReferenceBuildFlag.Help

  /** @param build
    *   The reference build that wrote the input database (`--reference-build`).
    */
  final case class Options(
      ledger: Path,
      db: Path,
      config: Option[Path],
      genesis: Option[Path],
      manifest: Option[Path],
      key: Option[Path],
      unverified: Boolean,
      build: ReferenceBuild = ReferenceBuild.Default
  )
  private val flags = Set(
    "haskell-ledger",
    "db",
    "config",
    "genesis-dir",
    "ancillary-manifest",
    "ancillary-verification-key",
    "reference-build"
  )

  def parse(args: List[String]): Either[ConfigError, Options] =
    def bad[A](problem: ConfigProblem): Either[ConfigError, A] = Left(
      ConfigError(ConfigProblem.WithUsage(problem, Usage))
    )
    @annotation.tailrec
    def loop(
        rest: List[String],
        values: Map[String, String],
        unverified: Boolean
    ): Either[ConfigError, (Map[String, String], Boolean)] = rest match
      case Nil                                            => Right(values -> unverified)
      case "--no-verify-ancillary" :: tail if !unverified => loop(tail, values, true)
      case flag :: value :: tail
          if flags.contains(flag.stripPrefix("--")) && flag
            .startsWith("--") && !value.startsWith("--") =>
        val name = flag.drop(2)
        if values.contains(name) then bad(ConfigProblem.DuplicateFlag(flag))
        else loop(tail, values.updated(name, value), unverified)
      case flag :: _ if values.contains(flag.stripPrefix("--")) =>
        bad(ConfigProblem.DuplicateFlag(flag))
      case flag :: _ if flags.contains(flag.stripPrefix("--")) =>
        bad(ConfigProblem.MissingFlagValue(flag))
      case flag :: _ => bad(ConfigProblem.UnknownFlag(flag))
    for
      parsed <- loop(args, Map.empty, false)
      (values, unverified) = parsed
      ledger <- values
        .get("haskell-ledger")
        .toRight(
          ConfigError(ConfigProblem.WithUsage(ConfigProblem.MissingFlag("--haskell-ledger"), Usage))
        )
      db <- values
        .get("db")
        .toRight(ConfigError(ConfigProblem.WithUsage(ConfigProblem.MissingFlag("--db"), Usage)))
      _ <- Either.cond(
        values.contains("config") || values.contains("genesis-dir"),
        (),
        ConfigError(
          ConfigProblem.WithUsage(
            ConfigProblem.RequiredOneOf(Set("--config", "--genesis-dir")),
            Usage
          )
        )
      )
      _ <- Either.cond(
        unverified != values.contains("ancillary-verification-key"),
        (),
        ConfigError(ConfigProblem.WithUsage(ConfigProblem.AncillaryKeyRequired, Usage))
      )
      _ <- Either.cond(
        !unverified || !values.contains("ancillary-manifest"),
        (),
        ConfigError(ConfigProblem.AncillaryVerificationRequired)
      )
      build <- ReferenceBuildFlag.parse(values.get("reference-build"), Usage)
    yield Options(
      Path.of(ledger),
      Path.of(db),
      values.get("config").map(Path.of(_)),
      values.get("genesis-dir").map(Path.of(_)),
      values.get("ancillary-manifest").map(Path.of(_)),
      values.get("ancillary-verification-key").map(Path.of(_)),
      unverified,
      build
    )

  /** The configuration and the genesis the import reads. */
  private[tools] def setupOf(options: Options): Either[ConfigError, NodeSetup] =
    options.config.fold(
      options.genesis
        .toRight(ConfigError(ConfigProblem.MissingGenesis))
        .flatMap(NodeSetup.fromDirectory(options.build))
    )(NodeSetup.fromConfigFile(options.build)(_, options.genesis))

  /** The configuration and what the import needs from it (the Mithril bootstrap's import). */
  private[tools] def inputs(
      options: Options
  ): Either[ConfigError, (NodeSetup, LedgerSnapshotImport.Config)] =
    setupOf(options).flatMap(setup => inputs(options, setup).map(setup -> _))

  /** What the import needs from `setup`, the codec of the build's layout first. */
  private[tools] def inputs(
      options: Options,
      setup: NodeSetup
  ): Either[ConfigError, LedgerSnapshotImport.Config] =
    val layout = ReferenceBuildFlag.layout(options.build)
    for
      params <- setup.handOver
        .map(_.protocolParams)
        .orElse(setup.mirrorStart.ext.ledgerState.state match
          case i: EraLedgerState.InShelleyEra[e] =>
            given xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra[e] = i.era
            Some(EraLedger.curPParams(i.state.nes.es.ls.utxo.gov))
          case _ => None)
        .toRight(ConfigError(ConfigProblem.MissingGenesisParameters))
      trust <- options.key match
        case None => Right(LedgerSnapshotImport.Trust.Unverified)
        case Some(path) =>
          Either
            .catchNonFatal(Files.readString(path))
            .leftMap(e => ConfigError(ConfigProblem.FileRead(path.toString, e)))
            .flatMap(text =>
              AncillaryManifest
                .verificationKey(text)
                .leftMap(e => ConfigError(ConfigProblem.Ancillary(KeyUnread(path.toString, e))))
            )
            .flatMap { key =>
              val manifest = options.manifest.orElse(
                Option(options.ledger.toAbsolutePath.getParent)
                  .flatMap(p => Option(p.getParent))
                  .map(_.resolve("ancillary_manifest.json"))
              )
              manifest
                .toRight(ConfigError(ConfigProblem.MissingFlag("--ancillary-manifest")))
                .map(path => LedgerSnapshotImport.Trust.Verify(FsPath.fromNioPath(path), key))
            }
    yield LedgerSnapshotImport.Config(
      FsPath.fromNioPath(options.ledger),
      FsPath.fromNioPath(options.db),
      setup.identity,
      setup.geometry.byron.epochSlots,
      params,
      trust,
      layout
    )

  def run(args: List[String]): IO[ExitCode] = parse(args) match
    case Left(error) => IO.println(error.message).as(ExitCode(2))
    case Right(options) =>
      def refused(error: ConfigError) = IO.println(error.message).as(ExitCode(2))
      log("referenceBuild", ReferenceBuildFlag.fields(options.build)*) *>
        IO.blocking(setupOf(options)).flatMap {
          case Left(error) => refused(error)
          case Right(setup) =>
            val experimental = setup.config.settings.experimentalHardForksEnabled
            log("unstableReferenceBuild", "build" -> Json.fromString(options.build.name))
              .whenA(ReferenceBuildFlag.warns(options.build, experimental)) *>
              IO.blocking(inputs(options, setup)).flatMap(_.fold(refused, imported(setup, _)))
        }

  private def imported(setup: NodeSetup, config: LedgerSnapshotImport.Config): IO[ExitCode] =
    given Ask[IO, ConsensusMirrorEnv] = setup.mirrorAsk(IO.pure(Map.empty))
    Handle
      .allow[LedgerSnapshotImport.Error] {
        xyz.kd5ujc.scarab.storage.DatabaseOwnership.Locks.make[IO].flatMap { dbLocks =>
          given xyz.kd5ujc.scarab.storage.DatabaseOwnership.Locks[IO] = dbLocks
          LedgerSnapshotImport.run[IO](config).map(Some(_))
        }
      }
      .rescue(error => log("error", "message" -> Json.fromString(error.message)).as(None))
      .flatMap {
        case None => IO.pure(ExitCode(1))
        case Some(report) =>
          val verified = report.evidence match
            case LedgerSnapshotImport.Evidence.Verified(_, _) => true
            case LedgerSnapshotImport.Evidence.Unverified     => false
          log(
            "done",
            "slot" -> Json.fromBigInt(report.anchor.slot),
            "hash" -> Json.fromString(report.anchor.hash.hex),
            "era" -> Json.fromString(report.era.toString),
            "outputs" -> Json.fromLong(report.count),
            "coin" -> Json.fromBigInt(report.coin),
            "ancillaryVerified" -> Json.fromBoolean(verified),
            "referenceBuild" -> Json.fromString(report.build.name)
          ).as(ExitCode.Success)
      }

  private def log(event: String, fields: (String, Json)*): IO[Unit] =
    IO.println(
      Json
        .obj(
          (Vector(
            "kind" -> Json.fromString("importLedgerSnapshot"),
            "event" -> Json.fromString(event)
          ) ++ fields)*
        )
        .noSpaces
    )
