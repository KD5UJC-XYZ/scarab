// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import munit.{CatsEffectSuite, ScalaCheckSuite}
import org.scalacheck.{Gen, Prop}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.crypto.pq.{PqAlgorithm, PqShim, PqShimLibrary, VrfParamsSeed}

/** [[Lav]] against the C reference's known answers that gouroboros 21e6ecb575 checks its port with
  * (`internal/lav/testdata/lav-kats.rsp`, `internal/core/interop_test.go:63-88`): the public
  * setup's outer matrix and a key derived under it, and the VRF's value on a message; and against
  * the library of `native/pqshim` (gouroboros's `VRFParams`): on certificates the library makes,
  * and on the same with a byte changed anywhere in the key, the message, the output or the proof,
  * or a coefficient changed in any field of the proof and the proof encoded again, the two answer
  * alike, refusals included. The library parts are skipped where it is not built.
  */
class LavSuite extends CatsEffectSuite with ScalaCheckSuite:
  import LavRing.*
  import LavSampling.*

  override def scalaCheckTestParameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(200)

  private def get[E, A](e: Either[E, A]): A = e.fold(f => fail(f.toString), identity)
  private def hex(s: String): Bytes = get(Bytes.fromHex(s))
  private def setupOf(s: String): VrfParamsSeed =
    VrfParamsSeed.fromBytes(hex(s)).getOrElse(fail("not 32 bytes"))

  /** The public devnet's setup (`PqPublicChainSuite`), and another. */
  private val setup = setupOf("d7fef62e08b9884d9a205e1586d5a1e72653e324ed7b2ab55dbefbd8c87796ed")
  private val other = setupOf("00" * 32)

  private val network = ResourceSuiteLocalFixture("pq-library", PqShimLibrary.network(setup))
  private val otherNetwork =
    ResourceSuiteLocalFixture("pq-library-other", PqShimLibrary.network(other))
  override def munitFixtures = List(network, otherNetwork)

  private def library: PqShim.Network =
    assume(PqShimLibrary.present, s"${PqShimLibrary.path} is not built")
    network().fold(why => fail(why.toString), identity)

  private lazy val jvm = JvmVerifier(setup)

  // the known answers

  /** `NewProvingKey` (`core/lav.go:64-81`), for the known answers only: the ternary secret from the
    * key seed's stream (`sampleTernary`, `random.go:80-87`), and t = round(A s).
    */
  private def keyOf(p: Lav.Params, seed: Bytes): (Vector[Poly], Vector[Poly]) =
    val (coefficients, _) =
      (0 until 40 * 32).foldLeft((Vector.empty[Long], Draw.start(Prg(seed, 0)))) {
        case ((out, d), _) =>
          val (x, next) = below(d, 1, 255)
          (out :+ (x % 3 - 1), next)
      }
    val s = coefficients.grouped(32).map(IArray.from).toVector
    val sNtt = s.map(x => toCrt(x)).map(c => c.copy(p = pNtt(c.p)))
    val t = p.a.map { row =>
      val x = crtDotNtt(row, sNtt)
      crtRound(x.copy(p = pIntt(x.p)))
    }
    (s, t)

  /** The VRF's value (`Prove`, `core/lav.go:163-169`): round(<g(msg), s>). */
  private def valueOf(s: Vector[Poly], message: Bytes): Poly =
    crtRound(crtDot(hashToCrts(40, message), s.map(x => toCrt(x))))

  private def words(polys: Seq[Poly]): Bytes =
    Bytes.wrap(polys.flatten.flatMap(x => (0 until 4).map(i => (x >>> (8 * i)).toByte)).toArray)

  /** The two distinct cases of the file (its cases 0 and 1 differ only in the proof's coins): the
    * seeds and message as written, the key as the Blake2b-256 of its 6144 bytes, the value in full.
    */
  private val known = Vector(
    (
      "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f",
      "202122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f",
      "606162636465666768696a6b6c6d6e6f707172737475767778797a7b7c7d7e7f",
      "15fc79923a28614df08d1c53d079c9a18abf320eaacb75ecb0eff60a7fe9f030",
      "1036ee2f170e9b81ff2eb21b4edc9085f29460402551bc6ab57b0d701a5d1f4d" +
        "7040ee23be01de354562ca0d09394b56704d067016ac68654b932b21fd213c3d" +
        "10b6a27dd1f03585fada7f2a60dcb24257514226c859755436699c7e820f4347" +
        "568857321a19bf6d8f271a24c7c22e5e0464012aebf4157742811382c4481076"
    ),
    (
      "808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f",
      "a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf",
      "",
      "aa192492d0b271def8a808cf29afde66ba813f587a5b90ec635b6d324a90b27e",
      "4123981153069c353863fd3a89862966a5a06c2d8b1afb14feeb398425aebe64" +
        "c855da3fae14613f91e9cd52233ca82a7556dc09bd15af6da11c97566f46a72b" +
        "d04c465e3dc363867d6fd83ed564de7744a3c97328ed550541f3b621db94495b" +
        "19baaf5f623c0d38f7155b5e1ac9946516cb632dc362824fcef32a7a438bed1d"
    )
  )

  test("the C reference's known answers: the setup, a key under it and the VRF's value") {
    known.foreach { (paramSeed, keySeed, message, keyDigest, value) =>
      val (s, t) = keyOf(Lav.Params.expand(setupOf(paramSeed)), hex(keySeed))
      assertEquals(Blake2b.hash256.hash(words(t)).hex, keyDigest, paramSeed)
      assertEquals(words(Vector(valueOf(s, hex(message)))).hex, value, paramSeed)
    }
  }

  // the library

  private def bytes(n: Int): Gen[Bytes] =
    Gen.listOfN(n, Gen.choose(Byte.MinValue, Byte.MaxValue)).map(l => Bytes.wrap(l.toArray))
  private val message: Gen[Bytes] =
    Gen.frequency(1 -> Gen.const(0), 4 -> Gen.const(32), 1 -> Gen.choose(1, 300)).flatMap(bytes)

  /** A key object, a message, and the output and proof object the library made for them. */
  final private case class Proved(key: Bytes, message: Bytes, output: Bytes, proof: Bytes)

  private def proved(shim: PqShim.Network, seed: Bytes, m: Bytes): Proved =
    val (output, proof) = get(shim.vrfProve(seed.toArray, m))
    Proved(get(shim.vrfPublicKeyObject(seed.toArray)), m, output, proof)

  /** A few certificates made once, for the properties that change them. */
  private lazy val samples: Vector[Proved] =
    Vector(0, 1, 32, 32, 32, 300).zipWithIndex.map { (size, i) =>
      proved(
        library,
        Bytes.wrap(Array.fill[Byte](32)((i + 1).toByte)),
        Bytes.wrap(Array.fill[Byte](size)(i.toByte))
      )
    }

  private def both(shim: PqShim.Network, p: Proved) =
    (
      jvm.vrfVerify(p.key, p.message, p.output, p.proof),
      shim.vrfVerify(p.key, p.message, p.output, p.proof)
    )

  property("a certificate the library made verifies in both") {
    val shim = library
    Prop.forAll(bytes(32), message) { (seed, m) =>
      val (ours, theirs) = both(shim, proved(shim, seed, m))
      assertEquals(theirs, Right(true))
      assertEquals(ours, Right(true))
    }
  }

  test("a proof decodes and encodes back to its bytes") {
    samples.foreach { p =>
      val body = p.proof.drop(4)
      assertEquals(LavProof.decode(body).map(_.encoded), Some(body))
    }
  }

  /** One byte of `of` changed by a non-zero `xor`, at any position, header bytes included. */
  private def changed(of: Bytes): Gen[Bytes] =
    if of.isEmpty then Gen.const(Bytes.wrap(Array[Byte](0)))
    else
      for
        at <- Gen.oneOf(Gen.choose(0, math.min(of.size, 64) - 1), Gen.choose(0, of.size - 1))
        xor <- Gen.choose(1, 255)
      yield of.take(at) ++ Bytes.wrap(Array((of.lift(at).fold(0)(_ ^ xor)).toByte)) ++ of.drop(
        at + 1
      )

  property("a byte changed in the key, the message, the output or the proof: the same answer") {
    val shim = library
    val cases = for
      p <- Gen.oneOf(samples)
      c <- Gen.oneOf(
        changed(p.key).map(k => p.copy(key = k)),
        changed(p.message).map(m => p.copy(message = m)),
        changed(p.output).map(o => p.copy(output = o)),
        changed(p.proof).map(pr => p.copy(proof = pr))
      )
    yield c
    Prop.forAll(cases) { c =>
      val (ours, theirs) = both(shim, c)
      assertEquals(ours, theirs)
      assertNotEquals(ours, Right(true))
    }
  }

  /** Where each field of the wire starts among its 81 polynomials, its size and its code's bound.
    */
  private val fields: Vector[(String, Int, Int, Int, Long)] = Vector(
    ("c", 0, 1, 32, 16L),
    ("z", 1, 40, 32, LavProof.PhiEtaBound),
    ("f", 41, 1, 32, LavProof.PhiEtaMBound),
    ("t0", 42, 7, 128, QHat - 1),
    ("t", 49, 6, 128, QHat - 1),
    ("tn", 55, 3, 128, QHat - 1),
    ("h", 58, 1, 128, QHat - 1),
    ("inner z", 59, 22, 128, 32767L)
  )

  property("a coefficient changed in any field of the proof, encoded again: the same answer") {
    val shim = library
    val cases = for
      p <- Gen.oneOf(samples)
      (name, start, polys, size, bound) <- Gen.oneOf(fields)
      poly <- Gen.choose(start, start + polys - 1)
      at <- Gen.choose(0, size - 1)
      change <- Gen.oneOf[Long => Long](
        _ + 1,
        _ - 1,
        x => -x,
        _ => 0L,
        _ => bound,
        _ => -bound,
        _ => bound + 1,
        _ => -bound - 1
      )
    yield (p, name, poly, at, change)
    Prop.forAll(cases) { (p, name, poly, at, change) =>
      val decoded = LavProof.decode(p.proof.drop(4)).getOrElse(fail("the sample does not decode"))
      val wire = decoded.wire
      val mutated = wire.updated(poly, wire(poly).updated(at, change(wire(poly)(at))))
      val proof = p.proof.take(4) ++ LavProof.encode(decoded.seed, mutated)
      val (ours, theirs) = both(shim, p.copy(proof = proof))
      assertEquals(ours, theirs, s"$name polynomial $poly coefficient $at")
    }
  }

  test("a seed changed, a byte more or less, or another setup: the same answer, never true") {
    val shim = library
    val theOther = otherNetwork().fold(why => fail(why.toString), identity)
    val otherJvm = JvmVerifier(other)
    samples.foreach { p =>
      val decoded = LavProof.decode(p.proof.drop(4)).getOrElse(fail("the sample does not decode"))
      val seed =
        decoded.seed.take(31) ++ Bytes.wrap(Array((decoded.seed.lift(31).fold(0)(_ ^ 1)).toByte))
      List(
        p.copy(proof = p.proof.take(4) ++ LavProof.encode(seed, decoded.wire)),
        p.copy(proof = p.proof ++ Bytes.wrap(Array[Byte](0))),
        p.copy(proof = p.proof.take(p.proof.size - 1)),
        p.copy(output = p.output ++ Bytes.wrap(Array[Byte](0))),
        p.copy(output = p.output.take(127))
      ).foreach { c =>
        val (ours, theirs) = both(shim, c)
        assertEquals(ours, theirs)
        assertNotEquals(ours, Right(true))
      }
      assertEquals(theOther.vrfVerify(p.key, p.message, p.output, p.proof), Right(false))
      assertEquals(otherJvm.vrfVerify(p.key, p.message, p.output, p.proof), Right(false))
    }
  }

  test(
    "a key, proof or output that is not LaV's, or a coefficient of p or more: malformed in both"
  ) {
    val shim = library
    val p = samples.headOption.getOrElse(fail("no sample"))
    def header(alg: PqAlgorithm, kind: Int, body: Bytes) =
      Bytes.wrap(Array[Byte](1, (alg.id >> 8).toByte, alg.id.toByte, kind.toByte)) ++ body
    // p, 0x88000001, little-endian
    val atP = Bytes.wrap(Array[Byte](0x01, 0x00, 0x00, 0x88.toByte))
    List(
      p.copy(key = header(PqAlgorithm.FnDsa512, 1, p.key.drop(4).take(897))),
      p.copy(key = header(PqAlgorithm.LaV128Fs, 3, p.key.drop(4))),
      p.copy(proof = header(PqAlgorithm.LaV128Fs, 2, p.proof.drop(4))),
      p.copy(proof = header(PqAlgorithm.FnDsa512VoteList, 2, p.proof.drop(4))),
      p.copy(key = p.key.take(4) ++ atP ++ p.key.drop(8)),
      p.copy(output = p.output.take(124) ++ atP),
      p.copy(proof =
        p.proof.take(4) ++ Bytes.wrap(
          "LaVF\u0002".getBytes(java.nio.charset.StandardCharsets.US_ASCII)
        ) ++ p.proof.drop(9)
      )
    ).foreach { c =>
      val (ours, theirs) = both(shim, c)
      assertEquals(theirs, Left(PqShim.Failure.Malformed))
      assertEquals(ours, Left(PqShim.Failure.Malformed))
    }
  }
