// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.syntax.all.*
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import io.circe.Json
import io.circe.parser.parse
import java.nio.file.{Files, Path}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.storage.StorageTestKit

/** The node's start refuses a JVM known to lack the JIT workaround of #1521, unless
  * `--jit-workaround optional` is given, and warns of one that does not say, once: real nodes, each
  * a JVM of its own whose options are the case. They leave the workaround out on purpose, which
  * `scripts/check_jit_workaround.py` records; they apply no block. Like [[LogExitSuite]] this suite
  * runs in a JVM of its own (`build.sbt`), for its class path.
  */
class JitWorkaroundStartSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  override def munitIOTimeout: Duration = 3.minutes

  /** How long a node may take to its end; it is then killed. */
  private val Limit = 45.seconds

  private val Unlock = "-XX:+UnlockDiagnosticVMOptions"
  private val Off = "-XX:-ReduceAllocationMerges"
  private val On = "-XX:+ReduceAllocationMerges"

  private val Optional = List("--jit-workaround", "optional")

  /** Key files that are not there, which the node refuses as well, but later. */
  private val NoKeys = List("--forge", "--vrf-skey", "no-vrf", "--kes-skey", "no-kes") ++
    List("--opcert", "no-opcert")

  /** The modules of a runtime that has all the node needs but `jdk.management`, of which the class
    * that is asked about the option is.
    */
  private val Modules = "java.se,jdk.unsupported,jdk.crypto.ec"

  /** The variables a JVM takes options from. */
  private val Inherited = List("_JAVA_OPTIONS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS")

  /** What became of a node's start. */
  private enum Start:
    /** It started and ended well; its warnings said this of the option. */
    case Ran(warnings: List[String])

    /** It ended with this status before it opened its log file or a database, and named the options
      * on stderr.
      */
    case Refused(status: Int)

  /** The start of a node with `flags` in a JVM of `options`, with `variable` as `_JAVA_OPTIONS`. */
  private def start(
      options: List[String],
      variable: Option[String],
      flags: List[String]
  ): IO[Start] =
    StorageTestKit.tempDir.use { dir =>
      val command =
        List(Path.of(System.getProperty("java.home"), "bin", "java").toString) ++ options ++
          List("--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow") ++
          List("-cp", System.getProperty("java.class.path"), "xyz.kd5ujc.scarab.node.Main") ++
          List("follow", "--genesis-dir", "fixtures/eras/genesis", "--db", (dir / "db").toString) ++
          List("--peer", "127.0.0.1:1", "--seconds", "1", "--query-listen", "off") ++
          List("--log-file", (dir / "log" / "node.log").toString) ++
          flags
      val (out, err) = (Path.of((dir / "stdout").toString), Path.of((dir / "stderr").toString))
      Resource
        .make(IO.blocking {
          val builder =
            new ProcessBuilder(command.asJava).redirectOutput(out.toFile).redirectError(err.toFile)
          Inherited.foreach(builder.environment.remove)
          variable.foreach(builder.environment.put("_JAVA_OPTIONS", _))
          builder.start()
        })(process => IO.blocking { process.destroyForcibly().waitFor(); () })
        .use(process =>
          IO.fromCompletableFuture(IO(process.onExit))
            .map(_.exitValue.some)
            .timeoutTo(Limit, IO.none)
        )
        .product(IO.blocking((Files.readString(out), Files.readString(err))))
        .flatMap { case (code, (said, errors)) =>
          val events = said.linesIterator.toList.flatMap(parse(_).toOption)
          def named(name: String): List[Json] =
            events.filter(_.hcursor.get[String]("event").contains(name))
          val output = s"(no exit code: it was killed after $Limit)\nstdout: $said\nstderr: $errors"
          val warnings = named("jitWorkaroundMissing")
            .traverse(_.hcursor.get[String]("reduceAllocationMerges"))
          (code, named("started").size) match
            case (Some(0), 1) => warnings.liftTo[IO].map(Start.Ran(_))
            case (Some(status), 0)
                if status != 0 && errors.contains(JitWorkaround.Options.mkString(" ")) =>
              List("db", "log").traverse_(made =>
                IO.blocking(assert(!Files.exists(Path.of((dir / made).toString)), output))
              ) *>
                IO(assertEquals(warnings, Right(Nil), output)).as(Start.Refused(status))
            case _ => IO(fail(output))
        }
    }

  test("the node starts only on a JVM that has the workaround or cannot say, unless told to") {
    StorageTestKit.tempDir.use { dir =>
      val file = Path.of((dir / "options").toString)
      IO.blocking(Files.writeString(file, s"$Unlock $Off\n")) *>
        List[(String, List[String], Option[String], List[String], Start)](
          ("no options", Nil, None, Nil, Start.Refused(1)),
          ("no options, and no key file either", Nil, None, NoKeys, Start.Refused(1)),
          ("no options, told to start", Nil, None, Optional, Start.Ran(List("locked"))),
          ("the workaround", List(Unlock, Off), None, Nil, Start.Ran(Nil)),
          ("the workaround from an argument file", List(s"@$file"), None, Nil, Start.Ran(Nil)),
          ("on again by a later argument", List(Unlock, Off, On), None, Nil, Start.Refused(1)),
          ("on again, told to start", List(Unlock, Off, On), None, Optional, Start.Ran(List("on"))),
          (
            "a runtime without jdk.management",
            List(Unlock, Off, "--limit-modules", Modules),
            None,
            Nil,
            Start.Ran(List("notReported"))
          ),
          ("on again by _JAVA_OPTIONS", List(Unlock, Off), Some(On), Nil, Start.Refused(1))
        ).parTraverseN(3)((name, options, variable, flags, expected) =>
          start(options, variable, flags).map(seen => assertEquals(seen, expected, name))
        ).void
    }
  }
