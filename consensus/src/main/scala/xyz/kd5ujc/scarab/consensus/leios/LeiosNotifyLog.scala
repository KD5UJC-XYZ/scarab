// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.data.NonEmptyVector
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.crypto.bls.Vote
import xyz.kd5ujc.scarab.protocol.EbPoint

/** A notification the node relays (`Notification`, ouroboros-consensus ee9649b0
  * `Ouroboros/Consensus/Leios/NotifyLog.hs:75-84`).
  */
enum LeiosNotice:
  /** An announcement. */
  case Announcement(announcing: AnnouncingHeader)

  /** A vote. */
  case Voted(vote: Vote)

  /** An offer of an endorser block's body, at its size. */
  case BlockOffer(point: EbPoint, size: BytesSize)

  /** An offer of an endorser block's closure. */
  case BlockTxsOffer(point: EbPoint)

/** The node's log of notifications to relay, in the order they were appended, which every
  * downstream peer reads from [[LeiosNotifyLog.Start]] with a cursor of its own (`NotifyLog`,
  * ouroboros-consensus ee9649b0 `Ouroboros/Consensus/Leios/NotifyLog.hs:88-102`). A peer that
  * connects late, or reads slowly, so receives whatever is still worth relaying, and one whose
  * cursor is behind the pruning only skips what was pruned. The log holds no more than was appended
  * and is not yet pruned, whatever its readers do.
  *
  * It is made only by [[LeiosNotifyLog.empty]] and the transitions here, which keep that every
  * entry is before `end` and is in `expiry` once, under the time it is worth relaying until, in
  * picoseconds since the Unix epoch, and that `announcedUntil` has the latest such time of the
  * announcements held at each point.
  */
final class LeiosNotifyLog private (
    entries: SortedMap[LeiosNotifyLog.Cursor, LeiosNotice],
    end: LeiosNotifyLog.Cursor,
    expiry: SortedMap[BigInt, NonEmptyVector[LeiosNotifyLog.Cursor]],
    prunedAt: BigInt,
    announcedUntil: Map[EbPoint, BigInt]
):
  import LeiosNotifyLog.Cursor

  /** `appendNotifyLog` (`NotifyLog.hs:123-144` at ouroboros-consensus ee9649b0): `notice`, worth
    * relaying until `expires`, at the end; the very same log where it was pruned past that time
    * already. After `expires` the notification is of no use to a downstream peer: a vote's
    * deadline, or when an announcement is too old to relay. Either leaves a grace, for transmission
    * and queueing, before the peer would reject it.
    */
  def append(notice: LeiosNotice, expires: BigInt): LeiosNotifyLog =
    if expires < prunedAt then this
    else
      new LeiosNotifyLog(
        entries.updated(end, notice),
        end.next,
        expiry.updatedWith(expires)(held => Some(held.fold(NonEmptyVector.one(end))(_ :+ end))),
        prunedAt,
        notice match
          case LeiosNotice.Announcement(anc) =>
            announcedUntil.updatedWith(anc.fields.point)(until =>
              Some(until.fold(expires)(_.max(expires)))
            )
          case LeiosNotice.Voted(_) | LeiosNotice.BlockOffer(_, _) | LeiosNotice.BlockTxsOffer(_) =>
            announcedUntil
      )

  /** One turn of `leiosOfferRelay` (`NotifyLog.hs:209-246` at ouroboros-consensus ee9649b0): the
    * offer of what the node acquired, at its point, if the log still holds an announcement at that
    * point, and only then, so that a peer which reads the log has the announcement before the
    * offer. The offer is worth relaying exactly as long as its announcement. The node acquires a
    * body, and a closure, at most once per point ([[LeiosAcquisition]]), so each is offered at a
    * point at most once, as a downstream peer requires.
    */
  def offer(acquired: LeiosAcquisition): LeiosNotifyLog =
    val (point, notice) = acquired match
      case LeiosAcquisition.Eb(at, size, _, _) => (at, LeiosNotice.BlockOffer(at, size))
      case LeiosAcquisition.EbTxs(at)          => (at, LeiosNotice.BlockTxsOffer(at))
    announcedUntil.get(point).fold(this)(append(notice, _))

  /** `nextNotifyLog` (`NotifyLog.hs:146-159` at ouroboros-consensus ee9649b0): the first
    * notification at or after `cursor`, and the cursor just past it; none where the reference
    * retries.
    */
  def next(cursor: Cursor): Option[(LeiosNotice, Cursor)] =
    entries.minAfter(cursor).map((at, notice) => (notice, at.next))

  /** `flushVotesNotifyLog` (`NotifyLog.hs:161-186` at ouroboros-consensus ee9649b0): the votes at
    * and after `cursor`, at most `limit` and up to the first notification that is not a vote, and
    * the cursor just past the last of them.
    */
  def flushVotes(limit: Int, cursor: Cursor): (Vector[Vote], Cursor) =
    val votes = entries
      .iteratorFrom(cursor)
      .take(limit)
      .map {
        case (at, LeiosNotice.Voted(vote)) => Some((at, vote))
        case (
              _,
              LeiosNotice.Announcement(_) | LeiosNotice.BlockOffer(_, _) |
              LeiosNotice.BlockTxsOffer(_)
            ) =>
          None
      }
      .takeWhile(_.isDefined)
      .flatten
      .toVector
    (votes.map(_._2), votes.lastOption.fold(cursor)(_._1.next))

  /** `pruneNotifyLog` (`NotifyLog.hs:188-199` at ouroboros-consensus ee9649b0): without every
    * notification no longer worth relaying at `now`, one worth relaying until `now` itself kept.
    * The time of the last pruning never moves back. Pruning adds nothing for a reader that waits,
    * so none needs to be woken for it.
    */
  def pruned(now: BigInt): LeiosNotifyLog =
    val (expired, unexpired) = expiry.span((until, _) => until < now)
    val at = prunedAt.max(now)
    if expired.isEmpty then new LeiosNotifyLog(entries, end, expiry, at, announcedUntil)
    else
      new LeiosNotifyLog(
        entries -- expired.valuesIterator.flatMap(_.iterator),
        end,
        unexpired,
        at,
        announcedUntil.filter((_, until) => until >= now)
      )

  /** How many notifications the log holds. */
  def size: Int = entries.size

object LeiosNotifyLog:
  /** A position in the log, which only ever grows (`NotifyCursor`, `NotifyLog.hs:104-107` at
    * ouroboros-consensus ee9649b0).
    */
  opaque type Cursor = Long

  object Cursor:
    given Ordering[Cursor] = Ordering.Long
    given CanEqual[Cursor, Cursor] = CanEqual.derived

    extension (cursor: Cursor) private[LeiosNotifyLog] def next: Cursor = cursor + 1

  /** Where a downstream peer starts reading: before every notification, the ones pruned already
    * included (`notifyLogStart`, `NotifyLog.hs:109-112` at ouroboros-consensus ee9649b0).
    */
  val Start: Cursor = 0L

  /** `newNotifyLog` (`NotifyLog.hs:114-121` at ouroboros-consensus ee9649b0). */
  val empty: LeiosNotifyLog =
    new LeiosNotifyLog(SortedMap.empty, Start, SortedMap.empty, BigInt(0), Map.empty)
