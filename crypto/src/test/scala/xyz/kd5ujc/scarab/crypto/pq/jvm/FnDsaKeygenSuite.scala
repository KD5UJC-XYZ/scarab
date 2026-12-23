// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import java.nio.charset.StandardCharsets.US_ASCII
import java.security.MessageDigest
import scala.annotation.tailrec
import scala.concurrent.duration.*
import org.scalacheck.{Gen, Prop}
import xyz.kd5ujc.scarab.codec.Bytes

/** [[FnDsaKeygen]] on go-fn-dsa v0.3.0's own key generation tests (`fndsa/kgen_test.go`), whole:
  * `TestKeygenRef` 's 300 vectors at degrees 256, 512 and 1024, and `TestKeygenSelf` 's keys at
  * every degree from 4 to 1024, each checked as `check_signing_key` checks it; the encoding of
  * `encode_keypair` on the library's own key pair; and what [[FnDsaKeygen.fromSeed]] returns. The
  * keys of the library itself, seed for seed, are compared in `FnDsaKeygenDifferentialSuite`.
  */
class FnDsaKeygenSuite extends munit.ScalaCheckSuite:
  import FnDsaKeygen.{Basis, Refusal}

  // the 300 reference vectors and the self test take several seconds
  override val munitTimeout: Duration = 2.minutes

  private def ascii(s: String): Bytes = Bytes.wrap(s.getBytes(US_ASCII))

  private def sha256(parts: IArray[Byte]*): String =
    val digest = MessageDigest.getInstance("SHA-256")
    parts.foreach(p => digest.update(Array.from(p)))
    digest.digest().map(b => f"${b & 0xff}%02x").mkString

  /** `nbits_fg` (`fndsa/util.go:12-23`). */
  private def bitsFg(logn: Int): Int = logn match
    case 2 | 3 | 4 | 5 => 8
    case 6 | 7         => 7
    case 8 | 9         => 6
    case _             => 5

  /** What `check_signing_key` (`kgen_test.go:11-40`) finds wrong with a basis: a coefficient out of
    * range, or a coefficient of f G - g F modulo X^n + 1 other than (q, 0, ..., 0).
    */
  private def faults(logn: Int, basis: Basis): Vector[String] =
    val n = 1 << logn
    val lim = (1 << bitsFg(logn)) - 1
    val range = (0 until n).collect {
      case i
          if basis.f(i).abs > lim || basis.g(i).abs > lim ||
            basis.bigF(i) == -128 || basis.bigG(i) == -128 =>
        s"coefficient $i out of range"
    }
    // the coefficient i of the product, with X^n = -1
    def product(i: Int): Long =
      @tailrec def sum(j: Int, acc: Long): Long =
        if j == n then acc
        else
          val term = basis.f(j).toLong * basis.bigG((i - j + n) % n) -
            basis.g(j).toLong * basis.bigF((i - j + n) % n)
          sum(j + 1, if j <= i then acc + term else acc - term)
      sum(0, 0L)
    val equation = (0 until n).collect {
      case i if product(i) != (if i == 0 then 12289L else 0L) => s"f G - g F at $i is ${product(i)}"
    }
    (range ++ equation).toVector

  private def reference(logn: Int, kat: Vector[String]): Unit =
    kat.zipWithIndex.foreach { (expected, i) =>
      val basis = FnDsaKeygen.keygen(logn, ascii(s"test$i"))
      assertEquals(faults(logn, basis), Vector.empty, s"logn $logn, vector $i")
      assertEquals(
        sha256(basis.f, basis.g, basis.bigF, basis.bigG),
        expected,
        s"logn $logn, vector $i"
      )
    }

  test("TestKeygenRef at degree 512: the 100 vectors of kat_kg512") {
    assertEquals(FnDsaKeygenKat.Degree512.size, 100)
    reference(9, FnDsaKeygenKat.Degree512)
  }

  test("TestKeygenRef at degree 256: the 100 vectors of kat_kg256") {
    assertEquals(FnDsaKeygenKat.Degree256.size, 100)
    reference(8, FnDsaKeygenKat.Degree256)
  }

  test("TestKeygenRef at degree 1024: the 100 vectors of kat_kg1024") {
    assertEquals(FnDsaKeygenKat.Degree1024.size, 100)
    reference(10, FnDsaKeygenKat.Degree1024)
  }

  test("TestKeygenSelf: ten keys at each degree from 4 to 1024 solve the NTRU equation") {
    val found = for
      logn <- 2 to 10
      i <- 0 until 10
      fault <- faults(logn, FnDsaKeygen.keygen(logn, Bytes.wrap(Array(logn.toByte, i.toByte))))
    yield s"logn $logn, seed $i: $fault"
    assertEquals(found.toVector, Vector.empty)
  }

  /** f, g and F of a signing key of degree 512, as `trim_i8_decode` reads them (`codec.go:45-75`).
    */
  private def decoded(signingKey: Bytes): Basis =
    val bits = signingKey.toArray.toVector.drop(1).flatMap(b => (0 until 8).map(k => (b >> k) & 1))
    def coefficients(from: Int, width: Int): IArray[Byte] =
      IArray.tabulate(512) { i =>
        val raw = (0 until width).foldLeft(0)((acc, k) => acc | (bits(from + i * width + k) << k))
        (if raw >= (1 << (width - 1)) then raw - (1 << width) else raw).toByte
      }
    Basis(
      coefficients(0, 6),
      coefficients(512 * 6, 6),
      coefficients(512 * 12, 8),
      IArray.fill(512)(0.toByte)
    )

  test("encode_keypair on the library's own key pair: its signing key and its verifying key") {
    val pair = FnDsaKeygen.encoded(decoded(FnDsaKeygenKat.SigningKey))
    assertEquals(pair.signingKey.hex, FnDsaKeygenKat.SigningKey.hex)
    assertEquals(pair.verifyingKey.hex, FnDsaKeygenKat.VerifyingKey.hex)
  }

  test("a key pair, the entropy and the samplers' streams render nothing of their secret bytes") {
    val pair =
      FnDsaKeygen.fromSeed(Bytes.wrap(new Array[Byte](32))).fold(f => fail(f.toString), identity)
    // the bytes of f after the header, and every other secret below, would show as their hex
    val secret = pair.signingKey.slice(1, 17).hex
    val rendered = FnDsaKeygen.fromSeed(Bytes.wrap(new Array[Byte](32))).toString
    assert(!rendered.contains(secret), rendered)
    assert(rendered.contains(pair.verifyingKey.hex), "the verifying key is public")
    val drawn = Bytes.wrap(Array.fill[Byte](40)(0x5c))
    val entropy = FnDsaSign.Entropy.fromBytes(drawn).getOrElse(fail("40 bytes"))
    assert(!entropy.toString.contains("5c5c"), entropy.toString)
    val seed = Bytes.wrap(Array.fill[Byte](56)(0x3d))
    val prng = FnDsaSampler.Prng(seed)
    assert(!prng.toString.contains("3d3d"), prng.toString)
    assert(!prng.toString.contains(Shake256(16)(seed).hex), prng.toString)
    val prg = LavSampling.Prg(Bytes.wrap(Array.fill[Byte](32)(0x4e)), 0L)
    assert(!prg.toString.contains("4e4e"), prg.toString)
  }

  test(
    "a key pair's erase zeroes its signing key, and not the copy it gave nor its verifying key"
  ) {
    val seed = Bytes.wrap(Array.fill[Byte](32)(0x21))
    val pair = FnDsaKeygen.fromSeed(seed).fold(f => fail(f.toString), identity)
    val handed = pair.signingKey
    val verifying = pair.verifyingKey
    pair.erase()
    assertEquals(pair.signingKey, Bytes.wrap(new Array[Byte](FnDsaKeygen.SigningKeySize)))
    assertEquals(handed.byteOr(0)(-1)(_ & 0xff), 0x59)
    assertEquals(pair.verifyingKey, verifying)
    // the seed is read, not kept: the same seed gives the same pair again
    val again = FnDsaKeygen.fromSeed(seed).fold(f => fail(f.toString), identity)
    assertEquals(again.signingKey, handed)
  }

  test("a seed of another size than 32 bytes is refused, as gouroboros's leaf refuses it") {
    assertEquals(FnDsaKeygen.fromSeed(Bytes.empty), Left(Refusal.SeedSize(0)))
    assertEquals(FnDsaKeygen.fromSeed(Bytes.wrap(new Array[Byte](31))), Left(Refusal.SeedSize(31)))
    assertEquals(FnDsaKeygen.fromSeed(Bytes.wrap(new Array[Byte](33))), Left(Refusal.SeedSize(33)))
  }

  private val seeds: Gen[Bytes] =
    Gen.listOfN(32, Gen.choose(Byte.MinValue, Byte.MaxValue)).map(l => Bytes.wrap(l.toArray))

  property("a key pair: sizes, headers, the verifying key's hash, a key FnDsa512 decodes") {
    Prop.forAll(seeds) { seed =>
      FnDsaKeygen.fromSeed(seed) match
        case Left(why) => fail(s"refused a seed of 32 bytes: $why")
        case Right(pair) =>
          val (signing, verifying) = (pair.signingKey, pair.verifyingKey)
          assertEquals(signing.size, FnDsaKeygen.SigningKeySize)
          assertEquals(verifying.size, FnDsaKeygen.VerifyingKeySize)
          assertEquals(signing.byteOr(0)(-1)(_ & 0xff), 0x59)
          assertEquals(verifying.byteOr(0)(-1)(_ & 0xff), 0x09)
          assertEquals(signing.drop(1281).hex, Shake256(64)(verifying).hex)
          // the key is decoded before the signature: an all-zero signature body is refused for
          // its own faults, never for the key's
          val signature = Bytes.wrap(Array[Byte](0x39)) ++ Bytes.wrap(new Array[Byte](665))
          FnDsa512.verdict(verifying, Bytes.empty, Bytes.empty, signature) match
            case Left(FnDsa512.Refusal.KeyCoefficient(i, v)) => fail(s"key coefficient $i is $v")
            case _                                           => ()
    }
  }
