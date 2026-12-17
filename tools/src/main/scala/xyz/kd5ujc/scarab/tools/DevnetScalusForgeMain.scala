// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.tools

import cats.effect.{ExitCode, IO, IOApp}
import xyz.kd5ujc.scarab.ledger.ConfigError
import xyz.kd5ujc.scarab.node.Main
import xyz.kd5ujc.scarab.plutus.PlutusVm

/** Devnet-only test entry point for exercising `--plutus-vm scalus` block forging in
  * `scripts/devnet.py pool --plutus-load --plutus-vm scalus` while the shipping CLI
  * (`xyz.kd5ujc.scarab.node.Main`) continues to refuse `--forge` with `--plutus-vm scalus` (ADR
  * 0027, amendment of 2026-12-14).
  *
  * Lives strictly in `tools` (excluded from `node/assembly` and `node/releaseInventory`) and
  * refuses any invocation that does not explicitly request both `--forge` and `--plutus-vm scalus`.
  */
object DevnetScalusForgeMain extends IOApp:
  private[tools] enum Refusal:
    case NotScalusForging
    case InvalidArguments(error: ConfigError)

  private[tools] def admit(args: List[String]): Either[Refusal, Unit] =
    Main.parseWith(args, Main.ForgingVmPolicy.DevnetTestOnly) match
      case Left(error) => Left(Refusal.InvalidArguments(error))
      case Right(options) =>
        if options.forge.isDefined && options.plutusVm == PlutusVm.Scalus then Right(())
        else Left(Refusal.NotScalusForging)

  def run(args: List[String]): IO[ExitCode] =
    admit(args) match
      case Left(Refusal.NotScalusForging) =>
        IO.consoleForIO
          .errorln(
            "DevnetScalusForgeMain is a devnet-only test entry point and requires both --forge and --plutus-vm scalus"
          )
          .as(ExitCode(2))
      case Left(Refusal.InvalidArguments(error)) =>
        IO.println(error.message).as(ExitCode(2))
      case Right(()) =>
        Main.runWith(args, Main.ForgingVmPolicy.DevnetTestOnly)
