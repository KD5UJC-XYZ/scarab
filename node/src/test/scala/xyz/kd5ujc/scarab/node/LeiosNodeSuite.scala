// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.mtl.syntax.all.*
import cats.effect.IO
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.leios.StdGen
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.protocol.EbPoint
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{LeiosStoreError, UnexpectedLeiosStore}

/** The construction of a node's fetch ([[LeiosNode.of]]) under each policy. */
class LeiosNodeSuite extends FailsOnUncaught:
  private def scanning(
      scanned: Raise[IO, LeiosStoreError] ?=> IO[Vector[EbPoint]]
  ) = new UnexpectedLeiosStore("only the scan is expected"):
    override def scanCompleteEbClosuresNotOlderThanSlot(slot: Word64)(using
        Raise[IO, LeiosStoreError]
    ): IO[Vector[EbPoint]] = scanned

  private def made(
      policy: LeiosFetchPolicy,
      acquisitions: LeiosAcquisitions[IO],
      scanned: Raise[IO, LeiosStoreError] ?=> IO[Vector[EbPoint]]
  ): IO[Either[LeiosStoreError, Unit]] =
    LeiosTxCache
      .create[IO]
      .flatMap(cache =>
        Handle
          .allow[LeiosStoreError](
            LeiosNode
              .of[IO](
                policy,
                LeiosNodeContext(
                  scanning(scanned),
                  StdGen.mk(4),
                  Word64.fromUnsigned(0L),
                  IO.monotonic,
                  _ => IO.pure(None),
                  LeiosNotifyRelaySuite.justBegun,
                  acquisitions,
                  IO.pure(leiosbudget.BudgetRig.emptyMempool),
                  cache,
                  LeiosAnnouncementAgeLimits.Default,
                  _ => IO.unit
                )
              )
              .as(().asRight[LeiosStoreError])
          )
          .rescue(e => IO.pure(e.asLeft[Unit]))
      )

  LeiosFetchPolicy.values.foreach(policy =>
    test(s"$policy: a construction whose scan of the store fails leaves no subscription") {
      for
        acquisitions <- LeiosAcquisitions.create[IO]
        failed <- made(policy, acquisitions, LeiosStoreError.Closed.raise)
        left <- acquisitions.subscriptions
        retried <- made(policy, acquisitions, IO.pure(Vector.empty))
        subscribed <- acquisitions.subscriptions
      yield
        assertEquals(failed, Left(LeiosStoreError.Closed))
        assertEquals(left, 0)
        assertEquals(retried, Right(()))
        assertEquals(subscribed, 1)
    }
  )
