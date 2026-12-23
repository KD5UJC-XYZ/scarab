// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.Order
import cats.data.{NonEmptyMap, NonEmptySet, NonEmptyVector}
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.consensus.leios.fetch.Work
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

import LeiosOrders.given

/** Why an answer to a transactions request is not one an honest peer sends
  * (`ExnLeiosBlockTxsWrongCount` and `ExnLeiosBlockTxsJobMismatch`,
  * `MiniProtocol/LeiosFetch/Client/Replies.hs` of ouroboros-consensus d6856cd1); it costs the peer
  * its connection.
  */
enum LeiosTxsReplyFault extends DomainError:
  /** Not as many transactions arrived as were requested. */
  case WrongCount(requested: Int, arrived: Int)

  /** The job's transactions are of another total size than the job's (`JobBytesSizeMismatch`). */
  case JobByteSizeMismatch(job: LeiosJobId)

  /** The job's transactions are not the ones, at the sizes, the job commits to
    * (`JobCommitmentMismatch`).
    */
  case JobCommitmentMismatch(job: LeiosJobId)

/** What one pass of the decision gives (`leiosFetchLogicIteration`'s result): the new state, the
  * requests to send to each peer and what of each peer's offers to prune ([[OfferPrune.prune]]).
  */
final case class LeiosFetchDecision[P](
    outstanding: LeiosOutstanding[P],
    requests: SortedMap[P, NonEmptyVector[LeiosFetchRequest]],
    prunes: SortedMap[P, NonEmptyMap[EbPoint, OfferPrune]]
)

/** How far back a point is still worth voting on, with the current slot (the horizon of
  * `leiosFetchLogicIteration`, `Decision.hs:796-800` at ouroboros-consensus d6856cd1): `window` is
  * `3 * L_hdr + L_vote + L_diff` in slots, as of the ledger at `current`.
  */
final case class LeiosVotingHorizon(current: Word64, window: Word64) derives CanEqual

/** The Leios fetch decision and its bookkeeping, pure
  * (`MiniProtocol/LeiosFetch/Decision.hs:595-1180` and the checks of `Client/Replies.hs` at
  * ouroboros-consensus d6856cd1).
  */
object LeiosFetchLogic:
  /** One pass over the peers' offers (`leiosFetchLogicIteration`, `Decision.hs:785-834` at
    * d6856cd1): each peer in turn, in the peers' order, is given the bodies and closure jobs of the
    * points some election fetches, until one does not fit in its budget. `forecastEbBounds` gives
    * the ledger's bounds forecast from the immutable tip to a slot, for an offer that brought none.
    * `horizon` is unknown while the node syncs, and then the oldest are fetched first, after those
    * a certificate names.
    */
  def iteration[P: Order, E](
      env: LeiosFetchStaticEnv,
      forecastEbBounds: Word64 => Either[E, EbBounds],
      horizon: Option[LeiosVotingHorizon],
      offerings: collection.Map[P, collection.Map[EbPoint, PeerOffer]],
      bigLedgerPeers: collection.Map[P, IsBigLedgerPeer],
      outstanding: LeiosOutstanding[P],
      writes: LocalWrites
  ): LeiosFetchDecision[P] =
    given Ordering[P] = Order[P].toOrdering
    // the peers in their `Order`, as the reference's `Map` folds them, whatever order the given map
    // keeps
    offerings.toVector
      .sortBy(_._1)
      .foldLeft(LeiosFetchDecision(outstanding, SortedMap.empty, SortedMap.empty)) {
        case (LeiosFetchDecision(acc, reqs, prunes), (peer, offers)) =>
          val isBig = bigLedgerPeers.getOrElse(peer, IsBigLedgerPeer.NotBigLedgerPeer)
          val walked = assignPeer(env, forecastEbBounds, horizon, writes, isBig, peer, offers, acc)
          LeiosFetchDecision(
            walked.outstanding,
            NonEmptyVector.fromVector(walked.requests).fold(reqs)(reqs.updated(peer, _)),
            NonEmptyMap.fromMap(walked.prunes).fold(prunes)(prunes.updated(peer, _))
          )
      }

  /** `peerBudget` (`Decision.hs:843-851` at d6856cd1): the peer's cap less what it has in flight.
    */
  def peerBudget[P](
      env: LeiosFetchStaticEnv,
      isBig: IsBigLedgerPeer,
      acc: LeiosOutstanding[P],
      peer: P
  ): Long =
    val cap = isBig match
      case IsBigLedgerPeer.BigLedgerPeer    => env.maxRequestedBytesSizePerBigLedgerPeer
      case IsBigLedgerPeer.NotBigLedgerPeer => env.maxRequestedBytesSizePerPeer
    cap.toLong - acc.requestedBytesSizePerPeer.getOrElse(peer, BytesSize.zero).toLong

  /** `fetchPriorityTiers` (`Decision.hs:706-725` at ee9649b0), in the order they are fetched: the
    * points a verified certificate names, oldest first, as no block certifying one can be selected
    * until the node holds its closure; then those still worth voting on, oldest first; then the
    * rest, freshest first. While the horizon is unknown every uncertified point is in the second
    * tier. A point is stale if its slot plus the window is before the current slot, the sum not
    * wrapping at the greatest slot. The sorts are stable, over the order the offers are given in.
    */
  def priorityTiers[V](
      horizon: Option[LeiosVotingHorizon],
      offers: Vector[(EbPoint, ElectionFocus, V)]
  ): (Vector[V], Vector[V], Vector[V]) =
    def slotOf(offer: (EbPoint, ElectionFocus, V)): BigInt = offer._1.slot.toBigInt
    def stale(slot: BigInt): Boolean =
      horizon.exists(h => slot + h.window.toBigInt < h.current.toBigInt)
    val (certified, uncertified) = offers.partition((_, focus, _) =>
      focus match
        case ElectionFocus.Certified(_) => true
        case ElectionFocus.Announced(_) => false
    )
    val (low, high) = uncertified.partition(offer => stale(slotOf(offer)))
    (
      certified.sortBy(slotOf).map(_._3),
      high.sortBy(slotOf).map(_._3),
      low.sortBy(slotOf)(using Ordering[BigInt].reverse).map(_._3)
    )

  /** A peer's walk: the state, its requests in the order decided and what of its offers to prune.
    */
  private final case class Walk[P](
      outstanding: LeiosOutstanding[P],
      requests: Vector[LeiosFetchRequest],
      prunes: SortedMap[EbPoint, OfferPrune]
  ):
    def pruning(point: EbPoint, prune: OfferPrune): Walk[P] =
      copy(prunes = prunes.updated(point, prune))

  /** What became of one offer: the walk goes on, or a request did not fit in what remains of the
    * peer's cap, which ends it (`WhetherPeerSaturated`, `Decision.hs:983` at d6856cd1).
    */
  private enum Step[P]:
    case Continue(walk: Walk[P])
    case Saturated(walk: Walk[P])

  /** `assignPeer` (`Decision.hs:897-979` at d6856cd1): the peer's offers of focused points, one
    * tier after the other ([[priorityTiers]], three of them as `orderedOffers` has at ee9649b0,
    * `:883-892`), each classified until a request does not fit in the peer's budget. The walk ends
    * there rather than going on to smaller ones, so that those cannot keep it waiting. An offer of
    * a point no election focuses is skipped, not pruned.
    */
  private def assignPeer[P: Order, E](
      env: LeiosFetchStaticEnv,
      forecast: Word64 => Either[E, EbBounds],
      horizon: Option[LeiosVotingHorizon],
      writes: LocalWrites,
      isBig: IsBigLedgerPeer,
      peer: P,
      offers: collection.Map[EbPoint, PeerOffer],
      acc: LeiosOutstanding[P]
  ): Walk[P] =
    // in the points' order, as the reference's `Map` lists them, whatever order the given map keeps
    val focused = offers.toVector
      .sortBy(_._1)
      .flatMap((point, offer) => acc.pointFocus(point).map(focus => (point, focus, (point, offer))))
    val (certified, high, low) = priorityTiers(horizon, focused)
    @scala.annotation.tailrec
    def go(walk: Walk[P], rest: List[(EbPoint, PeerOffer)]): Walk[P] = rest match
      case Nil => walk
      case (point, offer) :: more =>
        classify(env, forecast, writes, isBig, peer, point, offer, walk) match
          case Step.Saturated(ended) => ended
          case Step.Continue(next)   => go(next, more)
    go(Walk(acc, Vector.empty, SortedMap.empty), (certified ++ high ++ low).toList)

  private def classify[P: Order, E](
      env: LeiosFetchStaticEnv,
      forecast: Word64 => Either[E, EbBounds],
      writes: LocalWrites,
      isBig: IsBigLedgerPeer,
      peer: P,
      point: EbPoint,
      offer: PeerOffer,
      walk: Walk[P]
  ): Step[P] =
    def body(size: BytesSize): Step[P] =
      if writes.owns(Work.Body(point)) then Step.Continue(walk) else wantedBody(size)
    def wantedBody(size: BytesSize): Step[P] =
      assignBody(forecast, env, isBig, peer, point, offer.ebBounds, size, walk.outstanding) match
        case AssignedBody.NotRequested() => Step.Continue(walk)
        case AssignedBody.OverBudget()   => Step.Saturated(walk)
        // the offer is kept until the body is held, as rc-2026w51 reads every source's offer at each
        // pass (`Decision.hs:816-854` at ee9649b0): while the request is in flight it is not asked
        // of this peer again, and a body nobody took in is
        case AssignedBody.Requested(next, request) =>
          Step.Continue(walk.copy(outstanding = next, requests = walk.requests :+ request))
    def closure(st: EbState, jobs: LeiosJobPool): Step[P] =
      if jobs.isEmpty then Step.Continue(walk.pruning(point, OfferPrune.Offer))
      else if writes.forging.contains(point) then Step.Continue(walk)
      else
        val (next, requests, stopped) =
          assignClosure(env, writes, isBig, peer, point, st, jobs, walk.outstanding)
        val assigned = walk.copy(outstanding = next, requests = walk.requests ++ requests)
        // the offer is kept while jobs remain, as rc-2026w51 reads every source's offer at each
        // pass (`Decision.hs:816-854` at ee9649b0): a job a write did not confirm goes back to the
        // pool, and is asked of this peer again
        stopped match
          case PickingStopped.Exhausted  => Step.Continue(assigned)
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

  /** What [[assignBody]] did (`AssignedBody`, `Decision.hs:1048-1056` at d6856cd1). */
  private enum AssignedBody[P]:
    case Requested(outstanding: LeiosOutstanding[P], request: LeiosFetchRequest.Block)

    /** Not requested, nor would it be with more budget. */
    case NotRequested[P]() extends AssignedBody[P]

    /** Not requested, as it does not fit in what remains of the peer's budget. */
    case OverBudget[P]() extends AssignedBody[P]

  /** `assignBody` (`Decision.hs:995-1045` at d6856cd1): request the body at the size the peer
    * offered it at, unless a request of it from this peer is in flight, if that fits in its budget.
    * An offer with no bounds of its own whose slot is beyond the forecast is left for a later pass.
    */
  private def assignBody[P: Order, E](
      forecast: Word64 => Either[E, EbBounds],
      env: LeiosFetchStaticEnv,
      isBig: IsBigLedgerPeer,
      peer: P,
      point: EbPoint,
      offerBounds: Option[EbBounds],
      size: BytesSize,
      acc: LeiosOutstanding[P]
  ): AssignedBody[P] =
    if acc.requestedEbPeers.get(point).exists(_.contains(peer)) then AssignedBody.NotRequested()
    else
      offerBounds.orElse(forecast(point.slot).toOption) match
        case None => AssignedBody.NotRequested()
        case Some(_) if size.toLong > peerBudget(env, isBig, acc, peer) => AssignedBody.OverBudget()
        case Some(bounds) =>
          AssignedBody.Requested(
            acc.copy(
              requestedEbPeers = added(acc.requestedEbPeers, point, NonEmptySet.one(peer)),
              requestedEbsPerPeer = added(acc.requestedEbsPerPeer, peer, NonEmptySet.one(point)),
              requestedBytesSizePerPeer = charged(acc.requestedBytesSizePerPeer, peer, size)
            ),
            LeiosFetchRequest.Block(point, size, bounds)
          )

  /** Why picking jobs stopped (`WhyPickingStopped`, `Decision.hs:1059-1063` at d6856cd1). */
  enum PickingStopped derives CanEqual:
    /** Every job left is already in flight from this peer, or being written. */
    case Exhausted

    /** The next job does not fit in what remains of the peer's budget. */
    case OverBudget

  /** `assignClosure` (`Decision.hs:1068-1122` at d6856cd1): give the peer the least-requested jobs
    * it does not have in flight, and the node is not writing already, until the next does not fit
    * in its budget or none is left, and which.
    */
  private def assignClosure[P](
      env: LeiosFetchStaticEnv,
      writes: LocalWrites,
      isBig: IsBigLedgerPeer,
      peer: P,
      point: EbPoint,
      st: EbState,
      pool: LeiosJobPool,
      acc: LeiosOutstanding[P]
  ): (LeiosOutstanding[P], Vector[LeiosFetchRequest], PickingStopped) =
    val perPeer =
      acc.requestedJobsPerPeer.getOrElse(peer, SortedMap.empty[EbPoint, NonEmptySet[Int]])
    val inflight = perPeer.get(point).fold(SortedSet.empty[Int])(_.toSortedSet)
    val (picked, left, prng, stopped) =
      pickJobs(acc.prng, inflight ++ writes.jobsAt(point), pool, peerBudget(env, isBig, acc, peer))
    NonEmptyVector.fromVector(picked).fold((acc, Vector.empty[LeiosFetchRequest], stopped)) {
      nePicked =>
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
        (next, batchTxsRequests(env, point, nePicked), stopped)
    }

  /** `pickJobs` (`Decision.hs:1130-1152` at d6856cd1): least-requested jobs not excluded until the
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

  /** `batchTxsRequests` (`Decision.hs:1159-1180` at d6856cd1): the picked jobs, in order, cut into
    * requests of at most `maxRequestBytesSize`; a job above it forms a request of its own.
    */
  def batchTxsRequests(
      env: LeiosFetchStaticEnv,
      point: EbPoint,
      picked: NonEmptyVector[(LeiosJobId, LeiosJob)]
  ): Vector[LeiosFetchRequest] =
    val cap = env.maxRequestBytesSize.toLong
    def flush(batch: NonEmptyVector[(LeiosJobId, LeiosJob)]): LeiosFetchRequest =
      LeiosFetchRequest.BlockTxs(
        point,
        NonEmptyMap.of(
          batch.head._1.toInt -> batch.head._2,
          batch.tail.map((i, j) => i.toInt -> j)*
        )
      )
    val (done, current, _) =
      picked.tail.foldLeft(
        (
          Vector.empty[LeiosFetchRequest],
          NonEmptyVector.one(picked.head),
          picked.head._2.bytes.toLong
        )
      ) { case ((done, batch, bytes), j) =>
        if bytes + j._2.bytes.toLong > cap then
          (done :+ flush(batch), NonEmptyVector.one(j), j._2.bytes.toLong)
        else (done, batch :+ j, bytes + j._2.bytes.toLong)
      }
    done :+ flush(current)

  /** `offsetsToBitmap` (`LeiosDemoLogic.hs` 702-712 at 2416493b): the offsets as the wire's
    * windows, ascending, each a 64-bit mask whose most significant bit is the window's first
    * offset. The window is `fromIntegral` into a `Word16`.
    */
  def offsetsToBitmap(offsets: SortedSet[Int]): Vector[(Int, Long)] =
    offsets
      .foldLeft(SortedMap.empty[Int, Long]) { (chunks, off) =>
        val q = Math.floorDiv(off, 64)
        val r = Math.floorMod(off, 64)
        chunks.updated(q, chunks.getOrElse(q, 0L) | (1L << (63 - r)))
      }
      .toVector
      .map((q, bm) => (q & 0xffff, bm))

  /** `popLeftmostOffset` (`LeiosDemoLogic.hs` 312-329 at 2416493b): the most significant set bit's
    * offset in the window, and the mask without it.
    */
  def popLeftmostOffset(w: Long): Option[(Int, Long)] =
    if w == 0L then None
    else
      val zs = java.lang.Long.numberOfLeadingZeros(w)
      Some((zs, w & ~(1L << (63 - zs))))

  /** `bitmapOffsets` (`LeiosDemoLogic.hs` 1339-1346 at 2416493b): the offsets of the wire's windows
    * in their order, the inverse of [[offsetsToBitmap]].
    */
  def bitmapOffsets(bitmaps: Vector[(Int, Long)]): Vector[Int] =
    bitmaps.flatMap { (idx, bitmap) =>
      Vector.unfold(bitmap)(popLeftmostOffset).map(i => 64 * idx + i)
    }

  /** `removePeerFromOutstanding` (`Decision.hs:603-632` at d6856cd1): the peer is gone: its budget,
    * its body requests and its jobs in flight are released, so others may be asked for them.
    */
  def removePeer[P](peer: P, o: LeiosOutstanding[P]): LeiosOutstanding[P] =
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

  /** `refundEbRequest` (`Decision.hs:644-661` at d6856cd1): a body arrived; the peer's bytes for it
    * and its request are released, if the peer is still tracked (a peer removed in bulk was
    * refunded already).
    */
  def refundEbRequest[P](
      peer: P,
      point: EbPoint,
      size: BytesSize,
      o: LeiosOutstanding[P]
  ): LeiosOutstanding[P] =
    if !o.requestedBytesSizePerPeer.contains(peer) then o
    else
      o.copy(
        requestedBytesSizePerPeer = refunded(o.requestedBytesSizePerPeer, peer, size),
        requestedEbPeers = removed(o.requestedEbPeers, point, peer),
        requestedEbsPerPeer = removed(o.requestedEbsPerPeer, peer, point)
      )

  /** `refundTxRequest` (`Decision.hs:667-679` at d6856cd1): transactions arrived; their bytes are
    * released, if the peer is still tracked.
    */
  def refundTxRequest[P](peer: P, size: BytesSize, o: LeiosOutstanding[P]): LeiosOutstanding[P] =
    if !o.requestedBytesSizePerPeer.contains(peer) then o
    else o.copy(requestedBytesSizePerPeer = refunded(o.requestedBytesSizePerPeer, peer, size))

  /** `completeTxRequest` (`Decision.hs:685-708` at d6856cd1): the request's jobs are fetched, gone
    * from the point's pool for every peer and from the peer's jobs in flight.
    */
  def completeTxRequest[P](
      peer: P,
      request: LeiosFetchRequest.BlockTxs,
      o: LeiosOutstanding[P]
  ): LeiosOutstanding[P] =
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

  /** The `pendingJobs` of `processLeiosBlockTxs` (`Client/Replies.hs` at d6856cd1): the request's
    * jobs still in the point's pool, which alone are hashed and ingested; none where the body is
    * not held there.
    */
  def pendingJobs[P](
      request: LeiosFetchRequest.BlockTxs,
      o: LeiosOutstanding[P]
  ): SortedMap[Int, LeiosJob] =
    o.ebState.get(request.point).map(_.fetch) match
      case Some(EbFetchState.BodyAcquired(jobs)) =>
        jobs.restrictToPending(request.jobs.toSortedMap)
      case Some(EbFetchState.NoBody) | None => SortedMap.empty

  /** The answer's transactions by the offset each is for: the union of the covered jobs' offsets,
    * ascending, is the order the peer read the request's bitmap in (`processLeiosBlockTxs`,
    * `Client/Replies.hs` at d6856cd1). An answer of another number of transactions is refused.
    */
  def alignedReply(
      request: LeiosFetchRequest.BlockTxs,
      txs: Vector[Bytes]
  ): Either[LeiosTxsReplyFault, SortedMap[Int, Bytes]] =
    val offsets =
      request.jobs.foldLeft(SortedSet.empty[Int])((acc, job) => acc ++ job.offsets.toSortedSet)
    if txs.sizeIs != offsets.size then Left(LeiosTxsReplyFault.WrongCount(offsets.size, txs.size))
    else Right(SortedMap.from(offsets.iterator.zip(txs)))

  /** `checkJobSize` (`Client/Replies.hs` at d6856cd1): the sizes of the job's transactions in the
    * answer sum to the job's, the sum a `Word32` as the reference's. No hashing, so that a
    * redundant answer costs no CPU.
    */
  def checkJobSize(
      aligned: SortedMap[Int, Bytes],
      id: LeiosJobId,
      job: LeiosJob
  ): Either[LeiosTxsReplyFault, Unit] =
    val sizes = job.offsets.toSortedSet.iterator.flatMap(aligned.get).map(_.size.toLong)
    Either.cond(
      BytesSize.wrap(sizes.sum) == job.bytes,
      (),
      LeiosTxsReplyFault.JobByteSizeMismatch(id)
    )

  /** `checkJobCommitment` (`Client/Replies.hs` at d6856cd1): the job's transactions, ascending by
    * offset, each with its hash, if their hashes and sizes are the ones the job commits to. Only
    * the first answer for a job is hashed.
    */
  def checkJobCommitment(
      aligned: SortedMap[Int, Bytes],
      id: LeiosJobId,
      job: LeiosJob
  ): Either[LeiosTxsReplyFault, Vector[(Int, LeiosTxHash, Bytes)]] =
    val hashed = job.offsets.toSortedSet.toVector.flatMap(off =>
      aligned.get(off).map(bs => (off, LeiosTxHash.fromBytes(Blake2b.hash256.hash(bs)), bs))
    )
    Either.cond(
      JobCommitment.of(hashed.map((_, h, bs) => (h, BytesSize.wrap(bs.size.toLong)))) ==
        job.commitment,
      hashed,
      LeiosTxsReplyFault.JobCommitmentMismatch(id)
    )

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
