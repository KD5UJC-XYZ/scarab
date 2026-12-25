// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.{IO, Poll}
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** A store that does what `underlying` does: the suites' stand-ins override what they change. No
  * other test implements [[LeiosStore]], so an operation added to it is added here alone.
  */
class ForwardingLeiosStore(underlying: LeiosStore[IO]) extends LeiosStore[IO]:
  def submit[R](write: LeiosWrite[R], poll: Poll[IO])(using
      Raise[IO, LeiosStoreError]
  ): IO[LeiosPromise[IO, R]] = underlying.submit(write, poll)
  def trySubmit[R](write: LeiosWrite[R])(using
      Raise[IO, LeiosStoreError]
  ): IO[LeiosSubmission[IO, R]] = underlying.trySubmit(write)
  def flush(using Raise[IO, LeiosStoreError]): IO[Unit] = underlying.flush
  def writerFailure: IO[LeiosStoreError] = underlying.writerFailure
  def lookupEbBody(point: EbPoint)(using Raise[IO, LeiosStoreError]): IO[Option[Bytes]] =
    underlying.lookupEbBody(point)
  def lookupEbClosure(point: EbPoint)(using
      Raise[IO, LeiosStoreError]
  ): IO[Option[Vector[(LeiosTxHash, Bytes)]]] = underlying.lookupEbClosure(point)
  def batchRetrieveTxs(point: EbPoint, offsets: SortedSet[Int])(using
      Raise[IO, LeiosStoreError]
  ): IO[SortedMap[Int, Bytes]] = underlying.batchRetrieveTxs(point, offsets)
  def foldTxBatches[S](point: EbPoint, batches: Vector[SortedSet[Int]], zero: S)(
      step: (S, SortedMap[Int, Bytes]) => IO[S]
  )(using Raise[IO, LeiosStoreError]): IO[S] = underlying.foldTxBatches(point, batches, zero)(step)
  def scanEbPoints(using Raise[IO, LeiosStoreError]): IO[Vector[EbPoint]] = underlying.scanEbPoints
  def scanCompleteEbClosuresNotOlderThanSlot(slot: Word64)(using
      Raise[IO, LeiosStoreError]
  ): IO[Vector[EbPoint]] = underlying.scanCompleteEbClosuresNotOlderThanSlot(slot)
  def garbageCollect(using Raise[IO, LeiosStoreError]): IO[Unit] = underlying.garbageCollect
  def promoteToImmutable(slot: Word64, points: Vector[EbPoint])(using
      Raise[IO, LeiosStoreError]
  ): IO[Unit] = underlying.promoteToImmutable(slot, points)
  def truncateImmutable(slot: Word64)(using Raise[IO, LeiosStoreError]): IO[Unit] =
    underlying.truncateImmutable(slot)
  def isImmutable(point: EbPoint)(using Raise[IO, LeiosStoreError]): IO[Boolean] =
    underlying.isImmutable(point)
  def chainMark(using Raise[IO, LeiosStoreError]): IO[LeiosStore.ChainMark] = underlying.chainMark
  def markChain(mark: LeiosStore.ChainMark)(using Raise[IO, LeiosStoreError]): IO[Unit] =
    underlying.markChain(mark)

/** `store`, on whose writer `committed` runs once a write has committed and before anything is read
  * for its answer, and which tells `accepted` of each write in its writer's queue.
  */
final class InterruptedLeiosStore(
    store: RocksLeiosStore[IO],
    committed: Raise[IO, LeiosStoreError] ?=> IO[Unit] = IO.unit,
    accepted: IO[Unit] = IO.unit
) extends ForwardingLeiosStore(store):
  override def submit[R](write: LeiosWrite[R], poll: Poll[IO])(using
      Raise[IO, LeiosStoreError]
  ): IO[LeiosPromise[IO, R]] = store.submitThen(write, poll)(committed) <* accepted

/** A store that accepts every write at once, and lands each as `landing` does: `land` is the write
  * `underlying` makes of it. A write lands as its promise is awaited, which its receipt task does
  * once.
  */
abstract class LandingLeiosStore(underlying: LeiosStore[IO])
    extends ForwardingLeiosStore(underlying):
  def landing[R](write: LeiosWrite[R])(land: IO[R])(using Raise[IO, LeiosStoreError]): IO[R]

  override def submit[R](write: LeiosWrite[R], poll: Poll[IO])(using
      Raise[IO, LeiosStoreError]
  ): IO[LeiosPromise[IO, R]] = IO.pure(accepted(write))

  override def trySubmit[R](write: LeiosWrite[R])(using
      Raise[IO, LeiosStoreError]
  ): IO[LeiosSubmission[IO, R]] = IO.pure(LeiosSubmission.Accepted(accepted(write)))

  private def accepted[R](write: LeiosWrite[R]): LeiosPromise[IO, R] =
    LeiosPromise(
      Handle
        .allow[LeiosStoreError](
          landing(write)(underlying.write(write)).map(_.asRight[LeiosStoreError])
        )
        .rescue(e => IO.pure(e.asLeft[R]))
    )

/** A store none of whose operations is expected: each fails the test, saying `why`, but those a
  * stand-in overrides.
  */
class UnexpectedLeiosStore(why: String) extends LeiosStore[IO]:
  private def unexpected[A]: IO[A] = IO.raiseError(new AssertionError(why))
  def submit[R](write: LeiosWrite[R], poll: Poll[IO])(using
      Raise[IO, LeiosStoreError]
  ): IO[LeiosPromise[IO, R]] = unexpected
  def trySubmit[R](write: LeiosWrite[R])(using
      Raise[IO, LeiosStoreError]
  ): IO[LeiosSubmission[IO, R]] = unexpected
  def flush(using Raise[IO, LeiosStoreError]): IO[Unit] = unexpected
  // waited for from the open on, and nothing is ever written
  def writerFailure: IO[LeiosStoreError] = IO.never
  def lookupEbBody(point: EbPoint)(using Raise[IO, LeiosStoreError]): IO[Option[Bytes]] =
    unexpected
  def lookupEbClosure(point: EbPoint)(using
      Raise[IO, LeiosStoreError]
  ): IO[Option[Vector[(LeiosTxHash, Bytes)]]] = unexpected
  def batchRetrieveTxs(point: EbPoint, offsets: SortedSet[Int])(using
      Raise[IO, LeiosStoreError]
  ): IO[SortedMap[Int, Bytes]] = unexpected
  def foldTxBatches[S](point: EbPoint, batches: Vector[SortedSet[Int]], zero: S)(
      step: (S, SortedMap[Int, Bytes]) => IO[S]
  )(using Raise[IO, LeiosStoreError]): IO[S] = unexpected
  def scanEbPoints(using Raise[IO, LeiosStoreError]): IO[Vector[EbPoint]] = unexpected
  def scanCompleteEbClosuresNotOlderThanSlot(slot: Word64)(using
      Raise[IO, LeiosStoreError]
  ): IO[Vector[EbPoint]] = unexpected
  def garbageCollect(using Raise[IO, LeiosStoreError]): IO[Unit] = unexpected
  def promoteToImmutable(slot: Word64, points: Vector[EbPoint])(using
      Raise[IO, LeiosStoreError]
  ): IO[Unit] = unexpected
  def truncateImmutable(slot: Word64)(using Raise[IO, LeiosStoreError]): IO[Unit] =
    unexpected
  def isImmutable(point: EbPoint)(using Raise[IO, LeiosStoreError]): IO[Boolean] = unexpected
  def chainMark(using Raise[IO, LeiosStoreError]): IO[LeiosStore.ChainMark] = unexpected
  def markChain(mark: LeiosStore.ChainMark)(using Raise[IO, LeiosStoreError]): IO[Unit] =
    unexpected
