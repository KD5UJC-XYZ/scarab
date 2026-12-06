// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.Id
import cats.mtl.Raise
import cats.syntax.all.*
import scala.annotation.unused
import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{
  Horizon,
  LedgerDefect,
  LedgerFailure,
  PosixClock,
  ProtocolParams,
  SystemStart,
  TranslationError,
  TxIn,
  Verdicts
}
import xyz.kd5ujc.scarab.ledger.era.{
  AsIx,
  Block,
  ContextsAhead,
  EraBlockHeader,
  EraTx,
  EraTxBody,
  PlutusPurpose,
  PraosEraBlockHeader,
  ShelleyGovState,
  ShelleyGovStateReadError,
  ShelleyGovStateRecord,
  TPraosEraBlockHeader,
  TxBody,
  TxLevel,
  Phase2Deferral,
  ScriptVerdictUnavailable
}
import xyz.kd5ujc.scarab.ledger.rules.{Globals, RuleT}
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Babbage, EraTag, LedgerState, UTxOState}
import xyz.kd5ujc.scarab.plutus.{ScriptDecoder, ScriptEvaluator}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

// The block run of Alonzo and of Babbage ([[EraBlockRun]], the default of `class ApplyBlock h era`,
// `Shelley/API/Validation.hs:89-143`, cardano-ledger f649f975), with the phase-2 observations of
// their blocks ([[EraPhase2]]): each era's BBODY, Alonzo's (`Alonzo/Rules/Bbody.hs:169-214`, which
// Babbage's is), the header's class its `ApplyBlock` asks for, and the governance state held of
// the node's record through `ShelleyGovStateRecord`, read once a block and written back once.
// The node applies Alonzo and Babbage blocks with them (`MirrorRules`, #85).

/** What ends a run of Alonzo's or Babbage's rules on a block without a verdict: the defects the
  * rules raise, each typed as its rule raises it, the governance state the node's record cannot
  * give in the era's types among them ([[ShelleyGovStateRecord]]).
  */
enum AlonzoRuleDefect:
  case Unavailable(cause: ScriptVerdictUnavailable)

  /** A script of the block's the evaluator gave no verdict for, named as the flat rules name it, by
    * its transaction and its redeemer ([[EraPhase2.named]]).
    */
  case ScriptUnavailable(failure: LedgerFailure.Unavailable)
  case UtxoState(cause: UtxoStateDefect)
  case Ledger(cause: LedgerDefect)
  case GovStateRead(cause: ShelleyGovStateReadError)

/** What of an Alonzo or Babbage BBODY event the node's phase-2 counters read ([[ScriptsTold]]):
  * UTXOS's scripts that passed and those that failed (`Alonzo/Rules/Utxos.hs:189-245`,
  * cardano-ledger f649f975), and UTXO's change of the deposits, which it tells for every
  * transaction flagged valid after its scripts and PPUP (`updateUTxOState`,
  * `Alonzo/Rules/Utxo.hs:751-784` and `Babbage/Rules/Utxo.hs:449-486`). PPUP's events and DELEGS's
  * are not read.
  */
private object AlonzoScriptsTold:
  def ofUtxos[E <: EraTag](event: AlonzoUtxosEvent[E]): Option[ScriptsTold] = event match
    case AlonzoUtxosEvent.SuccessfulPlutusScriptsEvent(ps) => Some(ScriptsTold.Passed(ps.size))
    case AlonzoUtxosEvent.FailedPlutusScriptsEvent(ps)     => Some(ScriptsTold.Failed(ps.size))
    case AlonzoUtxosEvent.AlonzoPpupToUtxosEvent(_)        => None

  def alonzo(event: BbodyEvent[Alonzo]): Option[ScriptsTold] = event match
    case AlonzoBbodyEvent.ShelleyInAlonzoEvent(
          ShelleyBbodyEvent.LedgersEvent(ShelleyLedgersEvent.LedgerEvent(ledger))
        ) =>
      ledger match
        case ShelleyLedgerEvent.UtxowEvent(utxow) =>
          // UTXOW's event matched apart: a pattern nested in LEDGER's leaves the family of the
          // earlier eras' cases unreduced (`UtxowEvent`)
          utxow match
            case AlonzoUtxowEvent.WrappedShelleyEraEvent(ShelleyUtxowEvent.UtxoEvent(utxo)) =>
              utxo match
                case AlonzoUtxoEvent.UtxosEvent(utxos)   => ofUtxos[Alonzo](utxos)
                case AlonzoUtxoEvent.TotalDeposits(_, _) => Some(ScriptsTold.Applied)
                case AlonzoUtxoEvent.TxUTxODiff(_, _)    => None
        case ShelleyLedgerEvent.DelegsEvent(_) => None

  def babbage(event: BbodyEvent[Babbage]): Option[ScriptsTold] = event match
    case AlonzoBbodyEvent.ShelleyInAlonzoEvent(
          ShelleyBbodyEvent.LedgersEvent(ShelleyLedgersEvent.LedgerEvent(ledger))
        ) =>
      ledger match
        case ShelleyLedgerEvent.UtxowEvent(utxow) =>
          // UTXOW's event matched apart: a pattern nested in LEDGER's leaves the family of the
          // earlier eras' cases unreduced (`UtxowEvent`)
          utxow match
            case AlonzoUtxowEvent.WrappedShelleyEraEvent(ShelleyUtxowEvent.UtxoEvent(utxo)) =>
              utxo match
                case AlonzoUtxoEvent.UtxosEvent(utxos)   => ofUtxos[Babbage](utxos)
                case AlonzoUtxoEvent.TotalDeposits(_, _) => Some(ScriptsTold.Applied)
                case AlonzoUtxoEvent.TxUTxODiff(_, _)    => None
        case ShelleyLedgerEvent.DelegsEvent(_) => None

/** The node's phase-2 observations of a block Alonzo's era rules apply ([[AlonzoBlockRun]]), on
  * Alonzo's classes ([[EraPhase2]]): the parameters as the node records them, the flat form of a
  * redeemer's key, and neither reference inputs nor a collateral return, which Alonzo's body has
  * neither of (`allInputsTxBodyF` is the spent and collateral inputs, `Alonzo/TxBody.hs`,
  * cardano-ledger f649f975; an invalid transaction makes no output,
  * `Alonzo/Rules/Utxo.hs:751-784`).
  */
object AlonzoPhase2 extends EraPhase2[Alonzo](EraTx.alonzo):
  def storedParams(ls: LedgerState[Alonzo]): ProtocolParams = ls.utxo.gov.curPParams

  protected def pointer(key: PlutusPurpose[AsIx, Alonzo]): (Int, BigInt) = (key.tag, key.ix.value)

  protected def referenceInputs(@unused body: TxBody[TxLevel.Top, Alonzo]): SortedSet[TxIn] =
    SortedSet.empty

  protected def collateralCreated(
      @unused id: Bytes,
      @unused outputs: Int,
      @unused body: TxBody[TxLevel.Top, Alonzo]
  ): Vector[TxIn] = Vector.empty

/** The node's phase-2 observations of a block Babbage's era rules apply ([[BabbageBlockRun]]), on
  * Babbage's classes ([[EraPhase2]]), with the body's reference inputs and its collateral return,
  * the output a transaction flagged invalid makes (`mkCollateralTxIn`,
  * `Babbage/Rules/Utxo.hs:449-486`, cardano-ledger f649f975).
  */
object BabbagePhase2 extends EraPhase2[Babbage](EraTx.babbage):
  def storedParams(ls: LedgerState[Babbage]): ProtocolParams = ls.utxo.gov.curPParams

  protected def pointer(key: PlutusPurpose[AsIx, Babbage]): (Int, BigInt) =
    (key.tag, key.ix.value)

  protected def referenceInputs(body: TxBody[TxLevel.Top, Babbage]): SortedSet[TxIn] =
    EraTxBody.babbage.referenceInputs[TxLevel.Top](body)(using EraTxBody.babbage.top)

  protected def collateralCreated(
      id: Bytes,
      outputs: Int,
      body: TxBody[TxLevel.Top, Babbage]
  ): Vector[TxIn] =
    TxIn.collOuts(id, outputs, EraTxBody.babbage.collateralReturn(body)).toVector.map(_._1)

/** The block run of an era whose governance state is Shelley's, held of the node's record as the
  * era reads it ([[ShelleyGovStateRecord]]): read once a block, where PPUP first reads it, and
  * written back once over the record it was read from, whose other eras' fields it keeps; its
  * defects [[AlonzoRuleDefect]]. Its scripts' slots are translated to time through the clock its
  * LEDGERS annotates its transactions through ([[clockOf]]), from the system start and epoch
  * information the run's rules read, whatever translation its caller gives: the observations and
  * the naming of a script with no verdict collect a transaction's scripts again, and so must
  * collect them as UTXOS did.
  */
abstract class ShelleyGovBlockRun[E <: EraTag](observations: EraPhase2[E])(using
    bb: xyz.kd5ujc.scarab.ledger.era.EraBlockBody[E],
    p: xyz.kd5ujc.scarab.ledger.era.AlonzoEraPParams[E],
    stored: xyz.kd5ujc.scarab.ledger.era.StoredTxOut[E]
) extends EraBlockRun[E](observations):
  type RuleDefect = AlonzoRuleDefect
  type Held = ShelleyGovState[E]

  /** The clock the era's LEDGERS annotates the transactions of a block at `slot` through, from the
    * system start and epoch information of UTXO's context; the node's speculation of a block's
    * scripts collects them through it too (`ScriptsAheadEras`).
    */
  def clockOf(slot: BigInt, systemStart: SystemStart, epochInfo: Horizon): PosixClock

  protected def utxoStateDefect(cause: UtxoStateDefect): AlonzoRuleDefect =
    AlonzoRuleDefect.UtxoState(cause)
  protected def ledgerDefect(cause: LedgerDefect): AlonzoRuleDefect = AlonzoRuleDefect.Ledger(cause)
  protected def unavailableDefect(cause: ScriptVerdictUnavailable): AlonzoRuleDefect =
    AlonzoRuleDefect.Unavailable(cause)
  protected def scriptUnavailableDefect(failure: LedgerFailure.Unavailable): AlonzoRuleDefect =
    AlonzoRuleDefect.ScriptUnavailable(failure)

  /** [[EraBlockRun.program]] with the scripts' slots translated through [[clockOf]] at the block's
    * slot, the caller's `slotToPOSIXTime` not read, and the observations holding that clock: the
    * era's rules annotate through it alone, so the run's own collection of a transaction's scripts
    * cannot differ from UTXOS's, nor what an observation says its scripts ran with.
    */
  override def program[H](
      globals: Globals,
      env: BbodyEnv[E],
      block: Block[H, E],
      systemStart: SystemStart,
      epochInfo: Horizon,
      state: ShelleyBbodyState[E],
      evaluator: ScriptEvaluator[Id],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id],
      @unused slotToPOSIXTime: BigInt => Either[TranslationError, BigInt],
      observing: Option[Observing],
      ahead: ContextsAhead[E]
  )(using h: EraBlockHeader[H, E], pv: Header[H]): Body =
    val clock = clockOf(h.slotNoBlockHeader(block).toBigInt, systemStart, epochInfo)
    super.program[H](
      globals,
      env,
      block,
      systemStart,
      epochInfo,
      state,
      evaluator,
      verdicts,
      decoder,
      clock.posix,
      observing.map(_.copy(clock = Some(clock))),
      ahead
    )

/** Alonzo's rules on a block, run as the node would apply the block ([[EraBlockRun]], `instance
  * (EraBlockHeader h AlonzoEra, TPraosEraBlockHeader h AlonzoEra) => ApplyBlock h AlonzoEra`,
  * `eras/alonzo/impl/src/Cardano/Ledger/Alonzo.hs:122`, cardano-ledger 9df9f98c; `:119` at
  * f649f975, `EraBlockHeader` alone): Alonzo's BBODY ([[AlonzoEraBbody.alonzoBbody]]), its LEDGERS
  * annotating through the epoch information extended linearly from the block's slot
  * (`Alonzo/Rules/Ledgers.hs:129`, cardano-ledger f649f975), which the run's scripts' slots are
  * translated through too ([[clockOf]]). The node applies Alonzo blocks with it (#85).
  */
object AlonzoBlockRun extends ShelleyGovBlockRun[Alonzo](AlonzoPhase2):
  type Header[H] = TPraosEraBlockHeader[H, Alonzo]

  import RuleT.given

  protected def eraBbody[H](
      env: BbodyEnv[Alonzo],
      block: Block[H, Alonzo],
      context: UtxoContext[Alonzo],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id],
      @unused slotToPOSIXTime: BigInt => Either[TranslationError, BigInt],
      ahead: ContextsAhead[Alonzo]
  )(using
      h: EraBlockHeader[H, Alonzo],
      header: TPraosEraBlockHeader[H, Alonzo],
      evaluator: ScriptEvaluator[F],
      unavailable: Raise[F, ScriptVerdictUnavailable],
      deferral: Phase2Deferral[F, Alonzo]
  ): F[Unit] =
    AlonzoEraBbody.alonzoBbody[F, H](env, block, context, verdicts, decoder, ahead)

  /** `unsafeLinearExtendEpochInfo slot ei` (`Alonzo/Rules/Ledgers.hs:129`, cardano-ledger
    * f649f975), as [[AlonzoLedgers.alonzoLedgersTransition]] annotates through it.
    */
  def clockOf(slot: BigInt, systemStart: SystemStart, epochInfo: Horizon): PosixClock =
    PosixClock.Extended(slot, PosixClock.Forecast(systemStart, epochInfo))

  protected def readHeld(
      ls: LedgerState[Alonzo]
  ): Either[AlonzoRuleDefect, ShelleyGovState[Alonzo]] =
    ShelleyGovStateRecord.fromStored[Alonzo](ls.utxo.gov).leftMap(AlonzoRuleDefect.GovStateRead(_))

  // written back over the record it was read from, the ledger state's, which no rule of the run
  // changes but through what it holds
  protected def writeHeld(
      gov: ShelleyGovState[Alonzo],
      globals: Globals
  )(bbody: ShelleyBbodyState[Alonzo]): ShelleyBbodyState[Alonzo] =
    ShelleyBbodyState
      .ls[Alonzo]
      .andThen(LedgerState.utxo[Alonzo])
      .andThen(UTxOState.gov[Alonzo])
      .modify(base => ShelleyGovStateRecord.toStored[Alonzo](gov, base, globals.quorum))(bbody)

  protected def told(event: BbodyEvent[Alonzo]): Option[ScriptsTold] =
    AlonzoScriptsTold.alonzo(event)

  protected def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[Alonzo] =
    AlonzoUtxo.injectShelleyFailure(build)

/** Babbage's rules on a block, run as the node would apply the block ([[EraBlockRun]], `instance
  * (EraBlockHeader h BabbageEra, PraosEraBlockHeader h BabbageEra) => ApplyBlock h BabbageEra`,
  * `eras/babbage/impl/src/Cardano/Ledger/Babbage.hs:73`, cardano-ledger 9df9f98c; the same line at
  * f649f975, `EraBlockHeader` alone): Babbage's BBODY, which is Alonzo's
  * ([[AlonzoEraBbody.babbageBbody]]), its LEDGERS annotating through the epoch information as it is
  * (`Babbage/Rules/Ledgers.hs:133`, cardano-ledger f649f975). The node applies Babbage blocks with
  * it (#85).
  */
object BabbageBlockRun extends ShelleyGovBlockRun[Babbage](BabbagePhase2):
  type Header[H] = PraosEraBlockHeader[H, Babbage]

  import RuleT.given

  protected def eraBbody[H](
      env: BbodyEnv[Babbage],
      block: Block[H, Babbage],
      context: UtxoContext[Babbage],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id],
      @unused slotToPOSIXTime: BigInt => Either[TranslationError, BigInt],
      ahead: ContextsAhead[Babbage]
  )(using
      h: EraBlockHeader[H, Babbage],
      header: PraosEraBlockHeader[H, Babbage],
      evaluator: ScriptEvaluator[F],
      unavailable: Raise[F, ScriptVerdictUnavailable],
      deferral: Phase2Deferral[F, Babbage]
  ): F[Unit] =
    AlonzoEraBbody.babbageBbody[F, H](env, block, context, verdicts, decoder, ahead)

  /** `mkStAnnTx ei sysStart` (`Babbage/Rules/Ledgers.hs:133`, cardano-ledger f649f975), as
    * [[BabbageLedgers.ledgersTransition]] annotates through it.
    */
  def clockOf(
      @unused slot: BigInt,
      systemStart: SystemStart,
      epochInfo: Horizon
  ): PosixClock = PosixClock.Forecast(systemStart, epochInfo)

  protected def readHeld(
      ls: LedgerState[Babbage]
  ): Either[AlonzoRuleDefect, ShelleyGovState[Babbage]] =
    ShelleyGovStateRecord.fromStored[Babbage](ls.utxo.gov).leftMap(AlonzoRuleDefect.GovStateRead(_))

  // written back over the record it was read from, the ledger state's, which no rule of the run
  // changes but through what it holds
  protected def writeHeld(
      gov: ShelleyGovState[Babbage],
      globals: Globals
  )(bbody: ShelleyBbodyState[Babbage]): ShelleyBbodyState[Babbage] =
    ShelleyBbodyState
      .ls[Babbage]
      .andThen(LedgerState.utxo[Babbage])
      .andThen(UTxOState.gov[Babbage])
      .modify(base => ShelleyGovStateRecord.toStored[Babbage](gov, base, globals.quorum))(bbody)

  protected def told(event: BbodyEvent[Babbage]): Option[ScriptsTold] =
    AlonzoScriptsTold.babbage(event)

  protected def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[Babbage] =
    BabbageUtxo.injectShelleyFailure(build)
