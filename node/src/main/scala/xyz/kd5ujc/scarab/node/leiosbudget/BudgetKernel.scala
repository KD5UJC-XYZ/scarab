// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosbudget

import cats.Order
import cats.data.NonEmptyVector
import cats.effect.kernel.{Async, Ref}
import cats.effect.std.Queue
import cats.mtl.Raise
import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.consensus.leios.{AnnouncementFields, ElId, LeiosClaim, StdGen}
import xyz.kd5ujc.scarab.consensus.leios.peerbudget.{
  BudgetDecision,
  BudgetOutstanding,
  FetchLimits,
  OfferPrune
}
import xyz.kd5ujc.scarab.node.{LeiosAnnouncementToFocus, LeiosTxCache}
import xyz.kd5ujc.scarab.node.forge.ForgedLeiosEb
import xyz.kd5ujc.scarab.node.leiosfetch.{FetchKernel, MVar, Readiness}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{LeiosStore, LeiosStoreError}

/** The threads of the fetch (`MiniProtocol/LeiosFetch/Kernel.hs:446-672` of ouroboros-consensus
  * ea09ca5b): the decision, the focusers of announcements and of verified certificates, what takes
  * in the endorser blocks the node forged, and the pruning at the immutable tip. Each runs until it
  * fails.
  *
  * @param announcements
  *   the announcements the focuser has yet to act on. It is written only for an election's first
  *   announcement, so it never holds more than there are volatile elections
  * @param forgedEbs
  *   the endorser blocks the node forged and has yet to take in, each in its election
  * @param published
  *   ends once no acceptance of an announcement is under way. The reference accepts and queues in
  *   one transaction; here an announcement is queued just before it is published, so what is taken
  *   from a queue passes here before it is acted on
  */
final class BudgetKernel[F[_], P: Order](
    limits: FetchLimits,
    outstanding: MVar[F, BudgetOutstanding[P]],
    registry: Ref[F, BudgetRegistry[F, P]],
    readiness: Readiness[F],
    replies: BudgetReplies[F, P],
    cache: LeiosTxCache[F],
    announcements: Queue[F, LeiosAnnouncementToFocus],
    forgedEbs: Queue[F, (ElId, ForgedLeiosEb)],
    published: F[Unit]
)(using F: Async[F]):

  /** `leiosFetchDecisionLoop` (`Kernel.hs:529-613` at ea09ca5b): one decision after each wake-up,
    * and the rest of [[BudgetKernel.LoopInterval]] since the wake-up waited out.
    */
  def decideForever[E](
      currentSlot: F[Option[Word64]],
      forecasts: F[FetchKernel.Forecasts[E]]
  ): F[Nothing] =
    (readiness.await *> F.monotonic.flatMap(start =>
      decide(currentSlot, forecasts) *> F.monotonic.flatMap(end =>
        F.sleep((BudgetKernel.LoopInterval - (end - start)).max(Duration.Zero))
      )
    )).foreverM

  /** One decision (`Kernel.hs:540-603` at ea09ca5b). The registered peers, their offers, the
    * current slot and the immutable tip are read while the state is held, so that nothing is
    * assigned to a peer whose unregistering already gave back its requests.
    *
    * The prunes and the requests are published after the state is released. A peer that
    * unregistered meanwhile still gets them, harmlessly: its LeiosFetch client takes nothing more
    * once it is told to stop, and a later registration is another peer.
    */
  def decide[E](
      currentSlot: F[Option[Word64]],
      forecasts: F[FetchKernel.Forecasts[E]]
  ): F[Unit] =
    outstanding
      .evalModify(o =>
        (registry.get.map(_.peers.registered), currentSlot, forecasts).mapN {
          (peers, slot, forecast) =>
            val decided = BudgetDecision.iteration(
              limits,
              forecast.ebBounds,
              slot.flatMap(forecast.votingHorizon),
              peers.view.mapValues(_.offerings).toMap,
              peers.view.mapValues(_.whetherBigLedgerPeer).toMap,
              o
            )
            (decided.outstanding, (decided, peers))
        }
      )
      .flatMap((decided, peers) =>
        registry.update(held =>
          decided.prunes.foldLeft(held) { case (acc, (id, prunes)) =>
            acc.changed(id)(peer =>
              peer.copy(offerings = OfferPrune.prune(prunes.toSortedMap, peer.offerings))
            )
          }
        ) *> decided.requests.toVector
          .traverse_((id, requests) => peers.get(id).traverse_(_.requestsToSend.offer(requests)))
      )

  /** `leiosFetchAnnouncementFocuser` (`Kernel.hs:471-512` at ea09ca5b): the endorser block of each
    * announcement listed to fetch if it takes its election's focus, and then the decision woken. A
    * second announcement of an election is an equivocation, and is tracked only if a certificate
    * names it.
    */
  def focusAnnounced: F[Nothing] =
    (announcements.take
      .flatMap(anc =>
        published *> outstanding
          .modify(_.announced(anc.fields, anc.onset))
          .flatMap(readiness.signal.whenA(_))
      ))
      .foreverM

  /** `leiosFetchCertificateFocuser` (`Kernel.hs:623-643` at ea09ca5b): each batch of verified
    * claims moves its elections' focus, in order, and then wakes the decision.
    */
  def focusCertified(
      consume: F[NonEmptyVector[(LeiosClaim, AnnouncementFields)]]
  ): F[Nothing] =
    (consume.flatMap(batch =>
      outstanding.update(o =>
        batch.foldLeft(o) { case (acc, (claim, announcement)) =>
          acc.focusCertifiedEb(ElId(claim.slot, announcement.election.pool), announcement.ebHash)
        }
      )
    ) *> readiness.signal).foreverM

  /** The worker `NodeKernel.forgedEndorserBlocks`
    * (`ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:602-635`
    * at ea09ca5b): the endorser blocks the node forged, taken in one at a time
    * ([[BudgetReplies.forged]]). One still queued when the node stops is never written, though its
    * ranking block may be on the chain: that block stays valid, and nothing will certify it, as no
    * peer is ever offered what it announces.
    */
  def takeForged(using Raise[F, LeiosStoreError]): F[Nothing] =
    forgedEbs.take.flatMap((el, eb) => published *> replies.forged(el, eb)).foreverM

  /** `pruneLeiosFetchToImmTip` (`Kernel.hs:652-672` at ea09ca5b): the cache, the state, then the
    * peers' offers and claims.
    */
  def prunedToImmTip(immutableTip: Word64): F[Unit] =
    cache.evictOlderThan(immutableTip) *>
      outstanding.update(_.prunedToImmTip(immutableTip)) *>
      registry.update(_.prunedTo(immutableTip))

object BudgetKernel:
  /** The loop's pace: at most one decision in 20 ms (`loopInterval`, `Kernel.hs:610-613` at
    * ea09ca5b).
    */
  val LoopInterval: FiniteDuration = 20.millis

  /** The state at the start (`newLeiosFetchKernel`, `Kernel.hs:208-239` at ea09ca5b): every
    * endorser block whose whole closure the store holds, announced no earlier than the immutable
    * tip, held with nothing to fetch, and everything pruned below the tip.
    */
  def initialized[F[_]: Async, P: Order](
      store: LeiosStore[F],
      prng: StdGen,
      immutableTip: Word64
  )(using Raise[F, LeiosStoreError]): F[BudgetOutstanding[P]] =
    store
      .scanCompleteEbClosuresNotOlderThanSlot(immutableTip)
      .map(BudgetOutstanding.initialized[P](prng, _, immutableTip))
