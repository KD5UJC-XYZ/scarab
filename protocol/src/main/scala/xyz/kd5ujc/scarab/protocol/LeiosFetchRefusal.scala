// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.protocol

import xyz.kd5ujc.scarab.codec.DomainError

/** Why the LeiosFetch server ends the connection instead of answering a request
  * (`leiosFetchHandler`, `msgLeiosBlockRequest` and `msgLeiosBlockTxsRequest`, `LeiosDemoLogic.hs`
  * 246-307 of ouroboros-consensus 2416493b, which throw these and so end the mini-protocol, and
  * with it the connection; the first two are `ExnLeiosInvalidRequest`, `:1950-1958`). A body is
  * served as the store holds it, never decoded (`serveEb`, ouroboros-consensus e22007791
  * `Network/NodeToNode/LeiosFetch.hs:112-126`), so a held body is never refused.
  */
enum LeiosFetchRefusal:
  /** `ExnLeiosUnknownBlockRequested`: the store holds no body of the point's endorser block. */
  case UnknownBlockRequested(point: EbPoint)

  /** `ExnLeiosUnknownTxsRequested`: an offset the request names is not in the body, or its
    * transaction is not written yet.
    */
  case UnknownTxsRequested(point: EbPoint, offsets: Vector[Int])

  /** The transactions the request names pass `bound` bytes, the most the reference's client asks
    * for in one request (`maxLeiosTxsRequestBytesSize`, ouroboros-consensus ee9649b0
    * `MiniProtocol/LeiosFetch/Type.hs:214-221`). Scarab's own: the reference's server answers any
    * request whole (approved deviation, decisions register, 2026-12-25, #1968).
    */
  case TxsRequestTooLarge(point: EbPoint, bound: Long)

  /** The store failed (the reference's `LeiosDbException`, traced as `TraceLeiosPeerDbException`).
    */
  case Store(cause: DomainError)

  def message: String = this match
    case UnknownBlockRequested(p) => s"the endorser block ${LeiosFetchRefusal.text(p)} is not held"
    case UnknownTxsRequested(p, offsets) =>
      s"the endorser block ${LeiosFetchRefusal.text(p)} has no transaction at ${offsets.mkString(", ")}"
    case TxsRequestTooLarge(p, bound) =>
      s"the transactions asked of the endorser block ${LeiosFetchRefusal.text(p)} pass $bound bytes"
    case Store(cause) => s"the endorser-block store failed: $cause"

object LeiosFetchRefusal:
  private def text(p: EbPoint): String = s"${p.hash.bytes.hex} at slot ${p.slot.toBigInt}"
