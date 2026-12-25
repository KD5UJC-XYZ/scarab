// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.{Functor, Id, Monad}
import cats.data.{Chain, NonEmptyChain}
import cats.mtl.{Raise, Stateful, Tell}
import xyz.kd5ujc.scarab.ledger.{LedgerDefect, Verdicts}
import xyz.kd5ujc.scarab.ledger.era.{
  Phase2Deferral,
  Proposals,
  ScriptVerdictUnavailable,
  StAnnTx,
  TxLevel
}
import xyz.kd5ujc.scarab.ledger.rules.{Globals, Judgment, RuleT, contramap, focus}
import xyz.kd5ujc.scarab.ledger.state.{Conway, ConwayLedgerState, LedgerState}
import xyz.kd5ujc.scarab.plutus.{ScriptDecoder, ScriptEvaluator}

/** Conway's LEDGER alone, as LEDGERS runs it on a transaction of a block, in one judgment with
  * every failure accumulated (`RuleT.Policy.Accumulate`) and its events discarded, as the
  * reference's `applySTSOptsEither` with `EPDiscard` runs a rule. A submitted transaction is judged
  * by MEMPOOL ([[ConwayMempoolRun]]).
  */
object ConwayLedgerRun:
  private object Ledgers:
    type F[A] = RuleT[LedgerPredFailure[Conway], ConwayRuleDefect, LedgerState[Conway], A]
    import RuleT.given

    given Tell[F, Chain[LedgerEvent[Conway]]] = new Tell[F, Chain[LedgerEvent[Conway]]]:
      val functor: Functor[F] = summon[Monad[F]]
      def tell(events: Chain[LedgerEvent[Conway]]): F[Unit] = Monad[F].unit

    given Raise[F, ScriptVerdictUnavailable] =
      summon[Raise[F, ConwayRuleDefect]].contramap(ConwayRuleDefect.Unavailable(_))
    given Raise[F, UtxoStateDefect] =
      summon[Raise[F, ConwayRuleDefect]].contramap(ConwayRuleDefect.UtxoState(_))
    given Raise[F, LedgerDefect] =
      summon[Raise[F, ConwayRuleDefect]].contramap(ConwayRuleDefect.Ledger(_))
    given Raise[F, GovDefect] =
      summon[Raise[F, ConwayRuleDefect]].contramap(ConwayRuleDefect.Gov(_))
    // one transaction's LEDGER: the proposals the governance state's field
    given Stateful[F, Proposals[Conway]] =
      summon[Stateful[F, LedgerState[Conway]]].focus(ConwayLedgerState.proposals)

    def lifted(evaluator: ScriptEvaluator[Id]): ScriptEvaluator[F] =
      request => Monad[F].map(Monad[F].unit)(_ => evaluator.evaluate(request))

  /** LEDGER (`ConwayLedger.conwayLedgerTransition`, `Conway/Rules/Ledger.hs`, cardano-ledger
    * f649f975) on `stAnnTx` from `state`, at the root. In a block LEDGER runs two levels down,
    * under BBODY and LEDGERS (Conway's is Babbage's, `Conway/Era.hs:244` and
    * `Babbage/Rules/Ledgers.hs:112-142`), and the parity of the depth fixes the order its failures
    * are reported in (`Judgment.flatten`), so the root orders them as a block does. Its proposals
    * are the governance state's.
    */
  def ledger(
      globals: Globals,
      env: LedgerEnv[Conway],
      stAnnTx: StAnnTx[TxLevel.Top, Conway],
      context: UtxoContext[Conway],
      state: LedgerState[Conway],
      evaluator: ScriptEvaluator[Id],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  ): Either[ConwayRuleDefect, Either[NonEmptyChain[LedgerPredFailure[Conway]], LedgerState[
    Conway
  ]]] =
    import Ledgers.{*, given}
    import RuleT.given
    given ScriptEvaluator[F] = lifted(evaluator)
    given Phase2Deferral[F, Conway] = Phase2Deferral.now
    Judgment
      .judge(
        ConwayLedger.conwayLedgerTransition[F, Conway](env, stAnnTx, context, verdicts, decoder),
        RuleT.Policy.Accumulate
      )(globals, state)
      .map(_.map(_._1))
