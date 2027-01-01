// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.bls

import xyz.kd5ujc.scarab.codec.Bytes
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import supranational.blst.{P1, P1_Affine, P2, P2_Affine}

/** cardano-base 0e095885's "deserialization rejects a compressed point padded to the serialized
  * size" (`cardano-crypto-class/testlib/Test/Crypto/EllipticCurve.hs:137-145`), on both curves,
  * against the decoders keys and proofs are read through ([[MinSig.deserializeG2]],
  * [[MinSig.deserializeG1]]): a point's compressed form uncompresses to the point, and padded with
  * zeros to the uncompressed size it is refused. The points are drawn as the reference's
  * `Arbitrary (Point curve)` draws them (`:595-606`): the identity one time in ten, otherwise the
  * hash to the curve of arbitrary bytes with no tag. The reference also refuses the padded form
  * with its subgroup-checking `blsDeserialize`, which Scarab does not have: keys and proofs are
  * read without the subgroup check.
  */
class BlsPaddedPointSuite extends ScalaCheckSuite:
  private val message: Gen[Array[Byte]] =
    Gen.listOf(Gen.choose(0, 255).map(_.toByte)).map(_.toArray)

  private def drawn[A](identity: => A, hashed: Array[Byte] => A): Gen[A] =
    Gen.frequency(1 -> Gen.delay(Gen.const(identity)), 9 -> message.map(hashed))

  private val g1: Gen[P1_Affine] =
    drawn(new P1().to_affine(), m => new P1().hash_to(m, "").to_affine())

  private val g2: Gen[P2_Affine] =
    drawn(new P2().to_affine(), m => new P2().hash_to(m, "").to_affine())

  private def padded(compressed: Array[Byte], size: Int): Bytes =
    Bytes.wrap(compressed ++ Array.fill[Byte](size - compressed.length)(0))

  property("a G1 point's compressed form, padded to 96 bytes, is refused") {
    forAll(g1) { a =>
      val compressed = a.compress()
      assertEquals(compressed.length, 48)
      val back = MinSig.uncompressG1(Operand.ProofOfPossession, Bytes.wrap(compressed))
      assert(back.exists(_.is_equal(a)), s"the compressed form reads back: $back")
      assertEquals(
        MinSig
          .deserializeG1(Operand.ProofOfPossession, padded(compressed, 96))
          .map(_.serialize().toVector),
        Left(BlsError.MalformedPoint(Operand.ProofOfPossession))
      )
    }
  }

  property("a G2 point's compressed form, padded to 192 bytes, is refused") {
    forAll(g2) { a =>
      val compressed = a.compress()
      assertEquals(compressed.length, 96)
      assert(new P2_Affine(compressed).is_equal(a), "the compressed form reads back")
      assertEquals(
        MinSig
          .deserializeG2(Operand.VerificationKey, padded(compressed, 192))
          .map(_.serialize().toVector),
        Left(BlsError.MalformedPoint(Operand.VerificationKey))
      )
    }
  }

  test("bytes that are no point are malformed, and a failure of the library is not") {
    val none = Bytes.wrap(1.toByte +: Array.fill[Byte](191)(0))
    assertEquals(
      MinSig.deserializeG2(Operand.VerificationKey, none).map(_.is_inf()),
      Left(BlsError.MalformedPoint(Operand.VerificationKey))
    )
    val broken = IllegalStateException("broken")
    assertEquals(
      MinSig.pointOf[P2_Affine](Operand.VerificationKey)(throw broken),
      Left(BlsError.Backend(broken))
    )
  }

  test("the identity's compressed form, padded, is refused on both curves") {
    val (one, two) = (new P1().to_affine(), new P2().to_affine())
    assert(one.is_inf() && two.is_inf(), "the drawn identity is the identity")
    assertEquals(
      MinSig.deserializeG1(Operand.ProofOfPossession, padded(one.compress(), 96)).map(_.is_inf()),
      Left(BlsError.MalformedPoint(Operand.ProofOfPossession))
    )
    assertEquals(
      MinSig.deserializeG2(Operand.VerificationKey, padded(two.compress(), 192)).map(_.is_inf()),
      Left(BlsError.MalformedPoint(Operand.VerificationKey))
    )
  }
