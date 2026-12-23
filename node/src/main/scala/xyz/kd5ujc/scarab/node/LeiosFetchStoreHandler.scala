// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.Async
import cats.mtl.{Handle, Raise}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.fetch.TxOffsets
import xyz.kd5ujc.scarab.network.{LeiosFetchRequestHandler, NetworkError}
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosFetchRefusal, TxBitmaps}
import xyz.kd5ujc.scarab.storage.{LeiosStore, LeiosStoreError}

/** The LeiosFetch server's answers, from the node's endorser-block store (`serveEb` and `serveTxs`,
  * `Ouroboros/Consensus/Network/NodeToNode/LeiosFetch.hs:114-153` of ouroboros-consensus d6856cd1).
  * A body is answered with the bytes the store holds, as they arrived, never decoded. Transactions
  * are answered ascending by offset; the store must hold every offset asked for, or the request
  * named what this node never offered, and the refusal names the ones it lacks.
  */
object LeiosFetchStoreHandler:
  def apply[F[_]](store: LeiosStore[F])(using F: Async[F]): LeiosFetchRequestHandler[F] =
    new LeiosFetchRequestHandler[F]:
      def block(point: EbPoint)(using Raise[F, NetworkError]): F[Bytes] =
        stored(store.lookupEbBody(point)).flatMap {
          case None        => refused(LeiosFetchRefusal.UnknownBlockRequested(point))
          case Some(bytes) => F.pure(bytes)
        }

      def blockTxs(point: EbPoint, bitmaps: TxBitmaps)(using
          Raise[F, NetworkError]
      ): F[Vector[Bytes]] =
        val offsets = SortedSet.from(
          TxOffsets.bitmapOffsets(
            bitmaps.windows.map((w, m) => (w.toInt, m.toBigInt.longValue))
          )
        )
        stored(store.batchRetrieveTxs(point, offsets)).flatMap { held =>
          val missing = offsets.diff(held.keySet)
          if missing.isEmpty then F.pure(held.values.toVector)
          else refused(LeiosFetchRefusal.UnknownTxsRequested(point, missing.toVector))
        }

      private def stored[A](
          read: Raise[F, LeiosStoreError] ?=> F[A]
      )(using Raise[F, NetworkError]): F[A] =
        Handle
          .allow[LeiosStoreError](read)
          .rescue(e => refused[F, A](LeiosFetchRefusal.Store(e)))

  private def refused[F[_], A](refusal: LeiosFetchRefusal)(using Raise[F, NetworkError]): F[A] =
    NetworkError.LeiosFetchRefused(refusal).raise[F, A]
