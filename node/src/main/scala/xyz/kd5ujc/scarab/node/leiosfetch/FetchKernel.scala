// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.Order
import cats.data.{NonEmptyVector, OptionT}
import cats.effect.kernel.{Async, Clock, Outcome}
import cats.effect.syntax.all.*
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.leios.{AnnouncementFields, EbBounds, ElId, LeiosClaim, StdGen}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  FetchDecision,
  FetchEvent,
  FetchObservation,
  FetchOutstanding,
  FetchRuntime,
  LeiosVotingHorizon,
  MonotonicTime,
  PenaltyCharge,
  RuntimeError,
  WorkClosed
}
import xyz.kd5ujc.scarab.crypto.bls.RbHash
import xyz.kd5ujc.scarab.node.{LeiosAnnouncementToFocus, LeiosTxCache}
import xyz.kd5ujc.scarab.node.forge.ForgedLeiosEb
import xyz.kd5ujc.scarab.protocol.EbPoint
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{LeiosStore, LeiosStoreError}

import FetchFacts.{ForgedWork, Held, RoundTrips}

/** The node's part of the Leios fetch (`MiniProtocol/LeiosFetch/Kernel.hs` of ouroboros-consensus
  * ee9649b0): the admission of accepted announcements and of the node's own endorser blocks, the
  * workers that take them in, the decision of what is asked of which peer, the focuser of verified
  * certificates and the pruning at the immutable tip.
  *
  * Admission is a step of the announcement's acceptance: it is asked for while the node's
  * announcement state is held ([[xyz.kd5ujc.scarab.node.LeiosCentral.announced]]), before
  * `outstanding`, which it does not take. The locks are taken in that order: the announcement
  * state, `outstanding`, the facts.
  *
  * @param published
  *   ends once no acceptance is under way. The reference accepts, admits and relays in one
  *   transaction; here an announcement is admitted just before it is published, so its worker
  *   passes here first, as does by waiting for it that of a forged endorser block, and nothing that
  *   comes of either is seen before the announcement
  * @param observe
  *   where the events of each decision are told, once it is made and with nothing held
  */
final class FetchKernel[F[_], P: Order, E](
    facts: FetchFacts[F, P, LeiosAnnouncementToFocus, ForgedLeiosEb, E],
    outstanding: MVar[F, FetchOutstanding[P]],
    replies: Replies[F, P, LeiosAnnouncementToFocus, ForgedLeiosEb, E],
    cache: LeiosTxCache[F],
    faults: Faults[E],
    published: F[Unit],
    observe: FetchEvent[P] => F[Unit]
)(using F: Async[F]):
  private type State = Held[F, P, LeiosAnnouncementToFocus, ForgedLeiosEb, E]
  private type Step[X] = FetchRuntime.Step[RoundTrips, P, X]

  /** `enqueueLeiosAnnouncement` (`Kernel.hs:553-567` at ee9649b0), tried once: `anc`, announced by
    * the header of hash `header`, queued for its election's focus and the coordinator woken.
    */
  def admitAnnouncement(header: RbHash, anc: LeiosAnnouncementToFocus): F[Admission[F]] =
    admitting(held =>
      OptionT(facts.metadata.submitIn(held, header, anc))
        .map((queued, _) => (queued, Readiness.Notice.Notify))
    )

  /** The queues' part of `onForgedLeiosEb` (`Kernel.hs:620-636` at ee9649b0), tried once: the
    * announcement of `eb` queued for its election's focus and, unless its point is pruned, `eb`
    * queued to be written, all or neither. A new entry claims its point in the same step, so that
    * no request for any of it is sent from then on; one that joins another, or finds its point
    * written already, claims nothing.
    */
  def admitForged(
      header: RbHash,
      anc: LeiosAnnouncementToFocus,
      eb: ForgedLeiosEb
  ): F[Admission[F]] =
    val point = anc.fields.point
    admitting(held =>
      OptionT(facts.metadata.submitIn(held, header, anc)).flatMap((announced, metadata) =>
        if held.retired(point) then OptionT.some((announced, Readiness.Notice.Notify))
        else
          OptionT(facts.forged.submitIn(announced, point, ForgedWork(eb, metadata)))
            .map((queued, admission) =>
              if admission.newlyOwned then
                val (claimed, told) =
                  facts.abandoning(facts.runtime.claimLocalForge[Step](point))(queued)
                (claimed, told |+| Readiness.Notice.Notify)
              else (queued, Readiness.Notice.Notify)
            )
      )
    )

  /** One run of an admission: nothing changes while a queue is full, or once none admits. */
  private def admitting(
      admit: State => OptionT[
        [X] =>> Either[WorkClosed.type, X],
        (State, Readiness.Notice)
      ]
  ): F[Admission[F]] =
    facts
      .attempted[Either[Admission.Unadmitted, Unit]](held =>
        admit(held).value match
          case Left(WorkClosed) =>
            val why =
              if held.closing then Admission.Unadmitted.Closing else Admission.Unadmitted.Failed
            Some((held, why.asLeft, Readiness.Notice.Quiet))
          case Right(admitted) => admitted.map((after, notice) => (after, ().asRight, notice))
      )
      .map(_.fold(Admission.Full(_), _.fold(Admission.Refused(_), _ => Admission.Admitted())))

  /** `withLeiosFetchWorkers` (`Kernel.hs:643-682` at ee9649b0): the receipts' scope around the
    * workers of the announcements, of the received bodies and of the forged endorser blocks, while
    * `action` runs. What was admitted before is taken in. Once `action` ended, however it did, no
    * more is admitted, and what was drains, the forged first, as each may wait for the scopes
    * outside its own. The first failure of any ends all of it and is raised.
    */
  def withWorkers[X](action: F[X])(using Raise[F, E]): F[X] =
    facts.receipts
      .withReceiptTasks(
        facts.metadata.withOwnedWork(faults)((_, anc) =>
          published *> register(anc).as(F.pure(false))
        )(
          facts.withBodyWorkers(
            facts.forged.withOwnedWork(faults)(submitForge(_, _))(action.guarantee(facts.close))
          )
        )
      )
      .guarantee(facts.clearLocalForges)

  /** `registerAnnouncement` (`Kernel.hs:569-592` at ee9649b0): the endorser block listed to fetch
    * where it takes its election's focus, and then the coordinator woken. One pruned meanwhile, or
    * whose election has its focus, changes nothing: an equivocation is tracked only if a
    * certificate names it.
    */
  private def register(anc: LeiosAnnouncementToFocus): F[Unit] =
    val election = anc.fields.election
    outstanding
      .modify(o =>
        if o.isPruned(election.slot) || o.elFocus.contains(election) then (o, false)
        else
          (
            o.recordReferencedPoint(anc.fields.point, anc.onset)
              .focusElectionIfUnfocused(election, anc.fields.ebHash),
            true
          )
      )
      .flatMap(facts.readiness.signal.whenA(_))

  /** `submitForge` (`Kernel.hs:660-682` at ee9649b0): a forged endorser block, once its
    * announcement is registered, and so published, marked as the node's own to write and handed to
    * the writer. Its claim goes when the write is settled, or at once where there is none. Where
    * the announcements' queue or the receipts closed, whose failure their own scope tells, nothing
    * is written and no fault is raised.
    */
  private def submitForge(point: EbPoint, work: ForgedWork[ForgedLeiosEb])(using
      Raise[F, E]
  ): F[F[Boolean]] =
    val released = facts.releaseLocalForge(point)
    val abandoned = released.as(F.pure(false))
    val submitted = outstanding
      .modify(o =>
        if o.isPruned(point.slot) then (o, false) else (o.markReceivingFromForge(point), true)
      )
      .ifM(
        replies
          .submitForged(point, work.block)
          .flatMap(_.fold(abandoned)(settled => F.pure(settled.guarantee(released)))),
        abandoned
      )
    Handle
      .allow[WorkClosed.type](facts.metadata.awaitAdmission(work.metadata).as(true))
      .rescue(_ => F.pure(false))
      .ifM(submitted, abandoned)
      .guaranteeCase {
        case Outcome.Succeeded(_)                    => F.unit
        case Outcome.Errored(_) | Outcome.Canceled() => released
      }

  /** `leiosFetchDecisionLoop` (`Kernel.hs:693-761` at ee9649b0): one decision after each wake-up,
    * at the coordinator's signal or at the earliest deadline of a request, for as long as it runs;
    * what it did is told after it, with nothing held (`:759` there). It ends only by a failure, its
    * owner's to treat as fatal.
    */
  def decideForever[R](
      currentSlot: F[Option[Word64]],
      forecasts: F[FetchKernel.Forecasts[R]]
  )(using Raise[F, RuntimeError]): F[Nothing] =
    (facts.nextDeadline.flatMap(facts.readiness.waitForWakeup) *>
      decide(currentSlot, forecasts).flatMap(_.events.traverse_(observe))).foreverM

  /** One decision (`Kernel.hs:696-760` at ee9649b0), at the time read before `outstanding` is
    * waited for: the requests whose deadline passed are expired, then the peers' offers are
    * assigned. The registered peers are read under `outstanding`, so nothing is assigned to one
    * whose requests were given back; the slot and the forecasts are too, one reading of the
    * immutable tip for the whole pass.
    */
  def decide[R](
      currentSlot: F[Option[Word64]],
      forecasts: F[FetchKernel.Forecasts[R]]
  )(using Raise[F, RuntimeError]): F[FetchKernel.Decided[P]] =
    Clock[F].monotonic
      .map(MonotonicTime.of)
      .flatMap(now =>
        F.uncancelable(_ =>
          outstanding.evalModify(o =>
            for
              peers <- facts.peers
              slot <- currentSlot
              forecast <- forecasts
              charged <- facts.expireHeads(now, o.stillNeeds)
              decided <- FetchDecision[RoundTrips, P].assignRequests(
                facts.transactions,
                now,
                forecast.ebBounds,
                slot.flatMap(forecast.votingHorizon),
                peers.closureTimes,
                peers.offers,
                o
              )
            yield decided.map(FetchKernel.Decided[P](charged, _))
          )
        )
      )

  /** `leiosFetchCertificateFocuser` (`Kernel.hs:776-796` at ee9649b0): each batch of verified
    * claims moves its elections' focus, in order, and then wakes the coordinator, for as long as it
    * runs. A batch taken and not focused is lost, so its failure is its owner's to treat as fatal.
    */
  def focusForever(
      consume: F[NonEmptyVector[(LeiosClaim, AnnouncementFields)]]
  ): F[Nothing] =
    (consume.flatMap(batch =>
      outstanding.update(o =>
        batch.foldLeft(o) { case (acc, (claim, announcement)) =>
          FetchKernel.focused(acc, claim, announcement)
        }
      )
    ) *> facts.readiness.signal).foreverM

  /** `pruneLeiosFetchToImmTip` (`Kernel.hs:804-829` at ee9649b0), after what LeiosNotify holds: the
    * cache, the outstanding work, then the facts, with the coordinator woken.
    */
  def prunedToImmTip(immutableTip: Word64): F[Unit] =
    cache.evictOlderThan(immutableTip) *>
      outstanding.update(_.prunedToImmTip(immutableTip)) *>
      facts.pruneTo(immutableTip)

object FetchKernel:
  /** What one decision did: the peers it charged for a request overdue, and what it assigned. */
  final case class Decided[P](
      charged: List[PenaltyCharge[P]],
      assigned: Vector[FetchObservation[P]]
  ):
    /** The events of the clients among them, the charges first (`Kernel.hs:742-757` at ee9649b0).
      */
    def events: Vector[FetchEvent[P]] =
      charged.toVector.map(FetchEvent.penalty) ++ assigned.flatMap(FetchEvent.of)

  /** `focus` (`Kernel.hs:793-796` at ee9649b0): the election a verified claim's slot and its
    * announcement's electee name, moved to the endorser block it certifies.
    */
  def focused[P](
      outstanding: FetchOutstanding[P],
      claim: LeiosClaim,
      announcement: AnnouncementFields
  ): FetchOutstanding[P] =
    outstanding.focusCertifiedEb(
      ElId(claim.slot, announcement.election.pool),
      announcement.ebHash
    )

  /** What one pass of the decision forecasts from the immutable tip, all from one reading of it
    * (`forecastEbBounds` and `mbHorizon`, `Kernel.hs:549-580` at d6856cd1): the ledger's bounds on
    * an endorser block of a slot, `E` why they cannot be forecast; and, for the current slot, how
    * far back a point is still worth voting on, none where the ledger does not reach that far.
    */
  final case class Forecasts[+E](
      ebBounds: Word64 => Either[E, EbBounds],
      votingHorizon: Word64 => Option[LeiosVotingHorizon]
  )

  /** The outstanding work at the start (`newLeiosFetchKernel`, `Kernel.hs:250-259` at ee9649b0):
    * every endorser block whose whole closure the store holds, announced no earlier than the
    * immutable tip, held with nothing to fetch, and everything pruned below the tip.
    */
  def initialized[F[_]: Async, P: Order](
      store: LeiosStore[F],
      prng: StdGen,
      immutableTip: Word64
  )(using Raise[F, LeiosStoreError]): F[FetchOutstanding[P]] =
    store
      .scanCompleteEbClosuresNotOlderThanSlot(immutableTip)
      .map(FetchOutstanding.initialized[P](prng, _, immutableTip))
