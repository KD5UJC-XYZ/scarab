// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.cek

import xyz.kd5ujc.scarab.uplc.PlutusRelease
import scala.deriving.Mirror
import org.scalacheck.{Gen, Prop}
import org.scalacheck.Prop.forAll
import org.scalacheck.rng.Seed
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.uplc.{
  Constant,
  DefaultFun,
  DefaultUni,
  PlutusData,
  SemanticsVariant,
  Term,
  Word64
}
import xyz.kd5ujc.scarab.uplc.builtin.{
  Argument,
  BuiltinFailure,
  Builtins,
  Costing,
  Denotation,
  ErrorClass,
  Fast,
  FastApplication,
  HeldApplication,
  HeldDenotation,
  MachineValue,
  Outcome,
  UnliftingBound,
  UnliftingCause,
  UnliftingFailure
}
import xyz.kd5ujc.scarab.uplc.builtin.core.CoreUnlifting
import xyz.kd5ujc.scarab.uplc.cost.*
import xyz.kd5ujc.scarab.uplc.flat.FlatGen
import xyz.kd5ujc.scarab.uplc.cek.CekValue.{VBuiltin, VCon, VConstr, VDelay, VLamAbs}
import xyz.kd5ujc.scarab.uplc.cek.Terms.*

/** The success-only forms of the hot core builtins (#1582) against the held forms they stand
  * beside, which the conformance suites hold to the reference: the forms are an Optimisation, so
  * the same applications must give the same outcome with them and without them.
  *
  * For every builtin with a form, in every semantics variant, over the variant's default cost model
  * and over cost models of every shape: arguments that unlift and succeed; constants of another
  * type, values that are not constants, and a count of arguments too small or too large; the
  * failures of the denotations (an empty list, a zero divisor, a `Data` node of another
  * constructor, a constant of another shape, an element of another type); integers and byte strings
  * at and past the variants' bounds, and large enough that their measures matter; and budgets that
  * run out at the builtin. The application alone: a form gives a result exactly when the held forms
  * succeed with no log line within the budget, and then the held forms' result and budget. The
  * machine: each report agrees with that of the machine before #1411 ([[PresentCekMachine]]), which
  * shares no code with the forms or the held forms, in its result, its logs, its budget and its
  * failure's cause. [[FastApplicationCasesSuite]] holds each builtin and variant to the outcomes
  * that apply to it, case by case.
  */
final class FastApplicationSuite extends munit.ScalaCheckSuite:
  /** Plutus 1.71.0.0, the release of the corpora and machines these cases use. */
  private given PlutusRelease = PlutusRelease.Plutus1_71

  override def scalaCheckTestParameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(2000)

  import DefaultFun.*

  /** The builtins with a form. */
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

  private val variants: Vector[SemanticsVariant] = SemanticsVariant.values.toVector

  private lazy val costs: Map[SemanticsVariant, VariantCosts] =
    variants.map(v => v -> DefaultCostModels.costs(v)).toMap

  /** The builtins of `v` costed by `costing`, with the core and the extended denotations. */
  private def builtinsOf(v: SemanticsVariant, costing: Costing): Builtins =
    val meanings = CekConformance.denotations(v)
    Builtins(v, CoreUnlifting.of(v), meanings(_), costing)

  /** `d` with its held form forwarded but for its success-only form, which it then has none of. */
  private def withoutFast(d: Denotation): Denotation = new Denotation:
    def apply[V](arguments: Vector[Argument[V]])(using MachineValue[V]): Outcome[V] = d(arguments)
    override def held: Option[HeldDenotation] = d.held.map(h =>
      new HeldDenotation:
        def applied[V](function: DefaultFun, arguments: List[V])(using
            MachineValue[V]
        ): Outcome[V] = h.applied(function, arguments)
    )

  /** `builtins` with every success-only form hidden: the machine takes each application by the held
    * forms, as before #1582.
    */
  private def heldOnly(builtins: Builtins): Builtins =
    builtins.copy(denotations = f => withoutFast(builtins.denotations(f)))

  /** The machine with the forms, and the parameters of the machine before #1411
    * ([[PresentCekMachine]], [[PresentBuiltins]]), which shares none of the code that takes a
    * saturated application now: the forms, the held forms and their fallback.
    */
  private final case class Machines(fast: MachineParameters, present: MachineParameters)

  private def machinesOf(v: SemanticsVariant, builtins: Builtins): Machines =
    Machines(
      MachineParameters(costs(v).machineCosts, builtins, CaserBuiltin.WithData),
      PresentBuiltins.machine(costs(v), CaserBuiltin.WithData)
    )

  private lazy val defaults: Map[SemanticsVariant, Builtins] =
    variants.map(v => v -> builtinsOf(v, costs(v).costing)).toMap

  // ---------------------------------------------------------------------------------------------
  // Arguments

  private val bound: BigInt = BigInt(2).pow(262143)

  /** Integers: small ones, the variants' bounds (`CInteger`'s `[-2^262143, 2^262143 - 1]`, and
    * `Word64` 's) at and past their ends, and others of many words.
    */
  private val integers: Gen[BigInt] = Gen.frequency(
    6 -> Gen.choose(-300L, 300L).map(BigInt(_)),
    3 -> FlatGen.constantOf(DefaultUni.Integer).map { case Constant.Integer(n) => n; case _ => 0 },
    1 -> Gen.const(BigInt(0)),
    1 -> Gen.oneOf(bound - 1, bound, -bound, -bound - 1),
    1 -> Gen.oneOf(BigInt(2).pow(64) - 1, BigInt(2).pow(64), BigInt(-1), BigInt(Long.MaxValue))
  )

  private def filled(size: Int, byte: Int): Bytes = Bytes.wrap(Array.fill(size)(byte.toByte))

  /** Byte strings, at and past `CByteString`'s 65,536 bytes among them. */
  private val bytes: Gen[Bytes] = Gen.frequency(
    6 -> FlatGen.constantOf(DefaultUni.ByteString).map {
      case Constant.ByteString(b) => b
      case _                      => Bytes.empty
    },
    1 -> Gen.oneOf(65536, 65537).flatMap(n => Gen.oneOf(0, 7).map(filled(n, _)))
  )

  /** `Data` up to two levels deep, of every constructor. */
  private val nested: Gen[PlutusData] =
    FlatGen.constantOf(DefaultUni.Data).map {
      case Constant.Data(d) => d
      case _                => PlutusData.I(0)
    }

  /** `Data` of every constructor, childless and with children, and with many integers in it. */
  private val datas: Gen[PlutusData] = Gen.frequency(
    4 -> nested,
    2 -> Gen.oneOf(
      integers.map(PlutusData.I(_)),
      bytes.map(PlutusData.B(_)),
      Gen.const(PlutusData.Constr(0, Vector.empty)),
      Gen.const(PlutusData.List(Vector.empty)),
      Gen.const(PlutusData.Map(Vector.empty))
    ),
    1 -> Gen
      .choose(1, 150)
      .map(n => PlutusData.List(Vector.tabulate(n)(i => PlutusData.I(BigInt(i) << (i % 130)))))
  )

  private def listOf(uni: DefaultUni, items: Vector[Constant]): Constant.List =
    Constant.List.of(uni, items).fold(e => throw IllegalStateException(e.toString), identity)

  /** Lists of `Data`, of pairs of `Data` and of other types, empty and past the 100 elements a
    * list's measure takes in one piece.
    */
  private val lists: Gen[Constant.List] =
    val length = Gen.frequency(
      3 -> Gen.const(0),
      6 -> Gen.choose(1, 4),
      1 -> Gen.oneOf(99, 100, 101, 250)
    )
    Gen.oneOf(
      Gen
        .zip(length, datas)
        .map((n, d) => listOf(DefaultUni.Data, Vector.fill(n)(Constant.Data(d)))),
      Gen
        .zip(length, datas, datas)
        .map((n, k, v) =>
          listOf(
            DefaultUni.Pair(DefaultUni.Data, DefaultUni.Data),
            Vector.fill(n)(Constant.Pair(Constant.Data(k), Constant.Data(v)))
          )
        ),
      Gen
        .zip(length, integers)
        .map((n, i) =>
          listOf(DefaultUni.Integer, Vector.tabulate(n)(j => Constant.Integer(i + j)))
        ),
      Gen
        .zip(length, bytes)
        .map((n, b) => listOf(DefaultUni.ByteString, Vector.fill(n)(Constant.ByteString(b)))),
      Gen
        .choose(0, 3)
        .map(n =>
          listOf(
            DefaultUni.List(DefaultUni.Bool),
            Vector.fill(n)(listOf(DefaultUni.Bool, Vector(Constant.Bool(true))))
          )
        )
    )

  private val pairs: Gen[Constant] = Gen.oneOf(
    Gen.zip(datas, datas).map((a, b) => Constant.Pair(Constant.Data(a), Constant.Data(b))),
    Gen
      .zip(integers, bytes)
      .map((a, b) => Constant.Pair(Constant.Integer(a), Constant.ByteString(b))),
    Gen.zip(lists, integers).map((a, b) => Constant.Pair(a, Constant.Integer(b)))
  )

  private val notAConstant: Gen[CekValue] = Gen.oneOf(
    VLamAbs(v(1), Env.empty),
    VDelay(int(1), Env.empty),
    VBuiltin.of(AddInteger),
    VConstr(Word64.fromBits(0), Nil)
  )

  /** Anything for an opaque parameter. */
  private val anything: Gen[CekValue] =
    Gen.frequency(4 -> FlatGen.constants.map(VCon(_)), 1 -> notAConstant)

  private def held(gen: Gen[Constant]): Gen[CekValue] = gen.map(VCon(_))

  /** Two of `gen`, often equal and each made apart, so that equality is not identity. */
  private def couple[A](gen: Gen[A], copy: A => A): Gen[(A, A)] =
    Gen.frequency(2 -> Gen.zip(gen, gen), 1 -> gen.map(a => (a, copy(a))))

  /** The arguments of `f` in order, mostly of the types and shapes its success takes. */
  private def fitting(f: DefaultFun): Gen[List[CekValue]] = f match
    case HeadList | TailList => held(lists).map(List(_))
    case FstPair | SndPair   => held(Gen.frequency(4 -> pairs, 1 -> lists)).map(List(_))
    case ChooseList => Gen.zip(held(lists), anything, anything).map((a, b, c) => List(a, b, c))
    case MkCons =>
      for
        xs <- lists
        x <- Gen.frequency(
          4 -> FlatGen.constantOf(xs.elementType),
          1 -> FlatGen.constants
        )
      yield List(VCon(x), VCon(xs))
    case IfThenElse =>
      Gen
        .zip(Gen.oneOf(true, false), anything, anything)
        .map((c, a, b) => List(VCon(Constant.Bool(c)), a, b))
    case UnConstrData | UnMapData | UnListData | UnIData | UnBData =>
      Gen
        .oneOf(
          datas,
          Gen
            .zip(integers, Gen.listOfN(2, datas))
            .map((i, fs) => PlutusData.Constr(i.abs, fs.toVector)),
          Gen.zip(datas, datas).map((k, v) => PlutusData.Map(Vector((k, v)))),
          Gen.listOfN(2, datas).map(ds => PlutusData.List(ds.toVector)),
          integers.map(PlutusData.I(_)),
          bytes.map(PlutusData.B(_))
        )
        .map(d => List(VCon(Constant.Data(d))))
    case ChooseData =>
      Gen.zip(datas, Gen.listOfN(5, anything)).map((d, rest) => VCon(Constant.Data(d)) :: rest)
    case EqualsData | MkPairData =>
      couple(datas, identity).map((a, b) => List(VCon(Constant.Data(a)), VCon(Constant.Data(b))))
    case IData => integers.map(n => List(VCon(Constant.Integer(n))))
    case BData => bytes.map(b => List(VCon(Constant.ByteString(b))))
    case ListData =>
      lists
        .map(xs => Constant.List.OfData(Vector.tabulate(xs.size.min(5))(PlutusData.I(_))))
        .map(xs => List(VCon(xs)))
    case ConstrData =>
      Gen
        .zip(integers, Gen.choose(0, 3), datas)
        .map((i, n, d) =>
          List(VCon(Constant.Integer(i.abs)), VCon(Constant.List.OfData(Vector.fill(n)(d))))
        )
    case EqualsInteger | LessThanInteger | LessThanEqualsInteger | AddInteger =>
      couple(integers, n => n + 0).map((a, b) =>
        List(VCon(Constant.Integer(a)), VCon(Constant.Integer(b)))
      )
    case ModInteger =>
      Gen
        .zip(integers, Gen.frequency(4 -> integers, 1 -> Gen.const(BigInt(0))))
        .map((a, b) => List(VCon(Constant.Integer(a)), VCon(Constant.Integer(b))))
    case EqualsByteString =>
      couple(bytes, b => Bytes.wrap(b.toArray)).map((a, b) =>
        List(VCon(Constant.ByteString(a)), VCon(Constant.ByteString(b)))
      )
    case other => Gen.const(List.fill(other.arity)(VCon(Constant.Unit)))

  /** The arguments of `f` in order: mostly fitting, else one of them a constant of any type or a
    * value that is not a constant, or one too few or too many.
    */
  private def argumentsOf(f: DefaultFun): Gen[List[CekValue]] =
    fitting(f).flatMap { fit =>
      Gen.frequency(
        8 -> Gen.const(fit),
        2 -> Gen
          .zip(
            Gen.choose(0, fit.size - 1),
            Gen.frequency(3 -> held(FlatGen.constants), 1 -> notAConstant)
          )
          .map((i, other) => fit.updated(i, other)),
        1 -> Gen.oneOf(fit.drop(1), fit :+ VCon(Constant.Unit))
      )
    }

  // ---------------------------------------------------------------------------------------------
  // The application alone

  /** The machine's spender of a mode (`CekMachine`'s `spend` and `exhausted`). */
  private final class ModeSpender(restricting: Boolean) extends Spender:
    def spend(budget: ExBudget, cpu: SatInt, memory: SatInt): ExBudget =
      if restricting then ExBudget(budget.cpu - cpu, budget.memory - memory)
      else ExBudget(budget.cpu + cpu, budget.memory + memory)
    def exhausted(budget: ExBudget): Boolean =
      restricting && (budget.cpu < SatInt.zero || budget.memory < SatInt.zero)

  /** What the held forms make of an application, as the machine takes them. */
  private enum Held:
    case Refused(cause: UnliftingCause, errorClass: ErrorClass)
    case Exhausted(spent: ExBudget)
    case Succeeded(result: CekValue, spent: ExBudget, logs: Vector[String])
    case Failed(failure: BuiltinFailure, spent: ExBudget, logs: Vector[String])

  private def heldOutcome(
      held: HeldApplication,
      f: DefaultFun,
      arguments: List[CekValue],
      budget: ExBudget,
      spender: Spender
  ): Held =
    held.unlifting.refusal(f, arguments) match
      case Some(failure) => Held.Refused(failure.cause, failure.errorClass)
      case None =>
        val spent = held.costing.spend(f, arguments, budget, spender)
        if spender.exhausted(spent) then Held.Exhausted(spent)
        else
          held.denotation.applied(f, arguments) match
            case Outcome.Success(result, logs)  => Held.Succeeded(result, spent, logs)
            case Outcome.Failure(failure, logs) => Held.Failed(failure, spent, logs)

  /** The same result: the same constant, or the very argument passed through. */
  private def same(a: CekValue, b: CekValue): Boolean = (a, b) match
    case (VCon(x), VCon(y)) => x == y && x.getClass == y.getClass
    case _                  => a eq b

  /** One application: the variant, the builtin, its arguments as the machine holds them, the budget
    * and whether it restricts.
    */
  private final case class Case(
      builtins: Builtins,
      f: DefaultFun,
      held: List[CekValue],
      budget: ExBudget,
      restricting: Boolean
  ):
    override def toString: String =
      s"${builtins.variant} $f ${held.reverse.mkString("[", ", ", "]")} " +
        s"${if restricting then "restricting, left" else "counting, spent"} $budget"

  /** A budget for `arguments`: counting from what was spent before, or restricting to a limit near
    * the application's cost, so that it may run out there.
    */
  private def budgetFor(
      builtins: Builtins,
      f: DefaultFun,
      held: List[CekValue]
  ): Gen[(ExBudget, Boolean)] =
    val cost = builtins
      .held(f)
      .map(_.costing.spend(f, held, ExBudget.zero, ModeSpender(false)))
      .getOrElse(ExBudget.zero)
    def near(units: Long): Gen[Long] = Gen.frequency(
      1 -> Gen.choose(0L, units.max(0L).min(Long.MaxValue - 1L) + 1L),
      2 -> Gen.const(units),
      1 -> Gen.const((units - 1L).max(0L)),
      1 -> Gen.const(units.min(Long.MaxValue - 1L) + 1L),
      5 -> Gen.const(Long.MaxValue / 4)
    )
    Gen.frequency(
      1 -> Gen.choose(0L, 1000000L).map(n => (ExBudget.of(n, n), false)),
      4 -> Gen
        .zip(near(cost.cpu.toLong), near(cost.memory.toLong))
        .map((c, m) => (ExBudget.of(c, m), true))
    )

  private def caseOf(builtins: Gen[Builtins], functions: Gen[DefaultFun]): Gen[Case] =
    for
      b <- builtins
      f <- functions
      arguments <- argumentsOf(f)
      held = arguments.reverse
      (budget, restricting) <- budgetFor(b, f, held)
    yield Case(b, f, held, budget, restricting)

  /** The form and the held forms on one application, expectation by expectation. */
  private def agreeOn(c: Case): Prop =
    val spender = ModeSpender(c.restricting)
    c.builtins.held(c.f) match
      case None => Prop(false) :| s"${c.f} has no held forms"
      case Some(held) =>
        val reference = heldOutcome(held, c.f, c.held, c.budget, spender)
        val fast = held.fast(c.f, c.held, c.budget, spender)
        (fast, reference) match
          case (Fast.Applied(result, spent), Held.Succeeded(expected, budget, logs)) =>
            (Prop(same(result, expected)) :|
              s"result: $result where the held forms give $expected") &&
            (Prop(spent == budget) :| s"budget: $spent where the held forms leave $budget") &&
            (Prop(logs.isEmpty) :| s"the held forms log $logs where the form logs nothing")
          case (Fast.Applied(result, spent), other) =>
            Prop(false) :| s"the form gives $result, $spent where the held forms give $other"
          case (Fast.Declined, Held.Succeeded(expected, budget, logs)) =>
            Prop(logs.nonEmpty) :|
              s"the form declines a plain success: $expected, $budget, no log line"
          case (Fast.Declined, _) => Prop(true)

  property("every form gives the held forms' result and budget, and only for a plain success") {
    forAll(caseOf(Gen.oneOf(variants).map(defaults), Gen.oneOf(covered))) { c =>
      agreeOn(c) :| s"case: $c"
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Cost models of every shape

  private val coefficient: Gen[SatInt] =
    Gen.frequency(4 -> Gen.choose(0L, 2000L), 1 -> Gen.choose(0L, 3L)).map(SatInt(_))
  private val linear: Gen[Linear[SatInt]] = Gen.zip(coefficient, coefficient).map(Linear(_, _))
  private val linear2: Gen[Linear2[SatInt]] =
    Gen.zip(coefficient, coefficient, coefficient).map(Linear2(_, _, _))
  private val quadratic: Gen[Quadratic[SatInt]] =
    Gen.zip(coefficient, coefficient, coefficient).map(Quadratic(_, _, _))
  private val quadratic2: Gen[Quadratic2[SatInt]] =
    Gen.listOfN(7, coefficient).map(c => Quadratic2(c(0), c(1), c(2), c(3), c(4), c(5), c(6)))
  private val subtracted: Gen[Subtracted[SatInt]] =
    Gen.zip(coefficient, coefficient, coefficient).map(Subtracted(_, _, _))

  private val oneShape: Gen[OneArgument[SatInt]] = Gen.oneOf(
    coefficient.map(OneArgument.ConstantCost(_)),
    linear.map(OneArgument.LinearInX(_)),
    quadratic.map(OneArgument.QuadraticInX(_))
  )

  private def twoShape(depth: Int): Gen[TwoArguments[SatInt]] =
    import TwoArguments.*
    val flat = Gen.oneOf(
      coefficient.map(ConstantCost(_)),
      linear.map(LinearInX(_)),
      linear.map(LinearInY(_)),
      subtracted.map(LinearInY2(_)),
      linear2.map(LinearInXAndY(_)),
      linear.map(AddedSizes(_)),
      subtracted.map(SubtractedSizes(_)),
      linear.map(MultipliedSizes(_)),
      linear.map(MinSize(_)),
      linear.map(MaxSize(_)),
      Gen
        .zip(coefficient, coefficient, coefficient)
        .map((c, i, s) => LinearOnDiagonal(ConstantOrLinear(c, i, s))),
      quadratic.map(QuadraticInY(_)),
      quadratic2.map(QuadraticInXAndY(_)),
      Gen
        .listOfN(4, coefficient)
        .map(c => WithInteractionInXAndY(Interaction(c(0), c(1), c(2), c(3))))
    )
    if depth <= 0 then flat
    else
      Gen.frequency(
        6 -> flat,
        1 -> Gen.zip(coefficient, oneShape).map(ConstOffDiagonal(_, _)),
        1 -> Gen.zip(coefficient, twoShape(depth - 1)).map(ConstAboveDiagonal(_, _)),
        1 -> Gen.zip(coefficient, twoShape(depth - 1)).map(ConstBelowDiagonal(_, _)),
        1 -> Gen.zip(coefficient, twoShape(depth - 1)).map(AboveAndBelowDiagonal(_, _))
      )

  private val threeShape: Gen[ThreeArguments[SatInt]] =
    import ThreeArguments.*
    Gen.oneOf(
      coefficient.map(ConstantCost(_)),
      linear.map(LinearInX(_)),
      linear.map(LinearInY(_)),
      linear.map(LinearInZ(_)),
      quadratic.map(QuadraticInZ(_)),
      linear.map(LiteralInYOrLinearInZ(_)),
      linear.map(LinearInMaxYZ(_)),
      linear2.map(LinearInYAndZ(_)),
      quadratic2.map(QuadraticInYAndZ(_)),
      Gen.zip(coefficient, coefficient, coefficient).map((a, b, c) => ExpModCost(ExpMod(a, b, c)))
    )

  /** A CPU and a memory shape of the arity of `existing`, a costing function of the model. */
  private def shapeLike(existing: Any): Gen[Any] = existing match
    case CostingFun(_: OneArgument[?], _) => Gen.zip(oneShape, oneShape).map(CostingFun(_, _))
    case CostingFun(_: TwoArguments[?], _) =>
      Gen.zip(twoShape(1), twoShape(1)).map(CostingFun(_, _))
    case CostingFun(_: ThreeArguments[?], _) =>
      Gen.zip(threeShape, threeShape).map(CostingFun(_, _))
    case other => Gen.const(other)

  /** `model` with `function` costed by a generated shape of its arity, CPU and memory. */
  private def reshaped(
      model: BuiltinCostModel[SatInt],
      function: DefaultFun
  ): Gen[BuiltinCostModel[SatInt]] =
    val position = model.productElementNames.indexOf(function.name)
    assert(position >= 0, s"no field of the cost model for ${function.name}")
    shapeLike(model.productElement(position)).map { shape =>
      val fields = model.productIterator.toArray
      fields(position) = shape
      summon[Mirror.ProductOf[BuiltinCostModel[SatInt]]].fromProduct(Tuple.fromArray(fields))
    }

  property("every form charges what the held costing charges, under cost models of every shape") {
    val cases =
      for
        v <- Gen.oneOf(variants)
        f <- Gen.oneOf(covered)
        model <- reshaped(costs(v).model.builtins, f)
        c <- caseOf(Gen.const(builtinsOf(v, BuiltinCosting.of(v, model))), Gen.const(f))
      yield (c, model.productElement(model.productElementNames.indexOf(f.name)))
    forAll(cases) { case (c, cost) => agreeOn(c) :| s"case: $c, cost: $cost" }
  }

  // ---------------------------------------------------------------------------------------------
  // The machine

  private def termOf(value: CekValue): Term = value match
    case VCon(c) => con(c)
    case other   => CekValue.discharge(other)

  /** An application of `f` as a term: its arguments as constants or as terms that compute them, its
    * `force` s, and at times one `force` or argument too many or too few.
    */
  private def applicationOf(f: DefaultFun): Gen[Term] =
    for
      arguments <- argumentsOf(f)
      forces <- Gen.frequency(
        12 -> Gen.const(f.signature.forces),
        1 -> Gen.const(f.signature.forces + 1)
      )
      terms <- Gen.sequence[List[Term], Term](arguments.map { a =>
        Gen.frequency(
          4 -> Gen.const(termOf(a)),
          1 -> Gen.const(force(delay(termOf(a)))),
          1 -> Gen.const(app(lam(termOf(a)), int(0)))
        )
      })
    yield app(nest(forces, builtin(f))(force), terms*)

  /** Applications nested: an argument of one is at times an application of another. */
  private val programs: Gen[Term] =
    Gen.oneOf(covered).flatMap(applicationOf).flatMap { inner =>
      Gen.frequency(
        3 -> Gen.const(inner),
        1 -> Gen.oneOf(covered).flatMap(applicationOf).map(outer => app(lam(outer), inner)),
        1 -> Gen.const(
          app(
            force(builtin(IfThenElse)),
            app(builtin(EqualsInteger), int(1), int(1)),
            inner,
            int(0)
          )
        )
      )
    }

  /** Counting, or a limit of a fraction of what the machine before #1411 spends counting. */
  private def mode(machines: Machines, term: Term): Gen[BudgetMode] =
    val spent = PresentCekMachine.run(machines.present, BudgetMode.Counting, term).budget.spent
    def part(units: Long): Gen[Long] =
      Gen.frequency(
        3 -> Gen.choose(0L, units.max(0L).min(Long.MaxValue - 1L) + 1L),
        2 -> Gen.const(units),
        1 -> Gen.const((units - 1L).max(0L)),
        1 -> Gen.const(units.min(Long.MaxValue - 1L) + 1L),
        1 -> Gen.const(Long.MaxValue / 4)
      )
    Gen.frequency(
      1 -> Gen.const(BudgetMode.Counting),
      4 -> Gen
        .zip(part(spent.cpu.toLong), part(spent.memory.toLong))
        .map((cpu, memory) => BudgetMode.Restricting(ExBudget.of(cpu, memory)))
    )

  private def resultOf(report: CekReport): Either[CekError, Term] = report.result match
    case CekResult.Failure(failure) => Left(failure.error)
    case success: CekResult.Success => Right(success.term)

  private def causeOf(report: CekReport): Option[Term] = report.result match
    case CekResult.Failure(failure) => failure.cause.map(_.term)
    case _: CekResult.Success       => None

  private def agree(machines: Machines, mode: BudgetMode, term: Term): Prop =
    val fast = CekMachine.run(machines.fast, mode, term)
    val present = PresentCekMachine.run(machines.present, mode, term)
    (Prop(resultOf(fast) == resultOf(present)) :|
      s"result: ${resultOf(fast)} where the machine before #1411 gives ${resultOf(present)}") &&
    (Prop(fast.logs == present.logs) :|
      s"logs: ${fast.logs} where the machine before #1411 gives ${present.logs}") &&
    (Prop(fast.budget == present.budget) :|
      s"budget: ${fast.budget} where the machine before #1411 gives ${present.budget}") &&
    (Prop(causeOf(fast) == causeOf(present)) :|
      s"failure's cause: ${causeOf(fast)} where the machine before #1411 gives " +
      s"${causeOf(present)}")

  property("the machine with the forms and the machine before #1411: the same reports") {
    val cases =
      for
        v <- Gen.oneOf(variants)
        machines = machinesOf(v, defaults(v))
        term <- programs
        m <- mode(machines, term)
      yield (v, machines, term, m)
    forAll(cases) { case (v, machines, term, m) =>
      agree(machines, m, term) :| s"variant: $v, term: $term, mode: $m"
    }
  }

  // ---------------------------------------------------------------------------------------------
  // What the properties reach

  test("the forms are those of the 25 builtins, in every variant, and none once hidden") {
    for v <- variants do
      val formed = DefaultFun.values.toVector.filter(f =>
        defaults(v).held(f).exists(_.fast ne FastApplication.none)
      )
      assertEquals(formed.toSet, covered.toSet, s"$v: the builtins with a form")
      val hidden = DefaultFun.values.toVector.filter(f =>
        heldOnly(defaults(v)).held(f).exists(_.fast ne FastApplication.none)
      )
      assertEquals(hidden, Vector.empty, s"$v: forms left once hidden")
  }

  /** The class of what the held forms make of an application. */
  private enum Reached:
    case Applied, Structural, Operational, Evaluation, ShapeOrElement, Exhausted

  private def reached(c: Case): Reached =
    val spender = ModeSpender(c.restricting)
    c.builtins.held(c.f).fold(Reached.Structural) { held =>
      heldOutcome(held, c.f, c.held, c.budget, spender) match
        case Held.Succeeded(_, _, _)                         => Reached.Applied
        case Held.Refused(_, ErrorClass.Structural)          => Reached.Structural
        case Held.Refused(_, ErrorClass.Operational)         => Reached.Operational
        case Held.Exhausted(_)                               => Reached.Exhausted
        case Held.Failed(BuiltinFailure.Evaluation(_), _, _) => Reached.Evaluation
        case Held.Failed(BuiltinFailure.Unlifting(_), _, _)  => Reached.ShapeOrElement
    }

  test("the generated applications reach every outcome, and every builtin a form applies to") {
    val gen = caseOf(Gen.oneOf(variants).map(defaults), Gen.oneOf(covered))
    val cases = Iterator
      .iterate(Seed(1582L))(_.next)
      .take(6000)
      .flatMap(seed => gen.apply(Gen.Parameters.default, seed))
      .toVector
    assertEquals(cases.map(reached).toSet, Reached.values.toSet, "the outcomes reached")
    val applied = cases.collect {
      case c
          if c.builtins
            .held(c.f)
            .exists(held =>
              held.fast(c.f, c.held, c.budget, ModeSpender(c.restricting)) match
                case Fast.Applied(_, _) => true
                case Fast.Declined      => false
            ) =>
        c.f
    }
    assertEquals(applied.toSet, covered.toSet, "the builtins a form applied to")
    val rare = applied.groupBy(identity).view.mapValues(_.size).filter(_._2 < 20).toMap
    assertEquals(
      rare,
      Map.empty[DefaultFun, Int],
      "the builtins a form applied to fewer than 20 times"
    )
  }

  test("a form declines the failures and the bounds of each variant, as the held forms fail") {
    val e = defaults(SemanticsVariant.E)
    val a = defaults(SemanticsVariant.A)
    val spender = ModeSpender(false)
    def fast(b: Builtins, f: DefaultFun, arguments: CekValue*): Fast[CekValue] =
      b.held(f).fold(Fast.Declined)(_.fast(f, arguments.toList.reverse, ExBudget.zero, spender))
    def integer(n: BigInt): CekValue = VCon(Constant.Integer(n))
    val empty = VCon(listOf(DefaultUni.Integer, Vector.empty))
    assertEquals(fast(e, HeadList, empty), Fast.Declined, "headList of an empty list")
    assertEquals(fast(e, TailList, empty), Fast.Declined, "tailList of an empty list")
    assertEquals(fast(e, ModInteger, integer(7), integer(0)), Fast.Declined, "modInteger by zero")
    assertEquals(
      fast(e, UnIData, VCon(Constant.Data(PlutusData.B(Bytes.empty)))),
      Fast.Declined,
      "unIData of a byte string"
    )
    assertEquals(fast(e, FstPair, empty), Fast.Declined, "fstPair of a list")
    assertEquals(
      fast(e, AddInteger, integer(bound), integer(1)),
      Fast.Declined,
      "addInteger past CInteger's bound in E"
    )
    assert(
      fast(a, AddInteger, integer(bound), integer(1)) match
        case Fast.Applied(VCon(Constant.Integer(n)), _) => n == bound + 1
        case _                                          => false
      ,
      "addInteger past CInteger's bound in A, which has none"
    )
    assertEquals(
      fast(e, ConstrData, integer(BigInt(2).pow(64)), VCon(Constant.List.OfData(Vector.empty))),
      Fast.Declined,
      "constrData of a tag past Word64 in E"
    )
    assertEquals(
      fast(
        e,
        EqualsByteString,
        VCon(Constant.ByteString(filled(65537, 0))),
        VCon(Constant.ByteString(Bytes.empty))
      ),
      Fast.Declined,
      "equalsByteString past CByteString in E"
    )
    assertEquals(
      fast(e, MkCons, integer(1), VCon(listOf(DefaultUni.ByteString, Vector.empty))),
      Fast.Declined,
      "mkCons of an element of another type"
    )
    assertEquals(fast(e, HeadList, notAConstantValue), Fast.Declined, "headList of a lambda")
    assertEquals(fast(e, Trace, VCon(Constant.Unit), integer(1)), Fast.Declined, "trace has none")
  }

  private val notAConstantValue: CekValue = VDelay(int(1), Env.empty)

  test("a table that pairs addInteger with equalsInteger's denotation has no form for it") {
    val e = SemanticsVariant.E
    val meanings = CekConformance.denotations(e)
    val misWired = Builtins(
      e,
      CoreUnlifting.of(e),
      f => if f == AddInteger then meanings(EqualsInteger) else meanings(f),
      costs(e).costing
    )
    assert(
      misWired.held(AddInteger).exists(_.fast eq FastApplication.none),
      "addInteger's form, made from equalsInteger's denotation"
    )
    val arguments: List[CekValue] = List(VCon(Constant.Integer(1)), VCon(Constant.Integer(bound)))
    assertEquals(
      misWired.fast(AddInteger)(AddInteger, arguments, ExBudget.zero, ModeSpender(false)),
      Fast.Declined,
      "addInteger(2^262143, 1) counting from zero"
    )
    val term = app(builtin(AddInteger), int(bound), int(1))
    val now = CekMachine.run(
      MachineParameters(costs(e).machineCosts, misWired, CaserBuiltin.WithData),
      BudgetMode.Counting,
      term
    )
    val held = CekMachine.run(
      MachineParameters(costs(e).machineCosts, heldOnly(misWired), CaserBuiltin.WithData),
      BudgetMode.Counting,
      term
    )
    assertEquals(
      resultOf(now),
      Left(
        CekError.Builtin(
          AddInteger,
          BuiltinFailure.Unlifting(
            UnliftingFailure(
              ErrorClass.Operational,
              UnliftingCause.OutOfBounds(0, UnliftingBound.CInteger)
            )
          )
        )
      ),
      "argument 0 refused past CInteger's bound, before any cost"
    )
    assertEquals(resultOf(now), resultOf(held), "the result of the held forms")
    assertEquals(now.budget, held.budget, "the budget of the held forms")
    assertEquals(now.logs, held.logs, "the logs of the held forms")
  }
