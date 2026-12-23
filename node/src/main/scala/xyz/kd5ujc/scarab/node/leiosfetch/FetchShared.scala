// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.Order
import cats.effect.kernel.{Async, Clock}
import cats.syntax.all.*
import fs2.concurrent.SignallingRef
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  AcceptedAnnouncement,
  AnnouncingHeader,
  LeiosAnnounceState
}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  FetchConfig,
  FetchEvent,
  FetchOutstanding,
  WorkCapacities
}
import xyz.kd5ujc.scarab.crypto.bls.RbHash
import xyz.kd5ujc.scarab.node.{
  LeiosAcquisitions,
  LeiosAnnouncementToFocus,
  LeiosNotifyHandling,
  LeiosPeerLifetimeId,
  LeiosTxCache
}
import xyz.kd5ujc.scarab.node.forge.ForgedLeiosEb
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosTxHash}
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
  * @param announcements
  *   the announcements the node accepted, with when, which the voter reads (`AnnounceState`,
  *   ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/AnnounceState.hs:71-201`)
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
    val announcements: SignallingRef[F, LeiosAnnounceState]
)(using F: Async[F]):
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
