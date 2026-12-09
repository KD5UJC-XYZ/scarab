// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.{Functor, Monad}
import cats.data.Chain
import cats.mtl.{Stateful, Tell}
import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.era.ShelleyGovStateRecord
import xyz.kd5ujc.scarab.ledger.era.rules.{AlonzoUtxoEvent, BabbageUtxo, UtxoStateDefect}
import xyz.kd5ujc.scarab.ledger.rules.{Judgment, RuleT, ShelleyInstantStakeOps}
import xyz.kd5ujc.scarab.ledger.state.{Babbage, Empty, UTxOState, UtxoTables}

/** The collateral the phase-2-invalid mainnet transactions of #1521 pay is the fee the chain
  * charged them (`collAdaBalance`, `Babbage/Collateral.hs:30-41`, cardano-ledger f649f975): the
  * coins of their collateral outputs, less the collateral return's, as Babbage's `updateUTxOState`
  * (`Babbage/Rules/Utxo.hs:449-486`) charges a transaction flagged invalid.
  */
class MainnetCollateralSuite extends FunSuite:
  test("the three transactions fail phase 2, and two of them have no collateral return") {
    val txs = MainnetCollateral.cases.map(_.babbage)
    assertEquals(
      txs.map(t => (t.isValid == era.IsPhase2Valid.Phase2Valid, t.body.collateralReturn.isDefined)),
      Vector(
        (false, false),
        (false, false),
        (false, true)
      )
    )
  }

  private type Events = Chain[AlonzoUtxoEvent[Babbage]]
  private type H[A] = RuleT[Nothing, UtxoStateDefect, Events, A]

  private object UpdateRun:
    import RuleT.given
    given Tell[H, Events] = new Tell[H, Events]:
      val functor: Functor[H] = summon[Monad[H]]
      def tell(l: Events): H[Unit] = summon[Stateful[H, Events]].modify(_ ++ l)

    /** Babbage's `updateUTxOState` of `c` from the UTxO set of its collateral outputs alone. */
    def run(c: MainnetCollateral.Case): UTxOState[Babbage] =
      val empty = Empty.ledgerState[Babbage](TestLedger.params(8)).utxo
      val outputs = c.utxo.resident.values.toVector
      val stake = ShelleyInstantStakeOps
        .update(empty.instantStake, outputs, Vector.empty)
        .fold(e => fail(s"${c.name}: $e"), identity)
      val state = empty.copy[Babbage](utxo = UtxoTables(c.utxo), instantStake = stake)
      val pp = summon[ShelleyGovStateRecord[Babbage]]
        .pparams(TestLedger.params(8))
        .fold(e => fail(s"$e"), identity)
      Judgment.judge(
        BabbageUtxo.updateUTxOState[H, Babbage](pp, Empty.certState[Babbage], c.babbage, state),
        RuleT.Policy.Accumulate
      )(TestLedger.globals, Chain.empty) match
        case Right(Right((_, next))) => next
        case other                   => fail(s"${c.name}: the change of the state: $other")

  for c <- MainnetCollateral.cases do
    test(s"${c.name}: the collateral pays the fee the chain charged") {
      // every collateral output is spent; the fees are the chain's
      val after = UpdateRun.run(c)
      assertEquals(c.utxo.resident.keySet.filter(after.utxo.utxo.contains), Set.empty[TxIn])
      assertEquals(after.fees.value, c.fee)
    }
