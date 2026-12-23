// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.consensus.{HeaderRules, Praos2}
import xyz.kd5ujc.scarab.consensus.leios.EbBounds
import cats.effect.{Async, Clock, Deferred, Ref, Resource}
import cats.effect.std.{AtomicCell, Queue}
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.Stream
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncingHeader,
  IsBigLedgerPeer,
  LeiosFetchStaticEnv,
  LeiosNotifyPeerState,
  LeiosVotingHorizon,
  StdGen
}
import xyz.kd5ujc.scarab.consensus.leios.fetch.WorkCapacities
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
import xyz.kd5ujc.scarab.node.forge.OnForgedLeiosEb
import xyz.kd5ujc.scarab.node.leiosfetch.Admission
import xyz.kd5ujc.scarab.ledger.ForgeError
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{LeiosStore, LeiosStoreError}
import xyz.kd5ujc.scarab.crypto.bls.{RbHash, Vote}

/** The Leios build's endorser-block fetch of a node: the fetch logic's state shared by its peers,
  * what is done with their answers, and its store, which the LeiosFetch server answers from. The
  * peers are told apart by their connection's identity, as the reference tells them by
  * `ConnectionId`, and each registration of one is keyed on its own ([[LeiosPeerLifetimeId]]).
  */
final class LeiosFetchNode[F[_]] private (
    val shared: LeiosFetchShared[F, Long],
    arrival: LeiosFetchArrival[F, Long],
    store: LeiosStore[F],
    private[node] val central: LeiosChainSync.Central[F],
    onset: BigInt => F[Option[FiniteDuration]],
    slotOnset: BigInt => F[BigInt],
    voteDeadline: Word64 => F[Option[BigInt]],
    acquisitions: LeiosAcquisitions[F],
    immutableTip: F[Option[Word64]],
    limits: LeiosAnnouncementAgeLimits,
    fatal: LeiosStoreError => F[Unit]
)(using F: Async[F]):
  /** The ChainSync client's Leios handling of the connection whose vars are `vars`
    * ([[LeiosChainSync]]): the client runs inside the peer's bracket, as the reference's does
    * (`bracketLeiosPeer`, `NodeToNode.hs` 1473 at ouroboros-consensus 2416493b).
    */
  def chainSync(vars: LeiosPeerVars[F]): LeiosChainSync[F] =
    LeiosChainSync(shared, vars, central, onset, slotOnset, limits)

  /** `hasAnnouncement` (ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Leios/AnnounceState.hs:152-159`): whether the node accepted the
    * announcement of the announcing block `rbHash` in an election of `slot`, from any peer or its
    * own forge.
    */
  def hasAnnouncement(slot: Word64, rbHash: RbHash): F[Boolean] =
    central.get.map(_.selfPeer.hasAnnouncement(slot, rbHash.bytes))

  /** `use` inside `connection`'s bracket, with the ChainSync client's Leios handling of it. */
  def chainSyncOf[A](connection: Long)(use: LeiosChainSync[F] => F[A]): F[A] =
    shared.bracketPeer(connection, IsBigLedgerPeer.NotBigLedgerPeer)((_, vars) =>
      use(chainSync(vars))
    )

  /** The LeiosFetch client of `connection` 's hot activation (`aLeiosFetchClient` and
    * `hLeiosFetchClient`, `NodeToNode.hs` 937-956 and 1911-1935 at ouroboros-consensus 2416493b):
    * the pipelined client over the requests the decision queues for the peer, each answer handed to
    * the arrival, inside the peer's bracket. A fault of the peer that only the store's receipt
    * shows ends the client too, if it still runs ([[LeiosFetchArrival.endedByFault]]). Every peer
    * is taken for one that is not a big-ledger peer: the hot connection is not told (#54).
    */
  def initiator(connection: Long): LeiosFetchInitiator[F] = new LeiosFetchInitiator[F]:
    def run(channel: MuxChannel[F], onStop: F[Unit] => Resource[F, Unit])(using
        Raise[F, NetworkError]
    ): F[Unit] =
      shared.bracketPeer(connection, IsBigLedgerPeer.NotBigLedgerPeer) { (registration, vars) =>
        // the stop is the peer's queue's, written before the governor's Terminate anywhere else
        onStop(vars.requestsToSend.terminate).surround(
          LeiosFetchArrival.endedByFault(late =>
            LeiosFetchPipelined.run[F, Unit](
              channel,
              LeiosFetchJobs.next(
                vars.requestsToSend,
                LeiosFetchJobs.of(
                  _,
                  arrival.block(registration, _, _),
                  arrival.blockTxs(registration, _, _, late)
                )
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
        shared.bracketPeer(connection, IsBigLedgerPeer.NotBigLedgerPeer) { (_, vars) =>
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
    * `maxAnnouncementAgeSend` old by the clock ([[ShouldRelay.ofAge]]).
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
    (shared.validatedNow, onset(anc.header.slot), relayedNow(anc))
      .flatMapN { (validatedAt, at, relay) =>
        val focus = LeiosAnnouncementToFocus(anc.fields, at)
        // under the fetch logic's state, as every claim is, so that no decision that read what the
        // node writes before this asks a peer for it after
        val admission: F[Admission[F]] =
          shared.outstanding.evalModify(o =>
            shared.receipts
              .admitForged(focus, eb, pruned = o.isPruned(anc.fields.point.slot))
              .tupleLeft(o)
          )
        LeiosCentral.announced(
          central,
          relay,
          anc,
          _ => admission,
          shared.accepted(anc, validatedAt)
        )
      }
      .flatMap {
        case Right(()) | Left(Admission.Unadmitted.Closing) => F.unit
        case Left(Admission.Unadmitted.Failed) => ForgeError.EndorserBlockUnadmitted.raise
      }
  )

  /** Whether `anc` is relayed, as old as the clock reads now from its slot's onset
    * ([[ShouldRelay.ofAge]]).
    */
  private def relayedNow(anc: AnnouncingHeader): F[ShouldRelay] =
    (slotOnset(anc.header.slot), Clock[F].realTimeInstant).mapN((onset, now) =>
      ShouldRelay.ofAge(limits)(LeiosNotifyHandling.age(onset, now))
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

  /** The fetch logic's threads for the life of the resource ([[LeiosFetchKernel.run]]), pruned as
    * `immutableTips`, the slot of the ledger's immutable tip, moves. The peers' clients run inside
    * it and the store outlives it: its release waits for what is queued and the accepted writes to
    * be settled, unless what it runs in was cancelled or failed
    * ([[leiosfetch.WriteReceipts.supervised]]).
    */
  def kernel[E](
      currentSlot: F[Option[Word64]],
      forecasts: F[LeiosFetchKernel.Forecasts[E]],
      immutableTips: Stream[F, BigInt],
      defect: Throwable => F[Unit]
  ): Resource[F, Unit] =
    LeiosFetchKernel.run(
      shared,
      central,
      LeiosFetchStaticEnv.demo,
      currentSlot,
      forecasts,
      immutableTips,
      eb => arrival.forged(eb.announcing.fields.election, eb.forged),
      fatal,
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

  /** What one pass of the fetch decision forecasts from the immutable tip ([[forecast]],
    * [[LeiosFetchKernel.Forecasts]], `Kernel.hs:549-580` at ouroboros-consensus d6856cd1). A slot
    * older than the tip, of a point the pruning has yet to drop, gets the tip's own view.
    *
    * The horizon is the certification gap of the ledger at the current slot, in slots of
    * `slotMillis`, the length of a slot of the Shelley-based eras; none where the tip's era history
    * does not place the current slot, or its ledger is not forecast that far or has no Leios.
    */
  def forecasts[S](
      rules: NodeHeaderRules[S],
      immutable: xyz.kd5ujc.scarab.consensus.Anchor[S],
      slotMillis: BigInt
  ): LeiosFetchKernel.Forecasts[Unforecast] =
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
    LeiosFetchKernel.Forecasts(slot => forecast(rules, immutable, reached(slot)), horizon)

  /** The node's fetch over `store`, from its complete closures at or after `immutableTip`
    * ([[LeiosFetchKernel.initialized]]). Its writes go to the store's one writer
    * ([[LeiosStore.submit]]), and the store's failure to `fatal`, which stops the node, while
    * [[kernel]] runs. What it acquires is emitted on `acquisitions`, the node's broadcast, which
    * its LeiosNotify servers ([[notifier]]) read too. `onset` places a slot on the wall clock since
    * the system start, and `slotOnset` in picoseconds since the Unix epoch, which the age of an
    * announcement is read from, judged by `limits`. The servers are pruned to the slot of the
    * immutable tip `immutableTipNow` reads, and relay a vote until the end of its election slot's
    * vote window, `voteDeadline`, in picoseconds since the Unix epoch. A body's transactions are
    * taken from the node's mempool where it holds them, `mempool` ([[LeiosMempoolTxs]]), and its
    * handlers keep the node's transaction cache `txCache` ([[LeiosTxCache]]).
    */
  def create[F[_]: Async](
      store: LeiosStore[F],
      prng: StdGen,
      immutableTip: Word64,
      fatal: LeiosStoreError => F[Unit],
      onset: BigInt => F[Option[FiniteDuration]],
      slotOnset: BigInt => F[BigInt],
      voteDeadline: Word64 => F[Option[BigInt]],
      acquisitions: LeiosAcquisitions[F],
      immutableTipNow: F[Option[Word64]],
      mempool: LeiosMempoolTxs[F],
      txCache: LeiosTxCache[F],
      limits: LeiosAnnouncementAgeLimits,
      prevalidate: Option[(EbPoint, Vector[(Int, LeiosTxHash, Bytes)]) => F[Unit]] = None,
      capacities: WorkCapacities = WorkCapacities.default
  )(using Raise[F, LeiosStoreError]): F[LeiosFetchNode[F]] =
    (
      LeiosFetchKernel
        .initialized[F, Long](store, prng, immutableTip)
        .flatMap(LeiosFetchShared.create[F, Long](_, txCache, acquisitions, capacities)),
      AtomicCell[F].of(LeiosCentral.empty[F])
    ).mapN((shared, central) =>
      new LeiosFetchNode(
        shared,
        LeiosFetchArrival(
          shared,
          store,
          LeiosFetchStaticEnv.demo,
          mempool,
          prevalidate
        ),
        store,
        central,
        onset,
        slotOnset,
        voteDeadline,
        acquisitions,
        immutableTipNow,
        limits,
        fatal
      )
    )
