// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.haskell.state

import cats.syntax.all.*
import munit.ScalaCheckSuite
import org.scalacheck.{Arbitrary, Gen}
import org.scalacheck.Prop.forAll
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger as node
import xyz.kd5ujc.scarab.ledger.rules.Convert
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.ledger.state.VocabularyGen.given
import xyz.kd5ujc.scarab.models.runtime.{Codec, DecodeError}
import xyz.kd5ujc.scarab.protocol.StateLayout
import xyz.kd5ujc.scarab.storage.haskell.state.Wire.imap
import xyz.kd5ujc.scarab.models.runtime.ConstraintViolation

/** `PState` 's future parameters at the state's types ([[StakePoolParams]]) keep the bytes the
  * state's `PState` had while it held the node's parameters: the codec of `PState` as it was, the
  * future map written by the node's parameters' codec, writes what the codec of `PState` writes
  * now, and each reads the other's bytes as the same pools, in the 11.1 layout, the 11.2 layout and
  * the Leios build's, at Conway's version and at Dijkstra's (`State/StakePool.hs:550-589` at
  * cardano-ledger f649f975, `:701-772` at 9df9f98c).
  */
class FuturePoolParamsCodecSuite extends ScalaCheckSuite:
  /** `PState` holding the node's parameters, as it was before the state's parameters, with the
    * voting keys' hashes the Leios layout writes after the retiring pools.
    */
  private final case class FlatPState(
      vrfKeyHashes: SortedMap[VRFVerKeyHash, NonZero[Word64]],
      stakePools: SortedMap[KeyHash[StakePool], StakePoolState],
      future: SortedMap[KeyHash[StakePool], node.PoolParams],
      retiring: SortedMap[KeyHash[StakePool], EpochNo],
      blsKeyHashes: SortedSet[BlsVerKeyHash]
  )

  /** The four fields of [[FlatPState]] the 11.1 layout writes. */
  private final case class FlatPStateFields(
      vrfKeyHashes: SortedMap[VRFVerKeyHash, NonZero[Word64]],
      stakePools: SortedMap[KeyHash[StakePool], StakePoolState],
      future: SortedMap[KeyHash[StakePool], node.PoolParams],
      retiring: SortedMap[KeyHash[StakePool], EpochNo]
  )

  private def version(major: Long): ProtVer = ProtVer(Word64.fromUnsigned(major), Word64.zero)

  /** The codecs of a layout's family at a version: the codec of `PState` as it was, and now. */
  private final case class Codecs(
      family: LedgerFileCodecs,
      layout: StateLayout,
      flat: Codec[FlatPState],
      typed: Codec[PState],
      params: Codec[StakePoolParams],
      flatParams: Codec[node.PoolParams]
  )

  private def codecs(family: LedgerFileCodecs, major: Long): Codecs =
    given ProtVer = version(major)
    val vrf = Wire.mapOf(family.vrfVerKeyHash, family.nonZero[Word64](using Wire.word64))
    val pools = Wire.mapOf(family.keyHash[StakePool], family.stakePoolState)
    val future = Wire.mapOf(family.keyHash[StakePool], family.poolParams)
    val retiring = Wire.mapOf(family.keyHash[StakePool], family.epochNo)
    // the Leios layout's `PState` has a fifth field, the voting keys' hashes (`encodeListLen 5`,
    // cardano-ledger fa5547e6 `libs/cardano-ledger-core/src/Cardano/Ledger/State/CertState.hs:272-274`)
    val flat: Codec[FlatPState] = family.stateLayout match
      case StateLayout.Node11_1 | StateLayout.Node11_2 =>
        Record
          .of[FlatPStateFields]((vrf, pools, future, retiring))
          .imap(f =>
            FlatPState(
              f.vrfKeyHashes,
              f.stakePools,
              f.future,
              f.retiring,
              Sorted.emptySet[BlsVerKeyHash]
            )
          )(p => FlatPStateFields(p.vrfKeyHashes, p.stakePools, p.future, p.retiring))
      case StateLayout.Leios | StateLayout.Node12 =>
        Record.of[FlatPState](
          (vrf, pools, future, retiring, Wire.setOf(family.blsVerKeyHash))
        )
    Codecs(
      family,
      family.stateLayout,
      flat,
      family.pState,
      family.stakePoolParams,
      family.poolParams
    )

  private val families: Vector[Codecs] = Vector(
    codecs(HaskellStateCodecs, 9),
    codecs(NativeStateCodecs, 9),
    codecs(LeiosStateCodecs, 9),
    codecs(LeiosStateCodecs, 12),
    codecs(NativeLeiosStateCodecs, 12),
    codecs(Node11_2StateCodecs, 9),
    codecs(Node11_2StateCodecs, 12),
    codecs(NativeNode11_2StateCodecs, 9),
    codecs(Node12StateCodecs, 9),
    codecs(Node12StateCodecs, 12),
    codecs(NativeNode12StateCodecs, 12)
  )

  private def arb[A: Arbitrary]: Gen[A] = Arbitrary.arbitrary[A]

  private def readOk[A](codec: Codec[A], bytes: Bytes): A =
    codec.decodeBytes(bytes, HaskellState.limits).fold(e => fail(e.render), identity)

  /** A pool's state in `layout`, its voting key's place empty in the Leios layout. */
  private def inLayout(s: StakePoolState, layout: StateLayout): StakePoolState =
    s.copy(blsKey = PoolBlsKey.certified(layout))

  private def pState(layout: StateLayout): Gen[(PState, FlatPState)] =
    Gen
      .zip(
        LedgerStateGen.sortedMap(arb[VRFVerKeyHash], arb[NonZero[Word64]]),
        LedgerStateGen.sortedMap(arb[KeyHash[StakePool]], StateGen.stakePoolState),
        Gen.nonEmptyListOf(Gen.zip(arb[KeyHash[StakePool]], StateGen.poolParams)),
        LedgerStateGen.sortedMap(arb[KeyHash[StakePool]], arb[EpochNo])
      )
      .map { (vrfs, pools, future, retiring) =>
        val current = pools.transform((_, s) => inLayout(s, layout))
        val flat = Sorted.map(future.toVector)
        (
          PState(
            vrfs,
            current,
            flat.transform((_, p) => Build.stakePoolParams(p, PoolParamsBlsKey.certified(layout))),
            retiring,
            Sorted.emptySet[BlsVerKeyHash]
          ),
          FlatPState(vrfs, current, flat, retiring, Sorted.emptySet[BlsVerKeyHash])
        )
      }

  families.foreach { c =>
    property(
      s"${c.layout} at the codec's version: a non-empty future map writes the bytes it did"
    ) {
      forAll(pState(c.layout)) { (typed, flat) =>
        val bytes = c.flat.write(flat).fold(v => fail(v.toString), identity)
        assertEquals(c.typed.write(typed), Right(bytes))
        assertEquals(readOk(c.typed, bytes), typed)
        assertEquals(c.flat.write(readOk(c.flat, c.typed.encodeUnchecked(typed))), Right(bytes))
      }
    }
  }

  test(
    "a genesis pool's negative pledge and cost are written as the node's parameters write them"
  ) {
    val p = node.PoolParams(
      Bytes(Vector.fill(28)(2.toByte)),
      Bytes(Vector.fill(32)(3.toByte)),
      BigInt(-1),
      -(BigInt(1) << 70),
      Rational(1, 2),
      node.RewardAccount(1, node.Credential.Script(Bytes(Vector.fill(28)(4.toByte)))),
      Set(Bytes(Vector.fill(28)(5.toByte))),
      Bytes.empty,
      None
    )
    families.foreach { c =>
      val typed = Build.stakePoolParams(p, PoolParamsBlsKey.certified(c.layout))
      assertEquals(c.params.write(typed), c.flatParams.write(p), c.layout.toString)
      assert(c.params.write(typed).isRight)
    }
  }

  private val keyedParams = Build.stakePoolParams(
    node.PoolParams(
      Bytes(Vector.fill(28)(2.toByte)),
      Bytes(Vector.fill(32)(3.toByte)),
      BigInt(0),
      BigInt(0),
      Rational(1, 2),
      node.RewardAccount(0, node.Credential.Key(Bytes(Vector.fill(28)(4.toByte)))),
      Set.empty,
      Bytes.empty,
      None
    )
  )

  /** A valid voting key (`BlsKey`, 9df9f98c `State/StakePool.hs:532-542`): a key of the devnet's.
    */
  private val key: BlsKey = LeiosGen.keys.head

  /** `withStakePoolParamsFlatEncoding` (`:716-736`) of the parameters' nine items `nine` with
    * `third` third: ten items.
    */
  private def ten(nine: Bytes, third: Bytes): Bytes =
    Bytes(
      Vector(0x8a.toByte) ++ nine.value.slice(1, 1 + 30 + 34) ++ third.value ++
        nine.value.drop(1 + 30 + 34)
    )

  /** `EncCBOR BlsKey` (`:532-536`): `[bytes .size 96, bytes .size 48]`. */
  private val keyItem = StateGen.item { w =>
    w.arrayHead(2)
    w.bytes(key.key)
    w.bytes(key.proofOfPossession)
  }

  test(
    "the 11.2 layout from version 12: no key read as none, a key refused (StakePool.hs:735-765)"
  ) {
    // cardano-ledger 29a7d656 reads the key's place as the Leios build does; this build holds a
    // pool's parameters only without a key
    val c = codecs(Node11_2StateCodecs, 12)
    val none = keyedParams.copy(blsKey = PoolParamsBlsKey.Node11_2)
    val nine = c.flatParams.encodeUnchecked(Convert.poolParamsBack(keyedParams))
    assertEquals(c.params.write(none), Right(nine))
    assertEquals(readOk(c.params, ten(nine, Bytes(Vector(0xf6.toByte)))), none)
    assertEquals(readOk(c.params, nine), none)
    Vector(c.params, c.flatParams).foreach { codec =>
      assertEquals(
        codec.decodeBytes(ten(nine, keyItem), HaskellState.limits).left.map(_.kind),
        Left(DecodeError.Kind.Domain(xyz.kd5ujc.scarab.protocol.DijkstraNotYet.PoolParamsBlsKey))
      )
    }
  }

  test("a voting key in the Leios layout: ten items from version 12, the key third, read back") {
    val keyed = keyedParams.copy(blsKey = PoolParamsBlsKey.Leios(Some(key)))
    Vector(codecs(LeiosStateCodecs, 12), codecs(NativeLeiosStateCodecs, 12)).foreach { c =>
      val nine = c.flatParams.encodeUnchecked(Convert.poolParamsBack(keyedParams))
      val bytes = ten(nine, keyItem)
      assertEquals(c.params.write(keyed), Right(bytes), c.toString)
      assertEquals(readOk(c.params, bytes), keyed)
      // with no key: nine items written; ten whose third is null, and nine, read as no key
      val none = keyedParams.copy(blsKey = PoolParamsBlsKey.Leios(None))
      assertEquals(c.params.write(none), Right(nine))
      assertEquals(readOk(c.params, ten(nine, Bytes(Vector(0xf6.toByte)))), none)
      assertEquals(readOk(c.params, nine), none)
      // the key is read as the reference reads it: a point the decoder refuses is refused
      val bad = StateGen.item { w =>
        w.arrayHead(2)
        w.bytes(Bytes(Vector.fill(192)(6.toByte)))
        w.bytes(key.proofOfPossession)
      }
      assert(c.params.decodeBytes(ten(nine, bad), HaskellState.limits) match {
        case Left(
              DecodeError(
                DecodeError.Kind
                  .Domain(xyz.kd5ujc.scarab.ledger.LedgerDecodeError.LeiosCertificate(_)),
                _,
                _,
                _
              )
            ) =>
          true
        case _ => false
      })
    }
  }

  test("keyed parameters' relays are read as the reference reads them at version 12") {
    val c = codecs(NativeLeiosStateCodecs, 12)
    // ten items with the key third and `relays` ninth (`decodeStakePoolParamsFlat`, `:746-771`)
    def keyedWith(relays: String): Bytes =
      Bytes(
        hex(s"8a 581c$key28 5820${"02" * 32}").value ++ keyItem.value ++
          hex(s"00 00 d81e820102 581de0$key28 d9010280 $relays f6").value
      )
    val name = "6d" + "relay.example".getBytes("UTF-8").map(b => f"$b%02x").mkString
    def read(relays: String) =
      c.params.decodeBytes(keyedWith(relays), HaskellState.limits).left.map(_.kind)
    // a relay of tag 3 is refused, as the reference refuses it (`invalidKey`,
    // `State/StakePool.hs:473`, cardano-ledger 9df9f98c)
    assertEquals(
      read(s"81 82 03 $name"),
      Left(
        DecodeError.Kind.Domain(
          node.LedgerDecodeError.PoolRelay(node.PoolRelayError.UnknownTag(0, BigInt(3)))
        )
      )
    )
    // a DNS name of 129 bytes is refused (`textDecCBOR 128`, `BaseTypes.hs:692-698`,
    // cardano-ledger 9df9f98c)
    val long = "7881" + "61" * 129
    assertEquals(
      read(s"81 82 02 $long"),
      Left(
        DecodeError.Kind.Domain(
          node.LedgerDecodeError.PoolRelay(node.PoolRelayError.DnsNameTooLong(0, 129))
        )
      )
    )
    // a name read definite; chunked text refused, as the Leios build's `decodeString` takes definite
    // text only at every version (cardano-ledger-binary 8261c3ff `Decoding/Decoder.hs:1555-1557`)
    val definite = read(s"81 83 01 f6 $name").map(_.relays)
    assertEquals(definite.map(_.isEmpty), Right(false))
    val chunked = "7f 66" + "relay.".getBytes("UTF-8").map(b => f"$b%02x").mkString + " 67" +
      "example".getBytes("UTF-8").map(b => f"$b%02x").mkString + " ff"
    assertEquals(
      read(s"81 83 01 f6 $chunked"),
      Left(
        DecodeError.Kind.Domain(
          node.LedgerDecodeError.PoolRelay(node.PoolRelayError.IndefiniteDnsName(0))
        )
      )
    )
  }

  test("the 12.0 layout reads no chunked string of a pool's parameters, the Leios layout some") {
    // `decodeBytes`, `decodeByteArray` and `decodeString` are definite at every version
    // (cardano-ledger 89d02d31 `Binary/Decoding/Decoder.hs:354-362, 1383-1384, 1555-1556`). The
    // Leios layout holds to that in relays only (#1967)
    def split(b: Bytes): String =
      val (x, y) = (b.take(40), b.drop(40))
      f"5f 5828${x.hex} 58${y.size}%02x${y.hex} ff"
    val vk = s"58c0${key.key.hex}"
    val pop = s"5860${key.proofOfPossession.hex}"
    val definite = Vector(vk, pop, "8400 f6 4401020304 f6", "82 6161", s"5820${"07" * 32}")
    val relayAt = 2
    val chunked = Vector(
      split(key.key),
      split(key.proofOfPossession),
      "8400 f6 5f 420102 420304 ff f6",
      "82 7f 6161 6162 ff",
      s"5f 50${"07" * 16} 50${"07" * 16} ff"
    )
    def item(parts: Vector[String]): Bytes = parts match
      case Vector(k, p, relay, url, hash) =>
        hex(
          s"8a 581c$key28 5820${"02" * 32} 82 $k $p 00 00 d81e820102 581de0$key28 d9010280 " +
            s"81 $relay $url $hash"
        )
      case other => fail(other.toString)
    val leios = Vector(codecs(LeiosStateCodecs, 12), codecs(NativeLeiosStateCodecs, 12))
    val node12 = Vector(codecs(Node12StateCodecs, 12), codecs(NativeNode12StateCodecs, 12))
    def reads(c: Codecs, bytes: Bytes) = c.params.decodeBytes(bytes, HaskellState.limits)
    (leios ++ node12).foreach(c =>
      assert(reads(c, item(definite)).isRight, s"${c.layout}: ${reads(c, item(definite))}")
    )
    chunked.indices.foreach { at =>
      val bytes = item(definite.updated(at, chunked(at)))
      leios.foreach(c =>
        assertEquals(reads(c, bytes).isRight, at != relayAt, s"${c.layout} at $at")
      )
      node12.foreach(c => assert(reads(c, bytes).isLeft, s"${c.layout} at $at"))
    }
  }

  test("a voting key below version 12 is not written, as the reference drops it; nor in 11.1") {
    val keyed = keyedParams.copy(blsKey = PoolParamsBlsKey.Leios(Some(key)))
    val c = codecs(LeiosStateCodecs, 9)
    assertEquals(
      c.params.write(keyed),
      c.flatParams.write(Convert.poolParamsBack(keyedParams))
    )
    families.foreach { c =>
      val other = c.layout match
        case StateLayout.Node11_1 => PoolParamsBlsKey.Leios(Some(key))
        case StateLayout.Leios    => PoolParamsBlsKey.Node11_1
        case StateLayout.Node11_2 => PoolParamsBlsKey.Node11_1
        case StateLayout.Node12   => PoolParamsBlsKey.Leios(Some(key))
      assert(
        c.params.write(keyedParams.copy(blsKey = other)) match {
          case Left(ConstraintViolation(_, _, _, _)) => true
          case _                                     => false
        },
        s"${c.layout}: another layout"
      )
    }
  }

  property("the Leios layout's future map with voting keys reads back what it writes") {
    val c = codecs(NativeLeiosStateCodecs, 12)
    forAll(pState(StateLayout.Leios), Gen.oneOf(LeiosGen.keys)) { (pair, k) =>
      val (typed, _) = pair
      val keyed = typed.copy(future =
        typed.future.transform((_, p) => p.copy(blsKey = PoolParamsBlsKey.Leios(Some(k))))
      )
      val bytes = c.typed.write(keyed).fold(v => fail(v.toString), identity)
      assertEquals(readOk(c.typed, bytes), keyed)
    }
  }

  // ---- the read of the two fields the node's parameters' codec keeps unread (owner's decision of
  // 2026-11-19, #85 item 38): the metadata as `DecCBOR PoolMetadata` at the state's version
  // (`State/StakePool.hs:522-524` at f649f975, `:683-685` at 9df9f98c) and the account's network
  // as `decodeAccountAddressT` (`Address.hs:930-948`, f649f975)

  private def hex(s: String): Bytes =
    Bytes.fromHex(s.filterNot(_.isWhitespace)).fold(e => fail(e.toString), identity)

  private val key28 = "01" * 28

  /** Nine items of `StakePoolParams`, its account's header `header` and its metadata `metadata`;
    * the owners' empty set tagged 258 (from version 9) or not (`owners`).
    */
  private def stored(metadata: String, header: String = "e0", owners: String = "d9010280"): Bytes =
    hex(s"89 581c$key28 5820${"02" * 32} 00 00 d81e820102 581d$header$key28 $owners 80 $metadata")

  private def readAt(
      major: Long,
      bytes: Bytes,
      family: LedgerFileCodecs = HaskellStateCodecs
  ): Either[DecodeError.Kind, StakePoolParams] =
    given ProtVer = version(major)
    family.stakePoolParams.decodeBytes(bytes, HaskellState.limits).left.map(_.kind)

  private def refused(e: node.LedgerDecodeError): Left[DecodeError.Kind, StakePoolParams] =
    Left(DecodeError.Kind.Domain(e))

  private def text(s: String): String =
    val b = s.getBytes(java.nio.charset.StandardCharsets.UTF_8)
    val head =
      if b.length < 24 then f"${0x60 + b.length}%02x"
      else if b.length < 256 then f"78${b.length}%02x"
      else fail("too long")
    head + b.map(x => f"${x & 0xff}%02x").mkString

  test("the future metadata is a record of a URL and a byte string; anything else is refused") {
    Vector(9L, 12L).foreach { major =>
      assert(readAt(major, stored(s"82 ${text("x")} 4100")).isRight, s"$major")
      assertEquals(
        readAt(major, stored(s"82 ${text("x")} 00")),
        refused(
          node.LedgerDecodeError.Expected(
            node.DecodeField.PoolMetadataHash,
            node.LedgerDecodeError.Shape.Bytes,
            xyz.kd5ujc.scarab.codec.Value.UInt(0)
          )
        ),
        s"$major"
      )
      assertEquals(
        readAt(major, stored(s"83 ${text("x")} 4100 00")),
        refused(node.LedgerDecodeError.ArrayLength(node.DecodeField.PoolMetadata, 2, 3)),
        s"$major"
      )
      assertEquals(
        readAt(major, stored("82 00 4100")),
        refused(
          node.LedgerDecodeError.Expected(
            node.DecodeField.PoolMetadataURL,
            node.LedgerDecodeError.Shape.Text,
            xyz.kd5ujc.scarab.codec.Value.UInt(0)
          )
        ),
        s"$major"
      )
    }
  }

  test("the future metadata's URL is at most 64 bytes below version 9 and 128 from it") {
    assertEquals(
      readAt(2, stored(s"82 ${text("u" * 64)} 4100", owners = "80")).map(_ => ()),
      Right(())
    )
    assertEquals(
      readAt(2, stored(s"82 ${text("u" * 65)} 4100", owners = "80")),
      refused(node.LedgerDecodeError.TextTooLong(node.DecodeField.PoolMetadataURL, 64, 65))
    )
    assert(readAt(9, stored(s"82 ${text("u" * 128)} 4100")).isRight)
    assertEquals(
      readAt(9, stored(s"82 ${text("u" * 129)} 4100")),
      refused(node.LedgerDecodeError.TextTooLong(node.DecodeField.PoolMetadataURL, 128, 129))
    )
  }

  test(
    "the future metadata's hash is read chunked from version 12, its URL only in the Leios build"
  ) {
    val chunkedUrl = "82 7f6178ff 4100"
    val chunkedHash = s"82 ${text("x")} 5f4100ff"
    val url = refused(node.LedgerDecodeError.IndefiniteLength(node.DecodeField.PoolMetadataURL))
    val hash = refused(node.LedgerDecodeError.IndefiniteLength(node.DecodeField.PoolMetadataHash))
    def readOk(major: Long, m: String, family: LedgerFileCodecs): StakePoolParams =
      val read = readAt(major, stored(m), family).fold(k => fail(k.toString), identity)
      assertEquals(read.metadata.map(_.hash), Some(hex("00")), m)
      // and written as the node's parameters write it, from the values
      given ProtVer = version(major)
      assertEquals(
        family.stakePoolParams.write(read),
        family.poolParams.write(Convert.poolParamsBack(read)),
        m
      )
      read
    // below 12 neither build reads either chunked
    Vector(HaskellStateCodecs, LeiosStateCodecs).foreach { family =>
      assertEquals(readAt(9, stored(chunkedUrl), family), url)
      assertEquals(readAt(9, stored(chunkedHash), family), hash)
    }
    // from 12 both builds read a chunked hash (`decodeByteArray`, `Decoder.hs:1429-1448` at f649f975)
    readOk(12, chunkedHash, HaskellStateCodecs)
    readOk(12, chunkedHash, LeiosStateCodecs)
    // and only the Leios build a chunked URL: `decodeString` takes definite text at every version
    // at f649f975, and chunked text from 12 at 9df9f98c (`Decoding/Decoder.hs:1564-1598`)
    assertEquals(readAt(12, stored(chunkedUrl), HaskellStateCodecs), url)
    readOk(12, chunkedUrl, LeiosStateCodecs)
  }

  test("a future VRF key hash of 31 bytes is refused by the state's reader") {
    val short = hex(s"89 581c$key28 581f${"02" * 31} 00 00 d81e820102 581de0$key28 d9010280 80 f6")
    Vector(HaskellStateCodecs, LeiosStateCodecs).foreach { family =>
      // `sppVrf` is a 32-byte hash (`decodeStakePoolParamsFlat`, `State/StakePool.hs:578-589` at
      // f649f975, `:746-772` at 9df9f98c), read by the node's parameters' codec
      assertEquals(readAt(9, short, family), Left(DecodeError.Kind.BadSize("32", 31)))
    }
  }

  // ---- the 12.0 layout's own reading (#1979)

  test("the 12.0 layout reads the relays of every pool as 12.0.0 reads them") {
    // `DecCBOR StakePoolRelay` (cardano-ledger 48bf9494 `State/StakePool.hs:493-508`), in a
    // registered pool and in parameters of nine items, of ten with a null key and with a key
    val vrf = s"5820${"02" * 32}"
    val account = s"581de0$key28"
    val shapes: Vector[(String, String => String)] = Vector(
      "nine" -> (r => s"89 581c$key28 $vrf 00 00 d81e820102 $account d9010280 $r f6"),
      "null key" -> (r => s"8a 581c$key28 $vrf f6 00 00 d81e820102 $account d9010280 $r f6"),
      "key" -> (r => s"8a 581c$key28 $vrf ${keyItem.hex} 00 00 d81e820102 $account d9010280 $r f6")
    )
    def registered(r: String): String =
      s"8b $vrf 80 00 00 d81e820102 8200581c$key28 d9010280 $r 80 00 d9010280"
    val refusals = Vector(
      "8100" -> node.PoolRelayError.NotARelay(0),
      "81820300" -> node.PoolRelayError.UnknownTag(0, BigInt(3)),
      "8184001a00010000f6f6" -> node.PoolRelayError.BadPort(0),
      "818400f65f420102420304fff6" -> node.PoolRelayError.IndefiniteAddress(0),
      "8182027f61616162ff" -> node.PoolRelayError.IndefiniteDnsName(0),
      s"8182027881${"61" * 129}" -> node.PoolRelayError.DnsNameTooLong(0, 129)
    )
    val good = Vector("80", "818400190bb94401020304f6", "8182026161", "9f8301f66161ff")
    Vector(codecs(Node12StateCodecs, 12), codecs(NativeNode12StateCodecs, 12)).foreach { c =>
      val pool = c.family.stakePoolState(using version(12))
      val readers: Vector[(String, String => Either[DecodeError.Kind, Unit])] =
        shapes.map((name, item) =>
          name -> ((r: String) =>
            c.params.decodeBytes(hex(item(r)), HaskellState.limits).bimap(_.kind, _ => ())
          )
        ) :+ ("registered" -> ((r: String) =>
          pool.decodeBytes(hex(registered(r)), HaskellState.limits).bimap(_.kind, _ => ())
        ))
      readers.foreach { (name, read) =>
        good.foreach(r => assertEquals(read(r), Right(()), s"$name: $r"))
        refusals.foreach((r, e) =>
          assertEquals(
            read(r),
            Left(DecodeError.Kind.Domain(node.LedgerDecodeError.PoolRelay(e))),
            s"$name: $r"
          )
        )
      }
    }
  }

  test("the 12.0 layout reads no account of a network above 1, wherever a state holds one") {
    // `headerIsAccountAddress` (cardano-ledger 48bf9494 `Address.hs:930-933, 947-948`)
    given ProtVer = version(10)
    Vector(Node12StateCodecs, NativeNode12StateCodecs).foreach { family =>
      def reads[A](codec: Codec[A], item: String) =
        codec.decodeBytes(hex(item), HaskellState.limits).bimap(_.kind, _ => ())
      Vector("e0", "e1", "f0", "f1").foreach { h =>
        assertEquals(reads(family.rewardAccount, s"581d$h$key28"), Right(()), h)
        assertEquals(reads(family.govAction, s"8302a1581d$h${key28}07f6"), Right(()), h)
      }
      Vector("e2" -> 2, "e8" -> 8, "ff" -> 15).foreach { (h, network) =>
        val refusal =
          Left(
            DecodeError.Kind.Domain(VocabError.OutOfRange(VocabError.Kind.Network, BigInt(network)))
          )
        assertEquals(reads(family.rewardAccount, s"581d$h$key28"), refusal, h)
        assertEquals(reads(family.govAction, s"8302a1581d$h${key28}07f6"), refusal, h)
        assertEquals(reads(family.poolParams, stored("f6", h).hex), refusal, h)
      }
    }
  }

  test("the 12.0 layout writes no account of a network above 1, as it reads none") {
    given ProtVer = version(10)
    val amount = BigInt(7)
    def refused[A](codec: Codec[A], a: A): Boolean = codec.write(a).isLeft
    def writes(family: LedgerFileCodecs, network: Int, refusal: Boolean): Unit =
      Vector(node.Credential.Key(hex(key28)), node.Credential.Script(hex(key28))).foreach { c =>
        val account = node.RewardAccount(network, c)
        val name = s"${family.stateLayout}, network $network, $c"
        val info = node.Proposal(
          amount,
          account,
          node.GovAction.Info,
          node.Anchor("https://example.org", hex("06" * 32))
        )
        val pool = family.poolParams
          .decodeBytes(stored("f6"), HaskellState.limits)
          .fold(e => fail(e.render), _.copy(rewardAccount = account))
        assertEquals(refused(family.rewardAccount, account), refusal, name)
        assertEquals(refused(family.proposal, info), refusal, name)
        assertEquals(refused(family.poolParams, pool), refusal, name)
        if !refusal then
          assertEquals(
            family.proposal
              .write(info)
              .toOption
              .map(family.proposal.decodeBytes(_, HaskellState.limits).toOption),
            Some(Option.when(network <= 1)(info)),
            name
          )
      }
    Vector(Node12StateCodecs, NativeNode12StateCodecs).foreach { family =>
      Vector(0, 1).foreach(writes(family, _, refusal = false))
      Vector(2, 8, 15).foreach(writes(family, _, refusal = true))
    }
    // the other layouts' writers keep the bound of the header's low nibble, and their readers
    // refuse what is above 1 (#1967)
    Vector(HaskellStateCodecs, Node11_2StateCodecs, LeiosStateCodecs).foreach { family =>
      Vector(0, 1, 2, 15).foreach(writes(family, _, refusal = false))
      writes(family, 16, refusal = true)
    }
  }

  test("the 12.0 layout writes no voting key or proof it would not read") {
    given ProtVer = version(12)
    val good = LeiosGen.keys(0)
    val badKey = good.copy(key = Bytes(Vector.fill(good.key.size)(1.toByte)))
    val badProof =
      good.copy(proofOfPossession = Bytes(Vector.fill(good.proofOfPossession.size)(1.toByte)))
    Vector(Node12StateCodecs, NativeNode12StateCodecs).foreach { family =>
      assert(family.blsKey.write(good).isRight)
      Vector(badKey, badProof).foreach { k =>
        assert(family.blsKey.write(k).isLeft, k)
        val bytes = family.blsKey.encodeUnchecked(k)
        assert(family.blsKey.decodeBytes(bytes, HaskellState.limits).isLeft, k)
      }
    }
    // the Leios layout checks the size alone
    Vector(badKey, badProof).foreach(k => assert(LeiosStateCodecs.blsKey.write(k).isRight, k))
  }

  test("the future account's network is 0 or 1; a header with bits 1 to 3 set is refused") {
    Vector("e0", "e1", "f0", "f1").foreach(h => assert(readAt(9, stored("f6", h)).isRight, h))
    Vector("e2" -> 2, "e8" -> 8, "fe" -> 14).foreach { (h, network) =>
      assertEquals(
        readAt(9, stored("f6", h)),
        Left(
          DecodeError.Kind.Domain(VocabError.OutOfRange(VocabError.Kind.Network, BigInt(network)))
        ),
        h
      )
    }
  }
