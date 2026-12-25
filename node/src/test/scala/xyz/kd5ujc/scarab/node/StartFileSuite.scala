// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicReference
import munit.FunSuite
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The files a node starts from are each read once, so that the bytes decoded are the bytes whose
  * hash was checked (#1845).
  */
class StartFileSuite extends FunSuite:
  /** A directory whose files are replaced once they were read: the first read of a name gives the
    * file, each later one bytes that decode as no start file. `reads` counts the reads by name.
    */
  private final class Replaced(dir: Path):
    private val counts = AtomicReference(Map.empty[String, Int])
    def reads: Map[String, Int] = counts.get
    def apply(name: String): Option[Array[Byte]] =
      val before = counts.getAndUpdate(m => m.updated(name, m.getOrElse(name, 0) + 1))
      Option.when(Files.exists(dir.resolve(name)))(
        if before.contains(name) then "replaced".getBytes(UTF_8)
        else Files.readAllBytes(dir.resolve(name))
      )

  // each configuration lists its files' hashes: Preview's its checkpoints, the Leios testnet's its
  // Dijkstra genesis
  List(
    (ReferenceBuild.Default, "fixtures/preview/genesis"),
    (ReferenceBuild.Leios, "fixtures/leios/testnet-w49/config")
  ).foreach { (build, directory) =>
    test(s"a start file replaced after it was read does not reach the start: $directory") {
      val dir = Path.of(directory)
      val config = NodeSetup.readConfig(build)(dir.resolve("config.json")).toOption.get
      val files = Replaced(dir)
      val setup =
        NodeSetup.assemble(build)(config, files.apply).fold(e => fail(e.message), identity)
      assertEquals(files.reads, config.files.all.map(_ -> 1).toMap)
      val unchanged = NodeSetup
        .assemble(build)(config, name => Some(Files.readAllBytes(dir.resolve(name))))
        .fold(e => fail(e.message), identity)
      assertEquals(setup.identity, unchanged.identity)
      assertEquals(setup.ledgerConfig, unchanged.ledgerConfig)
      assertEquals(setup.praos.checkpoints, unchanged.praos.checkpoints)
    }
  }
