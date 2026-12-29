// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.Monad
import cats.data.{Kleisli, StateT}
import cats.mtl.Handle.{handleForApplicativeError, handleKleisli}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.TestLedger
import xyz.kd5ujc.scarab.ledger.dijkstra.DijkstraFixture
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.ledger.state.StateAssertions.assertSame
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** The tick rules (J2.3: TICK, NEWEPOCH, EPOCH, SNAP, POOLREAP, MIR, RUPD, the translations of the
  * hard-fork combinator) on states built here: what each does at an epoch boundary, that the pots
  * of lovelace are conserved, and that a state of a hundred thousand accounts costs no stack (ADR
  * 0011: every test of width runs on a 256 KiB thread).
  *
  * The agreement of the rules with the node's own (`NodeRules`, `Epoch`) is the differential
  * harness's: `DifferentialErasSuite` on the eras capture and `PreviewDifferentialMain` on the
  * Preview chain.
  */
class TickRulesSuite extends FunSuite:
  import RewardPulserFixture.*

  // the first slot of an epoch, and a slot past the start of the rewards in it
  private def first(epoch: Int): Long = epoch.toLong * 10000
  private def late(epoch: Int): Long = first(epoch) + 5000

  private val noEra: Hfc.Transition = _ => None

  private def tick(nes: NewEpochState[Conway], slot: Long): NewEpochState[Conway] =
    Hfc
      .tick(globals, noEra)(
        EraNes.InEra(ShelleyBasedEra.SConway, nes),
        0L,
        ok(SlotNo.fromBigInt(slot))
      )
      .fold(e => fail(s"tick refused: $e"), identity) match
      case i: EraNes.InEra[e] =>
        NewEpochState
          .retype(i.era, ShelleyBasedEra.SConway)(i.nes)
          .getOrElse(fail("the tick left Conway"))

  /** Everything the ledger holds, in lovelace but the UTxO (which a tick leaves alone). */
  private def pots(nes: NewEpochState[Conway]): BigInt =
    val es = nes.es
    es.chainAccount.treasury.value + es.chainAccount.reserves.value + es.ls.utxo.fees.value +
      es.ls.utxo.deposited.value +
      CompactCoin.sum(es.ls.cert.dState.accounts.states.valuesIterator.map(_.balance)).toBigInt

  private def onSmallStack[A](body: => A): A =
    var result: Option[Either[Throwable, A]] = None
    val thread = new Thread(
      null,
      () =>
        result = Some(
          try Right(body)
          catch case t: Throwable => Left(t)
        ),
      "small",
      256 * 1024
    )
    thread.start()
    thread.join()
    result.getOrElse(fail("the thread did not finish")).fold(throw _, identity)

  test("RUPD starts without member work, pulses in the normal window, and forces after 8k/f") {
    val before = conway(5, 41, 4)
    val at = first(5) + globals.randomnessStabilisationWindow.toLong
    assertEquals(tick(before, at).ru, None)
    val started = tick(before, at + 1)
    started.ru match
      case Some(PulsingRewUpdate.Pulsing(_, p)) =>
        assertEquals(p.remaining.size, 41)
        assertEquals(p.answer, RewardAns.empty)
      case other => fail(s"not started: $other")
    val advanced = tick(started, at + 2)
    advanced.ru match
      case Some(PulsingRewUpdate.Pulsing(_, p)) => assertEquals(p.remaining.size, 38)
      case other                                => fail(s"not pulsing: $other")
    val force = at + globals.randomnessStabilisationWindow.toLong
    assert(tick(started, force).ru.exists(_.isInstanceOf[PulsingRewUpdate.Pulsing]))
    val completed = tick(advanced, force + 1)
    assertSame(
      completed.ru,
      Some(
        PulsingRewUpdate.Complete(
          Rewards
            .update(before.es, before.bprev, globals, 5)
            .fold(e => fail(s"update: $e"), identity)
        )
      )
    )
    assertSame(tick(before, force + 1).ru, completed.ru)
  }

  test("a boundary completes an unfinished reward prefix before applying it") {
    val before = conway(5, 41, 4)
    val start = first(5) + globals.randomnessStabilisationWindow.toLong + 1
    val pending = tick(tick(before, start), start + 1)
    val eager =
      Rewards.update(before.es, before.bprev, globals, 5).fold(e => fail(s"update: $e"), identity)
    val control = before.copy(ru = Some(PulsingRewUpdate.Complete(eager)))
    assertSame(tick(pending, first(6) + 10), tick(control, first(6) + 10))
  }

  test(
    "a tick inside an epoch changes nothing but the reward update, which starts after the window"
  ) {
    val before = conway(5, 20, 4)
    val early = tick(before, first(5) + 100)
    assertEquals(early, before)
    val started = tick(before, late(5))
    assert(started.ru.isDefined, "the reward update starts past 4k/f slots into the epoch")
    assertEquals(started.copy(ru = None), before)
    // once started it stays, and is not computed again
    assertSame(tick(started, late(5) + 7).ru, started.ru)
  }

  test(
    "the epoch boundary: rewards applied, snapshots rotated, blocks moved, pools redistributed"
  ) {
    val before = tick(conway(5, 20, 4), late(5))
    val after = tick(before, first(6) + 10)
    assertEquals(after.epoch, ok(EpochNo.fromBigInt(6)))
    assertEquals(after.bprev, before.bcur)
    assertEquals(after.bcur, BlocksMade.empty)
    assertEquals(after.ru, None)
    assertEquals(after.es.snapshots.set, before.es.snapshots.mark)
    assertEquals(after.es.snapshots.go, before.es.snapshots.set)
    assertEquals(after.pd, before.es.snapshots.markPoolDistr)
    // the new mark is the stake of the accounts now: output and balance, each delegated
    assertEquals(after.es.snapshots.mark.activeStake.entries.size, 20)
    assert(after.es.snapshots.mark.pools.valuesIterator.forall(_.numDelegators.toBigInt == 5))
    // the fees the update took into the rewards are not the snapshot fee of the new epoch
    assertEquals(after.es.snapshots.fee, after.es.ls.utxo.fees)
    // the pools made blocks and the accounts were given rewards
    val balances = (s: NewEpochState[Conway]) =>
      CompactCoin.sum(s.es.ls.cert.dState.accounts.states.valuesIterator.map(_.balance)).toBigInt
    assert(balances(after) > balances(before))
    assertEquals(pots(after), pots(before))
  }

  // NEWEPOCH does nothing for an epoch that is not the next one (`pure src`, cardano-ledger
  // f649f975 `Shelley/Rules/NewEpoch.hs:148`; Conway also predicts the future parameters,
  // `Conway/Rules/NewEpoch.hs:154-166`), and TICK runs once (`Tick.hs:160`).
  test("a tick over an epoch with no block runs no boundary, as the reference does") {
    val before = tick(conway(5, 20, 4), late(5))
    val after = tick(before, first(8) + 10)
    assertEquals(after.epoch, ok(EpochNo.fromBigInt(5)))
    assertEquals(after.bcur, before.bcur)
    assertEquals(after.bprev, before.bprev)
    assertEquals(after.es.snapshots, before.es.snapshots)
    assertEquals(pots(after), pots(before))
  }

  test("TICK records the slot it ticked to in the Leios layout only, the boundary keeping it") {
    // `nesLastTickSlotNo = slot` (`Shelley/Rules/Tick.hs:277-278`, cardano-ledger 2db03976); the
    // NEWEPOCH record update keeps it (`Conway/Rules/NewEpoch.hs:157-184`)
    val node11 = conway(5, 20, 4)
    assert(node11.layout.stateLayout == StateLayout.Node11_1)
    assertEquals(tick(node11, late(5)).layout, node11.layout)
    val leios = node11.copy(layout = NewEpochState.Layout.empty(StateLayout.Leios))
    assertEquals(
      tick(leios, late(5)).layout,
      NewEpochState.Layout.Leios(ok(SlotNo.fromBigInt(late(5))))
    )
    assertEquals(
      tick(tick(leios, late(5)), first(6) + 10).layout,
      NewEpochState.Layout.Leios(ok(SlotNo.fromBigInt(first(6) + 10)))
    )
  }

  test("a retiring pool is refunded to its reward account, or to the treasury if it is gone") {
    val before = conway(5, 20, 4)
    val ps = before.es.ls.cert.pState
    val retiring = ps.copy(retiring =
      Sorted.map(List(pool(0) -> ok(EpochNo.fromBigInt(6)), pool(1) -> ok(EpochNo.fromBigInt(6))))
    )
    // pool 1's reward account (credential 1) is deregistered: it is account 1 in this state, so
    // move the pool's reward account to one that is not registered
    val gone = credential(99999)
    val withGone = retiring.copy(stakePools =
      retiring.stakePools.updated(pool(1), retiring.stakePools(pool(1)).copy(accountId = gone))
    )
    val staged = before.copy(es = before.es.copy(ls = EraLedger.withPState(before.es.ls, withGone)))
    val after = tick(staged, first(6) + 10)
    val accounts = after.es.ls.cert.dState.accounts.states
    assert(!after.es.ls.cert.pState.stakePools.contains(pool(0)))
    assert(!after.es.ls.cert.pState.stakePools.contains(pool(1)))
    // pool 0 refunded to credential 0; pool 1's deposit to the treasury
    assertEquals(
      accounts(credential(0)).balance.toBigInt - staged.es.ls.cert.dState.accounts
        .states(credential(0))
        .balance
        .toBigInt >= 500000000,
      true
    )
    assert(
      after.es.chainAccount.treasury.value >=
        staged.es.chainAccount.treasury.value + 500000000
    )
    // their delegators no longer delegate
    assert(accounts.valuesIterator.forall(a => !a.pool.exists(p => p == pool(0) || p == pool(1))))
    assertEquals(
      after.es.ls.utxo.deposited.value,
      BigInt(20) * 2000000 + BigInt(2) * 500000000
    )
  }

  test("a tick over 150,000 accounts runs on a 256 KiB stack") {
    val big = conway(5, 150000, 300)
    onSmallStack {
      val started = tick(big, late(5))
      val ru = started.ru.getOrElse(fail("no reward update"))
      ru match
        case PulsingRewUpdate.Complete(u) => assert(u.rs.nonEmpty)
        case other                        => fail(s"unexpected $other")
      val after = tick(started, first(6) + 10)
      assertEquals(after.epoch, ok(EpochNo.fromBigInt(6)))
      assertEquals(after.es.snapshots.mark.activeStake.entries.size, 150000)
      assertEquals(pots(after), pots(started))
    }
  }

  /** Babbage is left at the next epoch once the definite update is to major version 9. */
  private val schedule: Hfc.Transition = p =>
    Option.when(p.era == Era.Babbage && p.update.contains(BigInt(9)))(p.epoch + 1)

  private def enterConway(from: NewEpochState[Babbage]): NewEpochState[Conway] =
    Hfc
      .tick(globals, schedule)(
        EraNes.InEra(ShelleyBasedEra.SBabbage, from),
        0L,
        ok(SlotNo.fromBigInt(first(6) + 10))
      )
      .fold(e => fail(s"refused: $e"), identity) match
      case i: EraNes.InEra[e] =>
        NewEpochState
          .retype(i.era, ShelleyBasedEra.SConway)(i.nes)
          .getOrElse(fail(s"the state is in ${EraNes.eraOf(i.era)}, not Conway"))

  test("a tick over several eras translates the state, one era at a time") {
    // a Babbage state about to enter Conway: the era schedule asks for it at the next epoch
    val nes = enterConway(babbage(conway(5, 10, 2)))
    // the accounts have no DRep and no pointer, the parameters of the next epoch are in force
    assertEquals(nes.epoch, ok(EpochNo.fromBigInt(6)))
    assertEquals(EraLedger.curPParams(nes.es.ls.utxo.gov).protocolMajor, BigInt(9))
    assertEquals(EraLedger.prevPParams(nes.es.ls.utxo.gov).protocolMajor, BigInt(8))
    assertEquals(nes.es.ls.cert.dState.accounts.states.size, 10)
    assert(nes.es.ls.cert.dState.accounts.states.valuesIterator.forall(_.drep.isEmpty))
    // the first Conway epoch is dormant: no proposals
    assertEquals(nes.es.ls.cert.vState.numDormantEpochs, EpochNo.fromUnsigned(1L))
  }

  // `extendToSlot` (ouroboros-consensus 82ecba32 `HardFork/Combinator/State.hs`) translates while
  // the slot is at or past the end of the state's era, whatever the state's own epoch
  test("a tick across an epoch with no block still translates into an era that began in it") {
    val laterConway: Hfc.Transition =
      p => Option.when(p.era == Era.Babbage && p.update.contains(BigInt(9)))(BigInt(7))
    val from = EraNes.InEra(ShelleyBasedEra.SBabbage, babbage(conway(5, 10, 2)))
    val after = Hfc
      .tick(globals, laterConway)(from, 0L, ok(SlotNo.fromBigInt(first(8) + 10)))
      .fold(e => fail(s"refused: $e"), identity)
    assertEquals(after.toEra, Era.Conway)
    assertEquals(after.epoch, ok(EpochNo.fromBigInt(5)))
  }

  // Byron's hand-over gives a Shelley state of the epoch it enters, and `extendToSlot` asks that
  // state too whether its era has ended (`whenExtend` compares slots only)
  test("a tick within the state's epoch still translates into an era that starts in it") {
    val conwayAt5: Hfc.Transition = p => Option.when(p.era == Era.Babbage)(BigInt(5))
    val from = EraNes.InEra(ShelleyBasedEra.SBabbage, babbage(conway(5, 10, 2)))
    val after = Hfc
      .tick(globals, conwayAt5)(from, 0L, ok(SlotNo.fromBigInt(first(5) + 10)))
      .fold(e => fail(s"refused: $e"), identity)
    assertEquals(after.toEra, Era.Conway)
    assertEquals(after.epoch, ok(EpochNo.fromBigInt(5)))
  }

  test("the tick asks the transition of the state before it, with the counter it is given") {
    val enough: Hfc.Transition =
      p =>
        Option.when(p.era == Era.Babbage && p.update.contains(BigInt(9)) && p.afterVoting >= 3)(
          p.epoch + 1
        )
    val from = EraNes.InEra(ShelleyBasedEra.SBabbage, babbage(conway(5, 10, 2)))
    // the definite update only, of the state before the tick
    assertEquals(Hfc.pending(from, 2L), Hfc.Pending(Era.Babbage, 5, Some(9), 2L))
    val slot = ok(SlotNo.fromBigInt(first(6) + 10))
    val short = Hfc.tick(globals, enough)(from, 2L, slot).fold(e => fail(s"refused: $e"), identity)
    assertEquals(short.toEra, Era.Babbage)
    val enteredAt =
      Hfc.tick(globals, enough)(from, 3L, slot).fold(e => fail(s"refused: $e"), identity)
    assertEquals(enteredAt.toEra, Era.Conway)
  }

  test(
    "a transition out of Conway translates into Dijkstra, whose EPOCH refuses a state of the 11.1 layout; without a Dijkstra genesis it is refused"
  ) {
    val leaveConway: Hfc.Transition = p => Option.when(p.era == Era.Conway)(BigInt(7))
    val from = EraNes.InEra(ShelleyBasedEra.SConway, enterConway(babbage(conway(5, 10, 2))))
    val withGenesis =
      globals.copy(ledger = globals.ledger.copy(dijkstra = Some(DijkstraFixture.genesis)))
    // the state is of epoch 6: a slot of epoch 7 crosses its boundary in Dijkstra, one of epoch 8
    // does not (NEWEPOCH moves only to the next epoch); the state is of the 11.1 layout, whose
    // Dijkstra state is not held, so Dijkstra's SNAP refuses it
    assertEquals(
      Hfc
        .tick(withGenesis, leaveConway)(from, 0L, ok(SlotNo.fromBigInt(first(7) + 10)))
        .map(_.toEra),
      Left(TickFailure.NotYet(xyz.kd5ujc.scarab.protocol.DijkstraNotYet.LedgerState))
    )
    assertEquals(
      Hfc
        .tick(withGenesis, leaveConway)(from, 0L, ok(SlotNo.fromBigInt(first(8) + 10)))
        .map(_.toEra),
      Right(Era.Dijkstra)
    )
    assertEquals(
      Hfc.tick(globals, leaveConway)(from, 0L, ok(SlotNo.fromBigInt(first(8) + 10))).map(_.toEra),
      Left(TickFailure.NoDijkstraGenesis)
    )
  }

  test("the translation into Conway of 150,000 accounts runs on a 256 KiB stack") {
    val big = babbage(conway(5, 150000, 300))
    onSmallStack {
      val nes = enterConway(big)
      assertEquals(nes.es.ls.cert.dState.accounts.states.size, 150000)
      assertEquals(nes.es.snapshots.mark.activeStake.entries.size, 150000)
    }
  }

  test(
    "Shelley to Allegra removes the stashed AVVM outputs from the UTxO and returns them to the reserves"
  ) {
    import xyz.kd5ujc.scarab.ledger as node
    def output(n: Int, lovelace: BigInt): (node.TxIn, node.TxOut) =
      val address = node.Address
        .decode(Bytes.fromArray(0x61.toByte +: Array.fill[Byte](28)(n.toByte)))
        .fold(e => fail(e.toString), identity)
      node.TxIn(bytes(n, 32), BigInt(0)) -> TestLedger.out(address, lovelace)
    val redeem = Vector(output(1, 1000), output(2, 2500))
    val kept = output(3, 7)
    val shelley = NewEpochState.empty[Shelley](ok(EpochNo.fromBigInt(3)), TestLedger.params(2))
    val before = shelley.copy(
      es = shelley.es.copy(
        chainAccount = ChainAccountState(coin(0), coin(1000000)),
        ls = shelley.es.ls.copy[Shelley](utxo =
          shelley.es.ls.utxo.copy(utxo = UtxoTables(node.Utxo.fromMap((redeem :+ kept).toMap)))
        )
      ),
      avvm = UtxoTables(node.Utxo.fromMap(redeem.toMap))
    )
    val after = Translate.shelleyToAllegra(before).fold(e => fail(s"refused: $e"), identity)
    assertEquals(after.es.chainAccount.reserves, coin(1000000 + 3500))
    assertEquals(after.es.ls.utxo.utxo.utxo.toMap, Map(kept))
    assertEquals(after.avvm, ())
  }

  test(
    "into Conway, a genesis deposit outside Word64 leaves the vocabulary, as compactCoinOrError aborts"
  ) {
    val babbage = NativeRules.stateIn[Babbage](7, Vector.empty)
    val word64Max = BigInt(2).pow(64) - 1
    def conway(govActionDeposit: BigInt, drepDeposit: BigInt): Globals =
      val g = NativeRules.globals(NativeRules.ledgerGlobals)
      val params = xyz.kd5ujc.scarab.ledger.ConwayParams(
        drepDeposit,
        20,
        govActionDeposit,
        10,
        xyz.kd5ujc.scarab.codec.Rational(0)
      )
      g.copy(ledger = g.ledger.copy(conway = Some(params)))
    def outcome(g: Globals): Either[TickFailure, Unit] =
      Translate.babbageToConway(g, babbage).map(_ => ())
    assertEquals(outcome(conway(word64Max, word64Max)), Right(()))
    for (gov, drep) <- List(
        (word64Max + 1, BigInt(0)),
        (BigInt(0), word64Max + 1),
        (BigInt(-1), BigInt(0))
      )
    do
      assert(
        outcome(conway(gov, drep)).left.exists(_.isInstanceOf[TickFailure.Vocab]),
        s"$gov $drep"
      )
  }

  test("the hand-over from Byron: the UTxO without the empty outputs, the redeem outputs stashed") {
    import xyz.kd5ujc.scarab.ledger as node
    import xyz.kd5ujc.scarab.ledger.byron.{ByronAddress, ByronOut}
    val params = TestLedger.params(2)
    def in(n: Int) = node.TxIn(bytes(n, 32), BigInt(0))
    val key = Bytes.fromArray(Array.fill[Byte](32)(5))
    val redeem = ByronOut(ByronAddress.redeem(key, None), 3000)
    val ordinary = ByronOut(
      ByronAddress.make(ByronAddress.VerKey, Bytes.fromArray(Array.fill[Byte](64)(9)), None),
      500
    )
    val empty = ByronOut(ordinary.address, 0)
    val delegate = node.GenDelegPair(bytes(1, 28), bytes(2, 32))
    val context = FromByron(Map(bytes(7, 28) -> delegate), params, Supply)
    val nes = Handover
      .toShelley(
        context,
        ok(EpochNo.fromBigInt(1)),
        Map(in(1) -> redeem, in(2) -> ordinary, in(3) -> empty),
        StateLayout.Node11_1
      )
      .fold(e => fail(s"refused: $e"), identity)
    assertEquals(nes.epoch, ok(EpochNo.fromBigInt(1)))
    assertEquals(nes.es.ls.utxo.utxo.utxo.keys.toSet, Set(in(1), in(2)))
    assertEquals(nes.avvm.utxo.keys.toSet, Set(in(1)))
    assertEquals(nes.es.chainAccount.reserves, coin(Supply - 3500))
    assertEquals(nes.es.chainAccount.treasury, coin(0))
    assertEquals(nes.es.ls.cert.dState.genDelegs.size, 1)
    assertEquals(nes.es.ls.cert.dState.accounts.states.size, 0)
    assertEquals(nes.es.snapshots, SnapShots.empty)
    // the parameters are the Shelley genesis': the cost per UTxO word is Alonzo's
    assertEquals(EraLedger.curPParams(nes.es.ls.utxo.gov).coinsPerUTxOWord, BigInt(0))
    assertEquals(nes.ru, None)
  }

  /** A Conway state whose snapshots are in the Leios layout: the mark of a boundary already ticked,
    * its pools given `key`, and the committee metadata the mark was taken with.
    */
  private def leios(key: PoolBlsKey, size: Int): NewEpochState[Conway] =
    val ticked = tick(conway(5, 10, 2), first(6) + 10)
    val s = ticked.es.snapshots
    val mark = s.mark.copy(pools =
      Sorted.map(s.mark.pools.iterator.map((id, p) => id -> p.copy(blsKey = key)))
    )
    val layout = SnapShots.Layout.Leios(ok(EpochNo.fromBigInt(6)), size, 10, LeiosCommittee.empty)
    ticked.copy(es = ticked.es.copy(snapshots = s.copy(mark = mark, layout = layout)))

  test("SNAP in the Leios layout stamps the mark's epoch and seats the old mark's committee") {
    val before = leios(PoolBlsKey.Leios(None), 2)
    val old = before.es.snapshots
    val layout = old.layout match
      case l: SnapShots.Layout.Leios => l
      case other                     => fail(s"not the Leios layout: $other")
    val committee =
      LeiosCommitteeSelection.ofMark(old.mark, layout).fold(e => fail(e.toString), identity)
    assertEquals(committee.seats.size, 2)
    assert(committee.seats.forall(_.verificationKey.isEmpty), "the pools have no voting key")
    val after = tick(before, first(7) + 10).es.snapshots
    assertEquals(after.set, old.mark)
    assertEquals(after.go, old.set)
    // before Dijkstra the new mark is taken with a committee size and key age of zero
    // (`Shelley/Rules/Snap.hs:84-86`, cardano-ledger 9df9f98c)
    assertEquals(after.layout, SnapShots.Layout.Leios(ok(EpochNo.fromBigInt(7)), 0, 0, committee))
  }

  test("SNAP in the Leios layout stops on a seated pool of the 11.1 layout, seating none") {
    val before = leios(PoolBlsKey.Node11_1, 1)
    val result = Hfc.tick(globals, noEra)(
      EraNes.InEra(ShelleyBasedEra.SConway, before),
      0L,
      ok(SlotNo.fromBigInt(first(7) + 10))
    )
    assert(
      result match
        case Left(TickFailure.LeiosCommittee(LeiosCommitteeError.LayoutMismatch(_))) => true
        case _                                                                       => false,
      s"expected a layout mismatch, got $result"
    )
  }

  test("only the future parameters that are certain are adopted at the boundary") {
    val before = conway(5, 10, 2)
    val next = TestLedger.params(10).copy(maxTxSize = 20000)
    def withFuture(f: FuturePParams): NewEpochState[Conway] =
      before.copy(es =
        before.es.copy(ls =
          before.es.ls.copy[Conway](utxo =
            before.es.ls.utxo.copy(gov = before.es.ls.utxo.gov.copy(futurePParams = f))
          )
        )
      )
    def maxTx(nes: NewEpochState[Conway]) = nes.es.ls.utxo.gov.curPParams.maxTxSize
    val certain = tick(withFuture(FuturePParams.DefinitePParamsUpdate(next)), first(6) + 10)
    assertEquals(maxTx(certain), BigInt(20000))
    assertEquals(
      certain.es.ls.utxo.gov.prevPParams.maxTxSize,
      before.es.ls.utxo.gov.curPParams.maxTxSize
    )
    // a `Potential` update is solidified by a tick past the point of no return of its epoch
    val solid = tick(withFuture(FuturePParams.PotentialPParamsUpdate(Some(next))), first(6) - 100)
    assertEquals(
      solid.es.ls.utxo.gov.futurePParams,
      FuturePParams.DefinitePParamsUpdate(next)
    )
    assertEquals(maxTx(tick(solid, first(6) + 10)), BigInt(20000))
    // one that was not is not adopted: no block fell in the last two stability windows
    val unsure = tick(withFuture(FuturePParams.PotentialPParamsUpdate(Some(next))), first(6) + 10)
    assertEquals(maxTx(unsure), before.es.ls.utxo.gov.curPParams.maxTxSize)
  }

  test(
    "the rule is its own: RuleT and the reference stack (Kleisli over StateT over Either) agree"
  ) {
    // the interpreter is not part of the rule (design 2.2): Haskell's `ReaderT Globals` over
    // `StateT` over `Either` runs the same algebra
    type R[A] = Either[TickFailure, A]
    type S[A] = StateT[R, NewEpochState[Conway], A]
    type M[A] = Kleisli[S, Globals, A]
    given Monad[M] = Kleisli.catsDataMonadForKleisli[S, Globals]
    val start = conway(5, 30, 3)
    List(first(5) + 100, late(5), first(6) + 10).foldLeft(start) { (before, slot) =>
      val at = ok(SlotNo.fromBigInt(slot))
      val onRuleT = Sts(Tick.sts[Conway])(globals, (), before, at)
      val onStack = Tick
        .sts[Conway]
        .transition[M]((), at)(using summon, summon, summon, summon)
        .run(globals)
        .run(before)
        .map(_._1)
      val after = onRuleT.getOrElse(fail("refused"))
      assertSame(after, onStack.getOrElse(fail("refused on the stack")))
      after
    }
  }

  test("Tick and the reference stack preserve a signed pot after a balanced reward update") {
    type R[A] = Either[TickFailure, A]
    type S[A] = StateT[R, NewEpochState[Conway], A]
    type M[A] = Kleisli[S, Globals, A]
    given Monad[M] = Kleisli.catsDataMonadForKleisli[S, Globals]
    val before = conway(5, 30, 3)
    val update =
      RewardUpdate.empty.copy(
        deltaT = DeltaCoin(-before.es.chainAccount.treasury.value - 1),
        deltaR = DeltaCoin(before.es.chainAccount.treasury.value + 1)
      )
    val from = before.copy(ru = Some(PulsingRewUpdate.Complete(update)))
    val slot = ok(SlotNo.fromBigInt(first(6)))
    val rule = Tick.sts[Conway]
    val onRuleT = Sts(rule)(globals, (), from, slot)
    val onStack = rule
      .transition[M]((), slot)(using summon, summon, summon, summon)
      .run(globals)
      .run(from)
      .map(_._1)
    assertEquals(onRuleT.map(_.es.chainAccount.treasury.value), Right(BigInt(-1)))
    assertEquals(onRuleT, onStack)
  }

  test(
    "MIR pays the registered accounts when both pots can pay, and clears the rewards either way"
  ) {
    val before = conway(5, 4, 2)
    val ls = before.es.ls
    def withMir(reserves: BigInt, deltaR: BigInt): NewEpochState[Conway] =
      val ir = InstantaneousRewards(
        Sorted.map(List(credential(0) -> coin(reserves), credential(77777) -> coin(1))),
        Sorted.empty,
        DeltaCoin(deltaR),
        DeltaCoin(0)
      )
      before.copy(es = before.es.copy(ls = EraLedger.withIRewards(ls, ir)))
    // Conway has no MIR rule; the Shelley rule is the same function over any era's state
    def mir(nes: NewEpochState[Conway]): EpochState[Conway] =
      Mir.step(nes.es).fold(e => fail(s"mir: $e"), identity)
    val paid = mir(withMir(1000, 0))
    assertEquals(
      paid.ls.cert.dState.accounts.states(credential(0)).balance.toBigInt,
      BigInt(1001000)
    )
    assertEquals(paid.chainAccount.reserves.value, before.es.chainAccount.reserves.value - 1000)
    assertEquals(paid.ls.cert.dState.iRewards.reserves.size, 0)
    // more than the reserves hold: nothing is paid, the request is cleared
    val tooMuch = mir(withMir(Supply, 0))
    assertEquals(tooMuch.chainAccount, before.es.chainAccount)
    assertEquals(tooMuch.ls.cert.dState.accounts, before.es.ls.cert.dState.accounts)
    assertEquals(tooMuch.ls.cert.dState.iRewards.reserves.size, 0)
  }
