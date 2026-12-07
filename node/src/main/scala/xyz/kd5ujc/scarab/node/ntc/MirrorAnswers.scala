// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import cats.Show
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.state.{
  EpochState,
  EraTag,
  MirrorError,
  NewEpochState,
  ShelleyBasedEra
}
import xyz.kd5ujc.scarab.node.read.InEra
import xyz.kd5ujc.scarab.protocol.StateLayout
import xyz.kd5ujc.scarab.storage.haskell.state.{HaskellLedgerFile, StateNotWritable, Versions}

/** Why the state of a query cannot be answered as the Haskell state: the answer is the new-epoch
  * state of the ledger ([[xyz.kd5ujc.scarab.node.read.EraRead.nes]]) written in the Haskell
  * encoding, and either step can refuse.
  */
enum MirrorRefusal:
  /** The state of the node cannot be read as the mirror. */
  case Unmirrorable(error: MirrorError)

  /** The chain is in Byron, whose ledger state the mirror carries whole and does not model. */
  case ByronLedger

  /** The mirror holds a value outside the range of the Haskell type it is written as. */
  case Unwritable(error: StateNotWritable)

object MirrorRefusal:
  given Show[MirrorRefusal] = Show.fromToString

  /** The refusal as the reason a query has no answer. */
  def unanswered(r: MirrorRefusal): Unanswered = r match
    case Unmirrorable(e) => Unanswered.Refused(e)
    case ByronLedger     => Unanswered.Unsupported
    case Unwritable(e)   => Unanswered.UnwritableState(e)

/** `DebugEpochState` and `DebugNewEpochState` (`Shelley/Ledger/Query.hs`): the epoch state and the
  * new-epoch state of the ledger as the Haskell node writes them, the answers of
  * `cardano-cli query ledger-state`.
  *
  * The state is read through [[xyz.kd5ujc.scarab.node.read.ChainRead]] as the ledger state of its
  * era (the mirror of the Haskell state, as it is) and written with the codec of the state file at
  * the version of its era, in the state layout of the reference build the node mirrors
  * ([[HaskellLedgerFile.codecs]], the layout `export-ledger-snapshot` writes the state file in): a
  * Dijkstra state is written in the Leios build's layout, and the 11.1 line's layout writes none.
  * The UTxO is not in the answer (the reference answers `map(0)` there, its entries live in the
  * tables of the ledger), as it is not in the state file.
  *
  * Historical incompleteness is carried by the state's provenance. It does not alter these native
  * answers or permit comparison exclusions: the devnet compares every received byte and reports
  * differences, including differences caused by unavailable imported history.
  */
object MirrorAnswers:
  /** The ledger state of the era the chain is in (a Shelley-based one: Byron has no new-epoch
    * state).
    */
  private def shelley[S](view: QueryView[S]): Either[MirrorRefusal, InEra] =
    view.ledger.leftMap(MirrorRefusal.Unmirrorable(_)).flatMap {
      case None     => Left(MirrorRefusal.ByronLedger)
      case Some(in) => Right(in)
    }

  private def unwritable[A](e: Either[StateNotWritable, A]): Either[MirrorRefusal, A] =
    e.leftMap(MirrorRefusal.Unwritable(_))

  /** The answer of `DebugNewEpochState`. */
  def newEpochState[S](view: QueryView[S], layout: StateLayout): Either[Unanswered, Bytes] =
    answer(view, layout, epochOnly = false)

  /** The answer of `DebugEpochState`. */
  def epochState[S](view: QueryView[S], layout: StateLayout): Either[Unanswered, Bytes] =
    answer(view, layout, epochOnly = true)

  /** Evaluate `DebugEpochState` to the era-indexed [[EpochState]]. */
  def evaluateEpochState[E <: EraTag](fx: EraFacts[E]): Either[Unanswered, EpochState[E]] =
    fx.nes.map(_.es).leftMap(Unanswered.Refused(_))

  /** Evaluate `DebugNewEpochState` to the era-indexed [[NewEpochState]]. */
  def evaluateNewEpochState[E <: EraTag](fx: EraFacts[E]): Either[Unanswered, NewEpochState[E]] =
    fx.nes.leftMap(Unanswered.Refused(_))

  /** Encode an era-indexed [[EpochState]] in the Haskell node's state layout. */
  def encodeEpochState[E <: EraTag](
      era: ShelleyBasedEra[E],
      es: EpochState[E],
      layout: StateLayout
  ): Either[Unanswered, Bytes] =
    HaskellLedgerFile
      .codecs(layout)
      .epochState[E](using era, Versions.eraLow(era))
      .write(es)
      .left
      .map(e => Unanswered.UnwritableState(StateNotWritable(e)))

  /** Encode an era-indexed [[NewEpochState]] in the Haskell node's state layout. */
  def encodeNewEpochState[E <: EraTag](
      era: ShelleyBasedEra[E],
      nes: NewEpochState[E],
      layout: StateLayout
  ): Either[Unanswered, Bytes] =
    HaskellLedgerFile
      .codecs(layout)
      .newEpochState[E](using era)
      .write(nes)
      .left
      .map(e => Unanswered.UnwritableState(StateNotWritable(e)))

  private def write[E <: EraTag](
      era: ShelleyBasedEra[E],
      nes: NewEpochState[E],
      layout: StateLayout,
      epochOnly: Boolean
  ): Either[StateNotWritable, Bytes] =
    val codecs = HaskellLedgerFile.codecs(layout)
    val written =
      if epochOnly then codecs.epochState[E](using era, Versions.eraLow(era)).write(nes.es)
      else codecs.newEpochState[E](using era).write(nes)
    written.left.map(StateNotWritable(_))

  private def answer[S](
      view: QueryView[S],
      layout: StateLayout,
      epochOnly: Boolean
  ): Either[Unanswered, Bytes] =
    shelley(view)
      .flatMap { case InEra.Of(era, l) =>
        l.nes
          .leftMap(MirrorRefusal.Unmirrorable(_))
          .flatMap(nes => unwritable(write(era, nes, layout, epochOnly)))
      }
      .leftMap(MirrorRefusal.unanswered)
