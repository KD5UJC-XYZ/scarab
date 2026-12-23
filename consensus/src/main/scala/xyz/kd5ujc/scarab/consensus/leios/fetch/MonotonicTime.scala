// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.Order
import scala.concurrent.duration.FiniteDuration

/** An instant of the monotonic clock, in picoseconds from an origin that means nothing (`Time` of
  * si-timers, a `DiffTime`). A wall-clock time is not one.
  */
opaque type MonotonicTime = BigInt

object MonotonicTime:
  /** The instant `Clock[F].monotonic` reads. */
  def of(reading: FiniteDuration): MonotonicTime = TimeSpan.of(reading).toPicoseconds

  extension (a: MonotonicTime)
    /** `addTime`. */
    def +(span: TimeSpan): MonotonicTime = a + span.toPicoseconds

    /** `diffTime`: negative where `a` is the earlier. */
    def -(earlier: MonotonicTime): TimeSpan = TimeSpan.picoseconds(a - earlier)

    /** Since the clock's origin, for a reader of one run's instants. */
    def toPicoseconds: BigInt = a
  given Order[MonotonicTime] = Order.fromOrdering(using Ordering.BigInt)
  given CanEqual[MonotonicTime, MonotonicTime] = CanEqual.derived
