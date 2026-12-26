// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.Block
import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.era.{EraTxBody, PParams, ScriptIntegrity as EraScriptIntegrity}
import xyz.kd5ujc.scarab.ledger.era.babbage.{BabbagePParams, BabbageTx}
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayPParams, ConwayTx}
import xyz.kd5ujc.scarab.ledger.state.{Babbage, Conway}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}
import scala.jdk.CollectionConverters.*

/** The script data hash of a transaction without redeemers, on the real Preview chain.
  *
  * `fixtures/preview/empty-redeemers.hex` holds six blocks found by scanning the whole Preview
  * chain for transactions that carry datums, no redeemers and no Plutus language (supplemental
  * datums for outputs with a datum hash): two Babbage blocks (one with the redeemers key absent,
  * one with an explicit empty array `0x80`) and four Conway blocks (protocol 9, 10, 11 and 12). The
  * ledger hashes `originalBytes` of the redeemers, and an absent field is the encoding of an empty
  * `Redeemers` in the era's lowest protocol version: an empty list (`0x80`) before Conway, an empty
  * map (`0xa0`) from Conway (`Cardano.Ledger.Alonzo.TxWits`, `RedeemersRaw`;
  * `Cardano.Ledger.Alonzo.Tx`, `originalBytes (ScriptIntegrity ...)`). The hash is
  * `blake2b-256(redeemers ++ datums ++ 0xa0)`.
  *
  * No Alonzo transaction of this shape exists on Preview; the Alonzo case follows the same code as
  * Babbage and is covered by [[ScriptIntegritySuite]] only.
  */
class PreviewEmptyRedeemersSuite extends FunSuite:
  private val blocks: Vector[Block.Shelley] =
    Files
      .readAllLines(Path.of("fixtures/preview/empty-redeemers.hex"))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(l => Bytes.fromHex(l).fold(e => fail(e.toString), identity))
      .map(Block.decodeShelley(_).fold(e => fail(e.message), identity))
      .collect { case b: Block.Shelley => b }

  /** The ledger's protocol major: the header's, except that a Babbage block never runs above 8. */
  private def ledgerMajor(b: Block.Shelley): Int =
    val v = b.header.protocolVersion._1.toInt
    if b.era.toString == "Babbage" then math.min(v, 8) else v

  private enum DecodedTx:
    case InBabbage(tx: BabbageTx)
    case InConway(tx: ConwayTx)

  private final case class Case(b: Block.Shelley, raw: Block.Transaction, tx: DecodedTx):
    def bodyId: Bytes = tx match
      case DecodedTx.InBabbage(t) =>
        EraTxBody.babbage.id[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](t.body)(using
          EraTxBody.babbage.top
        )
      case DecodedTx.InConway(t) =>
        EraTxBody.conway.id[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](t.body)(using
          EraTxBody.conway.top
        )
    def scriptDataHash: Option[Bytes] = tx match
      case DecodedTx.InBabbage(t) =>
        EraTxBody.babbage
          .scriptIntegrityHash[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](t.body)(using
            EraTxBody.babbage.top
          )
      case DecodedTx.InConway(t) =>
        EraTxBody.conway.scriptIntegrityHash[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](t.body)(using
          EraTxBody.conway.top
        )
    def redeemersIsEmpty: Boolean = tx match
      case DecodedTx.InBabbage(t) => t.wits.redeemers.entries.isEmpty
      case DecodedTx.InConway(t)  => t.wits.redeemers.entries.isEmpty
    def redeemersRaw: Option[Bytes] = tx match
      case DecodedTx.InBabbage(t) => t.wits.redeemers.raw
      case DecodedTx.InConway(t)  => t.wits.redeemers.raw
    def datumsNonEmpty: Boolean = tx match
      case DecodedTx.InBabbage(t) => t.wits.datums.datums.nonEmpty
      case DecodedTx.InConway(t)  => t.wits.datums.datums.nonEmpty
    def hasPlutus: Boolean = tx match
      case DecodedTx.InBabbage(t) =>
        t.wits.scripts.values
          .exists(xyz.kd5ujc.scarab.ledger.era.EraScript.babbage.toPlutusScript(_).nonEmpty)
      case DecodedTx.InConway(t) =>
        t.wits.scripts.values
          .exists(xyz.kd5ujc.scarab.ledger.era.EraScript.conway.toPlutusScript(_).nonEmpty)

    def integrityHash(major: Int): Option[Bytes] =
      val pp = TestLedger.params(major)
      tx match
        case DecodedTx.InBabbage(t) =>
          given EraTxBody.babbage.Level[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top] =
            EraTxBody.babbage.top
          EraScriptIntegrity
            .mkScriptIntegrity[Babbage, xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](
              PParams[Babbage](
                BabbagePParams.fromStored(pp).fold(e => fail(e.toString), identity)
              ),
              t,
              Set.empty
            )
            .map(EraScriptIntegrity.hashScriptIntegrity(_))
        case DecodedTx.InConway(t) =>
          given EraTxBody.conway.Level[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top] =
            EraTxBody.conway.top
          EraScriptIntegrity
            .mkScriptIntegrity[Conway, xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](
              PParams[Conway](
                ConwayPParams.fromStored(pp).fold(e => fail(e.toString), identity)
              ),
              t,
              Set.empty
            )
            .map(EraScriptIntegrity.hashScriptIntegrity(_))

    def otherEraIntegrityHash(major: Int): Option[Bytes] =
      val pp = TestLedger.params(major)
      val alternateEmpty = (if b.era == Era.Conway then 0x80 else 0xa0).toByte
      val raw = tx match
        case DecodedTx.InBabbage(t) =>
          given EraTxBody.babbage.Level[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top] =
            EraTxBody.babbage.top
          EraScriptIntegrity
            .mkScriptIntegrity[Babbage, xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](
              PParams[Babbage](
                BabbagePParams.fromStored(pp).fold(e => fail(e.toString), identity)
              ),
              t,
              Set.empty
            )
            .map(EraScriptIntegrity.originalBytes(_))
        case DecodedTx.InConway(t) =>
          given EraTxBody.conway.Level[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top] =
            EraTxBody.conway.top
          EraScriptIntegrity
            .mkScriptIntegrity[Conway, xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](
              PParams[Conway](
                ConwayPParams.fromStored(pp).fold(e => fail(e.toString), identity)
              ),
              t,
              Set.empty
            )
            .map(EraScriptIntegrity.originalBytes(_))
      raw.map(bs => Blake2b.hash256.hash(Bytes(alternateEmpty +: bs.value.drop(1))))

  private val cases: Vector[Case] =
    for
      b <- blocks
      t <- b.transactions
      decoded = b.era match
        case Era.Babbage =>
          DecodedTx.InBabbage(
            BabbageTx.decode(t, StateLayout.Node11_1).fold(e => fail(e.toString), identity)
          )
        case Era.Conway =>
          DecodedTx.InConway(
            ConwayTx.decode(t, StateLayout.Node11_1).fold(e => fail(e.toString), identity)
          )
        case other => fail(s"unexpected fixture era $other")
      c = Case(b, t, decoded)
      if c.redeemersIsEmpty && c.scriptDataHash.isDefined
    yield c

  test("every fixture block holds transactions with datums, no redeemers and a hash") {
    assertEquals(blocks.size, 6)
    blocks.foreach { b =>
      assert(cases.exists(_.b eq b), s"slot ${b.header.slot}")
    }
    cases.foreach { c =>
      assert(c.datumsNonEmpty)
      assert(!c.hasPlutus)
    }
  }

  test("the recomputed hash equals the chain's: 0x80 before Conway, 0xa0 from Conway") {
    cases.foreach { c =>
      val major = ledgerMajor(c.b)
      assertEquals(
        c.integrityHash(major),
        c.scriptDataHash,
        s"slot ${c.b.header.slot} protocol $major tx ${c.bodyId.hex}"
      )
    }
  }

  test("for an absent redeemers field the other encoding does not match the chain") {
    cases.filter(_.redeemersRaw.isEmpty).foreach { c =>
      val major = ledgerMajor(c.b)
      assertNotEquals(
        c.otherEraIntegrityHash(major),
        c.scriptDataHash,
        s"slot ${c.b.header.slot}"
      )
    }
  }

  test("an explicit empty array in a Babbage witness set is hashed as written") {
    val explicit = cases.filter(_.redeemersRaw.exists(_.hex == "80"))
    assert(explicit.nonEmpty)
    explicit.foreach { c =>
      assertEquals(c.b.era.toString, "Babbage")
      assertEquals(
        c.integrityHash(ledgerMajor(c.b)),
        c.scriptDataHash
      )
    }
  }

  test("the fixtures cover Babbage (protocol 7) and Conway at protocol 9, 10, 11 and 12") {
    assertEquals(
      blocks.map(b => b.era.toString -> b.header.protocolVersion._1.toInt).toSet,
      Set("Babbage" -> 7, "Conway" -> 9, "Conway" -> 10, "Conway" -> 11, "Conway" -> 12)
    )
  }

  test("changing only the protocol version leaves each era's absent-redeemer hash unchanged") {
    cases.filter(_.redeemersRaw.isEmpty).foreach { c =>
      for major <- Vector(4, 6, 8, 9, 12) do
        assertEquals(
          c.integrityHash(major),
          c.scriptDataHash,
          s"${c.b.era} at protocol $major, slot ${c.b.header.slot}"
        )
    }
  }
