// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

/** Spans and instants written in seconds, as the reference's tests write them. */
object FetchTimes:
  def span(seconds: BigDecimal): TimeSpan =
    TimeSpan.picoseconds((seconds * BigDecimal(10).pow(12)).toBigInt)

  def at(seconds: BigDecimal): MonotonicTime = MonotonicTime.of(Origin) + span(seconds)

  private val Origin = scala.concurrent.duration.Duration.Zero
