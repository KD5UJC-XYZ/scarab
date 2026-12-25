// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.syntax.all.*
import scala.annotation.tailrec
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.consensus.leios.BytesSize

/** A round trip KeepAlive measured on this connection, and when (`RttObservation`,
  * ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/Timing.hs:33-38`).
  */
final case class RttObservation(roundTrip: TimeSpan, completedAt: MonotonicTime) derives CanEqual

/** Where a request's round-trip allowance came from (`RttSource`, `Timing.hs:40-42` at ee9649b0).
  */
enum RttSource derives CanEqual:
  /** The measurement with its headroom, capped or not. */
  case KeepAliveSample

  /** No measurement: the bounded fallback, as for the two below. */
  case MissingRtt

  /** One older than thirty seconds. */
  case StaleRtt

  /** One not positive, or from after now. */
  case InvalidRtt

/** An initial congestion window in bytes, a positive `Word32`: the reference's `initialRounds`
  * refuses zero (`Timing.hs:56-60` at ee9649b0), and here none is made.
  */
opaque type InitialWindow = Long

object InitialWindow:
  /** The window `snapshot` assumes (`Timing.hs:99` at ee9649b0). */
  val assumed: InitialWindow = 14600L

  def from(size: BytesSize): Option[InitialWindow] = Option.when(size.toLong > 0)(size.toLong)

  extension (window: InitialWindow)
    /** The round trips a connection starting at this window needs for `size` bytes: the smallest
      * positive K with window * (2^K - 1) >= size (`initialRounds`, `Timing.hs:56-64` at ee9649b0).
      * The sum passes a `Word32` (the reference widens to `Word64`) and stays below 2^34: at most
      * 32 rounds.
      */
    def roundsFor(size: BytesSize): Int =
      @tailrec
      def go(k: Int, delivered: Long): Int =
        if delivered >= size.toLong then k else go(k + 1, 2 * delivered + window)
      go(1, window)

/** What a request is timed by, fixed when it is admitted: no later measurement and no progress of
  * the reply changes it (`Snapshot`, `Timing.hs:66-78` at ee9649b0).
  *
  * @param roundTrip
  *   the round-trip allowance
  * @param transfer
  *   the requested bytes at the service rate
  * @param cold
  *   the start-up of a connection that was idle, at most half a second
  */
final case class TimingSnapshot(
    roundTrip: TimeSpan,
    transfer: TimeSpan,
    cold: TimeSpan,
    source: RttSource
) derives CanEqual

object TimingSnapshot:
  /** The cap of a round trip and of the start-up, and the round trip assumed without a sample. */
  private val HalfSecond: TimeSpan = TimeSpan.of(500.millis)
  private val SampleLifetime: TimeSpan = TimeSpan.of(30.seconds)

  /** The round-trip allowance: the measurement with half of it added, as samples are sparse, at
    * most half a second; half a second without a sample that can be used
    * (`conservativeRttWithSource`, `Timing.hs:44-54` at ee9649b0).
    */
  def roundTripAllowance(
      now: MonotonicTime,
      sample: Option[RttObservation]
  ): (TimeSpan, RttSource) =
    sample match
      case None => (HalfSecond, RttSource.MissingRtt)
      case Some(RttObservation(roundTrip, completedAt)) =>
        val age = now - completedAt
        if roundTrip <= TimeSpan.zero || age < TimeSpan.zero then (HalfSecond, RttSource.InvalidRtt)
        else if age > SampleLifetime then (HalfSecond, RttSource.StaleRtt)
        else (HalfSecond.min(roundTrip.andHalf), RttSource.KeepAliveSample)

  /** The timing of a request for `size` bytes admitted at `now` (`snapshot`, `Timing.hs:96-107` at
    * ee9649b0). The reference refuses a service rate of zero here too, which [[FetchConfig]] cannot
    * hold. The transfer is floored to the picosecond, as `fromRational` floors it.
    */
  def of(
      config: FetchConfig,
      now: MonotonicTime,
      sample: Option[RttObservation],
      size: BytesSize
  ): TimingSnapshot =
    val (roundTrip, source) = roundTripAllowance(now, sample)
    TimingSnapshot(
      roundTrip,
      TimeSpan.picoseconds(
        BigInt(size.toLong) * 8 * TimeSpan.PicosPerSecond / config.serviceRate.bitsPerSecond
      ),
      HalfSecond.min(roundTrip.times(InitialWindow.assumed.roundsFor(size))),
      source
    )

/** Whether a request went out behind others still awaiting their replies, so that the connection
  * was not idle (the `Bool` of `clockSent`, `Timing.hs:85-86` at ee9649b0).
  */
enum Pipelining derives CanEqual:
  case Continuous, Interrupted

/** When the send of a request returned (`clockSent`, `Timing.hs:85-86` at ee9649b0). */
final case class SendReturn(at: MonotonicTime, pipelining: Pipelining) derives CanEqual

/** What was known when a request became the oldest one unanswered, with nothing here keeping its
  * reply from being read (`clockHead`, `Timing.hs:87-88` at ee9649b0).
  *
  * @param predecessor
  *   when the last byte of the reply before it was read
  * @param ready
  *   when the handler of the reply before it was done
  */
final case class HeadActivation(predecessor: Option[MonotonicTime], ready: Option[MonotonicTime])
    derives CanEqual

/** Whether a request's expiry has been dealt with, which happens once (`clockFired`,
  * `Timing.hs:91-92` at ee9649b0).
  */
enum Expiry derives CanEqual:
  case Pending, Fired

/** One request's observations, in whatever order they arrive: the reply's last byte may be seen
  * before the send returns (`Clock`, `Timing.hs:80-94` at ee9649b0). It starts with none, and only
  * the methods add to it.
  */
final case class RequestClock private (
    snapshot: TimingSnapshot,
    sendReturn: Option[SendReturn],
    head: Option[HeadActivation],
    receipt: Option[MonotonicTime],
    expiry: Expiry
) derives CanEqual:

  /** `sent` (`Timing.hs:112-114` at ee9649b0). */
  def sent(at: MonotonicTime, pipelining: Pipelining): RequestClock =
    copy(sendReturn = Some(SendReturn(at, pipelining)))

  /** The request is the head of the queue; a second call changes nothing (`activate`,
    * `Timing.hs:116-124` at ee9649b0).
    */
  def activate(
      predecessor: Option[MonotonicTime],
      ready: Option[MonotonicTime]
  ): RequestClock =
    if head.isDefined then this else copy(head = Some(HeadActivation(predecessor, ready)))

  /** The last byte of the reply was read (`received`, `Timing.hs:126-127` at ee9649b0). */
  def received(at: MonotonicTime): RequestClock = copy(receipt = Some(at))

  /** When the request is overdue, once it was sent and is the head of the queue (`deadline`,
    * `Timing.hs:129-138` at ee9649b0): the round trip and the wait behind the reply before it run
    * together, and the service of the reply follows the later.
    */
  def deadline: Option[MonotonicTime] =
    (sendReturn, head).mapN { (sent, activation) =>
      val start = List(activation.predecessor, activation.ready).flatten
        .foldLeft(sent.at + snapshot.roundTrip)(_.max(_))
        .max(sent.at)
      val startup = sent.pipelining match
        case Pipelining.Continuous  => snapshot.roundTrip
        case Pipelining.Interrupted => snapshot.cold
      start + snapshot.transfer.max(startup)
    }

  /** The clock with its expiry dealt with, if the request is overdue at `now`, its reply has not
    * been read and this is the first time it is found so (`expire`, `Timing.hs:140-146` at
    * ee9649b0, which returns whether it fired and else the clock as it was).
    */
  def expire(now: MonotonicTime): Option[RequestClock] = expiry match
    case Expiry.Fired => None
    case Expiry.Pending =>
      Option.when(receipt.isEmpty && deadline.exists(now >= _))(copy(expiry = Expiry.Fired))

  /** Whether the reply was read after the deadline (`lateReply`, `Timing.hs:148-151` at ee9649b0).
    */
  def lateReply: Boolean = (deadline, receipt).mapN((limit, at) => at > limit).getOrElse(false)

object RequestClock:
  /** `newClock` (`Timing.hs:109-110` at ee9649b0). */
  def of(snapshot: TimingSnapshot): RequestClock =
    RequestClock(snapshot, None, None, None, Expiry.Pending)
