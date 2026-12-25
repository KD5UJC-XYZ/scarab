// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.dijkstra

import xyz.kd5ujc.scarab.ledger.era.EraPlutusContext
import xyz.kd5ujc.scarab.ledger.state.Dijkstra
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The script contexts of this package's tests, those of the Leios build, whose vectors they are; a
  * test of another build passes its own.
  */
given leiosPlutusContext: EraPlutusContext[Dijkstra] =
  EraPlutusContext.dijkstra(ReferenceBuild.Leios)
