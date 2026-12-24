// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.{DecodeField, LedgerDecodeError, TransactionDecodeProblem}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit
import xyz.kd5ujc.scarab.ledger.state.{
  Build,
  ChainAccountState,
  Coin,
  Conway,
  NewEpochState,
  SlotNo,
  TxIx
}
import xyz.kd5ujc.scarab.plutus.PlutusBackend

/** The reference's own Conway LEDGER transitions (`fixtures/dugite-conway`, dumped from
  * cardano-ledger a88b60bd at protocol version 11) through [[LedgerEngine.inBlock]], from the
  * transactions' own bytes. A refusal is dumped without the names of its failures, and every
  * environment has index 0, so neither the failures nor a later index is compared.
  */
class LedgerEngineDugiteSuite extends FunSuite:
  import LedgerEngineDugiteSuite.*

  override val munitTimeout = scala.concurrent.duration.Duration(5, "min")

  private lazy val vectors =
    DugiteVectors
      .dumps()
      .map(d => DugiteVectors.read(d).fold(e => fail(s"${d.name}: $e"), identity))

  test("the state and the environment of each transition are one point") {
    // what a session takes from the state, the dumped environment also says
    vectors.foreach { v =>
      val epoch = v.env.slot / DugiteVectors.globals.ledger.epochLength
      assertEquals(v.env.epoch.getOrElse(epoch), epoch, v.name)
      assertEquals(v.state.utxo.gov.curPParams, v.env.params, v.name)
      assertEquals(v.env.index, BigInt(0), v.name)
    }
  }

  test("each transaction has the reference's verdict, and an accepted one its state after") {
    assertEquals(vectors.size, 932)
    val outcomes = vectors.map { v =>
      val before = session(v)
      (v.after, LedgerEngine.inBlock(before, v.transaction, TxIx.minBound)) match
        case (Some(expected), Right(TxVerdict.Accepted(next, _))) =>
          assertEquals(
            Successor.differences(stateOf(before), expected, stateOf(next)),
            Vector.empty,
            v.name
          )
          assertEquals(next.slot, before.slot, v.name)
          Outcome.Accepted
        case (None, Right(TxVerdict.Refused(_))) => Outcome.Refused
        // the reference's tests built the transaction as a value and never read it: a hard fork to
        // version 13, which its Conway decoder refuses (`decodeProtVer`, one version past the era's)
        case (None, Right(TxVerdict.Malformed(MalformedTx.Undecodable(cause)))) =>
          assertEquals(
            cause,
            TransactionDecodeProblem.Ledger(
              LedgerDecodeError.NumberOutOfRange(DecodeField.Major, 13, 0, 12)
            ),
            v.name
          )
          Outcome.Undecodable(v.name)
        case (expected, other) => fail(s"${v.name}: accepted ${expected.isDefined}, engine $other")
    }
    assertEquals(outcomes.count(_ == Outcome.Accepted), 839)
    assertEquals(outcomes.count(_ == Outcome.Refused), 91)
    assertEquals(
      outcomes.collect { case Outcome.Undecodable(name) => name },
      Vector("test_5970", "test_5974")
    )
  }

  test("the comparison finds each part of the state after that is wrong") {
    val v = vectors.find(_.after.isDefined).getOrElse(fail("an accepted transition"))
    val expected = v.after.getOrElse(fail(v.name))
    val before = session(v)
    LedgerEngine.inBlock(before, v.transaction, TxIx.minBound) match
      case Right(TxVerdict.Accepted(next, _)) =>
        Successor
          .corrupted(stateOf(next))
          .foreach((part, wrong) =>
            assertEquals(Successor.differences(stateOf(before), expected, wrong), Vector(part))
          )
      case other => fail(s"${v.name}: $other")
  }

object LedgerEngineDugiteSuite:
  private enum Outcome derives CanEqual:
    case Accepted, Refused
    case Undecodable(name: String)

  private def ok[A](r: Either[Any, A]): A =
    r.fold(e => throw new AssertionError(e.toString), identity)

  private def session(v: DugiteVectors.Transition): Session =
    val epoch = v.env.slot / DugiteVectors.globals.ledger.epochLength
    val empty = Build.nes[Conway](epoch.toLong, v.env.params)
    val state: NewEpochState[Conway] = Successor.marked(
      empty.copy(es =
        empty.es.copy(
          chainAccount = ChainAccountState(Coin(v.env.treasury), Coin(v.env.reserves)),
          ls = v.state
        )
      )
    )
    ok(
      Session.at(
        EngineEra.InConway,
        state,
        ok(SlotNo.fromBigInt(v.env.slot)),
        LedgerContext(
          DugiteVectors.globals,
          ConwayTestKit.epochInfo(DugiteVectors.globals),
          PlutusBackend.default
        )
      )
    )

  private def stateOf(s: Session): NewEpochState[Conway] =
    ok(s.state(EngineEra.InConway).toRight(s.era))
