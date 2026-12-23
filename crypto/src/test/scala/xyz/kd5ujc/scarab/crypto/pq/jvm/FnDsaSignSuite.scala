// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import java.security.MessageDigest
import xyz.kd5ujc.scarab.codec.Bytes

/** [[FnDsaSign]] on go-fn-dsa v0.3.0's own tests of signing for n = 512, run whole: the sampler's
  * vector (`TestSampler`), the signing vectors with a message and with a message representative
  * (`TestSign`, `TestSignExtMu`), the ten known answers of key pair and signature (`TestFNDSA_KAT`
  * for n = 512, its keys from the library), the FFT's laws (`TestFFT`) and the native binary64
  * conversions (`TestFlrNative`); then the refusals of malformed keys. The comparison with the
  * library over many keys is [[FnDsaSignDifferentialSuite]].
  */
class FnDsaSignSuite extends munit.FunSuite:
  import FnDsaSign.{Entropy, Part, Refusal}

  private def entropy(bytes: Bytes): Entropy =
    Entropy.fromBytes(bytes).getOrElse(fail(s"${bytes.size} bytes of entropy"))
  private def ascii(s: String): Bytes = Bytes.wrap(s.getBytes("US-ASCII"))
  private def sha3(parts: Bytes*): Bytes =
    val digest = MessageDigest.getInstance("SHA3-256")
    parts.foreach(p => digest.update(p.toArray))
    Bytes.wrap(digest.digest())

  test("the sampler's vector: the nonce, then 1,024 samples of the centres and widths given") {
    val (nonce, start) = FnDsaSampler.Prng(FnDsaSamplerKat.Seed).bytes(40)
    assertEquals(nonce, FnDsaSamplerKat.Nonce)
    val centres = FnDsaSamplerKat.Centres.Values
    val widths = FnDsaSamplerKat.InverseSigmas.Values
    val expected = FnDsaSamplerKat.Samples.Values
    assertEquals((centres.length, widths.length, expected.length), (1024, 1024, 1024))
    val (samples, _) = centres.indices.foldLeft((Vector.empty[Int], start)) { case ((out, p), i) =>
      val (x, next) = FnDsaSampler.next(centres(i), widths(i), p)
      (out :+ x, next)
    }
    val wrong = samples.indices.filter(i => samples(i) != expected(i))
    assertEquals(wrong.take(5).map(i => (i, samples(i), expected(i))), Vector.empty)
  }

  test("TestSign: go-fn-dsa's signature of \"message\" with the context \"context\"") {
    import FnDsaSignKat.*
    assertEquals(SigningKey.size, FnDsaSign.SigningKeySize)
    val signature = FnDsaSign.sign(SigningKey, Context, Message, entropy(RandomInput))
    assertEquals(signature.map(_.hex), Right(Signature.hex))
    assertEquals(
      signature.map(FnDsa512.verdict(VerifyingKey, Context, Message, _)),
      Right(Right(()))
    )
  }

  test(
    "TestSignExtMu: the hashed key and representative, and the signature of the representative"
  ) {
    import FnDsaSignKat.*
    val hashed = SigningKey.drop(SigningKey.size - 64)
    assertEquals(hashed, Shake256(64)(VerifyingKey))
    assertEquals(
      Shake256(64)(hashed, Bytes.wrap(Array[Byte](0, Context.size.toByte)), Context, Message),
      Representative
    )
    assertEquals(
      FnDsaSign.signRepresentative(SigningKey, Representative, entropy(RandomInput)).map(_.hex),
      Right(Signature.hex)
    )
  }

  /** The OID of SHA3-256 (`oid_SHA3_256`, `util.go:216-218`). */
  private val Sha3Oid =
    Bytes.wrap(
      Array(0x06, 0x09, 0x60, 0x86, 0x48, 0x01, 0x65, 0x03, 0x04, 0x02, 0x08).map(_.toByte)
    )

  /** Whether `signature` is valid for the message representative `mu` under `key`: `Verify` 's
    * equation (`vrfy.go:89-120`) with the representative given, which the pre-hashed path of
    * `TestFNDSA_KAT` needs and [[FnDsa512]], which verifies the KES leaf's unhashed messages, does
    * not offer. h is read as [[FnDsa512]] reads it; s2, c and the transform are its own.
    */
  private def verifiesRepresentative(key: Bytes, mu: Bytes, signature: Bytes): Boolean =
    val (n, q) = (512, 12289)
    def byte(at: Int): Int = key.byteOr(at)(0)(_ & 0xff)
    val h = IArray.tabulate(n) { i =>
      val at = 1 + ((14 * i) >>> 3)
      ((byte(at) | (byte(at + 1) << 8) | (byte(at + 2) << 16)) >>> ((14 * i) & 7)) & 0x3fff
    }
    def squared(p: IArray[Int]): Long = p.foldLeft(0L)((sum, x) => sum + x.toLong * x)
    signature.size == FnDsa512.SignatureSize && signature.byteOr(0)(-1)(_ & 0xff) == 0x39 &&
    FnDsa512.compressed(signature.drop(41)).exists { s2 =>
      import FnDsa512.Ntt
      val c = FnDsa512.hashToPoint(signature.slice(1, 41) ++ mu)
      val s2h = Ntt.inverse(Ntt.pointwise(Ntt.forward(s2.map(Math.floorMod(_, q))), h))
      val s1 = IArray.tabulate(n) { i =>
        val x = Math.floorMod(c(i) - s2h(i), q)
        if x > (q - 1) / 2 then x - q else x
      }
      squared(s2) != 0L && s1.forall(math.abs(_) <= 840) && squared(s1) + squared(s2) <= 34034726L
    }

  test("TestFNDSA_KAT for n = 512: SHA3-256 of key pair and signature, raw and pre-hashed") {
    val loaded = FnDsaLibrary.load
    assume(loaded.nonEmpty, "the library of native/pqshim is not built")
    val library = loaded.getOrElse(fail("the library of native/pqshim is not built"))
    val context = ascii("domain")
    val results = (0 until 10).map { j =>
      val stream = Shake256(72)(Bytes.wrap(Array(9, j, j >> 8, j >> 16, j >> 24).map(_.toByte)))
      val (sk, vk) =
        library.expandKey(stream.take(32)).fold(code => fail(s"KeyGen: $code"), identity)
      val random = entropy(stream.drop(32))
      val raw = Shake256(64)(
        sk.drop(sk.size - 64),
        Bytes.wrap(Array[Byte](0x00, context.size.toByte)),
        context,
        ascii("message")
      )
      val hashed = Shake256(64)(
        sk.drop(sk.size - 64),
        Bytes.wrap(Array[Byte](0x01, context.size.toByte)),
        context,
        Sha3Oid,
        sha3(ascii("message"))
      )
      val signature =
        if j % 2 == 0 then FnDsaSign.sign(sk, context, ascii("message"), random)
        else FnDsaSign.signRepresentative(sk, hashed, random)
      // each signature verifies for its own representative and not for the other's
      val (own, other) = if j % 2 == 0 then (raw, hashed) else (hashed, raw)
      val verified = signature.exists { s =>
        verifiesRepresentative(vk, own, s) && !verifiesRepresentative(vk, other, s) &&
        (j % 2 != 0 || FnDsa512.verdict(vk, context, ascii("message"), s).isRight)
      }
      (j, signature.map(s => sha3(sk, vk, s).hex), verified)
    }
    assertEquals(
      results.toVector,
      (0 until 10).map(j => (j, Right(FnDsaSignKat.Hashes(j).hex), true)).toVector
    )
  }

  test("TestFFT: FFT and its inverse, the product, and split and merge, for logn 1 to 10") {
    def rint(p: IArray[Double]): Vector[Int] = p.toVector.map(FnDsaSampler.rint)
    val failures = (1 to 10).flatMap { logn =>
      val n = 1 << logn
      val r = Shake256x4(Array(logn.toByte))
      def poly(): IArray[Double] = IArray.tabulate(n)(_ => ((r.nextU16() & 0x3ff) - 512).toDouble)
      (0 until (1 << (15 - logn))).flatMap { ctr =>
        val f = poly()
        val roundTrip = Option.when(rint(FnDsaFft.ifft(logn, FnDsaFft.fft(logn, f))) != rint(f))(
          (logn, ctr, "inverse")
        )
        val product = Option
          .when(ctr < 5) {
            val g = poly()
            val h = IArray.tabulate(n) { i =>
              val low = (0 to i).foldLeft(0.0)((s, j) => s + f(j) * g(i - j))
              (i + 1 until n).foldLeft(low)((s, j) => s - f(j) * g(i + n - j))
            }
            val fg = FnDsaFft.ifft(
              logn,
              FnDsaFft.product(FnDsaFft.fft(logn, f), FnDsaFft.fft(logn, g))
            )
            Option.when(rint(fg) != rint(h))((logn, ctr, "product"))
          }
          .flatten
        val halves = Option
          .when(logn >= 2) {
            val h = poly()
            val transformed = FnDsaFft.fft(logn, h)
            val (f0, f1) = FnDsaFft.split(logn, transformed)
            val evens = rint(FnDsaFft.ifft(logn - 1, f0))
            val odds = rint(FnDsaFft.ifft(logn - 1, f1))
            val merged = rint(FnDsaFft.ifft(logn, FnDsaFft.merge(logn, f0, f1)))
            Vector(
              Option.when(evens != rint(h).indices.filter(_ % 2 == 0).map(rint(h)))(
                (logn, ctr, "split, even")
              ),
              Option.when(odds != rint(h).indices.filter(_ % 2 == 1).map(rint(h)))(
                (logn, ctr, "split, odd")
              ),
              Option.when(merged != rint(h))((logn, ctr, "merge"))
            ).flatten
          }
          .toVector
          .flatten
        roundTrip.toVector ++ product.toVector ++ halves
      }
    }
    assertEquals(failures.take(5).toVector, Vector.empty)
  }

  test(
    "TestFlrNative: rint, trunc, floor and the scaling by 2^63 as the native path computes them"
  ) {
    val r = Shake256x4(ascii("fpemu").toArray)
    def randomFp(): Unit =
      r.nextU64()
      ()
    val failures = (1 to 65536).flatMap { ctr =>
      val j = r.nextU64() >> (ctr & 63)
      r.nextU16()
      val k = r.nextU64()
      val a = Math.scalb(k.toDouble, -33)
      val ks = k >> 63
      val ku = (k ^ ks) - ks
      val b = Math.scalb(ku.toDouble, -63)
      val c = Math.scalb(k.toDouble, -52)
      randomFp()
      randomFp()
      val exact = new java.math.BigDecimal(b * 9223372036854775808.0).toBigInteger.longValue
      Vector(
        Option.when(j == Long.MinValue)((ctr, "-2^63")),
        Option.when(FnDsaSampler.rint(a) != Math.rint(a).toInt)((ctr, "rint")),
        Option.when(FnDsaSampler.trunc(a) != a.toInt)((ctr, "trunc")),
        Option.when(FnDsaSampler.mtwop63(b) != exact)((ctr, "mtwop63")),
        Option.when(FnDsaSampler.floor(c) != Math.floor(c).toInt)((ctr, "floor"))
      ).flatten
    }
    assertEquals(failures.take(5).toVector, Vector.empty)
  }

  test("the conversions outside the 32- and 64-bit ranges give amd64's 0x80000000 and 2^63") {
    assertEquals(FnDsaSampler.rint(2147483647.4), Int.MaxValue)
    assertEquals(FnDsaSampler.rint(2147483647.5), Int.MinValue)
    assertEquals(FnDsaSampler.rint(-2147483648.5), Int.MinValue)
    assertEquals(FnDsaSampler.rint(Double.NaN), Int.MinValue)
    assertEquals(FnDsaSampler.trunc(2147483647.9), Int.MaxValue)
    assertEquals(FnDsaSampler.trunc(2147483648.0), Int.MinValue)
    assertEquals(FnDsaSampler.trunc(-2147483648.9), Int.MinValue)
    assertEquals(FnDsaSampler.floor(-0.5), -1)
    assertEquals(FnDsaSampler.floor(-1e12), Int.MaxValue)
    assertEquals(FnDsaSampler.mtwop63(1.0), Long.MinValue)
    assertEquals(FnDsaSampler.mtwop63(0.5), 1L << 62)
  }

  test("fgm: the cosine and sine of rev10(k) pi / 1024, to within 1e-15") {
    val values = FnDsaFft.Fgm.Values
    assertEquals(values.length, 2048)
    // a check of the transcription: StrictMath's cosine and sine are within an ulp, the table's
    // values the correctly rounded ones
    val off = (1 until 1024).filter { k =>
      val angle = (Integer.reverse(k) >>> 22) * Math.PI / 1024
      Math.abs(values(2 * k) - StrictMath.cos(angle)) > 1e-15 ||
      Math.abs(values(2 * k + 1) - StrictMath.sin(angle)) > 1e-15
    }
    assertEquals(off.toVector, Vector.empty)
    assertEquals(java.lang.Double.doubleToRawLongBits(values(2)), 0x8000000000000000L)
  }

  private def withByte(bytes: Bytes, at: Int, value: Int): Bytes =
    val a = bytes.toArray
    a(at) = value.toByte
    Bytes.wrap(a)

  test("a key of another header or size, and a context of 256 bytes, are refused in that order") {
    import FnDsaSignKat.*
    val e = entropy(RandomInput)
    assertEquals(FnDsaSign.sign(Bytes.empty, Context, Message, e), Left(Refusal.KeyHeader))
    assertEquals(
      FnDsaSign.sign(withByte(SigningKey, 0, 0x5a), Context, Message, e),
      Left(Refusal.KeyHeader)
    )
    // without its header the key's first byte is of f: the refusal does not name it
    assertEquals(
      FnDsaSign.sign(SigningKey.drop(1), Bytes.wrap(new Array[Byte](256)), Message, e),
      Left(Refusal.KeyHeader)
    )
    assertEquals(
      FnDsaSign.sign(SigningKey.take(1000), Bytes.wrap(new Array[Byte](256)), Message, e),
      Left(Refusal.KeySize(1000))
    )
    assertEquals(
      FnDsaSign.sign(SigningKey, Bytes.wrap(new Array[Byte](256)), Message, e),
      Left(Refusal.ContextTooLong(256))
    )
    assertEquals(
      FnDsaSign.signRepresentative(SigningKey, Representative.take(63), e),
      Left(Refusal.RepresentativeSize(63))
    )
    assertEquals(Entropy.fromBytes(Bytes.wrap(new Array[Byte](39))), None)
  }

  test(
    "a coefficient of -2^(bits - 1) is refused in f, g and F; an f with a zero in its transform"
  ) {
    import FnDsaSignKat.*
    val e = entropy(RandomInput)
    // f's coefficient 0 is the low 6 bits of byte 1; g's coefficient 0 those of byte 385; F's
    // coefficient 0 is byte 769
    val f = withByte(SigningKey, 1, (SigningKey.byteOr(1)(0)(_ & 0xc0)) | 0x20)
    assertEquals(FnDsaSign.sign(f, Context, Message, e), Left(Refusal.KeyCoefficient(Part.LowerF)))
    val g = withByte(SigningKey, 385, (SigningKey.byteOr(385)(0)(_ & 0xc0)) | 0x20)
    assertEquals(FnDsaSign.sign(g, Context, Message, e), Left(Refusal.KeyCoefficient(Part.LowerG)))
    assertEquals(
      FnDsaSign.sign(withByte(SigningKey, 769 + 7, 0x80), Context, Message, e),
      Left(Refusal.KeyCoefficient(Part.UpperF))
    )
    val zeroF = Bytes.wrap(
      SigningKey.toArray.zipWithIndex.map((b, i) => if i >= 1 && i < 385 then 0.toByte else b)
    )
    assertEquals(FnDsaSign.sign(zeroF, Context, Message, e), Left(Refusal.NotInvertible))
  }

  test("a refusal of a malformed key renders no byte, value or position of the key") {
    import FnDsaSignKat.*
    val e = entropy(RandomInput)
    val malformed = Vector(
      SigningKey.drop(1),
      withByte(SigningKey, 0, 0x5a),
      withByte(SigningKey, 1, (SigningKey.byteOr(1)(0)(_ & 0xc0)) | 0x20),
      withByte(SigningKey, 769 + 7, 0x80),
      withByte(SigningKey, 900, SigningKey.byteOr(900)(0)(_ ^ 0x55))
    )
    malformed.zipWithIndex.foreach { (key, i) =>
      val refusal = FnDsaSign.sign(key, Context, Message, e)
      assert(refusal.isLeft, s"case $i")
      val rendered = refusal.fold(_.toString, _ => "")
      assert(!rendered.exists(_.isDigit), s"case $i renders $rendered")
    }
  }

  test("a key whose basis is singular is refused before it samples: g zero, F zero, F = f") {
    import FnDsaSignKat.*
    val e = entropy(RandomInput)
    def replaced(from: Int, until: Int)(byte: Int => Byte): Bytes =
      Bytes.wrap(
        SigningKey.toArray.zipWithIndex.map((b, i) => if i >= from && i < until then byte(i) else b)
      )
    // f's 512 coefficients of 6 bits from byte 1, g's from byte 385, F's of 8 bits from byte 769
    val f = Vector.tabulate(512) { i =>
      val bit = 6 * i
      def at(k: Int): Int = SigningKey.byteOr(k)(0)(_ & 0xff)
      val raw = ((at(1 + (bit >>> 3)) | (at(2 + (bit >>> 3)) << 8)) >>> (bit & 7)) & 0x3f
      if raw >= 32 then raw - 64 else raw
    }
    val zeroG = replaced(385, 769)(_ => 0.toByte)
    val zeroF = replaced(769, 1281)(_ => 0.toByte)
    val fAsF = replaced(769, 1281)(i => f(i - 769).toByte)
    List("g zero" -> zeroG, "F zero" -> zeroF, "F = f" -> fAsF).foreach { (name, key) =>
      assertEquals(FnDsaSign.sign(key, Context, Message, e), Left(Refusal.SingularBasis), name)
    }
    // the key the vectors sign with is not singular
    assert(FnDsaSign.sign(SigningKey, Context, Message, e).isRight)
  }
