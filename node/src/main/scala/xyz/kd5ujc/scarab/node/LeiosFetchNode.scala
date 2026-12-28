// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.{Async, Deferred, Ref, Resource}
import cats.effect.std.Queue
import cats.effect.syntax.all.*
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.Stream
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{HeaderRules, Praos2}
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  EbBounds,
  LeiosAcquisition,
  LeiosClaim,
  LeiosNotifyPeerState,
  StdGen
}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  FetchEvent,
  LeiosVotingHorizon,
  RuntimeError,
  WorkCapacities
}
import xyz.kd5ujc.scarab.crypto.bls.RbHash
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
import xyz.kd5ujc.scarab.network.selection.PeerPopulation
import xyz.kd5ujc.scarab.node.forge.OnForgedLeiosEb
import xyz.kd5ujc.scarab.node.leiosbudget.BudgetShared
import xyz.kd5ujc.scarab.node.leiosfetch.{
  Admission,
  FetchClient,
  FetchKernel,
  FetchShared,
  KernelFault,
  LocalReuse
}
import xyz.kd5ujc.scarab.node.mempool.LeiosTxIndex
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosNotify, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{LeiosStore, LeiosStoreError}

/** The endorser-block fetch of a node that runs Leios: what its peers, its forge and its voter
  * share, by the policy it fetches by, `S` ([[LeiosFetching]]), and its store, which the LeiosFetch
  * server answers from. The peers are told apart by their connection ([[LeiosPeer]]), as the
  * reference tells them by `ConnectionId`, and each registration of one is keyed on its own
  * ([[LeiosPeerLifetimeId]]).
  */
final class LeiosNode[F[_], +S <: LeiosFetching[F, LeiosPeer]] private[node] (
    val shared: S,
    store: LeiosStore[F],
    private[node] val central: LeiosChainSync.Central[F],
    private[node] val notifyClients: LeiosNotifyClients[F],
    onset: BigInt => F[Option[FiniteDuration]],
    slotOnset: BigInt => F[BigInt],
    acquired: Queue[F, LeiosAcquisition],
    limits: LeiosAnnouncementAgeLimits
)(using F: Async[F]):
  /** What the node relays, with the votes it counted ([[LeiosVotes.create]]). */
  def relayed: LeiosRelayed.Cell[F] = central.relayed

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
  def chainSyncOf[A](connection: LeiosPeer, population: PeerPopulation)(
      use: LeiosChainSync[F] => F[A]
  )(using
      Raise[F, NetworkError]
  ): F[A] = registered(connection, population).use(peer => use(chainSync(peer)))

  /** `connection` registered as a peer of the fetch by one of its mini-protocols
    * ([[LeiosPeerOffers.registered]]), of the class the fetch takes one of `population` for.
    */
  private[node] def registered(connection: LeiosPeer, population: PeerPopulation)(using
      raise: Raise[F, NetworkError]
  ): Resource[F, LeiosPeerLifetimeId[LeiosPeer]] =
    given Raise[F, RuntimeError] = raise.contramap(FetchClient.ended)
    shared.peers.registered(connection, shared.classOf(population))

  /** The LeiosFetch client of `connection` 's hot activation ([[LeiosFetching.session]]). */
  def initiator(
      connection: LeiosPeer,
      population: PeerPopulation,
      keepAlive: KeepAliveRtt.Reader[F]
  ): LeiosFetchInitiator[F] =
    new LeiosFetchInitiator[F]:
      def client(using Raise[F, NetworkError]): Resource[F, LeiosInitiator.Client[F]] =
        shared.session(connection, population, keepAlive)

  /** The LeiosNotify client of `connection` 's hot activation (`aLeiosNotifyClient`,
    * `NodeToNode.hs:1463-1488` at ouroboros-consensus ee9649b0): the pipelined client
    * ([[LeiosNotifyPipelined]]) gated on `context` 's view, each reply handled as the reference
    * handles it ([[LeiosNotifyHandling]]) with a state of the peer's of its own, inside the peer's
    * registration, which it shares with the connection's ChainSync and LeiosFetch clients.
    */
  def notifyInitiator(
      connection: LeiosPeer,
      population: PeerPopulation,
      context: LeiosNotifyContext[F]
  ): LeiosNotifyInitiator[F] =
    new LeiosNotifyInitiator[F]:
      def client(using Raise[F, NetworkError]): Resource[F, LeiosInitiator.Client[F]] =
        for
          peer <- registered(connection, population)
          stop <- Resource.eval(Deferred[F, Unit])
        yield
          given LeiosNotify.AnnouncementReader = context.reader
          // enough replies read ahead to keep the node's signature checks busy
          val settings = LeiosNotifyPipelined.Settings(lookahead = 2 * context.votes.checksAtOnce)
          // the peer's state is held while replies are handled, not while the channel then drains
          LeiosInitiator.Client(
            channel =>
              notifyClients.client.use { state =>
                val handling = notifyHandling(peer, context, state)
                LeiosNotifyPipelined.run[F, LeiosNotifyArrival](
                  channel,
                  stop,
                  context.view.gate,
                  LeiosNotifyPipelined.Handling(
                    handling.prepare,
                    arrival => LeiosNotifyHandling.ending(handling.arrived(arrival))
                  ),
                  settings
                )
              },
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
    * counted once per election, and appended to the log the LeiosNotify servers read where it is at
    * most `maxAnnouncementAgeSend` old at that stamp ([[ShouldRelay.until]]). One of an election
    * pruned already is not accepted.
    *
    * The forge then goes on: neither the store nor the fetch logic delays it adding its ranking
    * block, and cancelling it does not interrupt the worker. But the Leios build's queue holds four
    * endorser blocks, each until its write is settled, and while it is full, or the announcements'
    * is, this waits, with nothing accepted, and the ranking block with it, as the reference's forge
    * does (`Kernel.hs:603-609` there). Only that wait can be cancelled. That of cardano-node 12.0.0
    * has no bound, and is not waited for ([[leiosbudget.BudgetShared.admitForged]]). The
    * announcement is accepted before the worker takes the endorser block in, so that it is in the
    * log when the worker's acquisitions make the node offer the endorser block.
    *
    * As a node of the Leios build ends of itself, what is queued is written before the store
    * closes, and one forged after that is neither announced nor written, its ranking block handed
    * on all the same. A node that is cancelled or fails drops what is queued, and one of 12.0.0
    * does however it ends. Not mirrored (#54): no traces of the forged endorser block.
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

  /** The replies of one run of the LeiosNotify server ([[LeiosNotifyRelay.server]]): the node's log
    * of what it relays, from its oldest notification on.
    */
  def notifier: F[LeiosNotifyServer.Replies[F]] = LeiosNotifyRelay.server(relayed)

  /** The pruning of `votes`, then of what the node relays past its time, then of the votes each
    * client remembers of its peer ([[LeiosNotifyRelay.deadlinePruner]]).
    */
  def deadlinePruner(votes: LeiosVotes[F]): F[Nothing] =
    LeiosNotifyRelay.deadlinePruner(relayed, votes.pruneVotes, notifyClients.prunedVotes)

  /** The fetch's threads for the life of the resource ([[LeiosFetching.threads]]), with the offers
    * of what is acquired ([[LeiosNotifyRelay.offerRelay]], which the reference links to its node
    * too, `NodeKernel.hs:654-655` at ouroboros-consensus ee9649b0), and the pruning as
    * `immutableTips`, the slot of the ledger's immutable tip, moves, a slot past every `Word64`
    * pruning nothing. The peers' clients run inside it and the store outlives it.
    *
    * Any that fails tells `fatal`, which stops the node, as the reference's threads are linked to
    * it. So an announcement accepted, an endorser block forged or a claim verified is acted on for
    * as long as the node runs.
    */
  def kernel[E](
      currentSlot: F[Option[Word64]],
      forecasts: F[FetchKernel.Forecasts[E]],
      immutableTips: Stream[F, BigInt],
      claims: F[NonEmptyVector[(LeiosClaim, AnnouncementFields)]],
      fatal: KernelFault => F[Unit]
  ): Resource[F, Unit] =
    shared.threads(currentSlot, forecasts, claims, fatal) *> Vector(
      LeiosNotifyRelay.offerRelay(acquired, relayed).void,
      immutableTips
        .evalMap(slot => Word64.from(slot).fold(_ => F.unit, prunedToImmTip))
        .compile
        .drain
    ).traverse_(thread => LeiosFetching.linked(fatal)(thread).background.void)

  /** What the fetch and LeiosNotify hold pruned to the immutable tip's slot
    * (`leiosImmutableTipPruner`,
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:641-650`
    * at ouroboros-consensus ee9649b0): LeiosNotify's first, its clients' before the node's.
    */
  private[node] def prunedToImmTip(immutableTip: Word64): F[Unit] =
    notifyClients.prunedToImmTip(immutableTip) *>
      central.update(_.prunedToImmTip(immutableTip)) *>
      shared.announcements.update(_.pruned(immutableTip)) *>
      shared.prunedToImmTip(immutableTip)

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

/** What a node gives its fetch, whichever its policy.
  *
  * @param store
  *   where what is fetched and forged is written, through its one writer ([[LeiosStore.submit]])
  * @param immutableTip
  *   the slot the fetch starts at: the store's complete closures at or after it are held
  * @param sinceStart
  *   the time since the system start
  * @param onset
  *   a slot's place on the wall clock since the system start
  * @param slotOnset
  *   the same in picoseconds since the Unix epoch, which the age of an announcement is read from,
  *   judged by `limits`
  * @param acquisitions
  *   the node's broadcast, on which what is acquired is emitted
  * @param mempool
  *   the index of the node's mempool, which a body's transactions are taken from where it has them
  * @param txCache
  *   the node's transaction cache, which the replies' handlers keep
  * @param events
  *   where what the LeiosFetch clients do is told; it must neither wait nor fail
  * @param prevalidate
  *   where a voting node offers a peer's transactions for pre-validation (`LeiosPrevalidation`)
  */
final case class LeiosNodeContext[F[_], P](
    store: LeiosStore[F],
    prng: StdGen,
    immutableTip: Word64,
    sinceStart: F[FiniteDuration],
    onset: BigInt => F[Option[FiniteDuration]],
    slotOnset: BigInt => F[BigInt],
    acquisitions: LeiosAcquisitions[F],
    mempool: F[LeiosTxIndex],
    txCache: LeiosTxCache[F],
    limits: LeiosAnnouncementAgeLimits,
    events: FetchEvent[LeiosPeerLifetimeId[P]] => F[Unit],
    prevalidate: Option[(EbPoint, Vector[(Int, LeiosTxHash, Bytes)]) => F[Unit]] = None
)

object LeiosNode:
  /** A node's fetch, whichever its policy. */
  type Any[F[_]] = LeiosNode[F, LeiosFetching[F, LeiosPeer]]

  /** The node's fetch by `policy`. */
  def of[F[_]: Async](policy: LeiosFetchPolicy, context: LeiosNodeContext[F, LeiosPeer])(using
      Raise[F, LeiosStoreError]
  ): F[Any[F]] = policy match
    case LeiosFetchPolicy.Ranked     => ranked(context, WorkCapacities.default).widen[Any[F]]
    case LeiosFetchPolicy.PeerBudget => budgeted(context).widen[Any[F]]

  /** The fetch of the Leios build, from the store's complete closures at or after the immutable tip
    * ([[leiosfetch.FetchKernel.initialized]]).
    */
  def ranked[F[_]: Async](context: LeiosNodeContext[F, LeiosPeer], capacities: WorkCapacities)(using
      Raise[F, LeiosStoreError]
  ): F[LeiosFetchNode[F]] =
    assembled(context)(central =>
      FetchKernel
        .initialized[F, LeiosPeerLifetimeId[LeiosPeer]](
          context.store,
          context.prng,
          context.immutableTip
        )
        .flatMap(
          FetchShared.create[F, LeiosPeer](
            _,
            context.store,
            context.txCache,
            LocalReuse.of(LocalReuse.mempool(context.mempool)),
            context.acquisitions,
            context.sinceStart,
            central.update(identity),
            context.events,
            context.prevalidate,
            capacities
          )
        )
    )

  /** The fetch of cardano-node 12.0.0, from the store's complete closures at or after the immutable
    * tip ([[leiosbudget.BudgetShared]]).
    */
  def budgeted[F[_]: Async](context: LeiosNodeContext[F, LeiosPeer])(using
      Raise[F, LeiosStoreError]
  ): F[LeiosNode[F, BudgetShared[F, LeiosPeer]]] =
    assembled(context)(central =>
      BudgetShared.create[F, LeiosPeer](context, central.update(identity))
    )

  /** The node of the fetch `shared` makes, given the node's announcements. What it acquires is read
    * for the relay of its offers only once `shared` is made, so that a scan of the store that fails
    * leaves no subscription; nothing can be acquired before the node is returned.
    */
  private def assembled[F[_]: Async, S <: LeiosFetching[F, LeiosPeer]](
      context: LeiosNodeContext[F, LeiosPeer]
  )(shared: LeiosChainSync.Central[F] => F[S]): F[LeiosNode[F, S]] =
    for
      central <- LeiosCentral.create[F]
      notifyClients <- LeiosNotifyClients.create[F]
      fetch <- shared(central)
      acquired <- context.acquisitions.subscribed
    yield new LeiosNode(
      fetch,
      context.store,
      central,
      notifyClients,
      context.onset,
      context.slotOnset,
      acquired,
      context.limits
    )

/** The fetch of a node of the Leios build. */
type LeiosFetchNode[F[_]] = LeiosNode[F, FetchShared[F, LeiosPeer]]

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

  /** The fetch of a node of the Leios build ([[LeiosNode.ranked]]). */
  def create[F[_]: Async](
      store: LeiosStore[F],
      prng: StdGen,
      immutableTip: Word64,
      sinceStart: F[FiniteDuration],
      onset: BigInt => F[Option[FiniteDuration]],
      slotOnset: BigInt => F[BigInt],
      acquisitions: LeiosAcquisitions[F],
      mempool: F[LeiosTxIndex],
      txCache: LeiosTxCache[F],
      limits: LeiosAnnouncementAgeLimits,
      events: FetchEvent[LeiosPeerLifetimeId[LeiosPeer]] => F[Unit],
      prevalidate: Option[(EbPoint, Vector[(Int, LeiosTxHash, Bytes)]) => F[Unit]] = None,
      capacities: WorkCapacities = WorkCapacities.default
  )(using Raise[F, LeiosStoreError]): F[LeiosFetchNode[F]] =
    LeiosNode.ranked(
      LeiosNodeContext(
        store,
        prng,
        immutableTip,
        sinceStart,
        onset,
        slotOnset,
        acquisitions,
        mempool,
        txCache,
        limits,
        events,
        prevalidate
      ),
      capacities
    )
