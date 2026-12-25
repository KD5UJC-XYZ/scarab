// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.Order
import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, IsBigLedgerPeer}
import xyz.kd5ujc.scarab.protocol.EbPoint

/** A peer's limit that refused work otherwise fit to be asked of it (`FetchLimit`,
  * ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/Trace.hs:222-223`).
  */
enum FetchLimit derives CanEqual:
  case BodyCount, TransactionCredit, CommandCount

object FetchLimit:
  given Order[FetchLimit] = Order.by(_.ordinal)
  given Ordering[FetchLimit] = Order[FetchLimit].toOrdering

/** Why work got a further copy: each owner's own request is overdue, or one waits behind another
  * that is (`FetchHedgeCause`, `Trace.hs:210-211` at ee9649b0); or, Scarab's own, a body's owner
  * that is not blocked has a body score (approved deviation, decisions register, 2026-12-25,
  * #1968).
  */
enum HedgeCause derives CanEqual:
  case OwnHeadExpiry, BlockedFollower, ChargedBodySource

/** What a closure's source was chosen on: when, its score then, and when it first offered the
  * closure (`FetchSelection`, `Trace.hs:205-208` at ee9649b0).
  */
final case class FetchSelection(
    at: MonotonicTime,
    score: Score,
    offeredAt: Option[MonotonicTime]
) derives CanEqual

/** A request without what its reply is checked against (`FetchRequest` of `Trace.hs:173-186` at
  * ee9649b0).
  */
final case class RequestSummary(ordinal: Ordinal, work: Work[EbPoint], bytes: BytesSize)
    derives CanEqual

object RequestSummary:
  /** `requestSummary` (`Trace/Policy.hs:41-49` at ee9649b0). */
  def of[P](key: AttemptKey[P], request: FetchRequest): RequestSummary =
    RequestSummary(key.ordinal, RuntimeState.workOf(request), RuntimeState.bytesOf(request))

/** What a peer's live requests hold beside what they may (`FetchUsage`, `Trace.hs:187-200` at
  * ee9649b0).
  */
final case class UsageSummary(
    transactionBytes: PayloadBytes,
    bodies: Int,
    transactionLimit: PayloadBytes,
    bodyLimit: Int
) derives CanEqual

object UsageSummary:
  /** `usageSummary` (`Trace/Policy.hs:51-58` at ee9649b0): a peer without a session has the limit
    * of an ordinary one.
    */
  def of[R, P](config: FetchConfig, peer: P, state: RuntimeState[R, P]): UsageSummary =
    val used = state.ledger.usage(peer)
    val size = state.sessions.get(peer).fold(IsBigLedgerPeer.NotBigLedgerPeer)(_.peerSize)
    UsageSummary(used.transactionBytes, used.bodyRequests, config.creditOf(size), config.bodies)

/** What the decision reports, with the facts of the transaction it happened in (the part of
  * `Observation`, `Trace/Policy.hs:36-39`, of `FetchRoutine`, `Trace.hs:213-220`, and of
  * `FetchDetail`, `Trace.hs:239-244` at ee9649b0, that `assignRequestsObserved` returns).
  */
enum FetchObservation[P] derives CanEqual:
  /** `FetchAdmitted`: the request, the service rate and the timing it was given, what its peer then
    * held, and for a job why this source.
    */
  case Admitted(
      key: AttemptKey[P],
      request: RequestSummary,
      serviceRate: ServiceRate,
      timing: TimingSnapshot,
      at: MonotonicTime,
      usage: UsageSummary,
      selected: Option[FetchSelection]
  )

  /** `FetchHedgeOpened`: the request is a further copy of its work. */
  case HedgeOpened(key: AttemptKey[P], request: RequestSummary, cause: HedgeCause)

  /** `FetchPressureChanged`: the limits that refused the client's work in this pass are not those
    * of the last. The reference names the client by a key of its first ordinal.
    */
  case PressureChanged(client: ClientRef[P], limits: SortedSet[FetchLimit], usage: UsageSummary)
