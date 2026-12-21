// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Monad
import cats.data.NonEmptyVector
import cats.effect.std.AtomicCell
import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.leios.{AnnouncementFields, ElId, LeiosClaim, LeiosOutstanding}

/** The Recovery Path (`leiosFetchCertificateFocuser`, `MiniProtocol/LeiosFetch/Kernel.hs` 764-796
  * of ouroboros-consensus ee9649b0): it follows the claims chain selection newly establishes, in
  * the order it publishes them ([[LeiosClaims.consume]]), and moves each claim's election focus
  * onto the endorser block its announcement names ([[LeiosOutstanding.focusCertifiedEb]]), which
  * lists it to fetch, then wakes the decision loop.
  *
  * This is how a node comes to fetch an endorser block it saw no announcement of: one announced by
  * a block whose announcement it missed, or a second announcement of an election already focused
  * elsewhere. The announcement comes with the claim, from the certifying block's header
  * ([[xyz.kd5ujc.scarab.consensus.leios.CertRbInfo]]), so the announcing block need not be held.
  */
object LeiosFocus:
  /** `focus` (`Kernel.hs` 792-796): the election of the claim's slot and the announcement's electee
    * focused on the announcement's endorser block. An election pruned since is ignored by
    * [[LeiosOutstanding.focusCertifiedEb]].
    */
  def focused[P](
      outstanding: LeiosOutstanding[P],
      claim: LeiosClaim,
      announcement: AnnouncementFields
  ): LeiosOutstanding[P] =
    outstanding.focusCertifiedEb(
      ElId(claim.slot, announcement.election.pool),
      announcement.ebHash
    )

  /** One pass (`Kernel.hs` 784-788): a batch consumed, each of its claims focused in order under
    * the outstanding state's lock, and the decision woken. The wait for a batch and for the lock
    * can be cancelled; a batch taken and not yet focused is then lost, as the reference's is.
    */
  def pass[F[_]: Monad, P](
      consume: F[NonEmptyVector[(LeiosClaim, AnnouncementFields)]],
      outstanding: AtomicCell[F, LeiosOutstanding[P]],
      wake: F[Unit]
  ): F[Unit] =
    consume.flatMap(batch =>
      outstanding.update(o => batch.foldLeft(o)((acc, c) => focused(acc, c._1, c._2)))
    ) *> wake

  /** The focuser's loop (`forever`), for as long as it runs; it ends only by a failure, which its
    * owner treats as fatal.
    */
  def run[F[_]: Monad, P](
      consume: F[NonEmptyVector[(LeiosClaim, AnnouncementFields)]],
      outstanding: AtomicCell[F, LeiosOutstanding[P]],
      wake: F[Unit]
  ): F[Unit] =
    pass(consume, outstanding, wake).foreverM
