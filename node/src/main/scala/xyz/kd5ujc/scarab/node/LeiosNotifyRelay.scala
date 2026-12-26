// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.{Async, Clock}
import cats.effect.std.{AtomicCell, Queue}
import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncingHeader,
  ElState,
  LeiosAcquisition,
  LeiosAnnouncements,
  LeiosNotice,
  LeiosNotifyLog
}
import xyz.kd5ujc.scarab.network.LeiosNotifyServer
import xyz.kd5ujc.scarab.network.LeiosNotifyServer.{Reply, Requested}
import xyz.kd5ujc.scarab.node.leiosfetch.{Admission, Readiness}
import xyz.kd5ujc.scarab.protocol.{HfcHeader, LeiosNotify}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}

/** Whether an announcement, an offer or a vote is relayed downstream (`ShouldRelay`,
  * `LeiosDemoLogic/Announcements.hs` 320-328 at ouroboros-consensus 2416493b).
  */
enum ShouldRelay derives CanEqual:
  case DoRelay, DoNotRelay

object ShouldRelay:
  /** Whether an announcement `age` old when it was validated is relayed under `limits`: where it is
    * at most `maxAnnouncementAgeSend` old, the bound inclusive (`onValidAnnouncement`,
    * ouroboros-consensus ee9649b0 `Ouroboros/Consensus/Leios/AnnounceState.hs:126`), on every path
    * it is accepted by, unless the log was pruned past it already ([[LeiosNotifyLog.append]]).
    */
  def ofAge(limits: LeiosAnnouncementAgeLimits)(age: FiniteDuration): ShouldRelay =
    if limits.relays(age) then DoRelay else DoNotRelay

  /** Until when an announcement validated at `validatedAt` is relayed, its slot having begun at
    * `onsetPicos`, all in picoseconds since the Unix epoch: none where it was too old then
    * ([[ofAge]]), however soon after that it is accepted (`onValidAnnouncement`,
    * ouroboros-consensus ee9649b0 `Ouroboros/Consensus/Leios/AnnounceState.hs:126-130`).
    */
  def until(
      limits: LeiosAnnouncementAgeLimits,
      onsetPicos: BigInt,
      validatedAt: BigInt
  ): Option[BigInt] =
    ofAge(limits)(LeiosNotifyHandling.ageAt(onsetPicos, validatedAt)) match
      case DoRelay    => Some(limits.relayedUntil(onsetPicos))
      case DoNotRelay => None

/** The node's announcement state (`AnnounceState`, ouroboros-consensus ee9649b0
  * `Ouroboros/Consensus/Leios/AnnounceState.hs:71-79`): the announcements it accepted, from any
  * peer or its own forge (`selfPeer`). Every election before `prunedTo` is forgotten, and an
  * announcement of one is ignored (`prunedTo`, `:74-75` there).
  */
final case class LeiosCentral(
    selfPeer: LeiosAnnouncements[AnnouncingHeader],
    prunedTo: Word64
):
  /** `pruneCentralState` (`Announcements.hs` 284-293 at ouroboros-consensus 2416493b): the
    * elections below the immutable tip go.
    */
  def prunedToImmTip(immTip: Word64): LeiosCentral =
    LeiosCentral(selfPeer.prunedToImmTip(immTip), immTip)

  /** The election's announcements with `anc`, and the node's, where `anc` is new: none for a
    * repeat, a third, or one of an election pruned already, which would look new
    * (`onValidAnnouncement`, ouroboros-consensus ee9649b0
    * `Ouroboros/Consensus/Leios/AnnounceState.hs:116-125`).
    */
  def counting(
      anc: AnnouncingHeader
  ): Option[(ElState[AnnouncingHeader], LeiosAnnouncements[AnnouncingHeader])] =
    val el = anc.fields.election
    if el.slot.toBigInt < prunedTo.toBigInt then None
    else selfPeer.extendLive(el, anc).toOption

object LeiosCentral:
  val empty: LeiosCentral =
    LeiosCentral(LeiosAnnouncements.empty[AnnouncingHeader], Word64.clamped(0))

  /** The node's announcement state and the log its accepted announcements are appended to, as the
    * reference's holds the log (`newAnnounceState`, ouroboros-consensus ee9649b0
    * `Ouroboros/Consensus/Leios/AnnounceState.hs:81-91`).
    */
  final class Cell[F[_]] private[LeiosCentral] (
      private[LeiosCentral] val state: AtomicCell[F, LeiosCentral],
      val relayed: LeiosRelayed.Cell[F]
  ):
    def get: F[LeiosCentral] = state.get
    def update(change: LeiosCentral => LeiosCentral): F[Unit] = state.update(change)

  def create[F[_]: Async]: F[Cell[F]] =
    (AtomicCell[F].of(empty), LeiosRelayed.create[F]).mapN(new Cell(_, _))

  /** `onValidAnnouncement` (ouroboros-consensus ee9649b0
    * `Ouroboros/Consensus/Leios/AnnounceState.hs:111-144`): an announcement the node had not
    * accepted is accepted, appended to the log where it is relayed, then published locally
    * (`publishLocally`); a repeat, a third for its election, or one of an election pruned already
    * ([[LeiosCentral.counting]]) changes nothing. Both announcements of an equivocation are
    * appended, in the order they were accepted, so every peer that reads the second has the first.
    *
    * What is owed for the announcement is admitted first, by `admit`, which is given the election's
    * announcements with this one, or none where it is not counted, and which does not wait: the
    * reference accepts, admits and appends to the relays' log in one transaction
    * (`onForgedLeiosEb`, ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/Kernel.hs:612-636`,
    * and `enqueueLeiosAnnouncement`, 553-567). Where its queue is full nothing is counted, appended
    * or published, the state is released, and all of it is tried again once the queue has changed,
    * as STM retries. Only that wait can be cancelled. Where nothing is admitted any more the
    * announcement is not counted, and the answer says why.
    *
    * Each try reads what is pruned. The announcement is appended where it was young enough when it
    * was validated, `relayUntil` then the time until which it is relayed ([[ShouldRelay.until]]);
    * the log refuses it if it was pruned past that time ([[LeiosNotifyLog.append]]). One not
    * relayed is counted all the same. It is in the log before the state that has it accepted can be
    * read, so that whoever finds it accepted, as a vote for it must
    * ([[LeiosFetchNode.hasAnnouncement]]), appends after it.
    */
  def announced[F[_]](
      central: Cell[F],
      relayUntil: Option[BigInt],
      anc: AnnouncingHeader,
      admit: Option[ElState[AnnouncingHeader]] => F[Admission[F]],
      publishLocally: F[Unit]
  )(using F: Async[F]): F[Either[Admission.Unadmitted, Unit]] =
    def accept(st: LeiosCentral, self: LeiosAnnouncements[AnnouncingHeader]): F[LeiosCentral] =
      relayUntil.traverse_(until =>
        LeiosNotifyRelay.appended(central.relayed)(_.append(LeiosNotice.Announcement(anc), until))
      ) *> publishLocally.as(st.copy(selfPeer = self))
    // the wait for room, or how it ended
    val attempt: F[Either[F[Unit], Either[Admission.Unadmitted, Unit]]] =
      central.state.evalModify { st =>
        val counted = st.counting(anc)
        admit(counted.map(_._1)).flatMap {
          case Admission.Full(changed) => F.pure((st, changed.asLeft))
          case Admission.Refused(why)  => F.pure((st, why.asLeft.asRight))
          case Admission.Admitted() =>
            counted.fold(F.pure(st))((_, self) => accept(st, self)).map((_, ().asRight.asRight))
        }
      }
    F.uncancelable(poll =>
      F.untilDefinedM(attempt.flatMap {
        case Left(changed) => poll(changed).as(None)
        case Right(ended)  => F.pure(Some(ended))
      })
    )

/** The node's LeiosNotify servers over its log of what it relays, and what feeds and prunes that
  * log (`leiosNotifyServer`, ouroboros-consensus ee9649b0
  * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode/LeiosNotify.hs:189-225`).
  */
private[node] object LeiosNotifyRelay:
  /** How often [[deadlinePruner]] runs, so how long after its time the node may still relay
    * something (`leiosDeadlinePrunerInterval`,
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:1093-1097`
    * at ouroboros-consensus ee9649b0).
    */
  val DeadlinePrunerInterval: FiniteDuration = 1.second

  /** One change of the log that may append to it, which wakes the servers waiting for more. */
  def appended[F[_]](relayed: LeiosRelayed.Cell[F])(
      change: LeiosNotifyLog => LeiosNotifyLog
  ): F[Unit] =
    relayed.commit(held => (held.logging(change), (), Readiness.Notice.Quiet))

  /** `pruneNotifyLog` at `now` ([[LeiosNotifyLog.pruned]]). No server waits for less, so none is
    * woken.
    */
  def pruned[F[_]](relayed: LeiosRelayed.Cell[F], now: BigInt): F[Unit] =
    relayed.write(held => (held.logging(_.pruned(now)), ()))

  /** `leiosDeadlinePruner` (`NodeKernel.hs:1072-1091` at ouroboros-consensus ee9649b0): at one time
    * read, the vote state's votes past their deadline pruned by `pruneVotes`, first, so that it
    * takes no vote that the log would then refuse, then the log, then, by `prunePeers`, the votes
    * each client remembers of its peer; every [[DeadlinePrunerInterval]].
    */
  def deadlinePruner[F[_]](
      relayed: LeiosRelayed.Cell[F],
      pruneVotes: BigInt => F[Unit],
      prunePeers: BigInt => F[Unit]
  )(using F: Async[F]): F[Nothing] =
    (Clock[F].realTimeInstant
      .map(LeiosNotifyHandling.picos)
      .flatMap(now => pruneVotes(now) *> pruned(relayed, now) *> prunePeers(now)) *>
      F.sleep(DeadlinePrunerInterval)).foreverM

  /** `leiosOfferRelay` (ouroboros-consensus ee9649b0
    * `Ouroboros/Consensus/Leios/NotifyLog.hs:229-246`): each acquisition of `acquired`, a
    * subscription made before the node could acquire anything, offered in its turn
    * ([[LeiosNotifyLog.offer]]).
    */
  def offerRelay[F[_]: Async](
      acquired: Queue[F, LeiosAcquisition],
      relayed: LeiosRelayed.Cell[F]
  ): F[Nothing] =
    acquired.take.flatMap(a => appended(relayed)(_.offer(a))).foreverM

  /** What a server holds of its peer (`requests` and `cursorVar` of `leiosNotifyServer`): the
    * requests not answered yet and where in the log the peer is. Nothing else is kept for a peer,
    * whatever it does.
    */
  private final case class Reading(requests: Int, cursor: LeiosNotifyLog.Cursor)

  /** One run of a peer's server (`leiosNotifyServer`, `LeiosNotify.hs:189-225` at
    * ouroboros-consensus ee9649b0): it reads the log from its start, by a cursor of its own, so
    * that a peer has whatever is still worth relaying as it connects, in the order it was appended,
    * and misses nothing while it is slow but what was pruned meanwhile. A request beyond `depth`
    * unanswered ones is excessive. Votes that follow one another in the log go in one message, at
    * most [[LeiosNotify.MaxVotesPerMessage]] ([[LeiosNotifyLog.flushVotes]]).
    *
    * Its replies are taken by one reader, the server's sender, one after the other.
    */
  def server[F[_]](
      relayed: LeiosRelayed.Cell[F],
      depth: Int = LeiosNotifyServer.PipelineDepth
  )(using F: Async[F]): F[LeiosNotifyServer.Replies[F]] =
    F.ref(Reading(0, LeiosNotifyLog.Start))
      .map(reading =>
        new LeiosNotifyServer.Replies[F]:
          def requested: F[Requested] =
            reading.modify(r =>
              if r.requests >= depth then (r, Requested.Excessive(depth))
              else (r.copy(requests = r.requests + 1), Requested.NotExcessive)
            )

          def next: F[Reply] =
            reading.get.flatMap(r =>
              relayed.await(held =>
                served(held.log, r.cursor).map(found => (held, found, Readiness.Notice.Quiet))
              )(moved)
            )

          def poll: F[Option[Reply]] =
            F.uncancelable(_ =>
              (reading.get, relayed.get)
                .flatMapN((r, held) => served(held.log, r.cursor).traverse(moved))
            )

          /** The reply given, its request answered and the peer past it (`writeTVar cursorVar` and
            * `modifyTVar requests` of the reference's `next`).
            */
          private def moved(reply: Reply, cursor: LeiosNotifyLog.Cursor): F[Reply] =
            reading.update(r => Reading(r.requests - 1, cursor)).as(reply)
      )

  /** The reply at or after `cursor`, and the cursor past what it holds (`serveNext`,
    * `LeiosNotify.hs:205-225` at ouroboros-consensus ee9649b0).
    */
  private def served(
      log: LeiosNotifyLog,
      cursor: LeiosNotifyLog.Cursor
  ): Option[(Reply, LeiosNotifyLog.Cursor)] =
    log.next(cursor).map { (notice, past) =>
      notice match
        case LeiosNotice.Announcement(anc) =>
          (Reply.Announcement(HfcHeader.Dijkstra(anc.header.raw)), past)
        case LeiosNotice.Voted(vote) =>
          val (more, end) = log.flushVotes(LeiosNotify.MaxVotesPerMessage - 1, past)
          (Reply.Votes(NonEmptyVector(vote, more)), end)
        case LeiosNotice.BlockOffer(point, size) =>
          (Reply.BlockOffer(point, Word32.wrap(size.toLong)), past)
        case LeiosNotice.BlockTxsOffer(point) => (Reply.BlockTxsOffer(point), past)
    }
