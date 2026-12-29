// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import io.circe.parser
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.ledger.{Block, Header, LeiosBlock}
import xyz.kd5ujc.scarab.node.NodeSetup
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** The signed payment and hard fork in the reference capture for the selected Leios build. */
private[mempool] object DijkstraRelayCapture extends munit.Assertions:
  private val (directory, captureRevision) = ReferenceBuild.Leios.pins.node match
    // W47 uses the W44 capture, whose ledger and Dijkstra transaction layout it shares.
    case "b9c1dbea7dd2affa4fe06403720c09ffcdcc2c13" =>
      (Path.of("fixtures/dijkstra-devnet"), "b004fe0c50913dcdaa827a98e68a43d0ccce152a")
    case "2d43d1c55d653dcdea665f638d24bc5a5349391a" =>
      (Path.of("fixtures/dijkstra-devnet-w49"), ReferenceBuild.Leios.pins.node)
    // W50 uses the W49 capture: no block or transaction encoder changed between their ledgers
    // (cardano-ledger 7e72138b to df9c5805), so its blocks and payment are W50's bytes too.
    case "abef1282d116c90edf22b16b859412eb19dc345d" =>
      (Path.of("fixtures/dijkstra-devnet-w49"), "2d43d1c55d653dcdea665f638d24bc5a5349391a")
    // W51 too: cardano-ledger df9c5805 to 8261c3ff changes what the decoders accept (definite-length
    // bytes and text only, #1871) and holds bytes as a ByteArray, but no encoder's output.
    case "644be6202a64dda12d2d622b90a712af0aeccc6d" =>
      (Path.of("fixtures/dijkstra-devnet-w49"), "2d43d1c55d653dcdea665f638d24bc5a5349391a")
    case other => fail(s"No Dijkstra relay capture for Leios node $other")

  private def readJson(name: String) =
    parser.parse(Files.readString(directory.resolve(name))).fold(e => fail(e.message), _.hcursor)

  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)

  private val manifest = readJson("manifest.json")
  assertEquals(manifest.get[String]("nodeRevision").toOption, Some(captureRevision))
  private val fork = manifest.downField("firstDijkstraBlock")
  private val payment = manifest.downField("transaction")
  val firstDijkstra = fork.get[Int]("blockNo").fold(e => fail(e.message), identity)
  val paymentBlock = payment.get[Int]("blockNo").fold(e => fail(e.message), identity)
  val recordedId = hex(payment.get[String]("id").fold(e => fail(e.message), identity))

  val dijkstraSetup: NodeSetup = NodeSetup
    .fromDirectory(ReferenceBuild.Leios)(directory.resolve("genesis"))
    .fold(e => fail(e.message), identity)

  val dijkstraChain: Vector[(Header, Bytes)] = Files
    .readAllLines(directory.resolve("blocks.tsv"))
    .asScala
    .iterator
    .drop(1)
    .filter(_.nonEmpty)
    .take(paymentBlock + 1)
    .zipWithIndex
    .map { (line, index) =>
      val raw = hex(line.split('\t')(4))
      val header = Block
        .decode(raw, dijkstraSetup.praos.geometry.byron.epochSlots)
        .fold(e => fail(e.message), _.header)
      assertEquals(header.blockNo, BigInt(index))
      header -> raw
    }
    .toVector

  // Both recorded chains start in Conway. The first pool snapshot in Dijkstra is for the
  // successor of the first recorded tip at or after the last slot before the configured fork.
  private val forkEpoch =
    readJson("genesis/config.json")
      .get[BigInt]("TestDijkstraHardForkAtEpoch")
      .fold(e => fail(e.message), identity)
  private val epochLength =
    readJson("genesis/shelley-genesis.json")
      .get[BigInt]("epochLength")
      .fold(e => fail(e.message), identity)
  val firstDijkstraPoolTip = dijkstraChain.indexWhere(_._1.slot + 1 >= forkEpoch * epochLength)
  assert(firstDijkstraPoolTip > 0 && firstDijkstraPoolTip <= firstDijkstra)

  def dijkstraTip(i: Int): BlockRef =
    val h = dijkstraChain(i)._1
    BlockRef(h.slot, h.hash, h.blockNo)

  assertEquals(dijkstraChain.indexWhere(_._1.era == Era.Dijkstra), firstDijkstra)
  assertEquals(
    dijkstraTip(firstDijkstra).hash,
    hex(fork.get[String]("headerHash").fold(e => fail(e.message), identity))
  )
  assertEquals(
    dijkstraTip(firstDijkstra).slot,
    fork.get[BigInt]("slot").fold(e => fail(e.message), identity)
  )
  assertEquals(
    dijkstraTip(paymentBlock).slot,
    payment.get[BigInt]("slot").fold(e => fail(e.message), identity)
  )

  val dijkstraSubmitted: Bytes = hex(
    readJson("transaction.json").get[String]("cborHex").fold(e => fail(e.message), identity)
  )
  val dijkstraTxId: Bytes =
    val block =
      LeiosBlock.decode(dijkstraChain(paymentBlock)._2).fold(e => fail(e.message), identity)
    assertEquals(block.transactionCount, 1, s"capture block $paymentBlock")
    val tx = block.transactions.headOption.getOrElse(
      fail(s"Unreadable payment in capture block $paymentBlock")
    )
    assertEquals(tx.id, recordedId)
    tx.id
