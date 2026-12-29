// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosbudget

import cats.Order
import cats.data.NonEmptyVector
import cats.effect.kernel.{Async, Deferred, Ref, Resource}
import cats.effect.std.Queue
import cats.effect.syntax.all.*
import cats.mtl.Raise
import cats.syntax.all.*
import fs2.concurrent.SignallingRef
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  AnnouncingHeader,
  ElId,
  IsBigLedgerPeer,
  LeiosAnnounceState,
  LeiosClaim
}
import xyz.kd5ujc.scarab.consensus.leios.fetch.RuntimeError
import xyz.kd5ujc.scarab.consensus.leios.peerbudget.{BudgetOutstanding, FetchLimits}
import xyz.kd5ujc.scarab.ledger.rules.contramap
import xyz.kd5ujc.scarab.network.{KeepAliveRtt, LeiosInitiator, NetworkError}
import xyz.kd5ujc.scarab.network.selection.PeerPopulation
import xyz.kd5ujc.scarab.node.{
  LeiosAnnouncementToFocus,
  LeiosFetching,
  LeiosNodeContext,
  LeiosPeerLifetimeId
}
import xyz.kd5ujc.scarab.node.forge.ForgedLeiosEb
import xyz.kd5ujc.scarab.node.leiosfetch.{
  Admission,
  FetchClient,
  FetchKernel,
  KernelFault,
  MVar,
  PeerTable,
  Readiness
}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.LeiosStoreError

/** The node's Leios fetch of cardano-node 12.0.0 as its peers' mini-protocols, its forge and its
  * voter share it (`LeiosFetchKernel`, `MiniProtocol/LeiosFetch/Kernel.hs:152-167` of
  * ouroboros-consensus ea09ca5b): one state of what is outstanding, which every peer's client and
  * the decision take in turn.
  *
  * @param failure
  *   the failure of a write a peer's client waited for, which stops the node
  */
final class BudgetShared[F[_], P] private (
    private[node] val outstanding: MVar[F, BudgetOutstanding[LeiosPeerLifetimeId[P]]],
    private[node] val registry: Ref[F, BudgetRegistry[F, LeiosPeerLifetimeId[P]]],
    private[node] val readiness: Readiness[F],
    val peers: BudgetPeers[F, P],
    private[node] val kernel: BudgetKernel[F, LeiosPeerLifetimeId[P]],
    private[node] val client: BudgetClient[F, LeiosPeerLifetimeId[P]],
    toFocus: Queue[F, LeiosAnnouncementToFocus],
    forgedEbs: Queue[F, (ElId, ForgedLeiosEb)],
    failure: Deferred[F, KernelFault],
    announced: SignallingRef[F, LeiosAnnounceState]
)(using F: Async[F])
    extends LeiosFetching[F, P](announced):

  /** `enqueueLeiosAnnouncement` (`Kernel.hs:454-459` at ea09ca5b): the queue has no bound, so this
    * always admits.
    */
  def admitAnnouncement(anc: AnnouncingHeader, onset: Option[FiniteDuration]): F[Admission[F]] =
    toFocus.offer(LeiosAnnouncementToFocus(anc.fields, onset)).as(Admission.Admitted())

  /** The forge's `writeTQueue forgedEbs`
    * (`ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:636-641`
    * at ea09ca5b): the queue has no bound either, so neither the store nor the fetch delays the
    * forge. Its announcement is not queued: taking the endorser block in focuses its election.
    */
  def admitForged(
      anc: AnnouncingHeader,
      onset: Option[FiniteDuration],
      eb: ForgedLeiosEb
  ): F[Admission[F]] = forgedEbs.offer((anc.fields.election, eb)).as(Admission.Admitted())

  /** The peer's own class, by which its budget is
    * ([[xyz.kd5ujc.scarab.consensus.leios.peerbudget.FetchLimits]]).
    */
  def classOf(population: PeerPopulation): IsBigLedgerPeer = population match
    case PeerPopulation.Ordinary  => IsBigLedgerPeer.NotBigLedgerPeer
    case PeerPopulation.BigLedger => IsBigLedgerPeer.BigLedgerPeer

  /** `aLeiosFetchClient`
    * (`ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode.hs:1501-1524`
    * at ea09ca5b): no request has a deadline of its own, so the round trips `keepAlive` reads are
    * not followed.
    */
  def session(peer: P, population: PeerPopulation, keepAlive: KeepAliveRtt.Reader[F])(using
      raise: Raise[F, NetworkError]
  ): Resource[F, LeiosInitiator.Client[F]] =
    given Raise[F, RuntimeError] = raise.contramap(FetchClient.ended)
    peers
      .withRequests(peer, classOf(population))
      .map((id, requests) => LeiosInitiator.Client(client.run(id, requests, _), requests.terminate))

  /** The threads of [[BudgetKernel]]
    * (`ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:579-635`
    * at ea09ca5b), and what tells `fatal` of a write that failed for a peer's client. They are
    * cancelled as the resource ends: what is queued then is dropped.
    */
  def threads[E](
      currentSlot: F[Option[Word64]],
      forecasts: F[FetchKernel.Forecasts[E]],
      claims: F[NonEmptyVector[(LeiosClaim, AnnouncementFields)]],
      fatal: KernelFault => F[Unit]
  ): Resource[F, Unit] =
    def linked(thread: Raise[F, KernelFault] ?=> F[Unit]): F[Unit] =
      LeiosFetching.linked(fatal)(thread)
    Vector(
      linked(kernel.decideForever(currentSlot, forecasts).void),
      linked(kernel.focusAnnounced.void),
      linked(kernel.focusCertified(claims).void),
      linked(fault ?=>
        kernel
          .takeForged(using fault.contramap[LeiosStoreError](KernelFault.Storage(_)))
          .void
      ),
      failure.get.flatMap(fatal)
    ).traverse_(_.background.void)

  /** [[BudgetKernel.prunedToImmTip]]. */
  def prunedToImmTip(immutableTip: Word64): F[Unit] = kernel.prunedToImmTip(immutableTip)

object BudgetShared:
  /** The fetch over what `context` gives, from the store's complete closures at or after the
    * immutable tip ([[BudgetKernel.initialized]]), with no peer. `published` ends once no
    * acceptance of an announcement is under way.
    */
  def create[F[_], P: Order](
      context: LeiosNodeContext[F, P],
      published: F[Unit],
      limits: FetchLimits = FetchLimits.default
  )(using F: Async[F], raise: Raise[F, LeiosStoreError]): F[BudgetShared[F, P]] =
    type Id = LeiosPeerLifetimeId[P]
    for
      initial <- BudgetKernel
        .initialized[F, Id](context.store, context.prng, context.immutableTip)
      outstanding <- MVar.of(initial)
      registry <- F.ref(
        BudgetRegistry(PeerTable.empty[Id, BudgetPeer[F]], context.immutableTip)
      )
      readiness <- Readiness.create[F]
      toFocus <- Queue.unbounded[F, LeiosAnnouncementToFocus]
      forgedEbs <- Queue.unbounded[F, (ElId, ForgedLeiosEb)]
      failure <- F.deferred[KernelFault]
      announced <- SignallingRef[F, LeiosAnnounceState](LeiosAnnounceState.empty)
    yield
      val replies = BudgetReplies[F, Id](
        limits,
        outstanding,
        readiness,
        context.txCache,
        context.mempool,
        context.store,
        context.acquisitions.emit,
        context.sinceStart,
        context.events,
        error => failure.complete(KernelFault.Storage(error)).void,
        context.prevalidate
      )
      new BudgetShared(
        outstanding,
        registry,
        readiness,
        BudgetPeers(registry, outstanding, readiness),
        BudgetKernel(
          limits,
          outstanding,
          registry,
          readiness,
          replies,
          context.txCache,
          toFocus,
          forgedEbs,
          published
        ),
        BudgetClient(replies),
        toFocus,
        forgedEbs,
        failure,
        announced
      )
