// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.Monad
import cats.data.NonEmptyChain
import cats.mtl.{Raise, Stateful}
import cats.syntax.all.*
import monocle.Lens
import xyz.kd5ujc.scarab.ledger.{
  Horizon,
  LedgerDefect,
  SystemStart,
  TxEnv,
  TxIn,
  TxOut as FlatTxOut
}
import xyz.kd5ujc.scarab.ledger.era.{LanguageViews, StoredTxOut, TxOut, UTxO}
import xyz.kd5ujc.scarab.ledger.rules.{Globals, RuleT, contramap, focus}
import xyz.kd5ujc.scarab.ledger.state.{EraTag, LedgerState}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** An era's BBODY on a block as the node applies the block, what every era's run has: the
  * reference's `applyBlock`, the default of `class ApplyBlock h era`, generic in the era, which
  * knows no phase 2 (`Shelley/API/Validation.hs:89-143`, cardano-ledger f649f975), through
  * `applyBlockEither` (`:147-161`) with `ValidateAll`: the era's BBODY in one judgment
  * ([[judged]]), every failure accumulated (`RuleT.Policy.Accumulate`), every check of its
  * transactions validated (`TxEnv.Validation.All`, [[utxoContext]]). The part of the governance
  * state the era's rules read from the node's record ([[Held]]) is held beside the BBODY state,
  * read from the record once, where a rule first reads it, and written back once, after the block
  * ([[Holding]]), and the stored outputs the rules read are read into the era once a run
  * ([[StoredOutputs]]).
  *
  * A run with the node's phase-2 observations and the parallel evaluation of its scripts, Scarab's
  * own, which the reference has none of, is [[EraBlockRun]] (Alonzo to Conway); a run with none, as
  * Shelley's BBODY has no phase 2 (`Shelley/Rules/Bbody.hs:207-237`, cardano-ledger f649f975), is
  * [[ShelleyBbodyBlockRun]] (Shelley, Allegra, Mary). Each says what its run's state is
  * ([[State]]): BBODY's, what it holds of the governance state and the stored outputs it read are
  * every run's.
  */
abstract class EraApplyBlock[E <: EraTag](using stored: StoredTxOut[E]):
  /** What ends a run of the era's rules on a block without a verdict, each defect typed as its rule
    * raises it.
    */
  type RuleDefect

  /** The evidence of the header `H` the era's BBODY reads beyond `EraBlockHeader`. */
  type Header[H]

  /** What of the governance state the era's rules read from the node's record and the run holds. */
  type Held

  /** What the run holds of the governance state, read from the ledger state `ls` 's record: one the
    * era cannot read is the defect.
    */
  protected def readHeld(ls: LedgerState[E]): Either[RuleDefect, Held]

  /** `bbody` with `held` written back into the node's record, under the rules' `globals`. */
  protected def writeHeld(held: Held, globals: Globals)(
      bbody: ShelleyBbodyState[E]
  ): ShelleyBbodyState[E]

  /** The era's injection of the failures of Shelley's UTXO predicates under `build`. */
  protected def injectShelley(build: ReferenceBuild): InjectShelleyUtxoFailure[E]

  protected def utxoStateDefect(cause: UtxoStateDefect): RuleDefect
  protected def ledgerDefect(cause: LedgerDefect): RuleDefect

  /** What a run holds of the governance state ([[Held]]): not yet read from the node's record, or
    * the era's, as the rules left it.
    */
  protected enum Holding:
    case Unread
    case Read(held: Held)

  /** The state of a run: BBODY's ([[bbodyOf]]), what it holds of the governance state
    * ([[holdingOf]]), the stored outputs it read into the era, each with the stored output it read
    * ([[readOf]], [[StoredOutputs]]), and what else the run keeps.
    */
  protected type State

  protected def bbodyOf: Lens[State, ShelleyBbodyState[E]]
  protected def holdingOf: Lens[State, Holding]
  protected def readOf: Lens[State, Map[TxIn, (FlatTxOut, TxOut[E])]]

  protected type F[A] = RuleT[BbodyPredFailure[E], RuleDefect, State, A]
  import RuleT.given

  protected given Stateful[F, ShelleyBbodyState[E]] = summon[Stateful[F, State]].focus(bbodyOf)

  protected given Raise[F, UtxoStateDefect] =
    summon[Raise[F, RuleDefect]].contramap(utxoStateDefect)
  protected given Raise[F, LedgerDefect] =
    summon[Raise[F, RuleDefect]].contramap(ledgerDefect)

  /** Why the rules refused a block: its failures, every one the rules recorded, or those recorded
    * before a defect of this implementation stopped the run.
    */
  enum Refusal:
    def failures: NonEmptyChain[BbodyPredFailure[E]]

    /** The rules ran to the end of the block and recorded `failures`. */
    case Failed(failures: NonEmptyChain[BbodyPredFailure[E]])

    /** The rules recorded `failures`, then raised `defect`, which ended the run (#85): the block is
      * refused on those failures, as the reference, which has no such defect, refuses it. The
      * failures end where the defect stopped the run; what the rules would have recorded after it
      * is not known. The defect is this implementation's, kept to be logged, not a failure of the
      * block. A defect with nothing recorded before it leaves no verdict. The node refuses the
      * block as any invalid block (`BlockFailure.ConwayBbody`, Conway's), the peer that served it
      * treated as for any invalid block, and the defect is in the refusal's reason.
      */
    case Stopped(failures: NonEmptyChain[BbodyPredFailure[E]], defect: RuleDefect)

  /** What the rules read of the governance state ([[Held]]): read from the ledger state's record at
    * the first read ([[readHeld]]; one the era cannot read is raised, [[RuleDefect]]), then held,
    * so that a block reads it once and a block whose rules never read it not at all.
    */
  protected given Stateful[F, Held] = new Stateful[F, Held]:
    val monad: Monad[F] = summon[Monad[F]]
    def get: F[Held] = summon[Stateful[F, State]].get.flatMap { s =>
      holdingOf.get(s) match
        case Holding.Read(held) => Monad[F].pure(held)
        case Holding.Unread =>
          readHeld(bbodyOf.get(s).ls)
            .fold(
              summon[Raise[F, RuleDefect]].raise[RuleDefect, Held],
              held => set(held).as(held)
            )
    }
    def set(held: Held): F[Unit] =
      summon[Stateful[F, State]].modify(holdingOf.replace(Holding.Read(held)))

  /** The stored outputs the rules read, each read into the era once in a run: a stored output the
    * run read before is given as it was read, where the set holds the very output it read; the
    * others are read ([[ShelleyUtxo.readStored]]), the first, in input order, the era does not read
    * raised, which is the first of all of them, since those read before were read. A block's rules
    * read a transaction's inputs at BBODY, LEDGERS, LEDGER, UTXOW, UTXO and the set's update, each
    * read the same (#85).
    */
  protected given StoredOutputs[F, E] with
    def read(stored: Map[TxIn, FlatTxOut]): F[UTxO[E]] = kept(stored)

    // the set's entries at the keys looked up as they are sorted into those read and the others,
    // not first gathered into a map of their own; a view, so each run of the step looks them up
    // again
    override def readAt(
        utxo: xyz.kd5ujc.scarab.ledger.Utxo,
        keys: Iterable[TxIn]
    ): F[UTxO[E]] =
      kept(keys.view.flatMap(in => utxo.get(in).map(in -> _)))

    private def kept(stored: Iterable[(TxIn, FlatTxOut)]): F[UTxO[E]] =
      val state = summon[Stateful[F, State]]
      state.get.flatMap { s =>
        val read = readOf.get(s)
        val (known, unread) =
          stored.foldLeft((Map.empty[TxIn, TxOut[E]], Map.empty[TxIn, FlatTxOut])) {
            case ((known, unread), (in, out)) =>
              read.get(in) match
                case Some((held, read)) if held eq out => (known.updated(in, read), unread)
                case _                                 => (known, unread.updated(in, out))
          }
        if unread.isEmpty then Monad[F].pure(UTxO[E](known))
        else
          ShelleyUtxo.readStored[F, E](unread).flatMap { fresh =>
            val kept =
              unread.flatMap((in, out) => fresh.unUTxO.get(in).map(read => in -> (out, read)))
            state
              .modify(readOf.modify(_ ++ kept))
              .as(UTxO[E](fresh.unUTxO ++ known))
          }
      }

  /** The context of a block's transactions' rules, made from `globals`, as the reference's rules
    * read it from theirs: the network (`networkId`, the Shelley genesis's) and the build's
    * injection of Shelley's UTXO failures ([[injectShelley]]), with the system start and the epoch
    * information the caller gives (`systemStart`, `epochInfo`), each language's view of the
    * parameters as `languageViews` gives it, made after the network and the injection are read, and
    * every check validated, so that no caller runs the block's rules under another policy or on
    * another network.
    */
  protected def utxoContext(
      globals: Globals,
      systemStart: SystemStart,
      epochInfo: Horizon,
      languageViews: => LanguageViews[E]
  ): UtxoContext[E] =
    UtxoContext[E](
      globals.networkId,
      systemStart,
      epochInfo,
      TxEnv.Validation.All,
      injectShelley(globals.ledger.referenceBuild),
      languageViews
    )

  /** The era's BBODY `rules` judged from `start` under `globals`, every failure accumulated: a
    * defect with no failure recorded before it, the refusal ([[Refusal]]), or the BBODY state after
    * with what the run holds of the governance state written back into the node's record
    * ([[writeHeld]], the record as it was if the rules never read it), beside the run's state after
    * it. A defect raised after a failure was recorded refuses the block on the failures recorded
    * before it ([[Refusal.Stopped]]).
    */
  protected def judged(
      rules: F[Unit],
      globals: Globals,
      start: State
  ): Either[RuleDefect, Either[Refusal, (ShelleyBbodyState[E], State)]] =
    rules.judge(RuleT.Policy.Accumulate, globals, start) match
      case RuleT.Outcome.Raised(defect) => Left(defect)
      // an established refusal wins over a later defect of ours (#85)
      case RuleT.Outcome.Halted(failures, defect) => Right(Left(Refusal.Stopped(failures, defect)))
      case RuleT.Outcome.Refused(failures)        => Right(Left(Refusal.Failed(failures)))
      case RuleT.Outcome.Passed(after, _)         => Right(Right(written(after, globals) -> after))

  private def written(after: State, globals: Globals): ShelleyBbodyState[E] =
    val bbody = bbodyOf.get(after)
    holdingOf.get(after) match
      case Holding.Unread     => bbody
      case Holding.Read(held) => writeHeld(held, globals)(bbody)
