// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.alonzo

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Block, DecodeField, LedgerDecodeError, Tx}
import xyz.kd5ujc.scarab.ledger.era.{EraTxError, IsPhase2Valid, TranslationCorpus}
import xyz.kd5ujc.scarab.ledger.era.mary.MaryTx
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** `TranslateEra AlonzoEra (Tx TopTx)` ([[AlonzoTx.translate]], cardano-ledger f649f975
  * `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Translation.hs:73-88`) on every recorded Mary
  * transaction the corpus holds ([[TranslationCorpus]]), at every layout. The reference writes each
  * part as the bytes Mary memoized and reads it with Alonzo's decoder at Alonzo's lowest version,
  * so it carries a transaction exactly when Alonzo's decoders accept those parts, and refuses it
  * with the refusal of the first part they refuse: here, Alonzo's decoders on the same bytes
  * ([[AlonzoTx.decode]]), and the flat decoder at Alonzo on the same parts.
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

  // Alonzo's decoders on the parts of `t`: the transaction, or the first part refused and why
  private def alonzo(
      t: Block.Transaction,
      l: StateLayout
  ): Either[(AlonzoTxPart, EraTxError), AlonzoTx] =
    for
      _ <- AlonzoTxBody.decode(t.body, l).leftMap(AlonzoTxPart.TxBody -> _)
      _ <- AlonzoTxWits.decode(t.witnesses).leftMap(AlonzoTxPart.TxWits -> _)
      _ <- t.auxiliaryData.traverse(AlonzoTxAuxData.decode).leftMap(AlonzoTxPart.TxAuxData -> _)
      tx <- AlonzoTx.decode(t, l).leftMap(e => fail(s"the parts read, the whole refused: $e"))
    yield tx

  // The translation of `mary` at `l` as Alonzo's decoders read its parts; whether it carried.
  private def same(what: String, mary: MaryTx, l: StateLayout): Boolean =
    val expected = alonzo(parts(mary), l)
    val flat = Tx.fromBlock(parts(mary), Era.Alonzo)
    AlonzoTx.translate(mary, l) match
      case Right(tx) =>
        assertEquals(expected, Right(tx), s"$what at $l")
        assertEquals(partsOf(tx), parts(mary), s"$what at $l: the parts' bytes and the flag")
        assertEquals(tx.body.id, mary.body.rep.id, s"$what at $l: the id")
        assert(flat.isRight, s"$what: the flat decoder at Alonzo refuses it: $flat")
        true
      case Left(AlonzoTxTranslationError.Undecodable(part, cause)) =>
        assertEquals(expected.map(_ => ()), Left((part, cause)), s"$what at $l")
        assert(flat.isLeft, s"$what: the flat decoder at Alonzo accepts it")
        false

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
    def refused(l: StateLayout) = recorded.flatMap((what, tx) =>
      Option.when(!same(what, tx, l))(what -> AlonzoTx.translate(tx, l).swap.toOption)
    )
    assertEquals(recorded.size, 21)
    // none is refused: no recorded Mary transaction proposes the minimum UTxO value (key 15)
    layouts.foreach(l => assertEquals(refused(l), Vector.empty, s"at $l"))
  }

  test("every translated transaction passes phase two, and is written as Alonzo's list of four") {
    recorded.foreach { (what, m) =>
      AlonzoTx.translate(m, StateLayout.Node11_1).foreach { tx =>
        assertEquals(tx.isValid, IsPhase2Valid.Phase2Valid, what)
        val p = parts(m)
        assertEquals(
          Tx.envelope(partsOf(tx)),
          Bytes.fromArray(Array(0x84.toByte)) ++ p.body ++ p.witnesses ++
            Bytes.fromArray(Array(0xf5.toByte)) ++
            p.auxiliaryData.getOrElse(Bytes.fromArray(Array(0xf6.toByte))),
          what
        )
      }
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
