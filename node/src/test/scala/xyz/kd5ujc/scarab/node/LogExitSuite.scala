// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import java.io.{BufferedReader, InputStreamReader}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import cats.effect.std.Queue
import xyz.kd5ujc.scarab.storage.StorageTestKit

/** A run whose stdout is a pipe nobody reads still ends, with its exit code (ADR 0028, amendment of
  * 2026-12-16): the stdout sink's write blocks for good, its writer is left on a daemon thread at
  * the deadline, and what it left unwritten is said on stderr. A real process is the only way to
  * see a process end, so each case runs one, under [[filled]], and measures from its trigger: the
  * exit comes within the drain's deadline, the summary's bound, the release of the sinks' reports
  * and a margin, and the summary names stdout's write in flight.
  *
  * A stall exit and a fatal error are ended by [[LogExitProbe]], through the node's own log, fatal
  * path and exit codes: the node cannot be made to stall or fault on demand here. The probe's first
  * line is larger than its stdout pipe holds: once the line's first byte is read, the write is
  * under way and cannot finish, since nothing more is read, so it is blocked before the trigger.
  * The node itself ends with 0 (`--seconds`): once its first byte is read, its pipe is filled, and
  * the end is timed from its `started` line.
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

  /** A line that says [[Full]]: one write, so whole, but maybe inside a line of the child's that
    * came in more than one write.
    */
  private def full(line: String): Boolean = line.endsWith(Full)

  /** The child's stream that [[filled]] makes a pipe nobody reads: its stdout, filled once its
    * first byte comes through; its stdout, a pipe of [[Page]] bytes of which only the first byte is
    * read, never filled; or its stderr, filled before it starts.
    */
  private enum Filled(val name: String):
    case Stdout extends Filled("stdout")
    case Held extends Filled("held")
    case Stderr extends Filled("stderr")

  /** The capacity of a [[Filled.Held]] pipe: one page, the least a pipe holds. */
  private val Page = 4096

  /** Python that runs its arguments with a pipe as the stream its first argument names, keeps its
    * reading end open and never reads it but as said here, and exits as the command did. stdout is
    * filled until it takes no more once the first byte comes through it, then [[Full]] is said on
    * stderr; held, stdout holds [[Page]] bytes, and [[Full]] is said once its first byte is read;
    * stderr is filled before the command starts. The pipe is filled through an end of its own
    * (`/proc/self/fd`), which is made non-blocking: the child's end stays blocking. While it waits
    * for stdout's first byte, the child's is the only writing end, so a child that ends without
    * writing ends the wait, and the wrapper exits as it did, with nothing said.
    */
  private val filled =
    s"""|import fcntl, os, subprocess, sys
        |def fill(f):
        |    for size in (65536, 4096, 1):
        |        try:
        |            while True:
        |                os.write(f, b"x" * size)
        |        except BlockingIOError:
        |            pass
        |    os.close(f)
        |r, w = os.pipe()
        |if sys.argv[1] == "${Filled.Stderr.name}":
        |    fill(os.open(f"/proc/self/fd/{w}", os.O_WRONLY | os.O_NONBLOCK))
        |    child = subprocess.Popen(sys.argv[2:], stderr=w)
        |    os.close(w)
        |else:
        |    if sys.argv[1] == "${Filled.Held.name}":
        |        if fcntl.fcntl(w, fcntl.F_SETPIPE_SZ, $Page) != $Page:
        |            sys.exit("the pipe holds more than $Page bytes")
        |    child = subprocess.Popen(sys.argv[2:], stdout=w)
        |    os.close(w)
        |    if os.read(r, 1):
        |        if sys.argv[1] == "${Filled.Stdout.name}":
        |            fill(os.open(f"/proc/self/fd/{r}", os.O_WRONLY | os.O_NONBLOCK))
        |        sys.stderr.write("$Full\\n")
        |        sys.stderr.flush()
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

  /** A child that ended before it said every line a test waited for: its exit code, and the lines
    * it said.
    */
  private final case class Ended(code: Int, said: List[String])
      extends Exception(
        s"the child ended first, with exit code $code, having said: ${said.mkString("\n")}"
      )

  /** A child run under [[filled]], and the lines of its stream that is not filled (none at its
    * end).
    */
  private final case class Child(process: Process, lines: Queue[IO, Option[String]]):
    /** The lines until every one of `wanted` has accepted one: when each was read. A child that
      * ends first fails it, with [[Ended]].
      */
    def until(wanted: List[String => Boolean]): IO[List[FiniteDuration]] =
      def go(seen: Map[Int, FiniteDuration], said: List[String]): IO[List[FiniteDuration]] =
        if seen.size == wanted.size then IO.pure(wanted.indices.toList.map(seen))
        else
          lines.take.flatMap {
            case Some(line) =>
              IO.monotonic.flatMap(now =>
                go(
                  seen ++ wanted.zipWithIndex.collect {
                    case (found, i) if !seen.contains(i) && found(line) => i -> now
                  },
                  line :: said
                )
              )
            case None => exited.flatMap(code => IO.raiseError(Ended(code, said.reverse)))
          }
      go(Map.empty, Nil)

    /** The rest of the lines, to their end. */
    def rest: IO[List[String]] =
      lines.take.flatMap {
        case Some(line) => rest.map(line :: _)
        case None       => IO.pure(Nil)
      }

    def trigger: IO[Unit] = IO.blocking {
      process.getOutputStream.write('\n')
      process.getOutputStream.flush()
    }

    def exited: IO[Int] = IO.fromCompletableFuture(IO(process.onExit)).map(_.exitValue)

  /** `command` started under [[filled]] with its `stream` filled; at the end it is killed if it
    * still runs, and the reader of its other stream, which then reaches the end, joined.
    */
  private def child(stream: Filled, command: List[String]): Resource[IO, Child] =
    Resource
      .make(
        for
          process <- IO.blocking {
            val wrapper =
              new ProcessBuilder(("python3" :: "-c" :: filled :: stream.name :: command).asJava)
            stream match
              case Filled.Stdout | Filled.Held =>
                wrapper.redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
              case Filled.Stderr => wrapper.redirectError(ProcessBuilder.Redirect.DISCARD).start()
          }
          lines <- Queue.unbounded[IO, Option[String]]
          other = stream match
            case Filled.Stdout | Filled.Held => process.getErrorStream
            case Filled.Stderr               => process.getInputStream
          reader <- IO
            .blocking(new BufferedReader(new InputStreamReader(other, UTF_8)))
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

  test(
    "the harness: a child that ends before its stdout's first byte ends the wait, with its exit code and what it said"
  ) {
    List(Filled.Held, Filled.Stdout).traverse { stream =>
      child(stream, List("sh", "-c", "echo said before it ended >&2; exit 3"))
        .use(_.until(List(full)).attempt)
        .map(ended => assertEquals(ended, Left(Ended(3, List("said before it ended"))), stream))
    }
  }

  test(
    "with stdout and stderr one pipe, as `2>&1` makes them, lines larger than a pipe writes whole come out whole: the two writers take turns"
  ) {
    Resource
      .make(
        IO.blocking(
          new ProcessBuilder(jvm("xyz.kd5ujc.scarab.node.LogExitProbe", List("merged")).asJava)
            .redirectErrorStream(true)
            .start()
        )
      )(process => IO.blocking { process.destroyForcibly().waitFor(); () })
      .use { process =>
        for
          lines <- IO.blocking(
            new BufferedReader(new InputStreamReader(process.getInputStream, UTF_8))
              .lines()
              .iterator()
              .asScala
              .toList
          )
          code <- IO.fromCompletableFuture(IO(process.onExit)).map(_.exitValue)
        yield
          assertEquals(code, 0)
          val parsed = lines.map(line => io.circe.parser.parse(line).leftMap(_ => line))
          // a line of one writer broken by the other's is no JSON; said by its length and start
          assertEquals(
            parsed.collect { case Left(line) => (line.length, line.take(80)) },
            Nil,
            "lines broken into each other"
          )
          val addresses = parsed.collect { case Right(json) =>
            json.hcursor.get[String]("address").toOption
          }.flatten
          assertEquals(
            addresses.map(a => (a.headOption, a.length, a.distinct.length)).sorted,
            LogExitProbe.Merged
              .flatMap(letter => List.fill(2)((Some(letter), LogExitProbe.Large, 1)))
              .sorted
          )
      }
  }

  private def event(name: String)(line: String): Boolean =
    line.startsWith(s"""{"event":"$name",""")

  /** The child's exit code, how long after its trigger it came, and the rest of its stderr: the
    * trigger is the time `start` gives, from when each of `wanted` was read on stderr, read before
    * `trigger` runs.
    */
  private def run(
      command: List[String],
      wanted: List[String => Boolean],
      trigger: Child => IO[Unit],
      start: List[FiniteDuration] => IO[FiniteDuration],
      stream: Filled = Filled.Stdout
  ): IO[(Int, FiniteDuration, List[String])] =
    child(stream, command).use { c =>
      for
        read <- c.until(wanted)
        from <- start(read)
        _ <- trigger(c)
        code <- c.exited
        took <- IO.monotonic.map(_ - from)
        rest <- c.rest
      yield (code, took, rest)
    }

  /** A probe's end: once its first line's first byte is read, a line on its stdin, timed from just
    * before it is sent.
    */
  private def probe(end: String): IO[(Int, FiniteDuration, List[String])] =
    assert(LogExitProbe.First > Page + 1, "the probe's first line fits its pipe")
    run(
      jvm("xyz.kd5ujc.scarab.node.LogExitProbe", List(end)),
      List(full),
      _.trigger,
      _ => IO.monotonic,
      Filled.Held
    )

  /** The summary of a probe's end: its first line in flight, blocked before the trigger, and its
    * two last lines (the end's own and `finished`) queued behind it.
    */
  private val probed =
    "scarab: the log closed with lines unwritten: its stdout sink 2 queued lines discarded, a line in flight unconfirmed"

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
      // from there, whether the pipe was full before it or after; it is full before the end, so the
      // `finished` line at least is a write in flight at the closing
      run(
        jvm("xyz.kd5ujc.scarab.node.Main", follow),
        List(full, event("started")),
        _ => IO.unit,
        read => IO.fromOption(read.lift(1))(new IllegalStateException("no started line"))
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

  test(
    "a start that fails with stderr a pipe nobody reads still ends, with exit code 1: its line on stderr is waited for only for a bound"
  ) {
    StorageTestKit.tempDir.use { dir =>
      val follow = List(
        "follow",
        "--genesis-dir",
        (dir / "no-genesis").toString,
        "--db",
        (dir / "db").toString,
        "--peer",
        "127.0.0.1:1",
        "--log-stderr",
        "json"
      )
      // the failure's line on stdout comes just before its line on stderr, which blocks, as the
      // stderr sink's write of the same line does
      run(
        jvm("xyz.kd5ujc.scarab.node.Main", follow),
        List(event("error")),
        _ => IO.unit,
        read => IO.pure(read.max),
        Filled.Stderr
      ).map { (code, took, rest) =>
        assertEquals(code, 1)
        assert(took < 1.second + Bound, took)
        assert(rest.forall(_.startsWith("{")), rest.mkString("\n"))
      }
    }
  }
