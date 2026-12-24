// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import cats.data.NonEmptyVector
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.{Horizon, TestGeometry, TestLedger}
import xyz.kd5ujc.scarab.ledger.state.{Allegra, Build, Conway, NewEpochState, Shelley, Word64}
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
    assertEquals(at(1000, window(half)), Left(SessionError.StabilityWindow(half)))
    assertEquals(at(1000, window(half - 1)), Right(Era.Conway -> BigInt(1000)))
  }

  /** `slot` in `epoch` of a chain of one era, whose epochs have `epochLength` slots and whose
    * stability window is 3.
    */
  private def atEpochsOf(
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
        EngineEra.InShelley,
        Build.nes[Shelley](epoch, TestLedger.params(2)),
        slotNo(slot),
        context.copy(
          globals = context.globals.copy(geometry = long),
          history = oneEra(e => e.copy(params = e.params.copy(epochSize = epochLength))).history
        )
      )
      .map(s => s.era -> s.slot.toBigInt)

  test("a next epoch whose first slot is past 64 bits") {
    val half = BigInt(2).pow(63)
    assertEquals(atEpochsOf(half, 1, half), Left(SessionError.NextEpoch(half * 2)))
    assertEquals(atEpochsOf(half, 0, half - 1), Right(Era.Shelley -> (half - 1)))
    // the last slot there is, as a first one
    assertEquals(atEpochsOf(half * 2 - 1, 0, 1000), Right(Era.Shelley -> BigInt(1000)))
    assertEquals(
      atEpochsOf(half * 2 - 1, 1, half * 2 - 1),
      Left(SessionError.NextEpoch((half * 2 - 1) * 2))
    )
  }

  test("a state in the Leios layout that was last ticked to another slot") {
    val leios = context.copy(
      globals = context.globals
        .copy(ledger = context.globals.ledger.copy(referenceBuild = ReferenceBuild.Leios)),
      history = history.copy(layout = StateLayout.Leios)
    )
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

  test("a history of another build's layout") {
    val leios = context.copy(history = history.copy(layout = StateLayout.Leios))
    assertEquals(
      at(1000, leios),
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
