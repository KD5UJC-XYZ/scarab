// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.babbage

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Block, DecodeField, LedgerDecodeError, TxEnvelope}
import xyz.kd5ujc.scarab.ledger.era.{EraTxError, IsPhase2Valid, TranslationCorpus}
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTx
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** `TranslateEra BabbageEra (Tx TopTx)` ([[BabbageTx.translate]], cardano-ledger f649f975
  * `eras/babbage/impl/src/Cardano/Ledger/Babbage/Translation.hs:61-78`) on every recorded Alonzo
  * transaction the corpus holds ([[TranslationCorpus]]) and the Preview ImmutableDB chunks', at
  * every layout. The reference writes each part as the bytes Alonzo memoized and reads it with
  * Babbage's decoder at Babbage's lowest version, so it carries a transaction exactly when
  * Babbage's decoders accept those parts, and refuses it with the refusal of the first part they
  * refuse: here, Babbage's decoders on the same bytes ([[BabbageTx.decode]]).
  */
class BabbageTxTranslationSuite extends munit.FunSuite:
  import TranslationCorpus.*

  private val layouts: Vector[StateLayout] = StateLayout.values.toVector

  private def parts(tx: AlonzoTx): Block.Transaction =
    Block.Transaction(
      tx.body.raw,
      tx.wits.raw,
      tx.auxData.map(_.raw),
      tx.isValid == IsPhase2Valid.Phase2Valid
    )

  private def partsOf(tx: BabbageTx): Block.Transaction =
    Block.Transaction(
      tx.body.raw,
      tx.wits.raw,
      tx.auxData.map(_.raw),
      tx.isValid == IsPhase2Valid.Phase2Valid
    )

  // Babbage's decoders on the parts of `t`: the transaction, or the first part refused and why
  private def babbage(
      t: Block.Transaction,
      l: StateLayout
  ): Either[(BabbageTxPart, EraTxError), BabbageTx] =
    for
      _ <- BabbageTxBody.decode(t.body, l).leftMap(BabbageTxPart.TxBody -> _)
      _ <- BabbageTxWits.decode(t.witnesses).leftMap(BabbageTxPart.TxWitness -> _)
      _ <- t.auxiliaryData.traverse(BabbageTxAuxData.decode).leftMap(BabbageTxPart.AuxData -> _)
      tx <- BabbageTx.decode(t, l).leftMap(e => fail(s"the parts read, the whole refused: $e"))
    yield tx

  // The translation of `alonzo` at `l` as Babbage's decoders read its parts; whether it carried.
  private def same(what: String, alonzo: AlonzoTx, l: StateLayout): Boolean =
    val expected = babbage(parts(alonzo), l)
    BabbageTx.translate(alonzo, l) match
      case Right(tx) =>
        assertEquals(expected, Right(tx), s"$what at $l")
        assertEquals(partsOf(tx), parts(alonzo), s"$what at $l: the parts' bytes and the flag")
        assertEquals(tx.body.id, alonzo.body.id, s"$what at $l: the id")
        true
      case Left(BabbageTxTranslationError.Undecodable(part, cause)) =>
        assertEquals(expected.map(_ => ()), Left((part, cause)), s"$what at $l")
        false

  private def alonzo(what: String, t: Block.Transaction): AlonzoTx =
    AlonzoTx
      .decode(t, StateLayout.Node11_1)
      .fold(e => fail(s"$what: Alonzo's decoder refuses it: $e"), identity)

  private def alonzoWhole(what: String, raw: Bytes): AlonzoTx =
    AlonzoTx
      .fromEnvelope(raw, StateLayout.Node11_1)
      .fold(e => fail(s"$what: Alonzo's decoder refuses it: $e"), identity)

  private lazy val recorded: Vector[(String, AlonzoTx)] =
    (blockTxs(
      Era.Alonzo,
      Vector(
        "fixtures/eras/blocks.hex",
        "fixtures/chain-dep/blocks.hex",
        "fixtures/preview/alonzo-first-20.hex",
        "fixtures/preview/alonzo-txs.hex"
      )
    ) ++ contextTxs(Vector("alonzo-pv5", "alonzo-pv6")) ++
      xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTestKit.immutablePreviewTxs.zipWithIndex
        .map((t, i) => s"immutable transaction $i" -> t))
      .map((what, t) => what -> alonzo(what, t)) ++
      envelopes("alonzo").map((what, raw) => what -> alonzoWhole(what, raw))

  test("every recorded Alonzo transaction translates as Babbage's decoders read its parts") {
    // at each layout, the transactions refused there and why
    def refused(l: StateLayout) = recorded.flatMap((what, tx) =>
      Option.when(!same(what, tx, l))(what -> BabbageTx.translate(tx, l).swap.toOption)
    )
    assertEquals(recorded.size, 30)
    // one: the Preview transaction proposing `d` (key 12 of Alonzo's parameter update), which
    // Babbage's parameter update does not have
    val expected =
      Vector(
        "fixtures/preview/alonzo-txs.hex transaction 0" -> Some(
          BabbageTxTranslationError.Undecodable(
            BabbageTxPart.TxBody,
            EraTxError.Decode(LedgerDecodeError.UnknownKey(DecodeField.ParameterUpdate, 12))
          )
        )
      )
    layouts.foreach(l => assertEquals(refused(l), expected, s"at $l"))
  }

  test("a transaction marked invalid is carried with its flag") {
    val invalid = recorded.filter(_._2.isValid == IsPhase2Valid.Phase2Invalid)
    assert(invalid.nonEmpty)
    invalid.foreach((what, tx) =>
      assertEquals(
        BabbageTx.translate(tx, StateLayout.Node11_1).map(_.isValid),
        Right(IsPhase2Valid.Phase2Invalid),
        what
      )
    )
  }

  test("the whole transaction is written anew: a list received indefinite, or of three, is four") {
    Vector(
      "alonzo transaction indefinite with its flag",
      "alonzo transaction without its flag with auxiliary data",
      "alonzo transaction indefinite without its flag with auxiliary data"
    ).foreach { name =>
      val raw = envelopes("alonzo").collectFirst { case (`name`, r) => r }.getOrElse(fail(name))
      val xs = items(raw)
      val tx = BabbageTx
        .translate(alonzoWhole(name, raw), StateLayout.Node11_1)
        .fold(e => fail(s"$name: $e"), identity)
      // the parts as they arrived, the list and the flag written anew
      val aux = xs.last.original
      val written = Bytes.fromArray(Array(0x84.toByte)) ++ xs(0).original ++ xs(1).original ++
        Bytes.fromArray(Array(0xf5.toByte)) ++ aux
      assertEquals(TxEnvelope.envelope(partsOf(tx)), written, name)
      assertNotEquals(written, raw, name)
      assertEquals(tx.body.raw, xs(0).original, name)
    }
  }

  test("a body whose bytes are not canonical keeps them, and its id") {
    val raw = envelopes("alonzo")
      .collectFirst { case ("alonzo transaction with its flag", r) => r }
      .getOrElse(fail("no row"))
    val xs = items(raw)
    val body = xs(0).original
    val head = body.toArray(0) & 0xff
    // the map's head written long: `b9 00 0n` for `an`
    val long = Bytes.fromArray(Array(0xb9.toByte, 0.toByte, (head - 0xa0).toByte)) ++ body.drop(1)
    val alonzoTx =
      alonzo("long head", Block.Transaction(long, xs(1).original, None, isValid = true))
    val tx = BabbageTx
      .translate(alonzoTx, StateLayout.Node11_1)
      .fold(e => fail(s"long head: $e"), identity)
    assertEquals(tx.body.raw, long)
    assertEquals(tx.body.id, alonzoTx.body.id)
    assertNotEquals(
      tx.body.id,
      alonzo("short", Block.Transaction(body, xs(1).original, None, true)).body.id
    )
  }

  test("an Alonzo transaction proposing `d` is refused: Babbage's parameters have none") {
    val raw = envelopes("alonzo")
      .collectFirst { case ("alonzo transaction with its flag", r) => r }
      .getOrElse(fail("no row"))
    val xs = items(raw)
    // `6: [{genesis hash: {12: 0/1}}, 0]`: Alonzo's update of `d` (key 12, a unit interval),
    // which Babbage's `PParamsUpdate` drops
    val update = hex("82a1581c" + "00" * 28 + "a10cd81e82000100")
    val body = withEntry(xs(0).original, 6, update)
    val t = Block.Transaction(body, xs(1).original, None, isValid = true)
    val alonzoTx = alonzo("d update", t)
    layouts.foreach { l =>
      BabbageTx.translate(alonzoTx, l) match
        case Left(BabbageTxTranslationError.Undecodable(BabbageTxPart.TxBody, cause)) =>
          assertEquals(BabbageTx.decode(t, l), Left(cause))
        case other => fail(s"at $l: $other")
    }
  }
