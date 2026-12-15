// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.IO
import cats.mtl.Raise
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** A store that does what `underlying` does: the suites' stand-ins override what they change. No
  * other test implements [[LeiosStore]], so an operation added to it is added here alone.
  */
class ForwardingLeiosStore(underlying: LeiosStore[IO]) extends LeiosStore[IO]:
  def writeEbBody(
      point: EbPoint,
      body: LeiosEb,
      fills: Vector[LocalFill],
      txs: SortedMap[Int, Bytes]
  )(using Raise[IO, LeiosStoreError]): IO[SortedSet[Int]] =
    underlying.writeEbBody(point, body, fills, txs)
  def writeTxs(point: EbPoint, txs: SortedMap[Int, Bytes])(using
      Raise[IO, LeiosStoreError]
  ): IO[Unit] = underlying.writeTxs(point, txs)
  def lookupEbBody(point: EbPoint)(using Raise[IO, LeiosStoreError]): IO[Option[Bytes]] =
    underlying.lookupEbBody(point)
  def lookupEbClosure(point: EbPoint)(using
      Raise[IO, LeiosStoreError]
  ): IO[Option[Vector[(LeiosTxHash, Bytes)]]] = underlying.lookupEbClosure(point)
  def lookupDownloadedEbClosure(point: EbPoint)(using
      Raise[IO, LeiosStoreError]
  ): IO[Option[Vector[(LeiosTxHash, Bytes)]]] = underlying.lookupDownloadedEbClosure(point)
  def batchRetrieveTxs(point: EbPoint, offsets: SortedSet[Int])(using
      Raise[IO, LeiosStoreError]
  ): IO[SortedMap[Int, Bytes]] = underlying.batchRetrieveTxs(point, offsets)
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

/** A store none of whose operations is expected: each fails the test, saying `why`, but those a
  * stand-in overrides.
  */
class UnexpectedLeiosStore(why: String) extends LeiosStore[IO]:
  private def unexpected[A]: IO[A] = IO.raiseError(new AssertionError(why))
  def writeEbBody(
      point: EbPoint,
      body: LeiosEb,
      fills: Vector[LocalFill],
      txs: SortedMap[Int, Bytes]
  )(using Raise[IO, LeiosStoreError]): IO[SortedSet[Int]] = unexpected
  def writeTxs(point: EbPoint, txs: SortedMap[Int, Bytes])(using
      Raise[IO, LeiosStoreError]
  ): IO[Unit] = unexpected
  def lookupEbBody(point: EbPoint)(using Raise[IO, LeiosStoreError]): IO[Option[Bytes]] =
    unexpected
  def lookupEbClosure(point: EbPoint)(using
      Raise[IO, LeiosStoreError]
  ): IO[Option[Vector[(LeiosTxHash, Bytes)]]] = unexpected
  def lookupDownloadedEbClosure(point: EbPoint)(using
      Raise[IO, LeiosStoreError]
  ): IO[Option[Vector[(LeiosTxHash, Bytes)]]] = unexpected
  def batchRetrieveTxs(point: EbPoint, offsets: SortedSet[Int])(using
      Raise[IO, LeiosStoreError]
  ): IO[SortedMap[Int, Bytes]] = unexpected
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
