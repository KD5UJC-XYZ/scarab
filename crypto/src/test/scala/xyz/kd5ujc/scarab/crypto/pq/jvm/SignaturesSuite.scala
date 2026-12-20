// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import java.security.{KeyFactory, Signature as JdkSignature}
import java.security.spec.X509EncodedKeySpec
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.{Cip0206Vectors, PqAlgorithm, PqKind, PqObject, PqShim}

/** [[Signatures]] without the library: the CIP-0206 verification vectors (`fixtures/pq/cip0206`),
  * as gouroboros's `VerifyObject` decides them (`PqShimSuite` checks the library on the same
  * vectors), the objects it refuses, and Bouncy Castle's ML-DSA-44 against the JDK's.
  */
class SignaturesSuite extends munit.FunSuite:
  import PqShim.Failure

  test("the CIP-0206 verification vectors, as VerifyObject decides them") {
    assertEquals(Cip0206Vectors.verification.size, 16)
    Cip0206Vectors.verification.foreach { v =>
      // VerifyObject has no builtin: the one vector whose only fault is an SLH-DSA pair handed to
      // verifyMlDsaSignature verifies (gouroboros 21e6ecb575 pqcrypto/sign.go:92-109)
      val wrongBuiltinOnly =
        v.expected.isEmpty && PqObject.parse(v.publicKey).map(_.algorithm) ==
          PqObject.parseAs(v.signature, PqKind.Signature).map(_.algorithm) &&
          PqObject.parseAs(v.publicKey, PqKind.PublicKey).isRight
      val expected =
        if wrongBuiltinOnly then Right(true) else v.expected.toRight(Failure.Malformed)
      assertEquals(
        Signatures.verifyObject(v.publicKey, v.message, v.signature),
        expected,
        v.description
      )
    }
  }

  test("objects VerifyObject refuses: not an object, the kinds swapped, KES and VRF schemes") {
    val v = Cip0206Vectors.verification.headOption.getOrElse(fail("no vector"))
    assertEquals(
      Signatures.verifyObject(v.publicKey.drop(1), v.message, v.signature),
      Left(Failure.Malformed)
    )
    assertEquals(
      Signatures.verifyObject(v.signature, v.message, v.publicKey),
      Left(Failure.Malformed)
    )
    // a well-formed KES key object (32 bytes) and signature object: no signature scheme
    val kesKey = Bytes.wrap(Array[Byte](1, 0xf1.toByte, 0x01, 1)) ++ Bytes.wrap(new Array[Byte](32))
    val kesSignature =
      Bytes.wrap(Array[Byte](1, 0xf1.toByte, 0x01, 2)) ++ Bytes.wrap(new Array[Byte](2780))
    assert(PqObject.parseAs(kesKey, PqKind.PublicKey).isRight)
    assertEquals(Signatures.verifyObject(kesKey, v.message, kesSignature), Left(Failure.Malformed))
    // and KESVerifyObject refuses a signature object of a signature scheme
    assertEquals(
      Signatures.kesVerifyObject(Bytes.wrap(new Array[Byte](32)), 0L, v.message, v.signature),
      Left(Failure.Malformed)
    )
  }

  /** The SubjectPublicKeyInfo prefix of an ML-DSA-44 key (RFC 9881: the OID
    * 2.16.840.1.101.3.4.3.17, no parameters, a bit string of 1312 bytes).
    */
  private val spki44 =
    Bytes
      .fromHex("30820532300b0609608648016503040311038205210" + "0")
      .fold(e => fail(e.message), identity)

  /** The JDK's ML-DSA-44 (JEP 497), which answers a malformed signature by throwing. */
  private def jdk(key: Bytes, message: Bytes, signature: Bytes): Either[Throwable, Boolean] =
    scala.util.Try {
      val k = KeyFactory
        .getInstance("ML-DSA-44")
        .generatePublic(new X509EncodedKeySpec((spki44 ++ key).toArray))
      val s = JdkSignature.getInstance("ML-DSA-44")
      s.initVerify(k)
      s.update(message.toArray)
      s.verify(signature.toArray)
    }.toEither

  test("Bouncy Castle's ML-DSA-44 and the JDK's agree on the vectors and on every changed byte") {
    val mlDsa44 = Cip0206Vectors.verification.filter(v =>
      PqObject.parseAs(v.publicKey, PqKind.PublicKey).map(_.algorithm) == Right(
        PqAlgorithm.MlDsa44
      ) &&
        PqObject.parseAs(v.signature, PqKind.Signature).map(_.algorithm) == Right(
          PqAlgorithm.MlDsa44
        )
    )
    assertEquals(mlDsa44.size, 3)
    mlDsa44.foreach { v =>
      val key = v.publicKey.drop(4)
      val signature = v.signature.drop(4)
      def both(s: Bytes) =
        (
          Signatures.verifyObject(
            v.publicKey,
            v.message,
            Bytes.wrap(v.signature.take(4).toArray) ++ s
          ),
          jdk(key, v.message, s)
        )
      // every 97th byte of the signature changed, through the challenge, the response and the hints
      (signature +: (0 until signature.size by 97).map(at =>
        signature.take(at) ++ Bytes.wrap(Array((signature.lift(at).fold(0)(_ ^ 0x40)).toByte)) ++
          signature.drop(at + 1)
      )).foreach { s =>
        val (bouncyCastle, theJdk) = both(s)
        // the JDK throws a SignatureException where it reads a malformed hint: a refusal, as
        // Bouncy Castle's false is; any other exception is not
        val jdkVerdict = theJdk match
          case Left(_: java.security.SignatureException) => Right(false)
          case Left(other)                               => fail(s"the JDK threw $other")
          case Right(verdict)                            => Right(verdict)
        assertEquals(bouncyCastle, jdkVerdict, v.description)
      }
    }
  }
