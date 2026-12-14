// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import xyz.kd5ujc.scarab.consensus.leios.AnnouncingHeader

/** What the node does with an endorser block it forged, before the ranking block that announces it
  * goes to chain selection: the forge's `onForgedEb` argument (`NodeKernel.hs:672-677` of
  * ouroboros-consensus-diffusion at ouroboros-consensus d6856cd1). The node's is its endorser-block
  * fetch's ([[xyz.kd5ujc.scarab.node.LeiosFetchNode.onForged]]), which accepts the announcement and
  * queues the endorser block: the forge waits for neither its write nor its offer.
  */
trait OnForgedLeiosEb[F[_]]:
  def forged(announcing: AnnouncingHeader, eb: ForgedLeiosEb): F[Unit]

/** An endorser block forged with a ranking block, and the header that announces it, as the forge
  * hands them on (`mkForgedAnnouncingHeader`, [[AnnouncingHeader.forged]]).
  */
final case class AnnouncedEb(announcing: AnnouncingHeader, forged: ForgedLeiosEb)
