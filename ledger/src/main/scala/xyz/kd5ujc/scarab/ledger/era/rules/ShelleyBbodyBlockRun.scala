// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.{Functor, Id, Monad}
import cats.data.Chain
import cats.mtl.Tell
import cats.syntax.all.*
import monocle.Lens
import xyz.kd5ujc.scarab.ledger.{
  Horizon,
  LedgerDefect,
  ProtocolParams,
  SystemStart,
  TxIn,
  TxOut as FlatTxOut,
  Verdicts
}
import xyz.kd5ujc.scarab.ledger.era.{
  Block,
  EraBlockHeader,
  LanguageViews,
  PParamsError,
  ShelleyGovState,
  ShelleyGovStateReadError,
  ShelleyGovStateRecord,
  StoredTxOut,
  TPraosEraBlockHeader,
  TxOut
}
import xyz.kd5ujc.scarab.ledger.rules.{Globals, RuleT}
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  ChainAccountState,
  EraTag,
  GovState,
  LedgerState,
  Mary,
  Shelley,
  ShelleyGovState as StoredShelleyGovState,
  UTxOState
}
import xyz.kd5ujc.scarab.plutus.ScriptDecoder
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

// The block run of the eras whose BBODY is Shelley's, Shelley, Allegra and Mary, which have no
// phase 2 ([[ShelleyBbodyBlockRun]]): the reference's `applyBlock` ([[EraApplyBlock]]) and nothing
// of the node's phase-2 observations, which the runs from Alonzo on add ([[EraBlockRun]]).

/** What ends a run of Shelley's, Allegra's or Mary's rules on a block without a verdict: the
  * defects the rules raise, each typed as its rule raises it, the governance state the node's
  * record cannot give in the era's types among them ([[ShelleyGovStateRecord]]).
  *
  * What the type holds, and what it does not: it has no case of its own for a script the evaluator
  * gave no verdict for (as [[AlonzoRuleDefect.Unavailable]] and
  * [[AlonzoRuleDefect.ScriptUnavailable]] are from Alonzo on), and the run has no evaluator,
  * deferral or observer to meet one. A defect of the rules below BBODY is carried whole
  * ([[Ledger]]), as they raise it through the shared `Raise[F, LedgerDefect]`; among those is a
  * native script the decoder could not read (`LedgerFailure.Unavailable` at
  * `ScriptLocation.Phase1`, [[ShelleyUtxow]]). The type does not exclude a
  * `LedgerFailure.Unavailable` at a phase-2 location: excluding it would narrow the capability the
  * shared rules raise through, which the runs from Alonzo on use too. Only the phase-2 namings of
  * the runs from Alonzo on ([[EraPhase2.named]], [[DijkstraPhase2]]) and the flat rules build one,
  * and no rule of these eras calls them.
  */
enum ShelleyRuleDefect:
  case UtxoState(cause: UtxoStateDefect)
  case Ledger(cause: LedgerDefect)
  case GovStateRead(cause: ShelleyGovStateReadError)

/** An era whose BBODY is Shelley's (`type instance EraRule "BBODY" ShelleyEra = BBODY ShelleyEra`,
  * `Shelley/Era.hs:191`, cardano-ledger f649f975; `= Shelley.BBODY AllegraEra`,
  * `Allegra/Era.hs:45`; `= Shelley.BBODY MaryEra`, `Mary/Era.hs:35`), whose blocks so have no phase
  * 2, and what its block run ([[ShelleyBbodyBlockRun]]) reads of it: the era's injection of the
  * failures of Shelley's UTXO predicates under each build (`InjectRuleFailure "UTXO"
  * ShelleyUtxoPredFailure era`), which the context of its transactions' rules holds
  * ([[UtxoContext]]). One instance per era, and sealed: an era from Alonzo on, whose BBODY is
  * Alonzo's, Conway's or Dijkstra's, has none.
  */
sealed trait ShelleyBbodyEra[E <: EraTag]:
  /** The era's injection of the failures of Shelley's UTXO predicates under `build`. */
  def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[E]

object ShelleyBbodyEra:
  /** Shelley's: the identity ([[ShelleyUtxo.injectShelleyFailure]]). */
  given shelley: ShelleyBbodyEra[Shelley] with
    def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[Shelley] =
      ShelleyUtxo.injectShelleyFailure(build)

  /** Allegra's: `shelleyToAllegraUtxoPredFailure` of the build
    * ([[AllegraUtxo.injectShelleyFailure]]).
    */
  given allegra: ShelleyBbodyEra[Allegra] with
    def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[Allegra] =
      AllegraUtxo.injectShelleyFailure(build)

  /** Mary's: Allegra's of the build ([[MaryUtxo.injectShelleyFailure]]). */
  given mary: ShelleyBbodyEra[Mary] with
    def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[Mary] =
      MaryUtxo.injectShelleyFailure(build)

/** The rules of an era whose BBODY is Shelley's ([[ShelleyBbodyEra]]) on a block, run as the node
  * applies the block: the reference's `applyBlock` ([[EraApplyBlock]]), `instance (EraBlockHeader h
  * ShelleyEra, TPraosEraBlockHeader h ShelleyEra) => ApplyBlock h ShelleyEra`
  * (`Shelley/API/Validation.hs:197`, cardano-ledger 9df9f98c; `:201` at f649f975, `EraBlockHeader`
  * alone), Allegra's (`Allegra.hs:51`, both pins) and Mary's (`Mary.hs:57`, both pins), the
  * header's class the 9df9f98c instances ask for, as Alonzo's run takes it ([[AlonzoBlockRun]]).
  *
  * Shelley's BBODY (`bbodyTransition`, `Shelley/Rules/Bbody.hs:207-237`, cardano-ledger f649f975)
  * has no phase 2, so neither has the run: no script evaluator, no deferral of scripts, no
  * observations of the node's and no parallel preparation, all of which only a run from Alonzo on
  * has ([[EraBlockRun]]). Its events are not kept (`ComputeLedgerEvents` off), as the node keeps
  * none of them. The governance state is held of the node's record as the era reads it
  * ([[ShelleyGovStateRecord]]), read once a block, where PPUP first reads it, and written back once
  * over the record it was read from, as Alonzo's and Babbage's runs hold theirs
  * ([[ShelleyGovBlockRun]]); the node's record of it is Shelley's (`record`). The era's BBODY is
  * [[eraBbody]].
  */
abstract class ShelleyBbodyBlockRun[E <: EraTag](using
    era: ShelleyBbodyEra[E],
    gov: ShelleyGovStateRecord[E],
    stored: StoredTxOut[E],
    record: GovState[E] =:= StoredShelleyGovState
) extends EraApplyBlock[E]:
  type RuleDefect = ShelleyRuleDefect
  type Header[H] = TPraosEraBlockHeader[H, E]
  type Held = ShelleyGovState[E]

  /** `EraRule "BBODY" era` on `block`, with `context`, `verdicts` and `decoder` for its
    * transactions, on the run's capabilities.
    */
  protected def eraBbody[H](
      env: BbodyEnv[E],
      block: Block[H, E],
      context: UtxoContext[E],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using h: EraBlockHeader[H, E], header: TPraosEraBlockHeader[H, E]): F[Unit]

  /** The state of a run: BBODY's, what it holds of the governance state and the stored outputs it
    * read into the era, each with the stored output it read ([[EraApplyBlock.State]]), and the
    * parameters in force as BBODY's environment was read from the node's record, if the caller read
    * them so (`params`, [[bbodyIn]]); nothing else, as no script runs.
    */
  protected final case class S(
      bbody: ShelleyBbodyState[E],
      held: Holding,
      read: Map[TxIn, (FlatTxOut, TxOut[E])],
      params: Option[ShelleyGovStateRecord.ReadPParams[E]]
  )

  protected type State = S
  protected def bbodyOf: Lens[S, ShelleyBbodyState[E]] =
    Lens[S, ShelleyBbodyState[E]](_.bbody)(b => _.copy(bbody = b))
  protected def holdingOf: Lens[S, Holding] = Lens[S, Holding](_.held)(h => _.copy(held = h))
  protected def readOf: Lens[S, Map[TxIn, (FlatTxOut, TxOut[E])]] =
    Lens[S, Map[TxIn, (FlatTxOut, TxOut[E])]](_.read)(r => _.copy(read = r))

  import RuleT.given

  // the events of a block applied by the node are not kept (`ComputeLedgerEvents` off), and no
  // counter reads them, as no script runs
  protected given Tell[F, Chain[BbodyEvent[E]]] = new Tell[F, Chain[BbodyEvent[E]]]:
    val functor: Functor[F] = summon[Monad[F]]
    def tell(events: Chain[BbodyEvent[E]]): F[Unit] = Monad[F].unit

  /** What a block the rules admitted comes to: the BBODY state after it. */
  final case class Applied(state: ShelleyBbodyState[E])

  /** What a run on a block comes to: a defect with no failure recorded before it, the refusal
    * ([[Refusal]]), or the block admitted.
    */
  type Result = Either[ShelleyRuleDefect, Either[Refusal, Applied]]

  protected def readHeld(ls: LedgerState[E]): Either[ShelleyRuleDefect, ShelleyGovState[E]] =
    ShelleyGovStateRecord
      .fromStored[E](record(ls.utxo.gov))
      .leftMap(ShelleyRuleDefect.GovStateRead(_))

  // a parameter record of the governance state that is the very record BBODY's environment was
  // read from is taken as it was read, not read again (#85)
  override protected def readHeldIn(s: S): Either[ShelleyRuleDefect, ShelleyGovState[E]] =
    ShelleyGovStateRecord
      .fromStored[E](record(s.bbody.ls.utxo.gov), s.params)
      .leftMap(ShelleyRuleDefect.GovStateRead(_))

  // written back over the record it was read from, the ledger state's, which no rule of the run
  // changes but through what it holds
  protected def writeHeld(
      held: ShelleyGovState[E],
      globals: Globals
  )(bbody: ShelleyBbodyState[E]): ShelleyBbodyState[E] =
    ShelleyBbodyState
      .ls[E]
      .andThen(LedgerState.utxo[E])
      .andThen(UTxOState.gov[E])
      .modify(base =>
        record.flip(ShelleyGovStateRecord.toStored[E](held, record(base), globals.quorum))
      )(bbody)

  protected def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[E] =
    era.injectShelley(build)

  protected def utxoStateDefect(cause: UtxoStateDefect): ShelleyRuleDefect =
    ShelleyRuleDefect.UtxoState(cause)
  protected def ledgerDefect(cause: LedgerDefect): ShelleyRuleDefect =
    ShelleyRuleDefect.Ledger(cause)

  /** BBODY on `block` from `state` ([[eraBbody]], [[EraApplyBlock.judged]]): a defect, the refusal
    * ([[Refusal]]), or the BBODY state after ([[Applied]]). The context of its transactions' rules
    * is made from `globals` with the system start and the epoch information the caller gives
    * ([[EraApplyBlock.utxoContext]]), each language's view of the parameters encoded where asked,
    * as no rule of these eras asks for one.
    */
  def bbody[H](
      globals: Globals,
      env: BbodyEnv[E],
      block: Block[H, E],
      systemStart: SystemStart,
      epochInfo: Horizon,
      state: ShelleyBbodyState[E],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using h: EraBlockHeader[H, E], header: Header[H]): Result =
    run[H](globals, env, None, block, systemStart, epochInfo, state, verdicts, decoder)

  /** [[bbody]] on BBODY's environment of the parameters in force as `params` read them from the
    * node's record and the chain account `account`: the run's read of the governance state takes
    * the parameters read here for each of its records that is the very record `params` read
    * ([[ShelleyGovStateRecord.fromStored]]), so that the block reads it once (#85).
    */
  def bbodyIn[H](
      globals: Globals,
      params: ShelleyGovStateRecord.ReadPParams[E],
      account: ChainAccountState,
      block: Block[H, E],
      systemStart: SystemStart,
      epochInfo: Horizon,
      state: ShelleyBbodyState[E],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using h: EraBlockHeader[H, E], header: Header[H]): Result =
    run[H](
      globals,
      BbodyEnv[E](params.pp, account),
      Some(params),
      block,
      systemStart,
      epochInfo,
      state,
      verdicts,
      decoder
    )

  private def run[H](
      globals: Globals,
      env: BbodyEnv[E],
      params: Option[ShelleyGovStateRecord.ReadPParams[E]],
      block: Block[H, E],
      systemStart: SystemStart,
      epochInfo: Horizon,
      state: ShelleyBbodyState[E],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using h: EraBlockHeader[H, E], header: Header[H]): Result =
    val context = utxoContext(globals, systemStart, epochInfo, LanguageViews.direct[E])
    judged(
      eraBbody[H](env, block, context, verdicts, decoder),
      globals,
      S(state, Holding.Unread, Map.empty, params)
    ).map(_.map((bbody, _) => Applied(bbody)))

  /** The parameters in force `stored` read into the era's by its record, kept with the record
    * ([[ShelleyGovStateRecord.readPParams]]), for [[bbodyIn]].
    */
  def readPParams(
      stored: ProtocolParams
  ): Either[PParamsError, ShelleyGovStateRecord.ReadPParams[E]] =
    ShelleyGovStateRecord.readPParams[E](stored)

/** Shelley's rules on a block, run as the node applies the block ([[ShelleyBbodyBlockRun]],
  * `instance (EraBlockHeader h ShelleyEra, TPraosEraBlockHeader h ShelleyEra) => ApplyBlock h
  * ShelleyEra`, `Shelley/API/Validation.hs:197`, cardano-ledger 29a7d656 and 9df9f98c; `:201` at
  * f649f975, `EraBlockHeader` alone): Shelley's BBODY ([[ShelleyEraBbody.shelleyEraBbody]]). The
  * node applies Shelley blocks with it (`MirrorRules`, #85).
  */
object ShelleyBlockRun extends ShelleyBbodyBlockRun[Shelley]:
  import RuleT.given

  protected def eraBbody[H](
      env: BbodyEnv[Shelley],
      block: Block[H, Shelley],
      context: UtxoContext[Shelley],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using h: EraBlockHeader[H, Shelley], header: TPraosEraBlockHeader[H, Shelley]): F[Unit] =
    ShelleyEraBbody.shelleyEraBbody[F, H, Shelley](env, block, context, verdicts, decoder)

/** Allegra's rules on a block, run as the node applies the block ([[ShelleyBbodyBlockRun]],
  * `instance (EraBlockHeader h AllegraEra, TPraosEraBlockHeader h AllegraEra) => ApplyBlock h
  * AllegraEra`, `Allegra.hs:51`, cardano-ledger 29a7d656 and 9df9f98c; the same line at f649f975,
  * `EraBlockHeader` alone): Shelley's BBODY at Allegra ([[ShelleyEraBbody.shelleyEraBbody]]). The
  * node applies Allegra blocks with it (`MirrorRules`, #85).
  */
object AllegraBlockRun extends ShelleyBbodyBlockRun[Allegra]:
  import RuleT.given

  protected def eraBbody[H](
      env: BbodyEnv[Allegra],
      block: Block[H, Allegra],
      context: UtxoContext[Allegra],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using h: EraBlockHeader[H, Allegra], header: TPraosEraBlockHeader[H, Allegra]): F[Unit] =
    ShelleyEraBbody.shelleyEraBbody[F, H, Allegra](env, block, context, verdicts, decoder)

/** Mary's rules on a block, run as the node applies the block ([[ShelleyBbodyBlockRun]],
  * `instance (EraBlockHeader h MaryEra, TPraosEraBlockHeader h MaryEra) => ApplyBlock h MaryEra`,
  * `Mary.hs:57`, cardano-ledger 29a7d656 and 9df9f98c; the same line at f649f975, `EraBlockHeader`
  * alone): Shelley's BBODY at Mary ([[ShelleyEraBbody.shelleyEraBbody]]). The node applies Mary
  * blocks with it (`MirrorRules`, #85).
  */
object MaryBlockRun extends ShelleyBbodyBlockRun[Mary]:
  import RuleT.given

  protected def eraBbody[H](
      env: BbodyEnv[Mary],
      block: Block[H, Mary],
      context: UtxoContext[Mary],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  )(using h: EraBlockHeader[H, Mary], header: TPraosEraBlockHeader[H, Mary]): F[Unit] =
    ShelleyEraBbody.shelleyEraBbody[F, H, Mary](env, block, context, verdicts, decoder)
