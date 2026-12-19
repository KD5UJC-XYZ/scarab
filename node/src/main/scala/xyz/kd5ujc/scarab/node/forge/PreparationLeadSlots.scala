// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

/** How far ahead of a slot it leads the forger prepares the slot's block: `PreparationLeadSlots`
  * (ouroboros-consensus ee9649b0 `NodeKernel/Forge.hs:109-114`), and `slots`, the count its look
  * ahead takes from it (`leadSlots`, `:175-177`).
  */
enum PreparationLeadSlots(val slots: Int):
  /** Every block is forged without preparation, so none certifies or announces an endorser block.
    */
  case NoPreparation extends PreparationLeadSlots(0)
  case OneSlotBefore extends PreparationLeadSlots(1)

object PreparationLeadSlots:
  /** The configuration's `PreparedForging`, true where the file does not set it (cardano-node
    * 644be620 `Configuration/POM.hs:451, 877-878` and `Run.hs:439-442`).
    */
  def of(preparedForging: Option[Boolean]): PreparationLeadSlots =
    if preparedForging.getOrElse(true) then OneSlotBefore else NoPreparation
