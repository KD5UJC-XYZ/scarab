// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.Monad
import cats.mtl.{Ask, Raise, Stateful}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.protocol.DijkstraNotYet

/** Dijkstra's POOLREAP (cardano-ledger 2db03976 `Dijkstra/Rules/PoolReap.hs:104-222`,
  * `poolReapTransition`): Shelley's rule ([[PoolReap.step]]), but for how the VRF and BLS key
  * hashes are released and for the voting key a pool holds when its future parameters take effect.
  *
  * Every pool releases one reference to each hash it stops using, the active hash of a pool whose
  * future parameters switch to another as well as a retiring pool's (`releasedKeys spsVrf sppVrf`,
  * each `removeVRFKeyHashOccurrence`, `:108-126, 159-165`), so a hash two pools share keeps the
  * other's reference; Shelley's removes a superseded hash whatever its count. The BLS key hashes
  * pools stop using in the same way are removed from the set (`:166-172`, 0d3d706b8, 75ec904d6).
  *
  * A pool whose future parameters take effect holds the voting key they carry, keeping its
  * registration epoch when it is the key it already holds, and none when they carry none
  * (`mkStakePoolState e (currentState ^. spsBlsKeyL)`, `:122-141`; `State/StakePool.hs:288-320`);
  * Shelley's passes `SNothing` for the key the pool holds. Dijkstra's state is of the Leios build's
  * layout: a pool's state or parameters of the 11.1 layout are not held
  * ([[DijkstraNotYet.LedgerState]]), as in Dijkstra's SNAP ([[DijkstraSnap]]).
  */
object DijkstraPoolReap:
  /** One occurrence of each superseded and each retired pool's hash. */
  val release: PoolReap.Release = (counts, superseded, retired) =>
    PoolReap.removeOccurrences(counts, superseded ++ retired)

  /** `blsKeyHashes` (`Dijkstra/Rules/PoolReap.hs:166-172`, cardano-ledger 2db03976): the set before
    * the reap without `releasedKeys` of the BLS key hashes (`:108-126`): the active key's of each
    * pool whose future parameters carry another or none, and of each retiring pool its key once its
    * future parameters took effect, those of the pools that hold one.
    */
  val releaseBls: PoolReap.ReleaseBls = (ps0, retiring) =>
    def active(s: StakePoolState): Option[BlsVerKeyHash] = s.blsKey match
      case PoolBlsKey.Leios(key) => key.map(k => BlsKey.hashKey(k.key))
      case PoolBlsKey.Node11_1   => None
    def future(p: StakePoolParams): Option[BlsVerKeyHash] = p.blsKey match
      case PoolParamsBlsKey.Leios(key) => key.map(BlsKey.hash)
      case PoolParamsBlsKey.Node11_1   => None
    val superseded = ps0.stakePools.iterator.flatMap((id, sps) =>
      ps0.future.get(id).map(future).filter(_ != active(sps)).map(_ => active(sps))
    )
    val released = (superseded ++ retiring.valuesIterator.map(active)).flatten
    ps0.blsKeyHashes -- released

  /** `registerBlsKey <$> sppBlsKey futureParams` of `mkStakePoolState e (currentState ^.
    * spsBlsKeyL)` ([[BlsKeyState.register]]).
    */
  val adopt: PoolReap.Adopt = (current, params, epoch) =>
    (current.blsKey, params.blsKey) match
      case (PoolBlsKey.Leios(held), PoolParamsBlsKey.Leios(key)) =>
        Right(PoolBlsKey.Leios(key.map(BlsKeyState.register(epoch, held))))
      case (PoolBlsKey.Node11_1, _) | (_, PoolParamsBlsKey.Node11_1) =>
        Left(TickFailure.NotYet(DijkstraNotYet.LedgerState))

  val sts: Sts[Unit, PoolreapState[Dijkstra], EpochNo, TickFailure] =
    new Sts[Unit, PoolreapState[Dijkstra], EpochNo, TickFailure]:
      def transition[F[_]: Monad](env: Unit, epoch: EpochNo)(using
          ask: Ask[F, Globals],
          st: Stateful[F, PoolreapState[Dijkstra]],
          failures: Raise[F, TickFailure]
      ): F[Unit] =
        given ShelleyBasedEra[Dijkstra] = ShelleyBasedEra.SDijkstra
        Sts.modifyE[F, PoolreapState[Dijkstra], TickFailure](
          PoolReap.step(epoch, _, release, adopt, releaseBls)
        )
