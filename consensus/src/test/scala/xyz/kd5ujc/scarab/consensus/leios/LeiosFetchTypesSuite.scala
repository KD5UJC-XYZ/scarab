// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.EbHash

/** The order of endorser-block hashes, a peer's offers of one point, and the sizes of the Leios
  * protocols, each as the reference has it.
  */
class LeiosFetchTypesSuite extends FunSuite:
  private def size(n: Long): BytesSize = BytesSize.wrap(n)

  test("endorser-block hashes order as the reference's PackedBytes 32") {
    // `Order.hs` (scripts/oracle/leios-stdgen) printed [GT, LT, LT, LT] for these four pairs with
    // the `cardano-crypto-class-2.6.0.0` unit of the Leios reference image on 2026-11-21. The pairs
    // separate the unsigned lexicographic order from the signed order and the word-reversed order.
    def h(bytes: Int*): EbHash = EbHash.fromBytes(Bytes(bytes.map(_.toByte).toVector))
    val a = h(0x80 +: Seq.fill(31)(0)*)
    val b = h(0x7f +: Seq.fill(31)(0xff)*)
    val c = h(Seq.fill(31)(0) :+ 0xff*)
    val d = h(Seq.fill(30)(0) ++ Seq(1, 0)*)
    val e = h(Seq.fill(8)(0) ++ Seq(0x80) ++ Seq.fill(23)(0)*)
    val f = h(Seq.fill(7)(0) ++ Seq(1) ++ Seq.fill(24)(0)*)
    val order = LeiosOrders.ebHashOrder
    assertEquals(
      Vector(order.compare(a, b), order.compare(c, d), order.compare(e, f), order.compare(b, a))
        .map(_.sign),
      Vector(1, -1, -1, -1)
    )
  }

  test("offers combine field by field, the newer size winning") {
    import OfferedHalves.*
    val (one, two) = (size(1), size(2))
    val cases = Vector(
      (Body(two), Body(one), Body(two)),
      (Body(two), Closure, BodyAndClosure(two)),
      (Body(two), BodyAndClosure(one), BodyAndClosure(two)),
      (Closure, Body(one), BodyAndClosure(one)),
      (Closure, Closure, Closure),
      (Closure, BodyAndClosure(one), BodyAndClosure(one)),
      (BodyAndClosure(two), Body(one), BodyAndClosure(two)),
      (BodyAndClosure(two), Closure, BodyAndClosure(two)),
      (BodyAndClosure(two), BodyAndClosure(one), BodyAndClosure(two))
    )
    cases.foreach((newer, older, both) => assertEquals(newer.combine(older), both))
    val bounds = Some(
      EbBounds(size(41), size(9), xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(42L))
    )
    assertEquals(PeerOffer(None, Closure).combine(PeerOffer(bounds, Closure)).ebBounds, bounds)
    assertEquals(PeerOffer(bounds, Closure).combine(PeerOffer(None, Closure)).ebBounds, bounds)
  }

  test("sizes are Word32s: their sums and differences wrap") {
    assertEquals(size(0xffffffffL) + size(2), size(1))
    assertEquals(size(1) - size(2), size(0xffffffffL))
    assertEquals(BytesSize.wrap(1L << 32), BytesSize.zero)
  }
