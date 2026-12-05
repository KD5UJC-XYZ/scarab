// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{LedgerFailure, PredicateFailure}
import xyz.kd5ujc.scarab.node.mempool.{LocalSubmission, Rejection}
import xyz.kd5ujc.scarab.protocol.Era

/** The flat rules' refusal in the encoding of the ledger's era `era`, for the eras before Conway:
  * the era's own ([[PreConwayFailureCbor]]), none where the era has no encoding of a failure, and
  * none in Conway and after, whose refusals are their era rules' in their era's types
  * ([[ConwayFailureCbor]], #85). The suites that hold the flat rules' answers to the reference's
  * write them so.
  */
object FlatRefusal:
  def applyTxError(
      era: Era,
      failures: Vector[PredicateFailure]
  ): Either[RefusalPresentationError, Option[Bytes]] =
    PreConwayFailureCbor.applyTxError(era, failures)

  /** The reason item of `rejection` under the ledger's era `era` as local submission wrote a refusal
    * by the flat rules before the pool ran the era rules before Conway: the flat failures in the
    * era's encoding ([[applyTxError]]), none where the era has no encoding of one; any other
    * rejection as local submission writes it. The suites that hold the flat rules' answers to the
    * reference's write them so, while the flat rules remain (#85).
    */
  def reasonItem(
      rejection: Rejection,
      era: Option[Era]
  ): Either[LocalSubmission.NoReply, Bytes] =
    (rejection, era) match
      case (Rejection.Ledger(LedgerFailure.Rejected(_, failures)), Some(e)) =>
        applyTxError(e, failures.toChain.toVector) match
          case Left(error)        => Left(error)
          case Right(Some(bytes)) => Right(bytes)
          case Right(None) => Left(LocalSubmission.NoEncoding(era, failures.toChain.toVector))
      case _ => LocalSubmission.reasonItem(rejection, era)
