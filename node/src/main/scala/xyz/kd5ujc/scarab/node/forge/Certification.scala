// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import xyz.kd5ujc.scarab.consensus.leios.CertifyDecision
import xyz.kd5ujc.scarab.crypto.bls.Certificate
import xyz.kd5ujc.scarab.ledger.NodeError
import xyz.kd5ujc.scarab.protocol.EbPoint

/** What preparing a Dijkstra block came to about certifying (`prepareBlock`, ouroboros-consensus
  * ee9649b0
  * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel/Forge.hs:636-674`).
  * Only [[CutShort]] and [[Certifying]] carry a certificate; the block of any other is an ordinary
  * one (`prepareTxRB`, `:694-704`).
  */
private[forge] enum Certification:
  /** There is no certificate to carry. */
  case Declined(why: CertifyDecision.Declined)

  /** The node does not hold the closure of the certified endorser block (`:652-654`). */
  case NotHeld(point: EbPoint)

  /** The closure is held and does not apply (`:669-671`). */
  case NotApplicable(point: EbPoint, cause: NodeError)

  /** The slot began while the closure applied: the block certifies and carries nothing else
    * (`:666-668`).
    */
  case CutShort(cert: Certificate, point: EbPoint)

  /** The closure applied: the block certifies, and announces the endorser block of the pool's
    * transactions after the closure (`:672-674`).
    */
  case Certifying(cert: Certificate, point: EbPoint)

  /** The certificate the block carries (`preparedCert`). */
  def certificate: Option[Certificate] = this match
    case CutShort(cert, _)                              => Some(cert)
    case Certifying(cert, _)                            => Some(cert)
    case Declined(_) | NotHeld(_) | NotApplicable(_, _) => None
