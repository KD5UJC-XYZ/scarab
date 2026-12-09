// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network.egress

import scala.concurrent.duration.*

/** Time a bucket will next be full; its debt can exceed a refill. Haskell's DiffTime and Time have
  * picosecond precision (ouroboros-network 7732e7ec, Egress/Bucket.hs:504-590).
  */
object EgressBucket:
  private val PicosPerSecond = 1000000000000L
  def picos(t: FiniteDuration): BigInt = BigInt(t.toNanos) * 1000

  private def accrual(bytes: Double, rate: Double): BigInt =
    val seconds = bytes / rate
    BigInt(
      new java.math.BigDecimal(seconds)
        .movePointRight(12)
        .setScale(0, java.math.RoundingMode.FLOOR)
        .toBigInteger
    )

  enum Grant:
    case Ready(full: BigInt)
    case NotReady(at: BigInt)

  final case class State(rate: Double, capacity: Int, full: BigInt):
    def tokenLevel(now: BigInt): Double =
      val elapsed = (full - now).max(0)
      // realToFrac converts the duration before multiplying by the rate. Once the picosecond
      // count exceeds Double's integer precision, round the scaled value only once.
      val seconds =
        if elapsed.bitLength <= 53 then elapsed.toDouble / PicosPerSecond
        else new java.math.BigDecimal(elapsed.bigInteger, 12).doubleValue()
      capacity.toDouble - rate * seconds

    def grantAt(now: BigInt, bytes: Int): Grant =
      if rate <= 0 then Grant.Ready(now)
      else
        val ready = now.max(full - accrual((capacity - bytes.min(capacity)).toDouble, rate))
        if ready <= now then Grant.Ready(full.max(ready) + accrual(bytes.toDouble, rate))
        else Grant.NotReady(ready)

    def charged(now: BigInt, bytes: Int): State =
      copy(full = if rate <= 0 then now else full.max(now) + accrual(bytes.toDouble, rate))

    def atRate(now: BigInt, next: Double): State =
      val changed =
        if rate <= 0 || next <= 0 then now else now + accrual(capacity - tokenLevel(now), next)
      copy(rate = next, full = changed)

  /** Wait until the token instant rounded upwards to at least one whole microsecond. */
  def waitFor(now: BigInt, ready: BigInt): FiniteDuration =
    val micros = ((ready - now + 999999) / 1000000).max(1)
    micros.min(BigInt(Long.MaxValue / 1000L)).toLong.micros

  final case class Rotation(seed: Long, period: FiniteDuration, turnsFrom: Int)

  /** First Word64 of splitmix's mkSMGen (System.Random.SplitMix, including the gamma correction).
    */
  private def firstWord(seed: Long): Long =
    def murmur(z: Long): Long =
      val a = (z ^ (z >>> 33)) * 0xff51afd7ed558ccdL
      val b = (a ^ (a >>> 33)) * 0xc4ceb9fe1a85ec53L
      b ^ (b >>> 33)
    val g = seed + 0x9e3779b97f4a7c15L
    val a = (g ^ (g >>> 30)) * 0xbf58476d1ce4e5b9L
    val b = (a ^ (a >>> 27)) * 0x94d049bb133111ebL
    val candidate = (b ^ (b >>> 31)) | 1L
    val gamma =
      if java.lang.Long.bitCount(candidate ^ (candidate >>> 1)) < 24 then
        candidate ^ 0xaaaaaaaaaaaaaaaaL
      else candidate
    murmur(murmur(seed) + gamma)

  def queueRank(rotation: Option[Rotation], bearer: Long, tier: Int, now: FiniteDuration): Long =
    val place = rotation.fold(0L) { r =>
      if tier == 0 || tier >= r.turnsFrom || r.period <= Duration.Zero then 0L
      else
        val period = now.toNanos / r.period.toNanos
        firstWord(firstWord(r.seed ^ period) ^ bearer) & 0xffffffL
    }
    (tier.toLong << 24) | place
