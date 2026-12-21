// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.data.NonEmptyVector

/** The claims of the new Leios certifications chain selection validates, each with the announcement
  * it certifies, held from when they are recorded until the one consumer takes them
  * (`NewLeiosValidClaims`, `Leios/NewValidClaims.hs` 27-46 at ouroboros-consensus ee9649b0): a
  * queue, first in first out. A quorum certifies at most one announcement per slot unless the
  * committee equivocates, so it holds what arrives at the rate of elections, whatever the node's
  * peers do.
  */
final case class NewLeiosValidClaims private (
    pending: Vector[(LeiosClaim, AnnouncementFields)]
):
  /** `recordNewLeiosValidClaim` (`NewValidClaims.hs` 54): the claim and its announcement queued
    * last.
    */
  def recorded(claim: LeiosClaim, announcement: AnnouncementFields): NewLeiosValidClaims =
    NewLeiosValidClaims(pending :+ (claim -> announcement))

  /** `consumeNewLeiosValidClaims` (`NewValidClaims.hs` 55): all those recorded, in the order
    * recorded, and the queue empty again; none while it holds none, where the reference blocks.
    */
  def consumed: Option[(NonEmptyVector[(LeiosClaim, AnnouncementFields)], NewLeiosValidClaims)] =
    NonEmptyVector.fromVector(pending).map(_ -> NewLeiosValidClaims.empty)

object NewLeiosValidClaims:
  /** `mkNewLeiosValidClaims` (`NewValidClaims.hs` 49-55): holding none yet. */
  val empty: NewLeiosValidClaims = NewLeiosValidClaims(Vector.empty)
