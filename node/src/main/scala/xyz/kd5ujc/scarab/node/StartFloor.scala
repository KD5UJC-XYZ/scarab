// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Functor
import cats.syntax.all.*
import java.time.Instant

/** The moment the node started, read once from its clock: the forger signs nothing for a slot that
  * had begun by then, nor the Leios voter in an election whose vote window had opened by then (an
  * approved Deviation, #1970). Nothing the node persists records what it signed, so a process
  * started again within a slot it had forged in could sign there a second time; the reference's
  * forging thread forges in the slot it starts in (ouroboros-consensus ee9649b0
  * `NodeKernel/Forge.hs:150-168`; 82ecba329 `NodeKernel.hs` 549-562 and 88ae3dbc
  * `NodeKernel.hs:539-559`, by `knownSlotWatcher`), and its voter votes in a window already open
  * (`Leios/Voting.hs:253-254, 465-478`). A start exactly at a slot's onset is in that slot.
  *
  * The node reads it once, and the forger and the voter take the same value. The forger's clock
  * fiber checks its first reading against it as against a reading before ([[forge.Forger]]): a
  * clock that was ahead at the start and is put back before that reading is a clock moved back from
  * the start, which the node says, and which stops the node when it is further back than the rewind
  * limit, so that a start read on a wrong clock does not hold signing back unseen. The value never
  * moves once read: a clock moved back later leaves it where it was, and a reload of the
  * credentials (SIGHUP) is not a start. Only [[StartFloor.read]] makes one.
  */
final class StartFloor private (val reading: Instant):
  /** The start in picoseconds since the Unix epoch, as the Leios clock counts. */
  val picos: BigInt = LeiosNotifyHandling.picos(reading)

  /** Whether `at`, in picoseconds since the Unix epoch, came after the start: a slot's onset or a
    * vote window's opening at the start itself did not.
    */
  def precedes(at: BigInt): Boolean = at > picos

  /** Whether the instant `at` came after the start. */
  def precedes(at: Instant): Boolean = at.isAfter(reading)

object StartFloor:
  /** The start, as `now` reads it. */
  def read[F[_]: Functor](now: F[Instant]): F[StartFloor] = now.map(new StartFloor(_))
