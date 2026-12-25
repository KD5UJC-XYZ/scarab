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

  test("floor classes compete on byte service and a returning class banks at most the bank"):
    import EgressFloor.Class.*
    val stages = EgressFloor.empty(0).granted(Partner, 80).granted(Pool, 40).granted(Pool, 40)
    val heads = Map(Partner -> 98, Pool -> 3, Stranger -> 1)
    assertEquals(stages.pick(heads), Some(Stranger -> 1))
    val after = stages.granted(Stranger, 40).granted(Partner, 20)
    assertEquals(after.pick(heads), Some(Pool -> 3))
    assertEquals(after.virtual, BigInt(80))
    // Partner went on alone up to 400, and Pool, idle since its 80, comes back a bank of 100 behind
    // the latest start: it is served until it is level again
    val ahead =
      (1 to 8).foldLeft(EgressFloor.empty(100).granted(Pool, 80))((s, _) => s.granted(Partner, 50))
    val both = Map(Partner -> 98, Pool -> 3)
    val served = (1 to 6)
      .scanLeft((ahead, Option.empty[EgressFloor.Class])) { case ((s, _), _) =>
        val (cl, _) = s.pick(both).getOrElse(fail("nobody waits"))
        s.granted(cl, 50) -> Some(cl)
      }
      .flatMap(_._2)
    assertEquals(ahead.virtual, BigInt(350))
    assertEquals(served, Vector(Pool, Pool, Pool, Partner, Pool, Partner))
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

  test("a slice that waits for the budget's bytes asks again when the budget's rate changes"):
    // the same rate again changes nothing: the slice waits for its 1,000 bytes until 2 s
    atOneSecond(grantsAfterRate(10000)).assertEquals(Vector(zero, 1100.millis)) *>
      atOneSecond(grantsAfterRate(1000)).assertEquals(Vector(zero, 2.seconds))

  /** `body` on the virtual clock, given what to wait for until one second has passed there. */
  private def atOneSecond[A](body: IO[Unit] => IO[A]): IO[A] =
    for
      second <- Deferred[IO, Unit]
      control <- TestControl.execute(body(second.get))
      _ <- control.tick *> control.advanceAndTick(1.second) *> second.complete(())
      _ <- control.tickAll
      ended <- control.results
      result <- ended.fold(IO.raiseError(new AssertionError("still waiting")))(
        _.fold(IO.raiseError(new AssertionError("canceled")), IO.raiseError, IO.pure)
      )
    yield result

  private def grantsAfterRate(rate: Double)(second: IO[Unit]): IO[Vector[FiniteDuration]] =
    for
      budget <- W49EgressBudget.create[IO](config.copy(sliceShare = 0.001))
      events <- Ref.of[IO, Vector[FiniteDuration]](Vector.empty)
      _ <- budget
        .register(_ => IO.pure(4), (_, _, _) => IO.unit, e => events.update(_ :+ e.at))
        .use { handle =>
          // the slice and the budget spent: the budget would have 1,000 bytes again at 2 s
          request(handle, EgressLane.Slice, 1000) *>
            IO.monotonic.flatMap(handle.afterWrite(EgressLane.Direct, 1000, _)) *>
            IO.both(
              request(handle, EgressLane.Slice, 1000),
              second *> budget.setRate(rate)
            )
        }
      at <- events.get
    yield at

  test("a write counts at the tier its own batch was granted at, and is no grant there"):
    atOneSecond { second =>
      for
        budget <- W49EgressBudget.create[IO](config)
        tier <- Ref.of[IO, Int](1)
        served <- budget.register(_ => tier.get, (_, _, _) => IO.unit).use { handle =>
          def batch(wrote: FiniteDuration) =
            handle.beforeWrite(EgressLane.Scheduled, 1, Map(2 -> 1), zero, wrote)
          batch(zero) *> tier.set(2) *> second *> batch(300.millis) *>
            budget.snapshot.map(_.served.values.toVector.sortBy(_.last))
        }
      yield assertEquals(
        served,
        Vector(W49EgressBudget.Served(zero, 0, 0.3), W49EgressBudget.Served(1.second, 0, 0))
      )
    }

  test("no lane writes after a write that did not complete, and the mux ends"):
    def after(cut: IO[Unit])(second: IO[Unit]) =
      for
        failing <- Deferred[IO, Unit]
        writes <- Ref.of[IO, Int](0)
        free = new EgressGrants[IO]:
          def beforeWrite(
              l: EgressLane,
              n: Int,
              ps: Map[Int, Int],
              w: FiniteDuration,
              p: FiniteDuration
          ) = IO.unit
          def afterWrite(l: EgressLane, n: Int, end: FiniteDuration) = IO.unit
        pipe = new Bearer[IO]:
          def reads = Stream.never[IO]
          def close = IO.unit
          def write(bytes: Chunk[Byte]) =
            writes.update(_ + 1) *> failing.get *> cut
        _ <- Peers
          .typed(
            Mux
              .resource(
                pipe,
                Set(2, 3),
                scheduling = Some(
                  Mux.Scheduling(
                    free,
                    (protocol, _) =>
                      if protocol == 2 then EgressLane.Direct else EgressLane.Scheduled,
                    false
                  )
                )
              )
              .use { mux =>
                def sent(protocol: Int) =
                  mux.channel(protocol).flatMap(_.send(Bytes.fromArray(new Array[Byte](8))))
                // one lane writes and the other waits for it as the write fails
                sent(2) *> sent(3) *> second *> failing.complete(()) *>
                  mux.closed.timeout(1.second)
              }
          )
        count <- writes.get
      yield assertEquals(count, 1)
    atOneSecond(after(IO.raiseError(new java.io.IOException("cut")))) *>
      atOneSecond(after(IO.canceled))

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
