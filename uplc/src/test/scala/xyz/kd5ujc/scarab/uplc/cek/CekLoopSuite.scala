// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.cek

import org.scalacheck.{Gen, Prop}
import org.scalacheck.Prop.forAll
import xyz.kd5ujc.scarab.uplc.{DefaultFun, SemanticsVariant, SmallStack, Term}
import xyz.kd5ujc.scarab.uplc.builtin.{Argument, CostingFunction, MachineValue}
import xyz.kd5ujc.scarab.uplc.cost.{
  CekConformance,
  CostStream,
  DefaultCostModels,
  ExBudget,
  MachineCosts
}
import xyz.kd5ujc.scarab.uplc.cek.Terms.*

/** The machine's loop as #1582 shaped it, against [[PresentCekMachine]], a machine whose loop
  * matches each term twice, counts and spends a step before the step acts and makes a frame for
  * every operand: on generated closed terms with `constr`, `case`, `trace`, failing builtins,
  * variables that are not bound and `error`, and on loops past the slippage, every report must
  * agree in its result, its failure and the term it is about, its logs and its budget. Each is run
  * counting and then within every limit of CPU, or of memory, from none to one more than it spends,
  * so that the budget runs out at every step and at every element of a builtin's cost; and terms as
  * deep as a script may make them are run on a small stack. Each step kind costs a different
  * amount, so a step charged as another kind shows.
  */
final class CekLoopSuite extends munit.ScalaCheckSuite:
  override def scalaCheckTestParameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(150)

  /** Kind `k` (in `StepKind` order) costs `k+1` CPU and `k+1` memory; the start-up one of each. */
  private val steps: MachineCosts =
    MachineCosts(ExBudget.of(1, 1), kind => ExBudget.of(kind.ordinal + 1, kind.ordinal + 1))

  /** The stub builtins, each costing a stream of two small elements, so that a sweep of every limit
    * runs out inside a builtin's cost too.
    */
  private val stubs: MachineParameters =
    val twice: CostingFunction = new CostingFunction:
      def apply[V](arguments: Vector[Argument[V]])(using MachineValue[V]): CostStream =
        CostStream.of(ExBudget.of(2, 1), ExBudget.of(3, 2))
    StubBuiltins.parameters(steps).copy(builtins = StubBuiltins.builtins.copy(costing = _ => twice))

  /** The builtins of variants C and G, costed by their default cost models, and the small step
    * costs: their saturated applications take the machine's held path.
    */
  private lazy val chain: Vector[MachineParameters] =
    Vector(SemanticsVariant.C, SemanticsVariant.G).map(v =>
      CekConformance
        .machine(DefaultCostModels.costs(v), CaserBuiltin.WithData)
        .copy(costs = steps)
    )

  private val stubFunctions: Vector[DefaultFun] =
    Vector(
      DefaultFun.AddInteger,
      DefaultFun.SubtractInteger,
      DefaultFun.LessThanEqualsInteger,
      DefaultFun.IfThenElse,
      DefaultFun.Trace,
      DefaultFun.DivideInteger
    )

  private val chainFunctions: Vector[DefaultFun] =
    stubFunctions ++ Vector(
      DefaultFun.EqualsInteger,
      DefaultFun.ChooseList,
      DefaultFun.MkCons,
      DefaultFun.HeadList,
      DefaultFun.TailList,
      DefaultFun.NullList
    )

  /** A term with `scope` enclosing binders: mostly variables they bind, sometimes one they do not.
    */
  private def leaf(scope: Int, functions: Vector[DefaultFun]): Gen[Term] =
    Gen.frequency(
      (if scope > 0 then 8 else 0) -> Gen.choose(1, scope.max(1)).map(i => v(i.toLong)),
      1 -> Gen.choose(scope + 1, scope + 2).map(i => v(i.toLong)),
      3 -> Gen.choose(-2, 3).map(n => int(n)),
      1 -> Gen.oneOf(bool(true), bool(false), unit, con(StubBuiltins.string("s"))),
      3 -> Gen.oneOf(functions).map(builtin),
      1 -> Gen.const(error)
    )

  private def closed(depth: Int, scope: Int, functions: Vector[DefaultFun]): Gen[Term] =
    if depth <= 0 then leaf(scope, functions)
    else
      val sub = closed(depth - 1, scope, functions)
      val fields = Gen.choose(0, 3).flatMap(Gen.listOfN(_, sub))
      Gen.frequency(
        3 -> leaf(scope, functions),
        3 -> closed(depth - 1, scope + 1, functions).map(lam),
        1 -> sub.map(delay),
        2 -> sub.map(force),
        5 -> Gen.zip(sub, sub).map((f, a) => app(f, a)),
        1 -> Gen
          .zip(Gen.frequency(6 -> Gen.choose(0L, 3L), 1 -> Gen.const(-1L)), fields)
          .map((tag, fs) => constr(tag, fs*)),
        1 -> Gen.zip(sub, fields).map((s, bs) => caseOf(s, bs*))
      )

  /** [[countdown]] with `trace` in each round: a log per round. */
  private def traced(n: Int): Term =
    val body = lam(
      lam(
        ifThenElse(
          app(builtin(DefaultFun.LessThanEqualsInteger), v(1), int(0)),
          int(0),
          app(
            force(builtin(DefaultFun.Trace)),
            con(StubBuiltins.string(s"round")),
            app(v(2), app(builtin(DefaultFun.AddInteger), v(1), int(-1)))
          )
        )
      )
    )
    app(fix, body, int(n))

  /** Loops past the slippage, some of which log, or fail at their end; the steps of `forceDelay`
    * put its last term, a variable not bound or `error`, at every step around the 200th.
    */
  private val loops: Gen[Term] =
    Gen.oneOf(
      Gen.choose(0, 12).map(n => countdown(n)),
      Gen.choose(0, 5).map(n => constrSum(n)),
      Gen.choose(0, 8).map(traced),
      Gen.choose(0, 8).map(n => app(builtin(DefaultFun.DivideInteger), int(n), countdown(n))),
      Gen.choose(94, 106).map(n => forceDelay(n, int(n))),
      Gen.choose(94, 106).map(n => forceDelay(n, error)),
      Gen.choose(94, 106).map(n => forceDelay(n, v(1))),
      Gen.choose(94, 106).map(n => app(lam(forceDelay(n, v(2))), unit))
    )

  private def resultOf(report: CekReport): Either[CekError, Term] = report.result match
    case CekResult.Failure(failure) => Left(failure.error)
    case success: CekResult.Success => Right(success.term)

  private def causeOf(report: CekReport): Option[Term] = report.result match
    case CekResult.Failure(failure) => failure.cause.map(_.term)
    case _: CekResult.Success       => None

  /** The two machines on `term`, expectation by expectation. */
  private def agree(parameters: MachineParameters, mode: BudgetMode, term: Term): Prop =
    val now = CekMachine.run(parameters, mode, term)
    val before = PresentCekMachine.run(parameters, mode, term)
    (Prop(resultOf(now) == resultOf(before)) :|
      s"result: ${resultOf(now)} where the present machine gives ${resultOf(before)}") &&
    (Prop(now.logs == before.logs) :|
      s"logs: ${now.logs} where the present machine gives ${before.logs}") &&
    (Prop(now.budget == before.budget) :|
      s"budget: ${now.budget} where the present machine gives ${before.budget}") &&
    (Prop(causeOf(now) == causeOf(before)) :|
      s"failure's cause: ${causeOf(now)} where the present machine gives ${causeOf(before)}")

  /** Counting, then within each limit of `limits` (the budget `term` spends counting), the first
    * that disagrees named.
    */
  private def swept(
      parameters: MachineParameters,
      term: Term,
      limits: ExBudget => Iterator[ExBudget]
  ): Prop =
    val spent = PresentCekMachine.run(parameters, BudgetMode.Counting, term).budget.spent
    val modes = Iterator(BudgetMode.Counting) ++ limits(spent).map(BudgetMode.Restricting(_))
    modes
      .map(mode => agree(parameters, mode, term) :| s"mode: $mode")
      .find(p => !p(Gen.Parameters.default).success)
      .getOrElse(Prop.passed) :| s"term: $term"

  private val plenty: Long = Long.MaxValue / 4

  /** Every CPU limit from none to one more than is spent, with memory to spare. */
  private def everyCpu(spent: ExBudget): Iterator[ExBudget] =
    Iterator.range(0L, spent.cpu.toLong + 2L).map(cpu => ExBudget.of(cpu, plenty))

  /** Every memory limit from none to one more than is spent, with CPU to spare. */
  private def everyMemory(spent: ExBudget): Iterator[ExBudget] =
    Iterator.range(0L, spent.memory.toLong + 2L).map(memory => ExBudget.of(plenty, memory))

  property("generated terms, with the stub builtins, at every CPU limit") {
    forAll(closed(5, 0, stubFunctions))(term => swept(stubs, term, everyCpu))
  }

  property("loops past the slippage, with the stub builtins, at every CPU limit") {
    forAll(loops)(term => swept(stubs, term, everyCpu))
  }

  property("generated terms, with the chain's builtins and cost models, at every memory limit") {
    forAll(Gen.oneOf(chain), closed(5, 0, chainFunctions))((parameters, term) =>
      swept(parameters, term, everyMemory)
    )
  }

  property("loops past the slippage, with the chain's builtins, at every memory limit") {
    forAll(Gen.oneOf(chain), loops)((parameters, term) => swept(parameters, term, everyMemory))
  }

  /** What the properties are to reach: each outcome, logs, and the counted steps spent. */
  private enum Reached:
    case Value, OutOfBudget, Unbound, ErrorTerm, BuiltinFailure, CaseFailure, ApplyFailure,
      ForceFailure, Logs, Spent

  private def reached(report: CekReport): Reached = report.result match
    case _: CekResult.Success => Reached.Value
    case CekResult.Failure(failure) =>
      failure.error match
        case CekError.OutOfBudget(_)       => Reached.OutOfBudget
        case CekError.OpenTermEvaluated(_) => Reached.Unbound
        case CekError.ErrorTerm            => Reached.ErrorTerm
        case CekError.Builtin(_, _)        => Reached.BuiltinFailure
        case CekError.MissingCaseBranch(_) | CekError.NonConstrScrutinized |
            CekError.CaseBuiltin(_) =>
          Reached.CaseFailure
        case CekError.NonFunctionalApplication | CekError.UnexpectedBuiltinTermArgument =>
          Reached.ApplyFailure
        case CekError.NonPolymorphicInstantiation | CekError.BuiltinTermArgumentExpected =>
          Reached.ForceFailure

  /** A stop that counts how often it is asked, once each time the counted steps are spent. */
  private final class Asked extends Stop[Nothing]:
    val times = java.util.concurrent.atomic.AtomicLong(0)
    def apply(): Option[Nothing] =
      times.incrementAndGet()
      None

  test("the generated terms and loops reach every outcome the properties compare") {
    val cases = Gen.zip(Gen.oneOf(closed(5, 0, stubFunctions), loops), Gen.choose(0L, 3000L))
    val seen = Iterator
      .iterate(org.scalacheck.rng.Seed(1582L))(_.next)
      .take(3000)
      .flatMap { seed =>
        val (term, cpu) = cases.pureApply(Gen.Parameters.default, seed)
        val asked = Asked()
        val counted = CekMachine.runUntil(stubs, BudgetMode.Counting, term, asked) match
          case report: CekReport => report
        val limited = CekMachine.run(stubs, BudgetMode.Restricting(ExBudget.of(cpu, plenty)), term)
        Iterator(reached(counted), reached(limited)) ++
          Option.when(counted.logs.nonEmpty)(Reached.Logs) ++
          Option.when(asked.times.get > 0)(Reached.Spent)
      }
      .toSet
    assertEquals(seen, Reached.values.toSet)
  }

  /** Terms as deep as a script may make them: frames of every kind, environments and values. */
  private val Depth = 100000
  private val identityTerm: Term = lam(v(1))
  private val deep: Vector[(String, Term)] =
    Vector(
      "force and delay" -> forceDelay(Depth, unit),
      "arguments of arguments" -> nest(Depth, int(1))(t => app(identityTerm, t)),
      "functions of functions" -> nest(Depth, identityTerm)(f => app(f, identityTerm)),
      "forces of forces" -> nest(Depth, nest(Depth, unit)(delay))(force),
      "an environment" -> (1 to Depth).foldLeft(v(Depth.toLong))((t, k) => app(lam(t), int(k))),
      "constr in constr" -> nest(Depth, unit)(t => constr(0, t)),
      "case on case" -> nest(Depth, unit)(t => caseOf(constr(0), t)),
      "a failure at the bottom" -> nest(Depth, error)(t => app(identityTerm, t))
    )

  test("terms as deep as a script may make them, on a small stack, counting and within a limit") {
    deep.foreach { (name, term) =>
      SmallStack.run {
        val spent = PresentCekMachine.run(stubs, BudgetMode.Counting, term).budget.spent
        val half = ExBudget.of(spent.cpu.toLong / 2, spent.memory.toLong / 2)
        Vector(BudgetMode.Counting, BudgetMode.Restricting(half)).foreach { mode =>
          val now = CekMachine.run(stubs, mode, term)
          val before = PresentCekMachine.run(stubs, mode, term)
          assertEquals(resultOf(now), resultOf(before), s"$name, $mode: result")
          assertEquals(now.budget, before.budget, s"$name, $mode: budget")
          assertEquals(causeOf(now), causeOf(before), s"$name, $mode: cause")
        }
      }
    }
  }
