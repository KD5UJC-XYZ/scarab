// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.mary

import xyz.kd5ujc.scarab.codec.{Bytes, Value}
import xyz.kd5ujc.scarab.ledger.{Block, DecodeField, LedgerDecodeError, Tx}
import xyz.kd5ujc.scarab.ledger.era.{EraTxError, TranslationCorpus}
import xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTx
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** `TranslateEra MaryEra (Tx TopTx)` ([[MaryTx.translate]], cardano-ledger f649f975
  * `eras/mary/impl/src/Cardano/Ledger/Mary/Translation.hs:63-65`) on every recorded Allegra
  * transaction the corpus holds ([[TranslationCorpus]]), at every layout. The reference writes the
  * whole transaction, a list of three of the parts as Allegra memoized them, and reads it with
  * Mary's decoder of a transaction at Mary's lowest version, so it carries a transaction exactly
  * when Mary's decoders accept those parts, and refuses it with their refusal: here, Mary's
  * decoders of the parts one at a time ([[MaryTx.decode]], the block's path, not the whole read the
  * translation makes), and the flat decoder at Mary on the same parts.
  */
class MaryTxTranslationSuite extends munit.FunSuite:
  import TranslationCorpus.*

  private val layouts: Vector[StateLayout] = StateLayout.values.toVector

  private def parts(tx: AllegraTx): Block.Transaction =
    Block.Transaction(tx.body.rep.raw, tx.wits.raw, tx.auxData.map(_.rep.raw), isValid = true)

  private def partsOf(tx: MaryTx): Block.Transaction =
    Block.Transaction(tx.body.rep.raw, tx.wits.raw, tx.auxData.map(_.rep.raw), isValid = true)

  // The translation of `allegra` at `l` as Mary's decoders read its parts; whether it carried.
  private def same(what: String, allegra: AllegraTx, l: StateLayout): Boolean =
    val expected = MaryTx.decode(parts(allegra), l)
    val flat = Tx.fromBlock(parts(allegra), Era.Mary)
    MaryTx.translate(allegra, l) match
      case Right(tx) =>
        assertEquals(expected, Right(tx), s"$what at $l")
        assertEquals(partsOf(tx), parts(allegra), s"$what at $l: the parts' bytes")
        assertEquals(tx.body.rep.id, allegra.body.rep.id, s"$what at $l: the id")
        assert(flat.isRight, s"$what: the flat decoder at Mary refuses it: $flat")
        true
      case Left(MaryTxTranslationError.Undecodable(cause)) =>
        assertEquals(expected.map(_ => ()), Left(cause), s"$what at $l")
        assert(flat.isLeft, s"$what: the flat decoder at Mary accepts it")
        false

  private def allegra(what: String, t: Block.Transaction): AllegraTx =
    AllegraTx
      .decode(t, StateLayout.Node11_1)
      .fold(e => fail(s"$what: Allegra's decoder refuses it: $e"), identity)

  private def allegraWhole(what: String, raw: Bytes): AllegraTx =
    AllegraTx
      .fromEnvelope(raw, StateLayout.Node11_1)
      .fold(e => fail(s"$what: Allegra's decoder refuses it: $e"), identity)

  private lazy val recorded: Vector[(String, AllegraTx)] =
    blockTxs(Era.Allegra, Vector("fixtures/eras/blocks.hex", "fixtures/chain-dep/blocks.hex"))
      .map((what, t) => what -> allegra(what, t)) ++
      (envelopes("allegra") ++ refusalTxs("allegra"))
        .map((what, raw) => what -> allegraWhole(what, raw))

  test("every recorded Allegra transaction translates as Mary's decoders read its parts") {
    def refused(l: StateLayout) = recorded.flatMap((what, tx) =>
      Option.when(!same(what, tx, l))(what -> MaryTx.translate(tx, l).swap.toOption)
    )
    assertEquals(recorded.size, 14)
    // none is refused: Mary's decoders read every recorded Allegra transaction (none holds a null mint)
    layouts.foreach(l => assertEquals(refused(l), Vector.empty, s"at $l"))
  }

  test(
    "the whole transaction is written anew: a list received detached or long is a list of three"
  ) {
    val definite = envelopes("allegra")
      .collectFirst { case ("allegra transaction definite with list auxiliary data", r) => r }
      .getOrElse(fail("no row"))
    // the list's head written long, `98 03` for `83`
    val long = Bytes.fromArray(Array(0x98.toByte, 3.toByte)) ++ definite.drop(1)
    val detached = envelopes("allegra")
      .collectFirst { case ("allegra transaction detached", r) => r }
      .getOrElse(fail("no row"))
    Vector("long head" -> long, "detached" -> detached).foreach { (name, raw) =>
      val tx = MaryTx
        .translate(allegraWhole(name, raw), StateLayout.Node11_1)
        .fold(e => fail(s"$name: $e"), identity)
      val w = tx.encCBOR.bytes
      assertEquals(w.take(1), Bytes.fromArray(Array(0x83.toByte)), name)
      assertNotEquals(w, raw, name)
    }
    val fromLong = MaryTx
      .translate(allegraWhole("long head", long), StateLayout.Node11_1)
      .fold(e => fail(e.toString), identity)
    assertEquals(fromLong.encCBOR.bytes, definite)
  }

  test("each accepted Allegra envelope translates to what the reference relays and hashes") {
    // `translateEraEncCBOR` (`eras/shelley-ma/test-suite/src/Test/Cardano/Ledger/
    // TranslationTools.hs:63-79`, cardano-ledger f649f975): Mary's transaction is written as the
    // Allegra one was; here, as the reference wrote the Allegra one (`wire`), with its id (`txid`)
    val rows = relayed("allegra")
    assertEquals(rows.size, 4)
    rows.foreach { (name, raw, wire, txid) =>
      val tx = MaryTx
        .translate(allegraWhole(name, raw), StateLayout.Node11_1)
        .fold(e => fail(s"$name: $e"), identity)
      assertEquals(tx.encCBOR.bytes, wire, name)
      assertEquals(tx.body.rep.id, txid, name)
    }
  }

  test("an Allegra body with a null mint is refused: Mary's mint is a multi-asset") {
    // a minimal body: one input, no outputs, a fee of 0, and key 9 null, which Allegra's
    // `DecCBOR ()` reads (`AllegraTxBodyRaw ()`)
    val input = "818258200000000000000000000000000000000000000000000000000000000000000000" + "00"
    val body = hex(s"a400${input}01800200" + "09f6")
    val t = Block.Transaction(body, hex("a0"), None, isValid = true)
    val allegraTx = allegra("null mint", t)
    layouts.foreach { l =>
      MaryTx.translate(allegraTx, l) match
        case Left(MaryTxTranslationError.Undecodable(cause)) =>
          assertEquals(
            cause,
            EraTxError.Decode(
              LedgerDecodeError.Expected(DecodeField.Mint, LedgerDecodeError.Shape.Map, Value.Null)
            ),
            s"at $l"
          )
        case other => fail(s"at $l: $other")
    }
  }
