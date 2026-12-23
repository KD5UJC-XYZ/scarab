// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.IO
import cats.mtl.Raise
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.EbPoint

/** The writes of a Leios store as the suites make most of them: submitted, and their receipt waited
  * for.
  */
extension (store: LeiosStore[IO])
  def write[R](write: LeiosWrite[R])(using Raise[IO, LeiosStoreError]): IO[R] =
    IO.uncancelable(poll => store.submit(write, poll).flatMap(promise => poll(promise.await)))

  def writeEbBody(
      point: EbPoint,
      body: LeiosEb,
      fills: Vector[LocalFill],
      txs: SortedMap[Int, Bytes]
  )(using Raise[IO, LeiosStoreError]): IO[BodyWriteReceipt] =
    store.write(LeiosWrite.EbBody(point, body, fills, txs))

  def writeTxs(point: EbPoint, txs: SortedMap[Int, Bytes])(using
      Raise[IO, LeiosStoreError]
  ): IO[TxWriteReceipt] = store.write(LeiosWrite.Txs(point, txs))

extension (store: RocksLeiosStore[IO])
  /** [[write]], running `committed` on the store's writer once the write has and before its receipt
    * is read.
    */
  def writeThen[R](write: LeiosWrite[R])(committed: IO[Unit])(using
      Raise[IO, LeiosStoreError]
  ): IO[R] =
    IO.uncancelable(poll =>
      store.submitThen(write, poll)(committed).flatMap(promise => poll(promise.await))
    )
