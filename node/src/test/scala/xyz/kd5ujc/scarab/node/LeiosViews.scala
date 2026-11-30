// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.consensus.Praos2
import xyz.kd5ujc.scarab.ledger.state.{LeiosCommittee, ProtVer, Word64}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word16, Word32}

/** Leios views for tests that read only a view's bound on an endorser block's transactions: no
  * pools, an empty committee, and the rest of no consequence to them.
  */
object LeiosViews:
  def bounded(maxEbTxsSize: Word32): LeiosView =
    LeiosView.Of(
      Praos2.LedgerView(
        Map.empty,
        Word16.from(1100).fold(e => throw new AssertionError(e.toString), identity),
        Word32.wrap(90112),
        ProtVer(Word64.fromUnsigned(12), Word64.zero),
        Word32.wrap(1000),
        Word32.wrap(4000),
        Word32.wrap(7000),
        Word32.wrap(40000),
        maxEbTxsSize,
        LeiosCommittee.empty,
        Rational.zero
      )
    )
