// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

/** The Leios ledger view a header state's tip was validated against, or that its applied ledger has
  * at its tip: `hswtLedgerView` (`HeaderStateHistory.hs:155-170` at ouroboros-consensus 2416493b),
  * which the next header carries as its predecessor's (`hwtLedgerViewOfPredecessor`,
  * `HeaderValidation.hs:607-640`): the Leios fetch reads its bound on an endorser block's
  * transactions (`getLeiosMaxEbTxsSizeFromView`) and the certificate precheck its committee
  * (`getLeiosCommitteeFromView`), each of the view a certifying header's predecessor carries.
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
