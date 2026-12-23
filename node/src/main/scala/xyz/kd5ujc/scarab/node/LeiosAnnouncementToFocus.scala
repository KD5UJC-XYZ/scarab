// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.consensus.leios.AnnouncementFields

/** An announcement the node accepted as new and as proving no equivocation, which
  * [[LeiosFetchKernel.registered]] has yet to act on: what it names, and the onset of its slot
  * since the system start where that is known.
  */
final case class LeiosAnnouncementToFocus(fields: AnnouncementFields, onset: Option[FiniteDuration])
