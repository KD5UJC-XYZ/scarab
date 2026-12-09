// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.cek

import xyz.kd5ujc.scarab.uplc.PlutusRelease
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.uplc.{
  Constant,
  DefaultFun,
  DefaultUni,
  PlutusData,
  SemanticsVariant,
  Signature,
  Term
}
import xyz.kd5ujc.scarab.uplc.builtin.{
  BuiltinFailure,
  Builtins,
  DataShape,
  ErrorClass,
  EvaluationFailure,
  Fast,
  UnliftingBound
}
import xyz.kd5ujc.scarab.uplc.builtin.core.{CoreUnlifting, CoreVariant}
import xyz.kd5ujc.scarab.uplc.cost.{
  CekConformance,
  DefaultCostModels,
  ExBudget,
  SatInt,
  Spender,
  VariantCosts
}
import xyz.kd5ujc.scarab.uplc.cek.CekValue.{VCon, VLamAbs}
import xyz.kd5ujc.scarab.uplc.cek.Terms.*

/** The success-only forms of #1582, builtin by builtin and variant by variant, on the outcomes that
  * apply to each: its plain success, a constant of another type and a value that is not a constant
  * at each of its constant parameters, a value that is not a constant for its opaque ones, an
  * argument past each bound the variant puts on it, the failures of its denotation (an empty list,
  * a zero divisor, a `Data` node of another constructor, an element of another type, a constructor
  * tag that is negative or past `Word64`), a `force` too few, an argument too few, and a limit one
  * unit of CPU, and separately one of memory, short of its cost.
  *
  * Each case names the outcome it expects. The machine's report must be that outcome, and agree in
  * its result, its logs, its budget and its failure's cause with that of the machine before #1411
  * ([[PresentCekMachine]] with [[PresentBuiltins]]), which shares none of the code that takes a
  * saturated application now. Where the application is saturated, the builtin's form must give a
  * result for a plain success and decline everything else.
  */
final class FastApplicationCasesSuite extends munit.FunSuite:
  /** Plutus 1.71.0.0, the release of the corpora and machines these cases use. */
  private given PlutusRelease = PlutusRelease.Plutus1_71

  import DefaultFun.*

  private val variants: Vector[SemanticsVariant] = SemanticsVariant.values.toVector

  private lazy val costs: Map[SemanticsVariant, VariantCosts] =
    variants.map(v => v -> DefaultCostModels.costs(v)).toMap

  private lazy val now: Map[SemanticsVariant, MachineParameters] =
    variants.map(v => v -> CekConformance.machine(costs(v), CaserBuiltin.WithData)).toMap

  private lazy val present: Map[SemanticsVariant, MachineParameters] =
    variants.map(v => v -> PresentBuiltins.machine(costs(v), CaserBuiltin.WithData)).toMap

  /** An argument: a constant, or a value that is not one (a `lam`). */
  private enum Arg:
    case Con(constant: Constant)
    case NotConstant

  private enum Component:
    case Cpu, Memory

  /** The outcome a case expects. */
  private enum Expected:
    /** A value, the form applying. */
    case Value

    /** A value, with no saturated application: the form is not asked. */
    case Partial

    /** An unlifting error of the class, raised before or after the cost. */
    case Refused(errorClass: ErrorClass)

    /** A failure of the denotation. */
    case Failed(failure: EvaluationFailure)

    /** An error of the machine before the application. */
    case Machine(error: CekError)

    /** Out of budget at the builtin's cost, one unit short in `component`. */
    case Exhausted(component: Component)

  private final case class Case(
      label: String,
      forces: Int,
      arguments: List[Arg],
      mode: BudgetMode,
      expected: Expected
  )

  private def integer(n: BigInt): Constant = Constant.Integer(n)
  private def text(s: String): Constant = Constant.ByteString(Bytes.wrap(s.getBytes("UTF-8")))
  private def data(d: PlutusData): Constant = Constant.Data(d)
  private def integers(ns: Int*): Constant =
    Constant.List
      .of(DefaultUni.Integer, ns.toVector.map(n => Constant.Integer(n)))
      .fold(e => throw IllegalStateException(e.toString), identity)
  private val i1: PlutusData = PlutusData.I(1)
  private val b0: PlutusData = PlutusData.B(Bytes.empty)

  /** The arguments of a plain success of `f`, in order, one list for each case of its result. */
  private def fitting(f: DefaultFun): List[List[Constant]] = f match
    case HeadList | TailList => List(List(integers(1, 2)))
    case FstPair | SndPair   => List(List(Constant.Pair(integer(1), text("ab"))))
    case ChooseList =>
      List(List(integers(1), integer(1), integer(2)), List(integers(), integer(1), integer(2)))
    case MkCons => List(List(integer(0), integers(1, 2)))
    case IfThenElse =>
      List(
        List(Constant.Bool(true), integer(1), integer(2)),
        List(Constant.Bool(false), integer(1), integer(2))
      )
    case UnConstrData => List(List(data(PlutusData.Constr(3, Vector(i1)))))
    case UnMapData    => List(List(data(PlutusData.Map(Vector((i1, b0))))))
    case UnListData   => List(List(data(PlutusData.List(Vector(i1)))))
    case UnIData      => List(List(data(PlutusData.I(7))))
    case UnBData      => List(List(data(PlutusData.B(Bytes.wrap(Array[Byte](1, 2))))))
    case ChooseData =>
      List(
        PlutusData.Constr(0, Vector.empty),
        PlutusData.Map(Vector.empty),
        PlutusData.List(Vector.empty),
        i1,
        b0
      ).map(d => data(d) :: (1 to 5).toList.map(n => integer(n)))
    case EqualsData => List(List(data(i1), data(i1)), List(data(i1), data(b0)))
    case MkPairData => List(List(data(i1), data(b0)))
    case IData      => List(List(integer(5)))
    case BData      => List(List(text("ab")))
    case ListData   => List(List(Constant.List.OfData(Vector(i1))))
    case ConstrData => List(List(integer(2), Constant.List.OfData(Vector(i1))))
    case EqualsInteger | LessThanInteger | LessThanEqualsInteger =>
      List(List(integer(5), integer(7)), List(integer(7), integer(7)), List(integer(7), integer(5)))
    case AddInteger       => List(List(integer(5), integer(7)))
    case ModInteger       => List(List(integer(7), integer(3)), List(integer(-7), integer(3)))
    case EqualsByteString => List(List(text("ab"), text("ab")), List(text("ab"), text("ac")))
    case other            => fail(s"$other has no form")

  /** A constant past `bound`. */
  private def past(bound: UnliftingBound): Constant = bound match
    case UnliftingBound.CInteger    => integer(BigInt(2).pow(262143))
    case UnliftingBound.CByteString => Constant.ByteString(Bytes.wrap(Array.fill(65537)(0)))
    case UnliftingBound.Word64      => integer(BigInt(2).pow(64))
    case UnliftingBound.Int | UnliftingBound.Int64 => integer(BigInt(2).pow(63))
    case UnliftingBound.Word8                      => integer(256)

  /** The failures of `f` 's denotation, as arguments in order and the failure. */
  private def failures(f: DefaultFun): List[(String, List[Arg], Expected)] =
    def con(cs: Constant*): List[Arg] = cs.toList.map(Arg.Con(_))
    def wrong(shape: DataShape, d: PlutusData) =
      (
        s"a node of another constructor than $shape",
        con(data(d)),
        Expected.Failed(
          EvaluationFailure.UnexpectedData(shape)
        )
      )
    f match
      case HeadList | TailList =>
        List(("an empty list", con(integers()), Expected.Failed(EvaluationFailure.EmptyList)))
      case ModInteger =>
        List(
          (
            "a zero divisor",
            con(integer(7), integer(0)),
            Expected.Failed(EvaluationFailure.DivisionByZero)
          )
        )
      case UnConstrData => List(wrong(DataShape.Constr, i1))
      case UnMapData    => List(wrong(DataShape.Map, i1))
      case UnListData   => List(wrong(DataShape.List, i1))
      case UnIData      => List(wrong(DataShape.I, b0))
      case UnBData      => List(wrong(DataShape.B, i1))
      case MkCons =>
        List(
          (
            "an element of another type",
            con(text(""), integers(1)),
            Expected.Refused(ErrorClass.Structural)
          )
        )
      case FstPair | SndPair =>
        List(("a list for a pair", con(integers(1)), Expected.Refused(ErrorClass.Structural)))
      case _ => Nil

  /** The constructor tags of `constrData` the variants differ on: refused past `Word64` in D to G,
    * a tag of any `Integer` before.
    */
  private def tags(v: SemanticsVariant): List[(String, List[Arg], Expected)] =
    val bounded = CoreVariant.of(v).ensurableByteString
    List(BigInt(-1), BigInt(2).pow(64)).map(tag =>
      (
        s"the constructor tag $tag",
        List(Arg.Con(integer(tag)), Arg.Con(Constant.List.OfData(Vector(i1)))),
        if bounded then Expected.Refused(ErrorClass.Operational) else Expected.Value
      )
    )

  private val unlimited: Long = Long.MaxValue / 4

  private def heldOf(arguments: List[Arg]): List[CekValue] =
    arguments.reverse.map {
      case Arg.Con(c)      => VCon(c)
      case Arg.NotConstant => VLamAbs(v(1), Env.empty)
    }

  private def termOf(argument: Arg): Term = argument match
    case Arg.Con(c)      => con(c)
    case Arg.NotConstant => lam(v(1))

  /** The machine's spender of a mode (`CekMachine`'s `spend` and `exhausted`). */
  private final class ModeSpender(restricting: Boolean) extends Spender:
    def spend(budget: ExBudget, cpu: SatInt, memory: SatInt): ExBudget =
      if restricting then ExBudget(budget.cpu - cpu, budget.memory - memory)
      else ExBudget(budget.cpu + cpu, budget.memory + memory)
    def exhausted(budget: ExBudget): Boolean =
      restricting && (budget.cpu < SatInt.zero || budget.memory < SatInt.zero)

  /** The cost of `f` on `arguments` under `builtins`. */
  private def costOf(builtins: Builtins, f: DefaultFun, arguments: List[Arg]): ExBudget =
    builtins
      .held(f)
      .fold(ExBudget.zero)(_.costing.spend(f, heldOf(arguments), ExBudget.zero, ModeSpender(false)))

  /** Every case of `f` under `v`. */
  private def cases(v: SemanticsVariant, f: DefaultFun): List[Case] =
    val signature = f.signature
    val forces = signature.forces
    val fits = fitting(f).map(_.map(Arg.Con(_)))
    val fit = fits.head
    val startup = costs(v).machineCosts.startup
    val cost = costOf(now(v).builtins, f, fit)
    def at(i: Int, a: Arg): List[Arg] = fit.updated(i, a)
    val constants = signature.parameters.zipWithIndex.collect {
      case (Signature.Parameter.Constant(_), i) => i
    }.toList
    val opaque = signature.parameters.zipWithIndex.collect {
      case (Signature.Parameter.Opaque(_), i) =>
        i
    }.toList
    def counting(label: String, arguments: List[Arg], expected: Expected) =
      Case(label, forces, arguments, BudgetMode.Counting, expected)
    val successes =
      fits.zipWithIndex.map((a, k) => counting(s"plain success $k", a, Expected.Value))
    val types = constants.map(i =>
      counting(
        s"a unit at $i",
        at(i, Arg.Con(Constant.Unit)),
        Expected.Refused(ErrorClass.Structural)
      )
    )
    val notConstants = constants.map(i =>
      counting(
        s"not a constant at $i",
        at(i, Arg.NotConstant),
        Expected.Refused(ErrorClass.Structural)
      )
    )
    val opaques =
      if opaque.isEmpty then Nil
      else
        List(
          counting(
            "no constant for the opaque parameters",
            opaque.foldLeft(fit)((a, i) => a.updated(i, Arg.NotConstant)),
            Expected.Value
          )
        )
    val bounds = CoreUnlifting
      .bounds(CoreVariant.of(v), f)
      .toList
      .sortBy(_._1)
      .map((i, bound) =>
        counting(
          s"past $bound at $i",
          at(i, Arg.Con(past(bound))),
          Expected.Refused(ErrorClass.Operational)
        )
      )
    val denotation = failures(f).map((label, a, e) => counting(label, a, e))
    val constrTags = if f == ConstrData then tags(v).map((l, a, e) => counting(l, a, e)) else Nil
    val shapes = List(
      counting("an argument too few", fit.dropRight(1), Expected.Partial)
    ) ++ Option
      .when(forces > 0)(
        Case(
          "a force too few",
          forces - 1,
          fit,
          BudgetMode.Counting,
          Expected.Machine(CekError.UnexpectedBuiltinTermArgument)
        )
      )
      .toList
    val exhausted = List(
      Case(
        "a limit one unit of CPU short of the cost",
        forces,
        fit,
        BudgetMode.Restricting(
          ExBudget.of(startup.cpu.toLong + cost.cpu.toLong - 1L, unlimited)
        ),
        Expected.Exhausted(Component.Cpu)
      ),
      Case(
        "a limit one unit of memory short of the cost",
        forces,
        fit,
        BudgetMode.Restricting(
          ExBudget.of(unlimited, startup.memory.toLong + cost.memory.toLong - 1L)
        ),
        Expected.Exhausted(Component.Memory)
      )
    )
    successes ++ types ++ notConstants ++ opaques ++ bounds ++ denotation ++ constrTags ++ shapes ++
      exhausted

  private def resultOf(report: CekReport): Either[CekError, Term] = report.result match
    case CekResult.Failure(failure) => Left(failure.error)
    case success: CekResult.Success => Right(success.term)

  private def causeOf(report: CekReport): Option[Term] = report.result match
    case CekResult.Failure(failure) => failure.cause.map(_.term)
    case _: CekResult.Success       => None

  /** Whether `report` is the outcome `expected` of an application of `f`. */
  private def reaches(f: DefaultFun, expected: Expected, report: CekReport): Boolean =
    (expected, resultOf(report)) match
      case (Expected.Value | Expected.Partial, Right(_)) => true
      case (Expected.Refused(c), Left(CekError.Builtin(g, BuiltinFailure.Unlifting(failure)))) =>
        g == f && failure.errorClass == c
      case (Expected.Failed(e), Left(CekError.Builtin(g, BuiltinFailure.Evaluation(failure)))) =>
        g == f && failure == e
      case (Expected.Machine(e), Left(error)) => error == e
      case (Expected.Exhausted(Component.Cpu), Left(CekError.OutOfBudget(left))) =>
        left.cpu == SatInt(-1)
      case (Expected.Exhausted(Component.Memory), Left(CekError.OutOfBudget(left))) =>
        left.memory == SatInt(-1)
      case _ => false

  /** The budget the machine holds when it reaches the application of a case: the limit less the
    * start-up cost, or none spent counting, as no step is spent before the slippage.
    */
  private def budgetAt(v: SemanticsVariant, mode: BudgetMode): (ExBudget, Spender) = mode match
    case BudgetMode.Counting => (ExBudget.zero, ModeSpender(false))
    case BudgetMode.Restricting(limit) =>
      val startup = costs(v).machineCosts.startup
      (ExBudget(limit.cpu - startup.cpu, limit.memory - startup.memory), ModeSpender(true))

  /** The problems of one case, each named. */
  private def problems(v: SemanticsVariant, f: DefaultFun, c: Case): Vector[String] =
    val name = s"$v ${f.name} ${c.label}"
    val term = app(nest(c.forces, builtin(f))(force), c.arguments.map(termOf)*)
    val mine = CekMachine.run(now(v), c.mode, term)
    val before = PresentCekMachine.run(present(v), c.mode, term)
    val saturated = c.forces == f.signature.forces && c.arguments.sizeIs == f.arity
    val form =
      if !saturated then Vector.empty
      else
        val (budget, spender) = budgetAt(v, c.mode)
        val verdict = now(v).builtins.fast(f)(f, heldOf(c.arguments), budget, spender)
        (c.expected, verdict) match
          case (Expected.Value, Fast.Applied(_, _)) => Vector.empty
          case (Expected.Value, Fast.Declined) =>
            Vector(s"$name: the form declines a plain success")
          case (_, Fast.Applied(result, spent)) =>
            Vector(s"$name: the form gives $result, $spent where ${c.expected} is expected")
          case (_, Fast.Declined) => Vector.empty
    Vector(
      Option.unless(reaches(f, c.expected, mine))(
        s"$name: ${resultOf(mine)} where ${c.expected} is expected"
      ),
      Option.unless(resultOf(mine) == resultOf(before))(
        s"$name: result ${resultOf(mine)} where the machine before #1411 gives ${resultOf(before)}"
      ),
      Option.unless(mine.logs == before.logs)(
        s"$name: logs ${mine.logs} where the machine before #1411 gives ${before.logs}"
      ),
      Option.unless(mine.budget == before.budget)(
        s"$name: budget ${mine.budget} where the machine before #1411 gives ${before.budget}"
      ),
      Option.unless(causeOf(mine) == causeOf(before))(
        s"$name: cause ${causeOf(mine)} where the machine before #1411 gives ${causeOf(before)}"
      )
    ).flatten ++ form

  private val covered: Vector[DefaultFun] = Vector(
    HeadList,
    IfThenElse,
    TailList,
    UnConstrData,
    SndPair,
    ChooseList,
    FstPair,
    EqualsInteger,
    UnBData,
    UnIData,
    UnMapData,
    EqualsData,
    MkCons,
    EqualsByteString,
    AddInteger,
    ModInteger,
    IData,
    ChooseData,
    UnListData,
    LessThanInteger,
    MkPairData,
    LessThanEqualsInteger,
    BData,
    ConstrData,
    ListData
  )

  for f <- covered do
    test(s"${f.name}: every outcome that applies to it, in every variant") {
      val found = variants.flatMap(v => cases(v, f).flatMap(problems(v, f, _)))
      assertEquals(found, Vector.empty[String], s"${f.name}: the cases that do not agree")
    }

  test("every builtin and variant has a success, refusals, a bound where it has one, exhaustion") {
    for
      v <- variants
      f <- covered
    do
      val expected = cases(v, f).map(_.expected).toSet
      assert(expected.contains(Expected.Value), s"$v ${f.name}: a plain success")
      assert(expected.contains(Expected.Refused(ErrorClass.Structural)), s"$v ${f.name}: a refusal")
      assert(
        expected.contains(Expected.Exhausted(Component.Cpu)) &&
          expected.contains(Expected.Exhausted(Component.Memory)),
        s"$v ${f.name}: exhaustion in CPU and in memory"
      )
      assertEquals(
        expected.contains(Expected.Refused(ErrorClass.Operational)),
        CoreUnlifting.bounds(CoreVariant.of(v), f).nonEmpty ||
          (f == ConstrData && CoreVariant.of(v).ensurableByteString),
        s"$v ${f.name}: a case past a bound exactly where the variant has one"
      )
  }
