// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.effect.{IO, Poll, Ref}
import cats.mtl.Raise
import cats.syntax.all.*
import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.protocol.EbPoint
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{
  BodyWriteReceipt,
  LeiosPromise,
  LeiosStoreError,
  LeiosSubmission,
  LeiosWrite,
  TxWriteReceipt,
  UnexpectedLeiosStore
}

/** A writer that keeps which offsets each point holds and nothing else, for the cases run in
  * simulated time: every write is accepted at once, `accepting` told of it first, and lands once
  * `landing` lets it. Nothing is held at the start. Of the offsets a point holds, a body's receipt
  * confirms those `confirming` leaves. At a point promotion `passed` over there is no body: nothing
  * lands there.
  */
final class MemoryLeiosWriter private (
    held: Ref[IO, Map[EbPoint, SortedSet[Int]]],
    written: Ref[IO, Vector[MemoryLeiosWriter.Write]],
    accepting: MemoryLeiosWriter.Write => IO[Unit],
    landing: MemoryLeiosWriter.Write => IO[Unit],
    confirming: SortedSet[Int] => SortedSet[Int],
    passed: EbPoint => Boolean
) extends UnexpectedLeiosStore("not a write"):
  import MemoryLeiosWriter.Write

  /** The writes accepted, in order. */
  def writes: IO[Vector[Write]] = written.get

  private def add(point: EbPoint, offsets: SortedSet[Int]): IO[SortedSet[Int]] =
    held.updateAndGet(_.updatedWith(point)(_.fold(offsets)(_ ++ offsets).some)).map(_(point))

  private def accepted[R](write: LeiosWrite[R]): IO[LeiosPromise[IO, R]] =
    def told(kind: Write, land: IO[R]): IO[LeiosPromise[IO, R]] =
      written.update(_ :+ kind) *> accepting(kind).as(
        LeiosPromise((landing(kind) *> land).map(_.asRight))
      )
    write match
      case LeiosWrite.EbBody(point, _, _, txs) =>
        told(
          Write.Body(point),
          if passed(point) then IO.pure(BodyWriteReceipt.BodyUnavailable)
          else add(point, txs.keySet).map(held => BodyWriteReceipt.BodyPresent(confirming(held)))
        )
      case LeiosWrite.EbBodyOffsets(point, _, _, txs) =>
        told(
          Write.Body(point),
          if passed(point) then IO.pure(SortedSet.empty[Int])
          else add(point, txs.keySet).map(confirming)
        )
      case LeiosWrite.Txs(point, txs) =>
        told(
          Write.Txs(point, txs.keySet),
          if passed(point) then IO.pure(TxWriteReceipt.BodyUnavailable)
          else add(point, txs.keySet).as(TxWriteReceipt.BodyPresent(txs.keySet, SortedSet.empty))
        )
      case LeiosWrite.TxsLanded(point, txs) =>
        told(Write.Txs(point, txs.keySet), add(point, txs.keySet).void.unlessA(passed(point)))

  override def scanCompleteEbClosuresNotOlderThanSlot(slot: Word64)(using
      Raise[IO, LeiosStoreError]
  ): IO[Vector[EbPoint]] = IO.pure(Vector.empty)

  override def submit[R](write: LeiosWrite[R], poll: Poll[IO])(using
      Raise[IO, LeiosStoreError]
  ): IO[LeiosPromise[IO, R]] = accepted(write)

  override def trySubmit[R](write: LeiosWrite[R])(using
      Raise[IO, LeiosStoreError]
  ): IO[LeiosSubmission[IO, R]] = accepted(write).map(LeiosSubmission.Accepted(_))

object MemoryLeiosWriter:
  enum Write derives CanEqual:
    case Body(point: EbPoint)
    case Txs(point: EbPoint, offsets: SortedSet[Int])

  def create(
      accepting: Write => IO[Unit] = _ => IO.unit,
      landing: Write => IO[Unit] = _ => IO.unit,
      confirming: SortedSet[Int] => SortedSet[Int] = identity,
      passed: EbPoint => Boolean = _ => false
  ): IO[MemoryLeiosWriter] =
    (IO.ref(Map.empty[EbPoint, SortedSet[Int]]), IO.ref(Vector.empty[Write]))
      .mapN(new MemoryLeiosWriter(_, _, accepting, landing, confirming, passed))
