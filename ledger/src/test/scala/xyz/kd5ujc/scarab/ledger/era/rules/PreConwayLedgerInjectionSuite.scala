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
  EpochNo,
  KeyHash,
  StakePool,
  Staking
}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The injections of Alonzo's and Babbage's LEDGER (`InjectRuleFailure "LEDGER"`,
  * `Alonzo/Rules/Ledger.hs:51-84`, `Babbage/Rules/Ledger.hs:40-79`, cardano-ledger f649f975) and
  * LEDGERS (`InjectRuleFailure "LEDGERS"`, `Alonzo/Rules/Ledgers.hs:48-84`,
  * `Babbage/Rules/Ledgers.hs:46-88`), each instance summoned and compared with the failure the
  * embeddings of UTXOW and DELEGS in LEDGER (`EmbedInShelleyLedger`) and of LEDGER in LEDGERS
  * (`EmbedLedgerInLedgers`) make of it; Shelley's UTXO failures by each build's injection;
  * Shelley's `AccountAlreadyRegistered` into LEDGER under the builds whose ledger injects it
  * (29a7d656 and 9df9f98c), into LEDGERS under none; and the embeddings' events.
  */
class PreConwayLedgerInjectionSuite extends munit.FunSuite:
  private def right[A](what: String)(e: Either[?, A]): A = e.fold(x => fail(s"$what: $x"), identity)
  private val poolId: KeyHash[StakePool] =
    right("pool")(KeyHash.fromBytes[StakePool](Bytes(Vector.fill(28)(3.toByte))))
  private val credential: Credential[Staking] =
    Credential.KeyHashObj(
      right("key")(KeyHash.fromBytes[Staking](Bytes(Vector.fill(28)(7.toByte))))
    )

  private object AlonzoCases:
    val shelleyW =
      ShelleyUtxowPredFailure.InvalidWitnessesUTXOW[Alonzo](NonEmptyList.one(Bytes.empty))
    val alonzoW = AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure[Alonzo](shelleyW)
    val alonzoU = AlonzoUtxoPredFailure.InputSetEmptyUTxO[Alonzo]()
    val allegraU = AllegraUtxoPredFailure.InputSetEmptyUTxO[Alonzo]()
    val alonzoS = AlonzoUtxosPredFailure.ValidationTagMismatch[Alonzo](
      IsPhase2Valid.Phase2Invalid,
      TagMismatchDescription.PassedUnexpectedly
    )
    val ppup = ShelleyPpupPredFailure.NonGenesisUpdatePPUP[Alonzo](Mismatch(Set.empty, Set.empty))
    val shelleyU = ShelleyUtxoPredFailure.InputSetEmptyUTxO[Alonzo]()
    val deleg = ShelleyDelegPredFailure.WrongCertificateTypeDELEG[Alonzo]()
    val pool = ShelleyPoolPredFailure.StakePoolNotRegisteredOnKeyPOOL[Alonzo](poolId)
    val delpl = ShelleyDelplPredFailure.DelegFailure[Alonzo](deleg)
    val delegs = ShelleyDelegsPredFailure.DelplFailure[Alonzo](delpl)
    val shelleyL = ShelleyLedgerPredFailure.ShelleyWithdrawalsMissingAccounts[Alonzo](Map.empty)
    val embed = EmbedInShelleyLedger.alonzo
    val ledgers = EmbedLedgerInLedgers.alonzo

    def utxow(f: UtxowPredFailure[Alonzo]): LedgerPredFailure[Alonzo] = embed.wrapUtxowFailed(f)
    def utxo(f: UtxoPredFailure[Alonzo]): LedgerPredFailure[Alonzo] =
      utxow(EmbedUtxoInUtxow.alonzo.wrapFailed(f))
    def utxos(f: UtxosPredFailure[Alonzo]): LedgerPredFailure[Alonzo] =
      utxo(EmbedUtxosInUtxo.alonzo.wrapFailed(f))
    def inDelpl(f: ShelleyDelplPredFailure[Alonzo]): LedgerPredFailure[Alonzo] =
      embed.wrapDelegsFailed(EmbedDelplInDelegs.alonzo.wrapFailed(f))

    /** Each failure below LEDGER, injected into LEDGER, and LEDGERS, and the failure the embeddings
      * make of it.
      */
    val belowLedger: Vector[
      (String, LedgerPredFailure[Alonzo], LedgersPredFailure[Alonzo], LedgerPredFailure[Alonzo])
    ] =
      Vector(
        (
          "AlonzoUtxowPredFailure",
          summon[InjectLedgerFailure[AlonzoUtxowPredFailure[Alonzo], Alonzo]]
            .injectFailure(alonzoW),
          summon[InjectLedgersFailure[AlonzoUtxowPredFailure[Alonzo], Alonzo]]
            .injectFailure(alonzoW),
          utxow(alonzoW)
        ),
        (
          "ShelleyUtxowPredFailure",
          summon[InjectLedgerFailure[ShelleyUtxowPredFailure[Alonzo], Alonzo]]
            .injectFailure(shelleyW),
          summon[InjectLedgersFailure[ShelleyUtxowPredFailure[Alonzo], Alonzo]]
            .injectFailure(shelleyW),
          utxow(AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure(shelleyW))
        ),
        (
          "AlonzoUtxoPredFailure",
          summon[InjectLedgerFailure[AlonzoUtxoPredFailure[Alonzo], Alonzo]].injectFailure(alonzoU),
          summon[InjectLedgersFailure[AlonzoUtxoPredFailure[Alonzo], Alonzo]]
            .injectFailure(alonzoU),
          utxo(alonzoU)
        ),
        (
          "AllegraUtxoPredFailure",
          summon[InjectLedgerFailure[AllegraUtxoPredFailure[Alonzo], Alonzo]]
            .injectFailure(allegraU),
          summon[InjectLedgersFailure[AllegraUtxoPredFailure[Alonzo], Alonzo]]
            .injectFailure(allegraU),
          utxo(InjectUtxoFailure.alonzoAllegra.injectFailure(allegraU))
        ),
        (
          "AlonzoUtxosPredFailure",
          summon[InjectLedgerFailure[AlonzoUtxosPredFailure[Alonzo], Alonzo]]
            .injectFailure(alonzoS),
          summon[InjectLedgersFailure[AlonzoUtxosPredFailure[Alonzo], Alonzo]]
            .injectFailure(alonzoS),
          utxos(alonzoS)
        ),
        (
          "ShelleyPpupPredFailure",
          summon[InjectLedgerFailure[ShelleyPpupPredFailure[Alonzo], Alonzo]].injectFailure(ppup),
          summon[InjectLedgersFailure[ShelleyPpupPredFailure[Alonzo], Alonzo]].injectFailure(ppup),
          utxos(InjectUtxosFailure.alonzoPpup.injectFailure(ppup))
        ),
        (
          "ShelleyDelegsPredFailure",
          summon[InjectLedgerFailure[ShelleyDelegsPredFailure[Alonzo], Alonzo]]
            .injectFailure(delegs),
          summon[InjectLedgersFailure[ShelleyDelegsPredFailure[Alonzo], Alonzo]]
            .injectFailure(delegs),
          embed.wrapDelegsFailed(delegs)
        ),
        (
          "ShelleyDelplPredFailure",
          summon[InjectLedgerFailure[ShelleyDelplPredFailure[Alonzo], Alonzo]].injectFailure(delpl),
          summon[InjectLedgersFailure[ShelleyDelplPredFailure[Alonzo], Alonzo]]
            .injectFailure(delpl),
          embed.wrapDelegsFailed(EmbedDelplInDelegs.alonzo.wrapFailed(delpl))
        ),
        (
          "ShelleyPoolPredFailure",
          summon[InjectLedgerFailure[ShelleyPoolPredFailure[Alonzo], Alonzo]].injectFailure(pool),
          summon[InjectLedgersFailure[ShelleyPoolPredFailure[Alonzo], Alonzo]].injectFailure(pool),
          inDelpl(EmbedInDelpl.alonzo.wrapPoolFailed(pool))
        ),
        (
          "ShelleyDelegPredFailure",
          summon[InjectLedgerFailure[ShelleyDelegPredFailure[Alonzo], Alonzo]].injectFailure(deleg),
          summon[InjectLedgersFailure[ShelleyDelegPredFailure[Alonzo], Alonzo]]
            .injectFailure(deleg),
          inDelpl(EmbedInDelpl.alonzo.wrapDelegFailed(deleg))
        )
      )

  private object BabbageCases:
    val shelleyW =
      ShelleyUtxowPredFailure.InvalidWitnessesUTXOW[Babbage](NonEmptyList.one(Bytes.empty))
    val alonzoW = AlonzoUtxowPredFailure.ShelleyInAlonzoUtxowPredFailure[Babbage](shelleyW)
    val babbageW =
      BabbageUtxowPredFailure.MalformedScriptWitnesses[Babbage](NonEmptySet.one(Bytes.empty))
    val babbageU =
      BabbageUtxoPredFailure.IncorrectTotalCollateralField[Babbage](DeltaCoin(1), Coin.zero)
    val alonzoU = AlonzoUtxoPredFailure.InputSetEmptyUTxO[Babbage]()
    val allegraU = AllegraUtxoPredFailure.InputSetEmptyUTxO[Babbage]()
    val alonzoS = AlonzoUtxosPredFailure.ValidationTagMismatch[Babbage](
      IsPhase2Valid.Phase2Invalid,
      TagMismatchDescription.PassedUnexpectedly
    )
    val ppup = ShelleyPpupPredFailure.NonGenesisUpdatePPUP[Babbage](Mismatch(Set.empty, Set.empty))
    val shelleyU = ShelleyUtxoPredFailure.InputSetEmptyUTxO[Babbage]()
    val deleg = ShelleyDelegPredFailure.WrongCertificateTypeDELEG[Babbage]()
    val pool = ShelleyPoolPredFailure.StakePoolNotRegisteredOnKeyPOOL[Babbage](poolId)
    val delpl = ShelleyDelplPredFailure.DelegFailure[Babbage](deleg)
    val delegs = ShelleyDelegsPredFailure.DelplFailure[Babbage](delpl)
    val shelleyL = ShelleyLedgerPredFailure.ShelleyWithdrawalsMissingAccounts[Babbage](Map.empty)
    val embed = EmbedInShelleyLedger.babbage
    val ledgers = EmbedLedgerInLedgers.babbage

    def utxow(f: UtxowPredFailure[Babbage]): LedgerPredFailure[Babbage] = embed.wrapUtxowFailed(f)
    def utxo(f: UtxoPredFailure[Babbage]): LedgerPredFailure[Babbage] =
      utxow(EmbedUtxoInUtxow.babbage.wrapFailed(f))
    def utxos(f: UtxosPredFailure[Babbage]): LedgerPredFailure[Babbage] =
      utxo(EmbedUtxosInUtxo.babbage.wrapFailed(f))
    def inDelpl(f: ShelleyDelplPredFailure[Babbage]): LedgerPredFailure[Babbage] =
      embed.wrapDelegsFailed(EmbedDelplInDelegs.babbage.wrapFailed(f))

    /** Each failure below LEDGER, injected into LEDGER, and LEDGERS, and the failure the embeddings
      * make of it.
      */
    val belowLedger: Vector[
      (String, LedgerPredFailure[Babbage], LedgersPredFailure[Babbage], LedgerPredFailure[Babbage])
    ] =
      Vector(
        (
          "BabbageUtxowPredFailure",
          summon[InjectLedgerFailure[BabbageUtxowPredFailure[Babbage], Babbage]]
            .injectFailure(babbageW),
          summon[InjectLedgersFailure[BabbageUtxowPredFailure[Babbage], Babbage]]
            .injectFailure(babbageW),
          utxow(babbageW)
        ),
        (
          "AlonzoUtxowPredFailure",
          summon[InjectLedgerFailure[AlonzoUtxowPredFailure[Babbage], Babbage]]
            .injectFailure(alonzoW),
          summon[InjectLedgersFailure[AlonzoUtxowPredFailure[Babbage], Babbage]]
            .injectFailure(alonzoW),
          utxow(InjectUtxowFailure.babbageAlonzo.injectFailure(alonzoW))
        ),
        (
          "ShelleyUtxowPredFailure",
          summon[InjectLedgerFailure[ShelleyUtxowPredFailure[Babbage], Babbage]]
            .injectFailure(shelleyW),
          summon[InjectLedgersFailure[ShelleyUtxowPredFailure[Babbage], Babbage]]
            .injectFailure(shelleyW),
          utxow(InjectUtxowFailure.babbageShelley.injectFailure(shelleyW))
        ),
        (
          "BabbageUtxoPredFailure",
          summon[InjectLedgerFailure[BabbageUtxoPredFailure[Babbage], Babbage]]
            .injectFailure(babbageU),
          summon[InjectLedgersFailure[BabbageUtxoPredFailure[Babbage], Babbage]]
            .injectFailure(babbageU),
          utxo(babbageU)
        ),
        (
          "AlonzoUtxoPredFailure",
          summon[InjectLedgerFailure[AlonzoUtxoPredFailure[Babbage], Babbage]]
            .injectFailure(alonzoU),
          summon[InjectLedgersFailure[AlonzoUtxoPredFailure[Babbage], Babbage]]
            .injectFailure(alonzoU),
          utxo(InjectUtxoFailure.babbageAlonzo.injectFailure(alonzoU))
        ),
        (
          "AllegraUtxoPredFailure",
          summon[InjectLedgerFailure[AllegraUtxoPredFailure[Babbage], Babbage]]
            .injectFailure(allegraU),
          summon[InjectLedgersFailure[AllegraUtxoPredFailure[Babbage], Babbage]]
            .injectFailure(allegraU),
          utxo(InjectUtxoFailure.babbageAllegra.injectFailure(allegraU))
        ),
        (
          "AlonzoUtxosPredFailure",
          summon[InjectLedgerFailure[AlonzoUtxosPredFailure[Babbage], Babbage]]
            .injectFailure(alonzoS),
          summon[InjectLedgersFailure[AlonzoUtxosPredFailure[Babbage], Babbage]]
            .injectFailure(alonzoS),
          utxos(alonzoS)
        ),
        (
          "ShelleyPpupPredFailure",
          summon[InjectLedgerFailure[ShelleyPpupPredFailure[Babbage], Babbage]].injectFailure(ppup),
          summon[InjectLedgersFailure[ShelleyPpupPredFailure[Babbage], Babbage]]
            .injectFailure(ppup),
          utxos(InjectUtxosFailure.babbagePpup.injectFailure(ppup))
        ),
        (
          "ShelleyDelegsPredFailure",
          summon[InjectLedgerFailure[ShelleyDelegsPredFailure[Babbage], Babbage]]
            .injectFailure(delegs),
          summon[InjectLedgersFailure[ShelleyDelegsPredFailure[Babbage], Babbage]]
            .injectFailure(delegs),
          embed.wrapDelegsFailed(delegs)
        ),
        (
          "ShelleyDelplPredFailure",
          summon[InjectLedgerFailure[ShelleyDelplPredFailure[Babbage], Babbage]]
            .injectFailure(delpl),
          summon[InjectLedgersFailure[ShelleyDelplPredFailure[Babbage], Babbage]]
            .injectFailure(delpl),
          embed.wrapDelegsFailed(EmbedDelplInDelegs.babbage.wrapFailed(delpl))
        ),
        (
          "ShelleyPoolPredFailure",
          summon[InjectLedgerFailure[ShelleyPoolPredFailure[Babbage], Babbage]].injectFailure(pool),
          summon[InjectLedgersFailure[ShelleyPoolPredFailure[Babbage], Babbage]]
            .injectFailure(pool),
          inDelpl(EmbedInDelpl.babbage.wrapPoolFailed(pool))
        ),
        (
          "ShelleyDelegPredFailure",
          summon[InjectLedgerFailure[ShelleyDelegPredFailure[Babbage], Babbage]]
            .injectFailure(deleg),
          summon[InjectLedgersFailure[ShelleyDelegPredFailure[Babbage], Babbage]]
            .injectFailure(deleg),
          inDelpl(EmbedInDelpl.babbage.wrapDelegFailed(deleg))
        )
      )

  test("Alonzo: each injection into LEDGER and LEDGERS is the embeddings' wrapping") {
    import AlonzoCases.*
    assertEquals(belowLedger.size, 10)
    belowLedger.foreach { (name, inLedger, inLedgers, wrapped) =>
      assertEquals(inLedger, wrapped, name)
      assertEquals(inLedgers, ledgers.wrapFailed(wrapped), name)
    }
    assertEquals(
      summon[InjectLedgerFailure[ShelleyLedgerPredFailure[Alonzo], Alonzo]].injectFailure(shelleyL),
      shelleyL
    )
    // Shelley's LEDGER failure goes into Alonzo's LEDGERS (`Alonzo/Rules/Ledgers.hs:50-51`),
    // (cardano-ledger f649f975), where Conway's has no instance
    assertEquals(
      summon[InjectLedgersFailure[ShelleyLedgerPredFailure[Alonzo], Alonzo]]
        .injectFailure(shelleyL),
      ledgers.wrapFailed(shelleyL)
    )
    val wrapped = ledgers.wrapFailed(shelleyL)
    assertEquals(
      summon[InjectLedgersFailure[ShelleyLedgersPredFailure[Alonzo], Alonzo]]
        .injectFailure(wrapped),
      wrapped
    )
    ReferenceBuild.values.foreach { build =>
      val inUtxo = AlonzoUtxo.injectShelleyFailure(build)
      val inLedger = InjectLedgerFailure.alonzoShelleyUtxo(inUtxo).injectFailure(shelleyU)
      assertEquals(inLedger, utxo(inUtxo.injectFailure(shelleyU)), build.name)
      assertEquals(
        InjectLedgersFailure.alonzoShelleyUtxo(inUtxo).injectFailure(shelleyU),
        ledgers.wrapFailed(inLedger),
        build.name
      )
    }
  }

  test(
    "Alonzo: Shelley's AccountAlreadyRegistered goes into LEDGER under the builds whose ledger has it"
  ) {
    import AlonzoCases.*
    // `Alonzo/Rules/Ledger.hs:53-54` (cardano-ledger 29a7d656 and 9df9f98c):
    // `DelegsFailure . DelplFailure . DelegFailure . injectFailure`, DELEG's
    // `DelegAccountAlreadyRegistered`; the 11.1 line's f649f975 has no such instance
    val registered = ShelleyDelegPredFailure.StakeKeyAlreadyRegisteredDELEG[Alonzo](credential)
    val expected = inDelpl(EmbedInDelpl.alonzo.wrapDelegFailed(registered))
    ReferenceBuild.values.foreach { build =>
      val injected = InjectLedgerFailure
        .alonzoAccountAlreadyRegistered(build)
        .map(_.injectFailure(AccountAlreadyRegistered[Alonzo](credential)))
      build match
        case ReferenceBuild.Release11_1 => assertEquals(injected, None, build.name)
        case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
          assertEquals(injected, Some(expected), build.name)
    }
    // and LEDGERS has no instance for it at any build (`Alonzo/Rules/Ledgers.hs`), not even with each
    // later build's injection into LEDGER in scope, as a caller under that build holds it: only the
    // failure types the reference lists are lifted into LEDGERS
    assert(
      !scala.compiletime.testing.typeChecks(
        "summon[InjectLedgersFailure[AccountAlreadyRegistered[Alonzo], Alonzo]]"
      )
    )
    Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach { build =>
      given InjectLedgerFailure[AccountAlreadyRegistered[Alonzo], Alonzo] = InjectLedgerFailure
        .alonzoAccountAlreadyRegistered(build)
        .getOrElse(fail(s"no injection under ${build.name}"))
      assertEquals(
        summon[InjectLedgerFailure[AccountAlreadyRegistered[Alonzo], Alonzo]]
          .injectFailure(AccountAlreadyRegistered[Alonzo](credential)),
        expected,
        build.name
      )
      assert(
        !scala.compiletime.testing.typeChecks(
          "summon[InjectLedgersFailure[AccountAlreadyRegistered[Alonzo], Alonzo]]"
        ),
        build.name
      )
    }
  }

  test(
    "Alonzo: LEDGER's embeddings of UTXOW and DELEGS, and of LEDGER in LEDGERS, wrap their events"
  ) {
    import AlonzoCases.*
    val utxowEvent = AlonzoUtxowEvent.WrappedShelleyEraEvent[Alonzo](
      ShelleyUtxowEvent.UtxoEvent(AlonzoUtxoEvent.TotalDeposits(Bytes.empty, Coin.zero))
    )
    val delegsEvent = ShelleyDelegsEvent.DelplEvent[Alonzo](
      ShelleyDelplEvent.DelegEvent(ShelleyDelegEvent.DelegNewEpoch(EpochNo.fromUnsigned(1L)))
    )
    assertEquals(
      embed.wrapUtxowEvent(utxowEvent),
      ShelleyLedgerEvent.UtxowEvent[Alonzo](utxowEvent)
    )
    assertEquals(
      embed.wrapDelegsEvent(delegsEvent),
      ShelleyLedgerEvent.DelegsEvent[Alonzo](delegsEvent)
    )
    assertEquals(
      ledgers.wrapEvent(embed.wrapUtxowEvent(utxowEvent)),
      ShelleyLedgersEvent.LedgerEvent[Alonzo](ShelleyLedgerEvent.UtxowEvent(utxowEvent))
    )
  }

  test("Babbage: each injection into LEDGER and LEDGERS is the embeddings' wrapping") {
    import BabbageCases.*
    assertEquals(belowLedger.size, 12)
    belowLedger.foreach { (name, inLedger, inLedgers, wrapped) =>
      assertEquals(inLedger, wrapped, name)
      assertEquals(inLedgers, ledgers.wrapFailed(wrapped), name)
    }
    assertEquals(
      summon[InjectLedgerFailure[ShelleyLedgerPredFailure[Babbage], Babbage]]
        .injectFailure(shelleyL),
      shelleyL
    )
    // Shelley's LEDGER failure goes into Babbage's LEDGERS (`Babbage/Rules/Ledgers.hs:48-49`),
    // (cardano-ledger f649f975), where Conway's has no instance
    assertEquals(
      summon[InjectLedgersFailure[ShelleyLedgerPredFailure[Babbage], Babbage]]
        .injectFailure(shelleyL),
      ledgers.wrapFailed(shelleyL)
    )
    val wrapped = ledgers.wrapFailed(shelleyL)
    assertEquals(
      summon[InjectLedgersFailure[ShelleyLedgersPredFailure[Babbage], Babbage]]
        .injectFailure(wrapped),
      wrapped
    )
    ReferenceBuild.values.foreach { build =>
      val inUtxo = BabbageUtxo.injectShelleyFailure(build)
      val inLedger = InjectLedgerFailure.babbageShelleyUtxo(inUtxo).injectFailure(shelleyU)
      assertEquals(inLedger, utxo(inUtxo.injectFailure(shelleyU)), build.name)
      assertEquals(
        InjectLedgersFailure.babbageShelleyUtxo(inUtxo).injectFailure(shelleyU),
        ledgers.wrapFailed(inLedger),
        build.name
      )
    }
  }

  test(
    "Babbage: Shelley's AccountAlreadyRegistered goes into LEDGER under the builds whose ledger has it"
  ) {
    import BabbageCases.*
    // `Babbage/Rules/Ledger.hs:42-43` (cardano-ledger 29a7d656 and 9df9f98c):
    // `DelegsFailure . DelplFailure . DelegFailure . injectFailure`, DELEG's
    // `DelegAccountAlreadyRegistered`; the 11.1 line's f649f975 has no such instance
    val registered = ShelleyDelegPredFailure.StakeKeyAlreadyRegisteredDELEG[Babbage](credential)
    val expected = inDelpl(EmbedInDelpl.babbage.wrapDelegFailed(registered))
    ReferenceBuild.values.foreach { build =>
      val injected = InjectLedgerFailure
        .babbageAccountAlreadyRegistered(build)
        .map(_.injectFailure(AccountAlreadyRegistered[Babbage](credential)))
      build match
        case ReferenceBuild.Release11_1 => assertEquals(injected, None, build.name)
        case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
          assertEquals(injected, Some(expected), build.name)
    }
    // and LEDGERS has no instance for it at any build (`Babbage/Rules/Ledgers.hs`), not even with each
    // later build's injection into LEDGER in scope, as a caller under that build holds it: only the
    // failure types the reference lists are lifted into LEDGERS
    assert(
      !scala.compiletime.testing.typeChecks(
        "summon[InjectLedgersFailure[AccountAlreadyRegistered[Babbage], Babbage]]"
      )
    )
    Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach { build =>
      given InjectLedgerFailure[AccountAlreadyRegistered[Babbage], Babbage] = InjectLedgerFailure
        .babbageAccountAlreadyRegistered(build)
        .getOrElse(fail(s"no injection under ${build.name}"))
      assertEquals(
        summon[InjectLedgerFailure[AccountAlreadyRegistered[Babbage], Babbage]]
          .injectFailure(AccountAlreadyRegistered[Babbage](credential)),
        expected,
        build.name
      )
      assert(
        !scala.compiletime.testing.typeChecks(
          "summon[InjectLedgersFailure[AccountAlreadyRegistered[Babbage], Babbage]]"
        ),
        build.name
      )
    }
  }

  test(
    "Babbage: LEDGER's embeddings of UTXOW and DELEGS, and of LEDGER in LEDGERS, wrap their events"
  ) {
    import BabbageCases.*
    val utxowEvent = AlonzoUtxowEvent.WrappedShelleyEraEvent[Babbage](
      ShelleyUtxowEvent.UtxoEvent(AlonzoUtxoEvent.TotalDeposits(Bytes.empty, Coin.zero))
    )
    val delegsEvent = ShelleyDelegsEvent.DelplEvent[Babbage](
      ShelleyDelplEvent.DelegEvent(ShelleyDelegEvent.DelegNewEpoch(EpochNo.fromUnsigned(1L)))
    )
    assertEquals(
      embed.wrapUtxowEvent(utxowEvent),
      ShelleyLedgerEvent.UtxowEvent[Babbage](utxowEvent)
    )
    assertEquals(
      embed.wrapDelegsEvent(delegsEvent),
      ShelleyLedgerEvent.DelegsEvent[Babbage](delegsEvent)
    )
    assertEquals(
      ledgers.wrapEvent(embed.wrapUtxowEvent(utxowEvent)),
      ShelleyLedgersEvent.LedgerEvent[Babbage](ShelleyLedgerEvent.UtxowEvent(utxowEvent))
    )
  }
