// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Async, Clock, Concurrent, Outcome, Ref, Resource, Unique}
import cats.effect.std.{AtomicCell, Queue}
import cats.syntax.all.*
import scala.collection.immutable.{Queue as Fifo, SortedMap}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncingHeader,
  ElId,
  ElState,
  LeiosAcquisition,
  LeiosAnnouncements
}
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.given
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.bls.Vote
import xyz.kd5ujc.scarab.ledger.OfferedPart
import xyz.kd5ujc.scarab.network.LeiosNotifyServer
import xyz.kd5ujc.scarab.network.LeiosNotifyServer.{Reply, Requested}
import xyz.kd5ujc.scarab.node.leiosfetch.Admission
import xyz.kd5ujc.scarab.protocol.{EbPoint, HfcHeader}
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
    * it is accepted by, and if [[LeiosCentral.relaying]] has it so too.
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

/** One downstream peer's LeiosNotify queue, its credits and what it has been announced
  * (`OutgoingLeiosNotify` and the credit counter, `NodeToNode.hs` 408-428 and 769-785 at
  * ouroboros-consensus 2416493b): `credits` the requests no reply is queued for yet, `messages` the
  * replies queued, served first in first out, `announced` the points whose announcement was queued
  * to this peer with the parts since offered, and `announcingBlocks` the hashes of the announcing
  * blocks queued to it with their slots, each kept to the immutable tip.
  */
final case class LeiosNotifyOutgoing(
    credits: Int,
    messages: Fifo[Reply],
    announced: SortedMap[EbPoint, Set[OfferedPart]],
    announcingBlocks: Map[Bytes, Word64]
):
  /** `incr`: one credit more, none where the peer already holds `depth`. */
  def requested(depth: Int): Option[LeiosNotifyOutgoing] =
    Option.unless(credits == depth)(copy(credits = credits + 1))

  /** `tryEnqueue` through the peer's `QueueAnnouncementView` (`Announcements.hs` 404-414 and
    * `NodeToNode.hs` 797-813): the announcement queued and its point recorded, keeping what was
    * offered for it; none where the peer has no credit, which drops it and records nothing.
    */
  def announcing(anc: AnnouncingHeader): Option[LeiosNotifyOutgoing] =
    Option.when(credits > 0)(
      LeiosNotifyOutgoing(
        credits - 1,
        messages.enqueue(Reply.Announcement(HfcHeader.Dijkstra(anc.header.raw))),
        announced.updatedWith(anc.fields.point)(_.orElse(Some(Set.empty))),
        announcingBlocks.updated(anc.headerHash, anc.fields.election.slot)
      )
    )

  /** `offer` and the pump's enqueue (`NodeToNode.hs` 885-933 at ouroboros-consensus 2416493b): the
    * offer of `part` of `point`, `reply`, is queued and recorded where the announcement at the
    * point is still relayed (`relay`, [[LeiosCentral.relaying]]), this peer was announced the
    * point, the part was not offered to it, and it has a credit; otherwise it is dropped.
    * rc-2026w49 offers what the node acquires wherever the notify log still holds the announcement
    * of its point, and only there, so that a peer was sent the announcement before the offer, with
    * no lead from the immutable tip (`leiosOfferRelay`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Leios/NotifyLog.hs:180-217`): its node reads no `LeiosMinOfferLead`.
    */
  def offering(
      point: EbPoint,
      part: OfferedPart,
      reply: Reply,
      relay: ShouldRelay
  ): LeiosNotifyOutgoing =
    relay match
      case ShouldRelay.DoNotRelay => this
      case ShouldRelay.DoRelay =>
        announced.get(point) match
          case Some(offered) if !offered.contains(part) && credits > 0 =>
            LeiosNotifyOutgoing(
              credits - 1,
              messages.enqueue(reply),
              announced.updated(point, offered + part),
              announcingBlocks
            )
          case Some(_) | None => this

  /** The pump's enqueue of a vote of the vote state's subscription (`pumpNext`'s `getNextVote`,
    * `NodeToNode.hs` 859 and 915-933): `MsgLeiosVotes` of the one vote, queued where this peer was
    * sent the vote's announcing block and has a credit, dropped otherwise. The reference relays one
    * ordered log to each peer, in which a vote comes only after its announcement
    * (`leiosNotifyServer`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Network/NodeToNode/LeiosNotify.hs:191-223`), and its client disconnects a
    * peer that sends a vote for an announcing block it did not send (`checkLeiosVotes`,
    * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Client/State.hs:474-477`): a queue that dropped
    * the announcement for want of a credit must not send the vote. The vote goes only while it is
    * still relayed (`relay`): rc-2026w49 relays a vote until its deadline, the end of its window
    * (`recordVote` appends it to the log until `voteValidUntil`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Leios/VoteState.hs:349-364`, `voteUntil` of `leiosVoteWindow`,
    * `Client/State.hs:434-447`), and its client disconnects a peer whose vote arrives more than
    * `voteLateGrace` after it (`ExnLeiosVoteTooLate`, `Client/State.hs:365-376, 502-503`).
    */
  def voting(vote: Vote, relay: ShouldRelay): LeiosNotifyOutgoing =
    relay match
      case ShouldRelay.DoNotRelay => this
      case ShouldRelay.DoRelay =>
        if credits > 0 && announcingBlocks.contains(vote.announcingRbHash.bytes) then
          copy(credits = credits - 1, messages = messages.enqueue(Reply.Vote(vote)))
        else this

  /** `next`: the first queued reply, and the queue without it. */
  def next: Option[(Reply, LeiosNotifyOutgoing)] =
    messages.dequeueOption.map((reply, rest) => (reply, copy(messages = rest)))

  /** `pruneAnnounced` (`NodeToNode.hs` 857-882): without the points below the immutable tip's slot,
    * the origin's 0.
    */
  def prunedTo(immTip: Option[Word64]): LeiosNotifyOutgoing =
    val tip = immTip.fold(BigInt(0))(_.toBigInt)
    copy(
      announced = announced.dropWhile((point, _) => point.slot.toBigInt < tip),
      announcingBlocks = announcingBlocks.filter((_, slot) => slot.toBigInt >= tip)
    )

object LeiosNotifyOutgoing:
  /** `emptyOutgoingLeiosNotify`, with no credit. */
  val empty: LeiosNotifyOutgoing = LeiosNotifyOutgoing(0, Fifo.empty, SortedMap.empty, Map.empty)

  /** One peer's queue, the `TVar` of `OutgoingLeiosNotify` (`NodeToNode.hs` 408-428): a reply is
    * queued only through [[modify]], which wakes a [[next]] that waits whenever it leaves a reply
    * queued, in the same step as the change, which no cancellation splits, so a reply queued is
    * never missed; [[poll]] and [[next]] take one. A wake left over makes a later wait look again,
    * and find what the state holds.
    */
  final class Cell[F[_]] private (state: Ref[F, LeiosNotifyOutgoing], wake: Queue[F, Unit])(using
      F: Concurrent[F]
  ):
    def get: F[LeiosNotifyOutgoing] = state.get

    def modify[A](f: LeiosNotifyOutgoing => (LeiosNotifyOutgoing, A)): F[A] =
      state.flatModify { o =>
        val (next, a) = f(o)
        (next, wake.tryOffer(()).whenA(next.messages.nonEmpty).as(a))
      }

    def update(f: LeiosNotifyOutgoing => LeiosNotifyOutgoing): F[Unit] = modify(o => (f(o), ()))

    /** The first queued reply, taken only if there is one. */
    def poll: F[Option[Reply]] =
      state.modify(o => o.next.fold((o, Option.empty[Reply]))((reply, rest) => (rest, Some(reply))))

    /** The first queued reply, waiting for one. */
    def next: F[Reply] = poll.flatMap(_.fold(wake.take *> next)(F.pure))

  object Cell:
    def of[F[_]: Concurrent](initial: LeiosNotifyOutgoing): F[Cell[F]] =
      (Ref.of[F, LeiosNotifyOutgoing](initial), Queue.bounded[F, Unit](1)).mapN(new Cell(_, _))

  /** The reply an acquisition is offered as, and the part it offers (`leiosOfferRelay`,
    * ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/NotifyLog.hs:200-217`).
    */
  def offer(acquisition: LeiosAcquisition): (EbPoint, OfferedPart, Reply) =
    acquisition match
      case LeiosAcquisition.Eb(point, size, _, _) =>
        (point, OfferedPart.Body, Reply.BlockOffer(point, Word32.wrap(size.toLong)))
      case LeiosAcquisition.EbTxs(point) =>
        (point, OfferedPart.Closure, Reply.BlockTxsOffer(point))

/** The node's central announcement state (`CentralState`, `LeiosDemoLogic/Announcements.hs` 238-268
  * at ouroboros-consensus 2416493b): the announcements it counted as itself (`selfPeer`), each
  * running LeiosNotify server's queue (`queues`), and for each election the peers its first
  * announcement went to (`gate`), the only ones a second is sent to. Every election before
  * `prunedTo` is forgotten, and an announcement of one is ignored (`prunedTo`, ouroboros-consensus
  * ee9649b0 `Ouroboros/Consensus/Leios/AnnounceState.hs:74-75`). `relayPrunedAt` is when what is
  * relayed was last pruned, in picoseconds since the Unix epoch, 0 before that (`notifyPrunedAt`,
  * `Ouroboros/Consensus/Leios/NotifyLog.hs:97, 121` there; [[LeiosNotifyRelay.deadlinePruner]]).
  */
final case class LeiosCentral[F[_]](
    selfPeer: LeiosAnnouncements[AnnouncingHeader],
    queues: Map[Unique.Token, LeiosNotifyOutgoing.Cell[F]],
    gate: SortedMap[ElId, Set[Unique.Token]],
    prunedTo: Word64,
    relayPrunedAt: BigInt
):
  /** Whether what is worth relaying until `until` still is: unless it was pruned past already, so
    * for up to [[LeiosNotifyRelay.DeadlinePrunerInterval]] after that time, and at the time itself
    * even as it is pruned (`appendNotifyLog`'s `unless (expires < prunedAt)` and `pruneNotifyLog`
    * 's `spanAntitone (< now)`, ouroboros-consensus ee9649b0
    * `Ouroboros/Consensus/Leios/NotifyLog.hs:129-138, 192-199`).
    */
  def relaying(until: BigInt): ShouldRelay =
    if until < relayPrunedAt then ShouldRelay.DoNotRelay else ShouldRelay.DoRelay

  /** `pruneNotifyLog` 's time, which never moves back (`NotifyLog.hs:194` at ouroboros-consensus
    * ee9649b0). A peer's queue holds only replies to requests it has made, which are sent at once,
    * so none is taken back out of it.
    */
  def relayPruned(now: BigInt): LeiosCentral[F] = copy(relayPrunedAt = relayPrunedAt.max(now))

  /** `pruneCentralState` (`Announcements.hs` 284-293): the elections below the immutable tip go. */
  def prunedToImmTip(immTip: Word64): LeiosCentral[F] =
    copy(
      selfPeer = selfPeer.prunedToImmTip(immTip),
      gate = gate.dropWhile((el, _) => el.slot.toBigInt < immTip.toBigInt),
      prunedTo = immTip
    )

  /** The election's announcements with `anc`, and the central ones, where `anc` is new: none for a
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

  /** `insertPeerCentral` (`Announcements.hs` 295-306). */
  def inserted(peer: Unique.Token, queue: LeiosNotifyOutgoing.Cell[F]): LeiosCentral[F] =
    copy(queues = queues.updated(peer, queue))

  /** `deletePeerCentral` (`Announcements.hs` 308-318): its queue, and the peer from the gate. */
  def deleted(peer: Unique.Token): LeiosCentral[F] =
    copy(
      queues = queues - peer,
      gate = gate.flatMap((el, peers) => Option.when(peers != Set(peer))(el -> (peers - peer)))
    )

object LeiosCentral:
  def empty[F[_]]: LeiosCentral[F] =
    LeiosCentral(
      LeiosAnnouncements.empty[AnnouncingHeader],
      Map.empty,
      SortedMap.empty,
      Word64.clamped(0),
      BigInt(0)
    )

  /** `onAnnouncementCentral` (`Announcements.hs` 338-414 at 2416493b): an announcement the node had
    * not counted is counted, relayed at once where it still is, then published locally
    * (`publishLocally`); a repeat, a third for its election, or one of an election pruned already
    * ([[LeiosCentral.counting]]) changes nothing. An election's first announcement goes to every
    * peer whose server runs and has a credit, which the gate records; its second, the equivocation,
    * only to the peers the first went to.
    *
    * What is owed for the announcement is admitted first, by `admit`, which is given the election's
    * announcements with this one, or none where it is not counted, and which does not wait: the
    * reference accepts, admits and appends to the relays' log in one transaction
    * (`onForgedLeiosEb`, ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/Kernel.hs:612-636`,
    * and `enqueueLeiosAnnouncement`, 553-567, with `onValidAnnouncement`,
    * `Leios/AnnounceState.hs:111-137`). Where its queue is full nothing is counted, relayed or
    * published, the central state is released, and all of it is tried again once the queue has
    * changed, as STM retries. Only that wait can be cancelled. Where nothing is admitted any more
    * the announcement is not counted, and the answer says why.
    *
    * Each try reads what is pruned. The announcement is relayed where it was young enough when it
    * was validated, `relayUntil` then the time until which it is relayed ([[ShouldRelay.until]]),
    * and what is relayed was not pruned past that time as it is accepted ([[relaying]]): the
    * reference gives the log that time, which the log refuses once it was pruned past it
    * (`onValidAnnouncement`, `Leios/AnnounceState.hs:126-130`, and `appendNotifyLog`,
    * `Leios/NotifyLog.hs:129-138` there). One not relayed is counted all the same.
    */
  def announced[F[_]](
      central: AtomicCell[F, LeiosCentral[F]],
      relayUntil: Option[BigInt],
      anc: AnnouncingHeader,
      admit: Option[ElState[AnnouncingHeader]] => F[Admission[F]],
      publishLocally: F[Unit]
  )(using F: Async[F]): F[Either[Admission.Unadmitted, Unit]] =
    val el = anc.fields.election
    def tryEnqueue(queue: LeiosNotifyOutgoing.Cell[F]): F[Boolean] =
      queue.modify(o => o.announcing(anc).fold((o, false))((_, true)))
    def send(st: LeiosCentral[F], elSt: ElState[AnnouncingHeader]): F[Set[Unique.Token]] =
      elSt match
        case ElState.OneAnnouncement(_) =>
          st.queues.toVector
            .traverseFilter((peer, queue) => tryEnqueue(queue).map(Option.when(_)(peer)))
            .map(_.toSet)
        case ElState.TwoAnnouncements(_, _) =>
          st.gate
            .getOrElse(el, Set.empty)
            .toVector
            .flatMap(st.queues.get)
            .traverse_(tryEnqueue)
            .as(Set.empty)
    def accept(
        st: LeiosCentral[F],
        elSt: ElState[AnnouncingHeader],
        self: LeiosAnnouncements[AnnouncingHeader]
    ): F[LeiosCentral[F]] =
      relayUntil
        .fold(ShouldRelay.DoNotRelay)(st.relaying)
        .match
          case ShouldRelay.DoNotRelay => F.pure(Set.empty[Unique.Token])
          case ShouldRelay.DoRelay    => send(st, elSt)
        .flatMap { sent =>
          // `insertElBimapLs`: no entry for an empty set
          val gate =
            if sent.isEmpty then st.gate
            else st.gate.updated(el, st.gate.getOrElse(el, Set.empty) ++ sent)
          publishLocally.as(st.copy(selfPeer = self, gate = gate))
        }
    // the wait for room, or how it ended
    val attempt: F[Either[F[Unit], Either[Admission.Unadmitted, Unit]]] =
      central.evalModify { st =>
        val counted = st.counting(anc)
        admit(counted.map(_._1)).flatMap {
          case Admission.Full(changed) => F.pure((st, changed.asLeft))
          case Admission.Refused(why)  => F.pure((st, why.asLeft.asRight))
          case Admission.Admitted() =>
            counted.fold(F.pure(st))(accept(st, _, _)).map((_, ().asRight.asRight))
        }
      }
    F.uncancelable(poll =>
      F.untilDefinedM(attempt.flatMap {
        case Left(changed) => poll(changed).as(None)
        case Right(ended)  => F.pure(Some(ended))
      })
    )

/** The node's LeiosNotify servers (`hLeiosNotifyServer`, `NodeToNode.hs` 769-936 at
  * ouroboros-consensus 2416493b) over the central announcement state, the node's acquisitions, the
  * immutable tip's slot and the onset of a slot.
  */
private[node] object LeiosNotifyRelay:
  /** How often [[deadlinePruner]] runs, so how long after its time the node may still relay
    * something (`leiosDeadlinePrunerInterval`,
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:1093-1097`
    * at ouroboros-consensus ee9649b0).
    */
  val DeadlinePrunerInterval: FiniteDuration = 1.second

  /** `leiosDeadlinePruner` (`NodeKernel.hs:1072-1091` at ouroboros-consensus ee9649b0): at one time
    * read, the vote state's votes past their deadline pruned by `pruneVotes`, first, so that it
    * takes no vote that would then not be relayed, and then what `central` relays; every
    * [[DeadlinePrunerInterval]]. The votes each client remembers of its peer are not pruned here.
    */
  def deadlinePruner[F[_]](central: AtomicCell[F, LeiosCentral[F]], pruneVotes: BigInt => F[Unit])(
      using F: Async[F]
  ): F[Nothing] =
    (Clock[F].realTimeInstant
      .map(LeiosNotifyHandling.picos)
      .flatMap(now => pruneVotes(now) *> central.update(_.relayPruned(now))) *>
      F.sleep(DeadlinePrunerInterval)).foreverM

  /** One run of a peer's server: the node's acquisitions and the vote state's votes subscribed to
    * (`subscribeEbNotifications`, `subscribeVotes`) and an empty queue made, which is registered
    * with the central state for the run's life (`insertPeerCentral`, and `deletePeerCentral` in the
    * pump's `finally`). Its replies count requests into credits (`incr`) and take the queue's next
    * reply (`next`); its pump takes whichever of an acquisition and a vote comes first
    * (`pumpNext`), pruning first what the peer was announced to the immutable tip: an acquisition
    * becomes an offer, dropped where the announcement at its point is relayed no more, what is
    * relayed having been pruned past `maxAnnouncementAgeSend` from the onset of its slot,
    * `slotOnset`, in picoseconds since the Unix epoch ([[LeiosCentral.relaying]]), where it was not
    * announced to the peer, was offered to it already, or finds it with no credit; a vote becomes
    * `MsgLeiosVotes` of it, dropped where that is so of its deadline, `voteDeadline` of the
    * election slot of the announcing block it is for, as this peer was sent it (none where the
    * immutable tip cannot place that slot's window), where the peer was not sent that block, or has
    * no credit.
    */
  def server[F[_]](
      central: AtomicCell[F, LeiosCentral[F]],
      acquisitions: Resource[F, Queue[F, LeiosAcquisition]],
      votes: Resource[F, Queue[F, Vote]],
      immutableTip: F[Option[Word64]],
      slotOnset: BigInt => F[BigInt],
      voteDeadline: Word64 => F[Option[BigInt]],
      limits: LeiosAnnouncementAgeLimits,
      depth: Int = LeiosNotifyServer.PipelineDepth
  )(using F: Async[F]): Resource[F, LeiosNotifyServer.Replies[F]] =
    for
      subscription <- acquisitions
      voted <- votes
      queue <- Resource.eval(LeiosNotifyOutgoing.Cell.of[F](LeiosNotifyOutgoing.empty))
      peer <- Resource.eval(F.unique)
      _ <- Resource.make(central.update(_.inserted(peer, queue)))(_ =>
        central.update(_.deleted(peer))
      )
    yield new LeiosNotifyServer.Replies[F]:
      def requested: F[Requested] =
        queue.modify(o =>
          o.requested(depth)
            .fold((o, Requested.Excessive(depth): Requested))((_, Requested.NotExcessive))
        )

      def next: F[Reply] = queue.next

      def poll: F[Option[Reply]] = queue.poll

      // `pumpNext`'s `readTChan chan <|> getNextVote` (`NodeToNode.hs` 838-859): an acquisition
      // whenever one is ready, a vote only when none is, each taken once
      def pump: F[Unit] = F.tailRecM(Option.empty[Vote])(held => step(held).map(Left(_)))

      /** One turn of the pump, with the vote taken already and not yet given its turn, `held`: a
        * acquisition ready is moved first and the vote kept; with none, the held vote, or a vote
        * ready, is moved. With neither source ready, the pump waits for either; a vote the wait
        * takes is held, so that the acquisitions ready by then go before it, as the reference's
        * left-biased choice, read again in each transaction, has them. No item is dropped here:
        * only a peer without a credit drops one (the pump's `when (c > 0)`).
        */
      private def step(held: Option[Vote]): F[Option[Vote]] =
        subscription.tryTake.flatMap {
          case Some(acquired) => moved(Left(acquired)).as(held)
          case None =>
            held match
              case Some(vote) => moved(Right(vote)).as(None)
              case None =>
                voted.tryTake.flatMap {
                  // held for one more look at the acquisitions
                  case Some(vote) => F.pure(Some(vote))
                  case None =>
                    F.racePair(subscription.take, voted.take)
                      .flatMap {
                        case Left((won, other)) =>
                          (settled(won), other.cancel *> other.join.flatMap(settled)).tupled
                        case Right((other, won)) =>
                          (other.cancel *> other.join.flatMap(settled), settled(won)).tupled
                      }
                      .flatMap((acquired, vote) => acquired.traverse_(n => moved(Left(n))).as(vote))
                }
        }

      /** The acquisition or the vote into the peer's queue, the announced points pruned first; an
        * offer relayed as long as the announcement at its point, a vote until its deadline, each as
        * what is relayed was last pruned. A vote whose announcing block this peer was sent only
        * after the queue is read here is dropped, as one that came before its announcement.
        */
      private def moved(next: Either[LeiosAcquisition, Vote]): F[Unit] =
        val relayed = next match
          case Left(acquired) =>
            val (point, part, reply) = LeiosNotifyOutgoing.offer(acquired)
            (slotOnset(point.slot.toBigInt), central.get).mapN((onset, held) =>
              (o: LeiosNotifyOutgoing) =>
                o.offering(point, part, reply, held.relaying(limits.relayedUntil(onset)))
            )
          case Right(vote) =>
            (
              queue.get.flatMap(
                _.announcingBlocks.get(vote.announcingRbHash.bytes).flatTraverse(voteDeadline)
              ),
              central.get
            ).mapN((deadline, held) =>
              (o: LeiosNotifyOutgoing) =>
                o.voting(vote, deadline.fold(ShouldRelay.DoNotRelay)(held.relaying))
            )
        (immutableTip, relayed).flatMapN((tip, into) => queue.update(o => into(o.prunedTo(tip))))

      private def settled[A](outcome: Outcome[F, Throwable, A]): F[Option[A]] = outcome match
        case Outcome.Succeeded(fa) => fa.map(Some(_))
        case Outcome.Canceled()    => F.pure(None)
        case Outcome.Errored(e)    => F.raiseError(e)
