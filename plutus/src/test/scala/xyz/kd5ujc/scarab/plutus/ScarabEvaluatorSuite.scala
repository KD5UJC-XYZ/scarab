// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus

import xyz.kd5ujc.scarab.crypto.pq.PqPlutusBuiltins
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.plutus.FlatProgram.*
import xyz.kd5ujc.scarab.uplc.{PlutusRelease, ProtocolMajor}
import xyz.kd5ujc.scarab.uplc.cek.BudgetMode
import xyz.kd5ujc.scarab.uplc.cost.ExBudget
import xyz.kd5ujc.scarab.uplc.flat.ScriptDecodeError
import xyz.kd5ujc.scarab.uplc.ledger.{
  EvaluationError,
  LedgerContext,
  LedgerEval,
  ScriptResult,
  Unavailability,
  VerboseMode
}

/** How [[ScarabEvaluator]] reports each outcome of the own evaluator in the evaluation algebra, one
  * row of its mapping at a time. Where a budget is reported, it is the one the `uplc` module's
  * ledger interface spends on the same request, with its components in the ledger's order (memory,
  * then steps). The no-verdict cases (defects) are never a failure of the script.
  */
class ScarabEvaluatorSuite extends FunSuite:
  /** Plutus 1.71.0.0, the release of [[ScarabEvaluator.interpreter]]. */
  private given PlutusRelease = PlutusRelease.Plutus1_71
  private given PqPlutusBuiltins = PqPlutusBuiltins.Closed

  private val scarab = ScarabEvaluator.interpreter

  private def request(
      body: Tm,
      language: PlutusLanguage = PlutusLanguage.V3,
      protocol: Int = 10,
      version: (Int, Int, Int) = (1, 1, 0),
      budget: ExUnits = PlutusBoundaryCorpus.budget
  ): EvalRequest =
    val arguments = if language.evaluatedAs == PlutusLanguage.V3 then 1 else 3
    val script = (0 until arguments).foldLeft(body)((t, _) => Lam(t))
    EvalRequest(
      language,
      protocol,
      FlatProgram.script(version, script),
      Vector.fill(arguments)(PlutusData.unit),
      PlutusBoundaryCorpus.costModel(language, protocol.min(11)),
      budget
    )

  /** The class of a result, as the shared algebra's cases name it. */
  private def kind(result: EvalResult): String = result match
    case EvalResult.Success(_, _) => "success"
    case EvalResult.Failure(reason, _, _) =>
      reason match
        case EvalFailure.Decode(_)      => "decode"
        case EvalFailure.Unsupported(_) => "unsupported"
        case EvalFailure.OutOfBudget    => "budget"
        case EvalFailure.Script(_)      => "script"
        case EvalFailure.OpenTerm(_)    => "scope"

  /** What `evaluateScriptRestricting` of the `uplc` module spends on `request`, as `ExUnits`. */
  private def spentByLedgerEval(request: EvalRequest): ExUnits =
    val context = LedgerContext
      .make(request.language.evaluatedAs, request.costModel)
      ._2
      .fold(e => fail(e.toString), identity)
    val limit = ExBudget.of(request.budget.steps.toLong, request.budget.mem.toLong)
    LedgerEval.evaluateSerialised(
      request.language,
      ProtocolMajor(request.protocolMajor),
      VerboseMode.Verbose,
      context,
      BudgetMode.Restricting(limit),
      request.script,
      request.args
    ) match
      case ScriptResult.Success(spent, _)    => ExUnits(spent.memory.toBigInt, spent.cpu.toBigInt)
      case ScriptResult.Failure(_, spent, _) => ExUnits(spent.memory.toBigInt, spent.cpu.toBigInt)
      case other                             => fail(other.toString)

  test("a script that returns () succeeds with the budget the ledger interface spends") {
    val unitRequest = request(unit)
    scarab.evaluate(unitRequest) match
      case EvalResult.Success(spent, _) =>
        assertEquals(spent, spentByLedgerEval(unitRequest))
        assert(spent.mem > 0 && spent.steps > spent.mem, spent.toString)
      case other => fail(other.toString)
  }

  test("deserialiseScript's refusal is a decoding failure, and Malformed from the decoder") {
    val notBytes = Bytes.fromArray(Array(0x01.toByte))
    scarab.evaluate(request(unit).copy(script = notBytes)) match
      case EvalResult.Failure(EvalFailure.Decode(ScriptProblem.Uplc(error)), spent, logs) =>
        assertEquals(error, ScriptDecodeError.ExpectedBytes)
        assertEquals(spent, ExUnits.zero)
        assertEquals(logs, Vector.empty)
      case other => fail(other.toString)
    scarab.validate(PlutusLanguage.V3, 10, notBytes) match
      case Left(
            ScriptDecodeFailure.Malformed(ScriptProblem.Uplc(ScriptDecodeError.ExpectedBytes))
          ) =>
        ()
      case other => fail(other.toString)
    assertEquals(scarab.validate(PlutusLanguage.V3, 10, request(unit).script), Right(()))
  }

  test("a program version the language lacks at the protocol is a decoding failure") {
    // version 1.1.0 is not a PlutusV1 program's before protocol 11
    // (`PlutusLedgerApi/Common/Eval.hs:123-127`, plutus 1.70.0.0)
    scarab.evaluate(request(unit, PlutusLanguage.V1, 7)) match
      case EvalResult.Failure(EvalFailure.Decode(ScriptProblem.UplcVersion(_)), _, _) => ()
      case other => fail(other.toString)
    // the decoder does not check the version: it is the evaluation's check
    assertEquals(
      scarab.validate(PlutusLanguage.V1, 7, request(unit, PlutusLanguage.V1, 7).script),
      Right(())
    )
  }

  test("a free variable is OpenTerm with its de Bruijn index") {
    // `Var(5)` under the script's one context lambda: the index the scope check reports
    scarab.evaluate(request(Var(5))) match
      case EvalResult.Failure(EvalFailure.OpenTerm(index), _, _) => assertEquals(index, BigInt(5))
      case other                                                 => fail(other.toString)
  }

  test(
    "plutus 1.72.0.0: a free variable in a case branch never taken is OpenTerm from protocol 12 only"
  ) {
    // `\ctx -> case (constr 0 []) [(), x9]`: the machine takes the first branch
    val body = Case(Constr(0, Vector.empty), Vector(unit, Var(9)))
    val leios = ScarabEvaluator.forRelease(PlutusRelease.Plutus1_72)
    def openAt12(): Unit = leios.evaluate(request(body, protocol = 12)) match
      case EvalResult.Failure(EvalFailure.OpenTerm(index), spent, _) =>
        assertEquals(index, BigInt(9))
        assertEquals(spent, ExUnits.zero)
      case other => fail(other.toString)
    // one interpreter, one script: the program kept for one protocol is not the one of the other
    assertEquals(kind(leios.evaluate(request(body, protocol = 11))), "success")
    openAt12()
    assertEquals(kind(leios.evaluate(request(body, protocol = 11))), "success")
    openAt12()
    assertEquals(
      leios.validate(PlutusLanguage.V3, 12, request(body, protocol = 12).script),
      Right(())
    )
    // plutus 1.71.0.0 never enters a case: the same script succeeds at both
    Vector(11, 12).foreach(p =>
      assertEquals(kind(scarab.evaluate(request(body, protocol = p))), "success")
    )
  }

  test("an overspent budget is OutOfBudget, having spent what the ledger interface spends") {
    val overspent = request(unit, budget = ExUnits(0, 0))
    scarab.evaluate(overspent) match
      case EvalResult.Failure(EvalFailure.OutOfBudget, spent, _) =>
        assertEquals(spent, spentByLedgerEval(overspent))
      case other => fail(other.toString)
  }

  test("the error term fails the script with the reference's EvaluationError") {
    scarab.evaluate(request(Error)) match
      case EvalResult.Failure(EvalFailure.Script(ScriptFailure.Uplc(error, _)), _, _) =>
        assert(error.isInstanceOf[EvaluationError.Cek], error.toString)
      case other => fail(other.toString)
  }

  test("a V3 script that returns other than () fails the script") {
    scarab.evaluate(request(integer(1))) match
      case EvalResult.Failure(
            EvalFailure.Script(ScriptFailure.Uplc(EvaluationError.InvalidReturnValue, _)),
            _,
            _
          ) =>
        ()
      case other => fail(other.toString)
    assertEquals(
      kind(scarab.evaluate(request(integer(1), PlutusLanguage.V2, 9, (1, 0, 0)))),
      "success"
    )
  }

  test(
    "protocol 12 is evaluated as plutus 1.71.0.0 evaluates it, by the evaluator and the decoder"
  ) {
    Vector(PlutusLanguage.V3, PlutusLanguage.V4).foreach { language =>
      val dijkstra = request(unit, language, protocol = 12)
      assertEquals(kind(scarab.evaluate(dijkstra)), "success", s"$language")
      assertEquals(scarab.validate(language, 12, dijkstra.script), Right(()), s"$language")
    }
  }

  test("a budget beyond 64 bits gives no verdict") {
    val huge = ExUnits(BigInt(Long.MaxValue) + 1, 1)
    scarab.evaluate(request(unit, budget = huge)) match
      case EvalResult.Failure(EvalFailure.Unsupported(BackendFailure.BudgetOutOfRange(b)), _, _) =>
        assertEquals(b, huge)
      case other => fail(other.toString)
  }

  test("an exception inside the own evaluator gives no verdict, never a failure of the script") {
    val thrown = new IllegalStateException("injected")
    ScarabEvaluator.result(ScriptResult.Unavailable(Unavailability.Thrown(thrown))) match
      case EvalResult.Failure(
            EvalFailure.Unsupported(BackendFailure.Uplc(Unavailability.Thrown(cause))),
            _,
            _
          ) =>
        assert(cause eq thrown)
      case other => fail(other.toString)
  }

  test("whatever reaches the adapter is no verdict: a stack overflow, an exception, a JVM error") {
    def outcome(fault: Throwable): BackendFailure =
      ScarabEvaluator
        .guarded[Either[BackendFailure, Unit]](Left(_))(throw fault)
        .fold(identity, _ => fail(s"$fault: no failure"))
    assertEquals(outcome(new StackOverflowError("injected")), BackendFailure.StackExhausted)
    val exception = new IllegalStateException("injected")
    assertEquals(outcome(exception), BackendFailure.Uplc(Unavailability.Thrown(exception)))
    for fault <- Vector(
        new UnsatisfiedLinkError("injected"),
        new ExceptionInInitializerError("injected"),
        new OutOfMemoryError("injected")
      )
    do assertEquals(outcome(fault), BackendFailure.Defect(fault), fault.getClass.getName)
  }

  test("the text of a failure about a deep constant names its cases, on a small stack") {
    val deep = nestedEmptyList(5000)
    // a list of 5,000 nested list types where addInteger takes an integer: the unlifting refuses
    // the constant's type, which the failure holds (protocol 10 bounds no type)
    val result = scarab.evaluate(request(Ap(Ap(Builtin(0), deep), integer(1))))
    val (text, _) = xyz.kd5ujc.scarab.uplc.SmallStack.run(
      (
        result match
          case EvalResult.Failure(reason, _, _) => reason.message
          case other                            => fail(s"not a failure: $other")
        ,
        result.toString
      )
    )
    assertEquals(text, "CekError Builtin AddInteger Unlifting WrongType")
    // from protocol 11 the decoder refuses a constant type of more than 32 tags first
    val bounded = scarab.evaluate(request(Case(deep, Vector(unit, unit, unit)), protocol = 11))
    assertEquals(
      xyz.kd5ujc.scarab.uplc.SmallStack.run(bounded match
        case EvalResult.Failure(reason, _, _) => reason.message
        case other                            => fail(s"not a failure: $other")),
      "script does not decode: deserialiseScript refused it: Flat Refused"
    )
  }
