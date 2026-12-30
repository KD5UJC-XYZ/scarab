// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.bls

import java.nio.charset.StandardCharsets
import munit.ScalaCheckSuite
import org.bouncycastle.crypto.bls.{BLS12_381G1, BLS12_381G2HashToCurve, BLS12_381Serialization}
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.hash2curve.HashToField
import org.bouncycastle.crypto.hash2curve.impl.{
  BLS12_381G1CurveProcessor,
  BLS12_381G1MapToCurve,
  XmdMessageExpansion
}
import org.scalacheck.{Gen, Prop, Test}
import xyz.kd5ujc.scarab.codec.Bytes

/** blst's hashes to G1 and G2, called with the tag's own bytes, against an implementation that
  * shares no code with them (Bouncy Castle's). The reference's own points are checked where the
  * builtins are (`Bls12_381Suite`).
  */
final class HashToCurveSuite extends ScalaCheckSuite:
  override def scalaCheckTestParameters: Test.Parameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(60)

  // the builtins do not check that a hashed point is in its group (ADR 0025), so every use here does
  private def blst1(message: Bytes, tag: Bytes): Bytes =
    val point = HashToCurve.g1(message, tag).fold(m => fail(m.toString), identity)
    assert(point.in_group(), s"G1 of ${message.hex}, ${tag.hex} is outside the group")
    Bytes.wrap(point.compress())
  private def blst2(message: Bytes, tag: Bytes): Bytes =
    val point = HashToCurve.g2(message, tag).fold(m => fail(m.toString), identity)
    assert(point.in_group(), s"G2 of ${message.hex}, ${tag.hex} is outside the group")
    Bytes.wrap(point.compress())

  /** Bouncy Castle has no class for the whole hash to G1, only its steps: 64 bytes a field element,
    * for a security level of 128 bits (RFC 9380 section 8.8.1).
    */
  private def other1(message: Bytes, tag: Bytes): Bytes =
    val curve = BLS12_381G1.createCurve()
    val expansion = new XmdMessageExpansion(new SHA256Digest(), 128)
    val u = new HashToField(tag.toArray, curve, expansion, 64).process(message.toArray, 2)
    val map = new BLS12_381G1MapToCurve(curve)
    val processor = new BLS12_381G1CurveProcessor()
    val sum = processor.add(map.process(u(0)(0)), map.process(u(1)(0)))
    Bytes.wrap(BLS12_381Serialization.compressG1(processor.clearCofactor(sum)))

  private def other2(message: Bytes, tag: Bytes): Bytes = Bytes.wrap(
    BLS12_381Serialization.compressG2(
      new BLS12_381G2HashToCurve(tag.toArray).hashToCurve(message.toArray)
    )
  )

  private def agree(message: Bytes, tag: Bytes): Unit =
    assertEquals(blst1(message, tag), other1(message, tag), s"G1 of ${message.hex}, ${tag.hex}")
    assertEquals(blst2(message, tag), other2(message, tag), s"G2 of ${message.hex}, ${tag.hex}")

  private def bytes(size: Gen[Int]): Gen[Bytes] =
    size.flatMap(n =>
      Gen.listOfN(n, Gen.choose(0, 255)).map(b => Bytes.wrap(b.map(_.toByte).toArray))
    )

  property("any message under any tag of up to 255 bytes") {
    val message = bytes(Gen.frequency(4 -> Gen.choose(0, 200), 1 -> Gen.choose(201, 4096)))
    val tag = bytes(Gen.frequency(3 -> Gen.choose(0, 40), 1 -> Gen.choose(41, 255)))
    Prop.forAll(message, tag)(agree)
  }

  test("tags a Java string changes: every single byte that is zero or not ASCII, and all at once") {
    val message = Bytes.wrap("message".getBytes(StandardCharsets.US_ASCII))
    (0 +: (0x80 to 0xff)).foreach { b =>
      val tag = Bytes.wrap(Array(b.toByte))
      assertEquals(blst1(message, tag), other1(message, tag), s"G1, tag ${tag.hex}")
    }
    Vector(0, 0x80, 0xc0, 0xff).foreach(b => agree(message, Bytes.wrap(Array(b.toByte))))
    agree(message, Bytes.wrap(Array.tabulate(255)(i => (255 - i).toByte)))
    agree(message, Bytes.wrap(new Array[Byte](255)))
  }

  test("the empty message and the empty tag") {
    agree(Bytes.empty, Bytes.empty)
    agree(Bytes.empty, Bytes.wrap(Array[Byte](1)))
    agree(Bytes.wrap(Array[Byte](1)), Bytes.empty)
  }

  test("a window into a larger array hashes its own bytes only") {
    val outer = Bytes.wrap(Array.tabulate(100)(_.toByte))
    val (message, tag) = (outer.slice(10, 30), outer.slice(50, 80))
    assertEquals(blst1(message, tag), blst1(message.compact, tag.compact))
    assertEquals(blst2(message, tag), blst2(message.compact, tag.compact))
    agree(message, tag)
  }

  test("threads that hash at once get the results they get alone") {
    val tag = Bytes.wrap(Array[Byte](0, -1))
    val messages = Vector.tabulate(64)(i => Bytes.wrap(Array.fill(i)(i.toByte)))
    val alone = messages.map(m => (blst1(m, tag), blst2(m, tag)))
    val together = java.util.Arrays
      .asList(messages*)
      .parallelStream()
      .map(m => (blst1(m, tag), blst2(m, tag)))
      .toList
    assertEquals(Vector.tabulate(messages.size)(together.get), alone)
  }

  test("a function the library lacks is a value, not an exception") {
    val name = "blst_no_such_function"
    assertEquals(HashToCurve.function(name)(), Left(MissingBlstFunction(name)))
  }
