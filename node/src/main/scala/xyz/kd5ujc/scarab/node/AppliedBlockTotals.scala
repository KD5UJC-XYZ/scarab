// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Monad
import cats.mtl.Raise
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{BlockRules, FollowerEvent, FollowerEvents}
import xyz.kd5ujc.scarab.consensus.state.MirrorState
import xyz.kd5ujc.scarab.ledger.{ChainError, Header, StorageError, ValidationError}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The totals of the transactions each block chain selection applies brings to the ledger, its own
  * and those of the endorser block it certifies, told once the block applied, whatever becomes of
  * the candidate it is of (`applyThenPushMany`, `AppliedBlockTotals`, ouroboros-consensus ee9649b0
  * `Ouroboros/Consensus/Storage/LedgerDB/Forker.hs:433-451, 730-733`).
  */
object AppliedBlockTotals:
  /** The block rules of the chain selection of `build`: `rules`, and with the Leios build's, each
    * applied block's totals ([[MirrorRules.totalled]]) emitted to `events`. The consensus of the
    * release builds has no such trace.
    */
  def traced[F[_]: Monad](
      build: ReferenceBuild,
      rules: MirrorRules[F],
      events: FollowerEvents[F]
  ): BlockRules[F, MirrorState] = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => rules
    case ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
      new BlockRules[F, MirrorState]:
        def apply(state: MirrorState, header: Header, block: Bytes)(using
            Raise[F, ValidationError],
            Raise[F, StorageError],
            Raise[F, ChainError]
        ): F[MirrorState] =
          rules.totalled(state, header, block).flatMap { (next, totals) =>
            events.emit(FollowerEvent.AppliedBlockTotals(header.point, totals.value)).as(next)
          }
