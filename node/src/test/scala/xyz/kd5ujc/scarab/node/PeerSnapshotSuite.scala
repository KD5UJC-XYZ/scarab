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

  test("what is wrong is named") {
    import PeerSnapshotError.*
    assert(refused("{").isInstanceOf[NotJson])
    // `v .: "version" <|> v .: "NodeToClientVersion"` (11.1): the second's refusal
    assertEquals(refused("{}"), Missing("NodeToClientVersion"))
    assertEquals(refused("""{"version": "2"}"""), Missing("NodeToClientVersion"))
    assertEquals(
      refused("""{"version": "2", "NodeToClientVersion": "23"}"""),
      Malformed("NodeToClientVersion")
    )
    assertEquals(refused("""{"version": 3}"""), UnsupportedVersion(3))
    assertEquals(refused("""{"version": 2, "bigLedgerPools": []}"""), Missing("slotNo"))
    assertEquals(
      refused("""{"version": 2, "slotNo": -1, "bigLedgerPools": []}"""),
      Malformed("slotNo")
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
      Malformed("NetworkMagic")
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
