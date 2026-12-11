// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.{Functor, Monad}
import cats.data.{Chain, NonEmptyChain}
import cats.mtl.{Raise, Stateful, Tell}
import cats.syntax.all.*
import monocle.Lens
import xyz.kd5ujc.scarab.ledger.{
  GovActionId,
  GovActionState as FlatGovActionState,
  LedgerDefect,
  TxEnv
}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayProposals
import xyz.kd5ujc.scarab.ledger.era.rules.{
  CERT,
  CERTS,
  CertEnv,
  CertEvent,
  CertPredFailure,
  CertRule,
  CertsEnv,
  CertsEvent,
  CertsPredFailure,
  ConwayCertsPredFailure,
  ConwayDelegEnv,
  ConwayGovCertEnv,
  DELEG,
  DelegPredFailure,
  DijkstraPOOL,
  DijkstraSUBCERTS,
  DijkstraSubEntities,
  ENTITIES,
  EntitiesEnv,
  EntitiesRuleEvent,
  EntitiesRuleFailure,
  GOVCERT,
  GovCertPredFailure,
  InjectPool,
  POOL,
  PoolDefect,
  PoolEnv,
  PoolPredFailure,
  PoolRuleEvent,
  SubCertsEnv,
  SubCertsEvent,
  SubCertsPredFailure,
  SubEntitiesEnv,
  SubEntitiesRuleEvent,
  SubEntitiesRuleFailure
}
import xyz.kd5ujc.scarab.ledger.rules.{Globals, Judge, Judgment, RuleT, contramap, focus}
import xyz.kd5ujc.scarab.ledger.state.{CertState, Conway, Dijkstra, EraTag, PState}

/** Conway's certificate rules on the era types (`CERTS.conwayCertsTransition`, and CERT, DELEG,
  * POOL and GOVCERT alone) run in one judgment, for the suites that judge them
  * (`ConwayCertsChecksSuite` and the upstream conformance suites in the node, `CertsEpochWrapSuite`
  * and `PoolParamsLayoutSuite`); and Dijkstra's CERTS, POOL and ENTITIES, and a sub-transaction's
  * SUBCERTS and SUBENTITIES (`DijkstraCertsSuite`, and `DijkstraRulesOracleSuite` in the node).
  */
object EraCertsRun:
  /** The committee's proposals of an environment the node's flat codec read (an upstream case's
    * `Map (GovPurposeId 'CommitteePurpose) (GovActionState era)`), as the era's action states, each
    * read as the node reads its record of one ([[ConwayProposals.action]]).
    */
  def conwayCommitteeProposals(
      flat: Map[GovActionId, FlatGovActionState]
  ): Either[
    ProposalsReadError,
    Map[GovPurposeId[GovActionPurpose.Committee], GovActionState[Conway]]
  ] =
    flat.toVector
      .traverse((id, gas) =>
        ConwayProposals.action(gas).map(GovPurposeId[GovActionPurpose.Committee](id) -> _)
      )
      .map(_.toMap)

  /** What a Dijkstra judgment of the certificate rules ends with, short of a verdict: POOL's
    * defect, or one of every rule.
    */
  type DijkstraDefect = Either[PoolDefect, LedgerDefect]

  private final class Run[Rec, Ev, S, D]:
    type Events = Chain[Ev]
    type F[A] = RuleT[Rec, D, (S, Events), A]
    import RuleT.given

    given Stateful[F, S] =
      summon[Stateful[F, (S, Events)]].focus(Lens[(S, Events), S](_._1)(s => all => (s, all._2)))

    given Tell[F, Events] = new Tell[F, Events]:
      val functor: Functor[F] = summon[Monad[F]]
      def tell(events: Events): F[Unit] =
        summon[Stateful[F, (S, Events)]].modify((s, e) => (s, e ++ events))

    /** `program` from `state`, `depth` levels below the root, every failure accumulated. */
    def run(globals: Globals, state: S, depth: Int)(
        program: F[Unit]
    ): Either[D, Either[NonEmptyChain[Rec], (S, Events)]] =
      val nested = (0 until depth).foldLeft(program)((fa, _) => summon[Judge[F, Rec]].nest(fa))
      Judgment
        .judge(nested, RuleT.Policy.Accumulate)(globals, (state, Chain.empty))
        .map(_.map(_._1))

    /** `program` from `state`, `depth` levels below the root, after `before` is recorded at the
      * root, so that it starts with the failing flag raised (`Extended.hs:725-727`, cardano-ledger
      * 9df9f98c `libs/small-steps`): what it records, `before` taken out (the root reports it
      * last).
      */
    def runFailing(globals: Globals, state: S, depth: Int, before: Rec)(
        program: F[Unit]
    ): Either[D, Vector[Rec]] =
      val judge = summon[Judge[F, Rec]]
      val nested = (0 until depth).foldLeft(program)((fa, _) => judge.nest(fa))
      Judgment
        .judge(Monad[F].flatMap(judge.fail(before))(_ => nested), RuleT.Policy.Accumulate)(
          globals,
          (state, Chain.empty)
        )
        .map(_.fold(_.toChain.toVector.dropRight(1), _ => Vector.empty))

  private val certsRun =
    Run[CertsPredFailure[Conway], CertsEvent[Conway], CertState[Conway], LedgerDefect]
  private val poolRun = Run[PoolPredFailure[Conway], PoolRuleEvent[Conway], PState, LedgerDefect]
  private val certRun =
    Run[CertPredFailure[Conway], CertEvent[Conway], CertState[Conway], LedgerDefect]
  private val delegRun = Run[DelegPredFailure[Conway], Nothing, CertState[Conway], LedgerDefect]
  private val govCertRun =
    Run[GovCertPredFailure[Conway], Nothing, CertState[Conway], LedgerDefect]
  private val dijkstraCertsRun =
    Run[CertsPredFailure[Dijkstra], CertsEvent[Dijkstra], CertState[Dijkstra], DijkstraDefect]
  private val dijkstraPoolRun =
    Run[PoolPredFailure[Dijkstra], PoolRuleEvent[Dijkstra], PState, DijkstraDefect]
  private val entitiesRun =
    Run[
      EntitiesRuleFailure[Dijkstra],
      EntitiesRuleEvent[Dijkstra],
      CertState[Dijkstra],
      DijkstraDefect
    ]

  private val dijkstraSubCertsRun =
    Run[SubCertsPredFailure[Dijkstra], SubCertsEvent[Dijkstra], CertState[Dijkstra], DijkstraDefect]
  private val subEntitiesRun =
    Run[
      SubEntitiesRuleFailure[Dijkstra],
      SubEntitiesRuleEvent[Dijkstra],
      CertState[Dijkstra],
      DijkstraDefect
    ]

  /** A judgment's outcome: a defect, its failures in the reference's order, or the state after with
    * its events.
    */
  type Judged[Rec, S, Ev] = Either[LedgerDefect, Either[NonEmptyChain[Rec], (S, Chain[Ev])]]

  /** A Dijkstra judgment's outcome, its defect POOL's or one of every rule ([[DijkstraDefect]]). */
  type DijkstraJudged[Rec, S, Ev] =
    Either[DijkstraDefect, Either[NonEmptyChain[Rec], (S, Chain[Ev])]]

  /** CERTS on `certificates` from `state`, under the build of `globals`, `depth` levels below the
    * root: a defect, its failures in the reference's order, or the state after with its events.
    */
  def certs(
      globals: Globals,
      env: CertsEnv[Conway],
      state: CertState[Conway],
      certificates: Vector[TxCert[Conway]],
      depth: Int = 0
  ): Either[
    LedgerDefect,
    Either[NonEmptyChain[CertsPredFailure[Conway]], (CertState[Conway], Chain[CertsEvent[Conway]])]
  ] =
    import certsRun.given
    import RuleT.given
    certsRun.run(globals, state, depth)(
      CERTS.conwayCertsTransition[Conway, Nothing, certsRun.F](env, certificates)
    )

  /** POOL on `cert` from `state`, at the root. */
  def pool(
      globals: Globals,
      env: PoolEnv[Conway],
      state: PState,
      cert: PoolCert
  ): Either[
    LedgerDefect,
    Either[NonEmptyChain[PoolPredFailure[Conway]], (PState, Chain[PoolRuleEvent[Conway]])]
  ] =
    import poolRun.given
    import RuleT.given
    poolRun.run(globals, state, 0)(POOL.poolTransition[Conway, poolRun.F](env, cert))

  /** POOL of era `E` on `cert` from `state`, at the root, every failure accumulated: the eras
    * before Conway run Shelley's POOL too (`Shelley/Rules/Pool.hs`, cardano-ledger f649f975).
    */
  def poolIn[E <: EraTag](
      globals: Globals,
      env: PoolEnv[E],
      state: PState,
      cert: PoolCert
  )(using
      EraPParams[E],
      InjectPool[E]
  ): Either[LedgerDefect, Either[NonEmptyChain[
    PoolPredFailure[E]
  ], (PState, Chain[PoolRuleEvent[E]])]] =
    val run = Run[PoolPredFailure[E], PoolRuleEvent[E], PState, LedgerDefect]
    import run.given
    import RuleT.given
    run.run(globals, state, 0)(POOL.poolTransition[E, run.F](env, cert))

  /** CERT on `cert` from `state`, at the root. */
  def cert(
      globals: Globals,
      env: CertEnv[Conway],
      state: CertState[Conway],
      cert: TxCert[Conway]
  ): Judged[CertPredFailure[Conway], CertState[Conway], CertEvent[Conway]] =
    import certRun.given
    import RuleT.given
    certRun.run(globals, state, 0)(CERT.certTransition[Conway, certRun.F](env, cert))

  /** DELEG on `cert` from `state`, at the root. */
  def deleg(
      globals: Globals,
      env: ConwayDelegEnv[Conway],
      state: CertState[Conway],
      cert: ConwayDelegCert
  ): Judged[DelegPredFailure[Conway], CertState[Conway], Nothing] =
    import delegRun.given
    import RuleT.given
    delegRun.run(globals, state, 0)(DELEG.conwayDelegTransition[Conway, delegRun.F](env, cert))

  /** GOVCERT on `cert` from `state`, at the root. */
  def govCert(
      globals: Globals,
      env: ConwayGovCertEnv[Conway],
      state: CertState[Conway],
      cert: ConwayGovCert
  ): Judged[GovCertPredFailure[Conway], CertState[Conway], Nothing] =
    import govCertRun.given
    import RuleT.given
    govCertRun.run(globals, state, 0)(
      GOVCERT.conwayGovCertTransition[Conway, govCertRun.F](env, cert)
    )

  /** Dijkstra's CERTS (Conway's transition with Dijkstra's CERT) on `certificates` from `state`,
    * under `validation`, `depth` levels below the root.
    */
  def dijkstraCerts(
      globals: Globals,
      env: CertsEnv[Dijkstra],
      state: CertState[Dijkstra],
      certificates: Vector[TxCert[Dijkstra]],
      validation: TxEnv.Validation = TxEnv.Validation.All,
      depth: Int = 0
  ): DijkstraJudged[CertsPredFailure[Dijkstra], CertState[Dijkstra], CertsEvent[Dijkstra]] =
    import dijkstraCertsRun.given
    import RuleT.given
    given CertRule[Dijkstra, PoolDefect] = CertRule.dijkstra(validation)
    given Raise[dijkstraCertsRun.F, PoolDefect] =
      summon[Raise[dijkstraCertsRun.F, DijkstraDefect]].contramap(Left(_))
    given Raise[dijkstraCertsRun.F, LedgerDefect] =
      summon[Raise[dijkstraCertsRun.F, DijkstraDefect]].contramap(Right(_))
    dijkstraCertsRun.run(globals, state, depth)(
      CERTS.conwayCertsTransition[Dijkstra, PoolDefect, dijkstraCertsRun.F](env, certificates)
    )

  /** Dijkstra's POOL on `cert` from `state`, under `validation`, at the root. */
  def dijkstraPool(
      globals: Globals,
      env: PoolEnv[Dijkstra],
      state: PState,
      cert: PoolCert,
      validation: TxEnv.Validation = TxEnv.Validation.All
  ): DijkstraJudged[PoolPredFailure[Dijkstra], PState, PoolRuleEvent[Dijkstra]] =
    import dijkstraPoolRun.given
    import RuleT.given
    given Raise[dijkstraPoolRun.F, PoolDefect] =
      summon[Raise[dijkstraPoolRun.F, DijkstraDefect]].contramap(Left(_))
    given Raise[dijkstraPoolRun.F, LedgerDefect] =
      summon[Raise[dijkstraPoolRun.F, DijkstraDefect]].contramap(Right(_))
    dijkstraPoolRun.run(globals, state, 0)(
      DijkstraPOOL.poolTransition[Dijkstra, dijkstraPoolRun.F](env, cert, validation)
    )

  /** ENTITIES on `stAnnTx` from `state`, under `validation`, `depth` levels below the root. */
  def entities(
      globals: Globals,
      env: EntitiesEnv[Dijkstra],
      state: CertState[Dijkstra],
      stAnnTx: StAnnTx[TxLevel.Top, Dijkstra],
      validation: TxEnv.Validation = TxEnv.Validation.All,
      depth: Int = 0
  ): DijkstraJudged[
    EntitiesRuleFailure[Dijkstra],
    CertState[Dijkstra],
    EntitiesRuleEvent[Dijkstra]
  ] =
    import entitiesRun.given
    import RuleT.given
    given Raise[entitiesRun.F, PoolDefect] =
      summon[Raise[entitiesRun.F, DijkstraDefect]].contramap(Left(_))
    given Raise[entitiesRun.F, LedgerDefect] =
      summon[Raise[entitiesRun.F, DijkstraDefect]].contramap(Right(_))
    entitiesRun.run(globals, state, depth)(
      ENTITIES.dijkstraEntitiesTransition[entitiesRun.F](env, stAnnTx, validation)
    )

  /** ENTITIES as [[entities]] runs it, after a failure before it (`before`, of any rule, recorded
    * at the root): the failures it records, the checks it guards by `whenFailureFree` skipped
    * (`Dijkstra/Rules/Entities.hs:297`, cardano-ledger 9df9f98c), as LEDGER runs it after
    * SUBLEDGERS or its own checks refused.
    */
  def entitiesAfterFailure(
      globals: Globals,
      env: EntitiesEnv[Dijkstra],
      state: CertState[Dijkstra],
      stAnnTx: StAnnTx[TxLevel.Top, Dijkstra],
      before: EntitiesRuleFailure[Dijkstra],
      validation: TxEnv.Validation = TxEnv.Validation.All,
      depth: Int = 0
  ): Either[DijkstraDefect, Vector[EntitiesRuleFailure[Dijkstra]]] =
    import entitiesRun.given
    import RuleT.given
    given Raise[entitiesRun.F, PoolDefect] =
      summon[Raise[entitiesRun.F, DijkstraDefect]].contramap(Left(_))
    given Raise[entitiesRun.F, LedgerDefect] =
      summon[Raise[entitiesRun.F, DijkstraDefect]].contramap(Right(_))
    entitiesRun.runFailing(globals, state, depth, before)(
      ENTITIES.dijkstraEntitiesTransition[entitiesRun.F](env, stAnnTx, validation)
    )

  /** Dijkstra's SUBCERTS on a sub-transaction's `certificates` from `state`, under `validation`,
    * `depth` levels below the root.
    */
  def dijkstraSubCerts(
      globals: Globals,
      env: SubCertsEnv,
      state: CertState[Dijkstra],
      certificates: Vector[xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTxCert],
      validation: TxEnv.Validation = TxEnv.Validation.All,
      depth: Int = 0
  ): DijkstraJudged[SubCertsPredFailure[Dijkstra], CertState[Dijkstra], SubCertsEvent[Dijkstra]] =
    import dijkstraSubCertsRun.given
    import RuleT.given
    given Raise[dijkstraSubCertsRun.F, PoolDefect] =
      summon[Raise[dijkstraSubCertsRun.F, DijkstraDefect]].contramap(Left(_))
    given Raise[dijkstraSubCertsRun.F, LedgerDefect] =
      summon[Raise[dijkstraSubCertsRun.F, DijkstraDefect]].contramap(Right(_))
    dijkstraSubCertsRun.run(globals, state, depth)(
      DijkstraSUBCERTS.subCertsTransition[dijkstraSubCertsRun.F](env, certificates, validation)
    )

  /** SUBENTITIES on the sub-transaction `tx` from `state`, under `validation`, `depth` levels below
    * the root.
    */
  def subEntities(
      globals: Globals,
      env: SubEntitiesEnv[Dijkstra],
      state: CertState[Dijkstra],
      tx: Tx[TxLevel.Sub, Dijkstra],
      validation: TxEnv.Validation = TxEnv.Validation.All,
      depth: Int = 0
  ): DijkstraJudged[
    SubEntitiesRuleFailure[Dijkstra],
    CertState[Dijkstra],
    SubEntitiesRuleEvent[Dijkstra]
  ] =
    import subEntitiesRun.given
    import RuleT.given
    given Raise[subEntitiesRun.F, PoolDefect] =
      summon[Raise[subEntitiesRun.F, DijkstraDefect]].contramap(Left(_))
    given Raise[subEntitiesRun.F, LedgerDefect] =
      summon[Raise[subEntitiesRun.F, DijkstraDefect]].contramap(Right(_))
    subEntitiesRun.run(globals, state, depth)(
      DijkstraSubEntities.dijkstraSubEntitiesTransition[subEntitiesRun.F](env, tx, validation)
    )
