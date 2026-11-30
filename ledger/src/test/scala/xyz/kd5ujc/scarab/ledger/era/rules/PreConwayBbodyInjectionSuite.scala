// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.data.{NonEmptyList, NonEmptySet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.{IsPhase2Valid, Mismatch}
import xyz.kd5ujc.scarab.ledger.state.{
  Alonzo,
  Babbage,
  Coin,
  Credential,
  DeltaCoin,
  Hash32,
  KeyHash,
  StakePool,
  Staking
}
import xyz.kd5ujc.scarab.plutus.ExUnits
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The injections into Alonzo's and Babbage's BBODY (`InjectRuleFailure "BBODY"`,
  * `Alonzo/Rules/Bbody.hs:78-120`, `Babbage/Rules/Bbody.hs:24-72`, cardano-ledger f649f975), each
  * instance summoned and compared with the reference's composition: BBODY's own and Shelley's BBODY
  * failure (`ShelleyInAlonzoBbodyPredFailure`), and every failure type of LEDGERS and below as
  * `ShelleyInAlonzoBbodyPredFailure . LedgersFailure . injectFailure`, the embedding of LEDGERS in
  * BBODY (`Embed ledgers (BBODY era)`, `:245-255`) of LEDGERS's injection; Shelley's UTXO failures
  * by each build's injection; and no instance for Shelley's `AccountAlreadyRegistered`, which the
  * reference lists in neither era's BBODY, not even with a later build's injection into LEDGER in
  * scope. The embedding's events are Alonzo's.
  */
class PreConwayBbodyInjectionSuite extends munit.FunSuite:
  private def right[A](what: String)(e: Either[?, A]): A = e.fold(x => fail(s"$what: $x"), identity)
  private val poolId: KeyHash[StakePool] =
    right("pool")(KeyHash.fromBytes[StakePool](Bytes(Vector.fill(28)(3.toByte))))
  private val credential: Credential[Staking] =
    Credential.KeyHashObj(
      right("key")(KeyHash.fromBytes[Staking](Bytes(Vector.fill(28)(7.toByte))))
    )
  private val hash = right("hash")(Hash32.fromBytes(Bytes(Vector.fill(32)(1.toByte))))

  /** `f` through BBODY's injection, and through LEDGERS's then the embedding in BBODY. */
  private def alonzoBelow[F](f: F)(using
      bbody: InjectBbodyFailure[F, Alonzo],
      ledgers: InjectLedgersFailure[F, Alonzo]
  ): (BbodyPredFailure[Alonzo], BbodyPredFailure[Alonzo]) =
    bbody.injectFailure(f) -> EmbedLedgersInBbody.alonzo.wrapFailed(ledgers.injectFailure(f))

  private def babbageBelow[F](f: F)(using
      bbody: InjectBbodyFailure[F, Babbage],
      ledgers: InjectLedgersFailure[F, Babbage]
  ): (BbodyPredFailure[Babbage], BbodyPredFailure[Babbage]) =
    bbody.injectFailure(f) -> EmbedLedgersInBbody.babbage.wrapFailed(ledgers.injectFailure(f))

  test("Alonzo: each injection into BBODY is the reference's composition") {
    val shelleyW =
      ShelleyUtxowPredFailure.InvalidWitnessesUTXOW[Alonzo](NonEmptyList.one(Bytes.empty))
    val shelleyL = ShelleyLedgerPredFailure.ShelleyWithdrawalsMissingAccounts[Alonzo](Map.empty)
    val deleg = ShelleyDelegPredFailure.WrongCertificateTypeDELEG[Alonzo]()
    val delpl = ShelleyDelplPredFailure.DelegFailure[Alonzo](deleg)
    val below = Vector(
      alonzoBelow(ShelleyLedgersPredFailure.LedgerFailure[Alonzo](shelleyL)),
      alonzoBelow(shelleyL),
      alonzoBelow(AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure[Alonzo](shelleyW)),
      alonzoBelow(shelleyW),
      alonzoBelow(AlonzoUtxoPredFailure.InputSetEmptyUTxO[Alonzo]()),
      alonzoBelow(
        AlonzoUtxosPredFailure.ValidationTagMismatch[Alonzo](
          IsPhase2Valid.Phase2Invalid,
          TagMismatchDescription.PassedUnexpectedly
        )
      ),
      alonzoBelow(
        ShelleyPpupPredFailure.NonGenesisUpdatePPUP[Alonzo](Mismatch(Set.empty, Set.empty))
      ),
      alonzoBelow(AllegraUtxoPredFailure.InputSetEmptyUTxO[Alonzo]()),
      alonzoBelow(ShelleyDelegsPredFailure.DelplFailure[Alonzo](delpl)),
      alonzoBelow(delpl),
      alonzoBelow(ShelleyPoolPredFailure.StakePoolNotRegisteredOnKeyPOOL[Alonzo](poolId)),
      alonzoBelow(deleg)
    )
    // the reference's thirteen instances below BBODY's own: these twelve and Shelley's UTXO's
    assertEquals(below.size, 12)
    below.foreach((injected, composed) => assertEquals(injected, composed))
    ReferenceBuild.values.foreach { build =>
      given InjectLedgersFailure[ShelleyUtxoPredFailure[Alonzo], Alonzo] =
        InjectLedgersFailure.alonzoShelleyUtxo(AlonzoUtxo.injectShelleyFailure(build))
      val (injected, composed) = alonzoBelow(ShelleyUtxoPredFailure.InputSetEmptyUTxO[Alonzo]())
      assertEquals(injected, composed, build.name)
    }
    val own = AlonzoBbodyPredFailure.TooManyExUnits[Alonzo](Mismatch(ExUnits(2, 2), ExUnits(1, 1)))
    assertEquals(
      summon[InjectBbodyFailure[AlonzoBbodyPredFailure[Alonzo], Alonzo]].injectFailure(own),
      own
    )
    val shelley = ShelleyBbodyPredFailure.InvalidBodyHashBBODY[Alonzo](Mismatch(hash, hash))
    assertEquals(
      summon[InjectBbodyFailure[ShelleyBbodyPredFailure[Alonzo], Alonzo]].injectFailure(shelley),
      AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure(shelley)
    )
    assertEquals(
      EmbedLedgersInBbody.alonzo.wrapEvent(
        ShelleyLedgersEvent.LedgerEvent[Alonzo](
          ShelleyLedgerEvent.UtxowEvent(
            AlonzoUtxowEvent.WrappedShelleyEraEvent(
              ShelleyUtxowEvent.UtxoEvent(AlonzoUtxoEvent.TotalDeposits(Bytes.empty, Coin.zero))
            )
          )
        )
      ),
      AlonzoBbodyEvent.ShelleyInAlonzoEvent[Alonzo](
        ShelleyBbodyEvent.LedgersEvent(
          ShelleyLedgersEvent.LedgerEvent(
            ShelleyLedgerEvent.UtxowEvent(
              AlonzoUtxowEvent.WrappedShelleyEraEvent(
                ShelleyUtxowEvent.UtxoEvent(AlonzoUtxoEvent.TotalDeposits(Bytes.empty, Coin.zero))
              )
            )
          )
        )
      )
    )
  }

  test("Alonzo: no injection of AccountAlreadyRegistered into BBODY, under any build") {
    assert(
      !scala.compiletime.testing.typeChecks(
        "summon[InjectBbodyFailure[AccountAlreadyRegistered[Alonzo], Alonzo]]"
      )
    )
    Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach { build =>
      given InjectLedgerFailure[AccountAlreadyRegistered[Alonzo], Alonzo] = InjectLedgerFailure
        .alonzoAccountAlreadyRegistered(build)
        .getOrElse(fail(s"no injection under ${build.name}"))
      // the caller's injection into LEDGER, under the build, which BBODY does not lift
      val _ = summon[InjectLedgerFailure[AccountAlreadyRegistered[Alonzo], Alonzo]]
        .injectFailure(AccountAlreadyRegistered[Alonzo](credential))
      assert(
        !scala.compiletime.testing.typeChecks(
          "summon[InjectBbodyFailure[AccountAlreadyRegistered[Alonzo], Alonzo]]"
        ),
        build.name
      )
    }
  }

  test("Babbage: each injection into BBODY is the reference's composition") {
    val shelleyW =
      ShelleyUtxowPredFailure.InvalidWitnessesUTXOW[Babbage](NonEmptyList.one(Bytes.empty))
    val shelleyL = ShelleyLedgerPredFailure.ShelleyWithdrawalsMissingAccounts[Babbage](Map.empty)
    val deleg = ShelleyDelegPredFailure.WrongCertificateTypeDELEG[Babbage]()
    val delpl = ShelleyDelplPredFailure.DelegFailure[Babbage](deleg)
    val below = Vector(
      babbageBelow(ShelleyLedgersPredFailure.LedgerFailure[Babbage](shelleyL)),
      babbageBelow(shelleyL),
      babbageBelow(
        BabbageUtxowPredFailure.MalformedScriptWitnesses[Babbage](NonEmptySet.one(Bytes.empty))
      ),
      babbageBelow(AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure[Babbage](shelleyW)),
      babbageBelow(shelleyW),
      babbageBelow(
        BabbageUtxoPredFailure.IncorrectTotalCollateralField[Babbage](DeltaCoin(1), Coin.zero)
      ),
      babbageBelow(AlonzoUtxoPredFailure.InputSetEmptyUTxO[Babbage]()),
      babbageBelow(
        AlonzoUtxosPredFailure.ValidationTagMismatch[Babbage](
          IsPhase2Valid.Phase2Invalid,
          TagMismatchDescription.PassedUnexpectedly
        )
      ),
      babbageBelow(
        ShelleyPpupPredFailure.NonGenesisUpdatePPUP[Babbage](Mismatch(Set.empty, Set.empty))
      ),
      babbageBelow(AllegraUtxoPredFailure.InputSetEmptyUTxO[Babbage]()),
      babbageBelow(ShelleyDelegsPredFailure.DelplFailure[Babbage](delpl)),
      babbageBelow(delpl),
      babbageBelow(ShelleyPoolPredFailure.StakePoolNotRegisteredOnKeyPOOL[Babbage](poolId)),
      babbageBelow(deleg)
    )
    // the reference's fifteen instances below BBODY's own: these fourteen and Shelley's UTXO's
    assertEquals(below.size, 14)
    below.foreach((injected, composed) => assertEquals(injected, composed))
    ReferenceBuild.values.foreach { build =>
      given InjectLedgersFailure[ShelleyUtxoPredFailure[Babbage], Babbage] =
        InjectLedgersFailure.babbageShelleyUtxo(BabbageUtxo.injectShelleyFailure(build))
      val (injected, composed) = babbageBelow(ShelleyUtxoPredFailure.InputSetEmptyUTxO[Babbage]())
      assertEquals(injected, composed, build.name)
    }
    val own =
      AlonzoBbodyPredFailure.TooManyExUnits[Babbage](Mismatch(ExUnits(2, 2), ExUnits(1, 1)))
    assertEquals(
      summon[InjectBbodyFailure[AlonzoBbodyPredFailure[Babbage], Babbage]].injectFailure(own),
      own
    )
    val shelley = ShelleyBbodyPredFailure.WrongBlockBodySizeBBODY[Babbage](Mismatch(1L, 2L))
    assertEquals(
      summon[InjectBbodyFailure[ShelleyBbodyPredFailure[Babbage], Babbage]].injectFailure(shelley),
      AlonzoBbodyPredFailure.ShelleyInAlonzoBbodyPredFailure(shelley)
    )
  }

  test("Babbage: no injection of AccountAlreadyRegistered into BBODY, under any build") {
    assert(
      !scala.compiletime.testing.typeChecks(
        "summon[InjectBbodyFailure[AccountAlreadyRegistered[Babbage], Babbage]]"
      )
    )
    Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach { build =>
      given InjectLedgerFailure[AccountAlreadyRegistered[Babbage], Babbage] = InjectLedgerFailure
        .babbageAccountAlreadyRegistered(build)
        .getOrElse(fail(s"no injection under ${build.name}"))
      // the caller's injection into LEDGER, under the build, which BBODY does not lift
      val _ = summon[InjectLedgerFailure[AccountAlreadyRegistered[Babbage], Babbage]]
        .injectFailure(AccountAlreadyRegistered[Babbage](credential))
      assert(
        !scala.compiletime.testing.typeChecks(
          "summon[InjectBbodyFailure[AccountAlreadyRegistered[Babbage], Babbage]]"
        ),
        build.name
      )
    }
  }
