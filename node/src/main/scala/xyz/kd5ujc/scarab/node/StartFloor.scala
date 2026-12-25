// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Functor
import cats.syntax.all.*
import java.time.Instant

/** The moment the forger or the Leios voter started, read once from its clock, in picoseconds since
  * the Unix epoch: it signs nothing for a slot that had begun by then, nor in an election whose
  * vote window had opened by then (an approved Deviation, #1970). Nothing the node persists records
  * what it signed, so a process started again within a slot it had forged in, or within a vote
  * window it had voted in, could sign there a second time; the reference's forging thread forges in
  * the slot it starts in, and its voter votes in a window already open (ouroboros-consensus
  * ee9649b0 `NodeKernel/Forge.hs:150-168`, `Leios/Voting.hs:253-254, 465-478`; 82ecba329
  * `NodeKernel.hs` 549-562 and 88ae3dbc `NodeKernel.hs:539-559`, by `knownSlotWatcher`). A start
  * exactly at a slot's onset is in that slot.
  *
  * The value never moves once read: a clock moved back after the start leaves it where it was, and
  * a reload of the credentials (SIGHUP) is not a start. Only [[StartFloor.read]] makes one, from
  * the clock of the component it bounds.
  */
final class StartFloor private (val picos: BigInt):
  /** Whether `at`, in picoseconds since the Unix epoch, came after the start: a slot's onset or a
    * vote window's opening at the start itself did not.
    */
  def precedes(at: BigInt): Boolean = at > picos

  /** Whether the instant `at` came after the start. */
  def precedes(at: Instant): Boolean = precedes(LeiosNotifyHandling.picos(at))

object StartFloor:
  /** The start, as `now` reads it: the forger's clock. */
  def read[F[_]: Functor](now: F[Instant]): F[StartFloor] =
    now.map(at => new StartFloor(LeiosNotifyHandling.picos(at)))

  /** The start, as `now` reads it in picoseconds since the Unix epoch: the voter's clock. */
  def readPicos[F[_]: Functor](now: F[BigInt]): F[StartFloor] = now.map(new StartFloor(_))
