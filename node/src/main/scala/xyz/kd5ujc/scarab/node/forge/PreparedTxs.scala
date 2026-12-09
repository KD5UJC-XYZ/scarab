// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.Monad
import cats.effect.Async
import cats.syntax.all.*
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure
import xyz.kd5ujc.scarab.node.mempool.{Capacity, EbMeasure, Entry, Mempool}

/** Incremental transaction selection for one target slot and predecessor (ouroboros-consensus
  * d6856cd1 `Mempool/PreparedTxs.hs:49-168`).
  */
private[forge] final case class PreparedTxs[S](
    state: S,
    blockCapacity: TxMeasure,
    ebCapacity: EbMeasure,
    fill: PreparedTxs.Fill = PreparedTxs.Fill.InBlock(TxMeasure.zero),
    lastTicket: Long = 0L
):
  import PreparedTxs.Fill
  import Capacity.fits

  def full: Boolean = fill == Fill.Full

  private def fillWith(position: Fill, measure: TxMeasure): Fill =
    position match
      case Fill.InBlock(used) =>
        val added = used + measure
        if added.fits(blockCapacity) then Fill.InBlock(added)
        else fillWith(Fill.InEb(EbMeasure.zero), measure)
      case Fill.InEb(used) =>
        val added = used + EbMeasure.of(measure)
        if added.within(ebCapacity) then Fill.InEb(added) else Fill.Full
      case Fill.Full => Fill.Full

  /** Try only the prefix that would fit if every transaction applied. If some fail, the unused room
    * is available to the next call. The cursor includes failed transactions.
    */
  def extend[F[_]: Monad](entries: Vector[Entry])(
      reapply: (S, Vector[Entry]) => F[(S, Vector[Entry])]
  ): F[PreparedTxs[S]] =
    val fresh = entries.dropWhile(_.ticket <= lastTicket)
    val fitting = fresh.iterator
      .scanLeft(fill)((at, entry) => fillWith(at, entry.measure))
      .drop(1)
      .takeWhile(_ != Fill.Full)
      .length
    val prefix = fresh.take(fitting)
    prefix.lastOption match
      case None =>
        Monad[F].pure(if fresh.isEmpty then this else copy(fill = Fill.Full))
      case Some(last) =>
        reapply(state, prefix).map { (next, kept) =>
          copy(
            state = next,
            fill = kept.foldLeft(fill)((at, e) => fillWith(at, e.measure)),
            lastTicket = last.ticket
          )
        }

private[forge] object PreparedTxs:
  enum Boundary:
    case Slot, Tip

  /** Follow new tickets while the predecessor stays selected. Finish the chunk in progress at slot
    * onset. Discard the whole selection on a predecessor change (consensus d6856cd1
    * NodeKernel/Forge.hs:449-480).
    */
  def collect[F[_]: Async, S](
      initial: PreparedTxs[S],
      pool: Mempool[F],
      boundary: F[Option[Boundary]],
      changed: F[Boundary]
  )(extend: (S, Vector[Entry]) => F[(S, Vector[Entry])]): F[Option[PreparedTxs[S]]] =
    def ended(b: Boundary, pt: PreparedTxs[S]) = Option.when(b == Boundary.Slot)(pt)
    initial.tailRecM[F, Option[PreparedTxs[S]]] { pt =>
      boundary.flatMap {
        case Some(b)         => Async[F].pure(Right(ended(b, pt)))
        case None if pt.full => changed.map(b => Right(ended(b, pt)))
        case None =>
          pool.snapshot.flatMap { snapshot =>
            val fresh = snapshot.after(pt.lastTicket).take(chunkSize)
            if fresh.nonEmpty then pt.extend(fresh)(extend).map(Left(_))
            else
              Async[F].race(changed, pool.awaitChange(_ eq snapshot)).map {
                case Left(b)  => Right(ended(b, pt))
                case Right(_) => Left(pt)
              }
          }
      }
    }

  enum Fill:
    case InBlock(used: TxMeasure)
    case InEb(used: EbMeasure)
    case Full

  /** The last started chunk finishes at slot onset (`chunkSize`, ouroboros-consensus d6856cd1
    * `NodeKernel/Forge.hs:495-498`).
    */
  val chunkSize: Int = 256
