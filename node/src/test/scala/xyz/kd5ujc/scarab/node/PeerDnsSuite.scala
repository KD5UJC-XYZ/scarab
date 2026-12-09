// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.{Clock, Deferred, IO, Ref, Resource}
import cats.effect.std.Queue
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import com.comcast.ip4s.{Host, IpAddress, SocketAddress, host, ipv4, port}
import java.net.{DatagramPacket, DatagramSocket, InetAddress, InetSocketAddress}
import java.util.concurrent.{CompletableFuture, CompletionStage, Executor, Executors}
import java.util.concurrent.atomic.AtomicInteger
import org.xbill.DNS.{
  ARecord,
  CNAMERecord,
  Cache,
  DClass,
  EDNSOption,
  ExtendedResolver,
  Flags,
  Message,
  Resolver,
  Section,
  SimpleResolver,
  TSIG,
  Type
}
import org.xbill.DNS.lookup.LookupSession
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.ledger.{GovernorFault, LedgerRelay, RelayPort, StorageError}
import xyz.kd5ujc.scarab.network.{NodeAddresses, SocketFamily}
import xyz.kd5ujc.scarab.network.egress.{W49EgressBudget, W49PoolAllowances}
import xyz.kd5ujc.scarab.network.selection.*

class PeerDnsSuite extends munit.CatsEffectSuite:
  private def name(value: String): IO[DnsName] =
    DnsName.from(value).fold(error => IO.raiseError(error.cause), IO.pure)

  private def refreshLocalCache(
      cache: LocalRootDnsCache.State[NodeRootProvider.LocalDnsKey, NodeRootProvider.Addr],
      keys: Vector[NodeRootProvider.LocalDnsKey],
      entries: Vector[NodeRootProvider.LocalDnsEntry],
      dns: PeerDns[IO],
      rng: Ref[IO, Rng],
      now: FiniteDuration
  ): IO[LocalRootDnsCache.State[NodeRootProvider.LocalDnsKey, NodeRootProvider.Addr]] =
    val due = LocalRootDnsCache.due(cache, keys, now)
    due
      .traverse { request =>
        entries.find(_.key == request.key).traverse { entry =>
          NodeRootProvider.resolveLocalDns(entry, dns, rng).map(request -> _)
        }
      }
      .map(_.flatten)
      .flatMap(_.foldLeftM(cache) { case (current, (request, result)) =>
        LocalRootDnsCache
          .complete(current, request, now, result)
          .fold(error => fail(s"unexpected stale cache request: $error"), IO.pure)
      })

  test("A and AAAA retain successful addresses and each record's clipped TTL") {
    for
      domain <- name("peer.example")
      address <- IO.fromOption(Some(ipv4"192.0.2.10"))(new AssertionError("test address"))
      combined = PeerDns.combineAddresses(
        Right(Vector(DnsAddressRecord(address, 75.seconds))),
        Left(DnsLookupFailure(domain, DnsRecordType.AAAA, new java.io.IOException("no AAAA")))
      )
      _ <- IO(assertEquals(combined.records, Vector(DnsAddressRecord(address, 75.seconds))))
      _ <- IO(assertEquals(combined.failures.map(_.recordType), Vector(DnsRecordType.AAAA)))
    yield ()
  }

  test("positive DNS TTLs are clipped to the reference interval") {
    IO {
      assertEquals(PeerDns.clippedTtl(0L), 60.seconds)
      assertEquals(PeerDns.clippedTtl(60L), 60.seconds)
      assertEquals(PeerDns.clippedTtl(901L), 900.seconds)
    }
  }

  test("a resolver failure stays typed and a decoder defect completes the async boundary") {
    for
      domain <- name("lookup.example")
      resolverFailure = new java.io.IOException("resolver unavailable")
      decodedFailure = new IllegalStateException("record decoder defect")
      failed = PeerDns.lookupCompletion(
        domain,
        DnsRecordType.A,
        Some(resolverFailure),
        Vector.empty[Int]
      )
      defect = PeerDns.lookupCompletion(
        domain,
        DnsRecordType.A,
        None,
        throw decodedFailure
      )
      _ <- IO(
        assertEquals(
          failed,
          Right(Left(DnsLookupFailure(domain, DnsRecordType.A, resolverFailure)))
        )
      )
      _ <- IO(assertEquals(defect, Left(decodedFailure)))
    yield ()
  }

  test("a resolver stage that never completes times out and is canceled") {
    for
      domain <- name("never.example")
      stage = new CompletableFuture[Vector[Int]]()
      result <- TestControl.executeEmbed(
        PeerDns.awaitLookup[IO, Vector[Int], Vector[Int]](domain, DnsRecordType.A, stage, identity)
      )
      _ <- IO(
        assert(result.swap.exists(_.cause.isInstanceOf[java.util.concurrent.TimeoutException]))
      )
      _ <- IO(assert(stage.isCancelled))
    yield ()
  }

  // issue 567: the reference traces a domain monitor that throws (`TraceLocalRootError`) and
  // starts its monitors again (LocalRootPeers.hs 146-168 of ouroboros-network c45735a5)
  test("a DNS lookup that throws is traced with its domain, not a stop") {
    for
      dnsCause <- IO.delay(new IllegalStateException("injected DNS defect"))
      good <- name("good-root.example")
      config = RootConfig(
        advertise = true,
        DiffusionMode.InitiatorOnly,
        xyz.kd5ujc.scarab.protocol.ConnectionState.Provenance.Outbound,
        trustable = true
      )
      groups = List(
        TestRoots.group(
          1,
          1,
          List(
            SocketAddress[Host](host"defect-root.example", port"3100") -> config,
            SocketAddress[Host](host"good-root.example", port"3100") -> config
          )
        )
      )
      roots = PeerNetwork.Roots(groups, TestRoots.none, None, UseLedgerPeers.Disabled)
      dns = new PeerDns[IO]:
        def addresses(query: DnsName) =
          if query == good then
            IO.pure(
              DnsAddressAnswer(Vector(DnsAddressRecord(ipv4"192.0.2.30", 60.seconds)), Vector.empty)
            )
          else IO.raiseError[DnsAddressAnswer](dnsCause)
        def services(_query: DnsName) = IO.pure(Left(PeerDnsError.Lookup(Vector.empty)))
      cache = LocalRootDnsCache.empty[NodeRootProvider.LocalDnsKey, NodeRootProvider.Addr]
      rng <- Ref.of[IO, Rng](Rng(18L))
      refreshed <- PeerNetwork.refreshLocalDnsCache(roots, cache, dns, rng)
      (kept, dnsError) = refreshed
      _ <- IO(
        assert(dnsError.exists { case LocalRootsTrace.Error(domain, cause) =>
          domain.value == "defect-root.example." && (cause eq dnsCause)
        })
      )
      // the answer of the other name is kept
      _ <- IO(
        assertEquals(
          NodeRootProvider
            .localGroupsFromCache(groups, kept)
            .flatMap(_.members.map(_._1))
            .toSet,
          Set(SocketAddress[Host](ipv4"192.0.2.30", port"3100"))
        )
      )
    yield ()
  }

  // issue 586: `jobVerifyPeerSnapshot` is `Job job (const (completion False))` (ouroboros-network
  // c5117705 Governor/Monitor.hs 689-708): any failure of the verification is no match
  test(
    "a snapshot verification that throws, or whose store fails, answers no match; never a stop"
  ) {
    val storage = StorageError.Io("immutable", new java.io.IOException("injected read failure"))
    for
      told <- Ref.of[IO, Vector[StorageError]](Vector.empty)
      tell = (error: StorageError) => told.update(_ :+ error)
      matched <- PeerNetwork.snapshotMatches[IO](IO.pure(true), tell)
      thrown <- PeerNetwork.snapshotMatches[IO](
        IO.raiseError[Boolean](new IllegalArgumentException("injected snapshot defect")),
        tell
      )
      afterThrown <- told.get
      failed <- PeerNetwork.snapshotMatches[IO](
        cats.mtl.Raise[IO, StorageError].raise[StorageError, Boolean](storage),
        tell
      )
      afterFailed <- told.get
      queue <- Queue.unbounded[IO, Event[PeerNetwork.Addr]]
      _ <- PeerNetwork.runSnapshotCheck(
        PeerNetwork.snapshotMatches[IO](cats.mtl.Raise[IO, StorageError].raise(storage), tell),
        IO.never,
        BigInt(4),
        queue
      )
      completed <- queue.take
    yield
      assertEquals(matched, true)
      assertEquals(thrown, false)
      // only a failed store is told, with its cause
      assertEquals(afterThrown, Vector.empty)
      assertEquals(failed, false)
      assertEquals(afterFailed, Vector(storage))
      assertEquals(completed, Event.SnapshotVerificationCompleted(BigInt(4), false))
  }

  test("a defect of the local roots' refresh outside its lookups stops the node, cause unchanged") {
    val cause = new java.io.IOException("snapshot index unavailable")
    val defectFatal = PeerNetwork.fatalForGovernor(GovernorFault.LocalDnsRefreshDefect(cause))
    assert(defectFatal.exists {
      case Fatal.Defect(found) => found eq cause
      case _                   => false
    })
  }

  test("refresh interval is the maximum positive TTL, and an SRV TTL replaces address TTLs") {
    for
      domain <- name("service.example")
      ip <- IO.fromOption(Some(ipv4"192.0.2.20"))(new AssertionError("test address"))
      target <- name("target.example")
      service = DnsServiceRecord(0, 1, 3001, target, 75.seconds)
      _ <- IO(
        assertEquals(
          PeerDns.ttlForResults(Vector(60.seconds, 240.seconds, 90.seconds)),
          240.seconds
        )
      )
      _ <- IO(assertEquals(PeerDns.ttlForResults(Vector.empty), 60.seconds))
      _ <- IO(
        assertEquals(
          PeerDns.addressesWithServiceTtl(service, Vector(DnsAddressRecord(ip, 900.seconds))),
          Vector(DnsAddressRecord(ip, 75.seconds))
        )
      )
      _ <- IO(assertEquals(domain.value, "service.example."))
    yield ()
  }

  test("SRV selection filters root targets and only chooses the lowest priority group") {
    for
      dot <- name(".")
      low <- name("low.example")
      other <- name("other.example")
      high <- name("high.example")
      records = Vector(
        DnsServiceRecord(10, 1, 3001, low, 120.seconds),
        DnsServiceRecord(10, 1, 3002, other, 90.seconds),
        DnsServiceRecord(0, 1, 3003, dot, 60.seconds),
        DnsServiceRecord(20, 100, 3004, high, 900.seconds)
      )
      selected <- PeerDns
        .selectService(records, Rng(7L))
        .fold(
          _ => IO.raiseError(new AssertionError("expected a usable SRV service")),
          IO.pure
        )
      (service, next) = selected
      _ <- IO(assert(Set(low, other)(service.target)))
      _ <- IO(assertEquals(service.priority, 10))
      _ <- IO(assert(next != Rng(7L)))
    yield ()
  }

  test("SRV selection uses advertised weights within the preferred priority") {
    for
      light <- name("light.example")
      heavy <- name("heavy.example")
      records = Vector(
        DnsServiceRecord(3, 1, 3001, light, 60.seconds),
        DnsServiceRecord(3, 9, 3002, heavy, 60.seconds)
      )
      selected = (0L until 100L).toVector.map { seed =>
        PeerDns.selectService(records, Rng(seed)).map(_._1.target)
      }
      heavyCount = selected.count(_.contains(heavy))
      _ <- IO(assert(heavyCount >= 70 && heavyCount < 100))
    yield ()
  }

  // `randomR (0, upperBound)` on a `Word16` (`DNSActions.hs` 470, ouroboros-network `c45735a5`) is
  // random-1.3.1's `unbiasedWordMult32RM`: weights 1 and 2 draw from [0, 3], the top two bits of
  // the word's low half (2^32 mod 4 is 0, so none is rejected); a draw of 0 or 1 is the first
  test("SRV selection draws the weight as random draws a Word16: the word's low half, multiplied") {
    for
      first <- name("first.example")
      second <- name("second.example")
      records = Vector(
        DnsServiceRecord(1, 1, 3001, first, 60.seconds),
        DnsServiceRecord(1, 2, 3002, second, 60.seconds)
      )
      _ <- IO((0L until 64L).foreach { seed =>
        val (word, next) = Rng(seed).nextLong
        val draw = ((word & 0xffffffffL) * 4L) >>> 32
        assertEquals(
          PeerDns.selectService(records, Rng(seed)).map((s, g) => (s.target, g)),
          Right((if draw <= 1L then first else second, next)),
          s"seed $seed"
        )
      })
    yield ()
  }

  test("SRV lookup with only root targets has no usable service") {
    name(".").flatMap { dot =>
      IO {
        assertEquals(dot, DnsName.Root)
        assertEquals(
          PeerDns.selectService(Vector(DnsServiceRecord(0, 0, 3001, dot, 60.seconds)), Rng(0L)),
          Left(DnsServiceSelectionError.NoUsableService)
        )
      }
    }
  }

  test("root resolution retains every address and maps advertise from the source hostname") {
    for
      domain <- name("relay.example")
      alias <- name("alias.example")
      first <- IO.fromOption(Some(ipv4"192.0.2.30"))(new AssertionError("first address"))
      second <- IO.fromOption(Some(ipv4"192.0.2.31"))(new AssertionError("second address"))
      dns = new PeerDns[IO]:
        def addresses(query: DnsName) = IO.pure(
          DnsAddressAnswer(
            if query == domain || query == alias then
              Vector(
                DnsAddressRecord(first, 60.seconds),
                DnsAddressRecord(second, 240.seconds)
              )
            else Vector.empty,
            Vector.empty
          )
        )
        def services(_query: DnsName) =
          IO.pure(Left(PeerDnsError.Lookup(Vector.empty)))
      rng <- Ref.of[IO, Rng](Rng(9L))
      root = RelayAccessPoint.Domain(domain, port"3001")
      aliasRoot = RelayAccessPoint.Domain(alias, port"3001")
      resolved <- NodeRootProvider.resolveRoots(Vector(root -> false, aliasRoot -> true), dns, rng)
      (addresses, ttl) = resolved
      both = Set(SocketAddress[Host](first, root.port), SocketAddress[Host](second, root.port))
      // both names give both addresses: the later name's advertise is kept, `relay.example.` after
      // `alias.example.` (`Map.fromList` over `Map.assocs`, `RootPeersDNS/PublicRootPeers.hs:91,
      // 122` at ouroboros-network c45735a5)
      _ <- IO(assertEquals(addresses, both.map(_ -> false).toMap))
      _ <- IO(assertEquals(ttl, 240.seconds))
      swapped <- NodeRootProvider.resolveRoots(Vector(root -> true, aliasRoot -> false), dns, rng)
      _ <- IO(assertEquals(swapped._1, both.map(_ -> true).toMap))
    yield ()
  }

  test("literal IP roots do not mask the DNS refresh TTL of hostname roots") {
    for
      address <- IO.fromOption(Some(ipv4"192.0.2.60"))(new AssertionError("DNS address"))
      dns = new PeerDns[IO]:
        def addresses(_query: DnsName) = IO.pure(
          DnsAddressAnswer(Vector(DnsAddressRecord(address, 60.seconds)), Vector.empty)
        )
        def services(_query: DnsName) = IO.pure(Left(PeerDnsError.Lookup(Vector.empty)))
      rng <- Ref.of[IO, Rng](Rng(13L))
      named = TestRoots.access(SocketAddress[Host](host"relay.example", port"3001"))
      fixed = TestRoots.access(SocketAddress[Host](ipv4"192.0.2.61", port"3001"))
      resolved <- NodeRootProvider.resolveRoots(Vector(named -> false, fixed -> false), dns, rng)
      _ <- IO(assertEquals(resolved._1.size, 2))
      _ <- IO(assertEquals(resolved._2, 60.seconds))
    yield ()
  }

  test("SRV root resolution uses the selected service port and TTL for every target address") {
    for
      serviceName <- name("_cardano._tcp.pool.example")
      target <- name("target.example")
      address <- IO.fromOption(Some(ipv4"192.0.2.40"))(new AssertionError("target address"))
      dns = new PeerDns[IO]:
        def addresses(_query: DnsName) = IO.pure(
          DnsAddressAnswer(
            Vector(DnsAddressRecord(address, 900.seconds)),
            Vector.empty
          )
        )
        def services(_query: DnsName) =
          IO.pure(
            Right(Vector(DnsServiceRecord(0, 1, 3005, target, 75.seconds)))
          )
      rng <- Ref.of[IO, Rng](Rng(11L))
      resolved <- NodeRootProvider.resolveService(serviceName, dns, rng)
      expected = SocketAddress[Host](address, port"3005")
      _ <- IO(assertEquals(resolved, Vector(expected) -> Vector(75.seconds)))
      public <- NodeRootProvider.resolveRoots(
        Vector(RelayAccessPoint.Srv(serviceName) -> true),
        dns,
        rng
      )
      _ <- IO(assertEquals(public._1, Map(expected -> true)))
    yield ()
  }

  test("a name root's advertise is kept over an address root's that gives the same address") {
    // `Map.fromList successes `Map.union` Map.fromList domainsIps`, left-biased
    // (`RootPeersDNS/PublicRootPeers.hs:120-122` at ouroboros-network c45735a5)
    for
      address <- IO.pure(ipv4"192.0.2.72")
      dns = new PeerDns[IO]:
        def addresses(_query: DnsName) =
          IO.pure(DnsAddressAnswer(Vector(DnsAddressRecord(address, 120.seconds)), Vector.empty))
        def services(_query: DnsName) = IO.pure(Left(PeerDnsError.Lookup(Vector.empty)))
      rng <- Ref.of[IO, Rng](Rng(14L))
      peer = SocketAddress[Host](address, port"3001")
      resolved <- NodeRootProvider.resolveRoots(
        Vector(
          TestRoots.access(peer) -> true,
          RelayAccessPoint.Domain(DnsName.fullyQualified("same.example"), port"3001") -> false
        ),
        dns,
        rng
      )
    yield assertEquals(resolved, Map(peer -> false) -> 120.seconds)
  }

  test(
    "an SRV target with a successful empty address answer uses the empty-answer refresh policy"
  ) {
    for
      domain <- name("relay.example")
      target <- name("target.example")
      config = RootConfig(
        advertise = false,
        DiffusionMode.InitiatorOnly,
        xyz.kd5ujc.scarab.protocol.ConnectionState.Provenance.Outbound,
        trustable = false
      )
      dns = new PeerDns[IO]:
        def addresses(_query: DnsName) = IO.pure(DnsAddressAnswer(Vector.empty, Vector.empty))
        def services(_query: DnsName) = IO.pure(
          Right(Vector(DnsServiceRecord(0, 1, 3001, target, 300.seconds)))
        )
      rng <- Ref.of[IO, Rng](Rng(1L))
      entry = NodeRootProvider.LocalDnsEntry(
        NodeRootProvider.LocalDnsKey(
          0,
          0,
          RelayAccessPoint.Srv(domain)
        ),
        config
      )
      result <- NodeRootProvider.resolveLocalDns(entry, dns, rng)
    yield assertEquals(result, LocalRootDnsCache.LookupResult.Success(Vector.empty, Vector.empty))
  }

  test("local DNS refresh retains group valencies and keeps aliases in their source groups") {
    for
      firstName <- name("first.example")
      aliasName <- name("alias.example")
      first <- IO.fromOption(Some(ipv4"192.0.2.50"))(new AssertionError("first address"))
      second <- IO.fromOption(Some(ipv4"192.0.2.51"))(new AssertionError("second address"))
      answers <- Ref.of[IO, Map[DnsName, DnsAddressAnswer]](
        Map(
          firstName -> DnsAddressAnswer(Vector(DnsAddressRecord(first, 120.seconds)), Vector.empty),
          aliasName -> DnsAddressAnswer(Vector(DnsAddressRecord(first, 120.seconds)), Vector.empty)
        )
      )
      port = port"3100"
      firstConfig = RootConfig(
        advertise = true,
        DiffusionMode.InitiatorOnly,
        xyz.kd5ujc.scarab.protocol.ConnectionState.Provenance.Inbound,
        trustable = true
      )
      secondConfig = firstConfig.copy(advertise = false, trustable = false)
      dns = new PeerDns[IO]:
        def addresses(query: DnsName) =
          answers.get.map(_.getOrElse(query, DnsAddressAnswer(Vector.empty, Vector.empty)))
        def services(_query: DnsName) = IO.pure(Left(PeerDnsError.Lookup(Vector.empty)))
      rng <- Ref.of[IO, Rng](Rng(12L))
      groups = List(
        TestRoots.group(1, 2, List(SocketAddress[Host](host"first.example", port) -> firstConfig)),
        TestRoots.group(2, 3, List(SocketAddress[Host](host"alias.example", port) -> secondConfig))
      )
      entries = NodeRootProvider.localDnsEntries(groups)
      keys = entries.map(_.key)
      initialCache = LocalRootDnsCache.track(
        LocalRootDnsCache.empty[NodeRootProvider.LocalDnsKey, NodeRootProvider.Addr],
        keys,
        Duration.Zero
      )
      cache1 <- refreshLocalCache(initialCache, keys, entries, dns, rng, Duration.Zero)
      resolved = NodeRootProvider.localGroupsFromCache(groups, cache1)
      sameAddress = SocketAddress[Host](first, port)
      _ <- IO(
        assertEquals(resolved.map(group => (group.hot, group.warm)), List(1L -> 2L, 2L -> 3L))
      )
      _ <- IO(
        assertEquals(
          resolved.map(_.members.map(_._1).toSet),
          List(Set(sameAddress), Set(sameAddress))
        )
      )
      _ <- IO(assertEquals(resolved.map(_.members.head._2), List(firstConfig, secondConfig)))
      _ <- answers.update(
        _.updated(
          firstName,
          DnsAddressAnswer(Vector(DnsAddressRecord(second, 120.seconds)), Vector.empty)
        ).updated(
          aliasName,
          DnsAddressAnswer(
            Vector.empty,
            Vector(
              DnsLookupFailure(aliasName, DnsRecordType.A, new java.io.IOException("temporary"))
            )
          )
        )
      )
      cache2 <- refreshLocalCache(cache1, keys, entries, dns, rng, 120.seconds)
      afterPartialFailure = NodeRootProvider.localGroupsFromCache(groups, cache2)
      newAddress = SocketAddress[Host](second, port)
      _ <- IO(
        assertEquals(
          afterPartialFailure.map(_.members.map(_._1).toSet),
          List(Set(newAddress), Set(sameAddress))
        )
      )
      _ <- answers.update(_.updated(firstName, DnsAddressAnswer(Vector.empty, Vector.empty)))
      cache3 <- refreshLocalCache(cache2, keys, entries, dns, rng, 240.seconds)
      afterEmpty <- IO.pure(NodeRootProvider.localGroupsFromCache(groups, cache3))
      _ <- IO(
        assertEquals(afterEmpty.map(_.members.map(_._1).toSet), List(Set.empty, Set(sameAddress)))
      )
    yield ()
  }

  test("a changed local DNS name cannot inherit the prior source's cached addresses") {
    for
      oldName <- name("old-root.example")
      newName <- name("new-root.example")
      address <- IO.fromOption(Some(ipv4"192.0.2.53"))(new AssertionError("cached address"))
      config = RootConfig(
        advertise = true,
        DiffusionMode.InitiatorOnly,
        xyz.kd5ujc.scarab.protocol.ConnectionState.Provenance.Outbound,
        trustable = true
      )
      oldGroups = List(
        TestRoots.group(
          1,
          1,
          List(SocketAddress[Host](host"old-root.example", port"3100") -> config)
        )
      )
      newGroups = List(
        TestRoots.group(
          1,
          1,
          List(SocketAddress[Host](host"new-root.example", port"3100") -> config)
        )
      )
      oldEntry = NodeRootProvider.localDnsEntries(oldGroups).head
      oldCache = LocalRootDnsCache.track(
        LocalRootDnsCache.empty[NodeRootProvider.LocalDnsKey, NodeRootProvider.Addr],
        Vector(oldEntry.key),
        Duration.Zero
      )
      oldRequest = LocalRootDnsCache.due(oldCache, Vector(oldEntry.key), Duration.Zero).head
      populated <- LocalRootDnsCache
        .complete(
          oldCache,
          oldRequest,
          Duration.Zero,
          LocalRootDnsCache.LookupResult.Success(
            Vector(SocketAddress[Host](address, port"3100")),
            Vector(60.seconds)
          )
        )
        .fold(error => fail(s"unexpected cache completion failure: $error"), IO.pure)
      newEntry = NodeRootProvider.localDnsEntries(newGroups).head
      trackedNew = LocalRootDnsCache.track(populated, Vector(newEntry.key), 1.second)
      _ <- IO(assertNotEquals(oldName, newName))
      _ <- IO(assertNotEquals(oldEntry.key, newEntry.key))
      _ <- IO(
        assertEquals(
          LocalRootDnsCache.snapshot(trackedNew, newEntry.key).map(_.values),
          Some(Vector.empty)
        )
      )
      _ <- IO(
        assertEquals(
          LocalRootDnsCache.complete(
            trackedNew,
            oldRequest,
            2.seconds,
            LocalRootDnsCache.LookupResult.Success(Vector.empty, Vector.empty)
          ),
          Left(LocalRootDnsCache.CacheError.StaleRequest)
        )
      )
    yield ()
  }

  test(
    "a refresh installs successful sources and retains failed sources in one Runtime generation"
  ) {
    for
      firstName <- name("runtime-first.example")
      aliasName <- name("runtime-alias.example")
      first <- IO.fromOption(Some(ipv4"192.0.2.80"))(new AssertionError("first address"))
      moved <- IO.fromOption(Some(ipv4"192.0.2.82"))(new AssertionError("moved address"))
      answers <- Ref.of[IO, Map[DnsName, DnsAddressAnswer]](
        Map(
          firstName -> DnsAddressAnswer(Vector(DnsAddressRecord(first, 60.seconds)), Vector.empty),
          aliasName -> DnsAddressAnswer(Vector(DnsAddressRecord(first, 60.seconds)), Vector.empty)
        )
      )
      dns = new PeerDns[IO]:
        def addresses(query: DnsName) =
          answers.get.map(_.getOrElse(query, DnsAddressAnswer(Vector.empty, Vector.empty)))
        def services(_query: DnsName) = IO.pure(Left(PeerDnsError.Lookup(Vector.empty)))
      port = port"3200"
      config = RootConfig(
        advertise = true,
        DiffusionMode.InitiatorOnly,
        xyz.kd5ujc.scarab.protocol.ConnectionState.Provenance.Outbound,
        trustable = true
      )
      groups = List(
        TestRoots
          .group(1, 1, List(SocketAddress[Host](host"runtime-first.example", port) -> config)),
        TestRoots.group(
          1,
          1,
          List(SocketAddress[Host](host"runtime-alias.example", port) -> config)
        )
      )
      entries = NodeRootProvider.localDnsEntries(groups)
      keys = entries.map(_.key)
      now <- Clock[IO].monotonic
      past = now - 1.hour
      empty = LocalRootDnsCache.track(
        LocalRootDnsCache.empty[NodeRootProvider.LocalDnsKey, NodeRootProvider.Addr],
        keys,
        past
      )
      seedRng <- Ref.of[IO, Rng](Rng(4L))
      seeded <- refreshLocalCache(empty, keys, entries, dns, seedRng, past)
      _ <- answers.update(
        _.updated(
          firstName,
          DnsAddressAnswer(Vector(DnsAddressRecord(moved, 60.seconds)), Vector.empty)
        ).updated(
          aliasName,
          DnsAddressAnswer(
            Vector.empty,
            Vector(
              DnsLookupFailure(aliasName, DnsRecordType.A, new java.io.IOException("temporary"))
            )
          )
        )
      )
      rng <- Ref.of[IO, Rng](Rng(5L))
      refreshed <- PeerNetwork
        .refreshLocalDnsCache(
          PeerNetwork.Roots(groups, TestRoots.none, None, UseLedgerPeers.Disabled),
          seeded,
          dns,
          rng
        )
        .map(_._1)
      roots = PeerNetwork.Roots(groups, TestRoots.none, None, UseLedgerPeers.Disabled)
      resolved = NodeRootProvider.localGroupsFromCache(groups, refreshed)
      worker <- {
        given cats.mtl.Tell[IO, LedgerPeersTrace] = new cats.mtl.Tell[IO, LedgerPeersTrace]:
          def functor = cats.Functor[IO]
          def tell(_trace: LedgerPeersTrace) = IO.unit
        LedgerPeersWorker.create[IO](
          UseLedgerPeers.Disabled,
          LedgerPeersSource.none[IO],
          IO.pure(Versioned(BigInt(0), None)),
          Rng(6L)
        )
      }
      canceled <- Deferred[IO, Unit]
      nextCanceled <- Deferred[IO, Unit]
      initial = PeerNetwork.Runtime[IO](
        BigInt(0),
        roots,
        NodeRootProvider.localGroupsFromCache(groups, seeded),
        seeded,
        worker,
        AssociationMode.LocalRootsOnly,
        ChurnLoop.Config(base = Targets.relay, regime = Regime.kind(_, false)),
        snapshotCheckCanceled = canceled
      )
      staged = initial.copy(
        generation = BigInt(1),
        resolvedLocalRoots = resolved,
        localDnsCache = refreshed,
        snapshotCheckCanceled = nextCanceled
      )
      current <- Ref.of[IO, PeerNetwork.Runtime[IO]](initial)
      installed <- PeerNetwork.installRuntimeGeneration(current, staged)
      actual <- current.get
      wasCanceled <- canceled.tryGet
      expectedNew = SocketAddress[Host](moved, port)
      expectedRetained = SocketAddress[Host](first, port)
      _ <- IO(assert(installed))
      _ <- IO(assertEquals(wasCanceled, Some(())))
      _ <- IO(assertEquals(actual.generation, BigInt(1)))
      _ <- IO(
        assertEquals(
          actual.resolvedLocalRoots.map(_.members.map(_._1).toSet),
          List(Set(expectedNew), Set(expectedRetained))
        )
      )
      _ <- IO(assertEquals(actual.localDnsCache, refreshed))
    yield ()
  }

  // D8 of issue 956: the reference keeps no DNS cache of its own (`resolvCache = Nothing` in the
  // dns-4.2.0 `defaultResolvConf` that ouroboros-network c45735a5 resolves roots with), so a lookup
  // within a record's TTL asks the resolver again, where dnsjava's default session would answer it
  // from its cache until the TTL ran out. The production builder is given a cache, as
  // `defaultBuilder()` gives one, so that `uncached` is what keeps the session from it.
  test("a lookup within a record's TTL asks the resolver again: the session keeps no DNS cache") {
    val executor =
      Resource.make(IO(Executors.newSingleThreadExecutor()))(e => IO(e.shutdownNow()).void)
    executor.use { lookups =>
      for
        domain <- name("cached.example")
        resolver = PeerDnsSuite.Answering(
          InetAddress.getByAddress(Array[Byte](-64, 0, 2, 10)),
          3600L
        )
        session <- IO(
          PeerDns.uncached(PeerDns.sessionBuilder(resolver).cache(new Cache(DClass.IN)), lookups)
        )
        dns = PeerDns.fromSession[IO](session)
        first <- dns.addresses(domain)
        second <- dns.addresses(domain)
        asked <- IO(resolver.asked.get)
        expected = Vector(DnsAddressRecord(ipv4"192.0.2.10", 900.seconds))
        _ <- IO(assertEquals(first.records, expected, "the first answer, its TTL clipped"))
        _ <- IO(assertEquals(second.records, expected, "the second answer"))
        _ <- IO(assertEquals(asked, 2, "A queries that reached the resolver"))
      yield ()
    }
  }

  // D9 of issue 956: the reference reads no hosts file (dns-4.2.0's `lookupRaw`, which
  // ouroboros-network c45735a5 resolves roots with, asks the servers of /etc/resolv.conf), where
  // dnsjava's `defaultBuilder()` installs a parser of this machine's hosts file that answers a name
  // listed there without asking the resolver. The session's parser field is read directly, so that
  // check holds whatever this machine's hosts file lists; `localhost`, which a hosts file commonly
  // lists (the build container's does), then reaches the resolver as well.
  test("a name a hosts file lists is asked of the resolver: the session reads no hosts file") {
    val executor =
      Resource.make(IO(Executors.newSingleThreadExecutor()))(e => IO(e.shutdownNow()).void)
    executor.use { lookups =>
      for
        domain <- name("localhost")
        resolver = PeerDnsSuite.Answering(
          InetAddress.getByAddress(Array[Byte](-64, 0, 2, 10)),
          3600L
        )
        session <- IO(PeerDns.uncached(PeerDns.sessionBuilder(resolver), lookups))
        parser <- IO(PeerDnsSuite.field(session, "hostsFileParser"))
        answer <- PeerDns.fromSession[IO](session).addresses(domain)
        asked <- IO(resolver.asked.get)
        expected = Vector(DnsAddressRecord(ipv4"192.0.2.10", 900.seconds))
        _ <- IO(
          assertEquals(
            parser.map(_.getClass.getName),
            None,
            s"the session's hosts parser (localhost. answered $answer, A queries asked: $asked)"
          )
        )
        _ <- IO(assertEquals(answer.records, expected, "the answer for localhost., the resolver's"))
        _ <- IO(assertEquals(asked, 1, "A queries that reached the resolver"))
      yield ()
    }
  }

  // The resolver `dnsJava` asks is rebuilt as dnsjava v3.6.5's `defaultBuilder()` builds it
  // (`LookupSession.java:372-376`): the same servers of the system configuration, with the same
  // timeouts and retries. Neither resolver is asked anything here.
  test("the production resolver asks the servers defaultBuilder() would, with its timeouts") {
    for
      ours <- IO(PeerDnsSuite.servers(PeerDns.systemResolver()))
      built <- IO(PeerDnsSuite.field(LookupSession.defaultBuilder(), "resolver"))
      theirs = built.collect { case resolver: Resolver => PeerDnsSuite.servers(resolver) }
      _ <- IO(assertEquals(Option(ours), theirs, "the servers, timeouts and retries"))
      _ <- IO(assert(ours.servers.nonEmpty, "the system configuration names a server"))
    yield ()
  }

  test("W49 uses only original answer records for pool DNS, even when an alias target resolves") {
    val alias = org.xbill.DNS.Name.fromString("alias.pool.example.")
    val target = org.xbill.DNS.Name.fromString("target.pool.example.")
    val ip = InetAddress.getByAddress(Array[Byte](-64, 0, 2, 42))
    val calls = new java.util.concurrent.ConcurrentLinkedQueue[org.xbill.DNS.Name]()
    val resolver = new PeerDnsSuite.Answering(ip, 90L):
      override def sendAsync(query: Message, executor: Executor): CompletionStage[Message] =
        val q = query.getQuestion
        calls.add(q.getName)
        val answer = new Message(query.getHeader.getID)
        answer.addRecord(q, Section.QUESTION)
        if q.getName == alias then
          answer.addRecord(new CNAMERecord(alias, DClass.IN, 60, target), Section.ANSWER)
        else if q.getName == target then
          answer.addRecord(new ARecord(target, DClass.IN, 90, ip), Section.ANSWER)
        CompletableFuture.completedFuture(answer)
    PeerDns.w49Pools[IO](IO.pure(Some(resolver))).use { configured =>
      val dns = configured.getOrElse(fail("missing configured DNS"))
      for
        onlyAlias <- dns.forFamily(
          DnsName.fullyQualified(alias.toString),
          xyz.kd5ujc.scarab.network.SocketFamily.Inet
        )
        direct <- dns.forFamily(
          DnsName.fullyQualified(target.toString),
          xyz.kd5ujc.scarab.network.SocketFamily.Inet
        )
      yield
        assertEquals(onlyAlias, DnsAddressAnswer(Vector.empty, Vector.empty))
        assertEquals(direct.records, Vector(DnsAddressRecord(ipv4"192.0.2.42", 90.seconds)))
        assertEquals(calls.toArray.toVector, Vector(alias, target))
    }
  }

  test("W49 preserves mapped AAAA bytes through the eight-address pool cutoff") {
    val firstEight =
      (1 to 8).map(n => com.comcast.ip4s.Ipv6Address.fromString(s"::$n").get).toVector
    val mapped = com.comcast.ip4s.Ipv6Address.fromString("::ffff:192.0.2.1").get
    val resolver = new PeerDnsSuite.Answering(InetAddress.getLoopbackAddress, 90L):
      override def sendAsync(query: Message, executor: Executor): CompletionStage[Message] =
        val question = query.getQuestion
        val answer = new Message(query.getHeader.getID)
        answer.addRecord(question, Section.QUESTION)
        (mapped +: firstEight).foreach { ip =>
          val address = java.net.Inet6Address.getByAddress(ip.toString, ip.toBytes, -1)
          answer.addRecord(
            new org.xbill.DNS.AAAARecord(question.getName, DClass.IN, 90, address),
            Section.ANSWER
          )
        }
        CompletableFuture.completedFuture(answer)
    val dns = PeerDns.w49Pools[IO](IO.pure(Some(resolver)))
    val domain = DnsName.fullyQualified("mapped.example.")
    val port = RelayPort.fromInt(3001).getOrElse(fail("port"))
    val pools = Vector(NonEmptyVector.one[LedgerRelay](LedgerRelay.Domain(domain.value, port)))
    for
      budget <- W49EgressBudget.create[IO](
        W49EgressBudget.Config(1000000, 262144, None, 0.10, 0.15)
      )
      meter <- W49PoolAllowances.create[IO, IpAddress, LedgerRelay](
        budget,
        IO.pure(W49PoolAllowances.Reading(0, 1000))
      )
      known <- Ref.of[IO, W49PoolRelays.Known](W49PoolRelays.Known(Map.empty, Map.empty))
      records <- dns.use(
        _.getOrElse(fail("missing resolver")).forFamily(domain, SocketFamily.Inet6)
      )
      _ <- W49PoolRelays.poll(
        pools,
        known,
        dns,
        NodeAddresses.none,
        meter,
        err => IO(fail(err.toString))
      )
      stored <- known.get
    yield
      assertEquals(records.records.map(_.address), mapped +: firstEight)
      assertEquals(stored.ips.get(domain -> SocketFamily.Inet6), Some(firstEight))
  }

  test("W49 reacquires the current nameserver after the old server becomes unavailable") {
    val loopback = InetAddress.getByAddress(Array[Byte](127, 0, 0, 1))
    val socket = Resource.make(IO.blocking(new DatagramSocket(new InetSocketAddress(loopback, 0))))(
      s => IO(s.close())
    )
    (fs2.io.file.Files.forAsync[IO].tempFile, socket).tupled.use { (file, server) =>
      val path = file.toNioPath
      val poolDns = PeerDns.w49Pools(PeerDns.w49PoolResolver[IO](path, server.getLocalPort))
      val domain = DnsName.fullyQualified("replacement.pool.example.")
      val lookup = poolDns.use(
        _.getOrElse(fail("missing configured DNS"))
          .forFamily(domain, xyz.kd5ujc.scarab.network.SocketFamily.Inet)
      )
      val serve = IO.blocking {
        server.setSoTimeout(5000)
        val packet = new DatagramPacket(new Array[Byte](2048), 2048)
        server.receive(packet)
        val query = new Message(java.util.Arrays.copyOf(packet.getData, packet.getLength))
        val question = query.getQuestion
        val answer = new Message(query.getHeader.getID)
        answer.getHeader.setFlag(Flags.QR)
        answer.addRecord(question, Section.QUESTION)
        answer.addRecord(
          new ARecord(
            question.getName,
            DClass.IN,
            80,
            InetAddress.getByAddress(Array[Byte](-64, 0, 2, 43))
          ),
          Section.ANSWER
        )
        val encoded = answer.toWire
        server.send(new DatagramPacket(encoded, encoded.length, packet.getSocketAddress))
      }
      for
        _ <- IO.blocking(java.nio.file.Files.writeString(path, "nameserver 127.0.0.2\n"))
        old <- lookup
        _ <- IO.blocking(java.nio.file.Files.writeString(path, "# no configured nameservers\n"))
        absent <- PeerDns.w49PoolResolver[IO](path, server.getLocalPort)
        _ <- IO(assertEquals(absent, None))
        _ <- IO.blocking(
          java.nio.file.Files.writeString(path, "nameserver fe80::1%lo\nnameserver 127.0.0.1\n")
        )
        scoped <- PeerDns.w49PoolResolver[IO](path, server.getLocalPort)
        scopedServers = scoped.collect { case r: ExtendedResolver =>
          r.getResolvers.toVector.collect { case simple: SimpleResolver => simple.getAddress }
        }.get
        _ <- IO {
          assertEquals(scopedServers.size, 2)
          val expected = java.net.NetworkInterface.getByName("lo").getIndex
          assertEquals(
            scopedServers.head.getAddress.asInstanceOf[java.net.Inet6Address].getScopeId,
            expected
          )
        }
        _ <- IO.blocking(java.nio.file.Files.writeString(path, "nameserver 127.0.0.1\n"))
        next <- (lookup, serve).parMapN((answer, _) => answer)
      yield
        assertEquals(old.records, Vector.empty)
        assertEquals(old.failures.map(_.recordType), Vector(DnsRecordType.A))
        assertEquals(
          next,
          DnsAddressAnswer(Vector(DnsAddressRecord(ipv4"192.0.2.43", 80.seconds)), Vector.empty)
        )
    }
  }

  /** A session over `resolver`, on its own lookup thread, as the production session is built. */
  private def answering(resolver: Resolver): Resource[IO, PeerDns[IO]] =
    Resource
      .make(IO(Executors.newSingleThreadExecutor()))(e => IO(e.shutdownNow()).void)
      .evalMap(lookups => IO(PeerDns.uncached(PeerDns.sessionBuilder(resolver), lookups)))
      .map(PeerDns.fromSession[IO])

  private val invalid = DnsName.fullyQualified("relay..example")

  // #1555: dns-4.2.0, which 11.1.3, 11.2.1 and b9c1dbea link, sends no query for a name with an
  // empty label: encoding the question fails (`putDomain`, `Encode/Builders.hs:332-352`), inside
  // `resolveOne`'s `E.try` (`Network/DNS/Transport.hs:124-126`), a `DecodeError` and not a
  // `NameError`. A name only a host name's rules refuse, such as one with an underscore, is asked.
  test("a domain whose name is not a valid DNS name sends no query and fails, not as NameError") {
    val resolver = PeerDnsSuite.Answering(InetAddress.getByAddress(Array[Byte](-64, 0, 2, 11)), 60L)
    answering(resolver).use { dns =>
      for
        refused <- dns.addresses(invalid)
        before <- IO(resolver.asked.get)
        underscore <- dns.addresses(DnsName.fullyQualified("relay_1.example"))
        after <- IO(resolver.asked.get)
      yield
        assertEquals(refused.records, Vector.empty)
        assertEquals(
          refused.failures.map(_.recordType),
          Vector(DnsRecordType.A, DnsRecordType.AAAA)
        )
        assertEquals(
          refused.failures.map(PeerDns.failureKind).distinct,
          Vector(LocalRootDnsCache.DnsFailureKind.Other)
        )
        assertEquals(before, 0, "no query reached the resolver")
        assertEquals(underscore.records, Vector(DnsAddressRecord(ipv4"192.0.2.11", 60.seconds)))
        assertEquals(after, 1, "the underscore name is asked")
    }
  }

  // `monitorDomain` (`RootPeersDNS/LocalRootPeers.hs:184-253` at ouroboros-network c45735a5): a
  // failed lookup keeps the domain's `[]` and is retried after `ttlForDnsError` (`:306-308`), not
  // 900 s as a `NameError` is but `ttl * 2 + 5` clipped to 60 to 900 s; `getLocalRootPeersGroups`
  // (`:261-290`) leaves the domain out of its group, and `fromGroups` fits the valencies to the
  // rest and drops a group left with none
  test(
    "a local root that cannot be looked up holds no peer, its group fits the rest, and its retries back off"
  ) {
    val resolver = PeerDnsSuite.Answering(InetAddress.getByAddress(Array[Byte](-64, 0, 2, 12)), 60L)
    val config = RootConfig(
      advertise = false,
      DiffusionMode.InitiatorAndResponder,
      xyz.kd5ujc.scarab.protocol.ConnectionState.Provenance.Outbound,
      trustable = false
    )
    val fixed = SocketAddress[Host](ipv4"192.0.2.90", port"3001")
    val groups = List(
      RootGroupSpec[RelayAccessPoint](
        2,
        2,
        List(
          TestRoots.access(fixed) -> config,
          RelayAccessPoint.Domain(invalid, port"3001") -> config
        )
      ),
      RootGroupSpec[RelayAccessPoint](
        1,
        1,
        List(RelayAccessPoint.Domain(invalid, port"3002") -> config)
      ),
      RootGroupSpec[RelayAccessPoint](1, 1, List(RelayAccessPoint.Srv(invalid) -> config))
    )
    val entries = NodeRootProvider.localDnsEntries(groups)
    val keys = entries.map(_.key)
    answering(resolver).use { dns =>
      for
        rng <- Ref.of[IO, Rng](Rng(21L))
        start = LocalRootDnsCache.track(
          LocalRootDnsCache.empty[NodeRootProvider.LocalDnsKey, NodeRootProvider.Addr],
          keys,
          Duration.Zero
        )
        // each pass runs when the last one's retry is due
        passes <- (1 to 6).toList
          .foldLeftM((start, Duration.Zero, Vector.empty[Vector[FiniteDuration]])) {
            case ((cache, now, intervals), _) =>
              refreshLocalCache(cache, keys, entries, dns, rng, now).map { next =>
                val snapshots =
                  keys.map(key => LocalRootDnsCache.snapshot(next, key).getOrElse(fail("no entry")))
                (next, snapshots.head.refreshAt, intervals :+ snapshots.map(_.interval))
              }
          }
        (cache, _, intervals) = passes
      yield
        assertEquals(
          keys.map(_.input),
          Vector(groups(0).members(1)._1, groups(1).members(0)._1, groups(2).members(0)._1)
        )
        // a domain and an SRV domain alike: the SRV query is the name as written, no valid name
        assertEquals(
          intervals,
          Vector(60, 125, 255, 515, 900, 900).map(s => Vector.fill(3)(s.seconds)),
          "the backoff of a failure that is not NameError"
        )
        val resolved = NodeRootProvider.localGroupsFromCache(groups, cache)
        assertEquals(resolved.map(_.members.map(_._1)), List(List(fixed), Nil, Nil))
        assertEquals(
          LocalRoots.fromGroups(resolved).groups.map(g => (g.hot.value, g.warm.value, g.members)),
          Vector((1, 1, scala.collection.immutable.SortedSet(fixed)))
        )
        assertEquals(resolver.asked.get, 0, "no query reached the resolver")
    }
  }

  // `requestPublicRootPeers` (`RootPeersDNS/PublicRootPeers.hs:81-126` at ouroboros-network
  // c45735a5): a failed lookup adds no address and no TTL; with none successful the answer's TTL is
  // `ttlForResults []`, 60 s, and an empty answer leaves the governor to back off. The bootstrap
  // peers are looked up the same way (`requestConfiguredBootstrapPeers`).
  test("a public or bootstrap root that cannot be looked up adds no address and no TTL") {
    val resolver =
      PeerDnsSuite.Answering(InetAddress.getByAddress(Array[Byte](-64, 0, 2, 13)), 600L)
    val fixed = SocketAddress[Host](ipv4"192.0.2.91", port"3001")
    answering(resolver).use { dns =>
      for
        rng <- Ref.of[IO, Rng](Rng(22L))
        withFixed <- NodeRootProvider.resolveRoots(
          Vector(
            TestRoots.access(fixed) -> true,
            RelayAccessPoint.Domain(invalid, port"3001") -> false,
            RelayAccessPoint.Srv(invalid) -> false
          ),
          dns,
          rng
        )
        alone <- NodeRootProvider.resolveRoots(
          Vector(RelayAccessPoint.Domain(invalid, port"3001") -> false),
          dns,
          rng
        )
      yield
        assertEquals(withFixed, Map(fixed -> true) -> 60.seconds)
        assertEquals(alone, Map.empty[NodeRootProvider.Addr, Boolean] -> 60.seconds)
        assertEquals(resolver.asked.get, 0, "no query reached the resolver")
    }
  }

  // `resolveLedgerPeers` (`RootPeersDNS/LedgerPeers.hs:72-109` at ouroboros-network c45735a5) looks
  // every drawn domain up, whatever its name: a ledger `SingleHostName` is `RelayAccessDomain` of its
  // bytes (`relayToLedgerRelayAccessPoint`, ouroboros-consensus 2416493b,
  // `Shelley/Ledger/PeerSelection.hs:50-51`), so a name written as an IP address is a name too, and
  // a failed lookup gives its domain no address (`addFn`, `:103`)
  test(
    "a ledger domain relay is looked up whatever its name, an IP-like one too, and a failure adds none"
  ) {
    for
      asked <- Ref.of[IO, Vector[String]](Vector.empty)
      dns = new PeerDns[IO]:
        def addresses(query: DnsName) =
          asked.update(_ :+ query.value).as(DnsAddressAnswer(Vector.empty, Vector.empty))
        def services(_query: DnsName) = IO.pure(Left(PeerDnsError.Lookup(Vector.empty)))
      rng <- Ref.of[IO, Rng](Rng(23L))
      relayPort <- IO.fromOption(xyz.kd5ujc.scarab.ledger.RelayPort.fromInt(3001))(
        new AssertionError("port")
      )
      picked <- NodeRootProvider.resolveLedger(
        Vector(
          xyz.kd5ujc.scarab.ledger.LedgerRelay.Domain("relay..example.", relayPort),
          xyz.kd5ujc.scarab.ledger.LedgerRelay.Domain("10.0.0.7", relayPort)
        ),
        dns,
        rng
      )
      names <- asked.get
    yield
      assertEquals(picked, Set.empty[NodeRootProvider.Addr])
      assertEquals(names, Vector("relay..example.", "10.0.0.7."))
  }

  // `RelayAccessSRVDomain d`, with `d` the topology's name as written and a dot appended
  // (`RelayAccessPoint.hs:70-71` at ouroboros-network c45735a5 and 2f1c154f, `:72-73` at 4646039f),
  // is asked for as `d` (`dispatchLookupWithTTL`, `RootPeersDNS/DNSActions.hs:514` at c45735a5 and
  // 4646039f, `:607` at 2f1c154f): a topology's SRV root, local, public or bootstrap, is queried by
  // its name, with no `_cardano._tcp.` in front; only a ledger relay gets the prefix
  // (`LedgerRelayResolutionSuite`)
  test("a topology SRV root, local, public or bootstrap, is queried by its name as written") {
    val config = RootConfig(
      advertise = false,
      DiffusionMode.InitiatorAndResponder,
      xyz.kd5ujc.scarab.protocol.ConnectionState.Provenance.Outbound,
      trustable = false
    )
    val local = DnsName.fullyQualified("local.example")
    val public = DnsName.fullyQualified("public.example")
    val bootstrap = DnsName.fullyQualified("boot.example")
    val prefixed = DnsName.fullyQualified("_cardano._tcp.prefixed.example")
    for
      asked <- Ref.of[IO, Vector[String]](Vector.empty)
      dns = new PeerDns[IO]:
        def addresses(_query: DnsName) = IO.pure(DnsAddressAnswer(Vector.empty, Vector.empty))
        def services(query: DnsName) =
          asked.update(_ :+ query.value).as(Right(Vector.empty[DnsServiceRecord]))
      rng <- Ref.of[IO, Rng](Rng(31L))
      _ <- NodeRootProvider.resolveLocalDns(
        NodeRootProvider.LocalDnsEntry(
          NodeRootProvider.LocalDnsKey(0, 0, RelayAccessPoint.Srv(local)),
          config
        ),
        dns,
        rng
      )
      _ <- NodeRootProvider.resolveRoots(
        Vector(RelayAccessPoint.Srv(public) -> false, RelayAccessPoint.Srv(prefixed) -> false),
        dns,
        rng
      )
      worker <- {
        given cats.mtl.Tell[IO, LedgerPeersTrace] = new cats.mtl.Tell[IO, LedgerPeersTrace]:
          def functor = cats.Functor[IO]
          def tell(_trace: LedgerPeersTrace) = IO.unit
        LedgerPeersWorker.create[IO](
          UseLedgerPeers.Disabled,
          LedgerPeersSource.none[IO],
          IO.pure(Versioned(BigInt(0), None)),
          Rng(32L)
        )
      }
      canceled <- Deferred[IO, Unit]
      runtime <- Ref.of[IO, PeerNetwork.Runtime[IO]](
        PeerNetwork.Runtime[IO](
          BigInt(0),
          PeerNetwork.Roots(
            Nil,
            TestRoots.none,
            Some(Vector(RelayAccessPoint.Srv(bootstrap))),
            UseLedgerPeers.Disabled
          ),
          Nil,
          LocalRootDnsCache.empty[NodeRootProvider.LocalDnsKey, NodeRootProvider.Addr],
          worker,
          AssociationMode.LocalRootsOnly,
          ChurnLoop.Config(base = Targets.relay, regime = Regime.kind(_, false)),
          snapshotCheckCanceled = canceled
        )
      )
      _ <- NodeRootProvider.dynamic(runtime, dns, rng).request(5, true)
      queries <- asked.get
    // each name asked for once, as written, a name that starts with the prefix too; sorted, since
    // the reference starts the public roots' lookups together (`withAsyncAll`) and orders only
    // their results (`Map.assocs`)
    yield assertEquals(
      queries.sorted,
      Vector(
        "local.example.",
        "_cardano._tcp.prefixed.example.",
        "public.example.",
        "boot.example."
      ).sorted
    )
  }

object PeerDnsSuite:
  /** The value of `owner` 's field `name`, read by reflection: dnsjava's session and its builder
    * keep their configuration in private fields without accessors.
    */
  def field(owner: AnyRef, name: String): Option[AnyRef] =
    val declared = owner.getClass.getDeclaredField(name)
    declared.setAccessible(true)
    Option(declared.get(owner))

  /** What a resolver asks and how long it waits: an `ExtendedResolver` 's timeout, retries and load
    * balancing, and each of its resolvers' class, address (a `SimpleResolver` 's) and timeout.
    */
  final case class Servers(
      kind: String,
      timeout: java.time.Duration,
      retries: Option[Int],
      loadBalance: Option[Boolean],
      servers: Vector[(String, Option[InetSocketAddress], java.time.Duration)]
  )

  def servers(resolver: Resolver): Servers = resolver match
    case extended: ExtendedResolver =>
      Servers(
        extended.getClass.getName,
        extended.getTimeout,
        Some(extended.getRetries),
        Some(extended.getLoadBalance),
        extended.getResolvers.toVector.map {
          case simple: SimpleResolver =>
            (simple.getClass.getName, Some(simple.getAddress), simple.getTimeout)
          case other => (other.getClass.getName, None, other.getTimeout)
        }
      )
    case other => Servers(other.getClass.getName, other.getTimeout, None, None, Vector.empty)

  /** A resolver that answers an A query for any name with `address` at `ttl` seconds, and any other
    * query with no records, and counts the A queries it is asked. dnsjava's `Resolver` is a
    * callback interface that reports by a returned stage, so the count is an atomic held by the
    * resolver.
    */
  class Answering(address: InetAddress, ttl: Long) extends Resolver:
    val asked: AtomicInteger = new AtomicInteger(0)
    def setPort(port: Int): Unit = ()
    def setTCP(flag: Boolean): Unit = ()
    def setIgnoreTruncation(flag: Boolean): Unit = ()
    def setEDNS(
        version: Int,
        payloadSize: Int,
        flags: Int,
        options: java.util.List[EDNSOption]
    ): Unit =
      ()
    def setTSIGKey(key: TSIG): Unit = ()
    def setTimeout(timeout: java.time.Duration): Unit = ()
    override def sendAsync(query: Message): CompletionStage[Message] =
      sendAsync(query, (task: Runnable) => task.run())
    override def sendAsync(query: Message, executor: Executor): CompletionStage[Message] =
      val question = query.getQuestion
      val reply = new Message(query.getHeader.getID)
      reply.getHeader.setFlag(Flags.QR)
      reply.addRecord(question, Section.QUESTION)
      if question.getType == Type.A then
        asked.incrementAndGet()
        reply.addRecord(new ARecord(question.getName, DClass.IN, ttl, address), Section.ANSWER)
      CompletableFuture.completedFuture(reply)
