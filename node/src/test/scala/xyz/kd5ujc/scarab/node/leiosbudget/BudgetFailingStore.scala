// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosbudget

import cats.effect.{IO, Poll}
import cats.mtl.Raise
import cats.syntax.all.*
import xyz.kd5ujc.scarab.protocol.EbPoint
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{LeiosPromise, LeiosStoreError, LeiosWrite, UnexpectedLeiosStore}

/** A store that holds nothing, whose writes are accepted and land as `error`. */
final class BudgetFailingStore(error: LeiosStoreError) extends UnexpectedLeiosStore("not a write"):
  override def scanCompleteEbClosuresNotOlderThanSlot(slot: Word64)(using
      Raise[IO, LeiosStoreError]
  ): IO[Vector[EbPoint]] = IO.pure(Vector.empty)
  override def submit[R](write: LeiosWrite[R], poll: Poll[IO])(using
      Raise[IO, LeiosStoreError]
  ): IO[LeiosPromise[IO, R]] = IO.pure(LeiosPromise(IO.pure(error.asLeft)))
