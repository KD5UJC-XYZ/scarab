// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.dijkstra

import io.circe.{Json, parser}
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Node}
import xyz.kd5ujc.scarab.crypto.bls.{BlsError, DingoFnDsaVoteVectors as V, Operand}
import xyz.kd5ujc.scarab.ledger.{CborRead, LedgerDecodeError}
import xyz.kd5ujc.scarab.ledger.dijkstra.DijkstraCert

/** A pool registration whose `leiosKey` is an FN-DSA-512 key, as gouroboros writes it, with the
  * verdicts of its POOL rule (`fixtures/pq/dingo-fndsa-votes/pool-registration.json`, the README of
  * `fixtures/pq` has its provenance). Gouroboros decodes the certificate, and its POOL rule refuses
  * the key in a valid transaction, a post-quantum encoding being no encoding Dingo configures
  * (gouroboros bf8e7766 `ledger/dijkstra/rules.go:1252-1345`,
  * `ledger/common/dijkstra_bls.go:43-84`; dingo 679bebd `config/cardano/dijkstra_bls.go:39-110`):
  * an FN-DSA-512 key is registered by a genesis only. Scarab's block decoder refuses the key, as it
  * refuses any key that is not a BLS one, so a valid transaction that carries one is refused by
  * both; the same certificate without a key is read.
  */
class DingoFnDsaPoolRegistrationSuite extends FunSuite:
  private def right[E, A](e: Either[E, A]): A = e.fold(x => fail(x.toString), identity)

  private lazy val fixture: Json =
    val path = Path.of("fixtures", "pq", "dingo-fndsa-votes", "pool-registration.json")
    right(parser.parse(new String(Files.readAllBytes(path), "UTF-8")))

  private def field[A: io.circe.Decoder](name: String): A =
    right(fixture.hcursor.downField(name).as[A])
  private def node(hex: String): Node = right(CborRead.decode(right(Bytes.fromHex(hex))))

  private def verdict(name: String): String =
    right(fixture.hcursor.downField("results").as[Vector[Json]])
      .find(_.hcursor.downField("name").as[String].contains(name))
      .flatMap(_.hcursor.downField("verdict").as[String].toOption)
      .getOrElse(fail(s"no verdict for $name"))

  test("gouroboros decodes the registration and its POOL rule refuses the FN-DSA-512 key") {
    assertEquals(field[String]("keyName"), V.registrations.head.name)
    assertEquals(field[String]("keyEncoding"), "post-quantum")
    assertEquals(field[Boolean]("certificateDecodes"), true)
    assertEquals(field[Boolean]("decodedKeyEqual"), true)
    val refused = "BlsKeyWrongEncoding(expected=uncompressed, actual=post-quantum)"
    Vector("top-level", "sub-transaction").foreach { where =>
      assertEquals(verdict(s"FN-DSA-512 leiosKey, default (Dingo's) encoding, $where"), refused)
      assertEquals(verdict(s"no leiosKey, default encoding, $where"), "accepted")
    }
  }

  test("the block decoder refuses the FN-DSA-512 key as no BLS key, and reads the keyless form") {
    val key = V.registrations.head.publicKey
    val cbor = field[String]("certificateCbor")
    assert(cbor.contains(key.hex), "the certificate holds the vectors' key")
    DijkstraCert.decode(node(cbor)) match
      case Left(LedgerDecodeError.LeiosCertificate(BlsError.WrongLength(o, 192, n))) =>
        assertEquals((o, n), (Operand.VerificationKey, key.size))
      case other => fail(s"not refused as a BLS key: $other")
    DijkstraCert.decode(node(field[String]("keylessCertificateCbor"))) match
      case Right(DijkstraCert.RegisterPool(params)) => assertEquals(params.blsKey, None)
      case other                                    => fail(s"not read: $other")
  }
