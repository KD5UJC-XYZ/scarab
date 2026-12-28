// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.kernel.{Async, Clock, Resource}
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import fs2.concurrent.SignallingRef
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.consensus.leios.{
  AcceptedAnnouncement,
  AnnouncementFields,
  AnnouncingHeader,
  EbBounds,
  IsBigLedgerPeer,
  LeiosAnnounceState,
  LeiosClaim,
  PeerOffer,
  TwoCertificationClaims
}
import xyz.kd5ujc.scarab.consensus.leios.fetch.RuntimeError
import xyz.kd5ujc.scarab.crypto.bls.RbHash
import xyz.kd5ujc.scarab.network.{KeepAliveRtt, LeiosInitiator, NetworkError}
import xyz.kd5ujc.scarab.network.selection.PeerPopulation
import xyz.kd5ujc.scarab.node.forge.ForgedLeiosEb
import xyz.kd5ujc.scarab.node.leiosfetch.{Admission, FetchKernel, KernelFault}
import xyz.kd5ujc.scarab.protocol.{ChainSync, EbPoint, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** How a node decides what it asks of which peer over LeiosFetch, and what it does with the
  * answers. The reference replaced the one with the other between two of its releases, whole.
  */
enum LeiosFetchPolicy derives CanEqual:
  /** That of the Leios build, rc-2026w51 (ouroboros-consensus ee9649b0): the peers ranked by their
    * round trips, requests with deadlines and penalties, copies of what is late, and work settled
    * by the store's receipts ([[leiosfetch.FetchShared]]).
    */
  case Ranked

  /** That of cardano-node 12.0.0 (ouroboros-consensus ea09ca5b): each peer in turn asked for what
    * it offers, within a budget of bytes in flight ([[leiosbudget.BudgetShared]]).
    */
  case PeerBudget

object LeiosFetchPolicy:
  /** The policy of the node of `build`; none where it runs no Leios. */
  def of(build: ReferenceBuild): Option[LeiosFetchPolicy] = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => None
    case ReferenceBuild.Leios                                    => Some(Ranked)
    case ReferenceBuild.Release12_0                              => Some(PeerBudget)

/** The upstream peers of a fetch as their mini-protocols see them, `P` telling one from another:
  * their registration, their offers and what their roll-forwards claim certified.
  */
trait LeiosPeerOffers[F[_], P]:
  /** `withLeiosFetchPeer`: the key of the peer's registration, which the first of its
    * mini-protocols makes and the others share. The first to end unregisters the peer and gives
    * back what it had in flight.
    */
  def registered(peer: P, isBig: IsBigLedgerPeer)(using
      Raise[F, RuntimeError]
  ): Resource[F, LeiosPeerLifetimeId[P]]

  /** `recordLeiosOffer`: the peer's offer, unless its point is older than what was pruned. */
  def recordOffer(id: LeiosPeerLifetimeId[P], point: EbPoint, offer: PeerOffer): F[Unit]

  /** `recordLeiosCertOffer` for the endorser block that the predecessor of a certifying header
    * announced: the claim counted, then the block offered whole, within the bounds of the
    * predecessor's ledger view.
    */
  def recordCertOffer(
      id: LeiosPeerLifetimeId[P],
      announced: AnnouncementFields,
      bounds: EbBounds
  )(using Raise[F, TwoCertificationClaims]): F[Unit]

  /** `recordLeiosJumpOffers`: `record` given the newest header the previous jump covered, to record
    * the offers of those after it; then this jump's `newest`.
    */
  def recordJump(id: LeiosPeerLifetimeId[P], newest: ChainSync.Point)(
      record: ChainSync.Point => F[Unit]
  ): F[Unit]

/** The node's Leios fetch as its peers' mini-protocols, its forge and its voter share it, whichever
  * its [[LeiosFetchPolicy]].
  *
  * @param announcements
  *   the announcements the node accepted, with when, which the voter reads (`AnnounceState`,
  *   ouroboros-consensus a65b396b `Ouroboros/Consensus/Leios/AnnounceState.hs:71-201`)
  */
trait LeiosFetching[F[_], P](val announcements: SignallingRef[F, LeiosAnnounceState])(using
    F: Async[F]
):
  /** The upstream peers as their mini-protocols see them. */
  def peers: LeiosPeerOffers[F, P]

  /** The announcement `anc`, whose slot begins at `onset`, taken for its election's focus, or why
    * not yet. Tried once, while the node's announcement state is held.
    */
  def admitAnnouncement(anc: AnnouncingHeader, onset: Option[FiniteDuration]): F[Admission[F]]

  /** The node's own endorser block `eb`, announced by `anc`, taken to be written, or why not yet;
    * tried as [[admitAnnouncement]] is.
    */
  def admitForged(
      anc: AnnouncingHeader,
      onset: Option[FiniteDuration],
      eb: ForgedLeiosEb
  ): F[Admission[F]]

  /** What the fetch registers a peer the governor chose from `population` as. */
  def classOf(population: PeerPopulation): IsBigLedgerPeer

  /** The LeiosFetch client of `peer` 's hot activation, inside the peer's registration. `keepAlive`
    * reads the connection's round trips.
    */
  def session(peer: P, population: PeerPopulation, keepAlive: KeepAliveRtt.Reader[F])(using
      Raise[F, NetworkError]
  ): Resource[F, LeiosInitiator.Client[F]]

  /** The fetch's own threads for the life of the resource: the decision, the focusers of the
    * announcements and of the verified `claims`, and what takes in the node's own endorser blocks.
    * One that fails tells `fatal`.
    */
  def threads[E](
      currentSlot: F[Option[Word64]],
      forecasts: F[FetchKernel.Forecasts[E]],
      claims: F[NonEmptyVector[(LeiosClaim, AnnouncementFields)]],
      fatal: KernelFault => F[Unit]
  ): Resource[F, Unit]

  /** `pruneLeiosFetchToImmTip`. */
  def prunedToImmTip(immutableTip: Word64): F[Unit]

  /** The announcement `anc`, new to the node, accepted as validated at `validatedAt`, in
    * picoseconds since the Unix epoch (`onValidAnnouncement`'s write, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Leios/AnnounceState.hs:122-126`, whose `announcementAge` is the distance
    * from its election slot's onset to its validation).
    */
  final def accepted(anc: AnnouncingHeader, validatedAt: BigInt): F[Unit] =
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
  final def validatedNow: F[BigInt] = Clock[F].realTimeInstant.map(LeiosNotifyHandling.picos)

object LeiosFetching:
  /** `thread` with its failure, or an exception of it, told to `fatal`, as the reference links its
    * threads to the node (`forkLinkedThread`).
    */
  def linked[F[_]](fatal: KernelFault => F[Unit])(
      thread: Raise[F, KernelFault] ?=> F[Unit]
  )(using F: Async[F]): F[Unit] =
    Handle
      .allow[KernelFault](thread)
      .rescue(fatal)
      .handleErrorWith(cause => fatal(KernelFault.Defect(cause)))
