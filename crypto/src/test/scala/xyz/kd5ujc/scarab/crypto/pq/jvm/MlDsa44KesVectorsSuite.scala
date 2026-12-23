// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import cats.effect.IO
import io.circe.parser
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{
  GouroborosMlDsaKesVectors,
  PqKesKey,
  PqKesScheme,
  PqObject,
  PqShim
}
import xyz.kd5ujc.scarab.crypto.pq.GouroborosMlDsaKesVectors.{Scheme, Verdict}
import xyz.kd5ujc.scarab.crypto.pq.jvm.MlDsa44Kes.{Derivation, Leaf, Randomness}
import xyz.kd5ujc.scarab.crypto.pq.jvm.SumKes.Construction

/** The JVM's KES keys of the two ML-DSA-44 schemes of a post-quantum genesis ([[JvmKesKey]] over
  * [[KesLeafSigner.MlDsa44]]) against the vectors gouroboros v0.227.4 writes
  * ([[GouroborosMlDsaKesVectors]]): from each public seed the same root, at every one of the 64
  * periods the same data, the same signature object (ML-DSA-44 signs deterministically) and the
  * same key file; the same key read back from its data at a period; gouroboros's signatures
  * verified by the JVM's verifier; and on every edit of them, gouroboros's verdict. The other
  * direction, signatures the JVM makes verified by gouroboros, is `MlDsaKesCrossCheck` in `tools`.
  */
class MlDsa44KesVectorsSuite extends CatsEffectSuite:
  private val vectors = GouroborosMlDsaKesVectors
  private val calls = new JvmCalls

  private def made[A](e: Either[PqKesKey.Failure, A]): A = e.fold(f => fail(f.toString), identity)

  private def sha256(b: Bytes): Bytes =
    Bytes.wrap(MessageDigest.getInstance("SHA-256").digest(b.toArray))

  /** The CBOR of the key file the key writes, and its `type` and `description`. */
  private def keyFile(key: JvmKesKey): (String, String, Bytes) =
    val text = key.envelope { buffer =>
      val out = new Array[Byte](buffer.remaining)
      buffer.get(out)
      new String(out, StandardCharsets.UTF_8)
    }
    val json = parser.parse(text).fold(e => fail(e.toString), identity).hcursor
    def field(name: String) = json.get[String](name).fold(e => fail(e.toString), identity)
    (
      field("type"),
      field("description"),
      Bytes.fromHex(field("cborHex")).fold(e => fail(e.toString), identity)
    )

  private def withLeaf(name: String)(body: FnDsaLeafSigner => Unit)(using munit.Location): Unit =
    test(name)(FnDsaLeafSigner.Jvm.make[IO].flatMap(leaf => IO.blocking(body(leaf))))

  test("the vectors: both schemes, two keys each, 64 periods, five full signatures, 19 edits") {
    assertEquals(vectors.gouroboros, "v0.227.4-0.20261222175140-30d54e0c51e9")
    assertEquals(vectors.keyFileType, PqKesKey.EnvelopeType)
    assertEquals(
      vectors.schemes.map(_.scheme).toSet,
      Set(PqKesScheme.Sum6MlDsa44, PqKesScheme.HashedCompactSum6MlDsa44)
    )
    vectors.schemes.foreach { s =>
      val clue = s.scheme.toString
      assertEquals(s.keys.size, 2, clue)
      assert(s.keys.forall(_.periods.map(_.period) == (0 until 64).toVector), clue)
      assertEquals(s.keys.head.signatures.keySet, Set(0, 1, 31, 32, 63), clue)
      assertEquals(s.tampered.size, 19, clue)
    }
  }

  test("each scheme's identifier and sizes are gouroboros's") {
    vectors.schemes.foreach { s =>
      val clue = s.scheme.toString
      assertEquals(s.scheme.algorithm.id, s.algorithm, clue)
      assertEquals(s.verificationKeySize, 32, clue)
      assertEquals(PqKesKey.keyBytes(s.scheme), s.secretKeySize, clue)
      s.keys.head.signatures.values.foreach { signature =>
        assertEquals(signature.size, PqObject.HeaderSize + s.signatureSize, clue)
      }
    }
  }

  withLeaf(
    "from each seed, at every period, the root, the data, the signature and the key file are gouroboros's"
  ) { leaf =>
    for
      s <- vectors.schemes
      (k, index) <- s.keys.zipWithIndex
    do
      val key = made(JvmKesKey.generated(calls, leaf, s.scheme, k.seed))
      assertEquals(key.verificationKey, k.root, s"${s.scheme}, key $index: the root")
      k.periods.foreach { p =>
        val clue = s"${s.scheme}, key $index, period ${p.period}"
        assertEquals(key.period, p.period, clue)
        assertEquals(sha256(key.toBytes), p.data, s"$clue: the data")
        val signature = made(key.sign(vectors.message))
        assertEquals(sha256(signature), p.signature, s"$clue: the signature object")
        k.signatures.get(p.period).foreach(theirs => assertEquals(signature, theirs, clue))
        val (kind, description, cbor) = keyFile(key)
        assertEquals(kind, vectors.keyFileType, clue)
        assertEquals(description, vectors.keyFileDescription, clue)
        assertEquals(sha256(cbor), p.keyFile, s"$clue: the key file")
        if p.period < 63 then assertEquals(key.evolveTo(p.period + 1), Right(()), clue)
      }
      assertEquals(key.evolveTo(64), Left(PqKesKey.Failure.PeriodOutOfRange(64)))
  }

  withLeaf("a key read from its data at a period has gouroboros's root and signs as gouroboros's") {
    leaf =>
      for
        s <- vectors.schemes
        k = s.keys.head
        (period, theirs) <- k.signatures.toVector.sortBy(_._1)
      do
        val clue = s"${s.scheme}, period $period"
        val evolved = made(JvmKesKey.generated(calls, leaf, s.scheme, k.seed))
        assertEquals(evolved.evolveTo(period), Right(()), clue)
        val data = evolved.toBytes
        assertEquals(sha256(data), k.periods(period).data, clue)
        val read = made(JvmKesKey.stored(calls, leaf, s.scheme, period, data.toArray))
        assertEquals(read.verificationKey, k.root, clue)
        assertEquals(read.period, period, clue)
        assertEquals(made(read.sign(vectors.message)), theirs, clue)
        // the data of the other ML-DSA-44 scheme, or of none, are refused
        assertEquals(
          JvmKesKey.stored(calls, leaf, s.scheme, period, data.toArray.dropRight(1)).left.toOption,
          Some(PqKesKey.Failure.KeyLength(data.size - 1, s.secretKeySize)),
          clue
        )
  }

  test("gouroboros's signatures verify at their periods, under their roots, over their message") {
    for
      s <- vectors.schemes
      k = s.keys.head
      (period, signature) <- k.signatures
    do
      val clue = s"${s.scheme}, period $period"
      assertEquals(
        Signatures.kesVerifyObject(k.root, period.toLong, vectors.message, signature),
        Right(true),
        clue
      )
      assertEquals(
        Signatures.kesVerifyObject(k.root, period.toLong, vectors.otherMessage, signature),
        Right(false),
        clue
      )
  }

  test("every edit gouroboros verified is answered as gouroboros answered it") {
    vectors.schemes.foreach { s =>
      s.tampered.foreach { t =>
        assertEquals(verdict(s, t), t.verdict, s"${s.scheme}: ${t.description}")
      }
    }
  }

  test("the edits cover each of gouroboros's verdicts") {
    vectors.schemes.foreach { s =>
      assertEquals(
        s.tampered.map(_.verdict).toSet,
        Set(Verdict.Valid, Verdict.Invalid, Verdict.Malformed),
        s.scheme.toString
      )
    }
  }

  test("the JVM's ML-DSA-44 leaf is MlDsa44Kes's of the seed itself, signing deterministically") {
    val reference = Leaf(Derivation.Direct, Randomness.Deterministic)
    vectors.schemes.foreach { s =>
      val construction = Construction.of(s.scheme)
      val seed = s.keys.head.seed
      assertEquals(
        MlDsa44Kes.rootOf(construction.form, reference, seed),
        Right(s.keys.head.root),
        s.scheme.toString
      )
    }
    val seed = vectors.schemes.head.keys.head.seed
    val ours = KesLeafSigner.MlDsa44.publicKey(seed.toArray).toOption
    assertEquals(ours, reference.publicKey(seed).toOption)
    assertEquals(ours.map(_.size), Some(1312))
  }

  test("the JVM's ML-DSA-44 leaf refuses a seed of another size than 32 bytes, as gouroboros's") {
    val message = Bytes.wrap(Array.fill[Byte](10)(1))
    List(0, 16, 31, 33, 64, 2560).foreach { size =>
      val refused = Left(PqKesKey.Failure.KeyLength(size, 32))
      val seed = Array.fill[Byte](size)(3)
      assertEquals(KesLeafSigner.MlDsa44.publicKey(seed), refused, s"publicKey, $size bytes")
      assertEquals(KesLeafSigner.MlDsa44.expand(seed).map(_.verifying), refused, s"expand, $size")
      assertEquals(
        KesLeafSigner.MlDsa44.sign(new KesLeafSigner.Expanded(seed, Bytes.empty), message),
        refused,
        s"sign, $size bytes"
      )
    }
  }

  private def verdict(s: Scheme, t: GouroborosMlDsaKesVectors.Tampered): Verdict =
    val signature = s.keys.head.signatures(t.signaturePeriod)
    val message = if t.otherMessage then vectors.otherMessage else vectors.message
    val edited = t.edit.of(signature)
    Signatures.kesVerifyObject(s.keys(t.rootOfKey).root, t.verifyPeriod, message, edited) match
      case Right(true)                    => Verdict.Valid
      case Right(false)                   => Verdict.Invalid
      case Left(PqShim.Failure.Malformed) => Verdict.Malformed
      case Left(other)                    => fail(s"${t.description}: $other")
