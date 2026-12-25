// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import xyz.kd5ujc.scarab.codec.DomainError
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, IsBigLedgerPeer}
import xyz.kd5ujc.scarab.protocol.LeiosFetch
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}

/** Transaction payload in bytes, as a peer's credit and what it holds of it are counted: a `Word64`
  * in the reference, into which each request's `Word32` is widened before it is added
  * (ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/RequestState.hs:51-53, 115, 125-130`).
  * What a peer holds never exceeds its credit, itself a `Word32`, so a sum here is below 2^33 and a
  * difference, taken only of a lease the sum holds, is not negative: a `Long` is exact.
  */
opaque type PayloadBytes = Long

object PayloadBytes:
  val zero: PayloadBytes = 0L
  def of(size: BytesSize): PayloadBytes = size.toLong

  extension (a: PayloadBytes)
    def toLong: Long = a
    private[fetch] def +(b: PayloadBytes): PayloadBytes = a + b
    private[fetch] def -(b: PayloadBytes): PayloadBytes = a - b
    private[fetch] def >(b: PayloadBytes): Boolean = a > b

  given CanEqual[PayloadBytes, PayloadBytes] = CanEqual.derived

/** The payload rate a peer is measured against, in bits a second (`minimumServiceRate`, `Config.hs`
  * 33-34 at ee9649b0). One is not zero, and the largest body takes less than the driver's 60
  * seconds at it with half a second to spare, so a division by it is defined.
  */
opaque type ServiceRate = Long

object ServiceRate:
  // 8 * body / rate + 0.5 < 60 as `Rational`s, which is 16 * body < 119 * rate.
  private val BodyBits16 = 16L * LeiosFetch.MaxEbBytes.toLong
  private[fetch] val Default: ServiceRate = 300000L

  /** The rate, unless it is zero or too low for the guard (`Config.hs:78-83` at ee9649b0). The
    * reference compares two `Rational` values; here both sides are whole numbers below 2^39.
    */
  private[fetch] def from(bitsPerSecond: Word32): Option[ServiceRate] =
    Option.when(bitsPerSecond.toLong > 0 && BodyBits16 < 119L * bitsPerSecond.toLong)(
      bitsPerSecond.toLong
    )

  extension (rate: ServiceRate) def bitsPerSecond: Long = rate
  given CanEqual[ServiceRate, ServiceRate] = CanEqual.derived

/** The settings of the LeiosFetch client as an operator gives them, not yet checked
  * (`LeiosFetchStaticEnv`, ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/Config.hs:19-38`).
  * [[FetchConfig.from]] is the only way from them to what the client runs with.
  *
  * @param peerCredit
  *   transaction payload queued or sent at an ordinary peer, all endorser blocks together
  * @param bigLedgerPeerCredit
  *   the same at a big-ledger peer; neither includes bodies
  * @param jobTarget
  *   the size a job is packed to; one transaction alone may exceed it
  * @param bodies
  *   body requests outstanding at a peer, counted apart from the transaction payload
  * @param serviceRate
  *   the payload rate a peer is measured against, in bits a second
  * @param jobTransactions
  *   the most transactions of a job, a bound of the codec rather than an option
  */
final case class FetchSettings(
    peerCredit: BytesSize,
    bigLedgerPeerCredit: BytesSize,
    jobTarget: BytesSize,
    bodies: Word32,
    serviceRate: Word32,
    jobTransactions: Int
) derives CanEqual

object FetchSettings:
  /** `defaultLeiosFetchStaticEnv` (`Config.hs:40-49` at ee9649b0). */
  val default: FetchSettings = FetchSettings(
    peerCredit = BytesSize.wrap(262144L),
    bigLedgerPeerCredit = BytesSize.wrap(262144L),
    jobTarget = BytesSize.wrap(20000L),
    bodies = Word32.wrap(4L),
    serviceRate = Word32.wrap(300000L),
    jobTransactions = 20000
  )

/** Why settings are refused, in the order the reference checks them (`validateLeiosFetchStaticEnv`,
  * `Config.hs:64-89` at ee9649b0).
  */
enum InvalidFetchSettings extends DomainError derives CanEqual:
  case JobTargetOutOfRange
  case CreditTooSmall
  case BodyCountOutOfRange
  case JobTransactionsOutOfRange
  case ServiceRateTooLow
  case IngressLimitExceeded

  /** The reference's text. */
  def message: String = this match
    case JobTargetOutOfRange => "LeiosFetch job target must be in 1..500000 bytes"
    case CreditTooSmall =>
      "LeiosFetch peer credit must hold the job target and a 32768-byte transaction"
    case BodyCountOutOfRange       => "LeiosFetch body count must be in 1..32767"
    case JobTransactionsOutOfRange => "LeiosFetch job transaction count must be in 1..20000"
    case ServiceRateTooLow =>
      "LeiosFetch service allowance must fit within the 60-second driver guard"
    case IngressLimitExceeded => "LeiosFetch outstanding replies exceed the mux ingress limit"

/** The one authority for the admission and the timing of ordinary requests: checked settings
  * (`LeiosFetchStaticEnv` as `validateLeiosFetchStaticEnv` returns it, ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/Config.hs:1-2, 22-38, 61-89`).
  *
  * @param bodies
  *   1 to 32767
  * @param jobTransactions
  *   1 to 20000
  */
final case class FetchConfig private (
    peerCredit: PayloadBytes,
    bigLedgerPeerCredit: PayloadBytes,
    jobTarget: BytesSize,
    bodies: Int,
    serviceRate: ServiceRate,
    jobTransactions: Int
) derives CanEqual:
  /** The transaction credit of a peer (`cap` of `reserve`, `RequestState.hs:125-126` at ee9649b0).
    */
  def creditOf(peer: IsBigLedgerPeer): PayloadBytes = peer match
    case IsBigLedgerPeer.BigLedgerPeer    => bigLedgerPeerCredit
    case IsBigLedgerPeer.NotBigLedgerPeer => peerCredit

object FetchConfig:
  /** `maxLeiosTxsRequestBytesSize` (`LeiosFetch/Type.hs:218-219` at d6856cd1). */
  val MaxLeiosTxsRequestBytesSize: BytesSize = BytesSize.wrap(500L * 1000L)

  /** Requests queued or sent at one peer, those for no bytes among them; the wire's pipeline has
    * the same bound (`maxOutstandingRequests`, `Config.hs:51-54` at ee9649b0).
    */
  val MaxOutstandingRequests: Int = 150

  /** What the mux admits unread (`maxIngressBytes`, `Config.hs:56-59` at ee9649b0). */
  val MaxIngressBytes: Word64 = Word64.fromUnsigned(60000000L)

  /** The CBOR around a body in its message (`leiosBlockMessageOverhead`, `LeiosFetch/Type.hs`
    * 236-239 at ee9649b0).
    */
  private val BodyOverhead = 10L

  /** A legal transaction, which any credit must hold. */
  private val LegalTransaction = 32768L

  /** The configuration of [[FetchSettings.default]]; a test holds the two together. */
  val default: FetchConfig = FetchConfig(
    peerCredit = PayloadBytes.of(FetchSettings.default.peerCredit),
    bigLedgerPeerCredit = PayloadBytes.of(FetchSettings.default.bigLedgerPeerCredit),
    jobTarget = FetchSettings.default.jobTarget,
    bodies = 4,
    serviceRate = ServiceRate.Default,
    jobTransactions = FetchSettings.default.jobTransactions
  )

  /** The settings, checked against what the mux admits unread (`validateLeiosFetchStaticEnv`,
    * `Config.hs:61-89` at ee9649b0). The reference computes the replies outstanding in `Word64`
    * after it bounded the counts; with those bounds each term is below 2^35, so a `Long` holds the
    * same sum.
    */
  def from(
      ingress: Word64,
      settings: FetchSettings
  ): Either[InvalidFetchSettings, FetchConfig] =
    val target = settings.jobTarget.toLong
    val credits = Vector(settings.peerCredit.toLong, settings.bigLedgerPeerCredit.toLong)
    val bodies = settings.bodies.toLong
    val transactions = settings.jobTransactions
    for
      _ <- Either.cond(
        target > 0 && target <= MaxLeiosTxsRequestBytesSize.toLong,
        (),
        InvalidFetchSettings.JobTargetOutOfRange
      )
      _ <- Either.cond(
        credits.forall(_ >= math.max(LegalTransaction, target)),
        (),
        InvalidFetchSettings.CreditTooSmall
      )
      _ <- Either.cond(bodies > 0 && bodies <= 32767, (), InvalidFetchSettings.BodyCountOutOfRange)
      _ <- Either.cond(
        transactions > 0 && transactions <= 20000,
        (),
        InvalidFetchSettings.JobTransactionsOutOfRange
      )
      rate <- ServiceRate.from(settings.serviceRate).toRight(InvalidFetchSettings.ServiceRateTooLow)
      bodyBytes = bodies * (LeiosFetch.MaxEbBytes.toLong + BodyOverhead)
      framing = MaxOutstandingRequests.toLong * (12L * transactions.toLong + 32L)
      _ <- Either.cond(
        BigInt(bodyBytes + credits.foldLeft(0L)(math.max) + framing) <= ingress.toBigInt,
        (),
        InvalidFetchSettings.IngressLimitExceeded
      )
    yield FetchConfig(
      PayloadBytes.of(settings.peerCredit),
      PayloadBytes.of(settings.bigLedgerPeerCredit),
      settings.jobTarget,
      bodies.toInt,
      rate,
      transactions
    )
