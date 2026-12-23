// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.{Applicative, Order}
import cats.data.NonEmptyVector
import cats.effect.{Async, Clock, Deferred, Ref, Resource}
import cats.effect.std.{AtomicCell, Queue}
import cats.mtl.{Handle, Raise}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.concurrent.SignallingRef
import scala.collection.immutable.{SortedMap, SortedSet}
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  AcceptedAnnouncement,
  AnnouncementFields,
  AnnouncingHeader,
  ElId,
  IsBigLedgerPeer,
  LeiosAcquisition,
  LeiosAnnounceState,
  LeiosFetchLogic,
  LeiosFetchRequest,
  LeiosOrders,
  LeiosOutstanding,
  LocalWrites,
  LeiosRollForward,
  PeerOffer,
  TwoCertificationClaims
}
import xyz.kd5ujc.scarab.consensus.leios.fetch.WorkCapacities
import xyz.kd5ujc.scarab.crypto.bls.RbHash
import xyz.kd5ujc.scarab.network.{
  LeiosFetchJob,
  LeiosFetchJobActions,
  LeiosFetchPipelined,
  LeiosFetchRequestHandler,
  NetworkError,
  Protocols
}
import xyz.kd5ujc.scarab.node.leiosfetch.WriteReceipts
import xyz.kd5ujc.scarab.protocol.{
  ChainSync,
  EbHash,
  EbPoint,
  LeiosFetchRefusal,
  LeiosWireError,
  ProtocolError,
  TxBitmaps
}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word16, Word64}
import xyz.kd5ujc.scarab.storage.{LeiosStore, LeiosStoreError}

import LeiosOrders.given

/** One registration of an upstream peer with the decision loop, from when the first of its
  * mini-protocols registers it until it is unregistered (`LeiosPeerLifetimeId`,
  * `MiniProtocol/LeiosFetch/Kernel.hs:169-183` of ouroboros-consensus d6856cd1). What the fetch
  * logic holds of a peer is keyed by this rather than by the peer, which the peer's later
  * registrations share: an answer taken in while the peer registers again must not act on the new
  * registration. They order by their peer first.
  */
final case class LeiosPeerLifetimeId[P](peer: P, registration: Long) derives CanEqual

object LeiosPeerLifetimeId:
  given [P: Order]: Order[LeiosPeerLifetimeId[P]] =
    Order.whenEqual(Order.by(_.peer), Order.by(_.registration))

/** What the fetch logic knows of one upstream peer, for one registration of it (`LeiosFetchPeer`,
  * `Kernel.hs:185-203` at d6856cd1): whether it is a big-ledger peer, its offers by point, the
  * requests the decision assigned it that its LeiosFetch client has not sent yet, the elections it
  * claimed a certificate for, and the newest header of the latest ChainSync jump it accepted.
  */
final class LeiosPeerVars[F[_]] private (
    val whetherBigLedgerPeer: IsBigLedgerPeer,
    val offerings: AtomicCell[F, SortedMap[EbPoint, PeerOffer]],
    val certificationClaims: AtomicCell[F, SortedMap[ElId, EbHash]],
    val jumpedThrough: Ref[F, ChainSync.Point],
    val requestsToSend: LeiosRequestsToSend[F]
)

object LeiosPeerVars:
  /** The `fresh` of `withLeiosFetchPeer` (`Kernel.hs:265-271` at d6856cd1). */
  def create[F[_]: Async](isBig: IsBigLedgerPeer): F[LeiosPeerVars[F]] =
    (
      AtomicCell[F].of(SortedMap.empty[EbPoint, PeerOffer]),
      AtomicCell[F].of(SortedMap.empty[ElId, EbHash]),
      Ref.of[F, ChainSync.Point](ChainSync.Point.Origin),
      LeiosRequestsToSend.create[F]
    ).mapN(new LeiosPeerVars(isBig, _, _, _, _))

/** The requests the decision assigned one peer that its LeiosFetch client has not sent yet, and the
  * client's stop: `requestsToSend` of `LeiosPeerVars` (`LeiosDemoTypes.hs` 481 of
  * ouroboros-consensus 2416493b, a `StrictTVar (Seq LeiosFetchRequest)`) and the `Terminate` of the
  * control message, which `nextLeiosFetchClientCommand` reads in one STM transaction, the stop
  * first (`LeiosDemoLogic.hs` 716-794; `Ouroboros/Consensus/Network/NodeToNode.hs` 937-944). One
  * cell holds both, so that the stop and the next request are one decision, polled or awaited: once
  * stopped, the client is given the stop, whatever was queued before or after it.
  */
final class LeiosRequestsToSend[F[_]] private (cell: Ref[F, LeiosRequestsToSend.State[F]])(using
    F: Async[F]
):
  import LeiosRequestsToSend.{State, Taken}

  /** The decision's new requests, after those queued already (`modifyTVar requestsToSend (<>
    * reqs)`, `Ouroboros/Consensus/NodeKernel.hs` 641). After the stop they are never sent.
    */
  def offer(requests: NonEmptyVector[LeiosFetchRequest]): F[Unit] =
    F.uncancelable { _ =>
      Deferred[F, Unit].flatMap { fresh =>
        cell.flatModify {
          case State.Open(queued, changed) =>
            (State.Open(queued ++ requests.toVector, fresh), changed.complete(()).void)
          case stopped @ State.Stopped() => (stopped, F.unit)
        }
      }
    }

  /** The control message's `Terminate`, written here by whoever runs the client: its next
    * instruction, polled or awaited, is the stop. The stop is decided here, so it is written no
    * later than the client is told to stop anywhere else: a request queued between a stop recorded
    * elsewhere and this write would still be sent. It holds for the life of these vars.
    */
  def terminate: F[Unit] =
    F.uncancelable(_ =>
      cell.flatModify {
        case State.Open(_, changed)    => (State.Stopped(), changed.complete(()).void)
        case stopped @ State.Stopped() => (stopped, F.unit)
      }
    )

  /** The stop, else the oldest request, taken in the same step; else the wait for a change. */
  private def attempt: F[Either[F[Unit], Taken]] =
    cell.modify {
      case stopped @ State.Stopped() => (stopped, Right(Taken.Stop))
      case open @ State.Open(queued, changed) =>
        queued.headOption.fold((open, Left(changed.get)))(request =>
          (State.Open(queued.drop(1), changed), Right(Taken.Request(request)))
        )
    }

  /** `checkOrBlock`: the stop or a request when one is ready, without waiting. */
  def tryTake: F[Option[Taken]] = attempt.map(_.toOption)

  /** `awaitStopOrRequest`: the stop or a request, waiting for one. A cancelled wait takes nothing.
    */
  def take: F[Taken] =
    F.uncancelable { poll =>
      F.tailRecM(())(_ =>
        attempt.flatMap {
          case Right(taken)  => F.pure(Right(taken))
          case Left(changed) => poll(changed).as(Left(()))
        }
      )
    }

object LeiosRequestsToSend:
  /** What the client is given next: the stop, or the oldest request queued. */
  enum Taken:
    case Stop
    case Request(request: LeiosFetchRequest)

  /** The requests queued and the signal of their next change, until the stop. */
  private enum State[F[_]]:
    case Open(queued: Vector[LeiosFetchRequest], changed: Deferred[F, Unit])
    case Stopped()

  /** `newTVarIO Seq.empty` (`LeiosDemoTypes.hs` 503): no request, not stopped. */
  def create[F[_]: Async]: F[LeiosRequestsToSend[F]] =
    Deferred[F, Unit].flatMap(changed =>
      Ref.of[F, State[F]](State.Open(Vector.empty, changed)).map(new LeiosRequestsToSend(_))
    )

/** An announcement the node accepted as new and as proving no equivocation, which
  * [[LeiosFetchKernel.registered]] has yet to act on: what it names, and the onset of its slot
  * since the system start where that is known.
  */
final case class LeiosAnnouncementToFocus(fields: AnnouncementFields, onset: Option[FiniteDuration])

/** The node's LeiosFetch state, which its peers' mini-protocols share (`LeiosFetchKernel`,
  * `MiniProtocol/LeiosFetch/Kernel.hs:151-167`, and the state of `LeiosFetchClientContext`,
  * `Client/Replies.hs:146-167`, of ouroboros-consensus d6856cd1):
  *
  *   - `outstanding`: the decision's state, an `MVar` there, held here so that a step may run
  *     effects while it holds it. Whoever holds it waits for nothing but a clock, the node's
  *     immutable tip and other cells' short updates;
  *   - `ready`: the signal that wakes the decision loop, an `MVar ()` there;
  *   - `registrations`: the upstream peers the decision assigns requests to
  *     ([[LeiosFetchShared.Registrations]]);
  *   - `prunedSlot`: the slot the peers' offers and claims were last pruned to. Nothing older is
  *     recorded afterwards;
  *   - `txCache`: the node's transaction cache ([[LeiosTxCache]]), which the same handlers and the
  *     voting thread update;
  *   - `announcements`: the announcements the node accepted, with when, which the voter reads
  *     (`AnnounceState`, ouroboros-consensus a65b396b
  *     `Ouroboros/Consensus/Leios/AnnounceState.hs:71-201`);
  *   - `receipts`: what the node is writing and the tasks that settle it, and its queues of
  *     announcements to focus and of endorser blocks it forged ([[leiosfetch.WriteReceipts]];
  *     `pending` and `localForges` of the runtime's facts and `lfcReceiptTasks`,
  *     ouroboros-consensus ee9649b0), claimed and read while `outstanding` is held;
  *   - `acquisitions`: where what is acquired is emitted, while `outstanding` is held.
  */
final class LeiosFetchShared[F[_], P: Order] private (
    val outstanding: AtomicCell[F, LeiosOutstanding[LeiosPeerLifetimeId[P]]],
    val ready: Queue[F, Unit],
    registrations: Ref[F, LeiosFetchShared.Registrations[F, P]],
    prunedSlot: Ref[F, Word64],
    val txCache: LeiosTxCache[F],
    val announcements: SignallingRef[F, LeiosAnnounceState],
    val receipts: WriteReceipts[F],
    acquisitions: LeiosAcquisitions[F]
)(using F: Async[F]):
  /** `tryPutMVar readyVar ()`: wake the decision loop, unless it is woken already. */
  def wake: F[Unit] = ready.tryOffer(()).void

  /** The registered peers. A peer gone from them is never in them again under the same key, and is
    * taken from them only while [[outstanding]] is held ([[bracketPeer]]).
    */
  def peers: F[SortedMap[LeiosPeerLifetimeId[P], LeiosPeerVars[F]]] =
    registrations.get.map(_.peers)

  /** `outstanding` changed by `f`, and what `f` says was acquired emitted before it is released, as
    * one step that no cancellation splits: neither the new state nor its emission happens without
    * the other.
    */
  def settle(
      f: LeiosOutstanding[LeiosPeerLifetimeId[P]] => (
          LeiosOutstanding[LeiosPeerLifetimeId[P]],
          Vector[LeiosAcquisition]
      )
  ): F[Unit] = settleBeside((_, o) => f(o))

  /** [[settle]], with what the node is writing in the same step. */
  def settleBeside(
      f: (LocalWrites, LeiosOutstanding[LeiosPeerLifetimeId[P]]) => (
          LeiosOutstanding[LeiosPeerLifetimeId[P]],
          Vector[LeiosAcquisition]
      )
  ): F[Unit] =
    F.uncancelable(_ =>
      outstanding.evalUpdate(o =>
        receipts.writes.flatMap { writes =>
          val (next, acquired) = f(writes, o)
          acquisitions.emit(acquired).as(next)
        }
      )
    )

  /** The announcement `anc`, new to the node, accepted as validated at `validatedAt`, in
    * picoseconds since the Unix epoch (`onValidAnnouncement`'s write, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Leios/AnnounceState.hs:122-126`, whose `announcementAge` is the distance
    * from its election slot's onset to its validation).
    */
  def accepted(anc: AnnouncingHeader, validatedAt: BigInt): F[Unit] =
    RbHash
      .fromBytes(anc.headerHash)
      .traverse_(rbHash =>
        announcements.update(
          _.accept(AcceptedAnnouncement(anc.fields.election, rbHash, validatedAt))
        )
      )

  /** The time a validation of an announcement is stamped with, before the central state is asked:
    * the wall clock in picoseconds since the Unix epoch.
    */
  def validatedNow: F[BigInt] = Clock[F].realTimeInstant.map(LeiosNotifyHandling.picos)

  /** `recordLeiosOffer` (`Kernel.hs:296-311` at d6856cd1): the peer's offer, joined with an earlier
    * one of the same point, unless the point is older than what has been pruned; then the decision
    * woken. An offer tracks nothing to fetch on its own: what is pursued comes from announcements
    * and certificates.
    *
    * The pruned slot is read while the offers are held, and [[prunedPeers]] moves it before it
    * prunes them, so an offer older than it is refused here or pruned there.
    */
  def recordOffer(vars: LeiosPeerVars[F], point: EbPoint, offer: PeerOffer): F[Unit] =
    vars.offerings.evalUpdate(offers =>
      prunedSlot.get.map(pruned =>
        if point.slot.toBigInt < pruned.toBigInt then offers
        else LeiosRollForward.recordOffer(offers, point, offer)
      )
    ) *> wake

  /** `noteCertificationClaim` (`Kernel.hs:359-385` at d6856cd1): the peer's claim that `eb` is
    * certified for `el`, or the claim it contradicts. A claim for an election older than what has
    * been pruned is not counted, by the order [[recordOffer]] keeps.
    */
  def noteClaim(
      vars: LeiosPeerVars[F],
      el: ElId,
      eb: EbHash
  ): F[Either[TwoCertificationClaims, Unit]] =
    vars.certificationClaims.evalModify(claims =>
      prunedSlot.get.map(pruned =>
        if el.slot.toBigInt < pruned.toBigInt then (claims, Right(()))
        else
          LeiosRollForward
            .noteCertificationClaim(claims, el, eb)
            .fold(two => (claims, Left(two)), next => (next, Right(())))
      )
    )

  /** The peers' part of `pruneLeiosFetchToImmTip` (`Kernel.hs:658-667` at d6856cd1): nothing older
    * than `immTip` is recorded from now on, the endorser blocks the node forged before it are
    * forgotten once written, then every peer's offers and claims below it go. Both are keyed slot
    * first, so those are a prefix.
    */
  private[node] def prunedPeers(immTip: Word64): F[Unit] =
    val tip = immTip.toBigInt
    prunedSlot.set(immTip) *> receipts.prunedForged(immTip) *> peers.flatMap(
      _.values.toVector.traverse_(vars =>
        vars.offerings.update(_.dropWhile((point, _) => point.slot.toBigInt < tip)) *>
          vars.certificationClaims.update(_.dropWhile((el, _) => el.slot.toBigInt < tip))
      )
    )

  /** `withLeiosFetchPeer` (`Kernel.hs:241-294` at d6856cd1): `use` with the peer's state and the
    * key of its registration, which the first of its mini-protocols makes and the others share.
    * There is no count of users: the first to end unregisters the peer and releases what it had in
    * flight, so that other peers are asked instead. Any still running keep their state, but the
    * decision assigns them nothing more.
    *
    * The peer is unregistered while [[outstanding]] is held, and the decision reads the registered
    * peers while it holds it, so a request is never assigned to a peer whose requests were already
    * released: its answer would never come, and the request would stay in flight forever.
    */
  def bracketPeer[A](peer: P, isBig: IsBigLedgerPeer)(
      use: (LeiosPeerLifetimeId[P], LeiosPeerVars[F]) => F[A]
  ): F[A] =
    Resource
      .make(
        LeiosPeerVars
          .create[F](isBig)
          .flatMap(fresh => registrations.modify(_.registered(peer, fresh)))
      )((id, _) =>
        outstanding.evalUpdate(o =>
          registrations.update(_.unregistered(id)).as(LeiosFetchLogic.removePeer(id, o))
        ) *> wake
      )
      .use(use.tupled)

object LeiosFetchShared:
  /** The registered upstream peers, and what tells the next registration apart from every earlier
    * one (`lfkPeers` and `lfkNextLifetimeId`, `Kernel.hs:154-159` at d6856cd1).
    */
  final case class Registrations[F[_], P] private (
      peers: SortedMap[LeiosPeerLifetimeId[P], LeiosPeerVars[F]],
      next: Long
  ):
    /** The peer's registration where it has one, else a new one with `fresh`. */
    private[LeiosFetchShared] def registered(peer: P, fresh: LeiosPeerVars[F])(using
        P: Order[P]
    ): (Registrations[F, P], (LeiosPeerLifetimeId[P], LeiosPeerVars[F])) =
      peers.minAfter(LeiosPeerLifetimeId(peer, 0L)).filter((id, _) => P.eqv(id.peer, peer)) match
        case Some(existing) => (this, existing)
        case None =>
          val id = LeiosPeerLifetimeId(peer, next)
          (Registrations(peers.updated(id, fresh), next + 1), (id, fresh))

    private[LeiosFetchShared] def unregistered(id: LeiosPeerLifetimeId[P]): Registrations[F, P] =
      copy(peers = peers - id)

  private object Registrations:
    def empty[F[_], P: Order]: Registrations[F, P] =
      given Ordering[LeiosPeerLifetimeId[P]] = Order[LeiosPeerLifetimeId[P]].toOrdering
      new Registrations(SortedMap.empty, 0L)

  /** The state `initial`, pruned to the slot it was pruned to, with no peer. */
  def create[F[_]: Async, P: Order](
      initial: LeiosOutstanding[LeiosPeerLifetimeId[P]],
      txCache: LeiosTxCache[F],
      acquisitions: LeiosAcquisitions[F],
      capacities: WorkCapacities = WorkCapacities.default
  ): F[LeiosFetchShared[F, P]] =
    (
      AtomicCell[F].of(initial),
      Queue.bounded[F, Unit](1),
      Ref.of[F, Registrations[F, P]](Registrations.empty),
      Ref.of[F, Word64](initial.outstandingPrunedSlot),
      SignallingRef[F, LeiosAnnounceState](LeiosAnnounceState.empty),
      WriteReceipts.create[F](capacities)
    ).mapN(new LeiosFetchShared(_, _, _, _, txCache, _, _, acquisitions))

  /** [[create]] with an empty transaction cache and a broadcast of its own. */
  def create[F[_]: Async, P: Order](
      initial: LeiosOutstanding[LeiosPeerLifetimeId[P]]
  ): F[LeiosFetchShared[F, P]] =
    (LeiosTxCache.create[F], LeiosAcquisitions.create[F]).flatMapN(create(initial, _, _))

/** The boundary between the decision and the protocol: the request the decision made as the job the
  * LeiosFetch client sends (`nextLeiosFetchClientCommand`'s `g`, `LeiosDemoLogic.hs` 795-841 at
  * 2416493b). A transactions request goes on the wire as the union of its jobs' offsets, as
  * `offsetsToBitmap` writes it, each window a `Word16` and each mask a `Word64`; the jobs and their
  * commitments stay with the answer's continuation.
  */
object LeiosFetchJobs:
  def of[F[_]: Applicative](
      request: LeiosFetchRequest,
      onBlock: (LeiosFetchRequest.Block, Bytes) => Raise[F, NetworkError] ?=> F[Unit],
      onTxs: (LeiosFetchRequest.BlockTxs, Vector[Bytes]) => Raise[F, NetworkError] ?=> F[Unit]
  ): Either[LeiosWireError, LeiosFetchJob[F]] = request match
    case block: LeiosFetchRequest.Block =>
      Right(LeiosFetchJob.Block(block.point, LeiosFetchJobActions.none, eb => onBlock(block, eb)))
    case txs: LeiosFetchRequest.BlockTxs =>
      bitmaps(txs).map(b =>
        LeiosFetchJob.BlockTxs(
          txs.point,
          b,
          LeiosFetchJobActions.none,
          answer => onTxs(txs, answer)
        )
      )

  /** The wire bitmaps of a transactions request's jobs. */
  def bitmaps(request: LeiosFetchRequest.BlockTxs): Either[LeiosWireError, TxBitmaps] =
    val offsets =
      request.jobs.foldLeft(SortedSet.empty[Int])((all, job) => all ++ job.offsets.toSortedSet)
    LeiosFetchLogic
      .offsetsToBitmap(offsets)
      .traverse((window, mask) =>
        (Word16.from(BigInt(window)), Word64.from(BigInt(mask) & Word64.Max)).tupled
      )
      .map(TxBitmaps(_))

  /** The client's next instruction, waiting until there is one (`next`,
    * `MiniProtocol/LeiosFetch/Client.hs:102-103` of ouroboros-consensus ee9649b0): its result once
    * the client is told to stop, else the peer's next request to send as its job. The stop and the
    * request are one decision of `requests` ([[LeiosRequestsToSend]]), the stop first.
    */
  def next[F[_]](
      requests: LeiosRequestsToSend[F],
      job: LeiosFetchRequest => Either[LeiosWireError, LeiosFetchJob[F]]
  )(using
      F: Async[F],
      raise: Raise[F, NetworkError]
  ): F[LeiosFetchPipelined.Instruction[F, Unit]] =
    requests.take.flatMap {
      case LeiosRequestsToSend.Taken.Stop => F.pure(Left(()))
      case LeiosRequestsToSend.Taken.Request(request) =>
        job(request).fold(
          e => NetworkError.IllegalTransition(Protocols.LeiosFetch, ProtocolError.Leios(e)).raise,
          j => F.pure(Right(j))
        )
    }

/** The LeiosFetch server's answers, from the node's endorser-block store (`serveEb` and `serveTxs`,
  * `Ouroboros/Consensus/Network/NodeToNode/LeiosFetch.hs:114-153` of ouroboros-consensus d6856cd1).
  * A body is answered with the bytes the store holds, as they arrived, never decoded. Transactions
  * are answered ascending by offset; the store must hold every offset asked for, or the request
  * named what this node never offered, and the refusal names the ones it lacks.
  */
object LeiosFetchStoreHandler:
  def apply[F[_]](store: LeiosStore[F])(using F: Async[F]): LeiosFetchRequestHandler[F] =
    new LeiosFetchRequestHandler[F]:
      def block(point: EbPoint)(using Raise[F, NetworkError]): F[Bytes] =
        stored(store.lookupEbBody(point)).flatMap {
          case None        => refused(LeiosFetchRefusal.UnknownBlockRequested(point))
          case Some(bytes) => F.pure(bytes)
        }

      def blockTxs(point: EbPoint, bitmaps: TxBitmaps)(using
          Raise[F, NetworkError]
      ): F[Vector[Bytes]] =
        val offsets = SortedSet.from(
          LeiosFetchLogic.bitmapOffsets(
            bitmaps.windows.map((w, m) => (w.toInt, m.toBigInt.longValue))
          )
        )
        stored(store.batchRetrieveTxs(point, offsets)).flatMap { held =>
          val missing = offsets.diff(held.keySet)
          if missing.isEmpty then F.pure(held.values.toVector)
          else refused(LeiosFetchRefusal.UnknownTxsRequested(point, missing.toVector))
        }

      private def stored[A](
          read: Raise[F, LeiosStoreError] ?=> F[A]
      )(using Raise[F, NetworkError]): F[A] =
        Handle
          .allow[LeiosStoreError](read)
          .rescue(e => refused[F, A](LeiosFetchRefusal.Store(e)))

  private def refused[F[_], A](refusal: LeiosFetchRefusal)(using Raise[F, NetworkError]): F[A] =
    NetworkError.LeiosFetchRefused(refusal).raise[F, A]
