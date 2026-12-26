// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.Async
import cats.mtl.{Handle, Raise}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.fetch.{FetchConfig, TxOffsets}
import xyz.kd5ujc.scarab.network.{LeiosFetchRequestHandler, NetworkError}
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosFetchRefusal, TxBitmaps}
import xyz.kd5ujc.scarab.storage.{LeiosStore, LeiosStoreError}

/** The LeiosFetch server's answers, from the node's endorser-block store (`serveEb` and `serveTxs`,
  * `Ouroboros/Consensus/Network/NodeToNode/LeiosFetch.hs:114-153` of ouroboros-consensus d6856cd1).
  * A body is answered with the bytes the store holds, as they arrived, never decoded. Transactions
  * are answered ascending by offset; the store must hold every offset asked for, or the request
  * named what this node never offered, and the refusal names the ones it lacks.
  *
  * Transactions are read [[LeiosFetchStoreHandler.ReadWindow]] offsets at a time, all through one
  * read of the store ([[LeiosStore.foldTxBatches]]), and a request whose transactions pass
  * [[FetchConfig.MaxLeiosTxsRequestBytesSize]], the most the reference's client asks for in one
  * request, is refused once the reads pass it: a request holds at most that many bytes and one
  * window in memory. The reference's server reads and answers any request whole (approved
  * deviation, decisions register, 2026-12-25, #1968).
  */
object LeiosFetchStoreHandler:
  /** The offsets read at once: one bitmap window's. */
  val ReadWindow: Int = 64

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
        val bound = FetchConfig.MaxLeiosTxsRequestBytesSize.toLong
        stored(
          store.foldTxBatches(point, offsets.grouped(ReadWindow).toVector, Held.empty) {
            (held, read) =>
              val following = held.add(read)
              if following.bytes > bound then
                refused[F, Held](LeiosFetchRefusal.TxsRequestTooLarge(point, bound))
              else F.pure(following)
          }
        )
          .flatMap { held =>
            val missing = offsets.diff(held.txs.keySet)
            if missing.isEmpty then F.pure(held.txs.values.toVector)
            else refused(LeiosFetchRefusal.UnknownTxsRequested(point, missing.toVector))
          }

      private def stored[A](
          read: Raise[F, LeiosStoreError] ?=> F[A]
      )(using Raise[F, NetworkError]): F[A] =
        Handle
          .allow[LeiosStoreError](read)
          .rescue(e => refused[F, A](LeiosFetchRefusal.Store(e)))

  /** The transactions read so far and their bytes. */
  private final case class Held(txs: SortedMap[Int, Bytes], bytes: Long):
    def add(read: SortedMap[Int, Bytes]): Held =
      Held(txs ++ read, bytes + read.values.foldLeft(0L)(_ + _.size))

  private object Held:
    val empty: Held = Held(SortedMap.empty, 0L)

  private def refused[F[_], A](refusal: LeiosFetchRefusal)(using Raise[F, NetworkError]): F[A] =
    NetworkError.LeiosFetchRefused(refusal).raise[F, A]
