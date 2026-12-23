// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes

/** [[PqObject.parse]] against the CIP-0206 vectors and the table of gouroboros 21e6ecb575
  * `pqcrypto/object.go:108-141`.
  */
class PqObjectSuite extends FunSuite:
  import PqObject.Malformed

  private def header(id: Int, kind: Int): Vector[Byte] =
    Vector(0x01, id >> 8, id & 0xff, kind).map(_.toByte)

  private def made(id: Int, kind: Int, body: Int): Bytes =
    Bytes(header(id, kind) ++ Vector.fill(body)(0x5a.toByte))

  test("the encoding vectors parse to their identifier, kind and body length") {
    assertEquals(Cip0206Vectors.encoding.size, 8)
    Cip0206Vectors.encoding.foreach { v =>
      val parsed = PqObject.parse(v.bytes)
      assertEquals(parsed.map(_.algorithm.id), Right(v.algId), v.description)
      assertEquals(parsed.map(_.kind.tag), Right(v.kind), v.description)
      assertEquals(parsed.map(_.body.size), Right(v.bodyLength), v.description)
      assertEquals(parsed.map(_.encoded), Right(v.bytes), v.description)
    }
  }

  test("the rejection vectors are refused") {
    assertEquals(Cip0206Vectors.rejection.size, 8)
    Cip0206Vectors.rejection.foreach(v => assert(PqObject.parse(v.bytes).isLeft, v.description))
  }

  test("each refusal is the first check that fails, in the order of Decode") {
    assertEquals(PqObject.parse(Bytes.empty), Left(Malformed.ShorterThanHeader(0)))
    assertEquals(PqObject.parse(made(1, 1, 0).take(3)), Left(Malformed.ShorterThanHeader(3)))
    assertEquals(
      PqObject.parse(Bytes(Vector[Byte](2, 0x7f, 0x7e, 9))),
      Left(Malformed.UnsupportedVersion(2))
    )
    assertEquals(PqObject.parse(made(0x7ffe, 9, 0)), Left(Malformed.UnsupportedIdentifier(0x7ffe)))
    assertEquals(PqObject.parse(made(0, 1, 32)), Left(Malformed.UnsupportedIdentifier(0)))
    assertEquals(
      PqObject.parse(made(1, 3, 1312)),
      Left(Malformed.KindNotOfScheme(PqAlgorithm.MlDsa44, 3))
    )
    assertEquals(
      PqObject.parse(made(1, 9, 1312)),
      Left(Malformed.KindNotOfScheme(PqAlgorithm.MlDsa44, 9))
    )
    assertEquals(
      PqObject.parse(made(1, 1, 1311)),
      Left(
        Malformed.BodySize(PqAlgorithm.MlDsa44, PqKind.PublicKey, 1311, PqBodySize(1312, 1312))
      )
    )
  }

  private val sizes: Vector[(PqAlgorithm, PqKind, Int, Int)] = Vector(
    (PqAlgorithm.MlDsa44, PqKind.PublicKey, 1312, 1312),
    (PqAlgorithm.MlDsa44, PqKind.Signature, 2420, 2420),
    (PqAlgorithm.MlDsa65, PqKind.PublicKey, 1952, 1952),
    (PqAlgorithm.MlDsa65, PqKind.Signature, 3309, 3309),
    (PqAlgorithm.MlDsa87, PqKind.PublicKey, 2592, 2592),
    (PqAlgorithm.MlDsa87, PqKind.Signature, 4627, 4627),
    (PqAlgorithm.SlhDsaSha2128s, PqKind.PublicKey, 32, 32),
    (PqAlgorithm.SlhDsaSha2128s, PqKind.Signature, 7856, 7856),
    (PqAlgorithm.FnDsa512, PqKind.PublicKey, 897, 897),
    (PqAlgorithm.FnDsa512, PqKind.Signature, 666, 666),
    (PqAlgorithm.Sum6KesFnDsa512, PqKind.PublicKey, 32, 32),
    (PqAlgorithm.Sum6KesFnDsa512, PqKind.Signature, 2780, 2780),
    (PqAlgorithm.HashedCompactSum6KesFnDsa512, PqKind.PublicKey, 32, 32),
    (PqAlgorithm.HashedCompactSum6KesFnDsa512, PqKind.Signature, 1755, 1755),
    // gouroboros 30d54e0c51e9 `pqcrypto/object.go:137-143`
    (PqAlgorithm.Sum6KesMlDsa44, PqKind.PublicKey, 32, 32),
    (PqAlgorithm.Sum6KesMlDsa44, PqKind.Signature, 5364, 5364),
    (PqAlgorithm.HashedCompactSum6KesMlDsa44, PqKind.PublicKey, 32, 32),
    (PqAlgorithm.HashedCompactSum6KesMlDsa44, PqKind.Signature, 3924, 3924),
    (PqAlgorithm.LaV128Fs, PqKind.PublicKey, 6144, 6144),
    (PqAlgorithm.LaV128Fs, PqKind.VrfProof, 1, 24576),
    (PqAlgorithm.FnDsa512VoteList, PqKind.Signature, 1, 2097152)
  )

  // 0xf103 and 0xf104 are gouroboros 30d54e0c51e9's (`pqcrypto/object.go:63-69`), the version Dingo
  // 8fcc6221c builds with
  test("the identifiers are Dingo's") {
    assertEquals(
      PqAlgorithm.values.toVector.map(_.id),
      Vector(0x0001, 0x0002, 0x0003, 0x0004, 0xf001, 0xf101, 0xf102, 0xf103, 0xf104, 0xf202, 0xf301)
    )
    assertEquals(PqAlgorithm.fromId(0xf201), None)
  }

  test("every scheme takes its kinds at their sizes and refuses one byte less or more") {
    val listed = sizes.map((a, k, _, _) => (a, k)).toSet
    for
      algorithm <- PqAlgorithm.values.toVector
      kind <- PqKind.values.toVector
    do
      assertEquals(
        algorithm.bodySize(kind).isDefined,
        listed((algorithm, kind)),
        s"$algorithm $kind"
      )
    sizes.foreach { (algorithm, kind, min, max) =>
      val name = s"$algorithm $kind"
      assert(PqObject.parse(made(algorithm.id, kind.tag, min)).isRight, name)
      assert(PqObject.parse(made(algorithm.id, kind.tag, max)).isRight, name)
      assert(PqObject.parse(made(algorithm.id, kind.tag, min - 1)).isLeft, name)
      assert(PqObject.parse(made(algorithm.id, kind.tag, max + 1)).isLeft, name)
    }
  }

  test("parseAs refuses an object of another kind") {
    val key = made(PqAlgorithm.FnDsa512.id, 1, 897)
    assert(PqObject.parseAs(key, PqKind.PublicKey).isRight)
    assertEquals(
      PqObject.parseAs(key, PqKind.Signature),
      Left(Malformed.OtherKind(PqKind.PublicKey, PqKind.Signature))
    )
  }

  test("the roles: signature keys and signatures of any scheme but the VRF's and the KES's") {
    val fnKey = made(PqAlgorithm.FnDsa512.id, 1, 897)
    val fnSig = made(PqAlgorithm.FnDsa512.id, 2, 666)
    val kesKey = made(PqAlgorithm.Sum6KesFnDsa512.id, 1, 32)
    val kesSig = made(PqAlgorithm.Sum6KesFnDsa512.id, 2, 2780)
    val compactSig = made(PqAlgorithm.HashedCompactSum6KesFnDsa512.id, 2, 1755)
    val vrfKey = made(PqAlgorithm.LaV128Fs.id, 1, 6144)
    val vrfProof = made(PqAlgorithm.LaV128Fs.id, 3, 14000)
    val votes = made(PqAlgorithm.FnDsa512VoteList.id, 2, 666)
    val classical = Bytes(Vector.fill(32)(1.toByte))

    assert(PqObject.signaturePublicKey(fnKey).isDefined)
    // IsSignaturePublicKeyObject excludes only the VRF's key (pqcrypto/config.go:118-121)
    assert(PqObject.signaturePublicKey(kesKey).isDefined)
    assert(PqObject.signaturePublicKey(vrfKey).isEmpty)
    assert(PqObject.signaturePublicKey(fnSig).isEmpty)
    assert(PqObject.signaturePublicKey(classical).isEmpty)

    assert(PqObject.signature(fnSig).isDefined)
    assert(PqObject.signature(votes).isDefined)
    assert(PqObject.signature(kesSig).isEmpty)
    assert(PqObject.signature(compactSig).isEmpty)
    assert(PqObject.signature(fnKey).isEmpty)

    assert(PqObject.kesSignature(kesSig).isDefined)
    assert(PqObject.kesSignature(compactSig).isDefined)
    assert(PqObject.kesSignature(fnSig).isEmpty)
    val mlDsaKes = made(PqAlgorithm.Sum6KesMlDsa44.id, 2, 5364)
    val mlDsaCompact = made(PqAlgorithm.HashedCompactSum6KesMlDsa44.id, 2, 3924)
    assert(PqObject.kesSignature(mlDsaKes).isDefined)
    assert(PqObject.kesSignature(mlDsaCompact).isDefined)
    assert(PqObject.signature(mlDsaKes).isEmpty)
    assert(PqObject.signature(mlDsaCompact).isEmpty)

    assert(PqObject.vrfPublicKey(vrfKey).isDefined)
    assert(PqObject.vrfPublicKey(fnKey).isEmpty)
    assert(PqObject.vrfProof(vrfProof).isDefined)
    assert(PqObject.vrfProof(vrfKey).isEmpty)
  }
