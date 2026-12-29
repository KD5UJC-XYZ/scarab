// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger as node
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.models.runtime.DecodeError
import xyz.kd5ujc.scarab.protocol.StateLayout
import xyz.kd5ujc.scarab.storage.haskell.state.{
  HaskellState,
  HaskellStateCodecs,
  LedgerFileCodecs,
  LeiosStateCodecs,
  NativeLeiosStateCodecs,
  NativeNode11_2StateCodecs,
  NativeNode12StateCodecs,
  NativeStateCodecs,
  Node11_2StateCodecs,
  Node12StateCodecs
}

/** A pool's relays and an account address's network in the ledger state are read as the reference
  * reads them (#1967), so that a state the reference refuses is refused at the read, not kept and
  * then refused by the writer (nightly fuzz, `leios-state` seeds 20796650 and 20812400,
  * `node11_2-state` seeds 20810384 and 20812398), or kept and written back.
  *
  *   - The relays of a registered pool (`spsRelays`) and of the future parameters (`sppRelays`) are
  *     `decCBOR` of a `StrictSeq StakePoolRelay`, each relay `decodeRecordSum` of tags 0 to 2,
  *     `invalidKey` otherwise (cardano-ledger f649f975
  *     `libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:222-236, 406-421, 578-589`;
  *     29a7d656 `:252-267, 443-458, 731-747`; 8261c3ff and 48bf9494 `:275-290, 493-508, 819-835`),
  *     an address and a name in the forms the build's cardano-ledger-binary takes
  *     (`PoolRelays.fromState`).
  *   - An account address (a treasury withdrawal's account, a proposal's return account) is
  *     `fromCborAccountAddress`, which fails on a header with bits 1 to 3 set
  *     (`headerIsAccountAddress`, f649f975 and 29a7d656 `Address.hs:913-916, 930-931, 938-955`;
  *     8261c3ff and 48bf9494 `:930-933, 947-948, 955-972`): its network is 0 or 1.
  */
class StateRelaysAccountsSuite extends FunSuite:
  private def version(major: Long): ProtVer = ProtVer(Word64.fromUnsigned(major), Word64.zero)

  private def hex(s: String): Bytes =
    Bytes.fromHex(s.filterNot(_.isWhitespace)).fold(e => fail(e.toString), identity)

  private def text(s: String): String =
    val b = s.getBytes(java.nio.charset.StandardCharsets.UTF_8)
    val head =
      if b.length < 24 then f"${0x60 + b.length}%02x"
      else if b.length < 256 then f"78${b.length}%02x"
      else fail("too long")
    head + b.map(x => f"${x & 0xff}%02x").mkString

  private val key28 = "01" * 28
  private val hash28 = "05" * 28

  private final case class Family(name: String, codecs: LedgerFileCodecs, major: Long):
    given ProtVer = version(major)
    def layout: StateLayout = codecs.stateLayout

    def poolState(bytes: Bytes): Either[DecodeError.Kind, StakePoolState] =
      codecs.stakePoolState.decodeBytes(bytes, HaskellState.limits).left.map(_.kind)

    def poolParams(bytes: Bytes): Either[DecodeError.Kind, StakePoolParams] =
      codecs.stakePoolParams.decodeBytes(bytes, HaskellState.limits).left.map(_.kind)

    def action(bytes: Bytes): Either[DecodeError.Kind, node.GovAction] =
      codecs.govAction.decodeBytes(bytes, HaskellState.limits).left.map(_.kind)

    def proposal(bytes: Bytes): Either[DecodeError.Kind, node.Proposal] =
      codecs.proposal.decodeBytes(bytes, HaskellState.limits).left.map(_.kind)

  private val families: Vector[Family] = Vector(
    Family("11.1 reference file, version 9", HaskellStateCodecs, 9),
    Family("11.1 native, version 9", NativeStateCodecs, 9),
    Family("11.1 reference file, version 12", HaskellStateCodecs, 12),
    Family("Leios reference file, version 9", LeiosStateCodecs, 9),
    Family("Leios reference file, version 12", LeiosStateCodecs, 12),
    Family("Leios native, version 12", NativeLeiosStateCodecs, 12),
    Family("11.2 reference file, version 9", Node11_2StateCodecs, 9),
    Family("11.2 reference file, version 12", Node11_2StateCodecs, 12),
    Family("11.2 native, version 9", NativeNode11_2StateCodecs, 9),
    Family("11.2 native, version 12", NativeNode11_2StateCodecs, 12),
    Family("12.0 reference file, version 9", Node12StateCodecs, 9),
    Family("12.0 reference file, version 12", Node12StateCodecs, 12),
    Family("12.0 native, version 12", NativeNode12StateCodecs, 12)
  )

  /** A `StakePoolState` holding `relays` and no metadata: ten items in the 11.1 layout, eleven in
    * the Leios, 11.2 and 12.0 layouts with no voting key after the VRF key hash; its sets tagged
    * 258 (from version 9) or not (`set`).
    */
  private def poolState(layout: StateLayout, relays: String, set: String = "d9010280"): Bytes =
    val (head, key) = layout match
      case StateLayout.Node11_1                                          => ("8a", "")
      case StateLayout.Leios | StateLayout.Node11_2 | StateLayout.Node12 => ("8b", "80")
    hex(s"$head 5820${"02" * 32} $key 00 00 d81e820102 8200581c$key28 $set $relays 80 00 $set")

  /** The nine items of `StakePoolParams` (the future parameters) holding `relays`. */
  private def poolParams(relays: String, set: String = "d9010280"): Bytes =
    hex(s"89 581c$key28 5820${"02" * 32} 00 00 d81e820102 581de0$key28 $set $relays f6")

  private def relayRefused(e: node.PoolRelayError): Left[DecodeError.Kind, Nothing] =
    Left(DecodeError.Kind.Domain(node.LedgerDecodeError.PoolRelay(e)))

  private def networkRefused(network: Int): Left[DecodeError.Kind, Nothing] =
    Left(DecodeError.Kind.Domain(VocabError.OutOfRange(VocabError.Kind.Network, BigInt(network))))

  /** Both readers of a pool's relays, the registered pool's and the future parameters'. */
  private def eachReader(f: Family, relays: String)(
      expected: Either[DecodeError.Kind, Unit]
  ): Unit =
    assertEquals(
      f.poolState(poolState(f.layout, relays)).map(_ => ()),
      expected,
      s"${f.name}: state"
    )
    assertEquals(f.poolParams(poolParams(relays)).map(_ => ()), expected, s"${f.name}: params")

  // ---- relays

  test("relays holding an element that is not a relay are refused at the read, in every family") {
    families.foreach { f =>
      eachReader(f, "81 00")(relayRefused(node.PoolRelayError.NotARelay(0)))
      eachReader(f, s"82 8202${text("a")} 80")(relayRefused(node.PoolRelayError.NotARelay(1)))
    }
  }

  test("a relay of an unknown tag or of the wrong length is refused at the read") {
    families.foreach { f =>
      eachReader(f, s"81 8203${text("a")}")(relayRefused(node.PoolRelayError.UnknownTag(0, 3)))
      eachReader(f, s"81 8302${text("a")}00")(
        relayRefused(node.PoolRelayError.WrongLength(0, 2, 3))
      )
    }
  }

  test("a relay's DNS name is at most 128 bytes from version 9, and 64 below it") {
    families.foreach { f =>
      eachReader(f, s"81 8202${text("a" * 128)}")(Right(()))
      eachReader(f, s"81 8202${text("a" * 129)}")(
        relayRefused(node.PoolRelayError.DnsNameTooLong(0, 129))
      )
    }
    Vector(HaskellStateCodecs, NativeStateCodecs, LeiosStateCodecs, Node12StateCodecs).foreach {
      codecs =>
        val f = Family(s"${codecs.stateLayout}, version 2", codecs, 2)
        def read(relays: String) = f.poolState(poolState(f.layout, relays, set = "80")).map(_ => ())
        assertEquals(read(s"81 8202${text("a" * 64)}"), Right(()), f.name)
        assertEquals(
          read(s"81 8202${text("a" * 65)}"),
          relayRefused(node.PoolRelayError.DnsNameTooLong(0, 65)),
          f.name
        )
    }
  }

  /** Both readers of a pool's relays read `relays`, and both writers write `written` for them. */
  private def readsAndWrites(f: Family, relays: String, written: String): Unit =
    given ProtVer = version(f.major)
    val state =
      f.poolState(poolState(f.layout, relays)).fold(k => fail(s"${f.name}: $k"), identity)
    assertEquals(
      f.codecs.stakePoolState.write(state),
      Right(poolState(f.layout, written)),
      s"${f.name}: state"
    )
    val params = f.poolParams(poolParams(relays)).fold(k => fail(s"${f.name}: $k"), identity)
    assertEquals(
      f.codecs.stakePoolParams.write(params),
      Right(poolParams(written)),
      s"${f.name}: params"
    )

  test("a chunked DNS name is read only in the 11.2 layout from version 12, and written definite") {
    // `decodeString`: definite or chunked from version 12 in the 11.2 build (cardano-ledger-binary
    // 29a7d656 `Decoding/Decoder.hs:1555-1561`), definite at every version in the 11.1 build
    // (048b78d2 `:1614-1615`), the Leios build (8261c3ff `:1555-1557`) and 12.0 (89d02d31, the same
    // lines); `EncCBOR DnsName` writes it definite
    val chunked = "81 8202 7f6161ff"
    families.foreach { f =>
      f.layout match
        case StateLayout.Node11_2 if f.major >= 12 =>
          readsAndWrites(f, chunked, s"81 8202${text("a")}")
        case StateLayout.Leios | StateLayout.Node12 | StateLayout.Node11_1 | StateLayout.Node11_2 =>
          eachReader(f, chunked)(relayRefused(node.PoolRelayError.IndefiniteDnsName(0)))
    }
  }

  test("a chunked address is read only in the 11.1 and 11.2 layouts from version 12") {
    // `decodeBytes`: definite or chunked from version 12 in the 11.1 build (cardano-ledger-binary
    // 048b78d2 `Decoding/Decoder.hs:355-373`) and the 11.2 build (29a7d656 `:358-363`), definite
    // at every version in the Leios build (8261c3ff `:358-359`) and 12.0 (89d02d31, the same lines);
    // the chunks are joined, and the address is written definite
    val ipv6 = "0102030405060708" + "090a0b0c0d0e0f10"
    val addresses = Vector(
      "81 8400f6 5f42c000420201ff f6" -> "81 8400f6 44c0000201 f6",
      s"81 8400f6f6 5f48${ipv6.take(16)}48${ipv6.drop(16)}ff" -> s"81 8400f6f6 50$ipv6"
    )
    families.foreach { f =>
      addresses.foreach { (chunked, definite) =>
        f.layout match
          case StateLayout.Node11_1 | StateLayout.Node11_2 if f.major >= 12 =>
            readsAndWrites(f, chunked, definite)
          case StateLayout.Leios | StateLayout.Node12 | StateLayout.Node11_1 |
              StateLayout.Node11_2 =>
            eachReader(f, chunked)(relayRefused(node.PoolRelayError.IndefiniteAddress(0)))
      }
    }
  }

  test("relays the reference reads are kept and written back as they came") {
    val relays = Vector(
      "80",
      s"81 8202${text("pool.example")}",
      s"82 8400190bb9f6f6 8301f6${text("relay.example")}",
      s"81 8400f6 44c0000201 f6"
    )
    families.foreach { f =>
      given ProtVer = version(f.major)
      relays.foreach { r =>
        val stateBytes = poolState(f.layout, r)
        val state = f.poolState(stateBytes).fold(k => fail(s"${f.name} $r: $k"), identity)
        assertEquals(f.codecs.stakePoolState.write(state), Right(stateBytes), s"${f.name} $r")
        val paramsBytes = poolParams(r)
        val params = f.poolParams(paramsBytes).fold(k => fail(s"${f.name} $r: $k"), identity)
        assertEquals(f.codecs.stakePoolParams.write(params), Right(paramsBytes), s"${f.name} $r")
      }
    }
  }

  // ---- an account address's network

  /** `TreasuryWithdrawals`, `[2, {account: 7}, null]`, to the account of header `header`. */
  private def withdrawal(header: String): Bytes = hex(s"8302 a1 581d$header$hash28 07 f6")

  /** A `ProposalProcedure` of an info action, its deposit returned to the account of `header`. */
  private def proposal(header: String): Bytes =
    hex(s"84 00 581d$header$hash28 8106 82${text("")}5820${"03" * 32}")

  test("a withdrawal's account of network 2 to 15 is refused at the read (node11_2-state)") {
    families.foreach { f =>
      Vector("e2" -> 2, "e4" -> 4, "f2" -> 2, "ef" -> 15).foreach { (h, network) =>
        assertEquals(f.action(withdrawal(h)), networkRefused(network), s"${f.name} $h")
      }
    }
  }

  test("a proposal's return account of network 2 to 15 is refused at the read, not written back") {
    families.foreach { f =>
      Vector("e2" -> 2, "e4" -> 4, "f2" -> 2, "ef" -> 15).foreach { (h, network) =>
        assertEquals(f.proposal(proposal(h)), networkRefused(network), s"${f.name} $h")
      }
    }
  }

  test("accounts of network 0 and 1 are read and written back as they came") {
    families.foreach { f =>
      given ProtVer = version(f.major)
      Vector("e0", "e1", "f0", "f1").foreach { h =>
        val action = f.action(withdrawal(h)).fold(k => fail(s"${f.name} $h: $k"), identity)
        assertEquals(f.codecs.govAction.write(action), Right(withdrawal(h)), s"${f.name} $h")
        val p = f.proposal(proposal(h)).fold(k => fail(s"${f.name} $h: $k"), identity)
        assertEquals(p.returnAccount.network, Integer.parseInt(h, 16) & 0x0f, s"${f.name} $h")
        assertEquals(f.codecs.proposal.write(p), Right(proposal(h)), s"${f.name} $h")
      }
    }
  }
