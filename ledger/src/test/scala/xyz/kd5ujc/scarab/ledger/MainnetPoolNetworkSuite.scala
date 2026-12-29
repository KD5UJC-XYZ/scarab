// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.{
  EraCertsRun,
  EraPParams,
  Mismatch as EraMismatch,
  PoolCert as EraPoolCert,
  ShelleyGovStateRecord
}
import xyz.kd5ujc.scarab.ledger.era.rules.{
  InjectPool,
  PoolEnv,
  PoolPredFailure,
  ShelleyPoolPredFailure
}
import xyz.kd5ujc.scarab.ledger.rules.NativeRules
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  EpochNo,
  EraTag,
  KeyHash,
  LedgerState,
  Mary,
  Network,
  Shelley,
  ShelleyBasedEra,
  StakePoolParams
}

import TestLedger.*

/** The mainnet block at slot 4,495,760 (epoch 208, Shelley, protocol version 2, header hash
  * `fb4e87a00f0eea0d...`) holds transaction 49be5965c31a60c3, a pool registration whose reward
  * account is not on mainnet. The second mainnet sync from genesis stopped there with
  * `WrongNetworkPOOL`. The reference checks the network of the reward account only from protocol
  * version 5: `hardforkAlonzoValidatePoolAccountAddressNetID pv = pvMajor pv > natVersion @4`
  * (`Cardano.Ledger.Shelley.Era`), applied in `Cardano.Ledger.Shelley.Rules.Pool`
  * (`poolTransition`). The fixture is the block as the relay sent it
  * (`fixtures/mainnet/README.md`).
  */
class MainnetPoolNetworkSuite extends FunSuite:
  private val EpochSlots: BigInt = BigInt(21600)
  private val Mainnet = 1

  private val block: Block.Shelley =
    val hex = Files.readString(Path.of("fixtures/mainnet/shelley-pool-network-block.hex")).trim
    Block.decode(Bytes.fromHex(hex).fold(e => fail(e.toString), identity), EpochSlots) match
      case Right(b: Block.Shelley) => b
      case other                   => fail(s"unexpected $other")

  private val tx: era.shelley.ShelleyTx =
    block.transactions
      .map(
        era.shelley.ShelleyTx
          .decode(_, xyz.kd5ujc.scarab.protocol.StateLayout.Node11_1)
          .fold(e => fail(e.toString), identity)
      )
      .find(_.body.id.hex.startsWith("49be5965c31a60c3"))
      .getOrElse(fail("transaction 49be5965c31a60c3 is not in the block"))

  private val registrations: Vector[StakePoolParams] =
    tx.body.certs.flatMap(era.EraTxCert.shelley.getRegPoolTxCert(_))

  /** POOL of the era of protocol version `pv` (Shelley's, which every era before Conway runs) on
    * the registrations of the transaction, on mainnet, with the parameters of that version in
    * force, each at the root and on the pool state of the empty ledger of that version: its
    * failures, or none.
    */
  private def register[E <: EraTag](pv: Int)(using
      ShelleyBasedEra[E],
      ShelleyGovStateRecord[E],
      EraPParams[E],
      InjectPool[E]
  ): Vector[PoolPredFailure[E]] =
    val ctx = env.copy(network = Mainnet)
    val ls = NativeRules.stateIn[E](pv, Vector.empty).es.ls
    val pools = LedgerState.pState[E].get(ls)
    val pp = summon[ShelleyGovStateRecord[E]]
      .pparams(TestLedger.params(pv))
      .fold(e => fail(s"pv $pv parameters: $e"), identity)
    val penv = PoolEnv[E](EpochNo.fromBigInt(ctx.epoch).fold(e => fail(s"$e"), identity), pp)
    registrations.flatMap { params =>
      EraCertsRun.poolIn[E](
        NativeRules.globalsOf(ctx),
        penv,
        pools,
        EraPoolCert.RegPool(params)
      ) match
        case Right(Right(_))       => Vector.empty
        case Right(Left(failures)) => failures.toChain.toVector
        case Left(defect)          => fail(s"pv $pv defect: $defect")
    }

  /** The failures of each protocol version from 2 to 8 in its era. */
  private def registerAt(pv: Int): Vector[Any] = pv match
    case 2     => register[Shelley](pv)
    case 3     => register[Allegra](pv)
    case 4     => register[Mary](pv)
    case 5 | 6 => register[Alonzo](pv)
    case 7 | 8 => register[Babbage](pv)
    case other => fail(s"no era before Conway at $other")

  /** The failure the reference gives the registration: the account's network, the testnet, where
    * mainnet is expected, and the pool's key hash.
    */
  private def wrongNetwork[E <: EraTag]: ShelleyPoolPredFailure[E] =
    ShelleyPoolPredFailure.WrongNetworkPOOL[E](
      EraMismatch(Network.Testnet, Network.Mainnet),
      registrations.head.id
    )

  test(
    "the fixture is the block at slot 4,495,760 with a pool whose reward account is not mainnet"
  ) {
    assertEquals(block.header.slot, BigInt(4495760))
    assert(block.header.hash.hex.startsWith("fb4e87a00f0eea0d"), block.header.hash.hex)
    assertEquals(registrations.map(_.accountAddress.networkId), Vector(Network.Testnet))
    assert(registrations.head.id.bytes.hex.startsWith("ff5181ba"))
  }

  test("protocol versions 2 to 4 accept the registration: the network is not checked") {
    (2 to 4).foreach(pv => assertEquals(registerAt(pv), Vector.empty, s"pv $pv"))
  }

  test("protocol version 5 and later reject it with WrongNetworkPOOL") {
    assertEquals(register[Alonzo](5), Vector(wrongNetwork[Alonzo]), "pv 5")
    assertEquals(register[Alonzo](6), Vector(wrongNetwork[Alonzo]), "pv 6")
    assertEquals(register[Babbage](7), Vector(wrongNetwork[Babbage]), "pv 7")
    assertEquals(register[Babbage](8), Vector(wrongNetwork[Babbage]), "pv 8")
  }
