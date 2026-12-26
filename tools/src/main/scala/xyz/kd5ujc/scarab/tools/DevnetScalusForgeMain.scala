// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.tools

import cats.effect.{ExitCode, IO, IOApp}
import xyz.kd5ujc.scarab.ledger.ConfigError
import xyz.kd5ujc.scarab.node.{Main, NodeSetup, StartFloor}
import xyz.kd5ujc.scarab.plutus.PlutusVm

/** Devnet-only test entry point for exercising `--plutus-vm scalus` block forging in
  * `scripts/devnet.py pool --plutus-load --plutus-vm scalus` while the shipping CLI
  * (`xyz.kd5ujc.scarab.node.Main`) continues to refuse `--forge` with `--plutus-vm scalus` (ADR
  * 0027, amendment of 2026-12-14).
  *
  * Lives strictly in `tools` (excluded from `node/assembly` and `node/releaseInventory`) and
  * refuses any invocation that does not explicitly request both `--forge` and `--plutus-vm scalus`,
  * as well as official public networks (mainnet, preprod, preview).
  */
object DevnetScalusForgeMain extends IOApp:
  private val OfficialNetworkMagics: Set[Long] = Set(764824073L, 1L, 2L)

  private[tools] enum Refusal:
    case NotScalusForging
    case OfficialNetworkUnsupported
    case InvalidArguments(error: ConfigError)

  private[tools] def admit(args: List[String]): Either[Refusal, Main.Options] =
    Main.parseWith(args, Main.ForgingVmPolicy.DevnetTestOnly) match
      case Left(error) => Left(Refusal.InvalidArguments(error))
      case Right(options) =>
        if options.forge.isEmpty || options.plutusVm != PlutusVm.Scalus then
          Left(Refusal.NotScalusForging)
        else if options.network.isDefined then Left(Refusal.OfficialNetworkUnsupported)
        else Right(options)

  private[tools] def admitGenesis(options: Main.Options): Either[Refusal, Unit] =
    val loaded = options.configFile match
      case Some(config) =>
        NodeSetup.fromConfigFile(options.referenceBuild)(config, options.genesisDir)
      case None =>
        options.genesisDir match
          case Some(dir) => NodeSetup.fromDirectory(options.referenceBuild)(dir)
          case None =>
            Left(
              ConfigError(
                xyz.kd5ujc.scarab.ledger.ConfigProblem.Usage("--genesis-dir or --config required")
              )
            )
    loaded match
      case Left(error) => Left(Refusal.InvalidArguments(error))
      case Right(setup) =>
        if OfficialNetworkMagics.contains(setup.identity.magic) then
          Left(Refusal.OfficialNetworkUnsupported)
        else Right(())

  // the node's start first, before the arguments' genesis is read ([[StartFloor]], #1970)
  def run(args: List[String]): IO[ExitCode] =
    StartFloor.read(IO.realTimeInstant).flatMap(admitted(args, _))

  private def admitted(args: List[String], startedAt: StartFloor): IO[ExitCode] =
    admit(args) match
      case Left(Refusal.NotScalusForging) =>
        IO.consoleForIO
          .errorln(
            "DevnetScalusForgeMain is a devnet-only test entry point and requires both --forge and --plutus-vm scalus"
          )
          .as(ExitCode(2))
      case Left(Refusal.OfficialNetworkUnsupported) =>
        IO.consoleForIO
          .errorln(
            "DevnetScalusForgeMain is restricted to local devnets and refuses official networks (mainnet, preprod, preview)"
          )
          .as(ExitCode(2))
      case Left(Refusal.InvalidArguments(error)) =>
        IO.println(error.message).as(ExitCode(2))
      case Right(options) =>
        IO.blocking(admitGenesis(options)).flatMap {
          case Left(Refusal.OfficialNetworkUnsupported) =>
            IO.consoleForIO
              .errorln(
                "DevnetScalusForgeMain is restricted to local devnets and refuses official networks (mainnet, preprod, preview)"
              )
              .as(ExitCode(2))
          case Left(Refusal.InvalidArguments(error)) =>
            IO.println(error.message).as(ExitCode(2))
          case Left(Refusal.NotScalusForging) =>
            IO.consoleForIO
              .errorln(
                "DevnetScalusForgeMain is a devnet-only test entry point and requires both --forge and --plutus-vm scalus"
              )
              .as(ExitCode(2))
          case Right(()) =>
            Main.runWith(args, Main.ForgingVmPolicy.DevnetTestOnly, startedAt)
        }
