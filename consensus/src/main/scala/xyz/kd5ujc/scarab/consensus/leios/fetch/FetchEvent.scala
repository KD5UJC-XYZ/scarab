// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.Monoid
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, InsertBodySummary}
import xyz.kd5ujc.scarab.protocol.EbPoint

/** The bytes of one LeiosFetch answer by what the node already had of them; together the answer's
  * whole size (`FetchArrivalBytes`, ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/Trace.hs:105-137`).
  *
  * @param invalid
  *   all of an invalid answer
  * @param evicted
  *   what the node no longer tracked: the point was pruned, or the transaction cache let it go
  * @param good
  *   what the node needed
  * @param extra
  *   what the node had already
  */
final case class ArrivalBytes(
    invalid: BytesSize,
    evicted: BytesSize,
    good: BytesSize,
    extra: BytesSize
) derives CanEqual

object ArrivalBytes:
  private val none: ArrivalBytes =
    ArrivalBytes(BytesSize.zero, BytesSize.zero, BytesSize.zero, BytesSize.zero)

  def invalid(size: BytesSize): ArrivalBytes = none.copy(invalid = size)
  def evicted(size: BytesSize): ArrivalBytes = none.copy(evicted = size)
  def good(size: BytesSize): ArrivalBytes = none.copy(good = size)
  def extra(size: BytesSize): ArrivalBytes = none.copy(extra = size)

  given Monoid[ArrivalBytes] = Monoid.instance(
    none,
    (a, b) =>
      ArrivalBytes(
        a.invalid + b.invalid,
        a.evicted + b.evicted,
        a.good + b.good,
        a.extra + b.extra
      )
  )

/** How many of an endorser block's transactions the node takes from each source, as it writes the
  * body; together all the body lists (`LeiosBlockTxSources`, `Trace.hs:75-90` at ee9649b0).
  *
  * @param localFills
  *   copied from other points of the store, unless one no longer holds it as the write runs
  * @param mempool
  *   given by the node's mempool
  * @param remaining
  *   neither, so asked of peers unless the point holds them already
  */
final case class BlockTxSources(localFills: Int, mempool: Int, remaining: Int) derives CanEqual

/** What the node's LeiosFetch clients do, each event named after the reference's
  * (`TraceLeiosFetchClientEvent`, `Trace.hs:43-73` at ee9649b0). `P` is the peer that sent what
  * arrived. The policy's own events (`TraceLeiosFetchClientPolicy`) are not among them (#1809).
  */
enum FetchEvent[+P] derives CanEqual:
  /** A body arrived. One the node writes is told of once the write settles, and was needed only if
    * no other answer's write settled first.
    */
  case BlockArrived(peer: P, point: EbPoint, bytes: ArrivalBytes)

  /** Where the node takes an endorser block's transactions from, and what the transaction cache
    * held of them, if it took the body in.
    */
  case TxSources(point: EbPoint, sources: BlockTxSources, cached: Option[InsertBodySummary])

  /** Transactions arrived, by what the cache held before the writer was asked to take them. */
  case TxsArrived(peer: P, point: EbPoint, bytes: ArrivalBytes)

  /** The store holds the body, which arrived this long after its slot began, if that is known. */
  case BlockAcquired(point: EbPoint, age: Option[FiniteDuration])

  /** The store holds every transaction; the answer that completed them came this long after the
    * slot began, if that is known.
    */
  case BlockTxsAcquired(point: EbPoint, age: Option[FiniteDuration])
  case ClosureCompleted(point: EbPoint, summary: ClosureSummary)
