// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network.egress

import scala.concurrent.duration.*

/** Credited demand separated by idle gaps (ouroboros-network 7732e7ec, Egress/Burst.hs). */
object EgressBurst:
  final case class TierGrants(bytes: Long, batches: Long)
  final case class Burst(
      start: FiniteDuration,
      end: FiniteDuration,
      capped: Boolean,
      bytes: Long,
      batches: Long,
      tiers: Map[Int, TierGrants],
      filler: Long,
      width: Int,
      peakQueued: Int,
      waitTokens: FiniteDuration,
      waitWritable: FiniteDuration
  )
  private final case class Open(value: Burst, bearers: Set[Long])

  def gapFor(rate: Double, capacity: Int): FiniteDuration =
    if rate <= 0 then 100.millis else 100.millis.max((capacity.toDouble / rate).seconds)

  final class Detector private[EgressBurst] (
      private val open: Option[Open],
      private val closed: Vector[Burst],
      val queued: Int,
      val dropped: Long
  ):
    private def close(capped: Boolean): Detector = open.fold(this) { current =>
      if closed.sizeIs >= 128 then new Detector(None, closed, queued, dropped + 1)
      else new Detector(None, closed :+ current.value.copy(capped = capped), queued, dropped)
    }

    def sweep(now: FiniteDuration, gap: FiniteDuration): Detector = open match
      case Some(o) if now - o.value.end > gap && queued == 0 => close(false)
      case Some(o) if now - o.value.start > 60.seconds       => close(true)
      case _                                                 => this

    def queueChanged(now: FiniteDuration, gap: FiniteDuration, count: Int): Detector =
      val d = sweep(now, gap)
      new Detector(
        d.open.map(o => o.copy(value = o.value.copy(peakQueued = o.value.peakQueued.max(count)))),
        d.closed,
        count,
        d.dropped
      )

    def grant(
        now: FiniteDuration,
        gap: FiniteDuration,
        tier: Int,
        bearer: Long,
        bytes: Int,
        waitTokens: FiniteDuration,
        waitWritable: FiniteDuration
    ): Detector =
      val d = sweep(now, gap)
      val updated =
        if tier >= 4 || bytes < 4096 then
          d.open.map(o => o.copy(value = o.value.copy(filler = o.value.filler + bytes)))
        else
          val o = d.open.getOrElse(
            Open(
              Burst(now, now, false, 0, 0, Map.empty, 0, 0, d.queued, Duration.Zero, Duration.Zero),
              Set.empty
            )
          )
          val value = o.value
          val peers = o.bearers + bearer
          val prior = value.tiers.getOrElse(tier, TierGrants(0, 0))
          Some(
            Open(
              value.copy(
                end = value.end.max(now),
                bytes = value.bytes + bytes,
                batches = value.batches + 1,
                tiers =
                  value.tiers.updated(tier, TierGrants(prior.bytes + bytes, prior.batches + 1)),
                width = peers.size,
                waitTokens = value.waitTokens.max(waitTokens),
                waitWritable = value.waitWritable + waitWritable
              ),
              peers
            )
          )
      new Detector(updated, d.closed, d.queued, d.dropped)

    def take(now: FiniteDuration, gap: FiniteDuration, drain: Boolean): (Vector[Burst], Detector) =
      val d = sweep(now, gap)
      val done = if drain then d.close(false) else d
      (done.closed, new Detector(done.open, Vector.empty, done.queued, done.dropped))

  val empty: Detector = new Detector(None, Vector.empty, 0, 0)
