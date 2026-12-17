// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.ndc

import cats.syntax.all.*
import scala.annotation.tailrec
import scalus.cardano.ledger.{CostModels, ExUnits as ScalusExUnits, MajorProtocolVersion}
import scalus.uplc.{
  Constant as ScalusConstant,
  DeBruijn,
  DeBruijnedProgram,
  DefaultUni as ScalusUni,
  Program as ScalusProgram,
  ProgramFlatCodec,
  Term as ScalusTerm,
  UplcParser as ScalusUplcParser
}
import scalus.uplc.builtin.Builtins as ScalusBuiltins
import scalus.uplc.eval.{MachineParams, NoLogger, PlutusVM, RestrictingBudgetSpender}
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Value as CborValue}
import xyz.kd5ujc.scarab.plutus.{BackendFailure, EvalFailure, ExUnits, PlutusData, PlutusLanguage}
import xyz.kd5ujc.scarab.plutus.scalus.{
  ScalusAdmission,
  ScalusDataBridge,
  ScalusErrorClassification,
  ScalusNativeCrypto,
  ScalusScriptBytes,
  ScalusSupport
}
import xyz.kd5ujc.scarab.uplc.{
  Availability,
  Constant as UplcConstant,
  DeBruijn as UplcDeBruijn,
  DefaultUni as UplcUni,
  PlutusRelease,
  Program,
  ProgramVersion,
  ProtocolMajor,
  Term as UplcTerm,
  Text as UplcTextValue,
  Value as UplcValue,
  Word64
}
import xyz.kd5ujc.scarab.uplc.bls.{G1Element, G2Element}
import xyz.kd5ujc.scarab.uplc.cost.ExBudget
import xyz.kd5ujc.scarab.uplc.ledger.LedgerEval
import xyz.kd5ujc.scarab.uplc.text.UplcPrinter

/** Unmodified upstream Scalus backend for pragma-org's `uplc-conformance` and `uplc-turbo` NDC
  * scenarios (ADR 0027 amendment of 2026-12-14).
  *
  * Raw Flat decoding (`ProgramFlatCodec.decodeFlatWithRemainingBytes`), UPLC text parsing
  * (`scalus.uplc.UplcParser`), and CEK evaluation (`PlutusVM.evaluateDeBruijnedTerm`) stay
  * completely independent of Scarab's `uplc` module. Result-term conversion from `scalus.uplc.Term`
  * to `xyz.kd5ujc.scarab.uplc.Term` is deferred inside [[Run.Evaluated]]'s thunk so `uplc-turbo`
  * never pays conversion overhead inside its timed evaluation loop.
  */
object ScalusNdcBackend extends UplcBackend:
  /** Plutus 1.71.0.0, matching [[OwnBackend]] for the NDC scenarios. */
  private given PlutusRelease = PlutusRelease.Plutus1_71

  final case class Context(
      language: PlutusLanguage,
      protocol: Int,
      vm: PlutusVM
  )

  def context(
      language: PlutusLanguage,
      protocol: Int,
      costModel: Vector[Long]
  ): Either[Unanswered, Context] =
    if !ScalusSupport.canEvaluate(summon[PlutusRelease], protocol) then
      Left(Unanswered.Scalus(BackendFailure.ReleaseUnsupported(summon[PlutusRelease], protocol)))
    else
      val evaluatedAs = language.evaluatedAs
      Either
        .catchOnly[Throwable] {
          val lang = ScalusSupport.languageOf(evaluatedAs)
          val pv = MajorProtocolVersion(protocol)
          val params = MachineParams.fromCostModels(
            CostModels(Map(evaluatedAs.id -> costModel)),
            lang,
            pv
          )
          val vm = evaluatedAs match
            case PlutusLanguage.V1                     => PlutusVM.makePlutusV1VM(params, pv)
            case PlutusLanguage.V2                     => PlutusVM.makePlutusV2VM(params, pv)
            case PlutusLanguage.V3 | PlutusLanguage.V4 => PlutusVM.makePlutusV3VM(params, pv)
          Context(language, protocol, vm)
        }
        .leftMap {
          case _: StackOverflowError => Unanswered.Scalus(BackendFailure.StackExhausted)
          case e: IllegalArgumentException =>
            Unanswered.Scalus(
              BackendFailure.CostModelInvalid(Option(e.getMessage).getOrElse(e.getClass.getName))
            )
          case other => Unanswered.Scalus(BackendFailure.Defect(other))
        }

  def script(context: Context, script: Bytes): Either[Run, Prepared] =
    ScalusScriptBytes.unwrapDefiniteByteString(script.toArray) match
      case None =>
        Left(
          Run.Failed(
            Verdict.ParseDecode,
            "script does not start with a definite-length CBOR byte string"
          )
        )
      case Some((_, trailing)) if trailing > 0 && context.language.id >= PlutusLanguage.V3.id =>
        Left(
          Run.Failed(Verdict.ParseDecode, s"$trailing trailing bytes after CBOR script byte string")
        )
      case Some((flatBytes, _)) =>
        Either
          .catchOnly[Throwable](ProgramFlatCodec.decodeFlatWithRemainingBytes(flatBytes))
          .leftMap { err =>
            ScalusErrorClassification
              .classifyDecodeError(err)
              .fold(
                bf => Run.NoVerdict(Unanswered.Scalus(bf)),
                problem => Run.Failed(Verdict.ParseDecode, problem.toString)
              )
          }
          .flatMap { decoded =>
            if decoded.remainder.nonEmpty then
              Left(
                Run.Failed(
                  Verdict.ParseDecode,
                  s"${decoded.remainder.length} trailing bytes inside Flat payload"
                )
              )
            else prepareDecoded(context, decoded.program, fromFlat = true)
          }

  def text(context: Context, program: Program): Either[Run, Prepared] =
    source(context, UplcPrinter.program(program, UplcPrinter.Naming.Fresh))._2

  /** Scalus's own UPLC text parser (`scalus.uplc.UplcParser`), De Bruijn conversion, and Flat
    * encoder (`ProgramFlatCodec.encodeFlat`), never routing through `uplc` 's parser or Flat codec.
    */
  def source(context: Context, text: String): (Route, Either[Run, Prepared]) =
    // `ScalusUplcParser` uncompresses BLS12-381 literals through `Blst` while parsing, so verify
    // native crypto before invoking the parser so `CryptoJni` is never initialized unverified.
    ScalusNativeCrypto.ensureVerified() match
      case Left(problem) =>
        (
          Route.Refused,
          Left(
            Run.NoVerdict(
              Unanswered.Scalus(BackendFailure.NativeCryptoUnavailable(problem.message))
            )
          )
        )
      case Right(()) =>
        val parsed = Either.catchOnly[Throwable](ScalusUplcParser().parseProgram(text)) match
          case Left(_: StackOverflowError) =>
            Left(Run.NoVerdict(Unanswered.Scalus(BackendFailure.StackExhausted)))
          case Left(err) =>
            Left(Run.NoVerdict(Unanswered.Scalus(BackendFailure.Defect(err))))
          case Right(Left(message)) =>
            Left(Run.Failed(Verdict.ParseDecode, message))
          case Right(Right(program)) =>
            Right(program)

        parsed match
          case Left(run) => (Route.Refused, Left(run))
          case Right(program: ScalusProgram) =>
            val debruijnRes = Either
              .catchOnly[Throwable] {
                val _ = DeBruijn.deBruijnTerm(program.term, throwOnFreeVariable = true)
                DeBruijn.deBruijnProgram(program)
              }
              .leftMap {
                case _: StackOverflowError =>
                  Run.NoVerdict(Unanswered.Scalus(BackendFailure.StackExhausted))
                case e: IllegalArgumentException =>
                  Run.Failed(
                    Verdict.ParseDecode,
                    Option(e.getMessage).getOrElse(e.getClass.getName)
                  )
                case other => Run.NoVerdict(Unanswered.Scalus(BackendFailure.Defect(other)))
              }
            debruijnRes match
              case Left(run) => (Route.Refused, Left(run))
              case Right(debruijn) =>
                if hasUnencodableConstant(debruijn.term) then
                  (Route.Unencodable, prepareDecoded(context, debruijn, fromFlat = false))
                else
                  val encoded = Either
                    .catchOnly[Throwable](ProgramFlatCodec.encodeFlat(debruijn))
                    .leftMap {
                      case _: StackOverflowError =>
                        Run.NoVerdict(Unanswered.Scalus(BackendFailure.StackExhausted))
                      case other => Run.NoVerdict(Unanswered.Scalus(BackendFailure.Defect(other)))
                    }
                    .flatMap(flatBytes =>
                      Cbor
                        .encode(CborValue.ByteString(Bytes.fromArray(flatBytes)))
                        .leftMap(err => Run.NoVerdict(Unanswered.TermConversion(err.toString)))
                    )
                  encoded match
                    case Left(run)        => (Route.Encoded, Left(run))
                    case Right(cborBytes) => (Route.Encoded, script(context, cborBytes))

  private def prepareDecoded(
      context: Context,
      program: DeBruijnedProgram,
      fromFlat: Boolean
  ): Either[Run, Prepared] =
    val (maj, min, pat) = program.version
    val protocol = ProtocolMajor(context.protocol)
    for
      version <- ProgramVersion
        .of(BigInt(maj), BigInt(min), BigInt(pat))
        .toRight(Run.Failed(Verdict.ParseDecode, s"negative program version $maj.$min.$pat"))
      needsNativeCrypto <-
        if fromFlat then
          ScalusAdmission
            .checkDecodedProgram(context.language, context.protocol, version, program)
            .leftMap(problem => Run.Failed(Verdict.ParseDecode, problem.toString))
        else Right(usesNativeCrypto(program.term))
      _ <- Availability
        .checkProgramVersion(context.language, protocol, version)
        .leftMap(refusal => Run.Failed(Verdict.ParseDecode, refusal.toString))
      _ <- ScalusAdmission
        .checkScope(LedgerEval.scopeMode(protocol), program.term)
        .leftMap(err => Run.Failed(Verdict.EvaluationFailure, err.toString))
      _ <-
        if needsNativeCrypto then
          ScalusNativeCrypto
            .ensureVerified()
            .leftMap(problem =>
              Run.NoVerdict(
                Unanswered.Scalus(BackendFailure.NativeCryptoUnavailable(problem.message))
              )
            )
        else Right(())
    yield Prepared(version, evaluate(context, program))

  /** Pure CEK evaluation on Scalus's `PlutusVM` within `limit`. Result-term conversion stays inside
    * the lazy thunk of [[Run.Evaluated]] so `uplc-turbo` measures VM evaluation alone.
    */
  private def evaluate(context: Context, program: DeBruijnedProgram)(limit: ExBudget): Run =
    val cpu = limit.cpu.toLong
    val mem = limit.memory.toLong
    if cpu < 0L || mem < 0L then
      Run.NoVerdict(
        Unanswered.Scalus(
          BackendFailure.BudgetOutOfRange(ExUnits(BigInt(mem), BigInt(cpu)))
        )
      )
    else
      val spender = new RestrictingBudgetSpender(ScalusExUnits(memory = mem, steps = cpu))
      Either
        .catchOnly[Throwable](context.vm.evaluateDeBruijnedTerm(program.term, spender, NoLogger))
        .fold(
          error =>
            ScalusErrorClassification.classifyEvalError(error, Vector.empty, program.version) match
              case EvalFailure.OutOfBudget =>
                Run.Failed(Verdict.OutOfBudget, Option(error.getMessage).getOrElse("out of budget"))
              case EvalFailure.Decode(problem) =>
                Run.Failed(Verdict.ParseDecode, problem.toString)
              case EvalFailure.Script(failure) =>
                Run.Failed(Verdict.EvaluationFailure, failure.toString)
              case EvalFailure.OpenTerm(index) =>
                Run.Failed(Verdict.EvaluationFailure, s"free de Bruijn index $index")
              case EvalFailure.Unsupported(reason) =>
                Run.NoVerdict(Unanswered.Scalus(reason))
          ,
          resultTerm =>
            val spent = spender.getSpentBudget
            Run.Evaluated(
              ExBudget.of(spent.steps, spent.memory),
              () => ScalusTermBridge.toUplcTerm(resultTerm)
            )
        )

  private def hasUnencodableConstant(root: ScalusTerm): Boolean =
    @tailrec def constantUnencodable(pending: List[ScalusConstant]): Boolean = pending match
      case Nil => false
      case head :: rest =>
        head match
          case _: ScalusConstant.BLS12_381_G1_Element | _: ScalusConstant.BLS12_381_G2_Element |
              _: ScalusConstant.BLS12_381_MlResult =>
            true
          case ScalusConstant.List(_, items)  => constantUnencodable(items ::: rest)
          case ScalusConstant.Array(_, items) => constantUnencodable(items.toList ::: rest)
          case ScalusConstant.Pair(a, b)      => constantUnencodable(a :: b :: rest)
          case _                              => constantUnencodable(rest)

    @tailrec def loop(pending: List[ScalusTerm]): Boolean = pending match
      case Nil => false
      case head :: rest =>
        head match
          case ScalusTerm.Const(c, _) =>
            if constantUnencodable(c :: Nil) then true else loop(rest)
          case ScalusTerm.LamAbs(_, body, _) => loop(body :: rest)
          case ScalusTerm.Apply(f, a, _)     => loop(f :: a :: rest)
          case ScalusTerm.Force(t, _)        => loop(t :: rest)
          case ScalusTerm.Delay(t, _)        => loop(t :: rest)
          case ScalusTerm.Constr(_, args, _) => loop(args.foldRight(rest)(_ :: _))
          case ScalusTerm.Case(s, alts, _)   => loop(s :: alts.foldRight(rest)(_ :: _))
          case _                             => loop(rest)

    loop(root :: Nil)

  private def usesNativeCrypto(root: ScalusTerm): Boolean =
    @tailrec def loop(pending: List[ScalusTerm]): Boolean = pending match
      case Nil => false
      case head :: rest =>
        head match
          case ScalusTerm.Builtin(fun, _) if ScalusNativeCrypto.nativeBuiltins.contains(fun) =>
            true
          case ScalusTerm.Const(c, _) if hasUnencodableConstant(ScalusTerm.Const(c)) =>
            true
          case ScalusTerm.LamAbs(_, body, _) => loop(body :: rest)
          case ScalusTerm.Apply(f, a, _)     => loop(f :: a :: rest)
          case ScalusTerm.Force(t, _)        => loop(t :: rest)
          case ScalusTerm.Delay(t, _)        => loop(t :: rest)
          case ScalusTerm.Constr(_, args, _) => loop(args.foldRight(rest)(_ :: _))
          case ScalusTerm.Case(s, alts, _)   => loop(s :: alts.foldRight(rest)(_ :: _))
          case _                             => loop(rest)

    loop(root :: Nil)

/** Stack-safe conversion from a Scalus `Term` / `Constant` / `DefaultUni` to Scarab's `uplc` AST,
  * invoked only when `UplcConformanceMain` formats a successful evaluation result for its JSON
  * report.
  */
private[ndc] object ScalusTermBridge:
  private enum UniFrame:
    case ListWrap
    case ArrayWrap
    case PairFirst(second: ScalusUni)
    case PairSecond(first: UplcUni)

  private enum UniStep:
    case Down(cur: ScalusUni)
    case Up(value: UplcUni)

  def toUplcUni(root: ScalusUni): Either[Unanswered, UplcUni] =
    @tailrec def loop(step: UniStep, stack: List[UniFrame]): Either[Unanswered, UplcUni] =
      step match
        case UniStep.Down(cur) =>
          cur match
            case ScalusUni.Integer    => loop(UniStep.Up(UplcUni.Integer), stack)
            case ScalusUni.ByteString => loop(UniStep.Up(UplcUni.ByteString), stack)
            case ScalusUni.String     => loop(UniStep.Up(UplcUni.String), stack)
            case ScalusUni.Unit       => loop(UniStep.Up(UplcUni.Unit), stack)
            case ScalusUni.Bool       => loop(UniStep.Up(UplcUni.Bool), stack)
            case ScalusUni.Data       => loop(UniStep.Up(UplcUni.Data), stack)
            case ScalusUni.BLS12_381_G1_Element =>
              loop(UniStep.Up(UplcUni.Bls12_381_G1_Element), stack)
            case ScalusUni.BLS12_381_G2_Element =>
              loop(UniStep.Up(UplcUni.Bls12_381_G2_Element), stack)
            case ScalusUni.BLS12_381_MlResult => loop(UniStep.Up(UplcUni.Bls12_381_MlResult), stack)
            case ScalusUni.BuiltinValue       => loop(UniStep.Up(UplcUni.Value), stack)
            case ScalusUni.Apply(ScalusUni.ProtoList, elem) =>
              loop(UniStep.Down(elem), UniFrame.ListWrap :: stack)
            case ScalusUni.Apply(ScalusUni.ProtoArray, elem) =>
              loop(UniStep.Down(elem), UniFrame.ArrayWrap :: stack)
            case ScalusUni.Apply(ScalusUni.Apply(ScalusUni.ProtoPair, first), second) =>
              loop(UniStep.Down(first), UniFrame.PairFirst(second) :: stack)
            case other =>
              Left(Unanswered.TermConversion(s"unsupported DefaultUni: $other"))
        case UniStep.Up(value) =>
          stack match
            case Nil => Right(value)
            case UniFrame.ListWrap :: rest =>
              loop(UniStep.Up(UplcUni.List(value)), rest)
            case UniFrame.ArrayWrap :: rest =>
              loop(UniStep.Up(UplcUni.Array(value)), rest)
            case UniFrame.PairFirst(second) :: rest =>
              loop(UniStep.Down(second), UniFrame.PairSecond(value) :: rest)
            case UniFrame.PairSecond(first) :: rest =>
              loop(UniStep.Up(UplcUni.Pair(first, value)), rest)

    loop(UniStep.Down(root), Nil)

  private enum ConstFrame:
    case PairFirst(second: ScalusConstant)
    case PairSecond(first: UplcConstant)
    case SeqItems(
        elemType: UplcUni,
        isArray: Boolean,
        done: Vector[UplcConstant],
        remaining: List[ScalusConstant]
    )

  private enum ConstStep:
    case Down(cur: ScalusConstant)
    case Up(value: UplcConstant)

  def toUplcConstant(root: ScalusConstant): Either[Unanswered, UplcConstant] =
    @tailrec def loop(step: ConstStep, stack: List[ConstFrame]): Either[Unanswered, UplcConstant] =
      step match
        case ConstStep.Down(cur) =>
          cur match
            case ScalusConstant.Integer(v) => loop(ConstStep.Up(UplcConstant.Integer(v)), stack)
            case ScalusConstant.ByteString(bs) =>
              loop(ConstStep.Up(UplcConstant.ByteString(Bytes.fromArray(bs.bytes))), stack)
            case ScalusConstant.String(s) =>
              loop(ConstStep.Up(UplcConstant.String(UplcTextValue.fromString(s))), stack)
            case ScalusConstant.Unit    => loop(ConstStep.Up(UplcConstant.Unit), stack)
            case ScalusConstant.Bool(b) => loop(ConstStep.Up(UplcConstant.Bool(b)), stack)
            case ScalusConstant.Data(d) =>
              loop(ConstStep.Up(UplcConstant.Data(ScalusDataBridge.fromScalus(d))), stack)
            case ScalusConstant.BLS12_381_G1_Element(g1) =>
              val bytes = Bytes.fromArray(g1.toCompressedByteString.bytes)
              loop(
                ConstStep.Up(UplcConstant.Bls12_381_G1_Element(G1Element.fromCompressed(bytes))),
                stack
              )
            case ScalusConstant.BLS12_381_G2_Element(g2) =>
              val bytes = Bytes.fromArray(g2.toCompressedByteString.bytes)
              loop(
                ConstStep.Up(UplcConstant.Bls12_381_G2_Element(G2Element.fromCompressed(bytes))),
                stack
              )
            case ScalusConstant.BLS12_381_MlResult(_) =>
              Left(
                Unanswered.TermConversion(
                  "BLS12-381 MlResult constant has no public byte representation in Scalus"
                )
              )
            case ScalusConstant.BuiltinValue(v) =>
              toUplcValue(v) match
                case Left(err) => Left(err)
                case Right(uv) => loop(ConstStep.Up(UplcConstant.Value(uv)), stack)
            case ScalusConstant.Pair(a, b) =>
              loop(ConstStep.Down(a), ConstFrame.PairFirst(b) :: stack)
            case ScalusConstant.List(elemUni, items) =>
              toUplcUni(elemUni) match
                case Left(err) => Left(err)
                case Right(u) =>
                  items match
                    case Nil => loop(ConstStep.Up(UplcConstant.List.empty(u)), stack)
                    case head :: tail =>
                      loop(
                        ConstStep.Down(head),
                        ConstFrame.SeqItems(u, isArray = false, Vector.empty, tail) :: stack
                      )
            case ScalusConstant.Array(elemUni, items) =>
              toUplcUni(elemUni) match
                case Left(err) => Left(err)
                case Right(u) =>
                  items.toList match
                    case Nil =>
                      UplcConstant.Array.of(u, Vector.empty) match
                        case Left(e)  => Left(Unanswered.TermConversion(e.toString))
                        case Right(a) => loop(ConstStep.Up(a), stack)
                    case head :: tail =>
                      loop(
                        ConstStep.Down(head),
                        ConstFrame.SeqItems(u, isArray = true, Vector.empty, tail) :: stack
                      )
        case ConstStep.Up(value) =>
          stack match
            case Nil => Right(value)
            case ConstFrame.PairFirst(second) :: rest =>
              loop(ConstStep.Down(second), ConstFrame.PairSecond(value) :: rest)
            case ConstFrame.PairSecond(first) :: rest =>
              loop(ConstStep.Up(UplcConstant.Pair(first, value)), rest)
            case ConstFrame.SeqItems(u, isArray, done, Nil) :: rest =>
              val all = done :+ value
              val built: Either[UplcConstant.ElementTypeMismatch, UplcConstant] =
                if isArray then UplcConstant.Array.of(u, all)
                else UplcConstant.List.of(u, all)
              built match
                case Left(e)  => Left(Unanswered.TermConversion(e.toString))
                case Right(c) => loop(ConstStep.Up(c), rest)
            case ConstFrame.SeqItems(u, isArray, done, head :: tail) :: rest =>
              loop(
                ConstStep.Down(head),
                ConstFrame.SeqItems(u, isArray, done :+ value, tail) :: rest
              )

    loop(ConstStep.Down(root), Nil)

  private def toUplcValue(v: scalus.uplc.builtin.BuiltinValue): Either[Unanswered, UplcValue] =
    val asData = Either
      .catchOnly[Throwable](ScalusBuiltins.valueData(v))
      .leftMap(err => Unanswered.TermConversion(s"valueData failed: $err"))
    asData.flatMap { data =>
      ScalusDataBridge.fromScalus(data) match
        case PlutusData.Map(outerEntries) =>
          outerEntries.foldM(UplcValue.empty) { case (acc, (csData, tokensData)) =>
            (csData, tokensData) match
              case (PlutusData.B(csBytes), PlutusData.Map(innerEntries)) =>
                UplcValue.Key(csBytes) match
                  case None =>
                    Left(Unanswered.TermConversion(s"Value currency key too long: ${csBytes.size}"))
                  case Some(csKey) =>
                    innerEntries.foldM(acc) { case (acc2, (tnData, qtyData)) =>
                      (tnData, qtyData) match
                        case (PlutusData.B(tnBytes), PlutusData.I(amount)) =>
                          (UplcValue.Key(tnBytes), UplcValue.Quantity(amount)) match
                            case (Some(tnKey), Some(qty)) =>
                              Right(acc2.updated(csKey, tnKey, qty))
                            case (None, _) =>
                              Left(
                                Unanswered.TermConversion(
                                  s"Value token key too long: ${tnBytes.size}"
                                )
                              )
                            case (_, None) =>
                              Left(
                                Unanswered.TermConversion(s"Value quantity out of range: $amount")
                              )
                        case other =>
                          Left(Unanswered.TermConversion(s"unexpected Value inner entry: $other"))
                    }
              case other =>
                Left(Unanswered.TermConversion(s"unexpected Value outer entry: $other"))
          }
        case other =>
          Left(Unanswered.TermConversion(s"valueData returned non-Map Data: $other"))
    }

  private enum TermFrame:
    case LamWrap
    case ForceWrap
    case DelayWrap
    case AppFn(arg: ScalusTerm)
    case AppArg(fn: UplcTerm)
    case ConstrFields(tag: Word64, done: Vector[UplcTerm], remaining: List[ScalusTerm])
    case CaseScrut(branches: List[ScalusTerm])
    case CaseBranches(scrutinee: UplcTerm, done: Vector[UplcTerm], remaining: List[ScalusTerm])

  private enum TermStep:
    case Down(cur: ScalusTerm)
    case Up(value: UplcTerm)

  def toUplcTerm(root: ScalusTerm): Either[Unanswered, UplcTerm] =
    @tailrec def loop(step: TermStep, stack: List[TermFrame]): Either[Unanswered, UplcTerm] =
      step match
        case TermStep.Down(cur) =>
          cur match
            case ScalusTerm.Var(ndb, _) =>
              UplcDeBruijn.fromInt(ndb.index) match
                case Some(idx) => loop(TermStep.Up(UplcTerm.variable(idx)), stack)
                case None =>
                  Left(
                    Unanswered.TermConversion(s"negative De Bruijn index in result: ${ndb.index}")
                  )
            case ScalusTerm.LamAbs(_, body, _) =>
              loop(TermStep.Down(body), TermFrame.LamWrap :: stack)
            case ScalusTerm.Apply(f, arg, _) =>
              loop(TermStep.Down(f), TermFrame.AppFn(arg) :: stack)
            case ScalusTerm.Force(inner, _) =>
              loop(TermStep.Down(inner), TermFrame.ForceWrap :: stack)
            case ScalusTerm.Delay(inner, _) =>
              loop(TermStep.Down(inner), TermFrame.DelayWrap :: stack)
            case ScalusTerm.Const(c, _) =>
              toUplcConstant(c) match
                case Left(err) => Left(err)
                case Right(uc) => loop(TermStep.Up(UplcTerm.constant(uc)), stack)
            case ScalusTerm.Builtin(fun, _) =>
              ScalusAdmission.toUplcFun(fun) match
                case Some(uf) => loop(TermStep.Up(UplcTerm.builtin(uf)), stack)
                case None     => Left(Unanswered.TermConversion(s"unmapped Scalus builtin: $fun"))
            case ScalusTerm.Error(_) =>
              loop(TermStep.Up(UplcTerm.error), stack)
            case ScalusTerm.Constr(tag, args, _) =>
              val w64 = Word64.fromBits(tag.value)
              args match
                case Nil => loop(TermStep.Up(UplcTerm.constr(w64, Vector.empty)), stack)
                case head :: tail =>
                  loop(
                    TermStep.Down(head),
                    TermFrame.ConstrFields(w64, Vector.empty, tail) :: stack
                  )
            case ScalusTerm.Case(scrutinee, branches, _) =>
              loop(TermStep.Down(scrutinee), TermFrame.CaseScrut(branches) :: stack)
        case TermStep.Up(value) =>
          stack match
            case Nil                         => Right(value)
            case TermFrame.LamWrap :: rest   => loop(TermStep.Up(UplcTerm.lam(value)), rest)
            case TermFrame.ForceWrap :: rest => loop(TermStep.Up(UplcTerm.force(value)), rest)
            case TermFrame.DelayWrap :: rest => loop(TermStep.Up(UplcTerm.delay(value)), rest)
            case TermFrame.AppFn(arg) :: rest =>
              loop(TermStep.Down(arg), TermFrame.AppArg(value) :: rest)
            case TermFrame.AppArg(fn) :: rest => loop(TermStep.Up(UplcTerm.app(fn, value)), rest)
            case TermFrame.ConstrFields(tag, done, Nil) :: rest =>
              loop(TermStep.Up(UplcTerm.constr(tag, done :+ value)), rest)
            case TermFrame.ConstrFields(tag, done, head :: tail) :: rest =>
              loop(
                TermStep.Down(head),
                TermFrame.ConstrFields(tag, done :+ value, tail) :: rest
              )
            case TermFrame.CaseScrut(Nil) :: rest =>
              loop(TermStep.Up(UplcTerm.caseOf(value, Vector.empty)), rest)
            case TermFrame.CaseScrut(head :: tail) :: rest =>
              loop(TermStep.Down(head), TermFrame.CaseBranches(value, Vector.empty, tail) :: rest)
            case TermFrame.CaseBranches(scrutinee, done, Nil) :: rest =>
              loop(TermStep.Up(UplcTerm.caseOf(scrutinee, done :+ value)), rest)
            case TermFrame.CaseBranches(scrutinee, done, head :: tail) :: rest =>
              loop(
                TermStep.Down(head),
                TermFrame.CaseBranches(scrutinee, done :+ value, tail) :: rest
              )

    loop(TermStep.Down(root), Nil)
