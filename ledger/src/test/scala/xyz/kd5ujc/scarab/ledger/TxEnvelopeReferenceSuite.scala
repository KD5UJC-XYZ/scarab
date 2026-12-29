// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.syntax.all.*
import io.circe.{Decoder, parser}
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Value}
import xyz.kd5ujc.scarab.ledger.era.{EraTx, EraTxBody, EraTxError, IsPhase2Valid}
import xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTx
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTx
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTx
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTx
import xyz.kd5ujc.scarab.ledger.era.mary.MaryTx
import xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTx
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** A whole transaction as a client or a peer submits it: before Alonzo the `RecD` record
  * `ShelleyTx` (`eras/shelley/impl/src/Cardano/Ledger/Shelley/Tx.hs:184-192`, cardano-ledger
  * f649f975), a definite list of three or a detached record, never a non-empty indefinite list
  * (#688); from Alonzo `decodeRecordNamed "AlonzoTx"`
  * (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:532-553`), whose validity flag is read only
  * when the third item is a boolean, a transaction without it being valid (#699).
  *
  * `fixtures/reference/tx-envelope/cases.jsonl` holds the forms of each era with the verdict of the
  * unchanged released decoders and, for an accepted one, the transaction id they hash and the bytes
  * the node relays for it (its `encCBOR`). Each era's `fromEnvelope` must give the same verdict and
  * id, and from Alonzo [[TxEnvelope.envelope]] of the parts it read must be the relayed bytes.
  */
class TxEnvelopeReferenceSuite extends FunSuite:
  import TxEnvelopeReferenceSuite.*

  private val rows: Vector[Row] = load

  private def fromAlonzo(row: Row): Boolean = row.era.ordinal >= Era.Alonzo.ordinal

  private def readEnvelope(raw: Bytes, era: Era): Either[LedgerDecodeError, (Bytes, Boolean)] =
    def failDecode(
        r: Either[EraTxError, (Bytes, Boolean)]
    ): Either[LedgerDecodeError, (Bytes, Boolean)] =
      r.leftMap {
        case EraTxError.Decode(e) => e
        case other                => fail(s"unexpected era tx error: $other")
      }
    era match
      case Era.Shelley =>
        failDecode(
          ShelleyTx
            .fromEnvelope(raw, StateLayout.Node11_1)
            .map(t =>
              (
                EraTxBody.shelley.id[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](t.body)(using
                  EraTxBody.shelley.top
                ),
                true
              )
            )
        )
      case Era.Allegra =>
        failDecode(
          AllegraTx
            .fromEnvelope(raw, StateLayout.Node11_1)
            .map(t =>
              (
                EraTxBody.allegra.id[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](t.body)(using
                  EraTxBody.allegra.top
                ),
                true
              )
            )
        )
      case Era.Mary =>
        failDecode(
          MaryTx
            .fromEnvelope(raw, StateLayout.Node11_1)
            .map(t =>
              (
                EraTxBody.mary.id[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](t.body)(using
                  EraTxBody.mary.top
                ),
                true
              )
            )
        )
      case Era.Alonzo =>
        failDecode(
          AlonzoTx
            .fromEnvelope(raw, StateLayout.Node11_1)
            .map(t =>
              (
                EraTxBody.alonzo.id[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](t.body)(using
                  EraTxBody.alonzo.top
                ),
                EraTx.alonzo.isValid(t) == IsPhase2Valid.Phase2Valid
              )
            )
        )
      case Era.Babbage =>
        failDecode(
          BabbageTx
            .fromEnvelope(raw, StateLayout.Node11_1)
            .map(t =>
              (
                EraTxBody.babbage.id[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](t.body)(using
                  EraTxBody.babbage.top
                ),
                EraTx.babbage.isValid(t) == IsPhase2Valid.Phase2Valid
              )
            )
        )
      case Era.Conway =>
        failDecode(
          ConwayTx
            .fromEnvelope(raw, StateLayout.Node11_1)
            .map(t =>
              (
                EraTxBody.conway.id[xyz.kd5ujc.scarab.ledger.era.TxLevel.Top](t.body)(using
                  EraTxBody.conway.top
                ),
                EraTx.conway.isValid(t) == IsPhase2Valid.Phase2Valid
              )
            )
        )
      case Era.Byron | Era.Dijkstra =>
        fail(s"unexpected era in tx-envelope corpus: $era")

  test("the corpus covers every era, refused and accepted, with and without the flag") {
    // Dijkstra has no corpus here: its transactions are not decoded yet (#54)
    assertEquals(rows.map(_.era).toSet, Era.values.toSet - Era.Byron - Era.Dijkstra)
    assertEquals(rows.map(_.name).distinct.size, rows.size)
    for e <- rows.map(_.era).distinct do
      assert(rows.exists(r => r.era == e && r.accepted), s"no accepted $e case")
      assert(rows.exists(r => r.era == e && !r.accepted), s"no refused $e case")
    // #688: a non-empty indefinite envelope before Alonzo is refused, and taken from it
    assert(rows.exists(r => !fromAlonzo(r) && !r.accepted && r.name.endsWith(" indefinite")))
    assert(rows.exists(r => fromAlonzo(r) && r.accepted && r.name.contains(" indefinite ")))
    // #699: from Alonzo three items are a valid transaction
    for e <- List(Era.Alonzo, Era.Babbage, Era.Conway) do
      assert(rows.exists(r => r.era == e && r.accepted && r.name.endsWith(" without its flag")))
  }

  for row <- rows do
    test(row.name) {
      readEnvelope(row.raw, row.era) match
        case Right((txId, isValid)) =>
          assert(row.accepted, s"the reference refuses this encoding: ${row.failure}")
          row.txid.foreach(id => assertEquals(txId.hex, id, "the transaction id"))
          if fromAlonzo(row) then
            val parts = DetachedRecords
              .read(row.raw, Cbor.Limits(), DetachedRecords.Shapes.transaction(row.era))(
                LedgerDecodeError.Syntax(_)
              )(TxEnvelope.parts(_, row.era))
              .fold(e => fail(e.message), identity)
            assertEquals(parts.isValid, isValid)
            row.wire.foreach(w =>
              assertEquals(TxEnvelope.envelope(parts).hex, w, "the relayed bytes")
            )
        case Left(e) => assert(!row.accepted, s"the reference accepts this encoding: $e")
    }

  test("a transaction without its flag is valid, and the flag it carries is kept") {
    val by = rows.map(r => r.name -> r).toMap
    def read(name: String): Either[LedgerDecodeError, Boolean] =
      val row = by.getOrElse(name, fail(s"no case $name"))
      readEnvelope(row.raw, row.era).map(_._2)
    assertEquals(read("conway transaction without its flag"), Right(true))
    assertEquals(read("conway transaction with its flag false"), Right(false))
    assertEquals(
      read("shelley transaction indefinite"),
      Left(LedgerDecodeError.IndefiniteLength(DecodeField.Transaction))
    )
    def splitError(name: String): Either[LedgerDecodeError, Block.Transaction] =
      val row = by.getOrElse(name, fail(s"no case $name"))
      Cbor
        .decode(row.raw)
        .leftMap(LedgerDecodeError.Syntax(_))
        .flatMap(TxEnvelope.parts(_, row.era))
    assertEquals(
      splitError("conway transaction a flag and no auxiliary data"),
      Left(LedgerDecodeError.Syntax(Cbor.Error.UnexpectedEnd))
    )
    assertEquals(
      read("conway transaction a flag and no auxiliary data"),
      Left(LedgerDecodeError.Syntax(Cbor.Error.UnexpectedEnd))
    )
    assertEquals(
      splitError("conway transaction indefinite with a flag and no auxiliary data"),
      Left(
        LedgerDecodeError.Expected(
          DecodeField.AuxiliaryData,
          LedgerDecodeError.Shape.ArrayOrMap,
          Value.Simple(31)
        )
      )
    )
    assertEquals(
      read("conway transaction indefinite with a flag and no auxiliary data"),
      Left(
        LedgerDecodeError.Expected(
          DecodeField.AuxiliaryData,
          LedgerDecodeError.Shape.ArrayOrMap,
          Value.Simple(31)
        )
      )
    )
    assertEquals(
      splitError("conway transaction four items with null third"),
      Left(LedgerDecodeError.ArrayLength(DecodeField.Transaction, 3, 4))
    )
    assertEquals(
      read("conway transaction four items with null third"),
      Left(LedgerDecodeError.ArrayLength(DecodeField.Transaction, 3, 4))
    )
    assertEquals(
      splitError("conway transaction four items with auxiliary data third"),
      Left(LedgerDecodeError.ArrayLength(DecodeField.Transaction, 3, 4))
    )
    assertEquals(
      splitError("conway transaction indefinite four items with null third"),
      Left(LedgerDecodeError.IndefiniteLength(DecodeField.Transaction))
    )
    val badBody = Bytes.fromHex("8100").fold(e => fail(e.toString), identity)
    for era <- List(Era.Alonzo, Era.Babbage, Era.Conway) do
      assertEquals(
        readEnvelope(badBody, era),
        Left(
          LedgerDecodeError.Expected(
            DecodeField.TransactionBody,
            LedgerDecodeError.Shape.Map,
            Value.UInt(0)
          )
        )
      )
  }

object TxEnvelopeReferenceSuite:

  /** A line of the corpus. */
  final case class Row(
      name: String,
      era: Era,
      raw: Bytes,
      accepted: Boolean,
      failure: Option[String],
      txid: Option[String],
      wire: Option[String]
  )

  private val eras: Map[String, Era] = Era.values.map(e => e.toString.toLowerCase -> e).toMap

  private given Decoder[Row] = Decoder.instance { c =>
    def unknown(what: String) = io.circe.DecodingFailure(s"unknown $what", c.history)
    for
      name <- c.get[String]("name")
      era <- c.get[String]("era").flatMap(e => eras.get(e).toRight(unknown(s"era $e")))
      raw <- c
        .get[String]("bytes")
        .flatMap(h => Bytes.fromHex(h).leftMap(e => unknown(e.toString)))
      accepted <- c.get[Boolean]("accepted")
      fail <- c.get[Option[String]]("failure")
      txid <- c.get[Option[String]]("txid")
      wire <- c.get[Option[String]]("wire")
    yield Row(name, era, raw, accepted, fail, txid, wire)
  }

  def load: Vector[Row] =
    val path = Path.of("fixtures/reference/tx-envelope/cases.jsonl")
    Files
      .readAllLines(path)
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(line => parser.decode[Row](line).fold(e => sys.error(s"$path: $e"), identity))
