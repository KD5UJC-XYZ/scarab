// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.ledger.{
  ChainError,
  ForgeError,
  ForgeProtocolProblem,
  NodeError,
  ProtocolParams,
  TxEnv,
  Utxo
}
import xyz.kd5ujc.scarab.ledger.rules.{EraNes, Hfc, TickFailure}
import xyz.kd5ujc.scarab.ledger.state.{
  ChainAccountState,
  Conway,
  EraTag,
  LedgerState,
  NewEpochState,
  ShelleyBasedEra,
  SlotNo,
  UtxoTables
}
import xyz.kd5ujc.scarab.node.read.{ChainRead, ConwayView, InEra}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}
import cats.data.NonEmptyChain
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.TxIn
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoEraPParams,
  BothLevels,
  EraPParams,
  EraTx,
  EraTxBody,
  IsPhase2Valid,
  PParams,
  PParamsError,
  Proposals,
  StAnnTx,
  TxLevel,
  UTxO,
  Version
}
import xyz.kd5ujc.scarab.ledger.era.Tx as ETx
import xyz.kd5ujc.scarab.ledger.era.conway.{ConwayPParams, ConwayUTxO}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  ConwayLedgerPredFailure,
  ConwayMempoolRun,
  ConwayRuleDefect,
  ConwayUtxoPredFailure,
  ConwayUtxosPredFailure,
  ConwayUtxowPredFailure,
  InjectLedgerFailure,
  DijkstraClosure,
  DijkstraLedgerPredFailure,
  DijkstraMempoolPredFailure,
  DijkstraMempoolRun,
  DijkstraRebuilderRun,
  DijkstraUtxoPredFailure,
  DijkstraUtxowPredFailure,
  InjectMempoolFailure,
  LedgerMempoolEra,
  LedgerMempoolRun,
  ShelleyLedgerPredFailure
}
import xyz.kd5ujc.scarab.ledger.rules.EraLedger
import xyz.kd5ujc.scarab.ledger.state.Dijkstra
import xyz.kd5ujc.scarab.ledger.era.Mismatch
import xyz.kd5ujc.scarab.ledger.era.rules.LedgerEnv as EraLedgerEnv
import xyz.kd5ujc.scarab.protocol.StateLayout
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure

/** The ledger the mempool validates a transaction against: the ledger state at the chain tip,
  * ticked to the slot after it by the hard-fork combinator's tick, in the era that slot is in
  * (`tickLedgerState`, `Mempool/Impl/Common.hs`; the combinator's `applyChainTickLedgerResult`,
  * ouroboros-consensus 82ecba32). The pool holds transactions of that era only: the reference's
  * `LedgerSupportsMempool (HardForkBlock xs)` applies a transaction in the era of the ticked state
  * (`HardFork/Combinator/Mempool.hs:495-536`, ouroboros-consensus 82ecba32).
  *
  * Each era applies a transaction by its own rule (`ApplyTx`, cardano-ledger f649f975): LEDGER from
  * Shelley to Babbage on the era's types ([[EarlierPoolLedger]]; `Shelley/API/Mempool.hs:325-344`,
  * `Allegra.hs:37-47`, `Mary.hs:44-53`, `Alonzo.hs:77-115`, `Babbage.hs:59-69`), Conway's MEMPOOL
  * on the era's types in Conway ([[ConwayPoolLedger]]; `Conway.hs:50-59`), and Dijkstra's MEMPOOL
  * in the Leios build ([[DijkstraLedger]]; `Dijkstra.hs:87-96`, cardano-ledger 9df9f98c).
  */
sealed trait PoolLedger:
  /** The era of the ledger, which every transaction the pool holds is of. */
  def era: Era

  /** The protocol parameters in force, in the node's record. */
  def params: ProtocolParams

  /** The handle on the UTxO set. */
  def utxo: Utxo

  /** The epoch of the ticked state. */
  def epoch: BigInt

  def withUtxo(u: Utxo): PoolLedger

object PoolLedger:

  /** Why the pool has no ledger of a chain that the node stops for: the tick to the slot after the
    * tip failed, an internal failure of the ledger; or the parameters of a Dijkstra state set an
    * endorser block the LeiosFetch codec cannot carry (`guardLeiosWireLimit`'s `error`,
    * ouroboros-consensus 2416493b `Shelley/Ledger/Mempool.hs:915-939`, [[DijkstraLedger.of]]).
    */
  enum Failure:
    case Tick(cause: TickFailure)
    case WireLimit(cause: Capacity.EndorserBlockReferencesOverWire)

    /** The node's stop for the pool's ledger of the slot `slot`: the tick's failure
      * ([[ChainError.MempoolTick]]), or the parameters the forger stops for too
      * ([[ForgeProtocolProblem.EndorserBlockReferencesOverWire]]).
      */
    def stop(slot: BigInt): NodeError = this match
      case Tick(cause) => ChainError.MempoolTick(slot, cause)
      case WireLimit(over) =>
        ForgeError.UnsupportedProtocol(
          ForgeProtocolProblem.EndorserBlockReferencesOverWire(over.parameter, over.wire)
        )

  /** The pool's ledger of a new-epoch state of any era. A Dijkstra state has one in the Leios
    * build, whose mempool takes Dijkstra transactions (`LedgerSupportsMempool (ShelleyBlock proto
    * DijkstraEra)`, ouroboros-consensus 2416493b `Shelley/Ledger/Mempool.hs:214-245`), and none in
    * the release builds, whose node never enters Dijkstra (REF-3).
    */
  def of(
      e: EraNes,
      build: ReferenceBuild
  ): Either[Failure, Either[ConwayView.Unavailable, PoolLedger]] = e match
    case i: EraNes.InEra[x] =>
      i.era match
        case ShelleyBasedEra.SConway =>
          Right(ConwayPoolLedger.of(i.nes).leftMap(ConwayView.Unavailable.Params(_)))
        case ShelleyBasedEra.SDijkstra =>
          build match
            case ReferenceBuild.Leios =>
              DijkstraLedger.of(i.nes).bimap(Failure.WireLimit(_), Right(_))
            case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
              Right(Left(ConwayView.Unavailable.InEarlier(Era.Dijkstra)))
        case ShelleyBasedEra.SShelley =>
          Right(EarlierPoolLedger.of(LedgerMempoolEra.SShelley, i.nes))
        case ShelleyBasedEra.SAllegra =>
          Right(EarlierPoolLedger.of(LedgerMempoolEra.SAllegra, i.nes))
        case ShelleyBasedEra.SMary =>
          Right(EarlierPoolLedger.of(LedgerMempoolEra.SMary, i.nes))
        case ShelleyBasedEra.SAlonzo =>
          Right(EarlierPoolLedger.of(LedgerMempoolEra.SAlonzo, i.nes))
        case ShelleyBasedEra.SBabbage =>
          Right(EarlierPoolLedger.of(LedgerMempoolEra.SBabbage, i.nes))

  /** The ledger of the chain whose state is `s` at its tip `tip`, ticked to the slot after the tip
    * (slot zero at Origin) by the hard-fork combinator's tick ([[Hfc.tick]]), which translates the
    * state into the era that slot is in. `transition` is the hard-fork configuration's
    * (`HardForkConfig.transition`). A tick failure is an internal failure of the ledger, distinct
    * from a chain that has no ledger the pool validates against.
    */
  def at[S: ChainRead](
      s: S,
      tip: Option[BlockRef],
      env: MempoolEnv,
      transition: Hfc.Transition
  ): Either[Failure, Either[ConwayView.Unavailable, PoolLedger]] =
    s.ledger(tip) match
      case Left(error) => Right(Left(ConwayView.Unavailable.Refused(error)))
      case Right(None) => Right(Left(ConwayView.Unavailable.InByron))
      case Right(Some(InEra.Of(era, read))) =>
        read.nes match
          case Left(error) => Right(Left(ConwayView.Unavailable.Refused(error)))
          case Right(nes) =>
            ticked(EraNes.InEra(era, nes), s.afterVoting, tip.map(_.slot), env, transition)

  /** [[at]] of the new-epoch state `start` of a chain whose tip is at `tipSlot` (none at Origin)
    * and has `afterVoting` blocks after the voting deadline of its epoch.
    */
  def ticked(
      start: EraNes,
      afterVoting: Long,
      tipSlot: Option[BigInt],
      env: MempoolEnv,
      transition: Hfc.Transition
  ): Either[Failure, Either[ConwayView.Unavailable, PoolLedger]] =
    (for
      slot <- SlotNo.fromBigInt(tipSlot.fold(BigInt(0))(_ + 1)).leftMap(TickFailure.Vocab(_))
      next <- Hfc.tick(env.rules, transition)(start, afterVoting, slot)
    yield next).leftMap(Failure.Tick(_)).flatMap(of(_, env.globals.referenceBuild))

/** The pool's ledger of an era from Shelley to Babbage, whose transactions the era's LEDGER judges
  * on the era's types (`LedgerSupportsMempool (ShelleyBlock proto era)`, ouroboros-consensus
  * 82ecba32 `Shelley/Ledger/Mempool.hs`; the era's `ApplyTx`, [[LedgerMempoolRun]]): the ledger
  * state of the new-epoch state ticked to the slot after the tip (`mkMempoolState`,
  * `Shelley/API/Mempool.hs:384-385`, cardano-ledger f649f975) and its chain account
  * (`mkMempoolEnv`, `:363-377`), the epoch, the parameters in force read into the era's once, when
  * the ledger is made ([[EarlierPoolLedger.of]]), and the layout of the state, which the era's
  * decoders read a transaction's pool registrations in ([[EarlierRead.of]]).
  */
final case class EarlierPoolLedger[E <: EraTag] private (
    eraOf: LedgerMempoolEra[E],
    ls: LedgerState[E],
    account: ChainAccountState,
    epoch: BigInt,
    pp: PParams[E],
    layout: StateLayout
) extends PoolLedger:
  private val run: LedgerMempoolRun[E] = eraOf.run

  def era: Era = EarlierEras.protocolEra(eraOf)

  /** The parameters in force, in the node's record. */
  def params: ProtocolParams = EarlierEras.govIs(eraOf)(ls.utxo.gov).curPParams

  def utxo: Utxo = ls.utxo.utxo.utxo

  def withUtxo(u: Utxo): EarlierPoolLedger[E] =
    copy(ls = ls.copy[E](utxo = ls.utxo.copy[E](utxo = UtxoTables(u))))

  /** `t`, which the flat decoders read in the ledger's era, read by the era's decoders in the
    * ledger's layout ([[EarlierRead.of]]): where they refuse what the flat ones read, the node's
    * two readings disagree, which is no verdict on the transaction
    * ([[EarlierUnjudged.Projection]]).
    */
  def read(t: xyz.kd5ujc.scarab.node.mempool.EraTx): Either[Rejection, EarlierRead[E]] =
    EarlierRead
      .of(eraOf, t.parts, layout)
      .leftMap(e => Rejection.EarlierUnjudged(Some(t.parts.id), EarlierUnjudged.Projection(e)))

  /** `r` if it is of this ledger's era. */
  def ofEra[F <: EraTag](r: EarlierRead[F]): Option[EarlierRead[E]] =
    r.era.same(eraOf).map(same => same[EarlierRead](r))

  /** `held` if it is of this ledger's era. */
  def heldOfEra[F <: EraTag](held: EarlierAdmitted[F]): Option[EarlierAdmitted[E]] =
    held.read.era.same(eraOf).map(same => same[EarlierAdmitted](held))

  private def refused(id: Bytes)(failures: NonEmptyChain[ShelleyLedgerPredFailure[E]]): Rejection =
    Rejection.EarlierRefused(id, EarlierRefusal(eraOf, failures))

  /** `txMeasurePhase1` of the era ([[EarlierEras.phase1]]). */
  def phase1(r: EarlierRead[E]): Either[Rejection, TxMeasure] =
    EarlierEras.phase1(r, pp).leftMap(refused(r.id))

  /** `mkMempoolEnv` of the slot (`Shelley/API/Mempool.hs:363-377`, cardano-ledger f649f975). */
  private def mempoolEnv(slot: BigInt): EraLedgerEnv[E] = run.mkMempoolEnv(slot, pp, account)

  /** A judgment of the era's rules on the transaction `id`: a defect
    * ([[EarlierUnjudged.rejection]]), the refusal ([[Rejection.EarlierRefused]]), or what the
    * transaction leaves.
    */
  private def judged[A](id: Bytes)(outcome: run.Outcome[A]): Either[Rejection, A] =
    outcome
      .leftMap(EarlierUnjudged.rejection(id, _))
      .flatMap(_.leftMap(e => refused(id)(e.failures)))

  /** `applyTxWithFullValidation` (`Shelley/API/Mempool.hs:406-413`, cardano-ledger f649f975) of `r`
    * at the environment's slot, a defect of the rules no verdict ([[EarlierUnjudged.rejection]]):
    * LEDGER's failures, or the ledger after it and the transaction as held with what it was
    * validated with.
    */
  private def applied(r: EarlierRead[E], env: EarlierPoolEnv): Either[
    Rejection,
    Either[NonEmptyChain[ShelleyLedgerPredFailure[E]], (EarlierPoolLedger[E], EarlierAdmitted[E])]
  ] =
    run
      .applyTx(env.judging, mempoolEnv(env.slot), ls, r.tx)
      .leftMap(EarlierUnjudged.rejection(r.id, _))
      .map(
        _.bimap(_.failures, (after, validated) => copy(ls = after) -> EarlierAdmitted(r, validated))
      )

  /** [[applied]] with LEDGER's failures the refusal ([[Rejection.EarlierRefused]]). */
  private def applyFull(
      r: EarlierRead[E],
      env: EarlierPoolEnv
  ): Either[Rejection, (EarlierPoolLedger[E], EarlierAdmitted[E])] =
    applied(r, env).flatMap(_.leftMap(refused(r.id)))

  /** `applyShelleyBasedTx` of the era (`Shelley/Eras.hs:146-269`, ouroboros-consensus 82ecba32):
    * Shelley, Allegra and Mary apply the transaction as received (`defaultApplyShelleyBasedTx`,
    * `:169-188`); Alonzo and Babbage apply a local one (`Intervene`) as it is, and a peer's
    * (`DoNotIntervene`) with its flag `Phase2Valid`, and, when the only failure is UTXOS's
    * `ValidationTagMismatch` (`isIncorrectClaimedFlag`, [[EarlierEras.isIncorrectClaimedFlag]]),
    * again with `Phase2Invalid`, that result the answer (`applyAlonzoBasedTx`, `:190-269`).
    */
  def admit(
      r: EarlierRead[E],
      env: EarlierPoolEnv,
      source: Source
  ): Either[Rejection, (EarlierPoolLedger[E], EarlierAdmitted[E])] =
    source match
      case Source.Local => applyFull(r, env)
      case Source.Remote =>
        r.withIsValid(IsPhase2Valid.Phase2Valid).fold(applyFull(r, env)) { claimed =>
          applied(claimed, env).flatMap {
            case Left(failures) if EarlierEras.isIncorrectClaimedFlag(eraOf, failures) =>
              r.withIsValid(IsPhase2Valid.Phase2Invalid).fold(applyFull(r, env))(applyFull(_, env))
            case Left(failures)  => Left(refused(r.id)(failures))
            case Right(admitted) => Right(admitted)
          }
        }

  /** A held transaction applied again as the build's consensus applies it
    * ([[LedgerMempoolRun.reapply]]: 11.1's `reapplyTx`, 11.2's and the Leios build's
    * `reapplyValidatedTx`). The transaction stays as held.
    */
  def reapply(
      held: EarlierAdmitted[E],
      env: EarlierPoolEnv
  ): Either[Rejection, EarlierPoolLedger[E]] =
    judged(held.read.id)(
      run.reapply(env.judging, mempoolEnv(env.slot), ls, held.validated)
    ).map(after => copy(ls = after))

  /** A held transaction of an earlier era, translated into this one, `r`, reapplied as 11.1's
    * consensus reapplies it across the crossing ([[LedgerMempoolRun.reapplyTranslated]]): the
    * ledger after it, and the transaction held from then on.
    */
  def reapplyTranslated(
      r: EarlierRead[E],
      env: EarlierPoolEnv
  ): Either[Rejection, (EarlierPoolLedger[E], EarlierAdmitted[E])] =
    judged(r.id)(run.reapplyTranslated(env.judging, mempoolEnv(env.slot), ls, r.tx)).map(
      (after, validated) => copy(ls = after) -> EarlierAdmitted(r, validated)
    )

object EarlierPoolLedger:
  /** The pool's ledger of `era` of the new-epoch state `nes`, ticked to the slot after the tip;
    * parameters in force that do not read into the era's ([[PParamsError]]) give none.
    */
  def of[E <: EraTag](
      era: LedgerMempoolEra[E],
      nes: NewEpochState[E]
  ): Either[ConwayView.Unavailable, EarlierPoolLedger[E]] =
    val ls = nes.es.ls
    EarlierEras
      .pparams(era, EarlierEras.govIs(era)(ls.utxo.gov).curPParams)
      .bimap(
        ConwayView.Unavailable.Params(_),
        EarlierPoolLedger(
          era,
          ls,
          nes.es.chainAccount,
          nes.epoch.toBigInt,
          _,
          nes.layout.stateLayout
        )
      )

/** The pool's ledger of Conway, whose transactions Conway's MEMPOOL judges on the era's types
  * (`LedgerSupportsMempool (ShelleyBlock proto ConwayEra)`, ouroboros-consensus 82ecba32
  * `Shelley/Ledger/Mempool.hs`; `ApplyTx ConwayEra`, cardano-ledger f649f975 `Conway.hs:50-59`,
  * [[ConwayMempoolRun]]): the ledger state of the new-epoch state ticked to the slot after the tip
  * (`mkMempoolState`, `Shelley/API/Mempool.hs:384-385`) and its chain account (`mkMempoolEnv`,
  * `:363-377`), the epoch, the parameters in force read into Conway's once, when the ledger is made
  * ([[ConwayPoolLedger.of]]), and the layout of the state, which Conway's decoders read a
  * transaction's pool registrations in ([[ConwayRead.of]]). Its rule is MEMPOOL
  * (`mempoolTransition`, `Conway/Rules/Mempool.hs:91-138` (f649f975)), which each build's consensus
  * applies a transaction by (`applyShelleyTx`, `Shelley/Ledger/Mempool.hs:288` (82ecba329), `:312`
  * (808e4005), `:335` (d91b3557)) and applies a held one again by ([[reapply]]); the node has no
  * other Conway MEMPOOL.
  */
final case class ConwayPoolLedger private (
    ls: LedgerState[Conway],
    account: ChainAccountState,
    epoch: BigInt,
    pp: PParams[Conway],
    layout: StateLayout
) extends PoolLedger:
  def era: Era = Era.Conway

  /** The parameters in force, in the node's record. */
  def params: ProtocolParams = ls.utxo.gov.curPParams

  def utxo: Utxo = ls.utxo.utxo.utxo

  def withUtxo(u: Utxo): ConwayPoolLedger =
    copy(ls = ls.copy[Conway](utxo = ls.utxo.copy(utxo = UtxoTables(u))))

  /** `t`, which the flat decoders read, read by Conway's in the ledger's layout
    * ([[ConwayRead.of]]): where they refuse what the flat ones read, the node's two readings
    * disagree, which is no verdict on the transaction ([[ConwayUnjudged.Projection]]).
    */
  def read(t: xyz.kd5ujc.scarab.node.mempool.EraTx): Either[Rejection, ConwayRead] =
    ConwayRead
      .of(t, layout)
      .leftMap(e => Rejection.ConwayUnjudged(Some(t.parts.id), ConwayUnjudged.Projection(e)))

  /** `mkMempoolEnv` of the slot (`Shelley/API/Mempool.hs:363-377`, cardano-ledger f649f975). */
  private def mempoolEnv(slot: BigInt): EraLedgerEnv[Conway] =
    ConwayMempoolRun.mkMempoolEnv(slot, pp, account)

  /** The stored outputs of the transaction's inputs, read into the era. */
  private def utxoOf(r: ConwayRead): Either[Rejection, UTxO[Conway]] =
    ConwayMempoolRun
      .utxoOf(ls, r.tx)
      .leftMap(d => ConwayUnjudged.rejection(r.id, ConwayRuleDefect.UtxoState(d)))

  /** A judgment of Conway's rules on `r`: a defect ([[ConwayUnjudged.rejection]]), the refusal
    * ([[Rejection.ConwayRefused]]), or what the transaction leaves.
    */
  private def judged[A](r: ConwayRead)(outcome: ConwayMempoolRun.Outcome[A]): Either[Rejection, A] =
    outcome
      .leftMap(ConwayUnjudged.rejection(r.id, _))
      .flatMap(_.leftMap(e => Rejection.ConwayRefused(r.id, e.failures)))

  /** `txMeasurePhase1` of Conway under the parameters in force ([[ConwayPoolLedger.phase1]]). */
  def phase1(r: ConwayRead): Either[Rejection, TxMeasure] = ConwayPoolLedger.phase1(pp, r)

  /** `txMeasurePhase2` of Conway (`txMeasureRefScripts`, `Shelley/Ledger/Mempool.hs:714-726`,
    * ouroboros-consensus 82ecba32): the reference-script bytes of the transaction's spent and
    * reference inputs in the state after the held transactions (`txNonDistinctRefScriptsSize`,
    * `Conway/UTxO.hs:164-170`, cardano-ledger f649f975), at most `maxRefScriptSizePerTx`
    * (`ppMaxRefScriptSizePerTxG`, `Conway/PParams.hs:981`), or LEDGER's
    * `ConwayTxRefScriptsSizeTooBig`.
    */
  def phase2(r: ConwayRead): Either[Rejection, Long] =
    for
      u <- utxoOf(r)
      size = ConwayUTxO.txNonDistinctRefScriptsSize[Conway, TxLevel.Top](u, r.tx)(using
        EraTx.conway,
        EraTxBody.conway,
        EraTx.conway.bodyOf.top,
        EraTxBody.conway.top
      )
      limit = EraPParams.conway.ppMaxRefScriptSizePerTxG.get(pp).value.toLong
      _ <- Either.cond(
        size <= limit,
        (),
        Rejection.ConwayRefused(
          r.id,
          NonEmptyChain.one(
            ConwayLedgerPredFailure.ConwayTxRefScriptsSizeTooBig[Conway](Mismatch(size, limit))
          )
        )
      )
    yield size

  /** `applyTxWithFullValidation` (`Shelley/API/Mempool.hs:406-413`, cardano-ledger f649f975) of `r`
    * at the environment's slot ([[ConwayMempoolRun.applyTx]]): the ledger after it, and the
    * transaction as held with what it was validated with.
    */
  private def applyFull(
      r: ConwayRead,
      env: ConwayPoolEnv
  ): Either[Rejection, (ConwayPoolLedger, ConwayAdmitted)] =
    judged(r)(ConwayMempoolRun.applyTx(env.judging, mempoolEnv(env.slot), ls, r.tx)).map(
      (after, validated) => copy(ls = after) -> ConwayAdmitted(r, validated)
    )

  /** `applyTx` of Conway (`applyShelleyTx`, `Shelley/Ledger/Mempool.hs:288-323`, through
    * `applyAlonzoBasedTx`, `Shelley/Eras.hs:190-269`, ouroboros-consensus 82ecba32): a local
    * transaction (`Intervene`) applied as it is; a peer's (`DoNotIntervene`) applied with its flag
    * `Phase2Valid`, and, when the only failure is UTXOS's `ValidationTagMismatch`
    * (`isIncorrectClaimedFlag` of Conway, `:326-338`; 808e4005 `:338-350`, whatever the flag it
    * names), again with `Phase2Invalid`, that result the answer.
    */
  def admit(
      r: ConwayRead,
      env: ConwayPoolEnv,
      source: Source
  ): Either[Rejection, (ConwayPoolLedger, ConwayAdmitted)] =
    source match
      case Source.Local => applyFull(r, env)
      case Source.Remote =>
        applyFull(r.withIsValid(IsPhase2Valid.Phase2Valid), env) match
          case Left(Rejection.ConwayRefused(_, failures))
              if ConwayPoolLedger.isIncorrectClaimedFlag(failures) =>
            applyFull(r.withIsValid(IsPhase2Valid.Phase2Invalid), env)
          case other => other

  /** A held transaction applied again as the build's consensus applies it
    * ([[ConwayMempoolRun.reapply]]; `reapplyShelleyTx`: 11.1's `SL.reapplyTx`,
    * `Shelley/Ledger/Mempool.hs:325-338` (82ecba329), 11.2's and the Leios build's
    * `SL.reapplyValidatedTx`, `:349-362` (808e4005) and `:372-385` (d91b3557)). The transaction
    * stays as held.
    */
  def reapply(held: ConwayAdmitted, env: ConwayPoolEnv): Either[Rejection, ConwayPoolLedger] =
    reapplied(held, env).flatMap(_.leftMap(r => r: Rejection))

  /** [[reapply]] with its two failures kept apart, by the type of the run's outcome: a defect of
    * Conway's rules, the node's own, which is no verdict on the transaction
    * ([[ConwayUnjudged.rejection]]), on the left; the refusal of the transaction
    * ([[Rejection.ConwayRefused]]) or the ledger after it on the right.
    */
  def reapplied(
      held: ConwayAdmitted,
      env: ConwayPoolEnv
  ): Either[Rejection, Either[Rejection.ConwayRefused, ConwayPoolLedger]] =
    ConwayMempoolRun
      .reapply(env.judging, mempoolEnv(env.slot), ls, held.validated)
      .bimap(
        ConwayUnjudged.rejection(held.read.id, _),
        _.bimap(
          e => new Rejection.ConwayRefused(held.read.id, e.failures),
          after => copy(ls = after)
        )
      )

  /** A held transaction of the era before Conway, translated into it, `r`, reapplied as 11.1's
    * consensus reapplies it across the crossing ([[ConwayMempoolRun.reapplyTranslated]]): the
    * ledger after it, and the transaction held from then on.
    */
  def reapplyTranslated(
      r: ConwayRead,
      env: ConwayPoolEnv
  ): Either[Rejection, (ConwayPoolLedger, ConwayAdmitted)] =
    judged(r)(ConwayMempoolRun.reapplyTranslated(env.judging, mempoolEnv(env.slot), ls, r.tx))
      .map((after, validated) => copy(ls = after) -> ConwayAdmitted(r, validated))

object ConwayPoolLedger:
  /** `txMeasurePhase1` of Conway (`txMeasureAlonzo`, ouroboros-consensus 82ecba32
    * `Shelley/Ledger/Mempool.hs:590-612`): the size (`sizeTxF`) at most `maxTxSize` and the
    * execution units (`totExUnits`) pointwise at most `maxTxExUnits`, the two accumulated, size
    * first, as `Validation` accumulates them; each failure UTXO's (`MaxTxSizeUTxO`,
    * `ExUnitsTooBigUTxO`) under LEDGER's UTXOW, under the parameters `pp`. The measure's bytes are
    * the size plus [[Capacity.PerTxOverhead]] ([[ConwayRead.measure]]).
    */
  def phase1(pp: PParams[Conway], r: ConwayRead): Either[Rejection, TxMeasure] =
    val size = BigInt(r.size)
    val units = r.units
    val maxTxSize = EraPParams.ppMaxTxSizeL[Conway].get(pp).value
    val maxTxExUnits = AlonzoEraPParams.ppMaxTxExUnitsL[Conway].get(pp).units
    val inject = InjectLedgerFailure.conwayUtxow[ConwayUtxoPredFailure[Conway]]
    val tooBig = Option.unless(size <= maxTxSize)(
      inject.injectFailure(ConwayUtxoPredFailure.MaxTxSizeUTxO[Conway](Mismatch(size, maxTxSize)))
    )
    val tooMuch = Option.unless(units.fits(maxTxExUnits))(
      inject.injectFailure(
        ConwayUtxoPredFailure.ExUnitsTooBigUTxO[Conway](Mismatch(units, maxTxExUnits))
      )
    )
    NonEmptyChain
      .fromSeq(tooBig.toList ++ tooMuch.toList)
      .map(Rejection.ConwayRefused(r.id, _))
      .toLeft(r.measure)

  /** The pool's ledger of the new-epoch state `nes`, ticked to the slot after the tip; parameters
    * in force that do not read into Conway's ([[PParamsError]]) give none.
    */
  def of(nes: NewEpochState[Conway]): Either[PParamsError, ConwayPoolLedger] =
    of(nes.es.ls, nes.es.chainAccount, nes.epoch.toBigInt, nes.layout.stateLayout)

  /** The pool's ledger of the ledger state `ls` of the epoch `epoch`, ticked to the slot after the
    * tip, with the chain account `account`, in the layout `layout`.
    */
  def of(
      ls: LedgerState[Conway],
      account: ChainAccountState,
      epoch: BigInt,
      layout: StateLayout
  ): Either[PParamsError, ConwayPoolLedger] =
    ConwayPParams
      .fromStored(ls.utxo.gov.curPParams)
      .map(p => ConwayPoolLedger(ls, account, epoch, PParams[Conway](p), layout))

  /** `isIncorrectClaimedFlag` of Conway (`Shelley/Eras.hs:326-338`, ouroboros-consensus 82ecba32;
    * `:338-350` at 808e4005): the only failure is UTXOS's `ValidationTagMismatch`, under LEDGER's
    * UTXOW and UTXO, whatever the flag it names.
    */
  def isIncorrectClaimedFlag(failures: NonEmptyChain[ConwayLedgerPredFailure[Conway]]): Boolean =
    failures.length == 1 && (failures.head match
      case ConwayLedgerPredFailure.ConwayUtxowFailure(
            ConwayUtxowPredFailure.UtxoFailure(
              ConwayUtxoPredFailure.UtxosFailure(
                ConwayUtxosPredFailure.ValidationTagMismatch(_, _)
              )
            )
          ) =>
        true
      case _ => false)

/** The state a Dijkstra transaction is judged against, and the rules that judge it
  * (`LedgerSupportsMempool (ShelleyBlock proto DijkstraEra)`, ouroboros-consensus 2416493b
  * `ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:214-245`):
  * the ledger state (`mkMempoolState`, cardano-ledger 9df9f98c `Shelley/API/Mempool.hs:384-385`)
  * and the chain account of a state ticked to the slot judged at, its parameters and proposals
  * those of its governance state, the era's record. The pool's ledger holds one
  * ([[DijkstraLedger]]), and so does a forging snapshot, judged at the slot it forges in.
  */
final case class DijkstraState private (ls: LedgerState[Dijkstra], account: ChainAccountState):
  def utxo: Utxo = ls.utxo.utxo.utxo

  def withUtxo(u: Utxo): DijkstraState =
    copy(ls = ls.copy[Dijkstra](utxo = ls.utxo.copy[Dijkstra](utxo = UtxoTables(u))))

  /** The state with `ebA` the last announcement (`lsLastEbAnnouncement`), as a block announcing it
    * leaves the ledger state.
    */
  def withAnnouncement(ebA: xyz.kd5ujc.scarab.ledger.state.EbAnnouncement): DijkstraState =
    copy(ls = ls.copy[Dijkstra](lastEbAnnouncement = Some(ebA)))

  private def unjudged(id: Bytes)(cause: DijkstraUnjudged): Rejection =
    Rejection.DijkstraUnjudged(Some(id), cause)

  private def refused(id: Bytes)(failures: NonEmptyChain[DijkstraMempoolPredFailure[Dijkstra]]) =
    Rejection.DijkstraRefused(id, failures)

  /** The state's parameters and proposals: its governance state's. */
  private def readable: DijkstraState.Readable =
    DijkstraState.Readable(ls.utxo.gov.cgsCurPParams, ls.utxo.gov.cgsProposals)

  /** The stored outputs of the transaction's inputs, read into the era. */
  private def utxoOf(tx: ETx[TxLevel.Top, Dijkstra]): Either[Rejection, UTxO[Dijkstra]] =
    DijkstraMempoolRun
      .utxoOf(ls, tx)
      .leftMap(d => unjudged(tx.id)(DijkstraUnjudged.UtxoState(d)))

  /** The state's parameters in force. */
  def parameters: PParams[Dijkstra] = readable.pp

  /** `batchNonDistinctRefScriptsSize` of `tx` against this state's UTxO set
    * (`Dijkstra/UTxO.hs:371-384`, cardano-ledger cf400247): the reference scripts its top level and
    * its sub-transactions spend or read, the `dsattRefScriptsSize` LEDGER accumulates
    * (`Dijkstra.hs:192`).
    */
  def batchRefScriptsSize(tx: ETx[TxLevel.Top, Dijkstra]): Either[Rejection, Long] =
    utxoOf(tx).map(
      xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraUTxO.batchNonDistinctRefScriptsSize(_, tx)
    )

  /** `txMeasurePhase1` of Dijkstra (`txMeasureAlonzo`, ouroboros-consensus 2416493b
    * `Shelley/Ledger/Mempool.hs:654-676`): the size (`sizeTxF`) at most `maxTxSize`
    * (`txInBlockSize`, `:445-458`) and the execution units (`totExUnits`, which is
    * `getTotalExUnits`, cardano-ledger 9df9f98c `Alonzo/Tx.hs:510-515`) pointwise at most
    * `maxTxExUnits`, the two accumulated, size first, as `Validation` accumulates them; each
    * failure Dijkstra's (`MaxTxSizeUTxO DijkstraEra`, `:536-546`; `ExUnitsTooBigUTxO DijkstraEra`,
    * `:718-728`). The measure's bytes are the size plus [[Capacity.PerTxOverhead]].
    */
  def phase1(t: DijkstraRead): Either[Rejection, TxMeasure] =
    val r = readable
    val size = BigInt(t.size)
    val maxTxSize = EraPParams.ppMaxTxSizeL[Dijkstra].get(r.pp).value
    val units = EraTx.dijkstra.getTotalExUnits[TxLevel.Top](t.tx)(using BothLevels.Top)
    val maxTxExUnits = AlonzoEraPParams.ppMaxTxExUnitsL[Dijkstra].get(r.pp).units
    val inject = InjectMempoolFailure.dijkstraUtxo
    val tooBig = Option.unless(size <= maxTxSize)(
      inject.injectFailure(
        DijkstraUtxoPredFailure.MaxTxSizeUTxO[Dijkstra](Mismatch(size, maxTxSize))
      )
    )
    val tooMuch = Option.unless(units.fits(maxTxExUnits))(
      inject.injectFailure(
        DijkstraUtxoPredFailure.ExUnitsTooBigUTxO[Dijkstra](Mismatch(units, maxTxExUnits))
      )
    )
    NonEmptyChain
      .fromSeq(tooBig.toList ++ tooMuch.toList)
      .map(refused(t.id))
      .toLeft(TxMeasure(t.size + Capacity.PerTxOverhead, units.mem, units.steps, 0L))

  /** `txMeasurePhase2` of Dijkstra (`txMeasureRefScripts`, `Shelley/Ledger/Mempool.hs:775-798`):
    * the reference-script bytes of the top-level transaction's spent and reference inputs
    * (`txNonDistinctRefScriptsSize`, cardano-ledger 9df9f98c `Conway/UTxO.hs:161-170`, not the
    * sub-transactions', which LEDGER counts) in the state after the held transactions, at most
    * `maxRefScriptSizePerTx` of the parameters (`ppMaxRefScriptSizePerTxG`), or Dijkstra's
    * `DijkstraTxRefScriptsSizeTooBig` (`:812-821`).
    */
  def phase2(t: DijkstraRead): Either[Rejection, Long] =
    val r = readable
    for
      u <- utxoOf(t.tx)
      size = DijkstraState.refScriptsSize(u, t.tx)
      limit = EraPParams.dijkstra.ppMaxRefScriptSizePerTxG.get(r.pp).value.toLong
      _ <- Either.cond(
        size <= limit,
        (),
        refused(t.id)(
          NonEmptyChain.one(
            DijkstraMempoolPredFailure.LedgerFailure[Dijkstra](
              DijkstraLedgerPredFailure.DijkstraTxRefScriptsSizeTooBig[Dijkstra](
                Mismatch(size, limit)
              )
            )
          )
        )
      )
    yield size

  /** MEMPOOL on `stAnnTx` with `validation` ([[DijkstraMempoolRun.mempool]]), at `mkMempoolEnv` of
    * the slot (`Shelley/API/Mempool.hs:363-377`, cardano-ledger 9df9f98c;
    * [[DijkstraClosure.mkMempoolEnv]]): the ledger after it, its proposals the governance state's.
    */
  private def judged(
      id: Bytes,
      r: DijkstraState.Readable,
      stAnnTx: StAnnTx[TxLevel.Top, Dijkstra],
      env: DijkstraPoolEnv,
      validation: TxEnv.Validation
  ): Either[Rejection, DijkstraState] =
    DijkstraMempoolRun
      .mempool(
        env.rules,
        DijkstraClosure.mkMempoolEnv(env.slot, r.pp, account),
        stAnnTx,
        env.context(validation),
        ls,
        r.proposals,
        env.evaluator,
        env.verdicts,
        env.decoder
      )
      .leftMap(d => unjudged(id)(DijkstraUnjudged.Rules(d)))
      .flatMap(_.leftMap(refused(id)))
      .map(withProposals)

  /** The state of the ledger state `after` a rule, its governance state's proposals `proposals`. */
  private def withProposals(
      after: LedgerState[Dijkstra],
      proposals: Proposals[Dijkstra]
  ): DijkstraState =
    copy(ls =
      after.copy[Dijkstra](utxo =
        after.utxo.copy[Dijkstra](gov = after.utxo.gov.copy(cgsProposals = proposals))
      )
    )

  /** `applyTxWithFullValidation` (`Shelley/API/Mempool.hs:406-413`, cardano-ledger 9df9f98c) of `t`
    * as it is (`defaultApplyShelleyBasedTx`, ouroboros-consensus 2416493b
    * `Shelley/Eras.hs:172-190`): annotated against the state's UTxO set with an empty cache
    * (`defaultApplyTxWithValidation`, `:267-296`), then MEMPOOL with every check; the ledger after
    * it, and the transaction as held with what it was validated with.
    */
  def applyFull(
      t: DijkstraRead,
      env: DijkstraPoolEnv
  ): Either[Rejection, (DijkstraState, DijkstraAdmitted)] =
    validatedFull(t.tx, env).map((next, validated) => (next, DijkstraAdmitted(t, validated)))

  /** [[applyFull]] of a transaction in the era's types: the ledger after it, and what it was
    * validated with.
    */
  private def validatedFull(
      tx: ETx[TxLevel.Top, Dijkstra],
      env: DijkstraPoolEnv
  ): Either[Rejection, (DijkstraState, DijkstraValidated)] =
    val r = readable
    for
      u <- utxoOf(tx)
      stAnnTx = DijkstraMempoolRun.annotate(env.clock.posix, r.pp, u, tx)
      next <- judged(tx.id, r, stAnnTx, env, TxEnv.Validation.All)
    yield (
      next,
      DijkstraValidated(stAnnTx, EraPParams.dijkstra.ppProtocolVersionL.get(r.pp), env.slot)
    )

  /** Dijkstra's LEDGER on `tx`, a transaction of an endorser block's closure, as rc-2026w49's
    * re-builder resolves it (`snocTxEbReBuilderDijkstra`,
    * `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Block/Endorser/ReBuilder.hs:298-315`,
    * cardano-ledger cf400247; [[DijkstraRebuilderRun.ledger]]): annotated against the state's UTxO
    * set with an empty cache at the state's parameters (`unsafeMakeValidatedTx`,
    * `Shelley/API/Mempool.hs:140-159`), then LEDGER, with no MEMPOOL check before it, in the
    * re-builder's environment (`ledgerEnv`, `ReBuilder.hs:393-400`: the slot of the state's last
    * tick, which the voter ticks the state to, no epoch, the least index;
    * [[DijkstraClosure.mkMempoolEnv]] of the slot), with `validation`: every check for a
    * transaction supplied as it is ([[TxEnv.Validation.All]], `ValidateAll`, `:310-312`), the
    * static ones skipped for one the transaction cache holds validated
    * ([[TxEnv.Validation.NonStatic]], `ValidateSuchThat (notElem lblStatic)`, `:304-306`, whose
    * protocol version is the state's own, as `supply` makes its token from this state,
    * ouroboros-consensus a65b396b `Shelley/Leios.hs:264-268`). The transaction's validity flag is
    * the block's. No verdict ([[Rejection.DijkstraUnjudged]]), LEDGER's failures, or the state
    * after.
    */
  def rebuild(
      tx: ETx[TxLevel.Top, Dijkstra],
      env: DijkstraPoolEnv,
      validation: TxEnv.Validation
  ): Either[Rejection, Either[NonEmptyChain[DijkstraLedgerPredFailure[Dijkstra]], DijkstraState]] =
    val r = readable
    utxoOf(tx).flatMap { u =>
      DijkstraRebuilderRun
        .ledger(
          env.rules,
          DijkstraClosure.mkMempoolEnv(env.slot, r.pp, account),
          DijkstraMempoolRun.annotate(env.clock.posix, r.pp, u, tx),
          u,
          env.context(validation),
          ls,
          r.proposals,
          env.evaluator,
          env.verdicts,
          env.decoder
        )
        .bimap(
          d => unjudged(tx.id)(DijkstraUnjudged.Rules(d)),
          _.map((after, proposals) => withProposals(after, proposals))
        )
    }

  /** The major protocol version of the state's parameters (`pvMajor`, `Shelley/Leios.hs:221-223`,
    * ouroboros-consensus a65b396b).
    */
  def protocolMajor: Version =
    EraPParams.dijkstra.ppProtocolVersionL.get(readable.pp).pvMajor

  /** `applyTx` of Dijkstra (`applyShelleyTx`, `Shelley/Ledger/Mempool.hs:331-366`, through
    * `applyAlonzoBasedTx`, `Shelley/Eras.hs:291-342`, ouroboros-consensus 2416493b): a local
    * transaction (`Intervene`) applied as it is; a peer's (`DoNotIntervene`) applied with its flag
    * `Phase2Valid`, and, when the only failure is UTXOS's `ValidationTagMismatch`
    * (`isIncorrectClaimedFlag` of Dijkstra, `:409-420`, whatever the flag it names), again with
    * `Phase2Invalid`, that result the answer.
    */
  def admit(
      t: DijkstraRead,
      env: DijkstraPoolEnv,
      source: Source
  ): Either[Rejection, (DijkstraState, DijkstraAdmitted)] =
    source match
      case Source.Local => applyFull(t, env)
      case Source.Remote =>
        applyFull(t.withIsValid(IsPhase2Valid.Phase2Valid), env) match
          case Left(Rejection.DijkstraRefused(_, failures))
              if DijkstraState.isIncorrectClaimedFlag(failures) =>
            applyFull(t.withIsValid(IsPhase2Valid.Phase2Invalid), env)
          case other => other

  /** `reapplyTx` of Dijkstra (`reapplyShelleyTx`, `Shelley/Ledger/Mempool.hs:368-392`), which is
    * `reapplyValidatedTx` (`Shelley/API/Mempool.hs:420-440`, cardano-ledger 9df9f98c): under the
    * major protocol version `held` was validated at, MEMPOOL without the static checks on the
    * annotation of its validation (`defaultReapplyValidatedTx`, `:298-323`); under another, with
    * every check on the transaction annotated again. The transaction stays as held.
    */
  def reapply(held: DijkstraAdmitted, env: DijkstraPoolEnv): Either[Rejection, DijkstraState] =
    val id = held.read.id
    val r = readable
    val current = EraPParams.dijkstra.ppProtocolVersionL.get(r.pp)
    if current.pvMajor == held.validated.protocolVersion.pvMajor then
      judged(id, r, held.validated.stAnnTx, env, TxEnv.Validation.NonStatic)
    else applyFull(held.read, env).map(_._1)

object DijkstraState:
  /** The state's parameters and proposals in the era's types. */
  final case class Readable(pp: PParams[Dijkstra], proposals: Proposals[Dijkstra])

  /** The state of `nes` a Dijkstra transaction is judged against (`mkMempoolState`,
    * `Shelley/API/Mempool.hs:384-385`, cardano-ledger 9df9f98c): its ledger state and chain
    * account.
    */
  def of(nes: NewEpochState[Dijkstra]): DijkstraState =
    DijkstraState(nes.es.ls, nes.es.chainAccount)

  /** `isIncorrectClaimedFlag` of Dijkstra (`Shelley/Eras.hs:409-420`, ouroboros-consensus
    * 2416493b): the only failure is UTXOS's `ValidationTagMismatch`, under LEDGER's UTXOW and UTXO,
    * whatever the flag it names.
    */
  def isIncorrectClaimedFlag(
      failures: NonEmptyChain[DijkstraMempoolPredFailure[Dijkstra]]
  ): Boolean =
    failures.length == 1 && (failures.head match
      case DijkstraMempoolPredFailure.LedgerFailure(
            DijkstraLedgerPredFailure.DijkstraUtxowFailure(
              DijkstraUtxowPredFailure.UtxoFailure(
                DijkstraUtxoPredFailure.UtxosFailure(
                  ConwayUtxosPredFailure.ValidationTagMismatch(_, _)
                )
              )
            )
          ) =>
        true
      case _ => false)

  private val t = EraTx.dijkstra
  private val b = EraTxBody.dijkstra
  private given BothLevels[TxLevel.Top] = BothLevels.Top

  /** `txNonDistinctRefScriptsSize` of the top-level transaction (`Conway/UTxO.hs:161-170`,
    * cardano-ledger 9df9f98c), as `txMeasureRefScripts` reads it.
    */
  private[mempool] def refScriptsSize(utxo: UTxO[Dijkstra], tx: ETx[TxLevel.Top, Dijkstra]): Long =
    ConwayUTxO.txNonDistinctRefScriptsSize[Dijkstra, TxLevel.Top](utxo, tx)(using t, b)

  /** The inputs at every level whose stored outputs a held transaction's rules read
    * (`getTransactionKeySets`, `allInputsTxBodyF`, ouroboros-consensus 2416493b
    * `Shelley/Ledger/Mempool.hs:226-230`).
    */
  def readSet(txs: Iterable[DijkstraRead]): Vector[TxIn] =
    txs.iterator
      .flatMap(r => t.bodyOf.allInputs(t.body[TxLevel.Top](r.tx)))
      .toVector

/** The pool's ledger of Dijkstra: the state of the new-epoch state ticked to the slot after the tip
  * ([[DijkstraState]]), the epoch and the parameters in the node's record of that state, and
  * `reservation`, one endorser block's share of the pool (`mempoolEbReservation` of
  * `ebCapacityTxMeasure`, [[Capacity.endorserBlockReservation]]), which passed
  * `guardLeiosWireLimit` when the ledger was made ([[DijkstraLedger.of]]).
  */
final case class DijkstraLedger private (
    state: DijkstraState,
    epoch: BigInt,
    params: ProtocolParams,
    reservation: TxMeasure
) extends PoolLedger:
  def era: Era = Era.Dijkstra

  def utxo: Utxo = state.utxo

  def withUtxo(u: Utxo): DijkstraLedger = copy(state = state.withUtxo(u))

  def phase1(t: DijkstraRead): Either[Rejection, TxMeasure] = state.phase1(t)

  def phase2(t: DijkstraRead): Either[Rejection, Long] = state.phase2(t)

  def admit(
      t: DijkstraRead,
      env: DijkstraPoolEnv,
      source: Source
  ): Either[Rejection, (DijkstraLedger, DijkstraAdmitted)] =
    state.admit(t, env, source).map((next, held) => copy(state = next) -> held)

  def reapply(held: DijkstraAdmitted, env: DijkstraPoolEnv): Either[Rejection, DijkstraLedger] =
    state.reapply(held, env).map(next => copy(state = next))

object DijkstraLedger:
  /** The pool's ledger of the new-epoch state `nes`, ticked to the slot after the tip: its
    * endorser-block reservation first passes `guardLeiosWireLimit` (`Shelley/Ledger/Mempool.hs:
    * 915-939`, ouroboros-consensus 2416493b), which the reference applies where the mempool
    * computes its capacity from the state (`computeMempoolCapacity`, `Mempool/Capacity.hs:69-82`,
    * into the strict `isCapacity` of `initInternalState` and of every revalidation,
    * `Mempool/Impl/Common.hs:185, 258, 639`), so that parameters the wire cannot carry stop the
    * node when the pool first learns them. The reservation is `mempoolEbReservation` of the state's
    * `ebCapacityTxMeasure` (ouroboros-consensus a65b396b `Shelley/Ledger/Mempool.hs:954-958`,
    * [[Capacity.ebCapacityTxMeasure]]): zero while the committee of the state's epoch cannot reach
    * a quorum, and then without the wire limit's refusal, which applies only to a quorate state.
    */
  def of(
      nes: NewEpochState[Dijkstra]
  ): Either[Capacity.EndorserBlockReferencesOverWire, DijkstraLedger] =
    val params = EraLedger.curPParams(nes.es.ls.utxo.gov)
    Capacity
      .ebCapacityTxMeasure(params, Capacity.epochCommittee(nes))
      .map(eb => DijkstraLedger(DijkstraState.of(nes), nes.epoch.toBigInt, params, eb.closure))

  /** The inputs at every level whose stored outputs held transactions' rules read. */
  def readSet(txs: Iterable[DijkstraRead]): Vector[TxIn] = DijkstraState.readSet(txs)
