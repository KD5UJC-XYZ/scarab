// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq

import java.nio.file.{Files, Path}
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import cats.mtl.Handle
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.codec.Bytes

/** The library of `native/pqshim` through [[PqShim]]. The tests that call it are skipped where it
  * is not built: it is read from `SCARAB_PQSHIM`, or from where `native/pqshim/build.sh` leaves it.
  */
object PqShimLibrary:
  val path: Path =
    Path.of(sys.env.getOrElse("SCARAB_PQSHIM", "native/pqshim/target/libpqshim.so"))
  def present: Boolean = Files.isRegularFile(path)

  /** The library, loaded and checked; a second load of the path finds the same library. */
  def loaded: IO[Either[PqShim.Unavailable, PqShim]] = PqShim.loadEither[IO](path)

  /** Why a test has no library bound to a VRF setup. */
  enum NoNetwork:
    case NotLoaded(why: PqShim.Unavailable)
    case NoSetup(why: PqShim.Failure)

  /** The library bound to the VRF setup of `setup`, or why there is none. */
  def network(setup: VrfParamsSeed): Resource[IO, Either[NoNetwork, PqShim.Network]] =
    Resource
      .eval(loaded)
      .flatMap(
        _.fold(
          why => Resource.pure(Left(NoNetwork.NotLoaded(why))),
          _.network[IO](setup).map(_.leftMap(NoNetwork.NoSetup(_)))
        )
      )

class PqShimSuite extends CatsEffectSuite:
  import PqShim.{Failure, Unavailable}

  test(
    "a result code is a verdict, a refusal of the input, or a defect: a panic is never a verdict"
  ) {
    assertEquals(PqShim.verdict(1L), Right(true))
    assertEquals(PqShim.verdict(0L), Right(false))
    assertEquals(PqShim.verdict(-1L), Left(Failure.Malformed))
    assertEquals(PqShim.verdict(-3L), Left(Failure.Panicked))
    assertEquals(PqShim.refusal(-3L), Failure.Panicked)
    for code <- Vector(-2L, -4L, 2L, Long.MinValue) do
      assertEquals(PqShim.verdict(code), Left(Failure.UnexpectedResult(code)))
  }

  private def withShim(name: String)(body: PqShim => Unit)(using munit.Location): Unit =
    test(name) {
      assume(PqShimLibrary.present, s"${PqShimLibrary.path} is not built")
      PqShimLibrary.loaded.map(_.fold(why => fail(why.message), body))
    }

  private def bytes(n: Int, b: Int): Bytes = Bytes(Vector.fill(n)(b.toByte))
  private def get[A](e: Either[Failure, A]): A = e.fold(f => fail(f.toString), identity)

  test("a path that is no file is Missing, raised through the capability") {
    Handle
      .allow[Unavailable](
        PqShim.load[IO](Path.of("native/pqshim/no-such-library.so")).map(Right(_))
      )
      .rescue(why => IO.pure(Left(why)))
      .map(r =>
        assertEquals(r.left.toOption, Some(Unavailable.Missing("native/pqshim/no-such-library.so")))
      )
  }

  test("a file that is no library is Unloadable") {
    PqShim.loadEither[IO](Path.of("native/pqshim/shim.go")).map {
      case Left(Unavailable.Unloadable(path, _)) => assertEquals(path, "native/pqshim/shim.go")
      case other => fail(s"expected Unloadable, got ${other.left.map(_.message)}")
    }
  }

  withShim("the library loads: ABI version and known answers") { shim =>
    assertEquals(shim.abiVersion, Right(PqShim.AbiVersion))
    assertEquals(PqShim.knownAnswers(shim), Right(()))
  }

  test("the library counts its calls by operation, a verification by its key's scheme") {
    assume(PqShimLibrary.present, s"${PqShimLibrary.path} is not built")
    def calls(stats: Vector[PqShim.CallStats], operation: PqShim.Operation): Long =
      stats.filter(_.operation == operation).map(_.calls).sum
    val mlDsa44 = Cip0206Vectors.verification.filter(v =>
      PqObject.parseAs(v.publicKey, PqKind.PublicKey).map(_.algorithm) == Right(PqAlgorithm.MlDsa44)
    )
    PqShimLibrary.loaded.flatMap(_.fold(why => IO(fail(why.message)), IO.pure)).flatMap { shim =>
      for
        before <- shim.stats[IO].map(get)
        _ = mlDsa44.foreach(v => shim.verifyObject(v.publicKey, v.message, v.signature))
        after <- shim.stats[IO].map(get)
      yield
        assert(mlDsa44.nonEmpty)
        assertEquals(after.map(_.operation), PqShim.Operation.values.toVector)
        assertEquals(
          calls(after, PqShim.Operation.VerifyMlDsa44) -
            calls(before, PqShim.Operation.VerifyMlDsa44),
          mlDsa44.size.toLong
        )
        assertEquals(
          calls(after, PqShim.Operation.VrfProve),
          calls(before, PqShim.Operation.VrfProve)
        )
        assert(after.zip(before).forall((a, b) => a.nanos >= b.nanos && a.calls >= b.calls))
    }
  }

  withShim("the CIP-0206 verification vectors, as VerifyObject decides them") { shim =>
    assertEquals(Cip0206Vectors.verification.size, 16)
    Cip0206Vectors.verification.foreach { v =>
      val verdict = shim.verifyObject(v.publicKey, v.message, v.signature)
      // VerifyObject has no builtin: the one vector whose only fault is an SLH-DSA pair handed to
      // verifyMlDsaSignature verifies (gouroboros 21e6ecb575 pqcrypto/sign.go:92-110)
      val wrongBuiltinOnly =
        v.expected.isEmpty && PqObject.parse(v.publicKey).map(_.algorithm) ==
          PqObject.parseAs(v.signature, PqKind.Signature).map(_.algorithm) &&
          PqObject.parseAs(v.publicKey, PqKind.PublicKey).isRight
      val expected =
        if wrongBuiltinOnly then Right(true) else v.expected.toRight(Failure.Malformed)
      assertEquals(verdict, expected, v.description)
    }
    assertEquals(Cip0206Vectors.verification.count(_.expected.isEmpty), 3)
  }

  private val schemes: Vector[(PqAlgorithm, Int)] = Vector(
    PqAlgorithm.MlDsa44 -> 32,
    PqAlgorithm.MlDsa65 -> 32,
    PqAlgorithm.MlDsa87 -> 32,
    PqAlgorithm.SlhDsaSha2128s -> 48,
    PqAlgorithm.FnDsa512 -> 32
  )

  withShim("every signature scheme: sign, verify, and refuse a changed message, key or scheme") {
    shim =>
      val message = bytes(32, 0x5a)
      val made = schemes.map { (algorithm, seedSize) =>
        val key = get(shim.publicKeyObject(algorithm, bytes(seedSize, 7)))
        val signature = get(shim.signObject(algorithm, bytes(seedSize, 7), message))
        assertEquals(PqObject.signaturePublicKey(key).map(_.algorithm), Some(algorithm))
        assertEquals(PqObject.signature(signature).map(_.algorithm), Some(algorithm))
        assertEquals(shim.verifyObject(key, message, signature), Right(true), s"$algorithm")
        assertEquals(
          shim.verifyObject(key, bytes(32, 0x5b), signature),
          Right(false),
          s"$algorithm"
        )
        val otherKey = get(shim.publicKeyObject(algorithm, bytes(seedSize, 8)))
        assertEquals(shim.verifyObject(otherKey, message, signature), Right(false), s"$algorithm")
        assertEquals(
          shim.publicKeyObject(algorithm, bytes(seedSize + 1, 7)),
          Left(Failure.Malformed),
          s"$algorithm"
        )
        (key, signature)
      }
      val (fnKey, _) = made(4)
      val (_, mlSignature) = made(0)
      assertEquals(shim.verifyObject(fnKey, message, mlSignature), Left(Failure.Malformed))
      assertEquals(shim.verifyObject(bytes(32, 1), message, bytes(64, 2)), Left(Failure.Malformed))
      assertEquals(
        shim.verifyObject(Bytes.empty, Bytes.empty, Bytes.empty),
        Left(Failure.Malformed)
      )
      assertEquals(
        shim.publicKeyObject(PqAlgorithm.LaV128Fs, bytes(32, 7)),
        Left(Failure.Malformed)
      )
  }

  withShim("KES: a signature verifies at its period under its root key only") { shim =>
    val message = bytes(100, 3)
    val (root, signature) =
      get(shim.kesSignAt(PqKesScheme.Sum6FnDsa512, bytes(32, 9), 3L, message))
    assertEquals(root.size, 32)
    assertEquals(
      PqObject.kesSignature(signature).map(_.algorithm),
      Some(PqAlgorithm.Sum6KesFnDsa512)
    )
    assertEquals(signature.size, 2784)
    assertEquals(shim.kesVerifyObject(root, 3L, message, signature), Right(true))
    assertEquals(shim.kesVerifyObject(root, 2L, message, signature), Right(false))
    assertEquals(shim.kesVerifyObject(root, 64L, message, signature), Right(false))
    assertEquals(shim.kesVerifyObject(root, 3L, bytes(100, 4), signature), Right(false))
    assertEquals(shim.kesVerifyObject(bytes(32, 0), 3L, message, signature), Right(false))
    assertEquals(shim.kesVerifyObject(root, 3L, message, bytes(448, 0)), Left(Failure.Malformed))
    // a signature object that is not a KES signature
    val plain = get(shim.signObject(PqAlgorithm.FnDsa512, bytes(32, 7), message))
    assertEquals(shim.kesVerifyObject(root, 3L, message, plain), Left(Failure.Malformed))
  }

  withShim("KES: the hashed compact scheme signs 1755 bytes under another root key") { shim =>
    val message = bytes(100, 3)
    val seed = bytes(32, 9)
    val (root, signature) =
      get(shim.kesSignAt(PqKesScheme.HashedCompactSum6FnDsa512, seed, 3L, message))
    val (plainRoot, _) = get(shim.kesSignAt(PqKesScheme.Sum6FnDsa512, seed, 3L, message))
    assertEquals(
      PqObject.kesSignature(signature).map(_.algorithm),
      Some(PqAlgorithm.HashedCompactSum6KesFnDsa512)
    )
    assertEquals(signature.size, 1759)
    assertNotEquals(root, plainRoot)
    assertEquals(shim.kesVerifyObject(root, 3L, message, signature), Right(true))
    assertEquals(shim.kesVerifyObject(root, 2L, message, signature), Right(false))
    assertEquals(shim.kesVerifyObject(plainRoot, 3L, message, signature), Right(false))
  }

  private def seedOf(b: Int): VrfParamsSeed =
    VrfParamsSeed.fromBytes(bytes(32, b)).getOrElse(fail("seed"))

  private def withNetworks(name: String)(body: (PqShim.Network, PqShim.Network) => Unit)(using
      munit.Location
  ): Unit =
    test(name) {
      assume(PqShimLibrary.present, s"${PqShimLibrary.path} is not built")
      (PqShimLibrary.network(seedOf(0x42)), PqShimLibrary.network(seedOf(0x43))).tupled.use {
        (one, other) => IO((one, other).tupled.fold(why => fail(why.toString), body.tupled))
      }
    }

  withNetworks(
    "an FN-DSA-512 signature whose compressed data runs past the buffer is refused by the network's verifier"
  ) { (network, _) =>
    import xyz.kd5ujc.scarab.crypto.pq.jvm.{CompressedEncoding, FnDsa512}
    val shim = network.shim
    val message = bytes(32, 0x5a)
    val key = get(shim.publicKeyObject(PqAlgorithm.FnDsa512, bytes(32, 7)))
    val signature = get(shim.signObject(PqAlgorithm.FnDsa512, bytes(32, 7), message))
    val header = signature.size - FnDsa512.SignatureSize
    val past = signature.take(header) ++ CompressedEncoding.runningPastEnd(signature.drop(header))
    assertEquals(network.verifyObject(key, message, signature), Right(true))
    assertEquals(network.verifyObject(key, message, past), Right(false))
    // the library itself gives no verdict on it
    assert(shim.verifyObject(key, message, past).isLeft)
    // an object the library refuses as malformed is still its to refuse
    assertEquals(
      network.verifyObject(key, message, past.take(past.size - 1)),
      Left(Failure.Malformed)
    )
    List(PqKesScheme.Sum6FnDsa512, PqKesScheme.HashedCompactSum6FnDsa512).foreach { scheme =>
      val (root, kes) = get(shim.kesSignAt(scheme, bytes(32, 9), 3L, message))
      val start = kes.size - PqObject.kesSignature(kes).fold(fail(s"$scheme"))(_.body.size)
      val leaf = kes.slice(start, start + FnDsa512.SignatureSize)
      val pastLeaf = kes.take(start) ++ CompressedEncoding.runningPastEnd(leaf) ++
        kes.drop(start + FnDsa512.SignatureSize)
      assertEquals(network.kesVerifyObject(root, 3L, message, kes), Right(true), s"$scheme")
      assertEquals(network.kesVerifyObject(root, 3L, message, pastLeaf), Right(false), s"$scheme")
      assert(shim.kesVerifyObject(root, 3L, message, pastLeaf).isLeft, s"$scheme")
    }
  }

  withNetworks("VRF: a proof verifies for its message, output, key and setup only") {
    (network, other) =>
      val message = bytes(32, 0x5a)
      val seed = bytes(32, 0x33).toArray
      val key = get(network.vrfPublicKeyObject(seed))
      val (output, proof) = get(network.vrfProve(seed, message))
      assertEquals(PqObject.vrfPublicKey(key).map(_.body.size), Some(6144))
      assert(PqObject.vrfProof(proof).isDefined)
      assertEquals(output.size, 128)
      assertEquals(network.vrfVerify(key, message, output, proof), Right(true))
      assertEquals(network.vrfVerify(key, bytes(32, 0x5b), output, proof), Right(false))
      val otherKey = get(network.vrfPublicKeyObject(bytes(32, 0x34).toArray))
      assertEquals(network.vrfVerify(otherKey, message, output, proof), Right(false))
      val flipped = Bytes(output.value.updated(0, (output.value(0) ^ 1).toByte))
      assert(network.vrfVerify(key, message, flipped, proof) != Right(true))
      assert(other.vrfVerify(key, message, output, proof) != Right(true))
      assertEquals(network.vrfVerify(bytes(32, 1), message, output, proof), Left(Failure.Malformed))
      assertEquals(network.vrfVerify(key, message, bytes(64, 1), proof), Left(Failure.Malformed))
      assertEquals(network.vrfVerify(key, message, output, bytes(80, 1)), Left(Failure.Malformed))
  }

  withNetworks(
    "VRF: a seed of another size than 32 bytes is malformed, for the key and the proof"
  ) { (network, _) =>
    val message = bytes(32, 0x5a)
    List(0, 1, 31, 33, 64).foreach { size =>
      val seed = bytes(size, 0x33).toArray
      assertEquals(network.vrfPublicKeyObject(seed), Left(Failure.Malformed), s"$size bytes")
      assertEquals(network.vrfProve(seed, message), Left(Failure.Malformed), s"$size bytes")
    }
    // and the same bytes at 32 are a key
    assert(network.vrfPublicKeyObject(bytes(32, 0x33).toArray).isRight)
  }

  test("VRF: a setup that was released verifies nothing more, as a defect and not a verdict") {
    assume(PqShimLibrary.present, s"${PqShimLibrary.path} is not built")
    PqShimLibrary.network(seedOf(0x42)).use(IO.pure).map { released =>
      val network = released.fold(why => fail(why.toString), identity)
      assertEquals(
        network.vrfVerify(bytes(32, 1), bytes(32, 2), bytes(128, 3), bytes(80, 4)),
        Left(Failure.Panicked)
      )
    }
  }

  withNetworks("a stored KES key signs at its period, evolves forward only and is erased") {
    (network, _) =>
      List(PqKesScheme.Sum6FnDsa512, PqKesScheme.HashedCompactSum6FnDsa512).foreach { scheme =>
        val message = bytes(100, 3)
        def made[A](e: Either[PqKesKey.Failure, A]): A = e.fold(f => fail(f.toString), identity)
        val data = get(network.shim.kesKeyGenerate(scheme, bytes(32, 9)))
        assertEquals(data.size, PqKesKey.keyBytes(scheme))
        val key = made(PqKesKey.stored(network, scheme, 0, data.toArray))
        val (root, _) = get(network.shim.kesSignAt(scheme, bytes(32, 9), 0L, message))
        assertEquals(key.verificationKey, root)
        assertEquals(key.period, 0)
        val first = made(key.sign(message))
        assertEquals(network.kesVerifyObject(root, 0L, message, first), Right(true))
        // FN-DSA signs with fresh randomness: the same key and message, another signature
        assertNotEquals(made(key.sign(message)), first)
        val kept = key.copy
        assertEquals(key.evolveTo(2), Right(()))
        assertEquals(key.period, 2)
        assertEquals(kept.period, 0)
        assert(!key.sameMaterial(kept))
        val later = made(key.sign(message))
        assertEquals(network.kesVerifyObject(root, 2L, message, later), Right(true))
        assertEquals(network.kesVerifyObject(root, 0L, message, later), Right(false))
        assertEquals(key.evolveTo(1), Left(PqKesKey.Failure.PeriodOutOfRange(1)))
        assertEquals(key.evolveTo(64), Left(PqKesKey.Failure.PeriodOutOfRange(64)))
        // the evolved key is the key the scheme's own evolution reaches
        assertEquals(kept.evolveTo(2), Right(()))
        assert(kept.sameMaterial(key))
        key.forget()
        assertEquals(key.sign(message), Left(PqKesKey.Failure.Forgotten))
        assertEquals(key.evolveTo(3), Left(PqKesKey.Failure.Forgotten))
        assert(!key.sameMaterial(kept))
      }
  }

  withNetworks("a stored KES key of the other scheme, or of no scheme, is no key") { (network, _) =>
    val compact =
      get(network.shim.kesKeyGenerate(PqKesScheme.HashedCompactSum6FnDsa512, bytes(32, 9)))
    assertEquals(
      PqKesKey.stored(network, PqKesScheme.Sum6FnDsa512, 0, compact.toArray).left.toOption,
      Some(PqKesKey.Failure.KeyLength(608, 2338))
    )
    assertEquals(
      PqKesKey
        .stored(network, PqKesScheme.HashedCompactSum6FnDsa512, 64, compact.toArray)
        .left
        .toOption,
      Some(PqKesKey.Failure.PeriodOutOfRange(64))
    )
  }

  withNetworks("a LaV key proves what the network's setup verifies, and nothing once erased") {
    (network, other) =>
      val message = bytes(32, 0x5a)
      val seed = bytes(32, 0x33).toArray
      val key = PqVrfKey.fromSeed(network, seed).fold(f => fail(f.toString), identity)
      assertEquals(key.publicKey, get(network.vrfPublicKeyObject(seed)))
      val proved = key.prove(message).fold(f => fail(f.toString), identity)
      assertEquals(key.output(message), Right(proved.output))
      assertEquals(
        network.vrfVerify(key.publicKey, message, proved.output, proved.proof),
        Right(true)
      )
      assert(other.vrfVerify(key.publicKey, message, proved.output, proved.proof) != Right(true))
      val again = PqVrfKey.fromSeed(network, seed).fold(f => fail(f.toString), identity)
      assert(key.sameKey(again))
      assertEquals(
        PqVrfKey.fromSeed(network, bytes(31, 1).toArray).left.toOption,
        Some(PqVrfKey.Failure.SeedLength(31))
      )
      key.forget()
      assertEquals(key.prove(message), Left(PqVrfKey.Failure.Forgotten))
      assert(!key.sameKey(again))
  }
