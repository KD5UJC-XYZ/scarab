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
private[forge] final case class PreparedTxs[S] private (
    state: S,
    blockCapacity: TxMeasure,
    ebCapacity: EbMeasure,
    fill: PreparedTxs.Fill,
    private val cursor: PreparedTxs.Cursor
):
  import PreparedTxs.Fill
  import Capacity.fits

  def lastTicket: Long = PreparedTxs.number(cursor)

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
          // Reapplication may rematch the transaction into a different era. W49 retains `tz`
          // from its admission ticket when charging a survivor (ouroboros-consensus d6856cd1, PreparedTxs.hs:119–143).
          val keptTickets = kept.iterator.map(_.ticket).toSet
          copy(
            state = next,
            fill = prefix.iterator
              .filter(e => keptTickets(e.ticket))
              .foldLeft(fill)((at, e) => fillWith(at, e.measure)),
            cursor = PreparedTxs.examined(last)
          )
        }

private[forge] object PreparedTxs:
  opaque type Cursor = Long

  private def number(cursor: Cursor): Long = cursor
  private def examined(entry: Entry): Cursor = entry.ticket

  def apply[S](state: S, blockCapacity: TxMeasure, ebCapacity: EbMeasure): PreparedTxs[S] =
    new PreparedTxs(state, blockCapacity, ebCapacity, Fill.InBlock(TxMeasure.zero), 0L)

  /** What ends a preparation: the onset of its slot, or that what it was made for was replaced. */
  enum Boundary:
    case Slot, Replaced

  /** Follow new tickets until the slot's onset, which finishes the chunk in progress; discard the
    * whole selection if what it was made for is replaced (consensus d6856cd1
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
      pool.snapshot.flatMap { snapshot =>
        // The boundary must still be open after the tickets have been acquired. A later ticket
        // can only appear in a new snapshot, which checks the boundary again before applying it.
        boundary.flatMap {
          case Some(b)         => Async[F].pure(Right(ended(b, pt)))
          case None if pt.full => changed.map(b => Right(ended(b, pt)))
          case None =>
            val fresh = snapshot.after(pt.lastTicket).take(chunkSize)
            if fresh.nonEmpty then
              // A mutation between reading the pool and testing the boundary requires another
              // acquisition. An unchanged immutable snapshot places both decisions at the same
              // observation, including when the tip or clock moves backwards.
              pool.snapshot.flatMap { current =>
                if current eq snapshot then pt.extend(fresh)(extend).map(Left(_))
                else Async[F].pure(Left(pt))
              }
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
