// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  AttemptKey,
  FetchRequest,
  FetchRuntime,
  LocalToken,
  RuntimeState
}

import FetchFacts.RoundTrips
import ReplyOwnership.Step

/** What the handler of one answer does with the claims of its request, each a transition of the
  * facts (`ReplyOwnership`, ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/Client/Replies.hs:177-203`). The policy events the reference returns
  * with them, and `bodyWon`, which is only one, wait for the policy traces (#1809).
  *
  * @param claimUseful
  *   the submission of the answer's transactions is this handler's, unless another has it
  * @param claimBody
  *   the request's claim of a body made a local one, for the worker that takes the body
  * @param accepted
  *   the writer accepted the write; the request's credit goes, once
  * @param settled
  *   the receipt of the write is done
  * @param abandonUnsubmitted
  *   the request's claims that no writer accepted go; a body's local claim stays its worker's
  * @param abandonAccepted
  *   the writer accepted, but no receipt was installed: the claim goes as admission closes
  */
final case class ReplyOwnership[P](
    claimUseful: Step[P, Boolean],
    claimBody: Step[P, Option[LocalToken]],
    accepted: Step[P, Unit],
    settled: Step[P, Unit],
    abandonUnsubmitted: Step[P, Unit],
    abandonAccepted: Step[P, Unit]
)

object ReplyOwnership:
  type Step[P, X] = FetchRuntime.Step[RoundTrips, P, X]

  /** `requestReplyOwnership` (`Client/Replies.hs:205-232` at ee9649b0). */
  def of[P](
      runtime: FetchRuntime[RoundTrips, P],
      key: AttemptKey[P],
      request: FetchRequest
  ): ReplyOwnership[P] =
    type Of[X] = Step[P, X]
    val work = RuntimeState.workOf(request)
    ReplyOwnership(
      claimUseful = runtime.claimUseful[Of](key),
      claimBody = runtime
        .claimUseful[Of](key)
        .flatMap(useful =>
          if useful then runtime.transferBodyClaim[Of](key) else none[LocalToken].pure[Of]
        ),
      accepted = runtime.acceptReply[Of](key, work),
      settled = runtime.settleReceipt[Of](key, work),
      abandonUnsubmitted = runtime.clearUnsubmitted[Of](key, work),
      abandonAccepted = runtime.settleReceipt[Of](key, work)
    )
