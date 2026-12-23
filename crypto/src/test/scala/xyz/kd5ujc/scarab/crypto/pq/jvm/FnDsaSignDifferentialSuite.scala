// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import munit.{CatsEffectSuite, ScalaCheckSuite}
import org.scalacheck.{Gen, Prop}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{PqAlgorithm, PqKind, PqObject, PqShimLibrary}

/** [[FnDsaSign]] against go-fn-dsa v0.3.0 itself ([[FnDsaLibrary]]), on keys the library derives
  * from random 32-byte seeds as the KES leaf does: for the same key, context, message and 40 bytes
  * of entropy, the JVM's signature is the library's, byte for byte; it verifies under the JVM's
  * verifier ([[FnDsa512]]) and the library's, raw and as gouroboros's signature object; and with a
  * byte of the message or a bit of the signature changed, neither verifies it. Most cases have the
  * empty context, the KES leaf's. Skipped where the library is not built.
  */
class FnDsaSignDifferentialSuite extends CatsEffectSuite with ScalaCheckSuite:
  override def scalaCheckTestParameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(250)

  private lazy val library: Option[FnDsaLibrary] = FnDsaLibrary.load

  private def oracle: FnDsaLibrary =
    assume(library.nonEmpty, "the library of native/pqshim is not built")
    library.getOrElse(fail("the library of native/pqshim is not built"))

  private def bytes(n: Int): Gen[Bytes] =
    Gen.listOfN(n, Gen.choose(Byte.MinValue, Byte.MaxValue)).map(l => Bytes.wrap(l.toArray))

  final private case class Case(seed: Bytes, entropy: Bytes, context: Bytes, message: Bytes)

  private val cases: Gen[Case] =
    for
      seed <- bytes(32)
      entropy <- bytes(FnDsaSign.Entropy.Size)
      context <- Gen.frequency(4 -> Gen.const(0), 1 -> Gen.choose(1, 255)).flatMap(bytes)
      message <- Gen
        .frequency(1 -> Gen.const(0), 4 -> Gen.choose(1, 300), 1 -> Gen.choose(1000, 3000))
        .flatMap(bytes)
    yield Case(seed, entropy, context, message)

  private def flipped(of: Bytes, bit: Int): Bytes =
    val a = of.toArray
    a(bit >> 3) = (a(bit >> 3) ^ (1 << (bit & 7))).toByte
    Bytes.wrap(a)

  property("the JVM's signature is the library's, and both verifiers accept it and no tampering") {
    val library = oracle
    Prop.forAll(cases, Gen.choose(0, 8 * FnDsa512.SignatureSize - 1)) { (c, bit) =>
      val (sk, vk) = library.expandKey(c.seed).fold(code => fail(s"KeyGen: $code"), identity)
      val entropy = FnDsaSign.Entropy.fromBytes(c.entropy).getOrElse(fail("entropy"))
      val jvm = FnDsaSign.sign(sk, c.context, c.message, entropy)
      val reference = library.sign(sk, c.context, c.message, c.entropy)
      val signature = jvm.fold(why => fail(s"no JVM signature: $why"), identity)
      val otherMessage =
        flipped(if c.message.isEmpty then Bytes.wrap(Array[Byte](0)) else c.message, 0)
      val otherSignature = flipped(signature, bit)
      assertEquals(sk.size, FnDsaSign.SigningKeySize, "the library's signing key size")
      assertEquals(reference.map(_.hex), Right(signature.hex), "the library's signature")
      assertEquals(signature.size, FnDsa512.SignatureSize)
      assertEquals(FnDsa512.verdict(vk, c.context, c.message, signature), Right(()), "JVM verify")
      assertEquals(library.verify(vk, c.context, c.message, signature), Right(true), "library")
      assert(FnDsa512.verdict(vk, c.context, otherMessage, signature).isLeft, "JVM, other message")
      assertEquals(library.verify(vk, c.context, otherMessage, signature), Right(false))
      assert(
        FnDsa512.verdict(vk, c.context, c.message, otherSignature).isLeft,
        s"JVM, bit $bit flipped"
      )
      // a false verdict; no verdict only on a signature whose compressed part runs past its end
      // (`ShimInputs`), and on no other input: a code of the library anywhere else fails the case
      library.verify(vk, c.context, c.message, otherSignature) match
        case Right(verdict) => assert(!verdict, s"library, bit $bit flipped")
        case Left(code) =>
          assert(
            code == FnDsaLibrary.Recovered && FnDsa512.compressedRunsPastEnd(otherSignature),
            s"library, bit $bit flipped: code $code on a signature that runs to its end"
          )
      if c.context.isEmpty then
        assert(FnDsa512.verify(vk, c.message, signature), "JVM verify, the KES leaf's call")
    }
  }

  test(
    "the leaf's key is the library's KeyGen of its seed; a JVM signature verifies as an object"
  ) {
    val library = oracle
    assume(PqShimLibrary.present, s"${PqShimLibrary.path} is not built")
    val seed = Bytes.wrap(Array.tabulate(32)(i => (i * 7 + 1).toByte))
    val message = Bytes.wrap(Array.tabulate(77)(_.toByte))
    val (sk, vk) = library.expandKey(seed).fold(code => fail(s"KeyGen: $code"), identity)
    val entropy =
      FnDsaSign.Entropy.fromBytes(Bytes.wrap(new Array[Byte](40))).getOrElse(fail("entropy"))
    val signature =
      FnDsaSign.sign(sk, Bytes.empty, message, entropy).fold(why => fail(why.toString), identity)
    // gouroboros's object header: version 1, the scheme's identifier, the kind
    def header(kind: PqKind): Bytes = Bytes.wrap(
      Array(PqObject.Version, PqAlgorithm.FnDsa512.id >> 8, PqAlgorithm.FnDsa512.id, kind.tag)
        .map(_.toByte)
    )
    PqShimLibrary.loaded.map(
      _.fold(
        why => fail(why.message),
        shim =>
          assertEquals(
            shim.publicKeyObject(PqAlgorithm.FnDsa512, seed),
            Right(header(PqKind.PublicKey) ++ vk)
          )
          assertEquals(
            shim.verifyObject(
              header(PqKind.PublicKey) ++ vk,
              message,
              header(PqKind.Signature) ++ signature
            ),
            Right(true)
          )
      )
    )
  }

  test(
    "malformed keys: refused as the library refuses them, and a changed hash of the key signed alike"
  ) {
    val library = oracle
    import FnDsaSign.{Part, Refusal}
    import FnDsaSignKat.{Context, Message, RandomInput, SigningKey}
    val entropy = FnDsaSign.Entropy.fromBytes(RandomInput).getOrElse(fail("entropy"))
    def changed(at: Int, value: Int => Int): Bytes =
      val a = SigningKey.toArray
      a(at) = value(a(at) & 0xff).toByte
      Bytes.wrap(a)
    def zeroed(from: Int, until: Int): Bytes =
      Bytes.wrap(
        SigningKey.toArray.zipWithIndex.map((b, i) => if i >= from && i < until then 0 else b)
      )
    val keys: Vector[(String, Bytes, Bytes, Either[Refusal => Boolean, Unit])] = Vector(
      ("empty", Bytes.empty, Context, Left(_ == Refusal.KeyHeader)),
      ("header of n = 1024", changed(0, _ => 0x5a), Context, Left(_ == Refusal.KeyHeader)),
      ("short", SigningKey.take(1344), Context, Left(_ == Refusal.KeySize(1344))),
      (
        "context of 256 bytes",
        SigningKey,
        Bytes.wrap(new Array[Byte](256)),
        Left(_ == Refusal.ContextTooLong(256))
      ),
      (
        "f's coefficient -32",
        changed(1, b => (b & 0xc0) | 0x20),
        Context,
        Left(_ == Refusal.KeyCoefficient(Part.LowerF))
      ),
      (
        "g's coefficient -32",
        changed(385, b => (b & 0xc0) | 0x20),
        Context,
        Left(_ == Refusal.KeyCoefficient(Part.LowerG))
      ),
      (
        "F's coefficient -128",
        changed(800, _ => 0x80),
        Context,
        Left(_ == Refusal.KeyCoefficient(Part.UpperF))
      ),
      ("f zero", zeroed(1, 385), Context, Left(_ == Refusal.NotInvertible)),
      (
        "F changed, G out of range",
        changed(900, b => b ^ 0x55),
        Context,
        Left(_ == Refusal.LargeG)
      ),
      ("hashed key zero", zeroed(1281, 1345), Context, Right(()))
    )
    keys.foreach { (name, key, context, expected) =>
      val jvm = FnDsaSign.sign(key, context, Message, entropy)
      val reference = library.sign(key, context, Message, RandomInput)
      // the library's refusal is its code -1; any other code is no refusal of the key, and fails
      assertEquals(
        jvm.map(_.hex).left.map(_ => FnDsaLibrary.Refused),
        reference.map(_.hex),
        name
      )
      expected.fold(
        refusal => assert(jvm.left.exists(refusal), s"$name: $jvm"),
        _ => assert(jvm.isRight, s"$name: $jvm")
      )
    }
  }
