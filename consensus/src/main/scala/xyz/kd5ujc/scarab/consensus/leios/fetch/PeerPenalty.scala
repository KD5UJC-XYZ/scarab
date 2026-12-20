// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.Order
import cats.syntax.all.*
import xyz.kd5ujc.scarab.ledger.rules.MuslMath

/** How much a peer has stalled of late, by which peers are ranked: finite and not negative, a local
  * measure that is never sent (`Score`, ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/PeerPenalty.hs:21-24`). ARI-1: the reference's own `Double`.
  */
@SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.FloatingPointInLedger"))
opaque type Score = Double

@SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.FloatingPointInLedger"))
object Score:
  /** `zeroScore` (`PeerPenalty.hs:42-43` at ee9649b0). */
  val zero: Score = 0.0

  /** The greatest a charge saves, a `Word32`'s (`PeerPenalty.hs:61-65` at ee9649b0). */
  private[fetch] val greatest: Score = 4294967295.0
  private val HalfLifeSeconds = 600.0

  extension (score: Score)
    /** `scoreValue` (`PeerPenalty.hs:49-50` at ee9649b0). */
    def toDouble: Double = score

    /** What is left of the score after a time that is not negative, halved every ten minutes; half
      * a stall or less is forgiven (`PeerPenalty.hs:57-59` at ee9649b0). `realToFrac` of a
      * `DiffTime` is the nearest `Double` to its seconds, as `doubleValue` is, and `2 **` is the C
      * library's `pow`, here as musl computes it.
      */
    private[fetch] def aged(elapsed: TimeSpan): Score =
      val seconds = new java.math.BigDecimal(elapsed.toPicoseconds.bigInteger, 12).doubleValue
      val left = score * MuslMath.pow(2.0, -seconds / HalfLifeSeconds)
      if left <= 0.5 then zero else left

    /** One stall more, at most [[greatest]] (`PeerPenalty.hs:65` at ee9649b0). */
    private[fetch] def charged: Score = math.min(greatest, score + 1.0)

  given Order[Score] = Order.fromOrdering(using Ordering.Double.TotalOrdering)
  given CanEqual[Score, Score] = CanEqual.derived

/** The evidence of stalls kept for one registration of a peer: the score and the time of the last
  * one, with no history and no timer (`Penalty`, `PeerPenalty.hs:26-28` at ee9649b0).
  */
enum PeerPenalty derives CanEqual:
  /** No stall (`emptyPenalty`). */
  case Clear

  /** The score saved at the last stall, and the time it ages from. */
  case Charged private[fetch] (saved: Score, at: MonotonicTime)

  /** The score at `now`, which changes nothing: a `now` before the last charge is taken as its time
    * (`effectiveScore`, `PeerPenalty.hs:52-59` at ee9649b0).
    */
  def effectiveScore(now: MonotonicTime): Score = this match
    case Clear              => Score.zero
    case Charged(saved, at) => saved.aged(now.max(at) - at)

  /** One stall more at `now`, added to what is left of the score; the time it ages from does not go
    * back (`chargePenalty`, `PeerPenalty.hs:61-67` at ee9649b0).
    */
  def charge(now: MonotonicTime): PeerPenalty =
    val from = this match
      case Clear          => now
      case Charged(_, at) => now.max(at)
    Charged(effectiveScore(now).charged, from)

  /** What is saved, for a trace (`penaltySnapshot`, `PeerPenalty.hs:69-71` at ee9649b0). */
  def snapshot: PenaltySnapshot = this match
    case Clear              => PenaltySnapshot(Score.zero, None)
    case Charged(saved, at) => PenaltySnapshot(saved, Some(at))

/** The score as the last charge left it, not aged since, and the time of that charge (`Snapshot`,
  * `PeerPenalty.hs:30-37` at ee9649b0).
  */
final case class PenaltySnapshot(savedScore: Score, savedAt: Option[MonotonicTime]) derives CanEqual
