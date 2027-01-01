// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.byron

import xyz.kd5ujc.scarab.ledger.Unsigned
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.{W16, W32, W64}

/** Byron's arithmetic on machine words, which wraps or saturates where the reference's does (paths
  * under `Cardano/Chain`).
  */
private[byron] object ByronWords:
  private val MaxWord64: BigInt = (BigInt(1) << 64) - 1

  /** `kSlotSecurityParam` (`ProtocolConstants.hs:18-19`, cardano-ledger f649f975): `2k` in a
    * `Word64`.
    */
  def slotSecurityParam(k: BigInt): BigInt = Unsigned.wrapping[W64](2 * k).value

  /** `kUpdateStabilityParam` (`ProtocolConstants.hs:33-34`, cardano-ledger f649f975): `4k` in a
    * `Word64`.
    */
  def updateStabilityParam(k: BigInt): BigInt = Unsigned.wrapping[W64](4 * k).value

  /** `addSlotCount` (`Slotting/SlotNumber.hs:70-73`, cardano-ledger f649f975), which stops at the
    * greatest slot.
    */
  def addSlotCount(count: BigInt, slot: BigInt): BigInt = (count + slot).min(MaxWord64)

  /** `History.addSlots` (`HardFork/History/Util.hs:22-23`, ouroboros-consensus 82ecba32), which
    * wraps where [[addSlotCount]] stops.
    */
  def addSlots(count: BigInt, slot: BigInt): BigInt = Unsigned.wrapping[W64](count + slot).value

  /** The slot after `slot`, as `pruneScheduledDelegations` adds one to it
    * (`Delegation/Validation/Interface.hs:211`, cardano-ledger f649f975).
    */
  def nextSlot(slot: BigInt): BigInt = Unsigned.wrapping[W64](slot + 1).value

  /** `scriptVersionDiff` of `canUpdate` (`Update/Validation/Registration.hs:542`, cardano-ledger
    * f649f975), a `Word16`.
    */
  def scriptVersionDiff(proposed: BigInt, adopted: BigInt): BigInt =
    Unsigned.wrapping[W16](proposed - adopted).value

  /** The software version `svCanFollow` takes after `current`
    * (`Update/Validation/Registration.hs:597`, cardano-ledger f649f975), a `Word32`.
    */
  def nextSoftwareVersion(current: BigInt): BigInt = Unsigned.wrapping[W32](current + 1).value
