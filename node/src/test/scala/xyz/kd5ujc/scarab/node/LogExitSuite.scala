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
  * see a process end, so each case runs one: the pipe is filled before the JVM starts, so its first
  * write to stdout blocks. Each case waits for a line on the child's stderr, then for the trigger
  * of the end, and measures from the trigger: the exit comes within the drain's deadline, the
  * summary's bound, the release of the sinks' reports and a margin.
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

  /** Python that fills a pipe until it takes no more, then runs its arguments with that pipe as
    * stdout, keeps its reading end open and never reads it, and exits as the command did.
    */
  private val filled =
    """|import fcntl, os, subprocess, sys
       |r, w = os.pipe()
       |flags = fcntl.fcntl(w, fcntl.F_GETFL)
       |fcntl.fcntl(w, fcntl.F_SETFL, flags | os.O_NONBLOCK)
       |for size in (65536, 4096, 1):
       |    try:
       |        while True:
       |            os.write(w, b"x" * size)
       |    except BlockingIOError:
       |        pass
       |fcntl.fcntl(w, fcntl.F_SETFL, flags)
       |child = subprocess.Popen(sys.argv[1:], stdout=w)
       |os.close(w)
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
    /** The stderr lines until one that `found` accepts, which is returned. */
    def until(found: String => Boolean): IO[String] =
      stderr.take.flatMap {
        case Some(line) if found(line) => IO.pure(line)
        case Some(_)                   => until(found)
        case None => IO.raiseError(new IllegalStateException("stderr ended first"))
      }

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

  /** The summary on stderr that names what the stdout sink left. */
  private def summary(lines: List[String]): Option[String] =
    lines.find(_.startsWith("scarab: the log closed with lines unwritten: its stdout sink "))

  /** `command` 's child: its first line on stderr, then `trigger`, which ends the run or waits for
    * its end, then the exit: its code, how long after the trigger it came, and the rest of stderr.
    */
  private def run(
      command: List[String],
      trigger: Child => IO[Unit]
  ): IO[(Int, FiniteDuration, List[String])] =
    child(command).use { c =>
      for
        // a line is on its way: on stderr, and to stdout, whose write blocks on the full pipe
        _ <- c.until(_.startsWith("{"))
        _ <- trigger(c)
        start <- IO.monotonic
        code <- c.exited
        took <- IO.monotonic.map(_ - start)
        rest <- c.rest
      yield (code, took, rest)
    }

  private def event(name: String)(line: String): Boolean =
    line.startsWith(s"""{"event":"$name",""")

  test(
    "a stall exit with stdout a pipe nobody reads ends with exit code 4, and says what was lost"
  ) {
    run(
      jvm("xyz.kd5ujc.scarab.node.LogExitProbe", List("stall")),
      _.trigger
    ).map { (code, took, rest) =>
      assertEquals(code, Main.StallExitCode.code)
      assert(took < Bound, took)
      assert(summary(rest).isDefined, rest.mkString("\n"))
    }
  }

  test("a fatal error with stdout a pipe nobody reads ends with the fault's exit code") {
    run(
      jvm("xyz.kd5ujc.scarab.node.LogExitProbe", List("fatal")),
      _.trigger
    ).map { (code, took, rest) =>
      assertEquals(code, Main.FaultExitCode(Fatal.Defect(new IllegalStateException)).code)
      assert(took < Bound, took)
      assert(summary(rest).isDefined, rest.mkString("\n"))
    }
  }

  test(
    "the node, with stdout a pipe nobody reads, ends with exit code 0: the writer left blocked holds no thread the JVM waits for"
  ) {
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
        "3",
        "--log-stderr",
        "json",
        "--log-severity",
        "stderr:*=Debug"
      )
      // the run ends at the `--seconds` limit, which its `finished` line shows
      run(jvm("xyz.kd5ujc.scarab.node.Main", follow), _.until(event("finished")).void).map {
        (code, took, rest) =>
          assertEquals(code, 0)
          assert(took < Bound, took)
          assert(summary(rest).isDefined, rest.mkString("\n"))
      }
    }
  }
