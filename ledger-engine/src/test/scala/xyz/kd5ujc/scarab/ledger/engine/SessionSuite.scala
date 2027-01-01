// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import cats.data.NonEmptyVector
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.{ByronSpan, Horizon, TestGeometry, TestLedger, Utxo}
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Babbage,
  Build,
  Conway,
  EraTag,
  NewEpochState,
  Shelley,
  ShelleyBasedEra,
  UtxoTables,
  Word64
}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild, StateLayout}

/** What [[Session.at]] refuses: a state, a slot and a context that are not one point. */
class SessionSuite extends FunSuite:
  import EngineKit.*

  private val conway: NewEpochState[Conway] = state[Conway](9, Map.empty)

  private def at(
      slot: BigInt,
      context: LedgerContext = context
  ): Either[SessionError, (Era, BigInt)] =
    Session
      .at(EngineEra.InConway, conway, slotNo(slot), context)
      .map(s => s.era -> s.slot.toBigInt)

  private def geometry(
      f: xyz.kd5ujc.scarab.ledger.EpochGeometry => xyz.kd5ujc.scarab.ledger.EpochGeometry
  ): LedgerContext =
    context.copy(globals = context.globals.copy(geometry = f(context.globals.geometry)))

  private def oneEra(f: Horizon.Era => Horizon.Era): LedgerContext =
    context.copy(history = Horizon(history.layout, NonEmptyVector.one(f(history.eras.head))))

  test("the slots of the state's epoch, and no other") {
    assertEquals(at(1000), Right(Era.Conway -> BigInt(1000)))
    assertEquals(at(1099), Right(Era.Conway -> BigInt(1099)))
    assertEquals(at(999), Left(SessionError.OtherEpoch(slotNo(999), conway.epoch, 9)))
    assertEquals(at(1100), Left(SessionError.OtherEpoch(slotNo(1100), conway.epoch, 11)))
  }

  test("a slot the history does not cover") {
    val ended = oneEra(e => e.copy(end = Some(e.params.boundAt(e.start, 10))))
    assertEquals(at(1000, ended), Left(SessionError.OutsideHistory(slotNo(1000))))
    val through = oneEra(e => e.copy(end = Some(e.params.boundAt(e.start, 11))))
    assertEquals(at(1099, through), Right(Era.Conway -> BigInt(1099)))
  }

  test("a history that places the slot in another epoch") {
    val halved = oneEra(e => e.copy(params = e.params.copy(epochSize = 50)))
    assertEquals(
      at(1000, halved),
      Left(SessionError.HistoryDisagrees(slotNo(1000), conway.epoch, 20))
    )
  }

  test("a stability window whose double is past 64 bits") {
    def window(slots: BigInt) = geometry(
      _.copy(
        securityParam = TestGeometry.k(1),
        activeSlotsCoeff = TestGeometry.f(Rational(3, slots))
      )
    )
    val half = BigInt(2).pow(63)
    def babbage(slots: BigInt) =
      Session
        .at(EngineEra.InBabbage, state[Babbage](8, Map.empty), slotNo(1000), window(slots))
        .map(_.era)
    assertEquals(babbage(half), Left(SessionError.StabilityWindow(half)))
    assertEquals(babbage(half - 1), Right(Era.Babbage))
    // Conway has no PPUP
    assertEquals(at(1000, window(half)), Right(Era.Conway -> BigInt(1000)))
  }

  /** `slot` in `epoch` of a chain of one era, whose epochs have `epochLength` slots and whose
    * stability window is 3.
    */
  private def atEpochsOf[E <: EraTag: ShelleyBasedEra](
      era: EngineEra[E],
      major: Int
  )(
      epochLength: BigInt,
      epoch: Long,
      slot: BigInt
  ): Either[SessionError, (Era, BigInt)] =
    val long = context.globals.geometry.copy(
      epochLength = Word64.fromUnsigned(epochLength.toLong),
      securityParam = TestGeometry.k(1),
      activeSlotsCoeff = TestGeometry.f(Rational(1))
    )
    assertEquals(long.stabilityWindow.toBigInt, BigInt(3))
    Session
      .at(
        era,
        Build.nes[E](epoch, TestLedger.params(major)),
        slotNo(slot),
        context.copy(
          globals = context.globals.copy(geometry = long),
          history = oneEra(e => e.copy(params = e.params.copy(epochSize = epochLength))).history
        )
      )
      .map(s => s.era -> s.slot.toBigInt)

  /** A session of `era` in an epoch 0 of 100 slots by the geometry, with a history of one era that
    * has epochs of `inHistory` slots and ends with epoch 0.
    */
  private def inFirstEpoch[E <: EraTag: ShelleyBasedEra](
      era: EngineEra[E],
      major: Int,
      slot: BigInt,
      inHistory: BigInt
  ): Either[SessionError, (Era, BigInt)] =
    val ended = oneEra { e =>
      val params = e.params.copy(epochSize = inHistory)
      e.copy(end = Some(params.boundAt(e.start, 1)), params = params)
    }
    Session
      .at(era, Build.nes[E](0, TestLedger.params(major)), slotNo(slot), ended)
      .map(s => s.era -> s.slot.toBigInt)

  test("a history whose next epoch starts at another slot than the geometry's") {
    val epoch = Build.nes[Shelley](0, TestLedger.params(2)).epoch
    def differs(inHistory: BigInt) =
      Left(SessionError.NextEpochDisagrees(epoch, 100, inHistory))
    assertEquals(inFirstEpoch(EngineEra.InShelley, 2, 95, 120), differs(120))
    assertEquals(inFirstEpoch(EngineEra.InConway, 9, 95, 120), differs(120))
    assertEquals(inFirstEpoch(EngineEra.InShelley, 2, 95, 99), differs(99))
    // the next epoch starts at the slot the forecast ends at, which it does not cover
    assertEquals(inFirstEpoch(EngineEra.InShelley, 2, 95, 100), Right(Era.Shelley -> BigInt(95)))
    assertEquals(inFirstEpoch(EngineEra.InShelley, 2, 99, 100), Right(Era.Shelley -> BigInt(99)))
  }

  test("a history whose Peras rounds have no length, or a number the reference does not hold") {
    def rounds(length: BigInt) =
      at(1000, oneEra(e => e.copy(params = e.params.copy(perasRoundLength = Some(length)))))
    Vector(BigInt(0), BigInt(-1), BigInt(2).pow(64))
      .foreach(n => assertEquals(rounds(n), Left(SessionError.PerasRoundLength(n))))

    def next(round: BigInt) = at(
      1000,
      oneEra(e =>
        e.copy(
          start = e.start.copy(nextPerasRound = round),
          end = e.end.map(_.copy(nextPerasRound = round))
        )
      )
    )
    assertEquals(next(BigInt(2).pow(64) - 1), at(1000))
    Vector(BigInt(-1), BigInt(2).pow(64))
      .foreach(n => assertEquals(next(n), Left(SessionError.PerasRound(n))))
  }

  test("a history with a bound past 64 bits") {
    val n = BigInt(2).pow(64)

    /** The forecast at the tip `n - 22`, in epoch 0 of `epochLength` slots, with a safe zone of 15:
      * it ends at the first epoch boundary at or after `n - 6`.
      */
    def forecast(epochLength: BigInt): Either[SessionError, (Era, BigInt)] =
      val params = history.eras.head.params.copy(epochSize = epochLength, safeZone = 15)
      val tip = Horizon.Transition.Unknown(Some(n - 22))
      Session
        .at(
          EngineEra.InBabbage,
          Build.nes[Babbage](0, TestLedger.params(8)),
          slotNo(n - 22),
          context.copy(
            globals = context.globals.copy(geometry =
              context.globals.geometry.copy(epochLength = Word64.fromUnsigned(epochLength.toLong))
            ),
            history = Horizon.single(history.layout, params).at(tip)
          )
        )
        .map(s => s.era -> s.slot.toBigInt)
    assertEquals(forecast(n - 10), Left(SessionError.HistoryBound(n * 2 - 20, 2)))
    assertEquals(forecast(n - 1), Right(Era.Babbage -> (n - 22)))

    val start = history.eras.head.start
    def ending(slot: BigInt, epoch: BigInt) =
      at(1000, oneEra(_.copy(end = Some(start.copy(slot = slot, epoch = epoch)))))
    assertEquals(ending(n, 11), Left(SessionError.HistoryBound(n, 11)))
    assertEquals(ending(n - 1, n), Left(SessionError.HistoryBound(n - 1, n)))
    // the last epoch boundary of the era there is
    val last = (n - 1) / 100
    assertEquals(
      at(1000, oneEra(e => e.copy(end = Some(e.params.boundAt(e.start, last))))),
      Right(Era.Conway -> BigInt(1000))
    )
  }

  test("a history whose bounds contradict its own parameters, or one another") {
    val era = history.eras.head
    def ending(f: Horizon.Edge => Horizon.Edge) =
      val end = f(era.params.boundAt(era.start, 11))
      at(1000, oneEra(_.copy(end = Some(end)))) -> Left(SessionError.HistoryEnd(era.start, end))
    for f <- Vector[Horizon.Edge => Horizon.Edge](
        e => e.copy(slot = 1050),
        e => e.copy(timePs = e.timePs + 1),
        e => e.copy(epoch = 12)
      )
    do
      val (found, expected) = ending(f)
      assertEquals(found, expected)
    val before = era.start.copy(slot = 0, epoch = 0)
    val later = era.params.boundAt(era.start, 2)
    assertEquals(
      at(1000, oneEra(_.copy(start = later, end = Some(before)))),
      Left(SessionError.HistoryEnd(later, before))
    )

    val five = era.params.boundAt(era.start, 5)
    def two(end: Option[Horizon.Edge], start: Horizon.Edge) = at(
      1000,
      context.copy(history =
        Horizon(
          history.layout,
          NonEmptyVector.of(era.copy(end = end), Horizon.Era(start, None, era.params))
        )
      )
    )
    assertEquals(two(Some(five), five), Right(Era.Conway -> BigInt(1000)))
    val six = era.params.boundAt(era.start, 6)
    assertEquals(two(Some(five), six), Left(SessionError.HistoryGap(Some(five), six)))
    assertEquals(two(None, five), Left(SessionError.HistoryGap(None, five)))
  }

  test("the history of a chain that skips to Conway, whose past eras end where they start") {
    // as a node of the reference reports it in `conway-past-horizon` of
    // fixtures/reference/plutus-forecast-horizon: six eras from slot 0 to slot 0, then Conway
    val era = history.eras.head
    val byron = era.params.copy(epochSize = 50, slotLengthMillis = 1000)
    val past = (byron +: Vector.fill(5)(era.params))
      .map(Horizon.Era(era.start, Some(era.start), _))
    val chain = Horizon
      .History(history.layout, past, era.start, era.params, None)
      .at(Horizon.Transition.Unknown(Some(999)))
    assertEquals(chain.eras.length, 7)
    assertEquals(at(1000, context.copy(history = chain)), Right(Era.Conway -> BigInt(1000)))
  }

  test("a slot of the Byron prefix, whose epochs the state's era does not have") {
    def byron(span: ByronSpan) = at(1000, geometry(_.copy(byron = span)))
    val refused = Left(SessionError.InByron(slotNo(1000)))
    assertEquals(byron(ByronSpan(20, 100, 1000)), refused)
    assertEquals(byron(ByronSpan.derived(100, 1000)), refused)
    // the first slot after the placeholder of a span whose end is not known
    val open = ByronSpan.derived(1, 1000)
    val state = Build.nes[Conway](open.epochs.toLong, TestLedger.params(9))
    def atEnd(span: ByronSpan) = Session
      .at(
        EngineEra.InConway,
        state,
        slotNo(open.slots),
        geometry(_.copy(byron = span)).copy(history =
          oneEra(
            _.copy(start = Horizon.Edge(0, open.slots, open.epochs))
          ).history
        )
      )
      .map(_.era)
    assertEquals(atEnd(open), Left(SessionError.InByron(slotNo(open.slots))))
    assertEquals(atEnd(open.copy(derived = false)), Right(Era.Conway))
    assertEquals(byron(ByronSpan(10, 100, 1000)), Right(Era.Conway -> BigInt(1000)))
  }

  test("a history with a bound below 0, which places the slot and the next epoch where they are") {
    val before = oneEra(e => e.copy(start = e.start.copy(slot = -100, epoch = -1)))
    assertEquals(at(1000, before), Left(SessionError.HistoryBound(-100, -1)))
    val start = history.eras.head.start
    def starting(slot: BigInt, epoch: BigInt) =
      at(1000, oneEra(_.copy(start = start.copy(slot = slot, epoch = epoch))))
    assertEquals(starting(-1, 0), Left(SessionError.HistoryBound(-1, 0)))
    assertEquals(starting(0, -1), Left(SessionError.HistoryBound(0, -1)))
  }

  test("a state whose outputs are in a backing store, in part or all") {
    val alice = TestLedger.key(1)
    def funds(i: Int) = TestLedger.txIn(i) -> TestLedger.out(alice.address(), ada)
    def holding(f: Utxo => Utxo) =
      val s = state[Conway](9, Map(funds(1), funds(2)))
      val held = s.es.ls.utxo
      val outputs = UtxoTables(f(held.utxo.utxo))
      Session
        .at(
          EngineEra.InConway,
          s.copy(es = s.es.copy(ls = s.es.ls.copy(utxo = held.copy(utxo = outputs)))),
          slotNo(1000),
          context
        )
        .map(_.era)
    assertEquals(holding(identity), Right(Era.Conway))
    val stored = (u: Utxo) => u.settled(u.stamp, force = true)
    assertEquals(holding(stored), Left(SessionError.PartialOutputs(0, 2)))
    assertEquals(
      holding(u => stored(u).withResident(Map(funds(1)))),
      Left(SessionError.PartialOutputs(1, 2))
    )
    assertEquals(holding(u => stored(u).withResident(u.toMap)), Right(Era.Conway))
    // an output both read and changed is one
    assertEquals(holding(u => u.withResident(u.toMap)), Right(Era.Conway))
  }

  test("a next epoch whose first slot is past 64 bits") {
    val half = BigInt(2).pow(63)
    val atShelley = atEpochsOf(EngineEra.InShelley, 2)
    assertEquals(atShelley(half, 1, half), Left(SessionError.NextEpoch(half * 2)))
    assertEquals(atShelley(half, 0, half - 1), Right(Era.Shelley -> (half - 1)))
    // the last slot there is, as a first one
    assertEquals(atShelley(half * 2 - 1, 0, 1000), Right(Era.Shelley -> BigInt(1000)))
    assertEquals(
      atShelley(half * 2 - 1, 1, half * 2 - 1),
      Left(SessionError.NextEpoch((half * 2 - 1) * 2))
    )
    assertEquals(
      atEpochsOf(EngineEra.InBabbage, 8)(half, 1, half),
      Left(SessionError.NextEpoch(half * 2))
    )
    // Conway has no PPUP
    assertEquals(
      atEpochsOf(EngineEra.InConway, 9)(half, 1, half),
      Right(Era.Conway -> half)
    )
  }

  test("a state in the Leios layout that was last ticked to another slot") {
    def tickedTo(slot: BigInt) = Session
      .at(
        EngineEra.InConway,
        conway.copy(layout = NewEpochState.Layout.Leios(slotNo(slot))),
        slotNo(1000),
        leios
      )
      .map(s => s.era -> s.slot.toBigInt)
    assertEquals(tickedTo(1000), Right(Era.Conway -> BigInt(1000)))
    assertEquals(tickedTo(999), Left(SessionError.OtherTick(slotNo(1000), slotNo(999))))
    assertEquals(tickedTo(1001), Left(SessionError.OtherTick(slotNo(1000), slotNo(1001))))
  }

  test("an epoch of no slots, in the geometry or in the history") {
    val none = geometry(_.copy(epochLength = Word64.fromUnsigned(0L)))
    assertEquals(at(1000, none), Left(SessionError.EmptyEpochs))
    val empty = oneEra(e => e.copy(params = e.params.copy(epochSize = 0)))
    assertEquals(at(1000, empty), Left(SessionError.EmptyEpochs))
  }

  test("the 12.0 build, in its own layout") {
    val globals = context.globals
      .copy(ledger = context.globals.ledger.copy(referenceBuild = ReferenceBuild.Release12_0))
    assertEquals(
      Session
        .at(
          EngineEra.InConway,
          conway.copy(layout = NewEpochState.Layout.Node12(slotNo(1000))),
          slotNo(1000),
          LedgerContext.of(globals, history.copy(layout = StateLayout.Node12))
        )
        .map(_.era),
      Right(Era.Conway)
    )
  }

  test("a history of another build's layout") {
    val other = context.copy(history = history.copy(layout = StateLayout.Leios))
    assertEquals(
      at(1000, other),
      Left(SessionError.OtherLayout(StateLayout.Node11_1, StateLayout.Node11_1, StateLayout.Leios))
    )
  }

  test("a session's state is read in its own era only") {
    val s = session(EngineEra.InAllegra, state[Allegra](3, Map.empty))
    assertEquals(s.era, Era.Allegra)
    assertEquals(s.state(EngineEra.InAllegra), Some(state[Allegra](3, Map.empty)))
    assertEquals(s.state(EngineEra.InShelley), None)
    assertEquals(s.state(EngineEra.InMary), None)
    assertEquals(s.state(EngineEra.InConway), None)
  }
