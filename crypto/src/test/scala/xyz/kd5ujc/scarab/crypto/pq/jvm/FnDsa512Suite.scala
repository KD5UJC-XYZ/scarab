// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import org.scalacheck.{Gen, Prop}
import xyz.kd5ujc.scarab.codec.Bytes

/** [[FnDsa512]] on go-fn-dsa's own vector ([[FnDsa512Kat]]), as its `verify_kat` runs it, on
  * signatures whose compressed part is crafted to each fault the decoder refuses, and the laws of
  * its transform. The suites that compare it with the library (`ShimDifferentialSuite`) and the
  * replay of recorded chains (`PqVectorReplay`, tools) check it against go-fn-dsa itself.
  */
class FnDsa512Suite extends munit.ScalaCheckSuite:
  import FnDsa512.{Compression, Refusal}
  import FnDsa512Kat.{Context, Key, Message, Signature}

  private def flipped(bytes: Bytes, bit: Int): Bytes =
    val a = bytes.toArray
    a(bit >> 3) = (a(bit >> 3) ^ (1 << (bit & 7))).toByte
    Bytes.wrap(a)

  test("go-fn-dsa's vector verifies with its context, and not with another message or context") {
    assertEquals(FnDsa512.verdict(Key, Context, Message, Signature), Right(()))
    assert(FnDsa512.verdict(Key, Context, flipped(Message, 0), Signature).isLeft)
    assert(FnDsa512.verdict(Key, Bytes.empty, Message, Signature).isLeft)
    assert(!FnDsa512.verify(Key, Message, Signature), "verify has the empty context")
  }

  test("no signature with one bit flipped verifies, at any of its 5,328 bits") {
    val accepted = (0 until 8 * FnDsa512.SignatureSize).filter(bit =>
      FnDsa512.verdict(Key, Context, Message, flipped(Signature, bit)).isRight
    )
    assertEquals(accepted, Vector.empty)
  }

  test("the sizes and headers of key and signature, and a context of 256 bytes, are refused") {
    assertEquals(
      FnDsa512.verdict(Key.drop(1), Context, Message, Signature),
      Left(Refusal.KeySize(896))
    )
    assertEquals(
      FnDsa512.verdict(Bytes.wrap(Array[Byte](0x0a)) ++ Key.drop(1), Context, Message, Signature),
      Left(Refusal.KeyHeader(0x0a))
    )
    assertEquals(
      FnDsa512.verdict(Key, Context, Message, Signature ++ Bytes.wrap(Array[Byte](0))),
      Left(Refusal.SignatureSize(667))
    )
    assertEquals(
      FnDsa512.verdict(Key, Context, Message, flipped(Signature, 4)),
      Left(Refusal.SignatureHeader(0x29))
    )
    assertEquals(
      FnDsa512.verdict(Key, Bytes.wrap(new Array[Byte](256)), Message, Signature),
      Left(Refusal.ContextTooLong(256))
    )
  }

  test("a key coefficient of q or more is refused") {
    // the first 7 bytes after the header hold coefficients 0 to 3; set coefficient 0 to 0x3fff
    val a = Key.toArray
    a(1) = 0xff.toByte
    a(2) = (a(2) | 0x3f).toByte
    assertEquals(
      FnDsa512.verdict(Bytes.wrap(a), Context, Message, Signature),
      Left(Refusal.KeyCoefficient(0, 0x3fff))
    )
  }

  private def encoded(coefficients: Seq[Int], size: Int, minusZero: Set[Int] = Set.empty): Bytes =
    CompressedEncoding(coefficients, size, minusZero)

  private val compressedSize = FnDsa512.SignatureSize - 41

  private def withCompressed(compressed: Bytes): Bytes = Signature.take(41) ++ compressed

  test("the decoder and this suite's encoder are inverse on go-fn-dsa's encoding of the vector") {
    val compressed = Signature.drop(41)
    assertEquals(
      FnDsa512.compressed(compressed).map(s2 => encoded(s2.toVector, compressedSize)),
      Right(compressed)
    )
  }

  test("compressed data that runs past the buffer is refused, and only that is reported as such") {
    val past = withCompressed(encoded(Vector.fill(512)(700), compressedSize))
    assertEquals(
      FnDsa512.verdict(Key, Context, Message, past).swap.toOption.collect {
        case Refusal.Compressed(_, problem) => problem
      },
      Some(Compression.RunsPastEnd)
    )
    assert(FnDsa512.compressedRunsPastEnd(past))
    assert(!FnDsa512.compressedRunsPastEnd(Signature))
    // the padding of the vector holds no data, so a short s2 is no overrun
    assert(!FnDsa512.compressedRunsPastEnd(withCompressed(encoded(Vector.fill(512)(1), 625))))
  }

  test("a coefficient over 840, a minus zero, padding with data and a zero s2 are refused") {
    val coefficients = Vector.tabulate(512)(i => (i % 7) - 3)
    def verdict(compressed: Bytes) =
      FnDsa512.verdict(Key, Context, Message, withCompressed(compressed))
    assertEquals(
      verdict(encoded(coefficients.updated(5, 841), compressedSize)),
      Left(Refusal.Compressed(5, Compression.OutOfRange))
    )
    assertEquals(
      verdict(encoded(coefficients.updated(9, 0), compressedSize, minusZero = Set(9))),
      Left(Refusal.Compressed(9, Compression.MinusZero))
    )
    val clean = encoded(coefficients, compressedSize)
    val dirty = clean.take(compressedSize - 1) ++ Bytes.wrap(Array[Byte](0x01))
    assertEquals(verdict(dirty), Left(Refusal.NonZeroPadding))
    assertEquals(verdict(encoded(Vector.fill(512)(0), compressedSize)), Left(Refusal.ZeroS2))
  }

  private val polynomial: Gen[IArray[Int]] =
    Gen.listOfN(512, Gen.choose(0, 12288)).map(IArray.from(_))

  /** The product in Z_q[x]/(x^512 + 1), by the schoolbook rule. */
  private def negacyclic(a: IArray[Int], b: IArray[Int]): IArray[Int] =
    IArray.tabulate(512)(k =>
      Math
        .floorMod(
          (0 until 512).foldLeft(0L)((sum, i) =>
            val j = k - i
            if j >= 0 then sum + a(i).toLong * b(j)
            else sum - a(i).toLong * b(j + 512)
          ),
          12289L
        )
        .toInt
    )

  property("the inverse transform undoes the transform") {
    Prop.forAllNoShrink(polynomial)(a =>
      assertEquals(FnDsa512.Ntt.inverse(FnDsa512.Ntt.forward(a)).toVector, a.toVector)
    )
  }

  property("the transform takes the product modulo x^512 + 1 to the pointwise product") {
    Prop.forAllNoShrink(polynomial, polynomial) { (a, b) =>
      val viaNtt = FnDsa512.Ntt.inverse(
        FnDsa512.Ntt.pointwise(FnDsa512.Ntt.forward(a), FnDsa512.Ntt.forward(b))
      )
      assertEquals(viaNtt.toVector, negacyclic(a, b).toVector)
    }
  }
