// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq

import java.nio.file.{Files, Path}
import cats.effect.IO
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

  withShim("the CIP-0206 verification vectors, as VerifyObject decides them") { shim =>
    assertEquals(Cip0206Vectors.verification.size, 16)
    Cip0206Vectors.verification.foreach { v =>
      val verdict = shim.verifyObject(v.publicKey, v.message, v.signature)
      // VerifyObject has no builtin: the one vector whose only fault is an SLH-DSA pair handed to
      // verifyMlDsaSignature verifies (gouroboros ab1345fcdf pqcrypto/sign.go:92-110)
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

  withShim("VRF: a proof verifies for its message, output, key and setup only") { shim =>
    def seedOf(b: Int): VrfParamsSeed =
      VrfParamsSeed.fromBytes(bytes(32, b)).getOrElse(fail("seed"))
    val setup = seedOf(0x42)
    val message = bytes(32, 0x5a)
    val key = get(shim.vrfPublicKeyObject(setup, seedOf(0x33)))
    val (output, proof) = get(shim.vrfProve(setup, seedOf(0x33), message))
    assertEquals(PqObject.vrfPublicKey(key).map(_.body.size), Some(6144))
    assert(PqObject.vrfProof(proof).isDefined)
    assertEquals(output.size, 128)
    assertEquals(shim.vrfVerify(setup, key, message, output, proof), Right(true))
    assertEquals(shim.vrfVerify(setup, key, bytes(32, 0x5b), output, proof), Right(false))
    val otherKey = get(shim.vrfPublicKeyObject(setup, seedOf(0x34)))
    assertEquals(shim.vrfVerify(setup, otherKey, message, output, proof), Right(false))
    val flipped = Bytes(output.value.updated(0, (output.value(0) ^ 1).toByte))
    assert(shim.vrfVerify(setup, key, message, flipped, proof) != Right(true))
    assert(shim.vrfVerify(seedOf(0x43), key, message, output, proof) != Right(true))
    assertEquals(
      shim.vrfVerify(setup, bytes(32, 1), message, output, proof),
      Left(Failure.Malformed)
    )
    assertEquals(shim.vrfVerify(setup, key, message, bytes(64, 1), proof), Left(Failure.Malformed))
    assertEquals(shim.vrfVerify(setup, key, message, output, bytes(80, 1)), Left(Failure.Malformed))
  }
