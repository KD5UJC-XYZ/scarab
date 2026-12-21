// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** What checking the Leios certificate in a block takes, beyond the block itself (`CertRbInfo`,
  * `Leios/Protocol.hs` 151-160 at ouroboros-consensus ee9649b0): the slot of the block's
  * predecessor, the announcement the certificate certifies, which that predecessor made, and the
  * Leios part of the ledger view at the block's slot, which seats the committee that signed the
  * certificate.
  */
final case class CertRbInfo(
    predecessorSlot: Word64,
    certifiedAnnouncement: AnnouncementFields,
    leiosLedgerView: LeiosView.Of
) derives CanEqual

/** What validating a header revealed of the Leios certificate its block claims, kept with the
  * validated header until its block arrives (`hwtCertRbInfo`, `HeaderValidation.hs` 611-624 at
  * ouroboros-consensus ee9649b0), and handed with the block to chain selection as `MatchedBlock`
  * hands it (`matchedBlockCertRbInfo`, `MiniProtocol/BlockFetch/ClientInterface.hs` 67-75,
  * 180-188).
  */
enum CertRb derives CanEqual:
  /** The header was validated here: `certRbInfo` 's answer (`HeaderValidation.hs` 648-665), which
    * is some exactly when the header claims a certificate that its predecessor's announcement and
    * the view at its slot make checkable.
    */
  case Revealed(info: Option[CertRbInfo])

  /** Nothing is known: a header no validation of this node annotated (a block held at the start,
    * which is never added again), or one whose slot's view the node could not make
    * ([[LeiosView.Unknown]], a defect of its own). The reference has no such header; the block's
    * certificate is judged when the block is applied (#1589).
    */
  case Unrevealed
