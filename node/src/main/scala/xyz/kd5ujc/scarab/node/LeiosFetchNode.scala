// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.{Async, Deferred, Ref, Resource}
import cats.effect.std.{AtomicCell, Queue}
import cats.effect.syntax.all.*
import cats.mtl.{Handle, Raise}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.Stream
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{HeaderRules, Praos2}
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  EbBounds,
  IsBigLedgerPeer,
  LeiosClaim,
  LeiosNotifyPeerState,
  StdGen
}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  FetchEvent,
  LeiosVotingHorizon,
  MonotonicTime,
  RttObservation,
  RuntimeError,
  TimeSpan,
  WorkCapacities
}
import xyz.kd5ujc.scarab.crypto.bls.{RbHash, Vote}
import xyz.kd5ujc.scarab.ledger.ForgeError
import xyz.kd5ujc.scarab.ledger.rules.contramap
import xyz.kd5ujc.scarab.network.{
  KeepAliveRtt,
  LeiosFetchInitiator,
  LeiosFetchRequestHandler,
  LeiosInitiator,
  LeiosNotifyInitiator,
  LeiosNotifyPipelined,
  LeiosNotifyServer,
  NetworkError
}
import xyz.kd5ujc.scarab.node.forge.OnForgedLeiosEb
import xyz.kd5ujc.scarab.node.leiosfetch.{
  Admission,
  FetchClient,
  FetchFacts,
  FetchKernel,
  FetchShared,
  KernelFault,
  LocalReuse
}
import xyz.kd5ujc.scarab.node.mempool.LeiosTxIndex
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosNotify, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{LeiosStore, LeiosStoreError}

/** The Leios build's endorser-block fetch of a node: what its peers, its forge and its voter share
  * ([[leiosfetch.FetchShared]]), and its store, which the LeiosFetch server answers from. The peers
  * are told apart by their connection ([[LeiosPeer]]), as the reference tells them by
  * `ConnectionId`, and each registration of one is keyed on its own ([[LeiosPeerLifetimeId]]).
  * Every peer is taken for one that is not a big-ledger peer: the hot connection is not told (#54).
  */
final class LeiosFetchNode[F[_]] private (
    val shared: FetchShared[F, LeiosPeer],
    store: LeiosStore[F],
    private[node] val central: LeiosChainSync.Central[F],
    onset: BigInt => F[Option[FiniteDuration]],
    slotOnset: BigInt => F[BigInt],
    voteDeadline: Word64 => F[Option[BigInt]],
    acquisitions: LeiosAcquisitions[F],
    immutableTip: F[Option[Word64]],
    limits: LeiosAnnouncementAgeLimits
)(using F: Async[F]):
  /** The ChainSync client's Leios handling of the connection registered as `peer`
    * ([[LeiosChainSync]]).
    */
  private[node] def chainSync(peer: LeiosPeerLifetimeId[LeiosPeer]): LeiosChainSync[F] =
    LeiosChainSync(shared, peer, central, onset, slotOnset, limits)

  /** `hasAnnouncement` (ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Leios/AnnounceState.hs:152-159`): whether the node accepted the
    * announcement of the announcing block `rbHash` in an election of `slot`, from any peer or its
    * own forge.
    */
  def hasAnnouncement(slot: Word64, rbHash: RbHash): F[Boolean] =
    central.get.map(_.selfPeer.hasAnnouncement(slot, rbHash.bytes))

  /** `use` inside `connection` 's registration, with the ChainSync client's Leios handling of it:
    * the client runs inside it, as the reference's does (`withLeiosFetchPeerIfLeios`,
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode.hs:1115-1147`
    * at ouroboros-consensus ee9649b0).
    */
  def chainSyncOf[A](connection: LeiosPeer)(use: LeiosChainSync[F] => F[A])(using
      Raise[F, NetworkError]
  ): F[A] = registered(connection).use(peer => use(chainSync(peer)))

  /** `connection` registered as a peer of the fetch by one of its mini-protocols
    * ([[leiosfetch.FetchPeers.registered]]).
    */
  private[node] def registered(connection: LeiosPeer)(using
      raise: Raise[F, NetworkError]
  ): Resource[F, LeiosPeerLifetimeId[LeiosPeer]] =
    given Raise[F, RuntimeError] = raise.contramap(FetchClient.ended)
    shared.peers.registered(connection, IsBigLedgerPeer.NotBigLedgerPeer)

  /** The LeiosFetch client of `connection` 's hot activation (`aLeiosFetchClient`,
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode.hs:1508-1548`
    * at ouroboros-consensus ee9649b0; [[leiosfetch.FetchClient]]), inside the peer's registration.
    * The deadlines of its requests follow the round trips `keepAlive` reads of the connection: what
    * it reads as the client is opened is there before the first request is.
    */
  def initiator(connection: LeiosPeer, keepAlive: KeepAliveRtt.Reader[F]): LeiosFetchInitiator[F] =
    new LeiosFetchInitiator[F]:
      def client(using
          raise: Raise[F, NetworkError]
      ): Resource[F, LeiosInitiator.Client[F]] =
        given Raise[F, RuntimeError] = raise.contramap(FetchClient.ended)
        for
          peer <- registered(connection)
          measured <- shared.facts.connection
          _ <- following(measured, keepAlive)
          opened <- shared.facts.client(peer, IsBigLedgerPeer.NotBigLedgerPeer, measured)
        yield LeiosInitiator.Client(shared.client.run(opened, _), shared.facts.stop(opened))

  /** The connection's round trips as `keepAlive` reads them, held with the facts (`originalRtt`,
    * `NodeToNode.hs:1525-1531` at ouroboros-consensus ee9649b0, where each admission reads the
    * cell).
    */
  private def following(
      connection: FetchFacts.Connection,
      keepAlive: KeepAliveRtt.Reader[F]
  ): Resource[F, Unit] =
    def observed(sample: Option[KeepAliveRtt]): F[Unit] =
      shared.facts.observeRoundTrip(
        connection,
        sample.map(rtt =>
          RttObservation(TimeSpan.of(rtt.duration), MonotonicTime.of(rtt.completedAt))
        )
      )
    keepAlive.follow.flatMap((now, later) =>
      Resource.eval(observed(now)) *> later.evalMap(observed).compile.drain.background.void
    )

  /** The LeiosNotify client of `connection` 's hot activation (`aLeiosNotifyClient`,
    * `NodeToNode.hs:1463-1488` at ouroboros-consensus ee9649b0): the pipelined client
    * ([[LeiosNotifyPipelined]]) gated on `context` 's view, each reply handled as the reference
    * handles it ([[LeiosNotifyHandling]]) with a state of the peer's of its own, inside the peer's
    * registration, which it shares with the connection's ChainSync and LeiosFetch clients.
    */
  def notifyInitiator(
      connection: LeiosPeer,
      context: LeiosNotifyContext[F]
  ): LeiosNotifyInitiator[F] =
    new LeiosNotifyInitiator[F]:
      def client(using Raise[F, NetworkError]): Resource[F, LeiosInitiator.Client[F]] =
        for
          peer <- registered(connection)
          stop <- Resource.eval(Deferred[F, Unit])
          state <- Resource.eval(Ref.of[F, LeiosNotifyPeerState](LeiosNotifyPeerState.empty))
        yield
          val handling = notifyHandling(peer, context, state)
          given LeiosNotify.AnnouncementReader = context.reader
          // enough replies read ahead to keep the node's signature checks busy
          val settings = LeiosNotifyPipelined.Settings(lookahead = 2 * context.votes.checksAtOnce)
          LeiosInitiator.Client(
            LeiosNotifyPipelined.run[F, LeiosNotifyArrival](
              _,
              stop,
              context.view.gate,
              LeiosNotifyPipelined.Handling(
                handling.prepare,
                arrival => LeiosNotifyHandling.ending(handling.arrived(arrival))
              ),
              settings
            ),
            stop.complete(()).void
          )

  /** The handling of the LeiosNotify replies of the peer registered as `peer`
    * ([[LeiosNotifyHandling]]), over its client's state of it, `peerState`.
    */
  private[node] def notifyHandling(
      peer: LeiosPeerLifetimeId[LeiosPeer],
      client: LeiosNotifyContext[F],
      peerState: Ref[F, LeiosNotifyPeerState]
  ): LeiosNotifyHandling[F] =
    LeiosNotifyHandling(
      peer.peer.connection,
      shared,
      peer,
      central,
      client.votes,
      client.view,
      client.clock,
      onset,
      client.events,
      peerState,
      client.skew,
      limits
    )

  /** `onForgedLeiosEb` (ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/Kernel.hs:612-636`):
    * an endorser block the node forged, with the header announcing it. In one step that no
    * cancellation splits, the announcement is queued for its election's focus, whether it is new or
    * not, the endorser block queued for the node's worker ([[kernel]]) and its point claimed,
    * unless it is pruned, and the announcement accepted as a peer's is, stamped before that step:
    * counted once per election, and relayed to the peers with a credit where it is at most
    * `maxAnnouncementAgeSend` old at that stamp ([[ShouldRelay.until]]). One of an election pruned
    * already is not accepted.
    *
    * The forge then goes on: neither the store nor the fetch logic delays it adding its ranking
    * block, and cancelling it does not interrupt the worker. But the queue holds four endorser
    * blocks, each until its write is settled, and while it is full, or the announcements' is, this
    * waits, with nothing accepted, and the ranking block with it, as the reference's forge does
    * (`Kernel.hs:603-609` there). Only that wait can be cancelled. The announcement is accepted
    * before the worker takes the endorser block in, so that the LeiosNotify servers have sent it
    * when the worker's acquisitions make them offer the endorser block.
    *
    * As the node ends of itself, what is queued is written before the store closes, and one forged
    * after that is neither announced nor written, its ranking block handed on all the same. A node
    * that is cancelled or fails drops what is queued. Not mirrored (#54): no traces of the forged
    * endorser block.
    */
  val onForged: OnForgedLeiosEb[F] = new OnForgedLeiosEb(eb =>
    val anc = eb.announcing
    (shared.validatedNow, onset(anc.header.slot), slotOnset(anc.header.slot))
      .flatMapN { (validatedAt, at, slotAt) =>
        LeiosCentral.announced(
          central,
          ShouldRelay.until(limits, slotAt, validatedAt),
          anc,
          _ => shared.admitForged(anc, at, eb.forged),
          shared.accepted(anc, validatedAt)
        )
      }
      .flatMap {
        case Right(()) | Left(Admission.Unadmitted.Closing) => F.unit
        case Left(Admission.Unadmitted.Failed) => ForgeError.EndorserBlockUnadmitted.raise
      }
  )

  /** The LeiosFetch server's answers (`hLeiosFetchServer`, `NodeToNode.hs` 957-961 at
    * ouroboros-consensus 2416493b).
    */
  def responder: LeiosFetchRequestHandler[F] = LeiosFetchStoreHandler(store)

  /** The replies of one run of the LeiosNotify server (`hLeiosNotifyServer`, `NodeToNode.hs`
    * 769-936 at ouroboros-consensus 2416493b; [[LeiosNotifyRelay.server]]): the announcements the
    * node relays, the offers of what it acquires while the announcement at their point is relayed,
    * and the votes of `votes`, the vote state's subscription ([[LeiosVotes.subscribe]]), until
    * their deadline.
    */
  def notifier(votes: Resource[F, Queue[F, Vote]]): Resource[F, LeiosNotifyServer.Replies[F]] =
    LeiosNotifyRelay.server(
      central,
      acquisitions.subscribe,
      votes,
      immutableTip,
      slotOnset,
      voteDeadline,
      limits
    )

  /** The pruning of what the node relays past its time, and before it of `votes`
    * ([[LeiosNotifyRelay.deadlinePruner]]).
    */
  def deadlinePruner(votes: LeiosVotes[F]): F[Nothing] =
    LeiosNotifyRelay.deadlinePruner(central, votes.pruneVotes)

  /** The fetch's threads for the life of the resource: its workers
    * ([[leiosfetch.FetchKernel.withWorkers]]) and, inside them, the decision, the focuser of the
    * verified `claims`, and the pruning as `immutableTips`, the slot of the ledger's immutable tip,
    * moves, a slot past every `Word64` pruning nothing. The peers' clients run inside it and the
    * store outlives it: its release waits for what is queued and the accepted writes to be settled,
    * unless what it runs in was cancelled or failed.
    *
    * Any that fails ends the fetch and tells `fatal`, which stops the node, as the reference's
    * threads are linked to it. So an announcement accepted, an endorser block forged or a claim
    * verified is acted on for as long as the node runs.
    */
  def kernel[E](
      currentSlot: F[Option[Word64]],
      forecasts: F[FetchKernel.Forecasts[E]],
      immutableTips: Stream[F, BigInt],
      claims: F[NonEmptyVector[(LeiosClaim, AnnouncementFields)]],
      fatal: KernelFault => F[Unit]
  ): Resource[F, Unit] =
    def linked(thread: Raise[F, KernelFault] ?=> F[Unit]): F[Unit] =
      Handle
        .allow[KernelFault](thread)
        .rescue(fatal)
        .handleErrorWith(cause => fatal(KernelFault.Defect(cause)))
    val working = Resource
      .makeCase(
        Deferred[F, Unit]
          .flatMap(ending => linked(shared.kernel.withWorkers(ending.get)).start.tupleLeft(ending))
      ) { case ((ending, workers), exit) =>
        (exit match
            case Resource.ExitCase.Succeeded => ending.complete(()) *> workers.join.void
            case Resource.ExitCase.Errored(_) | Resource.ExitCase.Canceled => workers.cancel
            // also where the workers were stopped before they began
        ).guarantee(shared.facts.close *> shared.facts.clearLocalForges)
      }
      .void
    working *> Vector(
      linked(fault ?=>
        shared.kernel
          .decideForever(currentSlot, forecasts)(using
            fault.contramap(refused => KernelFault.Defect(KernelFault.DecisionRefused(refused)))
          )
          .void
      ),
      linked(shared.kernel.focusForever(claims).void),
      linked(
        immutableTips
          .evalMap(slot => Word64.from(slot).fold(_ => F.unit, prunedToImmTip))
          .compile
          .drain
      )
    ).traverse_(_.background.void)

  /** What the fetch and LeiosNotify hold pruned to the immutable tip's slot
    * (`leiosImmutableTipPruner`,
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:641-650`
    * at ouroboros-consensus ee9649b0): LeiosNotify's first.
    */
  private[node] def prunedToImmTip(immutableTip: Word64): F[Unit] =
    central.update(_.prunedToImmTip(immutableTip)) *>
      shared.announcements.update(_.pruned(immutableTip)) *>
      shared.kernel.prunedToImmTip(immutableTip)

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

  /** What one pass of the fetch decision forecasts from the immutable tip ([[forecast]],
    * [[FetchKernel.Forecasts]], `Kernel.hs:549-580` at ouroboros-consensus d6856cd1). A slot older
    * than the tip, of a point the pruning has yet to drop, gets the tip's own view.
    *
    * The horizon is the certification gap of the ledger at the current slot, in slots of
    * `slotMillis`, the length of a slot of the Shelley-based eras; none where the tip's era history
    * does not place the current slot, or its ledger is not forecast that far or has no Leios.
    */
  def forecasts[S](
      rules: NodeHeaderRules[S],
      immutable: xyz.kd5ujc.scarab.consensus.Anchor[S],
      slotMillis: BigInt
  ): FetchKernel.Forecasts[Unforecast] =
    val anchorSlot = Word64.clamped(immutable.block.fold(BigInt(0))(_.slot))
    def reached(slot: Word64): Word64 =
      if slot.toBigInt < anchorSlot.toBigInt then anchorSlot else slot
    def horizon(current: Word64): Option[LeiosVotingHorizon] =
      for
        read <- rules.leiosView(immutable.state, immutable.block, reached(current).toBigInt)
        view <- read.toOption.flatten
        _ <- rules.slotOnset(immutable.state, immutable.block, current.toBigInt) match
          case HeaderRules.TimeForecast.Known(_)                                         => Some(())
          case HeaderRules.TimeForecast.Unknown(_) | HeaderRules.TimeForecast.Invalid(_) => None
        gap <- Praos2
          .certificationGap(
            slotMillis,
            view.announcementPeriodMillis.toLong,
            view.votePeriodMillis.toLong,
            view.diffusionPeriodMillis.toLong
          )
          .toOption
        window <- Word64.from(gap).toOption
      yield LeiosVotingHorizon(current, window)
    FetchKernel.Forecasts(slot => forecast(rules, immutable, reached(slot)), horizon)

  /** The node's fetch over `store`, from its complete closures at or after `immutableTip`
    * ([[leiosfetch.FetchKernel.initialized]]). Its writes go to the store's one writer
    * ([[LeiosStore.submit]]). What it acquires is emitted on `acquisitions`, the node's broadcast,
    * which its LeiosNotify servers ([[notifier]]) read too. `onset` places a slot on the wall clock
    * since the system start, as `sinceStart` tells the time, and `slotOnset` in picoseconds since
    * the Unix epoch, which the age of an announcement is read from, judged by `limits`. The servers
    * are pruned to the slot of the immutable tip `immutableTipNow` reads, and relay a vote until
    * the end of its election slot's vote window, `voteDeadline`, in picoseconds since the Unix
    * epoch. A body's transactions are taken from the node's mempool where it holds them, by its
    * index `mempool`, and the replies' handlers keep the node's transaction cache `txCache`
    * ([[LeiosTxCache]]). What the LeiosFetch clients do is told to `events`, which must neither
    * wait nor fail.
    */
  def create[F[_]: Async](
      store: LeiosStore[F],
      prng: StdGen,
      immutableTip: Word64,
      sinceStart: F[FiniteDuration],
      onset: BigInt => F[Option[FiniteDuration]],
      slotOnset: BigInt => F[BigInt],
      voteDeadline: Word64 => F[Option[BigInt]],
      acquisitions: LeiosAcquisitions[F],
      immutableTipNow: F[Option[Word64]],
      mempool: F[LeiosTxIndex],
      txCache: LeiosTxCache[F],
      limits: LeiosAnnouncementAgeLimits,
      events: FetchEvent[LeiosPeerLifetimeId[LeiosPeer]] => F[Unit],
      prevalidate: Option[(EbPoint, Vector[(Int, LeiosTxHash, Bytes)]) => F[Unit]] = None,
      capacities: WorkCapacities = WorkCapacities.default
  )(using Raise[F, LeiosStoreError]): F[LeiosFetchNode[F]] =
    (
      FetchKernel.initialized[F, LeiosPeerLifetimeId[LeiosPeer]](store, prng, immutableTip),
      AtomicCell[F].of(LeiosCentral.empty[F])
    ).flatMapN((outstanding, central) =>
      FetchShared
        .create[F, LeiosPeer](
          outstanding,
          store,
          txCache,
          LocalReuse.of(LocalReuse.mempool(mempool)),
          acquisitions,
          sinceStart,
          central.update(identity),
          events,
          prevalidate,
          capacities
        )
        .map(
          new LeiosFetchNode(
            _,
            store,
            central,
            onset,
            slotOnset,
            voteDeadline,
            acquisitions,
            immutableTipNow,
            limits
          )
        )
    )
