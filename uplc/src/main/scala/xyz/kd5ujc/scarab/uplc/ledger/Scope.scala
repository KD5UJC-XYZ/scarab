// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.ledger

import scala.annotation.tailrec
import xyz.kd5ujc.scarab.uplc.{Program, Term, TermF, Word64}

/** Why the scope check refuses a term: the reference's `FreeVariableError`
  * (`PlutusCore/DeBruijn/Internal.hs:252-256`, plutus 1.70.0.0 `507cab8c`). Its other case,
  * `FreeUnique`, is about named terms, which the ledger never checks.
  */
enum FreeVariableError:
  /** `FreeIndex`: a variable no enclosing `lam` binds, or index 0. */
  case FreeIndex(index: Word64)

/** How far the scope check goes (`ScopeCheckMode`, `UntypedPlutusCore/Check/Scope.hs:15-19`, plutus
  * 1.72.0.0 `152220ae`). Plutus 1.70.0.0 and 1.71.0.0 have only the first, as the one behaviour of
  * their `checkScope`; `mkTermToEvaluate` chooses between the two ([[LedgerEval.scopeMode]]).
  */
enum ScopeCheckMode derives CanEqual:
  /** The check as plutus had it before #7968: it does not enter a `constr` or a `case`. */
  case NoCaseConstr

  /** The fixed check: it also enters the fields of a `constr` and the scrutinee and the branches of
    * a `case` (`Scope.hs:62-69`, plutus 1.72.0.0).
    */
  case Full

/** The scope check that `mkTermToEvaluate` makes of the applied term before the machine runs
  * (`PlutusLedgerApi/Common/Eval.hs:129-134`, plutus 1.72.0.0 `152220ae`): `checkScope`
  * (`UntypedPlutusCore/Check/Scope.hs:34-73`, plutus 1.72.0.0), in one of its modes.
  *
  * It descends into `lam`, `apply`, `force` and `delay` (`Scope.hs:44-61`); in
  * [[ScopeCheckMode.Full]] also into the fields of a `constr` and the scrutinee and branches of a
  * `case`, in that order (`Scope.hs:62-69`); every other term passes as it is (`Scope.hs:70-72`).
  * In [[ScopeCheckMode.NoCaseConstr]], which is plutus 1.70.0.0's and 1.71.0.0's only check
  * (`Scope.hs:28-55` at `507cab8c`), a free variable inside a `constr` or a `case` is found by the
  * machine only if it is evaluated (`OpenTermEvaluatedMachineError`, `Cek/Internal.hs:1082-1088`).
  *
  * The reference also requires every binder to carry index 0 (`Scope.hs:52-57`). A decoded binder
  * always does: its Flat encoding is empty and decodes as `deBruijnInitIndex`
  * (`PlutusCore/FlatInstances.hs:375-378,409-412`), and [[TermF.LamAbs]] keeps no binder.
  */
object Scope:

  /** `checkScope mode`: the first free index in the reference's order (pre-order, the function
    * before the argument, a `constr` 's fields and a `case` 's branches from the first, the
    * scrutinee before the branches, `Scope.hs:59-69`, plutus 1.72.0.0), on the heap, so as deep as
    * the term.
    */
  def check(mode: ScopeCheckMode, term: Term): Either[FreeVariableError, Unit] =
    // the term to check and the number of `lam` around it (the reference's `lvl`, a `Word`)
    @tailrec def go(pending: List[(Term, Long)]): Either[FreeVariableError, Unit] =
      pending match
        case Nil => Right(())
        case (t, level) :: rest =>
          t.unfix match
            // `i > 0 && fromIntegral i <= lvl`, unsigned (`Scope.hs:45-51`, plutus 1.72.0.0)
            case TermF.Var(name) =>
              val i = name.index.bits
              if i != 0L && java.lang.Long.compareUnsigned(i, level) <= 0 then go(rest)
              else Left(FreeVariableError.FreeIndex(name.index))
            case TermF.LamAbs(body) => go((body, level + 1) :: rest)
            case TermF.Apply(function, argument) =>
              go((function, level) :: (argument, level) :: rest)
            case TermF.Force(body)                                  => go((body, level) :: rest)
            case TermF.Delay(body)                                  => go((body, level) :: rest)
            case TermF.Constant(_) | TermF.Builtin(_) | TermF.Error => go(rest)
            case TermF.Constr(_, fields) =>
              mode match
                case ScopeCheckMode.Full         => go(at(level, fields, rest))
                case ScopeCheckMode.NoCaseConstr => go(rest)
            case TermF.Case(scrutinee, branches) =>
              mode match
                case ScopeCheckMode.Full => go((scrutinee, level) :: at(level, branches, rest))
                case ScopeCheckMode.NoCaseConstr => go(rest)
    go((term, 0L) :: Nil)

  /** `terms` at `level`, in their order, before `rest`. */
  private def at(
      level: Long,
      terms: Vector[Term],
      rest: List[(Term, Long)]
  ): List[(Term, Long)] =
    terms.foldRight(rest)((term, pending) => (term, level) :: pending)

  /** [[check]] of `program` 's term applied to constants, as `mkTermToEvaluate` applies a script to
    * its arguments (`Eval.hs:120-121,130-134`, plutus 1.72.0.0): the check of the term alone, which
    * the program keeps ([[Program.scope]]). The applied term is the script's term under `apply` s
    * whose arguments are constants; [[check]] visits a function before its argument, so the whole
    * of the script's term, at level 0, before any argument, and a constant always passes.
    */
  def applied(mode: ScopeCheckMode, program: Program): Either[FreeVariableError, Unit] =
    program.scope(mode)
