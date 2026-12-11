// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.consensus.leios.EbBounds
import cats.effect.{Async, Clock, Deferred, Ref, Resource}
import cats.effect.std.{AtomicCell, Semaphore, Supervisor}
import cats.mtl.Raise
import cats.syntax.all.*
import fs2.Stream
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncingHeader,
  IsBigLedgerPeer,
  LeiosFetchStaticEnv,
  LeiosNotifyPeerState,
  StdGen
}
import xyz.kd5ujc.scarab.network.{
  LeiosFetchInitiator,
  LeiosFetchPipelined,
  LeiosFetchRequestHandler,
  LeiosNotifyInitiator,
  LeiosNotifyPipelined,
  LeiosNotifyServer,
  MuxChannel,
  NetworkError
}
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosNotify, LeiosTxHash}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.node.forge.{ForgedLeiosEb, OnForgedLeiosEb}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}
import xyz.kd5ujc.scarab.storage.{LeiosEbNotification, LeiosStore, LeiosStoreError}
import cats.effect.std.Queue
import xyz.kd5ujc.scarab.crypto.bls.{RbHash, Vote}

/** The Leios build's endorser-block fetch of a node: the fetch logic's state shared by its peers,
  * what is done with their answers, and its store, which the LeiosFetch server answers from. The
  * peers are keyed by their connection's identity, as the reference keys them by `ConnectionId`: a
  * peer's next connection is another peer.
  */
final class LeiosFetchNode[F[_]] private (
    val shared: LeiosFetchShared[F, Long],
    arrival: LeiosFetchArrival[F, Long],
    store: LeiosStore[F],
    central: LeiosChainSync.Central[F],
    onset: BigInt => F[Option[FiniteDuration]],
    slotOnset: BigInt => F[BigInt],
    voteDeadline: Word64 => F[Option[BigInt]],
    fatal: LeiosStoreError => F[Unit],
    notifications: Resource[F, Queue[F, LeiosEbNotification]],
    immutableTip: F[Option[Word64]]
)(using F: Async[F]):
  /** The ChainSync client's Leios handling of the connection whose vars are `vars`
    * ([[LeiosChainSync]]): the client runs inside the peer's bracket, as the reference's does
    * (`bracketLeiosPeer`, `NodeToNode.hs` 1473 at ouroboros-consensus 2416493b).
    */
  def chainSync(vars: LeiosPeerVars[F]): LeiosChainSync[F] =
    LeiosChainSync(shared, vars, central, store, onset, slotOnset, fatal)

  /** `hasAnnouncement` (ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Leios/AnnounceState.hs:152-159`): whether the node accepted the
    * announcement of the announcing block `rbHash` in an election of `slot`, from any peer or its
    * own forge.
    */
  def hasAnnouncement(slot: Word64, rbHash: RbHash): F[Boolean] =
    central.get.map(_.selfPeer.hasAnnouncement(slot, rbHash.bytes))

  /** `use` inside `connection`'s bracket, with the ChainSync client's Leios handling of it. */
  def chainSyncOf[A](connection: Long)(use: LeiosChainSync[F] => F[A]): F[A] =
    shared.bracketPeer(connection, IsBigLedgerPeer.NotBigLedgerPeer)(vars => use(chainSync(vars)))

  /** The LeiosFetch client of `connection` 's hot activation (`aLeiosFetchClient` and
    * `hLeiosFetchClient`, `NodeToNode.hs` 937-956 and 1911-1935 at ouroboros-consensus 2416493b):
    * the pipelined client over the requests the decision queues for the peer, each answer handed to
    * the arrival, inside the peer's bracket. Every peer is taken for one that is not a big-ledger
    * peer: the hot connection is not told (#54).
    */
  def initiator(connection: Long): LeiosFetchInitiator[F] = new LeiosFetchInitiator[F]:
    def run(channel: MuxChannel[F], onStop: F[Unit] => Resource[F, Unit])(using
        Raise[F, NetworkError]
    ): F[Unit] =
      shared.bracketPeer(connection, IsBigLedgerPeer.NotBigLedgerPeer) { vars =>
        // the stop is the peer's queue's, written before the governor's Terminate anywhere else
        onStop(vars.requestsToSend.terminate).surround(
          LeiosFetchPipelined.run[F, Unit](
            channel,
            LeiosFetchJobs.next(
              vars.requestsToSend,
              LeiosFetchJobs.of(
                _,
                arrival.block(connection, _, _),
                arrival.blockTxs(connection, _, _)
              )
            )
          )
        )
      }

  /** The LeiosNotify client of `connection` 's hot activation (`aLeiosNotifyClient` and
    * `hLeiosNotifyClient`, `NodeToNode.hs` 615-768 and 1866-1889 at ouroboros-consensus 2416493b):
    * the pipelined client ([[LeiosNotifyPipelined]]) gated on `client` 's view, each reply handled
    * as the reference handles it ([[LeiosNotifyHandling]]) with a state of the peer's of its own,
    * inside the peer's bracket, which it shares with the connection's ChainSync and LeiosFetch
    * clients. It stops when the governor stops the hot protocols, through the stop it registers.
    */
  def notifyInitiator(connection: Long, client: LeiosNotifyContext[F]): LeiosNotifyInitiator[F] =
    new LeiosNotifyInitiator[F]:
      def run(channel: MuxChannel[F], onStop: F[Unit] => Resource[F, Unit])(using
          Raise[F, NetworkError]
      ): F[Unit] =
        shared.bracketPeer(connection, IsBigLedgerPeer.NotBigLedgerPeer) { vars =>
          (Deferred[F, Unit], Ref.of[F, LeiosNotifyPeerState](LeiosNotifyPeerState.empty))
            .flatMapN { (stop, peerState) =>
              val handling = notifyHandling(connection, vars, client, peerState)
              given LeiosNotify.AnnouncementReader = client.reader
              // enough replies read ahead to keep the node's signature checks busy
              val settings =
                LeiosNotifyPipelined.Settings(lookahead = 2 * client.votes.checksAtOnce)
              onStop(stop.complete(()).void).surround(
                LeiosNotifyPipelined.run[F, LeiosNotifyArrival](
                  channel,
                  stop,
                  client.view.gate,
                  LeiosNotifyPipelined.Handling(
                    handling.prepare,
                    arrival => LeiosNotifyHandling.ending(handling.arrived(arrival))
                  ),
                  settings
                )
              )
            }
        }

  /** The handling of `connection` 's LeiosNotify replies ([[LeiosNotifyHandling]]) over the peer's
    * `vars` and its client's state of the peer, `peerState`.
    */
  private[node] def notifyHandling(
      connection: Long,
      vars: LeiosPeerVars[F],
      client: LeiosNotifyContext[F],
      peerState: Ref[F, LeiosNotifyPeerState]
  ): LeiosNotifyHandling[F] =
    LeiosNotifyHandling(
      connection,
      shared,
      vars,
      central,
      store,
      fatal,
      client.votes,
      client.view,
      client.clock,
      onset,
      client.events,
      peerState,
      client.skew
    )

  /** `onForgedLeiosEb` (`LeiosDemoLogic.hs` 2389-2460 at ouroboros-consensus 2416493b): an endorser
    * block the node forged, handed to the handlers a peer's announcement, body and closure go
    * through, with no peer, so that the fetch logic's state is what receiving it would make it.
    * First the announcement, relayed to the peers the node's LeiosNotify servers run for
    * ([[announcedLocally]]), then the body ([[LeiosFetchArrival.forgedBlock]]) and the closure
    * ([[LeiosFetchArrival.forgedTxs]]), each written before the next, whose writes the servers
    * offer, the closure's transactions then recorded in the transaction cache as applied under the
    * forge's protocol major version. Not mirrored (#54): no traces of the forged and stored
    * endorser block.
    */
  val onForged: OnForgedLeiosEb[F] = new OnForgedLeiosEb[F]:
    def forged(announcing: AnnouncingHeader, eb: ForgedLeiosEb)(using
        Raise[F, LeiosStoreError]
    ): F[Unit] =
      announcedLocally(announcing) *> arrival.forgedBlock(eb.point, eb.body) *>
        arrival.forgedTxs(eb.point, eb.closure, eb.txsProtVer)

  /** `processAnnouncementCentrally` of an announcement the node forged (`ForgedLocally`,
    * `LeiosDemoLogic.hs` 1784-1853 and 2425-2436 at ouroboros-consensus 2416493b): counted once per
    * election as a peer's is, and relayed to the peers with a credit (`onAnnouncementCentral`,
    * [[LeiosCentral.announced]]) where it is at most `maxAnnouncementAgeSend` old by the clock, as
    * rc-2026w49 accepts a forged header's announcement as a peer's (`onForgedEb`'s
    * `validHeaderAnnouncement` and `onValidAnnouncement`, ouroboros-consensus a65b396b
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:670-677`;
    * [[ShouldRelay.ofAge]]); a new one then marks its endorser block as imminent in the fetch
    * logic's state (`markForged`, `markBodyImminent`), so that it is never fetched, even when a
    * peer relays the announcement back, records it in the transaction cache
    * (`recordAnnouncementInTxCache`) and its point in the store (`writeEbPoint`). It records no
    * onset, as the age of a forged block is not diffusion's.
    */
  private def announcedLocally(anc: AnnouncingHeader)(using Raise[F, LeiosStoreError]): F[Unit] =
    val fields = anc.fields
    // accepted as a peer's is, stamped before the central state (`onForgedEb`, ouroboros-consensus
    // a65b396b
    // `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:672-676`)
    shared.validatedNow.flatMap(at =>
      relayedNow(anc).flatMap(relay =>
        announcedCentrally(
          anc,
          relay,
          shared.accepted(anc, at) *>
            shared.outstanding.update(_.markBodyImminent(fields.ebHash, fields.election.slot)) *>
            shared.txCache.announced(anc) *>
            store.writeEbPoint(fields.point, Word32.wrap(fields.ebBodySize.toLong)).void
        )
      )
    )

  /** Whether `anc` is relayed, as old as the clock reads now from its slot's onset
    * ([[ShouldRelay.ofAge]]).
    */
  private def relayedNow(anc: AnnouncingHeader): F[ShouldRelay] =
    (slotOnset(anc.header.slot), Clock[F].realTimeInstant).mapN((onset, now) =>
      ShouldRelay.ofAge(LeiosNotifyHandling.age(onset, now))
    )

  /** The LeiosFetch server's answers (`hLeiosFetchServer`, `NodeToNode.hs` 957-961 at
    * ouroboros-consensus 2416493b).
    */
  def responder: LeiosFetchRequestHandler[F] = LeiosFetchStoreHandler(store)

  /** The replies of one run of the LeiosNotify server (`hLeiosNotifyServer`, `NodeToNode.hs`
    * 769-936 at ouroboros-consensus 2416493b; [[LeiosNotifyRelay.server]]): the announcements the
    * node relays, the offers of what its store acquires while the announcement at their point is
    * relayed, and the votes of `votes`, the vote state's subscription ([[LeiosVotes.subscribe]]),
    * until their deadline.
    */
  def notifier(votes: Resource[F, Queue[F, Vote]]): Resource[F, LeiosNotifyServer.Replies[F]] =
    LeiosNotifyRelay.server(central, notifications, votes, immutableTip, slotOnset, voteDeadline)

  /** `processAnnouncementCentrally` of an announcement that is not a peer's ChainSync roll-forward,
    * such as one the node forged (`ForgedLocally`, `LeiosDemoLogic.hs` 1784-1853 and 2399-2425):
    * counted once per election, relayed where `relay` says so, then `publishLocally`
    * ([[LeiosCentral.announced]]).
    */
  def announcedCentrally(
      anc: AnnouncingHeader,
      relay: ShouldRelay,
      publishLocally: F[Unit]
  ): F[Unit] =
    LeiosCentral.announced(central, relay, anc, publishLocally)

  /** The decision loop and its pruning for the life of the resource ([[LeiosFetchKernel.run]]). */
  def kernel[E](
      currentSlot: F[Option[Word64]],
      forecast: F[Word64 => Either[E, EbBounds]],
      immutableSlots: Stream[F, BigInt],
      defect: Throwable => F[Unit]
  ): Resource[F, Unit] =
    LeiosFetchKernel.run(
      shared,
      central,
      LeiosFetchStaticEnv.demo,
      currentSlot,
      forecast,
      immutableSlots,
      defect
    )

/** What the node's LeiosNotify clients need beside the fetch: the vote state peers' votes go to,
  * the view of the node they read ([[LeiosNotifyView]]), the clock and the skew the in-future check
  * of an announcement takes, where what they receive is told, and the reader of an announced
  * header.
  */
final case class LeiosNotifyContext[F[_]](
    votes: LeiosVotes[F],
    view: LeiosNotifyView[F],
    clock: SlotClock[F],
    events: LeiosNotifyEvent => F[Unit],
    reader: LeiosNotify.AnnouncementReader,
    skew: FiniteDuration = HeaderEligibility.DefaultSkew
)

object LeiosFetchNode:
  /** Why the closure's bound of an offer that brought none cannot be forecast from the immutable
    * tip for its slot, so that such an offer's body is not asked for this pass (`forecastFor`
    * failing, `NodeKernel.hs:586-593` at ouroboros-consensus 2416493b).
    */
  enum Unforecast:
    /** The view of the slot is not forecast from the immutable tip ([[Praos2Headers.Unforecast]]).
      */
    case View(cause: Praos2Headers.Unforecast)

    /** The build runs no Praos2, and so has no Leios view ([[Praos2Headers.of]]). */
    case NoPraos2

  /** `forecastEbBounds` (ouroboros-consensus d6856cd1, `MiniProtocol/LeiosFetch/Kernel.hs:564`).
    * Read the body and closure byte limits from the immutable ledger view forecast for `slot`.
    */
  def forecast[S](
      rules: NodeHeaderRules[S],
      immutable: xyz.kd5ujc.scarab.consensus.Anchor[S],
      slot: Word64
  ): Either[Unforecast, EbBounds] =
    rules
      .leiosEbBounds(immutable.state, immutable.block, slot.toBigInt)
      .toRight(Unforecast.NoPraos2)
      .flatMap(_.leftMap(Unforecast.View(_)))

  /** The node's fetch over `store`, the notifying store its writes go through, from the store's
    * complete closures at or after `immutableTip` ([[LeiosFetchKernel.initialized]]). The writes of
    * answers and their claims run under `supervisor`, the node's, each on a slot of one writer's
    * queue its peers share ([[LeiosFetchArrival.WriterQueueDepth]]); the store's failure goes to
    * `fatal`, and an exception in one of them to `defect`, each of which stops the node. `onset`
    * places a slot on the wall clock since the system start, and `slotOnset` in picoseconds since
    * the Unix epoch, which the age of an announcement is read from. Its LeiosNotify servers
    * ([[notifier]]) offer from `notifications`, the store's acquisitions at the points written for
    * ([[LeiosAcquired.fetched]]), pruned to the slot of the immutable tip `immutableTipNow` reads,
    * and relay a vote until the end of its election slot's vote window, `voteDeadline`, in
    * picoseconds since the Unix epoch. A body's transactions are pulled from the node's mempool
    * through `pull` ([[LeiosMempoolPull]]), as the reference's fetch clients pull them
    * (`Ouroboros/Consensus/Network/NodeToNode.hs` 950-952 at 2416493b), and its handlers keep the
    * node's transaction cache `txCache` ([[LeiosTxCache]]).
    */
  def create[F[_]: Async](
      store: LeiosStore[F],
      prng: StdGen,
      immutableTip: Word64,
      supervisor: Supervisor[F],
      fatal: LeiosStoreError => F[Unit],
      defect: Throwable => F[Unit],
      onset: BigInt => F[Option[FiniteDuration]],
      slotOnset: BigInt => F[BigInt],
      voteDeadline: Word64 => F[Option[BigInt]],
      notifications: Resource[F, Queue[F, LeiosEbNotification]],
      immutableTipNow: F[Option[Word64]],
      pull: LeiosMempoolPull[F],
      txCache: LeiosTxCache[F],
      prevalidate: Option[(EbPoint, Vector[(LeiosTxHash, Bytes)]) => F[Unit]] = None,
      credit: Option[W49FreshBytes[F]] = None
  )(using Raise[F, LeiosStoreError]): F[LeiosFetchNode[F]] =
    (
      LeiosFetchKernel
        .initialized[F, Long](store, prng, immutableTip, credit)
        .flatMap(LeiosFetchShared.create[F, Long](_, txCache, credit)),
      Semaphore[F](LeiosFetchArrival.WriterQueueDepth),
      AtomicCell[F].of(LeiosCentral.empty[F])
    ).mapN((shared, slots, central) =>
      new LeiosFetchNode(
        shared,
        LeiosFetchArrival(
          shared,
          store,
          LeiosFetchStaticEnv.demo,
          fatal,
          settling => supervisor.supervise(settling.handleErrorWith(defect)).void,
          slots,
          pull,
          prevalidate
        ),
        store,
        central,
        onset,
        slotOnset,
        voteDeadline,
        fatal,
        notifications,
        immutableTipNow
      )
    )
