// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import java.lang.foreign.SymbolLookup
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import io.circe.Json
import io.circe.parser.parse
import munit.FunSuite
import org.bouncycastle.asn1.sec.SECNamedCurves
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*
import scala.util.{Try, Using}
import scalus.uplc.builtin.{ByteString, JVMPlatformSpecific}
import supranational.blst.P1
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.bls.HashToCurve
import xyz.kd5ujc.scarab.crypto.witness.{StrictEd25519, VerificationResult}
import xyz.kd5ujc.scarab.uplc.{Constant as UplcConst, DefaultFun as UplcFun}
import xyz.kd5ujc.scarab.uplc.bls.Bls12_381
import xyz.kd5ujc.scarab.uplc.builtin.extended.ExtendedTesting

/** Option 2b crypto cross-check suite (ADR 0020, amended 2026-12-14): compares Scarab's own
  * cryptography (`StrictEd25519`, Bouncy Castle secp256k1, jblst and its blst's hash-to-curve)
  * against Scalus's `JVMPlatformSpecific` (`scalus-crypto-jni`: libsodium, libsecp256k1, blst
  * 0.3.15) across:
  *   - all 476 Google Wycheproof ECDSA secp256k1/SHA-256 vectors (242 compact + 234 DER-only),
  *   - all 2,219 pinned Ed25519 vectors in `fixtures/witness/vectors.tsv`,
  *   - BIP-340 Schnorr secp256k1 vectors (valid, forged, and invalid-input failures),
  *   - all pinned BLS12-381 `hashToGroup` vectors in
  *     `fixtures/reference/plutus-boundaries/hash-vectors.jsonl` (including binary/non-ASCII DSTs),
  *     plus pairing, MSM, and uncompress error cases.
  */
final class ScalusCryptoParitySuite extends FunSuite:
  private object ScalusPlatform extends JVMPlatformSpecific

  override def beforeAll(): Unit =
    super.beforeAll()
    // Route CryptoJni initialization through ScalusNativeCrypto before any direct ScalusPlatform
    // JNI call so suite execution order never pre-loads the native library outside the verified
    // extractor.
    ScalusNativeCrypto.verifySync() match
      case Right(_) => ()
      case Left(err) =>
        fail(s"ScalusNativeCrypto.verifySync failed before crypto parity tests: ${err.message}")

  // Scalus' library holds a blst of its own (v0.3.15): a lookup by name must not find it
  test(
    "with Scalus' library loaded, the functions HashToCurve calls are those of jblst's library"
  ) {
    val maps = Path.of("/proc/self/maps")
    assume(Files.isReadable(maps), "needs /proc/self/maps")
    val _ = new P1()
    val mapped = Files.readAllLines(maps, StandardCharsets.UTF_8).asScala.toVector
    assert(mapped.exists(_.contains("scalus_crypto")), "Scalus' library is not loaded")
    def fileOf(function: String, address: Long): String =
      mapped
        .map(_.split("\\s+", 6))
        .collectFirst {
          case Array(range, _, _, _, _, file) if within(range, address) => file
        }
        .getOrElse(fail(s"$function is in no mapped file"))
    // only jblst's library has the native methods of blstJNI
    val method = "Java_supranational_blst_blstJNI_new_1P1_1_1SWIG_10"
    val jblst = fileOf(
      method,
      SymbolLookup
        .loaderLookup()
        .find(method)
        .toScala
        .fold(fail(s"no library exports $method"))(_.address())
    )
    // the addresses of the handles the builtins call, not of a lookup made here
    val called = HashToCurve.addresses.fold(m => fail(m.toString), identity)
    assertEquals(
      called.map(_._1),
      Vector("blst_hash_to_g1", "blst_p1_serialize", "blst_hash_to_g2", "blst_p2_serialize")
    )
    called.foreach((function, address) => assertEquals(fileOf(function, address), jblst, function))
  }

  private def within(range: String, address: Long): Boolean =
    range.split('-').map(java.lang.Long.parseUnsignedLong(_, 16)) match
      case Array(from, until) => from <= address && address < until
      case _                  => false

  private val secpCurve = SECNamedCurves.getByName("secp256k1")
  private val secpN = BigInt(secpCurve.getN)

  private def parseHex(s: String): Array[Byte] =
    if s.isEmpty then Array.emptyByteArray
    else s.grouped(2).map(Integer.parseInt(_, 16).toByte).toArray

  private def hexOf(bytes: Array[Byte]): String =
    Bytes.wrap(bytes).hex

  private def compressSecpKey(uncompressedHex: String): Option[Array[Byte]] =
    Option
      .when(uncompressedHex.length == 130 && uncompressedHex.startsWith("04")) {
        val raw = parseHex(uncompressedHex)
        secpCurve.getCurve.createPoint(
          BigInt(1, raw.slice(1, 33)).bigInteger,
          BigInt(1, raw.slice(33, 65)).bigInteger
        )
      }
      .filter(_.isValid)
      .map(_.normalize().getEncoded(true))

  private def tlv(bytes: Array[Byte], at: Int): Option[(Int, Array[Byte], Int)] =
    def of(length: Int, body: Int) =
      Option.when(body + length <= bytes.length)(
        (bytes(at) & 0xff, bytes.slice(body, body + length), body + length)
      )
    if at + 1 >= bytes.length || (bytes(at) & 0x1f) == 0x1f then None
    else
      val l0 = bytes(at + 1) & 0xff
      if l0 < 0x80 then of(l0, at + 2)
      else if l0 == 0x81 && at + 2 < bytes.length && (bytes(at + 2) & 0xff) >= 0x80 then
        of(bytes(at + 2) & 0xff, at + 3)
      else if l0 == 0x82 && at + 3 < bytes.length then
        val length = ((bytes(at + 2) & 0xff) << 8) | (bytes(at + 3) & 0xff)
        if length < 0x100 then None else of(length, at + 4)
      else None

  private def derInt(value: Array[Byte]): Option[BigInt] =
    Option.when(
      value.nonEmpty && (value(0) & 0x80) == 0 &&
        !(value.length > 1 && value(0) == 0 && (value(1) & 0x80) == 0)
    )(BigInt(1, value))

  private def derRS(bytes: Array[Byte]): Option[(BigInt, BigInt)] =
    for
      (seqTag, seq, end) <- tlv(bytes, 0)
      if seqTag == 0x30 && end == bytes.length
      (rt, rv, next) <- tlv(seq, 0)
      if rt == 0x02
      (st, sv, last) <- tlv(seq, next)
      if st == 0x02 && last == seq.length
      r <- derInt(rv)
      s <- derInt(sv)
    yield (r, s)

  private enum CryptoRejection:
    case BuiltinFailed(detail: String)
    case UnexpectedConstant(detail: String)

  private def evalScarabEcdsa(
      key: Array[Byte],
      msg: Array[Byte],
      sig: Array[Byte]
  ): Either[CryptoRejection, Boolean] =
    ExtendedTesting.result(
      ExtendedTesting.e(
        UplcFun.VerifyEcdsaSecp256k1Signature,
        ExtendedTesting.bytes(Bytes.wrap(key)),
        ExtendedTesting.bytes(Bytes.wrap(msg)),
        ExtendedTesting.bytes(Bytes.wrap(sig))
      )
    ) match
      case Right(UplcConst.Bool(b)) => Right(b)
      case Left(err)                => Left(CryptoRejection.BuiltinFailed(err.toString))
      case other                    => Left(CryptoRejection.UnexpectedConstant(other.toString))

  private def evalScarabSchnorr(
      key: Array[Byte],
      msg: Array[Byte],
      sig: Array[Byte]
  ): Either[CryptoRejection, Boolean] =
    ExtendedTesting.result(
      ExtendedTesting.e(
        UplcFun.VerifySchnorrSecp256k1Signature,
        ExtendedTesting.bytes(Bytes.wrap(key)),
        ExtendedTesting.bytes(Bytes.wrap(msg)),
        ExtendedTesting.bytes(Bytes.wrap(sig))
      )
    ) match
      case Right(UplcConst.Bool(b)) => Right(b)
      case Left(err)                => Left(CryptoRejection.BuiltinFailed(err.toString))
      case other                    => Left(CryptoRejection.UnexpectedConstant(other.toString))

  test(
    "ECDSA secp256k1: parity across all 242 compact-signature vectors of the 476-vector Google Wycheproof suite (234 DER-only outside compact API)"
  ) {
    val raw = Using.resource(
      getClass.getResourceAsStream("/wycheproof/ecdsa_secp256k1_sha256_test.json")
    )(_.readAllBytes())
    assertEquals(
      hexOf(MessageDigest.getInstance("SHA-256").digest(raw)),
      "43db761c0a2eae71fb0755d355d5130e28ce64a5b07846cf27e7072082597a81"
    )
    val json =
      parse(new String(raw, StandardCharsets.UTF_8)).fold(e => fail(e.getMessage), identity)
    val groups =
      json.hcursor.downField("testGroups").as[Vector[Json]].fold(e => fail(e.getMessage), identity)
    var total = 0
    var compactCount = 0
    var derOnlyCount = 0
    for group <- groups do
      val key = compressSecpKey(
        group.hcursor
          .downField("publicKey")
          .downField("uncompressed")
          .as[String]
          .fold(e => fail(e.getMessage), identity)
      ).getOrElse(fail("invalid Wycheproof key"))
      val tests =
        group.hcursor.downField("tests").as[Vector[Json]].fold(e => fail(e.getMessage), identity)
      for t <- tests do
        total += 1
        val id = t.hcursor.get[Int]("tcId").fold(e => fail(e.getMessage), identity)
        val msgHash = MessageDigest
          .getInstance("SHA-256")
          .digest(parseHex(t.hcursor.get[String]("msg").fold(e => fail(e.getMessage), identity)))
        val sigBytes =
          parseHex(t.hcursor.get[String]("sig").fold(e => fail(e.getMessage), identity))
        derRS(sigBytes) match
          case Some((r, s)) if r.bitLength <= 256 && s.bitLength <= 256 =>
            compactCount += 1
            val compact = parseHex(f"$r%064x$s%064x")
            val scarabRes = evalScarabEcdsa(key, msgHash, compact)
            val scalusRes = Try(
              ScalusPlatform.verifyEcdsaSecp256k1Signature(
                ByteString.fromArray(key),
                ByteString.fromArray(msgHash),
                ByteString.fromArray(compact)
              )
            ).toEither
            (scarabRes, scalusRes) match
              case (Right(a), Right(b)) =>
                assertEquals(
                  b,
                  a,
                  s"ECDSA Wycheproof tcId=$id verdict mismatch: scalus=$b, scarab=$a"
                )
              case (Left(_), Left(_)) =>
                // Both rejected invalid r/s >= n as builtin failure
                assert(r >= secpN || s >= secpN, s"unexpected failure for tcId=$id")
              case (s1, s2) =>
                fail(s"ECDSA Wycheproof tcId=$id class mismatch: scarab=$s1 vs scalus=$s2")
          case _ =>
            derOnlyCount += 1
    assertEquals(total, 476)
    assertEquals(compactCount, 242)
    assertEquals(derOnlyCount, 234)
  }

  test(
    "Ed25519: 100% parity across all 2,219 pinned witness vectors (StrictEd25519 vs libsodium JNI)"
  ) {
    val lines = Files.readAllLines(Path.of("fixtures/witness/vectors.tsv")).asScala.toVector
    assertEquals(lines.size, 2219)
    var validLenCount = 0
    var badLenCount = 0
    for line <- lines do
      val cols = line.split("\t", -1)
      val id = cols(0)
      val pk = parseHex(cols(1))
      val sig = parseHex(cols(2))
      val msg = parseHex(cols(3))
      val scarabRes = StrictEd25519.verify(Bytes.wrap(pk), Bytes.wrap(sig), Bytes.wrap(msg))
      val scalusRes = Try(
        ScalusPlatform.verifyEd25519Signature(
          ByteString.fromArray(pk),
          ByteString.fromArray(msg),
          ByteString.fromArray(sig)
        )
      ).toEither
      (scarabRes, scalusRes) match
        case (Right(v), Right(scalusOk)) =>
          validLenCount += 1
          assertEquals(
            scalusOk,
            v == VerificationResult.SignatureVerified,
            s"Ed25519 vector $id mismatch: scalus=$scalusOk, scarab=$v"
          )
        case (Left(_), Left(_)) =>
          badLenCount += 1
        case (s1, s2) =>
          fail(s"Ed25519 vector $id class mismatch: scarab=$s1 vs scalus=$s2")
    assert(validLenCount > 2000, s"expected >2000 full-length vectors, got $validLenCount")
    assertEquals(validLenCount + badLenCount, 2219)
  }

  test("Schnorr BIP-340: parity on valid, forged, and invalid-length inputs") {
    import ScalusNativeCrypto.KnownAnswers.{schnorrKey, schnorrMsg, schnorrSig}
    val forgedMsg = schnorrMsg.updated(0, 1.toByte)
    val vectors = List(
      ("valid", schnorrKey, schnorrMsg, schnorrSig, Some(true)),
      ("forged", schnorrKey, forgedMsg, schnorrSig, Some(false)),
      ("short-key", schnorrKey.take(31), schnorrMsg, schnorrSig, None),
      ("short-sig", schnorrKey, schnorrMsg, schnorrSig.take(63), None)
    )
    for (label, k, m, s, expected) <- vectors do
      val scarabRes = evalScarabSchnorr(k, m, s)
      val scalusRes = Try(
        ScalusPlatform.verifySchnorrSecp256k1Signature(
          ByteString.fromArray(k),
          ByteString.fromArray(m),
          ByteString.fromArray(s)
        )
      ).toEither
      expected match
        case Some(b) =>
          assertEquals(scarabRes, Right(b), s"scarab $label")
          assertEquals(scalusRes, Right(b), s"scalus $label")
        case None =>
          assert(scarabRes.isLeft, s"scarab expected failure on $label, got $scarabRes")
          assert(scalusRes.isLeft, s"scalus expected failure on $label, got $scalusRes")
  }

  test(
    "BLS12-381: 100% parity on all pinned hashToGroup vectors (incl. non-ASCII DSTs), pairing, and uncompress errors"
  ) {
    val lines = Files
      .readAllLines(Path.of("fixtures/reference/plutus-boundaries/hash-vectors.jsonl"))
      .asScala
      .filter(_.trim.nonEmpty)
      .toVector
    assert(lines.nonEmpty, "hash-vectors.jsonl must not be empty")
    for line <- lines do
      val j = parse(line).fold(e => fail(e.getMessage), identity)
      val dst = parseHex(j.hcursor.get[String]("dst").fold(e => fail(e.getMessage), identity))
      val msg = parseHex(j.hcursor.get[String]("message").fold(e => fail(e.getMessage), identity))
      val expG1 = j.hcursor.get[String]("g1").fold(e => fail(e.getMessage), identity)
      val expG2 = j.hcursor.get[String]("g2").fold(e => fail(e.getMessage), identity)

      val scalusG1 = hexOf(
        ScalusPlatform
          .bls12_381_G1_compress(
            ScalusPlatform
              .bls12_381_G1_hashToGroup(ByteString.fromArray(msg), ByteString.fromArray(dst))
          )
          .bytes
      )
      val scalusG2 = hexOf(
        ScalusPlatform
          .bls12_381_G2_compress(
            ScalusPlatform
              .bls12_381_G2_hashToGroup(ByteString.fromArray(msg), ByteString.fromArray(dst))
          )
          .bytes
      )
      val scarabG1 = Bls12_381.G1
        .hashToGroup(Bytes.wrap(msg), Bytes.wrap(dst))
        .fold(e => fail(s"scarab g1HashToGroup failed: $e"), p => p.compressed.hex)
      val scarabG2 = Bls12_381.G2
        .hashToGroup(Bytes.wrap(msg), Bytes.wrap(dst))
        .fold(e => fail(s"scarab g2HashToGroup failed: $e"), p => p.compressed.hex)

      assertEquals(scalusG1, expG1, s"Scalus G1 hashToGroup mismatch for dst=${hexOf(dst)}")
      assertEquals(scarabG1, expG1, s"Scarab G1 hashToGroup mismatch for dst=${hexOf(dst)}")
      assertEquals(scalusG2, expG2, s"Scalus G2 hashToGroup mismatch for dst=${hexOf(dst)}")
      assertEquals(scarabG2, expG2, s"Scarab G2 hashToGroup mismatch for dst=${hexOf(dst)}")

    // Invalid compressed G1/G2 point rejected by both
    val badG1 = Array.fill[Byte](48)(0xff.toByte)
    val badG2 = Array.fill[Byte](96)(0xff.toByte)
    assert(Try(ScalusPlatform.bls12_381_G1_uncompress(ByteString.fromArray(badG1))).isFailure)
    assert(Bls12_381.G1.uncompress(Bytes.wrap(badG1)).isLeft)
    assert(Try(ScalusPlatform.bls12_381_G2_uncompress(ByteString.fromArray(badG2))).isFailure)
    assert(Bls12_381.G2.uncompress(Bytes.wrap(badG2)).isLeft)

    // Bilinear pairing check: e(3*G1, 2*G2) == e(6*G1, G2) on both jblst and scalus-crypto-jni
    val g1Bytes = ScalusNativeCrypto.KnownAnswers.g1
    val g2Bytes = ScalusNativeCrypto.KnownAnswers.g2
    val sg1 = ScalusPlatform.bls12_381_G1_uncompress(ByteString.fromArray(g1Bytes))
    val sg2 = ScalusPlatform.bls12_381_G2_uncompress(ByteString.fromArray(g2Bytes))
    val sLeft = ScalusPlatform.bls12_381_millerLoop(
      ScalusPlatform.bls12_381_G1_scalarMul(BigInt(3), sg1),
      ScalusPlatform.bls12_381_G2_scalarMul(BigInt(2), sg2)
    )
    val sRight = ScalusPlatform.bls12_381_millerLoop(
      ScalusPlatform.bls12_381_G1_scalarMul(BigInt(6), sg1),
      sg2
    )
    assert(ScalusPlatform.bls12_381_finalVerify(sLeft, sRight))

    val ug1 = Bls12_381.G1.uncompress(Bytes.wrap(g1Bytes)).fold(e => fail(e.toString), identity)
    val ug2 = Bls12_381.G2.uncompress(Bytes.wrap(g2Bytes)).fold(e => fail(e.toString), identity)
    val g1x3 =
      Bls12_381.G1.scalarMul(BigInt(3), ug1, bounded = true).fold(e => fail(e.toString), identity)
    val g2x2 =
      Bls12_381.G2.scalarMul(BigInt(2), ug2, bounded = true).fold(e => fail(e.toString), identity)
    val g1x6 =
      Bls12_381.G1.scalarMul(BigInt(6), ug1, bounded = true).fold(e => fail(e.toString), identity)
    val uLeft = Bls12_381.Pairing.millerLoop(g1x3, g2x2).fold(e => fail(e.toString), identity)
    val uRight = Bls12_381.Pairing.millerLoop(g1x6, ug2).fold(e => fail(e.toString), identity)
    assertEquals(Bls12_381.Pairing.finalVerify(uLeft, uRight), Right(true))
  }
