// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

/** What one attempt to admit an announcement or a forged endorser block came to, made while the
  * node's announcement state is held: the reference makes the acceptance and the admission in one
  * transaction, which a full queue retries whole (`submitWork`, ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/OwnedWork.hs:71-91`). Here the caller of [[Full]] leaves everything as
  * it was, releases what it holds, waits, and starts again.
  */
enum Admission[F[_]]:
  /** Admitted, or nothing was to be: the acceptance goes on. */
  case Admitted()

  /** The queue is full, and nothing was changed: `changed` ends once it may no longer be. */
  case Full(changed: F[Unit])

  /** Nothing is admitted any more, and nothing was changed. */
  case Refused(why: Admission.Unadmitted)

object Admission:
  /** Why nothing is admitted (`WorkClosed`, `OwnedWork.hs:57-62` at ee9649b0, and `runtimeClosing`,
    * `Kernel.hs:281-283`): the node stops, or a worker of the queue failed, which stops the node.
    */
  enum Unadmitted derives CanEqual:
    case Closing, Failed
