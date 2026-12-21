// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

/** How the node's owned work and receipts tell a fault that is not one their own code raised, as a
  * value of the caller's fault type `E`, where the reference catches it as a `SomeException`
  * (ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/OwnedWork.hs:193-198`).
  *
  * @param defect
  *   an exception the work let escape
  * @param cancelled
  *   the work's cancellation while its scope is live, where the reference catches the asynchronous
  *   exception that interrupted it
  * @param ownerless
  *   a queued key with no queued entry, the reference's `error` (`OwnedWork.hs:177-178`)
  */
final case class Faults[E](defect: Throwable => E, cancelled: E, ownerless: E)
