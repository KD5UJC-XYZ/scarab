// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.data.NonEmptyMap
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, EbBounds, LeiosJob}
import xyz.kd5ujc.scarab.protocol.EbPoint

/** A request with all that its reply is checked against, kept after another copy of it has won
  * (`LeiosFetchRequest`, ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/Request.hs:14-41`).
  */
enum FetchRequest derives CanEqual:
  /** An endorser block's body, the size the peer offered it at and the ledger's bounds on the
    * block. Only the point is sent.
    */
  case Body(point: EbPoint, offeredSize: BytesSize, bounds: EbBounds)

  /** Some of an endorser block's transactions: the jobs the request covers by id, each with its
    * commitment. Only the union of their offsets is sent. The reply to a job completed since is
    * still checked, without the job pool. The client asks for one job a request, which its runtime
    * checks when a request is queued, not this type: a reply is checked against all its jobs.
    */
  case Transactions(point: EbPoint, jobs: NonEmptyMap[Int, LeiosJob])

  def point: EbPoint
