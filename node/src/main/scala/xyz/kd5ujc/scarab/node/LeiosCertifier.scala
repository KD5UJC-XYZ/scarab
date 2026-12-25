// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.Sync
import cats.mtl.Raise
import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.consensus.state.MirrorState
import xyz.kd5ujc.scarab.crypto.bls.{Certificate, RbHash}
import xyz.kd5ujc.scarab.ledger.{ChainError, NodeError, StorageError}
import xyz.kd5ujc.scarab.ledger.era.rules.DijkstraClosure
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, NewEpochState, SlotNo, UtxoTables}
import xyz.kd5ujc.scarab.node.forge.LeiosCertifying
import xyz.kd5ujc.scarab.protocol.EbPoint
import xyz.kd5ujc.scarab.storage.{LeiosStore, UtxoReadView, UtxoStore}

/** The node's [[LeiosCertifying]]: its endorser-block store, its vote state (`queryCert`), and the
  * certified closure applied as block application applies it ([[MirrorDijkstra.closedForForging]]),
  * the stored outputs it reads fetched from `utxoStore` first (`readTables` of the forker at the
  * parent, ouroboros-consensus 2416493b `NodeKernel/Forge.hs:761, 833`). A closure is held if the
  * store holds the body and the closure, the reads the reference's forge takes (`lookupClosure`,
  * `NodeKernel/Forge.hs:716-720`, ouroboros-consensus ee9649b0).
  */
object LeiosCertifier:
  def apply[F[_]: Sync](
      store: LeiosStore[F],
      certificates: RbHash => F[Option[Certificate]],
      utxoStore: Option[UtxoReadView[F]],
      env: (MirrorState, BigInt) => MirrorDijkstra.Env
  ): LeiosCertifying[F, MirrorState] = new LeiosCertifying[F, MirrorState]:
    def closure(point: EbPoint)(using
        Raise[F, StorageError]
    ): F[Option[LeiosCertifying.HeldClosure]] =
      (
        store.lookupEbBody(point)(using LeiosStorage.lifted[F]),
        store.lookupEbClosure(point)(using LeiosStorage.lifted[F])
      ).mapN((_, _).mapN(LeiosCertifying.HeldClosure(point, _, _)))

    def certificate(rbHash: RbHash): F[Option[Certificate]] = certificates(rbHash)

    def closed(
        chain: MirrorState,
        tip: Option[BlockRef],
        parent: NewEpochState[Dijkstra],
        held: LeiosCertifying.HeldClosure,
        slot: BigInt
    )(using Raise[F, StorageError]): F[Either[NodeError, NewEpochState[Dijkstra]]] =
      val resolving = Sync[F].delay(
        DijkstraClosure.resolveEndorserBlock(
          held.point.hash,
          Some(held.references),
          Some(held.transactions),
          env(chain, slot).globals.ledger.referenceBuild
        )
      )
      val ls = parent.es.ls
      resolving.flatMap { resolved =>
        val reads = resolved.fold(_ => Set.empty, eb => MirrorDijkstra.inputs(eb.transactions))
        UtxoStore.complete(utxoStore, ls.utxo.utxo.utxo, reads).flatMap { utxo =>
          val read = parent.copy[Dijkstra](es =
            parent.es
              .copy[Dijkstra](ls = ls.copy[Dijkstra](utxo = ls.utxo.copy(utxo = UtxoTables(utxo))))
          )
          tip
            .traverse(t =>
              SlotNo.fromBigInt(t.slot).leftMap(e => ChainError.StateOutOfRange(slot, e))
            )
            .fold(
              e => Sync[F].pure(Left(e)),
              tipSlot =>
                Sync[F].blocking(
                  MirrorDijkstra
                    .closedForForging(env(chain, slot), held.point, resolved, read, tipSlot)
                )
            )
        }
      }
