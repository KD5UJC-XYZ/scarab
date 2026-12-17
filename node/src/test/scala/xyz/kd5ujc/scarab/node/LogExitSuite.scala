// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import java.io.{BufferedReader, InputStreamReader}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import cats.effect.{IO, Resource}
import cats.effect.std.Queue
import xyz.kd5ujc.scarab.storage.StorageTestKit

/** A run whose stdout is a pipe nobody reads still ends, with its exit code (ADR 0028, amendment of
  * 2026-12-16): the stdout sink's write blocks for good, its writer is left on a daemon thread at
  * the deadline, and what it left unwritten is said on stderr. A real process is the only way to
  * see a process end, so each case runs one, under [[filled]]: once the child's stdout writer has
  * written its first byte, the pipe is filled and never read, so that the next line it takes is a
  * write that blocks, and `pipe full` is said on stderr. Each case then triggers the end and
  * measures from the trigger: the exit comes within the drain's deadline, the summary's bound, the
  * release of the sinks' reports and a margin, and the summary names stdout's write in flight.
  *
  * The node itself ends with 0 (`--seconds`). A stall exit and a fatal error are ended by
  * [[LogExitProbe]], through the node's own log, fatal path and exit codes: the node cannot be made
  * to stall or fault on demand here.
  *
  * This suite runs in a JVM of its own (`build.sbt`), whose class path is the tests', which the
  * children run with.
  */
class LogExitSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  override def munitIOTimeout: Duration = 3.minutes

  /** The deadline, the summary's bound, the reports' release, and a margin for the JVM's exit. */
  private val Bound = 5.seconds + 1.second + 1.second + 8.seconds

  /** What [[filled]] says on stderr once the pipe is full. */
  private val Full = "pipe full"

  /** Python that runs its arguments with a pipe as stdout; once the first byte comes through it,
    * fills the pipe until it takes no more, says [[Full]] on stderr, keeps the pipe's reading end
    * open and never reads it again, and exits as the command did. It fills the pipe through an end
    * of its own (`/proc/self/fd`), which it makes non-blocking: the child's end stays blocking.
    */
  private val filled =
    s"""|import os, subprocess, sys
        |r, w = os.pipe()
        |child = subprocess.Popen(sys.argv[1:], stdout=w)
        |filler = os.open(f"/proc/self/fd/{w}", os.O_WRONLY | os.O_NONBLOCK)
        |os.close(w)
        |os.read(r, 1)
        |for size in (65536, 4096, 1):
        |    try:
        |        while True:
        |            os.write(filler, b"x" * size)
        |    except BlockingIOError:
        |        pass
        |os.close(filler)
        |sys.stderr.write("$Full\\n")
        |sys.stderr.flush()
        |code = child.wait()
        |os.close(r)
        |sys.exit(code if code >= 0 else 128 - code)
        |""".stripMargin

  /** A JVM on the test class path running `main` with `args`. */
  private def jvm(main: String, args: List[String]): List[String] =
    val java = Path.of(System.getProperty("java.home"), "bin", "java").toString
    List(java, "-XX:+UnlockDiagnosticVMOptions", "-XX:-ReduceAllocationMerges") ++
      List("--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow") ++
      List("-cp", System.getProperty("java.class.path"), main) ++ args

  /** A child run under [[filled]], and its stderr line by line (none at its end). */
  private final case class Child(process: Process, stderr: Queue[IO, Option[String]]):
    /** The stderr lines until every one of `wanted` has accepted one: when each was read. */
    def until(wanted: List[String => Boolean]): IO[List[FiniteDuration]] =
      def go(seen: Map[Int, FiniteDuration]): IO[List[FiniteDuration]] =
        if seen.size == wanted.size then IO.pure(wanted.indices.toList.map(seen))
        else
          stderr.take.flatMap {
            case Some(line) =>
              IO.monotonic.flatMap(now =>
                go(
                  seen ++ wanted.zipWithIndex.collect {
                    case (found, i) if !seen.contains(i) && found(line) => i -> now
                  }
                )
              )
            case None => IO.raiseError(new IllegalStateException("stderr ended first"))
          }
      go(Map.empty)

    /** The rest of stderr, to its end. */
    def rest: IO[List[String]] =
      stderr.take.flatMap {
        case Some(line) => rest.map(line :: _)
        case None       => IO.pure(Nil)
      }

    def trigger: IO[Unit] = IO.blocking {
      process.getOutputStream.write('\n')
      process.getOutputStream.flush()
    }

    def exited: IO[Int] = IO.fromCompletableFuture(IO(process.onExit)).map(_.exitValue)

  /** `command` started under [[filled]]; at the end it is killed if it still runs, and its stderr's
    * reader, which then reaches the end, joined.
    */
  private def child(command: List[String]): Resource[IO, Child] =
    Resource
      .make(
        for
          process <- IO.blocking(
            new ProcessBuilder(("python3" :: "-c" :: filled :: command).asJava)
              .redirectOutput(ProcessBuilder.Redirect.DISCARD)
              .start()
          )
          lines <- Queue.unbounded[IO, Option[String]]
          reader <- IO
            .blocking(new BufferedReader(new InputStreamReader(process.getErrorStream, UTF_8)))
            .flatMap(in =>
              IO.blocking(Option(in.readLine()))
                .flatMap(line => lines.offer(line).as(line))
                .iterateWhile(_.isDefined)
            )
            .void
            .start
        yield (process, lines, reader)
      )((process, _, reader) =>
        // the JVM under the wrapper first: killing the wrapper alone would leave it, and its
        // stderr, open, and the reader with them
        IO.blocking {
          process.descendants().forEach(child => { child.destroyForcibly(); () })
          process.destroyForcibly().waitFor()
        } *> reader.joinWithNever
      )
      .map((process, lines, _) => Child(process, lines))

  private def event(name: String)(line: String): Boolean =
    line.startsWith(s"""{"event":"$name",""")

  /** The child's exit code, how long after its trigger it came, and the rest of its stderr: the
    * trigger is the time [[start]] gives, from when each of `wanted` was read on stderr, after
    * `trigger` runs.
    */
  private def run(
      command: List[String],
      wanted: List[String => Boolean],
      trigger: Child => IO[Unit],
      start: List[FiniteDuration] => IO[FiniteDuration]
  ): IO[(Int, FiniteDuration, List[String])] =
    child(command).use { c =>
      for
        read <- c.until(wanted)
        _ <- trigger(c)
        from <- start(read)
        code <- c.exited
        took <- IO.monotonic.map(_ - from)
        rest <- c.rest
      yield (code, took, rest)
    }

  /** A probe's end: once the pipe is full, a line on its stdin, timed from when it is sent. */
  private def probe(end: String): IO[(Int, FiniteDuration, List[String])] =
    run(
      jvm("xyz.kd5ujc.scarab.node.LogExitProbe", List(end)),
      List(_ == Full),
      _.trigger,
      _ => IO.monotonic
    )

  /** The summary of a probe's end: its two last lines (the end's own and `finished`) taken by
    * stdout after the pipe was full, the first in flight, the second queued.
    */
  private val probed =
    "scarab: the log closed with lines unwritten: its stdout sink 1 queued lines discarded, a line in flight unconfirmed"

  test(
    "a stall exit with stdout a pipe nobody reads ends with exit code 4, and says what was lost"
  ) {
    probe("stall").map { (code, took, rest) =>
      assertEquals(code, 4)
      assert(took < Bound, took)
      assert(rest.contains(probed), rest.mkString("\n"))
    }
  }

  test("a fatal error with stdout a pipe nobody reads ends with the fault's exit code, 7") {
    probe("fatal").map { (code, took, rest) =>
      assertEquals(code, 7)
      assert(took < Bound, took)
      assert(rest.contains(probed), rest.mkString("\n"))
    }
  }

  test(
    "the node, with stdout a pipe nobody reads, ends with exit code 0: the writer left blocked holds no thread the JVM waits for"
  ) {
    val seconds = 3
    StorageTestKit.tempDir.use { dir =>
      val follow = List(
        "follow",
        "--genesis-dir",
        "fixtures/eras/genesis",
        "--db",
        (dir / "db").toString,
        "--peer",
        "127.0.0.1:1",
        "--seconds",
        seconds.toString,
        "--log-stderr",
        "json",
        "--log-severity",
        "stderr:*=Debug"
      )
      // the run's countdown of `--seconds` starts once the `started` line is out: the end is timed
      // from there, and the pipe was full before it, so the `finished` line at least is a write in
      // flight at the closing
      run(
        jvm("xyz.kd5ujc.scarab.node.Main", follow),
        List(_ == Full, event("started")),
        _ => IO.unit,
        read => IO.pure(read.max)
      ).map { (code, took, rest) =>
        assertEquals(code, 0)
        assert(took < seconds.seconds + Bound, took)
        assert(
          rest.exists(
            _.matches(
              "scarab: the log closed with lines unwritten: its stdout sink (\\d+ queued lines discarded, )?a line in flight unconfirmed"
            )
          ),
          rest.mkString("\n")
        )
      }
    }
  }
