// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import java.nio.file.{Files, Path}
import munit.Assertions.fail
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.{Header, LeiosBlock, LeiosHeader, VrfCert}
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTx
import xyz.kd5ujc.scarab.node.mempool.DijkstraRead
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** A Dijkstra transaction and blocks of it with an output whose assets pass the compact form's
  * bound, `44 * assets + 28 * policies <= 65535`: 12.0 lifts the bound from decoder version 12
  * (`Mary/Value.hs:397-409`, cardano-ledger 48bf9494), the Leios build keeps it, so only a reader
  * of the 12.0 build takes such a block.
  */
object OversizedOutput:
  /** The assets of one policy that pass the bound by the fewest. */
  val Assets: Int = 1489

  private val build = ReferenceBuild.Release12_0
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.message), identity)
  private def filled(n: Int, b: Int): Bytes = Bytes(Vector.fill(n)(b.toByte))

  /** The first transaction of the testnet's block 64,853, in the mempool's form. */
  private lazy val recorded: Bytes =
    val raw = Files
      .readAllLines(Path.of("fixtures/leios/testnet/blocks-rc-2026w44.tsv"))
      .asScala
      .map(_.split('\t'))
      .collectFirst { case r if r(0) == "announcing-with-txs" => hex(r(5)) }
      .getOrElse(fail("no recorded block"))
    LeiosBlock
      .decode(raw, ReferenceBuild.Leios)
      .fold(e => fail(e.message), _.transactions.headOption)
      .fold(fail("no transaction"))(DijkstraTx.forBlockInclusion)

  /** `[body, witnesses, auxiliary data]`, the mempool form, of the recorded transaction, its
    * outputs one that holds `assets` assets of one policy.
    */
  def submitted(assets: Int): Bytes =
    def decoded(raw: Bytes): Node = Cbor.decode(raw).fold(e => fail(e.toString), identity)
    val quantities = hex((0 until assets).map(i => f"42$i%04x01").mkString)
    val output = hex("82581d61" + "11" * 28 + "821a004c4b40a1581c" + "22" * 28) ++
      hex(f"b9$assets%04x") ++ quantities
    decoded(recorded).value match
      case Value.Arr(Vector(body, rest*)) =>
        val fields = body.value match
          case Value.Map(kvs) if kvs.size < 24 =>
            kvs.map { (k, v) =>
              val value = if k.value == Value.UInt(1) then hex("81") ++ output else v.original
              k.original ++ value
            }
          case other => fail(s"not a short map: $other")
        val head = hex(f"${0xa0 + fields.size}%02x")
        (fields ++ rest.take(2).map(_.original)).foldLeft(hex("83") ++ head)(_ ++ _)
      case other => fail(s"not a transaction: $other")

  /** The body of a block of that transaction alone, as the forger assembles it. */
  lazy val body: BlockBuilder.Assembly =
    val tx = DijkstraRead.submitted(submitted(Assets), build).fold(e => fail(e.toString), _.tx)
    BlockBuilder.Assembly.dijkstra(Vector(tx), None)

  final case class Made(header: Header.Shelley, raw: Bytes)

  /** A block of `body` at `blockNo` in `slot` on `prev`, its keys, proofs and signatures filler:
    * for readers and block rules that check none of them.
    */
  def block(
      blockNo: BigInt,
      slot: BigInt,
      prev: Option[Bytes],
      body: BlockBuilder.Assembly = body
  ): Made =
    val signable = body.headerBody(
      blockNo,
      slot,
      prev,
      filled(32, 1),
      filled(32, 2),
      VrfCert(filled(64, 3), filled(80, 4)),
      Header.OpCert(filled(32, 5), BigInt(0), BigInt(0), filled(64, 6)),
      (BigInt(12), BigInt(0))
    )
    val header = LeiosHeader
      .decode(LeiosHeader.signed(signable, filled(448, 7)))
      .fold(e => fail(e.message), _.dijkstraView)
    Made(header, body.block(signable, filled(448, 7)))
