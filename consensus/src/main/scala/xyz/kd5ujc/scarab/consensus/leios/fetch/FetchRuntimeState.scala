// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.{Monoid, Order}
import cats.syntax.all.*
import scala.collection.immutable.{Queue, SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.DomainError
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, IsBigLedgerPeer, LeiosJobId}
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.given
import xyz.kd5ujc.scarab.protocol.EbPoint

/** A fault of the runtime's caller, not a decision about a request (`RequestError`,
  * ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/Runtime.hs:73-80`). `InvalidConfig` has no
  * case: a [[FetchConfig]] is checked when it is made, and a timing snapshot cannot fail with one.
  * `MissingAttempt` has none either: nothing raises it.
  */
enum RuntimeError extends DomainError derives CanEqual:
  /** The peer already has a client. */
  case SessionExists

  /** The client has used every request number. */
  case OrdinalExhausted

  /** A transaction request covers other than one job. */
  case InvalidRequestGeometry

  /** The client, or its receiver, is gone, or the runtime is closing. */
  case ClientClosed

/** Why a request was not admitted: a decision, not a fault of the peer (`AdmissionRejection`,
  * `Runtime.hs:87-98` at ee9649b0). Only the ledger's refusals are pressure.
  */
enum AdmissionRejection extends DomainError derives CanEqual:
  /** The runtime is closing, or the client is gone. */
  case SourceClosed

  /** The peer owes the reply of an overdue head. */
  case SourceBlocked

  /** The work is local, forged here, or has a copy that is not stalled. */
  case WorkIneligible

  /** The transaction request exceeds what the protocol allows. */
  case ProtocolInvalid

  /** The ledger refused the lease. */
  case ReservationRejected(reason: AdmissionError)

/** Whether a change is one for the coordinator to look at: whether the reference's transaction
  * calls `notifyReadiness`. Two changes notify if either does.
  */
enum RuntimeNotice derives CanEqual:
  case Notify, Quiet

object RuntimeNotice:
  given Monoid[RuntimeNotice] = Monoid.instance(
    Quiet,
    {
      case (Quiet, Quiet) => Quiet
      case _              => Notify
    }
  )

/** Whether new requests may be admitted: the reference's `runtimeClosing`, which its transactions
  * read beside the state (`Runtime.hs:107-108` at ee9649b0).
  */
enum Admission derives CanEqual:
  case Open, Closing

/** What a transition reads beside the state: the configuration (`runtimeConfig`) and whether the
  * runtime is closing (`runtimeClosing`, `Runtime.hs:101-113` at ee9649b0).
  */
final case class RuntimeEnv(config: FetchConfig, admission: Admission) derives CanEqual

/** A body claim's local owner, numbered from the first: a `Natural` in the reference, so without
  * bound (`nextLocalOwner`, `Runtime.hs:135-137` at ee9649b0).
  */
opaque type LocalToken = BigInt

object LocalToken:
  val first: LocalToken = BigInt(0)
  extension (t: LocalToken) def next: LocalToken = t + 1
  given Order[LocalToken] = Order.fromOrdering(using Ordering.BigInt)
  given CanEqual[LocalToken, LocalToken] = CanEqual.derived

/** Who owns the writing of pending work: a network request until its writer accepts it, or a local
  * operation of the node (`PendingOwner`, `Runtime.hs:800-801` at ee9649b0).
  */
enum PendingOwner[P] derives CanEqual:
  case Network(key: AttemptKey[P])
  case Local(token: LocalToken)

/** Whether the writer has accepted a network owner's reply; a local owner stays submitting (the
  * `Bool` of `pending`, `Runtime.hs:127-131` at ee9649b0).
  */
enum Acceptance derives CanEqual:
  case Submitting, Accepted

/** The owner of pending work, and whether its reply was accepted. */
final case class PendingClaim[P](owner: PendingOwner[P], acceptance: Acceptance) derives CanEqual

/** Whether a request was committed to the wire (`committed`, `Runtime.hs:198` at ee9649b0). */
enum Commitment derives CanEqual:
  case Uncommitted, Committed

/** Whether the handler of a request's reply has finished (`settled`, `Runtime.hs:199` at ee9649b0).
  */
enum Settlement derives CanEqual:
  case Open, Settled

/** A request and the facts of its life (`Attempt`, `Runtime.hs:194-200` at ee9649b0). A settled
  * request stays until the return of its send is seen.
  */
final case class Attempt(
    request: FetchRequest,
    work: Work[EbPoint],
    clock: RequestClock,
    commitment: Commitment,
    settlement: Settlement
) derives CanEqual

/** Whether a complete reply is waiting for, or in, its local handler (`localHandler`,
  * `Runtime.hs:177-179` at ee9649b0). While it is, the peer's head is neither expired nor
  * activated.
  */
enum LocalHandler derives CanEqual:
  case Free, Busy

/** Whether input is being handed to the decoder, which may yet show an earlier receipt
  * (`publishingInput`, `Runtime.hs:180-182` at ee9649b0).
  */
enum InputPublication derives CanEqual:
  case Waiting, Publishing

/** One client run at a peer: its request numbers, its queues and what it observed (`Session`,
  * `Runtime.hs:144-190` at ee9649b0). `R` is how the round trip of the client's connection is read
  * (`connectionRtt`), which admission reads; the transitions only keep it. `reportedBlocked` is for
  * traces and is not here.
  *
  * @param queued
  *   requests admitted and not yet taken by the client, the queue the reference shares with the
  *   kernel's peer
  * @param wireQueue
  *   requests committed, in the order their replies come
  * @param sendQueue
  *   requests committed whose send has not returned
  * @param receiver
  *   the request whose reply the client is receiving
  * @param previousReceipt
  *   when the last byte of the last complete reply was read
  * @param receiverReady
  *   when the handler of the last reply finished
  * @param pressure
  *   the limits that refused this peer's work in the last pass of the decision, as last reported
  * @param bodyPenalty
  *   the stalls of body requests, kept as the closure's are: Scarab's own, an approved deviation
  *   (decisions register, 2026-12-25, #1968), as the reference charges no body request
  */
final case class Session[R, P](
    invocation: Invocation,
    peerSize: IsBigLedgerPeer,
    roundTrips: R,
    nextOrdinal: Ordinal,
    queued: Queue[CommandKey],
    wireQueue: Queue[AttemptKey[P]],
    sendQueue: Queue[AttemptKey[P]],
    receiver: Option[AttemptKey[P]],
    previousReceipt: Option[MonotonicTime],
    receiverReady: Option[MonotonicTime],
    localHandler: LocalHandler,
    input: InputPublication,
    pressure: SortedSet[FetchLimit],
    closurePenalty: PeerPenalty,
    bodyPenalty: PeerPenalty
):
  /** `localHandler || publishingInput`: the head's time is not the peer's. */
  def protectsHead: Boolean = (localHandler, input) match
    case (LocalHandler.Free, InputPublication.Waiting) => false
    case _                                             => true

  /** `closureScore` (`Runtime.hs:716-717` at ee9649b0): the closure score at `now`; reading it
    * renews nothing.
    */
  def closureScore(now: MonotonicTime): Score = closurePenalty.effectiveScore(now)

  /** The body score at `now`, read as the closure score is (approved deviation, #1968). */
  def bodyScore(now: MonotonicTime): Score = bodyPenalty.effectiveScore(now)

  /** Whether the peer has let a body request's deadline pass lately: a body score above zero. */
  def bodyStanding(now: MonotonicTime): BodyStanding =
    if bodyScore(now) > Score.zero then BodyStanding.Charged else BodyStanding.Clear

  /** The evidence a stall of the work is charged to: a job's to the closure score, as the
    * reference's; a body's to the body score.
    */
  def penaltyOf(work: Work[EbPoint]): PeerPenalty = work match
    case Work.Job(_, _) => closurePenalty
    case Work.Body(_)   => bodyPenalty

  /** The session with the evidence a stall of the work is charged to replaced. */
  def withPenaltyOf(work: Work[EbPoint], penalty: PeerPenalty): Session[R, P] = work match
    case Work.Job(_, _) => copy(closurePenalty = penalty)
    case Work.Body(_)   => copy(bodyPenalty = penalty)

/** Whether a session's body score is above zero (approved deviation, decisions register,
  * 2026-12-25, #1968). A charged peer's body requests hold back no peer without a charge.
  */
enum BodyStanding derives CanEqual:
  case Clear, Charged

object Session:
  def opened[R, P](
      invocation: Invocation,
      peerSize: IsBigLedgerPeer,
      roundTrips: R
  ): Session[R, P] =
    Session(
      invocation,
      peerSize,
      roundTrips,
      Ordinal.first,
      Queue.empty,
      Queue.empty,
      Queue.empty,
      None,
      None,
      None,
      LocalHandler.Free,
      InputPublication.Waiting,
      SortedSet.empty,
      PeerPenalty.Clear,
      PeerPenalty.Clear
    )

/** The client of one invocation at a peer: what every callback keeps (`Client`,
  * `Runtime.hs:203-207` at ee9649b0, without the runtime).
  */
final case class ClientRef[P](peer: P, invocation: Invocation) derives CanEqual

object ClientRef:
  given [P: Order]: Order[ClientRef[P]] = Order.by(c => (c.peer, c.invocation))

/** What a charge of a peer's closure score saw, taken when it was charged (`PenaltyCharge`,
  * `Runtime.hs:647-662` at ee9649b0); for a body, of its body score (#1968).
  */
final case class PenaltyCharge[P](
    attempt: AttemptKey[P],
    work: Work[EbPoint],
    bytes: BytesSize,
    at: MonotonicTime,
    before: PenaltySnapshot,
    effective: Score,
    after: PenaltySnapshot
) derives CanEqual

/** The facts the clients and the coordinator share: live sessions, requests, leases and the owners
  * of pending writes (`RuntimeState`, `Runtime.hs:116-141` at ee9649b0).
  *
  * @param pending
  *   work with an owner of its writing, apart from any credit
  * @param localForges
  *   points whose payload is known here, which no new request fetches
  */
final case class RuntimeState[R, P](
    sessions: SortedMap[P, Session[R, P]],
    attempts: SortedMap[AttemptKey[P], Attempt],
    ledger: RequestLedger[P, EbPoint],
    pending: SortedMap[Work[EbPoint], PendingClaim[P]],
    localForges: SortedSet[EbPoint],
    nextLocalOwner: LocalToken,
    nextInvocation: Invocation
):
  /** `workOwners` (`Runtime.hs:290-291` at ee9649b0): the live leases of the work, by peer. */
  def workOwners(work: Work[EbPoint]): List[AttemptKey[P]] =
    ledger.owners.get(work).fold(List.empty[AttemptKey[P]])(_.toSortedMap.values.toList)

  /** The session of the client, if it is still the live one (`liveSession`, `Runtime.hs:756-759` at
    * ee9649b0).
    */
  def liveSession(client: ClientRef[P]): Option[Session[R, P]] =
    sessions.get(client.peer).filter(_.invocation === client.invocation)

  /** The first committed request in the peer's reply queue (`headAttempt`, `Runtime.hs:732-735` at
    * ee9649b0).
    */
  def headAttempt(peer: P): Option[Attempt] =
    sessions.get(peer).flatMap(_.wireQueue.headOption).flatMap(attempts.get)

  /** The peer's head is overdue and its reply has not been read (`blocked`, `Runtime.hs:722-727` at
    * ee9649b0).
    */
  def blocked(peer: P): Boolean =
    headAttempt(peer).exists(a => a.clock.expiry == Expiry.Fired && a.clock.receipt.isEmpty)

  /** A first copy of the work, or a further one when every copy is stalled (`workEligible`,
    * `Runtime.hs:299-307` at ee9649b0).
    */
  def workEligible(work: Work[EbPoint]): Boolean = copyable(work)(blocked)

  /** Whether the work may be asked of `candidate` at `now`: [[workEligible]], and beside it, for a
    * candidate without a body score, a copy of a body whose every copy is held by a peer that is
    * blocked or has one (approved deviation, decisions register, 2026-12-25, #1968). Where no owner
    * has a body score, it is [[workEligible]].
    */
  def workEligibleFor(candidate: Session[R, P], work: Work[EbPoint], now: MonotonicTime): Boolean =
    (work, candidate.bodyStanding(now)) match
      case (Work.Body(_), BodyStanding.Clear) =>
        copyable(work)(peer =>
          blocked(peer) ||
            sessions.get(peer).exists(_.bodyStanding(now) == BodyStanding.Charged)
        )
      case (Work.Body(_), BodyStanding.Charged) | (Work.Job(_, _), _) => workEligible(work)

  /** Not forged here, not pending, and every copy live and `stalled`. */
  private def copyable(work: Work[EbPoint])(stalled: P => Boolean): Boolean =
    !localForges.contains(work.point) && !pending.contains(work) &&
      workOwners(work).forall(key =>
        sessions.get(key.peer).exists(_.invocation === key.invocation) &&
          attempts.contains(key) && stalled(key.peer)
      )

  /** The earliest deadline of a head the coordinator is to wait for (`nextDeadline`,
    * `Runtime.hs:633-643` at ee9649b0).
    */
  def nextDeadline: Option[MonotonicTime] =
    sessions.toList
      .flatMap((peer, session) =>
        if session.protectsHead then None
        else
          headAttempt(peer)
            .filter(a => a.clock.expiry == Expiry.Pending && a.clock.receipt.isEmpty)
            .flatMap(_.clock.deadline)
      )
      .minimumOption

object RuntimeState:
  /** No session, request or owner (`newRuntime`, `Runtime.hs:209-213` at ee9649b0). */
  def empty[R, P: Order]: RuntimeState[R, P] =
    given Ordering[P] = Order[P].toOrdering
    given Ordering[AttemptKey[P]] = Order[AttemptKey[P]].toOrdering
    given Ordering[Work[EbPoint]] = Order[Work[EbPoint]].toOrdering
    given Ordering[EbPoint] = Order[EbPoint].toOrdering
    RuntimeState(
      SortedMap.empty,
      SortedMap.empty,
      RequestLedger.empty[P, EbPoint],
      SortedMap.empty,
      SortedSet.empty,
      LocalToken.first,
      Invocation.first
    )

  /** `workOf` (`Runtime.hs:276-279` at ee9649b0): a body, or the request's least job. */
  def workOf(request: FetchRequest): Work[EbPoint] = request match
    case FetchRequest.Body(point, _, _)         => Work.Body(point)
    case FetchRequest.Transactions(point, jobs) => Work.Job(point, LeiosJobId(jobs.head._1))

  /** `bytesOf` (`Runtime.hs:281-284` at ee9649b0): the size offered, or the jobs' sizes summed as
    * `Word32`.
    */
  def bytesOf(request: FetchRequest): BytesSize = request match
    case FetchRequest.Body(_, offered, _) => offered
    case FetchRequest.Transactions(_, jobs) =>
      jobs.toSortedMap.values.foldLeft(BytesSize.zero)(_ + _.bytes)
