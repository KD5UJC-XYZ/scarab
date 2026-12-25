// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.Monad
import cats.mtl.{Ask, Raise, Stateful}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.protocol.DijkstraNotYet

/** Dijkstra's POOLUPDATE (cardano-ledger df9c5805 `Dijkstra/Rules/PoolUpdate.hs:69-91`,
  * `poolUpdateTransition`, ledger #6310), which Dijkstra's EPOCH runs last, after SNAP and the
  * fresh pulser (`Dijkstra/Rules/Epoch.hs:249-258`): the pools adopt their future parameters only
  * after the mark snapshot is taken, which gives their delegators an entire epoch to respond to the
  * changes. POOLREAP has retired the pools retiring at the epoch in the state they were in
  * ([[DijkstraPoolReap.step]]); their future parameters are dropped here with those of any other
  * pool not registered (`Map.merge dropMissing preserveMissing`).
  *
  * Each registered pool with future parameters takes them (`mkStakePoolState (succ e)
  * (stakePoolState ^. spsBlsKeyStateL) (spsDeposit) (spsDelegators)`, `:76-88`): a voting key new
  * to the pool is registered at the next epoch, whose boundary first puts the new parameters in the
  * mark snapshot, one it already holds keeps its registration epoch ([[adopt]]). The future
  * parameters are emptied. The key hashes the pools stop using were released by POOLREAP
  * ([[DijkstraPoolReap.releasedKeys]]); at cardano-ledger 7e72138b this rule released them.
  *
  * The rule has no failure (`Void`); what it raises is a [[TickFailure]]: the next epoch past
  * `EpochNo` 's range, where `succ` is the reference's `error`, or a pool or parameters of the 11.1
  * or 11.2 layout ([[adopt]]).
  */
object DijkstraPoolUpdate:
  /** `registerBlsKey <$> mbNewBlsKey` of `mkStakePoolState e (currentState ^. spsBlsKeyStateL)`
    * (`State/StakePool.hs:316-351`, cardano-ledger df9c5805), the new key the parameters' as POOL
    * proved it ([[BlsKeyState.register]]).
    */
  val adopt: PoolReap.Adopt = (current, params, epoch) =>
    (current.blsKey, params.blsKey) match
      case (PoolBlsKey.Leios(held), PoolParamsBlsKey.Leios(key)) =>
        Right(PoolBlsKey.Leios(key.map(BlsKeyState.register(epoch, held))))
      case (PoolBlsKey.Node12(held), PoolParamsBlsKey.Node12(key)) =>
        Right(PoolBlsKey.Node12(key.map(BlsKeyState.register(epoch, held))))
      // a key of one layout in a pool of the other is no state either build holds
      case (PoolBlsKey.Node11_1 | PoolBlsKey.Node11_2, _) |
          (_, PoolParamsBlsKey.Node11_1 | PoolParamsBlsKey.Node11_2) |
          (PoolBlsKey.Leios(_), PoolParamsBlsKey.Node12(_)) |
          (PoolBlsKey.Node12(_), PoolParamsBlsKey.Leios(_)) =>
        Left(TickFailure.NotYet(DijkstraNotYet.LedgerState))

  def step(epoch: EpochNo, ps0: PState): Either[TickFailure, PState] =
    for
      next <- EpochNo.fromBigInt(epoch.toBigInt + 1).leftMap(TickFailure.Vocab(_))
      // `Map.merge dropMissing preserveMissing (zipWithMatched ...)`: future parameters of a pool
      // not registered dropped, pools without future parameters kept
      pools <- ps0.future.toList.foldM(ps0.stakePools) { case (pools, (id, params)) =>
        pools.get(id) match
          case None => Right(pools)
          case Some(current) =>
            adopt(current, params, next)
              .flatMap(blsKey =>
                Convert
                  .poolState(params, blsKey, current.deposit, current.delegators)
                  .bimap(TickFailure.Vocab(_), pools.updated(id, _))
              )
      }
    yield ps0.copy(stakePools = pools, future = ps0.future.empty)

  /** POOLUPDATE on a pool state, which Dijkstra's EPOCH gives it from its ledger state (`esLStateL
    * . lsCertStateL . certPStateL`, `Dijkstra/Rules/Epoch.hs:249-252`, cardano-ledger df9c5805).
    */
  val sts: Sts[Unit, PState, EpochNo, TickFailure] =
    new Sts[Unit, PState, EpochNo, TickFailure]:
      def transition[F[_]: Monad](env: Unit, epoch: EpochNo)(using
          ask: Ask[F, Globals],
          st: Stateful[F, PState],
          failures: Raise[F, TickFailure]
      ): F[Unit] =
        Sts.modifyE[F, PState, TickFailure](step(epoch, _))
