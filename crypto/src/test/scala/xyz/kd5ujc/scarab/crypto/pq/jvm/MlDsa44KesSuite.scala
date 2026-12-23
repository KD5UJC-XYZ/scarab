// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import java.security.{MessageDigest, SecureRandom}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.kes.{Sum6Kes, Sum6KesSigning}
import xyz.kd5ujc.scarab.crypto.pq.{Cip0213Vectors, PqKesScheme}
import xyz.kd5ujc.scarab.crypto.pq.PqShim.Failure
import xyz.kd5ujc.scarab.crypto.pq.jvm.MlDsa44Kes.{Derivation, Leaf, Randomness, SigningKey}
import xyz.kd5ujc.scarab.crypto.pq.jvm.SumKes.{Construction, Form}

/** The ML-DSA-44 KES leaf of CIP-0213: its test vectors (`fixtures/pq/cip0213`) through [[SumKes]]
  * and, for the Ed25519 anchor, through the node's own Sum6KES; the keys and signatures of
  * [[MlDsa44Kes]] against the vectors and against gouroboros 21e6ecb575's `SumScheme` over Go
  * 1.27.4's `crypto/mldsa` (a scratch program run on 2026-12-20, whose roots and signature digests
  * are written here); and the sweep of every period in both forms.
  */
class MlDsa44KesSuite extends munit.FunSuite:
  private val sum6 = Construction.of(PqKesScheme.Sum6MlDsa44)
  private val hashed = Construction.of(PqKesScheme.HashedCompactSum6MlDsa44)
  private val mlDsa = Cip0213Vectors.cases.filter(_.leaf == Cip0213Vectors.Leaf.MlDsa44)
  private val ed25519 = Cip0213Vectors.cases.filter(_.leaf == Cip0213Vectors.Leaf.Ed25519)
  private val periods = Vector(0, 1, 31, 32, 63)
  private val vectorMessage = mlDsa.headOption.fold(Bytes.empty)(_.message)
  private val vectorRoot = mlDsa.headOption.fold(Bytes.empty)(_.root)

  private def right[A](e: Either[Failure, A]): A =
    e.fold(f => fail(s"unexpected failure $f"), identity)

  private def sha256(b: Bytes): String =
    Bytes.wrap(MessageDigest.getInstance("SHA-256").digest(b.toArray)).hex

  /** The keys of the periods in `wanted`, from `key` at period 0, evolving one period at a time. */
  private def keysAt(key: SigningKey, wanted: Set[Int]): Map[Int, SigningKey] =
    Iterator
      .iterate(Option(key))(_.flatMap(k => right(k.evolve)))
      .takeWhile(_.isDefined)
      .flatten
      .filter(k => wanted(k.period))
      .map(k => k.period -> k)
      .toMap

  /** `rnd` of every signature: the same 32 bytes, as `ChaCha20Rng::from_seed([7u8; 32])` gives the
    * reference instantiation's `try_sign_with_rng` for each leaf signature
    * (`kes-mldsa/src/main.rs:159-160`).
    */
  private final class RepeatingRandom(rnd: Bytes) extends SecureRandom:
    private val bytes = rnd.toArray
    override def nextBytes(out: Array[Byte]): Unit =
      out.indices.foreach(i => out(i) = bytes(i % bytes.length))

  test("the vectors: 15 cases per leaf, at periods 0, 1, 31, 32 and 63, five of them genuine") {
    assertEquals(mlDsa.size, 15)
    assertEquals(ed25519.size, 15)
    assertEquals(mlDsa.map(_.period).distinct, periods)
    assertEquals(mlDsa.count(_.expected), 5)
    assert(Cip0213Vectors.cases.forall(_.depth == SumKes.Depth))
  }

  test("CIP-0213's ML-DSA-44 vectors: 5364 bytes, each answered as the vector expects") {
    assertEquals(sum6.signatureSize, 5364)
    mlDsa.foreach { c =>
      assertEquals(c.signature.size, 5364, c.description)
      assertEquals(
        SumKes.verify(sum6, c.root, c.verifyPeriod.toLong, c.message, c.signature),
        Right(c.expected),
        c.description
      )
    }
  }

  test("CIP-0213's Ed25519 vectors: 448 bytes, each answered as expected by the node's Sum6KES") {
    ed25519.foreach { c =>
      assertEquals(c.signature.size, 448, c.description)
      val expected =
        if c.expected then Sum6Kes.Result.SuppliedMessageSignatureVerified
        else Sum6Kes.Result.SignatureRejected
      assertEquals(
        Sum6Kes.verify(c.root, c.verifyPeriod, c.message, c.signature),
        Right(expected),
        c.description
      )
    }
  }

  test("the master seed makes the Ed25519 root and signatures with cardano-base's Sum6KES") {
    val key =
      Sum6KesSigning.generate(Cip0213Vectors.masterSeed).fold(e => fail(e.message), identity)
    ed25519.filter(_.expected).foreach { c =>
      assertEquals(key.verificationKey, c.root, c.description)
      assertEquals(key.evolveTo(BigInt(c.period)), Right(()), c.description)
      assertEquals(key.sign(c.message).map(_.hex), Right(c.signature.hex), c.description)
    }
  }

  test("the ML-DSA-44 vectors' keys come from a ChaCha20 stream of the leaf seed, not the seed") {
    val chaCha = Leaf(Derivation.ChaCha20, Randomness.Deterministic)
    val direct = Leaf(Derivation.Direct, Randomness.Deterministic)
    assertEquals(
      MlDsa44Kes.rootOf(Form.Plain, chaCha, Cip0213Vectors.masterSeed),
      Right(vectorRoot)
    )
    val directRoot = right(MlDsa44Kes.rootOf(Form.Plain, direct, Cip0213Vectors.masterSeed))
    assertNotEquals(directRoot, vectorRoot)
    assertEquals(
      directRoot.hex,
      "fac654008877f03294cd2f45da79f69510588747b4a92b77264d36c22820d40d",
      "the root gouroboros's SumScheme makes over Go's crypto/mldsa.NewPrivateKey"
    )
  }

  test(
    "with that stream and the reference's signing randomness, each vector is made byte for byte"
  ) {
    val rnd = MlDsa44Kes.chaCha20(Bytes.wrap(Array.fill[Byte](32)(7)), 32)
    val leaf = Leaf(Derivation.ChaCha20, Randomness.Hedged(new RepeatingRandom(rnd)))
    val key = right(MlDsa44Kes.generate(Form.Plain, leaf, Cip0213Vectors.masterSeed))
    assertEquals(key.root, vectorRoot)
    val keys = keysAt(key, periods.toSet)
    mlDsa.filter(_.expected).foreach { c =>
      assertEquals(
        keys.get(c.period).map(k => right(k.sign(c.message)).hex),
        Some(c.signature.hex),
        c.description
      )
    }
  }

  test("with the seed itself and deterministic signing, gouroboros's roots and signatures") {
    val leaf = Leaf(Derivation.Direct, Randomness.Deterministic)
    val go = Vector(
      (
        Form.Plain,
        "fac654008877f03294cd2f45da79f69510588747b4a92b77264d36c22820d40d",
        Vector(
          "c1457314e81b403488e2483d7f8b82a62b97da369f1ec038f2c54ec5d9eb8c3b",
          "a96ec608584c80c0aa9d98dc681abfa1a1a5c063e60caaf532970f77add6463e",
          "fc0f674affa7ab7f770fe0a60fe8bd6cdcd0dc203adca6b2d8ad44f18fcd79a9",
          "8bdd09a072439fbc15c92b458c33a8d1654c6c111e67660d14d88cfe8d0ec5b0",
          "5d31471718291f4e7924eb6bace0c80d6d8eee94847fff84c825f54fca18e98d"
        )
      ),
      (
        Form.HashedCompact,
        "8a0f4a311ea1efc1b9422b67e755f44d32152e0ff10aacf1c55acaf49df27497",
        Vector(
          "55def46b56749a700cecd45c4e4f07f4fa93125277e119eecf7bd19a55e92bc5",
          "7d21f2f9b4c74a6f329a5876e91fbeaa2191b80011ef745626c262578a0efa4c",
          "7ad79acedfd65b41880aeb114b80dab167428d00ea6ae12a48def43805fbc5f9",
          "8ad830f449dae894df20c15a6b7dd292e84b0650a09b0d15e0c7b7bd4ce67763",
          "6bd379ef19e4fc1cb8ad708b93db6660af4a3f25bf2288951a429eaa05365935"
        )
      )
    )
    go.foreach { (form, root, digests) =>
      val key = right(MlDsa44Kes.generate(form, leaf, Cip0213Vectors.masterSeed))
      assertEquals(key.root.hex, root, form.toString)
      val keys = keysAt(key, periods.toSet)
      assertEquals(
        periods.flatMap(keys.get).map(k => sha256(right(k.sign(vectorMessage)))),
        digests,
        form.toString
      )
    }
  }

  test(
    "every period in both forms: verifies there, not at the next period, not over another message"
  ) {
    val leaf = Leaf(Derivation.Direct, Randomness.Hedged(new SecureRandom()))
    val other = Bytes.wrap("tampered header".getBytes("US-ASCII"))
    Vector(sum6 -> 5364, hashed -> 3924).foreach { (construction, size) =>
      val key = right(
        MlDsa44Kes.generate(construction.form, leaf, Bytes.wrap(Array.tabulate[Byte](32)(_.toByte)))
      )
      val keys = keysAt(key, (0 until 64).toSet)
      assertEquals(keys.keySet, (0 until 64).toSet, construction.toString)
      assertEquals(keys.get(63).map(k => right(k.evolve)), Some(None), "no period after the last")
      keys.values.foreach { k =>
        val signature = right(k.sign(vectorMessage))
        val at = (p: Long, m: Bytes) => SumKes.verify(construction, key.root, p, m, signature)
        val clue = s"${construction.form} period ${k.period}"
        assertEquals(signature.size, size, clue)
        assertEquals(at(k.period.toLong, vectorMessage), Right(true), clue)
        assertEquals(at(((k.period + 1) % 64).toLong, vectorMessage), Right(false), clue)
        assertEquals(at(k.period.toLong, other), Right(false), clue)
      }
    }
  }

  test("refused: a period outside [0, 64), a signature a byte short or long; a seed of 31 bytes") {
    mlDsa.filter(c => c.expected && c.period == 63).foreach { c =>
      val verify = (p: Long, s: Bytes) => SumKes.verify(sum6, c.root, p, c.message, s)
      assertEquals(verify(63L, c.signature), Right(true))
      assertEquals(verify(64L, c.signature), Right(false))
      assertEquals(verify(-1L, c.signature), Right(false))
      assertEquals(verify(63L, c.signature.take(c.signature.size - 1)), Right(false))
      assertEquals(verify(63L, c.signature ++ Bytes.wrap(Array[Byte](0))), Right(false))
    }
    val leaf = Leaf(Derivation.Direct, Randomness.Deterministic)
    assertEquals(
      MlDsa44Kes.generate(Form.Plain, leaf, Bytes.wrap(new Array[Byte](31))).map(_.root),
      Left(Failure.Malformed)
    )
    assertEquals(
      MlDsa44Kes.rootOf(Form.Plain, leaf, Bytes.wrap(new Array[Byte](33))),
      Left(Failure.Malformed)
    )
  }

  test(
    "a leaf seed of another size than 32 bytes is malformed in both derivations, as Go refuses it"
  ) {
    val message = Bytes.wrap(Array.fill[Byte](10)(1))
    for
      derivation <- List(Derivation.Direct, Derivation.ChaCha20)
      size <- List(0, 16, 31, 33, 64, 2560)
    do
      val leaf = Leaf(derivation, Randomness.Deterministic)
      val seed = Bytes.wrap(Array.fill[Byte](size)(3))
      assertEquals(leaf.publicKey(seed), Left(Failure.Malformed), s"$derivation, $size bytes")
      assertEquals(leaf.sign(seed, message), Left(Failure.Malformed), s"$derivation, $size bytes")
  }

  test("the network's FN-DSA-512 constructions keep their sizes") {
    assertEquals(Construction(KesLeaf.FnDsa512, Form.Plain).signatureSize, 2780)
    assertEquals(Construction(KesLeaf.FnDsa512, Form.HashedCompact).signatureSize, 1755)
  }
