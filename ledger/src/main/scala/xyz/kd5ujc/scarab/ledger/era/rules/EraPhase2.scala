// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.data.{Chain, NonEmptyList, NonEmptyVector}
import cats.syntax.all.*
import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{
  LedgerFailure,
  Phase2,
  PlutusStats,
  PosixClock,
  ProtocolParams,
  Redeemer,
  ScriptLocation,
  TranslationError,
  TxIn,
  TxOut as FlatTxOut
}
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.era.conway.{
  ConwayContextError,
  ConwayPlutusPurpose,
  ConwayTxCert,
  ConwayTxOut
}
import xyz.kd5ujc.scarab.ledger.rules.{Convert, TxDependencies}
import xyz.kd5ujc.scarab.ledger.state.{Conway, EraTag, LedgerState}
import xyz.kd5ujc.scarab.plutus.{EvalFailure, EvalResult}

/** What of Conway's BBODY events the node's phase-2 counters read ([[ConwayPhase2.counted]]):
  * UTXOS's scripts that passed and those that failed, and UTXO's change of the deposits, which it
  * tells for every transaction flagged valid, after its scripts (`updateUTxOState`,
  * `Babbage/Rules/Utxo.hs:449-486`, cardano-ledger f649f975, through Shelley's `updateUTxOState`,
  * `Shelley/Rules/Utxo.hs`) and never for one flagged invalid.
  */
enum ScriptsTold:
  /** `SuccessfulPlutusScriptsEvent`: the scripts of a transaction that passed. */
  case Passed(scripts: Int)

  /** `FailedPlutusScriptsEvent`: the scripts of a transaction flagged invalid that failed. */
  case Failed(scripts: Int)

  /** `TotalDeposits`: a transaction flagged valid changed the UTxO state. */
  case Applied

object ScriptsTold:
  /** UTXOS's event of an era whose UTXOS is Conway's as the counters read it: the scripts that
    * passed or failed. Typed at the era's event, so that a pattern on it narrows to Conway's
    * events, which the family of the eras' UTXOS events (Babbage's among them) does not.
    */
  def ofUtxos[E <: EraTag](event: ConwayUtxosEvent[E]): Option[ScriptsTold] = event match
    case ConwayUtxosEvent.SuccessfulPlutusScriptsEvent(ps) => Some(Passed(ps.size))
    case ConwayUtxosEvent.FailedPlutusScriptsEvent(ps)     => Some(Failed(ps.size))

  /** The event of Conway's BBODY as the counters read it, if they read it. */
  def of(event: BbodyEvent[Conway]): Option[ScriptsTold] = event match
    case AlonzoBbodyEvent.ShelleyInAlonzoEvent(
          ShelleyBbodyEvent.LedgersEvent(ShelleyLedgersEvent.LedgerEvent(ledger))
        ) =>
      ledger match
        case ConwayLedgerEvent.UtxowEvent(utxow) =>
          // UTXOW's event matched apart: a pattern nested in LEDGER's leaves the family of the
          // earlier eras' cases unreduced (`UtxowEvent`)
          utxow match
            case AlonzoUtxowEvent.WrappedShelleyEraEvent(ShelleyUtxowEvent.UtxoEvent(utxo)) =>
              utxo match
                case AlonzoUtxoEvent.UtxosEvent(utxos)   => ofUtxos[Conway](utxos)
                case AlonzoUtxoEvent.TotalDeposits(_, _) => Some(Applied)
                case AlonzoUtxoEvent.TxUTxODiff(_, _)    => None
        case ConwayLedgerEvent.CertsEvent(_) | ConwayLedgerEvent.GovEvent(_) => None

  /** The node's phase-2 counters ([[PlutusStats]]) of the scripts `told`, in BBODY's order, from
    * zero, with `integrityChecked` as the era counts it: the scripts told since the last
    * transaction ended are the next one's, which ends at its failed scripts or at its change of the
    * state ([[ConwayPhase2.counted]] says why); `succeeded` counts the transactions whose scripts
    * passed and that changed the state, `failed` those whose scripts failed, and `scripts` every
    * script of either.
    */
  def counted(told: Chain[ScriptsTold], integrityChecked: Long): PlutusStats =
    final case class Tally(stats: PlutusStats, passed: Long)
    told
      .foldLeft(Tally(PlutusStats.zero.copy(integrityChecked = integrityChecked), 0L)) {
        case (tally, Passed(n)) => tally.copy(passed = tally.passed + n)
        case (Tally(stats, passed), Failed(n)) =>
          Tally(stats.copy(failed = stats.failed + 1, scripts = stats.scripts + passed + n), 0L)
        case (tally @ Tally(stats, passed), Applied) =>
          if passed == 0 then tally
          else
            Tally(stats.copy(succeeded = stats.succeeded + 1, scripts = stats.scripts + passed), 0L)
      }
      .stats

/** The node's phase-2 observations of a block an era's rules apply ([[EraBlockRun]]): Scarab's own,
  * which the reference has none of, and which the removed flat rules made from their evaluations.
  * Generic in the era over the reference's classes of its transactions (`eraTx`), outputs, Plutus
  * contexts, parameters and scripts; what the classes do not give is the era's own, glue as the
  * rest: the parameters as the node records them ([[storedParams]]), a redeemer's key in the node's
  * flat form ([[pointer]]), the reference inputs a body reads ([[referenceInputs]]) and the outputs
  * a transaction flagged invalid makes ([[collateralCreated]]). Conway's is [[ConwayPhase2]].
  */
abstract class EraPhase2[E <: EraTag](val eraTx: AlonzoEraTx[E])(using
    u: AlonzoEraUTxO[E],
    c: EraPlutusContext[E],
    p: AlonzoEraPParams[E],
    s: StoredTxOut[E],
    sc: AlonzoEraScript[E],
    needed: ScriptsNeeded[E] =:= AlonzoScriptsNeeded[E]
):
  private given eraTx.bodyOf.Level[TxLevel.Top] = eraTx.bodyOf.top
  private given AlonzoEraTx[E] = eraTx

  /** A script of a block located among its transactions ([[EraPhase2.Located]]). */
  type Located = EraPhase2.Located[E]

  /** The node's phase-2 observation of a transaction ([[EraPhase2.Observation]]). */
  type Observation = EraPhase2.Observation[E]

  /** The parameters of the ledger state `ls` as the node records them, which an observation holds.
    */
  def storedParams(ls: LedgerState[E]): ProtocolParams

  /** A redeemer's key, its tag and its index, as the node's flat [[Redeemer]] names it. */
  protected def pointer(key: PlutusPurpose[AsIx, E]): (Int, BigInt)

  /** The reference inputs of the body `body`, whose outputs a transaction reads. */
  protected def referenceInputs(body: TxBody[TxLevel.Top, E]): SortedSet[TxIn]

  /** The inputs of the outputs the transaction of id `id` and body `body`, whose outputs are
    * `outputs` many, makes when it is flagged invalid.
    */
  protected def collateralCreated(
      id: Bytes,
      outputs: Int,
      body: TxBody[TxLevel.Top, E]
  ): Vector[TxIn]

  /** The node's phase-2 counters ([[PlutusStats]]) of the block of transactions `txs` the rules
    * admitted, telling `told` of BBODY's events, in their order:
    *   - a transaction's scripts are told by its UTXOS, those that passed, then, for one flagged
    *     invalid, those that failed (`expectScriptsToPass` and `babbageEvalScriptsTxInvalid`,
    *     `Babbage/Rules/Utxos.hs:130-155` and `:192-222`, cardano-ledger f649f975), and one flagged
    *     valid changes the UTxO state after them ([[ScriptsTold.Applied]]): so the scripts told
    *     since the last transaction ended are the next one's, which ends at its failed scripts or
    *     at its change of the state;
    *   - `succeeded` counts the transactions flagged valid whose scripts passed and `failed` those
    *     flagged invalid whose scripts failed (in an admitted block, every one flagged invalid), as
    *     the flat rules count a verdict equal to the flag; `scripts` every script of either;
    *   - `integrityChecked` the transactions whose body declares a script integrity hash, which
    *     UTXOW recomputed and, the block admitted, found equal; one whose scripts ran declares one,
    *     since its redeemers are part of the hash it is checked against.
    */
  def counted(txs: Vector[Tx[TxLevel.Top, E]], told: Chain[ScriptsTold]): PlutusStats =
    val integrity = txs.count(tx =>
      eraTx.bodyOf.scriptIntegrityHash[TxLevel.Top](eraTx.body[TxLevel.Top](tx)).isDefined
    )
    ScriptsTold.counted(told, integrity.toLong)

  /** The transaction of the block of transactions `txs` one of whose scripts `is` holds of, with
    * its scripts as UTXOS collects them in the ledger state `ls` the rules judge it in, with the
    * parameters `pp` and the clock `slotToPOSIXTime` (`collectPlutusScriptsWithContext`,
    * `Alonzo/Plutus/Evaluate.hs:83-118`, cardano-ledger f649f975, one purpose at a time, so that
    * each comes with its purpose), in the order it runs them (`merge` puts each in front,
    * `:168-182`). A script with its context is that of one transaction and one purpose: it is equal
    * to one script alone of the block collected against `ls`, since a transaction of the block
    * applied before it spent its inputs and a later one's context names another transaction. None
    * where `is` holds of no script.
    */
  def locate(
      txs: Vector[Tx[TxLevel.Top, E]],
      ls: LedgerState[E],
      pp: PParams[E],
      slotToPOSIXTime: BigInt => Either[TranslationError, BigInt]
  )(is: PlutusWithContext => Boolean): Option[Located] =
    val protVer = p.ppProtocolVersionL.get(pp)
    val costModels = PParams.lensHKD[E].andThen(p.hkdCostModelsL[Identity]).get(pp)
    val stored = ls.utxo.utxo.utxo
    def outputs(ins: Iterable[TxIn]): Map[TxIn, FlatTxOut] = ShelleyUtxo.restrictKeys(stored, ins)
    txs.iterator
      .flatMap { tx =>
        val body = eraTx.body[TxLevel.Top](tx)
        val redeemers = eraTx.witsOf.rdmrsTxWits(eraTx.wits[TxLevel.Top](tx)).entries
        outputs(eraTx.bodyOf.allInputs(body)).toVector
          .traverse((in, out) => s.fromStored(out).toOption.map(in -> _))
          .map { outs =>
            val utxo = UTxO[E](outs.toMap)
            val used = AlonzoPlutusEvaluate
              .resolveNeededPlutusScriptsWithPurpose(
                protVer,
                u.getScriptsProvided[TxLevel.Top](utxo, tx)(using u.txOf.bodyOf.top),
                needed(u.getScriptsNeeded[TxLevel.Top](utxo, body)(using u.txOf.bodyOf.top)),
                Map.empty
              )
              ._2
            val lti = LedgerTxInfo[TxLevel.Top, E](
              protVer,
              slotToPOSIXTime,
              utxo,
              tx,
              used,
              LedgerLevelTxInfo.LedgerTopTxInfo(Map.empty)
            )
            val result = c.mkTxInfoResult(lti)
            val scripts = used.reverse.toVector.flatMap { one =>
              val key = sc.hoistPlutusPurpose[AsIxItem, AsIx](
                [ix, it] => (a: AsIxItem[ix, it]) => AsIxItem.toAsIx(a)
              )(one._1)
              (
                redeemers.get(key),
                AlonzoPlutusEvaluate
                  .scriptsWithContextFromLedgerTxInfoWithResult(
                    lti.copy[TxLevel.Top, E](ltiScriptsUsed = List(one)),
                    result,
                    costModels
                  )
                  .toOption
                  .flatMap(_.headOption)
              ).mapN { case ((data, exUnits), pwc) =>
                val (tag, ix) = pointer(key)
                Redeemer(tag, ix, data.originalBytes, exUnits) -> pwc
              }
            }
            EraPhase2.Located[E](
              tx,
              eraTx.bodyOf.id[TxLevel.Top](body),
              scripts,
              outputs(eraTx.bodyOf.inputs[TxLevel.Top](body)),
              outputs(referenceInputs(body))
            )
          }
      }
      .find(_.scripts.exists((_, pwc) => is(pwc)))

  /** The script `cause` the evaluator gave no verdict for, named as the flat rules name it
    * ([[LedgerFailure.Unavailable]]: the transaction's id and its redeemer, removed flat rules'
    * check of the phase-2 verdict), among the block's transactions `txs`, from the ledger state
    * `ls` the rules judged it in ([[locate]]): the script at `place` among its transaction's, as
    * UTXOS runs them (`evalPlutusScripts`, `Alonzo/Plutus/Evaluate.hs:188-207`, cardano-ledger
    * f649f975), which two scripts of one transaction with equal contexts are told apart by (a
    * Plutus V1 or V2 context names a certificate by its form, so two certificates of the same form
    * have one). None where the script there is not it, which the script the rules ran never is.
    */
  def named(
      txs: Vector[Tx[TxLevel.Top, E]],
      ls: LedgerState[E],
      pp: PParams[E],
      slotToPOSIXTime: BigInt => Either[TranslationError, BigInt],
      cause: ScriptVerdictUnavailable,
      place: Int
  ): Option[LedgerFailure.Unavailable] =
    locate(txs, ls, pp, slotToPOSIXTime)(_ == cause.plutus).flatMap(located =>
      located.scripts.lift(place).collect {
        case (redeemer, pwc) if pwc == cause.plutus =>
          LedgerFailure.Unavailable(located.txId, ScriptLocation.Phase2(redeemer), cause.reason)
      }
    )

  /** The node's phase-2 observation of the transaction `tx` of a block at `slot`, in the ledger
    * state `ls` the rules judge it in, with the `clock` it holds, whose scripts came to `outcome`:
    * with the parameters as the node records them and the outputs its inputs and reference inputs
    * spend and read, from the ledger state's UTxO set.
    */
  def observation(
      tx: Tx[TxLevel.Top, E],
      ls: LedgerState[E],
      slot: BigInt,
      clock: Option[PosixClock],
      outcome: Either[NonEmptyList[CollectError[E]], Phase2.Outcome]
  ): Observation =
    val body = eraTx.body[TxLevel.Top](tx)
    val stored = ls.utxo.utxo.utxo
    EraPhase2.Observation[E](
      tx,
      storedParams(ls),
      slot,
      ShelleyUtxo.restrictKeys(stored, eraTx.bodyOf.inputs[TxLevel.Top](body)),
      ShelleyUtxo.restrictKeys(stored, referenceInputs(body)),
      clock,
      outcome
    )

  /** What the node's phase-2 observation of a transaction holds of its scripts' evaluations
    * (`Phase2.Outcome`, as `Phase2.run` makes it): those run, in order, their failures, or the one
    * the evaluator gave no verdict for after them.
    */
  def outcome(
      evaluations: Vector[Phase2.Evaluation],
      unavailable: Option[(Redeemer, EvalFailure.Unsupported)]
  ): Phase2.Outcome =
    val report = Phase2.Report(evaluations)
    unavailable match
      case Some((redeemer, reason)) => Phase2.Outcome.Unavailable(report, redeemer, reason)
      case None =>
        NonEmptyVector
          .fromVector(evaluations.collect {
            case Phase2.Evaluation(r, request, EvalResult.Failure(reason, _, _)) =>
              Phase2.Failure(r, request, reason)
          })
          .fold[Phase2.Outcome](Phase2.Outcome.Passed(report))(Phase2.Outcome.Failed(report, _))

  /** The id of `tx`, its body's hash. */
  def txId(tx: Tx[TxLevel.Top, E]): Bytes =
    eraTx.bodyOf.id[TxLevel.Top](eraTx.body[TxLevel.Top](tx))

  /** The place of each transaction of `txs` among them by its id, the first where two share one,
    * which a block whose rules defer the second's scripts never has: its inputs were spent.
    */
  def places(txs: Vector[Tx[TxLevel.Top, E]]): Map[Bytes, Int] =
    txs.zipWithIndex.foldLeft(Map.empty[Bytes, Int]) { case (places, (tx, index)) =>
      val id = txId(tx)
      if places.contains(id) then places else places.updated(id, index)
    }

  /** Whether `tx` 's witnesses hold a redeemer: a transaction whose scripts a block's preparation
    * can defer.
    */
  def redeeming(tx: Tx[TxLevel.Top, E]): Boolean =
    eraTx.witsOf.rdmrsTxWits(eraTx.wits[TxLevel.Top](tx)).entries.nonEmpty

  /** What `tx` does to the UTxO set, as the dependency graph of a prepared block reads it
    * (`TxDependencies.Footprint`, the flat transaction's `Footprint.of`): its inputs, reference
    * inputs and collateral inputs read; flagged valid, its inputs consumed and its outputs created,
    * flagged invalid its collateral consumed and what it makes then created
    * ([[collateralCreated]]).
    */
  def footprint(tx: Tx[TxLevel.Top, E]): TxDependencies.Footprint =
    val body = eraTx.body[TxLevel.Top](tx)
    val id = eraTx.bodyOf.id[TxLevel.Top](body)
    val (inputs, collateral) =
      (eraTx.bodyOf.inputs[TxLevel.Top](body), eraTx.bodyOf.collateralInputs(body))
    val outputs = eraTx.bodyOf.outputs[TxLevel.Top](body)
    val reads = inputs ++ referenceInputs(body) ++ collateral
    eraTx.isValid(tx) match
      case IsPhase2Valid.Phase2Valid =>
        TxDependencies.Footprint(reads, inputs, TxIn.txouts(id, outputs).map(_._1))
      case IsPhase2Valid.Phase2Invalid =>
        TxDependencies.Footprint(reads, collateral, collateralCreated(id, outputs.size, body))

object EraPhase2:
  /** A script of a block, located among its transactions ([[EraPhase2.locate]]): its transaction,
    * the transaction's id, and every script UTXOS runs of it, in the order it runs them, each with
    * its redeemer as the flat rules name it and its request to the evaluator, and the outputs its
    * inputs and reference inputs spend and read as the node records them, which the flat rules
    * observe a transaction's scripts with (`Phase2.Observation`).
    */
  final case class Located[E <: EraTag](
      tx: Tx[TxLevel.Top, E],
      txId: Bytes,
      scripts: Vector[(Redeemer, PlutusWithContext)],
      spent: Map[TxIn, FlatTxOut],
      references: Map[TxIn, FlatTxOut]
  )

  /** The node's phase-2 observation of a transaction of an era's block (`--plutus-cases`), Scarab's
    * own, made from the era's transaction and state, as Dijkstra's is ([[DijkstraPhase2]]): the
    * transaction `tx`, the parameters `params` as the node records them, the block's `slot`, the
    * outputs its inputs and reference inputs spend and read (`spent`, `references`) as the node
    * records them, the `clock` the node evaluates its scripts with, and what its scripts came to
    * (`outcome`, as `Phase2.run` makes it), or the failures UTXOS records where it could not
    * collect them with their contexts: the era's own collection's
    * (`collectPlutusScriptsWithContext`,
    * `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/Evaluate.hs:83-118`, cardano-ledger
    * f649f975), which Conway's UTXOS, for one, records as `CollectErrors`
    * (`conwayEvalScriptsTxValid`,
    * `eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Utxos.hs:237-241`, through
    * `expectScriptsToPass`, `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxos.hs:139-143`).
    */
  final case class Observation[E <: EraTag](
      tx: Tx[TxLevel.Top, E],
      params: ProtocolParams,
      slot: BigInt,
      spent: Map[TxIn, FlatTxOut],
      references: Map[TxIn, FlatTxOut],
      clock: Option[PosixClock],
      outcome: Either[NonEmptyList[CollectError[E]], Phase2.Outcome]
  )

/** The node's phase-2 observations of a block Conway's era rules apply ([[ConwayBlockRun]]), on
  * Conway's classes ([[EraPhase2]]), with the case files' flat names of its collection's failures
  * ([[storedErrors]]).
  */
object ConwayPhase2 extends EraPhase2[Conway](EraTx.conway):
  def storedParams(ls: LedgerState[Conway]): ProtocolParams = ls.utxo.gov.curPParams

  protected def pointer(key: PlutusPurpose[AsIx, Conway]): (Int, BigInt) = (key.tag, key.ix.value)

  protected def referenceInputs(body: TxBody[TxLevel.Top, Conway]): SortedSet[TxIn] =
    EraTxBody.conway.referenceInputs[TxLevel.Top](body)(using EraTxBody.conway.top)

  // `mkCollateralTxIn`
  protected def collateralCreated(
      id: Bytes,
      outputs: Int,
      body: TxBody[TxLevel.Top, Conway]
  ): Vector[TxIn] =
    TxIn.collOuts(id, outputs, EraTxBody.conway.collateralReturn(body)).toVector.map(_._1)

  private def legacyCert(cert: ConwayTxCert): String =
    def delegatee(to: Delegatee) = to match
      case Delegatee.DelegStake(pool)           => (Some(pool.bytes), None)
      case Delegatee.DelegVote(drep)            => (None, Some(Convert.drepBack(drep)))
      case Delegatee.DelegStakeVote(pool, drep) => (Some(pool.bytes), Some(Convert.drepBack(drep)))
    cert match
      case ConwayTxCert.ConwayTxCertDeleg(ConwayDelegCert.ConwayRegCert(c, deposit)) =>
        s"Register(${Convert.back(c)},${deposit.map(_.value)})"
      case ConwayTxCert.ConwayTxCertDeleg(ConwayDelegCert.ConwayUnRegCert(c, refund)) =>
        s"Unregister(${Convert.back(c)},${refund.map(_.value)})"
      case ConwayTxCert.ConwayTxCertDeleg(ConwayDelegCert.ConwayDelegCert(c, to)) =>
        val (pool, drep) = delegatee(to)
        s"Delegate(${Convert.back(c)},$pool,$drep,None)"
      case ConwayTxCert.ConwayTxCertDeleg(ConwayDelegCert.ConwayRegDelegCert(c, to, deposit)) =>
        val (pool, drep) = delegatee(to)
        s"Delegate(${Convert.back(c)},$pool,$drep,${Some(deposit.value)})"
      case ConwayTxCert.ConwayTxCertPool(PoolCert.RegPool(params)) =>
        s"RegisterPool(${Convert.poolParamsBack(params)})"
      case ConwayTxCert.ConwayTxCertPool(PoolCert.RetirePool(pool, epoch)) =>
        s"RetirePool(${pool.bytes},${epoch.toBigInt})"
      case ConwayTxCert.ConwayTxCertGov(ConwayGovCert.ConwayRegDRep(c, deposit, anchor)) =>
        s"RegisterDRep(${Convert.back(c)},${deposit.value},$anchor)"
      case ConwayTxCert.ConwayTxCertGov(ConwayGovCert.ConwayUnRegDRep(c, refund)) =>
        s"UnregisterDRep(${Convert.back(c)},${refund.value})"
      case ConwayTxCert.ConwayTxCertGov(ConwayGovCert.ConwayUpdateDRep(c, anchor)) =>
        s"UpdateDRep(${Convert.back(c)},$anchor)"
      case ConwayTxCert.ConwayTxCertGov(ConwayGovCert.ConwayAuthCommitteeHotKey(cold, hot)) =>
        s"CommitteeAuthorize(${Convert.back(cold)},${Convert.back(hot)})"
      case ConwayTxCert.ConwayTxCertGov(ConwayGovCert.ConwayResignCommitteeColdKey(cold, anchor)) =>
        s"CommitteeResign(${Convert.back(cold)},$anchor)"

  /** The legacy purpose string of a missing redeemer's purpose, which the case files name it in
    * ([[storedErrors]]): the needed purpose whose item it is, with its index, its spent output read
    * from `utxo`.
    */
  private def storedPurposes(
      scriptsNeeded: AlonzoScriptsNeeded[Conway],
      utxo: UTxO[Conway]
  ): ConwayPlutusPurpose[AsItem] => Option[String] =
    val toAsItem = ConwayPlutusPurpose.hoistPlutusPurpose[AsIxItem, AsItem](
      [ix, it] => (a: AsIxItem[ix, it]) => AsIxItem.toAsItem(a)
    )
    val byItem = scriptsNeeded.unAlonzoScriptsNeeded.map((sp, _) => toAsItem(sp) -> sp).toMap
    p =>
      byItem.get(p).flatMap { sp =>
        def index(
            ix: xyz.kd5ujc.scarab.ledger.Unsigned[xyz.kd5ujc.scarab.ledger.Unsigned.Width.W32]
        ) =
          Option.when(ix.value.isValidInt)(ix.value.toInt)
        sp match
          case ConwayPlutusPurpose.ConwaySpending(AsIxItem(ix, in)) =>
            (index(ix), utxo.unUTxO.get(in))
              .mapN((i, out) => s"Spending($i,$in,${ConwayTxOut.toStored(out)})")
          case ConwayPlutusPurpose.ConwayMinting(AsIxItem(ix, policy)) =>
            index(ix).map(i => s"Minting($i,$policy)")
          case ConwayPlutusPurpose.ConwayCertifying(AsIxItem(ix, cert)) =>
            index(ix).map(i => s"Certifying($i,${legacyCert(cert)})")
          case ConwayPlutusPurpose.ConwayWithdrawing(AsIxItem(ix, account)) =>
            index(ix).map(i => s"Rewarding($i,${Convert.rewardAccountBack(account)})")
          case ConwayPlutusPurpose.ConwayVoting(AsIxItem(ix, voter)) =>
            index(ix).map(i => s"Voting($i,$voter)")
          case ConwayPlutusPurpose.ConwayProposing(AsIxItem(ix, proposal)) =>
            index(ix).map(i => s"Proposing($i,${proposal.read})")
      }

  /** The failures `errors` of the collection of the observed transaction's scripts
    * ([[Observation]]) rendered in the node's legacy case-file text (`--plutus-cases`). A purpose
    * not among `scriptsNeeded` and an impossible context (`ImpossibleContextError`) are left as
    * they are (`Left`).
    */
  def storedErrors(
      observation: Observation,
      errors: NonEmptyList[CollectError[Conway]]
  ): NonEmptyList[Either[CollectError[Conway], String]] =
    val t = EraTx.conway
    val u = summon[AlonzoEraUTxO[Conway]]
    given t.bodyOf.Level[TxLevel.Top] = t.bodyOf.top
    val utxo = UTxO[Conway](
      (observation.spent ++ observation.references).flatMap((in, out) =>
        StoredTxOut.conway.fromStored(out).toOption.map(in -> _)
      )
    )
    val purpose = storedPurposes(
      u.getScriptsNeeded[TxLevel.Top](utxo, t.body[TxLevel.Top](observation.tx))(using
        u.txOf.bodyOf.top
      ),
      utxo
    )
    def context(error: ConwayContextError[Conway]): Option[String] = error match
      case ConwayContextError.BabbageContextError(babbage) =>
        babbage match
          case BabbageContextError.AlonzoContextError(alonzo) =>
            alonzo match
              case AlonzoContextError.TranslationLogicMissingInput(in) =>
                Some(TranslationError.UnresolvedInput(in).message)
              case AlonzoContextError.TimeTranslationPastHorizon(cause) => Some(cause.message)
              case AlonzoContextError.CertificateNotSupported(cert) =>
                Some(s"certificate ${legacyCert(cert)} in this language's script context")
              case AlonzoContextError.PlutusPurposeNotSupported(p) =>
                purpose(p).map(s => s"purpose $s in this language's script context")
              case AlonzoContextError.Undecodable(site, _) =>
                Some(TranslationError.Undecodable(site).message)
              case AlonzoContextError.ImpossibleContextError(_) => None
          case BabbageContextError.ByronTxOutInContext(source) =>
            Some(TranslationError.ByronTxOutInContext(source).message)
          case BabbageContextError.RedeemerPointerPointsToNothing(ptr) =>
            Some(TranslationError.RedeemerPointerPointsToNothing(ptr.tag, ptr.ix.value).message)
          case BabbageContextError.InlineDatumsNotSupported(source) =>
            Some(TranslationError.InlineDatumsNotSupported(source).message)
          case BabbageContextError.ReferenceScriptsNotSupported(source) =>
            Some(TranslationError.ReferenceScriptsNotSupported(source).message)
          case BabbageContextError.ReferenceInputsNotSupported(ins) =>
            Some(TranslationError.ReferenceInputsNotSupported(ins).message)
      case ConwayContextError.CertificateNotSupported(cert) =>
        Some(s"certificate ${legacyCert(cert)} in this language's script context")
      case ConwayContextError.PlutusPurposeNotSupported(p) =>
        purpose(p).map(s => s"purpose $s in this language's script context")
      case ConwayContextError.CurrentTreasuryFieldNotSupported(coin) =>
        Some(TranslationError.CurrentTreasuryFieldNotSupported(coin.value).message)
      case ConwayContextError.VotingProceduresFieldNotSupported(votes) =>
        Some(
          TranslationError
            .VotingProceduresFieldNotSupported(
              votes.unVotingProcedures.toVector.map((voter, on) => voter -> on.toVector)
            )
            .message
        )
      case ConwayContextError.ProposalProceduresFieldNotSupported(proposals) =>
        Some(
          TranslationError
            .ProposalProceduresFieldNotSupported(proposals.toVector.map(_.read))
            .message
        )
      case ConwayContextError.TreasuryDonationFieldNotSupported(coin) =>
        Some(TranslationError.TreasuryDonationFieldNotSupported(coin.value).message)
      case ConwayContextError.ReferenceInputsNotDisjointFromInputs(common) =>
        Some(TranslationError.ReferenceInputsNotDisjointFromInputs(common).message)
    errors.map { error =>
      val rendered = error match
        case CollectError.NoRedeemer(p)          => purpose(p).map(s => s"no redeemer for $s")
        case CollectError.NoWitness(hash)        => Some(s"script ${hash.hex} is missing")
        case CollectError.NoCostModel(language)  => Some(s"no cost model for $language")
        case CollectError.BadTranslation(failed) => context(failed)
      rendered.toRight(error)
    }
