// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.engine

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{BlockRef, ChainSelection, SelectView}
import xyz.kd5ujc.scarab.consensus.state.{ChainDepState, EraIndexed, ProtocolExtras, ProtocolState}
import xyz.kd5ujc.scarab.ledger.Nonce
import xyz.kd5ujc.scarab.ledger.state.{EpochNo, SlotNo, WithOrigin, Word64}
import xyz.kd5ujc.scarab.protocol.ChainSync.Point
import xyz.kd5ujc.scarab.protocol.Era

/** The candidate or the selection does not keep the point. */
final case class ForkError(point: Point)

/** Why a candidate is not compared with a selection. */
enum NotComparable:
  /** It was forked from a selection of another context. */
  case OtherContext

  /** They share no block at or after the selection's immutable tip. */
  case NoSharedBlock

  /** Their states at the newest place they share differ. They were started from checkpoints that
    * disagree, or a shared header was judged from different ledgers or as of different eras.
    */
  case OtherState(shared: Point)

/** Which of two chains the reference's rule prefers. */
enum Preference:
  /** The selection stays. */
  case Keep

  /** The candidate is preferred. Switching to it rolls back `depth` blocks, to `rollbackTo`. */
  case Switch(rollbackTo: Point, depth: Int, reason: ReasonForSwitch)

/** Why a candidate is preferred (`ReasonForSwitch`), by the two tips. */
enum ReasonForSwitch:
  /** It has the higher block number. A selection with no block after its immutable tip loses for
    * this reason to any other chain, and its own number is none at Origin.
    */
  case Longer(ours: Option[BigInt], candidate: BigInt)

  /** Its tip is a Byron boundary block and ours the block before it. */
  case Boundary

  /** The two tips are of one issuer and slot, and its certificate is newer. */
  case HigherOCert(ours: BigInt, candidate: BigInt)

  /** Its tip has the lower VRF output. */
  case VRFTiebreak(ours: Bytes, candidate: Bytes)

/** A selection after a switch, with the blocks that became immutable by it, oldest first. */
final case class Adopted(selection: Selection, immutable: Vector[BlockRef])

/** Our chain: an immutable tip that only moves forward, and at most the context's `rollbackLimit`
  * blocks after it.
  */
final class Selection private[engine] (
    val context: ConsensusContext,
    private[engine] val chain: Chain
):
  /** The newest block, or none at Origin. */
  def tip: Option[BlockRef] = chain.tip.block

  /** The block no switch rolls back, or none at Origin. */
  def immutableTip: Option[BlockRef] = chain.base.block

  /** The blocks after the immutable tip, oldest first. */
  def blocks: Vector[BlockRef] = chain.blocks.toOldestFirst.map(_.block)

  /** The state at `point`, the immutable tip or a block after it. */
  def checkpoint(point: Point): Either[ForkError, Checkpoint] =
    Checkpoints.at(context, chain, point)

  /** A candidate with this selection's blocks up to `point`, the immutable tip or a block after it.
    */
  def forkAt(point: Point): Either[ForkError, Candidate] =
    chain.upTo(point).map(Candidate(context, _)).toRight(ForkError(point))

  /** The newest block the candidate and this selection share now: the ledger there is the one the
    * reference's ChainSync client forecasts from.
    */
  def intersection(candidate: Candidate): Either[NotComparable, Point] =
    for
      _ <- Either.cond(candidate.context eq context, (), NotComparable.OtherContext)
      point <- candidate.chain.blocks
        .intersectionPoint(chain.blocks)
        .toRight(NotComparable.NoSharedBlock)
      _ <- Either.cond(
        candidate.checkpoint(point) == checkpoint(point),
        (),
        NotComparable.OtherState(point)
      )
    yield point

  /** Whether the reference prefers the candidate, by the headers alone and with no Peras weights
    * (`preferAnchoredCandidate`, `Util/AnchoredFragment.hs:167-215`, ouroboros-consensus 82ecba32).
    * The reference then validates the candidate's bodies and can end elsewhere.
    */
  def compare(candidate: Candidate): Either[NotComparable, Preference] =
    intersection(candidate).map { shared =>
      val theirs = candidate.chain.blocks.afterPoint(shared).flatMap(_.toOldestFirst.lastOption)
      val reason = theirs.flatMap(their =>
        chain.blocks.toOldestFirst.lastOption.fold(
          Some(ReasonForSwitch.Longer(immutableTip.map(_.blockNo), their.block.blockNo))
        )(our => Selection.reason(our.view, our.standing.era, their.view))
      )
      reason.fold(Preference.Keep)(
        Preference.Switch(shared, chain.blocks.afterPoint(shared).fold(0)(_.length), _)
      )
    }

  /** The selection of the candidate's chain, whichever of the two is preferred: that, and the
    * bodies, are the caller's to decide. The immutable tip moves forward for good.
    */
  def adopt(candidate: Candidate): Either[NotComparable, Adopted] =
    for
      shared <- intersection(candidate)
      kept <- chain.upTo(shared).toRight(NotComparable.NoSharedBlock)
      after <- candidate.chain.blocks.afterPoint(shared).toRight(NotComparable.NoSharedBlock)
    yield
      val (next, immutable) =
        after.toOldestFirst.foldLeft(kept)(_.add(_)).newest(context.rollbackLimit)
      Adopted(new Selection(context, next), immutable)

object Selection:
  /** The selection of a chain known up to `checkpoint`, which is its immutable tip.
    *
    * The engine cannot check that the state is the one of that chain at that block.
    */
  def start(
      context: ConsensusContext,
      checkpoint: Checkpoint
  ): Either[StartError, Selection] =
    Checkpoints.place(context, checkpoint).map(place => new Selection(context, Chain.from(place)))

  /** Why the candidate's tip is preferred to ours, of era `era`. */
  private def reason(ours: SelectView, era: Era, theirs: SelectView): Option[ReasonForSwitch] =
    import ChainSelection.ReasonForSwitch as Shared
    ChainSelection.candidateReason(ChainSelection.tiebreakerFor(era), ours, theirs).map {
      case Shared.Longer(our, their)      => ReasonForSwitch.Longer(Some(our), their)
      case Shared.Boundary                => ReasonForSwitch.Boundary
      case Shared.HigherOCert(our, their) => ReasonForSwitch.HigherOCert(our, their)
      case Shared.VRFTiebreak(our, their) => ReasonForSwitch.VRFTiebreak(our, their)
    }

/** A chain that forks from a selection: the selection's blocks from the immutable tip it had then
  * to the fork, and the candidate's own. None is dropped, so that the two can still be compared.
  */
final class Candidate private[engine] (
    val context: ConsensusContext,
    private[engine] val chain: Chain
):
  /** The newest block, or none at Origin. */
  def tip: Option[BlockRef] = chain.tip.block

  /** The blocks after the immutable tip of the selection it was forked from, oldest first. */
  def blocks: Vector[BlockRef] = chain.blocks.toOldestFirst.map(_.block)

  /** The state at `point`, a block the candidate keeps. */
  def checkpoint(point: Point): Either[ForkError, Checkpoint] =
    Checkpoints.at(context, chain, point)

  /** The reference's verdict on `header` as the next of this chain, with the ledger view forecast
    * from `anchor`, whose block this candidate must keep.
    *
    * It judges the header only: its body's hash and real size are the block's rules, and its slot
    * is held to no clock. It is relative to the anchor. The reference's ChainSync client forecasts
    * from [[Selection.intersection]]; a later ledger of the candidate's own has a later horizon,
    * and can answer where the client would wait.
    */
  def extend(anchor: LedgerAnchor, header: EncodedHeader): Either[NoVerdict, HeaderVerdict] =
    Extension.judge(context, chain, anchor, header)

  /** This chain back to `point`, a block it keeps. */
  def rollback(point: Point): Either[ForkError, Candidate] =
    chain.upTo(point).map(Candidate(context, _)).toRight(ForkError(point))

/** Checkpoints as places of a chain, and back. */
private[engine] object Checkpoints:
  private def outside64(n: BigInt): Boolean = n < 0 || n > Word64.max.toBigInt

  def at(
      context: ConsensusContext,
      chain: Chain,
      point: Point
  ): Either[ForkError, Checkpoint] =
    chain
      .at(point)
      .map { place =>
        val standing = place.standing
        val state = ChainState.Shelley(
          standing.protocol.dep,
          Option
            .when(context.geometry.byron.derived)(standing.rules.geometry.firstShelleyEpoch)
            .flatMap(EpochNo.fromBigInt(_).toOption)
        )
        place.block.fold(Checkpoint.Origin(state))(Checkpoint.At(_, standing.era, state))
      }
      .toRight(ForkError(point))

  def place(context: ConsensusContext, checkpoint: Checkpoint): Either[StartError, Place] =
    checkpoint match
      case Checkpoint.Origin(state: ChainState.Shelley) =>
        for
          rules <- resolved(context, state)
          first = rules.geometry.firstShelleySlot
          _ <- Either.cond(first == 0, (), StartError.InByron(None, first))
          era = context.forks.initialEra(rules.geometry.k)(0)
          standing <- standing(rules, era, state.protocol, None)
        yield Place(None, standing)
      case Checkpoint.At(block, era, state: ChainState.Shelley) =>
        for
          _ <- Either.cond(!block.boundary, (), StartError.Boundary(block))
          _ <- Either.cond(
            !outside64(block.slot) && !outside64(block.blockNo) && block.hash.size == 32,
            (),
            StartError.BlockWidth(block)
          )
          rules <- resolved(context, state)
          first = rules.geometry.firstShelleySlot
          _ <- Either.cond(block.slot >= first, (), StartError.InByron(Some(block.slot), first))
          standing <- standing(rules, era, state.protocol, Some(block.slot))
        yield Place(Some(block), standing)

  private def resolved(
      context: ConsensusContext,
      state: ChainState.Shelley
  ): Either[StartError, ShelleyRules] =
    val geometry = context.geometry
    state.firstShelleyEpoch match
      case None if geometry.byron.derived => Left(StartError.FirstShelleyEpochMissing)
      case Some(epoch) if !geometry.byron.derived && epoch.toBigInt != geometry.firstShelleyEpoch =>
        Left(StartError.OtherFirstShelleyEpoch(epoch, geometry.firstShelleyEpoch))
      case learned => Right(context.rules(learned))

  /** The rules also keep the epoch the state was last ticked to, which is the last block's, and for
    * TPraos the epoch nonce before the current one, which no rule here reads: the translation into
    * Praos takes the current one ([[ProtocolState.in]]).
    */
  private def standing(
      rules: ShelleyRules,
      era: Era,
      protocol: ChainDepState,
      slot: Option[BigInt]
  ): Either[StartError, Standing] =
    val state = ProtocolState(
      protocol,
      ProtocolExtras(slot.fold(BigInt(0))(rules.geometry.epochOf), Nonce.Neutral)
    )
    val last = state.view.lastSlot
    for
      _ <- nonces(protocol).collectFirst { case Nonce.Hash(b) if b.size != 32 => b } match
        case Some(wrong) => Left(StartError.NonceWidth(wrong))
        case None        => Right(())
      _ <- era match
        case Era.Byron | Era.Dijkstra => Left(StartError.EraNotYet(era))
        case Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo | Era.Babbage | Era.Conway =>
          Right(())
      _ <- Either.cond(
        summon[EraIndexed[ChainDepState]].admits(era, protocol),
        (),
        StartError.OtherProtocol(era, protocol)
      )
      _ <- Either.cond(
        lastSlot(last) == slot,
        (),
        StartError.OtherLastSlot(last, slot)
      )
    yield Standing(era, state, rules)

  /** The nonces of a Shelley-based era's state. */
  private def nonces(state: ChainDepState): Vector[Nonce] = state match
    case ChainDepState.TPraos(s) =>
      val dep = s.chainDep
      Vector(
        dep.protocol.evolvingNonce,
        dep.protocol.candidateNonce,
        dep.tickn.epochNonce,
        dep.tickn.prevHashNonce,
        dep.labNonce
      )
    case ChainDepState.Praos(s) =>
      Vector(
        s.evolvingNonce,
        s.candidateNonce,
        s.epochNonce,
        s.previousEpochNonce,
        s.labNonce,
        s.lastEpochBlockNonce
      )
    // of eras a selection does not start in yet
    case ChainDepState.PBft(_) | ChainDepState.Praos2(_) => Vector.empty

  private def lastSlot(last: WithOrigin[SlotNo]): Option[BigInt] = last match
    case WithOrigin.Origin   => None
    case WithOrigin.At(slot) => Some(slot.toBigInt)
