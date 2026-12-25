// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.mtl.Raise
import xyz.kd5ujc.scarab.consensus.leios.AnnouncingHeader
import xyz.kd5ujc.scarab.ledger.ForgeError
import xyz.kd5ujc.scarab.node.lane.MustDeliver

/** What the node does with an endorser block it forged, before the ranking block that announces it
  * goes to chain selection (`onForgedLeiosEb`, ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/Kernel.hs:612-636`). The node's is its endorser-block fetch's
  * ([[xyz.kd5ujc.scarab.node.LeiosFetchNode.onForged]]), which accepts the announcement and queues
  * the endorser block: the forge waits for neither its write nor its offer. It waits, with no
  * deadline, while the queue holds four forged endorser blocks whose writes are not settled, or 128
  * announcements: a must-deliver edge ([[MustDeliver]]), which mirrors the reference's
  * (`Kernel.hs:603-609` there). It raises only where that queue's worker failed.
  */
final class OnForgedLeiosEb[F[_]] private[node] (
    admit: AnnouncedEb => Raise[F, ForgeError] ?=> F[Unit]
) extends MustDeliver:
  def forged(announcing: AnnouncingHeader, eb: ForgedLeiosEb)(using
      Raise[F, ForgeError]
  ): F[Unit] =
    admit(AnnouncedEb(announcing, eb))

/** An endorser block forged with a ranking block, and the header that announces it, as the forge
  * hands them on (`mkForgedAnnouncingHeader`, [[AnnouncingHeader.forged]]).
  */
final case class AnnouncedEb(announcing: AnnouncingHeader, forged: ForgedLeiosEb)
