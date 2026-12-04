// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import cats.data.NonEmptyList
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.Mismatch
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Coin,
  Credential,
  EpochNo,
  EraTag,
  KeyHash,
  Mary,
  Shelley,
  StakePool,
  Staking
}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The injections of Shelley's LEDGER and LEDGERS at Shelley, Allegra and Mary (`InjectRuleFailure
  * "LEDGER"`, `Shelley/Rules/Ledger.hs:147-168`, `Allegra/Rules/Ledger.hs:16-37`,
  * `Mary/Rules/Ledger.hs:16-37`; `InjectRuleFailure "LEDGERS"`, `Shelley/Rules/Ledgers.hs:101-125`,
  * `Allegra/Rules/Ledgers.hs:15-39`, `Mary/Rules/Ledgers.hs:15-39`, cardano-ledger f649f975), each
  * instance summoned and compared with the failure the embeddings of UTXOW and DELEGS in LEDGER
  * (`EmbedInShelleyLedger`) and of LEDGER in LEDGERS (`EmbedLedgerInLedgers`) make of it; Shelley's
  * UTXO failures by each build's injection; the later builds' instances (29a7d656 and 9df9f98c):
  * Shelley's `AccountAlreadyRegistered` into LEDGER at the three eras and Allegra's UTXO failure
  * into Allegra's and Mary's LEDGER, under those builds only, and into LEDGERS under none; and the
  * embeddings' events.
  */
class PreAlonzoLedgerInjectionSuite extends munit.FunSuite:
  private def right[A](what: String)(e: Either[?, A]): A = e.fold(x => fail(s"$what: $x"), identity)
  private val poolId: KeyHash[StakePool] =
    right("pool")(KeyHash.fromBytes[StakePool](Bytes(Vector.fill(28)(3.toByte))))
  private val credential: Credential[Staking] =
    Credential.KeyHashObj(
      right("key")(KeyHash.fromBytes[Staking](Bytes(Vector.fill(28)(7.toByte))))
    )
  private val later = Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios)

  /** A failure of each type below the LEDGER of era `E`, and the embeddings that wrap them. */
  private final class Cases[E <: EraTag](
      val embed: EmbedInShelleyLedger[E],
      val ledgers: EmbedLedgerInLedgers[E],
      embedUtxo: EmbedUtxoInUtxow[E],
      embedDelpl: EmbedDelplInDelegs[E],
      inDelplOf: EmbedInDelpl[E]
  )(using
      utxowOf: UtxowPredFailure[E] =:= ShelleyUtxowPredFailure[E],
      poolOf: PoolPredFailure[E] =:= ShelleyPoolPredFailure[E]
  ):
    val shelleyW: ShelleyUtxowPredFailure[E] =
      ShelleyUtxowPredFailure.InvalidWitnessesUTXOW[E](NonEmptyList.one(Bytes.empty))
    val ppup: ShelleyPpupPredFailure[E] =
      ShelleyPpupPredFailure.NonGenesisUpdatePPUP[E](Mismatch(Set.empty, Set.empty))
    val shelleyU: ShelleyUtxoPredFailure[E] = ShelleyUtxoPredFailure.InputSetEmptyUTxO[E]()
    val allegraU: AllegraUtxoPredFailure[E] = AllegraUtxoPredFailure.InputSetEmptyUTxO[E]()
    val deleg: ShelleyDelegPredFailure[E] = ShelleyDelegPredFailure.WrongCertificateTypeDELEG[E]()
    val pool: ShelleyPoolPredFailure[E] =
      ShelleyPoolPredFailure.StakePoolNotRegisteredOnKeyPOOL[E](poolId)
    val delpl: ShelleyDelplPredFailure[E] = inDelplOf.wrapDelegFailed(deleg)
    val delegs: ShelleyDelegsPredFailure[E] = embedDelpl.wrapFailed(delpl)
    val shelleyL: ShelleyLedgerPredFailure[E] =
      ShelleyLedgerPredFailure.ShelleyWithdrawalsMissingAccounts[E](Map.empty)

    def utxow(f: ShelleyUtxowPredFailure[E]): LedgerPredFailure[E] =
      embed.wrapUtxowFailed(utxowOf.flip(f))
    def utxo(f: UtxoPredFailure[E]): LedgerPredFailure[E] =
      embed.wrapUtxowFailed(embedUtxo.wrapFailed(f))
    def delegsW(f: ShelleyDelplPredFailure[E]): LedgerPredFailure[E] =
      embed.wrapDelegsFailed(embedDelpl.wrapFailed(f))
    def inDelpl: EmbedInDelpl[E] = inDelplOf
    def poolW: LedgerPredFailure[E] = delegsW(inDelplOf.wrapPoolFailed(poolOf.flip(pool)))

    /** DELEG's refusal of a registration the later builds inject `AccountAlreadyRegistered` as. */
    def registered: LedgerPredFailure[E] =
      delegsW(
        inDelplOf.wrapDelegFailed(
          ShelleyDelegPredFailure.StakeKeyAlreadyRegisteredDELEG[E](credential)
        )
      )

  private def checkAll[E <: EraTag](
      name: String,
      belowLedger: Vector[
        (String, LedgerPredFailure[E], LedgersPredFailure[E], LedgerPredFailure[E])
      ],
      ledgers: EmbedLedgerInLedgers[E]
  ): Unit =
    assertEquals(belowLedger.size, 7, name)
    belowLedger.foreach { (what, inLedger, inLedgers, wrapped) =>
      assertEquals(inLedger, wrapped, s"$name $what")
      assertEquals(inLedgers, ledgers.wrapFailed(wrapped), s"$name $what")
    }

  private object ShelleyCases:
    val c = Cases[Shelley](
      EmbedInShelleyLedger.shelley,
      EmbedLedgerInLedgers.shelley,
      EmbedUtxoInUtxow.shelley,
      EmbedDelplInDelegs.shelley,
      EmbedInDelpl.shelley
    )
    import c.*
    val belowLedger: Vector[
      (String, LedgerPredFailure[Shelley], LedgersPredFailure[Shelley], LedgerPredFailure[Shelley])
    ] =
      Vector(
        (
          "ShelleyUtxowPredFailure",
          summon[InjectLedgerFailure[ShelleyUtxowPredFailure[Shelley], Shelley]]
            .injectFailure(shelleyW),
          summon[InjectLedgersFailure[ShelleyUtxowPredFailure[Shelley], Shelley]]
            .injectFailure(shelleyW),
          utxow(shelleyW)
        ),
        (
          "ShelleyUtxoPredFailure",
          summon[InjectLedgerFailure[ShelleyUtxoPredFailure[Shelley], Shelley]]
            .injectFailure(shelleyU),
          summon[InjectLedgersFailure[ShelleyUtxoPredFailure[Shelley], Shelley]]
            .injectFailure(shelleyU),
          utxo(shelleyU)
        ),
        (
          "ShelleyPpupPredFailure",
          summon[InjectLedgerFailure[ShelleyPpupPredFailure[Shelley], Shelley]].injectFailure(ppup),
          summon[InjectLedgersFailure[ShelleyPpupPredFailure[Shelley], Shelley]]
            .injectFailure(ppup),
          utxo(ShelleyUtxoPredFailure.UpdateFailure(ppup))
        ),
        (
          "ShelleyDelegsPredFailure",
          summon[InjectLedgerFailure[ShelleyDelegsPredFailure[Shelley], Shelley]]
            .injectFailure(delegs),
          summon[InjectLedgersFailure[ShelleyDelegsPredFailure[Shelley], Shelley]]
            .injectFailure(delegs),
          embed.wrapDelegsFailed(delegs)
        ),
        (
          "ShelleyDelplPredFailure",
          summon[InjectLedgerFailure[ShelleyDelplPredFailure[Shelley], Shelley]]
            .injectFailure(delpl),
          summon[InjectLedgersFailure[ShelleyDelplPredFailure[Shelley], Shelley]]
            .injectFailure(delpl),
          delegsW(delpl)
        ),
        (
          "ShelleyPoolPredFailure",
          summon[InjectLedgerFailure[ShelleyPoolPredFailure[Shelley], Shelley]].injectFailure(pool),
          summon[InjectLedgersFailure[ShelleyPoolPredFailure[Shelley], Shelley]]
            .injectFailure(pool),
          poolW
        ),
        (
          "ShelleyDelegPredFailure",
          summon[InjectLedgerFailure[ShelleyDelegPredFailure[Shelley], Shelley]]
            .injectFailure(deleg),
          summon[InjectLedgersFailure[ShelleyDelegPredFailure[Shelley], Shelley]]
            .injectFailure(deleg),
          delegsW(inDelpl.wrapDelegFailed(deleg))
        )
      )

  private object AllegraCases:
    val c = Cases[Allegra](
      EmbedInShelleyLedger.allegra,
      EmbedLedgerInLedgers.allegra,
      EmbedUtxoInUtxow.allegra,
      EmbedDelplInDelegs.allegra,
      EmbedInDelpl.allegra
    )
    import c.*
    val belowLedger: Vector[
      (String, LedgerPredFailure[Allegra], LedgersPredFailure[Allegra], LedgerPredFailure[Allegra])
    ] =
      Vector(
        (
          "ShelleyUtxowPredFailure",
          summon[InjectLedgerFailure[ShelleyUtxowPredFailure[Allegra], Allegra]]
            .injectFailure(shelleyW),
          summon[InjectLedgersFailure[ShelleyUtxowPredFailure[Allegra], Allegra]]
            .injectFailure(shelleyW),
          utxow(shelleyW)
        ),
        (
          "ShelleyPpupPredFailure",
          summon[InjectLedgerFailure[ShelleyPpupPredFailure[Allegra], Allegra]].injectFailure(ppup),
          summon[InjectLedgersFailure[ShelleyPpupPredFailure[Allegra], Allegra]]
            .injectFailure(ppup),
          utxo(AllegraUtxoPredFailure.UpdateFailure(ppup))
        ),
        (
          "ShelleyDelegsPredFailure",
          summon[InjectLedgerFailure[ShelleyDelegsPredFailure[Allegra], Allegra]]
            .injectFailure(delegs),
          summon[InjectLedgersFailure[ShelleyDelegsPredFailure[Allegra], Allegra]]
            .injectFailure(delegs),
          embed.wrapDelegsFailed(delegs)
        ),
        (
          "ShelleyDelplPredFailure",
          summon[InjectLedgerFailure[ShelleyDelplPredFailure[Allegra], Allegra]]
            .injectFailure(delpl),
          summon[InjectLedgersFailure[ShelleyDelplPredFailure[Allegra], Allegra]]
            .injectFailure(delpl),
          delegsW(delpl)
        ),
        (
          "ShelleyPoolPredFailure",
          summon[InjectLedgerFailure[ShelleyPoolPredFailure[Allegra], Allegra]].injectFailure(pool),
          summon[InjectLedgersFailure[ShelleyPoolPredFailure[Allegra], Allegra]]
            .injectFailure(pool),
          poolW
        ),
        (
          "ShelleyDelegPredFailure",
          summon[InjectLedgerFailure[ShelleyDelegPredFailure[Allegra], Allegra]]
            .injectFailure(deleg),
          summon[InjectLedgersFailure[ShelleyDelegPredFailure[Allegra], Allegra]]
            .injectFailure(deleg),
          delegsW(inDelpl.wrapDelegFailed(deleg))
        ),
        (
          "ShelleyLedgerPredFailure",
          summon[InjectLedgerFailure[ShelleyLedgerPredFailure[Allegra], Allegra]]
            .injectFailure(shelleyL),
          summon[InjectLedgersFailure[ShelleyLedgerPredFailure[Allegra], Allegra]]
            .injectFailure(shelleyL),
          shelleyL
        )
      )

  private object MaryCases:
    val c = Cases[Mary](
      EmbedInShelleyLedger.mary,
      EmbedLedgerInLedgers.mary,
      EmbedUtxoInUtxow.mary,
      EmbedDelplInDelegs.mary,
      EmbedInDelpl.mary
    )
    import c.*
    val belowLedger: Vector[
      (String, LedgerPredFailure[Mary], LedgersPredFailure[Mary], LedgerPredFailure[Mary])
    ] =
      Vector(
        (
          "ShelleyUtxowPredFailure",
          summon[InjectLedgerFailure[ShelleyUtxowPredFailure[Mary], Mary]].injectFailure(shelleyW),
          summon[InjectLedgersFailure[ShelleyUtxowPredFailure[Mary], Mary]].injectFailure(shelleyW),
          utxow(shelleyW)
        ),
        (
          "ShelleyPpupPredFailure",
          summon[InjectLedgerFailure[ShelleyPpupPredFailure[Mary], Mary]].injectFailure(ppup),
          summon[InjectLedgersFailure[ShelleyPpupPredFailure[Mary], Mary]].injectFailure(ppup),
          utxo(AllegraUtxoPredFailure.UpdateFailure(ppup))
        ),
        (
          "ShelleyDelegsPredFailure",
          summon[InjectLedgerFailure[ShelleyDelegsPredFailure[Mary], Mary]].injectFailure(delegs),
          summon[InjectLedgersFailure[ShelleyDelegsPredFailure[Mary], Mary]].injectFailure(delegs),
          embed.wrapDelegsFailed(delegs)
        ),
        (
          "ShelleyDelplPredFailure",
          summon[InjectLedgerFailure[ShelleyDelplPredFailure[Mary], Mary]].injectFailure(delpl),
          summon[InjectLedgersFailure[ShelleyDelplPredFailure[Mary], Mary]].injectFailure(delpl),
          delegsW(delpl)
        ),
        (
          "ShelleyPoolPredFailure",
          summon[InjectLedgerFailure[ShelleyPoolPredFailure[Mary], Mary]].injectFailure(pool),
          summon[InjectLedgersFailure[ShelleyPoolPredFailure[Mary], Mary]].injectFailure(pool),
          poolW
        ),
        (
          "ShelleyDelegPredFailure",
          summon[InjectLedgerFailure[ShelleyDelegPredFailure[Mary], Mary]].injectFailure(deleg),
          summon[InjectLedgersFailure[ShelleyDelegPredFailure[Mary], Mary]].injectFailure(deleg),
          delegsW(inDelpl.wrapDelegFailed(deleg))
        ),
        (
          "ShelleyLedgerPredFailure",
          summon[InjectLedgerFailure[ShelleyLedgerPredFailure[Mary], Mary]].injectFailure(shelleyL),
          summon[InjectLedgersFailure[ShelleyLedgerPredFailure[Mary], Mary]]
            .injectFailure(shelleyL),
          shelleyL
        )
      )

  test("Shelley: each injection into LEDGER and LEDGERS is the embeddings' wrapping") {
    import ShelleyCases.*
    import c.*
    checkAll[Shelley]("Shelley", belowLedger, ledgers)
    assertEquals(
      summon[InjectLedgerFailure[ShelleyLedgerPredFailure[Shelley], Shelley]]
        .injectFailure(shelleyL),
      shelleyL
    )
    assertEquals(
      summon[InjectLedgersFailure[ShelleyLedgerPredFailure[Shelley], Shelley]]
        .injectFailure(shelleyL),
      ledgers.wrapFailed(shelleyL)
    )
    val wrapped = ledgers.wrapFailed(shelleyL)
    assertEquals(
      summon[InjectLedgersFailure[ShelleyLedgersPredFailure[Shelley], Shelley]]
        .injectFailure(wrapped),
      wrapped
    )
    // Shelley's UTXO is Shelley's own, its failure the same under every build
    // (`InjectUtxoFailure.shelley`): no instance is a function of the build
  }

  test("Allegra: each injection into LEDGER and LEDGERS is the embeddings' wrapping") {
    import AllegraCases.*
    import c.*
    checkAll[Allegra]("Allegra", belowLedger, ledgers)
    val wrapped = ledgers.wrapFailed(shelleyL)
    assertEquals(
      summon[InjectLedgersFailure[ShelleyLedgersPredFailure[Allegra], Allegra]]
        .injectFailure(wrapped),
      wrapped
    )
    ReferenceBuild.values.foreach { build =>
      val inUtxo = AllegraUtxo.injectShelleyFailure(build)
      val inLedger = InjectLedgerFailure.allegraShelleyUtxo(inUtxo).injectFailure(shelleyU)
      assertEquals(inLedger, utxo(inUtxo.injectFailure(shelleyU)), build.name)
      assertEquals(
        InjectLedgersFailure.allegraShelleyUtxo(inUtxo).injectFailure(shelleyU),
        ledgers.wrapFailed(inLedger),
        build.name
      )
    }
  }

  test("Mary: each injection into LEDGER and LEDGERS is the embeddings' wrapping") {
    import MaryCases.*
    import c.*
    checkAll[Mary]("Mary", belowLedger, ledgers)
    val wrapped = ledgers.wrapFailed(shelleyL)
    assertEquals(
      summon[InjectLedgersFailure[ShelleyLedgersPredFailure[Mary], Mary]].injectFailure(wrapped),
      wrapped
    )
    ReferenceBuild.values.foreach { build =>
      val inUtxo = MaryUtxo.injectShelleyFailure(build)
      val inLedger = InjectLedgerFailure.maryShelleyUtxo(inUtxo).injectFailure(shelleyU)
      assertEquals(inLedger, utxo(inUtxo.injectFailure(shelleyU)), build.name)
      assertEquals(
        InjectLedgersFailure.maryShelleyUtxo(inUtxo).injectFailure(shelleyU),
        ledgers.wrapFailed(inLedger),
        build.name
      )
    }
  }

  /** A per-build injection `of`: none under 11.1, `expected` under the later builds. */
  private def perBuild[F, E <: EraTag](
      name: String,
      of: ReferenceBuild => Option[InjectLedgerFailure[F, E]],
      failure: F,
      expected: LedgerPredFailure[E]
  ): Unit =
    ReferenceBuild.values.foreach { build =>
      val injected = of(build).map(_.injectFailure(failure))
      build match
        case ReferenceBuild.Release11_1 => assertEquals(injected, None, s"$name ${build.name}")
        case ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
          assertEquals(injected, Some(expected), s"$name ${build.name}")
    }

  test(
    "Shelley: AccountAlreadyRegistered goes into LEDGER under the later builds, into LEDGERS under none"
  ) {
    import ShelleyCases.c.*
    // `Shelley/Rules/Ledger.hs:152-153` (cardano-ledger 29a7d656 and 9df9f98c); f649f975 has none
    perBuild(
      "Shelley",
      InjectLedgerFailure.shelleyAccountAlreadyRegistered,
      AccountAlreadyRegistered[Shelley](credential),
      registered
    )
    assert(
      !scala.compiletime.testing.typeChecks(
        "summon[InjectLedgerFailure[AccountAlreadyRegistered[Shelley], Shelley]]"
      )
    )
    later.foreach { build =>
      given InjectLedgerFailure[AccountAlreadyRegistered[Shelley], Shelley] = InjectLedgerFailure
        .shelleyAccountAlreadyRegistered(build)
        .getOrElse(fail(s"no injection under ${build.name}"))
      assertEquals(
        summon[InjectLedgerFailure[AccountAlreadyRegistered[Shelley], Shelley]]
          .injectFailure(AccountAlreadyRegistered[Shelley](credential)),
        registered,
        build.name
      )
      assert(
        !scala.compiletime.testing.typeChecks(
          "summon[InjectLedgersFailure[AccountAlreadyRegistered[Shelley], Shelley]]"
        ),
        build.name
      )
    }
  }

  test(
    "Allegra: AccountAlreadyRegistered and Allegra's UTXO failure go into LEDGER under the later builds, into LEDGERS under none"
  ) {
    import AllegraCases.c.*
    // `Allegra/Rules/Ledger.hs:17-18` and `:28-29` (cardano-ledger 29a7d656 and 9df9f98c);
    // f649f975 has neither
    perBuild(
      "Allegra AccountAlreadyRegistered",
      InjectLedgerFailure.allegraAccountAlreadyRegistered,
      AccountAlreadyRegistered[Allegra](credential),
      registered
    )
    perBuild(
      "Allegra AllegraUtxoPredFailure",
      InjectLedgerFailure.allegraAllegraUtxo,
      allegraU,
      utxo(allegraU)
    )
    assert(
      !scala.compiletime.testing.typeChecks(
        "summon[InjectLedgerFailure[AccountAlreadyRegistered[Allegra], Allegra]]"
      )
    )
    assert(
      !scala.compiletime.testing.typeChecks(
        "summon[InjectLedgerFailure[AllegraUtxoPredFailure[Allegra], Allegra]]"
      )
    )
    later.foreach { build =>
      given InjectLedgerFailure[AccountAlreadyRegistered[Allegra], Allegra] = InjectLedgerFailure
        .allegraAccountAlreadyRegistered(build)
        .getOrElse(fail(s"no injection under ${build.name}"))
      given InjectLedgerFailure[AllegraUtxoPredFailure[Allegra], Allegra] = InjectLedgerFailure
        .allegraAllegraUtxo(build)
        .getOrElse(fail(s"no injection under ${build.name}"))
      assertEquals(
        summon[InjectLedgerFailure[AccountAlreadyRegistered[Allegra], Allegra]]
          .injectFailure(AccountAlreadyRegistered[Allegra](credential)),
        registered,
        build.name
      )
      assertEquals(
        summon[InjectLedgerFailure[AllegraUtxoPredFailure[Allegra], Allegra]]
          .injectFailure(allegraU),
        utxo(allegraU),
        build.name
      )
      assert(
        !scala.compiletime.testing.typeChecks(
          "summon[InjectLedgersFailure[AccountAlreadyRegistered[Allegra], Allegra]]"
        ),
        build.name
      )
      assert(
        !scala.compiletime.testing.typeChecks(
          "summon[InjectLedgersFailure[AllegraUtxoPredFailure[Allegra], Allegra]]"
        ),
        build.name
      )
    }
  }

  test(
    "Mary: AccountAlreadyRegistered and Allegra's UTXO failure go into LEDGER under the later builds, into LEDGERS under none"
  ) {
    import MaryCases.c.*
    // `Mary/Rules/Ledger.hs:22-23` and `:28-29` (cardano-ledger 29a7d656 and 9df9f98c); f649f975
    // has neither
    perBuild(
      "Mary AccountAlreadyRegistered",
      InjectLedgerFailure.maryAccountAlreadyRegistered,
      AccountAlreadyRegistered[Mary](credential),
      registered
    )
    perBuild(
      "Mary AllegraUtxoPredFailure",
      InjectLedgerFailure.maryAllegraUtxo,
      allegraU,
      utxo(allegraU)
    )
    assert(
      !scala.compiletime.testing.typeChecks(
        "summon[InjectLedgerFailure[AccountAlreadyRegistered[Mary], Mary]]"
      )
    )
    assert(
      !scala.compiletime.testing.typeChecks(
        "summon[InjectLedgerFailure[AllegraUtxoPredFailure[Mary], Mary]]"
      )
    )
    later.foreach { build =>
      given InjectLedgerFailure[AccountAlreadyRegistered[Mary], Mary] = InjectLedgerFailure
        .maryAccountAlreadyRegistered(build)
        .getOrElse(fail(s"no injection under ${build.name}"))
      given InjectLedgerFailure[AllegraUtxoPredFailure[Mary], Mary] = InjectLedgerFailure
        .maryAllegraUtxo(build)
        .getOrElse(fail(s"no injection under ${build.name}"))
      assertEquals(
        summon[InjectLedgerFailure[AccountAlreadyRegistered[Mary], Mary]]
          .injectFailure(AccountAlreadyRegistered[Mary](credential)),
        registered,
        build.name
      )
      assertEquals(
        summon[InjectLedgerFailure[AllegraUtxoPredFailure[Mary], Mary]].injectFailure(allegraU),
        utxo(allegraU),
        build.name
      )
      assert(
        !scala.compiletime.testing.typeChecks(
          "summon[InjectLedgersFailure[AccountAlreadyRegistered[Mary], Mary]]"
        ),
        build.name
      )
      assert(
        !scala.compiletime.testing.typeChecks(
          "summon[InjectLedgersFailure[AllegraUtxoPredFailure[Mary], Mary]]"
        ),
        build.name
      )
    }
  }

  test("Shelley, Allegra, Mary: LEDGER's embeddings, and LEDGER's in LEDGERS, wrap their events") {
    val shelleyW = ShelleyUtxowEvent.UtxoEvent[Shelley](
      ShelleyUtxoEvent.TotalDeposits(Bytes.empty, Coin.zero)
    )
    val shelleyD = ShelleyDelegsEvent.DelplEvent[Shelley](
      ShelleyDelplEvent.DelegEvent(ShelleyDelegEvent.DelegNewEpoch(EpochNo.fromUnsigned(1L)))
    )
    assertEquals(
      EmbedLedgerInLedgers.shelley.wrapEvent(EmbedInShelleyLedger.shelley.wrapUtxowEvent(shelleyW)),
      ShelleyLedgersEvent.LedgerEvent[Shelley](ShelleyLedgerEvent.UtxowEvent(shelleyW))
    )
    assertEquals(
      EmbedLedgerInLedgers.shelley.wrapEvent(
        EmbedInShelleyLedger.shelley.wrapDelegsEvent(shelleyD)
      ),
      ShelleyLedgersEvent.LedgerEvent[Shelley](ShelleyLedgerEvent.DelegsEvent(shelleyD))
    )
    val allegraW = ShelleyUtxowEvent.UtxoEvent[Allegra](
      AllegraUtxoEvent.TotalDeposits(Bytes.empty, Coin.zero)
    )
    val allegraD = ShelleyDelegsEvent.DelplEvent[Allegra](
      ShelleyDelplEvent.DelegEvent(ShelleyDelegEvent.DelegNewEpoch(EpochNo.fromUnsigned(1L)))
    )
    assertEquals(
      EmbedLedgerInLedgers.allegra.wrapEvent(EmbedInShelleyLedger.allegra.wrapUtxowEvent(allegraW)),
      ShelleyLedgersEvent.LedgerEvent[Allegra](ShelleyLedgerEvent.UtxowEvent(allegraW))
    )
    assertEquals(
      EmbedLedgerInLedgers.allegra.wrapEvent(
        EmbedInShelleyLedger.allegra.wrapDelegsEvent(allegraD)
      ),
      ShelleyLedgersEvent.LedgerEvent[Allegra](ShelleyLedgerEvent.DelegsEvent(allegraD))
    )
    val maryW = ShelleyUtxowEvent.UtxoEvent[Mary](
      AllegraUtxoEvent.TotalDeposits(Bytes.empty, Coin.zero)
    )
    val maryD = ShelleyDelegsEvent.DelplEvent[Mary](
      ShelleyDelplEvent.DelegEvent(ShelleyDelegEvent.DelegNewEpoch(EpochNo.fromUnsigned(1L)))
    )
    assertEquals(
      EmbedLedgerInLedgers.mary.wrapEvent(EmbedInShelleyLedger.mary.wrapUtxowEvent(maryW)),
      ShelleyLedgersEvent.LedgerEvent[Mary](ShelleyLedgerEvent.UtxowEvent(maryW))
    )
    assertEquals(
      EmbedLedgerInLedgers.mary.wrapEvent(EmbedInShelleyLedger.mary.wrapDelegsEvent(maryD)),
      ShelleyLedgersEvent.LedgerEvent[Mary](ShelleyLedgerEvent.DelegsEvent(maryD))
    )
  }
