// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.alonzo

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Block, DecodeField, LedgerDecodeError, Tx}
import xyz.kd5ujc.scarab.ledger.era.{EraTxError, IsPhase2Valid, TranslationCorpus}
import xyz.kd5ujc.scarab.ledger.era.mary.MaryTx
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** `TranslateEra AlonzoEra (Tx TopTx)` ([[AlonzoTx.translate]], cardano-ledger f649f975
  * `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Translation.hs:73-88`) on every recorded Mary
  * transaction the corpus holds ([[TranslationCorpus]]), at every layout. The reference writes each
  * part as the bytes Mary memoized and reads it with Alonzo's decoder at Alonzo's lowest version.
  * Every recorded one carries: it is the transaction Alonzo's block decoder makes of the same parts
  * ([[AlonzoTx.decode]]), the flat decoder at Alonzo reads them, and the accepted envelopes come
  * out as the reference relays and hashes them. The refusals and their labels are pinned on crafted
  * parts.
  */
class AlonzoTxTranslationSuite extends munit.FunSuite:
  import TranslationCorpus.*

  private val layouts: Vector[StateLayout] = StateLayout.values.toVector

  // a Mary transaction's parts, with the flag the translation gives every one
  private def parts(tx: MaryTx): Block.Transaction =
    Block.Transaction(tx.body.rep.raw, tx.wits.raw, tx.auxData.map(_.rep.raw), isValid = true)

  private def partsOf(tx: AlonzoTx): Block.Transaction =
    Block.Transaction(
      tx.body.raw,
      tx.wits.raw,
      tx.auxData.map(_.raw),
      tx.isValid == IsPhase2Valid.Phase2Valid
    )

  // The translation of `mary` at `l`: Alonzo's transaction of the same parts, the flag true.
  private def carried(what: String, mary: MaryTx, l: StateLayout): Unit =
    AlonzoTx.translate(mary, l) match
      case Right(tx) =>
        assertEquals(AlonzoTx.decode(parts(mary), l), Right(tx), s"$what at $l")
        assertEquals(partsOf(tx), parts(mary), s"$what at $l: the parts' bytes and the flag")
        assertEquals(tx.body.id, mary.body.rep.id, s"$what at $l: the id")
        assert(Tx.fromBlock(parts(mary), Era.Alonzo).isRight, s"$what: the flat decoder refuses it")
      case Left(e) => fail(s"$what at $l: refused: $e")

  private def mary(what: String, t: Block.Transaction): MaryTx =
    MaryTx
      .decode(t, StateLayout.Node11_1)
      .fold(e => fail(s"$what: Mary's decoder refuses it: $e"), identity)

  private def maryWhole(what: String, raw: Bytes): MaryTx =
    MaryTx
      .fromEnvelope(raw, StateLayout.Node11_1)
      .fold(e => fail(s"$what: Mary's decoder refuses it: $e"), identity)

  private lazy val recorded: Vector[(String, MaryTx)] =
    blockTxs(
      Era.Mary,
      Vector(
        "fixtures/eras/blocks.hex",
        "fixtures/chain-dep/blocks.hex",
        "fixtures/mainnet/mary-garbage-address-block.hex"
      )
    ).map((what, t) => what -> mary(what, t)) ++
      (envelopes("mary") ++ refusalTxs("mary") ++ Vector(
        "mainnet Mary pointer transaction" -> hex(
          java.nio.file.Files
            .readString(java.nio.file.Path.of("fixtures/mainnet/mary-pointer-tx-9a47e091.hex"))
            .trim
        )
      )).map((what, raw) => what -> maryWhole(what, raw))

  test("every recorded Mary transaction translates as Alonzo's decoders read its parts") {
    assertEquals(recorded.size, 21)
    // none is refused: no recorded Mary transaction proposes the minimum UTxO value (key 15)
    layouts.foreach(l => recorded.foreach((what, tx) => carried(what, tx, l)))
  }

  test("each accepted Mary envelope translates to Alonzo's list of four, its id the reference's") {
    // the parts as the reference relays the Mary transaction (`wire`, a list of three), written
    // as Alonzo relays its transaction (`toCBORForMempoolSubmission`: a list of four, the flag
    // true), and the id the reference hashes (`txid`)
    val rows = relayed("mary")
    assertEquals(rows.size, 4)
    rows.foreach { (name, raw, wire, txid) =>
      val tx = AlonzoTx
        .translate(maryWhole(name, raw), StateLayout.Node11_1)
        .fold(e => fail(s"$name: $e"), identity)
      val xs = items(wire)
      assertEquals(xs.size, 3, name)
      assertEquals(tx.isValid, IsPhase2Valid.Phase2Valid, name)
      assertEquals(
        Tx.envelope(partsOf(tx)),
        Bytes.fromArray(Array(0x84.toByte)) ++ xs(0).original ++ xs(1).original ++
          Bytes.fromArray(Array(0xf5.toByte)) ++ xs(2).original,
        name
      )
      assertEquals(tx.body.id, txid, name)
    }
  }

  test("a body whose bytes are not canonical keeps them, and its id") {
    val raw = envelopes("mary")
      .collectFirst { case ("mary transaction definite", r) => r }
      .getOrElse(fail("no row"))
    val xs = items(raw)
    val body = xs(0).original
    val head = body.toArray(0) & 0xff
    // the map's head written long: `b9 00 0n` for `an`
    val long = Bytes.fromArray(Array(0xb9.toByte, 0.toByte, (head - 0xa0).toByte)) ++ body.drop(1)
    val maryTx = mary("long head", Block.Transaction(long, xs(1).original, None, isValid = true))
    val tx = AlonzoTx
      .translate(maryTx, StateLayout.Node11_1)
      .fold(e => fail(s"long head: $e"), identity)
    assertEquals(tx.body.raw, long)
    assertEquals(tx.body.id, maryTx.body.rep.id)
    assertNotEquals(
      tx.body.id,
      mary("short", Block.Transaction(body, xs(1).original, None, true)).body.rep.id
    )
  }

  test("a Mary transaction proposing the minimum UTxO value is refused: Alonzo's has no key 15") {
    val raw = envelopes("mary")
      .collectFirst { case ("mary transaction definite", r) => r }
      .getOrElse(fail("no row"))
    val xs = items(raw)
    // `6: [{genesis hash: {15: 1000000}}, 0]`: Mary's update of `minUTxOValue` (key 15), which
    // Alonzo's `PParamsUpdate` does not have
    val update = hex("82a1581c" + "00" * 28 + "a10f1a000f424000")
    val body = withEntry(xs(0).original, 6, update)
    val t = Block.Transaction(body, xs(1).original, None, isValid = true)
    val maryTx = mary("minUTxOValue update", t)
    layouts.foreach { l =>
      AlonzoTx.translate(maryTx, l) match
        case Left(AlonzoTxTranslationError.Undecodable(AlonzoTxPart.TxBody, cause)) =>
          assertEquals(
            cause,
            EraTxError.Decode(LedgerDecodeError.UnknownKey(DecodeField.ParameterUpdate, 15)),
            s"at $l"
          )
          assertEquals(AlonzoTx.decode(t, l), Left(cause), s"at $l")
        case other => fail(s"at $l: $other")
    }
  }

  // `translateEraThroughCBOR "TxWits"` and `"TxAuxData"` (`Translation.hs:80-81`, cardano-ledger
  // f649f975): no recorded or crafted Mary transaction reaches these labels, Alonzo's witness set
  // and auxiliary data reading the forms Mary's read; the labels and their order are pinned on the
  // parts' bytes ([[AlonzoTx.throughCbor]]).
  private val maryParts: Vector[Bytes] = items(
    envelopes("mary")
      .collectFirst { case ("mary transaction definite", r) => r }
      .getOrElse(fail("no row"))
  ).map(_.original)
  // a witness set with key 20, which Alonzo's does not have
  private val badWits = hex("a11480")
  // auxiliary data of the map tagged 259 with key 9, which Alonzo's does not have
  private val badAux = hex("d90103a10980")
  // a body proposing the minimum UTxO value, key 15, which Alonzo's update does not have
  private val badBody =
    withEntry(maryParts(0), 6, hex("82a1581c" + "00" * 28 + "a10f1a000f424000"))

  test("parts Alonzo refuses are named in the reference's order: body, witnesses, auxiliary data") {
    def at(body: Bytes, wits: Bytes, aux: Option[Bytes]) =
      AlonzoTx.throughCbor(body, wits, aux, StateLayout.Node11_1).map(_ => ())
    val unknownKey =
      (f: DecodeField, k: Int) => EraTxError.Decode(LedgerDecodeError.UnknownKey(f, k))
    val body = AlonzoTxTranslationError.Undecodable(
      AlonzoTxPart.TxBody,
      unknownKey(DecodeField.ParameterUpdate, 15)
    )
    val wits =
      AlonzoTxTranslationError.Undecodable(
        AlonzoTxPart.TxWits,
        EraTxError.Decode(LedgerDecodeError.UnknownFields(DecodeField.WitnessSet, Set(20)))
      )
    val aux = AlonzoTxTranslationError.Undecodable(
      AlonzoTxPart.TxAuxData,
      EraTxError.Decode(LedgerDecodeError.UnknownTag(DecodeField.AuxiliaryField, 9))
    )
    assertEquals(at(maryParts(0), maryParts(1), None), Right(()))
    assertEquals(at(maryParts(0), badWits, None), Left(wits))
    assertEquals(at(maryParts(0), maryParts(1), Some(badAux)), Left(aux))
    assertEquals(at(maryParts(0), badWits, Some(badAux)), Left(wits))
    assertEquals(at(badBody, badWits, Some(badAux)), Left(body))
  }
