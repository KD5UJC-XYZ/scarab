// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.conway

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Block, DecodeField, LedgerDecodeError, TxEnvelope}
import xyz.kd5ujc.scarab.ledger.era.{EraTxError, IsPhase2Valid, TranslationCorpus}
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTx
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** `TranslateEra ConwayEra (Tx TopTx)` ([[ConwayTx.translate]], cardano-ledger f649f975
  * `eras/conway/impl/src/Cardano/Ledger/Conway/Translation.hs:89-103`) on every recorded Babbage
  * transaction the corpus holds ([[TranslationCorpus]]), at every layout. The reference writes each
  * part as the bytes Babbage memoized and reads it with Conway's decoder at Conway's lowest
  * version, so it carries a transaction exactly when Conway's decoders accept those parts, and
  * refuses it with the refusal of the first part they refuse: here, Conway's decoders on the same
  * bytes ([[ConwayTx.decode]]).
  */
class ConwayTxTranslationSuite extends munit.FunSuite:
  import TranslationCorpus.*

  private val layouts: Vector[StateLayout] = StateLayout.values.toVector

  private def parts(tx: BabbageTx): Block.Transaction =
    Block.Transaction(
      tx.body.raw,
      tx.wits.raw,
      tx.auxData.map(_.raw),
      tx.isValid == IsPhase2Valid.Phase2Valid
    )

  private def partsOf(tx: ConwayTx): Block.Transaction =
    Block.Transaction(
      tx.body.raw,
      tx.wits.raw,
      tx.auxData.map(_.raw),
      tx.isValid == IsPhase2Valid.Phase2Valid
    )

  // Conway's decoders on the parts of `t`: the transaction, or the first part refused and why
  private def conway(
      t: Block.Transaction,
      l: StateLayout
  ): Either[(ConwayTxPart, EraTxError), ConwayTx] =
    for
      _ <- ConwayTxBody.decode(t.body, l).leftMap(ConwayTxPart.TxBody -> _)
      _ <- ConwayTxWits.decode(t.witnesses).leftMap(ConwayTxPart.TxWitness -> _)
      _ <- t.auxiliaryData.traverse(ConwayTxAuxData.decode).leftMap(ConwayTxPart.AuxData -> _)
      tx <- ConwayTx.decode(t, l).leftMap(e => fail(s"the parts read, the whole refused: $e"))
    yield tx

  // The translation of `babbage` at `l` as Conway's decoders read its parts; whether it carried.
  private def same(what: String, babbage: BabbageTx, l: StateLayout): Boolean =
    val expected = conway(parts(babbage), l)
    ConwayTx.translate(babbage, l) match
      case Right(tx) =>
        assertEquals(expected, Right(tx), s"$what at $l")
        assertEquals(partsOf(tx), parts(babbage), s"$what at $l: the parts' bytes and the flag")
        assertEquals(tx.body.id, babbage.body.id, s"$what at $l: the id")
        true
      case Left(ConwayTxTranslationError.Undecodable(part, cause)) =>
        assertEquals(expected.map(_ => ()), Left((part, cause)), s"$what at $l")
        false

  private def babbage(what: String, t: Block.Transaction): BabbageTx =
    BabbageTx
      .decode(t, StateLayout.Node11_1)
      .fold(e => fail(s"$what: Babbage's decoder refuses it: $e"), identity)

  private def babbageWhole(what: String, raw: Bytes): BabbageTx =
    BabbageTx
      .fromEnvelope(raw, StateLayout.Node11_1)
      .fold(e => fail(s"$what: Babbage's decoder refuses it: $e"), identity)

  private lazy val recorded: Vector[(String, BabbageTx)] =
    (blockTxs(
      Era.Babbage,
      Vector(
        "fixtures/eras/blocks.hex",
        "fixtures/chain-dep/blocks.hex",
        "fixtures/preview/babbage-mint.hex",
        "fixtures/preview/empty-redeemers.hex",
        "fixtures/preview/deeply-nested-datum.hex"
      )
    ) ++ contextTxs(Vector("babbage-pv7", "babbage-pv8")))
      .map((what, t) => what -> babbage(what, t)) ++
      envelopes("babbage").map((what, raw) => what -> babbageWhole(what, raw))

  test("every recorded Babbage transaction translates as Conway's decoders read its parts") {
    // at each layout, the transactions refused there and why
    def refused(l: StateLayout) = recorded.flatMap((what, tx) =>
      Option.when(!same(what, tx, l))(what -> ConwayTx.translate(tx, l).swap.toOption)
    )
    assertEquals(recorded.size, 45)
    // the four recorded transactions that propose a parameter update (key 6 of Babbage's body),
    // which Conway's body does not have, and the one whose redeemers are empty, which Conway's
    // witness set refuses
    def update(what: String) = what -> Some(
      ConwayTxTranslationError.Undecodable(
        ConwayTxPart.TxBody,
        EraTxError.Decode(LedgerDecodeError.UnknownFields(DecodeField.TransactionBody, Set(6)))
      )
    )
    val expected =
      Vector(
        update("fixtures/eras/blocks.hex transaction 0"),
        update("fixtures/eras/blocks.hex transaction 1"),
        update("fixtures/chain-dep/blocks.hex transaction 0"),
        update("fixtures/chain-dep/blocks.hex transaction 1"),
        "fixtures/preview/empty-redeemers.hex transaction 3" -> Some(
          ConwayTxTranslationError.Undecodable(
            ConwayTxPart.TxWitness,
            EraTxError.Decode(LedgerDecodeError.Empty(DecodeField.Redeemers))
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
        ConwayTx.translate(tx, StateLayout.Node11_1).map(_.isValid),
        Right(IsPhase2Valid.Phase2Invalid),
        what
      )
    )
  }

  test("the whole transaction is written anew: a list received indefinite, or of three, is four") {
    Vector(
      "babbage transaction indefinite with its flag",
      "babbage transaction without its flag with auxiliary data",
      "babbage transaction indefinite without its flag with auxiliary data"
    ).foreach { name =>
      val raw = envelopes("babbage").collectFirst { case (`name`, r) => r }.getOrElse(fail(name))
      val xs = items(raw)
      val tx = ConwayTx
        .translate(babbageWhole(name, raw), StateLayout.Node11_1)
        .fold(e => fail(s"$name: $e"), identity)
      // the parts as they arrived, the list and the flag written anew
      val written = Bytes.fromArray(Array(0x84.toByte)) ++ xs(0).original ++ xs(1).original ++
        Bytes.fromArray(Array(0xf5.toByte)) ++ xs.last.original
      assertEquals(TxEnvelope.envelope(partsOf(tx)), written, name)
      assertNotEquals(written, raw, name)
      assertEquals(tx.body.raw, xs(0).original, name)
    }
  }

  test("a Babbage transaction proposing an update is refused: Conway's body has no update") {
    val raw = envelopes("babbage")
      .collectFirst { case ("babbage transaction with its flag", r) => r }
      .getOrElse(fail("no row"))
    val xs = items(raw)
    // `6: [{genesis hash: {0: 1}}, 0]`: Babbage's update of the fee's coefficient, a key that
    // Conway's body does not have
    val update = hex("82a1581c" + "00" * 28 + "a1000100")
    val t = Block.Transaction(withEntry(xs(0).original, 6, update), xs(1).original, None, true)
    val babbageTx = babbage("update", t)
    layouts.foreach { l =>
      ConwayTx.translate(babbageTx, l) match
        case Left(ConwayTxTranslationError.Undecodable(ConwayTxPart.TxBody, cause)) =>
          assertEquals(ConwayTx.decode(t, l), Left(cause))
        case other => fail(s"at $l: $other")
    }
  }

  /** The part a refusal names, fixed by the reference's order of reads and not by the decoders
    * here: the translation reads the body, then the witness set, then the auxiliary data
    * (`Conway/Translation.hs:95-97`, cardano-ledger f649f975), so of several refused parts the
    * first read is named. Auxiliary data whose metadata holds label 0 twice (`a2 00 01 00 02`) is
    * read in Babbage, at version 7, as a map that keeps one value per key, and refused in Conway,
    * at version 9, which refuses a repeated key (`decodeMapByKey`,
    * `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:815-823`,
    * cardano-ledger f649f975).
    */
  test("of several refused parts, the first the reference reads is named: body, witnesses, aux") {
    val raw = envelopes("babbage")
      .collectFirst { case ("babbage transaction with its flag", r) => r }
      .getOrElse(fail("no row"))
    val xs = items(raw)
    val body = xs(0).original
    val wits = xs(1).original
    val duplicateLabel = hex("a200010002")
    val updated =
      withEntry(body, 6, hex("82a1581c" + "00" * 28 + "a1000100"))
    val emptyRedeemers = blockTxs(Era.Babbage, Vector("fixtures/preview/empty-redeemers.hex"))
      .collectFirst { case ("fixtures/preview/empty-redeemers.hex transaction 3", t) =>
        t.witnesses
      }
      .getOrElse(fail("no empty-redeemers transaction 3"))
    def part(b: Bytes, w: Bytes): Vector[Option[ConwayTxPart]] =
      val tx = babbage("parts", Block.Transaction(b, w, Some(duplicateLabel), true))
      layouts.map(l =>
        ConwayTx.translate(tx, l).swap.toOption.map {
          case ConwayTxTranslationError.Undecodable(p, _) => p
        }
      )
    def at(p: ConwayTxPart) = layouts.map(_ => Some(p))
    // the body and the witness set read in Conway alone: the auxiliary data is named
    assertEquals(
      layouts.map(l => ConwayTx.translate(babbageWhole("row", raw), l).isRight),
      layouts.map(_ => true)
    )
    assertEquals(part(body, wits), at(ConwayTxPart.AuxData))
    // and the empty redeemers: the witness set
    assertEquals(part(body, emptyRedeemers), at(ConwayTxPart.TxWitness))
    // and the update: the body
    assertEquals(part(updated, emptyRedeemers), at(ConwayTxPart.TxBody))
  }
