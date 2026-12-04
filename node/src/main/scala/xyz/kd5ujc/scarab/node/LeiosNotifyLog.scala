// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Clock, Concurrent, Deferred, Ref, Temporal}
import cats.effect.std.Queue
import cats.syntax.all.*
import scala.annotation.tailrec
import scala.collection.immutable.SortedMap
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.AnnouncingHeader
import xyz.kd5ujc.scarab.crypto.bls.Vote
import xyz.kd5ujc.scarab.network.LeiosNotifyServer.Reply
import xyz.kd5ujc.scarab.protocol.{EbPoint, HfcHeader}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word32
import xyz.kd5ujc.scarab.storage.LeiosEbNotification

/** What the node relays to its downstream peers over LeiosNotify (`NotifyLog`, ouroboros-consensus
  * a65b396b `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/NotifyLog.hs`):
  * one log of notifications, in the order they were appended, which every LeiosNotify server reads
  * through its own cursor ([[NotifyReader]]), so that a notification is kept once however many
  * peers it goes to and a peer that requests slowly lags behind in the log. Each notification is
  * kept until its expiry, a time in picoseconds since the Unix epoch, as the node's other Leios
  * deadlines are ([[xyz.kd5ujc.scarab.consensus.leios.VoteWindow]]): `entries` each notification at
  * its position with its expiry, `end` where the next is appended, `expiry` the positions by
  * expiry, so that pruning visits only what expires, `prunedAt` the time it was last pruned at, and
  * `announcedUntil` each point the log holds an announcement at with until when it is relayed
  * (`MkNotifyLog`, `NotifyLog.hs:86-100`). A peer that connects late starts at the log's oldest
  * notification, and so receives everything still worth relaying, in the log's order
  * (`NotifyLog.hs:9-24`).
  */
final case class NotifyLog(
    entries: SortedMap[NotifyLog.Cursor, NotifyLog.Entry],
    end: NotifyLog.Cursor,
    expiry: SortedMap[BigInt, Set[NotifyLog.Cursor]],
    prunedAt: BigInt,
    announcedUntil: Map[EbPoint, BigInt]
):
  import NotifyLog.{Cursor, Entry, Notification}

  /** `appendNotifyLog` (`NotifyLog.hs:121-142` at a65b396b): `n`, worth relaying until `expires`,
    * appended at the end, unless the log was pruned past that time already; an announcement's point
    * is recorded with the latest expiry of the announcements at it.
    */
  def appended(n: Notification, expires: BigInt): Option[NotifyLog] =
    Option.unless(expires < prunedAt)(
      NotifyLog(
        entries.updated(end, Entry(n, expires)),
        end.next,
        expiry.updatedWith(expires)(at => Some(at.fold(Set(end))(_ + end))),
        prunedAt,
        n match
          case Notification.Announcement(anc) =>
            announcedUntil.updatedWith(anc.fields.point)(until =>
              Some(until.fold(expires)(_ max expires))
            )
          case _: Notification.VoteOf | _: Notification.BlockOffer |
              _: Notification.BlockTxsOffer =>
            announcedUntil
      )
    )

  /** `nextNotifyLog` (`NotifyLog.hs:144-157` at a65b396b): the first notification at or after
    * `cursor`, and the cursor just past it; none where the log holds none there yet.
    */
  def next(cursor: Cursor): Option[(Entry, Cursor)] =
    entries.minAfter(cursor).map((at, entry) => (entry, at.next))

  /** `pruneNotifyLog` (`NotifyLog.hs:159-170` at a65b396b): every notification no longer worth
    * relaying at `now` dropped, and the time recorded, which only advances; the notifications
    * untouched where none expired.
    */
  def pruned(now: BigInt): NotifyLog =
    val at = prunedAt.max(now)
    val (expired, unexpired) = expiry.span((until, _) => until < now)
    if expired.isEmpty then copy(prunedAt = at)
    else
      NotifyLog(
        entries.removedAll(expired.valuesIterator.flatten),
        end,
        unexpired,
        at,
        announcedUntil.filter((_, until) => until >= now)
      )

  /** One step of `leiosOfferRelay` (`NotifyLog.hs:180-217` at a65b396b): what the store `acquired`
    * offered at its point, worth relaying exactly as long as the announcement there, where the log
    * still holds one, and only then, so that a peer reading the log was sent the announcement
    * first.
    */
  def offered(acquired: LeiosEbNotification): Option[NotifyLog] =
    val (point, offer) = acquired match
      case LeiosEbNotification.AcquiredEb(point, size) =>
        (point, Notification.BlockOffer(point, size))
      case LeiosEbNotification.AcquiredEbTxs(point) => (point, Notification.BlockTxsOffer(point))
    announcedUntil.get(point).flatMap(appended(offer, _))

object NotifyLog:
  /** `NotifyCursor` (`NotifyLog.hs:102-110` at a65b396b): a position in the log, which only ever
    * grows, one per notification appended.
    */
  opaque type Cursor = BigInt

  object Cursor:
    /** `notifyLogStart`: before every notification, the pruned ones included. */
    val Start: Cursor = BigInt(0)

    given Ordering[Cursor] = Ordering.BigInt

  extension (cursor: Cursor) private def next: Cursor = cursor + 1

  /** `Notification` (`NotifyLog.hs:73-82` at a65b396b): an announcement, by the header that
    * announces it, a vote, an offer of an endorser block's body at its size, or of its closure.
    */
  enum Notification:
    case Announcement(anc: AnnouncingHeader)
    case VoteOf(vote: Vote)
    case BlockOffer(point: EbPoint, size: Word32)
    case BlockTxsOffer(point: EbPoint)

    /** The LeiosNotify reply it is sent as (`serveNext`, ouroboros-consensus a65b396b
      * `Ouroboros/Consensus/Network/NodeToNode/LeiosNotify.hs:212-223`).
      */
    def reply: Reply = this match
      case Announcement(anc)       => Reply.Announcement(HfcHeader.Dijkstra(anc.header.raw))
      case VoteOf(vote)            => Reply.Votes(Vector(vote))
      case BlockOffer(point, size) => Reply.BlockOffer(point, size)
      case BlockTxsOffer(point)    => Reply.BlockTxsOffer(point)

  /** A notification with the time, in picoseconds since the Unix epoch, until which it is worth
    * relaying.
    */
  final case class Entry(notification: Notification, expires: BigInt)

  /** `newNotifyLog` (`NotifyLog.hs:112-119` at a65b396b): empty, last pruned at the epoch. */
  val empty: NotifyLog =
    NotifyLog(SortedMap.empty, Cursor.Start, SortedMap.empty, BigInt(0), Map.empty)

/** One downstream peer's reading of the node's [[NotifyLog]] (`leiosNotifyServer`'s `requests` and
  * `cursorVar`, ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/Network/NodeToNode/LeiosNotify.hs:191-223`): its `cursor`, how many
  * `requests` it holds unanswered, and `announced`, the announcing blocks it was sent, by their
  * hash, with until when each announcement was worth relaying. A vote is sent only after its
  * announcing block: the reference's log holds a vote only after its announcement and drops it
  * before the announcement (`NotifyLog.hs:17-24`), and its client disconnects a peer that votes for
  * an announcing block it did not send (`checkLeiosVotes`,
  * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:474-477`); a vote this peer was
  * not sent the announcement of is passed over, as a vote of an announcement the node did not
  * relay.
  */
final case class NotifyReader(
    cursor: NotifyLog.Cursor,
    requests: Int,
    announced: Map[Bytes, BigInt]
):
  /** `incr` (`LeiosNotify.hs:204-210` at a65b396b): one request more, none where the peer already
    * holds `depth`.
    */
  def requested(depth: Int): Option[NotifyReader] =
    Option.unless(requests >= depth)(copy(requests = requests + 1))

  /** `serveNext` (`LeiosNotify.hs:212-223` at a65b396b) on `log`: the first notification at or
    * after the cursor that this peer may be sent, as its reply, the cursor just past it and one
    * request fewer; none where the log holds none yet, the cursor then past every vote passed over.
    * The announcements this peer was sent are kept while the log could still hold a vote of theirs,
    * until it is pruned past their expiry.
    */
  def taken(log: NotifyLog): (NotifyReader, Option[Reply]) =
    val kept = announced.filter((_, until) => until >= log.prunedAt)
    @tailrec
    def from(at: NotifyLog.Cursor): (NotifyReader, Option[Reply]) =
      log.next(at) match
        case None => (NotifyReader(at, requests, kept), None)
        case Some((entry, after)) =>
          entry.notification match
            case NotifyLog.Notification.VoteOf(vote)
                if !kept.contains(vote.announcingRbHash.bytes) =>
              from(after)
            case n @ NotifyLog.Notification.Announcement(anc) =>
              (
                NotifyReader(after, requests - 1, kept.updated(anc.headerHash, entry.expires)),
                Some(n.reply)
              )
            case n @ (_: NotifyLog.Notification.VoteOf | _: NotifyLog.Notification.BlockOffer |
                _: NotifyLog.Notification.BlockTxsOffer) =>
              (NotifyReader(after, requests - 1, kept), Some(n.reply))
    from(cursor)

object NotifyReader:
  /** A reader at `notifyLogStart`, with no request held. */
  val start: NotifyReader = NotifyReader(NotifyLog.Cursor.Start, 0, Map.empty)

/** The node's [[NotifyLog]] as its LeiosNotify servers share it: each append that adds a
  * notification wakes the servers waiting for one ([[next]]), in the same step, which no
  * cancellation splits; pruning adds none, and wakes none (`pruneNotifyLog`, `NotifyLog.hs:159-162`
  * at a65b396b).
  */
final class LeiosNotifyLog[F[_]] private (state: Ref[F, LeiosNotifyLog.Held[F]])(using
    F: Concurrent[F]
):
  def current: F[NotifyLog] = state.get.map(_.log)

  /** `appendNotifyLog` ([[NotifyLog.appended]]). */
  def append(n: NotifyLog.Notification, expires: BigInt): F[Unit] = changed(_.appended(n, expires))

  /** One step of `leiosOfferRelay` ([[NotifyLog.offered]]). */
  def offer(acquired: LeiosEbNotification): F[Unit] = changed(_.offered(acquired))

  /** `pruneNotifyLog` at `now`, in picoseconds since the Unix epoch ([[NotifyLog.pruned]]). */
  def prune(now: BigInt): F[Unit] = state.update(h => h.copy(log = h.log.pruned(now)))

  /** `leiosOfferRelay` (`NotifyLog.hs:200-217` at a65b396b): each acquisition of `acquisitions`, a
    * subscription made before the node could acquire anything, offered in its turn, for as long as
    * it runs.
    */
  def relayOffers(acquisitions: Queue[F, LeiosEbNotification]): F[Nothing] =
    acquisitions.take.flatMap(offer).foreverM

  /** `reader` 's next notification ([[NotifyReader.taken]]), its cursor and requests moved in one
    * step: none where the log holds none for it yet.
    */
  def poll(reader: Ref[F, NotifyReader]): F[Option[Reply]] =
    current.flatMap(log => reader.modify(_.taken(log)))

  /** [[poll]], waiting until the log holds a notification for `reader` (`nextNotifyLog` 's
    * `retry`). The log and its wake are read together, so an append after that read wakes this.
    */
  def next(reader: Ref[F, NotifyReader]): F[Reply] =
    state.get.flatMap(held =>
      reader.modify(_.taken(held.log)).flatMap(_.fold(held.wake.get *> next(reader))(F.pure))
    )

  private def changed(f: NotifyLog => Option[NotifyLog]): F[Unit] =
    Deferred[F, Unit].flatMap(fresh =>
      F.uncancelable(_ =>
        state.modify { held =>
          f(held.log).fold((held, F.unit))(log =>
            (LeiosNotifyLog.Held(log, fresh), held.wake.complete(()).void)
          )
        }.flatten
      )
    )

object LeiosNotifyLog:
  /** The log with the deferred its next append completes. */
  final case class Held[F[_]](log: NotifyLog, wake: Deferred[F, Unit])

  /** `newNotifyLog`. */
  def create[F[_]: Concurrent]: F[LeiosNotifyLog[F]] =
    Deferred[F, Unit]
      .flatMap(wake => Ref.of[F, Held[F]](Held(NotifyLog.empty, wake)))
      .map(new LeiosNotifyLog(_))

  /** `leiosDeadlinePrunerInterval` (ouroboros-consensus a65b396b
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:1145-1149`):
    * how often the deadline pruner runs, so how long after its expiry the node may still relay a
    * notification.
    */
  val PrunerInterval: FiniteDuration = 1.second

  /** `leiosDeadlinePruner` (`NodeKernel.hs:1130-1143` at a65b396b): every [[PrunerInterval]], the
    * clock read once, what is relayed only until a deadline pruned at that time: `first`, the vote
    * state's votes, then `log`, so that the vote state refuses every vote the log would drop.
    */
  def deadlinePruner[F[_]](log: LeiosNotifyLog[F], first: BigInt => F[Unit])(using
      F: Temporal[F]
  ): F[Nothing] =
    (Clock[F].realTimeInstant
      .map(LeiosNotifyHandling.picos)
      .flatMap(now => first(now) *> log.prune(now)) *> F.sleep(PrunerInterval)).foreverM
