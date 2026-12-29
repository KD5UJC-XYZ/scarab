// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import io.circe.{Json, parser}
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** A network's configuration and genesis files of before Dijkstra, with the Dijkstra genesis that
  * the 12.0 build always reads (`v .: "DijkstraGenesisFile"`, cardano-node d9ee5c7a
  * `Configuration/POM.hs:692-698`), so that one directory serves a test under every build. The
  * builds before Dijkstra ignore the file.
  */
object DijkstraGenesisBeside:
  private val File = "dijkstra-genesis.json"

  /** Preview's Dijkstra genesis, as the node carries it, in `directory`. */
  def write(directory: Path): Unit =
    Using.resource(getClass.getResourceAsStream(s"networks/preview/$File"))(
      Files.copy(_, directory.resolve(File))
    )

  /** `configuration` naming that file. */
  def named(configuration: Json): Json =
    configuration.deepMerge(Json.obj("DijkstraGenesisFile" -> Json.fromString(File)))

  /** The files of `source` in `directory`, `configuration` naming the genesis written beside them.
    */
  def copy(source: Path, configuration: String, directory: Path): Path =
    Using.resource(Files.list(source))(
      _.iterator.asScala.foreach(f => Files.copy(f, directory.resolve(f.getFileName)))
    )
    write(directory)
    val text = Files.readString(source.resolve(configuration))
    val json = parser.parse(text).fold(e => throw new IllegalArgumentException(e.message), identity)
    Files.writeString(directory.resolve(configuration), named(json).noSpaces)
    directory
