// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import scala.annotation.tailrec
import scalus.uplc.{DeBruijnedProgram, DefaultFun as ScalusFun, DefaultUni as ScalusUni, Term}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.plutus.{EvalFailure, ExternalScriptProblem, PlutusLanguage, ScriptProblem}
import xyz.kd5ujc.scarab.uplc.{
  Availability,
  DefaultFun as UplcFun,
  PlutusRelease,
  ProgramVersion,
  ProtocolMajor
}
import xyz.kd5ujc.scarab.uplc.flat.SerialisedScript
import xyz.kd5ujc.scarab.uplc.ledger.{FreeVariableError, LedgerEval, Scope, ScopeCheckMode}

private[scalus] opaque type FunKey = String
private[scalus] object FunKey:
  def apply(name: String): FunKey = name

/** Wire-level metadata extracted during Phase-1 admission from the exact Flat encoding without
  * retaining any `uplc.Term` AST in cache: the arbitrary-precision Plutus Core version (avoiding
  * Scalus 1.5.0's 32-bit `Int` narrowing of wide versions) and the exact 64-bit offending free De
  * Bruijn index in the release's scope mode (avoiding Scalus's `Int.MaxValue` index cap).
  */
private[scalus] final case class WireAdmission(
    version: ProgramVersion,
    openTermIndex: Option[BigInt]
)

/** Cardano ledger Phase-1 admission and Phase-2 setup checks over Flat script bytes and decoded
  * Scalus programs.
  *
  * Scalus's raw `ProgramFlatCodec` drops trailing tags in Flat constant type headers, narrows
  * 64-bit program versions to `Int` in 1.5.0, caps decoded De Bruijn indices at `Int.MaxValue`, and
  * skips per-release/per-protocol builtin availability, constant type-header bounds, `constr` field
  * bounds, and upfront scope checks. Running `SerialisedScript.deserialiseScript` + `Scope.applied`
  * during Phase-1 admission validates the exact wire encoding and preserves exact version and scope
  * metadata without retaining `uplc.Term`, while every evaluation still executes on unmodified
  * Scalus `PlutusVM`.
  */
private[scalus] object ScalusAdmission:

  /** Total mapping from Scalus `DefaultFun` values to Scarab `uplc.DefaultFun` values, built once
    * from both enum declarations.
    */
  private val uplcByName: Map[FunKey, UplcFun] =
    UplcFun.values.iterator.map(f => FunKey(f.productPrefix) -> f).toMap

  private val toUplcFunMap: Map[ScalusFun, UplcFun] =
    ScalusFun.values.iterator
      .flatMap(sf => uplcByName.get(FunKey(sf.productPrefix)).map(sf -> _))
      .toMap

  private[scalus] def toUplcFun(fun: ScalusFun): Option[UplcFun] = toUplcFunMap.get(fun)

  /** Flat type-header tag count matching `xyz.kd5ujc.scarab.uplc.DefaultUni.size`: every `Apply`
    * node and every leaf type contributes one tag.
    */
  private[scalus] def typeTagCount(uni: ScalusUni): Int =
    @tailrec def loop(pending: List[ScalusUni], total: Int): Int = pending match
      case Nil => total
      case head :: rest =>
        head match
          case ScalusUni.Apply(f, arg) => loop(f :: arg :: rest, total + 1)
          case _                       => loop(rest, total + 1)
    loop(uni :: Nil, 0)

  /** Exact wire-level Phase-1 admission via Cardano's `deserialiseScript` rules, returning the
    * arbitrary-precision `ProgramVersion` and exact 64-bit `Scope.applied` result while immediately
    * discarding the `uplc.Program` AST.
    */
  def checkWireAdmission(
      language: PlutusLanguage,
      protocolMajor: Int,
      script: Bytes
  )(using PlutusRelease): Either[ScriptProblem, WireAdmission] =
    val protocol = ProtocolMajor(protocolMajor)
    SerialisedScript.deserialiseScript(language, protocol, script) match
      case Left(err) => Left(ScriptProblem.Uplc(err))
      case Right(uplcProgram) =>
        val openIndex = Scope.applied(LedgerEval.scopeMode(protocol), uplcProgram) match
          case Right(())                                    => None
          case Left(FreeVariableError.FreeIndex(wordIndex)) => Some(wordIndex.toBigInt)
        Right(WireAdmission(uplcProgram.version, openIndex))

  /** Phase-1 checks on a decoded Scalus program (defending against any mismatch between wire and
    * Scalus AST) and single-pass native-crypto builtin scan. Returns `Right(usesNativeCrypto)`.
    */
  def checkDecodedProgram(
      language: PlutusLanguage,
      protocolMajor: Int,
      wireVersion: ProgramVersion,
      program: DeBruijnedProgram
  )(using PlutusRelease): Either[ScriptProblem, Boolean] =
    val protocol = ProtocolMajor(protocolMajor)
    val allowedBuiltins = Availability.builtins(language, protocol)
    val bounds = Availability.maxBounds(protocol)
    val allowsConstrCase = wireVersion.allowsConstrAndCase

    @tailrec def loop(
        pending: List[Term],
        usesNativeCrypto: Boolean
    ): Either[ScriptProblem, Boolean] =
      pending match
        case Nil => Right(usesNativeCrypto)
        case head :: rest =>
          head match
            case Term.Builtin(fun, _) =>
              toUplcFun(fun) match
                case Some(uf) if allowedBuiltins.contains(uf) =>
                  loop(rest, usesNativeCrypto || ScalusNativeCrypto.nativeBuiltins.contains(fun))
                case _ =>
                  Left(
                    ScriptProblem.External(
                      ExternalScriptProblem.FlatDecode,
                      s"builtin $fun is not available in $language at protocol $protocolMajor"
                    )
                  )
            case Term.Const(constant, _) =>
              val tags = typeTagCount(constant.tpe)
              bounds.typeTags.filter(bound => tags > bound) match
                case Some(bound) =>
                  Left(
                    ScriptProblem.External(
                      ExternalScriptProblem.FlatDecode,
                      s"constant type header has $tags tags, exceeding bound $bound at protocol $protocolMajor"
                    )
                  )
                case None =>
                  loop(rest, usesNativeCrypto)
            case Term.Constr(_, args, _) =>
              if !allowsConstrCase then
                Left(
                  ScriptProblem.External(
                    ExternalScriptProblem.FlatDecode,
                    s"constr is not allowed in program version $wireVersion"
                  )
                )
              else
                bounds.constrFields.filter(bound => args.sizeIs > bound) match
                  case Some(bound) =>
                    Left(
                      ScriptProblem.External(
                        ExternalScriptProblem.FlatDecode,
                        s"constr has ${args.size} fields, exceeding bound $bound at protocol $protocolMajor"
                      )
                    )
                  case None =>
                    loop(args.foldRight(rest)(_ :: _), usesNativeCrypto)
            case Term.Case(scrutinee, cases, _) =>
              if !allowsConstrCase then
                Left(
                  ScriptProblem.External(
                    ExternalScriptProblem.FlatDecode,
                    s"case is not allowed in program version $wireVersion"
                  )
                )
              else loop(scrutinee :: cases.foldRight(rest)(_ :: _), usesNativeCrypto)
            case Term.LamAbs(_, body, _) =>
              loop(body :: rest, usesNativeCrypto)
            case Term.Apply(f, arg, _) =>
              loop(f :: arg :: rest, usesNativeCrypto)
            case Term.Force(inner, _) =>
              loop(inner :: rest, usesNativeCrypto)
            case Term.Delay(inner, _) =>
              loop(inner :: rest, usesNativeCrypto)
            case Term.Var(_, _) | Term.Error(_) =>
              loop(rest, usesNativeCrypto)

    loop(program.term :: Nil, usesNativeCrypto = false)

  /** Pure typed check of whether Phase-2 setup succeeds (no eager formatting of arbitrary-precision
    * version numbers during Phase-1 admission).
    */
  def isSetupValid(
      language: PlutusLanguage,
      protocolMajor: Int,
      wire: WireAdmission
  ): Boolean =
    Availability
      .checkProgramVersion(language, ProtocolMajor(protocolMajor), wire.version)
      .isRight &&
      wire.openTermIndex.isEmpty

  /** Phase-2 setup checks (`mkTermToEvaluate` order: arbitrary-precision program version
    * availability first, then exact 64-bit scope result) executed before spending budget. Returns
    * typed `ScriptProblem.UplcVersion` without eagerly formatting `BigInt` version components.
    */
  def checkSetup(
      language: PlutusLanguage,
      protocolMajor: Int,
      wire: WireAdmission
  ): Either[EvalFailure, Unit] =
    val protocol = ProtocolMajor(protocolMajor)
    Availability
      .checkProgramVersion(language, protocol, wire.version)
      .left
      .map(refusal => EvalFailure.Decode(ScriptProblem.UplcVersion(refusal)))
      .flatMap { _ =>
        wire.openTermIndex match
          case Some(index) => Left(EvalFailure.OpenTerm(index))
          case None        => Right(())
      }

  /** Stack-safe scope traversal directly over a Scalus `Term`, used by the standalone Flat
    * conformance harness where programs are decoded without CBOR envelopes.
    */
  private[scalus] def checkScope(mode: ScopeCheckMode, term: Term): Either[EvalFailure, Unit] =
    val traverseConstrCase = mode == ScopeCheckMode.Full

    @tailrec def loop(pending: List[(Term, Int)]): Either[EvalFailure, Unit] =
      pending match
        case Nil => Right(())
        case (head, depth) :: rest =>
          head match
            case Term.Var(ndb, _) =>
              if ndb.index <= 0 || ndb.index > depth then
                Left(EvalFailure.OpenTerm(BigInt(ndb.index)))
              else loop(rest)
            case Term.LamAbs(_, body, _) =>
              loop((body, depth + 1) :: rest)
            case Term.Apply(f, arg, _) =>
              loop((f, depth) :: (arg, depth) :: rest)
            case Term.Force(inner, _) =>
              loop((inner, depth) :: rest)
            case Term.Delay(inner, _) =>
              loop((inner, depth) :: rest)
            case Term.Constr(_, args, _) =>
              if traverseConstrCase then loop(args.foldRight(rest)((a, acc) => (a, depth) :: acc))
              else loop(rest)
            case Term.Case(scrutinee, cases, _) =>
              if traverseConstrCase then
                loop((scrutinee, depth) :: cases.foldRight(rest)((c, acc) => (c, depth) :: acc))
              else loop(rest)
            case Term.Const(_, _) | Term.Builtin(_, _) | Term.Error(_) =>
              loop(rest)

    loop((term, 0) :: Nil)
