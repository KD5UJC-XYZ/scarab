// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.Monad
import cats.mtl.{Ask, Raise, Stateful}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.protocol.DijkstraNotYet

/** Dijkstra's POOLREAP (cardano-ledger 7e72138b `Dijkstra/Rules/PoolReap.hs:96-220`,
  * `poolReapTransition`): Shelley's rule ([[PoolReap.step]]), but for which pools' future
  * parameters take effect, for how the VRF and BLS key hashes are released and for the voting key a
  * pool holds when its future parameters take effect.
  *
  * Only the pools that retire at the epoch adopt their future parameters here, right before they
  * retire (`retiringFutureParams`, `:120-142`); every other pool's stay pending, with the key
  * hashes they hold, until POOLUPDATE adopts them after SNAP ([[DijkstraPoolUpdate]]).
  *
  * Every pool releases one reference to each hash it stops using, the active hash of a retiring
  * pool whose future parameters switch to another as well as a retiring pool's (`releasedKeys
  * spsVrf sppVrf`, each `removeVRFKeyHashOccurrence`, `:106-118, 156-160`), so a hash two pools
  * share keeps the other's reference; Shelley's removes a superseded hash whatever its count. The
  * BLS key hashes pools stop using in the same way are removed from the set (`:161-167`).
  *
  * A pool whose future parameters take effect holds the voting key they carry, keeping its
  * registration epoch when it is the key it already holds, and none when they carry none
  * (`mkStakePoolState e (currentState ^. spsBlsKeyL)`, `:130-138`; `State/StakePool.hs:314-348`);
  * Shelley's passes `SNothing` for the key the pool holds. Dijkstra's state is of the Leios build's
  * layout: a pool's state or parameters of the 11.1 layout are not held
  * ([[DijkstraNotYet.LedgerState]]), as in Dijkstra's SNAP ([[DijkstraSnap]]).
  */
object DijkstraPoolReap:
  /** One occurrence of each superseded and each retired pool's hash. */
  val release: PoolReap.Release = (counts, superseded, retired) =>
    PoolReap.removeOccurrences(counts, superseded ++ retired)

  /** `blsKeyHashes` (`Dijkstra/Rules/PoolReap.hs:161-167`, cardano-ledger 7e72138b): the set before
    * the reap without `releasedKeys` of the BLS key hashes (`:106-118`): the active key's of each
    * pool whose future parameters in `ps0` carry another or none, and of each retiring pool its key
    * once its future parameters took effect, those of the pools that hold one. POOLREAP gives it
    * the retiring pools' future parameters alone ([[step]]), POOLUPDATE every other pool's and no
    * retiring pool ([[DijkstraPoolUpdate]]).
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

  /** `poolReapTransition` (`Dijkstra/Rules/PoolReap.hs:96-220`, cardano-ledger 7e72138b): Shelley's
    * step ([[PoolReap.step]]) on the future parameters of the pools retiring at `epoch` alone
    * (`retiringFutureParams = Map.restrictKeys (ps0 ^. psFutureStakePoolParamsL) retired`,
    * `:120-121`, `retired` from the retirements before the reap, `:147-148`), which adopts and
    * retires them; the future parameters of every other pool are left as they were (`(ps0 ^.
    * psFutureStakePoolParamsL) `Map.withoutKeys` retired`, `:141`).
    */
  def step(
      epoch: EpochNo,
      st: PoolreapState[Dijkstra]
  ): Either[TickFailure, PoolreapState[Dijkstra]] =
    given ShelleyBasedEra[Dijkstra] = ShelleyBasedEra.SDijkstra
    val ls0 = LedgerState[Dijkstra](st.cert, st.utxo, None)
    val ps0 = EraLedger.pState(ls0)
    val retired = ps0.retiring.iterator.collect { case (id, e) if e == epoch => id }.toSet
    val (retiringFuture, pending) = ps0.future.partition((id, _) => retired(id))
    val onRetiring =
      st.copy(cert = EraLedger.withPState(ls0, ps0.copy(future = retiringFuture)).cert)
    PoolReap.step(epoch, onRetiring, release, adopt, releaseBls).map { reaped =>
      val ls = LedgerState[Dijkstra](reaped.cert, reaped.utxo, None)
      reaped.copy(cert = EraLedger.withPState(ls, EraLedger.pState(ls).copy(future = pending)).cert)
    }

  val sts: Sts[Unit, PoolreapState[Dijkstra], EpochNo, TickFailure] =
    new Sts[Unit, PoolreapState[Dijkstra], EpochNo, TickFailure]:
      def transition[F[_]: Monad](env: Unit, epoch: EpochNo)(using
          ask: Ask[F, Globals],
          st: Stateful[F, PoolreapState[Dijkstra]],
          failures: Raise[F, TickFailure]
      ): F[Unit] =
        Sts.modifyE[F, PoolreapState[Dijkstra], TickFailure](step(epoch, _))
