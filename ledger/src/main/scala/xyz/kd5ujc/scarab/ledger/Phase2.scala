// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import cats.Id
import cats.data.NonEmptyVector
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.DomainError
import xyz.kd5ujc.scarab.plutus.*

/** Phase-2 validation: every redeemer is evaluated against its script with the script context the
  * ledger builds. A transaction passes phase 2 when all of its scripts succeed within the budgets
  * the redeemers declare; the block's `is_valid` flag must equal that verdict.
  *
  * The evaluator is a pure function of the request (see [[ScriptEvaluator]]), so this stays a pure
  * function of the ledger state, the transaction and the era-history clock.
  */
object Phase2:
  /** An immutable machine result, in collection order, including budgets and trace output. */
  final case class Evaluation(redeemer: Redeemer, request: EvalRequest, result: EvalResult)

  final case class Failure(redeemer: Redeemer, request: EvalRequest, reason: EvalFailure)

  final case class Report(evaluations: Vector[Evaluation]):
    def scripts: Int = evaluations.size
    def used: ExUnits = evaluations.foldLeft(ExUnits.zero)((total, e) => total + e.result.spent)
    def logs: Vector[String] = evaluations.flatMap(_.result match
      case EvalResult.Success(_, logs)    => logs
      case EvalResult.Failure(_, _, logs) => logs)

  /** The reference retains every passing script and failure, in collection order. */
  enum Outcome:
    case Passed(report: Report)
    case Failed(report: Report, failures: NonEmptyVector[Failure])

    /** An implementation limit supplies no script verdict, whichever validity flag the tx carries.
      * Its completed prefix is evidence, never a substitute for the missing result.
      */
    case Unavailable(report: Report, redeemer: Redeemer, reason: EvalFailure.Unsupported)

    def passed: Boolean = this match
      case Passed(_) => true
      case _         => false

  final case class Defect(cause: Throwable) extends DomainError

  /** An immutable block body program whose scripts the node can evaluate in bounded parallel
    * workers (ADR 0018): the serial rules ([[serial]]), the executable reference, or an ordered
    * preparation ([[prepare]]) whose plan yields the same result. An era block run's
    * (`EraBlockRun.Body`, the runs of Alonzo to Conway, and `DijkstraBlockRun.Body`) is one.
    */
  trait Program[A]:
    def serial: A
    def hasScripts: Boolean

    /** Whether the body may be prepared: more than one transaction carries redeemers, and their
      * execution units are within the block's limit (BBODY's `validateExUnits`, which it checks
      * only after LEDGERS), so that what the workers evaluate ahead stays within what an admissible
      * block declares.
      */
    def preparable: Boolean

    /** The execution units the body's redeemers declare, summed over its transactions
      * (`getTotalExUnits`, the sum BBODY's `validateExUnits` takes).
      */
    def declared: ExUnits

    /** Whether the node prepares the body for its workers: it may be prepared ([[preparable]]), and
      * its scripts declare enough work for the preparation to pay ([[pays]]).
      */
    def worthwhile: Boolean = preparable && pays(declared)
    def prepare: Plan[A]

  /** The CPU steps a body's redeemers must declare, summed, for the node to prepare it for its
    * workers (#85, ADR 0018's amendment of 2026-11-24): below them preparing costs more than it
    * saves. Measured on 2026-11-24, each body serially and prepared at four workers in one JVM,
    * alternated: all eight recorded Leios testnet blocks that declare less lost 0.1 to 0.3 ms (5 to
    * 30%) prepared in each of three runs (`PlutusThresholdBench`, tools); on Dijkstra's and
    * Conway's blocks of 2 to 32 synthetic scripts preparing cost about 0.2 ms a block plus about 20
    * us a job and saved about three quarters of the scripts' evaluation, crossing near 0.35 billion
    * steps; on the recorded preprod window (`ConwayBodiesReplaySuite`, before #85 deleted the flat
    * Conway BBODY and the suite became `EraBodiesReplaySuite`) neither the era run nor the flat
    * rules' body gained below this floor, where the flat rules' lost. Declared, not spent, steps
    * decide, as only they are known before the scripts run: a block whose scripts declare more than
    * they spend is prepared though preparing may not pay. The overhead above is what the sampled
    * blocks showed, not a bound: where an early script's verdict is not its flag's, the workers may
    * already have evaluated later jobs the serial run never reaches, and the plan then runs the
    * rules again (ADR 0018); what they evaluate ahead is bounded by the block's limit of execution
    * units ([[Program.preparable]]).
    */
  val payingSteps: BigInt = BigInt(200000000)

  /** Whether a body whose redeemers declare `units` declares enough work for preparing it to pay
    * ([[payingSteps]]).
    */
  def pays(units: ExUnits): Boolean = units.steps >= payingSteps

  /** A prepared body: its jobs in dependency batches, each executed alone into a value, and the
    * only route to the body's result, which checks every reached verdict in transaction order.
    * Missing or foreign completed values are evaluated directly, never treated as a success. An
    * implementation's [[Completed]] is its own (a class of the plan), so that a value another plan
    * executed with its own evaluator does not type-check in this plan's [[resolve]].
    */
  trait Plan[A]:
    type Job
    type Completed
    def batches: Vector[Vector[Job]]
    def execute(job: Job): Completed
    def resolve(completed: Vector[Completed]): Either[Defect, A]

  /** Only the ledger's preparation factory can install this capability: the recorder of one block's
    * jobs `J`, an era block run's.
    */
  sealed abstract class Recorder[J]:
    private[ledger] def append(job: J): Unit

  /** The jobs `J` of a body program recorded as it runs, behind a pure, block-local interface: it
    * avoids a second ledger pass on the measured hot path, and neither the capability nor the
    * tentative state escapes the plan. The jobs recorded before a raw defect are kept beside it, so
    * that the plan lands them in order before the defect.
    */
  @SuppressWarnings(Array("org.wartremover.warts.MutableDataStructures"))
  private[ledger] def captured[J, A](body: Recorder[J] => A): (Either[Defect, A], Vector[J]) =
    val jobs = Vector.newBuilder[J]
    val recorder = new Recorder[J]:
      def append(job: J): Unit = { val _ = jobs.addOne(job); () }
    val result = Either.catchNonFatal(body(recorder)).leftMap(Defect(_))
    (result, jobs.result())

  /** A slot's start in POSIX milliseconds, as a collection asks its clock for it. */
  type Posix = BigInt => Either[TranslationError, BigInt]

  /** The slots a collection asked its clock for, each with its answer, in the order it asked. */
  type Asked = Vector[(BigInt, Either[TranslationError, BigInt])]

  /** `run` with the clock `posix`, and what it asked of it ([[Asked]]). */
  @SuppressWarnings(Array("org.wartremover.warts.MutableDataStructures"))
  private[ledger] def asking[A](posix: Posix)(run: Posix => A): (A, Asked) =
    // a builder local to this run, which its clock alone appends to
    val asked = Vector.newBuilder[(BigInt, Either[TranslationError, BigInt])]
    val result = run { slot =>
      val time = posix(slot)
      val _ = asked.addOne(slot -> time)
      time
    }
    (result, asked.result())

  /** Whether the clock `posix` answers every slot of `asked` as it was answered. */
  private[ledger] def answered(asked: Asked, posix: Posix): Boolean =
    asked.forall((slot, time) => posix(slot) == time)

  /** Evaluate every script in reference order. A proven failure does not suppress later results;
    * backend unavailability and raw defects still supply no complete transaction verdict.
    * `ScriptResult` 's semigroup accumulates successes and failures
    * (ledger-core/Plutus/Evaluate.hs).
    */
  def run(requests: Vector[(Redeemer, EvalRequest)], evaluator: ScriptEvaluator[Id]): Outcome =
    type Evaluated[A] = Either[Outcome, A]
    val evaluated = requests.foldLeftM[Evaluated, Vector[Evaluation]](Vector.empty) {
      case (done, (redeemer, request)) =>
        evaluator.evaluate(request) match
          case EvalResult.Failure(reason: EvalFailure.Unsupported, _, _) =>
            Left(Outcome.Unavailable(Report(done), redeemer, reason))
          case result => Right(done :+ Evaluation(redeemer, request, result))
    }
    evaluated.fold(
      identity,
      evaluations =>
        val report = Report(evaluations)
        NonEmptyVector
          .fromVector(evaluations.collect {
            case Evaluation(r, request, EvalResult.Failure(reason, _, _)) =>
              Failure(r, request, reason)
          })
          .fold[Outcome](Outcome.Passed(report))(Outcome.Failed(report, _))
    )

  private[ledger] def languageOf(script: Script): Either[TranslationError, PlutusLanguage] =
    script.kind match
      case ScriptKind.PlutusV1 => Right(PlutusLanguage.V1)
      case ScriptKind.PlutusV2 => Right(PlutusLanguage.V2)
      case ScriptKind.PlutusV3 => Right(PlutusLanguage.V3)
      case ScriptKind.PlutusV4 => Right(PlutusLanguage.V4)
      case ScriptKind.Native   => Left(TranslationError.NativeScriptRedeemer)
