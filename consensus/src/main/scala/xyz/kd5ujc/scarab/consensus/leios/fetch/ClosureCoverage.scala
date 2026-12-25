// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.consensus.leios.BytesSize
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** Who supplied the last of a closure (`closureCompletedByForge`, ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/Coverage.hs:33`).
  */
enum ClosureCompletion derives CanEqual:
  case Fetched, Forged

/** Where the bytes of a complete closure came from, each transaction counted once
  * (`ClosureSummary`, `Coverage.hs:21-35` at ee9649b0).
  *
  * @param local
  *   what the node held, in its store or its mempool, or its own forge supplied
  * @param network
  *   what replies brought that was checked, needed and confirmed to be stored
  * @param networkTransactions
  *   a `Word32` in the reference, the size of a set that holds fewer than 2^31^ offsets
  * @param missingAtBody
  *   what was missing once the body was held, unknown if the block began at the node's own forge
  */
final case class ClosureSummary(
    total: Word64,
    local: Word64,
    network: Word64,
    networkTransactions: Int,
    missingAtBody: Option[Word64],
    completion: ClosureCompletion
) derives CanEqual

/** What of one endorser block's transactions the network has supplied so far (`Coverage`,
  * `Coverage.hs:37-42` at ee9649b0). It counts distinct transactions, not what crossed the wire.
  * [[ClosureCoverage.begin]] and [[ClosureCoverage.beginForged]] are the only ways to one, so the
  * network never supplied more than the whole.
  */
enum ClosureCoverage derives CanEqual:
  /** The closure is not complete: its size, what was missing once the body was held, the offsets
    * the network supplied and their bytes.
    */
  case Receiving private[fetch] (
      total: Word64,
      missingAtBody: Option[Word64],
      held: SortedSet[Int],
      network: Word64
  )
  case Complete private[fetch] (summary: ClosureSummary)

  /** The coverage with the transactions a reply brought, by offset, that were asked for and are
    * confirmed to be stored. One confirmed before adds nothing, and nor does any once the closure
    * is complete. None if they exceed the closure (`confirmNetwork`, `Coverage.hs:53-62` at
    * ee9649b0): the sum is a `Word64` there and wraps, which takes a closure of 2^63^ bytes or
    * more.
    */
  def confirm(stored: SortedMap[Int, BytesSize]): Option[ClosureCoverage] = this match
    case Complete(_) => Some(this)
    case Receiving(total, missing, held, network) =>
      val fresh = stored.filterNot((offset, _) => held.contains(offset))
      val bytes = ClosureCoverage.wrapped(
        fresh.valuesIterator.foldLeft(network.toBigInt)((sum, size) => sum + size.toLong)
      )
      Option.when(bytes.toBigInt <= total.toBigInt)(
        Receiving(total, missing, held ++ fresh.keySet, bytes)
      )

  /** The summary of a closure that is now complete, and the coverage that gives it no second time
    * (`finishCoverage`, `Coverage.hs:64-71` at ee9649b0). That it is complete is the caller's to
    * know.
    */
  def finish(completion: ClosureCompletion): Option[(ClosureSummary, ClosureCoverage)] =
    this match
      case Complete(_) => None
      case Receiving(total, missing, held, network) =>
        val summary = ClosureSummary(
          total,
          ClosureCoverage.difference(total, network),
          network,
          held.size,
          missing,
          completion
        )
        Some((summary, Complete(summary)))

object ClosureCoverage:
  /** A closure whose body is held, with what the node has of it already; none if that is more than
    * the whole (`beginCoverage`, `Coverage.hs:44-48` at ee9649b0).
    */
  def begin(total: Word64, held: Word64): Option[ClosureCoverage] =
    Option.when(held.toBigInt <= total.toBigInt)(
      Receiving(total, Some(difference(total, held)), SortedSet.empty, NoBytes)
    )

  /** A closure the node's own forge is writing (`beginForgedCoverage`, `Coverage.hs:50-51` at
    * ee9649b0).
    */
  def beginForged(total: Word64): ClosureCoverage =
    Receiving(total, None, SortedSet.empty, NoBytes)

  private val NoBytes: Word64 = Word64.fromUnsigned(0L)

  /** A number modulo 2^64^, as a `Word64`'s arithmetic leaves it. */
  private def wrapped(n: BigInt): Word64 = Word64.fromUnsigned(n.toLong)

  /** `a - b` on `Word64`s: both callers have `b` at most `a`, so it does not wrap. */
  private def difference(a: Word64, b: Word64): Word64 = wrapped(a.toBigInt - b.toBigInt)
