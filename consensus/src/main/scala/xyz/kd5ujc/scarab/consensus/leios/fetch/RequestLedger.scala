// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.Order
import cats.data.NonEmptyMap
import cats.syntax.all.*
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.DomainError
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, IsBigLedgerPeer, LeiosJobId}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** Which of a peer's clients made a request, counted from the first: a `Natural` in the reference,
  * so without bound (ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/RequestState.hs:30-33`).
  */
opaque type Invocation = BigInt

object Invocation:
  val first: Invocation = BigInt(0)
  extension (i: Invocation)
    def next: Invocation = i + 1
    def toBigInt: BigInt = i
  given Order[Invocation] = Order.fromOrdering(using Ordering.BigInt)
  given CanEqual[Invocation, Invocation] = CanEqual.derived

/** A request's number in its invocation, a `Word64` (`RequestState.hs:30-33` at ee9649b0). */
opaque type Ordinal = BigInt

object Ordinal:
  val first: Ordinal = BigInt(0)
  def apply(number: Word64): Ordinal = number.toBigInt

  extension (o: Ordinal)
    /** The next number, none after the largest `Word64`: the reference refuses a request whose
      * number would be that one (`OrdinalExhausted`, `LeiosFetch/Runtime.hs` at ee9649b0), so that
      * the number never wraps onto a live one.
      */
    def next: Option[Ordinal] = Option.when(o < Word64.Max)(o + 1)
    def toBigInt: BigInt = o
  given Order[Ordinal] = Order.fromOrdering(using Ordering.BigInt)
  given CanEqual[Ordinal, Ordinal] = CanEqual.derived

/** One request of one peer: the peer's registration, its client's invocation and the request's
  * number in it. A local correlation, none of which is sent (`AttemptKey`, `RequestState.hs:30-33`
  * at ee9649b0).
  */
final case class AttemptKey[P](peer: P, invocation: Invocation, ordinal: Ordinal) derives CanEqual:
  /** The key in its peer's own queue. */
  def command: CommandKey = CommandKey(invocation, ordinal)

object AttemptKey:
  given [P: Order]: Order[AttemptKey[P]] =
    Order.by(key => (key.peer, key.invocation, key.ordinal))

/** A request's invocation and number in a queue whose owner is the peer (`CommandKey`,
  * `RequestState.hs:179-180` at ee9649b0).
  */
final case class CommandKey(invocation: Invocation, ordinal: Ordinal) derives CanEqual

object CommandKey:
  given Order[CommandKey] = Order.by(key => (key.invocation, key.ordinal))

/** What is fetched, of which several peers may each be asked for a copy: an endorser block's body
  * or one job of its transactions. The bodies come before the jobs, as the derived `Ord` has them
  * (`Work`, `RequestState.hs:35-42` at ee9649b0).
  */
enum Work[+Pt] derives CanEqual:
  case Body(point: Pt)
  case Job(point: Pt, id: LeiosJobId)

  /** The endorser block (`workPoint`). */
  def point: Pt

object Work:
  given [Pt: Order]: Order[Work[Pt]] = Order.from {
    case (Body(a), Body(b))     => a.compare(b)
    case (Body(_), Job(_, _))   => -1
    case (Job(_, _), Body(_))   => 1
    case (Job(a, i), Job(b, j)) => (a, i.toInt).compare((b, j.toInt))
  }

/** What one live request reserves, never the bytes of its reply (`Lease`, `RequestState.hs:44-49`
  * at ee9649b0). A body's bytes are recorded and take no credit.
  */
final case class Lease[+Pt](work: Work[Pt], bytes: BytesSize) derives CanEqual

/** What a peer's live requests hold (`Usage`, `RequestState.hs:51-59` at ee9649b0).
  *
  * @param bodyRequests
  *   at most the configured number, itself at most 32767
  * @param requestCount
  *   every request, those for no bytes among them, at most [[FetchConfig.MaxOutstandingRequests]];
  *   this count and the one before are each a `Word32` in the reference
  */
final case class Usage private[fetch] (
    transactionBytes: PayloadBytes,
    bodyRequests: Int,
    requestCount: Int
) derives CanEqual

object Usage:
  val none: Usage = Usage(PayloadBytes.zero, 0, 0)

/** Why a request is not admitted (`AdmissionError`, `RequestState.hs:78-87` at ee9649b0). */
enum AdmissionError extends DomainError derives CanEqual:
  /** The key already holds a lease. */
  case DuplicateAttempt

  /** The peer already has a live request for the same work, of whichever invocation. */
  case SamePeerCopy

  /** The peer has [[FetchConfig.MaxOutstandingRequests]] live requests. */
  case RequestCountLimit

  /** The peer has as many live body requests as the configuration allows. */
  case BodyCountLimit

  /** The job does not fit in what is left of the peer's credit now. */
  case TransactionCreditLimit

  /** The job exceeds the peer's whole credit, so it never fits. */
  case RequestExceedsCredit

/** The live requests: who was asked for what, and what that holds of each peer's credit (`Ledger`,
  * `RequestState.hs:61-76` at ee9649b0). The leases are the authority; the totals and the owners
  * are derived from them, and the three only change together, so:
  *
  *   - a peer's [[Usage]] is the sum over its leases, and a peer without one has no total;
  *   - `owners` is the inverse of `leases`, with no entry for work that nobody was asked for;
  *   - a peer has at most one live request for the same work.
  *
  * A lease is of the request, not of the work: it ends when the request does, whether or not the
  * work is complete.
  */
final case class RequestLedger[P, Pt] private (
    leases: SortedMap[AttemptKey[P], Lease[Pt]],
    private[fetch] val totals: SortedMap[P, Usage],
    owners: SortedMap[Work[Pt], NonEmptyMap[P, AttemptKey[P]]]
) derives CanEqual:

  /** `usage` (`RequestState.hs:92-93` at ee9649b0). */
  def usage(peer: P): Usage = totals.getOrElse(peer, Usage.none)

  /** How many peers have a live request for the work (`copies`, `RequestState.hs:95-96` at
    * ee9649b0).
    */
  def copies(work: Work[Pt]): Int = owners.get(work).fold(0)(_.length)

  /** The ledger with the lease, if the peer's budgets hold it: whole, never in part (`reserve`,
    * `RequestState.hs:98-130` at ee9649b0). Whether a further copy of the work is wanted at all is
    * the runtime's question.
    */
  def reserve(
      config: FetchConfig,
      size: IsBigLedgerPeer,
      key: AttemptKey[P],
      lease: Lease[Pt]
  )(using Order[P]): Either[AdmissionError, RequestLedger[P, Pt]] =
    val peer = key.peer
    val held = usage(peer)
    val counted = held.copy(requestCount = held.requestCount + 1)
    for
      _ <- Either.cond(!leases.contains(key), (), AdmissionError.DuplicateAttempt)
      _ <- Either.cond(
        !owners.get(lease.work).exists(_.contains(peer)),
        (),
        AdmissionError.SamePeerCopy
      )
      added <- lease.work match
        case Work.Body(_) =>
          for
            _ <- roomFor(held)
            _ <- Either.cond(
              held.bodyRequests < config.bodies,
              (),
              AdmissionError.BodyCountLimit
            )
          yield counted.copy(bodyRequests = held.bodyRequests + 1)
        case Work.Job(_, _) =>
          val credit = config.creditOf(size)
          val bytes = PayloadBytes.of(lease.bytes)
          val transactionBytes = held.transactionBytes + bytes
          for
            _ <- Either.cond(!(bytes > credit), (), AdmissionError.RequestExceedsCredit)
            _ <- roomFor(held)
            _ <- Either.cond(
              !(transactionBytes > credit),
              (),
              AdmissionError.TransactionCreditLimit
            )
          yield counted.copy(transactionBytes = transactionBytes)
    yield RequestLedger(
      leases.updated(key, lease),
      totals.updated(peer, added),
      owners.updatedWith(lease.work)(asked =>
        Some(asked.fold(NonEmptyMap.one(peer, key))(_.add(peer -> key)))
      )
    )

  private def roomFor(held: Usage): Either[AdmissionError, Unit] =
    Either.cond(
      held.requestCount < FetchConfig.MaxOutstandingRequests,
      (),
      AdmissionError.RequestCountLimit
    )

  /** The ledger without the request's lease, or none if the key holds no lease: it was released, or
    * went with its peer, and this ledger stands (`release`, `RequestState.hs:132-154` at ee9649b0,
    * which returns whether it owned one). A late release cannot end a later invocation's request
    * for the same work.
    */
  def release(key: AttemptKey[P]): Option[RequestLedger[P, Pt]] =
    leases.get(key).map { lease =>
      val held = usage(key.peer)
      val counted = held.copy(requestCount = held.requestCount - 1)
      val left = lease.work match
        case Work.Body(_) => counted.copy(bodyRequests = held.bodyRequests - 1)
        case Work.Job(_, _) =>
          counted.copy(transactionBytes = held.transactionBytes - PayloadBytes.of(lease.bytes))
      RequestLedger(
        leases - key,
        if left == Usage.none then totals - key.peer else totals.updated(key.peer, left),
        RequestLedger.removeOwner(key.peer, lease.work, owners)
      )
    }

  /** The ledger without any request of the peer (`removePeer`, `RequestState.hs:156-165` at
    * ee9649b0). The job pool's count of requests is not touched here.
    */
  def removePeer(peer: P)(using Order[P]): RequestLedger[P, Pt] =
    val (removed, retained) = leases.partition((key, _) => key.peer === peer)
    RequestLedger(
      retained,
      totals - peer,
      removed.valuesIterator.foldLeft(owners)((asked, lease) =>
        RequestLedger.removeOwner(peer, lease.work, asked)
      )
    )

object RequestLedger:
  /** `emptyLedger`. */
  def empty[P: Order, Pt: Order]: RequestLedger[P, Pt] =
    given Ordering[P] = Order[P].toOrdering
    given Ordering[AttemptKey[P]] = Order[AttemptKey[P]].toOrdering
    given Ordering[Work[Pt]] = Order[Work[Pt]].toOrdering
    RequestLedger(SortedMap.empty, SortedMap.empty, SortedMap.empty)

  /** `removeOwner` (`RequestState.hs:167-177` at ee9649b0): the work's entry goes with its last
    * owner.
    */
  private def removeOwner[P, Pt](
      peer: P,
      work: Work[Pt],
      owners: SortedMap[Work[Pt], NonEmptyMap[P, AttemptKey[P]]]
  ): SortedMap[Work[Pt], NonEmptyMap[P, AttemptKey[P]]] =
    owners.updatedWith(work)(_.flatMap(asked => NonEmptyMap.fromMap(asked - peer)))
