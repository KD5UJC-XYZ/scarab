// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import java.nio.file.Path
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.{Ipv4, Ipv6, LedgerRelay, RelayPort}
import xyz.kd5ujc.scarab.ledger.json.{JsonKind, NumberError, RatioKey, Scientific}
import xyz.kd5ujc.scarab.network.selection.*
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The `peerSnapshotFile` of the topology, read as `FromJSON (LedgerPeerSnapshot BigLedgerPeers)`
  * reads it (ouroboros-network 1.2.0.0, `Type.hs:254-299`). The one real file is the snapshot of
  * the public Leios testnet (`fixtures/leios/testnet/config/peer-snapshot.json`, unchanged,
  * provenance in `fixtures/leios/README.md`); the others are written by hand in the format of the
  * reference's `ToJSON` (`Type.hs:197-231`).
  */
class PeerSnapshotSuite extends FunSuite:
  // the build of the cases that do not depend on it; the stakes' cases name theirs
  private given ReferenceBuild = ReferenceBuild.Default
  private def port(n: Int): RelayPort = RelayPort.fromInt(n).getOrElse(fail(s"port $n"))

  private def ok(text: String): LedgerPeerSnapshot[LedgerRelay] =
    PeerSnapshot.decode(text).fold(e => fail(s"$e"), identity)

  private def refused(text: String): PeerSnapshotError =
    PeerSnapshot.decode(text).fold(identity, s => fail(s"read $s"))

  private def pool(relays: String, acc: String = "1", rel: String = "1") =
    s"""{"accumulatedStake": $acc, "relativeStake": $rel, "relays": $relays}"""

  private def v2(body: String, slot: String = "100", version: Int = 2) =
    s"""{"version": $version, "slotNo": $slot, "bigLedgerPools": [$body]}"""

  private val host = """[{"address": "relay.example", "port": 3001}]"""

  /** A version 23 file, the version every build reads. */
  private def v23(body: String) =
    s"""{"NodeToClientVersion": 23, "NetworkMagic": 2, "Point": {"blockPointSlot": 100, "blockPointHash": "${"ab" * 32}"}, "bigLedgerPools": [$body]}"""

  test("the Leios testnet file: version 23, the point, the magic, three big pools") {
    val snapshot = PeerSnapshot
      .read(Path.of("fixtures/leios/testnet/config/peer-snapshot.json"))
      .fold(e => fail(s"$e"), identity)
    snapshot match
      case LedgerPeerSnapshot.V23(point, magic, pools) =>
        assertEquals(magic, 164L)
        point match
          case SnapshotPoint.Block(slot, hash) =>
            assertEquals(slot, BigInt(174225))
            assertEquals(
              hash.hex,
              "c08965d32722e7f3f6bb385c7ade534561ab085dfa48581d83b46b5663e59628"
            )
          case other => fail(s"$other")
        assertEquals(pools.size, 3)
        // the stakes are the exact decimals of the file, not doubles
        assertEquals(
          pools.head.accumulated.share,
          Rational.fromDecimal(BigDecimal("0.3548468014605265"))
        )
        assertEquals(pools.head.stake.share, pools.head.accumulated.share)
        assertEquals(pools.last.accumulated.share, Rational.one)
        // a domain gets the trailing dot of the reference's FromJSON
        assertEquals(
          pools.head.relays.toVector,
          Vector(LedgerRelay.Domain("leios-node.play.dev.cardano.org.", port(3001)))
        )
      case other => fail(s"$other")
    assertEquals(snapshot.slot, WithOrigin.At(BigInt(174225)))
  }

  test("the snapshot of that file beats a ledger behind it and gives the big peers of the file") {
    val snapshot = PeerSnapshot
      .read(Path.of("fixtures/leios/testnet/config/peer-snapshot.json"))
      .fold(e => fail(s"$e"), identity)
    val chosen = LedgerPeerStake.stakeMapWithSlotOverSource[LedgerRelay](
      WithOrigin.At(170000),
      LedgerSupply.BeforeSlot(),
      Some(snapshot),
      LedgerPeersCache.empty,
      AfterSlot.After(1000)
    )
    assertEquals(chosen.source, StakeSource.Snapshot)
    assertEquals(chosen.maps.big.size, 3)
    assertEquals(chosen.maps.all.size, 3)
    val picked = LedgerPeerStake
      .answer[LedgerKind.Big, LedgerRelay](
        LedgerPeersCache(chosen.maps, chosen.cachedSlot, None),
        5,
        Rng(1L)
      )
      ._2
    picked match
      case LedgerAnswer.Picked(relays, _) => assertEquals(relays.size, 5)
      case other                          => fail(s"$other")
  }

  test("versions 1 and 2 give the slot, a number or \"origin\"; the key is version") {
    val one = ok(v2(pool(host), version = 1))
    val two = ok(v2(pool(host), slot = "\"origin\""))
    assertEquals(one.slot, WithOrigin.At(BigInt(100)))
    assertEquals(two.slot, WithOrigin.Origin)
    assert(one.isInstanceOf[LedgerPeerSnapshot.V2[?]])
    // both give the same pools
    assertEquals(one.pools, two.pools)
  }

  test("version 23 under NodeToClientVersion; the point is the origin or a block") {
    val atOrigin = ok(
      s"""{"NodeToClientVersion": 23, "NetworkMagic": 2, "Point": "origin", "bigLedgerPools": [${pool(
          host
        )}]}"""
    )
    assertEquals(atOrigin.slot, WithOrigin.Origin)
    val atBlock = ok(
      s"""{"NodeToClientVersion": 23, "NetworkMagic": 2, "bigLedgerPools": [${pool(host)}],
         |"Point": {"blockPointSlot": 7, "blockPointHash": "ab"}}""".stripMargin
    )
    atBlock match
      case LedgerPeerSnapshot.V23(SnapshotPoint.Block(slot, hash), magic, _) =>
        assertEquals((slot, hash, magic), (BigInt(7), Bytes.fromArray(Array(0xab.toByte)), 2L))
      case other => fail(s"$other")
  }

  test("a relay: an IP address is an address, a name a domain with a dot, no port is SRV") {
    val relays =
      """[{"address": "192.0.2.1", "port": 3001},
        | {"address": "2001:db8::1", "port": 3002},
        | {"address": "a.example", "port": 3003},
        | {"address": "b.example.", "port": 3004},
        | {"address": "srv.example"},
        | {"address": "c.example", "port": "3005"},
        | {"address": "d.example", "port": 30.5}]""".stripMargin
    val got = ok(v2(pool(relays))).pools.head.relays.toVector
    assertEquals(
      got,
      Vector(
        LedgerRelay.Address(Ipv4(0xc0000201), port(3001)),
        LedgerRelay.Address(Ipv6(0x20010db800000000L, 1L), port(3002)),
        LedgerRelay.Domain("a.example.", port(3003)),
        LedgerRelay.Domain("b.example.", port(3004)),
        LedgerRelay.Srv("srv.example."),
        LedgerRelay.Srv("c.example."),
        LedgerRelay.Srv("d.example.")
      )
    )
  }

  test("a relay whose name is not a valid DNS name is kept as written, with or without a port") {
    // `FromJSON LedgerRelayAccessPoint` (`RelayAccessPoint.hs:191-210`, ouroboros-network
    // c45735a5) appends a dot and checks nothing more: only the name's lookup fails (#1552)
    val relays =
      """[{"address": "relay..example", "port": 3001},
        | {"address": "relay..example", "port": "3001"},
        | {"address": "-bad_name"}]""".stripMargin
    ReferenceBuild.values.foreach { build =>
      val text = build match
        case ReferenceBuild.Release11_1                        => v2(pool(relays))
        case ReferenceBuild.Release11_2 | ReferenceBuild.Leios => v23(pool(relays))
      assertEquals(
        PeerSnapshot
          .decode(text)(using build)
          .map(_.pools.headOption.toVector.flatMap(_.relays.toVector)),
        Right(
          Vector(
            LedgerRelay.Domain("relay..example.", port(3001)),
            LedgerRelay.Srv("relay..example."),
            LedgerRelay.Srv("-bad_name.")
          )
        ),
        build.name
      )
    }
  }

  test("a relay's address is told from a domain as iproute's readMaybe tells them apart") {
    // `readMaybe` of iproute-1.7.15's `Read IP` (`toRelayAccessPoint`, `RelayAccessPoint.hs:202-206`,
    // ouroboros-network c45735a5), which the three builds link (#1558): spaces around an address
    // are read, a trailing dot or a leading zero makes a domain, and an unspecified address is an
    // address, which a snapshot's relays do not refuse
    val relays =
      """[{"address": " 192.0.2.1 ", "port": 3001},
        | {"address": "192.0.2.1.", "port": 3002},
        | {"address": "01.2.3.4", "port": 3003},
        | {"address": "0.0.0.0", "port": 3004},
        | {"address": "::ffff:1.2.3.4", "port": 3005}]""".stripMargin
    ReferenceBuild.values.foreach { build =>
      val text = build match
        case ReferenceBuild.Release11_1                        => v2(pool(relays))
        case ReferenceBuild.Release11_2 | ReferenceBuild.Leios => v23(pool(relays))
      assertEquals(
        PeerSnapshot
          .decode(text)(using build)
          .map(_.pools.headOption.toVector.flatMap(_.relays.toVector)),
        Right(
          Vector(
            LedgerRelay.Address(Ipv4(0xc0000201), port(3001)),
            LedgerRelay.Domain("192.0.2.1.", port(3002)),
            LedgerRelay.Domain("01.2.3.4.", port(3003)),
            LedgerRelay.Address(Ipv4(0), port(3004)),
            LedgerRelay.Address(Ipv6(0L, 0xffff01020304L), port(3005))
          )
        ),
        build.name
      )
    }
  }

  test("the stakes are exact decimals, integers and exponents included") {
    val p = ok(v2(pool(host, acc = "0.1", rel = "1e-1"))).pools.head
    assertEquals(p.accumulated.share, Rational(1, 10))
    assertEquals(p.stake.share, Rational(1, 10))
  }

  test("a stake is read as aeson's Rational: a bounded number or a ratio object (#1547)") {
    // `PoolStake` and `AccPoolStake` derive `FromJSON` from `Rational` (`Type.hs:490-501`,
    // ouroboros-network c45735a5; `:404-414` at 4646039f and 2f1c154f)
    def stakes(acc: String, rel: String)(using ReferenceBuild) =
      PeerSnapshot
        .decode(v23(pool(host, acc, rel)))
        .map(_.pools.head)
        .map(p => (p.accumulated.share, p.stake.share))
    val third = """{"numerator": 1, "denominator": 3}"""
    val component = s"""{"numerator": 1${"0" * 1025}e-1025, "denominator": 2}"""
    ReferenceBuild.values.foreach { build =>
      given ReferenceBuild = build
      // the object form, which the stakes were refused in before
      assertEquals(stakes(third, third), Right((Rational(1, 3), Rational(1, 3))), build.name)
      // the number form, at the exponents' bounds and wrapping at 2^64
      assertEquals(
        stakes("1e0", "1e-1024"),
        Right((Rational.one, Rational(1, BigInt(10).pow(1024))))
      )
      assertEquals(
        stakes("1e18446744073709551616", "1e18446744073709551615"),
        Right((Rational.one, Rational(1, 10)))
      )
      // refused under every build, 11.1's aeson 2.2.5.0 included
      assertEquals(
        PeerSnapshot.decode(v23(pool(host, rel = "0e-1025"))).left.toOption,
        Some(
          PeerSnapshotError.Number(
            "bigLedgerPools[0].relativeStake",
            NumberError.ExponentBelowBound(Scientific(0, -1025))
          )
        ),
        build.name
      )
      assertEquals(
        PeerSnapshot.decode(v23(pool(host, acc = "1e1025"))).left.toOption,
        Some(
          PeerSnapshotError.Number(
            "bigLedgerPools[0].accumulatedStake",
            NumberError.ExponentOutOfBounds(Scientific(1, 1025))
          )
        ),
        build.name
      )
    }
    // a component of the object form is an Integer, bounded below -1024 under 11.2 and Leios only
    assertEquals(
      stakes(component, "1")(using ReferenceBuild.Release11_1),
      Right((Rational(1, 2), Rational.one))
    )
    Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach(build =>
      assertEquals(
        stakes(component, "1")(using build),
        Left(
          PeerSnapshotError.Number(
            "bigLedgerPools[0].accumulatedStake",
            NumberError.InComponent(
              RatioKey.Numerator,
              NumberError.ExponentBelowBound(Scientific(BigInt(10).pow(1025), -1025))
            )
          )
        ),
        build.name
      )
    )
  }

  /** A temporary directory, removed after the test whatever its outcome. */
  private val directory = FunFixture[Path](
    _ => java.nio.file.Files.createTempDirectory("peer-snapshot-suite"),
    d =>
      java.nio.file.Files
        .walk(d)
        .sorted(java.util.Comparator.reverseOrder())
        .forEach(java.nio.file.Files.delete(_))
  )

  directory.test(
    "which versions a build reads, and what a legacy file does at start, in either mode (#1547)"
  ) { dir =>
    // 11.1 reads versions 1 and 2 (ouroboros-network c45735a5 `Type.hs:254-299`) and refuses them
    // at start in either mode (cardano-node 11.1.3 `Run.hs:745`); 11.2 and Leios read version 23
    // only (4646039f and 2f1c154f `Type.hs:230-251`), so a legacy file does not decode: Praos
    // ignores it and Genesis stops (11.2.1 `Run.hs:767-772`, b9c1dbea `:817-822`)
    val third = """{"numerator": 1, "denominator": 3}"""
    val legacy = v2(pool(host, third, third))
    val numbered =
      s"""{"NodeToClientVersion": 2, "slotNo": 100, "bigLedgerPools": [${pool(host)}]}"""
    def started(text: String, mode: ConsensusMode)(using ReferenceBuild) =
      val path = java.nio.file.Files.writeString(dir.resolve("peer-snapshot.json"), text)
      PeerSnapshot.use(Some(path), 2L, UseLedgerPeers.Use(AfterSlot.Always), mode)
    Vector(legacy, numbered).foreach { text =>
      assert(PeerSnapshot.decode(text)(using ReferenceBuild.Release11_1).isRight, text)
      ConsensusMode.values.foreach(mode =>
        assertEquals(
          started(text, mode)(using ReferenceBuild.Release11_1),
          Left(PeerSnapshotRefusal.LegacyVersion),
          s"$mode $text"
        )
      )
    }
    Vector(
      legacy -> PeerSnapshotError.Missing("NodeToClientVersion"),
      numbered -> PeerSnapshotError.UnsupportedVersion(2)
    ).foreach { (text, error) =>
      Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach { build =>
        given ReferenceBuild = build
        assertEquals(PeerSnapshot.decode(text), Left(error), s"${build.name} $text")
        assertEquals(
          started(text, ConsensusMode.PraosMode),
          Right(SnapshotUse.Ignored(error)),
          s"${build.name} $text"
        )
        assertEquals(
          started(text, ConsensusMode.GenesisMode),
          Left(PeerSnapshotRefusal.UnreadableSnapshot(error)),
          s"${build.name} $text"
        )
      }
    }
  }

  directory.test(
    "the magic, the slots and the relay ports are read as their reference types, per build and mode (#1549)"
  ) { dir =>
    // `NetworkMagic` a `Word32`, `slotNo` and `blockPointSlot` `Word64`s, a relay's port an `Int`
    // inside `parseMaybe`: `parseBoundedIntegral`, whose reading no build changes
    // (`src/Data/Aeson/Types/FromJSON.hs:210-212`, aeson v2.2.5.0 and v2.2.5.1)
    val wrap = "e18446744073709551616" // an exponent of 2^64, which wraps to 0
    val hash = "ab" * 32
    def file(magic: String, slot: String, relays: String = host) =
      s"""{"NodeToClientVersion": 23, "NetworkMagic": $magic, "Point": {"blockPointSlot": $slot, "blockPointHash": "$hash"}, "bigLedgerPools": [${pool(
          relays
        )}]}"""
    def started(text: String, mode: ConsensusMode)(using ReferenceBuild) =
      val path = java.nio.file.Files.writeString(dir.resolve("peer-snapshot.json"), text)
      PeerSnapshot.use(Some(path), 2L, UseLedgerPeers.Use(AfterSlot.Always), mode)
    def point(text: String)(using ReferenceBuild) =
      PeerSnapshot.decode(text).map {
        case LedgerPeerSnapshot.V23(SnapshotPoint.Block(slot, _), magic, _) => (magic, slot)
        case other                                                          => fail(s"$other")
      }
    ReferenceBuild.values.foreach { build =>
      given ReferenceBuild = build
      val name = build.name
      // read: any integral notation, the exponent's wrap and -1025, the words' maxima
      assertEquals(point(file(s"2$wrap", s"100$wrap")), Right((2L, BigInt(100))), name)
      assertEquals(
        point(file(s"2${"0" * 1025}e-1025", s"1${"0" * 1025}e-1025")),
        Right((2L, BigInt(1))),
        name
      )
      assertEquals(
        point(file("4294967295", "18446744073709551615")),
        Right((4294967295L, BigInt("18446744073709551615"))),
        name
      )
      assertEquals(point(file("2.0", "1e2")), Right((2L, BigInt(100))), name)
      // refused: a string, past the word, a negative number, a fraction
      val refusals = Vector(
        file("\"2\"", "100") -> PeerSnapshotError.Number(
          "NetworkMagic",
          NumberError.TypeMismatch(JsonKind.String)
        ),
        file("4294967296", "100") -> PeerSnapshotError.Number(
          "NetworkMagic",
          NumberError.NotWord(32, Scientific(4294967296L, 0))
        ),
        file("-1", "100") -> PeerSnapshotError.Number(
          "NetworkMagic",
          NumberError.NotWord(32, Scientific(-1, 0))
        ),
        file("2", "\"100\"") -> PeerSnapshotError.Number(
          "Point.blockPointSlot",
          NumberError.TypeMismatch(JsonKind.String)
        ),
        file("2", "18446744073709551616") -> PeerSnapshotError.Number(
          "Point.blockPointSlot",
          NumberError.NotWord64(Scientific(BigInt("18446744073709551616"), 0))
        ),
        file("2", "100.5") -> PeerSnapshotError.Number(
          "Point.blockPointSlot",
          NumberError.NotWord64(Scientific(1005, -1))
        )
      )
      refusals.foreach { (text, error) =>
        assertEquals(PeerSnapshot.decode(text), Left(error), s"$name $text")
        // a file the reference cannot read: Praos ignores it, Genesis stops
        assertEquals(
          started(text, ConsensusMode.PraosMode),
          Right(SnapshotUse.Ignored(error)),
          name
        )
        assertEquals(
          started(text, ConsensusMode.GenesisMode),
          Left(PeerSnapshotRefusal.UnreadableSnapshot(error)),
          name
        )
      }
      // the wrapped magic is the network's, so the file is used in either mode
      ConsensusMode.values.foreach(mode =>
        assert(
          started(file(s"2$wrap", "100"), mode).exists(_.snapshot.isDefined),
          s"$name $mode"
        )
      )
      // a port is an `Int`: the wrap reads, and one `FromJSON Int` refuses is no port (SRV)
      val ports =
        s"""[{"address": "a.example", "port": 3001$wrap},
           | {"address": "b.example", "port": 3001.0},
           | {"address": "c.example", "port": 1e30},
           | {"address": "d.example", "port": 9223372036854775808},
           | {"address": "e.example", "port": null}]""".stripMargin
      assertEquals(
        PeerSnapshot.decode(file("2", "100", ports)).map(_.pools.head.relays.toVector),
        Right(
          Vector(
            LedgerRelay.Domain("a.example.", port(3001)),
            LedgerRelay.Domain("b.example.", port(3001)),
            LedgerRelay.Srv("c.example."),
            LedgerRelay.Srv("d.example."),
            LedgerRelay.Srv("e.example.")
          )
        ),
        name
      )
      // an `Int` port outside a `Word16`, which the reference wraps, is refused (REF-2 (c))
      assertEquals(
        PeerSnapshot.decode(file("2", "100", """[{"address": "a.example", "port": -1}]""")),
        Left(PeerSnapshotError.Malformed("bigLedgerPools[0].relays[0].port")),
        name
      )
    }
    // 11.1: a legacy file's `slotNo` is a `Word64` as well, so its wrap is read and a string is not
    {
      given ReferenceBuild = ReferenceBuild.Release11_1
      assertEquals(ok(v2(pool(host), slot = s"100$wrap")).slot, WithOrigin.At(BigInt(100)))
      val stringSlot = v2(pool(host), slot = "\"100\"")
      val error = PeerSnapshotError.Number("slotNo", NumberError.TypeMismatch(JsonKind.String))
      assertEquals(PeerSnapshot.decode(stringSlot), Left(error))
      assertEquals(started(stringSlot, ConsensusMode.PraosMode), Right(SnapshotUse.Ignored(error)))
      assertEquals(
        started(stringSlot, ConsensusMode.GenesisMode),
        Left(PeerSnapshotRefusal.UnreadableSnapshot(error))
      )
    }
  }

  test(
    "a version 1 file's relays are read by LedgerRelayAccessPointV1, as a version 2 file's are (#1549)"
  ) {
    // 11.1 reads a version 1 file's relays with `FromJSON LedgerRelayAccessPointV1`
    // (ouroboros-network c45735a5 `Type.hs:266-267`), whose reading is the one of
    // `FromJSON LedgerRelayAccessPoint` (`RelayAccessPoint.hs:286-305` and `:191-210`), so a
    // version 1 file reads as a version 2 file does, and is refused at start as legacy
    val relays =
      """[{"address": "192.0.2.1", "port": 3001},
        | {"address": "2001:db8::1", "port": 3002},
        | {"address": "a.example", "port": 3003},
        | {"address": "srv.example"},
        | {"address": "c.example", "port": "3005"},
        | {"address": "d.example", "port": 30.5},
        | {"address": "e.example", "port": 3006e18446744073709551616}]""".stripMargin
    // the relays a V2-shaped version 1 file and a version 2 file hold
    given ReferenceBuild = ReferenceBuild.Release11_1
    val one = ok(v2(pool(relays), version = 1))
    val two = ok(v2(pool(relays), version = 2))
    assertEquals(one, two)
    assertEquals(
      one.pools.head.relays.toVector,
      Vector(
        LedgerRelay.Address(Ipv4(0xc0000201), port(3001)),
        LedgerRelay.Address(Ipv6(0x20010db800000000L, 1L), port(3002)),
        LedgerRelay.Domain("a.example.", port(3003)),
        LedgerRelay.Srv("srv.example."),
        LedgerRelay.Srv("c.example."),
        LedgerRelay.Srv("d.example."),
        LedgerRelay.Domain("e.example.", port(3006))
      )
    )
    // one the reference cannot read: a relay without an address
    assertEquals(
      PeerSnapshot.decode(v2(pool("""[{"port": 1}]"""), version = 1)),
      Left(PeerSnapshotError.Missing("address"))
    )
    // the later builds do not read version 1 at all (#1547)
    Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach(build =>
      assertEquals(
        PeerSnapshot.decode(v2(pool(relays), version = 1))(using build),
        Left(PeerSnapshotError.Missing("NodeToClientVersion")),
        build.name
      )
    )
  }

  directory.test("a version 1 file at start, per build and mode (#1549)") { dir =>
    // 11.1 reads it and refuses it as legacy in either mode (cardano-node 11.1.3 `Run.hs:745`);
    // 11.2 and Leios cannot read it: Praos ignores it, Genesis stops (11.2.1 `Run.hs:767-772`,
    // b9c1dbea `:817-822`)
    val one =
      v2(pool("""[{"address": "a.example", "port": 3001e18446744073709551616}]"""), version = 1)
    def started(mode: ConsensusMode)(using ReferenceBuild) =
      val path = java.nio.file.Files.writeString(dir.resolve("peer-snapshot.json"), one)
      PeerSnapshot.use(Some(path), 2L, UseLedgerPeers.Use(AfterSlot.Always), mode)
    ConsensusMode.values.foreach(mode =>
      assertEquals(
        started(mode)(using ReferenceBuild.Release11_1),
        Left(PeerSnapshotRefusal.LegacyVersion),
        s"$mode"
      )
    )
    val unread = PeerSnapshotError.Missing("NodeToClientVersion")
    Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach { build =>
      given ReferenceBuild = build
      assertEquals(started(ConsensusMode.PraosMode), Right(SnapshotUse.Ignored(unread)), build.name)
      assertEquals(
        started(ConsensusMode.GenesisMode),
        Left(PeerSnapshotRefusal.UnreadableSnapshot(unread)),
        build.name
      )
    }
  }

  test("what is wrong is named") {
    import PeerSnapshotError.*
    assert(refused("{").isInstanceOf[NotJson])
    // `v .: "version" <|> v .: "NodeToClientVersion"` (11.1): the second's refusal
    assertEquals(refused("{}"), Missing("NodeToClientVersion"))
    assertEquals(refused("""{"version": "2"}"""), Missing("NodeToClientVersion"))
    assertEquals(
      refused("""{"version": "2", "NodeToClientVersion": "23"}"""),
      Number("NodeToClientVersion", NumberError.TypeMismatch(JsonKind.String))
    )
    // the last key tried keeps its typed cause, under every build (#1549)
    ReferenceBuild.values.foreach { build =>
      given ReferenceBuild = build
      assertEquals(
        PeerSnapshot.decode("""{"NodeToClientVersion": "23"}"""),
        Left(Number("NodeToClientVersion", NumberError.TypeMismatch(JsonKind.String))),
        build.name
      )
      assertEquals(
        PeerSnapshot.decode("""{"NodeToClientVersion": 9223372036854775808}"""),
        Left(
          Number(
            "NodeToClientVersion",
            NumberError.NotInt(Scientific(BigInt("9223372036854775808"), 0))
          )
        ),
        build.name
      )
    }
    assertEquals(refused("""{"version": 3}"""), UnsupportedVersion(3))
    assertEquals(refused("""{"version": 2, "bigLedgerPools": []}"""), Missing("slotNo"))
    assertEquals(
      refused("""{"version": 2, "slotNo": -1, "bigLedgerPools": []}"""),
      Number("slotNo", NumberError.NotWord64(Scientific(-1, 0)))
    )
    assertEquals(refused("""{"version": 2, "slotNo": 1}"""), Missing("bigLedgerPools"))
    assertEquals(refused(v2(pool("[]"))), NoRelays(0))
    assertEquals(refused(v2(pool(host) + "," + pool("[]"))), NoRelays(1))
    assertEquals(
      refused(v2("""{"relativeStake": 1, "relays": []}""")),
      Missing("bigLedgerPools[0].accumulatedStake")
    )
    assertEquals(
      refused(v2(pool(host, acc = "\"1\""))),
      Number("bigLedgerPools[0].accumulatedStake", NumberError.NotRatio(JsonKind.String))
    )
    assertEquals(
      refused(v2(pool(host, rel = "-0.5"))),
      Malformed("bigLedgerPools[0].relativeStake")
    )
    assertEquals(
      refused(v2(pool("""[{"address": "a.example", "port": 70000}]"""))),
      Malformed("bigLedgerPools[0].relays[0].port")
    )
    assertEquals(refused(v2(pool("""[{"port": 1}]"""))), Missing("address"))
    assertEquals(
      refused("""{"version": 23, "NetworkMagic": 1, "bigLedgerPools": []}"""),
      Missing("Point")
    )
    assertEquals(
      refused(
        """{"version": 23, "Point": "origin", "NetworkMagic": 4294967296, "bigLedgerPools": []}"""
      ),
      Number("NetworkMagic", NumberError.NotWord(32, Scientific(4294967296L, 0)))
    )
  }

  test("a file that is not there is a typed error") {
    assert(
      PeerSnapshot
        .read(Path.of("fixtures/leios/testnet/config/no-such-snapshot.json"))
        .left
        .exists(_.isInstanceOf[PeerSnapshotError.Unreadable])
    )
  }
