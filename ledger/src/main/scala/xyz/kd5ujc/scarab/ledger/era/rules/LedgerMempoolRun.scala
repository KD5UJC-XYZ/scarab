// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.{Functor, Id, Monad}
import cats.data.{Chain, NonEmptyChain}
import cats.mtl.{Raise, Stateful, Tell}
import cats.syntax.all.*
import monocle.Lens
import scala.annotation.unused
import xyz.kd5ujc.scarab.ledger.{Horizon, LedgerDefect, PosixClock, SystemStart, TxEnv, Verdicts}
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoStAnnTx,
  EraPParams,
  EraTx,
  PParams,
  Phase2Deferral,
  ProtVer,
  ScriptVerdictUnavailable,
  ShelleyGovState,
  ShelleyGovStateReadError,
  ShelleyGovStateRecord,
  StAnnTx,
  StoredTxOut,
  Tx,
  TxLevel,
  UTxO
}
import xyz.kd5ujc.scarab.ledger.rules.{Globals, Judgment, RuleT, contramap, focus}
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  ChainAccountState,
  EraTag,
  GovState,
  LedgerState,
  Mary,
  Network,
  Shelley,
  ShelleyGovState as StoredShelleyGovState,
  TxIx,
  UTxOState
}
import xyz.kd5ujc.scarab.plutus.{ScriptDecoder, ScriptEvaluator}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

// The mempool's application of a transaction in the eras whose mempool rule is LEDGER, Shelley to
// Babbage: `instance ApplyTx` of each (cardano-ledger f649f975
// `eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Mempool.hs:325-344`,
// `eras/allegra/impl/src/Cardano/Ledger/Allegra.hs:37-47`,
// `eras/mary/impl/src/Cardano/Ledger/Mary.hs:44-53`,
// `eras/alonzo/impl/src/Cardano/Ledger/Alonzo.hs:77-115`,
// `eras/babbage/impl/src/Cardano/Ledger/Babbage.hs:59-69`), each through `ruleApplyTxValidation
// @"LEDGER"` (`Shelley/API/Mempool.hs:230-262`, cardano-ledger f649f975), as Conway's is through
// MEMPOOL ([[ConwayMempoolRun]]).

/** What ends a mempool run of LEDGER in an era from Shelley to Babbage without a verdict on the
  * transaction: a script the evaluator gave no verdict for (Alonzo and Babbage only), a stored
  * output the era cannot read, a defect of the rules below LEDGER, or the governance state the
  * node's record cannot give in the era's types ([[ShelleyGovStateRecord]]). None is a failure of
  * the transaction; the reference has none of them.
  */
enum LedgerMempoolDefect:
  case Unavailable(cause: ScriptVerdictUnavailable)
  case UtxoState(cause: UtxoStateDefect)
  case Ledger(cause: LedgerDefect)
  case GovStateRead(cause: ShelleyGovStateReadError)

/** `newtype ApplyTxError era = …ApplyTxError (NonEmpty (ShelleyLedgerPredFailure era))` of Shelley
  * to Babbage (`ShelleyApplyTxError`, `Shelley/API/Mempool.hs:326-328`; `AllegraApplyTxError`,
  * `Allegra.hs:38-41`; `MaryApplyTxError`, `Mary.hs:45-47`; `AlonzoApplyTxError`,
  * `Alonzo.hs:78-80`; `BabbageApplyTxError`, `Babbage.hs:60-63`, cardano-ledger f649f975): LEDGER's
  * failures in the reference's order, the refusal of a transaction the mempool applies.
  */
final case class LedgerApplyTxError[E <: EraTag](
    failures: NonEmptyChain[ShelleyLedgerPredFailure[E]]
)

/** `ValidatedTx era` (`Shelley/API/Mempool.hs:81-88`, cardano-ledger f649f975), of an era from
  * Shelley to Babbage, whose constructor the reference does not export (`:27`): the annotation the
  * transaction was admitted with (`vtStAnnTx`), the protocol version of the environment's
  * parameters then (`vtProtocolVersion`) and the slot (`vtSlotNo`). Only an admission makes one
  * ([[LedgerMempoolRun.applyTxWithValidation]]), or, for tests,
  * [[LedgerMempoolRun.unsafeMakeValidatedTx]], as the reference's own; a plain class, so that no
  * `Mirror` builds or copies one from other fields.
  */
final class LedgerValidatedTx[E <: EraTag] private[rules] (
    val stAnnTx: StAnnTx[TxLevel.Top, E],
    val protocolVersion: ProtVer,
    val slot: BigInt
)(using t: EraTx[E]):
  /** `extractValidatedTx` (`Shelley/API/Mempool.hs:108-109`, cardano-ledger f649f975). */
  def tx: Tx[TxLevel.Top, E] = t.txStAnnTx[TxLevel.Top](stAnnTx)(using t.bodyOf.top)

/** The eras whose mempool rule is LEDGER, a witness each: the closed set the mempool takes a
  * transaction of before Conway, and the run of each ([[run]]).
  */
enum LedgerMempoolEra[E <: EraTag] derives CanEqual:
  case SShelley extends LedgerMempoolEra[Shelley]
  case SAllegra extends LedgerMempoolEra[Allegra]
  case SMary extends LedgerMempoolEra[Mary]
  case SAlonzo extends LedgerMempoolEra[Alonzo]
  case SBabbage extends LedgerMempoolEra[Babbage]

  /** The era's `ApplyTx` ([[LedgerMempoolRun]]). */
  def run: LedgerMempoolRun[E] = this match
    case SShelley => LedgerMempoolRun.shelley
    case SAllegra => LedgerMempoolRun.allegra
    case SMary    => LedgerMempoolRun.mary
    case SAlonzo  => LedgerMempoolRun.alonzo
    case SBabbage => LedgerMempoolRun.babbage

  /** The evidence that this era is `that` 's, if it is ([[LedgerMempoolEra.Same]]). */
  def same[F <: EraTag](that: LedgerMempoolEra[F]): Option[LedgerMempoolEra.Same[E, F]] =
    import LedgerMempoolEra.Same.refl
    this match
      case SShelley =>
        that match
          case SShelley                              => Some(refl[Shelley])
          case SAllegra | SMary | SAlonzo | SBabbage => None
      case SAllegra =>
        that match
          case SAllegra                              => Some(refl[Allegra])
          case SShelley | SMary | SAlonzo | SBabbage => None
      case SMary =>
        that match
          case SMary                                    => Some(refl[Mary])
          case SShelley | SAllegra | SAlonzo | SBabbage => None
      case SAlonzo =>
        that match
          case SAlonzo                                => Some(refl[Alonzo])
          case SShelley | SAllegra | SMary | SBabbage => None
      case SBabbage =>
        that match
          case SBabbage                              => Some(refl[Babbage])
          case SShelley | SAllegra | SMary | SAlonzo => None

object LedgerMempoolEra:
  /** The witness of `era`, if it is one from Shelley to Babbage. */
  def of(era: xyz.kd5ujc.scarab.protocol.Era): Option[LedgerMempoolEra[?]] =
    import xyz.kd5ujc.scarab.protocol.Era as P
    era match
      case P.Shelley                       => Some(SShelley)
      case P.Allegra                       => Some(SAllegra)
      case P.Mary                          => Some(SMary)
      case P.Alonzo                        => Some(SAlonzo)
      case P.Babbage                       => Some(SBabbage)
      case P.Byron | P.Conway | P.Dijkstra => None

  /** That the eras `A` and `B` are one: what holds of `A` holds of `B`, for any family of eras. */
  sealed trait Same[A <: EraTag, B <: EraTag]:
    def apply[G[_ <: EraTag]](g: G[A]): G[B]

  object Same:
    /** An era is itself. */
    def refl[A <: EraTag]: Same[A, A] = new Same[A, A]:
      def apply[G[_ <: EraTag]](g: G[A]): G[A] = g

/** An era's `ApplyTx` whose rule is LEDGER (`class ApplyTx era`, `Shelley/API/Mempool.hs:165-215`,
  * cardano-ledger f649f975), one instance per era from Shelley to Babbage ([[LedgerMempoolEra]]),
  * generic in its era over the classes LEDGER asks for. What is the era's own is a member its
  * instance gives: `mkStAnnTx` ([[mkStAnnTx]]), the era's LEDGER, Shelley's from Shelley to Mary
  * and Alonzo's for Alonzo and Babbage ([[ledger]]), the era's injection of Shelley's UTXO failures
  * by build ([[injectShelley]]) and `internalReapplyValidatedTx` ([[internalReapplyValidatedTx]],
  * which Alonzo alone does not take from the default).
  *
  * A judgment is one run of LEDGER at the root, every failure accumulated
  * (`RuleT.Policy.Accumulate`), the events discarded (`asoEvents = EPDiscard`,
  * `Shelley/API/Mempool.hs:249`, cardano-ledger f649f975). The governance state PPUP reads and
  * changes is read from the node's record of the ledger state judged, once, where PPUP first reads
  * it, and written back over that record after the transaction ([[ShelleyGovStateRecord]]), as the
  * block runs hold theirs ([[ShelleyBbodyBlockRun]], [[ShelleyGovBlockRun]]), so each transaction
  * the pool applies leaves the record its successor reads.
  */
sealed abstract class LedgerMempoolRun[E <: EraTag](using
    gov: ShelleyGovStateRecord[E],
    record: GovState[E] =:= StoredShelleyGovState,
    stored: StoredTxOut[E],
    t: EraTx[E],
    p: EraPParams[E],
    ledgerIs: LedgerPredFailure[E] =:= ShelleyLedgerPredFailure[E]
):
  import LedgerMempoolRun.Judging

  /** What the run holds of the governance state: not yet read from the node's record, or the era's,
    * as the rules left it.
    */
  protected enum Holding:
    case Unread
    case Read(held: ShelleyGovState[E])

  /** The state of a run: the ledger state (`MempoolState era = LedgerState era`,
    * `Shelley/API/Mempool.hs:377`, cardano-ledger f649f975) and what it holds of the governance
    * state.
    */
  protected final case class S(ls: LedgerState[E], held: Holding)

  protected type F[A] = RuleT[LedgerPredFailure[E], LedgerMempoolDefect, S, A]
  import RuleT.given

  protected given Stateful[F, LedgerState[E]] =
    summon[Stateful[F, S]].focus(Lens[S, LedgerState[E]](_.ls)(l => _.copy(ls = l)))

  // `asoEvents = EPDiscard` (`Shelley/API/Mempool.hs:249`, cardano-ledger f649f975)
  protected given discarded[Ev]: Tell[F, Chain[Ev]] = new Tell[F, Chain[Ev]]:
    val functor: Functor[F] = summon[Monad[F]]
    def tell(events: Chain[Ev]): F[Unit] = Monad[F].unit

  protected given Raise[F, ScriptVerdictUnavailable] =
    summon[Raise[F, LedgerMempoolDefect]].contramap(LedgerMempoolDefect.Unavailable(_))
  protected given Raise[F, UtxoStateDefect] =
    summon[Raise[F, LedgerMempoolDefect]].contramap(LedgerMempoolDefect.UtxoState(_))
  protected given Raise[F, LedgerDefect] =
    summon[Raise[F, LedgerMempoolDefect]].contramap(LedgerMempoolDefect.Ledger(_))

  /** The governance state PPUP reads: read from the ledger state's record at the first read (one
    * the era cannot read is raised), then held.
    */
  protected given Stateful[F, ShelleyGovState[E]] = new Stateful[F, ShelleyGovState[E]]:
    val monad: Monad[F] = summon[Monad[F]]
    def get: F[ShelleyGovState[E]] = summon[Stateful[F, S]].get.flatMap { s =>
      s.held match
        case Holding.Read(held) => Monad[F].pure(held)
        case Holding.Unread =>
          ShelleyGovStateRecord
            .fromStored[E](record(s.ls.utxo.gov))
            .fold(
              e =>
                summon[Raise[F, LedgerMempoolDefect]]
                  .raise[LedgerMempoolDefect, ShelleyGovState[E]](
                    LedgerMempoolDefect.GovStateRead(e)
                  ),
              held => set(held).as(held)
            )
    }
    def set(held: ShelleyGovState[E]): F[Unit] =
      summon[Stateful[F, S]].modify(_.copy(held = Holding.Read(held)))

  /** The judgment's evaluator, answering in the run's effect. */
  protected def evaluating(evaluator: ScriptEvaluator[Id]): ScriptEvaluator[F] =
    request => Monad[F].unit.map(_ => evaluator.evaluate(request))

  /** The era's `mkStAnnTx` of `tx` with the parameters of `env` and an empty cache, as
    * `internalApplyTxWithValidation` makes it (`Shelley/API/Mempool.hs:283-292`, cardano-ledger
    * f649f975): from Shelley to Mary the transaction itself, which reads nothing of the state; from
    * Alonzo the annotation against the stored outputs of `state` that the transaction reads, its
    * scripts' slots translated through `clock`.
    */
  protected def mkStAnnTx(
      clock: PosixClock,
      env: LedgerEnv[E],
      state: LedgerState[E],
      tx: Tx[TxLevel.Top, E]
  ): Either[LedgerMempoolDefect, StAnnTx[TxLevel.Top, E]]

  /** The clock `internalApplyTxWithValidation` annotates through: the epoch information of
    * `Globals` as it is (`epochInfo globals`, `defaultApplyTxWithValidation`,
    * `Shelley/API/Mempool.hs:283-292`, cardano-ledger f649f975), which `unsafeMakeValidatedTx`
    * passes too (`:139-151`); Alonzo's own extends it from the environment's slot.
    */
  protected def annotationClock(judging: Judging, @unused env: LedgerEnv[E]): PosixClock =
    LedgerMempoolRun.forecast(judging)

  /** The era's LEDGER (`EraRule "LEDGER" era`) on `stAnnTx` with `context`, on the run's
    * capabilities.
    */
  protected def ledger(
      judging: Judging,
      env: LedgerEnv[E],
      stAnnTx: StAnnTx[TxLevel.Top, E],
      context: UtxoContext[E]
  ): F[Unit]

  /** The era's injection of the failures of Shelley's UTXO predicates under `build`. */
  def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[E]

  /** What a transaction of the era is held with ([[LedgerValidatedTx]]). */
  type ValidatedTx = LedgerValidatedTx[E]

  /** A judgment's outcome: a defect, the refusal, or what the transaction leaves. */
  type Outcome[A] = Either[LedgerMempoolDefect, Either[LedgerApplyTxError[E], A]]

  /** What `stAnnTx` is held with after its validation in `env` (`ruleApplyTxValidation`,
    * `Shelley/API/Mempool.hs:254-261`, cardano-ledger f649f975).
    */
  private def validatedIn(env: LedgerEnv[E], stAnnTx: StAnnTx[TxLevel.Top, E]): ValidatedTx =
    LedgerValidatedTx[E](stAnnTx, p.ppProtocolVersionL.get(env.ledgerPp), env.ledgerSlotNo)

  /** `mkMempoolEnv nes slot` (`Shelley/API/Mempool.hs:363-377`, cardano-ledger f649f975): the slot,
    * no epoch (LEDGER takes the slot's), the least index, the parameters in force and the chain's
    * account of the state, which the caller reads from it.
    */
  def mkMempoolEnv(slot: BigInt, pp: PParams[E], account: ChainAccountState): LedgerEnv[E] =
    LedgerEnv[E](slot, None, TxIx.minBound, pp, account)

  /** The stored outputs of every input of the transaction's body (`allInputsTxBodyF`) in `state`,
    * read into the era: the part of the UTxO set (`utxoG`) the annotation reads. A stored output
    * the era cannot read is the state's defect.
    */
  def utxoOf(state: LedgerState[E], tx: Tx[TxLevel.Top, E]): Either[UtxoStateDefect, UTxO[E]] =
    type G[A] = Either[UtxoStateDefect, A]
    given Raise[G, UtxoStateDefect] = new Raise[G, UtxoStateDefect]:
      val functor: Functor[G] = summon[Monad[G]]
      def raise[E2 <: UtxoStateDefect, A](e: E2): G[A] = Left(e)
    ShelleyUtxo.readStored[G, E](
      ShelleyUtxo.restrictKeys(
        state.utxo.utxo.utxo,
        t.bodyOf.allInputs(t.body[TxLevel.Top](tx)(using t.bodyOf.top))
      )
    )

  /** `ruleApplyTxValidation @"LEDGER"` (`Shelley/API/Mempool.hs:230-262`, cardano-ledger f649f975)
    * of `stAnnTx` with `validation`: a defect, the refusal, or the ledger state after, with the
    * governance state the rules held written back into the node's record.
    */
  def rule(
      judging: Judging,
      env: LedgerEnv[E],
      state: LedgerState[E],
      stAnnTx: StAnnTx[TxLevel.Top, E],
      validation: TxEnv.Validation
  ): Outcome[LedgerState[E]] =
    val context =
      UtxoContext[E](
        judging.netId,
        judging.systemStart,
        judging.epochInfo,
        validation,
        injectShelley(judging.build)
      )
    Judgment
      .judge(ledger(judging, env, stAnnTx, context), RuleT.Policy.Accumulate)(
        judging.globals,
        S(state, Holding.Unread)
      )
      .map(
        _.bimap(
          failures => LedgerApplyTxError[E](failures.map(ledgerIs(_))),
          (after, _) => written(after, judging.globals)
        )
      )

  private def written(after: S, globals: Globals): LedgerState[E] =
    after.held match
      case Holding.Unread => after.ls
      case Holding.Read(held) =>
        LedgerState
          .utxo[E]
          .andThen(UTxOState.gov[E])
          .modify(base =>
            record.flip(ShelleyGovStateRecord.toStored[E](held, record(base), globals.quorum))
          )(after.ls)

  /** `internalApplyTxWithValidation` (`defaultApplyTxWithValidation @"LEDGER"`,
    * `Shelley/API/Mempool.hs:267-296`, cardano-ledger f649f975; Shelley's and Alonzo's own,
    * `:332-342`, `Alonzo.hs:84-94`): `tx` annotated against the state ([[mkStAnnTx]]), then LEDGER
    * with `validation`; the ledger state after it, and what the transaction was validated with.
    */
  def applyTxWithValidation(
      judging: Judging,
      env: LedgerEnv[E],
      state: LedgerState[E],
      tx: Tx[TxLevel.Top, E],
      validation: TxEnv.Validation
  ): Outcome[(LedgerState[E], ValidatedTx)] =
    mkStAnnTx(annotationClock(judging, env), env, state, tx).flatMap(stAnnTx =>
      rule(judging, env, state, stAnnTx, validation).map(_.map(_ -> validatedIn(env, stAnnTx)))
    )

  /** `applyTxWithFullValidation` (`Shelley/API/Mempool.hs:406-413`, cardano-ledger f649f975), which
    * 11.1's consensus calls as the deprecated `applyTx` (`:447-456`): every check (`ValidateAll`).
    */
  def applyTx(
      judging: Judging,
      env: LedgerEnv[E],
      state: LedgerState[E],
      tx: Tx[TxLevel.Top, E]
  ): Outcome[(LedgerState[E], ValidatedTx)] =
    applyTxWithValidation(judging, env, state, tx, TxEnv.Validation.All)

  /** `unsafeMakeValidatedTx` (`Shelley/API/Mempool.hs:131-151`, cardano-ledger f649f975): `tx` held
    * as if validated in `env` and `state`, without running LEDGER. Nothing but a test calls it.
    */
  def unsafeMakeValidatedTx(
      judging: Judging,
      env: LedgerEnv[E],
      state: LedgerState[E],
      tx: Tx[TxLevel.Top, E]
  ): Either[LedgerMempoolDefect, ValidatedTx] =
    mkStAnnTx(LedgerMempoolRun.forecast(judging), env, state, tx).map(validatedIn(env, _))

  /** `reapplyTx` (`Shelley/API/Mempool.hs:465-473`, cardano-ledger f649f975), which 11.1's
    * consensus calls (`reapplyShelleyTx`, ouroboros-consensus 82ecba32
    * `Shelley/Ledger/Mempool.hs:325-348`): the held transaction, annotated again against the state,
    * through [[applyTxWithValidation]] without the static checks (`ValidateSuchThat (notElem
    * lblStatic)`); the annotation of its validation and its version are not read.
    */
  def reapplyTx(
      judging: Judging,
      env: LedgerEnv[E],
      state: LedgerState[E],
      held: ValidatedTx
  ): Outcome[LedgerState[E]] =
    applyTxWithValidation(judging, env, state, held.tx, TxEnv.Validation.NonStatic)
      .map(_.map(_._1))

  /** A held transaction of an earlier era, translated into this one (`tx`), brought in as 11.1's
    * consensus brings it (`InjectValidatedTx`, ouroboros-consensus 82ecba32
    * `HardFork/Combinator/Mempool.hs:182-192`, the translation keeping it validated,
    * `translateValidated`, `Shelley/API/Mempool.hs:157-163`, cardano-ledger f649f975) and applied
    * again by 11.1's `reapplyTx` (`:465-473`), which reads the transaction alone: the ledger state
    * after it, and what it is held with from then on.
    */
  def reapplyTranslated(
      judging: Judging,
      env: LedgerEnv[E],
      state: LedgerState[E],
      tx: Tx[TxLevel.Top, E]
  ): Outcome[(LedgerState[E], ValidatedTx)] =
    applyTxWithValidation(judging, env, state, tx, TxEnv.Validation.NonStatic)

  /** `internalReapplyValidatedTx` (`defaultReapplyValidatedTx @"LEDGER"`,
    * `Shelley/API/Mempool.hs:298-323`, cardano-ledger f649f975): LEDGER without the static checks
    * on the annotation of the transaction's validation.
    */
  protected def internalReapplyValidatedTx(
      judging: Judging,
      env: LedgerEnv[E],
      state: LedgerState[E],
      held: ValidatedTx
  ): Outcome[LedgerState[E]] =
    rule(judging, env, state, held.stAnnTx, TxEnv.Validation.NonStatic)

  /** `reapplyValidatedTx` (`Shelley/API/Mempool.hs:420-439`, cardano-ledger f649f975), which 11.2's
    * and the Leios build's consensus call (`reapplyShelleyTx`, ouroboros-consensus 808e4005
    * `Shelley/Ledger/Mempool.hs:349-372`): under the major version of the state's parameters (its
    * governance state's, `:439`) that the transaction was validated at,
    * [[internalReapplyValidatedTx]]; under another, [[applyTxWithValidation]] with every check on
    * the transaction.
    */
  def reapplyValidatedTx(
      judging: Judging,
      env: LedgerEnv[E],
      state: LedgerState[E],
      held: ValidatedTx
  ): Outcome[LedgerState[E]] =
    if BigInt(held.protocolVersion.pvMajor.value) == record(state.utxo.gov).curPParams.protocolMajor
    then internalReapplyValidatedTx(judging, env, state, held)
    else applyTxWithValidation(judging, env, state, held.tx, TxEnv.Validation.All).map(_.map(_._1))

  /** The held transaction applied again as the judgment's build's consensus applies it
    * ([[ConwayMempoolRun.Reapply.of]]): 11.1's [[reapplyTx]], 11.2's and the Leios build's
    * [[reapplyValidatedTx]].
    */
  def reapply(
      judging: Judging,
      env: LedgerEnv[E],
      state: LedgerState[E],
      held: ValidatedTx
  ): Outcome[LedgerState[E]] =
    ConwayMempoolRun.Reapply.of(judging.build) match
      case ConwayMempoolRun.Reapply.ReapplyTx => reapplyTx(judging, env, state, held)
      case ConwayMempoolRun.Reapply.ReapplyValidatedTx =>
        reapplyValidatedTx(judging, env, state, held)

object LedgerMempoolRun:
  /** The clock of `Globals` ' epoch information as it is (`epochInfo globals`). */
  def forecast(judging: Judging): PosixClock.Forecast =
    PosixClock.Forecast(judging.systemStart, judging.epochInfo)

  /** What a transaction is judged with besides the environment and the state, the reference's
    * `Globals` and the UTXO rules' context but for its validation: the constants of the rules, the
    * network, the system start and the era history the annotation's clock and the script contexts
    * read (`epochInfo globals`, `systemStart globals`), the Plutus backend, the signature verifiers
    * and the script decoder.
    */
  final case class Judging(
      globals: Globals,
      netId: Network,
      systemStart: SystemStart,
      epochInfo: Horizon,
      evaluator: ScriptEvaluator[Id],
      verdicts: Verdicts,
      decoder: ScriptDecoder[Id]
  ):
    /** The build the judgment follows. */
    def build: ReferenceBuild = globals.ledger.referenceBuild

  /** The eras of Shelley's LEDGER (`ledgerTransition`, `Shelley/Rules/Ledger.hs:300-340`,
    * cardano-ledger f649f975), whose annotated transaction is the transaction itself (`mkStAnnTx _
    * _ _ _ _ = id`, `Shelley/API/Mempool.hs:330`, `Allegra.hs:43`, `Mary.hs:49`).
    */
  sealed abstract private class ShelleyLedgerRun[E <: EraTag](using
      gov: ShelleyGovStateRecord[E],
      record: GovState[E] =:= StoredShelleyGovState,
      stored: StoredTxOut[E],
      t: EraTx[E],
      p: EraPParams[E],
      ledgerIs: LedgerPredFailure[E] =:= ShelleyLedgerPredFailure[E],
      annotated: Tx[TxLevel.Top, E] =:= StAnnTx[TxLevel.Top, E]
  ) extends LedgerMempoolRun[E]:
    protected def mkStAnnTx(
        clock: PosixClock,
        env: LedgerEnv[E],
        state: LedgerState[E],
        tx: Tx[TxLevel.Top, E]
    ): Either[LedgerMempoolDefect, StAnnTx[TxLevel.Top, E]] = Right(annotated(tx))

  /** Shelley's `ApplyTx` (`instance ApplyTx ShelleyEra`, `Shelley/API/Mempool.hs:325-344`,
    * cardano-ledger f649f975).
    */
  val shelley: LedgerMempoolRun[Shelley] = new ShelleyLedgerRun[Shelley]:
    import RuleT.given
    protected def ledger(
        judging: Judging,
        env: LedgerEnv[Shelley],
        stAnnTx: StAnnTx[TxLevel.Top, Shelley],
        context: UtxoContext[Shelley]
    ): F[Unit] =
      ShelleyLedger.ledgerTransition[F, Shelley](
        env,
        stAnnTx,
        context,
        judging.verdicts,
        judging.decoder
      )
    def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[Shelley] =
      ShelleyUtxo.injectShelleyFailure(build)

  /** Allegra's `ApplyTx` (`instance ApplyTx AllegraEra`, `Allegra.hs:37-47`, cardano-ledger
    * f649f975).
    */
  val allegra: LedgerMempoolRun[Allegra] = new ShelleyLedgerRun[Allegra]:
    import RuleT.given
    protected def ledger(
        judging: Judging,
        env: LedgerEnv[Allegra],
        stAnnTx: StAnnTx[TxLevel.Top, Allegra],
        context: UtxoContext[Allegra]
    ): F[Unit] =
      ShelleyLedger.ledgerTransition[F, Allegra](
        env,
        stAnnTx,
        context,
        judging.verdicts,
        judging.decoder
      )
    def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[Allegra] =
      AllegraUtxo.injectShelleyFailure(build)

  /** Mary's `ApplyTx` (`instance ApplyTx MaryEra`, `Mary.hs:44-53`, cardano-ledger f649f975). */
  val mary: LedgerMempoolRun[Mary] = new ShelleyLedgerRun[Mary]:
    import RuleT.given
    protected def ledger(
        judging: Judging,
        env: LedgerEnv[Mary],
        stAnnTx: StAnnTx[TxLevel.Top, Mary],
        context: UtxoContext[Mary]
    ): F[Unit] =
      ShelleyLedger.ledgerTransition[F, Mary](
        env,
        stAnnTx,
        context,
        judging.verdicts,
        judging.decoder
      )
    def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[Mary] =
      MaryUtxo.injectShelleyFailure(build)

  /** Alonzo's `ApplyTx` (`instance ApplyTx AlonzoEra`, `Alonzo.hs:77-115`, cardano-ledger f649f975,
    * the same at 29a7d656 and 9df9f98c): Alonzo's `mkStAnnTx` through the epoch information
    * extended linearly from the environment's slot (`unsafeLinearExtendEpochInfo (env ^.
    * ledgerSlotNoL)`, `:87`, [[PosixClock.Extended]]), Alonzo's LEDGER, and a reapplication of the
    * annotation of the transaction's validation only at the slot it was validated at
    * (`getValidatedTxSlotNo vtx == env ^. ledgerSlotNoL`, `:97`), every check on the transaction
    * annotated again at any other.
    */
  val alonzo: LedgerMempoolRun[Alonzo] = new LedgerMempoolRun[Alonzo]:
    import RuleT.given
    // `unsafeLinearExtendEpochInfo (env ^. ledgerSlotNoL) (epochInfo globals)` (`Alonzo.hs:87`,
    // cardano-ledger f649f975)
    override protected def annotationClock(judging: Judging, env: LedgerEnv[Alonzo]): PosixClock =
      PosixClock.Extended(env.ledgerSlotNo, LedgerMempoolRun.forecast(judging))
    protected def mkStAnnTx(
        clock: PosixClock,
        env: LedgerEnv[Alonzo],
        state: LedgerState[Alonzo],
        tx: Tx[TxLevel.Top, Alonzo]
    ): Either[LedgerMempoolDefect, StAnnTx[TxLevel.Top, Alonzo]] =
      utxoOf(state, tx).bimap(
        LedgerMempoolDefect.UtxoState(_),
        AlonzoStAnnTx.mkAlonzoStAnnTx[Alonzo](clock.posix, env.ledgerPp, _, Map.empty, tx)
      )
    protected def ledger(
        judging: Judging,
        env: LedgerEnv[Alonzo],
        stAnnTx: StAnnTx[TxLevel.Top, Alonzo],
        context: UtxoContext[Alonzo]
    ): F[Unit] =
      given ScriptEvaluator[F] = evaluating(judging.evaluator)
      given Phase2Deferral[F, Alonzo] = Phase2Deferral.now
      AlonzoLedger.ledgerTransition[F, Alonzo](
        env,
        stAnnTx,
        context,
        judging.verdicts,
        judging.decoder
      )
    def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[Alonzo] =
      AlonzoUtxo.injectShelleyFailure(build)
    override protected def internalReapplyValidatedTx(
        judging: Judging,
        env: LedgerEnv[Alonzo],
        state: LedgerState[Alonzo],
        held: ValidatedTx
    ): Outcome[LedgerState[Alonzo]] =
      if held.slot == env.ledgerSlotNo then
        rule(judging, env, state, held.stAnnTx, TxEnv.Validation.NonStatic)
      else
        applyTxWithValidation(judging, env, state, held.tx, TxEnv.Validation.All).map(_.map(_._1))

  /** Babbage's `ApplyTx` (`instance ApplyTx BabbageEra`, `Babbage.hs:59-69`, cardano-ledger
    * f649f975): Alonzo's `mkStAnnTx` through the epoch information as it is (`defaultApplyTx…`,
    * `Shelley/API/Mempool.hs:283-292`), and Alonzo's LEDGER, which Babbage's is.
    */
  val babbage: LedgerMempoolRun[Babbage] = new LedgerMempoolRun[Babbage]:
    import RuleT.given
    protected def mkStAnnTx(
        clock: PosixClock,
        env: LedgerEnv[Babbage],
        state: LedgerState[Babbage],
        tx: Tx[TxLevel.Top, Babbage]
    ): Either[LedgerMempoolDefect, StAnnTx[TxLevel.Top, Babbage]] =
      utxoOf(state, tx).bimap(
        LedgerMempoolDefect.UtxoState(_),
        AlonzoStAnnTx.mkAlonzoStAnnTx[Babbage](clock.posix, env.ledgerPp, _, Map.empty, tx)
      )
    protected def ledger(
        judging: Judging,
        env: LedgerEnv[Babbage],
        stAnnTx: StAnnTx[TxLevel.Top, Babbage],
        context: UtxoContext[Babbage]
    ): F[Unit] =
      given ScriptEvaluator[F] = evaluating(judging.evaluator)
      given Phase2Deferral[F, Babbage] = Phase2Deferral.now
      AlonzoLedger.ledgerTransition[F, Babbage](
        env,
        stAnnTx,
        context,
        judging.verdicts,
        judging.decoder
      )
    def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[Babbage] =
      BabbageUtxo.injectShelleyFailure(build)
