// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.state

import cats.Eq
import cats.kernel.laws.discipline.EqTests
import cats.syntax.all.*
import monocle.law.discipline.LensTests
import munit.DisciplineSuite
import org.scalacheck.Cogen
import org.scalacheck.Prop.forAll
import org.scalacheck.rng.Seed
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.state.StateGen.given
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Babbage,
  Conway,
  EpochNo,
  EpochState,
  EraTag,
  KeyHash,
  LedgerStateGen,
  Likelihood,
  LogWeight,
  NewEpochState,
  NonMyopic,
  ShelleyBasedEra,
  Sorted,
  StakePool,
  WithOrigin
}
import xyz.kd5ujc.scarab.ledger.state.VocabularyGen.given
import xyz.kd5ujc.scarab.protocol.Era

/** Eq laws of the consensus tree and Monocle laws of a lens of each shape. */
class StateLawsSuite extends DisciplineSuite:
  checkAll("Eq[Bound]", EqTests[Bound].eqv)
  checkAll("Eq[ShelleyLedgerState[Conway]]", EqTests[ShelleyLedgerState[Conway]].eqv)
  checkAll("Eq[EraLedgerState]", EqTests[EraLedgerState].eqv)
  checkAll("Eq[ChainDepState]", EqTests[ChainDepState].eqv)
  checkAll("Eq[PraosState]", EqTests[PraosState].eqv)
  checkAll("Eq[Telescope[EraLedgerState]]", EqTests[Telescope[EraLedgerState]].eqv)
  checkAll("Eq[Telescope[ChainDepState]]", EqTests[Telescope[ChainDepState]].eqv)
  checkAll("Eq[HeaderState]", EqTests[HeaderState].eqv)
  checkAll("Eq[ExtLedgerState]", EqTests[ExtLedgerState].eqv)

  // a field, an era-generic field, a field of a case class of the protocol tree, nested records
  checkAll("Bound.slot", LensTests(Bound.slotLens))
  checkAll("ShelleyLedgerState.nes[Conway]", LensTests(ShelleyLedgerState.nes[Conway]))
  checkAll(
    "ShelleyLedgerState.transition[Conway]",
    LensTests(ShelleyLedgerState.transition[Conway])
  )
  checkAll("ShelleyLedgerState.layout[Conway]", LensTests(ShelleyLedgerState.layout[Conway]))
  checkAll("PraosState.lastSlot", LensTests(PraosState.lastSlot))
  checkAll("PraosState.labNonce", LensTests(PraosState.labNonce))
  checkAll("HeaderState.tip", LensTests(HeaderState.tip))
  checkAll("HeaderState.chainDep", LensTests(HeaderState.chainDep))
  checkAll("ExtLedgerState.headerState", LensTests(ExtLedgerState.headerState))

  property("the cogens of the states see a likelihood as its Eq compares it, at every level") {
    val pool = KeyHash
      .fromBytes[StakePool](Bytes.fromArray(Array.fill(28)(1.toByte)))
      .fold(e => fail(s"$e"), identity)
    def weighing[E <: EraTag](weight: Float)(state: ShelleyLedgerState[E]): ShelleyLedgerState[E] =
      ShelleyLedgerState
        .nes[E]
        .andThen(NewEpochState.es[E])
        .andThen(EpochState.nonMyopic[E])
        .andThen(NonMyopic.likelihoods)
        .replace(Sorted.map(List(pool -> Likelihood(Vector(LogWeight(weight))))))(state)
    def weighingEra(weight: Float)(state: EraLedgerState): EraLedgerState = state match
      case EraLedgerState.ByronCurrent(_) => state
      case EraLedgerState.InShelleyEra(era, held) =>
        EraLedgerState.InShelleyEra(era, weighing(weight)(held))
    def alike[A: Eq: Cogen](at: Float => A): Unit =
      // two weights alone in their likelihoods: both normalise to zero
      val (one, shifted) = (at(1f), at(2.5f))
      assert(one === shifted, "equal states")
      assertEquals(Cogen[A].perturb(Seed(1L), one), Cogen[A].perturb(Seed(1L), shifted))
    forAll { (conway: ShelleyLedgerState[Conway], ext: ExtLedgerState) =>
      def ledger(weight: Float) =
        ext.ledgerState.withState(weighingEra(weight)(ext.ledgerState.state))
      alike(weighing(_)(conway).nes)
      alike(weighing(_)(conway))
      alike(weighingEra(_)(EraLedgerState.inEra(conway)))
      alike(ledger(_))
      alike(weight => ext.copy(ledgerState = ledger(weight)))
    }
  }

  test("two eras' states are never equal, whatever they hold") {
    val babbage = EraLedgerState.inEra(
      ShelleyLedgerState[Babbage](
        WithOrigin.Origin,
        NewEpochState.empty[Babbage](EpochNo.fromUnsigned(7), LedgerStateGen.params),
        ShelleyTransition(Word32.fromUnsigned(0)),
        ShelleyLedgerState.Layout.Node11_1(None)
      )
    )(using ShelleyBasedEra[Babbage])
    val allegra = EraLedgerState.inEra(
      ShelleyLedgerState[Allegra](
        WithOrigin.Origin,
        NewEpochState.empty[Allegra](EpochNo.fromUnsigned(7), LedgerStateGen.params),
        ShelleyTransition(Word32.fromUnsigned(0)),
        ShelleyLedgerState.Layout.Node11_1(None)
      )
    )(using ShelleyBasedEra[Allegra])
    assert(babbage =!= allegra)
    assert(babbage === babbage)
    assertEquals((babbage.era, allegra.era), (Era.Babbage, Era.Allegra))
  }
