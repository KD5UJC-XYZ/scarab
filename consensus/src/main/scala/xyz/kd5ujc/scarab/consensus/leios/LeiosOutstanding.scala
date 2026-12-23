// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.Order
import cats.data.NonEmptySet
import scala.collection.immutable.SortedMap
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

import LeiosOrders.given

/** How an election came to fetch its endorser block (`ElectionFocus`,
  * `MiniProtocol/LeiosFetch/Decision.hs:253-256` of ouroboros-consensus ee9649b0). A verified
  * certificate can mark the endorser block an election focuses already as certified, without
  * changing its acquisition state. The points of certified focuses are fetched first
  * ([[LeiosFetchLogic.priorityTiers]]).
  */
enum ElectionFocus derives CanEqual:
  /** `AnnouncedFocus`: the first announcement of the election. */
  case Announced(hash: EbHash)

  /** `CertifiedFocus`: a verified certificate of the election. */
  case Certified(hash: EbHash)

  /** The endorser block the election fetches. */
  def ebHash: EbHash = this match
    case Announced(hash) => hash
    case Certified(hash) => hash

object ElectionFocus:
  /** `pointFocus` (`Decision.hs:556-568` at ee9649b0): the focus on the point's endorser block
    * among the elections of its slot, a certified one if any is. Elections order by slot first, so
    * a slot's are a range.
    */
  def of(foci: SortedMap[ElId, ElectionFocus], point: EbPoint): Option[ElectionFocus] =
    foci
      .iteratorFrom(ElId(point.slot, Bytes.empty))
      .takeWhile((el, _) => el.slot == point.slot)
      .map((_, focus) => focus)
      .filter(_.ebHash == point.hash)
      .foldLeft(Option.empty[ElectionFocus]) {
        case (None | Some(Announced(_)), focus)  => Some(focus)
        case (certified @ Some(Certified(_)), _) => certified
      }

/** The state of the Leios fetch logic (`LeiosOutstanding`,
  * `MiniProtocol/LeiosFetch/Decision.hs:238-291` of ouroboros-consensus d6856cd1), over the peers'
  * identifiers `P`:
  *
  *   - `ebState`: every tracked point. Four things add one: the announcement that takes an
  *     election's focus, the node's own forge ([[holdForgedEb]]), a verified certificate
  *     ([[trackCertifiedEb]]) and the start-up seeding ([[LeiosOutstanding.initialized]]); an offer
  *     never does. Each point is fetched on its own, also when another names the same endorser
  *     block, so the ledger's bounds an entry is held to are always those of its slot;
  *   - `elFocus`: the endorser block each election fetches, and whether a certificate names it
  *     ([[ElectionFocus]], `Decision.hs:196-212` at ee9649b0): a peer is asked for nothing of a
  *     point no election of its slot focuses ([[pointFocus]]);
  *   - `outstandingPrunedSlot`: the slot everything has been pruned up to;
  *   - `requestedEbPeers`: the peers each point's body was requested of, and `requestedEbsPerPeer`
  *     its inverse, so that cancelling a peer's requests touches only its own;
  *   - `requestedBytesSizePerPeer`: the bytes in flight from each peer, the only bound on what a
  *     peer is asked for;
  *   - `requestedJobsPerPeer`: the jobs each peer has in flight, by point;
  *   - `prng`: the decision loop's generator, which shuffles the job a peer is given.
  */
final case class LeiosOutstanding[P] private[leios] (
    ebState: SortedMap[EbPoint, EbState],
    elFocus: SortedMap[ElId, ElectionFocus],
    outstandingPrunedSlot: Word64,
    requestedEbPeers: SortedMap[EbPoint, NonEmptySet[P]],
    requestedEbsPerPeer: SortedMap[P, NonEmptySet[EbPoint]],
    requestedBytesSizePerPeer: SortedMap[P, BytesSize],
    requestedJobsPerPeer: SortedMap[P, SortedMap[EbPoint, NonEmptySet[Int]]],
    prng: StdGen
):
  /** `isFocusedPoint` (`Decision.hs:549-552` at ee9649b0): whether an election in the point's slot
    * is fetching its endorser block.
    */
  def isFocused(point: EbPoint): Boolean = pointFocus(point).isDefined

  /** `pointFocus` (`Decision.hs:556-568` at ee9649b0), [[ElectionFocus.of]] this state's. */
  def pointFocus(point: EbPoint): Option[ElectionFocus] = ElectionFocus.of(elFocus, point)

  /** `acquireEbBody` (`Decision.hs:366-380` at d6856cd1): the body's write is durable, so it is
    * held at this point, with the jobs the write still leaves to fetch. A point pruned meanwhile is
    * left untracked, and one already held keeps its pool.
    */
  def acquireEbBody(point: EbPoint, jobs: LeiosJobPool): LeiosOutstanding[P] =
    ebState.get(point) match
      case Some(EbState(onset, EbFetchState.NoBody)) =>
        tracked(point, EbState(onset, EbFetchState.BodyAcquired(jobs)))
      case Some(EbState(_, EbFetchState.BodyAcquired(_))) | None => this

  /** `holdForgedEb` (`Decision.hs:390-420` at d6856cd1): the node's own forge produced this
    * endorser block in this election, and its body and closure are written, so it is held with no
    * job left, and the election focuses it unless another took the focus first. Also the
    * acquisitions not yet emitted at its point: none for an election older than the pruning.
    */
  def holdForgedEb(
      el: ElId,
      h: EbHash,
      size: BytesSize,
      closure: BigInt
  ): (LeiosOutstanding[P], Vector[LeiosAcquisition]) =
    if isPruned(el.slot) then (this, Vector.empty)
    else
      val point = EbPoint(el.slot, h)
      val both = Vector(
        LeiosAcquisition.Eb(point, size, closure, AcquiredFrom.Forged),
        LeiosAcquisition.EbTxs(point)
      )
      // a forged endorser block records no onset: its age says nothing about diffusion
      val (onset, acquired) = ebState.get(point) match
        case None                                      => (None, both)
        case Some(EbState(known, EbFetchState.NoBody)) => (known, both)
        // no job left means both were emitted, but for a body beyond its bounds, which the node's
        // own forge does not produce
        case Some(EbState(known, EbFetchState.BodyAcquired(jobs))) =>
          (known, if jobs.isEmpty then Vector.empty else Vector(LeiosAcquisition.EbTxs(point)))
      val held = EbState(onset, EbFetchState.BodyAcquired(LeiosJobPool.empty))
      (tracked(point, held).focusElectionIfUnfocused(el, h), acquired)

  /** `recordReferencedPoint` (`Decision.hs:426-435` at d6856cd1): the point is announced, or named
    * by a verified certificate. A recorded onset is never replaced.
    */
  def recordReferencedPoint(
      point: EbPoint,
      onset: Option[FiniteDuration]
  ): LeiosOutstanding[P] =
    ebState.get(point) match
      case None                       => tracked(point, EbState(onset, EbFetchState.NoBody))
      case Some(EbState(None, fetch)) => tracked(point, EbState(onset, fetch))
      case Some(EbState(Some(_), _))  => this

  /** `focusElectionIfUnfocused` (`Decision.hs:478-482` at ee9649b0): the first announcement of an
    * election takes its focus, as an announced one; only a certificate overrules it, and no later
    * announcement undoes a certified focus.
    */
  def focusElectionIfUnfocused(el: ElId, h: EbHash): LeiosOutstanding[P] =
    if elFocus.contains(el) then this else focusElection(el, ElectionFocus.Announced(h))

  /** `focusCertifiedEb` (`Decision.hs:496-502` at ee9649b0): a verified certificate moves its
    * election's focus onto the endorser block it names, as a certified one, also where the election
    * focuses it already, and tracks that endorser block; nothing for an election older than the
    * pruning.
    */
  def focusCertifiedEb(el: ElId, h: EbHash): LeiosOutstanding[P] =
    if isPruned(el.slot) then this
    else trackCertifiedEb(EbPoint(el.slot, h)).focusElection(el, ElectionFocus.Certified(h))

  /** `trackCertifiedEb` (`Decision.hs:523-526` at d6856cd1): tracked unless too old. */
  def trackCertifiedEb(point: EbPoint): LeiosOutstanding[P] =
    if isPruned(point.slot) then this else recordReferencedPoint(point, None)

  /** `focusElection` (`Decision.hs:538-542` at ee9649b0): this election fetches this endorser
    * block, whatever it fetched before. Nothing else about what it fetched before changes.
    */
  def focusElection(el: ElId, focus: ElectionFocus): LeiosOutstanding[P] =
    copy(elFocus = elFocus.updated(el, focus))

  /** The pure part of `onNewLeiosAnnouncement` (`MiniProtocol/LeiosFetch/Kernel.hs:486-512` at
    * d6856cd1): an announcement that takes its election's focus, and is not too old, lists its
    * endorser block as one to fetch. Also whether it did: the decision loop is woken only then.
    */
  def announced(
      fields: AnnouncementFields,
      onset: Option[FiniteDuration]
  ): (LeiosOutstanding[P], Boolean) =
    if isPruned(fields.election.slot) || elFocus.contains(fields.election) then (this, false)
    else
      val next = recordReferencedPoint(fields.point, onset)
        .focusElectionIfUnfocused(fields.election, fields.ebHash)
      (next, true)

  /** `pruneOutstandingToImmTip` (`Decision.hs:581-587` at d6856cd1): the points and the elections
    * below the immutable tip's slot are dropped.
    */
  def prunedToImmTip(immTip: Word64): LeiosOutstanding[P] =
    val tip = immTip.toBigInt
    copy(
      ebState = ebState.dropWhile((p, _) => p.slot.toBigInt < tip),
      elFocus = elFocus.dropWhile((el, _) => el.slot.toBigInt < tip),
      outstandingPrunedSlot =
        if tip > outstandingPrunedSlot.toBigInt then immTip else outstandingPrunedSlot
    )

  /** Whether a point or an election of this slot is older than what has been pruned. */
  def isPruned(slot: Word64): Boolean = slot.toBigInt < outstandingPrunedSlot.toBigInt

  private def tracked(point: EbPoint, st: EbState): LeiosOutstanding[P] =
    copy(ebState = ebState.updated(point, st))

object LeiosOutstanding:
  /** `emptyLeiosOutstanding` (`Decision.hs:298-309` at d6856cd1): nothing tracked or in flight,
    * pruned up to `prunedSlot`.
    */
  def empty[P: Order](prng: StdGen, prunedSlot: Word64): LeiosOutstanding[P] =
    given Ordering[P] = Order[P].toOrdering
    LeiosOutstanding[P](
      SortedMap.empty,
      SortedMap.empty,
      prunedSlot,
      SortedMap.empty,
      SortedMap.empty,
      SortedMap.empty,
      SortedMap.empty,
      prng
    )

  /** `initializeLeiosOutstanding` (`Decision.hs:468-477` at d6856cd1): every point whose whole
    * closure the store holds, no older than the immutable tip, is held with nothing left to fetch;
    * everything else is left to fresh announcements, offers and certificates.
    */
  def initialized[P: Order](
      prng: StdGen,
      points: Iterable[EbPoint],
      immTip: Word64
  ): LeiosOutstanding[P] =
    points.foldLeft(empty[P](prng, immTip)) { (o, p) =>
      o.recordReferencedPoint(p, None).acquireEbBody(p, LeiosJobPool.empty)
    }
