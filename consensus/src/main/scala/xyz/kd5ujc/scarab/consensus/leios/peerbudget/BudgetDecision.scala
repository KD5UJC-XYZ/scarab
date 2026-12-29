// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.peerbudget

import cats.Order
import cats.data.{NonEmptyMap, NonEmptySet, NonEmptyVector}
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.consensus.leios.{
  BytesSize,
  EbBounds,
  IsBigLedgerPeer,
  LeiosJob,
  LeiosJobId,
  LeiosJobPool,
  OfferedHalves,
  PeerOffer,
  StdGen
}
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.given
import xyz.kd5ujc.scarab.consensus.leios.fetch.{FetchDecision, FetchRequest, LeiosVotingHorizon}
import xyz.kd5ujc.scarab.protocol.EbPoint
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** What one pass of the decision gives (`leiosFetchLogicIteration`'s result): the new state, the
  * requests to send to each peer and what of each peer's offers to prune ([[OfferPrune.prune]]).
  */
final case class Decided[P](
    outstanding: BudgetOutstanding[P],
    requests: SortedMap[P, NonEmptyVector[FetchRequest]],
    prunes: SortedMap[P, NonEmptyMap[EbPoint, OfferPrune]]
)

/** The decision of what is asked of each peer, one peer after the other, and the bookkeeping of its
  * requests, pure (ouroboros-consensus ea09ca5b `MiniProtocol/LeiosFetch/Decision.hs:620-1217`).
  */
object BudgetDecision:
  /** One pass over the peers' offers (`leiosFetchLogicIteration`, `Decision.hs:814-863` at
    * ea09ca5b): each peer in turn, in the peers' order, is given the bodies and closure jobs of the
    * points some election fetches, until one does not fit in its budget. `forecastEbBounds` gives
    * the ledger's bounds forecast from the immutable tip to a slot, for an offer that brought none.
    * `horizon` is unknown while the node syncs, and then the oldest are fetched first, after those
    * a certificate names.
    */
  def iteration[P: Order, E](
      limits: FetchLimits,
      forecastEbBounds: Word64 => Either[E, EbBounds],
      horizon: Option[LeiosVotingHorizon],
      offerings: collection.Map[P, collection.Map[EbPoint, PeerOffer]],
      bigLedgerPeers: collection.Map[P, IsBigLedgerPeer],
      outstanding: BudgetOutstanding[P]
  ): Decided[P] =
    given Ordering[P] = Order[P].toOrdering
    // the peers in their `Order`, as the reference's `Map` folds them, whatever order the given map
    // keeps
    offerings.toVector
      .sortBy(_._1)
      .foldLeft(Decided(outstanding, SortedMap.empty, SortedMap.empty)) {
        case (Decided(acc, reqs, prunes), (peer, offers)) =>
          val isBig = bigLedgerPeers.getOrElse(peer, IsBigLedgerPeer.NotBigLedgerPeer)
          val walked = assignPeer(limits, forecastEbBounds, horizon, isBig, peer, offers, acc)
          Decided(
            walked.outstanding,
            NonEmptyVector.fromVector(walked.requests).fold(reqs)(reqs.updated(peer, _)),
            NonEmptyMap.fromMap(walked.prunes).fold(prunes)(prunes.updated(peer, _))
          )
      }

  /** `peerBudget` (`Decision.hs:872-880` at ea09ca5b): the peer's cap less what it has in flight.
    */
  def peerBudget[P](
      limits: FetchLimits,
      isBig: IsBigLedgerPeer,
      acc: BudgetOutstanding[P],
      peer: P
  ): Long =
    limits.cap(isBig).toLong - acc.requestedBytesSizePerPeer.getOrElse(peer, BytesSize.zero).toLong

  /** A peer's walk: the state, its requests in the order decided and what of its offers to prune.
    */
  private final case class Walk[P](
      outstanding: BudgetOutstanding[P],
      requests: Vector[FetchRequest],
      prunes: SortedMap[EbPoint, OfferPrune]
  ):
    def pruning(point: EbPoint, prune: OfferPrune): Walk[P] =
      copy(prunes = prunes.updated(point, prune))

  /** What became of one offer: the walk goes on, or a request did not fit in what remains of the
    * peer's cap, which ends it (`WhetherPeerSaturated`, `Decision.hs:1020` at ea09ca5b).
    */
  private enum Step[P]:
    case Continue(walk: Walk[P])
    case Saturated(walk: Walk[P])

  /** Whether a point's slot is past being worth voting on (`stale`, `Decision.hs:916-919` at
    * ea09ca5b). The sum is the reference's, of its `Word64` slots, and wraps at the greatest one,
    * where the fetch of the Leios build compares without wrapping
    * ([[FetchDecision.priorityTiers]]). Only the order points are asked for in depends on it (ADR
    * 0001).
    */
  private def stale(horizon: LeiosVotingHorizon, slot: Word64): Boolean =
    val last = Word64.fromUnsigned((slot.toBigInt + horizon.window.toBigInt).toLong)
    last.toBigInt < horizon.current.toBigInt

  /** `assignPeer` (`Decision.hs:934-1016` at ea09ca5b): the peer's offers of focused points, one
    * tier after the other ([[FetchDecision.tiers]]), each classified until a request does not fit
    * in the peer's budget. The walk ends there rather than going on to smaller ones, so that those
    * cannot keep it waiting. An offer of a point no election focuses is skipped, not pruned.
    */
  private def assignPeer[P: Order, E](
      limits: FetchLimits,
      forecast: Word64 => Either[E, EbBounds],
      horizon: Option[LeiosVotingHorizon],
      isBig: IsBigLedgerPeer,
      peer: P,
      offers: collection.Map[EbPoint, PeerOffer],
      acc: BudgetOutstanding[P]
  ): Walk[P] =
    // in the points' order, as the reference's `Map` lists them, whatever order the given map keeps
    val focused = offers.toVector
      .sortBy(_._1)
      .flatMap((point, offer) => acc.pointFocus(point).map(focus => (point, focus, (point, offer))))
    val (certified, high, low) =
      FetchDecision.tiers(focused)(slot => horizon.exists(stale(_, slot)))
    @scala.annotation.tailrec
    def go(walk: Walk[P], rest: List[(EbPoint, PeerOffer)]): Walk[P] = rest match
      case Nil => walk
      case (point, offer) :: more =>
        classify(limits, forecast, isBig, peer, point, offer, walk) match
          case Step.Saturated(ended) => ended
          case Step.Continue(next)   => go(next, more)
    go(Walk(acc, Vector.empty, SortedMap.empty), (certified ++ high ++ low).toList)

  private def classify[P: Order, E](
      limits: FetchLimits,
      forecast: Word64 => Either[E, EbBounds],
      isBig: IsBigLedgerPeer,
      peer: P,
      point: EbPoint,
      offer: PeerOffer,
      walk: Walk[P]
  ): Step[P] =
    def body(size: BytesSize): Step[P] =
      assignBody(forecast, limits, isBig, peer, point, offer.ebBounds, size, walk.outstanding) match
        case AssignedBody.NotRequested() => Step.Continue(walk)
        case AssignedBody.OverBudget()   => Step.Saturated(walk)
        // only the body half goes: the closure is asked of this peer once the body is held
        case AssignedBody.Requested(next, request) =>
          Step.Continue(
            walk
              .copy(outstanding = next, requests = walk.requests :+ request)
              .pruning(point, OfferPrune.OfferedBody)
          )
    def closure(st: EbState, jobs: LeiosJobPool): Step[P] =
      if jobs.isEmpty then Step.Continue(walk.pruning(point, OfferPrune.Offer))
      else
        val (next, requests, stopped) =
          assignClosure(limits, isBig, peer, point, st, jobs, walk.outstanding)
        val assigned = walk.copy(outstanding = next, requests = walk.requests ++ requests)
        stopped match
          case PickingStopped.Exhausted =>
            Step.Continue(assigned.pruning(point, OfferPrune.Offer))
          case PickingStopped.OverBudget => Step.Saturated(assigned)
    walk.outstanding.ebState.get(point) match
      case None => Step.Continue(walk.pruning(point, OfferPrune.Offer))
      case Some(st @ EbState(_, fetch)) =>
        (fetch, offer.offered) match
          case (EbFetchState.NoBody, OfferedHalves.Body(size))           => body(size)
          case (EbFetchState.NoBody, OfferedHalves.Closure)              => Step.Continue(walk)
          case (EbFetchState.NoBody, OfferedHalves.BodyAndClosure(size)) => body(size)
          case (EbFetchState.BodyAcquired(_), OfferedHalves.Body(_)) =>
            Step.Continue(walk.pruning(point, OfferPrune.OfferedBody))
          case (
                EbFetchState.BodyAcquired(jobs),
                OfferedHalves.Closure | OfferedHalves.BodyAndClosure(_)
              ) =>
            closure(st, jobs)

  /** What [[assignBody]] did (`AssignedBody`, `Decision.hs:1085-1093` at ea09ca5b). */
  private enum AssignedBody[P]:
    case Requested(outstanding: BudgetOutstanding[P], request: FetchRequest.Body)

    /** Not requested, nor would it be with more budget. */
    case NotRequested[P]() extends AssignedBody[P]

    /** Not requested, as it does not fit in what remains of the peer's budget. */
    case OverBudget[P]() extends AssignedBody[P]

  /** `assignBody` (`Decision.hs:1032-1082` at ea09ca5b): request the body at the size the peer
    * offered it at, once per peer and point, if that fits in its budget. An offer with no bounds of
    * its own whose slot is beyond the forecast is left for a later pass.
    */
  private def assignBody[P: Order, E](
      forecast: Word64 => Either[E, EbBounds],
      limits: FetchLimits,
      isBig: IsBigLedgerPeer,
      peer: P,
      point: EbPoint,
      offerBounds: Option[EbBounds],
      size: BytesSize,
      acc: BudgetOutstanding[P]
  ): AssignedBody[P] =
    if acc.requestedEbPeers.get(point).exists(_.contains(peer)) then AssignedBody.NotRequested()
    else
      offerBounds.orElse(forecast(point.slot).toOption) match
        case None => AssignedBody.NotRequested()
        case Some(_) if size.toLong > peerBudget(limits, isBig, acc, peer) =>
          AssignedBody.OverBudget()
        case Some(bounds) =>
          AssignedBody.Requested(
            acc.copy(
              requestedEbPeers = added(acc.requestedEbPeers, point, NonEmptySet.one(peer)),
              requestedEbsPerPeer = added(acc.requestedEbsPerPeer, peer, NonEmptySet.one(point)),
              requestedBytesSizePerPeer = charged(acc.requestedBytesSizePerPeer, peer, size)
            ),
            FetchRequest.Body(point, size, bounds)
          )

  /** Why picking jobs stopped (`WhyPickingStopped`, `Decision.hs:1096-1100` at ea09ca5b). */
  enum PickingStopped derives CanEqual:
    /** Every job left is already in flight from this peer. */
    case Exhausted

    /** The next job does not fit in what remains of the peer's budget. */
    case OverBudget

  /** `assignClosure` (`Decision.hs:1105-1159` at ea09ca5b): give the peer the least-requested jobs
    * it does not have in flight until the next does not fit in its budget or none is left, and
    * which.
    */
  private def assignClosure[P](
      limits: FetchLimits,
      isBig: IsBigLedgerPeer,
      peer: P,
      point: EbPoint,
      st: EbState,
      pool: LeiosJobPool,
      acc: BudgetOutstanding[P]
  ): (BudgetOutstanding[P], Vector[FetchRequest], PickingStopped) =
    val perPeer =
      acc.requestedJobsPerPeer.getOrElse(peer, SortedMap.empty[EbPoint, NonEmptySet[Int]])
    val inflight = perPeer.get(point).fold(SortedSet.empty[Int])(_.toSortedSet)
    val (picked, left, prng, stopped) =
      pickJobs(acc.prng, inflight, pool, peerBudget(limits, isBig, acc, peer))
    NonEmptyVector.fromVector(picked).fold((acc, Vector.empty[FetchRequest], stopped)) { nePicked =>
      val ids = NonEmptySet.of(nePicked.head._1.toInt, nePicked.tail.map(_._1.toInt)*)
      val next = acc.copy(
        ebState = acc.ebState.updated(point, st.copy(fetch = EbFetchState.BodyAcquired(left))),
        requestedJobsPerPeer = acc.requestedJobsPerPeer.updated(peer, added(perPeer, point, ids)),
        requestedBytesSizePerPeer = charged(
          acc.requestedBytesSizePerPeer,
          peer,
          nePicked.foldLeft(BytesSize.zero)(_ + _._2.bytes)
        ),
        prng = prng
      )
      (next, batchTxsRequests(limits, point, nePicked), stopped)
    }

  /** `pickJobs` (`Decision.hs:1167-1189` at ea09ca5b): least-requested jobs not excluded until the
    * next one drawn does not fit in the budget or none is left, and which. A draw that does not fit
    * is undone, the generator's included.
    */
  def pickJobs(
      prng: StdGen,
      inflight: SortedSet[Int],
      pool: LeiosJobPool,
      budget: Long
  ): (Vector[(LeiosJobId, LeiosJob)], LeiosJobPool, StdGen, PickingStopped) =
    @scala.annotation.tailrec
    def go(
        g: StdGen,
        excluded: SortedSet[Int],
        p: LeiosJobPool,
        left: Long,
        acc: Vector[(LeiosJobId, LeiosJob)]
    ): (Vector[(LeiosJobId, LeiosJob)], LeiosJobPool, StdGen, PickingStopped) =
      p.pickLeastRequestedExcept(g, excluded) match
        case None => (acc, p, g, PickingStopped.Exhausted)
        case Some((_, job, _, _)) if job.bytes.toLong > left =>
          (acc, p, g, PickingStopped.OverBudget)
        case Some((id, job, p2, g2)) =>
          go(g2, excluded + id.toInt, p2, left - job.bytes.toLong, acc :+ (id -> job))
    go(prng, inflight, pool, budget, Vector.empty)

  /** `batchTxsRequests` (`Decision.hs:1196-1217` at ea09ca5b): the picked jobs, in order, cut into
    * requests of at most `maxRequest`; a job above it forms a request of its own.
    */
  def batchTxsRequests(
      limits: FetchLimits,
      point: EbPoint,
      picked: NonEmptyVector[(LeiosJobId, LeiosJob)]
  ): Vector[FetchRequest] =
    val cap = limits.maxRequest.toLong
    def flush(batch: NonEmptyVector[(LeiosJobId, LeiosJob)]): FetchRequest =
      FetchRequest.Transactions(
        point,
        NonEmptyMap.of(
          batch.head._1.toInt -> batch.head._2,
          batch.tail.map((i, j) => i.toInt -> j)*
        )
      )
    val (done, current, _) =
      picked.tail.foldLeft(
        (
          Vector.empty[FetchRequest],
          NonEmptyVector.one(picked.head),
          picked.head._2.bytes.toLong
        )
      ) { case ((done, batch, bytes), j) =>
        if bytes + j._2.bytes.toLong > cap then
          (done :+ flush(batch), NonEmptyVector.one(j), j._2.bytes.toLong)
        else (done, batch :+ j, bytes + j._2.bytes.toLong)
      }
    done :+ flush(current)

  /** `removePeerFromOutstanding` (`Decision.hs:630-659` at ea09ca5b): the peer is gone: its budget,
    * its body requests and its jobs in flight are released, so others may be asked for them.
    */
  def removePeer[P](peer: P, o: BudgetOutstanding[P]): BudgetOutstanding[P] =
    o.copy(
      requestedBytesSizePerPeer = o.requestedBytesSizePerPeer - peer,
      requestedEbPeers = o.requestedEbsPerPeer
        .get(peer)
        .fold(o.requestedEbPeers)(_.foldLeft(o.requestedEbPeers)(removed(_, _, peer))),
      requestedEbsPerPeer = o.requestedEbsPerPeer - peer,
      requestedJobsPerPeer = o.requestedJobsPerPeer - peer,
      ebState = o.requestedJobsPerPeer
        .get(peer)
        .fold(o.ebState)(_.foldLeft(o.ebState) { case (states, (point, ids)) =>
          onPool(states, point)(p => ids.foldLeft(p)((q, i) => q.unpick(LeiosJobId(i))))
        })
    )

  /** `refundEbRequest` (`Decision.hs:671-688` at ea09ca5b): a body arrived; the peer's bytes for it
    * and its request are released, if the peer is still tracked (a peer removed in bulk was
    * refunded already).
    */
  def refundEbRequest[P](
      peer: P,
      point: EbPoint,
      size: BytesSize,
      o: BudgetOutstanding[P]
  ): BudgetOutstanding[P] =
    if !o.requestedBytesSizePerPeer.contains(peer) then o
    else
      o.copy(
        requestedBytesSizePerPeer = refunded(o.requestedBytesSizePerPeer, peer, size),
        requestedEbPeers = removed(o.requestedEbPeers, point, peer),
        requestedEbsPerPeer = removed(o.requestedEbsPerPeer, peer, point)
      )

  /** `refundTxRequest` (`Decision.hs:694-706` at ea09ca5b): transactions arrived; their bytes are
    * released, if the peer is still tracked.
    */
  def refundTxRequest[P](peer: P, size: BytesSize, o: BudgetOutstanding[P]): BudgetOutstanding[P] =
    if !o.requestedBytesSizePerPeer.contains(peer) then o
    else o.copy(requestedBytesSizePerPeer = refunded(o.requestedBytesSizePerPeer, peer, size))

  /** `completeTxRequest` (`Decision.hs:712-735` at ea09ca5b): the request's jobs are fetched, gone
    * from the point's pool for every peer and from the peer's jobs in flight.
    */
  def completeTxRequest[P](
      peer: P,
      request: FetchRequest.Transactions,
      o: BudgetOutstanding[P]
  ): BudgetOutstanding[P] =
    val ids = request.jobs.keys
    o.copy(
      ebState =
        onPool(o.ebState, request.point)(p => ids.foldLeft(p)((q, i) => q.complete(LeiosJobId(i)))),
      requestedJobsPerPeer =
        o.requestedJobsPerPeer.get(peer).fold(o.requestedJobsPerPeer) { perPeer =>
          val inner = perPeer.get(request.point).fold(perPeer) { held =>
            NonEmptySet
              .fromSet(held.toSortedSet -- ids.toSortedSet)
              .fold(perPeer - request.point)(perPeer.updated(request.point, _))
          }
          if inner.isEmpty then o.requestedJobsPerPeer - peer
          else o.requestedJobsPerPeer.updated(peer, inner)
        }
    )

  /** The `pendingJobs` of `processLeiosBlockTxs` (`Client/Replies.hs:654-660` at ea09ca5b): the
    * request's jobs still in the point's pool, which alone are hashed and ingested; none where the
    * body is not held there.
    */
  def pendingJobs[P](
      request: FetchRequest.Transactions,
      o: BudgetOutstanding[P]
  ): SortedMap[Int, LeiosJob] =
    o.ebState.get(request.point).map(_.fetch) match
      case Some(EbFetchState.BodyAcquired(jobs)) =>
        jobs.restrictToPending(request.jobs.toSortedMap)
      case Some(EbFetchState.NoBody) | None => SortedMap.empty

  /** The point's pool changed by `f`, where the body is held. */
  private def onPool(states: SortedMap[EbPoint, EbState], point: EbPoint)(
      f: LeiosJobPool => LeiosJobPool
  ): SortedMap[EbPoint, EbState] =
    states.get(point) match
      case Some(EbState(onset, EbFetchState.BodyAcquired(jobs))) =>
        states.updated(point, EbState(onset, EbFetchState.BodyAcquired(f(jobs))))
      case Some(EbState(_, EbFetchState.NoBody)) | None => states

  private def added[K, V](
      m: SortedMap[K, NonEmptySet[V]],
      key: K,
      values: NonEmptySet[V]
  ): SortedMap[K, NonEmptySet[V]] =
    m.updated(key, m.get(key).fold(values)(_ | values))

  private def removed[K, V](
      m: SortedMap[K, NonEmptySet[V]],
      key: K,
      value: V
  ): SortedMap[K, NonEmptySet[V]] =
    m.get(key).fold(m) { values =>
      NonEmptySet.fromSet(values.toSortedSet - value).fold(m - key)(m.updated(key, _))
    }

  private def charged[P](
      m: SortedMap[P, BytesSize],
      peer: P,
      size: BytesSize
  ): SortedMap[P, BytesSize] =
    m.updated(peer, m.getOrElse(peer, BytesSize.zero) + size)

  private def refunded[P](
      m: SortedMap[P, BytesSize],
      peer: P,
      size: BytesSize
  ): SortedMap[P, BytesSize] =
    m.get(peer).fold(m) { x =>
      val left = x - size
      if left == BytesSize.zero then m - peer else m.updated(peer, left)
    }
