// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.mempack

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.{Bytes, CollidingBytes}
import xyz.kd5ujc.scarab.ledger.{Datum, Value}
import xyz.kd5ujc.scarab.ledger.state.{Allegra, Conway, Dijkstra, Mary}
import xyz.kd5ujc.scarab.protocol.StateLayout

import MemPack.{Failure, Feature, MultiAssetFault, Quantity}

/** The packed form of an output's assets that cardano-node 12.0 writes in a snapshot's `tables`
  * (`eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:800-925`, cardano-ledger 48bf9494), against
  * the value of ouroboros-consensus' golden files, a writer spelt out from the format's
  * description, and bytes the reference does not write.
  */
class PackedMultiAssetSuite extends ScalaCheckSuite:
  private type Assets = Map[Bytes, Map[Bytes, BigInt]]

  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)
  private def right[A](r: MemPack.Result[A]): A = r.fold(e => fail(e.toString), identity)
  private def text(s: String): Bytes = Bytes.fromArray(s.getBytes("UTF-8"))
  private def policy(first: Int): Bytes = Bytes.fromArray(Array.fill(28)(first.toByte))

  // the enterprise address of a key hash, on the test network
  private val address = hex("60" + "11" * 28)
  private def parts(value: Value): TxOutParts = TxOutParts(address, value, Datum.NoDatum, None)

  /** `Length n`, a `VarLen`, for the counts these tests reach (below 2^14). */
  private def length(n: Int): String =
    if n < 0x80 then f"$n%02x" else f"${(n >>> 7) | 0x80}%02x${n & 0x7f}%02x"

  /** The representation spelt out from the format, over text: ids and names of one case sort in hex
    * as their bytes do, a prefix first.
    */
  private def spelt(assets: Assets): String =
    length(assets.size) + assets.toVector
      .map((p, names) => p.hex -> names.toVector.map((n, q) => n.hex -> q).sortBy(_._1).reverse)
      .sortBy(_._1)
      .reverse
      .map { (p, names) =>
        p + length(names.size) + names.map { (name, q) =>
          val (code, bytes) =
            if q < (BigInt(1) << 8) then (0, 1)
            else if q < (BigInt(1) << 16) then (1, 2)
            else if q < (BigInt(1) << 32) then (2, 4)
            else (3, 8)
          val quantity = (0 until bytes).map(i => f"${((q >> (8 * i)) & 0xff).toInt}%02x").mkString
          f"${name.length / 2 * 4 + code}%02x" + quantity + name
        }.mkString
      }
      .mkString

  // the first and last quantity of each width, and any other
  private val genQuantity: Gen[BigInt] =
    val edges = Vector(0, 8, 16, 32).map(BigInt(1) << _) ++
      Vector(0, 8, 16, 32, 63, 64).map(b => (BigInt(1) << b) - 1) :+ (BigInt(1) << 63)
    Gen.oneOf(
      Gen.oneOf(edges),
      Gen.choose(0, 63).flatMap(b => Gen.choose(0L, Long.MaxValue).map(l => (BigInt(l) >> b) + 1))
    )

  private def genBytes(n: Int): Gen[Bytes] =
    Gen.listOfN(n, Gen.choose(0, 255)).map(l => Bytes.fromArray(l.map(_.toByte).toArray))

  // few first bytes, so that prefixes and equal names under several policies occur
  private val genName: Gen[Bytes] =
    Gen.oneOf(
      Gen.choose(0, 32).flatMap(genBytes),
      Gen.choose(0, 32).map(n => Bytes.fromArray(Array.fill(n)(0x61.toByte)))
    )

  private def genAssets(policies: Gen[Int], names: Gen[Int]): Gen[Assets] =
    policies.flatMap(p =>
      Gen
        .listOfN(
          p,
          Gen.zip(
            genBytes(28),
            names.flatMap(n => Gen.listOfN(n, Gen.zip(genName, genQuantity)).map(_.toMap))
          )
        )
        .map(_.toMap)
    )

  // zero quantities and policies without assets among them, which the form holds as any other
  private val small = genAssets(Gen.choose(0, 6), Gen.choose(0, 6))

  test("the value of the reference's golden states is packed and read as they have it") {
    // `golden/cardano/disk/LedgerState_Mary` to `LedgerState_Dijkstra`, ouroboros-consensus ea09ca5b
    val held = "e0a714319812c3f773ba04ec5d6b3ffcd5aad85006805b047b082541"
    val value = Value(100, Map(hex(held) -> Map(text("couttsCoin") -> BigInt(1000))))
    val rep = hex("01" + held + "01" + "29" + "e803" + text("couttsCoin").hex)
    assertEquals(PackedMultiAsset.build(value.assets), Right(Some(rep)))
    val output = hex("00" + "1d") ++ address ++ hex("01" + "64" + "2b") ++ rep
    assertEquals(TxOutMemPack.encodeParts[Mary](parts(value), MultiAssetForm.Packed), Right(output))
    assertEquals(
      TxOutMemPack.decodeParts[Conway](output, MultiAssetForm.Packed),
      Right(parts(value))
    )
  }

  test("only the 12.0 layout's tables have the packed form") {
    assertEquals(
      StateLayout.values.toVector.filter(MultiAssetForm.of(_) == MultiAssetForm.Packed),
      Vector(StateLayout.Node12)
    )
  }

  property("assets are written as the format describes them, and read back") {
    forAll(small) { assets =>
      val built = right(PackedMultiAsset.build(assets))
      assertEquals(built.map(_.hex), Option.when(assets.nonEmpty)(spelt(assets)))
      built.foreach(rep => assertEquals(PackedMultiAsset.read(rep), Right(assets)))
    }
  }

  property("many policies, and many names of one policy, on either side of a longer count") {
    forAll(
      Gen.oneOf(
        genAssets(Gen.choose(120, 300), Gen.const(1)),
        genAssets(Gen.const(1), Gen.choose(120, 300))
      )
    ) { assets =>
      val rep = right(PackedMultiAsset.build(assets)).getOrElse(fail("no assets"))
      assertEquals(rep.hex, spelt(assets))
      assertEquals(PackedMultiAsset.read(rep), Right(assets))
    }
  }

  property("an output packs and unpacks to itself, and its bytes are stable") {
    forAll(small, genQuantity) { (assets, coin) =>
      val p = parts(Value(coin, assets))
      val out = right(TxOutMemPack.toTxOutOf[Dijkstra](p))
      val bytes = right(TxOutMemPack.encode[Dijkstra](out, MultiAssetForm.Packed))
      assertEquals(TxOutMemPack.decode[Dijkstra](bytes, MultiAssetForm.Packed), Right(out))
      // an output without assets has the same bytes in both forms
      if assets.isEmpty then assertEquals(TxOutMemPack.encode[Dijkstra](out), Right(bytes))
    }
  }

  test("a name of every length from 0 to 32 is packed with its length, a prefix after the longer") {
    val names = (0 to 32).map(n => Bytes.fromArray(Array.fill(n)(0x61.toByte)))
    val assets: Assets = Map(policy(1) -> names.map(_ -> BigInt(7)).toMap)
    val rep = right(PackedMultiAsset.build(assets)).getOrElse(fail("no assets"))
    val written = names.reverse.map(n => f"${n.size * 4}%02x" + "07" + n.hex).mkString
    assertEquals(rep.hex, "01" + policy(1).hex + "21" + written)
    assertEquals(PackedMultiAsset.read(rep), Right(assets))
  }

  test("there is no size limit, where the flat form refuses what its offsets cannot reach") {
    val assets: Assets = (0 until 3000).map { i =>
      (Bytes.fromArray(Array((i >> 8).toByte, i.toByte)) ++ hex("00" * 26)) ->
        Map(Bytes.empty -> BigInt(1))
    }.toMap
    val p = parts(Value(1, assets))
    assertEquals(
      TxOutMemPack.encodeParts[Conway](p),
      Left(Failure.MultiAssetTooLarge(3000, 3000))
    )
    val packed = right(TxOutMemPack.encodeParts[Conway](p, MultiAssetForm.Packed))
    assertEquals(TxOutMemPack.decodeParts[Conway](packed, MultiAssetForm.Packed), Right(p))
  }

  test("a value beyond the flat form's offsets is written from an output of the ledger too") {
    // 70,000 bytes of names under one policy, beyond any 16-bit offset
    val names = (0 until 3000).map(i => hex(f"$i%08x" + "00" * 28) -> BigInt(i + 1)).toMap
    val p = parts(Value(1, Map(policy(1) -> names)))
    val out = right(TxOutMemPack.toTxOutOf[Dijkstra](p))
    val bytes = right(TxOutMemPack.encode[Dijkstra](out, MultiAssetForm.Packed))
    assert(bytes.size > 0xffff, bytes.size.toString)
    assertEquals(TxOutMemPack.decode[Dijkstra](bytes, MultiAssetForm.Packed), Right(out))
  }

  test("a policy id that is not of 28 bytes is refused before its output is sized") {
    Vector(0, 27, 29).foreach { size =>
      val id = Bytes.fromArray(Array.fill(size)(1.toByte))
      val p = parts(Value(1, Map(policy(2) -> Map(Bytes.empty -> 1), id -> Map(Bytes.empty -> 1))))
      assertEquals(
        TxOutMemPack.encodeParts[Conway](p, MultiAssetForm.Packed),
        Left(Failure.BadMultiAsset(MultiAssetFault.PolicySize)),
        s"$size bytes"
      )
    }
  }

  test("names of one hash code are read into sorted maps") {
    val names = CollidingBytes.of(16000, 7).sorted.reverse
    val rep = hex(
      "01" + policy(1).hex + length(names.size) +
        names.map(n => "1c" + "01" + n.hex).mkString
    )
    val read = right(PackedMultiAsset.read(rep))
    assert(read.isInstanceOf[SortedMap[?, ?]])
    val held = read.getOrElse(policy(1), fail("no policy"))
    assert(held.isInstanceOf[SortedMap[?, ?]])
    assertEquals(held.keysIterator.toVector, names.reverse)
  }

  test("what the form cannot hold is refused with its cause") {
    def built(name: Bytes, q: BigInt) = PackedMultiAsset.build(Map(policy(1) -> Map(name -> q)))
    assertEquals(built(Bytes.empty, -1), Left(Failure.OutOfRange(Quantity.Asset)))
    assertEquals(built(Bytes.empty, BigInt(1) << 64), Left(Failure.OutOfRange(Quantity.Asset)))
    assertEquals(
      built(hex("00" * 64), 1),
      Left(Failure.BadMultiAsset(MultiAssetFault.NameTooLong))
    )
    assertEquals(
      TxOutMemPack.encodeParts[Allegra](
        parts(Value(1, Map(policy(1) -> Map(Bytes.empty -> BigInt(1))))),
        MultiAssetForm.Packed
      ),
      Left(Failure.NotInEra(Feature.MultiAssetValue, xyz.kd5ujc.scarab.protocol.Era.Allegra))
    )
  }

  test("a zero quantity and a policy without assets are kept, and written back to their bytes") {
    val rep = hex(
      "03" + policy(3).hex + "00" + policy(2).hex + "02" + "04" + "05" + "62" +
        "04" + "00" + "61" + policy(1).hex + "01" + "00" + "00"
    )
    val assets: Assets = Map(
      policy(3) -> Map.empty,
      policy(2) -> Map(text("b") -> BigInt(5), text("a") -> BigInt(0)),
      policy(1) -> Map(Bytes.empty -> BigInt(0))
    )
    assertEquals(PackedMultiAsset.read(rep), Right(assets))
    assertEquals(PackedMultiAsset.build(assets), Right(Some(rep)))
    // of these too the output has assets: the coin alone is the form of a value without a policy
    Vector[Assets](Map(policy(3) -> Map.empty), Map(policy(1) -> Map(Bytes.empty -> BigInt(0))))
      .foreach { held =>
        val value = parts(Value(100, held))
        val bytes = right(TxOutMemPack.encodeParts[Conway](value, MultiAssetForm.Packed))
        assertEquals(bytes.drop(31).take(2).hex, "0164")
        assertEquals(
          TxOutMemPack.decodeParts[Conway](bytes, MultiAssetForm.Packed),
          Right(value)
        )
      }
    assertEquals(PackedMultiAsset.build(Map.empty), Right(None))
    // the flat form has no place for them, as before
    assertEquals(
      TxOutMemPack.encodeParts[Conway](parts(Value(100, Map(policy(3) -> Map.empty)))),
      TxOutMemPack.encodeParts[Conway](parts(Value(100, Map.empty)))
    )
  }

  test("bytes the reference does not write: read as it reads them, or refused with the cause") {
    def read(s: String) = PackedMultiAsset.read(hex(s))
    val (low, high) = (policy(1).hex, policy(2).hex)
    // a quantity in more bytes than it needs
    assertEquals(
      read("01" + low + "01" + "07" + "0100000000000000" + "61"),
      Right(Map(policy(1) -> Map(text("a") -> BigInt(1))))
    )
    assertEquals(read("00"), Right(Map.empty[Bytes, Map[Bytes, BigInt]]))
    val one = "01" + "04" + "01" + "61"
    Vector("02" + low + one + high + one, "02" + low + one + low + one).foreach(s =>
      assertEquals(
        read(s),
        Left(Failure.BadMultiAsset(MultiAssetFault.PoliciesNotDescending))
      )
    )
    Vector("62", "61").foreach(second =>
      assertEquals(
        read("01" + low + "02" + "04" + "01" + "61" + "04" + "01" + second),
        Left(Failure.BadMultiAsset(MultiAssetFault.NamesNotDescending))
      )
    )
    assertEquals(read("01" + low + one + "00"), Left(Failure.TrailingBytes(1)))
    assertEquals(read("02" + low + one), Left(Failure.Truncated(28, 0)))
  }

  property("every shorter input is refused, and no input throws") {
    forAll(genAssets(Gen.choose(1, 3), Gen.choose(1, 3)), Gen.choose(0, 80).flatMap(genBytes)) {
      (assets, noise) =>
        val rep = right(PackedMultiAsset.build(assets)).getOrElse(fail("no assets"))
        assert((0 until rep.size).forall(n => PackedMultiAsset.read(rep.take(n)).isLeft))
        assert(PackedMultiAsset.read(noise).fold(_ => true, _ => true))
    }
  }
