// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.Order
import cats.data.NonEmptySet
import scala.collection.immutable.{SortedMap, SortedSet}
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.consensus.leios.{
  BytesSize,
  ElId,
  ElectionFocus,
  LeiosJobId,
  LeiosJobPool,
  StdGen
}
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.given
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** What of a point's acquisition the node had emitted when its own forge produced the endorser
  * block there: another node can announce the same point, and be asked for it, before this node's
  * forge finishes (`AlreadyEmitted`, ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/Decision.hs:305-320`).
  */
enum AlreadyEmitted derives CanEqual:
  case Nothing

  /** The body's acquisition. */
  case Body

  /** Both, or neither for a body beyond the point's bounds, which is never emitted. */
  case BodyAndClosure

/** How far the fetching of one endorser block is (`EbFetchState`, `Decision.hs:271-303` at
  * ee9649b0).
  */
enum EbProgress derives CanEqual:
  /** Only announced, or named by a certificate. */
  case NoBody

  /** The node's own forge produced it, and its body and closure are being written: nothing is
    * requested here and every reply for it is discarded. Only the forge's writes end it, with the
    * whole closure held ([[FetchOutstanding.settleReceivingFromForge]]) or without
    * ([[FetchOutstanding.retireReceivingFromForge]]).
    */
  case ReceivingFromForge(emitted: AlreadyEmitted)

  /** The body is held, with the jobs whose transactions are not yet durably written. No job left
    * does not say that the closure is held: a body beyond its bounds, and a target the store
    * reports unavailable, end here too.
    */
  case BodyAcquired(jobs: LeiosJobPool)

/** One tracked point: the onset of its slot, if something supplied it, and its progress (`EbState`,
  * `Decision.hs:258-268` at ee9649b0).
  */
final case class TrackedEb(onset: Option[FiniteDuration], progress: EbProgress) derives CanEqual

/** What the fetch clients share about what is wanted (`LeiosOutstanding`, `Decision.hs:178-229` at
  * ee9649b0). What each peer owes is not here but in the [[RuntimeState]].
  *
  * @param ebState
  *   every tracked point. An announcement that takes its election's focus, the node's own forge, a
  *   verified certificate and the start-up seeding add one; an offer never does. Each point is
  *   fetched on its own, also where another names the same endorser block
  * @param elFocus
  *   the endorser block each election fetches: nothing is asked about a point no election of its
  *   slot focuses
  * @param prunedSlot
  *   the slot both have been pruned up to
  * @param requestedJobs
  *   the jobs each peer has in flight, by point: what its disconnection gives back to the pools
  * @param coverage
  *   where the transactions of each closure came from
  * @param prng
  *   the generator the jobs given to a peer are drawn with
  */
final case class FetchOutstanding[P] private[fetch] (
    ebState: SortedMap[EbPoint, TrackedEb],
    elFocus: SortedMap[ElId, ElectionFocus],
    prunedSlot: Word64,
    requestedJobs: SortedMap[P, SortedMap[EbPoint, NonEmptySet[Int]]],
    coverage: SortedMap[EbPoint, ClosureCoverage],
    prng: StdGen
) derives CanEqual:

  /** `acquireEbBody` (`Decision.hs:335-359` at ee9649b0): the body's write is durable, and leaves
    * these jobs. A point pruned meanwhile stays untracked, one the forge is writing is the forge's
    * to settle, and one already held keeps its pool.
    */
  def acquireEbBody(point: EbPoint, jobs: LeiosJobPool): FetchOutstanding[P] =
    tracking(point) {
      case EbProgress.NoBody => EbProgress.BodyAcquired(jobs)
      case other             => other
    }

  /** `markReceivingFromForge` (`Decision.hs:361-384` at ee9649b0): the node's own forge produced
    * the endorser block at this point, so nothing is fetched there, whatever it was in. A point
    * another forge of this node marked stays as it is. A forged endorser block has no onset: its
    * age says nothing about diffusion.
    */
  def markReceivingFromForge(point: EbPoint): FetchOutstanding[P] =
    import AlreadyEmitted.*
    val marked = ebState.get(point) match
      case None => TrackedEb(None, EbProgress.ReceivingFromForge(Nothing))
      case Some(tracked) =>
        tracked.copy(progress = tracked.progress match
          case EbProgress.NoBody                          => EbProgress.ReceivingFromForge(Nothing)
          case written @ EbProgress.ReceivingFromForge(_) => written
          // No job left means both were emitted, but for a body beyond its bounds, which the
          // node's own forge does not produce.
          case EbProgress.BodyAcquired(jobs) =>
            EbProgress.ReceivingFromForge(if jobs.isEmpty then BodyAndClosure else Body))
    copy(ebState = ebState.updated(point, marked))

  /** `settleReceivingFromForge` (`Decision.hs:386-401` at ee9649b0): the forge's writes at this
    * point are durable, so it is held with no job left. Also what had been emitted of it, none if
    * the point is not the forge's to settle any more: another forge's writes settled it first, or
    * it was pruned.
    */
  def settleReceivingFromForge(point: EbPoint): (FetchOutstanding[P], Option[AlreadyEmitted]) =
    ebState.get(point) match
      case Some(TrackedEb(onset, EbProgress.ReceivingFromForge(emitted))) =>
        (
          copy(ebState =
            ebState.updated(point, TrackedEb(onset, EbProgress.BodyAcquired(LeiosJobPool.empty)))
          ),
          Some(emitted)
        )
      case _ => (this, None)

  /** `retireReceivingFromForge` (`Decision.hs:403-413` at ee9649b0): the forge's own write reports
    * its target unavailable, so nothing more is fetched there and nothing of it is emitted.
    */
  def retireReceivingFromForge(point: EbPoint): FetchOutstanding[P] =
    tracking(point)(_ => EbProgress.BodyAcquired(LeiosJobPool.empty)).abandonClosure(point)

  /** `recordReferencedPoint` (`Decision.hs:415-428` at ee9649b0): the point is announced, or named
    * by a verified certificate. A recorded onset is never replaced.
    */
  def recordReferencedPoint(
      point: EbPoint,
      onset: Option[FiniteDuration]
  ): FetchOutstanding[P] =
    copy(ebState =
      ebState.updated(
        point,
        ebState
          .get(point)
          .fold(TrackedEb(onset, EbProgress.NoBody))(eb => eb.copy(onset = eb.onset.orElse(onset)))
      )
    )

  /** `focusElectionIfUnfocused` (`Decision.hs:472-482` at ee9649b0): the first announcement of an
    * election takes its focus; only a certificate overrules it.
    */
  def focusElectionIfUnfocused(el: ElId, hash: EbHash): FetchOutstanding[P] =
    if elFocus.contains(el) then this else focusElection(el, ElectionFocus.Announced(hash))

  /** `focusCertifiedEb` (`Decision.hs:484-502` at ee9649b0): a verified certificate moves its
    * election's focus onto the endorser block it names, and tracks it; nothing for an election
    * older than the pruning.
    */
  def focusCertifiedEb(el: ElId, hash: EbHash): FetchOutstanding[P] =
    if isPruned(el.slot) then this
    else trackCertifiedEb(EbPoint(el.slot, hash)).focusElection(el, ElectionFocus.Certified(hash))

  /** `trackCertifiedEb` (`Decision.hs:504-521` at ee9649b0): tracked unless too old. */
  def trackCertifiedEb(point: EbPoint): FetchOutstanding[P] =
    if isPruned(point.slot) then this else recordReferencedPoint(point, None)

  /** `focusElection` (`Decision.hs:523-542` at ee9649b0): this election fetches this endorser
    * block. What it fetched before is only asked for no more: a body held stays held.
    */
  def focusElection(el: ElId, focus: ElectionFocus): FetchOutstanding[P] =
    copy(elFocus = elFocus.updated(el, focus))

  /** `isFocusedPoint` (`Decision.hs:544-552` at ee9649b0). */
  def isFocused(point: EbPoint): Boolean = pointFocus(point).isDefined

  /** `pointFocus` (`Decision.hs:554-568` at ee9649b0). */
  def pointFocus(point: EbPoint): Option[ElectionFocus] = ElectionFocus.of(elFocus, point)

  /** `pruneOutstandingToImmTip` (`Decision.hs:579-592` at ee9649b0): what is below the immutable
    * tip's slot is dropped. Points and elections order by slot first.
    */
  def prunedToImmTip(immTip: Word64): FetchOutstanding[P] =
    val tip = immTip.toBigInt
    copy(
      ebState = ebState.dropWhile((point, _) => point.slot.toBigInt < tip),
      elFocus = elFocus.dropWhile((el, _) => el.slot.toBigInt < tip),
      coverage = coverage.dropWhile((point, _) => point.slot.toBigInt < tip),
      prunedSlot = if tip > prunedSlot.toBigInt then immTip else prunedSlot
    )

  /** `removePeerFromOutstanding` (`Decision.hs:598-624` at ee9649b0): the peer's jobs in flight are
    * given back to their pools, once. Its leases and its pending work are the runtime's.
    */
  def removePeer(peer: P): FetchOutstanding[P] =
    requestedJobs
      .getOrElse(peer, SortedMap.empty[EbPoint, NonEmptySet[Int]])
      .foldLeft(copy(requestedJobs = requestedJobs - peer)) { case (rest, (point, ids)) =>
        rest.jobsAt(point)(ids.foldLeft(_)((pool, id) => pool.unpick(LeiosJobId(id))))
      }

  /** `settleTxRequest` (`Decision.hs:626-666` at ee9649b0): a job is complete, for every peer, only
    * if each of its transactions is `confirmed`. Any other can be asked for again, with one request
    * fewer in flight if this peer still owns it: one that disconnected has given it back already.
    * The request's jobs all leave the peer's in flight.
    */
  def settleTxRequest(
      peer: P,
      request: FetchRequest.Transactions,
      confirmed: SortedSet[Int]
  ): FetchOutstanding[P] =
    val point = request.point
    val (complete, partial) =
      request.jobs.toSortedMap.partition((_, job) => job.offsets.toSortedSet.subsetOf(confirmed))
    val held = requestedJobs.getOrElse(peer, SortedMap.empty[EbPoint, NonEmptySet[Int]])
    val owned = held.get(point).fold(SortedSet.empty[Int])(_.toSortedSet)
    val left = NonEmptySet
      .fromSet(owned -- request.jobs.keys.toSortedSet)
      .fold(held - point)(held.updated(point, _))
    jobsAt(point)(pool =>
      partial.keySet
        .intersect(owned)
        .foldLeft(complete.keySet.foldLeft(pool)((p, id) => p.complete(LeiosJobId(id))))((p, id) =>
          p.unpick(LeiosJobId(id))
        )
    ).copy(requestedJobs =
      if left.isEmpty then requestedJobs - peer else requestedJobs.updated(peer, left)
    )

  /** `abandonClosure` (`Decision.hs:668-682` at ee9649b0): no more of the closure is fetched at a
    * point whose body is held, though jobs of it remain, as no peer can complete it.
    */
  def abandonClosure(point: EbPoint): FetchOutstanding[P] =
    jobsAt(point)(_ => LeiosJobPool.empty).copy(coverage = coverage - point)

  /** `retireUnavailable` (`Client/Replies.hs:1191-1195` at ee9649b0): the store has let the point
    * go for good, so nothing more is fetched there, and what was counted of its closure is dropped.
    */
  def retireUnavailable(point: EbPoint): FetchOutstanding[P] =
    acquireEbBody(point, LeiosJobPool.empty).abandonClosure(point)

  /** `withInitialCoverage` (`Client/Replies.hs:1255-1262` at ee9649b0): the closure of `total`
    * bytes is received from here on, `held` of them there already.
    */
  def beginCoverage(point: EbPoint, total: Word64, held: Word64): FetchOutstanding[P] =
    copy(coverage = coverage.updatedWith(point)(_ => ClosureCoverage.begin(total, held)))

  /** The coverage of a closure the node's own forge wrote, unless a peer's body began one
    * (`settleForgedEb`, `Client/Replies.hs:900-909` at ee9649b0).
    */
  def beginForgedCoverage(point: EbPoint, total: Word64): FetchOutstanding[P] =
    copy(coverage = coverage.updatedWith(point)(_.orElse(Some(ClosureCoverage.beginForged(total)))))

  /** The transactions of an answer the store confirmed, counted once where the body is held
    * (`settleTxs`, `Client/Replies.hs:1140-1146` at ee9649b0).
    */
  def confirmCoverage(point: EbPoint, stored: SortedMap[Int, BytesSize]): FetchOutstanding[P] =
    ebState.get(point).map(_.progress) match
      case Some(EbProgress.BodyAcquired(_)) =>
        copy(coverage = coverage.updatedWith(point)(_.flatMap(_.confirm(stored))))
      case Some(EbProgress.NoBody | EbProgress.ReceivingFromForge(_)) | None => this

  /** `finishPointCoverage` (`Client/Replies.hs:1264-1271` at ee9649b0): the summary of the closure,
    * now complete, given once.
    */
  def finishCoverage(
      point: EbPoint,
      completion: ClosureCompletion
  ): (FetchOutstanding[P], Option[ClosureSummary]) =
    coverage
      .get(point)
      .flatMap(_.finish(completion))
      .fold((this, None))((summary, done) =>
        (copy(coverage = coverage.updated(point, done)), Some(summary))
      )

  /** `workStillNeeded` (`Decision.hs:727-735` at ee9649b0): whether the work would be fetched now,
    * whoever was asked for it.
    */
  def stillNeeds(work: Work[EbPoint]): Boolean =
    isFocused(work.point) && ((work, ebState.get(work.point).map(_.progress)) match
      case (Work.Body(_), Some(EbProgress.NoBody))                => true
      case (Work.Job(_, id), Some(EbProgress.BodyAcquired(jobs))) => jobs.lookup(id).isDefined
      case _                                                      => false)

  /** Whether the pruning has passed the slot. */
  def isPruned(slot: Word64): Boolean = slot.toBigInt < prunedSlot.toBigInt

  /** The progress at the point changed by `f`, if it is tracked. */
  private def tracking(point: EbPoint)(f: EbProgress => EbProgress): FetchOutstanding[P] =
    ebState
      .get(point)
      .fold(this)(eb => copy(ebState = ebState.updated(point, eb.copy(progress = f(eb.progress)))))

  /** The jobs at the point changed by `f`, where the body is held. */
  private def jobsAt(point: EbPoint)(f: LeiosJobPool => LeiosJobPool): FetchOutstanding[P] =
    tracking(point) {
      case EbProgress.BodyAcquired(jobs) => EbProgress.BodyAcquired(f(jobs))
      case other                         => other
    }

object FetchOutstanding:
  /** `emptyLeiosOutstanding` (`Decision.hs:231-245` at ee9649b0): nothing tracked, pruned up to
    * `prunedSlot`.
    */
  def empty[P: Order](prng: StdGen, prunedSlot: Word64): FetchOutstanding[P] =
    given Ordering[P] = Order[P].toOrdering
    FetchOutstanding[P](
      SortedMap.empty,
      SortedMap.empty,
      prunedSlot,
      SortedMap.empty,
      SortedMap.empty,
      prng
    )

  /** `initializeLeiosOutstanding` (`Decision.hs:430-470` at ee9649b0): the points whose whole
    * closure the store holds, no older than the immutable tip, are held with nothing to fetch.
    */
  def initialized[P: Order](
      prng: StdGen,
      points: Iterable[EbPoint],
      immTip: Word64
  ): FetchOutstanding[P] =
    points.foldLeft(empty[P](prng, immTip))((out, point) =>
      out.recordReferencedPoint(point, None).acquireEbBody(point, LeiosJobPool.empty)
    )

  /** `newLeiosJobPool` (`Decision.hs:327-333` at ee9649b0): the jobs that fetch these missing
    * transactions, by offset.
    */
  def jobPool(
      config: FetchConfig,
      misses: collection.Map[Int, (LeiosTxHash, BytesSize)]
  ): LeiosJobPool = LeiosJobPool.of(config.jobTarget, config.jobTransactions, misses)
