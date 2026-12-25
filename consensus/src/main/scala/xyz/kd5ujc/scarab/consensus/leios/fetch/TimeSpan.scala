// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.Order
import scala.concurrent.duration.{FiniteDuration, NANOSECONDS}

/** A length of time, in picoseconds without bound and perhaps negative: the `DiffTime` the fetch
  * policy counts in (`Data.Time.Clock`, time-1.14), a `Fixed E12`. A product or a quotient that is
  * not whole is floored to the picosecond there (`Fixed`'s `*` and `fromRational`), and here.
  */
opaque type TimeSpan = BigInt

object TimeSpan:
  private val PicosPerNano = BigInt(1000)
  private[fetch] val PicosPerSecond = BigInt(1000000000000L)

  val zero: TimeSpan = BigInt(0)
  def picoseconds(n: BigInt): TimeSpan = n
  def of(duration: FiniteDuration): TimeSpan = BigInt(duration.toNanos) * PicosPerNano

  extension (a: TimeSpan)
    def toPicoseconds: BigInt = a

    /** The least whole number of nanoseconds that is not shorter: a timer set for it does not wake
      * before this much time has passed. A span past what a `FiniteDuration` holds is its greatest.
      */
    def toFiniteDurationCeiling: FiniteDuration =
      val nanos = (a + PicosPerNano - 1) / PicosPerNano
      FiniteDuration(nanos.max(0).min(Long.MaxValue).toLong, NANOSECONDS)

    private[fetch] def times(n: Int): TimeSpan = a * n

    /** One and a half times a span that is not negative (`1.5 * d`), floored. */
    private[fetch] def andHalf: TimeSpan = a * 3 / 2
  given Order[TimeSpan] = Order.fromOrdering(using Ordering.BigInt)
  given CanEqual[TimeSpan, TimeSpan] = CanEqual.derived
