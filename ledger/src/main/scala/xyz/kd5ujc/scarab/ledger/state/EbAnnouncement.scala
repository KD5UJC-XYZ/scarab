// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.state

import cats.{Eq, Show}
import monocle.{Focus, Lens}
import xyz.kd5ujc.scarab.ledger.EbReferencesAnnouncement

/** `EbAnnouncement` (`libs/cardano-ledger-core/src/Cardano/Ledger/State/Leios.hs:136-150`,
  * cardano-ledger 2db03976): the last announcement of an endorser block a block header made, kept in
  * the ledger state (`lsLastEbAnnouncement`, [[LedgerState.lastEbAnnouncement]]) by BBODY, which
  * records it unapplied, and marked applied by the EB rule, which BBODY requires before it accepts a
  * certificate of the endorser block.
  *
  * @param announcement
  *   the header's `EbReferencesAnnouncement`: the hash and the size of the endorser block's
  *   references
  * @param slotNo
  *   the slot of the block whose header made the announcement
  * @param announcedInBlockHeader
  *   the hash of that header (`SafeHash EraIndependentBlockHeader`), which a certificate of the
  *   endorser block signs
  * @param isApplied
  *   whether the endorser block was applied (`ebIsApplied`, cardano-ledger f332c8262)
  */
final case class EbAnnouncement(
    announcement: EbReferencesAnnouncement,
    slotNo: SlotNo,
    announcedInBlockHeader: Hash32,
    isApplied: Boolean
)

object EbAnnouncement:
  // the record's fields are values compared by their contents (the hashes' bytes)
  given Eq[EbAnnouncement] = Eq.fromUniversalEquals
  given Show[EbAnnouncement] = Show.fromToString
  given Diff[EbAnnouncement] = Diff.leaf(Eq[EbAnnouncement], _.toString)

  /** `ebIsAppliedL` (`State/Leios.hs:186-187`, cardano-ledger 2db03976). */
  val isApplied: Lens[EbAnnouncement, Boolean] = Focus[EbAnnouncement](_.isApplied)
