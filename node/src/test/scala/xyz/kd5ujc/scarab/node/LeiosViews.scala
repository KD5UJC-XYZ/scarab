// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.consensus.leios.LeiosView
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, EbBounds}
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.consensus.Praos2
import xyz.kd5ujc.scarab.ledger.state.LeiosCommittee
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word32

/** Leios views for tests that read only a view's bound on an endorser block's transactions: an
  * empty committee and a zero quorum.
  */
object LeiosViews:
  def bounded(maxEbTxsSize: Word32): LeiosView =
    LeiosView.Of(
      EbBounds(
        BytesSize.wrap(40000),
        BytesSize.wrap(maxEbTxsSize.toLong),
        xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(16547L)
      ),
      Praos2.CommitteeSeats.Seated(LeiosCommittee.empty),
      Rational.zero
    )
