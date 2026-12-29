// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.dijkstra

import xyz.kd5ujc.scarab.ledger.LedgerDecodeError
import xyz.kd5ujc.scarab.ledger.state.TxIx
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** Whether the decoders of a Dijkstra block body and of an endorser block's references bound the
  * number of transactions, by the reference build: those of 12.0 do (`guardMaxTxsPerBlock`,
  * cardano-ledger 89d02d31 `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:
  * 216-230`, called at `:207` and at `Block/Endorser.hs:78`); those before it do not
  * (`BlockBody/Internal.hs:191-208`, cardano-ledger 9df9f98c), and LEDGERS leaves out the
  * transactions past the last position ([[TxIx.enumerate]]).
  */
enum TransactionCount derives CanEqual:
  case Unbounded, Bounded

  /** `guardMaxTxsPerBlock` of `count` transactions: at most `maxTxsPerBlock`, `maxBound` of `TxIx`,
    * where the build bounds them.
    */
  def guard(count: Int): Either[LedgerDecodeError, Unit] = this match
    case Unbounded => Right(())
    case Bounded =>
      Either.cond(
        count <= TransactionCount.MaxTxsPerBlock,
        (),
        LedgerDecodeError.TransactionCount(count, TransactionCount.MaxTxsPerBlock)
      )

object TransactionCount:
  /** `maxTxsPerBlock` (`BlockBody/Internal.hs:216-219`, cardano-ledger 89d02d31): 65,535. */
  val MaxTxsPerBlock: Int = TxIx.maxBound.index

  /** The bound of the build `build`. */
  def of(build: ReferenceBuild): TransactionCount = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios => Unbounded
    case ReferenceBuild.Release12_0                                                     => Bounded
