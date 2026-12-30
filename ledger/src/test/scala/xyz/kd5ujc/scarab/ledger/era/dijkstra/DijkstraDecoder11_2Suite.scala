// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.dijkstra

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.bls.{BlsError, BlsFixtures, Operand}
import xyz.kd5ujc.scarab.ledger.{DecodeField, DecodeSite, LedgerDecodeError}
import xyz.kd5ujc.scarab.ledger.era.{BothLevels, EraTxBody, EraTxError, TxLevel}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** Where the Dijkstra decoder release 11.2 submits transactions to (cardano-ledger 29a7d656) reads
  * other bytes than the Leios build's and 12.0's: an empty set of guards, a purpose named twice in
  * the redeemers' map, and a pool's voting key and proof. The other builds read as they did;
  * release 11.1 refuses each here.
  */
class DijkstraDecoder11_2Suite extends FunSuite:
  private val others = ReferenceBuild.values.toVector.filterNot(_ == ReferenceBuild.Release11_2)

  private def read(
      raw: String,
      build: ReferenceBuild
  ): Either[LedgerDecodeError, DijkstraTx[TxLevel.Top]] =
    DijkstraTx.fromSubmission(BlsFixtures.hex(raw), build).left.map {
      case EraTxError.Decode(e) => e
      case other                => fail(s"not the decoder's refusal: $other")
    }

  // the mempool form of the body `{0: [], 1: [], 2: 0}` with one more field, and of its witnesses
  private def withField(field: String): String = s"83a4008001800200${field}a0f6"
  private def withWitness(field: String): String = s"83a3008001800200a1${field}f6"
  // the same field in the body of the one sub-transaction of that transaction
  private def withSubField(field: String): String =
    withField(s"178183a300800180${field}a0f6")

  private val levels: Vector[(String, String => String)] =
    Vector("top" -> (withField(_)), "sub" -> (withSubField(_)))

  test("an empty set of guards, tagged or not, at both levels: 11.2 reads it, the others refuse") {
    for
      (level, at) <- levels
      set <- Vector("80", "d9010280", "9fff")
    do
      val raw = at(s"0e$set")
      assert(read(raw, ReferenceBuild.Release11_2).isRight, s"$level $set")
      others.foreach(b =>
        assertEquals(
          read(raw, b),
          Left(LedgerDecodeError.Empty(DecodeField.Guards)),
          s"$level $set ${b.name}"
        )
      )
  }

  test("a guard given twice is refused by every build") {
    val guard = s"8200581c${"4b" * 28}"
    for
      (level, at) <- levels
      build <- ReferenceBuild.values
    do
      assert(read(at(s"0e81$guard"), build).isRight, s"$level ${build.name}")
      assert(
        read(at(s"0e82$guard$guard"), build) match {
          case Left(LedgerDecodeError.DuplicateElement(_)) => true
          case _                                           => false
        },
        s"$level ${build.name}"
      )
  }

  test("a purpose named twice in the redeemers' map: 11.2 keeps the last, the others refuse") {
    def redeemer(data: String, units: String) = s"820000" + s"82$data$units"
    val first = redeemer("01", "820101")
    val last = redeemer("02", "820202")
    val twice = withWitness(s"05a2$first$last")
    val read11_2 = read(twice, ReferenceBuild.Release11_2).fold(e => fail(e.message), identity)
    val alone = read(withWitness(s"05a1$last"), ReferenceBuild.Release11_2)
      .fold(e => fail(e.message), identity)
    assertEquals(read11_2.wits.redeemers.entries, alone.wits.redeemers.entries)
    assertEquals(read11_2.wits.redeemers.entries.size, 1)
    others.foreach(b =>
      assertEquals(
        read(twice, b),
        Left(
          LedgerDecodeError.DuplicateElement(DecodeField.Redeemers / DecodeSite.Qualifier.Key)
        ),
        b.name
      )
    )
    ReferenceBuild.values.foreach(b =>
      assertEquals(
        read(withWitness("05a0"), b),
        Left(LedgerDecodeError.Empty(DecodeField.Redeemers)),
        b.name
      )
    )
  }

  private val pool = BlsFixtures.devnetPools.head
  private val compressedProof = BlsFixtures.compressed(pool.pop)

  private def bytes(b: Bytes): String =
    if b.size < 24 then f"${0x40 + b.size}%02x" + b.hex else f"58${b.size}%02x" + b.hex

  // a pool registration whose voting key and proof are the items given
  private def registering(key: String, proof: String): String =
    withField(
      s"04818b03581c${"50" * 28}5820${"51" * 32}82$key${proof}0000d81e820001" +
        s"581de0${"52" * 28}8080f6"
    )

  test("a pool's voting key and proof: 11.2 reads the compressed forms alone, whole or in chunks") {
    def chunks(b: Bytes) =
      "5f" + bytes(Bytes(b.value.take(40))) + bytes(Bytes(b.value.drop(40))) + "ff"
    val compressed = registering(bytes(pool.vk.compressed), bytes(compressedProof))
    val inChunks = registering(chunks(pool.vk.compressed), chunks(compressedProof))
    val uncompressed = registering(bytes(pool.vk.bytes), bytes(pool.pop.bytes))
    val build = ReferenceBuild.Release11_2
    Vector(compressed, inChunks).foreach { raw =>
      val tx = read(raw, build).fold(e => fail(e.message), identity)
      assertEquals(EraTxBody.dijkstra.certs(tx.body)(using BothLevels.Top).size, 1)
    }
    assertEquals(
      read(uncompressed, build),
      Left(
        LedgerDecodeError.LeiosCertificate(BlsError.WrongLength(Operand.VerificationKey, 96, 192))
      )
    )
    assertEquals(
      read(registering(bytes(pool.vk.compressed), bytes(pool.pop.bytes)), build),
      Left(
        LedgerDecodeError.LeiosCertificate(BlsError.WrongLength(Operand.ProofOfPossession, 48, 96))
      )
    )
    Vector(ReferenceBuild.Leios, ReferenceBuild.Release12_0).foreach { b =>
      assert(read(uncompressed, b).isRight, b.name)
      assertEquals(
        read(compressed, b),
        Left(
          LedgerDecodeError.LeiosCertificate(BlsError.WrongLength(Operand.VerificationKey, 192, 96))
        ),
        b.name
      )
    }
    Vector(compressed, uncompressed).foreach(raw =>
      assert(read(raw, ReferenceBuild.Release11_1).isLeft)
    )
  }

  test("a pool's voting key outside the subgroup or the identity is refused by 11.2") {
    val outside = BlsFixtures.serde(6)
    val identity = Bytes(0xc0.toByte +: Vector.fill(95)(0.toByte))
    Vector(
      outside -> BlsError.NotInSubgroup(Operand.VerificationKey),
      identity -> BlsError.Infinity(Operand.VerificationKey)
    ).foreach((key, why) =>
      assertEquals(
        read(registering(bytes(key), bytes(compressedProof)), ReferenceBuild.Release11_2),
        Left(LedgerDecodeError.LeiosCertificate(why))
      )
    )
  }
