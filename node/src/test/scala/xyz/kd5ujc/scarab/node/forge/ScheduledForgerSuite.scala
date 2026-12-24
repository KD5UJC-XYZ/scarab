// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.{Deferred, IO, Ref}
import scala.concurrent.duration.*
import cats.mtl.Handle
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{NodeError, Nonce}
import xyz.kd5ujc.scarab.node.mempool.{Source, TxKit}

/** The differential test of the scheduled forger (#1101, §7): the same scenario run through the
  * scheduled forger on the test clock and through the per-slot decision ([[Forger.step]]) at each
  * slot's onset, the same changes made to both, and every slot's outcome and every block handed
  * over compared. The schedule's decisions and certificates against [[Leadership.check]] on every
  * slot of generated epochs are `LeaderScheduleSuite` 's property; this suite drives the wired
  * forger.
  */
class ScheduledForgerSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught with ScheduleFixture:

  /** One pool with all the stake in every snapshot, its ledger in epoch 5. */
  private def alone(p: Pool) = ledgerIn(5, Vector(p -> BigInt(1000000)))

  private def same(c: Compared)(using munit.Location): Unit =
    assertEquals(c.scheduledEndings, c.perSlotEndings, "each slot's outcome")
    assertEquals(c.scheduledBlocks, c.perSlotBlocks, "each block handed over, by its hash")

  /** Each SIGHUP of the scenario switched the credentials or disabled forging on both paths: a
    * reload refused on both would leave them equal and test nothing.
    */
  private def reloaded(c: Compared)(using munit.Location): Unit =
    def switched(events: Vector[ForgeEvent]) = events.count {
      case _: ForgeEvent.KesReloaded                                             => true
      case ForgeEvent.BlockForgingUpdate(BlockForgingState.DisabledBlockForging) => true
      case _                                                                     => false
    }
    assert(switched(c.scheduled) > 0, "the reload took effect on the scheduled path")
    assertEquals(switched(c.scheduled), switched(c.perSlot), "the reloads on both paths")
    assert(
      !c.scheduled.exists(_.isInstanceOf[ForgeEvent.KesReloadRefused]),
      c.scheduled.collect { case r: ForgeEvent.KesReloadRefused => r }.toString
    )

  /** `key`, with the output of each proof it made recorded in order. */
  private final class Recorded(key: xyz.kd5ujc.scarab.crypto.vrf.VrfSigningKey)
      extends xyz.kd5ujc.scarab.crypto.vrf.VrfSigningKey:
    private val outputs = new java.util.concurrent.atomic.AtomicReference(Vector.empty[Bytes])
    def proved: Vector[Bytes] = outputs.get
    def publicKey: Bytes = key.publicKey
    def toBytes: Bytes = key.toBytes
    def prove(alpha: Bytes) =
      key.prove(alpha).map { p =>
        outputs.updateAndGet(_ :+ p.output)
        p
      }
    def output(alpha: Bytes) = key.output(alpha)
    def sameKey(other: xyz.kd5ujc.scarab.crypto.vrf.VrfSigningKey): Boolean = other match
      case r: Recorded => r.sameKey(key)
      case k           => key.sameKey(k)
    def forget(): Unit = key.forget()

  private def mixed(c: Compared)(using munit.Location): Unit =
    val kinds = c.perSlotEndings.map(_._2).toSet
    assert(kinds.contains("NodeNotLeader"), s"some slot is not led: $kinds")
    assert(c.perSlotBlocks.nonEmpty, "some slot is led and forged")

  test("an epoch boundary: each slot's outcome and each block are the per-slot decision's") {
    // on the follower's committed chain, as the node runs it: the next epoch's schedule is computed
    // from it once the tip passes the freeze slot, and is complete before the epoch starts
    withHandle {
      compared(Scenario(9, alone, 5950, 6030, committed = true)).map { c =>
        same(c)
        mixed(c)
        assert(c.perSlotBlocks.exists(_._1 >= 6000), "the next epoch is led too")
        val scheduled = c.scheduled.indexWhere {
          case ForgeEvent.Scheduled(epoch, _, _, _) => epoch == 6
          case _                                    => false
        }
        val first = c.scheduled.indexWhere(e => endedIn(Vector(e)).exists(_ >= 6000))
        assert(scheduled >= 0 && scheduled < first, "epoch 6's schedule before its first slot")
        val lines = c.scheduled.collect { case s: ForgeEvent.Scheduled if s.epoch == 6 => s }
        val led = c.perSlot.collect {
          case ForgeEvent.Loop(ForgeTrace.NodeIsLeader(s)) if s >= 6000 => s
        }
        // one line: the inputs derived from a tip in epoch 5 past the freeze are those of a tip in 6
        assertEquals(lines.size, 1, lines.toString)
        assertEquals(
          lines.head.slots.filter(_ <= 6030),
          led,
          "the schedule's led slots are the per-slot check's"
        )
        // all the stake at f = 1/2: half the epoch's 1000 slots, on average
        assertEqualsDouble(lines.head.expected, 500.0, 1e-9)
        // k = 5 blocks past the freeze slot made a block at or after it immutable before the epoch
        assert(lines.head.settled, lines.head.toString)
      }
    }
  }

  // ---- a schedule said before its nonce was settled

  /** A pool with a quarter of the stake; the rest is a pool's that forges nothing. */
  private val stranger = pool(kesStart = 50, seed = 77)
  private def quarter(p: Pool) =
    ledgerIn(5, Vector(p -> BigInt(250000), stranger -> BigInt(750000)))

  /** The slots of epoch 5 from its freeze slot for epoch 6 (5960) that `seed` leads with a quarter
    * of the stake: each is a block of the run.
    */
  private def ledAfterFreeze(seed: Int): Vector[BigInt] =
    (BigInt(5960) until BigInt(6000)).toVector.filter(slot =>
      Leadership.check(slot, epochNonce, vrfOf(seed), 1, 4, config.activeSlotsCoeff).isRight
    )

  /** The scheduled forger's events from 5950 to `until`, with a quarter of the stake. */
  private def quartered(seed: Int, until: BigInt): IO[Vector[ForgeEvent]] =
    cats.effect.testkit.TestControl.executeEmbed(
      withHandle {
        val p = pool(kesStart = 50, seed = seed)
        for
          h <- harness(p, quarter(p), live = true, offsetMillis = 950000L, unbounded = true)
          fiber <- h.forger.run.start
          _ <- h
            .settled(until)
            .timeout(((until - 5950).toLong + 120).seconds)
            .guarantee(fiber.cancel)
          events <- h.seen
        yield events
      }
    )

  private def epoch6(events: Vector[ForgeEvent]): Vector[(Int, ForgeEvent.Scheduled)] =
    events.zipWithIndex.collect { case (s: ForgeEvent.Scheduled, i) if s.epoch == 6 => (i, s) }

  private def started(events: Vector[ForgeEvent], slot: BigInt): Int =
    events.indexOf(ForgeEvent.Loop(ForgeTrace.StartLeadershipCheck(slot)))

  test(
    "a schedule said before its nonce settled is said again, settled, once, at the epoch's first slot"
  ) {
    // epoch 6's nonce settles once k + 1 = 6 blocks at or after 5960 are on the chain: here the sixth
    // is forged in 5998 or 5999, after the schedule is complete (a tenth of the 40 slots before
    // 6000, §5.2) and before the epoch begins
    val seed = (1 to 400)
      .find { s =>
        val led = ledAfterFreeze(s)
        led.sizeIs >= 6 && led.head <= 5964 && led(5) >= 5998
      }
      .getOrElse(fail("no seed's sixth block after the freeze is in 5998 or 5999"))
    quartered(seed, 6003).map { events =>
      val lines = epoch6(events)
      assertEquals(lines.map(_._2.settled), Vector(false, true), lines.toString)
      val (first, second) = (lines(0)._2, lines(1)._2)
      assertEquals[ForgeEvent, ForgeEvent](second, first.copy(settled = true), "settled")
      val said = lines(1)._1
      assert(started(events, 5999) >= 0 && started(events, 5999) < said, "said after 5999 began")
      assert(said < started(events, 6001), "said before 6001 begins")
    }
  }

  test(
    "a schedule whose nonce is not settled when the epoch begins is said again, settled, once, when the chain settles it"
  ) {
    // fewer than k + 1 = 6 blocks from 5960 before 6000: the nonce settles in epoch 6
    val seed = (1 to 400)
      .find { s =>
        val led = ledAfterFreeze(s)
        led.nonEmpty && led.head <= 5964 && led.sizeIs <= 4
      }
      .getOrElse(fail("no seed leads fewer than five slots from the freeze"))
    quartered(seed, 6100).map { events =>
      val lines = epoch6(events)
      assertEquals(lines.map(_._2.settled), Vector(false, true), lines.toString)
      assertEquals[ForgeEvent, ForgeEvent](
        lines(1)._2,
        lines(0)._2.copy(settled = true),
        "the same schedule, settled"
      )
      assert(started(events, 6000) < lines(1)._1, "said in epoch 6")
    }
  }

  test("the chain's first epoch is said settled, once: its nonce is the initial one") {
    // a fresh chain, the clock at 900 in epoch 0: no slot precedes the epoch to freeze a candidate
    // nonce in, and no block is immutable; the epoch's nonce is the one at the origin, which no
    // block changes. The schedule of the epoch's last 100 slots is complete before 1000
    val p = pool(kesStart = 0, seed = 3)
    cats.effect.testkit.TestControl
      .executeEmbed(
        withHandle {
          for
            h <- harness(
              p,
              ledgerIn(0, Vector(p -> BigInt(250000), stranger -> BigInt(750000))),
              live = true,
              unbounded = true,
              clock = Some(
                IO.realTimeInstant.map(t => geometry.slotStart(900).plusMillis(t.toEpochMilli))
              )
            )
            fiber <- h.forger.run.start
            _ <- h.settled(1000).timeout(220.seconds).guarantee(fiber.cancel)
            events <- h.seen
          yield events.collect { case s: ForgeEvent.Scheduled if s.epoch == 0 => s }
        }
      )
      .map(lines => assertEquals(lines.map(_.settled), Vector(true), lines.toString))
  }

  test("a fork that replaces the blocks past the next epoch's freeze, its schedule under way") {
    // the next epoch's inputs are known once the tip is at or past 5960 (4k/f = 40 slots before
    // 6000); the fork takes the chain back before 5958, and the slots after it forge anew
    withHandle {
      compared(
        Scenario(9, alone, 5950, 6020, before = Vector(BigInt(5968) -> rolledBackBefore(5958)))
      )
        .map { c =>
          same(c)
          mixed(c)
        }
    }
  }

  test("a fork across the previous boundary that changes the mark distribution") {
    val stranger = pool(kesStart = 50, seed = 77)
    def marked(p: Pool) =
      ledgerIn(
        5,
        Vector(p -> BigInt(1000000)),
        mark = Some(Vector(p -> BigInt(250000), stranger -> BigInt(750000)))
      )
    withHandle {
      compared(
        Scenario(
          9,
          alone,
          5975,
          6025,
          before = Vector(BigInt(5985) -> (side => forkedTo(mirrorState(marked(side.pool)))(side)))
        )
      ).map { c =>
        same(c)
        mixed(c)
      }
    }
  }

  test("a led slot in an epoch's first slot whose tip already holds a block of that slot") {
    // every slot is led (f = 1); a block of slot 6000 with a transaction arrives just before it,
    // so 6000 is forged again on its predecessor in epoch 5, its inputs forecast from that state
    val (t1, _) = TxKit.pay(1)
    def arrived(seed: Int)(using Handle[IO, NodeError]): Change = side =>
      for
        elsewhere <- harness(
          side.pool.copy(creds = side.pool.creds.copy(kes = kesOf(seed))),
          ledgerIn(5, Vector(side.pool -> BigInt(1000000)), funds = 2),
          clock = Some(IO.pure(geometry.slotStart(6000))),
          praos = everySlot
        )
        current <- side.h.ref.get
        _ <- elsewhere.ref.set(current)
        _ <- elsewhere.mempool.add(t1, Source.Local)
        _ <- elsewhere.forger.step(6000)
        moved <- elsewhere.ref.get
        _ <- side.h.ref.set(moved)
      yield ()
    withHandle {
      compared(
        Scenario(
          3,
          p => ledgerIn(5, Vector(p -> BigInt(1000000)), funds = 2),
          5996,
          6003,
          praos = everySlot,
          before = Vector(BigInt(6000) -> arrived(3))
        )
      ).map { c =>
        same(c)
        assert(c.perSlotBlocks.exists(_._1 == 6000), "slot 6000 is forged on the predecessor")
        assert(
          c.perSlotEndings.exists((s, kind) => s == 6000 && kind != "NodeNotLeader"),
          c.perSlotEndings.toString
        )
      }
    }
  }

  test("slots the schedule does not cover are decided at the slot, as the per-slot decision does") {
    withHandle {
      compared(Scenario(9, alone, 5000, 5040, scheduler = false)).map { c =>
        same(c)
        mixed(c)
      }
    }
  }

  test("a SIGHUP that installs another VRF key mid-epoch") {
    withHandle {
      compared(Scenario(9, alone, 5000, 5030, before = Vector(BigInt(5015) -> otherVrf(31, 9))))
        .map { c =>
          same(c)
          reloaded(c)
          // blocks of the other key are refused by the rules, which find it is not the registered one
          assert(
            c.perSlotEndings.exists((s, kind) => s >= 5015 && kind == "ForgedInvalidBlock"),
            c.perSlotEndings.toString
          )
        }
    }
  }

  test("forging switched off and on again") {
    withHandle {
      compared(
        Scenario(
          9,
          alone,
          5000,
          5030,
          before = Vector(BigInt(5010) -> forgingOff, BigInt(5020) -> forgingOn(9))
        )
      ).map { c =>
        same(c)
        reloaded(c)
        assert(!c.perSlotEndings.exists((s, _) => s >= 5010 && s < 5020), "nothing while off")
        assert(c.perSlotEndings.exists(_._1 >= 5020), "forging again once on")
      }
    }
  }

  test("a start in the middle of an epoch") {
    withHandle {
      compared(Scenario(9, alone, 5500, 5540)).map { c =>
        same(c)
        mixed(c)
      }
    }
  }

  // ---- the early attempt (§5.3): one change at each point where it can fall

  /** Two pools with half the stake each, `a` ours, and the slots: `a` leads `slot` and not the slot
    * before it, which `b` leads, and `b` leads the slot after it.
    */
  private final case class Pair(a: Int, b: Int, slot: BigInt)

  private lazy val pair: Pair =
    def leads(seed: Int, slot: BigInt) =
      Leadership.check(slot, epochNonce, vrfOf(seed), 1, 2, config.activeSlotsCoeff).isRight
    (for
      a <- (1 to 60).iterator
      b <- (61 to 120).iterator
      s <- (5004 until 5040).iterator.map(BigInt(_))
      if leads(a, s) && !leads(a, s - 1) && leads(b, s - 1) && leads(b, s + 1)
    yield Pair(a, b, s)).next()

  private def halves(b: Pool)(a: Pool) =
    ledgerIn(5, Vector(a -> BigInt(500000), b -> BigInt(500000)))

  /** A block `b` forges in `slot` on the chain of the side, put on it. */
  private def fromOther(b: Pool, slot: BigInt)(using Handle[IO, NodeError]): Change = side =>
    for
      other <- harness(
        b.copy(creds = b.creds.copy(kes = kesOf(pair.b))),
        halves(b)(side.pool),
        clock = Some(IO.pure(geometry.slotStart(slot)))
      )
      current <- side.h.ref.get
      _ <- other.ref.set(current)
      _ <- other.forger.step(slot)
      moved <- other.ref.get
      _ <- side.h.ref.set(moved)
    yield ()

  private val points: Vector[(String, BigInt => Forger.Point)] = Vector(
    "between the wake and the re-check" -> (s => Forger.Point.Context(s)),
    "between the re-check and the signing" -> (s => Forger.Point.Rechecked(s)),
    "between the signing and the onset" -> (s => Forger.Point.Signed(s))
  )

  /** Each change, and whether it is a reload, which must take effect on both paths. */
  private def changes(b: Pool)(using Handle[IO, NodeError]): Vector[(String, Change, Boolean)] =
    Vector(
      ("a block of an earlier slot that moves the tip", fromOther(b, pair.slot - 1), false),
      (
        "a fork that changes the nonce",
        side =>
          forkedTo(
            stateWith(halves(b)(side.pool), Nonce.Hash(Blake2b.hash256.hash(Bytes(Vector(8)))))
          )(side),
        false
      ),
      ("a SIGHUP that installs another VRF key", otherVrf(33, pair.a), true),
      ("a SIGHUP that installs another KES key", otherKes(pair.a + 200, 50), true),
      ("a SIGHUP that installs another certificate", otherCertificate(pair.a, 50), true),
      ("forging switched off", forgingOff, true)
    )

  points.foreach { (where, point) =>
    test(s"the early attempt: each change $where gives the per-slot decision's outcome") {
      val b = pool(kesStart = 50, seed = pair.b)
      withHandle {
        changes(b).traverse_ { (what, change, reload) =>
          compared(
            Scenario(
              pair.a,
              halves(b),
              pair.slot - 2,
              pair.slot + 2,
              at = Vector((point(pair.slot), pair.slot, change))
            )
          ).map { c =>
            assertEquals(c.scheduledEndings, c.perSlotEndings, what)
            assertEquals(c.scheduledBlocks, c.perSlotBlocks, what)
            if reload then reloaded(c)
            // a block built before a change of credentials is never handed over
            val discarded = c.scheduled.collect {
              case ForgeEvent.Discarded(s, DiscardReason.Credentials, Some(hash)) => (s, hash)
            }
            assert(
              discarded.forall(d => !c.scheduledBlocks.contains(d)),
              s"$what: a block discarded for its credentials was handed over"
            )
          }
        }
      }
    }
  }

  test("an early refusal that clears before the onset is forged; one that stands is logged once") {
    val b = pool(kesStart = 50, seed = pair.b)
    // a block of the slot after it puts the tip in the future of the slot: refused early
    // (`blockFromFuture`); taken away before the onset, the slot is forged
    withHandle {
      for
        cleared <- compared(
          Scenario(
            pair.a,
            halves(b),
            pair.slot - 2,
            pair.slot + 1,
            at = Vector(
              (Forger.Point.Waking(pair.slot), pair.slot, fromOther(b, pair.slot + 1)),
              (Forger.Point.Refused(pair.slot), pair.slot, rolledBackBefore(pair.slot + 1))
            )
          )
        )
        stands <- compared(
          Scenario(
            pair.a,
            halves(b),
            pair.slot - 2,
            pair.slot,
            at = Vector((Forger.Point.Waking(pair.slot), pair.slot, fromOther(b, pair.slot + 1)))
          )
        )
      yield
        same(cleared)
        assert(cleared.scheduledBlocks.exists(_._1 == pair.slot), "the slot is forged")
        assert(
          cleared.scheduled.contains(ForgeEvent.Discarded(pair.slot, DiscardReason.Refused, None)),
          "the early refusal was discarded"
        )
        same(stands)
        assertEquals(
          stands.scheduledEndings.filter(_._1 == pair.slot),
          Vector(pair.slot -> "BlockFromFuture")
        )
        // the forging fiber's refusal before the key writes no KES state between the slot's start
        // and its refusal, as the reference updates the forge state only after these checks (#1742)
        val first =
          stands.scheduled.indexOf(ForgeEvent.Loop(ForgeTrace.StartLeadershipCheck(pair.slot)))
        val refusal = stands.scheduled.indexWhere {
          case ForgeEvent.Loop(t: ForgeTrace.BlockFromFuture) => t.slot == pair.slot
          case _                                              => false
        }
        assert(0 <= first && first < refusal, stands.scheduled.toString)
        // to the next slot's start: a state written after the refusal would be the slot's too
        val next = stands.scheduled.indexWhere(
          {
            case ForgeEvent.Loop(ForgeTrace.StartLeadershipCheck(other)) => other != pair.slot
            case _                                                       => false
          },
          refusal
        )
        val end = if next < 0 then stands.scheduled.size else next
        assertEquals(
          stands.scheduled.slice(first, end).collect { case e: ForgeEvent.StateInfo => e },
          Vector.empty,
          "no KES state in the slot refused before the key"
        )
    }
  }

  // ---- a led slot in the first slot of a KES period: never forged before the period begins

  /** The first slot of KES period 51, for a certificate from period 50. */
  private val periodStart = BigInt(5100)

  test(
    "a led first slot of a KES period, and a reissued certificate installed in its wake margin"
  ) {
    // between the forging fiber's wake for the slot and its onset, a SIGHUP installs a certificate
    // issued again (counter 1) for the same KES key: the clock is still in period 50
    val seed = seedLeading(Vector(periodStart))
    withHandle {
      compared(
        Scenario(
          seed,
          alone,
          periodStart - 2,
          periodStart + 1,
          margin = Vector(periodStart -> otherCertificate(seed, 50))
        )
      ).map { c =>
        assertEquals(
          c.scheduled.collect { case r: ForgeEvent.KesReloadRefused => r },
          Vector.empty,
          "the scheduled forger refused the reload"
        )
        reloaded(c)
        same(c)
        def counter(events: Vector[ForgeEvent]) = events.collect {
          case f: ForgeEvent.Forged if f.slot == periodStart => f.opCertCounter
        }
        assertEquals(counter(c.perSlot), Vector(BigInt(1)), "the per-slot decision's certificate")
        assertEquals(counter(c.scheduled), Vector(BigInt(1)), "signed under the new certificate")
      }
    }
  }

  test("the certificate's expiry at a led first slot of a KES period: the key erased no earlier") {
    // a certificate from period 0: its window ends at period 62, whose first slot the pool leads and
    // whose second it does not; the key's state is read between each slot's wake and its onset on
    // both paths
    val expiry = BigInt(6200)
    val seed = seedLeading(Vector(expiry), Vector(expiry + 1))
    withHandle {
      for
        erased <- Ref.of[IO, Vector[(Way, BigInt, Boolean)]](Vector.empty)
        probe = (slot: BigInt) =>
          (side: Side) =>
            currentHot(side.h.forger.hot).flatMap(c =>
              erased.update(_ :+ (side.way, slot, c.kes.isForgotten))
            )
        c <- compared(
          Scenario(
            seed,
            p => ledgerIn(6, Vector(p -> BigInt(1000000))),
            expiry - 2,
            expiry + 2,
            kesStart = 0,
            margin = Vector(expiry -> probe(expiry), (expiry + 1) -> probe(expiry + 1))
          )
        )
        read <- erased.get
      yield
        def of(way: Way) = read.collect { case (w, slot, gone) if w == way => slot -> gone }
        assertEquals(
          of(Way.Scheduled),
          of(Way.PerSlot),
          "the key erased, by the slot whose wake margin it was read in"
        )
        assertEquals(of(Way.PerSlot), Vector(expiry -> false, (expiry + 1) -> true))
        same(c)
        def failures(events: Vector[ForgeEvent]) = events.collect {
          case ForgeEvent.Loop(ForgeTrace.ForgeStateUpdateError(slot, error)) => slot -> error
        }
        assertEquals(
          failures(c.scheduled),
          failures(c.perSlot),
          "each slot's KES failure line: its kind and the key's state"
        )
        assert(
          failures(c.perSlot).headOption.exists {
            case (slot, KesEvolutionError.CouldNotEvolve(_, _))  => slot == expiry
            case (_, KesEvolutionError.KeyAlreadyPoisoned(_, _)) => false
          },
          failures(c.perSlot).toString
        )
        assertEquals(
          c.scheduled.collect { case d: ForgeEvent.Discarded if d.slot == expiry => d },
          Vector.empty,
          "an attempt at the expiry slot made before its period and discarded"
        )
        // the slot driver, which ends the slots from the expiry at the key's failure, logs each
        // slot's start first, as the reference does in every slot (#1742)
        def lines(slot: BigInt) = c.scheduled.collect {
          case ForgeEvent.Loop(t) if t.slot == slot => t.productPrefix
        }
        assertEquals(lines(expiry), Vector("StartLeadershipCheck", "ForgeStateUpdateError"))
        assertEquals(lines(expiry + 1), Vector("StartLeadershipCheck", "ForgeStateUpdateError"))
    }
  }

  test(
    "a pending early attempt made again after a reload, the clock moved back a period: no key moved"
  ) {
    // 5101 is led and built early, the clock in 5100 (period 51). In its wake margin the wall clock
    // moves back a second, into period 50, within the rewind allowance; a reload installs another
    // KES key under a certificate from period 50 (counter 0), taken at relative period 0, and the
    // early attempt is made again; a step later a certificate issued again for that key (counter
    // 1) is installed, the clock still in period 50
    val s = BigInt(5101)
    val seed = seedLeading(Vector(s))
    val other = seed + 200
    withHandle {
      compared(
        Scenario(
          seed,
          alone,
          s - 2,
          s + 1,
          behind = Some(s -> 1.second),
          margin = Vector(s -> otherKes(other, 50, counter = 0), s -> otherKes(other, 50))
        )
      ).map { c =>
        assertEquals(
          c.scheduled.collect { case r: ForgeEvent.KesReloadRefused => r },
          Vector.empty,
          "the scheduled forger refused a reload"
        )
        reloaded(c)
        same(c)
        def counter(events: Vector[ForgeEvent]) = events.collect {
          case f: ForgeEvent.Forged if f.slot == s => f.opCertCounter
        }
        assertEquals(counter(c.perSlot), Vector(BigInt(1)), "the per-slot decision's certificate")
        assertEquals(
          counter(c.scheduled),
          Vector(BigInt(1)),
          "signed under the reissued certificate"
        )
      }
    }
  }

  test(
    "an early attempt held before its signature while the clock moves back and a key is installed"
  ) {
    // 5101 is led and built early, the clock in 5100 (period 51); the attempt is held before its
    // signature. In the slot's wake margin the wall clock moves back a second, into period 50, a
    // reload installs another KES key with the same VRF key under a certificate from period 50
    // (counter 0), taken at relative period 0, and the attempt goes on; a step later the same key's
    // certificate issued again (counter 1) is installed, the clock still in period 50
    val s = BigInt(5101)
    val seed = seedLeading(Vector(s))
    val other = seed + 200
    withHandle {
      (Deferred[IO, Unit], Deferred[IO, Unit]).flatMapN { (scheduledGate, perSlotGate) =>
        def gate(way: Way) = way match
          case Way.Scheduled => scheduledGate
          case Way.PerSlot   => perSlotGate
        compared(
          Scenario(
            seed,
            alone,
            s - 2,
            s + 1,
            behind = Some(s -> 1.second),
            at = Vector((Forger.Point.Signing(s), s, side => gate(side.way).get)),
            margin = Vector(
              s -> (side =>
                otherKes(other, 50, counter = 0)(side) *> gate(side.way).complete(()).void
              ),
              s -> otherKes(other, 50)
            )
          )
        ).map { c =>
          assertEquals(
            c.scheduled.collect { case r: ForgeEvent.KesReloadRefused => r },
            Vector.empty,
            "the scheduled forger refused a reload"
          )
          reloaded(c)
          same(c)
          def counter(events: Vector[ForgeEvent]) = events.collect {
            case f: ForgeEvent.Forged if f.slot == s => f.opCertCounter
          }
          assertEquals(counter(c.perSlot), Vector(BigInt(1)), "the per-slot decision's certificate")
          assertEquals(counter(c.scheduled), Vector(BigInt(1)), "signed under the reissue")
        }
      }
    }
  }

  test(
    "a slot handed over keeps its admission when the published slot goes back, as per slot; a " +
      "reload then starts again from the file, as the reference's does"
  ) {
    // 5100, the first slot of period 51, is handed over at its onset and its attempt is held before
    // the key. The scheduled run's clock finds 5101 unknown and, after its backoff, reads the wall
    // clock moved back into period 50 and publishes 5090; a reload installs another KES key under a
    // certificate from period 50 (counter 0), taken at relative period 0. The attempt goes on,
    // admitted at 5100, and moves the key to 5100's period, as the per-slot decision of 5100 does;
    // before its block is handed over, that key's certificate issued again (counter 1) is taken with
    // the key read from the file, as the reference's reload makes its hot key afresh from the file
    // (#1101, the KES row of 2026-11-18): the key in use is past the clock's period. On both paths
    // the block signed with the replaced credentials is not handed over
    val s = BigInt(5100)
    val seed = seedLeading(Vector(s))
    val other = seed + 200
    val installed: Change = side =>
      side.way match
        case Way.Scheduled =>
          side.h.events.discrete
            .find(_.exists {
              case ForgeEvent.Clock(_: ClockTrace.CurrentSlotUnknown) => true
              case _                                                  => false
            })
            .compile
            .drain *> side.rewind(71.seconds) *>
            side.h.forger.clockSlot.discrete.find(_.exists(_ < s)).compile.drain *>
            otherKes(other, 50, counter = 0)(side)
        case Way.PerSlot => side.rewind(10.seconds) *> otherKes(other, 50, counter = 0)(side)
    withHandle {
      compared(
        Scenario(
          seed,
          alone,
          s - 2,
          s,
          known = slot => slot <= s || slot >= s + 1000,
          within = Vector(
            Forger.Point.Context(s) -> installed,
            Forger.Point.Handing(s) -> otherKes(other, 50)
          )
        )
      ).map { c =>
        def refused(events: Vector[ForgeEvent]) = events.collect {
          case r: ForgeEvent.KesReloadRefused => r
        }
        assertEquals(refused(c.scheduled), refused(c.perSlot), "the reloads refused")
        assertEquals(refused(c.perSlot), Vector.empty, "the reissue is not refused")
        assertEquals(reloads(c.scheduled), reloads(c.perSlot), "the reloads taken")
        assertEquals(reloads(c.perSlot).map(_.counter), Vector(BigInt(0), BigInt(1)))
        same(c)
        def counter(events: Vector[ForgeEvent]) = events.collect {
          case f: ForgeEvent.Forged if f.slot == s => f.opCertCounter
        }
        assertEquals(counter(c.scheduled), counter(c.perSlot), "the certificate signed under")
        assertEquals(counter(c.perSlot), Vector.empty, "no block of replaced credentials")
      }
    }
  }

  /** The reloads that switched the credentials. */
  private def reloads(events: Vector[ForgeEvent]): Vector[ForgeEvent.KesReloaded] =
    events.collect { case r: ForgeEvent.KesReloaded => r }

  test("an early claim's attempt made again is admitted by the slot driver's take, as per slot") {
    // 5101 is led and claimed early, its attempt not admitted and held before the key. The clock
    // publishes 5101, and the slot driver takes it and awaits the claim. The clock finds 5102
    // unknown and, after its backoff, reads the wall clock moved back into period 50 and publishes
    // 5091; a reload installs another KES key under a certificate from period 50 (counter 0), taken
    // at relative period 0. The attempt goes on and, not admitted, ends with the key unmoved; made
    // again, admitted by the driver's take of 5101, it moves the key to 5101's period, as the
    // per-slot decision of 5101 does, and the slot is settled before the clock comes back to 5101:
    // its block is signed at 5101's relative period, 1, on both paths. (A certificate issued again
    // three seconds on, the clock still in period 50, was the probe of that move while a reload kept
    // the key in use; a reload now starts again from the file, as the reference's does (#1101, the
    // KES row of 2026-11-18), and it would meet the per-slot decision at its handover but the
    // scheduled run after it; `ForgeInterleavingSuite` covers it on the scheduled forger.)
    val s = BigInt(5101)
    val seed = seedLeading(Vector(s))
    val other = seed + 200
    val installed: Change = side =>
      side.way match
        case Way.Scheduled =>
          side.h.events.discrete
            .find(_.exists {
              case ForgeEvent.Clock(_: ClockTrace.CurrentSlotUnknown) => true
              case _                                                  => false
            })
            .compile
            .drain *> side.rewind(71.seconds) *>
            side.h.forger.clockSlot.discrete.find(_.exists(_ < s - 1)).compile.drain *>
            otherKes(other, 50, counter = 0)(side)
        case Way.PerSlot => side.rewind(10.seconds) *> otherKes(other, 50, counter = 0)(side)
    withHandle {
      Ref
        .of[IO, Option[Option[BigInt]]](None)
        .flatMap { published =>
          val settledAt: Change = side =>
            side.way match
              case Way.Scheduled => side.h.forger.clockSlot.get.flatMap(c => published.set(Some(c)))
              case Way.PerSlot   => IO.unit
          compared(
            Scenario(
              seed,
              alone,
              s - 2,
              s,
              known = slot => slot <= s || slot >= s + 1000,
              within = Vector(Forger.Point.Context(s) -> installed),
              before = Vector(s + 1 -> settledAt)
            )
          ).flatMap(c => published.get.map(c -> _))
        }
        .map { (c, published) =>
          def refused(events: Vector[ForgeEvent]) = events.collect {
            case r: ForgeEvent.KesReloadRefused => r
          }
          assertEquals(refused(c.scheduled), refused(c.perSlot), "the reloads refused")
          assertEquals(refused(c.perSlot), Vector.empty)
          assertEquals(reloads(c.scheduled), reloads(c.perSlot), "the reloads taken")
          same(c)
          def signed(events: Vector[ForgeEvent]) = events.collect {
            case f: ForgeEvent.Forged if f.slot == s => (f.opCertCounter, f.relativeKesPeriod)
          }
          assertEquals(signed(c.scheduled), signed(c.perSlot), "the certificate and period signed")
          assertEquals(signed(c.perSlot), Vector((BigInt(0), 1)), "at 5101's period")
          // the slot driver was not left waiting for the clock to come back to 5101
          assert(
            published.flatten.exists(_ < s - 1),
            s"5101 settled once the clock had published $published"
          )
        }
    }
  }

  // ---- what an operator sees of the slots not led (#1101, Q1; #1742)

  /** The scheduled forger's events from `from` to `until`, and its counters of epoch 5. */
  private def ran(
      p: Pool,
      from: BigInt,
      until: BigInt,
      forecastWindow: BigInt = 1000000
  ): IO[(Vector[ForgeEvent], ForgeEpochStats)] =
    cats.effect.testkit.TestControl.executeEmbed(
      withHandle {
        for
          h <- harness(
            p,
            alone(p),
            live = true,
            offsetMillis = ((from - 5000) * 1000).toLong,
            unbounded = true,
            forecastWindow = forecastWindow
          )
          fiber <- h.forger.run.start
          _ <- h
            .settled(until)
            .timeout(((until - from).toLong + 120).seconds)
            .guarantee(fiber.cancel)
          events <- h.seen
          stats <- h.forger.stats.epoch(5)
        yield (events, stats)
      }
    )

  private def traced[T <: ForgeTrace](events: Vector[ForgeEvent])(using
      t: scala.reflect.ClassTag[T]
  ): Vector[T] =
    events.collect { case ForgeEvent.Loop(t(trace)) => trace }

  test(
    "a slot not led logs startLeadershipCheck, stateInfo and nodeNotLeader and is counted; a led slot logs its whole sequence"
  ) {
    // the first slot, of KES period 50, is not led
    val first = BigInt(5000)
    val p = pool(kesStart = 50, seed = seedLeading(Nil, Vector(first)))
    ran(p, 5000, 5040).map { (events, stats) =>
      val led = traced[ForgeTrace.NodeIsLeader](events).map(_.slot)
      val notLed = traced[ForgeTrace.NodeNotLeader](events).map(_.slot)
      assert(led.nonEmpty && notLed.nonEmpty, s"$led $notLed")
      assertEquals((led ++ notLed).sorted, (BigInt(5000) to BigInt(5040)).toVector)
      // the counters as before: every slot checked, led or not, and once
      assertEquals(stats.slotsChecked, 41L)
      assertEquals(stats.leaderSlots, led.size.toLong)
      assertEquals(stats.notLeader, notLed.size.toLong)
      // `startLeadershipCheck` once in every slot, as the reference logs it (#1742); the
      // reference's Info and Debug lines of the slot's other steps only for a led slot
      assertEquals(
        traced[ForgeTrace.StartLeadershipCheck](events).map(_.slot).sorted,
        (BigInt(5000) to BigInt(5040)).toVector
      )
      assertEquals(traced[ForgeTrace.BlockContext](events).map(_.slot), led)
      assertEquals(traced[ForgeTrace.LedgerView](events).map(_.slot), led)
      // the KES key's state once in every slot, led or not, whose checks reach the key's update,
      // as the reference writes it every time it updates the key (`Block/Forging.hs` 213-226; #1742)
      val states = events.count(_.isInstanceOf[ForgeEvent.StateInfo])
      assertEquals(states, led.size + notLed.size)
      // each slot not led, its lines in the reference's order: its start, the key's state, its end
      notLed.foreach { slot =>
        val start = events.indexOf(ForgeEvent.Loop(ForgeTrace.StartLeadershipCheck(slot)))
        assert(start >= 0, events.toString)
        assert(events(start + 1).isInstanceOf[ForgeEvent.StateInfo], s"$slot $events")
        assertEquals(events(start + 2), ForgeEvent.Loop(ForgeTrace.NodeNotLeader(slot)))
      }
      assert(notLed.contains(first), notLed.toString)
    }
  }

  test("near the KES key's expiry stateInfo, in every slot whose checks reach the key, warns") {
    // a certificate from period 0: period 56 has six periods left, a Warning
    val p = pool(kesStart = 0, seed = 9)
    ran(p, 5600, 5620).map { (events, _) =>
      val states = events.collect { case ForgeEvent.StateInfo(info) => info }
      assertEquals(states.size, 21, "one per slot")
      assert(states.forall(_.remaining <= Forger.KesWarning), states.toString)
    }
  }

  test("a slot that a check before the leader check refuses logs its start and that check's line") {
    // from the origin the ledger view reaches the window itself: every slot from 5000 is beyond it
    val p = pool(kesStart = 50, seed = 9)
    ran(p, 5000, 5020, forecastWindow = 5000).map { (events, stats) =>
      val refused = traced[ForgeTrace.NoLedgerView](events).map(_.slot)
      assertEquals(refused, (BigInt(5000) to BigInt(5020)).toVector)
      assertEquals(traced[ForgeTrace.NodeNotLeader](events), Vector.empty)
      assertEquals(stats.noLedgerView, 21L)
      assertEquals(stats.slotsChecked, 21L)
      // every slot's start, once, before its refusal, whether the schedule leads it or not
      assertEquals(traced[ForgeTrace.StartLeadershipCheck](events).map(_.slot).sorted, refused)
      refused.foreach { slot =>
        val lines = events.collect { case ForgeEvent.Loop(t) if t.slot == slot => t.productPrefix }
        assertEquals(lines.headOption, Some("StartLeadershipCheck"), slot.toString)
      }
      // no KES state, the first slot of period 50 included: the reference writes it only when the
      // slot's checks reach the forge state's update (`Block/Forging.hs` 213-226; #1742)
      assertEquals(events.collect { case e: ForgeEvent.StateInfo => e }, Vector.empty)
    }
  }

  // The cursor and fill invariants of ouroboros-consensus d6856cd1 Mempool/PreparedTxs.hs:94-168.
  test(
    "W49 considers tickets once; rejected transactions leave room and the first ticket that fits neither block stops selection"
  ) {
    import xyz.kd5ujc.scarab.node.mempool.{ConwayEntries, EbMeasure, Entry, TxKit}
    val tx = ConwayEntries.held(TxKit.pay(1)._1)
    val entries = (1L to 5L).map(ticket => tx.copy(ticket = ticket)).toVector
    val initial = PreparedTxs(Vector.empty[Long], tx.measure, EbMeasure.of(tx.measure))
    def consider(kept: Vector[Long], batch: Vector[Entry]) =
      val accepted = batch.filterNot(_.ticket == 1)
      kept ++ accepted.map(_.ticket) -> accepted
    val first = initial.extend[cats.Id](entries)(consider)
    assertEquals(first.state, Vector(2L))
    assertEquals(first.lastTicket, 2L)
    assert(!first.full)
    val next = first.extend[cats.Id](entries)(consider)
    assertEquals(next.state, Vector(2L, 3L))
    assertEquals(next.lastTicket, 3L)
    val full = next.extend[cats.Id](entries)(consider)
    assert(full.full)
    assertEquals(full.state, next.state)
  }

  test(
    "W49 prepares a led slot after the prior slot, while zero lead always uses the slot-time fallback"
  ) {
    import xyz.kd5ujc.scarab.ledger.state.Word64
    import xyz.kd5ujc.scarab.protocol.ReferenceBuild
    // The first known slot has no preceding preparation; the same credentials lead the next slot.
    val first = BigInt(5000)
    def run(lead: Long, target: BigInt) = cats.effect.testkit.TestControl.executeEmbed(withHandle {
      val seed = seedLeading(Vector(first, target), ((first + 1) until target).toVector)
      val p = pool(kesStart = 50, seed = seed)
      for
        h <- harness(
          p,
          alone(p),
          live = true,
          unbounded = true,
          build = ReferenceBuild.Leios,
          preparedLead = Word64.fromUnsigned(lead)
        )
        fiber <- h.forger.run.start
        _ <- h.settled(target).guarantee(fiber.cancel)
        events <- h.events.get
      yield events
    })
    (run(1, first + 1), run(0, first + 1), run(3, first + 3)).tupled.map { (on, off, ahead) =>
      assertEquals(traced[ForgeTrace.ForgeUnprepared](on).map(_.slot), Vector(first))
      assertEquals(traced[ForgeTrace.ForgePrepared](on).map(_.slot), Vector(first + 1))
      assertEquals(traced[ForgeTrace.ForgeUnprepared](off).map(_.slot), Vector(first, first + 1))
      assertEquals(traced[ForgeTrace.ForgePrepared](off), Vector.empty)
      assertEquals(traced[ForgeTrace.ForgePrepared](ahead).map(_.slot), Vector(first + 3))
      assertEquals(traced[ForgeTrace.ForgeUnprepared](ahead).map(_.slot), Vector(first))
    }
  }

  test(
    "W49 consumes the prepared selection and signs the target era's header on an earlier-era predecessor"
  ) {
    import xyz.kd5ujc.scarab.consensus.VolatileChain
    import xyz.kd5ujc.scarab.consensus.state.{GenesisMirror, MirrorExtras, ProtocolState}
    import xyz.kd5ujc.scarab.ledger.{Block, HeaderVrf}
    import xyz.kd5ujc.scarab.ledger.rules.{EraNes, NativeRules}
    import xyz.kd5ujc.scarab.ledger.state.{EraTag, ShelleyBasedEra}
    import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

    def run[E <: EraTag](era: Era, major: Int)(using based: ShelleyBasedEra[E]) =
      cats.effect.testkit.TestControl.executeEmbed(withHandle {
        val p = pool(kesStart = 50, seed = 9)
        val staked = alone(p)
        val nes = NativeRules.stateIn[E](major, Vector.empty)
        val parent =
          nes.copy(es = nes.es.copy(snapshots = staked.es.snapshots), layout = staked.layout)
        val dep = ProtocolState.initial(era, Blake2b.hash256.hash(Bytes(Vector(7)))).dep
        for
          h <- harness(
            p,
            staked,
            live = true,
            unbounded = true,
            protocolVersion = (major, 0),
            build = ReferenceBuild.Leios
          )
          current <- h.chain
          consensus = current.state.extras match
            case MirrorExtras.InShelley(_, c) => c
            case other                        => fail(s"expected Shelley-based origin, got $other")
          start = GenesisMirror
            .of(mirrorEnv, EraNes.InEra(based, parent), dep, consensus)
            .fold(e => fail(e.toString), identity)
          _ <- h.ref.set(VolatileChain.genesis(geometry.k.toInt, start))
          worker <- h.forger.run.start
          _ <- h.settled(5024).guarantee(worker.cancel)
          events <- h.seen
          raws <- h.raws.get
        yield
          val slots = traced[ForgeTrace.ForgePrepared](events).map(_.slot).toSet
          assert(slots.nonEmpty, s"$era had no prepared leader: $events")
          val signed = events.collect { case f: ForgeEvent.Forged if slots(f.slot) => f }
          assertEquals(signed.map(_.slot).toSet, slots)
          signed.foreach { f =>
            val block = Block
              .decodeShelley(raws(f.hash), ReferenceBuild.Leios)
              .toOption
              .collect { case b: Block.Shelley => b }
              .get
            assertEquals(block.era, era)
            assertEquals(block.header.vrf.isInstanceOf[HeaderVrf.TPraos], era.usesTPraos)
          }
      })
    run(Era.Shelley, 2)(using ShelleyBasedEra.SShelley) *> run(Era.Babbage, 7)(using
      ShelleyBasedEra.SBabbage
    )
  }

  test("W49 rechecks prepared leadership against the VRF key leased at signing") {
    val slot = BigInt(5001)
    val old = seedLeading(Vector(slot))
    val replacement = seedLeading(Vector.empty, Vector(slot))
    cats.effect.testkit.TestControl.executeEmbed(withHandle {
      val p = pool(kesStart = 50, seed = old)
      for
        self <- Deferred[IO, Harness]
        reload <- Ref.of[IO, HotKeySource.Read[IO]](found(p, old))
        prepared <- Ref.of[IO, Boolean](false)
        h <- harness(
          p,
          alone(p),
          live = true,
          unbounded = true,
          build = xyz.kd5ujc.scarab.protocol.ReferenceBuild.Leios,
          source = Some(keysFrom(reload)),
          pause = Some {
            case Forger.Point.Preparing(`slot`, _) => prepared.set(true)
            case Forger.Point.Checking(`slot`) =>
              reload.set(
                HotKeySource.Read.Found(
                  HotCredentials(kesOf(old), p.creds.opCert, p.creds.coldVkey),
                  vrfOf(replacement),
                  IO.unit
                )
              ) *> self.get.flatMap(_.forger.reload).map(r => assertEquals(r, Right(())))
            case _ => IO.unit
          }
        )
        _ <- self.complete(h)
        worker <- h.forger.run.start
        _ <- h.settled(slot).guarantee(worker.cancel)
        used <- prepared.get
        seen <- h.seen
      yield
        assert(used)
        assert(seen.contains(ForgeEvent.Loop(ForgeTrace.NodeNotLeader(slot))))
        assert(!seen.exists { case f: ForgeEvent.Forged => f.slot == slot; case _ => false })
    })
  }

  test("a W49 preparation that rolls back to an unsupported era releases the slot driver") {
    import xyz.kd5ujc.scarab.consensus.VolatileChain
    import xyz.kd5ujc.scarab.consensus.state.{ByronMirror, MirrorExtras}
    import xyz.kd5ujc.scarab.protocol.ReferenceBuild
    val first = BigInt(5000)
    val slot = first + 1
    val p = pool(kesStart = 50, seed = seedLeading(Vector(first, slot)))
    cats.effect.testkit.TestControl.executeEmbed(withHandle {
      for
        rollback <- Deferred[IO, IO[Unit]]
        moved <- Ref.of[IO, Boolean](false)
        h <- harness(
          p,
          alone(p),
          live = true,
          unbounded = true,
          build = ReferenceBuild.Leios,
          pause = Some {
            case Forger.Point.Preparing(`slot`, _) => rollback.get.flatten *> moved.set(true)
            case _                                 => IO.unit
          }
        )
        current <- h.chain
        start = current.state
        consensus = start.extras match
          case MirrorExtras.InShelley(_, c) => c
          case other                        => fail(s"expected Conway origin, got $other")
        byron = ByronMirror
          .of(
            mirrorEnv,
            None,
            start.ext.headerState.chainDep.current.state,
            consensus,
            start.provenance
          )
          .fold(e => fail(e.toString), identity)
        _ <- rollback.complete(h.ref.set(VolatileChain.genesis(geometry.k.toInt, byron)))
        worker <- h.forger.run.start
        _ <- h.settled(slot).guarantee(worker.cancel)
        switched <- moved.get
        chain <- h.chain
      yield
        assert(switched)
        assert(chain.blocks.isEmpty)
    })
  }

  test("W49 starts preparation again on a replacement tip and signs on that predecessor") {
    import xyz.kd5ujc.scarab.protocol.{ChainSync, ReferenceBuild}
    val first = BigInt(5000)
    val target = first + 1
    val seed = seedLeading(Vector(first, target))
    cats.effect.testkit.TestControl.executeEmbed(withHandle {
      val p = pool(kesStart = 50, seed = seed)
      for
        rollBack <- cats.effect.Deferred[IO, IO[Unit]]
        tips <- cats.effect.Ref.of[IO, Vector[ChainSync.Point]](Vector.empty)
        h <- harness(
          p,
          alone(p),
          live = true,
          unbounded = true,
          build = ReferenceBuild.Leios,
          pause = Some {
            case Forger.Point.Preparing(`target`, tip) =>
              tips.update(_ :+ tip) *> rollBack.get.flatten.whenA(tip != ChainSync.Point.Origin)
            case _ => IO.unit
          }
        )
        initial <- h.chain
        _ <- rollBack.complete(h.ref.set(initial))
        fiber <- h.forger.run.start
        _ <- h.settled(target).guarantee(fiber.cancel)
        seen <- h.events.get
        preparedOn <- tips.get
        chain <- h.chain
      yield
        assertEquals(preparedOn.size, 2)
        assert(preparedOn.head != ChainSync.Point.Origin)
        assertEquals(preparedOn.last, ChainSync.Point.Origin)
        assertEquals(traced[ForgeTrace.ForgePrepared](seen).map(_.slot), Vector(target))
        assertEquals(chain.blocks.map(_._1.slot), Vector(target))
    })
  }

  // The look ahead of a slot the schedule leads takes the schedule's certificate, as the forging
  // fiber's check does (decision 5): a proof made again there delays the preparation by the proof's
  // time, which for a LaV key on the JVM can exceed the slot, and the block is then signed with
  // the selection empty
  test("W49 prepares a slot the schedule leads with the schedule's proof, made once") {
    import xyz.kd5ujc.scarab.protocol.ReferenceBuild
    val first = BigInt(5000)
    val target = first + 1
    val base = pool(kesStart = 50, seed = seedLeading(Vector(first, target)))
    val recorded = Recorded(base.creds.vrf)
    val p = base.copy(creds = base.creds.copy(vrf = recorded))
    val epoch = geometry.epochOf(target)
    def proven(schedules: LeaderSchedule.Schedules) =
      schedules.epoch(epoch).exists(e => e.led.contains(first) && e.led.contains(target))
    cats.effect.testkit.TestControl.executeEmbed(withHandle {
      for
        self <- Deferred[IO, Harness]
        h <- harness(
          p,
          alone(p),
          live = true,
          unbounded = true,
          build = ReferenceBuild.Leios,
          // the first slot waits until the schedule has proved both led slots
          pause = Some {
            case Forger.Point.Updating(`first`) =>
              self.get.flatMap(
                _.forger.schedule.schedules.discrete.find(proven).compile.drain
              )
            case _ => IO.unit
          }
        )
        _ <- self.complete(h)
        fiber <- h.forger.run.start
        _ <- h.settled(target).guarantee(fiber.cancel)
        seen <- h.events.get
        schedules <- h.forger.schedule.schedules.get
      yield
        val cert = schedules.epoch(epoch).flatMap(_.led.get(target))
        assert(cert.isDefined, "the schedule leads the slot")
        assertEquals(traced[ForgeTrace.ForgePrepared](seen).map(_.slot), Vector(target))
        assertEquals(
          cert.toVector.flatMap(c => recorded.proved.filter(_ == c.output)).size,
          1,
          "the slot's proofs: the schedule's alone"
        )
    })
  }

  // W50's forging loop forges a slot its look-ahead found led even when the preparation ends after
  // the slot's onset (consensus e77b540d `NodeKernel/Forge.hs` 126-127 and 165-173): a slot driver
  // held there past the onset of the slot after it forges the slot late, then goes on from the
  // clock's slot
  test("W50 forges late a slot the look-ahead found led, the driver held past the slot after it") {
    import xyz.kd5ujc.scarab.protocol.ReferenceBuild
    val target = BigInt(5002)
    val p = pool(kesStart = 50, seed = seedLeading(Vector(target), Vector(target + 1)))
    cats.effect.testkit.TestControl.executeEmbed(withHandle {
      for
        self <- Deferred[IO, Harness]
        // the look-ahead of the slot, made from the slot before it, held until the clock has
        // published the slot after it, as a slow proof held it
        h <- harness(
          p,
          alone(p),
          live = true,
          unbounded = true,
          build = ReferenceBuild.Leios,
          pause = Some {
            case Forger.Point.Preparing(`target`, _) => self.get.flatMap(_.clocked(target + 1))
            case _                                   => IO.unit
          }
        )
        _ <- self.complete(h)
        fiber <- h.forger.run.start
        _ <- h.settled(target + 1).guarantee(fiber.cancel)
        seen <- h.events.get
        chain <- h.chain
      yield
        assertEquals(
          traced[ForgeTrace.ForgedBlock](seen).map(_.slot).filter(_ >= target),
          Vector(target)
        )
        assertEquals(chain.blocks.map(_._1.slot).filter(_ >= target), Vector(target))
        assertEquals(
          endedIn(seen).filter(s => s >= target && s <= target + 1),
          Vector(target, target + 1),
          "the slot ended late, then the slot after it"
        )
    })
  }

  // a slot driver held from before the look-ahead of a led slot until the slot after it has begun
  // passes the slot over, as W50's loop passes over a slot it has not looked at (`lookAhead`,
  // `NodeKernel/Forge.hs` 160-164); Scarab says so and counts it
  test("a led slot the driver passed over without looking at it is said and counted, not forged") {
    import xyz.kd5ujc.scarab.protocol.ReferenceBuild
    val target = BigInt(5003)
    val held = target - 2
    val p =
      pool(kesStart = 50, seed = seedLeading(Vector(target), Vector(held, target - 1, target + 1)))
    val epoch = geometry.epochOf(target)
    cats.effect.testkit.TestControl.executeEmbed(withHandle {
      for
        self <- Deferred[IO, Harness]
        // the slot two before it held, once the schedule leads the slot, until the clock has
        // published the slot after it
        h <- harness(
          p,
          alone(p),
          live = true,
          unbounded = true,
          build = ReferenceBuild.Leios,
          pause = Some {
            case Forger.Point.Updating(`held`) =>
              self.get.flatMap(h =>
                h.forger.schedule.schedules.discrete
                  .find(_.epoch(epoch).exists(_.led.contains(target)))
                  .compile
                  .drain *> h.clocked(target + 1)
              )
            case _ => IO.unit
          }
        )
        _ <- self.complete(h)
        fiber <- h.forger.run.start
        _ <- h.settled(target + 1).guarantee(fiber.cancel)
        seen <- h.events.get
        total <- h.forger.stats.total
      yield
        assertEquals(seen.collect { case ForgeEvent.LedSlotPassed(s) => s }, Vector(target))
        assertEquals(total.ledSlotsPassed, 1L)
        assertEquals(
          traced[ForgeTrace.ForgedBlock](seen).map(_.slot).filter(_ >= held),
          Vector.empty[BigInt]
        )
        assertEquals(
          endedIn(seen).filter(s => s >= held && s <= target + 1),
          Vector(held, target + 1),
          "the slot held, then the clock's slot"
        )
    })
  }

  test("a block forged ahead of its slot keeps its time: forged before the onset, adopted after") {
    val p = pool(kesStart = 50, seed = 9)
    cats.effect.testkit.TestControl.executeEmbed(
      withHandle {
        for
          h <- harness(p, alone(p), live = true, unbounded = true)
          fiber <- h.forger.run.start
          _ <- h.settled(5020).timeout(2.minutes).guarantee(fiber.cancel)
          stamped <- h.stamped.get
        yield
          val forged = stamped.collect { case (at, f: ForgeEvent.Forged) => f.slot -> at }
          val adopted = stamped.collect {
            case (at, ForgeEvent.Loop(ForgeTrace.AdoptedBlock(slot, _, _, _))) => slot -> at
          }
          // the first slot is forged at once; the later led slots ahead of their onsets
          val ahead = forged.filter((slot, at) => at.isBefore(geometry.slotStart(slot)))
          assert(ahead.size >= forged.size - 1 && ahead.nonEmpty, forged.toString)
          assert(
            adopted.forall((slot, at) => !at.isBefore(geometry.slotStart(slot))),
            adopted.toString
          )
      }
    )
  }

  test(
    "a transaction withheld by a discarded early attempt stays in the mempool for the re-forge"
  ) {
    // the early attempt of the slot, on its first parent, has no verdict on a held registration
    // (a quantity beyond the ledger's range, which no chain state holds: the pool's snapshot of
    // that attempt withholds it): it would leave the mempool; before the onset a block of the slot
    // before moves the tip, the attempt is discarded, and the slot is forged again on the new
    // parent, where the registration applies
    import xyz.kd5ujc.scarab.node.mempool.TxKit.*
    val keyHash = Bytes.fromArray(Array.fill(28)(9.toByte))
    val certificate =
      head(4, 1) ++ head(4, 2) ++ head(0, 0) ++ head(4, 2) ++ head(0, 0) ++ bstr(keyHash)
    // 100 ada in, 97 out, a fee of 1 and the key deposit of 2
    val (registration, id) = TxKit.tx(
      Vector(xyz.kd5ujc.scarab.ledger.TestLedger.txIn(1)),
      Vector(bob.address() -> BigInt(97000000)),
      BigInt(1000000),
      Vector(alice),
      certificates = certificate
    )
    val s = pair.slot
    val b = pool(kesStart = 50, seed = pair.b)
    val outOfRange = xyz.kd5ujc.scarab.ledger.state.VocabError
      .OutOfRange(xyz.kd5ujc.scarab.ledger.state.VocabError.Kind.CompactCoin, BigInt(1) << 64)
    val withheldEarly: ConwaySnapshots[IO] => ConwaySnapshots[IO] = pooled =>
      new ConwaySnapshots[IO]:
        def forSlot(
            ticked: xyz.kd5ujc.scarab.node.mempool.ConwayPoolLedger,
            tip: xyz.kd5ujc.scarab.protocol.ChainSync.Point,
            slot: BigInt,
            clock: xyz.kd5ujc.scarab.ledger.PosixClock
        )(using cats.mtl.Raise[IO, xyz.kd5ujc.scarab.ledger.StorageError]) =
          pooled.forSlot(ticked, tip, slot, clock).map { snapshot =>
            tip match
              case xyz.kd5ujc.scarab.protocol.ChainSync.Point.Block(at, _) if at.value == s - 1 =>
                snapshot
              case _ if slot == s =>
                ConwaySnapshot(
                  snapshot.held.filterNot(_.admitted.read.id == id),
                  snapshot.withheld.updated(
                    id,
                    xyz.kd5ujc.scarab.node.mempool.Rejection.Ledger(
                      xyz.kd5ujc.scarab.ledger.LedgerFailure.StateOutOfRange(id, outOfRange)
                    )
                  )
                )
              case _ => snapshot
          }
    withHandle {
      compared(
        Scenario(
          pair.a,
          halves(b),
          s - 1,
          s + 1,
          setup = side => side.h.mempool.add(registration, Source.Local).void,
          selection = Some(withheldEarly),
          at = Vector((Forger.Point.Signed(s), s, fromOther(b, s - 1)))
        )
      ).map { c =>
        same(c)
        assertEquals(c.scheduledMempool, c.perSlotMempool, "the mempool at the end")
        assert(
          c.scheduled.exists {
            case ForgeEvent.Forged(slot, _, _, _, _, txs, _, _, _, _, _, _) =>
              slot == s && txs.contains(id)
            case _ => false
          },
          "the re-forged block holds the registration"
        )
      }
    }
  }
