// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import java.util.concurrent.atomic.AtomicReference
import cats.data.{NonEmptyList, NonEmptyVector}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{
  Address,
  Datum,
  Horizon,
  Redeemer,
  Script,
  ScriptKind,
  TestLedger,
  TranslationError,
  TxEnvelope,
  TxIn,
  TxOut,
  Value
}
import xyz.kd5ujc.scarab.ledger.era.{
  AlonzoContextError,
  BabbageContextError,
  CollectError,
  EraTx,
  IsPhase2Valid,
  PreConwayPool,
  ScriptIntegrity,
  TxLevel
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
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Conway, NewEpochState, Shelley, TxIx}
import xyz.kd5ujc.scarab.plutus.{
  BackendFailure,
  EvalFailure,
  EvalRequest,
  EvalResult,
  ExUnits,
  PlutusLanguage,
  ScriptEvaluator
}
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.uplc.PlutusData
import xyz.kd5ujc.scarab.uplc.Program
import xyz.kd5ujc.scarab.uplc.ProgramVersion
import xyz.kd5ujc.scarab.uplc.cek.Terms
import xyz.kd5ujc.scarab.uplc.flat.FlatWriter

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

  private def constr(tag: Int, fields: PlutusData*): PlutusData =
    PlutusData.Constr(tag, fields.toVector)

  /** `txInfoValidRange` of the V1 context a script is run with, the last of its arguments. */
  private def validRange(request: EvalRequest): Option[PlutusData] =
    request.args.lastOption.flatMap {
      case PlutusData.Constr(_, PlutusData.Constr(_, info) +: _) => info.lift(6)
      case _                                                     => None
    }

  /** An Alonzo state, and a transaction that spends an output of it that a Plutus V1 script locks,
    * valid before `ttl`.
    */
  private def alonzoScript(ttl: BigInt): (NewEpochState[Alonzo], Bytes) =
    val alice = TestLedger.key(1)
    val pp = TestLedger.params(5)
    val plutus = Script.plutus(ScriptKind.PlutusV1, Bytes(Vector.fill(10)(7)))
    val datum = Bytes(Vector(0x01))
    val locked = TxOut(
      ok(Address.decode(Bytes(0x70.toByte +: plutus.hash.value))),
      Value.coin(50 * ada)
    ).copy(datum = Datum.Hash(Blake2b.hash256.hash(datum)))
    val fee = BigInt(1000) + (pp.priceMem * Rational(1000) +
      pp.priceSteps * Rational(1000000)).ceil
    val witnesses = TestLedger.Witnesses(
      scripts = Vector(plutus),
      datums = Vector(datum),
      redeemers = Vector(Redeemer(0, 0, Bytes(Vector(0x01)), ExUnits(1000, 1000000)))
    )
    def parts(hash: Option[Bytes]) = PreConwayPool.partsOf[Alonzo](
      TestLedger.tx(
        TestLedger.body(
          "alonzo",
          Vector(TestLedger.txIn(1)),
          Vector(TestLedger.out(alice.address(), 50 * ada - fee)),
          fee,
          ttl = Some(ttl),
          collateral = Vector(TestLedger.txIn(2)),
          scriptDataHash = hash
        ),
        Vector.empty,
        witnesses
      ),
      Vector(alice)
    )
    val hash = ScriptIntegrity
      .mkScriptIntegrity[Alonzo, TxLevel.Top](
        ok(PreConwayPool.alonzo.params(pp)),
        ok(PreConwayPool.alonzo.decode(parts(None))),
        Set(PlutusLanguage.V1)
      )(using EraTx.alonzo, summon, summon, EraTx.alonzo.bodyOf.top)
      .map(ScriptIntegrity.hashScriptIntegrity(_))
    val funds = Map(
      TestLedger.txIn(1) -> locked,
      TestLedger.txIn(2) -> TestLedger.out(alice.address(), 100 * ada)
    )
    state[Alonzo](5, funds) -> TxEnvelope.envelope(parts(hash))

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
      def throwing(e: Throwable): ScriptEvaluator[cats.Id] = _ => throw e
      def verdict(evaluator: ScriptEvaluator[cats.Id]) =
        val s = session(EngineEra.InConway, c.before, context.copy(backend = backend(evaluator)))
        judge(s, c.transaction(isValid = true)._1)
      verdict(exhausting) match
        case Left(NoVerdict.Thrown(_: StackOverflowError)) => ()
        case other                                         => fail(s"$other")
      // the second as a native library that is not there gives it
      Vector(new IllegalStateException("the evaluator's"), new UnsatisfiedLinkError("blst"))
        .foreach(broken =>
          verdict(throwing(broken)) match
            case Left(NoVerdict.Thrown(e)) => assert(e eq broken)
            case other                     => fail(s"$other")
        )
    }

    test(s"$name: a script is judged by the plutus release of the build the rules follow") {
      val alice = TestLedger.key(1)
      // a constr of 1,025 fields, which the release Leios links refuses at every protocol version
      // and the one 11.1 links does not at 10 (`PlutusReleaseSuite`)
      val wide = FlatWriter.script(
        Program(
          ProgramVersion.V1_1_0,
          Terms.lam(Terms.lam(Terms.lam(Terms.constr(0, Vector.fill(1025)(Terms.unit)*))))
        )
      )
      val auxiliary = Cb.tag(259, Cb.map(Cb.uint(2) -> Cb.arr(Cb.bytes(wide))))
      val body = TestLedger
        .body(
          "wide",
          Vector(TestLedger.txIn(1)),
          Vector(TestLedger.out(alice.address(), 90 * ada)),
          10 * ada
        )
        .copy(auxDataHash = Some(Blake2b.hash256.hash(auxiliary)))
      val raw = TxEnvelope.envelope(
        ConwayTestKit
          .encode(
            TestLedger.tx(body, Vector.empty).copy(auxiliary = Some(auxiliary)),
            Vector(alice)
          )
          .parts
      )
      val before = state[Conway](
        10,
        Map(TestLedger.txIn(1) -> TestLedger.out(alice.address(), 100 * ada))
      )
      val _ = conway(judge(session(EngineEra.InConway, before), raw))
      val ticked = before.copy(layout = NewEpochState.Layout.Leios(slotNo(Slot)))
      judge(session(EngineEra.InConway, ticked, leios), raw) match
        case Right(TxVerdict.Refused(Failures.InConway(failures))) =>
          assertEquals(
            failures.toChain.toVector,
            Vector(
              ConwayLedgerPredFailure
                .ConwayUtxowFailure[Conway](ConwayUtxowPredFailure.InvalidMetadata[Conway]())
            )
          )
        case other => fail(s"$other")
    }

    test(s"$name: the limit on reference scripts is LEDGER's: a failing script's is not checked") {
      // the node measures them before it asks the ledger, so there the second is refused too
      val large = Script.plutus(ScriptKind.PlutusV2, Bytes(Vector.fill(200 * 1024 + 1)(7.toByte)))
      val c = ScriptCase(referenceScript = Some(large))
      def verdict(isValid: Boolean) =
        val scripted = context.copy(backend = backend(TestLedger.scripted(succeeds = isValid)))
        judge(session(EngineEra.InConway, c.before, scripted), c.transaction(isValid)._1)
      verdict(isValid = true) match
        case Right(TxVerdict.Refused(Failures.InConway(failures))) =>
          assert(
            failures.exists {
              case ConwayLedgerPredFailure.ConwayTxRefScriptsSizeTooBig(_) => true
              case _                                                       => false
            },
            s"$failures"
          )
        case other => fail(s"$other")
      val _ = conway(verdict(isValid = false))
    }

    test(s"$name: in Alonzo a script's bound past the end of the history is not refused") {
      val era = history.eras.head
      val told = AtomicReference(Vector.empty[Option[PlutusData]])
      val passes = TestLedger.scripted(succeeds = true)
      val evaluator: ScriptEvaluator[cats.Id] = request =>
        val _ = told.updateAndGet(_ :+ validRange(request))
        passes.evaluate(request)
      val short = context.copy(
        backend = backend(evaluator),
        history = Horizon(
          history.layout,
          NonEmptyVector.one(era.copy(end = Some(era.params.boundAt(era.start, 11))))
        )
      )
      val (before, raw) = alonzoScript(ttl = 1500)
      judge(session(EngineEra.InAlonzo, before, short), raw) match
        case Right(TxVerdict.Accepted(next, IsPhase2Valid.Phase2Valid)) =>
          assertEquals(next.era, Era.Alonzo)
          // `PV1.to` of the start of slot 1500 in milliseconds (`Alonzo/Plutus/TxInfo.hs:260-264`,
          // cardano-ledger f649f975): from no lower bound to that time, both closed
          val until = TestLedger.globals.systemStart.utc.toEpochMilli + BigInt(1500) * 1000
          val closed = constr(1)
          val interval = constr(
            0,
            constr(0, constr(0), closed),
            constr(0, constr(1, PlutusData.I(until)), closed)
          )
          assertEquals(told.get, Vector(Some(interval)))
        case other => fail(s"$other")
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
