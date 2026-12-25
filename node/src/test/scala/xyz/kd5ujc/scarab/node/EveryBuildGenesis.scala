// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.ledger.ConfigError
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** A genesis directory of a chain older than Dijkstra, started under every build: the 12.0 build
  * always reads a Dijkstra genesis, which such a directory lacks, so it is given the one of the
  * private Dijkstra devnet. The others do not read it.
  */
object EveryBuildGenesis:
  private val dijkstra = Path.of("fixtures/dijkstra-devnet-w49/genesis/dijkstra-genesis.json")

  def files(dir: Path)(name: String): Option[Array[Byte]] =
    val own = dir.resolve(name)
    if Files.exists(own) then Some(Files.readAllBytes(own))
    else Option.when(name == GenesisFiles.StandardDijkstra)(Files.readAllBytes(dijkstra))

  def setup(build: ReferenceBuild)(dir: Path): Either[ConfigError, NodeSetup] =
    NodeSetup.fromFiles(build)(files(dir))
