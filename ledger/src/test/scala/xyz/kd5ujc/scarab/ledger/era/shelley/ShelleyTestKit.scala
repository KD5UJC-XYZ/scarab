// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.shelley

import xyz.kd5ujc.scarab.ledger.era.{DecodedBlock, EraTxError, ShelleyBlockBody}
import xyz.kd5ujc.scarab.ledger.state.Shelley
import xyz.kd5ujc.scarab.protocol.StateLayout

/** Helpers for Shelley block body tests. */
object ShelleyTestKit extends munit.Assertions:
  /** Shelley's block body of a decoded block, as the era's reader reads it
    * ([[ShelleyBlockBody.shelleyOf]], which only the era's package reaches): for the fuzz module's
    * targets.
    */
  def blockBody(
      decoded: DecodedBlock,
      layout: StateLayout
  ): Either[EraTxError, ShelleyBlockBody[Shelley]] =
    ShelleyBlockBody.shelleyOf(decoded, layout)
