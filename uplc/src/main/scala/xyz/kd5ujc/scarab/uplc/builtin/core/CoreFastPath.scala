// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.builtin.core

import xyz.kd5ujc.scarab.uplc.{Constant, DefaultFun, PlutusData}
import xyz.kd5ujc.scarab.uplc.builtin.{
  Fast,
  FastApplication,
  HeldCosting,
  HeldUnlifting,
  MachineValue,
  UnliftingBound
}
import xyz.kd5ujc.scarab.uplc.cost.{ExBudget, Spender}

/** The success-only forms of the core builtins that scripts apply most ([[FastApplication]]), an
  * Optimisation beside the held forms (#1582): for each builtin one pure function of the arguments
  * as the machine holds them, the last one first, that takes the plain success case alone.
  *
  * A form is made only with the core unlifting of its own variant, and reads the arguments as that
  * unlifting does: it takes an argument only where the unlifting accepts it (a constant, of the
  * parameter's type where the type has no variables, and within the variant's bound there,
  * [[CoreUnlifting.outside]]), and gives a result only where the denotation succeeds with no log
  * line, the result [[CoreDenotations]] gives. It spends the cost by the held costing it is given
  * ([[HeldCosting.spend]]), and a result that takes more than constant time to compute is computed
  * only once that cost is spent and found within the budget, as the machine runs a denotation only
  * after its cost is spent (`evalBuiltinApp`, `Cek/Internal.hs:1052-1075`, plutus 1.70.0.0); what a
  * form reads before the cost takes constant time. Anything else is declined, for the held forms to
  * take with its failure, its log line or its exhausted budget. `trace`, which logs, has no form,
  * nor has a builtin applied too rarely to repay one. `FastApplicationSuite` holds every form to
  * the held forms.
  */
private[core] object CoreFastPath:

  /** The form of `function` under `variant`, charging what `costing` charges, for an application of
    * `requested`: there is one only when `requested` is `function` itself, `unlifting` is the core
    * unlifting of `variant` and the builtin has a form, so that a table that pairs a builtin with
    * the denotation of another gets none.
    */
  def of(
      variant: CoreVariant,
      function: DefaultFun,
      requested: DefaultFun,
      unlifting: HeldUnlifting,
      costing: HeldCosting
  ): Option[FastApplication] =
    val bounds = CoreUnlifting.bounds(variant, function)
    if (requested eq function) && (unlifting eq CoreUnlifting(variant)) &&
      bounds.keySet.forall(_ < 2)
    then forms.get(function).map(_(Bounds(bounds), costing))
    else None

  /** The variant's bounds on a builtin's first two arguments ([[CoreUnlifting.bounds]]): a form is
    * made only for a builtin with no bound on another, and no builtin with a form has a parameter
    * past its second whose type has no variables, the only kind the unlifting bounds.
    */
  private final case class Bounds(first: Option[UnliftingBound], second: Option[UnliftingBound]):
    /** Whether the first argument, `x`, is within its bound: the core unlifting's check. */
    def admit(x: Constant): Boolean = within(first, 0, x)

    /** Whether the first two arguments are within their bounds. */
    def admit(x: Constant, y: Constant): Boolean = within(first, 0, x) && within(second, 1, y)

  private object Bounds:
    def apply(bounds: Map[Int, UnliftingBound]): Bounds = Bounds(bounds.get(0), bounds.get(1))

  private def within(bound: Option[UnliftingBound], position: Int, c: Constant): Boolean =
    bound match
      case None    => true
      case Some(b) => CoreUnlifting.outside(b, position, c).isEmpty

  /** A form that spends what `costing` spends. */
  private abstract class Form(costing: HeldCosting) extends FastApplication:
    /** `result` of the budget left once the cost of `arguments` is spent from `budget`, or declined
      * if that exhausts it: the cost first, and the result computed only within the budget.
      */
    protected inline def charged[V](
        function: DefaultFun,
        arguments: List[V],
        budget: ExBudget,
        spender: Spender
    )(inline result: ExBudget => Fast[V])(using MachineValue[V]): Fast[V] =
      val spent = costing.spend(function, arguments, budget, spender)
      if spender.exhausted(spent) then Fast.Declined else result(spent)

  /** The constant `c` as the result. */
  private def constant[V](c: Constant, spent: ExBudget)(using mv: MachineValue[V]): Fast[V] =
    Fast.Applied(mv.ofConstant(c), spent)

  private type Made = (Bounds, HeldCosting) => FastApplication

  /** `headList` (`Builtins.hs:1696`, plutus 1.70.0.0): the first element of a list that is not
    * empty.
    */
  private def headList: Made = (_, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case only :: Nil =>
          mv.asConstant(only) match
            case xs: Constant.List if !xs.isEmpty =>
              charged(function, arguments, budget, spender)(spent =>
                xs.headOption match
                  case Some(x) => constant(x, spent)
                  case None    => Fast.Declined
              )
            case _ => Fast.Declined
        case Nil | _ :: _ :: _ => Fast.Declined

  /** `tailList` (`Builtins.hs:1708`, plutus 1.70.0.0): a list that is not empty without its first
    * element.
    */
  private def tailList: Made = (_, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case only :: Nil =>
          mv.asConstant(only) match
            case xs: Constant.List if !xs.isEmpty =>
              charged(function, arguments, budget, spender)(spent =>
                xs.tail match
                  case Some(rest) => constant(rest, spent)
                  case None       => Fast.Declined
              )
            case _ => Fast.Declined
        case Nil | _ :: _ :: _ => Fast.Declined

  /** `fstPair` (`Builtins.hs:1638`, plutus 1.70.0.0). */
  private def fstPair: Made = (_, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case only :: Nil =>
          mv.asConstant(only) match
            case p: Constant.Pair =>
              charged(function, arguments, budget, spender)(constant(p.first, _))
            case _ => Fast.Declined
        case Nil | _ :: _ :: _ => Fast.Declined

  /** `sndPair` (`Builtins.hs:1650`, plutus 1.70.0.0). */
  private def sndPair: Made = (_, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case only :: Nil =>
          mv.asConstant(only) match
            case p: Constant.Pair =>
              charged(function, arguments, budget, spender)(constant(p.second, _))
            case _ => Fast.Declined
        case Nil | _ :: _ :: _ => Fast.Declined

  /** `chooseList` (`Builtins.hs:1663`, plutus 1.70.0.0): the second argument for an empty list, the
    * third for any other.
    */
  private def chooseList: Made = (_, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case otherwise :: ifEmpty :: list :: Nil =>
          mv.asConstant(list) match
            case xs: Constant.List =>
              charged(function, arguments, budget, spender)(
                Fast.Applied(if xs.isEmpty then ifEmpty else otherwise, _)
              )
            case _ => Fast.Declined
        case Nil | _ :: Nil | _ :: _ :: Nil | _ :: _ :: _ :: _ :: _ => Fast.Declined

  /** `mkCons` (`Builtins.hs:1677`, plutus 1.70.0.0): the element in front of a list of its type.
    */
  private def mkCons: Made = (_, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case list :: element :: Nil =>
          mv.asConstant(element) match
            case x: Constant =>
              mv.asConstant(list) match
                case xs: Constant.List =>
                  charged(function, arguments, budget, spender)(spent =>
                    xs.cons(x) match
                      case Right(out) => constant(out, spent)
                      case Left(_)    => Fast.Declined
                  )
                case _ => Fast.Declined
            case MachineValue.NoConstant => Fast.Declined
        case Nil | _ :: Nil | _ :: _ :: _ :: _ => Fast.Declined

  /** `ifThenElse` (`Builtins.hs:1612`, plutus 1.70.0.0): the second argument or the third. */
  private def ifThenElse: Made = (bounds, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case otherwise :: chosen :: condition :: Nil =>
          mv.asConstant(condition) match
            case c @ Constant.Bool(b) if bounds.admit(c) =>
              charged(function, arguments, budget, spender)(
                Fast.Applied(if b then chosen else otherwise, _)
              )
            case _ => Fast.Declined
        case Nil | _ :: Nil | _ :: _ :: Nil | _ :: _ :: _ :: _ :: _ => Fast.Declined

  /** `unConstrData` (`Builtins.hs:1788`, plutus 1.70.0.0): the tag and the fields, the node's list
    * as it is.
    */
  private def unConstrData: Made = (bounds, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case only :: Nil =>
          mv.asConstant(only) match
            case c @ Constant.Data(PlutusData.Constr(i, fields)) if bounds.admit(c) =>
              charged(function, arguments, budget, spender)(
                constant(Constant.Pair(Constant.Integer(i), Constant.List.OfData(fields)), _)
              )
            case _ => Fast.Declined
        case Nil | _ :: _ :: _ => Fast.Declined

  /** `unMapData` (`Builtins.hs:1799`, plutus 1.70.0.0): the node's entries as they are. */
  private def unMapData: Made = (bounds, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case only :: Nil =>
          mv.asConstant(only) match
            case c @ Constant.Data(PlutusData.Map(entries)) if bounds.admit(c) =>
              charged(function, arguments, budget, spender)(
                constant(Constant.List.OfDataPairs(entries), _)
              )
            case _ => Fast.Declined
        case Nil | _ :: _ :: _ => Fast.Declined

  /** `unListData` (`Builtins.hs:1810`, plutus 1.70.0.0): the node's items as they are. */
  private def unListData: Made = (bounds, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case only :: Nil =>
          mv.asConstant(only) match
            case c @ Constant.Data(PlutusData.List(items)) if bounds.admit(c) =>
              charged(function, arguments, budget, spender)(
                constant(Constant.List.OfData(items), _)
              )
            case _ => Fast.Declined
        case Nil | _ :: _ :: _ => Fast.Declined

  /** `unIData` (`Builtins.hs:1821`, plutus 1.70.0.0). */
  private def unIData: Made = (bounds, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case only :: Nil =>
          mv.asConstant(only) match
            case c @ Constant.Data(PlutusData.I(n)) if bounds.admit(c) =>
              charged(function, arguments, budget, spender)(constant(Constant.Integer(n), _))
            case _ => Fast.Declined
        case Nil | _ :: _ :: _ => Fast.Declined

  /** `unBData` (`Builtins.hs:1832`, plutus 1.70.0.0). */
  private def unBData: Made = (bounds, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case only :: Nil =>
          mv.asConstant(only) match
            case c @ Constant.Data(PlutusData.B(b)) if bounds.admit(c) =>
              charged(function, arguments, budget, spender)(constant(Constant.ByteString(b), _))
            case _ => Fast.Declined
        case Nil | _ :: _ :: _ => Fast.Declined

  /** `chooseData` (`Builtins.hs:1732`, plutus 1.70.0.0): the argument for the node's constructor.
    */
  private def chooseData: Made = (bounds, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case b :: i :: list :: map :: constr :: data :: Nil =>
          mv.asConstant(data) match
            case c @ Constant.Data(d) if bounds.admit(c) =>
              val branch = d match
                case PlutusData.Constr(_, _) => constr
                case PlutusData.Map(_)       => map
                case PlutusData.List(_)      => list
                case PlutusData.I(_)         => i
                case PlutusData.B(_)         => b
              charged(function, arguments, budget, spender)(Fast.Applied(branch, _))
            case _ => Fast.Declined
        case Nil | _ :: Nil | _ :: _ :: Nil | _ :: _ :: _ :: Nil | _ :: _ :: _ :: _ :: Nil |
            _ :: _ :: _ :: _ :: _ :: Nil | _ :: _ :: _ :: _ :: _ :: _ :: _ :: _ =>
          Fast.Declined

  /** `equalsData` (`Builtins.hs:1843`, plutus 1.70.0.0): the comparison, made only within the
    * budget, as it may walk both values.
    */
  private def equalsData: Made = (bounds, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case second :: first :: Nil =>
          mv.asConstant(first) match
            case x @ Constant.Data(a) =>
              mv.asConstant(second) match
                case y @ Constant.Data(b) if bounds.admit(x, y) =>
                  charged(function, arguments, budget, spender)(constant(Constant.Bool(a == b), _))
                case _ => Fast.Declined
            case _ => Fast.Declined
        case Nil | _ :: Nil | _ :: _ :: _ :: _ => Fast.Declined

  /** `mkPairData` (`Builtins.hs:1858`, plutus 1.70.0.0). */
  private def mkPairData: Made = (bounds, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case second :: first :: Nil =>
          mv.asConstant(first) match
            case x @ Constant.Data(a) =>
              mv.asConstant(second) match
                case y @ Constant.Data(b) if bounds.admit(x, y) =>
                  charged(function, arguments, budget, spender)(
                    constant(Constant.Pair(Constant.Data(a), Constant.Data(b)), _)
                  )
                case _ => Fast.Declined
            case _ => Fast.Declined
        case Nil | _ :: Nil | _ :: _ :: _ :: _ => Fast.Declined

  /** `iData` (`Builtins.hs:1774`, plutus 1.70.0.0). */
  private def iData: Made = (bounds, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case only :: Nil =>
          mv.asConstant(only) match
            case c @ Constant.Integer(n) if bounds.admit(c) =>
              charged(function, arguments, budget, spender)(
                constant(Constant.Data(PlutusData.I(n)), _)
              )
            case _ => Fast.Declined
        case Nil | _ :: _ :: _ => Fast.Declined

  /** `bData` (`Builtins.hs:1781`, plutus 1.70.0.0). */
  private def bData: Made = (bounds, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case only :: Nil =>
          mv.asConstant(only) match
            case c @ Constant.ByteString(b) if bounds.admit(c) =>
              charged(function, arguments, budget, spender)(
                constant(Constant.Data(PlutusData.B(b)), _)
              )
            case _ => Fast.Declined
        case Nil | _ :: _ :: _ => Fast.Declined

  /** `listData` (`Builtins.hs:1767`, plutus 1.70.0.0): the list of `Data` as it is. */
  private def listData: Made = (bounds, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case only :: Nil =>
          mv.asConstant(only) match
            case c @ Constant.List.OfData(ds) if bounds.admit(c) =>
              charged(function, arguments, budget, spender)(
                constant(Constant.Data(PlutusData.List(ds)), _)
              )
            case _ => Fast.Declined
        case Nil | _ :: _ :: _ => Fast.Declined

  /** `constrData` (`Builtins.hs:1745`, plutus 1.70.0.0): the tag, a `Word64` in D to G, and the
    * list of `Data` as it is.
    */
  private def constrData: Made = (bounds, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case second :: first :: Nil =>
          mv.asConstant(first) match
            case x @ Constant.Integer(i) =>
              mv.asConstant(second) match
                case y @ Constant.List.OfData(ds) if bounds.admit(x, y) =>
                  charged(function, arguments, budget, spender)(
                    constant(Constant.Data(PlutusData.Constr(i, ds)), _)
                  )
                case _ => Fast.Declined
            case _ => Fast.Declined
        case Nil | _ :: Nil | _ :: _ :: _ :: _ => Fast.Declined

  /** `equalsInteger` (`Builtins.hs:1204`, plutus 1.70.0.0). */
  private def equalsInteger: Made = (bounds, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case second :: first :: Nil =>
          mv.asConstant(first) match
            case x @ Constant.Integer(a) =>
              mv.asConstant(second) match
                case y @ Constant.Integer(b) if bounds.admit(x, y) =>
                  charged(function, arguments, budget, spender)(constant(Constant.Bool(a == b), _))
                case _ => Fast.Declined
            case _ => Fast.Declined
        case Nil | _ :: Nil | _ :: _ :: _ :: _ => Fast.Declined

  /** `lessThanInteger` (`Builtins.hs:1211`, plutus 1.70.0.0), within the variant's bounds.
    */
  private def lessThanInteger: Made = (bounds, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case second :: first :: Nil =>
          mv.asConstant(first) match
            case x @ Constant.Integer(a) =>
              mv.asConstant(second) match
                case y @ Constant.Integer(b) if bounds.admit(x, y) =>
                  charged(function, arguments, budget, spender)(constant(Constant.Bool(a < b), _))
                case _ => Fast.Declined
            case _ => Fast.Declined
        case Nil | _ :: Nil | _ :: _ :: _ :: _ => Fast.Declined

  /** `lessThanEqualsInteger` (`Builtins.hs:1226`, plutus 1.70.0.0), within the variant's bounds.
    */
  private def lessThanEqualsInteger: Made = (bounds, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case second :: first :: Nil =>
          mv.asConstant(first) match
            case x @ Constant.Integer(a) =>
              mv.asConstant(second) match
                case y @ Constant.Integer(b) if bounds.admit(x, y) =>
                  charged(function, arguments, budget, spender)(constant(Constant.Bool(a <= b), _))
                case _ => Fast.Declined
            case _ => Fast.Declined
        case Nil | _ :: Nil | _ :: _ :: _ :: _ => Fast.Declined

  /** `addInteger` (`Builtins.hs:1099`, plutus 1.70.0.0), within the variant's bounds. */
  private def addInteger: Made = (bounds, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case second :: first :: Nil =>
          mv.asConstant(first) match
            case x @ Constant.Integer(a) =>
              mv.asConstant(second) match
                case y @ Constant.Integer(b) if bounds.admit(x, y) =>
                  charged(function, arguments, budget, spender)(
                    constant(Constant.Integer(a + b), _)
                  )
                case _ => Fast.Declined
            case _ => Fast.Declined
        case Nil | _ :: Nil | _ :: _ :: _ :: _ => Fast.Declined

  /** `modInteger` (`Builtins.hs:1189`, plutus 1.70.0.0), within the variant's bounds: a zero
    * divisor fails (`nonZeroSecondArg`, `Builtins.hs:248-266`).
    */
  private def modInteger: Made = (bounds, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case second :: first :: Nil =>
          mv.asConstant(first) match
            case x @ Constant.Integer(a) =>
              mv.asConstant(second) match
                case y @ Constant.Integer(b) if b.signum != 0 && bounds.admit(x, y) =>
                  charged(function, arguments, budget, spender)(
                    constant(Constant.Integer(CoreDenotations.floorModulus(a, b)), _)
                  )
                case _ => Fast.Declined
            case _ => Fast.Declined
        case Nil | _ :: Nil | _ :: _ :: _ :: _ => Fast.Declined

  /** `equalsByteString` (`Builtins.hs:1351`, plutus 1.70.0.0), within the variant's bounds.
    */
  private def equalsByteString: Made = (bounds, costing) =>
    new Form(costing):
      def apply[V](function: DefaultFun, arguments: List[V], budget: ExBudget, spender: Spender)(
          using mv: MachineValue[V]
      ): Fast[V] = arguments match
        case second :: first :: Nil =>
          mv.asConstant(first) match
            case x @ Constant.ByteString(a) =>
              mv.asConstant(second) match
                case y @ Constant.ByteString(b) if bounds.admit(x, y) =>
                  charged(function, arguments, budget, spender)(constant(Constant.Bool(a == b), _))
                case _ => Fast.Declined
            case _ => Fast.Declined
        case Nil | _ :: Nil | _ :: _ :: _ :: _ => Fast.Declined

  /** The builtins with a form: the 25 that scripts apply most on the uplc-turbo corpus, made only
    * when a builtin is first applied.
    */
  private val forms: Map[DefaultFun, Made] =
    import DefaultFun.*
    Map(
      HeadList -> headList,
      IfThenElse -> ifThenElse,
      TailList -> tailList,
      UnConstrData -> unConstrData,
      SndPair -> sndPair,
      ChooseList -> chooseList,
      FstPair -> fstPair,
      EqualsInteger -> equalsInteger,
      UnBData -> unBData,
      UnIData -> unIData,
      UnMapData -> unMapData,
      EqualsData -> equalsData,
      MkCons -> mkCons,
      EqualsByteString -> equalsByteString,
      AddInteger -> addInteger,
      ModInteger -> modInteger,
      IData -> iData,
      ChooseData -> chooseData,
      UnListData -> unListData,
      LessThanInteger -> lessThanInteger,
      MkPairData -> mkPairData,
      LessThanEqualsInteger -> lessThanEqualsInteger,
      BData -> bData,
      ConstrData -> constrData,
      ListData -> listData
    )
