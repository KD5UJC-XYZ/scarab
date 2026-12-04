// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Async, Clock, Concurrent, Ref, Resource}
import cats.effect.std.AtomicCell
import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{AnnouncingHeader, ElState, LeiosAnnouncements}
import xyz.kd5ujc.scarab.network.LeiosNotifyServer
import xyz.kd5ujc.scarab.network.LeiosNotifyServer.{Reply, Requested}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** Whether an announcement is relayed downstream: up to `maxAnnouncementAgeSend` old
  * ([[LeiosNotifyHandling.ageVerdict]]), as the node's announcement state appends it to its log
  * (`onValidAnnouncement`, ouroboros-consensus a65b396b
  * `ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/AnnounceState.hs:127-131`).
  */
enum ShouldRelay derives CanEqual:
  case DoRelay, DoNotRelay

/** An announcement the node takes, with what its validation learnt (`ValidAnnouncement`,
  * ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/Announcements/Validation.hs:381-394`): the
  * announcing header, the onset of its election's slot in picoseconds since the Unix epoch, and how
  * long after that onset it arrived.
  */
final case class LeiosValidAnnouncement(
    anc: AnnouncingHeader,
    onsetPicos: BigInt,
    age: FiniteDuration
):
  /** Until when the announcement is relayed, `maxAnnouncementAgeSend` after its onset, where it is
    * no older than that (`onValidAnnouncement`, `AnnounceState.hs:127-131` at a65b396b); none where
    * it is.
    */
  def relayedUntil: Option[BigInt] =
    Option.when(age <= LeiosNotifyHandling.MaxAnnouncementAgeSend)(
      onsetPicos + BigInt(LeiosNotifyHandling.MaxAnnouncementAgeSend.toNanos) * 1000
    )

/** Whether a new announcement is the second of its election, which proves that the election's
  * electee equivocated (`WhetherEquivocationProof`, ouroboros-consensus a65b396b
  * `Ouroboros/Consensus/Leios/AnnounceState.hs:93-98`).
  */
enum WhetherEquivocationProof derives CanEqual:
  case EquivocationProof, NotEquivocationProof

/** The announcements the node has accepted, from whichever peer (`AnnounceState`'s `announced` and
  * `prunedTo`, ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/AnnounceState.hs:71-79`):
  * `selfPeer`, at most two per election, and `prunedTo`, the slot every election before which is
  * forgotten and ignored.
  */
final case class LeiosCentral(selfPeer: LeiosAnnouncements[AnnouncingHeader], prunedTo: Word64):
  /** The part of `onValidAnnouncement` (`AnnounceState.hs:112-126` at a65b396b) that decides
    * whether `anc` is new: of an election before `prunedTo` it is not, nor a repeat or a third of
    * its election; a new one is accepted, and is an equivocation's proof where it is the second of
    * its election (`AnnounceState.hs:132-134` at a65b396b). An announcement of a stale counter
    * never reaches here: its validation ignores it ([[LeiosNotifyHandling]]), and a header the node
    * validated or forged is fresh.
    */
  def accepted(anc: AnnouncingHeader): Option[(WhetherEquivocationProof, LeiosCentral)] =
    val el = anc.fields.election
    if el.slot.toBigInt < prunedTo.toBigInt then None
    else
      selfPeer.extendLive(el, anc).toOption.map { (st, self) =>
        val proof = st match
          case ElState.OneAnnouncement(_)     => WhetherEquivocationProof.NotEquivocationProof
          case ElState.TwoAnnouncements(_, _) => WhetherEquivocationProof.EquivocationProof
        (proof, copy(selfPeer = self))
      }

  /** `pruneAnnounceState` (`AnnounceState.hs:193-201` at a65b396b): every election before the
    * immutable tip's slot forgotten, and that slot the floor below which an announcement is
    * ignored.
    */
  def prunedToImmTip(immTip: Word64): LeiosCentral =
    LeiosCentral(selfPeer.prunedToImmTip(immTip), immTip)

object LeiosCentral:
  /** `newAnnounceState`: nothing accepted, pruned to slot 0. */
  val empty: LeiosCentral =
    LeiosCentral(LeiosAnnouncements.empty[AnnouncingHeader], Word64.fromUnsigned(0L))

/** The node's announcement state and the log it relays them in (`AnnounceState`,
  * ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/AnnounceState.hs`): the announcements it
  * accepted ([[LeiosCentral]]) and `relayLog`, the [[LeiosNotifyLog]] its LeiosNotify servers read,
  * with `slotOnset`, the onset of a slot in picoseconds since the Unix epoch, for an announcement
  * that comes with no validation of its age (`validHeaderAnnouncement`).
  */
final class LeiosAnnounceState[F[_]] private (
    cell: AtomicCell[F, LeiosCentral],
    val relayLog: LeiosNotifyLog[F],
    slotOnset: BigInt => F[BigInt]
)(using F: Async[F]):
  def get: F[LeiosCentral] = cell.get

  /** `onValidAnnouncement` (`AnnounceState.hs:100-134` at a65b396b): a new announcement accepted,
    * appended to the relay log until `maxAnnouncementAgeSend` after its onset where it is no older
    * than that ([[LeiosValidAnnouncement.relayedUntil]]), and acted on by `onNew`, told whether it
    * proves an equivocation (`WhetherNewAnnouncement`), all in one step that no cancellation
    * splits, as the reference accepts it and its caller acts on it in one transaction; an
    * announcement that is not new changes nothing. The append comes before the announcement counts
    * as accepted ([[hasAnnouncement]]), so a vote for it, which only an accepted announcement
    * admits, is appended after it.
    */
  def onValidAnnouncement(
      valid: LeiosValidAnnouncement,
      onNew: WhetherEquivocationProof => F[Unit]
  ): F[Unit] =
    F.uncancelable(_ =>
      cell.evalUpdate(st =>
        st.accepted(valid.anc) match
          case None => F.pure(st)
          case Some((proof, next)) =>
            valid.relayedUntil.traverse_(
              relayLog.append(NotifyLog.Notification.Announcement(valid.anc), _)
            ) *> onNew(proof).as(next)
      )
    )

  /** `validHeaderAnnouncement` (`Validation.hs:359-379` at a65b396b): the announcement of a header
    * the node validated or forged, at the onset of the header's slot, as old as the clock reads
    * now.
    */
  def validHeaderAnnouncement(anc: AnnouncingHeader): F[LeiosValidAnnouncement] =
    (slotOnset(anc.header.slot), Clock[F].realTimeInstant.map(LeiosNotifyHandling.picos)).mapN(
      (onset, now) => LeiosValidAnnouncement(anc, onset, ((now - onset) / 1000).toLong.nanos)
    )

  /** `hasAnnouncement` (`AnnounceState.hs:147-159` at a65b396b): whether the node accepted the
    * announcement of the announcing block of hash `rbHash`, in an election of slot `slot`.
    */
  def hasAnnouncement(slot: Word64, rbHash: Bytes): F[Boolean] =
    cell.get.map(_.selfPeer.hasAnnouncement(slot, rbHash))

  /** `pruneAnnounceState` at the immutable tip's slot ([[LeiosCentral.prunedToImmTip]]). */
  def prunedToImmTip(immTip: Word64): F[Unit] = cell.update(_.prunedToImmTip(immTip))

object LeiosAnnounceState:
  /** `newAnnounceState` (`AnnounceState.hs:81-91` at a65b396b) over `relayLog`. */
  def create[F[_]: Async](
      relayLog: LeiosNotifyLog[F],
      slotOnset: BigInt => F[BigInt]
  ): F[LeiosAnnounceState[F]] =
    AtomicCell[F].of(LeiosCentral.empty).map(new LeiosAnnounceState(_, relayLog, slotOnset))

/** The node's LeiosNotify servers (`leiosNotifyServer`, ouroboros-consensus a65b396b
  * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode/LeiosNotify.hs:191-223`),
  * each of which relays the node's [[NotifyLog]] to one downstream peer, from the log's oldest
  * notification on.
  */
private[node] object LeiosNotifyRelay:
  /** One run of a peer's server: a reader of `log` at its start, with no request held
    * ([[NotifyReader.start]]). Its replies count a request (`incr`), take the reader's next
    * notification, waiting for one (`serveNext`), or only one there is; nothing is pumped, as the
    * log is read where it is.
    */
  def server[F[_]](
      log: LeiosNotifyLog[F],
      depth: Int = LeiosNotifyServer.PipelineDepth
  )(using F: Concurrent[F]): Resource[F, LeiosNotifyServer.Replies[F]] =
    Resource.eval(Ref.of[F, NotifyReader](NotifyReader.start)).map { reader =>
      new LeiosNotifyServer.Replies[F]:
        def requested: F[Requested] =
          reader.modify(r =>
            r.requested(depth)
              .fold((r, Requested.Excessive(depth): Requested))(
                (_, Requested.NotExcessive)
              )
          )
        def next: F[Reply] = log.next(reader)
        def poll: F[Option[Reply]] = log.poll(reader)
        def pump: F[Unit] = F.unit
    }
