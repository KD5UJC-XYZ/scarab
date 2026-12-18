// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Deferred, ExitCode, IO, IOApp}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.node.assertions.Assertions
import xyz.kd5ujc.scarab.node.log.{Log, LogRouter, LogSettings, NodeEvent}
import xyz.kd5ujc.scarab.protocol.ChainSync
import scala.concurrent.duration.*

/** The end of a run that `LogExitSuite` cannot reach with the node itself, as a process of its own:
  * a stall exit (`stall`), which needs a peer with a longer chain and a stall of minutes, and a
  * fatal error (`fatal`), which needs a fault the node cannot be made to meet on demand. It goes
  * through the node's own parts: the log of [[LogRouter.resource]], the fatal path of
  * [[Main.faultReporter]], the last line of [[Main.finishedLine]] and the exit code of
  * [[Main.exitCode]]. It logs one line of more than [[First]] bytes, waits for a line on stdin (the
  * test's trigger), then ends the run as asked; its log, stdout in JSON and every line on stderr
  * too, closes as the node's does. Asked for `merged`, it logs the [[Merged]] lines, each of
  * [[Large]] bytes of one letter, and ends: run with stdout and stderr one pipe, every line comes
  * out twice, whole.
  */
object LogExitProbe extends IOApp:
  /** The size of the probe's first line, at least: larger than the pipe its stdout is held in. */
  val First: Int = 64 * 1024

  /** The letters of the lines of `merged`, one line each. */
  val Merged: List[Char] = ('a' to 'h').toList

  /** The size of a line of `merged`: many times what a pipe writes whole (`PIPE_BUF`). */
  val Large: Int = 256 * 1024

  def run(args: List[String]): IO[ExitCode] =
    LogSettings
      .parse(Map("log-stderr" -> "json"), Map("log-severity" -> List("stderr:*=Debug")))
      .fold(error => IO.raiseError(new IllegalArgumentException(error.message)), IO.pure)
      .flatMap(settings =>
        LogRouter.resource[IO](settings).use { router =>
          given Log[IO] = router
          def logged(event: NodeEvent) = router.emit(event)
          if args == List("merged") then
            Merged
              .traverse_(letter => logged(NodeEvent.Listening(letter.toString * Large)))
              .as(ExitCode.Success)
          else
            for
              _ <- logged(NodeEvent.Listening("p" * First))
              _ <- IO.blocking(scala.io.StdIn.readLine()).void
              ended <- args match
                case List("stall") =>
                  logged(NodeEvent.StallExit(10.minutes, BigInt(1), BigInt(2)))
                    .as(Main.RunEnd.Stalled)
                case _ => faulted
              _ <- Main.finishedLine(ended, logged(NodeEvent.Finished(ChainSync.Point.Origin, 0)))
            yield Main.exitCode(ended)
        }
      )

  /** A fault reported as the node reports one, and the run it ends. */
  private def faulted(using Log[IO]): IO[Main.RunEnd] =
    given Assertions[IO] = Assertions.noop[IO]
    for
      fault <- Deferred[IO, Fatal]
      reporter <- Main.faultReporter(
        fault,
        f => Log[IO].emit[NodeEvent](NodeEvent.Faulted(f))
      )
      _ <- reporter.report(Fatal.Defect(new IllegalStateException("the log's exit probe")))
      ended <- fault.get
    yield Main.RunEnd.Faulted(ended)
