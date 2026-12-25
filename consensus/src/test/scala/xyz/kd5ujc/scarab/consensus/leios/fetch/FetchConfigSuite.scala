// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, IsBigLedgerPeer}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}

/** The configuration cases of `Test/Consensus/Leios/LeiosFetch/RequestState.hs`
  * (ouroboros-consensus ee9649b0), each bound of `validateLeiosFetchStaticEnv` from both sides, and
  * its arithmetic.
  */
class FetchConfigSuite extends ScalaCheckSuite:
  import FetchConfigSuite.*
  import InvalidFetchSettings.*

  private val ingress = FetchConfig.MaxIngressBytes
  private def word64(n: BigInt): Word64 =
    Word64.from(n).fold(e => fail(e.toString), identity)

  private def refused(settings: FetchSettings, at: Word64 = ingress): Option[InvalidFetchSettings] =
    FetchConfig.from(at, settings).left.toOption

  test("valid defaults and fatal-guard validation") {
    assertEquals(FetchConfig.from(ingress, candidate), Right(FetchConfig.default))
    assertEquals(refused(candidate.copy(serviceRate = word32(0))), Some(ServiceRateTooLow))
    assertEquals(refused(candidate.copy(serviceRate = word32(80000))), Some(ServiceRateTooLow))
    assertEquals(refused(candidate.copy(peerCredit = bytes(16000))), Some(CreditTooSmall))
  }

  // The reservation that ends the reference's case is in RequestLedgerSuite.
  test("legal indivisible transaction and conservative framing") {
    assert(FetchConfig.from(ingress, small).isRight)
    assertEquals(refused(small.copy(peerCredit = bytes(32767))), Some(CreditTooSmall))
    assertEquals(refused(small, word64(1000000)), Some(IngressLimitExceeded))
  }

  test("every bound is refused one past it and admitted at it") {
    def admitted(settings: FetchSettings): Unit =
      assertEquals(refused(settings), None)
    assertEquals(refused(candidate.copy(jobTarget = bytes(0))), Some(JobTargetOutOfRange))
    admitted(candidate.copy(jobTarget = bytes(1)))
    val wide = candidate.copy(peerCredit = bytes(500001), bigLedgerPeerCredit = bytes(500001))
    admitted(wide.copy(jobTarget = bytes(500000)))
    assertEquals(refused(wide.copy(jobTarget = bytes(500001))), Some(JobTargetOutOfRange))
    assertEquals(refused(candidate.copy(jobTarget = bytes(262145))), Some(CreditTooSmall))
    admitted(candidate.copy(jobTarget = bytes(262144)))
    assertEquals(refused(candidate.copy(bigLedgerPeerCredit = bytes(32767))), Some(CreditTooSmall))
    assertEquals(refused(candidate.copy(bodies = word32(0))), Some(BodyCountOutOfRange))
    assertEquals(refused(candidate.copy(bodies = word32(32768))), Some(BodyCountOutOfRange))
    assertEquals(
      refused(candidate.copy(bodies = word32(32767)), word64(BigInt(1) << 40)),
      None
    )
    assertEquals(refused(candidate.copy(jobTransactions = 0)), Some(JobTransactionsOutOfRange))
    assertEquals(refused(candidate.copy(jobTransactions = -1)), Some(JobTransactionsOutOfRange))
    admitted(candidate.copy(jobTransactions = 1))
    assertEquals(refused(candidate.copy(jobTransactions = 20001)), Some(JobTransactionsOutOfRange))
  }

  // 8 * 600000 / rate + 0.5 < 60: 80672.27 bits a second.
  test("the service allowance is compared exactly") {
    assertEquals(refused(candidate.copy(serviceRate = word32(80672))), Some(ServiceRateTooLow))
    assertEquals(refused(candidate.copy(serviceRate = word32(80673))), None)
    assertEquals(refused(candidate.copy(serviceRate = Word32.wrap(-1L))), None)
  }

  test("the first bound that fails is the one reported") {
    val none = FetchSettings(bytes(0), bytes(0), bytes(0), word32(0), word32(0), 0)
    val steps = Vector[FetchSettings => FetchSettings](
      identity,
      _.copy(jobTarget = bytes(1)),
      _.copy(peerCredit = bytes(32768), bigLedgerPeerCredit = bytes(32768)),
      _.copy(bodies = word32(1)),
      _.copy(jobTransactions = 1),
      _.copy(serviceRate = word32(300000))
    )
    val reported =
      steps.scanLeft(none)((settings, step) => step(settings)).drop(1).map(refused(_, word64(0)))
    assertEquals(
      reported,
      Vector(
        JobTargetOutOfRange,
        CreditTooSmall,
        BodyCountOutOfRange,
        JobTransactionsOutOfRange,
        ServiceRateTooLow,
        IngressLimitExceeded
      )
        .map(Some(_))
    )
  }

  test("the refusals' texts are the reference's") {
    assertEquals(
      InvalidFetchSettings.values.toVector.map(_.message),
      Vector(
        "LeiosFetch job target must be in 1..500000 bytes",
        "LeiosFetch peer credit must hold the job target and a 32768-byte transaction",
        "LeiosFetch body count must be in 1..32767",
        "LeiosFetch job transaction count must be in 1..20000",
        "LeiosFetch service allowance must fit within the 60-second driver guard",
        "LeiosFetch outstanding replies exceed the mux ingress limit"
      )
    )
  }

  // 4 * 600010 + 262144 + 150 * (12 * 20000 + 32)
  test("the replies outstanding fit the ingress limit to the byte") {
    val outstanding = BigInt(38666984)
    assertEquals(refused(candidate, word64(outstanding)), None)
    assertEquals(refused(candidate, word64(outstanding - 1)), Some(IngressLimitExceeded))
  }

  // The settings are `Word32`s, and their products and sum do not fit one: the reference widens
  // them to `Word64` first, so nothing wraps.
  test("the largest settings do not wrap below the ingress limit") {
    val greatest = candidate.copy(
      peerCredit = bytes(Word32.Max.toLong),
      bigLedgerPeerCredit = bytes(Word32.Max.toLong),
      bodies = word32(32767)
    )
    val outstanding = BigInt(32767) * 600010 + Word32.Max + BigInt(150) * (12 * 20000 + 32)
    assertEquals(refused(greatest), Some(IngressLimitExceeded))
    assertEquals(refused(greatest, word64(outstanding - 1)), Some(IngressLimitExceeded))
    assertEquals(refused(greatest, word64(outstanding)), None)
    assertEquals(refused(greatest, Word64.fromUnsigned(-1L)), None)
  }

  test("a big-ledger peer and an ordinary one each have their own credit") {
    val config = checked(candidate.copy(peerCredit = bytes(65536)))
    assertEquals(config.creditOf(IsBigLedgerPeer.NotBigLedgerPeer).toLong, 65536L)
    assertEquals(config.creditOf(IsBigLedgerPeer.BigLedgerPeer).toLong, 262144L)
  }

  property("settings are admitted exactly where the reference's inequalities hold") {
    val settings = for
      peer <- near(32768L, 262144L, 500000L, Word32.Max.toLong)
      big <- near(32768L, 262144L, 500000L, Word32.Max.toLong)
      target <- near(0L, 20000L, 32768L, 500000L)
      bodies <- near(0L, 4L, 32767L)
      rate <- near(0L, 80672L, 300000L, Word32.Max.toLong)
      transactions <- near(0L, 20000L)
    yield FetchSettings(
      bytes(peer),
      bytes(big),
      bytes(target),
      word32(bodies),
      word32(rate),
      transactions.toInt
    )
    val limits = near(0L, 1000000L, 38666984L, 60000000L, 1L << 40).map(n => word64(BigInt(n)))
    Prop.forAll(settings, limits)((s, limit) =>
      assertEquals(FetchConfig.from(limit, s).isRight, model(limit, s))
    )
  }

object FetchConfigSuite:
  def bytes(n: Long): BytesSize = BytesSize.wrap(n)
  def word32(n: Long): Word32 = Word32.wrap(n)

  /** `candidateEnv`. */
  val candidate: FetchSettings = FetchSettings.default.copy(peerCredit = bytes(262144))

  /** `small` of the reference's second case. */
  val small: FetchSettings = candidate.copy(jobTarget = bytes(1000), peerCredit = bytes(32768))

  def checked(settings: FetchSettings): FetchConfig =
    FetchConfig
      .from(FetchConfig.MaxIngressBytes, settings)
      .fold(e => munit.Assertions.fail(e.message), identity)

  /** A value at most two from one of `points`, in a `Word32`. */
  private def near(points: Long*): Gen[Long] =
    for
      point <- Gen.oneOf(points)
      by <- Gen.choose(-2L, 2L)
    yield (point + by).max(0L).min(point.max(Word32.Max.toLong))

  /** The reference's conditions, over rationals and unbounded integers. */
  private def model(ingress: Word64, s: FetchSettings): Boolean =
    val target = BigInt(s.jobTarget.toLong)
    val credits = List(s.peerCredit, s.bigLedgerPeerCredit).map(c => BigInt(c.toLong))
    val (bodies, rate) = (BigInt(s.bodies.toLong), BigInt(s.serviceRate.toLong))
    val transactions = BigInt(s.jobTransactions)
    target >= 1 && target <= 500000 && credits.forall(c => c >= 32768 && c >= target) &&
    bodies >= 1 && bodies <= 32767 && transactions >= 1 && transactions <= 20000 &&
    rate > 0 && BigInt(2) * 8 * 600000 + rate < BigInt(2) * 60 * rate &&
    bodies * 600010 + credits.max + BigInt(150) * (transactions * 12 + 32) <= ingress.toBigInt
