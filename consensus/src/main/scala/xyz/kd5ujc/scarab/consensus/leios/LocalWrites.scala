// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.Order
import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.consensus.leios.fetch.Work
import xyz.kd5ujc.scarab.protocol.EbPoint

import LeiosOrders.given

/** What the node is writing itself, from when it takes an answer or a forged endorser block in
  * until the store has said what the write left (`pending` and `localForges` of `RuntimeState`,
  * `MiniProtocol/LeiosFetch/Runtime.hs:126-132` of ouroboros-consensus ee9649b0). None of it is
  * asked of any peer meanwhile, also where the peer that sent it is gone (`workEligible`,
  * `Runtime.hs:299-307`): a claim outlives its peer's registration, which
  * [[LeiosFetchLogic.removePeer]] ends.
  *
  * @param pending
  *   the bodies and jobs taken from peers' answers, each with one owner
  * @param forging
  *   the points of the endorser blocks the node forged, whose bodies and jobs are all its own
  */
final case class LocalWrites private (
    pending: SortedSet[Work[EbPoint]],
    forging: SortedSet[EbPoint]
) derives CanEqual:
  /** Whether the node writes this work already. */
  def owns(work: Work[EbPoint]): Boolean = forging.contains(work.point) || pending.contains(work)

  /** The jobs of the point the node writes, by their numbers. */
  def jobsAt(point: EbPoint): SortedSet[Int] =
    pending
      .iteratorFrom(Work.Job(point, LeiosJobId(0)))
      .map {
        case Work.Job(at, id) if at == point => Some(id.toInt)
        case Work.Job(_, _) | Work.Body(_)   => None
      }
      .takeWhile(_.isDefined)
      .flatten
      .to(SortedSet)

  /** `claimUseful` (`Runtime.hs:550-561` at ee9649b0) of each of `works`: those nobody owned, which
    * are the caller's from here on.
    */
  def claimed(works: SortedSet[Work[EbPoint]]): (LocalWrites, SortedSet[Work[EbPoint]]) =
    val free = works.filterNot(owns)
    (if free.isEmpty then this else copy(pending = pending ++ free), free)

  /** `settleReceipt` and `clearUnsubmitted` (`Runtime.hs:577-594` at ee9649b0) of claims the caller
    * holds.
    */
  def released(works: SortedSet[Work[EbPoint]]): LocalWrites = copy(pending = pending -- works)

  /** `claimLocalForge` (`Runtime.hs:805-810` at ee9649b0). */
  def forged(point: EbPoint): LocalWrites = copy(forging = forging + point)

  /** `releaseLocalForge` (`Runtime.hs:816-821` at ee9649b0). */
  def forgeReleased(point: EbPoint): LocalWrites = copy(forging = forging - point)

  /** No endorser block of the node's forge is being written any more, as its workers end
    * (`withLeiosFetchWorkers` 's last step, `Kernel.hs:656` at ee9649b0).
    */
  def forgesReleased: LocalWrites = copy(forging = SortedSet.empty)

object LocalWrites:
  /** `works` as claims are given and given up. */
  def works(works: Iterable[Work[EbPoint]]): SortedSet[Work[EbPoint]] =
    SortedSet.from(works)(using Order[Work[EbPoint]].toOrdering)

  /** Nothing is being written. */
  val none: LocalWrites = LocalWrites(works(Vector.empty), SortedSet.empty)
