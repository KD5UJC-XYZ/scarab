// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.data.NonEmptyList
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{
  Block,
  ProtocolParams,
  Redeemer,
  TestLedger,
  TxIn,
  TxOut,
  Value,
  Witnesses
}
import xyz.kd5ujc.scarab.ledger.era.{
  EraTx,
  EraTxBody,
  Mismatch,
  PreConwayFailures,
  PreConwayPool,
  Tx as EraTx_,
  TxLevel,
  UTxOs,
  ValidityInterval
}
import xyz.kd5ujc.scarab.ledger.era.Relation.RelLTEQ
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AllegraUtxo,
  AllegraUtxoPredFailure,
  AlonzoUtxo,
  AlonzoUtxoPredFailure,
  AlonzoUtxowPredFailure,
  BabbageUtxo,
  BabbageUtxoPredFailure,
  BabbageUtxowPredFailure,
  ShelleyLedgerPredFailure,
  ShelleyUtxo,
  ShelleyUtxoPredFailure
}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.plutus.ExUnits

/** Each era's UTXO runs its own checks whatever the protocol version (cardano-ledger f649f975):
  * Shelley's `utxoInductive` (`Shelley/Rules/Utxo.hs:336-403`), Allegra's and Mary's
  * `utxoTransition` (`Allegra/Rules/Utxo.hs:168-216`), Alonzo's (`Alonzo/Rules/Utxo.hs:505-568`)
  * and Babbage's `babbageUtxoValidation` (`Babbage/Rules/Utxo.hs:340-412`), each with the minimum
  * of its own `getMinCoinTxOut`. A chain that starts an era by epoch (`Test<Era>HardForkAtEpoch`)
  * keeps the version of the era before it, so each era is checked here at a version it does not
  * usually run at: the era's own UTXO predicates, on the transaction its decoder read, under its
  * parameters at that version.
  */
class EraNotVersionUtxoSuite extends FunSuite:
  private val alice = TestLedger.key()
  private val funds = BigInt(1000000000000L)
  // the transactions' fee: the transitions judge them under parameters that ask none ([[ledger]])
  private val fee = BigInt(1000)
  private val input = TestLedger.txIn(0)
  private val slot = TestLedger.env.slot
  private val policy = Bytes(Vector.fill(28)(7.toByte))
  private val other = Bytes(Vector.fill(28)(8.toByte))

  /** `count` assets of one each under `p`, with names of 32 bytes. */
  private def assets(p: Bytes, count: Int): Map[Bytes, Map[Bytes, BigInt]] =
    Map(
      p -> (0 until count).map(i => Bytes(Vector.fill(31)(0.toByte) :+ i.toByte) -> BigInt(1)).toMap
    )

  /** A value of `count` assets: 120 of them serialise to more than 4000 bytes and less than 5000.
    */
  private def big(p: Bytes, count: Int = 120): Value = Value(0, assets(p, count))

  private def out(coin: BigInt, value: Value = Value.zero): TxOut =
    TxOut(alice.address(), Value(coin, value.assets))

  /** The parts of the transaction spending `input`, signed by alice. */
  private def parts[E <: EraTag](
      outputs: Vector[TxOut],
      ttl: Option[BigInt] = None,
      validityStart: Option[BigInt] = None,
      collateral: Vector[TxIn] = Vector.empty,
      returned: Option[TxOut] = None,
      redeemers: Vector[Redeemer] = Vector.empty
  )(using o: PreConwayPool.Of[E]): Block.Transaction =
    val body = TestLedger.body(
      "era-not-version",
      Vector(input),
      outputs,
      fee,
      ttl = ttl,
      validityStart = validityStart,
      collateral = collateral,
      collateralReturn = returned
    )
    val flat = TestLedger.tx(body, Vector.empty, Witnesses.empty.copy(redeemers = redeemers))
    PreConwayPool.partsOf[E](flat, Vector(alice))

  /** The transaction of [[parts]], read by the era's decoder. */
  private def tx[E <: EraTag](
      outputs: Vector[TxOut],
      ttl: Option[BigInt] = None,
      validityStart: Option[BigInt] = None,
      collateral: Vector[TxIn] = Vector.empty,
      returned: Option[TxOut] = None,
      redeemers: Vector[Redeemer] = Vector.empty
  )(using o: PreConwayPool.Of[E]): EraTx_[TxLevel.Top, E] =
    o.decode(parts[E](outputs, ttl, validityStart, collateral, returned, redeemers))
      .fold(e => fail(s"$e"), identity)

  /** The era's LEDGER as the pool judges the submitted transaction `transaction`
    * ([[PreConwayPool.judge]]) at the suite's slot, from a chain whose UTxO holds `input` with
    * `funds` of lovelace and the assets of `holding`, and `extra`, under `pp` asking no fee: its
    * failures, every one, in the reference's order. The era's transition chooses the predicates it
    * runs at the version of `pp`.
    */
  private def ledger[E <: EraTag](
      pp: ProtocolParams,
      transaction: Block.Transaction,
      holding: Value = Value.zero,
      extra: Map[TxIn, TxOut] = Map.empty
  )(using o: PreConwayPool.Of[E], era: ShelleyBasedEra[E]): Vector[ShelleyLedgerPredFailure[E]] =
    val free = pp.copy(minFeeA = 0, minFeeB = 0)
    PreConwayPool
      .judge[E](
        Build.funded(Build.nes[E](5, free), Map(input -> out(funds, holding)) ++ extra),
        free,
        transaction
      )
      .fold(identity, _ => Vector.empty)

  private def params[E <: EraTag](pp: ProtocolParams)(using o: PreConwayPool.Of[E]) =
    o.params(pp).fold(e => fail(s"$e"), identity)

  private def failures[A](t: xyz.kd5ujc.scarab.ledger.rules.Test[A]): List[A] =
    xyz.kd5ujc.scarab.ledger.rules.Test.failures(t).fold(List.empty[A])(_.toNonEmptyList.toList)

  test("Shelley at version 3 keeps its inclusive time to live (Shelley/Rules/Utxo.hs:414-423)") {
    val t = EraTx.shelley
    def expired(ttl: BigInt) =
      failures(
        ShelleyUtxo.validateTimeToLive[Shelley](
          t.body[TxLevel.Top](tx[Shelley](Vector(out(funds - fee)), ttl = Some(ttl)))(using
            t.bodyOf.top
          ),
          slot
        )
      )
    val expiredAt =
      ShelleyUtxoPredFailure.ExpiredUTxO[Shelley](Mismatch[RelLTEQ, BigInt](slot - 1, slot))
    assertEquals(expired(slot), Nil)
    assertEquals(expired(slot - 1), List(expiredAt))
    // Shelley's UTXO at version 3 runs it
    def judged(ttl: BigInt) =
      ledger[Shelley](
        TestLedger.params(3),
        parts[Shelley](Vector(out(funds - fee)), ttl = Some(ttl))
      )
    assertEquals(judged(slot), Vector.empty)
    assertEquals(judged(slot - 1), Vector(PreConwayFailures[Shelley].utxo(expiredAt)))
  }

  test("Allegra at version 2 runs the validity interval (Allegra/Rules/Utxo.hs:176,225-235)") {
    val t = EraTx.allegra
    def outside(ttl: Option[BigInt], start: Option[BigInt]) =
      failures(
        AllegraUtxo.validateOutsideValidityIntervalUTxO[Allegra, TxLevel.Top](
          slot,
          t.body[TxLevel.Top](
            tx[Allegra](Vector(out(funds - fee)), ttl = ttl, validityStart = start)
          )(using t.bodyOf.top)
        )(using EraTxBody.allegra, EraTxBody.allegra.top)
      )
    // the upper bound is exclusive (`inInterval`, `Allegra/Scripts.hs:504-509`,
    // cardano-ledger f649f975)
    assertEquals(
      outside(Some(slot), None),
      List(
        AllegraUtxoPredFailure
          .OutsideValidityIntervalUTxO[Allegra](ValidityInterval(None, Some(slot)), slot)
      )
    )
    assertEquals(outside(Some(slot + 1), None), Nil)
    assertEquals(
      outside(None, Some(slot + 1)),
      List(
        AllegraUtxoPredFailure
          .OutsideValidityIntervalUTxO[Allegra](ValidityInterval(Some(slot + 1), None), slot)
      )
    )
    // Allegra's UTXO at version 2 runs it
    def judged(ttl: Option[BigInt], start: Option[BigInt]) =
      ledger[Allegra](
        TestLedger.params(2),
        parts[Allegra](Vector(out(funds - fee)), ttl = ttl, validityStart = start)
      )
    for (ttl, start) <- Vector(Some(slot) -> None, Some(slot + 1) -> None, None -> Some(slot + 1))
    do
      assertEquals(
        judged(ttl, start),
        outside(ttl, start).toVector.map(PreConwayFailures[Allegra].utxo(_)),
        s"$ttl $start"
      )
  }

  /** Mary's outputs of the transaction paying `outs`, in their order, and the set it creates. */
  private def mary(outs: Vector[TxOut]) =
    val t = EraTx.mary
    val body = t.body[TxLevel.Top](tx[Mary](outs))(using t.bodyOf.top)
    (
      EraTxBody.mary.outputs[TxLevel.Top](body)(using EraTxBody.mary.top),
      UTxOs.txouts[Mary, TxLevel.Top](body)(using EraTxBody.mary, EraTxBody.mary.top)
    )

  test("Mary at version 2 refuses a value over 4000 bytes (Allegra/Rules/Utxo.hs:211,237-254)") {
    val pp = params[Mary](TestLedger.params(2))
    val value = big(policy)
    assert(value.serializedSize > 4000)
    val (outs, created) = mary(Vector(out(funds - fee, value)))
    val tooBig =
      AllegraUtxoPredFailure.OutputTooBigUTxO[Mary](NonEmptyList.fromListUnsafe(outs.toList))
    assertEquals(failures(AllegraUtxo.validateOutputTooBigUTxO[Mary](pp, created)), List(tooBig))
    // Mary's UTXO at version 2 runs it, on the outputs `txouts` creates
    assertEquals(
      ledger[Mary](TestLedger.params(2), parts[Mary](Vector(out(funds - fee, value))), value),
      Vector(PreConwayFailures[Mary].utxo(tooBig))
    )
  }

  test("Mary at version 2 never finds an output with assets too small (Mary/TxOut.hs:33)") {
    // `Val.pointwise (<)` against an ada-only minimum is false for any asset
    // (`Allegra/Rules/Utxo.hs:256-270`, cardano-ledger f649f975), whatever `scaledMinDeposit` says
    val pp = params[Mary](TestLedger.params(2))
    val value = big(policy, 1)
    val (_, withAsset) = mary(Vector(out(1, value), out(funds - fee - 1)))
    assertEquals(failures(AllegraUtxo.validateOutputTooSmallUTxO[Mary](pp, withAsset)), Nil)
    val (outs, adaOnly) = mary(Vector(out(1), out(funds - fee - 1)))
    val tooSmall = AllegraUtxoPredFailure.OutputTooSmallUTxO[Mary](NonEmptyList.one(outs.head))
    assertEquals(
      failures(AllegraUtxo.validateOutputTooSmallUTxO[Mary](pp, adaOnly)),
      List(tooSmall)
    )
    // Mary's UTXO at version 2 runs it: the input holds the asset the first output carries
    val at2 = TestLedger.params(2)
    assertEquals(
      ledger[Mary](at2, parts[Mary](Vector(out(1, value), out(funds - fee - 1))), value),
      Vector.empty
    )
    assertEquals(
      ledger[Mary](at2, parts[Mary](Vector(out(1), out(funds - fee - 1)))),
      Vector(PreConwayFailures[Mary].utxo(tooSmall))
    )
  }

  test("Mary at version 5 lists the outputs too big in their order, against 4000 bytes") {
    val pp = params[Mary](TestLedger.params(5))
    val (a, b) = (big(policy, 118), big(other, 118))
    assert(a.serializedSize > 4000 && a.serializedSize < TestLedger.params(5).maxValueSize)
    val paying = Vector(out(1000000, a), out(funds - fee - 1000000, b))
    val (outs, created) = mary(paying)
    val tooBig =
      AllegraUtxoPredFailure.OutputTooBigUTxO[Mary](NonEmptyList.fromListUnsafe(outs.toList))
    assertEquals(failures(AllegraUtxo.validateOutputTooBigUTxO[Mary](pp, created)), List(tooBig))
    // Mary's UTXO at version 5 runs it, against 4000 bytes and not `maxValSize`
    assertEquals(
      ledger[Mary](TestLedger.params(5), parts[Mary](paying), Value(0, a.assets ++ b.assets)),
      Vector(PreConwayFailures[Mary].utxo(tooBig))
    )
  }

  /** Alonzo's outputs of the transaction paying `outs`, in their order. */
  private def alonzo(outs: Vector[TxOut]) =
    val t = EraTx.alonzo
    t.bodyOf.outputs[TxLevel.Top](t.body[TxLevel.Top](tx[Alonzo](outs))(using t.bodyOf.top))(using
      t.bodyOf.top
    )

  test("Alonzo at version 4 takes its minimum from coinsPerUTxOWord (Alonzo/TxOut.hs:370-372)") {
    // the Alonzo translation leaves `minUTxOValue` at 0
    val pp = params[Alonzo](TestLedger.params(4).copy(minUTxOValue = 0))
    val paying = Vector(out(1000), out(funds - fee - 1000))
    val outs = alonzo(paying)
    val tooSmall = AlonzoUtxoPredFailure.OutputTooSmallUTxO[Alonzo](NonEmptyList.one(outs.head))
    assertEquals(failures(AlonzoUtxo.validateOutputTooSmallUTxO[Alonzo](pp, outs)), List(tooSmall))
    // Alonzo's UTXO at version 4 runs it
    assertEquals(
      ledger[Alonzo](TestLedger.params(4).copy(minUTxOValue = 0), parts[Alonzo](paying)),
      Vector(PreConwayFailures[Alonzo].utxo(tooSmall))
    )
  }

  test("Alonzo at version 4 limits a value by maxValSize, last output first") {
    // `validateOutputTooBigUTxO` (`Alonzo/Rules/Utxo.hs:400-424`, cardano-ledger f649f975)
    val flatPp = TestLedger.params(4).copy(minUTxOValue = 0)
    val value = big(policy)
    assert(value.serializedSize > 4000 && value.serializedSize < flatPp.maxValueSize)
    assertEquals(
      failures(
        AlonzoUtxo.validateOutputTooBigUTxO[Alonzo](
          params[Alonzo](flatPp),
          alonzo(Vector(out(funds - fee, value)))
        )
      ),
      Nil
    )
    val tight = params[Alonzo](flatPp.copy(maxValueSize = 4000))
    val (a, b) = (big(policy, 118), big(other, 118))
    val flatOuts = Vector(out(100000000, a), out(funds - fee - 100000000, b))
    val outs = alonzo(flatOuts)
    val tooBig = AlonzoUtxoPredFailure.OutputTooBigUTxO[Alonzo](
      NonEmptyList.fromListUnsafe(
        flatOuts.zip(outs).reverse.map((f, o) => (f.value.serializedSize, 4000, o)).toList
      )
    )
    assertEquals(failures(AlonzoUtxo.validateOutputTooBigUTxO[Alonzo](tight, outs)), List(tooBig))
    // Alonzo's UTXO at version 4 runs it, against `maxValSize`
    assertEquals(
      ledger[Alonzo](flatPp, parts[Alonzo](Vector(out(funds - fee, value))), value),
      Vector.empty
    )
    assertEquals(
      ledger[Alonzo](
        flatPp.copy(maxValueSize = 4000),
        parts[Alonzo](flatOuts),
        Value(0, a.assets ++ b.assets)
      ),
      Vector(PreConwayFailures[Alonzo].utxo(tooBig))
    )
  }

  /** Babbage's parameters at version 6, as the Babbage translation leaves them
    * (`Babbage/PParams.hs:389-391`, cardano-ledger f649f975).
    */
  private val babbageAt6 =
    TestLedger.params(6).copy(coinsPerUTxOByte = 4310, coinsPerUTxOWord = 0, minUTxOValue = 0)

  test("Babbage at version 6 takes its minimum from coinsPerUTxOByte (Babbage/TxOut.hs:230)") {
    val small = out(1000)
    val t = EraTx.babbage
    val sized = t.bodyOf.sizedOutputs[TxLevel.Top](
      t.body[TxLevel.Top](tx[Babbage](Vector(small, out(funds - fee - 1000))))(using t.bodyOf.top)
    )(using t.bodyOf.top)
    // `validateOutputTooSmallUTxO` (`Babbage/Rules/Utxo.hs:302-321`, cardano-ledger f649f975)
    // reports the minimum too, 160 bytes over the output's size as the body carries it
    val tooSmall = BabbageUtxoPredFailure.BabbageOutputTooSmallUTxO[Babbage](
      NonEmptyList.one(sized.head.value -> Coin((160 + ConwayTestKit.output(small).size) * 4310))
    )
    assertEquals(
      failures(BabbageUtxo.validateOutputTooSmallUTxO[Babbage](params[Babbage](babbageAt6), sized)),
      List(tooSmall)
    )
    // Babbage's UTXO at version 6 runs it
    assertEquals(
      ledger[Babbage](babbageAt6, parts[Babbage](Vector(small, out(funds - fee - 1000)))),
      Vector(PreConwayFailures[Babbage].utxo(tooSmall))
    )
  }

  test("Babbage at version 6 takes the collateral return off the collateral") {
    // `feesOK` (`Babbage/Rules/Utxo.hs:170-192` (cardano-ledger f649f975),
    // `validateTotalCollateral`): the balance is the collateral less its return, 100 here against
    // the 1,500 that 150% of the fee needs
    val held = TestLedger.txIn(1) -> out(1000000000)
    val returned = out(1000000000 - 100)
    val redeemer = Redeemer(0, 0, Bytes(Vector(0x01.toByte)), ExUnits.zero)
    val transaction = tx[Babbage](
      Vector(out(funds - fee)),
      collateral = Vector(held._1),
      returned = Some(returned),
      redeemers = Vector(redeemer)
    )
    val utxo = UTxOs
      .fromStored[Babbage](Map(input -> out(funds), held))
      .fold(e => fail(s"$e"), identity)
    val insufficient = BabbageUtxoPredFailure.AlonzoInBabbageUtxoPredFailure[Babbage](
      AlonzoUtxoPredFailure.InsufficientCollateral[Babbage](DeltaCoin(100), Coin(1500))
    )
    assertEquals(
      failures(BabbageUtxo.feesOK[Babbage](params[Babbage](babbageAt6), transaction, utxo)),
      List(insufficient)
    )
    // Babbage's UTXO at version 6 runs it, after UTXOW's failures of a redeemer no script needs
    // and of a body without the script data hash the redeemer asks
    ledger[Babbage](
      babbageAt6,
      parts[Babbage](
        Vector(out(funds - fee)),
        collateral = Vector(held._1),
        returned = Some(returned),
        redeemers = Vector(redeemer)
      ),
      extra = Map(held)
    ) match
      case Vector(
            ShelleyLedgerPredFailure.UtxowFailure(
              BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(
                AlonzoUtxowPredFailure.ExtraRedeemers(_)
              )
            ),
            ShelleyLedgerPredFailure.UtxowFailure(
              BabbageUtxowPredFailure.AlonzoInBabbageUtxowPredFailure(
                AlonzoUtxowPredFailure.PPViewHashesDontMatch(Mismatch(None, Some(_)))
              )
            ),
            collateralFailure
          ) =>
        assertEquals(collateralFailure, PreConwayFailures[Babbage].utxo(insufficient))
      case other => fail(s"expected the collateral's failure after UTXOW's two: $other")
  }
