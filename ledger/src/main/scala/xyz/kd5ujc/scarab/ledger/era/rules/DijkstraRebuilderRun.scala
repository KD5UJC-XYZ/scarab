// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.{Functor, Id, Monad}
import cats.data.{Chain, NonEmptyChain}
import cats.mtl.{Raise, Stateful, Tell}
import cats.syntax.all.*
import monocle.Lens
import xyz.kd5ujc.scarab.ledger.{LedgerDefect, Verdicts}
import xyz.kd5ujc.scarab.ledger.era.{
  Phase2Deferral,
  Proposals,
  ScriptVerdictUnavailable,
  StAnnTx,
  TxLevel,
  UTxO
}
import xyz.kd5ujc.scarab.ledger.rules.{Globals, Judgment, RuleT, contramap, focus}
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, LedgerState}
import xyz.kd5ujc.scarab.plutus.{ScriptDecoder, ScriptEvaluator}

/** Dijkstra's LEDGER on a transaction of an endorser block, run as the ledger's endorser-block
  * re-builder runs it for a voter (`runLedgerRule` of `snocTxEbReBuilderDijkstra`,
  * `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Block/Endorser/ReBuilder.hs:340-360`,
  * cardano-ledger cf400247): `applySTSOptsEither @(EraRule "LEDGER" era)` with
  * `asoEvents = EPDiscard`, one judgment, every failure accumulated (`RuleT.Policy.Accumulate`),
  * LEDGER's own, with no MEMPOOL around it, so no `AllInputsAreSpent` check first. The validation
  * is the context's ([[DijkstraUtxoContext.validation]]): every check for a transaction supplied as
  * it is (`ValidateAll`, `:310-312`), the static ones skipped for one the transaction cache holds
  * validated under the state's major protocol version (`ValidateSuchThat (notElem lblStatic)`,
  * `:304-306`). The proposals are their own state beside the ledger's, as [[DijkstraMempoolRun]]
  * keeps them, and the defects its ([[DijkstraRuleDefect]]).
  */
object DijkstraRebuilderRun:
  private type After = (LedgerState[Dijkstra], Proposals[Dijkstra])

  private type F[A] = RuleT[LedgerPredFailure[Dijkstra], DijkstraRuleDefect, After, A]
  import RuleT.given

  private given Stateful[F, LedgerState[Dijkstra]] =
    summon[Stateful[F, After]].focus(Lens[After, LedgerState[Dijkstra]](_._1)(l => s => (l, s._2)))

  private given Stateful[F, Proposals[Dijkstra]] =
    summon[Stateful[F, After]].focus(Lens[After, Proposals[Dijkstra]](_._2)(p => s => (s._1, p)))

  // `asoEvents = EPDiscard` (`ReBuilder.hs:350`, cardano-ledger cf400247)
  private given Tell[F, Chain[LedgerEvent[Dijkstra]]] = new Tell[F, Chain[LedgerEvent[Dijkstra]]]:
    val functor: Functor[F] = summon[Monad[F]]
    def tell(events: Chain[LedgerEvent[Dijkstra]]): F[Unit] = Monad[F].unit

  private given Raise[F, ScriptVerdictUnavailable] =
    summon[Raise[F, DijkstraRuleDefect]].contramap(DijkstraRuleDefect.Unavailable(_))
  private given Raise[F, UtxoStateDefect] =
    summon[Raise[F, DijkstraRuleDefect]].contramap(DijkstraRuleDefect.UtxoState(_))
  private given Raise[F, LedgerDefect] =
    summon[Raise[F, DijkstraRuleDefect]].contramap(DijkstraRuleDefect.Ledger(_))
  private given Raise[F, PoolDefect] =
    summon[Raise[F, DijkstraRuleDefect]].contramap(DijkstraRuleDefect.Pool(_))
  private given Raise[F, GovDefect] =
    summon[Raise[F, DijkstraRuleDefect]].contramap(DijkstraRuleDefect.Gov(_))

  // the scripts evaluated where UTXOS collects them, as the reference evaluates them
  private given Phase2Deferral[F, Dijkstra] = Phase2Deferral.now

  private def lifted(evaluator: ScriptEvaluator[Id]): ScriptEvaluator[F] =
    request => Monad[F].unit.map(_ => evaluator.evaluate(request))

  /** LEDGER on `stAnnTx` with `env` from `state` and `proposals`, judged against `utxo`, the stored
    * outputs of the transaction's every input read from `state` into the era, which the caller
    * annotated it against, as the re-builder annotates the transaction against the state's UTxO set
    * and LEDGER judges it on that set (`unsafeMakeValidatedTx`, `ReBuilder.hs:308-312`;
    * `originalUtxo`, `Dijkstra/Rules/Ledger.hs:404`, cardano-ledger cf400247): a defect, the
    * refusal's failures, or the ledger state and the proposals after.
    */
  def ledger(
      globals: Globals,
      env: LedgerEnv[Dijkstra],
      stAnnTx: StAnnTx[TxLevel.Top, Dijkstra],
      utxo: UTxO[Dijkstra],
      context: DijkstraUtxoContext,
      state: LedgerState[Dijkstra],
      proposals: Proposals[Dijkstra],
      evaluator: ScriptEvaluator[Id],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  ): Either[DijkstraRuleDefect, Either[
    NonEmptyChain[DijkstraLedgerPredFailure[Dijkstra]],
    (LedgerState[Dijkstra], Proposals[Dijkstra])
  ]] =
    given ScriptEvaluator[F] = lifted(evaluator)
    Judgment
      .judge(
        DijkstraLedger
          .dijkstraLedgerTransitionOn[F](utxo)(env, stAnnTx, context, verdicts, decoder),
        RuleT.Policy.Accumulate
      )(globals, (state, proposals))
      .map(_.map(_._1))
