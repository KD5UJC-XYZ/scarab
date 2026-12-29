// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.node.RecordedLeiosSetup
import java.nio.file.{Files as JFiles, Path as JPath}
import munit.Assertions.fail
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.ledger.Block
import xyz.kd5ujc.scarab.node.NodeSetup
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.storage.haskell.state.ReferenceLayout

/** Snapshots and blocks from one W49 reference devnet, straddling its hard fork. */
object LeiosStateFixture:
  private val fixture = JPath.of("fixtures/leios/state-w49")

  /** The setup of the devnet the state is of, under the Leios build. */
  val setup: NodeSetup =
    RecordedLeiosSetup
      .fromDirectory(JPath.of("fixtures/dijkstra-devnet-w49/genesis"))
      .fold(e => fail(e.message), identity)

  val layout: ReferenceLayout =
    ReferenceLayout.of(ReferenceBuild.Leios)

  def read(state: String, name: String): Bytes =
    Bytes.wrap(JFiles.readAllBytes(fixture.resolve(s"$state/$name")))

  /** A block of `fixtures/dijkstra-devnet-w49` and its point. */
  final case class Stored(raw: Bytes, point: BlockRef)

  /** The Dijkstra blocks of `fixtures/dijkstra-devnet-w49/blocks.tsv` (`[8, block]`), in chain
    * order.
    */
  val dijkstraBlocks: Vector[Stored] =
    JFiles
      .readAllLines(JPath.of("fixtures/dijkstra-devnet-w49/blocks.tsv"))
      .toArray(Array.empty[String])
      .toVector
      .drop(1)
      .map(_.split('\t'))
      .collect { case row if row(0) == "8" => row(4) }
      .map { hex =>
        val raw = Bytes.fromHex(hex).fold(e => fail(e.message), identity)
        val h = Block
          .decode(raw, setup.geometry.byron.epochSlots)
          .fold(e => fail(e.message), identity)
          .header
        Stored(raw, BlockRef(h.slot, h.hash, h.blockNo, h.isBoundary))
      }

  val first: Stored = dijkstraBlocks.headOption.getOrElse(fail("no Dijkstra block"))

  def files(name: String): Vector[(String, Bytes)] =
    Vector("state", "tables", "meta").map(file => file -> read(name, file))

  val firstFiles: Vector[(String, Bytes)] = files("dijkstra-207")
