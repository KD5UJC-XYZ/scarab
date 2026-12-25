// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.state

import cats.Order
import cats.kernel.laws.discipline.EqTests
import cats.syntax.all.*
import monocle.law.discipline.LensTests
import munit.DisciplineSuite
import org.scalacheck.{Arbitrary, Cogen, Gen}
import org.scalacheck.rng.Seed
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger as flat
import xyz.kd5ujc.scarab.ledger.era.Proposals
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayProposals
import xyz.kd5ujc.scarab.ledger.state.Credential.{KeyHashObj, ScriptHashObj}
import xyz.kd5ujc.scarab.ledger.state.LedgerStateGen.{*, given}
import xyz.kd5ujc.scarab.ledger.state.VocabularyGen.{*, given}

/** The ledger tree: instances, the order of its maps, and the lenses (Monocle laws). */
class LedgerStateSuite extends DisciplineSuite:
  given Cogen[PState] = cogenHash
  given conwayLedgerCogen: Cogen[LedgerState[Conway]] =
    Canonical.cogen(ConwayLedgerState.proposals)()
  given babbageLedgerCogen: Cogen[LedgerState[Babbage]] = cogenHash
  given Cogen[UTxOState[Conway]] =
    Canonical.cogen(UTxOState.gov[Conway].andThen(ConwayGovState.proposals))()
  given Cogen[VState] = cogenHash
  given Cogen[ConwayAccounts] = cogenHash
  given Cogen[ConwayGovState] = Canonical.cogen(ConwayGovState.proposals)()
  given Cogen[FuturePParams] = cogenHash
  given Cogen[StakePoolState] = cogenHash
  given poolsCogen: Cogen[SortedMap[KeyHash[StakePool], StakePoolState]] = cogenHash
  given drepsCogen: Cogen[SortedMap[Credential[DRepRole], DRepState]] = cogenHash
  given Cogen[ConwayCertState] = cogenHash
  given Cogen[Proposals[Conway]] = cogenHash.contramap(ConwayProposals.toStored)
  given Cogen[Coin] = cogenHash
  given Cogen[CompactCoin] = cogenHash
  given Arbitrary[Proposals[Conway]] =
    Arbitrary(
      Gen.oneOf(ConwayProposals.empty, withdrawing(Vector(1, 2)), withdrawing(Vector(2, 1)))
    )

  private def account(n: Int): flat.RewardAccount =
    flat.RewardAccount(0, flat.Credential.Key(Bytes.fromArray(Array.fill(28)(n.toByte))))

  /** Conway's proposals of one treasury withdrawal from the accounts `order`, in that order: the
    * era's action holds them sorted, the flat proposal it was read from as they were written.
    */
  private def withdrawing(order: Vector[Int]): Proposals[Conway] =
    flat.StoredProposals.typed(
      Vector(
        flat.GovActionState(
          flat.GovActionId(Bytes.fromArray(Array.fill(32)(7.toByte)), 0),
          Map.empty,
          Map.empty,
          Map.empty,
          flat.Proposal(
            0,
            account(9),
            flat.GovAction.TreasuryWithdrawals(order.map(n => account(n) -> BigInt(n)), None)
          ),
          1,
          7
        )
      )
    )

  test("the cogen of a state does not see in what order its cost models were put in their map") {
    val models = Vector(0 -> Vector(BigInt(1)), 1 -> Vector(BigInt(2)))
    def governed(costModels: Map[Int, Vector[BigInt]]): ConwayGovState =
      conwayGov.copy(curPParams = params.copy(costModels = costModels))
    val (built, reversed) = (governed(models.toMap), governed(models.reverse.toMap))
    def seen(cogen: Cogen[ConwayGovState]): (Seed, Seed) =
      (cogen.perturb(Seed(1L), built), cogen.perturb(Seed(1L), reversed))
    assert(built === reversed, "equal states")
    val (one, other) = seen(Cogen[ConwayGovState])
    assertEquals(one, other)
    // the control: the rendering tells the two apart, which `antiSymmetryEq` does not allow
    val (shown, shownOther) = seen(cogenShow)
    assertNotEquals(shown, shownOther)
    assertNotEquals(Cogen[ConwayGovState].perturb(Seed(1L), governed(Map(models.head))), one)
  }

  test("the cogen of Conway's proposals sees the record that is compared, not the graph over it") {
    def id(n: Int) = flat.GovActionId(Bytes.fromArray(Array.fill(32)(n.toByte)), 0)
    def fork(n: Int, parent: Option[flat.GovActionId]) =
      val proposal = flat.Proposal(0, account(9), flat.GovAction.HardFork(parent, 10, 0))
      ConwayProposals
        .action(flat.GovActionState(id(n), Map.empty, Map.empty, Map.empty, proposal, 1, 7))
        .fold(e => fail(s"the action does not read: $e"), identity)
    def added(ps: Proposals[Conway], n: Int, parent: Option[flat.GovActionId]) =
      Proposals.proposalsAddAction(fork(n, parent), ps).getOrElse(fail(s"action $n is not added"))
    // a root action, its child, and the root action again: its place in the graph loses the child
    val once = added(added(ConwayProposals.empty, 1, None), 2, Some(id(1)))
    val again = added(once, 1, None)
    assert(once === again, "the same record")
    assertNotEquals(once, again, "another graph")
    def seen[A: Cogen](a: A): Seed = Cogen[A].perturb(Seed(1L), a)
    def held(ps: Proposals[Conway]): ConwayGovState = conwayGov.copy(proposals = ps)
    assertEquals(seen(once), seen(again))
    assertEquals(seen(held(once)), seen(held(again)))
    // two records whose typed actions have one hash
    val (a, b) = (withdrawing(Vector(1, 2)), withdrawing(Vector(2, 1)))
    assertNotEquals(seen(a), seen(b))
    assertNotEquals(seen(held(a)), seen(held(b)))
  }

  // instances of the era-generic composites, by the witness
  checkAll("Eq[LedgerState[Conway]]", EqTests[LedgerState[Conway]].eqv)
  checkAll("Eq[LedgerState[Babbage]]", EqTests[LedgerState[Babbage]].eqv)
  checkAll("Eq[ConwayGovState]", EqTests[ConwayGovState].eqv)

  // one lens of each shape: a field, a composed path, an era-generic path by the witness
  checkAll("PState.stakePools", LensTests(PState.stakePools))
  checkAll("StakePoolState.deposit", LensTests(StakePoolState.deposit))
  checkAll("ConwayCertState.vState", LensTests(ConwayCertState.vState))
  checkAll("ConwayLedgerState.pools", LensTests(ConwayLedgerState.pools))
  checkAll("ConwayLedgerState.dreps", LensTests(ConwayLedgerState.dreps))
  checkAll("ConwayLedgerState.accounts", LensTests(ConwayLedgerState.accounts))
  checkAll("ConwayLedgerState.gov", LensTests(ConwayLedgerState.gov))
  checkAll("ConwayLedgerState.proposals", LensTests(ConwayLedgerState.proposals))
  checkAll("LedgerState.pState[Conway]", LensTests(LedgerState.pState[Conway]))
  checkAll("LedgerState.pState[Babbage]", LensTests(LedgerState.pState[Babbage]))
  checkAll("UTxOState.fees", LensTests(UTxOState.fees[Conway]))

  private def keyOf(b: Int): KeyHash[Staking] =
    KeyHash
      .fromBytes[Staking](xyz.kd5ujc.scarab.codec.Bytes.fromArray(Array.fill(28)(b.toByte)))
      .toOption
      .get
  private def scriptOf(b: Int): ScriptHash =
    ScriptHash
      .fromBytes(xyz.kd5ujc.scarab.codec.Bytes.fromArray(Array.fill(28)(b.toByte)))
      .toOption
      .get

  test("a SortedMap of credentials iterates in the Haskell order: scripts first, then by hash") {
    val creds: List[Credential[Staking]] =
      List(
        KeyHashObj(keyOf(0x01)),
        ScriptHashObj(scriptOf(0xff)),
        KeyHashObj(keyOf(0x80)),
        ScriptHashObj(scriptOf(0x00))
      )
    val m = Sorted.map(creds.map(_ -> ()))
    assertEquals(
      m.keys.toList,
      List(
        ScriptHashObj(scriptOf(0x00)),
        ScriptHashObj(scriptOf(0xff)),
        KeyHashObj(keyOf(0x01)),
        KeyHashObj(keyOf(0x80))
      )
    )
  }

  test("a SortedMap of pointers iterates by slot, transaction index, certificate index") {
    import xyz.kd5ujc.scarab.ledger.Ptr
    val m = Sorted.map(List(Ptr(2, 0, 0), Ptr(1, 5, 0), Ptr(1, 0, 9), Ptr(1, 0, 1)).map(_ -> ()))
    assertEquals(m.keys.toList, List(Ptr(1, 0, 1), Ptr(1, 0, 9), Ptr(1, 5, 0), Ptr(2, 0, 0)))
  }

  test("FutureGenDeleg orders by slot first, unsigned") {
    val g = KeyHash
      .fromBytes[Genesis](xyz.kd5ujc.scarab.codec.Bytes.fromArray(Array.fill(28)(0.toByte)))
      .toOption
      .get
    val early = FutureGenDeleg(SlotNo.fromUnsigned(5L), g)
    val late = FutureGenDeleg(SlotNo.fromUnsigned(-1L), g)
    assert(Order[FutureGenDeleg].lt(early, late))
  }

  test("equal ledger states are equal and differ in any field") {
    val a = LedgerState[Conway](
      conwayCert,
      UTxOState[Conway](
        UtxoTables(xyz.kd5ujc.scarab.ledger.Utxo.empty),
        Coin.zero,
        Coin.zero,
        conwayGov,
        conwayInstant,
        Coin.zero
      ),
      None
    )
    val fees = Coin(BigInt(1))
    assert(a === a)
    assert(a =!= LedgerState.utxo[Conway].andThen(UTxOState.fees[Conway]).replace(fees)(a))
  }

  test("Conway's proposals compare and differ as the flat record of them did") {
    val (a, b) = (withdrawing(Vector(1, 2)), withdrawing(Vector(2, 1)))
    assert(a === withdrawing(Vector(1, 2)), "the same withdrawals in the same order")
    assert(a =!= b, "the same withdrawals in another order: their flat proposals differ")
    assertEquals(Diff[Proposals[Conway]].diff(a, a), None, "no difference with itself")
    assertEquals(
      Diff[ConwayGovState]
        .diff(conwayGov.copy(proposals = a), conwayGov.copy(proposals = b))
        .map(_.path),
      Some(Path(Vector(Step.Field("proposals")))),
      "the governance state's difference, in its proposals"
    )
  }

  test("the future parameters of a prediction") {
    assertEquals(FuturePParams.NoPParamsUpdate.nextParams, None)
    assertEquals(FuturePParams.DefinitePParamsUpdate(params).nextParams, Some(params))
    assertEquals(FuturePParams.PotentialPParamsUpdate(None).nextParams, None)
    assertEquals(FuturePParams.PotentialPParamsUpdate(Some(params)).nextParams, Some(params))
  }
