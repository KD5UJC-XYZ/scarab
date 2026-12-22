// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import io.circe.parser
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.state.MirrorState
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.protocol.{Era, NtcVersion, ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.protocol.ChainSync.Point
import xyz.kd5ujc.scarab.storage.haskell.state.ReferenceLayout

/** The reference's `GetGenesisConfig` result goldens at rc-2026w51 (ouroboros-consensus ee9649b0,
  * the same blobs at rc-2026w50's e77b540d), the only files of `CardanoNodeToClientVersion20` and
  * `ShelleyNodeToClientVersion16` that differ from those of versions 19 and 15: each is the compact
  * genesis of `testShelleyGenesis` (cardano-ledger 8261c3ff
  * `eras/shelley/impl/testlib/Test/Cardano/Ledger/Shelley/Examples.hs:301-321`), written by
  * `genesisConfigEnDecoding`
  * (`ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Query.hs:1004-1024`)
  * in fifteen fields at `ShelleyNodeToClientVersion15` (node-to-client 23) and in the ledger's
  * sixteen at `ShelleyNodeToClientVersion16` (24). The Cardano files hold the result inside
  * `[result]`, the hard-fork combinator's answer of the current era, the same in all seven eras.
  */
class GenesisConfigGoldenSuite extends FunSuite:
  private given ReferenceBuild = ReferenceBuild.Leios

  /** `testShelleyGenesis` as a Shelley genesis file writes it: `emptyPParams` with the dummy
    * globals of the ledger's tests.
    */
  private val testShelleyGenesis = parser
    .parse("""{
      "systemStart": "2020-05-14T00:00:00Z",
      "networkMagic": 0,
      "networkId": "Testnet",
      "activeSlotsCoeff": 0.9,
      "securityParam": 10,
      "epochLength": 100,
      "slotsPerKESPeriod": 20,
      "maxKESEvolutions": 10,
      "slotLength": 2,
      "updateQuorum": 5,
      "maxLovelaceSupply": 45000000000000000,
      "protocolParams": {
        "minFeeA": 0,
        "minFeeB": 0,
        "maxBlockBodySize": 0,
        "maxTxSize": 2048,
        "maxBlockHeaderSize": 0,
        "keyDeposit": 0,
        "poolDeposit": 0,
        "eMax": 0,
        "nOpt": 100,
        "a0": 0,
        "rho": 0,
        "tau": 0,
        "decentralisationParam": 0,
        "extraEntropy": {"tag": "NeutralNonce"},
        "protocolVersion": {"major": 2, "minor": 0},
        "minUTxOValue": 0,
        "minPoolCost": 0
      },
      "genDelegs": {},
      "initialFunds": {},
      "staking": {"pools": {}, "stake": {}}
    }""")
    .fold(e => fail(e.message), identity)

  /** The fields both versions share, as the goldens hold them. */
  private val shared =
    "831907e4188700000082090a0a1864140a1a001e8480051b009fdf42f6e48000" +
      "91000000190800000000001864d81e820001d81e820001d81e820001d81e8200018100820200" +
      "0000a0a082a0a0"

  /** `shelley/QueryVersion3/ShelleyNodeToClientVersion15/Result_GenesisConfig`. */
  private val shelley15 = "8f" + shared

  /** `shelley/QueryVersion3/ShelleyNodeToClientVersion16/Result_GenesisConfig`. */
  private val shelley16 = "90" + shared + "80"

  /** `cardano/QueryVersion3/CardanoNodeToClientVersion19/Result_<era>_GenesisConfig`, every era. */
  private val cardano19 = "81" + shelley15

  /** `cardano/QueryVersion3/CardanoNodeToClientVersion20/Result_<era>_GenesisConfig`, every era. */
  private val cardano20 = "81" + shelley16

  /** The answer of the node, under the Leios build with `testShelleyGenesis` as its Shelley
    * genesis, to `GetGenesisConfig` of `era` (`[0, [0, [era, [11]]]]`, read by the query decoder)
    * at `version`, on a state of that era: the hard-fork combinator's `[result]`
    * (`SerialiseNodeToClient.hs:507-517`, ouroboros-consensus ee9649b0).
    */
  private def answered(states: Map[Era, MirrorState], era: Era, version: NtcVersion): Bytes =
    val env = NtcGolden.queryEnv.copy(
      reference = ReferenceLayout.of(ReferenceBuild.Leios),
      shelleyGenesis = testShelleyGenesis
    )
    val query = NtcQuery
      .decode(
        Bytes.fromHex(f"8200820082${era.index}%02x810b").fold(e => fail(e.message), identity),
        StateLayout.Leios,
        version
      )
      .fold(e => fail(e.toString), identity)
    val state = states.getOrElse(era, fail(s"no $era state"))
    QueryAnswers
      .answerOrWhy(env, QueryView(Point.Origin, None, state), Map.empty, query, version)
      .fold(e => fail(s"$era at $version: $e"), identity)

  test(
    "the node's answer in each of the seven eras is that era's CardanoNodeToClientVersion19 golden at 23 and 20's at 24"
  ) {
    val states = W49ConsensusGoldenSuite.statesByEra(this)
    val eras =
      Vector(Era.Shelley, Era.Allegra, Era.Mary, Era.Alonzo, Era.Babbage, Era.Conway, Era.Dijkstra)
    eras.foreach { era =>
      assertEquals(
        answered(states, era, NtcVersion.V23).hex,
        cardano19,
        s"Result_${era}_GenesisConfig, 19"
      )
      assertEquals(
        answered(states, era, NtcVersion.V24).hex,
        cardano20,
        s"Result_${era}_GenesisConfig, 20"
      )
    }
  }

  private def encoded(version: NtcVersion): String =
    GenesisConfig.encode(testShelleyGenesis, version).fold(e => fail(e.message), _.hex)

  test("version 23 writes the fifteen fields of ShelleyNodeToClientVersion15's golden") {
    assertEquals(encoded(NtcVersion.V23), shelley15)
  }

  test("version 24 writes the sixteen fields of ShelleyNodeToClientVersion16's golden") {
    assertEquals(encoded(NtcVersion.V24), shelley16)
  }

  test("the sixteen-field form is the ledger's toCBOR of the compact genesis") {
    assertEquals(
      GenesisConfig.compact(testShelleyGenesis).fold(e => fail(e.message), _.hex),
      shelley16
    )
  }
