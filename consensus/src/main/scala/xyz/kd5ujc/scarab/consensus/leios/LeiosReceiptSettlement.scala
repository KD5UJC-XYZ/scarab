// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.data.{NonEmptyMap, NonEmptySet}
import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.protocol.EbPoint

/** What the fetch logic's state becomes once the store has said what a write left at its point
  * (`MiniProtocol/LeiosFetch/Decision.hs` and `Client/Replies.hs` of ouroboros-consensus ee9649b0):
  * only what is confirmed is settled as held.
  */
object LeiosReceiptSettlement:
  /** `settleTxRequest` (`Decision.hs:626-666` at ee9649b0): a job of the request is fetched, for
    * every peer, only if each of its transactions is `confirmed`. Any other stays to be fetched,
    * with one request fewer in flight if this peer still owns it: one that disconnected meanwhile
    * has given its jobs back already. The request's jobs all leave the peer's in flight.
    */
  def settleTxRequest[P](
      peer: P,
      request: LeiosFetchRequest.BlockTxs,
      confirmed: SortedSet[Int],
      o: LeiosOutstanding[P]
  ): LeiosOutstanding[P] =
    val (fetched, unconfirmed) =
      request.jobs.toSortedMap.partition((_, job) => job.offsets.toSortedSet.subsetOf(confirmed))
    val completed = NonEmptyMap
      .fromMap(fetched)
      .fold(o)(jobs => LeiosFetchLogic.completeTxRequest(peer, request.copy(jobs = jobs), o))
    unconfirmed.keys.foldLeft(completed)(givenBack(peer, request.point, _, _))

  /** The job `id` of a point, no longer in flight from `peer`; nothing if it is not. */
  private def givenBack[P](
      peer: P,
      point: EbPoint,
      o: LeiosOutstanding[P],
      id: Int
  ): LeiosOutstanding[P] =
    (for
      points <- o.requestedJobsPerPeer.get(peer)
      owned <- points.get(point)
      if owned.contains(id)
      left = NonEmptySet
        .fromSet(owned.toSortedSet - id)
        .fold(points - point)(points.updated(point, _))
    yield held(o, point)(_.unpick(LeiosJobId(id))).copy(
      requestedJobsPerPeer =
        if left.isEmpty then o.requestedJobsPerPeer - peer
        else o.requestedJobsPerPeer.updated(peer, left)
    )).getOrElse(o)

  /** `abandonClosure` (`Decision.hs:668-682` at ee9649b0): no more of the closure is fetched at a
    * point whose body is held, though jobs of it remain.
    */
  def abandonClosure[P](point: EbPoint, o: LeiosOutstanding[P]): LeiosOutstanding[P] =
    held(o, point)(_ => LeiosJobPool.empty)

  /** `retireUnavailable` (`Client/Replies.hs:1191-1195` at ee9649b0): the store has no body at the
    * point and never will, so nothing more is fetched there until the point is pruned. The empty
    * pool does not say that the closure is held: nothing is reported as acquired, and the peer is
    * not at fault.
    */
  def retireUnavailable[P](point: EbPoint, o: LeiosOutstanding[P]): LeiosOutstanding[P] =
    abandonClosure(point, o.acquireEbBody(point, LeiosJobPool.empty))

  /** `retireReceivingFromForge` (`Decision.hs:403-413` at ee9649b0), for an endorser block of the
    * node's own forge: the point, which no announcement may have named yet, is tracked with nothing
    * to fetch, unless it is pruned. There the forge tracks it before it writes; here it is tracked
    * by what settles the write ([[LeiosOutstanding.holdForgedEb]]).
    */
  def retireForged[P](point: EbPoint, o: LeiosOutstanding[P]): LeiosOutstanding[P] =
    if o.isPruned(point.slot) then o
    else retireUnavailable(point, o.recordReferencedPoint(point, None))

  private def held[P](o: LeiosOutstanding[P], point: EbPoint)(
      f: LeiosJobPool => LeiosJobPool
  ): LeiosOutstanding[P] =
    o.copy(ebState = o.ebState.updatedWith(point)(_.map {
      case EbState(onset, EbFetchState.BodyAcquired(jobs)) =>
        EbState(onset, EbFetchState.BodyAcquired(f(jobs)))
      case waiting @ EbState(_, EbFetchState.NoBody) => waiting
    }))
