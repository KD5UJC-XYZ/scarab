// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import scala.util.control.NoStackTrace
import xyz.kd5ujc.scarab.consensus.leios.fetch.RuntimeError
import xyz.kd5ujc.scarab.storage.LeiosStoreError

/** Why the node's Leios fetch failed, which stops the node, as the reference's threads are linked
  * to it (`forkLinkedThread`, ouroboros-consensus ee9649b0
  * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs`
  * 645-653).
  */
enum KernelFault:
  /** The store refused or failed a write. */
  case Storage(cause: LeiosStoreError)

  /** An exception of the fetch's own work, or work that ended without settling. */
  case Defect(cause: Throwable)

object KernelFault:
  /** A receipt or a worker cancelled while its scope ran on: nothing in the node does that. */
  case object WorkCancelled
      extends RuntimeException("work of the Leios fetch was cancelled")
      with NoStackTrace

  /** A queued key with no entry to take (`withOwnedWorkN` 's `error`, `OwnedWork.hs:177-178` at
    * ee9649b0): no transition of a queue makes one.
    */
  case object NoOwnedWork
      extends RuntimeException("a queued key of the Leios fetch has no entry")
      with NoStackTrace

  /** The coordinator's own transaction refused, which the reference throws in its loop. */
  final case class DecisionRefused(cause: RuntimeError)
      extends RuntimeException("the Leios fetch decision was refused by its own state")
      with NoStackTrace

  val faults: Faults[KernelFault] =
    Faults(Defect(_), Defect(WorkCancelled), Defect(NoOwnedWork))
