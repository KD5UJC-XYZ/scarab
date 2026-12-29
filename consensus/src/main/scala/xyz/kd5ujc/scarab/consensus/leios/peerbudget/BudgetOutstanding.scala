// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.peerbudget

import cats.Order
import cats.data.NonEmptySet
import scala.collection.immutable.SortedMap
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.consensus.leios.{
  AcquiredFrom,
  AnnouncementFields,
  BytesSize,
  ElId,
  LeiosAcquisition,
  LeiosJobPool,
  StdGen
}
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.given
import xyz.kd5ujc.scarab.consensus.leios.fetch.ElectionFocus
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** Whether the node holds an endorser block's body at a point (`EbFetchState`, ouroboros-consensus
  * ea09ca5b `MiniProtocol/LeiosFetch/Decision.hs:338-356`).
  */
enum EbFetchState derives CanEqual:
  /** Only announced, or named by a certificate. */
  case NoBody

  /** The body is held; the jobs of its closure whose transactions are not yet durably written. A
    * body beyond its point's bounds is held with no job too: it is never written, and nothing more
    * is fetched or emitted for it at this point.
    */
  case BodyAcquired(jobs: LeiosJobPool)

/** The state of one tracked point (`EbState`, `Decision.hs:325-335` at ea09ca5b): the onset of its
  * slot since the system start, if something supplied it, which only the age of what arrives reads;
  * and its fetch state.
  */
final case class EbState(onset: Option[FiniteDuration], fetch: EbFetchState) derives CanEqual

/** The state of the fetch that asks each peer for as much as its budget of bytes allows
  * (`LeiosOutstanding`, `Decision.hs:240-293` at ea09ca5b), over the peers' identifiers `P`:
  *
  *   - `ebState`: every tracked point. Four things add one: the announcement that takes an
  *     election's focus, the node's own forge ([[holdForgedEb]]), a verified certificate
  *     ([[trackCertifiedEb]]) and the start-up seeding ([[BudgetOutstanding.initialized]]); an
  *     offer never does. Each point is fetched on its own, also when another names the same
  *     endorser block, so the ledger's bounds an entry is held to are always those of its slot;
  *   - `elFocus`: the endorser block each election fetches, and whether a certificate names it
  *     ([[ElectionFocus]], `Decision.hs:253-269` at ea09ca5b): a peer is asked for nothing of a
  *     point no election of its slot focuses ([[pointFocus]]);
  *   - `prunedSlot`: the slot everything has been pruned up to;
  *   - `requestedEbPeers`: the peers each point's body was requested of, and `requestedEbsPerPeer`
  *     its inverse, so that cancelling a peer's requests touches only its own;
  *   - `requestedBytesSizePerPeer`: the bytes in flight from each peer, the only bound on what a
  *     peer is asked for;
  *   - `requestedJobsPerPeer`: the jobs each peer has in flight, by point;
  *   - `prng`: the decision loop's generator, which shuffles the job a peer is given.
  */
final case class BudgetOutstanding[P] private[peerbudget] (
    ebState: SortedMap[EbPoint, EbState],
    elFocus: SortedMap[ElId, ElectionFocus],
    prunedSlot: Word64,
    requestedEbPeers: SortedMap[EbPoint, NonEmptySet[P]],
    requestedEbsPerPeer: SortedMap[P, NonEmptySet[EbPoint]],
    requestedBytesSizePerPeer: SortedMap[P, BytesSize],
    requestedJobsPerPeer: SortedMap[P, SortedMap[EbPoint, NonEmptySet[Int]]],
    prng: StdGen
):
  /** `isFocusedPoint` (`Decision.hs:572-575` at ea09ca5b): whether an election in the point's slot
    * is fetching its endorser block.
    */
  def isFocused(point: EbPoint): Boolean = pointFocus(point).isDefined

  /** `pointFocus` (`Decision.hs:579-591` at ea09ca5b), [[ElectionFocus.of]] of the state's own. */
  def pointFocus(point: EbPoint): Option[ElectionFocus] = ElectionFocus.of(elFocus, point)

  /** `acquireEbBody` (`Decision.hs:379-393` at ea09ca5b): the body's write is durable, so it is
    * held at this point, with the jobs the write still leaves to fetch. A point pruned meanwhile is
    * left untracked, and one already held keeps its pool.
    */
  def acquireEbBody(point: EbPoint, jobs: LeiosJobPool): BudgetOutstanding[P] =
    ebState.get(point) match
      case Some(EbState(onset, EbFetchState.NoBody)) =>
        tracked(point, EbState(onset, EbFetchState.BodyAcquired(jobs)))
      case Some(EbState(_, EbFetchState.BodyAcquired(_))) | None => this

  /** `holdForgedEb` (`Decision.hs:403-431` at ea09ca5b): the node's own forge produced this
    * endorser block in this election, and its body and closure are written, so it is held with no
    * job left, and the election focuses it unless another took the focus first. Also the
    * acquisitions not yet emitted at its point: none for an election older than the pruning.
    */
  def holdForgedEb(
      el: ElId,
      h: EbHash,
      size: BytesSize,
      closure: BigInt
  ): (BudgetOutstanding[P], Vector[LeiosAcquisition]) =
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

  /** `recordReferencedPoint` (`Decision.hs:437-446` at ea09ca5b): the point is announced, or named
    * by a verified certificate. A recorded onset is never replaced.
    */
  def recordReferencedPoint(
      point: EbPoint,
      onset: Option[FiniteDuration]
  ): BudgetOutstanding[P] =
    ebState.get(point) match
      case None                       => tracked(point, EbState(onset, EbFetchState.NoBody))
      case Some(EbState(None, fetch)) => tracked(point, EbState(onset, fetch))
      case Some(EbState(Some(_), _))  => this

  /** `focusElectionIfUnfocused` (`Decision.hs:496-500` at ea09ca5b): the first announcement of an
    * election takes its focus, as an announced one; only a certificate overrules it, and no later
    * announcement undoes a certified focus.
    */
  def focusElectionIfUnfocused(el: ElId, h: EbHash): BudgetOutstanding[P] =
    if elFocus.contains(el) then this else focusElection(el, ElectionFocus.Announced(h))

  /** `focusCertifiedEb` (`Decision.hs:514-520` at ea09ca5b): a verified certificate moves its
    * election's focus onto the endorser block it names, as a certified one, also where the election
    * focuses it already, and tracks that endorser block; nothing for an election older than the
    * pruning.
    */
  def focusCertifiedEb(el: ElId, h: EbHash): BudgetOutstanding[P] =
    if isPruned(el.slot) then this
    else trackCertifiedEb(EbPoint(el.slot, h)).focusElection(el, ElectionFocus.Certified(h))

  /** `trackCertifiedEb` (`Decision.hs:536-539` at ea09ca5b): tracked unless too old. */
  def trackCertifiedEb(point: EbPoint): BudgetOutstanding[P] =
    if isPruned(point.slot) then this else recordReferencedPoint(point, None)

  /** `focusElection` (`Decision.hs:561-565` at ea09ca5b): this election fetches this endorser
    * block, whatever it fetched before. Nothing else about what it fetched before changes.
    */
  def focusElection(el: ElId, focus: ElectionFocus): BudgetOutstanding[P] =
    copy(elFocus = elFocus.updated(el, focus))

  /** The pure part of `onNewLeiosAnnouncement` (`MiniProtocol/LeiosFetch/Kernel.hs:486-512` at
    * ea09ca5b): an announcement that takes its election's focus, and is not too old, lists its
    * endorser block as one to fetch. Also whether it did: the decision loop is woken only then.
    */
  def announced(
      fields: AnnouncementFields,
      onset: Option[FiniteDuration]
  ): (BudgetOutstanding[P], Boolean) =
    if isPruned(fields.election.slot) || elFocus.contains(fields.election) then (this, false)
    else
      val next = recordReferencedPoint(fields.point, onset)
        .focusElectionIfUnfocused(fields.election, fields.ebHash)
      (next, true)

  /** `pruneOutstandingToImmTip` (`Decision.hs:608-614` at ea09ca5b): the points and the elections
    * below the immutable tip's slot are dropped.
    */
  def prunedToImmTip(immTip: Word64): BudgetOutstanding[P] =
    val tip = immTip.toBigInt
    copy(
      ebState = ebState.dropWhile((p, _) => p.slot.toBigInt < tip),
      elFocus = elFocus.dropWhile((el, _) => el.slot.toBigInt < tip),
      prunedSlot = if tip > prunedSlot.toBigInt then immTip else prunedSlot
    )

  /** Whether a point or an election of this slot is older than what has been pruned. */
  def isPruned(slot: Word64): Boolean = slot.toBigInt < prunedSlot.toBigInt

  private def tracked(point: EbPoint, st: EbState): BudgetOutstanding[P] =
    copy(ebState = ebState.updated(point, st))

object BudgetOutstanding:
  /** `emptyLeiosOutstanding` (`Decision.hs:300-311` at ea09ca5b): nothing tracked or in flight,
    * pruned up to `prunedSlot`.
    */
  def empty[P: Order](prng: StdGen, prunedSlot: Word64): BudgetOutstanding[P] =
    given Ordering[P] = Order[P].toOrdering
    BudgetOutstanding[P](
      SortedMap.empty,
      SortedMap.empty,
      prunedSlot,
      SortedMap.empty,
      SortedMap.empty,
      SortedMap.empty,
      SortedMap.empty,
      prng
    )

  /** `initializeLeiosOutstanding` (`Decision.hs:479-488` at ea09ca5b): every point whose whole
    * closure the store holds, no older than the immutable tip, is held with nothing left to fetch;
    * everything else is left to fresh announcements, offers and certificates.
    */
  def initialized[P: Order](
      prng: StdGen,
      points: Iterable[EbPoint],
      immTip: Word64
  ): BudgetOutstanding[P] =
    points.foldLeft(empty[P](prng, immTip)) { (o, p) =>
      o.recordReferencedPoint(p, None).acquireEbBody(p, LeiosJobPool.empty)
    }
