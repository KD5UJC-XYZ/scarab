// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import java.nio.charset.CharacterCodingException
import java.util.IdentityHashMap
import scala.annotation.tailrec
import scala.util.control.{ControlThrowable, NoStackTrace}
import io.bullet.borer.Borer
import scalus.serialization.flat.FlatDecodingError
import scalus.uplc.DefaultFun
import scalus.uplc.eval.{
  BuiltinError,
  BuiltinException,
  BuiltinTermArgumentExpectedMachineError,
  CaseOnBuiltinError,
  DeserializationError,
  EvaluationFailure,
  InvalidReturnValue,
  KnownTypeUnliftingError,
  MachineError,
  MissingCaseBranch,
  NonConstrScrutinized,
  NonFunctionalApplicationMachineError,
  NonPolymorphicInstantiationMachineError,
  OpenTermEvaluatedMachineError,
  OutOfExBudgetError,
  UnexpectedBuiltinTermArgumentMachineError,
  UnknownBuiltin
}
import xyz.kd5ujc.scarab.plutus.{
  BackendFailure,
  EvalFailure,
  ExternalScriptFailure,
  ExternalScriptProblem,
  ScriptFailure,
  ScriptProblem
}

/** Closed classification of every Scalus decode and evaluation `Throwable` into Scarab's shared
  * `plutus` algebra (ADR 0027, ADR 0017).
  *
  * Critically, Scalus's `CekMachine` catches `NonFatal(e)` inside builtin execution and wraps it in
  * `BuiltinError(..., cause = e)`, and converts any `Exception` during builtin runtime lookup into
  * `UnknownBuiltin` (discarding its cause). [[classifyEvalError]] and [[classifyDecodeError]]
  * therefore validate the entire cause chain (bounded to depth 16, cycle-safe) and fail closed to
  * `EvalFailure.Unsupported(BackendFailure.*)` whenever a cause is a JVM `Error`, provider defect,
  * unrecognized exception, ambiguous runtime lookup, or exceeds the inspection bound.
  */
private[plutus] object ScalusErrorClassification:
  private val MaxCauseDepth = 16

  /** Control signal raised inside [[InterruptibleBudgetSpender]] when the worker thread is
    * interrupted. Extends `ControlThrowable` (fatal to `NonFatal`) so `CekMachine` does not wrap it
    * in `BuiltinError`; caught immediately at the interpreter boundary.
    */
  final class InterruptedSignal extends ControlThrowable with NoStackTrace

  /** Optional class handle for `scalus.uplc.eval.PlutusCoreVersionNotAvailable`, which exists in
    * Scalus 1.5.0+ snapshots (1.73 / F17 fix) and is absent in Maven Central 1.5.0.
    */
  private val versionNotAvailableClass: Option[Class[?]] =
    scala.util.Try(Class.forName("scalus.uplc.eval.PlutusCoreVersionNotAvailable")).toOption

  private def isVersionNotAvailable(error: Throwable): Boolean =
    versionNotAvailableClass.exists(_.isInstance(error))

  private def detailOf(error: Throwable): String =
    Option(error.getMessage).filter(_.nonEmpty).getOrElse(error.getClass.getName)

  private def isDecodeCauseSafe(err: Throwable): Boolean = err match
    case _: FlatDecodingError | _: Borer.Error[?] | _: IllegalArgumentException |
        _: IndexOutOfBoundsException | _: CharacterCodingException =>
      true
    case _ => false

  private def isBuiltinCauseSafe(err: Throwable): Boolean = err match
    case _: BuiltinException | _: DeserializationError | _: KnownTypeUnliftingError |
        _: IllegalArgumentException | _: ArithmeticException | _: IndexOutOfBoundsException |
        _: NoSuchElementException | _: UnsupportedOperationException | _: Borer.Error[?] |
        _: CharacterCodingException =>
      true
    case _ => false

  /** Inspect an entire cause chain (bounded to [[MaxCauseDepth]], cycle-safe). Returns `Some(bf)`
    * if any link is a backend failure, an `Error`, an unrecognized exception, or if the chain
    * exceeds the depth bound; returns `None` only when every link satisfies `isSafe`.
    */
  private def inspectCauseChain(
      root: Throwable,
      isSafe: Throwable => Boolean,
      nativeBuiltin: Option[DefaultFun]
  ): Option[BackendFailure] =
    val seen = new IdentityHashMap[Throwable, java.lang.Boolean]()

    def defectFor(err: Throwable): BackendFailure = err match
      case _: InterruptedSignal  => BackendFailure.Interrupted
      case _: StackOverflowError => BackendFailure.StackExhausted
      case e: LinkageError =>
        nativeBuiltin match
          case Some(bn) if ScalusNativeCrypto.nativeBuiltins.contains(bn) =>
            BackendFailure.NativeCryptoUnavailable(s"$bn: ${detailOf(e)}")
          case _ => BackendFailure.Defect(e)
      case e: (NullPointerException | ClassCastException | MatchError | NotImplementedError |
            IllegalStateException) =>
        nativeBuiltin match
          case Some(bn)
              if ScalusNativeCrypto.nativeBuiltins.contains(bn) && !ScalusNativeCrypto.available =>
            BackendFailure.NativeCryptoUnavailable(s"$bn: ${detailOf(e)}")
          case _ => BackendFailure.Defect(e)
      case other => BackendFailure.Defect(other)

    @tailrec def loop(current: Option[Throwable], depth: Int): Option[BackendFailure] =
      current match
        case None => None
        case Some(err) =>
          if depth <= 0 then Some(BackendFailure.Defect(root))
          else if seen.containsKey(err) then Some(BackendFailure.Defect(root))
          else
            val _ = seen.put(err, java.lang.Boolean.TRUE)
            err match
              case _: InterruptedSignal | _: StackOverflowError | _: Error |
                  _: NullPointerException | _: ClassCastException | _: MatchError |
                  _: NotImplementedError | _: IllegalStateException =>
                Some(defectFor(err))
              case other if isSafe(other) =>
                loop(Option(other.getCause), depth - 1)
              case other =>
                Some(BackendFailure.Defect(other))

    loop(Some(root), MaxCauseDepth)

  /** Classify an exception thrown while decoding Flat bytes with Scalus's `ProgramFlatCodec`.
    * `Left` is an unavailable/defect outcome; `Right` is a proven script decode refusal.
    */
  def classifyDecodeError(error: Throwable): Either[BackendFailure, ScriptProblem] =
    inspectCauseChain(error, isDecodeCauseSafe, nativeBuiltin = None) match
      case Some(bf) => Left(bf)
      case None =>
        error match
          case e: (FlatDecodingError | Borer.Error[?] | IllegalArgumentException) =>
            Right(ScriptProblem.External(ExternalScriptProblem.FlatDecode, detailOf(e)))
          case other =>
            Left(BackendFailure.Defect(other))

  /** Classify an exception thrown while running Scalus's `PlutusVM.evaluateScript`. */
  def classifyEvalError(
      error: Throwable,
      logs: Vector[String],
      programVersion: (Int, Int, Int)
  ): EvalFailure =
    error match
      case _: InterruptedSignal  => EvalFailure.Unsupported(BackendFailure.Interrupted)
      case _: StackOverflowError => EvalFailure.Unsupported(BackendFailure.StackExhausted)
      case e: Error              => EvalFailure.Unsupported(BackendFailure.Defect(e))
      case _: OutOfExBudgetError => EvalFailure.OutOfBudget
      case e: EvaluationFailure =>
        EvalFailure.Script(
          ScriptFailure.External(ExternalScriptFailure.ExplicitError, detailOf(e), logs)
        )
      case e: InvalidReturnValue =>
        EvalFailure.Script(
          ScriptFailure.External(ExternalScriptFailure.InvalidReturnValue, detailOf(e), logs)
        )
      case e: BuiltinError =>
        classifyBuiltinCause(e.builtin, e.cause, logs)
      case e: UnknownBuiltin =>
        // Scalus CekMachine converts any Exception during builtin runtime lookup into
        // UnknownBuiltin and discards its cause; Phase-1 admission has already validated
        // builtin availability, so a runtime UnknownBuiltin is an ambiguous backend defect.
        EvalFailure.Unsupported(BackendFailure.Defect(e))
      case e if isVersionNotAvailable(e) =>
        val (maj, min, pat) = programVersion
        EvalFailure.Decode(
          ScriptProblem.External(
            ExternalScriptProblem.VersionUnavailable(BigInt(maj), BigInt(min), BigInt(pat)),
            detailOf(e)
          )
        )
      case e: (BuiltinException | DeserializationError | KnownTypeUnliftingError) =>
        inspectCauseChain(e, isBuiltinCauseSafe, nativeBuiltin = None) match
          case Some(bf) => EvalFailure.Unsupported(bf)
          case None =>
            EvalFailure.Script(
              ScriptFailure.External(ExternalScriptFailure.BuiltinFailure, detailOf(e), logs)
            )
      case e: (OpenTermEvaluatedMachineError | CaseOnBuiltinError | MissingCaseBranch |
            NonConstrScrutinized | BuiltinTermArgumentExpectedMachineError |
            NonFunctionalApplicationMachineError | NonPolymorphicInstantiationMachineError |
            UnexpectedBuiltinTermArgumentMachineError) =>
        // Phase-2 setup scope checks run upfront in ScalusAdmission.checkSetup with exact
        // offending indices; an OpenTermEvaluatedMachineError inside CEK only arises when
        // NoCaseConstr mode skips constr/case, matching Scarab's CekError -> EvalFailure.Script.
        EvalFailure.Script(
          ScriptFailure.External(ExternalScriptFailure.MachineFailure, detailOf(e), logs)
        )
      case e: MachineError =>
        EvalFailure.Script(
          ScriptFailure.External(ExternalScriptFailure.MachineFailure, detailOf(e), logs)
        )
      case other =>
        EvalFailure.Unsupported(BackendFailure.Defect(other))

  /** Inspect `BuiltinError.cause` and its entire cause chain (bounded to depth 16, cycle-safe) so a
    * provider defect, JNI linkage failure, `AssertionError`, unrecognized nested exception, or
    * stack overflow wrapped by `CekMachine` never masquerades as a script verdict.
    */
  private[scalus] def classifyBuiltinCause(
      builtin: DefaultFun,
      cause: Throwable,
      logs: Vector[String]
  ): EvalFailure =
    Option(cause) match
      case None =>
        EvalFailure.Unsupported(
          BackendFailure.Defect(
            new IllegalStateException(s"$builtin: BuiltinError without cause")
          )
        )
      case Some(err) =>
        inspectCauseChain(err, isBuiltinCauseSafe, nativeBuiltin = Some(builtin)) match
          case Some(bf) =>
            EvalFailure.Unsupported(bf)
          case None =>
            EvalFailure.Script(
              ScriptFailure.External(
                ExternalScriptFailure.BuiltinFailure,
                s"$builtin: ${detailOf(err)}",
                logs
              )
            )
