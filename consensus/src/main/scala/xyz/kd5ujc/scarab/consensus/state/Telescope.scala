// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.state

import xyz.kd5ujc.scarab.codec.DomainError
import xyz.kd5ujc.scarab.ledger.state.Diff
import cats.{Eq, Show}
import cats.derived.*
import cats.syntax.all.*
import monocle.{Focus, Lens}
import xyz.kd5ujc.scarab.protocol.{Era, LayoutPart, StateLayout}

// The hard-fork combinator's state, as the mirror holds it. Haskell indexes the telescope by a
// type-level list of eras (`xs`); here the index is the era a state is in (`Era`: Byron, then the
// six Shelley-based eras), and the invariant the type-level list gives for free, that a telescope in
// era `n` has `n` past eras, is the one the smart constructor [[Telescope.make]] enforces.

/** A point on the era history (`Bound`, `HardFork/History/Summary.hs:82-88`, ouroboros-consensus
  * 82ecba32): time since the system start in picoseconds, slot, epoch, and the Peras round, by
  * layout ([[Bound.Layout]]).
  *
  * A deviation from Haskell, for the node-to-client answer that already uses this type
  * (`EraHistory`): the three numbers are `BigInt` s rather than `RelativeTime` /`SlotNo`/`EpochNo`.
  */
final case class Bound(timePs: BigInt, slot: BigInt, epoch: BigInt, layout: Bound.Layout)
    derives Eq,
      Show,
      Diff

object Bound:
  /** The Peras round of a bound, by layout. */
  enum Layout extends LayoutPart derives Eq, Show, Diff:
    /** `boundPerasRound :: PerasEnabled PerasRoundNo` (ouroboros-consensus 82ecba32
      * `Summary.hs:526-549`): none is `NoPerasEnabled`, as on every Cardano era, written as three
      * items; a round is `PerasEnabled`, the fourth.
      */
    case Node11_1(perasRound: Option[PerasRoundNo])

    /** `boundNextPerasRound :: PerasRoundNo` (ouroboros-consensus 2416493b `Summary.hs:90-99`),
      * always written, the fourth item (`:573-581`); a bound of three items is read as round zero
      * (`:583-601`).
      */
    case Leios(nextPerasRound: PerasRoundNo)

    /** The 11.2 layout writes the next Peras round too, always, and reads a bound of three items as
      * round 0 (ouroboros-consensus 88ae3dbc `HardFork/History/Summary.hs:573-597`), as the Leios
      * layout does.
      */
    case Node11_2(nextPerasRound: PerasRoundNo)

    /** The 12.0 layout writes a bound as the Leios layout does (ouroboros-consensus ea09ca5b). */
    case Node12(nextPerasRound: PerasRoundNo)

    def stateLayout: StateLayout = this match
      case Node11_1(_) => StateLayout.Node11_1
      case Leios(_)    => StateLayout.Leios
      case Node11_2(_) => StateLayout.Node11_2
      case Node12(_)   => StateLayout.Node12

  /** The bound of a telescope the node holds before it is put on the era history: see
    * [[Telescope.unplaced]].
    */
  val zero: Bound = Bound(0, 0, 0, Layout.Node11_1(None))

  val timePsLens: Lens[Bound, BigInt] = Focus[Bound](_.timePs)
  val slotLens: Lens[Bound, BigInt] = Focus[Bound](_.slot)
  val epochLens: Lens[Bound, BigInt] = Focus[Bound](_.epoch)
  val layoutLens: Lens[Bound, Layout] = Focus[Bound](_.layout)

/** A past era (`Past`, `HardFork/Combinator/State/Types.hs:97-101`, ouroboros-consensus 82ecba32):
  * where it started and ended.
  */
final case class Past(start: Bound, end: Bound) derives Eq, Show, Diff

object Past:
  val start: Lens[Past, Bound] = Focus[Past](_.start)
  val end: Lens[Past, Bound] = Focus[Past](_.end)

/** The current era (`Current f blk`, `State/Types.hs:90-93`, ouroboros-consensus 82ecba32): where
  * it started and its state.
  */
final case class Current[A](start: Bound, state: A)

object Current:
  given [A: Eq]: Eq[Current[A]] = Eq.instance((a, b) => a.start === b.start && a.state === b.state)

  given [A](using Diff[A]): Diff[Current[A]] =
    Diff.record(Diff.at("start")(_.start), Diff.at("state")(_.state))

  given [A: Show]: Show[Current[A]] =
    Show.show(c => s"Current(start = ${c.start.show}, state = ${c.state.show})")

  def start[A]: Lens[Current[A], Bound] = Focus[Current[A]](_.start)
  def state[A]: Lens[Current[A], A] = Focus[Current[A]](_.state)

/** Why a telescope cannot be built. */
enum TelescopeError extends DomainError derives Eq, Show, Diff:
  /** More past eras than the chain has eras before the last (Byron and six Shelley-based eras). */
  case TooManyPast(count: Int)

  /** The state cannot be in the era that the number of past eras puts it in. */
  case WrongEra(era: Era)

  /** The past era at `index` does not end where the next one (or the current one) starts. */
  case Discontinuity(index: Int)

object TelescopeError:
  given Eq[Era] = Eq.fromUniversalEquals
  given Show[Era] = Show.fromToString

/** The eras a state can be in: what ties a state to the number of past eras of its telescope. The
  * ledger state of an era knows its era exactly; a protocol state only the family (PBFT: Byron,
  * TPraos: Shelley to Alonzo, Praos: Babbage and Conway).
  */
trait EraIndexed[A]:
  def admits(era: Era, state: A): Boolean

object EraIndexed:
  def instance[A](f: (Era, A) => Boolean): EraIndexed[A] = f(_, _)

/** The hard-fork combinator's telescope (`HardForkState f xs`, `State/Types.hs:43-87` of
  * ouroboros-consensus 82ecba32, a `Telescope (K Past) (Current f) xs`): the past eras, then the
  * current one with its state. Era `n` has `n` past eras, and consecutive eras abut;
  * [[Telescope.make]] is the only way in, so every telescope satisfies both.
  */
final case class Telescope[A] private (era: Era, past: Vector[Past], current: Current[A]):
  def state: A = current.state

  /** The telescope with the state of the current era replaced, the era staying the same: the caller
    * keeps `next` in the era the telescope is in (use [[Telescope.make]] or [[MirrorStep.into]] to
    * change the era).
    */
  def withState(next: A): Telescope[A] = new Telescope(era, past, current.copy(state = next))

  /** The telescope one era later: the current era ends at `end` and `next` starts there
    * (`Telescope.extend`).
    */
  def extend(end: Bound, next: A)(using EraIndexed[A]): Either[TelescopeError, Telescope[A]] =
    Telescope.make(past :+ Past(current.start, end), Current(end, next))

object Telescope:
  /** The telescope of `past` and `current`, or why it is none. The era of the current state is
    * `Era.values(past.size)`.
    */
  def make[A](past: Vector[Past], current: Current[A])(using
      indexed: EraIndexed[A]
  ): Either[TelescopeError, Telescope[A]] =
    for
      era <- Era.values.lift(past.size).toRight(TelescopeError.TooManyPast(past.size))
      _ <- Either.cond(indexed.admits(era, current.state), (), TelescopeError.WrongEra(era))
      starts = past.drop(1).map(_.start) :+ current.start
      broken = past.map(_.end).zip(starts).indexWhere(_ =!= _)
      _ <- Either.cond(broken < 0, (), TelescopeError.Discontinuity(broken))
    yield new Telescope(era, past, current)

  /** The telescope of `era` that has not been put on the era history: every bound at
    * [[Bound.zero]]. This is how the node holds its chain-dependent state (it has no use for the
    * bounds, which are a function of the configuration and of the eras it has seen begin,
    * `EraHistory.summary`); the mirror's builders ([[ByronMirror]], [[GenesisMirror]],
    * [[MirrorStep]]) give it the real ones. The caller chooses an `era` that the state can be in
    * (see [[ChainDepState.firstEra]]); nothing here checks it.
    */
  def unplaced[A](era: Era, state: A): Telescope[A] =
    new Telescope(
      era,
      Vector.fill(era.index)(Past(Bound.zero, Bound.zero)),
      Current(Bound.zero, state)
    )

  /** The telescope of the first era: no past. */
  def first[A: EraIndexed](start: Bound, state: A): Either[TelescopeError, Telescope[A]] =
    make(Vector.empty, Current(start, state))

  given [A: Eq]: Eq[Telescope[A]] =
    Eq.instance((a, b) => a.past === b.past && a.current === b.current)

  given [A](using Diff[A]): Diff[Telescope[A]] =
    Diff.record(Diff.at("past")(_.past), Diff.at("current")(_.current))

  given [A: Show]: Show[Telescope[A]] =
    Show.show(t => s"Telescope(past = ${t.past.show}, current = ${t.current.show})")
