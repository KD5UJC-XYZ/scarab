// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.Order
import cats.data.NonEmptyVector
import cats.effect.kernel.{Async, Deferred, Resource}
import cats.effect.syntax.all.*
import cats.mtl.Raise
import cats.syntax.all.*
import fs2.concurrent.SignallingRef
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  AnnouncingHeader,
  IsBigLedgerPeer,
  LeiosAnnounceState,
  LeiosClaim
}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  FetchConfig,
  FetchEvent,
  FetchOutstanding,
  MonotonicTime,
  RttObservation,
  RuntimeError,
  TimeSpan,
  WorkCapacities
}
import xyz.kd5ujc.scarab.crypto.bls.RbHash
import xyz.kd5ujc.scarab.ledger.rules.contramap
import xyz.kd5ujc.scarab.network.{KeepAliveRtt, LeiosInitiator, NetworkError}
import xyz.kd5ujc.scarab.network.selection.PeerPopulation
import xyz.kd5ujc.scarab.node.{
  LeiosAcquisitions,
  LeiosAnnouncementToFocus,
  LeiosFetching,
  LeiosPeerLifetimeId,
  LeiosTxCache
}
import xyz.kd5ujc.scarab.node.forge.ForgedLeiosEb
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.LeiosStore

import FetchShared.{Facts, Id}

/** The node's Leios fetch as its peers' mini-protocols, its forge and its voter share it
  * (`LeiosFetchKernel`, `MiniProtocol/LeiosFetch/Kernel.hs:170-192` of ouroboros-consensus
  * ee9649b0, with the `LeiosFetchClientContext` it holds, `Client/Replies.hs:256-291`).
  *
  * @param facts
  *   the runtime's facts, the registered peers and the node's owned work, one state
  * @param outstanding
  *   what is still to be fetched, locked before the facts
  * @param peers
  *   the upstream peers as their mini-protocols see them
  * @param kernel
  *   the admission, the workers, the decision and the pruning
  * @param client
  *   the LeiosFetch client of a connection
  */
final class FetchShared[F[_], P] private (
    private[node] val facts: Facts[F, P],
    private[node] val outstanding: MVar[F, FetchOutstanding[Id[P]]],
    val peers: FetchPeers[F, P, LeiosAnnouncementToFocus, ForgedLeiosEb, KernelFault],
    val kernel: FetchKernel[F, Id[P], KernelFault],
    private[node] val client: FetchClient[
      F,
      Id[P],
      LeiosAnnouncementToFocus,
      ForgedLeiosEb,
      KernelFault
    ],
    announced: SignallingRef[F, LeiosAnnounceState]
)(using F: Async[F])
    extends LeiosFetching[F, P](announced):
  /** [[FetchKernel.admitAnnouncement]] of the announcement `anc`, whose slot begins at `onset`. */
  def admitAnnouncement(
      anc: AnnouncingHeader,
      onset: Option[FiniteDuration]
  ): F[Admission[F]] =
    hashed(anc)(kernel.admitAnnouncement(_, LeiosAnnouncementToFocus(anc.fields, onset)))

  /** [[FetchKernel.admitForged]] of the node's own endorser block `eb`, announced by `anc`. */
  def admitForged(
      anc: AnnouncingHeader,
      onset: Option[FiniteDuration],
      eb: ForgedLeiosEb
  ): F[Admission[F]] =
    hashed(anc)(kernel.admitForged(_, LeiosAnnouncementToFocus(anc.fields, onset), eb))

  /** `admit` with the hash of the announcing header. A header's is always a ranking block's hash;
    * nothing is accepted under one that is not.
    */
  private def hashed(anc: AnnouncingHeader)(admit: RbHash => F[Admission[F]]): F[Admission[F]] =
    RbHash
      .fromBytes(anc.headerHash)
      .fold(F.pure(Admission.Refused[F](Admission.Unadmitted.Failed): Admission[F]))(admit)

  /** Every peer is taken for an ordinary one (#1809): the two have the same credit in
    * [[xyz.kd5ujc.scarab.consensus.leios.fetch.FetchConfig]].
    */
  def classOf(population: PeerPopulation): IsBigLedgerPeer = IsBigLedgerPeer.NotBigLedgerPeer

  /** The LeiosFetch client of `peer` 's hot activation (`aLeiosFetchClient`,
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode.hs:1508-1548`
    * at ee9649b0; [[FetchClient]]), inside the peer's registration. The deadlines of its requests
    * follow the round trips `keepAlive` reads of the connection: what it reads as the client is
    * opened is there before the first request is.
    */
  def session(peer: P, population: PeerPopulation, keepAlive: KeepAliveRtt.Reader[F])(using
      raise: Raise[F, NetworkError]
  ): Resource[F, LeiosInitiator.Client[F]] =
    given Raise[F, RuntimeError] = raise.contramap(FetchClient.ended)
    for
      id <- peers.registered(peer, classOf(population))
      measured <- facts.connection
      _ <- following(measured, keepAlive)
      opened <- facts.client(id, classOf(population), measured)
    yield LeiosInitiator.Client(client.run(opened, _), facts.stop(opened))

  /** The connection's round trips as `keepAlive` reads them, held with the facts (`originalRtt`,
    * `NodeToNode.hs:1525-1531` at ee9649b0, where each admission reads the cell).
    */
  private def following(
      connection: FetchFacts.Connection,
      keepAlive: KeepAliveRtt.Reader[F]
  ): Resource[F, Unit] =
    def observed(sample: Option[KeepAliveRtt]): F[Unit] =
      facts.observeRoundTrip(
        connection,
        sample.map(rtt =>
          RttObservation(TimeSpan.of(rtt.duration), MonotonicTime.of(rtt.completedAt))
        )
      )
    keepAlive.follow.flatMap((now, later) =>
      Resource.eval(observed(now)) *> later.evalMap(observed).compile.drain.background.void
    )

  /** The workers ([[FetchKernel.withWorkers]]) and, inside them, the decision and the focuser of
    * the verified `claims`. The release waits for what is queued and the accepted writes to be
    * settled, unless what it runs in was cancelled or failed.
    */
  def threads[E](
      currentSlot: F[Option[Word64]],
      forecasts: F[FetchKernel.Forecasts[E]],
      claims: F[NonEmptyVector[(LeiosClaim, AnnouncementFields)]],
      fatal: KernelFault => F[Unit]
  ): Resource[F, Unit] =
    def linked(thread: Raise[F, KernelFault] ?=> F[Unit]): F[Unit] =
      LeiosFetching.linked(fatal)(thread)
    val working = Resource
      .makeCase(
        Deferred[F, Unit]
          .flatMap(ending => linked(kernel.withWorkers(ending.get)).start.tupleLeft(ending))
      ) { case ((ending, workers), exit) =>
        (exit match
            case Resource.ExitCase.Succeeded => ending.complete(()) *> workers.join.void
            case Resource.ExitCase.Errored(_) | Resource.ExitCase.Canceled => workers.cancel
            // also where the workers were stopped before they began
        ).guarantee(facts.close *> facts.clearLocalForges)
      }
      .void
    working *> Vector(
      linked(fault ?=>
        kernel
          .decideForever(currentSlot, forecasts)(using
            fault.contramap(refused => KernelFault.Defect(KernelFault.DecisionRefused(refused)))
          )
          .void
      ),
      linked(kernel.focusForever(claims).void)
    ).traverse_(_.background.void)

  /** [[FetchKernel.prunedToImmTip]]. */
  def prunedToImmTip(immutableTip: Word64): F[Unit] = kernel.prunedToImmTip(immutableTip)

object FetchShared:
  type Id[P] = LeiosPeerLifetimeId[P]
  type Facts[F[_], P] =
    FetchFacts[F, Id[P], LeiosAnnouncementToFocus, ForgedLeiosEb, KernelFault]

  /** The fetch over `store` from what is `outstanding` at the start, with no peer
    * (`newLeiosFetchKernelFromState`, `Kernel.hs:265-316` at ee9649b0).
    *
    * @param reuse
    *   where a body's transactions are looked for before they are fetched
    * @param sinceStart
    *   the time since the start of the chain
    * @param published
    *   ends once no acceptance of an announcement is under way ([[FetchKernel]])
    * @param observe
    *   where what the clients do is told; it must neither wait nor fail, since some of a reply's
    *   handling that nothing cancels tells of it
    * @param prevalidate
    *   where a voting node offers a peer's transactions for pre-validation ([[Replies]])
    */
  def create[F[_], P: Order](
      outstanding: FetchOutstanding[Id[P]],
      store: LeiosStore[F],
      txCache: LeiosTxCache[F],
      reuse: LocalReuse[F],
      acquisitions: LeiosAcquisitions[F],
      sinceStart: F[FiniteDuration],
      published: F[Unit],
      observe: FetchEvent[Id[P]] => F[Unit],
      prevalidate: Option[(EbPoint, Vector[(Int, LeiosTxHash, Bytes)]) => F[Unit]] = None,
      capacities: WorkCapacities = WorkCapacities.default,
      config: FetchConfig = FetchConfig.default
  )(using F: Async[F]): F[FetchShared[F, P]] =
    (
      FetchFacts.of[F, Id[P], LeiosAnnouncementToFocus, ForgedLeiosEb, KernelFault](
        config,
        capacities,
        KernelFault.faults,
        outstanding.prunedSlot
      ),
      MVar.of(outstanding),
      SignallingRef[F, LeiosAnnounceState](LeiosAnnounceState.empty)
    ).mapN { (facts, held, announcements) =>
      val replies = Replies(
        config,
        held,
        facts,
        txCache,
        reuse,
        store,
        acquisitions.emit,
        sinceStart,
        observe,
        KernelFault.Storage(_),
        prevalidate
      )
      new FetchShared(
        facts,
        held,
        FetchPeers(facts, held),
        FetchKernel(facts, held, replies, txCache, KernelFault.faults, published, observe),
        FetchClient(facts, held, replies),
        announcements
      )
    }
