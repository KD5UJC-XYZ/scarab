// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.WordedError
import xyz.kd5ujc.scarab.ledger.{
  EpochGeometry,
  Horizon,
  PlutusReleases,
  ProtocolParams,
  Utxo,
  Verdicts
}
import xyz.kd5ujc.scarab.ledger.era.{PParams, PParamsError, ShelleyGovStateRecord, SubmittedEra}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayPParams
import xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra
import xyz.kd5ujc.scarab.ledger.rules.Globals
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  Conway,
  Dijkstra,
  EpochNo,
  EraTag,
  LedgerState,
  Mary,
  NewEpochState,
  Shelley,
  SlotNo,
  Word64
}
import xyz.kd5ujc.scarab.plutus.PlutusBackend
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild, StateLayout}

/** The eras whose transactions the engine judges, a witness each. */
enum EngineEra[E <: EraTag] derives CanEqual:
  /** From Shelley to Conway: a transaction has one form, and the node's reader of it is shared. */
  case ToConway[A <: EraTag](era: SubmittedEra[A]) extends EngineEra[A]

  /** Dijkstra, whose submission and block have forms of their own, of the builds that enter it. */
  case InDijkstra extends EngineEra[Dijkstra]

  /** The era as the hard-fork combinator names it. */
  def protocolEra: Era = this match
    case ToConway(era) => era.protocolEra
    case InDijkstra    => Era.Dijkstra

object EngineEra:
  val InShelley: EngineEra[Shelley] = earlier(LedgerMempoolEra.SShelley)
  val InAllegra: EngineEra[Allegra] = earlier(LedgerMempoolEra.SAllegra)
  val InMary: EngineEra[Mary] = earlier(LedgerMempoolEra.SMary)
  val InAlonzo: EngineEra[Alonzo] = earlier(LedgerMempoolEra.SAlonzo)
  val InBabbage: EngineEra[Babbage] = earlier(LedgerMempoolEra.SBabbage)
  val InConway: EngineEra[Conway] = ToConway(SubmittedEra.InConway)

  private def earlier[E <: EraTag](era: LedgerMempoolEra[E]): EngineEra[E] =
    ToConway(SubmittedEra.Earlier(era))

/** What the rules read besides the state and the slot, made by [[LedgerContext.of]].
  *
  * @param globals
  *   the reference's `Globals`: the network, the system start, the epoch geometry and the constants
  *   of the genesis files, and the reference build the rules follow
  * @param history
  *   the era history as the reference forecasts it at the session's point: the times of the slots a
  *   script transaction's validity interval names, and where they stop being known. A history cut
  *   short refuses transactions the reference accepts, and [[Session.at]] cannot tell
  * @param verdicts
  *   the signature verifiers
  * @param backend
  *   the evaluator and the decoder of Plutus scripts, of the plutus release that the build of
  *   `globals` links: another release can decode and judge a script otherwise. So no caller gives
  *   it, and the class has no `copy`, which would keep it for the globals of another build
  */
final class LedgerContext private[engine] (
    val globals: Globals,
    val history: Horizon,
    val verdicts: Verdicts,
    private[engine] val backend: PlutusBackend
)

object LedgerContext:
  /** The context of the reference build in `globals`, with Scarab's own evaluator of the plutus
    * release that build links ([[PlutusReleases.of]]). It holds a cache of decoded scripts: use one
    * context for the sessions of a chain.
    */
  def of(
      globals: Globals,
      history: Horizon,
      verdicts: Verdicts = Verdicts.Direct
  ): LedgerContext =
    LedgerContext(
      globals,
      history,
      verdicts,
      PlutusReleases.unsized(globals.ledger.referenceBuild)
    )

/** Why a state, a slot and a context are not one point a transaction can be judged at. */
enum SessionError extends WordedError:
  /** The slot's epoch, by the geometry the rules count epochs with, is not the state's: the state
    * is not ticked to the slot, or the geometry is another chain's.
    */
  case OtherEpoch(slot: SlotNo, state: EpochNo, ofSlot: BigInt)

  /** The era history places the slot in another epoch than the state's. */
  case HistoryDisagrees(slot: SlotNo, state: EpochNo, inHistory: BigInt)

  /** The state's next epoch starts at another slot by the geometry than by the era history: PPUP
    * and the certificates' deadlines would count to another epoch boundary than the reference's.
    */
  case NextEpochDisagrees(state: EpochNo, inGeometry: BigInt, inHistory: BigInt)

  /** The start or the end of an era of the history has a slot or an epoch below 0 or past 64 bits,
    * which the reference's `Word64` cannot hold. For one past 64 bits the reference's wraps
    * (`mkUpperBound`, `HardFork/History/Summary.hs:125-150`, ouroboros-consensus 82ecba32) and
    * [[Horizon]] computes it exactly, so the two would end the forecast at different slots. A
    * bound's time has no such limit: it is a `NominalDiffTime`.
    */
  case HistoryBound(slot: BigInt, epoch: BigInt)

  /** The start or the end of an era of the history has a number of its next Peras round below 0 or
    * past 64 bits, which the reference's `Word64` cannot hold (`PerasRoundNo`,
    * `Peras/Types.hs:72-76`, ouroboros-consensus ea09ca5b).
    */
  case PerasRound(round: BigInt)

  /** An era of the history has Peras rounds of no slots, or of a length past 64 bits. */
  case PerasRoundLength(slots: BigInt)

  /** The slot is in the Byron prefix of the geometry, where no era of the engine's is; before the
    * chain is known to enter Shelley ([[xyz.kd5ujc.scarab.ledger.ByronSpan]]), every slot is.
    */
  case InByron(slot: SlotNo)

  /** An era of the history that starts at `start` ends at `end`, which is before it or not the
    * bound of its epoch by the era's own parameters (`invariantSummary`, INV-1b and INV-2b,
    * `HardFork/History/Summary.hs:451-498`, ouroboros-consensus 82ecba32).
    */
  case HistoryEnd(start: Horizon.Edge, end: Horizon.Edge)

  /** An era of the history starts elsewhere than where the one before it ends, or that one has no
    * end (`invariantSummary`, as above).
    */
  case HistoryGap(end: Option[Horizon.Edge], start: Horizon.Edge)

  /** No era of the history covers the slot. */
  case OutsideHistory(slot: SlotNo)

  /** Twice the stability window does not fit in 64 bits. The reference wraps there and Scarab
    * computes exactly ([[EpochGeometry.slotOfNoReturn]]), so an update proposal could be refused
    * that the reference accepts. Conway has no PPUP.
    */
  case StabilityWindow(slots: BigInt)

  /** The first slot of the state's next epoch does not fit in 64 bits. The reference's wraps to a
    * low slot (`fixedEpochInfoFirst`, cardano-base c1e1ed8d
    * `cardano-slotting/src/Cardano/Slotting/EpochInfo/Impl.hs:37-39`) and Scarab's PPUP computes it
    * exactly, so the two would take an update proposal for different epochs. Conway has no PPUP.
    */
  case NextEpoch(firstSlot: BigInt)

  /** The state records that it was last ticked to `ticked` (`nesLastTickSlotNo`), which is not the
    * session's slot. Only the layouts of Leios and of 12.0 have the field.
    */
  case OtherTick(slot: SlotNo, ticked: SlotNo)

  /** An epoch of no slots, in the geometry or in the history's era of the slot. */
  case EmptyEpochs

  /** The rules follow a build whose node does not enter the era. */
  case EraNotEntered(era: Era, build: ReferenceBuild)

  /** The state and the era history are not both in the layout of the build the rules follow. */
  case OtherLayout(build: StateLayout, state: StateLayout, history: StateLayout)

  /** The outputs in memory are `held` and the set counts `counted`: the rest is in a backing store,
    * which a session does not read, so its transactions would be refused as spent.
    */
  case PartialOutputs(held: Long, counted: Long)

  /** The parameters in force do not read into the era's. */
  case Parameters(cause: PParamsError)

  def message: String = this match
    case OtherEpoch(slot, state, ofSlot) =>
      s"slot ${slot.toBigInt} is in epoch $ofSlot and the state in epoch ${state.toBigInt}"
    case HistoryDisagrees(slot, state, inHistory) =>
      s"the era history has slot ${slot.toBigInt} in epoch $inHistory and the state is in epoch " +
        s"${state.toBigInt}"
    case NextEpochDisagrees(state, inGeometry, inHistory) =>
      s"the epoch after ${state.toBigInt} starts at slot $inGeometry and in the era history at slot " +
        s"$inHistory"
    case HistoryBound(slot, epoch) =>
      s"the era history has a bound outside 64 bits: slot $slot, epoch $epoch"
    case PerasRound(round) =>
      s"the era history has a bound whose next Peras round is outside 64 bits: $round"
    case PerasRoundLength(slots) => s"the era history has Peras rounds of $slots slots"
    case InByron(slot)           => s"slot ${slot.toBigInt} is a Byron slot by the epoch geometry"
    case HistoryEnd(start, end) =>
      s"an era of the history starts at slot ${start.slot} of epoch ${start.epoch}, and its end at " +
        s"slot ${end.slot} of epoch ${end.epoch} is not one its parameters give"
    case HistoryGap(end, start) =>
      s"an era of the history starts at slot ${start.slot} of epoch ${start.epoch}, and the one " +
        s"before it ends at ${end.fold("no slot")(e => s"slot ${e.slot} of epoch ${e.epoch}")}"
    case OutsideHistory(slot) => s"the era history does not cover slot ${slot.toBigInt}"
    case StabilityWindow(slots) =>
      s"twice the stability window of $slots slots does not fit in 64 bits"
    case NextEpoch(firstSlot) =>
      s"the first slot of the next epoch, $firstSlot, does not fit in 64 bits"
    case OtherTick(slot, ticked) =>
      s"the state was last ticked to slot ${ticked.toBigInt}, not to slot ${slot.toBigInt}"
    case EmptyEpochs               => "an epoch has no slots"
    case EraNotEntered(era, build) => s"the node of build ${build.name} does not enter $era"
    case OtherLayout(build, state, history) =>
      s"the rules follow $build, the state is $state's and the era history $history's"
    case PartialOutputs(held, counted) =>
      s"the state holds $held of its $counted unspent outputs"
    case Parameters(cause) => s"the parameters in force: $cause"

/** What a session holds, in the types of its era. */
private[engine] final case class Point[E <: EraTag](
    era: EngineEra[E],
    state: NewEpochState[E],
    slot: SlotNo,
    params: PParams[E],
    context: LedgerContext
):
  /** The point after a transaction that left `ledger`: the same slot, with nothing else changed. */
  def after(ledger: LedgerState[E]): Point[E] =
    copy(state = state.copy[E](es = state.es.copy[E](ls = ledger)))

/** A whole ledger state at one slot, with everything the rules read there. Made by [[Session.at]],
  * or by a transaction that was accepted ([[TxVerdict.Accepted]]).
  */
final class Session private[engine] (private[engine] val point: Point[? <: EraTag]):
  def era: Era = point.era.protocolEra
  def slot: SlotNo = point.slot

  /** The state, if `of` is the session's era. */
  def state[E <: EraTag](of: EngineEra[E]): Option[NewEpochState[E]] = Session.stateIn(point, of)

object Session:
  /** A session at `slot` of the state `state`.
    *
    * Refused are a Byron slot and one in another epoch than the state's, an era history that
    * contradicts itself, that does not cover the slot or that disagrees with the geometry on the
    * epoch or its end, an epoch geometry or a history the reference computes otherwise than Scarab,
    * and a state whose outputs are partly in a backing store ([[SessionError]]). Three things
    * cannot be told from the arguments and are the caller's to hold:
    *
    *   - `state` is whole: every unspent output, account, pool and representative is in it. One
    *     left out reads as one that does not exist, and its transactions are refused. Only outputs
    *     that the set itself counts and does not hold are noticed;
    *   - `state` is already ticked to `slot` (the reference's `applyChainTick`), not only of its
    *     epoch. Only a state in the layout of Leios or of 12.0 records its last tick, which is
    *     checked;
    *   - `context.history` is the reference's own forecast at that point
    *     ([[LedgerContext.history]]).
    */
  def at[E <: EraTag](
      era: EngineEra[E],
      state: NewEpochState[E],
      slot: SlotNo,
      context: LedgerContext
  ): Either[SessionError, Session] =
    val geometry = context.globals.geometry
    for
      _ <- entered(era, context)
      _ <- layouts(state, context)
      _ <- window(era, geometry)
      _ <- epoch(geometry, state.epoch, slot)
      _ <- nextEpoch(era, geometry, state.epoch)
      _ <- ticked(state.layout, slot)
      _ <- context.history.eras.traverse_(bounded)
      _ <- consistent(context.history)
      _ <- covered(context.history, geometry, state.epoch, slot)
      _ <- whole(state.es.ls.utxo.utxo.utxo)
      params <- paramsOf(era, state.es.ls).leftMap(SessionError.Parameters(_))
    yield Session(Point(era, state, slot, params, context))

  /** Dijkstra is entered by the Leios testnet's build and by 12.0. As Scarab runs the other two,
    * they stop at protocol version 11.
    */
  private def entered(era: EngineEra[?], context: LedgerContext): Either[SessionError, Unit] =
    val build = context.globals.ledger.referenceBuild
    era match
      case EngineEra.ToConway(_) => Right(())
      case EngineEra.InDijkstra =>
        build match
          case ReferenceBuild.Leios | ReferenceBuild.Release12_0 => Right(())
          case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
            Left(SessionError.EraNotEntered(Era.Dijkstra, build))

  private def layouts(
      state: NewEpochState[?],
      context: LedgerContext
  ): Either[SessionError, Unit] =
    val build = StateLayout.of(context.globals.ledger.referenceBuild)
    val held = state.layout.stateLayout
    val told = context.history.layout
    Either.cond(held === build && told === build, (), SessionError.OtherLayout(build, held, told))

  /** `slots` within 64 bits, where a rule of `era` reads them exactly: PPUP, which no era has from
    * Conway on.
    */
  private def forPpup(era: EngineEra[?], slots: BigInt, refusal: SessionError) =
    era match
      case EngineEra.ToConway(SubmittedEra.Earlier(_)) =>
        Either.cond(slots <= Word64.max.toBigInt, (), refusal)
      case EngineEra.ToConway(SubmittedEra.InConway) | EngineEra.InDijkstra => Right(())

  private def window(era: EngineEra[?], geometry: EpochGeometry): Either[SessionError, Unit] =
    val slots = geometry.stabilityWindow.toBigInt
    forPpup(era, slots * 2, SessionError.StabilityWindow(slots))

  private def epoch(
      geometry: EpochGeometry,
      state: EpochNo,
      slot: SlotNo
  ): Either[SessionError, Unit] =
    for
      _ <- Either.cond(
        !geometry.byron.derived && !geometry.isByronSlot(slot.toBigInt),
        (),
        SessionError.InByron(slot)
      )
      _ <- Either.cond(geometry.epochSize > 0, (), SessionError.EmptyEpochs)
      ofSlot = geometry.epochOf(slot.toBigInt)
      _ <- Either.cond(
        ofSlot == state.toBigInt,
        (),
        SessionError.OtherEpoch(slot, state, ofSlot)
      )
    yield ()

  private def nextEpoch(
      era: EngineEra[?],
      geometry: EpochGeometry,
      state: EpochNo
  ): Either[SessionError, Unit] =
    val firstSlot = geometry.firstSlot(state.toBigInt + 1)
    forPpup(era, firstSlot, SessionError.NextEpoch(firstSlot))

  /** Every output `outputs` counts is one it holds. */
  private def whole(outputs: Utxo): Either[SessionError, Unit] =
    val held = outputs.diff.valuesIterator.count(_.out.isDefined).toLong +
      outputs.resident.keysIterator.count(!outputs.diff.contains(_))
    Either.cond(held == outputs.count, (), SessionError.PartialOutputs(held, outputs.count))

  private def outside64(n: BigInt): Boolean = n < 0 || n > Word64.max.toBigInt

  private def bounded(era: Horizon.Era): Either[SessionError, Unit] =
    val edges = era.start +: era.end.toVector
    for
      _ <- edges
        .find(edge => outside64(edge.slot) || outside64(edge.epoch))
        .map(edge => SessionError.HistoryBound(edge.slot, edge.epoch))
        .toLeft(())
      _ <- edges
        .map(_.nextPerasRound)
        .find(outside64)
        .map(SessionError.PerasRound(_))
        .toLeft(())
      _ <- era.params.perasRoundLength
        .find(slots => slots == 0 || outside64(slots))
        .map(SessionError.PerasRoundLength(_))
        .toLeft(())
    yield ()

  /** `invariantSummary` (`HardFork/History/Summary.hs:451-498`, ouroboros-consensus 82ecba32), with
    * the number of each bound's next Peras round, and with one difference: an era may end where it
    * starts. The node does not run that check, and its history has such an era for each one a chain
    * skips (`reconstructSummary`, which copies the bounds of the past eras,
    * `HardFork/Combinator/State/Infra.hs:194-262`).
    */
  private def consistent(history: Horizon): Either[SessionError, Unit] =
    val eras = history.eras.toVector
    val ends = eras.traverse_(era =>
      era.end.traverse_(end =>
        Either.cond(
          end.epoch >= era.start.epoch && end == era.params.boundAt(era.start, end.epoch),
          (),
          SessionError.HistoryEnd(era.start, end)
        )
      )
    )
    ends *> eras
      .zip(eras.drop(1))
      .traverse_((before, after) =>
        Either.cond(
          before.end.contains(after.start),
          (),
          SessionError.HistoryGap(before.end, after.start)
        )
      )

  private def ticked(layout: NewEpochState.Layout, slot: SlotNo): Either[SessionError, Unit] =
    layout match
      case NewEpochState.Layout.Leios(last) =>
        Either.cond(last === slot, (), SessionError.OtherTick(slot, last))
      case NewEpochState.Layout.Node12(last) =>
        Either.cond(last === slot, (), SessionError.OtherTick(slot, last))
      case NewEpochState.Layout.Node11_1(_) | NewEpochState.Layout.Node11_2(_) => Right(())

  private def covered(
      history: Horizon,
      geometry: EpochGeometry,
      state: EpochNo,
      slot: SlotNo
  ): Either[SessionError, Unit] =
    val next = state.toBigInt + 1
    for
      era <- history.eras.toVector
        .find(_.covers(slot.toBigInt))
        .toRight(SessionError.OutsideHistory(slot))
      _ <- Either.cond(era.params.epochSize > 0, (), SessionError.EmptyEpochs)
      inHistory = era.start.epoch + (slot.toBigInt - era.start.slot) / era.params.epochSize
      _ <- Either.cond(
        inHistory == state.toBigInt,
        (),
        SessionError.HistoryDisagrees(slot, state, inHistory)
      )
      // by the parameters of the slot's era, which may end where the next epoch starts
      nextInHistory = era.start.slot + (next - era.start.epoch) * era.params.epochSize
      nextInGeometry = geometry.firstSlot(next)
      _ <- Either.cond(
        nextInHistory == nextInGeometry,
        (),
        SessionError.NextEpochDisagrees(state, nextInGeometry, nextInHistory)
      )
    yield ()

  /** The parameters in force, read into the era's. */
  private def paramsOf[E <: EraTag](
      era: EngineEra[E],
      ls: LedgerState[E]
  ): Either[PParamsError, PParams[E]] =
    def earlier[A <: EraTag](p: ProtocolParams)(using
        r: ShelleyGovStateRecord[A]
    ): Either[PParamsError, PParams[A]] = r.pparams(p)
    def toConway[A <: EraTag](
        of: SubmittedEra[A],
        held: LedgerState[A]
    ): Either[PParamsError, PParams[A]] = of match
      case SubmittedEra.Earlier(LedgerMempoolEra.SShelley) =>
        earlier[Shelley](held.utxo.gov.curPParams)
      case SubmittedEra.Earlier(LedgerMempoolEra.SAllegra) =>
        earlier[Allegra](held.utxo.gov.curPParams)
      case SubmittedEra.Earlier(LedgerMempoolEra.SMary) => earlier[Mary](held.utxo.gov.curPParams)
      case SubmittedEra.Earlier(LedgerMempoolEra.SAlonzo) =>
        earlier[Alonzo](held.utxo.gov.curPParams)
      case SubmittedEra.Earlier(LedgerMempoolEra.SBabbage) =>
        earlier[Babbage](held.utxo.gov.curPParams)
      case SubmittedEra.InConway =>
        ConwayPParams.fromStored(held.utxo.gov.curPParams).map(PParams[Conway](_))
    era match
      case EngineEra.ToConway(of) => toConway(of, ls)
      case EngineEra.InDijkstra   => Right(ls.utxo.gov.cgsCurPParams)

  private def stateIn[A <: EraTag, E <: EraTag](
      point: Point[A],
      of: EngineEra[E]
  ): Option[NewEpochState[E]] =
    (point.era, of) match
      case (
            EngineEra.ToConway(SubmittedEra.Earlier(held)),
            EngineEra.ToConway(SubmittedEra.Earlier(asked))
          ) =>
        held.same(asked).map(same => same[NewEpochState](point.state))
      case (EngineEra.ToConway(SubmittedEra.InConway), EngineEra.ToConway(SubmittedEra.InConway)) =>
        Some(point.state)
      case (EngineEra.InDijkstra, EngineEra.InDijkstra) => Some(point.state)
      case (
            EngineEra.ToConway(_) | EngineEra.InDijkstra,
            EngineEra.ToConway(_) | EngineEra.InDijkstra
          ) =>
        None
