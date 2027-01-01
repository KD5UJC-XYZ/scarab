// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import cats.data.{NonEmptyChain, NonEmptyList}
import munit.FunSuite
import scala.collection.immutable.AbstractMap
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.crypto.bls.{BlsError, Operand}
import xyz.kd5ujc.scarab.ledger.{
  LedgerDecodeError,
  TestLedger,
  TranslationError,
  TxIn,
  TxOut,
  TxDefect,
  LedgerFailure,
  Utxo
}
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoContextError,
  BabbageContextError,
  CollectError,
  EraTxError,
  ImpossibleContext
}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayContextError
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraContextError
import xyz.kd5ujc.scarab.ledger.era.rules.*
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, UtxoTables}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** What of Dijkstra no transaction of [[DijkstraEngineReferenceSuite]] reaches: the builds that do
  * not enter the era, a state this build does not read, and the causes of a failure that are this
  * build's own.
  */
class DijkstraEngineOutcomeSuite extends FunSuite:
  import DijkstraVectors.{Case, Group, Judged, right}

  private val id = Bytes(Vector.fill(32)(1.toByte))
  private val group: Group = Judged.Leios.groups(0)
  private val state = group.session.state(EngineEra.InDijkstra).getOrElse(fail("another era"))

  private def named(name: String): Case =
    group.cases.find(_.name == name).getOrElse(fail(s"no case $name"))

  test("the builds that stop at protocol version 11 have no session in the era") {
    Vector(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2).foreach { build =>
      val globals = DijkstraVectors.globals(Judged.Leios.build)
      val context = LedgerContext
        .of(globals.copy(ledger = globals.ledger.copy(referenceBuild = build)), group.history)
      assertEquals(
        Session.at(EngineEra.InDijkstra, state, group.slot, context).map(_.era),
        Left(SessionError.EraNotEntered(Era.Dijkstra, build))
      )
    }
  }

  test("an unreadable stored output comes after the guard that every input is spent") {
    val ls = state.es.ls
    // no output holds so much
    val outputs = ls.utxo.utxo.utxo.toMap.map((in, out) =>
      in -> out.copy(value = out.value.copy(coin = BigInt(2).pow(64)))
    )
    val broken = state.copy[Dijkstra](es =
      state.es.copy[Dijkstra](ls =
        ls.copy[Dijkstra](utxo = ls.utxo.copy[Dijkstra](utxo = UtxoTables(Utxo(outputs))))
      )
    )
    val context =
      LedgerContext.of(DijkstraVectors.globals(Judged.Leios.build), group.history)
    val session = right(Session.at(EngineEra.InDijkstra, broken, group.slot, context))
    LedgerEngine.submit(session, named("every-input-spent-but-a-sub's").submission) match
      case Right(TxVerdict.Refused(Failures.DijkstraMempool(failures))) =>
        assertEquals(
          failures,
          NonEmptyChain.one(DijkstraMempoolPredFailure.AllInputsAreSpent[Dijkstra]())
        )
      case other => fail(s"$other")
    val payment = named("payment")
    Vector(
      LedgerEngine.submit(session, payment.submission),
      LedgerEngine.inBlock(session, payment.block, xyz.kd5ujc.scarab.ledger.state.TxIx.minBound)
    ).foreach {
      case Left(NoVerdict.Defect(RuleDefect.InDijkstra(DijkstraRuleDefect.UtxoState(_)))) => ()
      case other => fail(s"$other")
    }
  }

  /** Outputs in memory of which none can be read, only missed. */
  private final class Unreadable(held: Map[TxIn, TxOut], failure: Throwable)
      extends AbstractMap[TxIn, TxOut]:
    def get(key: TxIn): Option[TxOut] = if held.contains(key) then throw failure else None
    def iterator: Iterator[(TxIn, TxOut)] = held.iterator
    def removed(key: TxIn): Map[TxIn, TxOut] = held.removed(key)
    def updated[V >: TxOut](key: TxIn, value: V): Map[TxIn, V] = held.updated(key, value)

  test("no stored output is read before the guard that every input is spent") {
    val failure = IllegalStateException("broken")
    val ls = state.es.ls
    val outputs = ls.utxo.utxo.utxo
    val unreadable =
      outputs.copy(diff = Map.empty, resident = Unreadable(outputs.toMap, failure))
    val broken = state.copy[Dijkstra](es =
      state.es.copy[Dijkstra](ls =
        ls.copy[Dijkstra](utxo = ls.utxo.copy[Dijkstra](utxo = UtxoTables(unreadable)))
      )
    )
    val context =
      LedgerContext.of(DijkstraVectors.globals(Judged.Leios.build), group.history)
    val session = right(Session.at(EngineEra.InDijkstra, broken, group.slot, context))
    LedgerEngine.submit(session, named("every-input-spent-but-a-sub's").submission) match
      case Right(TxVerdict.Refused(Failures.DijkstraMempool(failures))) =>
        assertEquals(
          failures,
          NonEmptyChain.one(DijkstraMempoolPredFailure.AllInputsAreSpent[Dijkstra]())
        )
      case other => fail(s"$other")
    LedgerEngine.submit(session, named("payment").submission) match
      case Left(NoVerdict.Thrown(found)) => assertEquals(found, failure)
      case other                         => fail(s"$other")
  }

  test("a declared size that no input holds is the transaction's fault") {
    // an array of 2^31 items, a map of as many pairs, a string of as many bytes, and 2^64 - 1 items
    Vector("9a80000000", "ba80000000", "5a80000000", "9bffffffffffffffff").foreach { hex =>
      val raw = Bytes(hex.grouped(2).map(Integer.parseInt(_, 16).toByte).toVector)
      Vector(
        LedgerEngine.submit(group.session, raw),
        LedgerEngine.inBlock(group.session, raw, xyz.kd5ujc.scarab.ledger.state.TxIx.minBound)
      ).foreach {
        case Right(TxVerdict.Malformed(MalformedTx.Undecodable(_))) => ()
        case other                                                  => fail(s"$hex: $other")
      }
    }
  }

  test("a voting key: bytes that are none are malformed, and a failed library is no verdict") {
    def read(cause: BlsError) = Reading.inEra(
      None,
      EraTxError.Decode(
        LedgerDecodeError.Transaction(id, LedgerDecodeError.LeiosCertificate(cause))
      )
    )
    read(BlsError.NotCompressed(Operand.VerificationKey)) match
      case Right(TxVerdict.Malformed(MalformedTx.Undecodable(_))) => ()
      case other                                                  => fail(s"$other")
    val failed = BlsError.Backend(IllegalStateException("broken"))
    assertEquals(read(failed), Left(NoVerdict.Defect(RuleDefect.VotingKey(failed))))
  }

  /** The answers of both entries to a script's context that could not be made for `e`. */
  private def judged(e: DijkstraContextError[Dijkstra]): Vector[Either[NoVerdict, TxVerdict]] =
    val ledger = DijkstraLedgerPredFailure.DijkstraUtxowFailure[Dijkstra](
      DijkstraUtxowPredFailure.UtxoFailure(
        DijkstraUtxoPredFailure.UtxosFailure(
          ConwayUtxosPredFailure.CollectErrors(
            NonEmptyList.one(CollectError.BadTranslation[Dijkstra](e))
          )
        )
      )
    )
    val spent = DijkstraMempoolPredFailure.AllInputsAreSpent[Dijkstra]()
    Vector(
      Refusal.dijkstraMempool(
        NonEmptyChain.of(spent, DijkstraMempoolPredFailure.LedgerFailure(ledger))
      ),
      Refusal.dijkstraLedger(NonEmptyChain.one(ledger))
    )

  private def alonzo(e: AlonzoContextError[Dijkstra]): DijkstraContextError[Dijkstra] =
    DijkstraContextError.ConwayContextError(
      ConwayContextError.BabbageContextError(BabbageContextError.AlonzoContextError(e))
    )

  private def inSub(e: DijkstraContextError[Dijkstra]): DijkstraContextError[Dijkstra] =
    DijkstraContextError.SubTxContextError(id, DijkstraContextError.SubTxContextError(id, e))

  test("a context's own failure is no verdict at every level, and the reference's is a refusal") {
    def both(e: AlonzoContextError[Dijkstra]) = judged(alonzo(e)) ++ judged(inSub(alonzo(e)))
    both(AlonzoContextError.TimeTranslationPastHorizon(TranslationError.NoClockSample(7)))
      .foreach(
        assertEquals(_, Left(NoVerdict.Incomplete(IncompleteContext.NoClockSample(7))))
      )
    Vector(
      AlonzoContextError.TranslationLogicMissingInput[Dijkstra](TestLedger.txIn(1)),
      AlonzoContextError.ImpossibleContextError[Dijkstra](ImpossibleContext.MissingTxInfoResult(id))
    ).flatMap(both).foreach {
      case Right(TxVerdict.Refused(_)) => ()
      case other                       => fail(s"$other")
    }
  }

  test("a defect of the rules is no verdict, but for the transaction's own bytes") {
    val found = TxDefect.PoolMetadata(LedgerDecodeError.Syntax(Cbor.Error.UnexpectedEnd))
    def defect(of: Bytes) =
      Refusal.dijkstraDefect(id, DijkstraRuleDefect.Ledger(LedgerFailure.Undecodable(of, found)))
    assertEquals(
      defect(id),
      Right(TxVerdict.Malformed(MalformedTx.Inadmissible(id, found)))
    )
    defect(Bytes(Vector.fill(32)(2.toByte))) match
      case Left(NoVerdict.Defect(RuleDefect.InDijkstra(_))) => ()
      case other                                            => fail(s"$other")
  }
