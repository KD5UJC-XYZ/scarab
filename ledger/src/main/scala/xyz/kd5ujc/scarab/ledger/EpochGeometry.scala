// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.{Eq, Show}
import java.time.Instant
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.state.{NonZero, PositiveUnitInterval, Word64}

/** The Byron prefix of the era history: `epochs` Byron epochs of `epochSlots` slots, each slot
  * `slotLengthMillis` long, before the Shelley-based eras begin. A chain that starts in Shelley
  * (Preview) has none of those epochs; the lengths are the Byron genesis's all the same, for the
  * Byron header a peer may send. On a public network the number of Byron epochs is not configured:
  * the Byron ledger's update state decides it, so until the chain has entered Shelley the span is
  * `derived` (open-ended: every slot is a Byron slot) and `resolved` replaces it.
  */
final case class ByronSpan(
    epochs: BigInt,
    epochSlots: BigInt,
    slotLengthMillis: BigInt,
    derived: Boolean = false
):
  def slots: BigInt = epochs * epochSlots

object ByronSpan:
  /** No Byron epoch and no Byron genesis to take the lengths from; a node's setup has one. */
  val Absent: ByronSpan = ByronSpan(0, 1, 1)

  /** Placeholder epoch count of a span whose end is not yet known. */
  private val Open: BigInt = 1000000

  def derived(epochSlots: BigInt, slotLengthMillis: BigInt): ByronSpan =
    ByronSpan(Open, epochSlots, slotLengthMillis, derived = true)

/** The era history: slot/epoch arithmetic across the Byron prefix and the Shelley-based eras
  * (Shelley..Conway share one epoch length and slot length, only the protocol changes at their
  * boundaries). Slots and epochs are absolute from the system start: the first Shelley epoch is
  * `byron.epochs` and starts at slot `byron.epochs * byron.epochSlots`. Every value comes from the
  * genesis files and the node configuration; nothing here assumes a particular network.
  *
  * @param epochLength
  *   `sgEpochLength :: EpochSize`, a `Word64` (cardano-ledger f649f975,
  *   `eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:313`; cardano-base c1e1ed8d
  *   `cardano-slotting/src/Cardano/Slotting/Slot.hs:140-143`), positive by
  *   [[EpochGeometry.checked]].
  * @param securityParam
  *   `sgSecurityParam :: NonZero Word64` (cardano-ledger f649f975,
  *   `eras/shelley/impl/src/Cardano/Ledger/Shelley/Genesis.hs:312`).
  * @param activeSlotsCoeff
  *   `sgActiveSlotsCoeff :: PositiveUnitInterval` (same file, 311).
  */
final case class EpochGeometry(
    systemStart: Instant,
    slotLengthMillis: Long,
    epochLength: Word64,
    securityParam: NonZero[Word64],
    activeSlotsCoeff: PositiveUnitInterval,
    byron: ByronSpan = ByronSpan.Absent
):
  /** The epoch length as a number, for the callers' slot arithmetic. */
  def epochSize: BigInt = epochLength.toBigInt

  /** The same history once the chain is known to enter Shelley at `firstShelleyEpoch`. */
  def resolved(firstShelleyEpoch: BigInt): EpochGeometry =
    if byron.derived then copy(byron = byron.copy(epochs = firstShelleyEpoch, derived = false))
    else this

  /** First epoch (and absolute slot) of the Shelley-based eras. */
  def firstShelleyEpoch: BigInt = byron.epochs
  def firstShelleySlot: BigInt = byron.slots

  def isByronSlot(slot: BigInt): Boolean = slot < byron.slots

  def epochOf(slot: BigInt): BigInt =
    if slot < byron.slots then slot / byron.epochSlots
    else byron.epochs + (slot - byron.slots) / epochSize

  /** The first slot of `epoch`, exactly. The reference's is a `Word64`, which wraps past 2^64 to a
    * low slot, and its slot of no return is taken from that one (`Slot.hs:106-114`, cardano-ledger
    * f649f975); Scarab does not reproduce the wrap (#1233): an approved deviation, recorded in
    * https://github.com/KD5UJC-XYZ/scarab/issues/1233#issuecomment-8073253124.
    */
  def firstSlot(epoch: BigInt): BigInt =
    if epoch < byron.epochs then epoch * byron.epochSlots
    else byron.slots + (epoch - byron.epochs) * epochSize

  def epochSlots(epoch: BigInt): BigInt =
    if epoch < byron.epochs then byron.epochSlots else epochSize

  /** Milliseconds from the system start to the onset of `slot`. Exact for any slot number, so a
    * slot taken from a peer's header cannot overflow it (unlike [[slotStart]], which is for slots
    * of the node's own chain and clock).
    */
  def slotOffsetMillis(slot: BigInt): BigInt =
    if slot < byron.slots then slot * byron.slotLengthMillis
    else byron.slots * byron.slotLengthMillis + (slot - byron.slots) * slotLengthMillis

  /** The onset of `slot` on the node's clock. A slot later than the last millisecond an `Instant`
    * counts from the epoch (`Long.MaxValue`, some 292 million years on) is placed there: no clock
    * reaches it, as no clock reaches it in the reference, whose `UTCTime` is unbounded
    * (`fromByronSlotLength`, a `Natural` slot duration, #734).
    */
  def slotStart(slot: BigInt): Instant =
    val offset = slotOffsetMillis(slot)
    // within that range the offset's seconds fit a `Long`, though its milliseconds may not
    if (BigInt(systemStart.toEpochMilli) + offset).isValidLong then
      systemStart.plusSeconds((offset / 1000).toLong).plusMillis((offset % 1000).toLong)
    else Instant.ofEpochMilli(Long.MaxValue)

  def slotAt(instant: Instant): BigInt =
    val elapsed = instant.toEpochMilli - systemStart.toEpochMilli
    val byronMillis = byron.slots * byron.slotLengthMillis
    if elapsed <= 0 then 0
    else if BigInt(elapsed) < byronMillis then BigInt(elapsed) / byron.slotLengthMillis
    else byron.slots + (BigInt(elapsed) - byronMillis) / slotLengthMillis

  /** 3k/f: slots after which the chain is stable, as `computeStabilityWindow` (cardano-ledger
    * f649f975, `eras/shelley/impl/src/Cardano/Ledger/Shelley/StabilityWindow.hs:14-21`).
    */
  lazy val stabilityWindow: Word64 = windowOf(3)

  /** `getTheSlotOfNoReturn` (cardano-ledger f649f975, `Slot.hs:106-114`): the first slot of the
    * epoch after `epoch` less twice the stability window ([[EpochGeometry.slotOfNoReturn]]).
    */
  def slotOfNoReturn(epoch: BigInt): BigInt =
    EpochGeometry.slotOfNoReturn(firstSlot(epoch + 1), stabilityWindow.toBigInt)

  /** 4k/f: randomness stabilisation window used by Praos nonce freezing, as
    * `computeRandomnessStabilisationWindow` (same file, 28-35).
    */
  lazy val randomnessStabilisationWindow: Word64 = windowOf(4)

  /** [[stabilityWindow]] as the opaque 3k/f window type, built only by [[EpochGeometry]]. */
  lazy val tpraosStabilityWindow: EpochGeometry.StabilityWindow =
    EpochGeometry.stabilityWindowOf(stabilityWindow)

  /** [[randomnessStabilisationWindow]] as the opaque 4k/f window type, built only by
    * [[EpochGeometry]].
    */
  lazy val praosRandomnessWindow: EpochGeometry.RandomnessWindow =
    EpochGeometry.randomnessWindowOf(randomnessStabilisationWindow)

  /** The security parameter as a number, for the callers' slot arithmetic. */
  def k: BigInt = securityParam.value.toBigInt

  // `ceiling $ (n * fromIntegral k) /. f`: the product and the quotient are exact `Rational`s, and
  // `ceiling` into `Word64` goes through `properFraction`, whose `fromInteger` keeps the low 64 bits.
  private def windowOf(factor: Int): Word64 =
    Word64.fromUnsigned((Rational(factor * k) / activeSlotsCoeff.rational).ceil.toLong)

object EpochGeometry:
  /** 3k/f candidate-nonce / stability window (`computeStabilityWindow`, cardano-ledger f649f975
    * `eras/shelley/impl/src/Cardano/Ledger/Shelley/StabilityWindow.hs:14-21`). Built only by
    * [[EpochGeometry]].
    */
  opaque type StabilityWindow = Word64

  private def stabilityWindowOf(w: Word64): StabilityWindow = w

  object StabilityWindow:
    extension (w: StabilityWindow)
      def value: Word64 = w
      def toBigInt: BigInt = Word64.toBigInt(w)
    given CanEqual[StabilityWindow, StabilityWindow] = CanEqual.derived
    given Eq[StabilityWindow] = Eq.instance((a, b) => a.bits == b.bits)
    given Show[StabilityWindow] = Show.show(w => s"StabilityWindow(${w.toBigInt})")

  /** 4k/f candidate-nonce / randomness stabilisation window
    * (`computeRandomnessStabilisationWindow`, cardano-ledger f649f975 `StabilityWindow.hs:28-35`).
    * Built only by [[EpochGeometry]].
    */
  opaque type RandomnessWindow = Word64

  private def randomnessWindowOf(w: Word64): RandomnessWindow = w

  object RandomnessWindow:
    extension (w: RandomnessWindow)
      def value: Word64 = w
      def toBigInt: BigInt = Word64.toBigInt(w)
    given CanEqual[RandomnessWindow, RandomnessWindow] = CanEqual.derived
    given Eq[RandomnessWindow] = Eq.instance((a, b) => a.bits == b.bits)
    given Show[RandomnessWindow] = Show.show(w => s"RandomnessWindow(${w.toBigInt})")

  /** Either candidate-nonce window built by [[EpochGeometry]]: 3k/f ([[StabilityWindow]]) or 4k/f
    * ([[RandomnessWindow]]).
    */
  type CandidateNonceWindow = StabilityWindow | RandomnessWindow

  extension (w: CandidateNonceWindow)
    def windowValue: Word64 = w
    def windowSlots: BigInt = w.toBigInt

  /** `firstSlotNextEpoch *- Duration (2 * stabilityWindow)` (cardano-ledger f649f975,
    * `Slot.hs:113`), computed exactly: `*-` is a monus that stops at slot 0 (`Slot.hs:62-64`). The
    * reference doubles the window as a `Word64`, which wraps from a window of 2^63; Scarab does not
    * reproduce that wrap (#825): an approved deviation, recorded in
    * https://github.com/KD5UJC-XYZ/scarab/issues/474#issuecomment-6747536849.
    */
  def slotOfNoReturn(firstSlotNextEpoch: BigInt, stabilityWindow: BigInt): BigInt =
    (firstSlotNextEpoch - 2 * stabilityWindow).max(0)

  /** The geometry of the Shelley genesis values. `securityParam` and `activeSlotsCoeff` are bounded
    * by their types as the reference's `FromJSON` reads them. A slot length and an epoch length
    * that are not positive are refused: an approved deviation, recorded in #474 (the reference
    * accepts 0, and the era arithmetic here divides by both). Nothing else is checked, as the
    * reference node runs no genesis validation (see [[ShelleyGenesisValidation]]).
    */
  def checked(
      systemStart: Instant,
      slotLengthMillis: Long,
      epochLength: Word64,
      securityParam: NonZero[Word64],
      activeSlotsCoeff: PositiveUnitInterval
  ): Either[ConfigError, EpochGeometry] =
    if slotLengthMillis <= 0 then
      Left(ConfigError(ConfigProblem.NonPositive("slot length", BigDecimal(slotLengthMillis))))
    else if epochLength.isZero then
      Left(ConfigError(ConfigProblem.NonPositive("epoch length", BigDecimal(0))))
    else
      Right(
        EpochGeometry(systemStart, slotLengthMillis, epochLength, securityParam, activeSlotsCoeff)
      )
