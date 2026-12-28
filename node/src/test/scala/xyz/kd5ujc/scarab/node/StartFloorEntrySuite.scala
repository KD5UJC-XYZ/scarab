// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{ExitCode, IO}
import java.nio.file.{Files, Path}
import java.time.Instant
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.network.FailsOnUncaught

/** The node's start is read by its entry point before anything else the run does (#1970): through
  * the entry `Main.run` delegates to, on a clock that has crossed slot boundaries once the run's
  * setup has opened its log file, before any storage, the start the node says is the entry's
  * reading.
  */
class StartFloorEntrySuite extends munit.CatsEffectSuite with FailsOnUncaught:
  override def munitIOTimeout: Duration = 2.minutes

  private val temporary = fs2.io.file.Files.forAsync[IO].tempDirectory.map(_.toNioPath)

  private val entry = Instant.parse("2026-10-16T12:00:00.050Z")

  /** Two seconds on, twenty of the fixture's 0.1 s slots, once `log` exists. */
  private def clock(log: Path): IO[Instant] =
    IO.blocking(Files.exists(log)).map(opened => if opened then entry.plusSeconds(2) else entry)

  test("the start the node says is its entry's reading, not one after the setup opened its log") {
    temporary.use { root =>
      val log = root.resolve("node.log")
      for
        code <- Main.runReading(
          clock(log),
          List(
            "follow",
            "--genesis-dir",
            "fixtures/eras/genesis",
            "--db",
            root.resolve("db").toString,
            "--peer",
            "127.0.0.1:1",
            "--query-listen",
            "off",
            "--seconds",
            "1",
            "--log-stdout",
            "off",
            "--log-file",
            log.toString
          ),
          Main.ForgingVmPolicy.Production
        )
        lines <- IO.blocking(Files.readAllLines(log).asScala.toList)
      yield
        assertEquals(code, ExitCode.Success)
        val said = lines
          .flatMap(io.circe.parser.parse(_).toOption)
          .filter(_.hcursor.get[String]("event").toOption.contains("started"))
          .map(_.hcursor.get[String]("startedAt"))
        assertEquals(said, List(Right(entry.toString)), "one started line, with the entry's start")
    }
  }
