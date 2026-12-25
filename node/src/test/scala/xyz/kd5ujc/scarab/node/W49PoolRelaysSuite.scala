// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.{Deferred, IO, Ref, Resource}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import com.comcast.ip4s.*
import fs2.concurrent.SignallingRef
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.node.log.{NodeEvent, Traced}
import xyz.kd5ujc.scarab.ledger.{LedgerRelay, RelayPort}
import xyz.kd5ujc.scarab.network.{FailsOnUncaught, NodeAddresses, SocketFamily}
import xyz.kd5ujc.scarab.network.selection.{AfterSlot, DiffusionMode, UseLedgerPeers}
import xyz.kd5ujc.scarab.network.egress.{W49EgressBudget, W49PoolAllowances}

/** Source-bound W49 PoolRelays.hs:137-246,318-442 (ouroboros-network 7732e7ec). */
class W49PoolRelaysSuite extends FailsOnUncaught:
  private def ip(value: String) = IpAddress.fromString(value).getOrElse(fail(value))

  test("pool relay discovery requires responder mode, a listening socket and an egress budget") {
    val listener = NodeAddresses
      .listening(SocketAddress[IpAddress](ip"127.0.0.1", port"3002"))
      .fold(e => fail(e.toString), identity)
    val setting = UseLedgerPeers.Disabled
    for
      budget <- W49EgressBudget.create[IO](
        W49EgressBudget.Config(1000000, 262144, None, 0.10, 0.15)
      )
      meter <- W49PoolAllowances.create[IO, IpAddress, LedgerRelay](
        budget,
        IO.pure(W49PoolAllowances.Reading(0, 1000))
      )
      initiating <- W49PoolRelays
        .configure[IO](Some(meter), DiffusionMode.InitiatorAndResponder, None, setting)
      unbudgeted <- W49PoolRelays
        .configure[IO](None, DiffusionMode.InitiatorAndResponder, Some(listener), setting)
      listening <- W49PoolRelays.configure[IO](
        Some(meter),
        DiffusionMode.InitiatorAndResponder,
        Some(listener),
        setting
      )
      configured = NodeConfig
        .parse(xyz.kd5ujc.scarab.protocol.ReferenceBuild.Leios)(
          """{"DiffusionMode":"InitiatorOnly","EgressBudgetMbps":250}"""
        )
        .fold(e => fail(e.message), identity)
      mode = configured.settings.diffusionMode.getOrElse(fail("missing node diffusion mode"))
      outboundOnly <- W49PoolRelays
        .configure[IO](Some(meter), mode, Some(listener), setting)
      initial <- listening.traverse(_.setting.get)
    yield
      assertEquals(initiating.isEmpty, true)
      assertEquals(unbudgeted.isEmpty, true)
      assertEquals(outboundOnly.isEmpty, true)
      assertEquals(initial, Some(setting))
  }

  test("rounds select every pool's first address before a second; patches include crossings") {
    val a = ip("192.0.2.1")
    val b = ip("192.0.2.2")
    val c = ip("192.0.2.3")
    val old =
      W49PoolRelays.Routes.empty.added(Vector(a -> (0, 0), b -> (1, 0), a -> (0, 1), c -> (1, 1)))
    val before = old.index(2)
    assertEquals(before, Map(a -> Vector(0, 1), b -> Vector(0)))
    val arrived = ip("2001:db8::1")
    val fresh = old.added(Vector(arrived -> (0, 2)))
    val updated = fresh.changes(old, Set(arrived), 1, 2).foldLeft(before) { case (m, (addr, ps)) =>
      if ps.isEmpty then m.removed(addr) else m.updated(addr, ps)
    }
    assertEquals(updated, Map(a -> Vector(0, 1), arrived -> Vector(2)))
    assertEquals(updated, fresh.index(2))
    assertEquals(fresh.removed(Vector(arrived -> (0, 2))).index(2), before)
  }

  test(
    "the pool poll bounds SRV/A/AAAA, preserves transient failures and clears definitive replies"
  ) {
    val port = RelayPort.fromInt(3001).getOrElse(fail("port"))
    val named = DnsName.fullyQualified("relay.example")
    val srv = DnsName.fullyQualified("_cardano._tcp.pool.example")
    val other = DnsName.fullyQualified("other.example")
    val ipv4 = (1 to 12).toVector.map(i => DnsAddressRecord(ip(s"192.0.2.$i"), 120.seconds))
    val ipv6 = DnsAddressRecord(ip("2001:db8::1"), 120.seconds)
    val pools = Vector(
      NonEmptyVector
        .of[LedgerRelay](LedgerRelay.Srv("pool.example"), LedgerRelay.Domain("relay.example", port))
    )
    for
      budget <- W49EgressBudget.create[IO](
        W49EgressBudget.Config(1000000, 262144, None, 0.10, 0.15)
      )
      meter <- W49PoolAllowances.create[IO, IpAddress, LedgerRelay](
        budget,
        IO.pure(W49PoolAllowances.Reading(0, 1000))
      )
      known <- Ref.of[IO, W49PoolRelays.Known](W49PoolRelays.Known(Map.empty, Map.empty))
      mode <- Ref.of[IO, Option[Throwable]](None)
      dns = new PeerDns[IO]:
        def services(name: DnsName) = IO.pure(
          Right(
            Vector(
              DnsServiceRecord(3, 0, 3001, named, 60.seconds),
              DnsServiceRecord(1, 0, 3001, other, 60.seconds)
            )
          )
        )
        def addresses(name: DnsName) = mode.get.map {
          case Some(failure) =>
            DnsAddressAnswer(
              Vector.empty,
              Vector(
                DnsLookupFailure(name, DnsRecordType.A, failure),
                DnsLookupFailure(name, DnsRecordType.AAAA, failure)
              )
            )
          case None => DnsAddressAnswer(ipv4.reverse :+ ipv6, Vector.empty)
        }
      poll = (ps: Vector[NonEmptyVector[LedgerRelay]]) =>
        W49PoolRelays.poll(
          ps,
          known,
          Resource.pure[IO, Option[PeerDns[IO]]](Some(dns)),
          NodeAddresses.none,
          meter,
          err => IO(fail(err.toString))
        )
      first <- poll(pools)
      full <- known.get
      _ <- mode.set(Some(new java.util.concurrent.TimeoutException))
      _ <- poll(pools)
      kept <- known.get
      _ <- mode.set(Some(new org.xbill.DNS.TextParseException("invalid name")))
      _ <- poll(pools)
      cleared <- known.get
      empty <- poll(Vector.empty)
    yield
      assertEquals(first, 4019.seconds)
      assertEquals(full.targets.get(srv), Some(Vector(other, named)))
      assertEquals(full.ips.get(named -> SocketFamily.Inet), Some(ipv4.take(8).map(_.address)))
      assertEquals(full.ips.get(named -> SocketFamily.Inet6), Some(Vector(ipv6.address)))
      assertEquals(kept, full)
      assertEquals(cleared.ips.size, 0)
      assertEquals(empty, 61.seconds)
  }

  test("a changed setting ends a poll at once, and keeps what the last whole poll knew") {
    def name(n: String) = DnsName.fullyQualified(n)
    def at(n: String, address: String) = (name(n), SocketFamily.Inet) -> Vector(ip(address))
    val port = RelayPort.fromInt(3001).getOrElse(fail("port"))
    val pools = Vector(NonEmptyVector.one[LedgerRelay](LedgerRelay.Domain("new.example", port)))
    val settled = W49PoolRelays.Known(Map.empty, Map(at("old.example", "192.0.2.1")))
    // learned by a poll ended before, and of neither list
    val before = settled.copy(ips = settled.ips + at("stray.example", "192.0.2.2"))
    val use = UseLedgerPeers.Use(AfterSlot.Always)
    def polls(second: IO[Unit]) =
      for
        setting <- SignallingRef[IO, UseLedgerPeers](use)
        known <- Ref.of[IO, W49PoolRelays.Known](before)
        ended <- Ref.of[IO, Boolean](false)
        cleared <- Ref.of[IO, Vector[Boolean]](Vector.empty)
        // the pools' credit goes first, and not only once the lookups have ended
        clear = ended.get.flatMap(e => cleared.update(_ :+ e))
        learn = known.update(k => k.copy(ips = k.ips + at("new.example", "192.0.2.3")))
        poll = (learn *> IO.never[FiniteDuration]).onCancel(ended.set(true))
        (wait, took) <- (
          W49PoolRelays.pollUnder(use, setting, known, settled, pools, clear)(poll),
          second *> setting.set(UseLedgerPeers.Disabled)
        ).parMapN((wait, _) => wait).timed.map(_.swap)
        kept <- known.get
        stopped <- ended.get
        whole <- W49PoolRelays
          .pollUnder(UseLedgerPeers.Disabled, setting, known, settled, pools, clear)(
            IO.pure(61.seconds)
          )
        pruned <- known.get
        clears <- cleared.get
      yield
        assertEquals((wait, took, stopped), (None, 1.second, true))
        assertEquals(kept.ips, settled.ips + at("new.example", "192.0.2.3"))
        assertEquals(clears, Vector(false))
        // a whole poll keeps the names of its list only
        assertEquals(whole, Some(61.seconds))
        assertEquals(pruned.ips, Map(at("new.example", "192.0.2.3")))
    for
      second <- Deferred[IO, Unit]
      control <- TestControl.execute(polls(second.get))
      _ <- control.tick *> control.advanceAndTick(1.second) *> second.complete(())
      _ <- control.tickAll
      ended <- control.results
      _ <- ended.fold(IO(fail("the poll did not end")))(
        _.fold(IO(fail("canceled")), IO.raiseError, IO.pure)
      )
    yield ()
  }

  test(
    "the credit is cleared whole, and the change kept, also where the poll ends as the clear waits"
  ) {
    val use = UseLedgerPeers.Use(AfterSlot.Always)
    def run(budget: IO[Unit]) =
      for
        setting <- SignallingRef[IO, UseLedgerPeers](UseLedgerPeers.Disabled)
        known <- Ref.of[IO, W49PoolRelays.Known](W49PoolRelays.Known.empty)
        begun <- Deferred[IO, Unit]
        cleared <- Ref.of[IO, Boolean](false)
        clear = begun.complete(()) *> budget *> cleared.set(true)
        // the poll ends, and ledger peers are back, while the clear waits for the budget
        poll = begun.get *> setting.set(use).as(61.seconds)
        ended <- W49PoolRelays
          .pollUnder(use, setting, known, W49PoolRelays.Known.empty, Vector.empty, clear)(poll)
        done <- cleared.get
      yield
        assert(done, "the clear was canceled")
        assertEquals(ended, None, "the next poll does not follow at once")
    for
      budget <- Deferred[IO, Unit]
      control <- TestControl.execute(run(budget.get))
      _ <- control.tickAll *> budget.complete(()) *> control.tickAll
      ended <- control.results
      _ <- ended.fold(IO(fail("the poll did not end")))(
        _.fold(IO(fail("canceled")), IO.raiseError, IO.pure)
      )
    yield ()
  }

  test("a name error of one record type drops what the other type kept") {
    val name = DnsName.fullyQualified("relay.example")
    val port = RelayPort.fromInt(3001).getOrElse(fail("port"))
    val pools = Vector(NonEmptyVector.one[LedgerRelay](LedgerRelay.Domain("relay.example", port)))
    def held(cause: Throwable) =
      val dns = new PeerDns[IO]:
        def services(d: DnsName) = IO.pure(Right(Vector.empty))
        def addresses(d: DnsName) = IO.pure(
          DnsAddressAnswer(
            Vector.empty,
            Vector(
              DnsLookupFailure(d, DnsRecordType.A, cause),
              DnsLookupFailure(d, DnsRecordType.AAAA, new java.util.concurrent.TimeoutException)
            )
          )
        )
      for
        budget <- W49EgressBudget.create[IO](
          W49EgressBudget.Config(1000000, 262144, None, 0.1, 0.15)
        )
        meter <- W49PoolAllowances.create[IO, IpAddress, LedgerRelay](
          budget,
          IO.pure(W49PoolAllowances.Reading(0, 1000))
        )
        known <- Ref.of[IO, W49PoolRelays.Known](
          W49PoolRelays.Known(
            Map.empty,
            Map(
              (name, SocketFamily.Inet) -> Vector(ip("192.0.2.1")),
              (name, SocketFamily.Inet6) -> Vector(ip("2001:db8::1"))
            )
          )
        )
        _ <- W49PoolRelays.poll(
          pools,
          known,
          Resource.pure[IO, Option[PeerDns[IO]]](Some(dns)),
          NodeAddresses.none,
          meter,
          err => IO(fail(err.toString))
        )
        left <- known.get
      yield left.ips.size
    held(new org.xbill.DNS.TextParseException("invalid name")).assertEquals(0) *>
      held(new java.util.concurrent.TimeoutException).assertEquals(2)
  }

  test(
    "a failed resolver acquisition retains known addresses and retries both families concurrently"
  ) {
    val name = DnsName.fullyQualified("relay.example")
    val port = RelayPort.fromInt(3001).getOrElse(fail("port"))
    val pools = Vector(NonEmptyVector.one[LedgerRelay](LedgerRelay.Domain("relay.example", port)))
    val cached =
      W49PoolRelays.Known(Map.empty, Map((name, SocketFamily.Inet) -> Vector(ip"192.0.2.1")))
    val v4 = DnsAddressRecord(ip"192.0.2.2", 60.seconds)
    val v6 = DnsAddressRecord(ip"2001:db8::1", 60.seconds)
    val failure = new java.io.IOException("resolver unavailable")
    TestControl.executeEmbed {
      for
        budget <- W49EgressBudget.create[IO](
          W49EgressBudget.Config(1000000, 262144, None, 0.10, 0.15)
        )
        rebuilds <- Ref.of[IO, Int](0)
        meter <- W49PoolAllowances.create[IO, IpAddress, LedgerRelay](
          budget,
          rebuilds.update(_ + 1).as(W49PoolAllowances.Reading(0, 1000))
        )
        known <- Ref.of[IO, W49PoolRelays.Known](cached)
        a <- Deferred[IO, Unit]
        aaaa <- Deferred[IO, Unit]
        dns = new PeerDns[IO]:
          def services(d: DnsName) = IO.pure(Right(Vector.empty))
          def addresses(d: DnsName) = IO.raiseError(new AssertionError("expected family lookup"))
          override def forFamily(d: DnsName, family: SocketFamily)(using cats.Functor[IO]) =
            family match
              case SocketFamily.Inet =>
                a.complete(()) *> aaaa.get.as(DnsAddressAnswer(Vector(v4), Vector.empty))
              case SocketFamily.Inet6 =>
                aaaa.complete(()) *> a.get.as(DnsAddressAnswer(Vector(v6), Vector.empty))
        attempts <- Ref.of[IO, Int](0)
        releases <- Ref.of[IO, Int](0)
        errors <- Ref.of[IO, Vector[PoolResolverFailure]](Vector.empty)
        resource = Resource.make(attempts.getAndUpdate(_ + 1).flatMap {
          case 0 => IO.raiseError[PeerDns[IO]](failure)
          case _ => IO.pure[PeerDns[IO]](dns)
        })(_ => releases.update(_ + 1))
        poll = W49PoolRelays.poll(
          pools,
          known,
          resource.map(Some(_)),
          NodeAddresses.none,
          meter,
          e => errors.update(_ :+ e)
        )
        absent <- W49PoolRelays.poll(
          pools,
          known,
          Resource.pure[IO, Option[PeerDns[IO]]](None),
          NodeAddresses.none,
          meter,
          e => errors.update(_ :+ e)
        )
        afterAbsent <- known.get
        retry <- poll
        retained <- known.get
        published <- rebuilds.get
        normal <- poll
        fresh <- known.get
        traced <- errors.get
        tries <- attempts.get
        closed <- releases.get
      yield
        assertEquals(absent, 61.seconds)
        assertEquals(afterAbsent, cached)
        assertEquals(retry, 61.seconds)
        assertEquals(retained, cached)
        assertEquals(published, 2)
        assertEquals(
          traced,
          Vector(PoolResolverFailure.BadConfiguration, PoolResolverFailure.Resolver(failure))
        )
        val reasons = traced.map { status =>
          val event = NodeEvent.LedgerPeers(LedgerPeersTrace.PoolRelaysResolveFailed(status))
          summon[Traced[NodeEvent]].line(event).fields.toMap.get("reason").flatMap(_.asString)
        }
        assertEquals(reasons, Vector(Some("BadConfiguration"), Some(failure.toString)))
        assertEquals(normal, 4019.seconds)
        assertEquals(fresh.ips.get(name -> SocketFamily.Inet), Some(Vector(v4.address)))
        assertEquals(fresh.ips.get(name -> SocketFamily.Inet6), Some(Vector(v6.address)))
        assertEquals((tries, closed), (3, 2))
    }
  }
