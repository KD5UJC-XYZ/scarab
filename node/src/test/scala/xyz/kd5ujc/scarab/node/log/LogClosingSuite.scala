// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import java.io.IOException
import java.nio.charset.StandardCharsets.UTF_8
import scala.concurrent.duration.*
import cats.data.NonEmptyList
import cats.effect.{Deferred, IO, Outcome, Ref, Resource}
import cats.effect.testkit.TestControl
import cats.effect.unsafe.IORuntimeConfig
import cats.syntax.all.*
import io.circe.parser.parse
import xyz.kd5ujc.scarab.consensus.FollowerEvent
import xyz.kd5ujc.scarab.protocol.Era

/** What races the log's closing (ADR 0028, amendment of 2026-12-28): an acknowledgement and the
  * cutoff of its sink, and an offer and the closing of the sinks. Each race runs under
  * `TestControl` for many seeds, with a check for cancelation at every step and a yield at every
  * second one, so that the two sides meet at any step; the seeds reach both ways each race can go.
  */
class LogClosingSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  import LogSamples.{block, tip}

  private val everyStep = IORuntimeConfig(1, 2)

  private val seeds: List[Long] = (1L to 200L).toList

  private def seeded(seed: Long): Some[String] =
    Some(java.util.Base64.getEncoder.encodeToString(seed.toString.getBytes(UTF_8)))

  private def extended(n: Int): Line =
    Traced[Traced.FollowerLine].line(
      new FollowerEvent.Extended(block.copy(slot = n), BigInt(0), Some(tip), Era.Conway)
    )

  private def slot(text: String): Int =
    parse(text)
      .flatMap(_.hcursor.downField("block").get[Int]("slot"))
      .fold(e => fail(s"not an extended line: $text ($e)"), identity)

  private def log(
      outputs: List[(Sink, String => IO[Either[SinkError, Unit]])],
      report: SinkReport => IO[Unit]
  ): Resource[IO, LogRouter.Router[IO]] =
    LogRouter.routed[IO](
      LogSettings(),
      outputs.map((sink, write) => (sink, Format.Json, write)),
      report,
      64,
      1.second,
      HostName.Unknown
    )

  private val full = new IOException("No space left on device")

  /** The reports of a log whose one write returns `outcome` as its sink's deadline passes. */
  private def atTheDeadline(
      seed: Long,
      outcome: Either[SinkError, Unit]
  ): IO[Vector[SinkReport]] =
    for
      gate <- Deferred[IO, Unit]
      reports <- Ref.of[IO, Vector[SinkReport]](Vector.empty)
      control <- TestControl.execute(
        Deferred[IO, Unit].flatMap(entered =>
          log(
            List(
              Sink.Stdout -> (_ =>
                entered.complete(()) *> IO.uncancelable(_ => gate.get).as(outcome)
              )
            ),
            r => reports.update(_ :+ r)
          ).use(_.tell(extended(0)) *> entered.get)
        ),
        everyStep,
        seeded(seed)
      )
      _ <- control.tick
      // the deadline passes and the write returns at one instant: the seed draws which goes first
      _ <- control.advance(LogRouter.Deadline)
      _ <- gate.complete(())
      _ <- control.tickAll
      ended <- control.results
      reported <- reports.get
    yield
      assertEquals(ended, Some(Outcome.succeeded[cats.Id, Throwable, Unit](())), s"seed $seed")
      reported

  private val unconfirmed: SinkReport =
    SinkReport.Cutoff(
      NonEmptyList.one(SinkReport.Unwritten(Sink.Stdout, 0L, unconfirmed = true, 0L))
    )

  test(
    "a write that fails as its sink is cut off is failed, and reported with its cause, or unconfirmed: never both, nor neither"
  ) {
    val failed = Vector(
      SinkReport.Failed(Sink.Stdout, SinkError.Write(full)),
      SinkReport.Closed(Sink.Stdout, 1L)
    )
    seeds
      .traverse(seed =>
        atTheDeadline(seed, SinkError.Write(full).asLeft).map { reported =>
          assert(
            reported == failed || reported == Vector(unconfirmed),
            s"seed $seed: ${reported.mkString("\n")}"
          )
          reported == failed
        }
      )
      .map(went => assertEquals(went.toSet, Set(true, false)))
  }

  test("a write that returns as its sink is cut off is written, or unconfirmed") {
    seeds
      .traverse(seed =>
        atTheDeadline(seed, ().asRight).map { reported =>
          assert(
            reported.isEmpty || reported == Vector(unconfirmed),
            s"seed $seed: ${reported.mkString("\n")}"
          )
          reported.isEmpty
        }
      )
      .map(went => assertEquals(went.toSet, Set(true, false)))
  }

  test("a line offered as the log closes is in every sink, or in none") {
    seeds
      .traverse { seed =>
        TestControl.executeEmbed(
          for
            stdout <- Ref.of[IO, Vector[Int]](Vector.empty)
            file <- Ref.of[IO, Vector[Int]](Vector.empty)
            keeping = (kept: Ref[IO, Vector[Int]]) =>
              (text: String) => kept.update(_ :+ slot(text)).as(().asRight[SinkError])
            opened <- log(
              List(Sink.Stdout -> keeping(stdout), Sink.File -> keeping(file)),
              _ => IO.unit
            ).allocated
            (router, release) = opened
            _ <- (0 until 12).toList.traverse_(n => router.tell(extended(n))).both(release)
            out <- stdout.get
            all <- file.get
          yield
            assertEquals(out, all, s"seed $seed")
            assertEquals(out, out.indices.toVector, s"seed $seed: the first lines, none missing")
            out.size
          ,
          everyStep,
          seeded(seed)
        )
      }
      // in some run the closing comes between two lines: some are taken, and the rest refused
      .map(taken => assert(taken.exists(n => n > 0 && n < 12), s"lines taken: $taken"))
  }
