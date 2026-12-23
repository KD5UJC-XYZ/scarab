// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import munit.{CatsEffectSuite, ScalaCheckSuite}
import org.scalacheck.{Gen, Prop}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{
  GouroborosMlDsaKesVectors,
  PqAlgorithm,
  PqKesScheme,
  PqShim,
  PqShimLibrary,
  ShimInputs,
  VrfParamsSeed
}

/** [[Signatures]] against the library of `native/pqshim` (gouroboros 21e6ecb575 with go-fn-dsa
  * v0.3.0, circl v1.6.5 and Go's `crypto/mldsa`): on signatures the library makes, of every
  * signature scheme and both KES forms over FN-DSA-512, and on the same with a byte changed
  * anywhere in the key, the message or the signature, or another period, the two answer alike,
  * refusals included. The inputs on which they differ by construction are pinned: a signature whose
  * compressed data runs past the buffer, which the library gives no verdict on, which
  * [[Signatures]] refuses, and which the library's network verifier refuses before the library sees
  * it; and a KES signature over ML-DSA-44, which the library refuses as malformed and the JVM
  * verifies. Skipped where the library is not built.
  */
class ShimDifferentialSuite extends CatsEffectSuite with ScalaCheckSuite:
  import PqShim.Failure

  override def scalaCheckTestParameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(300)

  private val network = ResourceSuiteLocalFixture(
    "pq-library",
    PqShimLibrary.network(
      VrfParamsSeed.fromBytes(Bytes.wrap(new Array[Byte](32))).getOrElse(fail("not 32 bytes"))
    )
  )
  override def munitFixtures = List(network)

  private def library: PqShim.Network =
    assume(PqShimLibrary.present, s"${PqShimLibrary.path} is not built")
    network().fold(why => fail(why.toString), identity)

  private def get[A](e: Either[Failure, A]): A = e.fold(f => fail(f.toString), identity)
  private def bytes(n: Int): Gen[Bytes] =
    Gen.listOfN(n, Gen.choose(Byte.MinValue, Byte.MaxValue)).map(l => Bytes.wrap(l.toArray))
  private val message: Gen[Bytes] =
    Gen
      .frequency(1 -> Gen.const(0), 3 -> Gen.choose(1, 300), 1 -> Gen.choose(1000, 3000))
      .flatMap(bytes)

  /** One byte of `of` changed by a non-zero `xor`, at any position, header bytes included. */
  private def changed(of: Bytes): Gen[Bytes] =
    if of.isEmpty then Gen.const(Bytes.wrap(Array[Byte](0)))
    else
      for
        at <- Gen.choose(0, of.size - 1)
        xor <- Gen.choose(1, 255)
      yield of.take(at) ++ Bytes.wrap(Array((of.lift(at).fold(0)(_ ^ xor)).toByte)) ++ of.drop(
        at + 1
      )

  private val schemes: Vector[(PqAlgorithm, Int)] = Vector(
    PqAlgorithm.MlDsa44 -> 32,
    PqAlgorithm.MlDsa65 -> 32,
    PqAlgorithm.MlDsa87 -> 32,
    PqAlgorithm.SlhDsaSha2128s -> 48,
    PqAlgorithm.FnDsa512 -> 32
  )

  /** A key, message and signature the library made. */
  final private case class Signed(
      algorithm: PqAlgorithm,
      key: Bytes,
      message: Bytes,
      signature: Bytes
  )

  private def signed(shim: PqShim.Network, algorithm: PqAlgorithm, seed: Bytes, m: Bytes): Signed =
    Signed(
      algorithm,
      get(shim.shim.publicKeyObject(algorithm, seed)),
      m,
      get(shim.shim.signObject(algorithm, seed, m))
    )

  /** The library's operation of the same work as each of the JVM's verifications. */
  private val sameWork: Map[JvmOperation, PqShim.Operation] = Map(
    JvmOperation.VerifyMlDsa44 -> PqShim.Operation.VerifyMlDsa44,
    JvmOperation.VerifyFnDsa512 -> PqShim.Operation.VerifyFnDsa512,
    JvmOperation.VerifyOther -> PqShim.Operation.VerifyOther,
    JvmOperation.KesVerify -> PqShim.Operation.KesVerify,
    JvmOperation.VrfVerify -> PqShim.Operation.VrfVerify
  )

  test("the JVM counts each verification under the operation the library counts it under") {
    import cats.effect.IO
    import cats.syntax.all.*
    val shim = library
    val jvm =
      JvmVerifier(VrfParamsSeed.fromBytes(Bytes.wrap(new Array[Byte](32))).getOrElse(fail("")))
    val made = schemes.map((algorithm, n) =>
      signed(shim, algorithm, Bytes.wrap(Array.fill[Byte](n)(3)), Bytes.wrap(Array[Byte](1, 2)))
    )
    // the keys of every scheme, and keys too short, of another version or naming no scheme
    val keys = made.map(_.key) ++ Vector(
      Bytes.empty,
      Bytes.wrap(Array[Byte](1)),
      Bytes.wrap(Array[Byte](1, 0)),
      Bytes.wrap(Array[Byte](1, 0, 1)),
      Bytes.wrap(Array[Byte](9, 0xf0.toByte, 1, 1)),
      Bytes.wrap(Array[Byte](1, 0x7f, 0x7f, 1))
    )
    def counted[A](call: => A): IO[(Map[PqShim.Operation, Long], Map[JvmOperation, Long])] =
      def read = (shim.shim.stats[IO], jvm.calls.stats[IO]).tupled
      for
        before <- read
        _ <- IO(call)
        after <- read
      yield
        val (b, a) = (get(before._1), get(after._1))
        (
          a.zip(b).map((x, y) => x.operation -> (x.calls - y.calls)).toMap.filter(_._2 != 0),
          after._2.zip(before._2).map((x, y) => x._1 -> (x._2 - y._2)).toMap.filter(_._2 != 0)
        )
    def same(what: String)(delta: (Map[PqShim.Operation, Long], Map[JvmOperation, Long])) =
      val (library, ours) = delta
      assertEquals(ours.values.toList, List(2L), what)
      assertEquals(ours.map((op, n) => sameWork(op) -> n), library.map((op, n) => op -> n), what)
    val signature = made(0).signature
    val (root, kes) =
      get(
        shim.shim.kesSignAt(
          PqKesScheme.Sum6FnDsa512,
          Bytes.wrap(Array.fill[Byte](32)(4)),
          1L,
          made(0).message
        )
      )
    for
      _ <- keys.traverse_(key =>
        counted {
          shim.shim.verifyObject(key, made(0).message, signature)
          jvm.verifyObject(key, made(0).message, signature)
          shim.shim.verifyObject(key, made(0).message, signature)
          jvm.verifyObject(key, made(0).message, signature)
        }.map(same(key.hex))
      )
      _ <- counted {
        (1 to 2).foreach { _ =>
          shim.shim.kesVerifyObject(root, 1L, made(0).message, kes)
          jvm.kesVerifyObject(root, 1L, made(0).message, kes)
        }
      }.map(same("KES"))
      _ <- counted {
        (1 to 2).foreach { _ =>
          shim.vrfVerify(Bytes.empty, made(0).message, Bytes.empty, Bytes.empty)
          jvm.vrfVerify(Bytes.empty, made(0).message, Bytes.empty, Bytes.empty)
        }
      }.map(same("VRF"))
    yield ()
  }

  /** The verdicts of both on one input, the library's raw, not through the network verifier that
    * answers some inputs before it. An input the network verifier answers itself
    * ([[ShimInputs.signatureRunsPastEnd]]) is not given to the library: there the JVM's verdict is
    * compared with that answer, and the library's is pinned by the test of such inputs below.
    */
  private def both(shim: PqShim.Network, key: Bytes, m: Bytes, signature: Bytes) =
    val guarded = ShimInputs.signatureRunsPastEnd(key, signature)
    (
      Signatures.verifyObject(key, m, signature),
      if guarded then Right(false) else shim.shim.verifyObject(key, m, signature)
    )

  property("a signature the library makes, of any scheme, verifies in both") {
    val shim = library
    // SLH-DSA signs slowly: it is in the mix, at a tenth of the weight
    val algorithm =
      Gen.frequency(
        schemes.map((a, n) => (if a == PqAlgorithm.SlhDsaSha2128s then 1 else 10) -> (a, n))*
      )
    Prop.forAllNoShrink(algorithm.flatMap((a, n) => bytes(n).map((a, _))), message) {
      case ((a, seed), m) =>
        val s = signed(shim, a, seed, m)
        assertEquals(both(shim, s.key, m, s.signature), (Right(true), Right(true)), a.toString)
    }
  }

  /** Signatures of every scheme over fixed seeds, made once: the changes below are of these. */
  private lazy val made: Vector[Signed] =
    val shim = library
    schemes.flatMap((a, n) =>
      (1 to (if a == PqAlgorithm.SlhDsaSha2128s then 2 else 4)).map(i =>
        signed(
          shim,
          a,
          Bytes.wrap(Array.fill(n)(i.toByte)),
          Bytes.wrap(Array.fill(40 * i)(0x5a.toByte))
        )
      )
    )

  property("a byte changed in the key, the message or the signature: the same answer from both") {
    val shim = library
    val input = Gen
      .oneOf(made)
      .flatMap(s =>
        Gen.oneOf(
          changed(s.key).map(k => (s, k, s.message, s.signature)),
          changed(s.message).map(m => (s, s.key, m, s.signature)),
          changed(s.signature).map(g => (s, s.key, s.message, g))
        )
      )
    Prop.forAllNoShrink(input) { (s, k, m, g) =>
      val (jvm, lib) = both(shim, k, m, g)
      assertEquals(jvm, lib, s"${s.algorithm}")
    }
  }

  property("a key of one scheme and a signature of another: malformed in both") {
    val shim = library
    Prop.forAllNoShrink(Gen.oneOf(made), Gen.oneOf(made)) { (a, b) =>
      val (jvm, lib) = both(shim, a.key, a.message, b.signature)
      assertEquals(jvm, lib)
      if a.algorithm != b.algorithm then assertEquals(jvm, Left(Failure.Malformed))
    }
  }

  /** KES signatures of both forms the library made at three periods, once, of the schemes it
    * computes: those over ML-DSA-44 it refuses (below), and gouroboros v0.227.4's vectors check the
    * JVM's ([[MlDsa44KesVectorsSuite]]).
    */
  private lazy val kes: Vector[(PqKesScheme, Long, Bytes, Bytes, Bytes)] =
    val shim = library
    for
      scheme <- PqKesScheme.values.toVector.filter(PqShim.computes)
      period <- Vector(0L, 37L, 63L)
    yield
      val m = Bytes.wrap(Array.fill(1200)(period.toByte))
      val (root, signature) =
        get(shim.shim.kesSignAt(scheme, Bytes.wrap(Array.fill(32)(9.toByte)), period, m))
      (scheme, period, root, m, signature)

  property("KES, both forms: the library's signatures, and with a byte or the period changed") {
    val shim = library
    // (scheme, the period it was signed at, root, period, message, signature, whether unchanged)
    val input = Gen
      .oneOf(kes)
      .flatMap((scheme, period, root, m, g) =>
        Gen
          .frequency(
            1 -> Gen.const((root, period, m, g, true)),
            2 -> changed(root).map(r => (r, period, m, g, false)),
            2 -> Gen.oneOf(-1L, 64L, Long.MaxValue, Long.MinValue).map(p => (root, p, m, g, false)),
            2 -> Gen.choose(0L, 63L).map(p => (root, p, m, g, p == period)),
            2 -> changed(m).map(c => (root, period, c, g, false)),
            6 -> changed(g).map(c => (root, period, m, c, false))
          )
          .map(i => (scheme, period, i))
      )
    Prop.forAllNoShrink(input) { case (scheme, signedAt, (r, p, m, g, unchanged)) =>
      val jvm = Signatures.kesVerifyObject(r, p, m, g)
      // the library raw, as in `both`, except on the input its network verifier answers itself
      val lib =
        if ShimInputs.kesLeafRunsPastEnd(g) then Right(false)
        else shim.shim.kesVerifyObject(r, p, m, g)
      assertEquals(jvm, lib, s"$scheme signed at $signedAt, at $p")
      if unchanged then assertEquals(jvm, Right(true), s"$scheme at $p")
    }
  }

  test("a signature whose compressed data runs past the buffer: the library has no verdict") {
    val shim = library
    val s =
      made.find(_.algorithm == PqAlgorithm.FnDsa512).getOrElse(fail("no FN-DSA-512 signature"))
    val past = s.signature.take(4) ++ CompressedEncoding.runningPastEnd(s.signature.drop(4))
    assertEquals(shim.shim.verifyObject(s.key, s.message, past), Left(Failure.Panicked))
    assertEquals(shim.verifyObject(s.key, s.message, past), Right(false))
    assertEquals(Signatures.verifyObject(s.key, s.message, past), Right(false))
    // the library answers the next call as before
    assertEquals(shim.shim.verifyObject(s.key, s.message, s.signature), Right(true))
  }

  test(
    "a KES signature over ML-DSA-44, which the library does not compute: malformed in the library " +
      "and its network verifier, even where its first bytes would run past the buffer as FN-DSA's"
  ) {
    val shim = library
    GouroborosMlDsaKesVectors.schemes.foreach { s =>
      assert(!PqShim.computes(s.scheme), s"${s.scheme}")
      val key = s.keys.head
      key.signatures.foreach { (period, g) =>
        val m = GouroborosMlDsaKesVectors.message
        val clue = s"${s.scheme} at $period"
        assertEquals(Signatures.kesVerifyObject(key.root, period, m, g), Right(true), clue)
        assertEquals(
          shim.shim.kesVerifyObject(key.root, period, m, g),
          Left(Failure.Malformed),
          clue
        )
        assertEquals(shim.kesVerifyObject(key.root, period, m, g), Left(Failure.Malformed), clue)
        // the bytes an FN-DSA-512 leaf signature would take, made to run past its buffer: not the
        // network verifier's FN-DSA check, which answers false without the library, but the
        // library's refusal of the scheme
        val past =
          g.take(4) ++ CompressedEncoding.runningPastEnd(g.drop(4).take(666)) ++ g.drop(4 + 666)
        assert(FnDsa512.compressedRunsPastEnd(past.drop(4).take(FnDsa512.SignatureSize)), clue)
        assert(!ShimInputs.kesLeafRunsPastEnd(past), clue)
        assertEquals(shim.kesVerifyObject(key.root, period, m, past), Left(Failure.Malformed), clue)
        assertEquals(Signatures.kesVerifyObject(key.root, period, m, past), Right(false), clue)
      }
    }
  }

  test("a KES signature whose leaf signature runs past the buffer, in both forms: likewise") {
    val shim = library
    kes.filter(_._2 == 37L).foreach { (scheme, period, root, m, g) =>
      val past =
        g.take(4) ++ CompressedEncoding.runningPastEnd(g.drop(4).take(666)) ++ g.drop(4 + 666)
      assertEquals(
        shim.shim.kesVerifyObject(root, period, m, past),
        Left(Failure.Panicked),
        s"$scheme"
      )
      assertEquals(shim.kesVerifyObject(root, period, m, past), Right(false), s"$scheme")
      assertEquals(Signatures.kesVerifyObject(root, period, m, past), Right(false), s"$scheme")
      assertEquals(shim.shim.kesVerifyObject(root, period, m, g), Right(true), s"$scheme")
    }
  }
