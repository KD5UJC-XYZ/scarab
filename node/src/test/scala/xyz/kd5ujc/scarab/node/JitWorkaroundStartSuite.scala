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

/** The node's start warns of a JVM without the JIT workaround of #1521, once, and goes on: real
  * nodes, each a JVM of its own whose options are the case. They leave the workaround out on
  * purpose, which `scripts/check_jit_workaround.py` records; they apply no block. Like
  * [[LogExitSuite]] this suite runs in a JVM of its own (`build.sbt`), for its class path.
  */
class JitWorkaroundStartSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  override def munitIOTimeout: Duration = 3.minutes

  /** How long a node may take to its end; it is then killed. */
  private val Limit = 45.seconds

  private val Unlock = "-XX:+UnlockDiagnosticVMOptions"
  private val Off = "-XX:-ReduceAllocationMerges"
  private val On = "-XX:+ReduceAllocationMerges"

  /** The modules of a runtime that has all the node needs but `jdk.management`, of which the class
    * that is asked about the option is.
    */
  private val Modules = "java.se,jdk.unsupported,jdk.crypto.ec"

  /** The variables a JVM takes options from. */
  private val Inherited = List("_JAVA_OPTIONS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS")

  /** What the node's warnings say of the option, in a run that started and ended well, with
    * `variable` as `_JAVA_OPTIONS`.
    */
  private def warned(options: List[String], variable: Option[String]): IO[List[String]] =
    StorageTestKit.tempDir.use { dir =>
      val command =
        List(Path.of(System.getProperty("java.home"), "bin", "java").toString) ++ options ++
          List("--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow") ++
          List("-cp", System.getProperty("java.class.path"), "xyz.kd5ujc.scarab.node.Main") ++
          List("follow", "--genesis-dir", "fixtures/eras/genesis", "--db", (dir / "db").toString) ++
          List("--peer", "127.0.0.1:1", "--seconds", "1", "--query-listen", "off")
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
          assertEquals(
            (code, named("started").size),
            (Some(0), 1),
            s"(no exit code: it was killed after $Limit)\nstdout: $said\nstderr: $errors"
          )
          named("jitWorkaroundMissing")
            .traverse(_.hcursor.get[String]("reduceAllocationMerges"))
            .liftTo[IO]
        }
    }

  test("the node warns at its start unless the JVM has the workaround, whatever set its options") {
    StorageTestKit.tempDir.use { dir =>
      val file = Path.of((dir / "options").toString)
      IO.blocking(Files.writeString(file, s"$Unlock $Off\n")) *>
        List[(String, List[String], Option[String], List[String])](
          ("no options", Nil, None, List("notReported")),
          ("the workaround", List(Unlock, Off), None, Nil),
          ("the workaround from an argument file", List(s"@$file"), None, Nil),
          ("on again by a later argument", List(Unlock, Off, On), None, List("on")),
          (
            "a runtime without jdk.management",
            List(Unlock, Off, "--limit-modules", Modules),
            None,
            List("notReported")
          ),
          ("on again by _JAVA_OPTIONS", List(Unlock, Off), Some(On), List("on"))
        ).parTraverseN(3)((name, options, variable, expected) =>
          warned(options, variable).map(seen => assertEquals(seen, expected, name))
        ).void
    }
  }
