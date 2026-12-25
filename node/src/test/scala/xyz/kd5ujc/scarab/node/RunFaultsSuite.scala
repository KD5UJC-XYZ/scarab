// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{ExitCode, IO, Ref}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.ledger.StorageError
import xyz.kd5ujc.scarab.storage.LeiosStoreError

/** What a run says of its faults, and how it exits, where a store fails as it is closed. */
class RunFaultsSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  private def written(cause: Throwable): Fatal =
    Fatal.Storage(StorageError.LeiosStore(LeiosStoreError.Io(cause)))

  private object Broken extends RuntimeException with scala.util.control.NoStackTrace
  private val write = written(Broken)
  private val other = Fatal.Defect(new RuntimeException("another fault"))

  /** The lines said, the faults stopped for, and the exit of a run that ended with 0. */
  private def run(
      use: (RunFaults[IO], Fatal => IO[Unit]) => IO[Unit]
  ): IO[(Vector[Fatal], Vector[Fatal], ExitCode)] =
    for
      lines <- Ref.of[IO, Vector[Fatal]](Vector.empty)
      stops <- Ref.of[IO, Vector[Fatal]](Vector.empty)
      faults <- RunFaults.create[IO](f => lines.update(_ :+ f))
      _ <- use(faults, faults.closing(f => stops.update(_ :+ f)))
      result <- (lines.get, stops.get, faults.exit(ExitCode.Success)).tupled
    yield result

  test("a run without a fault exits as it ended") {
    run((_, _) => IO.unit).assertEquals((Vector.empty, Vector.empty, ExitCode.Success))
  }

  test("a write that fails as the store is closed is said and decides the exit") {
    run((_, closing) => closing(write))
      .assertEquals((Vector(write), Vector(write), Main.FaultExitCode(write)))
  }

  test("a write reported before the store is closed is not said again, and decides the exit") {
    run((faults, closing) => faults.log(write) *> closing(written(Broken)))
      .assertEquals((Vector(write), Vector.empty, Main.FaultExitCode(write)))
  }

  test("a failed write reported by one that it stopped is not said again") {
    val stopped = Fatal.Storage(
      StorageError.LeiosStore(LeiosStoreError.WriterStopped(LeiosStoreError.Io(Broken)))
    )
    run((faults, closing) => faults.log(stopped) *> closing(write))
      .assertEquals((Vector(stopped), Vector.empty, Main.FaultExitCode(write)))
  }

  test("a write that fails after another fault is said too, and the first decides the exit") {
    run((faults, closing) => faults.log(other) *> closing(write))
      .assertEquals((Vector(other, write), Vector(write), Main.FaultExitCode(other)))
  }
