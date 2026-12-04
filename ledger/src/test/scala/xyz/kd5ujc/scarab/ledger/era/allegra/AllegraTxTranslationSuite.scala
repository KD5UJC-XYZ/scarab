// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.allegra

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Block, Tx}
import xyz.kd5ujc.scarab.ledger.era.TranslationCorpus
import xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTx
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** `TranslateEra AllegraEra (Tx TopTx)` ([[AllegraTx.translate]], cardano-ledger f649f975
  * `eras/allegra/impl/src/Cardano/Ledger/Allegra/Translation.hs:74-76`) on every recorded Shelley
  * transaction the corpus holds ([[TranslationCorpus]]), at every layout. The reference writes the
  * whole transaction, a list of three of the parts as Shelley memoized them, and reads it with
  * Allegra's decoder of a transaction at Allegra's lowest version, so it carries a transaction
  * exactly when Allegra's decoders accept those parts, and refuses it with their refusal: here,
  * Allegra's decoders of the parts one at a time ([[AllegraTx.decode]], the block's path, not the
  * whole read the translation makes), and the flat decoder at Allegra on the same parts.
  */
class AllegraTxTranslationSuite extends munit.FunSuite:
  import TranslationCorpus.*

  private val layouts: Vector[StateLayout] = StateLayout.values.toVector

  private def parts(tx: ShelleyTx): Block.Transaction =
    Block.Transaction(tx.body.raw, tx.wits.raw, tx.auxData.map(_.raw), isValid = true)

  private def partsOf(tx: AllegraTx): Block.Transaction =
    Block.Transaction(tx.body.rep.raw, tx.wits.raw, tx.auxData.map(_.rep.raw), isValid = true)

  // The translation of `shelley` at `l` as Allegra's decoders read its parts; whether it carried.
  private def same(what: String, shelley: ShelleyTx, l: StateLayout): Boolean =
    val expected = AllegraTx.decode(parts(shelley), l)
    val flat = Tx.fromBlock(parts(shelley), Era.Allegra)
    AllegraTx.translate(shelley, l) match
      case Right(tx) =>
        assertEquals(expected, Right(tx), s"$what at $l")
        assertEquals(partsOf(tx), parts(shelley), s"$what at $l: the parts' bytes")
        assertEquals(tx.body.rep.id, shelley.body.id, s"$what at $l: the id")
        assert(flat.isRight, s"$what: the flat decoder at Allegra refuses it: $flat")
        true
      case Left(AllegraTxTranslationError.Undecodable(cause)) =>
        assertEquals(expected.map(_ => ()), Left(cause), s"$what at $l")
        assert(flat.isLeft, s"$what: the flat decoder at Allegra accepts it")
        false

  private def shelley(what: String, t: Block.Transaction): ShelleyTx =
    ShelleyTx
      .decode(t, StateLayout.Node11_1)
      .fold(e => fail(s"$what: Shelley's decoder refuses it: $e"), identity)

  private def shelleyWhole(what: String, raw: Bytes): ShelleyTx =
    ShelleyTx
      .fromEnvelope(raw, StateLayout.Node11_1)
      .fold(e => fail(s"$what: Shelley's decoder refuses it: $e"), identity)

  private lazy val recorded: Vector[(String, ShelleyTx)] =
    blockTxs(
      Era.Shelley,
      Vector(
        "fixtures/eras/blocks.hex",
        "fixtures/chain-dep/blocks.hex",
        "fixtures/mainnet/shelley-pool-network-block.hex"
      )
    ).map((what, t) => what -> shelley(what, t)) ++
      (envelopes("shelley") ++ refusalTxs("shelley"))
        .map((what, raw) => what -> shelleyWhole(what, raw))

  test("every recorded Shelley transaction translates as Allegra's decoders read its parts") {
    def refused(l: StateLayout) = recorded.flatMap((what, tx) =>
      Option.when(!same(what, tx, l))(what -> AllegraTx.translate(tx, l).swap.toOption)
    )
    assertEquals(recorded.size, 25)
    // none is refused: Allegra's decoders read every recorded Shelley transaction
    layouts.foreach(l => assertEquals(refused(l), Vector.empty, s"at $l"))
  }

  test(
    "the whole transaction is written anew: a list received detached or long is a list of three"
  ) {
    val definite = envelopes("shelley")
      .collectFirst { case ("shelley transaction definite with auxiliary data", r) => r }
      .getOrElse(fail("no row"))
    // the list's head written long, `98 03` for `83`
    val long = Bytes.fromArray(Array(0x98.toByte, 3.toByte)) ++ definite.drop(1)
    val detached = envelopes("shelley")
      .collectFirst { case ("shelley transaction detached", r) => r }
      .getOrElse(fail("no row"))
    Vector("long head" -> long, "detached" -> detached).foreach { (name, raw) =>
      val tx = AllegraTx
        .translate(shelleyWhole(name, raw), StateLayout.Node11_1)
        .fold(e => fail(s"$name: $e"), identity)
      val w = tx.encCBOR.bytes
      assertEquals(w.take(1), Bytes.fromArray(Array(0x83.toByte)), name)
      assertNotEquals(w, raw, name)
    }
    val fromLong = AllegraTx
      .translate(shelleyWhole("long head", long), StateLayout.Node11_1)
      .fold(e => fail(e.toString), identity)
    assertEquals(fromLong.encCBOR.bytes, definite)
  }

  test("each accepted Shelley envelope translates to what the reference relays and hashes") {
    // `translateEraEncCBOR` (`eras/shelley-ma/test-suite/src/Test/Cardano/Ledger/
    // TranslationTools.hs:63-79`, cardano-ledger f649f975): Allegra's transaction is written as the
    // Shelley one was; here, as the reference wrote the Shelley one (`wire`), with its id (`txid`)
    val rows = relayed("shelley")
    assertEquals(rows.size, 3)
    rows.foreach { (name, raw, wire, txid) =>
      val tx = AllegraTx
        .translate(shelleyWhole(name, raw), StateLayout.Node11_1)
        .fold(e => fail(s"$name: $e"), identity)
      assertEquals(tx.encCBOR.bytes, wire, name)
      assertEquals(tx.body.rep.id, txid, name)
    }
  }

  test("a body whose bytes are not canonical keeps them, and its id") {
    val raw = envelopes("shelley")
      .collectFirst { case ("shelley transaction definite", r) => r }
      .getOrElse(fail("no row"))
    val xs = items(raw)
    val body = xs(0).original
    val head = body.toArray(0) & 0xff
    // the map's head written long: `b9 00 0n` for `an`
    val longBody =
      Bytes.fromArray(Array(0xb9.toByte, 0.toByte, (head - 0xa0).toByte)) ++ body.drop(1)
    val shelleyTx =
      shelley("long head", Block.Transaction(longBody, xs(1).original, None, isValid = true))
    val tx = AllegraTx
      .translate(shelleyTx, StateLayout.Node11_1)
      .fold(e => fail(s"long head: $e"), identity)
    assertEquals(tx.body.rep.raw, longBody)
    assertEquals(tx.body.rep.id, shelleyTx.body.id)
    assertNotEquals(
      tx.body.rep.id,
      shelley("short", Block.Transaction(body, xs(1).original, None, true)).body.id
    )
  }
