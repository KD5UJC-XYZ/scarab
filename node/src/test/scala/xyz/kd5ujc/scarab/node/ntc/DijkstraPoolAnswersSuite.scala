// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.state.{
  BlsKey,
  BlsKeyState,
  Coin,
  CompactCoin,
  Credential,
  EpochNo,
  IndividualPoolStake,
  KeyHash,
  NonZero,
  PoolBlsKey,
  PoolDistr,
  Sorted,
  StakePool,
  StakePoolState,
  Staking,
  VRFVerKeyHash,
  VocabError
}
import xyz.kd5ujc.scarab.storage.haskell.state.{LeiosStateCodecs, Versions}
import xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra

/** The forms Dijkstra's pool answers take under the Leios build at version 12, the version the
  * reference writes them at there (`LC.toEraCBOR @era`, `Shelley/Ledger/Query.hs:931-950`,
  * ouroboros-consensus e22007791db8).
  *
  * `GetPoolDistr2` is `QueryResultPoolDistr`, whose entries are four items from version 12 with the
  * voting key a `StrictMaybe` (`EncCBOR QueryResultIndividualPoolStake`,
  * `Api/State/Query.hs:919-943`, cardano-ledger cf400247): checked against the ledger's own
  * Dijkstra golden of it, `libs/cardano-ledger-api/golden/dijkstra/cbor/
  * querySetSnapshotStakePoolDistr.cbor` (cardano-ledger cf400247: the key alone, uncompressed),
  * built here from the fields its JSON twin lists. `GetStakeDistribution2` is `PoolDistr`, whose
  * entries have the key as a fourth item only where there is one (`EncCBOR IndividualPoolStake`,
  * `State/PoolDistr.hs:86-98`): the same distributions, each keyless entry without the golden's
  * `80`. A registered pool's parameters read back from its state carry no voting key (`sppBlsKey =
  * SNothing`, `State/StakePool.hs:363`, cardano-ledger cf400247): the node's nine items.
  */
class DijkstraPoolAnswersSuite extends FunSuite:
  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)
  private def ok[A](a: Either[VocabError, A]): A = a.fold(e => fail(e.toString), identity)

  private val a = "a646474b8f5431261506b6c273d307c7569a4eb6c96b42dd4a29520a"
  private val e = "e0a714319812c3f773ba04ec5d6b3ffcd5aad85006805b047b082541"
  private val vrfHex = "c5e21ab1c9f6022d81c3b25e3436cb7f1df77f9652ae3e1310c28e621dd87b4c"
  // the Dijkstra golden's `exampleBlsKey` (cardano-ledger cf400247 `eras/dijkstra/impl/golden/
  // tx.cbor`), uncompressed
  private val publicKey =
    "057565542eaa01ef2b910bf0eaba4d98a1e5b8b79cc425db08f8780732d0ea9bc85fc6175f272b2344bb27bc572e" +
      "bf14022e52689dcedfccf44a00e5bd1aa59db44517217d6b0f21b372169ee761938c28914ddcb9663de54db288e7" +
      "60a8e14f0f465dc9f94edd3ea43442840e4ef6aeb51d1f77e8e5c5a0fadfb46f186f4644899c7cbefd6ead2b138b" +
      "030b2914b748051cbab5d38fceb8bea84973ac08d1db5436f177dbcb11d9b7bbb39b6dc32047472f573c64be1d28" +
      "fd848716c2844f88"
  private val proof =
    "1408288be1abfd4c34ce9d275b4cc1520aa600158faa4791a74ff474a79223b359193aec1bb3fb2a1aadb3b05484" +
      "2aac178d6bea5566506ae281c270b7a512a9d15c4681c7e21510f06c75007e7d63fefb1f2e27debd63c27795a4cc" +
      "45727b02"
  private val key = BlsKey(hex(publicKey), hex(proof))
  private val vrf = ok(VRFVerKeyHash.fromBytes(hex(vrfHex)))

  private def pool(id: String): KeyHash[StakePool] = ok(KeyHash.fromBytes[StakePool](hex(id)))

  private def distribution(
      total: BigInt,
      pools: (String, IndividualPoolStake)*
  ): PoolDistr =
    PoolDistr(
      Sorted.map(pools.map((id, s) => pool(id) -> s)),
      ok(NonZero.from(Coin(total)))
    )

  /** The three distributions of the golden, in its order: none, one keyless pool, and a keyed pool
    * beside a keyless one.
    */
  private val distributions = Vector(
    distribution(1),
    distribution(1, e -> IndividualPoolStake(Rational(1, 1), CompactCoin.fromUnsigned(1), vrf)),
    distribution(
      6000000000L,
      a -> IndividualPoolStake(
        Rational(3, 8),
        CompactCoin.fromUnsigned(5000000000L),
        vrf,
        Some(key.key)
      ),
      e -> IndividualPoolStake(Rational(1, 4), CompactCoin.fromUnsigned(1000000000L), vrf)
    )
  )

  // `StrictMaybe (LeiosVerificationKey ProvenPossession)`: the key alone (cardano-ledger cf400247
  // `State/PoolDistr.hs:73, 86-98`)
  private val keyItem = "8158c0" + publicKey

  /** `querySetSnapshotStakePoolDistr.cbor` (cardano-ledger cf400247), the three answers in a list.
    */
  private val golden =
    "83" +
      "82a001" +
      "82a1581c" + e + "84d81e820101015820" + vrfHex + "80" + "01" +
      "82a2" +
      "581c" + a + "84d81e8203081b000000012a05f2005820" + vrfHex + keyItem +
      "581c" + e + "84d81e8201041a3b9aca005820" + vrfHex + "80" +
      "1b0000000165a0bc00"

  private def listOf(items: Vector[Bytes]): Bytes =
    CborOut.build { w =>
      w.array(items.size)
      items.foreach(w.raw)
    }

  private def written(codec: xyz.kd5ujc.scarab.models.runtime.Codec[PoolDistr]): Bytes =
    listOf(distributions.map(d => codec.write(d).fold(e => fail(e.toString), identity)))

  test("GetPoolDistr2 in Dijkstra: the ledger's golden QueryResultPoolDistr, byte for byte") {
    assertEquals(written(QueryAnswers.leiosSetDistribution).hex, golden)
  }

  test(
    "GetStakeDistribution2 in Dijkstra: PoolDistr, the key a fourth item only where there is one"
  ) {
    val expected =
      "83" +
        "82a001" +
        "82a1581c" + e + "83d81e820101015820" + vrfHex + "01" +
        "82a2" +
        "581c" + a + "84d81e8203081b000000012a05f2005820" + vrfHex + keyItem +
        "581c" + e + "83d81e8201041a3b9aca005820" + vrfHex +
        "1b0000000165a0bc00"
    assertEquals(
      written(QueryAnswers.leiosPoolDistr(using Versions.eraLow(ShelleyBasedEra.SDijkstra))).hex,
      expected
    )
  }

  private val owner = "0d6a577e9441ad8ed9663931906e4d43ece8f82c712b1d0235affb06"

  private def state(blsKey: PoolBlsKey, metadata: Option[Bytes]): StakePoolState =
    StakePoolState(
      vrf,
      blsKey,
      Coin(1),
      Coin(5),
      Rational(1, 10),
      Credential.KeyHashObj(ok(KeyHash.fromBytes[Staking](hex(owner)))),
      Sorted.set(Vector(ok(KeyHash.fromBytes[Staking](hex(owner))))),
      hex("80"),
      metadata,
      CompactCoin.fromUnsigned(500000000L),
      Sorted.emptySet
    )

  private def params(blsKey: PoolBlsKey, metadata: Option[Bytes] = None): Bytes =
    val v12 = Versions.eraLow(ShelleyBasedEra.SDijkstra)
    CertStateAnswers
      .withKey(0, hex(a), state(blsKey, metadata))
      .flatMap(p =>
        LeiosStateCodecs.stakePoolParams(using v12).write(p).left.map(_ => Unanswered.Unwritable)
      )
      .fold(e => fail(e.toString), identity)

  /** The nine items of the pool's parameters after the operator and the VRF key hash. */
  private val rest =
    "0105d81e82010a581de0" + owner + "d9010281581c" + owner + "80f6"

  test(
    "a pool's parameters read back from its state carry no voting key, the node's nine items"
  ) {
    // `sppBlsKey = SNothing` (`State/StakePool.hs:363`, cardano-ledger cf400247): the state keeps
    // no proof of possession to give back
    val registered = PoolBlsKey.Leios(Some(BlsKeyState(key.key, EpochNo.fromUnsigned(3))))
    assertEquals(params(registered).hex, "89581c" + a + "5820" + vrfHex + rest)
  }

  test("without a voting key they are the node's nine items") {
    assertEquals(params(PoolBlsKey.Leios(None)).hex, "89581c" + a + "5820" + vrfHex + rest)
  }

  /** `PoolMetadata` (`State/StakePool.hs:714-725`, cardano-ledger 2db03976): `[url, hash]`. */
  private val url = "6e" + "636f6e73656e7375732e706f6f6c"
  private val metadataHash = "427b7d"

  test("a registered pool's metadata is written back as its state holds it, after the relays") {
    val metadata = "82" + url + metadataHash
    assertEquals(
      params(PoolBlsKey.Leios(None), Some(hex(metadata))).hex,
      "89581c" + a + "5820" + vrfHex + rest.dropRight(2) + metadata
    )
  }

  test(
    "a metadata URL of chunked text is answered in the Leios build, and refused in 12.0"
  ) {
    // `decodeUrl` reads a URL's text in either form from version 12 in the Leios build
    // (`PoolMetadata.read`), so the pool's parameters are written rather than refused; which bytes
    // its URL is then written with is the state's, an open difference (the reference writes the
    // decoded URL as definite text)
    val chunked = "82" + "7f" + url + "ff" + metadataHash
    def answered(key: PoolBlsKey, metadata: String) =
      CertStateAnswers.withKey(0, hex(a), state(key, Some(hex(metadata))))
    assert(answered(PoolBlsKey.Leios(None), chunked).isRight)
    // 12.0 reads a URL as definite text at every version (cardano-ledger 89d02d31
    // `Decoding/Decoder.hs:1383-1384`)
    answered(PoolBlsKey.Node12(None), chunked) match
      case Left(Unanswered.UnreadablePoolMetadata(_)) => ()
      case other                                      => fail(s"not refused: $other")
    assert(answered(PoolBlsKey.Node12(None), "82" + url + metadataHash).isRight)
  }
