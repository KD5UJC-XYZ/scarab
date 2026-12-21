// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import io.circe.parser
import munit.FunSuite
import xyz.kd5ujc.scarab.protocol.{NtcVersion, ReferenceBuild}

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

  private def encoded(version: NtcVersion): String =
    GenesisConfig.encode(testShelleyGenesis, version).fold(e => fail(e.message), _.hex)

  test("version 23 writes the fifteen fields of ShelleyNodeToClientVersion15's golden") {
    assertEquals(encoded(NtcVersion.V23), shelley15)
    assertEquals("81" + encoded(NtcVersion.V23), cardano19)
  }

  test("version 24 writes the sixteen fields of ShelleyNodeToClientVersion16's golden") {
    assertEquals(encoded(NtcVersion.V24), shelley16)
    assertEquals("81" + encoded(NtcVersion.V24), cardano20)
  }

  test("the sixteen-field form is the ledger's toCBOR of the compact genesis") {
    assertEquals(
      GenesisConfig.compact(testShelleyGenesis).fold(e => fail(e.message), _.hex),
      shelley16
    )
  }
