// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.cek

import scala.annotation.tailrec
import cats.Applicative
import cats.mtl.{Raise, Tell}
import xyz.kd5ujc.scarab.uplc.{Constant, DeBruijn, Fix, Term, TermF}
import xyz.kd5ujc.scarab.uplc.builtin.{BuiltinFailure, Builtins, Fast, Outcome}
import xyz.kd5ujc.scarab.uplc.cost.{ExBudget, MachineCosts, SatInt, Spender, StepKind}
import xyz.kd5ujc.scarab.uplc.cek.CekValue.{VBuiltin, VCon, VConstr, VDelay, VLamAbs}

/** What an evaluation runs with, the reference's `MachineParameters`
  * (`PlutusCore/Evaluation/Machine/MachineParameters.hs:55-59`, plutus 1.70.0.0 `507cab8c`): the
  * step and start-up costs, the builtins of one semantics variant with their costing, and the
  * caser.
  */
final case class MachineParameters(costs: MachineCosts, builtins: Builtins, caser: CaserBuiltin)

/** How an evaluation budgets (`ExBudgetMode`, `Cek/ExBudgetMode.hs`). */
enum BudgetMode:
  /** `counting` (`ExBudgetMode.hs:50-73`, plutus 1.70.0.0): the budget spent, summed with
    * saturation; it never fails.
    */
  case Counting

  /** `restricting` (`ExBudgetMode.hs:126-172`, plutus 1.70.0.0): the budget left, each charge
    * subtracted with saturation; the charge that makes a component negative fails the evaluation.
    */
  case Restricting(limit: ExBudget)

/** The budget at the end of an evaluation, the mode's final state (`CountingSt`, `RestrictingSt`).
  */
enum BudgetState:
  case Counted(total: ExBudget)
  case Restricted(limit: ExBudget, remaining: ExBudget)

  /** The budget spent: the counted sum, or the limit less what is left (`minusExBudget`,
    * `PlutusCore/Evaluation/Machine/ExBudget.hs:192-193`, plutus 1.70.0.0), as the ledger reports
    * it (`PlutusLedgerApi/Common/Eval.hs:274`).
    */
  def spent: ExBudget = this match
    case Counted(total) => total
    case Restricted(limit, remaining) =>
      ExBudget(limit.cpu - remaining.cpu, limit.memory - remaining.memory)

/** The result of an evaluation, the reference's `CekResult` (`Cek/Internal.hs:174-177`, plutus
  * 1.70.0.0).
  */
sealed abstract class CekResult

object CekResult:
  final case class Failure(failure: CekFailure) extends CekResult

  /** A value: the ledger distinguishes a constant (`Common/Eval.hs:316-322`, plutus 1.70.0.0). */
  sealed abstract class Success extends CekResult:
    /** The value discharged to a term (`cekResultToEither`, `Cek/Internal.hs:192-197`, plutus
      * 1.70.0.0).
      */
    def term: Term

  /** `CekSuccessConstant`. */
  final case class SuccessConstant(constant: Constant) extends Success:
    def term: Term = Term.constant(constant)

  /** `CekSuccessNonConstant`: the term is discharged when it is first read, as the reference's is a
    * lazy field the ledger never forces: a discharge can be far larger than the value.
    */
  final case class SuccessNonConstant(value: CekValue) extends Success:
    lazy val term: Term = CekValue.discharge(value)

/** Everything an evaluation produces, the reference's `CekReport` (`Cek/Internal.hs:180-187`,
  * plutus 1.70.0.0).
  */
final case class CekReport(result: CekResult, budget: BudgetState, logs: Vector[String])

/** A successful evaluation at the boundary of [[CekMachine.evaluate]]. */
final case class CekEvaluated(result: CekResult.Success, budget: BudgetState)

/** A failed evaluation at the boundary of [[CekMachine.evaluate]], with the budget it spent. */
final case class CekFailed(failure: CekFailure, budget: BudgetState)

/** Whether an evaluation is to end before its result, and why (`S`): asked each time the machine
  * spends its counted steps, so at most every [[CekMachine.Slippage]] steps. An evaluation that
  * stops has no result and no budget, only the reason. The reference has no such check: a machine
  * that never stops ([[Stop.never]]) is the reference's, step for step and charge for charge.
  */
trait Stop[+S]:
  def apply(): Option[S]

object Stop:
  val never: Stop[Nothing] = () => None

/** The CEK machine, a transcription of `UntypedPlutusCore.Evaluation.Machine.Cek.Internal` (plutus
  * 1.70.0.0 `507cab8c`): `computeCek`, `returnCek`, `forceEvaluate`, `applyEvaluate` and
  * `evalBuiltinApp` (`Cek/Internal.hs:812-1089`) as the transitions of one loop over an explicit
  * state (a term to compute or a value to return, the environment, the stack of frames, the budget,
  * the step counters and the logs). The loop is a pure tail-recursive function whose parameters are
  * that state: a common step allocates the frames and values its transition builds and no state
  * object, the budget changes only when it is spent, and capabilities appear only at the boundary
  * ([[CekMachine.evaluate]]). A builtin application that a `force` or an argument saturates is
  * returned as a value and evaluated by the loop before the frame it goes to is read: by its
  * success-only form, or by its held or vector forms in a method of their own. The rare transitions
  * (`constr`, `case` and their frames) are methods of their own too, so that the loop stays small
  * enough for the JIT to inline its common ones ([[Run.loop]]); each of those methods gives the
  * state it leaves back in one object, an [[Evaluated]] or a [[Next]].
  */
object CekMachine:
  /** `defaultSlippage` (`Cek/Internal.hs:420-421`, plutus 1.70.0.0), which `runCekM` sets as
    * `?cekSlippage` (`Cek/Internal.hs:798`): the machine spends its counted steps once they reach
    * this many.
    */
  val Slippage: Int = 200

  /** `runCekDeBruijn` (`Cek/Internal.hs:1093-1103`, plutus 1.70.0.0): spend the start-up cost, then
    * compute the term in the empty environment with no frame. Logs are always kept (`logEmitter`).
    */
  def run(parameters: MachineParameters, mode: BudgetMode, term: Term): CekReport =
    Run(parameters, mode, Stop.never).start(term)

  /** [[run]] that ends with the reason `stop` gives once it gives one ([[Stop]]); until then each
    * step and charge is [[run]]'s.
    */
  def runUntil[S](
      parameters: MachineParameters,
      mode: BudgetMode,
      term: Term,
      stop: Stop[S]
  ): CekReport | S =
    Run(parameters, mode, stop).start(term)

  /** [[run]] at an effect boundary: the logs are told, a failure is raised with the budget it
    * spent.
    */
  def evaluate[F[_]](parameters: MachineParameters, mode: BudgetMode, term: Term)(using
      F: Applicative[F],
      raise: Raise[F, CekFailed],
      tell: Tell[F, Vector[String]]
  ): F[CekEvaluated] =
    val report = run(parameters, mode, term)
    F.productR(tell.tell(report.logs))(report.result match
      case CekResult.Failure(failure) => raise.raise(CekFailed(failure, report.budget))
      case success: CekResult.Success => F.pure(CekEvaluated(success, report.budget)))

  /** The step counter (`Cek/StepCounter.hs`; Note [Structure of the step counter],
    * `Cek/Internal.hs:381-388`, plutus 1.70.0.0): one counter per [[StepKind]] and the total, each
    * below [[Slippage]], so a byte each. The counters of the first eight kinds are the bytes of a
    * `Long` (kind `k` at bits `8k`); that of the ninth, `Case`, is the low byte of an `Int` whose
    * second byte is the total.
    */
  private val LowKinds = 8
  private val TotalIncrement = 1 << 8

  /** What a step of `kind` adds to the `Long` of the step counter: one to its kind's byte. */
  private def counted(kind: StepKind): Long =
    if kind.ordinal < LowKinds then 1L << (kind.ordinal << 3) else 0L

  /** What a step of `kind` adds to the `Int` of the step counter: one to the total, and for `Case`
    * one to its own counter.
    */
  private def tallied(kind: StepKind): Int =
    if kind.ordinal < LowKinds then TotalIncrement else TotalIncrement + 1

  // what each kind's step adds, kept as constants so that a step adds them with no lookup
  private val ConstantStep: Long = counted(StepKind.Constant)
  private val VariableStep: Long = counted(StepKind.Variable)
  private val LamAbsStep: Long = counted(StepKind.LamAbs)
  private val ApplyStep: Long = counted(StepKind.Apply)
  private val DelayStep: Long = counted(StepKind.Delay)
  private val ForceStep: Long = counted(StepKind.Force)
  private val BuiltinStep: Long = counted(StepKind.Builtin)
  private val ConstrStep: Long = counted(StepKind.Constr)
  private val CaseTally: Int = tallied(StepKind.Case)

  /** The frame the term being computed returns to, held in the loop's parameters instead of made:
    * the argument of an application, to compute in the function's environment once the function is
    * a value (`FrameAwaitFunTerm`); the function, to apply once the argument is a value
    * (`FrameAwaitArg`); a `force` (`FrameForce`); or none. A transition that pushes a frame of its
    * own makes it a frame first ([[Run.framed]]), so an operand that is a variable, a constant, a
    * `lam`, a `delay` or a builtin returns its value to it without one being made. Every step and
    * charge is the frame's.
    */
  private type Top = Term | CekValue | Forcing.type | NoTop.type

  private case object Forcing
  private case object NoTop

  /** A saturated application evaluated by its held or vector forms: its result, and the budget and
    * the logs after it.
    */
  private final case class Evaluated(result: CekValue, spent: ExBudget, logs: List[String])

  /** What a saturated application by its held or vector forms gives: its result, or the report of
    * its failure.
    */
  private type Saturated = Evaluated | CekReport

  /** Where a transition kept out of the loop leaves the machine: the frames, the environment and
    * what to compute or return next ([[Run.constructed]], [[Run.returned]]).
    */
  private final case class Next(ctx: Context, env: Env[CekValue], control: Term | CekValue)

  /** How an evaluation ends when its counted steps are spent ([[Run.settle]]): out of budget, or
    * stopped.
    */
  private final case class Halt[+S](result: CekReport | S)

  /** One evaluation: the parameters every transition reads. */
  private final class Run[S](parameters: MachineParameters, mode: BudgetMode, stop: Stop[S])
      extends Spender:
    private val builtins: Builtins = parameters.builtins
    private val caser: CaserBuiltin = parameters.caser
    private val stepCosts: Vector[ExBudget] = StepKind.values.toVector.map(parameters.costs.step)
    private val restricting: Boolean = mode match
      case BudgetMode.Restricting(_) => true
      case BudgetMode.Counting       => false

    def start(term: Term): CekReport | S =
      val initial = mode match
        case BudgetMode.Restricting(limit) => limit
        case BudgetMode.Counting           => ExBudget.zero
      // `unCekBudgetSpender ?cekBudgetSpender BStartup` (`Cek/Internal.hs:1102`, plutus 1.70.0.0)
      val started = spend(initial, parameters.costs.startup)
      if exhausted(started) then outOfBudget(started, Nil)
      else loop(Context.NoFrame, Env.empty, term, NoTop, started, 0L, 0, Nil)

    /** The transitions. `control` is the term being computed (`computeCek`) or the value being
      * returned (`returnCek`); `top` is the frame it returns to, held above `ctx` ([[Top]]); `low`
      * and `high` are the step counter; `logs` the logs so far, the last one first.
      *
      * `stepAndMaybeSpend` (`Cek/Internal.hs:1030-1043`, plutus 1.70.0.0) counts a step and, once
      * the total reaches the slippage, spends every counter before the step acts. Here a step is
      * counted by the transition that acts on its term, and the counters are spent when the loop
      * next turns, before anything else: a step's transition only makes frames and values, which
      * nothing reads before then, so every charge, the step at which a budget runs out and the stop
      * are the reference's (the one transition that can fail, a variable that is not bound, spends
      * first, [[unbound]]). So the slippage is checked in one place and each term is matched once.
      *
      * The JIT inlines callees into a method until the method and what it has inlined reach a limit
      * (C2's `DesiredMethodLimit`, 8,000 bytes of bytecode), so the loop holds only the common
      * transitions, and the rare ones (`constr` and `case`, failures, the spending at the slippage)
      * are methods of their own, as a saturated builtin's held and vector forms are
      * ([[evaluated]]); one that goes on gives its next state back in a [[Next]], an allocation the
      * common steps do not make. With them in it the loop was 4,117 bytes, and C2 refused 70 of its
      * calls for size, the term's accessors and the variable's lookup among them; without them it
      * is 2,157 bytes, and every call of a common transition is inlined (#1582).
      */
    @tailrec
    private def loop(
        ctx: Context,
        env: Env[CekValue],
        control: Term | CekValue,
        top: Top,
        budget: ExBudget,
        low: Long,
        high: Int,
        logs: List[String]
    ): CekReport | S =
      if (high >>> 8) >= Slippage then
        settle(budget, low, high, logs) match
          case spent: ExBudget => loop(ctx, env, control, top, spent, 0L, 0, logs)
          case halt: Halt[S]   => halt.result
      else
        control match
          case term: Fix[TermF] =>
            term.unfix match
              // `Cek/Internal.hs:854-856` of plutus 1.70.0.0
              case application: TermF.Apply[Term] =>
                loop(
                  framed(top, env, ctx),
                  env,
                  application.function,
                  application.argument,
                  budget,
                  low + ApplyStep,
                  high + TotalIncrement,
                  logs
                )
              // `Cek/Internal.hs:833-836` of plutus 1.70.0.0, `lookupVarName` (`1082-1088`)
              case variable: TermF.Var[Term] =>
                env.indexOne(variable.index.index.bits) match
                  case found: Env.Tree[CekValue] =>
                    loop(
                      ctx,
                      env,
                      found.value,
                      top,
                      budget,
                      low + VariableStep,
                      high + TotalIncrement,
                      logs
                    )
                  case _: Env.Absent.type =>
                    unbound(variable.index, budget, low + VariableStep, high + TotalIncrement, logs)
              // `Cek/Internal.hs:842-844` of plutus 1.70.0.0
              case lam: TermF.LamAbs[Term] =>
                loop(
                  ctx,
                  env,
                  VLamAbs(lam.body, env),
                  top,
                  budget,
                  low + LamAbsStep,
                  high + TotalIncrement,
                  logs
                )
              // `Cek/Internal.hs:850-852` of plutus 1.70.0.0
              case force: TermF.Force[Term] =>
                loop(
                  framed(top, env, ctx),
                  env,
                  force.term,
                  Forcing,
                  budget,
                  low + ForceStep,
                  high + TotalIncrement,
                  logs
                )
              // `Cek/Internal.hs:846-848` of plutus 1.70.0.0
              case delay: TermF.Delay[Term] =>
                loop(
                  ctx,
                  env,
                  VDelay(delay.term, env),
                  top,
                  budget,
                  low + DelayStep,
                  high + TotalIncrement,
                  logs
                )
              // `Cek/Internal.hs:858-862` of plutus 1.70.0.0
              case builtin: TermF.Builtin[Term] =>
                loop(
                  ctx,
                  env,
                  VBuiltin.of(builtin.function),
                  top,
                  budget,
                  low + BuiltinStep,
                  high + TotalIncrement,
                  logs
                )
              // `Cek/Internal.hs:838-840` of plutus 1.70.0.0
              case constant: TermF.Constant[Term] =>
                loop(
                  ctx,
                  env,
                  VCon(constant.value),
                  top,
                  budget,
                  low + ConstantStep,
                  high + TotalIncrement,
                  logs
                )
              // `Cek/Internal.hs:864-868` of plutus 1.70.0.0
              case constr: TermF.Constr[Term] =>
                val next = constructed(constr, env, framed(top, env, ctx))
                loop(
                  next.ctx,
                  next.env,
                  next.control,
                  NoTop,
                  budget,
                  low + ConstrStep,
                  high + TotalIncrement,
                  logs
                )
              // `Cek/Internal.hs:870-872` of plutus 1.70.0.0
              case cases: TermF.Case[Term] =>
                loop(
                  Context.Cases(env, cases.branches, framed(top, env, ctx)),
                  env,
                  cases.scrutinee,
                  NoTop,
                  budget,
                  low,
                  high + CaseTally,
                  logs
                )
              // `computeCek` on `error` throws before it counts a step (`Cek/Internal.hs:874-875`,
              // plutus 1.70.0.0).
              case TermF.Error => fail(CekError.ErrorTerm, Some(Cause(Term.error)), budget, logs)

          // `evalBuiltinApp` (`Cek/Internal.hs:1052-1075`, plutus 1.70.0.0) of an application that
          // the last `force` or argument saturated: its arguments unlift, its cost is spent,
          // element by element, before its result is computed, and the result goes to the frame
          // the application was made in. An application whose arguments do not unlift costs nothing
          // (`builtinRuntimeFailure`, `PlutusCore/Builtin/Runtime.hs:111`, plutus 1.70.0.0).
          case b: VBuiltin if b.saturated =>
            builtins.fast(b.function)(b.function, b.arguments, budget, this) match
              // the plain success case of a builtin that has a success-only form, as `evaluated`
              // gives it
              case applied: Fast.Applied[CekValue] =>
                loop(ctx, env, applied.result, top, applied.spent, low, high, logs)
              case Fast.Declined =>
                evaluated(b, budget, logs) match
                  case next: Evaluated =>
                    loop(ctx, env, next.result, top, next.spent, low, high, next.logs)
                  case report: CekReport => report

          case value: CekValue =>
            top match
              // the frame a value returns to when `top` holds it, as `ctx` below holds the others
              case argument: Fix[TermF] => loop(ctx, env, argument, value, budget, low, high, logs)
              case function: CekValue =>
                function match
                  case lam: VLamAbs =>
                    loop(ctx, lam.env.cons(value), lam.body, NoTop, budget, low, high, logs)
                  case b: VBuiltin if b.expectsArgument =>
                    loop(ctx, env, b.applied(value), NoTop, budget, low, high, logs)
                  case _: VBuiltin | _: VCon | _: VDelay | _: VConstr =>
                    applyOther(function, value, budget, logs)
              case _: Forcing.type =>
                value match
                  case delay: VDelay =>
                    loop(ctx, delay.env, delay.body, NoTop, budget, low, high, logs)
                  case b: VBuiltin if b.expectsForce =>
                    loop(ctx, env, b.forced, NoTop, budget, low, high, logs)
                  case _: VBuiltin | _: VCon | _: VLamAbs | _: VConstr =>
                    forceOther(value, budget, logs)
              case _: NoTop.type =>
                ctx match
                  // `returnCek (FrameAwaitFunTerm ..)` (`Cek/Internal.hs:898-899`, plutus 1.70.0.0)
                  case frame: Context.AwaitFunTerm =>
                    loop(frame.next, frame.env, frame.argument, value, budget, low, high, logs)

                  // `returnCek (FrameAwaitArg ..)`, `applyEvaluate`
                  // (`Cek/Internal.hs:903-904,986-1008`, plutus 1.70.0.0)
                  case frame: Context.AwaitArg =>
                    frame.function match
                      case lam: VLamAbs =>
                        loop(
                          frame.next,
                          lam.env.cons(value),
                          lam.body,
                          NoTop,
                          budget,
                          low,
                          high,
                          logs
                        )
                      case b: VBuiltin if b.expectsArgument =>
                        loop(frame.next, env, b.applied(value), NoTop, budget, low, high, logs)
                      case _: VBuiltin | _: VCon | _: VDelay | _: VConstr =>
                        applyOther(frame.function, value, budget, logs)

                  // `forceEvaluate` (`Cek/Internal.hs:958-977`, plutus 1.70.0.0)
                  case frame: Context.Force =>
                    value match
                      case delay: VDelay =>
                        loop(frame.next, delay.env, delay.body, NoTop, budget, low, high, logs)
                      case b: VBuiltin if b.expectsForce =>
                        loop(frame.next, env, b.forced, NoTop, budget, low, high, logs)
                      case _: VBuiltin | _: VCon | _: VLamAbs | _: VConstr =>
                        forceOther(value, budget, logs)

                  // `returnCek NoFrame` (`Cek/Internal.hs:892-894`, plutus 1.70.0.0)
                  case _: Context.NoFrame.type => finish(value, budget, low, high, logs)

                  case frame: (Context.AwaitFunValues | Context.Constr | Context.Cases) =>
                    returned(frame, env, value, budget, logs) match
                      case next: Next =>
                        loop(next.ctx, next.env, next.control, NoTop, budget, low, high, logs)
                      case report: CekReport => report

    /** The stack of frames with `top` made a frame on `ctx`; `env` is the environment of an
      * argument held there, which the term being computed shares.
      */
    private def framed(top: Top, env: Env[CekValue], ctx: Context): Context = top match
      case _: NoTop.type        => ctx
      case argument: Fix[TermF] => Context.AwaitFunTerm(env, argument, ctx)
      case function: CekValue   => Context.AwaitArg(function, ctx)
      case _: Forcing.type      => Context.Force(ctx)

    /** `spendAccumulatedBudget` (`Cek/Internal.hs:1011-1027`, plutus 1.70.0.0) once the counted
      * steps reach the slippage: the budget after it, or the end of the evaluation if it overspent
      * or the stop gives a reason. The stop is asked each time the counted steps are spent, so at
      * most every `Slippage` steps; it changes no charge.
      */
    private def settle(
        budget: ExBudget,
        low: Long,
        high: Int,
        logs: List[String]
    ): ExBudget | Halt[S] =
      val spent = flush(budget, low, high)
      if exhausted(spent) then Halt(outOfBudget(spent, logs))
      else
        stop() match
          case Some(reason) => Halt(reason)
          case None         => spent

    /** `lookupVarName` of a variable the environment does not bind (`Cek/Internal.hs:1082-1088`,
      * plutus 1.70.0.0): the failure, once the counted steps are spent if they are due, as before
      * any other step acts ([[loop]]).
      */
    private def unbound(
        index: DeBruijn,
        budget: ExBudget,
        low: Long,
        high: Int,
        logs: List[String]
    ): CekReport | S =
      (if (high >>> 8) >= Slippage then settle(budget, low, high, logs) else budget) match
        case spent: ExBudget =>
          fail(CekError.OpenTermEvaluated(index), Some(Cause(Term.variable(index))), spent, logs)
        case halt: Halt[S] => halt.result

    /** `computeCek` of `constr` once its step is counted (`Cek/Internal.hs:864-868`, plutus
      * 1.70.0.0): its first field is computed in a frame for the rest; with none, it is a value.
      */
    private def constructed(constr: TermF.Constr[Term], env: Env[CekValue], ctx: Context): Next =
      if constr.fields.isEmpty then Next(ctx, env, VConstr(constr.tag, Nil))
      else Next(Context.Constr(env, constr.tag, constr.fields, 1, Nil, ctx), env, constr.fields(0))

    /** `returnCek` to the frames of `constr` and `case`: where the machine goes on, or its failure.
      */
    private def returned(
        frame: Context.AwaitFunValues | Context.Constr | Context.Cases,
        env: Env[CekValue],
        value: CekValue,
        budget: ExBudget,
        logs: List[String]
    ): Next | CekReport = frame match
      // `returnCek (FrameAwaitFunValueN ..)` and `(FrameAwaitFunConN ..)`
      // (`Cek/Internal.hs:906-921`, plutus 1.70.0.0): the first argument is applied, the rest wait.
      case Context.AwaitFunValues(first, rest, after) =>
        val next = rest match
          case Nil       => after
          case h :: tail => Context.AwaitFunValues(h, tail, after)
        value match
          case VLamAbs(body, closure)           => Next(next, closure.cons(first), body)
          case b: VBuiltin if b.expectsArgument => Next(next, env, b.applied(first))
          case _: VBuiltin | _: VCon | _: VDelay | _: VConstr =>
            applyOther(value, first, budget, logs)

      // `returnCek (FrameConstr ..)` (`Cek/Internal.hs:923-929`, plutus 1.70.0.0)
      case Context.Constr(fieldEnv, tag, fields, todo, done, next) =>
        if todo < fields.size then
          Next(
            Context.Constr(fieldEnv, tag, fields, todo + 1, value :: done, next),
            fieldEnv,
            fields(todo)
          )
        else Next(next, env, VConstr(tag, (value :: done).reverse))

      // `returnCek (FrameCases ..)` (`Cek/Internal.hs:931-950`, plutus 1.70.0.0)
      case Context.Cases(branchEnv, branches, next) =>
        value match
          case VConstr(tag, fields) =>
            // A tag of 2^63 or more is a negative `Long`, past every branch
            // (`Cek/Internal.hs:936-938`, plutus 1.70.0.0).
            val i = tag.bits
            if i >= 0L && i < branches.size then
              fields match
                case Nil => Next(next, branchEnv, branches(i.toInt))
                case h :: tail =>
                  Next(Context.AwaitFunValues(h, tail, next), branchEnv, branches(i.toInt))
            else fail(CekError.MissingCaseBranch(tag), Some(Cause.of(value)), budget, logs)
          case VCon(constant) =>
            caser.select(constant, branches) match
              case CaserBuiltin.Selection.Branch(branch) => Next(next, branchEnv, branch)
              case CaserBuiltin.Selection.Applied(branch, h :: tail) =>
                Next(Context.AwaitFunValues(VCon(h), tail.map(VCon(_)), next), branchEnv, branch)
              // `headSpine h [] = HeadOnly h` (`PlutusCore/Builtin/KnownType.hs:355`, plutus
              // 1.70.0.0)
              case CaserBuiltin.Selection.Applied(branch, Nil) => Next(next, branchEnv, branch)
              case CaserBuiltin.Selection.Refused(error) =>
                fail(CekError.CaseBuiltin(error), Some(Cause.of(value)), budget, logs)
          case _: VDelay | _: VLamAbs | _: VBuiltin =>
            fail(CekError.NonConstrScrutinized, Some(Cause.of(value)), budget, logs)

    /** A saturated application `b` by its held forms, or by [[Builtins.prepare]] (`evalBuiltinApp`,
      * above): its result with the budget and the logs after it, or the report of its failure. It
      * is out of [[loop]], so that the forms the success-only ones leave do not take the JIT's
      * inlining budget of the loop's hot steps.
      */
    private def evaluated(b: VBuiltin, budget: ExBudget, logs: List[String]): Saturated =
      builtins.held(b.function) match
        // on the arguments as the machine holds them, with nothing made for them
        case Some(held) =>
          held.unlifting.refusal(b.function, b.arguments) match
            case Some(failure) =>
              builtinFailure(
                b,
                BuiltinFailure.Unlifting(failure),
                failure.message.toVector,
                budget,
                logs
              )
            case None =>
              val spent = held.costing.spend(b.function, b.arguments, budget, this)
              if exhausted(spent) then outOfBudget(spent, logs)
              else
                held.denotation.applied(b.function, b.arguments) match
                  case Outcome.Success(result, emitted) =>
                    Evaluated(result, spent, emit(logs, emitted))
                  case Outcome.Failure(failure, emitted) =>
                    builtinFailure(b, failure, emitted, spent, logs)
        // a builtin a component of which reads its arguments only in order: unlifted once, the
        // costing and the denotation reading what the unlifting made
        case None =>
          val prepared = builtins.prepare(b.function, b.arguments.reverseIterator.toVector)
          val spent = spendAll(budget, prepared.cost)
          if exhausted(spent) then outOfBudget(spent, logs)
          else
            prepared.result() match
              case Outcome.Success(result, emitted) => Evaluated(result, spent, emit(logs, emitted))
              case Outcome.Failure(failure, emitted) =>
                builtinFailure(b, failure, emitted, spent, logs)

    /** `forceEvaluate` of anything but a `delay` and a builtin that expects a `force`
      * (`Cek/Internal.hs:963-977`, plutus 1.70.0.0): a failure.
      */
    private def forceOther(value: CekValue, budget: ExBudget, logs: List[String]): CekReport =
      value match
        case b: VBuiltin =>
          fail(
            CekError.BuiltinTermArgumentExpected,
            Some(Cause(Term.force(CekValue.discharge(b)))),
            budget,
            logs
          )
        case _: VCon | _: VDelay | _: VLamAbs | _: VConstr =>
          fail(CekError.NonPolymorphicInstantiation, Some(Cause.of(value)), budget, logs)

    /** `applyEvaluate` of anything but a `lam` and a builtin that expects an argument
      * (`Cek/Internal.hs:995-1008`, plutus 1.70.0.0): a failure.
      */
    private def applyOther(
        function: CekValue,
        argument: CekValue,
        budget: ExBudget,
        logs: List[String]
    ): CekReport = function match
      case b: VBuiltin =>
        fail(
          CekError.UnexpectedBuiltinTermArgument,
          Some(Cause(CekValue.dischargeApplied(b, argument))),
          budget,
          logs
        )
      case _: VCon | _: VDelay | _: VLamAbs | _: VConstr =>
        fail(CekError.NonFunctionalApplication, Some(Cause.of(function)), budget, logs)

    /** A saturated application `b` that failed, after the logs it emits. */
    private def builtinFailure(
        b: VBuiltin,
        failure: BuiltinFailure,
        emitted: Vector[String],
        budget: ExBudget,
        logs: List[String]
    ): CekReport =
      fail(CekError.Builtin(b.function, failure), Some(Cause.of(b)), budget, emit(logs, emitted))

    /** `spendAccumulatedBudget` (`Cek/Internal.hs:1011-1027`, plutus 1.70.0.0): for each
      * [[StepKind]] in order, its count times its cost, stopping at the kind that overspends.
      */
    private def flush(budget: ExBudget, low: Long, high: Int): ExBudget =
      @tailrec def go(b: ExBudget, kind: Int): ExBudget =
        if kind >= stepCosts.size then b
        else
          val count =
            if kind < LowKinds then (low >>> (kind << 3)) & 0xffL else (high & 0xff).toLong
          val after = spend(b, stepCosts(kind).times(count))
          if exhausted(after) then after else go(after, kind + 1)
      go(budget, 0)

    /** The spender of the mode (`ExBudgetMode.hs:55-57,146-165`, plutus 1.70.0.0). */
    def spend(budget: ExBudget, cpu: SatInt, memory: SatInt): ExBudget =
      if restricting then ExBudget(budget.cpu - cpu, budget.memory - memory)
      else ExBudget(budget.cpu + cpu, budget.memory + memory)

    private def spend(budget: ExBudget, cost: ExBudget): ExBudget =
      spend(budget, cost.cpu, cost.memory)

    /** A restricting budget is negative only once a charge has overspent it, which fails the
      * evaluation (`ExBudgetMode.hs:155-165`, plutus 1.70.0.0).
      */
    def exhausted(budget: ExBudget): Boolean =
      restricting && (budget.cpu < SatInt.zero || budget.memory < SatInt.zero)

    /** `returnCek NoFrame` (`Cek/Internal.hs:892-894`, plutus 1.70.0.0): spend the counted steps,
      * then the value is the result.
      */
    private def finish(
        value: CekValue,
        budget: ExBudget,
        low: Long,
        high: Int,
        logs: List[String]
    ): CekReport =
      val settled = flush(budget, low, high)
      if exhausted(settled) then outOfBudget(settled, logs)
      else
        val result = value match
          case VCon(constant) => CekResult.SuccessConstant(constant)
          case other          => CekResult.SuccessNonConstant(other)
        CekReport(result, state(settled), logs.reverse.toVector)

    private def fail(
        error: CekError,
        cause: Option[Cause],
        budget: ExBudget,
        logs: List[String]
    ): CekReport =
      CekReport(CekResult.Failure(CekFailure(error, cause)), state(budget), logs.reverse.toVector)

    private def outOfBudget(budget: ExBudget, logs: List[String]): CekReport =
      fail(CekError.OutOfBudget(budget), None, budget, logs)

    private def state(budget: ExBudget): BudgetState = mode match
      case BudgetMode.Restricting(limit) => BudgetState.Restricted(limit, budget)
      case BudgetMode.Counting           => BudgetState.Counted(budget)

    private def emit(logs: List[String], emitted: Vector[String]): List[String] =
      emitted.foldLeft(logs)((acc, line) => line :: acc)
