// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.{Functor, Monad}
import cats.data.{Chain, NonEmptyList}
import cats.mtl.{Stateful, Tell}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Block, TestLedger, TxIn, TxOut, Utxo as NodeUtxo}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.ledger.era.{
  EraTx,
  EraTxBody,
  EraUtxoRun,
  PParams,
  PreConwayFailures,
  PreConwayPool,
  ShelleyGovStateRecord,
  TxLevel,
  UTxOs
}
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTestKit
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit
import xyz.kd5ujc.scarab.ledger.era.rules.{
  AllegraUtxo,
  AlonzoUtxoEvent,
  BabbageUtxo,
  ShelleyUtxo,
  ShelleyUtxoPredFailure,
  UtxoStateDefect
}

/** A transaction's outputs are numbered with the bounded `TxIx`, a `Word16`
  * (`libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:918-921`, cardano-ledger f649f975):
  * `txouts` creates the first 65,536 and no more (`State/UTxO.hs:146-158`), the instant stake takes
  * what `txouts` creates (`Shelley/Rules/Utxo.hs:613-628`), the collateral return's index is the
  * one after the last output or `maxBound` (`Babbage/Collateral.hs:43-61`), and Allegra's and
  * Mary's output checks read what `txouts` creates (`Allegra/Rules/Utxo.hs:205-216`).
  */
class TxOutsBoundSuite extends FunSuite:
  private val Count = 65537
  private val owner = TestLedger.key()
  private val staking = TestLedger.key()
  private val out = TestLedger.out(owner.baseAddress(staking), 2_000_000)
  private val spent = TxIn(Bytes(Vector.fill(32)(7.toByte)), 0)
  private val held = TestLedger.out(owner.baseAddress(staking), 3_000_000)

  test("a TxIx is a position up to maxBound, 65,535; a count past it has none") {
    assertEquals(TxIx.maxBound.index, 65535)
    assertEquals(TxIx.txIxFromIntegral(-1), None)
    assertEquals(TxIx.txIxFromIntegral(0).map(_.index), Some(0))
    assertEquals(TxIx.txIxFromIntegral(65535).map(_.index), Some(65535))
    assertEquals(TxIx.txIxFromIntegral(65536), None)
  }

  test("txouts creates the first 65,536 outputs, at indices 0 to 65,535") {
    val id = Bytes(Vector.fill(32)(1.toByte))
    val created = TxIn.txouts(id, Vector.fill(Count)(out))
    assertEquals(created.size, 65536)
    assertEquals(created.map(_._1.index), Vector.tabulate(65536)(BigInt(_)))
    assert(created.forall(_._1.id == id))
  }

  test("a collateral return's index follows the last output, or is maxBound past it") {
    val id = Bytes(Vector.fill(32)(2.toByte))
    assertEquals(
      Vector(0, 3, 65535, 65536, 65537).map(n => TxIn.mkCollateralTxIn(id, n).index),
      Vector(0, 3, 65535, 65535, 65535).map(BigInt(_))
    )
    assertEquals(TxIn.collOuts(id, 65536, Some(out)), Some(TxIn(id, 65535) -> out))
    assertEquals(TxIn.collOuts(id, 65536, Option.empty[TxOut]), None)
  }

  private def body(outputs: Vector[TxOut], collateralReturn: Option[TxOut] = None) =
    TestLedger.body(
      "wide",
      Vector(spent),
      outputs,
      0,
      collateral = Vector(spent),
      collateralReturn = collateralReturn
    )

  private type Events = Chain[AlonzoUtxoEvent[Babbage]]
  private type H[A] = RuleT[Nothing, UtxoStateDefect, Events, A]

  test("Babbage's UTXO creates and stakes the outputs txouts creates, 65,536 of 65,537") {
    // `updateUTxOState` (`Babbage/Rules/Utxo.hs:449-486`, cardano-ledger f649f975) on the
    // transaction Babbage's decoder read
    val utxo = NodeUtxo.fromMap(Map(spent -> held))
    val state = Empty.ledgerState[Babbage](TestLedger.params(8)).utxo
    val start = state.copy[Babbage](utxo = UtxoTables(utxo))
    val outs = Vector.fill(Count)(out)
    val tx = BabbageTestKit.read(
      Block.Transaction(
        BabbageTestKit.body(body(outs)),
        BabbageTestKit.witnessSet(Vector.empty),
        None,
        isValid = true
      )
    )
    import RuleT.given
    given Tell[H, Events] = new Tell[H, Events]:
      val functor: Functor[H] = summon[Monad[H]]
      def tell(l: Events): H[Unit] = summon[Stateful[H, Events]].modify(_ ++ l)
    val pp: PParams[Babbage] = summon[ShelleyGovStateRecord[Babbage]]
      .pparams(TestLedger.params(8))
      .fold(e => fail(s"$e"), identity)
    val next = Judgment.judge(
      BabbageUtxo.updateUTxOState[H, Babbage](pp, Empty.certState[Babbage], tx.tx, start),
      RuleT.Policy.Accumulate
    )(TestLedger.globals, Chain.empty) match
      case Right(Right((_, after))) => after
      case other                    => fail(s"the change of the state: $other")
    val id = tx.flat.body.id
    val created = next.utxo.utxo.toMap.keySet.filter(_.id == id)
    assertEquals(created.size, 65536)
    assertEquals(created.map(_.index).max, BigInt(65535))
    assertEquals(
      Right(next.instantStake),
      ShelleyInstantStakeOps.update(start.instantStake, outs.take(65536), Vector(held))
    )
  }

  /** An output to the same base address, with its true bytes, for Conway's decoder. */
  private val conwayOut = ConwayTestKit.out(owner.baseAddress(staking), 2_000_000)
  private val conwayHeld = ConwayTestKit.out(owner.baseAddress(staking), 3_000_000)

  test("Conway's UTXO creates and stakes the outputs txouts creates, 65,536 of 65,537") {
    val utxo = NodeUtxo.fromMap(Map(spent -> conwayHeld))
    val ls = Empty.ledgerState[Conway](TestLedger.params(10))
    val start = ls.utxo.copy[Conway](utxo = UtxoTables(utxo))
    val outs = Vector.fill(Count)(conwayOut)
    val tx = ConwayTestKit.tx(ConwayTestKit.Body(Vector(spent), outs, 0), Vector.empty)
    val (next, _) = EraUtxoRun.update(tx.typed, TestLedger.params(10), ls.cert, start)
    val created = next.utxo.utxo.toMap.keySet.filter(_.id == tx.id)
    assertEquals(created.size, 65536)
    assertEquals(
      Right(next.instantStake),
      InstantStakeOps.update(start.instantStake, outs.take(65536), Vector(conwayHeld))
    )
  }

  test("a failed transaction of 65,536 outputs returns its collateral at index 65,535") {
    val utxo = NodeUtxo.fromMap(Map(spent -> conwayHeld))
    val ls = Empty.ledgerState[Conway](TestLedger.params(10))
    val start = ls.utxo.copy[Conway](utxo = UtxoTables(utxo))
    val tx = ConwayTestKit.tx(
      ConwayTestKit.Body(
        Vector(spent),
        Vector.fill(65536)(conwayOut),
        0,
        collateral = Vector(spent),
        collateralReturn = Some(conwayOut)
      ),
      Vector.empty,
      isValid = false
    )
    val (next, _) = EraUtxoRun.update(tx.typed, TestLedger.params(10), ls.cert, start)
    assertEquals(next.utxo.utxo.toMap.keySet.filter(_.id == tx.id), Set(TxIn(tx.id, 65535)))
  }

  test("Mary checks the outputs txouts creates, Shelley every output") {
    // the 65,537th output is below the minimum: past the last index, Mary does not see it
    // (Allegra's `validateOutputTooSmallUTxO` of `txouts`), Shelley's
    // `validateOutputTooSmallUTxO` reads every output of the body
    val small = TestLedger.out(owner.address(), 1)
    // with a time to live, which Shelley's body requires
    val flat = TestLedger.tx(
      TestLedger.body("wide", Vector(spent), Vector.fill(65536)(out) :+ small, 0, ttl = Some(1000)),
      Vector.empty
    )
    val pp = TestLedger.params(4)
    def tx[E <: EraTag](using o: PreConwayPool.Of[E]) =
      o.decode(PreConwayPool.partsOf[E](flat, Vector.empty)).fold(e => fail(s"$e"), identity)
    def params[E <: EraTag](using o: PreConwayPool.Of[E]) =
      o.params(pp).fold(e => fail(s"$e"), identity)
    val m = EraTx.mary
    val maryBody = m.body[TxLevel.Top](tx[Mary])(using m.bodyOf.top)
    assertEquals(
      Test.failures(
        AllegraUtxo.validateOutputTooSmallUTxO[Mary](
          params[Mary],
          UTxOs.txouts[Mary, TxLevel.Top](maryBody)(using EraTxBody.mary, EraTxBody.mary.top)
        )
      ),
      None
    )
    val sh = EraTx.shelley
    val shelleyOuts = sh.bodyOf.outputs[TxLevel.Top](
      sh.body[TxLevel.Top](tx[Shelley])(using sh.bodyOf.top)
    )(using sh.bodyOf.top)
    assertEquals(
      Test
        .failures(ShelleyUtxo.validateOutputTooSmallUTxO[Shelley](params[Shelley], shelleyOuts))
        .map(_.toNonEmptyList.toList: List[ShelleyUtxoPredFailure[Shelley]]),
      Some(
        List(ShelleyUtxoPredFailure.OutputTooSmallUTxO[Shelley](NonEmptyList.one(shelleyOuts.last)))
      )
    )
    // each era's LEDGER at version 4 chooses the outputs it checks: Mary's UTXO checks those
    // `txouts` creates, Shelley's every output of the body. The input holds what every output of
    // the body holds, which both eras' `produced` counts; the parameters ask no fee and admit the
    // transaction's size, and the slot is before the time to live, which Mary's bound excludes
    val free = pp.copy(minFeeA = 0, minFeeB = 0, maxTxSize = 100_000_000)
    def judged[E <: EraTag](using o: PreConwayPool.Of[E], era: ShelleyBasedEra[E]) =
      PreConwayPool
        .judge[E](
          Build.funded(
            Build.nes[E](5, free),
            Map(spent -> TestLedger.out(owner.baseAddress(staking), 65536 * BigInt(2_000_000) + 1))
          ),
          free,
          PreConwayPool.partsOf[E](flat, Vector(owner)),
          TestLedger.env.copy(slot = 999)
        )
        .fold(identity, _ => Vector.empty)
    assertEquals(judged[Mary], Vector.empty)
    assertEquals(
      judged[Shelley],
      Vector(
        PreConwayFailures[Shelley].utxo(
          ShelleyUtxoPredFailure.OutputTooSmallUTxO[Shelley](NonEmptyList.one(shelleyOuts.last))
        )
      )
    )
  }
