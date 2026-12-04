// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.Monad
import cats.mtl.{Ask, Raise, Stateful}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.ledger.state.*

/** Dijkstra's POOLUPDATE (cardano-ledger 7e72138b `Dijkstra/Rules/PoolUpdate.hs:46-146`,
  * `poolUpdateTransition`), which Dijkstra's EPOCH runs after SNAP
  * (`Dijkstra/Rules/Epoch.hs:263-275`): the pools that do not retire adopt their future parameters
  * only after the mark snapshot is taken, which gives their delegators an entire epoch to respond
  * to the changes. POOLREAP has already retired the pools retiring at the epoch, with their future
  * parameters ([[DijkstraPoolReap.step]]), so every future parameter it adopts belongs to a pool
  * that stays registered.
  *
  * Each pool with future parameters takes them (`mkStakePoolState (succ e) (currentState ^.
  * spsBlsKeyL) (spsDeposit) (spsDelegators)`, `:105-126`): a voting key new to the pool is
  * registered at the next epoch, whose boundary first puts the new parameters in the mark snapshot,
  * one it already holds keeps its registration epoch ([[DijkstraPoolReap.adopt]]). The future
  * parameters are emptied. Each pool whose future parameters switch its VRF key hash releases one
  * reference to its active one (`releasedKeys spsVrf sppVrf`, each `removeVRFKeyHashOccurrence`,
  * `:91-102, 131-135`), and the BLS key hashes pools stop using in the same way are removed
  * (`:136-142`, [[DijkstraPoolReap.releaseBls]] with no retiring pool).
  *
  * The rule has no failure (`Void`); what it raises is a [[TickFailure]]: the next epoch past
  * `EpochNo` 's range, where `succ` is the reference's `error`, or a pool or parameters of the 11.1
  * layout ([[DijkstraPoolReap.adopt]]).
  */
object DijkstraPoolUpdate:
  def step(epoch: EpochNo, ps0: PState): Either[TickFailure, PState] =
    for
      next <- EpochNo.fromBigInt(epoch.toBigInt + 1).leftMap(TickFailure.Vocab(_))
      // the active VRF key hash of each pool whose future parameters switch to another
      superseded = ps0.stakePools.iterator.flatMap { (id, sps) =>
        ps0.future.get(id).filter(_.vrf != sps.vrf).as(sps.vrf)
      }.toVector
      // `Map.merge dropMissing preserveMissing (zipWithMatched ...)`: future parameters of a pool
      // not registered dropped, pools without future parameters kept
      pools <- ps0.future.toList.foldM(ps0.stakePools) { case (pools, (id, params)) =>
        pools.get(id) match
          case None => Right(pools)
          case Some(current) =>
            DijkstraPoolReap
              .adopt(current, params, next)
              .flatMap(blsKey =>
                Convert
                  .poolState(params, blsKey, current.deposit, current.delegators)
                  .bimap(TickFailure.Vocab(_), pools.updated(id, _))
              )
      }
    yield ps0.copy(
      vrfKeyHashes = PoolReap.removeOccurrences(ps0.vrfKeyHashes, superseded),
      stakePools = pools,
      future = Sorted.empty,
      blsKeyHashes = DijkstraPoolReap.releaseBls(ps0, Sorted.empty)
    )

  /** POOLUPDATE on a pool state, which Dijkstra's EPOCH gives it from its ledger state (`TRC ((),
    * epochState2 ^. esLStateL . lsCertStateL . certPStateL, eNo)`, `Dijkstra/Rules/Epoch.hs:267-269`,
    * cardano-ledger 7e72138b).
    */
  val sts: Sts[Unit, PState, EpochNo, TickFailure] =
    new Sts[Unit, PState, EpochNo, TickFailure]:
      def transition[F[_]: Monad](env: Unit, epoch: EpochNo)(using
          ask: Ask[F, Globals],
          st: Stateful[F, PState],
          failures: Raise[F, TickFailure]
      ): F[Unit] =
        Sts.modifyE[F, PState, TickFailure](step(epoch, _))
