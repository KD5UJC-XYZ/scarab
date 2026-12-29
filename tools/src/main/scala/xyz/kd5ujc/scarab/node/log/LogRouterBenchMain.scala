// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import cats.effect.{IO, IOApp, Resource}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{BlockRef, FollowerEvent}
import xyz.kd5ujc.scarab.protocol.{ChainSync, Era}

/** What logging costs the fibers that log, and what the file sink keeps of it: the time several
  * fibers take to offer their lines at once, against a file sink that admits every line (`file`),
  * and against the same sink with every line silenced (`silenced`), where the route filter drops
  * the line before the clock, the offers' lock and the queue. `tell` never waits for a write (ADR
  * 0028), so the time is the offers' alone, and a sink slower than the fibers drops what its full
  * queue does not hold: each round says apart how many lines were offered, how many the sink
  * dropped, and how many it wrote, with those it wrote as the log closed.
  *
  * Not part of `check`: run it with `bash scripts/sbtw "tools/runMain
  * xyz.kd5ujc.scarab.node.log.LogRouterBenchMain"`. It prints a `HOST` line with the processors the
  * JVM sees, a `METRIC` line per configuration and writer count, and a `DIGEST` line per
  * configuration with the bytes that reached the file, so a reader can see the work happened rather
  * than trust the timing. The temporary directory it writes to is removed when it ends. The figures
  * are recorded in `docs/performance/logging-and-the-router.md`.
  */
object LogRouterBenchMain extends IOApp.Simple:
  /** The lines one round writes, all writers together. */
  private val lines = 240000

  /** The writer counts a round uses. */
  private val writers = List(1, 4, 16)

  /** A real line: the per-block `Extended` event, through the router's own renderer. The block and
    * the tip are a plain thirty-two-byte hash and a slot, so the harness reads no fixture.
    */
  private val hash: Bytes = Bytes.fromArray(Array.fill(32)(0xab.toByte))

  private val block: BlockRef = BlockRef(BigInt(4200), hash, BigInt(17))

  private val extended: Traced.FollowerLine =
    FollowerEvent.Extended(
      block,
      BigInt(0),
      Some(ChainSync.Tip(block.point, ChainSync.UInt64.saturating(17))),
      Era.Conway
    )

  private val line: Line = Traced[Traced.FollowerLine].line(extended)

  private def settings(file: Path, silenced: Boolean): LogSettings =
    LogSettings(
      stdout = None,
      stderr = None,
      file = Some(FileSink(file, Format.Json, maxBytes = 1L << 30, keep = 1)),
      severity = if silenced then Map((Sink.File, Scope.All) -> Threshold.Silence) else Map.empty
    )

  /** A round: how long its offers took, how many lines they were, how many of them the sink's full
    * queue dropped, and how many are in the file once the log has closed.
    */
  private final case class Round(nanos: Long, offered: Long, dropped: Long, written: Long)

  /** The lines of the event in `file`, without the router's own `logLinesDropped` lines. */
  private def written(file: Path): IO[Long] =
    IO.blocking(Files.exists(file))
      .ifM(
        Resource
          .fromAutoCloseable(IO.blocking(Files.lines(file)))
          .use(all => IO.blocking(all.filter(_.startsWith("""{"event":"extended",""")).count)),
        IO.pure(0L)
      )

  /** `writers` fibers, each writing its share of `lines`, started one per fiber after the clock is
    * read, so the starts fall inside the timing and the `tell` calls overlap on the lock. The sink
    * is emptied first, so the digest taken after a round is that round's bytes.
    */
  private def round(s: LogSettings, w: Int, file: Path): IO[Round] =
    IO.blocking(Files.deleteIfExists(file)) *> LogRouter
      .resource[IO](s)
      .use { log =>
        val per = lines / w
        // One IO per writer, each started on its own fiber, so the tells overlap on the lock.
        val loops = List.fill(w)((0 until per).toList.traverse_(_ => log.tell(line)))
        for
          began <- IO.monotonic
          fibers <- loops.traverse(_.start)
          _ <- fibers.traverse_(_.joinWithNever)
          took <- IO.monotonic.map(_ - began)
          dropped <- log.dropped
        yield Round(took.toNanos, per.toLong * w, dropped.values.sum, _)
      }
      .ap(written(file))

  private def bytes(file: Path): IO[String] =
    IO.blocking(s"${if Files.exists(file) then Files.size(file) else 0L}")

  /** One warm-up round, then two timed rounds of which the faster is reported. `round` empties the
    * sink, so each round measures an empty file, and the digest printed once for a configuration is
    * the last of its rounds — one round's bytes, not a sum over them.
    */
  private def measure(name: String, s: LogSettings, w: Int, file: Path): IO[Unit] =
    round(s, w, file) *> List.fill(2)(()).traverse(_ => round(s, w, file)).map { rounds =>
      val best = rounds.minBy(_.nanos)
      val us = best.nanos.toDouble / best.offered / 1000.0
      val rate = best.offered.toDouble / (best.nanos.toDouble / 1e9)
      println(
        f"METRIC config=$name writers=$w offered=${best.offered} dropped=${best.dropped} written=${best.written} us_per_offer=$us%.3f offers_per_s=$rate%.0f"
      )
      ()
    }

  /** The directory the sinks write to, and its files, removed on release. */
  private val scratch: Resource[IO, Path] =
    Resource.make(IO.blocking(Files.createTempDirectory("scarab-logrouter-bench"))) { dir =>
      IO.blocking(Files.list(dir))
        .bracket(files => IO.blocking(files.iterator.asScala.foreach(Files.deleteIfExists)))(
          files => IO.blocking(files.close())
        ) *> IO.blocking(Files.deleteIfExists(dir)).void
    }

  def run: IO[Unit] =
    IO(println(s"HOST processors=${Runtime.getRuntime.availableProcessors}")) *> scratch.use {
      dir =>
        val configs = List(
          "file" -> dir.resolve("file.jsonl"),
          "silenced" -> dir.resolve("silenced.jsonl")
        )
        configs.traverse_ { (name, file) =>
          // each round starts from an empty file, so a configuration's rounds are independent
          val s = settings(file, silenced = name == "silenced")
          writers.traverse_(w => measure(name, s, w, file)) *>
            bytes(file).map(n => println(s"DIGEST config=$name bytes=$n"))
        }
    }
