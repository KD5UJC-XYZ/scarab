// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import cats.data.{NonEmptyList, NonEmptyVector}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Horizon, TestLedger, TranslationError, TxIn, TxOut}
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoContextError,
  BabbageContextError,
  CollectError,
  IsPhase2Valid,
  PreConwayPool
}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayContextError
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit.{Cb, Fails}
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTestKit
import xyz.kd5ujc.scarab.ledger.era.rules.{
  ConwayLedgerPredFailure,
  ConwayUtxowPredFailure,
  ConwayRuleDefect,
  ConwayUtxosPredFailure
}
import xyz.kd5ujc.scarab.ledger.state.{Conway, NewEpochState, Shelley, TxIx}
import xyz.kd5ujc.scarab.plutus.{BackendFailure, EvalFailure, EvalResult, ExUnits, ScriptEvaluator}

/** What a verdict leaves in the session after it, and what this build could not decide, which is
  * never a refusal.
  */
class LedgerEngineSuite extends FunSuite:
  import EngineKit.*

  private val entries: Vector[(String, (Session, Bytes) => Either[NoVerdict, TxVerdict])] = Vector(
    "submit" -> (LedgerEngine.submit(_, _)),
    "inBlock" -> (LedgerEngine.inBlock(_, _, TxIx.minBound))
  )

  private def conway(verdict: Either[NoVerdict, TxVerdict]): NewEpochState[Conway] = verdict match
    case Right(TxVerdict.Accepted(next, _)) =>
      next.state(EngineEra.InConway).getOrElse(fail(s"a session of ${next.era}"))
    case other => fail(s"not accepted: $other")

  /** What `body` gives on a thread with a stack of 256 KiB (STK-3). */
  private def onSmallStack[A](body: => A): A =
    val done = new java.util.concurrent.FutureTask[A](() => body)
    val thread = new Thread(null, done, "small", 256 * 1024)
    thread.start()
    done.get()

  test("a transaction with metadata nested far past a small stack is read there, and judged") {
    val s = session(EngineEra.InConway, state[Conway](9, Map.empty))
    val alice = TestLedger.key(1)
    val tx = ConwayTestKit.encode(
      TestLedger.tx(
        TestLedger.body(
          "deep",
          Vector(TestLedger.txIn(1)),
          Vector(TestLedger.out(alice.address(), ada)),
          ada
        ),
        Vector.empty
      ),
      Vector(alice)
    )
    val nested = Bytes(Vector.fill(100000)(0x81.toByte) :+ 0x80.toByte)
    val raw = Cb.arr(tx.parts.body, tx.parts.witnesses, Cb.`true`, Cb.map(Cb.uint(0) -> nested))
    def withoutItsHash(f: ConwayLedgerPredFailure[Conway]): Boolean = f match
      case ConwayLedgerPredFailure.ConwayUtxowFailure(
            ConwayUtxowPredFailure.MissingTxBodyMetadataHash(_)
          ) =>
        true
      case _ => false
    onSmallStack(LedgerEngine.inBlock(s, raw, TxIx.minBound)) match
      case Right(TxVerdict.Refused(Failures.InConway(failures))) =>
        assert(failures.exists(withoutItsHash), s"${failures.length} failures")
      case Right(TxVerdict.Malformed(problem)) => fail(s"$problem")
      case Left(noVerdict)                     => fail(s"$noVerdict")
      case Right(_)                            => fail("not refused")
  }

  test("a registration before Conway keeps the transaction's index in its pointer") {
    val alice = TestLedger.key(1)
    val pp = TestLedger.params(2)
    val funds = Map(TestLedger.txIn(1) -> TestLedger.out(alice.address(), 100 * ada))
    val body = TestLedger.body(
      "register",
      Vector(TestLedger.txIn(1)),
      Vector(TestLedger.out(alice.address(), 90 * ada - pp.keyDeposit)),
      10 * ada,
      certificates = Vector(TestLedger.Cert.Register(alice.credential, None)),
      ttl = Some(Slot)
    )
    val parts =
      PreConwayPool.partsOf[Shelley](TestLedger.tx(body, Vector.empty), Vector(alice))
    val raw = Cb.arr(parts.body, parts.witnesses, Cb.`null`)
    val before = session(EngineEra.InShelley, state[Shelley](2, funds))
    def pointers(verdict: Either[NoVerdict, TxVerdict]): Vector[(BigInt, BigInt)] = verdict match
      case Right(TxVerdict.Accepted(next, IsPhase2Valid.Phase2Valid)) =>
        next
          .state(EngineEra.InShelley)
          .getOrElse(fail(s"a session of ${next.era}"))
          .es
          .ls
          .cert
          .dState
          .accounts
          .ptrs
          .keySet
          .toVector
          .map(p => p.slot -> p.txIx)
      case other => fail(s"not accepted: $other")
    val seventh = TxIx.txIxFromIntegral(7).getOrElse(fail("an index"))
    assertEquals(pointers(LedgerEngine.inBlock(before, raw, seventh)), Vector(Slot -> BigInt(7)))
    // a submission has no index of its own: the reference's is the least
    assertEquals(pointers(LedgerEngine.submit(before, raw)), Vector(Slot -> BigInt(0)))
  }

  for (name, judge) <- entries do
    test(s"$name: a transaction whose script fails as it says pays its collateral, and no more") {
      val c = ScriptCase()
      val (raw, returnIn) = c.transaction(isValid = false)
      val s = session(
        EngineEra.InConway,
        c.before,
        context.copy(backend = backend(TestLedger.scripted(succeeds = false)))
      )
      val verdict = judge(s, raw)
      verdict match
        case Right(TxVerdict.Accepted(_, valid)) =>
          assertEquals(valid, IsPhase2Valid.Phase2Invalid)
        case other => fail(s"not accepted: $other")
      val after = conway(verdict)
      val outputs: Map[TxIn, TxOut] = after.es.ls.utxo.utxo.utxo.toMap.toMap
      assertEquals(outputs.keySet, Set(c.lockedIn, c.referenceIn, returnIn))
      assertEquals(outputs.get(returnIn).map(_.value.coin), Some(c.returned.value.coin))
      assertEquals(after.es.ls.utxo.fees.value, 10 * ada)
      // the session it left is a point like the first, and the one before is unchanged
      judge(ok(verdict.map { case TxVerdict.Accepted(n, _) => n; case _ => s }), raw) match
        case Right(TxVerdict.Refused(_)) => ()
        case other                       => fail(s"spent twice: $other")
      assertEquals(conway(judge(s, raw)).es.ls.utxo.fees, after.es.ls.utxo.fees)
    }

    test(s"$name: a transaction whose script passes spends its inputs and keeps its collateral") {
      val c = ScriptCase()
      val (raw, _) = c.transaction(isValid = true)
      val s = session(
        EngineEra.InConway,
        c.before,
        context.copy(backend = backend(TestLedger.scripted(succeeds = true)))
      )
      val outputs = conway(judge(s, raw)).es.ls.utxo.utxo.utxo
      assert(!outputs.contains(c.lockedIn))
      assert(outputs.contains(c.referenceIn) && outputs.contains(c.collateralIn))
    }

    test(s"$name: an evaluator that is not there gives no verdict") {
      val c = ScriptCase()
      val absent = EvalFailure.Unsupported(BackendFailure.StackExhausted)
      val evaluator: ScriptEvaluator[cats.Id] =
        _ => EvalResult.Failure(absent, ExUnits(0, 0), Vector.empty)
      val s = session(EngineEra.InConway, c.before, context.copy(backend = backend(evaluator)))
      for isValid <- Vector(true, false) do
        judge(s, c.transaction(isValid)._1) match
          case Left(NoVerdict.Defect(RuleDefect.InConway(ConwayRuleDefect.Unavailable(u)))) =>
            assertEquals(u.reason, absent)
          case other => fail(s"$other")
    }

    test(s"$name: a stored datum that does not read gives no verdict") {
      // a break outside any list
      val c = ScriptCase(lockedDatum = Bytes(Vector(0xff.toByte)))
      val s = session(
        EngineEra.InConway,
        c.before,
        context.copy(backend = backend(TestLedger.scripted(succeeds = true)))
      )
      judge(s, c.transaction(isValid = true)._1) match
        case Left(
              NoVerdict.Defect(RuleDefect.ScriptContext(AlonzoContextError.Undecodable(_, _)))
            ) =>
          ()
        case other => fail(s"$other")
    }

    test(s"$name: rules that exhaust the stack, or throw, give no verdict") {
      val c = ScriptCase()
      def deep(n: Int): Int = if n < 0 then 0 else 1 + deep(n + 1 - (n & 1))
      val exhausting: ScriptEvaluator[cats.Id] =
        _ => EvalResult.Success(ExUnits(deep(1).toLong, 1), Vector.empty)
      val broken = new IllegalStateException("the evaluator's")
      val throwing: ScriptEvaluator[cats.Id] = _ => throw broken
      def verdict(evaluator: ScriptEvaluator[cats.Id]) =
        val s = session(EngineEra.InConway, c.before, context.copy(backend = backend(evaluator)))
        judge(s, c.transaction(isValid = true)._1)
      verdict(exhausting) match
        case Left(NoVerdict.Thrown(_: StackOverflowError)) => ()
        case other                                         => fail(s"$other")
      verdict(throwing) match
        case Left(NoVerdict.Thrown(e)) => assert(e eq broken)
        case other                     => fail(s"$other")
    }

    test(s"$name: the end of the history is the caller's: a script's bound past it is refused") {
      val c = ScriptCase(ttl = Some(1500))
      val raw = c.transaction(isValid = true)._1
      val passing = context.copy(backend = backend(TestLedger.scripted(succeeds = true)))
      val long = session(EngineEra.InConway, c.before, passing)
      val era = history.eras.head
      val end = era.params.boundAt(era.start, 11)
      val short = session(
        EngineEra.InConway,
        c.before,
        passing.copy(history =
          Horizon(history.layout, NonEmptyVector.one(era.copy(end = Some(end))))
        )
      )
      val _ = conway(judge(long, raw))
      judge(short, raw) match
        case Right(TxVerdict.Refused(Failures.InConway(failures))) =>
          failures.toChain.toVector match
            case Vector(
                  Fails.Utxos(
                    ConwayUtxosPredFailure.CollectErrors(
                      NonEmptyList(
                        CollectError.BadTranslation(
                          ConwayContextError.BabbageContextError(
                            BabbageContextError.AlonzoContextError(
                              AlonzoContextError.TimeTranslationPastHorizon(
                                TranslationError.PastHorizon(slot, _)
                              )
                            )
                          )
                        ),
                        Nil
                      )
                    )
                  )
                ) =>
              assertEquals(slot, BigInt(1500))
            case other => fail(s"$other")
        case other => fail(s"$other")
    }
