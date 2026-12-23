// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.leios.OfferedHalves

/** When a peer first offered each half of an endorser block, which is never when the block was
  * announced (`OfferTimes`, ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/Kernel.hs:831-836`).
  */
final case class OfferTimes(body: Option[MonotonicTime], closure: Option[MonotonicTime])
    derives CanEqual:
  /** `noteOfferTime` (`Kernel.hs:838-848` at ee9649b0): each half offered keeps its earliest time,
    * so that a repeated offer renews nothing.
    */
  def noted(now: MonotonicTime, offered: OfferedHalves): OfferTimes =
    def earliest(known: Option[MonotonicTime]): Option[MonotonicTime] =
      Some(known.fold(now)(_.min(now)))
    OfferTimes(
      if offered.offersBody then earliest(body) else body,
      if offered.offersClosure then earliest(closure) else closure
    )

object OfferTimes:
  val none: OfferTimes = OfferTimes(None, None)
