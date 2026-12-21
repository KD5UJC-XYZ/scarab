// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

/** The Leios ledger view a header was validated against (`LeiosLedgerView`, `Leios/Protocol.hs`
  * 124-149 at ouroboros-consensus ee9649b0), as the header state after it keeps it
  * (`hswtLeiosLedgerView`): the Leios fetch reads its bounds on an endorser block from the view of
  * a certifying header's predecessor, and the certificate check the committee and quorum of the
  * view at the certifying header's own slot ([[CertRbInfo]], `crbLeiosLedgerView`). Only those are
  * kept; the periods and the pool distribution are read where the header's own checks read them.
  */
enum LeiosView:
  /** What a Praos2 view says of Leios: its bound on an endorser block's transactions
    * (`plvMaxEbTxsSize`), its committee and its quorum (`plvCommittee`, `plvQuorumStakeThreshold`).
    * The view's pool distribution, which only the header's own checks read, is not kept with the
    * header state.
    */
  case Of(
      bounds: EbBounds,
      committee: xyz.kd5ujc.scarab.consensus.Praos2.CommitteeSeats,
      quorum: xyz.kd5ujc.scarab.codec.Rational
  )

  /** The view of an era without Leios, whose bound is 0 (`Storage/LedgerDB/Forker.hs` 975-987). */
  case WithoutLeios

  /** A Dijkstra view the node could not make: a defect of its own, on which no offer is recorded,
    * so that no peer is asked for a closure against a bound that is not the reference's.
    */
  case Unknown

object LeiosView:
  /** What `view` says of Leios. */
  def of(view: xyz.kd5ujc.scarab.consensus.Praos2.LedgerView): LeiosView =
    Of(EbBounds.fromView(view), view.committee, view.quorum)
