// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.tools

import java.nio.file.Path
import cats.effect.{ExitCode, IO}
import cats.mtl.Handle
import cats.syntax.all.*
import fs2.io.file.Path as FsPath
import io.circe.Json
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.node.{NodeSetup, ReferenceBuildFlag}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.storage.{ScalusDbImport, ScalusDbImportError}

/** `import-scalus-db --scalus-db <dir> (--genesis-dir <dir> | --config <config.json>) --db <dir>
  * [--stop-slot N] [--reference-build <build>]`
  *
  * Reads only the raw immutable blocks (`<scalus-db>/immutable`, never written) from a Scalus
  * database and appends verified blocks into a clean Scarab database under `--db`, without copying
  * `snapshots/`, `utxo/`, `volatile/`, or `.plutus-vm-scalus`. The next `follow --db <dir>` with
  * `--plutus-vm scarab` replays those blocks locally from genesis using Scarab's own evaluator
  * without re-downloading from peers (Path A block-only import, issue #43; evaluator isolation
  * policy in ADR 0027).
  */
object ScalusDbImportCommand:
  val Usage: String =
    "usage: import-scalus-db --scalus-db <dir> (--genesis-dir <dir> | --config <config.json>) --db <dir> [--stop-slot N] [--reference-build <build>]\n" +
      "--reference-build names the build that wrote the input database. " + ReferenceBuildFlag.Help

  final case class Options(
      scalusDb: Path,
      db: Path,
      genesisDir: Option[Path],
      config: Option[Path],
      stopSlot: Option[Long],
      build: ReferenceBuild = ReferenceBuild.Default
  )

  private val Flags =
    Set("scalus-db", "genesis-dir", "config", "db", "stop-slot", "reference-build")

  def parse(args: List[String]): Either[ConfigError, Options] =
    def bad[A](problem: ConfigProblem): Either[ConfigError, A] = Left(
      ConfigError(ConfigProblem.WithUsage(problem, Usage))
    )
    @annotation.tailrec
    def go(rest: List[String], acc: Map[String, String]): Either[ConfigError, Map[String, String]] =
      rest match
        case Nil => Right(acc)
        case flag :: value :: tail if flag.startsWith("--") =>
          val name = flag.drop(2)
          if !Flags.contains(name) then bad(ConfigProblem.UnknownFlag(flag))
          else if acc.contains(name) then bad(ConfigProblem.DuplicateFlag(flag))
          else go(tail, acc.updated(name, value))
        case flag :: Nil if flag.startsWith("--") => bad(ConfigProblem.MissingFlagValue(flag))
        case other :: _                           => bad(ConfigProblem.UnexpectedArgument(other))
    for
      flags <- go(args, Map.empty)
      scalusDb <- flags
        .get("scalus-db")
        .toRight(
          ConfigError(ConfigProblem.WithUsage(ConfigProblem.MissingFlag("--scalus-db"), Usage))
        )
      db <- flags
        .get("db")
        .toRight(ConfigError(ConfigProblem.WithUsage(ConfigProblem.MissingFlag("--db"), Usage)))
      _ <- Either.cond(
        flags.contains("genesis-dir") || flags.contains("config"),
        (),
        ConfigError(
          ConfigProblem.WithUsage(
            ConfigProblem.RequiredOneOf(Set("--genesis-dir", "--config")),
            Usage
          )
        )
      )
      stop <- flags.get("stop-slot").traverse { t =>
        t.toLongOption
          .filter(_ >= 0)
          .toRight(
            ConfigError(ConfigProblem.WithUsage(ConfigProblem.FlagValue("--stop-slot", t), Usage))
          )
      }
      build <- ReferenceBuildFlag.parse(flags.get("reference-build"), Usage)
    yield Options(
      Path.of(scalusDb),
      Path.of(db),
      flags.get("genesis-dir").map(Path.of(_)),
      flags.get("config").map(Path.of(_)),
      stop,
      build
    )

  def run(args: List[String]): IO[ExitCode] =
    parse(args) match
      case Left(e) => IO.println(e.message).as(ExitCode(2))
      case Right(options) =>
        log("referenceBuild", ReferenceBuildFlag.fields(options.build)*) *>
          IO.blocking(setupOf(options)).flatMap {
            case Left(e) => IO.println(e.message).as(ExitCode(2))
            case Right(setup) =>
              val experimental = setup.config.settings.experimentalHardForksEnabled
              log("unstableReferenceBuild", "build" -> Json.fromString(options.build.name))
                .whenA(ReferenceBuildFlag.warns(options.build, experimental)) *>
                imported(config(options, setup))
          }

  private[tools] def config(options: Options, setup: NodeSetup): ScalusDbImport.Config =
    ScalusDbImport.Config(
      FsPath.fromNioPath(options.scalusDb),
      FsPath.fromNioPath(options.db),
      setup.identity,
      setup.geometry.byron.epochSlots,
      options.stopSlot,
      build = options.build
    )

  private def imported(config: ScalusDbImport.Config): IO[ExitCode] =
    Handle
      .allow[ScalusDbImportError] {
        xyz.kd5ujc.scarab.storage.DatabaseOwnership.Locks.make[IO].flatMap { dbLocks =>
          given xyz.kd5ujc.scarab.storage.DatabaseOwnership.Locks[IO] = dbLocks
          ScalusDbImport.run[IO](config, progress).map(Some(_))
        }
      }
      .rescue(e => log("error", "message" -> Json.fromString(e.message)).as(None))
      .flatMap {
        case Some(r) =>
          log(
            "done",
            "appended" -> Json.fromLong(r.appended),
            "skipped" -> Json.fromLong(r.skipped),
            "chunks" -> Json.fromInt(r.chunks),
            "tipSlot" -> r.tip.fold(Json.Null)(t => Json.fromBigInt(t.slot)),
            "tipHash" -> r.tip.fold(Json.Null)(t => Json.fromString(t.hash.hex)),
            "tipBlockNo" -> r.tip.fold(Json.Null)(t => Json.fromBigInt(t.blockNo)),
            "stoppedAtSlot" -> Json.fromBoolean(r.stoppedAtSlot),
            "seconds" -> Json.fromLong(r.elapsed.toSeconds)
          ).as(ExitCode.Success)
        case None => IO.pure(ExitCode(1))
      }

  private[tools] def setupOf(options: Options): Either[ConfigError, NodeSetup] =
    options.config match
      case Some(file) => NodeSetup.fromConfigFile(options.build)(file, options.genesisDir)
      case None =>
        options.genesisDir
          .toRight(ConfigError(ConfigProblem.MissingGenesis))
          .flatMap(NodeSetup.fromDirectory(options.build))

  private def progress(p: ScalusDbImport.Progress): IO[Unit] =
    log(
      "progress",
      "appended" -> Json.fromLong(p.appended),
      "skipped" -> Json.fromLong(p.skipped),
      "chunks" -> Json.fromInt(p.chunks),
      "slot" -> Json.fromBigInt(p.slot)
    )

  private def log(event: String, fields: (String, Json)*): IO[Unit] =
    IO.println(
      Json
        .obj(
          ("kind", Json.fromString("importScalusDb")) +: (
            "event",
            Json.fromString(event)
          ) +: fields*
        )
        .noSpaces
    )
