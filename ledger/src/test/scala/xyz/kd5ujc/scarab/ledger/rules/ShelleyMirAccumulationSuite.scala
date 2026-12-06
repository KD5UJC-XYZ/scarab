// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.data.NonEmptyChain
import java.time.Instant
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.{EpochGeometry, LedgerGlobals, TestGeometry, TestLedger}
import xyz.kd5ujc.scarab.ledger.era.{EraDelegsRun, MIRCert, MIRPot, MIRTarget}
import xyz.kd5ujc.scarab.ledger.era.EraDelegsRun.DelegsEra
import xyz.kd5ujc.scarab.ledger.era.rules.{
  DelegsEnv,
  ShelleyDelegPredFailure,
  ShelleyDelegsPredFailure,
  ShelleyDelplPredFailure
}
import xyz.kd5ujc.scarab.ledger.state.{
  Alonzo,
  Babbage,
  ChainAccountState,
  Coin,
  Credential,
  DeltaCoin,
  EpochNo,
  EraTag,
  KeyHash,
  Network,
  ShelleyBasedEra,
  SlotNo,
  Sorted,
  Staking,
  TxIx
}

/** Source-derived controls for `Deleg.hs:351-361,406-428` at ledger f649f975: a recorded
  * negative-update failure does not discard the signed intermediate MIR map. Later certificates
  * must observe it even though the complete transaction will be refused. Shelley's DELEGS of the
  * era of each protocol version (Alonzo's at 5, Babbage's at 8, from which a MIR may add to an
  * account's earlier entry) runs both certificates in one judgment, at slot 1 of an epoch of 100
  * slots, before the MIR cut-off (a stability window of 3k/f = 60).
  */
class ShelleyMirAccumulationSuite extends FunSuite:
  private val credential: Credential[Staking] =
    Credential.KeyHashObj(
      KeyHash.fromBytes[Staking](Bytes(Vector.fill(28)(7.toByte))).fold(e => fail(s"$e"), identity)
    )
  private val globals = Globals(
    LedgerGlobals(
      BigInt(1000),
      100,
      Rational(1, 20),
      network = Network.Testnet,
      systemStart = xyz.kd5ujc.scarab.ledger.SystemStart(java.time.Instant.EPOCH),
      alonzo = xyz.kd5ujc.scarab.ledger.TestLedger.alonzoUpgrade,
      kes = xyz.kd5ujc.scarab.ledger.KesParameters.Mainnet
    ),
    EpochGeometry(
      Instant.EPOCH,
      1000,
      TestGeometry.slots(100),
      TestGeometry.k(1),
      TestGeometry.f("0.05")
    )
  )

  /** DELEGS of era `E` at `protocol` on two MIR certificates of `pot` to the credential: `-1`, then
    * `1`.
    */
  private def offset[E <: EraTag](protocol: Int, pot: MIRPot)(using
      d: DelegsEra[E],
      sbe: ShelleyBasedEra[E]
  ) =
    val env = DelegsEnv[E](
      SlotNo.fromUnsigned(1L),
      EpochNo.fromUnsigned(0L),
      TxIx.minBound,
      d.pparams(TestLedger.params(protocol)),
      d.tx(),
      ChainAccountState(Coin(0), Coin(0))
    )
    val certs = Vector(BigInt(-1), BigInt(1)).map(amount =>
      d.t.mkMirTxCert(
        MIRCert(
          pot,
          MIRTarget.StakeAddressesMIR(Sorted.map(Vector(credential -> DeltaCoin(amount))))
        )
      )
    )
    EraDelegsRun.era[E](
      globals,
      env,
      xyz.kd5ujc.scarab.ledger.state.Empty.certState[E],
      certs,
      RuleT.Policy.Accumulate
    )

  private val negativeAlonzo: ShelleyDelegsPredFailure[Alonzo] =
    ShelleyDelegsPredFailure.DelplFailure[Alonzo](
      ShelleyDelplPredFailure.DelegFailure[Alonzo](
        ShelleyDelegPredFailure.MIRProducesNegativeUpdate[Alonzo]()
      )
    )

  private val negativeBabbage: ShelleyDelegsPredFailure[Babbage] =
    ShelleyDelegsPredFailure.DelplFailure[Babbage](
      ShelleyDelplPredFailure.DelegFailure[Babbage](
        ShelleyDelegPredFailure.MIRProducesNegativeUpdate[Babbage]()
      )
    )

  for pot <- Vector(MIRPot.ReservesMIR, MIRPot.TreasuryMIR) do
    test(s"protocol 5 (Alonzo) $pot: a later MIR offsets the negative intermediate entry") {
      offset[Alonzo](5, pot) match
        case Right(Left(failures)) => assertEquals(failures, NonEmptyChain.one(negativeAlonzo))
        case other                 => fail(s"not refused for the negative entry alone: $other")
    }
    test(s"protocol 8 (Babbage) $pot: a later MIR offsets the negative intermediate entry") {
      offset[Babbage](8, pot) match
        case Right(Left(failures)) => assertEquals(failures, NonEmptyChain.one(negativeBabbage))
        case other                 => fail(s"not refused for the negative entry alone: $other")
    }
