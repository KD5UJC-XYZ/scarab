// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network.egress

import cats.effect.{Deferred, IO, Outcome, Ref}
import cats.effect.testkit.TestControl
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.network.{Bearer, FailsOnUncaught, Mux, Peers}
import xyz.kd5ujc.scarab.codec.Bytes
import fs2.{Chunk, Stream}

class EgressBudgetSuite extends FailsOnUncaught:
  private val config = W49EgressBudget.Config(1000, 1000, None, 0d, 0d)
  private val zero = Duration.Zero
  private def request(h: EgressGrants[IO], lane: EgressLane, bytes: Int): IO[Unit] =
    h.beforeWrite(lane, bytes, Map(2 -> bytes), zero, zero)

  test("a batch larger than capacity waits for a full bucket and is served on credit"):
    import EgressBucket.*
    val over = State(1000, 1000, 0).charged(0, 2000)
    assertEquals(over.tokenLevel(0), -1000d)
    assertEquals(over.grantAt(picos(1.second), 2000), Grant.NotReady(picos(2.seconds)))
    assertEquals(over.grantAt(picos(2.seconds), 2000), Grant.Ready(picos(4.seconds)))
    assertEquals(waitFor(0, 1000001), 2.micros)
    assertEquals(waitFor(0, 0), 1.micro)

  test("multi-hour debt rounds to seconds before multiplication, as DiffTime realToFrac") {
    val elapsed = (BigInt(1) << 53) + 1
    assertEquals(EgressBucket.State(1d, 1, elapsed).tokenLevel(0), 1d - 9007.199254740994d)
  }

  test("rate changes preserve debt and disabling resets the full instant"):
    import EgressBucket.*
    val state = State(1000, 1000, picos(2.seconds))
    assertEquals(state.atRate(0, 2000), State(2000, 1000, picos(1.second)))
    assertEquals(state.atRate(0, 0).grantAt(42, 512), Grant.Ready(42))
    assertEquals(state.atRate(0, 0).atRate(42, 1000).full, BigInt(42))

  test("floor classes compete on byte service and a returning class cannot bank idle time"):
    import EgressFloor.Class.*
    val stages = EgressFloor.empty.granted(Partner, 80).granted(Pool, 40).granted(Pool, 40)
    val heads = Map(Partner -> 98, Pool -> 3, Stranger -> 1)
    assertEquals(stages.pick(heads), Some(Stranger -> 1))
    val after = stages.granted(Stranger, 40).granted(Partner, 20)
    assertEquals(after.pick(heads), Some(Pool -> 3))
    assertEquals(after.virtual, BigInt(80))
    assertEquals(
      (0 to 4).map(EgressFloor.forTier),
      Seq(None, Some(Partner), Some(Pool), Some(Stranger), None)
    )

  test(
    "bursts retain the final counting grant, aggregate waits, and close across a queued stall only at the cap"
  ):
    val gap = 100.millis
    val detector = EgressBurst.empty
      .grant(zero, gap, 1, 7, 4096, 1.millis, 3.millis)
      .grant(10.millis, gap, 2, 8, 8192, 2.millis, 4.millis)
      .grant(5.millis, gap, 2, 8, 4096, 1.millis, 5.millis)
      .grant(90.millis, gap, 1, 9, 4095, zero, zero)
      .grant(95.millis, gap, 4, 10, 7000, zero, zero)
      .queueChanged(100.millis, gap, 1)
    assertEquals(detector.take(60.seconds, gap, false)._1, Vector.empty)
    val record = detector.take(60.seconds + 1.nano, gap, false)._1
    assertEquals(
      record.map(b =>
        (
          b.end,
          b.capped,
          b.bytes,
          b.batches,
          b.filler,
          b.width,
          b.peakQueued,
          b.waitTokens,
          b.waitWritable
        )
      ),
      Vector((10.millis, true, 16384L, 3L, 11095L, 2, 1, 2.millis, 12.millis))
    )

  test("direct writes pay on completion and slice borrows only from an idle budget"):
    TestControl.executeEmbed {
      for
        budget <- W49EgressBudget.create[IO](config.copy(sliceShare = 0.1))
        charges <- Ref.of[IO, Vector[Int]](Vector.empty)
        events <- Ref.of[IO, Vector[W49EgressBudget.GrantEvent]](Vector.empty)
        result <- budget
          .register(
            _ => IO.pure(2),
            (_, tier, _) => charges.update(_ :+ tier),
            e => events.update(_ :+ e)
          )
          .use { handle =>
            for
              _ <- request(handle, EgressLane.Direct, 500)
              before <- budget.snapshot
              _ <- IO.monotonic.flatMap(handle.afterWrite(EgressLane.Direct, 500, _))
              after <- budget.snapshot
              _ <- request(handle, EgressLane.Slice, 1000)
              _ <- request(handle, EgressLane.Slice, 1000)
              log <- events.get
              sink <- charges.get
            yield (before.tokens, after.tokens, log, sink)
          }
      yield
        val (before, after, events, sink) = result
        assertEquals((before, after), (1000d, 500d))
        assertEquals(
          events.map(e => (e.at, e.source)),
          Vector(
            (zero, W49EgressBudget.Source.Bucket),
            (1500.millis, W49EgressBudget.Source.Borrow)
          )
        )
        assertEquals(sink, Vector.empty)
    }

  test(
    "direct debt accrues from write completion while the budget mutex is held through retirement"
  ) {
    for
      held <- Deferred[IO, Unit]
      release <- Deferred[IO, Unit]
      recorded <- Deferred[IO, Unit]
      clock <- TestControl.execute {
        for
          budget <- W49EgressBudget.create[IO](config)
          _ <- budget.register(_ => IO.pure(1), (_, _, _) => IO.unit).use { h =>
            val direct = new EgressGrants[IO]:
              def beforeWrite(
                  l: EgressLane,
                  n: Int,
                  ps: Map[Int, Int],
                  w: FiniteDuration,
                  p: FiniteDuration
              ) = h.beforeWrite(l, n, ps, w, p)
              def afterWrite(l: EgressLane, n: Int, end: FiniteDuration) =
                recorded.complete(()) *> h.afterWrite(l, n, end)
            val pipe = new Bearer[IO]:
              def reads = Stream.never[IO]
              def close = IO.unit
              def write(bytes: Chunk[Byte]) = IO.unit
            budget.updatePoolIndex(held.complete(()) *> release.get).background.use { _ =>
              held.get *> Peers
                .typed {
                  Mux
                    .resource(
                      pipe,
                      Set(2),
                      scheduling = Some(Mux.Scheduling(direct, (_, _) => EgressLane.Direct, false))
                    )
                    .use { mux =>
                      mux
                        .channel(2)
                        .flatMap(_.send(Bytes.fromArray(new Array[Byte](992)))) *> recorded.get
                    }
                }
                .flatMap(r => IO(assertEquals(r, Right(()))))
            }
          }
          snapshot <- budget.snapshot
        yield snapshot.tokens
      }
      _ <- clock.tick
      started <- recorded.tryGet
      pending <- clock.results
      _ <- IO { assertEquals(started, Some(())); assertEquals(pending, None) }
      _ <- clock.advanceAndTick(500.millis) *> release.complete(()) *> clock.tickAll
      repaid <- clock.results
    yield repaid match
      case Some(Outcome.Succeeded(balance)) => assertEquals(balance, 500d)
      case other                            => fail(s"controlled budget did not settle: $other")
  }

  test("cancelling a queued bearer releases its budget and floor tickets"):
    for
      expose <- Deferred[IO, W49EgressBudget[IO]]
      cancel <- Deferred[IO, Unit]
      clock <- TestControl.execute {
        for
          budget <- W49EgressBudget.create[IO](config.copy(floorShare = 0.5))
          _ <- expose.complete(budget)
          _ <- budget.register(_ => IO.pure(1), (_, _, _) => IO.unit).use { h =>
            for
              _ <- request(h, EgressLane.Scheduled, 1000)
              _ <- request(h, EgressLane.Scheduled, 1000)
              waiting <- request(h, EgressLane.Scheduled, 1000).start
              _ <- cancel.get *> waiting.cancel
            yield ()
          }
        yield ()
      }
      _ <- clock.tick
      budget <- expose.get
      during <- budget.snapshot
      _ <- cancel.complete(()) *> clock.tickAll
      after <- budget.snapshot
    yield
      assertEquals((during.scheduledWaiters, during.floorWaiters), (1, 1))
      assertEquals((after.scheduledWaiters, after.floorWaiters), (0, 0))

  test("a charged credit is reflected in the next bearer's grant at the same instant"):
    TestControl.executeEmbed {
      for
        budget <- W49EgressBudget.create[IO](config)
        level <- Ref.of[IO, Int](1)
        tiers <- Ref.of[IO, Vector[Int]](Vector.empty)
        handle = budget.register(
          _ => level.get,
          (_, tier, _) => tiers.update(_ :+ tier) *> level.set(4)
        )
        _ <- handle.use(h1 =>
          handle.use(h2 =>
            request(h1, EgressLane.Scheduled, 100) *> request(h2, EgressLane.Scheduled, 100)
          )
        )
        seen <- tiers.get
      yield assertEquals(seen, Vector(1, 4))
    }
