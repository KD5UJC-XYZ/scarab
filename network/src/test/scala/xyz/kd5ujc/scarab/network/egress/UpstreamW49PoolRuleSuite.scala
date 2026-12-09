// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network.egress

import cats.data.NonEmptyVector
import cats.effect.{IO, Ref}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import java.nio.charset.StandardCharsets
import scala.concurrent.duration.*
import scala.util.Using
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.protocol.Protocols

/** Native `mkEgressRule`, `rankFor`, and `awaitGrantCharged` results from the W49 ouroboros-network
  * 7732e7ec PoolAllowances.hs and network-mux Bucket.hs. Every row in
  * upstream/w49-egress/pool-rule.tsv is replayed below.
  */
class UpstreamW49PoolRuleSuite extends FailsOnUncaught:
  import W49PoolAllowances.{Reading, Rule, Standing}
  private val zero = Duration.Zero
  private val config = W49EgressBudget.Config(1000000, 262144, None, 0, 0)
  private val pools = Vector(NonEmptyVector.one("alpha"), NonEmptyVector.one("beta"))
  private val owners = Map(1 -> Vector(0), 2 -> Vector(0), 3 -> Vector(1))

  private def row(name: String, values: Vector[String]) = (name +: values).mkString("\t")

  private def sample(name: String, time: FiniteDuration, rules: Rule[IO]*) =
    rules.toVector
      .traverse(_.select(time).map(_.tier))
      .map(tiers => row(name, tiers.map(_.toString)))

  private def charged(rule: Rule[IO], now: FiniteDuration, amounts: (Int, Int)*): IO[Unit] =
    rule.select(now).flatMap(_.charge(amounts.toMap))

  private def grant(label: String, remapFirst: Boolean): IO[String] =
    for
      budget <- W49EgressBudget.create[IO](config)
      meter <- Ref.of[IO, Reading](Reading(0, 100))
      allowances <- W49PoolAllowances.create[IO, Int, String](budget, meter.get)
      _ <- allowances.rebuild(pools, owners)
      rule <- allowances.rule(1, _ => IO.pure(Standing.Other), zero)
      a <- allowances.rule(2, _ => IO.pure(Standing.Other), zero)
      b <- allowances.rule(3, _ => IO.pure(Standing.Other), zero)
      seen <- Ref.of[IO, Vector[W49EgressBudget.GrantEvent]](Vector.empty)
      _ <- meter.set(Reading(6, 100))
      _ <- budget.registerRanked(rule.select, e => seen.update(_ :+ e)).use { handle =>
        val reindex = allowances.patchIndex(List(1 -> Vector(1)))
        val write =
          handle.beforeWrite(EgressLane.Scheduled, 10, Map(Protocols.BlockFetch -> 10), zero, zero)
        if remapFirst then reindex *> write else write *> reindex
      }
      atA <- a.select(zero).map(_.tier)
      atB <- b.select(zero).map(_.tier)
      event <- seen.get.map {
        case Vector(g) => g
        case other     => fail(s"expected one native-comparable grant, saw ${other.size}")
      }
      source = event.source match
        case W49EgressBudget.Source.Bucket => "FromBucket"
        case W49EgressBudget.Source.Borrow => "FromBorrow"
        case W49EgressBudget.Source.Floor  => "FromFloor"
    yield row(label, Vector(source, event.tier.toString, atA.toString, atB.toString))

  test("every native standing, fresh-credit, quota, reconnect, and grant/reindex result agrees") {
    val matrix = for
      standing <- Vector(Standing.LocalRoot, Standing.Partner, Standing.Other)
      own <- Vector(false, true)
      held <- Vector(None, Some(false), Some(true))
    yield W49PoolAllowances.rankFor(standing, own, held).ordinal.toString
    val resource = "/upstream/w49-egress/pool-rule.tsv"
    val input = Option(getClass.getResourceAsStream(resource)).getOrElse(fail(resource))
    val expected = Using.resource(input)(stream =>
      new String(stream.readAllBytes(), StandardCharsets.UTF_8).linesIterator.toVector
    )
    TestControl.executeEmbed {
      for
        budget <- W49EgressBudget.create[IO](config)
        meter <- Ref.of[IO, Reading](Reading(0, 100))
        pa <- W49PoolAllowances.create[IO, Int, String](budget, meter.get)
        kept <- pa.rebuild(pools, owners)
        one <- pa.rule(1, _ => IO.pure(Standing.Other), zero)
        two <- pa.rule(2, _ => IO.pure(Standing.Other), zero)
        three <- pa.rule(3, _ => IO.pure(Standing.Other), zero)
        empty <- sample("new-pools-empty", zero, one, two, three)
        _ <- meter.set(Reading(100, 100))
        refill <- sample("fresh-refill", zero, one, two, three)
        _ <- charged(one, zero, Protocols.KeepAlive -> 100000, Protocols.LeiosNotify -> 100000)
        burst <- sample("free-burst", zero, one, two, three)
        _ <- charged(one, 1.second, Protocols.LeiosNotify -> 5001, Protocols.BlockFetch -> 148)
        residual <- sample("fraction-of-credit-remains", 1.second, one, two, three)
        _ <- charged(one, 1.second, Protocols.KeepAlive -> 1)
        consumed <- sample("shared-credit-consumed", 1.second, one, two, three)
        rebuilt <- pa.rebuild(pools.reverse, Map(1 -> Vector(1), 2 -> Vector(1), 3 -> Vector(0)))
        retained <- sample("reordered-credit", 1.second, one, two, three)
        _ <- pa.patchIndex(List(1 -> Vector(0), 3 -> Vector.empty))
        patched <- sample("patched-owners", 1.second, one, two, three)
        stranger <- pa.rule(4, _ => IO.pure(Standing.Other), zero)
        locked <- sample("locked", 886999999.micros, stranger)
        _ <- meter.set(Reading(110, 100))
        opened <- sample("opened-empty", 887.seconds, stranger)
        _ <- meter.set(Reading(120, 100))
        own <- sample("own-refill", 888.seconds, stranger)
        reconnected <- pa.rule(4, _ => IO.pure(Standing.Other), 888.seconds)
        reconnect <- sample("reconnect", 888.seconds, stranger, reconnected)
        grantFirst <- grant("grant-then-reindex", remapFirst = false)
        reindexFirst <- grant("reindex-then-grant", remapFirst = true)
      yield assertEquals(
        Vector(
          row("standing-matrix", matrix),
          row("initial-kept", Vector(kept.toString)),
          empty,
          refill,
          burst,
          residual,
          consumed,
          row("reordered-kept", Vector(rebuilt.toString)),
          retained,
          patched,
          locked,
          opened,
          own,
          reconnect,
          grantFirst,
          reindexFirst
        ),
        expected
      )
    }
  }
