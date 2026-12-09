// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network.egress

import cats.data.NonEmptyVector
import cats.effect.{Deferred, IO, Ref}
import cats.effect.testkit.TestControl
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.protocol.Protocols

/** W49 ouroboros-network 7732e7ec, Test/Ouroboros/Network/Diffusion/EgressRule.hs and
  * PoolAllowances.hs: refills, pool re-index, locked bearers and charges at the granted rank.
  */
class W49PoolAllowancesSuite extends FailsOnUncaught:
  import W49PoolAllowances.{Reading, Standing, Tier}
  private val epoch = 0.seconds
  private def budget =
    W49EgressBudget.create[IO](W49EgressBudget.Config(1000000, 262144, None, 0.10, 0.15))

  test(
    "a pool's credit follows its relay key across reordering; a re-registration gets no credit"
  ) {
    val a = NonEmptyVector.one("a")
    val b = NonEmptyVector.one("b")
    for
      meter <- Ref.of[IO, Reading](Reading(0, 100))
      shared <- budget
      pools <- W49PoolAllowances.create[IO, Int, String](shared, meter.get)
      kept0 <- pools.rebuild(Vector(a, b), Map(1 -> Vector(0), 2 -> Vector(0)))
      x <- pools.rule(1, _ => IO.pure(Standing.Other), epoch)
      y <- pools.rule(2, _ => IO.pure(Standing.Other), epoch)
      empty <- x.rankAt(epoch)
      _ <- meter.set(Reading(100, 100))
      full <- y.rankAt(epoch)
      kept <- pools.rebuild(Vector(b, a), Map(1 -> Vector(1), 2 -> Vector(1)))
      _ <- x.charge(epoch, full, Map(Protocols.BlockFetch -> 150))
      shared <- y.rankAt(epoch)
      _ <- meter.set(Reading(110, 100))
      _ <- pools.patchIndex(List(2 -> Vector(0)))
      different <- y.rankAt(epoch)
      keptAgain <- pools.rebuild(Vector(NonEmptyVector.one("new")), Map(1 -> Vector(0)))
      blank <- x.rankAt(epoch)
    yield
      assertEquals((kept0, kept, keptAgain), (0, 2, 0))
      assertEquals(
        List(empty, full, shared, different, blank),
        List(Tier.Rest, Tier.Pool, Tier.Rest, Tier.Pool, Tier.Rest).map(_.ordinal)
      )
  }

  test("a stranger opens empty at its first rank query after 887s; reconnects start locked") {
    for
      meter <- Ref.of[IO, Reading](Reading(500, 200))
      standing <- Ref.of[IO, Standing](Standing.Other)
      shared <- budget
      pools <- W49PoolAllowances.create[IO, Int, String](shared, meter.get)
      conn <- pools.rule(1, _ => standing.get, epoch)
      _ <- meter.set(Reading(1000, 200))
      before <- conn.rankAt(886.seconds)
      first <- conn.rankAt(887.seconds)
      _ <- meter.set(Reading(1002, 200))
      stranger <- conn.rankAt(888.seconds)
      _ <- standing.set(Standing.Partner)
      partner <- conn.rankAt(888.seconds)
      _ <- conn.charge(888.seconds, partner, Map(Protocols.LeiosFetch -> 3))
      dry <- conn.rankAt(889.seconds)
      _ <- meter.set(Reading(1100, 200))
      reconnect <- pools.rule(1, _ => standing.get, 889.seconds)
      newRank <- reconnect.rankAt(890.seconds)
      _ <- standing.set(Standing.LocalRoot)
      root <- reconnect.rankAt(890.seconds)
    yield assertEquals(
      List(before, first, stranger, partner, dry, newRank, root),
      List(Tier.Rest, Tier.Rest, Tier.Stranger, Tier.Partner, Tier.Rest, Tier.Rest, Tier.LocalRoot)
        .map(_.ordinal)
    )
  }

  test("scheduled KeepAlive and LeiosNotify share one 200kB quota refilling at 5kB/s") {
    for
      meter <- Ref.of[IO, Reading](Reading(0, 1000))
      shared <- budget
      pools <- W49PoolAllowances.create[IO, Int, String](shared, meter.get)
      _ <- pools.rebuild(Vector(NonEmptyVector.one("pool")), Map(1 -> Vector(0)))
      conn <- pools.rule(1, _ => IO.pure(Standing.Other), epoch)
      _ <- meter.set(Reading(2, 1000))
      tier <- conn.rankAt(epoch)
      _ <- conn.charge(
        epoch,
        tier,
        Map(Protocols.KeepAlive -> 100000, Protocols.LeiosNotify -> 100000)
      )
      held <- conn.rankAt(epoch)
      _ <- conn.charge(1.second, tier, Map(Protocols.LeiosNotify -> 5001, Protocols.ChainSync -> 1))
      heldOne <- conn.rankAt(1.second)
      _ <- conn.charge(1.second, tier, Map(Protocols.LeiosNotify -> 1))
      dry <- conn.rankAt(1.second)
    yield assertEquals(
      List(tier, held, heldOne, dry),
      List(Tier.Pool, Tier.Pool, Tier.Pool, Tier.Rest).map(_.ordinal)
    )
  }

  test("a DNS reindex cannot move a grant's charge after the scheduler selected the pool") {
    TestControl.executeEmbed {
      for
        shared <- budget
        meter <- Ref.of[IO, Reading](Reading(0, 100))
        pools <- W49PoolAllowances.create[IO, Int, String](shared, meter.get)
        _ <- pools.rebuild(
          Vector(NonEmptyVector.one("a"), NonEmptyVector.one("b")),
          Map(1 -> Vector(0), 2 -> Vector(0), 3 -> Vector(1))
        )
        _ <- meter.set(Reading(6, 100))
        rule <- pools.rule(1, _ => IO.pure(Standing.Other), epoch)
        entered <- Deferred[IO, Unit]
        release <- Deferred[IO, Unit]
        result <- shared
          .register(
            now => rule.rankAt(now).flatMap(rank => entered.complete(()) *> release.get.as(rank)),
            rule.charge
          )
          .use { grants =>
            for
              grant <- grants
                .beforeWrite(
                  EgressLane.Scheduled,
                  10,
                  Map(Protocols.BlockFetch -> 10),
                  epoch,
                  epoch
                )
                .start
              _ <- entered.get
              blocked <- pools
                .patchIndex(List(1 -> Vector(1)))
                .as(false)
                .timeoutTo(1.second, IO.pure(true))
              _ <- release.complete(())
              _ <- grant.joinWithNever
              _ <- pools.patchIndex(List(1 -> Vector(1)))
              oldPool <- pools.rule(2, _ => IO.pure(Standing.Other), epoch).flatMap(_.rankAt(epoch))
              newPool <- pools.rule(3, _ => IO.pure(Standing.Other), epoch).flatMap(_.rankAt(epoch))
            yield (blocked, oldPool, newPool)
          }
      yield assertEquals(result, (true, Tier.Rest.ordinal, Tier.Pool.ordinal))
    }
  }
