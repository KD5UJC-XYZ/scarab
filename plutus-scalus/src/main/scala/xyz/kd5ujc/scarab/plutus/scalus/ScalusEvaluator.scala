// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.plutus.scalus

import java.util.concurrent.atomic.AtomicInteger
import cats.Id
import cats.effect.kernel.Sync
import cats.syntax.all.*
import scalus.cardano.ledger.{CostModels, ExUnits as ScalusExUnits, MajorProtocolVersion}
import scalus.uplc.{DeBruijnedProgram, ProgramFlatCodec}
import scalus.uplc.eval.{
  BudgetSpender,
  CekValue,
  ExBudgetCategory,
  Log,
  Logger,
  MachineParams,
  PlutusVM,
  RestrictingBudgetSpender
}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.plutus.{
  BackendFailure,
  BoundedCache,
  EvalFailure,
  EvalRequest,
  EvalResult,
  ExUnits,
  Limits,
  PlutusBackend,
  PlutusData,
  PlutusLanguage,
  ScarabEvaluator,
  ScriptDecodeFailure,
  ScriptDecoder,
  ScriptEvaluator,
  Weight
}
import xyz.kd5ujc.scarab.uplc.PlutusRelease

/** [[ScriptEvaluator]] and [[ScriptDecoder]] interpreters backed by unmodified upstream Scalus
  * (`org.scalus:scalus_3`, ADR 0027 amendment of 2026-12-14).
  *
  *   - Zero local patches: runs Scalus's own `ProgramFlatCodec`, `MachineParams.fromCostModels`,
  *     `PlutusVM`, and `RestrictingBudgetSpender` directly.
  *   - Shared interpreter & heap-bounded cache invariants matching [[ScarabEvaluator]]: phase-1
  *     `validate` reuses cached admissions without populating on misses; only successful admissions
  *     are cached, keyed on `Bytes.compact` and bounded by [[ScalusProgramWeight]]; VM cache keys
  *     include `(PlutusRelease, PlutusLanguage.evaluatedAs, protocolMajor, costModel)`.
  *   - Cooperative interruptibility via [[InterruptibleBudgetSpender]] polling thread interruption
  *     every [[InterruptPollInterval]] budget charges (observing CEK step charges; not Flat decode,
  *     argument conversion, single long builtins, or result discharge).
  *   - All 22 native crypto builtins (ADR 0020) are guarded by
  *     [[ScalusNativeCrypto.ensureVerified]] (requiring digest, shadowing, startup-path, and
  *     known-answer verification before `CryptoJni` is ever initialized), and `BuiltinError.cause`
  *     is unwrapped so provider/JNI defects never masquerade as script verdicts.
  */
object ScalusEvaluator:
  private val Contexts = 16
  private val InterruptPollInterval = 1024
  private val Mainnet: PlutusRelease = PlutusRelease.Plutus1_71

  private[scalus] val Programs: Limits = ScarabEvaluator.Programs

  private[scalus] def programs(maxHeap: Long): Limits = ScarabEvaluator.programs(maxHeap)

  /** A fresh interpreter with its own caches, of plutus 1.71.0.0. */
  def pure: ScriptEvaluator[Id] = Interpreter()(using Mainnet)

  /** A fresh decoder with its own caches, of plutus 1.71.0.0. */
  def pureDecoder: ScriptDecoder[Id] = Interpreter()(using Mainnet)

  /** A fresh evaluator and decoder sharing caches, of plutus 1.71.0.0. */
  def interpreter: ScriptEvaluator[Id] & ScriptDecoder[Id] = Interpreter()(using Mainnet)

  /** A fresh evaluator and decoder of `release` sharing caches. */
  def forRelease(release: PlutusRelease): ScriptEvaluator[Id] & ScriptDecoder[Id] =
    Interpreter()(using release)

  private lazy val shared = Interpreter()(using Mainnet)

  /** Shared default Scalus evaluator (plutus 1.71.0.0). */
  lazy val default: ScriptEvaluator[Id] = shared

  /** Shared default Scalus decoder (reuses programs kept by [[default]]). */
  lazy val defaultDecoder: ScriptDecoder[Id] = shared

  /** Shared interruptible Scalus evaluator for mempool hard time limits. */
  lazy val interruptible: ScriptEvaluator[Id] = interruptible(shared)

  private[scalus] def interruptible(interpreter: Interpreter): ScriptEvaluator[Id] =
    interpreter.evaluate(_, interruptible = true)

  /** Build a [[PlutusBackend]] backed by Scalus for `release` without a heap-scaled cache. */
  def backend(release: PlutusRelease): PlutusBackend =
    if release == Mainnet then PlutusBackend(default, defaultDecoder, interruptible)
    else of(Interpreter()(using release))

  /** Build a heap-bounded [[PlutusBackend]] backed by Scalus for `maxHeap` bytes and `release`. */
  def forHeap(maxHeap: Long, release: PlutusRelease): PlutusBackend =
    of(Interpreter(programs(maxHeap))(using release))

  private def of(interpreter: Interpreter): PlutusBackend =
    PlutusBackend(interpreter, interpreter, interruptible(interpreter))

  /** The same interpreter suspended in `F`, blocking-safe and interruptible. */
  def suspended[F[_]: Sync](release: PlutusRelease = Mainnet): ScriptEvaluator[F] =
    val underlying = Interpreter()(using release)
    request => Sync[F].interruptible(underlying.evaluate(request, interruptible = true))

  /** Phase-1 admitted script held in the program cache: either ready for Scalus VM execution or
    * already proven to fail Phase-2 setup (unavailable version or open term) so Scalus's decoder is
    * never invoked on unavailable wide-version programs that cannot execute.
    */
  private[scalus] enum AdmittedProgram:
    case Ready(program: DeBruijnedProgram, usesNativeCrypto: Boolean, wire: WireAdmission)
    case RejectedAtSetup(wire: WireAdmission)

    def wireAdmission: WireAdmission = this match
      case Ready(_, _, wire)     => wire
      case RejectedAtSetup(wire) => wire

  private final case class VmKey(
      release: PlutusRelease,
      language: PlutusLanguage,
      protocolMajor: Int,
      costModel: Vector[Long]
  )

  private final case class ProgramKey(
      language: PlutusLanguage,
      protocolMajor: Int,
      script: Bytes
  )

  /** Seam for tests injecting faults at the Flat decode or VM evaluation boundary. */
  private[scalus] type RawDecode = Array[Byte] => ProgramFlatCodec.DecodeResult
  private[scalus] type RawEval = (PlutusVM, DeBruijnedProgram, BudgetSpender, Logger) => Unit

  private val defaultRawDecode: RawDecode = ProgramFlatCodec.decodeFlatWithRemainingBytes
  private val defaultRawEval: RawEval = (vm, program, spender, logger) =>
    val _ = vm.evaluateScript(program, spender, logger)

  private[scalus] def injected(
      decode: RawDecode = defaultRawDecode,
      eval: RawEval = defaultRawEval,
      verifyNativeCrypto: () => Either[NativeCryptoProblem, Unit] = () =>
        ScalusNativeCrypto.ensureVerified(),
      limits: Limits = Programs
  )(using PlutusRelease): Interpreter =
    new Interpreter(limits, decode, eval, verifyNativeCrypto)

  /** Cooperative `BudgetSpender` wrapper for Scalus's `CekMachine` (FUN-2 (b): single-evaluation
    * JVM interop bridge). Polls `Thread.currentThread().isInterrupted` on entry and every
    * [[InterruptPollInterval]] charges, aborting via
    * [[ScalusErrorClassification.InterruptedSignal]].
    */
  private final class InterruptibleBudgetSpender(delegate: BudgetSpender) extends BudgetSpender:
    private val counter = new AtomicInteger(0)

    @SuppressWarnings(Array("org.wartremover.warts.Throw"))
    private def checkInterrupted(): Unit =
      if Thread.currentThread().isInterrupted then
        throw new ScalusErrorClassification.InterruptedSignal

    def spendBudget(
        cat: ExBudgetCategory,
        budget: ScalusExUnits,
        env: collection.immutable.Seq[(String, CekValue)]
    ): Unit =
      val n = counter.getAndIncrement()
      if (n & (InterruptPollInterval - 1)) == 0 then checkInterrupted()
      delegate.spendBudget(cat, budget, env)

    def getSpentBudget: ScalusExUnits = delegate.getSpentBudget

  private[scalus] final class Interpreter(
      limits: Limits = Programs,
      rawDecode: RawDecode = defaultRawDecode,
      rawEval: RawEval = defaultRawEval,
      verifyNativeCrypto: () => Either[NativeCryptoProblem, Unit] = () =>
        ScalusNativeCrypto.ensureVerified()
  )(using release: PlutusRelease)
      extends ScriptEvaluator[Id]
      with ScriptDecoder[Id]:

    private val vms =
      BoundedCache.counted[VmKey, Either[BackendFailure, PlutusVM]](Contexts)

    private val programs =
      BoundedCache[ProgramKey, Either[ScriptDecodeFailure, AdmittedProgram]](
        limits,
        (key, admitted) =>
          admitted.fold(
            _ => Weight.unbounded,
            entry => ScalusProgramWeight.admittedEntry(key.script, entry, limits.weight)
          )
      )

    /** Number of programs currently kept and their estimated weight. */
    private[scalus] def held: (Int, Weight) =
      val now = programs.snapshot
      (now.size, now.weight)

    /** Whether `script` is kept in the cache without changing LRU order. */
    private[scalus] def holds(language: PlutusLanguage, protocol: Int, script: Bytes): Boolean =
      programs.snapshot.peek(ProgramKey(language, protocol, script)).isDefined

    /** Scripts currently kept, least recently used first. */
    private[scalus] def scripts: Vector[Bytes] = programs.snapshot.keys.map(_.script)

    def evaluate(request: EvalRequest): EvalResult = evaluate(request, interruptible = false)

    def evaluate(request: EvalRequest, interruptible: Boolean): EvalResult =
      if !ScalusSupport.canEvaluate(release, request.protocolMajor) then
        failure(
          EvalFailure.Unsupported(
            BackendFailure.ReleaseUnsupported(release, request.protocolMajor)
          )
        )
      else
        bounded(request.budget).fold(
          failure(_),
          maxBudget =>
            guarded(reason => failure(EvalFailure.Unsupported(reason))) {
              if interruptible && Thread.currentThread().isInterrupted then
                failure(EvalFailure.Unsupported(BackendFailure.Interrupted))
              else
                admitted(request.language, request.protocolMajor, request.script) match
                  case Left(ScriptDecodeFailure.Malformed(problem)) =>
                    failure(EvalFailure.Decode(problem))
                  case Left(ScriptDecodeFailure.Unavailable(reason)) =>
                    failure(EvalFailure.Unsupported(reason))
                  case Right(AdmittedProgram.RejectedAtSetup(wire)) =>
                    ScalusAdmission.checkSetup(
                      request.language,
                      request.protocolMajor,
                      wire
                    ) match
                      case Left(setupFailure) => failure(setupFailure)
                      case Right(()) =>
                        failure(
                          EvalFailure.Unsupported(
                            BackendFailure.Defect(
                              new IllegalStateException(
                                s"RejectedAtSetup passed checkSetup for ${wire.version}"
                              )
                            )
                          )
                        )
                  case Right(AdmittedProgram.Ready(program, usesNativeCrypto, wire)) =>
                    ScalusAdmission.checkSetup(
                      request.language,
                      request.protocolMajor,
                      wire
                    ) match
                      case Left(setupFailure) =>
                        failure(setupFailure)
                      case Right(()) =>
                        val nativeOk: Either[NativeCryptoProblem, Unit] =
                          if usesNativeCrypto then verifyNativeCrypto()
                          else Right(())
                        nativeOk match
                          case Left(problem) =>
                            failure(
                              EvalFailure.Unsupported(
                                BackendFailure.NativeCryptoUnavailable(problem.message)
                              )
                            )
                          case Right(()) =>
                            vmFor(request) match
                              case Left(reason) =>
                                failure(EvalFailure.Unsupported(reason))
                              case Right(vm) =>
                                run(vm, program, request.args, maxBudget, interruptible)
            }
        )

    /** Phase-1 well-formedness check: reuses a cached admission hit, never populates the cache on a
      * miss (matching [[ScarabEvaluator.Interpreter.validate]]).
      */
    def validate(
        language: PlutusLanguage,
        protocolMajor: Int,
        script: Bytes
    ): Either[ScriptDecodeFailure, Unit] =
      if !ScalusSupport.canEvaluate(release, protocolMajor) then
        Left(
          ScriptDecodeFailure.Unavailable(
            BackendFailure.ReleaseUnsupported(release, protocolMajor)
          )
        )
      else
        guarded[Either[ScriptDecodeFailure, Unit]](reason =>
          Left(ScriptDecodeFailure.Unavailable(reason))
        )(
          programs
            .get(ProgramKey(language, protocolMajor, script))
            .getOrElse(decodeFresh(language, protocolMajor, script))
            .void
        )

    private def admitted(
        language: PlutusLanguage,
        protocolMajor: Int,
        script: Bytes
    ): Either[ScriptDecodeFailure, AdmittedProgram] =
      val owned = script.compact
      programs.getOrElseUpdate(
        ProgramKey(language, protocolMajor, owned),
        decodeFresh(language, protocolMajor, owned)
      )(_.isRight)

    private def decodeFresh(
        language: PlutusLanguage,
        protocolMajor: Int,
        script: Bytes
    ): Either[ScriptDecodeFailure, AdmittedProgram] =
      ScalusAdmission.checkWireAdmission(language, protocolMajor, script) match
        case Left(problem) =>
          Left(ScriptDecodeFailure.Malformed(problem))
        case Right(wire) =>
          if !ScalusAdmission.isSetupValid(language, protocolMajor, wire) then
            Right(AdmittedProgram.RejectedAtSetup(wire))
          else
            ScalusScriptBytes.unwrapDefiniteByteString(script.toArray) match
              case None =>
                Left(
                  ScriptDecodeFailure.Unavailable(
                    BackendFailure.Defect(
                      new IllegalStateException(
                        "Scalus byte-string unwrap disagreed after wire admission succeeded"
                      )
                    )
                  )
                )
              case Some((flatBytes, _)) =>
                val decoded = Either
                  .catchOnly[Throwable](rawDecode(flatBytes))
                  .leftMap { err =>
                    // Wire admission already accepted the script bytes per the reference decoder,
                    // so any failure in Scalus's second decoder is a backend disagreement rather
                    // than a ledger-malformed script (never convert to false phase-1 rejection).
                    ScalusErrorClassification
                      .classifyDecodeError(err)
                      .fold(
                        ScriptDecodeFailure.Unavailable(_),
                        _ => ScriptDecodeFailure.Unavailable(BackendFailure.Defect(err))
                      )
                  }
                decoded.flatMap { result =>
                  if result.remainder.nonEmpty then
                    Left(
                      ScriptDecodeFailure.Unavailable(
                        BackendFailure.Defect(
                          new IllegalStateException(
                            s"Scalus Flat decoder disagreed after wire admission: " +
                              s"${result.remainder.length} trailing bytes"
                          )
                        )
                      )
                    )
                  else
                    val prog = result.program
                    ScalusAdmission
                      .checkDecodedProgram(language, protocolMajor, wire.version, prog)
                      .leftMap(ScriptDecodeFailure.Malformed(_))
                      .map(AdmittedProgram.Ready(prog, _, wire))
                }

    private def vmFor(request: EvalRequest): Either[BackendFailure, PlutusVM] =
      val evaluatedAs = request.language.evaluatedAs
      val key = VmKey(release, evaluatedAs, request.protocolMajor, request.costModel)
      vms.getOrElseUpdate(
        key,
        buildVm(evaluatedAs, request.protocolMajor, request.costModel)
      )(_.isRight)

    private def buildVm(
        evaluatedAs: PlutusLanguage,
        protocolMajor: Int,
        costModel: Vector[Long]
    ): Either[BackendFailure, PlutusVM] =
      Either
        .catchOnly[Throwable] {
          val lang = ScalusSupport.languageOf(evaluatedAs)
          val pv = MajorProtocolVersion(protocolMajor)
          val params = MachineParams.fromCostModels(
            CostModels(Map(evaluatedAs.id -> costModel)),
            lang,
            pv
          )
          evaluatedAs match
            case PlutusLanguage.V1                     => PlutusVM.makePlutusV1VM(params, pv)
            case PlutusLanguage.V2                     => PlutusVM.makePlutusV2VM(params, pv)
            case PlutusLanguage.V3 | PlutusLanguage.V4 => PlutusVM.makePlutusV3VM(params, pv)
        }
        .leftMap {
          case _: StackOverflowError => BackendFailure.StackExhausted
          case e: IllegalArgumentException =>
            BackendFailure.CostModelInvalid(Option(e.getMessage).getOrElse(e.getClass.getName))
          case other => BackendFailure.Defect(other)
        }

    private def run(
        vm: PlutusVM,
        program: DeBruijnedProgram,
        args: Vector[PlutusData],
        maxBudget: ScalusExUnits,
        interruptible: Boolean
    ): EvalResult =
      val applied = args.foldLeft(program)((prog, arg) => prog $ ScalusDataBridge.toScalus(arg))
      val baseSpender = new RestrictingBudgetSpender(maxBudget)
      val spender: BudgetSpender =
        if interruptible then new InterruptibleBudgetSpender(baseSpender) else baseSpender
      val logger = new Log()
      Either
        .catchOnly[Throwable](rawEval(vm, applied, spender, logger))
        .fold(
          error =>
            val logs = logger.getLogs.toVector
            val spent = toExUnits(baseSpender.getSpentBudget)
            val reason =
              ScalusErrorClassification.classifyEvalError(error, logs, program.version)
            reason match
              case EvalFailure.Unsupported(_) | EvalFailure.Decode(_) | EvalFailure.OpenTerm(_) =>
                EvalResult.Failure(reason, ExUnits.zero, Vector.empty)
              case _ =>
                EvalResult.Failure(reason, spent, logs)
          ,
          _ => EvalResult.Success(toExUnits(baseSpender.getSpentBudget), logger.getLogs.toVector)
        )

  private def bounded(budget: ExUnits): Either[EvalFailure, ScalusExUnits] =
    Either.cond(
      budget.mem.isValidLong && budget.steps.isValidLong &&
        budget.mem >= 0 && budget.steps >= 0,
      ScalusExUnits(memory = budget.mem.toLong, steps = budget.steps.toLong),
      EvalFailure.Unsupported(BackendFailure.BudgetOutOfRange(budget))
    )

  private def toExUnits(budget: ScalusExUnits): ExUnits =
    ExUnits(BigInt(budget.memory), BigInt(budget.steps))

  private def failure(reason: EvalFailure): EvalResult =
    EvalResult.Failure(reason, ExUnits.zero, Vector.empty)

  private def guarded[A](unavailable: BackendFailure => A)(body: => A): A =
    Either
      .catchOnly[Throwable](body)
      .fold(
        {
          case _: ScalusErrorClassification.InterruptedSignal =>
            unavailable(BackendFailure.Interrupted)
          case _: StackOverflowError => unavailable(BackendFailure.StackExhausted)
          case error                 => unavailable(BackendFailure.Defect(error))
        },
        identity
      )
